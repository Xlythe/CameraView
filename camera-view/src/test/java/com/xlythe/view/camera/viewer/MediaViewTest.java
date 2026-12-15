package com.xlythe.view.camera.viewer;

import static com.xlythe.view.camera.ImageViewPlacement.VIEW_HEIGHT;
import static com.xlythe.view.camera.ImageViewPlacement.VIEW_WIDTH;
import static com.xlythe.view.camera.ImageViewPlacement.assertPlaced;
import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import android.app.Activity;
import android.content.Context;
import android.content.pm.ActivityInfo;
import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.ColorFilter;
import android.graphics.Matrix;
import android.graphics.PixelFormat;
import android.graphics.Rect;
import android.graphics.RectF;
import android.graphics.drawable.ColorDrawable;
import android.graphics.drawable.Drawable;
import android.media.MediaCodecInfo;
import android.media.MediaFormat;
import android.media.MediaMetadataRetriever;
import android.net.Uri;
import android.os.Build;
import com.xlythe.view.camera.PlaybackSession;
import android.view.KeyEvent;
import android.os.SystemClock;
import android.util.AttributeSet;
import android.view.MotionEvent;
import android.view.TextureView;
import android.view.ViewConfiguration;
import android.view.View;
import android.view.ViewGroup;
import android.widget.FrameLayout;
import android.widget.ImageView;

import androidx.exifinterface.media.ExifInterface;
import androidx.test.core.app.ApplicationProvider;

import com.xlythe.view.camera.ImageViewPlacement;
import com.xlythe.view.camera.MediaTags;
import com.xlythe.view.camera.MediaTestFiles;
import com.xlythe.view.camera.VideoView;
import com.xlythe.view.camera.shadow.ShadowAvailableTextureView;
import com.xlythe.view.camera.text.RecognizedText;
import com.xlythe.view.camera.text.TextSelectionView;
import com.xlythe.view.camera.text.TranslatedText;
import com.xlythe.view.camera.text.TranslatedTextView;

import org.junit.After;
import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.Robolectric;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.annotation.Config;
import org.robolectric.annotation.GraphicsMode;
import org.robolectric.shadows.MediaCodecInfoBuilder;
import org.robolectric.shadows.ShadowLooper;
import org.robolectric.shadows.ShadowMediaCodecList;
import org.robolectric.shadows.ShadowMediaExtractor;
import org.robolectric.shadows.ShadowMediaMetadataRetriever;
import org.robolectric.shadows.ShadowMediaPlayer;
import org.robolectric.shadows.util.DataSource;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.io.OutputStream;
import java.nio.file.Files;
import java.util.Collections;
import java.util.concurrent.TimeUnit;

/** What MediaView finds a file to be, and how it shows and plays it. */
@RunWith(RobolectricTestRunner.class)
// The region decoder Robolectric stands in for is the one before API 31.
@Config(sdk = 30)
@GraphicsMode(GraphicsMode.Mode.LEGACY)
public class MediaViewTest {
    private Activity mActivity;
    private MediaView mView;
    private final Recorder mRecorder = new Recorder();

    /** Remembers what the view reported. */
    private static final class Recorder implements MediaListener {
        int loaded = -1;
        boolean failed;

        @Override
        public void onMediaLoaded(int type) {
            loaded = type;
        }

        @Override
        public void onMediaFailed() {
            failed = true;
        }
    }

    @Before
    public void setUp() {
        MediaTestFiles.useFakeJpegXl(false);
        ShadowMediaCodecList.reset();
        ShadowMediaExtractor.reset();
        ShadowMediaPlayer.resetStaticState();
        // Robolectric's extractor knows a file by a name; every file here is the one source.
        // Set after the player's reset, which clears it. Every video here has a track an H.264
        // decoder takes, unless a test says otherwise.
        DataSource.setFileDescriptorTransform((descriptor, offset) -> SOURCE);
        ShadowMediaExtractor.addTrack(DataSource.toDataSource(SOURCE),
                MediaFormat.createVideoFormat("video/avc", 64, 48), new byte[0]);
        if (Build.VERSION.SDK_INT >= 29) {
            // Robolectric builds a codec list from Android 10.
            ShadowMediaCodecList.addCodec(MediaCodecInfoBuilder.newBuilder()
                    .setName("test.avc.decoder")
                    .setCapabilities(MediaCodecInfoBuilder.CodecCapabilitiesBuilder.newBuilder()
                            .setMediaFormat(MediaFormat.createVideoFormat("video/avc", 64, 48))
                            .setProfileLevels(new MediaCodecInfo.CodecProfileLevel[0])
                            .setColorFormats(new int[] {
                                    MediaCodecInfo.CodecCapabilities.COLOR_FormatYUV420Flexible})
                            .build())
                    .build());
        }
        ShadowMediaPlayer.setMediaInfoProvider(
                source -> new ShadowMediaPlayer.MediaInfo(4000, 0));
        mActivity = Robolectric.buildActivity(Activity.class).setup().get();
        mView = new MediaView(mActivity);
        mView.setExecutor(Runnable::run);
        mView.setMediaListener(mRecorder);
        FrameLayout root = new FrameLayout(mActivity);
        root.addView(mView, new ViewGroup.LayoutParams(400, 300));
        mActivity.setContentView(root);
        mView.layout(0, 0, 400, 300);
    }

    @After
    public void tearDown() {
        MediaTestFiles.useFakeJpegXl(false);
        ShadowMediaCodecList.reset();
        ShadowMediaExtractor.reset();
        DataSource.reset();
    }

    /** What Robolectric's extractor knows every file here as. */
    private static final String SOURCE = "media-view-test";

    /** Gives every file a video track of a format, which no decoder here takes, alone. */
    private static void videoTrackWithoutADecoder(String mime) {
        ShadowMediaExtractor.reset();
        ShadowMediaExtractor.addTrack(DataSource.toDataSource(SOURCE),
                MediaFormat.createVideoFormat(mime, 64, 48), new byte[0]);
    }

    private static File file(byte[] bytes, String suffix) throws IOException {
        File file = File.createTempFile("media", suffix);
        file.deleteOnExit();
        Files.write(file.toPath(), bytes);
        return file;
    }

    /** A real JPEG of a size, with XMP in an APP1 segment straight after its start. */
    static byte[] jpeg(int width, int height, String xmp) {
        // Encoded by the JVM's own ImageIO, since the legacy graphics' encoder writes no real
        // JPEG; reached by name, since the Android classpath the tests compile against has none.
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        try {
            Class<?> type = Class.forName("java.awt.image.BufferedImage");
            Object image = type.getConstructor(int.class, int.class, int.class)
                    .newInstance(width, height, 1);
            Class.forName("javax.imageio.ImageIO").getMethod("write",
                    Class.forName("java.awt.image.RenderedImage"), String.class,
                    OutputStream.class).invoke(null, image, "jpg", out);
        } catch (ReflectiveOperationException e) {
            throw new AssertionError(e);
        }
        byte[] picture = out.toByteArray();
        if (xmp == null) {
            return picture;
        }
        byte[] identifier = "http://ns.adobe.com/xap/1.0/\u0000"
                .getBytes(StandardCharsets.ISO_8859_1);
        byte[] packet = xmp.getBytes(StandardCharsets.UTF_8);
        int length = 2 + identifier.length + packet.length;
        ByteArrayOutputStream withXmp = new ByteArrayOutputStream();
        withXmp.write(picture, 0, 2);
        withXmp.write(0xFF);
        withXmp.write(0xE1);
        withXmp.write(length >> 8);
        withXmp.write(length & 0xFF);
        withXmp.write(identifier, 0, identifier.length);
        withXmp.write(packet, 0, packet.length);
        withXmp.write(picture, 2, picture.length - 2);
        return withXmp.toByteArray();
    }

    private static String gpano(String attributes) {
        return "<x:xmpmeta xmlns:x=\"adobe:ns:meta/\"><rdf:RDF xmlns:rdf=\"http://www.w3.org/"
                + "1999/02/22-rdf-syntax-ns#\"><rdf:Description rdf:about=\"\" xmlns:GPano=\""
                + "http://ns.google.com/photos/1.0/panorama/\" " + attributes
                + "/></rdf:RDF></x:xmpmeta>";
    }

    private void show(File file) {
        mView.setFile(file);
        ShadowLooper.idleMainLooper();
    }

    /** Waits for the picture to load, which LargeImageView decodes on a thread of its own. */
    private void waitForThePicture() throws InterruptedException {
        waitForThePicture(mRecorder);
        mView.draw(new Canvas(Bitmap.createBitmap(400, 300, Bitmap.Config.ARGB_8888)));
    }

    /** Waits for the view reporting to {@code recorder} to load its picture. */
    private static void waitForThePicture(Recorder recorder) throws InterruptedException {
        for (int i = 0; i < 500 && recorder.loaded != MediaView.PICTURE; i++) {
            Thread.sleep(10);
            ShadowLooper.idleMainLooper();
        }
        assertEquals(MediaView.PICTURE, recorder.loaded);
    }

