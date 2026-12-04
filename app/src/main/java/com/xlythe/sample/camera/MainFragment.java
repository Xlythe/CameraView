package com.xlythe.sample.camera;

import static com.xlythe.sample.camera.MainActivity.TAG;

import android.content.Context;
import android.graphics.RectF;
import android.net.Uri;
import android.os.Bundle;
import android.util.Log;
import android.view.LayoutInflater;
import android.view.MotionEvent;
import android.view.View;
import android.view.ViewGroup;
import android.widget.CompoundButton;
import android.widget.Button;
import android.widget.CheckBox;
import android.widget.ImageButton;
import android.widget.SeekBar;
import android.widget.TextView;
import android.widget.Toast;

import com.xlythe.fragment.camera.CameraFragment;
import com.xlythe.view.camera.CameraReadings;
import com.xlythe.view.camera.CameraView;
import com.xlythe.view.camera.MediaTags;
import com.xlythe.view.camera.ZoomPreset;

import java.io.IOException;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.TimeUnit;

import androidx.annotation.AnyThread;
import androidx.annotation.DrawableRes;
import androidx.annotation.MainThread;
import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import androidx.annotation.StringRes;
import androidx.annotation.VisibleForTesting;
import androidx.navigation.fragment.NavHostFragment;

/**
 * MainFragment demonstrates the standard usage of the CameraView library.
 * By extending CameraFragment, the library automatically manages camera lifecycle,
 * background thread operations, permissions, and UI binding to layout controls.
 */
public class MainFragment extends CameraFragment {
    /** Where a held burst stops on its own, so one held by mistake does not fill the gallery. */
    private static final int MAX_BURST_PICTURES = 50;

    /** How long the preview takes to come back after blinking for a picture. */
    private static final long SHUTTER_BLINK_MILLIS = 150;

    /**
     * The photo modes there are buttons for, in the order the row shows them. HDR has none of
     * its own: it is part of the HDR switch.
     */
    private static final int[] PHOTO_MODES = {
            CameraView.PhotoMode.BACKGROUND_BLUR,
            CameraView.PhotoMode.NIGHT,
            CameraView.PhotoMode.FACE_RETOUCH,
            CameraView.PhotoMode.AUTO,
    };

    /** Saved-state key for the mode picked in the row. */
    private static final String EXTRA_PICKED_PHOTO_MODE = "picked_photo_mode";

    /** The mode picked in the row, or none; while none is, the HDR switch's mode applies. */
    @CameraView.PhotoMode
    private int mPickedPhotoMode = CameraView.PhotoMode.NONE;

    /**
     * The time-lapse speeds the speed button steps through after a normal recording: a crowd at
     * ten times, clouds at thirty, a sunset at a hundred and twenty.
     */
    private static final int[] TIME_LAPSE_SPEEDS = {10, 30, 120};

    /** The frame rate a slow-motion recording plays back at, which makes its rate a speed. */
    private static final int SLOW_MOTION_PLAYBACK_FRAME_RATE = 30;

    /** The colour temperatures the white balance button offers after the presets: tungsten, sun. */
    private static final int[] TEMPERATURES = {3200, 5600};

    /** The CameraView the zoom presets drive, held while the view exists. */
    @Nullable
    private CameraView mCameraView;

    /** The row the zoom preset buttons go in, once the camera says what they are. */
    @Nullable
    private ViewGroup mZoomPresets;

    /** The row of photo mode buttons, one for each mode the camera has. */
    @Nullable
    private ViewGroup mPhotoModes;

    /** The exposure compensation row, shown only where the camera can compensate. */
    @Nullable
    private View mExposureControl;
    /** Steps the ISO through a few stops, auto first. */
    private Button mIso;
    /** Steps the shutter through a few speeds, auto first. */
    private Button mShutter;
    /** What the camera last said it exposes at, or null. */
    @Nullable
    private CameraReadings mReadings;

    /** Picks the exposure compensation index; its progress is the index less the minimum. */
    @Nullable
    private SeekBar mExposureSlider;

    /** Shows what the picked index is worth, in EV. */
    @Nullable
    private TextView mExposureValue;

    /** Steps through white balance: auto, the camera's presets, then {@link #TEMPERATURES}. */
    @Nullable
    private Button mWhiteBalance;

    /** Takes a DNG beside each JPEG, shown only where the camera can. */
    @Nullable
    private CheckBox mRaw;

    /**
     * Captures in HDR: Ultra HDR pictures and HDR video, each where this lens can, shown where it
     * can do either. Where the display can show HDR as well, the preview turns HDR with it.
     */
    @Nullable
    private CheckBox mHdr;

