package com.xlythe.camera.compose

import android.graphics.Bitmap
import android.hardware.Camera
import org.robolectric.annotation.Implementation
import org.robolectric.annotation.Implements
import org.robolectric.annotation.RealObject
import org.robolectric.shadows.ShadowCamera
import java.io.ByteArrayOutputStream

/**
 * An old-API camera that hands back a real JPEG once the test says the picture is taken, where
 * Robolectric's hands back nothing a picture could be written from. Like the camera it keeps one
 * picture callback at a time.
 *
 * Its state is static: [reset] before each test.
 */
@Implements(Camera::class)
class ShadowJpegCamera : ShadowCamera() {
    /** The camera this stands in for, handed back with the picture. */
    @RealObject
    private lateinit var realCamera: Camera

    @Implementation
    override fun takePicture(
        shutter: Camera.ShutterCallback?,
        raw: Camera.PictureCallback?,
        jpeg: Camera.PictureCallback?,
    ) {
        requests++
        shutter?.onShutter()
        pending = jpeg
        camera = realCamera
    }

    companion object {
        /** How many pictures have been asked of the camera. */
        var requests = 0
            private set

        /** Where the picture being taken goes, while one is. */
        private var pending: Camera.PictureCallback? = null

        /** The camera taking it. */
        private var camera: Camera? = null

        /** Forgets every picture asked for. */
        fun reset() {
            requests = 0
            pending = null
            camera = null
        }

        /** Whether a picture is being taken. */
        val taking: Boolean
            get() = pending != null

        /** Hands back the picture being taken, a small JPEG. */
        fun deliver() {
            val callback = pending ?: return
            pending = null
            callback.onPictureTaken(jpeg(), camera)
        }

        /** A small JPEG, encoded rather than written by hand, since camera-view decodes it. */
        private fun jpeg(): ByteArray {
            val bitmap = Bitmap.createBitmap(8, 6, Bitmap.Config.ARGB_8888)
            val bytes = ByteArrayOutputStream()
            bitmap.compress(Bitmap.CompressFormat.JPEG, 90, bytes)
            bitmap.recycle()
            return bytes.toByteArray()
        }
    }
}
