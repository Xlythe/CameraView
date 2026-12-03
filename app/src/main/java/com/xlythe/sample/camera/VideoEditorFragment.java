package com.xlythe.sample.camera;

import static com.xlythe.sample.camera.MainActivity.TAG;

import android.content.ContentResolver;
import android.content.ContentValues;
import android.content.Context;
import android.media.MediaMetadataRetriever;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.Environment;
import android.os.Handler;
import android.os.Looper;
import android.provider.MediaStore;
import android.util.Log;
import android.view.LayoutInflater;
import android.view.Menu;
import android.view.MenuInflater;
import android.view.MenuItem;
import android.view.MotionEvent;
import android.view.View;
import android.view.ViewGroup;
import android.widget.ImageButton;
import android.widget.Toast;

import androidx.annotation.MainThread;
import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import androidx.annotation.WorkerThread;
import androidx.constraintlayout.widget.ConstraintLayout;
import androidx.core.os.BundleCompat;
import androidx.core.view.MenuProvider;
import androidx.fragment.app.Fragment;
import androidx.lifecycle.Lifecycle;
import androidx.navigation.NavOptions;
import androidx.navigation.fragment.NavHostFragment;

import com.google.android.material.slider.Slider;
import com.xlythe.view.camera.VideoView;
import com.xlythe.view.camera.edit.Keyframe;
import com.xlythe.view.camera.edit.Overlay;
import com.xlythe.view.camera.edit.OverlayView;
import com.xlythe.view.camera.edit.VideoEditor;
import com.xlythe.view.camera.edit.VideoEdits;

import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

/**
 * VideoEditorFragment edits a video the viewer opened, laid out as an app's video editor would
 * be: the library's VideoView playing it, an OverlayView of stickers and text over it, a
 * timeline to play and scrub through it, and a row of tools. VideoEditor writes the edits the
 * screen builds, and the result is filed in the gallery and opened in the viewer.
 *
 * <p>The stickers are kept in the video's own pixels, as it shows upright, so the export stretches
 * them over each frame exactly as they lie over the picture here.</p>
 *
 * <p>Stickers move by keyframes. The OverlayView is told the playhead's moment, and shows each
 * sticker where it stands then. Choose a sticker and tap its diamond to give it a keyframe; from
 * then on, scrub to another moment and move it, and a keyframe is set there. The timeline marks
 * the chosen sticker's keyframes, snaps the playhead onto them, and, on one, offers how the
 * sticker arrives there: evenly, eased, or on a spring.</p>
 */
public class VideoEditorFragment extends Fragment {
    /** The argument naming the video to edit. */
    private static final String ARG_URI = "uri";
    /** Where the playhead was, kept across a configuration change, in milliseconds. */
    private static final String STATE_TIME = "time";
    private static final String STATE_STABILIZED = "stabilized";

    /** How opaque an app bar icon is while there is nothing for it to do. */
    private static final int DISABLED_ICON_ALPHA = 97;
    /** How near a keyframe's mark the playhead snaps onto it, in dp. */
    private static final float SNAP_DP = 12f;
    /** The easings offered, in the order of their buttons. */
    private static final int[] EASINGS = {Keyframe.EASING_LINEAR, Keyframe.EASING_IN_OUT,
            Keyframe.EASING_SPRING};

    /** Copies, reads and files videos off the main thread. */
    private final ExecutorService mExecutor = Executors.newSingleThreadExecutor();
    /** Brings results back to the main thread. */
    private final Handler mHandler = new Handler(Looper.getMainLooper());

    /** The video being edited. */
    @Nullable private Uri mUri;
    /** The video copied to a file, which VideoView plays and VideoEditor reads, or null. */
    @Nullable private File mInput;
    /** The video's size as it shows upright, in pixels, or 0 while it loads. */
    private int mVideoWidth;
    private int mVideoHeight;
    /** How long the video lasts, in milliseconds. */
    private long mDurationMs;
    /** Where the playhead is, in milliseconds from the video's start. */
    private long mTimeMs;
    /** Whether the saved video is steadied, from its recorded motion or else its frames. */
    private boolean mStabilized;
    /** Whether a save is under way. */
    private boolean mSaving;

