package com.xlythe.camera.compose

import androidx.compose.runtime.Stable
import androidx.compose.ui.geometry.Offset
import com.xlythe.camera.compose.photo.ArgbPicture
import com.xlythe.camera.compose.photo.PanoramaStitcher
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.buffer
import kotlinx.coroutines.flow.channelFlow
import kotlinx.coroutines.flow.launchIn
import kotlinx.coroutines.flow.onEach
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.selects.select
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlin.concurrent.atomics.ExperimentalAtomicApi
import kotlin.math.roundToInt
import kotlin.time.TimeSource

/**
 * Opens one camera at a time and says where it stands, for a [Viewfinder] to show, and takes its
 * pictures and recordings, and sets its controls: zoom, focus, exposure, the torch and its lens.
 * Get one from [rememberCameraSession], which holds it for as long as it stays in the composition
 * and closes its camera, once, as it leaves.
 *
 * ```
 * val session = rememberCameraSession()
 * val cameras by session.cameras.collectAsState()
 * val camera = cameras.firstOrNull { it.facing == CameraFacing.BACK }
 * LaunchedEffect(camera) { if (camera != null) session.open(camera.id) }
 * Viewfinder(session, Modifier.fillMaxSize())
 * // From a button, in a coroutine:
 * val picture = session.takePicture(MediaDestination.Library)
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
    /** The clock a recording's duration is counted on: the system's, except in tests. */
    private val timeSource: TimeSource = TimeSource.Monotonic,
    /** Where captures are written, with the platform's shared library. */
    private val io: MediaIo = MediaIo(library = provider.library),
    /** Where a photo mode's pictures are processed: off the caller's thread, except in tests. */
    private val processor: CoroutineDispatcher = Dispatchers.Default,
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

    /**
     * Held by whatever takes the camera's frames, [analyzeFrames] or a panorama, from starting
     * them until it has closed them, since a camera streams them to one taker and a late close
     * from one would stop the next's.
     */
    internal val frameUse = Mutex()

    /** Shares the open camera's frames among every [analyzeFrames] call at once. */
    internal val frameHub = FrameHub(scope, frameSource, frameUse)

    /**
     * The open the session is on, whose callbacks it takes, or null when it's on none. Every
     * other open's callbacks are late. The loop's alone.
     */
    private var current: Attempt? = null

    /**
     * Where recordings run: on the session's dispatcher, but not in its job, so a recording
     * outlives the session's end long enough to finish the file the camera's closing ends it in.
     */
    private val recordings = CoroutineScope(scope.coroutineContext + SupervisorJob())

    /** Captures waiting for [still] to finish, in the order asked. The loop's alone. */
    private val waiting = ArrayDeque<CaptureRequest>()

    /**
     * The picture or burst being taken, or the recording being started, which the next capture
     * waits for. The loop's alone.
     */
    private var still: CaptureRequest? = null

    /** The recording that has started and not yet ended. The loop's alone. */
    private var recording: CaptureRequest? = null

    /** AR while it runs on the open camera, from [runAr]. The loop's alone. */
    private var arRun: ArRun? = null

    /** Written by the loop only. */
    private val mutableControls = MutableStateFlow(CameraControls())

    /**
     * What the open camera's controls are set to: each camera opens at the defaults
     * [CameraControls] lists, and each changes as a setter here returns. With no camera open,
     * the defaults.
     */
    public val controls: StateFlow<CameraControls> = mutableControls.asStateFlow()

    /** Written by [setLook] only. */
    private val mutableLook = MutableStateFlow<Look?>(null)

    /**
     * The look the session draws into the preview, the pictures and the recordings, as
     * [setLook] last set it, or null for the camera's own colours. It stays as the session opens
     * other cameras.
     */
    public val look: StateFlow<Look?> = mutableLook.asStateFlow()

    /** Written by [setOverlays] only. */
    private val mutableOverlays = MutableStateFlow<List<CameraOverlay>>(emptyList())

    /**
     * The overlays the session draws over the preview, the pictures and the recordings, as
     * [setOverlays] last set them, bottom first. They stay as the session opens other cameras.
     */
    public val overlays: StateFlow<List<CameraOverlay>> = mutableOverlays.asStateFlow()

    /** Written by [setRecordingInset] only. */
    private val mutableRecordingInset = MutableStateFlow<RecordingInset?>(null)

    /**
     * The second camera the session draws into the preview and the recordings, as
     * [setRecordingInset] last set it, or null for none. It stays as the session opens other
     * cameras.
     */
    public val recordingInset: StateFlow<RecordingInset?> = mutableRecordingInset.asStateFlow()

    /** Written by [setBackground] only. */
    private val mutableBackground = MutableStateFlow<CameraBackground?>(null)

    /**
     * The background the session draws behind the people in the preview, the pictures and the
     * recordings, as [setBackground] last set it, or null for the camera's own. It stays as the
     * session opens other cameras.
     */
    public val background: StateFlow<CameraBackground?> = mutableBackground.asStateFlow()

    /**
     * Takes the setters one at a time, in the order they're called, so the camera ends on the
     * last value asked for and [controls] says the same. [focusAt] isn't one: a new point
     * replaces one still focusing rather than waiting for it.
     */
    private val settings = Mutex()

    /**
     * The controls being set on the camera, which its closing or being interrupted stops where
     * they may be stopped. The loop's alone.
     */
    private val controlling = mutableSetOf<ControlRequest>()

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
     * Runs the open camera in AR while [block] runs, handing it the [ArSession] that finds
     * surfaces, keeps anchors and measures depth. The viewfinder shows AR's frames meanwhile, in
     * the same frame coordinates, and everything else the camera does is unavailable for
     * [UnavailableReason.Combination], as its capabilities say; both come back as this returns.
     *
     * ```
     * if (capabilities.ar is Capability.Supported) {
     *     LaunchedEffect(session) {
     *         session.runAr { ar ->
     *             ar.frame.collect { frame -> anchors = frame?.anchors.orEmpty() }
     *         }
     *     }
     * }
     * ```
     *
     * It returns once [block] does, or once AR ends on its own, as when the camera closes or the
     * platform loses it, which cancels [block] and leaves [ArSession.tracking] at
     * [ArTracking.STOPPED]. It rethrows what [block] throws.
     *
     * @throws IllegalStateException where AR can't start: no camera is open, its
     *  [CameraCapabilities.ar] isn't supported, AR already runs, or a capture is under way.
     */
    public suspend fun runAr(block: suspend (ArSession) -> Unit) {
        val run = ArRun()
        run.onStoppedByPlatform = { deliver(Event.ArStopped(run)) }
        try {
            deliver(Event.ArStart(run))
            val ar = run.started.await()
            coroutineScope {
                val work = async { block(ar) }
                val ender = launch {
                    run.stopped.await()
                    work.cancel()
                }
                try {
                    work.await()
                } catch (e: CancellationException) {
                    // Only AR ending on its own returns quietly: the block's own cancellation,
                    // such as a timeout inside it, and the caller's are rethrown.
                    if (!run.stopped.isCompleted || !work.isCancelled ||
                        !currentCoroutineContext().isActive) {
                        throw e
                    }
                } finally {
                    ender.cancel()
                }
            }
        } finally {
            deliver(Event.ArEnd(run))
        }
    }

    /**
     * Takes a picture with the open camera, as [options] say, writes it to [destination] and
     * returns it. It shows what the viewfinder shows: cropped to the part of the frame it shows,
     * and for a front camera mirrored as its preview is.
     *
     * Pictures are taken one at a time, in the order they're asked for: a second waits for the
     * first. One asked for while a recording runs is taken beside it where
     * [CameraCapabilities.snapshot] allows, in the recording's settings, which may leave out the
     * flash as a burst does. Cancelling the caller gives the picture up and leaves nothing at
     * [destination].
     *
     * @throws CaptureException where the camera can't take it, as [CameraCapabilities.photo]
     *  says; where it closes or is interrupted first, or a burst is under way; or where it fails.
     */
    public suspend fun takePicture(
        destination: MediaDestination,
        options: PictureOptions = PictureOptions(),
    ): Media {
        val request = CaptureRequest(CaptureKind.PICTURE, options.flash, audio = false)
        val capture = acquire(request)
        // As it stands now the picture may go ahead, which a mode can't change during a burst.
        val mode = mutableControls.value.photoMode
        val processing = request.camera?.pictureProcessing
        try {
            return guarded(request) {
                writing {
                    if (mode != null && processing != null) {
                        io.writeFile(destination, MimeType.JPEG) { path ->
                            PhotoModePictures(capture, processing, io, processor).take(path, options, mode)
                        }
                    } else {
                        io.writeFile(destination, request.format.mimeType) { path ->
                            capture.takePicture(path, options, request.format)
                        }
                    }
                }
            }
        } finally {
            deliver(Event.CaptureDone(request))
        }
    }

    /**
     * Takes up to [count] pictures in quick succession, as [options] say, writes the picture at
     * each index, from 0, to the destination [destination] names for it, and emits each once
     * it's written. The burst starts as the flow is collected and ends after [count] pictures,
     * or sooner where the camera stops it; cancelling the collector ends it early, keeping the
     * pictures already emitted. Each picture is the one [takePicture] would take, except that
     * a camera may take a burst without the flash: there, [FlashMode.AUTO] takes each picture
     * without it, and [FlashMode.ON] fails as [CaptureFailure.Unsupported].
     *
     * The flow fails with [CaptureException] where the camera can't take a burst, as
     * [CameraCapabilities.burst] says; where a recording or another burst is under way; or where
     * the camera closes, is interrupted or fails first.
     */
    public fun takeBurst(
        count: Int,
        destination: (index: Int) -> MediaDestination,
        options: PictureOptions = PictureOptions(),
    ): Flow<Media> {
        require(count >= 1) { "A burst takes at least one picture" }
        return pictures(CaptureKind.BURST, options.flash, destination) { capture, files, request ->
            capture.takeBurst(files, count, options, request.format)
        }
    }

    /**
     * Takes one picture for each of [steps], in order, each exposed that many EV from the
     * exposure the camera meters, held to [CameraCapabilities.exposureBracket]'s range, as
     * [options] say, writes the picture at each index, from 0, to the destination [destination]
     * names for it, and emits each once it's written, as an HDR merge or a pro's bracket wants.
     * The bracket starts as the flow is collected; cancelling the collector ends it early, keeping
     * the pictures already emitted. Each picture is a JPEG, whatever [setPictureFormat] set, and
     * is taken without the flash, so [FlashMode.ON] fails as [CaptureFailure.Unsupported]. Each
     * step is given time to settle, so a bracket takes longer than a burst.
     *
     * The flow fails with [CaptureException] where the camera can't take a bracket, as
     * [CameraCapabilities.exposureBracket] says; where a recording, a burst or another bracket is
     * under way; or where the camera closes, is interrupted or fails first.
     *
     * @throws IllegalArgumentException where [steps] is empty or holds a number that isn't finite.
     */
    public fun takeExposureBracket(
        steps: List<Float>,
        destination: (index: Int) -> MediaDestination,
        options: PictureOptions = PictureOptions(),
    ): Flow<Media> {
        require(steps.isNotEmpty() && steps.all { it.isFinite() }) {
            "A bracket takes at least one step, each a number of EV: $steps"
        }
        return pictures(CaptureKind.BRACKET, options.flash, destination) { capture, files, request ->
            val range = (request.capabilities?.exposureBracket as? Capability.Supported)?.value
            capture.takeExposureBracket(
                files, steps.map { range?.fit(it) ?: it }, options,
                mutableControls.value.exposureCompensation)
        }
    }

    /**
     * Takes the pictures of a capture of [kind], with [flash], with [take] once the camera lets
     * it go ahead, into a temporary folder; writes each to the destination [destination] names
     * for its index; and emits each once it's written. Each collection is a capture of its own.
     */
    private fun pictures(
        kind: CaptureKind,
        flash: FlashMode,
        destination: (index: Int) -> MediaDestination,
        take: (CameraCapture, String, CaptureRequest) -> Flow<BurstPicture>,
    ): Flow<Media> {
        return channelFlow {
            val request = CaptureRequest(kind, flash, audio = false)
            val capture = acquire(request)
            var folder: String? = null
            try {
                guarded(request) {
                    val files = writing { io.temporaryFolder() }.also { folder = it }
                    var index = 0
                    take(capture, files, request).collect { picture ->
                        val media = writing {
                            io.copy(
                                MediaSource.File(picture.path), destination(index),
                                request.format.mimeType, picture.orientation)
                        }
                        io.deleteFile(picture.path)
                        index++
                        try {
                            send(media)
                        } catch (e: CancellationException) {
                            // Never delivered, so what the library owns of it is let go here.
                            media.close()
                            throw e
                        }
                    }
                }
            } finally {
                folder?.let { io.deleteFolder(it) }
                deliver(Event.CaptureDone(request))
            }
        }.buffer(0)
    }

    /**
     * Starts a panorama with the open camera, as [options] say, and returns it once it's taking
     * the camera's frames. The user then turns the camera on the spot, left or right, or up or
     * down; the first sizeable turn sets which way it runs, and [Panorama.progress] says how far
     * it has come and whether the turn is too fast or drifts off its line, for the app's guide.
     * [Panorama.finish] stitches what it covered into a JPEG at [destination], upright as the
     * viewfinder showed it and mirrored as its preview is; it's tagged where it was taken as
     * [PictureOptions.location] says, and its height across the turn is [PictureOptions.quality]'s
     * lines at most. The flash never fires, so [FlashMode.ON] fails as
     * [CaptureFailure.Unsupported]; the picture format set doesn't apply.
     *
     * While it runs, the camera's frames go to it alone: [analyzeFrames] is handed none until it
     * has ended. Nothing else is captured beside it. Cancelling the caller before it returns
     * gives the panorama up.
     *
     * @throws CaptureException where the camera can't take a panorama, as
     *  [CameraCapabilities.panorama] says; where a recording, a burst or another panorama is under
     *  way; or where the camera closes, is interrupted or fails before it starts.
     */
    public suspend fun startPanorama(
        destination: MediaDestination,
        options: PictureOptions = PictureOptions(),
    ): Panorama {
        val request = CaptureRequest(CaptureKind.PANORAMA, options.flash, audio = false)
        val capture = acquire(request)
        val control = PanoramaControl()
        val job = recordings.launch {
            val outcome = try {
                // Only the turn needs the camera: once it ends, what it covered is kept, whatever
                // the camera does next.
                val picture = guarded(request) { pan(request, capture, options.quality, control) }
                val media = writing {
                    io.writeFile(destination, MimeType.JPEG) { path ->
                        capture.writePanorama(picture, path, options.location)
                        MediaOrientation.NORMAL
                    }
                }
                Result.success(media)
            } catch (e: CaptureException) {
                Result.failure(e)
            } catch (e: CancellationException) {
                Result.failure(CaptureException(CaptureFailure.Cancelled, e))
            } finally {
                deliver(Event.CaptureDone(request))
            }
            control.finishWith(outcome)
        }
        control.job = job
        try {
            control.awaitStarted()
        } catch (e: CancellationException) {
            job.cancel()
            throw e
        }
        return Panorama(control)
    }

    /**
     * Hands the camera's frames to a stitcher, in the size [quality] asks for, until [control]
     * says the turn has ended, and returns what it stitched.
     *
     * @throws CaptureException where the camera hands over no frames, or none came.
     */
    private suspend fun pan(
        request: CaptureRequest,
        capture: CameraCapture,
        quality: CaptureQuality,
        control: PanoramaControl,
    ): ArgbPicture {
        val source = request.camera?.frames ?: throw CaptureException(CaptureFailure.NotImplemented)
        val stitcher = PanoramaStitcher(capture.frameFieldOfView(), quality.panoramaLines)
        frameUse.withLock {
            val failure = CompletableDeferred<Throwable>()
            val gate = FrameGate({ frame ->
                control.report(stitcher.add(frame))
                if (stitcher.complete) control.end()
            }, failure)
            val started = source.start(
                FrameOptions(FrameFormat.YUV_420, quality.panoramaFrameSide), gate)
            try {
                control.started()
                select {
                    control.ending.onAwait {}
                    failure.onAwait { throw CaptureException(CaptureFailure.SystemError(0), it) }
                }
            } finally {
                withContext(NonCancellable) {
                    started.close()
                    gate.close()
                }
            }
        }
        return withContext(processor) { stitcher.stitch() }
            ?: throw CaptureException(CaptureFailure.SystemError(0))
    }

    /**
     * Starts recording a video with the open camera, as [options] say, into [destination], and
     * returns the recording once it has started. It shows what the viewfinder shows, as
     * [takePicture] does. See [Recording] for how it ends.
     *
     * One recording runs at a time. It starts once any picture asked for before it is taken.
     * Cancelling the caller before it returns gives the recording up and leaves nothing at
     * [destination].
     *
     * @throws CaptureException where the camera can't record, as [CameraCapabilities.video]
     *  says, or can't record sound where [RecordingOptions.audio] asks for it, as
     *  [CameraCapabilities.audio] says, which is where a missing microphone permission shows;
     *  where another recording or a burst is under way; or where the camera closes, is
     *  interrupted or fails before it starts.
     */
    public suspend fun startRecording(
        destination: MediaDestination,
        options: RecordingOptions = RecordingOptions(),
    ): Recording {
        val request = CaptureRequest(CaptureKind.RECORDING, flash = null, audio = options.audio)
        val capture = acquire(request)
        val control = RecordingControl(timeSource, io) { pauseCapability() }
        val job = recordings.launch {
            val outcome = try {
                val media = writing {
                    io.writeFile(destination, capture.videoType) { path ->
                        val platform = guarded(request) {
                            capture.startRecording(path, options, request.mode)
                        }
                        control.started(platform, path, this@launch)
                        deliver(Event.CaptureStarted(request, platform))
                        coroutineScope {
                            // The camera closing or being interrupted ends the recording as a
                            // stop does, keeping what it recorded.
                            val ender = launch {
                                request.stopped.await()
                                control.end()
                            }
                            try {
                                platform.finished().also { control.ended() }
                            } finally {
                                ender.cancel()
                            }
                        }
                    }
                }
                Result.success(media)
            } catch (e: CaptureException) {
                Result.failure(e)
            } catch (e: CancellationException) {
                Result.failure(CaptureException(CaptureFailure.Cancelled, e))
            } finally {
                // Before anyone waiting hears how it ended, so that a capture they ask for as
                // soon as they do finds the camera free.
                deliver(Event.CaptureDone(request))
            }
            control.finish(outcome)
        }
        control.job = job
        try {
            control.awaitStarted()
        } catch (e: CancellationException) {
            job.cancel()
            throw e
        }
        return Recording(control)
    }

    /**
     * Zooms to [ratio], held to the range [CameraCapabilities.zoomRatio] gives, and returns the
     * ratio the camera zoomed to, which is the nearest it has where it zooms in steps of its own.
     * On a camera with several lenses, it switches between them as the ratio crosses from one
     * [CameraInfo.lenses] ratio to the next, so the whole range is one zoom.
     *
     * @throws IllegalArgumentException where [ratio] isn't a number above 0.
     * @throws ControlException where the camera can't zoom, as [CameraCapabilities.zoomRatio]
     *  says, which is so while a lens is held; or where it closes or is interrupted first.
     */
    public suspend fun setZoomRatio(ratio: Float): Float {
        require(ratio > 0f && ratio.isFinite()) { "A zoom ratio is a number above 0: $ratio" }
        return setting({ it.zoomRatio.controlFailure() }) { platform, capabilities, _ ->
            val range = (capabilities.zoomRatio as Capability.Supported).value
            val applied = platform.setZoomRatio(range.fit(ratio))
            Applied(applied) { it.copy(zoomRatio = applied) }
        }
    }

    /**
     * Shifts the camera's automatic exposure by [ev] stops, rounded to the nearest step and held
     * to the range [CameraCapabilities.exposureCompensation] gives, and returns the shift the
     * camera took. 0 is the exposure the camera would choose by itself. It applies within a frame
     * or two, during a recording too, and still shifts an exposure [setExposureLocked] holds.
     *
     * @throws IllegalArgumentException where [ev] isn't a number.
     * @throws ControlException where the camera can't, as
     *  [CameraCapabilities.exposureCompensation] says, or where it closes or is interrupted first.
     */
    public suspend fun setExposureCompensation(ev: Float): Float {
        require(ev.isFinite()) { "An exposure compensation is a number: $ev" }
        return setting({ it.exposureCompensation.controlFailure() }) { platform, capabilities, _ ->
            val range = (capabilities.exposureCompensation as Capability.Supported).value
            val applied = range.fit(ev)
            platform.setExposureCompensation(applied)
            Applied(applied) { it.copy(exposureCompensation = applied) }
        }
    }

    /**
     * Focuses on [framePoint] and sets the exposure for it, as a tap on a camera app's viewfinder
     * does, and returns whether the camera reported that it focused there. [ViewfinderScope.toFrame]
     * turns a tap into the point. The camera focuses where [CameraCapabilities.focusPoint]
     * allows, and meters where [CameraCapabilities.meteringPoint] does; a fixed-focus camera that
     * meters returns false at once. The camera stays on the point until the next one; a focus
     * [setFocusLocked] holds moves to it and is held there.
     *
     * A second call replaces one still focusing, which then returns false, as the camera itself
     * replaces the point.
     *
     * @throws IllegalArgumentException where [framePoint] is outside the frame, beyond 0 to 1.
     * @throws ControlException where the camera can neither focus nor meter at a point, as
     *  [CameraCapabilities.focusPoint] says, or where it closes or is interrupted first.
     */
    public suspend fun focusAt(framePoint: Offset): Boolean {
        require(framePoint.x in 0f..1f && framePoint.y in 0f..1f) {
            "A frame point lies within 0 to 1: $framePoint"
        }
        val needs = { capabilities: CameraCapabilities ->
            if (capabilities.focusPoint is Capability.Supported ||
                capabilities.meteringPoint is Capability.Supported) {
                null
            } else {
                capabilities.focusPoint.controlFailure()
            }
        }
        return control(needs, cancellable = true) { platform, _, _ ->
            Applied(platform.focusAt(framePoint), null)
        }
    }

    /**
     * Lights the camera's flash as a torch, or puts it out, as [CameraCapabilities.torch] allows.
     * It can be lit during a recording. Lighting it may change the exposure, as the camera meters
     * the scene it lights.
     *
     * @throws ControlException where the camera has no torch, or closes or is interrupted first.
     */
    public suspend fun setTorchEnabled(enabled: Boolean) {
        setting({ it.torch.controlFailure() }) { platform, _, _ ->
            platform.setTorchEnabled(enabled)
            Applied(Unit) { it.copy(torchEnabled = enabled) }
        }
    }

    /**
     * Holds the focus where it has settled, so the camera stops refocusing as the scene moves,
     * or lets it follow the scene again. [focusAt] still moves a held focus to a new point.
     *
     * @throws ControlException where the camera can't hold its focus, as
     *  [CameraCapabilities.focusLock] says, or where it closes or is interrupted first.
     */
    public suspend fun setFocusLocked(locked: Boolean) {
        setting({ it.focusLock.controlFailure() }) { platform, _, _ ->
            platform.setFocusLocked(locked)
            Applied(Unit) { it.copy(focusLocked = locked) }
        }
    }

    /**
     * Holds the automatic exposure where it has settled, so it stays put as the scene brightens
     * or darkens, or lets it follow the scene again. [setExposureCompensation] still shifts it.
     *
     * @throws ControlException where the camera can't hold its exposure, as
     *  [CameraCapabilities.exposureLock] says, or where it closes or is interrupted first.
     */
    public suspend fun setExposureLocked(locked: Boolean) {
        setting({ it.exposureLock.controlFailure() }) { platform, _, _ ->
            platform.setExposureLocked(locked)
            Applied(Unit) { it.copy(exposureLocked = locked) }
        }
    }

    /**
     * Exposes at [iso], held to [CameraCapabilities.iso]'s range and steps, or with null lets the
     * camera choose its ISO again, and returns the ISO the camera took. With an exposure time
     * from [setExposureTime] too, both are the app's, as in a camera app's manual mode; with only
     * one of them set, the camera works out the other to keep the exposure its metering last
     * chose. A phone works it out once and holds it; a webcam with shutter priority keeps
     * metering for it as the scene changes. Exposure compensation then no longer applies. It
     * applies within a frame or two, during a recording too.
     *
     * @throws IllegalArgumentException where [iso] isn't a number above 0.
     * @throws ControlException where the camera can't, as [CameraCapabilities.iso] says, or where
     *  it closes or is interrupted first.
     */
    public suspend fun setIso(iso: Float?): Float? {
        require(iso == null || (iso > 0f && iso.isFinite())) { "An ISO is a number above 0: $iso" }
        return setting({ it.iso.controlFailure() }) { platform, capabilities, _ ->
            val fitted = iso?.let { (capabilities.iso as Capability.Supported).value.fit(it) }
            val applied = platform.setManualExposure(fitted, mutableControls.value.exposureTime)
            Applied(applied.iso) { it.copy(iso = applied.iso, exposureTime = applied.exposureTime) }
        }
    }

    /**
     * Exposes each frame for [seconds], held to [CameraCapabilities.exposureTime]'s range, or with
     * null lets the camera choose again, and returns the time the camera took, which may be the
     * nearest it has. See [setIso] for how the two work together. Where a camera takes times
     * longer than a frame lasts, such a time is a picture's: the preview and a recording expose
     * as long as a frame allows meanwhile.
     *
     * @throws IllegalArgumentException where [seconds] isn't a number above 0.
     * @throws ControlException where the camera can't, as [CameraCapabilities.exposureTime] says,
     *  or where it closes or is interrupted first.
     */
    public suspend fun setExposureTime(seconds: Float?): Float? {
        require(seconds == null || (seconds > 0f && seconds.isFinite())) {
            "An exposure time is a number of seconds above 0: $seconds"
        }
        return setting({ it.exposureTime.controlFailure() }) { platform, capabilities, _ ->
            val fitted =
                seconds?.let { (capabilities.exposureTime as Capability.Supported).value.fit(it) }
            val iso = mutableControls.value.iso
            val applied = platform.setManualExposure(iso, fitted)
            Applied(applied.exposureTime) {
                it.copy(iso = applied.iso, exposureTime = applied.exposureTime)
            }
        }
    }

    /**
     * Focuses the lens at [distance], on the scale [CameraCapabilities.focusDistance] gives and
     * held to it, as a pro camera's manual focus does, or with null lets the camera focus itself
     * again, and returns where it focused. Autofocus is off while a distance is set, so
     * [focusAt] then only meters.
     *
     * @throws IllegalArgumentException where [distance] isn't a number.
     * @throws ControlException where the camera can't, as [CameraCapabilities.focusDistance]
     *  says, or where it closes or is interrupted first.
     */
    public suspend fun setFocusDistance(distance: Float?): Float? {
        require(distance == null || distance.isFinite()) { "A focus distance is a number: $distance" }
        return setting({ it.focusDistance.controlFailure() }) { platform, capabilities, _ ->
            val distances = (capabilities.focusDistance as Capability.Supported).value.distances
            val applied = platform.setFocusDistance(distance?.let(distances::fit))
            Applied(applied) { it.copy(focusDistance = applied) }
        }
    }

    /**
     * Balances white for light of [kelvin], held to [CameraCapabilities.colorTemperature]'s range,
     * as a pro camera's K setting does: about 2800 K for household bulbs, 5500 K for daylight and
     * 7500 K for shade. A lower temperature makes the picture bluer, to make up for warm light.
     * Null lets the camera balance white itself again. Returns the temperature the camera took.
     *
     * @throws IllegalArgumentException where [kelvin] isn't a number above 0.
     * @throws ControlException where the camera can't, as [CameraCapabilities.colorTemperature]
     *  says, or where it closes or is interrupted first.
     */
    public suspend fun setColorTemperature(kelvin: Float?): Float? {
        require(kelvin == null || (kelvin > 0f && kelvin.isFinite())) {
            "A colour temperature is a number of kelvin above 0: $kelvin"
        }
        return setting({ it.colorTemperature.controlFailure() }) { platform, capabilities, _ ->
            val range = (capabilities.colorTemperature as Capability.Supported).value
            val applied = platform.setColorTemperature(kelvin?.let(range::fit))
            Applied(applied) { it.copy(colorTemperature = applied) }
        }
    }

    /**
     * Holds the camera to [lens], one of its [CameraInfo.lenses], at that lens's zoom ratio, or
     * with null lets it switch lenses as it zooms again, from the ratio it's at. While a lens is
     * held, [CameraCapabilities.zoomRatio] is [Capability.Unavailable]. Holding a lens may
     * reconfigure the camera, so its preview can pause for a moment.
     *
     * @throws IllegalArgumentException where [lens] isn't one of the open camera's lenses.
     * @throws ControlException where the camera can't hold one lens, as
     *  [CameraCapabilities.lensSelection] says, or where it closes or is interrupted first.
     */
    public suspend fun setLens(lens: CameraLens?) {
        setting({ it.lensSelection.controlFailure() }) { platform, _, camera ->
            require(lens == null || lens in camera.lenses) {
                "$lens isn't one of the open camera's lenses, ${camera.lenses}"
            }
            platform.setLens(lens)
            Applied(Unit) { it.copy(lens = lens, zoomRatio = lens?.zoomRatio ?: it.zoomRatio) }
        }
    }

    /**
     * Writes pictures in [format] from the next one on, as [CameraCapabilities.pictureFormats]
     * allows; a picture or burst already asked for keeps the format it was asked in. Every camera
     * opens writing [PictureFormat.JPEG].
     *
     * A camera may need to reconfigure for [PictureFormat.RAW] or [PictureFormat.ULTRA_HDR], which
     * it does as the next picture is taken, so that picture can take a moment longer and the
     * preview can pause. While the format is one of those, [CameraCapabilities.burst] and
     * [CameraCapabilities.snapshot] are [Capability.Unavailable] for
     * [UnavailableReason.Combination]; and a look or overlays set afterwards make the format
     * itself unavailable, so a picture taken then fails until they're gone or another format is
     * set. While a photo mode is on, pictures are JPEGs and every other format is unavailable, as
     * [setPhotoMode] says; the format set here is written again once the mode is off.
     *
     * @throws ControlException where the camera can't write [format], as
     *  [CameraCapabilities.pictureFormats] says, or where it closes or is interrupted first.
     */
    public suspend fun setPictureFormat(format: PictureFormat) {
        val needs = { capabilities: CameraCapabilities ->
            (capabilities.pictureFormats[format] ?: Capability.NotImplemented).controlFailure()
        }
        setting(needs, sessionsOwn = { true }) { _, _, _ ->
            Applied(Unit) { it.copy(pictureFormat = format) }
        }
    }

    /**
     * Makes each picture from now on a motion photo, or with false a still alone, as
     * [CameraCapabilities.motionPhoto] allows: a JPEG with a short silent clip of about a second
     * and a half either side of the shutter, in the shape Google's motion photos take, turned and
     * mirrored as the picture is. Every platform writes that same shape, so galleries play it, and
     * an edit with [PictureEdits] keeps its clip. Each camera opens with them off.
     *
     * Turning them on may reconfigure the camera, so its preview can pause for a moment, or move it
     * into another format that takes them, as [CameraSessionState.Open.format] then says, until
     * they're off; the camera then keeps the last moments it saw, which costs some battery. A
     * picture is returned once its clip is in, about a second and a half after its shutter, and its
     * clip holds only what the camera saw since it opened. While they're on,
     * [CameraCapabilities.burst], [CameraCapabilities.exposureBracket],
     * [CameraCapabilities.snapshot] and every format but [PictureFormat.JPEG] are
     * [Capability.Unavailable] for [UnavailableReason.Combination]; a look, overlays or a photo
     * mode set afterwards make motion photos unavailable, so a picture taken then fails until
     * they're gone or motion photos are off.
     *
     * @throws ControlException where turning them on isn't possible, as
     *  [CameraCapabilities.motionPhoto] says, or where the camera closes or is interrupted first.
     *  Turning them off is refused only for those last two.
     */
    public suspend fun setMotionPhoto(enabled: Boolean) {
        val needs = { capabilities: CameraCapabilities ->
            if (enabled) capabilities.motionPhoto.controlFailure() else null
        }
        setting(needs) { platform, _, _ ->
            platform.setMotionPhoto(enabled)
            Applied(Unit) { it.copy(motionPhoto = enabled) }
        }
    }

    /**
     * Steadies the camera's frames as [mode] does, as [CameraCapabilities.stabilization] allows,
     * or with null as the camera does by default. Changing it may reconfigure the camera, so its
     * preview can pause for a moment; a mode that crops the frames to steady them narrows the
     * preview and the captures alike. Each camera opens with null.
     *
     * @throws ControlException where the camera can't steady as [mode] does, as
     *  [CameraCapabilities.stabilization] says; while a recording runs, as
     *  [ControlFailure.Unavailable] for [UnavailableReason.Combination]; or where the camera closes
     *  or is interrupted first.
     */
    public suspend fun setStabilization(mode: Stabilization?) {
        val needs = { capabilities: CameraCapabilities ->
            (if (mode == null) null else capabilities.stabilization.failureFor(mode))
                ?: busyRecording()
        }
        setting(needs, sessionsOwn = { true }) { platform, _, _ ->
            platform.setStabilization(mode)
            Applied(Unit) { it.copy(stabilization = mode) }
        }
    }

    /**
     * Takes recordings in [range] from the next one on, as [CameraCapabilities.dynamicRanges]
     * allows: [DynamicRange.HDR] and [DynamicRange.LOG] are recorded in 10-bit HEVC. The preview
     * shows the range as the screen can, and pictures are taken as they are in SDR. Changing it
     * may reconfigure the camera, so its preview can pause for a moment. Each camera opens in SDR.
     *
     * @throws ControlException where the camera can't record in [range], as
     *  [CameraCapabilities.dynamicRanges] says; while a recording runs, as
     *  [ControlFailure.Unavailable] for [UnavailableReason.Combination]; or where the camera closes
     *  or is interrupted first.
     */
    public suspend fun setDynamicRange(range: DynamicRange) {
        val needs = { capabilities: CameraCapabilities ->
            (if (range == DynamicRange.SDR) null else capabilities.dynamicRanges.failureFor(range))
                ?: busyRecording()
        }
        setting(needs, sessionsOwn = { true }) { platform, _, _ ->
            platform.setDynamicRange(range)
            Applied(Unit) { it.copy(dynamicRange = range) }
        }
    }

    /**
     * Takes recordings at a steady [framesPerSecond] from the next one on, one of
     * [CameraCapabilities.videoFrameRates], such as 24 for a film's look or 60 for smooth motion,
     * or with null at the camera's own rate, which can slow in the dark to let in more light. The
     * preview may run at it too. A slow-motion rate, while one is set, takes over from it. Each
     * camera opens with null.
     *
     * @throws IllegalArgumentException where [framesPerSecond] isn't above 0.
     * @throws ControlException where the camera doesn't record at [framesPerSecond], as
     *  [CameraCapabilities.videoFrameRates] says, or where it closes or is interrupted first.
     */
    public suspend fun setVideoFrameRate(framesPerSecond: Int?) {
        require(framesPerSecond == null || framesPerSecond > 0) { "A frame rate is above 0" }
        val needs = { capabilities: CameraCapabilities ->
            if (framesPerSecond == null) null
            else capabilities.videoFrameRates.failureFor(framesPerSecond)
        }
        setting(needs, sessionsOwn = { true }) { platform, _, _ ->
            platform.setFrameRates(framesPerSecond, controls.value.slowMotionFrameRate)
            Applied(Unit) { it.copy(videoFrameRate = framesPerSecond) }
        }
    }

    /**
     * Takes recordings in slow motion from the next one on, at [framesPerSecond], one of
     * [CameraCapabilities.slowMotionFrameRates], or with null takes them as they happen again.
     *
     * A slow-motion recording plays back at 30 frames a second, so one taken at 120 plays four
     * times slower than it happened, and one at 240 eight times. It has no sound, since sound
     * slowed that far is noise, so it needs no microphone; a maximum duration is the length of the
     * video, not the time it took. The preview may run at the rate too. While one runs,
     * [takePicture] fails as [CameraCapabilities.snapshot] being unavailable does. Each camera
     * opens with null.
     *
     * @throws IllegalArgumentException where [framesPerSecond] isn't above 0.
     * @throws ControlException where the camera doesn't record slow motion at [framesPerSecond],
     *  as [CameraCapabilities.slowMotionFrameRates] says; while a recording runs, as
     *  [ControlFailure.Unavailable] for [UnavailableReason.Combination]; or where the camera closes
     *  or is interrupted first.
     */
    public suspend fun setSlowMotionFrameRate(framesPerSecond: Int?) {
        require(framesPerSecond == null || framesPerSecond > 0) { "A frame rate is above 0" }
        val needs = { capabilities: CameraCapabilities ->
            (if (framesPerSecond == null) null
            else capabilities.slowMotionFrameRates.failureFor(framesPerSecond))
                ?: busyRecording()
        }
        setting(needs, sessionsOwn = { true }) { platform, _, _ ->
            platform.setFrameRates(controls.value.videoFrameRate, framesPerSecond)
            Applied(Unit) { it.copy(slowMotionFrameRate = framesPerSecond) }
        }
    }

    /** Why a mode can't change now: a recording is under way or waiting. The loop's alone. */
    private fun busyRecording(): ControlFailure? =
        if ((listOfNotNull(recording) + waiting).any { it.kind == CaptureKind.RECORDING }) {
            ControlFailure.Unavailable(UnavailableReason.Combination)
        } else {
            null
        }

    /**
     * Takes pictures in [mode] from now on, or with null takes the camera's ordinary pictures
     * again, as [CameraCapabilities.photoModes] allows. Changing the mode may reconfigure the
     * camera, so its preview can pause for a moment.
     *
     * While a mode is on, the camera shows its preview and takes pictures, and nothing else:
     * [CameraCapabilities.video], [CameraCapabilities.snapshot], [CameraCapabilities.pause],
     * [CameraCapabilities.burst], [CameraCapabilities.flash], [CameraCapabilities.torch],
     * [CameraCapabilities.look], [CameraCapabilities.overlays],
     * [CameraCapabilities.background], [CameraCapabilities.iso],
     * [CameraCapabilities.exposureTime], [CameraCapabilities.focusDistance],
     * [CameraCapabilities.colorTemperature] and [CameraCapabilities.exposureCompensation] are
     * [Capability.Unavailable] for [UnavailableReason.Combination], so a picture asking for
     * [FlashMode.AUTO] is taken without the flash; a lit torch is put out, and a manual exposure,
     * focus or white balance and an exposure compensation are given back to the camera, as the
     * mode comes on, since the phone maker's modes choose their own; neither the preview nor the
     * pictures show the look, the overlays or the background, which stay set and show again once
     * the mode is off;
     * pictures are JPEGs, every other of [CameraCapabilities.pictureFormats] being unavailable,
     * and the format set is written again once the mode is off; and [analyzeFrames] is handed no
     * frames until the mode is off again. A picture can take a second or more in a mode that
     * combines frames.
     *
     * Every camera opens with no mode on.
     *
     * @throws ControlException where the camera can't take pictures in [mode], as
     *  [CameraCapabilities.photoModes] says; where a recording or a burst is under way or waiting,
     *  as [ControlFailure.Unavailable] for [UnavailableReason.Combination]; or where the camera
     *  closes or is interrupted first. Turning the mode off is refused only for those last two.
     */
    public suspend fun setPhotoMode(mode: PhotoMode?) {
        val needs = { capabilities: CameraCapabilities ->
            if (mode == null) {
                null
            } else {
                (capabilities.photoModes[mode] ?: Capability.NotImplemented).controlFailure()
                    ?: if (busyForPhotoMode()) {
                        ControlFailure.Unavailable(UnavailableReason.Combination)
                    } else {
                        null
                    }
            }
        }
        setting(needs, sessionsOwn = { it.pictureProcessing != null }) { platform, _, _ ->
            val putOut = mode != null && controls.value.torchEnabled
            if (putOut) platform.setTorchEnabled(false)
            // The phone maker's modes take their own exposure, focus and white balance, whatever
            // the camera's set to, so every platform's modes start from the camera's own.
            val on = mode != null
            val now = controls.value
            if (on && (now.iso != null || now.exposureTime != null)) {
                platform.setManualExposure(null, null)
            }
            if (on && now.focusDistance != null) platform.setFocusDistance(null)
            if (on && now.colorTemperature != null) platform.setColorTemperature(null)
            if (on && now.exposureCompensation != 0f) platform.setExposureCompensation(0f)
            platform.setPhotoMode(mode)
            Applied(Unit) {
                val set = it.copy(photoMode = mode, torchEnabled = it.torchEnabled && !putOut)
                if (on) {
                    set.copy(
                        iso = null, exposureTime = null, focusDistance = null,
                        colorTemperature = null, exposureCompensation = 0f)
                } else {
                    set
                }
            }
        }
    }

    /**
     * Whether a capture under way or waiting rules out turning a photo mode on: anything but a
     * picture. The loop's alone.
     */
    private fun busyForPhotoMode(): Boolean =
        (listOfNotNull(still, recording) + waiting).any { it.kind != CaptureKind.PICTURE }

    /**
     * Grades the camera's frames with [look], or shows the camera's own colours again for null,
     * from the next frame on: in the preview, and in every picture and recording, which look as
     * the preview does. The look stays set as the session opens other cameras, and [look] says
     * which it is. Where the open camera can't draw a look, as [CameraCapabilities.look] says, its
     * frames and captures keep the camera's own colours, and a camera opened after that can draw
     * it does.
     *
     * Analysis still reads the camera's own frames, so a look never changes what a detector sees.
     * A look set during a recording grades the rest of it. While a photo mode is on, nothing is
     * graded until it's off, as [setPhotoMode] says.
     */
    public fun setLook(look: Look?) {
        mutableLook.value = look
        events.trySend(Event.LookChanged)
    }

    /**
     * Draws [overlays] over what the camera sees, the first at the bottom, from the next frame on:
     * in the preview, and at the same place in every picture and recording, so a capture shows
     * them as the viewfinder did; none takes them off. They're drawn over the look, and stay set
     * as the session opens other cameras, and [overlays] says which they are. Where the open
     * camera can't draw them, as [CameraCapabilities.overlays] says, neither its preview nor its
     * captures show them.
     *
     * Analysis reads the camera's own frames, without them. Overlays set during a recording are
     * drawn into the rest of it. While a photo mode is on, none are drawn until it's off, as
     * [setPhotoMode] says.
     */
    public fun setOverlays(overlays: List<CameraOverlay>) {
        mutableOverlays.value = overlays.toList()
        events.trySend(Event.OverlaysChanged)
    }

    /**
     * Streams [inset]'s camera beside the open one and draws it into a part of its frames, picture
     * in picture, from the next frame on: in the preview, and at the same place in every
     * recording, with the open camera's sound, as phones' dual video modes do, and in every
     * picture, which shows what the preview did; or with null takes it off and lets the second
     * camera go. The inset goes over the look and under the overlays, as [RecordingInset] says,
     * and [recordingInset] says which it is.
     *
     * The inset stays set as the session opens other cameras, and shows wherever the open camera
     * lists its camera in [CameraCapabilities.recordingInset]; elsewhere neither the preview nor
     * the recordings show it, and a camera opened after that can show it does. Opening the
     * second camera may reconfigure the open one, so its preview can pause for a moment, and
     * while both run, each streams at the smaller sizes the device promises two cameras at once.
     * A recording keeps the inset it started with. While a photo mode is on, none is drawn until
     * it's off, as [setPhotoMode] says. Analysis reads the open camera's own frames, without it.
     */
    public fun setRecordingInset(inset: RecordingInset?) {
        mutableRecordingInset.value = inset
        events.trySend(Event.OverlaysChanged)
    }

    /**
     * Draws [background] behind the people the camera sees, from the next frame on, in the
     * preview and in every picture and recording alike, so a capture shows the background the
     * viewfinder did; null shows the camera's own again. The look grades it with the rest of the
     * picture, and the overlays go over it. It stays set as the session opens other cameras, and
     * [background] says which it is. Where the open camera can't draw it, as
     * [CameraCapabilities.background] says, neither its preview nor its captures show it.
     *
     * The platform's person segmenter finds the people in each frame as it comes, so a quick
     * movement's edge trails it by a frame or two, as a video call's does. Analysis reads the
     * camera's own frames, without the background. A background set during a recording is drawn
     * into the rest of it. While a photo mode is on, none is drawn until it's off, as
     * [setPhotoMode] says.
     */
    public fun setBackground(background: CameraBackground?) {
        mutableBackground.value = background
        events.trySend(Event.BackgroundChanged)
    }

    /**
     * Runs a setter, after the ones called before it, as [control] runs a control. Once it has
     * reached the camera it's let finish, even where its caller is cancelled meanwhile, so
     * [controls] says what the camera was set to.
     */
    private suspend fun <T> setting(
        needs: (CameraCapabilities) -> ControlFailure?,
        sessionsOwn: (OpenedCamera) -> Boolean = { false },
        block: suspend (CameraControl, CameraCapabilities, CameraInfo) -> Applied<T>,
    ): T = settings.withLock { control(needs, cancellable = false, sessionsOwn, block) }

    /**
     * Sets a control on the open camera, once the loop finds [needs] met: [block] runs with the
     * camera's controls, what it can do and the camera itself, and what it returns is written to
     * [controls] before this returns. Where [cancellable], [block] is stopped as the camera
     * closes or is interrupted, and cancelled with its caller. A setting the session keeps or sees
     * to itself on a camera, as [sessionsOwn] says, goes ahead there though its platform sets no
     * controls.
     *
     * @throws ControlException where the control may not be set, where it's stopped, or where
     *  the camera closed before what it set could be written.
     */
    private suspend fun <T> control(
        needs: (CameraCapabilities) -> ControlFailure?,
        cancellable: Boolean,
        sessionsOwn: (OpenedCamera) -> Boolean = { false },
        block: suspend (CameraControl, CameraCapabilities, CameraInfo) -> Applied<T>,
    ): T {
        val request = ControlRequest(needs, sessionsOwn)
        deliver(Event.Control(request))
        var reported = false
        try {
            val granted = request.answer.await()
            val run: suspend () -> Applied<T> = {
                block(granted.control, granted.capabilities, granted.camera).also {
                    // As soon as the camera has it, before a cancelled caller is told it was.
                    deliver(Event.ControlDone(request, it.update))
                    reported = true
                }
            }
            val applied = if (cancellable) {
                stoppable(request.stopped, ::ControlException, run)
            } else {
                withContext(NonCancellable) { run() }
            }
            request.written.await()
            return applied.value
        } finally {
            if (!reported) deliver(Event.ControlDone(request, null))
        }
    }

    /** Whether the open camera can pause a recording now. */
    private fun pauseCapability(): Capability<Unit> = when (val now = state.value) {
        is CameraSessionState.Open -> now.capabilities.pause
        is CameraSessionState.Interrupted -> now.capabilities.pause
        else -> Capability.Unavailable(UnavailableReason.Combination)
    }

    /**
     * Asks the loop to let [request] run, waiting while captures before it finish, and returns
     * the camera's capture once it may.
     *
     * @throws CaptureException where it may not.
     */
    private suspend fun acquire(request: CaptureRequest): CameraCapture {
        deliver(Event.Capture(request))
        try {
            return request.answer.await()
        } catch (e: CancellationException) {
            // Lets the next capture go, whether this one was waiting or had just been let run.
            deliver(Event.CaptureDone(request))
            throw e
        }
    }

    /**
     * Runs [block] for [request] until the loop stops it, as the camera closes or is
     * interrupted, which fails it with the reason. Cancelling the caller cancels it as usual.
     */
    private suspend fun <T> guarded(request: CaptureRequest, block: suspend () -> T): T =
        stoppable(request.stopped, ::CaptureException, block)

    /**
     * Runs [block] until [stopped] completes, which fails it with [failed] of the reason.
     * Cancelling the caller cancels it as usual.
     */
    private suspend fun <T, F> stoppable(
        stopped: Deferred<F>,
        failed: (F, Throwable) -> Exception,
        block: suspend () -> T,
    ): T = coroutineScope {
        val work = async { block() }
        val stopper = launch {
            val failure = stopped.await()
            work.cancel(CancellationException("Stopped: $failure"))
        }
        try {
            work.await()
        } catch (e: CancellationException) {
            // Thrown on as it is when the caller was cancelled; otherwise the loop stopped it.
            ensureActive()
            throw failed(stopped.await(), e)
        } finally {
            stopper.cancel()
        }
    }

    /** Runs [block], turning a [MediaException] from writing into a [CaptureException]. */
    private inline fun <T> writing(block: () -> T): T =
        try {
            block()
        } catch (e: MediaException) {
            throw CaptureException(CaptureFailure.WriteFailed(e.failure), e)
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
     * Deals with an event the loop will never take: it releases a camera opened too late, and
     * answers an open or a capture the session never started.
     */
    private fun discard(event: Event) {
        when (event) {
            is Event.Opened -> event.camera.close()
            is Event.Open -> event.attempt.result.complete(CameraSessionState.Closed)
            is Event.ArStart -> event.run.started.completeExceptionally(
                IllegalStateException("AR can't start: the session has ended"))
            is Event.Capture -> event.request.refuse(CaptureFailure.CameraClosed)
            is Event.Control -> event.request.refuse(ControlFailure.CameraClosed)
            is Event.ControlDone -> event.request.written.complete(Unit)
            else -> Unit
        }
    }

    private fun handle(event: Event) {
        when (event) {
            is Event.Open -> start(event.attempt)
            is Event.ArStart -> startAr(event.run)
            is Event.ArEnd -> endAr(event.run)
            is Event.ArStopped -> endAr(event.run)
            Event.LookChanged, Event.OverlaysChanged, Event.BackgroundChanged -> {
                drawEffects()
                // What the look, the overlays and the background rule out is published with them.
                current?.let(::publish)
            }
            is Event.GiveUp -> if (event.attempt === current) {
                end()
                mutableState.value = CameraSessionState.Closed
            }
            Event.Close -> {
                end()
                mutableState.value = CameraSessionState.Closed
            }
            is Event.Opened -> opened(event)
            is Event.FormatChanged -> {
                val attempt = event.attempt
                if (attempt === current && attempt.opened != null) {
                    attempt.format = event.format
                    publish(attempt)
                }
            }
            is Event.CapabilitiesChanged -> {
                val attempt = event.attempt
                if (attempt === current && attempt.opened != null) {
                    attempt.capabilities = event.capabilities
                    publish(attempt)
                    fitControls(event.capabilities)
                }
            }
            is Event.Interrupted -> {
                val attempt = event.attempt
                if (attempt === current) {
                    attempt.interruption = event.reason
                    if (attempt.opened != null) publish(attempt)
                    stopCaptures(
                        CaptureFailure.Unavailable(UnavailableReason.Interrupted(event.reason)))
                    stopControls(
                        ControlFailure.Unavailable(UnavailableReason.Interrupted(event.reason)))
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
            is Event.Capture -> enqueue(event.request)
            is Event.CaptureStarted -> if (event.request === still) {
                still = null
                recording = event.request
                event.request.platform = event.platform
                next()
            }
            is Event.CaptureDone -> {
                val request = event.request
                waiting.remove(request)
                if (request === still) still = null
                if (request === recording) {
                    recording = null
                    // An inset set during the recording is drawn once it's over.
                    drawEffects()
                }
                next()
                // A panorama gives the frames back as it ends.
                if (request.kind == CaptureKind.PANORAMA) publishFrames()
            }
            is Event.Control -> grant(event.request)
            is Event.ControlDone -> {
                val request = event.request
                controlling.remove(request)
                val update = event.update
                if (update == null) {
                    request.written.complete(Unit)
                } else if (request.camera === current?.opened) {
                    val before = mutableControls.value
                    mutableControls.value = update(mutableControls.value)
                    if (mutableControls.value.photoMode != before.photoMode) {
                        photoModeChanged()
                    } else if (mutableControls.value.pictureFormat != before.pictureFormat ||
                        mutableControls.value.motionPhoto != before.motionPhoto
                    ) {
                        // What the format and motion photos rule out is published with them.
                        current?.let(::publish)
                    }
                    request.written.complete(Unit)
                } else {
                    // A camera closed meanwhile took what it was set to with it.
                    request.written.completeExceptionally(
                        ControlException(ControlFailure.CameraClosed))
                }
            }
        }
    }

    /** Lets [request] set its control on the open camera, or refuses it, saying why. */
    private fun grant(request: ControlRequest) {
        val attempt = current
        val camera = attempt?.camera
        val capabilities = when (val now = mutableState.value) {
            is CameraSessionState.Open -> now.capabilities
            is CameraSessionState.Interrupted -> {
                request.refuse(
                    ControlFailure.Unavailable(UnavailableReason.Interrupted(now.reason)))
                return
            }
            else -> {
                request.refuse(ControlFailure.CameraClosed)
                return
            }
        }
        val failure = request.needs(capabilities)
        if (failure != null) {
            request.refuse(failure)
            return
        }
        val opened = attempt?.opened
        val control = opened?.cameraControl
            ?: if (opened != null && request.sessionsOwn(opened)) NoControls else null
        if (camera == null || control == null) {
            request.refuse(ControlFailure.NotImplemented)
            return
        }
        request.camera = opened
        controlling += request
        request.answer.complete(Granted(control, capabilities, camera))
    }

    /** Stops every control being set on the camera, for [failure], as it closes or is interrupted. */
    private fun stopControls(failure: ControlFailure) {
        for (request in controlling) request.stopped.complete(failure)
        controlling.clear()
    }

    /**
     * Keeps the controls within what the camera can do now, as the platform does: a zoom, an
     * exposure compensation or a manual setting outside a new range is held to it.
     */
    private fun fitControls(capabilities: CameraCapabilities) {
        val now = mutableControls.value
        val zoom = (capabilities.zoomRatio as? Capability.Supported)?.value
        val exposure = (capabilities.exposureCompensation as? Capability.Supported)?.value
        mutableControls.value = now.copy(
            zoomRatio = zoom?.range?.let { now.zoomRatio.coerceIn(it) } ?: now.zoomRatio,
            exposureCompensation = exposure?.fit(now.exposureCompensation)
                ?: now.exposureCompensation,
            iso = capabilities.iso.fitted(now.iso),
            exposureTime = capabilities.exposureTime.fitted(now.exposureTime),
            focusDistance = (capabilities.focusDistance as? Capability.Supported)?.value
                ?.distances?.let { range -> now.focusDistance?.let(range::fit) }
                ?: now.focusDistance,
            colorTemperature = capabilities.colorTemperature.fitted(now.colorTemperature),
        )
    }

    /** [value] held to this capability's range where it's supported, and as it is otherwise. */
    private fun Capability<SupportedRange>.fitted(value: Float?): Float? =
        (this as? Capability.Supported)?.value?.let { range -> value?.let(range::fit) } ?: value

    /** The look the platform was last asked to draw. The loop's alone. */
    private var drawnLook: Look? = null

    /** The overlays the platform was last asked to draw. The loop's alone. */
    private var drawnOverlays: List<CameraOverlay> = emptyList()

    /** The inset the platform was last asked to draw. The loop's alone. */
    private var drawnInset: RecordingInset? = null

    /** The background the platform was last asked to draw. The loop's alone. */
    private var drawnBackground: CameraBackground? = null

    /**
     * Asks the platform to draw the look, the overlays and the background set, or none of them
     * while a photo mode is on: Android's photo modes draw nothing into their preview or their pictures, so no
     * platform does. Only what changed is asked for, as a new look can rebuild the camera's
     * session.
     */
    private fun drawEffects() {
        val inMode = mutableControls.value.photoMode != null
        val look = if (inMode) null else mutableLook.value
        val overlays = if (inMode) emptyList() else mutableOverlays.value
        if (look != drawnLook) {
            drawnLook = look
            provider.setLook(look)
        }
        if (overlays != drawnOverlays) {
            drawnOverlays = overlays
            provider.setOverlays(overlays)
        }
        val inset = if (inMode) null else mutableRecordingInset.value
        // A recording keeps its inset: a second camera coming or going reconfigures the first.
        if (inset != drawnInset && recording == null) {
            drawnInset = inset
            if (provider.setRecordingInset(inset)) current?.let { start(Attempt(it.cameraId, it.format)) }
        }
        val background = if (inMode) null else mutableBackground.value
        if (background != drawnBackground) {
            drawnBackground = background
            provider.setBackground(background)
        }
    }

    /**
     * Publishes what the camera can do in the photo mode it's in now, has the look and the
     * overlays drawn only while it's in none, and hands frames out for analysis only then too.
     */
    private fun photoModeChanged() {
        drawEffects()
        val attempt = current ?: return
        if (attempt.opened == null) return
        publish(attempt)
        publishFrames()
    }

    /**
     * Hands the open camera's frames out for analysis, unless a photo mode is on or a panorama
     * takes them. The loop's alone.
     */
    private fun publishFrames() {
        val opened = current?.opened
        val free = mutableControls.value.photoMode == null && still?.kind != CaptureKind.PANORAMA &&
            arRun == null
        mutableFrameSource.value = if (opened != null && free) opened.frames else null
    }

    /**
     * Takes [request] in turn, or refuses it at once where something under way rules it out:
     * one recording at a time, and nothing beside a burst, a bracket or a panorama but a
     * recording's own end.
     */
    private fun enqueue(request: CaptureRequest) {
        val queued = listOfNotNull(still, recording) + waiting
        val busy = when (request.kind) {
            CaptureKind.PICTURE ->
                queued.any {
                    it.kind == CaptureKind.BURST || it.kind == CaptureKind.BRACKET ||
                        it.kind == CaptureKind.PANORAMA
                }
            CaptureKind.BURST, CaptureKind.BRACKET, CaptureKind.PANORAMA, CaptureKind.RECORDING ->
                queued.any { it.kind != CaptureKind.PICTURE }
        }
        if (busy) {
            request.refuse(CaptureFailure.Busy)
            return
        }
        waiting.addLast(request)
        next()
    }

    /** Lets the next waiting capture run, once nothing it waits for is under way. */
    private fun next() {
        while (still == null) {
            val request = waiting.removeFirstOrNull() ?: return
            val failure = refusal(request)
            if (failure != null) {
                request.refuse(failure)
                continue
            }
            val camera = checkNotNull(current?.opened)
            still = request
            request.camera = camera
            // A panorama takes the frames from analysis before it starts them itself.
            if (request.kind == CaptureKind.PANORAMA) publishFrames()
            request.answer.complete(checkNotNull(camera.capture))
        }
    }

    /** Why [request] can't run on the camera as it stands now, or null where it can. */
    private fun refusal(request: CaptureRequest): CaptureFailure? {
        val capture = current?.opened?.capture
        val capabilities = when (val now = mutableState.value) {
            is CameraSessionState.Open -> now.capabilities
            is CameraSessionState.Interrupted ->
                return CaptureFailure.Unavailable(UnavailableReason.Interrupted(now.reason))
            else -> return CaptureFailure.CameraClosed
        }
        if (capture == null) return CaptureFailure.NotImplemented
        val needed = buildList {
            when (request.kind) {
                CaptureKind.PICTURE -> {
                    add(capabilities.photo)
                    add(formatOf(request, capabilities))
                    // A look or overlays set since make a motion photo's clip impossible.
                    if (mutableControls.value.motionPhoto) add(capabilities.motionPhoto)
                    // A recording a camera closed before this one still finishing isn't beside it.
                    val beside = recording
                    if (beside != null && beside.camera === current?.opened) {
                        add(capabilities.snapshot)
                        if (beside.mode.slowMotionFrameRate != null) {
                            add(Capability.Unavailable(UnavailableReason.Combination))
                        }
                    }
                }
                CaptureKind.BURST -> {
                    add(capabilities.photo)
                    add(formatOf(request, capabilities))
                    add(capabilities.burst)
                }
                CaptureKind.BRACKET -> {
                    add(capabilities.photo)
                    add(capabilities.exposureBracket)
                    // Without the flash, which would light each step alike.
                    if (request.flash == FlashMode.ON) add(Capability.Unsupported)
                    request.format = PictureFormat.JPEG
                    request.capabilities = capabilities
                }
                CaptureKind.PANORAMA -> {
                    add(capabilities.photo)
                    add(capabilities.panorama)
                    // The flash would light only the frame it fired for.
                    if (request.flash == FlashMode.ON) add(Capability.Unsupported)
                }
                CaptureKind.RECORDING -> {
                    add(capabilities.video)
                    val chosen = mutableControls.value
                    val slowMotion = chosen.slowMotionFrameRate
                    request.mode = VideoMode(chosen.videoFrameRate, slowMotion, chosen.dynamicRange)
                    // A look or overlays set since can rule slow motion out; it records no sound.
                    if (slowMotion != null) {
                        add(capabilities.slowMotionFrameRates)
                    } else if (request.audio) {
                        add(capabilities.audio)
                    }
                    if (chosen.dynamicRange != DynamicRange.SDR) {
                        add(capabilities.dynamicRanges[chosen.dynamicRange] ?: Capability.NotImplemented)
                    }
                }
            }
            // Automatic flash on a camera without one takes the picture without it.
            if (request.flash == FlashMode.ON) add(capabilities.flash)
        }
        return needed.firstNotNullOfOrNull { it.failure() }
    }

    /**
     * Takes the format pictures are written in now as [request]'s, and returns whether the camera
     * writes it now.
     */
    private fun formatOf(request: CaptureRequest, capabilities: CameraCapabilities): Capability<Unit> {
        val controls = mutableControls.value
        // A photo mode writes JPEGs, whatever the format set, which applies again once it's off.
        val format = if (controls.photoMode != null) PictureFormat.JPEG else controls.pictureFormat
        request.format = format
        return capabilities.pictureFormats[format] ?: Capability.NotImplemented
    }

    /**
     * Ends every capture on the camera for [failure], as it closes or the system interrupts it:
     * a recording ends and keeps what it recorded, and everything else fails.
     */
    private fun stopCaptures(failure: CaptureFailure) {
        while (true) waiting.removeFirstOrNull()?.refuse(failure) ?: break
        still?.stopped?.complete(failure)
        recording?.let {
            it.stopped.complete(failure)
            // Here rather than from the recording's own coroutine, so it comes before the camera
            // closes. The recording's coroutine asks too, which does nothing more.
            it.platform?.stop()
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
        // Every camera opens at its defaults.
        mutableControls.value = CameraControls()
        drawEffects()
        // As the platform lists it now, which may say more than it could before it opened.
        attempt.camera = provider.cameras.value.firstOrNull { it.id == attempt.cameraId }
            ?: attempt.camera
        mutablePreview.value = event.camera.preview
        publishFrames()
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
        val drawn = mutableLook.value != null || mutableOverlays.value.isNotEmpty() ||
            mutableBackground.value != null
        val chosen = mutableControls.value
        var now = capabilities.withPictureFormat(chosen.pictureFormat, drawn, chosen.motionPhoto)
        if (chosen.photoMode != null) now = now.inPhotoMode()
        if (arRun != null) now = now.inAr()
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

    /**
     * Starts AR on the open camera for [run], or answers why it can't. Nothing else may be under
     * way, since AR takes the camera's frames for its own.
     */
    private fun startAr(run: ArRun) {
        val state = mutableState.value
        val attempt = current
        val opened = attempt?.opened
        val refusal = when {
            arRun != null -> "AR is already running"
            state !is CameraSessionState.Open || opened == null -> "AR needs an open camera"
            state.capabilities.ar !is Capability.Supported ->
                "AR can't run here: ${state.capabilities.ar}"
            still != null || recording != null -> "AR can't start while a capture is under way"
            opened.ar == null -> "AR isn't implemented on this platform yet"
            else -> null
        }
        if (refusal != null) {
            run.started.completeExceptionally(IllegalStateException(refusal))
            return
        }
        val running = try {
            checkNotNull(opened).ar!!.start(run)
        } catch (e: Throwable) {
            run.started.completeExceptionally(e)
            return
        }
        run.running = running
        arRun = run
        publish(checkNotNull(attempt))
        publishFrames()
        run.started.complete(run.session)
    }

    /** Ends AR for [run], if it's the one running, and gives the camera back. */
    private fun endAr(run: ArRun) {
        if (run !== arRun) return
        arRun = null
        run.ended = true
        run.session.mutableTracking.value = ArTracking.STOPPED
        try {
            run.running?.stop()
        } finally {
            run.stopped.complete(Unit)
            current?.let { if (it.opened != null) publish(it) }
            publishFrames()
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
     * Lets go of the current open: ends its captures, closes its camera if it opened, or gives up
     * on it if it hasn't, and answers its caller if it's still waiting.
     */
    private fun end() {
        // First, so a recording is asked to end before its camera closes under it.
        stopCaptures(CaptureFailure.CameraClosed)
        stopControls(ControlFailure.CameraClosed)
        // Before the camera closes, which AR runs on.
        arRun?.let(::endAr)
        val attempt = current ?: return
        current = null
        mutableControls.value = CameraControls()
        drawEffects()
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

        override fun onFormatChanged(format: CameraFormat) =
            deliver(Event.FormatChanged(this, format))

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

        /** [attempt]'s camera streams in [format] now. */
        class FormatChanged(val attempt: Attempt, val format: CameraFormat) : Event

        /** The system stopped [attempt]'s camera for [reason]. */
        class Interrupted(val attempt: Attempt, val reason: InterruptionReason) : Event

        /** The system gave [attempt]'s camera back. */
        class InterruptionEnded(val attempt: Attempt) : Event

        /** [attempt] failed with [failure]. */
        class Failed(val attempt: Attempt, val failure: CameraFailure) : Event

        /** The system's list of cameras changed. */
        data object CamerasChanged : Event

        /** The app set a new look, which [look] holds. */
        data object LookChanged : Event

        /** The app asks to run AR, as [run]. */
        class ArStart(val run: ArRun) : Event

        /** [run] is over, or its caller gave it up. */
        class ArEnd(val run: ArRun) : Event

        /** The platform ended [run]'s AR on its own. */
        class ArStopped(val run: ArRun) : Event

        /** The app set new overlays, which [overlays] holds, or a new [recordingInset]. */
        data object OverlaysChanged : Event

        /** The app set another background, which [background] holds. */
        data object BackgroundChanged : Event

        /** Where [permission] stands changed. */
        class PermissionChanged(val permission: Permission) : Event

        /** The app asks for [request]. */
        class Capture(val request: CaptureRequest) : Event

        /** [request], a recording, has started as [platform], so captures after it may run. */
        class CaptureStarted(val request: CaptureRequest, val platform: PlatformRecording) : Event

        /** [request] is over, or its caller gave it up. */
        class CaptureDone(val request: CaptureRequest) : Event

        /** The app asks to set a control, as [request]. */
        class Control(val request: ControlRequest) : Event

        /**
         * [request] is over: set, with [update] to make to [controls], or failed or given up,
         * with none.
         */
        class ControlDone(
            val request: ControlRequest,
            val update: ((CameraControls) -> CameraControls)?,
        ) : Event
    }

    /**
     * One control asked of the session, which the loop lets go ahead where the camera can and
     * stops as the camera closes or is interrupted. Its deferreds may be completed from any
     * thread.
     */
    private class ControlRequest(
        /** Why the camera can't take it, as its capabilities stand, or null where it can. */
        val needs: (CameraCapabilities) -> ControlFailure?,
        /**
         * Whether it's a setting the session keeps or sees to itself on a camera, which needs no
         * platform controls there: the picture format, or a photo mode it processes itself.
         */
        val sessionsOwn: (OpenedCamera) -> Boolean = { false },
    ) {
        /** The camera's controls once it may go ahead, or why it may not. */
        val answer = CompletableDeferred<Granted>()

        /** Why the loop stopped it, once it has. */
        val stopped = CompletableDeferred<ControlFailure>()

        /** Completed once the loop has written what came of it to [controls]. */
        val written = CompletableDeferred<Unit>()

        /** The camera it was let go ahead on. The loop's alone. */
        var camera: OpenedCamera? = null

        /** Answers that it may not go ahead, for [failure]. */
        fun refuse(failure: ControlFailure) {
            answer.completeExceptionally(ControlException(failure))
        }
    }

    /** What a [ControlRequest] that may go ahead goes ahead with. */
    private class Granted(
        /** The camera's controls. */
        val control: CameraControl,
        /** What the camera can do as it was let go ahead. */
        val capabilities: CameraCapabilities,
        /** The camera. */
        val camera: CameraInfo,
    )

    /** What a control came to: [value] for its caller, and [update] to make to [controls]. */
    private class Applied<out T>(
        /** What the caller is told. */
        val value: T,
        /** The change to [controls], or null where it changes none. */
        val update: ((CameraControls) -> CameraControls)?,
    )

    /**
     * One capture asked of the session, which the loop lets run in turn and stops as the camera
     * closes or is interrupted. Its deferreds may be completed from any thread.
     */
    private class CaptureRequest(
        /** What it captures. */
        val kind: CaptureKind,
        /** The flash it asks for, or null where it fires none. */
        val flash: FlashMode?,
        /** Whether it records sound. */
        val audio: Boolean,
    ) {
        /** The camera's capture once it may run, or why it may not. */
        val answer = CompletableDeferred<CameraCapture>()

        /** Why the loop stopped it, once it has. */
        val stopped = CompletableDeferred<CaptureFailure>()

        /** The camera it runs on, once it may. The loop's alone. */
        var camera: OpenedCamera? = null

        /** The platform's recording, once a recording has started. The loop's alone. */
        var platform: PlatformRecording? = null

        /**
         * What a picture or burst is written as, set by the loop as it lets it run, and read by
         * the caller once it may.
         */
        var format: PictureFormat = PictureFormat.JPEG

        /**
         * What the camera could do as the loop let it go ahead, for a bracket to hold its steps
         * to. Written by the loop before the capture starts, and read by it after.
         */
        var capabilities: CameraCapabilities? = null

        /**
         * How a recording is taken, from the controls as the loop let it go ahead. Written by the
         * loop before the recording starts.
         */
        var mode: VideoMode = VideoMode()

        /** Answers that it may not run, for [failure]. */
        fun refuse(failure: CaptureFailure) {
            answer.completeExceptionally(CaptureException(failure))
        }
    }

    /** What a [CaptureRequest] captures. */
    private enum class CaptureKind {
        /** One picture, from [takePicture]. */
        PICTURE,

        /** Pictures in quick succession, from [takeBurst]. */
        BURST,

        /** A picture for each exposure step, from [takeExposureBracket]. */
        BRACKET,

        /** A panorama, from [startPanorama], which takes the camera's frames while it runs. */
        PANORAMA,

        /** A video, from [startRecording]. */
        RECORDING,
    }
}

/**
 * [value] as this range takes it: held to the range, and where it has a step, rounded to the
 * nearest step from 0.
 */
internal fun SupportedRange.fit(value: Float): Float {
    val stepped = if (step > 0f) (value / step).roundToInt() * step else value
    return stepped.coerceIn(range)
}
