// The icons are Material Design's, from Jetpack Compose's material-icons-extended 1.7.3
// (Rounded), by The Android Open Source Project, under the Apache License, Version 2.0. Only the
// ones the app shows are here, so the app doesn't carry the whole set.

package com.xlythe.sample.multiplatform

import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.PathFillType
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.graphics.vector.PathBuilder
import androidx.compose.ui.graphics.vector.path
import androidx.compose.ui.unit.dp

/** A 24dp Material icon named [name], drawn by [paths]. */
private inline fun materialIcon(name: String, paths: ImageVector.Builder.() -> Unit): ImageVector =
    ImageVector.Builder(
        name = "Rounded.$name",
        defaultWidth = 24.dp,
        defaultHeight = 24.dp,
        viewportWidth = 24f,
        viewportHeight = 24f,
    ).apply(paths).build()

/** One filled path of a Material icon, which the app tints. */
private inline fun ImageVector.Builder.materialPath(
    pathFillType: PathFillType = PathFillType.NonZero,
    pathBuilder: PathBuilder.() -> Unit,
) {
    path(fill = SolidColor(Color.Black), pathFillType = pathFillType, pathBuilder = pathBuilder)
}

/** Material's rounded camera front icon: a camera facing the user. */
internal val CameraFrontIcon: ImageVector by lazy {
    materialIcon("CameraFront") {
        materialPath {
            moveTo(17.0f, 0.0f)
            lineTo(7.0f, 0.0f)
            curveTo(5.9f, 0.0f, 5.0f, 0.9f, 5.0f, 2.0f)
            verticalLineToRelative(14.0f)
            curveToRelative(0.0f, 1.1f, 0.9f, 2.0f, 2.0f, 2.0f)
            horizontalLineToRelative(10.0f)
            curveToRelative(1.1f, 0.0f, 2.0f, -0.9f, 2.0f, -2.0f)
            lineTo(19.0f, 2.0f)
            curveToRelative(0.0f, -1.1f, -0.9f, -2.0f, -2.0f, -2.0f)
            close()
            moveTo(17.0f, 12.5f)
            curveToRelative(0.0f, -1.67f, -3.33f, -2.5f, -5.0f, -2.5f)
            reflectiveCurveToRelative(-5.0f, 0.83f, -5.0f, 2.5f)
            lineTo(7.0f, 3.0f)
            curveToRelative(0.0f, -0.55f, 0.45f, -1.0f, 1.0f, -1.0f)
            horizontalLineToRelative(8.0f)
            curveToRelative(0.55f, 0.0f, 1.0f, 0.45f, 1.0f, 1.0f)
            verticalLineToRelative(9.5f)
            close()
            moveTo(10.85f, 18.85f)
            curveToRelative(-0.31f, -0.31f, -0.85f, -0.09f, -0.85f, 0.36f)
            lineTo(10.0f, 20.0f)
            lineTo(6.0f, 20.0f)
            curveToRelative(-0.55f, 0.0f, -1.0f, 0.45f, -1.0f, 1.0f)
            reflectiveCurveToRelative(0.45f, 1.0f, 1.0f, 1.0f)
            horizontalLineToRelative(4.0f)
            verticalLineToRelative(0.79f)
            curveToRelative(0.0f, 0.45f, 0.54f, 0.67f, 0.85f, 0.35f)
            lineToRelative(1.79f, -1.79f)
            curveToRelative(0.2f, -0.2f, 0.2f, -0.51f, 0.0f, -0.71f)
            lineToRelative(-1.79f, -1.79f)
            close()
            moveTo(18.0f, 20.0f)
            horizontalLineToRelative(-3.0f)
            curveToRelative(-0.55f, 0.0f, -1.0f, 0.45f, -1.0f, 1.0f)
            reflectiveCurveToRelative(0.45f, 1.0f, 1.0f, 1.0f)
            horizontalLineToRelative(3.0f)
            curveToRelative(0.55f, 0.0f, 1.0f, -0.45f, 1.0f, -1.0f)
            reflectiveCurveToRelative(-0.45f, -1.0f, -1.0f, -1.0f)
            close()
            moveTo(12.0f, 8.0f)
            curveToRelative(1.1f, 0.0f, 2.0f, -0.9f, 2.0f, -2.0f)
            reflectiveCurveToRelative(-0.9f, -2.0f, -2.0f, -2.0f)
            reflectiveCurveToRelative(-1.99f, 0.9f, -1.99f, 2.0f)
            reflectiveCurveTo(10.9f, 8.0f, 12.0f, 8.0f)
            close()
        }
    }
}

/** Material's rounded camera rear icon: a camera facing away from the user. */
internal val CameraRearIcon: ImageVector by lazy {
    materialIcon("CameraRear") {
        materialPath {
            moveTo(10.85f, 18.85f)
            curveToRelative(-0.31f, -0.31f, -0.85f, -0.09f, -0.85f, 0.36f)
            lineTo(10.0f, 20.0f)
            lineTo(6.0f, 20.0f)
            curveToRelative(-0.55f, 0.0f, -1.0f, 0.45f, -1.0f, 1.0f)
            reflectiveCurveToRelative(0.45f, 1.0f, 1.0f, 1.0f)
            horizontalLineToRelative(4.0f)
            verticalLineToRelative(0.79f)
            curveToRelative(0.0f, 0.45f, 0.54f, 0.67f, 0.85f, 0.35f)
            lineToRelative(1.79f, -1.79f)
            curveToRelative(0.2f, -0.2f, 0.2f, -0.51f, 0.0f, -0.71f)
            lineToRelative(-1.79f, -1.79f)
            close()
            moveTo(18.0f, 20.0f)
            horizontalLineToRelative(-3.0f)
            curveToRelative(-0.55f, 0.0f, -1.0f, 0.45f, -1.0f, 1.0f)
            reflectiveCurveToRelative(0.45f, 1.0f, 1.0f, 1.0f)
            horizontalLineToRelative(3.0f)
            curveToRelative(0.55f, 0.0f, 1.0f, -0.45f, 1.0f, -1.0f)
            reflectiveCurveToRelative(-0.45f, -1.0f, -1.0f, -1.0f)
            close()
            moveTo(17.0f, 0.0f)
            lineTo(7.0f, 0.0f)
            curveTo(5.9f, 0.0f, 5.0f, 0.9f, 5.0f, 2.0f)
            verticalLineToRelative(14.0f)
            curveToRelative(0.0f, 1.1f, 0.9f, 2.0f, 2.0f, 2.0f)
            horizontalLineToRelative(10.0f)
            curveToRelative(1.1f, 0.0f, 2.0f, -0.9f, 2.0f, -2.0f)
            lineTo(19.0f, 2.0f)
            curveToRelative(0.0f, -1.1f, -0.9f, -2.0f, -2.0f, -2.0f)
            close()
            moveTo(12.0f, 6.0f)
            curveToRelative(-1.11f, 0.0f, -2.0f, -0.9f, -2.0f, -2.0f)
            reflectiveCurveToRelative(0.89f, -2.0f, 1.99f, -2.0f)
            reflectiveCurveToRelative(2.0f, 0.9f, 2.0f, 2.0f)
            curveTo(14.0f, 5.1f, 13.1f, 6.0f, 12.0f, 6.0f)
            close()
        }
    }
}

