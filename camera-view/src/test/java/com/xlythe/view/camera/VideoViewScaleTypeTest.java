package com.xlythe.view.camera;

import static com.xlythe.view.camera.ImageViewPlacement.VIEW_HEIGHT;
import static com.xlythe.view.camera.ImageViewPlacement.VIEW_WIDTH;
import static com.xlythe.view.camera.ImageViewPlacement.assertPlaced;
import static org.junit.Assert.assertEquals;

import android.graphics.Matrix;
import android.graphics.RectF;
import android.view.TextureView;
import android.widget.ImageView;

import com.xlythe.view.camera.shadow.ShadowAvailableTextureView;

import org.junit.After;
import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.RuntimeEnvironment;
import org.robolectric.annotation.Config;
import org.robolectric.shadows.ShadowLooper;
import org.robolectric.shadows.ShadowMediaMetadataRetriever;
import org.robolectric.shadows.util.DataSource;

import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;

/**
 * VideoView places a video where ImageView places a picture of the video's upright size, for
 * every scale type, in a portrait view.
 */
@RunWith(RobolectricTestRunner.class)
@Config(shadows = {ShadowAvailableTextureView.class})
public class VideoViewScaleTypeTest {
    /** The view under test. */
    private VideoView mVideoView;

    @Before
    public void setUp() throws IOException {
        File file = File.createTempFile("video", ".mp4");
        file.deleteOnExit();
        try (FileOutputStream out = new FileOutputStream(file)) {
            out.write(new byte[] {0, 0, 0, 1});
        }
        mVideoView = new VideoView(RuntimeEnvironment.getApplication());
        mVideoView.layout(0, 0, VIEW_WIDTH, VIEW_HEIGHT);
        // Something to show is what makes the view build its TextureView.
        mVideoView.setFile(file);
        ShadowLooper.idleMainLooper();
    }

    @After
    public void tearDown() {
        DataSource.reset();
        ShadowMediaMetadataRetriever.reset();
    }

    /** It fills the view, cropped evenly, until told otherwise, as it always has. */
    @Test
    public void fillsTheViewByDefault() {
        assertEquals(ImageView.ScaleType.CENTER_CROP, mVideoView.getScaleType());
    }

    /** Landscape and small videos, upright, land where ImageView puts the same size. */
    @Test
    public void eachScaleTypeIsImageViews() {
        for (ImageView.ScaleType type : ImageView.ScaleType.values()) {
            mVideoView.setScaleType(type);
            for (int[] size : new int[][] {{640, 480}, {64, 48}, {1001, 333}}) {
                mVideoView.transformPreview(size[0], size[1]);
                assertPlaced(type + " " + size[0] + "x" + size[1],
                        ImageViewPlacement.of(type, size[0], size[1], VIEW_WIDTH, VIEW_HEIGHT),
                        placed(), 1e-2f);
            }
        }
    }

    /** A video recorded sideways is placed by its size once turned upright. */
    @Test
    public void aSidewaysVideoIsPlacedUpright() {
        for (ImageView.ScaleType type : ImageView.ScaleType.values()) {
            mVideoView.setScaleType(type);
            mVideoView.transformPreview(640, 480, 90, false);
            assertPlaced(type + " turned", ImageViewPlacement.of(type, 480, 640, VIEW_WIDTH,
                    VIEW_HEIGHT), placed(), 1e-2f);
        }
    }

    /** Changing the scale type places a video already showing again. */
    @Test
    public void changingTheScaleTypePlacesTheVideoAgain() {
        mVideoView.transformPreview(640, 480);
        mVideoView.setScaleType(ImageView.ScaleType.FIT_END);
        assertPlaced("FIT_END", ImageViewPlacement.of(ImageView.ScaleType.FIT_END, 640, 480,
                VIEW_WIDTH, VIEW_HEIGHT), placed(), 1e-2f);
    }

    /** The deprecated switch between fitting and filling still does both. */
    @Test
    @SuppressWarnings("deprecation")
    public void fitsInsideStillFitsOrFills() {
        mVideoView.setFitsInside(true);
        assertEquals(ImageView.ScaleType.FIT_CENTER, mVideoView.getScaleType());
        mVideoView.setFitsInside(false);
        assertEquals(ImageView.ScaleType.CENTER_CROP, mVideoView.getScaleType());
    }

    /**
     * Where the video lands in the view: the TextureView stretches it over its bounds, then its
     * transform moves it.
     */
    private RectF placed() {
        for (int i = 0; i < mVideoView.getChildCount(); i++) {
            if (mVideoView.getChildAt(i) instanceof TextureView) {
                Matrix transform = ((TextureView) mVideoView.getChildAt(i))
                        .getTransform(new Matrix());
                RectF placed = new RectF(0, 0, VIEW_WIDTH, VIEW_HEIGHT);
                transform.mapRect(placed);
                return placed;
            }
        }
        throw new AssertionError("the view never created a TextureView");
    }
}
