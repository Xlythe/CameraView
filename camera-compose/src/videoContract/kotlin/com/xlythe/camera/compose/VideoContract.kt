package com.xlythe.camera.compose

import androidx.compose.ui.geometry.Rect
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.test.TestResult
import okio.IOException
import okio.Path.Companion.toPath
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.max
import kotlin.math.roundToInt
import kotlin.math.roundToLong
import kotlin.math.sqrt
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.test.fail
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds
import kotlin.time.TimeSource

/**
 * What every platform's [VideoExporter] does, the same on each: a test per platform runs these on
 * its own codecs, Android's through camera-view's editor on a device. Each export of
 * [VideoCorpus.VIDEO] is decoded by the platform's own player-side decoder, turned upright as its
 * file says, and checked frame by frame: which frame of the recording each one shows and when,
 * which colour lands where, and when each beep starts, against where the edit puts them.
 */
abstract class VideoContract {
    /** Runs [test] with this platform's videos, in a folder of the test's own that goes after. */
    internal abstract fun withVideos(test: suspend VideoScene.() -> Unit): TestResult

    @Test
    fun theRecordingPlaysInStepUnedited() = withVideos {
        // The decoder the contract checks with plays the recording itself in step, so whatever
        // the other tests find is the export's doing.
        val source = recording("source.mp4")
        val path = (source.source as MediaSource.File).path
        val frames = mutableListOf<FrameLook>()
        val sound = decode(path) { timeUs, width, height, argb -> frames += FrameLook.of(timeUs, width, height, argb) }
        val look = Look("recording", source, assertNotNull(Mp4Info.read(path)), frames, sound)
        look.reportSync(this)
        look.assertTimeline(listOf(Part(0.0, 4.0)), speed = 1.0)
    }

    @Test
    fun aPlainExportKeepsEveryFrameInStep() = withVideos {
        val source = recording("source.mp4")
        val look = exportAndLook(source, VideoEdits(), "plain")
        look.assertSize(320, 240)
        look.assertTimeline(listOf(Part(0.0, 4.0)), speed = 1.0)
        assertEquals(MediaOrientation.NORMAL, look.media.orientation)
        // A flash is white all over, so it has no squares to read.
        val flashes = FLASHES.map { (it * FPS).roundToInt() }
        assertEquals((0..119).filter { it !in flashes }, look.indices().distinct(), "Every frame, in order")
        assertEquals(flashes.size, look.frames.count { it.flash }, "Every flash")
    }

    @Test
    fun aTrimKeepsItsPartInStep() = withVideos {
        val source = recording("source.mp4")
        val look = exportAndLook(source, VideoEdits(start = 1.seconds, end = 3.seconds), "trimmed")
        look.assertTimeline(listOf(Part(1.0, 3.0)), speed = 1.0)
        val indices = look.indices()
        assertTrue(indices.first() in 30..31 && indices.last() in 88..89, "Frames 30 to 89, not ${indices.first()} to ${indices.last()}")
    }

    @Test
    fun aFasterVideoKeepsItsPitchAndStep() = withVideos {
        val source = recording("source.mp4")
        val look = exportAndLook(source, VideoEdits(speed = 2f), "twice as fast")
        look.assertTimeline(listOf(Part(0.0, 4.0)), speed = 2.0)
        look.assertBeepPitch(BEEP_HZ)
    }

    @Test
    fun aSlowerVideoKeepsItsPitchAndStep() = withVideos {
        val source = recording("source.mp4")
        val look = exportAndLook(source, VideoEdits(start = 1.seconds, end = 2.seconds, speed = 0.5f), "half as fast")
        look.assertTimeline(listOf(Part(1.0, 2.0)), speed = 0.5)
        look.assertBeepPitch(BEEP_HZ)
    }

