package com.xlythe.sample.camera

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.CenterFocusWeak
import androidx.compose.material.icons.filled.Exposure
import androidx.compose.material.icons.filled.Iso
import androidx.compose.material.icons.filled.ShutterSpeed
import androidx.compose.material.icons.filled.WbAuto
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Slider
import androidx.compose.material3.SliderDefaults
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import com.xlythe.compose.camera.CameraSettings
import com.xlythe.compose.camera.CameraState
import com.xlythe.compose.camera.WhiteBalance
import com.xlythe.view.camera.CameraReadings
import com.xlythe.view.camera.CameraView
import java.util.Locale
import java.util.concurrent.TimeUnit
import kotlin.math.ceil
import kotlin.math.roundToInt
import kotlin.time.Duration.Companion.nanoseconds
import kotlin.time.Duration.Companion.seconds

/** The pro panel's controls, in the order of their tabs, with each one's icon and name. */
enum class ProControl(val icon: ImageVector, val label: String) {
    EV(Icons.Default.Exposure, "Exposure"),
    ISO(Icons.Default.Iso, "ISO"),
    SHUTTER(Icons.Default.ShutterSpeed, "Shutter speed"),
    WB(Icons.Default.WbAuto, "White balance"),
    FOCUS(Icons.Default.CenterFocusWeak, "Focus"),
}

/** The ISO stops the slider moves through, those within the camera's range. */
val ISO_STOPS = listOf(50, 64, 80, 100, 125, 160, 200, 250, 320, 400, 500, 640, 800, 1000, 1250,
    1600, 2000, 2500, 3200, 4000, 5000, 6400, 8000, 12800)

/** The shutter speeds, as fractions of a second (8000 is 1/8000 s), fastest first. */
val SHUTTER_STOPS = listOf(8000, 4000, 2000, 1000, 500, 250, 125, 60, 30, 15, 8, 4, 2, 1)

/** How finely white balance moves, in kelvin. */
private const val KELVIN_STEP = 100

/** How faint a tab's value is while the camera chooses it. */
private const val AUTO_ALPHA = 0.6f

/** The stops within a range, in their order. */
fun stopsWithin(stops: List<Int>, least: Int, most: Int): List<Int> =
    stops.filter { it in least..most }

/** Where in a list of stops the nearest to a value is, or 0 for none. */
fun nearest(stops: List<Int>, value: Int): Int =
    stops.indices.minByOrNull { kotlin.math.abs(stops[it] - value) } ?: 0

/** An exposure compensation index as the EV it shifts by: "+0.7", "-1.0", or "0". */
fun formatEv(index: Int, step: Float): String =
    if (index == 0) "0" else String.format(Locale.getDefault(), "%+.1f", index * step)

/** A shutter speed as photographers write it: "1/125" below a second, "2s" from one up. */
fun formatShutter(nanos: Long): String {
    val seconds = nanos / 1e9
    return if (seconds >= 1) "${seconds.roundToInt()}s" else "1/${(1 / seconds).roundToInt()}"
}

/** A focus distance in diopters as metres, or infinity at 0. */
fun formatDistance(diopters: Float): String {
    if (diopters <= 0) {
        return "∞"
    }
    val metres = 1 / diopters
    return if (metres < 1) "${(metres * 100).roundToInt()}cm"
        else String.format(Locale.getDefault(), "%.1fm", metres)
}

/** The ISO stops within this lens's range. */
private fun isoStops(state: CameraState) = stopsWithin(ISO_STOPS, state.minIso, state.maxIso)

/** The shutter stops within this lens's range. As fractions of a second, the slowest is least. */
private fun shutterStops(state: CameraState): List<Int> {
    val fastest = state.minExposureTime.inWholeNanoseconds
    val slowest = state.maxExposureTime.inWholeNanoseconds
    if (fastest <= 0) {
        return emptyList()
    }
    return stopsWithin(SHUTTER_STOPS,
        if (slowest <= 0) 1 else ceil(1e9 / slowest).toInt(), (1e9 / fastest).toInt())
}

