package com.xlythe.camera.compose

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.concurrent.atomics.AtomicInt
import kotlin.concurrent.atomics.AtomicLong
import kotlin.concurrent.atomics.ExperimentalAtomicApi
import kotlin.math.abs
import kotlin.math.min
import kotlin.time.ComparableTimeMark
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.nanoseconds
import kotlin.time.Duration.Companion.seconds
import kotlin.time.DurationUnit
import kotlin.time.TimeSource

/** How long and how often each check runs. */
internal class QualificationConfig(
    /** How many times the camera is opened and closed. */
    val openCloseCycles: Int = 20,
    /** How many times the session moves on to the next camera. */
    val switches: Int = 6,
    /** How many times the camera is interrupted and given back. */
    val interruptions: Int = 3,
    /** How long a preview settles before it's measured. */
    val warm: Duration = 2.seconds,
    /** How long a preview is measured. */
    val measure: Duration = 5.seconds,
    /** How long the platform has to answer anything. */
    val timeout: Duration = 15.seconds,
    /** How long discovery has to list a camera. */
    val discovery: Duration = 3.seconds,
    /**
     * How many times frames are analyzed while the camera records and the analysis is cancelled
     * with the recording running on, each time with a recording of its own.
     */
    val analysisRounds: Int = 3,
    /** How long the slow analyzer takes over each frame. */
    val slowAnalyzer: Duration = 300.milliseconds,
    /** How many pictures are taken, each timed from the call to its file. */
    val pictures: Int = 5,
    /** How long the sustained recording runs, with sound where the microphone is allowed. */
    val sustained: Duration = 60.seconds,
)

/**
 * What a qualified machine keeps to. Latencies are held at their worst, since that's what a user
 * waits through. Each is about twice the worst of the first runs (a Galaxy S25 Ultra on all four
 * camera-view backends, and test patterns on macOS, Windows and Linux), so a slower device has
 * room and a regression doesn't; CPU keeps room for a webcam's decoding, which test patterns
 * don't need.
 */
internal class QualificationBudgets(
    /** The slowest an open may take to answer, in milliseconds; 422 at worst so far. */
    val openMillis: Double = 1_000.0,
    /** The slowest the first frame may take to reach the preview, after an open or a switch starts; 805 so far. */
    val firstFrameMillis: Double = 1_500.0,
    /** The slowest a switch to another camera may take to answer; 503 so far. */
    val switchMillis: Double = 1_000.0,
    /** The slowest a close may take to finish; 9 so far. */
    val closeMillis: Double = 250.0,
    /** The slowest the camera may take to come back after an interruption ends; 454 so far. */
    val resumeMillis: Double = 1_000.0,
    /**
     * The share of frames the preview must show: of those the camera made, where its timestamps
     * say, and otherwise of the format's preview rate, up to 30 frames a second.
     */
    val frameRateShare: Double = 0.8,
    /** The most CPU the process may use while previewing, in cores; 0.2 so far. */
    val cpuCores: Double = 1.0,
    /** The most the process's memory may grow while previewing, in megabytes; 103 so far. */
    val previewMemoryMb: Double = 192.0,
    /** The most the process's memory may grow with each open and close, in megabytes; 1.0 so far. */
    val memoryPerCycleMb: Double = 2.0,
    /**
     * The share of a recording's preview frames the preview must still show while a slow
     * analyzer reads the frames: an analyzer that holds up the camera starves the preview too.
     */
    val framesShownWhileAnalyzing: Double = 0.8,
    /** The most the process's memory may grow with each analysis started and cancelled, in megabytes. */
    val memoryPerAnalysisMb: Double = 2.0,
    /** The slowest a picture may take, from the call to its file, in milliseconds; 1,039 so far. */
    val captureMillis: Double = 2_000.0,
    /**
     * The most a sustained recording's video may differ in length from the time between its
     * start and its stop, in milliseconds; 164 so far.
     */
    val recordingDriftMillis: Double = 350.0,
    /**
     * The share of the format's rate, up to 30 frames a second, a sustained recording's video
     * must hold over its whole length; 98.9% at worst so far.
     */
    val recordedFrameShare: Double = 0.8,
    /** The most the process's memory may grow over the sustained recording, in megabytes; 21 so far. */
    val sustainedMemoryMb: Double = 48.0,
    /**
     * The most a recording's sound and video may start apart, in milliseconds: 10 so far where
     * they pass, held to 100, under the lead a viewer notices sound taking over the picture,
     * rather than to twice that.
     */
    val avStartSkewMillis: Double = 100.0,
    /** The most a recording's sound and video may end apart, in milliseconds; 64 so far. */
    val avEndSkewMillis: Double = 130.0,
)

/**
 * Qualifies the multiplatform session on the machine [host] runs on: discovery, an absent
 * camera, open and close cycles, switching, interruptions, the preview's frame rate and first-frame
 * latency, what the process costs, recordings while a slow analyzer reads the frames and is
 * cancelled, pictures, and a sustained recording with its sound against its video and the device's
 * thermal state around it. Every platform runs the same checks through its own
 * provider; what a platform can't do, it skips with the host's reason, and the report says what a
 * real camera would still have to show.
 */
