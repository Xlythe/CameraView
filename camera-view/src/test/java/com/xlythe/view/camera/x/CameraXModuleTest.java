package com.xlythe.view.camera.x;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import android.graphics.ImageFormat;
import android.graphics.Matrix;
import android.graphics.Rect;
import android.graphics.RectF;
import android.hardware.camera2.CameraCharacteristics;
import android.hardware.camera2.params.StreamConfigurationMap;
import android.location.Location;
import android.media.Image;
import android.media.MediaFormat;
import android.util.Size;
import android.view.Surface;

import androidx.annotation.OptIn;
import androidx.camera.core.CameraSelector;
import androidx.camera.core.ExperimentalLensFacing;
import androidx.camera.core.ExperimentalZeroShutterLag;
import androidx.camera.core.ImageAnalysis;
import androidx.camera.core.ImageCapture;
import androidx.camera.core.Preview;
import androidx.camera.core.UseCase;
import androidx.camera.core.resolutionselector.AspectRatioStrategy;
import androidx.camera.core.resolutionselector.ResolutionSelector;
import androidx.camera.core.resolutionselector.ResolutionStrategy;
import androidx.camera.video.FileOutputOptions;
import androidx.camera.video.OutputOptions;
import androidx.camera.video.Quality;
import androidx.camera.video.Recorder;
import androidx.exifinterface.media.ExifInterface;

import androidx.annotation.NonNull;

import com.xlythe.view.camera.Burst;
import com.xlythe.view.camera.CameraView;
import com.xlythe.view.camera.Exif;
import com.xlythe.view.camera.ExifCaptureParameters;
import com.xlythe.view.camera.ExifFixtures;
import com.xlythe.view.camera.FrameStream;
import com.xlythe.view.camera.shadow.ShadowConcurrentCameraManager;
import com.xlythe.view.camera.stream.VideoRecorder;
import com.xlythe.view.camera.v2.FakeCamera2;

import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.RuntimeEnvironment;
import org.robolectric.annotation.Config;
import org.robolectric.shadow.api.Shadow;
import org.robolectric.shadows.ShadowCameraCharacteristics;
import org.robolectric.shadows.ShadowLooper;

import java.io.File;
import java.io.IOException;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

@RunWith(RobolectricTestRunner.class)
@Config(sdk = {29, 37})
public final class CameraXModuleTest {
    /** A sensor-oriented 16:9 buffer, the shape CameraX hands back for a 16:9 preview. */
    private static final Size LANDSCAPE_BUFFER = new Size(1920, 1080);
    /** The whole buffer, which is the crop CameraX reports when no ViewPort is set. */
    private static final Rect FULL_CROP = new Rect(0, 0, 1920, 1080);

    /**
     * Frame analysis bound as a Preview gives way to a recording, which would have CameraX draw
     * the frames it reads with OpenGL, into buffers it cannot lock as YUV. Any other stream, an
     * encoder's, stays.
     */
    @Test
    public void frameAnalysisGivesWayToARecording() throws Exception {
        AtomicReference<VideoRecorder.SurfaceProvider> attached = new AtomicReference<>();
        CountDownLatch asked = new CountDownLatch(1);
        FrameStream stream = FrameStream.forLibrary(new VideoRecorder.Canvas() {
            @Override
            public void attachSurface(VideoRecorder.SurfaceProvider surfaceProvider) {
                attached.set(surfaceProvider);
                asked.countDown();
            }

            @Override
            public void detachSurface(VideoRecorder.SurfaceProvider surfaceProvider) {}
        }, new FrameStream.Params(), frame -> {});
        stream.start();
        try {
            assertTrue(asked.await(5, TimeUnit.SECONDS));
        } finally {
            stream.close();
        }
        VideoRecorder.SurfaceProvider frames = attached.get();
        VideoRecorder.SurfaceProvider encoder = (width, height, orientation, flipped) -> null;

        assertTrue(CameraXModule.shouldBindStream(frames, false /* recording */));
        assertFalse("frames give way to a recording",
                CameraXModule.shouldBindStream(frames, true /* recording */));
        assertTrue(CameraXModule.shouldBindStream(encoder, false /* recording */));
        assertTrue("an encoder's stream stays",
                CameraXModule.shouldBindStream(encoder, true /* recording */));
    }

    /**
     * The analysis slot goes to the first frame stream whose frames are YUV, which is what an
     * analysis reads. An encoder's stream, and frames in another format, stay Previews.
     */
    @Test
    public void theAnalysisSlotGoesToTheFirstYuvFrameStream() {
        VideoRecorder.SurfaceProvider encoder = (width, height, orientation, flipped) -> null;
        FrameStream.FrameSurfaceProvider gpu = new FakeFrames(ImageFormat.PRIVATE);
        FrameStream.FrameSurfaceProvider first = new FakeFrames(ImageFormat.YUV_420_888);
        FrameStream.FrameSurfaceProvider second = new FakeFrames(ImageFormat.YUV_420_888);

        assertEquals(first,
                CameraXModule.streamToAnalyze(Arrays.asList(encoder, gpu, first, second)));
        assertEquals(second, CameraXModule.streamToAnalyze(Arrays.asList(second, first)));
        assertNull("nothing for the slot to read",
                CameraXModule.streamToAnalyze(Arrays.asList(encoder, gpu)));
        assertNull(CameraXModule.streamToAnalyze(Collections.emptyList()));
    }

    /**
     * Frame analysis joins a recording only where the camera holds it beside everything else the
     * recording binds, and otherwise leaves that bind exactly as it was: the frames pause, and the
     * recording keeps its still.
     */
    @Test
    public void frameAnalysisJoinsARecordingOnlyWhereTheCameraHoldsIt() {
        UseCase preview = new Preview.Builder().build();
        UseCase still = new ImageCapture.Builder().build();
        UseCase analysis = new ImageAnalysis.Builder().build();
        List<List<UseCase>> asked = new ArrayList<>();

        List<UseCase> held = new ArrayList<>(Arrays.asList(preview, still));
        assertTrue(CameraXModule.joinsRecording(held, analysis, useCases -> {
            asked.add(new ArrayList<>(useCases));
            return true;
        }));
        assertEquals(Arrays.asList(preview, still, analysis), held);
        assertEquals("the camera is asked about the set with the analysis in it",
                Collections.singletonList(Arrays.asList(preview, still, analysis)), asked);

        List<UseCase> refused = new ArrayList<>(Arrays.asList(preview, still));
        assertFalse(CameraXModule.joinsRecording(refused, analysis, useCases -> false));
        assertEquals("the recording's bind is left as it was",
                Arrays.asList(preview, still), refused);
    }

