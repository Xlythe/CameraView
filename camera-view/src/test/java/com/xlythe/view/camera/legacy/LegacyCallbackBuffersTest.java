package com.xlythe.view.camera.legacy;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNotSame;
import static org.junit.Assert.assertSame;
import static org.junit.Assert.assertTrue;

import android.Manifest;
import android.content.Context;
import android.graphics.SurfaceTexture;
import android.hardware.Camera;
import android.os.Handler;
import android.os.Looper;

import com.xlythe.view.camera.CameraView;
import com.xlythe.view.camera.shadow.ShadowAvailableTextureView;

import org.junit.After;
import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.RuntimeEnvironment;
import org.robolectric.Shadows;
import org.robolectric.annotation.Config;
import org.robolectric.shadows.ShadowCamera;
import org.robolectric.shadows.ShadowLooper;
import org.robolectric.util.ReflectionHelpers;

import java.util.ArrayList;
import java.util.Collections;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Set;
import java.util.concurrent.atomic.AtomicReference;

/**
 * The old camera API writes its preview frames into a few buffers that go back to it in turn, once
 * every reader of a frame lets go, rather than into a new array for every frame.
 */
@RunWith(RobolectricTestRunner.class)
@Config(minSdk = 21, shadows = {ShadowAvailableTextureView.class})
public class LegacyCallbackBuffersTest {
    /** One 640 by 480 NV21 frame's bytes. */
    private static final int BYTES = 640 * 480 * 3 / 2;

    private TestCameraView cameraView;
    private LegacyCameraModule module;

    /** Supplies the SurfaceTexture a TextureView never produces without a hardware layer. */
    private static class TestCameraView extends CameraView {
        private final SurfaceTexture mSurfaceTexture = new SurfaceTexture(0);

        TestCameraView(Context context) {
            super(context);
        }

        @Override
        public SurfaceTexture getSurfaceTexture() {
            return mSurfaceTexture;
        }

        void release() {
            mSurfaceTexture.release();
        }
    }

    @Before
    public void setUp() {
        Context context = RuntimeEnvironment.getApplication();
        Shadows.shadowOf((android.app.Application) context).grantPermissions(
                Manifest.permission.CAMERA);
        Camera.CameraInfo info = new Camera.CameraInfo();
        info.facing = Camera.CameraInfo.CAMERA_FACING_BACK;
        info.orientation = 90;
        info.canDisableShutterSound = true;
        ShadowCamera.addCameraInfo(0, info);
        cameraView = new TestCameraView(context);
        cameraView.layout(0, 0, 1080, 1920);
        module = new LegacyCameraModule(cameraView);
    }

    @After
    public void tearDown() {
        module.close();
        ShadowLooper.shadowMainLooper().idle();
        LegacyCameraCloser.setReleaser(null);
        cameraView.release();
    }

    @Test
    public void theCameraStartsWithBuffersAFrameLong() {
        Camera camera = Camera.open(0);
        try {
            buffers(camera, true).start();

            List<byte[]> given = given(camera);
            assertEquals(LegacyCallbackBuffers.INITIAL_BUFFERS, given.size());
            for (byte[] buffer : given) {
                assertEquals(BYTES, buffer.length);
            }
        } finally {
            camera.release();
        }
    }

    @Test
    public void aFrameNobodyKeepsGoesStraightBack() {
        Camera camera = Camera.open(0);
        try {
            LegacyCallbackBuffers buffers = buffers(camera, true);
            buffers.start();
            byte[] first = given(camera).get(0);

            buffers.onFrame(first).release();

            List<byte[]> given = given(camera);
            assertEquals(LegacyCallbackBuffers.INITIAL_BUFFERS + 1, given.size());
            assertSame("the same buffer, not a new one", first, given.get(given.size() - 1));
            assertEquals(LegacyCallbackBuffers.INITIAL_BUFFERS, buffers.queued());
        } finally {
            camera.release();
        }
    }

    @Test
    public void aFrameGoesBackOnlyOnceEveryReaderLetsGo() {
        Camera camera = Camera.open(0);
        try {
            LegacyCallbackBuffers buffers = buffers(camera, true);
            buffers.start();
            byte[] first = given(camera).get(0);

            LegacyCallbackBuffers.Frame frame = buffers.onFrame(first);
            Runnable one = frame.hold();
            Runnable other = frame.hold();
            frame.release();
            one.run();
            one.run();
            assertEquals("held by the other reader still",
                    LegacyCallbackBuffers.INITIAL_BUFFERS, given(camera).size());

            other.run();
            List<byte[]> given = given(camera);
            assertEquals(LegacyCallbackBuffers.INITIAL_BUFFERS + 1, given.size());
            assertSame(first, given.get(given.size() - 1));
        } finally {
            camera.release();
        }
    }

    @Test
    public void framesHeldLongAreMadeUpForSoTheCameraNeverWaits() {
        Camera camera = Camera.open(0);
        try {
            LegacyCallbackBuffers buffers = buffers(camera, true);
            buffers.start();
            List<Runnable> holds = new ArrayList<>();

            for (int i = 0; i < 5; i++) {
                LegacyCallbackBuffers.Frame frame =
                        buffers.onFrame(given(camera).get(i));
                holds.add(frame.hold());
                frame.release();
                assertTrue("left " + buffers.queued(),
                        buffers.queued() >= LegacyCallbackBuffers.MIN_QUEUED);
            }
            Set<byte[]> distinct = Collections.newSetFromMap(new IdentityHashMap<>());
            distinct.addAll(given(camera));
            assertEquals("a new buffer for each frame held past the spare",
                    5 + LegacyCallbackBuffers.MIN_QUEUED, distinct.size());

            for (Runnable hold : holds) {
                hold.run();
            }
            assertEquals(5 + LegacyCallbackBuffers.MIN_QUEUED, buffers.queued());
        } finally {
            camera.release();
        }
    }

