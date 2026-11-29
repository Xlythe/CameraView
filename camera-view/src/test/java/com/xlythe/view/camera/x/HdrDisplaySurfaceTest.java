package com.xlythe.view.camera.x;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertSame;
import static org.junit.Assert.assertTrue;
import static org.mockito.Mockito.mock;

import android.app.Activity;
import android.content.pm.ActivityInfo;
import android.graphics.Matrix;
import android.graphics.Rect;
import android.util.Size;
import android.view.Display;
import android.view.Surface;
import android.view.SurfaceView;
import android.view.TextureView;
import android.view.View;
import android.widget.FrameLayout;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import androidx.camera.core.DynamicRange;
import androidx.camera.core.SurfaceRequest;
import androidx.camera.core.impl.CameraInternal;
import androidx.core.content.ContextCompat;

import com.xlythe.view.camera.HdrSurface;
import com.xlythe.view.camera.shadow.ShadowSizedSurfaceView;

import org.junit.After;
import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.Robolectric;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.Shadows;
import org.robolectric.annotation.Config;
import org.robolectric.shadow.api.Shadow;
import org.robolectric.shadows.ShadowLooper;

import java.time.Duration;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Executor;
import java.util.ArrayList;
import java.util.List;

/**
 * One CameraX HDR display stream on the HDR surface: which streams go there, handing the surface
 * to CameraX once it exists, positioning it, falling back to SDR for a stream that arrives
 * unrotated, and giving the surface up once CameraX is done with it.
 *
 * <p>The requests are CameraX's own, made 10-bit with {@link DynamicRange#HLG_10_BIT} and
 * {@link DynamicRange#HDR10_10_BIT}. The camera behind each is a mock: the request only holds on
 * to it, and CameraX publishes no fake of its camera interface.</p>
 */
@RunWith(RobolectricTestRunner.class)
@Config(sdk = 37, shadows = {ShadowSizedSurfaceView.class})
public class HdrDisplaySurfaceTest {
    /** A sensor-oriented 16:9 stream, the shape CameraX hands back for a 16:9 preview. */
    private static final Size STREAM = new Size(1920, 1080);
    /** The bind the streams below belong to. */
    private static final long GENERATION = 7;

    private Activity activity;
    private FrameLayout root;
    private TextureView textureView;
    private HdrSurface hdrSurface;
    private Executor mainExecutor;
    private FakeHost host;
    /** How many times CameraX has been asked for a new request. */
    private int invalidations;

    /**
     * Every request a test made. Each is ended after the test: a request dropped with its session
     * still open is found by the garbage collector later, and CameraX then throws on the main
     * thread of whichever test is running.
     */
    private final List<SurfaceRequest> requests = new ArrayList<>();

    @Before
    public void setUp() {
        ShadowSizedSurfaceView.reset();
        activity = Robolectric.buildActivity(Activity.class).setup().get();
        root = new FrameLayout(activity);
        textureView = new TextureView(activity);
        root.addView(textureView);
        activity.setContentView(root);
        idle();
        hdrSurface = new HdrSurface(root, () -> textureView);
        mainExecutor = ContextCompat.getMainExecutor(activity);
        host = new FakeHost();
        invalidations = 0;
        makeTheDisplayHdr();
    }

    // ---------- Which streams ----------

    @Test
    public void tenBitHlgAndPqStreamsAreHdr() {
        assertTrue(HdrDisplaySurface.isTenBitHdr(DynamicRange.HLG_10_BIT));
        assertTrue(HdrDisplaySurface.isTenBitHdr(DynamicRange.HDR10_10_BIT));
        assertTrue(HdrDisplaySurface.isTenBitHdr(DynamicRange.HDR10_PLUS_10_BIT));
        assertTrue(HdrDisplaySurface.isTenBitHdr(DynamicRange.DOLBY_VISION_10_BIT));
    }