    @Test
    fun turnsCropsAndHeightsLandWhereTheGeometrySays() = withVideos {
        val source = recording("source.mp4")
        for ((name, edits) in GEOMETRY) {
            val look = exportAndLook(source, edits.copy(end = 1.seconds), "geometry $name")
            val (width, height) = expectedSize(320, 240, edits)
            val (writtenWidth, writtenHeight) = writtenSize(width, height)
            if (writtenWidth to writtenHeight != width to height) {
                // The encoder can't write the size, so it gets the nearest larger one in proportion.
                assertTrue(writtenHeight >= height && writtenWidth >= width, "$name: ${writtenWidth}x$writtenHeight holds ${width}x$height")
                assertTrue(abs(writtenWidth.toDouble() / writtenHeight - width.toDouble() / height) <= 2.0 / writtenHeight, "$name: ${writtenWidth}x$writtenHeight keeps ${width}x$height's proportions")
            }
            look.assertSize(writtenWidth, writtenHeight, name)
            look.assertColours(edits, name)
        }
    }

    @Test
    fun aTurnedRecordingIsEditedAsItsShown() = withVideos {
        val source = recording("turned.mp4", turned(VideoCorpus.VIDEO, 90))
        val plain = exportAndLook(source, VideoEdits(end = 1.seconds), "turned recording")
        plain.assertSize(240, 320, "turned recording")
        plain.assertColours(VideoEdits(), "turned recording", recordedTurn = 90)
        val cropped = VideoEdits(end = 1.seconds, crop = Rect(0f, 0f, 1f, 0.5f))
        val look = exportAndLook(source, cropped, "turned recording, cropped")
        look.assertSize(240, 160, "turned recording, cropped")
        look.assertColours(cropped, "turned recording, cropped", recordedTurn = 90)
    }

    @Test
    fun clipsPlayInOrderInStep() = withVideos {
        val source = recording("source.mp4")
        val clip = VideoClip(recording("clip.mp4"), start = 0.seconds, end = 1.seconds)
        val look = exportAndLook(source, VideoEdits(start = 2.seconds, clips = listOf(clip)), "clips")
        look.assertTimeline(listOf(Part(2.0, 4.0), Part(0.0, 1.0)), speed = 1.0)
        val indices = look.indices()
        val join = indices.indexOfFirst { it < 30 }
        assertTrue(join > 0, "The clip's frames follow the recording's: $indices")
        assertTrue(indices.subList(0, join).all { it >= 60 } && indices.subList(join, indices.size).all { it < 30 }, "In order: $indices")
    }

    @Test
    fun aCrossfadeBlendsTheJoin() = withVideos {
        val source = recording("source.mp4")
        val clip = VideoClip(recording("clip.mp4"), start = 2.1.seconds)
        val edits = VideoEdits(end = 2.seconds, clips = listOf(clip), crossfade = 300.milliseconds)
        val look = exportAndLook(source, edits, "crossfade")
        look.assertTimeline(listOf(Part(0.0, 2.0), Part(2.1, 4.0)), speed = 1.0, crossfade = 0.3)
        val middle = look.frames.minByOrNull { abs(it.timeUs - 1_850_000L) }
        assertNotNull(middle)
        assertTrue(middle.squares.any { it in BLEND_LUMA }, "Halfway through the fade, both pictures show: ${middle.squares}")
    }

    @Test
    fun theSoundCanBeRemoved() = withVideos {
        val source = recording("source.mp4")
        val look = exportAndLook(source, VideoEdits(end = 2.seconds, sound = VideoSound(removed = true)), "sound removed", sync = false)
        assertNull(look.info.audio, "No sound track")
        look.assertVideoTimeline(listOf(Part(0.0, 2.0)), speed = 1.0)
    }

    @Test
    fun replacedSoundPlaysInsteadToTheEnd() = withVideos {
        val source = recording("source.mp4")
        val music = recording("music.m4a", VideoCorpus.MUSIC, MimeType("audio/mp4"))
        val edits = VideoEdits(end = 3.seconds, sound = VideoSound(replacement = music))
        val look = exportAndLook(source, edits, "sound replaced", sync = false)
        look.assertVideoTimeline(listOf(Part(0.0, 3.0)), speed = 1.0)
        val sound = assertNotNull(look.sound, "A sound track")
        assertTrue(abs(sound.durationSeconds - 3.0) < 0.1, "The replacement lasts as the video does: ${sound.durationSeconds} s")
        for (second in 0 until 3) {
            val level = sound.level(MUSIC_HZ, second + 0.25, second + 0.75)
            assertTrue(level > MUSIC_LEVEL * 0.5, "The music repeats through second $second: $level")
        }
        assertTrue(sound.level(BEEP_HZ, 0.5, 0.6) < MUSIC_LEVEL * 0.1, "The recorded beeps are gone")
    }

