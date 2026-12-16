@file:OptIn(ExperimentalForeignApi::class)

package com.xlythe.camera.compose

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
import platform.AVFoundation.AVAssetExportPresetPassthrough
import platform.AVFoundation.AVAssetExportSession
import platform.AVFoundation.AVAssetExportSessionStatusCompleted
import platform.AVFoundation.AVAssetTrack
import platform.AVFoundation.AVFileTypeMPEG4
import platform.AVFoundation.AVMediaTypeVideo
import platform.AVFoundation.AVMutableComposition
import platform.AVFoundation.AVURLAsset
import platform.AVFoundation.addMutableTrackWithMediaType
import platform.AVFoundation.loadTracksWithMediaType
import platform.AVFoundation.preferredTransform
import platform.AVFoundation.timeRange
import platform.CoreMedia.CMTimeMake
import platform.CoreMedia.kCMPersistentTrackID_Invalid
import platform.Foundation.NSError
import platform.Foundation.NSURL
import platform.Foundation.NSUUID
import kotlin.coroutines.resume

/**
 * A Live Photo's movie as a motion photo's clip: its video track alone, moved from QuickTime into
 * MP4 by AVFoundation's passthrough export, so no frame is encoded again, and turned as the movie's
 * track is. The sound, which the movie has where the session has a microphone, and its timed
 * metadata are left out: a motion photo's clip is silent on every platform.
 */
internal object LivePhotoClips {
    /** Microseconds in a second. */
    private const val MICROS = 1_000_000.0

    /**
     * The clip of the movie at [moviePath], whose still is shown [stillUs] into its timeline, and
     * where in the clip the still is, in microseconds; null where AVFoundation can't read or
     * export it. Leaves no file of its own behind.
     */
    suspend fun clipOf(moviePath: String, stillUs: Long): Pair<ByteArray, Long>? {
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
        track.preferredTransform = source.preferredTransform
        val (startUs, lengthUs) = range.useContents {
            val start = if (start.timescale > 0) start.value * MICROS / start.timescale else 0.0
            val length = if (duration.timescale > 0) duration.value * MICROS / duration.timescale else 0.0
            start.toLong() to length.toLong()
        }
        val output = FileSystem.SYSTEM_TEMPORARY_DIRECTORY / "clip-${NSUUID().UUIDString}.mp4"
        try {
            val export = AVAssetExportSession(asset = composition, presetName = AVAssetExportPresetPassthrough)
            export.setOutputURL(NSURL.fileURLWithPath(output.toString()))
            export.setOutputFileType(AVFileTypeMPEG4)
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