    /** The video and the stickers over it, held to the video's proportions. */
    @Nullable private View mStage;
    /** Plays the video. */
    @Nullable private VideoView mVideo;
    /** The stickers and text over the video. */
    @Nullable private OverlayView mOverlays;
    /** Plays and pauses. */
    @Nullable private ImageButton mPlay;
    /** The playhead. */
    @Nullable private Slider mPlayhead;
    /** The chosen sticker's keyframes, marked along the playhead's track. */
    @Nullable private KeyframeTrack mKeyframes;
    /** How the chosen sticker arrives at the keyframe under the playhead. */
    @Nullable private View mEasings;
    /** The easing buttons, in the order of {@link #EASINGS}. */
    @Nullable private View[] mEasingButtons;
    /** Spins while the video loads or saves. */
    @Nullable private View mProgress;

    /** Follows the player while it plays, once a frame. */
    private final Runnable mFollowPlayer = new Runnable() {
        @Override
        public void run() {
            if (mVideo == null || !mVideo.isPlaying()) {
                return;
            }
            showTime(mVideo.getMediaPlayer().getCurrentPosition());
            mVideo.postOnAnimation(this);
        }
    };

    /** The arguments that open this on a video. */
    @NonNull
    static Bundle arguments(@NonNull Uri uri) {
        Bundle arguments = new Bundle();
        arguments.putParcelable(ARG_URI, uri);
        return arguments;
    }

    @Override
    public View onCreateView(@NonNull LayoutInflater inflater, @Nullable ViewGroup container,
            @Nullable Bundle savedInstanceState) {
        return inflater.inflate(R.layout.fragment_video_editor, container, false);
    }

    @Override
    public void onViewCreated(@NonNull View view, @Nullable Bundle savedInstanceState) {
        mStage = view.findViewById(R.id.video_editor_stage);
        mVideo = view.findViewById(R.id.video_editor_video);
        mOverlays = view.findViewById(R.id.video_editor_overlays);
        mPlay = view.findViewById(R.id.video_editor_play);
        mPlayhead = view.findViewById(R.id.video_editor_playhead);
        mKeyframes = view.findViewById(R.id.video_editor_keyframes);
        mEasings = view.findViewById(R.id.video_editor_easings);
        mEasingButtons = new View[] {view.findViewById(R.id.video_editor_ease_linear),
                view.findViewById(R.id.video_editor_ease_in_out),
                view.findViewById(R.id.video_editor_ease_spring)};
        mProgress = view.findViewById(R.id.video_editor_progress);
        mTimeMs = savedInstanceState == null ? 0 : savedInstanceState.getLong(STATE_TIME);
        mStabilized = savedInstanceState != null
                && savedInstanceState.getBoolean(STATE_STABILIZED);

        setUpTimeline();
        setUpTools(view);
        requireActivity().addMenuProvider(new VideoEditorMenu(), getViewLifecycleOwner(),
                Lifecycle.State.RESUMED);

        mUri = getArguments() == null ? null
                : BundleCompat.getParcelable(getArguments(), ARG_URI, Uri.class);
        if (mUri != null) {
            load(mUri);
        }
    }

    @Override
    public void onPause() {
        if (mVideo != null) {
            mVideo.pause();
        }
        super.onPause();
    }

    @Override
    public void onSaveInstanceState(@NonNull Bundle outState) {
        super.onSaveInstanceState(outState);
        outState.putLong(STATE_TIME, mTimeMs);
        outState.putBoolean(STATE_STABILIZED, mStabilized);
    }

    @Override
    public void onDestroyView() {
        mHandler.removeCallbacksAndMessages(null);
        mStage = null;
        mVideo = null;
        mOverlays = null;
        mPlay = null;
        mPlayhead = null;
        mKeyframes = null;
        mEasings = null;
        mEasingButtons = null;
        mProgress = null;
        super.onDestroyView();
    }

    @Override
    public void onDestroy() {
        mExecutor.shutdownNow();
        super.onDestroy();
    }

    // ---------- Loading ----------

    /** Copies the video to a file, reads its size and length, then shows it. */
    @MainThread
    private void load(@NonNull Uri uri) {
        Context context = requireContext().getApplicationContext();
        File file = new File(context.getCacheDir(), "video-editor-input.mp4");
        mExecutor.execute(() -> {
            long[] description = copyAndDescribe(context, uri, file);
            mHandler.post(() -> show(description == null ? null : file, description));
        });
    }

