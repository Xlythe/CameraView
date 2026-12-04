package com.xlythe.view.camera.test;

import android.Manifest;
import android.content.Context;
import android.content.pm.PackageManager;
import android.graphics.Bitmap;
import android.graphics.Color;
import android.graphics.ImageFormat;
import android.graphics.Rect;
import android.graphics.RectF;
import android.hardware.camera2.CameraAccessException;
import android.hardware.camera2.CameraCaptureSession;
import android.hardware.camera2.CameraCharacteristics;
import android.hardware.camera2.CameraDevice;
import android.hardware.camera2.CameraManager;
import android.hardware.camera2.CaptureRequest;
import android.hardware.camera2.CaptureResult;
import android.hardware.camera2.TotalCaptureResult;
import android.hardware.camera2.params.StreamConfigurationMap;
import android.media.Image;
import android.media.ImageReader;
import android.os.Handler;
import android.os.HandlerThread;
import android.os.SystemClock;
import android.util.Size;

import androidx.annotation.NonNull;
import androidx.annotation.RequiresApi;
import androidx.core.content.ContextCompat;
import androidx.test.platform.app.InstrumentationRegistry;

import java.nio.ByteBuffer;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

/**
 * A frame straight from a camera, in the sensor's own orientation, and the part of the active
 * array it shows: where a region in the camera's coordinates can be looked up.
 *
 * <p>It is read with Camera2 directly, not through the library, so that nothing under test
 * decides where a region lands in it. A frame shows the crop region, the whole active array here,
 * cut to the frame's shape about its middle, as Camera2 defines.</p>
 */
@RequiresApi(21)
final class SensorFrame {
    /** How long the camera is given to open, once whatever held it lets go. */
    private static final long OPEN_MILLIS = 10_000;

    /** Frames let go by before one is kept, so that exposure and the stream have settled. */
    private static final int SETTLING_FRAMES = 15;

    /**
     * Frames let go by between those kept, about half a second: long enough for the emulator's
     * scene, which simulates a hand shaking, to have moved.
     */
    private static final int FRAMES_BETWEEN = 15;

    /** How many blocks across the frame is averaged into for {@link #at}. */
    private static final int SMALL_WIDTH = 96;

    /** The frame's brightness, one byte a pixel, row after row. */
    @NonNull private final byte[] mLuma;

    /** The frame's width in pixels. */
    private final int mWidth;

    /** The frame's height in pixels. */
    private final int mHeight;

    /** The part of the active array the frame shows, in active-array coordinates. */
    @NonNull private final RectF mShown;

    /** The frame in blocks, SMALL_WIDTH across, each the mean brightness of its pixels. */
    @NonNull private final double[] mSmall;

    /** How many blocks down {@link #mSmall} is. */
    private final int mSmallHeight;

    private SensorFrame(@NonNull byte[] luma, int width, int height, @NonNull RectF shown) {
        mLuma = luma;
        mWidth = width;
        mHeight = height;
        mShown = shown;
        mSmallHeight = Math.max(1, SMALL_WIDTH * height / width);
        mSmall = new double[SMALL_WIDTH * mSmallHeight];
        int[] counts = new int[mSmall.length];
        for (int y = 0; y < height; y++) {
            int row = y * mSmallHeight / height;
            for (int x = 0; x < width; x++) {
                int block = row * SMALL_WIDTH + x * SMALL_WIDTH / width;
                mSmall[block] += luma[y * width + x] & 0xff;
                counts[block]++;
            }
        }
        for (int i = 0; i < mSmall.length; i++) {
            mSmall[i] /= Math.max(1, counts[i]);
        }
    }

    /**
     * The mean brightness, out of 255, of the frame inside a region given in active-array
     * coordinates, or NaN if none of it is in the frame.
     */
    double mean(@NonNull Rect region) {
        int left = Math.max(0, (int) ((region.left - mShown.left) * mWidth / mShown.width()));
        int top = Math.max(0, (int) ((region.top - mShown.top) * mHeight / mShown.height()));
        int right = Math.min(mWidth,
                (int) Math.ceil((region.right - mShown.left) * mWidth / mShown.width()));
        int bottom = Math.min(mHeight,
                (int) Math.ceil((region.bottom - mShown.top) * mHeight / mShown.height()));
        double sum = 0;
        int count = 0;
        for (int y = top; y < bottom; y++) {
            for (int x = left; x < right; x++) {
                sum += mLuma[y * mWidth + x] & 0xff;
                count++;
            }
        }
        return count == 0 ? Double.NaN : sum / count;
    }

    /** The middle of a region given in active-array coordinates, as fractions across and down. */
    @NonNull
    double[] centre(@NonNull Rect region) {
        return new double[] {(region.exactCenterX() - mShown.left) / mShown.width(),
                (region.exactCenterY() - mShown.top) / mShown.height()};
    }