    @Test
    public void sdrAndUndecidedStreamsAreNot() {
        assertFalse(HdrDisplaySurface.isTenBitHdr(DynamicRange.SDR));
        assertFalse(HdrDisplaySurface.isTenBitHdr(DynamicRange.UNSPECIFIED));
        // 10 bits, but which HDR is CameraX's to choose, so nothing says how to show it yet.
        assertFalse(HdrDisplaySurface.isTenBitHdr(DynamicRange.HDR_UNSPECIFIED_10_BIT));
        // HDR, but in 8 bits, which a 10-bit surface would not be asked for.
        assertFalse(HdrDisplaySurface.isTenBitHdr(DynamicRange.DOLBY_VISION_8_BIT));
    }

    @Test
    public void anHdrStreamGoesOnTheHdrSurfaceOfAnHdrDisplay() {
        assertTrue(HdrDisplaySurface.accepts(request(DynamicRange.HLG_10_BIT), false, hdrSurface));
        assertTrue(HdrDisplaySurface.accepts(request(DynamicRange.HDR10_10_BIT), false,
                hdrSurface));
    }

    @Test
    public void anSdrStreamDoesNot() {
        assertFalse(HdrDisplaySurface.accepts(request(DynamicRange.SDR), false, hdrSurface));
    }

    @Test
    public void norDoesAStreamFromABindWhoseHdrWasRefused() {
        assertFalse(HdrDisplaySurface.accepts(request(DynamicRange.HLG_10_BIT), true, hdrSurface));
    }

    @Test
    public void norDoesAnHdrStreamOnAnSdrDisplay() {
        Display display = root.getDisplay();
        Shadows.shadowOf(display).setDisplayHdrCapabilities(display.getDisplayId(), 0f, 0f, 0f);
        assertFalse(HdrDisplaySurface.accepts(request(DynamicRange.HLG_10_BIT), false,
                hdrSurface));
    }

    // ---------- Handing the surface over ----------

    @Test
    public void theSurfaceGoesToCameraXOnceItIsTheStreamsSize() throws Exception {
        SurfaceRequest request = request(DynamicRange.HLG_10_BIT);
        provide(request);

        HdrSurface.Lease lease = host.lease;
        assertNotNull("the stream holds a lease from the start", lease);
        // Not yet: the surface is made on the next pass, at the stream's size.
        assertFalse(request.getDeferrableSurface().getSurface().isDone());
        assertEquals(View.VISIBLE, textureView.getVisibility());

        idle();
        Surface surface = request.getDeferrableSurface().getSurface().get();
        SurfaceView surfaceView = hdrSurface.getSurfaceView();
        assertNotNull(surfaceView);
        assertSame(surfaceView.getHolder().getSurface(), surface);
        assertTrue(hdrSurface.isShowing());
        assertEquals(View.INVISIBLE, textureView.getVisibility());
        assertEquals(ActivityInfo.COLOR_MODE_HDR, activity.getWindow().getColorMode());
    }

    @Test
    public void aPqStreamIsHandedOverTheSameWay() throws Exception {
        SurfaceRequest request = request(DynamicRange.HDR10_10_BIT);
        provide(request);
        idle();
        assertNotNull(request.getDeferrableSurface().getSurface().get());
        assertTrue(hdrSurface.isShowing());
    }

    @Test
    public void theStreamIsPositionedOnceCameraXSaysHowItIsTurned() {
        SurfaceRequest request = request(DynamicRange.HLG_10_BIT);
        provide(request);
        idle();

        SurfaceRequest.TransformationInfo information = information(true);
        request.updateTransformationInfo(information);
        idle();
        assertEquals(STREAM, host.resolution);
        assertSame(information, host.information);
        assertEquals(-1, host.refused);
    }

    @Test
    public void aStreamNoLongerCurrentIsNotPositioned() {
        SurfaceRequest request = request(DynamicRange.HLG_10_BIT);
        provide(request);
        idle();
        host.current = false;

        request.updateTransformationInfo(information(true));
        idle();
        assertNull(host.information);
    }

    @Test
    public void norIsOneWhoseLeaseANewerStreamHasTaken() {
        SurfaceRequest request = request(DynamicRange.HLG_10_BIT);
        provide(request);
        idle();
        host.lease = null;

        request.updateTransformationInfo(information(true));
        idle();
        assertNull(host.information);
    }

