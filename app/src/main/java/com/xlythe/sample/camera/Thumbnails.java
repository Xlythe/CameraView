package com.xlythe.sample.camera;

import static com.xlythe.sample.camera.MainActivity.TAG;

import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.graphics.Matrix;
import android.media.MediaMetadataRetriever;
import android.net.Uri;
import android.os.Build;
import android.util.Log;
import android.util.Size;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import androidx.annotation.WorkerThread;

import com.xlythe.view.camera.MediaTags;

import java.io.IOException;
import java.io.InputStream;

/** Small pictures of what the camera filed, for a gallery button or a chat. */
final class Thumbnails {
    private Thumbnails() {}

    /**
     * A picture or video at about the size given, or null if it can't be read. The platform
     * makes it from Android 10; otherwise a picture is decoded small, and a video gives its first
     * frame.
     */
    @WorkerThread
    @Nullable
    static Bitmap load(@NonNull Context context, @NonNull Uri uri, int size) {
        try {
            // The platform's thumbnails are for content, such as the gallery's; a file of the
            // app's own, such as a picture sent in the chat, is decoded small.
            if (Build.VERSION.SDK_INT >= 29 && "content".equals(uri.getScheme())) {
                return context.getContentResolver().loadThumbnail(uri, new Size(size, size), null);
            }
            String type = context.getContentResolver().getType(uri);
            if (type != null && type.startsWith("video/")) {
                MediaMetadataRetriever retriever = new MediaMetadataRetriever();
                try {
                    retriever.setDataSource(context, uri);
                    return retriever.getFrameAtTime(0);
                } finally {
                    retriever.release();
                }
            }
            BitmapFactory.Options bounds = new BitmapFactory.Options();
            bounds.inJustDecodeBounds = true;
            decode(context, uri, bounds);
            BitmapFactory.Options options = new BitmapFactory.Options();
            options.inSampleSize = 1;
            int shortest = Math.min(bounds.outWidth, bounds.outHeight);
            while (shortest / (options.inSampleSize * 2) >= size) {
                options.inSampleSize *= 2;
            }
            Bitmap picture = decode(context, uri, options);
            return picture == null ? null : upright(context, uri, picture);
        } catch (IOException | RuntimeException e) {
            Log.w(TAG, "Couldn't make a thumbnail of " + uri, e);
            return null;
        }
    }

    /**
     * Turns a decoded picture upright, as its metadata says; a decoder leaves it as the camera
     * stored it.
     */
    @WorkerThread
    @NonNull
    private static Bitmap upright(@NonNull Context context, @NonNull Uri uri,
            @NonNull Bitmap picture) throws IOException {
        MediaTags tags = MediaTags.open(context, uri);
        if (tags.getRotation() == 0 && !tags.isMirrored()) {
            return picture;
        }
        Matrix matrix = new Matrix();
        if (tags.isMirrored()) {
            matrix.postScale(-1, 1);
        }
        matrix.postRotate(tags.getRotation());
        return Bitmap.createBitmap(picture, 0, 0, picture.getWidth(), picture.getHeight(), matrix,
                true);
    }

    @Nullable
    private static Bitmap decode(@NonNull Context context, @NonNull Uri uri,
            @NonNull BitmapFactory.Options options) throws IOException {
        try (InputStream input = context.getContentResolver().openInputStream(uri)) {
            return BitmapFactory.decodeStream(input, null, options);
        }
    }
}
