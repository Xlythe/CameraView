package com.xlythe.camera.compose

import android.Manifest
import android.content.pm.PackageManager
import android.hardware.Camera
import android.media.CamcorderProfile
import android.media.MediaRecorder
import androidx.activity.ComponentActivity
import androidx.compose.foundation.layout.requiredSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.test.AndroidComposeUiTest
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.runAndroidComposeUiTest
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.LifecycleRegistry
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.xlythe.view.camera.CameraView
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import org.junit.After
import org.junit.Before
import org.junit.Rule
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import org.robolectric.shadows.ShadowCamcorderProfile
import org.robolectric.shadows.ShadowCamera
import org.robolectric.shadows.ShadowLooper
import org.robolectric.shadows.ShadowPausedAsyncTask
import java.io.File
import java.util.concurrent.TimeUnit
import kotlin.test.assertIs

/**
 * The shared capture contract on Android, the reference the other platforms' match: a session in
 * a viewfinder over camera-view's old-API backend, whose camera hands back a real JPEG and whose
 * recorder writes a movie's boxes and reaches its limits as a real one does. The contract runs on
 * the main looper, as an app's click handlers do, while the test runs the looper.
 */
@OptIn(ExperimentalTestApi::class, ExperimentalCoroutinesApi::class)
@RunWith(AndroidJUnit4::class)
// At API 34, as the module's other host tests are.
@Config(
    sdk = [34],
    shadows = [ShadowSurfaceTextureView::class, ShadowJpegCamera::class, ShadowMovieRecorder::class],
)
// Real bitmaps, so camera-view's own photo modes decode and merge the camera's JPEGs here.
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class AndroidCaptureContractTest : CaptureContract() {
    @get:Rule
    val folder = TemporaryFolder()

    /** The app the test runs in. */
    private val app = RuntimeEnvironment.getApplication()

    @Before
    fun setUp() {
        ShadowJpegCamera.reset()
        Shadows.shadowOf(app).grantPermissions(
            Manifest.permission.CAMERA, Manifest.permission.RECORD_AUDIO)
        Shadows.shadowOf(app.packageManager)
            .setSystemFeature(PackageManager.FEATURE_MICROPHONE, true)
        // camera-view writes a picture on AsyncTask's pool.
        ShadowPausedAsyncTask.overrideExecutor { it.run() }
        CameraView.setDefaultBackend(CameraView.Backend.LEGACY)
        ShadowCamera.addCameraInfo(0, Camera.CameraInfo().apply {
            facing = Camera.CameraInfo.CAMERA_FACING_BACK
            orientation = 90
        })
        // The recorder's profiles, which a recording's setup reads.
        for (quality in RECORDER_QUALITIES) {
            ShadowCamcorderProfile.addProfile(
                0, quality,
                ShadowCamcorderProfile.createProfile(
                    30, quality, MediaRecorder.OutputFormat.MPEG_4, MediaRecorder.VideoEncoder.H264,
                    8_000_000, 30, 1280, 720, MediaRecorder.AudioEncoder.AAC, 96_000, 44_100, 1))
        }
    }

    @After
    fun tearDown() {
        CameraView.setDefaultBackend(CameraView.Backend.AUTO)
        ShadowCamera.clearCameraInfo()
    }

    override fun withCamera(test: suspend CaptureScene.() -> Unit) =
        runAndroidComposeUiTest<ComponentActivity> {
            val harness = Harness()
            setContent {
                CompositionLocalProvider(LocalLifecycleOwner provides harness.lifecycle) {
                    Content(harness)
                }
            }
            waitForIdle()
            var opened: CameraSessionState? = null
            harness.scope.launch { opened = harness.session.open(CameraId("BACK")) }
            run("the camera opens") { opened != null }
            val open = assertIs<CameraSessionState.Open>(opened)

            val scene = object : CaptureScene {
                override val session = harness.session
                override val capabilities = open.capabilities
                override fun file(name: String): String = File(folder.root, name).path
                override suspend fun stream(millis: Long) = delay(millis)
            }
            // On the main looper, as an app's click handlers are, so the contract's waits pass
            // on its clock, which the test runs, rather than the composition's.
            val main = CoroutineScope(SupervisorJob() + Dispatchers.Main)
            val contract = main.async { scene.test() }
            try {
                run("the contract runs") { contract.isCompleted }
            } finally {
                main.cancel()
            }
            contract.getCompletionExceptionOrNull()?.let { throw it }
        }

    /** A session in a viewfinder, as the contract runs on it. */
    private class Harness {
        /** The session, once composed. */
        lateinit var session: CameraSession

        /** The composition's scope, which the session runs in. */
        lateinit var scope: CoroutineScope

        /** The lifecycle the session runs in, resumed. */
        val lifecycle = object : LifecycleOwner {
            /** Where the lifecycle stands. */
            val registry = LifecycleRegistry(this).apply { currentState = Lifecycle.State.RESUMED }

            override val lifecycle: Lifecycle
                get() = registry
        }
    }

    @Composable
    private fun Content(harness: Harness) {
        val session = rememberCameraSession()
        val scope = rememberCoroutineScope()
        SideEffect {
            harness.session = session
            harness.scope = scope
        }
        val side = with(LocalDensity.current) { VIEW_PIXELS.toDp() }
        Viewfinder(session, Modifier.requiredSize(side, side))
    }

    /**
     * Runs the main looper, its clock a frame on at a time, and hands back each picture the camera
     * takes, until [done] holds.
     */
    private fun AndroidComposeUiTest<*>.run(description: String, done: () -> Boolean) {
        val deadline = System.currentTimeMillis() + RUN_TIMEOUT_MILLIS
        while (!done()) {
            check(System.currentTimeMillis() < deadline) { "Timed out waiting until $description" }
            waitForIdle()
            ShadowLooper.idleMainLooper(FRAME_MILLIS, TimeUnit.MILLISECONDS)
            if (ShadowJpegCamera.taking) ShadowJpegCamera.deliver()
            Thread.sleep(2)
        }
        waitForIdle()
    }

    private companion object {
        /** The viewfinder's side, in pixels. */
        const val VIEW_PIXELS = 320

        /** A frame's worth of the main looper's time. */
        const val FRAME_MILLIS = 16L

        /** How long, in real time, a contract test may run. */
        const val RUN_TIMEOUT_MILLIS = 40_000L

        /** The recorder profiles camera-view may ask the old API's camera for. */
        val RECORDER_QUALITIES = intArrayOf(
            CamcorderProfile.QUALITY_LOW, CamcorderProfile.QUALITY_HIGH,
            CamcorderProfile.QUALITY_480P, CamcorderProfile.QUALITY_720P,
            CamcorderProfile.QUALITY_1080P)
    }
}
