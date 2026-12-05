package com.xlythe.sample.camera

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.media.MediaMetadataRetriever
import android.net.Uri
import android.os.Build
import android.util.Log
import android.util.Size
import androidx.annotation.WorkerThread
import java.io.IOException

/**
 * A picture or video at about the size given, or null if it can't be read. The platform makes it
 * from Android 10 for content, such as the gallery's; otherwise, as for a file of the app's own,
 * a picture is decoded small, and a video gives its first frame.
 */
@WorkerThread
fun loadThumbnail(context: Context, uri: Uri, size: Int): Bitmap? = try {
    when {
        Build.VERSION.SDK_INT >= 29 && uri.scheme == "content" ->
            context.contentResolver.loadThumbnail(uri, Size(size, size), null)
        context.contentResolver.getType(uri)?.startsWith("video/") == true ->
            MediaMetadataRetriever().run {
                try {
                    setDataSource(context, uri)
                    getFrameAtTime(0)
                } finally {
                    release()
                }
            }
        else -> {
            val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            context.contentResolver.openInputStream(uri)?.use { BitmapFactory.decodeStream(it, null, bounds) }
            var sample = 1
            while (minOf(bounds.outWidth, bounds.outHeight) / (sample * 2) >= size) {
                sample *= 2
            }
            val options = BitmapFactory.Options().apply { inSampleSize = sample }
            context.contentResolver.openInputStream(uri)?.use { BitmapFactory.decodeStream(it, null, options) }
        }
    }
} catch (e: IOException) {
    Log.w("CameraSample", "Couldn't make a thumbnail of $uri", e)
    null
} catch (e: RuntimeException) {
    Log.w("CameraSample", "Couldn't make a thumbnail of $uri", e)
    null
}