    /** Makes pictures motion photos, shown only where the camera can take them. */
    @Nullable
    private CheckBox mMotionPhoto;

    /** Turns the palm timer on and off, shown only where the timer can run. */
    @Nullable
    private CheckBox mPalmTimerToggle;

    /** Starts the self-timer on a raised palm while it is on; null while there is no view. */
    @Nullable
    private PalmTimer mPalmTimer;

    /** Shows the speed the next recording plays at, and steps it on a tap. */
    @Nullable
    private Button mSpeed;

    /** Opens the last picture filed in the viewer. */
    @Nullable
    private View mViewLast;

    /** The last picture filed, or null before one is. */
    @Nullable
    private Uri mLastPicture;

    @Override
    public View onCreateView(@NonNull LayoutInflater inflater, @Nullable ViewGroup container, @Nullable Bundle savedInstanceState) {
        // The layout contains a CameraView and control buttons (capture, confirm, cancel).
        // CameraFragment automatically binds to these controls using their resource IDs.
        return inflater.inflate(R.layout.fragment_main, container, false);
    }

    /** Labels the speed button once the camera has restored the speed it was left at. */
    @Override
    public void onViewStateRestored(@Nullable Bundle savedInstanceState) {
        super.onViewStateRestored(savedInstanceState);
        showSpeed();
    }