    @Test
    fun musicPlaysUnderTheSoundAtItsVolume() = withVideos {
        val source = recording("source.mp4")
        val music = recording("music.m4a", VideoCorpus.MUSIC, MimeType("audio/mp4"))
        val loud = exportAndLook(source, VideoEdits(end = 2.seconds, sound = VideoSound(music = music)), "music")
        loud.assertTimeline(listOf(Part(0.0, 2.0)), speed = 1.0)
        val quiet = exportAndLook(source, VideoEdits(end = 2.seconds, sound = VideoSound(music = music, musicVolume = 0.5f)), "quieter music")
        val loudLevel = assertNotNull(loud.sound).level(MUSIC_HZ, 0.7, 1.4)
        val quietLevel = assertNotNull(quiet.sound).level(MUSIC_HZ, 0.7, 1.4)
        assertTrue(loudLevel > MUSIC_LEVEL * 0.5, "The music plays: $loudLevel")
        assertTrue(quietLevel / loudLevel in 0.35..0.65, "Half as loud: $quietLevel against $loudLevel")
    }

    @Test
    fun progressGoesForwardToTheEnd() = withVideos {
        val source = recording("source.mp4")
        val seen = mutableListOf<Float>()
        val media = exporter.export(source, VideoEdits(speed = 0.5f), destination("progress.mp4")) { seen += it }
        media.close()
        assertTrue(seen.size >= 3, "Progress as it goes: $seen")
        assertTrue(seen.zipWithNext().all { (a, b) -> b > a }, "Always forward: $seen")
        assertEquals(1f, seen.last(), "Done at the end: $seen")
        assertTrue(seen.all { it in 0f..1f }, "From 0 to 1: $seen")
    }

    @Test
    fun aCancelledExportLeavesNothing() = withVideos {
        val source = recording("source.mp4")
        val clips = List(5) { VideoClip(source) }
        val target = pathOf("cancelled.mp4")
        val started = CompletableDeferred<Unit>()
        val export = scope.async {
            exporter.export(source, VideoEdits(clips = clips, speed = 0.5f), MediaDestination.File(target)) {
                if (it > 0f) started.complete(Unit)
            }
        }
        started.await()
        export.cancel()
        assertFailsWith<kotlinx.coroutines.CancellationException> { export.await() }
        assertFalse(exists(target), "Nothing at the destination")
        assertEquals(listOf("source.mp4"), names(), "Nothing left beside it")
    }

    @Test
    fun aCodecThePlatformLacksWritesNothing() = withVideos {
        val source = recording("source.mp4")
        val codecs = exporter.codecs()
        report("codecs: ${codecs.sorted()}")
        for (codec in VideoCodec.entries) {
            val target = pathOf("codec-$codec.mp4")
            if (codec in codecs) {
                val media = exporter.export(source, VideoEdits(end = 1.seconds), MediaDestination.File(target), codec)
                media.close()
                val format = assertNotNull(Mp4Info.read(target)?.video).format
                assertTrue(format in CODEC_FORMATS.getValue(codec), "$codec is written as $codec, not $format")
            } else {
                val failure = assertFailsWith<MediaException> {
                    exporter.export(source, VideoEdits(), MediaDestination.File(target), codec)
                }
                assertEquals(MediaFailure.NotImplemented, failure.failure)
                assertFalse(exists(target), "Nothing written for $codec")
            }
        }
    }

    @Test
    fun aFullStorageFailsAsStorageFull() = withVideos {
        val source = recording("source.mp4")
        val full = MediaDestination.Stream(object : MediaSink {
            override suspend fun write(chunk: ByteArray) = throw IOException("No space left on device")
        })
        val failure = assertFailsWith<MediaException> { exporter.export(source, VideoEdits(end = 1.seconds), full) }
        assertEquals(MediaFailure.StorageFull, failure.failure)
        assertEquals(listOf("source.mp4"), names(), "Nothing left behind")
    }