/** Material's rounded videocam icon: a camera plugged in. */
internal val VideocamIcon: ImageVector by lazy {
    materialIcon("Videocam") {
        materialPath {
            moveTo(17.0f, 10.5f)
            verticalLineTo(7.0f)
            curveToRelative(0.0f, -0.55f, -0.45f, -1.0f, -1.0f, -1.0f)
            horizontalLineTo(4.0f)
            curveToRelative(-0.55f, 0.0f, -1.0f, 0.45f, -1.0f, 1.0f)
            verticalLineToRelative(10.0f)
            curveToRelative(0.0f, 0.55f, 0.45f, 1.0f, 1.0f, 1.0f)
            horizontalLineToRelative(12.0f)
            curveToRelative(0.55f, 0.0f, 1.0f, -0.45f, 1.0f, -1.0f)
            verticalLineToRelative(-3.5f)
            lineToRelative(2.29f, 2.29f)
            curveToRelative(0.63f, 0.63f, 1.71f, 0.18f, 1.71f, -0.71f)
            verticalLineTo(8.91f)
            curveToRelative(0.0f, -0.89f, -1.08f, -1.34f, -1.71f, -0.71f)
            lineTo(17.0f, 10.5f)
            close()
        }
    }
}

/** Material's rounded videocam off icon: no camera. */
internal val VideocamOffIcon: ImageVector by lazy {
    materialIcon("VideocamOff") {
        materialPath {
            moveTo(21.0f, 14.2f)
            verticalLineTo(8.91f)
            curveToRelative(0.0f, -0.89f, -1.08f, -1.34f, -1.71f, -0.71f)
            lineTo(17.0f, 10.5f)
            verticalLineTo(7.0f)
            curveToRelative(0.0f, -0.55f, -0.45f, -1.0f, -1.0f, -1.0f)
            horizontalLineToRelative(-5.61f)
            lineToRelative(8.91f, 8.91f)
            curveToRelative(0.62f, 0.63f, 1.7f, 0.18f, 1.7f, -0.71f)
            close()
            moveTo(2.71f, 2.56f)
            curveToRelative(-0.39f, 0.39f, -0.39f, 1.02f, 0.0f, 1.41f)
            lineTo(4.73f, 6.0f)
            horizontalLineTo(4.0f)
            curveToRelative(-0.55f, 0.0f, -1.0f, 0.45f, -1.0f, 1.0f)
            verticalLineToRelative(10.0f)
            curveToRelative(0.0f, 0.55f, 0.45f, 1.0f, 1.0f, 1.0f)
            horizontalLineToRelative(12.0f)
            curveToRelative(0.21f, 0.0f, 0.39f, -0.08f, 0.55f, -0.18f)
            lineToRelative(2.48f, 2.48f)
            curveToRelative(0.39f, 0.39f, 1.02f, 0.39f, 1.41f, 0.0f)
            curveToRelative(0.39f, -0.39f, 0.39f, -1.02f, 0.0f, -1.41f)
            lineTo(4.12f, 2.56f)
            curveToRelative(-0.39f, -0.39f, -1.02f, -0.39f, -1.41f, 0.0f)
            close()
        }
    }
}

/** Material's rounded photo camera icon: asking for the camera. */
internal val PhotoCameraIcon: ImageVector by lazy {
    materialIcon("PhotoCamera") {
        materialPath {
            moveTo(12.0f, 12.0f)
            moveToRelative(-3.0f, 0.0f)
            arcToRelative(3.0f, 3.0f, 0.0f, true, true, 6.0f, 0.0f)
            arcToRelative(3.0f, 3.0f, 0.0f, true, true, -6.0f, 0.0f)
        }
        materialPath {
            moveTo(20.0f, 4.0f)
            horizontalLineToRelative(-3.17f)
            lineToRelative(-1.24f, -1.35f)
            curveToRelative(-0.37f, -0.41f, -0.91f, -0.65f, -1.47f, -0.65f)
            lineTo(9.88f, 2.0f)
            curveToRelative(-0.56f, 0.0f, -1.1f, 0.24f, -1.48f, 0.65f)
            lineTo(7.17f, 4.0f)
            lineTo(4.0f, 4.0f)
            curveToRelative(-1.1f, 0.0f, -2.0f, 0.9f, -2.0f, 2.0f)
            verticalLineToRelative(12.0f)
            curveToRelative(0.0f, 1.1f, 0.9f, 2.0f, 2.0f, 2.0f)
            horizontalLineToRelative(16.0f)
            curveToRelative(1.1f, 0.0f, 2.0f, -0.9f, 2.0f, -2.0f)
            lineTo(22.0f, 6.0f)
            curveToRelative(0.0f, -1.1f, -0.9f, -2.0f, -2.0f, -2.0f)
            close()
            moveTo(12.0f, 17.0f)
            curveToRelative(-2.76f, 0.0f, -5.0f, -2.24f, -5.0f, -5.0f)
            reflectiveCurveToRelative(2.24f, -5.0f, 5.0f, -5.0f)
            reflectiveCurveToRelative(5.0f, 2.24f, 5.0f, 5.0f)
            reflectiveCurveToRelative(-2.24f, 5.0f, -5.0f, 5.0f)
            close()
        }
    }
}

