package com.xlythe.view.camera;

import android.content.Context;
import android.hardware.Camera;
import android.media.AudioAttributes;
import android.media.AudioManager;
import android.media.MediaActionSound;
import android.media.SoundPool;
import android.os.Build;
import android.util.Log;

import androidx.annotation.AnyThread;
import androidx.annotation.IntDef;
import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import androidx.annotation.RawRes;
import androidx.annotation.RequiresApi;
import androidx.annotation.VisibleForTesting;
import androidx.annotation.WorkerThread;

import java.lang.annotation.Retention;
import java.lang.annotation.RetentionPolicy;
import java.util.concurrent.Executor;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;

import static com.xlythe.view.camera.ICameraModule.TAG;

/**
 * The platform's shutter click and recording tones, played where a caller wants them and always
 * where the law requires them. The click can be swapped for a sound of the app's own.
 *
 * <p>Only the old camera API has the platform play these itself. Camera2 and CameraX leave them
 * to the app, which in Japan and Korea is obliged to play them.</p>
 *
 * <p>Below API 16 there is no {@link MediaActionSound}, and nothing here plays: only the old
 * camera API runs there, and it plays its own click.</p>
 *
 * <p>Loading a sound reads its file, and the camera opens on the main thread, so sounds load on a
 * thread of their own. A sound asked for before it has loaded plays as soon as it has.</p>
 */
@AnyThread
final class CameraSounds {
    /** The sounds a camera plays for a capture, of the four {@link MediaActionSound} has. */
    @IntDef({
            MediaActionSound.SHUTTER_CLICK,
            MediaActionSound.START_VIDEO_RECORDING,
            MediaActionSound.STOP_VIDEO_RECORDING})
    @Retention(RetentionPolicy.SOURCE)
    @interface Sound {}

    /**
     * Loads sounds, one at a time and in the order asked, so that a sound asked for while loading
     * plays once it has loaded. Its thread ends when idle. Null until first used, or a test's own.
     */
    @Nullable
    private static Executor sLoader;

    /**
     * Set once its sounds have loaded, and released with the camera, since it holds a sound pool.
     * Always null below API 16.
     */
    @Nullable
    private MediaActionSound mSound;

    /** Whether {@link #mSound} is loading, so that it loads once however often it is asked. */
    private boolean mSoundLoading;

    /** Counts releases, so that a load that ends after one releases what it loaded. */
    private int mGeneration;

    /** The app's own shutter sound, or 0 for the platform's click. */
    @RawRes
    private int mShutterSoundRes;

    /** Holds the app's shutter sound. Null while there is none, or until it is loaded. */
    @Nullable
    private SoundPool mShutterSoundPool;

    /** The app's shutter sound within {@link #mShutterSoundPool}, or 0 until it has loaded. */
    private int mShutterSoundId;

    /** Starts loading the sounds ahead of the first capture, so its click is not late. */
    synchronized void load(@NonNull Context context) {
        if (mSound == null && !mSoundLoading
                && Build.VERSION.SDK_INT >= Build.VERSION_CODES.JELLY_BEAN) {
            mSoundLoading = true;
            int generation = mGeneration;
            loader().execute(() -> loadPlatformSounds(generation));
        }
        if (mShutterSoundRes != 0 && mShutterSoundPool == null) {
            loadShutterSound(context.getApplicationContext(), mShutterSoundRes);
        }
    }

    /**
     * Loads the platform's sounds, each of which reads its file, outside the lock, so that a
     * sound played meanwhile is not held up behind the reads.
     */
    @RequiresApi(Build.VERSION_CODES.JELLY_BEAN)
    @WorkerThread
    private void loadPlatformSounds(int generation) {
        MediaActionSound sound = new MediaActionSound();
        sound.load(MediaActionSound.SHUTTER_CLICK);
        sound.load(MediaActionSound.START_VIDEO_RECORDING);
        sound.load(MediaActionSound.STOP_VIDEO_RECORDING);
        sound.load(MediaActionSound.FOCUS_COMPLETE);
        synchronized (this) {
            if (generation != mGeneration) {
                // Released while loading: the camera these were for has gone.
                sound.release();
                return;
            }
            mSound = sound;
            mSoundLoading = false;
        }
    }

    /**
     * Loads the app's shutter sound into a pool with the same audio attributes as the platform's
     * click, so it is just as audible where a shutter sound is required. The load reads the sound
     * from the app, so it runs on the loader.
     */
    private void loadShutterSound(@NonNull Context context, @RawRes int soundRes) {
        SoundPool pool = newShutterSoundPool();
        pool.setOnLoadCompleteListener((loaded, sampleId, status) -> onShutterSoundLoaded(
                loaded, sampleId, status));
        mShutterSoundPool = pool;
        mShutterSoundId = 0;
        loader().execute(() -> {
            if (pool.load(context, soundRes, 1 /* priority */) == 0) {
                Log.w(TAG, "Could not load the shutter sound; the platform's click plays instead");
            }
        });
    }

