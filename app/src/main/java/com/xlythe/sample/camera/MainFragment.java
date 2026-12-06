package com.xlythe.sample.camera;

import android.Manifest;
import android.content.Context;
import android.content.pm.ActivityInfo;
import android.content.pm.PackageManager;
import android.graphics.Bitmap;
import android.graphics.Rect;
import android.graphics.RectF;
import android.net.Uri;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.view.Gravity;
import android.view.LayoutInflater;
import android.view.View;
import android.view.ViewGroup;
import android.widget.Chronometer;
import android.widget.CompoundButton;
import android.widget.FrameLayout;
import android.widget.ImageButton;
import android.widget.ImageView;
import android.widget.TextView;
import android.widget.Toast;

import androidx.annotation.AnyThread;
import androidx.annotation.DrawableRes;
import androidx.annotation.MainThread;
import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import androidx.annotation.StringRes;
import androidx.annotation.VisibleForTesting;
import androidx.core.content.ContextCompat;
import androidx.core.graphics.Insets;
import androidx.core.view.ViewCompat;
import androidx.core.view.WindowInsetsCompat;
import androidx.fragment.app.Fragment;
import androidx.navigation.fragment.NavHostFragment;

import com.xlythe.fragment.camera.CameraFragment;
import com.xlythe.view.camera.Bracket;
import com.xlythe.view.camera.CameraView;
import com.xlythe.view.camera.ZoomPreset;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.Executor;
import java.util.concurrent.Executors;

/**
 * A full-screen camera app. CameraFragment does the camera's part: it opens and closes the camera
 * with the screen, asks for its permissions, and binds the shutter (a tap takes a picture, a hold
 * records) and the lens toggle.
 *
 * <p>Around it are what camera apps have: modes (Night, Portrait, Photo, Video, Panorama), the
 * camera's zoom presets, flash, a self-timer, a pro panel ({@link ProControls}), a short settings
 * sheet ({@link CameraSettingsSheet}), and the last capture, which opens the viewer.</p>
 */
public class MainFragment extends CameraFragment implements CameraSettingsSheet.Host {
    /** How faint a control is while it can't be used. */
    private static final float DISABLED_ALPHA = 0.38f;

    /** How long the preview takes to come back after blinking for a picture. */
    private static final long SHUTTER_BLINK_MILLIS = 150;

    /** The self-timer's delays, in the order the timer button steps through them. */
    @VisibleForTesting
    static final long[] TIMER_DELAYS = {0, 3000, 10000};

    /** Saved-state keys. */
    private static final String EXTRA_MODE = "mode";
    private static final String EXTRA_LAST_CAPTURE = "last_capture";
    private static final String EXTRA_PRO = "pro";

    /** The settings sheet's tag, so a sheet restored after a rotation can be found. */
    private static final String TAG_SETTINGS = "settings";

    /** Makes the last capture's thumbnail off the main thread. */
    private static final Executor THUMBNAILS = Executors.newSingleThreadExecutor();

    /** The modes camera apps offer, in the order the row shows them. */
    enum Mode {
        NIGHT(R.string.mode_night, CameraView.PhotoMode.NIGHT),
        PORTRAIT(R.string.mode_portrait, CameraView.PhotoMode.BACKGROUND_BLUR),
        PHOTO(R.string.mode_photo, CameraView.PhotoMode.NONE),
        BRACKET(R.string.mode_bracket, CameraView.PhotoMode.NONE),
        VIDEO(R.string.mode_video, CameraView.PhotoMode.NONE),
        PANORAMA(R.string.mode_panorama, CameraView.PhotoMode.NONE);

        /** The mode's name in the row. */
        @StringRes
        final int label;

        /** The photo mode its pictures are taken in. */
        @CameraView.PhotoMode
        final int photoMode;

        Mode(@StringRes int label, @CameraView.PhotoMode int photoMode) {
            this.label = label;
            this.photoMode = photoMode;
        }

        /**
         * Whether CameraFragment's shutter takes this mode's pictures, which the timer counts
         * down. A recording and a sweep start at a tap of the record button instead, and so does
         * a bracket, which the camera doesn't count down.
         */
        boolean usesShutter() {
            return this != VIDEO && this != PANORAMA && this != BRACKET;
        }
    }

    /** Runs the thumbnail's arrival and the recording's tick on the main thread. */
    private final Handler mHandler = new Handler(Looper.getMainLooper());

