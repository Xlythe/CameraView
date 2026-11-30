package com.xlythe.view.camera.viewer;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.graphics.ColorSpace;

import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.annotation.Config;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;

/** Pictures whose own pixels are HDR: which colour space each names, and what it decodes into. */
@RunWith(RobolectricTestRunner.class)
@Config(sdk = 37)
public class HdrStillsTest {
    /** H.273: BT.2020 primaries, the PQ transfer, an identity matrix, full range. */
    private static final byte[] CICP_PQ = {9, 16, 0, 1};

    /** H.273: BT.2020 primaries, the HLG transfer. */
    private static final byte[] CICP_HLG = {9, 18, 0, 1};

    /** H.273: BT.709 primaries, the sRGB transfer. */
    private static final byte[] CICP_SRGB = {1, 13, 0, 1};

    // ---------- The PNG cICP chunk ----------

    @Test
    public void aCicpChunkBeforeThePixelsIsRead() throws IOException {
        byte[] png = png(chunk("IHDR", new byte[13]), chunk("gAMA", new byte[4]),
                chunk("cICP", CICP_PQ), chunk("IDAT", new byte[8]), chunk("IEND", new byte[0]));
        assertArrayEquals(new int[] {9, 16}, HdrStills.readPngCicp(stream(png)));
    }

    /** The PNG specification puts cICP before the pixels; one after them is not looked for. */
    @Test
    public void aCicpChunkAfterThePixelsIsNot() throws IOException {
        byte[] png = png(chunk("IHDR", new byte[13]), chunk("IDAT", new byte[8]),
                chunk("cICP", CICP_PQ), chunk("IEND", new byte[0]));
        assertNull(HdrStills.readPngCicp(stream(png)));
    }

    @Test
    public void aPngWithoutOneHasNone() throws IOException {
        byte[] png = png(chunk("IHDR", new byte[13]), chunk("IDAT", new byte[8]),
                chunk("IEND", new byte[0]));
        assertNull(HdrStills.readPngCicp(stream(png)));
    }

    @Test
    public void anythingButAPngHasNone() throws IOException {
        byte[] jpeg = {(byte) 0xFF, (byte) 0xD8, (byte) 0xFF, (byte) 0xE1, 0, 16, 'E', 'x', 'i',
                'f', 0, 0, 0, 0, 0, 0};
        assertNull(HdrStills.readPngCicp(stream(jpeg)));
    }

    /** A chunk claiming more than the file holds ends the search rather than reading on. */
    @Test
    public void aTruncatedPngNamesNoColourSpace() {
        byte[] png = png(chunk("IHDR", new byte[13]));
        byte[] truncated = new byte[png.length + 8];
        System.arraycopy(png, 0, truncated, 0, png.length);
        // A chunk of 4 GB less one byte, of a type nothing reads.
        truncated[png.length] = (byte) 0xFF;
        truncated[png.length + 1] = (byte) 0xFF;
        truncated[png.length + 2] = (byte) 0xFF;
        truncated[png.length + 3] = (byte) 0xFE;
        truncated[png.length + 4] = 't';
        truncated[png.length + 5] = 'E';
        truncated[png.length + 6] = 'X';
        truncated[png.length + 7] = 't';
        assertNull(HdrStills.declaredHdrColorSpace(stream(truncated)));
    }

    /** Skia's test PNG: cICP after cHRM, then cLLI and mDCV, before the pixels. */
    @Test
    public void skiasPqPngNamesBt2020Pq() throws IOException {
        try (InputStream png = resource("skia_cicp_pq.png")) {
            assertEquals(ColorSpace.get(ColorSpace.Named.BT2020_PQ),
                    HdrStills.declaredHdrColorSpace(png));
        }
    }

    /** The web platform's test PNG names Display P3 in cICP, which is not HDR. */
    @Test
    public void aDisplayP3PngNamesNone() throws IOException {
        try (InputStream png = resource("wpt_cICP-and-iCCP.png")) {
            assertArrayEquals(new int[] {12, 13}, HdrStills.readPngCicp(png));
        }
        try (InputStream png = resource("wpt_cICP-and-iCCP.png")) {
            assertNull(HdrStills.declaredHdrColorSpace(png));
        }
    }

    /** An HLG ICC profile is the decoder's to apply; nothing is declared beside it. */
    @Test
    public void anIccProfileIsLeftToTheDecoder() throws IOException {
        try (InputStream png = resource("skia_red-hlg-profile.png")) {
            assertNull(HdrStills.readPngCicp(png));
        }
    }

    // ---------- The colour space it names ----------

