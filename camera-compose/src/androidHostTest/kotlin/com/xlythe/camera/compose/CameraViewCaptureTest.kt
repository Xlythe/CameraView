package com.xlythe.camera.compose

import android.Manifest
import android.content.pm.PackageManager
import android.graphics.BitmapFactory
import android.hardware.Camera
import android.media.CamcorderProfile
import android.media.MediaRecorder
import android.provider.MediaStore
import android.view.View
import android.view.ViewGroup
import androidx.activity.ComponentActivity
import androidx.compose.foundation.layout.requiredSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.Modifier
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.test.AndroidComposeUiTest
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.runAndroidComposeUiTest
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.LifecycleRegistry
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.xlythe.view.camera.CameraView
import com.xlythe.view.camera.MediaTags
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import org.junit.After
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import org.robolectric.shadows.ShadowCamcorderProfile
import org.robolectric.shadows.ShadowCamera
import org.robolectric.shadows.ShadowLooper
import org.robolectric.shadows.ShadowPausedAsyncTask
import java.io.File
import java.util.concurrent.TimeUnit
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/**
 * Captures on Android, through camera-view's own capture: what an open camera says it can do,
 * pictures written where the session says through the old camera API's backend, whose camera
 * Robolectric lets a test hand a picture back from, recordings, and what a capture given up
 * leaves.
 */
@OptIn(ExperimentalTestApi::class)
@RunWith(AndroidJUnit4::class)
// At API 34, as the module's other host tests are.
@Config(
    sdk = [34],
    shadows = [
        ShadowSurfaceTextureView::class, ShadowJpegCamera::class, ShadowWritingMediaRecorder::class,
        ShadowCameraExtensions::class,
    ],
)
class CameraViewCaptureTest {
    @get:Rule
    val folder = TemporaryFolder()

    private val app = RuntimeEnvironment.getApplication()

    @Before
    fun setUp() {
        ShadowJpegCamera.reset()
        ShadowWritingMediaRecorder.reset()
        Shadows.shadowOf(app).grantPermissions(Manifest.permission.CAMERA)
        Shadows.shadowOf(app.packageManager)
            .setSystemFeature(PackageManager.FEATURE_MICROPHONE, true)
        // camera-view writes a picture on AsyncTask's pool.
        ShadowPausedAsyncTask.overrideExecutor { it.run() }
    }

    @After
    fun tearDown() {
        CameraView.setDefaultBackend(CameraView.Backend.AUTO)
        ShadowCamera.clearCameraInfo()
    }

    /**
     * camera-view's Camera2 backend takes pictures, bursts and recordings; the rest is the
     * camera's, which here has no flash, and sound needs the microphone's permission.
     */
    @Test
    fun anOpenCameraSaysWhatItCaptures() = runAndroidComposeUiTest<ComponentActivity> {
        CameraView.setDefaultBackend(CameraView.Backend.CAMERA2)
        FakeCameras.addBackAndFront(app)
        val harness = compose()

        val open = harness.openAndWait("BACK")

        val view = assertNotNull(harness.view())
        val capabilities = open.capabilities
        assertEquals(Capability.Supported(Unit), capabilities.photo)
        assertEquals(Capability.Supported(Unit), capabilities.video)
        assertEquals(Capability.Supported(Unit), capabilities.burst)
        assertEquals(Capability.Unsupported, capabilities.flash, "the camera has no flash")
        assertEquals(
            Capability.Unavailable(
                UnavailableReason.PermissionRequired(
                    Permission.MICROPHONE, PermissionStatus.REQUESTABLE)),
            capabilities.audio)
        assertEquals(supportedIf(view.isRecordingPauseSupported), capabilities.pause)
        assertEquals(supportedIf(view.isSnapshotWhileRecordingSupported), capabilities.snapshot)
        assertTrue(view.isRecordingPauseSupported, "every camera pauses from API 30")
        // As camera-view writes them, with a PNG wherever it writes a JPEG.
        val formats = capabilities.pictureFormats
        assertEquals(Capability.Supported(Unit), formats[PictureFormat.JPEG])
        assertEquals(Capability.Supported(Unit), formats[PictureFormat.PNG])
        assertEquals(supportedIf(view.isPictureFormatSupported(CameraView.PictureFormat.HEIF)), formats[PictureFormat.HEIF])
        assertEquals(supportedIf(view.isPictureFormatSupported(CameraView.PictureFormat.RAW)), formats[PictureFormat.RAW])
        assertEquals(
            supportedIf(view.isPictureFormatSupported(CameraView.PictureFormat.ULTRA_HDR)),
            formats[PictureFormat.ULTRA_HDR])
    }

