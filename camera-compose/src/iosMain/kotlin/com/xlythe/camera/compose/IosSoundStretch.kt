@file:OptIn(ExperimentalForeignApi::class, BetaInteropApi::class)

package com.xlythe.camera.compose

import kotlinx.cinterop.BetaInteropApi
import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.cinterop.ObjCObjectVar
import kotlinx.cinterop.addressOf
import kotlinx.cinterop.alloc
import kotlinx.cinterop.get
import kotlinx.cinterop.memScoped
import kotlinx.cinterop.ptr
import kotlinx.cinterop.set
import kotlinx.cinterop.usePinned
import kotlinx.cinterop.value
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.IO
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import okio.BufferedSink
import okio.FileSystem
import okio.IOException
import okio.Path.Companion.toPath
import okio.buffer
import platform.AVFAudio.AVAudioEngine
import platform.AVFAudio.AVAudioEngineManualRenderingModeOffline
import platform.AVFAudio.AVAudioEngineManualRenderingStatusSuccess
import platform.AVFAudio.AVAudioFormat
import platform.AVFAudio.AVAudioPCMBuffer
import platform.AVFAudio.AVAudioPlayerNode
import platform.AVFAudio.AVAudioUnitTimePitch
import platform.AVFAudio.AVFormatIDKey
import platform.AVFAudio.AVLinearPCMBitDepthKey
import platform.AVFAudio.AVLinearPCMIsBigEndianKey
import platform.AVFAudio.AVLinearPCMIsFloatKey
import platform.AVFAudio.AVLinearPCMIsNonInterleaved
import platform.AVFAudio.AVNumberOfChannelsKey
import platform.AVFAudio.AVSampleRateKey
import platform.AVFoundation.AVAsset
import platform.AVFoundation.AVAssetReader
import platform.AVFoundation.AVAssetReaderAudioMixOutput
import platform.AVFoundation.AVAssetReaderStatusFailed
import platform.AVFoundation.AVAssetTrack
import platform.AVFoundation.AVAudioMix
import platform.CoreAudioTypes.kAudioFormatLinearPCM
import platform.CoreFoundation.CFRelease
import platform.CoreMedia.CMBlockBufferCopyDataBytes
import platform.CoreMedia.CMBlockBufferGetDataLength
import platform.CoreMedia.CMSampleBufferGetDataBuffer
import platform.CoreMedia.CMSampleBufferRef
import platform.Foundation.NSError
import platform.Foundation.NSNumber
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToLong

/**
 * Sound played faster or slower with its pitch kept: AVAudioEngine's time-pitch unit, rendered
 * offline and always fed ahead of what it plays, written to a WAV file. AVFoundation's own
 * time-pitch, in an export session or a reader's audio mix output, renders the same sped-up sound
 * differently from one run to the next, and now and then puts it 70 ms or more behind the
 * picture; rendered here, the same sound comes out each time.
 */
internal object IosSoundStretch {
    /** The rate the sound is rendered at, in frames a second. */
    private const val RATE = 48_000.0

    /** The channels the sound is rendered in. */
    private const val CHANNELS = 2

    /** How many frames the engine renders at a time. */
    private const val SLICE = 4096

    /**
     * Writes [tracks] of [asset], mixed by [mix] as they play at their own speed, played [speed]
     * times as fast for [lengthUs] microseconds, to a 16-bit WAV file at [path]. Renders on the
     * IO dispatcher, and stops between slices once cancelled.
     */
    suspend fun write(asset: AVAsset, tracks: List<AVAssetTrack>, mix: AVAudioMix?, speed: Double, lengthUs: Long, path: String) =
        withContext(Dispatchers.IO) { render(asset, tracks, mix, speed, lengthUs, path) }

