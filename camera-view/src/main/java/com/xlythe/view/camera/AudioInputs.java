package com.xlythe.view.camera;

import android.content.Context;
import android.media.AudioDeviceInfo;
import android.media.AudioManager;

import androidx.annotation.MainThread;
import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import androidx.annotation.RequiresApi;
import androidx.annotation.VisibleForTesting;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

/** The sound inputs a recording can be made from. */
@RequiresApi(23)
final class AudioInputs {
    /** The type of an echo reference, which hears the device's own speaker; API 31's constant. */
    private static final int TYPE_ECHO_REFERENCE = 28;

    private AudioInputs() {}

    /** Every input that hears the world, as the device lists them. */
    @MainThread
    @NonNull
    static List<AudioDeviceInfo> list(@NonNull Context context) {
        AudioManager audio = (AudioManager) context.getSystemService(Context.AUDIO_SERVICE);
        if (audio == null) {
            return Collections.emptyList();
        }
        List<AudioDeviceInfo> inputs = new ArrayList<>();
        for (AudioDeviceInfo device : audio.getDevices(AudioManager.GET_DEVICES_INPUTS)) {
            if (hearsTheWorld(device.getType())) {
                inputs.add(device);
            }
        }
        return Collections.unmodifiableList(inputs);
    }

    /** The input with this id among those listed, or null if it has gone. */
    @MainThread
    @Nullable
    static AudioDeviceInfo find(@NonNull Context context, int id) {
        for (AudioDeviceInfo input : list(context)) {
            if (input.getId() == id) {
                return input;
            }
        }
        return null;
    }

    /**
     * Whether an input of this type records the world rather than a call, a radio or a TV
     * tuner, the device's own output, or its speaker's echo.
     */
    @VisibleForTesting
    static boolean hearsTheWorld(int type) {
        switch (type) {
            case AudioDeviceInfo.TYPE_TELEPHONY:
            case AudioDeviceInfo.TYPE_FM_TUNER:
            case AudioDeviceInfo.TYPE_TV_TUNER:
            case AudioDeviceInfo.TYPE_REMOTE_SUBMIX:
            case TYPE_ECHO_REFERENCE:
                return false;
            default:
                return true;
        }
    }
}
