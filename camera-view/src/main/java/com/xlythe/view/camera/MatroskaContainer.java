package com.xlythe.view.camera;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import androidx.annotation.VisibleForTesting;
import androidx.annotation.WorkerThread;

import java.io.File;
import java.io.IOException;
import java.security.SecureRandom;
import java.text.ParsePosition;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Date;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.TimeZone;

/**
 * Matroska and WebM: the segment's title, dates and writing application, its tags, an attached
 * cover picture, and the first video track's size, colour and spherical projection. The
 * clusters that hold the frames are skipped by their sizes.
 *
 * <p>The title is the Info's Title; the description, artist, copyright, software and recording
 * date are the segment's own tags, DESCRIPTION, ARTIST, COPYRIGHT, ENCODER and DATE_RECORDED;
 * the cover is an attachment named "cover". Tags that target a track, an edition, a chapter or
 * an attachment describe only that, and are neither read as the file's nor changed. Writing puts
 * the new Info, Tags and Attachments elements where {@link MatroskaWriter} finds room for them,
 * and never moves a cluster. WritingApp, which every file must have, stays when the software is
 * removed, and is then what is read.</p>
 */
final class MatroskaContainer extends MediaContainer {
    /** The EBML header's ID, with its marker bits. */
    static final int ID_EBML = 0x1A45DFA3;
    /** The DocType element's ID, with its marker bits. */
    static final int ID_DOC_TYPE = 0x4282;
    /** The Segment element's ID, with its marker bits. */
    static final int ID_SEGMENT = 0x18538067;
    /** The Info element's ID, with its marker bits. */
    static final int ID_INFO = 0x1549A966;
    /** The Title element's ID, with its marker bits. */
    static final int ID_TITLE = 0x7BA9;
    /** The DateUTC element's ID, with its marker bits. */
    static final int ID_DATE_UTC = 0x4461;
    /** The MuxingApp element's ID, with its marker bits. */
    static final int ID_MUXING_APP = 0x4D80;
    /** The WritingApp element's ID, with its marker bits. */
    static final int ID_WRITING_APP = 0x5741;
    /** The Tracks element's ID, with its marker bits. */
    static final int ID_TRACKS = 0x1654AE6B;
    /** The TrackEntry element's ID, with its marker bits. */
    static final int ID_TRACK_ENTRY = 0xAE;
    /** The TrackType element's ID, with its marker bits. */
    static final int ID_TRACK_TYPE = 0x83;
    /** The Video element's ID, with its marker bits. */
    static final int ID_VIDEO = 0xE0;
    /** The PixelWidth element's ID, with its marker bits. */
    static final int ID_PIXEL_WIDTH = 0xB0;
    /** The PixelHeight element's ID, with its marker bits. */
    static final int ID_PIXEL_HEIGHT = 0xBA;
    /** The StereoMode element's ID, with its marker bits. */
    static final int ID_STEREO_MODE = 0x53B8;
    /** The Colour element's ID, with its marker bits. */
    static final int ID_COLOUR = 0x55B0;
    /** The TransferCharacteristics element's ID, with its marker bits. */
    static final int ID_TRANSFER = 0x55BA;
    /** The Projection element's ID, with its marker bits. */
    static final int ID_PROJECTION = 0x7670;
    /** The ProjectionType element's ID, with its marker bits. */
    static final int ID_PROJECTION_TYPE = 0x7671;
    /** The ProjectionPrivate element's ID, with its marker bits. */
    static final int ID_PROJECTION_PRIVATE = 0x7672;
    /** The PoseYaw element's ID, with its marker bits. */
    static final int ID_POSE_YAW = 0x7673;
    /** The PosePitch element's ID, with its marker bits. */
    static final int ID_POSE_PITCH = 0x7674;
    /** The PoseRoll element's ID, with its marker bits. */
    static final int ID_POSE_ROLL = 0x7675;
    /** The Cluster element's ID, with its marker bits. */
    static final int ID_CLUSTER = 0x1F43B675;
    /** The Tags element's ID, with its marker bits. */
    static final int ID_TAGS = 0x1254C367;
    /** The Tag element's ID, with its marker bits. */
    static final int ID_TAG = 0x7373;
    /** The SimpleTag element's ID, with its marker bits. */
    static final int ID_SIMPLE_TAG = 0x67C8;
    /** The TagName element's ID, with its marker bits. */
    static final int ID_TAG_NAME = 0x45A3;
    /** The TagString element's ID, with its marker bits. */
    static final int ID_TAG_STRING = 0x4487;
    /** The Attachments element's ID, with its marker bits. */
    static final int ID_ATTACHMENTS = 0x1941A469;
    /** The AttachedFile element's ID, with its marker bits. */
    static final int ID_ATTACHED_FILE = 0x61A7;
    /** The FileName element's ID, with its marker bits. */
    static final int ID_FILE_NAME = 0x466E;
    /** The FileMediaType element's ID, with its marker bits. */
    static final int ID_FILE_MEDIA_TYPE = 0x4660;
    /** The FileData element's ID, with its marker bits. */
    static final int ID_FILE_DATA = 0x465C;
    /** The FileUID element's ID, with its marker bits. */
    static final int ID_FILE_UID = 0x46AE;
    /** The Targets element's ID, with its marker bits. */
    static final int ID_TARGETS = 0x63C0;
    /** The TagTrackUID element's ID, with its marker bits. */
    static final int ID_TAG_TRACK_UID = 0x63C5;
    /** The TagEditionUID element's ID, with its marker bits. */
    static final int ID_TAG_EDITION_UID = 0x63C9;
    /** The TagChapterUID element's ID, with its marker bits. */
    static final int ID_TAG_CHAPTER_UID = 0x63C4;
    /** The TagAttachmentUID element's ID, with its marker bits. */
    static final int ID_TAG_ATTACHMENT_UID = 0x63C6;
    /** The MuxingApp and WritingApp a new Info names. */
    private static final String APPLICATION = "CameraView";