    /** The child of a type the view laid over its picture, or null. */
    private <T extends View> T child(Class<T> type) {
        for (int i = 0; i < mView.getChildCount(); i++) {
            if (type.isInstance(mView.getChildAt(i))) {
                return type.cast(mView.getChildAt(i));
            }
        }
        return null;
    }

    /** One word, "Hello", from (8, 8) to (40, 24) of a picture. */
    private static RecognizedText hello() {
        float[] corners = {8, 8, 40, 8, 40, 24, 8, 24};
        RecognizedText.Word word = new RecognizedText.Word("Hello", corners, 0.9f, "en", 0, 5);
        RecognizedText.Line line = new RecognizedText.Line("Hello", corners, 0.9f, "en",
                Collections.singletonList(word));
        return new RecognizedText(Collections.singletonList(new RecognizedText.Block("Hello",
                corners, 0.9f, "en", Collections.singletonList(line))));
    }

    /**
     * Text over a picture is drawn where the picture is, and a long press on a word selects it
     * rather than leaving it to the picture.
     */
    @Test
    public void textOverAPictureFollowsItAndALongPressSelectsAWord() throws Exception {
        show(file(jpeg(64, 48, null), ".jpg"));
        waitForThePicture();
        RecognizedText text = hello();
        Bitmap picture = Bitmap.createBitmap(64, 48, Bitmap.Config.ARGB_8888);
        picture.eraseColor(Color.BLUE);
        TranslatedText translated = new TranslatedText.Builder(text, picture)
                .setText(text.getBlocks().get(0), "Hallo").build();

        mView.setRecognizedText(text);
        mView.setTranslatedText(translated);
        mView.draw(new Canvas(Bitmap.createBitmap(400, 300, Bitmap.Config.ARGB_8888)));

        TextSelectionView selection = child(TextSelectionView.class);
        TranslatedTextView translation = child(TranslatedTextView.class);
        assertNotNull(selection);
        assertNotNull(translation);
        assertEquals(View.VISIBLE, selection.getVisibility());
        assertEquals(View.VISIBLE, translation.getVisibility());
        assertEquals("Hallo", translation.getText().getText());
        assertTrue("the selection lies over the picture",
                mView.indexOfChild(selection) > mView.indexOfChild(mView.getContentView()));

        // The middle of the word, where the picture is drawn.
        Matrix pictureToView = new Matrix();
        assertTrue(((LargeImageView) mView.getContentView()).getPictureToView(pictureToView));
        float[] middle = {24, 16};
        pictureToView.mapPoints(middle);
        long down = SystemClock.uptimeMillis();
        mView.dispatchTouchEvent(MotionEvent.obtain(down, down, MotionEvent.ACTION_DOWN,
                middle[0], middle[1], 0));
        ShadowLooper.idleMainLooper(ViewConfiguration.getLongPressTimeout() + 50,
                TimeUnit.MILLISECONDS);
        mView.dispatchTouchEvent(MotionEvent.obtain(down, SystemClock.uptimeMillis(),
                MotionEvent.ACTION_UP, middle[0], middle[1], 0));
        assertEquals("Hello", selection.getSelectedText());

        // Another file forgets the text read from this one.
        show(file(jpeg(32, 24, null), ".jpg"));
        assertNull(child(TextSelectionView.class));
        assertNull(child(TranslatedTextView.class));
    }

    /** Text given for something that isn't a picture lays nothing over it. */
    @Test
    public void textOverAnythingButAPictureIsNotShown() throws IOException {
        show(file(ApngDecoderTest.everyOperation(), ".png"));
        ShadowLooper.idleMainLooper();
        assertEquals(MediaView.ANIMATION, mView.getMediaType());
        mView.setRecognizedText(hello());
        assertNull(child(TextSelectionView.class));
    }

    @Test
    public void aPictureOpensFlat() throws IOException {
        show(file(jpeg(64, 48, null), ".jpg"));
        assertEquals(MediaView.PICTURE, mView.getMediaType());
        assertTrue(mView.getContentView() instanceof LargeImageView);
        assertFalse(mView.getContentView() instanceof PanoramaView);
    }

    /**
     * A picture the view moves on from lets go of its low-resolution copy at once, rather than
     * keeping it as a detached picture does for its return.
     */
    @Test
    public void aPictureLeftBehindLetsGoOfItsCopy() throws Exception {
        show(file(jpeg(64, 48, null), ".jpg"));
        waitForThePicture();
        Bitmap base = ((LargeImageView) mView.getContentView()).getBase();
        assertNotNull(base);

        mView.setFile(null);
        assertTrue(base.isRecycled());
    }

    @Test
    public void aWidePictureWithoutMetadataIsAPanorama() throws IOException {
        show(file(jpeg(300, 100, null), ".jpg"));
        assertEquals(MediaView.PANORAMA, mView.getMediaType());
        assertTrue(mView.getContentView() instanceof PanoramaView);
    }

    @Test
    public void coverageDecidesSphereOrPanorama() throws IOException {
        // A whole sphere.
        show(file(jpeg(200, 100, gpano("GPano:ProjectionType=\"equirectangular\" "
                + "GPano:FullPanoWidthPixels=\"200\" GPano:FullPanoHeightPixels=\"100\"")),
                ".jpg"));
        assertEquals(MediaView.PHOTOSPHERE, mView.getMediaType());
        assertTrue(mView.getContentView() instanceof PhotosphereView);

        // A panorama mode's band, a third of the sphere's height, with the same metadata.
        show(file(jpeg(300, 50, gpano("GPano:ProjectionType=\"equirectangular\" "
                + "GPano:CroppedAreaImageWidthPixels=\"300\" "
                + "GPano:CroppedAreaImageHeightPixels=\"50\" GPano:FullPanoWidthPixels=\"300\" "
                + "GPano:FullPanoHeightPixels=\"150\" GPano:CroppedAreaTopPixels=\"50\"")),
                ".jpg"));
        assertEquals(MediaView.PANORAMA, mView.getMediaType());

        // Never a sphere without metadata, however close to 2:1.
        show(file(jpeg(200, 100, null), ".jpg"));
        assertEquals(MediaView.PICTURE, mView.getMediaType());
    }

    @Test
    public void theTypeCanBeChosenAndUnchosen() throws IOException {
        show(file(jpeg(64, 48, null), ".jpg"));
        mView.setMediaType(MediaView.PHOTOSPHERE);
        ShadowLooper.idleMainLooper();
        assertEquals(MediaView.PHOTOSPHERE, mView.getMediaType());
        assertTrue(mView.getContentView() instanceof PhotosphereView);
        mView.setMediaType(MediaView.PANORAMA);
        assertTrue(mView.getContentView() instanceof PanoramaView);
        mView.setMediaType(MediaView.UNKNOWN);
        assertEquals(MediaView.PICTURE, mView.getMediaType());
        mView.setMediaType(MediaView.UNKNOWN);
        assertEquals(MediaView.PICTURE, mView.getMediaType());
    }

    @Test
    public void aMissingFileFails() {
        show(new File("/nowhere/to/be/found.jpg"));
        assertTrue(mRecorder.failed);
        assertEquals(MediaView.UNKNOWN, mView.getMediaType());
        assertNull(mView.getContentView());
        assertTrue(mView.hasFailed());
    }

    /** A real JPEG XL, a bare codestream that stands 924 by 1386 upright. */
    private static byte[] jpegXl() throws IOException {
        ByteArrayOutputStream jxl = new ByteArrayOutputStream();
        try (InputStream in = MediaViewTest.class.getResourceAsStream(
                "/media/libjxl_sunset_logo.jxl")) {
            byte[] buffer = new byte[4096];
            int read;
            while ((read = in.read(buffer)) > 0) {
                jxl.write(buffer, 0, read);
            }
        }
        return jxl.toByteArray();
    }

    /** With the add-on, a JPEG XL opens as a picture, decoded by it. */
    @Test
    public void aJpegXlShowsWithTheAddOn() throws IOException {
        MediaTestFiles.useFakeJpegXl(true);
        show(file(jpegXl(), ".jxl"));
        assertFalse(mRecorder.failed);
        assertFalse(mView.hasFailed());
        assertEquals(MediaView.PICTURE, mView.getMediaType());
        assertTrue(mView.getContentView() instanceof LargeImageView);
    }

    /**
     * Without the add-on, a JPEG XL, which no release of Android decodes, fails and shows the
     * error placeholder, even where the platform's decoders here would make something of its
     * bytes.
     */
    @Test
    public void aJpegXlFails() throws IOException {
        show(file(jpegXl(), ".jxl"));
        assertTrue(mRecorder.failed);
        assertEquals(-1, mRecorder.loaded);
        assertEquals(MediaView.UNKNOWN, mView.getMediaType());
        assertNull(mView.getContentView());
        assertTrue(mView.hasFailed());
    }