internal class QualificationSuite(
    /** The machine under test. */
    private val host: QualificationHost,
    /** How long and how often each check runs. */
    private val config: QualificationConfig = QualificationConfig(),
    /** What the figures are held to. */
    private val budgets: QualificationBudgets = QualificationBudgets(),
    /** The clock every figure is measured on, and which the host stamps frames with. */
    private val clock: TimeSource.WithComparableMarks = TimeSource.Monotonic,
) {
    /** The session under test. */
    private val session: CameraSession
        get() = host.session

    /** Runs every check and reports what it found. */
    suspend fun run(): QualificationReport {
        val start = clock.markNow()
        val cameras = withTimeoutOrNull(config.discovery) {
            session.cameras.first { it.isNotEmpty() }
        } ?: session.cameras.value
        val permission = session.provider.permissionStatus(Permission.CAMERA).value
        val baseline = host.resources()
        val checks = mutableListOf(discovery(cameras), absentCamera(cameras, permission))
        val unable = when {
            cameras.isEmpty() -> "no camera is listed"
            permission != PermissionStatus.GRANTED -> "the camera permission is ${permission.name}"
            else -> null
        }
        if (unable != null) {
            // What this runner couldn't do even with a camera, so the report says that too.
            val countable = host.countFrames(clock)?.also { it.stop() } != null
            val limits = mapOf(
                "interruption" to host.noInterruption.takeIf { host.interruption == null },
                "frame-rate" to host.noFrameCount.takeIf { !countable },
            )
            for (name in CAMERA_CHECKS) {
                val limit = limits[name]
                val needs = if (limit == null) NEEDS_CAMERA else "$NEEDS_CAMERA; even with one, $limit"
                checks += CheckResult.skipped(name, unable, needs)
            }
        } else {
            val first = cameras.first()
            val cycles = openClose(first)
            checks += cycles.result
            checks += switching(cameras)
            checks += interruption(first)
            val preview = frameRate(first)
            checks += preview.result
            checks += resources(baseline, preview, cycles)
            checks += recordingAnalysis(first)
            checks += capture(first)
            checks += sustainedRecording(first)
        }
        closeAndWait()
        return QualificationReport(
            platform = host.platform,
            machine = host.machine,
            source = host.source,
            permission = permission,
            cameras = cameras,
            memoryMeasure = host.memoryMeasure,
            checks = checks,
            notes = host.notes,
            seconds = start.elapsedNow().toDouble(DurationUnit.SECONDS),
        )
    }

    /** The cameras listed are whole: each has its own ID, a lens and a format with a rate. */
    private fun discovery(cameras: List<CameraInfo>): CheckResult {
        val problems = mutableListOf<String>()
        cameras.groupBy { it.id }.filterValues { it.size > 1 }.keys.forEach {
            problems += "${it.value} is listed more than once"
        }
        val observations = mutableListOf<String>()
        for (camera in cameras) {
            if (camera.lenses.isEmpty()) problems += "${camera.id.value} lists no lens"
            // The contract allows it: the platform then chooses the stream, and lists it once open.
            if (camera.formats.isEmpty()) {
                observations += "${camera.id.value} lists no format before it opens, so the platform chooses its stream"
            }
            if (camera.formats.any { it.frameRates.isEmpty() }) {
                problems += "${camera.id.value} lists a format with no frame rate"
            }
        }
        val needs = when {
            cameras.isEmpty() -> "a camera to list, with its lenses and formats"
            host.source == QualificationSource.TEST_PATTERN ->
                "a camera's own lenses and formats, as its driver lists them"
            else -> null
        }
        return CheckResult.ran(
            "discovery",
            listOf(
                Measurement("cameras", cameras.size.toDouble(), "cameras"),
                Measurement("camerasListingFormats", cameras.count { it.formats.isNotEmpty() }.toDouble(), "cameras"),
            ),
            problems,
            needs,
            observations,
        )
    }

    /**
     * Opening a camera the machine doesn't have fails at once, for the permission where it's
     * missing and as not found where it's granted, and never hangs or opens.
     */
    private suspend fun absentCamera(
        cameras: List<CameraInfo>,
        permission: PermissionStatus,
    ): CheckResult {
        var id = CameraId(ABSENT_CAMERA)
        while (cameras.any { it.id == id }) id = CameraId(id.value + "-")
        val mark = clock.markNow()
        val state = withTimeoutOrNull(config.timeout) { session.open(id) }
        val answer = mark.elapsedNow()
        closeAndWait()
        val expected = if (permission == PermissionStatus.GRANTED) {
            CameraFailure.NotFound
        } else {
            CameraFailure.PermissionDenied(permission)
        }
        val problems = when {
            state == null -> listOf("the open didn't answer within ${config.timeout}")
            state !is CameraSessionState.Failed -> listOf("the open ended $state")
            state.failure != expected -> listOf("the open failed with ${state.failure}, not $expected")
            else -> emptyList()
        }
        return CheckResult.ran(
            "absent-camera",
            listOf(Measurement("answerMillis", answer.millis, "ms", Budget.atMost(budgets.openMillis))),
            problems,
            null,
        )
    }

    /** The camera opens and closes [QualificationConfig.openCloseCycles] times, streaming each time. */
    private suspend fun openClose(camera: CameraInfo): Cycles {
        val opens = mutableListOf<Duration>()
        val firstFrames = mutableListOf<Duration>()
        val closes = mutableListOf<Duration>()
        val memory = mutableListOf<Long>()
        val problems = mutableListOf<String>()
        repeat(config.openCloseCycles) { cycle ->
            val opened = timedOpen(camera.id)
            problems += opened.problems("cycle ${cycle + 1}", camera.id)
            if (opened.state is CameraSessionState.Open) opens += opened.answer
            opened.firstFrame?.let { firstFrames += it }
            val closed = closeAndWait()
            if (closed == null) {
                problems += "cycle ${cycle + 1}: the close didn't finish within ${config.timeout}"
            } else {
                closes += closed
            }
            host.collectGarbage()
            host.resources().memoryBytes?.let { memory += it }
        }
        val measurements = latencies("open", opens, budgets.openMillis) +
            latencies("firstFrame", firstFrames, budgets.firstFrameMillis) +
            latencies("close", closes, budgets.closeMillis)
        // Over the second half only: the first cycles load what's loaded once, and a runtime's heap
        // grows to its working size, neither of which a cycle leaks.
        val from = memory.size / 2
        val perCycle = if (memory.size - from >= 2) {
            (memory.last() - memory[from]).toDouble() / (memory.size - 1 - from) / BYTES_PER_MB
        } else {
            null
        }
        val result = CheckResult.ran(
            "open-close",
            listOf(Measurement("cycles", config.openCloseCycles.toDouble(), "cycles")) + measurements,
            problems,
            testPatternNeeds("a camera driver's open and release, which a test pattern doesn't go through"),
        )
        return Cycles(result, perCycle)
    }

    /** One session moves from camera to camera, each opening and streaming in turn. */
    private suspend fun switching(cameras: List<CameraInfo>): CheckResult {
        if (cameras.size < 2) {
            return CheckResult.skipped("switching", "only one camera is listed", "a second camera")
        }
        val problems = mutableListOf<String>()
        val switches = mutableListOf<Duration>()
        val firstFrames = mutableListOf<Duration>()
        val start = timedOpen(cameras.first().id)
        problems += start.problems("the first open", cameras.first().id)
        if (start.state is CameraSessionState.Open) {
            repeat(config.switches) { index ->
                val target = cameras[(index + 1) % cameras.size]
                val opened = timedOpen(target.id)
                problems += opened.problems("switch ${index + 1}", target.id)
                if (opened.state is CameraSessionState.Open) switches += opened.answer
                opened.firstFrame?.let { firstFrames += it }
            }
        }
        closeAndWait()
        return CheckResult.ran(
            "switching",
            latencies("switch", switches, budgets.switchMillis) +
                latencies("firstFrameAfterSwitch", firstFrames, budgets.firstFrameMillis),
            problems,
            testPatternNeeds("switching between physical cameras, which share the camera service"),
        )
    }

    /** The system interrupts the open camera and gives it back, as often as the config says. */
    private suspend fun interruption(camera: CameraInfo): CheckResult {
        val driver = host.interruption
            ?: return CheckResult.skipped(
                "interruption", host.noInterruption, "a camera the system interrupts")
        val problems = mutableListOf<String>()
        val resumes = mutableListOf<Duration>()
        val firstFrames = mutableListOf<Duration>()
        val start = timedOpen(camera.id)
        problems += start.problems("the open", camera.id)
        if (start.state is CameraSessionState.Open) {
            repeat(config.interruptions) { round ->
                val name = "round ${round + 1}"
                driver.interrupt()
                val interrupted = withTimeoutOrNull(config.timeout) {
                    session.state.first { it is CameraSessionState.Interrupted }
                } as CameraSessionState.Interrupted?
                when {
                    interrupted == null ->
                        problems += "$name: no interruption within ${config.timeout}: ${session.state.value}"
                    interrupted.reason != driver.expected ->
                        problems += "$name: interrupted for ${interrupted.reason}, not ${driver.expected}"
                }
                val count = host.countFrames(clock)
                val mark = clock.markNow()
                driver.end()
                val back = withTimeoutOrNull(config.timeout) {
                    session.state.first { it is CameraSessionState.Open }
                }
                if (back == null) {
                    problems += "$name: not open again within ${config.timeout}: ${session.state.value}"
                } else {
                    resumes += mark.elapsedNow()
                    if (count != null) {
                        val first = awaitFirstFrame(count)
                        if (first == null) {
                            problems += "$name: no frame within ${config.timeout} of coming back"
                        } else {
                            firstFrames += first - mark
                        }
                    }
                }
                count?.stop()
            }
        }
        closeAndWait()
        return CheckResult.ran(
            "interruption",
            latencies("resume", resumes, budgets.resumeMillis) +
                latencies("firstFrameAfterResume", firstFrames, budgets.firstFrameMillis),
            problems,
            testPatternNeeds("an interruption of a camera, rather than of a test pattern"),
        )
    }

    /** The open preview's frame rate, once settled, and what the process costs meanwhile. */
    private suspend fun frameRate(camera: CameraInfo): Preview {
        val opened = timedOpen(camera.id)
        val open = opened.state as? CameraSessionState.Open
        if (open == null) {
            closeAndWait()
            val result = CheckResult.ran(
                "frame-rate", emptyList(), opened.problems("the open", camera.id), null)
            return Preview(result, null, null, null)
        }
        delay(config.warm)
        val count = host.countFrames(clock)
        val before = host.resources()
        val mark = clock.markNow()
        delay(config.measure)
        val frames = count?.frames
        val made = count?.made
        val sourceFps = count?.sourceFps
        val elapsed = mark.elapsedNow()
        val after = host.resources()
        count?.stop()
        closeAndWait()
        val result = if (frames == null) {
            CheckResult.skipped("frame-rate", host.noFrameCount, "frames this platform can count")
        } else {
            val fps = frames / elapsed.toDouble(DurationUnit.SECONDS)
            val formatRate = open.format.frameRates.maxOfOrNull { it.endInclusive.toDouble() }
                ?: PREVIEW_RATE
            val floor = min(formatRate, PREVIEW_RATE) * budgets.frameRateShare
            val measurements = mutableListOf<Measurement>()
            val observations = mutableListOf<String>()
            if (made != null && sourceFps != null && made > 0) {
                // The source's own timestamps tell frames the preview lost from frames never made,
                // so the budget is on the loss; the rate itself follows exposure, and so the light.
                measurements += Measurement("previewFps", fps, "fps")
                measurements += Measurement("sourceFps", sourceFps, "fps")
                measurements += Measurement(
                    "framesShown", frames * PERCENT / made, "%", Budget.atLeast(budgets.frameRateShare * PERCENT))
                if (sourceFps < floor) {
                    observations += "The camera made ${format(sourceFps)} fps, under the ${format(floor)} " +
                        "its format allows a preview: a sensor slows its frames to expose for low light, " +
                        "so qualifying the rate itself needs a run in good light."
                }
            } else {
                measurements += Measurement("previewFps", fps, "fps", Budget.atLeast(floor))
            }
            measurements += Measurement("formatFps", formatRate, "fps")
            measurements += Measurement("frames", frames.toDouble(), "frames")
            measurements += Measurement("width", open.format.resolution.width.toDouble(), "px")
            measurements += Measurement("height", open.format.resolution.height.toDouble(), "px")
            CheckResult.ran(
                "frame-rate",
                measurements,
                emptyList(),
                testPatternNeeds("a sensor's frame rate, which exposure and light can lower"),
                observations,
            )
        }
        return Preview(result, before, after, elapsed)
    }

    /** What the process costs while previewing, and whether open and close cycles leak. */
    private fun resources(baseline: ResourceSample, preview: Preview, cycles: Cycles): CheckResult {
        val measurements = mutableListOf<Measurement>()
        val before = preview.before
        val after = preview.after
        val elapsed = preview.elapsed
        if (before?.cpuNanos != null && after?.cpuNanos != null && elapsed != null) {
            val nanos = elapsed.toDouble(DurationUnit.NANOSECONDS)
            val cores = (after.cpuNanos - before.cpuNanos) / nanos
            val work = if (before.workNanos != null && after.workNanos != null && after.workNanos >= before.workNanos) {
                (after.workNanos - before.workNanos) / nanos
            } else {
                null
            }
            measurements += Measurement(
                "cpuWhilePreviewing", cores, "cores", Budget.atMost(budgets.cpuCores), cpuDoubt(cores, work))
            work?.let { measurements += Measurement("timedWorkWhilePreviewing", it, "cores") }
        }
        if (baseline.memoryBytes != null && after?.memoryBytes != null) {
            measurements += Measurement(
                "memoryGrowthWhilePreviewing",
                (after.memoryBytes - baseline.memoryBytes).toDouble() / BYTES_PER_MB,
                "MB",
                Budget.atMost(budgets.previewMemoryMb))
            measurements += Measurement("memoryWhilePreviewing", after.memoryBytes.toDouble() / BYTES_PER_MB, "MB")
        }
        cycles.memoryPerCycleMb?.let {
            measurements += Measurement("memoryGrowthPerCycle", it, "MB", Budget.atMost(budgets.memoryPerCycleMb))
        }
        if (measurements.isEmpty()) {
            return CheckResult.skipped(
                "resources", "the platform reports neither CPU time nor memory", null)
        }
        return CheckResult.ran(
            "resources",
            measurements,
            emptyList(),
            testPatternNeeds("a camera driver's and image processor's own cost"),
        )
    }

    /**
     * A slow analyzer reads the frames while the camera records, and is cancelled with the
     * recording still running, round after round, each round with a recording of its own. The
     * analysis starts before its recording, as an app's that reads every frame does. The preview
     * keeps its rate and the recording keeps growing while the analyzer runs and after it's
     * cancelled, the analyzer gets the newest frame rather than a queue of old ones, a cancelled
     * analysis never calls its analyzer again, and a round leaves nothing held.
     */
    private suspend fun recordingAnalysis(camera: CameraInfo): CheckResult {
        val opened = timedOpen(camera.id)
        val open = opened.state as? CameraSessionState.Open
        if (open == null) {
            closeAndWait()
            return CheckResult.ran(RECORDING_ANALYSIS, emptyList(), opened.problems("the open", camera.id), null)
        }
        val unable = when {
            open.capabilities.video !is Capability.Supported -> "the camera doesn't record: ${open.capabilities.video}"
            session.frameSource.value == null -> "the platform gives no frames to analyze"
            else -> null
        }
        if (unable != null) {
            closeAndWait()
            return CheckResult.skipped(RECORDING_ANALYSIS, unable, "a camera that records and gives frames to analyze")
        }
        host.silence()
        val problems = mutableListOf<String>()
        val observations = mutableListOf<String>()
        val alone = recorded("the recording with nothing analyzed", problems) { recording ->
            delay(config.warm)
            measureRecording(recording, null)
        }
        if (alone == null) {
            closeAndWait()
            return CheckResult.ran(RECORDING_ANALYSIS, emptyList(), problems, null)
        }
        // A file written in chunks larger than a window's worth can't show a starved recording.
        val growsInAWindow = alone.bytes > 0
        if (!growsInAWindow) {
            observations += "The recording's file didn't grow over ${config.measure} with nothing analyzed, " +
                "so its size can't show whether analysis starves it"
        }
        val rounds = mutableListOf<AnalysisRound>()
        val memory = mutableListOf<Long>()
        repeat(config.analysisRounds) { index ->
            val round = "round ${index + 1}"
            analysisRound(round, problems)?.let { measured ->
                if (measured.during.analyzed == 0) {
                    problems += "$round: no frame reached the analyzer while the camera recorded"
                }
                if (growsInAWindow && measured.during.bytes <= 0) {
                    problems += "$round: the recording wrote nothing while frames were analyzed"
                }
                if (growsInAWindow && measured.after.bytes <= 0) {
                    problems += "$round: the recording wrote nothing after its analysis was cancelled"
                }
                rounds += measured
            }
            host.collectGarbage()
            host.resources().memoryBytes?.let { memory += it }
        }
        closeAndWait()
        return CheckResult.ran(
            RECORDING_ANALYSIS,
            recordingAnalysisMeasurements(alone, rounds, memory),
            problems,
            testPatternNeeds("a camera's own frames and encoder, which a test pattern's solid colour barely loads"),
            observations,
        )
    }

    /**
     * One round of [recordingAnalysis]: a slow analysis that has begun getting frames, a recording
     * started under it, and the analysis cancelled while the recording runs on. Null where the
     * round couldn't run, with what stopped it in [problems].
     */
    private suspend fun analysisRound(round: String, problems: MutableList<String>): AnalysisRound? {
        val analysis = SlowAnalysis()
        var failure: Throwable? = null
        val measured = coroutineScope {
            val job = launch {
                try {
                    session.analyzeFrames(FrameOptions(maxDimension = ANALYSIS_SIZE)) { frame ->
                        analysis.onFrame(frame.timestampNanos)
                        host.stall(config.slowAnalyzer)
                    }
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    failure = e
                }
            }
            withTimeoutOrNull(config.timeout) {
                while (analysis.frames == 0 && job.isActive) delay(POLL)
            }
            if (analysis.frames == 0) {
                job.cancelAndJoin()
                if (failure == null) problems += "$round: no frame reached the analyzer within ${config.timeout}"
                return@coroutineScope null
            }
            recorded(round, problems) { recording ->
                delay(config.warm)
                val during = measureRecording(recording, analysis)
                job.cancelAndJoin()
                val counted = analysis.frames
                // Long enough for several of the slow analyzer's calls to have come, were any to.
                val after = measureRecording(recording, null)
                if (analysis.frames != counted) {
                    problems += "$round: the analyzer was called ${analysis.frames - counted} times after its analysis was cancelled"
                }
                AnalysisRound(during, after)
            }.also { job.cancelAndJoin() }
        }
        failure?.let { problems += "$round: the analysis failed: $it" }
        return measured
    }

    /**
     * Records while [block] runs, and returns what it gives once the recording has finished and
     * its file is let go of. Null where the recording didn't start or didn't finish, with why in
     * [problems], named as [what].
     */
    private suspend fun <T> recorded(
        what: String,
        problems: MutableList<String>,
        block: suspend (Recording) -> T,
    ): T? {
        val recording = try {
            withTimeoutOrNull(config.timeout) {
                session.startRecording(MediaDestination.Temporary, RecordingOptions(audio = false))
            }
        } catch (e: CaptureException) {
            problems += "$what: the recording didn't start: ${e.failure}"
            return null
        }
        if (recording == null) {
            problems += "$what: the recording didn't start within ${config.timeout}"
            return null
        }
        val result = block(recording)
        try {
            val media = withTimeoutOrNull(config.timeout) { recording.stop() }
            if (media == null) {
                problems += "$what: the recording didn't finish within ${config.timeout}"
                return null
            }
            media.close()
        } catch (e: CaptureException) {
            problems += "$what: the recording failed: ${e.failure}"
            return null
        }
        return result
    }

    /**
     * Pictures, each timed from the call until its file is written: what a user waits through
     * after the shutter. The flash stays off.
     */
    private suspend fun capture(camera: CameraInfo): CheckResult {
        val opened = timedOpen(camera.id)
        val open = opened.state as? CameraSessionState.Open
        if (open == null) {
            closeAndWait()
            return CheckResult.ran(CAPTURE, emptyList(), opened.problems("the open", camera.id), null)
        }
        if (open.capabilities.photo !is Capability.Supported) {
            closeAndWait()
            return CheckResult.skipped(
                CAPTURE, "the camera takes no pictures: ${open.capabilities.photo}", "a camera that takes pictures")
        }
        delay(config.warm)
        host.silence()
        val problems = mutableListOf<String>()
        val durations = mutableListOf<Duration>()
        repeat(config.pictures) { index ->
            val mark = clock.markNow()
            try {
                val media = withTimeoutOrNull(config.timeout) {
                    session.takePicture(MediaDestination.Temporary, PictureOptions(flash = FlashMode.OFF))
                }
                if (media == null) {
                    problems += "picture ${index + 1} didn't finish within ${config.timeout}"
                } else {
                    durations += mark.elapsedNow()
                    media.close()
                }
            } catch (e: CaptureException) {
                problems += "picture ${index + 1} failed: ${e.failure}"
            }
        }
        closeAndWait()
        return CheckResult.ran(
            CAPTURE, latencies("picture", durations, budgets.captureMillis), problems,
            testPatternNeeds("a sensor's exposure and the platform's processing, which a test pattern skips"))
    }

    /**
     * One recording of [QualificationConfig.sustained], with sound where the microphone is
     * allowed: its file's length and frame rate, the memory it cost, its sound against its video,
     * and the device's thermal state before and after, where the platform reports one.
     */
    private suspend fun sustainedRecording(camera: CameraInfo): List<CheckResult> {
        val opened = timedOpen(camera.id)
        val open = opened.state as? CameraSessionState.Open
        if (open == null || open.capabilities.video !is Capability.Supported) {
            closeAndWait()
            val first = if (open == null) {
                CheckResult.ran(SUSTAINED, emptyList(), opened.problems("the open", camera.id), null)
            } else {
                CheckResult.skipped(
                    SUSTAINED, "the camera doesn't record: ${open.capabilities.video}", "a camera that records")
            }
            return listOf(first) + listOf(AV_SYNC, THERMALS).map {
                CheckResult.skipped(it, "the sustained recording didn't run", "a camera that records")
            }
        }
        delay(config.warm)
        host.silence()
        val microphone = session.provider.permissionStatus(Permission.MICROPHONE).value
        val noSound = when {
            microphone != PermissionStatus.GRANTED -> "the microphone permission is ${microphone.name}"
            open.capabilities.audio !is Capability.Supported -> "the camera records no sound: ${open.capabilities.audio}"
            else -> null
        }
        val sound = noSound == null
        val problems = mutableListOf<String>()
        val thermalBefore = host.thermal()
        host.collectGarbage()
        val before = host.resources()
        val count = host.countFrames(clock)
        val recording = try {
            withTimeoutOrNull(config.timeout) {
                session.startRecording(MediaDestination.Temporary, RecordingOptions(audio = sound))
            }.also { if (it == null) problems += "the recording didn't start within ${config.timeout}" }
        } catch (e: CaptureException) {
            problems += "the recording didn't start: ${e.failure}"
            null
        }
        val started = clock.markNow()
        var info: Mp4Info? = null
        var recorded: Duration? = null
        if (recording != null) {
            delay(config.sustained)
            recorded = started.elapsedNow()
            try {
                val media = withTimeoutOrNull(config.timeout) { recording.stop() }
                if (media == null) {
                    problems += "the recording didn't finish within ${config.timeout}"
                } else {
                    val path = (media.source as? MediaSource.File)?.path
                    info = path?.let { Mp4Info.read(it) }
                    if (info == null) problems += "the recording's file couldn't be read as an MP4"
                    media.close()
                }
            } catch (e: CaptureException) {
                problems += "the recording failed: ${e.failure}"
            }
        }
        val shown = count?.frames
        count?.stop()
        host.collectGarbage()
        val after = host.resources()
        val thermalAfter = host.thermal()
        closeAndWait()

        val measurements = mutableListOf<Measurement>()
        val video = info?.video
        if (info != null && video == null) problems += "the recording has no video track"
        if (video != null && recorded != null) {
            val listed = open.format.frameRates.maxOfOrNull { it.endInclusive.toDouble() } ?: PREVIEW_RATE
            val rate = minOf(listed, PREVIEW_RATE)
            measurements += Measurement("recordedSeconds", video.durationUs / MICROS, "s")
            measurements += Measurement(
                "lengthDriftMillis", abs(video.durationUs / 1_000.0 - recorded.millis), "ms",
                Budget.atMost(budgets.recordingDriftMillis))
            measurements += Measurement(
                "recordedFps", video.framesPerSecond, "fps", Budget.atLeast(budgets.recordedFrameShare * rate))
            measurements += Measurement("recordedFrames", video.sampleCount.toDouble(), "frames")
        }
        if (shown != null && recorded != null) {
            measurements += Measurement(
                "previewFpsWhileRecording", shown / recorded.toDouble(DurationUnit.SECONDS), "fps")
        }
        val grownFrom = before.memoryBytes
        val grownTo = after.memoryBytes
        if (grownFrom != null && grownTo != null) {
            measurements += Measurement(
                "memoryGrowthMb", (grownTo - grownFrom) / BYTES_PER_MB, "MB",
                Budget.atMost(budgets.sustainedMemoryMb))
        }
        val sustained = CheckResult.ran(
            SUSTAINED, measurements, problems,
            testPatternNeeds("a sensor's frames and a real encoder's load over time"))

        val audio = info?.audio
        val read = info
        val avSync = when {
            noSound != null -> CheckResult.skipped(AV_SYNC, noSound, "a recording with sound")
            video == null || read == null -> CheckResult.skipped(
                AV_SYNC, "the sustained recording left no video to compare", "a recording with sound")
            audio == null -> CheckResult.ran(AV_SYNC, emptyList(), listOf("the recording has no sound track"), null)
            else -> {
                val v = presentation(read, video)
                val a = presentation(read, audio)
                CheckResult.ran(
                    AV_SYNC,
                    listOf(
                        Measurement(
                            "startSkewMillis", abs(a.first - v.first) * 1_000.0, "ms",
                            Budget.atMost(budgets.avStartSkewMillis)),
                        Measurement(
                            "endSkewMillis", abs(a.second - v.second) * 1_000.0, "ms",
                            Budget.atMost(budgets.avEndSkewMillis)),
                    ),
                    emptyList(),
                    testPatternNeeds("sound and frames from a real microphone and sensor"),
                    listOf(
                        "Compared as the file presents them: where each track starts and ends on " +
                            "the movie's timeline, after its edit list. Sound that starts late is " +
                            "missing from the first moments; an offset within the tracks needs a " +
                            "clap and a flash recorded together to show",
                        startOrder(a.first - v.first)),
                )
            }
        }
        val thermals = if (thermalBefore == null) {
            CheckResult.skipped(THERMALS, host.noThermal, null)
        } else {
            CheckResult.ran(
                THERMALS, emptyList(), emptyList(), null,
                listOf("Before the ${config.sustained} recording: $thermalBefore", "After it: $thermalAfter"))
        }
        return listOf(sustained, avSync, thermals)
    }

    /** Which track starts first, [soundAfterVideo] seconds apart, as the report says it. */
    private fun startOrder(soundAfterVideo: Double): String {
        val millis = format(abs(soundAfterVideo) * 1_000.0)
        return when {
            soundAfterVideo > 0 -> "The sound starts $millis ms after the video"
            soundAfterVideo < 0 -> "The video starts $millis ms after the sound"
            else -> "The sound and the video start together"
        }
    }

    /**
     * Where [track] starts and ends on [info]'s timeline, in seconds: after the gaps its edit
     * list opens with, for as long as its edits show, or its whole length without any.
     */
    private fun presentation(info: Mp4Info, track: Mp4Info.Track): Pair<Double, Double> {
        val length = track.durationUs / MICROS
        val scale = info.timescale.toDouble()
        if (scale <= 0) return 0.0 to length
        val start = track.edits.takeWhile { it.mediaTime < 0 }.sumOf { it.duration } / scale
        val shown = track.edits.filter { it.mediaTime >= 0 }.sumOf { it.duration } / scale
        return start to start + (if (shown > 0) shown else length)
    }

    /** What [recordingAnalysis] measured, held to its budgets. */
    private fun recordingAnalysisMeasurements(
        alone: RecordingWindow,
        rounds: List<AnalysisRound>,
        memory: List<Long>,
    ): List<Measurement> {
        val during = rounds.map { it.during }
        val after = rounds.map { it.after }
        val measurements = mutableListOf(
            Measurement("rounds", rounds.size.toDouble(), "rounds"),
            Measurement("analyzedFrames", during.sumOf { it.analyzed }.toDouble(), "frames"),
            Measurement("recordingBytesPerSecond", alone.bytesPerSecond, "B/s"),
        )
        during.minOfOrNull { it.bytesPerSecond }?.let {
            measurements += Measurement("recordingBytesPerSecondWhileAnalyzingLeast", it, "B/s")
        }
        after.minOfOrNull { it.bytesPerSecond }?.let {
            measurements += Measurement("recordingBytesPerSecondAfterAnalysisLeast", it, "B/s")
        }
        if (alone.fps != null && alone.fps > 0) {
            measurements += Measurement("previewFpsRecording", alone.fps, "fps")
            for ((name, windows) in listOf("WhileAnalyzing" to during, "AfterAnalysis" to after)) {
                val fps = windows.mapNotNull { it.fps }
                if (fps.size != windows.size || fps.isEmpty()) continue
                measurements += Measurement("previewFps${name}Least", fps.min(), "fps")
                measurements += Measurement(
                    "framesShown$name", fps.min() * PERCENT / alone.fps, "%",
                    Budget.atLeast(budgets.framesShownWhileAnalyzing * PERCENT))
            }
        }
        during.mapNotNull { it.shortestGap }.minOrNull()?.let {
            // The newest frame after a stall was taken about a stall after the last; a frame
            // queued behind the last follows it by a frame interval.
            measurements += Measurement(
                "analyzerGapMillisShortest", it.millis, "ms",
                Budget.atLeast(config.slowAnalyzer.millis / 2))
        }
        // From the second round: the first loads what an analysis and a recording load once.
        if (memory.size >= 3) {
            val perRound = (memory.last() - memory[1]).toDouble() / (memory.size - 2) / BYTES_PER_MB
            measurements += Measurement(
                "memoryGrowthPerAnalysis", perRound, "MB", Budget.atMost(budgets.memoryPerAnalysisMb))
        }
        return measurements
    }

    /**
     * Measures [recording] for [QualificationConfig.measure]: the preview's frames, where the host
     * counts them, the recording's bytes, and what [analysis] got meanwhile, where one runs.
     */
    private suspend fun measureRecording(recording: Recording, analysis: SlowAnalysis?): RecordingWindow {
        val count = host.countFrames(clock)
        val bytesBefore = recording.progress.value.bytesWritten
        val analyzedBefore = analysis?.frames ?: 0
        val mark = clock.markNow()
        delay(config.measure)
        val seconds = mark.elapsedNow().toDouble(DurationUnit.SECONDS)
        val frames = count?.frames
        count?.stop()
        val bytes = recording.progress.value.bytesWritten - bytesBefore
        return RecordingWindow(
            fps = frames?.let { it / seconds },
            bytes = bytes,
            bytesPerSecond = bytes / seconds,
            analyzed = (analysis?.frames ?: 0) - analyzedBefore,
            shortestGap = analysis?.shortestGap,
        )
    }

    /**
     * Why a CPU reading of [cores] can't be trusted, where something says so: a counter that went
     * backwards, more than the processors hold, or well under the [work] the host timed itself, in
     * cores, as a counter charged by sampling rather than by the time each thread runs reads.
     */
    private fun cpuDoubt(cores: Double, work: Double?): String? = when {
        cores < 0 -> "the CPU counter went backwards, as one that resets or wraps does"
        cores > host.processors ->
            "it's more than the machine's ${host.processors} processors can give, as a counter of " +
                "another process, or in the wrong unit, reads"
        work != null && cores < work * TIMED_WORK_SHARE ->
            "it's under half the ${format(work)} cores the process was timed spending on frames " +
                "alone, as a counter charged by sampling reads"
        else -> null
    }

    /** Opens [camera], timing the answer and, where the host counts frames, the first frame. */
    private suspend fun timedOpen(camera: CameraId): Opened {
        val count = host.countFrames(clock)
        val mark = clock.markNow()
        val state = withTimeoutOrNull(config.timeout) { session.open(camera) }
        val answer = mark.elapsedNow()
        val first = if (state is CameraSessionState.Open && count != null) awaitFirstFrame(count) else null
        count?.stop()
        return Opened(state, answer, first?.let { it - mark }, counting = count != null)
    }

    /** When [count]'s first frame came, waiting for it as long as the platform has to answer. */
    private suspend fun awaitFirstFrame(count: FrameCount): ComparableTimeMark? =
        withTimeoutOrNull(config.timeout) {
            while (count.first == null) delay(POLL)
            count.first
        }

    /** Closes the session and returns how long it took to finish, or null if it didn't. */
    private suspend fun closeAndWait(): Duration? {
        val mark = clock.markNow()
        session.close()
        return withTimeoutOrNull(config.timeout) {
            session.state.first { it == CameraSessionState.Closed }
            mark.elapsedNow()
        }
    }

    /** The median and worst of [durations], the worst held to [budgetMillis]. */
    private fun latencies(name: String, durations: List<Duration>, budgetMillis: Double): List<Measurement> {
        if (durations.isEmpty()) return emptyList()
        val sorted = durations.map { it.millis }.sorted()
        return listOf(
            Measurement("${name}MillisMedian", sorted[sorted.size / 2], "ms"),
            Measurement("${name}MillisWorst", sorted.last(), "ms", Budget.atMost(budgetMillis)),
        )
    }

    /** [what], where the frames come from a test pattern: what only a camera can show. */
    private fun testPatternNeeds(what: String): String? =
        if (host.source == QualificationSource.TEST_PATTERN) what else null

    /** An open's answer and how long it and its first frame took. */
    private class Opened(
        /** What the open answered, or null if it didn't within the timeout. */
        val state: CameraSessionState?,
        /** How long the answer took. */
        val answer: Duration,
        /** How long after the open started the first frame came, where it was counted and came. */
        val firstFrame: Duration?,
        /** Whether the host counted frames. */
        val counting: Boolean,
    ) {
        /** What went wrong with the open in [step] of [camera], if anything. */
        fun problems(step: String, camera: CameraId): List<String> = when {
            state == null -> listOf("$step: the open of ${camera.value} didn't answer")
            state !is CameraSessionState.Open -> listOf("$step: the open of ${camera.value} ended $state")
            state.camera.id != camera -> listOf("$step: ${state.camera.id.value} opened, not ${camera.value}")
            counting && firstFrame == null -> listOf("$step: ${camera.value} opened but showed no frame")
            else -> emptyList()
        }
    }

    /** What the open and close cycles found. */
    private class Cycles(
        /** The check's result. */
        val result: CheckResult,
        /** How much memory grew with each cycle after the first, in megabytes, where known. */
        val memoryPerCycleMb: Double?,
    )

    /** What the frame-rate check found, and the process's cost around its measurement. */
    private class Preview(
        /** The check's result. */
        val result: CheckResult,
        /** The cost when the measurement began, or null where the camera didn't open. */
        val before: ResourceSample?,
        /** The cost when it ended. */
        val after: ResourceSample?,
        /** How long it lasted. */
        val elapsed: Duration?,
    )

    /** What the preview, the recording and an analysis did over one measured window. */
    private class RecordingWindow(
        /** The preview's frame rate, or null where the host can't count its frames. */
        val fps: Double?,
        /** The bytes the recording wrote. */
        val bytes: Long,
        /** The bytes the recording wrote a second. */
        val bytesPerSecond: Double,
        /** The frames the analyzer got. */
        val analyzed: Int,
        /** The shortest time between two frames the analyzer got, bar its first two, or null. */
        val shortestGap: Duration?,
    )

    /** What one round of [recordingAnalysis] measured. */
    private class AnalysisRound(
        /** While the analyzer read the frames. */
        val during: RecordingWindow,
        /** Once its analysis was cancelled, with the recording running on. */
        val after: RecordingWindow,
    )

    /**
     * What a slow analyzer has got so far. The platform calls it on a thread of its own, one
     * call at a time, and the suite reads it from another.
     */
    @OptIn(ExperimentalAtomicApi::class)
    private class SlowAnalysis {
        /** How many frames it has got. */
        private val count = AtomicInt(0)

        /** The timestamp of the last frame it got, in nanoseconds. */
        private val last = AtomicLong(0)

        /** The shortest time between two frames it got, bar its first two, in nanoseconds. */
        private val shortest = AtomicLong(Long.MAX_VALUE)

        /** How many frames it has got. */
        val frames: Int
            get() = count.load()

        /** The shortest time between two frames it got, bar its first two, or null before there's one. */
        val shortestGap: Duration?
            get() = shortest.load().takeIf { it != Long.MAX_VALUE }?.nanoseconds

        /** Notes a frame taken at [timestampNanos]. */
        fun onFrame(timestampNanos: Long) {
            val frames = count.addAndFetch(1)
            val before = last.exchange(timestampNanos)
            // The frame after the first may have been waiting when the analysis began.
            if (frames > 2) shortest.store(min(shortest.load(), timestampNanos - before))
        }
    }

    private companion object {
        /** The check that records while frames are analyzed. */
        const val RECORDING_ANALYSIS = "recording-analysis"

        /** The checks that need a camera the app may open. */
        val CAMERA_CHECKS = listOf(
            "open-close", "switching", "interruption", "frame-rate", "resources", RECORDING_ANALYSIS,
            CAPTURE, SUSTAINED, AV_SYNC, THERMALS)

        /** The check that times pictures. */
        const val CAPTURE = "capture"

        /** The check that records for a while. */
        const val SUSTAINED = "sustained-recording"

        /** The check that compares a recording's sound and video. */
        const val AV_SYNC = "av-sync"

        /** The check that reads the device's thermal state around the sustained recording. */
        const val THERMALS = "thermals"

        /** The longest side of the frames analyzed, as a detector asks for. */
        const val ANALYSIS_SIZE = 640

        /** The least share of its own timed work a believable CPU reading shows. */
        const val TIMED_WORK_SHARE = 0.5

        /** A share's scale as a percentage. */
        const val PERCENT = 100.0

        /** What a check skipped for want of a camera needs. */
        const val NEEDS_CAMERA = "a camera the app may open"

        /** The ID the absent-camera check opens, which no platform names a camera. */
        const val ABSENT_CAMERA = "qualification-absent-camera"

        /** The preview rate a format's frame rate is held to, at most. */
        const val PREVIEW_RATE = 30.0

        /** How often a wait looks again. */
        val POLL = 5.milliseconds

        /** Bytes in a megabyte. */
        const val BYTES_PER_MB = 1024.0 * 1024.0

        /** Microseconds in a second. */
        const val MICROS = 1_000_000.0
    }
}

/** This duration in milliseconds, with a fraction. */
private val Duration.millis: Double
    get() = toDouble(DurationUnit.MILLISECONDS)
