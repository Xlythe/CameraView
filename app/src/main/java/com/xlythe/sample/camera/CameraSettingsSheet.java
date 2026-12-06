package com.xlythe.sample.camera;

import android.os.Bundle;
import android.view.LayoutInflater;
import android.view.View;
import android.view.ViewGroup;
import android.widget.CompoundButton;

import androidx.annotation.AnyThread;
import androidx.annotation.MainThread;
import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import androidx.annotation.VisibleForTesting;

import com.google.android.material.bottomsheet.BottomSheetDialogFragment;
import com.google.android.material.button.MaterialButton;
import com.google.android.material.button.MaterialButtonToggleGroup;
import com.xlythe.view.camera.CameraLens;
import com.xlythe.view.camera.CameraView;

import java.util.ArrayList;
import java.util.List;

/**
 * The camera's settings: the few a camera app keeps out of the way, in a sheet. Each row shows
 * only where the camera can do it, and each change reaches the camera at once; CameraView keeps
 * them across a rotation itself.
 */
public class CameraSettingsSheet extends BottomSheetDialogFragment {
    /** The fragment that shows the sheet, which owns the camera. */
    interface Host {
        /** The camera the settings apply to, or null while there is no view. */
        @Nullable
        CameraView getCameraView();

        /** Called once a lens is picked, which holds the zoom at its own. */
        void onLensChanged();
    }

    /** The frame rates offered beside Auto, those the camera records at. */
    @VisibleForTesting
    static final int[] FRAME_RATES = {24, 30, 60};

    @Override
    public View onCreateView(@NonNull LayoutInflater inflater, @Nullable ViewGroup container,
            @Nullable Bundle savedInstanceState) {
        return inflater.inflate(R.layout.sheet_camera_settings, container, false);
    }

    @Override
    public void onViewCreated(@NonNull View view, @Nullable Bundle savedInstanceState) {
        super.onViewCreated(view, savedInstanceState);
        showSettings();
    }

    /**
     * Shows the rows this camera can do, as it's set now. Called again once the camera opens,
     * since a sheet restored after a rotation is built before the camera is.
     */
    @MainThread
    void showSettings() {
        View view = getView();
        CameraView camera = ((Host) requireParentFragment()).getCameraView();
        if (view == null || camera == null) {
            return;
        }
        showAspectRatio(view, camera);
        showLenses(view, camera);
        showCaptureFormat(view, camera);
        showSwitch(view, R.id.settings_motion_photo_row, R.id.settings_motion_photo,
                camera.isMotionPhotoSupported(), camera.isMotionPhotoEnabled(),
                camera::setMotionPhotoEnabled);
        showFrameRates(view, camera);
        showSwitch(view, R.id.settings_stabilization_row, R.id.settings_stabilization,
                camera.isStabilizationSupported(), camera.isStabilizationEnabled(),
                camera::setStabilizationEnabled);
        showSwitch(view, R.id.settings_robot_voice_row, R.id.settings_robot_voice, true,
                camera.getVoice() == CameraView.VOICE_ROBOT,
                on -> camera.setVoice(on ? CameraView.VOICE_ROBOT : CameraView.VOICE_NONE));
        showSwitch(view, R.id.settings_grid_row, R.id.settings_grid, true,
                camera.isGridEnabled(), camera::setGridEnabled);
    }

