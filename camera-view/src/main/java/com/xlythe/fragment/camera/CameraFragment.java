package com.xlythe.fragment.camera;

import android.Manifest;
import android.animation.ValueAnimator;
import android.annotation.SuppressLint;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.pm.PackageManager;
import android.graphics.Rect;
import android.hardware.display.DisplayManager;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.os.Message;
import android.view.Display;
import android.view.MotionEvent;
import android.view.View;
import android.view.ViewConfiguration;
import android.view.animation.LinearInterpolator;
import android.widget.CompoundButton;
import android.widget.ProgressBar;
import android.widget.TextView;

import com.xlythe.view.camera.CameraView;
import com.xlythe.view.camera.PermissionChecker;
import com.xlythe.view.camera.R;
import com.xlythe.view.camera.ui.Haptics;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Formatter;
import java.util.List;
import java.util.Locale;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import androidx.annotation.RequiresPermission;
import androidx.core.content.ContextCompat;
import androidx.fragment.app.Fragment;

public abstract class CameraFragment extends Fragment implements CameraView.OnImageCapturedListener, CameraView.OnVideoCapturedListener, CameraView.OnCameraStateChangedListener {
    /**
     * Permissions the camera can't be shown without. The microphone isn't among them: only a
     * video needs it, so the camera shows without it.
     */
    private static final String[] REQUIRED_PERMISSIONS;
    /**
     * Permissions asked for with the required ones but not needed. The microphone is first, so
     * the prompt asks for it beside the camera and a person who allows both is never asked
     * again. Coarse location is listed beside fine because Android 12 ignores a request for fine
     * location alone; the person then picks precise or approximate.
     */
    private static final String[] OPTIONAL_PERMISSIONS;

    static {
        if (Build.VERSION.SDK_INT >= 34) {
            // In U+, READ_MEDIA_IMAGES and READ_MEDIA_VIDEO no longer give access to the file system and the user must manually select files from a system window.
            // As this experience is terrible, support for reading previews of images taken is removed. An image that was taken immediately can still be previewed.
            REQUIRED_PERMISSIONS = new String[] {
                    Manifest.permission.CAMERA
            };
            OPTIONAL_PERMISSIONS = new String[] {
                    Manifest.permission.RECORD_AUDIO,
                    Manifest.permission.ACCESS_FINE_LOCATION,
                    Manifest.permission.ACCESS_COARSE_LOCATION,
            };
        } else if (Build.VERSION.SDK_INT >= 33) {
            // In T+, READ_EXTERNAL_STORAGE is removed and replaced with READ_MEDIA_IMAGES and READ_MEDIA_VIDEO
            REQUIRED_PERMISSIONS = new String[] {
                    Manifest.permission.CAMERA
            };
            OPTIONAL_PERMISSIONS = new String[] {
                    Manifest.permission.RECORD_AUDIO,
                    Manifest.permission.ACCESS_FINE_LOCATION,
                    Manifest.permission.ACCESS_COARSE_LOCATION,
                    Manifest.permission.READ_MEDIA_IMAGES,
                    Manifest.permission.READ_MEDIA_VIDEO
            };
        } else if (Build.VERSION.SDK_INT >= 19) {
            // In KitKat+, WRITE_EXTERNAL_STORAGE is optional
            REQUIRED_PERMISSIONS = new String[] {
                    Manifest.permission.CAMERA
            };
            OPTIONAL_PERMISSIONS = new String[] {
                    Manifest.permission.RECORD_AUDIO,
                    Manifest.permission.WRITE_EXTERNAL_STORAGE,
                    Manifest.permission.ACCESS_FINE_LOCATION,
                    Manifest.permission.ACCESS_COARSE_LOCATION
            };
        } else {
            REQUIRED_PERMISSIONS = new String[] {
                    Manifest.permission.CAMERA,
                    Manifest.permission.WRITE_EXTERNAL_STORAGE
            };
            OPTIONAL_PERMISSIONS = new String[] {
                    Manifest.permission.RECORD_AUDIO,
                    Manifest.permission.ACCESS_FINE_LOCATION,
                    Manifest.permission.ACCESS_COARSE_LOCATION
            };
        }
    }

    /** Package-private so a test can deliver a result under the same code the prompt asks with. */
    static final int REQUEST_CODE_PERMISSIONS = 10;

