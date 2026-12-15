package com.xlythe.camera.compose

import androidx.compose.ui.geometry.Rect
import kotlinx.coroutines.test.runTest
import okio.FileSystem
import okio.Path
import okio.Path.Companion.toPath
import okio.SYSTEM
import kotlin.random.Random
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

/**
 * The shared part of video editing: what edits accept, where a timeline puts each part, the size
 * the geometry gives, and what the exporter asks of a platform, against one that records the job.
 */
class VideoEditsTest {
    /** A folder of the test's own. */
    private val folder: Path = (FileSystem.SYSTEM_TEMPORARY_DIRECTORY / "video-edits-test-${Random.nextLong().toULong()}")
        .also { FileSystem.SYSTEM.createDirectories(it, mustCreate = true) }

    @AfterTest
    fun deleteFolder() {
        FileSystem.SYSTEM.deleteRecursively(folder)
    }

    // Edits.

    @Test
    fun editsRefuseWhatNoPlatformCanDo() {
        assertFailsWith<IllegalArgumentException> { VideoEdits(start = (-1).seconds) }
        assertFailsWith<IllegalArgumentException> { VideoEdits(start = 2.seconds, end = 1.seconds) }
        assertFailsWith<IllegalArgumentException> { VideoEdits(speed = 0.2f) }
        assertFailsWith<IllegalArgumentException> { VideoEdits(speed = 5f) }
        assertFailsWith<IllegalArgumentException> { VideoEdits(rotationDegrees = 45) }
        assertFailsWith<IllegalArgumentException> { VideoEdits(crop = Rect(-0.1f, 0f, 1f, 1f)) }
        assertFailsWith<IllegalArgumentException> { VideoEdits(crop = Rect(0.5f, 0f, 0.5f, 1f)) }
        assertFailsWith<IllegalArgumentException> { VideoEdits(height = 63) }
        assertFailsWith<IllegalArgumentException> { VideoEdits(crossfade = (-1).milliseconds) }
        assertFailsWith<IllegalArgumentException> { VideoSound(musicVolume = 1.5f) }
        assertFailsWith<IllegalArgumentException> { VideoClip(media(), start = 3.seconds, end = 2.seconds) }
    }

    @Test
    fun editsAcceptTheirLimits() {
        VideoEdits(speed = VideoEdits.MIN_SPEED, height = VideoEdits.MIN_HEIGHT, crop = Rect(0f, 0f, 1f, 1f))
        VideoEdits(speed = VideoEdits.MAX_SPEED, rotationDegrees = 270)
    }

    @Test
    fun aCopyChangesOnlyWhatItNames() {
        val edits = VideoEdits(start = 1.seconds, speed = 2f, rotationDegrees = 90)
        val copy = edits.copy(speed = 0.5f)
        assertEquals(VideoEdits(start = 1.seconds, speed = 0.5f, rotationDegrees = 90), copy)
    }

    // Timeline.

    @Test
    fun aPartEndsWhereItsRecordingDoes() {
        val timeline = timelineOf(VideoEdits(start = 1.seconds), 4_000_000)
        val part = timeline.parts.single()
        assertEquals(1_000_000L to 4_000_000L, part.startUs to part.endUs)
        assertEquals(3_000_000L, timeline.lengthUs)
    }

    @Test
    fun speedScalesThePartsLength() {
        assertEquals(2_000_000L, timelineOf(VideoEdits(speed = 2f), 4_000_000).lengthUs)
        assertEquals(8_000_000L, timelineOf(VideoEdits(speed = 0.5f), 4_000_000).lengthUs)
    }

    @Test
    fun aCrossfadeOverlapsTheParts() {
        val edits = VideoEdits(end = 2.seconds, clips = listOf(VideoClip(media(), end = 2.seconds)), crossfade = 300.milliseconds)
        val timeline = timelineOf(edits, 4_000_000, 4_000_000)
        assertEquals(300_000L, timeline.crossfadeUs)
        assertEquals(listOf(0L, 1_700_000L), timeline.parts.map { it.outputStartUs })
        assertEquals(3_700_000L, timeline.lengthUs)
    }

    @Test
    fun aCrossfadeLastsAtMostHalfTheShortestPart() {
        val edits = VideoEdits(clips = listOf(VideoClip(media(), end = 400.milliseconds)), crossfade = 1.seconds)
        assertEquals(200_000L, timelineOf(edits, 4_000_000, 4_000_000).crossfadeUs)
    }

    @Test
    fun oneRecordingHasNothingToFadeInto() {
        assertEquals(0L, timelineOf(VideoEdits(crossfade = 1.seconds), 4_000_000).crossfadeUs)
    }

