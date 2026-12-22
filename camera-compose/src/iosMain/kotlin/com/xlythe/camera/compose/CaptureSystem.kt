@file:OptIn(ExperimentalForeignApi::class)

package com.xlythe.camera.compose

import kotlinx.cinterop.ExperimentalForeignApi
import platform.CoreVideo.CVPixelBufferRef
import kotlin.math.PI
import kotlin.math.atan
import kotlin.math.tan

/**
 * The part of AVFoundation the iOS cameras use, in plain values and calls: [AvfCaptureSystem] is
 * AVFoundation itself, and the tests stand a fake in its place. The simulator has no camera, so
 * this is what lets the mapping and the session's lifecycle run there, from discovery through
 * interruptions and errors, with nothing of AVFoundation's in between but these calls.
 */
internal interface CaptureSystem {
    /** The cameras AVFoundation lists now, in its own order. */
    fun devices(): List<CaptureDevice>

    /** AVFoundation's authorization status for [permission]'s media type, as its raw value. */
    fun authorizationStatus(permission: Permission): Long

    /**
     * Tells [listener] of cameras coming and going and of the app becoming active, until the
     * result is closed.
     */
    fun watch(listener: SystemListener): AutoCloseable

    /**
     * A capture session for the camera AVFoundation names [uniqueId], to stream [format] or, where
     * that's null, the session's own choice, which reports to [events] until it's released; with
     * [inset], a multi-camera session that streams that camera beside it too, as
     * [CaptureControl.insetFrames] gives. Null where AVFoundation has no such camera now. Called
     * on the session queue only.
     */
    fun newSession(
        uniqueId: String,
        format: DeviceFormat?,
        events: SessionEvents,
        inset: String? = null,
    ): CaptureControl?

    /**
     * The cameras, by unique id, that a multi-camera session can stream beside the camera
     * [uniqueId] names: none where the device runs one camera at a time.
     */
    fun insetPartners(uniqueId: String): List<String> = emptyList()
}

/** A second camera's frames, streamed beside the open camera's in a multi-camera session. */
internal interface InsetFrames {
    /**
     * Starts handing [listener] the second camera's frames, BGRA, as its sensor reads them,
     * unmirrored, as the open camera's come, on a queue of their own, until [stop].
     */
    fun start(listener: (CVPixelBufferRef) -> Unit)

    /** Stops handing frames over. */
    fun stop()
}

/** What happens to the system's cameras and the app, as [CaptureSystem.watch] tells it. */
internal interface SystemListener {
    /** A camera came or went; [gone] is the unique ID of one that went, where the system says. */
    fun onDevicesChanged(gone: String?)

    /** The app became active, as it does again once the system's permission prompt is answered. */
    fun onActive()
}

/** What a running capture session reports, from whichever thread AVFoundation posts it on. */
internal interface SessionEvents {
    /**
     * The system stopped the session, for AVFoundation's interruption reason [reason], or for a
     * reason it didn't say where that's null.
     */
    fun onInterrupted(reason: Long?)

    /** The system gave the session back. */
    fun onInterruptionEnded()

    /** The session stopped with AVFoundation's error [code]. */
    fun onRuntimeError(code: Long)
}

/** One capture session, driven from the session queue only. */
internal interface CaptureControl {
    /** Adds the camera to the session, in its format, and says how that went. */
    fun configure(): Configuration

    /** Starts the session running, and returns once it runs or has failed to. */
    fun startRunning()

    /**
     * Stops the session running, keeping it as it's configured, so another session can take the
     * camera, as AR's does, and returns once it has stopped.
     */
    fun stopRunning()

    /** Whether the session is running. */
    val isRunning: Boolean

    /** Whether the system has stopped the session for a while. */
    val isInterrupted: Boolean

    /**
     * A preview layer showing the session's frames, mirrored if [mirrored] says and turned with
     * the device if [turnsWithDevice] says, on the main thread. It lasts until released, whatever
     * happens to the session.
     */
    fun previewLayer(mirrored: Boolean, turnsWithDevice: Boolean): PreviewLayer

    /** What takes the session's pictures, once it's configured; null where it takes none. */
    val photos: PhotoOutput?
        get() = null

    /**
     * The format the camera streams now, once it's configured, which moves with the session's
     * preset as Live Photos turn on and off; null where it never moves.
     */
    val activeFormat: DeviceFormat?
        get() = null

    /** Whether the device has a microphone a recording can take sound from. */
    val hasMicrophone: Boolean
        get() = false

    /**
     * Adds what a recording takes the camera's frames from, and the microphone's sound where
     * [audio] says, to the session until they're closed. Null where the session takes none.
     */
    fun recordingOutputs(audio: Boolean): RecordingOutputs? = null

    /** Stops the session, stops listening to it and lets go of the camera. */
    fun release()

    /**
     * The camera's settings for the shared controls, on the scale where [mainLensFactor], its
     * wide lens's zoom factor, is a zoom ratio of 1.
     */
    fun settings(mainLensFactor: Double): DeviceSettings

