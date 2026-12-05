package com.xlythe.view.camera.edit;

import android.content.Context;
import android.opengl.GLES20;
import android.util.Log;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import androidx.annotation.OptIn;
import androidx.annotation.RequiresApi;
import androidx.annotation.VisibleForTesting;
import androidx.annotation.WorkerThread;
import androidx.media3.common.VideoFrameProcessingException;
import androidx.media3.common.util.GlProgram;
import androidx.media3.common.util.GlUtil;
import androidx.media3.common.util.Size;
import androidx.media3.common.util.UnstableApi;
import androidx.media3.effect.BaseGlShaderProgram;
import androidx.media3.effect.GlEffect;
import androidx.media3.effect.GlShaderProgram;

import com.xlythe.view.camera.RecordedMotion;

import java.io.File;
import java.io.IOException;
import java.util.Arrays;

/**
 * Steadies one recording's frames from its motion track, as {@link VideoStabilizer} works out:
 * each frame is drawn through its own homography, cropped by the stabilizer's margin and scaled
 * back to its size. A recording with no motion track is steadied from the motion measured in its
 * own frames instead, as {@link FrameStabilizer} works out from {@link MeasuredMotion}.
 *
 * <p>Before steadying, the recording's gyroscope is matched against the motion in its own
 * frames ({@link MotionSync}), which finds how far the track is out of step and the picture's
 * focal length. Where the match is weak, the recording is steadied from its frames too: a track
 * that does not fit its frames would shake them more, not less.</p>
 *
 * <p>The frames arrive with media3's timestamps, which start wherever the composition puts the
 * recording. The first frame to arrive is the recording's first at or after the clip's start,
 * and every later one is that far after it on the recording's clock, at the edit's speed.</p>
 */
@RequiresApi(23)
@OptIn(markerClass = UnstableApi.class)
final class StabilizeEffect implements GlEffect {
    private static final String TAG = StabilizeEffect.class.getSimpleName();

    /** The recording whose motion track steadies it. */
    @NonNull private final File mFile;

    /** Where the clip of it starts, in microseconds on its clock. */
    private final long mStartUs;

    /** Where the clip of it ends, in microseconds on its clock, or {@link Long#MAX_VALUE}. */
    private final long mEndUs;

    /** How much faster than recorded the clip plays. */
    private final float mSpeed;

    /**
     * @param file the recording whose frames these are
     * @param startUs where the clip of it starts, in microseconds
     * @param speed how much faster than recorded the clip plays
     */
    StabilizeEffect(@NonNull File file, long startUs, float speed) {
        this(file, startUs, Long.MAX_VALUE, speed);
    }

    /**
     * @param file the recording whose frames these are
     * @param startUs where the clip of it starts, in microseconds
     * @param endUs where the clip of it ends, in microseconds, or {@link Long#MAX_VALUE} for the
     *     end of the recording
     * @param speed how much faster than recorded the clip plays
     */
    StabilizeEffect(@NonNull File file, long startUs, long endUs, float speed) {
        mFile = file;
        mStartUs = startUs;
        mEndUs = endUs;
        mSpeed = speed;
    }

    @NonNull
    File getFile() {
        return mFile;
    }

    long getStartUs() {
        return mStartUs;
    }

    long getEndUs() {
        return mEndUs;
    }

    float getSpeed() {
        return mSpeed;
    }

    @NonNull
    @Override
    public GlShaderProgram toGlShaderProgram(@NonNull Context context, boolean useHdr)
            throws VideoFrameProcessingException {
        return new ShaderProgram(this, useHdr);
    }

    @Override
    public boolean isNoOp(int inputWidth, int inputHeight) {
        return false;
    }

    /**
     * Which of a recording's frames is the one that arrived at a time: the first to arrive is
     * its first at or after the clip's start, and the rest follow on its clock at the speed.
     *
     * @param frameTimesUs when the recording shows each frame, rising
     * @param firstIndex the recording's first frame at or after the clip's start
     * @param firstArrivalUs when that frame arrived, on media3's clock
     */
    @VisibleForTesting
    static int frameAt(@NonNull long[] frameTimesUs, int firstIndex, long firstArrivalUs,
            long arrivalUs, float speed) {
        long timeUs = frameTimesUs[firstIndex]
                + Math.round((arrivalUs - firstArrivalUs) * (double) speed);
        int index = Arrays.binarySearch(frameTimesUs, timeUs);
        if (index >= 0) {
            return index;
        }
        int after = -index - 1;
        if (after == 0) {
            return 0;
        }
        if (after == frameTimesUs.length) {
            return frameTimesUs.length - 1;
        }
        return timeUs - frameTimesUs[after - 1] <= frameTimesUs[after] - timeUs
                ? after - 1 : after;
    }

