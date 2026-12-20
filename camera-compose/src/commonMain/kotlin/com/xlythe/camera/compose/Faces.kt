package com.xlythe.camera.compose

import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect

/**
 * Finds faces in the camera's frames, with the platform's own detector: ML Kit's on Android,
 * Vision's on iOS, YuNet's through ONNX Runtime on the desktop. Each face comes with its bounds
 * and five landmarks, in frame coordinates, which [ViewfinderScope.toView] maps onto the
 * viewfinder.
 *
 * It reads a frame from inside [CameraSession.analyzeFrames]'s analyzer, on that thread, and
 * holds the platform's detector from the first frame until it's closed:
 *
 * ```
 * if (FaceDetector.availability is Capability.Supported) {
 *     LaunchedEffect(session) {
 *         FaceDetector().use { detector ->
 *             session.analyzeFrames(FrameOptions(maxDimension = 640)) { frame ->
 *                 faces = detector.detect(frame)
 *             }
 *         }
 *     }
 * }
 * ```
 *
 * Detection reads the frame at most 640 pixels on its longer side, so a face is found where it's
 * at least about a twentieth of the frame across.
 */
public class FaceDetector : AutoCloseable {
    /** The platform's detector. */
    private val gate = PortraitGate { platformFaceEngine() }

    /** What the frame's colour is read into. */
    private val image = UprightImage()

    /**
     * The faces in [frame], which has to be inside the analyzer call that received it; none once
     * this is closed. It blocks until the platform's detector is done, and the first call also
     * waits for the detector to load. In a browser, whose one thread can't wait, it hands the
     * frame to the detector and returns what it last found, which may be in an earlier frame:
     * compare [DetectedFaces.timestampNanos] with the frame's to tell. Until the detector has read
     * its first frame, it finds none, at [Long.MIN_VALUE].
     *
     * @throws IllegalStateException where the detector can't run here, as [availability] says,
     *     or where another call is reading: a detector reads one frame at a time.
     */
    public fun detect(frame: CameraFrame): DetectedFaces {
        val timestamp = frame.timestampNanos
        return gate.read(DetectedFaces(timestamp, emptyList()), {
            cantRunMessage("Face detection", availability)
        }) { engine ->
            image.read(frame)
            val found = engine.detect(image)
            val source = engine.foundIn ?: image
            val faces = found.map { face ->
                val box = face.bounds
                Face(
                    source.toFrame(box[0], box[1], box[2], box[3]),
                    FaceLandmark.entries.associateWith {
                        val at = it.ordinal * 2
                        source.toFrame(face.landmarks[at], face.landmarks[at + 1])
                    })
            }
            DetectedFaces(source.timestampNanos, faces)
        }
    }

    /** Closes the platform's detector, at once or as a call under way returns. */
    override fun close() {
        gate.close()
    }

    override fun toString(): String = "FaceDetector"

    public companion object {
        /**
         * Whether faces can be found here: [Capability.Supported] where they can;
         * [Capability.Unsupported] in the iOS simulator, which runs Vision's face landmarks
         * without their model's engine; or [Capability.Unavailable] for
         * [UnavailableReason.ModelMissing] where the app hasn't added the detector: on Android,
         * ML Kit's face detection; on the desktop, ONNX Runtime and YuNet's model.
         */
        public val availability: Capability<Unit>
            get() = platformFaceAvailability()
    }
}

/** The faces found in one frame. */
public class DetectedFaces internal constructor(
    /** The [CameraFrame.timestampNanos] of the frame they were found in. */
    public val timestampNanos: Long,
    /** The faces, the likeliest first. */
    public val faces: List<Face>,
) {
    override fun toString(): String = "DetectedFaces(at $timestampNanos, $faces)"
}

/** A face in a frame. */
public class Face internal constructor(
    /** Its bounds in frame coordinates: the face from brow to chin, not the whole head. */
    public val bounds: Rect,
    /** Where each landmark is, in frame coordinates. Every face has all five. */
    public val landmarks: Map<FaceLandmark, Offset>,
) {
    override fun toString(): String = "Face($bounds, $landmarks)"
}

/**
 * A point on a face. Left and right are the person's own, so a person facing the camera has
 * their left eye on the frame's right.
 */
public enum class FaceLandmark {
    /** The middle of the left eye. */
    LEFT_EYE,

    /** The middle of the right eye. */
    RIGHT_EYE,

    /** The nose, low on it: platforms place it between its tip and its base. */
    NOSE,

    /** The left corner of the mouth. */
    MOUTH_LEFT,

    /** The right corner of the mouth. */
    MOUTH_RIGHT,
}
