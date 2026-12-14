@file:OptIn(ExperimentalForeignApi::class, BetaInteropApi::class)

package com.xlythe.camera.compose

import kotlinx.cinterop.BetaInteropApi
import kotlinx.cinterop.ExperimentalForeignApi
import platform.AVFAudio.AVEncoderBitRateKey
import platform.AVFAudio.AVFormatIDKey
import platform.AVFAudio.AVNumberOfChannelsKey
import platform.AVFAudio.AVSampleRateKey
import platform.AVFoundation.AVAssetWriter
import platform.AVFoundation.AVAssetWriterInput
import platform.AVFoundation.AVAssetWriterStatusCompleted
import platform.AVFoundation.AVAssetWriterStatusFailed
import platform.AVFoundation.AVAssetWriterStatusWriting
import platform.AVFoundation.AVErrorUnknown
import platform.AVFoundation.AVFileTypeQuickTimeMovie
import platform.AVFoundation.AVMediaTypeAudio
import platform.AVFoundation.AVMediaTypeVideo
import platform.AVFoundation.AVMetadataIdentifierQuickTimeMetadataLocationISO6709
import platform.AVFoundation.AVMetadataIdentifierQuickTimeUserDataLocationISO6709
import platform.AVFoundation.AVMutableMetadataItem
import platform.AVFoundation.AVOutputSettingsAssistant
import platform.AVFoundation.AVOutputSettingsPresetHEVC1920x1080
import platform.AVFoundation.AVVideoAverageBitRateKey
import platform.AVFoundation.AVVideoCodecKey
import platform.AVFoundation.AVVideoCodecTypeH264
import platform.AVFoundation.AVVideoCodecTypeHEVC
import platform.AVFoundation.AVVideoCompressionPropertiesKey
import platform.AVFoundation.AVVideoExpectedSourceFrameRateKey
import platform.AVFoundation.AVVideoHeightKey
import platform.AVFoundation.AVVideoMaxKeyFrameIntervalKey
import platform.AVFoundation.AVVideoScalingModeKey
import platform.AVFoundation.AVVideoScalingModeResize
import platform.AVFoundation.AVVideoWidthKey
import platform.CoreAudioTypes.kAudioFormatMPEG4AAC
import platform.CoreMedia.CMTimeMake
import platform.Foundation.NSFileManager
import platform.Foundation.NSFileSize
import platform.Foundation.NSNumber
import platform.Foundation.NSString
import platform.Foundation.NSThread
import platform.Foundation.NSURL
import platform.Foundation.create
import kotlin.math.abs
import kotlin.math.roundToInt
import kotlin.math.roundToLong

/** AVFoundation's AVAssetWriter, for every recording. */
internal object AvfMovieWriters : MovieWriters {
    override fun supports(codec: VideoCodec): Boolean = when (codec) {
        VideoCodec.H264 -> true
        // The assistant offers HEVC's presets only where the device encodes it.
        VideoCodec.HEVC -> AVOutputSettingsAssistant.availableOutputSettingsPresets()
            .contains(AVOutputSettingsPresetHEVC1920x1080)
    }

    override fun create(path: String, format: MovieFormat): MovieWriter? =
        AvfMovieWriter.create(path, format)
}

/**
 * One recording's AVAssetWriter, writing a QuickTime movie at [path] with a video track and, where
 * there's sound, an AAC track. AVAssetWriter writes an edit list past AAC's priming, so sound and
 * frames stamped alike play alike.
 */
