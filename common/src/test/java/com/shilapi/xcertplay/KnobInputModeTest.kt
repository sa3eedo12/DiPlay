package com.shilapi.xcertplay

import android.content.res.Configuration
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [29], manifest = Config.NONE)
class KnobInputModeTest {
    private val context get() = RuntimeEnvironment.getApplication()

    @Test fun touchscreenKeepsAndroidNavigation() {
        context.resources.configuration.touchscreen = Configuration.TOUCHSCREEN_FINGER
        assertFalse(KnobInputMode.isPrimary(context))
    }

    @Test fun nonTouchHeadUnitUsesRemoteNavigation() {
        context.resources.configuration.touchscreen = Configuration.TOUCHSCREEN_NOTOUCH
        assertTrue(KnobInputMode.isPrimary(context))
    }
}