    /** The tag a description is kept in. */
    private static final String DESCRIPTION_TAG = "DESCRIPTION";
    /** The tag an older writer may keep a description in. */
    private static final String COMMENT_TAG = "COMMENT";
    /** The tag the author is kept in. */
    private static final String ARTIST_TAG = "ARTIST";
    /** The tag read as the author when there is no artist. */
    private static final String DIRECTOR_TAG = "DIRECTOR";
    /** The tag the copyright is kept in. */
    private static final String COPYRIGHT_TAG = "COPYRIGHT";
    /** The tag the software is kept in. */
    private static final String ENCODER_TAG = "ENCODER";
    /** The tag the recording date is kept in. */
    private static final String DATE_RECORDED_TAG = "DATE_RECORDED";
    /** The tag an older writer may keep a title in, read when the Info has none. */
    private static final String TITLE_TAG = "TITLE";

    /** A track type: video. */
    private static final int TRACK_VIDEO = 1;

    /** A track type: audio. */
    private static final int TRACK_AUDIO = 2;

    /** A projection type: equirectangular. */
    private static final int PROJECTION_EQUIRECTANGULAR = 1;

    /** A projection type: a cube map. */
    private static final int PROJECTION_CUBEMAP = 2;

    /** A projection type: a mesh. */
    private static final int PROJECTION_MESH = 3;

    /** The size of an element whose size is not known: all of its bits set. */
    static final long UNKNOWN_SIZE = -1;

    /** The largest metadata element this reads whole. Clusters are never read. */
    private static final long MAX_ELEMENT = 16 * 1024 * 1024;

    /** Milliseconds from the epoch to 2001-01-01T00:00:00Z, which Matroska dates count from. */
    private static final long MATROSKA_EPOCH_MILLIS = 978307200000L;

    /** What it holds. */
    @MediaTags.Kind
    private final int mKind;

    /** Whether the file can be written. */
    private final boolean mWritable;

    /** The segment's title, as read or as changed since, or null. */
    @Nullable
    private String mTitle;

    /** The program that wrote the file, or null. */
    @Nullable
    private final String mWritingApp;

    /** When the file was written, in milliseconds since the epoch, or -1 once removed. */
    private long mDate;

    /** The segment's tags by upper case name, as read or as changed since. The first wins. */
    @NonNull
    private final Map<String, String> mTags;

    /** The tags changed since the file was read, which a save writes. */
    @NonNull
    private final Set<String> mChangedTags = new LinkedHashSet<>();

    /** Whether the Info has changed since the file was read. */
    private boolean mInfoDirty;

    /** The attached cover picture, as read or as changed since, or null. */
    @Nullable
    private byte[] mCover;

    /** Whether the cover has changed since the file was read. */
    private boolean mCoverDirty;

    /** The first video track's size, or null. */
    @Nullable
    private final int[] mVideoSize;

    /** The first video track's H.273 transfer characteristics, or -1. */
    private final int mTransfer;

    /** The first video track's spherical projection, or null. */
    @Nullable
    private final MediaTags.SphericalVideo mSpherical;

    /** An empty packet, which can never be written. */
    private final Xmp mXmp = Xmp.empty();

