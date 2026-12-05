package com.xlythe.view.camera.legacy;

import android.content.Context;
import android.hardware.Camera;
import android.location.Location;
import android.os.AsyncTask;
import android.util.Log;

import androidx.annotation.MainThread;
import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import androidx.annotation.WorkerThread;

import com.xlythe.view.camera.CameraErrors;
import com.xlythe.view.camera.Exif;
import com.xlythe.view.camera.ExifCaptureParameters;
import com.xlythe.view.camera.ExifNoRoomException;
import com.xlythe.view.camera.PictureCrop;

import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.util.concurrent.Executor;

import static com.xlythe.view.camera.ICameraModule.TAG;

@SuppressWarnings("deprecation")
class LegacyPictureListener implements Camera.PictureCallback {
    /** Hears how a picture turned out, on the main thread. */
    interface Callback {
        /**
         * The camera has the picture and is previewing again, or failed to, which is when it can
         * be asked for another.
         */
        @MainThread
        void onPreviewRestarted(boolean restarted);

        /** The picture was written, with its Exif. */
        @MainThread
        void onPictureSaved(@NonNull File file);

        /** The picture could not be written, for {@code cause} if the writer had one. */
        @MainThread
        void onPictureFailed(@NonNull File file, @Nullable Throwable cause);
    }

    // The file we're saving the picture to.
    private final File mFile;

    // The camera's orientation. If it's not 0, we'll have to rotate the image.
    private final int mOrientation;

    // True if the picture is mirrored
    private final boolean mIsReversed;

    // How the picture was taken, for the tags the camera's JPEG leaves out
    private final ExifCaptureParameters mExifParameters;

    // Where the context and the location the picture is tagged with come from.
    private final LegacyCameraModule mModule;

    // Where the picture is written. A burst writes its pictures one at a time, in order.
    private final Executor mExecutor;

    // The listener to notify when we're done.
    private final Callback mCallback;

    // The upright width of the shape the picture is cut to, the view's, or 0 to keep it whole
    private final int mShapeWidth;

    // Its upright height, or 0 to keep the picture whole
    private final int mShapeHeight;

    // The quality a cut picture is encoded again at, which is the one the caller asked for
    private final int mQuality;

    /** Saves a picture from takePicture, which the module shows for confirmation or fails. */
    LegacyPictureListener(File file, int orientation, boolean mirrored,
            ExifCaptureParameters exifParameters, LegacyCameraModule module) {
        this(file, orientation, mirrored, exifParameters, module, AsyncTask.THREAD_POOL_EXECUTOR,
                new Callback() {
                    @Override
                    public void onPreviewRestarted(boolean restarted) {}

                    @Override
                    public void onPictureSaved(@NonNull File saved) {
                        module.showImageConfirmation(saved);
                    }

                    @Override
                    public void onPictureFailed(@NonNull File failed, @Nullable Throwable cause) {
                        module.onImageFailed(CameraErrors.writeFailed(
                                "Could not write the picture", failed, cause));
                    }
                });
    }

    LegacyPictureListener(File file, int orientation, boolean mirrored,
            ExifCaptureParameters exifParameters, LegacyCameraModule module, Executor executor,
            Callback callback) {
        mFile = file;
        mIsReversed = mirrored;
        mOrientation = orientation;
        mExifParameters = exifParameters;
        mModule = module;
        mExecutor = executor;
        mCallback = callback;
        // A ratio asked for wins over the view's shape, as it does for the size the camera takes.
        boolean shaped = module.matchesViewShape();
        mShapeWidth = shaped ? module.getWidth() : 0;
        mShapeHeight = shaped ? module.getHeight() : 0;
        mQuality = module.getPictureQuality();
    }

    @Override
    public void onPictureTaken(final byte[] data, final Camera camera) {
        new AsyncTask<Void, Void, Boolean>() {
            /** Why the picture could not be written, read on the main thread once it is done. */
            @Nullable
            private IOException mError;

            @WorkerThread
            @Override
            protected Boolean doInBackground(Void... params) {
                try (FileOutputStream output = new FileOutputStream(mFile)) {
                    output.write(data);
                } catch (IOException e) {
                    Log.e(TAG, "Failed to write the file", e);
                    mError = e;
                    return false;
                }
                // Cut once it is on disk, where the camera's Exif can be copied onto the cut.
                cropToShape();
                try {
                    Exif exif = new Exif(mFile);
                    exif.attachTimestamp();
                    exif.attachCaptureDevice(mModule.getContext());
                    exif.attachThumbnail();
                    mExifParameters.applyTo(exif);
                    exif.rotate(mOrientation);
                    if (mIsReversed) {
                        exif.flipHorizontally();
                    }
                    Location location = mModule.getLocation();
                    if (location != null) {
                        exif.attachLocation(location);
                    }
                    ensureWritableTempDir(mModule.getContext());
                    exif.save();
                } catch (ExifNoRoomException e) {
                    // The picture keeps everything else, and is never failed over its metadata.
                    Log.w(TAG, "Saved the picture without some of its Exif tags", e);
                } catch (IOException e) {
                    Log.e(TAG, "Failed to write the file", e);
                    mError = e;
                    return false;
                }
                return true;
            }

            @MainThread
            @Override
            protected void onPostExecute(Boolean saved) {
                if (Boolean.TRUE.equals(saved)) {
                    mCallback.onPictureSaved(mFile);
                } else {
                    mCallback.onPictureFailed(mFile, mError);
                }
            }
        }.executeOnExecutor(mExecutor);
        boolean restarted;
        try {
            camera.startPreview();
            restarted = true;
        } catch (RuntimeException e) {
            // The camera was released while the picture was on its way back.
            Log.w(TAG, "Failed to restart the preview", e);
            restarted = false;
        }
        mCallback.onPreviewRestarted(restarted);
    }

    /**
     * Cuts the picture down to the view's shape, or leaves it whole when it cannot be: a picture
     * that is not cropped is better than no picture.
     */
    @WorkerThread
    private void cropToShape() {
        try {
            PictureCrop.cropJpeg(mFile, mOrientation, mShapeWidth, mShapeHeight, mQuality);
        } catch (IOException | RuntimeException | OutOfMemoryError e) {
            Log.e(TAG, "Failed to crop the picture to the view's shape", e);
        }
    }

    /**
     * Gives ExifInterface somewhere to write.
     *
     * <p>It saves through a copy of the file made in java.io.tmpdir. Newer releases point that at
     * the app's cache when the process starts; older ones leave it at /sdcard, which an app
     * without storage permission cannot write.</p>
     */
    @WorkerThread
    private static void ensureWritableTempDir(Context context) {
        File tempDir = new File(System.getProperty("java.io.tmpdir", ""));
        if (!tempDir.canWrite()) {
            System.setProperty("java.io.tmpdir", context.getCacheDir().getAbsolutePath());
        }
    }
}