    /**
     * A PNG is the camera's JPEG, taken at the highest quality and written again with its EXIF:
     * its pixels turned upright, as the JPEG says to turn them, and marked upright. Nothing of the
     * JPEG is left behind.
     */
    @Test
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    fun aPngIsTheCamerasJpegWrittenAgainWithItsExif() = runAndroidComposeUiTest<ComponentActivity> {
        val harness = composeOnTheOldApi()
        val view = assertNotNull(harness.view())
        val quality = view.pictureQuality
        val target = File(folder.root, "picture.png")

        val taking = harness.takePicture(MediaDestination.File(target.path), format = PictureFormat.PNG)
        await("the camera takes it") { ShadowJpegCamera.taking }
        assertEquals(CameraView.PictureFormat.JPEG, view.pictureFormat)
        assertEquals(100, view.pictureQuality, "the JPEG a PNG is written from loses as little as it can")
        ShadowJpegCamera.deliver()
        await("the picture is written") { taking.result != null }

        val media = taking.result!!.getOrThrow()
        assertEquals(MimeType.PNG, media.mimeType)
        assertEquals(quality, view.pictureQuality, "the quality is put back")
        val bytes = target.readBytes()
        assertEquals(listOf(0x89, 0x50, 0x4E, 0x47), bytes.take(4).map { it.toInt() and 0xFF })
        assertNotNull(BitmapFactory.decodeByteArray(bytes, 0, bytes.size), "it decodes")
        val exif = assertNotNull(ExifBlock.fromPicture(bytes), "the JPEG's EXIF")
        assertEquals(1L, exif.number(exif.primary, ExifBlock.TAG_ORIENTATION))
        assertEquals(MediaOrientation.NORMAL, media.orientation)
        assertEquals(listOf("picture.png"), folder.root.list()!!.toList(), "nothing else is left")
    }

    @Test
    fun aPictureIsWrittenWholeWhereTheSessionSays() = runAndroidComposeUiTest<ComponentActivity> {
        val harness = composeOnTheOldApi()
        val target = File(folder.root, "picture.jpg")

        val taking = harness.takePicture(MediaDestination.File(target.path))
        await("the camera takes it") { ShadowJpegCamera.taking }
        assertEquals(CameraView.Flash.OFF, assertNotNull(harness.view()).flash)
        ShadowJpegCamera.deliver()
        await("the picture is written") { taking.result != null }

        val media = taking.result!!.getOrThrow()
        assertEquals(target.path, assertIs<MediaSource.File>(media.source).path)
        assertEquals(MimeType.JPEG, media.mimeType)
        val bytes = target.readBytes()
        assertEquals(0xFF.toByte(), bytes[0])
        assertEquals(0xD8.toByte(), bytes[1])
        assertEquals(listOf("picture.jpg"), folder.root.list()!!.toList(), "nothing else is left")
        val tags = MediaTags.open(target)
        assertEquals(tags.rotation, media.orientation.rotationDegrees)
        assertEquals(tags.isMirrored, media.orientation.isMirrored)
        assertEquals(1, ShadowJpegCamera.requests)
    }

