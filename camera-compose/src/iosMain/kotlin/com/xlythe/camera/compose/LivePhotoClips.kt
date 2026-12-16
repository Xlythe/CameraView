@file:OptIn(ExperimentalForeignApi::class)

package com.xlythe.camera.compose

import androidx.compose.ui.geometry.Rect
import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.cinterop.ObjCObjectVar
import kotlinx.cinterop.alloc
import kotlinx.cinterop.memScoped
import kotlinx.cinterop.ptr
import kotlinx.cinterop.useContents
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import okio.FileSystem
import okio.Path.Companion.toPath
import platform.AVFoundation.AVAssetExportPresetHighestQuality
import platform.AVFoundation.AVAssetExportSession
import platform.AVFoundation.AVAssetExportSessionStatusCompleted
import platform.AVFoundation.AVAssetTrack
import platform.AVFoundation.AVFileTypeMPEG4
import platform.AVFoundation.AVMediaTypeVideo
import platform.AVFoundation.AVMutableComposition
import platform.AVFoundation.AVMutableVideoComposition
import platform.AVFoundation.AVMutableVideoCompositionInstruction
import platform.AVFoundation.AVMutableVideoCompositionLayerInstruction
import platform.AVFoundation.AVURLAsset
import platform.AVFoundation.addMutableTrackWithMediaType
import platform.AVFoundation.loadTracksWithMediaType
import platform.AVFoundation.naturalSize
import platform.AVFoundation.nominalFrameRate
import platform.AVFoundation.timeRange
import platform.AVFoundation.videoComposition
import platform.CoreGraphics.CGAffineTransformMake
import platform.CoreGraphics.CGSizeMake
import platform.CoreMedia.CMTimeMake
import platform.CoreMedia.CMTimeRangeMake
import platform.CoreMedia.kCMPersistentTrackID_Invalid
import platform.Foundation.NSError
import platform.Foundation.NSURL
import platform.Foundation.NSUUID
import kotlin.coroutines.resume
import kotlin.math.roundToInt

/**
 * A Live Photo's movie as a motion photo's clip: its video track alone, cut to the part of the
 * frame the viewfinder showed and turned and mirrored as the still is, so the clip shows what the
 * preview did, as every platform's does. That encodes its frames again, as H.264. The sound, which
 * the movie has where the session has a microphone, and its timed metadata are left out: a motion
 * photo's clip is silent on every platform.
 */
internal object LivePhotoClips {
    /** Microseconds in a second. */
    private const val MICROS = 1_000_000.0

    /** The frame rate a movie that doesn't say its own is shown at. */
    private const val DEFAULT_FPS = 30

