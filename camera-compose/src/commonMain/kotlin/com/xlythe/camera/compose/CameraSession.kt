package com.xlythe.camera.compose

import androidx.compose.runtime.Stable
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.async
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.launchIn
import kotlinx.coroutines.flow.onEach
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlin.concurrent.atomics.AtomicBoolean
import kotlin.concurrent.atomics.ExperimentalAtomicApi

/**
 * Opens one camera at a time and says where it stands, for a [Viewfinder] to show. Get one from
 * [rememberCameraSession], which holds it for as long as it stays in the composition and closes
 * its camera, once, as it leaves.
 *
 * ```
 * val session = rememberCameraSession()
 * val cameras by session.cameras.collectAsState()
 * val camera = cameras.firstOrNull { it.facing == CameraFacing.BACK }
 * LaunchedEffect(camera) { if (camera != null) session.open(camera.id) }
 * Viewfinder(session, Modifier.fillMaxSize())
 * ```
 *
 * Everything that changes the session, from the app or from the platform's callbacks on whatever
 * thread they come, goes through one queue that a single coroutine, in the scope the session runs
 * in, works through in order. That coroutine alone touches the session's fields, so they need no
 * lock, and it can tell a callback for the open it's on from a late one for an open it has
 * already given up. When the scope ends, so does the session, and it closes the camera.
 */
