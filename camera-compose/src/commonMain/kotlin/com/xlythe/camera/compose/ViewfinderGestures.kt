package com.xlythe.camera.compose

import androidx.compose.foundation.focusable
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.calculateCentroidSize
import androidx.compose.foundation.gestures.calculateZoom
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.input.pointer.PointerEventType
import androidx.compose.ui.input.pointer.PointerInputScope
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.input.pointer.positionChanged
import androidx.compose.ui.semantics.ProgressBarRangeInfo
import androidx.compose.ui.semantics.onClick
import androidx.compose.ui.semantics.progressBarRangeInfo
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.setProgress
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.launch
import kotlin.math.abs
import kotlin.math.pow

/**
 * Tap to focus and pinch to zoom on [session]'s camera, for a viewfinder whose frames lie as
 * [transform] says when a gesture lands: by touch, by mouse, by keyboard while the viewfinder has
 * the focus, and by a screen reader's actions. Each acts only where the open camera can, as its
 * [CameraCapabilities] say, so a camera without them takes none and a screen reader offers none.
 * A camera that refuses one all the same, as one closing meanwhile does, is left as it was.
 */
@Composable
internal fun Modifier.viewfinderGestures(
    session: CameraSession,
    transform: () -> PreviewTransform?,
    tapToFocus: Boolean,
    pinchToZoom: Boolean,
): Modifier {
    if (!tapToFocus && !pinchToZoom) return this
    val state by session.state.collectAsState()
    val controls by session.controls.collectAsState()
    val capabilities = (state as? CameraSessionState.Open)?.capabilities
    val zoomRange = if (pinchToZoom) {
        (capabilities?.zoomRatio as? Capability.Supported)?.value?.range
    } else {
        null
    }
    val focuses = tapToFocus && capabilities != null &&
        (capabilities.focusPoint is Capability.Supported ||
            capabilities.meteringPoint is Capability.Supported)
    val scope = rememberCoroutineScope()
    val zoom = remember(session) { ZoomRequests(session) }
    LaunchedEffect(zoom) { zoom.run() }
    val gestures = remember(session, scope, zoom) { Gestures(session, scope, zoom) }
    gestures.transform = transform
    gestures.zoomRange = zoomRange
    gestures.focuses = focuses

    var result = this.semantics {
        zoomRange?.let { range ->
            progressBarRangeInfo = ProgressBarRangeInfo(controls.zoomRatio.coerceIn(range), range)
            setProgress { target ->
                gestures.zoomTo(target)
                true
            }
        }
        if (focuses) {
            onClick {
                gestures.focusAtMiddle()
                true
            }
        }
    }
    if (tapToFocus) {
        result = result.pointerInput(gestures) {
            detectTapGestures(onTap = { gestures.focusAt(it) })
        }
    }
    if (pinchToZoom) {
        result = result
            .pointerInput(gestures) { detectPinches(gestures) }
            .pointerInput(gestures) { detectWheel(gestures) }
    }
    return result
        .onKeyEvent { event -> event.type == KeyEventType.KeyDown && gestures.onKey(event.key) }
        .focusable()
}

/**
 * Zooms by each pinch's spread as it changes, once its fingers have spread or closed past the
 * touch slop, and takes the pinch's moves from there so nothing beneath pans or scrolls with it.
 */
private suspend fun PointerInputScope.detectPinches(gestures: Gestures) {
    awaitEachGesture {
        awaitFirstDown(requireUnconsumed = false)
        var pinching = false
        var spread = 1f
        do {
            val event = awaitPointerEvent()
            if (event.changes.any { it.isConsumed }) break
            val zoom = event.calculateZoom()
            if (!pinching) {
                spread *= zoom
                val centroid = event.calculateCentroidSize(useCurrent = false)
                if (abs(1 - spread) * centroid > viewConfiguration.touchSlop) {
                    // From where the fingers first landed, so the slop's spread counts too.
                    pinching = true
                    gestures.startPinch()
                    gestures.pinch(spread)
                }
            } else if (zoom != 1f) {
                gestures.pinch(zoom)
            }
            if (pinching) event.changes.forEach { if (it.positionChanged()) it.consume() }
        } while (event.changes.any { it.pressed })
    }
}

/** Zooms by a mouse's wheel: in a step for each notch turned away, out for each towards. */
private suspend fun PointerInputScope.detectWheel(gestures: Gestures) {
    awaitPointerEventScope {
        while (true) {
            val event = awaitPointerEvent()
            if (event.type != PointerEventType.Scroll) continue
            val notches = event.changes.sumOf { it.scrollDelta.y.toDouble() }.toFloat()
            if (notches != 0f && gestures.scale(WHEEL_STEP.pow(-notches))) {
                event.changes.forEach { it.consume() }
            }
        }
    }
}

