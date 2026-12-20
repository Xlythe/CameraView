@file:OptIn(ExperimentalForeignApi::class)

package com.xlythe.camera.compose

import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.cinterop.UByteVar
import kotlinx.cinterop.addressOf
import kotlinx.cinterop.get
import kotlinx.cinterop.reinterpret
import kotlinx.cinterop.useContents
import kotlinx.cinterop.usePinned
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.runBlocking
import okio.FileSystem
import platform.AVFAudio.AVFormatIDKey
import platform.AVFAudio.AVLinearPCMBitDepthKey
import platform.AVFAudio.AVLinearPCMIsBigEndianKey
import platform.AVFAudio.AVLinearPCMIsFloatKey
import platform.AVFAudio.AVLinearPCMIsNonInterleaved
import platform.AVFAudio.AVNumberOfChannelsKey
import platform.AVFAudio.AVSampleRateKey
import platform.AVFoundation.AVAssetReader
import platform.AVFoundation.AVAssetReaderTrackOutput
import platform.AVFoundation.AVAssetTrack
import platform.AVFoundation.AVMediaTypeAudio
import platform.AVFoundation.AVMediaTypeVideo
import platform.AVFoundation.AVURLAsset
import platform.AVFoundation.loadTracksWithMediaType
import platform.CoreAudioTypes.kAudioFormatLinearPCM
import platform.CoreFoundation.CFRelease
import platform.CoreFoundation.CFRetain
import platform.CoreMedia.CMBlockBufferCopyDataBytes
import platform.CoreMedia.CMBlockBufferGetDataLength
import platform.CoreMedia.CMSampleBufferGetDataBuffer
import platform.CoreMedia.CMSampleBufferGetImageBuffer
import platform.CoreMedia.CMSampleBufferGetPresentationTimeStamp
import platform.CoreMedia.CMSampleBufferRef
import platform.CoreVideo.CVPixelBufferGetBaseAddress
import platform.CoreVideo.CVPixelBufferGetBytesPerRow
import platform.CoreVideo.CVPixelBufferGetHeight
import platform.CoreVideo.CVPixelBufferGetWidth
import platform.CoreVideo.CVPixelBufferLockBaseAddress
import platform.CoreVideo.CVPixelBufferUnlockBaseAddress
import platform.CoreVideo.kCVPixelBufferLock_ReadOnly
import platform.CoreVideo.kCVPixelBufferPixelFormatTypeKey
import platform.CoreVideo.kCVPixelFormatType_32BGRA
import platform.Foundation.CFBridgingRelease
import platform.Foundation.NSNumber
import platform.Foundation.NSProcessInfo
import platform.Foundation.NSURL
import platform.darwin.DISPATCH_TIME_FOREVER
import platform.darwin.dispatch_semaphore_create
import platform.darwin.dispatch_semaphore_signal
import platform.darwin.dispatch_semaphore_wait
import kotlin.math.abs
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/** The video edit contract on AVFoundation, in the simulator, checked by AVAssetReader. */
class IosVideoContractTest : VideoContract() {
    override fun withVideos(test: suspend VideoScene.() -> Unit) {
        val folder = FileSystem.SYSTEM_TEMPORARY_DIRECTORY / "video-contract-${Random.nextLong().toULong()}"
        FileSystem.SYSTEM.createDirectory(folder)
        try {
            runBlocking { IosVideoScene(folder.toString(), this, IosVideos()).test() }
        } finally {
            FileSystem.SYSTEM.deleteRecursively(folder)
        }
    }

    /**
     * A sped-up export sounds the same each time, every beep in its place: AVFoundation's own
     * time-pitch rendered it differently in about one export in ten, now and then putting the
     * beeps 74 or 205 ms late.
     */
    @Test
    fun aSpedUpExportSoundsTheSameEachTime() = withVideos {
        val source = recording("source.mp4")
        val edits = VideoEdits(speed = 2f)
        val first = exportAndLook(source, edits, "twice as fast", sync = false)
        first.assertTimeline(listOf(Part(0.0, 4.0)), speed = 2.0)
        val expected = assertNotNull(first.sound).samples
        val beeps = expectedBeeps(listOf(Part(0.0, 4.0)), speed = 2.0, crossfade = 0.0)
        for (n in 1 until EXPORTS) {
            val target = pathOf("again.mp4")
            exporter.export(source, edits, MediaDestination.File(target)).close()
            val sound = assertNotNull(decode(target) { _, _, _, _ -> }, "export $n has sound")
            val heard = sound.onsets()
            assertEquals(beeps.size, heard.size, "export $n: beeps at $heard")
            assertTrue(heard.zip(beeps).all { (onset, beep) -> abs(onset - beep) < FRAME_SECONDS }, "export $n: beeps at $heard, not $beeps")
            assertContentEquals(expected, sound.samples, "export $n sounds as the first did")
        }
    }

    private companion object {
        /** How many times the sped-up video is exported, enough that one in ten going wrong shows. */
        const val EXPORTS = 40
    }
}

