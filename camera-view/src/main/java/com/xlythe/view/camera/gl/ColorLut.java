package com.xlythe.view.camera.gl;

import android.content.Context;
import android.net.Uri;

import androidx.annotation.AnyThread;
import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import androidx.annotation.WorkerThread;

import java.io.BufferedReader;
import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.nio.charset.Charset;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Locale;

/**
 * A colour lookup table, read from a {@code .cube} file: the format colourists grade with and
 * export from DaVinci Resolve, Premiere, Photoshop and most LUT packs.
 *
 * <p>A 3D table maps every colour to another by a lattice of samples, interpolated between them,
 * which is how a film emulation or a cinematic grade is shipped. A 1D table maps each channel on
 * its own, like a curve. A file may hold either, or a 1D table to shape the input followed by a
 * 3D one, which is applied in that order.</p>
 *
 * <p>Every keyword of the Adobe Cube LUT Specification 1.0 is read: {@code TITLE},
 * {@code DOMAIN_MIN}, {@code DOMAIN_MAX}, {@code LUT_1D_SIZE} and {@code LUT_3D_SIZE}; and
 * Resolve's {@code LUT_1D_INPUT_RANGE} and {@code LUT_3D_INPUT_RANGE}. Colours outside the
 * domain are held to its edge.</p>
 *
 * <p>Use one in a {@link Look}, in the preview, the recording and the pictures alike.</p>
 */
public final class ColorLut {
    /** The most samples a 1D table may have along its one side, from the specification. */
    private static final int MAX_1D_SIZE = 65536;
    /** The most samples a 3D table may have along each side, from the specification. */
    private static final int MAX_3D_SIZE = 256;
    /** What {@link #logLut} names its copy of the log LUT in the app's cache. */
    private static final String LOG_LUT_FILE = "cameraview-log-to-srgb.cube";
    /** Held while the log LUT is copied, so two callers never write it at once. */
    private static final Object LOG_LUT_LOCK = new Object();

    /** The file's title, or null when it gives none. */
    @Nullable private final String mTitle;
    /** The input red, green and blue that map to each table's first sample. */
    private final float[] mDomainMin;
    /** The input red, green and blue that map to each table's last sample. */
    private final float[] mDomainMax;
    /** The input range of the 3D table, after a 1D table, as min then max; null for the domain. */
    @Nullable private final float[] m3dInputRange;
    /** The 1D table's samples along its side, or 0 for none. */
    private final int m1dSize;
    /** The 1D table, red, green and blue for each sample. */
    private final float[] m1d;
    /** The 3D table's samples along each side, or 0 for none. */
    private final int m3dSize;
    /** The 3D table, red, green and blue for each sample, red changing fastest, then green. */
    private final float[] m3d;

    private ColorLut(@Nullable String title, @NonNull float[] domainMin,
            @NonNull float[] domainMax, @Nullable float[] inputRange3d, int size1d,
            @NonNull float[] table1d, int size3d, @NonNull float[] table3d) {
        mTitle = title;
        mDomainMin = domainMin;
        mDomainMax = domainMax;
        m3dInputRange = inputRange3d;
        m1dSize = size1d;
        m1d = table1d;
        m3dSize = size3d;
        m3d = table3d;
    }

    /**
     * The LUT that grades a {@link com.xlythe.view.camera.CameraView.DynamicRange#LOG LOG}
     * recording, the one its preview is shown through: a {@code .cube} file, 33 samples a side,
     * from Apple Log's curve in BT.2020's primaries to sRGB in BT.709's primaries, clipped, so the
     * graded recording looks as the same scene recorded in SDR would. Hand it to a grading tool
     * or an editor with the recording, or read it with {@link #fromCube}.
     *
     * <p>The library bundles it; this copies it into the app's cache directory, as
     * {@code cameraview-log-to-srgb.cube}, the first time, and returns the same {@code file://}
     * Uri every time after.</p>
     *
     * @throws IOException if the file can't be written there
     */
    @WorkerThread
    @NonNull
    public static Uri logLut(@NonNull Context context) throws IOException {
        File lut = new File(context.getCacheDir(), LOG_LUT_FILE);
        synchronized (LOG_LUT_LOCK) {
            if (!lut.exists() || lut.length() == 0) {
                File partial = new File(lut.getPath() + ".partial");
                try (InputStream in = context.getAssets().open(LogCurve.LUT_ASSET);
                     OutputStream out = new FileOutputStream(partial)) {
                    byte[] buffer = new byte[64 * 1024];
                    int read;
                    while ((read = in.read(buffer)) > 0) {
                        out.write(buffer, 0, read);
                    }
                }
                if (!partial.renameTo(lut)) {
                    throw new IOException("Unable to keep the log LUT at " + lut);
                }
            }
        }
        return Uri.fromFile(lut);
    }