    /** The camera, held while the view exists. */
    @Nullable
    private CameraView mCameraView;

    /** The row of modes. */
    private ViewGroup mModes;

    /** The pill the zoom presets go in, once the camera says what they are. */
    private ViewGroup mZoomPresets;

    /** Takes pictures; CameraFragment binds it. */
    private View mCapture;

    /** Takes the shutter's place in Video and Panorama: a tap starts, another stops. */
    private ImageButton mRecord;

    /** Rings the shutter while a night picture or a panorama is processed. */
    private View mBusy;

    /** The last capture, which opens the viewer. */
    private ImageView mLastCapture;

    /** Pauses and resumes a recording, in the last capture's place while one runs. */
    private ImageButton mPause;

    /** Steps the flash through auto, on and off; in Video, the torch. */
    private ImageButton mFlash;

    /** Steps the self-timer through {@link #TIMER_DELAYS}. */
    private ImageButton mTimer;

    /** Shows and hides the pro panel. */
    private ImageButton mPro;

    /** How long the recording has run. */
    private Chronometer mRecordingTime;

    /** How long the recording had run when it was paused. */
    private long mRecordedMillis;

    /** The pro panel. */
    private ProControls mProControls;

    /** The mode the camera is in. */
    private Mode mMode = Mode.PHOTO;

    /** Whether the pro panel was asked for; it shows in the modes it applies to. */
    private boolean mProWanted;

    /** The last picture, video or panorama filed, or null before there is one. */
    @Nullable
    private Uri mLastCaptureUri;

    @Override
    public View onCreateView(@NonNull LayoutInflater inflater, @Nullable ViewGroup container,
            @Nullable Bundle savedInstanceState) {
        return inflater.inflate(R.layout.fragment_main, container, false);
    }

    @Override
    public void onViewCreated(@NonNull View view, @Nullable Bundle savedInstanceState) {
        super.onViewCreated(view, savedInstanceState);
        CameraView camera = view.findViewById(com.xlythe.view.camera.R.id.camera);
        mCameraView = camera;
        mModes = view.findViewById(R.id.modes);
        mZoomPresets = view.findViewById(R.id.zoom_presets);
        mCapture = view.findViewById(com.xlythe.view.camera.R.id.capture);
        mRecord = view.findViewById(R.id.record);
        mBusy = view.findViewById(R.id.busy);
        mLastCapture = view.findViewById(R.id.last_capture);
        mPause = view.findViewById(R.id.pause);
        mFlash = view.findViewById(R.id.flash);
        mTimer = view.findViewById(R.id.timer);
        mPro = view.findViewById(R.id.pro);
        mRecordingTime = view.findViewById(R.id.recording_time);
        mProControls = new ProControls(view.findViewById(R.id.pro_controls), camera);

        // The volume keys take pictures, as in a phone's camera app, and held they record. Keys
        // reach the focused view, and nothing on this screen takes text, so the camera keeps it.
        camera.setVolumeKeysEnabled(true);
        camera.setFocusableInTouchMode(true);
        camera.requestFocus();

        // A tap follows what it lands on, as a phone's camera app does, with a box around it.
        SubjectBox subjectBox = view.findViewById(R.id.subject_box);
        camera.setSubjectTrackingListener(new CameraView.SubjectTrackingListener() {
            @Override
            public void onSubjectTracked(@NonNull RectF bounds) {
                subjectBox.show(bounds);
            }

            @Override
            public void onSubjectLost() {
                subjectBox.hide();
            }
        });

        // A swipe up or down, or two taps, switches lenses, through the toggle so it shows which
        // lens is in use. A long press holds exposure and focus where the finger is.
        CompoundButton toggle = view.findViewById(com.xlythe.view.camera.R.id.toggle);
        camera.setGestureEnabled(CameraView.Gesture.SWIPE_VERTICAL, true);
        camera.setGestureEnabled(CameraView.Gesture.DOUBLE_TAP, true);
        camera.setGestureEnabled(CameraView.Gesture.LONG_PRESS_LOCK, true);
        camera.setOnGestureListener(gesture -> {
            if (toggle.getVisibility() == View.VISIBLE && !camera.isRecording()) {
                toggle.toggle();
            }
        });

        // Heard for a pinch as well as a tap on a preset, so the highlight follows the zoom.
        camera.setOnZoomChangedListener(this::highlightZoomPreset);

        view.findViewById(R.id.settings).setOnClickListener(v ->
                new CameraSettingsSheet().show(getChildFragmentManager(), TAG_SETTINGS));
        mFlash.setOnClickListener(v -> stepFlash());
        mTimer.setOnClickListener(v -> {
            camera.setCaptureDelay(nextTimerDelay(camera.getCaptureDelay()));
            showTimer();
        });
        mPro.setOnClickListener(v -> {
            mProWanted = !mProWanted;
            showPro(mProWanted);
        });
        mRecord.setOnClickListener(v -> onRecordClicked());
        mPause.setOnClickListener(v -> togglePause());
        mLastCapture.setOnClickListener(v -> {
            if (mLastCaptureUri != null) {
                NavHostFragment.findNavController(this).navigate(R.id.viewer_fragment,
                        ViewerFragment.arguments(mLastCaptureUri));
            }
        });

        // The preview runs under the system bars, and the bars' scrims with it, but not their
        // buttons.
        insetFromSystemBars(view.findViewById(R.id.top_bar));
        insetFromSystemBars(view.findViewById(R.id.recording_bar));
        insetFromSystemBars(view.findViewById(R.id.bottom_controls));
        View proBar = view.findViewById(R.id.pro_bar);
        if (proBar != null) {
            insetFromSystemBars(proBar);
        }

        if (savedInstanceState != null) {
            mMode = Mode.valueOf(savedInstanceState.getString(EXTRA_MODE, Mode.PHOTO.name()));
            mLastCaptureUri = savedInstanceState.getParcelable(EXTRA_LAST_CAPTURE);
            mProWanted = savedInstanceState.getBoolean(EXTRA_PRO);
        }
        if (mLastCaptureUri != null) {
            showLastCapture(mLastCaptureUri);
        }
        showMode();
    }

