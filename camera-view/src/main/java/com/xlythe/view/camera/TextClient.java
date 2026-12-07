package com.xlythe.view.camera;

import android.graphics.Bitmap;
import android.util.Log;

import androidx.annotation.AnyThread;
import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import androidx.annotation.RequiresApi;
import androidx.annotation.VisibleForTesting;
import androidx.annotation.WorkerThread;

import com.google.mlkit.common.sdkinternal.MlKitContext;
import com.google.mlkit.vision.common.InputImage;
import com.xlythe.view.camera.text.TextRecognizer;

import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executor;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;

/**
 * One script's ML Kit text client, built off the caller's thread. ML Kit reads its version from
 * the app's files for the first client in a process, and again for the first picture it is given,
 * which is too slow for the main thread that starts recognition and that the original camera API
 * hands its frames to. So the client is built, and handed a first picture, on a thread of its
 * own: worker threads wait for it, and the main thread goes without until it is ready.
 *
 * <p>Building a client throws where ML Kit was never initialised. That is checked as this is
 * made, without building one, so that a caller still declines at once.</p>
 */
@RequiresApi(21)
@AnyThread
final class TextClient {
    /** The tag this logs under, as {@link MlKitText} does. */
    private static final String TAG = "TextRecognizer";

    /**
     * Builds clients, one at a time, so that what waits on a build can be queued behind it. Its
     * thread ends when idle. Null until first used, or a test's own.
     */
    @Nullable
    private static Executor sBuilder;

    /** Where this client is built, and where {@link #whenBuilt} runs, after the build. */
    private final Executor mBuilder;

    /** Opens once the build has ended, whether or not it built a client. */
    private final CountDownLatch mBuilt = new CountDownLatch(1);

    /** The client, from when it is built until it is closed. Guarded by this. */
    @Nullable
    private com.google.mlkit.vision.text.TextRecognizer mClient;

    /** Reads with {@link #mClient}, and is set and cleared with it. Guarded by this. */
    @Nullable
    private TextReader mReader;

    /** Whether {@link #close} was called, so that a client built after it is closed at once. */
    private boolean mClosed;

    /**
     * Starts building a script's client.
     *
     * @throws IllegalStateException where ML Kit was never initialised, as building it would
     */
    TextClient(@TextRecognizer.Script int script) {
        // What building the client throws first where nothing initialised ML Kit, and it reads
        // nothing from disk.
        MlKitContext.getInstance();
        mBuilder = builder();
        mBuilder.execute(() -> build(script));
    }

    @WorkerThread
    private void build(@TextRecognizer.Script int script) {
        try {
            com.google.mlkit.vision.text.TextRecognizer client;
            try {
                client = MlKitText.client(script);
            } catch (RuntimeException | LinkageError error) {
                Log.w(TAG, "Text recognition is unavailable: ML Kit could not build its client",
                        error);
                return;
            }
            try {
                // Has ML Kit read its version for pictures here rather than at the first frame,
                // which the original camera API reads on the main thread.
                InputImage.fromBitmap(Bitmap.createBitmap(1, 1, Bitmap.Config.ARGB_8888), 0);
            } catch (RuntimeException | LinkageError error) {
                Log.w(TAG, "ML Kit could not take a first picture", error);
            }
            synchronized (this) {
                if (mClosed) {
                    client.close();
                } else {
                    mClient = client;
                    mReader = new TextReader(client);
                }
            }
        } finally {
            mBuilt.countDown();
        }
    }

    /**
     * The reader over the client, or null while it is being built, where it could not be, or
     * once closed.
     */
    @Nullable
    synchronized TextReader reader() {
        return mReader;
    }

    /**
     * The reader over the client, waiting for it to be built: null where it could not be, or
     * once closed.
     */
    @WorkerThread
    @Nullable
    TextReader awaitReader() {
        try {
            mBuilt.await();
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return null;
        }
        return reader();
    }

    /** Runs a task once the client's build has ended, on the thread that built it. */
    void whenBuilt(@NonNull Runnable task) {
        // The builder runs one task at a time, in order, so this runs after the build.
        mBuilder.execute(task);
    }

    /** Closes the client, now or as soon as it is built. */
    synchronized void close() {
        if (mClosed) {
            return;
        }
        mClosed = true;
        mReader = null;
        if (mClient != null) {
            mClient.close();
            mClient = null;
        }
    }

    /** Sets where clients are built; tests build on their own thread, or hold the builds back. */
    @VisibleForTesting
    static synchronized void setBuilder(@Nullable Executor executor) {
        sBuilder = executor;
    }

    @NonNull
    private static synchronized Executor builder() {
        if (sBuilder == null) {
            ThreadPoolExecutor executor = new ThreadPoolExecutor(1, 1, 2, TimeUnit.SECONDS,
                    new LinkedBlockingQueue<Runnable>(), runnable -> {
                        Thread thread = new Thread(runnable, "CameraView-TextClient");
                        thread.setDaemon(true);
                        return thread;
                    });
            executor.allowCoreThreadTimeOut(true);
            sBuilder = executor;
        }
        return sBuilder;
    }
}