    /**
     * The code a hold asks for the microphone under, apart from the prompt's, so that turning the
     * microphone down never takes the camera away. Package-private for the tests.
     */
    static final int REQUEST_CODE_MICROPHONE = 11;

    /** The key {@link #mMicrophoneRationaleBeforeAsking} is saved under across a rotation. */
    private static final String KEY_MICROPHONE_RATIONALE_BEFORE_ASKING =
            "com.xlythe.fragment.camera.MICROPHONE_RATIONALE_BEFORE_ASKING";

    private View mCameraHolder;

    private View mPermissionPrompt;

    private CameraView mCamera;

    private View mPermissionRequest;

    @Nullable
    private View mCapture;

    @Nullable
    private View mConfirm;

    @Nullable
    private TextView mDuration;

    @Nullable
    private ProgressBar mProgress;

    @Nullable
    private CompoundButton mToggle;

    @Nullable
    private View mCancel;

    private final ProgressBarAnimator mAnimator = new ProgressBarAnimator();

    /** Whether the hold under way asked for the microphone instead of recording. */
    private boolean mHoldAskedForTheMicrophone;

    /**
     * Whether Android would have explained the microphone just before a hold last asked for it.
     * It does that only between the first refusal and the second, after which it answers every
     * request itself, so a refusal with no explanation before or after is one the person never
     * saw. The hold that asked then takes a picture instead.
     */
    private boolean mMicrophoneRationaleBeforeAsking;

    /**
     * The photo mode a hold set aside to record, which comes back once the recording has ended,
     * or {@link CameraView.PhotoMode#NONE}.
     */
    @CameraView.PhotoMode
    private int mPhotoModeBeforeRecording = CameraView.PhotoMode.NONE;

    /** How often a photo mode set aside for a recording asks whether the recording has ended. */
    private static final long PHOTO_MODE_RESTORE_POLL_MILLIS = 100;

    /** How long a photo mode set aside for a recording waits for it to end before giving up. */
    private static final long PHOTO_MODE_RESTORE_TIMEOUT_MILLIS = 10_000;

    /** Brings back a photo mode set aside for a recording. */
    private final Handler mPhotoModeHandler = new Handler(Looper.getMainLooper());

    /** Held so invalidate() can set the toggle's state without the listener reading it as a tap. */
    private final CompoundButton.OnCheckedChangeListener mToggleListener = (button, checked) -> {
        mCamera.toggleCamera();
        onToggle();
    };

    private DisplayManager.DisplayListener mDisplayListener;

    private final BroadcastReceiver mStateChangedReceiver = new BroadcastReceiver() {
        @Override
        public void onReceive(Context context, Intent intent) {
            invalidate();
        }
    };

    @SuppressWarnings({"MissingPermission"})
    @Override
    public void onRequestPermissionsResult(int requestCode, @NonNull String[] permissions, @NonNull int[] grantResults) {
        if (requestCode == REQUEST_CODE_PERMISSIONS) {
            if (PermissionChecker.hasPermissions(getContext(), REQUIRED_PERMISSIONS)) {
                showCamera();
            } else {
                showPermissionPrompt();
            }
        } else if (requestCode == REQUEST_CODE_MICROPHONE) {
            onMicrophoneResult();
        }
    }

    /**
     * Answers a hold's request for the microphone. A refusal Android gave without showing its
     * dialog, as it does after the second, means a hold can't record until the person allows the
     * microphone in Settings, so the hold that asked takes a picture instead, as a shutter key's
     * hold does without the microphone. A refusal the person gave in the dialog takes nothing.
     */
    private void onMicrophoneResult() {
        if (mCamera == null || PermissionChecker.hasPermissions(getContext(),
                Manifest.permission.RECORD_AUDIO)) {
            return;
        }
        if (!mMicrophoneRationaleBeforeAsking
                && !shouldShowRequestPermissionRationale(Manifest.permission.RECORD_AUDIO)) {
            takePictureFromCaptureButton();
        }
    }

    /** Takes a picture as a tap on the capture button does. */
    private void takePictureFromCaptureButton() {
        mCamera.takePicture();
        onTakePicture();
    }

