package com.xlythe.sample.multiplatform

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.Crossfade
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.rotate
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ColorFilter
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import com.xlythe.camera.compose.CameraFacing
import com.xlythe.camera.compose.CameraFailure
import com.xlythe.camera.compose.CameraId
import com.xlythe.camera.compose.CameraInfo
import com.xlythe.camera.compose.CameraSessionState
import com.xlythe.camera.compose.InterruptionReason
import com.xlythe.camera.compose.PermissionStatus
import com.xlythe.camera.compose.ViewfinderScope

/** Lines over the camera's frames in thirds, to compose a shot by. */
@Composable
internal fun ViewfinderScope.ThirdsGrid() {
    // Only once the frames are known, and only over the part of the viewfinder they cover.
    val frame = toView(Rect(0f, 0f, 1f, 1f)) ?: return
    Canvas(Modifier.matchParentSize()) {
        val shown = frame.intersect(Rect(Offset.Zero, size))
        // A light line on a faint dark one, so it shows on a bright scene and a dark one alike.
        val lines = listOf(
            Color.Black.copy(alpha = 0.2f) to 2.dp.toPx(),
            Color.White.copy(alpha = 0.6f) to 1.dp.toPx(),
        )
        for ((color, width) in lines) {
            for (third in 1..2) {
                val x = shown.left + shown.width * third / 3
                val y = shown.top + shown.height * third / 3
                drawLine(color, Offset(x, shown.top), Offset(x, shown.bottom), width)
                drawLine(color, Offset(shown.left, y), Offset(shown.right, y), width)
            }
        }
    }
}

/**
 * The session's state where there's something to say: a spinner while the camera opens, and an
 * icon for a camera that's stopped, failed or missing, with what the user can do about it.
 * Nothing while the camera streams.
 */
@Composable
internal fun StateOverlay(
    state: CameraSessionState,
    permission: PermissionStatus?,
    noCamera: Boolean,
    onRetry: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val openSettings = rememberSettingsOpener()
    // Keyed by what's shown rather than the whole state, so a state that only changes its
    // capabilities doesn't fade.
    val shown = when (state) {
        is CameraSessionState.Opening -> Shown.Opening
        is CameraSessionState.Open -> Shown.Nothing
        is CameraSessionState.Interrupted -> Shown.Interrupted(state.reason)
        is CameraSessionState.Failed -> Shown.Failed(state.failure)
        // Whether the camera is allowed comes first: without it, which cameras there are hardly
        // matters, and a system with none still says so.
        CameraSessionState.Closed -> when {
            permission != null && permission != PermissionStatus.GRANTED ->
                Shown.NotAllowed(permission)
            noCamera -> Shown.NoCamera
            else -> Shown.Nothing
        }
    }
    Crossfade(shown, modifier) { now ->
        Box(Modifier.fillMaxSizeIf(now != Shown.Nothing), contentAlignment = Alignment.Center) {
            when (now) {
                Shown.Nothing -> Unit
                Shown.Opening -> Spinner()
                Shown.NoCamera -> Badge(VideocamOffIcon, "No camera")
                is Shown.Interrupted -> {
                    // Dims the last frame, which the camera no longer updates.
                    Box(Modifier.matchParentSize().background(Color.Black.copy(alpha = 0.5f)))
                    Badge(interruptionIcon(now.reason), "Camera paused")
                }
                is Shown.NotAllowed -> NotAllowed(now.status, openSettings, onRetry)
                is Shown.Failed -> Failure(now.failure, openSettings, onRetry)
            }
        }
    }
}

/** What [StateOverlay] shows. */
private sealed interface Shown {
    /** The camera streams, or nothing has happened yet. */
    data object Nothing : Shown

    /** The camera is opening. */
    data object Opening : Shown

    /** There's no camera to open. */
    data object NoCamera : Shown

    /** The system has stopped the camera for [reason]. */
    data class Interrupted(val reason: InterruptionReason) : Shown

    /** The camera isn't allowed, as [status] says, and nothing has tried to open it. */
    data class NotAllowed(val status: PermissionStatus) : Shown

