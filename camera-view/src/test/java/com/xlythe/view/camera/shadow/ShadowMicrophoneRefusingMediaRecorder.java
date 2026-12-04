package com.xlythe.view.camera.shadow;

import android.media.MediaRecorder;

import org.robolectric.annotation.Implementation;
import org.robolectric.annotation.Implements;
import org.robolectric.shadows.ShadowMediaRecorder;

/**
 * A recorder that refuses the microphone, as MediaRecorder does for an app without
 * RECORD_AUDIO: setAudioSource throws, with the message the platform's own native code uses.
 */
@Implements(MediaRecorder.class)
public class ShadowMicrophoneRefusingMediaRecorder extends ShadowMediaRecorder {
    @Implementation
    @Override
    protected void setAudioSource(int audioSource) {
        throw new RuntimeException("setAudioSource failed.");
    }
}