    /**
     * A recording beside frame analysis, on a camera that holds everything, asks the camera once:
     * each answer takes CameraX tens of milliseconds, and the recording waits for the bind.
     */
    @Test
    public void aRecordingACameraHoldsWholeAsksItOnce() {
        UseCase preview = new Preview.Builder().build();
        // Stands in for the recording, which only has to be one of the use cases.
        UseCase recording = new ImageAnalysis.Builder().build();
        UseCase still = new ImageCapture.Builder().build();
        UseCase analysis = new ImageAnalysis.Builder().build();
        List<List<UseCase>> asked = new ArrayList<>();
        List<UseCase> useCases = new ArrayList<>(Arrays.asList(preview, recording, still));

        CameraXModule.RecordingFit fit = CameraXModule.fitBesideRecording(useCases, still,
                analysis, null, new CameraXModule.AskedOnce(set -> {
                    asked.add(new ArrayList<>(set));
                    return true;
                }));

        assertTrue(fit.still);
        assertTrue(fit.streamAnalysis);
        assertEquals(Arrays.asList(preview, recording, still, analysis), useCases);
        assertEquals("asked once, about everything",
                Collections.singletonList(Arrays.asList(preview, recording, still, analysis)),
                asked);
    }

    /** A camera that can't hold the analysis beside the recording keeps the still, as before. */
    @Test
    public void aRecordingKeepsItsStillOverTheAnalysis() {
        UseCase preview = new Preview.Builder().build();
        // Stands in for the recording, which only has to be one of the use cases.
        UseCase recording = new ImageAnalysis.Builder().build();
        UseCase still = new ImageCapture.Builder().build();
        UseCase analysis = new ImageAnalysis.Builder().build();
        List<List<UseCase>> asked = new ArrayList<>();
        List<UseCase> useCases = new ArrayList<>(Arrays.asList(preview, recording, still));

        CameraXModule.RecordingFit fit = CameraXModule.fitBesideRecording(useCases, still,
                analysis, null, new CameraXModule.AskedOnce(set -> {
                    asked.add(new ArrayList<>(set));
                    return set.size() <= 3;
                }));

        assertTrue(fit.still);
        assertFalse("the frames pause for the recording", fit.streamAnalysis);
        assertEquals(Arrays.asList(preview, recording, still), useCases);
        assertEquals("each set asked about once", 2, asked.size());
    }

    /**
     * A camera that can't hold a still beside the recording records without it, and the
     * analysis joins where it fits there.
     */
    @Test
    public void aRecordingWithoutRoomForAStillKeepsTheAnalysis() {
        UseCase preview = new Preview.Builder().build();
        // Stands in for the recording, which only has to be one of the use cases.
        UseCase recording = new ImageAnalysis.Builder().build();
        UseCase still = new ImageCapture.Builder().build();
        UseCase analysis = new ImageAnalysis.Builder().build();
        List<UseCase> useCases = new ArrayList<>(Arrays.asList(preview, recording, still));

        CameraXModule.RecordingFit fit = CameraXModule.fitBesideRecording(useCases, still,
                analysis, null, new CameraXModule.AskedOnce(set -> !set.contains(still)));

        assertFalse(fit.still);
        assertTrue(fit.streamAnalysis);
        assertEquals(Arrays.asList(preview, recording, analysis), useCases);
    }

    /**
     * The module's own analysis, the barcode scanner's, is asked about with the still once, not
     * again on its own, and gives way last.
     */
    @Test
    public void theScannersAnalysisIsAskedAboutOnceBesideARecording() {
        UseCase preview = new Preview.Builder().build();
        // Stands in for the recording, which only has to be one of the use cases.
        UseCase recording = new ImageAnalysis.Builder().build();
        UseCase still = new ImageCapture.Builder().build();
        UseCase scanner = new ImageAnalysis.Builder().build();
        List<List<UseCase>> asked = new ArrayList<>();
        List<UseCase> held = new ArrayList<>(Arrays.asList(preview, recording, still, scanner));

        CameraXModule.RecordingFit fit = CameraXModule.fitBesideRecording(held, still, null,
                scanner, new CameraXModule.AskedOnce(set -> {
                    asked.add(new ArrayList<>(set));
                    return true;
                }));

        assertTrue(fit.still);
        assertTrue(fit.imageAnalysis);
        assertEquals(1, asked.size());

        List<UseCase> tight = new ArrayList<>(Arrays.asList(preview, recording, still, scanner));
        fit = CameraXModule.fitBesideRecording(tight, still, null, scanner,
                new CameraXModule.AskedOnce(set -> set.size() <= 2));
        assertFalse(fit.still);
        assertFalse(fit.imageAnalysis);
        assertEquals("the recording keeps its preview", Arrays.asList(preview, recording),
                tight);
    }

    /** A frame stream as a backend sees it, reading frames in one format. */
    private static final class FakeFrames implements FrameStream.FrameSurfaceProvider {
        /** The format its frames are read in. */
        private final int mImageFormat;

        FakeFrames(int imageFormat) {
            mImageFormat = imageFormat;
        }

        @Override
        public Surface getSurface(int width, int height, int orientation, boolean flipped) {
            return null;
        }

        @Override
        public int getImageFormat() {
            return mImageFormat;
        }

        @Override
        public void offerFrame(@NonNull Image image, int orientation, boolean flipped,
                @NonNull Runnable release) {
            release.run();
        }
    }

    /**
     * Asked for a lens the device lacks, CameraX opens the one it has, as Camera2 and the old API
     * do, rather than failing to bind.
     */
    @Test
    public void aMissingLensGivesWayToTheOneThereIs() {
        assertFalse("no front camera", CameraXModule.lensToOpen(true, false, true));
        assertTrue("no back camera", CameraXModule.lensToOpen(false, true, false));
        assertTrue(CameraXModule.lensToOpen(true, true, true));
        assertFalse(CameraXModule.lensToOpen(false, true, true));
        assertTrue("with neither, the request stands",
                CameraXModule.lensToOpen(true, false, false));
    }

    /**
     * An external camera asked for but not plugged in gives way to the back lens, or the front
     * with no back, as Camera2 opens the camera there is; one plugged in is opened.
     */
    @Test
    @OptIn(markerClass = ExperimentalLensFacing.class)
    public void aMissingExternalCameraGivesWayToABuiltInOne() {
        int external = CameraSelector.LENS_FACING_EXTERNAL;
        assertEquals(external, CameraXModule.lensToOpen(external, true, true, true));
        assertEquals(CameraSelector.LENS_FACING_BACK,
                CameraXModule.lensToOpen(external, true, true, false));
        assertEquals(CameraSelector.LENS_FACING_FRONT,
                CameraXModule.lensToOpen(external, true, false, false));
        assertEquals("with no camera at all, the request stands",
                external, CameraXModule.lensToOpen(external, false, false, false));
        assertEquals("a missing front lens gives way to the back one",
                CameraSelector.LENS_FACING_BACK, CameraXModule.lensToOpen(
                        CameraSelector.LENS_FACING_FRONT, false, true, true));
        assertEquals(CameraSelector.LENS_FACING_FRONT, CameraXModule.lensToOpen(
                CameraSelector.LENS_FACING_BACK, true, false, false));
    }