@Stable
public class CameraSession internal constructor(
    /** The cameras the session opens: the platform's, or a test's. */
    internal val provider: CameraProvider,
    /** Where the session runs, and where a prompt waits for its answer. */
    private val scope: CoroutineScope,
    /** The system's prompt, which only [requestPermission] shows. */
    private val prompt: PermissionPrompt = PermissionPrompt.NONE,
) {
    /** Guards [prompts]. */
    private val asking = Mutex()

    /**
     * The prompt for each permission that has been asked for, whose answer every request for it
     * waits on while it shows. Guarded by [asking].
     */
    private val prompts = mutableMapOf<Permission, Deferred<PermissionStatus>>()

    /** Lets one prompt show at a time, as the platforms show one at a time. */
    private val showing = Mutex()

    /** What has happened, in the order the loop takes it. Unlimited, so a callback never waits. */
    private val events = Channel<Event>(Channel.UNLIMITED)

    /** Written by the loop only. */
    private val mutableState = MutableStateFlow<CameraSessionState>(CameraSessionState.Closed)

    /** Where the session stands, for an app to show. */
    public val state: StateFlow<CameraSessionState> = mutableState.asStateFlow()

    /** The cameras the system has now, for an app to choose from, as they come and go. */
    public val cameras: StateFlow<List<CameraInfo>>
        get() = provider.cameras

    /** Written by the loop only. */
    private val mutablePreview = MutableStateFlow<CameraPreview?>(null)

    /**
     * What the open camera streams, for a [Viewfinder] to show: set as the camera opens, or as
     * the open starts where the platform needs it on screen to open at all, and cleared before
     * the camera closes or the open is given up, so nothing draws a camera that's gone.
     */
    internal val preview: StateFlow<CameraPreview?> = mutablePreview.asStateFlow()

    /** Written by the loop only. */
    private val mutableFrameSource = MutableStateFlow<FrameSource?>(null)

    /**
     * Where the open camera's frames come from for [analyzeFrames]: set as the camera opens, and
     * cleared before it closes.
     */
    internal val frameSource: StateFlow<FrameSource?> = mutableFrameSource.asStateFlow()

    /** Whether [analyzeFrames] runs, which only one call may at a time. */
    @OptIn(ExperimentalAtomicApi::class)
    internal val analyzing = AtomicBoolean(false)

    /**
     * The open the session is on, whose callbacks it takes, or null when it's on none. Every
     * other open's callbacks are late. The loop's alone.
     */
    private var current: Attempt? = null

    init {
        scope.launch {
            try {
                // The camera's going away or losing permission ends an open as the platform's own
                // callback would. Whichever of the two the loop takes first wins; the other is late.
                provider.cameras.onEach { events.trySend(Event.CamerasChanged) }.launchIn(this)
                for (permission in Permission.entries) {
                    provider.permissionStatus(permission)
                        .onEach { events.trySend(Event.PermissionChanged(permission)) }
                        .launchIn(this)
                }
                for (event in events) handle(event)
            } finally {
                shutDown()
            }
        }
    }

    /**
     * Opens [camera], in [format] or in the platform's choice where that's null, closing any
     * camera already open. Returns the state the open reached: [CameraSessionState.Open],
     * [CameraSessionState.Interrupted] if the system stopped the camera as it opened,
     * [CameraSessionState.Failed], or [CameraSessionState.Closed] where [close], another open or
     * the session's end came first. Cancelling the caller during the open gives it up and leaves
     * the session closed; once it has returned, the camera stays open until [close].
     */
    public suspend fun open(camera: CameraId, format: CameraFormat? = null): CameraSessionState {
        val attempt = Attempt(camera, format)
        deliver(Event.Open(attempt))
        try {
            return attempt.result.await()
        } catch (e: CancellationException) {
            deliver(Event.GiveUp(attempt))
            throw e
        }
    }

    /** Closes the camera, if one is open or opening. */
    public fun close() {
        deliver(Event.Close)
    }

    /**
     * Asks the user for [permission] with the system's prompt, and returns where it stands once
     * they've answered. The prompt shows only while the permission is
     * [PermissionStatus.REQUESTABLE]; otherwise this returns the status at once, so a refusal
     * isn't asked again. Where the platform has no prompt, or none it can show from here, the
     * status comes back unchanged. The session itself never asks: an open without permission
     * fails as [CameraFailure.PermissionDenied], and the app decides whether to ask and then
     * open again.
     *
     * A request made while the prompt for the same permission shows waits for that prompt's
     * answer rather than showing another. Cancelling the caller stops its wait but can't take the
     * prompt down; once the session has ended, this returns the status without asking.
     */
    public suspend fun requestPermission(permission: Permission): PermissionStatus {
        val answer = asking.withLock {
            val showingNow = prompts[permission]?.takeIf { it.isActive }
            if (showingNow == null) {
                val status = provider.permissionStatus(permission).value
                if (status != PermissionStatus.REQUESTABLE) return status
            }
            // In the session's scope, not the caller's, so the answer reaches every request
            // waiting on it even when the one that asked has been cancelled.
            showingNow ?: scope.async {
                showing.withLock { prompt.show(permission) }
                provider.permissionStatus(permission).value
            }.also { prompts[permission] = it }
        }
        return try {
            answer.await()
        } catch (e: CancellationException) {
            // The caller's own cancellation goes on; the session's ending leaves the status.
            currentCoroutineContext().ensureActive()
            provider.permissionStatus(permission).value
        }
    }

    /** Queues [event] for the loop, or deals with it here once the session has ended. */
    private fun deliver(event: Event) {
        if (events.trySend(event).isFailure) discard(event)
    }

    /**
     * Deals with an event the loop will never take: it releases a camera opened too late and
     * answers an open the session never started.
     */
    private fun discard(event: Event) {
        when (event) {
            is Event.Opened -> event.camera.close()
            is Event.Open -> event.attempt.result.complete(CameraSessionState.Closed)
            else -> Unit
        }
    }

    private fun handle(event: Event) {
        when (event) {
            is Event.Open -> start(event.attempt)
            is Event.GiveUp -> if (event.attempt === current) {
                end()
                mutableState.value = CameraSessionState.Closed
            }
            Event.Close -> {
                end()
                mutableState.value = CameraSessionState.Closed
            }
            is Event.Opened -> opened(event)
            is Event.CapabilitiesChanged -> {
                val attempt = event.attempt
                if (attempt === current && attempt.opened != null) {
                    attempt.capabilities = event.capabilities
                    publish(attempt)
                }
            }
            is Event.Interrupted -> {
                val attempt = event.attempt
                if (attempt === current) {
                    attempt.interruption = event.reason
                    if (attempt.opened != null) publish(attempt)
                }
            }
            is Event.InterruptionEnded -> {
                val attempt = event.attempt
                if (attempt === current) {
                    attempt.interruption = null
                    if (attempt.opened != null) publish(attempt)
                }
            }
            is Event.Failed -> if (event.attempt === current) {
                // The platform is done with this open, so there's nothing left to give up on.
                event.attempt.pending = null
                fail(event.failure)
            }
            Event.CamerasChanged -> {
                val attempt = current ?: return
                val now = provider.cameras.value.firstOrNull { it.id == attempt.cameraId }
                if (now == null) {
                    fail(CameraFailure.Disconnected)
                } else if (now != attempt.camera) {
                    // The platform has learned more of the camera, as Android learns its lenses
                    // once it has opened it.
                    attempt.camera = now
                    if (attempt.opened != null) publish(attempt)
                }
            }
            is Event.PermissionChanged -> permissionChanged(event.permission)
        }
    }

    private fun start(attempt: Attempt) {
        end()
        val permission = provider.permissionStatus(Permission.CAMERA).value
        if (permission != PermissionStatus.GRANTED) {
            refuse(attempt, CameraFailure.PermissionDenied(permission))
            return
        }
        val camera = provider.cameras.value.firstOrNull { it.id == attempt.cameraId }
        if (camera == null) {
            refuse(attempt, CameraFailure.NotFound)
            return
        }
        val format = attempt.format
        if (format != null && format !in camera.formats) {
            refuse(attempt, CameraFailure.UnsupportedFormat)
            return
        }
        attempt.camera = camera
        current = attempt
        mutableState.value = CameraSessionState.Opening(camera)
        val pending = provider.open(camera, format, attempt)
        attempt.pending = pending
        mutablePreview.value = pending.preview
    }

    /** Fails an open before the platform is asked for anything. */
    private fun refuse(attempt: Attempt, failure: CameraFailure) {
        finish(attempt, CameraSessionState.Failed(attempt.cameraId, failure))
    }

    private fun opened(event: Event.Opened) {
        val attempt = event.attempt
        if (attempt !== current || attempt.opened != null) {
            // Late, or a second report of one open: the camera it hands over isn't wanted.
            if (event.camera !== attempt.opened) event.camera.close()
            return
        }
        attempt.pending = null
        attempt.opened = event.camera
        attempt.format = event.format
        attempt.capabilities = event.capabilities
        // As the platform lists it now, which may say more than it could before it opened.
        attempt.camera = provider.cameras.value.firstOrNull { it.id == attempt.cameraId }
            ?: attempt.camera
        mutablePreview.value = event.camera.preview
        mutableFrameSource.value = event.camera.frames
        publish(attempt)
        attempt.result.complete(mutableState.value)
    }

    private fun permissionChanged(permission: Permission) {
        val attempt = current ?: return
        when (permission) {
            Permission.CAMERA -> {
                val status = provider.permissionStatus(Permission.CAMERA).value
                if (status != PermissionStatus.GRANTED) fail(CameraFailure.PermissionDenied(status))
            }
            Permission.MICROPHONE -> if (attempt.opened != null) publish(attempt)
        }
    }

    /** Publishes the current open's state, with its capabilities as they stand now. */
    private fun publish(attempt: Attempt) {
        val camera = attempt.camera ?: return
        val format = attempt.format ?: return
        val capabilities = attempt.capabilities ?: return
        val microphone = provider.permissionStatus(Permission.MICROPHONE).value
        var now = capabilities
        if (microphone != PermissionStatus.GRANTED) {
            now = now.copy(
                audio = now.audio.unavailableFor(
                    UnavailableReason.PermissionRequired(Permission.MICROPHONE, microphone)))
        }
        val interruption = attempt.interruption
        mutableState.value = if (interruption == null) {
            CameraSessionState.Open(camera, format, now)
        } else {
            CameraSessionState.Interrupted(
                camera, format,
                now.unavailableFor(UnavailableReason.Interrupted(interruption)),
                interruption)
        }
    }

    /** Ends the current open with [failure]. */
    private fun fail(failure: CameraFailure) {
        val attempt = current ?: return
        // Answered first, so a caller still waiting hears the failure rather than end()'s Closed.
        finish(attempt, CameraSessionState.Failed(attempt.cameraId, failure))
        end()
    }

    private fun finish(attempt: Attempt, state: CameraSessionState) {
        mutableState.value = state
        attempt.result.complete(state)
    }

    /**
     * Lets go of the current open: closes its camera if it opened, or gives up on it if it
     * hasn't, and answers its caller if it's still waiting.
     */
    private fun end() {
        val attempt = current ?: return
        current = null
        // Before the camera goes, as a preview shown from the start of an open is shown before
        // the camera has opened.
        mutablePreview.value = null
        mutableFrameSource.value = null
        val opened = attempt.opened
        if (opened != null) {
            opened.close()
        } else {
            attempt.pending?.cancel()
        }
        attempt.result.complete(CameraSessionState.Closed)
    }

    /**
     * Runs as the session's scope ends. Closing the queue first means a callback from now on
     * can't be queued and is discarded where it comes, so no camera opened late is left open.
     */
    private fun shutDown() {
        events.close()
        while (true) {
            val event = events.tryReceive().getOrNull() ?: break
            discard(event)
        }
        end()
        mutableState.value = CameraSessionState.Closed
    }

    /**
     * One call to [open], and the callback the platform reports it to. Its fields after
     * [cameraId] and [result] are the loop's alone.
     */
    private inner class Attempt(
        /** The camera asked for. */
        val cameraId: CameraId,
        /** The format asked for, and then the one it opened in. */
        var format: CameraFormat?,
    ) : CameraCallback {
        /** Answers [open]'s caller, once. */
        val result = CompletableDeferred<CameraSessionState>()
        /** The camera asked for, once it's found. */
        var camera: CameraInfo? = null
        /** The platform's open while it's under way. */
        var pending: PendingOpen? = null
        /** The platform's camera, once it has opened. */
        var opened: OpenedCamera? = null
        /** What the camera can do, as the platform last said. */
        var capabilities: CameraCapabilities? = null
        /** Why the system has stopped the camera, while it has. */
        var interruption: InterruptionReason? = null

        override fun onOpened(
            camera: OpenedCamera,
            format: CameraFormat,
            capabilities: CameraCapabilities,
        ) = deliver(Event.Opened(this, camera, format, capabilities))

        override fun onCapabilitiesChanged(capabilities: CameraCapabilities) =
            deliver(Event.CapabilitiesChanged(this, capabilities))

        override fun onInterrupted(reason: InterruptionReason) =
            deliver(Event.Interrupted(this, reason))

        override fun onInterruptionEnded() = deliver(Event.InterruptionEnded(this))

        override fun onFailed(failure: CameraFailure) = deliver(Event.Failed(this, failure))
    }

    /**
     * What the loop takes. Each event from the platform carries the [Attempt] it's for, which is
     * how the loop tells a late one.
     */
    private sealed interface Event {
        /** The app asks for [attempt]. */
        class Open(val attempt: Attempt) : Event

        /** [open]'s caller for [attempt] was cancelled. */
        class GiveUp(val attempt: Attempt) : Event

        /** The app closes the camera. */
        data object Close : Event

        /** The platform opened [attempt]'s [camera] in [format], able to do [capabilities]. */
        class Opened(
            val attempt: Attempt,
            val camera: OpenedCamera,
            val format: CameraFormat,
            val capabilities: CameraCapabilities,
        ) : Event

        /** [attempt]'s camera can now do [capabilities]. */
        class CapabilitiesChanged(val attempt: Attempt, val capabilities: CameraCapabilities) : Event

        /** The system stopped [attempt]'s camera for [reason]. */
        class Interrupted(val attempt: Attempt, val reason: InterruptionReason) : Event

        /** The system gave [attempt]'s camera back. */
        class InterruptionEnded(val attempt: Attempt) : Event

        /** [attempt] failed with [failure]. */
        class Failed(val attempt: Attempt, val failure: CameraFailure) : Event

        /** The system's list of cameras changed. */
        data object CamerasChanged : Event

        /** Where [permission] stands changed. */
        class PermissionChanged(val permission: Permission) : Event
    }
}
