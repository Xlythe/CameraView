package com.xlythe.camera.compose

import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.math.min
import kotlin.time.ComparableTimeMark
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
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
)

/**
 * Qualifies the multiplatform session on the machine [host] runs on: discovery, an absent
 * camera, open and close cycles, switching, interruptions, the preview's frame rate and first-frame
 * latency, and what the process costs. Every platform runs the same checks through its own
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

    private companion object {
        /** The checks that need a camera the app may open. */
        val CAMERA_CHECKS = listOf("open-close", "switching", "interruption", "frame-rate", "resources")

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
    }
}

/** This duration in milliseconds, with a fraction. */
private val Duration.millis: Double
    get() = toDouble(DurationUnit.MILLISECONDS)