    /** The recording's first frame at or after a time, or its last. */
    @VisibleForTesting
    static int firstFrameFrom(@NonNull long[] frameTimesUs, long startUs) {
        for (int i = 0; i < frameTimesUs.length; i++) {
            if (frameTimesUs[i] >= startUs) {
                return i;
            }
        }
        return frameTimesUs.length - 1;
    }

    /**
     * How far the picture arriving at the effect is turned clockwise from how the file stores
     * it: the file's own turn where the decoder stands the picture upright, which shows in its
     * width and height being swapped, and 0 otherwise. -1 where the size matches neither.
     */
    @VisibleForTesting
    static int arrivalTurn(@NonNull RecordedMotion motion, int width, int height) {
        return arrivalTurn(motion.getRotation(), motion.getWidth(), motion.getHeight(), width,
                height);
    }

    /**
     * How far the picture arriving at the effect is turned clockwise from how the file stores
     * it, as {@link #arrivalTurn(RecordedMotion, int, int)} says, from the file's turn and the
     * stored picture's size.
     */
    @VisibleForTesting
    static int arrivalTurn(int rotation, int storedWidth, int storedHeight, int width,
            int height) {
        boolean sideways = rotation % 180 != 0;
        if (sideways && width == storedHeight && height == storedWidth) {
            return rotation;
        }
        if (width == storedWidth && height == storedHeight) {
            // A half turn keeps the size, and the decoder that turns a quarter turns that too.
            return sideways ? 0 : rotation;
        }
        return -1;
    }

    /**
     * Whether a recording is steadied from its motion track: it has one, its frames arrive in a
     * shape the track's picture turns to, and its gyroscope matches its frames. Otherwise it is
     * steadied from the motion measured in its frames.
     *
     * @param motion the recording's motion track, or null for none
     * @param turn how far its frames arrive turned, or -1 where the track's picture cannot turn
     *     to their shape; see {@link #arrivalTurn(RecordedMotion, int, int)}
     * @param sync how well its gyroscope matches its frames, or null where that was not tried
     */
    @VisibleForTesting
    static boolean steadiesFromTrack(@Nullable RecordedMotion motion, int turn,
            @Nullable MotionSync.Result sync) {
        return motion != null && turn >= 0 && sync != null && sync.trusted;
    }

    /**
     * Matches a recording's gyroscope against the motion in its frames, in the picture as the
     * file stores it.
     */
    @WorkerThread
    @NonNull
    static MotionSync.Result sync(@NonNull File file, @NonNull RecordedMotion motion,
            long startUs) {
        long[] times = motion.getGyroscopeTimesUs();
        double[][] rates = new double[times.length][];
        for (int i = 0; i < rates.length; i++) {
            rates[i] = VideoStabilizer.arrivalRates(motion.getGyroscope()[i], 0,
                    motion.isMirrored());
        }
        long from = FrameMotion.windowStartUs(times, rates, motion.getFrameTimesUs(), startUs);
        FrameMotion measured = FrameMotion.measure(file, motion.getFrameTimesUs(), from,
                motion.getWidth(), motion.getHeight());
        if (measured == null) {
            return new MotionSync.Result(0, 0, 1, false, "its frames could not be decoded");
        }
        return MotionSync.match(times,
                VideoStabilizer.integrate(times, rates, motion.getTimeScale()),
                VideoStabilizer.exposureTimesUs(measured.frameTimesUs), measured.shifts,
                VideoStabilizer.focalLengthPixels(motion.getFocalLength35mm(), motion.getWidth(),
                        motion.getHeight()));
    }

    /** Draws each frame through its homography. */
    private static final class ShaderProgram extends BaseGlShaderProgram {
        /** Passes the frame's corners through, with each one's texture coordinate. */
        private static final String VERTEX_SHADER = ""
                + "attribute vec4 aFramePosition;\n"
                + "varying vec2 vTexSamplingCoord;\n"
                + "void main() {\n"
                + "  gl_Position = aFramePosition;\n"
                + "  vTexSamplingCoord = aFramePosition.xy * 0.5 + 0.5;\n"
                + "}\n";

