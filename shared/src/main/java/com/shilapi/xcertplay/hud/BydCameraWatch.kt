package com.shilapi.xcertplay.hud

import android.content.Context
import android.util.Log
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.TimeUnit

/**
 * Whether BYD's 360° camera covers CarPlay, read over DiPlay's network ADB access while CarPlay is hidden.
 * Any other app in front, no ADB access or an unreadable answer counts as no camera.
 */
object BydCameraWatch {
    private const val TAG = "DiPlay-BYD-Camera"
    private const val FIRST_READ_MILLIS = 100L
    private const val READ_MILLIS = 1_500L
    private const val COMMAND = "dumpsys activity activities | grep ResumedActivity"
    private val CAMERA = Regex("""\scom\.byd\.avc/""")

    private val shell = BydAdbShell(TAG)
    private var executor: ScheduledExecutorService? = null

    /** Tests replace it. */
    @Volatile internal var read: (Context) -> String? = { shell.run(it, COMMAND) }

    /** Calls [onRead] on a background thread after every read, until [stop]. */
    @Synchronized
    fun start(context: Context, onRead: (Boolean) -> Unit) {
        if (executor != null) return
        val app = context.applicationContext
        val worker = Executors.newSingleThreadScheduledExecutor { Thread(it, "diplay-camera-watch").apply { isDaemon = true } }
        executor = worker
        worker.scheduleWithFixedDelay({
            // An exception would silently end the reads and leave the last answer standing.
            val camera = try {
                inFront(read(app))
            } catch (error: Exception) {
                Log.w(TAG, "camera read failed", error)
                false
            }
            if (!worker.isShutdown) onRead(camera)
        }, FIRST_READ_MILLIS, READ_MILLIS, TimeUnit.MILLISECONDS)
    }

    @Synchronized
    fun stop() {
        val worker = executor ?: return
        executor = null
        // Close adb on the reader thread, after any read in flight.
        worker.execute { shell.close() }
        worker.shutdown()
    }

    internal fun inFront(output: String?): Boolean = output != null && CAMERA.containsMatchIn(output)
}
