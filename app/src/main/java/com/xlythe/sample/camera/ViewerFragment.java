package com.xlythe.sample.camera;

import android.Manifest;
import android.content.pm.PackageManager;
import android.content.res.Resources;
import android.location.Location;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.Environment;
import android.util.Log;
import android.text.TextUtils;
import android.text.format.DateFormat;
import android.view.LayoutInflater;
import android.view.Menu;
import android.view.MenuInflater;
import android.view.MenuItem;
import android.view.View;
import android.view.ViewGroup;
import android.widget.ImageView;
import android.widget.ProgressBar;
import android.widget.TextView;

import androidx.activity.result.ActivityResultLauncher;
import androidx.activity.result.contract.ActivityResultContracts;
import androidx.annotation.MainThread;
import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import androidx.annotation.VisibleForTesting;
import androidx.core.content.ContextCompat;
import androidx.core.os.BundleCompat;
import androidx.core.view.MenuProvider;
import androidx.fragment.app.Fragment;
import androidx.lifecycle.Lifecycle;
import androidx.navigation.fragment.NavHostFragment;

import com.xlythe.view.camera.MediaTags;
import com.xlythe.view.camera.caption.CaptionFormat;
import com.xlythe.view.camera.caption.Captions;
import com.xlythe.view.camera.caption.SpeechTranscriber;
import com.xlythe.view.camera.viewer.MediaListener;
import com.xlythe.view.camera.viewer.MediaView;

import java.io.File;
import java.io.IOException;
import java.util.ArrayList;
import java.util.Date;
import java.util.List;

/**
 * ViewerFragment shows any picture, video or sound file in the library's MediaView, which works
 * out what the file is: a picture or DNG to zoom into, a panorama, a photo sphere, a video, a
 * motion photo, a 360° video, a recording or an animated picture.
 *
 * <p>MainFragment opens it on the picture it just filed; the menu opens it empty, to pick a
 * file from the gallery. A picture or a video can be opened in its editor from here.</p>
 */
public class ViewerFragment extends Fragment {
    /** Tag for logging. */
    private static final String TAG = "ViewerFragment";

    /** The argument naming the file to show. */
    static final String ARG_URI = "uri";

    /** The file being shown, or null before one is picked. */
    @Nullable
    private Uri mUri;

    /** Picks a file from the gallery or the files app. */
    private final ActivityResultLauncher<String[]> mPicker = registerForActivityResult(
            new ActivityResultContracts.OpenDocument(), uri -> {
                // MediaView keeps showing a file picked again, as it is, and reports no load,
                // so there is nothing to wait for.
                if (uri != null && !uri.equals(mUri)) {
                    show(uri);
                }
            });

    /** What the file shown turned out to be, or UNKNOWN until it loads. */
    @MediaView.MediaType
    private int mType = MediaView.UNKNOWN;

    /** Shows the file. */
    @Nullable
    private MediaView mMedia;

    /** Whether turning the phone looks round a sphere. */
    private boolean mGyroscope;

    /** Spins until the file shows. */
    @Nullable
    private ProgressBar mProgress;

    /** Transcribing the file being shown, or null. */
    @Nullable
    private SpeechTranscriber mTranscriber;

    /** Says what to do, or that the file cannot be shown. */
    @Nullable
    private TextView mMessage;

    /** Shows while what plays is paused or has played to its end. */
    @Nullable
    private ImageView mPaused;

    /** The arguments that open this on a file. */
    @NonNull
    static Bundle arguments(@NonNull Uri uri) {
        Bundle arguments = new Bundle();
        arguments.putParcelable(ARG_URI, uri);
        return arguments;
    }

    @Override
    public View onCreateView(@NonNull LayoutInflater inflater, @Nullable ViewGroup container,
            @Nullable Bundle savedInstanceState) {
        return inflater.inflate(R.layout.fragment_viewer, container, false);
    }

