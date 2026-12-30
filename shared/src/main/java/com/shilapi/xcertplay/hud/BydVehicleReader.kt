package com.shilapi.xcertplay.hud

import android.annotation.SuppressLint
import android.content.Context
import android.os.IBinder
import android.os.Parcel
import android.os.SystemClock
import android.util.Log
import com.shilapi.xcertplay.adb.AdbKeys
import com.shilapi.xcertplay.adb.LocalAdb
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.ScheduledThreadPoolExecutor
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong

/**
 * Answers the `service call autoservice` reads of every [BydAdbShell] from one long-lived shell helper
 * ([BydVehicleReaderTool]) instead of starting new processes for each. The helper starts in the background once
 * the ordinary command has worked; until then, and after any failure, [run] returns null and the caller runs the
 * ordinary command.
 */
internal class BydVehicleReader(
    private val open: (Context) -> Link?,
    private val executor: ScheduledExecutorService,
    private val nowMillis: () -> Long = SystemClock::elapsedRealtime,
) {
    /** One request line in, one reply out; null once the helper is gone. Calls are serialized by the link. */
    interface Link {
        fun exchange(request: String): String?
        fun close()
    }

    private val lock = Any()
    @Volatile private var link: Link? = null
    @Volatile private var lastUseMillis = 0L
    private var starting = false
    private var retryAtMillis = Long.MIN_VALUE
    private var backoffMillis = FIRST_BACKOFF_MILLIS
    private var idleCheck: ScheduledFuture<*>? = null

    /** The reply in the form `service call` prints, or null when [command] must run the ordinary way. */
    fun run(command: String): String? {
        val current = link ?: return null
        val request = BydVehicleReadProtocol.request(command) ?: return null
        lastUseMillis = nowMillis()
        val reply = BydVehicleReadProtocol.output(current.exchange(request))
        if (reply == null) drop(current, "no answer", failed = true)
        else synchronized(lock) { if (link === current) backoffMillis = FIRST_BACKOFF_MILLIS }
        return reply
    }

    /** [output] came from the ordinary command: when it holds a value, the helper can serve the next reads. */
    fun onShellRead(context: Context, command: String, output: String?) {
        if (link != null || BydVehicleReadProtocol.request(command) == null || BydParcel.value(output) == null) return
        synchronized(lock) {
            if (link != null || starting || nowMillis() < retryAtMillis) return
            starting = true
        }
        val app = context.applicationContext
        executor.execute {
            val opened = runCatching { open(app) }.onFailure { Log.w(TAG, "vehicle reader start failed", it) }.getOrNull()
            synchronized(lock) {
                starting = false
                if (opened == null) backOff() else {
                    lastUseMillis = nowMillis()
                    link = opened
                    idleCheck = executor.scheduleWithFixedDelay({
                        if (nowMillis() - lastUseMillis >= IDLE_MILLIS) drop(opened, "idle", failed = false)
                    }, IDLE_CHECK_MILLIS, IDLE_CHECK_MILLIS, TimeUnit.MILLISECONDS)
                }
            }
            Log.i(TAG, if (opened == null) "vehicle reader unavailable; using single commands" else "vehicle reader started")
        }
    }

    private fun drop(old: Link, reason: String, failed: Boolean) {
        synchronized(lock) {
            if (link !== old) return
            link = null
            idleCheck?.cancel(false)
            idleCheck = null
            if (failed) backOff()
        }
        Log.i(TAG, "vehicle reader stopped: $reason")
        runCatching { old.close() }
    }

    private fun backOff() {
        retryAtMillis = nowMillis() + backoffMillis
        backoffMillis = (backoffMillis * 2).coerceAtMost(MAX_BACKOFF_MILLIS)
    }

    companion object {
        private const val TAG = "DiPlay-BYD-Reader"
        internal const val FIRST_BACKOFF_MILLIS = 30_000L
        private const val MAX_BACKOFF_MILLIS = 480_000L
        /** Longer than the slowest regular read (battery, 30 s), shorter than the helper's own lease. */
        internal const val IDLE_MILLIS = 45_000L
        private const val IDLE_CHECK_MILLIS = 5_000L
        private const val START_TIMEOUT_MILLIS = 10_000
        private const val READ_TIMEOUT_MILLIS = 1_500

        val shared: BydVehicleReader by lazy {
            BydVehicleReader(::openHelper, ScheduledThreadPoolExecutor(1) { task ->
                Thread(task, "diplay-vehicle-reader").apply { isDaemon = true }
            }.apply { removeOnCancelPolicy = true })
        }

        private fun openHelper(app: Context): Link? {
            val adb = LocalAdb(AdbKeys.load(app))
            val apk = "'" + app.applicationInfo.sourceDir.replace("'", "'\\''") + "'"
            // exec leaves no shell waiting beside the helper.
            val stream = if (adb.connect(mayAsk = false) != LocalAdb.Access.READY) null
                else adb.openShell("CLASSPATH=$apk exec app_process /system/bin ${BydVehicleReaderTool::class.java.name}")
            if (stream == null || BydAmbientLightWorkerProtocol.reply(
                    stream.exchangeBounded(BydVehicleReadProtocol.PING, START_TIMEOUT_MILLIS)) != BydVehicleReadProtocol.READY) {
                runCatching { stream?.close() }
                adb.close()
                return null
            }
            return object : Link {
                override fun exchange(request: String) = stream.exchangeBounded(request, READ_TIMEOUT_MILLIS)
                override fun close() = try { stream.close() } finally { adb.close() }
            }
        }
    }
}

