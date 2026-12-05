package com.xlythe.sample.camera;

import static com.xlythe.sample.camera.MainActivity.TAG;

import android.content.ContentValues;
import android.content.Context;
import android.graphics.RectF;
import android.media.AudioDeviceInfo;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.provider.MediaStore;
import android.util.Log;
import android.view.LayoutInflater;
import android.view.Menu;
import android.view.MotionEvent;
import android.view.View;
import android.view.ViewGroup;
import android.widget.CompoundButton;
import android.widget.Button;
import android.widget.PopupMenu;
import android.widget.CheckBox;
import android.widget.ImageButton;
import android.widget.SeekBar;
import android.widget.TextView;
import android.widget.Toast;

import com.xlythe.fragment.camera.CameraFragment;
import com.xlythe.view.camera.CameraLens;
import com.xlythe.view.camera.CameraReadings;
import com.xlythe.view.camera.Bracket;
import com.xlythe.view.camera.CameraView;
import com.xlythe.view.camera.MediaTags;
import com.xlythe.view.camera.ZoomPreset;
import com.xlythe.view.camera.gl.ColorLut;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Set;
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

    /** The video format menu's groups: frame rates, codecs, bit rates and the timecode. */
    private static final int MENU_FRAME_RATE = 1;
    private static final int MENU_CODEC = 2;
    private static final int MENU_BIT_RATE = 3;
    private static final int MENU_TIMECODE = 4;

    /** The bit rates the video format menu offers, in megabits a second; 0 is the camera's own. */
    private static final int[] VIDEO_BIT_RATES_MBPS = {0, 10, 20, 50};

    /** The colour temperatures the white balance button offers after the presets: tungsten, sun. */
    private static final int[] TEMPERATURES = {3200, 5600};

    /** The gains the gain button steps through, in dB. */
    private static final int[] GAINS = {0, 6, 12, -12, -6};
    /** Saved-state key for the exposure tool showing, as its ordinal. */
    private static final String EXTRA_EXPOSURE_TOOL = "exposure_tool";

    /** The exposure tools the button steps through, in order, with the label each shows. */
    private enum ExposureTool {
        OFF(R.string.exposure_tool_off),
        HISTOGRAM(R.string.exposure_tool_histogram),
        WAVEFORM(R.string.exposure_tool_waveform),
        ZEBRAS(R.string.exposure_tool_zebras),
        FALSE_COLOR(R.string.exposure_tool_false_color);

        /** What the button says while this tool shows. */
        @StringRes
        final int label;

        ExposureTool(@StringRes int label) {
            this.label = label;
        }
    }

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
    /** Steps through the camera's ways of metering. */
    private Button mMetering;
    /** Holds exposure, white balance and focus. */
    private CompoundButton mLock;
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

    /** The manual focus row, shown only where the lens can be told where to focus. */
    @Nullable
    private View mFocusControl;

    /** Focuses by hand, with peaking on, while checked. */
    @Nullable
    private CheckBox mManualFocus;

    /** Picks the focus distance, from infinity at 0 to the closest at its maximum. */
    @Nullable
    private SeekBar mFocusSlider;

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

    /** Saves pictures as HEIF, shown only where the device can encode them. */
    @Nullable
    private CheckBox mHeif;
    /** Records log video for grading, shown only where this lens can. */
    @Nullable
    private CheckBox mLog;

    /** Whether the grading LUT has been filed in Downloads this session. */
    private boolean mLogLutSaved;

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
    /** Opens the video format menu, showing the frame rate the next recording is taken at. */
    @Nullable
    private Button mVideoFormat;

    /** Names the stabilization mode in force, and steps through this lens's modes on a tap. */
    @Nullable
    private Button mStabilization;

    /** Turns noise reduction and sharpening off, shown where the camera can turn either off. */
    @Nullable
    private CheckBox mNatural;

    /** Names the lens every stream comes from, and steps through the camera's lenses on a tap. */
    @Nullable
    private Button mLens;

    /** Shows the shape pictures and recordings are taken in, and steps it on a tap. */
    @Nullable
    private Button mAspectRatio;

    /** Opens the last picture filed in the viewer. */
    @Nullable
    private View mViewLast;

    /** The last picture filed, or null before one is. */
    @Nullable
    private Uri mLastPicture;

    /** Steps through the sound inputs, naming the one recordings are made from. */
    @Nullable
    private Button mAudioInput;

    /** Steps through {@link #GAINS}, showing the one recordings are made at. */
    @Nullable
    private Button mAudioGain;

    /** Shows the level of the sound being recorded. */
    @Nullable
    private LevelMeterView mAudioLevel;
    /** Steps through the exposure tools, saying which shows. */
    @Nullable
    private Button mExposureToolButton;

    /** Draws the histogram or the waveform the camera reports. */
    @Nullable
    private ScopeView mScope;

    /** The exposure tool showing. */
    @NonNull
    private ExposureTool mExposureTool = ExposureTool.OFF;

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
        mMetering = view.findViewById(R.id.metering);
        mLock = view.findViewById(R.id.lock);
        mIso = view.findViewById(R.id.iso);
        mShutter = view.findViewById(R.id.shutter);
        // Darker, metered and brighter, each filed in the gallery; the metered one opens in View.
        view.findViewById(R.id.bracket).setOnClickListener(v -> {
            CameraView cameraView = mCameraView;
            if (cameraView == null) {
                return;
            }
            v.setEnabled(false);
            cameraView.takeBracket(Bracket.exposure(-2, 0, 2), new Bracket.Callback() {
                @Override
                public void onBracketImageSaved(@NonNull Uri uri, float step) {
                    if (Math.abs(step) < 0.1f || mLastPicture == null) {
                        mLastPicture = uri;
                    }
                }

                @Override
                public void onBracketFinished(int count) {
                    v.setEnabled(true);
                    if (mViewLast != null) {
                        mViewLast.setEnabled(mLastPicture != null);
                    }
                    if (isAdded()) {
                        Toast.makeText(requireContext(),
                                getString(R.string.bracket_taken, count), Toast.LENGTH_SHORT)
                                .show();
                    }
                }
            });
        });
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
        mFocusControl = view.findViewById(R.id.focus_control);
        mManualFocus = view.findViewById(R.id.manual_focus);
        mFocusSlider = view.findViewById(R.id.focus_slider);
        mWhiteBalance = view.findViewById(R.id.white_balance);
        mRaw = view.findViewById(R.id.raw);
        mHdr = view.findViewById(R.id.hdr);
        mHeif = view.findViewById(R.id.heif);
        mLog = view.findViewById(R.id.log);
        mMotionPhoto = view.findViewById(R.id.motion_photo);
        mPalmTimerToggle = view.findViewById(R.id.palm_timer);
        mSpeed = view.findViewById(R.id.speed);
        mStabilization = view.findViewById(R.id.stabilization);
        mNatural = view.findViewById(R.id.natural);
        mLens = view.findViewById(R.id.lens);
        mVideoFormat = view.findViewById(R.id.video_format);
        mVideoFormat.setOnClickListener(this::showVideoFormatMenu);
        mAspectRatio = view.findViewById(R.id.aspect_ratio);
        if (mAspectRatio != null) {
            mAspectRatio.setOnClickListener(button -> {
                CameraView cameraView = mCameraView;
                if (cameraView != null) {
                    CameraView.AspectRatio[] ratios = CameraView.AspectRatio.values();
                    cameraView.setAspectRatio(
                            ratios[(cameraView.getAspectRatio().ordinal() + 1) % ratios.length]);
                    showAspectRatio();
                }
            });
        }
        mViewLast = view.findViewById(R.id.view_last);
        mAudioInput = view.findViewById(R.id.audio_input);
        mAudioGain = view.findViewById(R.id.audio_gain);
        mAudioLevel = view.findViewById(R.id.audio_level);
        setUpAudioControls(view);
        mExposureToolButton = view.findViewById(R.id.exposure_tool);
        mScope = view.findViewById(R.id.scope);
        if (savedInstanceState != null) {
            mExposureTool = ExposureTool.values()[savedInstanceState.getInt(
                    EXTRA_EXPOSURE_TOOL, ExposureTool.OFF.ordinal())];
        }
        mExposureToolButton.setOnClickListener(v -> showExposureTool(ExposureTool.values()[
                (mExposureTool.ordinal() + 1) % ExposureTool.values().length]));
        showExposureTool(mExposureTool);
        // HDR, RAW and HEIF are each a picture format, so turning one on turns the others off.
        // Log and HDR are each a dynamic range, likewise.
        if (mHdr != null) {
            mHdr.setOnCheckedChangeListener((button, checked) -> {
                if (checked) {
                    uncheck(mRaw);
                    uncheck(mHeif);
                }
                if (checked && mLog != null) {
                    mLog.setChecked(false);
                }
                applyCaptureFormat();
            });
        }
        mLog.setOnCheckedChangeListener((button, checked) -> {
            if (checked && mHdr != null) {
                mHdr.setChecked(false);
            }
            applyCaptureFormat();
        });
        mRaw.setOnCheckedChangeListener((button, checked) -> {
            if (checked) {
                uncheck(mHdr);
                uncheck(mHeif);
            }
            applyCaptureFormat();
        });
        if (mHeif != null) {
            mHeif.setOnCheckedChangeListener((button, checked) -> {
                if (checked) {
                    uncheck(mHdr);
                    uncheck(mRaw);
                }
                applyCaptureFormat();
            });
        }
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
        mStabilization.setOnClickListener(v -> {
            CameraView cameraView = mCameraView;
            if (cameraView != null) {
                cameraView.setStabilizationMode(nextStabilizationMode(
                        cameraView.getSupportedStabilizationModes(),
                        cameraView.getStabilizationMode()));
                showStabilization();
            }
        });
        mNatural.setOnCheckedChangeListener((button, checked) -> applyProcessing());
        showSpeed();
        // Auto, then each lens from the widest, then auto again.
        mLens.setOnClickListener(v -> {
            CameraView cameraView = mCameraView;
            if (cameraView != null) {
                cameraView.setLens(nextLens(cameraView.getLenses(), cameraView.getLens()));
                showLens();
                // A lens picked holds the zoom at its own, so the presets change with it.
                showZoomPresets();
            }
        });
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
        // A long press holds exposure and focus where the finger is, until the next tap.
        mCameraView.setGestureEnabled(CameraView.Gesture.LONG_PRESS_LOCK, true);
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
        mMetering.setOnClickListener(v -> {
            CameraView cameraView = mCameraView;
            if (cameraView != null) {
                cameraView.setMetering(nextMetering(cameraView.getSupportedMetering(),
                        cameraView.getMetering()));
                showMetering();
            }
        });
        mLock.setOnCheckedChangeListener((button, checked) -> {
            CameraView cameraView = mCameraView;
            if (cameraView != null) {
                cameraView.setExposureLocked(checked);
                cameraView.setWhiteBalanceLocked(checked);
                cameraView.setFocusLocked(checked);
            }
        });
        mManualFocus.setOnCheckedChangeListener((button, checked) -> {
            CameraView cameraView = mCameraView;
            if (cameraView == null || mFocusSlider == null) {
                return;
            }
            mFocusSlider.setVisibility(checked ? View.VISIBLE : View.GONE);
            cameraView.setFocusPeakingEnabled(checked);
            cameraView.setFocusDistance(checked
                    ? focusDistance(mFocusSlider.getProgress(), mFocusSlider.getMax(),
                            cameraView.getMinimumFocusDistance())
                    : CameraView.FOCUS_DISTANCE_AUTO);
        });
        mFocusSlider.setOnSeekBarChangeListener(new SeekBar.OnSeekBarChangeListener() {
            @Override
            public void onProgressChanged(SeekBar seekBar, int progress, boolean fromUser) {
                CameraView cameraView = mCameraView;
                if (fromUser && cameraView != null) {
                    cameraView.setFocusDistance(focusDistance(progress, seekBar.getMax(),
                            cameraView.getMinimumFocusDistance()));
                }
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

    /**
     * Wires up the recording's sound: an input picker, a gain, mute and wind reduction, and a
     * meter the camera's levels are drawn on while it records.
     */
    @MainThread
    private void setUpAudioControls(@NonNull View view) {
        CameraView cameraView = mCameraView;
        if (cameraView == null || mAudioInput == null || mAudioGain == null) {
            return;
        }
        mAudioInput.setOnClickListener(v -> {
            List<AudioDeviceInfo> inputs = cameraView.getAudioInputs();
            int next = inputs.indexOf(cameraView.getAudioInput()) + 1;
            cameraView.setAudioInput(next < inputs.size() ? inputs.get(next) : null);
            showAudioInput();
        });
        mAudioGain.setOnClickListener(v -> {
            int gain = Math.round(cameraView.getAudioGain());
            int next = 0;
            for (int i = 0; i < GAINS.length; i++) {
                if (GAINS[i] == gain) {
                    next = (i + 1) % GAINS.length;
                }
            }
            cameraView.setAudioGain(GAINS[next]);
            showAudioGain();
        });
        CheckBox muted = view.findViewById(R.id.audio_muted);
        muted.setChecked(cameraView.isAudioMuted());
        muted.setOnCheckedChangeListener((button, checked) -> cameraView.setAudioMuted(checked));
        CheckBox wind = view.findViewById(R.id.wind_noise_reduction);
        wind.setVisibility(cameraView.isWindNoiseReductionSupported() ? View.VISIBLE : View.GONE);
        wind.setChecked(cameraView.isWindNoiseReductionEnabled());
        wind.setOnCheckedChangeListener(
                (button, checked) -> cameraView.setWindNoiseReductionEnabled(checked));
        CheckBox robot = view.findViewById(R.id.robot_recording_voice);
        robot.setChecked(cameraView.getVoice() == CameraView.VOICE_ROBOT);
        robot.setOnCheckedChangeListener((button, checked) -> cameraView.setVoice(
                checked ? CameraView.VOICE_ROBOT : CameraView.VOICE_NONE));
        if (mAudioLevel != null) {
            cameraView.setOnAudioLevelListener(mAudioLevel::show);
        }
        showAudioInput();
        showAudioGain();
    }

    /** Names the input recordings are made from, offered where there is a choice. */
    @MainThread
    private void showAudioInput() {
        CameraView cameraView = mCameraView;
        if (cameraView == null || mAudioInput == null) {
            return;
        }
        AudioDeviceInfo input = cameraView.getAudioInput();
        mAudioInput.setText(input == null ? getString(R.string.audio_input_default)
                : getString(R.string.audio_input, input.getProductName()));
        mAudioInput.setVisibility(
                cameraView.getAudioInputs().size() > 1 ? View.VISIBLE : View.GONE);
    }

    /** Shows the gain recordings are made at. */
    @MainThread
    private void showAudioGain() {
        CameraView cameraView = mCameraView;
        if (cameraView != null && mAudioGain != null) {
            mAudioGain.setText(getString(R.string.audio_gain,
                    Math.round(cameraView.getAudioGain())));
        }
    }

    @Override
    public void onSaveInstanceState(@NonNull Bundle outState) {
        super.onSaveInstanceState(outState);
        outState.putInt(EXTRA_EXPOSURE_TOOL, mExposureTool.ordinal());
        outState.putInt(EXTRA_PICKED_PHOTO_MODE, mPickedPhotoMode);
    }

    /**
     * Shows one exposure tool: the camera's histogram or waveform drawn in the scope, or its
     * zebras or false colour over the preview.
     */
    @MainThread
    private void showExposureTool(@NonNull ExposureTool tool) {
        mExposureTool = tool;
        CameraView cameraView = mCameraView;
        if (cameraView == null || mScope == null || mExposureToolButton == null) {
            return;
        }
        ScopeView scope = mScope;
        scope.clear();
        cameraView.setOnHistogramListener(
                tool == ExposureTool.HISTOGRAM ? scope::showHistogram : null);
        cameraView.setOnWaveformListener(
                tool == ExposureTool.WAVEFORM ? scope::showWaveform : null);
        cameraView.setZebraEnabled(tool == ExposureTool.ZEBRAS);
        cameraView.setFalseColorEnabled(tool == ExposureTool.FALSE_COLOR);
        scope.setVisibility(tool == ExposureTool.HISTOGRAM || tool == ExposureTool.WAVEFORM
                ? View.VISIBLE : View.GONE);
        mExposureToolButton.setText(tool.label);
    }

    @Override
    public void onDestroyView() {
        if (mCameraView != null) {
            mCameraView.setOnAudioLevelListener(null);
            mCameraView.setOnHistogramListener(null);
            mCameraView.setOnWaveformListener(null);
        }
        mAudioInput = null;
        mAudioGain = null;
        mAudioLevel = null;
        mExposureToolButton = null;
        mScope = null;
        mCameraView = null;
        mZoomPresets = null;
        mPhotoModes = null;
        mExposureControl = null;
        mMetering = null;
        mLock = null;
        mIso = null;
        mShutter = null;
        mExposureSlider = null;
        mExposureValue = null;
        mFocusControl = null;
        mManualFocus = null;
        mFocusSlider = null;
        mWhiteBalance = null;
        mRaw = null;
        mHdr = null;
        mHeif = null;
        mLog = null;
        mMotionPhoto = null;
        if (mPalmTimer != null) {
            mPalmTimer.release();
            mPalmTimer = null;
        }
        mPalmTimerToggle = null;
        mSpeed = null;
        mStabilization = null;
        mNatural = null;
        mLens = null;
        mVideoFormat = null;
        mAspectRatio = null;
        mViewLast = null;
        super.onDestroyView();
    }

    @Override
    public void onCameraOpened() {
        super.onCameraOpened();
        if (mPalmTimer != null) {
            mPalmTimer.onCameraOpened();
        }
        showZoomPresets();
        showExposureControl();
        showFocusControl();
        showWhiteBalance();
        showCaptureOptions();
        // A microphone may have been plugged in or paired since.
        showAudioInput();
    }

    @Override
    protected void onToggle() {
        super.onToggle();
        // The presets belong to the lens, and the other one may have different stops. So may its
        // exposure range and step, its white balances, its photo modes, and whether its lens can be
        // focused by hand.
        showZoomPresets();
        showExposureControl();
        showFocusControl();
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
        showHeif();
        showLog();
        showAspectRatio();
        showMotionPhoto();
        showSpeed();
        showStabilization();
        showNatural();
        showLens();
        showVideoFormat();
        showPhotoModes();
        applyCaptureFormat();
    }

    /**
     * Offers the lens button where the camera in use has a choice of lenses, naming the lens
     * picked, or auto where the camera switches as it zooms or the lens picked is the other
     * camera's.
     */
    @MainThread
    private void showLens() {
        CameraView cameraView = mCameraView;
        if (cameraView == null || mLens == null) {
            return;
        }
        List<CameraLens> lenses = cameraView.getLenses();
        CameraLens lens = cameraView.getLens();
        if (lens == null || !lenses.contains(lens)) {
            mLens.setText(R.string.lens_auto);
        } else if (lens.getEquivalentFocalLength() > 0) {
            mLens.setText(getString(R.string.lens_equivalent, lens.getEquivalentFocalLength()));
        } else {
            mLens.setText(getString(R.string.lens_ratio, lens.getZoomRatio()));
        }
        mLens.setVisibility(lenses.isEmpty() ? View.GONE : View.VISIBLE);
    }

    /** The lens after this one, widest first, from auto and back to auto after the last. */
    @Nullable
    private static CameraLens nextLens(List<CameraLens> lenses, @Nullable CameraLens lens) {
        int next = lenses.indexOf(lens) + 1;
        return next < lenses.size() ? lenses.get(next) : null;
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

    /** Names the shape pictures and recordings are taken in on its button. */
    @MainThread
    private void showAspectRatio() {
        CameraView cameraView = mCameraView;
        if (cameraView == null || mAspectRatio == null) {
            return;
        }
        switch (cameraView.getAspectRatio()) {
            case VIEW:
                mAspectRatio.setText(R.string.aspect_ratio_view);
                break;
            case RATIO_4_3:
                mAspectRatio.setText(R.string.aspect_ratio_4_3);
                break;
            case RATIO_16_9:
                mAspectRatio.setText(R.string.aspect_ratio_16_9);
                break;
            case RATIO_1_1:
                mAspectRatio.setText(R.string.aspect_ratio_1_1);
                break;
            default:
                mAspectRatio.setText(R.string.aspect_ratio_auto);
                break;
        }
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
     * Names the stabilization mode in force, offering the button where this lens has a mode to
     * pick. The mode picked carries to the other lens, which applies the best it has where it
     * lacks it.
     */
    @MainThread
    private void showStabilization() {
        CameraView cameraView = mCameraView;
        if (cameraView == null || mStabilization == null) {
            return;
        }
        switch (cameraView.getStabilizationMode()) {
            case STANDARD:
                mStabilization.setText(R.string.stabilization_standard);
                break;
            case PREVIEW:
                mStabilization.setText(R.string.stabilization_preview);
                break;
            case OPTICAL:
                mStabilization.setText(R.string.stabilization_optical);
                break;
            default:
                mStabilization.setText(R.string.stabilization_off);
                break;
        }
        mStabilization.setVisibility(cameraView.getSupportedStabilizationModes().size() > 1
                ? View.VISIBLE : View.GONE);
    }

    /** The stabilization mode after this one among a lens's, back to the first after the last. */
    private static CameraView.StabilizationMode nextStabilizationMode(
            Set<CameraView.StabilizationMode> modes, CameraView.StabilizationMode mode) {
        List<CameraView.StabilizationMode> ordered = new ArrayList<>(modes);
        Collections.sort(ordered);
        int next = ordered.indexOf(mode) + 1;
        return next < ordered.size() ? ordered.get(next) : ordered.get(0);
    }

    /** Offers the natural look where this lens can turn noise reduction or sharpening off. */
    @MainThread
    private void showNatural() {
        CameraView cameraView = mCameraView;
        if (cameraView == null || mNatural == null) {
            return;
        }
        boolean supported = cameraView.getSupportedNoiseReductions()
                .contains(CameraView.ProcessingLevel.OFF)
                || cameraView.getSupportedSharpenings().contains(CameraView.ProcessingLevel.OFF);
        mNatural.setVisibility(supported ? View.VISIBLE : View.GONE);
        applyProcessing();
    }

    /**
     * Turns off what this lens can of noise reduction and sharpening while the natural look is
     * on, and leaves both to the camera otherwise.
     */
    @MainThread
    private void applyProcessing() {
        CameraView cameraView = mCameraView;
        if (cameraView == null) {
            return;
        }
        boolean natural = mNatural != null && mNatural.isChecked();
        cameraView.setNoiseReduction(natural && cameraView.getSupportedNoiseReductions()
                .contains(CameraView.ProcessingLevel.OFF)
                ? CameraView.ProcessingLevel.OFF : CameraView.ProcessingLevel.AUTO);
        cameraView.setSharpening(natural && cameraView.getSupportedSharpenings()
                .contains(CameraView.ProcessingLevel.OFF)
                ? CameraView.ProcessingLevel.OFF : CameraView.ProcessingLevel.AUTO);
    }

    /**
     * Shows the frame rate the next recording is taken at, and goes back to the camera's own on
     * a lens that doesn't hold the rate asked for.
     */
    @MainThread
    private void showVideoFormat() {
        CameraView cameraView = mCameraView;
        if (cameraView == null || mVideoFormat == null) {
            return;
        }
        int rate = cameraView.getVideoFrameRate();
        if (rate != CameraView.VIDEO_FRAME_RATE_AUTO
                && !cameraView.getSupportedVideoFrameRates().contains(rate)) {
            rate = CameraView.VIDEO_FRAME_RATE_AUTO;
            cameraView.setVideoFrameRate(rate);
        }
        mVideoFormat.setText(rate == CameraView.VIDEO_FRAME_RATE_AUTO
                ? getString(R.string.video_format_auto) : getString(R.string.video_format_fps, rate));
    }

    /**
     * Offers the frame rates this lens holds steady, the codecs this device encodes, a few bit
     * rates, and a timecode, ticking the ones in use.
     */
    @MainThread
    private void showVideoFormatMenu(@NonNull View anchor) {
        CameraView cameraView = mCameraView;
        if (cameraView == null) {
            return;
        }
        PopupMenu popup = new PopupMenu(requireContext(), anchor);
        Menu menu = popup.getMenu();
        List<Integer> rates = new ArrayList<>();
        rates.add(CameraView.VIDEO_FRAME_RATE_AUTO);
        rates.addAll(cameraView.getSupportedVideoFrameRates());
        for (int rate : rates) {
            menu.add(MENU_FRAME_RATE, rate, Menu.NONE, rate == CameraView.VIDEO_FRAME_RATE_AUTO
                    ? getString(R.string.video_format_auto)
                    : getString(R.string.video_format_fps, rate))
                    .setChecked(rate == cameraView.getVideoFrameRate());
        }
        for (CameraView.VideoCodec codec : cameraView.getSupportedVideoCodecs()) {
            menu.add(MENU_CODEC, codec.ordinal(), Menu.NONE,
                    codec == CameraView.VideoCodec.AUTO ? getString(R.string.video_codec_auto)
                            : getString(R.string.video_codec, codec.name()))
                    .setChecked(codec == cameraView.getVideoCodec());
        }
        for (int megabits : VIDEO_BIT_RATES_MBPS) {
            menu.add(MENU_BIT_RATE, megabits, Menu.NONE, megabits == 0
                    ? getString(R.string.video_bit_rate_auto)
                    : getString(R.string.video_bit_rate, megabits))
                    .setChecked(megabits * 1_000_000 == cameraView.getVideoBitRate());
        }
        menu.add(MENU_TIMECODE, 0, Menu.NONE, R.string.timecode)
                .setCheckable(true).setChecked(cameraView.isTimecodeEnabled());
        menu.setGroupCheckable(MENU_FRAME_RATE, true, true);
        menu.setGroupCheckable(MENU_CODEC, true, true);
        menu.setGroupCheckable(MENU_BIT_RATE, true, true);
        popup.setOnMenuItemClickListener(item -> {
            if (item.getGroupId() == MENU_FRAME_RATE) {
                cameraView.setVideoFrameRate(item.getItemId());
            } else if (item.getGroupId() == MENU_CODEC) {
                cameraView.setVideoCodec(CameraView.VideoCodec.values()[item.getItemId()]);
            } else if (item.getGroupId() == MENU_BIT_RATE) {
                cameraView.setVideoBitRate(item.getItemId() * 1_000_000);
            } else if (item.getGroupId() == MENU_TIMECODE) {
                cameraView.setTimecodeEnabled(!cameraView.isTimecodeEnabled());
            }
            showVideoFormat();
            return true;
        });
        popup.show();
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
     * with HEIF on, HEIF pictures; with log on, log video; otherwise JPEG and SDR video. A mode
     * picked in the row goes on last.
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
        boolean heif = mHeif != null && mHeif.isChecked();
        boolean log = mLog != null && mLog.isChecked()
                && cameraView.isDynamicRangeSupported(CameraView.DynamicRange.LOG);
        cameraView.setDynamicRange(log ? CameraView.DynamicRange.LOG
                : hdr && cameraView.isDynamicRangeSupported(CameraView.DynamicRange.HDR)
                ? CameraView.DynamicRange.HDR : CameraView.DynamicRange.SDR);
        CameraView.PictureFormat format = CameraView.PictureFormat.JPEG;
        if (hdr && cameraView.isPictureFormatSupported(CameraView.PictureFormat.ULTRA_HDR)) {
            format = CameraView.PictureFormat.ULTRA_HDR;
        } else if (raw) {
            format = CameraView.PictureFormat.RAW_JPEG;
        } else if (heif) {
            format = CameraView.PictureFormat.HEIF;
        }
        if (cameraView.getPictureFormat() != format) {
            cameraView.setPictureFormat(format);
        }
        cameraView.setPhotoMode(photoModeWanted(cameraView));
    }

    /** Offers log video where this lens records it, and turns it off where it cannot. */
    @MainThread
    private void showLog() {
        CameraView cameraView = mCameraView;
        if (cameraView == null || mLog == null) {
            return;
        }
        boolean supported = cameraView.isDynamicRangeSupported(CameraView.DynamicRange.LOG);
        if (!supported) {
            mLog.setChecked(false);
        }
        mLog.setVisibility(supported ? View.VISIBLE : View.GONE);
    }

    /**
     * Files the LUT that grades log recordings in Downloads, once, so it goes to the editor with
     * the footage. Written off the main thread, since the camera copies it out of its assets.
     */
    @MainThread
    private void saveLogLut() {
        CameraView cameraView = mCameraView;
        if (mLogLutSaved || cameraView == null || Build.VERSION.SDK_INT < 29) {
            return;
        }
        mLogLutSaved = true;
        Context context = requireContext().getApplicationContext();
        new Thread(() -> {
            try {
                Uri lut = ColorLut.logLut(context);
                ContentValues values = new ContentValues();
                values.put(MediaStore.MediaColumns.DISPLAY_NAME, "CameraView Log to sRGB.cube");
                values.put(MediaStore.MediaColumns.MIME_TYPE, "application/octet-stream");
                Uri saved = context.getContentResolver()
                        .insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values);
                if (saved == null) {
                    return;
                }
                try (InputStream in = context.getContentResolver().openInputStream(lut);
                     OutputStream out = context.getContentResolver().openOutputStream(saved)) {
                    byte[] buffer = new byte[64 * 1024];
                    int read;
                    while (in != null && out != null && (read = in.read(buffer)) > 0) {
                        out.write(buffer, 0, read);
                    }
                }
                new Handler(Looper.getMainLooper()).post(() -> {
                    if (isAdded()) {
                        report(getString(R.string.log_lut_saved));
                    }
                });
            } catch (IOException | RuntimeException e) {
                Log.w(TAG, "Unable to file the grading LUT", e);
            }
        }, "LogLut").start();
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

    /** Offers HEIF where the device can encode it, and turns it off where it cannot. */
    @MainThread
    private void showHeif() {
        CameraView cameraView = mCameraView;
        if (cameraView == null || mHeif == null) {
            return;
        }
        boolean supported = cameraView.isPictureFormatSupported(CameraView.PictureFormat.HEIF);
        if (!supported) {
            mHeif.setChecked(false);
        }
        mHeif.setVisibility(supported ? View.VISIBLE : View.GONE);
    }

    /** Turns a toggle off, if there is one. */
    private static void uncheck(@Nullable CheckBox toggle) {
        if (toggle != null) {
            toggle.setChecked(false);
        }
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
        showMetering();
        if (mLock != null) {
            mLock.setVisibility(cameraView.isExposureLockSupported() ? View.VISIBLE : View.GONE);
        }
        showProControls();
    }

    /** Shows how the camera meters, where it can be told. */
    @MainThread
    private void showMetering() {
        CameraView cameraView = mCameraView;
        if (cameraView == null || mMetering == null) {
            return;
        }
        boolean choosable = cameraView.getSupportedMetering().size() > 1;
        mMetering.setVisibility(choosable ? View.VISIBLE : View.GONE);
        switch (cameraView.getMetering()) {
            case CENTER_WEIGHTED:
                mMetering.setText(R.string.metering_center_weighted);
                break;
            case SPOT:
                mMetering.setText(R.string.metering_spot);
                break;
            case MATRIX:
            default:
                mMetering.setText(R.string.metering_matrix);
                break;
        }
    }

    /** The metering after this one that the camera offers, round to the first. */
    @AnyThread
    @VisibleForTesting
    static CameraView.Metering nextMetering(Set<CameraView.Metering> supported,
            CameraView.Metering current) {
        CameraView.Metering[] all = CameraView.Metering.values();
        for (int step = 1; step <= all.length; step++) {
            CameraView.Metering next = all[(current.ordinal() + step) % all.length];
            if (supported.contains(next)) {
                return next;
            }
        }
        return current;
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

    /** Shows the manual focus row where the lens can be focused by hand, and hides it elsewhere. */
    @MainThread
    private void showFocusControl() {
        CameraView cameraView = mCameraView;
        if (cameraView == null || mFocusControl == null || mManualFocus == null) {
            return;
        }
        boolean supported = cameraView.isManualFocusSupported();
        mFocusControl.setVisibility(supported ? View.VISIBLE : View.GONE);
        if (!supported) {
            // A lens that can't be focused by hand focuses itself, peaking and all.
            mManualFocus.setChecked(false);
        }
    }

    /**
     * A slider's position as a focus distance in diopters: linear in diopters, which is how a lens
     * moves, so the near end gets most of the travel as it does on a real focus ring.
     */
    @AnyThread
    @VisibleForTesting
    static float focusDistance(int progress, int max, float closest) {
        return max <= 0 ? 0f : closest * progress / max;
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
        if (mAudioLevel != null) {
            mAudioLevel.clear();
        }
        CameraView cameraView = mCameraView;
        if (cameraView != null && cameraView.getDynamicRange() == CameraView.DynamicRange.LOG) {
            saveLogLut();
        }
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