/** What the viewfinder's gestures do to [session]'s camera. Main thread only. */
private class Gestures(
    /** The session whose camera they act on. */
    private val session: CameraSession,
    /** Where a focus runs, for as long as the viewfinder is composed. */
    private val scope: CoroutineScope,
    /** Where zooms go. */
    private val zoom: ZoomRequests,
) {
    /** The viewfinder's transform as it stands. */
    var transform: () -> PreviewTransform? = { null }

    /** The ratios the camera zooms through, or null where it can't zoom or pinching is off. */
    var zoomRange: ClosedFloatingPointRange<Float>? = null

    /** Whether the camera focuses or meters at a point, and tapping to focus is on. */
    var focuses = false

    /** Focuses where the viewfinder point [view] shows the frame, where it does. */
    fun focusAt(view: Offset) {
        if (!focuses) return
        val frame = transform()?.viewToFrame(view) ?: return
        val point = Offset(frame.x.coerceIn(0f, 1f), frame.y.coerceIn(0f, 1f))
        scope.launch {
            try {
                session.focusAt(point)
            } catch (e: ControlException) {
                // The camera can't now, as one closing meanwhile can't: it stays as it was.
            }
        }
    }

    /** Focuses on what the middle of the viewfinder shows. */
    fun focusAtMiddle() {
        val size = transform()?.viewSize ?: return
        focusAt(Offset(size.width / 2, size.height / 2))
    }

    /** The ratio a pinch started from. */
    private var pinchRatio = 1f

    /** Notes the ratio a pinch starts from: the one asked for last, or the camera's own. */
    fun startPinch() {
        pinchRatio = zoom.current()
    }

    /** Zooms by [factor] more since the pinch's last move. */
    fun pinch(factor: Float) {
        val range = zoomRange ?: return
        pinchRatio = (pinchRatio * factor).coerceIn(range)
        zoom.request(pinchRatio)
    }

    /** Zooms by [factor] from the ratio asked for last, and says whether it could. */
    fun scale(factor: Float): Boolean {
        val range = zoomRange ?: return false
        zoom.request((zoom.current() * factor).coerceIn(range))
        return true
    }

    /** Zooms to [ratio], within the camera's range. */
    fun zoomTo(ratio: Float) {
        val range = zoomRange ?: return
        zoom.request(ratio.coerceIn(range))
    }

    /** Acts on [key], pressed while the viewfinder has the focus, and says whether it did. */
    fun onKey(key: Key): Boolean = when (key) {
        Key.Plus, Key.Equals, Key.NumPadAdd, Key.ZoomIn -> scale(KEY_STEP)
        Key.Minus, Key.NumPadSubtract, Key.ZoomOut -> scale(1 / KEY_STEP)
        Key.Enter, Key.NumPadEnter, Key.Spacebar, Key.DirectionCenter -> if (focuses) {
            focusAtMiddle()
            true
        } else {
            false
        }
        else -> false
    }
}

/**
 * The zooms a viewfinder asks [session] for, one at a time and only the latest, so a pinch that
 * moves faster than the camera zooms never queues behind itself.
 */
private class ZoomRequests(
    /** The session whose camera zooms. */
    private val session: CameraSession,
) {
    /** The latest ratio not yet asked for. */
    private val requests = Channel<Float>(Channel.CONFLATED)

    /** The ratio asked for last, until the camera has taken it. Main thread only. */
    private var pending: Float? = null

    /** The ratio the next zoom starts from: the one asked for last, else the camera's. */
    fun current(): Float = pending ?: session.controls.value.zoomRatio

    /** Asks for [ratio], replacing any not yet asked for. */
    fun request(ratio: Float) {
        pending = ratio
        requests.trySend(ratio)
    }

    /** Asks the camera for each ratio in turn, until the viewfinder leaves. */
    suspend fun run() {
        for (ratio in requests) {
            try {
                session.setZoomRatio(ratio)
            } catch (e: ControlException) {
                // The camera can't now: it stays where it was, which the controls say.
            }
            if (pending == ratio) pending = null
        }
    }
}

/** How much each notch of a mouse's wheel zooms. */
private const val WHEEL_STEP = 1.1f

/** How much each press of a zoom key zooms. */
private const val KEY_STEP = 1.25f
