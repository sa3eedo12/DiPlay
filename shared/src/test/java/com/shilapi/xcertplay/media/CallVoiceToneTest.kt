package com.shilapi.xcertplay.media

import com.shilapi.xcertplay.airplay.AudioCodecKind
import com.shilapi.xcertplay.airplay.AudioFormat
import com.shilapi.xcertplay.airplay.AudioStreamId
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.log10
import kotlin.math.pow
import kotlin.math.sin
import kotlin.math.sqrt
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [29], manifest = Config.NONE)
class CallVoiceToneTest {
    private val rate = 48_000
    private val ceiling = 32768 * 10.0.pow(CallVoiceTone.CEILING_DB / 20)

    private fun pcm(frames: Int, sample: (Int) -> Double) = ByteArray(frames * 2).also {
        for (i in 0 until frames) {
            val s = sample(i).toInt().coerceIn(-32768, 32767)
            it[i * 2] = s.toByte(); it[i * 2 + 1] = (s shr 8).toByte()
        }
    }
    private fun tone(hz: Double, peak: Double, frames: Int = rate) = pcm(frames) { peak * sin(2 * PI * hz * it / rate) }
    private fun samples(pcm: ByteArray) = IntArray(pcm.size / 2) { (pcm[it * 2 + 1].toInt() shl 8) or (pcm[it * 2].toInt() and 0xff) }
    private fun rmsDb(s: List<Int>) = 20 * log10(sqrt(s.sumOf { it.toDouble() * it } / s.size))

    /** In 20 ms packets, as calls arrive. */
    private fun run(tone: CallVoiceTone, pcm: ByteArray, bass: Int, level: Int, limit: Boolean): IntArray {
        for (at in pcm.indices step 1920) tone.process(pcm, at, minOf(1920, pcm.size - at), bass, level, limit)
        return samples(pcm)
    }
    private fun gainDb(hz: Double, bass: Int): Double {
        val before = samples(tone(hz, 8000.0)).drop(rate / 2)
        return rmsDb(run(CallVoiceTone(rate, 1), tone(hz, 8000.0), bass, 0, false).drop(rate / 2)) - rmsDb(before)
    }

    @Test fun bassIsCutAndSpeechAboveItIsKept() {
        assertEquals(-12.0, gainDb(60.0, -12), 1.0)
        assertEquals(-3.0, gainDb(300.0, -6), 0.5)
        assertEquals(0.0, gainDb(1500.0, -12), 0.5)
        assertEquals("the slider never boosts", 0.0, gainDb(60.0, 12), 0.01)
    }

    @Test fun offIsExactlyTheOldCallLevel() {
        val expected = tone(200.0, 30000.0).also { NavigationAudioGain.scalePcm16(it, 0, it.size, -14) }
        assertArrayEquals(samples(expected), run(CallVoiceTone(rate, 1), tone(200.0, 30000.0), 0, -14, false))
    }

    @Test fun noSamplePassesTheCeilingEvenAtASuddenShout() {
        val shout = pcm(rate) { i -> (if (i in 12_345..30_000) 32767.0 else 1500.0) * sin(2 * PI * 440 * i / rate) }
        val out = run(CallVoiceTone(rate, 1), shout, 0, 0, true)
        assertTrue("peak ${out.maxOf { abs(it) }}", out.maxOf { abs(it) } <= ceiling + 1)
    }

    @Test fun quietSpeechPassesUnchangedApartFromTheDelay() {
        val delay = rate * CallVoiceTone.LOOKAHEAD_MILLIS / 1000
        val quiet = samples(tone(440.0, 4000.0))
        val out = run(CallVoiceTone(rate, 1), tone(440.0, 4000.0), 0, 0, true)
        assertEquals(quiet.dropLast(delay), out.drop(delay))
    }

    @Test fun theLevelRecoversAfterAShout() {
        val out = run(CallVoiceTone(rate, 1), pcm(2 * rate) { i ->
            (if (i < rate / 2) 32767.0 else 3000.0) * sin(2 * PI * 440 * i / rate) }, 0, 0, true)
        assertEquals(rmsDb(samples(tone(440.0, 3000.0)).toList()), rmsDb(out.drop(rate * 3 / 2)), 0.1)
    }

    @Test fun aLiveChangeReachesCallsOnlyAndIsReportedOnce() {
        val reports = mutableListOf<String>()
        val sink = AndroidMediaSink(onAudioDiagnostic = reports::add)
        try {
            fun renderer(type: String): Any = AndroidMediaSink::class.java.getDeclaredMethod("audioRenderer",
                AudioStreamId::class.java, AudioFormat::class.java).apply { isAccessible = true }
                .invoke(sink, AudioStreamId(96, type), AudioFormat(AudioCodecKind.LPCM, rate, 1, 96, type))
            fun Any.play(): IntArray = tone(60.0, 8000.0).also {
                javaClass.getDeclaredMethod("attenuateCall", ByteArray::class.java, Int::class.javaPrimitiveType,
                    Int::class.javaPrimitiveType).apply { isAccessible = true }.invoke(this, it, 0, it.size)
            }.let(::samples)
            val call = renderer("telephony")
            val music = renderer("media")
            val original = samples(tone(60.0, 8000.0))
            assertArrayEquals(original, call.play())
            sink.setCallTone(CallToneSettings(bassDb = -12))
            assertTrue(rmsDb(call.play().toList()) < rmsDb(original.toList()) - 10)
            assertArrayEquals(original, music.play())
            val apply = call.javaClass.getDeclaredMethod("applyCallAttenuation").apply { isAccessible = true }
            repeat(5) { apply.invoke(call) }
            assertEquals(1, reports.count { it.contains("call tone bass=-12dB limiter=false") })
        } finally {
            sink.close()
        }
    }
}
