package com.xlythe.view.camera;

import androidx.annotation.IntDef;
import androidx.annotation.MainThread;
import androidx.annotation.NonNull;
import androidx.annotation.RestrictTo;
import androidx.annotation.VisibleForTesting;

import java.lang.annotation.Retention;
import java.lang.annotation.RetentionPolicy;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Set;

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
    }

    /** Which camera each holder has, in the order they opened. */
    private static final Map<Holder, String> sHeld = new LinkedHashMap<>();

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
        boolean hadCompany = sHeld.size() > 1;
        if (sHeld.remove(holder) == null) {
            return;
        }
        tellOthers(holder, hadCompany);
    }

    /** Tells every holder but one whether they now have company, if that changed. */
    private static void tellOthers(@NonNull Holder changed, boolean hadCompany) {
        boolean hasCompany = sHeld.size() > 1;
        if (hasCompany == hadCompany) {
            return;
        }
        for (Holder other : new ArrayList<>(sHeld.keySet())) {
            if (other != changed) {
                other.onCompanyChanged(hasCompany);
            }
        }
    }

    /** Whether a holder shares the device's cameras with another right now. */
    public static boolean hasCompany(@NonNull Holder holder) {
        return sHeld.containsKey(holder) && sHeld.size() > 1;
    }

    /** The cameras held by holders other than this one. */
    @NonNull
    public static Set<String> heldByOthers(@NonNull Holder holder) {
        Set<String> held = new HashSet<>();
        for (Map.Entry<Holder, String> entry : sHeld.entrySet()) {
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

    /** Forgets every holder, for tests that leave views open. */
    @VisibleForTesting
    public static void resetForTesting() {
        sHeld.clear();
    }
}
