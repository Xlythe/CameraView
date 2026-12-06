package com.xlythe.view.camera;

import android.media.AudioRecord;
import android.media.MediaRecorder;
import android.media.MicrophoneDirection;
import android.util.Log;

import androidx.annotation.NonNull;
import androidx.annotation.RequiresApi;
import androidx.annotation.RestrictTo;

/**
 * Points a recorder's microphone the way the app chose, as
 * {@link CameraView#setMicrophoneDirection} says. The way the camera faces asks nothing of the
 * platform, so the recorder listens exactly as it always has.
 *
 * @hide
 */
@RestrictTo(RestrictTo.Scope.LIBRARY)
@RequiresApi(29)
public final class MicrophoneDirections {
    private static final String TAG = CameraView.class.getSimpleName();

    private MicrophoneDirections() {}

    /** The platform's direction for one of CameraView's. */
    static int platform(@CameraView.MicrophoneDirection int direction) {
        switch (direction) {
            case CameraView.MICROPHONE_DIRECTION_TOWARDS_USER:
                return MicrophoneDirection.MIC_DIRECTION_TOWARDS_USER;
            case CameraView.MICROPHONE_DIRECTION_AWAY_FROM_USER:
                return MicrophoneDirection.MIC_DIRECTION_AWAY_FROM_USER;
            case CameraView.MICROPHONE_DIRECTION_CAMERA:
            default:
                return MicrophoneDirection.MIC_DIRECTION_UNSPECIFIED;
        }
    }

    /** Points a MediaRecorder's microphone, after its audio source is set. */
    public static void choose(@NonNull MediaRecorder recorder,
            @CameraView.MicrophoneDirection int direction) {
        if (direction != CameraView.MICROPHONE_DIRECTION_CAMERA
                && !recorder.setPreferredMicrophoneDirection(platform(direction))) {
            Log.w(TAG, "The microphone direction " + direction + " was refused");
        }
    }

    /** Points an AudioRecord's microphone, before it starts recording. */
    public static void choose(@NonNull AudioRecord record,
            @CameraView.MicrophoneDirection int direction) {
        if (direction != CameraView.MICROPHONE_DIRECTION_CAMERA
                && !record.setPreferredMicrophoneDirection(platform(direction))) {
            Log.w(TAG, "The microphone direction " + direction + " was refused");
        }
    }
}
