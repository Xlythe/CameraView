package com.xlythe.sample.camera;

import android.content.Context;
import android.view.View;
import android.widget.TextView;

import androidx.annotation.AnyThread;
import androidx.annotation.MainThread;
import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import androidx.annotation.VisibleForTesting;

import com.google.android.material.button.MaterialButton;
import com.google.android.material.slider.Slider;
import com.xlythe.view.camera.CameraReadings;
import com.xlythe.view.camera.CameraView;

import java.util.ArrayList;
import java.util.EnumMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.TimeUnit;

/**
 * The camera's pro panel: a tab for each of exposure compensation, ISO, shutter speed, white
 * balance and focus that the lens can be told, and one slider for the chosen tab, with Auto to
 * hand that control back to the camera.
 *
 * <p>Each tab shows its control's value. While a control is on auto, its tab shows what the
 * camera chose instead, dimmed: a pro camera's readout, from {@link CameraReadings}.</p>
 */
@MainThread
final class ProControls {
    /** The controls, in the order of their tabs. */
    enum Control { EV, ISO, SHUTTER, WB, FOCUS }

    /** The ISO stops the slider moves through, those within the camera's range. */
    @VisibleForTesting
    static final int[] ISO_STOPS = {50, 64, 80, 100, 125, 160, 200, 250, 320, 400, 500, 640, 800,
            1000, 1250, 1600, 2000, 2500, 3200, 4000, 5000, 6400, 8000, 12800};

    /**
     * The shutter speeds the slider moves through, as fractions of a second (8000 is 1/8000 s),
     * fastest first, those within the camera's range.
     */
    @VisibleForTesting
    static final int[] SHUTTER_STOPS = {8000, 4000, 2000, 1000, 500, 250, 125, 60, 30, 15, 8, 4,
            2, 1};

    /** Where the ISO slider starts while the camera hasn't said what it chose. */
    private static final int DEFAULT_ISO = 400;

    /** Where the shutter slider starts while the camera hasn't said what it chose: 1/125 s. */
    private static final int DEFAULT_SHUTTER = 125;

    /** Where the white balance slider starts while the camera chooses: daylight. */
    private static final int DEFAULT_KELVIN = 5500;

    /** How finely white balance moves, in kelvin. */
    private static final int KELVIN_STEP = 100;

    /** How faint a tab's value is while the camera chooses it. */
    private static final float AUTO_ALPHA = 0.6f;

    /** The panel, shown and hidden as a whole. */
    private final View mPanel;

    /** The camera the controls drive. */
    private final CameraView mCamera;

    /** Each control's tab. */
    private final Map<Control, TextView> mTabs = new EnumMap<>(Control.class);

    /** Hands the chosen control back to the camera; checked while the camera has it. */
    private final MaterialButton mAuto;

    /** Sets the chosen control. */
    private final Slider mSlider;

    /** The control the slider shows. */
    private Control mChosen = Control.EV;

    /** The ISO stops within this lens's range. */
    private int[] mIsoStops = new int[0];

    /** The shutter stops within this lens's range. */
    private int[] mShutterStops = new int[0];

    /** What the camera last said it chose, or null. */
    @Nullable
    private CameraReadings mReadings;

    ProControls(@NonNull View panel, @NonNull CameraView camera) {
        mPanel = panel;
        mCamera = camera;
        mTabs.put(Control.EV, panel.findViewById(R.id.pro_ev));
        mTabs.put(Control.ISO, panel.findViewById(R.id.pro_iso));
        mTabs.put(Control.SHUTTER, panel.findViewById(R.id.pro_shutter));
        mTabs.put(Control.WB, panel.findViewById(R.id.pro_wb));
        mTabs.put(Control.FOCUS, panel.findViewById(R.id.pro_focus));
        mAuto = panel.findViewById(R.id.pro_auto);
        mSlider = panel.findViewById(R.id.pro_slider);
        for (Map.Entry<Control, TextView> tab : mTabs.entrySet()) {
            tab.getValue().setOnClickListener(v -> choose(tab.getKey()));
        }
        mAuto.setOnClickListener(v -> setAuto());
        mSlider.addOnChangeListener((slider, value, fromUser) -> {
            if (fromUser) {
                apply(value);
            }
        });
    }