    @Test
    public void aPqChunkNamesBt2020Pq() {
        byte[] png = png(chunk("IHDR", new byte[13]), chunk("cICP", CICP_PQ),
                chunk("IDAT", new byte[8]));
        assertEquals(ColorSpace.get(ColorSpace.Named.BT2020_PQ),
                HdrStills.declaredHdrColorSpace(stream(png)));
    }

    @Test
    public void anHlgChunkNamesBt2020Hlg() {
        byte[] png = png(chunk("IHDR", new byte[13]), chunk("cICP", CICP_HLG),
                chunk("IDAT", new byte[8]));
        assertEquals(ColorSpace.get(ColorSpace.Named.BT2020_HLG),
                HdrStills.declaredHdrColorSpace(stream(png)));
    }

    /** An SDR colour space is the decoder's business, and needs nothing applied. */
    @Test
    public void anSdrChunkNamesNone() {
        byte[] png = png(chunk("IHDR", new byte[13]), chunk("cICP", CICP_SRGB),
                chunk("IDAT", new byte[8]));
        assertNull(HdrStills.declaredHdrColorSpace(stream(png)));
    }

    @Test
    public void onlyBt2020WithPqOrHlgIsHdr() {
        assertEquals(ColorSpace.get(ColorSpace.Named.BT2020_PQ), HdrStills.namedHdr(9, 16));
        assertEquals(ColorSpace.get(ColorSpace.Named.BT2020_HLG), HdrStills.namedHdr(9, 18));
        assertNull("BT.709 primaries", HdrStills.namedHdr(1, 16));
        assertNull("BT.2020 in SDR", HdrStills.namedHdr(9, 14));
    }

    /** Android names no HDR colour space before 14, so it decodes such a picture to SDR. */
    @Test
    @Config(sdk = 33)
    public void beforeAndroid14NothingIsDeclared() {
        byte[] png = png(chunk("IHDR", new byte[13]), chunk("cICP", CICP_PQ),
                chunk("IDAT", new byte[8]));
        assertNull(HdrStills.declaredHdrColorSpace(stream(png)));
        assertFalse(HdrStills.isHdr(bounds(null, Bitmap.Config.RGBA_1010102)));
        assertEquals(Bitmap.Config.ARGB_8888,
                HdrStills.config(bounds(null, Bitmap.Config.RGBA_1010102)));
    }

    // ---------- A HEIF's nclx colour box ----------

    /** libavif's HDR test picture names BT.2020 PQ in nclx alone, which Android decodes as sRGB. */
    @Test
    public void anAvifWithOnlyAnNclxBoxDeclaresItsColourSpace() throws IOException {
        try (InputStream avif = resource("libavif_colors_hdr_rec2020.avif")) {
            assertArrayEquals(new int[] {9, 16}, HdrStills.readHeifNclx(avif));
        }
        try (InputStream avif = resource("libavif_colors_hdr_rec2020.avif")) {
            assertEquals(ColorSpace.get(ColorSpace.Named.BT2020_PQ),
                    HdrStills.declaredHdrColorSpace(avif));
        }
    }

    /** An SDR HEIC's nclx box is read, and names no HDR colour space. */
    @Test
    public void anSdrHeicDeclaresNone() throws IOException {
        try (InputStream heic = resource("androidx_sample_still_photo.heic")) {
            assertArrayEquals(new int[] {2, 2}, HdrStills.readHeifNclx(heic));
        }
        try (InputStream heic = resource("androidx_sample_still_photo.heic")) {
            assertNull(HdrStills.declaredHdrColorSpace(heic));
        }
    }

    /**
     * A picture with an ICC profile is decoded in it by the platform, so its nclx box is not
     * used, nor the HLG one that belongs to its gain map.
     */
    @Test
    public void aHeicWithAnIccProfileDeclaresNone() throws IOException {
        try (InputStream heic = resource("libultrahdr_gainmap_hevc_16x16.heic")) {
            assertNull(HdrStills.readHeifNclx(heic));
        }
    }

    /** Only the primary item's colour counts, not another item's. */
    @Test
    public void onlyThePrimaryItemsColourCounts() throws IOException {
        // Item 1 has the second property, item 2 the first.
        byte[] heif = heif(1, new int[][] {{2}, {1}}, nclx(1, 13), nclx(9, 18));
        assertArrayEquals(new int[] {9, 18}, HdrStills.readHeifNclx(stream(heif)));
        byte[] other = heif(2, new int[][] {{2}, {1}}, nclx(1, 13), nclx(9, 18));
        assertArrayEquals(new int[] {1, 13}, HdrStills.readHeifNclx(stream(other)));
    }