    /** Does [write]'s work, on the caller's thread. */
    private suspend fun render(asset: AVAsset, tracks: List<AVAssetTrack>, mix: AVAudioMix?, speed: Double, lengthUs: Long, path: String) {
        val reader = memScoped {
            val error = alloc<ObjCObjectVar<NSError?>>()
            AVAssetReader(asset, error.ptr) ?: throw IOException("Can't read the sound: ${error.value?.localizedDescription}")
        }
        val output = AVAssetReaderAudioMixOutput.assetReaderAudioMixOutputWithAudioTracks(
            tracks,
            mapOf<Any?, Any?>(
                AVFormatIDKey to NSNumber(unsignedInt = kAudioFormatLinearPCM),
                AVLinearPCMBitDepthKey to NSNumber(int = 32),
                AVLinearPCMIsFloatKey to NSNumber(bool = true),
                AVLinearPCMIsBigEndianKey to NSNumber(bool = false),
                AVLinearPCMIsNonInterleaved to NSNumber(bool = false),
                AVSampleRateKey to NSNumber(double = RATE),
                AVNumberOfChannelsKey to NSNumber(int = CHANNELS),
            ),
        )
        output.audioMix = mix
        reader.addOutput(output)
        if (!reader.startReading()) throw IOException("Can't read the sound: ${reader.error?.localizedDescription}")

        val format = AVAudioFormat(standardFormatWithSampleRate = RATE, channels = CHANNELS.toUInt())
        val engine = AVAudioEngine()
        try {
            val player = AVAudioPlayerNode()
            val pitch = AVAudioUnitTimePitch()
            pitch.rate = speed.toFloat()
            engine.attachNode(player)
            engine.attachNode(pitch)
            engine.connect(player, pitch, format)
            engine.connect(pitch, engine.mainMixerNode, format)
            memScoped {
                val error = alloc<ObjCObjectVar<NSError?>>()
                if (!engine.enableManualRenderingMode(AVAudioEngineManualRenderingModeOffline, format, SLICE.toUInt(), error.ptr) ||
                    !engine.startAndReturnError(error.ptr)
                ) {
                    throw IOException("Can't render the sound: ${error.value?.localizedDescription}")
                }
            }
            player.play()
            val rendered = AVAudioPCMBuffer(engine.manualRenderingFormat, SLICE.toUInt())
            val wanted = (lengthUs * RATE / 1_000_000).roundToLong()
            // The unit holds its output back by its latency; that much is dropped from the start.
            var skip = (pitch.latency * RATE).roundToLong()
            // Enough sound stays scheduled that the unit never runs short and plays silence.
            val ahead = (4 * SLICE * max(1.0, speed)).roundToLong()
            var scheduled = 0L
            var renderedFrames = 0L
            var written = 0L
            var ended = false
            Wav(path, wanted).use { wav ->
                while (written < wanted) {
                    currentCoroutineContext().ensureActive()
                    while (!ended && scheduled < ((renderedFrames + SLICE) * speed).roundToLong() + ahead) {
                        val buffer = output.copyNextSampleBuffer()
                        if (buffer == null) {
                            ended = true
                        } else {
                            try {
                                scheduled += schedule(player, format, buffer)
                            } finally {
                                CFRelease(buffer)
                            }
                        }
                    }
                    memScoped {
                        val error = alloc<ObjCObjectVar<NSError?>>()
                        val status = engine.renderOffline(SLICE.toUInt(), rendered, error.ptr)
                        if (status != AVAudioEngineManualRenderingStatusSuccess) {
                            throw IOException("Can't render the sound: ${error.value?.localizedDescription ?: status}")
                        }
                    }
                    val frames = rendered.frameLength.toLong()
                    renderedFrames += frames
                    val from = min(skip, frames)
                    skip -= from
                    val take = min(frames - from, wanted - written)
                    wav.write(rendered, from.toInt(), take.toInt())
                    written += take
                }
            }
            if (reader.status == AVAssetReaderStatusFailed) {
                throw IOException("Can't read the sound: ${reader.error?.localizedDescription}")
            }
        } finally {
            engine.stop()
            reader.cancelReading()
        }
    }

    /** Schedules [buffer]'s interleaved frames on [player] in [format]; returns how many. */
    private fun schedule(player: AVAudioPlayerNode, format: AVAudioFormat, buffer: CMSampleBufferRef): Long {
        val block = CMSampleBufferGetDataBuffer(buffer) ?: return 0
        val length = CMBlockBufferGetDataLength(block).toInt()
        val frames = length / (4 * CHANNELS)
        if (frames == 0) return 0
        val interleaved = FloatArray(frames * CHANNELS)
        interleaved.usePinned { CMBlockBufferCopyDataBytes(block, 0u, (frames * CHANNELS * 4).toULong(), it.addressOf(0)) }
        val pcm = AVAudioPCMBuffer(format, frames.toUInt())
        pcm.frameLength = frames.toUInt()
        val channels = pcm.floatChannelData!!
        for (channel in 0 until CHANNELS) {
            val samples = channels[channel]!!
            for (frame in 0 until frames) samples[frame] = interleaved[frame * CHANNELS + channel]
        }
        player.scheduleBuffer(pcm, completionHandler = null)
        return frames.toLong()
    }

    /** A 16-bit WAV file of [frames] frames at [path], whose length is known before it's written. */
    private class Wav(path: String, frames: Long) : AutoCloseable {
        /** Where the samples go. */
        private val sink: BufferedSink = FileSystem.SYSTEM.sink(path.toPath()).buffer()

        init {
            val bytes = frames * CHANNELS * 2
            sink.writeUtf8("RIFF").writeIntLe((36 + bytes).toInt()).writeUtf8("WAVE")
            sink.writeUtf8("fmt ").writeIntLe(16).writeShortLe(1).writeShortLe(CHANNELS)
                .writeIntLe(RATE.toInt()).writeIntLe(RATE.toInt() * CHANNELS * 2).writeShortLe(CHANNELS * 2).writeShortLe(16)
            sink.writeUtf8("data").writeIntLe(bytes.toInt())
        }

        /** Writes [count] frames of [buffer] from [from] on. */
        fun write(buffer: AVAudioPCMBuffer, from: Int, count: Int) {
            val channels = buffer.floatChannelData!!
            for (frame in from until from + count) {
                for (channel in 0 until CHANNELS) {
                    val value = channels[channel]!![frame].coerceIn(-1f, 1f)
                    sink.writeShortLe((value * Short.MAX_VALUE).toInt())
                }
            }
        }

        override fun close() = sink.close()
    }
}
