package com.xlythe.view.camera;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertThrows;
import static org.junit.Assert.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.graphics.BitmapRegionDecoder;
import android.graphics.Color;
import android.graphics.Rect;
import android.media.Image;
import android.media.MediaCodecInfo;
import android.media.MediaFormat;

import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.annotation.Config;
import org.robolectric.annotation.GraphicsMode;
import org.robolectric.shadows.MediaCodecInfoBuilder;
import org.robolectric.shadows.ShadowMediaCodecList;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.util.Random;

/**
 * How a picture is cut into tiles and turned into YUV for the encoder. The encoding itself
 * needs a device's codec, and the device suite covers it.
 */
@RunWith(RobolectricTestRunner.class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = 37)
public class HeifEncoderTest {
    @Test
    public void aSmallEvenPictureIsOneTile() {
        assertGrid(HeifEncoder.gridFor(512, 384), 512, 384, 1, 1);
        assertFalse(HeifEncoder.gridFor(512, 384).isGrid());
    }

    @Test
    public void aLargePictureIsCutIntoEvenTilesThatCoverIt() {
        HeifEncoder.Grid grid = HeifEncoder.gridFor(4000, 3000);
        assertTrue(grid.isGrid());
        assertEquals(8, grid.columns);
        assertEquals(6, grid.rows);
        assertCovers(grid, 4000, 3000);
        // Just over a tile is two tiles of about half, not a tile and a sliver.
        assertGrid(HeifEncoder.gridFor(513, 200), 258, 200, 2, 1);
        assertCovers(HeifEncoder.gridFor(4001, 2999), 4001, 2999);
    }

    @Test
    public void anOddSideIsCutInTwoSoTheTilesAreEven() {
        assertGrid(HeifEncoder.gridFor(301, 200), 152, 200, 2, 1);
        assertGrid(HeifEncoder.gridFor(300, 201), 300, 102, 1, 2);
        assertCovers(HeifEncoder.gridFor(511, 511), 511, 511);
    }

    /** A grid's tiles are never smaller than Android decodes (#742), reaching past the edge. */
    @Test
    public void aGridsTilesAreAtLeastTheSmallestThatDecodes() {
        assertGrid(HeifEncoder.gridFor(640, 60), 320, 64, 2, 1);
        assertGrid(HeifEncoder.gridFor(1000, 1), 500, 64, 2, 1);
        assertGrid(HeifEncoder.gridFor(65, 65), 64, 66, 2, 1);
        // An odd side too narrow to cut is padded, and the other side is cut instead.
        assertGrid(HeifEncoder.gridFor(33, 100), 64, 64, 1, 2);
        assertGrid(HeifEncoder.gridFor(63, 1100), 64, 368, 1, 3);
        for (int width = 1; width <= 1100; width += width < 140 ? 1 : 37) {
            for (int height = 1; height <= 1100; height += height < 140 ? 1 : 37) {
                HeifEncoder.Grid grid = HeifEncoder.gridFor(width, height);
                if (grid != null && grid.isGrid()) {
                    String size = width + "x" + height;
                    assertTrue(size, grid.tileWidth >= HeifEncoder.MIN_GRID_TILE);
                    assertTrue(size, grid.tileHeight >= HeifEncoder.MIN_GRID_TILE);
                    assertCovers(grid, width, height);
                }
            }
        }
    }

    /** A picture no grid can hold, under the smallest tile each way with an odd side, has none. */
    @Test
    public void aSmallPictureWithAnOddSideHasNoGrid() {
        for (int width = 1; width <= HeifEncoder.MIN_GRID_TILE; width++) {
            for (int height = 1; height <= HeifEncoder.MIN_GRID_TILE; height++) {
                HeifEncoder.Grid grid = HeifEncoder.gridFor(width, height);
                if (width % 2 == 0 && height % 2 == 0) {
                    assertGrid(grid, width, height, 1, 1);
                } else {
                    assertNull(width + "x" + height, grid);
                }
            }
        }
        Bitmap small = Bitmap.createBitmap(33, 40, Bitmap.Config.ARGB_8888);
        File never = new File("never-written.heic");
        IOException refused = assertThrows(IOException.class,
                () -> HeifEncoder.encode(small, 90, false, never));
        assertTrue(refused.getMessage(), refused.getMessage().contains("33x40"));
        assertFalse(never.exists());
    }