    /** Where the session's frames come out for analysis, or null where it gives none. */
    val frameOutput: FrameOutput?
        get() = null

    /**
     * The angle of view across the longer side of the camera's frames, in degrees, as its zoom
     * stands now, or null where the camera doesn't say. Frames for analysis are the whole
     * format's, so the viewfinder's crop doesn't narrow it.
     */
    fun fieldOfView(): Float? = null

    /**
     * Where the session's frames come out for the preview a look draws, or null where it gives
     * none, and so draws no look.
     */
    val effectFrames: EffectFrames?
        get() = null

    /** The second camera's frames where the session streams one beside this, or null. */
    val insetFrames: InsetFrames?
        get() = null
}

/** The angle of view, in degrees, of a lens [degrees] wide once zoomed [zoomFactor] times. */
internal fun zoomedFieldOfView(degrees: Float, zoomFactor: Double): Float =
    (2 * atan(tan(degrees * PI / 360) / zoomFactor.coerceAtLeast(1.0)) * 180 / PI).toFloat()

/** How adding a camera to a session went. */
internal sealed interface Configuration {
    /** The camera streams [format], and takes the zoom factors and exposure biases given. */
    class Done(
        /** The format the camera is in now. */
        val format: DeviceFormat,
        /** The lowest and highest zoom factors the camera takes in it, where 1 is its widest. */
        val zoomFactors: ClosedFloatingPointRange<Double>,
        /** The lowest and highest exposure target biases it takes, in EV. */
        val exposureBiases: ClosedFloatingPointRange<Float>,
    ) : Configuration

    /** AVFoundation refused, with its error [code]. */
    class Failed(
        /** AVFoundation's error code, such as AVErrorDeviceInUseByAnotherApplication. */
        val code: Long,
    ) : Configuration
}

/** One camera as AVFoundation describes it: a lens, or a group of lenses that works as one. */
internal class CaptureDevice(
    /** AVFoundation's unique ID, which stays the same across launches and reconnects. */
    val uniqueId: String,
    /** What kind of camera it is, from its device type. */
    val kind: DeviceKind,
    /** Which way it points. */
    val position: DevicePosition,
    /** The name the system gives it. */
    val name: String,
    /** The lenses a group is made of, in AVFoundation's order; empty for a single lens. */
    val constituents: List<Constituent> = emptyList(),
    /**
     * The zoom factors at which a group switches to its next lens, in increasing order: one
     * fewer than its lenses. The group's widest lens is at a zoom factor of 1.
     */
    val switchOverZoomFactors: List<Double> = emptyList(),
    /** Every format the camera can stream, in AVFoundation's order. */
    val formats: List<DeviceFormat> = emptyList(),
)

/** One lens of a group of lenses. */
internal class Constituent(
    /** AVFoundation's unique ID for the lens, which it also lists alone. */
    val uniqueId: String,
    /** What kind of lens it is. */
    val kind: DeviceKind,
)

/** One of a camera's formats, as AVFoundation lists it. */
internal class DeviceFormat(
    /** Where it is in the camera's list of formats, to find it there again. */
    val index: Int,
    /** The width of each frame, in the sensor's orientation. */
    val width: Int,
    /** The height of each frame, in the sensor's orientation. */
    val height: Int,
    /** Core Video's pixel format, a four-character code such as '420f'. */
    val pixelFormat: Long,
    /** The frame rate ranges it streams at, in frames per second. */
    val frameRates: List<ClosedFloatingPointRange<Float>>,
)

/** What kind of camera an AVFoundation device type says a device is. */
internal enum class DeviceKind {
    /** A built-in wide-angle lens, the main lens of every iPhone and iPad. */
    WIDE_ANGLE,

    /** A built-in ultra-wide lens. */
    ULTRA_WIDE,

    /** A built-in telephoto lens. */
    TELEPHOTO,

    /** A wide-angle and a telephoto lens that work as one camera. */
    DUAL,

    /** An ultra-wide and a wide-angle lens that work as one camera. */
    DUAL_WIDE,

    /** An ultra-wide, a wide-angle and a telephoto lens that work as one camera. */
    TRIPLE,

    /** A camera plugged in, such as a USB camera on an iPad. */
    EXTERNAL,

    /** An iPhone used as a camera through Continuity Camera. */
    CONTINUITY,

    /** A device type this library doesn't list. */
    OTHER,
}

/** Which way AVFoundation says a device points. */
internal enum class DevicePosition {
    /** Away from the user. */
    BACK,

    /** Towards the user. */
    FRONT,

    /** Neither, as far as AVFoundation knows, as for a camera plugged in. */
    UNSPECIFIED,
}

/** Runs blocks one at a time, in the order they're queued. */
internal fun interface SerialQueue {
    /** Queues [block], and returns at once. */
    fun async(block: () -> Unit)
}
