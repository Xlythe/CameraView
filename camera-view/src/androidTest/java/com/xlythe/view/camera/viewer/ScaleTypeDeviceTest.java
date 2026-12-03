package com.xlythe.view.camera.viewer;

import static org.junit.Assert.assertTrue;
import static org.junit.Assume.assumeTrue;

import android.app.Instrumentation;
import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.LinearGradient;
import android.graphics.Paint;
import android.graphics.Shader;
import android.os.Build;
import android.os.SystemClock;
import android.util.Log;
import android.view.Gravity;
import android.view.View;
import android.widget.FrameLayout;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.TextView;

import androidx.annotation.NonNull;
import androidx.test.ext.junit.rules.ActivityScenarioRule;
import androidx.test.ext.junit.runners.AndroidJUnit4;
import androidx.test.platform.app.InstrumentationRegistry;

import org.junit.Rule;
import org.junit.Test;
import org.junit.runner.RunWith;

import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

/**
 * MediaView under every scale type, a landscape picture and a landscape video in portrait views,
 * each above an ImageView showing the same picture with the same scale type. The two of each pair
 * match on screen, and a screenshot of each grid is kept under the test's external files, in
 * scale-types, for a person to look at.
 */
@RunWith(AndroidJUnit4.class)
public class ScaleTypeDeviceTest {
    private static final String TAG = "ScaleTypeShots";

    /** The content's size: landscape, larger than a cell. */
    private static final int CONTENT_WIDTH = 640;
    private static final int CONTENT_HEIGHT = 360;

    /** The space between cells, in pixels. */
    private static final int GAP = 8;

    /** What a cell shows where the media does not reach. */
    private static final int BACKDROP = 0xFF303030;

    @Rule
    public final ActivityScenarioRule<ViewerTestActivity> mActivity =
            new ActivityScenarioRule<>(ViewerTestActivity.class);

    @Test
    public void aPictureIsPlacedAsImageViewPlacesIt() throws Exception {
        Bitmap content = content();
        File picture = new File(context().getCacheDir(), "scale-types.jpg");
        try (FileOutputStream out = new FileOutputStream(picture)) {
            assertTrue(content.compress(Bitmap.CompressFormat.JPEG, 95, out));
        }
        shoot("picture", picture, content, false, 12);
    }

    @Test
    public void aVideoIsPlacedAsImageViewPlacesIt() throws Exception {
        assumeTrue("recording from a surface needs Android 6.0", Build.VERSION.SDK_INT >= 23);
        Bitmap content = content();
        File video = new File(context().getCacheDir(), "scale-types.mp4");
        MediaDeviceTest.record(video, CONTENT_WIDTH, CONTENT_HEIGHT, content);
        // A video's frames come back through an encoder, so they match less closely.
        shoot("video", video, content, true, 24);
    }