    /**
     * Copies a video to a file and reads its size as it shows upright and its length, or returns
     * null if it cannot be read.
     */
    @WorkerThread
    @Nullable
    private static long[] copyAndDescribe(@NonNull Context context, @NonNull Uri uri,
            @NonNull File file) {
        try (InputStream in = context.getContentResolver().openInputStream(uri);
                OutputStream out = new FileOutputStream(file)) {
            if (in == null) {
                return null;
            }
            copy(in, out);
        } catch (IOException | SecurityException e) {
            Log.w(TAG, "Could not copy " + uri, e);
            return null;
        }
        MediaMetadataRetriever retriever = new MediaMetadataRetriever();
        try {
            retriever.setDataSource(file.getPath());
            long width = number(retriever, MediaMetadataRetriever.METADATA_KEY_VIDEO_WIDTH);
            long height = number(retriever, MediaMetadataRetriever.METADATA_KEY_VIDEO_HEIGHT);
            long rotation = number(retriever, MediaMetadataRetriever.METADATA_KEY_VIDEO_ROTATION);
            long duration = number(retriever, MediaMetadataRetriever.METADATA_KEY_DURATION);
            if (width <= 0 || height <= 0 || duration <= 0) {
                return null;
            }
            boolean sideways = rotation % 180 != 0;
            return new long[] {sideways ? height : width, sideways ? width : height, duration};
        } catch (RuntimeException e) {
            Log.w(TAG, "Could not read " + uri, e);
            return null;
        } finally {
            try {
                retriever.release();
            } catch (IOException e) {
                Log.w(TAG, "Could not release the retriever", e);
            }
        }
    }

    private static long number(@NonNull MediaMetadataRetriever retriever, int key) {
        String value = retriever.extractMetadata(key);
        try {
            return value == null ? 0 : Long.parseLong(value);
        } catch (NumberFormatException e) {
            return 0;
        }
    }

    /** Shows the video, its stickers' canvas and its timeline, or leaves if it cannot be read. */
    @MainThread
    private void show(@Nullable File file, @Nullable long[] description) {
        if (mVideo == null) {
            return;
        }
        mProgress.setVisibility(View.GONE);
        if (file == null || description == null) {
            Log.w(TAG, "Could not open " + mUri + " to edit");
            Toast.makeText(requireContext(), R.string.video_editor_failed, Toast.LENGTH_LONG)
                    .show();
            NavHostFragment.findNavController(this).popBackStack();
            return;
        }
        mInput = file;
        mVideoWidth = (int) description[0];
        mVideoHeight = (int) description[1];
        mDurationMs = description[2];

        ConstraintLayout.LayoutParams params =
                (ConstraintLayout.LayoutParams) mStage.getLayoutParams();
        params.dimensionRatio = mVideoWidth + ":" + mVideoHeight;
        mStage.setLayoutParams(params);
        mOverlays.setCanvasSize(mVideoWidth, mVideoHeight);
        mPlayhead.setValueTo(Math.max(1, mDurationMs));
        mVideo.setFile(file);
        // Kept by the view until the file is prepared, such as after a configuration change.
        long restored = Math.min(mTimeMs, mDurationMs);
        seek(restored);
        showTime(restored);
        requireActivity().invalidateMenu();
    }

    // ---------- Timeline ----------

    private void setUpTimeline() {
        mPlay.setOnClickListener(v -> {
            if (mVideo.isPlaying()) {
                mVideo.pause();
            } else {
                if (mTimeMs >= mDurationMs) {
                    seek(0);
                }
                mVideo.play();
            }
        });
        mVideo.setEventListener(new VideoView.EventListener() {
            @Override
            public void onPlay() {
                showPlaying(true);
                mVideo.postOnAnimation(mFollowPlayer);
            }

            @Override
            public void onPause() {
                showPlaying(false);
            }
        });
        mVideo.setOnCompletionListener(player -> {
            showPlaying(false);
            showTime(mDurationMs);
        });
        mPlayhead.addOnSliderTouchListener(new Slider.OnSliderTouchListener() {
            @Override
            public void onStartTrackingTouch(@NonNull Slider slider) {
                // Scrubbing takes over from playing.
                mVideo.pause();
            }

            @Override
            public void onStopTrackingTouch(@NonNull Slider slider) {}
        });
        mPlayhead.addOnChangeListener((slider, value, fromUser) -> {
            if (fromUser) {
                long time = snapped((long) value);
                seek(time);
                showTime(time);
            }
        });
        // The track's marks follow the slider's own layout of its track.
        mPlayhead.addOnLayoutChangeListener((v, left, top, right, bottom, oldLeft, oldTop,
                oldRight, oldBottom) -> showKeyframes());
    }