    // ---------- Falling back ----------

    /**
     * A stream CameraX copied through its own pipeline arrives unrotated, which a SurfaceView
     * cannot turn: the bind's HDR is refused, and CameraX is asked for a request the TextureView
     * takes.
     */
    @Test
    public void anUnrotatedStreamFallsBackToTheTextureView() {
        SurfaceRequest request = request(DynamicRange.HLG_10_BIT);
        provide(request);

        request.updateTransformationInfo(information(false));
        idle();
        assertEquals(GENERATION, host.refused);
        assertNull(host.lease);
        assertEquals(1, invalidations);
        assertNull("it is not positioned on the HDR surface", host.information);

        // Never handed over, so the lease goes at once, and the view settles back to SDR.
        settle();
        assertFalse(hdrSurface.isShowing());
        assertEquals(View.VISIBLE, textureView.getVisibility());
        assertEquals(ActivityInfo.COLOR_MODE_DEFAULT, activity.getWindow().getColorMode());
    }

    /**
     * Once the surface is CameraX's, the lease is kept until CameraX lets go of it, so nothing is
     * left writing into a surface that has gone.
     */
    @Test
    public void anUnrotatedStreamAlreadyHandedOverKeepsItsLeaseUntilCameraXIsDone() {
        SurfaceRequest request = request(DynamicRange.HLG_10_BIT);
        provide(request);
        idle();

        request.updateTransformationInfo(information(false));
        settle();
        assertEquals(1, invalidations);
        assertNotNull(hdrSurface.getSurfaceView());
        assertEquals(View.VISIBLE, hdrSurface.getSurfaceView().getVisibility());

        request.getDeferrableSurface().close();
        settle();
        assertEquals(View.GONE, hdrSurface.getSurfaceView().getVisibility());
    }

    @Test
    public void aStreamNoLongerCurrentIsRefusedTheSurface() {
        SurfaceRequest request = request(DynamicRange.HLG_10_BIT);
        provide(request);
        host.current = false;

        idle();
        assertTrue(request.isServiced());
        assertNoSurface(request);
        settle();
        assertFalse(hdrSurface.isShowing());
    }

    @Test
    public void soIsOneWhoseLeaseANewerStreamHasTaken() {
        SurfaceRequest request = request(DynamicRange.HLG_10_BIT);
        provide(request);
        host.lease = null;

        idle();
        assertNoSurface(request);
    }

    // ---------- Giving the surface up ----------

    @Test
    public void theSurfaceIsGivenUpOnceCameraXIsDoneWithIt() {
        SurfaceRequest request = request(DynamicRange.HLG_10_BIT);
        provide(request);
        idle();
        request.updateTransformationInfo(information(true));
        idle();

        request.getDeferrableSurface().close();
        settle();
        assertFalse(hdrSurface.isShowing());
        assertEquals(View.GONE, hdrSurface.getSurfaceView().getVisibility());
        assertEquals(View.VISIBLE, textureView.getVisibility());
        assertEquals(ActivityInfo.COLOR_MODE_DEFAULT, activity.getWindow().getColorMode());

        // And CameraX's listener is cleared, so a late transform reaches nothing.
        host.information = null;
        request.updateTransformationInfo(information(true));
        idle();
        assertNull(host.information);
    }

    @Test
    public void aRequestCameraXCancelsGivesUpItsLease() {
        SurfaceRequest request = request(DynamicRange.HLG_10_BIT);
        provide(request);

        // Cancelled before the surface exists, as a rebind does.
        request.getDeferrableSurface().close();
        settle();
        assertFalse(hdrSurface.isShowing());
        assertEquals(View.GONE, hdrSurface.getSurfaceView().getVisibility());
    }

    /** A hidden window destroys the surface; CameraX is asked for a request for the next one. */
    @Test
    public void aLostSurfaceAsksCameraXForANewRequest() {
        SurfaceRequest request = request(DynamicRange.HLG_10_BIT);
        provide(request);
        idle();

        ShadowSizedSurfaceView shadow = Shadow.extract(hdrSurface.getSurfaceView());
        shadow.destroySurface();
        assertEquals(1, invalidations);
    }