    @Test
    fun aPartStartingPastItsRecordingsEndIsRefused() {
        assertFailsWith<IllegalArgumentException> { timelineOf(VideoEdits(start = 5.seconds), 4_000_000) }
    }

    // Geometry.

    @Test
    fun aQuarterTurnSwapsTheSides() {
        val geometry = VideoGeometry.of(VideoEdits(rotationDegrees = 90), listOf(track(320, 240)))
        assertEquals(240 to 320, geometry.width to geometry.height)
        assertEquals(90, geometry.parts.single().turn)
    }

    @Test
    fun aRecordingsOwnTurnAddsToTheEdits() {
        val geometry = VideoGeometry.of(VideoEdits(rotationDegrees = 90), listOf(track(320, 240, rotationDegrees = 90)))
        assertEquals(320 to 240, geometry.width to geometry.height)
        assertEquals(180, geometry.parts.single().turn)
    }

    @Test
    fun aCropKeepsWholePairsOfPixels() {
        val geometry = VideoGeometry.of(VideoEdits(crop = Rect(0.1f, 0.1f, 0.9f, 0.9f)), listOf(track(320, 240)))
        assertEquals(listOf(32, 24, 32, 24), geometry.parts.single().crop.toList())
        assertEquals(256 to 192, geometry.width to geometry.height)
    }

    @Test
    fun aHeightScalesTheWidthToAnEvenSize() {
        assertEquals(160 to 120, VideoGeometry.of(VideoEdits(height = 120), listOf(track(320, 240))).let { it.width to it.height })
        assertEquals(134 to 100, VideoGeometry.of(VideoEdits(height = 100), listOf(track(320, 240))).let { it.width to it.height })
    }

    @Test
    fun aCropIsOfTheTurnedPicture() {
        val edits = VideoEdits(rotationDegrees = 270, crop = Rect(0f, 0.5f, 1f, 1f), height = 120)
        val geometry = VideoGeometry.of(edits, listOf(track(320, 240)))
        assertEquals(listOf(0, 160, 0, 0), geometry.parts.single().crop.toList())
        assertEquals(180 to 120, geometry.width to geometry.height)
    }

    @Test
    fun everyPartTakesTheFirstPartsSize() {
        val geometry = VideoGeometry.of(VideoEdits(clips = listOf(VideoClip(media()))), listOf(track(320, 240), track(1920, 1080)))
        assertEquals(320 to 240, geometry.width to geometry.height)
        assertEquals(1920, geometry.parts[1].storedWidth)
    }

    @Test
    fun aFrameRateOutOfReasonIsThirty() {
        assertEquals(30, VideoGeometry.framesPerSecond(track(320, 240, sampleCount = 0)))
        assertEquals(60, VideoGeometry.framesPerSecond(track(320, 240, sampleCount = 240)))
    }

    // Exporter.

    @Test
    fun noCodecAskedForIsH264() = runTest {
        val platform = RecordingVideos(setOf(VideoCodec.HEVC, VideoCodec.H264))
        VideoExporter(platform).export(recording(), VideoEdits(), destination()).close()
        assertEquals(VideoCodec.H264, platform.job?.codec)
    }

    @Test
    fun withoutH264ThePlatformsOwnCodecIsWritten() = runTest {
        val platform = RecordingVideos(setOf(VideoCodec.HEVC))
        VideoExporter(platform).export(recording(), VideoEdits(), destination()).close()
        assertEquals(VideoCodec.HEVC, platform.job?.codec)
    }

    @Test
    fun aCodecThePlatformLacksIsNotImplemented() = runTest {
        val platform = RecordingVideos(setOf(VideoCodec.H264))
        val failure = assertFailsWith<MediaException> {
            VideoExporter(platform).export(recording(), VideoEdits(), destination(), VideoCodec.HEVC)
        }
        assertEquals(MediaFailure.NotImplemented, failure.failure)
        assertNull(platform.job, "The platform isn't asked")
        assertFalse(FileSystem.SYSTEM.exists(folder / "edited.mp4"))
    }

    @Test
    fun noCodecAtAllIsNotImplemented() = runTest {
        val failure = assertFailsWith<MediaException> {
            VideoExporter(RecordingVideos(emptySet())).export(recording(), VideoEdits(), destination())
        }
        assertEquals(MediaFailure.NotImplemented, failure.failure)
    }

