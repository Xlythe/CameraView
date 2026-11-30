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
import java.util.HashSet;
import java.util.Iterator;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.WeakHashMap;

/**
 * The cameras every CameraView in this process holds open, so that a second view opens beside
 * the first where the device can stream both, and is told at once where it cannot.
 *
 * <p>Each view's backend opens its own camera. Two of them in one app used to find out about each
 * other only from the camera service, as a camera in use, which a backend reads as a camera
 * changing hands and tries again for a while before giving up. Here they ask first. A device
 * lists the sets of cameras that can stream at the same time, and when the cameras already open
 * and the one wanted all fall in one such set, the new one opens and every holder streams within
 * the smaller sizes the platform guarantees to concurrent cameras. Otherwise the answer is busy,
 * at once.</p>
 *
 * <p>An entry lasts only while its holder really has the camera. Holders are held weakly, so a
 * view the app drops is forgotten with it, and each is asked whether it still has its camera
 * before anyone is told no: one whose camera closed, was disconnected or failed never keeps
 * another view from opening, whether or not anyone called close().</p>
 *
 * <p>Main thread only, like the views it serves.</p>
 */
@RestrictTo(RestrictTo.Scope.LIBRARY)
@MainThread
public final class OpenCameras {
    /** What a view asking for a camera is told. */
    @IntDef({ALONE, BESIDE, BUSY})
    @Retention(RetentionPolicy.SOURCE)
    public @interface Verdict {}

    /** No other view holds a camera, so this one opens as it always has. */
    public static final int ALONE = 0;
    /** Others hold cameras this one can stream beside, within the concurrent sizes. */
    public static final int BESIDE = 1;
    /** Another view holds this camera, or one it cannot stream beside. */
    public static final int BUSY = 2;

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
         * no until the recording is over.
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

    /**
     * Which camera each holder has. Weak, so that a view dropped without close() cannot keep its
     * camera here, nor its activity in memory.
     */
    private static final Map<Holder, String> sHeld = new WeakHashMap<>();

    private OpenCameras() {}

    /**
     * Records that a holder is opening a camera, if it may.
     *
     * <p>A holder that already holds a camera lets it go first, as a view switching lenses does.
     * On {@link #BESIDE} every other holder is told it now has company; on {@link #BUSY} nothing
     * is recorded.</p>
     *
     * @param concurrentSets the sets of camera ids the device can stream at once, which are none
     *     before API 30 and on a device that cannot
     */
    @Verdict
    public static int claim(@NonNull Holder holder, @NonNull String cameraId,
            @NonNull Collection<? extends Collection<String>> concurrentSets) {
        forgetStaleHolders(holder);
        boolean hadCompany = sHeld.size() > 1;
        sHeld.remove(holder);
        int verdict = verdict(concurrentSets, sHeld.values(), cameraId);
        if (verdict == BESIDE) {
            for (Holder other : sHeld.keySet()) {
                if (!other.canShare()) {
                    verdict = BUSY;
                    break;
                }
            }
        }
        if (verdict != BUSY) {
            sHeld.put(holder, cameraId);
        }
        tellOthers(holder, hadCompany);
        return verdict;
    }

    /**
     * Records that a holder has let its camera go. The one holder it leaves alone, if any, is
     * told it no longer has company.
     */
    public static void release(@NonNull Holder holder) {
        forgetStaleHolders(null);
        boolean hadCompany = sHeld.size() > 1;
        if (sHeld.remove(holder) == null) {
            return;
        }
        tellOthers(holder, hadCompany);
    }

    /**
     * Forgets every holder that no longer has its camera, telling the one left alone, if any,
     * that it no longer has company.
     *
     * @param asking the holder claiming a camera, which is kept: it is opening one
     */
    private static void forgetStaleHolders(@Nullable Holder asking) {
        boolean hadCompany = sHeld.size() > 1;
        boolean forgot = false;
        for (Iterator<Holder> holders = sHeld.keySet().iterator(); holders.hasNext(); ) {
            Holder holder = holders.next();
            if (holder != asking && !holder.holdsCamera()) {
                holders.remove();
                forgot = true;
            }
        }
        if (forgot) {
            // Not the asking holder, which learns where it stands from the verdict.
            tellOthers(asking, hadCompany);
        }
    }

    /** The holders that still have their cameras, and which. */
    @NonNull
    private static Map<Holder, String> live() {
        Map<Holder, String> live = new WeakHashMap<>();
        for (Map.Entry<Holder, String> entry : sHeld.entrySet()) {
            if (entry.getKey().holdsCamera()) {
                live.put(entry.getKey(), entry.getValue());
            }
        }
        return live;
    }

    /**
     * Tells every holder but one whether they now have company, if that changed.
     *
     * @param changed the holder that changed, which knows already, or null to tell every holder
     */
    private static void tellOthers(@Nullable Holder changed, boolean hadCompany) {
        boolean hasCompany = sHeld.size() > 1;
        if (hasCompany == hadCompany) {
            return;
        }
        List<Holder> holders = new ArrayList<>(sHeld.keySet());
        for (Holder other : holders) {
            if (other != changed) {
                other.onCompanyChanged(hasCompany);
            }
        }
    }

    /** Whether a holder shares the device's cameras with another right now. */
    public static boolean hasCompany(@NonNull Holder holder) {
        Map<Holder, String> live = live();
        return live.containsKey(holder) && live.size() > 1;
    }

    /** The cameras held by holders other than this one. */
    @NonNull
    public static Set<String> heldByOthers(@NonNull Holder holder) {
        Set<String> held = new HashSet<>();
        for (Map.Entry<Holder, String> entry : live().entrySet()) {
            if (entry.getKey() != holder) {
                held.add(entry.getValue());
            }
        }
        return held;
    }

    /**
     * Whether a camera can open beside the ones others hold.
     *
     * @param held the cameras held by every other holder
     */
    @Verdict
    @VisibleForTesting
    static int verdict(@NonNull Collection<? extends Collection<String>> concurrentSets,
            @NonNull Collection<String> held, @NonNull String wanted) {
        if (held.isEmpty()) {
            return ALONE;
        }
        if (held.contains(wanted)) {
            return BUSY;
        }
        for (Collection<String> set : concurrentSets) {
            if (set.contains(wanted) && set.containsAll(held)) {
                return BESIDE;
            }
        }
        return BUSY;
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
