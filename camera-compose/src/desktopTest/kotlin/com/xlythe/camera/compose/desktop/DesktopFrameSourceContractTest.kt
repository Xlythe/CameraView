package com.xlythe.camera.compose.desktop

import com.xlythe.camera.compose.FrameSource
import com.xlythe.camera.compose.FrameSourceContract
import com.xlythe.camera.compose.media.DesktopOs
import com.xlythe.camera.compose.media.MediaRuntime
import kotlin.test.assertIs
import kotlin.test.assertNotNull

/**
 * The frame contract on the machine's GStreamer: a test pattern in place of a front camera's
 * source element, then the real stream, whose samples go to analysis beside the preview.
 */
internal class DesktopFrameSourceContractTest : FrameSourceContract() {
    override fun startCamera(): ContractCamera = PatternCamera()

    /** A 640x480 front camera at 30 fps, one solid colour, through the real stream. */
    private class PatternCamera : ContractCamera {
        override val width = 640
        override val height = 480
        override val rotationDegrees = 0
        override val mirrored = true
        override val colour = Triple(0xc8, 0x78, 0x28)
        override val framesPerSecond = 30

        /** The preview the stream feeds, whose analysis is under test. */
        private val preview = DesktopPreview(mirrored)

        /** The running stream. */
        private val stream: CameraStream

        init {
            val runtime = MediaRuntime.get()
            val record = TestPatternDevices.record(
                DesktopOs.LINUX, 1, TestPatternDevices.rawCaps(width to height))
            val (r, g, b) = colour
            val devices = TestPatternDevices(runtime, mapOf(record to
                "videotestsrc is-live=true pattern=solid-color " +
                "foreground-color=0xff%02x%02x%02x".format(r, g, b)))
            val formats = DeviceFormats.of(record.caps)
            val choice = assertNotNull(formats.streamCaps(formats.formats.first()))
            val started = GstStreamFactory(runtime, devices)
                .start(record, choice, preview, GstStreamTest.RecordingEvents()) { false }
            stream = assertIs<StreamStart.Streaming>(started, "$started").stream
        }

        override val source: FrameSource
            get() = preview.analysis

        override val streamed: Int
            get() = preview.frames.stats.received.get().toInt()

        override fun nowNanos(): Long = System.nanoTime()

        override fun close() = stream.close()
    }
}