    @Override
    public void onSaveInstanceState(@NonNull Bundle outState) {
        super.onSaveInstanceState(outState);
        outState.putString(EXTRA_MODE, mMode.name());
        outState.putParcelable(EXTRA_LAST_CAPTURE, mLastCaptureUri);
        outState.putBoolean(EXTRA_PRO, mProWanted);
    }

    @Override
    public void onDestroyView() {
        mHandler.removeCallbacksAndMessages(null);
        if (mProControls != null) {
            mProControls.setShown(false);
        }
        mCameraView = null;
        super.onDestroyView();
    }

    @Nullable
    @Override
    public CameraView getCameraView() {
        return mCameraView;
    }

    /** A lens picked in the settings holds the zoom at its own, so the presets change with it. */
    @Override
    public void onLensChanged() {
        showZoomPresets();
    }

    @Override
    public void onCameraOpened() {
        super.onCameraOpened();
        showLens();
    }

    @Override
    protected void onToggle() {
        super.onToggle();
        // The other lens may have other modes, zoom stops, flash and pro controls.
        showLens();
    }

    /** Offers what the lens in use can do. */
    @MainThread
    private void showLens() {
        mProControls.refresh();
        showModes();
        showZoomPresets();
        Fragment sheet = getChildFragmentManager().findFragmentByTag(TAG_SETTINGS);
        if (sheet instanceof CameraSettingsSheet) {
            ((CameraSettingsSheet) sheet).showSettings();
        }
    }

    /** Fills the row with the modes this lens offers, and puts the camera in the chosen one. */
    @MainThread
    private void showModes() {
        CameraView camera = mCameraView;
        if (camera == null || !camera.isOpen()) {
            return;
        }
        List<Mode> offered = offeredModes(camera.getSupportedPhotoModes());
        if (!offered.contains(mMode)) {
            mMode = Mode.PHOTO;
        }
        mModes.removeAllViews();
        LayoutInflater inflater = getLayoutInflater();
        for (Mode mode : offered) {
            TextView tab = (TextView) inflater.inflate(R.layout.mode_tab, mModes, false);
            tab.setText(mode.label);
            tab.setTag(mode);
            tab.setOnClickListener(v -> {
                mMode = mode;
                showMode();
            });
            mModes.addView(tab);
        }
        showMode();
    }

