package com.xlythe.view.camera.x;

import static org.junit.Assert.assertEquals;

import android.graphics.SurfaceTexture;
import android.view.Surface;

import org.junit.After;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.annotation.Config;

import java.util.concurrent.atomic.AtomicInteger;

/** The bookkeeping that keeps a closed view's texture until CameraX releases its surfaces. */
@RunWith(RobolectricTestRunner.class)
@Config(sdk = {29, 37})
public class DisplaySurfaceReleasesTest {
    private final DisplaySurfaceReleases mReleases = new DisplaySurfaceReleases();
    private final SurfaceTexture mTexture = new SurfaceTexture(0);
    private final Surface mFirst = new Surface(mTexture);
    private final Surface mSecond = new Surface(mTexture);
    private final AtomicInteger mCalls = new AtomicInteger();

    @After
    public void releaseTheTexture() {
        mFirst.release();
        mSecond.release();
        mTexture.release();
    }

    @Test
    public void nothingHeldRunsAtOnce() {
        mReleases.whenReleased(mCalls::incrementAndGet);
        assertEquals(1, mCalls.get());
    }

    @Test
    public void aHeldSurfaceIsWaitedFor() {
        mReleases.provided(mFirst);
        mReleases.whenReleased(mCalls::incrementAndGet);
        assertEquals("CameraX still holds it", 0, mCalls.get());

        mReleases.released(mFirst);
        assertEquals(1, mCalls.get());

        // Told once, and not again by a stray result.
        mReleases.released(mFirst);
        assertEquals(1, mCalls.get());
    }

    /** A rebind gives CameraX a second surface before it let go of the first; both count. */
    @Test
    public void everySurfaceHeldIsWaitedFor() {
        mReleases.provided(mFirst);
        mReleases.provided(mSecond);
        mReleases.whenReleased(mCalls::incrementAndGet);

        mReleases.released(mSecond);
        assertEquals(0, mCalls.get());
        mReleases.released(mFirst);
        assertEquals(1, mCalls.get());
    }

    /** The camera reopening into a new view gives CameraX a surface the old view does not need. */
    @Test
    public void aSurfaceGivenAfterwardsIsNotWaitedFor() {
        mReleases.provided(mFirst);
        mReleases.whenReleased(mCalls::incrementAndGet);
        mReleases.provided(mSecond);

        mReleases.released(mFirst);
        assertEquals(1, mCalls.get());
    }

    /** Each listener waits for what was held when it was added, and runs in the order added. */
    @Test
    public void listenersRunInOrderOnceTheirOwnSurfacesAreReleased() {
        StringBuilder order = new StringBuilder();
        mReleases.provided(mFirst);
        mReleases.whenReleased(() -> order.append('a'));
        mReleases.provided(mSecond);
        mReleases.whenReleased(() -> order.append('b'));
        mReleases.whenReleased(() -> order.append('c'));

        mReleases.released(mFirst);
        assertEquals("a", order.toString());
        mReleases.released(mSecond);
        assertEquals("abc", order.toString());
    }

    @Test
    public void aSurfaceNeverGivenChangesNothing() {
        mReleases.provided(mFirst);
        mReleases.whenReleased(mCalls::incrementAndGet);

        mReleases.released(mSecond);
        assertEquals(0, mCalls.get());
    }
}