        /**
         * Samples each point of the steady picture where the real one shows it, through the
         * homography of the row the sensor read it out with: a blend of the first row's and the
         * last's, by how far along the readout the point lies.
         */
        private static final String FRAGMENT_SHADER = ""
                + "precision highp float;\n"
                + "uniform sampler2D uTexSampler;\n"
                + "uniform mat3 uFirstRow;\n"
                + "uniform mat3 uLastRow;\n"
                + "uniform vec3 uReadout;\n"
                + "varying vec2 vTexSamplingCoord;\n"
                + "void main() {\n"
                + "  float row = dot(uReadout.xy, vTexSamplingCoord) + uReadout.z;\n"
                + "  row = clamp(row, 0.0, 1.0);\n"
                + "  mat3 homography = uFirstRow * (1.0 - row) + uLastRow * row;\n"
                + "  vec3 point = homography * vec3(vTexSamplingCoord, 1.0);\n"
                + "  gl_FragColor = texture2D(uTexSampler, clamp(point.xy / point.z, 0.0, 1.0));\n"
                + "}\n";

        /** Leaves a frame as it is. */
        private static final float[] IDENTITY = {1, 0, 0, 0, 1, 0, 0, 0, 1};

        /** The effect this draws, for its recording, clip and speed. */
        @NonNull private final StabilizeEffect mEffect;

        /** The program that draws each frame. */
        @NonNull private final GlProgram mProgram;

        /**
         * When the recording shows each frame, rising, for the frames being steadied, or null
         * where none are.
         */
        @Nullable private long[] mFrameTimesUs;

        /**
         * Each of the recording's frames' homographies in texture coordinates, for its first
         * row read out and its last, or null.
         */
        @Nullable private float[][][] mHomographies;

        /** Where along the readout each point lies, as {@link VideoStabilizer#readoutAxis}. */
        @NonNull private float[] mReadout = {0, 0, 0};

        /** The recording's first frame at or after the clip's start. */
        private int mFirstIndex;

        /** When the first frame arrived, on media3's clock, or -1 before it has. */
        private long mFirstArrivalUs = -1;

        ShaderProgram(@NonNull StabilizeEffect effect, boolean useHdr)
                throws VideoFrameProcessingException {
            super(/* useHighPrecisionColorComponents= */ useHdr, /* texturePoolCapacity= */ 1);
            mEffect = effect;
            try {
                mProgram = new GlProgram(VERTEX_SHADER, FRAGMENT_SHADER);
            } catch (GlUtil.GlException e) {
                throw new VideoFrameProcessingException(e);
            }
            mProgram.setBufferAttribute("aFramePosition", GlUtil.getNormalizedCoordinateBounds(),
                    GlUtil.HOMOGENEOUS_COORDINATE_VECTOR_SIZE);
        }

        @WorkerThread
        @NonNull
        @Override
        public Size configure(int inputWidth, int inputHeight) {
            mHomographies = null;
            mFrameTimesUs = null;
            mReadout = new float[] {0, 0, 0};
            mFirstArrivalUs = -1;
            RecordedMotion motion;
            try {
                motion = RecordedMotion.read(mEffect.getFile());
            } catch (IOException | RuntimeException e) {
                Log.w(TAG, "Unable to read the motion of " + mEffect.getFile(), e);
                motion = null;
            }
            int turn = motion == null ? -1 : arrivalTurn(motion, inputWidth, inputHeight);
            MotionSync.Result sync = motion == null || turn < 0 ? null
                    : sync(mEffect.getFile(), motion, mEffect.getStartUs());
            if (!steadiesFromTrack(motion, turn, sync)) {
                Log.w(TAG, "Steadying " + mEffect.getFile() + " from its frames: "
                        + (motion == null ? "it has no motion track" : turn < 0
                        ? "its frames arrive at " + inputWidth + "x" + inputHeight
                        : "its gyroscope does not match its frames (" + sync + ")"));
                steadyFromFrames(inputWidth, inputHeight);
            } else {
                Log.d(TAG, "Matched " + mEffect.getFile().getName() + ": " + sync);
                double[][][] homographies = VideoStabilizer.rowHomographies(motion, turn,
                        inputWidth, inputHeight, sync.offsetUs, sync.lensRatio);
                float[][][] texture = new float[homographies.length][2][];
                for (int i = 0; i < homographies.length; i++) {
                    for (int row = 0; row < 2; row++) {
                        texture[i][row] = VideoStabilizer.textureHomography(
                                homographies[i][row], inputWidth, inputHeight);
                    }
                }
                mHomographies = texture;
                mFrameTimesUs = motion.getFrameTimesUs();
                mReadout = VideoStabilizer.readoutAxis(motion.getPictureTurn(),
                        motion.isMirrored(), turn);
                mFirstIndex = firstFrameFrom(motion.getFrameTimesUs(), mEffect.getStartUs());
                Log.d(TAG, "Steadying " + homographies.length + " frames of "
                        + mEffect.getFile().getName() + ", arriving at " + inputWidth + "x"
                        + inputHeight + " turned " + turn + " from " + motion.getWidth() + "x"
                        + motion.getHeight() + ", from frame " + mFirstIndex
                        + (motion.getReadoutUs() > 0 ? ", reading rows out over "
                        + motion.getReadoutUs() + " us" : ", as a whole"));
            }
            return new Size(inputWidth, inputHeight);
        }

