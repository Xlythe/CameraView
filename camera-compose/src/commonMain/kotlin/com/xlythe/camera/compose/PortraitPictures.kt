package com.xlythe.camera.compose

import com.xlythe.camera.compose.photo.ArgbPicture
import com.xlythe.camera.compose.photo.Eyes
import com.xlythe.camera.compose.photo.FaceFinder
import com.xlythe.camera.compose.photo.Matte
import com.xlythe.camera.compose.photo.SubjectFinder
import kotlin.math.hypot

/**
 * The face finder face retouch and auto use on a platform that processes its own photo modes:
 * the platform's face detector, as [FaceDetector] runs it, or null where it can't run here.
 */
internal fun platformPictureFaces(): FaceFinder? =
    if (platformFaceAvailability() is Capability.Supported) PictureFaces else null

/**
 * The subject finder background blur uses on a platform that processes its own photo modes: the
 * platform's person matte, as [PersonSegmenter] runs it, or null where it can't run here.
 */
internal fun platformPictureSubjects(): SubjectFinder? =
    if (platformMatteAvailability() is Capability.Supported) PictureSubjects else null

/**
 * The photo modes a platform's own processing takes with a camera that takes [photo]s and
 * [burst]s as these say: night, HDR and auto from a burst, face retouch where [faces] are found
 * and background blur where [subjects] are.
 */
internal fun processedPhotoModes(
    photo: Capability<Unit>,
    burst: Capability<Unit>,
    faces: Capability<Unit> = platformFaceAvailability(),
    subjects: Capability<Unit> = platformMatteAvailability(),
): Map<PhotoMode, Capability<Unit>> = PhotoMode.entries.associateWith { mode ->
    when (mode) {
        PhotoMode.NIGHT, PhotoMode.HDR, PhotoMode.AUTO -> burst
        PhotoMode.FACE_RETOUCH -> if (photo is Capability.Supported) faces else photo
        PhotoMode.BACKGROUND_BLUR -> if (photo is Capability.Supported) subjects else photo
    }
}

/**
 * Finds faces in a picture with the platform's detector, made for the picture and closed once
 * it's read: a picture comes seconds apart at most, and a detector held between them would
 * outlive the session that took them.
 */
private object PictureFaces : FaceFinder {
    override suspend fun find(upright: ArgbPicture): List<Eyes> {
        val engine = platformFaceEngine() ?: return emptyList()
        return engine.use {
            val image = UprightImage()
            image.read(upright)
            it.find(image).map { face -> eyesOf(face, upright.width, upright.height) }
        }
    }

    /** [face]'s eyes in the pixels of a [width] by [height] picture. */
    private fun eyesOf(face: FoundFace, width: Int, height: Int): Eyes {
        val left = FaceLandmark.LEFT_EYE.ordinal * 2
        val right = FaceLandmark.RIGHT_EYE.ordinal * 2
        val leftX = face.landmarks[left] * width
        val leftY = face.landmarks[left + 1] * height
        val rightX = face.landmarks[right] * width
        val rightY = face.landmarks[right + 1] * height
        return Eyes(
            (leftX + rightX) / 2f,
            (leftY + rightY) / 2f,
            hypot(rightX - leftX, rightY - leftY))
    }
}

/** Finds the people in a picture with the platform's matte, made for the picture as faces are. */
private object PictureSubjects : SubjectFinder {
    override suspend fun segment(upright: ArgbPicture): Matte? {
        val engine = platformMatteEngine() ?: return null
        return engine.use {
            val image = UprightImage()
            image.read(upright)
            // As camera-view's, a matte with no one in it blurs the whole picture.
            val found = it.find(image)
            Matte(found.width, found.height, found.values)
        }
    }
}
