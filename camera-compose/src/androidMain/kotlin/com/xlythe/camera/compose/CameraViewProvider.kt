package com.xlythe.camera.compose

import android.Manifest
import android.app.Activity
import android.app.admin.DevicePolicyManager
import android.content.Context
import android.content.ContextWrapper
import android.content.pm.PackageManager
import android.hardware.camera2.CameraAccessException
import android.hardware.camera2.CameraManager
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.view.ViewGroup
import android.widget.FrameLayout
import androidx.annotation.MainThread
import androidx.core.app.ActivityCompat
import androidx.core.content.ContextCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import com.xlythe.camera.compose.CameraViewCapture.Companion.toCameraView
import com.xlythe.view.camera.CameraError
import com.xlythe.view.camera.CameraLens as CameraViewLens
import com.xlythe.view.camera.CameraView
import com.xlythe.view.camera.ar.ArSupport
import com.xlythe.view.camera.gl.SegmentationMask
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * camera-view's cameras, behind the shared provider: one [CameraView], with whichever backend
 * the app chose through CameraView.setDefaultBackend, lists the cameras, opens them and streams
 * the preview, and this reports what it does to the session.
 *
 * camera-view picks one camera for each way a camera faces, and names its cameras that way, so
 * there's a camera here for each facing the device has, named by it. It opens a camera only once
 * its preview has a surface on screen, so an open waits for a [Viewfinder] to show it, and a
 * camera whose viewfinder leaves the screen closes until one shows it again. It runs only while
 * [lifecycle] is started, as camera-view's own composable does.
 *
 * Everything here runs on the main thread, where CameraView must be used; a call from another
 * thread is posted there.
 */