    @Test
    fun aPictureGivenUpBeforeItLandsLeavesNothing() = runAndroidComposeUiTest<ComponentActivity> {
        val harness = composeOnTheOldApi()
        val target = File(folder.root, "picture.jpg")

        val taking = harness.takePicture(MediaDestination.File(target.path))
        await("the camera takes it") { ShadowJpegCamera.taking }
        taking.job.cancel()
        waitForIdle()
        ShadowJpegCamera.deliver()
        idleFor(500)

        assertEquals(emptyList(), folder.root.list()!!.toList(), "the late picture is deleted")

        // And the camera takes the next.
        val next = harness.takePicture(MediaDestination.File(File(folder.root, "next.jpg").path))
        await("the camera takes the next") { ShadowJpegCamera.taking }
        ShadowJpegCamera.deliver()
        await("the next is written") { next.result != null }
        assertTrue(next.result!!.isSuccess)
    }

    @Test
    fun aPictureGoesToTheGallery() = runAndroidComposeUiTest<ComponentActivity> {
        val harness = composeOnTheOldApi()

        val taking = harness.takePicture(MediaDestination.Library)
        await("the camera takes it") { ShadowJpegCamera.taking }
        ShadowJpegCamera.deliver()
        await("the picture is filed") { taking.result != null }

        val reference = assertIs<MediaSource.Library>(taking.result!!.getOrThrow().source).reference
        assertTrue(
            reference.value.startsWith(MediaStore.Images.Media.EXTERNAL_CONTENT_URI.toString()),
            reference.value)
    }

    @Test
    fun aForcedFlashOnACameraWithoutOneIsRefused() = runAndroidComposeUiTest<ComponentActivity> {
        CameraView.setDefaultBackend(CameraView.Backend.CAMERA2)
        FakeCameras.addBackAndFront(app)
        val harness = compose()
        harness.openAndWait("BACK")

        val taking = harness.takePicture(
            MediaDestination.File(File(folder.root, "picture.jpg").path), FlashMode.ON)
        await("the session answers") { taking.result != null }

        val failure = assertIs<CaptureException>(taking.result!!.exceptionOrNull()).failure
        assertEquals(CaptureFailure.Unsupported, failure)
        assertEquals(emptyList(), folder.root.list()!!.toList())
    }

    /**
     * A recording without sound runs without the microphone's permission, and its file is the
     * recorder's, moved where the session says once it stops.
     */
    @Test
    fun aRecordingIsWrittenWhereTheSessionSays() = runAndroidComposeUiTest<ComponentActivity> {
        val harness = composeOnTheOldApi()
        val target = File(folder.root, "video.mp4")

        val starting = harness.startRecording(MediaDestination.File(target.path))
        await("the recording starts") { starting.result != null }
        val recording = starting.result!!.getOrThrow()
        assertEquals(1, ShadowWritingMediaRecorder.started, "returned once the recorder started")
        assertEquals(RecordingState.RECORDING, recording.state.value)
        assertTrue(assertNotNull(harness.view()).isRecording)
        assertTrue(!target.exists(), "written aside until it stops")

        val stopping = harness.stop(recording)
        await("the recording is written") { stopping.result != null }

        val media = stopping.result!!.getOrThrow()
        assertEquals(target.path, assertIs<MediaSource.File>(media.source).path)
        assertEquals(MimeType.MP4, media.mimeType)
        assertEquals(ShadowWritingMediaRecorder.CONTENT.toList(), target.readBytes().toList())
        assertEquals(listOf("video.mp4"), folder.root.list()!!.toList(), "nothing else is left")
        assertEquals(RecordingState.ENDED, recording.state.value)
        assertTrue(!assertNotNull(harness.view()).isRecording)
    }