internal class AvfMovieWriter private constructor(
    /** The file. */
    private val path: String,
    /** AVFoundation's writer. */
    private val writer: AVAssetWriter,
    /** The video track's input. */
    private val video: AVAssetWriterInput,
    /** The sound track's input, or null where there's none. */
    private val audio: AVAssetWriterInput?,
    /** Whether buffers come live, and so are dropped rather than waited for. */
    private val realTime: Boolean,
) : MovieWriter {
    /**
     * Each input's buffers not yet taken, where buffers don't come live: an input that isn't
     * fed live stays unready until the other has caught up, so neither may wait on its own.
     */
    private val queues = listOfNotNull(video, audio).associateWith { ArrayDeque<SampleBuffer>() }

    override fun start(): Boolean {
        if (!writer.startWriting()) return false
        writer.startSessionAtSourceTime(CMTimeMake(0, SampleBuffer.NANOS))
        return true
    }

    override fun appendVideo(buffer: MediaBuffer): Boolean = append(video, buffer)

    override fun appendAudio(buffer: MediaBuffer): Boolean = audio?.let { append(it, buffer) } ?: false

    /**
     * Appends [buffer] to [input]: at once where buffers come live, and dropped where the input
     * isn't ready; otherwise in turn, queued until the input takes it, and waiting while too many
     * are queued and every input has some.
     */
    private fun append(input: AVAssetWriterInput, buffer: MediaBuffer): Boolean {
        val sample = buffer as? SampleBuffer ?: return false
        if (writer.status != AVAssetWriterStatusWriting) return false
        if (realTime) return input.readyForMoreMediaData && input.appendSampleBuffer(sample.ref)
        queues.getValue(input).addLast(sample.retain() as SampleBuffer)
        if (!drain(wait = false)) return false
        while (queues.values.sumOf { it.size } > MAX_QUEUED && queues.values.all { it.isNotEmpty() }) {
            val room = drain(wait = true, until = { queues.values.sumOf { it.size } <= MAX_QUEUED })
            if (!room) return false
        }
        return true
    }

    /**
     * Appends the queued buffers each input is ready for, in order. With [wait], goes on until
     * [until] holds, sleeping while no input is ready, for at most [WAIT_MILLIS] at a time.
     * False where the writer fails or stops taking them.
     */
    private fun drain(
        wait: Boolean,
        until: () -> Boolean = { queues.values.all { it.isEmpty() } },
    ): Boolean {
        var idle = 0
        while (true) {
            var appended = false
            for ((input, queue) in queues) {
                while (queue.isNotEmpty() && input.readyForMoreMediaData) {
                    val next = queue.removeFirst()
                    val taken = input.appendSampleBuffer(next.ref)
                    next.close()
                    if (!taken) return false
                    appended = true
                }
            }
            if (until() || !wait) return true
            if (writer.status != AVAssetWriterStatusWriting) return false
            if (appended) {
                idle = 0
            } else {
                if (idle++ >= WAIT_MILLIS) return false
                NSThread.sleepForTimeInterval(0.001)
            }
        }
    }

    override val errorCode: Long?
        get() = if (writer.status == AVAssetWriterStatusFailed) failure() else null

    override val bytesWritten: Long
        get() = (NSFileManager.defaultManager.attributesOfItemAtPath(path, null)
            ?.get(NSFileSize) as? NSNumber)
            ?.longLongValue ?: 0

    override fun finish(done: (Long?) -> Unit) {
        if (writer.status != AVAssetWriterStatusWriting) {
            done(errorCode ?: AVErrorUnknown)
            return
        }
        // What's queued goes in first. An input with nothing left is finished at once, so the
        // writer stops holding the other back to interleave with it.
        val finished = mutableSetOf<AVAssetWriterInput>()
        var idle = 0
        while (writer.status == AVAssetWriterStatusWriting) {
            val queued = queues.values.sumOf { it.size }
            if (!drain(wait = false)) break
            for ((input, queue) in queues) {
                if (queue.isEmpty() && finished.add(input)) input.markAsFinished()
            }
            if (finished.size == queues.size) break
            idle = if (queues.values.sumOf { it.size } < queued) 0 else idle + 1
            if (idle >= WAIT_MILLIS) break
            NSThread.sleepForTimeInterval(0.001)
        }
        clearQueues()
        if (writer.status != AVAssetWriterStatusWriting) {
            done(errorCode ?: AVErrorUnknown)
            return
        }
        queues.keys.filter { finished.add(it) }.forEach { it.markAsFinished() }
        writer.finishWritingWithCompletionHandler {
            done(if (writer.status == AVAssetWriterStatusCompleted) null else failure())
        }
    }

    /** AVFoundation's error code for the writer's failure. */
    private fun failure(): Long = writer.error?.code ?: AVErrorUnknown

    override fun cancel() {
        clearQueues()
        if (writer.status == AVAssetWriterStatusWriting) writer.cancelWriting()
    }

    /** Lets go of every queued buffer. */
    private fun clearQueues() {
        queues.values.forEach { queue -> queue.forEach { it.close() } }
        queues.values.forEach { it.clear() }
    }

    companion object {
        /**
         * How long the writer waits for an input that isn't fed live to take a buffer, in
         * milliseconds, before it gives up on it.
         */
        private const val WAIT_MILLIS = 5_000

        /** How many buffers that aren't fed live may wait before the feeder waits too. */
        private const val MAX_QUEUED = 16

        /** A writer of [format] at [path], or null where AVFoundation refuses it. */
        fun create(path: String, format: MovieFormat): AvfMovieWriter? {
            val writer = AVAssetWriter(NSURL.fileURLWithPath(path), AVFileTypeQuickTimeMovie, null)
            writer.shouldOptimizeForNetworkUse = false
            val videoSettings = mapOf<Any?, Any?>(
                AVVideoCodecKey to when (format.codec) {
                    VideoCodec.H264 -> AVVideoCodecTypeH264
                    VideoCodec.HEVC -> AVVideoCodecTypeHEVC
                },
                AVVideoWidthKey to NSNumber(int = format.width),
                AVVideoHeightKey to NSNumber(int = format.height),
                // Frames larger than the file's, for a smaller quality, are shrunk to it whole.
                AVVideoScalingModeKey to AVVideoScalingModeResize,
                AVVideoCompressionPropertiesKey to mapOf<Any?, Any?>(
                    AVVideoAverageBitRateKey to NSNumber(int = format.bitRate),
                    AVVideoExpectedSourceFrameRateKey to NSNumber(double = format.frameRate),
                    // A key frame a second, so a player can seek to within one.
                    AVVideoMaxKeyFrameIntervalKey to
                        NSNumber(int = format.frameRate.roundToInt().coerceAtLeast(1)),
                ),
            )
            if (!writer.canApplyOutputSettings(videoSettings, AVMediaTypeVideo)) return null
            val video = AVAssetWriterInput(AVMediaTypeVideo, videoSettings)
            video.expectsMediaDataInRealTime = format.realTime
            if (!writer.canAddInput(video)) return null
            writer.addInput(video)
            val audio = format.audio?.let {
                val settings = mapOf<Any?, Any?>(
                    AVFormatIDKey to NSNumber(unsignedInt = kAudioFormatMPEG4AAC),
                    AVSampleRateKey to NSNumber(double = it.sampleRate.toDouble()),
                    AVNumberOfChannelsKey to NSNumber(int = it.channels),
                    AVEncoderBitRateKey to NSNumber(int = it.bitRate),
                )
                if (!writer.canApplyOutputSettings(settings, AVMediaTypeAudio)) return null
                val input = AVAssetWriterInput(AVMediaTypeAudio, settings)
                input.expectsMediaDataInRealTime = format.realTime
                if (!writer.canAddInput(input)) return null
                writer.addInput(input)
                input
            }
            // Both where Apple's camera writes it and as user data, ©xyz, where other players
            // and ffprobe read it.
            format.location?.let { location ->
                writer.metadata = listOf(
                    AVMetadataIdentifierQuickTimeMetadataLocationISO6709,
                    AVMetadataIdentifierQuickTimeUserDataLocationISO6709,
                ).map { identifier ->
                    AVMutableMetadataItem().apply {
                        setIdentifier(identifier)
                        setValue(NSString.create(string = iso6709(location)))
                    }
                }
            }
            return AvfMovieWriter(path, writer, video, audio, format.realTime)
        }
    }
}

/**
 * [location] as ISO 6709's string, as Photos and players read a video's location: signed
 * latitude and longitude in degrees, the altitude in metres where it's known, and a slash.
 */
internal fun iso6709(location: CaptureLocation): String = buildString {
    append(signed(location.latitude, 2, 4))
    append(signed(location.longitude, 3, 4))
    location.altitudeMeters?.let { append(signed(it, 3, 3)) }
    append('/')
}

/** [value] with its sign, [whole] digits at least before the point and [decimals] after. */
private fun signed(value: Double, whole: Int, decimals: Int): String {
    var scale = 1L
    repeat(decimals) { scale *= 10 }
    val scaled = (abs(value) * scale).roundToLong()
    val integer = (scaled / scale).toString().padStart(whole, '0')
    val fraction = (scaled % scale).toString().padStart(decimals, '0')
    return (if (value < 0) "-" else "+") + integer + "." + fraction
}