    /** Whether this lens has any control the panel offers. */
    boolean hasAny() {
        return !offered().isEmpty();
    }

    /** Shows or hides the panel. The camera reports what it chooses only while it shows. */
    void setShown(boolean shown) {
        mPanel.setVisibility(shown ? View.VISIBLE : View.GONE);
        mCamera.setOnCameraReadingsListener(shown ? this::onReadings : null);
        if (!shown) {
            mReadings = null;
        }
    }

    /** Whether the panel shows. */
    boolean isShown() {
        return mPanel.getVisibility() == View.VISIBLE;
    }

    /**
     * Offers what this lens can do. Called once the camera opens and after a lens switch, since
     * the other lens may have different ranges, or none.
     */
    void refresh() {
        mIsoStops = stopsWithin(ISO_STOPS, mCamera.getMinIso(), mCamera.getMaxIso());
        long fastest = mCamera.getMinExposureTime(TimeUnit.NANOSECONDS);
        long slowest = mCamera.getMaxExposureTime(TimeUnit.NANOSECONDS);
        // As fractions of a second, the slowest speed is the smallest.
        mShutterStops = stopsWithin(SHUTTER_STOPS,
                slowest <= 0 ? 1 : (int) Math.ceil((double) TimeUnit.SECONDS.toNanos(1) / slowest),
                fastest <= 0 ? 0 : (int) (TimeUnit.SECONDS.toNanos(1) / fastest));
        List<Control> offered = offered();
        for (Map.Entry<Control, TextView> tab : mTabs.entrySet()) {
            tab.getValue().setVisibility(offered.contains(tab.getKey()) ? View.VISIBLE : View.GONE);
        }
        if (!offered.isEmpty() && !offered.contains(mChosen)) {
            mChosen = offered.get(0);
        }
        choose(mChosen);
    }

    /** The controls this lens can be told. */
    private List<Control> offered() {
        List<Control> offered = new ArrayList<>();
        if (mCamera.isExposureCompensationSupported()) {
            offered.add(Control.EV);
        }
        if (mCamera.isManualExposureSupported() && mIsoStops.length > 1) {
            offered.add(Control.ISO);
        }
        if (mCamera.isManualExposureSupported() && mShutterStops.length > 1) {
            offered.add(Control.SHUTTER);
        }
        if (mCamera.isColorTemperatureSupported()) {
            offered.add(Control.WB);
        }
        if (mCamera.isManualFocusSupported()) {
            offered.add(Control.FOCUS);
        }
        return offered;
    }

    private void onReadings(@NonNull CameraReadings readings) {
        mReadings = readings;
        showValues();
    }