    /**
     * A DNG whose raw image and previews are JPEG XL, as ProRAW and Expert RAW write them, shows
     * its preview with the add-on.
     */
    @Test
    public void aJpegXlDngShowsItsPreviewWithTheAddOn() throws IOException {
        MediaTestFiles.useFakeJpegXl(true);
        show(file(JxlDngFiles.proRawShaped(ExifInterface.ORIENTATION_ROTATE_90), ".dng"));
        assertFalse(mRecorder.failed);
        assertFalse(mView.hasFailed());
        assertEquals(MediaView.PICTURE, mView.getMediaType());
        assertTrue(mView.getContentView() instanceof LargeImageView);
    }

    /**
     * Without the add-on, the same DNG fails and shows the error placeholder, even where the
     * platform's decoders here would make something of its bytes.
     */
    @Test
    public void aJpegXlDngFailsWithoutTheAddOn() throws IOException {
        show(file(JxlDngFiles.proRawShaped(ExifInterface.ORIENTATION_ROTATE_90), ".dng"));
        assertTrue(mRecorder.failed);
        assertNull(mView.getContentView());
        assertTrue(mView.hasFailed());
    }

    /**
     * A video no decoder here takes fails before it plays, rather than playing its sound over
     * nothing, and shows the error placeholder.
     */
    @Test
    @Config(sdk = 30)
    public void aVideoNoDecoderTakesFails() throws IOException {
        videoTrackWithoutADecoder("video/av01");
        show(file(MediaTestFiles.movie(), ".mp4"));
        assertTrue(mRecorder.failed);
        assertEquals(-1, mRecorder.loaded);
        assertEquals(MediaView.VIDEO, mView.getMediaType());
        assertNull(mView.getContentView());
        assertTrue(mView.hasFailed());
        assertFalse(mView.play());

        // A 360° video too.
        mRecorder.failed = false;
        show(file(MediaTestFiles.sphericalMovie(), ".mp4"));
        assertTrue(mRecorder.failed);
        assertNull(mView.getContentView());
    }

    /**
     * What showed and then cannot play is reported failed and shows it, as a video does when
     * Android 4.0's software decoder gives up on H.264 High with (1, UNKNOWN_ERROR).
     */
    @Test
    public void whatShowedThenCannotPlayShowsItFailed() throws IOException {
        ShadowMediaPlayer[] created = new ShadowMediaPlayer[1];
        ShadowMediaPlayer.setCreateListener((player, shadow) -> created[0] = shadow);
        show(file(MediaTestFiles.mp3WithCover(null), ".mp3"));
        ShadowLooper.idleMainLooper();
        assertEquals(MediaView.AUDIO, mRecorder.loaded);
        assertTrue(mView.performClick());
        assertTrue(mView.isPlaying());
        assertFalse(mView.hasFailed());

        created[0].invokeErrorListener(1, Integer.MIN_VALUE);
        assertTrue(mRecorder.failed);
        assertTrue(mView.hasFailed());
        assertFalse(mView.isPlaying());
        assertNull(mView.getContentView());
        assertEquals(MediaView.AUDIO, mView.getMediaType());

        // Reported once; a new file starts afresh.
        mRecorder.failed = false;
        created[0].invokeErrorListener(1, Integer.MIN_VALUE);
        assertFalse(mRecorder.failed);

        // An error once prepared that stops nothing, such as a stream that cannot seek, does not
        // fail it.
        show(file(MediaTestFiles.mp3WithCover(null), ".mp3"));
        ShadowLooper.idleMainLooper();
        assertTrue(mView.play());
        created[0].invokeErrorListener(Integer.MIN_VALUE, 0);
        assertFalse(mRecorder.failed);
        assertFalse(mView.hasFailed());
        show(file(jpeg(64, 48, null), ".jpg"));
        assertFalse(mView.hasFailed());
    }

    /**
     * A recording answers the playback keys while the view has focus, and the media keys of a
     * headset or remote through a session from its first play.
     */
    @Test
    public void aRecordingAnswersThePlaybackKeys() throws IOException {
        show(file(MediaTestFiles.mp3WithCover(null), ".mp3"));
        ShadowLooper.idleMainLooper();
        assertEquals(MediaView.AUDIO, mRecorder.loaded);
        assertTrue(mView.isFocusable());

        assertFalse(mView.isPlaying());
        boolean answered = pressKey(KeyEvent.KEYCODE_SPACE);
        assertTrue("Space plays: answered=" + answered + " content=" + mView.getContentView()
                + " session=" + mView.getPlaybackSession(), mView.isPlaying());
        assertTrue(pressKey(KeyEvent.KEYCODE_M));
        assertTrue("M mutes", mView.isMuted());
        assertTrue(pressKey(KeyEvent.KEYCODE_L));
        assertTrue(pressKey(KeyEvent.KEYCODE_K));
        assertFalse("K pauses", mView.isPlaying());
        assertFalse("other keys pass through", pressKey(KeyEvent.KEYCODE_A));

        PlaybackSession session = mView.getPlaybackSession();
        assertNotNull("the first play claimed the media keys", session);
        session.getCallback().onPlay();
        assertTrue(mView.isPlaying());
        session.getCallback().onPause();
        assertFalse(mView.isPlaying());
    }

    /** Presses and lets go of a key, returning whether the view answered it. */
    private boolean pressKey(int keyCode) {
        long now = SystemClock.uptimeMillis();
        boolean down = mView.onKeyDown(keyCode,
                new KeyEvent(now, now, KeyEvent.ACTION_DOWN, keyCode, 0));
        boolean up = mView.onKeyUp(keyCode,
                new KeyEvent(now, now, KeyEvent.ACTION_UP, keyCode, 0));
        return down && up;
    }

    /** A motion photo whose clip no decoder here takes stays on its still when held. */
    @Test
    @Config(sdk = 30)
    public void aMotionPhotoWhoseClipCannotPlayStaysStill() throws IOException {
        videoTrackWithoutADecoder("video/hevc");
        byte[] video = MediaTestFiles.mp4Clip(500);
        String packet = MediaTestFiles.motionPhotoXmp(video.length);
        show(file(MediaTestFiles.concat(jpeg(64, 48, packet), video), ".jpg"));
        assertEquals(MediaView.MOTION_PHOTO, mView.getMediaType());
        assertFalse(mRecorder.failed);
        mView.performLongClick();
        assertFalse(hasClip());
    }

    /** The error placeholder is drawn in the middle, at its own size; it can be taken away. */
    @Test
    public void theErrorPlaceholderCanBeReplacedOrTakenAway() {
        assertNotNull(mView.getErrorPlaceholder());
        Recording replacement = new Recording(40, 20);
        mView.setErrorPlaceholder(replacement);
        assertEquals(replacement, mView.getErrorPlaceholder());
        show(new File("/nowhere/to/be/found.jpg"));
        mView.draw(new Canvas(Bitmap.createBitmap(400, 300, Bitmap.Config.ARGB_8888)));
        assertEquals(new Rect(180, 140, 220, 160), replacement.drawnAt);

        // Larger than the view, it is shrunk to fit, keeping its shape.
        Recording large = new Recording(800, 300);
        mView.setErrorPlaceholder(large);
        mView.draw(new Canvas(Bitmap.createBitmap(400, 300, Bitmap.Config.ARGB_8888)));
        assertEquals(new Rect(0, 75, 400, 225), large.drawnAt);

        mView.setErrorPlaceholder(null);
        assertNull(mView.getErrorPlaceholder());
        mView.draw(new Canvas(Bitmap.createBitmap(400, 300, Bitmap.Config.ARGB_8888)));
    }

    /** The library's own error icon: in colorControlNormal, in the middle, nowhere else. */
    @Test
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    public void theLibrarysErrorIconIsDrawnInTheMiddle() {
        show(new File("/nowhere/to/be/found.jpg"));
        Bitmap bitmap = Bitmap.createBitmap(400, 300, Bitmap.Config.ARGB_8888);
        mView.draw(new Canvas(bitmap));
        // The icon is a quarter of the shorter side, 75 px, around the middle; the corners of the
        // view are left alone.
        int drawn = 0;
        for (int x = 160; x < 240; x++) {
            for (int y = 110; y < 190; y++) {
                if (Color.alpha(bitmap.getPixel(x, y)) > 0) {
                    drawn++;
                }
            }
        }
        assertTrue("the icon should be drawn, " + drawn + " pixels were", drawn > 300);
        // The line across, through the middle.
        assertTrue(Color.alpha(bitmap.getPixel(200, 150)) > 0);
        // The frame's top, left and right sides, away from the line; and inside it, nothing.
        assertTrue(Color.alpha(bitmap.getPixel(215, 131)) > 0);
        assertTrue(Color.alpha(bitmap.getPixel(175, 160)) > 0);
        assertTrue(Color.alpha(bitmap.getPixel(225, 140)) > 0);
        assertEquals(0, bitmap.getPixel(210, 140));
        assertEquals(0, bitmap.getPixel(5, 5));
        assertEquals(0, bitmap.getPixel(395, 295));
        assertEquals(0, bitmap.getPixel(100, 150));
    }

