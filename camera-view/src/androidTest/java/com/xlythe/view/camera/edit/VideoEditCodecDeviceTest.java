package com.xlythe.view.camera.edit;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertTrue;
import static org.junit.Assume.assumeTrue;

import android.content.Context;
import android.media.MediaCodecInfo;
import android.media.MediaCodecList;
import android.media.MediaExtractor;
import android.media.MediaFormat;
import android.util.Log;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import androidx.test.ext.junit.runners.AndroidJUnit4;
import androidx.test.filters.SdkSuppress;
import androidx.test.platform.app.InstrumentationRegistry;

import com.xlythe.view.camera.CameraView;
import com.xlythe.view.camera.VideoFormats;

import org.junit.Assume;
import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;

import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.ByteBuffer;
import java.util.Arrays;
import java.util.Locale;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

/**
 * An export's codec and bit rate through the device's own decoder and encoders: a recording the
 * device wrote itself, in H.264 or HEVC, or the AV1 asset where it decodes neither in this process,
 * is exported in another codec, at a low bit rate and a high one, and in a codec the device has no
 * encoder for. The written file's video track is read back, and the listener has to name the
 * codec that track is in. The bit rates are written from a recording of noise, which no encoder
 * can squeeze below its rate.
 *
 * <p>The exports are kept in the app's external files, under {@code codecs}.</p>
 */
@RunWith(AndroidJUnit4.class)
@SdkSuppress(minSdkVersion = 23)
public final class VideoEditCodecDeviceTest {
    private static final String TAG = "VideoEditCodecs";

    /** The recording's size, frame rate and length, as the keyframe test writes one. */
    private static final int WIDTH = 640;
    private static final int HEIGHT = 360;
    private static final int FPS = 30;
    private static final int FRAMES = 4 * FPS;

    /** How long an export may take on a slow emulator. */
    private static final long EXPORT_TIMEOUT_SECONDS = 300;

    /** The test's context, whose files hold the recording and the exports. */
    private Context mContext;
    /** Where the exports are kept, to pull from the device. */
    private File mKept;

    @Before
    public void setUp() {
        mContext = InstrumentationRegistry.getInstrumentation().getTargetContext();
        mKept = new File(mContext.getExternalFilesDir(null), "codecs");
        assertTrue(mKept.isDirectory() || mKept.mkdirs());
    }

    /**
     * A recording exported in the other of H.264 and HEVC is written in that codec, every frame
     * kept, and the listener says so.
     */
    @Test
    public void aRecordingIsReencodedInAnotherCodec() throws Exception {
        Recording recording = anyDecodableRecording(false);
        CameraView.VideoCodec target = recording.codec == CameraView.VideoCodec.H264
                ? CameraView.VideoCodec.HEVC : CameraView.VideoCodec.H264;
        assumeTrue("no " + target + " encoder", hasEncoder(VideoFormats.mimeType(target)));

        Exported exported = export(recording.file, new VideoEdits.Builder()
                .setVideoCodec(target)
                .build(), "reencoded-" + target + ".mp4");

        Track track = Track.read(exported.file);
        Log.i(TAG, String.format(Locale.US, "%s to %s: written as %s, reported %s, %d frames",
                recording.codec, target, track.mime, exported.codec, track.frames));
        assertEquals(VideoFormats.mimeType(target), track.mime);
        assertEquals(target, exported.codec);
        assertEquals("every frame is kept", FRAMES, track.frames);
    }

