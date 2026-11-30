package com.xlythe.view.camera;

import android.app.UiAutomation;
import android.graphics.Bitmap;
import android.graphics.Color;
import android.graphics.ColorSpace;
import android.graphics.Rect;
import android.os.Handler;
import android.os.HandlerThread;
import android.view.PixelCopy;
import android.view.Window;
import android.media.MediaCodecInfo;
import android.media.MediaCodecList;
import android.media.MediaFormat;
import android.os.ParcelFileDescriptor;
import android.util.Log;

import androidx.annotation.NonNull;
import androidx.annotation.RequiresApi;
import androidx.test.platform.app.InstrumentationRegistry;

import java.io.BufferedReader;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * What a device run leaves behind about HDR: what the window holds, read back in linear
 * extended range, the compositor's account of this app's layers, screenshots, and the camera's
 * streams.
 *
 * <p>A screenshot cannot show HDR brightness. A copy of the window can: in an HDR window, SDR
 * white reads back below 1, at the display's SDR share of its range, and HDR content above it.
 * So brightness is measured against a white view in the same copy.</p>
 */
public final class HdrDeviceEvidence {
    /** The package every layer of this app is named after. */
    private static final String PACKAGE = "com.xlythe.view.camera.test";

    private HdrDeviceEvidence() {}

    /**
     * Logs the compositor's lines about this app's layers - each layer's own block, its row in
     * the composition table - and the dataspace of each layer it is composing now, and returns
     * the whole dump for {@link #showsHdr}.
     */
    @NonNull
    public static String compositor(@NonNull String tag, @NonNull String label)
            throws IOException {
        String dump = shell("dumpsys SurfaceFlinger");
        String[] lines = dump.split("\n");
        StringBuilder ours = new StringBuilder();
        for (int i = 0; i < lines.length; i++) {
            String line = lines[i];
            if (!line.contains(PACKAGE)) {
                continue;
            }
            boolean header = line.trim().startsWith("* Layer") || line.trim().startsWith("+ ");
            int end = header ? Math.min(lines.length, i + 30) : i + 1;
            for (int j = i; j < end; j++) {
                ours.append(lines[j]).append('\n');
            }
            i = end - 1;
        }
        for (String line : ours.toString().split("\n")) {
            Log.i(tag, label + " sf: " + line);
        }
        for (Map.Entry<String, String> layer : composedDataspaces(dump).entrySet()) {
            Log.i(tag, label + " composed: " + layer.getKey() + " dataspace=" + layer.getValue()
                    + " bufferTransform=" + layerValue(lines, layer.getKey(), "geomBufferTransform="));
        }
        return dump;
    }

    /**
     * Whether the compositor, in a dump from {@link #compositor}, is composing a layer of this
     * app's whose buffers are BT.2020 HLG or PQ.
     *
     * <p>Only layers in the composition table count. A layer that has left the window can stay
     * listed, buffer and all, until whatever wrote into it lets go of it, but it is not drawn.</p>
     */
    public static boolean showsHdr(@NonNull String dump) {
        for (String dataspace : composedDataspaces(dump).values()) {
            if (dataspace.contains("HLG") || dataspace.contains("ST2084")
                    || dataspace.contains("_PQ")) {
                return true;
            }
        }
        return false;
    }

    /**
     * The layers of this app's that the compositor is composing now, each with the dataspace of
     * its buffers, or "none" for a layer without one.
     */
    @NonNull
    public static Map<String, String> composedDataspaces(@NonNull String dump) {
        String[] lines = dump.split("\n");
        Map<String, String> composed = new LinkedHashMap<>();
        for (String line : lines) {
            int bar = line.lastIndexOf(" | ");
            if (bar < 0 || !line.contains(PACKAGE)) {
                continue;
            }
            String name = line.substring(bar + 3).trim();
            if (name.contains(PACKAGE)) {
                composed.put(name, "none");
            }
        }
        for (Map.Entry<String, String> layer : composed.entrySet()) {
            layer.setValue(layerValue(lines, layer.getKey(), "dataspace="));
        }
        return composed;
    }