    /** Shows the slider for a control, at the value it has. */
    private void choose(@NonNull Control control) {
        mChosen = control;
        for (Map.Entry<Control, TextView> tab : mTabs.entrySet()) {
            tab.getValue().setSelected(tab.getKey() == control);
        }
        // A slider's range must be a whole number of steps, and its value one of them.
        switch (control) {
            case EV:
                setRange(mCamera.getMinExposureCompensation(),
                        mCamera.getMaxExposureCompensation(), 1, mCamera.getExposureCompensation());
                break;
            case ISO:
                // On auto, the slider starts where the camera is, so moving it doesn't jump.
                int iso = mCamera.getIso() != CameraView.ISO_AUTO ? mCamera.getIso()
                        : mReadings != null ? mReadings.getIso() : DEFAULT_ISO;
                setRange(0, mIsoStops.length - 1, 1, nearest(mIsoStops, iso));
                break;
            case SHUTTER:
                long nanos = mCamera.getExposureTime(TimeUnit.NANOSECONDS);
                if (nanos == CameraView.EXPOSURE_TIME_AUTO) {
                    nanos = mReadings != null ? mReadings.getExposureTime(TimeUnit.NANOSECONDS)
                            : TimeUnit.SECONDS.toNanos(1) / DEFAULT_SHUTTER;
                }
                int denominator = nanos <= 0 ? DEFAULT_SHUTTER
                        : (int) (TimeUnit.SECONDS.toNanos(1) / nanos);
                setRange(0, mShutterStops.length - 1, 1, nearest(mShutterStops, denominator));
                break;
            case WB:
                int least = roundUp(mCamera.getMinColorTemperature(), KELVIN_STEP);
                int most = Math.max(least + KELVIN_STEP,
                        mCamera.getMaxColorTemperature() / KELVIN_STEP * KELVIN_STEP);
                int kelvin = mCamera.getColorTemperature();
                if (kelvin == CameraView.COLOR_TEMPERATURE_AUTO) {
                    kelvin = mReadings != null && mReadings.getColorTemperature() > 0
                            ? mReadings.getColorTemperature() : DEFAULT_KELVIN;
                }
                setRange(least, most, KELVIN_STEP, kelvin);
                break;
            case FOCUS:
                // Near at the start and far at the end, as on a focus ring's scale.
                float closest = mCamera.getMinimumFocusDistance();
                float diopters = mCamera.getFocusDistance();
                setRange(0, 100, 1, diopters < 0 || closest <= 0 ? 100
                        : Math.round(100 * (1 - diopters / closest)));
                break;
        }
        showValues();
    }

    /** Sizes the slider, and moves it to the step nearest the value. */
    private void setRange(float from, float to, float step, float value) {
        if (to <= from) {
            to = from + step;
        }
        mSlider.setValueFrom(from);
        mSlider.setValueTo(to);
        mSlider.setStepSize(step);
        float clamped = Math.max(from, Math.min(to, value));
        mSlider.setValue(from + Math.round((clamped - from) / step) * step);
    }

    /** Tells the camera the chosen control's new value, from the slider. */
    private void apply(float value) {
        switch (mChosen) {
            case EV:
                mCamera.setExposureCompensation(Math.round(value));
                break;
            case ISO:
                mCamera.setIso(mIsoStops[Math.round(value)]);
                break;
            case SHUTTER:
                mCamera.setExposureTime(TimeUnit.SECONDS.toNanos(1) / mShutterStops[
                        Math.round(value)], TimeUnit.NANOSECONDS);
                break;
            case WB:
                mCamera.setColorTemperature(Math.round(value));
                break;
            case FOCUS:
                // Focusing by hand marks what's sharp, as pro cameras do.
                mCamera.setFocusPeakingEnabled(true);
                mCamera.setFocusDistance(mCamera.getMinimumFocusDistance() * (1 - value / 100));
                break;
        }
        showValues();
    }

    /** Hands the chosen control back to the camera. */
    private void setAuto() {
        switch (mChosen) {
            case EV:
                mCamera.setExposureCompensation(0);
                break;
            case ISO:
                mCamera.setIso(CameraView.ISO_AUTO);
                break;
            case SHUTTER:
                mCamera.setExposureTime(CameraView.EXPOSURE_TIME_AUTO, TimeUnit.NANOSECONDS);
                break;
            case WB:
                mCamera.setColorTemperature(CameraView.COLOR_TEMPERATURE_AUTO);
                mCamera.setWhiteBalance(CameraView.WhiteBalance.AUTO);
                break;
            case FOCUS:
                mCamera.setFocusPeakingEnabled(false);
                mCamera.setFocusDistance(CameraView.FOCUS_DISTANCE_AUTO);
                break;
        }
        choose(mChosen);
    }

