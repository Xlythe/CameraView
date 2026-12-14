package com.xlythe.view.camera.shadow;

import android.hardware.camera2.CameraManager;

import java.util.Collections;
import java.util.HashSet;
import java.util.Set;

import org.robolectric.annotation.Implementation;
import org.robolectric.annotation.Implements;
import org.robolectric.annotation.Resetter;
import org.robolectric.shadows.ShadowCameraManager;

/**
 * A camera service that announces its cameras, as {@link ShadowAnnouncingCameraManager} does for
 * CameraX, and lists sets of them as able to stream together, as
 * {@link ShadowConcurrentCameraManager} does. Robolectric takes one shadow per class.
 */
@Implements(CameraManager.class)
public class ShadowAnnouncingConcurrentCameraManager extends ShadowAnnouncingCameraManager {
    /** The sets of camera ids this device streams together. */
    private static Set<Set<String>> sConcurrentCameraIds = Collections.emptySet();

    /** Lists these camera ids as able to stream together. */
    public static void setConcurrentCameraIds(String... ids) {
        Set<String> set = new HashSet<>();
        Collections.addAll(set, ids);
        sConcurrentCameraIds = Collections.singleton(set);
    }

    @Implementation(minSdk = 30)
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
