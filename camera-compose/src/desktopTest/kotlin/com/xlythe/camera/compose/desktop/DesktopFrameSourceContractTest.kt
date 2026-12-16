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
    override fun startCamera(): ContractCamera = PatternCamera(640, 480, mirrored = true)
}

/**
 * A camera that streams one solid colour at 30 fps through the real stream, with GStreamer's test
 * pattern in place of the camera's own source element.
 */
internal class PatternCamera(
    override val width: Int,
    override val height: Int,
    override val mirrored: Boolean,
) : FrameSourceContract.ContractCamera {
    override val rotationDegrees = 0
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

    override val countsDroppedFrames: Boolean
        get() = true

    override fun nowNanos(): Long = System.nanoTime()

    override fun close() = stream.close()
}