    /**
     * The clip of the movie at [moviePath], whose still is shown [stillUs] into its timeline, and
     * where in the clip the still is, in microseconds; null where AVFoundation can't read or
     * export it. [crop] is the part of the frame to keep, in frame coordinates of the movie's
     * stored frames, which lie as the sensor's frame does, as the still's stored pixels do; null
     * keeps all of it. [orientation] turns them upright, as it does the still. Leaves no file of
     * its own behind.
     */
    suspend fun clipOf(
        moviePath: String,
        stillUs: Long,
        crop: Rect?,
        orientation: MediaOrientation,
    ): Pair<ByteArray, Long>? {
        val asset = AVURLAsset.URLAssetWithURL(NSURL.fileURLWithPath(moviePath), null)
        val source = videoTrackOf(asset) ?: return null
        val composition = AVMutableComposition()
        val track = composition.addMutableTrackWithMediaType(AVMediaTypeVideo, kCMPersistentTrackID_Invalid)
            ?: return null
        val range = source.timeRange
        val inserted = memScoped {
            val error = alloc<ObjCObjectVar<NSError?>>()
            track.insertTimeRange(range, source, CMTimeMake(0, 600), error.ptr)
        }
        if (!inserted) return null
        val (startUs, lengthUs) = range.useContents {
            val start = if (start.timescale > 0) start.value * MICROS / start.timescale else 0.0
            val length = if (duration.timescale > 0) duration.value * MICROS / duration.timescale else 0.0
            start.toLong() to length.toLong()
        }
        val (width, height) = source.naturalSize.useContents { width.roundToInt() to height.roundToInt() }
        if (width < 2 || height < 2) return null
        // Whole even pixels, as 4:2:0 video's chroma needs.
        val cut = crop?.let { pixelRect(it, width, height, even = true) }
            ?: PixelRect(0, 0, width - width % 2, height - height % 2)
        val turned = orientation.rotationDegrees % 180 != 0
        val outWidth = if (turned) cut.height else cut.width
        val outHeight = if (turned) cut.width else cut.height
        val t = upright(cut, orientation, outWidth)
        val layer = AVMutableVideoCompositionLayerInstruction.videoCompositionLayerInstructionWithAssetTrack(track)
        layer.setTransform(CGAffineTransformMake(t.a, t.b, t.c, t.d, t.tx, t.ty), CMTimeMake(0, 600))
        val instruction = AVMutableVideoCompositionInstruction()
        instruction.setTimeRange(CMTimeRangeMake(CMTimeMake(0, 600), composition.duration))
        instruction.setLayerInstructions(listOf(layer))
        val video = AVMutableVideoComposition()
        video.setRenderSize(CGSizeMake(outWidth.toDouble(), outHeight.toDouble()))
        val fps = source.nominalFrameRate.roundToInt().takeIf { it in 1..240 } ?: DEFAULT_FPS
        video.setFrameDuration(CMTimeMake(1, fps))
        video.setInstructions(listOf(instruction))
        val output = FileSystem.SYSTEM_TEMPORARY_DIRECTORY / "clip-${NSUUID().UUIDString}.mp4"
        try {
            val export = AVAssetExportSession(asset = composition, presetName = AVAssetExportPresetHighestQuality)
            export.setOutputURL(NSURL.fileURLWithPath(output.toString()))
            export.setOutputFileType(AVFileTypeMPEG4)
            export.videoComposition = video
            val done = CompletableDeferred<Unit>()
            export.exportAsynchronouslyWithCompletionHandler { done.complete(Unit) }
            try {
                done.await()
            } catch (e: CancellationException) {
                export.cancelExport()
                withContext(NonCancellable) { done.await() }
                throw e
            }
            if (export.status != AVAssetExportSessionStatusCompleted) return null
            val mp4 = FileSystem.SYSTEM.read(output) { readByteArray() }
            return mp4 to (stillUs - startUs).coerceIn(0, lengthUs)
        } finally {
            FileSystem.SYSTEM.delete(output, mustExist = false)
        }
    }

    /**
     * Takes [cut] of a stored frame to the top left of a frame [outWidth] wide, turned clockwise
     * and then mirrored as [orientation] says, in coordinates whose y goes down.
     */
    private fun upright(cut: PixelRect, orientation: MediaOrientation, outWidth: Int): Affine {
        val w = cut.width.toDouble()
        val h = cut.height.toDouble()
        val toCorner = Affine(1.0, 0.0, 0.0, 1.0, -cut.x.toDouble(), -cut.y.toDouble())
        val turn = when (orientation.rotationDegrees) {
            90 -> Affine(0.0, 1.0, -1.0, 0.0, h, 0.0)
            180 -> Affine(-1.0, 0.0, 0.0, -1.0, w, h)
            270 -> Affine(0.0, -1.0, 1.0, 0.0, 0.0, w)
            else -> Affine(1.0, 0.0, 0.0, 1.0, 0.0, 0.0)
        }
        val mirror = if (orientation.isMirrored) {
            Affine(-1.0, 0.0, 0.0, 1.0, outWidth.toDouble(), 0.0)
        } else {
            Affine(1.0, 0.0, 0.0, 1.0, 0.0, 0.0)
        }
        return toCorner.then(turn).then(mirror)
    }

    /** Deletes the movie at [path], where there is one. */
    fun delete(path: String) = FileSystem.SYSTEM.delete(path.toPath(), mustExist = false)

    /** [asset]'s first video track, or null where it has none. */
    private suspend fun videoTrackOf(asset: AVURLAsset): AVAssetTrack? =
        suspendCancellableCoroutine { continuation ->
            asset.loadTracksWithMediaType(AVMediaTypeVideo!!) { tracks, _ ->
                continuation.resume(tracks.orEmpty().filterIsInstance<AVAssetTrack>().firstOrNull())
            }
        }
}
