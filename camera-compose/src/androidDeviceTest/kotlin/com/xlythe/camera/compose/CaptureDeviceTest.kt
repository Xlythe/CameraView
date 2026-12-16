package com.xlythe.camera.compose

import android.Manifest
import android.app.Activity
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Color
import android.graphics.Matrix
import android.media.MediaMetadataRetriever
import android.net.Uri
import android.os.Build
import android.os.Handler
import android.os.HandlerThread
import android.os.SystemClock
import android.util.Log
import android.view.PixelCopy
import android.view.View
import android.view.ViewGroup
import android.view.Window
import androidx.core.content.ContextCompat
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.filters.SdkSuppress
import androidx.test.platform.app.InstrumentationRegistry
import com.xlythe.view.camera.CameraView
import com.xlythe.view.camera.CaptureResult
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assume.assumeFalse
import org.junit.Assume.assumeTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.sqrt
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/**
 * The shared capture commands on a real camera, through the backend the run names with
 * `-e backend CAMERA2`, `CAMERA_X` or `LEGACY`: pictures from the front and back cameras, a
 * five-second recording with sound, one without, one cancelled, one paused, a picture during a
 * recording, a burst, and a picture filed in the gallery.
 *
 * Every capture is measured on the device, reported as numbers under the log tag [TAG], and
 * deleted. No picture or video leaves the device. The flash is off for every capture and the
 * camera's sounds are silenced.
 */
@RunWith(AndroidJUnit4::class)
// PixelCopy of a window, which the preview is compared from.
@SdkSuppress(minSdkVersion = 26)
class CaptureDeviceTest {
    /** What runs the test, and the activity's main thread. */
    private val instrumentation = InstrumentationRegistry.getInstrumentation()

    /** The test package, whose permissions the run grants or not. */
    private val context = instrumentation.targetContext

    /** The backend this run drives. */
    private val backend: CameraView.Backend = CameraView.Backend.valueOf(
        InstrumentationRegistry.getArguments().getString("backend") ?: "CAMERA2")

    /** A thread for PixelCopy's answers, since the test thread waits for them. */
    private val copies = HandlerThread("copies").apply { start() }

    /** Where this run's captures are written, and deleted from. */
    private val folder = File(context.cacheDir, "capture-device-test")

    @Before
    fun setUp() {
        folder.deleteRecursively()
        folder.mkdirs()
        instrumentation.runOnMainSync {
            CameraView.setDefaultBackend(backend)
            Scene.reset()
        }
    }

    @After
    fun tearDown() {
        // Whatever a failed test left goes too.
        folder.deleteRecursively()
        instrumentation.runOnMainSync {
            Scene.reset()
            CameraView.setDefaultBackend(CameraView.Backend.AUTO)
        }
        copies.quitSafely()
    }