    /**
     * A hardware encoder with a smallest size, as Qualcomm's is, leaves tiles under it to the
     * software encoder, and still takes the rest.
     */
    @Test
    public void tilesTooSmallForTheHardwareEncoderGoToTheSoftwareOne() {
        ShadowMediaCodecList.reset();
        try {
            ShadowMediaCodecList.addCodec(hevcEncoder("test.hardware.hevc.encoder", true, 96,
                    8192));
            ShadowMediaCodecList.addCodec(hevcEncoder("test.software.hevc.encoder", false, 2,
                    512));
            String hevc = MediaFormat.MIMETYPE_VIDEO_HEVC;
            assertEquals("test.hardware.hevc.encoder",
                    HeifEncoder.findEncoder(hevc, 512, 384).getName());
            assertEquals("test.software.hevc.encoder",
                    HeifEncoder.findEncoder(hevc, 90, 128).getName());
            assertEquals("test.software.hevc.encoder",
                    HeifEncoder.findEncoder(hevc, 512, 60).getName());
            // Any size takes the hardware one, as asking whether HEIF is written at all does.
            assertEquals("test.hardware.hevc.encoder",
                    HeifEncoder.findEncoder(hevc, 0, 0).getName());
            assertTrue(HeifEncoder.isSupported(false));
        } finally {
            ShadowMediaCodecList.reset();
        }
    }

    /** A picture whose tiles no encoder takes is refused, not handed to one that fails. */
    @Test
    public void tilesNoEncoderTakesFindNone() {
        ShadowMediaCodecList.reset();
        try {
            ShadowMediaCodecList.addCodec(hevcEncoder("test.hardware.hevc.encoder", true, 96,
                    8192));
            assertNull(HeifEncoder.findEncoder(MediaFormat.MIMETYPE_VIDEO_HEVC, 90, 128));
            assertTrue(HeifEncoder.isSupported(false));
            Bitmap small = Bitmap.createBitmap(90, 128, Bitmap.Config.ARGB_8888);
            IOException refused = assertThrows(IOException.class, () -> HeifEncoder.encode(
                    small, 90, false, new File("never-written.heic")));
            assertTrue(refused.getMessage(), refused.getMessage().contains("90x128"));
        } finally {
            ShadowMediaCodecList.reset();
        }
    }

    /**
     * An HEVC encoder taking flexible YUV, in hardware or not, for sides from smallest to largest,
     * which Robolectric reads from a format's width and max-width, height and max-height.
     */
    private static MediaCodecInfo hevcEncoder(String name, boolean hardware, int smallest,
            int largest) {
        MediaFormat format = new MediaFormat();
        format.setString(MediaFormat.KEY_MIME, MediaFormat.MIMETYPE_VIDEO_HEVC);
        format.setInteger(MediaFormat.KEY_WIDTH, smallest);
        format.setInteger(MediaFormat.KEY_MAX_WIDTH, largest);
        format.setInteger(MediaFormat.KEY_HEIGHT, smallest);
        format.setInteger(MediaFormat.KEY_MAX_HEIGHT, largest);
        MediaCodecInfo.CodecProfileLevel level = new MediaCodecInfo.CodecProfileLevel();
        level.profile = MediaCodecInfo.CodecProfileLevel.HEVCProfileMain;
        level.level = MediaCodecInfo.CodecProfileLevel.HEVCMainTierLevel51;
        return MediaCodecInfoBuilder.newBuilder()
                .setName(name)
                .setIsEncoder(true)
                .setIsHardwareAccelerated(hardware)
                .setIsSoftwareOnly(!hardware)
                .setCapabilities(MediaCodecInfoBuilder.CodecCapabilitiesBuilder.newBuilder()
                        .setMediaFormat(format)
                        .setIsEncoder(true)
                        .setProfileLevels(new MediaCodecInfo.CodecProfileLevel[] {level})
                        .setColorFormats(new int[] {
                                MediaCodecInfo.CodecCapabilities.COLOR_FormatYUV420Flexible})
                        .build())
                .build();
    }