    /** A moment the playhead is dragged to, snapped onto the chosen sticker's keyframe nearby. */
    private long snapped(long timeMs) {
        Overlay chosen = chosen();
        int track = mPlayhead.getWidth() - 2 * mPlayhead.getTrackSidePadding();
        if (chosen == null || track <= 0) {
            return timeMs;
        }
        float reach = SNAP_DP * getResources().getDisplayMetrics().density / track * mDurationMs;
        long nearest = timeMs;
        float nearestDistance = reach;
        for (long keyframe : keyframeTimes(chosen)) {
            float distance = Math.abs(keyframe - timeMs);
            if (distance <= nearestDistance) {
                nearest = keyframe;
                nearestDistance = distance;
            }
        }
        return nearest;
    }

    /** Shows the player at a moment, to the frame. */
    @MainThread
    private void seek(long timeMs) {
        if (mVideo != null) {
            mVideo.seekTo(timeMs, TimeUnit.MILLISECONDS);
        }
    }

    /** Moves the playhead, and everything that follows it, to a moment. */
    @MainThread
    private void showTime(long timeMs) {
        mTimeMs = Math.max(0, Math.min(mDurationMs, timeMs));
        if (mPlayhead == null) {
            return;
        }
        if (mPlayhead.getValueTo() >= mTimeMs) {
            mPlayhead.setValue(mTimeMs);
        }
        mOverlays.setTime(mTimeMs, TimeUnit.MILLISECONDS);
        showKeyframes();
    }

    /**
     * Marks the chosen sticker's keyframes along the timeline, and offers its easing while the
     * playhead is on one.
     */
    @MainThread
    private void showKeyframes() {
        if (mKeyframes == null) {
            return;
        }
        Overlay chosen = chosen();
        mKeyframes.setKeyframes(chosen == null ? new long[0] : keyframeTimes(chosen), mDurationMs,
                mTimeMs, mPlayhead.getTrackSidePadding());
        Keyframe here = chosen == null ? null : keyframeAt(chosen, mTimeMs);
        mEasings.setVisibility(here == null ? View.GONE : View.VISIBLE);
        for (int i = 0; i < EASINGS.length; i++) {
            mEasingButtons[i].setActivated(here != null && here.getEasing() == EASINGS[i]);
        }
    }

    /** The chosen sticker, or null. */
    @Nullable
    private Overlay chosen() {
        String id = mOverlays == null ? null : mOverlays.getSelectedId();
        if (id == null) {
            return null;
        }
        for (Overlay overlay : mOverlays.getOverlays()) {
            if (overlay.getId().equals(id)) {
                return overlay;
            }
        }
        return null;
    }

    /** When a sticker's keyframes are, in milliseconds from the video's start. */
    @NonNull
    private static long[] keyframeTimes(@NonNull Overlay overlay) {
        List<Keyframe> keyframes = overlay.getKeyframes();
        long[] times = new long[keyframes.size()];
        for (int i = 0; i < times.length; i++) {
            times[i] = overlay.getStartMillis() + keyframes.get(i).getTimeMillis();
        }
        return times;
    }

    /** A sticker's keyframe at a moment of the video, or null. */
    @Nullable
    private static Keyframe keyframeAt(@NonNull Overlay overlay, long timeMs) {
        for (Keyframe keyframe : overlay.getKeyframes()) {
            if (overlay.getStartMillis() + keyframe.getTimeMillis() == timeMs) {
                return keyframe;
            }
        }
        return null;
    }

