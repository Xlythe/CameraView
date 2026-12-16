package com.xlythe.camera.compose

import android.content.Context
import android.graphics.Color
import android.graphics.Matrix
import android.graphics.RectF
import android.location.Location
import android.os.Looper
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.ViewGroup
import androidx.annotation.MainThread
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.viewinterop.AndroidView
import com.xlythe.camera.compose.PhotoMode as SharedPhotoMode
import com.xlythe.view.camera.CameraError
import com.xlythe.view.camera.CameraView
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.io.File
import kotlin.math.abs

/**
 * The shape pictures and recordings take for what [transform] shows: the view's, centred, where
 * what it shows fills the view, as a cropping placement does at its default alignment, and as any
 * placement does of frames already in the view's shape; the camera's own where it fits frames of
 * another shape whole between bars. Null where it shows none of the frame.
 *
 * Shapes within [SAME_SHAPE] of each other count as one, so frames the camera streams in the
 * view's shape take it, though a fitted placement of them leaves bars of a pixel or so.
 */
internal fun captureShape(transform: PreviewTransform): CameraView.AspectRatio? {
    val shown = transform.frameToView(transform.visibleFrame ?: return null)
    val view = transform.viewSize
    if (shown.height <= 0f || view.height <= 0f) return null
    val ratio = (shown.width / shown.height) / (view.width / view.height)
    return if (abs(ratio - 1) <= SAME_SHAPE) CameraView.AspectRatio.VIEW
    else CameraView.AspectRatio.AUTO
}

/** How far apart, as a fraction, two shapes may be and still count as one. */
private const val SAME_SHAPE = 0.01f

/**
 * The CameraView behind a session: its backend streams the preview and lays it out as it always
 * does, and this reports how the frames lie and moves them to where the viewfinder places them.
 *
 * Its backend's transform places the frames as camera-view does, centred and cropped to fill the
 * view. The viewfinder's placement differs from that by a mapping from view to view, which is
 * applied after the backend's: the frames land where the viewfinder says, through whatever the
 * backend does to get them upright. With the viewfinder's default placement that mapping is the
 * identity, and the backend's transform is shown untouched.
 *
 * It takes no input and draws nothing of its own: gestures, keys and focus belong to the app's
 * own composables over the viewfinder, which focus the camera through [focusOn].
 */
internal class BridgedCameraView(context: Context) : CameraView(context) {
    /** What the view tells its provider, on the main thread. */
    interface Events {
        /** The camera opened and is streaming. */
        fun onOpened()

        /** The camera closed, whether asked to or because the view's surface went. */
        fun onClosed()

        /** The camera failed, and camera-view has stopped trying. */
        fun onFailed(error: CameraError)

        /** The backend has laid the preview out again, so its geometry may have changed. */
        fun onPreviewChanged()

        /** A camera was plugged in or out while one was open. */
        fun onCamerasChanged()
    }

    /** Where what the view does is told, once its provider is listening. */
    var events: Events? = null

    /** False until this class's own fields are set, since CameraView's constructor runs first. */
    private var constructed = false

    /** Written on the main thread only. */
    private val mutableGeometry = MutableStateFlow<PreviewGeometry?>(null)

    /** How the frames lie, as the backend last laid them out; null before it has. */
    val geometry: StateFlow<PreviewGeometry?> = mutableGeometry.asStateFlow()

    /** The transform the backend last asked for, which places the frames camera-view's way. */
    private val asked = Matrix()

    /** Whether the backend has asked for a transform since the view was made. */
    private var hasAsked = false

    /** Where the viewfinder places the frames, or null until it knows. */
    private var placement: PreviewTransform? = null

    /**
     * Whether the next recording records sound. Without, it has no sound track and leaves the
     * microphone, and its permission, alone.
     */
    var soundWanted = true

    /** Told on the main thread once a recording's recorder starts taking frames. */
    var recordingStarted: (() -> Unit)? = null

    /** Told whether the camera focused, for the focus [focusOn] asked for. Main thread. */
    private var focusAnswer: ((Boolean) -> Unit)? = null

    /** Whether the camera took the focus request [focusOn] is making. Main thread. */
    private var focusTaken = false

