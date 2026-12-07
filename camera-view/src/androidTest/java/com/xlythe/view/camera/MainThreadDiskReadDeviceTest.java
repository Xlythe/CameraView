package com.xlythe.view.camera;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertTrue;

import android.app.Instrumentation;
import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Paint;
import android.graphics.Typeface;
import android.os.StrictMode;
import android.os.strictmode.DiskReadViolation;
import android.os.strictmode.Violation;
import android.util.Log;

import androidx.annotation.NonNull;
import androidx.test.ext.junit.runners.AndroidJUnit4;
import androidx.test.filters.SdkSuppress;
import androidx.test.platform.app.InstrumentationRegistry;

import com.xlythe.view.camera.text.RecognizedText;
import com.xlythe.view.camera.text.TextRecognizer;

import org.junit.After;
import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

/**
 * Loading the camera's sounds, starting text recognition and reading a preview frame's text read
 * nothing from disk on the main thread, where an app opens the camera and starts recognition and
 * the original camera API hands over its frames, as StrictMode's disk read check sees it. The
 * reads happen on the threads the library gives them.
 *
 * <p>Each sound reads its file whenever it loads. ML Kit reads its version from the app's files
 * once a process, so the text tests show the most each run on its own, in a fresh process; ML
 * Kit used earlier leaves them nothing to read.</p>
 */
@RunWith(AndroidJUnit4.class)
@SdkSuppress(minSdkVersion = 28) // StrictMode hands violations to a listener from API 28.
public final class MainThreadDiskReadDeviceTest {
    /** The tag this logs under. */
    private static final String TAG = "MainThreadDiskRead";
    /** How long ML Kit is given to read a picture, its first run included. */
    private static final long READ_SECONDS = 60;
    /** A preview frame's size, as the original camera API hands one over. */
    private static final int PREVIEW_WIDTH = 640;
    private static final int PREVIEW_HEIGHT = 480;

    /** Runs what is asked of the main thread. */
    private final Instrumentation mInstrumentation = InstrumentationRegistry.getInstrumentation();
    /** The app under test. */
    private final Context mContext = mInstrumentation.getTargetContext();
    /** The disk reads StrictMode saw on the main thread. */
    private final List<String> mMainReads = Collections.synchronizedList(new ArrayList<>());
    /** The disk reads StrictMode saw on the thread the library loads sounds and builds on. */
    private final List<String> mWorkerReads = Collections.synchronizedList(new ArrayList<>());
    /** Stands in for the library's own loader, watched by StrictMode as the main thread is. */
    private ExecutorService mWorker;

    @Before
    public void watchTheWorker() {
        mWorker = Executors.newSingleThreadExecutor(runnable -> new Thread(() -> {
            StrictMode.setThreadPolicy(policy(mWorkerReads));
            runnable.run();
        }, "WatchedWorker"));
        CameraSounds.setLoader(mWorker);
        TextClient.setBuilder(mWorker);
    }

    @After
    public void restoreTheLibrarysThreads() throws InterruptedException {
        CameraSounds.setLoader(null);
        TextClient.setBuilder(null);
        mWorker.shutdown();
        mWorker.awaitTermination(10, TimeUnit.SECONDS);
    }

    @Test
    public void loadingTheSoundsReadsNothingOnTheMainThread() throws Exception {
        CameraSounds sounds = new CameraSounds();
        try {
            onTheMainThread(() -> sounds.load(mContext));
            drainTheWorker();

            assertEquals("disk reads on the main thread", Collections.emptyList(), mMainReads);
            assertTrue("the sounds were read, on the loader", !mWorkerReads.isEmpty());
        } finally {
            sounds.release();
        }
    }

    @Test
    public void startingTextRecognitionReadsNothingOnTheMainThread() throws Exception {
        CameraView cameraView = onTheMainThread(() -> new CameraView(mContext));
        CameraView.TextRecognitionListener listener = text -> {};
        CountDownLatch read = new CountDownLatch(1);
        AtomicReference<RecognizedText> recognized = new AtomicReference<>();
        Bitmap picture = picture("MAIN THREAD");
        List<FramingAnalysis.TextReader> framing = new ArrayList<>();
        List<CameraXTextAnalyzer> analyzers = new ArrayList<>();
        List<TextScanner> scanners = new ArrayList<>();

        onTheMainThread(() -> {
            // Each way the library starts reading text, as an app's main thread calls it.
            framing.add(new FramingText(TextRecognizer.SCRIPT_LATIN));
            analyzers.add(new CameraXTextAnalyzer(listener, Runnable::run, cameraView,
                    TextRecognizer.SCRIPT_LATIN));
            scanners.add(new TextScanner(cameraView, listener, TextRecognizer.SCRIPT_LATIN));
            TextRecognizer.recognize(picture, TextRecognizer.SCRIPT_LATIN,
                    new TextRecognizer.Callback() {
                        @Override
                        public void onTextRecognized(@NonNull RecognizedText text) {
                            recognized.set(text);
                            read.countDown();
                        }

                        @Override
                        public void onFailure() {
                            read.countDown();
                        }
                    });
            return null;
        });
        try {
            assertTrue("the picture was read", read.await(READ_SECONDS, TimeUnit.SECONDS));
            drainTheWorker();

            assertEquals("disk reads on the main thread", Collections.emptyList(), mMainReads);
            Log.i(TAG, "Disk reads on the thread that built the clients: " + mWorkerReads.size());
            assertNotNull("the picture's text was recognised", recognized.get());
            assertTrue("read as " + recognized.get().getText(),
                    recognized.get().getText().contains("MAIN"));
        } finally {
            onTheMainThread(() -> {
                framing.get(0).close();
                analyzers.get(0).close();
                scanners.get(0).stop();
                return null;
            });
        }
    }

