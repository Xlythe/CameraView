package com.xlythe.view.camera.edit;

import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Paint;
import android.graphics.PorterDuff;
import android.net.Uri;
import android.util.Log;

import androidx.annotation.NonNull;
import androidx.annotation.OptIn;
import androidx.annotation.VisibleForTesting;
import androidx.annotation.WorkerThread;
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

    VideoEditOverlay(@NonNull Context context, @NonNull List<Overlay> overlays, float canvasWidth,
            float canvasHeight) {
        // Drawn at the size of the frame it goes over, whatever that is after the other edits.
        super(/* useInputFrameSize= */ true);
        mContext = context.getApplicationContext();
        mOverlays = new ArrayList<>(overlays);
        mCanvasWidth = canvasWidth;
        mCanvasHeight = canvasHeight;
    }

    @WorkerThread
    @Override
    public void onDraw(@NonNull Canvas canvas, long presentationTimeUs) {
        // The same bitmap is drawn into for every frame, so the last frame's items go first.
        canvas.drawColor(Color.TRANSPARENT, PorterDuff.Mode.CLEAR);
        if (!mDecoded) {
            decode(Math.max(canvas.getWidth(), canvas.getHeight()));
        }
        draw(canvas, presentationTimeUs / 1000);
    }

    /** Draws the items shown at a moment of the output, in milliseconds, over a frame. */
    @VisibleForTesting
    @WorkerThread
    void draw(@NonNull Canvas canvas, long timeMillis) {
        int saved = canvas.save();
        canvas.scale(canvas.getWidth() / mCanvasWidth, canvas.getHeight() / mCanvasHeight);
        for (Overlay overlay : mOverlays) {
            OverlayContent content = mContents.get(overlay.getId());
            if (content == null || !overlay.isShownAt(timeMillis)) {
                continue;
            }
            Overlay pose = overlay.at(timeMillis);
            int item = canvas.save();
            canvas.concat(pose.matrix());
            mPaint.setAlpha(Math.round(255 * pose.getOpacity()));
            content.draw(canvas, pose, timeMillis - overlay.getStartMillis(), mPaint);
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
}