    @Override
    public void onViewCreated(@NonNull View view, @Nullable Bundle savedInstanceState) {
        super.onViewCreated(view, savedInstanceState);
        if (savedInstanceState != null) {
            mPickedPhotoMode = savedInstanceState.getInt(
                    EXTRA_PICKED_PHOTO_MODE, CameraView.PhotoMode.NONE);
        }
        mCameraView = view.findViewById(R.id.camera);
        // The volume keys take pictures here, as in a phone's camera app, and held they record.
        // Keys reach the focused view, and nothing on this screen takes text, so the camera
        // holds the focus.
        mCameraView.setVolumeKeysEnabled(true);
        mCameraView.setFocusableInTouchMode(true);
        mCameraView.requestFocus();
        mZoomPresets = view.findViewById(R.id.zoom_presets);
        mPhotoModes = view.findViewById(R.id.photo_modes);
        mExposureControl = view.findViewById(R.id.exposure_control);
        mIso = view.findViewById(R.id.iso);
        mShutter = view.findViewById(R.id.shutter);
        mIso.setOnClickListener(v -> {
            CameraView cameraView = mCameraView;
            if (cameraView != null) {
                cameraView.setIso(nextStop(ISO_STOPS, cameraView.getIso(),
                        cameraView.getMinIso(), cameraView.getMaxIso()));
                showProControls();
            }
        });
        mShutter.setOnClickListener(v -> {
            CameraView cameraView = mCameraView;
            if (cameraView != null) {
                int current = (int) Math.round(1.0 / Math.max(1e-9,
                        cameraView.getExposureTime(TimeUnit.NANOSECONDS) / 1e9));
                long min = cameraView.getMinExposureTime(TimeUnit.NANOSECONDS);
                long max = cameraView.getMaxExposureTime(TimeUnit.NANOSECONDS);
                int next = nextStop(SHUTTER_STOPS,
                        cameraView.getExposureTime(TimeUnit.NANOSECONDS) == 0 ? 0 : current,
                        (int) Math.ceil(1e9 / Math.max(1, max)), (int) (1e9 / Math.max(1, min)));
                cameraView.setExposureTime(next == 0 ? CameraView.EXPOSURE_TIME_AUTO
                        : TimeUnit.SECONDS.toNanos(1) / next, TimeUnit.NANOSECONDS);
                showProControls();
            }
        });
        // A pro camera's readout: what the camera chose, on whichever control is on auto.
        mCameraView.setOnCameraReadingsListener(readings -> {
            mReadings = readings;
            showProControls();
        });
        mExposureSlider = view.findViewById(R.id.exposure_slider);
        mExposureValue = view.findViewById(R.id.exposure_value);
        mWhiteBalance = view.findViewById(R.id.white_balance);
        mRaw = view.findViewById(R.id.raw);
        mHdr = view.findViewById(R.id.hdr);
        mMotionPhoto = view.findViewById(R.id.motion_photo);
        mPalmTimerToggle = view.findViewById(R.id.palm_timer);
        mSpeed = view.findViewById(R.id.speed);
        mViewLast = view.findViewById(R.id.view_last);
        // HDR and RAW are each a picture format, so turning one on turns the other off.
        if (mHdr != null) {
            mHdr.setOnCheckedChangeListener((button, checked) -> {
                if (checked && mRaw != null) {
                    mRaw.setChecked(false);
                }
                applyCaptureFormat();
            });
        }
        mRaw.setOnCheckedChangeListener((button, checked) -> {
            if (checked && mHdr != null) {
                mHdr.setChecked(false);
            }
            applyCaptureFormat();
        });
        mMotionPhoto.setOnCheckedChangeListener((button, checked) -> {
            CameraView cameraView = mCameraView;
            if (cameraView != null) {
                cameraView.setMotionPhotoEnabled(checked);
            }
        });
        // A raised palm starts the self-timer, as in Samsung's camera. Off until it is turned on,
        // and offered only where the palm detector can run.
        mPalmTimer = new PalmTimer(requireContext(), mCameraView, new PalmTimer.Listener() {
            @Override
            public void onPalm() {
                startSelfTimer();
            }

            @Override
            public void onUnavailable() {
                if (mPalmTimerToggle != null) {
                    mPalmTimerToggle.setChecked(false);
                }
                report(getString(R.string.palm_timer_unavailable));
            }
        });
        mPalmTimerToggle.setVisibility(PalmTimer.isOffered() ? View.VISIBLE : View.GONE);
        // The timer reads the camera's frames, which a photo mode hands out to nothing, so the two
        // take turns: turning the timer on sets the mode aside, and picking a mode turns it off.
        mPalmTimerToggle.setOnCheckedChangeListener((button, checked) -> {
            CameraView cameraView = mCameraView;
            if (checked && cameraView != null) {
                mPickedPhotoMode = CameraView.PhotoMode.NONE;
                highlightPhotoMode(mPickedPhotoMode);
                cameraView.setPhotoMode(CameraView.PhotoMode.NONE);
            }
            if (mPalmTimer != null) {
                mPalmTimer.setEnabled(checked);
            }
            if (!checked && cameraView != null) {
                cameraView.setPhotoMode(photoModeWanted(cameraView));
            }
        });
        // Holding capture records, so a time-lapse is made by holding it above 1x, and a
        // slow-motion video by holding it below.
        mSpeed.setOnClickListener(v -> {
            CameraView cameraView = mCameraView;
            if (cameraView != null) {
                int[] next = nextSpeed(cameraView.getTimeLapseSpeed(),
                        cameraView.getSlowMotionFrameRate(),
                        cameraView.getSupportedSlowMotionFrameRates());
                cameraView.setTimeLapseSpeed(next[0]);
                cameraView.setSlowMotionFrameRate(next[1]);
                showSpeed();
            }
        });
        showSpeed();
        // The DNG of a RAW capture is filed last, so it is the one the viewer opens.
        mViewLast.setOnClickListener(v -> {
            if (mLastPicture != null) {
                NavHostFragment.findNavController(this).navigate(R.id.viewer_fragment,
                        ViewerFragment.arguments(mLastPicture));
            }
        });
        mViewLast.setEnabled(mLastPicture != null);
        // Heard for a pinch as well as for a tap on a preset, so the highlight follows the zoom
        // however it got there.
        mCameraView.setOnZoomChangedListener(this::highlightZoomPreset);
        // A tap follows what it lands on, as a phone's camera app does, with a box around it.
        SubjectBox subjectBox = view.findViewById(R.id.subject_box);
        mCameraView.setSubjectTrackingListener(new CameraView.SubjectTrackingListener() {
            @Override
            public void onSubjectTracked(@NonNull RectF bounds) {
                subjectBox.show(bounds);
            }

            @Override
            public void onSubjectLost() {
                subjectBox.hide();
            }
        });
        // A swipe up or down, or two taps, switches cameras, as in Samsung's camera and Instagram.
        // Through the toggle, so that it shows which lens is in use.
        CompoundButton toggle = view.findViewById(com.xlythe.view.camera.R.id.toggle);
        mCameraView.setGestureEnabled(CameraView.Gesture.SWIPE_VERTICAL, true);
        mCameraView.setGestureEnabled(CameraView.Gesture.DOUBLE_TAP, true);
        mCameraView.setOnGestureListener(gesture -> {
            if (toggle != null && toggle.getVisibility() == View.VISIBLE) {
                toggle.toggle();
            }
        });
        mExposureSlider.setOnSeekBarChangeListener(new SeekBar.OnSeekBarChangeListener() {
            @Override
            public void onProgressChanged(SeekBar seekBar, int progress, boolean fromUser) {
                CameraView cameraView = mCameraView;
                if (!fromUser || cameraView == null) {
                    return;
                }
                int index = cameraView.getMinExposureCompensation() + progress;
                cameraView.setExposureCompensation(index);
                showExposureValue(index, cameraView.getExposureCompensationStep());
            }

            @Override
            public void onStartTrackingTouch(SeekBar seekBar) {}

            @Override
            public void onStopTrackingTouch(SeekBar seekBar) {}
        });
        mWhiteBalance.setOnClickListener(button -> {
            CameraView cameraView = mCameraView;
            if (cameraView != null) {
                stepWhiteBalance(cameraView);
                showWhiteBalance();
            }
        });
        Button burst = view.findViewById(R.id.burst);
        burst.setOnTouchListener((button, event) -> onBurstTouched(burst, event));
    }

