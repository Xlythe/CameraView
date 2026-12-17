package com.xlythe.camera.compose

import kotlin.time.ComparableTimeMark
import kotlin.time.Duration
import kotlin.time.TimeSource

/**
 * What [QualificationSuite] needs from the machine it qualifies: a session on the platform's own
 * provider, and the platform's ways to count preview frames, interrupt the camera and read what
 * the process costs. Each platform's test runner implements it; whatever the platform can't do,
 * it says why, and the suite skips that part.
 */
internal interface QualificationHost {
    /** The platform, as the report names it: android, ios or desktop. */
    val platform: String

    /** What the report says about the machine, such as its model, OS and camera backend. */
    val machine: Map<String, String>

    /** The processors the process may run on, the most CPU time a second can hold. */
    val processors: Int

    /** What the frames come from. */
    val source: QualificationSource

    /** The session the suite drives, on the platform's own provider. */
    val session: CameraSession

    /**
     * Starts counting the frames that reach the open camera's preview, stamped on [clock], or
     * returns null where the platform can't count them; [noFrameCount] says why.
     */
    fun countFrames(clock: TimeSource.WithComparableMarks): FrameCount?

    /** Why [countFrames] returns null, where it does. */
    val noFrameCount: String

    /**
     * How this machine interrupts an open camera as the system does, or null where it can't;
     * [noInterruption] says why.
     */
    val interruption: InterruptionDriver?

    /** Why [interruption] is null, where it is. */
    val noInterruption: String

    /** What the process has cost so far, as far as the platform can tell. */
    fun resources(): ResourceSample

    /**
     * Asks the runtime to collect its garbage, where it has a collector, so a memory sample
     * counts what's still held rather than what's waiting to be freed.
     */
    fun collectGarbage()

    /** What [ResourceSample.memoryBytes] measures, such as the resident set size. */
    val memoryMeasure: String

    /**
     * Holds the calling thread for [duration], as an analyzer's slow work does. The thread is
     * whichever one the platform hands frames to analysis on.
     */
    fun stall(duration: Duration)

    /**
     * Has the open camera record without the sound the platform plays at a recording's start and
     * end, where it plays one, since a qualification run may share its device with others.
     */
    fun silence()

    /** What else the report should say about this run, such as what its numbers leave out. */
    val notes: List<String>

    /**
     * The device's thermal state now, as the platform words it, or null where it tells an app
     * nothing of its temperature.
     */
    fun thermal(): String? = null

    /** Why [thermal] reads nothing here. */
    val noThermal: String
        get() = "the platform tells an app nothing of the device's temperature"
}

/** What a qualification run's frames come from. */
internal enum class QualificationSource(
    /** The name the report gives it. */
    val reportName: String,
) {
    /** The machine's own cameras. */
    CAMERA("camera"),

    /** A test pattern streamed through the platform's real pipeline in a camera's place. */
    TEST_PATTERN("test-pattern"),
}

/** Frames counted as they reach the preview, from when counting started. */
internal interface FrameCount {
    /** How many have come so far. */
    val frames: Long

    /** When the first came, or null before it has. */
    val first: ComparableTimeMark?

    /**
     * How many frames the source made over the span of those counted, by the source's own
     * timestamps, or null where the platform doesn't show them. More than [frames] where frames
     * were lost on their way to the screen.
     */
    val made: Long?
        get() = null

    /** The source's frame rate, by its own timestamps, or null where the platform doesn't show them. */
    val sourceFps: Double?
        get() = null

    /** Stops counting. */
    fun stop()
}

/** Interrupts an open camera the way the system does on this platform, and ends it. */
internal interface InterruptionDriver {
    /** The reason the session should report. */
    val expected: InterruptionReason

    /** Interrupts the open camera, returning once the platform has been told to. */
    suspend fun interrupt()

    /** Ends the interruption, returning once the platform has been told to. */
    suspend fun end()
}

/** What the process has cost so far. Null where the platform can't tell. */
internal class ResourceSample(
    /** CPU time the process has used, in nanoseconds, across all its threads. */
    val cpuNanos: Long?,
    /** The process's memory now, in bytes, as [QualificationHost.memoryMeasure] says. */
    val memoryBytes: Long?,
    /**
     * Time the process has spent on work the host times itself, such as copying frames, in
     * nanoseconds: CPU time can't believably fall far below it.
     */
    val workNanos: Long? = null,
)
