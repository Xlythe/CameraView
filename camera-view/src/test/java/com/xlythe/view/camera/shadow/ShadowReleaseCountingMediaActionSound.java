package com.xlythe.view.camera.shadow;

import android.media.MediaActionSound;

import org.robolectric.annotation.Implementation;
import org.robolectric.annotation.Implements;
import org.robolectric.shadows.ShadowMediaActionSound;

import java.util.concurrent.atomic.AtomicInteger;

/**
 * Counts the times the platform's sounds are let go, on top of everything
 * {@link ShadowMediaActionSound} does, so that a test can tell when they were let go and not only
 * that they were asked to be.
 *
 * <p>Robolectric runs no resetter for a shadow a test names in its own {@code @Config}, so such a
 * test calls {@link #reset} itself.</p>
 */
@Implements(MediaActionSound.class)
public class ShadowReleaseCountingMediaActionSound extends ShadowMediaActionSound {
    /** How many times any instance has been let go since the last reset. */
    private static final AtomicInteger sReleases = new AtomicInteger();

    /** How many times any instance has been let go since the last reset. */
    public static int getReleaseCount() {
        return sReleases.get();
    }

    /** Forgets the releases counted so far. */
    public static void reset() {
        sReleases.set(0);
    }

    @Implementation
    protected void release() {
        sReleases.incrementAndGet();
    }
}