    @Override
    public void onAttach(Context context) {
        super.onAttach(context);

        if (Build.VERSION.SDK_INT >= 17) {
            DisplayManager displayManager = (DisplayManager) context.getSystemService(Context.DISPLAY_SERVICE);
            mDisplayListener = new DisplayManager.DisplayListener() {
                int lastKnownWidth = -1;
                int lastKnownHeight = -1;
                int lastKnownRotation = -1;

                @Override
                public void onDisplayAdded(int displayId) {}

                @Override
                public void onDisplayRemoved(int displayId) {}

                @SuppressLint("WrongConstant")
                @SuppressWarnings({"MissingPermission"})
                @Override
                public void onDisplayChanged(int displayId) {
                    if (getDisplayId() != displayId) {
                        return;
                    }

                    Display display = displayManager.getDisplay(displayId);
                    if (lastKnownWidth == display.getWidth()
                            && lastKnownHeight == display.getHeight()
                            && lastKnownRotation == display.getRotation()) {
                        return;
                    }

                    lastKnownWidth = display.getWidth();
                    lastKnownHeight = display.getHeight();
                    lastKnownRotation = display.getRotation();

                    if (PermissionChecker.hasPermissions(getContext(), REQUIRED_PERMISSIONS)) {
                        if (mCamera.isOpen()) {
                            mCamera.close();
                            mCamera.open();
                        }
                    }
                }
            };
            displayManager.registerDisplayListener(mDisplayListener, new Handler());
        }

        ContextCompat.registerReceiver(context, mStateChangedReceiver, new IntentFilter(CameraView.ACTION_CAMERA_STATE_CHANGED), ContextCompat.RECEIVER_NOT_EXPORTED);
    }

    private int getDisplayId() {
        if (Build.VERSION.SDK_INT < 17) {
            return -1;
        }

        View view = getView();
        if (view == null) {
            return -1;
        }

        return view.getDisplay().getDisplayId();
    }

    @Override
    public void onDetach() {
        requireContext().unregisterReceiver(mStateChangedReceiver);
        // Must match the version gate onAttach registers under, or the listener outlives us.
        if (Build.VERSION.SDK_INT >= 17) {
            DisplayManager displayManager = (DisplayManager) requireContext().getSystemService(Context.DISPLAY_SERVICE);
            displayManager.unregisterDisplayListener(mDisplayListener);
        }
        super.onDetach();
    }

    @SuppressWarnings({"MissingPermission"})
    @Override
    public void onStart() {
        super.onStart();
        if (PermissionChecker.hasPermissions(getContext(), REQUIRED_PERMISSIONS)) {
            showCamera();
        } else {
            showPermissionPrompt();
        }
    }

    @Override
    public void onStop() {
        // CameraView dispatches onCameraClosed() itself, and only when it really was open.
        if (mCamera != null) {
            mCamera.close();
        }
        super.onStop();
    }

    public void setEnabled(boolean enabled) {
        if (mCapture != null) {
            mCapture.setEnabled(enabled);
        } else {
            mCamera.setEnabled(enabled);
        }
    }

    public boolean isEnabled() {
        if (mCapture != null) {
            return mCapture.isEnabled();
        } else {
            return mCamera.isEnabled();
        }
    }

    public void setQuality(CameraView.Quality quality) {
        mCamera.setQuality(quality);
    }

    public CameraView.Quality getQuality() {
        return mCamera.getQuality();
    }

    public void setMaxVideoDuration(long duration) {
        mCamera.setMaxVideoDuration(duration);
    }

    public long getMaxVideoDuration() {
        return mCamera.getMaxVideoDuration();
    }

    public void setMaxVideoSize(long size) {
        mCamera.setMaxVideoSize(size);
    }

    public long getMaxVideoSize() {
        return mCamera.getMaxVideoSize();
    }

    protected void onTakePicture() {}

    protected void onRecordStart() {}

    protected void onRecordStop() {}

    @Override
    public void onCameraOpened() {}

    @Override
    public void onCameraClosed() {}

    @RequiresPermission(Manifest.permission.CAMERA)
    private void showCamera() {
        // A permission result can land after onDestroyView, once the Views are gone.
        if (mCamera == null) {
            return;
        }
        mCameraHolder.setVisibility(View.VISIBLE);
        mPermissionPrompt.setVisibility(View.GONE);
        mCamera.open();
    }

    private void showPermissionPrompt() {
        if (mCameraHolder == null) {
            return;
        }
        mCameraHolder.setVisibility(View.GONE);
        mPermissionPrompt.setVisibility(View.VISIBLE);
    }