    /** Shows the shape pictures and videos are taken in. Auto takes the view's, full screen. */
    private static void showAspectRatio(@NonNull View view, @NonNull CameraView camera) {
        MaterialButtonToggleGroup group = view.findViewById(R.id.settings_aspect_ratio);
        group.clearOnButtonCheckedListeners();
        switch (camera.getAspectRatio()) {
            case RATIO_4_3:
                group.check(R.id.settings_ratio_4_3);
                break;
            case RATIO_16_9:
                group.check(R.id.settings_ratio_16_9);
                break;
            case RATIO_1_1:
                group.check(R.id.settings_ratio_1_1);
                break;
            default:
                group.check(R.id.settings_ratio_full);
                break;
        }
        group.addOnButtonCheckedListener((g, id, checked) -> {
            if (!checked) {
                return;
            }
            camera.setAspectRatio(id == R.id.settings_ratio_4_3 ? CameraView.AspectRatio.RATIO_4_3
                    : id == R.id.settings_ratio_16_9 ? CameraView.AspectRatio.RATIO_16_9
                    : id == R.id.settings_ratio_1_1 ? CameraView.AspectRatio.RATIO_1_1
                    : CameraView.AspectRatio.VIEW);
        });
    }

    /**
     * Shows HDR and RAW. Each is a picture format, so turning one on turns the other off. HDR is
     * Ultra HDR pictures and HDR video, each where this lens can.
     */
    private static void showCaptureFormat(@NonNull View view, @NonNull CameraView camera) {
        boolean hdrSupported = camera.isPictureFormatSupported(CameraView.PictureFormat.ULTRA_HDR)
                || camera.isDynamicRangeSupported(CameraView.DynamicRange.HDR);
        boolean rawSupported = camera.isPictureFormatSupported(CameraView.PictureFormat.RAW_JPEG);
        CompoundButton hdr = view.findViewById(R.id.settings_hdr);
        CompoundButton raw = view.findViewById(R.id.settings_raw);
        showSwitch(view, R.id.settings_hdr_row, R.id.settings_hdr, hdrSupported,
                camera.getPictureFormat() == CameraView.PictureFormat.ULTRA_HDR
                        || camera.getDynamicRange() == CameraView.DynamicRange.HDR,
                on -> {
                    if (on) {
                        raw.setChecked(false);
                    }
                    applyCaptureFormat(camera, on, raw.isChecked());
                });
        showSwitch(view, R.id.settings_raw_row, R.id.settings_raw, rawSupported,
                camera.getPictureFormat() == CameraView.PictureFormat.RAW_JPEG,
                on -> {
                    if (on) {
                        hdr.setChecked(false);
                    }
                    applyCaptureFormat(camera, hdr.isChecked(), on);
                });
    }

    /**
     * Captures as HDR and RAW say. A photo mode writes JPEGs, so the camera is asked with none
     * on, and the mode goes back on last.
     */
    @MainThread
    private static void applyCaptureFormat(@NonNull CameraView camera, boolean hdr, boolean raw) {
        int photoMode = camera.getPhotoMode();
        camera.setPhotoMode(CameraView.PhotoMode.NONE);
        camera.setDynamicRange(hdr && camera.isDynamicRangeSupported(CameraView.DynamicRange.HDR)
                ? CameraView.DynamicRange.HDR : CameraView.DynamicRange.SDR);
        camera.setPictureFormat(
                hdr && camera.isPictureFormatSupported(CameraView.PictureFormat.ULTRA_HDR)
                        ? CameraView.PictureFormat.ULTRA_HDR
                        : raw ? CameraView.PictureFormat.RAW_JPEG
                        : CameraView.PictureFormat.JPEG);
        camera.setPhotoMode(photoMode);
    }