    @Override
    public void onViewCreated(@NonNull View view, @Nullable Bundle savedInstanceState) {
        super.onViewCreated(view, savedInstanceState);
        mMedia = view.findViewById(R.id.viewer_media);
        mProgress = view.findViewById(R.id.viewer_progress);
        mMessage = view.findViewById(R.id.viewer_message);
        mPaused = view.findViewById(R.id.viewer_paused);

        mMedia.setMediaListener(new MediaListener() {
            @Override
            public void onMediaLoaded(int type) {
                setBusy(false, null);
                mType = type;
                // The app bar offers what suits it: edit, look round, captions.
                requireActivity().invalidateMenu();
                // Plays videos and recordings as soon as they are ready; a tap pauses them.
                if (mMedia != null && (type == MediaView.VIDEO
                        || type == MediaView.SPHERICAL_VIDEO || type == MediaView.AUDIO)) {
                    mMedia.play();
                }
            }

            @Override
            public void onMediaFailed() {
                // MediaView shows that it failed itself.
                setBusy(false, null);
                setPaused(false);
            }

            @Override
            public void onPlaybackStarted() {
                setPaused(false);
            }

            @Override
            public void onPlaybackPaused() {
                setPaused(true);
            }

            @Override
            public void onPlaybackEnded() {
                setPaused(true);
            }
        });

        requireActivity().addMenuProvider(new ViewerMenu(), getViewLifecycleOwner(),
                Lifecycle.State.RESUMED);

        Uri uri = getArguments() == null ? null
                : BundleCompat.getParcelable(getArguments(), ARG_URI, Uri.class);
        if (savedInstanceState != null) {
            Uri saved = BundleCompat.getParcelable(savedInstanceState, ARG_URI, Uri.class);
            if (saved != null) {
                uri = saved;
            }
        }
        if (uri != null) {
            show(uri);
        }
    }

    @Override
    public void onPause() {
        super.onPause();
        if (mMedia != null && mMedia.isPlaying()) {
            mMedia.pause();
        }
    }

    @Override
    public void onSaveInstanceState(@NonNull Bundle outState) {
        super.onSaveInstanceState(outState);
        outState.putParcelable(ARG_URI, mUri);
    }

    @Override
    public void onDestroyView() {
        mMedia = null;
        mProgress = null;
        mMessage = null;
        mPaused = null;
        if (mTranscriber != null) {
            mTranscriber.cancel();
            mTranscriber = null;
        }
        super.onDestroyView();
    }

    /** Shows a file, as whatever it is found to be. */
    @MainThread
    private void show(@NonNull Uri uri) {
        mUri = uri;
        if (mTranscriber != null) {
            mTranscriber.cancel();
            mTranscriber = null;
        }
        mType = MediaView.UNKNOWN;
        requireActivity().invalidateMenu();
        if (mMedia != null) {
            mMedia.setUri(uri);
        }
        setBusy(true, null);
        setPaused(false);
    }

    /**
     * Writes captions for the video or recording being shown, from what was said in it. A file
     * of the app's own would take a sidecar beside it; one from the gallery can't, so the
     * captions go to the app's Movies folder under the recording's name.
     */
    @MainThread
    private void transcribe() {
        if (Build.VERSION.SDK_INT < 33) {
            return;
        }
        Uri uri = mUri;
        // The recognizers check for the microphone even when they read a file. The camera asks
        // for it, so it is granted once a video has been recorded here.
        if (uri == null || mTranscriber != null || ContextCompat.checkSelfPermission(
                requireContext(), Manifest.permission.RECORD_AUDIO)
                        != PackageManager.PERMISSION_GRANTED) {
            return;
        }
        File captions = new File(requireContext().getExternalFilesDir(Environment.DIRECTORY_MOVIES),
                uri.getLastPathSegment() + "." + CaptionFormat.SUB_RIP.getExtension());
        mTranscriber = new SpeechTranscriber(requireContext(), uri);
        mTranscriber.setOnTranscribedListener(new SpeechTranscriber.OnTranscribedListener() {
            @Override
            public void onTranscribed(@NonNull Captions transcribed) {
                mTranscriber = null;
                new Thread(() -> {
                    try {
                        transcribed.write(captions, CaptionFormat.SUB_RIP);
                    } catch (IOException e) {
                        Log.w(TAG, "Unable to write captions to " + captions, e);
                    }
                }).start();
                StringBuilder text = new StringBuilder();
                for (Captions.Cue cue : transcribed.getCues()) {
                    text.append(cue.getText()).append('\n');
                }
                setBusy(false, getString(R.string.viewer_captions_written,
                        text.toString().trim(), captions.getName()));
            }

            @Override
            public void onFailed(int error) {
                mTranscriber = null;
                Log.w(TAG, "Unable to transcribe " + uri + ": error " + error);
                setBusy(false, getString(R.string.viewer_captions_failed));
            }
        });
        setBusy(true, null);
        mTranscriber.start();
    }

