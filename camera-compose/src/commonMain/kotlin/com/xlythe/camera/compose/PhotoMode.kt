package com.xlythe.camera.compose

/**
 * A way of taking pictures that processes them, as a camera app's modes do, which
 * [CameraSession.setPhotoMode] turns on. Every platform processes them the same way, so a mode's
 * pictures look alike on each; Android uses the phone maker's own processing where the camera
 * has it.
 *
 * A mode that combines frames takes a short burst for each picture, so the camera should be held
 * still until [CameraSession.takePicture] returns.
 */
public enum class PhotoMode {
    /**
     * Takes a short burst, lines its frames up and averages them, which cuts the noise, and
     * brightens the result, for a dark scene.
     */
    NIGHT,

    /**
     * Takes a short burst, lines its frames up and averages them, and lifts the shadows of a
     * contrasty or dim scene while keeping its highlights and the detail in each, so the picture
     * is never darker than one taken without it.
     */
    HDR,

    /**
     * Takes a short burst and picks night for a dark scene, HDR for a contrasty one, or neither,
     * still averaging the frames, and retouches the faces of a portrait.
     */
    AUTO,

    /** Smooths the skin of the faces in the picture. */
    FACE_RETOUCH,

    /** Keeps the subject sharp and blurs what is behind them, as a portrait mode does. */
    BACKGROUND_BLUR,
}