    /**
     * The modes a lens offers: Night and Portrait where it has their photo modes, and Photo,
     * Bracket, Video and Panorama on every lens.
     */
    @AnyThread
    @VisibleForTesting
    static List<Mode> offeredModes(@NonNull List<Integer> supportedPhotoModes) {
        List<Mode> modes = new ArrayList<>();
        for (Mode mode : Mode.values()) {
            if (mode.photoMode == CameraView.PhotoMode.NONE
                    || supportedPhotoModes.contains(mode.photoMode)) {
                modes.add(mode);
            }
        }
        return modes;
    }

    /** Puts the camera in the chosen mode, and shows the controls that mode has. */
    @MainThread
    private void showMode() {
        CameraView camera = mCameraView;
        if (camera == null) {
            return;
        }
        for (int i = 0; i < mModes.getChildCount(); i++) {
            View tab = mModes.getChildAt(i);
            tab.setSelected(tab.getTag() == mMode);
            if (tab.isSelected()) {
                tab.requestRectangleOnScreen(new Rect(0, 0, tab.getWidth(), tab.getHeight()));
            }
        }
        mCapture.setVisibility(mMode.usesShutter() ? View.VISIBLE : View.GONE);
        mRecord.setVisibility(mMode.usesShutter() ? View.GONE : View.VISIBLE);
        mRecord.setBackgroundResource(mMode == Mode.PANORAMA ? R.drawable.shutter_sweep
                : mMode == Mode.BRACKET ? R.drawable.shutter_photo : R.drawable.shutter_record);
        mRecord.setContentDescription(getString(mMode == Mode.PANORAMA ? R.string.camera_sweep
                : mMode == Mode.BRACKET ? R.string.camera_bracket : R.string.camera_record));
        // The timer counts pictures down; a recording, a sweep or a bracket starts at the tap.
        mTimer.setVisibility(mMode.usesShutter() ? View.VISIBLE : View.GONE);
        if (!mMode.usesShutter()) {
            camera.setCaptureDelay(0);
        }
        showTimer();
        showFlash();
        // What else the lens can do is known once it opens.
        if (!camera.isOpen()) {
            return;
        }
        camera.setPhotoMode(mMode.photoMode);
        if (mMode != Mode.VIDEO && camera.isTorchEnabled()) {
            camera.setTorchEnabled(false);
            showFlash();
        }
        // A photo mode, and a panorama, take the camera's exposure into their own hands.
        boolean pro = (mMode == Mode.PHOTO || mMode == Mode.VIDEO) && mProControls.hasAny();
        mPro.setVisibility(pro ? View.VISIBLE : View.GONE);
        showPro(pro && mProWanted);
    }

    /** Fills the pill with a button for each zoom preset the lens suggests. */
    @MainThread
    private void showZoomPresets() {
        CameraView camera = mCameraView;
        if (camera == null) {
            return;
        }
        mZoomPresets.removeAllViews();
        List<ZoomPreset> presets = camera.getZoomPresets();
        // A single stop is no choice at all.
        mZoomPresets.setVisibility(presets.size() < 2 ? View.GONE : View.VISIBLE);
        LayoutInflater inflater = getLayoutInflater();
        for (ZoomPreset preset : presets) {
            TextView button = (TextView) inflater.inflate(
                    R.layout.zoom_preset, mZoomPresets, false);
            button.setText(getString(R.string.zoom_preset, preset.getLabel()));
            button.setTag(preset.getRatio());
            button.setOnClickListener(
                    v -> camera.setZoomRatio(preset.getRatio(), true /* animate */));
            mZoomPresets.addView(button);
        }
        highlightZoomPreset(camera.getZoomRatio());
    }

    /**
     * Highlights the preset nearest the zoom. Nearest as a ratio, so 0.5x is as far below 1x as 2x
     * is above it.
     */
    @MainThread
    private void highlightZoomPreset(float zoomRatio) {
        View nearest = null;
        double nearestDistance = Double.MAX_VALUE;
        for (int i = 0; i < mZoomPresets.getChildCount(); i++) {
            View button = mZoomPresets.getChildAt(i);
            double distance = Math.abs(Math.log((Float) button.getTag() / zoomRatio));
            if (distance < nearestDistance) {
                nearest = button;
                nearestDistance = distance;
            }
        }
        for (int i = 0; i < mZoomPresets.getChildCount(); i++) {
            View button = mZoomPresets.getChildAt(i);
            button.setSelected(button == nearest);
        }
    }

