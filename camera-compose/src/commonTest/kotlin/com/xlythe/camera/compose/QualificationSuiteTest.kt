package com.xlythe.camera.compose

import com.xlythe.camera.compose.FakeCameraProvider.Companion.BACK
import com.xlythe.camera.compose.FakeCameraProvider.Companion.FRONT
import com.xlythe.camera.compose.FakeCameraProvider.Companion.PHONE_CAPABILITIES
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlin.time.ComparableTimeMark
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds
import kotlin.time.DurationUnit
import kotlin.time.TimeSource

/**
 * The qualification suite itself, on a scripted machine whose cameras answer at once and whose
 * frames, interruptions and costs follow the test's clock, so every figure is known in advance.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class QualificationSuiteTest {
    @Test
    fun aMachineWhoseCamerasBehavePassesEveryCheck() = runTest {
        val report = qualify(Machine(listOf(BACK, FRONT)))

        assertTrue(report.passed, report.toJson())
        assertEquals(ALL_CHECKS, report.checks.map { it.name })
        assertTrue(report.checks.all { it.status == CheckStatus.PASSED }, report.toJson())
        assertEquals(emptyList(), report.needsRealCamera)
        // Each open answers at once and shows its first frame a frame later.
        assertEquals(FRAME.millis, report.measured("open-close", "firstFrameMillisWorst"))
        assertEquals(0.0, report.measured("open-close", "openMillisWorst"))
        assertEquals(30.0, report.measured("frame-rate", "previewFps"), 0.5)
        assertEquals(0.25, report.measured("resources", "cpuWhilePreviewing"), 0.01)
        assertEquals(0.0, report.measured("resources", "memoryGrowthPerCycle"))
        // The camera's frames come on while the analyzer stalls, and it gets the newest.
        assertEquals(100.0, report.measured("recording-analysis", "framesShownWhileAnalyzing"), 0.5)
        assertEquals(100.0, report.measured("recording-analysis", "framesShownAfterAnalysis"), 0.5)
        assertTrue(report.measured("recording-analysis", "analyzerGapMillisShortest") >= 300.0, report.toJson())
        assertTrue(report.measured("recording-analysis", "analyzedFrames") > 0, report.toJson())
        assertEquals(0.0, report.measured("recording-analysis", "memoryGrowthPerAnalysis"))
        // Each picture is written a frame after it's asked for.
        assertEquals(FRAME.millis, report.measured("capture", "pictureMillisWorst"), 1.0)
        // The sustained recording's file is as long as it recorded, at 30 frames a second.
        assertEquals(SUSTAINED.toDouble(DurationUnit.SECONDS), report.measured("sustained-recording", "recordedSeconds"))
        assertEquals(30.0, report.measured("sustained-recording", "recordedFps"), 0.01)
        assertEquals(0.0, report.measured("sustained-recording", "lengthDriftMillis"), 1.0)
        assertEquals(0.0, report.measured("av-sync", "startSkewMillis"))
        assertTrue("The sound and the video start together" in report.check("av-sync").observations)
        assertEquals(SOUND_LATE_MILLIS.toDouble(), report.measured("av-sync", "endSkewMillis"), 0.01)
        assertEquals(listOf("Before the $SUSTAINED recording: nominal", "After it: nominal"),
            report.check("thermals").observations)
    }

    @Test
    fun soundThatStartsLateFailsTheSyncBudget() = runTest {
        val report = qualify(Machine(listOf(BACK, FRONT), soundStartsAfter = 200.milliseconds))

        val check = report.check("av-sync")
        assertEquals(CheckStatus.FAILED, check.status, report.toJson())
        assertEquals(200.0, report.measured("av-sync", "startSkewMillis"), 0.01)
        assertTrue("The sound starts 200.0 ms after the video" in check.observations, check.observations.toString())
    }

    @Test
    fun withoutTheMicrophoneTheSyncCheckIsSkipped() = runTest {
        val report = qualify(Machine(listOf(BACK, FRONT), microphonePermission = PermissionStatus.DENIED))

        assertEquals(CheckStatus.SKIPPED, report.check("av-sync").status)
        assertEquals("the microphone permission is DENIED", report.check("av-sync").reason)
        assertEquals(CheckStatus.PASSED, report.check("sustained-recording").status, report.toJson())
    }

    @Test
    fun aTestPatternsReportSaysWhatOnlyACameraCanShow() = runTest {
        val report = qualify(Machine(listOf(BACK, FRONT), source = QualificationSource.TEST_PATTERN))

        assertTrue(report.passed, report.toJson())
        assertEquals(
            listOf(
                "discovery", "open-close", "switching", "interruption", "frame-rate", "resources",
                "recording-analysis", "capture", "sustained-recording", "av-sync"),
            report.needsRealCamera.map { it.substringBefore(':') })
    }

    @Test
    fun aMachineWithNoCameraSkipsWhatNeedsOneAndFindsNoneThere() = runTest {
        val report = qualify(Machine(emptyList()))

        assertTrue(report.passed, report.toJson())
        assertEquals(CheckStatus.PASSED, report.check("absent-camera").status)
        assertEquals(
            listOf(
                "open-close", "switching", "interruption", "frame-rate", "resources",
                "recording-analysis", "capture", "sustained-recording", "av-sync", "thermals"),
            report.checks.filter { it.status == CheckStatus.SKIPPED }.map { it.name })
        assertEquals("no camera is listed", report.check("open-close").reason)
        assertTrue(report.needsRealCamera.first().startsWith("discovery: "))
    }

    @Test
    fun withoutThePermissionAnAbsentCameraIsRefusedForIt() = runTest {
        val report = qualify(Machine(listOf(BACK), permission = PermissionStatus.REQUESTABLE))

        assertTrue(report.passed, report.toJson())
        assertEquals(CheckStatus.PASSED, report.check("absent-camera").status)
        assertEquals("the camera permission is REQUESTABLE", report.check("open-close").reason)
    }

    @Test
    fun oneCameraSkipsSwitching() = runTest {
        val report = qualify(Machine(listOf(BACK)))

        assertEquals(CheckStatus.SKIPPED, report.check("switching").status)
        assertEquals("only one camera is listed", report.check("switching").reason)
    }

    @Test
    fun aCameraThatNeverAnswersFailsEachCycle() = runTest {
        val report = qualify(Machine(listOf(BACK), answers = false), cycles = 2)

        assertFalse(report.passed)
        val openClose = report.check("open-close")
        assertEquals(CheckStatus.FAILED, openClose.status)
        assertEquals(
            listOf("cycle 1: the open of 0 didn't answer", "cycle 2: the open of 0 didn't answer"),
            openClose.problems)
    }

    @Test
    fun aSlowFirstFrameFailsItsBudget() = runTest {
        val report = qualify(Machine(listOf(BACK, FRONT), firstFrame = 3.seconds))

        val openClose = report.check("open-close")
        assertEquals(CheckStatus.FAILED, openClose.status)
        assertEquals(
            listOf("firstFrameMillisWorst was 3000.0 ms, over its budget of at most 1500.0 ms"),
            openClose.problems)
    }

    @Test
    fun aLeakFailsTheResourceCeiling() = runTest {
        val report = qualify(Machine(listOf(BACK, FRONT), leakPerSample = 8L * 1024 * 1024))

        val resources = report.check("resources")
        assertEquals(CheckStatus.FAILED, resources.status)
        assertTrue(resources.problems.single().startsWith("memoryGrowthPerCycle was 8.0 MB"))
    }

    @Test
    fun anInterruptionForTheWrongReasonFails() = runTest {
        val report = qualify(Machine(listOf(BACK), reason = InterruptionReason.IN_USE_BY_ANOTHER_APP))

        val interruption = report.check("interruption")
        assertEquals(CheckStatus.FAILED, interruption.status)
        assertEquals(
            "round 1: interrupted for IN_USE_BY_ANOTHER_APP, not BACKGROUND",
            interruption.problems.first())
    }

    @Test
    fun framesLostByTheCamerasOwnCountFailTheFrameRate() = runTest {
        // One frame shown for every two the camera made, at its full rate.
        val report = qualify(Machine(listOf(BACK, FRONT), framePeriod = FRAME * 2, madePerShown = 2))

        val frameRate = report.check("frame-rate")
        assertEquals(CheckStatus.FAILED, frameRate.status)
        assertEquals(50.0, report.measured("frame-rate", "framesShown"), 1.0)
        assertEquals(30.0, report.measured("frame-rate", "sourceFps"), 0.5)
        assertTrue(frameRate.problems.single().startsWith("framesShown was "), frameRate.problems.toString())
    }

    @Test
    fun aCameraSlowedByTheDarkIsObservedNotFailed() = runTest {
        // Every frame shown, but the camera makes only 15 a second.
        val report = qualify(Machine(listOf(BACK, FRONT), framePeriod = FRAME * 2, madePerShown = 1))

        val frameRate = report.check("frame-rate")
        assertEquals(CheckStatus.PASSED, frameRate.status, report.toJson())
        assertEquals(100.0, report.measured("frame-rate", "framesShown"), 1.0)
        assertEquals(15.0, report.measured("frame-rate", "sourceFps"), 0.5)
        assertTrue(frameRate.observations.single().startsWith("The camera made 15.0 fps"), frameRate.observations.toString())
    }

    @Test
    fun anAnalyzerHandedQueuedFramesFails() = runTest {
        val report = qualify(Machine(listOf(BACK, FRONT), queuesFrames = true))

        val check = report.check("recording-analysis")
        assertEquals(CheckStatus.FAILED, check.status)
        // A frame time, which the test's clock delays in whole milliseconds.
        assertEquals(
            listOf("analyzerGapMillisShortest was 34.0 ms, over its budget of at least 150.0 ms"),
            check.problems)
    }

    @Test
    fun aRecordingStarvedWhileFramesAreAnalyzedFails() = runTest {
        val report = qualify(Machine(listOf(BACK, FRONT), recordsWhileAnalyzing = false))

        val check = report.check("recording-analysis")
        assertEquals(CheckStatus.FAILED, check.status)
        assertEquals(
            (1..3).map { "round $it: the recording wrote nothing while frames were analyzed" },
            check.problems)
    }

    @Test
    fun aCameraListingNoFormatBeforeItOpensLetsThePlatformChoose() = runTest {
        val report = qualify(Machine(listOf(BACK.copy(formats = emptyList()), FRONT)))

        val discovery = report.check("discovery")
        assertEquals(CheckStatus.PASSED, discovery.status)
        assertEquals(1.0, report.measured("discovery", "camerasListingFormats"))
        assertEquals(
            listOf("0 lists no format before it opens, so the platform chooses its stream"),
            discovery.observations)
    }

    @Test
    fun cpuThatCoversTheTimedWorkIsTrusted() = runTest {
        val report = qualify(Machine(listOf(BACK, FRONT), workCores = 0.2))

        assertEquals(CheckStatus.PASSED, report.check("resources").status, report.toJson())
        assertEquals(0.2, report.measured("resources", "timedWorkWhilePreviewing"), 0.01)
    }

    @Test
    fun cpuUnderTheTimedWorkCantBeTrusted() = runTest {
        // As Windows' tick-charged CPU time reads a preview's short bursts: next to nothing.
        val report = qualify(Machine(listOf(BACK, FRONT), cpuCores = 0.0, workCores = 0.1))

        val resources = report.check("resources")
        assertEquals(CheckStatus.FAILED, resources.status)
        assertEquals(
            listOf("cpuWhilePreviewing can't be trusted: it's under half the 0.1 cores the process " +
                "was timed spending on frames alone, as a counter charged by sampling reads"),
            resources.problems)
        assertFalse(report.passed)
    }

    @Test
    fun aCpuCounterThatGoesBackwardsCantBeTrusted() = runTest {
        val report = qualify(Machine(listOf(BACK, FRONT), cpuCores = -0.25))

        assertEquals(
            listOf("cpuWhilePreviewing can't be trusted: the CPU counter went backwards, as one " +
                "that resets or wraps does"),
            report.check("resources").problems)
    }

    @Test
    fun cpuBeyondTheProcessorsCantBeTrusted() = runTest {
        val report = qualify(Machine(listOf(BACK, FRONT), cpuCores = 20.0))

        val problems = report.check("resources").problems
        assertEquals(
            "cpuWhilePreviewing can't be trusted: it's more than the machine's 8 processors can " +
                "give, as a counter of another process, or in the wrong unit, reads",
            problems.first())
        assertEquals(2, problems.size, "and it's over its budget")
    }

    @Test
    fun theReportIsJson() {
        assertEquals(
            """{"a":"say \"hi\"\n","b":[1,2.5,null,true],"c":{"d":0.33}}""",
            json(linkedMapOf("a" to "say \"hi\"\n", "b" to listOf(1, 2.5, null, true), "c" to mapOf("d" to 1.0 / 3))))
    }

    /** Runs the suite on [machine], with fewer cycles than a real run, on the test's clock. */
    private suspend fun TestScope.qualify(machine: Machine, cycles: Int = 3): QualificationReport {
        // Files are read and written on the test's dispatcher, as the frames are made: on the
        // platform's file threads, a window of the test's time can pass before a recording's size
        // is read once.
        machine.session = CameraSession(
            machine, backgroundScope, timeSource = testScheduler.timeSource,
            io = MediaIo(library = machine.library, io = StandardTestDispatcher(testScheduler)))
        machine.clock = testScheduler.timeSource
        machine.scope = backgroundScope
        runCurrent()
        val config = QualificationConfig(
            openCloseCycles = cycles, switches = 2, interruptions = 2, sustained = SUSTAINED)
        return QualificationSuite(machine, config, clock = testScheduler.timeSource).run()
    }

    /** The scripted machine: its provider and its host at once. */
    private class Machine(
        cameras: List<CameraInfo>,
        /** Where the camera permission stands. */
        permission: PermissionStatus = PermissionStatus.GRANTED,
        override val source: QualificationSource = QualificationSource.CAMERA,
        /** Whether an open answers; it never does where false. */
        private val answers: Boolean = true,
        /** How long after counting starts the first frame comes. */
        private val firstFrame: Duration = FRAME,
        /** How long between the frames shown. */
        private val framePeriod: Duration = FRAME,
        /**
         * How many frames the camera makes for each one shown, by timestamps the platform shows,
         * or null where it shows none.
         */
        private val madePerShown: Int? = null,
        /** How much memory each sample finds more than the last. */
        private val leakPerSample: Long = 0,
        /** The CPU the process reads as using, in cores; negative for a counter going backwards. */
        private val cpuCores: Double = 0.25,
        /** The work the host times itself, in cores, or null where it times none. */
        private val workCores: Double? = null,
        /** The reason the platform gives for an interruption. */
        private val reason: InterruptionReason = InterruptionReason.BACKGROUND,
        /**
         * Whether the analyzer gets every frame the camera makes, queued behind a slow one,
         * rather than the newest once it's free.
         */
        private val queuesFrames: Boolean = false,
        /** Whether the camera goes on recording while its frames are analyzed. */
        private val recordsWhileAnalyzing: Boolean = true,
        /** Where the microphone permission stands. */
        private val microphonePermission: PermissionStatus = PermissionStatus.GRANTED,
        /** How long after the video a recording's sound starts, as its edit list says. */
        private val soundStartsAfter: Duration = Duration.ZERO,
    ) : CameraProvider, QualificationHost {
        /** The listed cameras. */
        private val listed = MutableStateFlow(cameras)

        /** Where each permission stands. */
        private val permissions = mapOf(
            Permission.CAMERA to MutableStateFlow(permission),
            Permission.MICROPHONE to MutableStateFlow(microphonePermission),
        )

        /** Where the open camera's reports go. */
        private var open: CameraCallback? = null

        /** How many samples have been taken. */
        private var samples = 0L

        /** The test's clock, which frames and CPU time follow. */
        lateinit var clock: TimeSource.WithComparableMarks

        /** Where the open camera makes its frames and records, on the test's clock. */
        lateinit var scope: CoroutineScope

        /** Until when the analyzer is busy, or null before it first stalls. */
        private var busyUntil: ComparableTimeMark? = null

        /** When the run started, on [clock]. */
        private val started: ComparableTimeMark by lazy { clock.markNow() }

        override lateinit var session: CameraSession

        override val cameras: StateFlow<List<CameraInfo>> = listed

        override fun permissionStatus(permission: Permission): StateFlow<PermissionStatus> =
            permissions.getValue(permission)

        override fun open(camera: CameraInfo, format: CameraFormat?, callback: CameraCallback): PendingOpen {
            open = callback
            if (answers) {
                val streamed = format ?: camera.formats.firstOrNull() ?: FRONT.formats.first()
                callback.onOpened(ScriptedCamera(), streamed, PHONE_CAPABILITIES)
            }
            return PendingOpen { }
        }

        /**
         * An open camera that makes a frame each frame time: it records the frame into a
         * recording under way, and hands it to an analysis where the analyzer is free.
         */
        private inner class ScriptedCamera : OpenedCamera {
            override val frames = FakeFrameSource()

            override val capture = FakeCapture()

            /** Makes the frames until the camera closes. */
            private val making = scope.launch {
                while (true) {
                    delay(FRAME)
                    makeFrame()
                }
            }

            /** Makes one frame. */
            private fun makeFrame() {
                val analyzing = frames.starts.any { !it.closed }
                capture.pictures.filter { !it.result.isCompleted && !it.cancelled }.forEach { it.succeed() }
                capture.recordings.lastOrNull()?.let { recording ->
                    if (!recording.start.isCompleted) {
                        recording.begin()
                        // The movie's header, as long as the sustained recording runs, whose
                        // media data runs to the end of the file and takes the frames after it.
                        recording.record(movie(SUSTAINED, soundStartsAfter))
                    }
                    if (recording.stops == 0 && (recordsWhileAnalyzing || !analyzing)) {
                        recording.record(ByteArray(BYTES_PER_FRAME))
                    }
                }
                val now = clock.markNow()
                if (queuesFrames || busyUntil.let { it == null || it <= now }) {
                    val stamp = (now - started).inWholeNanoseconds
                    frames.starts.forEach { it.offer(stamp) }
                }
            }

            override fun close() {
                making.cancel()
            }
        }

        override val platform = "test"

        override val processors = 8

        override val machine = mapOf("model" to "scripted")

        override fun countFrames(clock: TimeSource.WithComparableMarks): FrameCount {
            val start = clock.markNow()
            return object : FrameCount {
                override val frames: Long
                    get() {
                        val elapsed = start.elapsedNow() - firstFrame
                        return if (elapsed.isNegative()) 0 else elapsed.inWholeMicroseconds / framePeriod.inWholeMicroseconds + 1
                    }

                override val first: ComparableTimeMark?
                    get() = if (frames > 0) start + firstFrame else null

                override val made: Long?
                    get() = madePerShown?.let { frames * it }

                override val sourceFps: Double?
                    get() = madePerShown?.let { it / framePeriod.toDouble(DurationUnit.SECONDS) }

                override fun stop() = Unit
            }
        }

        override val noFrameCount = ""

        override val interruption = object : InterruptionDriver {
            override val expected = InterruptionReason.BACKGROUND

            override suspend fun interrupt() {
                open?.onInterrupted(reason)
            }

            override suspend fun end() {
                open?.onInterruptionEnded()
            }
        }

        override val noInterruption = ""

        override val memoryMeasure = "scripted"

        override val notes = emptyList<String>()

        override fun thermal() = "nominal"

        override fun collectGarbage() = Unit

        override fun stall(duration: Duration) {
            busyUntil = clock.markNow() + duration
        }

        override fun silence() = Unit

        override fun resources(): ResourceSample {
            samples++
            // A steady share of a core, and memory that grows only where the test leaks.
            val elapsed = started.elapsedNow().inWholeNanoseconds
            return ResourceSample(
                (elapsed * cpuCores).toLong(),
                BASE_MEMORY + samples * leakPerSample,
                workCores?.let { (elapsed * it).toLong() },
            )
        }
    }

    private companion object {
        /** Every check, in the order the suite runs them. */
        val ALL_CHECKS = listOf(
            "discovery", "absent-camera", "open-close", "switching", "interruption", "frame-rate",
            "resources", "recording-analysis", "capture", "sustained-recording", "av-sync", "thermals")

        /** How much video the scripted camera records each frame. */
        const val BYTES_PER_FRAME = 1_000

        /** How long the sustained recording runs in these tests. */
        val SUSTAINED = 4.seconds

        /** How much longer than the video the scripted movie's sound lasts, in milliseconds. */
        const val SOUND_LATE_MILLIS = 50

        /** The scripted movie's time scale, in units a second. */
        const val MOVIE_SCALE = 1_000

        /**
         * A movie's header and the start of its media data, which runs to the end of the file, for
         * [length] as a camera records it: 30 frames a second of video, and sound
         * that lasts [SOUND_LATE_MILLIS] longer, starting [soundAfter] later behind a gap in its
         * edit list where that's more than nothing.
         */
        fun movie(length: Duration, soundAfter: Duration): ByteArray {
            val millis = length.inWholeMilliseconds.toInt()
            val video = track("vide", 30_000, millis * 30, millis * 30 / 1_000, emptyList())
            val gap = soundAfter.inWholeMilliseconds.toInt()
            val soundMillis = millis + SOUND_LATE_MILLIS
            val edits = if (gap > 0) listOf(gap to -1, soundMillis to 0) else emptyList()
            val sound = track("soun", 48_000, soundMillis * 48, soundMillis * 48 / 1_024, edits)
            val mvhd = box("mvhd", int(0) + int(0) + int(0) + int(MOVIE_SCALE) + int(millis + gap) + ByteArray(80))
            return box("ftyp", "isom".encodeToByteArray() + int(0) + "isommp41".encodeToByteArray()) +
                box("moov", mvhd + video + sound) + int(0) + "mdat".encodeToByteArray()
        }

        /** A track of [samples] samples, [media] long in its [scale], with an edit list where [edits] has any. */
        fun track(handler: String, scale: Int, media: Int, samples: Int, edits: List<Pair<Int, Int>>): ByteArray {
            val length = media.toLong() * MOVIE_SCALE / scale
            val tkhd = box("tkhd", int(0) + int(0) + int(0) + int(1) + int(0) + int(length.toInt()) + ByteArray(60))
            val edts = if (edits.isEmpty()) ByteArray(0) else box(
                "edts",
                box("elst", int(0) + int(edits.size) +
                    edits.map { (duration, time) -> int(duration) + int(time) + int(0x10000) }
                        .reduce { a, b -> a + b }))
            val mdhd = box("mdhd", int(0) + int(0) + int(0) + int(scale) + int(media) + int(0))
            val hdlr = box("hdlr", int(0) + int(0) + handler.encodeToByteArray() + ByteArray(13))
            val stbl = box("stbl", box("stsz", int(0) + int(1) + int(samples)) + box("stco", int(0) + int(1) + int(0)))
            return box("trak", tkhd + edts + box("mdia", mdhd + hdlr + box("minf", stbl)))
        }

        /** An MP4 box of [type] holding [body]. */
        fun box(type: String, body: ByteArray): ByteArray = int(8 + body.size) + type.encodeToByteArray() + body

        /** [value] as four big-endian bytes. */
        fun int(value: Int): ByteArray = byteArrayOf(
            (value ushr 24).toByte(), (value ushr 16).toByte(), (value ushr 8).toByte(), value.toByte())

        /** A frame's time at 30 frames a second, to the microsecond. */
        val FRAME = 33_333.0.milliseconds / 1000

        /** The scripted machine's memory before any leak. */
        const val BASE_MEMORY = 100L * 1024 * 1024

        /** This duration in milliseconds, as the report rounds it. */
        val Duration.millis: Double
            get() = format(toDouble(DurationUnit.MILLISECONDS)).toDouble()

        /** The check named [name]. */
        fun QualificationReport.check(name: String): CheckResult = checks.single { it.name == name }

        /** The figure the check named [checkName] measured as [name], as the report rounds it. */
        fun QualificationReport.measured(checkName: String, name: String): Double =
            check(checkName).measurements.single { it.name == name }.value.let { format(it).toDouble() }
    }
}
