@file:OptIn(ExperimentalForeignApi::class, BetaInteropApi::class)

package com.xlythe.camera.compose

import kotlinx.cinterop.BetaInteropApi
import kotlinx.cinterop.ByteVar
import kotlinx.cinterop.CPointer
import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.cinterop.ObjCObjectVar
import kotlinx.cinterop.UByteVar
import kotlinx.cinterop.addressOf
import kotlinx.cinterop.alloc
import kotlinx.cinterop.autoreleasepool
import kotlinx.cinterop.get
import kotlinx.cinterop.memScoped
import kotlinx.cinterop.plus
import kotlinx.cinterop.ptr
import kotlinx.cinterop.reinterpret
import kotlinx.cinterop.usePinned
import kotlinx.cinterop.useContents
import kotlinx.cinterop.value
import platform.CoreVideo.CVPixelBufferCreate
import platform.CoreVideo.CVPixelBufferGetBaseAddress
import platform.CoreVideo.CVPixelBufferGetBytesPerRow
import platform.CoreVideo.CVPixelBufferGetHeight
import platform.CoreVideo.CVPixelBufferGetWidth
import platform.CoreVideo.CVPixelBufferLockBaseAddress
import platform.CoreVideo.CVPixelBufferRef
import platform.CoreVideo.CVPixelBufferRefVar
import platform.CoreVideo.CVPixelBufferRelease
import platform.CoreVideo.CVPixelBufferUnlockBaseAddress
import platform.CoreVideo.kCVPixelBufferLock_ReadOnly
import platform.CoreVideo.kCVPixelFormatType_32BGRA
import platform.CoreVideo.kCVPixelFormatType_OneComponent8
import platform.CoreFoundation.kCFAllocatorDefault
import platform.Foundation.NSClassFromString
import platform.Foundation.NSError
import platform.Vision.VNChirality
import platform.Vision.VNChiralityLeft
import platform.Vision.VNChiralityRight
import platform.Vision.VNDetectFaceLandmarksRequest
import platform.Vision.VNDetectHumanHandPoseRequest
import platform.Vision.VNFaceLandmarkRegion2D
import platform.Vision.VNFaceObservation
import platform.Vision.VNGeneratePersonSegmentationRequest
import platform.Vision.VNGeneratePersonSegmentationRequestQualityLevelFast
import platform.Vision.VNHumanHandPoseObservation
import platform.Vision.VNHumanHandPoseObservationJointNameIndexDIP
import platform.Vision.VNHumanHandPoseObservationJointNameIndexMCP
import platform.Vision.VNHumanHandPoseObservationJointNameIndexPIP
import platform.Vision.VNHumanHandPoseObservationJointNameIndexTip
import platform.Vision.VNHumanHandPoseObservationJointNameLittleDIP
import platform.Vision.VNHumanHandPoseObservationJointNameLittleMCP
import platform.Vision.VNHumanHandPoseObservationJointNameLittlePIP
import platform.Vision.VNHumanHandPoseObservationJointNameLittleTip
import platform.Vision.VNHumanHandPoseObservationJointNameMiddleDIP
import platform.Vision.VNHumanHandPoseObservationJointNameMiddleMCP
import platform.Vision.VNHumanHandPoseObservationJointNameMiddlePIP
import platform.Vision.VNHumanHandPoseObservationJointNameMiddleTip
import platform.Vision.VNHumanHandPoseObservationJointNameRingDIP
import platform.Vision.VNHumanHandPoseObservationJointNameRingMCP
import platform.Vision.VNHumanHandPoseObservationJointNameRingPIP
import platform.Vision.VNHumanHandPoseObservationJointNameRingTip
import platform.Vision.VNHumanHandPoseObservationJointNameThumbCMC
import platform.Vision.VNHumanHandPoseObservationJointNameThumbIP
import platform.Vision.VNHumanHandPoseObservationJointNameThumbMP
import platform.Vision.VNHumanHandPoseObservationJointNameThumbTip
import platform.Vision.VNHumanHandPoseObservationJointNameWrist
import platform.Vision.VNImageRequestHandler
import platform.Vision.VNPixelBufferObservation
import platform.Vision.VNRecognizedPoint
import platform.Vision.VNRequest
import platform.posix.memcpy

// iOS's portrait detectors: Vision's, on the device, with nothing for the app to add.

