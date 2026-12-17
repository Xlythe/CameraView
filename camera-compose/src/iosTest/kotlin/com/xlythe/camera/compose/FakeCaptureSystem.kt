@file:OptIn(ExperimentalForeignApi::class)

package com.xlythe.camera.compose

import kotlinx.cinterop.ExperimentalForeignApi
import platform.AVFoundation.AVAuthorizationStatusAuthorized
import platform.CoreVideo.CVPixelBufferRef

/**
 * AVFoundation as a test wants it: cameras the test lists, authorization it sets, and sessions
 * that do what it says and record what they're asked, so every path of the iOS cameras runs on a
 * simulator with no camera.
 */
internal class FakeCaptureSystem(
    /** The cameras AVFoundation lists, which a test changes as it plugs them in and out. */
    var devices: List<CaptureDevice> = emptyList(),
) : CaptureSystem {
    /** AVFoundation's raw authorization status for each permission, granted until a test says. */
    val authorization = mutableMapOf(
        Permission.CAMERA to AVAuthorizationStatusAuthorized,
        Permission.MICROPHONE to AVAuthorizationStatusAuthorized,
    )

    /** Who is watching now, if anyone. */
    var listener: SystemListener? = null
        private set

    /** How many watches have been closed. */
    var unwatches = 0
        private set

    /** Every session asked for, in order. */
    val sessions = mutableListOf<FakeControl>()

    /** How the next session's configuration goes: done in its device's first format by default. */
    var nextConfiguration: ((CaptureDevice, DeviceFormat?) -> Configuration)? = null

    /** What the next session does as it starts, where a test needs more than running. */
    var nextStart: ((FakeControl) -> Unit)? = null

    /** Whether the device has a microphone, as a phone does until a test says. */
    var hasMicrophone = true

    /**
     * Makes each session's shared video output, or null for sessions that give no frames for
     * analysis and take no recording.
     */
    var nextVideo: (() -> SharedVideoOutput)? = null

    /** The angle of view each session's camera says it has at no zoom, or null for none. */
    var angleOfView: Float? = null

    override fun devices(): List<CaptureDevice> = devices

    override fun authorizationStatus(permission: Permission): Long =
        authorization.getValue(permission)

    override fun watch(listener: SystemListener): AutoCloseable {
        this.listener = listener
        return AutoCloseable {
            this.listener = null
            unwatches++
        }
    }

    /**
     * The cameras, by unique id, each camera can stream beside it in one session: none until a
     * test says, as on a device that runs one camera at a time.
     */
    val partners = mutableMapOf<String, List<String>>()

    override fun insetPartners(uniqueId: String): List<String> = partners[uniqueId].orEmpty()

    override fun newSession(
        uniqueId: String,
        format: DeviceFormat?,
        events: SessionEvents,
        inset: String?,
    ): CaptureControl? {
        val device = devices.firstOrNull { it.uniqueId == uniqueId } ?: return null
        val configuration = nextConfiguration?.invoke(device, format)
            ?: Configuration.Done(
                format ?: device.formats.first(),
                zoomFactors = 1.0..1.0,
                exposureBiases = 0f..0f)
        return FakeControl(
            device, format, events, configuration, nextStart, hasMicrophone, nextVideo?.invoke(),
            angleOfView,
        ).also {
            it.inset = inset?.let(::FakeInsetFrames)
            sessions += it
        }
    }
}