    /** Draws nothing, and remembers where it was asked to. */
    private static final class Recording extends Drawable {
        private final int mWidth;
        private final int mHeight;
        Rect drawnAt;

        Recording(int width, int height) {
            mWidth = width;
            mHeight = height;
        }

        @Override
        public void draw(Canvas canvas) {
            drawnAt = new Rect(getBounds());
        }

        @Override
        public int getIntrinsicWidth() {
            return mWidth;
        }

        @Override
        public int getIntrinsicHeight() {
            return mHeight;
        }

        @Override
        public void setAlpha(int alpha) {}

        @Override
        public void setColorFilter(ColorFilter filter) {}

        @Override
        public int getOpacity() {
            return PixelFormat.TRANSLUCENT;
        }
    }

    @Test
    public void nothingShowsForNull() throws IOException {
        show(file(jpeg(64, 48, null), ".jpg"));
        mView.setFile(null);
        assertNull(mView.getContentView());
        mView.setUri(null);
        assertEquals(MediaView.UNKNOWN, mView.getMediaType());
    }

    /**
     * A feed over the network can't be read ahead to tell what it is, and an RTSP camera can't be
     * opened by anything but a player, so it goes straight to a video view, which plays it.
     */
    @Test
    public void aFeedOverTheNetworkGoesToAVideoView() {
        for (String feed : new String[] {"rtsp://192.0.2.10:554/stream1",
                "https://example.com/live/index.m3u8", "http://192.0.2.4:8080/vod/manifest.mpd"}) {
            mView.setUri(Uri.parse(feed));
            ShadowLooper.idleMainLooper();
            assertEquals(feed, MediaView.VIDEO, mView.getMediaType());
            assertTrue(feed, mView.getContentView() instanceof VideoView);
            assertFalse(feed, mRecorder.failed);
            mView.setUri(null);
        }
    }

    @Test
    public void aVideoGoesToAVideoView() throws IOException {
        File movie = file(MediaTestFiles.movie(), ".mp4");
        show(movie);
        assertEquals(MediaView.VIDEO, mView.getMediaType());
        assertTrue(mView.getContentView() instanceof VideoView);
        // Taps are the media view's, so the video view does not take them for its own.
        assertTrue(mView.getContentView().isClickable());
        assertFalse(mView.isPlaying());
    }

    @Test
    public void aSphericalVideoIsDrawnOnTheSphere() throws IOException {
        show(file(MediaTestFiles.sphericalMovie(), ".mp4"));
        assertEquals(MediaView.SPHERICAL_VIDEO, mView.getMediaType());
        PhotosphereView sphere = (PhotosphereView) mView.getContentView();
        assertTrue(sphere.getRenderer().hasVideo());
        mView.setFile(null);
        assertFalse(sphere.getRenderer().hasVideo());
    }

    @Test
    public void soundShowsItsCoverOrAnIconAndATapPlaysIt() throws IOException {
        File mp3 = file(MediaTestFiles.mp3WithCover(jpeg(20, 20, null)), ".mp3");
        show(mp3);
        assertEquals(MediaView.AUDIO, mView.getMediaType());
        ImageView image = (ImageView) mView.getContentView();
        assertNotNull(image.getDrawable());
        ShadowLooper.idleMainLooper();
        assertEquals(MediaView.AUDIO, mRecorder.loaded);

        assertTrue(mView.performClick());
        assertTrue(mView.isPlaying());
        mView.draw(new Canvas(Bitmap.createBitmap(400, 300, Bitmap.Config.ARGB_8888)));
        assertTrue(mView.pause());
        assertFalse(mView.isPlaying());
        assertFalse(mView.pause());
        assertTrue(mView.play());

        mView.setTapToPlayEnabled(false);
        assertFalse(mView.isTapToPlayEnabled());
        mView.performClick();
        assertTrue(mView.isPlaying());

        // Without a cover, the icon, which can be replaced or taken away.
        show(file(MediaTestFiles.mp3WithCover(null), ".mp3"));
        image = (ImageView) mView.getContentView();
        assertNotNull(image.getDrawable());
        ColorDrawable replacement = new ColorDrawable(0xFF00FF00);
        mView.setAudioPlaceholder(replacement);
        assertEquals(replacement, image.getDrawable());
        mView.setAudioPlaceholder(null);
        assertNull(image.getDrawable());
    }

    @Test
    public void holdingAMotionPhotoPlaysItsClip() throws IOException {
        byte[] picture = jpeg(64, 48, null);
        byte[] video = MediaTestFiles.mp4Clip(500);
        String packet = MediaTestFiles.motionPhotoXmp(video.length);
        byte[] motion = MediaTestFiles.concat(jpeg(64, 48, packet), video);
        show(file(motion, ".jpg"));
        assertEquals(MediaView.MOTION_PHOTO, mView.getMediaType());
        assertTrue(mView.getContentView() instanceof LargeImageView);

        long now = SystemClock.uptimeMillis();
        assertTrue(mView.performLongClick());
        assertTrue(hasClip());
        // The clip stops when the finger lifts.
        mView.dispatchTouchEvent(MotionEvent.obtain(now, now, MotionEvent.ACTION_UP, 10, 10, 0));
        assertFalse(hasClip());

        mView.setHoldToPlayEnabled(false);
        assertFalse(mView.isHoldToPlayEnabled());
        mView.performLongClick();
        assertFalse(hasClip());
    }

    private boolean hasClip() {
        for (int i = 0; i < mView.getChildCount(); i++) {
            if (mView.getChildAt(i) instanceof TextureView
                    && !(mView.getChildAt(i).getParent() instanceof VideoView)) {
                return true;
            }
        }
        return false;
    }

    /** Before Android 14 a gain map is only extra bytes, so the picture holds nothing. */
    @Test
    public void aGainMapIsSdrBeforeAndroid14() throws IOException {
        show(file(MediaTestFiles.gainMapJpeg(), ".jpg"));
        assertEquals(MediaView.PICTURE, mView.getMediaType());
        assertFalse(mView.isHoldingHdr());
    }

    /**
     * An HDR picture holds its window in HDR while it shows, and lets go once it's off the screen.
     * Under native graphics, since the legacy graphics have no region decoder on Android 14: the
     * picture fails there, on LargeImageView's own thread, and a failed picture lets go of HDR.
     * Asked once each picture has loaded, for the same reason.
     */
    @Test
    @Config(sdk = 34)
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    public void hdrHoldsTheWindowOnlyWhileItShows() throws Exception {
        int before = mActivity.getWindow().getColorMode();
        show(file(MediaTestFiles.gainMapJpeg(jpeg(64, 48, null), jpeg(32, 24, null)), ".jpg"));
        waitForThePicture();
        assertTrue(mView.isHoldingHdr());
        assertEquals(ActivityInfo.COLOR_MODE_HDR, mActivity.getWindow().getColorMode());

        // The released toggle is kept, and does nothing: HDR is the picture's to decide.
        turnHdrOff(mView);
        assertTrue(mView.isHoldingHdr());
        assertEquals(ActivityInfo.COLOR_MODE_HDR, mActivity.getWindow().getColorMode());

        // Off the screen, the window goes back.
        ((ViewGroup) mView.getParent()).removeView(mView);
        assertFalse(mView.isHoldingHdr());
        assertEquals(before, mActivity.getWindow().getColorMode());

        // An SDR picture holds nothing, once it shows too.
        MediaView other = new MediaView(mActivity);
        Recorder shown = new Recorder();
        other.setExecutor(Runnable::run);
        other.setMediaListener(shown);
        mActivity.setContentView(other);
        other.setFile(file(jpeg(64, 48, null), ".jpg"));
        waitForThePicture(shown);
        assertFalse(other.isHoldingHdr());
    }