    /** A recording cancelled stops the camera's, and leaves nothing of what it wrote. */
    @Test
    fun aCancelledRecordingLeavesNothing() = runAndroidComposeUiTest<ComponentActivity> {
        val harness = composeOnTheOldApi()

        val starting = harness.startRecording(
            MediaDestination.File(File(folder.root, "video.mp4").path))
        await("the recording starts") { starting.result != null }
        val recording = starting.result!!.getOrThrow()
        recording.cancel()
        val ending = harness.stop(recording, await = true)
        await("the recording ends") { ending.result != null }

        val failure = assertIs<CaptureException>(ending.result!!.exceptionOrNull()).failure
        assertEquals(CaptureFailure.Cancelled, failure)
        assertTrue(!assertNotNull(harness.view()).isRecording, "the camera's recording stopped")
        idleFor(500)
        assertEquals(emptyList(), folder.root.list()!!.toList(), "nothing is left")
    }

    /** A session over the old camera API's back camera, open and streaming. */
    private fun AndroidComposeUiTest<ComponentActivity>.composeOnTheOldApi(): Harness {
        CameraView.setDefaultBackend(CameraView.Backend.LEGACY)
        ShadowCamera.addCameraInfo(0, Camera.CameraInfo().apply {
            facing = Camera.CameraInfo.CAMERA_FACING_BACK
            orientation = 90
        })
        // The recorder's profiles, which a recording's setup reads.
        for (quality in RECORDER_QUALITIES) {
            ShadowCamcorderProfile.addProfile(
                0, quality,
                ShadowCamcorderProfile.createProfile(
                    30, quality, MediaRecorder.OutputFormat.MPEG_4, MediaRecorder.VideoEncoder.H264,
                    8_000_000, 30, 1280, 720, MediaRecorder.AudioEncoder.AAC, 96_000, 44_100, 1))
        }
        val harness = compose()
        harness.openAndWait("BACK")
        return harness
    }

    /** A picture asked of the session: the coroutine asking, and how it came out once it has. */
    private class Taking(
        /** The coroutine waiting for the picture. */
        val job: Job,
    ) {
        /** The picture, or why there's none, once the session has answered. */
        @Volatile
        var result: Result<Media>? = null
    }

    /** Something asked of the session, and how it came out once it has. */
    private class Asked<T> {
        /** What the session answered, or why it didn't, once it has. */
        @Volatile
        var result: Result<T>? = null
    }

    /** A session in a viewfinder, and what a test asks of it. */
    private class Harness(
        /** The test composing it. */
        private val test: AndroidComposeUiTest<ComponentActivity>,
    ) {
        /** The session, once composed. */
        lateinit var session: CameraSession

        /** The composition's scope, to ask the session in. */
        lateinit var scope: CoroutineScope

        /** How the viewfinder places the frames. */
        val contentScale = mutableStateOf(ContentScale.Crop)

        /** The lifecycle the session runs in, resumed. */
        val lifecycle = object : LifecycleOwner {
            /** Where the lifecycle stands. */
            val registry = LifecycleRegistry(this).apply { currentState = Lifecycle.State.RESUMED }

            override val lifecycle: Lifecycle
                get() = registry
        }

        /** The camera-view the viewfinder shows. */
        fun view(): BridgedCameraView? = test.cameraView()

        /** Opens the camera named [id] and waits until it streams. */
        fun openAndWait(id: String): CameraSessionState.Open {
            var result: CameraSessionState? = null
            scope.launch { result = session.open(CameraId(id)) }
            test.await("$id opens") { result != null }
            return assertIs<CameraSessionState.Open>(result)
        }

        /**
         * Asks the session for a picture into [destination], with the flash at [flash], in
         * [format].
         */
        fun takePicture(
            destination: MediaDestination,
            flash: FlashMode = FlashMode.OFF,
            format: PictureFormat = PictureFormat.JPEG,
        ): Taking {
            lateinit var taking: Taking
            val job = scope.launch(start = CoroutineStart.LAZY) {
                taking.result = runCatching {
                    session.setPictureFormat(format)
                    session.takePicture(destination, PictureOptions(flash))
                }
            }
            taking = Taking(job)
            job.start()
            return taking
        }

        /** Asks the session to record into [destination], without sound. */
        fun startRecording(destination: MediaDestination): Asked<Recording> {
            val asked = Asked<Recording>()
            scope.launch {
                asked.result = runCatching {
                    session.startRecording(destination, RecordingOptions(audio = false))
                }
            }
            return asked
        }

        /** Stops [recording], or with [await] only waits for it to end. */
        fun stop(recording: Recording, await: Boolean = false): Asked<Media> {
            val asked = Asked<Media>()
            scope.launch {
                asked.result = runCatching { if (await) recording.await() else recording.stop() }
            }
            return asked
        }
    }

