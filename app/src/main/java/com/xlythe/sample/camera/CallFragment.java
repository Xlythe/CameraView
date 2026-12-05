package com.xlythe.sample.camera;

import android.Manifest;
import android.content.Context;
import android.content.pm.PackageManager;
import android.os.Build;
import android.os.Bundle;
import android.os.LocaleList;
import android.view.LayoutInflater;
import android.view.View;
import android.view.ViewGroup;
import android.widget.ImageButton;
import android.widget.TextView;
import android.widget.Toast;

import androidx.annotation.MainThread;
import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import androidx.core.content.ContextCompat;
import androidx.core.graphics.Insets;
import androidx.core.view.ViewCompat;
import androidx.core.view.WindowInsetsCompat;
import androidx.navigation.fragment.NavHostFragment;

import com.xlythe.fragment.camera.CameraFragment;
import com.xlythe.view.camera.CameraView;
import com.xlythe.view.camera.VideoStream;
import com.xlythe.view.camera.VideoView;
import com.xlythe.view.camera.caption.LiveCaption;
import com.xlythe.view.camera.caption.LiveCaptions;

import java.util.LinkedHashMap;
import java.util.Map;

/**
 * A video call. CameraFragment opens the front camera and asks for the camera and microphone;
 * this sends what the camera sees and hears as a stream, and plays the far side's.
 *
 * <p>There is no second phone here, so the far side is the stream this phone sends, played back
 * on itself. A real call sends the stream's bytes over its own connection and plays the other
 * phone's in the same {@link VideoView}. Its sound comes back out of this phone's speaker, which
 * is the loop echo cancellation is for.</p>
 */
public class CallFragment extends CameraFragment {
    /** How many lines of captions show at once. */
    private static final int CAPTION_LINES = 2;

    /** The camera, which streams. */
    private CameraView mCameraView;

    /** The far side of the call. */
    private VideoView mFarSide;

    /** Mutes the microphone, and unmutes it. */
    private ImageButton mMute;

    /** Turns captions on and off. */
    private ImageButton mCaptionsButton;

    /** The latest lines of captions. */
    private TextView mCaptions;

    /** Whether the far side hears nothing. */
    private boolean mMuted;

    /** Captions what the microphone hears while they're on, or null. */
    @Nullable
    private LiveCaptions mLiveCaptions;

    /** The latest report of each line of captions, by index, oldest first. */
    private final Map<Integer, LiveCaption> mCaptionLines = new LinkedHashMap<>();

    @Override
    public View onCreateView(@NonNull LayoutInflater inflater, @Nullable ViewGroup container,
            @Nullable Bundle savedInstanceState) {
        return inflater.inflate(R.layout.fragment_call, container, false);
    }

    @Override
    public void onViewCreated(@NonNull View view, @Nullable Bundle savedInstanceState) {
        super.onViewCreated(view, savedInstanceState);
        mCameraView = view.findViewById(R.id.camera);
        mFarSide = view.findViewById(R.id.far_side);
        mMute = view.findViewById(R.id.mute);
        mCaptionsButton = view.findViewById(R.id.captions_button);
        mCaptions = view.findViewById(R.id.captions);

        mMute.setOnClickListener(v -> {
            mMuted = !mMuted;
            showMuted();
            sendStream();
        });
        mCaptionsButton.setVisibility(
                LiveCaptions.isSupported(requireContext()) ? View.VISIBLE : View.GONE);
        mCaptionsButton.setOnClickListener(v -> setCaptioning(mLiveCaptions == null));
        view.findViewById(R.id.hang_up).setOnClickListener(v ->
                NavHostFragment.findNavController(this).navigateUp());

        // The far side runs under the system bars; the controls stay clear of them.
        View controls = view.findViewById(R.id.call_controls);
        int padding = controls.getPaddingLeft();
        ViewCompat.setOnApplyWindowInsetsListener(controls, (v, windowInsets) -> {
            Insets insets = windowInsets.getInsets(WindowInsetsCompat.Type.systemBars()
                    | WindowInsetsCompat.Type.displayCutout());
            v.setPadding(padding + insets.left, padding + insets.top,
                    padding + insets.right, padding + insets.bottom);
            return windowInsets;
        });
        showMuted();
    }

