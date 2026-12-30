package com.shilapi.xcertplay.hud

import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [29], manifest = Config.NONE)
class BydVehicleReaderTest {
    private val context get() = RuntimeEnvironment.getApplication()
    private val executor = Executors.newSingleThreadScheduledExecutor()
    private val printed = "Result: Parcel(00000000 00000001   '........')"
    private var now = 1_000L
    private var opens = 0
    private var reply: String? = "Result: Parcel(00000000 00000004 '')"
    private var closed = false

    private val reader = BydVehicleReader({
        opens++
        object : BydVehicleReader.Link {
            override fun exchange(request: String) = reply
            override fun close() { closed = true }
        }
    }, executor) { now }

    @After fun tearDown() { executor.shutdownNow() }

    private fun shellRead(command: String = BydWheelSpeed.GEAR, output: String? = printed) {
        reader.onShellRead(context, command, output)
        executor.submit {}.get(5, TimeUnit.SECONDS)
    }

    @Test fun servesReadsOnlyAfterTheOrdinaryCommandWorked() {
        assertNull(reader.run(BydWheelSpeed.GEAR))
        shellRead(output = "service: Service autoservice does not exist")
        shellRead(command = "getprop ro.product.model")
        assertEquals("a car without the service starts no helper", 0, opens)
        shellRead()
        assertEquals(4, BydParcel.value(reader.run(BydWheelSpeed.GEAR)))
        shellRead()
        assertEquals(1, opens)
    }

    @Test fun aFailedReadFallsBackAndWaitsBeforeStartingAgain() {
        shellRead()
        reply = "error DeadObjectException"
        assertNull(reader.run(BydWheelSpeed.GEAR))
        assertTrue(closed)
        shellRead()
        assertEquals(1, opens)
        now += BydVehicleReader.FIRST_BACKOFF_MILLIS
        reply = "Result: Parcel(00000000 00000002 '')"
        shellRead()
        assertEquals(2, BydParcel.value(reader.run(BydWheelSpeed.GEAR)))
    }

    @Test fun onlyTheTwoGettersReachTheHelper() {
        // Every read DiPlay sends today must be recognized.
        listOf(BydWheelSpeed.SPEED, BydWheelSpeed.GEAR, BydClusterNaviMode.READ_COMMAND).forEach {
            assertTrue(it, BydVehicleReadProtocol.request(it) != null)
        }
        listOf(
            "service call autoservice 6 i32 1011 i32 555745336",
            "service call autoservice 5 i32 1011 i32 555745336 i32 1",
            "service call autoservice 5 i32 1011 i32 555745336; reboot",
            "service call AutoContainer 5 i32 1 i32 2",
            "service call autoservice 5 i32 1011 i32 99999999999",
        ).forEach { assertNull(it, BydVehicleReadProtocol.request(it)) }
        assertNull(BydVehicleReadProtocol.parse("read 6 1011 1"))
    }

    @Test fun printsReplyBytesLikeServiceCall() {
        // No exception, then 37.5 km/h as float bits, little-endian as the parcel holds them.
        val output = BydVehicleReadProtocol.print(byteArrayOf(0, 0, 0, 0, 0, 0, 0x16, 0x42))
        assertEquals(37.5 / 3.6, BydWheelSpeed.metersPerSecond(output)!!, 1e-9)
        assertFalse(BydTyres.noService(output))
        // BYD's hotfix framework can print before the first reply.
        assertEquals(output, BydVehicleReadProtocol.output("HotFixRoot: x -> patchMetaFile:y\n$output"))
    }
}
