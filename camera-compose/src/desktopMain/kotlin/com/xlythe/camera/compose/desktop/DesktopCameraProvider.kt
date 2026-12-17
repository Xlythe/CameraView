package com.xlythe.camera.compose.desktop

import com.xlythe.camera.compose.CameraBackground
import com.xlythe.camera.compose.CameraCallback
import com.xlythe.camera.compose.CameraCapabilities
import com.xlythe.camera.compose.CameraControl
import com.xlythe.camera.compose.NoControls
import com.xlythe.camera.compose.CameraCapture
import com.xlythe.camera.compose.CameraFailure
import com.xlythe.camera.compose.CameraFormat
import com.xlythe.camera.compose.DynamicRange
import com.xlythe.camera.compose.CameraInfo
import com.xlythe.camera.compose.CameraOverlay
import com.xlythe.camera.compose.CameraPreview
import com.xlythe.camera.compose.CameraProvider
import com.xlythe.camera.compose.Capability
import com.xlythe.camera.compose.FrameSource
import com.xlythe.camera.compose.InterruptionReason
import com.xlythe.camera.compose.Look
import com.xlythe.camera.compose.MatteEngine
import com.xlythe.camera.compose.MediaLibrary
import com.xlythe.camera.compose.MicrophoneSource
import com.xlythe.camera.compose.OpenedCamera
import com.xlythe.camera.compose.PendingOpen
import com.xlythe.camera.compose.Permission
import com.xlythe.camera.compose.PermissionStatus
import com.xlythe.camera.compose.PictureFormat
import com.xlythe.camera.compose.RecordingInset
import com.xlythe.camera.compose.Stabilization
import com.xlythe.camera.compose.frameRateCapabilities
import com.xlythe.camera.compose.PictureProcessing
import com.xlythe.camera.compose.processedPhotoModes
import com.xlythe.camera.compose.media.PreparedBackground
import com.xlythe.camera.compose.media.PreparedOverlay
import com.xlythe.camera.compose.mirrorsPreview
import com.xlythe.camera.compose.platformMatteAvailability
import com.xlythe.camera.compose.platformMatteEngine
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.getAndUpdate
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.ScheduledThreadPoolExecutor
import java.util.concurrent.TimeUnit

/**
 * The desktop's cameras, through GStreamer: [devices] lists them as the OS's device monitor sees
 * them, [streams] runs each open camera's pipeline into a [DesktopPreview], and [system] says
 * where the permissions stand and which way each camera faces.
 *
 * Opens, closes and everything a running stream reports go through one thread, in order, so an
 * open after a close finds the camera released, and a late report finds its open already gone.
 */
