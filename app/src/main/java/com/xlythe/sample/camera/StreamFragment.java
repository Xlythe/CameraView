package com.xlythe.sample.camera;

import static com.xlythe.sample.camera.MainActivity.TAG;

import android.Manifest;
import android.annotation.SuppressLint;
import android.content.pm.PackageManager;
import android.os.Build;
import android.net.Uri;
import android.os.Bundle;
import android.os.LocaleList;
import android.util.Log;
import android.view.LayoutInflater;
import android.view.View;
import android.view.ViewGroup;
import android.widget.CompoundButton;
import android.widget.TextView;
import android.widget.Toast;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import androidx.core.content.ContextCompat;

import com.xlythe.fragment.camera.CameraFragment;
import com.xlythe.view.camera.CameraView;
import com.xlythe.view.camera.VideoStream;
import com.xlythe.view.camera.VideoView;
import com.xlythe.view.camera.caption.LiveCaption;
import com.xlythe.view.camera.caption.LiveCaptions;

import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Objects;

/**
 * StreamFragment demonstrates how to capture live video streams from CameraView.
 * It pipes the live camera feed directly into a secondary VideoView for real-time rendering or processing.
 */
public class StreamFragment extends CameraFragment {
    private CameraView mCameraView;
    private VideoView mViewStreamView;

    /** Captions what the microphone hears while the CC box is checked, or null. */
    @Nullable
    private LiveCaptions mLiveCaptions;

    /** Shows the latest lines of captions. */
    private TextView mCaptionText;

    /** The latest report of each line, by index, oldest first. */
    private final Map<Integer, LiveCaption> mCaptionLines = new LinkedHashMap<>();

    /** The pitch the chipmunk toggle raises the voice to: a fifth up. */
    private static final float CHIPMUNK_PITCH = 1.5f;

    @Override
    public View onCreateView(@NonNull LayoutInflater inflater, @Nullable ViewGroup container, @Nullable Bundle savedInstanceState) {
        View view = inflater.inflate(R.layout.fragment_stream, container, false);

        mCameraView = view.findViewById(R.id.camera);
        mViewStreamView = view.findViewById(R.id.video_stream);
        mCaptionText = view.findViewById(R.id.live_caption_text);
        CompoundButton captions = view.findViewById(R.id.live_captions);
        captions.setVisibility(LiveCaptions.isSupported(requireContext()) ? View.VISIBLE : View.GONE);
        captions.setOnCheckedChangeListener((button, checked) -> setCaptioning(checked));
        // The voice is the camera's, set once for the one microphone; a stream takes it as it
        // starts, so the stream starts again to send it.
        CompoundButton robot = view.findViewById(R.id.robot_voice);
        robot.setChecked(mCameraView.getVoice() == CameraView.VOICE_ROBOT);
        robot.setOnCheckedChangeListener((button, checked) -> {
            mCameraView.setVoice(checked ? CameraView.VOICE_ROBOT : CameraView.VOICE_NONE);
            restartStream();
        });
        CompoundButton chipmunk = view.findViewById(R.id.chipmunk_voice);
        chipmunk.setChecked(mCameraView.getPitch() == CHIPMUNK_PITCH);
        chipmunk.setOnCheckedChangeListener((button, checked) -> {
            mCameraView.setPitch(checked ? CHIPMUNK_PITCH : 1f);
            restartStream();
        });

        return view;
    }

    /**
     * Triggered when the camera successfully opens and begins previewing.
     * We access mCameraView.stream() to get an InputStream of the live frames and pass it to VideoView.
     */
    @SuppressLint({"CheckResult", "MissingPermission"})
    @Override
    public void onCameraOpened() {
        if (Build.VERSION.SDK_INT < 18) {
            return;
        }

        // Connect the live camera stream to the picture-in-picture video view.
        mViewStreamView.setStream(mCameraView.stream(streamParams()));
        mViewStreamView.play();
    }

    /**
     * The stream this demo sends.
     *
     * <p>The picture-in-picture view plays it on this same device, so this device's capabilities
     * are the receiver's; a stream to another device would carry that device's instead, sent over
     * however the app asks it to start. The microphone's audio also comes back out of this
     * device's own speaker, which is exactly the loop echo cancellation is for.</p>
     */
    private VideoStream.Params streamParams() {
        return new VideoStream.Params.Builder()
                .setPlaybackCapabilities(VideoStream.getPlaybackCapabilities())
                .setEchoCancellationEnabled(true)
                .setNoiseSuppressionEnabled(true)
                .setAutomaticGainControlEnabled(true)
                .build();
    }