/** Material's rounded no photography icon: the camera permission refused. */
internal val NoPhotographyIcon: ImageVector by lazy {
    materialIcon("NoPhotography") {
        materialPath {
            moveTo(10.94f, 8.12f)
            lineTo(7.48f, 4.66f)
            lineTo(8.4f, 3.65f)
            curveTo(8.78f, 3.24f, 9.32f, 3.0f, 9.88f, 3.0f)
            horizontalLineToRelative(4.24f)
            curveToRelative(0.56f, 0.0f, 1.1f, 0.24f, 1.47f, 0.65f)
            lineTo(16.83f, 5.0f)
            horizontalLineTo(20.0f)
            curveToRelative(1.1f, 0.0f, 2.0f, 0.9f, 2.0f, 2.0f)
            verticalLineToRelative(12.0f)
            curveToRelative(0.0f, 0.05f, -0.01f, 0.1f, -0.02f, 0.16f)
            lineToRelative(-5.1f, -5.1f)
            curveTo(16.96f, 13.71f, 17.0f, 13.36f, 17.0f, 13.0f)
            curveToRelative(0.0f, -2.76f, -2.24f, -5.0f, -5.0f, -5.0f)
            curveTo(11.64f, 8.0f, 11.29f, 8.04f, 10.94f, 8.12f)
            close()
            moveTo(19.78f, 22.61f)
            lineTo(18.17f, 21.0f)
            horizontalLineTo(4.0f)
            curveToRelative(-1.1f, 0.0f, -2.0f, -0.9f, -2.0f, -2.0f)
            verticalLineTo(7.0f)
            curveToRelative(0.0f, -0.59f, 0.27f, -1.12f, 0.68f, -1.49f)
            lineTo(1.39f, 4.22f)
            curveTo(1.0f, 3.83f, 1.0f, 3.2f, 1.39f, 2.81f)
            lineToRelative(0.0f, 0.0f)
            curveToRelative(0.39f, -0.39f, 1.02f, -0.39f, 1.41f, 0.0f)
            lineToRelative(18.38f, 18.38f)
            curveToRelative(0.39f, 0.39f, 0.39f, 1.02f, 0.0f, 1.41f)
            lineToRelative(0.0f, 0.0f)
            curveTo(20.8f, 23.0f, 20.17f, 23.0f, 19.78f, 22.61f)
            close()
            moveTo(14.49f, 17.32f)
            lineToRelative(-1.5f, -1.5f)
            curveTo(12.67f, 15.92f, 12.35f, 16.0f, 12.0f, 16.0f)
            curveToRelative(-1.66f, 0.0f, -3.0f, -1.34f, -3.0f, -3.0f)
            curveToRelative(0.0f, -0.35f, 0.08f, -0.67f, 0.19f, -0.98f)
            lineToRelative(-1.5f, -1.5f)
            curveTo(7.25f, 11.24f, 7.0f, 12.09f, 7.0f, 13.0f)
            curveToRelative(0.0f, 2.76f, 2.24f, 5.0f, 5.0f, 5.0f)
            curveTo(12.91f, 18.0f, 13.76f, 17.75f, 14.49f, 17.32f)
            close()
        }
    }
}

/** Material's rounded block icon: the camera permission restricted. */
internal val BlockIcon: ImageVector by lazy {
    materialIcon("Block") {
        materialPath {
            moveTo(12.0f, 2.0f)
            curveTo(6.48f, 2.0f, 2.0f, 6.48f, 2.0f, 12.0f)
            reflectiveCurveToRelative(4.48f, 10.0f, 10.0f, 10.0f)
            reflectiveCurveToRelative(10.0f, -4.48f, 10.0f, -10.0f)
            reflectiveCurveTo(17.52f, 2.0f, 12.0f, 2.0f)
            close()
            moveTo(4.0f, 12.0f)
            curveToRelative(0.0f, -4.42f, 3.58f, -8.0f, 8.0f, -8.0f)
            curveToRelative(1.85f, 0.0f, 3.55f, 0.63f, 4.9f, 1.69f)
            lineTo(5.69f, 16.9f)
            curveTo(4.63f, 15.55f, 4.0f, 13.85f, 4.0f, 12.0f)
            close()
            moveTo(12.0f, 20.0f)
            curveToRelative(-1.85f, 0.0f, -3.55f, -0.63f, -4.9f, -1.69f)
            lineTo(18.31f, 7.1f)
            curveTo(19.37f, 8.45f, 20.0f, 10.15f, 20.0f, 12.0f)
            curveToRelative(0.0f, 4.42f, -3.58f, 8.0f, -8.0f, 8.0f)
            close()
        }
    }
}