    /**
     * A bit rate re-encodes even a plain copy, so the frames written are not the recording's,
     * and the written video's rate follows it: on a recording of noise, which no encoder can
     * squeeze below its rate, a low rate makes a file a fraction of a high one's, near what was
     * asked.
     */
    @Test
    public void aBitRateIsWrittenAt() throws Exception {
        Recording recording = anyDecodableRecording(true);
        Track original = Track.read(recording.file);

        Exported low = export(recording.file, new VideoEdits.Builder()
                .setVideoBitRate(500_000).build(), "low.mp4");
        Exported high = export(recording.file, new VideoEdits.Builder()
                .setVideoBitRate(6_000_000).build(), "high.mp4");

        Track lowTrack = Track.read(low.file);
        Track highTrack = Track.read(high.file);
        Log.i(TAG, String.format(Locale.US, "%s%s recording at %d bps: at 0.5 Mbps %d bps in %s;"
                        + " at 6 Mbps %d bps in %s", recording.noisy ? "noisy " : "",
                recording.codec, original.bitRate(), lowTrack.bitRate(), lowTrack.mime,
                highTrack.bitRate(), highTrack.mime));
        assertEquals("the codec is kept", VideoFormats.mimeType(recording.codec), lowTrack.mime);
        assertEquals(recording.codec, low.codec);
        assertFalse("the low rate re-encoded the frames",
                Arrays.equals(original.firstFrame, lowTrack.firstFrame));
        assertFalse("the high rate re-encoded the frames",
                Arrays.equals(original.firstFrame, highTrack.firstFrame));
        assertTrue("the low rate is near what was asked: " + lowTrack.bitRate(),
                lowTrack.bitRate() < 1_000_000);
        Assume.assumeTrue("the recording is the plain asset, which needs few bits at any rate",
                recording.noisy);
        assertTrue("the high rate is well above the low: " + highTrack.bitRate(),
                highTrack.bitRate() > 3 * lowTrack.bitRate());
    }

    /**
     * Asked for AV1 where the device has no AV1 encoder, the export is written in a codec it has,
     * and the listener names that one.
     */
    @Test
    public void aCodecWithNoEncoderFallsBackAndSaysSo() throws Exception {
        assumeTrue("this device has an AV1 encoder",
                !hasEncoder(VideoFormats.mimeType(CameraView.VideoCodec.AV1)));
        Recording recording = anyDecodableRecording(false);

        Exported exported = export(recording.file, new VideoEdits.Builder()
                .setVideoCodec(CameraView.VideoCodec.AV1)
                .setVideoBitRate(2_000_000)
                .build(), "fallback.mp4");

        Track track = Track.read(exported.file);
        Log.i(TAG, "AV1 asked of a device without its encoder: written as " + track.mime
                + ", reported " + exported.codec);
        assertNotNull("a codec is named", exported.codec);
        assertEquals(VideoFormats.mimeType(exported.codec), track.mime);
    }

    /**
     * A recording the device decodes: H.264, else HEVC, written by its own encoder, noisy if
     * asked; else the AV1 asset, which is plain.
     */
    @NonNull
    private Recording anyDecodableRecording(boolean noisy) throws IOException {
        for (CameraView.VideoCodec codec : new CameraView.VideoCodec[] {
                CameraView.VideoCodec.H264, CameraView.VideoCodec.HEVC}) {
            File file = new File(mContext.getCacheDir(), "codec-" + codec + ".mp4");
            String mime = VideoFormats.mimeType(codec);
            if (VideoEditSyntheticRecording.write(file, mime, WIDTH, HEIGHT, FPS, FRAMES, 0,
                    noisy)) {
                String why = VideoEditSyntheticRecording.whyNotDecodable(file);
                if (why == null) {
                    return new Recording(file, codec, noisy);
                }
                Log.i(TAG, "Passed over " + codec + ": " + why);
            }
        }
        File av1 = new File(mContext.getCacheDir(), "codec-plain.mp4");
        try (InputStream in = mContext.getAssets().open("keyframes/plain.mp4");
                OutputStream out = new FileOutputStream(av1)) {
            byte[] buffer = new byte[16 * 1024];
            int read;
            while ((read = in.read(buffer)) > 0) {
                out.write(buffer, 0, read);
            }
        }
        String why = VideoEditSyntheticRecording.whyNotDecodable(av1);
        assumeTrue("no recording this device decodes: " + why, why == null);
        return new Recording(av1, CameraView.VideoCodec.AV1, false);
    }

    /** Whether the device has an encoder for a MIME type. */
    private static boolean hasEncoder(@NonNull String mime) {
        for (MediaCodecInfo info : new MediaCodecList(MediaCodecList.REGULAR_CODECS)
                .getCodecInfos()) {
            if (!info.isEncoder()) {
                continue;
            }
            for (String type : info.getSupportedTypes()) {
                if (type.equalsIgnoreCase(mime)) {
                    return true;
                }
            }
        }
        return false;
    }