    /**
     * Shows a file in a MediaView per scale type, each above an ImageView of the picture it
     * shows, saves a screenshot, and checks each pair match to within a mean difference per
     * channel.
     */
    private void shoot(@NonNull String name, @NonNull File file, @NonNull Bitmap content,
            boolean play, int tolerance) throws Exception {
        Instrumentation instrumentation = InstrumentationRegistry.getInstrumentation();
        AtomicReference<ViewerTestActivity> host = new AtomicReference<>();
        mActivity.getScenario().onActivity(host::set);
        ViewerTestActivity activity = host.get();
        ImageView.ScaleType[] types = ImageView.ScaleType.values();
        MediaView[] media = new MediaView[types.length];
        ImageView[] references = new ImageView[types.length];
        AtomicReference<LinearLayout> grid = new AtomicReference<>();
        CountDownLatch loaded = new CountDownLatch(types.length);
        int[] failed = {0};
        instrumentation.runOnMainSync(() -> {
            int width = activity.getRoot().getWidth();
            int cellWidth = (width - GAP * 5) / 4;
            int cellHeight = cellWidth * 4 / 3;
            LinearLayout rows = new LinearLayout(activity);
            rows.setOrientation(LinearLayout.VERTICAL);
            rows.setPadding(GAP, GAP, GAP, GAP);
            for (int row = 0; row < 2; row++) {
                LinearLayout cells = new LinearLayout(activity);
                for (int column = 0; column < 4; column++) {
                    int i = row * 4 + column;
                    LinearLayout cell = new LinearLayout(activity);
                    cell.setOrientation(LinearLayout.VERTICAL);
                    TextView label = new TextView(activity);
                    label.setText(types[i].name());
                    label.setTextColor(Color.WHITE);
                    label.setTextSize(11);
                    label.setGravity(Gravity.CENTER);
                    cell.addView(label);
                    MediaView view = new MediaView(activity);
                    view.setBackgroundColor(BACKDROP);
                    view.setScaleType(types[i]);
                    view.setProgressVisible(false);
                    view.setMediaListener(new MediaListener() {
                        @Override
                        public void onMediaLoaded(int type) {
                            loaded.countDown();
                        }

                        @Override
                        public void onMediaFailed() {
                            failed[0]++;
                            loaded.countDown();
                        }
                    });
                    media[i] = view;
                    cell.addView(view, new LinearLayout.LayoutParams(cellWidth, cellHeight));
                    ImageView reference = new ImageView(activity);
                    reference.setBackgroundColor(BACKDROP);
                    reference.setScaleType(types[i]);
                    reference.setImageBitmap(content);
                    references[i] = reference;
                    LinearLayout.LayoutParams below =
                            new LinearLayout.LayoutParams(cellWidth, cellHeight);
                    below.topMargin = GAP;
                    cell.addView(reference, below);
                    LinearLayout.LayoutParams params = new LinearLayout.LayoutParams(
                            cellWidth, LinearLayout.LayoutParams.WRAP_CONTENT);
                    params.leftMargin = column == 0 ? 0 : GAP;
                    cells.addView(cell, params);
                }
                LinearLayout.LayoutParams params = new LinearLayout.LayoutParams(
                        LinearLayout.LayoutParams.WRAP_CONTENT,
                        LinearLayout.LayoutParams.WRAP_CONTENT);
                params.topMargin = row == 0 ? 0 : GAP * 2;
                rows.addView(cells, params);
            }
            activity.getRoot().removeAllViews();
            activity.getRoot().addView(rows, new FrameLayout.LayoutParams(
                    FrameLayout.LayoutParams.MATCH_PARENT,
                    FrameLayout.LayoutParams.WRAP_CONTENT, Gravity.CENTER));
            grid.set(rows);
            for (MediaView view : media) {
                view.setFile(file);
            }
        });
        assertTrue("not everything loaded", loaded.await(60, TimeUnit.SECONDS));
        assertTrue(failed[0] + " failed to show", failed[0] == 0);
        if (play) {
            for (MediaView view : media) {
                for (int i = 0; i < 50 && !isPlaying(instrumentation, view); i++) {
                    instrumentation.runOnMainSync(view::play);
                    SystemClock.sleep(100);
                }
            }
        }
        // Long enough for a picture's tiles, or a video's frames, to land.
        SystemClock.sleep(2000);

        Bitmap screen = instrumentation.getUiAutomation().takeScreenshot();
        assertTrue("the screen could not be captured", screen != null);
        save(crop(instrumentation, screen, grid.get()), name);
        StringBuilder report = new StringBuilder();
        int worst = 0;
        for (int i = 0; i < types.length; i++) {
            int difference = meanDifference(crop(instrumentation, screen, media[i]),
                    crop(instrumentation, screen, references[i]));
            report.append(types[i]).append('=').append(difference).append(' ');
            worst = Math.max(worst, difference);
        }
        Log.i(TAG, name + " api" + Build.VERSION.SDK_INT + " mean difference per channel: "
                + report);
        assertTrue(name + ": MediaView and ImageView differ: " + report, worst <= tolerance);
    }

