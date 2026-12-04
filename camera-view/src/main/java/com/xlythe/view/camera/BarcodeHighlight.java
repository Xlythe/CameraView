package com.xlythe.view.camera;

import static com.xlythe.view.camera.ui.LightLine.EDGE_DP;
import static com.xlythe.view.camera.ui.LightLine.EDGE_GLOW_ALPHA;
import static com.xlythe.view.camera.ui.LightLine.EDGE_GLOW_DP;
import static com.xlythe.view.camera.ui.Motion.ARRIVAL;
import static com.xlythe.view.camera.ui.Motion.CLEAR_MILLIS;
import static com.xlythe.view.camera.ui.Motion.ENDED;
import static com.xlythe.view.camera.ui.Motion.FLOW_PER_SECOND;
import static com.xlythe.view.camera.ui.Motion.MORPH_MILLIS;
import static com.xlythe.view.camera.ui.Motion.REVEAL_MILLIS;
import static com.xlythe.view.camera.ui.Motion.RIPPLE_MILLIS;
import static com.xlythe.view.camera.ui.Motion.SCRIM_MILLIS;
import static com.xlythe.view.camera.ui.Motion.SETTLE_MILLIS;
import static com.xlythe.view.camera.ui.Motion.SWEEP_DELAY_MILLIS;
import static com.xlythe.view.camera.ui.Motion.SWEEP_MILLIS;

import android.content.Context;
import android.content.res.ColorStateList;
import android.graphics.Bitmap;
import android.graphics.BitmapShader;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.ImageFormat;
import android.graphics.Matrix;
import android.graphics.Paint;
import android.graphics.Path;
import android.graphics.Point;
import android.graphics.Rect;
import android.graphics.RectF;
import android.graphics.Shader;
import android.graphics.drawable.Drawable;
import android.media.Image;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.view.Menu;
import android.view.MenuItem;
import android.view.MotionEvent;
import android.view.SoundEffectConstants;
import android.view.View;
import android.view.accessibility.AccessibilityEvent;
import android.view.animation.AnimationUtils;
import android.widget.Button;
import android.widget.PopupMenu;

import androidx.annotation.AnyThread;
import androidx.annotation.IntDef;
import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import androidx.annotation.RequiresApi;
import androidx.annotation.UiThread;
import androidx.annotation.VisibleForTesting;
import androidx.annotation.WorkerThread;
import androidx.core.graphics.Insets;
import androidx.core.graphics.drawable.DrawableCompat;
import androidx.core.view.ViewCompat;
import androidx.core.view.WindowInsetsCompat;
import androidx.core.view.accessibility.AccessibilityNodeInfoCompat;
import androidx.customview.widget.ExploreByTouchHelper;

import com.xlythe.view.camera.ui.Haptics;
import com.xlythe.view.camera.ui.LightLine;
import com.xlythe.view.camera.ui.LightWash;
import com.xlythe.view.camera.ui.Motion;
import com.xlythe.view.camera.ui.Palette;
import com.xlythe.view.camera.ui.Scrim;

import java.lang.annotation.Retention;
import java.lang.annotation.RetentionPolicy;
import java.nio.ByteBuffer;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Iterator;
import java.util.List;

/**
 * Highlights the codes CameraView's barcode scanner finds, in the library's visual language.
 *
 * <p>Brackets of light grow from a seed onto each code's corners and follow it as it moves. A
 * code is chosen once it is the only one and has held still, or when it is tapped. Its pixels,
 * cut from the frame it was found in and squared up, lift out of the scene and float, enlarged,
 * above the dimmed preview while the app acts. Dismissed, they go back to where the code sits.
 * </p>
 *
 * <p>The app may offer actions for the chosen code. Each grows out of the code's edge as it
 * lands, a round button drawn with the action's icon, beside the code as a text selection's
 * toolbar floats beside the selection, and goes back into it as the code is put back.</p>
 */
@UiThread
final class BarcodeHighlight extends View {
    /** How long a single code holds still before it is chosen by itself, in milliseconds. */
    static final long HOLD_MILLIS = 150;
    /** How long a code may go unseen before its brackets let go; a scan misses frames. */
    static final long LOST_MILLIS = 400;
    /** The most codes highlighted at once. */
    static final int MAX_CODES = 4;
    /** The lifted code's longer side, against the view's shorter side. */
    static final float CARD_SIZE = 0.6f;
    /** The most actions offered beside a chosen code. */
    static final int MAX_ACTIONS = 6;
    /** How wide an action's button is, in dp. */
    static final float ACTION_SIZE_DP = 40f;
    /** The space between two action buttons, in dp. */
    static final float ACTION_GAP_DP = 12f;
    /** The space between the chosen code and its actions, in dp. */
    static final float ACTION_MARGIN_DP = 16f;
    /** The space kept between the actions and the edges of the view and the screen, in dp. */
    static final float ACTION_INSET_DP = 16f;
    /** How long after one action starts growing out of the code the next one does, in ms. */
    static final long ACTION_STAGGER_MILLIS = 50;

    /** No code is chosen: brackets follow every code found. */
    static final int TRACKING = 0;
    /** A code is chosen: it lifts, or floats above the scrim. */
    static final int CHOSEN = 1;
    /** The chosen code is going back into the scene. */
    static final int RETURNING = 2;

    /** Where the highlight is between finding codes and holding one up. */
    @IntDef({TRACKING, CHOSEN, RETURNING})
    @Retention(RetentionPolicy.SOURCE)
    @interface State {}

    /** How far a code may drift while holding still, against its size. */
    private static final float STILL = 0.05f;
    /**
     * The furthest ahead of its last frame a moving code's brackets are drawn, in milliseconds:
     * a scan answers for a frame some time gone, and the preview has moved on since.
     */
    private static final long MAX_LEAD_MILLIS = 500;
    /** How much each frame's measured speed counts against the speed so far. */
    private static final float SPEED_WEIGHT = 0.6f;
    /** The oldest a frame is believed to be, in nanoseconds; older means another clock. */
    private static final long MAX_FRAME_AGE_NANOS = 3_000_000_000L;
    /** How quickly brackets catch up with a moving code: their easing's time constant, in ms. */
    private static final float FOLLOW_MILLIS = 70f;
    /** How far along its side each bracket's arm reaches. */
    private static final float ARM = 0.22f;
    /** The shortest a bracket's arm is, in dp. */
    private static final float MIN_ARM_DP = 12f;
    /** The longest a bracket's arm is, in dp. */
    private static final float MAX_ARM_DP = 32f;
    /** The radius of a bracket's bend, in dp. */
    private static final float BEND_DP = 4f;
    /** The radius of the lifted code's corners, in dp. */
    private static final float CARD_RADIUS_DP = 12f;
    /** How wide the seed that brackets grow from is, in dp. */
    private static final float SEED_DP = 10f;
    /** How far outside a code a tap may land and still choose it, in dp. */
    private static final float TAP_SLOP_DP = 16f;
    /** The narrowest the sweep of light across the lifted code is, in dp. */
    private static final float SWEEP_BAND_DP = 24f;
    /** The share of the lift over which its pixels fade in over the scene's. */
    private static final float CARD_FADE_IN = 0.12f;
    /** Where in the return its pixels start fading into the scene's. */
    private static final float CARD_FADE_OUT = 0.7f;
    /** How wide the shade under a bracket's light is, in dp. */
    private static final float SHADE_DP = 3.5f;
    /** How wide the shade's soft edge is, in dp. */
    private static final float SHADE_EDGE_DP = 7f;
    /** How dark the shade under a bracket is, out of 1. */
    private static final float SHADE_ALPHA = 0.3f;
    /** How much brighter a highlight's glow is as it lands. */
    private static final float LANDING_GLOW = 0.6f;
    /** The corners of the unit square, in order round a code from its top left. */
    private static final float[] UNIT_SQUARE = {0f, 0f, 1f, 0f, 1f, 1f, 0f, 1f};
    /** How wide an action's icon is, in dp. */
    private static final float ACTION_ICON_DP = 24f;
    /** How far from an action's middle a tap still presses it, in dp: a 48 dp target. */
    private static final float ACTION_TOUCH_DP = 24f;
    /** How opaque a disabled action's icon and light are, as a disabled control's are. */
    private static final float DISABLED_ALPHA = 0.38f;
    /** How grown and opaque an action must be before a tap presses it. */
    private static final float PRESSABLE = 0.5f;
    /** How many pieces each action's ring of light is drawn in. */
    private static final int RING_POINTS = 32;
    /** An icon's state while its action can be pressed. */
    private static final int[] ENABLED_STATE = {android.R.attr.state_enabled};
    /** An icon's state while its action cannot. */
    private static final int[] DISABLED_STATE = {};

    /** What the highlight needs from the CameraView it's in. */
    interface Host {
        /** How far the display is turned from the device's natural orientation, in degrees. */
        int getDisplayRotation();

        /** Called as a code is chosen, before it lifts. */
        void onBarcodeChosen(@NonNull Barcode barcode);