    /**
     * Fills the lens row with Auto and each of the camera's lenses, widest first, where it has a
     * choice. A lens of the other camera is kept for when it's back, and shows as Auto meanwhile.
     */
    private void showLenses(@NonNull View view, @NonNull CameraView camera) {
        List<CameraLens> lenses = camera.getLenses();
        view.findViewById(R.id.settings_lens_row)
                .setVisibility(lenses.isEmpty() ? View.GONE : View.VISIBLE);
        MaterialButtonToggleGroup group = view.findViewById(R.id.settings_lens);
        group.setVisibility(lenses.isEmpty() ? View.GONE : View.VISIBLE);
        group.clearOnButtonCheckedListeners();
        group.removeAllViews();
        List<CameraLens> choices = new ArrayList<>();
        choices.add(null);
        choices.addAll(lenses);
        LayoutInflater inflater = getLayoutInflater();
        for (CameraLens lens : choices) {
            MaterialButton button = (MaterialButton) inflater.inflate(
                    R.layout.settings_choice, group, false);
            button.setId(View.generateViewId());
            button.setTag(lens);
            button.setText(lens == null ? getString(R.string.settings_lens_auto)
                    : lens.getEquivalentFocalLength() > 0
                            ? getString(R.string.settings_lens_equivalent,
                                    lens.getEquivalentFocalLength())
                            : getString(R.string.settings_lens_ratio, lens.getZoomRatio()));
            group.addView(button);
        }
        CameraLens picked = camera.getLens();
        group.check(group.getChildAt(lenses.contains(picked) ? lenses.indexOf(picked) + 1 : 0)
                .getId());
        group.addOnButtonCheckedListener((g, id, checked) -> {
            if (checked) {
                camera.setLens((CameraLens) g.findViewById(id).getTag());
                ((Host) requireParentFragment()).onLensChanged();
            }
        });
    }

    /** Fills the frame rate row with Auto and the rates this camera records at. */
    private void showFrameRates(@NonNull View view, @NonNull CameraView camera) {
        List<Integer> rates = offeredFrameRates(camera.getSupportedVideoFrameRates());
        view.findViewById(R.id.settings_frame_rate_row)
                .setVisibility(rates.size() > 1 ? View.VISIBLE : View.GONE);
        MaterialButtonToggleGroup group = view.findViewById(R.id.settings_frame_rate);
        group.setVisibility(rates.size() > 1 ? View.VISIBLE : View.GONE);
        group.clearOnButtonCheckedListeners();
        group.removeAllViews();
        LayoutInflater inflater = getLayoutInflater();
        for (int rate : rates) {
            MaterialButton button = (MaterialButton) inflater.inflate(
                    R.layout.settings_choice, group, false);
            button.setId(View.generateViewId());
            button.setTag(rate);
            button.setText(rate == CameraView.VIDEO_FRAME_RATE_AUTO
                    ? getString(R.string.settings_frame_rate_auto) : String.valueOf(rate));
            group.addView(button);
            if (rate == camera.getVideoFrameRate()) {
                group.check(button.getId());
            }
        }
        if (group.getCheckedButtonId() == View.NO_ID && group.getChildCount() > 0) {
            group.check(group.getChildAt(0).getId());
        }
        group.addOnButtonCheckedListener((g, id, checked) -> {
            if (checked) {
                camera.setVideoFrameRate((Integer) g.findViewById(id).getTag());
            }
        });
    }

    /** Auto, then each of {@link #FRAME_RATES} the camera lists. */
    @AnyThread
    @VisibleForTesting
    static List<Integer> offeredFrameRates(@NonNull List<Integer> supported) {
        List<Integer> rates = new ArrayList<>();
        rates.add(CameraView.VIDEO_FRAME_RATE_AUTO);
        for (int rate : FRAME_RATES) {
            if (supported.contains(rate)) {
                rates.add(rate);
            }
        }
        return rates;
    }

    /** What a switch does when it's turned on or off. */
    private interface OnSwitched {
        void onSwitched(boolean on);
    }

    /** Shows a switch's row where the camera can do it, as it's set now. */
    private static void showSwitch(@NonNull View view, int row, int id, boolean supported,
            boolean on, @NonNull OnSwitched onSwitched) {
        view.findViewById(row).setVisibility(supported ? View.VISIBLE : View.GONE);
        CompoundButton toggle = view.findViewById(id);
        toggle.setOnCheckedChangeListener(null);
        toggle.setChecked(supported && on);
        toggle.setOnCheckedChangeListener((button, checked) -> onSwitched.onSwitched(checked));
    }
}
