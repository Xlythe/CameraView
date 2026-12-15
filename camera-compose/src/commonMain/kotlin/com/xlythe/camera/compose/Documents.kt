package com.xlythe.camera.compose

import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.min

/**
 * Finds a page, a receipt or a card in the camera's frames: something four-sided lying on what
 * differs from it in shade, as a document lies on a desk. It finds it with the platform's own
 * detector, Vision's on iOS and camera-view's on Android; the desktop uses camera-view's, the
 * same as Android's. Each says what it found by its shape, so an app can frame a scan the same way
 * everywhere.
 *
 * It reads a frame from inside [CameraSession.analyzeFrames]'s analyzer, on that thread:
 *
 * ```
 * if (DocumentFinder.availability is Capability.Supported) {
 *     LaunchedEffect(session) {
 *         DocumentFinder().use { finder ->
 *             session.analyzeFrames(FrameOptions(maxDimension = 640)) { frame ->
 *                 document = finder.find(frame)
 *             }
 *         }
 *     }
 * }
 * ```
 *
 * Finding works offline: every platform's detector is on the device.
 */
public class DocumentFinder : AutoCloseable {
    /** The platform's detector. */
    private val gate = EngineGate { platformDocumentEngine() }

    /** What the frame's brightness is read into. */
    private val luma = UprightLuma()

    /**
     * The document in [frame], which has to be inside the analyzer call that received it, or
     * null where there's none; none once this is closed. It blocks until the platform's detector
     * is done.
     *
     * @throws IllegalStateException where the finder can't run here, as [availability] says,
     *     or where another call is finding: a finder reads one frame at a time.
     */
    public fun find(frame: CameraFrame): Document? = gate.read(null, {
        throw IllegalStateException(cantRunMessage("Document finding", availability))
    }) {
        luma.read(frame)
        val found = it.find(luma) ?: return@read null
        val ordered = clockwiseFromTopLeft(found.corners)
        if (ordered.size != 4) return@read null
        Document(
            ordered.map { corner -> sceneToFrame(corner, frame) },
            shapeOf(aspect(ordered, luma.width.toFloat(), luma.height.toFloat())),
            found.confidence.coerceIn(0f, 1f))
    }

    /**
     * Lets the platform's detector go: at once, or as a find under way on another thread ends,
     * which is asked to end early. Finding afterwards finds nothing.
     */
    override fun close() {
        gate.close()
    }

    override fun toString(): String = "DocumentFinder"

    public companion object {
        /**
         * Whether documents can be found here: [Capability.Supported] on every platform today,
         * as each has its detector built in.
         */
        public val availability: Capability<Unit>
            get() = platformDocumentAvailability()
    }
}

/** What a [Document] is, by its shape. */
public enum class DocumentShape {
    /** A sheet of paper, or anything squarer than a card: A4 is 1.41 to 1, US Letter 1.29. */
    PAGE,

    /** A till receipt: long and narrow, its long side at least 2.1 times its short one. */
    RECEIPT,

    /** A business card or an ID card: from 1.5 times as long as it's wide, up to a receipt's. */
    CARD,
}

/**
 * A document found in a frame.
 *
 * [corners] are in frame coordinates, as a [ViewfinderScope] maps them onto the viewfinder with
 * `toView`. They're its four corners, clockwise as the scene reads, from the one nearest the top
 * left of the scene.
 */
public class Document internal constructor(
    /** Its four corners, in frame coordinates. */
    public val corners: List<Offset>,
    /** What it is, by the ratio of its sides as the camera sees them. */
    public val shape: DocumentShape,
    /** How sure the detector is, from 0 to 1. */
    public val confidence: Float,
) {
    /** The smallest rectangle, in frame coordinates, that holds its corners. */
    public val bounds: Rect
        get() = boundsOf(corners)

    override fun equals(other: Any?): Boolean = other is Document && other.corners == corners &&
        other.shape == shape && other.confidence == confidence

    override fun hashCode(): Int =
        (corners.hashCode() * 31 + shape.hashCode()) * 31 + confidence.hashCode()

    override fun toString(): String = "Document($shape, at $corners, $confidence sure)"
}

/** A document a platform's detector found, its corners as fractions of the upright scene. */
internal class FoundDocument(
    /** Its four corners in the upright scene, as fractions of its width and height. */
    val corners: List<Offset>,
    /** How sure the detector is, from 0 to 1. */
    val confidence: Float,
)

/** Finds a document in a [UprightLuma]. */
internal interface DocumentEngine : FrameEngine {
    /** The document in [luma], or null. */
    fun find(luma: UprightLuma): FoundDocument?
}

/** This platform's document detector, or null where it has none. */
internal expect fun platformDocumentEngine(): DocumentEngine?

/** Whether this platform has a document detector. */
internal expect fun platformDocumentAvailability(): Capability<Unit>

/**
 * The ratio of a four-sided shape's longer pair of opposite sides to its shorter pair, each pair
 * averaged, so a page seen at an angle keeps roughly its own proportions: [corners] in order
 * round it, as fractions of a picture [width] by [height]. camera-view's finder measures pages
 * the same way.
 */
internal fun aspect(corners: List<Offset>, width: Float, height: Float): Float {
    fun side(a: Int, b: Int): Float = hypot(
        (corners[b].x - corners[a].x) * width, (corners[b].y - corners[a].y) * height)
    val across = (side(0, 1) + side(2, 3)) / 2
    val down = (side(1, 2) + side(3, 0)) / 2
    val shorter = min(across, down)
    return if (shorter <= 0f) 0f else max(across, down) / shorter
}

/** What a document whose sides are in [aspect]'s ratio is. */
internal fun shapeOf(aspect: Float): DocumentShape = when {
    aspect >= MIN_RECEIPT_ASPECT -> DocumentShape.RECEIPT
    aspect >= MIN_CARD_ASPECT -> DocumentShape.CARD
    else -> DocumentShape.PAGE
}

/**
 * The least ratio of a card's long side to its short one. An ID card is 1.59 and business cards
 * run from 1.55 to 1.75; paper is squarer.
 */
internal const val MIN_CARD_ASPECT = 1.5f

/** The least ratio of a receipt's sides: a till roll is 57 to 80 mm wide, and long. */
internal const val MIN_RECEIPT_ASPECT = 2.1f