        /** Called as the chosen code starts back into the scene, or is let go of at once. */
        void onBarcodeDismissed(@NonNull Barcode barcode);

        /** Called as a code is chosen, for the actions to offer beside it; none by default. */
        default void onCreateBarcodeActions(@NonNull Barcode barcode, @NonNull Menu menu) {}

        /** Called as one of the actions beside the chosen code is pressed. */
        default void onBarcodeActionClicked(@NonNull Barcode barcode, @NonNull MenuItem item) {}
    }

    /** An action offered beside the chosen code: one of the app's menu items. */
    @VisibleForTesting
    static final class Action {
        /** The app's item. */
        final MenuItem item;
        /** Its icon, tinted for the button. */
        final Drawable icon;

        Action(@NonNull MenuItem item, @NonNull Drawable icon) {
            this.item = item;
            this.icon = icon;
        }
    }

    /** A code being highlighted. */
    @VisibleForTesting
    static final class Code {
        /** What the code says, which matches it from frame to frame. */
        final String key;
        /** Its corners in the view, padded, as last seen. */
        final float[] target = new float[8];
        /** Its corners in the view as drawn, easing after where it should be by now. */
        final float[] shown = new float[8];
        /** How fast each corner moves in the view, in pixels a millisecond. */
        final float[] speed = new float[8];
        /** When the frame it was last seen in was taken, in uptime milliseconds. */
        long capturedAt;
        /** The code as last scanned. */
        Barcode barcode;
        /** Its pixels from the last frame they were cut from, squared up; null until then. */
        @Nullable
        Bitmap pixels;
        /** Its width over its height, in the frame's pixels. */
        float aspect = 1f;
        /** When it was found. */
        long foundAt;
        /** When it was last seen. */
        long seenAt;
        /** When its brackets started letting go, or -1 while it is still found. */
        long lostAt = -1;
        /** Since when it has held still. */
        long stillSince;
        /**
         * When it was last seen still where it was at {@link #stillSince}. Between frames
         * nothing is known, so only a frame can show it held still.
         */
        long stillSeenAt;
        /** Where it was as it started holding still, across. */
        float anchorX;
        /** Where it was as it started holding still, down. */
        float anchorY;
        /** Whether it was seen in the frame being taken in. */
        boolean seen;
        /** Whether it was chosen and put back, so it is not chosen again by itself. */
        boolean dismissed;

        Code(@NonNull String key) {
            this.key = key;
        }
    }

    /** A code seen in one frame, cut out on the scanner's thread and ready for the main one. */
    @AnyThread
    static final class Sighting {
        /** The code. */
        final Barcode barcode;
        /** What it says, which matches it from frame to frame. */
        final String key;
        /** Its padded corners in the frame as the camera wrote it. */
        final float[] corners;
        /** Its pixels, squared up, or null when none were cut. */
        @Nullable
        final Bitmap pixels;
        /** Its width over its height, in the frame's pixels. */
        final float aspect;

        Sighting(@NonNull Barcode barcode, @NonNull String key, @NonNull float[] corners,
                @Nullable Bitmap pixels, float aspect) {
            this.barcode = barcode;
            this.key = key;
            this.corners = corners;
            this.pixels = pixels;
            this.aspect = aspect;
        }
    }

    /** How one frame lies on the view. */
    @AnyThread
    static final class FrameShape {
        /** The part of the frame the preview shows, in the frame as the camera wrote it. */
        final RectF crop;
        /**
         * The clockwise turn, in degrees, that makes the frame upright: for the device's natural
         * orientation if {@link #displayRelative}, else already for the display's.
         */
        final int rotation;
        /** Whether the display's own turn still has to be taken off {@link #rotation}. */
        final boolean displayRelative;
        /** Whether the preview shows the frame mirrored. */
        final boolean mirrored;
        /** When the frame was taken, in uptime milliseconds. */
        final long capturedAt;

        FrameShape(@NonNull RectF crop, int rotation, boolean displayRelative, boolean mirrored,
                long capturedAt) {
            this.crop = crop;
            this.rotation = rotation;
            this.displayRelative = displayRelative;
            this.mirrored = mirrored;
            this.capturedAt = capturedAt;
        }
    }

    /**
     * Carries what a scanner sees from its thread to the highlight: each code's corners, and its
     * pixels while a code could be chosen.
     */
    static final class Feed {
        /** Delivers sightings on the main thread. */
        private final Handler mMain;
        /** The highlight being fed, or null while there is none. */
        @Nullable
        private volatile BarcodeHighlight mHighlight;
        /** Whether codes' pixels are wanted, which they are until one is chosen. */
        private volatile boolean mCutting = true;

        Feed(@NonNull Handler main) {
            mMain = main;
        }

        /** Feeds this highlight, or none. */
        @UiThread
        void attach(@Nullable BarcodeHighlight highlight) {
            mHighlight = highlight;
            if (highlight != null) {
                highlight.mFeed = this;
            }
        }

        /**
         * How long ago the camera took a frame. A camera stamps frames on the uptime clock or on
         * the realtime one, and says which only through its characteristics, so the age is the
         * nearer of the two that makes sense; 0 if neither does.
         */
        @AnyThread
        @RequiresApi(17)
        static long frameAgeMillis(long timestampNanos) {
            long best = -1;
            for (long clock : new long[] {System.nanoTime(), SystemClock.elapsedRealtimeNanos()}) {
                long age = clock - timestampNanos;
                if (age >= 0 && age < MAX_FRAME_AGE_NANOS && (best < 0 || age < best)) {
                    best = age;
                }
            }
            return best < 0 ? 0 : best / 1_000_000;
        }

        /** Whether a highlight wants the frames. */
        @AnyThread
        boolean isWanted() {
            return mHighlight != null;
        }

        /** Whether codes' pixels are wanted. */
        @AnyThread
        void setCutting(boolean cutting) {
            mCutting = cutting;
        }

        /**
         * Takes one frame's codes, while the frame's image is still the scanner's to read.
         *
         * @param rotation the clockwise turn that makes the image upright, as the scanner was
         *     told
         * @param displayRelative whether the display's own turn still has to come off it
         * @param crop the part of the image the preview shows, or null for all of it
         * @param timestampNanos when the camera took the image, as it stamped it
         */
        @WorkerThread
        @RequiresApi(19)
        void offer(@NonNull Image image, int rotation, boolean displayRelative,
                @Nullable Rect crop, boolean mirrored, long timestampNanos,
                @NonNull List<Barcode> barcodes) {
            if (mHighlight == null) {
                return;
            }
            Image.Plane[] planes = image.getPlanes();
            Yuv yuv = image.getFormat() == ImageFormat.YUV_420_888 && planes.length >= 3
                    ? new Yuv(planes[0].getBuffer(), planes[0].getRowStride(),
                            planes[0].getPixelStride(), planes[1].getBuffer(),
                            planes[2].getBuffer(), planes[1].getRowStride(),
                            planes[1].getPixelStride())
                    : null;
            offer(yuv, image.getWidth(), image.getHeight(), rotation, displayRelative, crop,
                    mirrored, timestampNanos, barcodes);
        }

        /**
         * Takes one frame's codes from the NV21 bytes the old camera API's preview callback
         * hands over. The preview shows the whole frame, turned from the sensor's orientation.
         *
         * @param rotation the sensor's orientation: the clockwise turn that makes the frame
         *     upright on a device in its natural orientation
         * @param timestampNanos when the frame arrived, on the uptime or the realtime clock,
         *     since the old API stamps its callback frames with nothing
         */
        @WorkerThread
        @RequiresApi(19)
        void offer(@NonNull byte[] nv21, int width, int height, int rotation, boolean mirrored,
                long timestampNanos, @NonNull List<Barcode> barcodes) {
            if (mHighlight == null) {
                return;
            }
            offer(Yuv.ofNv21(nv21, width, height), width, height, rotation,
                    true /* displayRelative */, null /* the whole frame is shown */, mirrored,
                    timestampNanos, barcodes);
        }

