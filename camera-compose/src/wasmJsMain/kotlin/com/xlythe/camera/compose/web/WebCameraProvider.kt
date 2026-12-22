package com.xlythe.camera.compose.web

import com.xlythe.camera.compose.CameraBackground
import com.xlythe.camera.compose.CameraCallback
import com.xlythe.camera.compose.CameraCapabilities
import com.xlythe.camera.compose.CameraCapture
import com.xlythe.camera.compose.CameraControl
import com.xlythe.camera.compose.CameraFacing
import com.xlythe.camera.compose.CameraFailure
import com.xlythe.camera.compose.CameraFormat
import com.xlythe.camera.compose.CameraId
import com.xlythe.camera.compose.CameraInfo
import com.xlythe.camera.compose.CameraLens
import com.xlythe.camera.compose.CameraOverlay
import com.xlythe.camera.compose.CameraPreview
import com.xlythe.camera.compose.CameraProvider
import com.xlythe.camera.compose.Capability
import com.xlythe.camera.compose.DynamicRange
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
import com.xlythe.camera.compose.PictureProcessing
import com.xlythe.camera.compose.RecordingInset
import com.xlythe.camera.compose.Resolution
import com.xlythe.camera.compose.Stabilization
import com.xlythe.camera.compose.frameRateCapabilities
import com.xlythe.camera.compose.mirrorsPreview
import com.xlythe.camera.compose.platformMatteAvailability
import com.xlythe.camera.compose.platformMatteEngine
import com.xlythe.camera.compose.processedPhotoModes
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.await
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch

/**
 * The browser's cameras, through the Media Capture API: the cameras enumerateDevices lists,
 * the Permissions API's word on the camera and microphone, and a camera's stream from
 * getUserMedia, shown in a video element and captured from it.
 *
 * A browser names its cameras only once the page may use them, so until then each is listed
 * by its place, and the list is read again once the permission is granted. Everything runs on
 * the page's one thread.
 */