    /**
     * Reads a {@code .cube} file. The stream is read to its end and left open.
     *
     * @throws IOException if it cannot be read, or is not a cube file: a keyword with the wrong
     *     arguments, a size the specification does not allow, a table with the wrong number of
     *     samples, or no table at all
     */
    @WorkerThread
    @NonNull
    public static ColorLut fromCube(@NonNull InputStream in) throws IOException {
        // By name, since StandardCharsets is API 19 and the core build reaches back to 14.
        BufferedReader reader =
                new BufferedReader(new InputStreamReader(in, Charset.forName("UTF-8")));
        String title = null;
        float[] domainMin = {0, 0, 0};
        float[] domainMax = {1, 1, 1};
        float[] inputRange1d = null;
        float[] inputRange3d = null;
        int size1d = 0;
        int size3d = 0;
        List<float[]> samples = new ArrayList<>();
        String line;
        int number = 0;
        while ((line = reader.readLine()) != null) {
            number++;
            String trimmed = line.trim();
            if (number == 1 && trimmed.startsWith("\uFEFF")) {
                trimmed = trimmed.substring(1).trim();
            }
            if (trimmed.isEmpty() || trimmed.startsWith("#")) {
                continue;
            }
            String[] words = trimmed.split("\\s+");
            String keyword = words[0];
            if (Character.isLetter(keyword.charAt(0))) {
                if (!samples.isEmpty()) {
                    throw new IOException("Line " + number + ": " + keyword
                            + " after the table has started");
                }
                switch (keyword) {
                    case "TITLE":
                        title = title(trimmed, number);
                        break;
                    case "DOMAIN_MIN":
                        domainMin = floats(words, 3, number);
                        break;
                    case "DOMAIN_MAX":
                        domainMax = floats(words, 3, number);
                        break;
                    case "LUT_1D_SIZE":
                        size1d = size(words, 2, MAX_1D_SIZE, number);
                        break;
                    case "LUT_3D_SIZE":
                        size3d = size(words, 2, MAX_3D_SIZE, number);
                        break;
                    case "LUT_1D_INPUT_RANGE":
                        inputRange1d = floats(words, 2, number);
                        break;
                    case "LUT_3D_INPUT_RANGE":
                        inputRange3d = floats(words, 2, number);
                        break;
                    default:
                        throw new IOException("Line " + number + ": unknown keyword " + keyword);
                }
                continue;
            }
            samples.add(floats(words, 3, number, 0));
        }
        if (size1d == 0 && size3d == 0) {
            throw new IOException("A cube file names LUT_1D_SIZE or LUT_3D_SIZE");
        }
        int expected = size1d + size3d * size3d * size3d;
        if (samples.size() != expected) {
            throw new IOException("Expected " + expected + " samples, found " + samples.size());
        }
        // Resolve's input range applies to every channel; the domain names one per channel.
        if (inputRange1d != null) {
            domainMin = new float[] {inputRange1d[0], inputRange1d[0], inputRange1d[0]};
            domainMax = new float[] {inputRange1d[1], inputRange1d[1], inputRange1d[1]};
        } else if (inputRange3d != null && size1d == 0) {
            domainMin = new float[] {inputRange3d[0], inputRange3d[0], inputRange3d[0]};
            domainMax = new float[] {inputRange3d[1], inputRange3d[1], inputRange3d[1]};
            inputRange3d = null;
        }
        for (int channel = 0; channel < 3; channel++) {
            if (!(domainMax[channel] > domainMin[channel])) {
                throw new IOException("The domain is empty: " + Arrays.toString(domainMin)
                        + " to " + Arrays.toString(domainMax));
            }
        }
        if (inputRange3d != null && !(inputRange3d[1] > inputRange3d[0])) {
            throw new IOException("The 3D input range is empty: " + Arrays.toString(inputRange3d));
        }
        float[] table1d = flatten(samples, 0, size1d);
        float[] table3d = flatten(samples, size1d, size3d * size3d * size3d);
        return new ColorLut(title, domainMin, domainMax, inputRange3d, size1d, table1d, size3d,
                table3d);
    }