    /** Sends the stream with the voice and pitch now chosen, starting it again if it is running. */
    private void restartStream() {
        if (!mCameraView.isOpen()
                || ContextCompat.checkSelfPermission(requireContext(), Manifest.permission.CAMERA)
                        != PackageManager.PERMISSION_GRANTED
                || ContextCompat.checkSelfPermission(requireContext(),
                        Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            return;
        }
        if (mViewStreamView.hasStream()) {
            Objects.requireNonNull(mViewStreamView.getStream()).close();
        }
        mViewStreamView.setStream(mCameraView.stream(streamParams()));
        if (!mViewStreamView.play()) {
            Log.w(TAG, "The stream did not play with its new voice");
        }
    }

    /**
     * Triggered when toggling between front and rear cameras.
     * We refresh the video stream to ensure seamless continuity of the live feed.
     */
    @SuppressLint({"CheckResult", "MissingPermission"})
    @Override
    protected void onToggle() {
        if (Build.VERSION.SDK_INT < 18) {
            return;
        }

        mViewStreamView.setStream(mCameraView.stream(streamParams()));
        mViewStreamView.play();
    }

    /**
     * Triggered when the camera closes.
     * We ensure the active stream is properly closed to avoid resource leaks.
     */
    @Override
    public void onCameraClosed() {
        if (Build.VERSION.SDK_INT < 18) {
            return;
        }

        if (mViewStreamView.hasStream()) {
            Objects.requireNonNull(mViewStreamView.getStream()).close();
        }
    }

    @Override
    public void onImageSaved(@NonNull Uri uri) {
        report("Picture saved to " + uri);
    }

    @Override
    public void onVideoSaved(@NonNull Uri uri) {
        report("Video saved to " + uri);
    }

    @Override
    protected void onRecordStart() {
        report("Recording");
    }

    @Override
    public void onFailure() {
       report("Failure");
    }

    private void report(String msg) {
        Log.d(TAG, msg);
        Toast.makeText(getContext(), msg, Toast.LENGTH_SHORT).show();
    }

    @Override
    public void onDestroyView() {
        setCaptioning(false);
        super.onDestroyView();
    }

    /**
     * Captions what the microphone hears, as a call would caption its near side. Someone with a
     * second language set on the device sees each line translated into it.
     */
    private void setCaptioning(boolean on) {
        if (mLiveCaptions != null) {
            mLiveCaptions.stop();
            mLiveCaptions = null;
        }
        mCaptionLines.clear();
        mCaptionText.setText(null);
        mCaptionText.setVisibility(on ? View.VISIBLE : View.GONE);
        if (!on) {
            return;
        }
        mLiveCaptions = new LiveCaptions(requireContext());
        if (Build.VERSION.SDK_INT >= 31 && LocaleList.getDefault().size() > 1) {
            mLiveCaptions.setTranslationLanguage(LocaleList.getDefault().get(1));
        }
        mLiveCaptions.setOnLiveCaptionListener(new LiveCaptions.OnLiveCaptionListener() {
            @Override
            public void onLiveCaption(@NonNull LiveCaption caption) {
                // A line is reported again as more is heard and when its translation arrives, so
                // it replaces the line with its index rather than adding one.
                mCaptionLines.put(caption.getIndex(), caption);
                while (mCaptionLines.size() > 2) {
                    mCaptionLines.remove(mCaptionLines.keySet().iterator().next());
                }
                StringBuilder text = new StringBuilder();
                for (LiveCaption line : mCaptionLines.values()) {
                    text.append(line.getText());
                    if (line.getTranslation() != null) {
                        text.append('\n').append(line.getTranslation());
                    }
                    text.append('\n');
                }
                mCaptionText.setText(text.toString().trim());
            }

            @Override
            public void onFailed(int error) {
                report("Captions stopped: error " + error);
            }
        });
        // The stream holds the microphone already, so this is granted whenever the camera is open.
        if (ContextCompat.checkSelfPermission(requireContext(), Manifest.permission.RECORD_AUDIO)
                == PackageManager.PERMISSION_GRANTED) {
            mLiveCaptions.start();
        }
    }
}