internal class CameraViewProvider(
    /** Where the cameras, the permissions and the view come from. */
    private val context: Context,
    /** The lifecycle the camera runs in: open while started, and closed in the background. */
    private val lifecycle: Lifecycle,
) : CameraProvider {
    /** The main thread's handler, for calls that come from elsewhere. */
    private val main = Handler(Looper.getMainLooper())

    init {
        AppContext.remember(context)
    }

    /** The view that does the work. */
    private val view = BridgedCameraView(context).also { it.events = Events() }

    override val library: MediaLibrary = MediaStoreLibrary(context)

    /** The microphone sound is streamed from. */
    override val microphone: MicrophoneSource = AndroidMicrophone(context)

    /** What [view] streams, for a viewfinder to show. */
    private val preview = ViewPreview(view)

    /**
     * [view]'s frames, for analysis. camera-view's segmenter reads the same frames, so the
     * background waits while analysis or a panorama has them.
     */
    private val frames = CameraViewFrames(context, view, { view.geometry.value?.buffer }) { taken ->
        effects.framesTaken = taken
    }

    /**
     * The session's look and overlays on [view], for every camera it opens. Whether the camera can
     * draw them is read again as it starts drawing, since GL that won't start on a device says so
     * only then.
     */
    private val effects = CameraViewEffects(view) { current?.let { open -> step(open) { report(open) } } }

    /** The inset the session last asked for, or null for none. Main thread. */
    private var inset: RecordingInset? = null

    /**
     * The view that streams the inset's camera, made the first time one is asked for. It sits
     * behind [view], inside it, so it's on screen for its preview to stream, and hidden there.
     */
    private var insetView: BridgedCameraView? = null

    /** Turns the session's looks into camera-view's for [effects]. */
    private val looks = CameraViewLook(effects)

    /**
     * What each camera has said of itself once open, which camera-view can't say of a camera
     * before then: its lenses, and the format it streams.
     */
    private val learned = mutableMapOf<CameraView.LensFacing, Learned>()

    /**
     * The picture formats each camera wrote the last time nothing ruled any out: nothing drawn
     * on its frames and no photo mode on. On the main thread.
     */
    private val undrawnFormats = mutableMapOf<CameraView.LensFacing, Set<CameraView.PictureFormat>>()

    /**
     * The photo modes each camera takes, by the facing and lens camera-view opens it by, once
     * asked. Asking can wait on the phone maker's extension service, so it's done off the main
     * thread, once for each camera, and its modes are pending until then. Main thread.
     */
    private val photoModes = mutableMapOf<PhotoModeCamera, Set<PhotoMode>>()

    /** The cameras whose photo modes are being asked for. Main thread. */
    private val askingPhotoModes = mutableSetOf<PhotoModeCamera>()

    /** Written on the main thread only. */
    private val mutableCameras = MutableStateFlow(listCameras())

    override val cameras: StateFlow<List<CameraInfo>> = mutableCameras.asStateFlow()

    /** Permissions whose rationale Android has asked the app to show, so has been refused once. */
    private val refusedOnce = mutableSetOf<Permission>()

    /** Where each permission stands, as last read. */
    private val permissions: Map<Permission, MutableStateFlow<PermissionStatus>> =
        Permission.entries.associateWith { MutableStateFlow(readPermission(it)) }

    /** The open the view is on, or null when it's on none. */
    private var current: Open? = null

    /** Whether the view is being closed from here, so its close is no news. */
    private var closingOnPurpose = false

    /** Whether [release] has run, after which nothing opens again. */
    private var released = false

    /**
     * Whether AR measures depth on this device, as the last AR said, or null before any AR has
     * run: ARCore says so only once its session has started. Main thread.
     */
    private var arDepth: Boolean? = null

    /**
     * Whether the view is in AR, which streams no inset: AR takes the camera for its own, and a
     * second camera beside it can cost ARCore its own. Main thread.
     */
    private var inAr = false

    /** Follows [lifecycle], from [start] to [release]. */
    private val lifecycleObserver = LifecycleEventObserver { _, event ->
        when (event) {
            Lifecycle.Event.ON_START -> {
                refreshCameras()
                refreshPermissions()
                current?.let { open -> step(open) { resume(open) } }
            }
            Lifecycle.Event.ON_RESUME -> refreshPermissions()
            Lifecycle.Event.ON_STOP -> current?.let { open ->
                step(open) {
                    closeView()
                    interrupt(open, InterruptionReason.BACKGROUND)
                }
            }
            else -> Unit
        }
    }

    /**
     * Hears cameras come and go, as an external camera does, and every other app opening and
     * closing one, which can't change the list but costs only a look.
     */
    private val availability = object : CameraManager.AvailabilityCallback() {
        override fun onCameraAvailable(cameraId: String) = refreshCameras()

        override fun onCameraUnavailable(cameraId: String) = refreshCameras()
    }

    /** Starts following the lifecycle and the cameras. */
    @MainThread
    fun start() {
        lifecycle.addObserver(lifecycleObserver)
        ContextCompat.getSystemService(context, CameraManager::class.java)
            ?.registerAvailabilityCallback(availability, main)
    }

    /** Lets go of the camera and stops following anything, for good. */
    @MainThread
    fun release() {
        released = true
        lifecycle.removeObserver(lifecycleObserver)
        ContextCompat.getSystemService(context, CameraManager::class.java)
            ?.unregisterAvailabilityCallback(availability)
        current = null
        closeView()
        stopInset()
        insetView?.let { view.removeView(it) }
        insetView = null
        looks.release()
        effects.release()
    }

    override fun setLook(look: Look?) = looks.set(look)

    override fun setOverlays(overlays: List<CameraOverlay>) = effects.setOverlays(overlays)

    override fun setRecordingInset(inset: RecordingInset?): Boolean {
        onMain {
            this.inset = inset
            current?.let { open -> step(open) { drawInset(open) } }
        }
        // A second camera-view streams it beside the open camera, as it is.
        return false
    }

    /**
     * Streams the inset's camera beside [open]'s and has the effects draw it, where [open]'s
     * camera is open and lists it; and otherwise lets the second camera go.
     */
    @MainThread
    private fun drawInset(open: Open) {
        val wanted = inset
        val facing = wanted?.camera?.let(::facingOf)
        val listed = (open.capabilities?.recordingInset as? Capability.Supported)?.value
        if (wanted == null || facing == null || listed == null || wanted.camera !in listed ||
            !view.isOpen || inAr) {
            stopInset()
            return
        }
        val second = insetView ?: BridgedCameraView(context).also {
            it.translationZ = -1f
            view.addView(
                it, 0,
                FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
            insetView = it
        }
        if (second.lensFacing != facing) second.lensFacing = facing
        if (!second.isOpen) second.open()
        view.readRecordingInsetForLibrary(second, effects.insetPictures)
        effects.setInset(wanted.bounds)
    }

    /** Takes the inset off and lets its camera go. */
    @MainThread
    private fun stopInset() {
        view.readRecordingInsetForLibrary(null, null)
        effects.setInset(null)
        insetView?.close()
    }

    override fun setBackground(background: CameraBackground?) = looks.setBackground(background)

    /**
     * Draws backgrounds with masks from [masks], in the view's coordinates, in place of
     * camera-view's segmenter's, or with the segmenter's again for null: for a test that has to
     * know where the person is, which no camera's scene can promise.
     */
    @MainThread
    internal fun useTestMasks(masks: (() -> SegmentationMask)?) = effects.useTestMasks(masks)

    override fun permissionStatus(permission: Permission): StateFlow<PermissionStatus> {
        // Read again on every ask, since a permission granted from the system's prompt is told
        // only to the activity that asked.
        val status = permissions.getValue(permission)
        status.value = readPermission(permission)
        return status.asStateFlow()
    }

    override fun open(
        camera: CameraInfo,
        format: CameraFormat?,
        callback: CameraCallback,
    ): PendingOpen {
        val open = Open(camera, callback)
        onMain { step(open) { start(open, format) } }
        return open
    }

    /** Puts the view on [open]'s camera. */
    @MainThread
    private fun start(open: Open, format: CameraFormat?) {
        if (released) return
        val facing = facingOf(open.camera.id)
        if (facing == null || !view.hasCamera(facing)) {
            end(open, CameraFailure.NotFound)
            return
        }
        if (format != null && format != learned[facing]?.format) {
            // camera-view chooses the stream itself, so the one format it opens in is its own.
            end(open, CameraFailure.UnsupportedFormat)
            return
        }
        current?.let { closeView() }
        current = open
        open.facing = facing
        resetControls()
        view.lensFacing = facing
        if (lifecycle.currentState.isAtLeast(Lifecycle.State.STARTED)) resume(open)
    }

    /**
     * Puts the view's controls back to the defaults [CameraControls] lists, which every camera
     * opens at, since camera-view keeps them from one camera to the next. Set before the camera
     * opens, which camera-view keeps for when it does.
     */
    @MainThread
    private fun resetControls() {
        view.lens = null
        view.setZoomRatio(1f)
        view.exposureCompensation = 0
        view.isMotionPhotoEnabled = false
        view.isTorchEnabled = false
        view.isFocusLocked = false
        view.isExposureLocked = false
        view.iso = CameraView.ISO_AUTO
        view.setExposureTime(CameraView.EXPOSURE_TIME_AUTO, TimeUnit.NANOSECONDS)
        view.focusDistance = CameraView.FOCUS_DISTANCE_AUTO
        view.colorTemperature = CameraView.COLOR_TEMPERATURE_AUTO
        view.setPhotoMode(CameraView.PhotoMode.NONE)
        view.isStabilizationEnabled = false
        view.dynamicRange = CameraView.DynamicRange.SDR
        view.videoFrameRate = CameraView.VIDEO_FRAME_RATE_AUTO
        view.slowMotionFrameRate = 0
    }

    /** Opens the view for [open], or answers why it can't. */
    @MainThread
    private fun resume(open: Open) {
        if (ContextCompat.checkSelfPermission(context, Manifest.permission.CAMERA) !=
            PackageManager.PERMISSION_GRANTED) {
            fail(open, CameraFailure.PermissionDenied(readPermission(Permission.CAMERA)))
            return
        }
        if (open.facing?.let { view.hasCamera(it) } != true) {
            fail(open, CameraFailure.Disconnected)
            return
        }
        // Waits for its surface where no viewfinder shows it yet.
        view.open()
        if (!view.isAttachedToWindow) interrupt(open, InterruptionReason.NOT_SHOWN)
    }

    /** Says that [open]'s camera has stopped for [reason], once it has said it opened. */
    @MainThread
    private fun interrupt(open: Open, reason: InterruptionReason) {
        if (!open.reported || open.interruption == reason) return
        open.interruption = reason
        open.callback.onInterrupted(reason)
    }

    /** Ends [open] with [failure], letting the camera go, which it hears even where that throws. */
    @MainThread
    private fun fail(open: Open, failure: CameraFailure) {
        if (current !== open) return
        current = null
        runCatching { closeView() }
        end(open, failure)
    }

    /** Tells [open]'s session that it failed with [failure], the last it hears of [open]. */
    @MainThread
    private fun end(open: Open, failure: CameraFailure) {
        open.ended = true
        open.callback.onFailed(failure)
    }

    /**
     * Runs [action], a step of [open] on the main thread, and ends the open with a system error
     * where it throws, as the desktop and iOS providers do. camera-view catches only runtime
     * exceptions from what it calls, so an error from a camera service would otherwise reach the
     * main thread's loop and end the app.
     */
    @MainThread
    private inline fun step(open: Open, action: () -> Unit) {
        try {
            action()
        } catch (_: Throwable) {
            if (open.ended) return
            if (current === open) {
                current = null
                runCatching { closeView() }
            }
            end(open, CameraFailure.SystemError(0))
        }
    }

    /** Lets the session's [open] go, whether it has opened or not. */
    private fun close(open: Open) = onMain {
        if (current === open) {
            current = null
            // The session has let it go, so there's no one to tell if the view throws.
            runCatching { closeView() }
        }
    }

    /**
     * Puts the view into AR, whose reopen of the camera is no news to the session. False where
     * it won't start.
     */
    @MainThread
    private fun enterAr(listener: CameraView.ArListener): Boolean {
        if (ContextCompat.checkSelfPermission(context, Manifest.permission.CAMERA) !=
            PackageManager.PERMISSION_GRANTED) {
            return false
        }
        inAr = true
        stopInset()
        closingOnPurpose = true
        val entered = try {
            view.enterAr(listener)
        } finally {
            closingOnPurpose = false
        }
        if (!entered) {
            inAr = false
            current?.let { open -> step(open) { drawInset(open) } }
        }
        return entered
    }

    /** Takes the view out of AR, whose reopen of the camera is no news either. */
    @MainThread
    private fun exitAr() {
        closingOnPurpose = true
        try {
            view.exitAr()
        } finally {
            closingOnPurpose = false
            inAr = false
        }
        current?.let { open ->
            step(open) {
                report(open)
                drawInset(open)
            }
        }
    }

    /**
     * Whether the camera facing [facing] runs AR: only one facing away from the user, as ARCore
     * runs only on the back camera, where the device runs ARCore and has it installed.
     */
    @MainThread
    private fun arCapability(facing: CameraView.LensFacing): Capability<Unit> {
        if (facing != CameraView.LensFacing.BACK) return Capability.Unsupported
        return when (ArSupport.availability(context)) {
            ArSupport.READY -> Capability.Supported(Unit)
            ArSupport.UNKNOWN -> Capability.Unavailable(UnavailableReason.Pending)
            ArSupport.NOT_INSTALLED -> Capability.Unavailable(UnavailableReason.RuntimeMissing)
            else -> Capability.Unsupported
        }
    }

    /** Whether AR measures depth, once [ar] says AR runs: pending until an AR has said. */
    @MainThread
    private fun arDepthCapability(ar: Capability<Unit>): Capability<Unit> {
        if (view.isInAr) arDepth = view.isArDepthSupported
        val known = arDepth
        return when {
            ar !is Capability.Supported -> ar
            known == null -> Capability.Unavailable(UnavailableReason.Pending)
            else -> supportedIf(known)
        }
    }

    /** Closes the view without taking its close for news. */
    @MainThread
    private fun closeView() {
        closingOnPurpose = true
        try {
            insetView?.close()
            view.close()
        } finally {
            closingOnPurpose = false
        }
    }

    /**
     * Tells the session about [open] once its camera streams: that it opened, the first time,
     * and after that that it's back. Its preview has to have a size first, which is its format.
     */
    @MainThread
    private fun report(open: Open) {
        if (current !== open || !view.isOpen) return
        val facing = open.facing ?: return
        if (view.lensFacing != facing) {
            // camera-view stays on the camera it has when the one asked for has gone.
            fail(open, CameraFailure.Disconnected)
            return
        }
        val geometry = view.geometry.value ?: return
        val capabilities = capabilities(facing)
        val lenses = lensesOf(view)
        if (!open.reported) {
            val format = CameraFormat(
                geometry.buffer,
                view.supportedVideoFrameRates.map { it.toFloat()..it.toFloat() })
            learned[facing] = Learned(lenses, format)
            refreshCameras()
            open.reported = true
            open.capabilities = capabilities
            open.callback.onOpened(open, format, capabilities)
            drawInset(open)
            return
        }
        val known = learned[facing]
        if (known != null && known.lenses != lenses) {
            // A backend can learn a camera's lenses a little after it opens, as CameraX does.
            learned[facing] = Learned(lenses, known.format)
            refreshCameras()
        }
        if (open.interruption != null) {
            open.interruption = null
            open.callback.onInterruptionEnded()
        }
        if (capabilities != open.capabilities) {
            open.capabilities = capabilities
            open.callback.onCapabilitiesChanged(capabilities)
            drawInset(open)
        }
    }

    /**
     * The exposure times the open camera takes, in seconds, where it exposes as told: a picture's
     * up to the longest, as camera-view says.
     */
    @MainThread
    private fun exposureTimes(): Capability<SupportedRange> {
        val shortest = view.getMinExposureTime(TimeUnit.NANOSECONDS)
        val longest = view.getMaxExposureTime(TimeUnit.NANOSECONDS)
        return if (view.isManualExposureSupported && longest > shortest && shortest > 0) {
            Capability.Supported(
                SupportedRange(shortest / NANOS_PER_SECOND..longest / NANOS_PER_SECOND, 0f))
        } else {
            Capability.Unsupported
        }
    }

    /**
     * What the open camera can do, as camera-view says. Every backend takes pictures, bursts,
     * panoramas and recordings; a picture beside a recording, a pause, the flash and every control are the
     * camera's. A held lens rules out zooming, which camera-view says by not zooming while one is.
     */
    @MainThread
    private fun capabilities(facing: CameraView.LensFacing): CameraCapabilities {
        val minZoom = view.minZoomRatio
        val maxZoom = view.maxZoomRatio
        val step = view.exposureCompensationStep
        val ar = arCapability(facing)
        val compensation = if (view.isExposureCompensationSupported && step > 0f) {
            Capability.Supported(
                SupportedRange(
                    view.minExposureCompensation * step..view.maxExposureCompensation * step, step))
        } else {
            Capability.Unsupported
        }
        return CameraCapabilities(
            photo = Capability.Supported(Unit),
            video = Capability.Supported(Unit),
            // Its permission is the session's to weigh.
            audio = supportedIf(
                context.packageManager.hasSystemFeature(PackageManager.FEATURE_MICROPHONE)),
            snapshot = supportedIf(view.isSnapshotWhileRecordingSupported),
            pause = supportedIf(view.isRecordingPauseSupported),
            burst = Capability.Supported(Unit),
            // Stitched from the analysis frames, which every backend streams.
            panorama = Capability.Supported(Unit),
            flash = supportedIf(view.hasFlash()),
            zoomRatio = when {
                view.lens != null -> Capability.Unavailable(UnavailableReason.Combination)
                maxZoom > minZoom -> Capability.Supported(SupportedRange(minZoom..maxZoom, 0f))
                else -> Capability.Unsupported
            },
            exposureCompensation = compensation,
            // camera-view steps by ISO and exposure time where it can, and otherwise by
            // compensation; the session holds the steps to the compensation's range either way.
            exposureBracket = compensation,
            iso = if (view.isManualExposureSupported && view.maxIso > view.minIso) {
                Capability.Supported(
                    SupportedRange(view.minIso.toFloat()..view.maxIso.toFloat(), 1f))
            } else {
                Capability.Unsupported
            },
            exposureTime = exposureTimes(),
            focusDistance = if (view.isManualFocusSupported && view.minimumFocusDistance > 0f) {
                Capability.Supported(
                    FocusDistances(
                        SupportedRange(
                            0f..if (view.isFocusDistanceCalibrated) view.minimumFocusDistance else 1f,
                            0f),
                        view.isFocusDistanceCalibrated))
            } else {
                Capability.Unsupported
            },
            colorTemperature = if (view.isColorTemperatureSupported) {
                Capability.Supported(
                    SupportedRange(
                        view.minColorTemperature.toFloat()..view.maxColorTemperature.toFloat(), 1f))
            } else {
                Capability.Unsupported
            },
            focusPoint = supportedIf(view.isFocusSupported),
            // Every way to meter but the whole frame is a way to meter at a point.
            meteringPoint = supportedIf(view.supportedMetering.size > 1),
            focusLock = supportedIf(view.isFocusSupported),
            exposureLock = supportedIf(view.isExposureLockSupported),
            torch = supportedIf(view.hasFlash()),
            lensSelection = supportedIf(view.lenses.size > 1),
            photoModes = photoModesOfOpenCamera(),
            // Every backend draws through GL, from API 21 on, unless the device's GL won't start.
            look = supportedIf(view.isFrameEffectSupported),
            // Drawn by the same renderer as the look.
            overlays = supportedIf(view.isFrameEffectSupported),
            background = when {
                !view.isFrameEffectSupported -> Capability.Unsupported
                // camera-view's segmenter reads the frames analysis or a panorama has now.
                effects.framesTaken -> Capability.Unavailable(UnavailableReason.Combination)
                // camera-view refuses where its segmenter's model isn't on the device.
                effects.backgroundRefused -> Capability.Unavailable(UnavailableReason.ModelMissing)
                else -> platformMatteAvailability()
            },
            pictureFormats = pictureFormats(facing),
            // camera-view writes Google's motion photos on every backend.
            motionPhoto = supportedIf(view.isMotionPhotoSupported),
            // Each camera, by its facing, that can preview while this one records.
            recordingInset = CameraView.LensFacing.entries
                .filter { view.hasCamera(it) && view.canInsetForLibrary(it) }
                .map(::idOf)
                .let { if (it.isEmpty()) Capability.Unsupported else Capability.Supported(it) },
            stabilization = view.supportedStabilizationModes.let { modes ->
                Stabilization.entries.associateWith {
                    // camera-view lists OFF on every camera; it means something only beside a mode.
                    supportedIf(it.toCameraView() in modes && modes.size > 1)
                }
            },
            dynamicRanges = DynamicRange.entries.associateWith {
                supportedIf(view.isDynamicRangeSupported(it.toCameraView()))
            },
            videoFrameRates = view.supportedVideoFrameRates.let {
                if (it.isEmpty()) Capability.Unsupported else Capability.Supported(it.toList())
            },
            slowMotionFrameRates = view.supportedSlowMotionFrameRates.let {
                when {
                    it.isEmpty() -> Capability.Unsupported
                    // camera-view's high-speed sessions stream to the encoder alone, so nothing
                    // draws the session's look, overlays or background onto their frames.
                    view.frameRenderer != null ->
                        Capability.Unavailable(UnavailableReason.Combination)
                    else -> Capability.Supported(it.toList())
                }
            },
            ar = ar,
            arDepth = arDepthCapability(ar),
        )
    }

    /**
     * The formats the camera facing [facing] writes, as camera-view says. While the session's
     * look or overlays draw, camera-view writes neither RAW nor Ultra HDR, and in a photo mode
     * nothing but JPEG; the camera still can, as it said before, and the session says why
     * they're unavailable.
     */
    @MainThread
    private fun pictureFormats(facing: CameraView.LensFacing): Map<PictureFormat, Capability<Unit>> {
        val written = CameraView.PictureFormat.entries.filter { view.isPictureFormatSupported(it) }.toSet()
        val formats = if (view.frameRenderer == null && view.photoMode == CameraView.PhotoMode.NONE) {
            written.also { undrawnFormats[facing] = it }
        } else {
            written + undrawnFormats[facing].orEmpty()
        }
        return PictureFormat.entries.associateWith { supportedIf(it.toCameraView() in formats) }
    }

    /**
     * The photo modes of the camera the view has open, as camera-view says once asked, and
     * pending until then. The first time a camera is open, this asks, and reports again once
     * camera-view answers.
     */
    @MainThread
    private fun photoModesOfOpenCamera(): Map<PhotoMode, Capability<Unit>> {
        val camera = PhotoModeCamera(view.lensFacing, view.lens)
        val known = photoModes[camera]
        if (known != null) {
            val matte = platformMatteAvailability()
            return PhotoMode.entries.associateWith { mode ->
                when {
                    mode in known -> Capability.Supported(Unit)
                    // camera-view blurs a picture's background with ML Kit's segmenter, which the
                    // app adds, where the camera doesn't blur it itself.
                    mode == PhotoMode.BACKGROUND_BLUR && matte is Capability.Unavailable -> matte
                    else -> Capability.Unsupported
                }
            }
        }
        if (askingPhotoModes.add(camera)) {
            view.askPhotoModes { modes ->
                askingPhotoModes -= camera
                photoModes[camera] = modes
                val open = current ?: return@askPhotoModes
                step(open) { report(open) }
            }
        }
        return PhotoMode.entries.associateWith {
            Capability.Unavailable(UnavailableReason.Pending)
        }
    }

    /** Lists the cameras again, as camera-view sees them now. */
    @MainThread
    private fun refreshCameras() {
        if (released) return
        mutableCameras.value = listCameras()
    }

    /** One camera for each way a camera faces that the device has one for. */
    @MainThread
    private fun listCameras(): List<CameraInfo> =
        CameraView.LensFacing.entries.filter { view.hasCamera(it) }.map { facing ->
            val known = learned[facing]
            CameraInfo(
                id = idOf(facing),
                facing = facing.toShared(),
                name = null,
                lenses = known?.lenses ?: listOf(CameraLens(1f)),
                formats = listOfNotNull(known?.format),
            )
        }

    /** Reads every permission again. */
    @MainThread
    private fun refreshPermissions() {
        for ((permission, status) in permissions) status.value = readPermission(permission)
    }

    /**
     * Where [permission] stands. Android doesn't say whether the user has refused for good, so
     * that is taken from its asking for a rationale: once it has asked and then stops, while the
     * permission still isn't granted, asking again shows no prompt.
     */
    private fun readPermission(permission: Permission): PermissionStatus {
        val name = when (permission) {
            Permission.CAMERA -> Manifest.permission.CAMERA
            Permission.MICROPHONE -> Manifest.permission.RECORD_AUDIO
        }
        if (permission == Permission.CAMERA && cameraDisabledByPolicy()) {
            return PermissionStatus.RESTRICTED
        }
        if (ContextCompat.checkSelfPermission(context, name) ==
            PackageManager.PERMISSION_GRANTED) {
            return PermissionStatus.GRANTED
        }
        val activity = context.findActivity() ?: return PermissionStatus.REQUESTABLE
        val rationale = ActivityCompat.shouldShowRequestPermissionRationale(activity, name)
        synchronized(refusedOnce) {
            if (rationale) {
                refusedOnce += permission
                return PermissionStatus.REQUESTABLE
            }
            return if (permission in refusedOnce) {
                PermissionStatus.DENIED
            } else {
                PermissionStatus.REQUESTABLE
            }
        }
    }

    /** Whether a device administrator has turned the cameras off. */
    private fun cameraDisabledByPolicy(): Boolean =
        ContextCompat.getSystemService(context, DevicePolicyManager::class.java)
            ?.getCameraDisabled(null) == true

    /** Runs [action] on the main thread: now, from there, or posted, from elsewhere. */
    private fun onMain(action: () -> Unit) {
        if (Looper.myLooper() == Looper.getMainLooper()) action() else main.post(action)
    }

    /** What the view tells the provider. */
    private inner class Events : BridgedCameraView.Events {
        override fun onOpened() {
            val open = current
            if (open == null) {
                // Nothing wants a camera any more.
                runCatching { closeView() }
                return
            }
            // A background set while the camera was closed starts with it.
            effects.onOpened()
            step(open) { report(open) }
        }

        override fun onClosed() {
            // A close that hands the camera to another of camera-view's backends, as AR takes it
            // over or gives it back, opens it again by itself.
            if (closingOnPurpose || released || view.isSwitchingCameraModules) return
            val open = current ?: return
            // camera-view closes its camera as its surface goes, when no viewfinder shows it
            // any longer, and opens it again once one does.
            step(open) { interrupt(open, InterruptionReason.NOT_SHOWN) }
            // Once the close is over: this is called from inside it, with the surface going.
            main.post {
                if (current === open && !released &&
                    lifecycle.currentState.isAtLeast(Lifecycle.State.STARTED)) {
                    step(open) { resume(open) }
                }
            }
        }

        override fun onFailed(error: CameraError) {
            val open = current ?: return
            step(open) { fail(open, failureOf(error)) }
        }

        override fun onPreviewChanged() {
            current?.let { open -> step(open) { report(open) } }
        }

        override fun onCamerasChanged() = refreshCameras()
    }

    /** What camera-view's [error] means to the session. */
    private fun failureOf(error: CameraError): CameraFailure {
        val reason = generateSequence<Throwable>(error) { it.cause }
            .filterIsInstance<CameraAccessException>()
            .firstOrNull()
            ?.reason
        return when {
            reason == CameraAccessException.CAMERA_DISABLED ->
                CameraFailure.PermissionDenied(PermissionStatus.RESTRICTED)
            error is CameraError.CameraBusy -> CameraFailure.InUse
            error is CameraError.CameraDisconnected -> CameraFailure.Disconnected
            error is CameraError.PermissionDenied -> {
                val status = readPermission(Permission.CAMERA)
                CameraFailure.PermissionDenied(
                    if (status == PermissionStatus.GRANTED) PermissionStatus.RESTRICTED else status)
            }
            else -> CameraFailure.SystemError(reason ?: 0)
        }
    }

    /**
     * One open the session asked for: what it's waiting on, and once its camera streams, the
     * camera the session closes.
     */
    private inner class Open(
        /** The camera asked for. */
        val camera: CameraInfo,
        /** Where what happens to it is told. */
        val callback: CameraCallback,
    ) : PendingOpen, OpenedCamera {
        /** The facing camera-view opens it by, once it's known to exist. */
        var facing: CameraView.LensFacing? = null

        /** Whether the session has been told it opened. */
        var reported = false

        /** Whether the session has been told it failed, after which it hears nothing more. */
        var ended = false

        /** Why it's stopped, while it is. */
        var interruption: InterruptionReason? = null

        /** What it could do, as last told. */
        var capabilities: CameraCapabilities? = null

        override val preview: CameraPreview
            get() = this@CameraViewProvider.preview

        override val frames: FrameSource
            get() = this@CameraViewProvider.frames

        override val capture: CameraCapture = CameraViewCapture(
            view,
            isCurrent = { current === this },
            microphone = { readPermission(Permission.MICROPHONE) },
        )

        override val cameraControl: CameraControl = CameraViewControl(
            view,
            isCurrent = { current === this },
            capabilitiesMayHaveChanged = { step(this) { report(this) } },
        )

        override val ar: PlatformAr = CameraViewAr(view, ::enterAr, ::exitAr)

        override fun cancel() = close(this)

        override fun close() = close(this)
    }

    /** A camera whose photo modes are asked for: the facing and lens camera-view opens it by. */
    private data class PhotoModeCamera(
        /** The way it faces. */
        val facing: CameraView.LensFacing,
        /** The lens picked on it, or null for none. */
        val lens: CameraViewLens?,
    )

    /** What a camera has said of itself once open. */
    private class Learned(
        /** Its lenses, as [CameraInfo.lenses] lists them. */
        val lenses: List<CameraLens>,
        /** The format it streamed. */
        val format: CameraFormat,
    )

    private companion object {
        /** Nanoseconds in a second, camera-view's unit of exposure time against the shared one. */
        const val NANOS_PER_SECOND = 1_000_000_000f

        /** The camera camera-view opens for [facing]. */
        fun idOf(facing: CameraView.LensFacing): CameraId = CameraId(facing.name)

        /** The facing [id] names, or null where it names none. */
        fun facingOf(id: CameraId): CameraView.LensFacing? =
            CameraView.LensFacing.entries.firstOrNull { idOf(it) == id }

        /** Supported where [supported], and otherwise unsupported. */
        fun supportedIf(supported: Boolean): Capability<Unit> =
            if (supported) Capability.Supported(Unit) else Capability.Unsupported

        /** As the shared API says it. */
        fun CameraView.LensFacing.toShared(): CameraFacing = when (this) {
            CameraView.LensFacing.FRONT -> CameraFacing.FRONT
            CameraView.LensFacing.EXTERNAL -> CameraFacing.EXTERNAL
            CameraView.LensFacing.BACK -> CameraFacing.BACK
        }

        /** The open camera's lenses, in increasing zoom ratio; its one main lens where it has no choice. */
        fun lensesOf(view: CameraView): List<CameraLens> {
            val ratios = view.lenses.map { it.zoomRatio }.filter { it > 0f }.distinct().sorted()
            return if (ratios.isEmpty()) listOf(CameraLens(1f)) else ratios.map { CameraLens(it) }
        }

        /** The activity [this] belongs to, where it belongs to one. */
        fun Context.findActivity(): Activity? {
            var context: Context? = this
            while (context != null) {
                if (context is Activity) return context
                context = (context as? ContextWrapper)?.baseContext
            }
            return null
        }
    }
}