    /**
     * Takes pictures for as long as the burst button is held, counting them on the button, and
     * says how many were filed once it is let go.
     */
    private boolean onBurstTouched(Button burst, MotionEvent event) {
        CameraView camera = mCameraView;
        if (camera == null) {
            return false;
        }
        switch (event.getActionMasked()) {
            case MotionEvent.ACTION_DOWN:
                burst.setPressed(true);
                camera.startBurst(MAX_BURST_PICTURES, new CameraView.OnBurstListener() {
                    /** How many pictures have been filed so far. */
                    private int mSaved;

                    @Override
                    public void onBurstImageSaved(@NonNull Uri uri) {
                        mSaved++;
                        if (!isAdded()) {
                            return;
                        }
                        burst.setText(getString(R.string.btn_burst_count, mSaved));
                    }

                    @Override
                    public void onBurstFinished(int count) {
                        if (!isAdded()) {
                            return;
                        }
                        burst.setText(R.string.btn_burst);
                        report(getResources().getQuantityString(
                                R.plurals.burst_saved, count, count));
                    }
                });
                return true;
            case MotionEvent.ACTION_UP:
                burst.performClick();
                // Fall-through
            case MotionEvent.ACTION_CANCEL:
                burst.setPressed(false);
                camera.stopBurst();
                return true;
            default:
                return true;
        }
    }

    @Override
    public void onDestroyView() {
        mCameraView = null;
        mZoomPresets = null;
        mPhotoModes = null;
        mExposureControl = null;
        mIso = null;
        mShutter = null;
        mExposureSlider = null;
        mExposureValue = null;
        mWhiteBalance = null;
        mRaw = null;
        mHdr = null;
        mMotionPhoto = null;
        if (mPalmTimer != null) {
            mPalmTimer.release();
            mPalmTimer = null;
        }
        mPalmTimerToggle = null;
        mSpeed = null;
        mViewLast = null;
        super.onDestroyView();
    }

    @Override
    public void onSaveInstanceState(@NonNull Bundle outState) {
        super.onSaveInstanceState(outState);
        outState.putInt(EXTRA_PICKED_PHOTO_MODE, mPickedPhotoMode);
    }

    @Override
    public void onCameraOpened() {
        super.onCameraOpened();
        if (mPalmTimer != null) {
            mPalmTimer.onCameraOpened();
        }
        showZoomPresets();
        showExposureControl();
        showWhiteBalance();
        showCaptureOptions();
    }

    @Override
    protected void onToggle() {
        super.onToggle();
        // The presets belong to the lens, and the other one may have different stops. So may its
        // exposure range and step, its white balances and its photo modes.
        showZoomPresets();
        showExposureControl();
        showWhiteBalance();
        showCaptureOptions();
    }

    /**
     * Offers what this lens can capture, and captures as the switches and the row say.
     *
     * <p>What the camera writes is asked of it with no photo mode on, since a mode writes JPEGs,
     * and the mode goes back on last.</p>
     */
    @MainThread
    private void showCaptureOptions() {
        CameraView cameraView = mCameraView;
        if (cameraView == null) {
            return;
        }
        cameraView.setPhotoMode(CameraView.PhotoMode.NONE);
        showRaw();
        showHdr();
        showMotionPhoto();
        showSpeed();
        showPhotoModes();
        applyCaptureFormat();
    }