/** The controls this lens can be told. */
fun offeredProControls(state: CameraState): List<ProControl> = buildList {
    if (state.isExposureCompensationSupported) add(ProControl.EV)
    if (state.isManualExposureSupported && isoStops(state).size > 1) add(ProControl.ISO)
    if (state.isManualExposureSupported && shutterStops(state).size > 1) add(ProControl.SHUTTER)
    if (state.isColorTemperatureSupported) add(ProControl.WB)
    if (state.isManualFocusSupported) add(ProControl.FOCUS)
}

/** Whether this lens has any control the pro panel offers. */
fun proControlsOffered(state: CameraState): Boolean = offeredProControls(state).isNotEmpty()

/**
 * The camera's pro panel: a tab for each of exposure compensation, ISO, shutter speed, white
 * balance and focus that the lens can be told, and one slider for the chosen tab, with Auto to
 * hand that control back to the camera.
 *
 * Each tab shows its control's value. While a control is on auto, its tab shows what the camera
 * chose instead, from [readings], dimmed: a pro camera's readout.
 */
@Composable
fun ProControls(settings: CameraSettings, state: CameraState, readings: CameraReadings?) {
    val offered = offeredProControls(state)
    var chosen by rememberSaveable { mutableStateOf(ProControl.EV) }
    if (chosen !in offered) {
        chosen = offered.firstOrNull() ?: return
    }
    val isoStops = isoStops(state)
    val shutterStops = shutterStops(state)

    Column(
        modifier = Modifier.fillMaxWidth().clip(RoundedCornerShape(16.dp))
            .background(Color(0x8C000000)).padding(8.dp),
    ) {
        Row(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
            offered.forEach { control ->
                val (value, auto) = valueOf(control, settings, state, readings)
                Column(
                    modifier = Modifier.weight(1f).height(56.dp).clip(RoundedCornerShape(12.dp))
                        .background(if (control == chosen) Color(0x40FFFFFF) else Color.Transparent)
                        .clickable { chosen = control }
                        .semantics { contentDescription = control.label }
                        .padding(top = 6.dp),
                    horizontalAlignment = Alignment.CenterHorizontally,
                ) {
                    Icon(control.icon, contentDescription = null, tint = Color.White,
                        modifier = Modifier.size(24.dp))
                    Text(value, color = Color.White, maxLines = 1,
                        style = MaterialTheme.typography.labelMedium,
                        modifier = Modifier.alpha(if (auto) AUTO_ALPHA else 1f))
                }
            }
        }
        Row(verticalAlignment = Alignment.CenterVertically) {
            val auto = valueOf(chosen, settings, state, readings).second
            OutlinedButton(
                onClick = { setAuto(chosen, settings) },
                colors = ButtonDefaults.outlinedButtonColors(
                    containerColor = if (auto) Color.White else Color.Transparent,
                    contentColor = if (auto) Color.Black else Color.White),
            ) {
                Text("Auto")
            }
            ProSlider(chosen, settings, state, readings, isoStops, shutterStops,
                Modifier.weight(1f).padding(start = 8.dp))
        }
    }
}

