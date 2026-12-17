package com.xlythe.camera.compose

import android.Manifest
import android.app.Activity
import android.content.Context
import android.content.pm.PackageManager
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import android.os.Build
import android.os.Debug
import android.os.PowerManager
import android.os.Process
import android.util.Log
import android.view.Choreographer
import android.view.View
import android.view.ViewGroup
import androidx.core.content.ContextCompat
import androidx.lifecycle.Lifecycle
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.xlythe.view.camera.CameraView
import kotlinx.coroutines.runBlocking
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.TimeUnit
import kotlin.math.roundToLong
import kotlin.test.assertTrue
import kotlin.time.ComparableTimeMark
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds
import kotlin.time.TimeSource

/**
 * Qualifies this device's cameras through the bridge with [QualificationSuite], in the shared
 * viewfinder, through the backend `-e backend` names (the device's choice where it names none).
 * Opt-in, with `-e qualify true`, since it runs for minutes and needs the camera permission;
 * `-e cycles N` makes it a sustained run of N open and close cycles, and `-e sustained S` records
 * for S seconds in the sustained recording.
 *
 * The report goes to the test package's files, as `qualification/report.json`, and its verdict to
 * the log under [TAG]. It holds numbers only: no picture of what the camera sees leaves the device.
 */
@RunWith(AndroidJUnit4::class)
class QualificationDeviceTest {
    /** What runs the test. */
    private val instrumentation = InstrumentationRegistry.getInstrumentation()

    /** The test package, whose camera permission the run grants. */
    private val context = instrumentation.targetContext

    @Test
    fun qualifyThisDevice() {
        val arguments = InstrumentationRegistry.getArguments()
        assumeTrue("Run with -e qualify true", arguments.getString("qualify") == "true")
        assumeTrue(
            "the camera permission is granted",
            ContextCompat.checkSelfPermission(context, Manifest.permission.CAMERA) ==
                PackageManager.PERMISSION_GRANTED)
        val backend = arguments.getString("backend")?.let { CameraView.Backend.valueOf(it) }
            ?: CameraView.Backend.AUTO
        instrumentation.runOnMainSync {
            CameraView.setDefaultBackend(backend)
            Scene.reset()
        }
        try {
            ActivityScenario.launch(ViewfinderActivity::class.java).use { scenario ->
                val host = DeviceHost(scenario, await { Scene.session }, backend)
                val defaults = QualificationConfig()
                val cycles = arguments.getString("cycles")?.toInt() ?: defaults.openCloseCycles
                val sustained = arguments.getString("sustained")?.toInt()?.seconds ?: defaults.sustained
                val report = runBlocking {
                    QualificationSuite(
                        host, QualificationConfig(openCloseCycles = cycles, sustained = sustained)).run()
                }
                val file = File(context.filesDir, "qualification/report.json")
                file.parentFile?.mkdirs()
                file.writeText(report.toJson())
                Log.i(TAG, "passed=${report.passed} report=${file.path}")
                assertTrue(report.passed, report.toJson())
            }
        } finally {
            instrumentation.runOnMainSync {
                Scene.reset()
                CameraView.setDefaultBackend(CameraView.Backend.AUTO)
            }
        }
    }