    init {
        // What shows beside frames the viewfinder fits inside it is the app's.
        setBackgroundColor(Color.TRANSPARENT)
        isFocusable = false
        isPinchToZoomEnabled = false
        isFocusReticleEnabled = false
        for (gesture in Gesture.entries) setGestureEnabled(gesture, false)
        // The frames are reported whole, and the viewfinder decides how much of them shows; a
        // stream cut to the view's shape would leave nothing for it to decide.
        setMatchPreviewAspectRatio(false)
        // Captures take the shape of what the viewfinder shows: the view's, centred, as its
        // default placement crops the frames. place() keeps it to the placement.
        aspectRatio = AspectRatio.VIEW
        setFocusListener(object : FocusListener {
            override fun onFocusRequested(area: RectF) {
                focusTaken = true
            }

            override fun onFocusCompleted(area: RectF, locked: Boolean) {
                val answer = focusAnswer
                focusAnswer = null
                answer?.invoke(locked)
            }
        })
        setOnCameraStateChangedListener(object : OnCameraStateChangedListener {
            override fun onCameraOpened() {
                // The legacy backend asks for its transform before it sizes the frames.
                if (hasAsked && readGeometry()) show()
                events?.onOpened()
            }

            override fun onCameraClosed() {
                events?.onClosed()
            }

            override fun onCamerasChanged() {
                events?.onCamerasChanged()
            }
        })
        constructed = true
    }

    override fun onCameraFailed(error: CameraError) {
        events?.onFailed(error)
    }

    override fun recordsSound(): Boolean = soundWanted

    /**
     * Tags the captures that follow with [location], given by the app, or with camera-view's own
     * tagging where null.
     */
    fun tagCapturesWith(location: Location?) {
        setCaptureLocationForLibrary(location)
    }

    /**
     * Where a capture is tagged as taken now, as camera-view tags its own: the place given, or
     * the device's while location tagging is on and the app may read it, or null.
     */
    @MainThread
    fun captureLocation(): Location? = getCaptureLocationForLibrary()

    /**
     * Asks which photo modes the active camera can take, and hands them to [answer] on the main
     * thread, without the main thread waiting on the phone maker's extension service.
     */
    @MainThread
    fun askPhotoModes(answer: (Set<SharedPhotoMode>) -> Unit) {
        askSupportedPhotoModesForLibrary { modes ->
            answer(SharedPhotoMode.entries.filterTo(mutableSetOf()) { it.toCameraView() in modes })
        }
    }

    override fun onRecordingStarted() {
        recordingStarted?.invoke()
    }

    /**
     * Records into [file], telling [listener] how it ended. Sound needs the microphone's
     * permission, which the caller checks: without sound, as [soundWanted] says, it needs none.
     */
    fun record(file: File, listener: CameraView.OnCaptureResultListener) {
        startRecordingForLibrary(file, listener)
    }

    override fun setTransform(matrix: Matrix) {
        if (!constructed || Looper.myLooper() != Looper.getMainLooper()) {
            // CameraView posts it to the main thread, where it comes back here.
            super.setTransform(matrix)
            return
        }
        asked.set(matrix)
        hasAsked = true
        readGeometry()
        show()
        events?.onPreviewChanged()
    }

    /** Reads how the frames lie now into [geometry], and says whether that changed it. */
    private fun readGeometry(): Boolean {
        val geometry = previewBufferSize?.let { buffer ->
            PreviewGeometry(Resolution(buffer.x, buffer.y), previewTurn, isUsingFrontFacingCamera)
        }
        if (geometry == mutableGeometry.value) return false
        mutableGeometry.value = geometry
        return true
    }

    /**
     * Focuses and meters at [framePoint] of the frames, as a tap on the view where camera-view
     * shows that point does, and tells [answer] whether the camera focused there. A focus still
     * waiting is told false, as the camera drops it for the new one. Returns false, telling
     * [answer] nothing, where the camera took no focus request: one that only meters, or one
     * with no frames yet.
     */
    @MainThread
    fun focusOn(framePoint: Offset, answer: (Boolean) -> Unit): Boolean {
        val geometry = mutableGeometry.value ?: return false
        // Where camera-view's own placement shows the point, which is where a tap would be. It
        // may be beyond the view's edges, where the viewfinder shows more than camera-view does.
        val own = previewTransform(
            geometry, Size(width.toFloat(), height.toFloat()), ContentScale.Crop,
            Alignment.Center, LayoutDirection.Ltr) ?: return false
        val point = own.frameToView(framePoint)
        focusAnswer?.let {
            focusAnswer = null
            it(false)
        }
        focusAnswer = answer
        focusTaken = false
        focusAtForLibrary(point.x, point.y)
        if (!focusTaken) {
            focusAnswer = null
            return false
        }
        return true
    }