    @Test
    fun aMissingRecordingIsNotFound() = withVideos {
        val missing = Media(MediaSource.File(pathOf("missing.mp4")), MimeType.MP4, MediaOrientation.NORMAL, null)
        val failure = assertFailsWith<MediaException> {
            exporter.export(missing, VideoEdits(), destination("from-missing.mp4"))
        }
        assertEquals(MediaFailure.NotFound, failure.failure)
        val source = recording("source.mp4")
        val clipFailure = assertFailsWith<MediaException> {
            exporter.export(source, VideoEdits(clips = listOf(VideoClip(missing))), destination("clip-missing.mp4"))
        }
        assertEquals(MediaFailure.NotFound, clipFailure.failure)
        assertEquals(listOf("source.mp4"), names(), "Nothing written")
    }

    @Test
    fun aMemoryDestinationHoldsTheWholeVideo() = withVideos {
        val source = recording("source.mp4")
        val media = exporter.export(source, VideoEdits(end = 1.seconds), MediaDestination.Memory)
        val bytes = (media.source as MediaSource.Memory).bytes
        val path = write("from-memory.mp4", bytes)
        val info = assertNotNull(Mp4Info.read(path), "An MP4")
        assertTrue(abs(info.durationUs - 1_000_000) < 100_000, "A second long: ${info.durationUs} us")
    }

    @Test
    fun exportsAtFullHdTakeTheirTime() = withVideos {
        val source = recording("source.mp4")
        for ((name, edits) in listOf(
            "4 s at 1080p" to VideoEdits(height = 1080),
            "4 s at 1080p, turned, cropped and twice as fast" to
                VideoEdits(height = 1080, rotationDegrees = 90, crop = Rect(0.1f, 0.1f, 0.9f, 0.9f), speed = 2f),
        )) {
            val started = TimeSource.Monotonic.markNow()
            val media = exporter.export(source, edits, destination("timed.mp4"))
            val took = started.elapsedNow()
            media.close()
            report("export $name: ${took.inWholeMilliseconds} ms ($platformName)")
            platformFileSystem.delete(pathOf("timed.mp4").toPath())
        }
    }

    // Helpers.

    /** Writes [bytes] to the folder as [name], and returns it as a capture would. */
    internal fun VideoScene.recording(name: String, bytes: ByteArray = VideoCorpus.VIDEO, mimeType: MimeType = MimeType.MP4): Media =
        Media(MediaSource.File(write(name, bytes)), mimeType, MediaOrientation.NORMAL, null)

    /** A file in the folder to export to. */
    internal fun VideoScene.destination(name: String): MediaDestination = MediaDestination.File(pathOf(name))

    /** Exports [source] with [edits], decodes the result and reports how long the export took. */
    internal suspend fun VideoScene.exportAndLook(source: Media, edits: VideoEdits, name: String, sync: Boolean = true): Look {
        val target = pathOf("${name.replace(Regex("[^a-z0-9]+"), "-")}.mp4")
        val started = TimeSource.Monotonic.markNow()
        val media = exporter.export(source, edits, MediaDestination.File(target))
        report("export $name: ${started.elapsedNow().inWholeMilliseconds} ms ($platformName)")
        assertEquals(MimeType.MP4, media.mimeType)
        val info = assertNotNull(Mp4Info.read(target), "$name is an MP4")
        val frames = mutableListOf<FrameLook>()
        val sound = decode(target) { timeUs, width, height, argb -> frames += FrameLook.of(timeUs, width, height, argb) }
        assertTrue(frames.isNotEmpty(), "$name has frames")
        val look = Look(name, media, info, frames, sound)
        if (sync) look.reportSync(this)
        return look
    }

    /** A part of the recording, in seconds, as an edit plays it. */
    internal class Part(val start: Double, val end: Double)