internal class DesktopCameraProvider(
    /** What the OS says outside GStreamer. */
    private val system: DesktopSystem,
    /** The video sources the OS lists. */
    internal val devices: DeviceSource,
    /** Starts each open camera's stream. */
    private val streams: StreamFactory,
    /** How often the permissions are read again, since no OS says when they change. */
    private val permissionPollMillis: Long = PERMISSION_POLL_MILLIS,
    /** How long an interrupted camera waits before trying to stream again. */
    private val retryMillis: Long = RETRY_MILLIS,
    /**
     * A camera's V4L2 controls through one of its device records, or null where it has none:
     * the device node on Linux, and nothing on other OSes, whose sources expose no controls.
     */
    private val v4l2Controls: (DeviceRecord) -> V4l2Controls? = ::v4l2ControlsOf,
    /** The Pictures and Videos folders, for [com.xlythe.camera.compose.MediaDestination.Library]. */
    override val library: MediaLibrary? = null,
    /**
     * Makes an open camera's pictures and recordings from what it shows, or null where nothing
     * captures, so every capture is [Capability.NotImplemented].
     */
    private val captures: ((DesktopPreview) -> DesktopCameraCapture)? = null,
    /** The microphone sound is streamed from, or null for none. */
    override val microphone: MicrophoneSource? = null,
    /** Makes the segmenter that finds the people for a background, or null where there's none. */
    private val mattes: () -> MatteEngine? = ::platformMatteEngine,
    /** Whether [mattes] has a segmenter to give, as [com.xlythe.camera.compose.PersonSegmenter.availability] says. */
    private val matteAvailability: () -> Capability<Unit> = ::platformMatteAvailability,
) : CameraProvider, AutoCloseable {
    /** Follows the devices and the permissions. */
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)

    /** The one thread that opens, closes and hears from streams. */
    private val worker = ScheduledThreadPoolExecutor(1) {
        Thread(it, "camera-provider").apply { isDaemon = true }
    }.apply {
        // A retry still waiting when the provider closes has nothing left to retry.
        executeExistingDelayedTasksAfterShutdownPolicy = false
    }

    /** The cameras as [devices] lists them now, with how to open each. */
    @Volatile
    private var selection: List<DesktopCamera> = select(devices.records.value)

    /** Written as [devices] changes. */
    private val mutableCameras = MutableStateFlow(selection.map { it.info })

    override val cameras: StateFlow<List<CameraInfo>> = mutableCameras.asStateFlow()

    /** Whether [close] has run. Guarded by this provider. */
    private var closed = false

    /** The opens that have a stream or are starting one. [worker]'s. */
    private val live = mutableSetOf<Open>()

    /** The look every stream grades its frames with, or null for none. [worker]'s. */
    private var look: Look? = null

    /** The overlays every stream draws over its frames, bottom first. [worker]'s. */
    private var overlays: List<PreparedOverlay> = emptyList()

    /** The inset the session last asked for, or null for none. On [worker]. */
    private var inset: RecordingInset? = null

    /** The open of the inset's camera, while one streams. On [worker]. */
    private var insetOpen: Open? = null

    /** The inset's pictures, as the open camera draws them. On [worker]. */
    private var insetPictures: InsetPictures? = null

    /** The background every stream draws behind the people, or null for none. [worker]'s. */
    private var background: PreparedBackground? = null

    /** Where each permission stands, as last read. */
    private val permissions: Map<Permission, MutableStateFlow<PermissionStatus>> =
        Permission.entries.associateWith { MutableStateFlow(system.permission(it)) }

    /** Reads the permissions again as soon as the OS says one changed, until [close]. */
    private val permissionWatch: AutoCloseable = system.watchPermissions { refreshPermissions() }

    init {
        scope.launch {
            devices.records.collect { records ->
                selection = select(records)
                mutableCameras.value = selection.map { it.info }
            }
        }
        scope.launch {
            while (isActive) {
                delay(permissionPollMillis)
                refreshPermissions()
            }
        }
    }

    override fun permissionStatus(permission: Permission): StateFlow<PermissionStatus> {
        update(permission, system.permission(permission))
        return permissions.getValue(permission).asStateFlow()
    }

    override fun open(camera: CameraInfo, format: CameraFormat?, callback: CameraCallback): PendingOpen {
        val open = Open(camera, format, callback)
        if (!post { open.step { start(open) } }) callback.onFailed(CameraFailure.NotFound)
        return open
    }

    /**
     * Shows the OS's prompt for [permission], where it has one an app can show, and once it's
     * answered, reads the permissions again and lists the devices the answer opened up, as the
     * portal's cameras in a Linux sandbox.
     */
    suspend fun request(permission: Permission) {
        system.request(permission)
        refreshPermissions()
        withContext(Dispatchers.IO) { devices.refresh() }
    }

    override fun setLook(look: Look?) {
        post {
            this.look = look
            for (open in live) if (open !== insetOpen) open.desktopPreview?.look = look
        }
    }

    override fun setRecordingInset(inset: RecordingInset?): Boolean {
        post {
            this.inset = inset
            drawInset()
        }
        // Each camera streams on its own, so the open one goes on as it is.
        return false
    }

    /**
     * Opens the inset's camera beside the open one, and has the open one draw it, where the open
     * camera lists it; and otherwise lets the second camera go. On [worker].
     */
    private fun drawInset() {
        val main = live.firstOrNull { it !== insetOpen && it.reported && it.desktopPreview != null }
        val wanted = inset
        // What the open camera lists: every other camera the desktop has.
        val camera = wanted?.let { asked -> selection.firstOrNull { it.info.id == asked.camera }?.info }
        if (main == null || wanted == null || camera == null || camera.id == main.camera.id) {
            stopInset()
            return
        }
        val second = insetOpen?.takeIf { it.camera.id == camera.id && !it.done }
        if (second == null) {
            stopInset()
            insetOpen = open(camera, null, InsetCallback) as Open
            return
        }
        val preview = second.desktopPreview ?: return
        // The inset shows the second camera as it is: no look, overlays or background.
        preview.look = null
        preview.overlays = emptyList()
        preview.background = null
        val pictures = insetPictures?.takeIf { it.bounds == wanted.bounds }
            ?: InsetPictures(wanted.bounds, preview.mirrored)
        insetPictures = pictures
        preview.insetOf = pictures
        main.desktopPreview?.inset = pictures
    }

    /** Takes the inset off every open camera and lets its camera go. On [worker]. */
    private fun stopInset() {
        for (open in live) open.desktopPreview?.inset = null
        insetPictures = null
        val second = insetOpen ?: return
        insetOpen = null
        second.desktopPreview?.insetOf = null
        second.close()
    }

    /** Hears the inset's camera, which no session sees: it opening has the inset drawn. */
    private val InsetCallback = object : CameraCallback {
        override fun onOpened(opened: OpenedCamera, format: CameraFormat, capabilities: CameraCapabilities) {
            post { drawInset() }
        }

        override fun onFailed(failure: CameraFailure) {
            post { if (insetOpen?.done != false) insetOpen = null }
        }

        override fun onInterrupted(reason: InterruptionReason) {}

        override fun onInterruptionEnded() {}

        override fun onCapabilitiesChanged(capabilities: CameraCapabilities) {}
    }

    override fun setBackground(background: CameraBackground?) {
        // Its picture read and its look baked now, as the session's API says.
        val prepared = background?.let(::PreparedBackground)
        post {
            this.background = prepared
            for (open in live) if (open !== insetOpen) open.desktopPreview?.background = prepared
        }
    }

    override fun setOverlays(overlays: List<CameraOverlay>) {
        // Their pictures read now, as the session's API says.
        val prepared = overlays.map(::PreparedOverlay)
        post {
            this.overlays = prepared
            for (open in live) if (open !== insetOpen) open.desktopPreview?.overlays = prepared
        }
    }

    /** Stops every camera and stops following the devices and permissions, for good. */
    override fun close() {
        synchronized(this) {
            if (closed) return
            closed = true
        }
        permissionWatch.close()
        scope.cancel()
        worker.submit {
            for (open in live.toList()) {
                open.done = true
                open.stop()
            }
        }.get()
        worker.shutdown()
        worker.awaitTermination(STOP_TIMEOUT_SECONDS, TimeUnit.SECONDS)
        devices.close()
    }

    /** Runs [action] on [worker], unless the provider has closed; says whether it will. */
    private fun post(action: () -> Unit): Boolean = try {
        worker.execute(action)
        true
    } catch (e: RejectedExecutionException) {
        false
    }

    /** Opens [open]'s camera, or says why it can't. On [worker]. */
    private fun start(open: Open) {
        if (open.done) return
        live += open
        refreshPermissions()
        val permission = permissions.getValue(Permission.CAMERA).value
        if (permission != PermissionStatus.GRANTED) {
            open.fail(CameraFailure.PermissionDenied(permission))
            return
        }
        // Where the provider only lists devices when asked, this also renews the index it opens by.
        devices.refresh()
        val camera = select(devices.records.value).firstOrNull { it.info.id == open.camera.id }
        if (camera == null) {
            open.fail(CameraFailure.NotFound)
            return
        }
        val format = open.format ?: camera.formats.default()
        val choice = format?.let { camera.formats.streamCaps(it) }
        if (format == null || choice == null) {
            open.fail(CameraFailure.UnsupportedFormat)
            return
        }
        val preview = DesktopPreview(mirrorsPreview(camera.info.facing)).also {
            it.look = look
            it.overlays = overlays
            it.background = background
            it.mattes = mattes
        }
        open.capturing = captures?.invoke(preview)?.also { preview.captures = it.hub }
        open.desktopPreview = preview
        open.choice = choice
        open.sources = camera.sources
        when (val started = stream(open)) {
            null -> if (!open.done) {
                val controls = open.sources.firstNotNullOfOrNull(v4l2Controls)
                open.v4l2 = controls
                val v4l2 = controls?.let { V4l2CameraControl(it).apply { reset() } }
                // Motion photos are the capture's, which every camera that captures has.
                open.cameraControl = open.capturing?.let { DesktopCameraControl(v4l2 ?: NoControls, it) } ?: v4l2
                open.capturing?.exposureSteps = v4l2?.let { it::exposureSteps }
                open.reported = true
                val capabilities = capabilities(open.capturing, format, open.camera)
                open.callback.onOpened(
                    open, format,
                    controls?.let(capabilities::withV4l2Controls)
                        ?: if (open.sources.any(::isMacCameraWithoutUsb)) {
                            capabilities.withoutManualControls()
                        } else {
                            capabilities
                        })
                if (open !== insetOpen) drawInset()
            }
            else -> open.fail(started)
        }
    }

    /**
     * Starts [open]'s stream through the first of its sources that streams, and returns null,
     * or the failure that stopped it. A source that can't stream the camera for a reason of its
     * own, rather than the camera's, hands over to the next, as Media Foundation to kernel
     * streaming on Windows. On [worker].
     */
    private fun stream(open: Open): CameraFailure? {
        val preview = open.desktopPreview ?: return CameraFailure.NotFound
        val choice = open.choice ?: return CameraFailure.UnsupportedFormat
        var failure: CameraFailure = CameraFailure.NotFound
        for ((index, source) in open.sources.withIndex()) {
            val events = Events(open)
            when (val started = streams.start(source, choice, preview, events) { open.done }) {
                is StreamStart.Streaming -> {
                    open.stream = started.stream
                    open.events = events
                    return null
                }
                StreamStart.Cancelled -> return null
                is StreamStart.Failed -> {
                    failure = StreamFailures.of(
                        started.error, permissions.getValue(Permission.CAMERA).value)
                    val last = index == open.sources.lastIndex
                    if (last || !StreamFailures.isTheSources(started.error, failure)) return failure
                }
            }
        }
        return failure
    }

    /**
     * What a desktop camera can do: what [capture] takes, where there's one, panoramas included.
     * A desktop camera has no flash. Controls are a V4L2 camera's own, added where it has them, and not implemented on
     * other OSes.
     */
    private fun capabilities(
        capture: DesktopCameraCapture?,
        format: CameraFormat,
        camera: CameraInfo,
    ): CameraCapabilities {
        val captures = if (capture == null) Capability.NotImplemented else Capability.Supported(Unit)
        // The recorder stamps the stream's frames at a steady rate, leaving out those that come
        // too soon, or spreads them out for slow motion, so the rates are those up to the open
        // format's fastest.
        val (steady, slowMotion) = frameRateCapabilities(
            format.frameRates, camera.formats.flatMap { it.frameRates }, dropsFrames = true)
        return CameraCapabilities(
            photo = captures,
            video = captures,
            audio = when {
                capture == null -> Capability.NotImplemented
                capture.hasMicrophone -> Capability.Supported(Unit)
                else -> Capability.Unsupported
            },
            snapshot = captures,
            pause = captures,
            burst = captures,
            flash = if (capture == null) Capability.NotImplemented else Capability.Unsupported,
            zoomRatio = Capability.NotImplemented,
            exposureCompensation = Capability.NotImplemented,
            photoModes = processedPhotoModes(captures, captures),
            // Graded on the CPU, which every desktop has.
            look = Capability.Supported(Unit),
            // Drawn on the CPU too, with the look.
            overlays = Capability.Supported(Unit),
            // Drawn on the CPU behind the people the desktop's segmenter finds, where the app
            // has it.
            background = matteAvailability(),
            pictureFormats = capture?.pictureFormats()
                ?: PictureFormat.entries.associateWith { Capability.NotImplemented },
            // A clip is recorded as a recording is.
            motionPhoto = captures,
            // Stitched from the stream's frames, which a webcam turned on its stand pans.
            panorama = captures,
            // UVC defines no stabilization, and no desktop camera API offers any.
            stabilization = Stabilization.entries.associateWith {
                if (capture == null) Capability.NotImplemented else Capability.Unsupported
            },
            // UVC webcams and the camera APIs over them stream 8-bit SDR alone.
            dynamicRanges = DynamicRange.entries.associateWith {
                when {
                    capture == null -> Capability.NotImplemented
                    it == DynamicRange.SDR -> Capability.Supported(Unit)
                    else -> Capability.Unsupported
                }
            },
            videoFrameRates = if (capture == null) Capability.NotImplemented else steady,
            slowMotionFrameRates = if (capture == null) Capability.NotImplemented else slowMotion,
            // No desktop has an AR runtime to follow a camera through the room.
            ar = Capability.Unsupported,
            arDepth = Capability.Unsupported,
            // Every other camera the desktop has, each streaming on its own.
            recordingInset = selection.map { it.info.id }.filter { it != camera.id }
                .let { if (it.isEmpty()) Capability.Unsupported else Capability.Supported(it) },
        )
    }

    /** Takes what a running stream reports, on [worker]. */
    private fun streamFailed(open: Open, events: Events, error: StreamError?) {
        if (open.done || open.events !== events) return
        open.stream?.close()
        open.stream = null
        open.events = null
        val failure = when {
            error == null -> CameraFailure.Disconnected
            else -> StreamFailures.of(error, permissions.getValue(Permission.CAMERA).value)
        }
        val listed = selection.any { it.info.id == open.camera.id }
        if (failure == CameraFailure.InUse && listed && open.reported) {
            // Taken by another app; it streams again once that app lets go.
            if (open.interruption == null) {
                open.interruption = InterruptionReason.IN_USE_BY_ANOTHER_APP
                open.callback.onInterrupted(InterruptionReason.IN_USE_BY_ANOTHER_APP)
            }
            retry(open)
        } else {
            open.fail(if (!listed) CameraFailure.Disconnected else failure)
        }
    }

    /** Tries [open]'s stream again in a while, until it streams or the open is given up. */
    private fun retry(open: Open) {
        val again = Runnable {
            open.step {
                if (open.done) return@step
                when (val failure = stream(open)) {
                    null -> if (!open.done && open.interruption != null) {
                        open.interruption = null
                        open.callback.onInterruptionEnded()
                    }
                    CameraFailure.InUse -> retry(open)
                    else -> open.fail(failure)
                }
            }
        }
        try {
            worker.schedule(again, retryMillis, TimeUnit.MILLISECONDS)
        } catch (e: RejectedExecutionException) {
            // The provider has closed, and stopped the camera with it.
        }
    }

    /** Reads every permission again. */
    private fun refreshPermissions() {
        for (permission in permissions.keys) update(permission, system.permission(permission))
    }

    /**
     * Notes that [permission] stands at [status] now. Where the camera's was granted and isn't
     * any more, every camera open stops, as the user has taken it back.
     */
    private fun update(permission: Permission, status: PermissionStatus) {
        val before = permissions.getValue(permission).getAndUpdate { status }
        if (permission == Permission.CAMERA && before == PermissionStatus.GRANTED &&
            status != PermissionStatus.GRANTED
        ) {
            post { withdraw() }
        }
    }

    /**
     * Stops every camera open, each failing with the camera's permission as it stands, unless it
     * was granted again meanwhile. On [worker].
     */
    private fun withdraw() {
        val status = permissions.getValue(Permission.CAMERA).value
        if (status == PermissionStatus.GRANTED) return
        for (open in live.toList()) open.fail(CameraFailure.PermissionDenied(status))
    }

    /** The cameras [records] describe. */
    private fun select(records: List<DeviceRecord>): List<DesktopCamera> =
        CameraSelection.select(system.os, system.sandboxed, records)

    /** What a running stream reports for [open], handed to [worker]. */
    private inner class Events(
        /** The open it reports for. */
        private val open: Open,
    ) : StreamEvents {
        override fun onFailed(error: StreamError) {
            post { open.step { streamFailed(open, this, error) } }
        }

        override fun onEnded() {
            post { open.step { streamFailed(open, this, null) } }
        }
    }

    /**
     * One open the session asked for, and once its camera streams, the camera the session
     * closes. Its fields are [worker]'s, except [done], which any thread may set.
     */
    private inner class Open(
        /** The camera asked for. */
        val camera: CameraInfo,
        /** The format asked for, or null for the camera's default. */
        val format: CameraFormat?,
        /** Where what happens is told. */
        val callback: CameraCallback,
    ) : PendingOpen, OpenedCamera {
        /** Whether the open is over: given up, closed or failed. */
        @Volatile
        var done = false

        /** Whether the session has been told it opened. */
        var reported = false

        /** What it streams, once its format is known. Written on [worker], read anywhere. */
        @Volatile
        var desktopPreview: DesktopPreview? = null

        /** The caps its source is asked for. */
        var choice: StreamChoice? = null

        /** The device records to stream it through, best first. */
        var sources: List<DeviceRecord> = emptyList()

        /** The running stream. */
        var stream: CameraStream? = null

        /** Who hears from [stream], so a report from a stream since replaced is ignored. */
        var events: Events? = null

        /** Why it's stopped, while it is. */
        var interruption: InterruptionReason? = null

        /** The camera's V4L2 controls, from when it opens until it stops. */
        var v4l2: V4l2Controls? = null

        /** Its controls, from when it opens. Written on [worker], read by the session. */
        @Volatile
        override var cameraControl: CameraControl? = null

        override val preview: CameraPreview?
            get() = desktopPreview

        /** Its pictures and recordings, made with its preview. Written on [worker]. */
        @Volatile
        var capturing: DesktopCameraCapture? = null

        override val capture: CameraCapture?
            get() = capturing

        override val pictureProcessing: PictureProcessing?
            get() = capturing?.processing

        override val frames: FrameSource?
            get() = desktopPreview?.analysis

        override fun cancel() = release()

        override fun close() = release()

        /** Ends the open with [failure], which it hears even where stopping throws. On [worker]. */
        fun fail(failure: CameraFailure) {
            if (done) return
            done = true
            runCatching { stop() }
            callback.onFailed(failure)
        }

        /**
         * Runs [action], a step of this open on [worker], and ends the open with a system error
         * where it throws. The worker keeps what a task throws in the task's future, which nothing
         * reads, so the open would otherwise never hear back.
         */
        inline fun step(action: () -> Unit) {
            try {
                action()
            } catch (_: Throwable) {
                fail(CameraFailure.SystemError(0))
            }
        }

        /** Lets the camera go, from any thread. */
        private fun release() {
            done = true
            post { stop() }
        }

        /** Stops the stream and the preview. On [worker]. */
        fun stop() {
            live -= this
            // The inset goes with the camera it's drawn on.
            if (this !== insetOpen && insetOpen != null) drawInset()
            // A recording under way ends as a stop ends it, with what it has.
            capturing?.close()
            stream?.close()
            stream = null
            events = null
            desktopPreview?.close()
            (v4l2 as? AutoCloseable)?.close()
            v4l2 = null
        }
    }

    private companion object {
        /** How often the permissions are read again. */
        const val PERMISSION_POLL_MILLIS = 2_000L

        /** How long an interrupted camera waits before trying again. */
        const val RETRY_MILLIS = 2_000L

        /** How long [close] waits for the worker to finish. */
        const val STOP_TIMEOUT_SECONDS = 15L
    }
}