    /**
     * Fills the row with an icon for each photo mode the camera has. Tapping one turns its mode
     * on, and tapping it again turns it off; the one that is on is highlighted.
     */
    @MainThread
    private void showPhotoModes() {
        CameraView cameraView = mCameraView;
        ViewGroup row = mPhotoModes;
        if (cameraView == null || row == null) {
            return;
        }
        row.removeAllViews();
        LayoutInflater inflater = getLayoutInflater();
        List<Integer> supported = cameraView.getSupportedPhotoModes();
        if (!supported.contains(mPickedPhotoMode)) {
            mPickedPhotoMode = CameraView.PhotoMode.NONE;
        }
        for (int photoMode : PHOTO_MODES) {
            if (!supported.contains(photoMode)) {
                continue;
            }
            ImageButton button = (ImageButton) inflater.inflate(R.layout.photo_mode, row, false);
            button.setImageResource(photoModeIcon(photoMode));
            button.setContentDescription(getString(photoModeDescription(photoMode)));
            button.setTag(photoMode);
            button.setOnClickListener(v -> {
                mPickedPhotoMode = mPickedPhotoMode == photoMode
                        ? CameraView.PhotoMode.NONE : photoMode;
                if (mPickedPhotoMode != CameraView.PhotoMode.NONE && isPalmTimerOn()) {
                    // Its listener lets the frames go, so the mode is not refused.
                    mPalmTimerToggle.setChecked(false);
                }
                cameraView.setPhotoMode(photoModeWanted(cameraView));
                highlightPhotoMode(mPickedPhotoMode);
            });
            row.addView(button);
        }
        row.setVisibility(row.getChildCount() == 0 ? View.GONE : View.VISIBLE);
        highlightPhotoMode(mPickedPhotoMode);
    }

    /**
     * The photo mode to take pictures in: the one picked in the row, or, with none picked and
     * HDR on, HDR, which runs through the phone maker's HDR where it has one, writing Ultra HDR
     * beside it where the camera can. None while the palm timer reads the frames.
     */
    @CameraView.PhotoMode
    private int photoModeWanted(@NonNull CameraView cameraView) {
        if (mPickedPhotoMode != CameraView.PhotoMode.NONE) {
            return mPickedPhotoMode;
        }
        if (isPalmTimerOn()) {
            return CameraView.PhotoMode.NONE;
        }
        boolean hdr = mHdr != null && mHdr.isChecked();
        return hdr && cameraView.isPhotoModeSupported(CameraView.PhotoMode.HDR)
                ? CameraView.PhotoMode.HDR : CameraView.PhotoMode.NONE;
    }

    /** Whether the palm timer is turned on, and so reading the camera's frames. */
    private boolean isPalmTimerOn() {
        return mPalmTimerToggle != null && mPalmTimerToggle.isChecked();
    }

    /** Highlights the button for the mode that is on, if there is one. */
    @MainThread
    private void highlightPhotoMode(@CameraView.PhotoMode int photoMode) {
        if (mPhotoModes == null) {
            return;
        }
        for (int i = 0; i < mPhotoModes.getChildCount(); i++) {
            View button = mPhotoModes.getChildAt(i);
            button.setSelected(Integer.valueOf(photoMode).equals(button.getTag()));
        }
    }

    /** The icon for a photo mode's button. */
    @DrawableRes
    @VisibleForTesting
    static int photoModeIcon(@CameraView.PhotoMode int photoMode) {
        switch (photoMode) {
            case CameraView.PhotoMode.BACKGROUND_BLUR:
                return R.drawable.ic_photo_mode_background_blur;
            case CameraView.PhotoMode.NIGHT:
                return R.drawable.ic_photo_mode_night;
            case CameraView.PhotoMode.FACE_RETOUCH:
                return R.drawable.ic_photo_mode_face_retouch;
            case CameraView.PhotoMode.AUTO:
            default:
                return R.drawable.ic_photo_mode_auto;
        }
    }

    /** What a photo mode's button turns on, for accessibility services. */
    @StringRes
    @VisibleForTesting
    static int photoModeDescription(@CameraView.PhotoMode int photoMode) {
        switch (photoMode) {
            case CameraView.PhotoMode.BACKGROUND_BLUR:
                return R.string.photo_mode_background_blur;
            case CameraView.PhotoMode.NIGHT:
                return R.string.photo_mode_night;
            case CameraView.PhotoMode.FACE_RETOUCH:
                return R.string.photo_mode_face_retouch;
            case CameraView.PhotoMode.AUTO:
            default:
                return R.string.photo_mode_auto;
        }
    }

    /**
     * Starts the self-timer a raised palm asks for. The picture is taken the way the shutter
     * button takes it; until the view can count a capture down, it is taken at once.
     */
    @MainThread
    private void startSelfTimer() {
        CameraView cameraView = mCameraView;
        if (cameraView == null || !cameraView.isOpen()) {
            return;
        }
        cameraView.takePicture();
        onTakePicture();
    }

    /**
     * Offers slow motion where this lens records it, shows the speed the next recording plays at,
     * and goes back to normal speed on a lens that cannot keep the slow-motion rate asked for.
     */
    @MainThread
    private void showSpeed() {
        CameraView cameraView = mCameraView;
        if (cameraView == null || mSpeed == null) {
            return;
        }
        int rate = cameraView.getSlowMotionFrameRate();
        if (rate != 0 && !cameraView.getSupportedSlowMotionFrameRates().contains(rate)) {
            rate = 0;
            cameraView.setSlowMotionFrameRate(rate);
        }
        mSpeed.setText(rate == 0 ? getString(R.string.speed, cameraView.getTimeLapseSpeed())
                : getString(R.string.speed_slow, rate / SLOW_MOTION_PLAYBACK_FRAME_RATE));
    }

