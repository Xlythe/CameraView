package com.xlythe.view.camera;

import android.Manifest;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;

/**
 * Why a picture or a recording failed, in the terms an app acts on. Every backend reports its
 * failures as one of these, so an app handles the same error the same way on every device.
 *
 * <ul>
 *   <li>{@link UnsupportedFeature}: this camera cannot do what was asked with its current
 *   settings, such as a RAW picture from a camera without RAW, or a picture during a recording on
 *   a camera that cannot take one beside it.</li>
 *   <li>{@link StorageFull}: there is no room left to write the capture.</li>
 *   <li>{@link CameraDisconnected}: the camera went away during the capture.</li>
 *   <li>{@link PermissionDenied}: a permission the capture needs is missing; it names which.</li>
 *   <li>{@link CameraBusy}: another app holds the camera.</li>
 *   <li>{@link Cancelled}: the capture was called off: by a newer request, by rejecting it at
 *   confirmation, by the camera closing or not being open yet, or because the camera was busy
 *   with another of the app's own captures, as a double tap of the shutter is. Nothing needs
 *   saying to the user.</li>
 *   <li>{@link Unknown}: anything else, with the underlying cause where there is one.</li>
 * </ul>
 *
 * <p>An error is an {@link Exception}, so it carries a message for the log and the cause it was
 * mapped from, and it can be thrown or wrapped where an app's own error handling wants one. It is
 * reported, never thrown, by the library.</p>
 *
 * @see CaptureResult.Failure
 */
public abstract sealed class CameraError extends Exception permits CameraError.UnsupportedFeature,
        CameraError.StorageFull, CameraError.CameraDisconnected, CameraError.PermissionDenied,
        CameraError.CameraBusy, CameraError.Cancelled, CameraError.Unknown {
    CameraError(@NonNull String message, @Nullable Throwable cause) {
        super(message, cause);
    }

    /** This camera cannot do what was asked, with its current settings. */
    public static final class UnsupportedFeature extends CameraError {
        public UnsupportedFeature(@NonNull String message) {
            this(message, null);
        }

        public UnsupportedFeature(@NonNull String message, @Nullable Throwable cause) {
            super(message, cause);
        }
    }

    /** There is no room left on the device to write the capture. */
    public static final class StorageFull extends CameraError {
        public StorageFull(@NonNull String message) {
            this(message, null);
        }

        public StorageFull(@NonNull String message, @Nullable Throwable cause) {
            super(message, cause);
        }
    }

    /** The camera went away during the capture: its service died, or the device was lost. */
    public static final class CameraDisconnected extends CameraError {
        public CameraDisconnected(@NonNull String message) {
            this(message, null);
        }

        public CameraDisconnected(@NonNull String message, @Nullable Throwable cause) {
            super(message, cause);
        }
    }

    /**
     * A permission the capture needs has not been granted: {@link Manifest.permission#CAMERA} for
     * any capture, {@link Manifest.permission#RECORD_AUDIO} for a recording, and below API 29
     * {@link Manifest.permission#WRITE_EXTERNAL_STORAGE} for a capture filed in the gallery.
     */
    public static final class PermissionDenied extends CameraError {
        /** The permission that is missing, such as {@link Manifest.permission#CAMERA}. */
        @NonNull private final String mPermission;

        public PermissionDenied(@NonNull String permission) {
            this(permission, null);
        }

        public PermissionDenied(@NonNull String permission, @Nullable Throwable cause) {
            super(permission + " is not granted", cause);
            mPermission = permission;
        }

        /** The permission to ask for, such as {@link Manifest.permission#CAMERA}. */
        @NonNull
        public String getPermission() {
            return mPermission;
        }
    }

    /** Another app holds the camera, or holds as many cameras as the device can open at once. */
    public static final class CameraBusy extends CameraError {
        public CameraBusy(@NonNull String message) {
            this(message, null);
        }

        public CameraBusy(@NonNull String message, @Nullable Throwable cause) {
            super(message, cause);
        }
    }

    /**
     * The capture was called off: a newer request replaced it, it was rejected at confirmation,
     * the camera closed under it or was not open yet, or the camera was busy with another of the
     * app's own pictures, recordings or bursts.
     */
    public static final class Cancelled extends CameraError {
        public Cancelled(@NonNull String message) {
            this(message, null);
        }

        public Cancelled(@NonNull String message, @Nullable Throwable cause) {
            super(message, cause);
        }
    }

    /** A failure none of the others describe. {@link #getCause()} has the throwable, if any. */
    public static final class Unknown extends CameraError {
        public Unknown(@NonNull String message) {
            this(message, null);
        }

        public Unknown(@NonNull String message, @Nullable Throwable cause) {
            super(message, cause);
        }
    }
}
