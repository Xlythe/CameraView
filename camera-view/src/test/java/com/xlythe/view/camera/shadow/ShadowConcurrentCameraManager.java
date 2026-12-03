package com.xlythe.view.camera.shadow;

import android.hardware.camera2.CameraManager;

import org.robolectric.annotation.Implementation;
import org.robolectric.annotation.Implements;
import org.robolectric.annotation.Resetter;
import org.robolectric.shadows.ShadowCameraManager;

import java.util.Collections;
import java.util.HashSet;
import java.util.Set;

/**
 * A camera manager that lists the cameras which can stream together, which the shipped shadow
 * does not: none until a test says otherwise.
 */
@Implements(value = CameraManager.class, minSdk = 30)
public class ShadowConcurrentCameraManager extends ShadowCameraManager {
    /** The sets of camera ids this device streams together. */
    private static Set<Set<String>> sConcurrentCameraIds = Collections.emptySet();

    /** Lists these camera ids as able to stream together. */
    public static void setConcurrentCameraIds(String... ids) {
        Set<Set<String>> sets = new HashSet<>();
        Set<String> set = new HashSet<>();
        Collections.addAll(set, ids);
        sets.add(set);
        sConcurrentCameraIds = sets;
    }

    @Implementation
    protected Set<Set<String>> getConcurrentCameraIds() {
        return sConcurrentCameraIds;
    }

    /** Lists no cameras as able to stream together again. */
    @Resetter
    public static void reset() {
        sConcurrentCameraIds = Collections.emptySet();
        ShadowCameraManager.reset();
    }
}