    private static String stringForTime(long timeMs) {
        long totalSeconds = Math.max(0, timeMs) / 1000;

        long seconds = totalSeconds % 60;
        long minutes = (totalSeconds / 60) % 60;
        long hours = totalSeconds / 3600;

        try (Formatter formatter = new Formatter(Locale.getDefault())) {
            if (hours > 0) {
                return formatter.format("%d:%02d:%02d", hours, minutes, seconds).toString();
            } else {
                return formatter.format("%02d:%02d", minutes, seconds).toString();
            }
        }
    }

    @Override
    public void onViewCreated(@NonNull View view, @Nullable Bundle savedInstanceState) {
        mCameraHolder = view.findViewById(R.id.layout_camera);
        mPermissionPrompt = view.findViewById(R.id.layout_permissions);
        mPermissionRequest = view.findViewById(R.id.request_permissions);
        mCamera = view.findViewById(R.id.camera);

        // Check the required Views before anything reads through them, so a layout that is
        // missing one reports which id it needs instead of throwing from findViewById.
        if (mCameraHolder == null) {
            throw new IllegalStateException("No View found with id R.id.layout_camera");
        }

        if (mCamera == null) {
            throw new IllegalStateException("No CameraView found with id R.id.camera");
        }

        if (mPermissionPrompt == null) {
            throw new IllegalStateException("No View found with id R.id.layout_permissions");
        }

        if (mPermissionRequest == null) {
            throw new IllegalStateException("No View found with id R.id.request_permissions");
        }

        mToggle = view.findViewById(R.id.toggle);
        mCapture = mCameraHolder.findViewById(R.id.capture);
        mProgress = view.findViewById(R.id.progress);
        mDuration = view.findViewById(R.id.duration);
        mCancel = view.findViewById(R.id.cancel);
        mConfirm = view.findViewById(R.id.confirm);

        invalidate();
    }

    private void invalidate() {
        // The state receiver is registered from onAttach and unregistered in onDetach, so it can
        // fire before onViewCreated has resolved the Views and after onDestroyView has released
        // them. Both windows used to dereference a null CameraView.
        if (mCamera == null) {
            return;
        }

        mCamera.setOnImageCapturedListener(this);
        mCamera.setOnVideoCapturedListener(this);
        mCamera.setOnCameraStateChangedListener(this);

        if (mCapture != null) {
            mCapture.setOnTouchListener(new OnTouchListener(getContext()));
        }

        if (mConfirm != null) {
            mConfirm.setOnClickListener(v -> mCamera.confirmPicture());
            mCamera.setImageConfirmationEnabled(true);
            mCamera.setVideoConfirmationEnabled(true);
        } else {
            mCamera.setImageConfirmationEnabled(false);
            mCamera.setVideoConfirmationEnabled(false);
        }

        mPermissionRequest.setOnClickListener(v -> requestPermissions(permissionsToRequest(), REQUEST_CODE_PERMISSIONS));

        if (mToggle != null) {
            mToggle.setVisibility(mCamera.hasFrontFacingCamera() ? View.VISIBLE : View.GONE);
            // Detach the listener first: invalidate() also runs after the camera reports itself
            // ready, by which point the listener is attached and setChecked would read as a tap
            // and toggle the lens the user never asked to change.
            mToggle.setOnCheckedChangeListener(null);
            mToggle.setChecked(mCamera.isUsingFrontFacingCamera());
            mToggle.setOnCheckedChangeListener(mToggleListener);
        }

        if (mProgress != null) {
            mProgress.setMax(10000);
        }

        if (mDuration != null) {
            mDuration.setVisibility(View.GONE);
        }

        if (mCancel != null) {
            mCancel.setVisibility(View.GONE);
        }

        if (mConfirm != null) {
            mConfirm.setVisibility(View.GONE);
        }
    }

    @Override
    public void onDestroyView() {
        // Drop the Views with the hierarchy that owned them, so anything still arriving, such as
        // the camera state broadcast, does not reach a destroyed CameraView.
        mPhotoModeHandler.removeCallbacksAndMessages(null);
        mPhotoModeBeforeRecording = CameraView.PhotoMode.NONE;
        mCameraHolder = null;
        mPermissionPrompt = null;
        mPermissionRequest = null;
        mCamera = null;
        mToggle = null;
        mCapture = null;
        mProgress = null;
        mDuration = null;
        mCancel = null;
        mConfirm = null;
        super.onDestroyView();
    }