        /**
         * Puts each code's corners back into the frame as the camera wrote it, cuts the largest
         * few out of the frame while codes' pixels are wanted and it has any to cut, and hands
         * them to the highlight on the main thread.
         */
        @WorkerThread
        @RequiresApi(19)
        private void offer(@Nullable Yuv yuv, int width, int height, int rotation,
                boolean displayRelative, @Nullable Rect crop, boolean mirrored,
                long timestampNanos, @NonNull List<Barcode> barcodes) {
            List<Sighting> sightings = new ArrayList<>(barcodes.size());
            for (Barcode barcode : barcodes) {
                Point[] points = barcode.getCornerPointsInFrame();
                if (points == null || points.length < 4) {
                    continue;
                }
                float[] quad = new float[8];
                for (int i = 0; i < 4; i++) {
                    quad[i * 2] = points[i].x;
                    quad[i * 2 + 1] = points[i].y;
                }
                BarcodeGeometry.uprightToRaw(quad, 4, width, height, rotation);
                BarcodeGeometry.pad(quad, BarcodeGeometry.PAD);
                sightings.add(new Sighting(barcode, keyOf(barcode, sightings.size()), quad,
                        null, 1f));
            }
            // The largest few, which are the ones a user is pointing at.
            List<Sighting> kept = largest(sightings, MAX_CODES);
            boolean cut = mCutting && yuv != null;
            List<Sighting> ready = new ArrayList<>(kept.size());
            for (Sighting sighting : kept) {
                float codeWidth = BarcodeGeometry.width(sighting.corners);
                float codeHeight = BarcodeGeometry.height(sighting.corners);
                if (isSquare(sighting.barcode.getFormat())) {
                    // Seen at an angle it looks narrower, but it is printed square.
                    codeWidth = codeHeight = Math.max(codeWidth, codeHeight);
                }
                Bitmap pixels = null;
                if (cut) {
                    int[] size = BarcodeGeometry.liftSize(codeWidth, codeHeight);
                    int[] argb = new int[size[0] * size[1]];
                    BarcodeGeometry.cut(yuv.y, yuv.yRowStride, yuv.yPixelStride, yuv.u, yuv.v,
                            yuv.uvRowStride, yuv.uvPixelStride, width, height, sighting.corners,
                            size[0], size[1], argb);
                    pixels = Bitmap.createBitmap(argb, size[0], size[1], Bitmap.Config.ARGB_8888);
                }
                ready.add(new Sighting(sighting.barcode, sighting.key, sighting.corners, pixels,
                        codeHeight > 0f ? codeWidth / codeHeight : 1f));
            }
            RectF shown = crop == null ? new RectF(0, 0, width, height) : new RectF(crop);
            FrameShape shape = new FrameShape(shown, rotation, displayRelative, mirrored,
                    SystemClock.uptimeMillis() - frameAgeMillis(timestampNanos));
            mMain.post(() -> {
                BarcodeHighlight highlight = mHighlight;
                if (highlight != null) {
                    highlight.onSighted(ready, shape);
                }
            });
        }
    }

    /** A YUV 4:2:0 frame's planes, as {@link BarcodeGeometry#cut} reads them. */
    @AnyThread
    static final class Yuv {
        /** The luma plane. */
        final ByteBuffer y;
        /** Bytes from one luma row to the next. */
        final int yRowStride;
        /** Bytes from one luma pixel to the next. */
        final int yPixelStride;
        /** The blue-difference chroma plane, from its first sample. */
        final ByteBuffer u;
        /** The red-difference chroma plane, from its first sample. */
        final ByteBuffer v;
        /** Bytes from one chroma row to the next, in either chroma plane. */
        final int uvRowStride;
        /** Bytes from one chroma sample to the next, in either chroma plane. */
        final int uvPixelStride;

        Yuv(@NonNull ByteBuffer y, int yRowStride, int yPixelStride, @NonNull ByteBuffer u,
                @NonNull ByteBuffer v, int uvRowStride, int uvPixelStride) {
            this.y = y;
            this.yRowStride = yRowStride;
            this.yPixelStride = yPixelStride;
            this.u = u;
            this.v = v;
            this.uvRowStride = uvRowStride;
            this.uvPixelStride = uvPixelStride;
        }

        /**
         * An NV21 frame's planes: the luma rows, then one row of interleaved V and U samples
         * for every two, each row as wide as the frame. Null if the bytes are too few.
         */
        @Nullable
        static Yuv ofNv21(@NonNull byte[] nv21, int width, int height) {
            int luma = width * height;
            if (width <= 0 || height <= 0 || nv21.length < luma + luma / 2) {
                return null;
            }
            // Sliced, so that each chroma plane's first sample is its index 0.
            ByteBuffer v = ByteBuffer.wrap(nv21, luma, nv21.length - luma).slice();
            ByteBuffer u = ByteBuffer.wrap(nv21, luma + 1, nv21.length - luma - 1).slice();
            return new Yuv(ByteBuffer.wrap(nv21), width, 1, u, v, width, 2);
        }
    }

    /**
     * The app's listener, with the feed the scanners hand frames to. CameraView gives this to
     * every scanner, so each backend's reaches the highlight the same way.
     */
    static final class Scanning implements CameraView.BarcodeDetectorListener {
        /** The app's listener. */
        private final CameraView.BarcodeDetectorListener mApp;
        /** Where the scanner's frames go for the highlight. */
        private final Feed mFeed;

        Scanning(@NonNull CameraView.BarcodeDetectorListener app, @NonNull Feed feed) {
            mApp = app;
            mFeed = feed;
        }

        /** The feed behind a listener a scanner was given, if it has one that wants frames. */
        @AnyThread
        @Nullable
        static Feed feedOf(@Nullable CameraView.BarcodeDetectorListener listener) {
            if (listener instanceof Scanning) {
                Feed feed = ((Scanning) listener).mFeed;
                return feed.isWanted() ? feed : null;
            }
            return null;
        }

        @AnyThread
        @Override
        public void onBarcodeFound(List<Barcode> barcodes) {
            mApp.onBarcodeFound(barcodes);
        }

        @Override
        public void onBarcodeChosen(@NonNull Barcode barcode) {
            mApp.onBarcodeChosen(barcode);
        }

        @Override
        public void onBarcodeDismissed(@NonNull Barcode barcode) {
            mApp.onBarcodeDismissed(barcode);
        }

        @Override
        public void onCreateBarcodeActions(@NonNull Barcode barcode, @NonNull Menu menu) {
            mApp.onCreateBarcodeActions(barcode, menu);
        }

        @Override
        public boolean onBarcodeActionClicked(@NonNull Barcode barcode, @NonNull MenuItem item) {
            return mApp.onBarcodeActionClicked(barcode, item);
        }
    }

    /** Draws the brackets and the lifted code's edge. */
    private final LightLine mLine;
    /** Dims the preview behind a lifted code. */
    private final Scrim mScrim;
    /** Light passing through the lifted code. */
    private final LightWash mWash;
    /** Pixels per dp. */
    private final float mDensity;
    /** The codes being highlighted, the chosen one among them. */
    private final List<Code> mCodes = new ArrayList<>();
    /** Where the chosen code was in the scene as it was chosen. */
    private final float[] mFound = new float[8];
    /** A code's corners as drawn this frame; reused. */
    private final float[] mCorners = new float[8];
    /** Where a code's corners land in the view, as a frame is taken in; reused. */
    private final float[] mMapped = new float[8];
    /** The lifted pixels' corners, for mapping them onto the code; reused. */
    private final float[] mCardSource = new float[8];
    /** Maps the lifted pixels onto the code's corners; reused. */
    private final Matrix mCardMatrix = new Matrix();
    /** Draws the lifted pixels, unfiltered so the code's modules stay sharp. */
    private final Paint mCardPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    /** Darkens under brackets, so their light reads on white paper. */
    private final Paint mShadePaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    /** The brackets the shade goes under; reused. */
    private final Path mShadePath = new Path();
    /** The lifted code's rounded shape; reused. */
    private final Path mCardPath = new Path();
    /** The lifted code's bounds; reused. */
    private final RectF mCardBounds = new RectF();
    /** The view's bounds; reused. */
    private final RectF mBounds = new RectF();
    /** The map from the unit square onto the lifted code; reused. */
    private final double[] mSquare = new double[8];
    /** Where the tap lands on the lifted code; reused. */
    private final float[] mTapAt = new float[2];
    /** The card's size, across then down; reused. */
    private final float[] mCardSize = new float[2];
    /** Where each run of bracket points ends. */
    private final int[] mRunEnds = new int[(MAX_CODES + 1) * 4];
    /** Ticks as a lifted code lands. */
    private final Runnable mTick = this::tick;
    /** Schedules the tick, whether or not the view is attached yet. */
    private final Handler mMain = new Handler(Looper.getMainLooper());
    /** The actions offered beside the chosen code, in order; empty unless the app offers some. */
    private final List<Action> mActions = new ArrayList<>();
    /** Where each action's button is, x then y, as last laid out. */
    private final float[] mActionAt = new float[MAX_ACTIONS * 2];
    /** How far each action's button has grown out of the code, as last laid out. */
    private final float[] mActionGrowth = new float[MAX_ACTIONS];
    /** How opaque each action's button is, as last laid out. */
    private final float[] mActionOpacity = new float[MAX_ACTIONS];
    /** Where each action's button goes once it is out, x then y, as last laid out. */
    private final float[] mActionTargets = new float[MAX_ACTIONS * 2];
    /** The chosen code's bounds as drawn; reused. */
    private final RectF mCodeBounds = new RectF();
    /** Where actions may go: the view, less the system's bars over it and a margin. */
    private final RectF mSafe = new RectF();
    /** Where this view is in its window; reused. */
    private final int[] mInWindow = new int[2];
    /** Fills each action's button with a pool of the scrim's dark, so its icon reads. */
    private final Paint mActionPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    /** An action's round shape, for the light through it; reused. */
    private final Path mActionPath = new Path();
    /** Reads the actions out to accessibility services, and presses them for them. */
    private final ActionAccessibility mAccessibility;

