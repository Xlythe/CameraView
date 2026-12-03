package com.xlythe.view.camera.edit;

import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Paint;
import android.graphics.PorterDuff;
import android.net.Uri;
import android.util.Log;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import androidx.annotation.OptIn;
import androidx.annotation.VisibleForTesting;
import androidx.annotation.WorkerThread;
import androidx.media3.common.VideoFrameProcessingException;
import androidx.media3.common.util.UnstableApi;
import androidx.media3.effect.CanvasOverlay;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * Draws {@link Overlay} items over each frame of an export, at the frame's moment: each item
 * shown for its own time range, animated from when it starts showing, and moved by its
 * keyframes.
 *
 * <p>The items' pictures are decoded on the export's own thread when the first frame is drawn,
 * timed by the frame rather than the platform's clock, as {@link OverlayContent} says. An item
 * whose picture cannot be decoded is left out and logged, as {@link OverlayView} removes it.</p>
 */
@OptIn(markerClass = UnstableApi.class)
final class VideoEditOverlay extends CanvasOverlay {
    /** The tag this logs under. */
    private static final String TAG = "VideoEditOverlay";

    /** The most pixels an animated sticker's frames may take together, as on screen. */
    private static final long MAX_ANIMATION_PIXELS = 24_000_000L;

    /** Reads the items' pictures. */
    @NonNull private final Context mContext;
    /** The items, bottom first. */
    @NonNull private final List<Overlay> mOverlays;
    /** The size of the canvas the items are placed on, stretched over each frame. */
    private final float mCanvasWidth;
    private final float mCanvasHeight;
    /** What each item's picture decoded to, by item, once the first frame is drawn. */
    @NonNull private final Map<String, OverlayContent> mContents = new HashMap<>();
    /** Draws each item's content, as opaque as the item. */
    @NonNull private final Paint mPaint = new Paint(Paint.ANTI_ALIAS_FLAG | Paint.FILTER_BITMAP_FLAG);
    /** True once the items' pictures have been decoded, or found not to decode. */
    private boolean mDecoded;
    /** Each frame's items again, with straight alpha, which is what media3 is handed. */
    @Nullable private Bitmap mStraight;
    /** The pixels on their way from the drawn frame to {@link #mStraight}. */
    @Nullable private int[] mPixels;

    VideoEditOverlay(@NonNull Context context, @NonNull List<Overlay> overlays, float canvasWidth,
            float canvasHeight) {
        // Drawn at the size of the frame it goes over, whatever that is after the other edits.
        super(/* useInputFrameSize= */ true);
        mContext = context.getApplicationContext();
        mOverlays = new ArrayList<>(overlays);
        mCanvasWidth = canvasWidth;
        mCanvasHeight = canvasHeight;
    }

    /**
     * The frame's items with straight alpha. A Canvas draws premultiplied colours, but media3's
     * overlay shader blends as straight alpha, multiplying by alpha a second time: an item at
     * half opacity came out a quarter strong and dark, and every soft edge darkened. The
     * uploaded texture is the bitmap's memory as it is, so the colours are divided back out.
     */
    @WorkerThread
    @NonNull
    @Override
    public Bitmap getBitmap(long presentationTimeUs) {
        return straightened(super.getBitmap(presentationTimeUs));
    }

    /** A premultiplied bitmap's pixels in a bitmap that keeps them unpremultiplied. */
    @VisibleForTesting
    @WorkerThread
    @NonNull
    Bitmap straightened(@NonNull Bitmap drawn) {
        int width = drawn.getWidth();
        int height = drawn.getHeight();
        Bitmap straight = mStraight;
        if (straight == null || straight.getWidth() != width || straight.getHeight() != height) {
            straight = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888);
            straight.setPremultiplied(false);
            mStraight = straight;
            mPixels = new int[width * height];
        }
        int[] pixels = mPixels;
        // getPixels always answers in unpremultiplied colour, and setPixels stores colour as
        // the bitmap keeps it, which for this one is unpremultiplied.
        drawn.getPixels(pixels, 0, width, 0, 0, width, height);
        straight.setPixels(pixels, 0, width, 0, 0, width, height);
        return straight;
    }

    @WorkerThread
    @Override
    public void onDraw(@NonNull Canvas canvas, long presentationTimeUs) {
        // The same bitmap is drawn into for every frame, so the last frame's items go first.
        canvas.drawColor(Color.TRANSPARENT, PorterDuff.Mode.CLEAR);
        if (!mDecoded) {
            decode(Math.max(canvas.getWidth(), canvas.getHeight()));
        }
        draw(canvas, presentationTimeUs);
    }

    /**
     * Draws the items shown at a moment of the output over a frame. The moment is the frame's
     * own, in microseconds, so each item stands where its keyframes put it at that frame rather
     * than at the millisecond before.
     */
    @VisibleForTesting
    @WorkerThread
    void draw(@NonNull Canvas canvas, long timeUs) {
        int saved = canvas.save();
        canvas.scale(canvas.getWidth() / mCanvasWidth, canvas.getHeight() / mCanvasHeight);
        for (Overlay overlay : mOverlays) {
            OverlayContent content = mContents.get(overlay.getId());
            if (content == null || !overlay.isShownAtMicros(timeUs)) {
                continue;
            }
            Overlay pose = overlay.atMicros(timeUs);
            int item = canvas.save();
            canvas.concat(pose.matrix());
            mPaint.setAlpha(Math.round(255 * pose.getOpacity()));
            // An animation's frames last whole milliseconds or more, so its clock needs no finer.
            content.draw(canvas, pose, (timeUs - overlay.getStartMillis() * 1000) / 1000, mPaint);
            canvas.restoreToCount(item);
        }
        canvas.restoreToCount(saved);
    }

    /** Decodes every item's picture, no larger on its longest side than the frame's. */
    @VisibleForTesting
    @WorkerThread
    void decode(int maxDimension) {
        for (Overlay overlay : mOverlays) {
            OverlayContent content = null;
            Uri uri = overlay.getUri();
            if (overlay.getKind() == Overlay.KIND_IMAGE && uri != null) {
                content = OverlayContent.decode(mContext, uri, overlay.getMimeType(),
                        Math.max(1, maxDimension), MAX_ANIMATION_PIXELS, /* timed= */ true);
            } else if (overlay.getText() != null) {
                content = OverlayContent.text(overlay);
            }
            if (content == null) {
                Log.w(TAG, "Unable to decode " + overlay.getUri() + "; it is left out");
                continue;
            }
            mContents.put(overlay.getId(), content);
        }
        mDecoded = true;
    }

    @Override
    public void release() throws VideoFrameProcessingException {
        super.release();
        if (mStraight != null) {
            mStraight.recycle();
            mStraight = null;
            mPixels = null;
        }
    }
}