    /**
     * A picture from each camera: how long from the shutter to the written picture, its size, its
     * shape against the viewfinder's, and whether it's mirrored as the preview showed it.
     */
    @Test
    fun eachCameraTakesWhatTheViewfinderShows() {
        assumeTrue("the camera permission is granted", granted(Manifest.permission.CAMERA))
        withViewfinder { scenario, session ->
            val cameras = session.cameras.value.filter { it.facing != CameraFacing.EXTERNAL }
            for (camera in cameras) {
                val (open, view) = open(scenario, camera.id)
                val preview = thumbnail(scenario, view)
                val viewShape = onMain { view.width.toFloat() / view.height }
                val file = File(folder, "${camera.id.value}.jpg")

                val started = SystemClock.elapsedRealtimeNanos()
                val media = runBlocking {
                    session.takePicture(MediaDestination.File(file.path), PictureOptions(FlashMode.OFF))
                }
                val millis = (SystemClock.elapsedRealtimeNanos() - started) / 1_000_000

                assertEquals(file.path, assertIs<MediaSource.File>(media.source).path)
                val bytes = file.length()
                val (width, height) = bounds(file)
                val upright = upright(file, media.orientation)
                val shape = upright.width.toFloat() / upright.height
                val small = thumbnailOf(upright)
                val asShown = correlation(preview, small)
                val mirrored = correlation(preview, mirror(small))
                // Left to right only: how bright each column is, which a mirror reverses.
                val columnsAsShown = correlation(columns(preview), columns(small))
                val columnsMirrored = correlation(columns(preview), columns(mirror(small)))
                report(
                    "picture",
                    "facing" to camera.facing,
                    "shutterToMediaMs" to millis,
                    "bytes" to bytes,
                    "stored" to "${width}x$height",
                    "orientation" to media.orientation,
                    "shape" to "%.3f".format(shape),
                    "viewShape" to "%.3f".format(viewShape),
                    "previewMirrored" to open.preview?.mirrored,
                    "asShownR" to "%.2f".format(asShown),
                    "mirroredR" to "%.2f".format(mirrored),
                    "columnsAsShownR" to "%.2f".format(columnsAsShown),
                    "columnsMirroredR" to "%.2f".format(columnsMirrored),
                    "snapshot" to open.capabilities.snapshot,
                    "pause" to open.capabilities.pause,
                    "flash" to open.capabilities.flash,
                )
                assertTrue(bytes > 0 && width > 0 && height > 0, "a picture was written")
                assertTrue(abs(shape - viewShape) < 0.02f, "the viewfinder's shape: $shape, $viewShape")
                if (max(abs(asShown), abs(mirrored)) > CONCLUSIVE) {
                    assertTrue(asShown > mirrored, "mirrored as the preview: $asShown, $mirrored")
                }
                file.delete()
                upright.recycle()
            }
        }
    }

    /**
     * A picture in each photo mode each camera takes: how long it took, its shape against the
     * viewfinder's, and what its EXIF says of the processing; and that recording waits for the
     * mode to be off.
     */
    @Test
    fun eachCameraTakesPicturesInItsPhotoModes() {
        assumeTrue("the camera permission is granted", granted(Manifest.permission.CAMERA))
        withViewfinder { scenario, session ->
            val cameras = session.cameras.value.filter { it.facing != CameraFacing.EXTERNAL }
            var taken = 0
            for (camera in cameras) {
                val (open, view) = open(scenario, camera.id)
                val viewShape = onMain { view.width.toFloat() / view.height }
                val pending = Capability.Unavailable(UnavailableReason.Pending)
                val known = await("the camera says which photo modes it takes") {
                    (session.state.value as? CameraSessionState.Open)?.capabilities
                        ?.takeIf { pending !in it.photoModes.values }
                }
                report(
                    "photoModes",
                    "facing" to camera.facing,
                    "atOpen" to open.capabilities.photoModes.values.toSet(),
                    "modes" to known.photoModes,
                )
                val modes = listOf(PhotoMode.NIGHT, PhotoMode.HDR, PhotoMode.AUTO, PhotoMode.FACE_RETOUCH)
                    .filter { known.photoModes[it] is Capability.Supported }
                for (mode in modes) {
                    runBlocking { session.setPhotoMode(mode) }
                    val inMode = assertIs<CameraSessionState.Open>(session.state.value).capabilities
                    assertEquals(Capability.Unavailable(UnavailableReason.Combination), inMode.video)
                    assertEquals(mode, onMain { view.photoMode }.let { modeOf(it) })
                    Thread.sleep(SETTLE_MILLIS)
                    val file = File(folder, "${camera.id.value}-$mode.jpg")

                    val started = SystemClock.elapsedRealtimeNanos()
                    val media = runBlocking {
                        session.takePicture(MediaDestination.File(file.path), PictureOptions(FlashMode.OFF))
                    }
                    val millis = (SystemClock.elapsedRealtimeNanos() - started) / 1_000_000

                    val (width, height) = bounds(file)
                    val upright = upright(file, media.orientation)
                    val shape = upright.width.toFloat() / upright.height
                    val exif = android.media.ExifInterface(file.path)
                    report(
                        "photoMode",
                        "facing" to camera.facing,
                        "mode" to mode,
                        "shutterToMediaMs" to millis,
                        "bytes" to file.length(),
                        "stored" to "${width}x$height",
                        "shape" to "%.3f".format(shape),
                        "viewShape" to "%.3f".format(viewShape),
                        "customRendered" to exif.getAttribute(android.media.ExifInterface.TAG_CUSTOM_RENDERED),
                        "sceneCaptureType" to exif.getAttribute(android.media.ExifInterface.TAG_SCENE_CAPTURE_TYPE),
                    )
                    assertTrue(file.length() > 0 && width > 0 && height > 0, "a picture was written")
                    assertTrue(abs(shape - viewShape) < 0.02f, "the viewfinder's shape: $shape, $viewShape")
                    file.delete()
                    upright.recycle()
                    taken++
                }
                runBlocking { session.setPhotoMode(null) }
                val after = assertIs<CameraSessionState.Open>(session.state.value).capabilities
                assertEquals(Capability.Supported(Unit), after.video)
                assertEquals(CameraView.PhotoMode.NONE, onMain { view.photoMode })
            }
            assertTrue(taken > 0, "some camera takes a photo mode")
        }
    }