    private MatroskaContainer(@NonNull Reader reader, boolean writable) {
        mKind = reader.mHasVideo ? MediaTags.KIND_VIDEO
                : reader.mHasAudio ? MediaTags.KIND_AUDIO : MediaTags.KIND_VIDEO;
        mWritable = writable && reader.mSegmentFound;
        mTitle = reader.mTitle;
        mWritingApp = reader.mWritingApp != null ? reader.mWritingApp : reader.mMuxingApp;
        mDate = reader.mDate;
        mTags = reader.mTags;
        mCover = reader.mCover;
        mVideoSize = reader.mVideoSize;
        mTransfer = reader.mTransfer;
        mSpherical = reader.mSpherical;
    }

    /** Reads a Matroska or WebM file's metadata. */
    @WorkerThread
    @NonNull
    static MatroskaContainer read(@NonNull ByteSource source, boolean writable)
            throws IOException {
        Reader reader = new Reader(source);
        reader.read();
        return new MatroskaContainer(reader, writable);
    }

    @Override
    int format() {
        return MediaTags.FORMAT_MATROSKA;
    }

    @Override
    int kind() {
        return mKind;
    }

    @Override
    boolean keeps(@Field int field) {
        return mWritable && hasNativeHome(field);
    }

    @Override
    boolean hasNativeHome(@Field int field) {
        return field == TITLE || field == DESCRIPTION || field == AUTHOR || field == COPYRIGHT
                || field == SOFTWARE || field == CAPTURE_TIME || field == COVER_ART;
    }

    @Nullable
    @Override
    String text(@Field int field) {
        switch (field) {
            case TITLE:
                return mTitle != null ? mTitle : mTags.get("TITLE");
            case DESCRIPTION:
                return mTags.get("DESCRIPTION") != null ? mTags.get("DESCRIPTION")
                        : mTags.get("COMMENT");
            case AUTHOR:
                return mTags.get("ARTIST") != null ? mTags.get("ARTIST")
                        : mTags.get("DIRECTOR");
            case COPYRIGHT:
                return mTags.get("COPYRIGHT");
            case SOFTWARE:
                return mTags.get("ENCODER") != null ? mTags.get("ENCODER") : mWritingApp;
            default:
                return null;
        }
    }

    @Override
    boolean setText(@Field int field, @Nullable String value) {
        switch (field) {
            case TITLE:
                mTitle = value;
                mInfoDirty = true;
                setTag(TITLE_TAG, null);
                break;
            case DESCRIPTION:
                setTag(DESCRIPTION_TAG, value);
                setTag(COMMENT_TAG, null);
                break;
            case AUTHOR:
                setTag(ARTIST_TAG, value);
                if (value == null) {
                    setTag(DIRECTOR_TAG, null);
                }
                break;
            case COPYRIGHT:
                setTag(COPYRIGHT_TAG, value);
                break;
            case SOFTWARE:
                setTag(ENCODER_TAG, value);
                break;
            default:
                return false;
        }
        markDirty();
        return true;
    }

    /** Stages one of the segment's tags, or its removal. */
    private void setTag(@NonNull String name, @Nullable String value) {
        if (value == null) {
            mTags.remove(name);
        } else {
            mTags.put(name, value);
        }
        mChangedTags.add(name);
    }

    @Override
    long captureTime() {
        long recorded = parseDate(mTags.get(DATE_RECORDED_TAG));
        return recorded != -1 ? recorded : mDate;
    }