    @Test
    public void surfaceCoordinatesConvertCameraViewRangeAndClamp() {
        assertEquals(0f, CameraXMath.toSurfaceCoordinate(-1000, 400), 0f);
        assertEquals(200f, CameraXMath.toSurfaceCoordinate(0, 400), 0f);
        assertEquals(400f, CameraXMath.toSurfaceCoordinate(1000, 400), 0f);
        assertEquals(0f, CameraXMath.toSurfaceCoordinate(-2000, 400), 0f);
        assertEquals(400f, CameraXMath.toSurfaceCoordinate(2000, 400), 0f);
    }

    @Test
    public void surfaceCoordinateHandlesMissingLayout() {
        assertEquals(0f, CameraXMath.toSurfaceCoordinate(0, 0), 0f);
        assertEquals(0f, CameraXMath.toSurfaceCoordinate(0, -1), 0f);
    }

    @Test
    public void meteringSizeUsesLargestDimensionAndClamps() {
        assertEquals(0.15f, CameraXMath.toMeteringSize(new Rect(-150, -100, 150, 100)), 0.0001f);
        assertEquals(0.01f, CameraXMath.toMeteringSize(new Rect()), 0f);
        assertEquals(1f, CameraXMath.toMeteringSize(new Rect(-2000, -2000, 2000, 2000)), 0f);
    }

    @Test
    public void rotationsNormalizeIntoASingleTurn() {
        assertEquals(0, CameraXMath.within360(0));
        assertEquals(270, CameraXMath.within360(-90));
        assertEquals(90, CameraXMath.within360(450));
        assertEquals(180, CameraXMath.within360(-180));
    }

    @Test
    public void quarterTurnsTransposeTheBuffer() {
        assertEquals(new Size(1080, 1920), CameraXMath.rotateSize(LANDSCAPE_BUFFER, 90));
        assertEquals(new Size(1080, 1920), CameraXMath.rotateSize(LANDSCAPE_BUFFER, 270));
        assertEquals(LANDSCAPE_BUFFER, CameraXMath.rotateSize(LANDSCAPE_BUFFER, 0));
        assertEquals(LANDSCAPE_BUFFER, CameraXMath.rotateSize(LANDSCAPE_BUFFER, 180));
    }

    /**
     * The camera already turns the buffer by the sensor orientation, so only the display rotation
     * is left. These are the values androidx.camera.view.PreviewTransformation arrives at.
     */
    @Test
    public void remainingRotationOnlyUndoesTheDisplayRotation() {
        // Back camera, sensor 90. Portrait leaves nothing, landscape leaves -90.
        assertEquals(0, CameraXMath.remainingRotationDegrees(90, 90, false));
        assertEquals(270, CameraXMath.remainingRotationDegrees(0, 90, false));
        // Front camera, sensor 270, mirrored. The same leftovers, despite the other convention.
        assertEquals(0, CameraXMath.remainingRotationDegrees(270, 270, true));
        assertEquals(270, CameraXMath.remainingRotationDegrees(0, 270, true));
        // A front camera with mirroring turned off reverses the direction.
        assertEquals(90, CameraXMath.remainingRotationDegrees(0, 270, false));
    }

    @Test
    public void identityTransformPreservesMatchingBufferAndView() {
        Matrix transform = CameraXMath.createTextureTransform(
                new Size(400, 300), new Rect(0, 0, 400, 300), 0, false, false, 0, 400, 300);
        RectF mapped = new RectF(0, 0, 400, 300);
        transform.mapRect(mapped);
        assertEquals(new RectF(0, 0, 400, 300), mapped);
    }

    @Test
    public void rotatedTransformCenterCropsIntoView() {
        Matrix transform = CameraXMath.createTextureTransform(
                new Size(400, 300), new Rect(0, 0, 400, 300), 90, false, false, 0, 300, 400);
        assertFalse(transform.isIdentity());
        float[] center = {150f, 200f};
        transform.mapPoints(center);
        assertTrue(Float.isFinite(center[0]));
        assertTrue(Float.isFinite(center[1]));
    }

    /**
     * A 16:9 preview in a 16:9 portrait view needs no correction at all, because the camera has
     * already turned the buffer upright. Turning it again here lays the preview on its side.
     */
    @Test
    public void cameraTransformedPreviewNeedsNoCorrectionWhenTheAspectRatioMatches() {
        Matrix transform = CameraXMath.createTextureTransform(
                LANDSCAPE_BUFFER, FULL_CROP, 90, false, true, 90, 1080, 1920);
        assertTrue(transform.isIdentity());
    }

    /** The same holds for a mirrored front camera, whose flip the camera has also applied. */
    @Test
    public void cameraTransformedPreviewDoesNotMirrorTwice() {
        Matrix transform = CameraXMath.createTextureTransform(
                LANDSCAPE_BUFFER, FULL_CROP, 270, true, true, 270, 1080, 1920);
        assertTrue(transform.isIdentity());
    }

    /**
     * On a taller view the preview is scaled up and centred so it fills the view without being
     * stretched. These are the exact bounds Camera2Module.transformPreview produces, which is what
     * keeps the two backends interchangeable.
     */
    @Test
    public void cameraTransformedPreviewCenterCropsLikeCamera2() {
        Matrix transform = CameraXMath.createTextureTransform(
                LANDSCAPE_BUFFER, FULL_CROP, 90, false, true, 90, 1080, 2400);
        RectF mapped = new RectF(0, 0, 1080, 2400);
        transform.mapRect(mapped);
        assertEquals(-135f, mapped.left, 0.5f);
        assertEquals(0f, mapped.top, 0.5f);
        assertEquals(1215f, mapped.right, 0.5f);
        assertEquals(2400f, mapped.bottom, 0.5f);
    }

    /** Without a camera transform CameraX expects the full rotation to be applied here. */
    @Test
    public void previewWithoutCameraTransformStillAppliesTheFullRotation() {
        Matrix withTransform = CameraXMath.createTextureTransform(
                LANDSCAPE_BUFFER, FULL_CROP, 90, false, true, 90, 1080, 1920);
        Matrix withoutTransform = CameraXMath.createTextureTransform(
                LANDSCAPE_BUFFER, FULL_CROP, 90, false, false, 90, 1080, 1920);
        assertFalse(withoutTransform.isIdentity());
        assertFalse(withTransform.equals(withoutTransform));
    }

    @Test
    public void degenerateGeometryFallsBackToTheIdentity() {
        assertTrue(CameraXMath.createTextureTransform(
                new Size(0, 0), FULL_CROP, 90, false, true, 90, 1080, 1920).isIdentity());
        assertTrue(CameraXMath.createTextureTransform(
                LANDSCAPE_BUFFER, new Rect(), 90, false, true, 90, 1080, 1920).isIdentity());
        assertTrue(CameraXMath.createTextureTransform(
                LANDSCAPE_BUFFER, FULL_CROP, 90, false, true, 90, 0, 0).isIdentity());
    }