    /** The shared mode for camera-view's number, or null for none. */
    private fun modeOf(cameraView: Int): PhotoMode? =
        PhotoMode.entries.firstOrNull { it.toCameraView() == cameraView }

    /**
     * Five seconds with sound: how long it took to start and stop, and what the file holds, which
     * is about as long as the session counted. camera-view's own CameraView records five seconds
     * too, for comparison.
     */
    @Test
    fun aRecordingWithSoundHoldsFiveSeconds() {
        assumeTrue("the camera permission is granted", granted(Manifest.permission.CAMERA))
        assumeTrue("the microphone permission is granted", granted(Manifest.permission.RECORD_AUDIO))
        val alone = recordAlone(5_000)
        withViewfinder { scenario, session ->
            val (open, view) = open(scenario, CameraId("BACK"))
            val file = File(folder, "five.mp4")

            var started = SystemClock.elapsedRealtimeNanos()
            val recording = runBlocking {
                session.startRecording(MediaDestination.File(file.path), RecordingOptions(audio = true))
            }
            val startMillis = (SystemClock.elapsedRealtimeNanos() - started) / 1_000_000
            Thread.sleep(5_000)
            val progress = recording.progress.value
            started = SystemClock.elapsedRealtimeNanos()
            val media = runBlocking { recording.stop() }
            val stopMillis = (SystemClock.elapsedRealtimeNanos() - started) / 1_000_000

            val video = readVideo(file)
            val counted = recording.progress.value.duration.inWholeMilliseconds
            report(
                "recording",
                "startMs" to startMillis,
                "stopMs" to stopMillis,
                "progressMs" to progress.duration.inWholeMilliseconds,
                "progressBytes" to progress.bytesWritten,
                "countedMs" to counted,
                "orientation" to media.orientation,
                "viewShape" to "%.3f".format(onMain { view.width.toFloat() / view.height }),
                "format" to "${open.format.resolution.width}x${open.format.resolution.height}",
                *video.fields(),
                "aloneDurationMs" to alone.durationMs,
                "aloneSize" to alone.size,
                "aloneBytes" to alone.bytes,
            )
            assertEquals(RecordingState.ENDED, recording.state.value)
            assertTrue(video.hasAudio, "it has sound")
            assertTrue(video.bytes > 0)
            // As long as counted, where camera-view records as long; never shorter than it does.
            assertTrue(
                video.durationMs < counted + 1_000 &&
                    video.durationMs > minOf(counted, alone.durationMs) - 1_000,
                "as long as counted (${counted}) or as camera-view records (${alone.durationMs}): " +
                    "${video.durationMs}")
            file.delete()
        }
    }

