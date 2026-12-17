package com.xlythe.camera.compose

import kotlinx.coroutines.flow.StateFlow

/**
 * A platform's cameras, which each platform's implementation provides and [CameraSession] drives.
 * It reports what the platform says and keeps no session state of its own: which open is still
 * wanted, what to release and what an app sees are the session's, so every platform behaves the
 * same way.
 */
internal interface CameraProvider {
    /**
     * The cameras the system has now, updated as they come and go. A lens the platform also
     * offers as a camera of its own is listed only in its camera's [CameraInfo.lenses].
     */
    val cameras: StateFlow<List<CameraInfo>>

    /** Where [permission] stands now, updated as it changes. */
    fun permissionStatus(permission: Permission): StateFlow<PermissionStatus>

    /**
     * Starts opening [camera], in [format] or, where that's null, in a format of the platform's
     * choosing. Returns at once and reports to [callback], from any thread: [CameraCallback.onOpened]
     * or [CameraCallback.onFailed] once, and then any of the others until the camera is closed.
     * It never throws; a platform error is a [CameraCallback.onFailed].
     */
    fun open(camera: CameraInfo, format: CameraFormat?, callback: CameraCallback): PendingOpen

    /**
     * The system's shared photo and video library, for [MediaDestination.Library], or null where
     * this platform's implementation doesn't reach it yet.
     */
    val library: MediaLibrary?
        get() = null

    /**
     * The microphone [streamAudio] streams from, or null where the device has none: the one a
     * recording would use.
     */
    val microphone: MicrophoneSource?
        get() = null

    /**
     * Grades the frames of the open camera, and of every camera opened after, with [look] from
     * the next frame on, or shows the camera's own colours again for null: in the preview and the
     * captures alike, never in analysis. Where a camera can't, its [CameraCapabilities.look] says
     * so and its frames go on as the camera gives them. Called from the session's loop, with the
     * look the app last set; a platform that doesn't grade yet ignores it.
     */
    fun setLook(look: Look?) {}

    /**
     * Draws [overlays] over the frames of the open camera, and of every camera opened after, the
     * first at the bottom, from the next frame on, or none for an empty list: in the preview and
     * the captures alike, at the same place in each, never in analysis. Where a camera can't, its
     * [CameraCapabilities.overlays] says so. Called from the session's loop, with the overlays the
     * app last set; a platform that doesn't draw them yet ignores them.
     */
    fun setOverlays(overlays: List<CameraOverlay>) {}

    /**
     * Streams [inset]'s camera beside the open camera, and every camera opened after that lists
     * it in [CameraCapabilities.recordingInset], and draws it into their frames from the next
     * frame on, over the look and under the overlays: in the preview and the captures alike, at
     * the same place in each. Null takes it off and lets the second camera go. Called from the
     * session's loop, with the inset the app last set; a platform that doesn't draw one yet
     * ignores it.
     *
     * Says whether the open camera must open again to stream it, as on a platform that runs two
     * cameras only in a session made for both; the session then opens it again.
     */
    fun setRecordingInset(inset: RecordingInset?): Boolean = false

    /**
     * Draws [background] behind the people in the frames of the open camera, and of every camera
     * opened after, from the next frame on, or the camera's own background again for null: under
     * the look and the overlays, in the preview and the captures alike, never in analysis. Where
     * a camera can't, its [CameraCapabilities.background] says so. Called from the session's
     * loop, with the background the app last set; a platform that doesn't draw one ignores it.
     *
     * Every platform's renderer draws the session's effects in the same order, which is what
     * makes a capture match the preview on each: the background behind the people, by the
     * segmenter's matte, as [behindPerson] mixes a pixel; then the look over all of it, as
     * [LookTable] grades a colour; then a [RecordingInset]'s camera, in its own colours; then the
     * overlays on top, where [overlayPlacement] puts them.
     */
    fun setBackground(background: CameraBackground?) {}
}

/** An open that hasn't reported yet. */
internal fun interface PendingOpen {
    /**
     * Gives up on the open. The platform may still report [CameraCallback.onOpened] afterwards,
     * where it can't stop an open already under way; the session closes that camera at once.
     */
    fun cancel()

    /**
     * What the camera will stream once open, where the platform can't open it until that is on
     * screen, as Android's CameraView opens only once its surface exists: the session shows it
     * from the start of the open. Null where the platform opens without one, which then hands its
     * preview over with the opened camera.
     */
    val preview: CameraPreview?
        get() = null
}

/** A camera the platform has opened, which the session releases exactly once. */
internal fun interface OpenedCamera {
    /** Closes the camera and releases everything it holds. */
    fun close()

    /**
     * What the camera streams to a viewfinder, or null where the platform has nothing to show
     * there, so a viewfinder stays empty. The session stops showing it before it closes the camera.
     */
    val preview: CameraPreview?
        get() = null

    /**
     * Where the camera's frames come from for analysis, or null where the platform has none to
     * give. The session stops taking them before it closes the camera.
     */
    val frames: FrameSource?
        get() = null

    /**
     * What the camera captures, or null where the platform's implementation doesn't capture
     * yet, so every capture fails as [CaptureFailure.NotImplemented]. Closing the camera ends a
     * recording under way as [PlatformRecording.stop] does, keeping what it recorded.
     */
    val capture: CameraCapture?
        get() = null

    /**
     * The camera's controls, or null where the platform's implementation doesn't set them yet,
     * so every control fails as [ControlFailure.NotImplemented].
     */
    val cameraControl: CameraControl?
        get() = null

    /**
     * What the session processes a [PhotoMode]'s pictures with, on a platform that leaves the
     * modes to it, or null where the platform's own processing runs them, as Android's does.
     */
    val pictureProcessing: PictureProcessing?
        get() = null

    /**
     * The platform's AR on this camera, or null where its implementation has none, so
     * [CameraSession.runAr] refuses. Its capabilities say whether the device can run it.
     */
    val ar: PlatformAr?
        get() = null
}

/**
 * What a platform reports about one open. Callbacks may come on any thread and may come after
 * the session has given up on the open or closed the camera; the session ignores those.
 */
internal interface CameraCallback {
    /** The camera opened in [format], and can do what [capabilities] say there. */
    fun onOpened(camera: OpenedCamera, format: CameraFormat, capabilities: CameraCapabilities)

    /** What the open camera can do has changed, as it does when its combination changes. */
    fun onCapabilitiesChanged(capabilities: CameraCapabilities)

    /**
     * The open camera streams in [format] now, as iOS's does while its session moves to the
     * photo preset for Live Photos. A platform whose format never moves once open never calls it.
     */
    fun onFormatChanged(format: CameraFormat) = Unit

    /** The system has stopped the camera for [reason], and will give it back. */
    fun onInterrupted(reason: InterruptionReason)

    /** The system has given the camera back. */
    fun onInterruptionEnded()

    /** The open failed, or the open camera stopped for good. */
    fun onFailed(failure: CameraFailure)
}