    /** The file's {@code TITLE}, or null when it gives none. */
    @AnyThread
    @Nullable
    public String getTitle() {
        return mTitle;
    }

    /**
     * The input red, green and blue that map to the first sample: the file's {@code DOMAIN_MIN},
     * or the low end of its {@code LUT_1D_INPUT_RANGE}, or of its {@code LUT_3D_INPUT_RANGE} for a
     * 3D table alone. 0, 0, 0 when it names none.
     */
    @AnyThread
    @NonNull
    public float[] getDomainMin() {
        return mDomainMin.clone();
    }

    /** The input red, green and blue that map to the last sample, as {@link #getDomainMin}. */
    @AnyThread
    @NonNull
    public float[] getDomainMax() {
        return mDomainMax.clone();
    }

    /**
     * The range the 3D table reads, after a 1D table has shaped the input, as min then max: the
     * file's {@code LUT_3D_INPUT_RANGE}. Null when there is no 1D table before it, or the file
     * names none and the 3D table reads 0 to 1.
     */
    @AnyThread
    @Nullable
    public float[] get3dInputRange() {
        return m3dInputRange == null ? null : m3dInputRange.clone();
    }

    /** How many samples the 1D table has: the file's {@code LUT_1D_SIZE}, or 0 for none. */
    @AnyThread
    public int get1dSize() {
        return m1dSize;
    }

    /** How many samples the 3D table has along each side: {@code LUT_3D_SIZE}, or 0 for none. */
    @AnyThread
    public int get3dSize() {
        return m3dSize;
    }

    /**
     * Looks a colour up: through the 1D table, if there is one, then the 3D table, if there is
     * one, each interpolated between its samples.
     *
     * @param rgb red, green and blue
     * @return red, green and blue as the table gives them, which a grade is free to put outside
     *     0 to 1
     */
    @AnyThread
    @NonNull
    public float[] apply(@NonNull float[] rgb) {
        float[] out = new float[3];
        for (int channel = 0; channel < 3; channel++) {
            out[channel] = (rgb[channel] - mDomainMin[channel])
                    / (mDomainMax[channel] - mDomainMin[channel]);
        }
        if (m1dSize > 0) {
            for (int channel = 0; channel < 3; channel++) {
                out[channel] = lookUp1d(channel, out[channel]);
            }
            if (m3dSize > 0) {
                float min = m3dInputRange == null ? 0 : m3dInputRange[0];
                float max = m3dInputRange == null ? 1 : m3dInputRange[1];
                for (int channel = 0; channel < 3; channel++) {
                    out[channel] = (out[channel] - min) / (max - min);
                }
            }
        }
        if (m3dSize > 0) {
            out = lookUp3d(out[0], out[1], out[2]);
        }
        return out;
    }

    @Override
    public boolean equals(@Nullable Object other) {
        if (!(other instanceof ColorLut)) {
            return false;
        }
        ColorLut lut = (ColorLut) other;
        return (mTitle == null ? lut.mTitle == null : mTitle.equals(lut.mTitle))
                && Arrays.equals(mDomainMin, lut.mDomainMin)
                && Arrays.equals(mDomainMax, lut.mDomainMax)
                && Arrays.equals(m3dInputRange, lut.m3dInputRange)
                && m1dSize == lut.m1dSize && Arrays.equals(m1d, lut.m1d)
                && m3dSize == lut.m3dSize && Arrays.equals(m3d, lut.m3d);
    }

    @Override
    public int hashCode() {
        return Arrays.hashCode(new Object[] {mTitle, Arrays.hashCode(mDomainMin),
                Arrays.hashCode(mDomainMax), Arrays.hashCode(m3dInputRange), m1dSize,
                Arrays.hashCode(m1d), m3dSize, Arrays.hashCode(m3d)});
    }

    @NonNull
    @Override
    public String toString() {
        return String.format(Locale.US, "ColorLut{title=%s, 1d=%d, 3d=%d}", mTitle, m1dSize,
                m3dSize);
    }

    /** One channel through the 1D table, held to its ends and linear between samples. */
    private float lookUp1d(int channel, float position) {
        float at = clamp(position) * (m1dSize - 1);
        int below = Math.min((int) at, m1dSize - 2);
        float fraction = at - below;
        float low = m1d[below * 3 + channel];
        float high = m1d[(below + 1) * 3 + channel];
        return low + (high - low) * fraction;
    }