    /** A recording without sound has no sound track. */
    @Test
    fun aRecordingWithoutSoundHasNoSoundTrack() {
        assumeTrue("the camera permission is granted", granted(Manifest.permission.CAMERA))
        withViewfinder { scenario, session ->
            open(scenario, CameraId("BACK"))
            val file = File(folder, "silent.mp4")

            val recording = runBlocking {
                session.startRecording(MediaDestination.File(file.path), RecordingOptions(audio = false))
            }
            Thread.sleep(2_000)
            runBlocking { recording.stop() }

            val video = readVideo(file)
            report(
                "silent",
                "microphone" to granted(Manifest.permission.RECORD_AUDIO),
                *video.fields())
            assertTrue(!video.hasAudio, "no sound track")
            assertTrue(video.durationMs > 0, "it recorded")
            file.delete()
        }
    }

    /**
     * Run with the microphone's permission revoked: a recording with sound is refused as the
     * permission says, and one without records.
     */
    @Test
    fun withoutTheMicrophoneOnlyARecordingWithoutSoundRuns() {
        assumeTrue("the camera permission is granted", granted(Manifest.permission.CAMERA))
        assumeFalse("the microphone permission is revoked", granted(Manifest.permission.RECORD_AUDIO))
        withViewfinder { scenario, session ->
            val (open) = open(scenario, CameraId("BACK"))
            val refused = runBlocking {
                runCatching {
                    session.startRecording(
                        MediaDestination.File(File(folder, "sound.mp4").path),
                        RecordingOptions(audio = true))
                }
            }
            val failure = assertIs<CaptureException>(refused.exceptionOrNull()).failure
            report("noMicrophone", "audio" to open.capabilities.audio, "refusal" to failure)
            assertIs<CaptureFailure.Unavailable>(failure)
        }
        aRecordingWithoutSoundHasNoSoundTrack()
    }

    /** A recording cancelled after two seconds leaves nothing, and the camera records again. */
    @Test
    fun aCancelledRecordingLeavesNothing() {
        assumeTrue("the camera permission is granted", granted(Manifest.permission.CAMERA))
        assumeTrue("the microphone permission is granted", granted(Manifest.permission.RECORD_AUDIO))
        withViewfinder { scenario, session ->
            open(scenario, CameraId("BACK"))
            val file = File(folder, "cancelled.mp4")
            val recording = runBlocking {
                session.startRecording(MediaDestination.File(file.path), RecordingOptions())
            }
            Thread.sleep(2_000)

            val started = SystemClock.elapsedRealtimeNanos()
            recording.cancel()
            val outcome = runBlocking { runCatching { recording.await() } }
            val millis = (SystemClock.elapsedRealtimeNanos() - started) / 1_000_000
            // What the recorder writes as it finishes lands after the cancel, and is deleted as
            // it lands.
            val left = folder.list()!!.size
            await("nothing is left") { folder.list()!!.isEmpty().takeIf { it } }
            val cleanMillis = (SystemClock.elapsedRealtimeNanos() - started) / 1_000_000

            report(
                "cancelled",
                "cancelToEndMs" to millis,
                "leftAtEnd" to left,
                "cancelToCleanMs" to cleanMillis)
            assertEquals(
                CaptureFailure.Cancelled,
                assertIs<CaptureException>(outcome.exceptionOrNull()).failure)

            val next = runBlocking {
                session.startRecording(
                    MediaDestination.File(File(folder, "next.mp4").path), RecordingOptions())
            }
            Thread.sleep(2_000)
            runBlocking { next.stop() }
            File(folder, "next.mp4").delete()
        }
    }