    /** What an export decoded to. */
    internal class Look(
        val name: String,
        val media: Media,
        val info: Mp4Info,
        val frames: List<FrameLook>,
        val sound: DecodedSound?,
    ) {
        /** The recording's frame each frame shows, where it's readable. */
        fun indices(): List<Int> = frames.mapNotNull { it.index }

        fun assertSize(width: Int, height: Int, label: String = name) {
            val frame = frames.first()
            assertEquals(width to height, frame.width to frame.height, "$label: the size as shown")
        }

        /** Each frame shows the recording's frame the timeline puts there, and each beep is in step. */
        fun assertTimeline(parts: List<Part>, speed: Double, crossfade: Double = 0.0) {
            assertVideoTimeline(parts, speed, crossfade)
            val beeps = expectedBeeps(parts, speed, crossfade)
            val heard = assertNotNull(sound, "$name has sound").onsets()
            assertEquals(beeps.size, heard.size, "$name: a beep for each white frame, at $beeps; heard $heard")
            val late = heard.zip(beeps) { onset, expected -> onset - expected }
            assertTrue(late.all { abs(it) < FRAME_SECONDS }, "$name: beeps within a frame of their place: $late")
            val videoLate = videoLateness(parts, speed, crossfade).average()
            val offset = late.average() - videoLate
            assertTrue(abs(offset) < FRAME_SECONDS, "$name: sound and picture within a frame: ${offset * 1000} ms")
        }

        /** The frames alone are where the timeline puts them, and there are as many as it lasts. */
        fun assertVideoTimeline(parts: List<Part>, speed: Double, crossfade: Double = 0.0) {
            val times = frames.map { it.timeUs }
            assertTrue(times.zipWithNext().all { (a, b) -> b > a }, "$name: every frame after the last")
            val lateness = videoLateness(parts, speed, crossfade)
            assertTrue(lateness.isNotEmpty(), "$name: readable frames")
            assertTrue(lateness.all { abs(it) < FRAME_SECONDS }, "$name: frames within a frame of their place: ${lateness.map { (it * 1000).roundToInt() }}")
            val length = parts.sumOf { it.end - it.start } / speed - crossfade * (parts.size - 1)
            val frameSeconds = if (frames.size > 1) (times.last() - times.first()) / 1e6 / (frames.size - 1) else FRAME_SECONDS
            val shown = (times.last() - times.first()) / 1e6 + frameSeconds
            assertTrue(abs(shown - length) <= frameSeconds + 0.001, "$name: lasts $length s, shows $shown s")
            assertTrue(abs(info.durationUs / 1e6 - length) < 0.1, "$name: the movie says ${info.durationUs} us, not $length s")
            assertTrue(frameSeconds > 1.0 / 61, "$name: at most 60 frames a second: $frameSeconds s each")
        }

        /** How late each readable frame is against where the timeline puts its recording's frame, in seconds. */
        private fun videoLateness(parts: List<Part>, speed: Double, crossfade: Double): List<Double> {
            val starts = partStarts(parts, speed, crossfade)
            return frames.mapNotNull { frame ->
                val index = frame.index ?: return@mapNotNull null
                val seconds = index / FPS
                val time = frame.timeUs / 1e6
                // The part playing at this time, which, in a fade, is either.
                parts.indices.filter { time >= starts[it] - FRAME_SECONDS && time < starts[it] + (parts[it].end - parts[it].start) / speed + FRAME_SECONDS }
                    .filter { seconds >= parts[it].start - 0.001 && seconds < parts[it].end + 0.001 }
                    .map { time - (starts[it] + (seconds - parts[it].start) / speed) }
                    .minByOrNull { abs(it) }
            }
        }

        fun assertColours(edits: VideoEdits, label: String, recordedTurn: Int = 0) {
            val frame = frames.first { it.index != null || it.flash.not() }
            for ((point, colour) in QUADRANTS) {
                val recorded = turn(point, recordedTurn)
                val shown = where(recorded, edits) ?: continue
                val pixel = frame.colourAt(shown)
                assertTrue(near(pixel, colour), "$label: ${colourName(colour)} at $shown, not ${pixel.toString(16)}")
            }
        }

        fun assertBeepPitch(hz: Double) {
            val sound = assertNotNull(sound, "$name has sound")
            for (onset in sound.onsets()) {
                val at = sound.level(hz, onset + 0.01, onset + 0.04)
                val octaveUp = sound.level(hz * 2, onset + 0.01, onset + 0.04)
                val octaveDown = sound.level(hz / 2, onset + 0.01, onset + 0.04)
                assertTrue(at > octaveUp * 4 && at > octaveDown * 4, "$name: the beep keeps its pitch: $at, against $octaveUp an octave up and $octaveDown down")
            }
        }

        fun reportSync(scene: VideoScene) {
            val sound = sound ?: return
            val heard = sound.onsets()
            scene.report("$name: ${frames.size} frames, ${info.durationUs / 1000} ms, beeps at ${heard.map { (it * 1000).roundToInt() }} ms")
        }
    }

