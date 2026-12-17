package com.xlythe.camera.compose

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow

/**
 * A platform whose cameras, permissions and callbacks a test sets and fires by hand, so each
 * test decides exactly when the "platform" answers, and from which thread.
 */
internal class FakeCameraProvider(
    cameras: List<CameraInfo> = listOf(BACK, FRONT),
    camera: PermissionStatus = PermissionStatus.GRANTED,
    microphone: PermissionStatus = PermissionStatus.GRANTED,
) : CameraProvider {
    /** The system's cameras, for a test to plug in and unplug. */
    val cameraList = MutableStateFlow(cameras)

    /** Where each permission stands, for a test to grant and revoke. */
    val permissions = mapOf(
        Permission.CAMERA to MutableStateFlow(camera),
        Permission.MICROPHONE to MutableStateFlow(microphone),
    )

    /** Every open asked for, in order. */
    val opens = mutableListOf<FakeOpen>()

    /**
     * What each open shows from its start, as a platform that needs its preview on screen to open
     * does; null, the default, for one that hands its preview over once open.
     */
    var pendingPreview: CameraPreview? = null

    override val cameras: StateFlow<List<CameraInfo>> = cameraList

    /** Every look the session handed the platform, in order. */
    val looks = mutableListOf<Look?>()

    /** Every list of overlays the session handed the platform, in order. */
    val overlays = mutableListOf<List<CameraOverlay>>()

    override fun setOverlays(overlays: List<CameraOverlay>) {
        this.overlays.add(overlays)
    }

    override fun setLook(look: Look?) {
        looks += look
    }

    /** Every inset the session handed the platform, in order. */
    val insets = mutableListOf<RecordingInset?>()

    /** Whether the platform asks for the open camera to open again for an inset. */
    var reopensForInset = false

    override fun setRecordingInset(inset: RecordingInset?): Boolean {
        insets += inset
        return reopensForInset && inset != null
    }

    /** The microphone sound is streamed from, which a test sets; none by default. */
    override var microphone: MicrophoneSource? = null

    /** Every background the session handed the platform, in order. */
    val backgrounds = mutableListOf<CameraBackground?>()

    override fun setBackground(background: CameraBackground?) {
        backgrounds += background
    }

    override fun permissionStatus(permission: Permission): StateFlow<PermissionStatus> =
        permissions.getValue(permission)

    override fun open(
        camera: CameraInfo,
        format: CameraFormat?,
        callback: CameraCallback,
    ): PendingOpen = FakeOpen(camera, format, callback, pendingPreview).also { opens += it }

    /** Unplugs [camera]. */
    fun unplug(camera: CameraInfo) {
        cameraList.value -= camera
    }

    /** Plugs [camera] back in. */
    fun plugIn(camera: CameraInfo) {
        cameraList.value += camera
    }

    companion object {
        /** A phone's back camera: an ultra-wide, a main lens and a 3x telephoto. */
        val BACK = CameraInfo(
            id = CameraId("0"),
            facing = CameraFacing.BACK,
            name = null,
            lenses = listOf(CameraLens(0.5f), CameraLens(1f), CameraLens(3f)),
            formats = listOf(
                CameraFormat(Resolution(4032, 3024), listOf(15f..30f, 30f..30f)),
                CameraFormat(Resolution(3840, 2160), listOf(30f..30f, 60f..60f)),
            ),
        )

        /** A phone's front camera, with one lens. */
        val FRONT = CameraInfo(
            id = CameraId("1"),
            facing = CameraFacing.FRONT,
            name = null,
            lenses = listOf(CameraLens(1f)),
            formats = listOf(CameraFormat(Resolution(1920, 1080), listOf(15f..30f))),
        )

        /** A USB webcam: one lens that can't zoom, and two formats. */
        val WEBCAM = CameraInfo(
            id = CameraId("usb-046d:0825"),
            facing = CameraFacing.EXTERNAL,
            name = "USB webcam",
            lenses = listOf(CameraLens(1f)),
            formats = listOf(
                CameraFormat(Resolution(1280, 720), listOf(30f..30f)),
                CameraFormat(Resolution(640, 480), listOf(30f..30f)),
            ),
        )

        /** Everything a phone's back camera can do. */
        val PHONE_CAPABILITIES = CameraCapabilities(
            photo = Capability.Supported(Unit),
            video = Capability.Supported(Unit),
            audio = Capability.Supported(Unit),
            zoomRatio = Capability.Supported(SupportedRange(0.5f..10f, 0f)),
            exposureCompensation = Capability.Supported(SupportedRange(-2f..2f, 1f / 3)),
        )

        /** A webcam's: no zoom or exposure compensation, and no microphone. */
        val WEBCAM_CAPABILITIES = CameraCapabilities(
            photo = Capability.Supported(Unit),
            video = Capability.Supported(Unit),
            audio = Capability.Unsupported,
            zoomRatio = Capability.Unsupported,
            exposureCompensation = Capability.Unsupported,
        )
    }
}

/** One open the session asked the fake for, which a test answers. */
internal class FakeOpen(
    /** The camera asked for. */
    val camera: CameraInfo,
    /** The format asked for, or null for the platform's choice. */
    val format: CameraFormat?,
    /** Where the test's answers go. */
    val callback: CameraCallback,
    /** What the open shows from its start, or null for nothing until it opens. */
    override val preview: CameraPreview? = null,
) : PendingOpen {
    /** How many times the session gave up on this open. */
    var cancels = 0
        private set

    override fun cancel() {
        cancels++
    }

    /**
     * Opens the camera, handing the session a camera that counts its closes and streams to
     * [preview].
     */
    fun succeed(
        format: CameraFormat = this.format ?: camera.formats.first(),
        capabilities: CameraCapabilities = FakeCameraProvider.PHONE_CAPABILITIES,
        preview: CameraPreview? = null,
        capture: CameraCapture? = null,
        control: CameraControl? = null,
        frames: FrameSource? = null,
        processing: PictureProcessing? = null,
        ar: PlatformAr? = null,
    ): FakeOpenedCamera = FakeOpenedCamera(preview, capture, control, frames, processing, ar)
        .also { callback.onOpened(it, format, capabilities) }

    /** Fails the open, or the open camera. */
    fun fail(failure: CameraFailure) = callback.onFailed(failure)
}

/** A camera the fake opened, which counts how often the session closes it. */
internal class FakeOpenedCamera(
    /** What it streams, or null for nothing. */
    override val preview: CameraPreview? = null,
    /** What it captures, or null for nothing. */
    override val capture: CameraCapture? = null,
    /** Its controls, or null for none. */
    override val cameraControl: CameraControl? = null,
    /** Its frames for analysis, or null for none. */
    override val frames: FrameSource? = null,
    /** How the session processes its photo modes' pictures, or null where the camera does. */
    override val pictureProcessing: PictureProcessing? = null,
    /** Its AR, or null for none. */
    override val ar: PlatformAr? = null,
) : OpenedCamera {
    /** How many times it was closed; exactly once is right. */
    var closes = 0
        private set

    override fun close() {
        closes++
    }
}