    @Test
    public void qualityPrioritiesAreOrderedAndNeverEmpty() {
        assertEquals(Arrays.asList(Quality.UHD, Quality.FHD, Quality.HD, Quality.SD),
                CameraXModule.videoQualityPriority(CameraView.Quality.MAX));
        assertEquals(Arrays.asList(Quality.FHD, Quality.HD, Quality.SD),
                CameraXModule.videoQualityPriority(CameraView.Quality.HIGH));
        assertEquals(Arrays.asList(Quality.HD, Quality.SD),
                CameraXModule.videoQualityPriority(CameraView.Quality.MEDIUM));
        assertEquals(Arrays.asList(Quality.SD),
                CameraXModule.videoQualityPriority(CameraView.Quality.LOW));
    }

    @Test
    public void imageQualityTargetsAreDistinct() {
        assertEquals(new Size(1920, 1080), CameraXModule.imageTargetSize(CameraView.Quality.HIGH));
        assertEquals(new Size(1280, 720), CameraXModule.imageTargetSize(CameraView.Quality.MEDIUM));
        assertEquals(new Size(720, 480), CameraXModule.imageTargetSize(CameraView.Quality.LOW));
    }

    /** An effect gives way to a custom stream, whose second Preview CameraX cannot tell apart. */
    @Test
    public void anEffectGivesWayOnlyToACustomStream() {
        assertTrue("the ordinary case binds an effect",
                CameraXModule.canBindFrameEffect(false));
        assertFalse("a custom stream needs a second Preview CameraX cannot tell apart",
                CameraXModule.canBindFrameEffect(true));
    }

    /**
     * A recording is drawn through our own render thread where CameraX would draw it through its
     * processor, whose stuck output close keeps the microphone for good: a crop to the view, or a
     * front lens it mirrors for. HDR stays with CameraX, which draws every range, and so does a
     * recording beside another camera.
     */
    @Test
    public void aRecordingIsDrawnByUsWhereCameraXWouldDrawIt() {
        assertTrue("cropped to the view",
                CameraXModule.routesRecordingThroughHost(false, true, false, true));
        assertTrue("mirrored for a front lens",
                CameraXModule.routesRecordingThroughHost(false, true, true, false));
        assertFalse("neither cropped nor mirrored, so CameraX draws nothing",
                CameraXModule.routesRecordingThroughHost(false, true, false, false));
        assertFalse("HDR", CameraXModule.routesRecordingThroughHost(false, false, true, true));
        assertFalse("beside another camera",
                CameraXModule.routesRecordingThroughHost(true, true, true, true));
    }

    /**
     * Through a caller's renderer, an SDR recording is drawn from a stream of its own beside the
     * renderer's preview, rather than copied into the encoder by CameraX's sharing processor, whose
     * stuck output close keeps the microphone for good (#635). HDR stays on the shared output, which
     * the renderer draws in HLG, and so does a recording beside another camera.
     */
    @Test
    public void aRecordingThroughARendererIsDrawnFromItsOwnStream() {
        assertTrue(CameraXModule.drawsRecordingFromItsOwnStream(false, true));
        assertFalse("HDR", CameraXModule.drawsRecordingFromItsOwnStream(false, false));
        assertFalse("beside another camera",
                CameraXModule.drawsRecordingFromItsOwnStream(true, true));
    }

    /**
     * While frames are drawn the still is built as a JPEG whatever format was asked for, as it is
     * on Camera2. CameraX throws out of a bind that pairs an effect with a raw or Ultra HDR still,
     * so getting this wrong costs the camera, not the effect.
     */
    @Test
    public void aDrawnStillIsBuiltAsAJpegWhateverTheFormat() {
        for (CameraView.PictureFormat format : CameraView.PictureFormat.values()) {
            assertEquals(format + " while drawing", CameraView.PictureFormat.JPEG,
                    CameraXModule.boundPictureFormat(format, true, false));
            assertEquals(format + " otherwise", format,
                    CameraXModule.boundPictureFormat(format, false, false));
        }
    }

    /**
     * Beside a recording the still is a JPEG too, as it is on Camera2, which takes neither RAW nor
     * Ultra HDR while recording. CameraX used to try the format asked for.
     */
    @Test
    public void aStillBesideARecordingIsBuiltAsAJpeg() {
        for (CameraView.PictureFormat format : CameraView.PictureFormat.values()) {
            assertEquals(format + " beside a recording", CameraView.PictureFormat.JPEG,
                    CameraXModule.boundPictureFormat(format, false, true));
        }
    }

    /**
     * Below MAX the sizes within the quality's bound come first, whatever their shape, and the
     * rest stay behind them in CameraX's order, as a fallback.
     */
    @Test
    public void aQualitysBoundComesBeforeTheShapeCameraXPrefers() {
        List<Size> sizes = Arrays.asList(new Size(1280, 720), new Size(1920, 1080),
                new Size(640, 480), new Size(320, 240), new Size(1856, 1392));

        assertEquals(Arrays.asList(new Size(640, 480), new Size(320, 240), new Size(1280, 720),
                        new Size(1920, 1080), new Size(1856, 1392)),
                CameraXModule.withinBoundFirst(sizes, CameraXModule.imageBound(
                        CameraView.Quality.LOW)));
        assertEquals("a portrait size is held to the bound turned", Arrays.asList(
                        new Size(480, 640), new Size(1080, 1920)),
                CameraXModule.withinBoundFirst(Arrays.asList(new Size(1080, 1920),
                        new Size(480, 640)), new Size(640, 480)));
        assertEquals(new Size(1920, 1080), CameraXModule.imageBound(CameraView.Quality.HIGH));
        assertEquals(new Size(1280, 720), CameraXModule.imageBound(CameraView.Quality.MEDIUM));
    }

    /**
     * A picture comes from kept frames where the camera keeps them, below MAX and for anything
     * but RAW. A drawn still is no exception, since it is taken apart from the effect and drawn
     * after: taken without kept frames, it came out smaller than the undrawn picture.
     */
    @OptIn(markerClass = ExperimentalZeroShutterLag.class)
    @Test
    public void aStillIsTakenFromKeptFramesWhereTheCameraKeepsThem() {
        assertEquals(ImageCapture.CAPTURE_MODE_ZERO_SHUTTER_LAG, CameraXModule.captureMode(
                CameraView.Quality.HIGH, true, CameraView.PictureFormat.JPEG));
        assertEquals(ImageCapture.CAPTURE_MODE_MINIMIZE_LATENCY, CameraXModule.captureMode(
                CameraView.Quality.HIGH, false, CameraView.PictureFormat.JPEG));
        assertEquals(ImageCapture.CAPTURE_MODE_MINIMIZE_LATENCY, CameraXModule.captureMode(
                CameraView.Quality.HIGH, true, CameraView.PictureFormat.RAW));
        assertEquals(ImageCapture.CAPTURE_MODE_MAXIMIZE_QUALITY, CameraXModule.captureMode(
                CameraView.Quality.MAX, true, CameraView.PictureFormat.JPEG));
    }