        /**
         * Measures the clip's motion from its own frames and works out each frame's homography
         * from it, or leaves the frames as they are where it cannot be measured. The whole clip
         * is decoded and measured before its first frame is drawn, since each frame's correction
         * depends on the frames after it too.
         */
        @WorkerThread
        private void steadyFromFrames(int inputWidth, int inputHeight) {
            File file = mEffect.getFile();
            long endUs = mEffect.getEndUs();
            MeasuredMotion measured = MeasuredMotion.read(file, mEffect.getStartUs(), endUs);
            int turn = measured == null ? -1 : arrivalTurn(measured.rotation, measured.width,
                    measured.height, inputWidth, inputHeight);
            if (measured == null || turn < 0 || measured.frameTimesUs.length < 2) {
                Log.w(TAG, "Leaving " + file + " as it is: " + (measured == null
                        ? "its frames could not be decoded" : turn < 0
                        ? "its frames arrive at " + inputWidth + "x" + inputHeight
                        : "it has too few frames"));
                return;
            }
            double[][] homographies = FrameStabilizer.homographies(measured.frameTimesUs,
                    measured.motions, turn, inputWidth, inputHeight);
            float[][][] texture = new float[homographies.length][2][];
            for (int i = 0; i < homographies.length; i++) {
                float[] whole = VideoStabilizer.textureHomography(homographies[i], inputWidth,
                        inputHeight);
                texture[i][0] = whole;
                texture[i][1] = whole;
            }
            mHomographies = texture;
            mFrameTimesUs = measured.frameTimesUs;
            // The measured clip starts at its own first frame.
            mFirstIndex = 0;
            int missing = 0;
            for (double[] motion : measured.motions) {
                missing += motion == null ? 1 : 0;
            }
            Log.d(TAG, "Steadying " + homographies.length + " frames of " + file.getName()
                    + " from its frames, arriving at " + inputWidth + "x" + inputHeight
                    + " turned " + turn + ", " + missing + " of them unmeasured");
        }

        @WorkerThread
        @Override
        public void drawFrame(int inputTexId, long presentationTimeUs)
                throws VideoFrameProcessingException {
            float[][] homography = {IDENTITY, IDENTITY};
            float[][][] homographies = mHomographies;
            long[] frameTimesUs = mFrameTimesUs;
            if (homographies != null && frameTimesUs != null) {
                if (mFirstArrivalUs < 0) {
                    mFirstArrivalUs = presentationTimeUs;
                }
                homography = homographies[frameAt(frameTimesUs, mFirstIndex,
                        mFirstArrivalUs, presentationTimeUs, mEffect.getSpeed())];
            }
            try {
                mProgram.use();
                mProgram.setSamplerTexIdUniform("uTexSampler", inputTexId, /* texUnitIndex= */ 0);
                mProgram.setFloatsUniform("uFirstRow", homography[0]);
                mProgram.setFloatsUniform("uLastRow", homography[1]);
                mProgram.setFloatsUniform("uReadout", mReadout);
                mProgram.bindAttributesAndUniforms();
                GLES20.glDrawArrays(GLES20.GL_TRIANGLE_STRIP, /* first= */ 0, /* count= */ 4);
            } catch (GlUtil.GlException e) {
                throw new VideoFrameProcessingException(e, presentationTimeUs);
            }
        }

        @Override
        public void release() throws VideoFrameProcessingException {
            super.release();
            try {
                mProgram.delete();
            } catch (GlUtil.GlException e) {
                throw new VideoFrameProcessingException(e);
            }
        }
    }
}