/** Material's rounded settings icon: the system's settings. */
internal val SettingsIcon: ImageVector by lazy {
    materialIcon("Settings") {
        materialPath {
            moveTo(19.5f, 12.0f)
            curveToRelative(0.0f, -0.23f, -0.01f, -0.45f, -0.03f, -0.68f)
            lineToRelative(1.86f, -1.41f)
            curveToRelative(0.4f, -0.3f, 0.51f, -0.86f, 0.26f, -1.3f)
            lineToRelative(-1.87f, -3.23f)
            curveToRelative(-0.25f, -0.44f, -0.79f, -0.62f, -1.25f, -0.42f)
            lineToRelative(-2.15f, 0.91f)
            curveToRelative(-0.37f, -0.26f, -0.76f, -0.49f, -1.17f, -0.68f)
            lineToRelative(-0.29f, -2.31f)
            curveTo(14.8f, 2.38f, 14.37f, 2.0f, 13.87f, 2.0f)
            horizontalLineToRelative(-3.73f)
            curveTo(9.63f, 2.0f, 9.2f, 2.38f, 9.14f, 2.88f)
            lineTo(8.85f, 5.19f)
            curveToRelative(-0.41f, 0.19f, -0.8f, 0.42f, -1.17f, 0.68f)
            lineTo(5.53f, 4.96f)
            curveToRelative(-0.46f, -0.2f, -1.0f, -0.02f, -1.25f, 0.42f)
            lineTo(2.41f, 8.62f)
            curveToRelative(-0.25f, 0.44f, -0.14f, 0.99f, 0.26f, 1.3f)
            lineToRelative(1.86f, 1.41f)
            curveTo(4.51f, 11.55f, 4.5f, 11.77f, 4.5f, 12.0f)
            reflectiveCurveToRelative(0.01f, 0.45f, 0.03f, 0.68f)
            lineToRelative(-1.86f, 1.41f)
            curveToRelative(-0.4f, 0.3f, -0.51f, 0.86f, -0.26f, 1.3f)
            lineToRelative(1.87f, 3.23f)
            curveToRelative(0.25f, 0.44f, 0.79f, 0.62f, 1.25f, 0.42f)
            lineToRelative(2.15f, -0.91f)
            curveToRelative(0.37f, 0.26f, 0.76f, 0.49f, 1.17f, 0.68f)
            lineToRelative(0.29f, 2.31f)
            curveTo(9.2f, 21.62f, 9.63f, 22.0f, 10.13f, 22.0f)
            horizontalLineToRelative(3.73f)
            curveToRelative(0.5f, 0.0f, 0.93f, -0.38f, 0.99f, -0.88f)
            lineToRelative(0.29f, -2.31f)
            curveToRelative(0.41f, -0.19f, 0.8f, -0.42f, 1.17f, -0.68f)
            lineToRelative(2.15f, 0.91f)
            curveToRelative(0.46f, 0.2f, 1.0f, 0.02f, 1.25f, -0.42f)
            lineToRelative(1.87f, -3.23f)
            curveToRelative(0.25f, -0.44f, 0.14f, -0.99f, -0.26f, -1.3f)
            lineToRelative(-1.86f, -1.41f)
            curveTo(19.49f, 12.45f, 19.5f, 12.23f, 19.5f, 12.0f)
            close()
            moveTo(12.04f, 15.5f)
            curveToRelative(-1.93f, 0.0f, -3.5f, -1.57f, -3.5f, -3.5f)
            reflectiveCurveToRelative(1.57f, -3.5f, 3.5f, -3.5f)
            reflectiveCurveToRelative(3.5f, 1.57f, 3.5f, 3.5f)
            reflectiveCurveTo(13.97f, 15.5f, 12.04f, 15.5f)
            close()
        }
    }
}

/** Material's rounded refresh icon: trying again. */
internal val RefreshIcon: ImageVector by lazy {
    materialIcon("Refresh") {
        materialPath {
            moveTo(17.65f, 6.35f)
            curveToRelative(-1.63f, -1.63f, -3.94f, -2.57f, -6.48f, -2.31f)
            curveToRelative(-3.67f, 0.37f, -6.69f, 3.35f, -7.1f, 7.02f)
            curveTo(3.52f, 15.91f, 7.27f, 20.0f, 12.0f, 20.0f)
            curveToRelative(3.19f, 0.0f, 5.93f, -1.87f, 7.21f, -4.56f)
            curveToRelative(0.32f, -0.67f, -0.16f, -1.44f, -0.9f, -1.44f)
            curveToRelative(-0.37f, 0.0f, -0.72f, 0.2f, -0.88f, 0.53f)
            curveToRelative(-1.13f, 2.43f, -3.84f, 3.97f, -6.8f, 3.31f)
            curveToRelative(-2.22f, -0.49f, -4.01f, -2.3f, -4.48f, -4.52f)
            curveTo(5.31f, 9.44f, 8.26f, 6.0f, 12.0f, 6.0f)
            curveToRelative(1.66f, 0.0f, 3.14f, 0.69f, 4.22f, 1.78f)
            lineToRelative(-1.51f, 1.51f)
            curveToRelative(-0.63f, 0.63f, -0.19f, 1.71f, 0.7f, 1.71f)
            horizontalLineTo(19.0f)
            curveToRelative(0.55f, 0.0f, 1.0f, -0.45f, 1.0f, -1.0f)
            verticalLineTo(6.41f)
            curveToRelative(0.0f, -0.89f, -1.08f, -1.34f, -1.71f, -0.71f)
            lineToRelative(-0.64f, 0.65f)
            close()
        }
    }
}

/** Material's rounded pause circle icon: the app in the background. */
internal val PauseCircleIcon: ImageVector by lazy {
    materialIcon("PauseCircle") {
        materialPath {
            moveTo(12.0f, 2.0f)
            curveTo(6.48f, 2.0f, 2.0f, 6.48f, 2.0f, 12.0f)
            reflectiveCurveToRelative(4.48f, 10.0f, 10.0f, 10.0f)
            reflectiveCurveToRelative(10.0f, -4.48f, 10.0f, -10.0f)
            reflectiveCurveTo(17.52f, 2.0f, 12.0f, 2.0f)
            close()
            moveTo(10.0f, 16.0f)
            lineTo(10.0f, 16.0f)
            curveToRelative(-0.55f, 0.0f, -1.0f, -0.45f, -1.0f, -1.0f)
            verticalLineTo(9.0f)
            curveToRelative(0.0f, -0.55f, 0.45f, -1.0f, 1.0f, -1.0f)
            lineToRelative(0.0f, 0.0f)
            curveToRelative(0.55f, 0.0f, 1.0f, 0.45f, 1.0f, 1.0f)
            verticalLineToRelative(6.0f)
            curveTo(11.0f, 15.55f, 10.55f, 16.0f, 10.0f, 16.0f)
            close()
            moveTo(14.0f, 16.0f)
            lineTo(14.0f, 16.0f)
            curveToRelative(-0.55f, 0.0f, -1.0f, -0.45f, -1.0f, -1.0f)
            verticalLineTo(9.0f)
            curveToRelative(0.0f, -0.55f, 0.45f, -1.0f, 1.0f, -1.0f)
            lineToRelative(0.0f, 0.0f)
            curveToRelative(0.55f, 0.0f, 1.0f, 0.45f, 1.0f, 1.0f)
            verticalLineToRelative(6.0f)
            curveTo(15.0f, 15.55f, 14.55f, 16.0f, 14.0f, 16.0f)
            close()
        }
    }
}