    /**
     * Paused for a second and a half, a recording holds only the time it recorded, as camera-view's
     * own CameraView's does.
     */
    @Test
    fun aPausedRecordingLeavesThePauseOut() {
        assumeTrue("the camera permission is granted", granted(Manifest.permission.CAMERA))
        assumeTrue("the microphone permission is granted", granted(Manifest.permission.RECORD_AUDIO))
        val alone = recordAlone(4_000, Pause(after = 2_000, lasting = 1_500))
        withViewfinder { scenario, session ->
            val (open) = open(scenario, CameraId("BACK"))
            assumeTrue("the camera pauses", open.capabilities.pause is Capability.Supported)
            val file = File(folder, "paused.mp4")
            val recording = runBlocking {
                session.startRecording(MediaDestination.File(file.path), RecordingOptions())
            }
            Thread.sleep(2_000)
            runBlocking { recording.pause() }
            assertEquals(RecordingState.PAUSED, recording.state.value)
            Thread.sleep(1_500)
            runBlocking { recording.resume() }
            Thread.sleep(2_000)
            runBlocking { recording.stop() }

            val video = readVideo(file)
            val progress = recording.progress.value.duration.inWholeMilliseconds
            report(
                "paused",
                "progressMs" to progress,
                *video.fields(),
                "aloneDurationMs" to alone.durationMs)
            // With the pause, it would hold five and a half seconds; at most what camera-view's own
            // pause leaves in.
            assertTrue(
                video.durationMs in 1..maxOf(4_800, alone.durationMs + 700),
                "the pause left out as camera-view leaves it out (${alone.durationMs}): " +
                    "${video.durationMs}")
            assertTrue(abs(progress - 4_000) < 400, "counted without the pause: $progress")
            file.delete()
        }
    }

    /** A picture during a recording, where the camera takes one beside it, leaves it running. */
    @Test
    fun aPictureDuringARecording() {
        assumeTrue("the camera permission is granted", granted(Manifest.permission.CAMERA))
        assumeTrue("the microphone permission is granted", granted(Manifest.permission.RECORD_AUDIO))
        withViewfinder { scenario, session ->
            val (open) = open(scenario, CameraId("BACK"))
            val video = File(folder, "beside.mp4")
            val recording = runBlocking {
                session.startRecording(MediaDestination.File(video.path), RecordingOptions())
            }
            Thread.sleep(1_500)
            val picture = File(folder, "beside.jpg")
            val started = SystemClock.elapsedRealtimeNanos()
            val taken = runBlocking {
                runCatching {
                    session.takePicture(
                        MediaDestination.File(picture.path), PictureOptions(FlashMode.OFF))
                }
            }
            val millis = (SystemClock.elapsedRealtimeNanos() - started) / 1_000_000
            Thread.sleep(1_000)
            runBlocking { recording.stop() }

            val supported = open.capabilities.snapshot is Capability.Supported
            val stored = if (picture.exists()) bounds(picture) else 0 to 0
            report(
                "snapshot",
                "supported" to supported,
                "outcome" to (taken.exceptionOrNull() ?: "taken"),
                "shutterToMediaMs" to millis,
                "bytes" to picture.length(),
                "stored" to "${stored.first}x${stored.second}",
                *readVideo(video).fields(),
            )
            if (supported) {
                assertTrue(taken.isSuccess, "taken beside the recording: ${taken.exceptionOrNull()}")
            } else {
                assertEquals(
                    CaptureFailure.Unsupported,
                    assertIs<CaptureException>(taken.exceptionOrNull()).failure)
            }
            picture.delete()
            video.delete()
        }
    }

    /** Three pictures in quick succession, each where its index says. */
    @Test
    fun aBurstTakesThreePictures() {
        assumeTrue("the camera permission is granted", granted(Manifest.permission.CAMERA))
        withViewfinder { scenario, session ->
            open(scenario, CameraId("BACK"))
            val started = SystemClock.elapsedRealtimeNanos()
            val pictures = runBlocking {
                session.takeBurst(
                    3, { MediaDestination.File(File(folder, "burst-$it.jpg").path) },
                    PictureOptions(FlashMode.OFF)).toList()
            }
            val millis = (SystemClock.elapsedRealtimeNanos() - started) / 1_000_000
            val files = pictures.map { File(assertIs<MediaSource.File>(it.source).path) }
            report(
                "burst",
                "count" to pictures.size,
                "totalMs" to millis,
                "bytes" to files.map { it.length() },
                "stored" to files.map { bounds(it).let { (w, h) -> "${w}x$h" } },
            )
            assertEquals(3, pictures.size)
            assertEquals((0..2).map { "burst-$it.jpg" }, files.map { it.name })
            files.forEach { it.delete() }
        }
    }