    /**
     * Kept frames are used for a picture only where the camera reprocesses them into its format:
     * the API 37 emulator keeps frames and writes Ultra HDR, but fails the camera when asked to
     * turn the one into the other.
     */
    @Test
    public void keptFramesAreReprocessedOnlyIntoWhatTheCameraLists() {
        assertTrue(CameraXModule.reprocessesInto(
                new int[] {ImageFormat.JPEG, ImageFormat.YUV_420_888}, ImageFormat.JPEG));
        assertFalse("a kept frame reprocessed into JPEG and YUV is not one into JPEG_R",
                CameraXModule.reprocessesInto(new int[] {ImageFormat.JPEG, ImageFormat.YUV_420_888},
                        ImageFormat.JPEG_R));
        assertFalse("a camera that cannot say keeps nothing for it",
                CameraXModule.reprocessesInto(null, ImageFormat.JPEG));
    }

    /**
     * A capture whose Exif has no room for the camera's own tags keeps the picture and the rest
     * of its metadata, rather than passing the save's complaint on.
     */
    @Test
    public void aCaptureIsKeptWhenItsTagsDoNotFit() throws IOException {
        File file = File.createTempFile("camerax", ".jpg");
        file.deleteOnExit();
        Files.write(file.toPath(), ExifFixtures.overfullCapture());

        CameraXModule.writeExif(RuntimeEnvironment.getApplication(), file, null,
                new ExifCaptureParameters());

        Exif saved = new Exif(file);
        assertNotNull(saved.getAttribute(ExifInterface.TAG_DATETIME_ORIGINAL));
        assertNull(saved.getTag(ExifFixtures.TAG_UNDEFINED_BY_ANY_STANDARD));
    }

    /**
     * A capture with no location to tag keeps none the camera wrote of its own accord, as the
     * emulator's camera writes 0, 0 where nothing asked it for a fix.
     */
    @Test
    public void aCaptureWithoutALocationKeepsNoneTheCameraWrote() throws IOException {
        File file = File.createTempFile("camerax", ".jpg");
        file.deleteOnExit();
        Files.write(file.toPath(), ExifFixtures.exifJpeg(false));
        ExifInterface camera = new ExifInterface(file.getAbsolutePath());
        camera.setLatLong(0, 0);
        camera.saveAttributes();
        assertNotNull(new ExifInterface(file.getAbsolutePath()).getLatLong());

        CameraXModule.writeExif(RuntimeEnvironment.getApplication(), file, null,
                new ExifCaptureParameters());

        ExifInterface saved = new ExifInterface(file.getAbsolutePath());
        assertNull(saved.getLatLong());
        assertNull(saved.getAttribute(ExifInterface.TAG_GPS_LATITUDE));
        assertNotNull("the rest of the Exif is still written",
                saved.getAttribute(ExifInterface.TAG_DATETIME_ORIGINAL));
    }

    /**
     * MAX asks for the largest still the camera gives, slow sizes included, whatever the view's
     * shape: on a 4:3 view held to a 4K bound it used to settle for 1920x1440 on a 12 MP sensor.
     */
    @Test
    public void aMaxStillIsTheLargestOfAnyShape() {
        ResolutionSelector selector = CameraXModule.imageResolutionSelector(
                CameraView.Quality.MAX, AspectRatioStrategy.RATIO_16_9_FALLBACK_AUTO_STRATEGY,
                false /* keepsRatio */);

        assertEquals(ResolutionStrategy.HIGHEST_AVAILABLE_STRATEGY,
                selector.getResolutionStrategy());
        assertEquals(ResolutionSelector.PREFER_HIGHER_RESOLUTION_OVER_CAPTURE_RATE,
                selector.getAllowedResolutionMode());
        assertEquals(Arrays.asList(new Size(4080, 3060), new Size(4000, 2252),
                        new Size(3840, 2160), new Size(1920, 1440)),
                selector.getResolutionFilter().filter(Arrays.asList(new Size(4000, 2252),
                        new Size(3840, 2160), new Size(1920, 1440), new Size(4080, 3060)), 90));
    }

    /**
     * A MAX still with a ratio asked for is the largest of that ratio, since no view port crops
     * it: 16:9 on the API 37 emulator, which lists 1280x720 and 1280x960, came out 4:3 when the
     * sizes were put largest first.
     */
    @Test
    public void aMaxStillWithARatioIsTheLargestOfThatRatio() {
        ResolutionSelector selector = CameraXModule.imageResolutionSelector(
                CameraView.Quality.MAX, AspectRatioStrategy.RATIO_16_9_FALLBACK_AUTO_STRATEGY,
                true /* keepsRatio */);

        assertEquals(ResolutionStrategy.HIGHEST_AVAILABLE_STRATEGY,
                selector.getResolutionStrategy());
        assertEquals(ResolutionSelector.PREFER_HIGHER_RESOLUTION_OVER_CAPTURE_RATE,
                selector.getAllowedResolutionMode());
        // CameraX hands the filter the sizes of the asked ratio first, largest first.
        assertEquals(Arrays.asList(new Size(1280, 720), new Size(1280, 960)),
                selector.getResolutionFilter().filter(Arrays.asList(new Size(1280, 720),
                        new Size(1280, 960)), 90));
        assertEquals(Arrays.asList(new Size(4000, 2252), new Size(3840, 2160),
                        new Size(4080, 3060), new Size(1920, 1440)),
                selector.getResolutionFilter().filter(Arrays.asList(new Size(4000, 2252),
                        new Size(3840, 2160), new Size(4080, 3060), new Size(1920, 1440)), 90));
    }

    /**
     * Every other quality stays bounded, at the rate the camera streams at, with the sizes within
     * its bound ahead of the shape the aspect ratio strategy prefers.
     */
    @Test
    public void otherStillsKeepTheirBound() {
        ResolutionSelector selector = CameraXModule.imageResolutionSelector(
                CameraView.Quality.HIGH, AspectRatioStrategy.RATIO_4_3_FALLBACK_AUTO_STRATEGY,
                false /* keepsRatio */);

        assertEquals(new Size(1920, 1080), selector.getResolutionStrategy().getBoundSize());
        assertEquals(ResolutionStrategy.FALLBACK_RULE_CLOSEST_LOWER_THEN_HIGHER,
                selector.getResolutionStrategy().getFallbackRule());
        assertEquals(ResolutionSelector.PREFER_CAPTURE_RATE_OVER_HIGHER_RESOLUTION,
                selector.getAllowedResolutionMode());
        assertEquals(Arrays.asList(new Size(1920, 1080), new Size(4000, 3000)),
                selector.getResolutionFilter().filter(Arrays.asList(new Size(4000, 3000),
                        new Size(1920, 1080)), 90));
        assertEquals(AspectRatioStrategy.RATIO_4_3_FALLBACK_AUTO_STRATEGY,
                selector.getAspectRatioStrategy());
    }