    /**
     * The speed after this one, as a time-lapse speed and a slow-motion frame rate, one of which
     * is normal: from a normal recording up through the time-lapse speeds, then through the
     * slow-motion rates this lens records at, and back to normal.
     */
    @VisibleForTesting
    static int[] nextSpeed(int timeLapseSpeed, int slowMotionFrameRate, List<Integer> rates) {
        if (slowMotionFrameRate != 0) {
            int next = rates.indexOf(slowMotionFrameRate) + 1;
            return new int[] {1, next > 0 && next < rates.size() ? rates.get(next) : 0};
        }
        for (int speed : TIME_LAPSE_SPEEDS) {
            if (speed > timeLapseSpeed) {
                return new int[] {speed, 0};
            }
        }
        return new int[] {1, rates.isEmpty() ? 0 : rates.get(0)};
    }

    /**
     * Offers HDR where this lens can take HDR pictures, through Ultra HDR or an HDR photo mode,
     * or record HDR video, and turns it off where it can do none of them. The preview follows on
     * its own where the display shows HDR.
     */
    @MainThread
    private void showHdr() {
        CameraView cameraView = mCameraView;
        if (cameraView == null || mHdr == null) {
            return;
        }
        boolean supported = cameraView.isPictureFormatSupported(CameraView.PictureFormat.ULTRA_HDR)
                || cameraView.isDynamicRangeSupported(CameraView.DynamicRange.HDR)
                || cameraView.isPhotoModeSupported(CameraView.PhotoMode.HDR);
        if (!supported) {
            mHdr.setChecked(false);
        }
        mHdr.setVisibility(supported ? View.VISIBLE : View.GONE);
    }

    /**
     * Captures as the toggles say, with what this lens can do: with HDR on, Ultra HDR pictures,
     * HDR video, and pictures through the HDR photo mode; with RAW on, a DNG beside each JPEG;
     * otherwise JPEG and SDR video. A mode picked in the row goes on last.
     */
    @MainThread
    private void applyCaptureFormat() {
        CameraView cameraView = mCameraView;
        if (cameraView == null) {
            return;
        }
        // The formats are the camera's own, which a photo mode would hide behind its JPEGs.
        cameraView.setPhotoMode(CameraView.PhotoMode.NONE);
        boolean hdr = mHdr != null && mHdr.isChecked();
        boolean raw = mRaw != null && mRaw.isChecked();
        cameraView.setDynamicRange(hdr
                && cameraView.isDynamicRangeSupported(CameraView.DynamicRange.HDR)
                ? CameraView.DynamicRange.HDR : CameraView.DynamicRange.SDR);
        CameraView.PictureFormat format = CameraView.PictureFormat.JPEG;
        if (hdr && cameraView.isPictureFormatSupported(CameraView.PictureFormat.ULTRA_HDR)) {
            format = CameraView.PictureFormat.ULTRA_HDR;
        } else if (raw) {
            format = CameraView.PictureFormat.RAW_JPEG;
        }
        if (cameraView.getPictureFormat() != format) {
            cameraView.setPictureFormat(format);
        }
        cameraView.setPhotoMode(photoModeWanted(cameraView));
    }

    /** Offers motion photos where this lens can take them, and keeps the switch's state. */
    @MainThread
    private void showMotionPhoto() {
        CameraView cameraView = mCameraView;
        if (cameraView == null || mMotionPhoto == null) {
            return;
        }
        mMotionPhoto.setChecked(cameraView.isMotionPhotoEnabled());
        mMotionPhoto.setVisibility(
                cameraView.isMotionPhotoSupported() ? View.VISIBLE : View.GONE);
    }

    /** Offers RAW where this lens can write it, and turns it off where it cannot. */
    @MainThread
    private void showRaw() {
        CameraView cameraView = mCameraView;
        if (cameraView == null || mRaw == null) {
            return;
        }
        boolean supported = cameraView.isPictureFormatSupported(CameraView.PictureFormat.RAW_JPEG);
        if (!supported) {
            mRaw.setChecked(false);
        }
        mRaw.setVisibility(supported ? View.VISIBLE : View.GONE);
    }

