package com.xlythe.camera.compose

import android.Manifest
import android.content.ContentResolver
import android.content.ContentValues
import android.content.Context
import android.content.pm.PackageManager
import android.media.MediaScannerConnection
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import androidx.annotation.RequiresApi
import androidx.core.content.ContextCompat
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import java.io.File
import java.io.FileNotFoundException
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlin.coroutines.resume

/**
 * MediaStore, where the gallery looks, as camera-view files its own gallery captures: pictures
 * under Pictures/CameraView and videos under Movies/CameraView, each named for when it was filed.
 * From API 29 that needs no permission for the app's own items, and each stays pending, so
 * nothing shows half of one, until it's whole. Below API 29 it's a copy into the shared Pictures
 * or Movies folder, which needs WRITE_EXTERNAL_STORAGE, that the media scanner then files.
 */
internal class MediaStoreLibrary(context: Context) : MediaLibrary {
    /** The application's context, which outlives any one screen. */
    private val context = context.applicationContext

    /** Where items are filed and read. */
    private val resolver: ContentResolver = this.context.contentResolver

    override suspend fun add(path: String, mimeType: MimeType): LibraryReference =
        withContext(Dispatchers.IO) {
            val file = File(path)
            val video = mimeType.value.startsWith("video/")
            val name = SimpleDateFormat(NAME, Locale.US).format(Date()) + "." + mimeType.extension
            val uri = if (Build.VERSION.SDK_INT >= 29) {
                insert(file, name, mimeType, video)
            } else {
                copyToSharedFolder(file, name, mimeType, video)
            }
            LibraryReference(uri.toString())
        }

    override suspend fun read(reference: LibraryReference, consume: suspend (ByteArray) -> Unit) {
        val input = withContext(Dispatchers.IO) {
            resolver.openInputStream(Uri.parse(reference.value))
                ?: throw FileNotFoundException("Nothing to read at ${reference.value}")
        }
        input.use {
            val buffer = ByteArray(CHUNK)
            while (true) {
                val read = withContext(Dispatchers.IO) { it.read(buffer) }
                if (read < 0) break
                consume(buffer.copyOf(read))
            }
        }
    }

    /**
     * Files [file] as a new MediaStore item named [name], pending until the copy is whole, and
     * removes the item again where the copy fails.
     */
    @RequiresApi(29)
    private fun insert(file: File, name: String, mimeType: MimeType, video: Boolean): Uri {
        val collection = if (video) {
            MediaStore.Video.Media.EXTERNAL_CONTENT_URI
        } else {
            MediaStore.Images.Media.EXTERNAL_CONTENT_URI
        }
        val folder = if (video) Environment.DIRECTORY_MOVIES else Environment.DIRECTORY_PICTURES
        val values = ContentValues().apply {
            put(MediaStore.MediaColumns.DISPLAY_NAME, name)
            put(MediaStore.MediaColumns.MIME_TYPE, mimeType.value)
            put(MediaStore.MediaColumns.RELATIVE_PATH, "$folder/$ALBUM")
            put(MediaStore.MediaColumns.IS_PENDING, 1)
        }
        val uri = resolver.insert(collection, values)
            ?: throw IOException("MediaStore made no item for $name")
        try {
            val output = resolver.openOutputStream(uri)
                ?: throw IOException("MediaStore gave no stream for $uri")
            output.use { file.inputStream().use { input -> copy(input, it) } }
            resolver.update(
                uri, ContentValues().apply { put(MediaStore.MediaColumns.IS_PENDING, 0) },
                null, null)
            return uri
        } catch (e: Exception) {
            // A pending item left behind would never show, and take room.
            runCatching { resolver.delete(uri, null, null) }
            throw e
        }
    }

    /**
     * Copies [file] into the shared Pictures or Movies folder as [name], and waits for the media
     * scanner to file it.
     */
    private suspend fun copyToSharedFolder(
        file: File,
        name: String,
        mimeType: MimeType,
        video: Boolean,
    ): Uri {
        if (ContextCompat.checkSelfPermission(context, Manifest.permission.WRITE_EXTERNAL_STORAGE) !=
            PackageManager.PERMISSION_GRANTED) {
            throw MediaException(MediaFailure.AccessDenied)
        }
        val folder = File(sharedFolder(video), ALBUM)
        if (!folder.isDirectory && !folder.mkdirs()) throw IOException("Could not make $folder")
        val target = File(folder, name)
        try {
            file.inputStream().use { input -> target.outputStream().use { copy(input, it) } }
        } catch (e: IOException) {
            target.delete()
            throw e
        }
        return suspendCancellableCoroutine { continuation ->
            MediaScannerConnection.scanFile(
                context, arrayOf(target.absolutePath), arrayOf(mimeType.value)) { _, uri ->
                continuation.resume(uri ?: Uri.fromFile(target))
            }
        }
    }

    private companion object {
        /** The album captures are filed under, inside Pictures or Movies, as camera-view's are. */
        const val ALBUM = "CameraView"

        /** How an item is named, as camera-view names its captures. */
        const val NAME = "yyyy-MM-dd-HH-mm-ss-SSS"

        /** How many bytes are read or copied at a time. */
        const val CHUNK = 64 * 1024

        /**
         * The shared folder for pictures, or for videos where [video]. Deprecated from API 29,
         * where MediaStore takes its place, and used only below it.
         */
        fun sharedFolder(video: Boolean): File = Environment.getExternalStoragePublicDirectory(
            if (video) Environment.DIRECTORY_MOVIES else Environment.DIRECTORY_PICTURES)

        /** Copies everything in [input] to [output]. */
        fun copy(input: InputStream, output: OutputStream) {
            val buffer = ByteArray(CHUNK)
            while (true) {
                val read = input.read(buffer)
                if (read < 0) break
                output.write(buffer, 0, read)
            }
        }
    }
}