/** Material's rounded people alt icon: the camera in use by another app. */
internal val PeopleAltIcon: ImageVector by lazy {
    materialIcon("PeopleAlt") {
        materialPath(pathFillType = PathFillType.EvenOdd) {
            moveTo(16.67f, 13.13f)
            curveTo(18.04f, 14.06f, 19.0f, 15.32f, 19.0f, 17.0f)
            verticalLineToRelative(3.0f)
            horizontalLineToRelative(3.0f)
            curveToRelative(0.55f, 0.0f, 1.0f, -0.45f, 1.0f, -1.0f)
            verticalLineToRelative(-2.0f)
            curveTo(23.0f, 14.82f, 19.43f, 13.53f, 16.67f, 13.13f)
            close()
        }
        materialPath(pathFillType = PathFillType.EvenOdd) {
            moveTo(9.0f, 8.0f)
            moveToRelative(-4.0f, 0.0f)
            arcToRelative(4.0f, 4.0f, 0.0f, true, true, 8.0f, 0.0f)
            arcToRelative(4.0f, 4.0f, 0.0f, true, true, -8.0f, 0.0f)
        }
        materialPath(pathFillType = PathFillType.EvenOdd) {
            moveTo(15.0f, 12.0f)
            curveToRelative(2.21f, 0.0f, 4.0f, -1.79f, 4.0f, -4.0f)
            curveToRelative(0.0f, -2.21f, -1.79f, -4.0f, -4.0f, -4.0f)
            curveToRelative(-0.47f, 0.0f, -0.91f, 0.1f, -1.33f, 0.24f)
            curveTo(14.5f, 5.27f, 15.0f, 6.58f, 15.0f, 8.0f)
            reflectiveCurveToRelative(-0.5f, 2.73f, -1.33f, 3.76f)
            curveTo(14.09f, 11.9f, 14.53f, 12.0f, 15.0f, 12.0f)
            close()
        }
        materialPath(pathFillType = PathFillType.EvenOdd) {
            moveTo(9.0f, 13.0f)
            curveToRelative(-2.67f, 0.0f, -8.0f, 1.34f, -8.0f, 4.0f)
            verticalLineToRelative(2.0f)
            curveToRelative(0.0f, 0.55f, 0.45f, 1.0f, 1.0f, 1.0f)
            horizontalLineToRelative(14.0f)
            curveToRelative(0.55f, 0.0f, 1.0f, -0.45f, 1.0f, -1.0f)
            verticalLineToRelative(-2.0f)
            curveTo(17.0f, 14.34f, 11.67f, 13.0f, 9.0f, 13.0f)
            close()
        }
    }
}

/** Material's rounded splitscreen icon: the app beside another. */
internal val SplitscreenIcon: ImageVector by lazy {
    materialIcon("Splitscreen") {
        materialPath {
            moveTo(18.0f, 4.0f)
            verticalLineToRelative(5.0f)
            horizontalLineTo(6.0f)
            verticalLineTo(4.0f)
            horizontalLineTo(18.0f)
            close()
            moveTo(18.0f, 2.0f)
            horizontalLineTo(6.0f)
            curveTo(4.9f, 2.0f, 4.0f, 2.9f, 4.0f, 4.0f)
            verticalLineToRelative(5.0f)
            curveToRelative(0.0f, 1.1f, 0.9f, 2.0f, 2.0f, 2.0f)
            horizontalLineToRelative(12.0f)
            curveToRelative(1.1f, 0.0f, 2.0f, -0.9f, 2.0f, -2.0f)
            verticalLineTo(4.0f)
            curveTo(20.0f, 2.9f, 19.1f, 2.0f, 18.0f, 2.0f)
            close()
            moveTo(18.0f, 15.0f)
            verticalLineToRelative(5.0f)
            horizontalLineTo(6.0f)
            verticalLineToRelative(-5.0f)
            horizontalLineTo(18.0f)
            close()
            moveTo(18.0f, 13.0f)
            horizontalLineTo(6.0f)
            curveToRelative(-1.1f, 0.0f, -2.0f, 0.9f, -2.0f, 2.0f)
            verticalLineToRelative(5.0f)
            curveToRelative(0.0f, 1.1f, 0.9f, 2.0f, 2.0f, 2.0f)
            horizontalLineToRelative(12.0f)
            curveToRelative(1.1f, 0.0f, 2.0f, -0.9f, 2.0f, -2.0f)
            verticalLineToRelative(-5.0f)
            curveTo(20.0f, 13.9f, 19.1f, 13.0f, 18.0f, 13.0f)
            close()
        }
    }
}

/** Material's rounded device thermostat icon: the device too hot. */
internal val DeviceThermostatIcon: ImageVector by lazy {
    materialIcon("DeviceThermostat") {
        materialPath {
            moveTo(15.0f, 13.0f)
            verticalLineTo(5.0f)
            curveToRelative(0.0f, -1.66f, -1.34f, -3.0f, -3.0f, -3.0f)
            reflectiveCurveTo(9.0f, 3.34f, 9.0f, 5.0f)
            verticalLineToRelative(8.0f)
            curveToRelative(-1.21f, 0.91f, -2.0f, 2.37f, -2.0f, 4.0f)
            curveToRelative(0.0f, 2.76f, 2.24f, 5.0f, 5.0f, 5.0f)
            reflectiveCurveToRelative(5.0f, -2.24f, 5.0f, -5.0f)
            curveTo(17.0f, 15.37f, 16.21f, 13.91f, 15.0f, 13.0f)
            close()
            moveTo(11.0f, 11.0f)
            verticalLineTo(5.0f)
            curveToRelative(0.0f, -0.55f, 0.45f, -1.0f, 1.0f, -1.0f)
            reflectiveCurveToRelative(1.0f, 0.45f, 1.0f, 1.0f)
            verticalLineToRelative(1.0f)
            horizontalLineToRelative(-1.0f)
            verticalLineToRelative(1.0f)
            horizontalLineToRelative(1.0f)
            verticalLineToRelative(1.0f)
            verticalLineToRelative(1.0f)
            horizontalLineToRelative(-1.0f)
            verticalLineToRelative(1.0f)
            horizontalLineToRelative(1.0f)
            verticalLineToRelative(1.0f)
            horizontalLineTo(11.0f)
            close()
        }
    }
}

