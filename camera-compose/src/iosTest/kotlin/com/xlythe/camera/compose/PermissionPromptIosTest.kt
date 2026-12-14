package com.xlythe.camera.compose

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancel
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.yield
import platform.darwin.DISPATCH_QUEUE_PRIORITY_DEFAULT
import platform.darwin.dispatch_async
import platform.darwin.dispatch_get_global_queue
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * The iOS prompt, through the seam AVFoundation's request goes through: the system's prompt
 * itself would need a person to answer it, so a fake answers from another thread as AVFoundation
 * does.
 */
class PermissionPromptIosTest {
    @Test
    fun aSessionAsksAndReadsTheAnswerOnceTheSystemReplies() = runBlocking {
        val provider = FakeCameraProvider(camera = PermissionStatus.REQUESTABLE)
        val asked = mutableListOf<Permission>()
        val prompt = accessPrompt { permission, answered ->
            asked += permission
            dispatch_async(dispatch_get_global_queue(DISPATCH_QUEUE_PRIORITY_DEFAULT.toLong(), 0u)) {
                provider.permissions.getValue(permission).value = PermissionStatus.GRANTED
                answered(true)
            }
        }
        val scope = CoroutineScope(Dispatchers.Default + Job())
        try {
            val session = CameraSession(provider, scope, prompt)
            val status = withTimeout(5_000) { session.requestPermission(Permission.CAMERA) }

            assertEquals(PermissionStatus.GRANTED, status)
            assertEquals(listOf(Permission.CAMERA), asked)
            // Decided, so asking again shows nothing.
            assertEquals(PermissionStatus.GRANTED, session.requestPermission(Permission.CAMERA))
            assertEquals(listOf(Permission.CAMERA), asked)
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun aCancelledWaitTakesTheLateAnswerQuietly() = runBlocking {
        var answer: ((Boolean) -> Unit)? = null
        val prompt = accessPrompt { _, answered -> answer = answered }
        val waiting = launch(Dispatchers.Default) { prompt.show(Permission.MICROPHONE) }
        withTimeout(5_000) { while (answer == null) yield() }

        waiting.cancelAndJoin()
        answer!!(false)
        assertTrue(waiting.isCancelled)
    }
}