    @Override
    public void onCameraOpened() {
        super.onCameraOpened();
        sendStream();
    }

    @Override
    protected void onToggle() {
        super.onToggle();
        // The stream comes from the lens in use, so the other lens starts a new one.
        sendStream();
    }

    @Override
    public void onCameraClosed() {
        super.onCameraClosed();
        closeStream();
    }

    @Override
    public void onDestroyView() {
        setCaptioning(false);
        closeStream();
        super.onDestroyView();
    }

    /**
     * Sends a new stream, as a call sends its own: compressed for what the far side plays, with
     * the microphone's echo, noise and level dealt with.
     */
    @MainThread
    private void sendStream() {
        Context context = requireContext();
        // CameraFragment showed the call once both were granted, but either can be revoked while
        // the app is in the background.
        if (Build.VERSION.SDK_INT < 18 || !mCameraView.isOpen()
                || ContextCompat.checkSelfPermission(context, Manifest.permission.CAMERA)
                        != PackageManager.PERMISSION_GRANTED
                || ContextCompat.checkSelfPermission(context, Manifest.permission.RECORD_AUDIO)
                        != PackageManager.PERMISSION_GRANTED) {
            return;
        }
        closeStream();
        VideoStream stream = mCameraView.stream(new VideoStream.Params.Builder()
                // The far side's capabilities; here, this phone's own.
                .setPlaybackCapabilities(VideoStream.getPlaybackCapabilities())
                // A running stream can't be muted yet (#414), so muting sends a new one without
                // sound.
                .setAudioEnabled(!mMuted)
                .setEchoCancellationEnabled(true)
                .setNoiseSuppressionEnabled(true)
                .setAutomaticGainControlEnabled(true)
                .build());
        mFarSide.setStream(stream);
        mFarSide.play();
    }

    /** Ends the stream, if one is running. */
    @MainThread
    private void closeStream() {
        VideoStream stream = mFarSide == null ? null : mFarSide.getStream();
        if (stream != null) {
            stream.close();
        }
    }

    /** Shows whether the far side hears the microphone. */
    @MainThread
    private void showMuted() {
        mMute.setActivated(mMuted);
        mMute.setImageResource(mMuted ? R.drawable.ic_mic_off : R.drawable.ic_mic);
        mMute.setContentDescription(getString(mMuted ? R.string.call_unmute : R.string.call_mute));
    }

    /**
     * Captions what the microphone hears, as a call captions its near side. Someone with a second
     * language set on the phone sees each line translated into it.
     */
    @MainThread
    private void setCaptioning(boolean on) {
        if (mLiveCaptions != null) {
            mLiveCaptions.stop();
            mLiveCaptions = null;
        }
        mCaptionLines.clear();
        mCaptions.setText(null);
        // Shown once something is said.
        mCaptions.setVisibility(View.GONE);
        mCaptionsButton.setActivated(on);
        mCaptionsButton.setImageResource(on
                ? R.drawable.ic_closed_caption : R.drawable.ic_closed_caption_off);
        mCaptionsButton.setContentDescription(getString(on
                ? R.string.call_captions_off : R.string.call_captions_on));
        if (!on || ContextCompat.checkSelfPermission(requireContext(),
                Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            return;
        }
        mLiveCaptions = new LiveCaptions(requireContext());
        if (Build.VERSION.SDK_INT >= 31 && LocaleList.getDefault().size() > 1) {
            mLiveCaptions.setTranslationLanguage(LocaleList.getDefault().get(1));
        }
        mLiveCaptions.setOnLiveCaptionListener(new LiveCaptions.OnLiveCaptionListener() {
            @Override
            public void onLiveCaption(@NonNull LiveCaption caption) {
                // A line is reported again as more is heard and when its translation arrives,
                // so it replaces the line with its index rather than adding one.
                mCaptionLines.put(caption.getIndex(), caption);
                while (mCaptionLines.size() > CAPTION_LINES) {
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
                mCaptions.setText(text.toString().trim());
                mCaptions.setVisibility(View.VISIBLE);
            }

            @Override
            public void onFailed(int error) {
                setCaptioning(false);
                Toast.makeText(requireContext(), R.string.call_captions_failed,
                        Toast.LENGTH_SHORT).show();
            }
        });
        mLiveCaptions.start();
    }
}