    /** meta can come after the picture's data; what comes before it is skipped. */
    @Test
    public void metaAfterTheDataIsFound() throws IOException {
        byte[] heif = heif(1, new int[][] {{1, 1}}, nclx(9, 16));
        byte[] ftyp = Arrays.copyOfRange(heif, 0, 16);
        byte[] meta = Arrays.copyOfRange(heif, 16, heif.length);
        byte[] mdat = box("mdat", new byte[1000]);
        assertArrayEquals(new int[] {9, 16},
                HdrStills.readHeifNclx(stream(concat(ftyp, mdat, meta))));
    }

    @Test
    public void aHeifWithoutColourOrMetaDeclaresNone() throws IOException {
        assertNull(HdrStills.readHeifNclx(stream(heif(1, new int[][] {{1}}, box("ispe",
                new byte[12])))));
        byte[] ftyp = Arrays.copyOfRange(heif(1, new int[][] {{1}}, nclx(9, 16)), 0, 16);
        assertNull(HdrStills.readHeifNclx(stream(concat(ftyp, box("mdat", new byte[8])))));
    }

    /** A box claiming more than the file holds ends the search rather than reading on. */
    @Test
    public void aTruncatedHeifDeclaresNone() {
        byte[] heif = heif(1, new int[][] {{1}}, nclx(9, 16));
        assertNull(HdrStills.declaredHdrColorSpace(stream(Arrays.copyOf(heif, heif.length - 4))));
    }

    @Test
    public void aDeclaredHdrPictureStoredWithTenBitsDecodesIntoTen() {
        ColorSpace pq = ColorSpace.get(ColorSpace.Named.BT2020_PQ);
        BitmapFactory.Options tenBit = bounds(ColorSpace.get(ColorSpace.Named.SRGB),
                Bitmap.Config.RGBA_1010102);
        assertEquals(Bitmap.Config.RGBA_1010102, HdrStills.config(tenBit, pq));
        assertEquals(Bitmap.Config.ARGB_8888, HdrStills.config(tenBit, null));
        assertEquals(Bitmap.Config.ARGB_8888, HdrStills.config(
                bounds(ColorSpace.get(ColorSpace.Named.SRGB), Bitmap.Config.ARGB_8888), pq));
    }

    // ---------- What it decodes into ----------

    @Test
    public void aDecodedPictureIsGivenTheColourSpaceItNames() {
        Bitmap bitmap = Bitmap.createBitmap(4, 4, Bitmap.Config.RGBA_1010102, true,
                ColorSpace.get(ColorSpace.Named.BT2020));
        HdrStills.applyColorSpace(bitmap, ColorSpace.get(ColorSpace.Named.BT2020_PQ));
        assertEquals(ColorSpace.get(ColorSpace.Named.BT2020_PQ), bitmap.getColorSpace());
    }

    /** One the decoder already took into an extended range, with the transfer applied, keeps it. */
    @Test
    public void anExtendedRangePictureKeepsItsColourSpace() {
        ColorSpace extended = ColorSpace.get(ColorSpace.Named.EXTENDED_SRGB);
        Bitmap bitmap = Bitmap.createBitmap(4, 4, Bitmap.Config.RGBA_F16, true, extended);
        HdrStills.applyColorSpace(bitmap, ColorSpace.get(ColorSpace.Named.BT2020_PQ));
        assertEquals(extended, bitmap.getColorSpace());
    }

    @Test
    public void theDecodersHdrColourSpacesAreHdr() {
        assertTrue(HdrStills.isHdr(ColorSpace.get(ColorSpace.Named.BT2020_HLG)));
        assertTrue(HdrStills.isHdr(ColorSpace.get(ColorSpace.Named.BT2020_PQ)));
        assertFalse(HdrStills.isHdr(ColorSpace.get(ColorSpace.Named.BT2020)));
        assertFalse(HdrStills.isHdr(ColorSpace.get(ColorSpace.Named.DISPLAY_P3)));
        assertFalse(HdrStills.isHdr((ColorSpace) null));
        assertTrue(HdrStills.isHdr(
                bounds(ColorSpace.get(ColorSpace.Named.BT2020_PQ), Bitmap.Config.RGBA_1010102)));
        assertFalse(HdrStills.isHdr(
                bounds(ColorSpace.get(ColorSpace.Named.SRGB), Bitmap.Config.ARGB_8888)));
    }

