package com.xlythe.sample.multiplatform

import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.animateDpAsState
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicText
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.xlythe.camera.compose.CameraCapabilities
import com.xlythe.camera.compose.Capability
import com.xlythe.camera.compose.PhotoMode
import com.xlythe.camera.compose.UnavailableReason

/** One switch in the sheet: what it's called, what the camera says of it, and whether it's on. */
internal class Setting(
    /** What the row says. */
    val label: String,
    /** Whether the camera can do it now, and if not, why. */
    val capability: Capability<*>,
    /** Whether it's on. */
    val isOn: Boolean,
    /** Turns it on or off; called only while [capability] is Supported. */
    val onChange: (Boolean) -> Unit,
)

/**
 * The settings over the bottom of the viewfinder: a few switches and the photo modes, each from
 * the open camera's [capabilities], so what it can't do shows greyed out with the reason, rather
 * than failing when tapped. With no camera open, everything shows as waiting for one.
 *
 * A switch the camera can't use until a permission is granted asks for it with [onAsk] instead.
 */
@Composable
internal fun SettingsSheet(
    capabilities: CameraCapabilities?,
    settings: List<Setting>,
    photoMode: PhotoMode?,
    onPhotoMode: (PhotoMode?) -> Unit,
    onAsk: (UnavailableReason.PermissionRequired) -> Unit,
    modifier: Modifier = Modifier,
) {
    Column(
        modifier.clip(RoundedCornerShape(topStart = 24.dp, topEnd = 24.dp))
            .background(Color(0xFF202124))
            .verticalScroll(rememberScrollState())
            .padding(horizontal = 20.dp, vertical = 16.dp),
        verticalArrangement = Arrangement.spacedBy(4.dp),
    ) {
        BasicText(
            "Settings",
            Modifier.padding(bottom = 8.dp).semantics { heading() },
            style = TextStyle(Color.White, 20.sp, FontWeight.Medium),
        )
        for (setting in settings) {
            SwitchRow(setting, if (capabilities == null) null else setting.capability, onAsk)
        }
        BasicText(
            "Photo mode",
            Modifier.padding(top = 12.dp, bottom = 4.dp).semantics { heading() },
            style = TextStyle(Color.White.copy(alpha = 0.7f), 14.sp, FontWeight.Medium),
        )
        // Wraps onto more lines where large text leaves no room for one.
        FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            ModeChip(null, photoMode == null, capabilities != null) { onPhotoMode(null) }
            for (mode in listOf(PhotoMode.AUTO, PhotoMode.HDR, PhotoMode.NIGHT, PhotoMode.BACKGROUND_BLUR)) {
                val capability = capabilities?.photoModes?.get(mode) ?: Capability.Unsupported
                ModeChip(mode, mode == photoMode, capability is Capability.Supported) { onPhotoMode(mode) }
            }
        }
    }
}

/**
 * A switch with its label and, where it can't be used, why. [capability] is null with no camera
 * open.
 */
@Composable
private fun SwitchRow(
    setting: Setting,
    capability: Capability<*>?,
    onAsk: (UnavailableReason.PermissionRequired) -> Unit,
) {
    val asks = (capability as? Capability.Unavailable)?.reason as? UnavailableReason.PermissionRequired
    val usable = capability is Capability.Supported
    val row = Modifier.fillMaxWidth().heightIn(min = 56.dp)
    Row(
        if (asks != null) {
            row.clickable(role = Role.Button, onClickLabel = "Allow") { onAsk(asks) }
        } else {
            row.toggleable(setting.isOn && usable, enabled = usable, role = Role.Switch, onValueChange = setting.onChange)
        },
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Column(Modifier.weight(1f).alpha(if (usable || asks != null) 1f else 0.45f)) {
            BasicText(setting.label, style = TextStyle(Color.White, 16.sp))
            whyNot(capability)?.let {
                BasicText(it, style = TextStyle(Color.White.copy(alpha = 0.7f), 13.sp))
            }
        }
        Switch(setting.isOn && usable, usable)
    }
}

/** Why a setting can't be used now, in the app's words, or null where it can. */
private fun whyNot(capability: Capability<*>?): String? = when (capability) {
    null -> "Waiting for a camera"
    is Capability.Supported -> null
    Capability.Unsupported -> "This camera can't"
    Capability.NotImplemented -> "Not on this device yet"
    is Capability.Unavailable -> when (val reason = capability.reason) {
        is UnavailableReason.PermissionRequired -> "Needs ${reason.permission.name.lowercase()} access: tap to allow"
        UnavailableReason.Combination -> "Not with the other settings"
        is UnavailableReason.Interrupted -> "Not while the camera is interrupted"
        else -> "Not right now"
    }
}

/** A drawn switch: the knob at the end when on. Its row carries the semantics. */
@Composable
private fun Switch(isOn: Boolean, enabled: Boolean) {
    val track by animateColorAsState(if (isOn) Color(0xFF8AB4F8) else Color.White.copy(alpha = 0.3f))
    val knob by animateDpAsState(if (isOn) 20.dp else 0.dp)
    Box(
        Modifier.width(44.dp).alpha(if (enabled) 1f else 0.45f)
            .clip(CircleShape).background(track).padding(2.dp),
    ) {
        Box(Modifier.offset(x = knob).size(20.dp).clip(CircleShape).background(Color.White))
    }
}

/**
 * One photo mode, or the camera's ordinary pictures where [mode] is null, filled in when chosen;
 * greyed out where the camera doesn't offer it.
 */
@Composable
private fun ModeChip(mode: PhotoMode?, isSelected: Boolean, enabled: Boolean, onClick: () -> Unit) {
    val name = when (mode) {
        null -> "Standard"
        PhotoMode.AUTO -> "Auto"
        PhotoMode.HDR -> "HDR"
        PhotoMode.NIGHT -> "Night"
        PhotoMode.BACKGROUND_BLUR -> "Portrait"
        PhotoMode.FACE_RETOUCH -> "Retouch"
    }
    Box(
        Modifier.heightIn(min = 40.dp)
            .alpha(if (enabled) 1f else 0.4f)
            .clip(CircleShape)
            .background(if (isSelected) Color.White else Color.White.copy(alpha = 0.12f))
            .toggleable(isSelected, enabled = enabled, role = Role.RadioButton) { onClick() }
            .padding(horizontal = 16.dp, vertical = 10.dp),
        contentAlignment = Alignment.Center,
    ) {
        BasicText(name, style = TextStyle(if (isSelected) Color.Black else Color.White, 14.sp))
    }
}