    /**
     * A still beside analysis keeps frames only where the camera promises a reprocessable
     * session with a preview, analysis and a JPEG, which CameraDevice lists for FULL and above.
     */
    @Test
    public void aStillBesideAnalysisKeepsFramesFromFullUp() {
        assertTrue(CameraXModule.keepsFramesBesideAnalysis(
                CameraCharacteristics.INFO_SUPPORTED_HARDWARE_LEVEL_FULL));
        assertTrue(CameraXModule.keepsFramesBesideAnalysis(
                CameraCharacteristics.INFO_SUPPORTED_HARDWARE_LEVEL_3));
        assertFalse(CameraXModule.keepsFramesBesideAnalysis(
                CameraCharacteristics.INFO_SUPPORTED_HARDWARE_LEVEL_LIMITED));
        assertFalse(CameraXModule.keepsFramesBesideAnalysis(
                CameraCharacteristics.INFO_SUPPORTED_HARDWARE_LEVEL_LEGACY));
        assertFalse(CameraXModule.keepsFramesBesideAnalysis(
                CameraCharacteristics.INFO_SUPPORTED_HARDWARE_LEVEL_EXTERNAL));
        assertFalse(CameraXModule.keepsFramesBesideAnalysis(null));
    }

    /**
     * A still beside analysis that keeps no frames is held to the sizes kept frames would hold it
     * to, so it comes out the size it would apart from the analysis: on a camera that reprocesses
     * kept frames at 1440x1080, which HIGH's bound allows, it takes that rather than the 1280x720
     * the bound would put first.
     */
    @Test
    public void aStillBesideAnalysisIsHeldToTheSizesKeptFramesAllow() {
        ResolutionSelector selector = CameraXModule.imageResolutionSelector(
                CameraView.Quality.HIGH, AspectRatioStrategy.RATIO_16_9_FALLBACK_AUTO_STRATEGY,
                Collections.singletonList(new Size(1440, 1080)), false /* keepsRatio */);

        assertEquals(new Size(1920, 1080), selector.getResolutionStrategy().getBoundSize());
        assertEquals(Collections.singletonList(new Size(1440, 1080)),
                selector.getResolutionFilter().filter(Arrays.asList(new Size(1280, 720),
                        new Size(1440, 1080), new Size(1024, 768), new Size(640, 480)), 90));
    }

    /**
     * Below MAX a still is taken from kept frames only where they are reprocessed at a size within
     * its quality's bound, since CameraX takes it at that size whatever its selector asks. On the
     * API 37 emulator they are 1856x1392 alone, which is beyond every bound but MAX's: a LOW
     * picture taken from them came out at that size, where Camera2 holds LOW to 640x480.
     */
    @Test
    public void keptFramesAreUsedOnlyWhereTheyFitTheBound() {
        List<Size> emulator = Collections.singletonList(new Size(1856, 1392));
        assertFalse(CameraXModule.keptFramesFit(CameraView.Quality.LOW, emulator));
        assertFalse(CameraXModule.keptFramesFit(CameraView.Quality.MEDIUM, emulator));
        assertFalse("1392 rows is more than HIGH's 1080",
                CameraXModule.keptFramesFit(CameraView.Quality.HIGH, emulator));
        assertTrue("MAX has no bound", CameraXModule.keptFramesFit(CameraView.Quality.MAX,
                emulator));

        List<Size> phone = Arrays.asList(new Size(4000, 3000), new Size(1920, 1080),
                new Size(640, 480));
        assertTrue(CameraXModule.keptFramesFit(CameraView.Quality.LOW, phone));
        assertTrue(CameraXModule.keptFramesFit(CameraView.Quality.HIGH, phone));
        assertTrue("a camera that cannot say keeps frames as before",
                CameraXModule.keptFramesFit(CameraView.Quality.LOW, Collections.emptyList()));

        assertTrue("a portrait size is held to the bound turned",
                CameraXModule.fits(new Size(480, 640), new Size(640, 480)));
        assertFalse(CameraXModule.fits(new Size(720, 480), new Size(640, 480)));
    }

    /** A MAX still held to some sizes still takes the largest of them first. */
    @Test
    public void aHeldMaxStillIsTheLargestItMayTake() {
        ResolutionSelector selector = CameraXModule.imageResolutionSelector(
                CameraView.Quality.MAX, AspectRatioStrategy.RATIO_4_3_FALLBACK_AUTO_STRATEGY,
                Arrays.asList(new Size(1920, 1080), new Size(4000, 3000)), false /* keepsRatio */);

        assertEquals(Arrays.asList(new Size(4000, 3000), new Size(1920, 1080)),
                selector.getResolutionFilter().filter(Arrays.asList(new Size(1920, 1080),
                        new Size(4080, 3060), new Size(4000, 3000)), 90));
    }

    /**
     * A still keeps the order its selector gave the sizes it may take, and keeps every candidate
     * where it may take none of them, as CameraX does when it takes a still without kept frames.
     */
    @Test
    public void aStillHeldToNoCandidateMayTakeAnyOfThem() {
        assertEquals(Arrays.asList(new Size(1920, 1080), new Size(1280, 720)),
                CameraXModule.heldTo(Arrays.asList(new Size(1920, 1080), new Size(1440, 1080),
                        new Size(1280, 720)), Arrays.asList(new Size(1280, 720),
                        new Size(1920, 1080))));
        List<Size> candidates = Arrays.asList(new Size(1280, 720), new Size(640, 480));
        assertEquals(candidates, CameraXModule.heldTo(candidates,
                Collections.singletonList(new Size(1856, 1392))));
    }

    /** A camera on its own reprocesses kept frames at its PRIVATE input sizes. */
    @Test
    public void aCameraReprocessesAtItsPrivateInputSizes() {
        CameraCharacteristics camera = reprocessingCamera(true, ImageFormat.JPEG,
                new Size(1856, 1392), new Size(1280, 720));

        assertEquals(Arrays.asList(new Size(1856, 1392), new Size(1280, 720)),
                CameraXModule.reprocessedSizes(camera, Collections.emptyList()));
        assertEquals(Collections.emptyList(), CameraXModule.reprocessedSizes(
                reprocessingCamera(false, ImageFormat.JPEG), Collections.emptyList()));
    }