/** A capture session that does what its test says. */
internal class FakeControl(
    /** The camera it was made for. */
    val device: CaptureDevice,
    /** The format it was asked to open in, or null for its own choice. */
    val format: DeviceFormat?,
    /** Where it reports, as AVFoundation's notifications would. */
    val events: SessionEvents,
    /** How configuring goes. */
    private val configuration: Configuration,
    /** What starting does, or null to run. */
    private val onStart: ((FakeControl) -> Unit)?,
    /** Whether the device has a microphone. */
    override val hasMicrophone: Boolean = true,
    /** Its one video data output, or null where it has none. */
    val video: SharedVideoOutput? = null,
    /** The angle of view its camera says it has at no zoom, or null for none. */
    private val angleOfView: Float? = null,
) : CaptureControl {
    /** How far the camera is zoomed, as AVFoundation's zoom factor. */
    var zoomFactor = 1.0

    override fun fieldOfView(): Float? = angleOfView?.let { zoomedFieldOfView(it, zoomFactor) }

    /** How many times it was configured. */
    var configures = 0
        private set

    /** How many times it was started. */
    var starts = 0
        private set

    /** How many times it was released. */
    var releases = 0
        private set

    override var isRunning = false

    override var isInterrupted = false

    /** The format it streams now, where a test moves it as Live Photos would; null where it never moves. */
    override var activeFormat: DeviceFormat? = null

    override fun configure(): Configuration {
        configures++
        return configuration
    }

    override fun startRunning() {
        starts++
        val start = onStart
        if (start == null) isRunning = true else start(this)
    }

    /** How many times it was stopped while configured. */
    var stops = 0
        private set

    override fun stopRunning() {
        stops++
        isRunning = false
    }

    /** Every preview layer made of it, in order. */
    val layers = mutableListOf<FakePreviewLayer>()

    override fun previewLayer(mirrored: Boolean, turnsWithDevice: Boolean): PreviewLayer {
        val facing =
            if (device.position == DevicePosition.FRONT) CameraFacing.FRONT else CameraFacing.BACK
        return FakePreviewLayer(facing, mirrored, turnsWithDevice).also { layers += it }
    }

    override fun release() {
        releases++
        isRunning = false
        video?.close()
    }

    override val frameOutput: FrameOutput?
        get() = video

    override val effectFrames: EffectFrames?
        get() = video

    /** The second camera's frames, where the session was made for two. */
    var inset: FakeInsetFrames? = null

    override val insetFrames: InsetFrames?
        get() = inset

    override fun recordingOutputs(audio: Boolean): RecordingOutputs? {
        val video = video ?: return null
        val outputs = SharedRecordingOutputs(video)
        if (outputs.isAdded) return outputs
        outputs.close()
        return null
    }

    /** The settings the provider took for the shared controls, once it has. */
    var settings: FakeDeviceSettings? = null
        private set

    override fun settings(mainLensFactor: Double): DeviceSettings {
        val done = configuration as? Configuration.Done
        return FakeDeviceSettings(
            zoomFactors = done?.zoomFactors ?: 1.0..1.0,
            mainLensFactor = mainLensFactor,
            exposureBiases = done?.exposureBiases ?: 0f..0f,
        ).also { settings = it }
    }
}

/** A queue a test runs by hand, to choose what happens before what. */
internal class ManualQueue : SerialQueue {
    /** The blocks queued and not yet run. */
    private val pending = ArrayDeque<() -> Unit>()

    override fun async(block: () -> Unit) {
        pending.addLast(block)
    }

    /** Runs everything queued, and everything that queues in turn. */
    fun runAll() {
        while (pending.isNotEmpty()) pending.removeFirst()()
    }

    /** Whether anything is waiting to run. */
    val isIdle: Boolean
        get() = pending.isEmpty()
}

/** What a provider reported about one open, in order. */
internal class RecordingCallback : CameraCallback {
    /** Each report, as a short description a test compares. */
    val reports = mutableListOf<Any>()

    /** The camera it opened, once it has. */
    var opened: OpenedCamera? = null
        private set

    /** The format it opened in. */
    var format: CameraFormat? = null
        private set

    /** What the camera could do as it opened. */
    var capabilities: CameraCapabilities? = null
        private set

    override fun onOpened(
        camera: OpenedCamera,
        format: CameraFormat,
        capabilities: CameraCapabilities,
    ) {
        opened = camera
        this.format = format
        this.capabilities = capabilities
        reports += OPENED
    }

    override fun onCapabilitiesChanged(capabilities: CameraCapabilities) {
        reports += capabilities
    }