    /** Whether the highlight is on. */
    private boolean mHighlighting;
    /** Where the highlight is between finding codes and holding one up. */
    @State
    private int mState = TRACKING;
    /** The chosen code, from choosing until it is back in the scene. */
    @Nullable
    private Code mChosen;
    /** The chosen code's pixels, as it was chosen; null if none were cut. */
    @Nullable
    private Bitmap mCard;
    /** Paints {@link #mCard}. */
    @Nullable
    private BitmapShader mCardShader;
    /** The chosen code's width over its height. */
    private float mCardAspect = 1f;
    /** When the code was chosen. */
    private long mChosenAt;
    /** When it was dismissed. */
    private long mDismissedAt;
    /** How far it had lifted when dismissed. */
    private float mReturnFrom;
    /** How dark the scrim was when it was dismissed, against its fullest. */
    private float mScrimFrom;
    /** Where on the code a tap chose it, across its unit square, or -1 if none did. */
    private float mTapU = -1f;
    /** Where on the code a tap chose it, down its unit square. */
    private float mTapV;
    /** Whether the chosen code's landing has ticked. */
    private boolean mTicked;
    /** The system's animator duration scale, as of the last thing that happened. */
    private float mScale = 1f;
    /** When the last frame was drawn, for easing brackets after a moving code. */
    private long mLastDrawAt;
    /** How far colours had flowed as the last change started, in cycles. */
    private float mFlowFrom;
    /** When the last change started the colours flowing. */
    private long mFlowStart;
    /** The CameraView this is in. */
    @Nullable
    private Host mHost;
    /** The feed bringing frames, told whether codes' pixels are still wanted. */
    @Nullable
    private Feed mFeed;
    /** Which side of the chosen code its actions are on, as last laid out. */
    @BarcodeActionLayout.Side
    private int mActionSide = BarcodeActionLayout.ABOVE;
    /** The action last pressed, or -1. */
    private int mPressed = -1;
    /** When it was pressed. */
    private long mPressedAt;
    /** Where it was pressed, across. */
    private float mPressedX;
    /** Where it was pressed, down. */
    private float mPressedY;

    BarcodeHighlight(@NonNull Context context) {
        super(context);
        mDensity = context.getResources().getDisplayMetrics().density;
        Palette palette = new Palette(context);
        mLine = new LightLine(context, palette);
        mScrim = new Scrim(context);
        mWash = new LightWash(palette);
        mCardPaint.setFilterBitmap(false);
        mShadePaint.setStyle(Paint.Style.STROKE);
        mShadePaint.setStrokeCap(Paint.Cap.ROUND);
        mShadePaint.setStrokeJoin(Paint.Join.ROUND);
        mShadePaint.setColor(Color.BLACK);
        mActionPaint.setColor(Color.BLACK);
        mAccessibility = new ActionAccessibility();
        ViewCompat.setAccessibilityDelegate(this, mAccessibility);
    }

    /** Connects the highlight to the CameraView it is in. */
    void setHost(@Nullable Host host) {
        mHost = host;
    }

    /** Turns the highlight on or off. Off, it lets go of everything at once. */
    void setHighlighting(boolean highlighting) {
        mHighlighting = highlighting;
        if (!highlighting) {
            Code held = mState == CHOSEN ? mChosen : null;
            mCodes.clear();
            mChosen = null;
            mState = TRACKING;
            mCard = null;
            mCardShader = null;
            mCardPaint.setShader(null);
            mMain.removeCallbacks(mTick);
            clearActions();
            setCutting(true);
            invalidate();
            if (held != null && held.barcode != null && mHost != null) {
                mHost.onBarcodeDismissed(held.barcode);
            }
        }
    }

    /** Whether a code is lifted, or on its way up, and not yet put back. */
    boolean isHolding() {
        return mState == CHOSEN;
    }

    /** Whether the highlight is on. */
    boolean isHighlighting() {
        return mHighlighting;
    }

    /**
     * The scanner stopped: every code's brackets let go. A lifted code stays up until it is
     * dismissed, since the app may still be acting on it.
     */
    void scannerStopped() {
        long now = now();
        for (Code code : mCodes) {
            if (code != mChosen && code.lostAt < 0) {
                code.lostAt = now;
            }
        }
        invalidate();
    }

    /** Takes in the codes seen in one frame. */
    void onSighted(@NonNull List<Sighting> sightings, @NonNull FrameShape shape) {
        if (!mHighlighting || getWidth() == 0 || getHeight() == 0) {
            return;
        }
        long now = now();
        mScale = Motion.durationScale(getContext());
        int rotation = shape.displayRelative && mHost != null
                ? shape.rotation - mHost.getDisplayRotation() : shape.rotation;
        Matrix toView = TransformMath.centerCrop(shape.crop, TransformMath.within360(rotation),
                shape.mirrored, getWidth(), getHeight());
        for (Code code : mCodes) {
            code.seen = false;
        }
        for (Sighting sighting : sightings) {
            toView.mapPoints(mMapped, sighting.corners);
            Code code = match(sighting.key, mMapped);
            if (code == null) {
                if (liveCodes() >= MAX_CODES) {
                    continue;
                }
                code = new Code(sighting.key);
                code.foundAt = now;
                code.stillSince = now;
                code.stillSeenAt = now;
                System.arraycopy(mMapped, 0, code.shown, 0, 8);
                code.anchorX = centreX(mMapped);
                code.anchorY = centreY(mMapped);
                mCodes.add(code);
                startFlow(now);
            } else if (code.lostAt >= 0) {
                // Seen again before its brackets had gone: they come back where they were.
                code.lostAt = -1;
            }
            long sinceLast = shape.capturedAt - code.capturedAt;
            for (int i = 0; i < 8; i++) {
                float measured = code.capturedAt > 0 && sinceLast > 0
                        && sinceLast <= MAX_LEAD_MILLIS
                        ? (mMapped[i] - code.target[i]) / sinceLast : 0f;
                code.speed[i] = Motion.lerp(code.speed[i], measured, SPEED_WEIGHT);
            }
            code.capturedAt = shape.capturedAt;
            System.arraycopy(mMapped, 0, code.target, 0, 8);
            code.barcode = sighting.barcode;
            if (sighting.pixels != null) {
                code.pixels = sighting.pixels;
            }
            code.aspect = sighting.aspect;
            code.seenAt = now;
            code.seen = true;
            float x = centreX(mMapped);
            float y = centreY(mMapped);
            float size = Math.max(BarcodeGeometry.width(mMapped),
                    BarcodeGeometry.height(mMapped));
            if (Math.hypot(x - code.anchorX, y - code.anchorY) > STILL * size) {
                code.anchorX = x;
                code.anchorY = y;
                code.stillSince = now;
            }
            code.stillSeenAt = now;
        }
        for (Code code : mCodes) {
            if (!code.seen && code.lostAt < 0 && now - code.seenAt > LOST_MILLIS) {
                code.lostAt = now;
            }
        }
        update(now);
        if (mState != CHOSEN || Motion.elapsed(now, mChosenAt, mScale) < REVEAL_MILLIS) {
            invalidate();
        }
    }

    /**
     * A tap on the preview. A tap on a code chooses it; with one lifted, a tap anywhere but on it
     * puts it back.
     *
     * @return whether the tap was the highlight's, so the preview should not focus there
     */
    boolean onTap(float x, float y) {
        if (!mHighlighting) {
            return false;
        }
        long now = now();
        mScale = Motion.durationScale(getContext());
        update(now);
        if (mState == CHOSEN) {
            int action = actionAt(now, x, y);
            if (action >= 0) {
                // A disabled action takes the tap too, rather than letting it put the code back.
                if (mActions.get(action).item.isEnabled()) {
                    press(action, x, y, now);
                }
                return true;
            }
            chosenCorners(now, mCorners);
            if (BarcodeGeometry.distanceOutside(mCorners, x, y) > 0f) {
                dismiss();
            }
            return true;
        }
        if (mState == RETURNING) {
            return false;
        }
        Code nearest = null;
        float best = TAP_SLOP_DP * mDensity;
        for (Code code : mCodes) {
            if (code.lostAt >= 0) {
                continue;
            }
            float distance = BarcodeGeometry.distanceOutside(code.shown, x, y);
            if (distance <= best) {
                best = distance;
                nearest = code;
            }
        }
        if (nearest == null) {
            return false;
        }
        choose(nearest, now, x, y);
        return true;
    }

