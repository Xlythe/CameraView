package com.xlythe.view.camera;

import static com.xlythe.view.camera.MediaFixtures.box;
import static com.xlythe.view.camera.MediaFixtures.fullBox;
import static com.xlythe.view.camera.MediaFixtures.u32;
import static com.xlythe.view.camera.MediaFixtures.xmp;

import java.util.Arrays;
import java.util.List;

/** Media files for tests outside this package, such as the viewers'. */
public final class MediaTestFiles {
    private MediaTestFiles() {}

    /**
     * Stands a fake in for the JPEG XL add-on, which decodes every picture as four coloured
     * quarters, or goes back to looking for the real one, which unit tests never find.
     */
    public static void useFakeJpegXl(boolean fake) {
        JpegXl.setCodecForTesting(fake ? FakeJxlCodec.class : null);
    }

    /** Stands in a fake for an add-on from before it developed raws, which only decodes. */
    public static void useOldFakeJpegXl() {
        JpegXl.setCodecForTesting(OldFakeJxlCodec.class);
    }

    /** Stands in a fake for an add-on that renders a camera profile's look. */
    public static void useLookFakeJpegXl() {
        JpegXl.setCodecForTesting(LookFakeJxlCodec.class);
    }

    /** Stands in a fake for an add-on that develops linear raws but doesn't demosaic. */
    public static void useLinearOnlyFakeJpegXl() {
        JpegXl.setCodecForTesting(LinearOnlyFakeJxlCodec.class);
    }

    /** A movie with one video track. */
    public static byte[] movie() {
        return MediaTagsBoxTest.movie(new byte[0]);
    }

    /** A movie with version 2 spherical metadata: equirectangular, top and bottom. */
    public static byte[] sphericalMovie() {
        byte[] prhd = fullBox("prhd", 0, 0, u32(0), u32(0), u32(0));
        byte[] equi = fullBox("equi", 0, 0, u32(0), u32(0), u32(0), u32(0));
        byte[] sv3d = box("sv3d", box("proj", prhd, equi));
        byte[] st3d = fullBox("st3d", 0, 0, new byte[] {1});
        return MediaTagsBoxTest.movie(new byte[0], sv3d, st3d);
    }

    /** An MP3 with a title, and a cover picture unless null. */
    public static byte[] mp3WithCover(byte[] cover) {
        Id3Container.Frame title = MediaFixtures.textFrame("TIT2", "Song");
        byte[] tag = cover == null ? MediaFixtures.id3(3, 0, title)
                : MediaFixtures.id3(3, 0, title, new Id3Container.Frame("APIC", 0,
                MediaFixtures.concat(new byte[] {0}, MediaFixtures.ascii("image/jpeg"),
                        new byte[] {0, 3, 0}, cover)));
        return MediaFixtures.concat(tag, MediaFixtures.mp3Frames());
    }

    /** An MP4 of a size that is only an ftyp and padding. */
    public static byte[] mp4Clip(int size) {
        return MediaTagsFixtures.mp4Clip(size);
    }

    /** A motion photo's XMP for a clip of a length at the end of the file. */
    public static String motionPhotoXmp(long videoLength) {
        return MediaTagsFixtures.motionPhotoXmp(videoLength, 0, false);
    }

    /** A picture whose Ultra HDR gain map is there, located by MPF. */
    public static byte[] gainMapJpeg() {
        return MediaTagsFixtures.gainMapJpeg(xmp("xmlns:hdrgm=\"" + Xmp.NS_HDR_GAIN_MAP + "\"",
                "hdrgm:Version=\"1.0\""), null, false);
    }

    /** A JPEG with an XMP segment put in straight after its start. */
    public static byte[] withXmp(byte[] jpeg, String packet) {
        return Bytes.concat(new byte[] {jpeg[0], jpeg[1]}, MediaFixtures.xmpSegment(packet),
                Arrays.copyOfRange(jpeg, 2, jpeg.length));
    }

    /** A motion photo's XMP with the time the still shows. */
    public static String motionPhotoXmpWithTime(long videoLength) {
        return MediaTagsFixtures.motionPhotoXmp(videoLength, 0, true);
    }

    /** Samsung's trailer around a motion photo's clip. */
    public static byte[] samsungTrailer(byte[] video) {
        return MediaTagsFixtures.samsungTrailer(video);
    }

    /** A packet holding the given photo sphere metadata. */
    public static String panoramaXmp(MediaTags.Panorama panorama) {
        Xmp xmp = Xmp.empty();
        panorama.writeTo(xmp);
        return new String(xmp.toBytes(), Bytes.UTF_8);
    }

    /**
     * A picture whose Ultra HDR gain map is there, located by MPF, built around real pictures so
     * that a view can decode and show it.
     */
    public static byte[] gainMapJpeg(byte[] primary, byte[] gainMap) {
        return MediaTagsFixtures.gainMapJpeg(primary, gainMap,
                xmp("xmlns:hdrgm=\"" + Xmp.NS_HDR_GAIN_MAP + "\"", "hdrgm:Version=\"1.0\""));
    }

    public static byte[] concat(byte[]... parts) {
        return Bytes.concat(parts);
    }

    /**
     * An MP4 with boxes of some types in its video sample entry turned into free boxes, as a
     * muxer that does not write them leaves the file: every size and offset stays as it was.
     */
    public static byte[] withoutVideoBoxes(byte[] mp4, String... types) {
        byte[] out = mp4.clone();
        for (IsoBoxes.Box top : IsoBoxes.children(out, 0, out.length)) {
            if ("moov".equals(top.type)) {
                freeIn(out, top, 0, Arrays.asList(types));
            }
        }
        return out;
    }

    /** Turns boxes of some types into free boxes, down the path to sample entries. */
    private static void freeIn(byte[] data, IsoBoxes.Box box, int skip,
            List<String> types) {
        for (IsoBoxes.Box child : IsoBoxes.children(data, box, skip)) {
            if (types.contains(child.type)) {
                System.arraycopy(Bytes.fourCc("free"), 0, data, (int) child.offset + 4, 4);
            } else if ("stsd".equals(child.type)) {
                freeIn(data, child, 8, types);
            } else if (box.type.equals("stsd")) {
                // A sample entry, whose own fields come before its boxes.
                freeIn(data, child, 78, types);
            } else if (Arrays.asList("trak", "mdia", "minf", "stbl")
                    .contains(child.type)) {
                freeIn(data, child, 0, types);
            }
        }
    }
}