    override fun onFormatChanged(format: CameraFormat) {
        this.format = format
        reports += format
    }

    override fun onInterrupted(reason: InterruptionReason) {
        reports += reason
    }

    override fun onInterruptionEnded() {
        reports += INTERRUPTION_ENDED
    }

    override fun onFailed(failure: CameraFailure) {
        reports += failure
    }

    companion object {
        /** Reported as the camera opens. */
        const val OPENED = "opened"

        /** Reported as an interruption ends. */
        const val INTERRUPTION_ENDED = "interruption ended"
    }
}

/** Cameras as AVFoundation describes some real devices, for the tests to list. */
internal object Devices {
    /** A 4:3 photo format and a 16:9 video one, in two pixel formats each, as an iPhone lists. */
    fun phoneFormats(): List<DeviceFormat> = listOf(
        DeviceFormat(0, 1920, 1080, VIDEO_RANGE_420, listOf(1f..30f)),
        DeviceFormat(1, 1920, 1080, FULL_RANGE_420, listOf(1f..30f)),
        DeviceFormat(2, 1920, 1080, FULL_RANGE_420, listOf(1f..60f)),
        DeviceFormat(3, 4032, 3024, VIDEO_RANGE_420, listOf(1f..30f)),
        DeviceFormat(4, 4032, 3024, FULL_RANGE_420, listOf(1f..30f)),
    )

    /** A single built-in lens. */
    fun lens(
        id: String,
        kind: DeviceKind,
        position: DevicePosition = DevicePosition.BACK,
        name: String = "$position $kind",
    ) = CaptureDevice(id, kind, position, name, formats = phoneFormats())

    /** A group of the lenses given, switching at [switchOver]. */
    fun group(
        id: String,
        kind: DeviceKind,
        lenses: List<CaptureDevice>,
        switchOver: List<Double>,
        name: String = "Back $kind",
    ) = CaptureDevice(
        id, kind, DevicePosition.BACK, name,
        constituents = lenses.map { Constituent(it.uniqueId, it.kind) },
        switchOverZoomFactors = switchOver,
        formats = phoneFormats())

    /** A phone's back ultra-wide lens. */
    val ultraWide = lens("uw", DeviceKind.ULTRA_WIDE)

    /** A phone's back wide-angle lens, its main one. */
    val wide = lens("w", DeviceKind.WIDE_ANGLE)

    /** A phone's back telephoto lens. */
    val tele = lens("t", DeviceKind.TELEPHOTO)

    /** A phone's front camera. */
    val front = lens("f", DeviceKind.WIDE_ANGLE, DevicePosition.FRONT, "Front Camera")

    /** A USB camera plugged into an iPad. */
    val usb = CaptureDevice(
        "usb", DeviceKind.EXTERNAL, DevicePosition.UNSPECIFIED, "USB Camera",
        formats = listOf(DeviceFormat(0, 1280, 720, VIDEO_RANGE_420, listOf(5f..30f))))

    /**
     * What AVFoundation lists on a phone with three back lenses, a 3x telephoto among them, in
     * its order: every group, then every lens.
     */
    val threeLensPhone = listOf(
        group("triple", DeviceKind.TRIPLE, listOf(ultraWide, wide, tele), listOf(2.0, 6.0)),
        group("dualWide", DeviceKind.DUAL_WIDE, listOf(ultraWide, wide), listOf(2.0)),
        group("dual", DeviceKind.DUAL, listOf(wide, tele), listOf(3.0)),
        ultraWide, wide, tele, front,
    )
}

/** A second camera's frames, which a test hands over itself. */
internal class FakeInsetFrames(
    /** The second camera's unique id. */
    val uniqueId: String,
) : InsetFrames {
    /** Who takes the frames now, if anyone. */
    var listener: ((CVPixelBufferRef) -> Unit)? = null
        private set

    override fun start(listener: (CVPixelBufferRef) -> Unit) {
        this.listener = listener
    }

    override fun stop() {
        listener = null
    }
}
