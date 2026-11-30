package com.xlythe.view.camera;

import androidx.annotation.IntDef;
import androidx.annotation.MainThread;
import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import androidx.annotation.RestrictTo;
import androidx.annotation.VisibleForTesting;

import java.lang.annotation.Retention;
import java.lang.annotation.RetentionPolicy;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.HashSet;
import java.util.Iterator;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.WeakHashMap;

/**
 * The cameras every CameraView in this process holds open, so that a second view opens beside
 * the first where the device can stream both.
 *
 * <p>Each view's backend opens its own camera, and two of them in one app find out about each
 * other from the camera service. A device lists the sets of cameras that can stream at the same
 * time, and when the cameras already open and the one wanted all fall in one such set, the new
 * one opens beside them and every holder streams within the smaller sizes the platform
 * guarantees to concurrent cameras.</p>
 *
 * <p>The record only ever adds that. It never turns a view away where the view would have opened
 * without it: an app that opens a camera in one activity's onStart(), before the last activity's
 * onStop() closes its own, has to keep working. So the same camera goes to the newest open, as
 * the camera service gives it, and the view that had it loses it as it always has, through its
 * disconnect path. A camera outside every set with the ones open is opened as ever, the camera
 * service deciding and a busy camera being tried again.</p>
 *
 * <p>An entry lasts only while its holder really has the camera. Holders are held weakly, so a
 * view the app drops is forgotten with it, and each is asked whether it still has its camera:
 * one whose camera closed, was disconnected or failed is forgotten, whether or not anyone called
 * close().</p>
 *
 * <p>Main thread only, like the views it serves.</p>
 */
@RestrictTo(RestrictTo.Scope.LIBRARY)
@MainThread
public final class OpenCameras {
    /** What a view asking for a camera is told. */
    @IntDef({ALONE, BESIDE})
    @Retention(RetentionPolicy.SOURCE)
    public @interface Verdict {}

    /** The camera opens as it always has, at its own sizes, the camera service deciding. */
    public static final int ALONE = 0;
    /** Others hold cameras this one can stream beside, within the concurrent sizes. */
    public static final int BESIDE = 1;

    /** A view's backend, holding a camera open. */
    public interface Holder {
        /**
         * Says that another camera has opened beside this one, or that the last one beside it
         * has closed, so the holder streams within the concurrent sizes, or no longer has to.
         */
        @MainThread
        void onCompanyChanged(boolean hasCompany);

        /**
         * Whether this holder can take a camera opening beside it now. One recording at sizes
         * only a lone camera is promised cannot shrink without ending the recording, so it says
         * no until the recording is over, and a newcomer opens as it always has.
         */
        @MainThread
        boolean canShare();

        /**
         * Whether this holder still has its camera, or is still opening it. False once the
         * camera has closed, gone to another client for good, or failed, however that happened;
         * the holder is then forgotten.
         */
        @MainThread
        boolean holdsCamera();
    }

    /** A holder's camera, and whether it streams beside others. */
    private static final class Entry {
        /** The camera's id. */
        final String mCameraId;
        /** Whether it streams beside another camera, within the concurrent sizes. */
        boolean mBeside;
        /** Whether the holder was last told, or learned from its verdict, that it has company. */
        boolean mToldCompany;

        Entry(@NonNull String cameraId, boolean beside) {
            mCameraId = cameraId;
            mBeside = beside;
            mToldCompany = beside;
        }
    }

    /**
     * Each holder's camera. Weak, so that a view dropped without close() cannot keep its camera
     * here, nor its activity in memory.
     */
    private static final Map<Holder, Entry> sHeld = new WeakHashMap<>();

    private OpenCameras() {}

