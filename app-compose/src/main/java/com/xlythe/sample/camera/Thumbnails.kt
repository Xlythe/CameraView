package com.xlythe.sample.camera

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Matrix
import android.media.MediaMetadataRetriever
import android.net.Uri
import android.os.Build
import android.util.Log
import android.util.Size
import android.webkit.MimeTypeMap
import androidx.annotation.WorkerThread
import com.xlythe.view.camera.MediaTags
import java.io.IOException

/**
 * A picture or video at about the size given, or null if it can't be read. The platform makes it
 * from Android 10; before that a picture is decoded small, and a video gives its first frame.
 */
@WorkerThread
fun loadThumbnail(context: Context, uri: Uri, size: Int): Bitmap? = try {
    when {
        Build.VERSION.SDK_INT >= 29 ->
            context.contentResolver.loadThumbnail(uri, Size(size, size), null)
        type(context, uri)?.startsWith("video/") == true ->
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
            context.contentResolver.openInputStream(uri)
                ?.use { BitmapFactory.decodeStream(it, null, bounds) }
            var sample = 1
            while (minOf(bounds.outWidth, bounds.outHeight) / (sample * 2) >= size) {
                sample *= 2
            }
            val options = BitmapFactory.Options().apply { inSampleSize = sample }
            context.contentResolver.openInputStream(uri)
                ?.use { BitmapFactory.decodeStream(it, null, options) }
                ?.let { upright(context, uri, it) }
        }
    }
} catch (e: IOException) {
    Log.w("CameraSample", "Couldn't make a thumbnail of $uri", e)
    null
} catch (e: RuntimeException) {
    Log.w("CameraSample", "Couldn't make a thumbnail of $uri", e)
    null
}

/**
 * What a uri holds, such as `video/mp4`. Before Android 10 a capture is filed as a file, whose uri
 * has no type of its own, so its name says.
 */
private fun type(context: Context, uri: Uri): String? = context.contentResolver.getType(uri)
    ?: MimeTypeMap.getSingleton().getMimeTypeFromExtension(
        MimeTypeMap.getFileExtensionFromUrl(uri.toString()))

/**
 * Turns a decoded picture upright, as its metadata says; a decoder leaves it as the camera stored
 * it.
 */
@WorkerThread
private fun upright(context: Context, uri: Uri, picture: Bitmap): Bitmap {
    val tags = MediaTags.open(context, uri)
    if (tags.rotation == 0 && !tags.isMirrored) {
        return picture
    }
    val matrix = Matrix().apply {
        if (tags.isMirrored) {
            postScale(-1f, 1f)
        }
        postRotate(tags.rotation.toFloat())
    }
    return Bitmap.createBitmap(picture, 0, 0, picture.width, picture.height, matrix, true)
}
