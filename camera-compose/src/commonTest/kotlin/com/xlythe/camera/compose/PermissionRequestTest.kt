package com.xlythe.camera.compose

import com.xlythe.camera.compose.FakeCameraProvider.Companion.BACK
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue

@OptIn(ExperimentalCoroutinesApi::class)
class PermissionRequestTest {
    /**
     * A system prompt the test answers by hand: showing it records the permission and waits for
     * [answer], which also sets what the platform then reports.
     */
    private class FakePrompt(private val provider: FakeCameraProvider) : PermissionPrompt {
        /** Every prompt shown, in order. */
        val shown = mutableListOf<Permission>()

        /** The prompt showing now, which [answer] dismisses. */
        private var showing: CompletableDeferred<Unit>? = null

        /** Whether a prompt shows now. */
        val isShowing: Boolean
            get() = showing?.isActive == true

        override suspend fun show(permission: Permission) {
            shown += permission
            val prompt = CompletableDeferred<Unit>()
            showing = prompt
            prompt.await()
        }

        /** The user answers the prompt showing now, leaving [permission] at [status]. */
        fun answer(permission: Permission, status: PermissionStatus) {
            provider.permissions.getValue(permission).value = status
            showing!!.complete(Unit)
        }
    }

    /** A session on [provider] that shows [prompt], with its loop already running. */
    private fun TestScope.sessionOn(
        provider: FakeCameraProvider,
        prompt: PermissionPrompt,
        scope: CoroutineScope = backgroundScope,
    ): CameraSession = CameraSession(provider, scope, prompt).also { runCurrent() }

    @Test
    fun aPermissionThatIsNotRequestableComesBackWithoutAsking() = runTest {
        for (status in listOf(
            PermissionStatus.GRANTED, PermissionStatus.DENIED, PermissionStatus.RESTRICTED)) {
            val provider = FakeCameraProvider(camera = status)
            val prompt = FakePrompt(provider)
            val session = sessionOn(provider, prompt)

            assertEquals(status, session.requestPermission(Permission.CAMERA))
            assertEquals(emptyList(), prompt.shown)
        }
    }

    @Test
    fun aRequestablePermissionShowsThePromptAndReturnsTheAnswer() = runTest {
        val provider = FakeCameraProvider(camera = PermissionStatus.REQUESTABLE)
        val prompt = FakePrompt(provider)
        val session = sessionOn(provider, prompt)

        val request = async { session.requestPermission(Permission.CAMERA) }
        runCurrent()
        assertEquals(listOf(Permission.CAMERA), prompt.shown)
        assertTrue(!request.isCompleted)

        prompt.answer(Permission.CAMERA, PermissionStatus.GRANTED)
        runCurrent()
        assertEquals(PermissionStatus.GRANTED, request.getCompleted())

        // With the permission, the camera opens.
        val open = async { session.open(BACK.id) }
        runCurrent()
        provider.opens.single().succeed()
        runCurrent()
        assertIs<CameraSessionState.Open>(open.getCompleted())
    }

    @Test
    fun theSessionNeverAsksOnItsOwnAndARefusalIsNotAskedAgain() = runTest {
        val provider = FakeCameraProvider(camera = PermissionStatus.REQUESTABLE)
        val prompt = FakePrompt(provider)
        val session = sessionOn(provider, prompt)

        // An open without permission fails, and asks nothing.
        val failed = session.open(BACK.id)
        assertEquals(
            CameraSessionState.Failed(
                BACK.id, CameraFailure.PermissionDenied(PermissionStatus.REQUESTABLE)),
            failed)
        assertEquals(emptyList(), prompt.shown)
        assertEquals(emptyList(), provider.opens)

        // The app asks, and the user says no for good.
        val request = async { session.requestPermission(Permission.CAMERA) }
        runCurrent()
        prompt.answer(Permission.CAMERA, PermissionStatus.DENIED)
        runCurrent()
        assertEquals(PermissionStatus.DENIED, request.getCompleted())

        // Opening again fails as denied, and asking again returns the refusal without a prompt.
        assertEquals(
            CameraSessionState.Failed(
                BACK.id, CameraFailure.PermissionDenied(PermissionStatus.DENIED)),
            session.open(BACK.id))
        assertEquals(PermissionStatus.DENIED, session.requestPermission(Permission.CAMERA))
        assertEquals(listOf(Permission.CAMERA), prompt.shown)
    }

    @Test
    fun requestsWhileThePromptShowsShareItsAnswerEvenWhenTheFirstIsCancelled() = runTest {
        val provider = FakeCameraProvider(camera = PermissionStatus.REQUESTABLE)
        val prompt = FakePrompt(provider)
        val session = sessionOn(provider, prompt)

        val first = async { session.requestPermission(Permission.CAMERA) }
        val second = async { session.requestPermission(Permission.CAMERA) }
        runCurrent()
        first.cancel()
        runCurrent()
        assertTrue(prompt.isShowing)

        prompt.answer(Permission.CAMERA, PermissionStatus.GRANTED)
        runCurrent()
        assertEquals(PermissionStatus.GRANTED, second.getCompleted())
        assertTrue(first.isCancelled)
        assertEquals(listOf(Permission.CAMERA), prompt.shown)
    }

    @Test
    fun theCameraAndMicrophoneAreAskedOneAtATime() = runTest {
        val provider = FakeCameraProvider(
            camera = PermissionStatus.REQUESTABLE, microphone = PermissionStatus.REQUESTABLE)
        val prompt = FakePrompt(provider)
        val session = sessionOn(provider, prompt)

        val camera = async { session.requestPermission(Permission.CAMERA) }
        val microphone = async { session.requestPermission(Permission.MICROPHONE) }
        runCurrent()
        assertEquals(listOf(Permission.CAMERA), prompt.shown)

        prompt.answer(Permission.CAMERA, PermissionStatus.GRANTED)
        runCurrent()
        assertEquals(PermissionStatus.GRANTED, camera.getCompleted())
        assertEquals(listOf(Permission.CAMERA, Permission.MICROPHONE), prompt.shown)

        prompt.answer(Permission.MICROPHONE, PermissionStatus.REQUESTABLE)
        runCurrent()
        // Dismissed without an answer, so it can be asked again later.
        assertEquals(PermissionStatus.REQUESTABLE, microphone.getCompleted())
    }

    @Test
    fun aSessionThatHasEndedReturnsTheStatusWithoutAsking() = runTest {
        val provider = FakeCameraProvider(camera = PermissionStatus.REQUESTABLE)
        val prompt = FakePrompt(provider)
        val scope = CoroutineScope(backgroundScope.coroutineContext + Job())
        val session = sessionOn(provider, prompt, scope)
        scope.cancel()
        runCurrent()

        assertEquals(PermissionStatus.REQUESTABLE, session.requestPermission(Permission.CAMERA))
        assertEquals(emptyList(), prompt.shown)
    }

    @Test
    fun aSessionWithNoPromptReturnsTheStatusUnchanged() = runTest {
        val provider = FakeCameraProvider(camera = PermissionStatus.REQUESTABLE)
        val session = sessionOn(provider, PermissionPrompt.NONE)

        assertEquals(PermissionStatus.REQUESTABLE, session.requestPermission(Permission.CAMERA))
    }
}