    @Test
    public void aTileRepeatsTheEdgeWhereItReachesPastIt() {
        Bitmap bitmap = Bitmap.createBitmap(3, 2, Bitmap.Config.ARGB_8888);
        bitmap.setPixel(0, 0, Color.RED);
        bitmap.setPixel(1, 0, Color.GREEN);
        bitmap.setPixel(2, 0, Color.BLUE);
        bitmap.setPixel(0, 1, Color.WHITE);
        bitmap.setPixel(1, 1, Color.BLACK);
        bitmap.setPixel(2, 1, Color.YELLOW);
        int[] pixels = new int[4 * 3];
        HeifEncoder.readTile(bitmap, 0, 0, 4, 3, pixels);
        assertEquals(Color.RED, pixels[0]);
        assertEquals(Color.BLUE, pixels[2]);
        assertEquals("the last column repeats", Color.BLUE, pixels[3]);
        assertEquals(Color.YELLOW, pixels[4 + 3]);
        assertEquals("the last row repeats", Color.WHITE, pixels[8]);
        assertEquals(Color.YELLOW, pixels[11]);

        // A tile wholly to the right of a one pixel wide picture repeats its column.
        Bitmap narrow = Bitmap.createBitmap(1, 2, Bitmap.Config.ARGB_8888);
        narrow.setPixel(0, 0, Color.CYAN);
        narrow.setPixel(0, 1, Color.MAGENTA);
        int[] past = new int[2 * 2];
        HeifEncoder.readTile(narrow, 2, 0, 2, 2, past);
        assertEquals(Color.CYAN, past[0]);
        assertEquals(Color.CYAN, past[1]);
        assertEquals(Color.MAGENTA, past[3]);
    }

    @Test
    public void pixelsBecomeFullRangeYuvWithAveragedColour() {
        // Left half red, right half blue, in a 4x2 tile: two chroma samples.
        int[] argb = {Color.RED, Color.RED, Color.BLUE, Color.BLUE,
                Color.RED, Color.RED, Color.BLUE, Color.BLUE};
        ByteBuffer y = ByteBuffer.allocate(8 * 2);
        ByteBuffer u = ByteBuffer.allocate(4 * 1);
        ByteBuffer v = ByteBuffer.allocate(4 * 1);
        // Luma packed with a wider row; chroma interleaved, as semi-planar layouts are.
        Image image = image(plane(y, 8, 1), plane(u, 4, 2), plane(v, 4, 2));
        HeifEncoder.writeYuv(argb, 4, 2, image);

        assertEquals(76, y.get(0) & 0xFF);
        assertEquals(29, y.get(2) & 0xFF);
        assertEquals("the second row starts a stride on", 76, y.get(8) & 0xFF);
        // Red pulls U down and V up; blue the other way.
        assertEquals(85, u.get(0) & 0xFF);
        assertEquals(255, v.get(0) & 0xFF);
        assertEquals(255, u.get(2) & 0xFF);
        assertEquals(107, v.get(2) & 0xFF);
    }

    private static Image image(Image.Plane... planes) {
        Image image = mock(Image.class);
        when(image.getPlanes()).thenReturn(planes);
        return image;
    }

    private static Image.Plane plane(ByteBuffer buffer, int rowStride, int pixelStride) {
        Image.Plane plane = mock(Image.Plane.class);
        when(plane.getBuffer()).thenReturn(buffer);
        when(plane.getRowStride()).thenReturn(rowStride);
        when(plane.getPixelStride()).thenReturn(pixelStride);
        return plane;
    }

