package com.xlythe.view.camera.shadow;

import android.media.MediaMuxer;

import org.robolectric.annotation.Implementation;
import org.robolectric.annotation.Implements;
import org.robolectric.annotation.Resetter;
import org.robolectric.shadows.ShadowMediaMuxer;

import java.nio.ByteBuffer;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * A muxer that keeps when each sample it was given plays and what each track was tagged with,
 * which Robolectric's writes nowhere: it keeps only the samples' bytes.
 */
@Implements(MediaMuxer.class)
public class ShadowTimedMediaMuxer extends ShadowMediaMuxer {
    /** When each sample written plays, in microseconds, in the order they were written. */
    private static final List<Long> sTimesUs = new ArrayList<>();
    /** The format of the last track added, by key. */
    private static final Map<String, Object> sTrackFormat = new HashMap<>();

    /** When each sample written so far plays, in microseconds, in the order they were written. */
    public static List<Long> writtenTimesUs() {
        synchronized (sTimesUs) {
            return new ArrayList<>(sTimesUs);
        }
    }

    /** What the last track added was tagged with under a key, or null. */
    public static Object trackFormat(String key) {
        synchronized (sTrackFormat) {
            return sTrackFormat.get(key);
        }
    }

    @Resetter
    public static void reset() {
        synchronized (sTimesUs) {
            sTimesUs.clear();
        }
        synchronized (sTrackFormat) {
            sTrackFormat.clear();
        }
    }

    @Implementation
    protected static int nativeAddTrack(long nativeObject, String[] keys, Object[] values) {
        synchronized (sTrackFormat) {
            sTrackFormat.clear();
            for (int i = 0; i < keys.length; i++) {
                sTrackFormat.put(keys[i], values[i]);
            }
        }
        return ShadowMediaMuxer.nativeAddTrack(nativeObject, keys, values);
    }

    @Implementation
    protected static void nativeWriteSampleData(long nativeObject, int trackIndex,
            ByteBuffer byteBuf, int offset, int size, long presentationTimeUs, int flags) {
        synchronized (sTimesUs) {
            sTimesUs.add(presentationTimeUs);
        }
        ShadowMediaMuxer.nativeWriteSampleData(nativeObject, trackIndex, byteBuf, offset, size,
                presentationTimeUs, flags);
    }
}