    /** Puts a lifted code back where it sits in the scene. Does nothing if none is lifted. */
    void dismiss() {
        if (mState != CHOSEN) {
            return;
        }
        long now = now();
        mScale = Motion.durationScale(getContext());
        float t = Motion.elapsed(now, mChosenAt, mScale);
        mReturnFrom = mCard == null ? 0f : Motion.spring(Math.min(1f, t / MORPH_MILLIS));
        mScrimFrom = Motion.easeOut(t / SCRIM_MILLIS);
        // Put back before it landed, it never ticks.
        mMain.removeCallbacks(mTick);
        mState = RETURNING;
        mDismissedAt = now;
        startFlow(now);
        invalidate();
        Code chosen = mChosen;
        if (chosen != null && chosen.barcode != null && mHost != null) {
            mHost.onBarcodeDismissed(chosen.barcode);
        }
    }

    /** Where the highlight is between finding codes and holding one up. */
    @VisibleForTesting
    @State
    int getState() {
        return mState;
    }

    /** The codes being highlighted. */
    @VisibleForTesting
    @NonNull
    List<Code> getCodes() {
        return Collections.unmodifiableList(mCodes);
    }

    /** The chosen code, or null. */
    @VisibleForTesting
    @Nullable
    Code getChosen() {
        return mChosen;
    }

    /** The actions offered beside the chosen code. */
    @VisibleForTesting
    @NonNull
    List<Action> getActions() {
        return Collections.unmodifiableList(mActions);
    }

    /**
     * Lays the actions out for now, and says where each action's button is, x then y; how far
     * each has grown out of the code; and which side of the code they are on.
     */
    @VisibleForTesting
    @BarcodeActionLayout.Side
    int actionsAt(long now, @NonNull float[] centres, @NonNull float[] growth) {
        layoutActions(now);
        System.arraycopy(mActionAt, 0, centres, 0, mActions.size() * 2);
        System.arraycopy(mActionGrowth, 0, growth, 0, mActions.size());
        return mActionSide;
    }

    /** Where actions may go: the view, less the system's bars over it and a margin. */
    @VisibleForTesting
    @NonNull
    RectF getSafeArea() {
        return mSafe;
    }

    /** Reads the actions out to accessibility services. */
    @VisibleForTesting
    @NonNull
    ExploreByTouchHelper getAccessibility() {
        return mAccessibility;
    }

    /** Where the chosen code's corners are drawn now, in the view; nothing if none is chosen. */
    @VisibleForTesting
    void chosenCorners(long now, @NonNull float[] out) {
        Code chosen = mChosen;
        if (chosen == null) {
            return;
        }
        float lift;
        float[] scene;
        if (mState == CHOSEN) {
            lift = mCard == null ? 0f
                    : Motion.spring(Math.min(1f, Motion.elapsed(now, mChosenAt, mScale)
                            / MORPH_MILLIS));
            scene = mFound;
        } else {
            lift = mReturnFrom * (1f - Motion.spring(Math.min(1f,
                    Motion.elapsed(now, mDismissedAt, mScale) / MORPH_MILLIS)));
            scene = chosen.lostAt < 0 ? chosen.target : mFound;
        }
        cardSize(mCardAspect, mCardSize);
        BarcodeGeometry.lift(scene, lift, getWidth() / 2f, getHeight() / 2f, mCardSize[0],
                mCardSize[1], out);
    }

    /** The lifted code's size for a code of this shape, across then down. */
    @VisibleForTesting
    void cardSize(float aspect, @NonNull float[] out) {
        float longer = CARD_SIZE * Math.min(getWidth(), getHeight());
        if (aspect >= 1f) {
            out[0] = longer;
            out[1] = longer / aspect;
        } else {
            out[0] = longer * aspect;
            out[1] = longer;
        }
    }

    @Override
    protected void onAttachedToWindow() {
        super.onAttachedToWindow();
        mLine.attach(this);
    }

    @Override
    protected void onDetachedFromWindow() {
        mMain.removeCallbacks(mTick);
        super.onDetachedFromWindow();
    }

    @Override
    protected void onSizeChanged(int width, int height, int oldWidth, int oldHeight) {
        super.onSizeChanged(width, height, oldWidth, oldHeight);
        updateSafeArea();
    }

    @Override
    protected boolean dispatchHoverEvent(@NonNull MotionEvent event) {
        return mAccessibility.dispatchHoverEvent(event) || super.dispatchHoverEvent(event);
    }

    @Override
    protected void onDraw(@NonNull Canvas canvas) {
        super.onDraw(canvas);
        long now = now();
        update(now);
        float sinceLast = mLastDrawAt == 0 ? ENDED : Motion.elapsed(now, mLastDrawAt, mScale);
        mLastDrawAt = now;
        if (mCodes.isEmpty() && mChosen == null) {
            return;
        }
        mLine.beginFrame();
        mBounds.set(0, 0, getWidth(), getHeight());
        float follow = sinceLast >= ENDED ? 1f : 1f - (float) Math.exp(-sinceLast / FOLLOW_MILLIS);
        float flow = flow(now);
        boolean animating = isFlowing(now);
        float scrim = scrimOpacity(now);
        animating |= mState != TRACKING && scrim > 0.004f && scrim < 0.996f;

        if (scrim > 0.004f) {
            if (mCard != null) {
                mScrim.draw(canvas, mBounds, scrim);
            } else {
                // Nothing to lift, so the code stays in the scene with the scrim round it.
                chosenCorners(now, mCorners);
                mScrim.drawAround(canvas, mBounds, mCorners, 4, scrim);
            }
        }

        // Every other code's brackets, fading as the scrim comes over them.
        float[] points = mLine.points();
        int count = 0;
        int runs = 0;
        float landing = 0f;
        for (Code code : mCodes) {
            animating |= follow(code, follow, now, mMapped);
            if (code == mChosen) {
                continue;
            }
            float t = Motion.elapsed(now, code.foundAt, mScale);
            float letGo = code.lostAt < 0 ? 0f
                    : Math.min(1f, Motion.elapsed(now, code.lostAt, mScale) / CLEAR_MILLIS);
            float opacity = (1f - letGo * letGo * letGo) * (1f - scrim);
            animating |= t < MORPH_MILLIS || code.lostAt >= 0;
            if (opacity <= 0.004f) {
                continue;
            }
            float pull = Motion.pull(t, letGo);
            float size = Math.max(1f, Math.max(BarcodeGeometry.width(code.shown),
                    BarcodeGeometry.height(code.shown)));
            float seed = Math.min(1f, SEED_DP * mDensity / size);
            grow(code.shown, Motion.lerp(seed, 1f, pull), mCorners);
            float heat = code.lostAt < 0 ? Motion.bloom(t) : 0f;
            landing = Math.max(landing, heat);
            int added = BarcodeGeometry.brackets(mCorners, ARM, MIN_ARM_DP * mDensity,
                    MAX_ARM_DP * mDensity, 1f, BEND_DP * mDensity, points, count);
            shade(canvas, count, opacity);
            look(count, added, opacity, heat, flow);
            for (int corner = 0; corner < 4; corner++) {
                mRunEnds[runs++] = count + (corner + 1) * BarcodeGeometry.BRACKET_POINTS;
            }
            count += added;
        }
        if (runs > 0) {
            mLine.drawRuns(canvas, mRunEnds, runs, EDGE_DP * mDensity, EDGE_GLOW_DP * mDensity,
                    EDGE_GLOW_ALPHA * (1f + LANDING_GLOW * landing));
        }

        if (mChosen != null) {
            animating |= drawChosen(canvas, now, flow);
            animating |= drawActions(canvas, now, flow);
        }
        if (animating) {
            ViewCompat.postInvalidateOnAnimation(this);
        }
    }

