package com.shilapi.xcertplay.media

import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.exp
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow
import kotlin.math.roundToInt
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * Shapes the caller's voice before it is played: a low shelf that only cuts, then the call level, then a peak
 * limiter. The limiter lets a driver cut the level less, so quiet speech stays audible while loud moments still
 * stay below what overloads the car's voice-call path. Not thread-safe: the renderer's worker owns it.
 */
internal class CallVoiceTone(private val sampleRate: Int, private val channels: Int) {
    private val shelfState = Array(channels) { DoubleArray(4) } // x1, x2, y1, y2
    private val shelf = DoubleArray(5) // b0, b1, b2, a1, a2
    private var shelfDb = 0
    private var limiter: Limiter? = null

    /** Processes 16-bit little-endian interleaved PCM in place; the length never changes. */
    fun process(pcm: ByteArray, offset: Int, length: Int, bassDb: Int, levelDb: Int, limit: Boolean) {
        val bass = clampBass(bassDb)
        if (bass == 0 && shelfDb != 0) shelfState.forEach { it.fill(0.0) }
        if (bass != shelfDb) setShelf(bass)
        if (!limit) limiter = null
        if (bass == 0 && !limit) {
            NavigationAudioGain.scalePcm16(pcm, offset, length, levelDb)
            return
        }
        val active = if (limit) limiter ?: Limiter(sampleRate, channels).also { limiter = it } else null
        val level = NavigationAudioGain.linear(levelDb).toDouble()
        val frame = DoubleArray(channels)
        val frameBytes = 2 * channels
        for (start in offset..offset + length - frameBytes step frameBytes) {
            for (channel in 0 until channels) {
                val at = start + channel * 2
                val sample = ((pcm[at + 1].toInt() shl 8) or (pcm[at].toInt() and 0xff)).toDouble()
                frame[channel] = (if (bass == 0) sample else shelve(sample, shelfState[channel])) * level
            }
            active?.process(frame)
            for (channel in 0 until channels) {
                val at = start + channel * 2
                val sample = frame[channel].roundToInt().coerceIn(Short.MIN_VALUE.toInt(), Short.MAX_VALUE.toInt())
                pcm[at] = sample.toByte()
                pcm[at + 1] = (sample shr 8).toByte()
            }
        }
    }

    private fun shelve(x: Double, h: DoubleArray): Double {
        val y = shelf[0] * x + shelf[1] * h[0] + shelf[2] * h[1] - shelf[3] * h[2] - shelf[4] * h[3]
        h[1] = h[0]; h[0] = x
        h[3] = h[2]; h[2] = y
        return y
    }

    /** RBJ audio EQ cookbook low shelf, slope 1. The filter history stays, so a live change does not click. */
    private fun setShelf(db: Int) {
        shelfDb = db
        val a = 10.0.pow(db / 40.0)
        val w = 2 * PI * SHELF_HZ / sampleRate
        val c = cos(w)
        val s = 2 * sqrt(a) * sin(w) / sqrt(2.0)
        val a0 = (a + 1) + (a - 1) * c + s
        shelf[0] = a * ((a + 1) - (a - 1) * c + s) / a0
        shelf[1] = 2 * a * ((a - 1) - (a + 1) * c) / a0
        shelf[2] = a * ((a + 1) - (a - 1) * c - s) / a0
        shelf[3] = -2 * ((a - 1) + (a + 1) * c) / a0
        shelf[4] = ((a + 1) + (a - 1) * c - s) / a0
    }

    /**
     * Look-ahead peak limiter. The audio is delayed by [LOOKAHEAD_MILLIS] while the gain, the lowest needed over
     * that window and then averaged over it, glides down in time for the peak, so no sample passes [CEILING_DB].
     */
    private class Limiter(rate: Int, private val channels: Int) {
        private val ahead = max(1, rate * LOOKAHEAD_MILLIS / 1000)
        private val ceiling = 32768 * 10.0.pow(CEILING_DB / 20.0)
        private val release = 1 - exp(-1000.0 / (rate * RELEASE_MILLIS))
        private val delayed = DoubleArray(ahead * channels)
        // Lowest needed gain over the last ahead + 1 frames, as a queue whose gains only increase.
        private val queueGain = DoubleArray(ahead + 1)
        private val queueFrame = LongArray(ahead + 1)
        private var head = 0
        private var size = 0
        private val recent = DoubleArray(ahead) { 1.0 }
        private var sum = ahead.toDouble()
        private var gain = 1.0
        private var frameIndex = 0L
        private var at = 0

        fun process(frame: DoubleArray) {
            var peak = 0.0
            for (sample in frame) peak = max(peak, abs(sample))
            val needed = if (peak > ceiling) ceiling / peak else 1.0
            if (size > 0 && queueFrame[head] < frameIndex - ahead) { head = (head + 1) % queueGain.size; size-- }
            while (size > 0 && queueGain[(head + size - 1) % queueGain.size] >= needed) size--
            val tail = (head + size) % queueGain.size
            queueGain[tail] = needed
            queueFrame[tail] = frameIndex++
            size++
            gain = min(queueGain[head], gain + (1 - gain) * release)
            sum += gain - recent[at]
            recent[at] = gain
            if (at == 0) sum = recent.sum() // drops rounding left over from the running total
            val smooth = sum / ahead
            for (channel in 0 until channels) {
                val slot = at * channels + channel
                val out = delayed[slot] * smooth
                delayed[slot] = frame[channel]
                frame[channel] = out
            }
            at = (at + 1) % ahead
        }
    }

    companion object {
        const val MIN_BASS_DB = -12
        const val MAX_BASS_DB = 0
        /**
         * What a full-scale call reaches at -14 dB, inside the -12 to -16 dB that sounded clean on a BYD Han
         * (docs/BYD_NAVIGATION.md).
         */
        const val CEILING_DB = -14.0
        const val LOOKAHEAD_MILLIS = 5
        private const val RELEASE_MILLIS = 200.0
        private const val SHELF_HZ = 300.0

        fun clampBass(db: Int): Int = db.coerceIn(MIN_BASS_DB, MAX_BASS_DB)
    }
}

/** The driver's choices for [CallVoiceTone]; the defaults change nothing. */
data class CallToneSettings(val bassDb: Int = 0, val limiter: Boolean = false) {
    companion object {
        const val MIN_BASS_DB = CallVoiceTone.MIN_BASS_DB
        const val MAX_BASS_DB = CallVoiceTone.MAX_BASS_DB
        fun clampBass(db: Int): Int = CallVoiceTone.clampBass(db)
    }
}