    /**
     * Every scale type is taken and handed to what shows: a picture, a motion photo's still, a
     * cover, a video and an animation each take it on, set before they show or while they do.
     */
    @Test
    public void everyScaleTypeReachesWhatShows() throws IOException {
        assertEquals(ImageView.ScaleType.FIT_CENTER, mView.getScaleType());
        byte[] clip = MediaTestFiles.mp4Clip(500);
        byte[] motionPhoto = MediaTestFiles.concat(
                jpeg(64, 48, MediaTestFiles.motionPhotoXmp(clip.length)), clip);
        ImageView.ScaleType[] types = ImageView.ScaleType.values();
        for (int i = 0; i < types.length; i++) {
            ImageView.ScaleType type = types[i];
            ImageView.ScaleType next = types[(i + 1) % types.length];
            mView.setScaleType(type);
            assertEquals(type, mView.getScaleType());

            show(file(jpeg(64, 32, null), ".jpg"));
            assertEquals(MediaView.PICTURE, mView.getMediaType());
            LargeImageView picture = (LargeImageView) mView.getContentView();
            assertEquals(type, picture.getScaleType());
            mView.setScaleType(next);
            assertEquals(next, picture.getScaleType());
            mView.setScaleType(type);

            show(file(motionPhoto, ".jpg"));
            assertEquals(MediaView.MOTION_PHOTO, mView.getMediaType());
            assertEquals(type, ((LargeImageView) mView.getContentView()).getScaleType());

            show(file(MediaTestFiles.mp3WithCover(jpeg(20, 10, null)), ".mp3"));
            ImageView cover = (ImageView) mView.getContentView();
            assertEquals(type, cover.getScaleType());
            mView.setScaleType(next);
            assertEquals(next, cover.getScaleType());
            mView.setScaleType(type);

            show(file(MediaTestFiles.movie(), ".mp4"));
            VideoView video = (VideoView) mView.getContentView();
            assertEquals(type, video.getScaleType());
            mView.setScaleType(next);
            assertEquals(next, video.getScaleType());
            mView.setScaleType(type);

            show(file(ApngDecoderTest.everyOperation(), ".png"));
            AnimationView animation = (AnimationView) mView.getContentView();
            assertEquals(type, animation.getScaleType());
            mView.setScaleType(next);
            assertEquals(next, animation.getScaleType());
        }
    }

    /** Sound with no cover shows the library's icon at its own size, whatever the scale type. */
    @Test
    public void theIconForSoundIsNotScaled() throws IOException {
        mView.setScaleType(ImageView.ScaleType.FIT_XY);
        show(file(MediaTestFiles.mp3WithCover(null), ".mp3"));
        assertEquals(ImageView.ScaleType.CENTER_INSIDE,
                ((ImageView) mView.getContentView()).getScaleType());
    }

    /**
     * A picture and a motion photo's still open where ImageView puts a picture of their size,
     * for every scale type, landscape in a portrait view.
     */
    @Test
    public void aPictureOpensWhereImageViewWouldPutIt() throws IOException {
        portrait();
        byte[] clip = MediaTestFiles.mp4Clip(500);
        File picture = file(jpeg(640, 480, null), ".jpg");
        File motionPhoto = file(MediaTestFiles.concat(
                jpeg(640, 480, MediaTestFiles.motionPhotoXmp(clip.length)), clip), ".jpg");
        for (ImageView.ScaleType type : ImageView.ScaleType.values()) {
            mView.setScaleType(type);
            for (File file : new File[] {picture, motionPhoto}) {
                show(file);
                portrait();
                LargeImageView still = (LargeImageView) mView.getContentView();
                awaitOpened(still);
                Viewport viewport = still.mViewport;
                RectF placed = new RectF(viewport.getX(), viewport.getY(),
                        viewport.getX() + 640 * viewport.getScaleX(),
                        viewport.getY() + 480 * viewport.getScaleY());
                assertPlaced(type + " " + mView.getMediaType(),
                        ImageViewPlacement.of(type, 640, 480, VIEW_WIDTH, VIEW_HEIGHT), placed,
                        1e-2f);
            }
        }
    }

    /** An animation is drawn where ImageView puts a picture of its size, for every scale type. */
    @Test
    public void anAnimationIsDrawnWhereImageViewWouldPutIt() throws IOException {
        portrait();
        show(file(ApngDecoderTest.apng(64, 48, 0, null,
                new ApngDecoderTest.FrameSpec(0, 0, 64, 48, Color.RED, 1, 10, 0, 0),
                new ApngDecoderTest.FrameSpec(0, 0, 64, 48, Color.BLUE, 1, 10, 0, 0)), ".png"));
        assertEquals(MediaView.ANIMATION, mView.getMediaType());
        portrait();
        AnimationView animation = (AnimationView) mView.getContentView();
        Canvas canvas = new Canvas(Bitmap.createBitmap(VIEW_WIDTH, VIEW_HEIGHT,
                Bitmap.Config.ARGB_8888));
        for (ImageView.ScaleType type : ImageView.ScaleType.values()) {
            mView.setScaleType(type);
            animation.draw(canvas);
            assertPlaced(type.toString(), ImageViewPlacement.of(type, 64, 48, VIEW_WIDTH,
                    VIEW_HEIGHT), animation.getDrawnBounds(), 1e-3f);
        }
    }

    /**
     * Before its still opens, a motion photo's clip lands where ImageView puts a picture of its
     * size; once it has, it covers the still wherever the still shows, whatever the two's
     * resolutions.
     */
    @Test
    public void aClipIsPlacedOverItsStill() {
        for (ImageView.ScaleType type : ImageView.ScaleType.values()) {
            for (int[] size : new int[][] {{640, 480}, {64, 48}, {1001, 333}}) {
                assertPlaced(type + " " + size[0] + "x" + size[1],
                        ImageViewPlacement.of(type, size[0], size[1], VIEW_WIDTH, VIEW_HEIGHT),
                        clipPlaced(MediaView.clipTransform(size[0], size[1], VIEW_WIDTH,
                                VIEW_HEIGHT, type, null, null)), 1e-2f);
            }
            // A 4032 x 3024 still with a 1440 x 1080 clip, the clip over the still.
            RectF still = ImageViewPlacement.of(type, 4032, 3024, VIEW_WIDTH, VIEW_HEIGHT);
            assertPlaced(type + " over its still", still, clipPlaced(MediaView.clipTransform(
                    1440, 1080, VIEW_WIDTH, VIEW_HEIGHT, type, new int[] {4032, 3024}, still)),
                    1e-2f);
        }
    }

    /**
     * Held, a motion photo plays its clip over its still where the scale type put the still:
     * here a still four times the clip's size, which CENTER and MATRIX show by its pixels.
     */
    @Test
    @Config(shadows = {ShadowAvailableTextureView.class})
    public void aHeldClipPlaysOverItsStill() throws IOException {
        // The clip's player never finishes preparing, so the clip stays up however long the
        // test takes; where it is placed does not wait on its player.
        ShadowMediaPlayer.setMediaInfoProvider(source -> new ShadowMediaPlayer.MediaInfo(4000, -1));
        ShadowMediaMetadataRetriever.addMetadata(DataSource.toDataSource(SOURCE),
                MediaMetadataRetriever.METADATA_KEY_VIDEO_WIDTH, "160");
        ShadowMediaMetadataRetriever.addMetadata(DataSource.toDataSource(SOURCE),
                MediaMetadataRetriever.METADATA_KEY_VIDEO_HEIGHT, "120");
        portrait();
        byte[] clip = MediaTestFiles.mp4Clip(500);
        File motionPhoto = file(MediaTestFiles.concat(
                jpeg(640, 480, MediaTestFiles.motionPhotoXmp(clip.length)), clip), ".jpg");
        File other = file(jpeg(64, 48, null), ".jpg");
        for (ImageView.ScaleType type : ImageView.ScaleType.values()) {
            mView.setScaleType(type);
            show(other);
            show(motionPhoto);
            assertEquals(MediaView.MOTION_PHOTO, mView.getMediaType());
            portrait();
            awaitOpened((LargeImageView) mView.getContentView());
            assertTrue(mView.performLongClick());
            ShadowLooper.idleMainLooper();
            portrait();
            ShadowLooper.idleMainLooper();
            TextureView texture = clipView();
            assertPlaced(type.toString(),
                    ImageViewPlacement.of(type, 640, 480, VIEW_WIDTH, VIEW_HEIGHT),
                    clipPlaced(texture.getTransform(new Matrix())), 1e-2f);
            long now = SystemClock.uptimeMillis();
            mView.dispatchTouchEvent(MotionEvent.obtain(now, now, MotionEvent.ACTION_UP, 1, 1,
                    0));
        }
        ShadowMediaMetadataRetriever.reset();
    }

    /** Where a clip lands in the portrait view: stretched over it, then moved by a transform. */
    private static RectF clipPlaced(Matrix transform) {
        RectF placed = new RectF(0, 0, VIEW_WIDTH, VIEW_HEIGHT);
        transform.mapRect(placed);
        return placed;
    }

    /** The view a held motion photo's clip plays in. */
    private TextureView clipView() {
        for (int i = 0; i < mView.getChildCount(); i++) {
            if (mView.getChildAt(i) instanceof TextureView) {
                return (TextureView) mView.getChildAt(i);
            }
        }
        throw new AssertionError("No clip is playing");
    }

    /** android:scaleType takes every value it has, as ImageView reads them. */
    @Test
    public void readsEveryScaleTypeFromALayout() {
        Context context = ApplicationProvider.getApplicationContext();
        String[] names = {"matrix", "fitXY", "fitStart", "fitCenter", "fitEnd", "center",
                "centerCrop", "centerInside"};
        for (String name : names) {
            MediaView view = new MediaView(context, Robolectric.buildAttributeSet()
                    .addAttribute(android.R.attr.scaleType, name)
                    .build());
            ImageView image = new ImageView(context, Robolectric.buildAttributeSet()
                    .addAttribute(android.R.attr.scaleType, name)
                    .build());
            assertEquals(name, image.getScaleType(), view.getScaleType());
        }
    }

