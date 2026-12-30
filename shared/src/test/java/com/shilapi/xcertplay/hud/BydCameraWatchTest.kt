package com.shilapi.xcertplay.hud

import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [29], manifest = Config.NONE)
class BydCameraWatchTest {
    private val original = BydCameraWatch.read

    @After fun tearDown() {
        BydCameraWatch.stop()
        BydCameraWatch.read = original
    }

    @Test fun onlyTheCameraActivityCounts() {
        // Read on the car with the 360° view open, then with the home screen in front.
        assertTrue(BydCameraWatch.inFront("    mResumedActivity: ActivityRecord{5e612f7 u0 com.byd.avc/.AutoVideoActivity t401}"))
        assertFalse(BydCameraWatch.inFront("    mResumedActivity: ActivityRecord{8b67e80 u0 com.android.launcher3/.home.MainActivity t395}"))
        assertFalse(BydCameraWatch.inFront("    mResumedActivity: ActivityRecord{1 u0 com.byd.avcother/.Main t1}"))
        assertFalse(BydCameraWatch.inFront(null))
    }

    @Test fun aFailedReadReportsNoCameraAndReadingGoesOn() {
        val reads = LinkedBlockingQueue<Boolean>()
        var count = 0
        BydCameraWatch.read = {
            when (count++) {
                0 -> "ActivityRecord{1 u0 com.byd.avc/.AutoVideoActivity t1}"
                1 -> error("adb went away")
                else -> "ActivityRecord{1 u0 com.byd.avc/.AutoVideoActivity t1}"
            }
        }
        BydCameraWatch.start(RuntimeEnvironment.getApplication()) { reads += it }
        assertEquals(listOf(true, false, true), List(3) { reads.poll(5, TimeUnit.SECONDS) })
    }
}