    /** Places the frames where [transform] says, once it's for the frames the view streams. */
    fun place(transform: PreviewTransform?) {
        placement = transform
        shapeCaptures(transform)
        show()
    }

    /**
     * Takes pictures and recordings in the shape of what [transform] shows, as [captureShape]
     * says. Left alone while a recording runs, which a new shape would reconfigure the camera
     * under.
     */
    private fun shapeCaptures(transform: PreviewTransform?) {
        if (transform == null || transform.geometry != mutableGeometry.value || isRecording) return
        val shape = captureShape(transform) ?: return
        if (aspectRatio != shape) aspectRatio = shape
    }

    /**
     * Shows the frames through the backend's transform, then from camera-view's placement to the
     * viewfinder's. Until the viewfinder has placed the frames as they lie now, at the view's
     * size, they show camera-view's way, which is the viewfinder's default.
     */
    private fun show() {
        if (!hasAsked) return
        val shown = Matrix(asked)
        var covered = true
        val geometry = mutableGeometry.value
        val placement = placement
        if (geometry != null && placement != null && placement.geometry == geometry &&
            placement.viewSize.width == width.toFloat() &&
            placement.viewSize.height == height.toFloat()) {
            val own = previewTransform(
                geometry, placement.viewSize, ContentScale.Crop, Alignment.Center,
                LayoutDirection.Ltr)
            val ownToBuffer = own?.viewToBuffer
            if (ownToBuffer != null) {
                shown.postConcat(ownToBuffer.then(placement.bufferToView).toAndroidMatrix())
                val frame = placement.shown
                covered = frame.left <= EDGE && frame.top <= EDGE &&
                    frame.right >= width - EDGE && frame.bottom >= height - EDGE
            }
        }
        super.setTransform(shown)
        // Opaque, which draws faster, unless the frames leave part of the view for what's behind.
        val texture = asTextureView()
        if (texture.isOpaque != covered) texture.isOpaque = covered
    }

    override fun dispatchTouchEvent(event: MotionEvent): Boolean = false

    override fun dispatchGenericMotionEvent(event: MotionEvent): Boolean = false

    override fun dispatchKeyEvent(event: KeyEvent): Boolean = false

    private companion object {
        /** How far inside the view, in pixels, an edge of the frames still counts as covering it. */
        const val EDGE = 0.5f

        /** As Android's [Matrix]. */
        fun Affine.toAndroidMatrix(): Matrix = Matrix().apply {
            setValues(
                floatArrayOf(
                    a.toFloat(), c.toFloat(), tx.toFloat(),
                    b.toFloat(), d.toFloat(), ty.toFloat(),
                    0f, 0f, 1f))
        }
    }
}

/**
 * What a [BridgedCameraView] streams, shown in the viewfinder by the view itself. A view has one
 * place on screen, so where several viewfinders show the camera, the first to come shows it and
 * the others stay empty until it leaves.
 */
internal class ViewPreview(
    /** The view that streams it. */
    private val view: BridgedCameraView,
) : CameraPreview {
    override val geometry: StateFlow<PreviewGeometry?>
        get() = view.geometry

    /** The viewfinders showing this, in the order they came. */
    private val hosts = mutableStateListOf<Any>()

    @Composable
    override fun Content(transform: PreviewTransform?, modifier: Modifier) {
        val host = remember { Any() }
        DisposableEffect(host) {
            hosts += host
            onDispose { hosts -= host }
        }
        if (hosts.firstOrNull() === host) {
            AndroidView(
                factory = {
                    // Out of the viewfinder that showed it before, if one did.
                    (view.parent as? ViewGroup)?.removeView(view)
                    view
                },
                modifier = modifier,
                onRelease = { (it.parent as? ViewGroup)?.removeView(it) },
                update = { it.place(transform) },
            )
        }
    }
}
