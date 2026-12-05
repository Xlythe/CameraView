package com.xlythe.view.camera.ui;

import android.content.Context;
import android.graphics.BlendMode;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Matrix;
import android.graphics.Paint;
import android.graphics.Path;
import android.graphics.RadialGradient;
import android.graphics.RecordingCanvas;
import android.graphics.RectF;
import android.graphics.RenderEffect;
import android.graphics.RenderNode;
import android.graphics.Shader;
import android.os.Build;
import android.view.View;

import androidx.annotation.ColorInt;
import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import androidx.annotation.RequiresApi;
import androidx.annotation.RestrictTo;
import androidx.annotation.UiThread;

/**
 * Draws a line of light, the library's one way of marking what it found: a near-white core in a
 * coloured glow and a wider bloom, both added to the picture as light, the colours flowing through
 * a {@link Palette}. A caller fills the point arrays (where each point is, how wide, opaque,
 * white-hot and where in the colour cycle) and draws.
 *
 * <p>Lines are drawn a few points to a piece rather than one draw per point. The glow is blurred
 * in render nodes on API 31 and up, and stood in for by stacked strokes below that. Call
 * {@link #attach} when the view is attached and {@link #beginFrame} at the start of each
 * {@code onDraw}; nothing here allocates while drawing.</p>
 *
 * @hide
 */
@RestrictTo(RestrictTo.Scope.LIBRARY)
@UiThread
public final class LightLine {
    /** How wide a live line's core is at its head, in dp. */
    public static final float STROKE_DP = 4f;
    /** How wide a settled edge's core is, in dp. */
    public static final float EDGE_DP = 1.75f;
    /** How wide a live line's glow is drawn before it is blurred, in dp. */
    public static final float GLOW_DP = 10f;
    /** How wide a settled edge's glow is drawn before it is blurred, in dp. */
    public static final float EDGE_GLOW_DP = 6f;
    /** How opaque a live line's glow is. */
    public static final float GLOW_ALPHA = 1f;
    /** How opaque a settled edge's glow is. */
    public static final float EDGE_GLOW_ALPHA = 0.6f;
    /** How far along a line its colours take to come round again, in dp. */
    public static final float COLOR_CYCLE_DP = 280f;
    /**
     * How opaque the glow at the far end of a live line is, against its head. The core stays
     * solid there: it fades only as a whole.
     */
    public static final float TAIL_ALPHA = 0.5f;
    /** How far the tight glow hugging a line is blurred, in dp. */
    private static final float BLUR_DP = 3.5f;
    /** How far the wide bloom round a line is blurred, in dp. */
    private static final float BLOOM_BLUR_DP = 14f;
    /** How wide the bloom is drawn before it is blurred, against the glow. */
    private static final float BLOOM_WIDTH = 1.8f;
    /** How opaque the bloom is, against the glow. */
    private static final float BLOOM_ALPHA = 0.45f;
    /** How many points of a line's core are drawn as one piece. */
    private static final int CORE_PIECE = 4;
    /** How many points of a line's glow are drawn as one piece; the blur hides the joins. */
    private static final int GLOW_PIECE = 16;
    /** The most lines drawn in a frame, each taking a pair of blur nodes. */
    private static final int MAX_LINES = 8;

    /** The colours. */
    private final Palette mPalette;
    /** Pixels per dp. */
    private final float mDensity;
    /** Draws each piece of a line's core. */
    private final Paint mCorePaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    /** Draws each piece of a line's glow. */
    private final Paint mGlowPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    /** Draws the spark at a finger. */
    private final Paint mSparkPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    /** One piece of a line, rebuilt for each; reused. */
    private final Path mPiece = new Path();
    /** Where a line and its glow reach, in the view's pixels; reused. */
    private final RectF mBounds = new RectF();
    /** Places the spark's gradient; reused. */
    private final Matrix mSparkMatrix = new Matrix();
    /** The spark's light, of radius 1, in the palette's lead colour. */
    private RadialGradient mSparkShader;
    /** Blurs the glow (a {@code BlurredGlow}), once attached hardware accelerated on API 31+. */
    @Nullable
    private Object mBlurredGlow;

    /** Each point of the line, x then y, in the view's pixels. */
    private float[] mPoints = new float[512];
    /** How wide each point is, against the line's width. */
    private float[] mWidths = new float[256];
    /** How opaque each point is. */
    private float[] mAlphas = new float[256];
    /** How white-hot each point is. */
    private float[] mHeats = new float[256];
    /** Where each point is in the colour cycle. */
    private float[] mPhases = new float[256];

