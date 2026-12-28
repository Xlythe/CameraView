package com.xlythe.camera.compose

import android.os.Bundle
import android.view.WindowManager
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.unit.dp
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.layout.positionInWindow
import androidx.compose.ui.viewinterop.AndroidView
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import com.xlythe.view.camera.CameraView

/** Shows [Scene], recreated as the display turns. */
open class ViewfinderActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        // The bars go, so that nothing is drawn over the viewfinder's edges.
        WindowCompat.getInsetsController(window, window.decorView).run {
            hide(WindowInsetsCompat.Type.systemBars())
            systemBarsBehavior = WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
        }
        setContent { Scene.Content() }
    }
}

/** Shows [Scene], kept as the display turns. */
class KeptViewfinderActivity : ViewfinderActivity()

/**
 * Shows [Scene], in an activity whose permission check throws an error while the bridge resumes
 * a camera, as a broken platform service would: a step of the open that throws on the main
 * thread, before any camera is opened.
 */
class ThrowingViewfinderActivity : ViewfinderActivity() {
    override fun checkPermission(permission: String, pid: Int, uid: Int): Int {
        val resuming = Thread.currentThread().stackTrace.any {
            it.className == "com.xlythe.camera.compose.CameraViewProvider" && it.methodName == "resume"
        }
        if (resuming) throw AssertionError("The permission service failed")
        return super.checkPermission(permission, pid, uid)
    }
}

/**
 * What the test activity shows, which outlives the activity so that a recreated one shows the
 * same: a full-screen viewfinder over a marker colour, or camera-view's own CameraView in its
 * place, for comparison.
 */
object Scene {
    /** What fills the screen. */
    enum class Mode {
        /** A session in the shared viewfinder. */
        VIEWFINDER,

        /** camera-view's CameraView on its own, as an app uses it without the shared API. */
        CAMERA_VIEW,
    }

    /** The colour behind the viewfinder, which shows only where the frames leave it bare. */
    val MARKER = Color(0xFFFF00FF)

    /** Background drawn behind the viewfinder (defaults to [MARKER] for layout checks). */
    var background by mutableStateOf(MARKER)

    /** What fills the screen. */
    var mode by mutableStateOf(Mode.VIEWFINDER)

    /** In AR device checks only, the current projection of the world anchor. */
    var arPoint by mutableStateOf<Offset?>(null)

    /** The camera to open, or null for none. */
    var camera by mutableStateOf<CameraId?>(null)

    /** How many opens have been asked for, so that asking for the same camera again opens it. */
    private var attempts by mutableIntStateOf(0)

    /** How the viewfinder places the frames. */
    var contentScale by mutableStateOf(ContentScale.Crop)

    /** The session the viewfinder shows, once composed. */
    @Volatile
    var session: CameraSession? = null

    /** What the last open returned, once it has. */
    @Volatile
    var opened: CameraSessionState? = null

    /** The CameraView shown on its own, while it is. */
    @Volatile
    var cameraView: CameraView? = null

    /** How the viewfinder maps the frames, while one shows. Main thread. */
    var viewfinder: ViewfinderScope? = null

    /** Where the viewfinder's top left is in the window, in pixels. Main thread. */
    var viewfinderInWindow: Offset = Offset.Zero

    /** The facing [Mode.CAMERA_VIEW] opens. */
    var facing: CameraView.LensFacing = CameraView.LensFacing.BACK

    /** Opens the camera named [id] in the viewfinder, forgetting the last open's answer. */
    fun open(id: String) {
        opened = null
        camera = CameraId(id)
        attempts++
        mode = Mode.VIEWFINDER
    }

    /** Back to nothing shown and nothing open. */
    fun reset() {
        mode = Mode.VIEWFINDER
        background = MARKER
        arPoint = null
        camera = null
        contentScale = ContentScale.Crop
        session = null
        opened = null
        cameraView = null
        viewfinder = null
        viewfinderInWindow = Offset.Zero
    }

    @Composable
    fun Content() {
        Box(Modifier.fillMaxSize().background(background)) {
            when (mode) {
                Mode.VIEWFINDER -> Viewfinder()
                Mode.CAMERA_VIEW -> CameraViewAlone()
            }
        }
    }

    @Composable
    private fun Viewfinder() {
        val session = rememberCameraSession()
        SideEffect { Scene.session = session }
        val camera = camera
        LaunchedEffect(session, camera, attempts) {
            if (camera == null) session.close() else opened = session.open(camera)
        }
        Viewfinder(session, Modifier.fillMaxSize(), contentScale = contentScale) {
            arPoint?.let { toView(it) }?.let { center ->
                Canvas(Modifier.fillMaxSize()) {
                    drawCircle(Color.Black, 18.dp.toPx(), center, style = Stroke(6.dp.toPx()))
                    drawCircle(Color.Yellow, 18.dp.toPx(), center, style = Stroke(3.dp.toPx()))
                }
            }
            val scope = this
            DisposableEffect(scope) {
                viewfinder = scope
                onDispose { if (viewfinder === scope) viewfinder = null }
            }
            Box(Modifier.fillMaxSize().onGloballyPositioned { viewfinderInWindow = it.positionInWindow() })
        }
    }

    /** camera-view's own CameraView, opened while the activity is started, as its composable does. */
    @Composable
    private fun CameraViewAlone() {
        val lifecycle = LocalLifecycleOwner.current.lifecycle
        AndroidView(
            factory = { context ->
                CameraView(context).also {
                    it.setShutterSoundEnabled(false)
                    // Streamed whole, as the bridge streams it, so the two lay out the same frames.
                    it.setMatchPreviewAspectRatio(false)
                    // Shaped to the view, as the bridge shapes captures while its viewfinder
                    // crops, which picks the stream a camera-view of that shape picks.
                    it.aspectRatio = CameraView.AspectRatio.VIEW
                    it.lensFacing = facing
                    cameraView = it
                }
            },
            modifier = Modifier.fillMaxSize(),
        )
        DisposableEffect(lifecycle) {
            val observer = LifecycleEventObserver { _, event ->
                when (event) {
                    Lifecycle.Event.ON_START -> cameraView?.open()
                    Lifecycle.Event.ON_STOP -> cameraView?.close()
                    else -> Unit
                }
            }
            lifecycle.addObserver(observer)
            onDispose {
                lifecycle.removeObserver(observer)
                cameraView?.close()
                cameraView = null
            }
        }
    }
}
