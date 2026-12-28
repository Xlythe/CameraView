@file:OptIn(ExperimentalForeignApi::class)

package com.xlythe.camera.compose

import kotlin.concurrent.Volatile
import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.suspendCancellableCoroutine
import platform.AVFoundation.AVErrorMediaServicesWereReset
import platform.Foundation.NSRecursiveLock

/**
 * AVFoundation's cameras, behind the shared provider. It lists the cameras AVFoundation discovers,
 * reads the camera and microphone authorization, and runs each open camera in a capture session
 * of its own, which it configures, starts, stops and listens to on one serial [queue], as
 * AVFoundation asks: starting a session blocks until it runs.
 *
 * The system interrupts a running session and gives it back by itself, in the background
 * included, so an interruption is passed on as one and nothing here stops or restarts a session
 * for it. The one restart is AVFoundation's own advice: a session that ran is started again once
 * after the media services reset.
 *
 * An app asks for camera access itself, with AVCaptureDevice.requestAccess. The system's prompt
 * takes the app out of the active state and back, and the authorization is read again then, as it
 * is on every look, so the session sees the answer.
 */
internal class IosCameraProvider(
    /** AVFoundation, or a test's stand-in for it. */
    private val system: CaptureSystem,
    /** Where every session is configured, started and stopped, one step at a time. */
    private val queue: SerialQueue,
    /** The main thread, where previews are shown. */
    private val main: SerialQueue,
    /** Photos, where pictures and videos go for [MediaDestination.Library]. */
    override val library: MediaLibrary? = PhotosLibrary(),
    /** The microphone sound is streamed from. */
    override val microphone: MicrophoneSource? = IosMicrophone(),
    /**
     * Makes an open camera's pictures and recordings from its session and what its viewfinder
     * shows: AVFoundation's outputs, or a test's stand-ins.
     */
    private val newCapture: (CaptureControl, () -> CaptureView) -> IosCameraCapture =
        { control, view ->
            IosCameraCapture(
                control.photos,
                control::recordingOutputs,
                view,
                control.hasMicrophone,
                deviceLocation = CoreLocationSource(main),
                fieldOfView = control::fieldOfView,
            )
        },
    /**
     * The interface's orientation, which frames for analysis are turned to: UIKit's, or a test's
     * where there's no app to read it from.
     */
    private val interfaceOrientation: InterfaceOrientation = UiInterfaceOrientation,
    /** Makes the segmenter that finds the people for a background, or null where there's none. */
    private val mattes: () -> MatteEngine? = ::platformMatteEngine,
    /** Whether [mattes] has a segmenter to give, as [PersonSegmenter.availability] says. */
    private val matteAvailability: () -> Capability<Unit> = ::platformMatteAvailability,
    /** ARKit's world tracking, which AR runs on, or a test's stand-in. */
    private val world: WorldTracking = ArKitWorld,
) : CameraProvider {
    /** The cameras as last listed, by identifier, for an open to find its device. */
    @Volatile
    private var listed: Map<CameraId, IosCamera> = emptyMap()

    /** Written only from [refreshCameras]. */
    private val mutableCameras = MutableStateFlow<List<CameraInfo>>(emptyList())

    override val cameras: StateFlow<List<CameraInfo>> = mutableCameras.asStateFlow()

    /** Where each permission stands, as last read. */
    private val permissions: Map<Permission, MutableStateFlow<PermissionStatus>> =
        Permission.entries.associateWith { MutableStateFlow(readPermission(it)) }

    /** Follows the system's cameras and the app, from [watch] until [unwatch]. */
    private var watching: AutoCloseable? = null

    /** Guards [look], [overlays], [background], and [inset]. Recursive so inline test queues don't self-deadlock. */
    private val effectsLock = NSRecursiveLock()

    /** The look every camera draws, or null for none. */
    private var look: Look? = null

    /** The overlays every camera draws, bottom first. */
    private var overlays: List<CameraOverlay> = emptyList()

    /** The background every camera draws behind the people, as Core Image draws it, or null. */
    private var background: CoreImageBackground? = null

    /** What every camera draws, the look and overlays as Core Image draws them. The queue's. */
    private var effects: CoreImageEffects? = null

    /** The opens whose cameras are configured and not yet released. The queue's. */
    private val live = mutableSetOf<Open>()

    /** The inset the session last asked for, or null for none. Guarded by [effectsLock]. */
    private var inset: RecordingInset? = null

    /** The look and overlays as Core Image draws them, before any inset. The queue's. */
    private var baseEffects: CoreImageEffects? = null

    /** The inset's camera's latest frame, while an open camera streams it. Read on its queue. */
    @Volatile
    private var insetPictures: IosInsetPictures? = null

    /** Keeps the interface's orientation read while an inset's drawn. The queue's. */
    private var insetTurns: AutoCloseable? = null

    /** The camera that opened last, whose session [setRecordingInset] asks about. */
    @Volatile
    private var newest: Open? = null

    init {
        refreshCameras()
    }

    /** Starts following cameras as they come and go, and the app as it becomes active. */
    fun watch() {
        if (watching != null) return
        watching = system.watch(object : SystemListener {
            override fun onDevicesChanged(gone: String?) = queue.async { refreshCameras(gone) }

            override fun onActive() = refreshPermissions()
        })
        // Anything that changed while nothing was following.
        queue.async { refreshCameras() }
        refreshPermissions()
    }

    /** Stops following them. Open cameras stay open until the session closes them. */
    fun unwatch() {
        watching?.close()
        watching = null
    }

    override fun permissionStatus(permission: Permission): StateFlow<PermissionStatus> {
        // Read again on every look, which costs nothing, so an open never acts on an old answer.
        val status = permissions.getValue(permission)
        status.value = readPermission(permission)
        return status.asStateFlow()
    }

    override fun open(
        camera: CameraInfo,
        format: CameraFormat?,
        callback: CameraCallback,
    ): PendingOpen {
        val open = Open(callback)
        queue.async { open.step { open.start(camera.id, format) } }
        return open
    }

    override fun setLook(look: Look?) = redraw { this.look = look }

    override fun setOverlays(overlays: List<CameraOverlay>) = redraw { this.overlays = overlays }

    override fun setBackground(background: CameraBackground?) = redraw {
        if (background != this.background?.background) {
            // The segmenter of the background before goes with it, a frame under way or not.
            this.background?.mattes?.close()
            this.background = background?.let { CoreImageBackground(it, FrameMattes(mattes), mattes) }
        }
    }

    /**
     * Has every camera draw the look and overlays as [change] leaves them. They're read into Core
     * Image here, off the queue, which opens cameras; none where Core Image can't draw, whose
     * cameras say they draw neither, so no frames are taken for them. Calls from two threads at
     * once reach the queue in the order they read the effects.
     */
    private fun redraw(change: () -> Unit) {
        effectsLock.lock()
        try {
            change()
            val drawn = if (CoreImageEffects.available) CoreImageEffects.of(look, overlays, background) else null
            queue.async {
                baseEffects = drawn
                drawInset()
            }
        } finally {
            effectsLock.unlock()
        }
    }

    override fun setRecordingInset(inset: RecordingInset?): Boolean {
        effectsLock.lock()
        try {
            this.inset = inset
        } finally {
            effectsLock.unlock()
        }
        queue.async { drawInset() }
        // A second camera streams only in a session made for both, so one made without it
        // opens again.
        val open = newest ?: return false
        val wanted = inset?.camera?.let { listed[it]?.device?.uniqueId } ?: return false
        return wanted != open.sessionInset && wanted in open.partners
    }

    /** The unique id of the inset's camera, or null for none. */
    private fun insetDevice(): String? {
        effectsLock.lock()
        try {
            return inset?.camera?.let { listed[it]?.device?.uniqueId }
        } finally {
            effectsLock.unlock()
        }
    }

    /**
     * Has the camera whose session streams the inset's camera draw it, between the look and the
     * overlays, and every camera draw the effects. On the queue.
     */
    private fun drawInset() {
        effectsLock.lock()
        val wanted = try {
            inset
        } finally {
            effectsLock.unlock()
        }
        val device = insetDevice()
        val streaming = live.firstOrNull { device != null && it.sessionInset == device }
        val pictures = if (wanted != null && streaming != null) {
            insetPictures?.takeIf { it.bounds == wanted.bounds } ?: IosInsetPictures(
                wanted.bounds, listed[wanted.camera]?.device?.position == DevicePosition.FRONT,
                interfaceOrientation)
        } else {
            null
        }
        // The interface's turns followed while an inset's drawn, which turns it upright.
        if (pictures != null && insetTurns == null) insetTurns = interfaceOrientation.follow()
        if (pictures == null) {
            insetTurns?.close()
            insetTurns = null
        }
        insetPictures = pictures
        for (open in live) open.streamInset(open === streaming)
        effects = if (pictures == null) baseEffects else (baseEffects ?: CoreImageEffects.none()).withInset(pictures)
        for (open in live) open.draw(effects)
    }

    /** Lists the cameras again, leaving out [gone], which the system says has just gone. */
    private fun refreshCameras(gone: String? = null) {
        val cameras = camerasOf(system.devices().filter { it.uniqueId != gone })
        listed = cameras.associateBy { it.info.id }
        mutableCameras.value = cameras.map { it.info }
    }

    /** Reads every permission again. */
    private fun refreshPermissions() {
        for ((permission, status) in permissions) status.value = readPermission(permission)
    }

    private fun readPermission(permission: Permission): PermissionStatus =
        permissionStatusOf(system.authorizationStatus(permission))

    /** Where an [Open] has got to. */
    private enum class Stage {
        /** Being configured and started, which happens in one go on the queue. */
        STARTING,

        /**
         * Started, but neither running nor interrupted: AVFoundation says why with a runtime
         * error, or runs it after an interruption, and the open waits for which.
         */
        WAITING,

        /** Reported as open. */
        OPEN,

        /** Failed, given up or closed, with its session released. */
        ENDED,
    }

    /**
     * One open, from the session's request to its release: its pending open, then its open
     * camera, and the listener for its session's events. Every field but [givenUp] is the
     * queue's alone.
     */
    private inner class Open(
        /** Where it reports. */
        private val callback: CameraCallback,
    ) : PendingOpen, OpenedCamera, SessionEvents {
        /**
         * Whether the session has given up on the open or closed the camera, which an open
         * still under way checks between its slow steps. Set from any thread.
         */
        @Volatile
        private var givenUp = false

        /** Where the open has got to. */
        private var stage = Stage.STARTING

        /** The capture session, once there's one, until it's released. */
        private var control: CaptureControl? = null

        /** Whether the last start ran, or was interrupted at once, which a restart depends on. */
        private var lastStartRan = false

        /** The format the camera opened in, to report once it runs. */
        private var format: CameraFormat? = null

        /** What it can do there, to report once it runs. */
        private var capabilities: CameraCapabilities? = null

        /**
         * The camera's controls, from once the session is configured. Set on the queue, before
         * the open is reported, and read by the shared session.
         */
        @Volatile
        override var cameraControl: CameraControl? = null
            private set

        /** What it streams to a viewfinder, from once it's configured. Read from any thread. */
        @Volatile
        private var viewfinderFrames: IosCameraPreview? = null

        /**
         * Its frames, from once it's configured. AVFoundation opens a camera without a viewfinder,
         * so they come with the opened camera. The session also asks as the open starts, before
         * the queue has usually configured anything, and finds nothing or the same frames early.
         */
        override val preview: CameraPreview?
            get() = viewfinderFrames

        /** Whether the camera faces the user, once [start] has found it. */
        private var front = false

        /** The camera's device, once [start] has found it. On the queue. */
        private var device: CaptureDevice? = null

        /** Its frames for analysis, through its session. */
        private val frameSource =
            IosFrames(queue, { control?.frameOutput }, { front }, interfaceOrientation)

        override val frames: FrameSource
            get() = frameSource

        /** Its pictures and recordings, from once it's configured. Read from any thread. */
        @Volatile
        private var captures: IosCameraCapture? = null

        override val capture: CameraCapture?
            get() = captures

        /** How the session processes its photo modes' pictures. */
        private val processing = IosPictureProcessing()

        /**
         * AR on the camera, through ARKit, which takes the camera from the session while it runs.
         * Its capabilities say where it can run.
         */
        override val ar: PlatformAr = IosAr(
            world, queue,
            aspectRatio = { format?.resolution?.let { it.width.toFloat() / it.height } ?: (4f / 3f) },
            pauseCamera = ::pauseForAr,
            resumeCamera = ::resumeAfterAr,
            viewfinder = { viewfinderFrames },
        )

        override val pictureProcessing: PictureProcessing?
            get() = if (captures != null) processing else null

        /** Configures and starts the session for [id] in [requested]. On the queue. */
        fun start(id: CameraId, requested: CameraFormat?) {
            if (givenUp) return
            val camera = listed[id]
            if (camera == null) {
                // The session found it in the list a moment ago, so it has just gone.
                fail(CameraFailure.Disconnected)
                return
            }
            front = camera.device.position == DevicePosition.FRONT
            device = camera.device
            val deviceFormat = if (requested == null) {
                null
            } else {
                deviceFormatFor(camera.device, requested) ?: run {
                    fail(CameraFailure.UnsupportedFormat)
                    return
                }
            }
            partners = system.insetPartners(camera.device.uniqueId)
            // A session made for both cameras where the inset's camera can stream beside this.
            val inset = insetDevice()?.takeIf { it in partners }
            newest = this
            val control = system.newSession(camera.device.uniqueId, deviceFormat, this, inset)
            if (control == null) {
                fail(CameraFailure.Disconnected)
                return
            }
            this.control = control
            when (val configuration = control.configure()) {
                is Configuration.Failed -> {
                    fail(failureOf(configuration.code, ::cameraPermission))
                    return
                }
                is Configuration.Done -> {
                    val opened = cameraFormatOf(camera.device, configuration.format)
                    format = opened
                    val settings = control.settings(camera.mainZoomFactor)
                    cameraControl = IosCameraControl(settings, ::setMotionPhoto).apply { reset() }
                    capabilities = capabilitiesOf(
                        configuration, camera.mainZoomFactor, camera.device.formats)
                        .withControlsOf(settings)
                        .withArOf(camera.info.facing, world)
                        // Drawn by Core Image from the session's frames, which every camera
                        // gives, wherever there's a GPU for it to draw with.
                        .let {
                            val drawn = if (control.effectFrames != null && CoreImageEffects.available) {
                                Capability.Supported(Unit)
                            } else {
                                Capability.Unsupported
                            }
                            val beside = listed.values.filter { camera -> camera.device.uniqueId in partners }
                                .map { camera -> camera.info.id }
                            // Behind the people the platform's segmenter finds, where it can.
                            val behind = if (drawn is Capability.Supported) matteAvailability() else drawn
                            it.copy(
                                look = drawn,
                                overlays = drawn,
                                background = behind,
                                recordingInset = if (beside.isEmpty()) {
                                    Capability.Unsupported
                                } else {
                                    Capability.Supported(beside)
                                },
                            )
                        }
                    sessionInset = inset.takeIf { control.insetFrames != null }
                    val preview = IosCameraPreview(
                        opened.resolution, camera.info.facing, control::previewLayer, main,
                        control.effectFrames, interfaceOrientation)
                    viewfinderFrames = preview
                    captures = newCapture(control) { preview.captureView() }
                        .also { it.exposure = settings }
                    live += this
                    drawInset()
                }
            }
            if (givenUp) return release()
            control.startRunning()
            if (givenUp) return release()
            lastStartRan = control.isRunning || control.isInterrupted
            if (lastStartRan) report() else stage = Stage.WAITING
        }

        /**
         * Makes the camera's pictures motion photos, or stills alone, on the queue, where its
         * photo output reconfigures the session.
         *
         * Where taking them moves the session to the photo preset, the format the camera streams
         * changes, which the preview follows and the session is told of.
         *
         * @throws ControlException where the camera has closed, takes no Live Photos, or can't in
         *   its format or while a recording runs.
         */
        private suspend fun setMotionPhoto(enabled: Boolean) =
            suspendCancellableCoroutine { continuation ->
                queue.async {
                    continuation.resumeWith(runCatching {
                        val capture = captures
                        if (stage == Stage.ENDED || capture == null) {
                            throw ControlException(ControlFailure.CameraClosed)
                        }
                        capture.setMotionPhoto(enabled)
                        formatMoved()
                    })
                }
            }

        /** Reports the format the camera streams in, where the session's preset has changed it. */
        private fun formatMoved() {
            val device = device ?: return
            val now = control?.activeFormat?.let { cameraFormatOf(device, it) } ?: return
            if (now == format) return
            format = now
            viewfinderFrames?.resize(now.resolution)
            callback.onFormatChanged(now)
        }

        /** Stops the camera's session for AR to take the camera; false where it has closed. On the queue. */
        private fun pauseForAr(): Boolean {
            val control = control
            if (stage != Stage.OPEN || givenUp || control == null) return false
            control.stopRunning()
            return true
        }

        /** Starts the camera's session again once AR has let the camera go. On the queue. */
        private fun resumeAfterAr() {
            if (stage != Stage.OPEN || givenUp) return
            step { control?.startRunning() }
        }

        /** Reports the camera open. */
        private fun report() {
            stage = Stage.OPEN
            val opened = capabilities ?: return
            // The photo output knows its flash only once the session runs.
            callback.onOpened(this, format ?: return, withCapture(opened, captures ?: return))
        }

        override fun cancel() = giveUp()

        override fun close() = giveUp()

        /** Lets the camera go, as soon as whatever the queue is doing now is done. */
        private fun giveUp() {
            givenUp = true
            queue.async { step { release() } }
        }

        override fun onInterrupted(reason: Long?) = queue.async {
            step {
                when (stage) {
                    // Interrupted as it started, which is as open as an interrupted camera gets.
                    Stage.WAITING -> {
                        lastStartRan = true
                        report()
                        callback.onInterrupted(interruptionReasonOf(reason))
                    }
                    Stage.OPEN -> callback.onInterrupted(interruptionReasonOf(reason))
                    Stage.STARTING, Stage.ENDED -> Unit
                }
            }
        }

        override fun onInterruptionEnded() = queue.async {
            step { if (stage == Stage.OPEN) callback.onInterruptionEnded() }
        }

        override fun onRuntimeError(code: Long) = queue.async { step { runtimeError(code) } }

        /** Deals with a runtime error. On the queue. */
        private fun runtimeError(code: Long) {
            val control = control
            if (stage == Stage.ENDED || control == null) return
            if (code == AVErrorMediaServicesWereReset && stage == Stage.OPEN && lastStartRan) {
                // AVFoundation's advice: start again once, if the last start ran.
                control.startRunning()
                lastStartRan = control.isRunning || control.isInterrupted
                if (lastStartRan) return
            }
            fail(failureOf(code, ::cameraPermission))
        }

        /** Ends the open with [failure], letting the session go first, even where that throws. */
        private fun fail(failure: CameraFailure) {
            if (stage == Stage.ENDED) return
            runCatching { release() }
            callback.onFailed(failure)
        }

        /**
         * Runs [action], a step of this open on the queue, and ends the open with a system error
         * where it throws, which would otherwise escape the queue's block and end the app.
         */
        inline fun step(action: () -> Unit) {
            try {
                action()
            } catch (_: Throwable) {
                fail(CameraFailure.SystemError(0))
            }
        }

        /**
         * The cameras, by unique id, a session can stream beside this one. Written on the queue
         * as it starts.
         */
        @Volatile
        var partners: List<String> = emptyList()

        /** The unique id of the camera this session streams beside it, or null for none. */
        @Volatile
        var sessionInset: String? = null

        /** Whether the second camera's frames go to the inset now. On the queue. */
        private var insetStreaming = false

        /** Starts or stops handing the second camera's frames to the inset. On the queue. */
        fun streamInset(on: Boolean) {
            val frames = control?.insetFrames ?: return
            if (on == insetStreaming) return
            insetStreaming = on
            if (on) frames.start { pixels -> insetPictures?.offer(pixels) } else frames.stop()
        }

        /** Draws [drawn] in the preview and every capture from now on, or none for null. On the queue. */
        fun draw(drawn: CoreImageEffects?) {
            captures?.effects = drawn
            viewfinderFrames?.setEffects(drawn)
        }

        /** Stops and lets go of the session, once. On the queue. */
        private fun release() {
            stage = Stage.ENDED
            live -= this
            // A recording under way ends as a stop ends it, with what it has, before the camera
            // goes.
            captures?.close()
            if (insetStreaming) control?.insetFrames?.stop()
            insetStreaming = false
            if (newest === this) newest = null
            control?.release()
            control = null
            viewfinderFrames?.release()
        }

        private fun cameraPermission(): PermissionStatus = readPermission(Permission.CAMERA)
    }
}