    public LightLine(@NonNull Context context, @NonNull Palette palette) {
        mPalette = palette;
        mDensity = context.getResources().getDisplayMetrics().density;
        for (Paint paint : new Paint[] {mCorePaint, mGlowPaint}) {
            paint.setStyle(Paint.Style.STROKE);
            paint.setStrokeCap(Paint.Cap.ROUND);
            paint.setStrokeJoin(Paint.Join.ROUND);
        }
        paletteChanged();
    }

    /** Picks up a change of the palette's lead colour, for the spark. */
    public void paletteChanged() {
        int lead = mPalette.getHighlight();
        mSparkShader = new RadialGradient(0, 0, 1, new int[] {Color.WHITE,
                Palette.withAlpha(Palette.mix(lead, Color.WHITE, 0.4f), 0.55f),
                lead & 0x00FFFFFF}, new float[] {0f, 0.3f, 1f}, Shader.TileMode.CLAMP);
        mSparkPaint.setShader(mSparkShader);
    }

    /** Readies the blur, once the view is attached to a window that can draw it. */
    public void attach(@NonNull View view) {
        if (Build.VERSION.SDK_INT >= 31 && mBlurredGlow == null && view.isHardwareAccelerated()) {
            mBlurredGlow = new BlurredGlow(MAX_LINES, BLUR_DP * mDensity,
                    BLOOM_BLUR_DP * mDensity);
        }
    }

    /** Frees the blur nodes for a new frame; call at the start of each {@code onDraw}. */
    public void beginFrame() {
        if (Build.VERSION.SDK_INT >= 31 && mBlurredGlow != null) {
            ((BlurredGlow) mBlurredGlow).reset();
        }
    }

    /** Makes room for a line of this many points; call before a frame, as it may allocate. */
    public void ensureCapacity(int points) {
        if (mWidths.length >= points) {
            return;
        }
        int size = Math.max(points, mWidths.length * 2);
        mPoints = new float[size * 2];
        mWidths = new float[size];
        mAlphas = new float[size];
        mHeats = new float[size];
        mPhases = new float[size];
    }

    /** Each point of the line, x then y, in the view's pixels, for the caller to fill. */
    @NonNull
    public float[] points() {
        return mPoints;
    }

    /** How wide each point is, against the line's width, for the caller to fill. */
    @NonNull
    public float[] widths() {
        return mWidths;
    }

    /** How opaque each point is, for the caller to fill. */
    @NonNull
    public float[] alphas() {
        return mAlphas;
    }

    /** How white-hot each point is, for the caller to fill. */
    @NonNull
    public float[] heats() {
        return mHeats;
    }

    /** Where each point is in the colour cycle, for the caller to fill. */
    @NonNull
    public float[] phases() {
        return mPhases;
    }

    /** Pixels per dp, for sizes given in dp. */
    public float density() {
        return mDensity;
    }

    /**
     * Draws the line through the filled points.
     *
     * @param closed whether the line runs back from its last point to its first
     * @param closing how opaque that last piece is, as a lifted loop closes
     * @param core how wide the core is, in the view's pixels
     * @param glowWidth how wide the glow is before it is blurred, in the view's pixels
     * @param glow how opaque the glow is
     */
    public void draw(@NonNull Canvas canvas, int count, boolean closed, float closing,
            float core, float glowWidth, float glow) {
        if (count < 2) {
            return;
        }
        float minX = Float.MAX_VALUE;
        float minY = Float.MAX_VALUE;
        float maxX = -Float.MAX_VALUE;
        float maxY = -Float.MAX_VALUE;
        for (int i = 0; i < count; i++) {
            minX = Math.min(minX, mPoints[i * 2]);
            maxX = Math.max(maxX, mPoints[i * 2]);
            minY = Math.min(minY, mPoints[i * 2 + 1]);
            maxY = Math.max(maxY, mPoints[i * 2 + 1]);
        }
        float pad = glowWidth * BLOOM_WIDTH + BLOOM_BLUR_DP * mDensity * 3;
        mBounds.set(minX - pad, minY - pad, maxX + pad, maxY + pad);
        int segments = closed ? count : count - 1;

        if (glow > 0.004f) {
            if (canBlur(canvas)) {
                // A wide, soft bloom under a tight glow, both added to the picture as light.
                BlurredGlow blurred = (BlurredGlow) mBlurredGlow;
                Canvas bloom = blurred.begin(true, mBounds);
                drawPieces(bloom, 0, segments, count, closing, glowWidth * BLOOM_WIDTH,
                        glow * BLOOM_ALPHA, false);
                blurred.end(true, canvas);
                Canvas tight = blurred.begin(false, mBounds);
                drawPieces(tight, 0, segments, count, closing, glowWidth, glow, false);
                blurred.end(false, canvas);
                blurred.next();
            } else {
                mPiece.rewind();
                float opacity = appendGlowPath(0, segments, count, closing);
                strokeStackedGlow(canvas, glowWidth, glow * opacity);
            }
        }
        drawPieces(canvas, 0, segments, count, closing, core, 1f, true);
    }

