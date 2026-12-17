package com.xlythe.camera.compose

/** How the camera steadies its frames, as [CameraSession.setStabilization] picks. */
public enum class Stabilization {
    /** Nothing is steadied, the lens included. */
    OFF,

    /**
     * Recordings are steadied. The preview may shake more than they do, as the camera steadies
     * them with frames it hasn't shown yet.
     */
    STANDARD,

    /**
     * The preview is steadied, and with it everything the camera outputs, so a recording shows
     * what the viewfinder did.
     */
    PREVIEW,

    /** The lens moves to steady the frames, rather than the image being cropped, which narrows nothing. */
    OPTICAL,
}

/** The range of brightness and colour recordings hold, as [CameraSession.setDynamicRange] picks. */
public enum class DynamicRange {
    /** Standard dynamic range, in 8 bits, which every screen shows. */
    SDR,

    /**
     * High dynamic range in HLG, 10 bits in BT.2020's colours, which an HDR screen shows brighter
     * than SDR and any other screen shows as SDR. Recorded in HEVC.
     */
    HDR,

    /**
     * A flat log recording in 10 bits for grading, in Apple Log's curve and BT.2020's colours,
     * which grading tools read as Apple Log. The preview shows it graded, as it will look.
     */
    LOG,
}

/** What the session passes a recording of how it's recorded, from [CameraControls]. */
internal data class VideoMode(
    /** The steady rate it's recorded at, or null for the camera's own. */
    val frameRate: Int? = null,
    /** The rate it's recorded at to play back slowed, or null to play back as it happened. */
    val slowMotionFrameRate: Int? = null,
    /** The dynamic range it's recorded in. */
    val dynamicRange: DynamicRange = DynamicRange.SDR,
) {
    /** How many times slower than it happened the recording plays: 1 where it isn't slowed. */
    val slowdown: Double
        get() = slowMotionFrameRate?.let { it.toDouble() / SLOW_MOTION_PLAYBACK_RATE } ?: 1.0
}

/** The frame rate a slow-motion recording plays back at, on every platform, as Android's does. */
internal const val SLOW_MOTION_PLAYBACK_RATE = 30

/** The rates above which a camera's frames are recorded in slow motion rather than steadily. */
internal const val MAX_STEADY_FRAME_RATE = 60

/** The steady rates recordings are offered at, where a camera's formats run them. */
internal val STEADY_FRAME_RATES = listOf(24, 25, 30, 48, 50, 60)

/** The slow-motion rates recordings are offered at, where a camera's formats run them. */
internal val SLOW_MOTION_FRAME_RATES = listOf(120, 240)

/** Every stabilization, none implemented. */
internal val NO_STABILIZATION: Map<Stabilization, Capability<Unit>> =
    Stabilization.entries.associateWith { Capability.NotImplemented }

/** Every dynamic range, none implemented. */
internal val NO_DYNAMIC_RANGES: Map<DynamicRange, Capability<Unit>> =
    DynamicRange.entries.associateWith { Capability.NotImplemented }

/**
 * The steady rates and slow-motion rates of [STEADY_FRAME_RATES] and [SLOW_MOTION_FRAME_RATES]
 * that [ranges], a format's frame rate ranges, run, and where the recorder [dropsFrames] to hold
 * a faster stream to a rate, every slower one too. A slow-motion rate a camera's other formats
 * run, as [elsewhere] lists them, is unavailable for [UnavailableReason.Combination], since opening
 * one of them allows it.
 */
internal fun frameRateCapabilities(
    ranges: List<ClosedFloatingPointRange<Float>>,
    elsewhere: List<ClosedFloatingPointRange<Float>> = emptyList(),
    dropsFrames: Boolean = false,
): Pair<Capability<List<Int>>, Capability<List<Int>>> {
    fun runs(rate: Int, among: List<ClosedFloatingPointRange<Float>>) = among.any {
        rate.toFloat() in it || kotlin.math.abs(it.endInclusive - rate) < RATE_SLACK ||
            (dropsFrames && rate < it.endInclusive)
    }
    val steady = STEADY_FRAME_RATES.filter { runs(it, ranges) }
    val slow = SLOW_MOTION_FRAME_RATES.filter { runs(it, ranges) }
    return Pair(
        if (steady.isEmpty()) Capability.Unsupported else Capability.Supported(steady),
        when {
            slow.isNotEmpty() -> Capability.Supported(slow)
            SLOW_MOTION_FRAME_RATES.any { runs(it, elsewhere) } ->
                Capability.Unavailable(UnavailableReason.Combination)
            else -> Capability.Unsupported
        },
    )
}

/** How far a format's rate may be from a rate offered and still count as it, as 29.97 is 30. */
private const val RATE_SLACK = 0.1f