    private static void assertGrid(HeifEncoder.Grid grid, int tileWidth, int tileHeight,
            int columns, int rows) {
        assertEquals("tile width", tileWidth, grid.tileWidth);
        assertEquals("tile height", tileHeight, grid.tileHeight);
        assertEquals("columns", columns, grid.columns);
        assertEquals("rows", rows, grid.rows);
    }

    private static void assertCovers(HeifEncoder.Grid grid, int width, int height) {
        assertTrue(grid.tileWidth * grid.columns >= width);
        assertTrue(grid.tileHeight * grid.rows >= height);
        assertTrue("no column wholly past the edge", grid.tileWidth * (grid.columns - 1) < width);
        assertTrue("no row wholly past the edge", grid.tileHeight * (grid.rows - 1) < height);
        assertEquals(0, grid.tileWidth % 2);
        assertEquals(0, grid.tileHeight % 2);
        assertTrue(grid.tileWidth <= HeifEncoder.TILE);
        assertTrue(grid.tileHeight <= HeifEncoder.TILE);
    }

    /**
     * A JPEG read a band at a time gives the encoder the same tiles as the picture decoded
     * whole, at the edges too, where a tile reaches past the picture.
     */
    @Test
    public void aJpegReadInBandsGivesTheSameTiles() throws Exception {
        int width = 700;
        int height = 530;
        Bitmap bitmap = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888);
        for (int y = 0; y < height; y++) {
            for (int x = 0; x < width; x++) {
                bitmap.setPixel(x, y, Color.rgb(x % 256, y % 256, (x + y) % 256));
            }
        }
        File jpeg = File.createTempFile("bands", ".jpg");
        jpeg.deleteOnExit();
        try (FileOutputStream out = new FileOutputStream(jpeg)) {
            assertTrue(bitmap.compress(Bitmap.CompressFormat.JPEG, 100, out));
        }
        Bitmap decoded = BitmapFactory.decodeFile(jpeg.getPath());