    @Override
    public void onSaveInstanceState(@NonNull Bundle outState) {
        super.onSaveInstanceState(outState);
        // A rotation while the dialog is up delivers the answer to the new fragment.
        outState.putBoolean(KEY_MICROPHONE_RATIONALE_BEFORE_ASKING,
                mMicrophoneRationaleBeforeAsking);
    }

    @Override
    public void onViewStateRestored(@Nullable Bundle savedInstanceState) {
        super.onViewStateRestored(savedInstanceState);
        if (savedInstanceState != null) {
            mMicrophoneRationaleBeforeAsking = savedInstanceState.getBoolean(
                    KEY_MICROPHONE_RATIONALE_BEFORE_ASKING);
        }

        // Set listeners here, or else restoring state will trigger them.
        if (mToggle != null) {
            mToggle.setOnCheckedChangeListener(mToggleListener);
        }
    }

    protected void onToggle() {

    }

    @Override
    public void onFailure() {}

    /**
     * Puts the capture button back and takes the confirmation buttons away.
     *
     * <p>The same thing happens after confirming a picture and after confirming a video, and it
     * has to happen whether or not the thing being confirmed was still there - so it is one
     * method rather than two copies and a third for the case that goes wrong.</p>
     */
    private void restoreCaptureButtons() {
        if (mConfirm != null) {
            mConfirm.setVisibility(View.GONE);
        }
        if (mCapture != null) {
            mCapture.setVisibility(View.VISIBLE);
        }
        if (mCancel != null) {
            mCancel.setVisibility(View.GONE);
        }
        if (mToggle != null) {
            mToggle.setVisibility(mCamera.hasFrontFacingCamera() ? View.VISIBLE : View.GONE);
        }
    }

    @Override
    public void onImageConfirmation() {
        View.OnClickListener listener = view -> {
            // The buttons outlive what they are confirming: a camera that closes, or state being
            // restored, clears the pending picture while they are still on screen, and both of
            // these throw when there is nothing pending. From a click handler that is a crash,
            // so the buttons are put back either way and the picture is only acted on if it is
            // still there.
            if (mCamera.isImageConfirmationPending()) {
                if (view == mCancel) {
                    mCamera.rejectPicture();
                } else {
                    mCamera.confirmPicture();
                }
            }

            restoreCaptureButtons();
        };
        if (mCancel != null) {
            mCancel.setVisibility(View.VISIBLE);
            mCancel.setOnClickListener(listener);
        }
        if (mToggle != null) {
            mToggle.setVisibility(View.GONE);
        }
        if (mCapture != null) {
            mCapture.setVisibility(View.GONE);
        }
        if (mConfirm != null) {
            mConfirm.setVisibility(View.VISIBLE);
            mConfirm.setOnClickListener(listener);
        }
    }

    @Override
    public void onVideoConfirmation() {
        View.OnClickListener listener = v -> {
            if (!mCamera.isVideoConfirmationPending()) {
                // As above: the buttons outlive what they are confirming.
                restoreCaptureButtons();
                return;
            }
            if (v == mCancel) {
                mCamera.rejectVideo();
            } else {
                mCamera.confirmVideo();
            }

            restoreCaptureButtons();
        };
        if (mCancel != null) {
            mCancel.setVisibility(View.VISIBLE);
            mCancel.setOnClickListener(listener);
        }
        if (mToggle != null) {
            mToggle.setVisibility(View.GONE);
        }
        if (mCapture != null) {
            mCapture.setVisibility(View.GONE);
        }
        if (mConfirm != null) {
            mConfirm.setVisibility(View.VISIBLE);
            mConfirm.setOnClickListener(listener);
        }
    }

    private class ProgressBarAnimator extends ValueAnimator {
        private ProgressBarAnimator() {
            setInterpolator(new LinearInterpolator());
            setFloatValues(0f, 1f);
            addUpdateListener(animation -> {
                float percent = (float) animation.getAnimatedValue();
                onUpdate(percent);
            });
        }

        void onUpdate(float percent) {
            if (mProgress != null) {
                mProgress.setProgress((int) (percent * 10000));
            }
            if (mDuration != null) {
                // The animator runs for the whole maximum duration, so the fraction elapsed is
                // what turns into a wall-clock time. Scaling by the progress bar's own range
                // instead counted a fixed ten seconds for every recording.
                mDuration.setText(stringForTime((long) (percent * mCamera.getMaxVideoDuration())));
            }
        }
    }