/** Material's rounded visibility off icon: no viewfinder showing the camera. */
internal val VisibilityOffIcon: ImageVector by lazy {
    materialIcon("VisibilityOff") {
        materialPath {
            moveTo(12.0f, 6.5f)
            curveToRelative(2.76f, 0.0f, 5.0f, 2.24f, 5.0f, 5.0f)
            curveToRelative(0.0f, 0.51f, -0.1f, 1.0f, -0.24f, 1.46f)
            lineToRelative(3.06f, 3.06f)
            curveToRelative(1.39f, -1.23f, 2.49f, -2.77f, 3.18f, -4.53f)
            curveTo(21.27f, 7.11f, 17.0f, 4.0f, 12.0f, 4.0f)
            curveToRelative(-1.27f, 0.0f, -2.49f, 0.2f, -3.64f, 0.57f)
            lineToRelative(2.17f, 2.17f)
            curveToRelative(0.47f, -0.14f, 0.96f, -0.24f, 1.47f, -0.24f)
            close()
            moveTo(2.71f, 3.16f)
            curveToRelative(-0.39f, 0.39f, -0.39f, 1.02f, 0.0f, 1.41f)
            lineToRelative(1.97f, 1.97f)
            curveTo(3.06f, 7.83f, 1.77f, 9.53f, 1.0f, 11.5f)
            curveTo(2.73f, 15.89f, 7.0f, 19.0f, 12.0f, 19.0f)
            curveToRelative(1.52f, 0.0f, 2.97f, -0.3f, 4.31f, -0.82f)
            lineToRelative(2.72f, 2.72f)
            curveToRelative(0.39f, 0.39f, 1.02f, 0.39f, 1.41f, 0.0f)
            curveToRelative(0.39f, -0.39f, 0.39f, -1.02f, 0.0f, -1.41f)
            lineTo(4.13f, 3.16f)
            curveToRelative(-0.39f, -0.39f, -1.03f, -0.39f, -1.42f, 0.0f)
            close()
            moveTo(12.0f, 16.5f)
            curveToRelative(-2.76f, 0.0f, -5.0f, -2.24f, -5.0f, -5.0f)
            curveToRelative(0.0f, -0.77f, 0.18f, -1.5f, 0.49f, -2.14f)
            lineToRelative(1.57f, 1.57f)
            curveToRelative(-0.03f, 0.18f, -0.06f, 0.37f, -0.06f, 0.57f)
            curveToRelative(0.0f, 1.66f, 1.34f, 3.0f, 3.0f, 3.0f)
            curveToRelative(0.2f, 0.0f, 0.38f, -0.03f, 0.57f, -0.07f)
            lineTo(14.14f, 16.0f)
            curveToRelative(-0.65f, 0.32f, -1.37f, 0.5f, -2.14f, 0.5f)
            close()
            moveTo(14.97f, 11.17f)
            curveToRelative(-0.15f, -1.4f, -1.25f, -2.49f, -2.64f, -2.64f)
            lineToRelative(2.64f, 2.64f)
            close()
        }
    }
}

/** Material's rounded usb off icon: the camera unplugged. */
internal val UsbOffIcon: ImageVector by lazy {
    materialIcon("UsbOff") {
        materialPath {
            moveTo(9.6f, 5.2f)
            lineToRelative(2.0f, -2.67f)
            curveToRelative(0.2f, -0.27f, 0.6f, -0.27f, 0.8f, 0.0f)
            lineToRelative(2.0f, 2.67f)
            curveTo(14.65f, 5.53f, 14.41f, 6.0f, 14.0f, 6.0f)
            horizontalLineToRelative(-1.0f)
            verticalLineToRelative(4.17f)
            lineToRelative(-2.0f, -2.0f)
            verticalLineTo(6.0f)
            horizontalLineToRelative(-1.0f)
            curveTo(9.59f, 6.0f, 9.35f, 5.53f, 9.6f, 5.2f)
            close()
            moveTo(15.5f, 12.0f)
            horizontalLineTo(16.0f)
            verticalLineToRelative(1.17f)
            lineToRelative(1.77f, 1.77f)
            curveTo(17.91f, 14.66f, 18.0f, 14.34f, 18.0f, 14.0f)
            verticalLineToRelative(-2.0f)
            horizontalLineToRelative(0.5f)
            curveToRelative(0.28f, 0.0f, 0.5f, -0.22f, 0.5f, -0.5f)
            verticalLineToRelative(-3.0f)
            curveTo(19.0f, 8.22f, 18.78f, 8.0f, 18.5f, 8.0f)
            horizontalLineToRelative(-3.0f)
            curveTo(15.22f, 8.0f, 15.0f, 8.22f, 15.0f, 8.5f)
            verticalLineToRelative(3.0f)
            curveTo(15.0f, 11.78f, 15.22f, 12.0f, 15.5f, 12.0f)
            close()
            moveTo(20.49f, 21.9f)
            lineTo(20.49f, 21.9f)
            curveToRelative(-0.39f, 0.39f, -1.02f, 0.39f, -1.41f, 0.0f)
            lineToRelative(-5.9f, -5.9f)
            horizontalLineTo(13.0f)
            verticalLineToRelative(2.28f)
            curveToRelative(0.6f, 0.34f, 1.0f, 0.98f, 1.0f, 1.72f)
            curveToRelative(0.0f, 1.2f, -1.07f, 2.16f, -2.31f, 1.98f)
            curveToRelative(-0.88f, -0.13f, -1.59f, -0.88f, -1.68f, -1.77f)
            curveToRelative(-0.08f, -0.83f, 0.33f, -1.55f, 0.99f, -1.93f)
            verticalLineTo(16.0f)
            horizontalLineTo(8.0f)
            curveToRelative(-1.1f, 0.0f, -2.0f, -0.9f, -2.0f, -2.0f)
            verticalLineToRelative(-2.28f)
            curveTo(5.4f, 11.38f, 5.0f, 10.74f, 5.0f, 10.0f)
            curveToRelative(0.0f, -0.59f, 0.26f, -1.13f, 0.68f, -1.5f)
            lineTo(2.1f, 4.93f)
            curveToRelative(-0.39f, -0.39f, -0.39f, -1.02f, 0.0f, -1.41f)
            curveToRelative(0.39f, -0.39f, 1.02f, -0.39f, 1.41f, 0.0f)
            lineToRelative(16.97f, 16.97f)
            curveTo(20.88f, 20.88f, 20.88f, 21.51f, 20.49f, 21.9f)
            close()
            moveTo(11.0f, 13.83f)
            lineToRelative(-2.51f, -2.51f)
            curveToRelative(-0.14f, 0.16f, -0.31f, 0.29f, -0.49f, 0.4f)
            verticalLineTo(14.0f)
            horizontalLineToRelative(3.0f)
            verticalLineTo(13.83f)
            close()
        }
    }
}

