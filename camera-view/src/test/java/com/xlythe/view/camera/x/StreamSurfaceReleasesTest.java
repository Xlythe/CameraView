package com.xlythe.view.camera.x;

import static org.junit.Assert.assertEquals;

import android.util.Size;
import android.view.Surface;

import androidx.annotation.Nullable;

import com.xlythe.view.camera.stream.VideoRecorder;

import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.annotation.Config;

import java.util.concurrent.atomic.AtomicInteger;

/** The bookkeeping that lets a stream wait for CameraX to release its surface. */
@RunWith(RobolectricTestRunner.class)
@Config(sdk = {29, 37})
public class StreamSurfaceReleasesTest {
    private final StreamSurfaceReleases mReleases = new StreamSurfaceReleases();
    private final VideoRecorder.SurfaceProvider mProvider = provider();
    private final AtomicInteger mCalls = new AtomicInteger();

    @Test
    public void aSurfaceCameraXNeverHadIsReleasedAtOnce() {
        mReleases.whenReleased(mProvider, mCalls::incrementAndGet);
        assertEquals(1, mCalls.get());
    }

    @Test
    public void aHeldSurfaceIsReleasedWhenCameraXSaysSo() {
        mReleases.provided(mProvider);
        mReleases.whenReleased(mProvider, mCalls::incrementAndGet);
        assertEquals("CameraX still holds it", 0, mCalls.get());

        mReleases.released(mProvider);
        assertEquals(1, mCalls.get());

        // Told once, and not again by a stray result.
        mReleases.released(mProvider);
        assertEquals(1, mCalls.get());
    }

    /** A rebind gives CameraX the surface again before it let go of the first; both count. */
    @Test
    public void everySurfaceGivenHasToBeReleased() {
        mReleases.provided(mProvider);
        mReleases.provided(mProvider);
        mReleases.whenReleased(mProvider, mCalls::incrementAndGet);

        mReleases.released(mProvider);
        assertEquals(0, mCalls.get());
        mReleases.released(mProvider);
        assertEquals(1, mCalls.get());
    }

    @Test
    public void anotherProvidersReleaseIsNotThisOnes() {
        VideoRecorder.SurfaceProvider other = provider();
        mReleases.provided(mProvider);
        mReleases.provided(other);
        mReleases.whenReleased(mProvider, mCalls::incrementAndGet);

        mReleases.released(other);
        assertEquals(0, mCalls.get());
        mReleases.released(mProvider);
        assertEquals(1, mCalls.get());
    }

    private static VideoRecorder.SurfaceProvider provider() {
        return new VideoRecorder.SurfaceProvider() {
            @Override
            public Surface getSurface(int width, int height, int orientation, boolean flipped) {
                throw new AssertionError("not asked for");
            }

            @Nullable
            @Override
            public Size getMaxSize() {
                return null;
            }
        };
    }
}