    /** Exports a recording with edits, keeping the result under a name. */
    @NonNull
    private Exported export(@NonNull File input, @NonNull VideoEdits edits, @NonNull String name)
            throws Exception {
        File output = new File(mKept, name);
        CountDownLatch done = new CountDownLatch(1);
        AtomicReference<Exported> result = new AtomicReference<>();
        InstrumentationRegistry.getInstrumentation().runOnMainSync(() -> {
            VideoEditor editor = new VideoEditor(mContext, input, output, edits);
            editor.setOnVideoEditedListener(new VideoEditor.OnVideoEditedListener() {
                @Override
                public void onVideoEdited(@NonNull File file,
                        @Nullable CameraView.VideoCodec codec) {
                    result.set(new Exported(file, codec));
                    done.countDown();
                }

                @Override
                public void onVideoEdited(File file) {}

                @Override
                public void onFailure() {
                    done.countDown();
                }
            });
            editor.start();
        });
        assertTrue("the export finishes", done.await(EXPORT_TIMEOUT_SECONDS, TimeUnit.SECONDS));
        assertNotNull("the export succeeds", result.get());
        return result.get();
    }

    /** A recording, its codec, and whether it is noise. */
    private static final class Recording {
        @NonNull final File file;
        @NonNull final CameraView.VideoCodec codec;
        /** Whether every frame is fresh noise, which holds an encoder to its bit rate. */
        final boolean noisy;

        Recording(@NonNull File file, @NonNull CameraView.VideoCodec codec, boolean noisy) {
            this.file = file;
            this.codec = codec;
            this.noisy = noisy;
        }
    }

    /** An export's file, and the codec the listener named. */
    private static final class Exported {
        @NonNull final File file;
        @Nullable final CameraView.VideoCodec codec;

        Exported(@NonNull File file, @Nullable CameraView.VideoCodec codec) {
            this.file = file;
            this.codec = codec;
        }
    }

    /** A file's video track, as read back: its type, frames and size. */
    private static final class Track {
        /** The track's MIME type. */
        String mime;
        /** How many frames it holds. */
        int frames;
        /** How many bytes its frames take. */
        long bytes;
        /** How long it lasts, in microseconds. */
        long durationUs;
        /** Its first frame's bytes, as written. */
        byte[] firstFrame = new byte[0];

        /** Its bit rate, from its frames' bytes over its length. */
        long bitRate() {
            return durationUs <= 0 ? 0 : bytes * 8 * 1_000_000 / durationUs;
        }

        @NonNull
        static Track read(@NonNull File file) throws IOException {
            MediaExtractor extractor = new MediaExtractor();
            try {
                extractor.setDataSource(file.getPath());
                Track track = new Track();
                for (int i = 0; i < extractor.getTrackCount(); i++) {
                    MediaFormat format = extractor.getTrackFormat(i);
                    String mime = format.getString(MediaFormat.KEY_MIME);
                    if (mime != null && mime.startsWith("video/")) {
                        track.mime = mime;
                        track.durationUs = format.containsKey(MediaFormat.KEY_DURATION)
                                ? format.getLong(MediaFormat.KEY_DURATION) : 0;
                        extractor.selectTrack(i);
                        break;
                    }
                }
                assertNotNull("a video track", track.mime);
                // Read rather than asked for its size, which MediaExtractor says only from API 28.
                ByteBuffer sample = ByteBuffer.allocate(4 * 1024 * 1024);
                while (extractor.getSampleTime() >= 0) {
                    sample.clear();
                    int size = extractor.readSampleData(sample, 0);
                    if (track.frames == 0 && size > 0) {
                        track.firstFrame = new byte[size];
                        sample.get(track.firstFrame, 0, size);
                    }
                    track.bytes += Math.max(0, size);
                    track.frames++;
                    extractor.advance();
                }
                return track;
            } finally {
                extractor.release();
            }
        }
    }
}