    /** What's measured in a decoded frame. */
    internal class FrameLook(
        val timeUs: Long,
        val width: Int,
        val height: Int,
        /** Whether it's white all over. */
        val flash: Boolean,
        /** The recording's frame it shows, from its squares, or null where they can't be read. */
        val index: Int?,
        /** The brightness of each of the seven squares, from 0 to 255, where it's unturned. */
        val squares: List<Int>,
        /** Its colours on a 16 by 16 grid, for colours at points. */
        private val grid: IntArray,
    ) {
        fun colourAt(point: Pair<Float, Float>): Int {
            val x = (point.first * GRID).toInt().coerceIn(0, GRID - 1)
            val y = (point.second * GRID).toInt().coerceIn(0, GRID - 1)
            return grid[y * GRID + x]
        }

        companion object {
            /** The cells across and down the grid. */
            const val GRID = 16

            fun of(timeUs: Long, width: Int, height: Int, argb: IntArray): FrameLook {
                fun at(fx: Double, fy: Double): Int {
                    val x = (fx * width).toInt().coerceIn(0, width - 1)
                    val y = (fy * height).toInt().coerceIn(0, height - 1)
                    return argb[y * width + x]
                }
                val grid = IntArray(GRID * GRID) { at((it % GRID + 0.5) / GRID, (it / GRID + 0.5) / GRID) }
                val flash = grid.all { minChannel(it) > 190 }
                val squares = (0 until BITS).map { luma(at((SQUARE_LEFT + SQUARE * it + SQUARE / 2.0) / 320, 0.5)) }
                val readable = !flash && width > height && squares.all { it < 60 || it > 190 }
                val index = if (readable) squares.fold(0) { value, square -> value * 2 + if (square > 128) 1 else 0 } else null
                return FrameLook(timeUs, width, height, flash, index, squares, grid)
            }
        }
    }

    /** Sound decoded to 16-bit mono. */
    internal class DecodedSound(
        /** Samples a second. */
        val sampleRate: Int,
        /** When the first sample plays, in microseconds. */
        val startUs: Long,
        /** The samples. */
        val samples: ShortArray,
    ) {
        val durationSeconds: Double get() = startUs / 1e6 + samples.size.toDouble() / sampleRate

        /** How loud [hz] is from [from] to [to] seconds, as a sine's peak, from 0 to 1. */
        fun level(hz: Double, from: Double, to: Double): Double {
            val first = ((from - startUs / 1e6) * sampleRate).roundToInt().coerceIn(0, samples.size)
            val last = ((to - startUs / 1e6) * sampleRate).roundToInt().coerceIn(first, samples.size)
            return goertzel(hz, first, last - first)
        }

        /** When each beep starts, in seconds: where 1 kHz first reaches half its loudest after a silence. */
        fun onsets(): List<Double> {
            val window = sampleRate / 200
            val step = sampleRate / 1000
            val levels = (0 until (samples.size - window) / step).map { goertzel(BEEP_HZ, it * step, window) }
            val loudest = levels.maxOrNull() ?: return emptyList()
            if (loudest < 0.05) return emptyList()
            // A beep starts where the level rises past half the loudest after a tenth of a second
            // below a quarter of it. A time-stretch can play a beep's last moment again just
            // after it ends, and that's no new beep.
            val onsets = mutableListOf<Double>()
            val quietSteps = sampleRate / 10 / step
            var quiet = quietSteps
            for ((i, level) in levels.withIndex()) {
                if (level > loudest / 2) {
                    if (quiet >= quietSteps) onsets += startUs / 1e6 + (i * step + window / 2.0) / sampleRate
                    quiet = 0
                } else if (level < loudest / 4) {
                    quiet++
                }
            }
            return onsets
        }

        private fun goertzel(hz: Double, first: Int, count: Int): Double {
            if (count <= 0) return 0.0
            val coefficient = 2 * cos(2 * PI * hz / sampleRate)
            var previous = 0.0
            var beforePrevious = 0.0
            for (i in first until first + count) {
                val current = samples[i] / 32768.0 + coefficient * previous - beforePrevious
                beforePrevious = previous
                previous = current
            }
            val power = previous * previous + beforePrevious * beforePrevious - coefficient * previous * beforePrevious
            return 2 * sqrt(max(power, 0.0)) / count
        }
    }