    /** Changes how the chosen sticker arrives at the keyframe under the playhead. */
    private void setEasing(@Keyframe.Easing int easing) {
        Overlay chosen = chosen();
        Keyframe here = chosen == null ? null : keyframeAt(chosen, mTimeMs);
        if (here == null) {
            return;
        }
        List<Keyframe> keyframes = new ArrayList<>(chosen.getKeyframes());
        keyframes.set(keyframes.indexOf(here),
                new Keyframe.Builder(here).setEasing(easing).build());
        mOverlays.updateOverlay(new Overlay.Builder(chosen).setKeyframes(keyframes).build());
    }

    private void showPlaying(boolean playing) {
        if (mPlay == null) {
            return;
        }
        mPlay.setImageResource(playing ? R.drawable.ic_pause : R.drawable.ic_play);
        mPlay.setContentDescription(getString(
                playing ? R.string.video_editor_pause : R.string.video_editor_play));
    }

    // ---------- Tools ----------

    private void setUpTools(@NonNull View root) {
        StickerTools.setUpSticker(root.findViewById(R.id.video_editor_sticker_heart),
                R.raw.sticker_heart, "image/png", mOverlays);
        StickerTools.setUpSticker(root.findViewById(R.id.video_editor_sticker_star),
                R.raw.sticker_star, "image/gif", mOverlays);
        root.findViewById(R.id.video_editor_text).setOnClickListener(
                v -> StickerTools.editText(requireContext(), mOverlays));
        View stabilize = root.findViewById(R.id.video_editor_stabilize);
        stabilize.setActivated(mStabilized);
        stabilize.setOnClickListener(v -> {
            mStabilized = !mStabilized;
            v.setActivated(mStabilized);
        });
        for (int i = 0; i < EASINGS.length; i++) {
            int easing = EASINGS[i];
            mEasingButtons[i].setOnClickListener(v -> setEasing(easing));
        }
        View deleteZone = root.findViewById(R.id.video_editor_delete_zone);
        mOverlays.setDropTargetEnabled(true);
        mOverlays.setDeleteZone(deleteZone);
        mOverlays.setOnOverlayChangedListener(new OverlayView.OnOverlayChangedListener() {
            @Override
            public void onOverlaysChanged(@NonNull List<Overlay> items) {
                requireActivity().invalidateMenu();
                showKeyframes();
            }

            @Override
            public void onSelectionChanged(@Nullable Overlay overlay) {
                deleteZone.setVisibility(overlay != null ? View.VISIBLE : View.GONE);
                showKeyframes();
            }
        });
        // Touching a sticker pauses the video, so it stays at the moment being set.
        mOverlays.setOnTouchListener((v, event) -> {
            if (event.getActionMasked() == MotionEvent.ACTION_DOWN && mVideo != null) {
                mVideo.pause();
            } else if (event.getActionMasked() == MotionEvent.ACTION_UP) {
                v.performClick();
            }
            return false;
        });
    }

    /** The edits as the screen stands: every tool adds its own. */
    @NonNull
    private VideoEdits edits() {
        // A video from another camera app has no motion recorded with it, so it is steadied
        // from its frames.
        return new VideoEdits.Builder()
                .setOverlays(mOverlays.getOverlays(), mVideoWidth, mVideoHeight)
                .setStabilized(mStabilized)
                .setStabilizedFromFrames(mStabilized)
                .build();
    }

    // ---------- Saving ----------

    /** Writes the edited video, files it in the gallery, and opens it in the viewer. */
    @MainThread
    private void save() {
        if (mInput == null || mSaving) {
            return;
        }
        mSaving = true;
        mVideo.pause();
        mProgress.setVisibility(View.VISIBLE);
        requireActivity().invalidateMenu();
        Context context = requireContext().getApplicationContext();
        File output = new File(context.getCacheDir(),
                "edited-" + System.currentTimeMillis() + ".mp4");
        VideoEditor editor = new VideoEditor(context, mInput, output, edits());
        editor.setOnVideoEditedListener(new VideoEditor.OnVideoEditedListener() {
            @Override
            public void onVideoEdited(File file) {
                mExecutor.execute(() -> {
                    Uri saved = fileInGallery(context, file);
                    mHandler.post(() -> saved(saved));
                });
            }

            @Override
            public void onFailure() {
                saved(null);
            }
        });
        editor.start();
    }