    /** Sizes the view as a phone held upright shows media, and lays out what it shows. */
    private void portrait() {
        mView.setLayoutParams(new FrameLayout.LayoutParams(VIEW_WIDTH, VIEW_HEIGHT));
        mView.measure(View.MeasureSpec.makeMeasureSpec(VIEW_WIDTH, View.MeasureSpec.EXACTLY),
                View.MeasureSpec.makeMeasureSpec(VIEW_HEIGHT, View.MeasureSpec.EXACTLY));
        mView.layout(0, 0, VIEW_WIDTH, VIEW_HEIGHT);
    }

    /** Waits for a picture, which opens on a thread of its own, to be placed. */
    private static void awaitOpened(LargeImageView view) {
        long deadline = System.currentTimeMillis() + 30_000;
        while (!view.mViewport.isReady()) {
            if (System.currentTimeMillis() > deadline) {
                throw new AssertionError("The picture never opened");
            }
            ShadowLooper.idleMainLooper();
            try {
                Thread.sleep(5);
            } catch (InterruptedException e) {
                throw new AssertionError(e);
            }
        }
    }

    /** A video loops, set before it shows or while it does. */
    @Test
    public void aVideoCanLoop() throws IOException {
        assertFalse(mView.isLooping());
        mView.setLooping(true);
        show(file(MediaTestFiles.movie(), ".mp4"));
        VideoView video = (VideoView) mView.getContentView();
        assertTrue(video.isLooping());

        mView.setLooping(false);
        assertFalse(mView.isLooping());
        assertFalse(video.isLooping());
    }

    /** Sound plays at the volume asked for, kept between 0 and 1, then or once it is ready. */
    @Test
    public void soundPlaysAtTheVolumeAskedFor() throws IOException {
        ShadowMediaPlayer[] created = new ShadowMediaPlayer[1];
        ShadowMediaPlayer.setCreateListener((player, shadow) -> created[0] = shadow);
        assertEquals(1f, mView.getVolume(), 0f);
        mView.setVolume(0.3f);
        show(file(MediaTestFiles.mp3WithCover(null), ".mp3"));
        ShadowLooper.idleMainLooper();
        assertEquals(MediaView.AUDIO, mRecorder.loaded);
        assertEquals(0.3f, created[0].getLeftVolume(), 1e-6f);
        assertEquals(0.3f, created[0].getRightVolume(), 1e-6f);

        mView.setVolume(2f);
        assertEquals(1f, mView.getVolume(), 0f);
        assertEquals(1f, created[0].getLeftVolume(), 1e-6f);
        mView.setVolume(-1f);
        assertEquals(0f, mView.getVolume(), 0f);
        assertEquals(0f, created[0].getRightVolume(), 1e-6f);
    }

    @SuppressWarnings("deprecation")
    private static void turnHdrOff(MediaView view) {
        view.setHdrEnabled(false);
        assertTrue(view.isHdrEnabled());
    }

    @Test
    public void settingsAreKept() {
        mView.setGyroscopeEnabled(true);
        assertTrue(mView.isGyroscopeEnabled());
        mView.setProgressVisible(false);
        assertFalse(mView.isProgressVisible());
        mView.setProgressColor(0xFFFF0000);
        mView.setProgressHeight(10);
        assertTrue(mView.isTapToPlayEnabled());
        assertTrue(mView.isHoldToPlayEnabled());
        assertEquals(0f, mView.getProgress(), 0f);
    }

    @Test
    public void readsItsAttributes() {
        Context context = ApplicationProvider.getApplicationContext();
        AttributeSet attributes = Robolectric.buildAttributeSet()
                .addAttribute(com.xlythe.view.camera.R.attr.mediaType, "panorama")
                .addAttribute(com.xlythe.view.camera.R.attr.tapToPlay, "false")
                .addAttribute(com.xlythe.view.camera.R.attr.holdToPlay, "false")
                .addAttribute(com.xlythe.view.camera.R.attr.mediaProgressVisible, "false")
                .addAttribute(com.xlythe.view.camera.R.attr.gyroscopeEnabled, "true")
                .addAttribute(com.xlythe.view.camera.R.attr.mediaProgressColor, "#ff00ff00")
                .addAttribute(com.xlythe.view.camera.R.attr.mediaProgressHeight, "4dp")
                .addAttribute(com.xlythe.view.camera.R.attr.audioPlaceholder, "@null")
                .addAttribute(com.xlythe.view.camera.R.attr.errorPlaceholder, "@null")
                .addAttribute(android.R.attr.scaleType, "centerCrop")
                .addAttribute(com.xlythe.view.camera.R.attr.mediaLooping, "true")
                .addAttribute(com.xlythe.view.camera.R.attr.mediaVolume, "0.25")
                .build();
        MediaView view = new MediaView(context, attributes);
        // @null takes the library's icons away; unset, they stay.
        assertNull(view.getErrorPlaceholder());
        assertNotNull(new MediaView(context, Robolectric.buildAttributeSet().build())
                .getErrorPlaceholder());
        assertFalse(view.isTapToPlayEnabled());
        assertFalse(view.isHoldToPlayEnabled());
        assertFalse(view.isProgressVisible());
        assertTrue(view.isGyroscopeEnabled());
        assertEquals(ImageView.ScaleType.CENTER_CROP, view.getScaleType());
        assertTrue(view.isLooping());
        assertEquals(0.25f, view.getVolume(), 1e-6f);
    }

    @Test
    public void detectsWithoutAView() throws IOException {
        Context context = ApplicationProvider.getApplicationContext();
        MediaDetector.Detection picture = MediaDetector.detect(context,
                ImageLocation.of(file(jpeg(64, 48, null), ".jpg")));
        assertEquals(MediaView.PICTURE, picture.type);
        assertFalse(picture.hdr);
        MediaDetector.Detection sound = MediaDetector.detect(context,
                ImageLocation.of(file(MediaTestFiles.mp3WithCover(new byte[] {1, 2}),
                        ".mp3")));
        assertEquals(MediaView.AUDIO, sound.type);
        assertArrayEquals(new byte[] {1, 2}, sound.coverArt);
        try {
            MediaDetector.detect(context, ImageLocation.of(new File("/nowhere.mp4")));
            throw new AssertionError("Nothing to read is no media");
        } catch (IOException expected) {
            // As documented.
        }
    }

    @Test
    public void picksTheViewerFromCoverageAndShape() {
        assertEquals(MediaView.PICTURE, MediaDetector.pictureType(null, null, 0));
        assertEquals(MediaView.PANORAMA, MediaDetector.pictureType(null, new int[] {500, 100}, 0));
        // A tall picture turned on its side is wide.
        assertEquals(MediaView.PANORAMA, MediaDetector.pictureType(null, new int[] {100, 500},
                90));
        assertEquals(MediaView.PICTURE, MediaDetector.pictureType(null, new int[] {100, 500}, 0));
        assertArrayEquals(new float[] {0, 0, 0.5f, 1}, MediaDetector.eyeOf(
                MediaTags.SphericalVideo.STEREO_LEFT_RIGHT), 0f);
        assertArrayEquals(new float[] {0, 0, 1, 1}, MediaDetector.eyeOf(
                MediaTags.SphericalVideo.STEREO_MONO), 0f);
    }

    /** An animated picture plays as soon as it shows, and a tap pauses and plays it. */
    @Test
    public void anAnimationPlaysAndATapPausesIt() throws IOException {
        show(file(ApngDecoderTest.everyOperation(), ".png"));
        ShadowLooper.idleMainLooper();
        assertEquals(MediaView.ANIMATION, mView.getMediaType());
        assertEquals(MediaView.ANIMATION, mRecorder.loaded);
        assertTrue(mView.getContentView() instanceof AnimationView);
        assertTrue(mView.isPlaying());
        assertFalse("already playing", mView.play());

        assertTrue(mView.performClick());
        assertFalse(mView.isPlaying());
        assertFalse("already paused", mView.pause());
        assertTrue(mView.performClick());
        assertTrue(mView.isPlaying());
        Bitmap bitmap = Bitmap.createBitmap(400, 300, Bitmap.Config.ARGB_8888);
        mView.draw(new Canvas(bitmap));

        // Shown as a still, an animation is just its first frame.
        mView.setMediaType(MediaView.PICTURE);
        assertTrue(mView.getContentView() instanceof LargeImageView);
    }

    /** An animation taken off the screen pauses, and plays on when it is put back. */
    @Test
    public void anAnimationPlaysOnWhenItsViewIsPutBack() throws IOException {
        show(file(ApngDecoderTest.everyOperation(), ".png"));
        ShadowLooper.idleMainLooper();
        assertTrue(mView.isPlaying());
        ViewGroup parent = (ViewGroup) mView.getParent();
        parent.removeView(mView);
        assertFalse(mView.isPlaying());
        parent.addView(mView);
        assertTrue(mView.isPlaying());
        assertTrue(mView.getContentView() instanceof AnimationView);
    }

