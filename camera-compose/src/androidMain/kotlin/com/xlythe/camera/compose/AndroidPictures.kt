package com.xlythe.camera.compose

import android.content.Context
import android.graphics.BitmapFactory
import android.graphics.RectF
import android.net.Uri
import android.os.Build
import android.os.Handler
import android.os.Looper
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asAndroidBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.IntSize
import com.xlythe.view.camera.edit.PictureEditor
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import java.io.File
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException
import com.xlythe.view.camera.edit.PictureEdits as CameraViewEdits

@Composable
internal actual fun rememberPlatformPictures(): PicturePlatform {
    val context = LocalContext.current.applicationContext
    return remember(context) { AndroidPictures(context, MediaIo(library = MediaStoreLibrary(context))) }
}

/**
 * Pictures on Android: decoded by the system for the preview, and exported by camera-view's
 * [PictureEditor], which applies the same edits the same way, keeps the picture's metadata through
 * its own EXIF code, and writes HEIF where the device has an encoder.
 */
internal class AndroidPictures(
    /** The application, for the editor. */
    private val context: Context,
    /** Reads media as files, and writes the edited pictures. */
    override val io: MediaIo,
) : PicturePlatform {
    override suspend fun storedSize(path: String, mimeType: MimeType): IntSize = withContext(Dispatchers.IO) {
        checkReadable(mimeType)
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeFile(path, bounds)
        if (bounds.outWidth <= 0 || bounds.outHeight <= 0) throw MediaException(MediaFailure.IoError)
        IntSize(bounds.outWidth, bounds.outHeight)
    }

    override suspend fun decode(path: String, mimeType: MimeType, size: IntSize?): ImageBitmap =
        withContext(Dispatchers.IO) {
            val stored = storedSize(path, mimeType)
            val options = BitmapFactory.Options()
            if (size != null) {
                // The largest power of two that still covers the size, which the decoder skips
                // detail by for nothing.
                var sample = 1
                while (stored.width / (sample * 2) >= size.width && stored.height / (sample * 2) >= size.height) {
                    sample *= 2
                }
                options.inSampleSize = sample
            }
            val bitmap = try {
                BitmapFactory.decodeFile(path, options)
            } catch (e: OutOfMemoryError) {
                throw MediaException(MediaFailure.IoError, e)
            } ?: throw MediaException(MediaFailure.IoError)
            bitmap.asImageBitmap()
        }

    /** Fails with [MediaFailure.NotImplemented] for a format this release of Android doesn't decode. */
    private fun checkReadable(mimeType: MimeType) {
        // Android decodes HEIF from 9, and every other format a camera writes from 5.
        if (mimeType == MimeType.HEIC && Build.VERSION.SDK_INT < Build.VERSION_CODES.P) {
            throw MediaException(MediaFailure.NotImplemented)
        }
    }

    override suspend fun formats(): Set<MimeType> = withContext(Dispatchers.IO) {
        buildSet {
            add(MimeType.JPEG)
            add(MimeType.PNG)
            if (PictureEditor.isOutputFormatSupported(PictureEditor.FORMAT_HEIF)) add(MimeType.HEIC)
        }
    }

    override suspend fun export(
        path: String,
        mimeType: MimeType,
        orientation: MediaOrientation,
        edits: PictureEdits,
        destination: MediaDestination,
        format: MimeType,
        quality: Int,
    ): Media {
        checkReadable(mimeType)
        // The editor writes into a folder of this export's own, which goes whatever happens: a
        // cancelled editor finishes on its own thread, and anything it leaves goes with it.
        val folder = io.temporaryFolder()
        try {
            val edited = File(folder, "edited.${format.extension}")
            edit(File(path), edited, edits, format, quality)
            val written = CameraViewCapture.orientationOf(null, edited)
            return io.copy(MediaSource.File(edited.path), destination, format, written)
        } finally {
            io.deleteFolder(folder)
        }
    }

    /** Has camera-view's editor write [source] edited into [output], and waits for it. */
    private suspend fun edit(source: File, output: File, edits: PictureEdits, format: MimeType, quality: Int) {
        val main = Handler(Looper.getMainLooper())
        suspendCancellableCoroutine { continuation ->
            val editor = PictureEditor(context, Uri.fromFile(source), output, edits.toCameraView())
            editor.setOutputFormat(
                when (format) {
                    MimeType.PNG -> PictureEditor.FORMAT_PNG
                    MimeType.HEIC -> PictureEditor.FORMAT_HEIF
                    else -> PictureEditor.FORMAT_JPEG
                },
            )
            editor.setQuality(quality)
            // A motion photo's clip goes with the picture while it still matches it, as every
            // platform's export has it: turned with it, but left out of a crop or a flip.
            editor.setMotionPhotoPolicy(PictureEditor.MOTION_PHOTO_AUTO)
            editor.setOnPictureEditedListener(object : PictureEditor.OnPictureEditedListener {
                override fun onPictureEdited(file: File) {
                    continuation.resume(Unit)
                }

                override fun onFailure() {
                    continuation.resumeWithException(MediaException(MediaFailure.IoError))
                }
            })
            main.post { editor.start() }
            continuation.invokeOnCancellation { main.post { editor.cancel() } }
        }
    }
}

/** These edits as camera-view's. */
internal fun PictureEdits.toCameraView(): CameraViewEdits {
    val builder = CameraViewEdits.Builder()
        .setRotationDegrees(rotationDegrees)
        .setFlippedHorizontally(flippedHorizontally)
        .setFlippedVertically(flippedVertically)
        .setStraightenDegrees(straightenDegrees)
        .setOverlayFiltered(overlayFiltered)
    crop?.let { builder.setCrop(RectF(it.left, it.top, it.right, it.bottom)) }
    perspective?.let { builder.setPerspective(it.toPixels(1f, 1f)) }
    overlay?.let { builder.setOverlay(it.asAndroidBitmap()) }
    colorMatrix?.let { builder.setColorMatrix(it.values.toCameraView()) }
    return builder.build()
}

/**
 * A 4x5 colour matrix, Compose's and Android's, as camera-view's: a 4x4 column-major matrix on
 * red, green and blue, whose fourth column holds the offsets as fractions of full. Alpha is left
 * alone, as camera-view leaves it.
 */
internal fun FloatArray.toCameraView(): FloatArray {
    val matrix = FloatArray(16)
    for (row in 0 until 3) {
        matrix[row] = this[row * 5]
        matrix[4 + row] = this[row * 5 + 1]
        matrix[8 + row] = this[row * 5 + 2]
        matrix[12 + row] = this[row * 5 + 4] / 255f
    }
    matrix[15] = 1f
    return matrix
}
