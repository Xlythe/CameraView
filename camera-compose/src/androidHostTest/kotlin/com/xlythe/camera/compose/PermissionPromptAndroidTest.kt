package com.xlythe.camera.compose

import android.Manifest
import android.content.Context
import android.view.View
import androidx.activity.compose.LocalActivityResultRegistryOwner
import androidx.activity.result.ActivityResultRegistry
import androidx.activity.result.ActivityResultRegistryOwner
import androidx.activity.result.contract.ActivityResultContract
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.runComposeUiTest
import androidx.core.app.ActivityOptionsCompat
import androidx.test.core.app.ApplicationProvider
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse

/**
 * The Android prompt: an activity-result launcher registered with the composition's activity,
 * here a registry that records each launch and answers it as the test says.
 */
@OptIn(ExperimentalTestApi::class)
class PermissionPromptAndroidTest : PlatformTest() {
    /** Records each permission launched and answers it with [answer], or leaves it unanswered. */
    private class FakeRegistry(private val answer: (String) -> Boolean?) : ActivityResultRegistry() {
        /** Every permission launched, in order. */
        val launched = mutableListOf<String>()

        override fun <I, O> onLaunch(
            requestCode: Int,
            contract: ActivityResultContract<I, O>,
            input: I,
            options: ActivityOptionsCompat?,
        ) {
            launched += input as String
            answer(input)?.let { dispatchResult(requestCode, it) }
        }
    }

    /** An activity with [registry]. */
    private fun ownerOf(registry: ActivityResultRegistry) = object : ActivityResultRegistryOwner {
        override val activityResultRegistry: ActivityResultRegistry = registry
    }

    @Test
    fun aRequestLaunchesAndroidsDialogForEachPermission() = runComposeUiTest {
        val provider = FakeCameraProvider(
            camera = PermissionStatus.REQUESTABLE, microphone = PermissionStatus.REQUESTABLE)
        val registry = FakeRegistry { name ->
            // The user allows the camera and refuses the microphone for good.
            if (name == Manifest.permission.CAMERA) {
                provider.permissions.getValue(Permission.CAMERA).value = PermissionStatus.GRANTED
                true
            } else {
                provider.permissions.getValue(Permission.MICROPHONE).value =
                    PermissionStatus.DENIED
                false
            }
        }
        var answers by mutableStateOf(emptyList<PermissionStatus>())
        setContent {
            CompositionLocalProvider(
                LocalActivityResultRegistryOwner provides ownerOf(registry),
                LocalCameraProvider provides provider,
            ) {
                val session = rememberCameraSession()
                LaunchedEffect(session) {
                    answers = listOf(
                        session.requestPermission(Permission.CAMERA),
                        session.requestPermission(Permission.MICROPHONE),
                        // Refused for good, so asked no more.
                        session.requestPermission(Permission.MICROPHONE),
                    )
                }
            }
        }
        waitUntil { answers.isNotEmpty() }

        assertEquals(
            listOf(PermissionStatus.GRANTED, PermissionStatus.DENIED, PermissionStatus.DENIED),
            answers)
        assertEquals(
            listOf(Manifest.permission.CAMERA, Manifest.permission.RECORD_AUDIO), registry.launched)
    }

    @Test
    fun withNoActivityToRegisterWithTheStatusComesBackUnchanged() = runComposeUiTest {
        val provider = FakeCameraProvider(camera = PermissionStatus.REQUESTABLE)
        val application = ApplicationProvider.getApplicationContext<Context>()
        var answer by mutableStateOf<PermissionStatus?>(null)
        setContent {
            // Neither the context nor the view leads to an activity-result registry.
            CompositionLocalProvider(
                LocalContext provides application,
                LocalView provides View(application),
                LocalCameraProvider provides provider,
            ) {
                val session = rememberCameraSession()
                LaunchedEffect(session) { answer = session.requestPermission(Permission.CAMERA) }
            }
        }
        waitUntil { answer != null }

        assertEquals(PermissionStatus.REQUESTABLE, answer)
    }

    @Test
    fun aSessionWhoseCompositionLeftAnswersWithoutLaunching() = runComposeUiTest {
        val provider = FakeCameraProvider(camera = PermissionStatus.REQUESTABLE)
        val registry = FakeRegistry { true }
        val owner = ownerOf(registry)
        var shown by mutableStateOf(true)
        var session: CameraSession? = null
        setContent {
            if (shown) {
                CompositionLocalProvider(
                    LocalActivityResultRegistryOwner provides owner,
                    LocalCameraProvider provides provider,
                ) {
                    session = rememberCameraSession()
                }
            }
        }
        waitForIdle()
        shown = false
        waitForIdle()

        assertEquals(PermissionStatus.REQUESTABLE, session!!.requestPermission(Permission.CAMERA))
        assertEquals(emptyList(), registry.launched)
    }

    @Test
    fun aPromptShowingAsTheCompositionLeavesIsReleased() = runComposeUiTest {
        val provider = FakeCameraProvider(camera = PermissionStatus.REQUESTABLE)
        // The dialog stays up.
        val registry = FakeRegistry { null }
        val owner = ownerOf(registry)
        var shown by mutableStateOf(true)
        var prompt: PermissionPrompt? = null
        setContent {
            if (shown) {
                CompositionLocalProvider(LocalActivityResultRegistryOwner provides owner) {
                    prompt = rememberPermissionPrompt(provider)
                }
            }
        }
        waitForIdle()

        coroutineScope {
            val showing = async(start = CoroutineStart.UNDISPATCHED) {
                prompt!!.show(Permission.CAMERA)
            }
            assertEquals(listOf(Manifest.permission.CAMERA), registry.launched)
            assertFalse(showing.isCompleted)
            shown = false
            waitForIdle()
            showing.await()
        }
        // A prompt whose composition has left shows nothing.
        prompt!!.show(Permission.CAMERA)
        assertEquals(listOf(Manifest.permission.CAMERA), registry.launched)
    }
}
