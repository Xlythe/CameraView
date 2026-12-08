package com.xlythe.view.camera.shadow;

import android.media.MediaCodec;

import org.robolectric.annotation.Implementation;
import org.robolectric.annotation.Implements;
import org.robolectric.shadows.ShadowMediaCodec;

import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CopyOnWriteArraySet;

/**
 * A codec that refuses every input buffer when its name is on a list, and which remembers what
 * each codec did.
 *
 * <p>Some devices list a decoder that configures and starts, then refuses every buffer an app
 * queues to it. Robolectric's codec takes whatever it is given, so without this nothing can stand
 * in for one.</p>
 */
@Implements(MediaCodec.class)
public class ShadowInputRefusingMediaCodec extends ShadowMediaCodec {
    /** The names of the codecs that refuse their input. */
    private static final Set<String> sRefusing = new CopyOnWriteArraySet<>();

    /** What the codecs did, in order, each as its name and the event. */
    private static final List<String> sEvents = new CopyOnWriteArrayList<>();

    /** This codec's name, as it was created. */
    private String mName;

    @Implementation
    @Override
    protected void __constructor__(String name, boolean nameIsType, boolean encoder) {
        super.__constructor__(name, nameIsType, encoder);
        mName = name;
        record("created");
    }

    @Implementation
    @Override
    protected void native_queueInputBuffer(
            int index, int offset, int size, long presentationTimeUs, int flags) {
        if (sRefusing.contains(mName)) {
            record("refused");
            // What a refused buffer throws, a CodecException, is an IllegalStateException whose
            // constructors the platform hides.
            throw new IllegalStateException(mName + " refuses its input");
        }
        super.native_queueInputBuffer(index, offset, size, presentationTimeUs, flags);
        record("queued " + size);
    }

    @Implementation
    protected void native_release() {
        record("released");
    }

    /** Makes the codec of this name refuse its input from now on. */
    public static void refuse(String name) {
        sRefusing.add(name);
    }

    /** What the codecs did so far, in order. */
    public static List<String> getEvents() {
        return new ArrayList<>(sEvents);
    }

    /**
     * Forgets the refusals and the events. Statics outlive the test that set them, so a test
     * that uses this shadow calls it first.
     */
    public static void reset() {
        sRefusing.clear();
        sEvents.clear();
    }

    private void record(String event) {
        sEvents.add(mName + " " + event);
    }
}