    /** A picture filed in the gallery, read back by its content URI there, and deleted. */
    @Test
    fun aPictureIsFiledInTheGallery() {
        assumeTrue("the camera permission is granted", granted(Manifest.permission.CAMERA))
        // Below API 29 filing needs a storage permission this test package doesn't ask for.
        assumeTrue("MediaStore files the app's own items", Build.VERSION.SDK_INT >= 29)
        withViewfinder { scenario, session ->
            open(scenario, CameraId("BACK"))
            val started = SystemClock.elapsedRealtimeNanos()
            val media = runBlocking {
                session.takePicture(MediaDestination.Library, PictureOptions(FlashMode.OFF))
            }
            val millis = (SystemClock.elapsedRealtimeNanos() - started) / 1_000_000
            val uri = Uri.parse(assertIs<MediaSource.Library>(media.source).reference.value)
            val bytes = context.contentResolver.openFileDescriptor(uri, "r")!!.use { it.statSize }
            val deleted = context.contentResolver.delete(uri, null, null)
            report(
                "gallery",
                "shutterToMediaMs" to millis,
                "bytes" to bytes,
                "collection" to uri.pathSegments.take(3).joinToString("/"),
                "deleted" to deleted)
            assertTrue(bytes > 0)
            assertEquals(1, deleted, "deleted again")
        }
    }

    /** A pause in a recording: [after] milliseconds in, [lasting] milliseconds long. */
    private class Pause(
        /** How long it records before the pause. */
        val after: Long,
        /** How long the pause lasts. */
        val lasting: Long,
    )

    /**
     * Records [millis] from the back camera with camera-view's own CameraView, without the shared
     * API, paused once as [pause] says, and returns what the file holds, which is deleted.
     */
    private fun recordAlone(millis: Long, pause: Pause? = null): Video =
        ActivityScenario.launch(ViewfinderActivity::class.java).use {
            set {
                Scene.facing = CameraView.LensFacing.BACK
                Scene.mode = Scene.Mode.CAMERA_VIEW
            }
            val view = await("camera-view opens") { Scene.cameraView?.takeIf { it.isOpen } }
            set { view.flash = CameraView.Flash.OFF }
            assertEquals(backend, onMain { view.backend })
            Thread.sleep(SETTLE_MILLIS)
            val file = File(folder, "alone.mp4")
            val done = CountDownLatch(1)
            var result: CaptureResult? = null
            set {
                try {
                    view.startRecording(file) {
                        result = it
                        done.countDown()
                    }
                } catch (e: SecurityException) {
                    throw AssertionError("the microphone permission is granted", e)
                }
            }
            if (pause == null) {
                Thread.sleep(millis)
            } else {
                Thread.sleep(pause.after)
                set { view.pauseRecording() }
                Thread.sleep(pause.lasting)
                set { view.resumeRecording() }
                Thread.sleep(millis - pause.after)
            }
            set { view.stopRecording() }
            assertTrue(done.await(TIMEOUT_MILLIS, TimeUnit.MILLISECONDS), "camera-view finishes")
            assertIs<CaptureResult.Success>(result)
            try {
                readVideo(file)
            } finally {
                file.delete()
                // Back to the viewfinder for the session.
                set { Scene.reset() }
            }
        }

    /** Launches the viewfinder and runs [block] with its session once it's there. */
    private fun withViewfinder(block: (ActivityScenario<ViewfinderActivity>, CameraSession) -> Unit) {
        ActivityScenario.launch(ViewfinderActivity::class.java).use { scenario ->
            val session = await("the session") { Scene.session }
            await("cameras are listed") { session.cameras.value.takeIf { it.isNotEmpty() } }
            block(scenario, session)
            // Each test deletes what it captured, so anything left is the session's.
            assertEquals(emptyList(), folder.list()!!.toList(), "nothing but the captures")
            set { Scene.camera = null }
            await("closed") { session.state.value.takeIf { it == CameraSessionState.Closed } }
        }
    }