    /**
     * Draws several open lines through the filled points as one light. Their glows share a blur,
     * so a shape in pieces, such as a code's four brackets, costs what one line does.
     *
     * @param ends where each line ends, exclusive, in points; the first starts at 0 and each of
     *     the others where the one before it ends
     * @param runs how many lines
     */
    public void drawRuns(@NonNull Canvas canvas, @NonNull int[] ends, int runs, float core,
            float glowWidth, float glow) {
        int count = runs > 0 ? ends[runs - 1] : 0;
        if (count < 2) {
            return;
        }
        float minX = Float.MAX_VALUE;
        float minY = Float.MAX_VALUE;
        float maxX = -Float.MAX_VALUE;
        float maxY = -Float.MAX_VALUE;
        for (int i = 0; i < count; i++) {
            minX = Math.min(minX, mPoints[i * 2]);
            maxX = Math.max(maxX, mPoints[i * 2]);
            minY = Math.min(minY, mPoints[i * 2 + 1]);
            maxY = Math.max(maxY, mPoints[i * 2 + 1]);
        }
        float pad = glowWidth * BLOOM_WIDTH + BLOOM_BLUR_DP * mDensity * 3;
        mBounds.set(minX - pad, minY - pad, maxX + pad, maxY + pad);

        if (glow > 0.004f) {
            if (canBlur(canvas)) {
                BlurredGlow blurred = (BlurredGlow) mBlurredGlow;
                Canvas bloom = blurred.begin(true, mBounds);
                for (int run = 0, start = 0; run < runs; start = ends[run], run++) {
                    int length = ends[run] - start;
                    drawPieces(bloom, start, length - 1, length, 1f, glowWidth * BLOOM_WIDTH,
                            glow * BLOOM_ALPHA, false);
                }
                blurred.end(true, canvas);
                Canvas tight = blurred.begin(false, mBounds);
                for (int run = 0, start = 0; run < runs; start = ends[run], run++) {
                    int length = ends[run] - start;
                    drawPieces(tight, start, length - 1, length, 1f, glowWidth, glow, false);
                }
                blurred.end(false, canvas);
                blurred.next();
            } else {
                mPiece.rewind();
                float opacity = 0f;
                for (int run = 0, start = 0; run < runs; start = ends[run], run++) {
                    int length = ends[run] - start;
                    opacity = Math.max(opacity, appendGlowPath(start, length - 1, length, 1f));
                }
                strokeStackedGlow(canvas, glowWidth, glow * opacity);
            }
        }
        for (int run = 0, start = 0; run < runs; start = ends[run], run++) {
            int length = ends[run] - start;
            drawPieces(canvas, start, length - 1, length, 1f, core, 1f, true);
        }
    }

    /** Whether a glow can be blurred on this canvas, with a pair of nodes still free. */
    private boolean canBlur(@NonNull Canvas canvas) {
        return Build.VERSION.SDK_INT >= 31 && mBlurredGlow != null
                && canvas.isHardwareAccelerated()
                && ((BlurredGlow) mBlurredGlow).hasRoom();
    }

