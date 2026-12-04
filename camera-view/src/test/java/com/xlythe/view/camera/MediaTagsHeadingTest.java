package com.xlythe.view.camera;

import static com.xlythe.view.camera.MediaFixtures.file;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import androidx.exifinterface.media.ExifInterface;

import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;

import java.io.File;
import java.io.IOException;

/**
 * Which north a heading is from, true or magnetic, as each format says it: Exif's
 * GPSImgDirectionRef, XMP's exif:GPSImgDirectionRef and QuickTime's direction, written, read
 * back and carried over by a copy.
 */
@RunWith(RobolectricTestRunner.class)
public class MediaTagsHeadingTest {
    /** A heading from magnetic north is Exif's "M", and one from true north its "T" again. */
    @Test
    public void aPictureSaysWhichNorthItsHeadingIsFrom() throws IOException {
        File file = file(ExifFixtures.exifJpeg(false), ".jpg");
        MediaTags tags = MediaTags.open(file);
        assertTrue(tags.setHeading(42.5f, true));
        tags.save();

        MediaTags read = MediaTags.open(file);
        assertEquals(42.5f, read.getHeading(), 0.01f);
        assertTrue(read.isHeadingMagnetic());
        assertEquals("M", new ExifInterface(file.getPath())
                .getAttribute(ExifInterface.TAG_GPS_IMG_DIRECTION_REF));

        tags = MediaTags.open(file);
        assertTrue("setHeading(float) is from true north", tags.setHeading(42.5f));
        tags.save();
        read = MediaTags.open(file);
        assertFalse(read.isHeadingMagnetic());
        assertEquals("T", new ExifInterface(file.getPath())
                .getAttribute(ExifInterface.TAG_GPS_IMG_DIRECTION_REF));

        tags = MediaTags.open(file);
        assertTrue(tags.setHeading(Float.NaN, true));
        tags.save();
        read = MediaTags.open(file);
        assertTrue(Float.isNaN(read.getHeading()));
        assertFalse("no heading, so no magnetic north", read.isHeadingMagnetic());
    }

    /** A file another camera wrote with a magnetic heading reads back as magnetic. */
    @Test
    public void aFileWhoseRefIsMReadsAsMagnetic() throws IOException {
        File file = file(ExifFixtures.exifJpeg(false), ".jpg");
        ExifInterface exif = new ExifInterface(file.getPath());
        exif.setAttribute(ExifInterface.TAG_GPS_IMG_DIRECTION, "31050/100");
        exif.setAttribute(ExifInterface.TAG_GPS_IMG_DIRECTION_REF, "M");
        exif.saveAttributes();

        MediaTags tags = MediaTags.open(file);
        assertEquals(310.5f, tags.getHeading(), 0.01f);
        assertTrue(tags.isHeadingMagnetic());
    }

    /** Moving the location keeps the heading's north with it. */
    @Test
    public void aMagneticHeadingSurvivesTheLocationChanging() throws IOException {
        File file = file(ExifFixtures.exifJpeg(false), ".jpg");
        MediaTags tags = MediaTags.open(file);
        assertTrue(tags.setHeading(12, true));
        tags.save();
        tags = MediaTags.open(file);
        assertTrue(tags.setLocation(null));
        tags.save();

        MediaTags read = MediaTags.open(file);
        assertEquals(12f, read.getHeading(), 0.01f);
        assertTrue(read.isHeadingMagnetic());
    }

    /** In a picture whose XMP already holds the heading, both say magnetic. */
    @Test
    public void xmpSaysWhichNorthToo() throws IOException {
        File file = file(ExifFixtures.exifJpeg(false), ".jpg");
        MediaTags tags = MediaTags.open(file);
        assertTrue(tags.setXmp(Xmp.NS_EXIF, "GPSImgDirection", "1000/100"));
        tags.save();
        tags = MediaTags.open(file);
        assertTrue(tags.setHeading(250, true));
        tags.save();

        MediaTags read = MediaTags.open(file);
        assertEquals("M", read.getXmp(Xmp.NS_EXIF, "GPSImgDirectionRef"));
        assertEquals("25000/100", read.getXmp(Xmp.NS_EXIF, "GPSImgDirection"));
        assertTrue(read.isHeadingMagnetic());

        tags = MediaTags.open(file);
        assertTrue(tags.setHeading(250));
        tags.save();
        assertEquals("T", MediaTags.open(file).getXmp(Xmp.NS_EXIF, "GPSImgDirectionRef"));
    }

    /** A video's direction ends in M for magnetic north, and T for true north. */
    @Test
    public void aVideoSaysWhichNorthItsHeadingIsFrom() throws IOException {
        File movie = file(MediaTagsBoxTest.movie(new byte[0]), ".mp4");
        MediaTags tags = MediaTags.open(movie);
        assertTrue(tags.setHeading(-10, true));
        tags.save();

        MediaTags read = MediaTags.open(movie);
        assertEquals(350f, read.getHeading(), 0.01f);
        assertTrue(read.isHeadingMagnetic());
        assertEquals("+350.00M", VideoMetadata.read(movie, VideoMetadata.Tag.DIRECTION_FACING));

        tags = MediaTags.open(movie);
        assertTrue(tags.setHeading(350));
        tags.save();
        assertFalse(MediaTags.open(movie).isHeadingMagnetic());
        assertEquals("+350.00T", VideoMetadata.read(movie, VideoMetadata.Tag.DIRECTION_FACING));
    }

    /** A copy of a picture's fields carries its heading's north, into a picture or a movie. */
    @Test
    public void aCopyCarriesWhichNorth() throws IOException {
        File source = file(ExifFixtures.exifJpeg(false), ".jpg");
        MediaTags tags = MediaTags.open(source);
        assertTrue(tags.setHeading(88, true));
        tags.save();

        File picture = file(ExifFixtures.exifJpeg(false), ".jpg");
        MediaTags copy = MediaTags.open(picture);
        assertTrue(MediaTags.open(source).copyTo(copy));
        copy.save();
        assertEquals(88f, MediaTags.open(picture).getHeading(), 0.01f);
        assertTrue(MediaTags.open(picture).isHeadingMagnetic());

        File movie = file(MediaTagsBoxTest.movie(new byte[0]), ".mp4");
        MediaTags video = MediaTags.open(movie);
        MediaTags.open(source).copyTo(video);
        video.save();
        assertTrue(MediaTags.open(movie).isHeadingMagnetic());
        assertEquals("+88.00M", VideoMetadata.read(movie, VideoMetadata.Tag.DIRECTION_FACING));

        // And a true-north heading stays true north.
        tags = MediaTags.open(source);
        assertTrue(tags.setHeading(88));
        tags.save();
        File again = file(ExifFixtures.exifJpeg(false), ".jpg");
        copy = MediaTags.open(again);
        assertTrue(MediaTags.open(source).copyTo(copy));
        copy.save();
        assertFalse(MediaTags.open(again).isHeadingMagnetic());
    }
}