/** Material's rounded aspect ratio icon: a format the camera can't stream. */
internal val AspectRatioIcon: ImageVector by lazy {
    materialIcon("AspectRatio") {
        materialPath {
            moveTo(18.0f, 12.0f)
            curveToRelative(-0.55f, 0.0f, -1.0f, 0.45f, -1.0f, 1.0f)
            verticalLineToRelative(2.0f)
            horizontalLineToRelative(-2.0f)
            curveToRelative(-0.55f, 0.0f, -1.0f, 0.45f, -1.0f, 1.0f)
            reflectiveCurveToRelative(0.45f, 1.0f, 1.0f, 1.0f)
            horizontalLineToRelative(3.0f)
            curveToRelative(0.55f, 0.0f, 1.0f, -0.45f, 1.0f, -1.0f)
            verticalLineToRelative(-3.0f)
            curveToRelative(0.0f, -0.55f, -0.45f, -1.0f, -1.0f, -1.0f)
            close()
            moveTo(7.0f, 9.0f)
            horizontalLineToRelative(2.0f)
            curveToRelative(0.55f, 0.0f, 1.0f, -0.45f, 1.0f, -1.0f)
            reflectiveCurveToRelative(-0.45f, -1.0f, -1.0f, -1.0f)
            lineTo(6.0f, 7.0f)
            curveToRelative(-0.55f, 0.0f, -1.0f, 0.45f, -1.0f, 1.0f)
            verticalLineToRelative(3.0f)
            curveToRelative(0.0f, 0.55f, 0.45f, 1.0f, 1.0f, 1.0f)
            reflectiveCurveToRelative(1.0f, -0.45f, 1.0f, -1.0f)
            lineTo(7.0f, 9.0f)
            close()
            moveTo(21.0f, 3.0f)
            lineTo(3.0f, 3.0f)
            curveToRelative(-1.1f, 0.0f, -2.0f, 0.9f, -2.0f, 2.0f)
            verticalLineToRelative(14.0f)
            curveToRelative(0.0f, 1.1f, 0.9f, 2.0f, 2.0f, 2.0f)
            horizontalLineToRelative(18.0f)
            curveToRelative(1.1f, 0.0f, 2.0f, -0.9f, 2.0f, -2.0f)
            lineTo(23.0f, 5.0f)
            curveToRelative(0.0f, -1.1f, -0.9f, -2.0f, -2.0f, -2.0f)
            close()
            moveTo(20.0f, 19.01f)
            lineTo(4.0f, 19.01f)
            curveToRelative(-0.55f, 0.0f, -1.0f, -0.45f, -1.0f, -1.0f)
            lineTo(3.0f, 5.99f)
            curveToRelative(0.0f, -0.55f, 0.45f, -1.0f, 1.0f, -1.0f)
            horizontalLineToRelative(16.0f)
            curveToRelative(0.55f, 0.0f, 1.0f, 0.45f, 1.0f, 1.0f)
            verticalLineToRelative(12.02f)
            curveToRelative(0.0f, 0.55f, -0.45f, 1.0f, -1.0f, 1.0f)
            close()
        }
    }
}

/** Material's rounded error outline icon: a system error. */
internal val ErrorOutlineIcon: ImageVector by lazy {
    materialIcon("ErrorOutline") {
        materialPath {
            moveTo(12.0f, 7.0f)
            curveToRelative(0.55f, 0.0f, 1.0f, 0.45f, 1.0f, 1.0f)
            verticalLineToRelative(4.0f)
            curveToRelative(0.0f, 0.55f, -0.45f, 1.0f, -1.0f, 1.0f)
            reflectiveCurveToRelative(-1.0f, -0.45f, -1.0f, -1.0f)
            lineTo(11.0f, 8.0f)
            curveToRelative(0.0f, -0.55f, 0.45f, -1.0f, 1.0f, -1.0f)
            close()
            moveTo(11.99f, 2.0f)
            curveTo(6.47f, 2.0f, 2.0f, 6.48f, 2.0f, 12.0f)
            reflectiveCurveToRelative(4.47f, 10.0f, 9.99f, 10.0f)
            curveTo(17.52f, 22.0f, 22.0f, 17.52f, 22.0f, 12.0f)
            reflectiveCurveTo(17.52f, 2.0f, 11.99f, 2.0f)
            close()
            moveTo(12.0f, 20.0f)
            curveToRelative(-4.42f, 0.0f, -8.0f, -3.58f, -8.0f, -8.0f)
            reflectiveCurveToRelative(3.58f, -8.0f, 8.0f, -8.0f)
            reflectiveCurveToRelative(8.0f, 3.58f, 8.0f, 8.0f)
            reflectiveCurveToRelative(-3.58f, 8.0f, -8.0f, 8.0f)
            close()
            moveTo(13.0f, 17.0f)
            horizontalLineToRelative(-2.0f)
            verticalLineToRelative(-2.0f)
            horizontalLineToRelative(2.0f)
            verticalLineToRelative(2.0f)
            close()
        }
    }
}