    /**
     * Opens [id] in the viewfinder, silences its sounds and turns its flash off, and waits for
     * its preview to settle.
     */
    private fun open(
        scenario: ActivityScenario<ViewfinderActivity>,
        id: CameraId,
    ): Pair<CameraSessionState.Open, BridgedCameraView> {
        set { Scene.open(id.value) }
        val open = assertIs<CameraSessionState.Open>(await("the session opens") { Scene.opened })
        val view = await("the viewfinder shows the camera") { bridged(scenario) }
        set {
            view.setShutterSoundEnabled(false)
            view.flash = CameraView.Flash.OFF
        }
        assertEquals(backend, onMain { view.backend })
        Thread.sleep(SETTLE_MILLIS)
        return open to view
    }

    /** The open camera's preview geometry. */
    private val CameraSessionState.Open.preview: PreviewGeometry?
        get() = Scene.session?.preview?.value?.geometry?.value

    /** What a video file holds, read on the device. */
    private class Video(
        /** Its length. */
        val durationMs: Long,
        /** Its frames' size, as stored. */
        val size: String,
        /** How far it turns to stand upright. */
        val rotation: Int,
        /** Whether it has a sound track. */
        val hasAudio: Boolean,
        /** The file's size. */
        val bytes: Long,
    ) {
        /** As fields to report. */
        fun fields(): Array<Pair<String, Any?>> = arrayOf(
            "durationMs" to durationMs, "size" to size, "rotation" to rotation,
            "hasAudio" to hasAudio, "bytes" to bytes)
    }

    /** Reads [file]'s length, size, turn and tracks on the device. */
    private fun readVideo(file: File): Video {
        val retriever = MediaMetadataRetriever()
        try {
            retriever.setDataSource(file.path)
            fun read(key: Int) = retriever.extractMetadata(key)
            return Video(
                durationMs = read(MediaMetadataRetriever.METADATA_KEY_DURATION)?.toLong() ?: 0,
                size = "${read(MediaMetadataRetriever.METADATA_KEY_VIDEO_WIDTH)}x" +
                    read(MediaMetadataRetriever.METADATA_KEY_VIDEO_HEIGHT),
                rotation = read(MediaMetadataRetriever.METADATA_KEY_VIDEO_ROTATION)?.toInt() ?: 0,
                hasAudio = read(MediaMetadataRetriever.METADATA_KEY_HAS_AUDIO) == "yes",
                bytes = file.length(),
            )
        } finally {
            retriever.release()
        }
    }

    /** A picture's stored size, read from its header. */
    private fun bounds(file: File): Pair<Int, Int> {
        val options = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeFile(file.path, options)
        return options.outWidth to options.outHeight
    }

    /** The picture in [file], small, turned upright as [orientation] says. */
    private fun upright(file: File, orientation: MediaOrientation): Bitmap {
        val (width, height) = bounds(file)
        val options = BitmapFactory.Options().apply {
            inSampleSize = Integer.highestOneBit(max(1, max(width, height) / 512))
        }
        val stored = assertNotNull(BitmapFactory.decodeFile(file.path, options))
        val matrix = Matrix().apply {
            postRotate(orientation.rotationDegrees.toFloat())
            if (orientation.isMirrored) postScale(-1f, 1f)
        }
        return Bitmap.createBitmap(stored, 0, 0, stored.width, stored.height, matrix, true)
            .also { if (it !== stored) stored.recycle() }
    }

    /** What [view] shows now, as a small grey picture. */
    private fun thumbnail(scenario: ActivityScenario<out Activity>, view: View): FloatArray {
        var window: Window? = null
        val origin = IntArray(2)
        scenario.onActivity {
            window = it.window
            view.getLocationInWindow(origin)
        }
        val decor = onMain { assertNotNull(window).decorView }
        val bitmap = Bitmap.createBitmap(decor.width, decor.height, Bitmap.Config.ARGB_8888)
        val done = CountDownLatch(1)
        var result = -1
        PixelCopy.request(assertNotNull(window), bitmap, { result = it; done.countDown() },
            Handler(copies.looper))
        assertTrue(done.await(5, TimeUnit.SECONDS) && result == PixelCopy.SUCCESS, "copied: $result")
        val region = Bitmap.createBitmap(bitmap, origin[0], origin[1], view.width, view.height)
        return thumbnailOf(region).also {
            region.recycle()
            bitmap.recycle()
        }
    }