    @Test
    public void aFrameLetGoOfElsewhereGoesBackOnTheCamerasThread() throws Exception {
        Camera camera = Camera.open(0);
        try {
            LegacyCallbackBuffers buffers = buffers(camera, true);
            buffers.start();
            byte[] first = given(camera).get(0);
            LegacyCallbackBuffers.Frame frame = buffers.onFrame(first);
            Runnable hold = frame.hold();
            frame.release();

            Thread reader = new Thread(hold);
            reader.start();
            reader.join();
            assertEquals("not from the reader's thread",
                    LegacyCallbackBuffers.INITIAL_BUFFERS, given(camera).size());

            ShadowLooper.shadowMainLooper().idle();
            List<byte[]> given = given(camera);
            assertSame(first, given.get(given.size() - 1));
        } finally {
            camera.release();
        }
    }

    @Test
    public void retiredBuffersStayOut() {
        Camera camera = Camera.open(0);
        try {
            LegacyCallbackBuffers buffers = buffers(camera, true);
            buffers.start();
            LegacyCallbackBuffers.Frame frame = buffers.onFrame(given(camera).get(0));
            buffers.retire();

            frame.release();

            assertEquals(LegacyCallbackBuffers.INITIAL_BUFFERS, given(camera).size());
        } finally {
            camera.release();
        }
    }

    @Test
    public void aCameraTheModuleLetGoOfGetsNoBufferBack() {
        Camera camera = Camera.open(0);
        try {
            LegacyCallbackBuffers buffers = buffers(camera, false);
            buffers.start();

            buffers.onFrame(given(camera).get(0)).release();

            assertEquals(LegacyCallbackBuffers.INITIAL_BUFFERS, given(camera).size());
        } finally {
            camera.release();
        }
    }

    /** A frame reader's set on the module has the camera write into buffers of the module's. */
    @Test
    public void thePreviewCallbackWritesIntoBuffersOfItsOwn() {
        module.open();
        ShadowLooper.shadowMainLooper().idle();
        Camera camera = ReflectionHelpers.getField(module, "mCamera");
        assertNotNull(camera);
        Camera.Size size = ReflectionHelpers.getField(module, "mPreviewSize");
        int bytes = size.width * size.height * 3 / 2;

        module.setPreviewFrameListener(
                (nv21, width, height, rotation, frontFacing, release) -> release.run());

        List<byte[]> given = given(camera);
        assertEquals(LegacyCallbackBuffers.INITIAL_BUFFERS, given.size());
        for (byte[] buffer : given) {
            assertEquals(bytes, buffer.length);
        }
    }

    /**
     * A frame a reader keeps stays out of the camera's hands until the reader lets go, and then
     * goes back to it rather than a new one being made.
     */
    @Test
    public void aFrameAReaderKeepsGoesBackWhenItLetsGo() {
        module.open();
        ShadowLooper.shadowMainLooper().idle();
        Camera camera = ReflectionHelpers.getField(module, "mCamera");
        AtomicReference<Runnable> kept = new AtomicReference<>();
        AtomicReference<byte[]> seen = new AtomicReference<>();
        module.setPreviewFrameListener((nv21, width, height, rotation, frontFacing, release) -> {
            seen.set(nv21);
            kept.set(release);
        });
        byte[] first = given(camera).get(0);

        Shadows.shadowOf(camera).invokePreviewCallback(first);
        assertSame(first, seen.get());
        assertEquals("kept by the reader, and the camera has enough without it",
                LegacyCallbackBuffers.INITIAL_BUFFERS, given(camera).size());

        kept.get().run();
        List<byte[]> given = given(camera);
        assertEquals(LegacyCallbackBuffers.INITIAL_BUFFERS + 1, given.size());
        assertSame(first, given.get(given.size() - 1));
    }

    /** A new camera gets new buffers, and the last one's are not handed to it. */
    @Test
    public void aReopenedCameraGetsBuffersOfItsOwn() {
        // Released at once, so the camera opens again at once.
        LegacyCameraCloser.setReleaser(Runnable::run);
        module.open();
        ShadowLooper.shadowMainLooper().idle();
        AtomicReference<Runnable> kept = new AtomicReference<>();
        module.setPreviewFrameListener(
                (nv21, width, height, rotation, frontFacing, release) -> kept.set(release));
        Camera first = ReflectionHelpers.getField(module, "mCamera");
        byte[] buffer = given(first).get(0);
        Shadows.shadowOf(first).invokePreviewCallback(buffer);

        module.close();
        ShadowLooper.shadowMainLooper().idle();
        module.open();
        ShadowLooper.shadowMainLooper().idle();
        Camera second = ReflectionHelpers.getField(module, "mCamera");
        assertNotSame(first, second);
        int before = given(second).size();
        kept.get().run();
        ShadowLooper.shadowMainLooper().idle();

        assertEquals(before, given(second).size());
        assertTrue(given(second).stream().noneMatch(b -> b == buffer));
    }

    private static LegacyCallbackBuffers buffers(Camera camera, boolean owned) {
        return new LegacyCallbackBuffers(camera, BYTES, new Handler(Looper.getMainLooper()),
                ignored -> owned);
    }

    /** Every buffer handed to the camera, in order, as many times as it was. */
    private static List<byte[]> given(Camera camera) {
        return Shadows.shadowOf(camera).getAddedCallbackBuffers();
    }
}
