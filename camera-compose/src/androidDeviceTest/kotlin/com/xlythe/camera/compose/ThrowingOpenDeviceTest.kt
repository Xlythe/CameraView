package com.xlythe.camera.compose

import android.Manifest
import android.os.SystemClock
import androidx.lifecycle.Lifecycle
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.After
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * An open that throws on the main thread, on a device: it fails with the system error the
 * desktop and iOS opens report, and the app goes on. The throw comes before any camera opens.
 */
@RunWith(AndroidJUnit4::class)
class ThrowingOpenDeviceTest {
    /** What runs the test, and the activity's main thread. */
    private val instrumentation = InstrumentationRegistry.getInstrumentation()

    @Before
    fun setUp() {
        // The session asks the provider to open only with the permission; the throw comes after.
        instrumentation.uiAutomation.grantRuntimePermission(
            instrumentation.targetContext.packageName, Manifest.permission.CAMERA)
        instrumentation.runOnMainSync { Scene.reset() }
    }

    @After
    fun tearDown() {
        instrumentation.runOnMainSync { Scene.reset() }
    }

    @Test
    fun anOpenThatThrowsFailsAndTheAppGoesOn() {
        ActivityScenario.launch(ThrowingViewfinderActivity::class.java).use { scenario ->
            await("the session") { Scene.session }

            instrumentation.runOnMainSync { Scene.open("BACK") }

            assertEquals(
                CameraSessionState.Failed(CameraId("BACK"), CameraFailure.SystemError(0)),
                await("the open answers") { Scene.opened })
            // The activity is still up, and its main thread still runs what it's given.
            var ran = false
            instrumentation.runOnMainSync { ran = true }
            assertTrue(ran)
            assertEquals(Lifecycle.State.RESUMED, scenario.state)
        }
    }

    /** Waits for [read] to give something, and returns it. */
    private fun <T : Any> await(description: String, read: () -> T?): T {
        val deadline = SystemClock.elapsedRealtime() + TIMEOUT_MILLIS
        while (true) {
            read()?.let { return it }
            check(SystemClock.elapsedRealtime() < deadline) { "Timed out waiting until $description" }
            Thread.sleep(20)
        }
    }

    private companion object {
        /** How long anything the test waits for may take. */
        const val TIMEOUT_MILLIS = 10_000L
    }
}