    /** One stream taking over from another: the old one closes, the new one keeps the surface. */
    @Test
    public void aNewStreamTakesTheSurfaceWithoutGoingBackToSdr() throws Exception {
        SurfaceRequest first = request(DynamicRange.HLG_10_BIT);
        provide(first);
        idle();

        SurfaceRequest second = request(DynamicRange.HLG_10_BIT);
        provide(second);
        first.getDeferrableSurface().close();
        idle();
        assertNotNull(second.getDeferrableSurface().getSurface().get());
        settle();
        assertTrue(hdrSurface.isShowing());
        assertEquals(ActivityInfo.COLOR_MODE_HDR, activity.getWindow().getColorMode());
    }

    // ---------- Helpers ----------

    private void provide(SurfaceRequest request) {
        new HdrDisplaySurface(host, hdrSurface, mainExecutor, GENERATION, request).provide();
    }

    private SurfaceRequest request(DynamicRange range) {
        SurfaceRequest request = new SurfaceRequest(STREAM, mock(CameraInternal.class), range,
                SurfaceRequest.FRAME_RATE_RANGE_UNSPECIFIED, () -> invalidations++);
        requests.add(request);
        return request;
    }

    /** Ends every request's session, as CameraX does once it is done with them. */
    @After
    public void endRequests() {
        for (SurfaceRequest request : requests) {
            request.willNotProvideSurface();
            request.getDeferrableSurface().close();
        }
        idle();
        requests.clear();
    }

    private static SurfaceRequest.TransformationInfo information(boolean cameraTransform) {
        return SurfaceRequest.TransformationInfo.of(new Rect(0, 0, STREAM.getWidth(),
                STREAM.getHeight()), 90, Surface.ROTATION_0, cameraTransform, new Matrix(),
                false);
    }

    private static void assertNoSurface(SurfaceRequest request) {
        try {
            request.getDeferrableSurface().getSurface().get();
            throw new AssertionError("the request was given a surface");
        } catch (ExecutionException | InterruptedException expected) {
            // Refused, as willNotProvideSurface does.
        }
    }

    private void makeTheDisplayHdr() {
        Display display = root.getDisplay();
        Shadows.shadowOf(display).setDisplayHdrCapabilities(display.getDisplayId(),
                1000f, 500f, 0.0005f, Display.HdrCapabilities.HDR_TYPE_HLG,
                Display.HdrCapabilities.HDR_TYPE_HDR10);
    }

    private static void idle() {
        ShadowLooper.shadowMainLooper().idle();
    }

    /** Runs past the HDR surface's settle delay, after which a surface nobody holds goes. */
    private static void settle() {
        idle();
        ShadowLooper.shadowMainLooper().idleFor(Duration.ofSeconds(1));
    }

    /** The module, as far as a stream sees it. */
    private static final class FakeHost implements HdrDisplaySurface.Host {
        /** Whether the bind is current. */
        boolean current = true;
        /** The lease the display stream holds. */
        @Nullable HdrSurface.Lease lease;
        /** The bind refused HDR, or -1. */
        long refused = -1;
        /** The resolution last positioned. */
        @Nullable Size resolution;
        /** The transform last positioned with. */
        @Nullable SurfaceRequest.TransformationInfo information;

        @Override
        public boolean isCurrent(long generation) {
            return current && generation == GENERATION;
        }

        @Nullable
        @Override
        public HdrSurface.Lease getHdrLease() {
            return lease;
        }

        @Override
        public void setHdrLease(@Nullable HdrSurface.Lease lease) {
            this.lease = lease;
        }

        @Override
        public void refuseHdr(long generation) {
            refused = generation;
        }

        @Override
        public void onTransformationInfo(@NonNull Size resolution,
                @NonNull SurfaceRequest.TransformationInfo information) {
            this.resolution = resolution;
            this.information = information;
        }
    }
}
