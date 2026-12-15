@file:OptIn(ExperimentalForeignApi::class, BetaInteropApi::class)

package com.xlythe.camera.compose

import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import kotlinx.cinterop.BetaInteropApi
import kotlinx.cinterop.CValue
import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.cinterop.ObjCObjectVar
import kotlinx.cinterop.alloc
import kotlinx.cinterop.memScoped
import kotlinx.cinterop.ptr
import kotlinx.cinterop.readValue
import kotlinx.cinterop.useContents
import kotlinx.cinterop.value
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import okio.IOException
import platform.AVFoundation.AVAsset
import platform.AVFoundation.AVAssetExportPresetHEVCHighestQuality
import platform.AVFoundation.AVAssetExportPresetHighestQuality
import platform.AVFoundation.AVAssetExportSession
import platform.AVFoundation.AVAssetExportSessionStatusCancelled
import platform.AVFoundation.AVAssetExportSessionStatusCompleted
import platform.AVFoundation.AVAssetTrack
import platform.AVFoundation.AVAudioTimePitchAlgorithmSpectral
import platform.AVFoundation.AVErrorDiskFull
import platform.AVFoundation.AVFileTypeMPEG4
import platform.AVFoundation.AVMediaTypeAudio
import platform.AVFoundation.AVMediaTypeVideo
import platform.AVFoundation.AVMutableAudioMix
import platform.AVFoundation.AVMutableAudioMixInputParameters
import platform.AVFoundation.AVMutableComposition
import platform.AVFoundation.AVMutableCompositionTrack
import platform.AVFoundation.AVMutableVideoComposition
import platform.AVFoundation.AVMutableVideoCompositionInstruction
import platform.AVFoundation.AVMutableVideoCompositionLayerInstruction
import platform.AVFoundation.AVOutputSettingsAssistant
import platform.AVFoundation.AVOutputSettingsPresetHEVC1920x1080
import platform.AVFoundation.AVURLAsset
import platform.AVFoundation.addMutableTrackWithMediaType
import platform.AVFoundation.audioMix
import platform.AVFoundation.audioTimePitchAlgorithm
import platform.AVFoundation.loadTracksWithMediaType
import platform.AVFoundation.scaleTimeRange
import platform.AVFoundation.timeRange
import platform.AVFoundation.videoComposition
import platform.CoreGraphics.CGAffineTransformMake
import platform.CoreGraphics.CGRectMake
import platform.CoreGraphics.CGSizeMake
import platform.CoreMedia.CMTime
import platform.CoreMedia.CMTimeRange
import platform.CoreMedia.CMTimeGetSeconds
import platform.CoreMedia.CMTimeMake
import platform.CoreMedia.CMTimeRangeMake
import platform.CoreMedia.kCMPersistentTrackID_Invalid
import platform.Foundation.NSCocoaErrorDomain
import platform.Foundation.NSError
import platform.Foundation.NSFileManager
import platform.Foundation.NSFileWriteOutOfSpaceError
import platform.Foundation.NSURL
import kotlin.coroutines.resume
import kotlin.math.min
import kotlin.math.roundToInt
import kotlin.math.roundToLong

/**
 * Videos edited with AVFoundation: each recording's part put in a composition at its place,
 * the composition slowed or sped up as a whole, its frames turned, cropped and sized by a video
 * composition, its sound mixed by an audio mix, and the lot written by an export session with
 * the pitch kept.
 */