    /** Steps the flash on: auto, on, off. In Video it's the torch, on or off. */
    @MainThread
    private void stepFlash() {
        CameraView camera = mCameraView;
        if (camera == null) {
            return;
        }
        if (mMode == Mode.VIDEO) {
            camera.setTorchEnabled(!camera.isTorchEnabled());
        } else {
            CameraView.Flash[] flashes = CameraView.Flash.values();
            camera.setFlash(flashes[(camera.getFlash().ordinal() + 1) % flashes.length]);
        }
        showFlash();
    }

    /** Shows the flash where the lens has one and the mode fires it. */
    @MainThread
    private void showFlash() {
        CameraView camera = mCameraView;
        if (camera == null) {
            return;
        }
        // A photo mode never fires the flash, and a panorama has no moment to fire it at.
        boolean offered = camera.hasFlash() && (mMode == Mode.PHOTO || mMode == Mode.VIDEO);
        mFlash.setVisibility(offered ? View.VISIBLE : View.GONE);
        if (mMode == Mode.VIDEO) {
            boolean torch = camera.isTorchEnabled();
            show(mFlash, torch ? R.drawable.ic_flash_on : R.drawable.ic_flash_off,
                    torch ? R.string.camera_torch_on : R.string.camera_torch_off);
            return;
        }
        switch (camera.getFlash()) {
            case ON:
                show(mFlash, R.drawable.ic_flash_on, R.string.camera_flash_on);
                break;
            case OFF:
                show(mFlash, R.drawable.ic_flash_off, R.string.camera_flash_off);
                break;
            case AUTO:
            default:
                show(mFlash, R.drawable.ic_flash_auto, R.string.camera_flash_auto);
                break;
        }
    }

    /** The self-timer's delay after this one, round to off. */
    @AnyThread
    @VisibleForTesting
    static long nextTimerDelay(long delayMillis) {
        for (int i = 0; i < TIMER_DELAYS.length; i++) {
            if (TIMER_DELAYS[i] == delayMillis) {
                return TIMER_DELAYS[(i + 1) % TIMER_DELAYS.length];
            }
        }
        return TIMER_DELAYS[0];
    }

    /** Shows the self-timer's delay. CameraView counts it down on the preview itself. */
    @MainThread
    private void showTimer() {
        CameraView camera = mCameraView;
        if (camera == null) {
            return;
        }
        long delay = camera.getCaptureDelay();
        if (delay >= TIMER_DELAYS[2]) {
            show(mTimer, R.drawable.ic_timer_10, R.string.camera_timer_10);
        } else if (delay > 0) {
            show(mTimer, R.drawable.ic_timer_3, R.string.camera_timer_3);
        } else {
            show(mTimer, R.drawable.ic_timer_off, R.string.camera_timer_off);
        }
    }

    /** Shows or hides the pro panel, lighting the button while it shows. */
    @MainThread
    private void showPro(boolean shown) {
        mProControls.setShown(shown);
        mPro.setActivated(shown);
    }

    /** Starts or stops a recording in Video, or a sweep in Panorama. */
    @MainThread
    private void onRecordClicked() {
        CameraView camera = mCameraView;
        if (camera == null) {
            return;
        }
        // The camera and microphone were granted before the shutter showed, but either can be
        // revoked while the app is in the background.
        Context context = requireContext();
        if (ContextCompat.checkSelfPermission(context, Manifest.permission.CAMERA)
                != PackageManager.PERMISSION_GRANTED
                || ContextCompat.checkSelfPermission(context, Manifest.permission.RECORD_AUDIO)
                != PackageManager.PERMISSION_GRANTED) {
            return;
        }
        if (mMode == Mode.BRACKET) {
            takeBracket(camera);
        } else if (mMode == Mode.PANORAMA) {
            if (camera.isCapturingPanorama()) {
                camera.stopPanorama();
                showSweeping(false);
                mBusy.setVisibility(View.VISIBLE);
            } else if (camera.startPanorama(CameraView.PanoramaMode.PANORAMA, mPanoramaListener)) {
                showSweeping(true);
            } else {
                report(R.string.camera_panorama_unavailable);
            }
        } else if (camera.isRecording()) {
            camera.stopRecording();
            onRecordStop();
        } else {
            camera.startRecording();
            if (camera.isRecording()) {
                onRecordStart();
            }
        }
    }