    @MainThread
    private void saved(@Nullable Uri uri) {
        mSaving = false;
        if (!isAdded() || mProgress == null) {
            return;
        }
        mProgress.setVisibility(View.GONE);
        requireActivity().invalidateMenu();
        if (uri == null) {
            Toast.makeText(requireContext(), R.string.video_editor_failed, Toast.LENGTH_LONG)
                    .show();
            return;
        }
        Toast.makeText(requireContext(), R.string.editor_saved, Toast.LENGTH_SHORT).show();
        // The copy shows in place of the editor, so Back returns to the video it came from.
        NavHostFragment.findNavController(this).navigate(R.id.viewer_fragment,
                ViewerFragment.arguments(uri),
                new NavOptions.Builder().setPopUpTo(R.id.video_editor_fragment, true).build());
    }

    /** Copies a video into the gallery's Movies, returning where it went, or null. */
    @WorkerThread
    @Nullable
    private static Uri fileInGallery(@NonNull Context context, @NonNull File file) {
        ContentValues values = new ContentValues();
        values.put(MediaStore.Video.Media.DISPLAY_NAME, file.getName());
        values.put(MediaStore.Video.Media.MIME_TYPE, "video/mp4");
        if (Build.VERSION.SDK_INT >= 29) {
            values.put(MediaStore.Video.Media.RELATIVE_PATH, Environment.DIRECTORY_MOVIES);
        } else {
            File movies = Environment.getExternalStoragePublicDirectory(
                    Environment.DIRECTORY_MOVIES);
            values.put(MediaStore.Video.Media.DATA,
                    new File(movies, file.getName()).getAbsolutePath());
        }
        ContentResolver resolver = context.getContentResolver();
        Uri uri = resolver.insert(MediaStore.Video.Media.EXTERNAL_CONTENT_URI, values);
        if (uri == null) {
            return null;
        }
        try (InputStream in = new FileInputStream(file);
                OutputStream out = resolver.openOutputStream(uri)) {
            if (out == null) {
                throw new IOException("No stream for " + uri);
            }
            copy(in, out);
            return uri;
        } catch (IOException e) {
            Log.w(TAG, "Could not file " + file + " in the gallery", e);
            resolver.delete(uri, null, null);
            return null;
        } finally {
            if (!file.delete()) {
                Log.w(TAG, "Could not delete " + file);
            }
        }
    }

    private static void copy(@NonNull InputStream in, @NonNull OutputStream out)
            throws IOException {
        byte[] buffer = new byte[64 * 1024];
        int count;
        while ((count = in.read(buffer)) != -1) {
            out.write(buffer, 0, count);
        }
    }

    /** Undo, Redo and Save, in the app bar. */
    private final class VideoEditorMenu implements MenuProvider {
        @Override
        public void onCreateMenu(@NonNull Menu menu, @NonNull MenuInflater inflater) {
            inflater.inflate(R.menu.editor, menu);
        }

        @Override
        public void onPrepareMenu(@NonNull Menu menu) {
            boolean shown = mOverlays != null;
            setEnabled(menu.findItem(R.id.editor_undo), shown && mOverlays.canUndo());
            setEnabled(menu.findItem(R.id.editor_redo), shown && mOverlays.canRedo());
            setEnabled(menu.findItem(R.id.editor_save), mInput != null && !mSaving);
        }

        /** Enables an item, and dims its icon while it is not. */
        private void setEnabled(@NonNull MenuItem item, boolean enabled) {
            item.setEnabled(enabled);
            if (item.getIcon() != null) {
                item.getIcon().mutate().setAlpha(enabled ? 255 : DISABLED_ICON_ALPHA);
            }
        }

        @Override
        public boolean onMenuItemSelected(@NonNull MenuItem item) {
            if (mOverlays == null) {
                return false;
            }
            if (item.getItemId() == R.id.editor_undo) {
                mOverlays.undo();
            } else if (item.getItemId() == R.id.editor_redo) {
                mOverlays.redo();
            } else if (item.getItemId() == R.id.editor_save) {
                save();
            } else {
                return false;
            }
            return true;
        }
    }
}