    /** A picture asked to animate that does not, shows still. */
    @Test
    public void aStillShownAsAnAnimationStaysStill() throws IOException {
        mView.setMediaType(MediaView.ANIMATION);
        show(file(jpeg(64, 48, null), ".jpg"));
        ShadowLooper.idleMainLooper();
        assertTrue(mView.getContentView() instanceof AnimationView);
        assertEquals(MediaView.ANIMATION, mRecorder.loaded);
        assertFalse(mView.isPlaying());
        assertFalse(mView.play());
        Bitmap bitmap = Bitmap.createBitmap(400, 300, Bitmap.Config.ARGB_8888);
        mView.draw(new Canvas(bitmap));
    }

    /** What cannot be decoded at all fails, as anything else would. */
    @Test
    public void anAnimationThatCannotBeReadFails() {
        mView.setMediaType(MediaView.ANIMATION);
        show(new File("/nowhere.gif"));
        ShadowLooper.idleMainLooper();
        assertTrue(mRecorder.failed);
    }

    @Test
    @Config(sdk = 27)
    public void beforeAndroid9OnlyGifAndPngAnimate() {
        assertTrue(MediaDetector.animatesHere(MediaTags.FORMAT_PNG));
        assertTrue(MediaDetector.animatesHere(MediaTags.FORMAT_GIF));
        assertFalse(MediaDetector.animatesHere(MediaTags.FORMAT_WEBP));
        assertFalse(MediaDetector.animatesHere(MediaTags.FORMAT_HEIF));
    }

    @Test
    public void fromAndroid9WebpAnimatesButAvifWaitsFor12() {
        assertTrue(MediaDetector.animatesHere(MediaTags.FORMAT_WEBP));
        assertFalse(MediaDetector.animatesHere(MediaTags.FORMAT_AVIF));
    }

    @Test
    @Config(sdk = 31)
    public void fromAndroid12AvifAnimates() {
        assertTrue(MediaDetector.animatesHere(MediaTags.FORMAT_AVIF));
    }

    /** A QuickTime movie Android would not open plays from a copy that it will. */
    @Test
    public void aQuickTimeMovieWithoutAFileTypePlaysFromACopy() throws IOException {
        Context context = ApplicationProvider.getApplicationContext();
        // A movie whose file type box gives way to the wide box an old QuickTime movie opens with.
        byte[] mp4 = MediaTestFiles.movie();
        int ftyp = ((mp4[0] & 0xFF) << 24) | ((mp4[1] & 0xFF) << 16) | ((mp4[2] & 0xFF) << 8)
                | (mp4[3] & 0xFF);
        byte[] rest = new byte[mp4.length - ftyp];
        System.arraycopy(mp4, ftyp, rest, 0, rest.length);
        File movie = file(MediaTestFiles.concat(new byte[] {0, 0, 0, 8, 'w', 'i', 'd', 'e'},
                rest), ".mov");
        MediaDetector.Detection detection = MediaDetector.detect(context,
                ImageLocation.of(movie));
        assertEquals(MediaView.VIDEO, detection.type);
        assertNotNull(detection.playable);
        assertTrue(detection.playable.file().getName().endsWith(".mov"));
        assertNull(MediaDetector.detect(context, ImageLocation.of(
                file(MediaTestFiles.movie(), ".mp4"))).playable);
    }

    /** A tap in the middle of the view, waited on until it can't be a double tap. */
    private void tap() {
        long now = SystemClock.uptimeMillis();
        mView.dispatchTouchEvent(MotionEvent.obtain(now, now, MotionEvent.ACTION_DOWN, 200, 150,
                0));
        mView.dispatchTouchEvent(MotionEvent.obtain(now, now + 50, MotionEvent.ACTION_UP, 200,
                150, 0));
        ShadowLooper.idleMainLooper(ViewConfiguration.getDoubleTapTimeout() + 100,
                TimeUnit.MILLISECONDS);
    }

    /** A finger held on the middle of the view past a long press, then lifted. */
    private void hold() {
        long down = SystemClock.uptimeMillis();
        mView.dispatchTouchEvent(MotionEvent.obtain(down, down, MotionEvent.ACTION_DOWN, 200, 150,
                0));
        ShadowLooper.idleMainLooper(ViewConfiguration.getLongPressTimeout() + 100,
                TimeUnit.MILLISECONDS);
        mView.dispatchTouchEvent(MotionEvent.obtain(down, SystemClock.uptimeMillis(),
                MotionEvent.ACTION_UP, 200, 150, 0));
        ShadowLooper.idleMainLooper();
    }

    /**
     * A tap plays or pauses once, and reaches a click listener once, whether or not the app
     * listens for clicks and holds. A view with a listener answers taps itself, so answering them
     * there as well played and paused at once.
     */
    @Test
    public void aTapPlaysOnceWhenTheAppListensForClicks() throws IOException {
        int[] clicks = {0};
        // Whether it plays once each click has been answered, read straight after.
        boolean[] playing = {false};
        mView.setOnClickListener(view -> {
            clicks[0]++;
            view.post(() -> playing[0] = mView.isPlaying());
        });
        mView.setOnLongClickListener(view -> true);
        show(file(MediaTestFiles.mp3WithCover(null), ".mp3"));
        assertEquals(MediaView.AUDIO, mRecorder.loaded);

        tap();
        assertEquals(1, clicks[0]);
        assertTrue(playing[0]);
        // Robolectric's player finishes at once, so only the count says each tap is answered once.
        tap();
        assertEquals(2, clicks[0]);
    }

    /**
     * A hold reaches a long-click listener once, over a picture, a video or sound alike, as an
     * app's long press to share or delete needs; and it plays nothing.
     */
    @Test
    public void aHoldReachesTheLongClickListenerOnce() throws Exception {
        int[] holds = {0};
        mView.setOnLongClickListener(view -> {
            holds[0]++;
            return true;
        });
        show(file(jpeg(800, 600, null), ".jpg"));
        waitForThePicture();
        hold();
        assertEquals(1, holds[0]);

        show(file(MediaTestFiles.movie(), ".mp4"));
        assertEquals(MediaView.VIDEO, mView.getMediaType());
        hold();
        assertEquals(2, holds[0]);
        assertFalse(mView.isPlaying());

        show(file(MediaTestFiles.mp3WithCover(null), ".mp3"));
        hold();
        assertEquals(3, holds[0]);
        assertFalse(mView.isPlaying());
    }

    private static int exactly(int size) {
        return View.MeasureSpec.makeMeasureSpec(size, View.MeasureSpec.EXACTLY);
    }

    private static int atMost(int size) {
        return View.MeasureSpec.makeMeasureSpec(size, View.MeasureSpec.AT_MOST);
    }

    /** What a list gives an item's height to wrap. */
    private static final int UNSPECIFIED =
            View.MeasureSpec.makeMeasureSpec(0, View.MeasureSpec.UNSPECIFIED);

    /** What the view measures to for two measure specs, as {width, height}. */
    private int[] measured(int widthMeasureSpec, int heightMeasureSpec) {
        mView.measure(widthMeasureSpec, heightMeasureSpec);
        return new int[] {mView.getMeasuredWidth(), mView.getMeasuredHeight()};
    }

    /**
     * A picture measures to its shape wherever a side is left to wrap, as an ImageView that
     * adjusts its bounds does: in a list, whose rows wrap their height, it is as tall as its
     * width makes it, and held to at most a length on both sides, it is the largest that fits.
     */
    @Test
    public void aPictureMeasuresToItsShape() throws IOException {
        show(file(jpeg(800, 600, null), ".jpg"));
        assertEquals(MediaView.PICTURE, mView.getMediaType());
        assertArrayEquals(new int[] {400, 300}, measured(atMost(400), UNSPECIFIED));
        assertArrayEquals(new int[] {300, 225}, measured(atMost(300), atMost(300)));
        assertArrayEquals(new int[] {200, 150}, measured(exactly(200), UNSPECIFIED));
        assertArrayEquals(new int[] {200, 150}, measured(exactly(200), atMost(1000)));
        assertArrayEquals(new int[] {200, 150}, measured(atMost(1000), exactly(150)));
        assertArrayEquals(new int[] {200, 150}, measured(UNSPECIFIED, exactly(150)));
        assertArrayEquals(new int[] {800, 600}, measured(UNSPECIFIED, UNSPECIFIED));
        assertArrayEquals(new int[] {800, 600}, measured(atMost(1000), atMost(1000)));
        // Both sides exact is what it is told, whatever the picture's shape.
        assertArrayEquals(new int[] {123, 45}, measured(exactly(123), exactly(45)));
        // A fixed side larger than the picture stretches it, as ImageView does.
        assertArrayEquals(new int[] {1000, 750}, measured(exactly(1000), UNSPECIFIED));

        // Padding is left out of the shape.
        mView.setPadding(10, 20, 10, 20);
        assertArrayEquals(new int[] {320, 265}, measured(atMost(320), UNSPECIFIED));
        mView.setPadding(0, 0, 0, 0);

        // Where only room bounds it, a small picture keeps its own size.
        show(file(jpeg(64, 48, null), ".jpg"));
        assertArrayEquals(new int[] {64, 48}, measured(atMost(300), atMost(300)));
        assertArrayEquals(new int[] {64, 48}, measured(atMost(300), UNSPECIFIED));
    }