    /**
     * Behind a logical camera, a size counts only where every physical camera reprocesses a
     * PRIVATE frame at it into a JPEG.
     */
    @Test
    public void aLogicalCameraReprocessesOnlyWhereEveryPhysicalCameraDoes() {
        CameraCharacteristics logical = reprocessingCamera(true, ImageFormat.JPEG,
                new Size(4000, 3000), new Size(1920, 1080), new Size(1280, 720));
        CameraCharacteristics wide = reprocessingCamera(true, ImageFormat.JPEG,
                new Size(4000, 3000), new Size(1920, 1080), new Size(1280, 720));
        CameraCharacteristics tele = reprocessingCamera(true, ImageFormat.JPEG,
                new Size(1920, 1080), new Size(1280, 720));

        assertEquals(Arrays.asList(new Size(1920, 1080), new Size(1280, 720)),
                CameraXModule.reprocessedSizes(logical, Arrays.asList(wide, tele)));
        assertEquals("a physical camera with no size in common",
                Collections.emptyList(), CameraXModule.reprocessedSizes(logical, Arrays.asList(
                        wide, reprocessingCamera(true, ImageFormat.JPEG, new Size(640, 480)))));
        assertEquals("a physical camera that reprocesses to YUV alone",
                Collections.emptyList(), CameraXModule.reprocessedSizes(logical, Arrays.asList(
                        wide, reprocessingCamera(true, ImageFormat.YUV_420_888,
                                new Size(1920, 1080)))));
        assertEquals("a physical camera that does not reprocess",
                Collections.emptyList(), CameraXModule.reprocessedSizes(logical, Arrays.asList(
                        wide, withoutReprocessing(new Size(1920, 1080)))));
        assertEquals("a physical camera that could not be read",
                Collections.emptyList(), CameraXModule.reprocessedSizes(logical,
                        Arrays.asList(wide, null)));
    }

    /**
     * A camera that takes PRIVATE frames as input at some sizes and reprocesses them to one
     * format. The map is a mock because Robolectric's builds no input-to-output formats.
     */
    private static CameraCharacteristics reprocessingCamera(
            boolean reprocesses, int outputFormat, Size... inputSizes) {
        StreamConfigurationMap map = mock(StreamConfigurationMap.class);
        when(map.getInputSizes(ImageFormat.PRIVATE))
                .thenReturn(inputSizes.length == 0 ? null : inputSizes);
        when(map.getValidOutputFormatsForInput(ImageFormat.PRIVATE))
                .thenReturn(new int[] {outputFormat});
        return camera(map, reprocesses
                ? new int[] {
                        CameraCharacteristics.REQUEST_AVAILABLE_CAPABILITIES_BACKWARD_COMPATIBLE,
                        CameraCharacteristics.REQUEST_AVAILABLE_CAPABILITIES_PRIVATE_REPROCESSING}
                : new int[] {
                        CameraCharacteristics.REQUEST_AVAILABLE_CAPABILITIES_BACKWARD_COMPATIBLE});
    }

    /** A camera that lists PRIVATE input sizes without the capability to reprocess them. */
    private static CameraCharacteristics withoutReprocessing(Size... inputSizes) {
        StreamConfigurationMap map = mock(StreamConfigurationMap.class);
        when(map.getInputSizes(ImageFormat.PRIVATE)).thenReturn(inputSizes);
        when(map.getValidOutputFormatsForInput(ImageFormat.PRIVATE))
                .thenReturn(new int[] {ImageFormat.JPEG});
        return camera(map, new int[] {
                CameraCharacteristics.REQUEST_AVAILABLE_CAPABILITIES_BACKWARD_COMPATIBLE});
    }

    private static CameraCharacteristics camera(StreamConfigurationMap map, int[] capabilities) {
        CameraCharacteristics camera = ShadowCameraCharacteristics.newCameraCharacteristics();
        ShadowCameraCharacteristics shadow = Shadow.extract(camera);
        shadow.set(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP, map);
        shadow.set(CameraCharacteristics.REQUEST_AVAILABLE_CAPABILITIES, capabilities);
        return camera;
    }

    @Test
    public void largestFirstKeepsEverySize() {
        assertEquals(Arrays.asList(new Size(640, 480), new Size(480, 640), new Size(320, 240)),
                CameraXModule.largestFirst(Arrays.asList(
                        new Size(320, 240), new Size(640, 480), new Size(480, 640))));
    }

    /**
     * A recording leaves a picture to the still output bound beside it, so it is refused only
     * where none could be bound: the same answer isSnapshotWhileRecordingSupported gives.
     */
    @Test
    public void aSnapshotIsTakenWhileRecordingWhereItIsSupported() {
        assertTrue("a snapshot the camera says it can take",
                CameraXModule.acceptsPicture(true, true, false, true, true));
        assertFalse("a recording with no still beside it",
                CameraXModule.acceptsPicture(true, true, false, true, false));
        assertTrue("no recording at all",
                CameraXModule.acceptsPicture(true, true, false, false, false));
    }

    /** Whatever the recording, a closed camera, a missing still or a picture in flight refuses. */
    @Test
    public void aPictureNeedsAnOpenCameraAndAFreeStill() {
        assertFalse("closed", CameraXModule.acceptsPicture(false, true, false, false, false));
        assertFalse("no still output",
                CameraXModule.acceptsPicture(true, false, false, true, true));
        assertFalse("a picture already in flight",
                CameraXModule.acceptsPicture(true, true, true, true, true));
    }

    @Test
    public void durationLimitWaitsForUsableMedia() {
        assertEquals(-1, CameraXModule.remainingDurationMillis(1_500, 0));
        assertEquals(500, CameraXModule.remainingDurationMillis(1_500, 1_000));
        assertEquals(0, CameraXModule.remainingDurationMillis(1_500, 1_500));
        assertEquals(0, CameraXModule.remainingDurationMillis(1_500, 2_000));
        assertEquals(-1, CameraXModule.remainingDurationMillis(
                CameraView.INDEFINITE_VIDEO_DURATION, 2_000));
    }

    /**
     * A recording's limits reach CameraX, which holds the recording to them against the media
     * it writes, so an encoder running behind the camera can't carry a recording past its
     * maximum (#526).
     */
    @Test
    public void aRecordingsLimitsAreCameraXsOwn() {
        File file = new File("a.mp4");
        Location where = new Location("test");
        FileOutputOptions limited = CameraXModule.outputOptions(file, 5_000_000L, 10_000L, where);
        assertEquals(5_000_000L, limited.getFileSizeLimit());
        assertEquals(10_000L, limited.getDurationLimitMillis());
        assertEquals(where, limited.getLocation());

        FileOutputOptions unlimited = CameraXModule.outputOptions(file,
                CameraView.INDEFINITE_VIDEO_SIZE, CameraView.INDEFINITE_VIDEO_DURATION, null);
        assertEquals(OutputOptions.FILE_SIZE_UNLIMITED, unlimited.getFileSizeLimit());
        assertEquals(OutputOptions.DURATION_UNLIMITED, unlimited.getDurationLimitMillis());
        assertNull(unlimited.getLocation());
    }