    /**
     * Records that a holder is opening a camera. It always may: the verdict says only whether it
     * streams beside the others, within the concurrent sizes, or opens as it always has.
     *
     * <p>A holder that already holds a camera lets it go first, as a view switching lenses does.
     * Another holder of the same camera is let go too, the newest open having it. On
     * {@link #BESIDE} every other holder is told it now has company.</p>
     *
     * @param concurrentSets the sets of camera ids the device can stream at once, which are none
     *     before API 30 and on a device that cannot
     */
    @Verdict
    public static int claim(@NonNull Holder holder, @NonNull String cameraId,
            @NonNull Collection<? extends Collection<String>> concurrentSets) {
        sHeld.remove(holder);
        forgetStaleHolders(holder);
        // The same camera goes to the newest open, as the camera service gives it: the view that
        // had it loses it the way it always has, through its disconnect path, and leaves here.
        for (Iterator<Entry> entries = sHeld.values().iterator(); entries.hasNext(); ) {
            if (entries.next().mCameraId.equals(cameraId)) {
                entries.remove();
            }
        }
        List<String> held = new ArrayList<>();
        for (Entry entry : sHeld.values()) {
            held.add(entry.mCameraId);
        }
        int verdict = verdict(concurrentSets, held, cameraId);
        if (verdict == BESIDE) {
            for (Holder other : sHeld.keySet()) {
                if (!other.canShare()) {
                    // It cannot shrink, so the newcomer opens as it always has.
                    verdict = ALONE;
                    break;
                }
            }
        }
        if (verdict == BESIDE) {
            for (Entry entry : sHeld.values()) {
                entry.mBeside = true;
            }
        }
        sHeld.put(holder, new Entry(cameraId, verdict == BESIDE));
        tellChanges();
        return verdict;
    }

    /** Records that a holder has let its camera go. A holder left without company is told so. */
    public static void release(@NonNull Holder holder) {
        sHeld.remove(holder);
        forgetStaleHolders(null);
        tellChanges();
    }

    /**
     * Forgets every holder that no longer has its camera.
     *
     * @param asking the holder claiming a camera, which is kept: it is opening one
     */
    private static void forgetStaleHolders(@Nullable Holder asking) {
        for (Iterator<Holder> holders = sHeld.keySet().iterator(); holders.hasNext(); ) {
            Holder holder = holders.next();
            if (holder != asking && !holder.holdsCamera()) {
                holders.remove();
            }
        }
    }

    /**
     * Settles who streams beside whom, and tells each holder whose company is not what it was
     * last told.
     */
    private static void tellChanges() {
        int beside = 0;
        for (Entry entry : sHeld.values()) {
            if (entry.mBeside) beside++;
        }
        if (beside < 2) {
            // Nobody is left to stream beside.
            for (Entry entry : sHeld.values()) {
                entry.mBeside = false;
            }
        }
        for (Holder holder : new ArrayList<>(sHeld.keySet())) {
            Entry entry = sHeld.get(holder);
            boolean has = hasCompany(holder);
            if (entry != null && entry.mToldCompany != has) {
                entry.mToldCompany = has;
                holder.onCompanyChanged(has);
            }
        }
    }

    /** Whether a holder streams beside another right now. */
    public static boolean hasCompany(@NonNull Holder holder) {
        Entry mine = sHeld.get(holder);
        if (mine == null || !mine.mBeside || !holder.holdsCamera()) {
            return false;
        }
        for (Map.Entry<Holder, Entry> entry : sHeld.entrySet()) {
            if (entry.getKey() != holder && entry.getValue().mBeside
                    && entry.getKey().holdsCamera()) {
                return true;
            }
        }
        return false;
    }

    /** The cameras held by holders other than this one. */
    @NonNull
    public static Set<String> heldByOthers(@NonNull Holder holder) {
        Set<String> held = new HashSet<>();
        for (Map.Entry<Holder, Entry> entry : sHeld.entrySet()) {
            if (entry.getKey() != holder && entry.getKey().holdsCamera()) {
                held.add(entry.getValue().mCameraId);
            }
        }
        return held;
    }

    /** How many holders still have their cameras, for tests. */
    @VisibleForTesting
    public static int countHolders() {
        int count = 0;
        for (Holder holder : sHeld.keySet()) {
            if (holder.holdsCamera()) count++;
        }
        return count;
    }

    /**
     * Whether a camera streams beside the ones others hold, or opens as it always has.
     *
     * @param held the cameras held by every other holder
     */
    @Verdict
    @VisibleForTesting
    static int verdict(@NonNull Collection<? extends Collection<String>> concurrentSets,
            @NonNull Collection<String> held, @NonNull String wanted) {
        // The same camera held elsewhere goes to this open, so only the rest count.
        List<String> others = new ArrayList<>(held);
        others.removeAll(Collections.singleton(wanted));
        if (others.isEmpty()) {
            return ALONE;
        }
        for (Collection<String> set : concurrentSets) {
            if (set.contains(wanted) && set.containsAll(others)) {
                return BESIDE;
            }
        }
        return ALONE;
    }

    /**
     * Forgets every holder, for Robolectric, which starts each test with a fresh camera service
     * but cannot tell a view a test left open that its camera has gone.
     */
    @VisibleForTesting
    public static void resetForTesting() {
        sHeld.clear();
    }
}