internal class IosVideos(
    override val io: MediaIo = MediaIo(),
) : VideoPlatform {
    override suspend fun codecs(): Set<VideoCodec> {
        // Every iPhone and iPad encodes H.264. The assistant offers HEVC's presets only where
        // the device encodes it.
        val hevc = AVOutputSettingsAssistant.availableOutputSettingsPresets().contains(AVOutputSettingsPresetHEVC1920x1080)
        return if (hevc) setOf(VideoCodec.H264, VideoCodec.HEVC) else setOf(VideoCodec.H264)
    }

    override suspend fun export(job: VideoJob, path: String, progress: (Float) -> Unit): MediaOrientation {
        val infos = job.recordings.map { Mp4Info.read(it.path) }
        val videos = infos.map { it?.video ?: throw MediaException(MediaFailure.NotImplemented) }
        val timeline = try {
            VideoTimeline.of(job, infos.map { VideoGeometry.playLengthUs(it!!) })
        } catch (e: IllegalArgumentException) {
            throw MediaException(MediaFailure.NotImplemented, e)
        }
        val geometry = VideoGeometry.of(job.edits, videos)
        val recordings = job.recordings.map { tracksOf(it.path) }
        if (recordings.any { it.video == null }) throw MediaException(MediaFailure.NotImplemented)
        val replacement = job.replacement?.let { soundOf(it) }
        val music = job.music?.let { soundOf(it) }

        val composition = AVMutableComposition()
        val speed = timeline.speed
        // Two tracks of each kind, taken in turn, so that a crossfade's parts overlap.
        val videoTracks = List(2) { composition.track(AVMediaTypeVideo) }
        val keepsSound = job.edits.sound.keepsRecorded
        val soundTracks = if (keepsSound) List(2) { composition.track(AVMediaTypeAudio) } else emptyList()
        val ends = LongArray(4)
        for ((i, placed) in timeline.parts.withIndex()) {
            // Laid out at the recordings' own speed first; the whole is scaled to the edit's after.
            val at = (placed.outputStartUs * speed).roundToLong()
            val range = range(placed.startUs, placed.endUs - placed.startUs)
            videoTracks[i % 2].insert(range, recordings[i].video!!, at, ends, i % 2)
            val sound = recordings[i].audio
            if (keepsSound && sound != null) soundTracks[i % 2].insert(range, sound, at, ends, 2 + i % 2)
        }
        val unscaledUs = (timeline.lengthUs * speed).roundToLong()
        if (speed != 1.0) composition.scaleTimeRange(range(0, unscaledUs), time(timeline.lengthUs))
        val totalUs = timeline.lengthUs

        val mixes = mutableListOf<AVMutableAudioMixInputParameters>()
        if (keepsSound) {
            for ((t, track) in soundTracks.withIndex()) {
                val parameters = AVMutableAudioMixInputParameters.audioMixInputParametersWithTrack(track)
                for ((i, placed) in timeline.parts.withIndex()) {
                    if (i % 2 != t || timeline.crossfadeUs <= 0) continue
                    if (i > 0) parameters.setVolumeRampFromStartVolume(0f, 1f, range(placed.outputStartUs, timeline.crossfadeUs))
                    if (i < timeline.parts.size - 1) {
                        val fade = placed.outputStartUs + placed.lengthUs - timeline.crossfadeUs
                        parameters.setVolumeRampFromStartVolume(1f, 0f, range(fade, timeline.crossfadeUs))
                    }
                }
                mixes += parameters
            }
        }
        replacement?.let { composition.track(AVMediaTypeAudio).loop(it, totalUs) }
        music?.let { sound ->
            val track = composition.track(AVMediaTypeAudio)
            track.loop(sound, totalUs)
            val parameters = AVMutableAudioMixInputParameters.audioMixInputParametersWithTrack(track)
            parameters.setVolume(job.edits.sound.musicVolume, time(0))
            mixes += parameters
        }

        val fps = VideoGeometry.framesPerSecond(videos.first())
        val video = AVMutableVideoComposition()
        video.setRenderSize(CGSizeMake(geometry.width.toDouble(), geometry.height.toDouble()))
        // Slowed frames are shown for longer, not made up.
        // An exact fraction of a second, or a frame too many is shown at the end.
        video.setFrameDuration(CMTimeMake(1000, (fps * min(speed, 1.0) * 1000).roundToInt()))
        val endUs = (CMTimeGetSeconds(composition.duration) * MICROS).roundToLong()
        video.setInstructions(instructions(timeline, geometry, videoTracks, endUs))

        val output = NSURL.fileURLWithPath(path)
        NSFileManager.defaultManager.removeItemAtURL(output, null)
        val preset = if (job.codec == VideoCodec.HEVC) AVAssetExportPresetHEVCHighestQuality else AVAssetExportPresetHighestQuality
        val session = AVAssetExportSession(asset = composition, presetName = preset)
        session.setOutputURL(output)
        session.setOutputFileType(AVFileTypeMPEG4)
        session.videoComposition = video
        if (mixes.isNotEmpty()) session.audioMix = AVMutableAudioMix().apply { setInputParameters(mixes) }
        session.audioTimePitchAlgorithm = AVAudioTimePitchAlgorithmSpectral
        // The time-pitch tail can run past the edit; the export stops where the edit does.
        session.timeRange = range(0, totalUs)
        run(session, progress)
        return MediaOrientation.NORMAL
    }

    /** Runs [session], reporting its progress, and waits for it to stop however it ends. */
    private suspend fun run(session: AVAssetExportSession, progress: (Float) -> Unit) = coroutineScope {
        val done = CompletableDeferred<Unit>()
        val reporter = launch {
            while (isActive) {
                progress(session.progress)
                delay(PROGRESS_MILLIS)
            }
        }
        session.exportAsynchronouslyWithCompletionHandler { done.complete(Unit) }
        try {
            done.await()
        } catch (e: CancellationException) {
            session.cancelExport()
            // The session may still be writing; what it leaves is deleted once it stops.
            withContext(NonCancellable) { done.await() }
            throw e
        } finally {
            reporter.cancel()
        }
        when (session.status) {
            AVAssetExportSessionStatusCompleted -> Unit
            AVAssetExportSessionStatusCancelled -> throw CancellationException("The export was cancelled")
            else -> throw failureOf(session.error)
        }
    }

    /** The instructions that show each part, turned, cropped and sized, crossfading between them. */
    private fun instructions(
        timeline: VideoTimeline,
        geometry: VideoGeometry,
        tracks: List<AVMutableCompositionTrack>,
        endUs: Long,
    ): List<AVMutableVideoCompositionInstruction> {
        val fade = timeline.crossfadeUs
        val last = timeline.parts.size - 1
        val instructions = mutableListOf<AVMutableVideoCompositionInstruction>()
        fun add(fromUs: Long, toUs: Long, layers: List<AVMutableVideoCompositionLayerInstruction>) {
            if (toUs <= fromUs) return
            instructions += AVMutableVideoCompositionInstruction().apply {
                setTimeRange(range(fromUs, toUs - fromUs))
                setLayerInstructions(layers)
            }
        }
        fun layer(i: Int, atUs: Long) =
            AVMutableVideoCompositionLayerInstruction.videoCompositionLayerInstructionWithAssetTrack(tracks[i % 2]).apply {
                shape(this, geometry, geometry.parts[i], atUs)
            }
        for ((i, placed) in timeline.parts.withIndex()) {
            val from = placed.outputStartUs + if (i > 0) fade else 0
            val to = if (i < last) placed.outputStartUs + placed.lengthUs - fade else endUs
            add(from, to, listOf(layer(i, from)))
            if (i < last && fade > 0) {
                // The part ending lies over the next and fades out.
                val outgoing = layer(i, to).apply { setOpacityRampFromStartOpacity(1f, 0f, range(to, fade)) }
                add(to, to + fade, listOf(outgoing, layer(i + 1, to)))
            }
        }
        return instructions
    }

    /**
     * Turns [part]'s stored frames, crops them and fits them in the edited video's size, from
     * [atUs] on.
     */
    private fun shape(layer: AVMutableVideoCompositionLayerInstruction, geometry: VideoGeometry, part: VideoGeometry.Part, atUs: Long) {
        val w = part.storedWidth.toDouble()
        val h = part.storedHeight.toDouble()
        // Each turn is clockwise, in coordinates whose y goes down.
        val turn = when (part.turn) {
            90 -> Affine(0.0, 1.0, -1.0, 0.0, h, 0.0)
            180 -> Affine(-1.0, 0.0, 0.0, -1.0, w, h)
            270 -> Affine(0.0, -1.0, 1.0, 0.0, 0.0, w)
            else -> Affine(1.0, 0.0, 0.0, 1.0, 0.0, 0.0)
        }
        val (left, top) = part.crop[0] to part.crop[1]
        val width = part.croppedWidth.toDouble()
        val height = part.croppedHeight.toDouble()
        val scale = min(geometry.width / width, geometry.height / height)
        val dx = (geometry.width - width * scale) / 2
        val dy = (geometry.height - height * scale) / 2
        val fit = Affine(scale, 0.0, 0.0, scale, dx - left * scale, dy - top * scale)
        val t = turn.then(fit)
        val time = time(atUs)
        layer.setTransform(CGAffineTransformMake(t.a, t.b, t.c, t.d, t.tx, t.ty), time)
        // The crop, in the stored frame, so nothing beside it shows where a part is fitted inside.
        val corners = listOf(
            stored(part, left.toDouble(), top.toDouble()),
            stored(part, left + width, top + height),
        )
        val x = corners.minOf { it.first }
        val y = corners.minOf { it.second }
        layer.setCropRectangle(
            CGRectMake(x, y, corners.maxOf { it.first } - x, corners.maxOf { it.second } - y),
            time,
        )
    }

    /** Where the point ([x], [y]) of [part]'s turned frame is in its stored frame. */
    private fun stored(part: VideoGeometry.Part, x: Double, y: Double): Pair<Double, Double> {
        val w = part.storedWidth.toDouble()
        val h = part.storedHeight.toDouble()
        return when (part.turn) {
            90 -> y to h - x
            180 -> w - x to h - y
            270 -> w - y to x
            else -> x to y
        }
    }

    /** A recording's tracks. */
    private class Tracks(
        /** Its first video track, or null where it has none. */
        val video: AVAssetTrack?,
        /** Its first sound track, or null where it has none. */
        val audio: AVAssetTrack?,
    )

    /** A sound file's sound and how long it plays. */
    private class Sound(
        /** Its first sound track. */
        val track: AVAssetTrack,
        /** How long it plays, in microseconds. */
        val lengthUs: Long,
    )

    /** The tracks of the file at [path]. */
    private suspend fun tracksOf(path: String): Tracks {
        val asset = AVURLAsset.URLAssetWithURL(NSURL.fileURLWithPath(path), null)
        return Tracks(load(asset, AVMediaTypeVideo).firstOrNull(), load(asset, AVMediaTypeAudio).firstOrNull())
    }

    /** The sound of the file at [path]. */
    private suspend fun soundOf(path: String): Sound {
        val asset = AVURLAsset.URLAssetWithURL(NSURL.fileURLWithPath(path), null)
        val track = load(asset, AVMediaTypeAudio).firstOrNull() ?: throw MediaException(MediaFailure.NotImplemented)
        val lengthUs = track.timeRange.useDuration()
        if (lengthUs <= 0) throw MediaException(MediaFailure.NotImplemented)
        return Sound(track, lengthUs)
    }

    /** [asset]'s tracks of [type], loaded as AVFoundation asks from iOS 15. */
    private suspend fun load(asset: AVAsset, type: String?): List<AVAssetTrack> =
        suspendCancellableCoroutine { continuation ->
            asset.loadTracksWithMediaType(type!!) { tracks, _ ->
                continuation.resume(tracks.orEmpty().filterIsInstance<AVAssetTrack>())
            }
        }

    /** A new track of [type]. */
    private fun AVMutableComposition.track(type: String?): AVMutableCompositionTrack =
        addMutableTrackWithMediaType(type, kCMPersistentTrackID_Invalid)
            ?: throw MediaException(MediaFailure.IoError)

    /**
     * Puts [range] of [source] at [atUs], with silence or nothing shown before it back to where
     * this track's last part ended, which [ends] keeps at [slot].
     */
    private fun AVMutableCompositionTrack.insert(
        range: CValue<CMTimeRange>,
        source: AVAssetTrack,
        atUs: Long,
        ends: LongArray,
        slot: Int,
    ) {
        if (atUs > ends[slot]) insertEmptyTimeRange(range(ends[slot], atUs - ends[slot]))
        memScoped {
            val error = alloc<ObjCObjectVar<NSError?>>()
            if (!insertTimeRange(range, source, time(atUs), error.ptr)) {
                throw IOException("Can't add a part: ${error.value?.localizedDescription}")
            }
        }
        ends[slot] = atUs + range.useDuration()
    }

    /** Fills this track with [sound] over and over for [lengthUs]. */
    private fun AVMutableCompositionTrack.loop(sound: Sound, lengthUs: Long) {
        var at = 0L
        memScoped {
            val error = alloc<ObjCObjectVar<NSError?>>()
            while (at < lengthUs) {
                val take = min(sound.lengthUs, lengthUs - at)
                val start = sound.track.timeRange.useStart()
                if (!insertTimeRange(range(start, take), sound.track, time(at), error.ptr)) {
                    throw IOException("Can't add the sound: ${error.value?.localizedDescription}")
                }
                at += take
            }
        }
    }

    /** A two-dimensional affine transform, as Core Graphics applies it. */
    private class Affine(val a: Double, val b: Double, val c: Double, val d: Double, val tx: Double, val ty: Double) {
        /** This, then [next]. */
        fun then(next: Affine) = Affine(
            next.a * a + next.c * b,
            next.b * a + next.d * b,
            next.a * c + next.c * d,
            next.b * c + next.d * d,
            next.a * tx + next.c * ty + next.tx,
            next.b * tx + next.d * ty + next.ty,
        )
    }

    private companion object {
        /** Microseconds in a second, the time scale used throughout. */
        const val MICROS = 1_000_000.0

        /** How often progress is reported. */
        const val PROGRESS_MILLIS = 50L

        fun time(us: Long): CValue<CMTime> = CMTimeMake(us, MICROS.toInt())

        fun range(startUs: Long, lengthUs: Long) = CMTimeRangeMake(time(startUs), time(lengthUs))

        fun CValue<CMTimeRange>.useDuration(): Long =
            useContents { (CMTimeGetSeconds(duration.readValue()) * MICROS).roundToLong() }

        fun CValue<CMTimeRange>.useStart(): Long =
            useContents { (CMTimeGetSeconds(start.readValue()) * MICROS).roundToLong() }

        /** The failure an export's [error] means. */
        fun failureOf(error: NSError?): MediaException {
            val full = (error?.code == AVErrorDiskFull) ||
                (error?.domain == NSCocoaErrorDomain && error?.code == NSFileWriteOutOfSpaceError)
            return MediaException(
                if (full) MediaFailure.StorageFull else MediaFailure.IoError,
                IOException(error?.localizedDescription ?: "The export failed"),
            )
        }
    }
}

@Composable
internal actual fun rememberPlatformVideos(): VideoPlatform = remember { IosVideos(MediaIo(library = PhotosLibrary())) }