    /**
     * One value from a layer's own block in the dump, the word after {@code key}, or "none" where
     * the block has no such value.
     */
    @NonNull
    private static String layerValue(@NonNull String[] lines, @NonNull String name,
            @NonNull String key) {
        String header = "+ LayerFE (" + name + ")";
        for (int i = 0; i < lines.length; i++) {
            if (!lines[i].trim().equals(header)) {
                continue;
            }
            for (int j = i + 1; j < lines.length && !lines[j].trim().startsWith("+ "); j++) {
                int at = lines[j].indexOf(key);
                if (at >= 0) {
                    int space = lines[j].indexOf(' ', at);
                    return lines[j].substring(at + key.length(),
                            space < 0 ? lines[j].length() : space);
                }
            }
            return "none";
        }
        return "none";
    }

    /**
     * A copy of the window, read back through PixelCopy into linear extended sRGB at a quarter
     * of its size, alpha included. Call it off the main thread.
     */
    @RequiresApi(26)
    @NonNull
    public static Bitmap readWindow(@NonNull Window window, int width, int height)
            throws InterruptedException {
        Bitmap copy = Bitmap.createBitmap(width / SCALE, height / SCALE, Bitmap.Config.RGBA_F16,
                true, ColorSpace.get(ColorSpace.Named.LINEAR_EXTENDED_SRGB));
        HandlerThread thread = new HandlerThread("PixelCopy");
        thread.start();
        CountDownLatch done = new CountDownLatch(1);
        AtomicInteger result = new AtomicInteger(-1);
        try {
            PixelCopy.request(window, copy, code -> {
                result.set(code);
                done.countDown();
            }, new Handler(thread.getLooper()));
            if (!done.await(5, TimeUnit.SECONDS) || result.get() != PixelCopy.SUCCESS) {
                throw new AssertionError("PixelCopy of the window failed: " + result.get());
            }
        } finally {
            thread.quitSafely();
        }
        return copy;
    }

    /** How much smaller than the window {@link #readWindow} copies it. */
    public static final int SCALE = 4;

    /**
     * The brightest channel anywhere in a part of the window, given in window coordinates, from
     * a copy {@link #readWindow} made.
     */
    @RequiresApi(26)
    public static float peak(@NonNull Bitmap copy, @NonNull Rect inWindow) {
        float peak = 0f;
        for (int y = Math.max(0, inWindow.top / SCALE);
                y < Math.min(copy.getHeight(), inWindow.bottom / SCALE); y++) {
            for (int x = Math.max(0, inWindow.left / SCALE);
                    x < Math.min(copy.getWidth(), inWindow.right / SCALE); x++) {
                float[] rgba = pixel(copy, x * SCALE, y * SCALE);
                peak = Math.max(peak, Math.max(rgba[0], Math.max(rgba[1], rgba[2])));
            }
        }
        return peak;
    }

    /**
     * The brightest green anywhere in a part of the window. Green alone, so that what is behind
     * a faded view, when it has none, does not count.
     */
    @RequiresApi(26)
    public static float peakGreen(@NonNull Bitmap copy, @NonNull Rect inWindow) {
        float peak = 0f;
        for (int y = Math.max(0, inWindow.top / SCALE);
                y < Math.min(copy.getHeight(), inWindow.bottom / SCALE); y++) {
            for (int x = Math.max(0, inWindow.left / SCALE);
                    x < Math.min(copy.getWidth(), inWindow.right / SCALE); x++) {
                peak = Math.max(peak, pixel(copy, x * SCALE, y * SCALE)[1]);
            }
        }
        return peak;
    }

