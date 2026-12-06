package com.xlythe.sample.camera;

import android.net.Uri;
import android.os.Bundle;
import android.view.LayoutInflater;
import android.view.View;
import android.view.ViewGroup;
import android.widget.Toast;

import androidx.annotation.MainThread;
import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import androidx.core.view.ViewCompat;
import androidx.core.view.WindowInsetsCompat;

import com.xlythe.fragment.camera.CameraFragment;

/**
 * The chat's camera, which opens where the keyboard was. A tap takes a photo and a hold records
 * a video of up to ten seconds; either waits in the preview to be sent or thrown away. A sent
 * capture goes back to the chat as {@link #RESULT_CAPTURE}.
 *
 * <p>CameraFragment does the rest: it asks for what the camera needs, binds the shutter, the
 * lens, the send and cancel buttons and the recording's progress, and files each capture in the
 * gallery.</p>
 */
public class ChatCameraFragment extends CameraFragment {
    /** The fragment result a sent capture comes back as. */
    static final String RESULT_CAPTURE = "chat_capture";

    /** The sent capture's uri, in {@link #RESULT_CAPTURE}. */
    static final String EXTRA_URI = "uri";

    /** Whether the sent capture is a video, in {@link #RESULT_CAPTURE}. */
    static final String EXTRA_VIDEO = "video";

    /** The longest video, since a chat's videos are short. */
    private static final long MAX_VIDEO_DURATION_MILLIS = 10_000;

    @Override
    public View onCreateView(@NonNull LayoutInflater inflater, @Nullable ViewGroup container,
            @Nullable Bundle savedInstanceState) {
        return inflater.inflate(R.layout.fragment_chat_camera, container, false);
    }

    @Override
    public void onViewCreated(@NonNull View view, @Nullable Bundle savedInstanceState) {
        super.onViewCreated(view, savedInstanceState);
        setMaxVideoDuration(MAX_VIDEO_DURATION_MILLIS);
        // The panel's black reaches under the navigation bar, as the keyboard does; the camera
        // and its controls stay above it.
        ViewCompat.setOnApplyWindowInsetsListener(view, (v, insets) -> {
            v.setPadding(0, 0, 0,
                    insets.getInsets(WindowInsetsCompat.Type.navigationBars()).bottom);
            return insets;
        });
    }

    @Override
    protected void onRecordStart() {
        showRecording(true);
    }

    @Override
    protected void onRecordStop() {
        showRecording(false);
    }

    /** Called once a sent photo is filed in the gallery. */
    @Override
    public void onImageSaved(@NonNull Uri uri) {
        send(uri, false);
    }

    /** Called once a sent video is filed in the gallery. */
    @Override
    public void onVideoSaved(@NonNull Uri uri) {
        send(uri, true);
    }

    @Override
    public void onFailure() {
        if (getContext() != null) {
            Toast.makeText(getContext(), R.string.camera_failed, Toast.LENGTH_SHORT).show();
        }
    }

    /** Turns the shutter red while a hold records, and white again once it's let go. */
    @MainThread
    private void showRecording(boolean recording) {
        View view = getView();
        if (view != null) {
            view.findViewById(com.xlythe.view.camera.R.id.capture).setActivated(recording);
        }
    }

    /** Hands a sent capture to the chat. */
    @MainThread
    private void send(@NonNull Uri uri, boolean video) {
        Bundle capture = new Bundle();
        capture.putString(EXTRA_URI, uri.toString());
        capture.putBoolean(EXTRA_VIDEO, video);
        getParentFragmentManager().setFragmentResult(RESULT_CAPTURE, capture);
    }
}