    /**
     * Brings back the photo mode a hold set aside, once the recording has ended: some cameras
     * finish a recording a moment after it is stopped, and a photo mode is refused until then.
     * A mode set since, or a camera that has closed, keeps what it has.
     *
     * @param waitedMillis how long it has waited so far
     */
    private void restorePhotoMode(long waitedMillis) {
        int photoMode = mPhotoModeBeforeRecording;
        if (photoMode == CameraView.PhotoMode.NONE || mCamera == null) {
            return;
        }
        if (mCamera.isRecording() && waitedMillis < PHOTO_MODE_RESTORE_TIMEOUT_MILLIS) {
            mPhotoModeHandler.postDelayed(
                    () -> restorePhotoMode(waitedMillis + PHOTO_MODE_RESTORE_POLL_MILLIS),
                    PHOTO_MODE_RESTORE_POLL_MILLIS);
            return;
        }
        mPhotoModeBeforeRecording = CameraView.PhotoMode.NONE;
        if (mCamera.getPhotoMode() == CameraView.PhotoMode.NONE) {
            mCamera.setPhotoMode(photoMode);
        }
    }

    private class OnTouchListener implements View.OnTouchListener {
        private final int TAP = 1;
        private final int HOLD = 2;
        private final int RELEASE = 3;

        private final long LONG_PRESS = ViewConfiguration.getLongPressTimeout();

        private final Context mContext;

        /**
         * When the finger went down, by the touch's own clock: how long a press lasted is the
         * time between its events, not how long the main thread took to get to them.
         */
        private long mDownEventTime;
        private Rect mViewBoundsRect;
        @SuppressLint("HandlerLeak")
        private final Handler mHandler = new Handler() {
            @Override
            public void handleMessage(Message msg) {
                switch (msg.what) {
                    case TAP:
                        onTap();
                        break;
                    case HOLD:
                        onHold();
                        if (mCamera.getMaxVideoDuration() > 0) {
                            sendEmptyMessageDelayed(RELEASE, mCamera.getMaxVideoDuration());
                        }
                        break;
                    case RELEASE:
                        onRelease();
                        break;
                }
            }
        };

        OnTouchListener(Context context) {
            mContext = context;
        }

        Context getContext() {
            return mContext;
        }

        void onTap() {
            takePictureFromCaptureButton();
        }

        /**
         * Starts a video, or without the microphone asks for it instead: the camera shows
         * without it, and a video records sound. The hold after it is granted records.
         *
         * <p>The video starts through {@link CameraView#startRecording()}, as a tap's picture is
         * taken through {@link CameraView#takePicture()}, so a CameraView subclass that records
         * into files of its own gets the hold's video there, at
         * {@link #onVideoCaptured}.</p>
         *
         * <p>Suppressed because the microphone is checked here first, which lint can't take for
         * the permission: the library's manifest declares none, so lint asks for it wherever
         * the call is.</p>
         */
        @SuppressLint("MissingPermission")
        void onHold() {
            if (ContextCompat.checkSelfPermission(getContext(), Manifest.permission.RECORD_AUDIO)
                    != PackageManager.PERMISSION_GRANTED) {
                mHoldAskedForTheMicrophone = true;
                mMicrophoneRationaleBeforeAsking =
                        shouldShowRequestPermissionRationale(Manifest.permission.RECORD_AUDIO);
                requestPermissions(new String[] {Manifest.permission.RECORD_AUDIO},
                        REQUEST_CODE_MICROPHONE);
                return;
            }
            mHoldAskedForTheMicrophone = false;
            // Through the view rather than the Vibrator, so the system's touch feedback setting
            // decides, as it does for every other tick in the library, and no permission is
            // needed.
            if (mCapture != null) {
                Haptics.held(mCapture);
            }
            // A photo mode takes pictures only, so a hold sets it aside to record, as a camera
            // app's video mode does, and brings it back once the recording has ended.
            mPhotoModeHandler.removeCallbacksAndMessages(null);
            int photoMode = mCamera.getPhotoMode();
            if (photoMode != CameraView.PhotoMode.NONE) {
                mPhotoModeBeforeRecording = photoMode;
                mCamera.setPhotoMode(CameraView.PhotoMode.NONE);
            }
            mCamera.startRecording();
            // A recording behind a capture delay starts once the count ends, so the mode stays
            // aside until the hold is let go, which stops the recording or cancels the count.
            if (!mCamera.isRecording() && mCamera.getCaptureDelay() <= 0) {
                restorePhotoMode(0);
            }
            if (mCamera.isRecording()) {
                boolean hasDurationLimit = mCamera.getMaxVideoDuration() > 0;
                if (mDuration != null) {
                    // Without a limit there is no animator to drive the label, so showing it
                    // would only leave the previous recording's time on screen.
                    mDuration.setVisibility(hasDurationLimit ? View.VISIBLE : View.GONE);
                    mDuration.setText(stringForTime(0));
                }
                if (hasDurationLimit) {
                    mAnimator.setDuration(mCamera.getMaxVideoDuration()).start();
                }
                onRecordStart();
            }
        }