    /** The device as [QualificationSuite] drives it. */
    private inner class DeviceHost(
        /** The activity showing the session in the shared viewfinder. */
        private val scenario: ActivityScenario<out Activity>,
        override val session: CameraSession,
        /** The backend camera-view runs. */
        backend: CameraView.Backend,
    ) : QualificationHost {
        override val platform = "android"

        override val machine = mapOf(
            "manufacturer" to Build.MANUFACTURER,
            "model" to Build.MODEL,
            "sdk" to Build.VERSION.SDK_INT.toString(),
            "backend" to backend.name,
            "ambientLux" to (ambientLux()?.let { format(it.toDouble()) } ?: "unknown"),
        )

        override val source = QualificationSource.CAMERA

        override val noFrameCount = ""

        // Leaving for the background, as a user does, and coming back.
        override val interruption = object : InterruptionDriver {
            override val expected = InterruptionReason.BACKGROUND

            override suspend fun interrupt() {
                scenario.moveToState(Lifecycle.State.CREATED)
            }

            override suspend fun end() {
                scenario.moveToState(Lifecycle.State.RESUMED)
            }
        }

        override val noInterruption = ""

        override fun thermal(): String? {
            if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) return null
            val power = context.getSystemService(Context.POWER_SERVICE) as? PowerManager ?: return null
            val status = when (val code = power.currentThermalStatus) {
                PowerManager.THERMAL_STATUS_NONE -> "none"
                PowerManager.THERMAL_STATUS_LIGHT -> "light"
                PowerManager.THERMAL_STATUS_MODERATE -> "moderate"
                PowerManager.THERMAL_STATUS_SEVERE -> "severe"
                PowerManager.THERMAL_STATUS_CRITICAL -> "critical"
                PowerManager.THERMAL_STATUS_EMERGENCY -> "emergency"
                PowerManager.THERMAL_STATUS_SHUTDOWN -> "shutdown"
                else -> "status $code"
            }
            // The headroom forecasts throttling: 1 is where the device starts to throttle. NaN where
            // the device doesn't say, or when asked again within a second.
            val headroom = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                power.getThermalHeadroom(0).takeUnless { it.isNaN() }
            } else {
                null
            }
            return if (headroom == null) "status $status" else "status $status, headroom %.2f".format(headroom)
        }

        override val noThermal = "Android reports the thermal status from API 29"

        override val processors = Runtime.getRuntime().availableProcessors()

        override val memoryMeasure = "proportional set size"

        override val notes = listOf(
            "CPU and memory are the app process's own: the camera service and its HAL run in " +
                "processes of their own, which this run doesn't count.",
            "Frames are counted as the viewfinder's texture shows them, sampled once a display " +
                "frame, so a preview faster than the display counts at the display's rate; the " +
                "texture's timestamps are the camera's own, which tell frames lost from frames " +
                "never made.",
        )

        override fun countFrames(clock: TimeSource.WithComparableMarks): FrameCount =
            TextureFrames(activity, clock)

        override fun collectGarbage() = Runtime.getRuntime().gc()

        override fun stall(duration: Duration) = Thread.sleep(duration.inWholeMilliseconds)

        override fun silence() {
            val view = await {
                var shown: BridgedCameraView? = null
                instrumentation.runOnMainSync { shown = activity.window.decorView.bridged() }
                shown
            }
            instrumentation.runOnMainSync { view.setShutterSoundEnabled(false) }
        }

        /** The activity itself, which stays the same through the background and back. */
        private val activity: Activity = run {
            var shown: Activity? = null
            scenario.onActivity { shown = it }
            checkNotNull(shown)
        }

        override fun resources() = ResourceSample(
            cpuNanos = Process.getElapsedCpuTime() * 1_000_000L,
            memoryBytes = Debug.MemoryInfo().also { Debug.getMemoryInfo(it) }.totalPss * 1024L,
        )
    }

    /**
     * Counts the frames the viewfinder's texture takes, by its timestamp, once a display frame on
     * the main thread, from whichever bridged view is showing.
     */
    private inner class TextureFrames(
        /** The activity showing the viewfinder, read on the main thread. */
        private val activity: Activity,
        /** The clock frames are stamped on. */
        private val clock: TimeSource.WithComparableMarks,
    ) : FrameCount, Choreographer.FrameCallback {
        /** The timestamp showing when counting began, which isn't a new frame. */
        private var startStamp: Long? = null

        /** The last timestamp seen. */
        private var lastStamp = 0L

        /** The timestamps of the frames counted, in order; guarded by itself. */
        private val stamps = ArrayList<Long>()

        /** Whether to keep counting; read and written on the main thread. */
        private var running = true

        @Volatile
        override var frames = 0L
            private set

        @Volatile
        override var first: ComparableTimeMark? = null
            private set

        init {
            instrumentation.runOnMainSync { Choreographer.getInstance().postFrameCallback(this) }
        }

        override fun doFrame(frameTimeNanos: Long) {
            if (!running) return
            val stamp = currentStamp()
            if (startStamp == null) {
                startStamp = stamp
                lastStamp = stamp
            } else if (stamp != 0L && stamp != lastStamp) {
                lastStamp = stamp
                if (first == null) first = clock.markNow()
                frames++
                synchronized(stamps) { if (stamps.isEmpty() || stamp > stamps.last()) stamps += stamp }
            }
            Choreographer.getInstance().postFrameCallback(this)
        }

        override val made: Long?
            get() = synchronized(stamps) {
                period()?.let { ((stamps.last() - stamps.first()) / it).roundToLong() + 1 }
            }

        override val sourceFps: Double?
            get() = synchronized(stamps) { period()?.let { NANOS_PER_SECOND / it } }

        /**
         * The camera's frame period: the shortest gap between frames counted, bar the shortest
         * tenth, which a late frame followed by a prompt one can shorten. Read holding [stamps].
         */
        private fun period(): Double? {
            if (stamps.size < MIN_STAMPS) return null
            val gaps = stamps.zipWithNext { a, b -> b - a }.sorted()
            return gaps[gaps.size / 10].toDouble()
        }

        override fun stop() {
            instrumentation.runOnMainSync {
                running = false
                Choreographer.getInstance().removeFrameCallback(this)
            }
        }

        /** The showing texture's timestamp, or 0 while none shows. */
        private fun currentStamp(): Long =
            activity.window.decorView.bridged()?.asTextureView()?.surfaceTexture?.timestamp ?: 0L
    }

    /**
     * The light around the device, in lux, as its light sensor reads it now, or null without one:
     * a sensor slows its frames in the dark, so a run's frame rate needs it.
     */
    private fun ambientLux(): Float? {
        val sensors = context.getSystemService(Context.SENSOR_SERVICE) as? SensorManager ?: return null
        val light = sensors.getDefaultSensor(Sensor.TYPE_LIGHT) ?: return null
        val reading = ArrayBlockingQueue<Float>(1)
        val listener = object : SensorEventListener {
            override fun onSensorChanged(event: SensorEvent) {
                reading.offer(event.values[0])
            }

            override fun onAccuracyChanged(sensor: Sensor, accuracy: Int) = Unit
        }
        sensors.registerListener(listener, light, SensorManager.SENSOR_DELAY_NORMAL)
        return try {
            reading.poll(LUX_TIMEOUT_SECONDS, TimeUnit.SECONDS)
        } finally {
            sensors.unregisterListener(listener)
        }
    }

    /** The bridged CameraView under this view, if any. */
    private fun View.bridged(): BridgedCameraView? = when (this) {
        is BridgedCameraView -> this
        is ViewGroup -> (0 until childCount).firstNotNullOfOrNull { getChildAt(it).bridged() }
        else -> null
    }

    /** Waits until [read] gives something, and returns it. */
    private fun <T : Any> await(read: () -> T?): T {
        val deadline = System.currentTimeMillis() + TIMEOUT_MILLIS
        while (true) {
            read()?.let { return it }
            check(System.currentTimeMillis() < deadline) { "Timed out waiting for the session" }
            Thread.sleep(20)
        }
    }

    private companion object {
        /** The log tag the verdict goes under. */
        const val TAG = "CameraQualification"

        /** How long the activity has to compose its session. */
        const val TIMEOUT_MILLIS = 15_000L

        /** How long the light sensor has to give a reading. */
        const val LUX_TIMEOUT_SECONDS = 2L

        /** The frames a frame period needs to be read from. */
        const val MIN_STAMPS = 3

        /** Nanoseconds in a second. */
        const val NANOS_PER_SECOND = 1_000_000_000.0
    }
}