    /** The camera couldn't open, or stopped, for [failure]. */
    data class Failed(val failure: CameraFailure) : Shown
}

/** A failure's icon and the buttons that may get past it. */
@Composable
private fun Failure(failure: CameraFailure, openSettings: (() -> Unit)?, onRetry: () -> Unit) {
    if (failure is CameraFailure.PermissionDenied) {
        NotAllowed(failure.status, openSettings, onRetry)
        return
    }
    Column(horizontalAlignment = Alignment.CenterHorizontally) {
        Badge(failureIcon(failure), "Camera failed")
        Buttons { RoundButton(RefreshIcon, "Try again", onRetry) }
    }
}

/** Why the camera isn't allowed, and the buttons that may change that. */
@Composable
private fun NotAllowed(status: PermissionStatus, openSettings: (() -> Unit)?, onRetry: () -> Unit) {
    Column(horizontalAlignment = Alignment.CenterHorizontally) {
        when (status) {
            // The system's prompt can still be shown, so the one button asks again.
            PermissionStatus.REQUESTABLE -> {
                Badge(NoPhotographyIcon, "Camera not allowed")
                Buttons { RoundButton(PhotoCameraIcon, "Allow the camera", onRetry) }
            }
            // Refused for good: only the settings can change it, and then the user is back.
            PermissionStatus.DENIED -> {
                Badge(NoPhotographyIcon, "Camera not allowed")
                Buttons {
                    if (openSettings != null) {
                        RoundButton(SettingsIcon, "Open settings", openSettings)
                    }
                    RoundButton(RefreshIcon, "Try again", onRetry)
                }
            }
            // A policy the user can't change.
            PermissionStatus.RESTRICTED, PermissionStatus.GRANTED -> {
                Badge(BlockIcon, "Camera restricted")
                Buttons { RoundButton(RefreshIcon, "Try again", onRetry) }
            }
        }
    }
}

/** The icon for an open that failed other than for its permission. */
private fun failureIcon(failure: CameraFailure): ImageVector = when (failure) {
    is CameraFailure.PermissionDenied -> NoPhotographyIcon
    CameraFailure.NotFound -> VideocamOffIcon
    CameraFailure.InUse -> PeopleAltIcon
    CameraFailure.Disconnected -> UsbOffIcon
    CameraFailure.UnsupportedFormat -> AspectRatioIcon
    is CameraFailure.SystemError -> ErrorOutlineIcon
}

/** The icon for why the system stopped the camera. */
private fun interruptionIcon(reason: InterruptionReason): ImageVector = when (reason) {
    InterruptionReason.BACKGROUND -> PauseCircleIcon
    InterruptionReason.IN_USE_BY_ANOTHER_APP -> PeopleAltIcon
    InterruptionReason.MULTITASKING -> SplitscreenIcon
    InterruptionReason.SYSTEM_PRESSURE -> DeviceThermostatIcon
    InterruptionReason.NOT_SHOWN -> VisibilityOffIcon
    // A reason the library doesn't name: the camera is just paused.
    InterruptionReason.OTHER -> PauseCircleIcon
}

/**
 * The grid and settings switches at the top, and at the bottom the camera picker where there's a
 * choice, over [captureBar].
 */
@Composable
internal fun Controls(
    cameras: List<CameraInfo>,
    selected: CameraInfo?,
    onPick: (CameraId) -> Unit,
    grid: Boolean,
    onGrid: () -> Unit,
    onSettings: () -> Unit,
    captureBar: @Composable () -> Unit,
    modifier: Modifier = Modifier,
) {
    Box(modifier.padding(16.dp)) {
        RoundButton(
            if (grid) GridOnIcon else GridOffIcon,
            if (grid) "Hide the grid" else "Show the grid",
            onGrid,
            Modifier.align(Alignment.TopStart),
            size = 44.dp,
        )
        RoundButton(SettingsIcon, "Settings", onSettings, Modifier.align(Alignment.TopEnd), size = 44.dp)
        Column(
            Modifier.align(Alignment.BottomCenter),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(20.dp),
        ) {
            AnimatedVisibility(cameras.size > 1, enter = fadeIn(), exit = fadeOut()) {
                Row(
                    Modifier.clip(CircleShape)
                        .background(Color.Black.copy(alpha = 0.45f))
                        .padding(6.dp),
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    for (camera in cameras) {
                        CameraChoice(camera, camera.id == selected?.id) { onPick(camera.id) }
                    }
                }
            }
            captureBar()
        }
    }
}

