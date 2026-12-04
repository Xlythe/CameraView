package com.xlythe.view.camera.viewer;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import android.graphics.Bitmap;
import android.graphics.Color;
import android.graphics.Rect;
import android.os.ParcelFileDescriptor;

import androidx.annotation.NonNull;

import com.xlythe.view.camera.FakeJxlCodec;
import com.xlythe.view.camera.MediaTestFiles;

import org.junit.After;
import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.annotation.GraphicsMode;

import java.io.File;
import java.io.FileInputStream;
import java.io.IOException;
import java.nio.file.Files;

/**
 * A DNG's tiled JPEG XL raw developed a region at a time, from the real Lightroom file: coarse
 * levels from the overview, finer ones from the raw's tiles under the region alone. The add-on is a
 * fake that develops each CFA tile in one colour by its place in the list, and the overview a
 * stand-in that counts what it is asked for. Native graphics, so the pixels are real.
 * {@link ImageSourcesTest} opens raws with real overviews.
 */
@RunWith(RobolectricTestRunner.class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
public class RawRegionSourceTest {
    /** Stands in for an overview: solid grey, counting what it is asked for. */
    private static final class Overview implements RegionSource {
        /** The raw's shown width. */
        private final int mWidth;

        /** The raw's shown height. */
        private final int mHeight;

        /** How many regions it has decoded. */
        int decodes;

        /** Whether it has been closed. */
        boolean closed;

        Overview(int width, int height) {
            mWidth = width;
            mHeight = height;
        }

        @Override
        public int getWidth() {
            return mWidth;
        }

        @Override
        public int getHeight() {
            return mHeight;
        }

        @Override
        public Bitmap decode(@NonNull Rect region, int sampleSize) {
            if (closed) {
                return null;
            }
            decodes++;
            Bitmap bitmap = Bitmap.createBitmap(Tiles.ceilDivide(region.width(), sampleSize),
                    Tiles.ceilDivide(region.height(), sampleSize), Bitmap.Config.ARGB_8888);
            bitmap.eraseColor(Color.GRAY);
            return bitmap;
        }

        @Override
        public void close() {
            closed = true;
        }
    }

    /** The overview's sample size: the raws' tiles at 1 and 2 develop from the raw. */
    private static final int OVERVIEW_SAMPLE_SIZE = 4;

    @Before
    public void setUp() {
        MediaTestFiles.useFakeJpegXl(true);
        FakeJxlCodec.cfaTileReads = new int[0];
        FakeJxlCodec.cfaDevelopments = 0;
        FakeJxlCodec.linearDevelopments = 0;
        FakeJxlCodec.failCfa = false;
    }

    @After
    public void tearDown() {
        MediaTestFiles.useFakeJpegXl(false);
        FakeJxlCodec.failCfa = false;
    }

    private static File file(byte[] bytes) throws IOException {
        File file = File.createTempFile("raw", ".dng");
        file.deleteOnExit();
        Files.write(file.toPath(), bytes);
        return file;
    }

    /** A source over a file's JPEG XL CFA raw, with the stand-in overview. */
    private static RawRegionSource cfaSource(byte[] bytes, Overview overview)
            throws IOException {
        File dng = file(bytes);
        ParcelFileDescriptor descriptor =
                ParcelFileDescriptor.open(dng, ParcelFileDescriptor.MODE_READ_ONLY);
        FileInputStream input = new FileInputStream(descriptor.getFileDescriptor());
        for (RawPreview.Found raw : RawPreview.candidates(input.getChannel(), true, true,
                true)) {
            if (raw.cfaRaw) {
                return new RawRegionSource(descriptor, input, raw,
                        null, null, CfaRaws.recipe(input.getChannel(), raw), overview,
                        OVERVIEW_SAMPLE_SIZE);
            }
        }
        throw new AssertionError("No JPEG XL CFA raw");
    }

    /** A source over a file's largest JPEG XL linear raw, with the stand-in overview. */
    private static RawRegionSource linearSource(byte[] bytes, Overview overview)
            throws IOException {
        File dng = file(bytes);
        ParcelFileDescriptor descriptor =
                ParcelFileDescriptor.open(dng, ParcelFileDescriptor.MODE_READ_ONLY);
        FileInputStream input = new FileInputStream(descriptor.getFileDescriptor());
        RawPreview.Found raw = RawPreview.find(input.getChannel(), true, true, false);
        assertNotNull(raw);
        assertTrue(raw.linearRaw);
        return new RawRegionSource(descriptor, input, raw,
                LinearRaws.recipe(input.getChannel(), raw), null, null, overview,
                OVERVIEW_SAMPLE_SIZE);
    }

    @Test
    public void itAnswersInTheRawsShownPixels() throws IOException {
        Overview overview = new Overview(488, 488);
        RawRegionSource source = cfaSource(JxlDngFiles.cfa(), overview);
        try {
            assertEquals(488, source.getWidth());
            assertEquals(488, source.getHeight());
            assertEquals(OVERVIEW_SAMPLE_SIZE, source.getOverviewSampleSize());
        } finally {
            source.close();
        }
        assertTrue(overview.closed);
    }

    @Test
    public void coarseLevelsComeFromTheOverview() throws IOException {
        Overview overview = new Overview(488, 488);
        RawRegionSource source = cfaSource(JxlDngFiles.cfa(), overview);
        try {
            Bitmap whole = source.decode(new Rect(0, 0, 488, 488), 4);
            assertNotNull(whole);
            assertEquals(122, whole.getWidth());
            assertEquals(Color.GRAY, whole.getPixel(60, 60));
            assertNotNull(source.decode(new Rect(0, 0, 488, 488), 8));
            assertEquals(2, overview.decodes);
            assertEquals(0, FakeJxlCodec.cfaDevelopments);
        } finally {
            source.close();
        }
    }

    @Test
    public void aFinerRegionDevelopsOnlyTheTilesUnderIt() throws IOException {
        Overview overview = new Overview(488, 488);
        RawRegionSource source = cfaSource(JxlDngFiles.cfa(), overview);
        try {
            // The crop starts 12 in, so the top left 200x200 is image rows and columns 12 to
            // 212, with two either side, all in the first tile.
            Bitmap corner = source.decode(new Rect(0, 0, 200, 200), 1);
            assertNotNull(corner);
            assertEquals(200, corner.getWidth());
            assertArrayEquals(new int[] {1, 0, 0, 0}, FakeJxlCodec.cfaTileReads);
            assertEquals(Color.RED, corner.getPixel(199, 199));
            // To the right of 250, image column 262 less two: the second tile alone.
            Bitmap right = source.decode(new Rect(250, 0, 488, 200), 1);
            assertNotNull(right);
            assertEquals(238, right.getWidth());
            assertArrayEquals(new int[] {0, 1, 0, 0}, FakeJxlCodec.cfaTileReads);
            assertEquals(Color.GREEN, right.getPixel(0, 0));
            // Across the tiles' meeting at 244, 244: all four, meeting where they do in the
            // whole development.
            Bitmap middle = source.decode(new Rect(200, 200, 300, 300), 1);
            assertNotNull(middle);
            assertArrayEquals(new int[] {1, 1, 1, 1}, FakeJxlCodec.cfaTileReads);
            assertEquals(Color.RED, middle.getPixel(43, 43));
            assertEquals(Color.GREEN, middle.getPixel(44, 43));
            assertEquals(Color.BLUE, middle.getPixel(43, 44));
            assertEquals(Color.WHITE, middle.getPixel(44, 44));
            assertEquals(0, overview.decodes);
        } finally {
            source.close();
        }
    }

    @Test
    public void aRegionAtASampleSizeFinerThanTheOverviewDevelopsFromTheRaw() throws IOException {
        Overview overview = new Overview(488, 488);
        RawRegionSource source = cfaSource(JxlDngFiles.cfa(), overview);
        try {
            // A viewer's tile at 1/2 covers 1024 pixels, cut short at the picture's edge.
            Bitmap half = source.decode(new Rect(0, 0, 1024, 1024), 2);
            assertNotNull(half);
            assertEquals(244, half.getWidth());
            assertEquals(244, half.getHeight());
            assertEquals(1, FakeJxlCodec.cfaDevelopments);
            // Block 121 starts at image column 12 + 242 = 254, in the first tile; 122 at 256.
            assertEquals(Color.RED, half.getPixel(121, 121));
            assertEquals(Color.WHITE, half.getPixel(122, 122));
        } finally {
            source.close();
        }
    }

    @Test
    public void aClosedSourceDevelopsNothing() throws IOException {
        Overview overview = new Overview(488, 488);
        RawRegionSource source = cfaSource(JxlDngFiles.cfa(), overview);
        source.close();
        assertNull(source.decode(new Rect(0, 0, 200, 200), 1));
        assertNull(source.decode(new Rect(0, 0, 488, 488), 4));
        assertEquals(0, FakeJxlCodec.cfaDevelopments);
        // Closing again does nothing more.
        source.close();
    }

    @Test
    public void aRegionThatFailsToDevelopIsNothing() throws IOException {
        RawRegionSource source = cfaSource(JxlDngFiles.cfa(), new Overview(488, 488));
        try {
            FakeJxlCodec.failCfa = true;
            assertNull(source.decode(new Rect(0, 0, 200, 200), 1));
            assertNull(source.decode(new Rect(500, 500, 600, 600), 1));
        } finally {
            source.close();
        }
    }

    @Test
    public void aLinearRawsRegionDevelopsOnlyItsTilesUnderIt() throws IOException {
        // The 2048x1365 linear raw in 352-pixel tiles, six across and four down.
        RawRegionSource source = linearSource(JxlDngFiles.real(), new Overview(2048, 1365));
        try {
            assertEquals(2048, source.getWidth());
            assertEquals(1365, source.getHeight());
            Bitmap corner = source.decode(new Rect(0, 0, 300, 300), 1);
            assertNotNull(corner);
            assertEquals(300, corner.getWidth());
            assertEquals(1, FakeJxlCodec.linearDevelopments);
            // The fake develops each tile in quarters, cyan first.
            assertEquals(Color.CYAN, corner.getPixel(10, 10));
            FakeJxlCodec.linearDevelopments = 0;
            Bitmap across = source.decode(new Rect(300, 300, 800, 400), 2);
            assertNotNull(across);
            assertEquals(250, across.getWidth());
            assertEquals(50, across.getHeight());
            // Columns 300 to 800 and rows 300 to 400: tiles 0 to 2 across, 0 and 1 down.
            assertEquals(6, FakeJxlCodec.linearDevelopments);
        } finally {
            source.close();
        }
    }
}
