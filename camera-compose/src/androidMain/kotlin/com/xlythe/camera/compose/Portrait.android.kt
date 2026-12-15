package com.xlythe.camera.compose

import android.graphics.Bitmap
import android.os.Build
import androidx.annotation.RequiresApi
import androidx.annotation.WorkerThread
import com.xlythe.view.camera.PortraitReaders

// Android's portrait detectors: camera-view's own, ML Kit's face detection and selfie segmenter
// and MediaPipe's gesture recognizer, each as optional as it is for camera-view's features.

internal actual fun platformFaceEngine(): FaceEngine? =
    if (PortraitReaders.hasFaceDetector()) MlKitFaces() else null

internal actual fun platformFaceAvailability(): Capability<Unit> =
    if (PortraitReaders.hasFaceDetector()) Capability.Supported(Unit)
    else Capability.Unavailable(UnavailableReason.ModelMissing)

internal actual fun platformHandEngine(maxHands: Int): HandEngine? {
    if (platformHandAvailability() !is Capability.Supported) return null
    if (Build.VERSION.SDK_INT < Build.VERSION_CODES.N) return null
    val context = AppContext.application ?: return null
    return MediaPipeHands(PortraitReaders.Hands(context, maxHands))
}

internal actual fun platformHandAvailability(): Capability<Unit> {
    if (Build.VERSION.SDK_INT < Build.VERSION_CODES.N) return Capability.Unsupported
    // Without the app's context, its assets can't be looked in.
    val context = AppContext.application
        ?: return Capability.Unavailable(UnavailableReason.ModelMissing)
    return when (PortraitReaders.handAvailability(context)) {
        PortraitReaders.HANDS_READY -> Capability.Supported(Unit)
        PortraitReaders.HANDS_UNSUPPORTED -> Capability.Unsupported
        else -> Capability.Unavailable(UnavailableReason.ModelMissing)
    }
}

internal actual fun platformMatteEngine(): MatteEngine? =
    if (PortraitReaders.hasSegmenter()) MlKitMatte() else null

internal actual fun platformMatteAvailability(): Capability<Unit> =
    if (PortraitReaders.hasSegmenter()) Capability.Supported(Unit)
    else Capability.Unavailable(UnavailableReason.ModelMissing)

/** The upright picture as a bitmap, which Android's detectors read, kept while its size holds. */
private class UprightBitmap {
    /** The bitmap, or null before the first picture. */
    private var bitmap: Bitmap? = null

    /** [image] in the bitmap. */
    @WorkerThread
    fun read(image: UprightImage): Bitmap {
        val current = bitmap?.takeIf { it.width == image.width && it.height == image.height }
            ?: Bitmap.createBitmap(image.width, image.height, Bitmap.Config.ARGB_8888)
                .also { bitmap = it }
        current.setPixels(image.pixels, 0, image.width, 0, 0, image.width, image.height)
        return current
    }
}

/** ML Kit's face detection, through camera-view. */
private class MlKitFaces : FaceEngine {
    /** The detector. */
    private val faces = PortraitReaders.Faces()

    /** The picture. */
    private val bitmap = UprightBitmap()

    @WorkerThread
    override fun detect(image: UprightImage): List<FoundFace> =
        faces.detect(bitmap.read(image)).map { values ->
            FoundFace(values.copyOfRange(0, 4), values.copyOfRange(4, values.size))
        }

    override fun close() = faces.close()
}

/** MediaPipe's gesture recognizer, through camera-view, for its hands' joints. */
@RequiresApi(Build.VERSION_CODES.N)
private class MediaPipeHands(
    /** The recognizer. */
    private val hands: PortraitReaders.Hands,
) : HandEngine {
    /** The picture. */
    private val bitmap = UprightBitmap()

    @WorkerThread
    override fun detect(image: UprightImage): List<FoundHand> =
        hands.detect(bitmap.read(image)).map { values ->
            val side = when (values[values.size - 1]) {
                0f -> HandSide.LEFT
                1f -> HandSide.RIGHT
                else -> null
            }
            FoundHand(values.copyOfRange(0, values.size - 1), side)
        }

    override fun close() = hands.close()
}

/** ML Kit's selfie segmenter, through camera-view. */
private class MlKitMatte : MatteEngine {
    /** The segmenter. */
    private val matte = PortraitReaders.Matte()

    /** The picture. */
    private val bitmap = UprightBitmap()

    @WorkerThread
    override fun segment(image: UprightImage): FoundMatte {
        val values = matte.segment(bitmap.read(image))
        return FoundMatte(matte.width(), matte.height(), values)
    }

    override fun close() = matte.close()
}