        void onRelease() {
            if (mHoldAskedForTheMicrophone) {
                // Nothing was recorded, so there is nothing to stop.
                mHoldAskedForTheMicrophone = false;
                return;
            }
            mCamera.stopRecording();
            restorePhotoMode(0);
            mAnimator.cancel();
            if (mProgress != null) {
                mProgress.setProgress(0);
            }
            if (mDuration != null) {
                mDuration.setVisibility(View.GONE);
            }
            onRecordStop();
        }

        @SuppressLint("ClickableViewAccessibility")
        @Override
        public boolean onTouch(View v, MotionEvent event) {
            switch (event.getAction()) {
                case MotionEvent.ACTION_DOWN:
                    mDownEventTime = event.getDownTime();
                    mViewBoundsRect = new Rect(v.getLeft(), v.getTop(), v.getRight(), v.getBottom());
                    mHandler.sendEmptyMessageDelayed(HOLD, LONG_PRESS);
                    v.setPressed(true);
                    break;
                case MotionEvent.ACTION_MOVE:
                    // If the user moves their finger off the button, trigger RELEASE
                    if (mViewBoundsRect.contains(v.getLeft() + (int) event.getX(), v.getTop() + (int) event.getY())) {
                        break;
                    }
                    // Fall-through
                case MotionEvent.ACTION_CANCEL:
                    clearHandler();
                    if (delta(event) > LONG_PRESS && (mCamera.getMaxVideoDuration() <= 0 || delta(event) < mCamera.getMaxVideoDuration())) {
                        mHandler.sendEmptyMessage(RELEASE);
                    }
                    v.setPressed(false);
                    break;
                case MotionEvent.ACTION_UP:
                    clearHandler();
                    if (delta(event) < LONG_PRESS) {
                        mHandler.sendEmptyMessage(TAP);
                    } else if ((mCamera.getMaxVideoDuration() <= 0 || delta(event) < mCamera.getMaxVideoDuration())) {
                        mHandler.sendEmptyMessage(RELEASE);
                    }
                    v.setPressed(false);
                    break;
            }
            return true;
        }

        /** How long the finger had been down when this event happened. */
        private long delta(@NonNull MotionEvent event) {
            return event.getEventTime() - mDownEventTime;
        }

        private void clearHandler() {
            mHandler.removeMessages(TAP);
            mHandler.removeMessages(HOLD);
            mHandler.removeMessages(RELEASE);
        }
    }

    /**
     * The permissions the prompt asks for: the required ones and the optional ones, less location
     * when the camera doesn't tag it, as an app turns off with the camera's locationTaggingEnabled
     * attribute or {@link CameraView#setLocationTaggingEnabled}.
     */
    private String[] permissionsToRequest() {
        String[] permissions = concat(REQUIRED_PERMISSIONS, OPTIONAL_PERMISSIONS);
        if (mCamera.isLocationTaggingEnabled()) {
            return permissions;
        }
        List<String> asked = new ArrayList<>();
        for (String permission : permissions) {
            if (!Manifest.permission.ACCESS_FINE_LOCATION.equals(permission)
                    && !Manifest.permission.ACCESS_COARSE_LOCATION.equals(permission)) {
                asked.add(permission);
            }
        }
        return asked.toArray(new String[0]);
    }

    private static <T> T[] concat(T[] first, T[] second) {
        T[] result = Arrays.copyOf(first, first.length + second.length);
        System.arraycopy(second, 0, result, first.length, second.length);
        return result;
    }
}