    /**
     * {@inheritDoc}
     *
     * <p>DATE_RECORDED holds it in UTC, as Matroska's tags do. Removing it removes the date the
     * Info says the file was written, which would be read in its place.</p>
     */
    @Override
    void setCaptureTime(long millis) {
        if (millis < 0) {
            setTag(DATE_RECORDED_TAG, null);
            if (mDate != -1) {
                mDate = -1;
                mInfoDirty = true;
            }
        } else {
            SimpleDateFormat format = new SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.US);
            format.setTimeZone(TimeZone.getTimeZone("UTC"));
            setTag(DATE_RECORDED_TAG, format.format(new Date(millis)));
        }
        markDirty();
    }

    @Nullable
    @Override
    byte[] coverArt() {
        return mCover == null ? null : mCover.clone();
    }

    /** {@inheritDoc} A JPEG or PNG, attached as "cover.jpg" or "cover.png". */
    @Override
    boolean setCoverArt(@Nullable byte[] image) {
        if (image != null && mimeOf(image) == null) {
            return false;
        }
        mCover = image;
        mCoverDirty = true;
        markDirty();
        return true;
    }

    /** The type of an encoded picture, if it is a JPEG or PNG, or null. */
    @Nullable
    private static String mimeOf(@NonNull byte[] image) {
        if (image.length > 3 && Bytes.u8(image, 0) == 0xFF && Bytes.u8(image, 1) == 0xD8) {
            return "image/jpeg";
        }
        return Bytes.startsWith(image, 0, PngContainer.SIGNATURE) ? "image/png" : null;
    }

    @Override
    int videoTransfer() {
        return Mp4Container.transferOf(mTransfer);
    }

    @Nullable
    @Override
    MediaTags.SphericalVideo sphericalVideo() {
        return mSpherical;
    }

    @Nullable
    @Override
    int[] videoSize() {
        return mVideoSize == null ? null : mVideoSize.clone();
    }

    @NonNull
    @Override
    Xmp xmp() {
        return mXmp;
    }

    @Override
    int maxXmpBytes() {
        return NO_XMP;
    }

    @Override
    void save(@NonNull File file) throws IOException {
        if (!mWritable) {
            throw new IOException("This Matroska file cannot be written");
        }
        Map<Integer, byte[]> replacements = new LinkedHashMap<>();
        try (ByteSource source = ByteSource.of(file)) {
            MatroskaWriter.Layout layout = MatroskaWriter.layout(source);
            if (mInfoDirty) {
                replacements.put(ID_INFO, info(contents(source, layout, ID_INFO)));
            }
            if (!mChangedTags.isEmpty()) {
                replacements.put(ID_TAGS, tags(contents(source, layout, ID_TAGS)));
            }
            if (mCoverDirty) {
                replacements.put(ID_ATTACHMENTS,
                        attachments(contents(source, layout, ID_ATTACHMENTS)));
            }
        }
        MatroskaWriter.write(file, replacements);
        saved();
    }

    /** The first top-level element of an ID, whole, or null if the segment has none. */
    @WorkerThread
    @Nullable
    private static byte[] contents(@NonNull ByteSource source,
            @NonNull MatroskaWriter.Layout layout, int id) throws IOException {
        MatroskaWriter.Element element = layout.first(id);
        if (element == null || element.end - element.start > MAX_ELEMENT) {
            return null;
        }
        return source.bytes(element.start, element.end - element.start);
    }

    /** The children of an element held whole, but for any CRC-32 or Void. */
    @NonNull
    private static List<byte[]> keptChildren(@Nullable byte[] element) {
        List<byte[]> kept = new ArrayList<>();
        Header header = element == null ? null : header(element, 0, element.length);
        if (header == null) {
            return kept;
        }
        for (Header child : children(element, header)) {
            if (child.id != MatroskaWriter.ID_CRC32 && child.id != MatroskaWriter.ID_VOID) {
                kept.add(whole(element, child));
            }
        }
        return kept;
    }

    /** An element's bytes, header and all. */
    @NonNull
    private static byte[] whole(@NonNull byte[] data, @NonNull Header element) {
        int start = (int) element.start;
        return Arrays.copyOfRange(data, start, (int) (element.data + element.size));
    }

    /** The Info with the title as it is now, and without the date if that was removed. */
    @NonNull
    private byte[] info(@Nullable byte[] old) {
        List<byte[]> children = new ArrayList<>();
        boolean apps = false;
        for (byte[] child : keptChildren(old)) {
            int id = idOf(child);
            if (id == ID_TITLE || (id == ID_DATE_UTC && mDate == -1)) {
                continue;
            }
            apps |= id == ID_MUXING_APP || id == ID_WRITING_APP;
            children.add(child);
        }
        if (!apps) {
            children.add(MatroskaWriter.text(ID_MUXING_APP, APPLICATION));
            children.add(MatroskaWriter.text(ID_WRITING_APP, APPLICATION));
        }
        if (mTitle != null) {
            children.add(MatroskaWriter.text(ID_TITLE, mTitle));
        }
        return MatroskaWriter.element(ID_INFO, children.toArray(new byte[0][]));
    }

    /**
     * The Tags with the changed tags taken out of the segment's own and written in a Tag of
     * their own, first, so they are what is read; or nothing if no tags are left.
     */
    @NonNull
    private byte[] tags(@Nullable byte[] old) {
        List<byte[]> simple = new ArrayList<>();
        for (String name : mChangedTags) {
            String value = mTags.get(name);
            if (value != null) {
                simple.add(MatroskaWriter.element(ID_SIMPLE_TAG,
                        MatroskaWriter.text(ID_TAG_NAME, name),
                        MatroskaWriter.text(ID_TAG_STRING, value)));
            }
        }
        List<byte[]> tags = new ArrayList<>();
        if (!simple.isEmpty()) {
            simple.add(0, MatroskaWriter.element(ID_TARGETS));
            tags.add(MatroskaWriter.element(ID_TAG, simple.toArray(new byte[0][])));
        }
        for (byte[] tag : keptChildren(old)) {
            if (idOf(tag) != ID_TAG || !isSegmentTag(tag)) {
                tags.add(tag);
                continue;
            }
            List<byte[]> kept = new ArrayList<>();
            boolean anySimple = false;
            for (byte[] child : keptChildren(tag)) {
                if (idOf(child) == ID_SIMPLE_TAG) {
                    String name = tagName(child);
                    if (name != null && mChangedTags.contains(name.toUpperCase(Locale.US))) {
                        continue;
                    }
                    anySimple = true;
                }
                kept.add(child);
            }
            if (anySimple) {
                tags.add(MatroskaWriter.element(ID_TAG, kept.toArray(new byte[0][])));
            }
        }
        return tags.isEmpty() ? new byte[0]
                : MatroskaWriter.element(ID_TAGS, tags.toArray(new byte[0][]));
    }

    /**
     * The Attachments without the pictures read as the cover, and with the new cover; or
     * nothing if no attachments are left.
     */
    @NonNull
    private byte[] attachments(@Nullable byte[] old) {
        List<byte[]> files = new ArrayList<>();
        List<byte[]> pictures = new ArrayList<>();
        boolean named = false;
        for (byte[] file : keptChildren(old)) {
            if (idOf(file) != ID_ATTACHED_FILE) {
                files.add(file);
                continue;
            }
            String name = null;
            String type = null;
            for (byte[] child : keptChildren(file)) {
                Header header = header(child, 0, child.length);
                if (header == null) {
                    continue;
                }
                if (header.id == ID_FILE_NAME) {
                    name = string(child, header);
                } else if (header.id == ID_FILE_MEDIA_TYPE) {
                    type = string(child, header);
                }
            }
            if (type != null && type.startsWith("image/")) {
                boolean cover = name != null && name.toLowerCase(Locale.US).startsWith("cover");
                if (cover && !named) {
                    // Only the pictures named as the cover are read as it now.
                    files.addAll(pictures);
                    pictures.clear();
                    named = true;
                }
                if (cover || !named) {
                    pictures.add(file);
                    continue;
                }
            }
            files.add(file);
        }
        if (!named && pictures.size() > 1) {
            // Without one named as the cover, the first picture is read as it.
            files.addAll(pictures.subList(1, pictures.size()));
        }
        if (mCover != null) {
            String mime = mimeOf(mCover);
            long uid = new SecureRandom().nextLong() & Long.MAX_VALUE;
            files.add(MatroskaWriter.element(ID_ATTACHED_FILE,
                    MatroskaWriter.text(ID_FILE_NAME, "image/png".equals(mime) ? "cover.png"
                            : "cover.jpg"),
                    MatroskaWriter.text(ID_FILE_MEDIA_TYPE, mime),
                    MatroskaWriter.element(ID_FILE_DATA, mCover),
                    MatroskaWriter.unsigned(ID_FILE_UID, uid == 0 ? 1 : uid)));
        }
        return files.isEmpty() ? new byte[0]
                : MatroskaWriter.element(ID_ATTACHMENTS, files.toArray(new byte[0][]));
    }

    /** The ID of an element held whole. */
    private static int idOf(@NonNull byte[] element) {
        Header header = header(element, 0, element.length);
        return header == null ? -1 : header.id;
    }

    /** A SimpleTag's name, or null. */
    @Nullable
    private static String tagName(@NonNull byte[] simpleTag) {
        Header header = header(simpleTag, 0, simpleTag.length);
        if (header == null) {
            return null;
        }
        for (Header child : children(simpleTag, header)) {
            if (child.id == ID_TAG_NAME) {
                return string(simpleTag, child);
            }
        }
        return null;
    }

    /** Whether a Tag describes the whole segment, targeting no track, edition or chapter. */
    private static boolean isSegmentTag(@NonNull byte[] tag) {
        Header header = header(tag, 0, tag.length);
        return header != null && isSegmentTag(tag, header);
    }

    /** Whether a Tag in some data describes the whole segment. */
    static boolean isSegmentTag(@NonNull byte[] data, @NonNull Header tag) {
        for (Header child : children(data, tag)) {
            if (child.id != ID_TARGETS) {
                continue;
            }
            for (Header target : children(data, child)) {
                if ((target.id == ID_TAG_TRACK_UID || target.id == ID_TAG_EDITION_UID
                        || target.id == ID_TAG_CHAPTER_UID || target.id == ID_TAG_ATTACHMENT_UID)
                        && unsigned(data, target) != 0) {
                    return false;
                }
            }
        }
        return true;
    }

    /**
     * A tag's date, as Matroska writes one: "2016-03-12 10:20:30" and shorter forms, in UTC
     * unless it says otherwise. Returns -1 for null or anything else.
     */
    @VisibleForTesting
    static long parseDate(@Nullable String text) {
        if (text == null) {
            return -1;
        }
        // The longest form first, so a date with a time keeps its time.
        String[] patterns = {"yyyy-MM-dd HH:mm:ss", "yyyy-MM-dd'T'HH:mm:ss", "yyyy-MM-dd HH:mm",
                "yyyy-MM-dd", "yyyy-MM", "yyyy"};
        for (String pattern : patterns) {
            SimpleDateFormat format = new SimpleDateFormat(pattern, Locale.US);
            format.setTimeZone(TimeZone.getTimeZone("UTC"));
            format.setLenient(false);
            Date date = format.parse(text.trim(), new ParsePosition(0));
            if (date != null) {
                return date.getTime();
            }
        }
        return -1;
    }

    /** Walks the elements once, keeping what the container answers with. */
    private static final class Reader {
        /** The file. */
        @NonNull
        private final ByteSource mSource;

        /** Whether a segment was found. */
        boolean mSegmentFound;

        /** Whether a video track was found. */
        boolean mHasVideo;

        /** Whether an audio track was found. */
        boolean mHasAudio;

        /** The segment's title. */
        @Nullable
        String mTitle;

        /** The application that wrote the file. */
        @Nullable
        String mWritingApp;

        /** The library that muxed it. */
        @Nullable
        String mMuxingApp;

        /** When it was written, or -1. */
        long mDate = -1;

        /** The tags by name. */
        @NonNull
        final Map<String, String> mTags = new HashMap<>();

        /** The cover picture. */
        @Nullable
        byte[] mCover;

        /** The first video track's size. */
        @Nullable
        int[] mVideoSize;

        /** The first video track's transfer characteristics. */
        int mTransfer = -1;

        /** The first video track's projection. */
        @Nullable
        MediaTags.SphericalVideo mSpherical;

        Reader(@NonNull ByteSource source) {
            mSource = source;
        }

        void read() throws IOException {
            long length = mSource.length();
            long at = 0;
            while (at < length) {
                Header header = header(mSource, at);
                if (header == null) {
                    return;
                }
                if (header.id == ID_SEGMENT) {
                    mSegmentFound = true;
                    long end = header.size == UNKNOWN_SIZE ? length
                            : Math.min(length, header.data + header.size);
                    readSegment(header.data, end);
                    return;
                }
                if (header.size == UNKNOWN_SIZE) {
                    return;
                }
                at = header.data + header.size;
            }
        }

        private void readSegment(long start, long end) throws IOException {
            long at = start;
            while (at < end) {
                Header header = header(mSource, at);
                if (header == null || header.size == UNKNOWN_SIZE) {
                    // A cluster of unknown size has no end to skip to.
                    return;
                }
                if (header.size <= MAX_ELEMENT && header.data + header.size <= end) {
                    switch (header.id) {
                        case ID_INFO:
                            readInfo(element(header));
                            break;
                        case ID_TRACKS:
                            readTracks(element(header));
                            break;
                        case ID_TAGS:
                            readTags(element(header));
                            break;
                        case ID_ATTACHMENTS:
                            readAttachments(element(header));
                            break;
                        default:
                            break;
                    }
                }
                at = header.data + header.size;
            }
        }

        @NonNull
        private byte[] element(@NonNull Header header) throws IOException {
            return mSource.bytes(header.data, header.size);
        }

        private void readInfo(@NonNull byte[] info) {
            for (Header child : children(info, 0, info.length)) {
                switch (child.id) {
                    case ID_TITLE:
                        mTitle = string(info, child);
                        break;
                    case ID_WRITING_APP:
                        mWritingApp = string(info, child);
                        break;
                    case ID_MUXING_APP:
                        mMuxingApp = string(info, child);
                        break;
                    case ID_DATE_UTC:
                        if (child.size == 8) {
                            mDate = MATROSKA_EPOCH_MILLIS
                                    + signed(info, child) / 1_000_000L;
                        }
                        break;
                    default:
                        break;
                }
            }
        }

        private void readTracks(@NonNull byte[] tracks) {
            for (Header entry : children(tracks, 0, tracks.length)) {
                if (entry.id != ID_TRACK_ENTRY) {
                    continue;
                }
                long type = 0;
                Header video = null;
                for (Header child : children(tracks, entry)) {
                    if (child.id == ID_TRACK_TYPE) {
                        type = unsigned(tracks, child);
                    } else if (child.id == ID_VIDEO) {
                        video = child;
                    }
                }
                if (type == TRACK_AUDIO) {
                    mHasAudio = true;
                } else if (type == TRACK_VIDEO && !mHasVideo) {
                    mHasVideo = true;
                    if (video != null) {
                        readVideo(tracks, video);
                    }
                }
            }
        }

        private void readVideo(@NonNull byte[] data, @NonNull Header video) {
            long width = 0;
            long height = 0;
            int stereo = MediaTags.SphericalVideo.STEREO_MONO;
            Header projection = null;
            for (Header child : children(data, video)) {
                switch (child.id) {
                    case ID_PIXEL_WIDTH:
                        width = unsigned(data, child);
                        break;
                    case ID_PIXEL_HEIGHT:
                        height = unsigned(data, child);
                        break;
                    case ID_STEREO_MODE:
                        stereo = stereoOf(unsigned(data, child));
                        break;
                    case ID_COLOUR:
                        for (Header colour : children(data, child)) {
                            if (colour.id == ID_TRANSFER) {
                                mTransfer = (int) unsigned(data, colour);
                            }
                        }
                        break;
                    case ID_PROJECTION:
                        projection = child;
                        break;
                    default:
                        break;
                }
            }
            if (width > 0 && height > 0 && width < Integer.MAX_VALUE
                    && height < Integer.MAX_VALUE) {
                mVideoSize = new int[] {(int) width, (int) height};
            }
            if (projection != null) {
                mSpherical = projection(data, projection, stereo);
            }
        }

        /** The spherical video a Projection element describes, or null for a flat one. */
        @Nullable
        private static MediaTags.SphericalVideo projection(@NonNull byte[] data,
                @NonNull Header projection, int stereo) {
            long type = 0;
            float yaw = 0;
            float pitch = 0;
            float roll = 0;
            double[] crop = {0, 0, 0, 0};
            for (Header child : children(data, projection)) {
                switch (child.id) {
                    case ID_PROJECTION_TYPE:
                        type = unsigned(data, child);
                        break;
                    case ID_POSE_YAW:
                        yaw = (float) real(data, child);
                        break;
                    case ID_POSE_PITCH:
                        pitch = (float) real(data, child);
                        break;
                    case ID_POSE_ROLL:
                        roll = (float) real(data, child);
                        break;
                    case ID_PROJECTION_PRIVATE:
                        // For equirectangular: version and flags, then the four bounds.
                        if (child.size >= 20) {
                            int at = (int) child.data + 4;
                            for (int i = 0; i < 4; i++) {
                                crop[i] = Bytes.u32(data, at + i * 4) / 4294967296.0;
                            }
                        }
                        break;
                    default:
                        break;
                }
            }
            int kind;
            if (type == PROJECTION_EQUIRECTANGULAR) {
                kind = MediaTags.SphericalVideo.PROJECTION_EQUIRECTANGULAR;
            } else if (type == PROJECTION_CUBEMAP) {
                kind = MediaTags.SphericalVideo.PROJECTION_CUBEMAP;
            } else if (type == PROJECTION_MESH) {
                kind = MediaTags.SphericalVideo.PROJECTION_MESH;
            } else {
                return null;
            }
            return new MediaTags.SphericalVideo(kind, stereo, yaw, pitch, roll, crop[0], crop[1],
                    crop[2], crop[3]);
        }

        private void readTags(@NonNull byte[] tags) {
            for (Header tag : children(tags, 0, tags.length)) {
                if (tag.id != ID_TAG || !isSegmentTag(tags, tag)) {
                    continue;
                }
                for (Header simple : children(tags, tag)) {
                    if (simple.id == ID_SIMPLE_TAG) {
                        readSimpleTag(tags, simple);
                    }
                }
            }
        }

        private void readSimpleTag(@NonNull byte[] data, @NonNull Header simple) {
            String name = null;
            String value = null;
            for (Header child : children(data, simple)) {
                if (child.id == ID_TAG_NAME) {
                    name = string(data, child);
                } else if (child.id == ID_TAG_STRING) {
                    value = string(data, child);
                } else if (child.id == ID_SIMPLE_TAG) {
                    readSimpleTag(data, child);
                }
            }
            if (name != null && value != null && !value.isEmpty()) {
                String key = name.toUpperCase(Locale.US);
                if (!mTags.containsKey(key)) {
                    mTags.put(key, value);
                }
            }
        }

        private void readAttachments(@NonNull byte[] attachments) {
            for (Header file : children(attachments, 0, attachments.length)) {
                if (file.id != ID_ATTACHED_FILE) {
                    continue;
                }
                String name = null;
                String type = null;
                Header data = null;
                for (Header child : children(attachments, file)) {
                    if (child.id == ID_FILE_NAME) {
                        name = string(attachments, child);
                    } else if (child.id == ID_FILE_MEDIA_TYPE) {
                        type = string(attachments, child);
                    } else if (child.id == ID_FILE_DATA) {
                        data = child;
                    }
                }
                boolean picture = type != null && type.startsWith("image/");
                boolean cover = name != null && name.toLowerCase(Locale.US).startsWith("cover");
                if (data != null && picture && (cover || mCover == null)) {
                    mCover = new byte[(int) data.size];
                    System.arraycopy(attachments, (int) data.data, mCover, 0, mCover.length);
                }
            }
        }

        private static int stereoOf(long mode) {
            if (mode == 1 || mode == 11) {
                return MediaTags.SphericalVideo.STEREO_LEFT_RIGHT;
            }
            if (mode == 2 || mode == 3) {
                return MediaTags.SphericalVideo.STEREO_TOP_BOTTOM;
            }
            return MediaTags.SphericalVideo.STEREO_MONO;
        }
    }

    /** An element's ID, where it and its data start, and how long the data is. */
    @VisibleForTesting
    static final class Header {
        /** The ID, with its marker bits. */
        final int id;

        /** Where the element starts. */
        final long start;

        /** Where the data starts. */
        final long data;

        /** How long the data is, or {@link #UNKNOWN_SIZE}. */
        final long size;

        Header(int id, long start, long data, long size) {
            this.id = id;
            this.start = start;
            this.data = data;
            this.size = size;
        }
    }

    /** The element header at a place in the file, or null if none can be read there. */
    @Nullable
    @WorkerThread
    static Header header(@NonNull ByteSource source, long at) throws IOException {
        byte[] bytes = source.bytesUpTo(at, 12);
        Header header = header(bytes, 0, bytes.length);
        return header == null ? null
                : new Header(header.id, at, at + header.data, header.size);
    }

    /** The element header at a place in memory, or null if none can be read there. */
    @Nullable
    @VisibleForTesting
    static Header header(@NonNull byte[] data, int at, int end) {
        if (at >= end) {
            return null;
        }
        int first = Bytes.u8(data, at);
        int idLength = Integer.numberOfLeadingZeros(first) - 23;
        if (first == 0 || idLength > 4 || at + idLength >= end) {
            return null;
        }
        int id = 0;
        for (int i = 0; i < idLength; i++) {
            id = (id << 8) | Bytes.u8(data, at + i);
        }
        int sizeAt = at + idLength;
        int marker = Bytes.u8(data, sizeAt);
        int sizeLength = Integer.numberOfLeadingZeros(marker) - 23;
        if (marker == 0 || sizeAt + sizeLength > end) {
            return null;
        }
        long size = marker & (0xFF >> sizeLength);
        boolean unknown = size == (0xFF >> sizeLength);
        for (int i = 1; i < sizeLength; i++) {
            int b = Bytes.u8(data, sizeAt + i);
            size = (size << 8) | b;
            unknown &= b == 0xFF;
        }
        return new Header(id, at, sizeAt + sizeLength, unknown ? UNKNOWN_SIZE : size);
    }

    /** The elements inside one, skipping any that run past it. */
    @NonNull
    static Iterable<Header> children(@NonNull byte[] data, @NonNull Header parent) {
        return children(data, (int) parent.data, (int) (parent.data + parent.size));
    }

    /** The elements between two places, stopping at one that cannot be read. */
    @NonNull
    private static Iterable<Header> children(@NonNull byte[] data, int start, int end) {
        List<Header> children = new ArrayList<>();
        int at = start;
        while (at < end) {
            Header header = header(data, at, end);
            if (header == null || header.size == UNKNOWN_SIZE
                    || header.data + header.size > end) {
                break;
            }
            children.add(header);
            at = (int) (header.data + header.size);
        }
        return children;
    }

    static long unsigned(@NonNull byte[] data, @NonNull Header element) {
        long value = 0;
        for (int i = 0; i < element.size && i < 8; i++) {
            value = (value << 8) | Bytes.u8(data, (int) element.data + i);
        }
        return value;
    }

    private static long signed(@NonNull byte[] data, @NonNull Header element) {
        long value = unsigned(data, element);
        int bits = (int) Math.min(8, element.size) * 8;
        return bits == 0 || bits == 64 ? value : (value << (64 - bits)) >> (64 - bits);
    }

    private static double real(@NonNull byte[] data, @NonNull Header element) {
        long bits = unsigned(data, element);
        if (element.size == 4) {
            return Float.intBitsToFloat((int) bits);
        }
        return element.size == 8 ? Double.longBitsToDouble(bits) : 0;
    }

    @NonNull
    private static String string(@NonNull byte[] data, @NonNull Header element) {
        int end = (int) (element.data + element.size);
        int stop = (int) element.data;
        while (stop < end && data[stop] != 0) {
            stop++;
        }
        return new String(data, (int) element.data, stop - (int) element.data,
                Bytes.UTF_8);
    }
}