    /**
     * The original camera API hands its preview frames to the scanner on the main thread, which
     * reads each once the client is built. ML Kit reads its version from the app's files for the
     * first picture it is given in a process, which the build has done by then.
     */
    @Test
    public void readingAPreviewFrameReadsNothingOnTheMainThread() throws Exception {
        TextClient client = onTheMainThread(() -> new TextClient(TextRecognizer.SCRIPT_LATIN));
        try {
            TextReader reader = client.awaitReader();
            assertNotNull("the client was built", reader);

            onTheMainThread(() -> reader.read(new byte[PREVIEW_WIDTH * PREVIEW_HEIGHT * 3 / 2],
                    PREVIEW_WIDTH, PREVIEW_HEIGHT, 0));

            assertEquals("disk reads on the main thread", Collections.emptyList(), mMainReads);
        } finally {
            onTheMainThread(client::close);
        }
    }

    /**
     * Runs a task on the main thread with StrictMode watching for disk reads. StrictMode reports
     * what it saw once the main thread's message ends, to the listener set then, so the policy
     * comes off in a later message.
     */
    private <T> T onTheMainThread(@NonNull Task<T> task) {
        AtomicReference<T> result = new AtomicReference<>();
        AtomicReference<StrictMode.ThreadPolicy> before = new AtomicReference<>();
        mInstrumentation.runOnMainSync(() -> {
            before.set(StrictMode.getThreadPolicy());
            StrictMode.setThreadPolicy(policy(mMainReads));
            result.set(task.run());
        });
        mInstrumentation.runOnMainSync(() -> StrictMode.setThreadPolicy(before.get()));
        return result.get();
    }

    private void onTheMainThread(@NonNull Runnable task) {
        onTheMainThread(() -> {
            task.run();
            return null;
        });
    }

    /** Waits for what was handed to the worker, and what that handed on, to finish. */
    private void drainTheWorker() throws Exception {
        mWorker.submit(() -> {}).get(READ_SECONDS, TimeUnit.SECONDS);
    }

    /** Watches a thread for disk reads, noting each where it was made. */
    @NonNull
    private static StrictMode.ThreadPolicy policy(@NonNull List<String> reads) {
        return new StrictMode.ThreadPolicy.Builder()
                .detectDiskReads()
                .penaltyLog()
                .penaltyListener(Runnable::run, violation -> {
                    if (violation instanceof DiskReadViolation) {
                        reads.add(where(violation));
                    }
                })
                .build();
    }

    /** The frames below StrictMode's own, which say what read the disk. */
    @NonNull
    private static String where(@NonNull Violation violation) {
        StringBuilder where = new StringBuilder();
        int shown = 0;
        for (StackTraceElement frame : violation.getStackTrace()) {
            String name = frame.getClassName();
            if (name.startsWith("android.os.StrictMode") || name.startsWith("dalvik.system")) {
                continue;
            }
            where.append("\n  at ").append(frame);
            if (++shown == 12) {
                break;
            }
        }
        return where.toString();
    }

    /** Black words on white, large enough for ML Kit to read at once. */
    @NonNull
    private static Bitmap picture(@NonNull String words) {
        Bitmap picture = Bitmap.createBitmap(960, 320, Bitmap.Config.ARGB_8888);
        Canvas canvas = new Canvas(picture);
        canvas.drawColor(Color.WHITE);
        Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);
        paint.setColor(Color.BLACK);
        paint.setTextSize(96);
        paint.setTypeface(Typeface.DEFAULT_BOLD);
        canvas.drawText(words, 48, 200, paint);
        return picture;
    }

    /** Work for the main thread that answers. */
    private interface Task<T> {
        T run();
    }
}