    /**
     * Draws the chosen code: its pixels on their way up or floating, the light through them,
     * and its brackets growing into the edge round them.
     *
     * @return whether it is still moving
     */
    private boolean drawChosen(@NonNull Canvas canvas, long now, float flow) {
        Code chosen = mChosen;
        boolean returning = mState == RETURNING;
        float t = Motion.elapsed(now, returning ? mDismissedAt : mChosenAt, mScale);
        float span = Math.min(1f, t / MORPH_MILLIS);
        chosenCorners(now, mCorners);
        float lift = returning
                ? mReturnFrom * (1f - Motion.spring(span))
                : mCard == null ? 0f : Motion.spring(span);
        float settled = Math.max(0f, Math.min(1f, lift));
        float cardOpacity = returning
                ? 1f - Motion.smoothstep(CARD_FADE_OUT, 1f, span)
                : Motion.smoothstep(0f, CARD_FADE_IN, span);
        boolean moving = returning ? t < MORPH_MILLIS
                : t < Math.max(MORPH_MILLIS, Math.max(REVEAL_MILLIS, RIPPLE_MILLIS));

        if (mCard != null && mCardShader != null && cardOpacity > 0.004f) {
            BarcodeGeometry.roundedQuad(mCardPath, mCorners, CARD_RADIUS_DP * mDensity * settled);
            float w = mCard.getWidth();
            float h = mCard.getHeight();
            mCardSource[0] = 0f;
            mCardSource[1] = 0f;
            mCardSource[2] = w;
            mCardSource[3] = 0f;
            mCardSource[4] = w;
            mCardSource[5] = h;
            mCardSource[6] = 0f;
            mCardSource[7] = h;
            mCardMatrix.setPolyToPoly(mCardSource, 0, mCorners, 0, 4);
            mCardShader.setLocalMatrix(mCardMatrix);
            mCardPaint.setAlpha(Math.round(255 * cardOpacity));
            canvas.drawPath(mCardPath, mCardPaint);

            if (!returning) {
                mCardPath.computeBounds(mCardBounds, false);
                if (mTapU >= 0f && t < RIPPLE_MILLIS) {
                    // Light spreads through the code from where the tap chose it.
                    BarcodeGeometry.squareToQuad(mCorners, mSquare);
                    BarcodeGeometry.map(mSquare, mTapU, mTapV, mTapAt, 0);
                    float reach = (float) Math.hypot(mCardBounds.width(), mCardBounds.height());
                    float u = t / RIPPLE_MILLIS;
                    mWash.drawRing(canvas, mCardPath, mTapAt[0], mTapAt[1],
                            Motion.easeOut(u) * reach, 1f - u);
                } else if (mTapU < 0f) {
                    // Chosen by itself, a sweep of light crosses it once.
                    mWash.drawSweep(canvas, mCardPath, mCardBounds,
                            (t - SWEEP_DELAY_MILLIS) / SWEEP_MILLIS, SWEEP_BAND_DP * mDensity,
                            1f);
                }
            }
        }

        float opacity = returning && chosen != null && chosen.lostAt >= 0 ? cardOpacity : 1f;
        if (opacity > 0.004f) {
            float heat = returning ? 0f : Motion.bloom(t);
            int added = BarcodeGeometry.brackets(mCorners, Motion.lerp(ARM, 0.5f, settled),
                    MIN_ARM_DP * mDensity, MAX_ARM_DP * mDensity, 1f - settled,
                    Motion.lerp(BEND_DP, CARD_RADIUS_DP, settled) * mDensity, mLine.points(), 0);
            // Up on the card, the scrim behind it does the shade's work.
            shade(canvas, 0, opacity * (1f - settled));
            look(0, added, opacity, heat, flow);
            for (int corner = 0; corner < 4; corner++) {
                mRunEnds[corner] = (corner + 1) * BarcodeGeometry.BRACKET_POINTS;
            }
            mLine.drawRuns(canvas, mRunEnds, 4, EDGE_DP * mDensity, EDGE_GLOW_DP * mDensity,
                    EDGE_GLOW_ALPHA * (1f + LANDING_GLOW * heat));
        }
        return moving;
    }

    /**
     * Darkens softly under a code's brackets, laid out from point {@code from}: light added to
     * white paper would not show.
     */
    private void shade(@NonNull Canvas canvas, int from, float opacity) {
        if (opacity <= 0.004f) {
            return;
        }
        float[] points = mLine.points();
        mShadePath.rewind();
        for (int corner = 0; corner < 4; corner++) {
            int start = from + corner * BarcodeGeometry.BRACKET_POINTS;
            mShadePath.moveTo(points[start * 2], points[start * 2 + 1]);
            for (int i = start + 1; i < start + BarcodeGeometry.BRACKET_POINTS; i++) {
                mShadePath.lineTo(points[i * 2], points[i * 2 + 1]);
            }
        }
        mShadePaint.setStrokeWidth(SHADE_EDGE_DP * mDensity);
        mShadePaint.setAlpha(Math.round(255 * SHADE_ALPHA * 0.4f * opacity));
        canvas.drawPath(mShadePath, mShadePaint);
        mShadePaint.setStrokeWidth(SHADE_DP * mDensity);
        mShadePaint.setAlpha(Math.round(255 * SHADE_ALPHA * opacity));
        canvas.drawPath(mShadePath, mShadePaint);
    }

    /** Moves on: lets go of codes that have gone, and chooses a code that has held still. */
    private void update(long now) {
        for (Iterator<Code> it = mCodes.iterator(); it.hasNext(); ) {
            Code code = it.next();
            if (code != mChosen && code.lostAt >= 0
                    && Motion.elapsed(now, code.lostAt, mScale) >= CLEAR_MILLIS) {
                it.remove();
            }
        }
        if (mState == RETURNING && Motion.elapsed(now, mDismissedAt, mScale) >= MORPH_MILLIS) {
            Code code = mChosen;
            mChosen = null;
            mState = TRACKING;
            mCard = null;
            mCardShader = null;
            mCardPaint.setShader(null);
            if (code != null) {
                code.dismissed = true;
                if (code.lostAt >= 0) {
                    mCodes.remove(code);
                }
            }
            clearActions();
            setCutting(true);
        }
        if (mState != TRACKING) {
            return;
        }
        Code only = null;
        int live = 0;
        for (Code code : mCodes) {
            if (code.lostAt < 0) {
                live++;
                only = code;
            }
        }
        long hold = Math.round(HOLD_MILLIS * (mScale > 0f ? mScale : 1f));
        if (live == 1 && !only.dismissed
                && Motion.elapsed(now, only.foundAt, mScale) >= ARRIVAL * MORPH_MILLIS
                && only.stillSeenAt - only.stillSince >= hold) {
            choose(only, now, Float.NaN, Float.NaN);
        }
    }

    /** Chooses a code: it ticks as it lands, lifts, and the app hears of it. */
    private void choose(@NonNull Code code, long now, float tapX, float tapY) {
        mState = CHOSEN;
        mChosen = code;
        mChosenAt = now;
        code.dismissed = false;
        // From where it is drawn, which is where the preview shows it.
        System.arraycopy(code.shown, 0, mFound, 0, 8);
        mCard = code.pixels;
        mCardAspect = code.aspect;
        mCardShader = mCard == null ? null
                : new BitmapShader(mCard, Shader.TileMode.CLAMP, Shader.TileMode.CLAMP);
        mCardPaint.setShader(mCardShader);
        mTapU = -1f;
        if (!Float.isNaN(tapX)) {
            // Where on the code the tap landed, so its light spreads from there as it lifts.
            Matrix toSquare = new Matrix();
            if (toSquare.setPolyToPoly(code.shown, 0, UNIT_SQUARE, 0, 4)) {
                mTapAt[0] = tapX;
                mTapAt[1] = tapY;
                toSquare.mapPoints(mTapAt);
                mTapU = Math.max(0f, Math.min(1f, mTapAt[0]));
                mTapV = Math.max(0f, Math.min(1f, mTapAt[1]));
            }
        }
        mTicked = false;
        mMain.removeCallbacks(mTick);
        if (mScale <= 0f) {
            tick();
        } else {
            mMain.postDelayed(mTick, Math.round(ARRIVAL * MORPH_MILLIS * mScale));
        }
        setCutting(false);
        startFlow(now);
        invalidate();
        if (mHost != null && code.barcode != null) {
            mHost.onBarcodeChosen(code.barcode);
            createActions(code.barcode);
        }
    }

    /** Asks the app for the actions to offer beside the chosen code, and readies them. */
    private void createActions(@NonNull Barcode barcode) {
        clearActions();
        if (mHost == null) {
            return;
        }
        // The platform's own menu, so an app fills it as it fills any other: in code, or from a
        // menu resource through a MenuInflater, with each item's icon, title and intent.
        Menu menu = new PopupMenu(getContext(), this).getMenu();
        mHost.onCreateBarcodeActions(barcode, menu);
        updateSafeArea();
        int room = Math.min(MAX_ACTIONS, BarcodeActionLayout.fit(mSafe.width(),
                ACTION_SIZE_DP * mDensity, ACTION_GAP_DP * mDensity));
        for (int i = 0; i < menu.size() && mActions.size() < room; i++) {
            MenuItem item = menu.getItem(i);
            Drawable icon = item.getIcon();
            if (!item.isVisible() || icon == null) {
                // The library draws no text, so an item without an icon has nothing to show.
                continue;
            }
            icon = DrawableCompat.wrap(icon.mutate());
            ColorStateList tint = Build.VERSION.SDK_INT >= 26 ? item.getIconTintList() : null;
            // White on the button's dark pool unless the item names its own tint.
            DrawableCompat.setTintList(icon,
                    tint != null ? tint : ColorStateList.valueOf(Color.WHITE));
            icon.setState(item.isEnabled() ? ENABLED_STATE : DISABLED_STATE);
            mActions.add(new Action(item, icon));
        }
        mLine.ensureCapacity(MAX_ACTIONS * (RING_POINTS + 1));
        mAccessibility.invalidateRoot();
    }

    /** Lets go of the chosen code's actions. */
    private void clearActions() {
        if (mActions.isEmpty()) {
            return;
        }
        mActions.clear();
        mPressed = -1;
        mAccessibility.invalidateRoot();
    }

