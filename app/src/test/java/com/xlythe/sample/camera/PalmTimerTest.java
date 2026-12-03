package com.xlythe.sample.camera;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertSame;
import static org.junit.Assert.assertTrue;

import android.Manifest;
import android.content.Context;
import android.os.Looper;

import androidx.annotation.NonNull;

import com.xlythe.view.camera.CameraView;
import com.xlythe.view.camera.FrameStream;
import com.xlythe.view.camera.PalmDetector;

import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.RuntimeEnvironment;
import org.robolectric.Shadows;
import org.robolectric.annotation.Config;

import java.io.Closeable;
import java.io.File;
import java.io.IOException;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.Executor;

/**
 * The sample's palm timer: off until it is turned on, then the camera's frames go to the palm
 * detector, and a raised palm starts the self-timer.
 */
@RunWith(RobolectricTestRunner.class)
@Config(minSdk = 33)
public class PalmTimerTest {
    /** The model the fake source hands back. */
    private final File mModel = new File("gesture_recognizer.task");
    /** The fake camera the timer watches. */
    private FakeCamera mCamera;
    /** The detector the timer built, once it has. */
    private FakeDetector mDetector;
    /** How many times the model was fetched. */
    private int mFetches;
    /** How many palms reached the timer's listener. */
    private int mPalms;
    /** How many times the timer said it cannot run. */
    private int mUnavailable;

    @Before
    public void setUp() {
        Context context = RuntimeEnvironment.getApplication();
        Shadows.shadowOf(RuntimeEnvironment.getApplication())
                .grantPermissions(Manifest.permission.CAMERA);
        mCamera = new FakeCamera(context);
    }

    /** Nothing is fetched, built or watched until the timer is turned on. */
    @Test
    public void itIsOffUntilTurnedOn() {
        PalmTimer timer = timer(Runnable::run);

        timer.onCameraOpened();
        idle();

        assertFalse(timer.isEnabled());
        assertEquals(0, mFetches);
        assertNull(mCamera.mAnalyzer);
    }

    /**
     * Turned on, the timer hands the camera's frames, at 640 by 480 at most, to the detector, and
     * a palm it reports starts the self-timer.
     */
    @Test
    public void aRaisedPalmStartsTheTimer() {
        PalmTimer timer = timer(Runnable::run);

        timer.setEnabled(true);
        idle();

        assertTrue(timer.isEnabled());
        assertSame("the detector watches the camera's frames", mDetector, mCamera.mAnalyzer);
        assertEquals(PalmTimer.FRAME_SIZE, mCamera.mParams.getMaxSize());
        assertEquals(mModel, mDetector.mModel);

        mDetector.palm();

        assertEquals(1, mPalms);
    }

    /** Turned off, the camera stops handing out frames and the model is released. */
    @Test
    public void turningItOffStopsAndReleases() {
        PalmTimer timer = timer(Runnable::run);
        timer.setEnabled(true);
        idle();
        FakeDetector detector = mDetector;

        timer.setEnabled(false);

        assertNull(mCamera.mAnalyzer);
        assertTrue("the model is released", detector.mClosed);
    }

    /** Turned on before the camera opens, it starts watching once it does. */
    @Test
    public void itWaitsForTheCamera() {
        mCamera.mOpen = false;
        PalmTimer timer = timer(Runnable::run);
        timer.setEnabled(true);
        idle();
        assertNull(mCamera.mAnalyzer);

        mCamera.mOpen = true;
        timer.onCameraOpened();

        assertSame(mDetector, mCamera.mAnalyzer);
    }

    /** A model that cannot be fetched turns the timer off, and says so. */
    @Test
    public void anUnreachableModelTurnsItOff() {
        PalmTimer timer = new PalmTimer(mCamera, () -> {
            throw new IOException("offline");
        }, this::detector, Runnable::run, listener());

        timer.setEnabled(true);
        idle();

        assertFalse(timer.isEnabled());
        assertEquals(1, mUnavailable);
        assertNull(mCamera.mAnalyzer);
    }