    /**
     * Draws the glow and bloom of any path as light in one colour, as a line's are drawn, for a
     * stroke whose colour is fixed rather than the palette's. Its core is the caller's to stroke.
     *
     * @param bounds where the path reaches, in the canvas's pixels; padded here for the glow
     * @param glowWidth how wide the glow is before it is blurred, in the canvas's pixels
     * @param glow how opaque the glow is
     */
    public void drawPathGlow(@NonNull Canvas canvas, @NonNull Path path, @NonNull RectF bounds,
            @ColorInt int colour, float glowWidth, float glow) {
        if (glow <= 0.004f || path.isEmpty()) {
            return;
        }
        float pad = glowWidth * BLOOM_WIDTH + BLOOM_BLUR_DP * mDensity * 3;
        mBounds.set(bounds.left - pad, bounds.top - pad, bounds.right + pad, bounds.bottom + pad);
        if (Build.VERSION.SDK_INT >= 31 && mBlurredGlow != null
                && canvas.isHardwareAccelerated()
                && ((BlurredGlow) mBlurredGlow).hasRoom()) {
            // A wide, soft bloom under a tight glow, both added to the picture as light.
            BlurredGlow blurred = (BlurredGlow) mBlurredGlow;
            Canvas bloom = blurred.begin(true, mBounds);
            strokeGlow(bloom, path, colour, glowWidth * BLOOM_WIDTH, glow * BLOOM_ALPHA);
            blurred.end(true, canvas);
            Canvas tight = blurred.begin(false, mBounds);
            strokeGlow(tight, path, colour, glowWidth, glow);
            blurred.end(false, canvas);
            blurred.next();
        } else {
            mGlowPaint.setColor(colour);
            for (int pass = 0; pass < 3; pass++) {
                mGlowPaint.setStrokeWidth(glowWidth * (0.7f + pass * 0.9f));
                mGlowPaint.setAlpha(Math.round(255 * Math.min(1f, glow) * (0.3f - pass * 0.09f)));
                canvas.drawPath(path, mGlowPaint);
            }
        }
    }

    /** Strokes a whole path in one colour, for a blur to soften. */
    private void strokeGlow(@NonNull Canvas canvas, @NonNull Path path, @ColorInt int colour,
            float width, float opacity) {
        mGlowPaint.setColor(colour);
        mGlowPaint.setAlpha(Math.min(255, Math.round(255 * opacity)));
        mGlowPaint.setStrokeWidth(width);
        canvas.drawPath(path, mGlowPaint);
    }

    /** A spark of light where a finger is. */
    public void drawSpark(@NonNull Canvas canvas, float x, float y, float radius, float opacity) {
        mSparkMatrix.setScale(radius, radius);
        mSparkMatrix.postTranslate(x, y);
        mSparkShader.setLocalMatrix(mSparkMatrix);
        mSparkPaint.setAlpha(Math.round(255 * opacity));
        canvas.drawCircle(x, y, radius, mSparkPaint);
    }

    /**
     * Without a blur, the glow is the line drawn wide a few times over, fainter each time. This
     * adds a line's shown stretches, from point {@code offset} on, to the path the glow strokes.
     *
     * @return how opaque the line's most opaque stretch is
     */
    private float appendGlowPath(int offset, int segments, int count, float closing) {
        boolean drawing = false;
        float opacity = 0f;
        for (int s = 0; s < segments; s++) {
            int a = offset + s;
            int b = offset + (s + 1) % count;
            float alpha = Math.min(mAlphas[a], mAlphas[b]) * (b == offset ? closing : 1f);
            if (alpha <= 0.004f) {
                drawing = false;
                continue;
            }
            if (!drawing) {
                mPiece.moveTo(mPoints[a * 2], mPoints[a * 2 + 1]);
                drawing = true;
            }
            mPiece.lineTo(mPoints[b * 2], mPoints[b * 2 + 1]);
            opacity = Math.max(opacity, alpha);
        }
        return opacity;
    }

    /** Strokes the glow's path a few times over, wider and fainter each time. */
    private void strokeStackedGlow(@NonNull Canvas canvas, float glowWidth, float glow) {
        mGlowPaint.setColor(mPalette.lead());
        for (int pass = 0; pass < 3; pass++) {
            mGlowPaint.setStrokeWidth(glowWidth * (0.7f + pass * 0.9f));
            mGlowPaint.setAlpha(Math.round(255 * glow * (0.3f - pass * 0.09f)));
            canvas.drawPath(mPiece, mGlowPaint);
        }
    }

    /**
     * Draws a line piece by piece, each in its own width, opacity and colour.
     *
     * @param offset the line's first point
     */
    private void drawPieces(@NonNull Canvas canvas, int offset, int segments, int count,
            float closing, float width, float opacity, boolean isCore) {
        Paint paint = isCore ? mCorePaint : mGlowPaint;
        int step = isCore ? CORE_PIECE : GLOW_PIECE;
        boolean closes = segments == count;
        int open = closes ? count - 1 : segments;
        for (int start = 0; start < open; start += step) {
            drawPiece(canvas, paint, offset, start, Math.min(open, start + step), count, width,
                    opacity, isCore);
        }
        if (closes) {
            // The piece that closes the loop fades in as a lifted loop closes.
            drawPiece(canvas, paint, offset, count - 1, count, count, width, opacity * closing,
                    isCore);
        }
    }

