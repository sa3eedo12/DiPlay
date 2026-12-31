package com.shilapi.xcertplay

import com.shilapi.xcertplay.airplay.CarPlayMediaButton
import java.util.TimeZone
import org.junit.After
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.util.ReflectionHelpers
import org.robolectric.util.ReflectionHelpers.ClassParameter

/** A media key that reaches DiPlay's media session is in the diagnostic report, not only in logcat (#610). */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28], manifest = Config.NONE)
class MediaKeyReportTest {
    private val zone = TimeZone.getDefault()

    @Before fun setUp() {
        TimeZone.setDefault(TimeZone.getTimeZone("UTC"))
        WheelKeyLog.reset()
    }

    @After fun tearDown() {
        TimeZone.setDefault(zone)
        WheelKeyLog.reset()
    }

    @Test fun aMediaKeyWithoutASessionIsReportedAsNotSent() {
        ReflectionHelpers.callInstanceMethod<Unit>(CarPlayMediaKeys, "send",
            ClassParameter.from(Int::class.javaPrimitiveType, CarPlayMediaButton.NEXT),
            ClassParameter.from(String::class.java, "test"))
        val report = WheelKeyLog.report(bound = false)
        assertTrue(report.toString(), report.any {
            it.startsWith("Wheel keys: ") && it.endsWith("media key test -> CarPlay ${CarPlayMediaButton.NEXT} sent=false")
        })
    }
}
