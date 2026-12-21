package com.xlythe.camera.compose.web

import androidx.compose.ui.geometry.Offset
import com.xlythe.camera.compose.CameraCapabilities
import com.xlythe.camera.compose.CameraControl
import com.xlythe.camera.compose.CameraLens
import com.xlythe.camera.compose.Capability
import com.xlythe.camera.compose.ControlException
import com.xlythe.camera.compose.ControlFailure
import com.xlythe.camera.compose.FocusDistances
import com.xlythe.camera.compose.ManualExposure
import com.xlythe.camera.compose.SupportedRange
import kotlinx.coroutines.await
import kotlin.math.roundToLong

/** A range a track's control takes, as its capabilities give it. */
internal class ControlRange(
    /** The lowest value. */
    val min: Double,
    /** The highest value. */
    val max: Double,
    /** The step between values, or 0 where any value between is taken. */
    val step: Double,
) {
    /** The value of the range nearest [value], on its steps. */
    fun fit(value: Double): Double {
        val within = value.coerceIn(min, max)
        if (step <= 0.0) return within
        return (min + ((within - min) / step).roundToLong() * step).coerceIn(min, max)
    }
}

/**
 * What a camera's track lets a page set, through the Image Capture constraints: each range null
 * and each mode list empty where the track hasn't it. Ranges are on the constraints' own scales:
 * a zoom in the camera's units, an exposure time in 100 µs, a focus distance in metres.
 */
