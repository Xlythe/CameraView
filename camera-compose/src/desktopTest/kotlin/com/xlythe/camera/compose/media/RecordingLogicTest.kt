package com.xlythe.camera.compose.media

import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** What recording decides without the media runtime: timestamps, pauses and the sound's controls. */
class RecordingLogicTest {
    @Test
    fun slowMotionSpreadsTheFramesOutAndASteadyRateHoldsThemToIt() {
        val ms = 1_000_000L
        // 240 frames a second, slowed eight times and stamped at 30.
        val slow = RecordingTimeline(requestedAt = 0, slowdown = 8.0, frameRate = 30)
        val slowed = (0 until 5).map { slow.video(1_000 + it * 1_000_000_000L / 240) }
        assertEquals(listOf(0L, 33_333_333L, 66_666_666L, 99_999_999L, 133_333_332L), slowed)

        // 30 frames a second held to 24: one in five is left out, the rest on 24's beat.
        val steady = RecordingTimeline(requestedAt = 0, frameRate = 24)
        val kept = (0 until 10).mapNotNull { steady.video(it * 33 * ms + it % 3 * ms) }
        assertEquals(8, kept.size)
        assertTrue(kept.zipWithNext().all { (a, b) -> (b - a) % 41_666_666L == 0L })
        assertEquals(0L, kept.first())
    }

    @Test
    fun theTimelineStartsAtTheFirstFrameAfterTheRequestAndCutsPausesOutToTheSample() {
        // A sample a nanosecond, so sample frames and nanoseconds read the same.
        val timeline = RecordingTimeline(requestedAt = 1_000)

        assertNull(timeline.video(990), "captured before the request")
        assertEquals(emptyList(), timeline.audio(1_000, 20, GHZ), "sound before the first frame")
        assertEquals(0, timeline.video(1_010))
        // A buffer begun before the first frame keeps what came after it.
        assertEquals(listOf(AudioPiece(10, 10, 0, 10)), timeline.audio(1_000, 20, GHZ))
        assertEquals(listOf(AudioPiece(0, 20, 10, 20)), timeline.audio(1_020, 20, GHZ))
        assertEquals(33, timeline.video(1_043))
        assertTrue(timeline.pause(1_050))
        assertFalse(timeline.pause(1_060), "already paused")
        // The sound stops at the sample the pause began...
        assertEquals(listOf(AudioPiece(0, 10, 30, 10)), timeline.audio(1_040, 20, GHZ))
        assertNull(timeline.video(1_076))
        assertEquals(emptyList(), timeline.audio(1_080, 10, GHZ))
        assertTrue(timeline.resume(2_050))
        assertFalse(timeline.resume(2_060), "not paused")
        // ...and goes on from the sample it resumed, joined to it without a gap.
        assertEquals(listOf(AudioPiece(5, 15, 40, 15)), timeline.audio(2_045, 20, GHZ))
        // 1000 paused: a frame 26 after the resume lands 26 after where the pause began.
        assertEquals(66, timeline.video(2_076))
        assertTrue(timeline.stop(2_100))
        assertFalse(timeline.stop(2_200))
        assertNull(timeline.video(2_109), "after the stop")
        // The sound ends at the sample the recording stopped.
        assertEquals(listOf(AudioPiece(0, 35, 55, 35)), timeline.audio(2_065, 40, GHZ))
        assertEquals(66, timeline.lastVideo)
        assertEquals(90, timeline.audioEnd)
    }