    /** [bitmap] as a small grey picture, to compare with another. */
    private fun thumbnailOf(bitmap: Bitmap): FloatArray {
        val small = Bitmap.createScaledBitmap(bitmap, THUMBNAIL, THUMBNAIL, true)
        return FloatArray(THUMBNAIL * THUMBNAIL) {
            val pixel = small.getPixel(it % THUMBNAIL, it / THUMBNAIL)
            0.299f * Color.red(pixel) + 0.587f * Color.green(pixel) + 0.114f * Color.blue(pixel)
        }
    }

    /** The bridged CameraView, while the viewfinder shows one that streams. */
    private fun bridged(scenario: ActivityScenario<out Activity>): BridgedCameraView? {
        var view: BridgedCameraView? = null
        scenario.onActivity { view = it.window.decorView.find() }
        return view?.takeIf { onMain { it.isOpen } }
    }

    private fun View.find(): BridgedCameraView? = when (this) {
        is BridgedCameraView -> this
        is ViewGroup -> (0 until childCount).firstNotNullOfOrNull { getChildAt(it).find() }
        else -> null
    }

    private fun granted(permission: String): Boolean =
        ContextCompat.checkSelfPermission(context, permission) == PackageManager.PERMISSION_GRANTED

    /** Runs [action] on the main thread and waits for it. */
    private fun set(action: () -> Unit) = instrumentation.runOnMainSync(action)

    /** Reads [read] on the main thread. */
    private fun <T> onMain(read: () -> T): T {
        var value: Result<T>? = null
        instrumentation.runOnMainSync { value = runCatching(read) }
        return assertNotNull(value).getOrThrow()
    }

    /** Waits until [read] gives something, and returns it. */
    private fun <T : Any> await(description: String, read: () -> T?): T {
        val deadline = SystemClock.elapsedRealtime() + TIMEOUT_MILLIS
        while (true) {
            read()?.let { return it }
            check(SystemClock.elapsedRealtime() < deadline) { "Timed out waiting until $description" }
            Thread.sleep(20)
        }
    }

    /** Logs one result as a line of fields. */
    private fun report(what: String, vararg fields: Pair<String, Any?>) {
        val line = fields.joinToString(" ") { (key, value) -> "$key=$value" }
        Log.i(TAG, "$what backend=$backend sdk=${Build.VERSION.SDK_INT} model=${Build.MODEL} $line")
    }

    private companion object {
        /** The tag every result is logged under. */
        const val TAG = "CaptureDeviceTest"

        /** How long anything gets to happen. */
        const val TIMEOUT_MILLIS = 15_000L

        /** How long a camera's preview gets to settle, its exposure and focus with it. */
        const val SETTLE_MILLIS = 1_500L

        /** A thumbnail's side, in pixels. */
        const val THUMBNAIL = 24

        /** How alike a picture and the preview must be, one way round, to say which way. */
        const val CONCLUSIVE = 0.5f

        /** How alike two thumbnails are, from -1 to 1. */
        fun correlation(a: FloatArray, b: FloatArray): Float {
            val meanA = a.average()
            val meanB = b.average()
            var ab = 0.0
            var aa = 0.0
            var bb = 0.0
            for (i in a.indices) {
                val da = a[i] - meanA
                val db = b[i] - meanB
                ab += da * db
                aa += da * da
                bb += db * db
            }
            return (ab / max(sqrt(aa * bb), 1e-9)).toFloat()
        }

        /** How bright each column of [thumbnail] is, from left to right. */
        fun columns(thumbnail: FloatArray): FloatArray = FloatArray(THUMBNAIL) { x ->
            (0 until THUMBNAIL).sumOf { y -> thumbnail[y * THUMBNAIL + x].toDouble() }.toFloat()
        }

        /** [thumbnail] mirrored left to right. */
        fun mirror(thumbnail: FloatArray): FloatArray = FloatArray(thumbnail.size) {
            thumbnail[(it / THUMBNAIL) * THUMBNAIL + THUMBNAIL - 1 - it % THUMBNAIL]
        }
    }
}