    internal companion object {
        /** The recording's frames a second. */
        const val FPS = 30.0

        /** A frame of the recording, in seconds: the most picture and sound may drift apart. */
        const val FRAME_SECONDS = 1 / FPS

        /** The beeps' pitch. */
        const val BEEP_HZ = 1000.0

        /** The music's pitch. */
        const val MUSIC_HZ = 440.0

        /** The music's peak, as recorded. */
        const val MUSIC_LEVEL = 0.3

        /** The recording's white frames, in seconds. */
        val FLASHES = listOf(0.5, 1.5, 2.5, 3.5)

        /** The squares' count, size and left edge in the recording's pixels. */
        const val BITS = 7
        const val SQUARE = 24
        const val SQUARE_LEFT = 76

        /** A square's brightness where two frames are mixed half and half. */
        val BLEND_LUMA = 60..190

        /** What each codec's sample entry is called. */
        val CODEC_FORMATS = mapOf(VideoCodec.H264 to setOf("avc1", "avc3"), VideoCodec.HEVC to setOf("hvc1", "hev1"))

        /** The quadrants' middles in the recording, and their colours. */
        val QUADRANTS = listOf(
            (0.25f to 0.25f) to 0xFFFF0000.toInt(),
            (0.75f to 0.25f) to 0xFF00C800.toInt(),
            (0.25f to 0.75f) to 0xFF0000FF.toInt(),
            (0.75f to 0.75f) to 0xFFFFFF00.toInt(),
        )

        /** Turns, crops and heights, each checked against the geometry. */
        val GEOMETRY = listOf(
            "turned 90" to VideoEdits(rotationDegrees = 90),
            "turned 180" to VideoEdits(rotationDegrees = 180),
            "turned 270" to VideoEdits(rotationDegrees = 270),
            "cropped" to VideoEdits(crop = Rect(0f, 0f, 0.5f, 1f)),
            "turned 90 and cropped" to VideoEdits(rotationDegrees = 90, crop = Rect(0f, 0f, 1f, 0.5f)),
            "half the height" to VideoEdits(height = 120),
            "turned 270, cropped and smaller" to VideoEdits(rotationDegrees = 270, crop = Rect(0f, 0.5f, 1f, 1f), height = 120),
        )

        /** Where each part starts in the edited video, in seconds. */
        fun partStarts(parts: List<Part>, speed: Double, crossfade: Double): List<Double> {
            var at = 0.0
            return parts.map { part ->
                val start = at
                at += (part.end - part.start) / speed - crossfade
                start
            }
        }

        /** When each beep in [parts] plays in the edited video, in seconds. */
        fun expectedBeeps(parts: List<Part>, speed: Double, crossfade: Double): List<Double> {
            val starts = partStarts(parts, speed, crossfade)
            return parts.flatMapIndexed { i, part ->
                FLASHES.filter { it >= part.start && it < part.end }.map { starts[i] + (it - part.start) / speed }
            }
        }

        /** The size of the 320x240 recording once [edits] turn, crop and size it. */
        fun expectedSize(width: Int, height: Int, edits: VideoEdits): Pair<Int, Int> {
            val turned = if (edits.rotationDegrees % 180 == 0) width to height else height to width
            val crop = edits.crop ?: Rect(0f, 0f, 1f, 1f)
            val cropped = (turned.first * crop.width).roundToInt() to (turned.second * crop.height).roundToInt()
            val wanted = edits.height ?: return cropped
            return (cropped.first.toLong() * wanted / cropped.second).toInt() to wanted
        }

        /** [point] of an upright picture, turned [degrees] clockwise. */
        fun turn(point: Pair<Float, Float>, degrees: Int): Pair<Float, Float> {
            val (x, y) = point
            return when (degrees) {
                90 -> (1 - y) to x
                180 -> (1 - x) to (1 - y)
                270 -> y to (1 - x)
                else -> point
            }
        }

        /** Where [point] of the upright recording lands once [edits] turn and crop it, or null where it's cut. */
        fun where(point: Pair<Float, Float>, edits: VideoEdits): Pair<Float, Float>? {
            val (x, y) = turn(point, edits.rotationDegrees)
            val crop = edits.crop ?: return x to y
            val cx = (x - crop.left) / crop.width
            val cy = (y - crop.top) / crop.height
            return if (cx in 0.05f..0.95f && cy in 0.05f..0.95f) cx to cy else null
        }

        /**
         * [mp4] turned [degrees] clockwise by its first track's header, as a phone held upright
         * stores its recordings.
         */
        fun turned(mp4: ByteArray, degrees: Int): ByteArray {
            val copy = mp4.copyOf()
            val tkhd = (0 until copy.size - 4).first { copy[it] == 't'.code.toByte() && copy.decodeToString(it, it + 4) == "tkhd" }
            val matrix = tkhd + 4 + (if (copy[tkhd + 4].toInt() == 1) 52 else 40)
            val one = 0x10000
            val (a, b, c, d) = when (degrees) {
                90 -> listOf(0, one, -one, 0)
                180 -> listOf(-one, 0, 0, -one)
                270 -> listOf(0, -one, one, 0)
                else -> listOf(one, 0, 0, one)
            }
            fun put(at: Int, value: Int) {
                for (i in 0 until 4) copy[at + i] = (value shr (24 - 8 * i)).toByte()
            }
            put(matrix, a)
            put(matrix + 4, b)
            put(matrix + 12, c)
            put(matrix + 16, d)
            return copy
        }

        fun luma(argb: Int): Int {
            val r = (argb shr 16) and 0xFF
            val g = (argb shr 8) and 0xFF
            val b = argb and 0xFF
            return ((r * 299 + g * 587 + b * 114) / 1000)
        }

        fun minChannel(argb: Int): Int = minOf((argb shr 16) and 0xFF, (argb shr 8) and 0xFF, argb and 0xFF)

        fun near(a: Int, b: Int): Boolean =
            (0..2).all { abs(((a shr (8 * it)) and 0xFF) - ((b shr (8 * it)) and 0xFF)) < 60 }

        fun colourName(argb: Int): String = when (argb) {
            0xFFFF0000.toInt() -> "red"
            0xFF00C800.toInt() -> "green"
            0xFF0000FF.toInt() -> "blue"
            else -> "yellow"
        }
    }
}