    /**
     * Where actions may go: the view, less the system's bars and cutouts where they lie over it,
     * and a margin inside that.
     */
    private void updateSafeArea() {
        mSafe.set(0, 0, getWidth(), getHeight());
        WindowInsetsCompat insets = ViewCompat.getRootWindowInsets(this);
        View root = getRootView();
        if (insets != null && root != null) {
            Insets bars = insets.getInsets(WindowInsetsCompat.Type.systemBars()
                    | WindowInsetsCompat.Type.displayCutout());
            getLocationInWindow(mInWindow);
            mSafe.left = Math.max(mSafe.left, bars.left - mInWindow[0]);
            mSafe.top = Math.max(mSafe.top, bars.top - mInWindow[1]);
            mSafe.right = Math.min(mSafe.right, root.getWidth() - bars.right - mInWindow[0]);
            mSafe.bottom = Math.min(mSafe.bottom, root.getHeight() - bars.bottom - mInWindow[1]);
        }
        float inset = ACTION_INSET_DP * mDensity;
        mSafe.inset(inset, inset);
    }

    /**
     * Lays the actions out for now: each grows out of the code's edge nearest where it goes, one
     * after another as the code lands, and goes back into it as the code is put back.
     *
     * @return whether any is still moving
     */
    private boolean layoutActions(long now) {
        int count = mActions.size();
        if (count == 0 || mChosen == null) {
            return false;
        }
        chosenCorners(now, mCorners);
        quadBounds(mCorners, mCodeBounds);
        mActionSide = BarcodeActionLayout.place(mCodeBounds, mSafe, count,
                ACTION_SIZE_DP * mDensity, ACTION_GAP_DP * mDensity, ACTION_MARGIN_DP * mDensity,
                ViewCompat.getLayoutDirection(this) == ViewCompat.LAYOUT_DIRECTION_RTL,
                mActionTargets);
        float since = Motion.elapsed(now, mChosenAt, mScale) - ARRIVAL * MORPH_MILLIS;
        float letGo = mState == RETURNING
                ? Math.min(1f, Motion.elapsed(now, mDismissedAt, mScale) / CLEAR_MILLIS) : 0f;
        boolean moving = mState == RETURNING && letGo < 1f;
        for (int i = 0; i < count; i++) {
            float t = since - i * ACTION_STAGGER_MILLIS;
            float growth = t <= 0f ? 0f : Motion.pull(t, letGo);
            float opacity = Motion.smoothstep(0f, CARD_FADE_IN * MORPH_MILLIS, t)
                    * (1f - letGo * letGo * letGo);
            moving |= t < MORPH_MILLIS;
            float x = mActionTargets[i * 2];
            float y = mActionTargets[i * 2 + 1];
            float fromX = Math.max(mCodeBounds.left, Math.min(mCodeBounds.right, x));
            float fromY = Math.max(mCodeBounds.top, Math.min(mCodeBounds.bottom, y));
            mActionAt[i * 2] = Motion.lerp(fromX, x, growth);
            mActionAt[i * 2 + 1] = Motion.lerp(fromY, y, growth);
            mActionGrowth[i] = growth;
            mActionOpacity[i] = opacity;
        }
        return moving;
    }

    /** The action whose button a tap lands on, if it is out far enough to take it; else -1. */
    private int actionAt(long now, float x, float y) {
        layoutActions(now);
        float reach = ACTION_TOUCH_DP * mDensity;
        float radius = ACTION_SIZE_DP * mDensity / 2f;
        for (int i = 0; i < mActions.size(); i++) {
            if (mActionGrowth[i] < PRESSABLE || mActionOpacity[i] < PRESSABLE) {
                continue;
            }
            float within = Math.max(reach, radius * mActionGrowth[i]);
            if (Math.hypot(x - mActionAt[i * 2], y - mActionAt[i * 2 + 1]) <= within) {
                return i;
            }
        }
        return -1;
    }

    /** Presses an action: light spreads through it from the tap, and the app hears of it. */
    private void press(int action, float x, float y, long now) {
        Code chosen = mChosen;
        if (chosen == null || chosen.barcode == null || action >= mActions.size()) {
            return;
        }
        mPressed = action;
        mPressedAt = now;
        mPressedX = x;
        mPressedY = y;
        startFlow(now);
        invalidate();
        playSoundEffect(SoundEffectConstants.CLICK);
        mAccessibility.sendEventForVirtualView(action, AccessibilityEvent.TYPE_VIEW_CLICKED);
        if (mHost != null) {
            mHost.onBarcodeActionClicked(chosen.barcode, mActions.get(action).item);
        }
    }

    /**
     * Draws the chosen code's actions: each a pool of the scrim's dark, its icon, and a ring of
     * the code's light round it, flaring as it lands and when it is pressed.
     *
     * @return whether any is still moving
     */
    private boolean drawActions(@NonNull Canvas canvas, long now, float flow) {
        boolean moving = layoutActions(now);
        int count = mActions.size();
        if (count == 0) {
            return false;
        }
        float radius = ACTION_SIZE_DP * mDensity / 2f;
        float iconRadius = ACTION_ICON_DP * mDensity / 2f;
        float cycle = LightLine.COLOR_CYCLE_DP * mDensity;
        float pitch = (ACTION_SIZE_DP + ACTION_GAP_DP) * mDensity;
        float since = Motion.elapsed(now, mChosenAt, mScale) - ARRIVAL * MORPH_MILLIS;
        float pressedFor = mPressed >= 0 ? Motion.elapsed(now, mPressedAt, mScale) : ENDED;
        float[] points = mLine.points();
        float[] widths = mLine.widths();
        float[] alphas = mLine.alphas();
        float[] heats = mLine.heats();
        float[] phases = mLine.phases();
        int at = 0;
        int runs = 0;
        float landing = 0f;
        for (int i = 0; i < count; i++) {
            float opacity = mActionOpacity[i];
            if (opacity <= 0.004f) {
                continue;
            }
            Action action = mActions.get(i);
            float enabled = action.item.isEnabled() ? 1f : DISABLED_ALPHA;
            float growth = Math.max(0f, mActionGrowth[i]);
            float x = mActionAt[i * 2];
            float y = mActionAt[i * 2 + 1];
            float r = radius * growth;
            mActionPaint.setAlpha(Math.round(255 * mScrim.dim() * opacity));
            canvas.drawCircle(x, y, r, mActionPaint);
            int half = Math.round(iconRadius * growth);
            int cx = Math.round(x);
            int cy = Math.round(y);
            action.icon.setBounds(cx - half, cy - half, cx + half, cy + half);
            action.icon.setAlpha(Math.round(255 * opacity * enabled));
            action.icon.draw(canvas);
            float heat = Motion.bloom(since - i * ACTION_STAGGER_MILLIS);
            if (i == mPressed && pressedFor < RIPPLE_MILLIS) {
                // Light spreads through it from the tap, and its ring flares as it does.
                float u = pressedFor / RIPPLE_MILLIS;
                mActionPath.rewind();
                mActionPath.addCircle(x, y, r, Path.Direction.CW);
                mWash.drawRing(canvas, mActionPath, mPressedX, mPressedY,
                        Motion.easeOut(u) * 2f * radius, 1f - u);
                heat = Math.max(heat, 1f - u);
                moving = true;
            }
            landing = Math.max(landing, heat);
            for (int k = 0; k <= RING_POINTS; k++) {
                double angle = 2 * Math.PI * k / RING_POINTS - Math.PI / 2;
                points[at * 2] = x + r * (float) Math.cos(angle);
                points[at * 2 + 1] = y + r * (float) Math.sin(angle);
                widths[at] = 1f;
                alphas[at] = opacity * enabled;
                heats[at] = heat;
                // Colours run on from one button to the next, as they do round a code.
                phases[at] = (i * pitch + r * (float) (angle + Math.PI / 2)) / cycle + flow;
                at++;
            }
            mRunEnds[runs++] = at;
        }
        if (runs > 0) {
            mLine.drawRuns(canvas, mRunEnds, runs, EDGE_DP * mDensity, EDGE_GLOW_DP * mDensity,
                    EDGE_GLOW_ALPHA * (1f + LANDING_GLOW * landing));
        }
        return moving;
    }

    /** Ticks once, as a lifted code lands. */
    private void tick() {
        if (mState == CHOSEN && !mTicked) {
            mTicked = true;
            Haptics.found(this);
        }
    }

    /** The code found in an earlier frame that this one is, if any: the same value, nearest. */
    @Nullable
    private Code match(@NonNull String key, @NonNull float[] corners) {
        Code nearest = null;
        double best = Double.MAX_VALUE;
        float x = centreX(corners);
        float y = centreY(corners);
        for (Code code : mCodes) {
            if (code.seen || !code.key.equals(key)) {
                continue;
            }
            double distance = Math.hypot(centreX(code.target) - x, centreY(code.target) - y);
            if (distance < best) {
                best = distance;
                nearest = code;
            }
        }
        return nearest;
    }

    /** How many codes are found and not letting go. */
    private int liveCodes() {
        int live = 0;
        for (Code code : mCodes) {
            if (code.lostAt < 0) {
                live++;
            }
        }
        return live;
    }