    /** Composes a session and a viewfinder over it. */
    private fun AndroidComposeUiTest<ComponentActivity>.compose(): Harness {
        val harness = Harness(this)
        setContent {
            CompositionLocalProvider(LocalLifecycleOwner provides harness.lifecycle) {
                Content(harness)
            }
        }
        waitForIdle()
        return harness
    }

    @Composable
    private fun Content(harness: Harness) {
        val session = rememberCameraSession()
        val scope = rememberCoroutineScope()
        SideEffect {
            harness.session = session
            harness.scope = scope
        }
        val side = with(LocalDensity.current) { VIEW_PIXELS.toDp() }
        Viewfinder(
            session, Modifier.requiredSize(side, side), contentScale = harness.contentScale.value)
    }

    private companion object {
        /** The viewfinder's side, in pixels: square, a shape no camera streams. */
        const val VIEW_PIXELS = 320

        /** The recorder profiles camera-view may ask the old API's camera for. */
        val RECORDER_QUALITIES = intArrayOf(
            CamcorderProfile.QUALITY_LOW, CamcorderProfile.QUALITY_HIGH,
            CamcorderProfile.QUALITY_480P, CamcorderProfile.QUALITY_720P,
            CamcorderProfile.QUALITY_1080P)

        /** Supported where [supported], and otherwise unsupported. */
        fun supportedIf(supported: Boolean): Capability<Unit> =
            if (supported) Capability.Supported(Unit) else Capability.Unsupported
    }
}

/** Lets the main looper run, and its clock advance, until [condition] holds. */
@OptIn(ExperimentalTestApi::class)
private fun AndroidComposeUiTest<*>.await(description: String, condition: () -> Boolean) {
    val deadline = System.currentTimeMillis() + 10_000
    while (!condition()) {
        check(System.currentTimeMillis() < deadline) { "Timed out waiting until $description" }
        waitForIdle()
        ShadowLooper.idleMainLooper(FRAME_MILLIS, TimeUnit.MILLISECONDS)
        Thread.sleep(2)
    }
    waitForIdle()
}

/** Lets [millis] of the main looper's time pass, and real time with it for the writes. */
@OptIn(ExperimentalTestApi::class)
private fun AndroidComposeUiTest<*>.idleFor(millis: Long) {
    var left = millis
    while (left > 0) {
        waitForIdle()
        ShadowLooper.idleMainLooper(FRAME_MILLIS, TimeUnit.MILLISECONDS)
        Thread.sleep(2)
        left -= FRAME_MILLIS
    }
    waitForIdle()
}

/** The camera-view behind the viewfinder, while one shows it. */
@OptIn(ExperimentalTestApi::class)
private fun AndroidComposeUiTest<*>.cameraView(): BridgedCameraView? {
    fun View.find(): BridgedCameraView? = when (this) {
        is BridgedCameraView -> this
        is ViewGroup ->
            (0 until childCount).firstNotNullOfOrNull { getChildAt(it).find() }
        else -> null
    }
    return assertNotNull(activity).window.decorView.find()
}

/** A frame's worth of the main looper's time. */
private const val FRAME_MILLIS = 16L
