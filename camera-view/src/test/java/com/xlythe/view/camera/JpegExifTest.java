package com.xlythe.view.camera;

import static com.xlythe.view.camera.MediaFixtures.concat;
import static com.xlythe.view.camera.MediaFixtures.file;
import static com.xlythe.view.camera.MediaFixtures.jpeg;
import static com.xlythe.view.camera.MediaFixtures.read;
import static com.xlythe.view.camera.MediaFixtures.segment;
import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

import java.io.File;
import java.io.IOException;
import java.util.Arrays;
import java.util.Collections;

public class JpegExifTest {
    @Test
    public void resizingBeforeAndAfterMpfPreservesBothPictures() throws IOException {
        for (boolean little : new boolean[] {true, false}) {
            for (boolean mpfFirst : new boolean[] {true, false}) {
                byte[] block = ExifFixtures.exifJpeg(little);
                byte[] exif = Arrays.copyOfRange(block, 2, block.length - 2);
                byte[] gain = jpeg();
                byte[] tiff = MediaTagsFixtures.mpf(0, little);
                byte[] mpf = segment(JpegContainer.APP2, JpegContainer.MPF_IDENTIFIER, tiff);
                int primary = jpeg(exif, mpf).length;
                int base = 2 + (mpfFirst ? 0 : exif.length) + 8;
                ExifSegment.putU32(tiff, 30, primary, little);
                ExifSegment.putU32(tiff, 46, gain.length, little);
                ExifSegment.putU32(tiff, 50, primary - base, little);
                mpf = segment(JpegContainer.APP2, JpegContainer.MPF_IDENTIFIER, tiff);
                byte[] picture = mpfFirst ? jpeg(mpf, exif) : jpeg(exif, mpf);
                File file = file(concat(picture, gain), ".jpg");
                for (String title : new String[] {"Growing the primary photograph", "Short"}) {
                    try (ByteSource source = ByteSource.of(file)) {
                        JpegExif layout = new JpegExif(source);
                        byte[] updated = ExifTags.write(layout.block(source), Collections.singletonMap(
                                ExifTags.TAG_IMAGE_TITLE, ExifTags.text(title)));
                        assertNotNull(updated);
                        layout.write(file, source, layout, updated);
                    }
                    byte[] saved = read(file);
                    int delta = saved.length - picture.length - gain.length;
                    int header = base + (mpfFirst ? 0 : delta);
                    assertEquals(primary + delta, ExifSegment.u32(saved, header + 30, little));
                    assertEquals(0, ExifSegment.u32(saved, header + 34, little));
                    assertEquals(gain.length, ExifSegment.u32(saved, header + 46, little));
                    assertEquals(primary + delta, header + ExifSegment.u32(saved, header + 50, little));
                    assertArrayEquals(Arrays.copyOfRange(picture, primary - jpeg().length + 2, primary),
                            Arrays.copyOfRange(saved, primary + delta - jpeg().length + 2, primary + delta));
                    assertArrayEquals(gain, Arrays.copyOfRange(saved, primary + delta, saved.length));
                }
            }
        }
    }

    @Test
    public void movingExifAcrossMpfAdjustsEverySecondaryOffset() throws IOException {
        // ExifInterface can move APP1 from after MPF to before it with no file size change.
        byte[] tiff = Arrays.copyOf(MediaTagsFixtures.mpf(400, true), 26 + 3 * 16);
        ExifSegment.putU32(tiff, 14, 3 * 16, true);
        ExifSegment.putU32(tiff, 30, 500, true);
        ExifSegment.putU32(tiff, 46, 200, true);
        ExifSegment.putU32(tiff, 62, 100, true);
        ExifSegment.putU32(tiff, 66, 600, true);
        byte[] payload = concat(JpegContainer.MPF_IDENTIFIER, tiff);
        assertTrue(JpegContainer.shiftMpf(payload, 0, 80));
        assertEquals(Arrays.asList(0L, 320L, 520L), JpegContainer.mpfOffsets(payload, 4));
        assertEquals(500, ExifSegment.u32(payload, 4 + 30, true));
        assertEquals(200, ExifSegment.u32(payload, 4 + 46, true));
        assertEquals(100, ExifSegment.u32(payload, 4 + 62, true));
    }

    @Test
    public void malformedMpfIsLeftAlone() throws IOException {
        byte[] payload = concat(JpegContainer.MPF_IDENTIFIER, MediaTagsFixtures.mpf(100, true));
        ExifSegment.putU32(payload, 4 + 18, -1, true);
        byte[] original = payload.clone();
        assertFalse(JpegContainer.shiftMpf(payload, 100, 0));
        assertArrayEquals(original, payload);
    }

    @Test
    public void aLargeScanIsOnlyReadInChunks() throws IOException {
        byte[] original = ExifFixtures.exifJpeg(true);
        byte[] header = concat(Arrays.copyOf(original, original.length - 2),
                new byte[] {(byte) 0xFF, (byte) JpegContainer.SOS});
        ByteSource source = new ByteSource() {
            @Override long length() { return 8 * 1024 * 1024; }

            @Override int read(long position, byte[] buffer, int offset, int count) {
                assertTrue("unbounded read", count <= 256 * 1024);
                Arrays.fill(buffer, offset, offset + count, (byte) 0x55);
                if (position < header.length) {
                    System.arraycopy(header, (int) position, buffer, offset,
                            Math.min(count, header.length - (int) position));
                }
                return count;
            }
        };
        JpegExif layout = new JpegExif(source);
        assertArrayEquals(original, layout.block(source));
        byte[] updated = ExifThumbnail.attach(original, jpeg(), 1);
        File output = file(new byte[0], ".jpg");
        layout.write(output, source, layout, updated);
        assertEquals(source.length() + updated.length - original.length, output.length());
        try (ByteSource check = ByteSource.of(output)) {
            assertArrayEquals(updated, new JpegExif(check).block(check));
            assertEquals(0x55, check.bytes(check.length() - 1, 1)[0]);
        }
    }
}