    /**
     * Takes three pictures two stops apart, for an HDR merge, each filed in the gallery. The
     * shutter rings meanwhile, and the metered picture becomes the last capture.
     */
    @MainThread
    private void takeBracket(@NonNull CameraView camera) {
        mBusy.setVisibility(View.VISIBLE);
        mRecord.setEnabled(false);
        setChangesAllowed(false);
        camera.takeBracket(Bracket.exposure(-2, 0, 2), new Bracket.Callback() {
            @Override
            public void onBracketImageSaved(@NonNull Uri uri, float step) {
                if (getView() != null && Math.abs(step) < 0.1f) {
                    showLastCapture(uri);
                }
            }

            @Override
            public void onBracketFinished(int count) {
                if (getView() == null) {
                    return;
                }
                mBusy.setVisibility(View.GONE);
                mRecord.setEnabled(true);
                setChangesAllowed(true);
                if (count > 0) {
                    Toast.makeText(requireContext(), getString(R.string.bracket_taken, count),
                            Toast.LENGTH_SHORT).show();
                } else {
                    report(R.string.camera_failed);
                }
            }
        });
    }

    /** Hears how a sweep ends. CameraView draws its guide over the preview itself. */
    private final CameraView.PanoramaListener mPanoramaListener =
            new CameraView.PanoramaListener() {
                @Override
                public void onPanoramaSaved(@NonNull Uri uri) {
                    showSweeping(false);
                    mBusy.setVisibility(View.GONE);
                    showLastCapture(uri);
                }

                @Override
                public void onPanoramaFailed() {
                    showSweeping(false);
                    mBusy.setVisibility(View.GONE);
                    report(R.string.camera_failed);
                }
            };

    /** Shows a sweep running: its shutter stops it, and nothing else may change meanwhile. */
    @MainThread
    private void showSweeping(boolean sweeping) {
        if (getView() == null) {
            return;
        }
        mRecord.setActivated(sweeping);
        mRecord.setContentDescription(getString(sweeping
                ? R.string.camera_finish_sweep : R.string.camera_sweep));
        setChangesAllowed(!sweeping);
        // Aiming straight up lays the phone face down, which turns the screen off on a phone
        // that watches for it, and with it the camera.
        requireView().setKeepScreenOn(sweeping);
        // A sweep turns the phone every way, and the screen turning with it would close the
        // camera halfway round.
        requireActivity().setRequestedOrientation(sweeping
                ? ActivityInfo.SCREEN_ORIENTATION_LOCKED
                : ActivityInfo.SCREEN_ORIENTATION_UNSPECIFIED);
    }

    @Override
    protected void onRecordStart() {
        super.onRecordStart();
        mRecord.setActivated(true);
        mRecord.setContentDescription(getString(R.string.camera_stop_recording));
        setChangesAllowed(false);
        mRecordedMillis = 0;
        mRecordingTime.setBase(SystemClock.elapsedRealtime());
        mRecordingTime.setVisibility(View.VISIBLE);
        mRecordingTime.start();
        CameraView camera = mCameraView;
        mLastCapture.setVisibility(View.INVISIBLE);
        mPause.setImageResource(R.drawable.ic_pause);
        mPause.setVisibility(camera != null && camera.isRecordingPauseSupported()
                ? View.VISIBLE : View.GONE);
    }

    @Override
    protected void onRecordStop() {
        super.onRecordStop();
        mRecord.setActivated(false);
        mRecord.setContentDescription(getString(R.string.camera_record));
        setChangesAllowed(true);
        mRecordingTime.stop();
        mRecordingTime.setVisibility(View.GONE);
        mPause.setVisibility(View.GONE);
        mLastCapture.setVisibility(View.VISIBLE);
    }

    /** Pauses the recording, or resumes it, holding its time still meanwhile. */
    @MainThread
    private void togglePause() {
        CameraView camera = mCameraView;
        if (camera == null || !camera.isRecording()) {
            return;
        }
        if (camera.isRecordingPaused()) {
            camera.resumeRecording();
            mRecordingTime.setBase(SystemClock.elapsedRealtime() - mRecordedMillis);
            mRecordingTime.start();
            show(mPause, R.drawable.ic_pause, R.string.camera_pause);
        } else {
            camera.pauseRecording();
            mRecordedMillis = SystemClock.elapsedRealtime() - mRecordingTime.getBase();
            mRecordingTime.stop();
            show(mPause, R.drawable.ic_play, R.string.camera_resume);
        }
    }