internal class WebControls(
    /** The zoom. */
    val zoom: ControlRange? = null,
    /** The exposure compensation, in EV. */
    val compensation: ControlRange? = null,
    /** The ISO. */
    val iso: ControlRange? = null,
    /** The exposure time, in 100 µs. */
    val exposureTime: ControlRange? = null,
    /** The focus distance, in metres. */
    val focusDistance: ControlRange? = null,
    /** The white balance's colour temperature, in kelvin. */
    val colorTemperature: ControlRange? = null,
    /** Whether the camera lights a torch. */
    val torch: Boolean = false,
    /** The focus modes: manual, single-shot or continuous. */
    val focusModes: Set<String> = emptySet(),
    /** The exposure modes. */
    val exposureModes: Set<String> = emptySet(),
    /** The white balance modes. */
    val whiteBalanceModes: Set<String> = emptySet(),
    /** Whether the browser takes points of interest, where focus and metering then happen. */
    val points: Boolean = false,
) {
    /** The zoom, where it starts above 0, so each value is a ratio over the widest. */
    val zoomRatios: ControlRange? get() = zoom?.takeIf { it.min > 0.0 && it.max > it.min }

    /** Whether the camera focuses at a point. */
    val focusesAtPoints: Boolean get() = points && (SINGLE_SHOT in focusModes || CONTINUOUS in focusModes)

    /** Whether the camera meters at a point. */
    val metersAtPoints: Boolean get() = points && (SINGLE_SHOT in exposureModes || CONTINUOUS in exposureModes)

    /** Whether the focus can be held and let go again. */
    val holdsFocus: Boolean get() = CONTINUOUS in focusModes && (MANUAL in focusModes || SINGLE_SHOT in focusModes)

    /** Whether the exposure can be held and let go again. */
    val holdsExposure: Boolean get() =
        CONTINUOUS in exposureModes && (SINGLE_SHOT in exposureModes || (MANUAL in exposureModes && exposureTime != null))

    /** Whether the exposure can be set by hand, by its time at least. */
    val exposesByHand: Boolean get() = MANUAL in exposureModes && exposureTime != null

    /**
     * [capabilities] with what these controls set: supported where the track has them, and
     * unsupported where it hasn't, as a browser offers nothing else.
     */
    fun applyTo(capabilities: CameraCapabilities): CameraCapabilities = capabilities.copy(
        // A zoom is the focal length over the widest, as UVC's is.
        zoomRatio = zoomRatios?.let {
            Capability.Supported(SupportedRange(1f..(it.max / it.min).toFloat(), (it.step / it.min).toFloat()))
        } ?: Capability.Unsupported,
        exposureCompensation = compensation?.takeIf { it.max > it.min }?.let {
            Capability.Supported(SupportedRange(it.min.toFloat()..it.max.toFloat(), it.step.toFloat()))
        } ?: Capability.Unsupported,
        focusPoint = supportedIf(focusesAtPoints),
        meteringPoint = supportedIf(metersAtPoints),
        focusLock = supportedIf(holdsFocus),
        exposureLock = supportedIf(holdsExposure),
        torch = supportedIf(torch),
        iso = iso?.takeIf { exposesByHand && it.max > it.min }?.let {
            Capability.Supported(SupportedRange(it.min.toFloat()..it.max.toFloat(), it.step.toFloat()))
        } ?: Capability.Unsupported,
        exposureTime = exposureTime?.takeIf { exposesByHand && it.max > it.min }?.let {
            Capability.Supported(
                SupportedRange(
                    (it.min * SECONDS_PER_UNIT).toFloat()..(it.max * SECONDS_PER_UNIT).toFloat(),
                    (it.step * SECONDS_PER_UNIT).toFloat()))
        } ?: Capability.Unsupported,
        focusDistance = focusDistance?.takeIf { MANUAL in focusModes && it.max > it.min && it.min > 0.0 }?.let {
            // Metres, turned to diopters: the farthest the lens reaches is the lowest.
            val far = if (it.max.isFinite()) 1.0 / it.max else 0.0
            Capability.Supported(FocusDistances(SupportedRange(far.toFloat()..(1.0 / it.min).toFloat(), 0f), calibrated = true))
        } ?: Capability.Unsupported,
        colorTemperature = colorTemperature?.takeIf { MANUAL in whiteBalanceModes && it.max > it.min }?.let {
            Capability.Supported(SupportedRange(it.min.toFloat()..it.max.toFloat(), it.step.toFloat()))
        } ?: Capability.Unsupported,
    )

    companion object {
        /** The mode that holds a value set by hand. */
        const val MANUAL = "manual"

        /** The mode that adjusts once and then holds. */
        const val SINGLE_SHOT = "single-shot"

        /** The mode that follows the scene. */
        const val CONTINUOUS = "continuous"

        /** Seconds in the exposure time's unit, 100 µs. */
        const val SECONDS_PER_UNIT = 1e-4

        /** What [track]'s capabilities say it lets a page set. */
        fun of(track: TrackJs): WebControls {
            val js = controlsOf(track)
            fun range(min: Double, max: Double, step: Double) =
                if (min.isNaN() || max.isNaN()) null else ControlRange(min, max, if (step.isNaN()) 0.0 else step)
            fun modes(list: String) = list.split(',').filter { it.isNotEmpty() }.toSet()
            return WebControls(
                zoom = range(js.zoomMin, js.zoomMax, js.zoomStep),
                compensation = range(js.evMin, js.evMax, js.evStep),
                iso = range(js.isoMin, js.isoMax, js.isoStep),
                exposureTime = range(js.timeMin, js.timeMax, js.timeStep),
                focusDistance = range(js.focusMin, js.focusMax, js.focusStep),
                colorTemperature = range(js.kelvinMin, js.kelvinMax, js.kelvinStep),
                torch = js.torch,
                focusModes = modes(js.focusModes),
                exposureModes = modes(js.exposureModes),
                whiteBalanceModes = modes(js.whiteBalanceModes),
                points = js.points,
            )
        }

        /** Supported where [supported], else unsupported. */
        private fun supportedIf(supported: Boolean): Capability<Unit> =
            if (supported) Capability.Supported(Unit) else Capability.Unsupported
    }
}

/**
 * A browser camera's controls, set through its track's constraints as far as [controls] say it
 * takes them. A browser reports no focus converging, so [focusAt] says false once it has asked.
 */
