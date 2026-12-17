package com.xlythe.camera.compose

import android.Manifest
import android.app.Activity
import android.content.pm.PackageManager
import android.media.MediaExtractor
import android.media.MediaFormat
import android.os.Build
import android.util.Log
import android.view.View
import android.view.ViewGroup
import androidx.compose.ui.graphics.ColorMatrix
import androidx.core.content.ContextCompat
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.xlythe.view.camera.CameraView
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assume.assumeTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue

/**
 * Stabilization, dynamic range and frame rates through the session, on the back camera of the
 * backend the run names with `-e backend`: what the camera reports, that each mode it supports
 * reaches camera-view, and that recordings come out at the rate, in the range and slowed as asked,
 * measured from the files. A look rules slow motion out, and is taken off again.
 *
 * No sound is recorded, the flash stays off and the camera's sounds are silenced. Every recording
 * stays on the device and is deleted; the numbers are logged under [TAG].
 */
@RunWith(AndroidJUnit4::class)
class VideoModeDeviceTest {
    /** What runs the test, and the activity's main thread. */
    private val instrumentation = InstrumentationRegistry.getInstrumentation()

    /** The test package, whose permissions the run grants. */
    private val context = instrumentation.targetContext

    /** Where this run's recordings are written, and deleted from. */
    private val folder = File(context.cacheDir, "video-mode-test")

    /** The backend this run drives. */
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

    @Test
    fun videoModesReachTheCameraAndShowInTheRecordings() {
        assumeTrue("the camera permission is granted", granted(Manifest.permission.CAMERA))
        ActivityScenario.launch(ViewfinderActivity::class.java).use { scenario ->
            val session = await("the session") { Scene.session }
            await("cameras are listed") { session.cameras.value.takeIf { it.isNotEmpty() } }
            set { Scene.open("BACK") }
            val open = assertIs<CameraSessionState.Open>(await("the session opens") { Scene.opened })
            val view = await("the viewfinder shows the camera") { bridged(scenario) }
            set {
                view.setShutterSoundEnabled(false)
                view.flash = CameraView.Flash.OFF
            }
            assertEquals(backend, onMain { view.backend })
            val capabilities = open.capabilities
            report(
                "capabilities", "stabilization" to capabilities.stabilization,
                "dynamicRanges" to capabilities.dynamicRanges,
                "videoFrameRates" to capabilities.videoFrameRates,
                "slowMotionFrameRates" to capabilities.slowMotionFrameRates)
            try {
                stabilization(session, view, capabilities)
                steadyRate(session, capabilities)
                hdr(session, capabilities)
                slowMotion(session, capabilities)
            } finally {
                set { Scene.camera = null }
                await("closed") { session.state.value.takeIf { it == CameraSessionState.Closed } }
            }
        }
    }

    /** Sets each stabilization the camera supports, and checks camera-view took it. */
    private fun stabilization(session: CameraSession, view: CameraView, capabilities: CameraCapabilities) {
        val supported = capabilities.stabilization.filterValues { it is Capability.Supported }.keys
        for (mode in supported) {
            runBlocking { session.setStabilization(mode) }
            val now = onMain { view.stabilizationMode }
            report("stabilization", "asked" to mode, "cameraView" to now)
            assertEquals(mode.name, now.name)
            assertEquals(mode, session.controls.value.stabilization)
        }
        runBlocking { session.setStabilization(null) }
    }

    /** Records at the fastest steady rate the camera lists, and checks the file's rate. */
    private fun steadyRate(session: CameraSession, capabilities: CameraCapabilities) {
        val rates = (capabilities.videoFrameRates as? Capability.Supported)?.value ?: return
        val rate = rates.max()
        runBlocking { session.setVideoFrameRate(rate) }
        val track = record(session, "steady.mp4")
        val measured = track.frames * 1_000_000.0 / track.durationUs
        report("steadyRate", "asked" to rate, "measured" to "%.1f".format(measured), "track" to track)
        assertTrue(measured > rate * 0.8 && measured < rate * 1.2, "about $rate fps: $measured")
        runBlocking { session.setVideoFrameRate(null) }
    }

    /** Records in HDR where the camera can, and checks the file is HLG in HEVC. */
    private fun hdr(session: CameraSession, capabilities: CameraCapabilities) {
        if (capabilities.dynamicRanges[DynamicRange.HDR] !is Capability.Supported) return
        runBlocking { session.setDynamicRange(DynamicRange.HDR) }
        val track = record(session, "hdr.mp4")
        report("hdr", "track" to track)
        assertEquals(MediaFormat.MIMETYPE_VIDEO_HEVC, track.mime)
        assertEquals(MediaFormat.COLOR_TRANSFER_HLG, track.transfer)
        runBlocking { session.setDynamicRange(DynamicRange.SDR) }
    }