/** Material's rounded grid on icon: the grid shown. */
internal val GridOnIcon: ImageVector by lazy {
    materialIcon("GridOn") {
        materialPath {
            moveTo(20.0f, 2.0f)
            lineTo(4.0f, 2.0f)
            curveToRelative(-1.1f, 0.0f, -2.0f, 0.9f, -2.0f, 2.0f)
            verticalLineToRelative(16.0f)
            curveToRelative(0.0f, 1.1f, 0.9f, 2.0f, 2.0f, 2.0f)
            horizontalLineToRelative(16.0f)
            curveToRelative(1.1f, 0.0f, 2.0f, -0.9f, 2.0f, -2.0f)
            lineTo(22.0f, 4.0f)
            curveToRelative(0.0f, -1.1f, -0.9f, -2.0f, -2.0f, -2.0f)
            close()
            moveTo(8.0f, 20.0f)
            lineTo(5.0f, 20.0f)
            curveToRelative(-0.55f, 0.0f, -1.0f, -0.45f, -1.0f, -1.0f)
            verticalLineToRelative(-3.0f)
            horizontalLineToRelative(4.0f)
            verticalLineToRelative(4.0f)
            close()
            moveTo(8.0f, 14.0f)
            lineTo(4.0f, 14.0f)
            verticalLineToRelative(-4.0f)
            horizontalLineToRelative(4.0f)
            verticalLineToRelative(4.0f)
            close()
            moveTo(8.0f, 8.0f)
            lineTo(4.0f, 8.0f)
            lineTo(4.0f, 5.0f)
            curveToRelative(0.0f, -0.55f, 0.45f, -1.0f, 1.0f, -1.0f)
            horizontalLineToRelative(3.0f)
            verticalLineToRelative(4.0f)
            close()
            moveTo(14.0f, 20.0f)
            horizontalLineToRelative(-4.0f)
            verticalLineToRelative(-4.0f)
            horizontalLineToRelative(4.0f)
            verticalLineToRelative(4.0f)
            close()
            moveTo(14.0f, 14.0f)
            horizontalLineToRelative(-4.0f)
            verticalLineToRelative(-4.0f)
            horizontalLineToRelative(4.0f)
            verticalLineToRelative(4.0f)
            close()
            moveTo(14.0f, 8.0f)
            horizontalLineToRelative(-4.0f)
            lineTo(10.0f, 4.0f)
            horizontalLineToRelative(4.0f)
            verticalLineToRelative(4.0f)
            close()
            moveTo(19.0f, 20.0f)
            horizontalLineToRelative(-3.0f)
            verticalLineToRelative(-4.0f)
            horizontalLineToRelative(4.0f)
            verticalLineToRelative(3.0f)
            curveToRelative(0.0f, 0.55f, -0.45f, 1.0f, -1.0f, 1.0f)
            close()
            moveTo(20.0f, 14.0f)
            horizontalLineToRelative(-4.0f)
            verticalLineToRelative(-4.0f)
            horizontalLineToRelative(4.0f)
            verticalLineToRelative(4.0f)
            close()
            moveTo(20.0f, 8.0f)
            horizontalLineToRelative(-4.0f)
            lineTo(16.0f, 4.0f)
            horizontalLineToRelative(3.0f)
            curveToRelative(0.55f, 0.0f, 1.0f, 0.45f, 1.0f, 1.0f)
            verticalLineToRelative(3.0f)
            close()
        }
    }
}

/** Material's rounded grid off icon: the grid hidden. */
internal val GridOffIcon: ImageVector by lazy {
    materialIcon("GridOff") {
        materialPath {
            moveTo(8.0f, 4.0f)
            verticalLineToRelative(0.89f)
            lineToRelative(2.0f, 2.0f)
            lineTo(10.0f, 4.0f)
            horizontalLineToRelative(4.0f)
            verticalLineToRelative(4.0f)
            horizontalLineToRelative(-2.89f)
            lineToRelative(2.0f, 2.0f)
            lineTo(14.0f, 10.0f)
            verticalLineToRelative(0.89f)
            lineToRelative(2.0f, 2.0f)
            lineTo(16.0f, 10.0f)
            horizontalLineToRelative(4.0f)
            verticalLineToRelative(4.0f)
            horizontalLineToRelative(-2.89f)
            lineToRelative(2.0f, 2.0f)
            lineTo(20.0f, 16.0f)
            verticalLineToRelative(0.89f)
            lineToRelative(2.0f, 2.0f)
            lineTo(22.0f, 4.0f)
            curveToRelative(0.0f, -1.1f, -0.9f, -2.0f, -2.0f, -2.0f)
            lineTo(5.11f, 2.0f)
            lineToRelative(2.0f, 2.0f)
            lineTo(8.0f, 4.0f)
            close()
            moveTo(16.0f, 4.0f)
            horizontalLineToRelative(3.0f)
            curveToRelative(0.55f, 0.0f, 1.0f, 0.45f, 1.0f, 1.0f)
            verticalLineToRelative(3.0f)
            horizontalLineToRelative(-4.0f)
            lineTo(16.0f, 4.0f)
            close()
            moveTo(22.16f, 21.88f)
            lineTo(2.12f, 1.84f)
            curveToRelative(-0.39f, -0.39f, -1.02f, -0.39f, -1.41f, 0.0f)
            curveToRelative(-0.39f, 0.39f, -0.39f, 1.02f, 0.0f, 1.41f)
            lineTo(2.0f, 4.55f)
            lineTo(2.0f, 20.0f)
            curveToRelative(0.0f, 1.1f, 0.9f, 2.0f, 2.0f, 2.0f)
            horizontalLineToRelative(15.45f)
            lineToRelative(1.3f, 1.3f)
            curveToRelative(0.39f, 0.39f, 1.02f, 0.39f, 1.41f, 0.0f)
            curveToRelative(0.39f, -0.39f, 0.39f, -1.03f, 0.0f, -1.42f)
            close()
            moveTo(10.0f, 12.55f)
            lineTo(11.45f, 14.0f)
            lineTo(10.0f, 14.0f)
            verticalLineToRelative(-1.45f)
            close()
            moveTo(4.0f, 6.55f)
            lineTo(5.45f, 8.0f)
            lineTo(4.0f, 8.0f)
            lineTo(4.0f, 6.55f)
            close()
            moveTo(8.0f, 20.0f)
            lineTo(5.0f, 20.0f)
            curveToRelative(-0.55f, 0.0f, -1.0f, -0.45f, -1.0f, -1.0f)
            verticalLineToRelative(-3.0f)
            horizontalLineToRelative(4.0f)
            verticalLineToRelative(4.0f)
            close()
            moveTo(8.0f, 14.0f)
            lineTo(4.0f, 14.0f)
            verticalLineToRelative(-4.0f)
            horizontalLineToRelative(3.45f)
            lineToRelative(0.55f, 0.55f)
            lineTo(8.0f, 14.0f)
            close()
            moveTo(14.0f, 20.0f)
            horizontalLineToRelative(-4.0f)
            verticalLineToRelative(-4.0f)
            horizontalLineToRelative(3.45f)
            lineToRelative(0.55f, 0.55f)
            lineTo(14.0f, 20.0f)
            close()
            moveTo(16.0f, 20.0f)
            verticalLineToRelative(-1.45f)
            lineTo(17.45f, 20.0f)
            lineTo(16.0f, 20.0f)
            close()
        }
    }
}