internal actual fun platformFaceEngine(): FaceEngine? =
    if (platformFaceAvailability() is Capability.Supported) VisionFaces() else null

internal actual fun platformFaceAvailability(): Capability<Unit> =
    visionAvailability(FACE_REQUEST)

internal actual fun platformHandEngine(maxHands: Int): HandEngine? =
    if (platformHandAvailability() is Capability.Supported) VisionHands(maxHands) else null

internal actual fun platformHandAvailability(): Capability<Unit> =
    visionAvailability(HAND_REQUEST)

internal actual fun platformMatteEngine(): MatteEngine? =
    if (platformMatteAvailability() is Capability.Supported) VisionMatte() else null

internal actual fun platformMatteAvailability(): Capability<Unit> =
    visionAvailability(MATTE_REQUEST)

/** Vision's face landmark request, in every iOS camera-compose runs on. */
internal const val FACE_REQUEST = "VNDetectFaceLandmarksRequest"

/** Vision's hand pose request, from iOS 14. */
internal const val HAND_REQUEST = "VNDetectHumanHandPoseRequest"

/** Vision's person segmentation request, from iOS 15. */
internal const val MATTE_REQUEST = "VNGeneratePersonSegmentationRequest"

/**
 * Whether Vision's [request] runs here: on a device whose iOS has it, and never in the
 * [simulator], which runs portrait requests without their models' engine. There, face landmarks
 * come back scattered, hand pose finds no hand, and person segmentation finds no one.
 */
internal fun visionAvailability(
    request: String,
    simulator: Boolean = inSimulator,
): Capability<Unit> =
    if (simulator || NSClassFromString(request) == null) {
        Capability.Unsupported
    } else {
        Capability.Supported(Unit)
    }

/**
 * Whether this is the simulator's build, decided when it's compiled: true in the
 * iosSimulatorArm64 klib, false in the iosArm64 one that devices run.
 */
internal expect val inSimulator: Boolean

/**
 * The upright picture a Vision request reads: a BGRA pixel buffer, the same bytes as the
 * picture's ARGB on a little-endian CPU, kept from frame to frame while the size holds.
 */
private class VisionInput : AutoCloseable {
    /** The buffer, or null before the first frame. */
    private var buffer: CVPixelBufferRef? = null

    /** The buffer's width. */
    private var width = 0

    /** The buffer's height. */
    private var height = 0

    /** [image] in the buffer, or null where it couldn't be made. */
    fun read(image: UprightImage): CVPixelBufferRef? {
        if (buffer == null || width != image.width || height != image.height) {
            close()
            buffer = memScoped {
                val out = alloc<CVPixelBufferRefVar>()
                val status = CVPixelBufferCreate(
                    kCFAllocatorDefault, image.width.toULong(), image.height.toULong(),
                    kCVPixelFormatType_32BGRA, null, out.ptr)
                if (status != 0) null else out.value
            } ?: return null
            width = image.width
            height = image.height
        }
        val target = buffer!!
        CVPixelBufferLockBaseAddress(target, 0u)
        val stride = CVPixelBufferGetBytesPerRow(target).toLong()
        val base = CVPixelBufferGetBaseAddress(target)!!.reinterpret<ByteVar>()
        image.pixels.usePinned { pinned ->
            for (row in 0 until height) {
                memcpy(base + row * stride, pinned.addressOf(row * width), (width * 4).toULong())
            }
        }
        CVPixelBufferUnlockBaseAddress(target, 0u)
        return target
    }

    override fun close() {
        buffer?.let { CVPixelBufferRelease(it) }
        buffer = null
    }
}

/**
 * Runs [request] on [input], returning whether it ran: false where it was cancelled or Vision
 * failed, which finds nothing, as camera-view drops a frame its detector fails on.
 */
private fun perform(input: CVPixelBufferRef, request: VNRequest): Boolean = memScoped {
    val handler = VNImageRequestHandler(cVPixelBuffer = input, options = emptyMap<Any?, Any?>())
    val error = alloc<ObjCObjectVar<NSError?>>()
    handler.performRequests(listOf(request), error.ptr)
}

/** Vision's face landmarks, its 76 points read down to the five every platform gives. */
private class VisionFaces : FaceEngine {
    /** The request, reused from frame to frame. */
    private val request = VNDetectFaceLandmarksRequest()