    /**
     * A pool for one sound. Below API 21 a pool takes a stream type rather than attributes, and
     * the system stream is the closest to the platform's click.
     */
    @SuppressWarnings("deprecation")
    @NonNull
    private static SoundPool newShutterSoundPool() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.LOLLIPOP) {
            return new SoundPool(1 /* maxStreams */, AudioManager.STREAM_SYSTEM, 0 /* quality */);
        }
        return new SoundPool.Builder()
                .setMaxStreams(1)
                .setAudioAttributes(new AudioAttributes.Builder()
                        .setUsage(AudioAttributes.USAGE_ASSISTANCE_SONIFICATION)
                        .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION)
                        .setFlags(AudioAttributes.FLAG_AUDIBILITY_ENFORCED)
                        .build())
                .build();
    }

    private synchronized void onShutterSoundLoaded(SoundPool pool, int sampleId, int status) {
        if (pool != mShutterSoundPool) {
            return;
        }
        if (status == 0) {
            mShutterSoundId = sampleId;
        } else {
            Log.w(TAG, "Could not load the shutter sound; the platform's click plays instead");
        }
    }

    /**
     * Plays the platform's short focus beep, as a count's tick, only where the caller asked for
     * sounds: no law requires a tick.
     */
    synchronized void playTick(@NonNull Context context, boolean wanted) {
        if (!wanted) {
            return;
        }
        load(context);
        playPlatformSound(MediaActionSound.FOCUS_COMPLETE);
    }

    /**
     * Plays one of {@link MediaActionSound}'s sounds, or the app's own in place of the click.
     *
     * @param wanted whether the caller asked for sounds; ignored where they are required
     */
    synchronized void play(@NonNull Context context, @Sound int sound, boolean wanted) {
        if (!wanted && !isRequired()) {
            return;
        }
        load(context);
        if (sound == MediaActionSound.SHUTTER_CLICK && mShutterSoundId != 0) {
            mShutterSoundPool.play(mShutterSoundId, 1f, 1f, 1 /* priority */, 0 /* loop */, 1f);
            return;
        }
        // Includes a shutter sound that has not finished loading: a click late in arriving is
        // better than a picture taken in silence.
        playPlatformSound(sound);
    }

    /**
     * Plays one of the platform's sounds now if they have loaded, and otherwise once they have:
     * a sound late in arriving is better than none, and playing one that has not loaded would
     * read its file on the caller's thread. Called with the lock held.
     */
    private void playPlatformSound(int sound) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.JELLY_BEAN) {
            return;
        }
        if (mSound != null) {
            mSound.play(sound);
            return;
        }
        int generation = mGeneration;
        // Queued behind the load, which the loader runs first.
        loader().execute(() -> playOnceLoaded(generation, sound));
    }

    @WorkerThread
    private synchronized void playOnceLoaded(int generation, int sound) {
        if (generation == mGeneration && mSound != null
                && Build.VERSION.SDK_INT >= Build.VERSION_CODES.JELLY_BEAN) {
            mSound.play(sound);
        }
    }

    /** Sets the app's own shutter sound, or 0 for the platform's click. */
    synchronized void setShutterSound(@RawRes int soundRes) {
        if (soundRes == mShutterSoundRes) {
            return;
        }
        mShutterSoundRes = soundRes;
        releaseShutterSound();
    }

    @RawRes
    synchronized int getShutterSound() {
        return mShutterSoundRes;
    }

    /**
     * Lets the sounds go with the camera. They are let go on the loader, after any load still
     * running there: letting a sound pool go waits for its threads to stop, and the camera closes
     * on the main thread.
     */
    synchronized void release() {
        MediaActionSound sound = mSound;
        mSound = null;
        mSoundLoading = false;
        mGeneration++;
        if (sound != null && Build.VERSION.SDK_INT >= Build.VERSION_CODES.JELLY_BEAN) {
            loader().execute(sound::release);
        }
        releaseShutterSound();
    }

    /**
     * Releases the app's shutter sound on the loader, after any load of it still running there,
     * so that a pool is never released while the sound is being read into it.
     */
    private void releaseShutterSound() {
        SoundPool pool = mShutterSoundPool;
        mShutterSoundPool = null;
        mShutterSoundId = 0;
        if (pool != null) {
            loader().execute(pool::release);
        }
    }

    /** Sets where sounds load; tests load on their own thread, or hold the loads back. */
    @VisibleForTesting
    static synchronized void setLoader(@Nullable Executor executor) {
        sLoader = executor;
    }

    @NonNull
    private static synchronized Executor loader() {
        if (sLoader == null) {
            ThreadPoolExecutor executor = new ThreadPoolExecutor(1, 1, 2, TimeUnit.SECONDS,
                    new LinkedBlockingQueue<Runnable>(), runnable -> {
                        Thread thread = new Thread(runnable, "CameraView-Sounds");
                        thread.setDaemon(true);
                        return thread;
                    });
            executor.allowCoreThreadTimeOut(true);
            sLoader = executor;
        }
        return sLoader;
    }

    @VisibleForTesting
    @Nullable
    synchronized SoundPool getShutterSoundPool() {
        return mShutterSoundPool;
    }

    /**
     * Whether this device must play camera sounds, which some countries require.
     *
     * <p>Before API 33 the old camera API is the only place the platform says so, and before API
     * 17 it cannot be silenced at all. If it cannot be asked, the sound plays: silencing a
     * required one is the worse mistake.</p>
     */
    @SuppressWarnings("deprecation")
    static boolean isRequired() {
        if (Build.VERSION.SDK_INT >= 33) {
            return MediaActionSound.mustPlayShutterSound();
        }
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.JELLY_BEAN_MR1) {
            return true;
        }
        try {
            Camera.CameraInfo info = new Camera.CameraInfo();
            for (int i = 0; i < Camera.getNumberOfCameras(); i++) {
                Camera.getCameraInfo(i, info);
                if (!info.canDisableShutterSound) {
                    return true;
                }
            }
            return false;
        } catch (RuntimeException e) {
            Log.w(TAG, "Could not ask whether camera sounds may be silenced", e);
            return true;
        }
    }
}
