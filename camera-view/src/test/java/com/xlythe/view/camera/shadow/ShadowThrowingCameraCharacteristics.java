package com.xlythe.view.camera.shadow;

import static org.robolectric.util.reflector.Reflector.reflector;

import android.hardware.camera2.CameraCharacteristics;

import org.robolectric.annotation.Implementation;
import org.robolectric.annotation.Implements;
import org.robolectric.annotation.RealObject;
import org.robolectric.util.reflector.Direct;
import org.robolectric.util.reflector.ForType;

import java.util.Set;
import java.util.concurrent.CopyOnWriteArraySet;

/**
 * Throws an AssertionError reading the characteristics a test names, as some phones do rather than
 * answer, and reads every other one as usual.
 *
 * <p>Extends the shadow every test registers, so a test that names this one in its own
 * {@code @Config} keeps the request keys that one answers. Robolectric runs no resetter for a
 * shadow named that way, so such a test calls {@link #reset} itself.</p>
 */
@Implements(CameraCharacteristics.class)
public class ShadowThrowingCameraCharacteristics extends ShadowListingCameraCharacteristics {
    /** The characteristics every camera throws on, rather than answering. */
    private static final Set<CameraCharacteristics.Key<?>> sThrowingKeys =
            new CopyOnWriteArraySet<>();

    /** The characteristics this shadow reads through to when it doesn't throw. */
    @RealObject private CameraCharacteristics realCharacteristics;

    /** Has every camera throw an AssertionError reading this characteristic. */
    public static void throwOn(CameraCharacteristics.Key<?> key) {
        sThrowingKeys.add(key);
    }

    /** Has every camera answer every characteristic again, and list no request keys. */
    public static void reset() {
        sThrowingKeys.clear();
        ShadowListingCameraCharacteristics.reset();
    }

    @Implementation
    protected <T> T get(CameraCharacteristics.Key<T> key) {
        if (sThrowingKeys.contains(key)) {
            throw new AssertionError("The camera failed to read " + key.getName());
        }
        return reflector(CharacteristicsReflector.class, realCharacteristics).get(key);
    }

    /** Reaches the real {@link CameraCharacteristics#get}, past this shadow. */
    @ForType(CameraCharacteristics.class)
    private interface CharacteristicsReflector {
        @Direct
        <T> T get(CameraCharacteristics.Key<T> key);
    }
}