    /** What metadata says that is worth showing: when, where, what, and how it is special. */
    @VisibleForTesting
    @NonNull
    static String summary(@NonNull Resources resources, @NonNull MediaTags tags) {
        List<String> parts = new ArrayList<>();
        if (tags.getTitle() != null) {
            parts.add(tags.getTitle());
        }
        if (tags.getMake() != null || tags.getModel() != null) {
            parts.add(((tags.getMake() == null ? "" : tags.getMake() + " ")
                    + (tags.getModel() == null ? "" : tags.getModel())).trim());
        }
        if (tags.getCaptureTime() != -1) {
            parts.add(DateFormat.format("yyyy-MM-dd HH:mm", new Date(tags.getCaptureTime()))
                    .toString());
        }
        Location location = tags.getLocation();
        if (location != null) {
            parts.add(resources.getString(R.string.viewer_location, location.getLatitude(),
                    location.getLongitude()));
        }
        if (tags.getGainMap() != MediaTags.GAIN_MAP_NONE
                || tags.getVideoTransfer() == MediaTags.TRANSFER_HLG
                || tags.getVideoTransfer() == MediaTags.TRANSFER_PQ) {
            parts.add(resources.getString(R.string.viewer_hdr));
        }
        if (tags.getMotionPhoto() != null) {
            parts.add(resources.getString(R.string.viewer_motion_photo));
        }
        if (tags.isAnimated()) {
            parts.add(resources.getString(R.string.viewer_animated));
        }
        if (parts.isEmpty()) {
            return resources.getString(R.string.viewer_no_metadata);
        }
        return TextUtils.join(" · ", parts);
    }

    @MainThread
    private void setBusy(boolean busy, @Nullable String message) {
        if (mProgress != null) {
            mProgress.setVisibility(busy ? View.VISIBLE : View.GONE);
        }
        if (mMessage != null) {
            mMessage.setText(message);
            mMessage.setVisibility(message == null ? View.GONE : View.VISIBLE);
        }
    }

    /** Shows the play button over what plays while it is paused or has ended, or hides it. */
    @MainThread
    private void setPaused(boolean paused) {
        if (mPaused != null) {
            mPaused.setVisibility(paused ? View.VISIBLE : View.GONE);
        }
    }

    /**
     * Whether an editor can edit what a file turned out to be: a still picture of some kind, in
     * the picture editor, or a video, in the video editor.
     */
    @VisibleForTesting
    static boolean isEditable(@MediaView.MediaType int type) {
        return isPicture(type) || type == MediaView.VIDEO;
    }

    /** Whether a file is a still picture of some kind, which the picture editor edits. */
    private static boolean isPicture(@MediaView.MediaType int type) {
        return type == MediaView.PICTURE || type == MediaView.PANORAMA
                || type == MediaView.PHOTOSPHERE || type == MediaView.MOTION_PHOTO;
    }

    /**
     * The app bar's actions: open a file, write captions for a video, look round a sphere by
     * turning the phone, and edit a picture or a video.
     */
    private final class ViewerMenu implements MenuProvider {
        @Override
        public void onCreateMenu(@NonNull Menu menu, @NonNull MenuInflater inflater) {
            inflater.inflate(R.menu.viewer, menu);
        }

        @Override
        public void onPrepareMenu(@NonNull Menu menu) {
            menu.findItem(R.id.viewer_edit).setVisible(mUri != null && isEditable(mType));
            // Captions are written from what was said, where the device can hear it.
            menu.findItem(R.id.viewer_captions).setVisible(mTranscriber == null
                    && (mType == MediaView.VIDEO || mType == MediaView.AUDIO)
                    && SpeechTranscriber.isSupported(requireContext()));
            MenuItem gyroscope = menu.findItem(R.id.viewer_gyroscope);
            gyroscope.setVisible(mType == MediaView.PHOTOSPHERE
                    || mType == MediaView.SPHERICAL_VIDEO);
            gyroscope.setChecked(mGyroscope);
            gyroscope.setIcon(mGyroscope
                    ? R.drawable.ic_screen_rotation : R.drawable.ic_screen_lock_rotation);
        }

        @Override
        public boolean onMenuItemSelected(@NonNull MenuItem item) {
            int id = item.getItemId();
            if (id == R.id.viewer_open) {
                mPicker.launch(new String[] {"image/*", "video/*", "audio/*"});
                return true;
            }
            if (id == R.id.viewer_captions) {
                transcribe();
                requireActivity().invalidateMenu();
                return true;
            }
            if (id == R.id.viewer_gyroscope) {
                mGyroscope = !mGyroscope;
                if (mMedia != null) {
                    mMedia.setGyroscopeEnabled(mGyroscope);
                }
                requireActivity().invalidateMenu();
                return true;
            }
            if (id != R.id.viewer_edit || mUri == null) {
                return false;
            }
            if (isPicture(mType)) {
                NavHostFragment.findNavController(ViewerFragment.this).navigate(
                        R.id.editor_fragment, EditorFragment.arguments(mUri));
            } else {
                NavHostFragment.findNavController(ViewerFragment.this).navigate(
                        R.id.video_editor_fragment, VideoEditorFragment.arguments(mUri));
            }
            return true;
        }
    }
}