    /** Writes each tab's value, and checks Auto while the camera has the chosen control. */
    private void showValues() {
        Context context = mPanel.getContext();
        CameraReadings readings = mReadings;

        int ev = mCamera.getExposureCompensation();
        show(Control.EV, formatEv(ev, mCamera.getExposureCompensationStep()), ev == 0);

        int iso = mCamera.getIso();
        boolean isoAuto = iso == CameraView.ISO_AUTO;
        int isoShown = isoAuto && readings != null ? readings.getIso() : iso;
        show(Control.ISO, isoShown > 0 ? String.valueOf(isoShown)
                : context.getString(R.string.pro_auto), isoAuto);

        long nanos = mCamera.getExposureTime(TimeUnit.NANOSECONDS);
        boolean shutterAuto = nanos == CameraView.EXPOSURE_TIME_AUTO;
        long nanosShown = shutterAuto && readings != null
                ? readings.getExposureTime(TimeUnit.NANOSECONDS) : nanos;
        show(Control.SHUTTER, nanosShown > 0 ? formatShutter(nanosShown)
                : context.getString(R.string.pro_auto), shutterAuto);

        int kelvin = mCamera.getColorTemperature();
        boolean wbAuto = kelvin == CameraView.COLOR_TEMPERATURE_AUTO;
        int kelvinShown = wbAuto && readings != null ? readings.getColorTemperature() : kelvin;
        show(Control.WB, kelvinShown > 0 ? context.getString(R.string.pro_kelvin, kelvinShown)
                : context.getString(R.string.pro_auto), wbAuto);

        float diopters = mCamera.getFocusDistance();
        boolean focusAuto = diopters < 0;
        float dioptersShown = focusAuto && readings != null ? readings.getFocusDistance()
                : diopters;
        show(Control.FOCUS, dioptersShown >= 0 && mCamera.isFocusDistanceCalibrated()
                ? formatDistance(dioptersShown) : context.getString(focusAuto
                        ? R.string.pro_auto : R.string.pro_manual_focus), focusAuto);
    }

    /** Shows a control's value on its tab, and on Auto if it's the chosen one. */
    private void show(@NonNull Control control, @NonNull String value, boolean auto) {
        TextView tab = mTabs.get(control);
        if (tab != null) {
            tab.setText(value);
            tab.setAlpha(auto ? AUTO_ALPHA : 1f);
        }
        if (control == mChosen) {
            mAuto.setChecked(auto);
        }
    }

    /** The stops from a list that fall within a range, in the list's order. */
    @AnyThread
    @VisibleForTesting
    static int[] stopsWithin(@NonNull int[] stops, int least, int most) {
        List<Integer> within = new ArrayList<>();
        for (int stop : stops) {
            if (stop >= least && stop <= most) {
                within.add(stop);
            }
        }
        int[] result = new int[within.size()];
        for (int i = 0; i < result.length; i++) {
            result[i] = within.get(i);
        }
        return result;
    }

    /** Where in a list of stops the nearest to a value is, or 0 for none. */
    @AnyThread
    @VisibleForTesting
    static int nearest(@NonNull int[] stops, int value) {
        int at = 0;
        for (int i = 1; i < stops.length; i++) {
            if (Math.abs(stops[i] - value) < Math.abs(stops[at] - value)) {
                at = i;
            }
        }
        return at;
    }

    private static int roundUp(int value, int step) {
        return (value + step - 1) / step * step;
    }

    /** An exposure compensation index as the EV it shifts by: "+0.7", "-1.0", or "0". */
    @AnyThread
    @VisibleForTesting
    static String formatEv(int index, float step) {
        return index == 0 ? "0" : String.format(Locale.getDefault(), "%+.1f", index * step);
    }

    /** A shutter speed as photographers write it: "1/125" below a second, "2s" from one up. */
    @AnyThread
    @VisibleForTesting
    static String formatShutter(long nanos) {
        double seconds = nanos / 1e9;
        if (seconds >= 1) {
            return String.format(Locale.getDefault(), "%ds", Math.round(seconds));
        }
        return "1/" + Math.round(1 / seconds);
    }

    /** A focus distance in diopters as metres, or infinity at 0. */
    @AnyThread
    @VisibleForTesting
    static String formatDistance(float diopters) {
        if (diopters <= 0) {
            return "∞";
        }
        float metres = 1 / diopters;
        return metres < 1
                ? String.format(Locale.getDefault(), "%dcm", Math.round(metres * 100))
                : String.format(Locale.getDefault(), "%.1fm", metres);
    }
}