    @Test
    fun theJobHasEveryPartAndSoundInOrder() = runTest {
        val platform = RecordingVideos()
        val clip = recording("clip.mp4")
        val music = recording("music.m4a")
        val edits = VideoEdits(
            start = 1.seconds,
            end = 3.seconds,
            clips = listOf(VideoClip(clip, start = 500.milliseconds)),
            sound = VideoSound(music = music, musicVolume = 0.5f),
        )
        VideoExporter(platform).export(recording(), edits, destination()).close()
        val job = platform.job!!
        assertEquals(listOf(1.seconds to 3.seconds, 500.milliseconds to null), job.recordings.map { it.start to it.end })
        assertEquals(listOf("source.mp4", "clip.mp4"), job.recordings.map { it.path.toPath().name })
        assertEquals("music.m4a", job.music?.toPath()?.name)
        assertNull(job.replacement)
        assertEquals(edits, job.edits)
    }

    @Test
    fun progressGoesOnlyForwardAndReachesOneOnceWritten() = runTest {
        val platform = RecordingVideos(reports = listOf(0.2f, 0.1f, 0.5f, 1f, 1.5f))
        val seen = mutableListOf<Float>()
        VideoExporter(platform).export(recording(), VideoEdits(), destination()) { seen += it }.close()
        assertTrue(seen.zipWithNext().all { (a, b) -> b > a }, "Always forward: $seen")
        assertEquals(1f, seen.last(), "Done: $seen")
        assertTrue(seen.dropLast(1).all { it < 1f }, "Not done before the file is in place: $seen")
    }

    @Test
    fun theVideoTurnsAsThePlatformSays() = runTest {
        val media = VideoExporter(RecordingVideos()).export(recording(), VideoEdits(), destination())
        assertEquals(MediaOrientation.ROTATE_90, media.orientation)
        media.close()
    }

    @Test
    fun aMissingClipIsNotFound() = runTest {
        val platform = RecordingVideos()
        val missing = Media(MediaSource.File((folder / "missing.mp4").toString()), MimeType.MP4, MediaOrientation.NORMAL, null)
        val failure = assertFailsWith<MediaException> {
            VideoExporter(platform).export(recording(), VideoEdits(clips = listOf(VideoClip(missing))), destination())
        }
        assertEquals(MediaFailure.NotFound, failure.failure)
        assertNull(platform.job)
    }

    @Test
    fun aFailedExportLeavesNothing() = runTest {
        val failure = assertFailsWith<MediaException> {
            VideoExporter(RecordingVideos(writes = false)).export(recording(), VideoEdits(), destination())
        }
        assertEquals(MediaFailure.IoError, failure.failure)
        assertEquals(listOf("source.mp4"), FileSystem.SYSTEM.list(folder).map { it.name })
    }

    // Helpers.

    /** A timeline of [edits] over recordings that last [durationsUs]. */
    private fun timelineOf(edits: VideoEdits, vararg durationsUs: Long): VideoTimeline {
        val parts = listOf(VideoPart("source.mp4", edits.start, edits.end)) + edits.clips.map { VideoPart("clip.mp4", it.start, it.end) }
        return VideoTimeline.of(VideoJob(parts, edits, null, null, VideoCodec.H264), durationsUs.toList())
    }

    /** A video track, [width] by [height] as stored, of 4 s. */
    private fun track(width: Int, height: Int, rotationDegrees: Int = 0, sampleCount: Long = 120) =
        Mp4Info.Track("vide", "avc1", 30_000, 120_000, sampleCount, width, height, rotationDegrees, false, emptyList())

    /** A media that's never read. */
    private fun media() = Media(MediaSource.File("unread.mp4"), MimeType.MP4, MediaOrientation.NORMAL, null)

    /** A file in the folder, as a capture would return it; its bytes don't matter to a fake platform. */
    private fun recording(name: String = "source.mp4"): Media {
        val path = folder / name
        FileSystem.SYSTEM.write(path) { writeUtf8(name) }
        return Media(MediaSource.File(path.toString()), MimeType.MP4, MediaOrientation.NORMAL, null)
    }

    private fun destination() = MediaDestination.File((folder / "edited.mp4").toString())

    /** A platform that records the job it's given, reports [reports] and writes a few bytes, or fails. */
    private class RecordingVideos(
        /** The codecs it says it writes. */
        private val offered: Set<VideoCodec> = setOf(VideoCodec.H264),
        /** The progress it reports, in order. */
        private val reports: List<Float> = emptyList(),
        /** Whether it writes the video, rather than fail. */
        private val writes: Boolean = true,
    ) : VideoPlatform {
        override val io: MediaIo = MediaIo()

        /** The job it was last given, or null. */
        var job: VideoJob? = null

        override suspend fun codecs(): Set<VideoCodec> = offered

        override suspend fun export(job: VideoJob, path: String, progress: (Float) -> Unit): MediaOrientation {
            this.job = job
            reports.forEach(progress)
            if (!writes) throw MediaException(MediaFailure.IoError)
            FileSystem.SYSTEM.write(path.toPath()) { writeUtf8("edited") }
            return MediaOrientation.ROTATE_90
        }
    }
}
