package com.xlythe.camera.compose

import android.Manifest
import android.app.Activity
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.media.MediaMetadataRetriever
import android.os.Build
import android.os.SystemClock
import android.util.Log
import android.view.View
import android.view.ViewGroup
import androidx.compose.ui.geometry.Rect
import androidx.core.content.ContextCompat
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.filters.SdkSuppress
import androidx.test.platform.app.InstrumentationRegistry
import com.xlythe.view.camera.CameraView
import com.xlythe.view.camera.MediaTags
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assume.assumeTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import kotlin.math.abs
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * Ultra HDR pictures and motion photos the back camera takes, through the backend the run names
 * with `-e backend CAMERA2`, `CAMERA_X` or `LEGACY`, edited on the device: Android's
 * export keeps the gain map, moved as the picture is, and the clip, turned with the picture or
 * left out of a crop; and the container code the desktop and iOS exports share reads them and
 * writes files that Android's own decoders and camera-view's reader read.
 *
 * The flash is off, the camera's sounds are silenced, and no sound is recorded: the run grants the
 * camera alone. Every picture stays on the device and is deleted; what each step costs is logged
 * under [TAG].
 */
@RunWith(AndroidJUnit4::class)
// Gain maps, which are Android 14's.
@SdkSuppress(minSdkVersion = 34)
class CapturedExtrasDeviceTest {
    /** What runs the test, and the activity's main thread. */
    private val instrumentation = InstrumentationRegistry.getInstrumentation()

    /** The test package, whose permissions the run grants or not. */
    private val context = instrumentation.targetContext

    /** Where this run's captures are written, and deleted from. */
    private val folder = File(context.cacheDir, "captured-extras-test")