/** The slider for the chosen control, moving through whole steps of its range. */
@Composable
private fun ProSlider(
    control: ProControl,
    settings: CameraSettings,
    state: CameraState,
    readings: CameraReadings?,
    isoStops: List<Int>,
    shutterStops: List<Int>,
    modifier: Modifier,
) {
    // Each control as a range of steps, where it is in it, and what moving to a step does. On
    // auto, the slider starts where the camera is, so moving it doesn't jump.
    val (range, value, apply) = when (control) {
        ProControl.EV -> SliderScale(
            state.minExposureCompensation.toFloat()..state.maxExposureCompensation.toFloat(),
            settings.exposureCompensation.toFloat(),
        ) { v: Float -> settings.exposureCompensation = v.roundToInt() }
        ProControl.ISO -> SliderScale(
            0f..(isoStops.size - 1).toFloat(),
            nearest(isoStops, if (settings.iso != CameraView.ISO_AUTO) settings.iso
                else readings?.iso?.takeIf { it > 0 } ?: 400).toFloat(),
        ) { v: Float -> settings.iso = isoStops[v.roundToInt()] }
        ProControl.SHUTTER -> SliderScale(
            0f..(shutterStops.size - 1).toFloat(),
            nearest(shutterStops, (settings.exposureTime?.inWholeNanoseconds
                ?: readings?.getExposureTime(TimeUnit.NANOSECONDS)?.takeIf { it > 0 })
                ?.let { (1e9 / it).roundToInt() } ?: 125).toFloat(),
        ) { v: Float -> settings.exposureTime = 1.seconds / shutterStops[v.roundToInt()] }
        ProControl.WB -> {
            val least = (state.minColorTemperature + KELVIN_STEP - 1) / KELVIN_STEP * KELVIN_STEP
            val most = maxOf(least + KELVIN_STEP,
                state.maxColorTemperature / KELVIN_STEP * KELVIN_STEP)
            SliderScale(least.toFloat()..most.toFloat(),
                (settings.colorTemperature ?: readings?.colorTemperature?.takeIf { it > 0 } ?: 5500)
                    .coerceIn(least, most).toFloat(),
            ) { v: Float -> settings.colorTemperature = v.roundToInt() }
        }
        ProControl.FOCUS -> SliderScale(
            // Near at the start and far at the end, as on a focus ring's scale.
            0f..100f,
            settings.focusDistance?.let { 100 * (1 - it / state.minimumFocusDistance) } ?: 100f,
        ) { v: Float ->
            // Focusing by hand marks what's sharp, as pro cameras do.
            settings.focusPeakingEnabled = true
            settings.focusDistance = state.minimumFocusDistance * (1 - v / 100)
        }
    }
    val steps = when (control) {
        ProControl.WB -> ((range.endInclusive - range.start) / KELVIN_STEP).roundToInt() - 1
        ProControl.FOCUS -> 0
        else -> (range.endInclusive - range.start).roundToInt() - 1
    }.coerceAtLeast(0)
    Slider(
        value = value.coerceIn(range),
        onValueChange = apply,
        valueRange = range,
        steps = steps,
        modifier = modifier.semantics { contentDescription = control.label },
        colors = SliderDefaults.colors(thumbColor = Color.White, activeTrackColor = Color.White,
            inactiveTrackColor = Color(0x40FFFFFF), activeTickColor = Color.Transparent,
            inactiveTickColor = Color.Transparent),
    )
}

/** A control as a slider: its range, where it is in it, and what moving to a value does. */
private data class SliderScale(
    val range: ClosedFloatingPointRange<Float>,
    val value: Float,
    val apply: (Float) -> Unit,
)

/** A control's value as its tab writes it, and whether the camera chooses it. */
private fun valueOf(
    control: ProControl,
    settings: CameraSettings,
    state: CameraState,
    readings: CameraReadings?,
): Pair<String, Boolean> = when (control) {
    ProControl.EV -> formatEv(settings.exposureCompensation, state.exposureCompensationStep) to
        (settings.exposureCompensation == 0)
    ProControl.ISO -> {
        val auto = settings.iso == CameraView.ISO_AUTO
        val iso = if (auto) readings?.iso ?: 0 else settings.iso
        (if (iso > 0) iso.toString() else "Auto") to auto
    }
    ProControl.SHUTTER -> {
        val time = settings.exposureTime
        val nanos = time?.inWholeNanoseconds ?: readings?.getExposureTime(TimeUnit.NANOSECONDS) ?: 0
        (if (nanos > 0) formatShutter(nanos) else "Auto") to (time == null)
    }
    ProControl.WB -> {
        val kelvin = settings.colorTemperature ?: readings?.colorTemperature ?: 0
        (if (kelvin > 0) "${kelvin}K" else "Auto") to (settings.colorTemperature == null)
    }
    ProControl.FOCUS -> {
        val auto = settings.focusDistance == null
        val diopters = settings.focusDistance ?: readings?.focusDistance ?: Float.NaN
        (if (diopters >= 0 && state.isFocusDistanceCalibrated) formatDistance(diopters)
            else if (auto) "Auto" else "MF") to auto
    }
}

/** Hands a control back to the camera. */
private fun setAuto(control: ProControl, settings: CameraSettings) {
    when (control) {
        ProControl.EV -> settings.exposureCompensation = 0
        ProControl.ISO -> settings.iso = CameraView.ISO_AUTO
        ProControl.SHUTTER -> settings.exposureTime = null
        ProControl.WB -> {
            settings.colorTemperature = null
            settings.whiteBalance = WhiteBalance.AUTO
        }
        ProControl.FOCUS -> {
            settings.focusPeakingEnabled = false
            settings.focusDistance = null
        }
    }
}