    /**
     * Sizes the exposure slider to the camera's range, or hides it where the camera cannot
     * compensate.
     */
    @MainThread
    private void showExposureControl() {
        CameraView cameraView = mCameraView;
        if (cameraView == null || mExposureControl == null || mExposureSlider == null) {
            return;
        }
        if (!cameraView.isExposureCompensationSupported()) {
            mExposureControl.setVisibility(View.GONE);
            return;
        }
        int min = cameraView.getMinExposureCompensation();
        int max = cameraView.getMaxExposureCompensation();
        int index = Math.max(min, Math.min(cameraView.getExposureCompensation(), max));
        mExposureSlider.setMax(max - min);
        mExposureSlider.setProgress(index - min);
        showExposureValue(index, cameraView.getExposureCompensationStep());
        mExposureControl.setVisibility(View.VISIBLE);
        showProControls();
    }

    /** The ISO stops the sample steps through, auto first. */
    private static final int[] ISO_STOPS = {CameraView.ISO_AUTO, 100, 400, 1600};

    /** The shutter speeds the sample steps through, as fractions of a second, auto first. */
    private static final int[] SHUTTER_STOPS = {0, 1000, 125, 30, 8};

    /** Shows the ISO and shutter controls where the camera exposes as told. */
    @MainThread
    private void showProControls() {
        CameraView cameraView = mCameraView;
        if (cameraView == null || mIso == null || mShutter == null) {
            return;
        }
        int visibility = cameraView.isManualExposureSupported() ? View.VISIBLE : View.GONE;
        mIso.setVisibility(visibility);
        mShutter.setVisibility(visibility);
        CameraReadings readings = mReadings;
        int iso = cameraView.getIso();
        if (iso != CameraView.ISO_AUTO) {
            mIso.setText(getString(R.string.iso_value, iso));
        } else if (readings != null && readings.getIso() > 0) {
            mIso.setText(getString(R.string.iso_auto_reading, readings.getIso()));
        } else {
            mIso.setText(R.string.iso_auto);
        }
        long nanos = cameraView.getExposureTime(TimeUnit.NANOSECONDS);
        long read = readings == null ? 0 : readings.getExposureTime(TimeUnit.NANOSECONDS);
        if (nanos != CameraView.EXPOSURE_TIME_AUTO) {
            mShutter.setText(getString(R.string.shutter_value, Math.round(1e9 / nanos)));
        } else if (read > 0) {
            mShutter.setText(getString(R.string.shutter_auto_reading, Math.round(1e9 / read)));
        } else {
            mShutter.setText(R.string.shutter_auto);
        }
    }

    /**
     * The stop after this one that falls within the camera's range, round to auto. Auto is always
     * in range.
     */
    @AnyThread
    @VisibleForTesting
    static int nextStop(int[] stops, int current, int least, int most) {
        int at = 0;
        for (int i = 0; i < stops.length; i++) {
            if (stops[i] == current) {
                at = i;
            }
        }
        for (int step = 1; step <= stops.length; step++) {
            int next = stops[(at + step) % stops.length];
            if (next == 0 || (next >= least && next <= most)) {
                return next;
            }
        }
        return 0;
    }

    @MainThread
    private void showExposureValue(int index, float step) {
        if (mExposureValue != null) {
            mExposureValue.setText(formatExposure(requireContext(), index, step));
        }
    }

    /**
     * Moves white balance on a step: to the next preset the camera offers, then to each of
     * {@link #TEMPERATURES} where it balances for a colour temperature, and round to auto.
     */
    @MainThread
    private static void stepWhiteBalance(@NonNull CameraView cameraView) {
        List<CameraView.WhiteBalance> presets =
                new ArrayList<>(cameraView.getSupportedWhiteBalances());
        int temperatures = cameraView.isColorTemperatureSupported() ? TEMPERATURES.length : 0;
        int current = presets.indexOf(cameraView.getWhiteBalance());
        for (int i = 0; i < TEMPERATURES.length; i++) {
            if (TEMPERATURES[i] == cameraView.getColorTemperature()) {
                current = presets.size() + i;
            }
        }
        int next = (current + 1) % (presets.size() + temperatures);
        if (next < presets.size()) {
            cameraView.setColorTemperature(CameraView.COLOR_TEMPERATURE_AUTO);
            cameraView.setWhiteBalance(presets.get(next));
        } else {
            cameraView.setWhiteBalance(CameraView.WhiteBalance.AUTO);
            cameraView.setColorTemperature(TEMPERATURES[next - presets.size()]);
        }
    }