    @Test
    fun theTimelineKeepsBothStreamsGoingUpWithoutOverlapOrRoundingGaps() {
        val timeline = RecordingTimeline(requestedAt = 0)
        assertEquals(0, timeline.video(100))
        assertNull(timeline.video(100), "a frame at the same time again")
        assertNull(timeline.video(90), "a frame from before the last")

        assertEquals(listOf(AudioPiece(0, 10, 0, 10)), timeline.audio(100, 10, GHZ))
        // A run that overlaps what's recorded starts where that ends...
        assertEquals(listOf(AudioPiece(5, 5, 10, 5)), timeline.audio(105, 10, GHZ))
        // ...one within two samples of it follows on exactly...
        assertEquals(listOf(AudioPiece(0, 10, 15, 10)), timeline.audio(117, 10, GHZ))
        // ...a gap further off stays, as dropped buffers leave one...
        assertEquals(listOf(AudioPiece(0, 10, 40, 10)), timeline.audio(140, 10, GHZ))
        // ...and one wholly covered is left out.
        assertEquals(emptyList(), timeline.audio(130, 10, GHZ))
        assertEquals(50, timeline.audioEnd)

        // A pause shorter than a buffer cuts its middle out.
        timeline.pause(155)
        timeline.resume(158)
        assertEquals(
            listOf(AudioPiece(0, 5, 50, 5), AudioPiece(8, 2, 55, 2)),
            timeline.audio(150, 10, GHZ),
        )
    }

    @Test
    fun theSoundJoinsUpAtRealRates() {
        // Ten seconds of 10 ms buffers at 48 kHz, each a little early or late, as a sound card's
        // timestamps are: every buffer starts exactly where the last ended.
        val real = RecordingTimeline(requestedAt = 0)
        real.video(0)
        var end = 0L
        repeat(1_000) {
            val jitter = if (it == 0) 0 else (it % 3 - 1) * 10_000L
            val piece = real.audio(it * 10_000_000L + jitter, 480, 48_000).single()
            assertEquals(end, piece.timestampNanos, "buffer $it")
            assertEquals(480, piece.count)
            end += piece.durationNanos
        }
        assertEquals(10_000_000_000L, end)
    }

    @Test
    fun aPauseBeforeTheFirstFrameCountsNothingAndAStopWhilePausedEndsWhereThePauseBegan() {
        val timeline = RecordingTimeline(requestedAt = 0)
        timeline.pause(10)
        assertNull(timeline.video(20))
        timeline.resume(50)
        assertEquals(0, timeline.video(60), "the first frame is zero, whatever came before")
        assertEquals(30, timeline.video(90))

        timeline.pause(100)
        timeline.stop(500)

        assertEquals(100, timeline.stoppedAt)
        assertNull(timeline.video(99 + 1))
    }

    @Test
    fun audioLevelsAndControlsActOnTheSamplesRecorded() {
        val samples = shortArrayOf(16384, -16384, 8192, -8192)
        val level = AudioLevel.of(samples, 0, samples.size)
        assertEquals(-6.02, level.peakDbfs, 0.01)
        assertEquals(-8.06, level.rmsDbfs, 0.01)
        assertEquals(AudioLevel.NONE, AudioLevel.of(ShortArray(4), 0, 4))

        val processed = mutableListOf<Int>()
        val controls = AudioControls(object : PcmProcessor {
            override fun onProcessAudio(samples: ShortArray, offset: Int, count: Int) {
                processed += count
                for (i in offset until offset + count) samples[i] = (samples[i] / 2).toShort()
            }
        })
        controls.gain = 4f
        val loud = shortArrayOf(10000, -10000, 100, 0)
        controls.apply(loud, 4)
        // Halved by the processor, then four times as loud, clipped at full scale.
        assertContentEquals(shortArrayOf(20000, -20000, 200, 0), loud)
        controls.gain = 10f
        val clipped = shortArrayOf(10000, -10000)
        controls.apply(clipped, 2)
        assertContentEquals(shortArrayOf(Short.MAX_VALUE, Short.MIN_VALUE), clipped)
        controls.muted = true
        val muted = shortArrayOf(5, 6)
        controls.apply(muted, 2)
        assertContentEquals(shortArrayOf(0, 0), muted)
        assertEquals(listOf(4, 2, 2), processed)
    }

    private companion object {
        /** A sample rate of a sample a nanosecond. */
        const val GHZ = 1_000_000_000
    }
}