/** The reader accepts exactly the two getters DiPlay already uses; every other command stays with the shell. */
internal object BydVehicleReadProtocol {
    const val PING = "ping"
    const val READY = "ready"
    private const val GET_INT = 5
    private const val GET_FLOAT = 7
    private val COMMAND = Regex("""service call autoservice (\d+) i32 (-?\d+) i32 (-?\d+)""")

    data class Read(val transaction: Int, val device: Int, val id: Int)

    fun request(command: String): String? {
        val (transaction, device, id) = COMMAND.matchEntire(command)?.destructured ?: return null
        return "read $transaction $device $id".takeIf { parse(it) != null }
    }

    fun parse(line: String): Read? {
        val fields = line.split(' ')
        if (fields.size != 4 || fields[0] != "read") return null
        val transaction = fields[1].toIntOrNull()?.takeIf { it == GET_INT || it == GET_FLOAT } ?: return null
        return Read(transaction, fields[2].toIntOrNull() ?: return null, fields[3].toIntOrNull() ?: return null)
    }

    /** Reply bytes as `service call` prints them, without its text column. */
    fun print(reply: ByteArray): String {
        val words = ByteBuffer.wrap(reply).order(ByteOrder.LITTLE_ENDIAN).asIntBuffer()
        return List(words.remaining()) { "%08x".format(words.get()) }.joinToString(" ", "Result: Parcel(", " '')")
    }

    fun output(exchange: String?): String? =
        BydAmbientLightWorkerProtocol.reply(exchange)?.takeIf { it.startsWith("Result: Parcel(") }
}

/** Runs under the authorized shell identity through app_process. Reads only; exits when DiPlay's stream closes. */
object BydVehicleReaderTool {
    private const val LEASE_MILLIS = 60_000L

    @JvmStatic fun main(args: Array<String>) {
        val lastRequest = AtomicLong(System.nanoTime())
        // Also ends a helper whose main thread is stuck in a car service call.
        Thread({
            while (System.nanoTime() - lastRequest.get() < TimeUnit.MILLISECONDS.toNanos(LEASE_MILLIS)) Thread.sleep(5_000)
            Runtime.getRuntime().halt(0)
        }, "lease").apply { isDaemon = true }.start()
        val car = AutoService()
        while (true) {
            val line = BydAmbientLightWorkerProtocol.readLine(System.`in`) ?: break
            lastRequest.set(System.nanoTime())
            val reply = if (line == BydVehicleReadProtocol.PING) BydVehicleReadProtocol.READY else {
                val read = BydVehicleReadProtocol.parse(line) ?: break
                runCatching { BydVehicleReadProtocol.print(car.read(read)) }.getOrElse { "error ${it.javaClass.simpleName}" }
            }
            println(reply)
            println("done")
            System.out.flush()
        }
        Runtime.getRuntime().halt(0)
    }

    private class AutoService {
        private var binder: IBinder? = null
        private var descriptor = ""

        fun read(read: BydVehicleReadProtocol.Read): ByteArray {
            val service = binder?.takeIf { it.isBinderAlive } ?: connect()
            val data = Parcel.obtain()
            val reply = Parcel.obtain()
            try {
                data.writeInterfaceToken(descriptor)
                data.writeInt(read.device)
                data.writeInt(read.id)
                check(service.transact(read.transaction, data, reply, 0)) { "not answered" }
                return reply.marshall()
            } finally {
                reply.recycle()
                data.recycle()
            }
        }

        @SuppressLint("PrivateApi")
        private fun connect(): IBinder {
            val service = Class.forName("android.os.ServiceManager").getMethod("getService", String::class.java)
                .invoke(null, "autoservice") as? IBinder ?: error("no autoservice")
            descriptor = service.interfaceDescriptor.orEmpty()
            binder = service
            return service
        }
    }
}