    /** Ten bits a channel for an HDR picture stored with ten, which costs what eight would. */
    @Test
    public void aTenBitHdrPictureDecodesToTenBits() {
        assertEquals(Bitmap.Config.RGBA_1010102, HdrStills.config(
                bounds(ColorSpace.get(ColorSpace.Named.BT2020_HLG), Bitmap.Config.RGBA_1010102)));
    }

    @Test
    public void everythingElseDecodesToEightBits() {
        assertEquals("an 8-bit HDR picture", Bitmap.Config.ARGB_8888, HdrStills.config(
                bounds(ColorSpace.get(ColorSpace.Named.BT2020_PQ), Bitmap.Config.ARGB_8888)));
        assertEquals("a 10-bit SDR picture", Bitmap.Config.ARGB_8888, HdrStills.config(
                bounds(ColorSpace.get(ColorSpace.Named.BT2020), Bitmap.Config.RGBA_1010102)));
        assertEquals("a picture that names nothing", Bitmap.Config.ARGB_8888,
                HdrStills.config(new BitmapFactory.Options()));
    }

    // ---------- Helpers ----------

    private static BitmapFactory.Options bounds(ColorSpace colorSpace, Bitmap.Config config) {
        BitmapFactory.Options options = new BitmapFactory.Options();
        options.outColorSpace = colorSpace;
        options.outConfig = config;
        return options;
    }

    private static InputStream resource(String name) {
        InputStream in = HdrStillsTest.class.getResourceAsStream("/media/" + name);
        if (in == null) {
            throw new AssertionError(name + " is not among the test resources");
        }
        return in;
    }

    private static ByteArrayInputStream stream(byte[] bytes) {
        return new ByteArrayInputStream(bytes);
    }

    /** A PNG of these chunks, after the signature. */
    private static byte[] png(byte[]... chunks) {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        out.write(new byte[] {(byte) 0x89, 'P', 'N', 'G', '\r', '\n', 0x1A, '\n'}, 0, 8);
        for (byte[] chunk : chunks) {
            out.write(chunk, 0, chunk.length);
        }
        return out.toByteArray();
    }

    /** An nclx colour box: primaries and transfer, BT.2020's matrix, limited range. */
    private static byte[] nclx(int primaries, int transfer) {
        return box("colr", new byte[] {'n', 'c', 'l', 'x', 0, (byte) primaries, 0,
                (byte) transfer, 0, 9, 0});
    }

    /**
     * A HEIF of ftyp and meta, whose meta holds pitm naming the primary item, and iprp with the
     * properties given and an ipma that gives item i + 1 the 1-based properties in items[i].
     */
    private static byte[] heif(int primary, int[][] items, byte[]... properties) {
        byte[] ftyp = box("ftyp", new byte[] {'h', 'e', 'i', 'c', 0, 0, 0, 0});
        byte[] pitm = box("pitm", new byte[] {0, 0, 0, 0, 0, (byte) primary});
        ByteArrayOutputStream ipmaBody = new ByteArrayOutputStream();
        ipmaBody.write(new byte[] {0, 0, 0, 0, 0, 0, 0, (byte) items.length}, 0, 8);
        for (int i = 0; i < items.length; i++) {
            ipmaBody.write(0);
            ipmaBody.write(i + 1);
            ipmaBody.write(items[i].length);
            for (int index : items[i]) {
                ipmaBody.write(index);
            }
        }
        byte[] ipco = box("ipco", concat(properties));
        byte[] iprp = box("iprp", concat(ipco, box("ipma", ipmaBody.toByteArray())));
        byte[] meta = box("meta", concat(new byte[4], pitm, iprp));
        return concat(ftyp, meta);
    }

    private static byte[] box(String type, byte[] body) {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        int size = 8 + body.length;
        out.write(size >>> 24);
        out.write(size >>> 16);
        out.write(size >>> 8);
        out.write(size);
        byte[] name = type.getBytes(StandardCharsets.US_ASCII);
        out.write(name, 0, name.length);
        out.write(body, 0, body.length);
        return out.toByteArray();
    }

    private static byte[] concat(byte[]... parts) {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        for (byte[] part : parts) {
            out.write(part, 0, part.length);
        }
        return out.toByteArray();
    }

    /** One chunk: its length, type, data and a CRC, which nothing here checks. */
    private static byte[] chunk(String type, byte[] data) {
        try {
            ByteArrayOutputStream bytes = new ByteArrayOutputStream();
            DataOutputStream out = new DataOutputStream(bytes);
            out.writeInt(data.length);
            out.write(type.getBytes(StandardCharsets.US_ASCII));
            out.write(data);
            out.writeInt(0);
            return bytes.toByteArray();
        } catch (IOException e) {
            throw new AssertionError(e);
        }
    }
}