internal class WebCameraProvider(
    /** Where the provider's own work runs, for as long as it's in use. */
    private val scope: CoroutineScope,
    /** Makes the segmenter a background is drawn behind the people with, or null where there's none. */
    private val mattes: () -> MatteEngine? = ::platformMatteEngine,
    /** Whether [mattes] has a segmenter to give, as the person segmenter's availability says. */
    private val matteAvailability: () -> Capability<Unit> = ::platformMatteAvailability,
) : CameraProvider {
    /** The cameras, as last listed. */
    private val mutableCameras = MutableStateFlow<List<CameraInfo>>(emptyList())

    override val cameras: StateFlow<List<CameraInfo>> = mutableCameras.asStateFlow()

    /** Each permission's status, as last read. */
    private val permissions = Permission.entries.associateWith {
        MutableStateFlow(if (hasMediaDevices()) PermissionStatus.REQUESTABLE else PermissionStatus.RESTRICTED)
    }

    /**
     * The permissions a stream has been granted for on this page, which a browser without the
     * Permissions API's word on them shows only that way.
     */
    private val granted = mutableSetOf<Permission>()

    /** Each listed camera's device, by its id. */
    private var devices: Map<CameraId, WebDevice> = emptyMap()

    /** Whether a stream was asked for to show the cameras' ids, which happens at most once. */
    private var revealed = false

    /** The listing under way, which a refresh waits for rather than starting another. */
    private var listing: Job? = null

    /** The cameras open now, which the session's effects reach. */
    private val live = mutableSetOf<WebOpen>()

    /** The look the session last set. */
    private var look: Look? = null

    /** The overlays the session last set. */
    private var overlays: List<CameraOverlay> = emptyList()

    /** The background the session last set. */
    private var background: CameraBackground? = null

    /** The inset the session last asked for, or null for none. */
    private var inset: RecordingInset? = null

    /** The inset's camera, while it streams or opens. */
    private var insetCamera: InsetCamera? = null

    override val library: MediaLibrary = DownloadsLibrary()

    override val microphone: MicrophoneSource? = if (hasMediaDevices()) WebMicrophone(scope) else null

    init {
        if (hasMediaDevices()) {
            onDeviceChange { scope.launch { refresh() } }
            // The cameras are listed once the permissions are read, so that a camera the page
            // may already use is listed by its own id from the start.
            scope.launch {
                for (permission in Permission.entries) {
                    val state = queryPermission(permission.queryName) { changed ->
                        update(permission, changed)
                        scope.launch { refresh() }
                    }.await<JsString>().toString()
                    update(permission, state)
                }
                refresh()
            }
        }
    }

    override fun permissionStatus(permission: Permission): StateFlow<PermissionStatus> =
        permissions.getValue(permission).asStateFlow()

    /**
     * Asks for [permission] the one way a browser can: by asking for a stream, which shows its
     * prompt where it still may. The stream stops at once, and the cameras are listed again.
     */
    suspend fun request(permission: Permission) {
        if (!hasMediaDevices()) return
        val answer = userMedia(permission == Permission.CAMERA, "", 0, 0, 0.0).await<UserMediaJs>()
        val stream = answer.stream
        if (stream != null) {
            stopStream(stream)
            granted += permission
            permissions.getValue(permission).value = PermissionStatus.GRANTED
        } else if (answer.error == "NotAllowedError" || answer.error == "SecurityError") {
            permissions.getValue(permission).value = PermissionStatus.DENIED
        }
        refresh()
    }

    override fun setLook(look: Look?) {
        this.look = look
        for (open in live) open.effects?.setLook(look)
    }

    override fun setOverlays(overlays: List<CameraOverlay>) {
        this.overlays = overlays
        for (open in live) open.effects?.setOverlays(overlays)
    }

    override fun setBackground(background: CameraBackground?) {
        this.background = background
        for (open in live) open.effects?.setBackground(background)
    }

    override fun setRecordingInset(inset: RecordingInset?): Boolean {
        this.inset = inset
        drawInset()
        // Each camera streams on its own, so the open one goes on as it is.
        return false
    }

    /**
     * Opens the inset's camera beside the open one, and has the open one draw it, where the open
     * camera lists it; and otherwise lets the second camera go.
     */
    private fun drawInset() {
        val main = live.firstOrNull { it.reported && it.effects != null }
        val wanted = inset
        val device = wanted?.let { devices[it.camera] }
        if (main == null || wanted == null || device == null || wanted.camera == main.camera.id || !runsTwoCameras()) {
            stopInset()
            return
        }
        val second = insetCamera?.takeIf { it.camera.id == wanted.camera }
        if (second == null) {
            stopInset()
            val opening = InsetCamera(device.info)
            insetCamera = opening
            opening.job = scope.launch {
                // As small as an inset needs, as the other platforms read theirs.
                val stream = userMedia(true, device.deviceId, INSET_WIDTH, INSET_HEIGHT, 0.0)
                    .await<UserMediaJs>().stream ?: return@launch
                val video = videoOf(stream)
                opening.stream = stream
                opening.video = video
                if (insetCamera !== opening || !started(video, START_TIMEOUT_MILLIS).await<JsBoolean>().toBoolean()) {
                    if (insetCamera === opening) stopInset() else opening.release()
                    return@launch
                }
                val facing = facingOf(settingsOf(firstTrack(stream)).facing) ?: device.info.facing
                opening.mirrored = mirrorsPreview(facing)
                opening.shown = true
                drawInset()
            }
            return
        }
        if (!second.shown) return
        for (open in live) {
            open.effects?.setInset(if (open === main) second.video else null, wanted.bounds, second.mirrored)
        }
    }

    /** Takes the inset off every open camera and lets its camera go. */
    private fun stopInset() {
        for (open in live) open.effects?.setInset(null, null, false)
        insetCamera?.release()
        insetCamera = null
    }

    override fun open(camera: CameraInfo, format: CameraFormat?, callback: CameraCallback): PendingOpen {
        val open = WebOpen(camera, format, callback)
        open.job = scope.launch { start(open) }
        return open
    }

    /**
     * Lists the cameras again, and reads the permissions they show where nothing else says. A
     * listing already under way finishes first and then runs again, since it may have started
     * before a grant that names the cameras.
     */
    suspend fun refresh() {
        listing?.let { if (it.isActive) it.join() }
        val job = scope.launch {
            var listed = listDevices("videoinput").await<JsArray<DeviceJs>>().toList()
            // A browser may say the camera is granted yet keep its cameras' ids from a page
            // that hasn't had a stream, as Chrome does with a grant it didn't prompt for. A
            // stream, stopped at once, shows them, so the cameras keep the ids they're opened by.
            if (!revealed && listed.any { it.id.isEmpty() } &&
                permissions.getValue(Permission.CAMERA).value == PermissionStatus.GRANTED
            ) {
                revealed = true
                userMedia(true, "", 0, 0, 0.0).await<UserMediaJs>().stream?.let { stream ->
                    stopStream(stream)
                    listed = listDevices("videoinput").await<JsArray<DeviceJs>>().toList()
                }
            }
            val microphones = listDevices("audioinput").await<JsArray<DeviceJs>>().toList()
            // A label shows only once the page may use the device, so labels say what an
            // unanswered Permissions API doesn't.
            if (listed.any { it.label.isNotEmpty() }) inferGranted(Permission.CAMERA)
            if (microphones.any { it.label.isNotEmpty() }) inferGranted(Permission.MICROPHONE)
            val found = listed.mapIndexed { index, device -> WebDevice.of(device, index) }
            devices = found.associateBy { it.info.id }
            mutableCameras.value = found.map { it.info }
        }
        listing = job
        job.join()
    }

    /** Opens [open]'s camera, and says how that went. */
    private suspend fun start(open: WebOpen) {
        if (permissions.getValue(Permission.CAMERA).value != PermissionStatus.GRANTED) refresh()
        val permission = permissions.getValue(Permission.CAMERA).value
        if (permission != PermissionStatus.GRANTED) return open.fail(CameraFailure.PermissionDenied(permission))
        val device = devices[open.camera.id] ?: return open.fail(CameraFailure.NotFound)
        val format = open.format
        val answer = userMedia(
            true, device.deviceId,
            format?.resolution?.width ?: DEFAULT_WIDTH,
            format?.resolution?.height ?: DEFAULT_HEIGHT,
            format?.frameRates?.maxOfOrNull { it.endInclusive }?.toDouble() ?: 0.0,
        ).await<UserMediaJs>()
        val stream = answer.stream ?: return open.fail(failureOf(answer.error))
        if (open.done) return stopStream(stream)
        val track = firstTrack(stream)
        val video = videoOf(stream)
        open.stream = stream
        open.video = video
        if (!started(video, START_TIMEOUT_MILLIS).await<JsBoolean>().toBoolean() || open.done) {
            open.release()
            return open.fail(CameraFailure.SystemError(0))
        }
        val settings = settingsOf(track)
        // A camera that says which way it faces once open, as a phone's does, is mirrored as
        // that says, as every other platform mirrors a front camera.
        val facing = facingOf(settings.facing) ?: open.camera.facing
        val preview = WebPreview(video, mirrorsPreview(facing))
        open.preview = preview
        val controls = WebControls.of(track)
        val control = WebCameraControl(track, controls) { !open.done }
        open.cameraControl = control
        // The session's effects, drawn where the browser has WebGL 2.
        val effects = if (browserHasWebGl2()) WebEffects(scope, video, preview, mattes) else null
        open.effects = effects
        preview.drawing = effects
        live += open
        effects?.apply {
            setLook(look)
            setOverlays(overlays)
            setBackground(background)
        }
        // What the browser's WebCodecs encode, for MP4 recordings at steady rates, slow motion
        // and motion photos' clips.
        val encoding = WebEncodingSupport.probe(videoWidth(video), videoHeight(video), settings.rate)
        if (open.done) return
        val capture = WebCapture(video, preview, settings.rate, control, effects, encoding)
        control.motionPhotos = capture::setMotionPhoto
        open.capture = capture
        open.frames = WebFrames(scope, video, preview.mirrored)
        onResize(video) { width, height -> preview.sized(width, height) }
        onTrackEvents(
            track,
            ended = { open.fail(CameraFailure.Disconnected) },
            muted = { muted ->
                if (!open.done) {
                    if (muted) {
                        open.callback.onInterrupted(
                            if (pageHidden()) InterruptionReason.BACKGROUND else InterruptionReason.OTHER)
                    } else {
                        open.callback.onInterruptionEnded()
                    }
                }
            },
        )
        // A browser grants the camera through the stream, which a page without the
        // Permissions API's word only learns this way.
        if (granted.add(Permission.CAMERA)) {
            permissions.getValue(Permission.CAMERA).value = PermissionStatus.GRANTED
        }
        val opened = CameraFormat(
            Resolution(videoWidth(video), videoHeight(video)),
            listOf(settings.rate.toFloat().let { if (it > 0f) it..it else DEFAULT_RATE..DEFAULT_RATE }),
        )
        open.reported = true
        open.callback.onOpened(open, opened, capabilities(open.camera, opened, capture, controls, effects != null))
        // A camera opened after the inset was set draws it too.
        drawInset()
    }

    /**
     * What a browser camera can do: pictures and recordings drawn from its stream, and the
     * controls its track's capabilities list.
     */
    private fun capabilities(
        camera: CameraInfo,
        format: CameraFormat,
        capture: WebCapture,
        controls: WebControls,
        draws: Boolean,
    ): CameraCapabilities {
        val captures = Capability.Supported(Unit)
        val records = if (capture.recordedType == null) Capability.Unsupported else captures
        val encodes = capture.encodesVideo
        // The encoder stamps the stream's frames at a steady rate, leaving out those that come
        // too soon, or a thirtieth of a second apart for slow motion, so the rates are those up
        // to the open format's fastest; slow motion needs every frame the camera sends, which
        // only a browser that reads its track frame by frame has, faster than a page paints.
        val (steady, slowMotion) = frameRateCapabilities(
            format.frameRates, camera.formats.flatMap { it.frameRates }, dropsFrames = true)
        val capabilities = controls.applyTo(
            CameraCapabilities(
                photo = captures,
                video = records,
                audio = captures,
                // Both are the track's, which applyTo sets.
                zoomRatio = Capability.Unsupported,
                exposureCompensation = Capability.Unsupported,
                // A picture is a frame of the preview, which a recording leaves as it is.
                snapshot = records,
                pause = records,
                burst = captures,
                // A picture is a frame of the stream, which no flash lights; the torch does,
                // where the camera has one.
                flash = Capability.Unsupported,
                // A browser opens each camera as one lens.
                lensSelection = Capability.Unsupported,
                pictureFormats = PictureFormat.entries.associateWith {
                    when (it) {
                        PictureFormat.JPEG, PictureFormat.PNG -> captures
                        // A browser's canvas encodes neither, and the camera's own data never
                        // reaches the page.
                        PictureFormat.HEIF, PictureFormat.RAW, PictureFormat.ULTRA_HDR -> Capability.Unsupported
                    }
                },
                // No browser lets a page steady a camera's frames.
                stabilization = Stabilization.entries.associateWith { Capability.Unsupported },
                // A canvas, and so a recording drawn on one, is 8-bit SDR.
                dynamicRanges = DynamicRange.entries.associateWith {
                    if (it == DynamicRange.SDR) records else Capability.Unsupported
                },
                // A page can't run AR on its camera. WebXR, the only AR a browser offers, runs
                // only immersive: the browser takes the whole screen and the camera with it,
                // drawing the camera itself rather than handing the page its frames, so there's
                // no viewfinder for AR to show in, nor a frame to place anchors and depth in.
                ar = Capability.Unsupported,
                arDepth = Capability.Unsupported,
                // Night, HDR and auto merge a burst, and face retouch and background blur
                // process a picture, where the page finds faces and people.
                photoModes = processedPhotoModes(captures, captures),
                // Stitched from the stream's frames, which a webcam turned on its stand pans.
                panorama = captures,
                // A clip of the moments either side of each picture, encoded as they come.
                motionPhoto = if (encodes) captures else Capability.Unsupported,
                videoFrameRates = if (encodes) steady else Capability.Unsupported,
                slowMotionFrameRates = if (encodes && readsEveryFrame()) slowMotion else Capability.Unsupported,
                // Drawn through WebGL 2, which every current browser has; one without it can't
                // draw onto a frame fast enough for a preview.
                look = if (draws) captures else Capability.Unsupported,
                overlays = if (draws) captures else Capability.Unsupported,
                // Behind the people the browser's segmenter finds, where the page has one.
                background = if (draws) matteAvailability() else Capability.Unsupported,
                // Every other camera the browser lists, each streaming on its own, where it
                // runs two at once.
                recordingInset = mutableCameras.value.map { it.id }.filter { it != camera.id }
                    .let { if (it.isEmpty() || !draws || !runsTwoCameras()) Capability.Unsupported else Capability.Supported(it) },
            ),
        )
        // A bracket steps the exposure compensation, from picture to picture.
        return capabilities.copy(
            exposureBracket = capabilities.exposureCompensation,
        )
    }

    /** Takes [state] from the Permissions API for [permission]. */
    private fun update(permission: Permission, state: String) {
        val status = when (state) {
            "granted" -> PermissionStatus.GRANTED
            "denied" -> PermissionStatus.DENIED
            "prompt" -> if (permission in granted) PermissionStatus.GRANTED else PermissionStatus.REQUESTABLE
            else -> return
        }
        permissions.getValue(permission).value = status
    }

    /** Marks [permission] granted where only the devices' labels say so. */
    private fun inferGranted(permission: Permission) {
        val flow = permissions.getValue(permission)
        if (flow.value == PermissionStatus.REQUESTABLE) flow.value = PermissionStatus.GRANTED
    }

    /** One open: the session's handle on it, and what the camera holds once it's open. */
    private inner class WebOpen(
        /** The camera to open. */
        val camera: CameraInfo,
        /** The format asked for, or null for the provider's own. */
        val format: CameraFormat?,
        /** Where the open reports. */
        val callback: CameraCallback,
    ) : PendingOpen, OpenedCamera {
        /** The work of opening. */
        var job: Job? = null

        /** Whether the open was given up, failed or closed. */
        var done = false

        /** Whether the session has heard that it opened. */
        var reported = false

        /** The camera's stream, once it has one. */
        var stream: MediaStreamJs? = null

        /** The video element showing the stream. */
        var video: VideoJs? = null

        /** The session's effects on this camera, where the browser draws them. */
        var effects: WebEffects? = null

        override var preview: CameraPreview? = null

        override var capture: CameraCapture? = null

        override var cameraControl: CameraControl? = null

        override var frames: FrameSource? = null

        // The session processes a photo mode's pictures, as on the desktop.
        override val pictureProcessing: PictureProcessing?
            get() = if (capture != null) WebPictureProcessing else null

        override fun cancel() = release()

        override fun close() = release()

        /** Says the open failed, or that the open camera stopped, once. */
        fun fail(failure: CameraFailure) {
            if (done) return
            release()
            callback.onFailed(failure)
        }

        /** Lets the camera go. */
        fun release() {
            if (done) return
            done = true
            live -= this
            if (reported) drawInset()
            job?.cancel()
            (capture as? WebCapture)?.close()
            effects?.close()
            (frames as? WebFrames)?.close()
            video?.let(::releaseVideo)
            stream?.let(::stopStream)
        }
    }

    /** The second camera of an inset, opened beside the one the session has open. */
    private class InsetCamera(
        /** The camera. */
        val camera: CameraInfo,
    ) {
        /** The work of opening it. */
        var job: Job? = null

        /** Its stream, once it has one. */
        var stream: MediaStreamJs? = null

        /** The video element playing the stream. */
        var video: VideoJs? = null

        /** Whether its own preview is mirrored, as a front camera's is, and so the inset. */
        var mirrored = false

        /** Whether it streams, so the open camera can draw it. */
        var shown = false

        /** Lets the camera go. */
        fun release() {
            job?.cancel()
            video?.let(::releaseVideo)
            stream?.let(::stopStream)
        }
    }

    private companion object {
        /** The width an inset's camera opens at: as large as an inset needs. */
        const val INSET_WIDTH = 640

        /** The height an inset's camera opens at. */
        const val INSET_HEIGHT = 480

        /** The width a camera opens at where no format is asked for: 1080p where it has it. */
        const val DEFAULT_WIDTH = 1920

        /** The height a camera opens at where no format is asked for. */
        const val DEFAULT_HEIGHT = 1080

        /** The frame rate reported where the browser doesn't say. */
        const val DEFAULT_RATE = 30f

        /** How long a stream has to show its first frame. */
        const val START_TIMEOUT_MILLIS = 10_000

        /** What a getUserMedia error's name means. */
        fun failureOf(error: String): CameraFailure = when (error) {
            "NotAllowedError", "SecurityError" -> CameraFailure.PermissionDenied(PermissionStatus.DENIED)
            "NotFoundError" -> CameraFailure.NotFound
            "OverconstrainedError" -> CameraFailure.UnsupportedFormat
            "NotReadableError", "AbortError" -> CameraFailure.InUse
            else -> CameraFailure.SystemError(0)
        }

        /** The Permissions API's name for a permission. */
        val Permission.queryName: String
            get() = when (this) {
                Permission.CAMERA -> "camera"
                Permission.MICROPHONE -> "microphone"
            }
    }
}