    /**
     * Records slow motion at the slowest rate the camera lists, and checks the file plays that
     * many times longer than it took, without sound; then checks a look rules it out until it's
     * taken off.
     */
    private fun slowMotion(session: CameraSession, capabilities: CameraCapabilities) {
        val rates = (capabilities.slowMotionFrameRates as? Capability.Supported)?.value ?: return
        val rate = rates.min()
        runBlocking { session.setSlowMotionFrameRate(rate) }
        val started = System.nanoTime()
        val track = record(session, "slow.mp4")
        val tookUs = (System.nanoTime() - started) / 1_000
        val stretch = track.durationUs.toDouble() / tookUs
        report("slowMotion", "asked" to rate, "tookUs" to tookUs, "stretch" to "%.2f".format(stretch), "track" to track)
        assertEquals(0, track.audioTracks, "a slow-motion recording has no sound")
        // Opening and closing the recorder take part of the wall-clock time, so the stretch is
        // somewhat short of the rate over 30.
        assertTrue(stretch > rate / 30.0 * 0.5, "slowed about ${rate / 30}x: $stretch")

        session.setLook(Look(ColorMatrix().apply { setToSaturation(0f) }))
        val withLook = await("a look rules slow motion out") {
            (session.state.value as? CameraSessionState.Open)?.capabilities?.slowMotionFrameRates
                ?.takeIf { it is Capability.Unavailable }
        }
        report("slowMotionWithLook", "capability" to withLook)
        session.setLook(null)
        await("slow motion is back") {
            (session.state.value as? CameraSessionState.Open)?.capabilities?.slowMotionFrameRates
                ?.takeIf { it is Capability.Supported }
        }
        runBlocking { session.setSlowMotionFrameRate(null) }
    }

    /** What a recording's file holds. */
    private data class Track(
        val mime: String?,
        val width: Int,
        val height: Int,
        val frames: Int,
        val durationUs: Long,
        val transfer: Int?,
        val audioTracks: Int,
    )

    /** Records [RECORD_MILLIS] without sound into [name], reads its video track, and deletes it. */
    private fun record(session: CameraSession, name: String): Track {
        val file = File(folder, name)
        runBlocking {
            val recording = session.startRecording(
                MediaDestination.File(file.path), RecordingOptions(audio = false))
            Thread.sleep(RECORD_MILLIS)
            recording.stop()
        }
        val extractor = MediaExtractor()
        try {
            extractor.setDataSource(file.path)
            var video = -1
            var audio = 0
            for (index in 0 until extractor.trackCount) {
                val mime = extractor.getTrackFormat(index).getString(MediaFormat.KEY_MIME).orEmpty()
                if (mime.startsWith("video/") && video < 0) video = index
                if (mime.startsWith("audio/")) audio++
            }
            check(video >= 0) { "no video track" }
            val format = extractor.getTrackFormat(video)
            extractor.selectTrack(video)
            var frames = 0
            var first = -1L
            var last = -1L
            while (extractor.sampleTime >= 0) {
                if (first < 0) first = extractor.sampleTime
                last = maxOf(last, extractor.sampleTime)
                frames++
                extractor.advance()
            }
            return Track(
                mime = format.getString(MediaFormat.KEY_MIME),
                width = format.getInteger(MediaFormat.KEY_WIDTH),
                height = format.getInteger(MediaFormat.KEY_HEIGHT),
                frames = frames,
                durationUs = (last - first).coerceAtLeast(1),
                transfer = if (format.containsKey(MediaFormat.KEY_COLOR_TRANSFER)) {
                    format.getInteger(MediaFormat.KEY_COLOR_TRANSFER)
                } else {
                    null
                },
                audioTracks = audio,
            )
        } finally {
            extractor.release()
            file.delete()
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
        return value!!.getOrThrow()
    }

    /**
     * Waits for [read], on the test's thread, to return something, polling, or fails saying what
     * it waited for.
     */
    private fun <T : Any> await(description: String, read: () -> T?): T {
        val deadline = System.currentTimeMillis() + TIMEOUT_MILLIS
        while (true) {
            read()?.let { return it }
            check(System.currentTimeMillis() < deadline) { "Timed out waiting for $description" }
            Thread.sleep(POLL_MILLIS)
        }
    }

    /** Logs one result as a line of fields. */
    private fun report(what: String, vararg fields: Pair<String, Any?>) {
        val line = fields.joinToString(" ") { (key, value) -> "$key=$value" }
        Log.i(TAG, "$what backend=$backend sdk=${Build.VERSION.SDK_INT} model=${Build.MODEL} $line")
    }

    private companion object {
        const val TAG = "VideoModeTest"

        /** How long a wait may take: opening a camera. */
        const val TIMEOUT_MILLIS = 15_000L

        /** How often a wait looks again. */
        const val POLL_MILLIS = 50L

        /** How long each recording runs. */
        const val RECORD_MILLIS = 2_000L
    }
}