    /** The picture. */
    private val input = VisionInput()

    override fun detect(image: UprightImage): List<FoundFace> = autoreleasepool {
        val buffer = input.read(image) ?: return@autoreleasepool emptyList()
        if (!perform(buffer, request)) return@autoreleasepool emptyList()
        request.results.orEmpty().mapNotNull { result ->
            val face = result as? VNFaceObservation ?: return@mapNotNull null
            val landmarks = face.landmarks ?: return@mapNotNull null
            val box = face.boundingBox.useContents {
                floatArrayOf(
                    origin.x.toFloat(), origin.y.toFloat(), size.width.toFloat(),
                    size.height.toFloat())
            }
            visionFace(
                box, points(landmarks.leftPupil), points(landmarks.rightPupil),
                points(landmarks.nose), points(landmarks.outerLips))
        }
    }

    /** [region]'s points, x then y, fractions of the face's box from its bottom left. */
    private fun points(region: VNFaceLandmarkRegion2D?): FloatArray {
        if (region == null) return FloatArray(0)
        val count = region.pointCount.toInt()
        val points = region.normalizedPoints ?: return FloatArray(0)
        return FloatArray(count * 2) { at ->
            val point = points[at / 2]
            (if (at % 2 == 0) point.x else point.y).toFloat()
        }
    }

    override fun cancel() = request.cancel()

    override fun close() = input.close()
}

/** Vision's hand pose, whose 21 joints are the same as every platform's. */
private class VisionHands(
    /** The most hands it finds in a picture. */
    maxHands: Int,
) : HandEngine {
    /** The request, reused from frame to frame. */
    private val request = VNDetectHumanHandPoseRequest().apply {
        maximumHandCount = maxHands.toULong()
    }

    /** The picture. */
    private val input = VisionInput()

    override fun detect(image: UprightImage): List<FoundHand> = autoreleasepool {
        val buffer = input.read(image) ?: return@autoreleasepool emptyList()
        if (!perform(buffer, request)) return@autoreleasepool emptyList()
        request.results.orEmpty().mapNotNull { result ->
            val hand = result as? VNHumanHandPoseObservation ?: return@mapNotNull null
            val joints = FloatArray(JOINTS.size * 2)
            for ((at, name) in JOINTS.withIndex()) {
                val point = memScoped {
                    val error = alloc<ObjCObjectVar<NSError?>>()
                    hand.recognizedPointForJointName(name, error.ptr)
                } ?: return@mapNotNull null
                point.location.useContents {
                    joints[at * 2] = x.toFloat()
                    joints[at * 2 + 1] = y.toFloat()
                }
            }
            visionHand(joints, hand.chirality)
        }
    }

    override fun cancel() = request.cancel()

    override fun close() = input.close()

    private companion object {
        /** Vision's name of each [HandJoint], in its order. */
        val JOINTS = listOf(
            VNHumanHandPoseObservationJointNameWrist,
            VNHumanHandPoseObservationJointNameThumbCMC,
            VNHumanHandPoseObservationJointNameThumbMP,
            VNHumanHandPoseObservationJointNameThumbIP,
            VNHumanHandPoseObservationJointNameThumbTip,
            VNHumanHandPoseObservationJointNameIndexMCP,
            VNHumanHandPoseObservationJointNameIndexPIP,
            VNHumanHandPoseObservationJointNameIndexDIP,
            VNHumanHandPoseObservationJointNameIndexTip,
            VNHumanHandPoseObservationJointNameMiddleMCP,
            VNHumanHandPoseObservationJointNameMiddlePIP,
            VNHumanHandPoseObservationJointNameMiddleDIP,
            VNHumanHandPoseObservationJointNameMiddleTip,
            VNHumanHandPoseObservationJointNameRingMCP,
            VNHumanHandPoseObservationJointNameRingPIP,
            VNHumanHandPoseObservationJointNameRingDIP,
            VNHumanHandPoseObservationJointNameRingTip,
            VNHumanHandPoseObservationJointNameLittleMCP,
            VNHumanHandPoseObservationJointNameLittlePIP,
            VNHumanHandPoseObservationJointNameLittleDIP,
            VNHumanHandPoseObservationJointNameLittleTip,
        )
    }
}

/**
 * Vision's person segmentation at its fast quality, the one made for live frames, and the only
 * one the simulator runs.
 */
