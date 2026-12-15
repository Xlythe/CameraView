package com.xlythe.camera.compose

import androidx.compose.ui.unit.IntSize
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

/** The playback state on its own, driving a fake video as a viewer binds one. */
class PlaybackStateTest : PlatformTest() {
    /** A video opened for [state], as the viewer opens one, saying what it says to the state. */
    private fun open(state: PlaybackState): FakeVideoPlayer {
        state.reset(video = true)
        return FakeVideoPlayer("clip.mp4") { state.apply(it) }.also { state.bind(it) }
    }

    @Test
    fun commandsBeforeTheVideoOpensApplyOnceItIs() {
        val state = PlaybackState(volume = 3f)
        state.seekTo(3.seconds)
        state.looping = true
        assertEquals(1f, state.volume, "clamped")

        val player = open(state)
        assertEquals(PlaybackStatus.Loading, state.status)
        assertTrue(state.isPlaying, "to play once it's open")
        assertEquals(3.seconds, state.position, "still asked for")
        assertEquals(listOf("looping true", "volume 1.0"), player.commands)
        player.say(VideoEvent.Ready(10.seconds, IntSize(320, 240)))

        assertEquals(PlaybackStatus.Ready, state.status)
        assertEquals(10.seconds, state.duration)
        assertEquals(IntSize(320, 240), state.videoSize)
        assertEquals(listOf("looping true", "volume 1.0", "seek 3s", "play"), player.commands)
        assertEquals(3.seconds, state.position)
        assertTrue(state.isPlaying)
    }

    @Test
    fun aSeekIsClampedToTheVideo() {
        val state = PlaybackState(playing = false)
        val player = open(state)
        player.say(VideoEvent.Ready(2.seconds, IntSize(320, 240)))
        state.seekTo(5.seconds)
        assertEquals(2.seconds, state.position)
        state.seekTo((-1).seconds)
        assertEquals(Duration.ZERO, state.position)
        assertEquals(listOf("seek 2s", "seek 0s"), player.commands.filter { it.startsWith("seek") })
        assertFalse(state.isPlaying)
    }

    @Test
    fun theEndStopsOnTheLastFrameAndPlayStartsOver() {
        val state = PlaybackState()
        val player = open(state)
        player.say(VideoEvent.Ready(2.seconds, IntSize(320, 240)))
        player.say(VideoEvent.Ended)
        assertEquals(PlaybackStatus.Ended, state.status)
        assertFalse(state.isPlaying)
        assertEquals(2.seconds, state.position)

        player.commands.clear()
        state.play()
        assertEquals(listOf("seek 0s", "play"), player.commands)
        assertEquals(PlaybackStatus.Ready, state.status)
        assertEquals(Duration.ZERO, state.position)
        assertTrue(state.isPlaying)
    }

    @Test
    fun aSeekAfterTheEndPausesThere() {
        val state = PlaybackState()
        val player = open(state)
        player.say(VideoEvent.Ready(2.seconds, IntSize(320, 240)))
        player.say(VideoEvent.Ended)
        state.seekTo(500.milliseconds)
        assertEquals(PlaybackStatus.Ready, state.status)
        assertEquals(500.milliseconds, state.position)
        assertFalse(state.isPlaying)
    }

    @Test
    fun pausingHoldsAndThePositionIsReadOnlyWhilePlaying() {
        val state = PlaybackState()
        val player = open(state)
        player.say(VideoEvent.Ready(2.seconds, IntSize(320, 240)))
        player.at = 700.milliseconds
        state.follow(player)
        assertEquals(700.milliseconds, state.position)

        state.pause()
        assertEquals("pause", player.commands.last())
        assertFalse(state.isPlaying)
        player.at = 900.milliseconds
        state.follow(player)
        assertEquals(700.milliseconds, state.position, "not read while paused")

        player.at = 5.seconds
        state.play()
        state.follow(player)
        assertEquals(2.seconds, state.position, "within the video")
    }

    @Test
    fun aPauseFromOutsideTheAppIsHeard() {
        val state = PlaybackState()
        val player = open(state)
        player.say(VideoEvent.Ready(2.seconds, IntSize(320, 240)))
        // As a headset's button pauses the video.
        player.say(VideoEvent.Playing(false))
        assertFalse(state.isPlaying)
        player.say(VideoEvent.Playing(true))
        assertTrue(state.isPlaying)
    }

    @Test
    fun aFailedVideoNeitherPlaysNorEnds() {
        val state = PlaybackState()
        val player = open(state)
        player.say(VideoEvent.Failed(MediaFailure.IoError))
        assertEquals(PlaybackStatus.Failed(MediaFailure.IoError), state.status)
        assertFalse(state.isPlaying)
        player.commands.clear()
        state.play()
        player.say(VideoEvent.Ended)
        assertEquals(PlaybackStatus.Failed(MediaFailure.IoError), state.status)
        assertEquals(emptyList(), player.commands)
    }

    @Test
    fun aPictureNeverPlaysAndIgnoresSeeking() {
        val state = PlaybackState()
        state.reset(video = false)
        state.pictureShown()
        assertEquals(PlaybackStatus.Ready, state.status)
        assertFalse(state.isPlaying)
        assertNull(state.duration)
        state.seekTo(1.seconds)
        assertEquals(Duration.ZERO, state.position)
    }

    @Test
    fun loopingAndVolumeReachTheOpenVideoAsTheyChange() {
        val state = PlaybackState()
        val player = open(state)
        player.commands.clear()
        state.looping = true
        state.volume = 0.5f
        state.volume = -1f
        assertEquals(listOf("looping true", "volume 0.5", "volume 0.0"), player.commands)
        assertEquals(0f, state.volume)
    }

    @Test
    fun anUnboundVideoIsNoLongerCommandedOrHeard() {
        val state = PlaybackState()
        val player = open(state)
        state.unbind(player)
        player.commands.clear()
        state.pause()
        player.say(VideoEvent.Ready(2.seconds, IntSize(320, 240)))
        assertEquals(emptyList(), player.commands)
        assertEquals(PlaybackStatus.Loading, state.status)
    }
}
