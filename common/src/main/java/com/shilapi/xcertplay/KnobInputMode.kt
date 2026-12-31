package com.shilapi.xcertplay

import android.content.Context
import android.content.res.Configuration

/** Whether CarPlay should use its knob/focus model instead of touch: only without a touchscreen. */
internal object KnobInputMode {
    fun isPrimary(context: Context): Boolean =
        context.resources.configuration.touchscreen == Configuration.TOUCHSCREEN_NOTOUCH
}