    /** A colour through the 3D table, held to its sides and trilinear between samples. */
    @NonNull
    private float[] lookUp3d(float red, float green, float blue) {
        return trilinear(m3d, m3dSize, red, green, blue);
    }

    /**
     * A colour through a 3D table of red, green and blue samples, red changing fastest, then
     * green, held to its sides and trilinear between samples.
     */
    @NonNull
    static float[] trilinear(@NonNull float[] table, int size, float red, float green,
            float blue) {
        float r = clamp(red) * (size - 1);
        float g = clamp(green) * (size - 1);
        float b = clamp(blue) * (size - 1);
        int r0 = Math.min((int) r, size - 2);
        int g0 = Math.min((int) g, size - 2);
        int b0 = Math.min((int) b, size - 2);
        float fr = r - r0;
        float fg = g - g0;
        float fb = b - b0;
        float[] out = new float[3];
        for (int channel = 0; channel < 3; channel++) {
            float c000 = table[index(size, r0, g0, b0) + channel];
            float c100 = table[index(size, r0 + 1, g0, b0) + channel];
            float c010 = table[index(size, r0, g0 + 1, b0) + channel];
            float c110 = table[index(size, r0 + 1, g0 + 1, b0) + channel];
            float c001 = table[index(size, r0, g0, b0 + 1) + channel];
            float c101 = table[index(size, r0 + 1, g0, b0 + 1) + channel];
            float c011 = table[index(size, r0, g0 + 1, b0 + 1) + channel];
            float c111 = table[index(size, r0 + 1, g0 + 1, b0 + 1) + channel];
            float c00 = c000 + (c100 - c000) * fr;
            float c10 = c010 + (c110 - c010) * fr;
            float c01 = c001 + (c101 - c001) * fr;
            float c11 = c011 + (c111 - c011) * fr;
            float c0 = c00 + (c10 - c00) * fg;
            float c1 = c01 + (c11 - c01) * fg;
            out[channel] = c0 + (c1 - c0) * fb;
        }
        return out;
    }

    /** Where a sample's red starts in a table, red changing fastest, then green. */
    static int index(int size, int red, int green, int blue) {
        return ((blue * size + green) * size + red) * 3;
    }

    @NonNull
    private static String title(@NonNull String line, int number) throws IOException {
        int open = line.indexOf('"');
        int close = line.lastIndexOf('"');
        if (open < 0 || close <= open) {
            throw new IOException("Line " + number + ": a TITLE is quoted");
        }
        return line.substring(open + 1, close);
    }

    @NonNull
    private static float[] floats(@NonNull String[] words, int count, int number)
            throws IOException {
        return floats(words, count, number, 1);
    }

    /** The {@code count} numbers on a line, after {@code skip} words. */
    @NonNull
    private static float[] floats(@NonNull String[] words, int count, int number, int skip)
            throws IOException {
        if (words.length != count + skip) {
            throw new IOException("Line " + number + ": expected " + count + " numbers");
        }
        float[] values = new float[count];
        for (int i = 0; i < count; i++) {
            try {
                values[i] = Float.parseFloat(words[i + skip]);
            } catch (NumberFormatException error) {
                throw new IOException("Line " + number + ": not a number: " + words[i + skip]);
            }
            if (Float.isNaN(values[i]) || Float.isInfinite(values[i])) {
                throw new IOException("Line " + number + ": not a finite number");
            }
        }
        return values;
    }

    private static int size(@NonNull String[] words, int min, int max, int number)
            throws IOException {
        if (words.length != 2) {
            throw new IOException("Line " + number + ": " + words[0] + " takes one size");
        }
        int size;
        try {
            size = Integer.parseInt(words[1]);
        } catch (NumberFormatException error) {
            throw new IOException("Line " + number + ": not a size: " + words[1]);
        }
        if (size < min || size > max) {
            throw new IOException("Line " + number + ": " + words[0] + " is " + min + " to "
                    + max + ", not " + size);
        }
        return size;
    }

    @NonNull
    private static float[] flatten(@NonNull List<float[]> samples, int from, int count) {
        float[] table = new float[count * 3];
        for (int i = 0; i < count; i++) {
            System.arraycopy(samples.get(from + i), 0, table, i * 3, 3);
        }
        return table;
    }

    private static float clamp(float value) {
        return Math.max(0, Math.min(1, value));
    }
}