internal class WebCameraControl(
    /** The camera's video track. */
    private val track: TrackJs,
    /** What the track lets a page set. */
    private val controls: WebControls,
    /** Whether the camera is still open. */
    private val isOpen: () -> Boolean,
) : CameraControl {
    /** Whether the focus is held, which a point to focus at holds again after. */
    private var focusHeld = false

    /** Turns motion photos on and off in the camera's captures, once they're made. */
    var motionPhotos: ((Boolean) -> Unit)? = null

    /** Whether the exposure is held, by hand or as the camera metered it. */
    private var exposureHeld = false

    override suspend fun setZoomRatio(ratio: Float): Float {
        val zoom = controls.zoomRatios ?: unsupported()
        constrain("zoom" to zoom.fit(ratio * zoom.min))
        return (setting("zoom") ?: zoom.fit(ratio * zoom.min)).div(zoom.min).toFloat()
    }

    override suspend fun setExposureCompensation(ev: Float) {
        val range = controls.compensation ?: unsupported()
        constrain("exposureCompensation" to range.fit(ev.toDouble()))
    }

    override suspend fun focusAt(framePoint: Offset): Boolean {
        if (!controls.focusesAtPoints && !controls.metersAtPoints) unsupported()
        val point = """[{"x":${framePoint.x.coerceIn(0f, 1f).toDouble()},"y":${framePoint.y.coerceIn(0f, 1f).toDouble()}}]"""
        val constraints = mutableListOf<Pair<String, Any>>("pointsOfInterest" to RawJson(point))
        if (controls.focusesAtPoints) constraints += "focusMode" to focusMode(held = focusHeld)
        if (controls.metersAtPoints) constraints += "exposureMode" to exposureMode(held = exposureHeld)
        constrain(*constraints.toTypedArray())
        return false
    }

    override suspend fun setTorchEnabled(enabled: Boolean) {
        if (!controls.torch) unsupported()
        constrain("torch" to enabled)
    }

    override suspend fun setFocusLocked(locked: Boolean) {
        if (!controls.holdsFocus) unsupported()
        val distance = setting("focusDistance")
        if (locked && WebControls.MANUAL in controls.focusModes && distance != null) {
            // Held where the lens is now.
            constrain("focusMode" to WebControls.MANUAL, "focusDistance" to distance)
        } else {
            constrain("focusMode" to focusMode(held = locked))
        }
        focusHeld = locked
    }

    override suspend fun setExposureLocked(locked: Boolean) {
        if (!controls.holdsExposure) unsupported()
        val time = setting("exposureTime")
        if (locked && controls.exposesByHand && time != null) {
            // Held at what the camera metered last.
            val held = mutableListOf<Pair<String, Any>>("exposureMode" to WebControls.MANUAL, "exposureTime" to time)
            setting("iso")?.takeIf { controls.iso != null }?.let { held += "iso" to it }
            constrain(*held.toTypedArray())
        } else {
            constrain("exposureMode" to exposureMode(held = locked))
        }
        exposureHeld = locked
    }

    // A browser opens each camera as one lens.
    override suspend fun setLens(lens: CameraLens?) = unsupported()

    override suspend fun setMotionPhoto(enabled: Boolean) {
        val motion = motionPhotos ?: if (enabled) unsupported() else return
        motion(enabled)
    }

    override suspend fun setManualExposure(iso: Float?, exposureTime: Float?): ManualExposure {
        if (!controls.exposesByHand || (iso != null && controls.iso == null)) unsupported()
        val times = controls.exposureTime ?: unsupported()
        if (iso == null && exposureTime == null) {
            constrain("exposureMode" to exposureMode(held = exposureHeld))
            return ManualExposure(null, null)
        }
        // With one left to the camera, it's worked out once to keep the exposure metered last:
        // the light a frame gathers goes with its ISO times its time.
        val nowIso = setting("iso")
        val nowTime = setting("exposureTime")?.times(WebControls.SECONDS_PER_UNIT)
        val takenIso = iso?.toDouble()?.let { controls.iso?.fit(it) }
            ?: if (nowIso != null && nowTime != null && exposureTime != null) {
                controls.iso?.fit(nowIso * nowTime / exposureTime)
            } else {
                null
            }
        val seconds = exposureTime?.toDouble()
            ?: if (nowIso != null && nowTime != null && takenIso != null) nowIso * nowTime / takenIso else nowTime
        val takenTime = seconds?.let { times.fit(it / WebControls.SECONDS_PER_UNIT) }
        val set = mutableListOf<Pair<String, Any>>("exposureMode" to WebControls.MANUAL)
        takenTime?.let { set += "exposureTime" to it }
        takenIso?.let { set += "iso" to it }
        constrain(*set.toTypedArray())
        return ManualExposure(
            takenIso?.toFloat(),
            (setting("exposureTime") ?: takenTime)?.times(WebControls.SECONDS_PER_UNIT)?.toFloat(),
        )
    }

    override suspend fun setFocusDistance(distance: Float?): Float? {
        val range = controls.focusDistance?.takeIf { WebControls.MANUAL in controls.focusModes } ?: unsupported()
        if (distance == null) {
            constrain("focusMode" to focusMode(held = focusHeld))
            return null
        }
        // Diopters to metres; 0, the farthest, is as far as the lens goes.
        val metres = range.fit(if (distance <= 0f) range.max else 1.0 / distance)
        constrain("focusMode" to WebControls.MANUAL, "focusDistance" to metres)
        return (1.0 / (setting("focusDistance") ?: metres)).let { if (it.isFinite()) it.toFloat() else 0f }
    }

    override suspend fun setColorTemperature(kelvin: Float?): Float? {
        val range = controls.colorTemperature?.takeIf { WebControls.MANUAL in controls.whiteBalanceModes }
            ?: unsupported()
        if (kelvin == null) {
            constrain("whiteBalanceMode" to WebControls.CONTINUOUS)
            return null
        }
        val value = range.fit(kelvin.toDouble())
        constrain("whiteBalanceMode" to WebControls.MANUAL, "colorTemperature" to value)
        return (setting("colorTemperature") ?: value).toFloat()
    }

    /** The focus mode that holds the focus where [held], else follows the scene. */
    private fun focusMode(held: Boolean): String = when {
        !held && WebControls.CONTINUOUS in controls.focusModes -> WebControls.CONTINUOUS
        WebControls.SINGLE_SHOT in controls.focusModes -> WebControls.SINGLE_SHOT
        else -> controls.focusModes.firstOrNull() ?: WebControls.CONTINUOUS
    }

    /** The exposure mode that holds the exposure where [held], else follows the scene. */
    private fun exposureMode(held: Boolean): String = when {
        !held && WebControls.CONTINUOUS in controls.exposureModes -> WebControls.CONTINUOUS
        WebControls.SINGLE_SHOT in controls.exposureModes -> WebControls.SINGLE_SHOT
        else -> controls.exposureModes.firstOrNull() ?: WebControls.CONTINUOUS
    }

    /** [name]'s value in the track's settings now, or null where it hasn't one. */
    private fun setting(name: String): Double? = settingOf(track, name).takeUnless { it.isNaN() }

    /**
     * Asks the track for [constraints] together.
     *
     * @throws ControlException as the camera closed, or as unsupported where the browser refuses.
     */
    private suspend fun constrain(vararg constraints: Pair<String, Any>) {
        if (!isOpen()) throw ControlException(ControlFailure.CameraClosed)
        val json = constraints.joinToString(",", "{", "}") { (name, value) ->
            "\"$name\":" + when (value) {
                is String -> "\"$value\""
                is RawJson -> value.json
                else -> value.toString()
            }
        }
        val error = applyConstraints(track, json).await<JsString>().toString()
        if (!isOpen()) throw ControlException(ControlFailure.CameraClosed)
        if (error.isNotEmpty()) throw ControlException(ControlFailure.Unsupported)
    }

    /** JSON written as it is into a constraint. */
    private class RawJson(
        /** The JSON. */
        val json: String,
    )

    private companion object {
        /** Fails as the camera can't, which its capabilities say too. */
        fun unsupported(): Nothing = throw ControlException(ControlFailure.Unsupported)
    }
}
