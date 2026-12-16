package com.xlythe.camera.compose

import android.Manifest
import android.content.pm.PackageManager
import android.os.Build
import android.os.SystemClock
import android.util.Log
import android.view.View
import android.view.ViewGroup
import androidx.core.content.ContextCompat
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.xlythe.view.camera.CameraView
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assume.assumeTrue
import org.junit.Before
import org.junit.Rule
import org.junit.rules.TestName
import org.junit.runner.RunWith
import java.io.File
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNotNull

/**
 * [CaptureContract] on a real camera, the reference every platform is held to, through the
 * backend the run names with `-e backend CAMERA2`, `CAMERA_X` or `LEGACY`: the back camera, or the
 * first listed where there's none, in the shared viewfinder.
 *
 * How long each test takes, from the open camera to its last check, is logged under [TAG]. Every
 * capture is deleted. The flash is off and the camera's sounds are silenced. Sound is recorded only
 * where the run grants the microphone's permission; without it, the contract's test of sound
 * checks the capability and stops.
 */
@RunWith(AndroidJUnit4::class)
class CaptureContractDeviceTest : CaptureContract() {
    /** What runs the test, and the activity's main thread. */
    private val instrumentation = InstrumentationRegistry.getInstrumentation()

    /** The test package, whose permissions the run grants or not. */
    private val context = instrumentation.targetContext

    /** The backend this run drives. */
    private val backend: CameraView.Backend = CameraView.Backend.valueOf(
        InstrumentationRegistry.getArguments().getString("backend") ?: "CAMERA2")

    /** Where this run's captures are written, and deleted from. */
    private val folder = File(context.cacheDir, "capture-contract")

    /** The running test's name, for its numbers. */
    @get:Rule
    val name = TestName()

    @Before
    fun setUp() {
        folder.deleteRecursively()
        folder.mkdirs()
        instrumentation.runOnMainSync {
            CameraView.setDefaultBackend(backend)
            Scene.reset()
        }
    }

    @After
    fun tearDown() {
        folder.deleteRecursively()
        instrumentation.runOnMainSync {
            Scene.reset()
            CameraView.setDefaultBackend(CameraView.Backend.AUTO)
        }
    }

    override fun withCamera(test: suspend CaptureScene.() -> Unit) {
        assumeTrue("the camera permission is granted", granted(Manifest.permission.CAMERA))
        ActivityScenario.launch(ViewfinderActivity::class.java).use { scenario ->
            val cameraSession = await("the session") { Scene.session }
            val cameras = await("cameras are listed") {
                cameraSession.cameras.value.takeIf { it.isNotEmpty() }
            }
            val camera = cameras.firstOrNull { it.facing == CameraFacing.BACK } ?: cameras.first()
            instrumentation.runOnMainSync { Scene.open(camera.id.value) }
            val open = assertIs<CameraSessionState.Open>(await("the camera opens") { Scene.opened })
            val view = await("the viewfinder shows the camera") {
                var found: BridgedCameraView? = null
                scenario.onActivity { found = it.window.decorView.find() }
                found?.takeIf { onMain { it.isOpen } }
            }
            instrumentation.runOnMainSync {
                view.setShutterSoundEnabled(false)
                view.flash = CameraView.Flash.OFF
            }
            assertEquals(backend, onMain { view.backend })
            Thread.sleep(SETTLE_MILLIS)

            val scene = object : CaptureScene {
                override val session = cameraSession
                override val capabilities = open.capabilities
                override fun file(name: String): String = File(folder, name).path
                override suspend fun stream(millis: Long) = delay(millis)
                override val makerPhotoModes = true
            }
            val started = SystemClock.elapsedRealtime()
            runBlocking { scene.test() }
            val millis = SystemClock.elapsedRealtime() - started
            Log.i(
                TAG,
                "contract backend=$backend sdk=${Build.VERSION.SDK_INT} model=${Build.MODEL} " +
                    "test=${name.methodName} camera=${camera.facing} ms=$millis")

            instrumentation.runOnMainSync { Scene.camera = null }
            await("closed") {
                cameraSession.state.value.takeIf { it == CameraSessionState.Closed }
            }
        }
    }

    private fun View.find(): BridgedCameraView? = when (this) {
        is BridgedCameraView -> this
        is ViewGroup -> (0 until childCount).firstNotNullOfOrNull { getChildAt(it).find() }
        else -> null
    }

    private fun granted(permission: String): Boolean =
        ContextCompat.checkSelfPermission(context, permission) == PackageManager.PERMISSION_GRANTED

    /** Reads [read] on the main thread. */
    private fun <T> onMain(read: () -> T): T {
        var value: Result<T>? = null
        instrumentation.runOnMainSync { value = runCatching(read) }
        return assertNotNull(value).getOrThrow()
    }

    /** Waits until [read] gives something, and returns it. */
    private fun <T : Any> await(description: String, read: () -> T?): T {
        val deadline = SystemClock.elapsedRealtime() + TIMEOUT_MILLIS
        while (true) {
            read()?.let { return it }
            check(SystemClock.elapsedRealtime() < deadline) { "Timed out waiting until $description" }
            Thread.sleep(20)
        }
    }

    private companion object {
        /** The tag every result is logged under. */
        const val TAG = "CaptureContract"

        /** How long anything gets to happen. */
        const val TIMEOUT_MILLIS = 15_000L

        /** How long a camera's preview gets to settle, its exposure and focus with it. */
        const val SETTLE_MILLIS = 1_500L
    }
}