    /** Lets the mode, lens and settings change, or holds them while a capture runs. */
    @MainThread
    private void setChangesAllowed(boolean allowed) {
        for (int i = 0; i < mModes.getChildCount(); i++) {
            mModes.getChildAt(i).setEnabled(allowed);
        }
        View view = getView();
        if (view != null) {
            View toggle = view.findViewById(com.xlythe.view.camera.R.id.toggle);
            toggle.setEnabled(allowed);
            // Its icon is its background, which has no disabled look of its own.
            toggle.setAlpha(allowed ? 1f : DISABLED_ALPHA);
            view.findViewById(R.id.settings).setEnabled(allowed);
        }
    }

    /**
     * Called as the picture is exposed. The library has played the shutter click; blinking the
     * preview shows the moment too, as camera apps do. A night picture then takes a moment to
     * process, so the shutter rings until it's filed.
     */
    @Override
    public void onShutter() {
        View camera = requireView().findViewById(com.xlythe.view.camera.R.id.camera);
        camera.animate().cancel();
        camera.setAlpha(0f);
        camera.animate().alpha(1f).setDuration(SHUTTER_BLINK_MILLIS);
        if (mMode == Mode.NIGHT) {
            mBusy.setVisibility(View.VISIBLE);
        }
    }

    /** Called once a picture is filed in the gallery. A RAW picture's DNG comes last. */
    @Override
    public void onImageSaved(@NonNull Uri uri) {
        mBusy.setVisibility(View.GONE);
        showLastCapture(uri);
    }

    /** Called once a recording is filed in the gallery. */
    @Override
    public void onVideoSaved(@NonNull Uri uri) {
        showLastCapture(uri);
    }

    @Override
    public void onFailure() {
        if (getView() != null) {
            mBusy.setVisibility(View.GONE);
            report(R.string.camera_failed);
        }
    }

    /** Shows a capture as the last one, its thumbnail made off the main thread. */
    @MainThread
    private void showLastCapture(@NonNull Uri uri) {
        mLastCaptureUri = uri;
        mLastCapture.setEnabled(true);
        Context context = requireContext().getApplicationContext();
        int size = getResources().getDimensionPixelSize(R.dimen.last_capture_size);
        THUMBNAILS.execute(() -> {
            Bitmap thumbnail = Thumbnails.load(context, uri, size);
            mHandler.post(() -> {
                if (getView() != null && uri.equals(mLastCaptureUri)) {
                    mLastCapture.setImageBitmap(thumbnail);
                }
            });
        });
    }

    /** Sets an icon button's icon, and what it says to accessibility services. */
    private void show(@NonNull ImageButton button, @DrawableRes int icon, @StringRes int label) {
        button.setImageResource(icon);
        button.setContentDescription(getString(label));
    }

    private void report(@StringRes int message) {
        Toast.makeText(requireContext(), message, Toast.LENGTH_SHORT).show();
    }

    /**
     * Pads a bar clear of the system bars on every side but the one it faces away from, keeping
     * its own padding. Its background, a scrim, still runs under the system bars.
     */
    private static void insetFromSystemBars(@NonNull View bar) {
        int left = bar.getPaddingLeft();
        int top = bar.getPaddingTop();
        int right = bar.getPaddingRight();
        int bottom = bar.getPaddingBottom();
        int gravity = Gravity.getAbsoluteGravity(
                ((FrameLayout.LayoutParams) bar.getLayoutParams()).gravity,
                ViewCompat.getLayoutDirection(bar));
        ViewCompat.setOnApplyWindowInsetsListener(bar, (v, windowInsets) -> {
            Insets insets = windowInsets.getInsets(WindowInsetsCompat.Type.systemBars()
                    | WindowInsetsCompat.Type.displayCutout());
            int vertical = gravity & Gravity.VERTICAL_GRAVITY_MASK;
            int horizontal = gravity & Gravity.HORIZONTAL_GRAVITY_MASK;
            v.setPadding(
                    left + (horizontal == Gravity.RIGHT ? 0 : insets.left),
                    top + (vertical == Gravity.BOTTOM ? 0 : insets.top),
                    right + (horizontal == Gravity.LEFT ? 0 : insets.right),
                    bottom + (vertical == Gravity.TOP ? 0 : insets.bottom));
            return windowInsets;
        });
    }
}