/** A camera as the browser lists it. */
internal class WebDevice(
    /** Its deviceId, empty until the page may use it. */
    val deviceId: String,
    /** The camera, as the session sees it. */
    val info: CameraInfo,
) {
    companion object {
        /** The sizes a camera is offered at, where its largest allows. */
        private val SIZES = listOf(
            3840 to 2160, 2560 to 1440, 1920 to 1080, 1280 to 720, 960 to 540, 640 to 480, 320 to 240)

        /** The camera [device] is, listed [index]th. */
        fun of(device: DeviceJs, index: Int): WebDevice {
            val id = device.id.ifEmpty { "camera-$index" }
            val facing = facingOf(device.facing) ?: facingOfLabel(device.label)
            val rates = if (device.maxRate > 0) {
                listOf(maxOf(device.minRate, 1.0).toFloat()..device.maxRate.toFloat())
            } else {
                emptyList()
            }
            // A browser crops and scales a camera's frames to any size up to its largest, so
            // each common size up to that is a format, where the browser says what's largest.
            val formats = if (device.maxWidth > 0 && device.maxHeight > 0 && rates.isNotEmpty()) {
                SIZES.filter { (width, height) -> width <= device.maxWidth && height <= device.maxHeight }
                    .map { (width, height) -> CameraFormat(Resolution(width, height), rates) }
            } else {
                emptyList()
            }
            return WebDevice(
                device.id,
                CameraInfo(
                    id = CameraId(id),
                    facing = facing,
                    name = device.label.ifEmpty { null },
                    lenses = listOf(CameraLens(1f)),
                    formats = formats,
                ),
            )
        }
    }
}

/** What a facingMode says, or null where it says nothing. */
internal fun facingOf(facingMode: String): CameraFacing? = when (facingMode) {
    "user" -> CameraFacing.FRONT
    "environment" -> CameraFacing.BACK
    else -> null
}

/**
 * What a camera's label says of where it faces, as phones' browsers name their cameras, such as
 * "camera2 1, facing front"; external where it says nothing.
 */
internal fun facingOfLabel(label: String): CameraFacing {
    val lower = label.lowercase()
    return when {
        "front" in lower || "user" in lower || "selfie" in lower -> CameraFacing.FRONT
        "back" in lower || "rear" in lower || "environment" in lower -> CameraFacing.BACK
        else -> CameraFacing.EXTERNAL
    }
}

/** The elements of a JS array, as a list. */
private fun <T : JsAny?> JsArray<T>.toList(): List<T> = List(length) { get(it)!! }