    /**
     * Draws the points from {@code start} to {@code end} of the line beginning at point
     * {@code offset} as one path, in their middle's look.
     */
    private void drawPiece(@NonNull Canvas canvas, @NonNull Paint paint, int offset, int start,
            int end, int count, float width, float opacity, boolean isCore) {
        int middle = offset + (start + end) / 2 % count;
        int after = offset + ((start + end) / 2 + 1) % count;
        float alpha = (mAlphas[middle] + mAlphas[after]) * 0.5f * opacity;
        if (alpha <= 0.004f) {
            return;
        }
        int color = mPalette.at((mPhases[middle] + mPhases[after]) * 0.5f);
        if (isCore) {
            color = Palette.core(color, (mHeats[middle] + mHeats[after]) * 0.5f);
            // The core stays solid down a tail, which the glow fades and the width narrows, so
            // its overlapping pieces never show as beads; it fades only as a whole.
            alpha = Math.min(1f, alpha / TAIL_ALPHA);
        }
        paint.setColor(color);
        paint.setAlpha(Math.min(255, Math.round(255 * alpha)));
        paint.setStrokeWidth(Math.max(0.5f, width * (mWidths[middle] + mWidths[after]) * 0.5f));
        mPiece.rewind();
        int first = offset + start % count;
        mPiece.moveTo(mPoints[first * 2], mPoints[first * 2 + 1]);
        for (int i = start + 1; i <= end; i++) {
            int at = offset + i % count;
            mPiece.lineTo(mPoints[at * 2], mPoints[at * 2 + 1]);
        }
        canvas.drawPath(mPiece, paint);
    }

    /**
     * Blurs glows on the render thread, by recording each into nodes of its own: a tight glow and
     * a wide bloom per line, added to what's beneath as light. A frame that draws several lines
     * takes a pair of nodes for each, since a node shows only what it last recorded.
     */
    @RequiresApi(31)
    private static final class BlurredGlow {
        /** The tight glow of each line drawn this frame. */
        private final RenderNode[] mGlows;
        /** The wide bloom of each line drawn this frame. */
        private final RenderNode[] mBlooms;
        /** The next pair of nodes free this frame. */
        private int mNext;

        BlurredGlow(int lines, float glowRadius, float bloomRadius) {
            mGlows = new RenderNode[lines];
            mBlooms = new RenderNode[lines];
            Paint light = new Paint();
            light.setBlendMode(BlendMode.PLUS);
            RenderEffect glow = RenderEffect.createBlurEffect(glowRadius, glowRadius,
                    Shader.TileMode.DECAL);
            RenderEffect bloom = RenderEffect.createBlurEffect(bloomRadius, bloomRadius,
                    Shader.TileMode.DECAL);
            for (int i = 0; i < lines; i++) {
                mGlows[i] = new RenderNode("LightGlow");
                mGlows[i].setRenderEffect(glow);
                mGlows[i].setUseCompositingLayer(true, light);
                mBlooms[i] = new RenderNode("LightBloom");
                mBlooms[i].setRenderEffect(bloom);
                mBlooms[i].setUseCompositingLayer(true, light);
            }
        }

        /** Frees every node for a new frame. */
        void reset() {
            mNext = 0;
        }

        /** Whether a node pair is free for another line this frame. */
        boolean hasRoom() {
            return mNext < mGlows.length;
        }

        /** Starts recording a glow or bloom that fits in these bounds, in the view's pixels. */
        @NonNull
        Canvas begin(boolean bloom, @NonNull RectF bounds) {
            RenderNode node = bloom ? mBlooms[mNext] : mGlows[mNext];
            int left = (int) Math.floor(bounds.left);
            int top = (int) Math.floor(bounds.top);
            int right = (int) Math.ceil(bounds.right);
            int bottom = (int) Math.ceil(bounds.bottom);
            node.setPosition(left, top, right, bottom);
            RecordingCanvas canvas = node.beginRecording(right - left, bottom - top);
            canvas.translate(-left, -top);
            return canvas;
        }

        /** Ends the recording and draws it, blurred. */
        void end(boolean bloom, @NonNull Canvas canvas) {
            RenderNode node = bloom ? mBlooms[mNext] : mGlows[mNext];
            node.endRecording();
            canvas.drawRenderNode(node);
        }

        /** Moves on to the next pair of nodes. */
        void next() {
            mNext++;
        }
    }
}