/** One platform's videos, for the contract. */
internal abstract class VideoScene {
    /** The exporter under test. */
    abstract val exporter: VideoExporter

    /** The folder the test's files go in, which goes after it. */
    abstract val folder: String

    /** Where a test starts exports it cancels. */
    abstract val scope: CoroutineScope

    /** The platform, for timings. */
    abstract val platformName: String

    /**
     * Decodes [path] as a player would, handing [onFrame] each frame in the order it's shown,
     * upright, as ARGB pixels, with when it's shown in microseconds; and returns its sound,
     * mixed to mono, or null where it has none.
     */
    abstract suspend fun decode(path: String, onFrame: (timeUs: Long, width: Int, height: Int, argb: IntArray) -> Unit): VideoContract.DecodedSound?

    /** Reports a measurement. */
    abstract fun report(line: String)

    /**
     * The size this platform's encoder writes a [width] by [height] picture at: the same, unless
     * the encoder can't write that size and the platform writes the nearest it can.
     */
    open fun writtenSize(width: Int, height: Int): Pair<Int, Int> = width to height

    fun pathOf(name: String): String = (folder.toPath() / name).toString()

    fun write(name: String, bytes: ByteArray): String {
        val path = pathOf(name)
        platformFileSystem.write(path.toPath()) { write(bytes) }
        return path
    }

    fun exists(path: String): Boolean = platformFileSystem.exists(path.toPath())

    /** The files in the folder, by name, in order. */
    fun names(): List<String> = platformFileSystem.list(folder.toPath()).map { it.name }.sorted()
}