    /**
     * A landscape picture whose placement shows at a glance: a gradient across, bands of colour
     * along each edge, a square in each corner and a circle in the middle, which a stretch turns
     * into an ellipse.
     */
    @NonNull
    private static Bitmap content() {
        Bitmap bitmap = Bitmap.createBitmap(CONTENT_WIDTH, CONTENT_HEIGHT,
                Bitmap.Config.ARGB_8888);
        // Shown at its own pixels by ImageView, as MediaView shows the file made from it.
        bitmap.setDensity(Bitmap.DENSITY_NONE);
        Canvas canvas = new Canvas(bitmap);
        Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);
        paint.setShader(new LinearGradient(0, 0, CONTENT_WIDTH, 0, 0xFF2050C0, 0xFFE0A030,
                Shader.TileMode.CLAMP));
        canvas.drawRect(0, 0, CONTENT_WIDTH, CONTENT_HEIGHT, paint);
        paint.setShader(null);
        int band = 24;
        paint.setColor(0xFFE03030);
        canvas.drawRect(0, 0, CONTENT_WIDTH, band, paint);
        paint.setColor(0xFF30C040);
        canvas.drawRect(0, CONTENT_HEIGHT - band, CONTENT_WIDTH, CONTENT_HEIGHT, paint);
        paint.setColor(0xFFF0F0F0);
        canvas.drawRect(0, 0, band, CONTENT_HEIGHT, paint);
        paint.setColor(0xFF101010);
        canvas.drawRect(CONTENT_WIDTH - band, 0, CONTENT_WIDTH, CONTENT_HEIGHT, paint);
        int corner = 72;
        paint.setColor(0xFFFF40FF);
        canvas.drawRect(0, 0, corner, corner, paint);
        paint.setColor(0xFF40FFFF);
        canvas.drawRect(CONTENT_WIDTH - corner, 0, CONTENT_WIDTH, corner, paint);
        paint.setColor(0xFFFFFF40);
        canvas.drawRect(0, CONTENT_HEIGHT - corner, corner, CONTENT_HEIGHT, paint);
        paint.setColor(0xFF4040FF);
        canvas.drawRect(CONTENT_WIDTH - corner, CONTENT_HEIGHT - corner, CONTENT_WIDTH,
                CONTENT_HEIGHT, paint);
        paint.setColor(Color.WHITE);
        canvas.drawCircle(CONTENT_WIDTH / 2f, CONTENT_HEIGHT / 2f, CONTENT_HEIGHT / 4f, paint);
        return bitmap;
    }

    /** The mean difference per channel between two pictures of a size, from 0 to 255. */
    private static int meanDifference(@NonNull Bitmap a, @NonNull Bitmap b) {
        int width = Math.min(a.getWidth(), b.getWidth());
        int height = Math.min(a.getHeight(), b.getHeight());
        long total = 0;
        for (int y = 0; y < height; y++) {
            for (int x = 0; x < width; x++) {
                int p = a.getPixel(x, y);
                int q = b.getPixel(x, y);
                total += Math.abs(Color.red(p) - Color.red(q))
                        + Math.abs(Color.green(p) - Color.green(q))
                        + Math.abs(Color.blue(p) - Color.blue(q));
            }
        }
        return (int) (total / (3L * width * height));
    }

    private static boolean isPlaying(Instrumentation instrumentation, MediaView view) {
        boolean[] playing = new boolean[1];
        instrumentation.runOnMainSync(() -> playing[0] = view.isPlaying());
        return playing[0];
    }

    /** A view's part of a screenshot. */
    @NonNull
    private static Bitmap crop(Instrumentation instrumentation, @NonNull Bitmap screen,
            @NonNull View view) {
        int[] location = new int[2];
        int[] size = new int[2];
        instrumentation.runOnMainSync(() -> {
            view.getLocationOnScreen(location);
            size[0] = view.getWidth();
            size[1] = view.getHeight();
        });
        return Bitmap.createBitmap(screen, location[0], location[1],
                Math.min(size[0], screen.getWidth() - location[0]),
                Math.min(size[1], screen.getHeight() - location[1]));
    }

    private static void save(@NonNull Bitmap bitmap, @NonNull String name) throws IOException {
        File directory = new File(context().getExternalFilesDir(null), "scale-types");
        if (!directory.isDirectory() && !directory.mkdirs()) {
            throw new IOException("Unable to make " + directory);
        }
        try (FileOutputStream out = new FileOutputStream(new File(directory,
                name + "-api" + Build.VERSION.SDK_INT + ".png"))) {
            bitmap.compress(Bitmap.CompressFormat.PNG, 100, out);
        }
    }

    @NonNull
    private static Context context() {
        return InstrumentationRegistry.getInstrumentation().getTargetContext();
    }
}
