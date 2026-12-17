package com.xlythe.camera.compose.web

import com.xlythe.camera.compose.FrameDetails
import com.xlythe.camera.compose.FrameFormat
import com.xlythe.camera.compose.FrameOptions
import com.xlythe.camera.compose.FramePixels
import com.xlythe.camera.compose.FrameReshaper
import com.xlythe.camera.compose.FrameSink
import com.xlythe.camera.compose.FrameSource
import com.xlythe.camera.compose.PlaneBytes
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.await
import kotlinx.coroutines.launch

/**
 * A browser camera's frames for analysis: each new frame its video element shows, drawn on a
 * canvas no larger than the analyzer asked for, as the camera streams it, unmirrored. A frame
 * waits for the next only while the analyzer runs, as the page has one thread, so a slow
 * analyzer skips frames rather than queueing them.
 */
internal class WebFrames(
    /** Where the frames are read, for as long as the camera is open. */
    private val scope: CoroutineScope,
    /** The video element showing the camera's stream. */
    private val video: VideoJs,
    /** Whether the preview mirrors the frames, as a front camera's does. */
    private val mirrored: Boolean,
) : FrameSource {
    /** The analyses under way, which the camera closing stops. */
    private val running = mutableSetOf<Job>()

    override fun start(options: FrameOptions, sink: FrameSink): AutoCloseable {
        val reshaper = FrameReshaper(options)
        val job = scope.launch {
            var sequence = 0L
            var last = -1.0
            while (true) {
                val shown = nextVideoFrame(video).await<JsNumber>().toDouble()
                val width = videoWidth(video)
                val height = videoHeight(video)
                if (width <= 0 || height <= 0) continue
                // Drawn at the size asked for, so only those pixels cross into the module.
                val (fitWidth, fitHeight) = FramePixels.fitted(width, height, options.maxDimension)
                val pixels = videoPixels(video, fitWidth, fitHeight)?.toByteArray() ?: continue
                val frame = reshaper.reshape(
                    FrameFormat.BGRA_8888,
                    listOf(PlaneBytes(pixels, 0, fitWidth * 4, 4)),
                    fitWidth, fitHeight, 0, mirrored, (shown * NANOS_PER_MILLI).toLong(),
                    details = FrameDetails(sequence = sequence++),
                )
                // The video's frame counter says how many the page didn't get to.
                val presented = presentedFrames(video)
                frame.droppedFrames = if (last < 0 || presented < 0) 0 else (presented - last - 1).toInt().coerceAtLeast(0)
                last = presented
                try {
                    sink.onFrame(frame)
                } finally {
                    frame.invalidate()
                }
            }
        }
        running += job
        job.invokeOnCompletion { running -= job }
        return AutoCloseable { job.cancel() }
    }

    /** Stops every analysis, as the camera closes. */
    fun close() {
        running.toList().forEach { it.cancel() }
    }

    private companion object {
        /** Nanoseconds in a millisecond. */
        const val NANOS_PER_MILLI = 1_000_000.0
    }
}
