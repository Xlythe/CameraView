package com.xlythe.camera.compose

import com.xlythe.camera.compose.photo.ArgbPicture
import com.xlythe.camera.compose.photo.FaceFinder
import com.xlythe.camera.compose.photo.PhotoModeProcessor
import com.xlythe.camera.compose.photo.SubjectFinder
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.withContext

/**
 * How a platform that leaves photo modes to the session reads and writes the pictures it
 * processes, and finds what a mode works on in them.
 */
internal interface PictureProcessing {
    /**
     * Decodes the picture at [path] as it's stored, with how to turn it upright.
     *
     * @throws CaptureException where it can't be read.
     */
    suspend fun decode(path: String): DecodedPicture

    /**
     * Writes [picture] as a JPEG into a new file at [path], with the metadata of the picture at
     * [source], which it was made from, and with its EXIF saying it was processed: night's scene
     * type where [look] is [PhotoMode.NIGHT], and a portrait's where it is
     * [PhotoMode.BACKGROUND_BLUR].
     *
     * @throws CaptureException where it can't be written.
     */
    suspend fun encode(picture: ArgbPicture, path: String, source: String, look: PhotoMode?)

    /** Finds faces for face retouch and auto, or null where nothing can here. */
    val faces: FaceFinder?
        get() = null

    /** Finds the subject for background blur, or null where nothing can here. */
    val subjects: SubjectFinder?
        get() = null
}

/** A picture as it's stored, and how to turn it upright. */
internal class DecodedPicture(
    /** Its pixels. */
    val picture: ArgbPicture,
    /** How to turn it upright. */
    val orientation: MediaOrientation,
)

/**
 * Takes pictures in a photo mode with the library's own processing, as camera-view does where
 * the camera has none of its own: a burst through [capture], merged, for night, HDR and auto,
 * and one picture, processed, for face retouch and background blur.
 */
internal class PhotoModePictures(
    /** What the camera captures. */
    private val capture: CameraCapture,
    /** How the pictures are read and written. */
    private val processing: PictureProcessing,
    /** Where the burst's frames are kept meanwhile. */
    private val io: MediaIo,
    /** Where the pictures are processed. */
    private val work: CoroutineDispatcher,
) {
    /** Takes a picture in [mode] into a new file at [path], and says how to turn it upright. */
    suspend fun take(path: String, options: PictureOptions, mode: PhotoMode): MediaOrientation {
        // The flash never fires in a mode, as with camera-view's.
        val unlit = PictureOptions(FlashMode.OFF, options.quality, options.location)
        val processor = PhotoModeProcessor(processing.faces, processing.subjects)
        val count = PhotoModeProcessor.frameCount(mode)
        if (count <= 1) return takeOne(path, unlit, mode, processor)
        val folder = io.temporaryFolder()
        try {
            val frames = capture.takeBurst(folder, count, unlit).toList()
            if (frames.isEmpty()) throw CaptureException(CaptureFailure.CameraClosed)
            val decoded = frames.map { processing.decode(it.path) }
            val orientation = decoded[0].orientation
            val merged = withContext(work) {
                processor.merge(decoded.map { it.picture }, mode, orientation)
            } ?: throw CaptureException(CaptureFailure.SystemError(0))
            processing.encode(merged.picture, path, frames[merged.reference].path, merged.look)
            return orientation
        } finally {
            withContext(NonCancellable) { io.deleteFolder(folder) }
        }
    }

    /**
     * Takes one picture into [path] and processes it there; one with no face, or no subject, is
     * left as it was taken, which is already what the mode makes of it.
     */
    private suspend fun takeOne(
        path: String,
        options: PictureOptions,
        mode: PhotoMode,
        processor: PhotoModeProcessor,
    ): MediaOrientation {
        val folder = io.temporaryFolder()
        try {
            val taken = "${folder.trimEnd('/')}/picture.${capture.pictureType.extension}"
            val orientation = capture.takePicture(taken, options)
            val decoded = processing.decode(taken)
            val changed = withContext(work) {
                processor.process(decoded.picture, mode, decoded.orientation)
            }
            if (changed) {
                processing.encode(decoded.picture, path, taken, mode)
            } else {
                io.copyFile(taken, path)
            }
            return orientation
        } finally {
            withContext(NonCancellable) { io.deleteFolder(folder) }
        }
    }
}

/**
 * The photo modes the session's own processing takes, with a camera that takes [photo]s and
 * [burst]s as these say: night, HDR and auto from a burst. Face retouch and background blur
 * wait for the platform's face and subject finders.
 */
internal fun processedPhotoModes(
    photo: Capability<Unit>,
    burst: Capability<Unit>,
): Map<PhotoMode, Capability<Unit>> = PhotoMode.entries.associateWith { mode ->
    when (mode) {
        PhotoMode.NIGHT, PhotoMode.HDR, PhotoMode.AUTO -> burst
        PhotoMode.FACE_RETOUCH, PhotoMode.BACKGROUND_BLUR ->
            if (photo is Capability.Supported) Capability.NotImplemented else photo
    }
}