    /** The backend this run drives, as `-e backend CAMERA2`, `CAMERA_X` or `LEGACY` names it. */
    private val backend: CameraView.Backend = CameraView.Backend.valueOf(
        InstrumentationRegistry.getArguments().getString("backend") ?: "CAMERA2")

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
        folder.deleteRecursively()
        instrumentation.runOnMainSync {
            Scene.reset()
            CameraView.setDefaultBackend(CameraView.Backend.AUTO)
        }
    }

    /**
     * An Ultra HDR picture: the shared code finds its gain map and writes it again as Android
     * reads it, and Android's export of an edit moves it with the picture.
     */
    @Test
    fun anUltraHdrPictureKeepsItsGainMap() {
        assumeTrue("the camera permission is granted", granted(Manifest.permission.CAMERA))
        withBackCamera { session, _ ->
            val formats = assertIs<CameraSessionState.Open>(session.state.value).capabilities.pictureFormats
            assumeTrue("the camera writes Ultra HDR", formats[PictureFormat.ULTRA_HDR] is Capability.Supported)
            // The session's format, which each picture sets on camera-view as it's taken.
            runBlocking { session.setPictureFormat(PictureFormat.ULTRA_HDR) }
            Thread.sleep(SETTLE_MILLIS)
            val file = File(folder, "ultrahdr.jpg")
            val media = runBlocking { session.takePicture(MediaDestination.File(file.path), PictureOptions(FlashMode.OFF)) }
            runBlocking { session.setPictureFormat(PictureFormat.JPEG) }
            val source = file.readBytes()
            val original = assertNotNull(decode(file.path).gainmap, "Android reads the camera's gain map")

            // The shared reader and writer, as the desktop's and iOS's exports use them.
            val read = timed { PictureExtras.read(source) }
            val part = assertNotNull(read.value.gainMap, "the shared reader finds the gain map")
            val primary = source.copyOfRange(0, source.lastIndexOf(part.jpeg))
            val written = timed { PictureExtras.writeJpeg(primary, read.value.xmp, part.jpeg to part, null) }
            val rewritten = File(folder, "rewritten.jpg").apply { writeBytes(written.value) }
            val again = assertNotNull(decode(rewritten.path).gainmap, "Android reads the gain map the shared code wrote")
            assertContentEquals(original.ratioMin, again.ratioMin, "the gain map's metadata")
            assertContentEquals(original.ratioMax, again.ratioMax, "the gain map's metadata")
            assertEquals(0.0, pixels(original.gainmapContents).meanDifference(pixels(again.gainmapContents)), "the gain map's values")
            report(
                "ultraHdr",
                "bytes" to source.size,
                "gainMapBytes" to part.jpeg.size,
                "isoMetadata" to (part.primaryIso != null),
                "ultraHdrXmp" to part.ultraHdr,
                "neutral" to part.neutral.joinToString("/"),
                "sharedReadMs" to read.millis,
                "sharedWriteMs" to written.millis)

            // Android's export of an edit that turns, cuts and recolours the picture.
            val scene = TestEditScene({ AndroidPictures(context, it) }) { Log.i(TAG, it) }
            try {
                val edits = PictureEdits(
                    rotationDegrees = 90,
                    crop = Rect(0.1f, 0.2f, 0.8f, 0.9f),
                    colorMatrix = EditContract.SWAP_RED_AND_BLUE_AND_LIFT_GREEN,
                )
                val exported = timed {
                    runBlocking {
                        scene.exporter.export(
                            scene.media(file.path, MimeType.JPEG, media.orientation), edits,
                            MediaDestination.File(scene.file("edited.jpg")), MimeType.JPEG)
                    }
                }
                val path = assertIs<MediaSource.File>(exported.value.source).path
                val moved = assertNotNull(decode(path).gainmap, "the export keeps the gain map")
                val (width, height) = bounds(file.path)
                val geometry = EditGeometry(width, height, media.orientation, edits)
                val match = movedAsThePicture(
                    pixels(original.gainmapContents).turned(media.orientation),
                    pixels(moved.gainmapContents).turned(exported.value.orientation),
                    geometry)
                report(
                    "ultraHdrEdit",
                    "exportMs" to exported.millis,
                    "output" to "${geometry.outputWidth}x${geometry.outputHeight}",
                    "gainMap" to "${moved.gainmapContents.width}x${moved.gainmapContents.height}",
                    "meanDifference" to "%.1f".format(match.first),
                    "unmovedDifference" to "%.1f".format(match.second))
                assertTrue(match.first < MOVED_TOLERANCE, "the gain map moved with the picture: ${match.first} from it on average")
                // Where the scene's gains vary enough to tell, they say the geometry, not the stored picture's.
                if (match.second > 2 * MOVED_TOLERANCE) assertTrue(match.first * 2 < match.second, "closer moved than not: $match")
            } finally {
                scene.close()
                file.delete()
                rewritten.delete()
            }
        }
    }

    /**
     * A motion photo: the shared code finds its clip, turns it and writes it in again as
     * camera-view reads it, and Android's export turns the clip with the picture and leaves it out
     * of a crop.
     */
    @Test
    fun aMotionPhotoKeepsItsClip() {
        assumeTrue("the camera permission is granted", granted(Manifest.permission.CAMERA))
        withBackCamera { session, view ->
            assumeTrue("the camera takes motion photos", onMain { view.isMotionPhotoSupported })
            set { view.setMotionPhotoEnabled(true) }
            // The clip holds what the camera saw before the shutter, so it gets something to hold.
            Thread.sleep(MOTION_MILLIS)
            val file = File(folder, "motion.jpg")
            val media = runBlocking { session.takePicture(MediaDestination.File(file.path), PictureOptions(FlashMode.OFF)) }
            set { view.setMotionPhotoEnabled(false) }
            val source = file.readBytes()
            val tags = assertNotNull(MediaTags.open(file).motionPhoto, "camera-view wrote a motion photo")

            // The shared reader and writer, as the desktop's and iOS's exports use them.
            val read = timed { PictureExtras.read(source) }
            val clip = assertNotNull(read.value.clip, "the shared reader finds the clip")
            assertEquals(tags.videoLength, clip.mp4.size.toLong(), "the clip's length")
            assertEquals(tags.videoOffset, (source.size - clip.mp4.size).toLong(), "where the clip starts")
            val before = video(clip.mp4)
            val turned = timed { assertNotNull(EditedExtras.turned(clip.mp4, 90), "the shared code turns the clip") }
            assertEquals((before.rotation + 90) % 360, video(turned.value).rotation, "the turned clip's rotation")
            val written = timed { PictureExtras.withClip(source, read.value.xmp, turned.value to clip.presentationUs) }
            val rewritten = File(folder, "rewritten.jpg").apply { writeBytes(written.value) }
            val rewrittenTags = assertNotNull(MediaTags.open(rewritten).motionPhoto, "camera-view reads the motion photo the shared code wrote")
            assertEquals(turned.value.size.toLong(), rewrittenTags.videoLength, "the rewritten clip's length")
            assertTrue(decode(rewritten.path).width > 0, "the rewritten picture decodes")
            report(
                "motionPhoto",
                "bytes" to source.size,
                "clipBytes" to clip.mp4.size,
                "clipMs" to before.durationMs,
                "clipSize" to before.size,
                "clipRotation" to before.rotation,
                "clipHasAudio" to before.hasAudio,
                "presentationUs" to clip.presentationUs,
                "sharedReadMs" to read.millis,
                "sharedTurnMs" to turned.millis,
                "sharedWriteMs" to written.millis)

            val scene = TestEditScene({ AndroidPictures(context, it) }) { Log.i(TAG, it) }
            try {
                val turnedEdit = PictureEdits(rotationDegrees = 90, colorMatrix = EditContract.SWAP_RED_AND_BLUE_AND_LIFT_GREEN)
                val kept = timed { export(scene, file, media.orientation, turnedEdit, "turned.jpg") }
                val keptTags = assertNotNull(MediaTags.open(File(kept.value)).motionPhoto, "a turn keeps the clip")
                val keptClip = File(kept.value).readBytes().let { it.copyOfRange(keptTags.videoOffset.toInt(), (keptTags.videoOffset + keptTags.videoLength).toInt()) }
                assertEquals((before.rotation + 90) % 360, video(keptClip).rotation, "the exported clip turns with the picture")

                val cut = timed { export(scene, file, media.orientation, PictureEdits(crop = Rect(0.1f, 0.1f, 0.9f, 0.9f)), "cut.jpg") }
                assertNull(MediaTags.open(File(cut.value)).motionPhoto, "a crop leaves the clip out")
                report("motionPhotoEdit", "turnedExportMs" to kept.millis, "croppedExportMs" to cut.millis)
            } finally {
                scene.close()
                file.delete()
                rewritten.delete()
            }
        }
    }

    /** Exports the JPEG [file] with [edits] into [scene] as [name], and returns where it went. */
    private fun export(scene: TestEditScene, file: File, orientation: MediaOrientation, edits: PictureEdits, name: String): String =
        runBlocking {
            val media = scene.exporter.export(
                scene.media(file.path, MimeType.JPEG, orientation), edits, MediaDestination.File(scene.file(name)), MimeType.JPEG)
            assertIs<MediaSource.File>(media.source).path
        }

    /**
     * How far, on average, [moved], an export's gain map, is from [original]'s values where the
     * edit's [geometry] puts them, and how far from where the picture was stored, unmoved; the
     * outermost pixels, which filtering blends with the neutral ground, are left out.
     */
    private fun movedAsThePicture(original: Pixels, moved: Pixels, geometry: EditGeometry): Pair<Double, Double> {
        val toUpright = assertNotNull(geometry.uprightToOutput.inverse())
        var total = 0.0
        var unmoved = 0.0
        var count = 0
        for (y in EDGE until moved.height - EDGE) {
            for (x in EDGE until moved.width - EDGE) {
                val (u, v) = toUpright.map((x + 0.5) * geometry.outputWidth / moved.width, (y + 0.5) * geometry.outputHeight / moved.height)
                val sx = (u * original.width / geometry.uprightWidth).toInt()
                val sy = (v * original.height / geometry.uprightHeight).toInt()
                if (sx !in 0 until original.width || sy !in 0 until original.height) continue
                val gain = moved[x, y] and 0xFF
                total += abs(gain - (original[sx, sy] and 0xFF))
                val ux = (x * original.width / moved.width).coerceIn(0, original.width - 1)
                val uy = (y * original.height / moved.height).coerceIn(0, original.height - 1)
                unmoved += abs(gain - (original[ux, uy] and 0xFF))
                count++
            }
        }
        assertTrue(count > 100, "only $count gains to compare")
        return total / count to unmoved / count
    }

    /** A gain map's contents as grey or colour pixels: one channel's in every channel. */
    private fun pixels(contents: Bitmap): Pixels {
        val argb = IntArray(contents.width * contents.height)
        contents.getPixels(argb, 0, contents.width, 0, 0, contents.width, contents.height)
        if (contents.config == Bitmap.Config.ALPHA_8) {
            for (i in argb.indices) {
                val v = argb[i] ushr 24
                argb[i] = (0xFF shl 24) or (v shl 16) or (v shl 8) or v
            }
        }
        return Pixels(contents.width, contents.height, argb)
    }

    /** The picture at [path], decoded smaller, its gain map with it. */
    private fun decode(path: String): Bitmap =
        assertNotNull(BitmapFactory.decodeFile(path, BitmapFactory.Options().apply { inSampleSize = SAMPLE }), "$path decodes")

    /** A picture's stored size, read from its header. */
    private fun bounds(path: String): Pair<Int, Int> {
        val options = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeFile(path, options)
        return options.outWidth to options.outHeight
    }

    /** What a clip holds, read on the device. */
    private class Clip(
        /** Its length. */
        val durationMs: Long,
        /** Its frames' size, as stored. */
        val size: String,
        /** How far it turns to stand upright. */
        val rotation: Int,
        /** Whether it has a sound track. */
        val hasAudio: Boolean,
    )

    /** Reads the clip [mp4] on the device. */
    private fun video(mp4: ByteArray): Clip {
        val file = File(folder, "clip.mp4").apply { writeBytes(mp4) }
        val retriever = MediaMetadataRetriever()
        try {
            retriever.setDataSource(file.path)
            fun read(key: Int) = retriever.extractMetadata(key)
            return Clip(
                durationMs = read(MediaMetadataRetriever.METADATA_KEY_DURATION)?.toLong() ?: 0,
                size = "${read(MediaMetadataRetriever.METADATA_KEY_VIDEO_WIDTH)}x${read(MediaMetadataRetriever.METADATA_KEY_VIDEO_HEIGHT)}",
                rotation = read(MediaMetadataRetriever.METADATA_KEY_VIDEO_ROTATION)?.toInt() ?: 0,
                hasAudio = read(MediaMetadataRetriever.METADATA_KEY_HAS_AUDIO) == "yes",
            )
        } finally {
            retriever.release()
            file.delete()
        }
    }

    /** What [block] gave, and how long it took. */
    private class Timed<T>(
        /** What it gave. */
        val value: T,
        /** How long it took. */
        val millis: Long,
    )

    /** Runs [block] and says how long it took. */
    private fun <T> timed(block: () -> T): Timed<T> {
        val started = SystemClock.elapsedRealtimeNanos()
        val value = block()
        return Timed(value, (SystemClock.elapsedRealtimeNanos() - started) / 1_000_000)
    }

    /**
     * Launches the viewfinder, opens the back camera with its sounds silenced and its flash off,
     * and runs [block] with the session and the camera-view under it.
     */
    private fun withBackCamera(block: (CameraSession, BridgedCameraView) -> Unit) {
        ActivityScenario.launch(ViewfinderActivity::class.java).use { scenario ->
            val session = await("the session") { Scene.session }
            await("cameras are listed") { session.cameras.value.takeIf { it.isNotEmpty() } }
            set { Scene.open("BACK") }
            assertIs<CameraSessionState.Open>(await("the session opens") { Scene.opened })
            val view = await("the viewfinder shows the camera") { bridged(scenario) }
            set {
                view.setShutterSoundEnabled(false)
                view.flash = CameraView.Flash.OFF
            }
            assertEquals(backend, onMain { view.backend })
            Thread.sleep(SETTLE_MILLIS)
            try {
                block(session, view)
            } finally {
                set { Scene.camera = null }
                await("closed") { session.state.value.takeIf { it == CameraSessionState.Closed } }
            }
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

    /** Where [part] last starts in this, which holds it. */
    private fun ByteArray.lastIndexOf(part: ByteArray): Int {
        val at = (size - part.size downTo 0).firstOrNull { start -> part.indices.all { this[start + it] == part[it] } }
        return assertNotNull(at, "the gain map is in the file")
    }

    private companion object {
        /** The tag every result is logged under. */
        const val TAG = "CapturedExtras"

        /** How long anything gets to happen. */
        const val TIMEOUT_MILLIS = 15_000L

        /** How long the preview gets to settle after the camera opens or changes. */
        const val SETTLE_MILLIS = 1_500L

        /** How long the camera runs before a motion photo's shutter. */
        const val MOTION_MILLIS = 3_000L

        /** How much smaller pictures are decoded, which their gain maps are too. */
        const val SAMPLE = 4

        /** How many of a gain map's outer pixels are left out of the comparison. */
        const val EDGE = 2

        /** The most a moved gain map may differ, on average, from where its values came from. */
        const val MOVED_TOLERANCE = 8.0
    }
}