    /**
     * The brightness, out of 255, around a point given as fractions across and down the frame:
     * the mean of a block of the frame a 96th of its width across, which smooths away detail
     * finer than a screenshot keeps.
     */
    double at(double across, double down) {
        int x = (int) (Math.min(Math.max(across, 0), 0.999) * SMALL_WIDTH);
        int y = (int) (Math.min(Math.max(down, 0), 0.999) * mSmallHeight);
        return mSmall[y * SMALL_WIDTH + x];
    }

    /** The frame as a grey picture, for a person to look at. */
    @NonNull
    Bitmap toBitmap() {
        int[] pixels = new int[mWidth * mHeight];
        for (int i = 0; i < pixels.length; i++) {
            int value = mLuma[i] & 0xff;
            pixels[i] = Color.rgb(value, value, value);
        }
        return Bitmap.createBitmap(pixels, mWidth, mHeight, Bitmap.Config.ARGB_8888);
    }

    /** Where a region given in active-array coordinates lands in this frame, for the log. */
    @NonNull
    String where(@NonNull Rect region) {
        return String.format(Locale.US, "(%d,%d)-(%d,%d) of %dx%d",
                (int) ((region.left - mShown.left) * mWidth / mShown.width()),
                (int) ((region.top - mShown.top) * mHeight / mShown.height()),
                (int) ((region.right - mShown.left) * mWidth / mShown.width()),
                (int) ((region.bottom - mShown.top) * mHeight / mShown.height()),
                mWidth, mHeight);
    }

    /**
     * Opens the first camera facing this way, waiting for whatever holds it to let go, and keeps
     * this many frames, {@link #FRAMES_BETWEEN} apart, once a few have gone by.
     */
    @NonNull
    static List<SensorFrame> capture(boolean front, int count) throws Exception {
        Context context = InstrumentationRegistry.getInstrumentation().getTargetContext();
        CameraManager manager = context.getSystemService(CameraManager.class);
        String id = null;
        for (String candidate : manager.getCameraIdList()) {
            Integer facing = manager.getCameraCharacteristics(candidate)
                    .get(CameraCharacteristics.LENS_FACING);
            if (facing != null && facing == (front ? CameraCharacteristics.LENS_FACING_FRONT
                    : CameraCharacteristics.LENS_FACING_BACK)) {
                id = candidate;
                break;
            }
        }
        if (id == null) {
            throw new AssertionError("no " + (front ? "front" : "back") + " camera to read");
        }
        CameraCharacteristics characteristics = manager.getCameraCharacteristics(id);
        Rect array = characteristics.get(CameraCharacteristics.SENSOR_INFO_ACTIVE_ARRAY_SIZE);
        StreamConfigurationMap map =
                characteristics.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP);
        Size size = closestTo(map.getOutputSizes(ImageFormat.YUV_420_888), array);