    /** Names the white balance on its button, or hides it where the camera offers no choice. */
    @MainThread
    private void showWhiteBalance() {
        CameraView cameraView = mCameraView;
        if (cameraView == null || mWhiteBalance == null) {
            return;
        }
        boolean choosable = cameraView.getSupportedWhiteBalances().size() > 1
                || cameraView.isColorTemperatureSupported();
        mWhiteBalance.setVisibility(choosable ? View.VISIBLE : View.GONE);
        int kelvin = cameraView.getColorTemperature();
        if (kelvin != CameraView.COLOR_TEMPERATURE_AUTO) {
            mWhiteBalance.setText(getString(R.string.white_balance_kelvin, kelvin));
            return;
        }
        switch (cameraView.getWhiteBalance()) {
            case DAYLIGHT:
                mWhiteBalance.setText(R.string.white_balance_daylight);
                break;
            case CLOUDY:
                mWhiteBalance.setText(R.string.white_balance_cloudy);
                break;
            case SHADE:
                mWhiteBalance.setText(R.string.white_balance_shade);
                break;
            case TWILIGHT:
                mWhiteBalance.setText(R.string.white_balance_twilight);
                break;
            case TUNGSTEN:
                mWhiteBalance.setText(R.string.white_balance_tungsten);
                break;
            case FLUORESCENT:
                mWhiteBalance.setText(R.string.white_balance_fluorescent);
                break;
            case WARM_FLUORESCENT:
                mWhiteBalance.setText(R.string.white_balance_warm_fluorescent);
                break;
            case AUTO:
            default:
                mWhiteBalance.setText(R.string.white_balance_auto);
                break;
        }
    }

    /**
     * An exposure compensation index as the shift it makes in EV, such as "+0.7 EV". The index on
     * its own means something different on each camera, so the EV is what a user is shown.
     */
    @AnyThread
    @VisibleForTesting
    static String formatExposure(@NonNull Context context, int index, float step) {
        if (index == 0) {
            return context.getString(R.string.exposure_compensation_none);
        }
        return context.getString(R.string.exposure_compensation, index * step);
    }

    /** Fills the row with a button for each zoom preset the camera suggests. */
    private void showZoomPresets() {
        CameraView cameraView = mCameraView;
        if (cameraView == null || mZoomPresets == null) {
            return;
        }
        mZoomPresets.removeAllViews();
        List<ZoomPreset> presets = cameraView.getZoomPresets();
        if (presets.size() < 2) {
            // A single stop is no choice at all.
            return;
        }
        LayoutInflater inflater = getLayoutInflater();
        for (ZoomPreset preset : presets) {
            TextView button = (TextView) inflater.inflate(
                    R.layout.zoom_preset, mZoomPresets, false);
            button.setText(getString(R.string.zoom_preset, preset.getLabel()));
            button.setTag(preset.getRatio());
            button.setOnClickListener(
                    v -> cameraView.setZoomRatio(preset.getRatio(), true /* animate */));
            mZoomPresets.addView(button);
        }
        highlightZoomPreset(cameraView.getZoomRatio());
    }

    /**
     * Highlights the preset nearest the zoom. Nearest as a ratio, so 0.5x is as far below 1x as 2x
     * is above it.
     */
    private void highlightZoomPreset(float zoomRatio) {
        if (mZoomPresets == null) {
            return;
        }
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

    /**
     * Callback triggered as the picture is exposed. The library has already played the shutter
     * click; blinking the preview shows the moment too, as camera apps do.
     */
    @Override
    public void onShutter() {
        View camera = requireView().findViewById(R.id.camera);
        camera.animate().cancel();
        camera.setAlpha(0f);
        camera.animate().alpha(1f).setDuration(SHUTTER_BLINK_MILLIS);
    }

    /**
     * Callback triggered once the library has taken a picture and filed it in the gallery.
     */
    @Override
    public void onImageSaved(@NonNull Uri uri) {
        report("Picture saved to " + uri);
        mLastPicture = uri;
        if (mViewLast != null) {
            mViewLast.setEnabled(true);
        }

        // Print out what the library's MediaTags reads from the picture: its format, title,
        // when and where it was taken, and which way up it goes.
        try {
            Log.d(TAG, MediaTags.open(requireContext(), uri).toString());
        } catch (IOException e) {
            Log.w(TAG, "Could not read the metadata of " + uri, e);
        }
    }

    /**
     * Callback triggered once the library has recorded a video and filed it in the gallery.
     */
    @Override
    public void onVideoSaved(@NonNull Uri uri) {
        report("Video saved to " + uri);
    }

    /**
     * Callback triggered when video recording starts.
     */
    @Override
    protected void onRecordStart() {
        report("Recording");
    }

    /**
     * Callback triggered if camera initialization or capture fails.
     */
    @Override
    public void onFailure() {
       report("Failure");
    }

    private void report(String msg) {
        Log.d(TAG, msg);
        Toast.makeText(getContext(), msg, Toast.LENGTH_SHORT).show();
    }

}
