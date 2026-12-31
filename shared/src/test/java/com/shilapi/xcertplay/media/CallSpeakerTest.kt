package com.shilapi.xcertplay.media

import android.media.AudioDeviceInfo
import android.media.AudioManager
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadows.AudioDeviceInfoBuilder

/** The loudspeaker a call moves to when a head unit routes it to an earpiece; older Android is in CallEarpieceFallbackTest. */
@RunWith(RobolectricTestRunner::class)
class CallSpeakerTest {
    @Test @Config(sdk = [33], manifest = Config.NONE)
    fun android12AndNewerChooseTheBuiltInSpeakerAsTheCommunicationDevice() {
        val manager = RuntimeEnvironment.getApplication().getSystemService(AudioManager::class.java)
        val speaker = AudioDeviceInfoBuilder.newBuilder().setType(AudioDeviceInfo.TYPE_BUILTIN_SPEAKER).build()
        val earpiece = AudioDeviceInfoBuilder.newBuilder().setType(AudioDeviceInfo.TYPE_BUILTIN_EARPIECE).build()
        shadowOf(manager).setAvailableCommunicationDevices(listOf(earpiece, speaker))

        val call = CallSpeaker.on(manager)
        assertEquals(AudioDeviceInfo.TYPE_BUILTIN_SPEAKER, manager.communicationDevice?.type)

        call!!.restore()
        assertNotEquals(AudioDeviceInfo.TYPE_BUILTIN_SPEAKER, manager.communicationDevice?.type)
    }
}
