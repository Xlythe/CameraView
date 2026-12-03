package com.xlythe.view.camera.edit;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import androidx.annotation.VisibleForTesting;

/**
 * How far a picture's content moved between two frames, by phase correlation: the cross-power
 * spectrum of the two, transformed back, peaks at the shift. It is normalised by the square root
 * of its magnitude rather than all of it, which keeps the sharp peak without letting the faintest
 * frequencies, mostly noise and the window's own, weigh as much as the scene's: fully normalised,
 * they pull the peak towards no shift. Frames are small square grey pictures, a power of two on
 * a side, windowed so their edges do not dominate.
 */
final class PhaseCorrelation {
    /** The side of the pictures it compares, in samples: a power of two. */
    private final int mSize;

    /** The Hann window each picture is weighted by, row by row. */
    @NonNull private final double[] mWindow;

    /** The real part of the previous picture's spectrum, or null before the first picture. */
    @Nullable private double[] mPreviousReal;

    /** The imaginary part of the previous picture's spectrum, or null before the first. */
    @Nullable private double[] mPreviousImaginary;

    /** @param size the side of the pictures, a power of two */
    PhaseCorrelation(int size) {
        if (size < 4 || Integer.bitCount(size) != 1) {
            throw new IllegalArgumentException("Not a power of two: " + size);
        }
        mSize = size;
        mWindow = new double[size * size];
        for (int y = 0; y < size; y++) {
            double wy = 0.5 - 0.5 * Math.cos(2 * Math.PI * y / (size - 1));
            for (int x = 0; x < size; x++) {
                double wx = 0.5 - 0.5 * Math.cos(2 * Math.PI * x / (size - 1));
                mWindow[y * size + x] = wx * wy;
            }
        }
    }

    /**
     * Takes the next picture and says how far its content moved from the last one's, in
     * samples, x to the right and y down; or null for the first picture.
     *
     * @param picture the picture's brightness, row by row, size by size
     */
    @Nullable
    double[] next(@NonNull float[] picture) {
        int n = mSize * mSize;
        double mean = 0;
        for (int i = 0; i < n; i++) {
            mean += picture[i];
        }
        mean /= n;
        double[] real = new double[n];
        double[] imaginary = new double[n];
        for (int i = 0; i < n; i++) {
            real[i] = (picture[i] - mean) * mWindow[i];
        }
        transform(real, imaginary, false);
        double[] previousReal = mPreviousReal;
        double[] previousImaginary = mPreviousImaginary;
        mPreviousReal = real;
        mPreviousImaginary = imaginary;
        if (previousReal == null) {
            return null;
        }
        double[] crossReal = new double[n];
        double[] crossImaginary = new double[n];
        for (int i = 0; i < n; i++) {
            // This spectrum times the conjugate of the last one, over its magnitude's root.
            double re = real[i] * previousReal[i] + imaginary[i] * previousImaginary[i];
            double im = imaginary[i] * previousReal[i] - real[i] * previousImaginary[i];
            double magnitude = Math.sqrt(Math.hypot(re, im)) + 1e-12;
            crossReal[i] = re / magnitude;
            crossImaginary[i] = im / magnitude;
        }
        transform(crossReal, crossImaginary, true);
        int best = 0;
        for (int i = 1; i < n; i++) {
            if (crossReal[i] > crossReal[best]) {
                best = i;
            }
        }
        int peakY = best / mSize;
        int peakX = best % mSize;
        double dx = signed(peakX) + refine(crossReal, peakX, peakY, true);
        double dy = signed(peakY) + refine(crossReal, peakX, peakY, false);
        return new double[] {dx, dy};
    }

    /** Forgets the last picture, so the next one starts afresh. */
    void reset() {
        mPreviousReal = null;
        mPreviousImaginary = null;
    }

    /** An index of the correlation as a shift, either way round. */
    private double signed(int index) {
        return index > mSize / 2 ? index - mSize : index;
    }

    /**
     * Where between samples the peak is, along one axis: the vertex of the parabola through it
     * and its neighbours.
     */
    private double refine(@NonNull double[] correlation, int x, int y, boolean alongX) {
        int before = alongX ? y * mSize + (x - 1 + mSize) % mSize
                : ((y - 1 + mSize) % mSize) * mSize + x;
        int after = alongX ? y * mSize + (x + 1) % mSize : ((y + 1) % mSize) * mSize + x;
        double a = correlation[before];
        double b = correlation[y * mSize + x];
        double c = correlation[after];
        double denominator = a - 2 * b + c;
        return denominator == 0 ? 0 : 0.5 * (a - c) / denominator;
    }

    /** A two-dimensional discrete Fourier transform, in place, rows then columns. */
    private void transform(@NonNull double[] real, @NonNull double[] imaginary, boolean inverse) {
        double[] rowReal = new double[mSize];
        double[] rowImaginary = new double[mSize];
        for (int y = 0; y < mSize; y++) {
            System.arraycopy(real, y * mSize, rowReal, 0, mSize);
            System.arraycopy(imaginary, y * mSize, rowImaginary, 0, mSize);
            fft(rowReal, rowImaginary, inverse);
            System.arraycopy(rowReal, 0, real, y * mSize, mSize);
            System.arraycopy(rowImaginary, 0, imaginary, y * mSize, mSize);
        }
        for (int x = 0; x < mSize; x++) {
            for (int y = 0; y < mSize; y++) {
                rowReal[y] = real[y * mSize + x];
                rowImaginary[y] = imaginary[y * mSize + x];
            }
            fft(rowReal, rowImaginary, inverse);
            for (int y = 0; y < mSize; y++) {
                real[y * mSize + x] = rowReal[y];
                imaginary[y * mSize + x] = rowImaginary[y];
            }
        }
    }

    /** An iterative radix-2 fast Fourier transform, in place, unscaled either way. */
    @VisibleForTesting
    static void fft(@NonNull double[] real, @NonNull double[] imaginary, boolean inverse) {
        int n = real.length;
        for (int i = 1, j = 0; i < n; i++) {
            int bit = n >> 1;
            for (; (j & bit) != 0; bit >>= 1) {
                j ^= bit;
            }
            j ^= bit;
            if (i < j) {
                double t = real[i];
                real[i] = real[j];
                real[j] = t;
                t = imaginary[i];
                imaginary[i] = imaginary[j];
                imaginary[j] = t;
            }
        }
        for (int length = 2; length <= n; length <<= 1) {
            double angle = 2 * Math.PI / length * (inverse ? 1 : -1);
            double stepReal = Math.cos(angle);
            double stepImaginary = Math.sin(angle);
            for (int start = 0; start < n; start += length) {
                double wReal = 1;
                double wImaginary = 0;
                for (int k = 0; k < length / 2; k++) {
                    int even = start + k;
                    int odd = even + length / 2;
                    double oddReal = real[odd] * wReal - imaginary[odd] * wImaginary;
                    double oddImaginary = real[odd] * wImaginary + imaginary[odd] * wReal;
                    real[odd] = real[even] - oddReal;
                    imaginary[odd] = imaginary[even] - oddImaginary;
                    real[even] += oddReal;
                    imaginary[even] += oddImaginary;
                    double nextReal = wReal * stepReal - wImaginary * stepImaginary;
                    wImaginary = wReal * stepImaginary + wImaginary * stepReal;
                    wReal = nextReal;
                }
            }
        }
    }
}