    /**
     * A drawn burst asks for its next picture only once the last is written, so one full-size
     * drawing is in memory at a time, and the app hears of each picture before the next is taken.
     */
    @Test
    public void aDrawnBurstAsksForTheNextPictureOnceTheLastIsWritten() throws IOException {
        File directory = Files.createTempDirectory("drawn-burst").toFile();
        List<String> events = new ArrayList<>();
        Burst burst = new Burst(directory, "drawn", 2, new Burst.Callback() {
            @Override public void onPictureTaken(@NonNull File file) {
                events.add("taken " + file.getName());
            }

            @Override public void onBurstFinished() {
                events.add("finished");
            }
        });

        File first = burst.nextFile();
        assertNotNull(first);
        CameraXModule.onDrawnBurstPictureWritten(burst, first, true, () -> {
            events.add("next");
            File second = burst.nextFile();
            assertNotNull("the burst still has a picture to take", second);
            CameraXModule.onDrawnBurstPictureWritten(burst, second, true,
                    () -> assertNull("and then it has all it takes", burst.nextFile()));
        });

        assertEquals(Arrays.asList("taken drawn_001.jpg", "next", "taken drawn_002.jpg",
                "finished"), events);
        assertTrue(burst.isFinished());
    }

    /** A picture that could not be drawn ends the burst, and no further picture is asked for. */
    @Test
    public void aDrawnBurstPictureThatIsNotWrittenEndsTheBurst() throws IOException {
        File directory = Files.createTempDirectory("drawn-burst").toFile();
        int[] taken = {0};
        int[] finished = {0};
        Burst burst = new Burst(directory, "drawn", 5, new Burst.Callback() {
            @Override public void onPictureTaken(@NonNull File file) {
                taken[0]++;
            }

            @Override public void onBurstFinished() {
                finished[0]++;
            }
        });
        File file = burst.nextFile();
        assertNotNull(file);
        Files.write(file.toPath(), new byte[] {1, 2, 3});

        CameraXModule.onDrawnBurstPictureWritten(burst, file, false,
                () -> { throw new AssertionError("no picture follows a failed one"); });
        ShadowLooper.idleMainLooper();

        assertEquals(0, taken[0]);
        assertEquals(1, finished[0]);
        assertTrue(burst.isEnded());
        assertNull(burst.nextFile());
        assertFalse("a picture that failed is not left behind", file.exists());
    }

    /**
     * Two views preview side by side here, but only one records at a time, so the other lens is
     * not promised even where the device streams both cameras together.
     */
    @Test
    @Config(sdk = 37, shadows = ShadowConcurrentCameraManager.class)
    public void theOtherLensIsNotPromisedWhileOnlyOneViewRecordsAtATime() {
        ShadowConcurrentCameraManager.setConcurrentCameraIds(
                FakeCamera2.BACK_ID, FakeCamera2.FRONT_ID);
        CameraView.setDefaultBackend(CameraView.Backend.CAMERA_X);
        FakeCameraXHost host;
        try {
            host = new FakeCameraXHost();
        } finally {
            CameraView.setDefaultBackend(CameraView.Backend.AUTO);
        }
        try {
            CameraView view = host.getCameraView();
            assertEquals(CameraView.Backend.CAMERA_X, view.getBackend());

            assertFalse(view.canStreamWith(CameraView.LensFacing.FRONT));
            assertFalse(view.canStreamWith(CameraView.LensFacing.BACK));
        } finally {
            host.release();
            // So no later test, in this class or another, binds against cameras from this one.
            FakeCameraXHost.shutDownCameraX();
            // Robolectric runs no resetter for a shadow named in a test's own @Config.
            ShadowConcurrentCameraManager.reset();
        }
    }

    /** A crop found in another buffer of the same camera through the sensor both come from. */
    @Test
    public void aCropIsFoundInAnotherBufferThroughTheSensor() {
        // A 4000x3000 sensor: one buffer is all of it at 1440x1080, the other its 16:9 middle at
        // 1920x1080.
        Matrix fourThree = new Matrix();
        fourThree.setRectToRect(new RectF(0, 0, 4000, 3000), new RectF(0, 0, 1440, 1080),
                Matrix.ScaleToFit.FILL);
        Matrix sixteenNine = new Matrix();
        sixteenNine.setRectToRect(new RectF(0, 375, 4000, 2625), new RectF(0, 0, 1920, 1080),
                Matrix.ScaleToFit.FILL);

        // The 16:9 buffer's whole frame is the middle three quarters of the 4:3 one's height.
        Rect crop = CameraXMath.cropInAnotherBuffer(
                new Rect(0, 0, 1920, 1080), sixteenNine, fourThree);
        assertEquals(new Rect(0, 135, 1440, 945), crop);

        // And a centred 4:3 crop of the 4:3 buffer reaches past the 16:9 one's top and bottom.
        Rect back = CameraXMath.cropInAnotherBuffer(
                new Rect(180, 135, 1260, 945), fourThree, sixteenNine);
        assertEquals(new Rect(240, 0, 1680, 1080), back);
    }

    /** A buffer that cannot say where it sits on the sensor is not lined up by its corners. */
    @Test
    public void aBufferWithoutASensorTransformCannotBeRelated() {
        Matrix known = new Matrix();
        known.setScale(0.36f, 0.36f);
        assertNull(CameraXMath.cropInAnotherBuffer(new Rect(0, 0, 100, 100), new Matrix(), known));
        assertNull(CameraXMath.cropInAnotherBuffer(new Rect(0, 0, 100, 100), known, new Matrix()));
    }

    /**
     * A recording's sound is AAC wherever CameraX lists an AAC encoder, rather than whatever the
     * camera's recording profile names, which CameraX would otherwise take.
     */
    @Test
    public void recordingsAskForAacSoundWhereTheDeviceEncodesIt() {
        FakeCameraXHost.forgetEncoders();
        FakeCameraXHost.addAacEncoder();
        try {
            assertEquals(MediaFormat.MIMETYPE_AUDIO_AAC,
                    CameraXModule.newRecorderBuilder().build().getAudioMimeType());
        } finally {
            FakeCameraXHost.forgetEncoders();
        }
    }

    /**
     * Where CameraX lists no AAC encoder, the sound stays CameraX's choice, as a plain recorder's
     * is: CameraX refuses to bind a recorder that asks for a type it cannot encode.
     */
    @Test
    public void withoutAnAacEncoderTheSoundIsCameraXsChoice() {
        FakeCameraXHost.forgetEncoders();

        assertEquals(new Recorder.Builder().build().getAudioMimeType(),
                CameraXModule.newRecorderBuilder().build().getAudioMimeType());
    }
}
