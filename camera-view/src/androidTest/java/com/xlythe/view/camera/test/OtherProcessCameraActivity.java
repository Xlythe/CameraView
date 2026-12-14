package com.xlythe.view.camera.test;

import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.os.ResultReceiver;
import android.os.SystemClock;
import android.util.Log;

import androidx.annotation.MainThread;
import androidx.annotation.Nullable;

import com.xlythe.view.camera.CameraView;

import java.lang.reflect.Field;

/**
 * A {@link CameraTestActivity} in a process of its own, which a test drives from outside.
 *
 * <p>The camera service ranks a process running a test as high as the process in front, whatever
 * its activities show, and of two clients ranked alike the newer one takes the camera. A view in
 * this process is ranked only by what it shows, so a process in front of it turns it away, as it
 * would another app's.</p>
 */
public final class OtherProcessCameraActivity extends CameraTestActivity {
    /** The {@link CameraView.Backend} name the view uses. */
    static final String EXTRA_BACKEND = "backend";
    /** The {@link ResultReceiver} told what the view does. */
    static final String EXTRA_RECEIVER = "receiver";

    /** Sent once the view is made, with {@link #EXTRA_COMMANDS} to send commands to. */
    static final int RESULT_READY = 1;
    /** Sent when the view opened and reported no failure for the whole wait. */
    static final int RESULT_OPENED = 2;
    /** Sent when the view reported a failure, with {@link #EXTRA_ERROR}. */
    static final int RESULT_FAILED = 3;
    /** Sent when the view neither opened nor reported a failure for the whole wait. */
    static final int RESULT_NOTHING = 4;
    /** Sent once the activity is destroyed, which closes the view first. */
    static final int RESULT_GONE = 5;

    /** In {@link #RESULT_READY}, the {@link ResultReceiver} that takes commands. */
    static final String EXTRA_COMMANDS = "commands";
    /** In {@link #RESULT_FAILED}, the class and message of the failure the view reported. */
    static final String EXTRA_ERROR = "error";
    /** In a result after an open, how long after asking the view opened or failed. */
    static final String EXTRA_MILLIS = "millis";
    /** In a result after an open, whether the activity was started when the view was asked. */
    static final String EXTRA_STARTED = "started";

    /**
     * Asks the view to open, then reports the first failure, or, once {@link #EXTRA_WAIT_MILLIS}
     * pass with none, whether it opened.
     */
    static final int COMMAND_OPEN = 1;
    /** Finishes the activity. */
    static final int COMMAND_FINISH = 2;
    /** In {@link #COMMAND_OPEN}, how long to look for a failure. */
    static final String EXTRA_WAIT_MILLIS = "wait_millis";

    /** Where opens and failures are logged. */
    private static final String TAG = "OtherProcessCamera";
    /** How often to look whether the view has reported a failure. */
    private static final long POLL_MILLIS = 50;

    /** Runs the commands and the looking. Main thread. */
    private final Handler handler = new Handler(Looper.getMainLooper());
    /** Where to report, or null if the caller did not ask to be told. Main thread. */
    @Nullable private ResultReceiver receiver;
    /** Whether the activity is between started and stopped. Main thread. */
    private boolean started;
    /** When the view was last asked to open, in {@link SystemClock#elapsedRealtime()}. Main thread. */
    private long askedAt;
    /** When the view last said it opened, or 0 if it hasn't since it was asked. Main thread. */
    private long openedAt;

    @Override
    protected void onCreate(@Nullable Bundle savedInstanceState) {
        // Set before the view is made, which reads it. This process has its own default.
        String backend = getIntent().getStringExtra(EXTRA_BACKEND);
        if (backend != null) {
            CameraView.setDefaultBackend(CameraView.Backend.valueOf(backend));
        }
        super.onCreate(savedInstanceState);
        DeviceState.turnTheFlashOff(getCameraView());
        getCameraView().setOnCameraStateChangedListener(
                new CameraView.OnCameraStateChangedListener() {
                    @Override public void onCameraOpened() {
                        openedAt = SystemClock.elapsedRealtime();
                    }

                    @Override public void onCameraClosed() {}
                });
        receiver = getIntent().getParcelableExtra(EXTRA_RECEIVER);
        Bundle ready = new Bundle();
        ready.putParcelable(EXTRA_COMMANDS, new ResultReceiver(handler) {
            @Override
            protected void onReceiveResult(int resultCode, Bundle resultData) {
                if (resultCode == COMMAND_OPEN) {
                    open(resultData.getLong(EXTRA_WAIT_MILLIS));
                } else {
                    finish();
                }
            }
        });
        report(RESULT_READY, ready);
    }

    @Override
    protected void onStart() {
        super.onStart();
        started = true;
    }

    @Override
    protected void onStop() {
        started = false;
        super.onStop();
    }

    @Override
    protected void onDestroy() {
        handler.removeCallbacksAndMessages(null);
        super.onDestroy();
        report(RESULT_GONE, null);
    }

    @MainThread
    private void open(long waitMillis) {
        handler.removeCallbacksAndMessages(null);
        Bundle result = new Bundle();
        result.putBoolean(EXTRA_STARTED, started);
        askedAt = SystemClock.elapsedRealtime();
        openedAt = 0;
        getCameraView().open();
        look(askedAt + waitMillis, result);
    }

    /** Reports the view's failure if it has one, else looks again until the deadline. */
    @MainThread
    private void look(long deadline, Bundle result) {
        Object error = openError();
        long now = SystemClock.elapsedRealtime();
        if (error != null) {
            Log.i(TAG, "Reported " + error + " " + (now - askedAt) + " ms after asking");
            result.putString(EXTRA_ERROR, error.getClass().getName() + ": " + error);
            result.putLong(EXTRA_MILLIS, now - askedAt);
            report(RESULT_FAILED, result);
        } else if (now >= deadline) {
            boolean opened = openedAt != 0 && getCameraView().isOpen();
            Log.i(TAG, opened ? "Opened " + (openedAt - askedAt) + " ms after asking"
                    : "Neither opened nor failed");
            result.putLong(EXTRA_MILLIS, openedAt - askedAt);
            report(opened ? RESULT_OPENED : RESULT_NOTHING, result);
        } else {
            handler.postDelayed(() -> look(deadline, result), POLL_MILLIS);
        }
    }

    /**
     * Why the view last failed to open, or null.
     *
     * <p>Read where a capture asked of a camera that isn't open reads it, since a listener for it
     * isn't on every branch this runs against.</p>
     */
    @Nullable
    private Object openError() {
        try {
            Field field = CameraView.class.getDeclaredField("mOpenError");
            field.setAccessible(true);
            return field.get(getCameraView());
        } catch (ReflectiveOperationException e) {
            throw new AssertionError(e);
        }
    }

    private void report(int result, @Nullable Bundle data) {
        if (receiver != null) {
            receiver.send(result, data);
        }
    }
}