/** One camera in the picker, by which way it faces, filled in when it's the one shown. */
@Composable
private fun CameraChoice(camera: CameraInfo, isSelected: Boolean, onClick: () -> Unit) {
    val background by animateColorAsState(if (isSelected) Color.White else Color.Transparent)
    val tint by animateColorAsState(if (isSelected) Color.Black else Color.White)
    val (icon, kind) = when (camera.facing) {
        CameraFacing.FRONT -> CameraFrontIcon to "Front camera"
        CameraFacing.BACK -> CameraRearIcon to "Back camera"
        CameraFacing.EXTERNAL -> VideocamIcon to "External camera"
    }
    Box(
        Modifier.size(48.dp)
            .clip(CircleShape)
            .background(background)
            .semantics {
                contentDescription = camera.name ?: kind
                selected = isSelected
            }
            .clickable(role = Role.Tab, onClick = onClick),
        contentAlignment = Alignment.Center,
    ) {
        Image(icon, null, Modifier.size(24.dp), colorFilter = ColorFilter.tint(tint))
    }
}

/** A large icon on a dark disc, saying where the camera stands. */
@Composable
private fun Badge(icon: ImageVector, description: String) {
    Box(
        Modifier.size(112.dp).clip(CircleShape).background(Color.Black.copy(alpha = 0.55f)),
        contentAlignment = Alignment.Center,
    ) {
        Image(
            icon,
            description,
            Modifier.size(56.dp),
            colorFilter = ColorFilter.tint(Color.White.copy(alpha = 0.92f)),
        )
    }
}

/** A row of [RoundButton]s under a [Badge]. */
@Composable
private fun Buttons(content: @Composable () -> Unit) {
    Row(Modifier.padding(top = 24.dp), horizontalArrangement = Arrangement.spacedBy(16.dp)) {
        content()
    }
}

/** A translucent round button with an [icon], which screen readers read as [description]. */
@Composable
private fun RoundButton(
    icon: ImageVector,
    description: String,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    size: Dp = 56.dp,
) {
    Box(
        modifier.size(size)
            .clip(CircleShape)
            // Dark with a light rim, so it shows on a bright scene and on the app's black alike.
            .background(Color.Black.copy(alpha = 0.4f))
            .border(1.dp, Color.White.copy(alpha = 0.35f), CircleShape)
            .clickable(role = Role.Button, onClickLabel = description, onClick = onClick)
            .semantics { contentDescription = description },
        contentAlignment = Alignment.Center,
    ) {
        Image(icon, null, Modifier.size(size / 2), colorFilter = ColorFilter.tint(Color.White))
    }
}

/** A turning arc, while the camera opens. */
@Composable
private fun Spinner() {
    val turning = rememberInfiniteTransition()
    val angle by turning.animateFloat(
        initialValue = 0f,
        targetValue = 360f,
        animationSpec = infiniteRepeatable(tween(durationMillis = 900, easing = LinearEasing)),
    )
    Canvas(Modifier.size(48.dp).rotate(angle).semantics { contentDescription = "Opening" }) {
        drawArc(
            color = Color.White,
            startAngle = 0f,
            sweepAngle = 270f,
            useCenter = false,
            style = Stroke(width = 4.dp.toPx(), cap = StrokeCap.Round),
        )
    }
}

/** Fills the parent where [fill] says so, as a dimmed or centred state does; else nothing. */
private fun Modifier.fillMaxSizeIf(fill: Boolean): Modifier =
    if (fill) then(Modifier.fillMaxSize()) else this