    /** One pixel, in window coordinates, as linear red, green, blue and alpha. */
    @RequiresApi(26)
    @NonNull
    public static float[] pixel(@NonNull Bitmap copy, int x, int y) {
        long color = copy.getColor(Math.min(copy.getWidth() - 1, x / SCALE),
                Math.min(copy.getHeight() - 1, y / SCALE)).pack();
        return new float[] {
                Color.red(color), Color.green(color), Color.blue(color), Color.alpha(color)};
    }

    /**
     * Whether a decoder here plays 10-bit HEVC (Main 10), as the HDR test clips are. The
     * emulators have none, so an HDR video cannot play there at all.
     */
    public static boolean decodesHevcMain10() {
        for (MediaCodecInfo info : new MediaCodecList(MediaCodecList.REGULAR_CODECS)
                .getCodecInfos()) {
            if (info.isEncoder()) {
                continue;
            }
            for (String type : info.getSupportedTypes()) {
                if (!type.equalsIgnoreCase(MediaFormat.MIMETYPE_VIDEO_HEVC)) {
                    continue;
                }
                for (MediaCodecInfo.CodecProfileLevel level
                        : info.getCapabilitiesForType(type).profileLevels) {
                    if (level.profile == MediaCodecInfo.CodecProfileLevel.HEVCProfileMain10) {
                        return true;
                    }
                }
            }
        }
        return false;
    }

    /** Logs the camera service's account of the streams it is running. */
    public static void cameraStreams(@NonNull String tag, @NonNull String label)
            throws IOException {
        for (String line : shell("dumpsys media.camera").split("\n")) {
            String trimmed = line.trim();
            if (trimmed.startsWith("Stream[") || trimmed.toLowerCase().contains("dynamic range")
                    || trimmed.startsWith("Format") || trimmed.contains("Dataspace")
                    || trimmed.contains("Consumer name") || trimmed.contains("Client package")) {
                Log.i(tag, label + " camera: " + trimmed);
            }
        }
    }

    /** Saves a screenshot under the test's external files, where the run script collects it. */
    public static void screenshot(@NonNull String label) throws IOException {
        UiAutomation automation = InstrumentationRegistry.getInstrumentation().getUiAutomation();
        Bitmap bitmap = automation.takeScreenshot();
        if (bitmap == null) {
            return;
        }
        File directory = InstrumentationRegistry.getInstrumentation().getTargetContext()
                .getExternalFilesDir(null);
        try (FileOutputStream out = new FileOutputStream(new File(directory, label + ".png"))) {
            bitmap.compress(Bitmap.CompressFormat.PNG, 100, out);
        }
    }

    /** Runs a shell command as the shell user, returning what it printed. */
    @NonNull
    public static String shell(@NonNull String command) throws IOException {
        UiAutomation automation = InstrumentationRegistry.getInstrumentation().getUiAutomation();
        ParcelFileDescriptor output = automation.executeShellCommand(command);
        StringBuilder text = new StringBuilder();
        try (BufferedReader reader = new BufferedReader(new InputStreamReader(
                new FileInputStream(output.getFileDescriptor()), StandardCharsets.UTF_8))) {
            String line;
            while ((line = reader.readLine()) != null) {
                text.append(line).append('\n');
            }
        } finally {
            output.close();
        }
        return text.toString();
    }

    /** Copies a file the shell can read, such as one pushed to /data/local/tmp, to a file. */
    public static boolean copyFromShell(@NonNull String path, @NonNull File into)
            throws IOException {
        UiAutomation automation = InstrumentationRegistry.getInstrumentation().getUiAutomation();
        ParcelFileDescriptor output = automation.executeShellCommand("cat " + path);
        long copied = 0;
        try (FileInputStream in = new FileInputStream(output.getFileDescriptor());
                FileOutputStream out = new FileOutputStream(into)) {
            byte[] buffer = new byte[64 * 1024];
            int read;
            while ((read = in.read(buffer)) > 0) {
                out.write(buffer, 0, read);
                copied += read;
            }
        } finally {
            output.close();
        }
        return copied > 0;
    }
}