        HeifEncoder.Grid grid = HeifEncoder.gridFor(width, height);
        int[] whole = new int[grid.tileWidth * grid.tileHeight];
        int[] banded = new int[whole.length];
        try (HeifEncoder.JpegPixels pixels = new HeifEncoder.JpegPixels(jpeg)) {
            assertEquals(width, pixels.width());
            assertEquals(height, pixels.height());
            for (int row = 0; row < grid.rows; row++) {
                for (int column = 0; column < grid.columns; column++) {
                    int left = column * grid.tileWidth;
                    int top = row * grid.tileHeight;
                    HeifEncoder.readTile(decoded, left, top, grid.tileWidth, grid.tileHeight,
                            whole);
                    HeifEncoder.readTile(pixels, left, top, grid.tileWidth, grid.tileHeight,
                            banded);
                    assertArrayEquals("tile " + column + ", " + row, whole, banded);
                }
            }
        }
    }

    /**
     * Part of a picture read a band at a time gives the encoder that part's tiles, as a crop
     * encodes it, and is measured as that part: a crop is given the bytes its own JPEG would take.
     */
    @Test
    public void aPartOfAPictureGivesThatPartsTiles() throws Exception {
        int width = 700;
        int height = 530;
        Bitmap bitmap = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888);
        for (int y = 0; y < height; y++) {
            for (int x = 0; x < width; x++) {
                bitmap.setPixel(x, y, Color.rgb(x % 256, y % 256, (x + y) % 256));
            }
        }
        File jpeg = jpeg(bitmap);
        Rect region = new Rect(130, 70, 650, 330);
        // The part as the decoder decodes it on its own: its edge blends colour only with what
        // is inside it, so it isn't quite the whole picture's pixels there.
        BitmapRegionDecoder decoder = BitmapRegionDecoder.newInstance(jpeg.getPath());
        BitmapFactory.Options options = new BitmapFactory.Options();
        options.inPreferredConfig = Bitmap.Config.ARGB_8888;
        Bitmap part = decoder.decodeRegion(region, options);
        decoder.recycle();

        HeifEncoder.Grid grid = HeifEncoder.gridFor(region.width(), region.height());
        int[] expected = new int[grid.tileWidth * grid.tileHeight];
        int[] read = new int[expected.length];
        try (HeifEncoder.JpegPixels whole = new HeifEncoder.JpegPixels(jpeg);
                HeifEncoder.JpegPixels pixels = new HeifEncoder.JpegPixels(jpeg, region)) {
            assertEquals(region.width(), pixels.width());
            assertEquals(region.height(), pixels.height());
            for (int row = 0; row < grid.rows; row++) {
                for (int column = 0; column < grid.columns; column++) {
                    int left = column * grid.tileWidth;
                    int top = row * grid.tileHeight;
                    HeifEncoder.readTile(part, left, top, grid.tileWidth, grid.tileHeight,
                            expected);
                    HeifEncoder.readTile(pixels, left, top, grid.tileWidth, grid.tileHeight,
                            read);
                    assertArrayEquals("tile " + column + ", " + row, expected, read);
                }
            }
            assertTrue("a part costs less than the whole",
                    pixels.jpegBytesAt(95) < whole.jpegBytesAt(95));
        }
    }

    /** A part reaching outside the picture is refused rather than read. */
    @Test
    public void aPartOutsideThePictureIsRefused() throws Exception {
        File jpeg = jpeg(Bitmap.createBitmap(64, 48, Bitmap.Config.ARGB_8888));

        assertThrows(IOException.class,
                () -> new HeifEncoder.JpegPixels(jpeg, new Rect(32, 0, 96, 48)));
        assertThrows(IOException.class,
                () -> new HeifEncoder.JpegPixels(jpeg, new Rect(10, 10, 10, 20)));
    }

    /**
     * The JPEG size a HEIF is budgeted half of: measured on the middle band and scaled to the
     * whole, it tracks the picture's detail and the quality, and lands near the JPEG's real size.
     */
    @Test
    public void theJpegSizeIsMeasuredFromTheMiddleBand() throws Exception {
        int width = 640;
        int height = 1600;
        Random random = new Random(7);
        Bitmap detailed = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888);
        Bitmap flat = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888);
        for (int y = 0; y < height; y++) {
            for (int x = 0; x < width; x++) {
                int grey = 96 + random.nextInt(64);
                detailed.setPixel(x, y, Color.rgb(grey, grey, grey));
                flat.setPixel(x, y, Color.rgb(128, 128, 128));
            }
        }
        File detailedJpeg = jpeg(detailed);
        File flatJpeg = jpeg(flat);
        ByteArrayOutputStream whole = new ByteArrayOutputStream();
        assertTrue(detailed.compress(Bitmap.CompressFormat.JPEG, 95, whole));

        try (HeifEncoder.JpegPixels pixels = new HeifEncoder.JpegPixels(detailedJpeg);
                HeifEncoder.JpegPixels plain = new HeifEncoder.JpegPixels(flatJpeg)) {
            long measured = pixels.jpegBytesAt(95);
            assertTrue("detail costs more than a flat grey",
                    measured > 4 * plain.jpegBytesAt(95));
            assertTrue("a lower quality costs less", measured > pixels.jpegBytesAt(50));
            assertTrue("near the real size: " + measured + " against " + whole.size(),
                    measured > whole.size() * 0.75 && measured < whole.size() * 1.33);
        }
    }

    private static File jpeg(Bitmap bitmap) throws Exception {
        File file = File.createTempFile("budget", ".jpg");
        file.deleteOnExit();
        try (FileOutputStream out = new FileOutputStream(file)) {
            assertTrue(bitmap.compress(Bitmap.CompressFormat.JPEG, 100, out));
        }
        return file;
    }
}