    /**
     * Eases a code's drawn corners towards where it should be by now: where it was last seen,
     * moved on at its speed since that frame was taken.
     *
     * @param ahead room for the corners it should be at; reused
     * @return whether they still move
     */
    private static boolean follow(@NonNull Code code, float amount, long now,
            @NonNull float[] ahead) {
        predict(code, now, ahead);
        boolean moving = false;
        for (int i = 0; i < 8; i++) {
            float gap = ahead[i] - code.shown[i];
            if (Math.abs(gap) > 0.5f) {
                moving = true;
            }
            code.shown[i] += gap * amount;
        }
        return moving;
    }

    /** Where a code's corners should be by now, from its last frame and its speed. */
    @VisibleForTesting
    static void predict(@NonNull Code code, long now, @NonNull float[] out) {
        long lead = Math.max(0, Math.min(MAX_LEAD_MILLIS, now - code.capturedAt));
        for (int i = 0; i < 8; i++) {
            out[i] = code.target[i] + code.speed[i] * lead;
        }
    }

    /** A code's corners drawn in towards its middle, by {@code scale} of its size. */
    private static void grow(@NonNull float[] quad, float scale, @NonNull float[] out) {
        float x = centreX(quad);
        float y = centreY(quad);
        for (int i = 0; i < 4; i++) {
            out[i * 2] = x + (quad[i * 2] - x) * scale;
            out[i * 2 + 1] = y + (quad[i * 2 + 1] - y) * scale;
        }
    }

    /**
     * Gives a code's bracket points their look: settled edges, coloured by where they are round
     * the code, so colours run on from one bracket to the next.
     */
    private void look(int from, int count, float opacity, float heat, float flow) {
        float[] points = mLine.points();
        float[] widths = mLine.widths();
        float[] alphas = mLine.alphas();
        float[] heats = mLine.heats();
        float[] phases = mLine.phases();
        float cycle = LightLine.COLOR_CYCLE_DP * mDensity;
        float along = 0f;
        for (int i = from; i < from + count; i++) {
            if (i > from) {
                along += (float) Math.hypot(points[i * 2] - points[i * 2 - 2],
                        points[i * 2 + 1] - points[i * 2 - 1]);
            }
            widths[i] = 1f;
            alphas[i] = opacity;
            heats[i] = heat;
            phases[i] = along / cycle + flow;
        }
    }

    /** How dark the scrim is now, against its fullest. */
    private float scrimOpacity(long now) {
        if (mState == CHOSEN) {
            return Motion.easeOut(Motion.elapsed(now, mChosenAt, mScale) / SCRIM_MILLIS);
        }
        if (mState == RETURNING) {
            return mScrimFrom * (1f - Motion.easeOut(
                    Motion.elapsed(now, mDismissedAt, mScale) / SCRIM_MILLIS));
        }
        return 0f;
    }

    /** Starts the colours flowing again from where they are, as something changes. */
    private void startFlow(long now) {
        mFlowFrom = flow(now);
        mFlowStart = now;
    }

    /**
     * How far colours have flowed, in cycles: on at the live pace while a change lands, then
     * easing to a stop.
     */
    private float flow(long now) {
        if (mScale <= 0f) {
            return mFlowFrom;
        }
        float t = Motion.elapsed(now, mFlowStart, mScale);
        float live = ARRIVAL * MORPH_MILLIS;
        if (t <= live) {
            return mFlowFrom + FLOW_PER_SECOND * t / 1000f;
        }
        return Motion.settlingFlow(mFlowFrom + FLOW_PER_SECOND * live / 1000f, t - live);
    }

    /** Whether colours are still flowing. */
    private boolean isFlowing(long now) {
        return mScale > 0f && Motion.elapsed(now, mFlowStart, mScale)
                < ARRIVAL * MORPH_MILLIS + 5 * SETTLE_MILLIS;
    }

    /** Tells the feed whether codes' pixels are wanted. */
    private void setCutting(boolean cutting) {
        if (mFeed != null) {
            mFeed.setCutting(cutting);
        }
    }

    private static long now() {
        return AnimationUtils.currentAnimationTimeMillis();
    }

    /** A quad's bounds. */
    private static void quadBounds(@NonNull float[] quad, @NonNull RectF out) {
        out.set(Math.min(Math.min(quad[0], quad[2]), Math.min(quad[4], quad[6])),
                Math.min(Math.min(quad[1], quad[3]), Math.min(quad[5], quad[7])),
                Math.max(Math.max(quad[0], quad[2]), Math.max(quad[4], quad[6])),
                Math.max(Math.max(quad[1], quad[3]), Math.max(quad[5], quad[7])));
    }

    private static float centreX(@NonNull float[] quad) {
        return (quad[0] + quad[2] + quad[4] + quad[6]) / 4f;
    }

    private static float centreY(@NonNull float[] quad) {
        return (quad[1] + quad[3] + quad[5] + quad[7]) / 4f;
    }

    /** What a code says, to match it from frame to frame; its place in the frame if nothing. */
    @AnyThread
    @NonNull
    static String keyOf(@NonNull Barcode barcode, int index) {
        String value = barcode.getRawValue();
        return barcode.getFormat() + ":" + (value != null ? value : "#" + index);
    }

    /** Whether codes of this format are always square, as QR and Aztec codes are. */
    @AnyThread
    static boolean isSquare(@Barcode.Format int format) {
        return format == Barcode.Format.QR_CODE || format == Barcode.Format.AZTEC;
    }

    /** The {@code max} sightings with the largest codes, largest first. */
    @AnyThread
    @NonNull
    private static List<Sighting> largest(@NonNull List<Sighting> sightings, int max) {
        List<Sighting> sorted = new ArrayList<>(sightings);
        Collections.sort(sorted, (a, b) -> Float.compare(area(b.corners), area(a.corners)));
        return sorted.size() > max ? new ArrayList<>(sorted.subList(0, max)) : sorted;
    }

    /** How much of the frame a code covers. */
    @AnyThread
    private static float area(@NonNull float[] quad) {
        return BarcodeGeometry.width(quad) * BarcodeGeometry.height(quad);
    }

    /**
     * Each action as a button of its own, named by its item, that a screen reader can find by
     * touch and press.
     */
    private final class ActionAccessibility extends ExploreByTouchHelper {
        /** Where a button is, for its node; reused. */
        private final Rect mBounds = new Rect();

        ActionAccessibility() {
            super(BarcodeHighlight.this);
        }

        @Override
        protected int getVirtualViewAt(float x, float y) {
            if (mState != CHOSEN) {
                return INVALID_ID;
            }
            int action = actionAt(now(), x, y);
            return action >= 0 ? action : INVALID_ID;
        }

        @Override
        protected void getVisibleVirtualViews(@NonNull List<Integer> virtualViewIds) {
            if (mState != CHOSEN) {
                return;
            }
            for (int i = 0; i < mActions.size(); i++) {
                virtualViewIds.add(i);
            }
        }

        @Override
        protected void onPopulateNodeForVirtualView(int virtualViewId,
                @NonNull AccessibilityNodeInfoCompat node) {
            if (virtualViewId < 0 || virtualViewId >= mActions.size()) {
                // Gone since the service last looked; a node still needs somewhere to be.
                node.setContentDescription("");
                mBounds.set(0, 0, 1, 1);
                node.setBoundsInParent(mBounds);
                return;
            }
            MenuItem item = mActions.get(virtualViewId).item;
            CharSequence description = Build.VERSION.SDK_INT >= 26
                    ? item.getContentDescription() : null;
            node.setContentDescription(description != null ? description : item.getTitle());
            node.setClassName(Button.class.getName());
            node.setEnabled(item.isEnabled());
            if (item.isEnabled()) {
                node.addAction(AccessibilityNodeInfoCompat.ACTION_CLICK);
            }
            // Where it is once out, which is where a screen reader's user will find it.
            layoutActions(now());
            float radius = Math.max(ACTION_TOUCH_DP, ACTION_SIZE_DP / 2f) * mDensity;
            float x = mActionTargets[virtualViewId * 2];
            float y = mActionTargets[virtualViewId * 2 + 1];
            mBounds.set(Math.round(x - radius), Math.round(y - radius), Math.round(x + radius),
                    Math.round(y + radius));
            node.setBoundsInParent(mBounds);
        }

        @Override
        protected boolean onPerformActionForVirtualView(int virtualViewId, int action,
                @Nullable Bundle arguments) {
            if (action != AccessibilityNodeInfoCompat.ACTION_CLICK || mState != CHOSEN
                    || virtualViewId < 0 || virtualViewId >= mActions.size()
                    || !mActions.get(virtualViewId).item.isEnabled()) {
                return false;
            }
            long now = now();
            layoutActions(now);
            press(virtualViewId, mActionTargets[virtualViewId * 2],
                    mActionTargets[virtualViewId * 2 + 1], now);
            return true;
        }
    }
}