private class VisionMatte : MatteEngine {
    /** The request, reused from frame to frame. */
    private val request = VNGeneratePersonSegmentationRequest().apply {
        qualityLevel = VNGeneratePersonSegmentationRequestQualityLevelFast
        outputPixelFormat = kCVPixelFormatType_OneComponent8
    }

    /** The picture. */
    private val input = VisionInput()

    override fun segment(image: UprightImage): FoundMatte = autoreleasepool {
        val empty = FoundMatte(0, 0, FloatArray(0))
        val buffer = input.read(image) ?: return@autoreleasepool empty
        if (!perform(buffer, request)) return@autoreleasepool empty
        val result = request.results?.firstOrNull() as? VNPixelBufferObservation
            ?: return@autoreleasepool empty
        val mask = result.pixelBuffer ?: return@autoreleasepool empty
        val width = CVPixelBufferGetWidth(mask).toInt()
        val height = CVPixelBufferGetHeight(mask).toInt()
        CVPixelBufferLockBaseAddress(mask, kCVPixelBufferLock_ReadOnly)
        val stride = CVPixelBufferGetBytesPerRow(mask).toInt()
        val base: CPointer<UByteVar> = CVPixelBufferGetBaseAddress(mask)!!.reinterpret()
        val values = FloatArray(width * height) { at ->
            base[(at / width) * stride + at % width].toFloat() / 255f
        }
        CVPixelBufferUnlockBaseAddress(mask, kCVPixelBufferLock_ReadOnly)
        FoundMatte(width, height, values)
    }

    override fun cancel() = request.cancel()

    override fun close() = input.close()
}

/**
 * A face from Vision's results: [box], its left, bottom, width and height as fractions of the
 * picture from its bottom left, and its landmark regions, each x then y as fractions of the box
 * from its bottom left, as Vision gives them. Null where a region is missing.
 *
 * Vision names a face's left and right from the picture's side, so its left pupil is the
 * person's right eye.
 */
internal fun visionFace(
    box: FloatArray,
    leftPupil: FloatArray,
    rightPupil: FloatArray,
    nose: FloatArray,
    lips: FloatArray,
): FoundFace? {
    if (leftPupil.isEmpty() || rightPupil.isEmpty() || nose.isEmpty() || lips.isEmpty()) {
        return null
    }
    val (left, bottom, width, height) = box.toList()
    // A region's points as fractions of the picture from its top left.
    fun picture(points: FloatArray): List<Pair<Float, Float>> = List(points.size / 2) { at ->
        (left + points[at * 2] * width) to (1 - (bottom + points[at * 2 + 1] * height))
    }
    fun middle(points: List<Pair<Float, Float>>): Pair<Float, Float> =
        points.map { it.first }.average().toFloat() to points.map { it.second }.average().toFloat()
    val leftEye = middle(picture(rightPupil))
    val rightEye = middle(picture(leftPupil))
    val noseMiddle = middle(picture(nose))
    // The mouth's corners are its outline's points furthest along the line from the right eye
    // to the left, which holds however the head tilts.
    val outline = picture(lips)
    val acrossX = leftEye.first - rightEye.first
    val acrossY = leftEye.second - rightEye.second
    val mouthLeft = outline.maxBy { it.first * acrossX + it.second * acrossY }
    val mouthRight = outline.minBy { it.first * acrossX + it.second * acrossY }
    return FoundFace(
        floatArrayOf(left, 1 - bottom - height, left + width, 1 - bottom),
        floatArrayOf(
            leftEye.first, leftEye.second, rightEye.first, rightEye.second,
            noseMiddle.first, noseMiddle.second, mouthLeft.first, mouthLeft.second,
            mouthRight.first, mouthRight.second))
}

/**
 * A hand from Vision's results: [joints], each [HandJoint]'s x then y as fractions of the
 * picture from its bottom left, and its [chirality], which is the person's own hand.
 */
internal fun visionHand(joints: FloatArray, chirality: VNChirality): FoundHand {
    val upright = FloatArray(joints.size) { at -> if (at % 2 == 0) joints[at] else 1 - joints[at] }
    val side = when (chirality) {
        VNChiralityLeft -> HandSide.LEFT
        VNChiralityRight -> HandSide.RIGHT
        else -> null
    }
    return FoundHand(upright, side)
}
