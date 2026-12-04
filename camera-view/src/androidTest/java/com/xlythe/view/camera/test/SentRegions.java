package com.xlythe.view.camera.test;

import android.graphics.Rect;
import android.os.Build;
import android.os.ParcelFileDescriptor;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import androidx.test.platform.app.InstrumentationRegistry;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;

/**
 * The metering and focus regions a camera is actually given, read back from the camera service.
 *
 * <p>From API 31 the camera service can watch chosen keys on every request and result of a client
 * and print them ({@code cmd media.camera watch}). That reads what reached the camera, whichever
 * API sent it: Camera2's and CameraX's regions as they were set, and the old camera API's areas
 * once the framework has turned them into the same active-array coordinates. The results are what
 * the camera says it applied, so they are what is read.</p>
 *
 * <p>Auto-exposure's region is read where the camera reports one. A camera without auto-exposure
 * regions, as the emulator's virtual scene is, still takes a focus region at the same place, and
 * CameraX and the old API send it only that, so the focus region is read there instead.</p>
 */
final class SentRegions implements AutoCloseable {
    /** The key for where auto-exposure meters. */
    private static final String EXPOSURE = "android.control.aeRegions";

    /** The key for where autofocus looks. */
    private static final String FOCUS = "android.control.afRegions";

    /** The client whose regions are read: this test package, which holds the camera. */
    @NonNull private final String mPackage;

    /** The newest exposure result line already read, so that one region isn't read twice. */
    @Nullable private String mLastExposure;

    /** The newest focus result line already read. */
    @Nullable private String mLastFocus;

    private SentRegions(@NonNull String packageName) {
        mPackage = packageName;
    }

    /** Starts watching this package's regions, or returns null where the service can't. */
    @Nullable
    static SentRegions watch() throws IOException {
        if (Build.VERSION.SDK_INT < 31) {
            return null;
        }
        String packageName = InstrumentationRegistry.getInstrumentation().getTargetContext()
                .getPackageName();
        String answer = shell("cmd media.camera watch start -m " + EXPOSURE + "," + FOCUS
                + " -c " + packageName);
        return answer.contains("Started watching") ? new SentRegions(packageName) : null;
    }

    /**
     * The region in the newest result since the last call, in the camera's active-array
     * coordinates: auto-exposure's if it changed, otherwise autofocus's. Null if neither changed
     * to a region, as when the whole frame is metered.
     */
    @Nullable
    Rect newest() throws IOException {
        String exposure = null;
        String focus = null;
        for (String line : shell("cmd media.camera watch dump").split("\n")) {
            if (!line.contains(":" + mPackage + " ")) {
                continue;
            }
            if (line.contains("RES:" + EXPOSURE + ": [")) {
                exposure = line;
            } else if (line.contains("RES:" + FOCUS + ": [")) {
                focus = line;
            }
        }
        Rect region = null;
        if (exposure != null && !exposure.equals(mLastExposure)) {
            region = parse(exposure);
        }
        if (region == null && focus != null && !focus.equals(mLastFocus)) {
            region = parse(focus);
        }
        mLastExposure = exposure;
        mLastFocus = focus;
        return region;
    }

    /** Stops watching. */
    @Override
    public void close() throws IOException {
        shell("cmd media.camera watch stop");
    }

    /** The first region in a result line, or null if it is empty. */
    @Nullable
    private static Rect parse(@NonNull String line) {
        String[] values = line.substring(line.indexOf('[') + 1, line.indexOf(']')).trim()
                .split("\s+");
        if (values.length < 4) {
            return null;
        }
        Rect region = new Rect(Integer.parseInt(values[0]), Integer.parseInt(values[1]),
                Integer.parseInt(values[2]), Integer.parseInt(values[3]));
        return region.isEmpty() ? null : region;
    }

    /** Runs a command as the shell user, who may watch the camera service, returning its output. */
    @NonNull
    private static String shell(@NonNull String command) throws IOException {
        ParcelFileDescriptor output = InstrumentationRegistry.getInstrumentation()
                .getUiAutomation().executeShellCommand(command);
        StringBuilder text = new StringBuilder();
        try (BufferedReader reader = new BufferedReader(new InputStreamReader(
                new ParcelFileDescriptor.AutoCloseInputStream(output), StandardCharsets.UTF_8))) {
            String line;
            while ((line = reader.readLine()) != null) {
                text.append(line).append('\n');
            }
        }
        return text.toString();
    }
}
