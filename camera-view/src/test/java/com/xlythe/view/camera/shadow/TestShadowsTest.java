package com.xlythe.view.camera.shadow;

import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import android.graphics.ImageFormat;
import android.media.ImageReader;

import org.junit.Test;
import org.junit.runner.RunWith;
import org.junit.runners.Suite;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.annotation.Config;

import java.lang.reflect.Field;
import java.lang.reflect.Modifier;
import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.Map;

/**
 * Every test starts with our shadows as a fresh sandbox has them, whichever class ran before it
 * on its SDK.
 *
 * <p>Runs one class that leaves a shadow's state behind, then another on the same SDK, as Gradle
 * runs two classes one after the other in one sandbox.</p>
 */
@RunWith(Suite.class)
@Suite.SuiteClasses({TestShadowsTest.Leaves.class, TestShadowsTest.Finds.class,
        TestShadowsTest.Covers.class})
public class TestShadowsTest {
    /** A reader the first class leaves open, as a test that never closes its camera does. */
    static ImageReader sLeftOpen;

    /** Leaves a reader open and registered, and a capture set to fail. */
    @RunWith(RobolectricTestRunner.class)
    @Config(sdk = 37, shadows = {ShadowInjectableImageReader.class,
            ShadowCallbackCameraCaptureSession.class})
    public static class Leaves {
        @Test
        public void leavesAReaderOpen() {
            sLeftOpen = ImageReader.newInstance(640, 480, ImageFormat.JPEG, 1);
            sLeftOpen.getSurface();
            ShadowCallbackCameraCaptureSession.failNextCapture();

            assertTrue(ShadowInjectableImageReader.latestReader() == sLeftOpen);
        }
    }

    /** Starts on the same SDK without resetting anything itself. */
    @RunWith(RobolectricTestRunner.class)
    @Config(sdk = 37, shadows = {ShadowInjectableImageReader.class,
            ShadowCallbackCameraCaptureSession.class})
    public static class Finds {
        /**
         * A reader an earlier test left open is not this test's, even when that test's threads
         * hand it out again, which would make it the latest reader a frame is offered to.
         */
        @Test
        public void noReaderOfAnEarlierTest() {
            assertNull(ShadowInjectableImageReader.latestReader());
            if (sLeftOpen != null) {
                sLeftOpen.getSurface();
                assertNull("an earlier test's reader was taken for this test's",
                        ShadowInjectableImageReader.latestReader());
            }
        }
    }

    /** Checks that every shadow with state of its own is one the application resets. */
    @RunWith(RobolectricTestRunner.class)
    @Config(sdk = 37)
    public static class Covers {
        @Test
        public void everyShadowWithStaticStateIsReset() throws Exception {
            List<Class<?>> reset = TestShadows.resetAll();
            List<String> missed = new ArrayList<>();
            for (Class<?> shadow : TestShadows.classesInThisPackageForTesting()) {
                if (shadow != TestShadows.class && keepsState(shadow)
                        && !reset.contains(shadow)) {
                    missed.add(shadow.getSimpleName());
                }
            }
            assertTrue("these shadows keep state no test resets: " + missed, missed.isEmpty());
        }

        /** Whether a class has a static field a test could leave something in. */
        private static boolean keepsState(Class<?> type) {
            for (Field field : type.getDeclaredFields()) {
                int modifiers = field.getModifiers();
                if (!Modifier.isStatic(modifiers) || field.isSynthetic()) continue;
                if (!Modifier.isFinal(modifiers)) return true;
                Class<?> kind = field.getType();
                if (Collection.class.isAssignableFrom(kind) || Map.class.isAssignableFrom(kind)
                        || kind.getName().startsWith("java.util.concurrent.atomic.")) {
                    return true;
                }
            }
            return false;
        }
    }
}