        HandlerThread thread = new HandlerThread("SensorFrame");
        thread.start();
        Handler handler = new Handler(thread.getLooper());
        ImageReader reader = ImageReader.newInstance(size.getWidth(), size.getHeight(),
                ImageFormat.YUV_420_888, 2);
        List<byte[]> kept = Collections.synchronizedList(new ArrayList<>());
        AtomicReference<Rect> crop = new AtomicReference<>(array);
        CountDownLatch frames = new CountDownLatch(count);
        int[] seen = new int[1];
        reader.setOnImageAvailableListener(source -> {
            Image image = source.acquireLatestImage();
            if (image == null) {
                return;
            }
            int past = ++seen[0] - SETTLING_FRAMES - 1;
            if (past >= 0 && past % FRAMES_BETWEEN == 0 && kept.size() < count) {
                kept.add(luma(image));
                frames.countDown();
            }
            image.close();
        }, handler);
        CameraDevice device = open(manager, id, handler);
        try {
            CountDownLatch configured = new CountDownLatch(1);
            AtomicReference<CameraCaptureSession> session = new AtomicReference<>();
            device.createCaptureSession(Collections.singletonList(reader.getSurface()),
                    new CameraCaptureSession.StateCallback() {
                        @Override
                        public void onConfigured(@NonNull CameraCaptureSession configuredSession) {
                            session.set(configuredSession);
                            configured.countDown();
                        }

                        @Override
                        public void onConfigureFailed(@NonNull CameraCaptureSession failed) {
                            configured.countDown();
                        }
                    }, handler);
            if (!configured.await(OPEN_MILLIS, TimeUnit.MILLISECONDS) || session.get() == null) {
                throw new AssertionError("the camera wouldn't stream to a reader");
            }
            CaptureRequest.Builder request =
                    device.createCaptureRequest(CameraDevice.TEMPLATE_PREVIEW);
            request.addTarget(reader.getSurface());
            session.get().setRepeatingRequest(request.build(),
                    new CameraCaptureSession.CaptureCallback() {
                        @Override
                        public void onCaptureCompleted(@NonNull CameraCaptureSession completed,
                                @NonNull CaptureRequest captured,
                                @NonNull TotalCaptureResult result) {
                            Rect region = result.get(CaptureResult.SCALER_CROP_REGION);
                            if (region != null) {
                                crop.set(region);
                            }
                        }
                    }, handler);
            if (!frames.await(OPEN_MILLIS + count * 1000L, TimeUnit.MILLISECONDS)) {
                throw new AssertionError("the camera sent " + kept.size() + " of " + count
                        + " frames");
            }
            session.get().close();
        } finally {
            device.close();
            reader.close();
            thread.quitSafely();
        }
        List<SensorFrame> captured = new ArrayList<>();
        RectF shown = shown(crop.get(), size);
        synchronized (kept) {
            for (byte[] luma : kept) {
                captured.add(new SensorFrame(luma, size.getWidth(), size.getHeight(), shown));
            }
        }
        return captured;
    }

    /** The part of a crop region a frame of this size shows: the crop, cut to its shape. */
    @NonNull
    private static RectF shown(@NonNull Rect crop, @NonNull Size size) {
        RectF shown = new RectF(crop);
        float frameAspect = (float) size.getWidth() / size.getHeight();
        float cropAspect = (float) crop.width() / crop.height();
        if (frameAspect > cropAspect) {
            float height = crop.width() / frameAspect;
            shown.top = crop.exactCenterY() - height / 2;
            shown.bottom = shown.top + height;
        } else {
            float width = crop.height() * frameAspect;
            shown.left = crop.exactCenterX() - width / 2;
            shown.right = shown.left + width;
        }
        return shown;
    }

    /** The output size nearest 640 wide among those the shape of the active array. */
    @NonNull
    private static Size closestTo(@NonNull Size[] sizes, @NonNull Rect array) {
        float arrayAspect = (float) array.width() / array.height();
        Size best = sizes[0];
        double bestScore = Double.MAX_VALUE;
        for (Size size : sizes) {
            double aspect = Math.abs((float) size.getWidth() / size.getHeight() - arrayAspect);
            double score = aspect * 10_000 + Math.abs(size.getWidth() - 640);
            if (score < bestScore) {
                bestScore = score;
                best = size;
            }
        }
        return best;
    }

    /** The image's brightness plane, one byte a pixel. */
    @NonNull
    private static byte[] luma(@NonNull Image image) {
        Image.Plane plane = image.getPlanes()[0];
        ByteBuffer buffer = plane.getBuffer();
        int width = image.getWidth();
        int height = image.getHeight();
        byte[] luma = new byte[width * height];
        for (int y = 0; y < height; y++) {
            for (int x = 0; x < width; x++) {
                luma[y * width + x] =
                        buffer.get(y * plane.getRowStride() + x * plane.getPixelStride());
            }
        }
        return luma;
    }

    /** Opens a camera, trying again while another client is still letting it go. */
    @NonNull
    private static CameraDevice open(@NonNull CameraManager manager, @NonNull String id,
            @NonNull Handler handler) throws InterruptedException, CameraAccessException {
        Context context = InstrumentationRegistry.getInstrumentation().getTargetContext();
        if (ContextCompat.checkSelfPermission(context, Manifest.permission.CAMERA)
                != PackageManager.PERMISSION_GRANTED) {
            throw new AssertionError("the test holds no camera permission");
        }
        long deadline = SystemClock.uptimeMillis() + OPEN_MILLIS;
        while (true) {
            AtomicReference<CameraDevice> opened = new AtomicReference<>();
            CountDownLatch answered = new CountDownLatch(1);
            manager.openCamera(id, new CameraDevice.StateCallback() {
                @Override
                public void onOpened(@NonNull CameraDevice camera) {
                    opened.set(camera);
                    answered.countDown();
                }

                @Override
                public void onDisconnected(@NonNull CameraDevice camera) {
                    camera.close();
                    answered.countDown();
                }

                @Override
                public void onError(@NonNull CameraDevice camera, int error) {
                    camera.close();
                    answered.countDown();
                }
            }, handler);
            answered.await(OPEN_MILLIS, TimeUnit.MILLISECONDS);
            CameraDevice camera = opened.get();
            if (camera != null) {
                return camera;
            }
            if (SystemClock.uptimeMillis() > deadline) {
                throw new AssertionError("camera " + id + " never opened");
            }
            Thread.sleep(500);
        }
    }
}