/** Videos on iOS: exported by [platform], decoded by AVAssetReader as a player would. */
internal class IosVideoScene(
    override val folder: String,
    override val scope: CoroutineScope,
    platform: IosVideos,
) : VideoScene() {
    override val exporter = VideoExporter(platform)

    override val platformName: String = "iOS ${NSProcessInfo.processInfo.operatingSystemVersionString} simulator"

    override fun report(line: String) = println("VideoContract: $line")

    override suspend fun decode(
        path: String,
        onFrame: (timeUs: Long, width: Int, height: Int, argb: IntArray) -> Unit,
    ): VideoContract.DecodedSound? {
        val asset = AVURLAsset.URLAssetWithURL(NSURL.fileURLWithPath(path), null)
        val turn = Mp4Info.read(path)?.video?.rotationDegrees ?: 0
        val video = tracksOf(asset, AVMediaTypeVideo).single()
        // Core Video's key is a CFString, which the dictionary takes as an NSString.
        val formatKey = CFBridgingRelease(CFRetain(kCVPixelBufferPixelFormatTypeKey)) as String
        val bgra = mapOf<Any?, Any?>(formatKey to NSNumber(unsignedInt = kCVPixelFormatType_32BGRA))
        read(asset, video, bgra) { buffer ->
            val pixels = CMSampleBufferGetImageBuffer(buffer)!!
            CVPixelBufferLockBaseAddress(pixels, kCVPixelBufferLock_ReadOnly)
            val base = CVPixelBufferGetBaseAddress(pixels)!!.reinterpret<UByteVar>()
            val stride = CVPixelBufferGetBytesPerRow(pixels).toInt()
            val width = CVPixelBufferGetWidth(pixels).toInt()
            val height = CVPixelBufferGetHeight(pixels).toInt()
            val argb = IntArray(width * height) { i ->
                val at = (i / width) * stride + (i % width) * 4
                (0xFF shl 24) or (base[at + 2].toInt() shl 16) or (base[at + 1].toInt() shl 8) or base[at].toInt()
            }
            CVPixelBufferUnlockBaseAddress(pixels, kCVPixelBufferLock_ReadOnly)
            val (w, h, upright) = turned(argb, width, height, turn)
            onFrame(microsOf(buffer), w, h, upright)
        }
        val audio = tracksOf(asset, AVMediaTypeAudio).firstOrNull() ?: return null
        val chunks = mutableListOf<ShortArray>()
        var startUs = -1L
        read(
            asset, audio,
            mapOf<Any?, Any?>(
                AVFormatIDKey to NSNumber(unsignedInt = kAudioFormatLinearPCM),
                AVLinearPCMBitDepthKey to NSNumber(int = 16),
                AVLinearPCMIsFloatKey to NSNumber(bool = false),
                AVLinearPCMIsBigEndianKey to NSNumber(bool = false),
                AVLinearPCMIsNonInterleaved to NSNumber(bool = false),
                AVSampleRateKey to NSNumber(double = RATE.toDouble()),
                AVNumberOfChannelsKey to NSNumber(int = 1),
            ),
        ) { buffer ->
            if (startUs < 0) startUs = microsOf(buffer)
            val block = CMSampleBufferGetDataBuffer(buffer)!!
            val length = CMBlockBufferGetDataLength(block).toInt()
            val shorts = ShortArray(length / 2)
            if (shorts.isNotEmpty()) {
                shorts.usePinned { CMBlockBufferCopyDataBytes(block, 0u, length.toULong(), it.addressOf(0)) }
            }
            chunks += shorts
        }
        val all = ShortArray(chunks.sumOf { it.size })
        var at = 0
        for (chunk in chunks) {
            chunk.copyInto(all, at)
            at += chunk.size
        }
        return VideoContract.DecodedSound(RATE, startUs.coerceAtLeast(0), all)
    }

    /** [argb], [width] by [height], turned [degrees] clockwise to stand upright. */
    private fun turned(argb: IntArray, width: Int, height: Int, degrees: Int): Triple<Int, Int, IntArray> = when (degrees) {
        90 -> Triple(height, width, IntArray(argb.size) { i -> val x = i % height; val y = i / height; argb[(height - 1 - x) * width + y] })
        180 -> Triple(width, height, IntArray(argb.size) { i -> argb[argb.size - 1 - i] })
        270 -> Triple(height, width, IntArray(argb.size) { i -> val x = i % height; val y = i / height; argb[x * width + (width - 1 - y)] })
        else -> Triple(width, height, argb)
    }

    /** [asset]'s tracks of [type], loaded as AVFoundation asks from iOS 15. */
    private fun tracksOf(asset: AVURLAsset, type: String?): List<AVAssetTrack> {
        var tracks: List<AVAssetTrack> = emptyList()
        val done = dispatch_semaphore_create(0)
        asset.loadTracksWithMediaType(type!!) { loaded, _ ->
            tracks = loaded.orEmpty().filterIsInstance<AVAssetTrack>()
            dispatch_semaphore_signal(done)
        }
        dispatch_semaphore_wait(done, DISPATCH_TIME_FOREVER)
        return tracks
    }

    /** Decodes [track] of [asset] as [settings] say, handing each buffer to [each]. */
    private fun read(asset: AVURLAsset, track: AVAssetTrack, settings: Map<Any?, Any?>, each: (CMSampleBufferRef) -> Unit) {
        val reader = AVAssetReader.assetReaderWithAsset(asset, null)!!
        val output = AVAssetReaderTrackOutput.assetReaderTrackOutputWithTrack(track, settings)
        reader.addOutput(output)
        check(reader.startReading()) { "AVAssetReader can't read it: ${reader.error?.localizedDescription}" }
        while (true) {
            val buffer = output.copyNextSampleBuffer() ?: break
            each(buffer)
            CFRelease(buffer)
        }
    }

    /** [buffer]'s presentation time, in microseconds. */
    private fun microsOf(buffer: CMSampleBufferRef): Long =
        CMSampleBufferGetPresentationTimeStamp(buffer).useContents { if (timescale > 0) value * 1_000_000L / timescale else 0 }

    private companion object {
        /** The sound's rate, in samples a second. */
        const val RATE = 48_000
    }
}