    /** A picture turned by its EXIF orientation measures the right way up. */
    @Test
    public void aTurnedPictureMeasuresUpright() throws IOException {
        File turned = file(jpeg(800, 600, null), ".jpg");
        ExifInterface exif = new ExifInterface(turned.getAbsolutePath());
        exif.setAttribute(ExifInterface.TAG_ORIENTATION,
                String.valueOf(ExifInterface.ORIENTATION_ROTATE_90));
        exif.saveAttributes();
        show(turned);
        assertArrayEquals(new int[] {225, 300}, measured(atMost(300), atMost(300)));
        assertArrayEquals(new int[] {300, 400}, measured(atMost(300), UNSPECIFIED));
    }

    /**
     * Every kind of media with a shape of its own measures to it: an animation, a panorama, a
     * video the right way up, and the cover of a recording.
     */
    @Test
    public void everyKindWithAShapeMeasuresToIt() throws IOException {
        show(file(GifTestFiles.gif(80, 40, GifTestFiles.greys(),
                GifTestFiles.fill(0, 0, 80, 40, 1), GifTestFiles.fill(0, 0, 80, 40, 2)),
                ".gif"));
        assertEquals(MediaView.ANIMATION, mView.getMediaType());
        assertArrayEquals(new int[] {200, 100}, measured(exactly(200), UNSPECIFIED));
        assertArrayEquals(new int[] {80, 40}, measured(atMost(300), atMost(300)));

        show(file(jpeg(300, 100, null), ".jpg"));
        assertEquals(MediaView.PANORAMA, mView.getMediaType());
        assertArrayEquals(new int[] {150, 50}, measured(atMost(150), UNSPECIFIED));

        ShadowMediaMetadataRetriever.addMetadata(DataSource.toDataSource(SOURCE),
                MediaMetadataRetriever.METADATA_KEY_VIDEO_WIDTH, "160");
        ShadowMediaMetadataRetriever.addMetadata(DataSource.toDataSource(SOURCE),
                MediaMetadataRetriever.METADATA_KEY_VIDEO_HEIGHT, "120");
        ShadowMediaMetadataRetriever.addMetadata(DataSource.toDataSource(SOURCE),
                MediaMetadataRetriever.METADATA_KEY_VIDEO_ROTATION, "90");
        try {
            show(file(MediaTestFiles.movie(), ".mp4"));
            assertEquals(MediaView.VIDEO, mView.getMediaType());
            assertArrayEquals(new int[] {300, 400}, measured(exactly(300), UNSPECIFIED));
            assertArrayEquals(new int[] {120, 160}, measured(atMost(300), atMost(300)));
            assertArrayEquals(new int[] {75, 100}, measured(atMost(300), atMost(100)));
        } finally {
            ShadowMediaMetadataRetriever.reset();
        }

        show(file(MediaTestFiles.mp3WithCover(jpeg(600, 400, null)), ".mp3"));
        assertEquals(MediaView.AUDIO, mView.getMediaType());
        assertArrayEquals(new int[] {300, 200}, measured(atMost(300), atMost(300)));
        assertArrayEquals(new int[] {400, 267}, measured(atMost(400), UNSPECIFIED));
    }

    /**
     * What has no shape of its own measures as a frame does, its minimum size included: sound
     * with no cover, a photo sphere, a file that cannot be read, and nothing at all.
     */
    @Test
    public void whatHasNoShapeMeasuresAsAFrame() throws IOException {
        mView.setMinimumWidth(120);
        mView.setMinimumHeight(90);
        show(file(MediaTestFiles.mp3WithCover(null), ".mp3"));
        assertEquals(MediaView.AUDIO, mView.getMediaType());
        assertArrayEquals(new int[] {120, 90}, measured(atMost(400), UNSPECIFIED));
        assertArrayEquals(new int[] {400, 300}, measured(exactly(400), exactly(300)));

        show(file(jpeg(200, 100, gpano("GPano:ProjectionType=\"equirectangular\" "
                + "GPano:FullPanoWidthPixels=\"200\" GPano:FullPanoHeightPixels=\"100\"")),
                ".jpg"));
        assertEquals(MediaView.PHOTOSPHERE, mView.getMediaType());
        assertArrayEquals(new int[] {400, 300}, measured(exactly(400), exactly(300)));
        assertEquals(90, measured(atMost(400), UNSPECIFIED)[1]);

        show(new File("/nowhere/to/be/found.jpg"));
        assertTrue(mView.hasFailed());
        assertArrayEquals(new int[] {120, 90}, measured(atMost(400), UNSPECIFIED));

        show(null);
        assertArrayEquals(new int[] {120, 90}, measured(atMost(400), UNSPECIFIED));
    }

    /**
     * What fails after its shape was worked out measures as a frame, as what fails before does,
     * and asks to be laid out again: the error placeholder takes the minimum size, not the
     * shape of a file that cannot show.
     */
    @Test
    public void whatFailsAfterItsShapeIsKnownMeasuresAsAFrame() throws IOException {
        ShadowMediaPlayer[] created = new ShadowMediaPlayer[1];
        ShadowMediaPlayer.setCreateListener((player, shadow) -> created[0] = shadow);
        mView.setMinimumWidth(120);
        mView.setMinimumHeight(90);
        show(file(MediaTestFiles.mp3WithCover(jpeg(600, 400, null)), ".mp3"));
        ShadowLooper.idleMainLooper();
        assertEquals(MediaView.AUDIO, mView.getMediaType());
        assertArrayEquals(new int[] {300, 200}, measured(atMost(300), atMost(300)));
        assertTrue(mView.performClick());

        mView.layout(0, 0, 300, 200);
        assertFalse(mView.isLayoutRequested());
        created[0].invokeErrorListener(1, Integer.MIN_VALUE);
        assertTrue(mView.hasFailed());
        assertTrue(mView.isLayoutRequested());
        assertArrayEquals(new int[] {120, 90}, measured(atMost(300), atMost(300)));
        assertArrayEquals(new int[] {120, 90}, measured(atMost(400), UNSPECIFIED));

        // A new file measures to its own shape again.
        show(file(jpeg(800, 600, null), ".jpg"));
        assertFalse(mView.hasFailed());
        assertArrayEquals(new int[] {300, 225}, measured(atMost(300), atMost(300)));
    }

    /**
     * A view a list hands a new file measures to the new one, and asks to be laid out again
     * each time: not at the old file's shape while the new one is worked out, and at the new
     * one's once it is.
     */
    @Test
    public void aRecycledViewMeasuresToEachNewFile() throws IOException {
        // A row that wraps its media, as a chat's does, 200 pixels wide.
        ((ViewGroup) mView.getParent()).removeView(mView);
        FrameLayout row = new FrameLayout(mActivity);
        row.addView(mView, new FrameLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT));
        FrameLayout list = new FrameLayout(mActivity);
        list.addView(row, new FrameLayout.LayoutParams(200, ViewGroup.LayoutParams.WRAP_CONTENT));
        mActivity.setContentView(list);
        File landscape = file(jpeg(800, 600, null), ".jpg");
        File portrait = file(jpeg(600, 800, null), ".jpg");

        show(landscape);
        ShadowLooper.idleMainLooper(100, TimeUnit.MILLISECONDS);
        assertEquals(200, mView.getWidth());
        assertEquals(150, mView.getHeight());

        // Not at the old file's shape while the new one is worked out.
        mView.setFile(portrait);
        assertTrue(mView.isLayoutRequested());
        assertArrayEquals(new int[] {0, 0}, measured(atMost(200), UNSPECIFIED));
        ShadowLooper.idleMainLooper(100, TimeUnit.MILLISECONDS);
        assertEquals(200, mView.getWidth());
        assertEquals(267, mView.getHeight());

        show(landscape);
        ShadowLooper.idleMainLooper(100, TimeUnit.MILLISECONDS);
        assertEquals(150, mView.getHeight());
        show(null);
        ShadowLooper.idleMainLooper(100, TimeUnit.MILLISECONDS);
        assertEquals(0, mView.getHeight());
    }

    /** Draws without anything to show, which draws nothing. */
    @Test
    public void drawsNothingWhenEmpty() {
        Bitmap bitmap = Bitmap.createBitmap(400, 300, Bitmap.Config.ARGB_8888);
        mView.draw(new Canvas(bitmap));
        assertEquals(0, bitmap.getPixel(200, 299));
        assertEquals(View.VISIBLE, mView.getVisibility());
    }
}
