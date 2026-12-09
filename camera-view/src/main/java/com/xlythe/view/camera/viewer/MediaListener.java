package com.xlythe.view.camera.viewer;

import androidx.annotation.MainThread;

/**
 * Hears whether a {@link MediaView} could show what it was given, and when what it shows starts
 * and stops playing. Each is called on the main thread. Loading and failing are reported at most
 * once for each file. A video or recording that showed and then cannot play, because the device's
 * decoder gives up on it, is reported as loaded and then as failed.
 *
 * <p>Playback is reported once for each change, whatever made it: a tap, {@link MediaView#play()}
 * or {@link MediaView#pause()}, a playback key or a headset's button, the view leaving its window,
 * another file taking its place, or the file's end. A file that plays reports
 * {@link #onPlaybackStarted()} after {@link #onMediaLoaded(int)}, and each stop after a start, so
 * the same change is never reported twice in a row. Videos, 360° videos, recordings, animations
 * and a held motion photo's clip report playback; pictures never do.
 */
public interface MediaListener {
    /**
     * The file is showing, as the kind of media it was found to be or was set to show as.
     *
     * @param type one of {@link MediaView}'s media types
     */
    @MainThread
    default void onMediaLoaded(@MediaView.MediaType int type) {}

    /**
     * The file could not be shown: it is missing or unreadable, or this device cannot decode
     * it. MediaView shows its error placeholder in its place.
     */
    @MainThread
    default void onMediaFailed() {}

    /**
     * What shows starts playing, from the start or from where it was paused. An animation starts
     * by itself once it is decoded, and again when its view is put back on the screen.
     */
    @MainThread
    default void onPlaybackStarted() {}

    /**
     * What was playing stops before its end: it was paused, its view left the window, another
     * file took its place, a motion photo's clip was let go, or it can no longer play, which
     * {@link #onMediaFailed()} then reports.
     */
    @MainThread
    default void onPlaybackPaused() {}

    /**
     * What was playing reached its end. A looping video, and an animation that loops forever, as
     * GIFs and animated WebPs do, never end: they report only starts and pauses. An animated PNG
     * that plays a set number of times ends after the last.
     */
    @MainThread
    default void onPlaybackEnded() {}
}