    /** A detector that cannot start, without MediaPipe say, turns the timer off, and says so. */
    @Test
    public void aDetectorThatCannotStartTurnsItOff() {
        PalmTimer timer = new PalmTimer(mCamera, this::fetch, (model, palms) -> {
            throw new IllegalStateException("no MediaPipe");
        }, Runnable::run, listener());

        timer.setEnabled(true);
        idle();

        assertFalse(timer.isEnabled());
        assertEquals(1, mUnavailable);
    }

    /**
     * Turned on, off and on while the model is still coming, it is fetched once; and a model that
     * arrives after the timer is released builds nothing.
     */
    @Test
    public void aModelStillComingIsFetchedOnceAndDroppedOnRelease() {
        List<Runnable> waiting = new ArrayList<>();
        PalmTimer timer = timer(waiting::add);

        timer.setEnabled(true);
        timer.setEnabled(false);
        timer.setEnabled(true);
        assertEquals("one fetch", 1, waiting.size());

        timer.release();
        waiting.get(0).run();
        idle();

        assertNull("nothing is built for a released timer", mDetector);
        assertNull(mCamera.mAnalyzer);
    }

    /** A timer whose model is fetched on the given executor. */
    @NonNull
    private PalmTimer timer(@NonNull Executor background) {
        return new PalmTimer(mCamera, this::fetch, this::detector, background, listener());
    }

    @NonNull
    private File fetch() {
        mFetches++;
        return mModel;
    }

    @NonNull
    private FrameStream.Analyzer detector(@NonNull File model,
            @NonNull PalmDetector.Listener listener) {
        mDetector = new FakeDetector(model, listener);
        return mDetector;
    }

    @NonNull
    private PalmTimer.Listener listener() {
        return new PalmTimer.Listener() {
            @Override
            public void onPalm() {
                mPalms++;
            }

            @Override
            public void onUnavailable() {
                mUnavailable++;
            }
        };
    }

    /** Runs what the timer posted back to the main thread. */
    private static void idle() {
        Shadows.shadowOf(Looper.getMainLooper()).idle();
    }

    /** A camera that is open, or not, as the test says, and records the analysis asked of it. */
    private static final class FakeCamera extends CameraView {
        /** Whether the camera says it is open. */
        boolean mOpen = true;
        /** The analyzer frames go to, or null while none do. */
        FrameStream.Analyzer mAnalyzer;
        /** What the analysis was asked for. */
        FrameStream.Params mParams;

        FakeCamera(@NonNull Context context) {
            super(context);
        }

        @Override
        public synchronized boolean isOpen() {
            return mOpen;
        }

        @Override
        public boolean startFrameAnalysis(@NonNull FrameStream.Analyzer analyzer,
                @NonNull FrameStream.Params params) {
            mAnalyzer = analyzer;
            mParams = params;
            return true;
        }

        @Override
        public void stopFrameAnalysis() {
            mAnalyzer = null;
        }

        @Override
        public boolean isAnalyzingFrames() {
            return mAnalyzer != null;
        }
    }

    /** Stands in for PalmDetector, which needs MediaPipe's model: reports a palm when told to. */
    private static final class FakeDetector implements FrameStream.Analyzer, Closeable {
        /** The model it was built over. */
        final File mModel;
        /** Hears the palms. */
        private final PalmDetector.Listener mListener;
        /** Whether it was released. */
        boolean mClosed;

        FakeDetector(@NonNull File model, @NonNull PalmDetector.Listener listener) {
            mModel = model;
            mListener = listener;
        }

        /** Reports a palm, as PalmDetector does on the main thread once one is held up. */
        void palm() {
            mListener.onPalm();
        }

        @Override
        public void onFrame(@NonNull FrameStream.Frame frame) {}

        @Override
        public void close() {
            mClosed = true;
        }
    }
}
