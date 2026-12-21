package com.xlythe.camera.compose

import androidx.compose.ui.geometry.Offset

/**
 * Finds hands in the camera's frames and the 21 joints of each, with the platform's own
 * detector: MediaPipe's on Android, Vision's on iOS, MediaPipe's palm and hand models through
 * ONNX Runtime on the desktop. Joints are in frame coordinates, which
 * [ViewfinderScope.toView] maps onto the viewfinder.
 *
 * It reads a frame from inside [CameraSession.analyzeFrames]'s analyzer, on that thread, and
 * holds the platform's detector from the first frame until it's closed:
 *
 * ```
 * if (HandDetector.availability is Capability.Supported) {
 *     LaunchedEffect(session) {
 *         HandDetector().use { detector ->
 *             session.analyzeFrames(FrameOptions(maxDimension = 640)) { frame ->
 *                 hands = detector.detect(frame)
 *             }
 *         }
 *     }
 * }
 * ```
 *
 * @param maxHands The most hands it finds in a frame, at least 1. Each costs about as much as
 *     the first.
 */
public class HandDetector(
    /** The most hands it finds in a frame. */
    public val maxHands: Int = 2,
) : AutoCloseable {
    init {
        require(maxHands >= 1) { "A hand detector finds at least one hand" }
    }

    /** The platform's detector. */
    private val gate = PortraitGate { platformHandEngine(maxHands) }

    /** What the frame's colour is read into. */
    private val image = UprightImage()

    /**
     * The hands in [frame], which has to be inside the analyzer call that received it; none once
     * this is closed. It blocks until the platform's detector is done, and the first call also
     * waits for the detector to load. In a browser, whose one thread can't wait, it hands the
     * frame to the detector and returns what it last found, which may be in an earlier frame:
     * compare [DetectedHands.timestampNanos] with the frame's to tell. Until the detector has read
     * its first frame, it finds none, at [Long.MIN_VALUE].
     *
     * @throws IllegalStateException where the detector can't run here, as [availability] says,
     *     or where another call is reading: a detector reads one frame at a time.
     */
    public fun detect(frame: CameraFrame): DetectedHands {
        val timestamp = frame.timestampNanos
        return gate.read(DetectedHands(timestamp, emptyList()), {
            cantRunMessage("Hand detection", availability)
        }) { engine ->
            image.read(frame)
            val found = engine.detect(image)
            val source = engine.foundIn ?: image
            val hands = found.map { hand ->
                Hand(
                    HandJoint.entries.associateWith {
                        val at = it.ordinal * 2
                        source.toFrame(hand.joints[at], hand.joints[at + 1])
                    },
                    hand.side)
            }
            DetectedHands(source.timestampNanos, hands)
        }
    }

    /** Closes the platform's detector, at once or as a call under way returns. */
    override fun close() {
        gate.close()
    }

    override fun toString(): String = "HandDetector(maxHands=$maxHands)"

    public companion object {
        /**
         * Whether hands can be found here: [Capability.Supported] where they can;
         * [Capability.Unsupported] where the device can't: on Android before API 24, which
         * MediaPipe's tasks need; on iOS before 14, which has no hand pose; and in the iOS
         * simulator, which runs Vision's hand pose without its model's engine; or
         * [Capability.Unavailable] for [UnavailableReason.ModelMissing] where the app hasn't
         * added the detector: on Android, MediaPipe's vision tasks and its
         * `gesture_recognizer.task` model in the app's assets; on the desktop, ONNX Runtime and
         * the palm and hand models.
         */
        public val availability: Capability<Unit>
            get() = platformHandAvailability()
    }
}

/** The hands found in one frame. */
public class DetectedHands internal constructor(
    /** The [CameraFrame.timestampNanos] of the frame they were found in. */
    public val timestampNanos: Long,
    /** The hands, the likeliest first. */
    public val hands: List<Hand>,
) {
    override fun toString(): String = "DetectedHands(at $timestampNanos, $hands)"
}

/** A hand in a frame. */
public class Hand internal constructor(
    /** Where each joint is, in frame coordinates. Every hand has all 21. */
    public val joints: Map<HandJoint, Offset>,
    /** Which of the person's hands it is, or null where the platform can't tell. */
    public val side: HandSide?,
) {
    override fun toString(): String = "Hand($side, $joints)"
}

/** Which of a person's hands. */
public enum class HandSide {
    /** Their left hand. */
    LEFT,

    /** Their right hand. */
    RIGHT,
}

/**
 * A point on a hand: the wrist, and four on each finger from its base to its tip. A finger's
 * base is the knuckle it bends at, the thumb's the joint at the wrist.
 */
public enum class HandJoint {
    /** The middle of the wrist. */
    WRIST,

    /** The thumb's joint at the wrist. */
    THUMB_BASE,

    /** The thumb's knuckle. */
    THUMB_KNUCKLE,

    /** The thumb's joint below its tip. */
    THUMB_JOINT,

    /** The thumb's tip. */
    THUMB_TIP,

    /** The index finger's knuckle. */
    INDEX_KNUCKLE,

    /** The index finger's middle joint. */
    INDEX_MIDDLE_JOINT,

    /** The index finger's joint below its tip. */
    INDEX_END_JOINT,

    /** The index finger's tip. */
    INDEX_TIP,

    /** The middle finger's knuckle. */
    MIDDLE_KNUCKLE,

    /** The middle finger's middle joint. */
    MIDDLE_MIDDLE_JOINT,

    /** The middle finger's joint below its tip. */
    MIDDLE_END_JOINT,

    /** The middle finger's tip. */
    MIDDLE_TIP,

    /** The ring finger's knuckle. */
    RING_KNUCKLE,

    /** The ring finger's middle joint. */
    RING_MIDDLE_JOINT,

    /** The ring finger's joint below its tip. */
    RING_END_JOINT,

    /** The ring finger's tip. */
    RING_TIP,

    /** The little finger's knuckle. */
    LITTLE_KNUCKLE,

    /** The little finger's middle joint. */
    LITTLE_MIDDLE_JOINT,

    /** The little finger's joint below its tip. */
    LITTLE_END_JOINT,

    /** The little finger's tip. */
    LITTLE_TIP,
}
