package com.shilapi.xcertplay.media

import android.graphics.SurfaceTexture
import android.media.MediaCodec
import android.media.MediaCrypto
import android.media.MediaFormat
import android.view.Surface
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowMediaCodec
import java.nio.ByteBuffer
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/** Low-latency decoding releases decoded frames from a thread of its own, which stops with the decoder. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [29], manifest = Config.NONE)
class VideoOutputThreadTest {
    private val sps = byteArrayOf(0x67, 0x42, 0xC0.toByte(), 0x1E)
    private val pps = byteArrayOf(0x68, 0xCE.toByte())
    private val avcC = byteArrayOf(1, 0x42, 0xC0.toByte(), 0x1E, 0xFF.toByte(), 0xE1.toByte(), 0, sps.size.toByte()) +
        sps + byteArrayOf(1, 0, pps.size.toByte()) + pps
    private val idr = byteArrayOf(0, 0, 0, 1, 0x65, 0x88.toByte(), 0x84.toByte(), 0x21)
    private val uncaught = ConcurrentLinkedQueue<Throwable>()
    private var previousHandler: Thread.UncaughtExceptionHandler? = null

    private object PassThroughCodec : ShadowMediaCodec.CodecConfig.Codec {
        override fun process(input: ByteBuffer, output: ByteBuffer) = Unit
        override fun onConfigured(format: MediaFormat?, surface: Surface?, crypto: MediaCrypto?, flags: Int) = Unit
    }

    @Before fun setUp() {
        ShadowMediaCodec.addDecoder(MediaFormat.MIMETYPE_VIDEO_AVC, ShadowMediaCodec.CodecConfig(64 * 1024, 64 * 1024, PassThroughCodec))
        previousHandler = Thread.getDefaultUncaughtExceptionHandler()
        Thread.setDefaultUncaughtExceptionHandler { _, error -> uncaught += error }
    }

    @After fun tearDown() {
        ShadowMediaCodec.clearCodecs()
        Thread.setDefaultUncaughtExceptionHandler(previousHandler)
    }

    @Test fun theOutputThreadRendersFramesAndStopsWithTheDecoder() {
        val reports = CopyOnWriteArrayList<String>()
        val rendered = CountDownLatch(1)
        val sink = AndroidMediaSink(surface = null, vendorLowLatencyDecoder = true)
        sink.setVideoDiagnosticHandler(MAIN) { message ->
            reports += message
            if (message == "first frame rendered") rendered.countDown()
        }
        val surface = Surface(SurfaceTexture(0))
        sink.setSurface(MAIN, surface)
        sink.onVideoConfig(MAIN, avcC)
        sink.onVideoFrame(MAIN, idr)
        assertTrue("a decoded frame was rendered", rendered.await(5, TimeUnit.SECONDS))
        assertTrue(reports.toString(), reports.any { it.startsWith("decoder=") && it.endsWith(" outputThread=true") })

        val decoder = mainDecoder(sink)
        val output = checkNotNull(decoder.field<Thread?>("outputThread")) { "no output thread" }
        assertTrue(output.isAlive)

        // Losing the surface releases the codec the output thread is waiting on.
        assertTrue(sink.beginSurfaceDetach(surface, parkMain = false).await())
        assertNull(decoder.field<MediaCodec?>("decoder"))

        sink.close()
        assertTrue(sink.awaitVideoReleased(5_000))
        output.join(5_000)
        assertFalse("the output thread exits with the worker", output.isAlive)
        assertTrue(uncaught.toString(), uncaught.isEmpty())
        assertFalse(reports.toString(), reports.any { it.startsWith("decoder failed") })
    }

    @Test fun hiddenMainYieldsItsCodecWhileTheDashboardKeepsRenderingAndMainCanResume() {
        val sink = AndroidMediaSink(vendorLowLatencyDecoder = true, yieldHiddenMainVideo = true)
        val main = Surface(SurfaceTexture(0))
        val dashboard = Surface(SurfaceTexture(0))
        val first = CountDownLatch(1)
        val mapFrame = CountDownLatch(1)
        val resumed = CountDownLatch(1)
        val refresh = CountDownLatch(1)
        try {
            sink.setVideoDiagnosticHandler(MAIN) { if (it == "first frame rendered") first.countDown() }
            sink.setSurface(MAIN, main)
            sink.setSurface(111, dashboard)
            sink.onVideoConfig(MAIN, avcC)
            sink.onVideoFrame(MAIN, idr)
            assertTrue(first.await(5, TimeUnit.SECONDS))
            assertTrue(sink.beginSurfaceDetach(main, parkMain = true).await())
            assertNull(mainDecoder(sink).field<MediaCodec?>("decoder"))
            sink.onVideoFrame(MAIN, idr)
            sink.onVideoFrame(MAIN, idr, 1L, 2L)
            assertEquals(1L, sink.liveVideoCounters()?.received)

            sink.setVideoDiagnosticHandler(111) { if (it == "first frame rendered") mapFrame.countDown() }
            sink.onVideoConfig(111, avcC)
            sink.onVideoFrame(111, idr)
            assertTrue(mapFrame.await(5, TimeUnit.SECONDS))

            sink.setVideoDiagnosticHandler(MAIN) { if (it == "first frame rendered") resumed.countDown() }
            sink.setVideoRecoveryHandler(MAIN) { refresh.countDown() }
            sink.setSurface(MAIN, Surface(SurfaceTexture(0)))
            sink.refreshPicture(MAIN)
            assertTrue(refresh.await(5, TimeUnit.SECONDS))
            sink.onVideoFrame(MAIN, idr)
            assertTrue(resumed.await(5, TimeUnit.SECONDS))
        } finally {
            sink.close()
            assertTrue(sink.awaitVideoReleased(5_000))
        }
    }

    @Test fun aFrozenDashboardSkipsFramesAndResumesAtAFreshKeyframe() {
        val sink = AndroidMediaSink(vendorLowLatencyDecoder = true)
        val first = CountDownLatch(1)
        val resumed = CountDownLatch(1)
        val keyframe = CountDownLatch(1)
        fun received() = checkNotNull(sink.field<Map<Int, Any>>("videoDecoders")[111])
            .field<java.util.concurrent.atomic.AtomicLong>("liveReceived").get()
        try {
            sink.setVideoDiagnosticHandler(111) { if (it == "first frame rendered") first.countDown() }
            sink.setSurface(111, Surface(SurfaceTexture(0)))
            sink.onVideoConfig(111, avcC)
            sink.onVideoFrame(111, idr)
            assertTrue(first.await(5, TimeUnit.SECONDS))

            assertTrue(sink.setVideoFrozen(111, true))
            assertFalse("repeated reads change nothing", sink.setVideoFrozen(111, true))
            sink.onVideoFrame(111, idr)
            sink.onVideoFrame(MAIN, idr)
            assertEquals(1L, received())
            assertEquals("the main screen is not frozen", 1L, sink.liveVideoCounters()?.received)

            sink.setVideoDiagnosticHandler(111) { if (it == "first frame rendered") resumed.countDown() }
            sink.setVideoRecoveryHandler(111) { keyframe.countDown() }
            assertTrue(sink.setVideoFrozen(111, false))
            assertTrue(keyframe.await(5, TimeUnit.SECONDS))
            sink.onVideoFrame(111, idr)
            assertTrue(resumed.await(5, TimeUnit.SECONDS))
        } finally {
            sink.close()
            assertTrue(sink.awaitVideoReleased(5_000))
        }
    }

    @Test fun withoutLowLatencyDecodingTheWorkerDrainsItsOwnOutput() {
        val sink = AndroidMediaSink(surface = null)
        try {
            sink.setSurface(MAIN, Surface(SurfaceTexture(0)))
            sink.onVideoConfig(MAIN, avcC)
            sink.onVideoFrame(MAIN, idr)
            assertTrue(sink.beginSurfaceDetach(Surface(SurfaceTexture(0)), parkMain = false).await())
            assertNull(mainDecoder(sink).field<Thread?>("outputThread"))
        } finally {
            sink.close()
            sink.awaitVideoReleased(5_000)
        }
    }

    private fun mainDecoder(sink: AndroidMediaSink): Any =
        checkNotNull(sink.field<Map<Int, Any>>("videoDecoders")[MAIN]) { "no main decoder" }

    @Suppress("UNCHECKED_CAST")
    private fun <T> Any.field(name: String): T {
        var type: Class<*>? = javaClass
        while (type != null) {
            try {
                return type.getDeclaredField(name).apply { isAccessible = true }.get(this) as T
            } catch (_: NoSuchFieldException) {
                type = type.superclass
            }
        }
        error("no field $name on $javaClass")
    }

    private companion object {
        const val MAIN = 110
    }
}
