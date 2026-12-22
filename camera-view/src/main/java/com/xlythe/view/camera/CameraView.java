package com.xlythe.view.camera;

import android.Manifest;
import android.animation.Animator;
import android.animation.AnimatorListenerAdapter;
import android.animation.ValueAnimator;
import android.annotation.SuppressLint;
import android.app.PendingIntent;
import android.content.ActivityNotFoundException;
import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.content.res.TypedArray;
import android.graphics.Matrix;
import android.graphics.Point;
import android.graphics.Rect;
import android.graphics.RectF;
import android.graphics.SurfaceTexture;
import android.hardware.display.DisplayManager;
import android.location.Location;
import android.media.AudioDeviceInfo;
import android.media.AudioManager;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.os.Parcelable;
import android.os.SystemClock;
import android.util.AttributeSet;
import android.util.Log;
import android.util.Size;
import android.view.Display;
import android.view.KeyEvent;
import android.view.Menu;
import android.view.MenuItem;
import android.view.MotionEvent;
import android.view.ScaleGestureDetector;
import android.view.Surface;
import android.view.TextureView;
import android.view.View;
import android.view.ViewConfiguration;
import android.view.ViewGroup;
import android.view.WindowManager;
import android.view.animation.AccelerateDecelerateInterpolator;
import android.widget.FrameLayout;
import android.widget.ImageView;

import androidx.annotation.AnyThread;
import androidx.annotation.ColorInt;
import androidx.annotation.FloatRange;
import androidx.annotation.IntDef;
import androidx.annotation.IntRange;
import androidx.annotation.MainThread;
import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import androidx.annotation.RawRes;
import androidx.annotation.RequiresApi;
import androidx.annotation.RequiresPermission;
import androidx.annotation.RestrictTo;
import androidx.annotation.StyleRes;
import androidx.annotation.UiThread;
import androidx.annotation.VisibleForTesting;
import androidx.annotation.WorkerThread;
import androidx.core.content.ContextCompat;
import androidx.core.util.Consumer;
import androidx.core.util.ObjectsCompat;

import com.xlythe.view.camera.ar.ArFrameData;
import com.xlythe.view.camera.ar.ArSupport;
import com.xlythe.view.camera.gl.BackgroundReplacer;
import com.xlythe.view.camera.gl.CameraTextureProvider;
import com.xlythe.view.camera.gl.ColorLut;
import com.xlythe.view.camera.gl.FaceMask;
import com.xlythe.view.camera.gl.FrameRenderer;
import com.xlythe.view.camera.gl.LogCurve;
import com.xlythe.view.camera.gl.RecordingInset;
import com.xlythe.view.camera.gl.SegmentationMask;
import com.xlythe.view.camera.legacy.LegacyCameraModule;
import com.xlythe.view.camera.pano.PanoramaFrame;
import com.xlythe.view.camera.pano.PanoramaGuideView;
import com.xlythe.view.camera.pano.PanoramaSession;
import com.xlythe.view.camera.text.RecognizedText;
import com.xlythe.view.camera.text.SystemTextActions;
import com.xlythe.view.camera.text.TextRecognizer;
import com.xlythe.view.camera.ui.Motion;
import com.xlythe.view.camera.v2.ArCameraModule;
import com.xlythe.view.camera.v2.Camera2Module;
import com.xlythe.view.camera.viewer.MediaListener;
import com.xlythe.view.camera.viewer.MediaView;

import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.lang.annotation.Retention;
import java.lang.annotation.RetentionPolicy;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Date;
import java.util.EnumSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * A {@link View} that displays a preview of the camera with methods {@link #takePicture()},
 * {@link #startRecording()} and {@link #stopRecording()}.
 *
 * Because the Camera is a limited resource and consumes a high amount of power, CameraView must be
 * opened/closed. It's recommended to call {@link #open()} in
 * {@link android.app.Activity#onStart()} and {@link #close()} in
 * {@link android.app.Activity#onStop()}.
 *
 * <p>CameraView is used from the main thread, like any View. A call that changes it from another
 * thread is posted to the main thread, and a getter read from another thread may be stale. Listeners are called on the main thread, apart from the frame analyzer and the
 * renderers, which say which thread they run on, and the barcode listener, which can be called
 * on the thread reading frames.</p>
 */
public class CameraView extends FrameLayout {
    static final String TAG = CameraView.class.getSimpleName();
    static final boolean DEBUG = false;

    /** What {@link #detectionScript()} says where the app has no text recognition model. */
    private static final int NO_SCRIPT = -1;

    /**
     * Which implementation of the camera a {@link CameraView} drives.
     *
     * <p>Camera2 is the default because it is what this library has been shipping and validating
     * on devices. CameraX owns more behaviour - it carries a database of per-device quirks, and it
     * is the only backend that can reach a manufacturer's own Extensions - but it is opt-in until
     * it has had the same validation here.</p>
     *
     * @see #setDefaultBackend
     */
    public enum Backend {
        /** The newest implementation the device supports. */
        AUTO(0),
        /** {@code android.hardware.camera2}, the default. */
        CAMERA2(1),
        /**
         * {@code androidx.camera}.
         *
         * <p>Needs the androidx.camera dependencies on the classpath. An app that excluded them
         * falls back to {@link #CAMERA2}.</p>
         */
        CAMERA_X(2),
        /** {@code android.hardware.Camera}, for devices that predate camera2. */
        LEGACY(3);

        final int id;

        Backend(int id) {
            this.id = id;
        }

        static Backend fromId(int id) {
            for (Backend backend : values()) {
                if (backend.id == id) {
                    return backend;
                }
            }
            return AUTO;
        }
    }

    /** The backend a CameraView uses when its layout does not name one. */
    private static volatile Backend sDefaultBackend = Backend.AUTO;

    /** Whether a static method has warned of a call from another thread. One warning is enough. */
    private static final AtomicBoolean sWarnedOffMainThread = new AtomicBoolean();

    /**
     * Chooses the backend for every CameraView created from now on.
     *
     * <p>Set this before the view is inflated - in {@code Application.onCreate}, say - because a
     * view picks its backend once, when it is created. A single view can be told directly with
     * {@code app:backend} in its layout.</p>
     */
    @MainThread
    public static void setDefaultBackend(@NonNull Backend backend) {
        if (!isMainThread()) {
            postToMainThread(sWarnedOffMainThread, "setDefaultBackend",
                    () -> setDefaultBackend(backend));
            return;
        }
        sDefaultBackend = backend;
    }

    @MainThread
    @NonNull
    public static Backend getDefaultBackend() {
        return sDefaultBackend;
    }

    // When enabled, CameraV2 will be used. It's currently stable.
    static final boolean USE_CAMERA_V2 = true;

    public static final int INDEFINITE_VIDEO_DURATION = -1;
    public static final int INDEFINITE_VIDEO_SIZE = -1;
    /** Records at the camera's own frame rate. See {@link #setVideoFrameRate}. */
    public static final int VIDEO_FRAME_RATE_AUTO = 0;
    /** Records at the encoder's own bit rate for the size. See {@link #setVideoBitRate}. */
    public static final int VIDEO_BIT_RATE_AUTO = 0;

    /** The focus distance that leaves focus to autofocus. See {@link #setFocusDistance}. */
    public static final float FOCUS_DISTANCE_AUTO = -1f;
    /**
     * The colour temperature that leaves white balance to the preset from
     * {@link #setWhiteBalance}. See {@link #setColorTemperature}.
     */
    public static final int COLOR_TEMPERATURE_AUTO = 0;
    /** Leaves the ISO to the camera. See {@link #setIso}. */
    public static final int ISO_AUTO = 0;
    /** Leaves the exposure time to the camera. See {@link #setExposureTime}. */
    public static final long EXPOSURE_TIME_AUTO = 0;

    /**
     * An effect on the voice the camera's microphone records and streams, or a video export
     * gives a recording: one of the {@code VOICE_} constants. See {@link #setVoice}.
     */
    @Retention(RetentionPolicy.SOURCE)
    @IntDef({VOICE_NONE, VOICE_ROBOT, VOICE_ECHO, VOICE_PHONE})
    public @interface Voice {}

    /** The voice as the microphone hears it. The default. */
    public static final int VOICE_NONE = 0;
    /** A metallic robot, the voice ring modulated by a low hum. */
    public static final int VOICE_ROBOT = 1;
    /** The voice coming back a quarter of a second later, fainter each time. */
    public static final int VOICE_ECHO = 2;
    /** The narrow band of a phone call, without the voice's lows and highs. */
    public static final int VOICE_PHONE = 3;

    /** The lowest {@link #setPitch pitch}: an octave down. */
    public static final float MIN_PITCH = 0.5f;
    /** The highest {@link #setPitch pitch}: an octave up. */
    public static final float MAX_PITCH = 2f;

    /**
     * Which way the microphone listens for recordings and streams: one of the
     * {@code MICROPHONE_DIRECTION_} constants. See {@link #setMicrophoneDirection}.
     */
    @Retention(RetentionPolicy.SOURCE)
    @IntDef({MICROPHONE_DIRECTION_CAMERA, MICROPHONE_DIRECTION_TOWARDS_USER,
            MICROPHONE_DIRECTION_AWAY_FROM_USER})
    public @interface MicrophoneDirection {}

    /**
     * The microphone listens the way the camera faces, as the camera's own recordings do. The
     * default.
     */
    public static final int MICROPHONE_DIRECTION_CAMERA = 0;
    /** The microphone listens towards the user, on the screen's side, whichever lens records. */
    public static final int MICROPHONE_DIRECTION_TOWARDS_USER = 1;
    /** The microphone listens away from the user, on the back's side, whichever lens records. */
    public static final int MICROPHONE_DIRECTION_AWAY_FROM_USER = 2;

    public static final String ACTION_CAMERA_STATE_CHANGED = "com.xlythe.view.camera.CAMERA_STATE_CHANGED";

    /**
     * How still layout has to be before the camera is reconfigured for the size it reached.
     *
     * <p>Long enough to cover a rotation, a split-screen drag, a foldable opening or a Compose
     * layout taking several passes to settle - each of which arrives as a run of layout passes at
     * different sizes - and short enough that it is over before a user has finished looking at
     * the new shape of the window.</p>
     */
    private static final long LAYOUT_SETTLE_DELAY_MILLIS = 150;

    /**
     * How long a focus request is given before it is reported as having not converged.
     *
     * <p>A camera is not obliged to answer. It can be closed, or switched to another lens, with a
     * request outstanding, and an app drawing a reticle has no other way to learn that the answer
     * is never coming.</p>
     */
    private static final long FOCUS_TIMEOUT_MILLIS = 3000;

    /**
     * The widest frame a sweep asks for: as much detail as a panorama keeps, and small enough to
     * convert and paint several times a second. Two ints rather than a Size, since this class
     * loads below API 21, where Size does not exist.
     */
    private static final int PANORAMA_FRAME_WIDTH = 1024;

    /**
     * The tallest frame a sweep asks for. A cap this shape, 4:3, picks a frame the shape of the
     * sensor wherever the camera offers one, where a wider cap can pick a 16:9 frame instead, which
     * is the sensor cropped and sees less across a phone held upright.
     */
    private static final int PANORAMA_FRAME_HEIGHT = 768;

    /**
     * How long an animated {@link #setZoomRatio(float, boolean)} takes. About what a phone's own
     * camera app takes on a tap of a zoom button: long enough to see the lenses change, short
     * enough that nobody waits for it.
     */
    private static final long ZOOM_ANIMATION_MILLIS = 300;

    /**
     * How often a recording inset reads the other preview, in milliseconds: 15 times a second,
     * since each read holds the main thread.
     */
    private static final long RECORDING_INSET_READ_MILLIS = 67;

    /**
     * How long framing analysis waits as a recording starts: the encoders and the camera's new
     * session are being set up, and a frame looked at then would compete with them.
     */
    private static final long RECORDING_START_HOLD_MILLIS = 1500;

    /**
     * How long a face model waits to load for the one taken off before it to be released: as
     * long as a release waits for its model's last frame, and as long again for the teardown.
     */
    private static final long FACE_MODEL_RELEASE_WAIT_MILLIS = 2 * ReleaseGate.BUSY_WAIT_MILLIS;

    /**
     * The cache directory {@link #takePicture()} and {@link #startRecording()} write to. A capture
     * that arrives from inside it is one of ours to file rather than a file the caller chose,
     * which is also how a pending confirmation is recognised again after state is restored.
     */
    private static final String CAPTURE_DIRECTORY = "com.xlythe.view.camera";

    /**
     * How a capture without a file is named, which is the name the gallery shows. Milliseconds,
     * because two captures inside one second is an ordinary double tap, and dashes, because
     * MediaStore rejects a colon in a display name.
     */
    private static final String CAPTURE_NAME = "yyyy-MM-dd-HH-mm-ss-SSS";

    private static final String EXTRA_SUPER = "super";
    private static final String EXTRA_MODULE = "module";
    private static final String EXTRA_QUALITY = "quality";
    /**
     * Saved-state key for the zoom. A ratio rather than a level, because a level is only a zoom
     * once the camera's range is known, and on restore the camera may not be open yet.
     */
    private static final String EXTRA_ZOOM_RATIO = "zoom_ratio";
    private static final String EXTRA_PINCH_TO_ZOOM_ENABLED = "pinch_to_zoom_enabled";
    /** Saved-state key for the gestures turned on, as a mask of {@link Gesture} ids. */
    private static final String EXTRA_GESTURES = "gestures";
    private static final String EXTRA_FLASH = "flash";
    private static final String EXTRA_LENS_FACING = "lens_facing";
    private static final String EXTRA_MAX_VIDEO_DURATION = "max_video_duration";
    private static final String EXTRA_MAX_VIDEO_SIZE = "max_video_size";
    private static final String EXTRA_CONFIRM_IMAGE = "confirm_image";
    private static final String EXTRA_CONFIRM_VIDEO = "confirm_video";
    private static final String EXTRA_PENDING_IMAGE_FILE_PATH = "pending_image_file_path";
    /** Saved-state key for every file the picture awaiting confirmation wrote. */
    private static final String EXTRA_PENDING_IMAGE_FILE_PATHS = "pending_image_file_paths";
    private static final String EXTRA_PENDING_VIDEO_FILE_PATH = "pending_video_file_path";
    private static final String EXTRA_MATCH_PREVIEW_ASPECT_RATIO = "match_preview_aspect_ratio";
    /** Saved-state key for the shape pictures and recordings are taken in. */
    private static final String EXTRA_ASPECT_RATIO = "aspect_ratio";
    /** Saved-state key for dynamic range. */
    private static final String EXTRA_DYNAMIC_RANGE = "dynamic_range";
    /** Saved-state key for the photo mode. */
    private static final String EXTRA_PHOTO_MODE = "photo_mode";
    /**
     * Saved-state key for whether the photo mode was asked for as a deprecated extension, which
     * runs only through the camera's own processing.
     */
    private static final String EXTRA_PHOTO_MODE_OWN_ONLY = "photo_mode_own_only";
    /** Saved-state key for stabilization. */
    private static final String EXTRA_STABILIZATION = "stabilization";
    /** Saved-state key for the time-lapse speed. */
    private static final String EXTRA_TIME_LAPSE_SPEED = "time_lapse_speed";
    /** Saved-state key for the stabilization mode picked, by name, absent where none was. */
    private static final String EXTRA_STABILIZATION_MODE = "stabilization_mode";
    /** Saved-state key for the noise reduction level, by name. */
    private static final String EXTRA_NOISE_REDUCTION = "noise_reduction";
    /** Saved-state key for the sharpening level, by name. */
    private static final String EXTRA_SHARPENING = "sharpening";
    /** Saved-state key for the lens picked, absent where none was. */
    private static final String EXTRA_LENS = "lens";
    /** Saved-state key for exposure compensation. */
    private static final String EXTRA_EXPOSURE_COMPENSATION = "exposure_compensation";
    /** Saved-state key for the white balance preset. */
    private static final String EXTRA_WHITE_BALANCE = "white_balance";
    /** Saved-state key for the colour temperature. */
    private static final String EXTRA_COLOR_TEMPERATURE = "color_temperature";
    /** Saved-state key for the colour tint. */
    private static final String EXTRA_COLOR_TINT = "color_tint";
    /** Saved-state key for the app's ISO. */
    private static final String EXTRA_ISO = "iso";
    /** Saved-state key for the app's exposure time, in nanoseconds. */
    private static final String EXTRA_EXPOSURE_TIME = "exposure_time";
    /** Saved-state key for how exposure is metered. */
    private static final String EXTRA_METERING = "metering";
    /** Saved-state key for torch state. */
    private static final String EXTRA_TORCH = "torch";
    /** Saved-state key for low-light boost state. */
    private static final String EXTRA_LOW_LIGHT_BOOST = "low_light_boost";
    /** Saved-state key for whether pictures are motion photos. */
    private static final String EXTRA_MOTION_PHOTO = "motion_photo";
    /** Saved-state key for the slow-motion frame rate. */
    private static final String EXTRA_SLOW_MOTION_FRAME_RATE = "slow_motion_frame_rate";
    /** Saved-state key for the video frame rate. */
    private static final String EXTRA_VIDEO_FRAME_RATE = "video_frame_rate";
    /** Saved-state key for the video codec, by name. */
    private static final String EXTRA_VIDEO_CODEC = "video_codec";
    /** Saved-state key for the video bit rate. */
    private static final String EXTRA_VIDEO_BIT_RATE = "video_bit_rate";
    /** Saved-state key for whether recordings carry a timecode. */
    private static final String EXTRA_TIMECODE = "timecode";
    /** Saved-state key for whether the camera's sounds play. */
    private static final String EXTRA_SHUTTER_SOUND = "shutter_sound";
    /** Saved-state key for the app's own shutter sound. */
    private static final String EXTRA_SHUTTER_SOUND_RES = "shutter_sound_res";
    /** Saved-state key for how long a capture counts down before it is taken. */
    private static final String EXTRA_CAPTURE_DELAY = "capture_delay";

    /** Above this many seconds left, the count shows only every {@value #COUNT_STEP_SECONDS}. */
    private static final int COUNT_EVERY_SECOND_BELOW = 10;

    /** How many seconds apart the count shows while more than ten are left. */
    private static final int COUNT_STEP_SECONDS = 5;

    /**
     * How loud a recording awaiting confirmation plays: quietly, since it starts on its own and
     * the phone is often still held up to the scene.
     */
    private static final float CONFIRMATION_VOLUME = 0.3f;
    /**
     * Stands for a colour the layout did not set: fully transparent with the low bit set, which
     * no layout means, since nothing would see it.
     */
    @ColorInt
    private static final int UNSET_COLOR = 0x00000001;
    /** Saved-state key for whether the grid shows. */
    private static final String EXTRA_GRID = "grid";
    /** Saved-state key for whether the level shows. */
    private static final String EXTRA_LEVEL = "level";
    /** Saved-state key for the gain recordings are made at, in dB. */
    private static final String EXTRA_AUDIO_GAIN = "audio_gain";
    /** Saved-state key for whether recordings are silenced. */
    private static final String EXTRA_AUDIO_MUTED = "audio_muted";
    /** Saved-state key for whether wind's rumble is cut. */
    private static final String EXTRA_WIND_NOISE_REDUCTION = "wind_noise_reduction";
    /**
     * Saved-state key for the chosen sound input's id, which finds it again while it stays
     * connected, as it does across a rotation.
     */
    private static final String EXTRA_AUDIO_INPUT = "audio_input";
    /** Saved-state key for whether zebra stripes show. */
    private static final String EXTRA_ZEBRA = "zebra";
    /** Saved-state key for whether false colour shows. */
    private static final String EXTRA_FALSE_COLOR = "false_color";
    /** Saved-state key for the focus distance. */
    private static final String EXTRA_FOCUS_DISTANCE = "focus_distance";
    /** Saved-state key for whether focus peaking shows. */
    private static final String EXTRA_FOCUS_PEAKING = "focus_peaking";
    /** Saved-state key for the voice recordings are made with. */
    private static final String EXTRA_VOICE = "voice";
    /** Saved-state key for the pitch recordings are made at. */
    private static final String EXTRA_PITCH = "pitch";
    /** Saved-state key for the way the microphone listens. */
    private static final String EXTRA_MICROPHONE_DIRECTION = "microphone_direction";
    /** Saved-state key for whether captures are tagged with where they were taken. */
    private static final String EXTRA_LOCATION_TAGGING = "location_tagging";

    /**
     * The lifecycle state of the camera and its preview surface.
     *
     * <p>Status changes are serialized on the main thread.</p>
     */
    private enum Status {
        CLOSED,
        WAITING_FOR_SURFACE,
        OPENING,
        OPEN,
        CLOSING,
        ERROR
    }

    /**
     * Determines the resolution of CameraView's outputs. All resolutions are best attempts, and
     * will fall to lower qualities if the Android device cannot support them. Resolutions also may
     * change in the future (if, say, Android adds 8k resolution).
     *
     * (*) {@link Quality#MAX} will output video at 4k, and pictures at the largest size the
     *     camera offers apps. Most phone sensors combine neighbouring pixels into one. On a phone
     *     that lets apps read the whole sensor, a MAX picture can use every pixel instead, and
     *     takes longer to capture; many phones keep that to their own camera app. A picture taken
     *     while recording, or as {@link PictureFormat#ULTRA_HDR} or
     *     {@link PictureFormat#RAW_JPEG}, keeps to the combined size.
     * (*) {@link Quality#HIGH} will output at 1080p.
     * (*) {@link Quality#MEDIUM} will output at 720.
     * (*) {@link Quality#LOW} will output at 480.
     */
    public enum Quality {
        MAX(0), HIGH(1), MEDIUM(2), LOW(3);

        private final int id;

        Quality(int id) {
            this.id = id;
        }

        static Quality fromId(int id) {
            for (Quality q : values()) {
                if (q.id == id) return q;
            }
            throw new IllegalArgumentException();
        }
    }

    /** How the camera meters the scene to set its exposure. See {@link #setMetering}. */
    public enum Metering {
        /** The whole frame, as the camera weighs it itself. */
        MATRIX(0),
        /** The whole frame, weighted towards the middle. */
        CENTER_WEIGHTED(1),
        /**
         * A small spot: where the preview was last tapped or focused on, or the middle before
         * that.
         */
        SPOT(2);

        /** Stable saved-state identifier. */
        private final int id;

        Metering(int id) {
            this.id = id;
        }

        static Metering fromId(int id) {
            for (Metering metering : values()) {
                if (metering.id == id) return metering;
            }
            throw new IllegalArgumentException();
        }
    }

    /**
     * The kind of light the camera balances white for. See {@link #setWhiteBalance}.
     */
    public enum WhiteBalance {
        /** The camera judges the light itself. */
        AUTO(0),
        /** Direct sunlight, about 5500 K. */
        DAYLIGHT(1),
        /** An overcast sky, about 6500 K. */
        CLOUDY(2),
        /** Open shade under a clear sky, about 7500 K. */
        SHADE(3),
        /** The light after sunset, which is warm and low. */
        TWILIGHT(4),
        /** Household and studio bulbs, about 2800 K. */
        TUNGSTEN(5),
        /** Cool white fluorescent tubes, about 4000 K. */
        FLUORESCENT(6),
        /** Warm white fluorescent tubes, about 3000 K. */
        WARM_FLUORESCENT(7);

        private final int id;

        WhiteBalance(int id) {
            this.id = id;
        }

        static WhiteBalance fromId(int id) {
            for (WhiteBalance whiteBalance : values()) {
                if (whiteBalance.id == id) return whiteBalance;
            }
            throw new IllegalArgumentException();
        }
    }

    /**
     * Determines the use of the camera's flash when taking pictures.
     */
    public enum Flash {
        AUTO(0), ON(1), OFF(2);

        private final int id;

        Flash(int id) {
            this.id = id;
        }

        static Flash fromId(int id) {
            for (Flash f : values()) {
                if (f.id == id) return f;
            }
            throw new IllegalArgumentException();
        }
    }

    /**
     * Adjusts which camera to use.
     */
    public enum LensFacing {
        BACK(0), FRONT(1),
        /**
         * A camera plugged into the device, such as a USB webcam, on a device whose firmware
         * offers one to apps. {@link #hasCamera} says whether one is plugged in now.
         */
        EXTERNAL(2);

        private final int id;

        LensFacing(int id) {
            this.id = id;
        }

        static LensFacing fromId(int id) {
            for (LensFacing lf : values()) {
                if (lf.id == id) return lf;
            }
            throw new IllegalArgumentException();
        }
    }

    /**
     * A way of taking pictures, such as a night mode. See {@link #setPhotoMode}.
     *
     * <p>Each runs through the phone maker's own processing where the camera has it, and through
     * the library's where it does not.</p>
     */
    @IntDef({PhotoMode.NONE, PhotoMode.BACKGROUND_BLUR, PhotoMode.HDR, PhotoMode.NIGHT,
            PhotoMode.FACE_RETOUCH, PhotoMode.AUTO})
    @Retention(RetentionPolicy.SOURCE)
    public @interface PhotoMode {
        /** The camera's ordinary pictures. */
        int NONE = 0;
        /** Keeps the subject sharp and blurs what is behind them, as a portrait mode does. */
        int BACKGROUND_BLUR = 1;
        /** Combines several frames, so a scene's bright and dark parts both keep detail. */
        int HDR = 2;
        /** Combines several frames of a dark scene into one brighter, less noisy picture. */
        int NIGHT = 3;
        /** Smooths skin and evens out the faces in the picture. */
        int FACE_RETOUCH = 4;
        /** Lets the camera choose among its other modes, scene by scene. */
        int AUTO = 5;
    }

    /** The highest {@link PhotoMode}, for checking that a number is one. */
    private static final int LAST_PHOTO_MODE = PhotoMode.AUTO;

    /**
     * Throws for a number that is not a {@link PhotoMode}.
     *
     * @throws IllegalArgumentException if it is not one
     */
    static void checkPhotoMode(int photoMode) {
        if (photoMode < PhotoMode.NONE || photoMode > LAST_PHOTO_MODE) {
            throw new IllegalArgumentException("Not a photo mode: " + photoMode);
        }
    }

    /**
     * Selects one of the phone maker's own photo modes.
     *
     * @deprecated Use {@link PhotoMode} with {@link #setPhotoMode}. {@link #BOKEH} is
     *     {@link PhotoMode#BACKGROUND_BLUR}, and each other value is the mode of the same name.
     *     An extension runs only through the camera's own processing.
     */
    @Deprecated
    public enum Extension {
        NONE(PhotoMode.NONE), BOKEH(PhotoMode.BACKGROUND_BLUR), HDR(PhotoMode.HDR),
        NIGHT(PhotoMode.NIGHT), FACE_RETOUCH(PhotoMode.FACE_RETOUCH), AUTO(PhotoMode.AUTO);

        /** The photo mode this stands for, which is also its XML identifier. */
        @PhotoMode
        final int photoMode;

        Extension(@PhotoMode int photoMode) {
            this.photoMode = photoMode;
        }

        /** The extension named for a photo mode, or for its XML identifier. */
        static Extension fromPhotoMode(@PhotoMode int photoMode) {
            for (Extension extension : values()) {
                if (extension.photoMode == photoMode) return extension;
            }
            throw new IllegalArgumentException("Not a photo mode: " + photoMode);
        }
    }

    /**
     * The codec a recording's video is encoded with. See {@link #setVideoCodec}.
     *
     * <p>H.264 plays everywhere. HEVC takes about half the space for the same picture and plays
     * on nearly every phone and computer from the last several years. AV1 takes less again, but
     * few phones can encode it, and older players can't play it.</p>
     */
    public enum VideoCodec {
        /** The camera's own choice for the quality, which is usually H.264. The default. */
        AUTO,
        /** H.264 (AVC). */
        H264,
        /** H.265 (HEVC). */
        HEVC,
        /** AV1. */
        AV1
    }

    /** Selects standard or high dynamic range video when supported by the active backend. */
    public enum DynamicRange {
        SDR(0), HDR(1),

        /**
         * A flat log recording for grading, in 10 bits: the camera's HLG encoded with Apple
         * Log's published curve, in BT.2020's primaries, which grading tools read as Apple Log.
         * The preview shows it through the LUT {@link ColorLut#logLut} hands out, so it
         * looks as the graded recording will. Pictures are taken as they would be in SDR.
         */
        LOG(2);

        /** Stable XML and saved-state identifier. */
        private final int id;

        DynamicRange(int id) {
            this.id = id;
        }

        static DynamicRange fromId(int id) {
            for (DynamicRange dynamicRange : values()) {
                if (dynamicRange.id == id) return dynamicRange;
            }
            throw new IllegalArgumentException();
        }
    }

    /**
     * The range of colours a picture is recorded in.
     *
     * <p>sRGB is what every camera has always produced and what every viewer understands. A
     * modern sensor can see more than sRGB can describe, and a modern screen can show more, which
     * is why a manufacturer's own camera app saves wide-gamut stills - the difference is visible
     * in saturated reds and greens, where sRGB clips.</p>
     *
     * <p>Wide gamut is not free: a viewer that ignores the colour profile shows the picture
     * oversaturated, so it is opt-in rather than the default.</p>
     */
    public enum ColorSpace {
        /** What every camera has always produced. */
        SRGB(0),
        /** Wider than sRGB, and what Android and Apple both use for wide-gamut images. */
        DISPLAY_P3(1);

        /** Stable XML and saved-state identifier. */
        private final int id;

        ColorSpace(int id) {
            this.id = id;
        }

        static ColorSpace fromId(int id) {
            for (ColorSpace colorSpace : values()) {
                if (colorSpace.id == id) return colorSpace;
            }
            throw new IllegalArgumentException();
        }
    }

    /**
     * How much processing a camera applies to noise or to edges, for
     * {@link #setNoiseReduction} and {@link #setSharpening}. {@link #AUTO} leaves it to the
     * camera, as before. {@link #OFF} applies none, which is what a pro working on the file later
     * wants. {@link #FAST} applies what keeps the frame rate, and {@link #HIGH_QUALITY} the most
     * the camera does, which can slow the stream.
     */
    public enum ProcessingLevel {
        AUTO,
        OFF,
        FAST,
        HIGH_QUALITY
    }

    /**
     * Which stabilization the camera applies, for {@link #setStabilizationMode}.
     * {@link #STANDARD} steadies recordings, {@link #PREVIEW} steadies the preview and with it
     * everything the camera outputs, so what is seen is what is recorded, and {@link #OPTICAL}
     * moves the lens rather than the image, which narrows nothing.
     */
    public enum StabilizationMode {
        OFF,
        STANDARD,
        PREVIEW,
        OPTICAL
    }

    /**
     * The shape of pictures and recordings, apart from the preview, which keeps filling the view.
     *
     * <p>{@link #AUTO}, the default, leaves it to {@link #setMatchPreviewAspectRatio}, as before.
     * {@link #VIEW} takes the view's shape, as matching the preview's aspect ratio does, whatever
     * that is set to. {@link #RATIO_4_3} and {@link #RATIO_16_9} take the largest size of that
     * shape the quality allows, on every backend.</p>
     *
     * <p>{@link #RATIO_1_1} takes a picture at 4:3 and crops it to its centre square, on every
     * backend, HEIF included. A recording is taken at 4:3: no backend can crop one without
     * drawing every frame.
     * An Ultra HDR picture or a motion photo also keeps 4:3, since a crop would lose its gain map
     * or its clip, and so does the DNG of a RAW picture.</p>
     */
    public enum AspectRatio {
        AUTO,
        VIEW,
        RATIO_4_3,
        RATIO_16_9,
        RATIO_1_1
    }

    /**
     * The file a picture is written as.
     *
     * <p>{@link #ULTRA_HDR} is a JPEG carrying a gain map: an HDR display uses it to brighten the
     * highlights, and anything else shows the JPEG beneath.</p>
     *
     * <p>{@link #RAW} is a DNG of the sensor's own readings, before the camera has processed them.
     * It is several times the size of a JPEG and needs an editor rather than a gallery to open,
     * which is what {@link #RAW_JPEG} is for: the JPEG at the file given to
     * {@link #takePicture(File)}, and the DNG beside it under the same name, so {@code IMG_1.jpg}
     * gets {@code IMG_1.dng}. Either way the capture is reported once, after every file it writes
     * is on disk. {@link #takePicture()} files both in the gallery, under the same name.</p>
     *
     * <p>{@link #HEIF} is about half the size of a JPEG at the same quality, and
     * {@link #takePicture()} files it as {@code .heic}. On the camera2 backend it is the
     * camera's own HEIC, from Android 10 on a camera that writes one. Elsewhere it is encoded
     * from the camera's JPEG, from Android 9 on a device with an HEVC encoder: the JPEG is taken
     * at the highest quality and encoded at {@link #setPictureQuality the picture quality}, with
     * the same pixels, Exif and XMP. A HEIF has no motion photo clip.</p>
     */
    public enum PictureFormat {
        /** What every camera writes. */
        JPEG,
        ULTRA_HDR,
        RAW,
        RAW_JPEG,
        HEIF
    }

    /**
     * {@link TextureView.SurfaceTextureListener} handles several lifecycle events on a
     * {@link TextureView}.
     */
    private final TextureView.SurfaceTextureListener mSurfaceTextureListener = new TextureView.SurfaceTextureListener() {
        @Override
        public void onSurfaceTextureAvailable(SurfaceTexture texture, int width, int height) {
            if (DEBUG) Log.v(TAG, "Surface Texture now available.");
            if (getStatus() == Status.WAITING_FOR_SURFACE) {
                openOnMainThread();
            }
        }

        @Override
        public void onSurfaceTextureSizeChanged(SurfaceTexture texture, int width, int height) {
            // TextureView has just reset the texture's buffers to the view's own size, which it
            // does on every size change. The camera's stream is not the view's size, so it gets
            // its own size back before a session can be configured from the reset one.
            applyPreviewBufferSize(texture);
        }

        @Override
        public boolean onSurfaceTextureDestroyed(SurfaceTexture texture) {
            Status state = getStatus();
            if (state == Status.OPEN || state == Status.OPENING
                    || state == Status.WAITING_FOR_SURFACE) {
                Log.w(TAG, "Surface destroyed while camera was active.");
                mSurfaceDestroying = true;
                try {
                    close();
                } finally {
                    mSurfaceDestroying = false;
                }
            }
            return true;
        }

        @Override
        public void onSurfaceTextureUpdated(SurfaceTexture texture) {
            mCameraModule.dispatchPreviewFrameShown();
            // Every way the preview is drawn, the camera's own frames, a renderer's, and the HDR
            // and Ultra HDR paths, ends in this view, and only the current view has this listener.
            // A camera being replaced can stream on into it after the new one is configured, and
            // its frames are not the new one's.
            if (mAwaitingPreview && isOpen() && mCameraModule.isPreviewStreaming()) {
                mAwaitingPreview = false;
                if (mOnCameraStateChangedListener != null) {
                    mOnCameraStateChangedListener.onPreviewStarted();
                }
            }
            if (mExposureTools != null) {
                mExposureTools.onPreviewFrame();
            }
            if (mFocusPeaking != null) {
                mFocusPeaking.onPreviewFrame();
            }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.KITKAT
                    && mPanoramaSession != null) {
                // The new frame is latched once this one is drawn, so its timestamp is read at
                // the start of the next, before the guide draws again.
                postOnAnimation(() -> {
                    PanoramaSession session = mPanoramaSession;
                    if (session != null) {
                        session.onPreviewFrame(texture.getTimestamp());
                    }
                });
            }
        }
    };

    /**
     * The size the camera streams the preview at, which TextureView's resets are undone to, or
     * null while no camera stream has asked for one.
     */
    @Nullable private PreviewBuffer mPreviewBuffer;

    /** The current internal camera lifecycle status. Guarded by this CameraView monitor. */
    private Status mStatus = Status.CLOSED;
    private OnImageCapturedListener mOnImageCapturedListener;
    private OnVideoCapturedListener mOnVideoCapturedListener;

    // For overriding onTouch
    private final int mTouchSlop = ViewConfiguration.get(getContext()).getScaledTouchSlop();
    private final int mLongPressTimeout = ViewConfiguration.getLongPressTimeout();
    private final Handler mHandler = new Handler(Looper.getMainLooper());
    private float mInitialMotionEventX;
    private float mInitialMotionEventY;
    private boolean mIsLongPressMotionEvent;
    /** Dispatches the pending long-press gesture without clearing unrelated handler work. */
    private final Runnable mLongPressRunnable = () -> {
        if (Build.VERSION.SDK_INT >= 24) {
            performLongClick(mInitialMotionEventX, mInitialMotionEventY);
        } else {
            performLongClick();
        }
        mIsLongPressMotionEvent = true;
        if (isGestureEnabled(Gesture.LONG_PRESS_LOCK)) {
            lockAt(mInitialMotionEventX, mInitialMotionEventY);
        }
    };

    /**
     * Whether a long press is waiting for its focus request to finish before it holds focus and
     * exposure there.
     */
    private boolean mLongPressLockPending;

    // For tap-to-focus
    @Nullable
    private FocusListener mFocusListener;
    /** Hears the camera's readings, or null. */
    @Nullable
    private OnCameraReadingsListener mCameraReadingsListener;
    /** Where the outstanding focus request was aimed, in view coordinates, or null for none. */
    @Nullable
    private RectF mPendingFocusArea;
    /** Answers a request the camera never came back about, so every request is answered once. */
    private final Runnable mFocusTimeoutRunnable = () -> onFocusCompleted(false);
    /** Drawn over the preview where a focus request lands. */
    @Nullable
    private FocusReticle mFocusReticle;
    private boolean mFocusReticleEnabled = true;
    @ColorInt
    private int mFocusReticleColor = FocusReticle.DEFAULT_FOCUSING_COLOR;
    @ColorInt
    private int mFocusReticleLockedColor = FocusReticle.DEFAULT_LOCKED_COLOR;

    /** How long a capture counts down on screen before it is taken, in ms; 0 for at once. */
    private long mCaptureDelayMillis;
    /** The capture waiting out its countdown, or null while none is. */
    @Nullable
    private Runnable mDelayedCapture;
    /** Whether the capture waiting is a recording, which stopRecording cancels. */
    private boolean mDelayedCaptureIsVideo;
    /**
     * The listener of the capture waiting, which hears a cancelled count as a failure, or null
     * when it has none.
     */
    @Nullable
    private OnCaptureResultListener mDelayedCaptureListener;
    /** Hears the count, or null. */
    @Nullable
    private OnCountdownListener mOnCountdownListener;
    /** When the capture waiting is taken, in {@link SystemClock#uptimeMillis()}. */
    private long mCaptureAtMillis;
    /** Whether the count has shown its first number yet, which it shows whatever it is. */
    private boolean mShownFirstCount;
    /** Counts down to the capture waiting, a second at a time. */
    private final Runnable mCountdownTick = this::onCountdownTick;
    /** Shows the count over the preview. */
    @Nullable
    private CountdownView mCountdown;
    /** The count's text appearance from the layout, or 0 for the theme's. */
    @StyleRes
    private int mCountdownTextAppearance;
    /** Divides the preview into thirds each way while {@link #mGridEnabled}. */
    @Nullable
    private PreviewGrid mGrid;
    /** Whether the grid shows. Off by default. */
    private boolean mGridEnabled;
    /** The grid's colour from the layout, or {@link #UNSET_COLOR} for the theme's. */
    @ColorInt
    private int mGridColor = UNSET_COLOR;
    /** The grid's line width from the layout, or a negative number for the default. */
    private float mGridLineWidth = -1;
    /** Shows how far the phone is from level while {@link #mLevelEnabled}. */
    @Nullable
    private LevelIndicator mLevel;
    /** Whether the level shows. Off by default. */
    private boolean mLevelEnabled;
    /** The level's colour from the layout, or {@link #UNSET_COLOR} for the theme's. */
    @ColorInt
    private int mLevelColor = UNSET_COLOR;
    /** The level's colour once level, from the layout, or {@link #UNSET_COLOR} for the theme's. */
    @ColorInt
    private int mLevelActivatedColor = UNSET_COLOR;
    /** The level's pitch guide colour, from the layout, or {@link #UNSET_COLOR} for green. */
    @ColorInt
    private int mLevelGuideColor = UNSET_COLOR;
    /**
     * Counts the histogram and the waveform for the app's listeners, and draws zebras and false
     * colour over the preview.
     */
    @Nullable
    private ExposureTools mExposureTools;
    /** Whether zebra stripes show. Off by default. */
    private boolean mZebraEnabled;
    /** Whether false colour shows. Off by default. */
    private boolean mFalseColorEnabled;
    /** Where zebras start, as a fraction of white, from the layout. */
    private float mZebraThreshold = ExposureTools.DEFAULT_ZEBRA_THRESHOLD;
    /** Where zebras start, from Compose's settings, or NaN to use {@link #mZebraThreshold}. */
    private float mZebraSettingsThreshold = Float.NaN;
    /** The zebras' colour from the layout, or {@link #UNSET_COLOR} for the theme's. */
    @ColorInt
    private int mZebraColor = UNSET_COLOR;
    /** The zebras' colour from Compose's settings, or {@link #UNSET_COLOR} for the layout's. */
    @ColorInt
    private int mZebraSettingsColor = UNSET_COLOR;
    /** The zebras' colour from the theme, which neither the layout nor the settings changed. */
    @ColorInt
    private int mZebraThemeColor;
    /** Hears the preview's histogram, kept until the tools are built in the constructor. */
    @Nullable
    private OnHistogramListener mOnHistogramListener;
    /** Hears the preview's waveform, kept until the tools are built in the constructor. */
    @Nullable
    private OnWaveformListener mOnWaveformListener;

    /** Marks the edges in focus while {@link #mFocusPeakingEnabled}. */
    @Nullable
    private FocusPeaking mFocusPeaking;
    /** Whether focus peaking shows. Off by default. */
    private boolean mFocusPeakingEnabled;
    /** The focus peaking colour from the layout, or {@link #UNSET_COLOR} for the theme's. */
    @ColorInt
    private int mFocusPeakingColor = UNSET_COLOR;
    /** The focus peaking colour from the theme, which the others fall back to. */
    @ColorInt
    private int mFocusPeakingThemeColor;
    /**
     * The focus peaking colour Compose's settings name, which comes before the layout's, or
     * {@link #UNSET_COLOR} for none.
     */
    @ColorInt
    private int mFocusPeakingSettingsColor = UNSET_COLOR;

    // For hardware and keyboard keys
    /** Whether the volume keys work the shutter. Off unless asked for, since it takes them away. */
    private boolean mVolumeKeysEnabled;
    /** What holding a shutter key or the stylus button does. */
    @NonNull
    private KeyHoldAction mKeyHoldAction = KeyHoldAction.RECORD;
    /** What the hold now under way started, so letting go ends that, or null for none. */
    @Nullable
    private KeyHoldAction mKeyHoldInProgress;
    /** Turns shutter key and stylus button presses into pictures and holds. */
    private final ShutterKeys mShutterKeys = new ShutterKeys(
            mHandler, ViewConfiguration.getLongPressTimeout(), new ShutterKeyActions());
    /** Whether the stylus's primary button was down at the last pointer event. */
    private boolean mStylusButtonDown;

    // For pinch-to-zoom
    private PinchToZoomGestureDetector mScaleDetector;
    private boolean mIsPinchToZoomEnabled = true;

    // For the gestures an app turns on
    /** Picks swipes and double taps out of the touches on the preview. */
    private final PreviewGestures mPreviewGestures = new PreviewGestures(
            mTouchSlop,
            ViewConfiguration.get(getContext()).getScaledDoubleTapSlop(),
            ViewConfiguration.getDoubleTapTimeout(),
            mLongPressTimeout);
    /** The gestures {@link #mOnGestureListener} hears. None until the app turns one on. */
    private final EnumSet<Gesture> mEnabledGestures = EnumSet.noneOf(Gesture.class);
    /** Hears the gestures in {@link #mEnabledGestures}. */
    @Nullable
    private OnGestureListener mOnGestureListener;

    /** Told of every zoom change. See {@link #setOnZoomChangedListener}. */
    @Nullable
    private OnZoomChangedListener mOnZoomChangedListener;
    /**
     * The ratio the zoom listener was last told about, so a backend reporting a ratio twice is
     * passed on once. Kept with no listener too, so one set later hears only real changes.
     */
    private float mLastReportedZoomRatio = Float.NaN;
    /** Eases the zoom over to {@link #mZoomAnimationTarget}, or null while no animation runs. */
    @Nullable
    private ValueAnimator mZoomAnimator;
    /**
     * Where the running zoom animation lands. Saved in place of the zoom it has reached, so a
     * restore lands there too.
     */
    private float mZoomAnimationTarget;

    private ICameraModule mCameraModule;

    /**
     * The camera the app chose, set aside while AR runs the camera in its place, or null outside
     * AR. Kept rather than rebuilt so it comes back as it was left.
     */
    @Nullable
    private ICameraModule mModuleOutsideAr;

    /**
     * AR's camera while it waits to take over from the camera the app chose, whose open is still
     * on its way; null once it has taken over, and outside AR. Main thread.
     */
    @Nullable
    private ICameraModule mArModuleWaiting;

    /** What hands the camera to {@link #mArModuleWaiting} once it may, or null. Main thread. */
    @Nullable
    private Runnable mArTakeover;

    /**
     * Whether the camera is being handed from one module to another, so the close and open it
     * takes are one change of hands. Main thread.
     */
    private boolean mSwitchingModules;

    /**
     * The module the app chose, set aside while the camera2 one makes a recording it can't, or
     * null while none is.
     */
    @Nullable
    private ICameraModule mModuleOutsideRoute;

    /** Whether the camera is reopening on another module for a route, so a recording waits. */
    private boolean mRouteOpening;

    /** Where a recording asked for while the camera reopened for a route goes, or null. */
    @Nullable
    private File mRouteRecordingFile;

    /** Who hears of the recording held for a route's reopen, or null for the view's listener. */
    @Nullable
    private OnCaptureResultListener mRouteRecordingListener;

    /** Told how AR is tracking, or null outside AR. */
    @Nullable
    private ArListener mArListener;

    /** Who hears of each frame AR follows, or null for nobody. */
    @Nullable
    private ArFrameData.Listener mArFrameListener;

    /** How AR last said it was tracking, or null outside AR. */
    @Nullable
    private ArTracking mArTracking;

    /** Follows the device's location while the camera is open, for the backend to tag captures. */
    private final LocationTracker mLocationTracker = new LocationTracker(getContext());

    /**
     * The place captures are tagged with in place of the device's, or null for the device's. Set
     * on the main thread and read on whichever thread a capture is written on.
     */
    @Nullable
    private volatile Location mGivenCaptureLocation;

    /** Follows the ambient sensors while the camera is open, for the backend to record. */
    private final AmbientSensors mAmbientSensors = new AmbientSensors(getContext());

    /** Follows which way the device points while the camera is open, for captures to record. */
    private final CameraAttitude mCameraAttitude = new CameraAttitude(getContext());

    /** Lets a burst of layout passes finish before the camera is reconfigured for the last one. */
    private final Runnable mLayoutSettledRunnable = this::onLayoutSettled;

    /**
     * Hears the device's screen turn while the view is attached, from API 17, so the preview
     * turns with it where no layout pass says so; null below API 17. Typed loosely so that older
     * releases never load a class that names the API 17 listener.
     */
    @Nullable private Object mRotationWatcher;

    @Nullable
    private OnCameraStateChangedListener mOnCameraStateChangedListener;

    /**
     * The lens the app last asked for with {@link #setLensFacing}, or null once
     * {@link #toggleCamera()} has picked one instead. Kept while that lens is unplugged, so the
     * camera goes back to it when it is plugged in again.
     */
    @Nullable
    private LensFacing mRequestedLensFacing;

    /** Notices cameras being plugged in or out while the camera is open; null below API 21. */
    @Nullable
    private final CameraPlugWatcher mPlugWatcher = Build.VERSION.SDK_INT >= 21
            ? new CameraPlugWatcher(getContext(), this::onCamerasChanged) : null;

    /** The burst being taken, or null when none is. Only one runs at a time. */
    @Nullable
    private Burst mBurst;
    /** The bracket being taken, or null. Main thread. */
    @Nullable
    private BracketRun mBracketRun;

    private TextureView mCameraView;
    /** Shows a preview that streams HDR as HDR, on the TextureView, where the display can. */
    private final HdrStreams mHdrStreams = new HdrStreams(this);
    /**
     * What the app asks of recordings' sound beyond what the camera does on its own, which the
     * backend reads as each recording starts.
     */
    private final ProAudio mProAudio = new ProAudio();

    /**
     * Changes the voice of recordings that start from now, one of the processors {@link
     * #mProAudio} runs; null for the voice as spoken. Streams take its voice and pitch as they
     * start, which may be off the main thread.
     */
    @Nullable private volatile RecordingVoice mRecordingVoice;
    /**
     * Shows the capture waiting to be confirmed, whatever it is, filling the view as the preview
     * did; hidden while nothing waits.
     */
    private MediaView mConfirmationView;

    private File mImagePendingConfirmation;
    /**
     * Every file the picture awaiting confirmation wrote, {@link #mImagePendingConfirmation}
     * first. More than one for {@link PictureFormat#RAW_JPEG}, and empty when nothing is pending.
     */
    private List<File> mImagePendingFiles = Collections.emptyList();
    private File mVideoPendingConfirmation;

    /** The pictures asked for and not yet reported, so each result reaches its own listener. */
    private final CaptureRequests mPictureRequests = new CaptureRequests();

    /** The recordings asked for and not yet reported. */
    private final CaptureRequests mRecordingRequests = new CaptureRequests();

    /**
     * Why the camera last failed to open, or null since it last began opening. A capture asked
     * of a camera that is not open is told this, rather than only that the camera is closed.
     */
    @Nullable
    private CameraError mOpenError;
    /**
     * Draws the other view's preview into this one's frames while a recording inset is set, in
     * the frame renderer's place, or among a library renderer's effects where
     * {@link #mInsetInRenderer} says; null while none is.
     */
    @Nullable
    private RecordingInset mInset;
    /**
     * Whether a library renderer draws {@link #mInset} among its own effects, so setting a
     * renderer leaves the inset be.
     */
    private boolean mInsetInRenderer;
    /** The view whose preview {@link #mInset} draws, or null while no inset is set. */
    @Nullable
    private CameraView mInsetSource;

    /**
     * The lens asked for during a recording that cannot switch lens and carry on, which the view
     * switches to once the recording is reported; null when none is waiting. Closing the camera
     * drops it.
     */
    @Nullable
    private LensFacing mAfterRecordingLens;

    /**
     * Whether the next frame the preview shows from the camera as it is now configured is the first
     * since the camera opened or changed lens, and so is reported through
     * {@link OnCameraStateChangedListener#onPreviewStarted}.
     */
    private boolean mAwaitingPreview;

    /**
     * The side the preview last started on, so a rebind on the same lens, for an effect or a
     * format, is told apart from a switch to another.
     */
    @Nullable
    private LensFacing mPreviewFacing;

    /** The lens the preview last started on, or null for the side's default. */
    @Nullable
    private CameraLens mPreviewLens;

    private boolean mIsImageConfirmationEnabled;
    private boolean mIsVideoConfirmationEnabled;

    @Nullable
    private BarcodeScanner mBarcodeScanner;
    /** Whether the active backend owns a native barcode analysis use case. */
    private boolean mUsingModuleBarcodeScanner;
    /** The text recogniser reading frames from a stream, or null. */
    @Nullable
    private TextScanner mTextScanner;
    /** Whether the active backend recognises text in an analysis use case of its own. */
    private boolean mUsingModuleTextRecognizer;
    /** The listener the barcode scanner was entered with, told when a code is chosen. */
    @Nullable
    private BarcodeDetectorListener mBarcodeListener;
    /** Whether found codes are highlighted, and one lifted out of the scene once chosen. */
    private boolean mBarcodeHighlightEnabled;
    /** Draws the barcode highlight, made the first time it is turned on. */
    @Nullable
    private BarcodeHighlight mBarcodeHighlight;
    /** Carries the scanner's frames to {@link #mBarcodeHighlight}, from whichever backend. */
    @Nullable
    private BarcodeHighlight.Feed mBarcodeFeed;
    /** Whether enterBackgroundReplacement is in force. */
    private boolean mReplacingBackground;
    /**
     * The replacer the segmenter's masks go to while {@link #mReplacingBackground}, kept so the
     * segmenter can be started again when the camera reopens.
     */
    @Nullable
    private BackgroundReplacer mBackgroundReplacer;
    /**
     * The mask the face tracker's faces go to while {@link #applyFaceMask} has one on; null
     * otherwise.
     */
    @Nullable
    private FaceMask mFaceMask;
    /**
     * Finds the faces for {@link #mFaceMask}, held while it is shown, or null while there is no
     * mask or its model is still loading.
     */
    @Nullable
    private FaceTracker mFaceTracker;
    /**
     * Counts the masks put on and taken off, so a model that finishes loading for a mask since
     * taken off or replaced is released rather than used.
     */
    private int mFaceMaskGeneration;

    /** The caller's own frame analyzer, if one is running. */
    @Nullable
    private FrameStream mFrameStream;

    /** The detections {@link #setDetections} turned on, as {@link Suggestion} kinds. */
    @Suggestion.Kind
    private int mDetections;

    /**
     * Looks at frames for {@link #mDetections} while the camera is open and nothing else reads
     * its frames; null otherwise.
     */
    @Nullable
    private FramingAnalysis mFramingAnalysis;

    /** Steadies what framing analysis finds into suggestions. */
    private final SuggestionTracker mSuggestionTracker = new SuggestionTracker();

    /** Hear the suggestions as they change. */
    private final List<SuggestionListener> mSuggestionListeners = new ArrayList<>();

    /** Offers actions for suggestions, which this view draws beside them; null for none. */
    @Nullable
    private SuggestionActionCallback mSuggestionActionCallback;

    /** Draws the actions offered for suggestions, made once a callback offers some. */
    @Nullable
    private SuggestionHighlight mSuggestionHighlight;

    /** The caller's live motion stream, if one is running. */
    @Nullable
    private MotionStream mMotionStream;

    /** The panorama or photosphere being swept, or null when none is. */
    @Nullable
    private PanoramaSession mPanoramaSession;

    /** The frames feeding the sweep on a backend that hands out a surface; null on legacy. */
    @Nullable
    private FrameStream mPanoramaFrames;

    /** Draws the sweep's guide over the preview while one runs. */
    @Nullable
    private PanoramaGuideView mPanoramaGuide;

    /** The caller's face listener, if the camera agreed to report faces. */
    @Nullable
    private FaceDetectionListener mFaceDetectionListener;

    /**
     * The caller's subject listener. While one is set, a tap follows a subject rather than
     * focusing once.
     */
    @Nullable
    private SubjectTrackingListener mSubjectTrackingListener;

    /** Follows the subject a tap picked, for {@link #mSubjectTrackingListener}. */
    private SubjectTracking mSubjectTracking;

    // When true, avoid adding/removing views. While usually harmless (although it can cause state
    // loss), it's especially important since calling removeView(TextureView) after
    // onSaveInstanceState() will trigger a NPE on Android N.
    private boolean mHasSavedState = false;

    /**
     * Whether the preview's TextureView is telling us its surface is going, as it does while it
     * leaves the window. Swapping it for a new one then would detach it again from inside its own
     * detach, and the outer detach would release a surface the inner one already let go of.
     */
    private boolean mSurfaceDestroying;

    /**
     * Whether this view has warned of a call from another thread. Only the first is logged: it is
     * enough to find the caller, and a call made on every frame would flood the log.
     */
    private final AtomicBoolean mWarnedOffMainThread = new AtomicBoolean();

    /**
     * Whether the constructor has finished. Until it has, the view belongs to the thread building
     * it, which need not be the main thread, so the attributes it applies to itself take effect at
     * once rather than being posted.
     */
    private volatile boolean mConstructed;

    public CameraView(Context context) {
        this(context, null);
    }

    public CameraView(Context context, AttributeSet attrs) {
        this(context, attrs, 0);
    }

    public CameraView(Context context, AttributeSet attrs, int defStyle) {
        super(context, attrs, defStyle);
        init(context, attrs);
    }

    @RequiresApi(21)
    public CameraView(Context context, AttributeSet attrs, int defStyleAttr, int defStyleRes) {
        super(context, attrs, defStyleAttr, defStyleRes);
        init(context, attrs);
    }

    /**
     * Builds the backend, falling back when the one asked for cannot run here.
     *
     * <p>CameraX is created reflectively so that androidx.camera is a dependency an app can
     * exclude: a build that never selects CameraX never loads the class, and one that excluded
     * the dependency and asks for it anyway gets Camera2 and a warning rather than a
     * NoClassDefFoundError out of a constructor.</p>
     */
    @NonNull
    private ICameraModule createModule(@NonNull Backend backend) {
        if (Build.VERSION.SDK_INT < 21) {
            return new LegacyCameraModule(this);
        }
        switch (backend) {
            case LEGACY:
                return new LegacyCameraModule(this);
            case CAMERA_X:
                ICameraModule cameraX = createCameraXModule();
                if (cameraX != null) {
                    return cameraX;
                }
                Log.w(TAG, "androidx.camera is not on the classpath; using Camera2 instead");
                return new Camera2Module(this);
            case AUTO:
            case CAMERA2:
            default:
                return USE_CAMERA_V2 ? new Camera2Module(this) : new LegacyCameraModule(this);
        }
    }

    @Nullable
    private ICameraModule createCameraXModule() {
        try {
            return (ICameraModule) Class.forName("com.xlythe.view.camera.x.CameraXModule")
                    .getConstructor(CameraView.class)
                    .newInstance(this);
        } catch (Exception | LinkageError error) {
            // Not ReflectiveOperationException, which is API 19: a handler for a class the platform
            // lacks fails verification of all of CameraView.
            if (DEBUG) Log.d(TAG, "CameraX is unavailable", error);
            return null;
        }
    }

    /** Which implementation this view ended up driving. */
    @MainThread
    @NonNull
    public Backend getBackend() {
        // Below 21 there is only legacy, and asking about Camera2Module would load it.
        if (Build.VERSION.SDK_INT < 21 || mCameraModule instanceof LegacyCameraModule) {
            return Backend.LEGACY;
        }
        if (mCameraModule instanceof Camera2Module) {
            return Backend.CAMERA2;
        }
        return Backend.CAMERA_X;
    }

    private void init(Context context, @Nullable AttributeSet attrs) {
        Backend backend = sDefaultBackend;
        if (attrs != null) {
            TypedArray chosen = context.obtainStyledAttributes(attrs, R.styleable.CameraView);
            backend = Backend.fromId(
                    chosen.getInteger(R.styleable.CameraView_backend, backend.id));
            chosen.recycle();
        }
        mCameraModule = createModule(backend);
        mSubjectTracking = new SubjectTracking(this, mCameraModule);

        if (attrs != null) {
            TypedArray a = context.obtainStyledAttributes(attrs, R.styleable.CameraView);
            setQuality(Quality.fromId(a.getInteger(R.styleable.CameraView_quality, getQuality().id)));
            setFlash(Flash.fromId(a.getInteger(R.styleable.CameraView_flash, getFlash().id)));
            setLensFacing(LensFacing.fromId(a.getInteger(R.styleable.CameraView_lensFacing, getLensFacing().id)));
            setPinchToZoomEnabled(a.getBoolean(R.styleable.CameraView_pinchToZoomEnabled, isPinchToZoomEnabled()));
            if (a.hasValue(R.styleable.CameraView_maxVideoDuration)) {
                setMaxVideoDuration(a.getInteger(R.styleable.CameraView_maxVideoDuration, INDEFINITE_VIDEO_DURATION));
            }
            if (a.hasValue(R.styleable.CameraView_maxVideoSize)) {
                setMaxVideoSize(a.getInteger(R.styleable.CameraView_maxVideoSize, INDEFINITE_VIDEO_SIZE));
            }
            setImageConfirmationEnabled(a.getBoolean(R.styleable.CameraView_confirmImages, isImageConfirmationEnabled()));
            setVideoConfirmationEnabled(a.getBoolean(R.styleable.CameraView_confirmVideos, isVideoConfirmationEnabled()));
            setMatchPreviewAspectRatio(a.getBoolean(R.styleable.CameraView_matchPreviewAspectRatio, isMatchPreviewAspectRatioEnabled()));
            setShutterSoundEnabled(a.getBoolean(R.styleable.CameraView_shutterSoundEnabled, isShutterSoundEnabled()));
            setShutterSound(a.getResourceId(R.styleable.CameraView_shutterSound, getShutterSound()));
            setDynamicRange(DynamicRange.fromId(a.getInteger(R.styleable.CameraView_dynamicRange, getDynamicRange().id)));
            // The older attribute first, so a layout that sets both gets the newer one.
            if (a.hasValue(R.styleable.CameraView_extension)) {
                setExtension(Extension.fromPhotoMode(
                        a.getInteger(R.styleable.CameraView_extension, getPhotoMode())));
            }
            if (a.hasValue(R.styleable.CameraView_photoMode)) {
                setPhotoMode(a.getInteger(R.styleable.CameraView_photoMode, getPhotoMode()));
            }
            setStabilizationEnabled(a.getBoolean(R.styleable.CameraView_stabilizationEnabled, isStabilizationEnabled()));
            setExposureCompensation(a.getInteger(R.styleable.CameraView_exposureCompensation, getExposureCompensation()));
            setTorchEnabled(a.getBoolean(R.styleable.CameraView_torchEnabled, isTorchEnabled()));
            setLowLightBoostEnabled(a.getBoolean(R.styleable.CameraView_lowLightBoostEnabled, isLowLightBoostEnabled()));
            setMotionPhotoEnabled(a.getBoolean(R.styleable.CameraView_motionPhotoEnabled, isMotionPhotoEnabled()));
            setLocationTaggingEnabled(a.getBoolean(
                    R.styleable.CameraView_locationTaggingEnabled, isLocationTaggingEnabled()));
            mFocusReticleEnabled = a.getBoolean(R.styleable.CameraView_focusReticleEnabled, true);
            mBarcodeHighlightEnabled = a.getBoolean(
                    R.styleable.CameraView_barcodeHighlightEnabled, false);
            mFocusReticleColor = a.getColor(
                    R.styleable.CameraView_focusReticleColor, FocusReticle.DEFAULT_FOCUSING_COLOR);
            mFocusReticleLockedColor = a.getColor(
                    R.styleable.CameraView_focusReticleLockedColor, FocusReticle.DEFAULT_LOCKED_COLOR);
            setCaptureDelay(a.getInteger(R.styleable.CameraView_captureDelay, 0));
            mCountdownTextAppearance = a.getResourceId(
                    R.styleable.CameraView_countdownTextAppearance, 0);
            mGridEnabled = a.getBoolean(R.styleable.CameraView_gridEnabled, false);
            mGridColor = a.getColor(R.styleable.CameraView_gridColor, UNSET_COLOR);
            mGridLineWidth = a.getDimension(R.styleable.CameraView_gridLineWidth, -1);
            mLevelEnabled = a.getBoolean(R.styleable.CameraView_levelEnabled, false);
            mLevelColor = a.getColor(R.styleable.CameraView_levelColor, UNSET_COLOR);
            mLevelActivatedColor = a.getColor(
                    R.styleable.CameraView_levelActivatedColor, UNSET_COLOR);
            mLevelGuideColor = a.getColor(R.styleable.CameraView_levelGuideColor, UNSET_COLOR);
            mZebraThreshold = a.getFraction(R.styleable.CameraView_zebraThreshold, 1, 1,
                    ExposureTools.DEFAULT_ZEBRA_THRESHOLD);
            mZebraColor = a.getColor(R.styleable.CameraView_zebraColor, UNSET_COLOR);
            mFocusPeakingColor = a.getColor(R.styleable.CameraView_focusPeakingColor, UNSET_COLOR);
            a.recycle();
        }

        if (getBackground() == null) {
            setBackgroundColor(0xFF111111);
        }

        mScaleDetector = new PinchToZoomGestureDetector(context);
        ensurePreviewViews();
        if (mBarcodeHighlightEnabled) {
            ensureBarcodeHighlight().setHighlighting(true);
        }
        // Focusable, so that a keyboard, a remote or a D-pad can reach the shutter keys. Not in
        // touch mode, where it would take focus from the app's own fields.
        setFocusable(true);
        mConstructed = true;
    }

    @Override
    public void onFinishInflate() {
        super.onFinishInflate();
        ensurePreviewViews();
    }

    private void ensurePreviewViews() {
        if (mCameraView != null) {
            return;
        }
        addView(mCameraView = new TextureView(getContext()));
        // Zebras and false colour mark the preview itself, so they sit right on it, under the
        // grid and the level, and under a capture awaiting confirmation.
        addView(mExposureTools = new ExposureTools(getContext()));
        mExposureTools.setPreview(mCameraView);
        mZebraThemeColor = mExposureTools.getZebraColor();
        applyZebraStyle();
        mExposureTools.setOnHistogramListener(mOnHistogramListener);
        mExposureTools.setOnWaveformListener(mOnWaveformListener);
        mExposureTools.setZebraEnabled(mZebraEnabled);
        mExposureTools.setFalseColorEnabled(mFalseColorEnabled);
        // The grid and the level are drawn over the preview and under a capture awaiting
        // confirmation, which covers them, since neither means anything over a still.
        addView(mGrid = new PreviewGrid(getContext()));
        if (mGridColor != UNSET_COLOR) {
            mGrid.setLineColor(mGridColor);
        }
        if (mGridLineWidth >= 0) {
            mGrid.setLineWidth(mGridLineWidth);
        }
        mGrid.setVisibility(mGridEnabled ? View.VISIBLE : View.GONE);
        addView(mLevel = new LevelIndicator(getContext()));
        mLevel.setColors(mLevelColor != UNSET_COLOR ? mLevelColor : mLevel.getColor(),
                mLevelActivatedColor != UNSET_COLOR
                        ? mLevelActivatedColor : mLevel.getLevelColor());
        if (mLevelGuideColor != UNSET_COLOR) {
            mLevel.setGuideColor(mLevelGuideColor);
        }
        mLevel.setVisibility(mLevelEnabled ? View.VISIBLE : View.GONE);
        addView(mFocusPeaking = new FocusPeaking(getContext()));
        mFocusPeaking.setPreview(mCameraView);
        mFocusPeakingThemeColor = mFocusPeaking.getColor();
        if (mFocusPeakingColor != UNSET_COLOR) {
            mFocusPeaking.setColor(mFocusPeakingColor);
        }
        mFocusPeaking.setPeakingEnabled(mFocusPeakingEnabled);
        mFocusPeaking.setVisibility(mFocusPeakingEnabled ? View.VISIBLE : View.GONE);
        addView(mConfirmationView = new MediaView(getContext()));
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.KITKAT) {
            addView(mPanoramaGuide = new PanoramaGuideView(getContext()));
            mPanoramaGuide.setVisibility(View.GONE);
        }
        addView(mCountdown = new CountdownView(getContext()));
        if (mCountdownTextAppearance != 0) {
            mCountdown.setTextAppearance(mCountdownTextAppearance);
        }
        addView(mFocusReticle = new FocusReticle(getContext()));
        mFocusReticle.setColors(mFocusReticleColor, mFocusReticleLockedColor);
        // It opens cropped to the view as the preview was, so nothing moves when it replaces it.
        mConfirmationView.setScaleType(ImageView.ScaleType.CENTER_CROP);
        // The confirmation has always looked like the preview, with nothing drawn over it.
        mConfirmationView.setProgressVisible(false);
        mConfirmationView.setMediaListener(mConfirmationListener);
        // A tap reaches the app's own click listener, as it did when nothing sat over the preview,
        // and makes the click sound there, once, only if the app listens.
        mConfirmationView.setOnClickListener(view -> performClick());
        mConfirmationView.setSoundEffectsEnabled(false);
        mConfirmationView.setVisibility(View.GONE);
        // The confirmation's playback is the view's to run, so its keys stay with the shutter.
        mConfirmationView.setFocusable(false);
        mConfirmationView.setPlaybackSessionEnabled(false);
        mCameraView.setSurfaceTextureListener(mSurfaceTextureListener);
    }

    @Override
    protected LayoutParams generateDefaultLayoutParams() {
        return new LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT);
    }

    @Override
    protected Parcelable onSaveInstanceState() {
        Bundle state = new Bundle();
        state.putParcelable(EXTRA_SUPER, super.onSaveInstanceState());
        // The camera the app chose, which is the one a restored view starts with.
        ICameraModule chosen = mModuleOutsideAr != null ? mModuleOutsideAr : mCameraModule;
        state.putParcelable(EXTRA_MODULE, chosen.onSaveInstanceState());
        state.putInt(EXTRA_QUALITY, getQuality().id);
        state.putFloat(EXTRA_ZOOM_RATIO,
                mZoomAnimator != null ? mZoomAnimationTarget : getZoomRatio());
        state.putBoolean(EXTRA_PINCH_TO_ZOOM_ENABLED, isPinchToZoomEnabled());
        state.putInt(EXTRA_GESTURES, Gesture.toMask(mEnabledGestures));
        state.putInt(EXTRA_FLASH, getFlash().id);
        state.putInt(EXTRA_LENS_FACING, getLensFacing().id);
        state.putLong(EXTRA_MAX_VIDEO_DURATION, getMaxVideoDuration());
        state.putLong(EXTRA_MAX_VIDEO_SIZE, getMaxVideoSize());
        state.putBoolean(EXTRA_CONFIRM_IMAGE, isImageConfirmationEnabled());
        state.putBoolean(EXTRA_CONFIRM_VIDEO, isVideoConfirmationEnabled());
        state.putBoolean(EXTRA_MATCH_PREVIEW_ASPECT_RATIO, isMatchPreviewAspectRatioEnabled());
        state.putString(EXTRA_ASPECT_RATIO, getAspectRatio().name());
        state.putInt(EXTRA_DYNAMIC_RANGE, getDynamicRange().id);
        state.putInt(EXTRA_PHOTO_MODE, getPhotoMode());
        state.putBoolean(EXTRA_PHOTO_MODE_OWN_ONLY, mCameraModule.isPhotoModeOwnOnly());
        state.putBoolean(EXTRA_STABILIZATION, isStabilizationEnabled());
        state.putInt(EXTRA_TIME_LAPSE_SPEED, getTimeLapseSpeed());
        StabilizationMode pickedStabilization = mCameraModule.getPickedStabilizationMode();
        if (pickedStabilization != null) {
            state.putString(EXTRA_STABILIZATION_MODE, pickedStabilization.name());
        }
        state.putString(EXTRA_NOISE_REDUCTION, getNoiseReduction().name());
        state.putString(EXTRA_SHARPENING, getSharpening().name());
        state.putParcelable(EXTRA_LENS, getLens());
        state.putInt(EXTRA_EXPOSURE_COMPENSATION, getExposureCompensation());
        state.putInt(EXTRA_WHITE_BALANCE, getWhiteBalance().id);
        state.putInt(EXTRA_COLOR_TEMPERATURE, getColorTemperature());
        state.putInt(EXTRA_COLOR_TINT, getColorTint());
        state.putInt(EXTRA_ISO, getIso());
        state.putLong(EXTRA_EXPOSURE_TIME, getExposureTime(TimeUnit.NANOSECONDS));
        state.putInt(EXTRA_METERING, getMetering().id);
        state.putBoolean(EXTRA_TORCH, isTorchEnabled());
        state.putBoolean(EXTRA_LOW_LIGHT_BOOST, isLowLightBoostEnabled());
        state.putBoolean(EXTRA_MOTION_PHOTO, isMotionPhotoEnabled());
        state.putInt(EXTRA_SLOW_MOTION_FRAME_RATE, getSlowMotionFrameRate());
        state.putInt(EXTRA_VIDEO_FRAME_RATE, getVideoFrameRate());
        state.putString(EXTRA_VIDEO_CODEC, getVideoCodec().name());
        state.putInt(EXTRA_VIDEO_BIT_RATE, getVideoBitRate());
        state.putBoolean(EXTRA_TIMECODE, isTimecodeEnabled());
        state.putBoolean(EXTRA_SHUTTER_SOUND, isShutterSoundEnabled());
        state.putInt(EXTRA_SHUTTER_SOUND_RES, getShutterSound());
        state.putLong(EXTRA_CAPTURE_DELAY, getCaptureDelay());
        state.putBoolean(EXTRA_GRID, isGridEnabled());
        state.putBoolean(EXTRA_LEVEL, isLevelEnabled());
        state.putFloat(EXTRA_AUDIO_GAIN, getAudioGain());
        state.putBoolean(EXTRA_AUDIO_MUTED, isAudioMuted());
        state.putBoolean(EXTRA_WIND_NOISE_REDUCTION, isWindNoiseReductionEnabled());
        if (Build.VERSION.SDK_INT >= 23 && getAudioInput() != null) {
            state.putInt(EXTRA_AUDIO_INPUT, getAudioInput().getId());
        }
        state.putBoolean(EXTRA_ZEBRA, isZebraEnabled());
        state.putBoolean(EXTRA_FALSE_COLOR, isFalseColorEnabled());
        state.putFloat(EXTRA_FOCUS_DISTANCE, getFocusDistance());
        state.putBoolean(EXTRA_FOCUS_PEAKING, isFocusPeakingEnabled());
        state.putInt(EXTRA_VOICE, getVoice());
        state.putFloat(EXTRA_PITCH, getPitch());
        state.putInt(EXTRA_MICROPHONE_DIRECTION, getMicrophoneDirection());
        state.putBoolean(EXTRA_LOCATION_TAGGING, isLocationTaggingEnabled());
        if (mImagePendingConfirmation != null) {
            state.putString(EXTRA_PENDING_IMAGE_FILE_PATH, mImagePendingConfirmation.getAbsolutePath());
            String[] paths = new String[mImagePendingFiles.size()];
            for (int i = 0; i < paths.length; i++) {
                paths[i] = mImagePendingFiles.get(i).getAbsolutePath();
            }
            state.putStringArray(EXTRA_PENDING_IMAGE_FILE_PATHS, paths);
        }
        if (mVideoPendingConfirmation != null) {
            state.putString(EXTRA_PENDING_VIDEO_FILE_PATH, mVideoPendingConfirmation.getAbsolutePath());
        }
        mHasSavedState = true;
        return state;
    }

    @Override
    protected void onRestoreInstanceState(Parcelable savedState) {
        if (savedState instanceof Bundle) {
            Bundle state = (Bundle) savedState;
            // Before the first read: a lens is the library's own class, which the framework's
            // loader may not know after the process was recreated.
            state.setClassLoader(CameraLens.class.getClassLoader());
            super.onRestoreInstanceState(state.getParcelable(EXTRA_SUPER));
            mCameraModule.onRestoreInstanceState(state.getParcelable(EXTRA_MODULE));
            setQuality(Quality.fromId(state.getInt(EXTRA_QUALITY)));
            setZoomRatio(state.getFloat(EXTRA_ZOOM_RATIO, 1f));
            setPinchToZoomEnabled(state.getBoolean(EXTRA_PINCH_TO_ZOOM_ENABLED));
            for (Gesture gesture : Gesture.values()) {
                setGestureEnabled(gesture, Gesture.inMask(state.getInt(EXTRA_GESTURES), gesture));
            }
            setFlash(Flash.fromId(state.getInt(EXTRA_FLASH)));
            setLensFacing(LensFacing.fromId(state.getInt(EXTRA_LENS_FACING)));
            setMaxVideoDuration(state.getLong(EXTRA_MAX_VIDEO_DURATION));
            setMaxVideoSize(state.getLong(EXTRA_MAX_VIDEO_SIZE));
            setImageConfirmationEnabled(state.getBoolean(EXTRA_CONFIRM_IMAGE));
            setVideoConfirmationEnabled(state.getBoolean(EXTRA_CONFIRM_VIDEO));
            setMatchPreviewAspectRatio(state.getBoolean(EXTRA_MATCH_PREVIEW_ASPECT_RATIO));
            setAspectRatio(aspectRatioNamed(state.getString(EXTRA_ASPECT_RATIO)));
            setDynamicRange(DynamicRange.fromId(state.getInt(EXTRA_DYNAMIC_RANGE, DynamicRange.SDR.id)));
            int photoMode = state.getInt(EXTRA_PHOTO_MODE, PhotoMode.NONE);
            if (state.getBoolean(EXTRA_PHOTO_MODE_OWN_ONLY)) {
                setExtension(Extension.fromPhotoMode(photoMode));
            } else {
                setPhotoMode(photoMode);
            }
            setStabilizationEnabled(state.getBoolean(EXTRA_STABILIZATION));
            setTimeLapseSpeed(state.getInt(EXTRA_TIME_LAPSE_SPEED, 1));
            // After the switch, which goes back to the best available.
            StabilizationMode pickedStabilization = named(StabilizationMode.class,
                    state.getString(EXTRA_STABILIZATION_MODE), null);
            if (pickedStabilization != null) {
                setStabilizationMode(pickedStabilization);
            }
            setNoiseReduction(named(ProcessingLevel.class,
                    state.getString(EXTRA_NOISE_REDUCTION), ProcessingLevel.AUTO));
            setSharpening(named(ProcessingLevel.class,
                    state.getString(EXTRA_SHARPENING), ProcessingLevel.AUTO));
            setLens(state.getParcelable(EXTRA_LENS));
            setExposureCompensation(state.getInt(EXTRA_EXPOSURE_COMPENSATION));
            setWhiteBalance(WhiteBalance.fromId(
                    state.getInt(EXTRA_WHITE_BALANCE, WhiteBalance.AUTO.id)));
            setColorTemperature(state.getInt(EXTRA_COLOR_TEMPERATURE));
            setColorTint(state.getInt(EXTRA_COLOR_TINT));
            setIso(state.getInt(EXTRA_ISO, ISO_AUTO));
            setExposureTime(state.getLong(EXTRA_EXPOSURE_TIME, EXPOSURE_TIME_AUTO),
                    TimeUnit.NANOSECONDS);
            setMetering(Metering.fromId(state.getInt(EXTRA_METERING, Metering.MATRIX.id)));
            setTorchEnabled(state.getBoolean(EXTRA_TORCH));
            setLowLightBoostEnabled(state.getBoolean(EXTRA_LOW_LIGHT_BOOST));
            setMotionPhotoEnabled(state.getBoolean(EXTRA_MOTION_PHOTO));
            setSlowMotionFrameRate(state.getInt(EXTRA_SLOW_MOTION_FRAME_RATE));
            setVideoFrameRate(state.getInt(EXTRA_VIDEO_FRAME_RATE));
            setVideoCodec(videoCodecNamed(state.getString(EXTRA_VIDEO_CODEC)));
            setVideoBitRate(state.getInt(EXTRA_VIDEO_BIT_RATE));
            setTimecodeEnabled(state.getBoolean(EXTRA_TIMECODE));
            setShutterSoundEnabled(state.getBoolean(EXTRA_SHUTTER_SOUND, true));
            setShutterSound(state.getInt(EXTRA_SHUTTER_SOUND_RES));
            setCaptureDelay(state.getLong(EXTRA_CAPTURE_DELAY));
            setGridEnabled(state.getBoolean(EXTRA_GRID));
            setLevelEnabled(state.getBoolean(EXTRA_LEVEL));
            setAudioGain(state.getFloat(EXTRA_AUDIO_GAIN));
            setAudioMuted(state.getBoolean(EXTRA_AUDIO_MUTED));
            setWindNoiseReductionEnabled(state.getBoolean(EXTRA_WIND_NOISE_REDUCTION));
            if (Build.VERSION.SDK_INT >= 23 && state.containsKey(EXTRA_AUDIO_INPUT)) {
                setAudioInput(AudioInputs.find(getContext(), state.getInt(EXTRA_AUDIO_INPUT)));
            }
            setZebraEnabled(state.getBoolean(EXTRA_ZEBRA));
            setFalseColorEnabled(state.getBoolean(EXTRA_FALSE_COLOR));
            setFocusDistance(state.getFloat(EXTRA_FOCUS_DISTANCE, FOCUS_DISTANCE_AUTO));
            setFocusPeakingEnabled(state.getBoolean(EXTRA_FOCUS_PEAKING));
            setVoice(state.getInt(EXTRA_VOICE, VOICE_NONE));
            setPitch(state.getFloat(EXTRA_PITCH, 1f));
            setMicrophoneDirection(state.getInt(EXTRA_MICROPHONE_DIRECTION,
                    MICROPHONE_DIRECTION_CAMERA));
            setLocationTaggingEnabled(state.getBoolean(EXTRA_LOCATION_TAGGING, true));


            if (state.containsKey(EXTRA_PENDING_IMAGE_FILE_PATH)) {
                File file = new File(state.getString(EXTRA_PENDING_IMAGE_FILE_PATH));
                if (file.exists()) {
                    showImageConfirmation(file,
                            filesOf(state.getStringArray(EXTRA_PENDING_IMAGE_FILE_PATHS), file));
                }
            }
            if (state.containsKey(EXTRA_PENDING_VIDEO_FILE_PATH)) {
                File file = new File(state.getString(EXTRA_PENDING_VIDEO_FILE_PATH));
                if (file.exists()) {
                    showVideoConfirmation(file);
                }
            }
        } else {
            super.onRestoreInstanceState(savedState);
        }
        mHasSavedState = false;
    }

    /**
     * The constant of an enum a saved state names, or a fallback where it names none, as a state
     * saved before the key existed does.
     */
    @Nullable
    private static <T extends Enum<T>> T named(@NonNull Class<T> type, @Nullable String name,
            @Nullable T fallback) {
        if (name == null) {
            return fallback;
        }
        try {
            return Enum.valueOf(type, name);
        } catch (IllegalArgumentException unknown) {
            return fallback;
        }
    }

    @MainThread
    protected synchronized Status getStatus() {
        return mStatus;
    }

    @MainThread
    private synchronized void setStatus(Status status) {
        if (mStatus == status) {
            return;
        }
        if (DEBUG) {
            Log.v(TAG, "Camera status set to " + status.name());
        }
        mStatus = status;
    }

    /** Whether the caller is on the main thread. */
    private static boolean isMainThread() {
        return Looper.myLooper() == Looper.getMainLooper();
    }

    /** Runs at once on the main thread, and posts to it from any other. */
    private static void runOnMainThread(Runnable runnable) {
        if (isMainThread()) {
            runnable.run();
        } else {
            // A handler of its own rather than the view's, so that a static method can post too.
            new Handler(Looper.getMainLooper()).post(runnable);
        }
    }

    /**
     * Posts a call made from another thread to the main thread, where it runs as it would have
     * if made there. Returns false on the main thread, where the caller goes on to do the work.
     *
     * <p>CameraView is used from the main thread, but an app may still call it from another.
     * Posting keeps such an app working, where running the call on its own thread raced the main
     * thread for the camera.</p>
     *
     * @param method the method called, which the warning names
     * @param call the same call, made again on the main thread
     */
    private boolean postedToMainThread(@NonNull String method, @NonNull Runnable call) {
        if (isMainThread() || !mConstructed) {
            return false;
        }
        postToMainThread(mWarnedOffMainThread, method, call);
        return true;
    }

    /**
     * Posts a call to the main thread, warning of the first one {@code warned} has seen.
     *
     * <p>A posted call can find the view changed by the time it runs: the picture already
     * confirmed, the camera closed. What it would have thrown at its caller is logged instead,
     * since thrown on the main thread it would end the app. Each method makes the checks it can
     * before posting, so a caller still hears of a mistake at the time of the call.</p>
     */
    private static void postToMainThread(
            @NonNull AtomicBoolean warned, @NonNull String method, @NonNull Runnable call) {
        warnOffMainThread(warned, method);
        runOnMainThread(() -> {
            try {
                call.run();
            } catch (IllegalStateException | IllegalArgumentException e) {
                Log.e(TAG, method + "() could not run once it reached the main thread", e);
            }
        });
    }

    /** Warns of a call from another thread, if {@code warned} has not already. */
    private static void warnOffMainThread(@NonNull AtomicBoolean warned, @NonNull String method) {
        if (warned.compareAndSet(false, true)) {
            Log.w(TAG, method + "() was called off the main thread. CameraView is used from the"
                    + " main thread, like any View.");
        }
    }

    /*
     * Opens the camera and starts displaying a preview. You are in charge of checking if the
     * phone has PackageManager.FEATURE_CAMERA_ANY and, if you are targeting Android M+, that the
     * phone has granted Manifest.permission.CAMERA.
     *
     * Showing a preview and taking pictures need nothing else. The microphone is only required
     * by the methods that record or stream audio, which ask for it themselves. Outputs are written
     * to the File you pass in, or filed where the gallery looks by {@link #takePicture()} and
     * {@link #startRecording()}, which below API 29 needs
     * {@link Manifest.permission#WRITE_EXTERNAL_STORAGE}.
     */
    @MainThread
    @RequiresPermission(Manifest.permission.CAMERA)
    public synchronized void open() {
        if (postedToMainThread("open", this::openOnMainThread)) {
            return;
        }
        openOnMainThread();
    }

    @MainThread
    private void openOnMainThread() {
        Status state = getStatus();
        if (state == Status.OPEN || state == Status.OPENING) {
            return;
        }
        if (mCameraView == null || !mCameraView.isAvailable()) {
            setStatus(Status.WAITING_FOR_SURFACE);
            return;
        }

        setStatus(Status.OPENING);
        mOpenError = null;
        try {
            onOpen();
            // A backend that opens asynchronously reports for itself through onCameraReady, so
            // only one that has already finished is promoted here. Announcing it any earlier is
            // what the fix in this method's history was about: onCameraOpened is the signal an
            // app enables its shutter button on, and a camera2 session is not configured yet when
            // open() returns.
            if (getStatus() == Status.OPENING && mCameraModule.isCameraReady()) {
                onCameraReady();
            }
        } catch (RuntimeException e) {
            onCameraError(e);
        }
    }

    /** Whether the camera is opening or open, rather than closed, closing or failed. */
    boolean isCameraActive() {
        Status status = getStatus();
        return status == Status.OPENING || status == Status.OPEN;
    }

    /**
     * Called by the active backend once the camera can actually be used.
     *
     * <p>Which is later than open() returning, for every backend that configures a session: the
     * device has to open and the session has to be configured, both asynchronously. An app that
     * enabled its shutter on the earlier signal lost its first capture.</p>
     */
    void onCameraReady() {
        runOnMainThread(() -> {
            // A rebind for a new effect on the same lens is not a new preview.
            if (getStatus() == Status.OPENING || (isOpen()
                    && (mPreviewFacing != getLensFacing()
                    || !ObjectsCompat.equals(mPreviewLens, getLens())))) {
                mPreviewFacing = getLensFacing();
                mPreviewLens = getLens();
                mAwaitingPreview = true;
            }
            if (getStatus() != Status.OPENING) {
                return;
            }
            setStatus(Status.OPEN);
            resumeRecordingInset();
            if (mSubjectTrackingListener != null) {
                mSubjectTracking.prepare();
            }
            updateDetections();
            if (mOnCameraStateChangedListener != null) {
                mOnCameraStateChangedListener.onCameraOpened();
            }
            mRouteOpening = false;
            File held = mRouteRecordingFile;
            if (held != null) {
                OnCaptureResultListener listener = mRouteRecordingListener;
                mRouteRecordingFile = null;
                mRouteRecordingListener = null;
                recordTo(held, listener);
            }
        });
    }

    /*
     * Closes the camera.
     */
    @MainThread
    public synchronized void close() {
        if (postedToMainThread("close", this::closeOnMainThread)) {
            return;
        }
        closeOnMainThread();
    }

    @MainThread
    private void closeOnMainThread() {
        // A count can start before the camera has finished opening, so it goes whatever the state.
        cancelCapture();
        Status state = getStatus();
        if (state == Status.CLOSED || state == Status.CLOSING) {
            return;
        }

        mAfterRecordingLens = null;
        mRouteOpening = false;
        failRecordingAfterRoute();
        setStatus(Status.CLOSING);
        try {
            onClose();
        } finally {
            setStatus(Status.CLOSED);
            // A camera that is gone will not answer the focus it was in the middle of, and an
            // app should not be left holding a reticle until the timeout to find that out.
            onFocusCompleted(false);
        }
    }

    /**
     * @return True if camera is currently open
     */
    @MainThread
    public synchronized boolean isOpen() {
        return getStatus() == Status.OPEN;
    }

    void onCameraError(Throwable error) {
        runOnMainThread(() -> {
            // A failure is told once. A backend can fail before the view is open, so the
            // status it fails from can be any but ERROR, which only a failure already told sets.
            if (getStatus() == Status.ERROR) return;
            Log.e(TAG, "Camera operation failed", error);
            mOpenError = CameraErrors.fromThrowable("The camera failed", error);
            setStatus(Status.ERROR);
            onCameraFailed(mOpenError);
            if (mOnCameraStateChangedListener != null) {
                mOnCameraStateChangedListener.onCameraError(mOpenError);
            }
        });
    }

    /**
     * Called on the main thread once the camera has failed to open, or failed while open, and the
     * backend has stopped trying: with what a capture is then told, such as
     * {@link CameraError.CameraBusy} while another app holds the camera.
     *
     * <p>For camera-compose's Android bridge, which reports the failure through its shared camera
     * session and has no other way to hear of it.</p>
     */
    @RestrictTo(RestrictTo.Scope.LIBRARY_GROUP)
    @MainThread
    protected void onCameraFailed(@NonNull CameraError error) {}

    /**
     * Whether a recording started now records sound, as every recording does here unless it is a
     * time-lapse or slow motion. Asked on the main thread as each recording starts; one that
     * records no sound has no sound track, and needs neither the microphone nor its permission.
     *
     * <p>For camera-compose's Android bridge, whose shared API records a video without sound,
     * and without the microphone, when an app asks for one: the public recording methods here
     * require {@link Manifest.permission#RECORD_AUDIO} of their callers.</p>
     */
    @RestrictTo(RestrictTo.Scope.LIBRARY_GROUP)
    @MainThread
    protected boolean recordsSound() {
        return true;
    }

    /**
     * Called on the main thread once a recording's recorder starts taking frames, which is when
     * its video starts: on some backends a moment after {@link #startRecording} returns, once the
     * camera has been set up to record.
     *
     * <p>For camera-compose's Android bridge, whose shared API returns a recording once it
     * records, and counts the time recorded from then.</p>
     */
    @RestrictTo(RestrictTo.Scope.LIBRARY_GROUP)
    @MainThread
    protected void onRecordingStarted() {}

    /**
     * What a capture asked of a camera that is not open is told: that the camera permission is
     * missing, if it is; why the camera failed, if it did; and otherwise that the capture was
     * called off, since the camera is closed or still opening.
     */
    @NonNull
    CameraError notOpenError(@NonNull String message) {
        if (!PermissionChecker.hasPermissions(getContext(), Manifest.permission.CAMERA)) {
            return new CameraError.PermissionDenied(Manifest.permission.CAMERA);
        }
        CameraError openError = mOpenError;
        return openError != null ? openError : new CameraError.Cancelled(message);
    }

    /**
     * How far the device's screen is turned from its natural orientation, which is how far the
     * camera's frames are turned back to stand upright.
     *
     * <p>That is the device's own screen even when this view is on another display, such as a TV
     * a {@link android.app.Presentation} shows the preview on. The camera is in the device, so
     * how the device is held decides which way is up in its frames; the other display's rotation,
     * usually 0 whichever way the device is held, says nothing about that.</p>
     *
     * @return One of 0, 90, 180, 270.
     */
    @MainThread
    protected int getDisplayRotation() {
        Display display;
        if (Build.VERSION.SDK_INT >= 17) {
            display = getDisplay();
            if (display != null && display.getDisplayId() != Display.DEFAULT_DISPLAY) {
                Display device = ((DisplayManager) getContext()
                        .getSystemService(Context.DISPLAY_SERVICE))
                        .getDisplay(Display.DEFAULT_DISPLAY);
                if (device != null) {
                    display = device;
                }
            }
        } else {
            display = ((WindowManager) getContext().getSystemService(Context.WINDOW_SERVICE)).getDefaultDisplay();
        }

        // Null when the View is detached. If we were in the middle of a background operation,
        // better to not NPE. When the background operation finishes, it'll realize that the camera
        // was closed.
        if (display == null) {
            return 0;
        }

        int displayRotation = display.getRotation();
        switch (displayRotation) {
            case Surface.ROTATION_0:
                displayRotation = 0;
                break;
            case Surface.ROTATION_90:
                displayRotation = 90;
                break;
            case Surface.ROTATION_180:
                displayRotation = 180;
                break;
            case Surface.ROTATION_270:
                displayRotation = 270;
                break;
        }
        return displayRotation;
    }

    @MainThread
    public TextureView asTextureView() {
        return mCameraView;
    }

    /** Shows a preview stream that carries HDR as HDR, where the display can. */
    @NonNull
    HdrStreams getHdrStreams() {
        return mHdrStreams;
    }

    @MainThread
    public SurfaceTexture getSurfaceTexture() {
        return mCameraView.getSurfaceTexture();
    }

    /**
     * Sizes the preview's buffers for the camera stream that writes into them, and keeps that
     * size when the view is resized.
     *
     * <p>TextureView resets its SurfaceTexture's buffers to the view's own size on every size
     * change. A camera reads that size while it configures a session: from a reset texture it
     * streams at whatever supported size is nearest the view, not the size it chose, and on
     * Android 17 a reset that lands while the session is being created leaves the camera
     * framework with no record of the preview output, so the session's first request fails and
     * the camera closes. Each reset is undone from {@code onSurfaceTextureSizeChanged}.</p>
     *
     * @param owner the stream writing at this size, which alone can let it go again
     */
    @MainThread
    void setPreviewBufferSize(@NonNull Object owner, @NonNull SurfaceTexture texture,
            int width, int height) {
        mPreviewBuffer = new PreviewBuffer(owner, width, height);
        applyPreviewBufferSize(texture);
    }

    /**
     * Stops keeping the preview's buffers at the size {@code owner} asked for, once it no longer
     * writes into them. A size asked for since by another stream is kept.
     */
    @MainThread
    void clearPreviewBufferSize(@NonNull Object owner) {
        PreviewBuffer buffer = mPreviewBuffer;
        if (buffer != null && buffer.mOwner == owner) {
            mPreviewBuffer = null;
        }
    }

    /** Gives the texture's buffers the camera stream's size, if a stream has asked for one. */
    @MainThread
    private void applyPreviewBufferSize(@NonNull SurfaceTexture texture) {
        PreviewBuffer buffer = mPreviewBuffer;
        // Below API 15 a texture's buffer size can't be set, and the old camera API, the only
        // backend there, sizes its stream from its parameters regardless.
        if (buffer != null && Build.VERSION.SDK_INT >= 15) {
            texture.setDefaultBufferSize(buffer.mWidth, buffer.mHeight);
        }
    }

    /**
     * The size of the buffers the camera streams the preview at, as it writes them, in the
     * sensor's orientation, or null while no camera stream has asked for one.
     *
     * <p>For camera-compose's Android bridge, which lays the preview's frames out itself from
     * this, {@link #getPreviewTurn()} and whether the camera faces the user, and reads them again
     * each time the backend calls {@link #setTransform}.</p>
     */
    @RestrictTo(RestrictTo.Scope.LIBRARY_GROUP)
    @MainThread
    @Nullable
    protected Point getPreviewBufferSize() {
        PreviewBuffer buffer = mPreviewBuffer;
        return buffer == null ? null : new Point(buffer.mWidth, buffer.mHeight);
    }

    /**
     * Degrees clockwise, in quarter turns, the preview's frames turn from the sensor's orientation
     * to stand upright on the display: the turn focus areas are placed with, before a front
     * camera's preview is mirrored. See {@link #getPreviewBufferSize()}.
     */
    @RestrictTo(RestrictTo.Scope.LIBRARY_GROUP)
    @MainThread
    protected int getPreviewTurn() {
        return mCameraModule.getAreaOrientation();
    }

    /** A size a camera stream writes the preview at, and the stream that asked for it. */
    private static final class PreviewBuffer {
        /** The stream writing at this size, compared by identity. */
        @NonNull final Object mOwner;
        /** The width of the buffers the stream writes. */
        final int mWidth;
        /** The height of the buffers the stream writes. */
        final int mHeight;

        PreviewBuffer(@NonNull Object owner, int width, int height) {
            mOwner = owner;
            mWidth = width;
            mHeight = height;
        }
    }

    @MainThread
    protected Matrix getTransform(Matrix matrix) {
        return mCameraView.getTransform(matrix);
    }

    @MainThread
    protected void setTransform(final Matrix matrix) {
        if (postedToMainThread("setTransform", () -> setTransform(matrix))) {
            return;
        }
        mCameraView.setTransform(matrix);
    }

    /**
     * When enabled, requires images to be confirmed before
     * {@link OnImageCapturedListener#onImageCaptured(File)} or
     * {@link OnImageCapturedListener#onImageSaved(Uri)} is triggered. The picture shows in place
     * of the preview, cropped to the view just as the preview was, and can be pinched to zoom
     * in or out to all of it. HDR shows as HDR where the display can, and a motion photo plays
     * its clip while it is held.
     */
    @MainThread
    public void setImageConfirmationEnabled(boolean enabled) {
        if (postedToMainThread("setImageConfirmationEnabled",
                () -> setImageConfirmationEnabled(enabled))) {
            return;
        }
        mIsImageConfirmationEnabled = enabled;
    }

    /**
     * When true, {@link #takePicture()} and {@link #takePicture(File)} will trigger the
     * {@link OnImageCapturedListener#onImageConfirmation()} callback. To continue,  call
     * {@link #confirmPicture()}.
     */
    @MainThread
    public boolean isImageConfirmationEnabled() {
        return mIsImageConfirmationEnabled;
    }

    /**
     * When enabled, requires videos to be confirmed before
     * {@link OnVideoCapturedListener#onVideoCaptured(File)} or
     * {@link OnVideoCapturedListener#onVideoSaved(Uri)} is triggered. The video plays on a loop,
     * quietly, in place of the preview, cropped to the view just as the preview was.
     */
    @MainThread
    public void setVideoConfirmationEnabled(boolean enabled) {
        if (postedToMainThread("setVideoConfirmationEnabled",
                () -> setVideoConfirmationEnabled(enabled))) {
            return;
        }
        mIsVideoConfirmationEnabled = enabled;
    }

    /**
     * When true, {@link #startRecording()} and {@link #startRecording(File)} will trigger the
     * {@link OnVideoCapturedListener#onVideoConfirmation()} callback. To continue,  call
     * {@link #confirmVideo()}.
     */
    @MainThread
    public boolean isVideoConfirmationEnabled() {
        return mIsVideoConfirmationEnabled;
    }

    void showImageConfirmation(File file) {
        showImageConfirmation(file, Collections.singletonList(file));
    }

    /**
     * Shows or hands over a finished picture.
     *
     * @param file the file the picture is reported as
     * @param files every file the picture wrote, such as the JPEG and the DNG of
     *     {@link PictureFormat#RAW_JPEG}. They are filed in this order after {@code file}, and
     *     rejecting the picture deletes them all.
     */
    @MainThread
    void showImageConfirmation(File file, List<File> files) {
        if (getAspectRatio() == AspectRatio.RATIO_1_1
                && SquareCrop.applies(file, getPictureFormat(), isMotionPhotoEnabled())) {
            // Cropped off the main thread, and handed over once it is square.
            SquareCrop.cropThen(file, getPictureQuality(), mHandler,
                    () -> showFinishedImage(file, files));
            return;
        }
        showFinishedImage(file, files);
    }

    /** Shows or hands over a picture in its final shape. See {@link #showImageConfirmation}. */
    @MainThread
    private void showFinishedImage(File file, List<File> files) {
        Log.d(TAG, "Saved the picture to " + file);
        releaseDetections();
        if (mBracketRun != null && mBracketRun.isTaking()) {
            // A bracket's pictures go to its callback, unconfirmed, as a burst's do.
            mBracketRun.onTaken(file, reportedFirst(file, files));
            return;
        }
        List<File> written = reportedFirst(file, files);
        if (isImageConfirmationEnabled()) {
            mCameraModule.pause();
            mImagePendingConfirmation = file;
            mImagePendingFiles = written;
            showPendingConfirmation();

            CaptureRequests.Request request = mPictureRequests.find(file);
            if (request != null) {
                request.mAwaitingConfirmation = true;
            }

            if (getOnImageCapturedListener() != null) {
                getOnImageCapturedListener().onImageConfirmation();
            }
        } else {
            deliverPicture(file, written);
        }
    }

    /**
     * Shows whatever waits to be confirmed, or hides the confirmation when nothing does. A video
     * shows ahead of a picture taken while it recorded, and the picture shows once the video is
     * dealt with.
     */
    @MainThread
    private void showPendingConfirmation() {
        if (mVideoPendingConfirmation != null) {
            // Shown as the file plays anywhere else. A front recording the backend couldn't
            // mirror isn't flipped here, since no player would flip it after.
            mConfirmationView.setScaleX(1f);
            mConfirmationView.setLooping(true);
            mConfirmationView.setVolume(CONFIRMATION_VOLUME);
            mConfirmationView.setFile(mVideoPendingConfirmation);
            mConfirmationView.setVisibility(View.VISIBLE);
        } else if (mImagePendingConfirmation != null) {
            // A picture is written mirrored as its preview showed it.
            mConfirmationView.setScaleX(1f);
            mConfirmationView.setFile(mImagePendingConfirmation);
            mConfirmationView.setVisibility(View.VISIBLE);
        } else {
            // Lets go of the file and every pixel decoded from it.
            mConfirmationView.setFile(null);
            mConfirmationView.setVisibility(View.GONE);
        }
    }

    /** Plays a recording as soon as it is ready, as the confirmation always has. */
    private final MediaListener mConfirmationListener = new MediaListener() {
        @Override
        public void onMediaLoaded(int type) {
            if (mVideoPendingConfirmation != null && !mConfirmationView.play()) {
                Log.w(TAG, "Failed to play the video awaiting confirmation");
            }
        }

        @Override
        public void onMediaFailed() {
            Log.w(TAG, "Unable to show the capture awaiting confirmation");
        }
    };

    /** {@code files} with {@code file} at the front, once, so it is filed and reported first. */
    private static List<File> reportedFirst(File file, List<File> files) {
        List<File> ordered = new ArrayList<>(files.size() + 1);
        ordered.add(file);
        for (File each : files) {
            if (!each.equals(file)) {
                ordered.add(each);
            }
        }
        return Collections.unmodifiableList(ordered);
    }

    /** The files saved with a pending picture, or the picture alone for state that has none. */
    private static List<File> filesOf(@Nullable String[] paths, File file) {
        if (paths == null) {
            return Collections.singletonList(file);
        }
        List<File> files = new ArrayList<>(paths.length);
        for (String path : paths) {
            files.add(new File(path));
        }
        return files;
    }

    /**
     * Hands over a finished picture: filed and reported by uri if it is ours, as a file if not.
     * A picture given a file is reported by that file alone, since the caller named it and the
     * others are documented as lying beside it.
     */
    @SuppressWarnings("deprecation")
    private void deliverPicture(File file, List<File> files) {
        CaptureRequests.Request request = mPictureRequests.remove(file);
        if (isOwnCapture(file)) {
            fileCapture(files, false /* isVideo */, request);
            return;
        }
        if (getOnImageCapturedListener() != null) {
            getOnImageCapturedListener().onImageCaptured(file);
        }
        succeed(request, urisOf(files), file);
    }

    /** The uri of each file, in order. */
    private static List<Uri> urisOf(List<File> files) {
        List<Uri> uris = new ArrayList<>(files.size());
        for (File file : files) {
            uris.add(Uri.fromFile(file));
        }
        return uris;
    }

    /** Tells a request's listener, if it has one, that its capture worked. */
    @MainThread
    private void succeed(@Nullable CaptureRequests.Request request, List<Uri> uris,
            @Nullable File file) {
        if (request != null && request.mListener != null) {
            CaptureResults.succeed(getContext(), uris, file, request.mListener);
        }
    }

    /** Tells a request's listener, if it has one, that its capture failed. */
    @MainThread
    private static void fail(@Nullable CaptureRequests.Request request,
            @NonNull CameraError error) {
        if (request != null && request.mListener != null) {
            request.mListener.onCaptureResult(new CaptureResult.Failure(error));
        }
    }

    void onShutter() {
        runOnMainThread(() -> {
            if (getOnImageCapturedListener() != null) {
                getOnImageCapturedListener().onShutter();
            }
        });
    }

    /**
     * Reports a picture that failed to the request it answers, and to the image listener.
     * Backends report from their own threads as well as the main one, and listeners are told on
     * the main thread.
     */
    @SuppressWarnings("deprecation")
    void onImageFailed(@NonNull CameraError error) {
        releaseDetections();
        runOnMainThread(() -> {
            Log.d(TAG, "Failed to take a picture", error);
            if (mBracketRun != null && mBracketRun.isTaking()) {
                mBracketRun.onFailed();
                return;
            }
            if (isImageConfirmationEnabled()) {
                mCameraModule.resume();
            }

            fail(mPictureRequests.removeFailed(), error);
            if (getOnImageCapturedListener() != null) {
                getOnImageCapturedListener().onFailure();
            }
        });
    }

    void showVideoConfirmation(File file) {
        Log.d(TAG, "Saved the video to " + file);
        if (isVideoConfirmationEnabled()) {
            mCameraModule.pause();
            mVideoPendingConfirmation = file;
            CaptureRequests.Request request = mRecordingRequests.find(file);
            if (request != null) {
                request.mAwaitingConfirmation = true;
            }
            showPendingConfirmation();

            if (getOnVideoCapturedListener() != null) {
                getOnVideoCapturedListener().onVideoConfirmation();
            }
            videoReported();
        } else {
            deliverVideo(file);
        }
    }

    /** Hands over a finished video: filed and reported by uri if it is ours, as a file if not. */
    @SuppressWarnings("deprecation")
    private void deliverVideo(File file) {
        CaptureRequests.Request request = mRecordingRequests.remove(file);
        if (isOwnCapture(file)) {
            fileCapture(Collections.singletonList(file), true /* isVideo */, request);
            return;
        }
        if (getOnVideoCapturedListener() != null) {
            getOnVideoCapturedListener().onVideoCaptured(file);
        }
        succeed(request, Collections.singletonList(Uri.fromFile(file)), file);
        CaptureResults.afterReported(this::videoReported);
    }

    /** Whether a capture was written by {@link #takePicture()} or {@link #startRecording()}. */
    private boolean isOwnCapture(File file) {
        return captureDirectory(getContext()).equals(file.getParentFile());
    }

    /**
     * Files the files of a capture of ours where the gallery looks and reports where each went,
     * in order, once all of them are filed, or that they could not be. A capture that loses any
     * of its files is filed nowhere. The cache copies go either way, since the caller never had
     * them.
     *
     * @param request the request the capture answers, which hears the result too, or null
     */
    @SuppressWarnings("deprecation")
    private void fileCapture(List<File> captures, boolean isVideo,
            @Nullable CaptureRequests.Request request) {
        MediaStoreSaver.save(getContext(), captures, isVideo, (uris, error) -> {
            if (uris == null) {
                fail(request, error != null ? error
                        : new CameraError.Unknown("Could not file the capture"));
            } else {
                succeed(request, uris, null);
            }
            if (isVideo) {
                CaptureResults.afterReported(this::videoReported);
                OnVideoCapturedListener listener = getOnVideoCapturedListener();
                if (listener == null) {
                    return;
                }
                if (uris == null) {
                    listener.onFailure();
                } else {
                    for (Uri uri : uris) {
                        listener.onVideoSaved(uri);
                    }
                }
            } else {
                OnImageCapturedListener listener = getOnImageCapturedListener();
                if (listener == null) {
                    return;
                }
                if (uris == null) {
                    listener.onFailure();
                } else {
                    for (Uri uri : uris) {
                        listener.onImageSaved(uri);
                    }
                }
            }
        });
    }

    /** Where {@link #newCaptureFile} puts captures. */
    @VisibleForTesting
    static File captureDirectory(Context context) {
        return new File(context.getCacheDir(), CAPTURE_DIRECTORY);
    }

    /**
     * A cache file for a capture that has no destination of its own, named for the moment.
     *
     * @param extension what the capture is written as, such as {@code ".jpg"}, which MediaStore
     *     checks the filed type against
     */
    @VisibleForTesting
    static File newCaptureFile(Context context, String extension) {
        File directory = captureDirectory(context);
        if (!directory.isDirectory() && !directory.mkdirs()) {
            Log.w(TAG, "Could not create " + directory);
        }
        String name = new SimpleDateFormat(CAPTURE_NAME, Locale.US).format(new Date());
        return new File(directory, name + extension);
    }

    /**
     * What a picture without a destination is first written as. RAW writes only a DNG, so its
     * cache file is named as one. RAW_JPEG writes its DNG beside the JPEG under the same name.
     */
    @VisibleForTesting
    static String pictureExtension(PictureFormat format) {
        switch (format) {
            case RAW:
                return ".dng";
            case HEIF:
                return ".heic";
            default:
                return ".jpg";
        }
    }

    /**
     * Reports a recording that failed to the request it answers, and to the video listener, on
     * the main thread.
     */
    @SuppressWarnings("deprecation")
    void onVideoFailed(@NonNull CameraError error) {
        runOnMainThread(() -> {
            Log.d(TAG, "Failed to record a video", error);
            if (isVideoConfirmationEnabled()) {
                mCameraModule.resume();
            }

            fail(mRecordingRequests.removeFailed(), error);
            if (getOnVideoCapturedListener() != null) {
                getOnVideoCapturedListener().onFailure();
            }
            videoReported();
        });
    }

    /**
     * Attempts to match image and video outputs to the preview aspect ratio: each is cut to the
     * part of the camera's frame the view shows. On the old camera API from API 21, a recording
     * the camera would make in another shape is drawn through GL and cut to the view's. Below
     * API 21 the camera feeds the recorder directly, so a recording takes the view's shape only
     * where the camera records a size of that shape at the quality's resolution; elsewhere it
     * keeps the camera's whole frame.
     */
    @MainThread
    public void setMatchPreviewAspectRatio(boolean enabled) {
        if (postedToMainThread("setMatchPreviewAspectRatio",
                () -> setMatchPreviewAspectRatio(enabled))) {
            return;
        }
        mCameraModule.setMatchPreviewAspectRatio(enabled);
    }

    /**
     * When enabled, image and video outputs will attempt to match the same aspect ratio used in
     * the preview. It's advised that this is enabled when using
     * {@link #setImageConfirmationEnabled(boolean)} and
     * {@link #setVideoConfirmationEnabled(boolean)} as it provides the least amount of jank when
     * showing the preview. Having this enabled also ensures that what the user sees is what the
     * picture/video output.
     */
    @MainThread
    public boolean isMatchPreviewAspectRatioEnabled() {
        return mCameraModule.isMatchPreviewAspectRatioEnabled();
    }

    /**
     * The shape pictures and recordings are taken in, {@link AspectRatio#AUTO} by default. Set
     * while the camera is open, the camera reconfigures, which briefly interrupts the preview.
     * A ratio overrides {@link #setMatchPreviewAspectRatio}, which keeps its own setting.
     */
    @MainThread
    public void setAspectRatio(@NonNull AspectRatio aspectRatio) {
        if (postedToMainThread("setAspectRatio", () -> setAspectRatio(aspectRatio))) {
            return;
        }
        mCameraModule.setAspectRatio(aspectRatio);
    }

    @MainThread
    @NonNull
    public AspectRatio getAspectRatio() {
        return mCameraModule.getAspectRatio();
    }

    /** The aspect ratio a saved name stands for, or AUTO for none or one this version lacks. */
    @NonNull
    private static AspectRatio aspectRatioNamed(@Nullable String name) {
        if (name != null) {
            for (AspectRatio aspectRatio : AspectRatio.values()) {
                if (aspectRatio.name().equals(name)) {
                    return aspectRatio;
                }
            }
        }
        return AspectRatio.AUTO;
    }

    /**
     * Sets the quality for image and video outputs.
     */
    @MainThread
    public void setQuality(Quality quality) {
        if (postedToMainThread("setQuality", () -> setQuality(quality))) {
            return;
        }
        mCameraModule.setQuality(quality);
    }

    /**
     * How hard a still capture is compressed, from 1 to 100, 95 by default.
     *
     * <p>Without this every device picks its own number, which is not the same on any two phones.
     * </p>
     */
    @MainThread
    public void setPictureQuality(int percent) {
        if (postedToMainThread("setPictureQuality", () -> setPictureQuality(percent))) {
            return;
        }
        mCameraModule.setPictureQuality(percent);
    }

    @MainThread
    public int getPictureQuality() {
        return mCameraModule.getPictureQuality();
    }

    /**
     * Gets the current quality for image and video outputs.
     */
    @MainThread
    public Quality getQuality() {
        return mCameraModule.getQuality();
    }

    /**
     * The size a recording at a quality would be made at on this camera now, for a settings
     * sheet that names each quality by what it gives here, such as 4K or 1080p. Qualities that
     * give the same size on this camera return equal sizes.
     *
     * <p>The width is the longer side, as the camera's sensor sees the frame, before the file is
     * turned upright and before a recording that matches the view's shape is cropped to it. The
     * size follows the lens, {@link #setAspectRatio}, HDR, slow motion and a camera streaming
     * beside this one, so ask again after changing any of them.</p>
     *
     * @return the size, or null while the camera is not open, or where this camera would refuse
     *     to record, such as at a slow-motion rate it does not have
     */
    @MainThread
    @RequiresApi(21)
    @Nullable
    public Size getVideoSize(@NonNull Quality quality) {
        if (!isOpen()) return null;
        try {
            return mCameraModule.getVideoSize(quality);
        } catch (RuntimeException unavailable) {
            Log.w(TAG, "Cannot resolve recording dimensions", unavailable);
            return null;
        }
    }

    /**
     * Sets the maximum video duration before {@link OnVideoCapturedListener#onVideoCaptured(File)}
     * is called automatically. Use {@link #INDEFINITE_VIDEO_DURATION} to disable the timeout.
     */
    @MainThread
    public void setMaxVideoDuration(long duration) {
        if (postedToMainThread("setMaxVideoDuration", () -> setMaxVideoDuration(duration))) {
            return;
        }
        mCameraModule.setMaxVideoDuration(duration);
    }

    /**
     * Returns the maximum duration of videos, or {@link #INDEFINITE_VIDEO_DURATION} if there is
     * no timeout.
     */
    @MainThread
    public long getMaxVideoDuration() {
        return mCameraModule.getMaxVideoDuration();
    }

    /**
     * Sets the maximum video size in bytes before
     * {@link OnVideoCapturedListener#onVideoCaptured(File)} is called automatically. Use
     * {@link #INDEFINITE_VIDEO_SIZE} to disable the size restriction.
     */
    @MainThread
    public void setMaxVideoSize(long size) {
        if (postedToMainThread("setMaxVideoSize", () -> setMaxVideoSize(size))) {
            return;
        }
        mCameraModule.setMaxVideoSize(size);
    }

    /**
     * Returns the maximum size of videos in bytes, or {@link #INDEFINITE_VIDEO_SIZE} if there is
     * no timeout.
     */
    @MainThread
    public long getMaxVideoSize() {
        return mCameraModule.getMaxVideoSize();
    }

    /**
     * Tags the captures that follow with {@code location}, whatever permission the app holds,
     * through every backend's own writers, as they tag a device fix; or with the device's location
     * again, as location tagging says, where null.
     *
     * <p>For camera-compose's Android bridge, whose shared API tags a capture with a place the app
     * gives.</p>
     */
    @RestrictTo(RestrictTo.Scope.LIBRARY_GROUP)
    @MainThread
    protected final void setCaptureLocationForLibrary(@Nullable Location location) {
        mGivenCaptureLocation = location == null ? null : new Location(location);
    }

    /**
     * Where a capture is tagged as taken, as {@link ICameraModule#getLocation} hands it to every
     * backend's writer: the place {@link #setCaptureLocationForLibrary} gave, or else the device's
     * location while tagging is on and the app holds a location permission, and otherwise null.
     * Asked on whichever thread a capture is written on, so it never waits for a fix.
     */
    @AnyThread
    @Nullable
    Location getCaptureLocation() {
        Location given = mGivenCaptureLocation;
        // A copy, as a writer may change what it's handed.
        return given != null ? new Location(given) : mLocationTracker.getLocation();
    }

    /**
     * Where a capture is tagged as taken, as {@link #getCaptureLocation} says.
     *
     * <p>For camera-compose's Android bridge, which writes its panoramas itself and tags them as
     * the camera tags its own captures.</p>
     */
    @RestrictTo(RestrictTo.Scope.LIBRARY_GROUP)
    @MainThread
    @Nullable
    protected final Location getCaptureLocationForLibrary() {
        return getCaptureLocation();
    }

    /**
     * Tags pictures and recordings with where they were taken, which the camera does only while
     * the app holds a location permission. On by default. Off, the camera neither follows the
     * location nor tags any capture with it, for an app that holds the permission for something
     * else: an app that finds nearby devices, say, whose photos would otherwise carry its
     * users' whereabouts.
     */
    @MainThread
    public void setLocationTaggingEnabled(boolean enabled) {
        if (postedToMainThread("setLocationTaggingEnabled",
                () -> setLocationTaggingEnabled(enabled))) {
            return;
        }
        mLocationTracker.setEnabled(enabled);
    }

    /** Returns whether captures are tagged with where they were taken. */
    @MainThread
    public boolean isLocationTaggingEnabled() {
        return mLocationTracker.isEnabled();
    }

    /** Read by {@link ICameraModule#getAmbientConditions}, for a capture to record. */
    @NonNull
    AmbientSensors getAmbientSensors() {
        return mAmbientSensors;
    }

    /** Read by {@link ICameraModule} for the way a capture's lens pointed. */
    @NonNull
    CameraAttitude getCameraAttitude() {
        return mCameraAttitude;
    }

    @MainThread
    protected void onOpen() {
        if (postedToMainThread("onOpen", () -> onOpen())) {
            return;
        }
        mCameraModule.loadSounds();
        mCameraModule.open();
        resumeBackgroundReplacement();
        mCameraModule.applyBlurFallback();
        FaceMask mask = mFaceMask;
        if (mask != null && mFaceTracker != null) {
            // The backend hands the tracker frames again as it opens.
            mask.setTrackedByCamera(true);
        }
        // After the camera, so that one that throws on opening leaves nothing listening.
        mLocationTracker.start();
        mAmbientSensors.start();
        mCameraAttitude.start();
        if (Build.VERSION.SDK_INT >= 21 && mPlugWatcher != null) {
            mPlugWatcher.start();
        }
    }

    /**
     * Picks up a location permission granted while the camera is open. A permission dialog takes
     * the window's focus and gives it back once answered, as returning from Settings does.
     */
    @Override
    public void onWindowFocusChanged(boolean hasWindowFocus) {
        super.onWindowFocusChanged(hasWindowFocus);
        if (hasWindowFocus) {
            mLocationTracker.refresh();
        } else {
            // The release of a key held now goes to whatever took the focus.
            mShutterKeys.cancel();
        }
    }

    @MainThread
    protected void onClose() {
        if (postedToMainThread("onClose", () -> onClose())) {
            return;
        }
        // Kept for when the camera opens again, which starts reading the other preview again.
        pauseRecordingInset();
        mShutterKeys.cancel();
        // A camera being closed is no reason to lose the half of a room already swept.
        stopPanorama();
        stopBurst();
        exitBarcodeScanner();
        exitTextRecognizer();
        stopFrameAnalysis();
        // What a long press held belongs to the scene it was pressed on.
        releaseLongPressLock();
        stopMotionStream();
        mSubjectTracking.release();
        stopDetections();
        mLocationTracker.stop();
        mAmbientSensors.stop();
        mCameraAttitude.stop();
        if (Build.VERSION.SDK_INT >= 21 && mPlugWatcher != null) {
            mPlugWatcher.stop();
        }
        finishZoomAnimation();
        // Before the camera, so the segmenter stops with the frames it reads. It starts again
        // when the camera reopens.
        mCameraModule.stopBlurFallback();
        mCameraModule.close();
        // A recording the close ends keeps what was read until it is written.
        mCameraModule.stopRecordingMotion();
        // After the camera, which was feeding it. A picture whose clip is still being cut keeps
        // the frames already in.
        mCameraModule.releaseMotionPhotoRecorder();
        mCameraModule.releaseSounds();
        mHdrStreams.reset();
        FaceMask mask = mFaceMask;
        if (mask != null) {
            // Faces found before the close say nothing of the frames after it. The tracker
            // stays loaded, and the backend hands it frames again when the camera reopens.
            mask.setTrackedByCamera(false);
        }

        if (mExposureTools != null) {
            // Marks of a preview that has stopped would sit over whatever shows next.
            mExposureTools.clear();
        }
        if (!mHasSavedState && !mSurfaceDestroying) {
            // Destroy the TextureView we used for the previous round of camera activity. This is
            // because the TextureView will continue to show a bitmap of the old view until the camera
            // is able to draw to it again. We'd rather clear the TextureView, but since there's no such
            // way, we destroy it instead.
            retireTextureView(mCameraView);
            addView(mCameraView = new TextureView(getContext()), 0 /* view position */);
            mCameraView.setSurfaceTextureListener(mSurfaceTextureListener);
            if (mExposureTools != null) {
                mExposureTools.setPreview(mCameraView);
            }
            if (mFocusPeaking != null) {
                mFocusPeaking.setPreview(mCameraView);
            }
        }

        if (mOnCameraStateChangedListener != null) {
            mOnCameraStateChangedListener.onCameraClosed();
        }
    }

    /**
     * Takes a closed camera's view away, keeping its texture until the camera no longer draws
     * into it, which for most cameras is as they close.
     */
    @MainThread
    private void retireTextureView(@NonNull TextureView view) {
        SurfaceTexture texture = view.getSurfaceTexture();
        if (texture != null) {
            view.setSurfaceTextureListener(new TextureView.SurfaceTextureListener() {
                @Override
                public void onSurfaceTextureAvailable(@NonNull SurfaceTexture surface, int width,
                        int height) {}

                @Override
                public void onSurfaceTextureSizeChanged(@NonNull SurfaceTexture surface,
                        int width, int height) {}

                @Override
                public boolean onSurfaceTextureDestroyed(@NonNull SurfaceTexture surface) {
                    // Released below, once the camera lets it go.
                    return false;
                }

                @Override
                public void onSurfaceTextureUpdated(@NonNull SurfaceTexture surface) {}
            });
        }
        removeView(view);
        if (texture != null) {
            mCameraModule.runOnceClosed(texture::release);
        }
    }

    /**
     * Takes a picture and files it where the gallery looks, under Pictures, then calls
     * {@link OnImageCapturedListener#onImageSaved(Uri)} with where it went. Only this overload
     * files into MediaStore; {@link #takePicture(File)} leaves the picture where it was written.
     *
     * <p>{@link PictureFormat#RAW} is filed as a DNG. {@link PictureFormat#RAW_JPEG} files both
     * the JPEG and the DNG under the same name, and calls
     * {@link OnImageCapturedListener#onImageSaved(Uri)} for each.</p>
     *
     * <p>Below API 29 that means writing to shared storage, which needs
     * {@link Manifest.permission#WRITE_EXTERNAL_STORAGE}. Without it the picture cannot be filed,
     * and {@link OnImageCapturedListener#onFailure()} is called instead.</p>
     *
     * <p>{@link #takePicture(OnCaptureResultListener)} takes the same picture and reports it, or
     * why it failed, to a listener of its own.</p>
     */
    @MainThread
    public void takePicture() {
        if (postedToMainThread("takePicture", () -> takePicture())) {
            return;
        }
        takePicture(newCaptureFile(getContext(), pictureExtension(getPictureFormat())));
    }

    /**
     * Takes a picture and calls {@link OnImageCapturedListener#onImageCaptured(File)} when done.
     *
     * <p>With a {@link #setCaptureDelay capture delay}, it counts down on screen first, and
     * calling it again while it counts cancels the count instead.</p>
     *
     * <p>{@link #takePicture(File, OnCaptureResultListener)} takes the same picture and reports
     * it, or why it failed, to a listener of its own.</p>
     *
     * @param file The destination.
     */
    @MainThread
    public void takePicture(File file) {
        if (postedToMainThread("takePicture", () -> takePicture(file))) {
            return;
        }
        requestPicture(file, null);
    }

    /**
     * Takes a picture and files it where the gallery looks, as {@link #takePicture()} does, then
     * tells {@code listener} what came of it: a {@link CaptureResult.Success} with the picture's
     * content uri and metadata, or a {@link CaptureResult.Failure} saying why. The listener hears
     * exactly once, on the main thread; with image confirmation on, once the picture is confirmed
     * or rejected.
     *
     * <p>The image listener hears of the picture too, as it does for every picture.</p>
     */
    @MainThread
    public void takePicture(@NonNull OnCaptureResultListener listener) {
        if (postedToMainThread("takePicture", () -> takePicture(listener))) {
            return;
        }
        requestPicture(newCaptureFile(getContext(), pictureExtension(getPictureFormat())),
                listener);
    }

    /**
     * Takes a picture into {@code file}, as {@link #takePicture(File)} does, then tells
     * {@code listener} what came of it: a {@link CaptureResult.Success} with the file and its
     * metadata, or a {@link CaptureResult.Failure} saying why. The listener hears exactly once, on
     * the main thread; with image confirmation on, once the picture is confirmed or rejected.
     *
     * <p>The image listener hears of the picture too, as it does for every picture.</p>
     */
    @MainThread
    public void takePicture(@NonNull File file, @NonNull OnCaptureResultListener listener) {
        if (postedToMainThread("takePicture", () -> takePicture(file, listener))) {
            return;
        }
        requestPicture(file, listener);
    }

    /**
     * Takes a picture into {@code file}, reported to {@code listener} if there is one, once any
     * capture delay has counted down.
     */
    private void requestPicture(@NonNull File file, @Nullable OnCaptureResultListener listener) {
        // A picture taken while recording is a snapshot of the recording, and is not delayed.
        if (countDownFirst(false /* isVideo */, listener,
                () -> takePictureNow(file, listener))) {
            return;
        }
        takePictureNow(file, listener);
    }

    /** Takes a picture without counting down, reported to {@code listener} if there is one. */
    @SuppressWarnings("deprecation")
    private void takePictureNow(@NonNull File file, @Nullable OnCaptureResultListener listener) {
        Log.v(TAG, "Taking a picture");
        if (mBurst != null || mBracketRun != null) {
            Log.w(TAG, "Cannot take a picture while a burst or bracket is running");
            fail(new CaptureRequests.Request(file, listener), new CameraError.Cancelled(
                    mBurst != null ? "A burst is running" : "A bracket is running"));
            if (getOnImageCapturedListener() != null) {
                getOnImageCapturedListener().onFailure();
            }
            return;
        }
        // Framing analysis waits until the picture is saved, so it takes nothing from the shot.
        holdDetections(AnalysisPacer.MAX_HOLD_MILLIS);
        // Recorded before the backend is asked, since a camera refusing the picture says so
        // during the call.
        CaptureRequests.Request request = mPictureRequests.begin(file, listener);
        try {
            mCameraModule.beginPicture(file);
            boolean motionPhoto = mCameraModule.beginMotionPhoto(file);
            // Freezing the preview to show the picture is right for a still, and wrong in the
            // middle of a recording: the recording would freeze with it. A motion photo keeps the
            // camera running for the second and a half after the shutter that its clip needs, a
            // photo mode the library merges keeps it running for its frames, and a picture drawn
            // from the next frame, as in AR, keeps it running until that frame comes; each
            // freezes when shown.
            if (isImageConfirmationEnabled() && !isRecording() && !motionPhoto
                    && !mCameraModule.capturesBurst()
                    && !mCameraModule.drawsPictureFromNextFrame()) {
                mCameraModule.pause();
            }

            mCameraModule.noteCaptureStarting(file);
            mCameraModule.requestPicture(file);
        } finally {
            mPictureRequests.end(request);
        }
    }

    /**
     * Takes up to {@code count} pictures in quick succession and files each where the gallery
     * looks, as {@link #takePicture()} does, calling
     * {@link OnBurstListener#onBurstImageSaved(Uri)} as each one is filed. The burst ends at
     * {@code count} pictures or at {@link #stopBurst()}, whichever comes first, and
     * {@link OnBurstListener#onBurstFinished(int)} then says how many there were.
     *
     * <p>Each picture is the one {@link #takePicture()} would take with the same settings: the
     * same size, quality and format, mirrored as the preview is, with the same Exif, including
     * where it was taken when the location is known, and drawn through the renderer, filter or
     * mask when one is drawing. Two things differ: the flash never fires, and no picture clicks.
     * In {@link PictureFormat#HEIF}, where each picture is encoded from the camera's JPEG, the
     * pictures are reported as they are encoded, so more slowly than they are taken. Where the
     * shutter sound is on, or the device requires it, the burst plays a click looped at
     * its rate while it runs, and a tone once it ends. Image confirmation does not apply. While something is drawing, each picture is drawn and written
     * before the next is taken, so the burst is slower.</p>
     *
     * <p>A burst that can't start finishes at once with a count of 0, as one does while a
     * {@link #setPhotoMode photo mode} is on. Below API 29, filing needs
     * {@link Manifest.permission#WRITE_EXTERNAL_STORAGE}, as it does for {@link #takePicture()}.</p>
     *
     * @throws IllegalArgumentException if count is less than 1
     */
    @MainThread
    public void startBurst(int count, @NonNull OnBurstListener listener) {
        startBurst(captureDirectory(getContext()), count, listener, true /* fileInGallery */);
    }

    /**
     * Takes up to {@code count} pictures in quick succession into {@code directory}, calling
     * {@link OnBurstListener#onBurstImageCaptured(File)} as each one lands. Each file is named for
     * when the burst started and its place in it. Otherwise this is
     * {@link #startBurst(int, OnBurstListener)}.
     *
     * @throws IllegalArgumentException if count is less than 1
     */
    @MainThread
    public void startBurst(@NonNull File directory, int count, @NonNull OnBurstListener listener) {
        startBurst(directory, count, listener, false /* fileInGallery */);
    }

    @MainThread
    private void startBurst(@NonNull File directory, int count,
            @NonNull OnBurstListener listener, boolean fileInGallery) {
        if (count < 1) {
            throw new IllegalArgumentException("A burst takes at least one picture");
        }
        if (postedToMainThread("startBurst",
                () -> startBurst(directory, count, listener, fileInGallery))) {
            return;
        }
        // A burst writes JPEGs. Writing them where DNGs were asked for would leave the caller no
        // way to tell, so a RAW format refuses the burst instead.
        PictureFormat format = getPictureFormat();
        if (mBurst != null || mBracketRun != null || !isOpen() || isRecording()
                || isImageConfirmationPending()
                || format == PictureFormat.RAW || format == PictureFormat.RAW_JPEG
                || mCameraModule.isPhotoModeOn()) {
            Log.w(TAG, "Cannot start a burst in the camera's current state");
            listener.onBurstFinished(0);
            return;
        }
        if (!directory.isDirectory() && !directory.mkdirs()) {
            Log.w(TAG, "Could not create " + directory);
            listener.onBurstFinished(0);
            return;
        }
        Log.v(TAG, "Starting a burst");
        String name = new SimpleDateFormat(CAPTURE_NAME, Locale.US).format(new Date());
        BurstDelivery delivery = new BurstDelivery(listener, fileInGallery);
        boolean heif = format == PictureFormat.HEIF
                && mCameraModule.isPictureFormatSupported(PictureFormat.HEIF);
        Burst burst = new Burst(directory, name, count, heif, getPictureQuality(), delivery);
        delivery.mBurst = burst;
        mBurst = burst;
        // Framing analysis waits until the burst ends; each picture keeps it waiting.
        holdDetections(AnalysisPacer.MAX_HOLD_MILLIS);
        mCameraModule.takeBurst(burst);
    }

    /**
     * Takes one picture per step of a bracket and files each where the gallery looks, as
     * {@link #takePicture()} does, calling {@link Bracket.Callback#onBracketImageSaved} with what
     * each was taken at, and then {@link Bracket.Callback#onBracketFinished} with how many there
     * were. The settings the bracket steps are put back once it ends.
     *
     * <p>Each step is set and given time to settle before its picture: an exposure through the
     * ISO and exposure time on a camera with {@link #isManualExposureSupported()}, and otherwise
     * through exposure compensation; a focus distance with {@link #setFocusDistance}. A focus
     * bracket needs {@link #isManualFocusSupported()}. Image confirmation does not apply, and no
     * other picture, burst or bracket can start until it ends, and none starts while a
     * {@link #setPhotoMode photo mode} is on, which takes pictures of its own.</p>
     *
     * <p>A bracket that can't start finishes at once with a count of 0. Below API 29, filing needs
     * {@link Manifest.permission#WRITE_EXTERNAL_STORAGE}, as it does for {@link #takePicture()}.</p>
     */
    @MainThread
    public void takeBracket(@NonNull Bracket bracket, @NonNull Bracket.Callback callback) {
        takeBracket(captureDirectory(getContext()), bracket, callback, true /* fileInGallery */);
    }

    /**
     * Takes a bracket into {@code directory}, calling
     * {@link Bracket.Callback#onBracketImageCaptured} as each picture lands. Each file is named
     * for when the bracket started and its place in it. Otherwise this is
     * {@link #takeBracket(Bracket, Bracket.Callback)}.
     */
    @MainThread
    public void takeBracket(@NonNull File directory, @NonNull Bracket bracket,
            @NonNull Bracket.Callback callback) {
        takeBracket(directory, bracket, callback, false /* fileInGallery */);
    }

    @MainThread
    private void takeBracket(@NonNull File directory, @NonNull Bracket bracket,
            @NonNull Bracket.Callback callback, boolean fileInGallery) {
        if (postedToMainThread("takeBracket",
                () -> takeBracket(directory, bracket, callback, fileInGallery))) {
            return;
        }
        if (mBracketRun != null || mBurst != null || !isOpen() || isRecording()
                || isImageConfirmationPending() || mCameraModule.isPhotoModeOn()) {
            Log.w(TAG, "Cannot take a bracket in the camera's current state");
            callback.onBracketFinished(0);
            return;
        }
        if (!directory.isDirectory() && !directory.mkdirs()) {
            Log.w(TAG, "Could not create " + directory);
            callback.onBracketFinished(0);
            return;
        }
        String name = new SimpleDateFormat(CAPTURE_NAME, Locale.US).format(new Date());
        BracketRun run = new BracketRun(bracket, callback, directory, name, fileInGallery);
        if (!run.canStep()) {
            Log.w(TAG, bracket.getKind() == Bracket.Kind.FOCUS
                    ? "This camera does not focus by hand, so it takes no focus bracket"
                    : "This camera has no exposure to step, so it takes no exposure bracket");
            callback.onBracketFinished(0);
            return;
        }
        Log.v(TAG, "Taking " + bracket);
        mBracketRun = run;
        run.next();
    }

    /**
     * A bracket being taken: each step set, given time to settle, and its picture taken, one
     * after another, and what the steps changed put back at the end. Main thread.
     */
    private final class BracketRun {
        /** How long a manual exposure is given to reach the camera before its picture. */
        private static final long EXPOSURE_SETTLE_MILLIS = 300;

        /** How long the camera's metering is given to follow a compensation step. */
        private static final long COMPENSATION_SETTLE_MILLIS = 1_000;

        /** How long the lens is given to move to a focus step. */
        private static final long FOCUS_SETTLE_MILLIS = 700;

        /** How long a picture is waited on before the bracket gives up on the camera. */
        private static final long STALL_TIMEOUT_MILLIS = 15_000;

        /** What the steps change. */
        private final Bracket.Kind mKind;

        /** The steps, one picture each. */
        private final float[] mSteps;

        /** Hears each picture and the end. */
        private final Bracket.Callback mCallback;

        /** Where the pictures are written. */
        private final File mDirectory;

        /** What each file is named after, before its place in the bracket. */
        private final String mName;

        /** Whether pictures are filed in the gallery rather than left where they were written. */
        private final boolean mFileInGallery;

        /** The ISO the app had asked for, put back at the end. */
        private final int mIso;

        /** The exposure time the app had asked for, in nanoseconds, put back at the end. */
        private final long mExposureTimeNanos;

        /** The exposure compensation index the app had, put back at the end. */
        private final int mCompensation;

        /** The focus distance the app had asked for, put back at the end. */
        private final float mFocusDistance;

        /**
         * The ISO an exposure step is worked out from: the app's, or the camera's own metering's.
         * 0 where the bracket steps exposure compensation instead.
         */
        private final int mBaseIso;

        /** The exposure time an exposure step is worked out from, in nanoseconds, or 0. */
        private final long mBaseTimeNanos;

        /** Runs each step's timers. */
        private final Handler mHandler = new Handler(Looper.getMainLooper());

        /** Takes the picture for the step just set. */
        private final Runnable mShoot = this::shoot;

        /** Gives up on a picture the camera has stopped answering for. */
        private final Runnable mStall = this::onStalled;

        /** The step being taken, from 0. */
        private int mIndex = -1;

        /** What the step being taken was set to, as the camera could take it. */
        private float mTakenAt;

        /** Whether a picture has been asked for and not yet reported. */
        private boolean mTaking;

        /** How many pictures the callback has heard of. */
        private int mDelivered;

        /** How many pictures are still being filed. The end is reported after them. */
        private int mFiling;

        /** Whether no more pictures will be taken. */
        private boolean mEnded;

        /** Whether the callback has heard the end. */
        private boolean mFinished;

        BracketRun(@NonNull Bracket bracket, @NonNull Bracket.Callback callback,
                @NonNull File directory, @NonNull String name, boolean fileInGallery) {
            mKind = bracket.getKind();
            mSteps = bracket.getSteps();
            mCallback = callback;
            mDirectory = directory;
            mName = name;
            mFileInGallery = fileInGallery;
            mIso = mCameraModule.getIso();
            mExposureTimeNanos = mCameraModule.getExposureTimeNanos();
            mCompensation = getExposureCompensation();
            mFocusDistance = getFocusDistance();
            int iso = mIso != ISO_AUTO ? mIso : mCameraModule.getMeteredIso();
            long time = mExposureTimeNanos != EXPOSURE_TIME_AUTO
                    ? mExposureTimeNanos : mCameraModule.getMeteredExposureTimeNanos();
            boolean manual = mKind == Bracket.Kind.EXPOSURE && isManualExposureSupported()
                    && iso > 0 && time > 0;
            mBaseIso = manual ? iso : 0;
            mBaseTimeNanos = manual ? time : 0;
        }

        /** Whether this camera can take the bracket's steps at all. */
        boolean canStep() {
            if (mKind == Bracket.Kind.FOCUS) {
                return isManualFocusSupported();
            }
            return mBaseIso > 0 || isExposureCompensationSupported();
        }

        /** Whether a picture has been asked for and not yet reported. */
        boolean isTaking() {
            return mTaking;
        }

        /** Sets the next step, or ends the bracket after the last. */
        void next() {
            mIndex++;
            if (mIndex >= mSteps.length || !isOpen()) {
                end();
                return;
            }
            mHandler.postDelayed(mShoot, apply(mSteps[mIndex]));
        }

        /** Sets a step, noting what it came to, and says how long it takes to settle. */
        private long apply(float step) {
            if (mKind == Bracket.Kind.FOCUS) {
                float diopters = Math.max(0f, Math.min(step, getMinimumFocusDistance()));
                setFocusDistance(diopters);
                mTakenAt = diopters;
                return FOCUS_SETTLE_MILLIS;
            }
            if (mBaseIso > 0) {
                // The light the step asks for, held at the ISO as long as the time allows.
                double light = mBaseIso * (double) mBaseTimeNanos * Math.pow(2, step);
                long time = Math.max(mCameraModule.getMinExposureTimeNanos(), Math.min(
                        Math.round(mBaseTimeNanos * Math.pow(2, step)),
                        mCameraModule.getMaxExposureTimeNanos()));
                int iso = (int) Math.max(mCameraModule.getMinIso(), Math.min(
                        Math.round(light / time), mCameraModule.getMaxIso()));
                mCameraModule.setIso(iso);
                mCameraModule.setExposureTimeNanos(time);
                mTakenAt = (float) (Math.log(iso * (double) time
                        / (mBaseIso * (double) mBaseTimeNanos)) / Math.log(2));
                return EXPOSURE_SETTLE_MILLIS;
            }
            float stepEv = getExposureCompensationStep();
            int index = Math.max(getMinExposureCompensation(), Math.min(
                    Math.round(step / stepEv), getMaxExposureCompensation()));
            setExposureCompensation(index);
            mTakenAt = index * stepEv;
            return COMPENSATION_SETTLE_MILLIS;
        }

        /** Takes the picture for the step just set. */
        private void shoot() {
            if (!isOpen()) {
                end();
                return;
            }
            mTaking = true;
            mHandler.postDelayed(mStall, STALL_TIMEOUT_MILLIS);
            mCameraModule.takePicture(new File(mDirectory,
                    String.format(Locale.US, "%s_%02d.jpg", mName, mIndex + 1)));
        }

        /** A step's picture is written; it is handed over, and the next step set. */
        void onTaken(@NonNull File file, @NonNull List<File> files) {
            mTaking = false;
            mHandler.removeCallbacks(mStall);
            float step = mTakenAt;
            if (mFileInGallery) {
                mFiling++;
                MediaStoreSaver.save(getContext(), files, false /* isVideo */, (uris, error) -> {
                    mFiling--;
                    if (uris != null) {
                        mDelivered++;
                        mCallback.onBracketImageSaved(uris.get(0), step);
                    }
                    reportIfDone();
                });
            } else {
                mDelivered++;
                mCallback.onBracketImageCaptured(file, step);
            }
            next();
        }

        /** A step's picture failed; the bracket goes on without it. */
        void onFailed() {
            mTaking = false;
            mHandler.removeCallbacks(mStall);
            next();
        }

        /** The camera stopped answering, so the bracket ends with what it has. */
        private void onStalled() {
            Log.w(TAG, "A bracket's picture never arrived");
            mTaking = false;
            end();
        }

        /** Takes no more pictures, puts back what the steps changed, and reports the end. */
        private void end() {
            if (mEnded) {
                return;
            }
            mEnded = true;
            mHandler.removeCallbacks(mShoot);
            mHandler.removeCallbacks(mStall);
            if (mKind == Bracket.Kind.FOCUS) {
                setFocusDistance(mFocusDistance);
            } else if (mBaseIso > 0) {
                mCameraModule.setIso(mIso);
                mCameraModule.setExposureTimeNanos(mExposureTimeNanos);
            } else {
                setExposureCompensation(mCompensation);
            }
            if (mBracketRun == this) {
                mBracketRun = null;
            }
            reportIfDone();
        }

        /** Reports the end once every picture has been filed. */
        private void reportIfDone() {
            if (mEnded && mFiling == 0 && !mFinished) {
                mFinished = true;
                mCallback.onBracketFinished(mDelivered);
            }
        }
    }

    /** Ends a burst before it reaches its count. Pictures already being taken still arrive. */
    @MainThread
    public void stopBurst() {
        if (postedToMainThread("stopBurst", () -> stopBurst())) {
            return;
        }
        if (mBurst != null) {
            Log.v(TAG, "Stopping a burst");
            mBurst.end();
        }
    }

    /** Hands a burst's pictures to the app, filing each in the gallery first where asked to. */
    private final class BurstDelivery implements Burst.Callback {
        /** Hears each picture and the end. */
        private final OnBurstListener mListener;

        /** Whether pictures are filed in the gallery rather than left where they were written. */
        private final boolean mFileInGallery;

        /** The burst being delivered, which a picture that cannot be filed ends. */
        private Burst mBurst;

        /** How many pictures the listener has heard of, which is the count it is given. */
        private int mDelivered;

        /** How many pictures are still being filed. The end is reported after them. */
        private int mFiling;

        /** Whether the burst has reported its last picture. */
        private boolean mBurstFinished;

        BurstDelivery(@NonNull OnBurstListener listener, boolean fileInGallery) {
            mListener = listener;
            mFileInGallery = fileInGallery;
        }

        @Override
        public void onPictureTaken(@NonNull File file) {
            holdDetections(AnalysisPacer.MAX_HOLD_MILLIS);
            releaseDetections();
            if (getAspectRatio() == AspectRatio.RATIO_1_1
                    && SquareCrop.applies(file, getPictureFormat(), isMotionPhotoEnabled())) {
                // Counted as filing, so the end waits for it, and handed over once square.
                mFiling++;
                SquareCrop.cropThen(file, getPictureQuality(), mHandler, () -> {
                    mFiling--;
                    deliverBurstPicture(file);
                    reportIfDone();
                });
                return;
            }
            deliverBurstPicture(file);
        }

        /** Hands a burst's picture over in its final shape, filing it first where asked to. */
        @MainThread
        private void deliverBurstPicture(@NonNull File file) {
            if (!mFileInGallery) {
                mDelivered++;
                mListener.onBurstImageCaptured(file);
                return;
            }
            mFiling++;
            MediaStoreSaver.save(getContext(), Collections.singletonList(file),
                    false /* isVideo */, this::onFiled);
        }

        /** Hears where a picture was filed, or that it could not be. */
        @MainThread
        private void onFiled(@Nullable List<Uri> uris, @Nullable CameraError error) {
            mFiling--;
            if (uris != null) {
                mDelivered++;
                mListener.onBurstImageSaved(uris.get(0));
            } else {
                // Whatever kept this one out of the gallery keeps the rest out too.
                mBurst.end();
            }
            reportIfDone();
        }

        @Override
        public void onBurstFinished() {
            if (CameraView.this.mBurst == mBurst) {
                CameraView.this.mBurst = null;
            }
            releaseDetections();
            mBurstFinished = true;
            reportIfDone();
        }

        private void reportIfDone() {
            if (mBurstFinished && mFiling == 0) {
                Log.v(TAG, "Finished a burst of " + mDelivered);
                mListener.onBurstFinished(mDelivered);
            }
        }
    }

    /**
     * Whether a picture is waiting to be confirmed or rejected.
     *
     * <p>Worth asking before either: a confirmation can be cleared from under the UI showing it -
     * by the camera closing, or by state being restored - and {@link #confirmPicture()} and
     * {@link #rejectPicture()} both throw when there is nothing pending, which from a button's
     * click handler is a crash.</p>
     */
    @MainThread
    public boolean isImageConfirmationPending() {
        return mImagePendingConfirmation != null;
    }

    /** Whether a video is waiting to be confirmed or rejected. */
    @MainThread
    public boolean isVideoConfirmationPending() {
        return mVideoPendingConfirmation != null;
    }

    /**
     * Confirms a picture that is currently being displayed on the preview.
     */
    @MainThread
    public void confirmPicture() {
        if (mImagePendingConfirmation == null) {
            throw new IllegalStateException("confirmPicture() called, but no picture was awaiting confirmation");
        }
        if (postedToMainThread("confirmPicture", () -> confirmPicture())) {
            return;
        }
        if (isImageConfirmationEnabled()) {
            mCameraModule.resume();
        }

        File confirmed = mImagePendingConfirmation;
        List<File> files = mImagePendingFiles;
        mImagePendingConfirmation = null;
        mImagePendingFiles = Collections.emptyList();
        showPendingConfirmation();
        deliverPicture(confirmed, files);
    }

    /**
     * Rejects a picture that is currently being displayed on the preview, and deletes every file
     * it wrote.
     */
    @MainThread
    public void rejectPicture() {
        if (mImagePendingConfirmation == null) {
            throw new IllegalStateException("rejectPicture() called, but no picture was awaiting confirmation");
        }
        if (postedToMainThread("rejectPicture", () -> rejectPicture())) {
            return;
        }
        if (isImageConfirmationEnabled()) {
            mCameraModule.resume();
        }

        List<File> files = mImagePendingFiles;
        File rejectedPicture = mImagePendingConfirmation;
        mImagePendingConfirmation = null;
        mImagePendingFiles = Collections.emptyList();
        // The confirmation lets go of the file first, so nothing goes on showing a deleted one.
        showPendingConfirmation();
        for (File file : files) {
            if (file.exists() && !file.delete()) {
                Log.w(TAG, "Attempted to clean up pending image file " + file + ", but failed");
            }
        }
        fail(mPictureRequests.remove(rejectedPicture),
                new CameraError.Cancelled("The picture was rejected"));
    }

    /**
     * Takes a video and files it where the gallery looks, under Movies, then calls
     * {@link OnVideoCapturedListener#onVideoSaved(Uri)} with where it went. Only this overload
     * files into MediaStore; {@link #startRecording(File)} leaves the video where it was written.
     *
     * <p>Records audio alongside the video, so this is where the microphone is needed rather
     * than at {@link #open()}. Below API 29, filing means writing to shared storage, which needs
     * {@link Manifest.permission#WRITE_EXTERNAL_STORAGE}. Without it the video cannot be filed,
     * and {@link OnVideoCapturedListener#onFailure()} is called instead.</p>
     *
     * <p>{@link #startRecording(OnCaptureResultListener)} records the same video and reports it,
     * or why it failed, to a listener of its own.</p>
     */
    @MainThread
    @RequiresPermission(Manifest.permission.RECORD_AUDIO)
    public void startRecording() {
        if (postedToMainThread("startRecording", () -> startRecording())) {
            return;
        }
        startRecording(newCaptureFile(getContext(), ".mp4"));
    }

    /**
     * {@link #startRecording()} for the library's own controls, which check the microphone at
     * run time first. Lint can't take that check for the permission: the library's manifest
     * declares none, so lint asks for it wherever the call is, checked or not.
     *
     * @deprecated It records past a subclass's {@link #startRecording()}, into the library's
     *     cache and the gallery, where an app that records into files of its own loses the
     *     video. The library's controls call {@link #startRecording()}.
     * @hide
     */
    @Deprecated
    @RestrictTo(RestrictTo.Scope.LIBRARY)
    @MainThread
    public void startRecordingForLibrary() {
        if (postedToMainThread("startRecordingForLibrary", () -> startRecordingForLibrary())) {
            return;
        }
        requestRecording(newCaptureFile(getContext(), ".mp4"), null);
    }

    /**
     * Takes a video and calls {@link OnVideoCapturedListener#onVideoCaptured(File)} when done.
     *
     * <p>Records audio alongside the video, so this is where the microphone is needed rather
     * than at {@link #open()}. Needs API 16; below it, and while a {@link #setPhotoMode photo
     * mode} is on, {@link OnVideoCapturedListener#onFailure()} is called instead.</p>
     *
     * <p>{@link #startRecording(File, OnCaptureResultListener)} records the same video and
     * reports it, or why it failed, to a listener of its own.</p>
     *
     * @param file The destination.
     */
    @MainThread
    @RequiresPermission(Manifest.permission.RECORD_AUDIO)
    public void startRecording(File file) {
        if (postedToMainThread("startRecording", () -> startRecording(file))) {
            return;
        }
        requestRecording(file, null);
    }

    /**
     * Records a video and files it where the gallery looks, as {@link #startRecording()} does,
     * then tells {@code listener} what came of it once the recording ends, at
     * {@link #stopRecording()} or a duration or size limit: a {@link CaptureResult.Success} with
     * the video's content uri and metadata, or a {@link CaptureResult.Failure} saying why. The
     * listener hears exactly once, on the main thread; with video confirmation on, once the video
     * is confirmed or rejected.
     *
     * <p>The video listener hears of the video too, as it does for every video.</p>
     */
    @MainThread
    @RequiresPermission(Manifest.permission.RECORD_AUDIO)
    public void startRecording(@NonNull OnCaptureResultListener listener) {
        if (postedToMainThread("startRecording", () -> startRecording(listener))) {
            return;
        }
        requestRecording(newCaptureFile(getContext(), ".mp4"), listener);
    }

    /**
     * Records a video into {@code file}, as {@link #startRecording(File)} does, then tells
     * {@code listener} what came of it once the recording ends: a {@link CaptureResult.Success}
     * with the file and its metadata, or a {@link CaptureResult.Failure} saying why. The listener
     * hears exactly once, on the main thread; with video confirmation on, once the video is
     * confirmed or rejected.
     *
     * <p>The video listener hears of the video too, as it does for every video.</p>
     */
    @MainThread
    @RequiresPermission(Manifest.permission.RECORD_AUDIO)
    public void startRecording(@NonNull File file, @NonNull OnCaptureResultListener listener) {
        if (postedToMainThread("startRecording", () -> startRecording(file, listener))) {
            return;
        }
        requestRecording(file, listener);
    }

    /**
     * Records a video into {@code file} as {@link #startRecording(File, OnCaptureResultListener)}
     * does, without requiring the microphone's permission of its caller.
     *
     * <p>For camera-compose's Android bridge, which records sound only where
     * {@link #recordsSound()} says and checks the permission itself before those, so its library
     * declares no microphone permission for apps that never record sound.</p>
     */
    @RestrictTo(RestrictTo.Scope.LIBRARY_GROUP)
    @MainThread
    protected final void startRecordingForLibrary(
            @NonNull File file, @NonNull OnCaptureResultListener listener) {
        requestRecording(file, listener);
    }

    /**
     * Records a video into {@code file}, reported to {@code listener} if there is one, once any
     * capture delay has counted down. The microphone is the caller's to check, as it is for
     * {@link #recordTo}.
     */
    private void requestRecording(@NonNull File file,
            @Nullable OnCaptureResultListener listener) {
        if (countDownFirst(true /* isVideo */, listener, () -> recordTo(file, listener))) {
            return;
        }
        recordTo(file, listener);
    }

    /**
     * Records a video into {@code file} without counting down, reported to {@code listener} if
     * there is one. The microphone is the caller's to check: the public methods require it of
     * their callers.
     */
    @SuppressWarnings("deprecation")
    private void recordTo(@NonNull File file, @Nullable OnCaptureResultListener listener) {
        if (mCameraModule.isPhotoModeOn()) {
            String refusal = "A video cannot be recorded while a photo mode is on";
            Log.w(TAG, refusal);
            fail(new CaptureRequests.Request(file, listener),
                    new CameraError.UnsupportedFeature(refusal));
            if (getOnVideoCapturedListener() != null) {
                getOnVideoCapturedListener().onFailure();
            }
            return;
        }
        Log.v(TAG, "Recording a video");
        // Refused here for every backend alike: one would end the recording already running, and
        // another would start a second recorder over the first.
        String refusal = mBurst != null ? "Cannot record while a burst is running"
                : isRecording() || mRouteRecordingFile != null
                        ? "Cannot record while a recording is running" : null;
        if (refusal != null) {
            Log.w(TAG, refusal);
            fail(new CaptureRequests.Request(file, listener), new CameraError.Cancelled(refusal));
            if (getOnVideoCapturedListener() != null) {
                getOnVideoCapturedListener().onFailure();
            }
            return;
        }
        if (mRouteOpening && getStatus() != Status.OPEN) {
            // The camera is reopening on the backend that records what's set; the recording
            // starts once it's open.
            mRouteRecordingFile = file;
            mRouteRecordingListener = listener;
            return;
        }
        // Not every camera can feed the tracker its frames while it also feeds an encoder, so a
        // recording ends tracking on all of them alike.
        mSubjectTracking.stop();
        holdDetections(RECORDING_START_HOLD_MILLIS);
        CaptureRequests.Request request = mRecordingRequests.begin(file, listener);
        try {
            mCameraModule.noteCaptureStarting(file);
            mCameraModule.noteRecordingCamera();
            // The sensors start first, so a backend whose recorder starts at once can say when.
            mCameraModule.startRecordingMotion();
            mCameraModule.startRecording(file);
        } finally {
            mRecordingRequests.end(request);
        }
    }

    /**
     * Stops an in progress video. A recording still counting down is cancelled instead.
     */
    @MainThread
    public void stopRecording() {
        if (postedToMainThread("stopRecording", () -> stopRecording())) {
            return;
        }
        if (mRouteRecordingFile != null) {
            failRecordingAfterRoute();
            return;
        }
        if (mDelayedCapture != null && mDelayedCaptureIsVideo) {
            cancelCapture();
            return;
        }
        Log.v(TAG, "Stopped recording a video");
        if (isVideoConfirmationEnabled()) {
            mCameraModule.pause();
        }

        mCameraModule.stopRecording();
    }

    /**
     * @return True if currently recording.
     */
    @MainThread
    public boolean isRecording() {
        return mCameraModule.isRecording();
    }

    /**
     * Whether {@link #toggleCamera()} or {@link #setLensFacing} during a recording switches lens
     * and carries the recording on into the same file, for an app that shows its flip button while
     * recording. Asked before a recording, it says whether one started now could. Ask again after
     * changing the quality, HDR, a time-lapse, slow motion, a lens or a photo mode, which each
     * decide it.
     *
     * <p>Where it is false, a switch asked for during a recording waits for the recording to be
     * reported, and then happens; the recording is never cut short for it. Closing the camera
     * drops a switch that is waiting.</p>
     */
    @MainThread
    public boolean isLensSwitchWhileRecordingSupported() {
        return isOpen() && mCameraModule.isLensSwitchWhileRecordingSupported();
    }

    /**
     * Tells the backend that the recording has been reported, and makes the lens switch that
     * waited for it.
     */
    @MainThread
    private void videoReported() {
        mCameraModule.onVideoReported();
        if (mAfterRecordingLens != null) {
            // A backend can report a recording from inside its stop, before it counts as
            // stopped, so the switch waits for the stop to return.
            mHandler.post(this::switchAfterRecording);
        }
    }

    /**
     * Makes the lens switch asked for during a recording, once that recording has stopped. One
     * still waiting for another recording, or for the camera to open, stays.
     */
    @MainThread
    private void switchAfterRecording() {
        LensFacing next = mAfterRecordingLens;
        if (next != null && !isRecording() && isOpen()) {
            mAfterRecordingLens = null;
            setLensFacing(next);
        }
    }

    /**
     * Pauses the recording in progress. Its file stays open, and {@link #resumeRecording()}
     * carries on into it: the video plays straight through the pause, sound and picture
     * together, with nothing of the pause in it.
     *
     * <p>Does nothing when no recording is running, when it is already paused, and where
     * {@link #isRecordingPauseSupported()} is false. A paused recording is still recording:
     * {@link #isRecording()} stays true, and {@link #stopRecording()} finishes it as it does
     * any other, as does closing the camera.</p>
     */
    @MainThread
    public void pauseRecording() {
        if (postedToMainThread("pauseRecording", () -> pauseRecording())) {
            return;
        }
        if (!mCameraModule.isRecording() || mCameraModule.isRecordingPaused()) {
            return;
        }
        if (!isRecordingPauseSupported()) {
            Log.w(TAG, "This camera cannot pause this recording");
            return;
        }
        mCameraModule.pauseRecording();
    }

    /**
     * Carries a paused recording on into the same file. Does nothing unless a recording is
     * paused. See {@link #pauseRecording()}.
     */
    @MainThread
    public void resumeRecording() {
        if (postedToMainThread("resumeRecording", () -> resumeRecording())) {
            return;
        }
        if (!mCameraModule.isRecordingPaused()) {
            return;
        }
        mCameraModule.resumeRecording();
    }

    /** Returns whether a recording is running and paused. See {@link #pauseRecording()}. */
    @MainThread
    public boolean isRecordingPaused() {
        return mCameraModule.isRecordingPaused();
    }

    /**
     * Returns whether a recording on this camera can be paused and resumed into the same file.
     * Every camera can from API 30. Before then some cannot, and one that cannot carries on
     * recording when asked to pause.
     *
     * <p>A time-lapse, which has no sound, pauses from API 24 where {@link
     * #isFrameEffectSupported()} is true, since its frames are drawn through GL there. Elsewhere
     * the camera writes it straight to the recorder, and it pauses from API 30, as any recording
     * does.</p>
     *
     * <p>On some cameras a recording whose sound takes a gain, a mute, wind reduction, a level
     * listener, a voice, a pitch, an audio processor or a microphone direction doesn't pause.
     * While one of those records this is false, and {@link #pauseRecording()} leaves it recording
     * and {@link #isRecordingPaused()} false. While a recording runs this answers for it, and
     * while nothing records, for a recording started with the settings as they stand.</p>
     */
    @MainThread
    public boolean isRecordingPauseSupported() {
        // Sound recorded apart from the picture has no pause to keep the two in step.
        return mCameraModule.isRecordingPauseSupported() && !mCameraModule.recordsSoundApart();
    }

    /**
     * Confirms a video that is currently being displayed on the preview.
     */
    @MainThread
    public void confirmVideo() {
        if (mVideoPendingConfirmation == null) {
            throw new IllegalStateException("confirmVideo() called, but no video was awaiting confirmation");
        }
        if (postedToMainThread("confirmVideo", () -> confirmVideo())) {
            return;
        }
        if (isVideoConfirmationEnabled()) {
            mCameraModule.resume();
        }

        File confirmed = mVideoPendingConfirmation;
        mVideoPendingConfirmation = null;
        showPendingConfirmation();
        deliverVideo(confirmed);
    }

    /**
     * Rejects a video that is currently being displayed on the preview.
     */
    @MainThread
    public void rejectVideo() {
        if (mVideoPendingConfirmation == null) {
            throw new IllegalStateException("rejectVideo() called, but no video was awaiting confirmation");
        }
        if (postedToMainThread("rejectVideo", () -> rejectVideo())) {
            return;
        }
        if (isVideoConfirmationEnabled()) {
            mCameraModule.resume();
        }

        File rejected = mVideoPendingConfirmation;
        mVideoPendingConfirmation = null;
        showPendingConfirmation();
        if (!rejected.delete()) {
            Log.w(TAG, "Attempted to clean up pending video file, but failed");
        }
        fail(mRecordingRequests.remove(rejected),
                new CameraError.Cancelled("The video was rejected"));
    }

    /**
     * Starts a video stream. The stream will continue until {@link VideoStream#close} is called.
     *
     * @return A stream that can be shared to a remote device.
     */
    @MainThread
    @RequiresPermission(allOf = {
            Manifest.permission.CAMERA,
            Manifest.permission.RECORD_AUDIO
    })
    @RequiresApi(18)
    public VideoStream stream() {
        return stream(new VideoStream.Params.Builder().build());
    }

    /**
     * Starts a video stream. The stream will continue until {@link VideoStream#close} is called.
     * Its sound takes the {@link #setVoice voice}, {@link #setPitch pitch},
     * {@link #setAudioProcessor audio processor}, {@link #setAudioInput input} and
     * {@link #setMicrophoneDirection microphone direction} set as it starts, and the
     * {@link #setAudioGain gain}, {@link #setAudioMuted mute},
     * {@link #setWindNoiseReductionEnabled wind reduction} and
     * {@link #setOnAudioLevelListener level listener} as they are set while it runs.
     *
     * <p>It carries on through a lens switch: the new lens's frames follow in the same stream, at
     * its size and shown the right way up, from a key frame, so the receiver goes on playing.</p>
     *
     * @return A stream that can be shared to a remote device.
     * @throws IllegalStateException if the stream has video and the camera is not open, AR is
     *     running, or a {@link #setPhotoMode photo mode} is on
     */
    @MainThread
    @RequiresPermission(allOf = {
            Manifest.permission.CAMERA,
            Manifest.permission.RECORD_AUDIO
    })
    @RequiresApi(18)
    public VideoStream stream(VideoStream.Params params) {
        if (params.isVideoEnabled() && !isOpen()) {
            throw new IllegalStateException("Camera must be open before starting a video stream");
        }
        if (params.isVideoEnabled() && isInAr()) {
            throw new IllegalStateException("Video cannot be streamed while AR is running");
        }
        if (params.isVideoEnabled() && mCameraModule.isPhotoModeOn()) {
            throw new IllegalStateException("A video stream cannot start while a photo mode is on");
        }
        if (!isMainThread()) {
            // Built here rather than posted, because the caller is handed the running stream.
            // Its encoders run on threads of their own whichever thread starts them.
            warnOffMainThread(mWarnedOffMainThread, "stream");
        }

        // Read once, so the voice and the pitch are the ones set together.
        RecordingVoice voice = mRecordingVoice;
        return new VideoStream.Builder().attach(mCameraModule).setParams(params)
                .setVoice(voice == null ? VOICE_NONE : voice.getVoice(),
                        voice == null ? 1f : voice.getPitch())
                .setProAudio(mProAudio)
                .setAudioProcessor(mProAudio.getAppProcessor())
                .build();
    }

    /**
     * Hears what the camera notices while a shot is framed.
     *
     * @see #setDetections
     */
    public interface SuggestionListener {
        /**
         * Called on the main thread whenever something comes into view or leaves it, or moves or
         * changes enough to matter.
         *
         * @param suggestions everything in view now, in the order first seen; empty once nothing
         *     is, or once detections stop
         */
        @MainThread
        void onSuggestionsChanged(@NonNull List<Suggestion> suggestions);
    }

    /**
     * Notices codes, documents and text while a shot is framed, so the app can offer an action on
     * them: opening a link, joining a Wi-Fi network, scanning a receipt, adding a business card as
     * a contact. What's in view goes to each {@link SuggestionListener}, one {@link Suggestion} a
     * thing, with its corners on this view: steady, so a passing glimpse is not offered, and
     * once, so a code held in view is one suggestion however many frames read it. Off by
     * default.
     *
     * <p>Two to five frames a second are looked at, at a size well below the preview's, and none
     * while a picture, a burst or the start of a recording is being taken, so detections take
     * nothing from the shot. They run while the camera is open, through a lens switch and the
     * camera closing and opening again. They share the camera's frames with nothing: while
     * {@link #startFrameAnalysis frame analysis}, the barcode scanner, a panorama, a replaced
     * background, a {@link #applyFaceMask face mask} or a
     * {@link #setSubjectTrackingListener subject tracking listener} reads them, or while a
     * {@link #setPhotoMode photo mode} is on, whose camera hands out none, detections wait, and
     * carry on after. A photo mode is never refused because detections run.
     * {@link #enterTextRecognizer Text recognition} reads them too, and detections wait for it
     * the same way.</p>
     *
     * <p>Text is read off a page, a card, a receipt or a sticker in view, one
     * {@link Suggestion#TEXT} a page, whether or not {@link Suggestion#DOCUMENT} is asked for too;
     * with {@link Suggestion#TEXT} alone, it is read wherever it is. Reading text takes several
     * times as long as finding a code, so it is read at most once a second, and less often on a
     * slower device.</p>
     *
     * @param detections what to notice: any of {@link Suggestion#BARCODE},
     *     {@link Suggestion#DOCUMENT} and {@link Suggestion#TEXT}, or 0 for nothing
     * @return those of the detections asked for that this device can make.
     *     {@link Suggestion#BARCODE} needs API 21 and ML Kit's
     *     {@code com.google.mlkit:barcode-scanning}, which the app adds.
     *     {@link Suggestion#TEXT} needs API 21 and one of ML Kit's text recognition models,
     *     which the app adds: see {@link TextRecognizer}. Text is read with Latin script's model
     *     where the app has it, and otherwise with the first other script's it has.
     */
    @MainThread
    @Suggestion.Kind
    public int setDetections(@Suggestion.Kind int detections) {
        int supported = supportedDetections(detections);
        if (postedToMainThread("setDetections", () -> setDetections(detections))) {
            return supported;
        }
        if (mDetections != detections) {
            mDetections = detections;
            // Started afresh, so the analysis looks for what's asked now.
            stopDetections();
            updateDetections();
        }
        return supported;
    }

    /** What {@link #setDetections} asked to notice. */
    @MainThread
    @Suggestion.Kind
    public int getDetections() {
        return mDetections;
    }

    /** Everything noticed in view now, as the last {@link SuggestionListener} call said. */
    @MainThread
    @NonNull
    public List<Suggestion> getSuggestions() {
        return mSuggestionTracker.getSuggestions();
    }

    /** Has a listener hear what's in view from now on, until it is removed. */
    @MainThread
    public void addSuggestionListener(@NonNull SuggestionListener listener) {
        if (postedToMainThread("addSuggestionListener", () -> addSuggestionListener(listener))) {
            return;
        }
        if (!mSuggestionListeners.contains(listener)) {
            mSuggestionListeners.add(listener);
        }
    }

    /** Stops a listener {@link #addSuggestionListener} added from hearing anything more. */
    @MainThread
    public void removeSuggestionListener(@NonNull SuggestionListener listener) {
        if (postedToMainThread("removeSuggestionListener",
                () -> removeSuggestionListener(listener))) {
            return;
        }
        mSuggestionListeners.remove(listener);
    }

    /**
     * Offers actions on what detections notice, as a text selection's toolbar offers actions on
     * the selected text.
     *
     * @see #setSuggestionActionCallback
     */
    public interface SuggestionActionCallback {
        /**
         * Called on the main thread as a suggestion comes into view, for the actions to offer on
         * it. Each item added to {@code menu}, in order, is drawn beside it as a round button with
         * the item's icon, in the barcode highlight's style. Nothing is drawn as text: the item's
         * content description, or else its title, is what accessibility services read out. Items
         * with no icon, hidden items, and any that don't fit in a row across the view are left
         * out; disabled ones show dimmed. Add none, and nothing is drawn for it.
         *
         * <p>For {@link Suggestion#TEXT}, from API 28, {@code menu} already holds the system's own
         * actions on what the text holds, such as a call for a phone number or a map for an
         * address, as its text classifier finds them: items with the id
         * {@link android.R.id#textAssist}, each with the system's title and icon, in
         * {@link Menu#CATEGORY_SECONDARY}, so the app's own come first. Remove any, or leave
         * them.</p>
         *
         * <p>The menu can be filled in code or from a menu resource, with a
         * {@link android.view.MenuInflater}. An item's {@code android:iconTint} tints its icon,
         * which is white otherwise.</p>
         */
        @MainThread
        void onCreateSuggestionActions(@NonNull Suggestion suggestion, @NonNull Menu menu);

        /**
         * Called on the main thread when one of the actions beside a suggestion is pressed.
         *
         * @return whether the press was handled. If not, a system action does what the system
         *     says, and any other item's intent, if it has one, is started, as an unhandled menu
         *     item's is.
         */
        @MainThread
        default boolean onSuggestionActionClicked(@NonNull Suggestion suggestion,
                @NonNull MenuItem item) {
            return false;
        }
    }

    /**
     * Draws actions beside what detections notice, which the callback offers: brackets of light
     * on the thing's corners, and the actions as round buttons beside it that grow out of its
     * edge, as the barcode highlight draws a chosen code's. One thing's actions are out at a
     * time: a code's before text's, and text's before a document's, with those of anything it lies
     * on, or that lies on it, beside them. While the camera moves they follow it, subtle; once it
     * holds still they settle, with a tick the first time; when it leaves view they go back into
     * it.
     *
     * <p>Colours come from the theme's {@code colorControlActivated}, and the system's animator
     * duration scale sets the pace; with animations off, each step shows at once.</p>
     *
     * @param callback offers the actions, or null to draw nothing, as by default
     * @see #setDetections
     */
    @MainThread
    public void setSuggestionActionCallback(@Nullable SuggestionActionCallback callback) {
        if (postedToMainThread("setSuggestionActionCallback",
                () -> setSuggestionActionCallback(callback))) {
            return;
        }
        mSuggestionActionCallback = callback;
        if (callback == null) {
            if (mSuggestionHighlight != null) {
                mSuggestionHighlight.clear();
            }
            return;
        }
        SuggestionHighlight highlight = ensureSuggestionHighlight();
        // Asked afresh, so this callback offers the actions for what's already in view.
        highlight.clear();
        highlight.onSuggestionsChanged(mSuggestionTracker.getSuggestions());
    }

    /** The suggestion highlight, over the preview, made on first use. */
    @NonNull
    private SuggestionHighlight ensureSuggestionHighlight() {
        if (mSuggestionHighlight == null) {
            mSuggestionHighlight = new SuggestionHighlight(getContext());
            mSuggestionHighlight.setHost(new SuggestionHighlight.Host() {
                @Override
                public void onCreateSuggestionActions(@NonNull Suggestion suggestion,
                        @NonNull Menu menu) {
                    SuggestionActionCallback callback = mSuggestionActionCallback;
                    if (callback != null) {
                        callback.onCreateSuggestionActions(suggestion, menu);
                    }
                }

                @Override
                public void onSuggestionActionClicked(@NonNull Suggestion suggestion,
                        @NonNull MenuItem item) {
                    SuggestionActionCallback callback = mSuggestionActionCallback;
                    if (callback != null && callback.onSuggestionActionClicked(suggestion, item)) {
                        return;
                    }
                    PendingIntent system = mSuggestionHighlight == null ? null
                            : mSuggestionHighlight.systemIntentFor(item);
                    if (system != null && Build.VERSION.SDK_INT >= 28) {
                        SystemTextActions.send(getContext(), system);
                        return;
                    }
                    startItemIntent(item);
                }
            });
            addView(mSuggestionHighlight);
        }
        return mSuggestionHighlight;
    }

    /** Starts a pressed action's intent, as an unhandled menu item's is, if it has one. */
    private void startItemIntent(@NonNull MenuItem item) {
        Intent intent = item.getIntent();
        if (intent == null) {
            return;
        }
        try {
            getContext().startActivity(intent);
        } catch (ActivityNotFoundException | SecurityException e) {
            Log.w(TAG, "Nothing could open the action " + item.getTitle(), e);
        }
    }

    /** The detections asked for that this device can make. */
    @Suggestion.Kind
    private static int supportedDetections(@Suggestion.Kind int detections) {
        int supported = detections
                & (Suggestion.BARCODE | Suggestion.DOCUMENT | Suggestion.TEXT);
        if (Build.VERSION.SDK_INT < 21 || !BarcodeScanner.isAvailable()) {
            supported &= ~Suggestion.BARCODE;
        }
        if (Build.VERSION.SDK_INT < 21 || detectionScript() == NO_SCRIPT) {
            supported &= ~Suggestion.TEXT;
        }
        return supported;
    }

    /**
     * The script detections read text in: Latin, where the app has its model, or else the first
     * whose model it has, since each reads Latin script too. {@link #NO_SCRIPT} where it has none.
     */
    private static int detectionScript() {
        int[] scripts = {TextRecognizer.SCRIPT_LATIN, TextRecognizer.SCRIPT_CHINESE,
                TextRecognizer.SCRIPT_DEVANAGARI, TextRecognizer.SCRIPT_JAPANESE,
                TextRecognizer.SCRIPT_KOREAN};
        for (int script : scripts) {
            if (TextRecognizer.isAvailable(script)) {
                return script;
            }
        }
        return NO_SCRIPT;
    }

    /**
     * Starts framing analysis if detections are asked for, the camera is open, no photo mode is
     * on and nothing else reads its frames, or stops it if not.
     */
    @MainThread
    void updateDetections() {
        int detections = supportedDetections(mDetections);
        boolean wanted = detections != 0 && isOpen() && !isReadingFrames()
                && mPanoramaFrames == null && !mReplacingBackground && mFaceMask == null
                && !mSubjectTracking.isReadingFrames() && !mCameraModule.isPhotoModeOn();
        if (!wanted) {
            stopDetections();
            return;
        }
        if (mFramingAnalysis != null) {
            return;
        }
        FramingAnalysis analysis = new FramingAnalysis(this, mCameraModule, detections,
                (detections & Suggestion.BARCODE) != 0 ? newCodeReader() : null,
                (detections & Suggestion.TEXT) != 0 ? createTextReader() : null,
                this::onFramingAnalyzed);
        if (analysis.start()) {
            mFramingAnalysis = analysis;
        } else {
            analysis.stop();
            Log.w(TAG, "The " + getBackend() + " backend has no frames to look at");
        }
    }

    /** Stops framing analysis for something about to take the camera's frames. */
    @MainThread
    void suspendDetections() {
        stopDetections();
    }

    /** Stops framing analysis and forgets what it found, telling the listeners. */
    @MainThread
    private void stopDetections() {
        FramingAnalysis analysis = mFramingAnalysis;
        mFramingAnalysis = null;
        if (analysis != null) {
            analysis.stop();
        }
        forgetSuggestions();
    }

    /** Forgets what is in view, as when the lens changes, telling the listeners if anything was. */
    @MainThread
    private void forgetSuggestions() {
        FramingAnalysis analysis = mFramingAnalysis;
        if (analysis != null) {
            // Text read through one lens is not in the other's view.
            analysis.forgetText();
        }
        if (mSuggestionTracker.clear()) {
            notifySuggestions();
        }
    }

    /** Takes a frame's findings, and tells the listeners if what's in view changed. */
    @MainThread
    private void onFramingAnalyzed(@NonNull List<FramingAnalysis.Finding> findings) {
        if (mSuggestionTracker.update(findings, Math.min(getWidth(), getHeight()))) {
            notifySuggestions();
        }
    }

    @MainThread
    private void notifySuggestions() {
        List<Suggestion> suggestions = mSuggestionTracker.getSuggestions();
        if (mSuggestionHighlight != null && mSuggestionActionCallback != null) {
            mSuggestionHighlight.onSuggestionsChanged(suggestions);
        }
        // A listener may remove itself as it hears.
        for (SuggestionListener listener : new ArrayList<>(mSuggestionListeners)) {
            listener.onSuggestionsChanged(suggestions);
        }
    }

    /** Holds framing analysis off while a capture runs, until released or for this long. */
    @AnyThread
    private void holdDetections(long maxMillis) {
        FramingAnalysis analysis = mFramingAnalysis;
        if (analysis != null) {
            analysis.hold(maxMillis);
        }
    }

    /** Gives back a hold {@link #holdDetections} took. */
    @AnyThread
    private void releaseDetections() {
        FramingAnalysis analysis = mFramingAnalysis;
        if (analysis != null) {
            analysis.release();
        }
    }

    /** ML Kit's code reader, or null where it can't be built. */
    @Nullable
    private static FramingAnalysis.CodeReader newCodeReader() {
        if (Build.VERSION.SDK_INT < 21 || !BarcodeScanner.isAvailable()) {
            return null;
        }
        try {
            return new FramingBarcodes();
        } catch (RuntimeException | LinkageError error) {
            // Building the client is what reaches for the model.
            Log.w(TAG, "Codes cannot be read on this device", error);
            return null;
        }
    }

    /** ML Kit's text reader, or null where it can't be built. */
    @VisibleForTesting
    @MainThread
    @Nullable
    FramingAnalysis.TextReader createTextReader() {
        int script = detectionScript();
        if (Build.VERSION.SDK_INT < 21 || script == NO_SCRIPT) {
            return null;
        }
        try {
            return new FramingText(script);
        } catch (RuntimeException | LinkageError error) {
            // ML Kit was never initialised; the client itself is built off the main thread.
            Log.w(TAG, "Text cannot be read on this device", error);
            return null;
        }
    }

    public interface BarcodeDetectorListener {
        void onBarcodeFound(List<Barcode> barcodes);

        /**
         * Called on the main thread as the barcode highlight chooses a code: the only one in
         * view once it has held still, or the one the user tapped. The code lifts out of the
         * scene and stays up until {@link CameraView#dismissBarcode()}, or a tap beside it.
         * Only called while {@link CameraView#setBarcodeHighlightEnabled} is on.
         */
        @MainThread
        default void onBarcodeChosen(@NonNull Barcode barcode) {}

        /**
         * Called on the main thread as the code {@link #onBarcodeChosen} handed over is put
         * back into the scene: by {@link CameraView#dismissBarcode()}, by a tap beside it, or
         * by turning the highlight off. Whatever the app showed for it can close now.
         */
        @MainThread
        default void onBarcodeDismissed(@NonNull Barcode barcode) {}

        /**
         * Called on the main thread as the barcode highlight chooses a code, after
         * {@link #onBarcodeChosen}, for the actions to offer beside it. Each item added to
         * {@code menu}, in order, grows out of the lifted code as a round button drawn with the
         * item's icon, beside the code as a text selection's toolbar floats beside the
         * selection. Nothing is drawn as text: the item's content description, or else its
         * title, is what accessibility services read out. Items with no icon, hidden items, and
         * any that don't fit in a row across the view are left out; disabled ones show dimmed.
         * Add none, as by default, and the code lifts on its own.
         *
         * <p>The menu can be filled in code or from a menu resource, with a
         * {@link android.view.MenuInflater}. An item's {@code android:iconTint} tints its icon,
         * which is white otherwise.</p>
         */
        @MainThread
        default void onCreateBarcodeActions(@NonNull Barcode barcode, @NonNull Menu menu) {}

        /**
         * Called on the main thread when one of the actions beside the chosen code is pressed.
         * The code stays up until {@link CameraView#dismissBarcode()}, or a tap beside it.
         *
         * @return whether the press was handled. If not, the item's intent, if it has one, is
         *     started, as an unhandled menu item's is.
         */
        @MainThread
        default boolean onBarcodeActionClicked(@NonNull Barcode barcode, @NonNull MenuItem item) {
            return false;
        }
    }

    /**
     * Starts reporting the barcodes the camera can see.
     *
     * @return whether scanning started. False below API 21, while the background is being
     *     replaced or a {@link #setPhotoMode photo mode} is on, when the app does not include ML
     *     Kit's {@code com.google.mlkit:barcode-scanning}, or when its barcode model is not
     *     available on this device.
     * @deprecated Use {@link #setDetections} with {@link Suggestion#BARCODE} and a
     *     {@link SuggestionListener}, which offer each code in view once, with its corners on
     *     this view, without the camera's every frame.
     */
    @Deprecated
    @MainThread
    @RequiresPermission(Manifest.permission.CAMERA)
    public boolean enterBarcodeScanner(BarcodeDetectorListener listener, @Barcode.Format int format, @Barcode.Format int... formats) {
        if (!isOpen()) {
            throw new IllegalStateException("Camera must be open before scanning for barcodes");
        }

        if (mBarcodeScanner != null || mUsingModuleBarcodeScanner) {
            throw new IllegalStateException("Barcode scanner cannot be started twice");
        }
        if (mPanoramaSession != null) {
            throw new IllegalStateException("The camera's frames are going to a panorama");
        }

        if (mReplacingBackground) {
            Log.w(TAG, "Barcodes cannot be scanned while the background is being replaced");
            return false;
        }
        if (isRecognizingText()) {
            Log.w(TAG, "Barcodes cannot be scanned while text is being recognised");
            return false;
        }
        if (mFaceMask != null) {
            Log.w(TAG, "Barcodes cannot be scanned while a face mask is shown");
            return false;
        }

        if (mCameraModule.isPhotoModeOn()) {
            Log.w(TAG, "Barcodes cannot be scanned while a photo mode is on");
            return false;
        }

        if (isInAr()) {
            Log.w(TAG, "Barcodes cannot be scanned while AR is running");
            return false;
        }

        if (Build.VERSION.SDK_INT < 21 || !BarcodeScanner.isAvailable()) {
            Log.w(TAG, "Barcode scanning needs API 21 and ML Kit's barcode-scanning library");
            return false;
        }

        if (postedToMainThread("enterBarcodeScanner",
                () -> enterBarcodeScanner(listener, format, formats))) {
            return true;
        }
        // The scanner takes the frames tracking and framing analysis were reading.
        mSubjectTracking.release();
        suspendDetections();
        if (mBarcodeFeed == null) {
            mBarcodeFeed = new BarcodeHighlight.Feed(mHandler);
            mBarcodeFeed.attach(mBarcodeHighlightEnabled ? mBarcodeHighlight : null);
        }
        // Every backend's scanner hands its frames to the highlight through this listener.
        BarcodeDetectorListener scanning = new BarcodeHighlight.Scanning(listener, mBarcodeFeed);
        mUsingModuleBarcodeScanner = mCameraModule.startBarcodeScanner(scanning, format, formats);
        if (mUsingModuleBarcodeScanner) {
            mBarcodeListener = listener;
            return true;
        }
        if (!mCameraModule.isFrameAnalysisSupported()) {
            // The shared scanner reads frames from a surface, which this camera can only paint.
            Log.w(TAG, "The " + getBackend() + " backend cannot scan barcodes on this device");
            updateDetections();
            return false;
        }
        try {
            mBarcodeScanner = new BarcodeScanner(
                    mCameraModule.getCanvas(), this, scanning, format, formats);
        } catch (RuntimeException | LinkageError error) {
            // Building the client is what reaches for the model, and it throws rather than
            // returning anything when ML Kit was never initialised.
            Log.w(TAG, "Barcode scanning is unavailable on this device", error);
            mBarcodeScanner = null;
            updateDetections();
            return false;
        }
        mBarcodeScanner.start();
        mBarcodeListener = listener;
        return true;
    }

    /** Told what text the camera can see, as often as the model keeps up. */
    public interface TextRecognitionListener {
        /**
         * The text in the newest frame read, with its corners in this view's coordinates, so it
         * can be drawn over the preview or handed to a {@link
         * com.xlythe.view.camera.text.TextSelectionView} laid over it. Empty when there is none.
         * Called on the main thread.
         */
        @MainThread
        void onTextRecognized(@NonNull RecognizedText text);
    }

    /**
     * Starts recognising the text the camera can see, on the device, until
     * {@link #exitTextRecognizer()}.
     *
     * @param script which model to read with. Each is an optional dependency the app includes:
     *     see {@link TextRecognizer}.
     * @return whether recognition started. False below API 21, while the background is being
     *     replaced, barcodes are being scanned or a face mask is shown, when the app does not
     *     include the script's model, or when the model is not available on this device.
     * @throws IllegalStateException if the camera is not open, text is already being recognised,
     *     or the camera's frames are going to a panorama
     */
    @MainThread
    @RequiresPermission(Manifest.permission.CAMERA)
    public boolean enterTextRecognizer(@NonNull TextRecognitionListener listener,
            @TextRecognizer.Script int script) {
        if (!isOpen()) {
            throw new IllegalStateException("Camera must be open before recognising text");
        }
        if (isRecognizingText()) {
            throw new IllegalStateException("Text recognition cannot be started twice");
        }
        if (mPanoramaSession != null) {
            throw new IllegalStateException("The camera's frames are going to a panorama");
        }
        if (mReplacingBackground || mBarcodeScanner != null || mUsingModuleBarcodeScanner) {
            Log.w(TAG, "Text cannot be recognised while the frames are being segmented or"
                    + " scanned for barcodes");
            return false;
        }
        if (mFaceMask != null) {
            Log.w(TAG, "Text cannot be recognised while a face mask is shown");
            return false;
        }
        if (Build.VERSION.SDK_INT < 21 || !TextRecognizer.isAvailable(script)) {
            Log.w(TAG, "Text recognition needs API 21 and the script's ML Kit model");
            return false;
        }
        if (postedToMainThread("enterTextRecognizer",
                () -> enterTextRecognizer(listener, script))) {
            return true;
        }
        // The recogniser takes the frames tracking and framing analysis were reading.
        mSubjectTracking.release();
        suspendDetections();
        mUsingModuleTextRecognizer = mCameraModule.startTextRecognizer(listener, script);
        if (mUsingModuleTextRecognizer) {
            return true;
        }
        TextScanner scanner;
        try {
            scanner = new TextScanner(this, listener, script);
        } catch (RuntimeException | LinkageError error) {
            // The scanner throws rather than returning anything when ML Kit was never
            // initialised. It builds the client itself off the main thread.
            Log.w(TAG, "Text recognition is unavailable on this device", error);
            updateDetections();
            return false;
        }
        if (mCameraModule.isFrameAnalysisSupported()) {
            scanner.startFrames(mCameraModule.getCanvas());
        } else if (!scanner.startPreviewFrames(mCameraModule)) {
            // The original camera API hands its frames over directly, as a sweep reads them.
            Log.w(TAG, "The " + getBackend() + " backend cannot hand frames to a recogniser");
            scanner.stop();
            updateDetections();
            return false;
        }
        mTextScanner = scanner;
        return true;
    }

    /** Stops recognising text. */
    @MainThread
    public void exitTextRecognizer() {
        if (postedToMainThread("exitTextRecognizer", () -> exitTextRecognizer())) {
            return;
        }
        if (Build.VERSION.SDK_INT >= 21 && mTextScanner != null) {
            mTextScanner.stop();
            mTextScanner = null;
        }
        if (mUsingModuleTextRecognizer) {
            mCameraModule.stopTextRecognizer();
            mUsingModuleTextRecognizer = false;
        }
        updateDetections();
    }

    /** Whether text is being recognised. */
    @MainThread
    public boolean isRecognizingText() {
        return mTextScanner != null || mUsingModuleTextRecognizer;
    }

    /** Receives which parts of each frame are the subject, as often as the segmenter manages. */
    @RestrictTo(RestrictTo.Scope.LIBRARY)
    public interface SegmentationListener {
        void onSegmentation(@NonNull SegmentationMask mask);
    }

    /**
     * Segments the subject out of each frame and draws it over the replacer's background, in the
     * preview, the recording and the pictures, until {@link #exitBackgroundReplacement()} - across
     * a lens switch and the camera closing and opening again. The replacer becomes the frame
     * renderer, in place of any other.
     *
     * <p>To use a segmentation model of your own, set a {@link BackgroundReplacer} with
     * {@link #setFrameRenderer} and hand it masks with {@link BackgroundReplacer#setMask}
     * instead.</p>
     *
     * @return whether it started. Returns false, changing nothing, while
     *     {@link #startFrameAnalysis frame analysis}, the barcode scanner or text recognition is
     *     running, since it reads the same frames, and while a {@link #setPhotoMode photo mode} is
     *     on. False also where frames cannot be drawn, which
     *     {@link #isFrameEffectSupported()} says in advance, when the app does not include ML
     *     Kit's {@code com.google.mlkit:segmentation-selfie}, or when its model is not available
     *     on this device.
     * @throws IllegalStateException if the camera is not open
     */
    @MainThread
    @RequiresPermission(Manifest.permission.CAMERA)
    public boolean enterBackgroundReplacement(@NonNull BackgroundReplacer replacer) {
        if (!isOpen()) {
            throw new IllegalStateException(
                    "Camera must be open before replacing the background");
        }
        if (isReadingFrames()) {
            Log.w(TAG, "The background cannot be replaced while frames are being analyzed");
            return false;
        }
        if (mCameraModule.isPhotoModeOn()) {
            Log.w(TAG, "The background cannot be replaced while a photo mode is on");
            return false;
        }
        if (mFaceMask != null) {
            Log.w(TAG, "The background cannot be replaced while a face mask is shown");
            return false;
        }
        if (!isFrameEffectSupported()) {
            Log.w(TAG, "This backend draws no effects, so there is nothing to composite with");
            return false;
        }
        if (postedToMainThread("enterBackgroundReplacement",
                () -> enterBackgroundReplacement(replacer))) {
            return true;
        }
        // The segmenter takes the frames tracking and framing analysis were reading.
        mSubjectTracking.release();
        suspendDetections();
        setFrameRenderer(replacer);
        if (!mCameraModule.startSegmentation(replacer::setMask)) {
            setFrameRenderer(null);
            updateDetections();
            return false;
        }
        mReplacingBackground = true;
        mBackgroundReplacer = replacer;
        // A picture then waits, within a bound, for the mask made at its own moment.
        replacer.setSegmentedByCamera(true);
        return true;
    }

    /**
     * Starts segmenting again for a background replacement the camera closed under.
     *
     * <p>Closing the camera stops the segmenter, while the replacer, being the frame renderer,
     * outlives the close. So the replacement carries on when the camera opens again, as it says
     * it does, rather than drawing whatever mask it last had.</p>
     *
     * <p>Suppressed because we check the camera permission ourselves, and lint cannot follow
     * that check. Opening the camera needed it, so this turns away only one revoked since.</p>
     */
    @SuppressLint("MissingPermission")
    private void resumeBackgroundReplacement() {
        BackgroundReplacer replacer = mBackgroundReplacer;
        if (!mReplacingBackground || replacer == null) {
            return;
        }
        if (!PermissionChecker.hasPermissions(getContext(), Manifest.permission.CAMERA)
                || !mCameraModule.startSegmentation(replacer::setMask)) {
            Log.w(TAG, "The segmenter would not start again, so the background is no longer"
                    + " replaced");
            exitBackgroundReplacement();
        }
    }

    /** Stops replacing the background, and shows the camera's own frames again. */
    @MainThread
    public void exitBackgroundReplacement() {
        if (postedToMainThread("exitBackgroundReplacement", () -> exitBackgroundReplacement())) {
            return;
        }
        if (!mReplacingBackground) {
            return;
        }
        mReplacingBackground = false;
        BackgroundReplacer replacer = mBackgroundReplacer;
        if (replacer != null) {
            replacer.setSegmentedByCamera(false);
        }
        mBackgroundReplacer = null;
        mCameraModule.stopSegmentation();
        setFrameRenderer(null);
        updateDetections();
    }

    /** Whether a background is currently being replaced. */
    @MainThread
    public boolean isReplacingBackground() {
        return mReplacingBackground;
    }

    /**
     * Paints the mask's texture onto every face the camera sees, in the preview, the recording
     * and the pictures, across a lens switch and the camera closing and opening again, or stops
     * painting it when the mask is null. A mask becomes the frame renderer, in place of any
     * other, and replaces a mask already shown; with null the camera's own frames show again.
     *
     * <p>Faces are found by MediaPipe's face landmarker, which the app adds along with its model;
     * see {@link FaceMask}. The model takes a moment to load, which it does off the main thread:
     * the mask draws the camera's frames meanwhile, and the faces once it finds them. The model
     * stays loaded, the camera open or closed, until the mask is cleared with null. A model that
     * MediaPipe refuses takes the mask off again, which {@link #isShowingFaceMask()} then
     * says.</p>
     *
     * @param mask the mask to paint, or null to clear the one shown
     * @return whether the mask is now as asked: true once null clears it. Returns false,
     *     changing nothing, while {@link #startFrameAnalysis frame analysis}, the barcode scanner,
     *     text recognition, a sweep or a background replacement is running, since they read the
     *     same frames, and while a {@link #setPhotoMode photo mode} is on. False also where frames
     *     cannot be drawn, which
     *     {@link #isFrameEffectSupported()} says in advance; below API 24; when the app does not
     *     include MediaPipe's {@code com.google.mediapipe:tasks-vision}; and when the mask's model
     *     is missing.
     * @throws IllegalStateException if a mask is given while the camera is not open
     */
    @MainThread
    @RequiresPermission(Manifest.permission.CAMERA)
    public boolean applyFaceMask(@Nullable FaceMask mask) {
        if (mask == null) {
            if (!postedToMainThread("applyFaceMask", () -> applyFaceMask(null))) {
                clearFaceMask();
            }
            return true;
        }
        if (!isOpen()) {
            throw new IllegalStateException("Camera must be open before showing a face mask");
        }
        if (isReadingFrames() || mReplacingBackground) {
            Log.w(TAG, "A face mask cannot be shown while frames are being analyzed");
            return false;
        }
        if (mCameraModule.isPhotoModeOn()) {
            Log.w(TAG, "A face mask cannot be shown while a photo mode is on");
            return false;
        }
        if (!isFrameEffectSupported()) {
            Log.w(TAG, "This backend draws no effects, so there is nothing to draw a mask with");
            return false;
        }
        if (Build.VERSION.SDK_INT < 21 || !FaceTracker.isAvailable()) {
            Log.w(TAG, "Face masks need API 24 and MediaPipe's tasks-vision library");
            return false;
        }
        if (!hasFaceModel(mask)) {
            Log.w(TAG, "The face mask's model is missing");
            return false;
        }
        if (postedToMainThread("applyFaceMask", () -> applyFaceMask(mask))) {
            return true;
        }
        takeOffFaceMask();
        // The face tracker takes the frames tracking and framing analysis were reading.
        mSubjectTracking.release();
        suspendDetections();
        setFrameRenderer(mask);
        mFaceMask = mask;
        // Comes and goes in the library's motion, which the system's animation scale times.
        mask.setDurationScale(Motion.durationScale(getContext()));
        int generation = ++mFaceMaskGeneration;
        loadInBackground(() -> loadFaceTracker(mask, generation));
        return true;
    }

    /**
     * Whether the mask's model is there, which is quick to ask, where reading it is too slow for
     * the main thread.
     */
    private boolean hasFaceModel(@NonNull FaceMask mask) {
        File file = mask.getModelFile();
        if (file != null) {
            return file.isFile();
        }
        String asset = mask.getModelAsset();
        try (InputStream ignored = getContext().getAssets().open(
                asset == null ? FaceMask.DEFAULT_MODEL_ASSET : asset)) {
            return true;
        } catch (IOException missing) {
            return false;
        }
    }

    /** Runs a model's load on a thread of its own. */
    @VisibleForTesting
    void loadInBackground(@NonNull Runnable load) {
        new Thread(load, "CameraView-FaceModel").start();
    }

    /**
     * Loads the mask's model, then hands the tracker to the main thread. A model taken off just
     * before is released first, so a mask put back on at once never loads its model beside the
     * last one, nor races its teardown.
     */
    @WorkerThread
    @RequiresPermission(Manifest.permission.CAMERA)
    private void loadFaceTracker(@NonNull FaceMask mask, int generation) {
        try {
            if (!ModelReleases.awaitReleased(FACE_MODEL_RELEASE_WAIT_MILLIS,
                    TimeUnit.MILLISECONDS)) {
                Log.w(TAG, "The last face model is still being released; loading the next");
            }
        } catch (InterruptedException error) {
            Thread.currentThread().interrupt();
        }
        FaceTracker tracker = Build.VERSION.SDK_INT >= 21 ? createFaceTracker(mask) : null;
        mHandler.post(() -> onFaceTrackerLoaded(generation, tracker));
    }

    /**
     * Starts the tracker a mask's model loaded into, or releases it if the mask has since been
     * taken off or replaced. A model that would not load takes the mask off.
     */
    @MainThread
    @RequiresPermission(Manifest.permission.CAMERA)
    private void onFaceTrackerLoaded(int generation, @Nullable FaceTracker tracker) {
        if (generation != mFaceMaskGeneration) {
            if (Build.VERSION.SDK_INT >= 21 && tracker != null) {
                tracker.close();
            }
            return;
        }
        if (tracker == null) {
            Log.w(TAG, "The face model would not load, so the face mask is taken off");
            clearFaceMask();
            return;
        }
        mFaceTracker = tracker;
        // A camera closed meanwhile hands the tracker frames once it opens again.
        if (!mCameraModule.startFaceTracking(tracker)) {
            Log.w(TAG, "The face tracker would not start, so the face mask is taken off");
            clearFaceMask();
            return;
        }
        // A picture then waits, within a bound, for the faces found at its own moment.
        FaceMask mask = mFaceMask;
        if (mask != null) {
            mask.setTrackedByCamera(true);
        }
    }

    /**
     * Loads the mask's model into a tracker that hands it each frame's faces, or returns null,
     * logged, when MediaPipe or the model is missing.
     */
    @VisibleForTesting
    @RequiresApi(21)
    @Nullable
    FaceTracker createFaceTracker(@NonNull FaceMask mask) {
        return FaceTracker.create(getContext(), mask, true /* video */, mask::setFaces);
    }

    /** Stops showing the face mask, if one is shown, and shows the camera's own frames again. */
    private void clearFaceMask() {
        if (takeOffFaceMask()) {
            updateDetections();
        }
    }

    /**
     * Stops showing the face mask and finding faces, leaving the frames to whatever takes them
     * next.
     *
     * @return whether a mask was shown
     */
    private boolean takeOffFaceMask() {
        FaceMask mask = mFaceMask;
        if (mask == null) {
            return false;
        }
        mFaceMask = null;
        mFaceMaskGeneration++;
        mCameraModule.stopFaceTracking();
        closeFaceTracker();
        mask.setTrackedByCamera(false);
        setFrameRenderer(null);
        return true;
    }

    /** Whether a face mask is on, its model loaded or still loading. */
    @MainThread
    public boolean isShowingFaceMask() {
        return mFaceMask != null;
    }

    /**
     * Releases the face model, which the camera has stopped handing frames to. The release runs
     * on a thread of its own, so the camera's own frames show again at once.
     */
    private void closeFaceTracker() {
        FaceTracker tracker = mFaceTracker;
        mFaceTracker = null;
        if (Build.VERSION.SDK_INT >= 21 && tracker != null) {
            tracker.close();
        }
    }

    /** Whether frame analysis, the barcode scanner, text recognition or a sweep reads frames. */
    boolean isReadingFrames() {
        return mFrameStream != null || mBarcodeScanner != null || mUsingModuleBarcodeScanner
                || isRecognizingText() || mPanoramaSession != null;
    }

    @MainThread
    public void exitBarcodeScanner() {
        if (postedToMainThread("exitBarcodeScanner", () -> exitBarcodeScanner())) {
            return;
        }
        if (Build.VERSION.SDK_INT >= 21 && mBarcodeScanner != null) {
            mBarcodeScanner.stop();
            mBarcodeScanner = null;
        }
        if (mUsingModuleBarcodeScanner) {
            mCameraModule.stopBarcodeScanner();
            mUsingModuleBarcodeScanner = false;
        }
        if (mBarcodeHighlight != null) {
            mBarcodeHighlight.scannerStopped();
        }
        // A code still lifted is the app's until it is put back, which the listener hears of.
        if (mBarcodeHighlight == null || !mBarcodeHighlight.isHolding()) {
            mBarcodeListener = null;
        }
        updateDetections();
    }

    /**
     * Highlights the codes the barcode scanner finds, in the library's own look, and lifts the
     * one chosen out of the scene. Off by default.
     *
     * <p>Brackets of light settle on each code's corners and follow it. The only code in view
     * is chosen once it has held still; with several, the one the user taps is. The chosen
     * code's pixels, cut from the frame it was found in and squared up, float enlarged above
     * the dimmed preview, and {@link BarcodeDetectorListener#onBarcodeChosen} is called. It
     * stays there until {@link #dismissBarcode()}, or until the user taps beside it, and
     * {@link BarcodeDetectorListener#onBarcodeDismissed} is called as it goes back.</p>
     *
     * <p>Actions the app offers for the chosen code, through
     * {@link BarcodeDetectorListener#onCreateBarcodeActions}, grow out of it as round buttons
     * drawn with their icons, beside it where there is room, and go back into it with it.</p>
     *
     * <p>Colours come from the theme's {@code colorControlActivated}, and the system's animator
     * duration scale sets the pace; with animations off, each step shows at once.</p>
     */
    @MainThread
    public void setBarcodeHighlightEnabled(boolean enabled) {
        mBarcodeHighlightEnabled = enabled;
        if (enabled) {
            ensureBarcodeHighlight().setHighlighting(true);
        } else if (mBarcodeHighlight != null) {
            mBarcodeHighlight.setHighlighting(false);
        }
        if (mBarcodeFeed != null) {
            mBarcodeFeed.attach(enabled ? mBarcodeHighlight : null);
        }
    }

    /** Returns whether found codes are highlighted. */
    @MainThread
    public boolean isBarcodeHighlightEnabled() {
        return mBarcodeHighlightEnabled;
    }

    /**
     * Puts the code the barcode highlight lifted back where it sits in the scene, and lifts the
     * dim from the preview. Does nothing if no code is lifted.
     */
    @MainThread
    public void dismissBarcode() {
        if (mBarcodeHighlight != null) {
            mBarcodeHighlight.dismiss();
        }
    }

    /** The barcode highlight, over everything else in the view, made on first use. */
    @NonNull
    private BarcodeHighlight ensureBarcodeHighlight() {
        if (mBarcodeHighlight == null) {
            mBarcodeHighlight = new BarcodeHighlight(getContext());
            mBarcodeHighlight.setHost(new BarcodeHighlight.Host() {
                @Override
                public int getDisplayRotation() {
                    return CameraView.this.getDisplayRotation();
                }

                @Override
                public void onBarcodeChosen(@NonNull Barcode barcode) {
                    BarcodeDetectorListener listener = mBarcodeListener;
                    if (listener != null) {
                        listener.onBarcodeChosen(barcode);
                    }
                }

                @Override
                public void onBarcodeDismissed(@NonNull Barcode barcode) {
                    BarcodeDetectorListener listener = mBarcodeListener;
                    if (mBarcodeScanner == null && !mUsingModuleBarcodeScanner) {
                        // The scanner stopped while the code was up; that was the last word.
                        mBarcodeListener = null;
                    }
                    if (listener != null) {
                        listener.onBarcodeDismissed(barcode);
                    }
                }

                @Override
                public void onCreateBarcodeActions(@NonNull Barcode barcode, @NonNull Menu menu) {
                    BarcodeDetectorListener listener = mBarcodeListener;
                    if (listener != null) {
                        listener.onCreateBarcodeActions(barcode, menu);
                    }
                }

                @Override
                public void onBarcodeActionClicked(@NonNull Barcode barcode,
                        @NonNull MenuItem item) {
                    BarcodeDetectorListener listener = mBarcodeListener;
                    if (listener != null && listener.onBarcodeActionClicked(barcode, item)) {
                        return;
                    }
                    startItemIntent(item);
                }
            });
            addView(mBarcodeHighlight);
        }
        return mBarcodeHighlight;
    }

    /**
     * Hands every camera frame to an analyzer, for detection the library does not do itself.
     *
     * <p>The analyzer is called on a background thread with the most recent frame, so one that
     * takes longer than a frame interval drops frames instead of falling behind. Each frame says
     * how to turn it upright and where its pixels land on this view, which is what an overlay
     * drawn over the preview needs.</p>
     *
     * <p>This runs alongside the preview and recording, and stays attached across a lens switch.
     * Call {@link #stopFrameAnalysis()} to let the camera give the buffers back.</p>
     *
     * <p>Started during a recording, the recording goes on into the same file and the frames come
     * while it runs. Where the camera is set up again for them, that can leave a gap in the
     * recording about as long as a lens switch does, and a camera that can't hold a still beside
     * them stops taking pictures until the recording ends, which
     * {@link #isSnapshotWhileRecordingSupported} then says. Beside a slow-motion or HDR recording,
     * which can't be carried on that way, the frames start once the recording ends, as they may
     * where OpenGL doesn't run.</p>
     *
     * @return whether analysis started. False on a camera that cannot produce frames to read,
     *     or not in the format asked for, while the background is being replaced, and while a
     *     {@link #setPhotoMode photo mode} is on.
     * @throws IllegalStateException if the camera is not open, or analysis is already running
     */
    @MainThread
    @RequiresPermission(Manifest.permission.CAMERA)
    public boolean startFrameAnalysis(@NonNull FrameStream.Analyzer analyzer) {
        return startFrameAnalysis(analyzer, new FrameStream.Params());
    }

    /**
     * {@link #startFrameAnalysis(FrameStream.Analyzer)} with a say over the frames themselves.
     *
     * @see FrameStream.Params#setMaxSize
     */
    @MainThread
    @RequiresPermission(Manifest.permission.CAMERA)
    public boolean startFrameAnalysis(
            @NonNull FrameStream.Analyzer analyzer, @NonNull FrameStream.Params params) {
        if (!isOpen()) {
            throw new IllegalStateException("Camera must be open before analyzing frames");
        }
        if (mFrameStream != null) {
            throw new IllegalStateException("Frame analysis cannot be started twice");
        }
        if (mPanoramaSession != null) {
            throw new IllegalStateException("The camera's frames are going to a panorama");
        }
        if (mReplacingBackground) {
            Log.w(TAG, "Frames cannot be analyzed while the background is being replaced");
            return false;
        }
        if (mCameraModule.isPhotoModeOn()) {
            Log.w(TAG, "Frames cannot be analyzed while a photo mode is on");
            return false;
        }
        if (mFaceMask != null) {
            Log.w(TAG, "Frames cannot be analyzed while a face mask is shown");
            return false;
        }
        if (!mCameraModule.isFrameStreamSupported(params)) {
            Log.w(TAG, "The " + getBackend() + " backend cannot analyze frames");
            return false;
        }
        if (postedToMainThread("startFrameAnalysis", () -> startFrameAnalysis(analyzer, params))) {
            return true;
        }
        // The app's analyzer takes the frames tracking and framing analysis were reading.
        mSubjectTracking.release();
        suspendDetections();
        mFrameStream = new FrameStream(mCameraModule.getCanvas(), this, params, analyzer);
        mFrameStream.start();
        return true;
    }

    /**
     * How well AR is following the phone through the room. Every state but {@link #TRACKING} is a
     * moment where anchors, the view matrix and the depth are not current, and the reason is
     * there to tell someone what to do about it.
     */
    public enum ArTracking {
        /** The frame's view matrix, its depth and every anchor are current. */
        TRACKING,
        /** Starting or recovering, which takes a moment of moving the phone slowly. */
        INITIALIZING,
        /** Too dark to see the room by. */
        INSUFFICIENT_LIGHT,
        /** Moving too fast to follow. */
        EXCESSIVE_MOTION,
        /** Pointed at something too plain to follow, such as a blank wall or the floor up close. */
        INSUFFICIENT_FEATURES,
        /**
         * AR has ended without {@link #exitAr()}: it could not start, or lost the camera. The
         * camera the app chose is back, open if the camera was open.
         */
        STOPPED
    }

    /** Hears how AR is tracking. */
    public interface ArListener {
        /**
         * Called on the main thread whenever tracking changes, starting soon after the camera
         * opens.
         */
        void onArTrackingChanged(@NonNull ArTracking tracking);
    }

    /**
     * Whether {@link #enterAr} can run here, now.
     *
     * <p>AR needs Android 7.0, a phone Google supports for AR with Google Play Services for AR
     * installed, the app's own {@code com.google.ar:core} dependency, and the
     * {@code com.google.ar.core} meta-data in the app's manifest. Never blocks: the first answer
     * after the app starts can be false while the phone is still being checked, so ask again
     * when it matters. A phone can also pass every check and still have a camera AR cannot use,
     * which {@link #enterAr} finds out; from then on this is false.</p>
     */
    @MainThread
    public boolean isArSupported() {
        return ArSupport.availability(getContext()) == ArSupport.READY;
    }

    /**
     * Runs the camera with AR following the phone through the room, until {@link #exitAr()}.
     *
     * <p>Every {@link com.xlythe.view.camera.gl.GlFrame} a {@link #setFrameRenderer frame
     * renderer} draws then carries the view matrix that brings the room into the camera's space,
     * beside its projection, and on a phone that measures depth, how far away the scene is - so
     * something drawn in the room stays where it was put and passes behind what stands in front
     * of it. {@link #addArAnchor} finds places in the room to draw at. Pictures are drawn as the
     * preview shows them, at the preview's resolution, with whatever the renderer draws.</p>
     *
     * <p>AR uses the back camera and reopens it. While it runs the camera does not record (slow
     * motion included), stream, analyze or scan frames, replace the background, zoom, light its
     * flash or torch, compensate exposure, focus on a tapped point, report faces, steady
     * the picture, brighten it in low light or switch lenses; it takes JPEG pictures in sRGB
     * only, and a {@link #setCameraTextureProvider texture provider} is set aside. Each of these
     * reports itself unsupported, and comes back when AR ends.</p>
     *
     * @return whether AR is starting. False, changing nothing, where it cannot run here, while
     *     recording, analyzing frames, scanning barcodes or replacing the background.
     * @throws IllegalStateException if AR is already running
     */
    @MainThread
    @RequiresPermission(Manifest.permission.CAMERA)
    public boolean enterAr(@NonNull ArListener listener) {
        if (mModuleOutsideAr != null) {
            throw new IllegalStateException("AR cannot be entered twice");
        }
        if (isRecording() || isReadingFrames() || mReplacingBackground) {
            Log.w(TAG, "AR cannot start while frames are recorded, read or composited");
            return false;
        }
        ICameraModule ar = sArModuleFactory.create(this);
        if (ar == null) {
            return false;
        }
        mArListener = listener;
        mArTracking = ArTracking.INITIALIZING;
        mModuleOutsideAr = mCameraModule;
        ar.setArFrameListener(mArFrameListener);
        // Not while the camera the app chose is still opening: that open would go ahead after
        // AR had opened the camera, and take it back from AR.
        mArModuleWaiting = ar;
        Runnable takeover = new Runnable() {
            @Override
            public void run() {
                if (mArTakeover != this) {
                    return;
                }
                mArTakeover = null;
                mArModuleWaiting = null;
                switchModule(ar);
            }
        };
        mArTakeover = takeover;
        mCameraModule.whenCameraSettled(takeover);
        return true;
    }

    /** AR's camera, whether it has taken over yet or not. Main thread, in AR only. */
    @NonNull
    private ICameraModule arModule() {
        ICameraModule waiting = mArModuleWaiting;
        return waiting != null ? waiting : mCameraModule;
    }

    /** Makes the camera module AR runs on. */
    @VisibleForTesting
    interface ArModuleFactory {
        /** Returns the module, or null where AR cannot run here. */
        @Nullable
        ICameraModule create(@NonNull CameraView view);
    }

    /** Makes AR's camera module, which a test replaces with one that needs no ARCore. */
    @VisibleForTesting
    static ArModuleFactory sArModuleFactory = CameraView::createArModule;

    /** A module sharing the camera with ARCore, or null where it cannot run here. */
    @Nullable
    private static ICameraModule createArModule(@NonNull CameraView view) {
        int availability = ArSupport.availability(view.getContext());
        if (Build.VERSION.SDK_INT < 24 || availability == ArSupport.UNSUPPORTED
                || availability == ArSupport.NOT_INSTALLED) {
            Log.w(TAG, "AR is unavailable here");
            return null;
        }
        try {
            return ArCameraModule.create(view);
        } catch (RuntimeException | LinkageError error) {
            // ARCore's classes are there, as checked, but not the version this library expects.
            Log.w(TAG, "AR is unavailable", error);
            return null;
        }
    }

    /** Makes the camera2 module a recording is handed to, which a test replaces. */
    @VisibleForTesting
    static RouteModuleFactory sRouteModuleFactory = CameraView::createRouteModule;

    /** A camera2 module, or null below API 21, where there's none. */
    @Nullable
    private static ICameraModule createRouteModule(@NonNull CameraView view) {
        return Build.VERSION.SDK_INT >= 21 ? new Camera2Module(view) : null;
    }

    /** Makes the module a backend hands recordings it can't make to. */
    @VisibleForTesting
    interface RouteModuleFactory {
        /** A camera2 module for [view], or null where there's none. */
        @Nullable
        ICameraModule create(@NonNull CameraView view);
    }

    /**
     * Hands the camera to the camera2 backend while what's set asks for a recording the chosen
     * backend can't make and camera2 can - slow motion or log on CameraX - carrying every setting
     * across, and back once it's set back. The app sees one camera throughout.
     */
    @UiThread
    private void updateCamera2Route() {
        if (mModuleOutsideRoute == null) {
            ICameraModule routed = mModuleOutsideAr == null && mCameraModule.wantsCamera2Route()
                    ? sRouteModuleFactory.create(this) : null;
            if (routed != null) {
                routed.setLensFacing(mCameraModule.getLensFacing());
                mModuleOutsideRoute = mCameraModule;
                switchRoute(routed);
            }
            return;
        }
        if (mCameraModule.getSlowMotionFrameRate() > 0
                || mCameraModule.getDynamicRange() == DynamicRange.LOG) {
            return;
        }
        ICameraModule outside = mModuleOutsideRoute;
        ICameraModule routed = mCameraModule;
        mModuleOutsideRoute = null;
        switchRoute(outside);
        routed.release();
    }

    /**
     * Switches modules for a route, noting a camera that reopens so that a recording asked for
     * meanwhile starts once it's open rather than failing on a camera that isn't yet.
     */
    @UiThread
    private void switchRoute(@NonNull ICameraModule next) {
        switchModule(next);
        Status status = getStatus();
        mRouteOpening = status == Status.OPENING || status == Status.WAITING_FOR_SURFACE;
    }

    /** Fails the recording held for a route's reopen, if there is one. */
    @UiThread
    private void failRecordingAfterRoute() {
        File held = mRouteRecordingFile;
        if (held == null) {
            return;
        }
        OnCaptureResultListener listener = mRouteRecordingListener;
        mRouteRecordingFile = null;
        mRouteRecordingListener = null;
        fail(new CaptureRequests.Request(held, listener),
                new CameraError.Cancelled("The camera closed before the recording could start"));
        if (getOnVideoCapturedListener() != null) {
            getOnVideoCapturedListener().onFailure();
        }
    }

    /** Ends AR and gives the camera back to the one the app chose, reopening it if it was open. */
    @MainThread
    public void exitAr() {
        ICameraModule outside = mModuleOutsideAr;
        if (outside == null) {
            return;
        }
        ICameraModule waiting = mArModuleWaiting;
        Runnable takeover = mArTakeover;
        mModuleOutsideAr = null;
        mArModuleWaiting = null;
        mArTakeover = null;
        mArListener = null;
        mArTracking = null;
        if (waiting != null) {
            // AR never took the camera over, so the camera the app chose still has it.
            if (takeover != null) {
                outside.cancelWhenCameraSettled(takeover);
            }
            waiting.setArFrameListener(null);
            waiting.release();
            return;
        }
        ICameraModule ar = mCameraModule;
        ar.setArFrameListener(null);
        switchModule(outside);
        ar.release();
    }

    /** Whether AR is running the camera. */
    @MainThread
    public boolean isInAr() {
        return mModuleOutsideAr != null;
    }

    /** How AR last said it was tracking, as its listener heard, or null outside AR. */
    @MainThread
    @Nullable
    public ArTracking getArTracking() {
        return mArTracking;
    }

    /**
     * Whether AR measures how far away the scene is here, which is what lets a real object hide
     * something drawn behind it. False outside AR. The phone has to move a little before the
     * first measurement, so frames can be without depth for a moment.
     *
     * @see com.xlythe.view.camera.gl.GlFrame#getDepthTextureName()
     */
    @MainThread
    public boolean isArDepthSupported() {
        return mModuleOutsideAr != null && arModule().isArDepthSupported();
    }

    /**
     * Places an anchor on the first surface AR finds under a point of this view: a floor, a wall
     * or a table it has seen, or anything it has measured the depth of.
     *
     * <p>Waits up to half a second on the main thread for the next frame, which is where the
     * surfaces are looked for.</p>
     *
     * @param x in pixels from the left of this view
     * @param y in pixels from the top of this view
     * @return the anchor, or null outside AR, while it is not {@link ArTracking#TRACKING
     *     tracking}, and where nothing is under the point
     */
    @MainThread
    @Nullable
    public ArAnchor addArAnchor(float x, float y) {
        return mCameraModule.addArAnchor(x, y);
    }

    /**
     * Hears each frame AR follows, on AR's render thread, from the next AR on and the current
     * one, or nobody for null: for the shared Compose API's AR session.
     */
    @RestrictTo(RestrictTo.Scope.LIBRARY_GROUP)
    @MainThread
    public void setArFrameListener(@Nullable ArFrameData.Listener listener) {
        mArFrameListener = listener;
        if (mModuleOutsideAr != null) {
            arModule().setArFrameListener(listener);
        }
    }

    /**
     * Whether the camera is being handed from one backend's camera to another's, as AR takes it
     * over or gives it back, so a close heard now is part of the change of hands and the camera
     * opens again by itself: for the shared Compose API's session, which takes any other close
     * for an interruption.
     */
    @RestrictTo(RestrictTo.Scope.LIBRARY_GROUP)
    @MainThread
    public boolean isSwitchingCameraModules() {
        return mSwitchingModules;
    }

    /**
     * The surface AR finds under a point of its buffer, without placing an anchor there, or null
     * outside AR, while it is not tracking, and where nothing is under the point. Waits as
     * {@link #addArAnchor(float, float)} does.
     *
     * @param s across the buffer from its left, from 0 to 1
     * @param t up the buffer from its bottom, from 0 to 1
     */
    @RestrictTo(RestrictTo.Scope.LIBRARY_GROUP)
    @MainThread
    @Nullable
    public ArFrameData.Hit hitTestArSurface(float s, float t) {
        return mCameraModule.hitTestArSurface(s, t);
    }

    /**
     * Places an anchor at a pose in AR's world, or returns null outside AR and while it is not
     * tracking. Waits as {@link #addArAnchor(float, float)} does.
     *
     * @param pose {x, y, z, qx, qy, qz, qw}: metres, then a unit quaternion
     */
    @RestrictTo(RestrictTo.Scope.LIBRARY_GROUP)
    @MainThread
    @Nullable
    public ArAnchor addArAnchorAt(@NonNull float[] pose) {
        return mCameraModule.addArAnchorAt(pose);
    }

    /**
     * Puts another camera in the current one's place, carrying every setting across, and closes
     * and reopens around the change so that the preview starts clean.
     */
    @UiThread
    private void switchModule(@NonNull ICameraModule next) {
        Status status = getStatus();
        boolean open = status == Status.OPEN || status == Status.OPENING
                || status == Status.WAITING_FOR_SURFACE;
        boolean switching = mSwitchingModules;
        mSwitchingModules = true;
        try {
            if (open) {
                closeOnMainThread();
            }
            next.copySettingsFrom(mCameraModule);
            mCameraModule = next;
            if (open) {
                openOnMainThread();
            }
        } finally {
            mSwitchingModules = switching;
        }
    }

    /**
     * Called by a camera module, on the main thread, whenever AR tracking changes. A module the
     * view has already set aside is not listened to.
     */
    @UiThread
    void onArTrackingChanged(@NonNull ICameraModule source, @NonNull ArTracking tracking) {
        if (source != mCameraModule || mModuleOutsideAr == null) {
            return;
        }
        ArListener listener = mArListener;
        mArTracking = tracking;
        if (tracking == ArTracking.STOPPED) {
            exitAr();
        }
        if (listener != null) {
            listener.onArTrackingChanged(tracking);
        }
    }

    /**
     * The horizontal angle of view, in degrees, that the camera can currently see.
     *
     * <p>This is what turns a direction in the world into a position on screen, so anything drawn
     * over the preview to point at something - a marker on a landmark, an arrow towards a place -
     * needs it. A bearing that is half the angle of view away from where the camera is pointed sits
     * at the edge of the preview; one at a quarter sits halfway out.</p>
     *
     * <p>It narrows as the camera zooms in, so read it again after changing the zoom. Use it with
     * {@link #getRelativeCameraOrientation} to know which way the frame is turned.</p>
     *
     * @return the angle in degrees, or 0 if the camera is closed or does not publish its optics
     */
    @MainThread
    public float getHorizontalFieldOfView() {
        return mCameraModule.getHorizontalFieldOfView();
    }

    /** The vertical angle of view, on the same terms as {@link #getHorizontalFieldOfView}. */
    @MainThread
    public float getVerticalFieldOfView() {
        return mCameraModule.getVerticalFieldOfView();
    }

    /**
     * Stops the analyzer started by {@link #startFrameAnalysis}. Returns at once: a frame the
     * analyzer is reading finishes on its own thread, and no other is handed to it.
     */
    @MainThread
    public void stopFrameAnalysis() {
        if (postedToMainThread("stopFrameAnalysis", () -> stopFrameAnalysis())) {
            return;
        }
        if (mFrameStream != null) {
            mFrameStream.closeWithoutWaiting();
            mFrameStream = null;
        }
        updateDetections();
    }

    /** Whether an analyzer is receiving frames. */
    @MainThread
    public boolean isAnalyzingFrames() {
        return mFrameStream != null && mFrameStream.isAnalyzing();
    }

    /**
     * Hands the camera's motion to a listener as the gyroscope and accelerometer read it, on the
     * clock the camera stamps its frames with and in the axes of the frames
     * {@link #startFrameAnalysis frame analysis} hands out, for an app that fuses them itself.
     * Each frame's {@link FrameStream.Frame#getLensCalibration lens calibration} says where its
     * rays land.
     *
     * <p>The listener is called on the sensors' own thread as each reading arrives. This runs
     * alongside frame analysis and recording, and follows the camera across a lens switch. Call
     * {@link #stopMotionStream()} to let the sensors go.</p>
     *
     * @return whether the stream started. False where the device has neither a gyroscope nor an
     *     accelerometer.
     * @throws IllegalStateException if the camera is not open, or a stream is already running
     */
    @MainThread
    public boolean startMotionStream(@NonNull MotionStream.Listener listener) {
        if (!isOpen()) {
            throw new IllegalStateException("Camera must be open before streaming its motion");
        }
        if (mMotionStream != null) {
            throw new IllegalStateException("The motion stream cannot be started twice");
        }
        if (!MotionHistory.hasSensors(getContext())) {
            Log.w(TAG, "This device has no gyroscope or accelerometer to stream");
            return false;
        }
        if (postedToMainThread("startMotionStream", () -> startMotionStream(listener))) {
            return true;
        }
        mMotionStream = new MotionStream(mCameraModule, listener);
        mMotionStream.start();
        return true;
    }

    /** Stops the stream started by {@link #startMotionStream}. */
    @MainThread
    public void stopMotionStream() {
        if (postedToMainThread("stopMotionStream", () -> stopMotionStream())) {
            return;
        }
        if (mMotionStream != null) {
            mMotionStream.close();
            mMotionStream = null;
        }
    }

    /**
     * The lens calibration of a frame the camera captured, by its timestamp, in its own pixels,
     * or null where the camera said nothing of it. May wait a few frames for the camera to.
     */
    @WorkerThread
    @Nullable
    LensCalibration getLensCalibration(long timestampNs, int width, int height) {
        return mCameraModule.getLensCalibration(timestampNs, width, height);
    }

    /**
     * The frame the camera captured at a timestamp, with what it noted of it, or null where it
     * noted nothing. May wait a few frames for the camera to.
     */
    @WorkerThread
    @Nullable
    ICameraModule.CapturedFrame getCapturedFrame(long timestampNs) {
        return mCameraModule.getCapturedFrame(timestampNs);
    }

    /**
     * What a sweep covers.
     *
     * @see #startPanorama
     */
    public enum PanoramaMode {
        /** All the way round, at the height the sweep starts at. */
        PANORAMA,
        /** Everything, from straight up to straight down. */
        PHOTOSPHERE
    }

    /**
     * Told how a sweep is going and what came of it, on the main thread. A sweep started with
     * {@link #startPanorama(File, PanoramaMode, PanoramaListener)} arrives at
     * {@link #onPanoramaCaptured(File)}, and one started with
     * {@link #startPanorama(PanoramaMode, PanoramaListener)} at {@link #onPanoramaSaved(Uri)}.
     */
    public interface PanoramaListener {
        /** How much of what the sweep covers is done, from 0 to 1. */
        default void onPanoramaProgress(@FloatRange(from = 0.0, to = 1.0) float progress) {}

        /** The sweep was written to its file, as a JPEG carrying photo sphere metadata. */
        default void onPanoramaCaptured(@NonNull File file) {}

        /** The sweep was filed in the gallery, as a JPEG carrying photo sphere metadata. */
        default void onPanoramaSaved(@NonNull Uri uri) {}

        /**
         * Nothing was saved: the sweep ended before a frame was taken, or could not be written
         * or filed.
         */
        void onPanoramaFailed();
    }

    /**
     * Sweeps a panorama or a photosphere, as {@link #startPanorama(File, PanoramaMode,
     * PanoramaListener)} does, and files it where the gallery looks, under Pictures, reporting
     * where it went to {@link PanoramaListener#onPanoramaSaved(Uri)}. Below API 29 that needs
     * {@link Manifest.permission#WRITE_EXTERNAL_STORAGE}, and without it
     * {@link PanoramaListener#onPanoramaFailed()} is called instead.
     */
    @MainThread
    @RequiresPermission(Manifest.permission.CAMERA)
    public boolean startPanorama(@NonNull PanoramaMode mode, @NonNull PanoramaListener listener) {
        return startPanorama(newCaptureFile(getContext(), ".jpg"), mode, listener,
                true /* gallery */);
    }

    /**
     * Sweeps a panorama or a photosphere, and saves it to a file.
     *
     * <p>CameraView draws the guide over its preview while the sweep runs, with no words in it.
     * For a panorama it shows the panorama so far in a strip, a line to keep level on and arrows
     * the way to turn, turning orange when the phone tips or turns too fast. For a photosphere it
     * puts dots on everything still to take; holding the circle in the middle on a dot until it
     * fills takes it. The person should turn on the spot rather than walk. A panorama finishes once
     * it has gone all the way round and a photosphere once every dot is taken, straight up and down
     * included; either is also saved, with whatever it covered, when {@link #stopPanorama} is
     * called or the camera closes. Once it ends, its frames are aligned by what they show and
     * blended into one picture, which takes several seconds before the listener hears of it.</p>
     *
     * <p>The file is a JPEG with the Exif any picture has, the device's location included when the
     * app holds a location permission, and photo sphere XMP metadata, so a gallery or a panorama
     * viewer shows it as a panorama.</p>
     *
     * @return whether the sweep started. False on a device that cannot report its rotation, or a
     *     camera that does not publish its angle of view, before API 19, while the background
     *     is being replaced, and while a {@link #setPhotoMode photo mode} is on.
     * @throws IllegalStateException if the camera is not open, a sweep is already running, or the
     *     camera's frames are already going to a barcode scanner, text recognition, a frame
     *     analyzer or a recording
     */
    @MainThread
    @RequiresPermission(Manifest.permission.CAMERA)
    public boolean startPanorama(@NonNull File file, @NonNull PanoramaMode mode,
            @NonNull PanoramaListener listener) {
        return startPanorama(file, mode, listener, false /* gallery */);
    }

    @MainThread
    @RequiresPermission(Manifest.permission.CAMERA)
    private boolean startPanorama(@NonNull File file, @NonNull PanoramaMode mode,
            @NonNull PanoramaListener listener, boolean gallery) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.KITKAT) {
            return false;
        }
        if (!isOpen()) {
            throw new IllegalStateException("Camera must be open before sweeping a panorama");
        }
        if (mPanoramaSession != null) {
            throw new IllegalStateException("A panorama cannot be started twice");
        }
        if (mFrameStream != null || mBarcodeScanner != null || mUsingModuleBarcodeScanner
                || isRecognizingText() || isRecording()) {
            throw new IllegalStateException("The camera's frames are already in use");
        }
        if (mReplacingBackground) {
            Log.w(TAG, "A sweep cannot run while the background is being replaced");
            return false;
        }
        if (mCameraModule.isPhotoModeOn()) {
            Log.w(TAG, "A sweep cannot run while a photo mode is on");
            return false;
        }
        if (mFaceMask != null) {
            Log.w(TAG, "A sweep cannot run while a face mask is shown");
            return false;
        }
        if (postedToMainThread("startPanorama",
                () -> startPanorama(file, mode, listener, gallery))) {
            return true;
        }
        // The sweep takes the frames tracking and framing analysis were reading.
        mSubjectTracking.release();
        suspendDetections();
        PanoramaCallback callback = new PanoramaCallback(listener, gallery);
        PanoramaSession session = new PanoramaSession(getContext(),
                mode == PanoramaMode.PHOTOSPHERE, file, getPictureQuality(),
                getHorizontalFieldOfView(), getVerticalFieldOfView(), callback, mHandler::post);
        callback.mSession = session;
        if (!session.start()) {
            Log.w(TAG, "This device cannot report the rotation or the optics a sweep needs");
            updateDetections();
            return false;
        }
        if (Build.VERSION.SDK_INT >= 21 && mCameraModule.isFrameAnalysisSupported()) {
            Size maxSize = new Size(PANORAMA_FRAME_WIDTH, PANORAMA_FRAME_HEIGHT);
            mPanoramaFrames = new FrameStream(mCameraModule.getCanvas(), this,
                    new FrameStream.Params().setMaxSize(maxSize), frame -> {
                        PanoramaFrame panoramaFrame = PanoramaFrame.fromFrame(frame,
                                SystemClock.elapsedRealtimeNanos(), System.nanoTime());
                        if (panoramaFrame != null) {
                            session.onFrame(panoramaFrame);
                        }
                    });
            mPanoramaFrames.start();
        } else if (!mCameraModule.setPreviewFrameListener(
                (nv21, width, height, rotationDegrees, frontFacing, release) ->
                        session.offerFrame(PanoramaFrame.fromNv21(nv21, width, height,
                                rotationDegrees, frontFacing, SystemClock.elapsedRealtimeNanos()),
                                release))) {
            session.cancel();
            Log.w(TAG, "The " + getBackend() + " backend cannot deliver frames to a sweep");
            updateDetections();
            return false;
        }
        mPanoramaSession = session;
        if (mPanoramaGuide != null) {
            mPanoramaGuide.setSession(session);
            mPanoramaGuide.setVisibility(View.VISIBLE);
        }
        return true;
    }

    /**
     * Ends a sweep and saves what it covered, however much that is: half a sweep is a panorama
     * of half a room, and its metadata says which half. The listener hears when it is written.
     */
    @MainThread
    public void stopPanorama() {
        if (postedToMainThread("stopPanorama", () -> stopPanorama())) {
            return;
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.KITKAT && mPanoramaSession != null) {
            mPanoramaSession.finish();
        }
    }

    /** Ends a sweep and saves nothing. The listener is not called again. */
    @MainThread
    public void cancelPanorama() {
        if (postedToMainThread("cancelPanorama", () -> cancelPanorama())) {
            return;
        }
        PanoramaSession session = mPanoramaSession;
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.KITKAT || session == null) {
            return;
        }
        session.cancel();
        stopPanoramaFrames();
        endPanorama(session);
    }

    /** Whether a sweep is running or being saved. */
    @MainThread
    public boolean isCapturingPanorama() {
        return mPanoramaSession != null;
    }

    @RequiresApi(19)
    private void stopPanoramaFrames() {
        if (mPanoramaFrames != null) {
            mPanoramaFrames.close();
            mPanoramaFrames = null;
        }
        mCameraModule.setPreviewFrameListener(null);
        mCameraModule.setExposureLocked(false);
    }

    @RequiresApi(19)
    private void endPanorama(@NonNull PanoramaSession session) {
        if (mPanoramaSession != session) {
            return;
        }
        mPanoramaSession = null;
        if (mPanoramaGuide != null) {
            mPanoramaGuide.setSession(null);
            mPanoramaGuide.setVisibility(View.GONE);
        }
        updateDetections();
    }

    /** Connects a sweep to the frames it is fed and the listener it reports to. */
    @RequiresApi(19)
    private final class PanoramaCallback implements PanoramaSession.Callback {
        /** The app's listener. */
        private final PanoramaListener mListener;

        /** Whether the picture is filed in the gallery rather than left in the app's file. */
        private final boolean mGallery;

        /** The sweep this reports for, set once it is built. */
        @Nullable
        PanoramaSession mSession;

        PanoramaCallback(@NonNull PanoramaListener listener, boolean gallery) {
            mListener = listener;
            mGallery = gallery;
        }

        @Override
        public void onProgress(float progress) {
            if (mSession != null && mSession == mPanoramaSession) {
                mListener.onPanoramaProgress(progress);
            }
        }

        @Override
        public void onBegun() {
            if (mSession != null && mSession == mPanoramaSession) {
                // Every frame from here on is exposed and coloured as this one.
                mCameraModule.setExposureLocked(true);
                mSession.setExposureLockUsed(mCameraModule.canLockExposure());
            }
        }

        @Override
        public void onFinishing() {
            if (mSession != null && mSession == mPanoramaSession) {
                stopPanoramaFrames();
            }
        }

        @Override
        public void onSaved(@NonNull File file) {
            if (mSession != null) {
                endPanorama(mSession);
            }
            if (!mGallery) {
                mListener.onPanoramaCaptured(file);
                return;
            }
            List<File> files = Collections.singletonList(file);
            MediaStoreSaver.save(getContext(), files, false /* isVideo */, (uris, error) -> {
                if (uris != null) {
                    mListener.onPanoramaSaved(uris.get(0));
                } else {
                    mListener.onPanoramaFailed();
                }
            });
        }

        @Override
        public void onFailed() {
            if (mSession != null) {
                endPanorama(mSession);
            }
            mListener.onPanoramaFailed();
        }

        @AnyThread
        @Nullable
        @Override
        public Location getLocation() {
            return mCameraModule.getLocation();
        }
    }

    /**
     * Draws every camera frame through a renderer on its way to the preview, the recording and
     * the pictures, so what it draws is in the files as well as on the screen.
     *
     * <p>Where frames cannot be drawn, which {@link #isFrameEffectSupported()} says, the renderer
     * is kept but never called, and the camera's own frames are shown.</p>
     *
     * <p>The renderer is called on a GL thread of its own. See {@link FrameRenderer}.</p>
     *
     * <p>A {@link #setRecordingInset recording inset} draws in the renderer's place, so setting
     * a renderer takes the inset off.</p>
     *
     * @param renderer what draws each frame, or null for the camera's own frames
     * @see #startFrameAnalysis for reading frames rather than drawing them
     */
    @MainThread
    public void setFrameRenderer(@Nullable FrameRenderer renderer) {
        if (postedToMainThread("setFrameRenderer", () -> setFrameRenderer(renderer))) {
            return;
        }
        if (mInset != null && renderer != mInset && !mInsetInRenderer) {
            dropRecordingInset();
        }
        mCameraModule.setFrameRenderer(renderer);
    }

    /**
     * The renderer {@link #setFrameRenderer} set, or a face mask shown. Null while a recording
     * inset draws, which is the library's own.
     */
    @MainThread
    @Nullable
    public FrameRenderer getFrameRenderer() {
        FrameRenderer renderer = mCameraModule.getFrameRenderer();
        return renderer != null && renderer == mInset ? null : renderer;
    }

    /**
     * Has the camera write its frames into a texture the caller creates, and tells the caller as
     * each frame lands on it, for a consumer whose API takes the name of a texture it made. See
     * {@link CameraTextureProvider}.
     *
     * <p>Changing the provider briefly restarts the camera; changing the renderer does not.</p>
     *
     * @param provider who creates the texture and consumes its frames, or null for the library's
     *     own texture
     */
    @MainThread
    public void setCameraTextureProvider(@Nullable CameraTextureProvider provider) {
        if (postedToMainThread("setCameraTextureProvider",
                () -> setCameraTextureProvider(provider))) {
            return;
        }
        mCameraModule.setCameraTextureProvider(provider);
    }

    /** @see #setCameraTextureProvider */
    @MainThread
    @Nullable
    public CameraTextureProvider getCameraTextureProvider() {
        return mCameraModule.getCameraTextureProvider();
    }

    /**
     * Whether this camera can draw its frames through {@link #setFrameRenderer} and
     * {@link #setCameraTextureProvider}, into the preview, the recording and the pictures. A
     * picture taken while frames are drawn is drawn as the preview shows it and written as a
     * JPEG; see {@link #isPictureFormatSupported}.
     *
     * <p>False also once drawing has failed on this device, after which the camera keeps showing
     * its own frames.</p>
     */
    @MainThread
    public boolean isFrameEffectSupported() {
        return mCameraModule.isFrameEffectSupported();
    }

    /** Receives the faces the camera itself is tracking. */
    public interface FaceDetectionListener {
        /**
         * Called on the main thread whenever the camera reports its faces, which is roughly once
         * per preview frame. An empty list means it has stopped seeing any.
         *
         * @param faces the faces, in the camera's own coordinates
         * @param faceToView maps a face's bounds onto this view, for drawing over the preview
         */
        void onFacesDetected(@NonNull List<Face> faces, @NonNull Matrix faceToView);
    }

    /**
     * Whether this camera can record in a given colour range.
     *
     * <p>Worth asking before offering the choice: wide gamut needs API 34 and a camera that
     * reports the profile, and a picture saved in a colour space the viewer ignores looks
     * oversaturated rather than better.</p>
     */
    @MainThread
    public boolean isColorSpaceSupported(ColorSpace colorSpace) {
        return mCameraModule.isColorSpaceSupported(colorSpace);
    }

    /**
     * The colour range pictures are recorded in, sRGB by default.
     *
     * <p>Takes effect the next time the camera configures its session, so set it before opening
     * or expect a brief reconfiguration.</p>
     */
    @MainThread
    public void setColorSpace(ColorSpace colorSpace) {
        if (postedToMainThread("setColorSpace", () -> setColorSpace(colorSpace))) {
            return;
        }
        mCameraModule.setColorSpace(colorSpace);
    }

    @MainThread
    public ColorSpace getColorSpace() {
        return mCameraModule.getColorSpace();
    }

    /**
     * Whether this camera can write pictures in a given format. Ask again after switching
     * lenses, since the new camera may not support the selected format.
     *
     * <p>While a renderer, filter or mask is drawing, a picture is drawn as the preview shows it
     * and written as a JPEG, so JPEG, and HEIF encoded from it, are the only formats supported.
     * Ultra HDR set beforehand falls back to JPEG, and a picture taken in RAW or RAW_JPEG set
     * beforehand fails. Every format the camera writes is supported again once nothing is
     * drawing.</p>
     *
     * <p>While a {@link #setPhotoMode photo mode} is on, which writes a JPEG of its own, JPEG is
     * the only format supported, and Ultra HDR where the camera's own HDR writes it.</p>
     *
     * <p>HEIF is supported in sRGB only: in {@link ColorSpace#DISPLAY_P3}, pictures stay JPEG.</p>
     */
    @MainThread
    public boolean isPictureFormatSupported(PictureFormat format) {
        return mCameraModule.isPictureFormatSupported(format);
    }

    /**
     * The format pictures are written in, JPEG by default. A format the current camera
     * cannot write is logged and dropped when set.
     *
     * <p>Switching lenses keeps the selected format. If the new camera cannot write it,
     * each picture fails with {@link CameraError.UnsupportedFeature} until the format
     * is changed or a compatible lens is selected again.</p>
     */
    @MainThread
    public void setPictureFormat(PictureFormat format) {
        if (postedToMainThread("setPictureFormat", () -> setPictureFormat(format))) {
            return;
        }
        mCameraModule.setPictureFormat(format);
        // Whether a photo mode is on can turn on the format, which detections wait for.
        updateDetections();
    }

    @MainThread
    public PictureFormat getPictureFormat() {
        return mCameraModule.getPictureFormat();
    }

    /**
     * Whether a picture can be taken while a recording is running.
     *
     * <p>The video-snapshot button every camera app has. Not every camera can hold a preview, a
     * recording and a still at once, so this is worth asking before showing the control: where it
     * is false, {@link #takePicture} during a recording reports a failure and the recording
     * continues.</p>
     */
    @MainThread
    public boolean isSnapshotWhileRecordingSupported() {
        return mCameraModule.isSnapshotWhileRecordingSupported();
    }

    /**
     * Records at a steady frame rate: one of {@link #getSupportedVideoFrameRates()}, such as 24
     * for a film look or 60 for smooth motion, or {@link #VIDEO_FRAME_RATE_AUTO}, the default,
     * for the camera's own, which can slow in the dark to let in more light.
     *
     * <p>Kept across a lens switch, and read when a recording starts, so a change waits for the
     * next one. A rate the active camera doesn't hold steady is recorded at the camera's own. A
     * {@link #setSlowMotionFrameRate slow-motion} recording takes its own rate instead.</p>
     */
    @MainThread
    public void setVideoFrameRate(@IntRange(from = 0) int framesPerSecond) {
        if (framesPerSecond < 0) {
            // Checked before posting, so the caller hears of the mistake.
            throw new IllegalArgumentException(
                    "Video frame rate cannot be negative: " + framesPerSecond);
        }
        if (postedToMainThread("setVideoFrameRate", () -> setVideoFrameRate(framesPerSecond))) {
            return;
        }
        mCameraModule.setVideoFrameRate(framesPerSecond);
    }

    /**
     * Returns the frame rate recordings are taken at, or {@link #VIDEO_FRAME_RATE_AUTO} for the
     * camera's own.
     */
    @MainThread
    @IntRange(from = 0)
    public int getVideoFrameRate() {
        return mCameraModule.getVideoFrameRate();
    }

    /**
     * Returns the frame rates the active camera holds steady while it records, slowest first,
     * such as 24, 30 and 60, or an empty list for a camera that lists none. Cameras on one
     * device can differ, so read it once the camera has opened, and again after a lens switch.
     */
    @MainThread
    @NonNull
    public List<Integer> getSupportedVideoFrameRates() {
        return mCameraModule.getSupportedVideoFrameRates();
    }

    /**
     * Encodes recordings with a codec: one of {@link #getSupportedVideoCodecs()}, or
     * {@link VideoCodec#AUTO}, the default, for the camera's own choice.
     *
     * <p>Kept across a lens switch, and read when a recording starts. A codec this device has
     * no encoder for is recorded with the camera's own choice. An HDR recording is always HEVC,
     * the codec HDR video is played in.</p>
     */
    @MainThread
    public void setVideoCodec(@NonNull VideoCodec codec) {
        if (postedToMainThread("setVideoCodec", () -> setVideoCodec(codec))) {
            return;
        }
        mCameraModule.setVideoCodec(codec);
    }

    /** Returns the codec recordings are encoded with. */
    @MainThread
    @NonNull
    public VideoCodec getVideoCodec() {
        return mCameraModule.getVideoCodec();
    }

    /**
     * Returns the codecs recordings can be encoded with on this device: always
     * {@link VideoCodec#AUTO}, and each codec it has an encoder for.
     */
    @MainThread
    @NonNull
    public Set<VideoCodec> getSupportedVideoCodecs() {
        return mCameraModule.getSupportedVideoCodecs();
    }

    /**
     * Encodes recordings at a bit rate, in bits a second, such as 20_000_000 for a sharper 4K
     * recording than the camera's own, or {@link #VIDEO_BIT_RATE_AUTO}, the default, for the
     * camera's own rate for the size.
     *
     * <p>Kept across a lens switch, and read when a recording starts. A rate outside what the
     * device's encoder takes is held to its range. The sound keeps its own rate.</p>
     */
    @MainThread
    public void setVideoBitRate(@IntRange(from = 0) int bitsPerSecond) {
        if (bitsPerSecond < 0) {
            // Checked before posting, so the caller hears of the mistake.
            throw new IllegalArgumentException(
                    "Video bit rate cannot be negative: " + bitsPerSecond);
        }
        if (postedToMainThread("setVideoBitRate", () -> setVideoBitRate(bitsPerSecond))) {
            return;
        }
        mCameraModule.setVideoBitRate(bitsPerSecond);
    }

    /**
     * Returns the bit rate recordings are encoded at, or {@link #VIDEO_BIT_RATE_AUTO} for the
     * camera's own.
     */
    @MainThread
    @IntRange(from = 0)
    public int getVideoBitRate() {
        return mCameraModule.getVideoBitRate();
    }

    /**
     * Writes a timecode into each recording: the time of day its first frame was taken, as
     * hours, minutes, seconds and frames, in a QuickTime timecode track, which editors show as
     * the clip's start and line clips from several cameras up by. Off by default.
     *
     * <p>The timecode counts at the recording's frame rate, rounded to a whole frame, and is
     * written once the recording has finished, before {@link OnVideoCapturedListener} hears of
     * it.</p>
     */
    @MainThread
    public void setTimecodeEnabled(boolean enabled) {
        if (postedToMainThread("setTimecodeEnabled", () -> setTimecodeEnabled(enabled))) {
            return;
        }
        mCameraModule.setTimecodeEnabled(enabled);
    }

    /** Returns whether recordings carry a timecode. */
    @MainThread
    public boolean isTimecodeEnabled() {
        return mCameraModule.isTimecodeEnabled();
    }

    /** A codec from its saved name, or AUTO for none or one this release doesn't know. */
    @NonNull
    private static VideoCodec videoCodecNamed(@Nullable String name) {
        if (name != null) {
            for (VideoCodec codec : VideoCodec.values()) {
                if (codec.name().equals(name)) {
                    return codec;
                }
            }
        }
        return VideoCodec.AUTO;
    }

    /**
     * Records in slow motion: how many frames a second the camera takes, one of
     * {@link #getSupportedSlowMotionFrameRates()}, or 0, the default, to record normally.
     *
     * <p>The recording plays back at 30 frames a second, so one taken at 120 plays four times
     * slower than it happened and one taken at 240 eight times. It has no sound, since sound
     * slowed that far is noise. A maximum duration is the length of the video, not the time it
     * took to record.</p>
     *
     * <p>Read when a recording starts, so a change waits for the next one. A recording started at
     * a rate the active camera does not take, while a {@link FrameRenderer} or a
     * {@link CameraTextureProvider} is set, or while another CameraView streams beside this one,
     * reports a failure, and so does one asked to be a time-lapse as well, with
     * {@link #setTimeLapseSpeed}. While a slow-motion recording runs, {@link #takePicture}
     * reports a failure and the recording continues.</p>
     */
    @MainThread
    public void setSlowMotionFrameRate(@IntRange(from = 0) int framesPerSecond) {
        if (framesPerSecond < 0) {
            // Checked before posting, so the caller hears of the mistake.
            throw new IllegalArgumentException(
                    "Slow-motion frame rate cannot be negative: " + framesPerSecond);
        }
        if (postedToMainThread("setSlowMotionFrameRate",
                () -> setSlowMotionFrameRate(framesPerSecond))) {
            return;
        }
        mCameraModule.setSlowMotionFrameRate(framesPerSecond);
        updateCamera2Route();
    }

    /** Returns how many frames a second the next recording is taken at, or 0 for normally. */
    @MainThread
    @IntRange(from = 0)
    public int getSlowMotionFrameRate() {
        return mCameraModule.getSlowMotionFrameRate();
    }

    /**
     * Returns the frame rates the active camera records slow motion at, slowest first, or an
     * empty list for a camera that cannot. Cameras on one device can differ, so read it once the
     * camera has opened, and again after a lens switch.
     */
    @MainThread
    @NonNull
    public List<Integer> getSupportedSlowMotionFrameRates() {
        return mCameraModule.getSupportedSlowMotionFrameRates();
    }

    /**
     * Whether this camera can report the faces it is tracking.
     *
     * <p>Almost every camera can: it needs faces to decide what to focus and expose for, so the
     * work is already being done in hardware. A camera that cannot is usually an external or
     * virtual one.</p>
     */
    @MainThread
    public boolean isFaceDetectionSupported() {
        return mCameraModule.isFaceDetectionSupported();
    }

    /**
     * Reports the faces the camera is tracking, or stops when given null.
     *
     * <p>This is the camera's own detector, the one the manufacturer's app draws boxes from. It is
     * free, it arrives with the preview, and it finds faces rather than describing them - for
     * anything beyond where a face is, run a detector over
     * {@link #startFrameAnalysis(FrameStream.Analyzer)} instead.</p>
     *
     * @return whether the camera took it on. False means this camera cannot report faces, and the
     *     listener will never be called.
     */
    @MainThread
    public boolean setFaceDetectionListener(@Nullable FaceDetectionListener listener) {
        if (postedToMainThread("setFaceDetectionListener",
                () -> setFaceDetectionListener(listener))) {
            // What the camera answers on the main thread: one that cannot report faces turns the
            // listener down there too.
            return listener == null || isFaceDetectionSupported();
        }
        mFaceDetectionListener = listener;
        boolean enabled = mCameraModule.setFaceDetectionEnabled(listener != null);
        if (!enabled) {
            mFaceDetectionListener = null;
        }
        return enabled;
    }

    /** Called by the active backend, on the main thread. */
    void onFacesDetected(@NonNull List<Face> faces, @NonNull Matrix faceToView) {
        FaceDetectionListener listener = mFaceDetectionListener;
        if (listener != null) {
            listener.onFacesDetected(faces, faceToView);
        }
    }

    /**
     * @return True if the device supports a front facing camera.
     */
    @MainThread
    public boolean hasFrontFacingCamera() {
        return mCameraModule.hasFrontFacingCamera();
    }

    /**
     * @return True if CameraView is currently using a front facing camera.
     */
    @MainThread
    public boolean isUsingFrontFacingCamera() {
        return mCameraModule.isUsingFrontFacingCamera();
    }

    /**
     * Toggles the active camera to the next available camera. Typically, this toggles between
     * the front and back facing cameras. During a recording, see
     * {@link #isLensSwitchWhileRecordingSupported()}.
     */
    @MainThread
    public void toggleCamera() {
        if (postedToMainThread("toggleCamera", () -> toggleCamera())) {
            return;
        }
        cancelZoomAnimation();
        releaseLongPressLock();
        mRequestedLensFacing = null;
        if (isRecording() && !isLensSwitchWhileRecordingSupported()) {
            LensFacing from = mAfterRecordingLens == null ? getLensFacing() : mAfterRecordingLens;
            mAfterRecordingLens = from == LensFacing.BACK ? LensFacing.FRONT : LensFacing.BACK;
            return;
        }
        // A subject seen through one lens is not in the other's frames, and the frames are sized
        // for the old lens, so both go; the next tap starts them again.
        mSubjectTracking.release();
        forgetSuggestions();
        LensFacing before = getLensFacing();
        mCameraModule.toggleCamera();
        waitIfNotCarried(before, before == LensFacing.BACK ? LensFacing.FRONT : LensFacing.BACK);
    }

    /**
     * Has a lens switch the backend could not carry the recording through after all, as where GL
     * fails as the switch starts it, wait for the recording like one refused up front. The
     * backend leaves the recording on the lens it was on.
     */
    @MainThread
    private void waitIfNotCarried(@NonNull LensFacing before, @NonNull LensFacing asked) {
        if (isRecording() && getLensFacing() == before && !isLensSwitchWhileRecordingSupported()) {
            mAfterRecordingLens = asked;
        }
    }

    /**
     * Sets which camera (front, back, or one plugged in) to use.
     *
     * <p>A lens the device does not have now is ignored, and the camera stays as it is. One that is
     * unplugged while in use gives way to the back camera, and the camera goes back to it when it
     * is plugged in again; {@link OnCameraStateChangedListener#onCamerasChanged()} hears both.</p>
     */
    @MainThread
    public void setLensFacing(LensFacing lensFacing) {
        if (postedToMainThread("setLensFacing", () -> setLensFacing(lensFacing))) {
            return;
        }
        mRequestedLensFacing = lensFacing;
        if (isRecording() && (!isLensSwitchWhileRecordingSupported()
                || lensFacing == LensFacing.EXTERNAL)) {
            mAfterRecordingLens = lensFacing;
            return;
        }
        mAfterRecordingLens = null;
        if (getLensFacing().equals(lensFacing)) {
            return;
        }

        cancelZoomAnimation();
        releaseLongPressLock();
        mSubjectTracking.release();
        LensFacing before = getLensFacing();
        mCameraModule.setLensFacing(lensFacing);
        waitIfNotCarried(before, lensFacing);
    }

    /**
     * Returns which camera (front, back, or one plugged in) is being used.
     */
    @MainThread
    public LensFacing getLensFacing() {
        return mCameraModule.getLensFacing();
    }

    /**
     * Whether the device has a camera facing that way now. {@link LensFacing#EXTERNAL} is true
     * while a camera is plugged in that the device offers to apps, which needs Android 6 and
     * firmware that supports it; the old camera API has none.
     */
    @MainThread
    public boolean hasCamera(@NonNull LensFacing lensFacing) {
        return mCameraModule.hasCamera(lensFacing);
    }

    /**
     * Follows a camera being plugged in or out: off a lens that is gone, back onto the one the
     * app asked for once it returns, and then tells the app.
     */
    @VisibleForTesting
    void onCamerasChanged() {
        LensFacing current = getLensFacing();
        LensFacing requested = mRequestedLensFacing;
        if (!mCameraModule.hasCamera(current)) {
            LensFacing fallback = mCameraModule.hasCamera(LensFacing.BACK)
                    ? LensFacing.BACK : LensFacing.FRONT;
            Log.i(TAG, "The " + current + " camera went away; using the " + fallback + " one");
            cancelZoomAnimation();
            mSubjectTracking.release();
            mCameraModule.setLensFacing(fallback);
        } else if (requested != null && requested != current
                && mCameraModule.hasCamera(requested)) {
            Log.i(TAG, "The " + requested + " camera is back");
            cancelZoomAnimation();
            mSubjectTracking.release();
            mCameraModule.setLensFacing(requested);
        }
        OnCameraStateChangedListener listener = mOnCameraStateChangedListener;
        if (listener != null) {
            listener.onCamerasChanged();
        }
    }

    /**
     * Whether a second CameraView on the {@code other} lens can open beside this one, with both
     * showing their previews and each able to record or stream at the same time.
     *
     * <p>Ask before showing the second view. Where this is false, the second view may fail to
     * open, or may take this view's camera. It is also false where both could preview but only
     * one could record at a time, and for this view's own lens or one the device lacks. It can be
     * asked before either view opens, and is cheap enough to ask while laying out.</p>
     *
     * <p>While both are open, each streams at the sizes the device promises two cameras at once:
     * a preview of at most 720p, and pictures and recordings of at most 1440p. Open the second
     * view before this one starts recording; a recording that began alone keeps its own sizes,
     * and the second view then opens without this promise.</p>
     */
    @MainThread
    public boolean canStreamWith(@NonNull LensFacing other) {
        return mCameraModule.canStreamWith(other);
    }

    /**
     * Whether {@link #setRecordingInset} can draw the other view's camera into this one's
     * recordings now. Both cameras must be open, with the device able to preview the other
     * camera while this one records, and this view must draw its frames,
     * which {@link #isFrameEffectSupported()} says, with no {@link #setFrameRenderer renderer},
     * face mask or camera texture provider of the app's in the way. A view can't inset itself,
     * nor a view that insets this one.
     */
    @MainThread
    public boolean isRecordingInsetSupported(@NonNull CameraView other) {
        FrameRenderer renderer = mCameraModule.getFrameRenderer();
        return other != this && other.mInsetSource != this && isOpen() && other.isOpen()
                && isFrameEffectSupported()
                && (renderer == null || renderer == mInset)
                && getCameraTextureProvider() == null
                && mCameraModule.canPreviewBesideRecording(other.getLensFacing());
    }

    /**
     * Draws the other view's preview into a part of this view's frames, so that a recording
     * here holds both cameras picture in picture, with this view's sound, as phone camera apps'
     * dual video modes do. The preview here shows the inset as the recording will; pictures
     * are of this camera alone. The other view keeps its own preview, which the inset copies as
     * it is shown, mirrored or not, at up to 15 frames a second.
     *
     * <p>Set it before recording; it stays through the cameras closing and opening again, and
     * hides while the other camera is closed. {@link #setFrameRenderer} takes it off.</p>
     *
     * @param other the view to draw into this one, or null with null bounds to take the inset off
     * @param bounds where to draw it, as fractions of the upright frame from its top left: each
     *     edge from 0 to 1, with a width and a height
     * @throws IllegalArgumentException if only one of the two is null, or the bounds are outside
     *     the frame or empty
     * @throws IllegalStateException during a recording, or where
     *     {@link #isRecordingInsetSupported} says no
     */
    @MainThread
    public void setRecordingInset(@Nullable CameraView other, @Nullable RectF bounds) {
        if ((other == null) != (bounds == null)) {
            throw new IllegalArgumentException(
                    "Give both the other view and the bounds, or neither");
        }
        if (bounds != null && !(bounds.left >= 0 && bounds.top >= 0 && bounds.right <= 1
                && bounds.bottom <= 1 && bounds.width() > 0 && bounds.height() > 0)) {
            throw new IllegalArgumentException("The bounds must be inside 0 to 1, and not empty");
        }
        if (isRecording()) {
            throw new IllegalStateException("A recording inset can't change during a recording");
        }
        if (other == null) {
            RecordingInset inset = mInset;
            if (inset != null) {
                dropRecordingInset();
                if (mCameraModule.getFrameRenderer() == inset) {
                    mCameraModule.setFrameRenderer(null);
                }
            }
            return;
        }
        if (!isRecordingInsetSupported(other)) {
            throw new IllegalStateException("These cameras can't be recorded together now");
        }
        dropRecordingInset();
        mInsetSource = other;
        mInset = new RecordingInset(bounds);
        mCameraModule.setFrameRenderer(mInset);
        resumeRecordingInset();
    }

    /** The inset drawn now, for tests; null while none is. */
    @VisibleForTesting
    @Nullable
    RecordingInset getRecordingInset() {
        return mInset;
    }

    /** Forgets the inset, and stops reading the other preview for it. */
    @MainThread
    private void dropRecordingInset() {
        pauseRecordingInset();
        mInset = null;
        mInsetSource = null;
        mInsetInRenderer = false;
    }

    /**
     * Reads the other view's preview into {@code inset} as {@link #setRecordingInset} reads it,
     * for a renderer of the library's own that draws the inset with
     * {@link RecordingInset#drawOver} among its other effects, rather than in a renderer's place;
     * or with nulls stops. The renderer stays as it is set.
     *
     * <p>For camera-compose, whose effects renderer draws a session's inset; not for apps.</p>
     */
    @RestrictTo(RestrictTo.Scope.LIBRARY_GROUP)
    @MainThread
    public void readRecordingInsetForLibrary(
            @Nullable CameraView other, @Nullable RecordingInset inset) {
        if (mInset != null && !mInsetInRenderer && mCameraModule.getFrameRenderer() == mInset) {
            mCameraModule.setFrameRenderer(null);
        }
        dropRecordingInset();
        if (other == null || inset == null) {
            return;
        }
        mInsetSource = other;
        mInset = inset;
        mInsetInRenderer = true;
        resumeRecordingInset();
    }

    /**
     * Whether a camera on the {@code other} lens can stream its preview while this one records
     * and draws its frames, as a library renderer drawing an inset needs. Asked as
     * {@link #isRecordingInsetSupported} asks, less the renderer.
     */
    @RestrictTo(RestrictTo.Scope.LIBRARY_GROUP)
    @MainThread
    public boolean canInsetForLibrary(@NonNull LensFacing other) {
        return other != getLensFacing() && isFrameEffectSupported()
                && getCameraTextureProvider() == null
                && mCameraModule.canPreviewBesideRecording(other);
    }

    /** Stops reading the other preview, and hides the inset until it is read again. */
    @MainThread
    private void pauseRecordingInset() {
        mHandler.removeCallbacks(mReadRecordingInset);
        RecordingInset inset = mInset;
        if (inset != null) {
            inset.offer(null);
        }
    }

    /** Starts reading the other preview for the inset, if one is set. */
    @MainThread
    private void resumeRecordingInset() {
        mHandler.removeCallbacks(mReadRecordingInset);
        if (mInset != null) {
            mHandler.post(mReadRecordingInset);
        }
    }

    /**
     * Reads the other preview into the inset every {@link #RECORDING_INSET_READ_MILLIS}, from
     * when this camera is ready until it closes, hiding the inset while either camera is not
     * open: the other closed, or this one rebuilding its session as the other comes and goes.
     */
    private final Runnable mReadRecordingInset = new Runnable() {
        @MainThread
        @Override
        public void run() {
            CameraView source = mInsetSource;
            RecordingInset inset = mInset;
            if (source == null || inset == null) {
                return;
            }
            if (isOpen() && source.isOpen()) {
                inset.read(source.mCameraView);
            } else {
                inset.offer(null);
            }
            mHandler.postDelayed(this, RECORDING_INSET_READ_MILLIS);
        }
    };

    /**
     * Focuses the camera on the given area. Limited from -1000 to 1000.
     */
    @MainThread
    public void focus(Rect focus, Rect metering) {
        if (postedToMainThread("focus", () -> focus(focus, metering))) {
            return;
        }
        mCameraModule.focus(focus, metering);
    }

    /**
     * Whether this camera can be told what to focus on.
     *
     * <p>Worth asking before offering a tap-to-focus affordance: a fixed-focus camera, which is
     * most front cameras and every external one, accepts no focus area, and
     * {@link #focus(Rect, Rect)} on one does nothing rather than failing.</p>
     */
    @MainThread
    public boolean isFocusSupported() {
        return mCameraModule.isFocusSupported();
    }

    /**
     * Follows a focus request from the moment the camera takes it to the moment it answers.
     *
     * <p>This library draws nothing over the preview, so an app that wants the reticle a camera
     * app shows draws its own. What it needs from here is when a focus actually started, where it
     * was aimed, and what came of it - the last of those because a reticle that confirms a lock
     * the camera never reported is telling the user something untrue.</p>
     *
     * @see #setFocusListener
     */
    public interface FocusListener {
        /**
         * Called on the main thread once the camera has taken a focus request.
         *
         * <p>Not called for a request a camera declined, so there is nothing to draw for a camera
         * that cannot focus.</p>
         *
         * @param area where the camera is focusing, in this view's coordinates
         */
        void onFocusRequested(@NonNull RectF area);

        /**
         * Called on the main thread with what became of the matching request, exactly once.
         *
         * @param area the area from the {@link #onFocusRequested} this answers
         * @param locked whether the camera reported that it converged. False covers a camera that
         *     finished without a lock and one that never answered at all.
         */
        void onFocusCompleted(@NonNull RectF area, boolean locked);
    }

    /**
     * Reports focus requests and their outcomes, or stops when given null.
     *
     * <p>Both a tap on the preview and a {@link #focus(Rect, Rect)} of your own are reported, so
     * an affordance driven from here follows the camera rather than the touch.</p>
     */
    @MainThread
    public void setFocusListener(@Nullable FocusListener listener) {
        if (postedToMainThread("setFocusListener", () -> setFocusListener(listener))) {
            return;
        }
        mFocusListener = listener;
    }

    /** Called by the active backend, on the main thread. */
    @MainThread
    void onFocusRequested(@NonNull RectF area) {
        // One focus at a time: a second request supersedes the first rather than queueing behind
        // it, because that is what the camera itself does with the region.
        mHandler.removeCallbacks(mFocusTimeoutRunnable);
        mPendingFocusArea = area;
        mHandler.postDelayed(mFocusTimeoutRunnable, FOCUS_TIMEOUT_MILLIS);
        if (mFocusReticleEnabled && mFocusReticle != null) {
            mFocusReticle.showAt(area);
        }
        if (mFocusListener != null) {
            mFocusListener.onFocusRequested(new RectF(area));
        }
    }

    /** Called by the active backend, on the main thread. */
    @MainThread
    void onFocusCompleted(boolean locked) {
        RectF area = mPendingFocusArea;
        if (area == null) {
            // A camera reports what it is doing continuously, whether or not anything asked it
            // to, and only the answer to a request this view announced is one to pass on.
            return;
        }
        mPendingFocusArea = null;
        mHandler.removeCallbacks(mFocusTimeoutRunnable);
        if (mFocusReticleEnabled && mFocusReticle != null) {
            mFocusReticle.settle(locked);
        }
        if (mFocusListener != null) {
            mFocusListener.onFocusCompleted(area, locked);
        }
        if (mLongPressLockPending) {
            holdLongPressLock();
        }
    }

    /**
     * Whether to draw a reticle where a focus request lands. On by default; turn it off to draw
     * your own from a {@link FocusListener}.
     */
    @MainThread
    public void setFocusReticleEnabled(boolean enabled) {
        if (postedToMainThread("setFocusReticleEnabled", () -> setFocusReticleEnabled(enabled))) {
            return;
        }
        mFocusReticleEnabled = enabled;
        if (!enabled && mFocusReticle != null) {
            mFocusReticle.settle(false);
        }
    }

    @MainThread
    public boolean isFocusReticleEnabled() {
        return mFocusReticleEnabled;
    }

    /**
     * Focuses the lens at a distance, in diopters (one over the distance in metres), as a pro
     * camera's manual focus does, or with {@link #FOCUS_DISTANCE_AUTO}, the default, leaves focus
     * to autofocus. 0 is infinity, and {@link #getMinimumFocusDistance()} the closest the lens
     * focuses; a distance past it is taken at the closest. It applies to the preview, to pictures
     * and to recordings alike.
     *
     * <p>Autofocus is off while a distance is set, and a tap on the preview meters where it lands
     * but doesn't refocus. Where {@link #isFocusDistanceCalibrated()} is false, the distances are
     * only ordered, not in diopters. Focus peaking, from {@link #setFocusPeakingEnabled}, shows
     * what is in focus.</p>
     *
     * <p>Where {@link #isManualFocusSupported()} is false, the camera keeps focusing itself, and
     * the next camera that can applies the distance. It is kept from before the camera opens and
     * across a lens switch, and saved with the view's state.</p>
     *
     * @param diopters where to focus, from 0 to {@link #getMinimumFocusDistance()}, or
     *     {@link #FOCUS_DISTANCE_AUTO}
     */
    @MainThread
    public void setFocusDistance(float diopters) {
        if (postedToMainThread("setFocusDistance", () -> setFocusDistance(diopters))) {
            return;
        }
        mCameraModule.setFocusDistance(diopters);
    }

    /**
     * Returns the focus distance asked for, in diopters, as it was given, or
     * {@link #FOCUS_DISTANCE_AUTO}. See {@link #setFocusDistance}.
     */
    @MainThread
    public float getFocusDistance() {
        return mCameraModule.getFocusDistance();
    }

    /**
     * Returns the closest the active camera's lens focuses, in diopters: 10 is 10 cm. 0 for a
     * fixed-focus camera, which most front cameras are, or with no camera open.
     */
    @MainThread
    public float getMinimumFocusDistance() {
        return mCameraModule.getMinimumFocusDistance();
    }

    /**
     * Returns whether the active camera's lens can be told where to focus with
     * {@link #setFocusDistance}. Cameras on one device can differ, so read it once the camera has
     * opened, and again after a lens switch.
     */
    @MainThread
    public boolean isManualFocusSupported() {
        return mCameraModule.isManualFocusSupported();
    }

    /**
     * Returns whether the active camera's focus distances are in diopters. Where it is false, they
     * are only ordered, from 0, the farthest, to {@link #getMinimumFocusDistance()}, the closest,
     * and can't be turned into metres.
     */
    @MainThread
    public boolean isFocusDistanceCalibrated() {
        return mCameraModule.isFocusDistanceCalibrated();
    }

    /**
     * Whether to mark the edges in focus over the preview, as pro cameras do while focusing by
     * hand. Off by default. It works with autofocus too, on every camera, and never reaches a
     * picture or a recording.
     *
     * <p>The edges are marked in the theme's {@code colorAccent}; the {@code focusPeakingColor}
     * attribute changes it. It is saved with the view's state.</p>
     */
    @MainThread
    public void setFocusPeakingEnabled(boolean enabled) {
        if (postedToMainThread("setFocusPeakingEnabled",
                () -> setFocusPeakingEnabled(enabled))) {
            return;
        }
        mFocusPeakingEnabled = enabled;
        if (mFocusPeaking != null) {
            mFocusPeaking.setPeakingEnabled(enabled);
            mFocusPeaking.setVisibility(enabled ? View.VISIBLE : View.GONE);
        }
    }

    /** Returns whether focus peaking shows. See {@link #setFocusPeakingEnabled}. */
    @MainThread
    public boolean isFocusPeakingEnabled() {
        return mFocusPeakingEnabled;
    }

    /**
     * Marks focus peaking in the colour Compose's {@code CameraSettings.focusPeakingColor} names,
     * or, for null, in the layout's {@code focusPeakingColor} or the theme's again. A View app
     * sets the colour with the attribute.
     */
    @RestrictTo(RestrictTo.Scope.LIBRARY)
    @MainThread
    public void applyFocusPeakingColor(@Nullable @ColorInt Integer color) {
        mFocusPeakingSettingsColor = color == null ? UNSET_COLOR : color;
        if (mFocusPeaking == null) {
            return;
        }
        int shown = mFocusPeakingSettingsColor != UNSET_COLOR ? mFocusPeakingSettingsColor
                : mFocusPeakingColor != UNSET_COLOR ? mFocusPeakingColor
                : mFocusPeakingThemeColor;
        if (mFocusPeaking.getColor() != shown) {
            mFocusPeaking.setColor(shown);
        }
    }

    /**
     * Follows a subject picked by a tap on the preview, as a camera app's tap-to-track does.
     *
     * <p>This library draws nothing over the preview, so an app that wants a box around the
     * subject draws its own from here.</p>
     *
     * @see #setSubjectTrackingListener
     */
    public interface SubjectTrackingListener {
        /**
         * Called on the main thread each time the subject is found in a new frame.
         *
         * @param bounds where the subject is, in this view's coordinates
         */
        void onSubjectTracked(@NonNull RectF bounds);

        /**
         * Called on the main thread once a subject {@link #onSubjectTracked} reported is gone:
         * it left the frame, a tap on nothing to follow replaced it, the camera closed or changed
         * lens, a recording started, a photo mode was set, or frame analysis, the barcode
         * scanner, a sweep, a replaced background or a face mask took the frames. Focus goes back
         * to the camera's own choice until the next tap. A tap that never found anything to
         * follow is not reported.
         */
        void onSubjectLost();
    }

    /**
     * Makes a tap on the preview follow what it lands on, or focus once again when given null.
     *
     * <p>The camera then keeps its focus and exposure on the subject as it or the camera moves,
     * until the subject is lost or another tap picks a new one. A tap on something with nothing
     * to follow, such as a blank wall, focuses there once. A camera that cannot track keeps
     * focusing once per tap, and the listener is not called.</p>
     *
     * <p>Following a subject reads the camera's frames, so it gives way to
     * {@link #startFrameAnalysis frame analysis}, the barcode scanner, a panorama, a replaced
     * background, a {@link #applyFaceMask face mask} and a {@link #setPhotoMode photo mode}, and
     * does not start while any of them runs.</p>
     *
     * @see #isSubjectTrackingSupported
     */
    @MainThread
    public void setSubjectTrackingListener(@Nullable SubjectTrackingListener listener) {
        if (postedToMainThread("setSubjectTrackingListener",
                () -> setSubjectTrackingListener(listener))) {
            return;
        }
        mSubjectTrackingListener = listener;
        if (listener == null) {
            mSubjectTracking.release();
            updateDetections();
        } else if (isOpen()) {
            mSubjectTracking.prepare();
        }
    }

    /**
     * Whether this camera can follow a subject.
     *
     * <p>Worth asking before offering tap-to-track: it needs a camera whose frames can be read
     * and that can be told where to focus or meter, which most external cameras cannot.</p>
     */
    @MainThread
    public boolean isSubjectTrackingSupported() {
        return mCameraModule.isSubjectTrackingSupported();
    }

    /** The listener set by {@link #setSubjectTrackingListener}, for the tracker to report to. */
    @Nullable
    SubjectTrackingListener getSubjectTrackingListener() {
        return mSubjectTrackingListener;
    }

    /** Focuses once on a point on this view, as a tap does when it is not following a subject. */
    @MainThread
    void focusAt(float x, float y) {
        Rect focusArea = meteringArea(x, y, 1f);
        Rect meteringArea = meteringArea(x, y, 1.5f);
        if (area(focusArea) != 0 && area(meteringArea) != 0) {
            focus(focusArea, meteringArea);
        }
    }

    /**
     * Focuses and meters once on a point on this view, as a tap does, for a library that hosts
     * the view and takes the taps itself. The point may lie beyond the view's edges, where the
     * host shows more of the frame than the view does; it is placed on the frame all the same.
     * The answer comes to the {@link FocusListener}, as a tap's does.
     */
    @RestrictTo(RestrictTo.Scope.LIBRARY_GROUP)
    @MainThread
    protected final void focusAtForLibrary(float x, float y) {
        focusAt(x, y);
    }

    /**
     * Delays every picture and recording by some milliseconds, counting down on screen, as a
     * camera's self-timer does; 0, the default, takes them at once.
     *
     * <p>A large number counts the last ten seconds down, one a second, in the middle of the
     * preview; a longer delay shows the seconds left every five seconds until then. The numbers
     * take their typeface and colour from the theme's {@code textAppearanceLarge}, or the
     * {@code countdownTextAppearance} attribute. With the shutter sound on, each second ticks.
     * An {@link OnCountdownListener} hears each second.</p>
     *
     * <p>A tap on the preview, {@link #cancelCapture()}, the camera closing or the view leaving
     * the screen cancels the count, and the {@link OnCountdownListener} hears it, as does an
     * {@link OnCaptureResultListener} the capture was asked for with, as a
     * {@link CaptureResult.Failure}. A picture taken while recording is a snapshot of the
     * recording, and is taken at once.</p>
     */
    @MainThread
    public void setCaptureDelay(long delayMillis) {
        if (postedToMainThread("setCaptureDelay", () -> setCaptureDelay(delayMillis))) {
            return;
        }
        mCaptureDelayMillis = Math.max(0, delayMillis);
    }

    @MainThread
    public long getCaptureDelay() {
        return mCaptureDelayMillis;
    }

    /**
     * Cancels a picture or recording that is counting down to its {@link #setCaptureDelay
     * delay}, and tells the {@link OnCountdownListener}. Does nothing when nothing is counting
     * down.
     */
    @MainThread
    public void cancelCapture() {
        if (postedToMainThread("cancelCapture", () -> cancelCapture())) {
            return;
        }
        if (mDelayedCapture == null) {
            return;
        }
        mDelayedCapture = null;
        OnCaptureResultListener listener = mDelayedCaptureListener;
        mDelayedCaptureListener = null;
        mHandler.removeCallbacks(mCountdownTick);
        if (mCountdown != null) {
            mCountdown.clear();
        }
        Log.v(TAG, "Cancelled a delayed capture");
        if (mOnCountdownListener != null) {
            mOnCountdownListener.onCountdownCancelled();
        }
        if (listener != null) {
            listener.onCaptureResult(new CaptureResult.Failure(
                    new CameraError.Cancelled("The countdown was cancelled")));
        }
    }

    /** Hears each second of a delayed capture's count, and its cancelling. */
    @MainThread
    public void setOnCountdownListener(@Nullable OnCountdownListener listener) {
        if (postedToMainThread("setOnCountdownListener",
                () -> setOnCountdownListener(listener))) {
            return;
        }
        mOnCountdownListener = listener;
    }

    /** Whether a capture is counting down to its delay. */
    boolean isCountingDown() {
        return mDelayedCapture != null;
    }

    /**
     * Starts the countdown for a capture, when there is a delay, or cancels the one running.
     *
     * @param listener the capture's own listener, if it has one, which hears it come to nothing
     *     when the count is cancelled
     * @return whether the capture is taken care of, so it is not to be taken now
     */
    private boolean countDownFirst(boolean isVideo, @Nullable OnCaptureResultListener listener,
            @NonNull Runnable capture) {
        if (mDelayedCapture != null) {
            // Asking again while it counts is how a self-timer is stopped.
            cancelCapture();
            if (listener != null) {
                // This call took nothing, so its own listener hears that too.
                listener.onCaptureResult(new CaptureResult.Failure(
                        new CameraError.Cancelled("The call cancelled a countdown")));
            }
            return true;
        }
        if (mCaptureDelayMillis <= 0 || (!isVideo && isRecording())) {
            return false;
        }
        mDelayedCapture = capture;
        mDelayedCaptureIsVideo = isVideo;
        mDelayedCaptureListener = listener;
        mCaptureAtMillis = SystemClock.uptimeMillis() + mCaptureDelayMillis;
        mShownFirstCount = false;
        onCountdownTick();
        return true;
    }

    /**
     * Counts down one second: reports it, shows and ticks it where it is to be shown, and comes
     * back at the next whole second left. At none left, takes the capture.
     */
    private void onCountdownTick() {
        Runnable capture = mDelayedCapture;
        if (capture == null) {
            return;
        }
        long remaining = mCaptureAtMillis - SystemClock.uptimeMillis();
        if (remaining <= 0) {
            mDelayedCapture = null;
            mDelayedCaptureListener = null;
            capture.run();
            return;
        }
        int seconds = (int) ((remaining + 999) / 1000);
        if (mOnCountdownListener != null) {
            mOnCountdownListener.onCountdown(remaining);
        }
        if (mDelayedCapture != capture) {
            // The listener cancelled it.
            return;
        }
        if (isCountShown(seconds, !mShownFirstCount)) {
            mShownFirstCount = true;
            if (mCountdown != null) {
                mCountdown.show(seconds);
            }
        }
        mCameraModule.onCountdownTick();
        mHandler.postDelayed(mCountdownTick, remaining - (seconds - 1) * 1000L);
    }

    /**
     * Whether a number of seconds left is shown: every one of the last ten, every fifth before
     * that, and the first, whatever it is, so the count starts on screen.
     */
    static boolean isCountShown(int seconds, boolean first) {
        return first || seconds <= COUNT_EVERY_SECOND_BELOW || seconds % COUNT_STEP_SECONDS == 0;
    }

    /**
     * Whether to draw a grid over the preview, two lines each way that divide what the user sees
     * of it into thirds. Off by default.
     *
     * <p>The lines are the theme's {@code colorControlNormal}, 1dp wide, over a faint shadow so
     * they show on a bright scene too. The {@code gridColor} and {@code gridLineWidth} attributes
     * change them.</p>
     */
    @MainThread
    public void setGridEnabled(boolean enabled) {
        mGridEnabled = enabled;
        if (mGrid != null) {
            mGrid.setShown(enabled);
        }
    }

    @MainThread
    public boolean isGridEnabled() {
        return mGridEnabled;
    }

    /**
     * Whether to show a level over the preview. Off by default.
     *
     * <p>Held nearly upright, in portrait or landscape, a thin ring sits in the middle of the
     * preview, with a line across it that follows the horizon as the phone rolls, fixed marks
     * either side, and a ladder of dashes for how far the camera points up or down. Within a
     * degree of level the line settles on the marks and lights up, and the phone ticks once if
     * the user has touch feedback on. The dash nearest the camera's pitch lights in a guide
     * colour, and within a degree of pointing level the middle of the ladder lights instead,
     * whatever the roll. Rolled past 10 degrees it fades out with the roll. Pointed at the floor
     * or the ceiling, a dot marks straight down (or up) inside the ring; within a degree of flat
     * it drops into a small target in the middle and lights up, with the same tick. At other
     * angles it fades away. It reads the phone's motion sensors only while it can be seen.</p>
     *
     * <p>The lines are white, lit amber once aligned, and the guide is green. Amber rather
     * than the theme's accent, because aligned is a status an accent can't carry: a green one
     * is lost beside the guide, a red one reads as an error, a blue one as information. The
     * {@code levelColor}, {@code levelActivatedColor} and {@code levelGuideColor} attributes
     * change them.</p>
     */
    @MainThread
    public void setLevelEnabled(boolean enabled) {
        mLevelEnabled = enabled;
        if (mLevel != null) {
            mLevel.setShown(enabled);
        }
    }

    @MainThread
    public boolean isLevelEnabled() {
        return mLevelEnabled;
    }

    /**
     * Hands the preview's histogram to the listener, at most ten times a second, or stops with
     * null. Each counts how many pixels of what the preview shows sit at each level of luma, red,
     * green and blue, for the app to draw as it likes.
     *
     * <p>The preview is sampled at a reduced size, so the preview keeps its frame rate, and only
     * while it is shown and the camera sends frames. It counts what the preview shows, a frame
     * renderer's drawing included, on every camera.</p>
     */
    @MainThread
    public void setOnHistogramListener(@Nullable OnHistogramListener listener) {
        if (postedToMainThread("setOnHistogramListener",
                () -> setOnHistogramListener(listener))) {
            return;
        }
        mOnHistogramListener = listener;
        if (mExposureTools != null) {
            mExposureTools.setOnHistogramListener(listener);
        }
    }

    /**
     * Hands the preview's waveform to the listener, at most ten times a second, or stops with
     * null. For each column of what the preview shows, left to right, it counts how many pixels
     * sit at each level of luma, which drawn as brightness is a waveform monitor's trace.
     *
     * <p>Sampled as {@link #setOnHistogramListener} is, and alongside it when both listen.</p>
     */
    @MainThread
    public void setOnWaveformListener(@Nullable OnWaveformListener listener) {
        if (postedToMainThread("setOnWaveformListener",
                () -> setOnWaveformListener(listener))) {
            return;
        }
        mOnWaveformListener = listener;
        if (mExposureTools != null) {
            mExposureTools.setOnWaveformListener(listener);
        }
    }

    /**
     * Whether to draw zebra stripes over the parts of the preview at or above a brightness, as
     * pro cameras mark highlights about to clip. Off by default. They never reach a picture or a
     * recording.
     *
     * <p>The stripes are the theme's {@code colorAccent} over everything from 95% of white up.
     * The {@code zebraColor} and {@code zebraThreshold} attributes change them; a threshold of
     * {@code 70%} marks where skin sits instead. They are saved with the view's state.</p>
     */
    @MainThread
    public void setZebraEnabled(boolean enabled) {
        if (postedToMainThread("setZebraEnabled", () -> setZebraEnabled(enabled))) {
            return;
        }
        mZebraEnabled = enabled;
        if (mExposureTools != null) {
            mExposureTools.setZebraEnabled(enabled);
        }
    }

    /** Returns whether zebra stripes show. See {@link #setZebraEnabled}. */
    @MainThread
    public boolean isZebraEnabled() {
        return mZebraEnabled;
    }

    /**
     * Whether to show the preview in false colour: grey, with the parts at the levels pros
     * expose by in the colours of the usual scale. Off by default. It never reaches a picture or
     * a recording.
     *
     * <p>Purple is crushed black, 2.5% of white and below; blue is just above it, to 4%; green
     * is 18% grey, 38% to 42%; pink is a stop over grey, 52% to 56%, where skin sits; yellow is
     * just below white, 97% to 99%; and red is clipped white. Everything else shows in grey. The
     * scale is fixed, so it reads the same in every app. It is saved with the view's state.</p>
     */
    @MainThread
    public void setFalseColorEnabled(boolean enabled) {
        if (postedToMainThread("setFalseColorEnabled", () -> setFalseColorEnabled(enabled))) {
            return;
        }
        mFalseColorEnabled = enabled;
        if (mExposureTools != null) {
            mExposureTools.setFalseColorEnabled(enabled);
        }
    }

    /** Returns whether false colour shows. See {@link #setFalseColorEnabled}. */
    @MainThread
    public boolean isFalseColorEnabled() {
        return mFalseColorEnabled;
    }

    /**
     * Starts zebras at the fraction of white Compose's {@code CameraSettings.zebraThreshold}
     * names, or, for null, at the layout's {@code zebraThreshold} again. A View app sets it with
     * the attribute.
     */
    @RestrictTo(RestrictTo.Scope.LIBRARY)
    @MainThread
    public void applyZebraThreshold(@Nullable Float threshold) {
        mZebraSettingsThreshold = threshold == null ? Float.NaN : threshold;
        applyZebraStyle();
    }

    /**
     * Draws zebras in the colour Compose's {@code CameraSettings.zebraColor} names, or, for null,
     * in the layout's {@code zebraColor} or the theme's again. A View app sets the colour with
     * the attribute.
     */
    @RestrictTo(RestrictTo.Scope.LIBRARY)
    @MainThread
    public void applyZebraColor(@Nullable @ColorInt Integer color) {
        mZebraSettingsColor = color == null ? UNSET_COLOR : color;
        applyZebraStyle();
    }

    /** Gives the zebras the threshold and colour the settings, the layout or the theme name. */
    @MainThread
    private void applyZebraStyle() {
        if (mExposureTools == null) {
            return;
        }
        float threshold = !Float.isNaN(mZebraSettingsThreshold)
                ? mZebraSettingsThreshold : mZebraThreshold;
        if (mExposureTools.getZebraThreshold() != threshold) {
            mExposureTools.setZebraThreshold(threshold);
        }
        int color = mZebraSettingsColor != UNSET_COLOR ? mZebraSettingsColor
                : mZebraColor != UNSET_COLOR ? mZebraColor
                : mZebraThemeColor;
        if (mExposureTools.getZebraColor() != color) {
            mExposureTools.setZebraColor(color);
        }
    }

    /**
     * Plays the platform's camera sounds: a click as a picture is taken, and a tone as a
     * recording starts and stops. A burst plays its own: a click looped while it runs, and a tone
     * once it ends. On by default, as in the platform's own camera app.
     *
     * <p>Some countries require these sounds, and there they play whatever this is set to.</p>
     */
    @MainThread
    public void setShutterSoundEnabled(boolean enabled) {
        if (postedToMainThread("setShutterSoundEnabled", () -> setShutterSoundEnabled(enabled))) {
            return;
        }
        mCameraModule.setShutterSoundEnabled(enabled);
    }

    /** Returns whether the camera's sounds are wanted. */
    @MainThread
    public boolean isShutterSoundEnabled() {
        return mCameraModule.isShutterSoundEnabled();
    }

    /**
     * The sound inputs a recording or a stream can be made from: the built-in microphones, and
     * whatever is plugged in or paired, such as a USB or wired microphone or a Bluetooth headset.
     * Each has a product name and a type to show the user. Ask again when one is connected or
     * removed, which {@link AudioManager#registerAudioDeviceCallback} hears.
     */
    @RequiresApi(23)
    @MainThread
    @NonNull
    public List<AudioDeviceInfo> getAudioInputs() {
        return AudioInputs.list(getContext());
    }

    /**
     * Records and streams from one of {@link #getAudioInputs()}, or with null, the default, from
     * the microphone the camera chooses: the one facing the same way. Read as each recording and
     * stream starts. An input that goes away while one runs hands it back to the camera's choice.
     */
    @RequiresApi(23)
    @MainThread
    public void setAudioInput(@Nullable AudioDeviceInfo input) {
        if (postedToMainThread("setAudioInput", () -> setAudioInput(input))) {
            return;
        }
        mProAudio.setInput(input);
    }

    /** Returns the input recordings and streams are made from, or null for the camera's choice. */
    @RequiresApi(23)
    @MainThread
    @Nullable
    public AudioDeviceInfo getAudioInput() {
        return mProAudio.getInput();
    }

    /**
     * Chooses which way the microphone listens for recordings and streams that start from now:
     * {@link #MICROPHONE_DIRECTION_TOWARDS_USER}, say, for a vlogger's own voice while the back
     * camera films, or {@link #MICROPHONE_DIRECTION_CAMERA}, the default, the way the camera
     * faces. {@link #isMicrophoneDirectionSupported()} says whether this device can; where it
     * can't, the microphone listens the way the camera faces. A phone with one microphone hears
     * every way alike. An {@link #setAudioInput input} the app chose comes first.
     */
    @MainThread
    public void setMicrophoneDirection(@MicrophoneDirection int direction) {
        if (direction < MICROPHONE_DIRECTION_CAMERA
                || direction > MICROPHONE_DIRECTION_AWAY_FROM_USER) {
            throw new IllegalArgumentException("No such microphone direction: " + direction);
        }
        if (postedToMainThread("setMicrophoneDirection",
                () -> setMicrophoneDirection(direction))) {
            return;
        }
        mProAudio.setDirection(direction);
    }

    /** Returns which way the microphone listens. See {@link #setMicrophoneDirection}. */
    @MainThread
    @MicrophoneDirection
    public int getMicrophoneDirection() {
        return mProAudio.getDirection();
    }

    /** Whether {@link #setMicrophoneDirection} can choose a direction here: from Android 10. */
    @MainThread
    public boolean isMicrophoneDirectionSupported() {
        return Build.VERSION.SDK_INT >= 29;
    }

    /**
     * Raises or lowers the level recordings and streams are made at, in dB, from -60 to 30. 0,
     * the default, records the sound as the microphone gives it; above 0, what is pushed past
     * full scale clips. It changes the level of a stream that is running already, and of a
     * recording, provided this, mute, wind reduction or a level listener was set before it
     * started.
     */
    @MainThread
    public void setAudioGain(@FloatRange(from = -60, to = 30) float gainDb) {
        if (postedToMainThread("setAudioGain", () -> setAudioGain(gainDb))) {
            return;
        }
        mProAudio.setGainDb(gainDb);
    }

    /** Returns the gain recordings and streams are made at, in dB. See {@link #setAudioGain}. */
    @MainThread
    public float getAudioGain() {
        return mProAudio.getGainDb();
    }

    /**
     * Silences recordings and streams while keeping their sound, so a file plays like any other
     * and an editor sees its sound, and a stream's receiver hears silence rather than losing its
     * sound. Off by default. Like {@link #setAudioGain}, it reaches a stream already running at
     * once, so a call can mute without starting over, and a recording already running, provided
     * one of these was in use when it started.
     */
    @MainThread
    public void setAudioMuted(boolean muted) {
        if (postedToMainThread("setAudioMuted", () -> setAudioMuted(muted))) {
            return;
        }
        mProAudio.setMuted(muted);
    }

    /** Returns whether recordings and streams are silenced. See {@link #setAudioMuted}. */
    @MainThread
    public boolean isAudioMuted() {
        return mProAudio.isMuted();
    }

    /**
     * Cuts the rumble wind makes on the microphone, as a camera's low-cut filter does, in
     * recordings and streams: below about 100 Hz, where voices and music have little. Off by
     * default. {@link #isWindNoiseReductionSupported()} says whether this device can.
     */
    @MainThread
    public void setWindNoiseReductionEnabled(boolean enabled) {
        if (postedToMainThread("setWindNoiseReductionEnabled",
                () -> setWindNoiseReductionEnabled(enabled))) {
            return;
        }
        mProAudio.setWindReductionEnabled(enabled);
    }

    /** Returns whether wind's rumble is cut. See {@link #setWindNoiseReductionEnabled}. */
    @MainThread
    public boolean isWindNoiseReductionEnabled() {
        return mProAudio.isWindReductionEnabled();
    }

    /** Whether {@link #setWindNoiseReductionEnabled} can cut wind here: from Android 4.1. */
    @MainThread
    public boolean isWindNoiseReductionSupported() {
        return Build.VERSION.SDK_INT >= 16;
    }

    /**
     * Reports the level of the sound being recorded or streamed, twenty times a second while a
     * recording or a stream runs, for a meter the app draws; or stops with null. Set it before a
     * recording starts; a running stream reports from the moment it is set. While a recording and
     * a stream run at once it hears both.
     */
    @MainThread
    public void setOnAudioLevelListener(@Nullable OnAudioLevelListener listener) {
        if (postedToMainThread("setOnAudioLevelListener",
                () -> setOnAudioLevelListener(listener))) {
            return;
        }
        mProAudio.setLevelListener(listener);
    }

    /**
     * Changes the voice the camera's microphone feeds as it is spoken: a robot, an echo or a
     * phone line, the same voices a video export gives a recording. {@link #VOICE_NONE}, the
     * default, keeps the voice as it is. It goes with {@link #setPitch}, and applies to
     * everything that starts from now: recordings, and streams from {@link #stream}.
     *
     * <p>The sound keeps its length, so it stays in step with the picture. Like
     * {@link #setAudioGain}, a voice records the sound apart from the picture on every backend,
     * and joins it to the movie as the recording finishes.</p>
     */
    @MainThread
    public void setVoice(@Voice int voice) {
        if (voice < VOICE_NONE || voice > VOICE_PHONE) {
            throw new IllegalArgumentException("No such voice: " + voice);
        }
        if (postedToMainThread("setVoice", () -> setVoice(voice))) {
            return;
        }
        applyRecordingVoice(voice, getPitch());
    }

    /** Returns the voice recordings and streams are made with. See {@link #setVoice}. */
    @MainThread
    @Voice
    public int getVoice() {
        RecordingVoice voice = mRecordingVoice;
        return voice == null ? VOICE_NONE : voice.getVoice();
    }

    /**
     * Raises or lowers the voice the camera's microphone feeds as it is spoken, keeping its
     * pace, from {@link #MIN_PITCH} to {@link #MAX_PITCH}: 2 is an octave up, 0.5 an octave
     * down, and 1, the default, the voice as spoken. A {@link #setVoice voice} is applied to the
     * pitched sound. It applies to everything that starts from now: recordings, recorded apart
     * as a voice is, and streams from {@link #stream}. It puts their sound a few tens of
     * milliseconds behind the picture, which the change of pitch needs to hear before it can
     * shift it.
     */
    @MainThread
    public void setPitch(@FloatRange(from = MIN_PITCH, to = MAX_PITCH) float pitch) {
        if (!(pitch >= MIN_PITCH && pitch <= MAX_PITCH)) {
            throw new IllegalArgumentException("Pitch must be " + MIN_PITCH + " to "
                    + MAX_PITCH + ", not " + pitch);
        }
        if (postedToMainThread("setPitch", () -> setPitch(pitch))) {
            return;
        }
        applyRecordingVoice(getVoice(), pitch);
    }

    /** Returns the pitch recordings and streams are made at. See {@link #setPitch}. */
    @MainThread
    public float getPitch() {
        RecordingVoice voice = mRecordingVoice;
        return voice == null ? 1f : voice.getPitch();
    }

    /**
     * Swaps the processor that changes recordings' voice for one with this voice and pitch, or
     * none for the voice as spoken, which leaves recordings on their usual path.
     */
    @MainThread
    private void applyRecordingVoice(@Voice int voice, float pitch) {
        RecordingVoice old = mRecordingVoice;
        if (old != null && old.getVoice() == voice && old.getPitch() == pitch) {
            return;
        }
        if (old != null) {
            mProAudio.removeProcessor(old);
        }
        mRecordingVoice = RecordingVoice.of(voice, pitch);
        if (mRecordingVoice != null) {
            mProAudio.addProcessor(mRecordingVoice);
        }
    }

    /**
     * Runs the sound the camera's microphone feeds through a processor of the app's own, such as
     * a reverb, a noise gate or a voice changer, on its way to everything that starts from now:
     * recordings, and streams from {@link #stream}. It runs after the {@link #setVoice voice} and
     * {@link #setPitch pitch}, and before the gain, mute, wind reduction and the level meter.
     * Null, the default, leaves the sound as it is.
     *
     * <p>Like a voice, a processor records the sound apart from the picture on every backend, and
     * joins it to the movie as the recording finishes; that needs Android 4.1, as a gain does, so
     * before it recordings are made without the processor. See {@link AudioProcessor} for the
     * thread it is called on and the samples it is handed.</p>
     */
    @MainThread
    public void setAudioProcessor(@Nullable AudioProcessor processor) {
        if (postedToMainThread("setAudioProcessor", () -> setAudioProcessor(processor))) {
            return;
        }
        mProAudio.setAppProcessor(processor);
    }

    /** Returns the app's processor for the microphone's sound. See {@link #setAudioProcessor}. */
    @MainThread
    @Nullable
    public AudioProcessor getAudioProcessor() {
        return mProAudio.getAppProcessor();
    }

    /** What the app asks of recordings' sound beyond what the camera does on its own. */
    @NonNull
    ProAudio getProAudio() {
        return mProAudio;
    }

    /**
     * Puts a processor between the microphone and the encoder of recordings that start from
     * now, in turn with the voice, and ahead of the app's processor, the gain, mute, wind
     * reduction and the level meter. Recordings it reaches take the path that reads the
     * microphone itself.
     *
     * @hide
     */
    @RestrictTo(RestrictTo.Scope.LIBRARY)
    @MainThread
    public void addSoundProcessor(@NonNull AudioProcessor processor) {
        mProAudio.addProcessor(processor);
    }

    /**
     * Takes a processor {@link #addSoundProcessor} put in back out.
     *
     * @hide
     */
    @RestrictTo(RestrictTo.Scope.LIBRARY)
    @MainThread
    public void removeSoundProcessor(@NonNull AudioProcessor processor) {
        mProAudio.removeProcessor(processor);
    }

    /**
     * Plays a sound of the app's own in place of the platform's shutter click, or the click
     * again for 0. Recordings keep the platform's tones.
     *
     * <p>Where a shutter sound is required this one counts, and plays just as the click would.
     * </p>
     */
    @MainThread
    public void setShutterSound(@RawRes int soundRes) {
        if (postedToMainThread("setShutterSound", () -> setShutterSound(soundRes))) {
            return;
        }
        mCameraModule.setShutterSound(soundRes);
    }

    /** Returns the app's own shutter sound, or 0 for the platform's click. */
    @MainThread
    @RawRes
    public int getShutterSound() {
        return mCameraModule.getShutterSound();
    }

    /**
     * Sets the active flash strategy.
     */
    @MainThread
    public void setFlash(Flash flashMode) {
        if (postedToMainThread("setFlash", () -> setFlash(flashMode))) {
            return;
        }
        mCameraModule.setFlash(flashMode);
    }

    /**
     * Gets the active flash strategy.
     */
    @MainThread
    public Flash getFlash() {
        return mCameraModule.getFlash();
    }

    /**
     * @return True if the camera supports flash.
     */
    @MainThread
    public boolean hasFlash() {
        return mCameraModule.hasFlash();
    }

    /** Sets the requested video dynamic range. */
    @MainThread
    public void setDynamicRange(DynamicRange dynamicRange) {
        if (postedToMainThread("setDynamicRange", () -> setDynamicRange(dynamicRange))) {
            return;
        }
        mCameraModule.setDynamicRange(dynamicRange);
        updateCamera2Route();
    }

    /** Returns the requested video dynamic range. */
    @MainThread
    public DynamicRange getDynamicRange() {
        return mCameraModule.getDynamicRange();
    }

    /** Returns whether the active backend and lens support the requested dynamic range. */
    @MainThread
    public boolean isDynamicRangeSupported(DynamicRange dynamicRange) {
        return mCameraModule.isDynamicRangeSupported(dynamicRange);
    }

    /**
     * Whether the camera now open can show its preview in HDR on this display, as it does while
     * it frames HDR. For tests: whether the preview shows in HDR is the media's and the display's
     * to decide.
     */
    @VisibleForTesting
    @MainThread
    boolean isHdrPreviewSupported() {
        return mCameraModule.isHdrPreviewSupported();
    }

    /**
     * Selects one of the phone maker's own photo modes.
     *
     * @deprecated Use {@link #setPhotoMode}. This sets the extension's mode on the same terms,
     *     except that it runs only through the camera's own processing: a camera without it takes
     *     ordinary pictures.
     */
    @Deprecated
    @MainThread
    public void setExtension(Extension extension) {
        if (extension == null) throw new NullPointerException("extension cannot be null");
        if (postedToMainThread("setExtension", () -> setExtension(extension))) {
            return;
        }
        if (extension != Extension.NONE && extension.photoMode != getPhotoMode()) {
            String busy = whatAPhotoModeWaitsFor();
            if (busy != null) {
                Log.w(TAG, "A photo mode cannot be set while " + busy);
                return;
            }
            // Tracking reads frames, which a photo mode's camera does not hand out.
            mSubjectTracking.release();
            // Nor detections, which let the frames go before the camera takes up the mode.
            suspendDetections();
        }
        mCameraModule.setExtension(extension);
        updateDetections();
    }

    /**
     * Returns the photo mode asked for, as an extension.
     *
     * @deprecated Use {@link #getPhotoMode}.
     */
    @Deprecated
    @MainThread
    public Extension getExtension() {
        return Extension.fromPhotoMode(getPhotoMode());
    }

    /**
     * Returns whether the active camera runs the extension's photo mode through its own
     * processing.
     *
     * @deprecated Use {@link #isPhotoModeSupported}.
     */
    @Deprecated
    @MainThread
    public boolean isExtensionSupported(Extension extension) {
        return mCameraModule.isExtensionSupported(extension);
    }

    /**
     * Takes pictures in a photo mode, such as a night mode, or in none for the camera's ordinary
     * pictures.
     *
     * <p>A mode runs through the phone maker's own processing where the camera has it, and
     * otherwise through the library's, which works on any camera:</p>
     * <ul>
     *     <li>night takes a short burst, lines its frames up and averages them, which cuts the
     *     noise, and brightens the result;</li>
     *     <li>HDR does the same with fewer frames, and lifts the shadows of a contrasty or dim
     *     scene while keeping its highlights and the detail in each, so the picture is never
     *     darker than one taken without it. Where
     *     {@link PictureFormat#ULTRA_HDR} is asked for and written, pictures are Ultra HDR
     *     instead, which keeps the whole range of light already;</li>
     *     <li>auto takes the burst and picks night for a dark scene, HDR for a contrasty one, or
     *     neither, and retouches the faces of a portrait;</li>
     *     <li>face retouch smooths the skin of the faces it finds;</li>
     *     <li>background blur segments the subject out of each frame and blurs what is behind
     *     them, in the preview too where the camera can draw its frames. It needs the app to
     *     include ML Kit's {@code com.google.mlkit:segmentation-selfie}.</li>
     * </ul>
     * <p>{@link #getSupportedPhotoModes} says which modes the active camera can take, either
     * way.</p>
     *
     * <p>The mode is kept across a lens switch and the camera closing and opening again, and
     * applies on whichever camera supports it. A camera that does not takes ordinary pictures,
     * and none of what follows applies there. Changing the mode reconfigures the camera, which
     * can interrupt the preview for a moment.</p>
     *
     * <p>While a mode is on, the camera shows a preview and takes pictures, and does nothing
     * else:</p>
     * <ul>
     *     <li>{@link #startRecording} fails, calling {@link OnVideoCapturedListener#onFailure()};
     *     </li>
     *     <li>{@link #startFrameAnalysis}, {@link #enterBarcodeScanner},
     *     {@link #enterBackgroundReplacement}, {@link #applyFaceMask} and {@link #startPanorama}
     *     return false, and a tap focuses once rather than
     *     {@link #setSubjectTrackingListener following a subject};</li>
     *     <li>{@link #stream} throws, and a {@link #startBurst burst} finishes at once with no
     *     pictures;</li>
     *     <li>the flash never fires, and the torch, low-light boost and stabilization stay off,
     *     each keeping its setting for when the mode is off again;</li>
     *     <li>a {@link #setFrameRenderer renderer} and a
     *     {@link #setCameraTextureProvider texture provider} are kept, but not called;</li>
     *     <li>pictures are JPEGs, and {@link #isPictureFormatSupported} says so. The one
     *     exception is the phone maker's own HDR, which writes {@link PictureFormat#ULTRA_HDR}
     *     where that is asked for and the camera lists it for the mode.</li>
     * </ul>
     *
     * <p>Setting a mode is refused, and changes nothing, while one of those is already running:
     * a recording, a stream, frame analysis, a barcode scan, a background replacement, a face
     * mask, a burst or a panorama. A subject being followed is let go. Turning the mode off is
     * never refused.</p>
     *
     * <p>A mode can take longer to capture than an ordinary picture: a night mode combines
     * frames over a second or more, so the phone should be held still until
     * {@link OnImageCapturedListener} hears of the picture. {@link OnImageCapturedListener}
     * hears of the shutter once, as the first frame is exposed.</p>
     *
     * @param photoMode the mode, or {@link PhotoMode#NONE}
     * @throws IllegalArgumentException for a number that is not a {@link PhotoMode}
     */
    @MainThread
    public void setPhotoMode(@PhotoMode int photoMode) {
        checkPhotoMode(photoMode);
        if (postedToMainThread("setPhotoMode", () -> setPhotoMode(photoMode))) {
            return;
        }
        if (photoMode != PhotoMode.NONE && photoMode != getPhotoMode()) {
            String busy = whatAPhotoModeWaitsFor();
            if (busy != null) {
                Log.w(TAG, "A photo mode cannot be set while " + busy);
                return;
            }
            // Tracking reads frames, which a photo mode's camera does not hand out.
            mSubjectTracking.release();
            // Nor detections, which let the frames go before the camera takes up the mode.
            suspendDetections();
        }
        mCameraModule.setPhotoMode(photoMode);
        // Detections wait while a mode is on, and carry on once it is off.
        updateDetections();
    }

    /**
     * Returns the photo mode asked for, which on a camera without it does nothing. See
     * {@link #setPhotoMode}.
     */
    @PhotoMode
    @MainThread
    public int getPhotoMode() {
        return mCameraModule.getPhotoMode();
    }

    /**
     * Returns whether the active camera can take pictures in a photo mode, through its own
     * processing or the library's. Cameras on one device can differ, so read it once the camera
     * has opened, and again after a lens switch. {@link PhotoMode#NONE} is always supported.
     */
    @MainThread
    public boolean isPhotoModeSupported(@PhotoMode int photoMode) {
        return photoMode >= PhotoMode.NONE && photoMode <= LAST_PHOTO_MODE
                && mCameraModule.isPhotoModeSupported(photoMode);
    }

    /**
     * Asks which photo modes the active camera can take, as {@link #isPhotoModeSupported} says,
     * and hands them to {@code answer} on the main thread as {@link PhotoMode} values, starting
     * with {@link PhotoMode#NONE}. Where the camera's own modes mean asking the phone maker's
     * extension service, which some phones answer slowly or never, that is done off the main
     * thread, so the main thread never waits for it.
     * <p>For camera-compose's Android bridge, which reports what a camera can do the moment it
     * opens, without waiting on the extension service.</p>
     */
    @RestrictTo(RestrictTo.Scope.LIBRARY_GROUP)
    @MainThread
    protected final void askSupportedPhotoModesForLibrary(@NonNull Consumer<int[]> answer) {
        mCameraModule.askSupportedPhotoModes(answer);
    }

    /**
     * Returns the photo modes the active camera can take pictures in, as {@link PhotoMode}
     * values, starting with {@link PhotoMode#NONE}, which is always there. Read it once the
     * camera has opened, and again after a lens switch.
     */
    @NonNull
    @MainThread
    public List<Integer> getSupportedPhotoModes() {
        List<Integer> photoModes = new ArrayList<>();
        for (int photoMode = PhotoMode.NONE; photoMode <= LAST_PHOTO_MODE; photoMode++) {
            if (isPhotoModeSupported(photoMode)) {
                photoModes.add(photoMode);
            }
        }
        return Collections.unmodifiableList(photoModes);
    }

    /**
     * What is running that a photo mode cannot start beside, for the log, or null for nothing.
     */
    @Nullable
    private String whatAPhotoModeWaitsFor() {
        if (isRecording()) {
            return "recording";
        }
        if (mReplacingBackground) {
            return "the background is replaced";
        }
        if (mFaceMask != null) {
            return "a face mask is shown";
        }
        if (isReadingFrames() || mCameraModule.hasCallerStreams()) {
            return "frames are analyzed or streamed";
        }
        if (mBurst != null) {
            return "a burst is taken";
        }
        if (mPanoramaSession != null) {
            return "a panorama is swept";
        }
        return null;
    }

    /**
     * Turns stabilization on or off: the camera steadies the picture against hand shake, in the
     * preview and in recordings, as far as it can.
     *
     * <p>One switch rather than two. A camera may be able to steady one and not the other, and
     * each is then steadied where it can be; which of the two a given camera manages is not
     * something a caller can act on. Steadying digitally can narrow the view slightly.</p>
     *
     * <p>It takes a camera that can steady at least one of the two
     * ({@link #isStabilizationSupported()}). Turning it on while a camera that cannot is open
     * does nothing. A request made before the camera opens is kept, and so is one across a lens
     * switch: it applies on whichever camera can steady.</p>
     *
     * <p>Changing it reconfigures the camera, which can interrupt the preview for a moment. During
     * a recording the change waits: the recording keeps the setting it started with, and the
     * change applies once the recording ends.</p>
     */
    @MainThread
    public void setStabilizationEnabled(boolean enabled) {
        if (postedToMainThread("setStabilizationEnabled", () -> setStabilizationEnabled(enabled))) {
            return;
        }
        mCameraModule.setStabilizationEnabled(enabled);
    }

    /**
     * Returns whether stabilization is turned on. It reports the request, so it can be true on a
     * camera that cannot steady: one switched to after it was turned on, or one opened after it
     * was asked for. See {@link #setStabilizationEnabled}.
     */
    @MainThread
    public boolean isStabilizationEnabled() {
        return mCameraModule.isStabilizationEnabled();
    }

    /**
     * Returns whether the active camera can steady either the preview or a recording. Cameras on
     * one device can differ, so read it once the camera has opened, and again after a lens switch.
     */
    @MainThread
    public boolean isStabilizationSupported() {
        return mCameraModule.isStabilizationSupported();
    }

    /**
     * Picks one kind of stabilization rather than the best available. {@link StabilizationMode#OFF}
     * turns every kind off, the lens's too, where {@code setStabilizationEnabled(false)} leaves
     * the camera's own default. Any other mode turns stabilization on, as
     * {@link #isStabilizationEnabled()} then says. An open camera without the mode, as
     * {@link #getSupportedStabilizationModes()} says, logs and ignores it. Picked while closed,
     * it is kept across lenses, and one that lacks it applies the best it has.
     * {@link #setStabilizationEnabled} goes back to the best available. Changing it reconfigures
     * the camera, as turning stabilization on does.
     */
    @MainThread
    public void setStabilizationMode(@NonNull StabilizationMode mode) {
        if (postedToMainThread("setStabilizationMode", () -> setStabilizationMode(mode))) {
            return;
        }
        mCameraModule.setStabilizationMode(mode);
    }

    /**
     * The mode picked, or with stabilization turned on the best this camera has, or
     * {@link StabilizationMode#OFF}.
     */
    @MainThread
    @NonNull
    public StabilizationMode getStabilizationMode() {
        return mCameraModule.getStabilizationMode();
    }

    /** The modes this camera has, always with {@link StabilizationMode#OFF}. */
    @MainThread
    @NonNull
    public Set<StabilizationMode> getSupportedStabilizationModes() {
        return mCameraModule.getSupportedStabilizationModes();
    }

    /**
     * How much the camera reduces noise, {@link ProcessingLevel#AUTO} by default. It applies to
     * the preview, pictures and recordings. An open camera without the level, as
     * {@link #getSupportedNoiseReductions()} says, logs and ignores it. Set while closed, it is
     * kept across lenses, and one that lacks it keeps its own, as with AUTO.
     */
    @MainThread
    public void setNoiseReduction(@NonNull ProcessingLevel level) {
        if (postedToMainThread("setNoiseReduction", () -> setNoiseReduction(level))) {
            return;
        }
        mCameraModule.setNoiseReduction(level);
    }

    /** The noise reduction set, {@link ProcessingLevel#AUTO} unless one was picked. */
    @MainThread
    @NonNull
    public ProcessingLevel getNoiseReduction() {
        return mCameraModule.getNoiseReduction();
    }

    /** The noise reduction levels this camera has, always with {@link ProcessingLevel#AUTO}. */
    @MainThread
    @NonNull
    public Set<ProcessingLevel> getSupportedNoiseReductions() {
        return mCameraModule.getSupportedNoiseReductions();
    }

    /**
     * How much the camera sharpens edges, {@link ProcessingLevel#AUTO} by default. It applies to
     * the preview, pictures and recordings. An open camera without the level, as
     * {@link #getSupportedSharpenings()} says, logs and ignores it. Set while closed, it is kept
     * across lenses, and one that lacks it keeps its own, as with AUTO.
     */
    @MainThread
    public void setSharpening(@NonNull ProcessingLevel level) {
        if (postedToMainThread("setSharpening", () -> setSharpening(level))) {
            return;
        }
        mCameraModule.setSharpening(level);
    }

    /** The sharpening set, {@link ProcessingLevel#AUTO} unless one was picked. */
    @MainThread
    @NonNull
    public ProcessingLevel getSharpening() {
        return mCameraModule.getSharpening();
    }

    /** The sharpening levels this camera has, always with {@link ProcessingLevel#AUTO}. */
    @MainThread
    @NonNull
    public Set<ProcessingLevel> getSupportedSharpenings() {
        return mCameraModule.getSupportedSharpenings();
    }

    /**
     * Records time-lapses: how many times faster than real time a recording plays back, where 1,
     * the default, records normally.
     *
     * <p>Above 1, a recording keeps one frame in every {@code speed} and plays them back at the
     * normal frame rate, so a minute recorded at 30 plays for two seconds. It has no sound, since
     * sound sped up that far is noise. A maximum duration is the length of the video, not the time
     * it took to record.</p>
     *
     * <p>Read when a recording starts, so a change waits for the next one. A camera that cannot
     * keep one frame in many reports the recording as a failure rather than recording it at the
     * normal speed, and so does a recording asked to be slow motion as well, with
     * {@link #setSlowMotionFrameRate}.</p>
     */
    @MainThread
    public void setTimeLapseSpeed(@IntRange(from = 1) int speed) {
        if (speed < 1) {
            // Checked before posting, so the caller hears of the mistake.
            throw new IllegalArgumentException("Time-lapse speed must be at least 1: " + speed);
        }
        if (postedToMainThread("setTimeLapseSpeed", () -> setTimeLapseSpeed(speed))) {
            return;
        }
        mCameraModule.setTimeLapseSpeed(speed);
    }

    /** Returns how many times faster than real time the next recording plays back. */
    @MainThread
    @IntRange(from = 1)
    public int getTimeLapseSpeed() {
        return mCameraModule.getTimeLapseSpeed();
    }

    /**
     * Makes each picture a motion photo: the picture, with the moments around it as a short silent
     * clip, from about a second and a half before the shutter to a second and a half after, in one
     * JPEG that
     * galleries play. {@link com.xlythe.view.camera.viewer.MediaView} plays the clip while the
     * picture is held.
     *
     * <p>The picture is taken as it would be otherwise, at the same size and with the same Exif,
     * and the clip is turned and mirrored the way the picture is. Because the clip starts before
     * the shutter, the camera keeps a few seconds of video while this is on, which costs some
     * battery, and a picture is reported about a second and a half after its shutter, once its
     * clip is in. A
     * clip holds only what the camera saw since it opened.</p>
     *
     * <p>It takes a camera that can take motion photos ({@link #isMotionPhotoSupported()}). A
     * request made before the camera opens is kept, and so is one across a lens switch. Pictures
     * are taken without a clip while recording or streaming, in a {@link PictureFormat} other than
     * JPEG, while frames are drawn by a {@link FrameRenderer}, a filter or a replaced background,
     * and with an {@link Extension}.</p>
     *
     * <p>Changing it reconfigures the camera, which can interrupt the preview for a moment. During
     * a recording the change waits until the recording ends.</p>
     */
    @MainThread
    public void setMotionPhotoEnabled(boolean enabled) {
        if (postedToMainThread("setMotionPhotoEnabled", () -> setMotionPhotoEnabled(enabled))) {
            return;
        }
        mCameraModule.setMotionPhotoEnabled(enabled);
    }

    /**
     * Returns whether motion photos are turned on. It reports the request, so it can be true on a
     * camera that cannot take them. See {@link #setMotionPhotoEnabled}.
     */
    @MainThread
    public boolean isMotionPhotoEnabled() {
        return mCameraModule.isMotionPhotoEnabled();
    }

    /**
     * Returns whether the active camera can take motion photos. Cameras on one device can differ,
     * so read it once the camera has opened, and again after a lens switch.
     */
    @MainThread
    public boolean isMotionPhotoSupported() {
        return mCameraModule.isMotionPhotoSupported();
    }

    /**
     * Shifts the camera's automatic exposure brighter or darker than it would choose by itself.
     *
     * <p>This biases auto-exposure rather than replacing it: the camera keeps metering the scene
     * and setting its own exposure time and sensitivity, then aims above (positive) or below
     * (negative) the exposure it metered. The shift applies to the preview, to pictures and to
     * recordings alike.</p>
     *
     * <p>The value is an index, not a number of stops. 0 is no compensation, and each step is
     * worth {@link #getExposureCompensationStep()} EV, so the shift in EV is the index times the
     * step. Cameras typically step in 1/3 or 1/6 EV and reach about 2 to 4 EV either way: with a
     * step of 1/6, index 6 is +1 EV and index -3 is -0.5 EV.</p>
     *
     * <p>The camera accepts indexes from {@link #getMinExposureCompensation()} to
     * {@link #getMaxExposureCompensation()} inclusive, and clamps one outside that range to the
     * nearer end. Where {@link #isExposureCompensationSupported()} is false, both ends are 0 and
     * the call does nothing while that camera is open.</p>
     *
     * <p>The range and the step belong to the active camera, so read them once it has opened. An
     * index set before then is kept as given, and clamped to the range of the camera that opens.
     * A lens switch keeps the index, clamped to the new camera's range, and switching back does
     * not undo that clamp. Cameras can step differently, so the same index can be a different
     * number of EV on the new lens. A camera that cannot compensate leaves the index unapplied,
     * and the next camera that can applies it.</p>
     *
     * <p>A new index takes effect within a frame or two, during a recording as well: the recording
     * carries on, and its exposure changes from that point.</p>
     *
     * @param exposureCompensation the index, where 0 is the exposure the camera would choose by
     *     itself
     */
    @MainThread
    public void setExposureCompensation(int exposureCompensation) {
        if (postedToMainThread("setExposureCompensation",
                () -> setExposureCompensation(exposureCompensation))) {
            return;
        }
        mCameraModule.setExposureCompensation(exposureCompensation);
    }

    /**
     * Returns the exposure compensation index the camera is using, or with no camera open, the one
     * it will apply, held to its range, once it opens. 0 is no compensation.
     *
     * <p>A camera can take a frame or two to accept a new index, and this reports the previous
     * one until it has. On a camera that cannot compensate, it is the index kept for the next
     * camera that can. Multiply it by {@link #getExposureCompensationStep()} for the shift in EV.
     * See {@link #setExposureCompensation}.</p>
     */
    @MainThread
    public int getExposureCompensation() {
        return mCameraModule.getExposureCompensation();
    }

    /**
     * Returns the lowest exposure compensation index the active camera accepts, the one that
     * darkens the picture the most; times {@link #getExposureCompensationStep()}, it is the
     * furthest in EV the exposure can go below what the camera would choose. 0 where
     * {@link #isExposureCompensationSupported()} is false.
     *
     * <p>Read it once the camera has opened, and again after a lens switch. See
     * {@link #setExposureCompensation}.</p>
     */
    @MainThread
    public int getMinExposureCompensation() {
        return mCameraModule.getMinExposureCompensation();
    }

    /**
     * Returns the highest exposure compensation index the active camera accepts, the one that
     * brightens the picture the most; times {@link #getExposureCompensationStep()}, it is the
     * furthest in EV the exposure can go above what the camera would choose. 0 where
     * {@link #isExposureCompensationSupported()} is false.
     *
     * <p>Read it once the camera has opened, and again after a lens switch. See
     * {@link #setExposureCompensation}.</p>
     */
    @MainThread
    public int getMaxExposureCompensation() {
        return mCameraModule.getMaxExposureCompensation();
    }

    /**
     * Returns how many EV (stops of light) one exposure compensation index is worth on the active
     * camera, or 0 where {@link #isExposureCompensationSupported()} is false.
     *
     * <p>Cameras usually step in thirds or sixths of a stop. Multiply an index by the step for the
     * shift it makes in EV: with a step of 1/3, index -2 darkens by 2/3 EV, and with a step of 1/6,
     * index 6 brightens by 1 EV. That is the number to show a user, since an index on its own
     * means something different on each camera.</p>
     *
     * <p>The step belongs to the active camera, so read it once the camera has opened, and again
     * after a lens switch: two cameras on one device can step differently.</p>
     */
    @MainThread
    public float getExposureCompensationStep() {
        return mCameraModule.getExposureCompensationStep();
    }

    /**
     * Returns whether the active camera can shift its automatic exposure through
     * {@link #setExposureCompensation}. Where it cannot, the minimum, the maximum and the step are
     * all 0, and an index set while that camera is open does nothing.
     *
     * <p>Cameras on one device can differ, so read it once the camera has opened, and again after
     * a lens switch.</p>
     */
    @MainThread
    public boolean isExposureCompensationSupported() {
        return mCameraModule.isExposureCompensationSupported();
    }

    /**
     * Holds the camera's automatic exposure where it has settled, or lets it follow the scene
     * again. Off by default.
     *
     * <p>While held, the exposure stays put as the scene brightens or darkens, as a camera app's
     * AE lock does; {@link #setExposureCompensation} still shifts it. It takes a camera that can
     * hold its exposure ({@link #isExposureLockSupported()}); on one that cannot, the request is
     * kept and does nothing. A request made before the camera opens is kept, and so is one across
     * a lens switch: the camera that opens holds whatever exposure it settles on first.</p>
     */
    @MainThread
    public void setExposureLocked(boolean locked) {
        if (postedToMainThread("setExposureLocked", () -> setExposureLocked(locked))) {
            return;
        }
        mCameraModule.setAppExposureLocked(locked);
    }

    /**
     * Returns whether {@link #setExposureLocked} holds the exposure. It reports the request, so a
     * long press holding the exposure ({@link Gesture#LONG_PRESS_LOCK}) leaves it false.
     */
    @MainThread
    public boolean isExposureLocked() {
        return mCameraModule.isAppExposureLocked();
    }

    /** Returns whether the active camera can hold its automatic exposure. */
    @MainThread
    public boolean isExposureLockSupported() {
        return mCameraModule.canLockExposure();
    }

    /**
     * Holds the camera's automatic white balance where it has settled, or lets it follow the
     * light again. Off by default.
     *
     * <p>While held, colours stay as they are when the light changes, so a scene lit by mixed
     * light does not drift as the camera moves. It takes a camera that can hold its white balance
     * ({@link #isWhiteBalanceLockSupported()}); on one that cannot, the request is kept and does
     * nothing. It is kept before the camera opens and across a lens switch, as
     * {@link #setExposureLocked} is.</p>
     */
    @MainThread
    public void setWhiteBalanceLocked(boolean locked) {
        if (postedToMainThread("setWhiteBalanceLocked", () -> setWhiteBalanceLocked(locked))) {
            return;
        }
        mCameraModule.setAppWhiteBalanceLocked(locked);
    }

    /** Returns whether {@link #setWhiteBalanceLocked} holds the white balance. */
    @MainThread
    public boolean isWhiteBalanceLocked() {
        return mCameraModule.isAppWhiteBalanceLocked();
    }

    /** Returns whether the active camera can hold its automatic white balance. */
    @MainThread
    public boolean isWhiteBalanceLockSupported() {
        return mCameraModule.canLockWhiteBalance();
    }

    /**
     * Holds the focus where it is, or lets the camera focus continuously again. Off by default.
     *
     * <p>While held, the camera stops refocusing as the scene moves; {@link #focus(Rect, Rect)}
     * and a tap on the preview still focus on a point, and the focus is then held there. It
     * takes a camera that can focus ({@link #isFocusSupported()}); on one that cannot, the request
     * is kept and does nothing. It is kept before the camera opens and across a lens switch, as
     * {@link #setExposureLocked} is.</p>
     */
    @MainThread
    public void setFocusLocked(boolean locked) {
        if (postedToMainThread("setFocusLocked", () -> setFocusLocked(locked))) {
            return;
        }
        mCameraModule.setAppFocusLocked(locked);
    }

    /**
     * Returns whether {@link #setFocusLocked} holds the focus. It reports the request, so a long
     * press holding the focus ({@link Gesture#LONG_PRESS_LOCK}) leaves it false.
     */
    @MainThread
    public boolean isFocusLocked() {
        return mCameraModule.isAppFocusLocked();
    }

    /**
     * Chooses how the camera meters the scene to set its exposure. {@link Metering#MATRIX} by
     * default.
     *
     * <p>A camera that cannot meter the way asked ({@link #getSupportedMetering()}) keeps metering
     * the whole frame, and the choice is kept for the next camera that can. It is kept before the
     * camera opens and across a lens switch, and saved with the view's state.</p>
     */
    @MainThread
    public void setMetering(@NonNull Metering metering) {
        if (postedToMainThread("setMetering", () -> setMetering(metering))) {
            return;
        }
        mCameraModule.setMetering(metering);
    }

    /** Returns how the camera meters the scene. See {@link #setMetering}. */
    @MainThread
    @NonNull
    public Metering getMetering() {
        return mCameraModule.getMetering();
    }

    /**
     * Returns the ways the active camera can meter: always {@link Metering#MATRIX}, and the
     * others on a camera that can be told where to meter.
     */
    @MainThread
    @NonNull
    public Set<Metering> getSupportedMetering() {
        return mCameraModule.getSupportedMetering();
    }

    /**
     * Balances white for a kind of light, or with {@link WhiteBalance#AUTO}, the default, leaves
     * it to the camera. It applies to the preview, to pictures and to recordings alike.
     *
     * <p>A colour temperature from {@link #setColorTemperature} takes the place of the preset
     * while it is set. A camera that doesn't offer the preset, as
     * {@link #getSupportedWhiteBalances()} says, balances white itself, and the next camera that
     * offers it applies it.</p>
     *
     * <p>It is kept from before the camera opens and across a lens switch, and saved with the
     * view's state.</p>
     */
    @MainThread
    public void setWhiteBalance(@NonNull WhiteBalance whiteBalance) {
        if (postedToMainThread("setWhiteBalance", () -> setWhiteBalance(whiteBalance))) {
            return;
        }
        mCameraModule.setWhiteBalance(whiteBalance);
    }

    /**
     * Returns the white balance preset asked for, whether or not the active camera offers it.
     * See {@link #setWhiteBalance}.
     */
    @MainThread
    @NonNull
    public WhiteBalance getWhiteBalance() {
        return mCameraModule.getWhiteBalance();
    }

    /**
     * Returns the white balance presets the active camera offers, which always include
     * {@link WhiteBalance#AUTO}. Read it once the camera has opened, and again after a lens
     * switch.
     */
    @MainThread
    @NonNull
    public Set<WhiteBalance> getSupportedWhiteBalances() {
        return mCameraModule.getSupportedWhiteBalances();
    }

    /**
     * Balances white for light of a colour temperature, in kelvin, as a pro camera's K setting
     * does: about 2800 K for household bulbs, 5500 K for daylight and 7500 K for shade. The
     * camera's own white balance is off while it is set, and {@link #COLOR_TEMPERATURE_AUTO} hands
     * white balance back to the preset from {@link #setWhiteBalance}.
     *
     * <p>A lower temperature makes the picture bluer, to make up for warm light, and a higher one
     * makes it warmer. The active camera takes temperatures from
     * {@link #getMinColorTemperature()} to {@link #getMaxColorTemperature()}, and one outside
     * them at the nearer end. Where {@link #isColorTemperatureSupported()} is false, the camera
     * balances white by the preset, and the next camera that can applies the temperature.</p>
     *
     * <p>It is kept from before the camera opens and across a lens switch, and saved with the
     * view's state.</p>
     *
     * @param kelvin the colour temperature of the light, or {@link #COLOR_TEMPERATURE_AUTO}
     */
    @MainThread
    public void setColorTemperature(@IntRange(from = 0) int kelvin) {
        if (postedToMainThread("setColorTemperature", () -> setColorTemperature(kelvin))) {
            return;
        }
        mCameraModule.setColorTemperature(kelvin);
    }

    /**
     * Returns the colour temperature asked for, in kelvin, as it was given, or
     * {@link #COLOR_TEMPERATURE_AUTO}. See {@link #setColorTemperature}.
     */
    @MainThread
    public int getColorTemperature() {
        return mCameraModule.getColorTemperature();
    }

    /**
     * Returns the lowest colour temperature the active camera balances white for, in kelvin, or 0
     * where {@link #isColorTemperatureSupported()} is false.
     */
    @MainThread
    public int getMinColorTemperature() {
        return mCameraModule.getMinColorTemperature();
    }

    /**
     * Returns the highest colour temperature the active camera balances white for, in kelvin, or
     * 0 where {@link #isColorTemperatureSupported()} is false.
     */
    @MainThread
    public int getMaxColorTemperature() {
        return mCameraModule.getMaxColorTemperature();
    }

    /**
     * Returns whether the active camera balances white for a colour temperature from
     * {@link #setColorTemperature}. Cameras on one device can differ, so read it once the camera
     * has opened, and again after a lens switch.
     */
    @MainThread
    public boolean isColorTemperatureSupported() {
        return mCameraModule.isColorTemperatureSupported();
    }

    /**
     * Tints a colour temperature from {@link #setColorTemperature} towards green or magenta, as a
     * photo editor's tint does, for light that is off a black body's, such as a fluorescent
     * tube's: from -50, the greenest, to 50, the most magenta. 0, the default, is none, and a tint
     * outside the range is taken at the nearer end. 50 balances for light 0.01 D_uv greener than a
     * black body's, as Camera2 defines it.
     *
     * <p>It applies only with a colour temperature, and is kept and saved as that is.</p>
     */
    @MainThread
    public void setColorTint(@IntRange(from = -50, to = 50) int tint) {
        if (postedToMainThread("setColorTint", () -> setColorTint(tint))) {
            return;
        }
        mCameraModule.setColorTint(tint);
    }

    /** Returns the tint to a colour temperature, from -50 to 50. See {@link #setColorTint}. */
    @MainThread
    public int getColorTint() {
        return mCameraModule.getColorTint();
    }

    /**
     * Exposes at this ISO, from {@link #getMinIso()} to {@link #getMaxIso()}, or leaves it to the
     * camera with {@link #ISO_AUTO}, the default.
     *
     * <p>With the exposure time also set ({@link #setExposureTime}), both are the app's, as in a
     * camera app's manual mode. With only one set, the other is worked out to keep the exposure the
     * camera's own metering last chose, shifted by {@link #setExposureCompensation}; it does not
     * follow the scene after that. It takes a camera that exposes as told
     * ({@link #isManualExposureSupported()}); on one that cannot, the request is kept and does
     * nothing. A value outside the range is held to it. It is kept before the camera opens and
     * across a lens switch, and saved with the view's state. While the ISO or exposure time is
     * set, {@link Flash#AUTO} does not fire.</p>
     */
    @MainThread
    public void setIso(int iso) {
        if (postedToMainThread("setIso", () -> setIso(iso))) {
            return;
        }
        if (iso < 0) {
            throw new IllegalArgumentException("ISO must be ISO_AUTO or positive, not " + iso);
        }
        mCameraModule.setIso(iso);
    }

    /** Returns the ISO {@link #setIso} asked for, or {@link #ISO_AUTO}. */
    @MainThread
    public int getIso() {
        return mCameraModule.getIso();
    }

    /** Returns the lowest ISO the active camera takes, or 0 where it takes none. */
    @MainThread
    public int getMinIso() {
        return mCameraModule.getMinIso();
    }

    /** Returns the highest ISO the active camera takes, or 0 where it takes none. */
    @MainThread
    public int getMaxIso() {
        return mCameraModule.getMaxIso();
    }

    /**
     * Exposes each frame for this long, from {@link #getMinExposureTime} to
     * {@link #getMaxExposureTime}, or leaves it to the camera with {@link #EXPOSURE_TIME_AUTO}, the
     * default. See {@link #setIso} for how the two work together.
     *
     * <p>A preview and a recording can't expose a frame for longer than they show one, so a time
     * longer than that is the picture's: for a night sky or light trails, up to the camera's
     * longest. The preview meanwhile exposes as long as a frame allows and makes up the rest of the
     * light with ISO, as far as the camera's range goes. A recording holds its exposure time to
     * the frame's, so 1/48 s at 24 frames a second is a 180 degree shutter.</p>
     *
     * @param time how long, or {@link #EXPOSURE_TIME_AUTO}
     * @param unit the unit {@code time} is in
     */
    @MainThread
    public void setExposureTime(long time, @NonNull TimeUnit unit) {
        if (postedToMainThread("setExposureTime", () -> setExposureTime(time, unit))) {
            return;
        }
        if (time < 0) {
            throw new IllegalArgumentException(
                    "Exposure time must be EXPOSURE_TIME_AUTO or positive, not " + time);
        }
        mCameraModule.setExposureTimeNanos(unit.toNanos(time));
    }

    /**
     * Returns the exposure time {@link #setExposureTime} asked for, in the unit asked for, or
     * {@link #EXPOSURE_TIME_AUTO}. A coarser unit rounds down.
     */
    @MainThread
    public long getExposureTime(@NonNull TimeUnit unit) {
        return unit.convert(mCameraModule.getExposureTimeNanos(), TimeUnit.NANOSECONDS);
    }

    /** Returns the shortest exposure time the active camera takes, or 0 where it takes none. */
    @MainThread
    public long getMinExposureTime(@NonNull TimeUnit unit) {
        return unit.convert(mCameraModule.getMinExposureTimeNanos(), TimeUnit.NANOSECONDS);
    }

    /**
     * Returns the longest exposure time the active camera takes for a picture, or 0 where it takes
     * none. A preview and a recording expose for at most a frame's time.
     */
    @MainThread
    public long getMaxExposureTime(@NonNull TimeUnit unit) {
        return unit.convert(mCameraModule.getMaxExposureTimeNanos(), TimeUnit.NANOSECONDS);
    }

    /**
     * Returns whether the active camera exposes at an ISO and for a time of the app's, which
     * {@link #setIso} and {@link #setExposureTime} need. Cameras on one device can differ.
     */
    @MainThread
    public boolean isManualExposureSupported() {
        return mCameraModule.isManualExposureSupported();
    }

    /** Hears what the camera is doing as it frames. See {@link #setOnCameraReadingsListener}. */
    public interface OnCameraReadingsListener {
        /** Called on the main thread with the camera's latest readings. */
        @MainThread
        void onCameraReadings(@NonNull CameraReadings readings);
    }

    /**
     * Reports what the camera is doing as it frames, for a pro camera's readout: the ISO and
     * exposure time, where it is focused and the colour temperature, whether the camera chose
     * them or the app did. At most four times a second, and only when something changed; a
     * camera that reports none of them is never heard from. Null stops it.
     */
    @MainThread
    public void setOnCameraReadingsListener(@Nullable OnCameraReadingsListener listener) {
        if (postedToMainThread("setOnCameraReadingsListener",
                () -> setOnCameraReadingsListener(listener))) {
            return;
        }
        boolean changed = (mCameraReadingsListener == null) != (listener == null);
        mCameraReadingsListener = listener;
        if (changed) {
            mCameraModule.onReadingsWanted();
        }
    }

    /** Whether something listens to the camera's readings. */
    @MainThread
    boolean hasCameraReadingsListener() {
        return mCameraReadingsListener != null;
    }

    /** Called by the active backend, on the main thread. */
    @MainThread
    void onCameraReadings(@NonNull CameraReadings readings) {
        OnCameraReadingsListener listener = mCameraReadingsListener;
        if (listener != null) {
            listener.onCameraReadings(readings);
        }
    }

    /**
     * Turns the flash on as a steady light, or off.
     *
     * <p>A lit torch stays on until it is turned off: through the preview, while a picture is
     * taken and while recording. Closing the camera puts it out, and the camera lights it again
     * when it reopens. It is separate from {@link #setFlash}, which fires the flash for a
     * picture.</p>
     *
     * <p>It takes a camera with a flash ({@link #hasFlash()}), which front cameras usually lack.
     * Turning it on while a camera without one is open does nothing. A request made before the
     * camera opens is kept, and so is one across a lens switch: the torch stays dark on a camera
     * without a flash and lights on the next one with. It can be turned on and off during a
     * recording.</p>
     *
     * <p>The torch and low-light boost cannot be on together, since each takes over the camera's
     * automatic exposure, so turning the torch on turns low-light boost off.</p>
     */
    @MainThread
    public void setTorchEnabled(boolean enabled) {
        if (postedToMainThread("setTorchEnabled", () -> setTorchEnabled(enabled))) {
            return;
        }
        mCameraModule.setTorchEnabled(enabled);
    }

    /**
     * Returns whether the torch is turned on. It reports the request, so it can be true while the
     * torch is dark: before the camera opens, or on a lens without a flash that was switched to
     * after it was lit. See {@link #setTorchEnabled}.
     */
    @MainThread
    public boolean isTorchEnabled() {
        return mCameraModule.isTorchEnabled();
    }

    /**
     * Turns low-light boost on or off. In a dark scene the camera then brightens the preview and
     * recordings beyond what its usual automatic exposure reaches, for which it may lower the
     * frame rate.
     *
     * <p>It takes a camera that offers it ({@link #isLowLightBoostSupported()}), which many do
     * not. Turning it on while a camera without it is open does nothing. A request made before the
     * camera opens is kept, and so is one across a lens switch: it applies on whichever camera
     * offers it. It can be turned on and off during a recording.</p>
     *
     * <p>Low-light boost and the torch cannot be on together, since each takes over the camera's
     * automatic exposure, so turning low-light boost on turns the torch off.</p>
     */
    @MainThread
    public void setLowLightBoostEnabled(boolean enabled) {
        if (postedToMainThread("setLowLightBoostEnabled", () -> setLowLightBoostEnabled(enabled))) {
            return;
        }
        mCameraModule.setLowLightBoostEnabled(enabled);
    }

    /**
     * Returns whether low-light boost is turned on. It reports the request, so it can be true on a
     * camera without it: one switched to after it was turned on, or one opened after it was asked
     * for. See {@link #setLowLightBoostEnabled}.
     */
    @MainThread
    public boolean isLowLightBoostEnabled() {
        return mCameraModule.isLowLightBoostEnabled();
    }

    /**
     * Returns whether the active camera offers low-light boost. Cameras on one device can differ,
     * so read it once the camera has opened, and again after a lens switch.
     */
    @MainThread
    public boolean isLowLightBoostSupported() {
        return mCameraModule.isLowLightBoostSupported();
    }

    @MainThread
    protected int getRelativeCameraOrientation() {
        return mCameraModule.getRelativeCameraOrientation();
    }

    @Override
    protected void onLayout(boolean changed, int left, int top, int right, int bottom) {
        super.onLayout(changed, left, top, right, bottom);
        // The preview fills its texture view, cropped to it, so that is what the user sees of it.
        if (mCountdown != null) {
            mCountdown.setArea(mCameraView.getLeft() - mCountdown.getLeft(),
                    mCameraView.getTop() - mCountdown.getTop(),
                    mCameraView.getRight() - mCountdown.getLeft(),
                    mCameraView.getBottom() - mCountdown.getTop());
        }
        if (mGrid != null) {
            mGrid.setArea(mCameraView.getLeft() - mGrid.getLeft(),
                    mCameraView.getTop() - mGrid.getTop(),
                    mCameraView.getRight() - mGrid.getLeft(),
                    mCameraView.getBottom() - mGrid.getTop());
        }
        if (mLevel != null) {
            mLevel.setArea(mCameraView.getLeft() - mLevel.getLeft(),
                    mCameraView.getTop() - mLevel.getTop(),
                    mCameraView.getRight() - mLevel.getLeft(),
                    mCameraView.getBottom() - mLevel.getTop());
        }
        if (changed) {
            // The transform is re-aimed on every pass, so the preview keeps showing the scene at
            // the right shape throughout. Reconfiguring the camera waits: a resize arrives as a
            // run of layout passes, and a backend that rebuilds its session for each one pays for
            // a whole camera session per frame of an animation.
            onLayoutChanged();
            mHandler.removeCallbacks(mLayoutSettledRunnable);
            mHandler.postDelayed(mLayoutSettledRunnable, LAYOUT_SETTLE_DELAY_MILLIS);
        }
    }

    /** Re-aims the preview at the bounds of a layout pass. Called for every one that changed. */
    @MainThread
    protected void onLayoutChanged() {
        if (postedToMainThread("onLayoutChanged", () -> onLayoutChanged())) {
            return;
        }
        mCameraModule.onLayoutChanged();
    }

    /**
     * Lets the camera reconfigure itself for the size the view settled at.
     *
     * <p>Called once {@link #LAYOUT_SETTLE_DELAY_MILLIS} has passed with no further change, so a
     * resize costs one reconfiguration rather than one per layout pass.</p>
     */
    @MainThread
    protected void onLayoutSettled() {
        if (postedToMainThread("onLayoutSettled", () -> onLayoutSettled())) {
            return;
        }
        mCameraModule.onLayoutSettled();
    }

    @Override
    protected void onAttachedToWindow() {
        super.onAttachedToWindow();
        if (Build.VERSION.SDK_INT >= 17) {
            if (mRotationWatcher == null) {
                mRotationWatcher = new RotationWatcher(getContext(), this::onDeviceTurned);
            }
            ((RotationWatcher) mRotationWatcher).start(mHandler);
        }
    }

    /**
     * Turns the preview with the device's screen, without closing the camera: the same re-aim a
     * layout pass makes, plus whatever the backend fixed when it opened, such as the old camera
     * API's display orientation. A quarter turn also changes the view's size, and the layout pass
     * that follows settles that as any resize.
     */
    @MainThread
    private void onDeviceTurned() {
        if (!isOpen()) {
            return;
        }
        mCameraModule.onDeviceTurned();
    }

    @Override
    protected void onDetachedFromWindow() {
        super.onDetachedFromWindow();
        if (Build.VERSION.SDK_INT >= 17 && mRotationWatcher != null) {
            ((RotationWatcher) mRotationWatcher).stop();
        }
        // Nothing to reconfigure for a view that is no longer on screen, and the next layout pass
        // after it comes back will ask again.
        mHandler.removeCallbacks(mLayoutSettledRunnable);
        cancelCapture();
        mShutterKeys.cancel();
        // The window outlives the view, and should not stay in HDR on its behalf.
        mHdrStreams.reset();
    }

    @Override
    protected void onWindowVisibilityChanged(int visibility) {
        super.onWindowVisibilityChanged(visibility);
        // Leaving the app hides the window, and a capture of a scene nobody is framing is not
        // wanted.
        if (visibility != VISIBLE) {
            cancelCapture();
        }
    }

    @Override
    protected void onFocusChanged(boolean gainFocus, int direction,
            @Nullable Rect previouslyFocusedRect) {
        super.onFocusChanged(gainFocus, direction, previouslyFocusedRect);
        if (!gainFocus) {
            mShutterKeys.cancel();
        }
    }

    /**
     * Turns hardware and keyboard keys into the shutter, as a phone's own camera app does:
     *
     * <ul>
     *   <li>The camera key ({@link KeyEvent#KEYCODE_CAMERA}), Space and Enter, and a headset's
     *   button ({@link KeyEvent#KEYCODE_HEADSETHOOK}, {@link KeyEvent#KEYCODE_MEDIA_PLAY_PAUSE}),
     *   which is what a Bluetooth selfie remote sends besides volume up.</li>
     *   <li>The volume keys, once {@link #setVolumeKeysEnabled} turns them on.</li>
     *   <li>A camera's half-pressed shutter ({@link KeyEvent#KEYCODE_FOCUS}) focuses on the
     *   middle of the preview.</li>
     * </ul>
     *
     * <p>A key pressed and let go takes a picture, as {@link #takePicture()} does. Held, it does
     * what {@link #setKeyHoldAction} says until it is let go. Keys reach the view while it has
     * focus; an activity that wants them everywhere passes them on from its own
     * {@code onKeyDown} and {@code onKeyUp}.</p>
     */
    @Override
    public boolean onKeyDown(int keyCode, KeyEvent event) {
        if (keyCode == KeyEvent.KEYCODE_FOCUS) {
            if (event.getRepeatCount() == 0) {
                focusOnCenter();
            }
            return true;
        }
        if (!isShutterKey(keyCode)) {
            return super.onKeyDown(keyCode, event);
        }
        // A key held repeats its down; only the first counts.
        if (event.getRepeatCount() == 0) {
            mShutterKeys.press(keyCode);
        }
        return true;
    }

    @Override
    public boolean onKeyUp(int keyCode, KeyEvent event) {
        if (keyCode == KeyEvent.KEYCODE_FOCUS) {
            return true;
        }
        if (!isShutterKey(keyCode)) {
            return super.onKeyUp(keyCode, event);
        }
        if (event.isCanceled()) {
            mShutterKeys.cancel();
        } else {
            mShutterKeys.release(keyCode);
        }
        return true;
    }

    /**
     * Whether a key works the shutter now. None does while a capture waits for confirmation, so
     * the app can give the keys to its own confirm and reject.
     */
    private boolean isShutterKey(int keyCode) {
        if (isImageConfirmationPending() || isVideoConfirmationPending()) {
            return false;
        }
        switch (keyCode) {
            case KeyEvent.KEYCODE_CAMERA:
            case KeyEvent.KEYCODE_SPACE:
            case KeyEvent.KEYCODE_ENTER:
            case KeyEvent.KEYCODE_NUMPAD_ENTER:
            case KeyEvent.KEYCODE_DPAD_CENTER:
            case KeyEvent.KEYCODE_HEADSETHOOK:
            case KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE:
                return true;
            case KeyEvent.KEYCODE_VOLUME_UP:
            case KeyEvent.KEYCODE_VOLUME_DOWN:
                return mVolumeKeysEnabled;
            default:
                return false;
        }
    }

    /** Focuses and meters on the middle of the preview, as a half-pressed shutter does. */
    private void focusOnCenter() {
        float x = getWidth() / 2f;
        float y = getHeight() / 2f;
        Rect focusArea = meteringArea(x, y, 1f);
        Rect meteringArea = meteringArea(x, y, 1.5f);
        if (area(focusArea) != 0 && area(meteringArea) != 0) {
            focus(focusArea, meteringArea);
        }
    }

    /**
     * Lets the volume keys work the shutter, as they do in Pixel and Samsung cameras and for a
     * Bluetooth selfie remote, which sends volume up. Off by default, because it takes the keys
     * from the system's volume control while the view has them.
     */
    @MainThread
    public void setVolumeKeysEnabled(boolean enabled) {
        if (postedToMainThread("setVolumeKeysEnabled", () -> setVolumeKeysEnabled(enabled))) {
            return;
        }
        mVolumeKeysEnabled = enabled;
    }

    /** Whether the volume keys work the shutter. See {@link #setVolumeKeysEnabled}. */
    @MainThread
    public boolean isVolumeKeysEnabled() {
        return mVolumeKeysEnabled;
    }

    /**
     * Chooses what holding a shutter key, or the stylus's button, does: {@link KeyHoldAction#RECORD}
     * by default, as on Pixel cameras, or {@link KeyHoldAction#BURST}, as on Samsung's.
     */
    @MainThread
    public void setKeyHoldAction(@NonNull KeyHoldAction action) {
        if (postedToMainThread("setKeyHoldAction", () -> setKeyHoldAction(action))) {
            return;
        }
        mKeyHoldAction = action;
    }

    /** What holding a shutter key does. See {@link #setKeyHoldAction}. */
    @MainThread
    @NonNull
    public KeyHoldAction getKeyHoldAction() {
        return mKeyHoldAction;
    }

    /** What a shutter key does once it has been held past the long-press timeout. */
    public enum KeyHoldAction {
        /** Nothing more: the picture is taken when the key is let go, however long it was held. */
        NONE,
        /**
         * Records through {@link #startRecording()}, as a pressed key takes its picture through
         * {@link #takePicture()}, until the key is let go: a subclass that overrides either
         * decides where the key's captures go. Without
         * {@link Manifest.permission#RECORD_AUDIO} the hold takes a picture instead.
         */
        RECORD,
        /**
         * Takes a burst, filed in the gallery as {@link #startBurst(int, OnBurstListener)} files
         * one, until the key is let go. Each picture reaches
         * {@link OnImageCapturedListener#onImageSaved(Uri)}.
         */
        BURST
    }

    /** The most pictures a burst held on a key takes, as many as Samsung's camera app allows. */
    @VisibleForTesting
    static final int MAX_KEY_BURST = 100;

    /** What shutter key presses come to. */
    private final class ShutterKeyActions implements ShutterKeys.Actions {
        @Override
        public void onShutter() {
            takePicture();
        }

        /**
         * Starts what a held key does. A recording starts through {@link #startRecording()}, as
         * a pressed key's picture is taken through {@link #takePicture()}, so a subclass that
         * records into files of its own records a held key's video there too.
         *
         * <p>Suppressed because the microphone is checked here first, which lint can't take for
         * the permission: the library's manifest declares none, so lint asks for it wherever the
         * call is.</p>
         */
        @SuppressLint("MissingPermission")
        @Override
        public boolean onHoldStarted() {
            if (!isOpen() || isRecording() || mBurst != null) {
                return false;
            }
            switch (mKeyHoldAction) {
                case RECORD:
                    if (ContextCompat.checkSelfPermission(getContext(),
                            Manifest.permission.RECORD_AUDIO)
                            != PackageManager.PERMISSION_GRANTED) {
                        return false;
                    }
                    mKeyHoldInProgress = KeyHoldAction.RECORD;
                    startRecording();
                    return true;
                case BURST:
                    mKeyHoldInProgress = KeyHoldAction.BURST;
                    startBurst(MAX_KEY_BURST, new OnBurstListener() {
                        @Override
                        public void onBurstImageSaved(@NonNull Uri uri) {
                            OnImageCapturedListener listener = getOnImageCapturedListener();
                            if (listener != null) {
                                listener.onImageSaved(uri);
                            }
                        }

                        @Override
                        public void onBurstFinished(int count) {}
                    });
                    return true;
                case NONE:
                default:
                    return false;
            }
        }

        @Override
        public void onHoldEnded() {
            KeyHoldAction held = mKeyHoldInProgress;
            mKeyHoldInProgress = null;
            if (held == KeyHoldAction.RECORD && (isRecording() || isCountingDown())) {
                // Stops the recording, or cancels the count down to it.
                stopRecording();
            } else if (held == KeyHoldAction.BURST) {
                stopBurst();
            }
        }
    }

    /**
     * Hears the stylus's primary button pressed while the pen hovers, which arrives as a hover
     * rather than at {@link #onTouchEvent}, and passes it to the shutter.
     */
    @Override
    public boolean onHoverEvent(MotionEvent event) {
        if (onStylusButton(event)) {
            return true;
        }
        return super.onHoverEvent(event);
    }

    /** As {@link #onHoverEvent}, for the button actions a pen sends while it hovers. */
    @Override
    public boolean onGenericMotionEvent(MotionEvent event) {
        if (onStylusButton(event)) {
            return true;
        }
        return super.onGenericMotionEvent(event);
    }

    /**
     * Presses or lets go of the shutter as the stylus's primary button goes down or up, whether
     * the pen hovers or touches. Read from the button state rather than the button actions, which
     * some pens skip while touching.
     *
     * @return whether the event was the button's
     */
    private boolean onStylusButton(MotionEvent event) {
        if (Build.VERSION.SDK_INT < 23) {
            return false;
        }
        boolean down = (event.getButtonState() & MotionEvent.BUTTON_STYLUS_PRIMARY) != 0;
        if (down == mStylusButtonDown) {
            return false;
        }
        mStylusButtonDown = down;
        if (down) {
            mShutterKeys.press(STYLUS_BUTTON);
        } else {
            mShutterKeys.release(STYLUS_BUTTON);
        }
        return true;
    }

    /** Names the stylus's button to {@link #mShutterKeys}, apart from every key code. */
    private static final Object STYLUS_BUTTON = new Object();

    @Override
    public boolean onTouchEvent(MotionEvent event) {
        if (onStylusButton(event)) {
            return true;
        }
        // Disable pinch-to-zoom while a preview is visible.
        if (mImagePendingConfirmation != null
                || mVideoPendingConfirmation != null
                || mCameraModule.isPaused()) {
            return super.onTouchEvent(event);
        }

        // A sweep is placed with the angle of view it started at, so the zoom stays put.
        if (mPanoramaSession == null) {
            mScaleDetector.onTouchEvent(event);
        }
        // Read before the pinch below returns early, since a second finger is what tells a pinch
        // from a swipe.
        Gesture gesture = mPreviewGestures.onTouchEvent(event, getHeight(),
                mEnabledGestures.contains(Gesture.SWIPE_VERTICAL),
                mEnabledGestures.contains(Gesture.DOUBLE_TAP));
        if (gesture == Gesture.DOUBLE_TAP) {
            // The second tap is the gesture's, and neither clicks nor focuses. The first did both.
            mHandler.removeCallbacks(mLongPressRunnable);
            dispatchGesture(gesture);
            return true;
        }
        if (event.getPointerCount() == 2 && isPinchToZoomEnabled() && isZoomSupported()) {
            return true;
        }

        // Camera focus
        switch (event.getAction()) {
            case MotionEvent.ACTION_DOWN:
                mInitialMotionEventX = event.getX();
                mInitialMotionEventY = event.getY();
                mIsLongPressMotionEvent = false;
                mHandler.removeCallbacks(mLongPressRunnable);
                mHandler.postDelayed(mLongPressRunnable, mLongPressTimeout);
                break;
            case MotionEvent.ACTION_MOVE:
                if (movedBeyondTouchSlop(event)) {
                    mHandler.removeCallbacks(mLongPressRunnable);
                }
                break;
            case MotionEvent.ACTION_CANCEL:
                mHandler.removeCallbacks(mLongPressRunnable);
                break;
            case MotionEvent.ACTION_UP:
                mHandler.removeCallbacks(mLongPressRunnable);
                if (!movedBeyondTouchSlop(event) && !mIsLongPressMotionEvent
                        && isCountingDown()) {
                    // While a capture counts down, a tap on the preview stops it.
                    cancelCapture();
                } else if (!movedBeyondTouchSlop(event) && !mIsLongPressMotionEvent) {
                    if (mBarcodeHighlight != null
                            && mBarcodeHighlight.onTap(event.getX(), event.getY())) {
                        // A tap on a code, or beside a lifted one, is the highlight's.
                        break;
                    }
                    if (mSuggestionHighlight != null
                            && mSuggestionHighlight.onTap(event.getX(), event.getY())) {
                        // A tap on an action offered beside a suggestion is the action's.
                        break;
                    }
                    // A tap lets go of what a long press held.
                    releaseLongPressLock();
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.ICE_CREAM_SANDWICH_MR1
                            && hasOnClickListeners()) {
                        performClick();
                    } else if (mSubjectTrackingListener == null || isRecording()
                            || !mSubjectTracking.start(event.getX(), event.getY())) {
                        focusAt(event.getX(), event.getY());
                    }
                }
                break;
        }
        if (gesture != null) {
            dispatchGesture(gesture);
        }
        return true;
    }

    /**
     * Focuses and meters at a point on the preview, then holds both there once the focus has
     * finished, for {@link Gesture#LONG_PRESS_LOCK}.
     */
    @MainThread
    private void lockAt(float x, float y) {
        releaseLongPressLock();
        Rect focusArea = meteringArea(x, y, 1f);
        Rect meteringArea = meteringArea(x, y, 1.5f);
        if (!isFocusSupported() || area(focusArea) == 0 || area(meteringArea) == 0) {
            // Nothing to focus, so the exposure is held where it is.
            holdLongPressLock();
            return;
        }
        mLongPressLockPending = true;
        focus(focusArea, meteringArea);
    }

    /** Holds what a long press asked for, and tells the app. */
    @MainThread
    private void holdLongPressLock() {
        mLongPressLockPending = false;
        mCameraModule.setLongPressLocked(true);
        if (mFocusReticleEnabled && mFocusReticle != null) {
            mFocusReticle.hold();
        }
        dispatchGesture(Gesture.LONG_PRESS_LOCK);
    }

    /** Lets go of what a long press held, or was about to. */
    @MainThread
    private void releaseLongPressLock() {
        mLongPressLockPending = false;
        if (mCameraModule.isLongPressLocked()) {
            mCameraModule.setLongPressLocked(false);
            if (mFocusReticle != null) {
                mFocusReticle.release();
            }
        }
    }

    /** Tells the app's listener about a gesture it turned on. */
    private void dispatchGesture(@NonNull Gesture gesture) {
        OnGestureListener listener = mOnGestureListener;
        if (listener != null) {
            listener.onGesture(gesture);
        }
    }

    private boolean movedBeyondTouchSlop(MotionEvent event) {
        float distanceX = event.getX() - mInitialMotionEventX;
        float distanceY = event.getY() - mInitialMotionEventY;
        return Math.hypot(distanceX, distanceY) > mTouchSlop;
    }

    /**
     * Returns the width * height of the given rect
     */
    private int area(Rect rect) {
        return rect.width() * rect.height();
    }

    /** The area a camera should focus or meter on for a touch at this point on the view. */
    private Rect meteringArea(float x, float y, float coefficient) {
        return TransformMath.meteringArea(x, y, getWidth(), getHeight(),
                mCameraModule.getAreaOrientation(), mCameraModule.isAreaMirrored(),
                mCameraModule.getAreaFrame(), coefficient);
    }

    /**
     * When enabled, the user can pinch the camera to zoom in/out.
     */
    @MainThread
    public void setPinchToZoomEnabled(boolean enabled) {
        if (postedToMainThread("setPinchToZoomEnabled", () -> setPinchToZoomEnabled(enabled))) {
            return;
        }
        mIsPinchToZoomEnabled = enabled;
    }

    /**
     * @return True if pinch to zoom is enabled.
     */
    @MainThread
    public boolean isPinchToZoomEnabled() {
        return mIsPinchToZoomEnabled;
    }

    /**
     * A gesture on the preview that the camera apps people know respond to, reported to an
     * {@link OnGestureListener} once {@link #setGestureEnabled} turns it on. The view does nothing
     * with one itself: what it does is the app's to choose, such as {@link #toggleCamera()}.
     */
    public enum Gesture {
        /**
         * A swipe up or down across the preview, at least a tenth of its height and mostly
         * vertical. Samsung's camera switches between the front and back cameras on it.
         */
        SWIPE_VERTICAL(0),
        /**
         * Two taps in quick succession at about the same place. Instagram and Snapchat switch
         * cameras on it. The first tap still focuses, or clicks, as a tap does; the second only
         * reports the gesture.
         */
        DOUBLE_TAP(1),
        /**
         * A finger held still on the preview past the long-press timeout. Samsung's and Pixel's
         * cameras lock exposure and focus on it, and so does this view while it is turned on: it
         * focuses and meters where the finger is, then holds both there, with the reticle kept
         * up in its locked colour, until the next tap. It is reported once both are held.
         *
         * <p>The hold is the gesture's own, beside {@link #setExposureLocked} and
         * {@link #setFocusLocked}, which it leaves as they are; an app with its own lock UI turns
         * this off and uses those.</p>
         */
        LONG_PRESS_LOCK(2);

        /** Stable saved-state identifier, a bit in the mask {@link #toMask} makes. */
        private final int id;

        Gesture(int id) {
            this.id = id;
        }

        /** The gestures as a mask, one bit per {@link #id}, for saved state. */
        static int toMask(@NonNull Set<Gesture> gestures) {
            int mask = 0;
            for (Gesture gesture : gestures) {
                mask |= 1 << gesture.id;
            }
            return mask;
        }

        /** Whether the mask {@link #toMask} made has this gesture in it. */
        static boolean inMask(int mask, @NonNull Gesture gesture) {
            return (mask & (1 << gesture.id)) != 0;
        }
    }

    /** Hears the gestures {@link #setGestureEnabled} turned on. */
    public interface OnGestureListener {
        /** Called on the main thread as a gesture finishes, as the finger lifts. */
        @MainThread
        void onGesture(@NonNull Gesture gesture);
    }

    /**
     * Turns a gesture on or off. Each is off until turned on, and one that is off leaves the
     * touches it would use to tap-to-focus, pinch-to-zoom and clicks exactly as before. Gestures
     * are not reported while a capture waits for confirmation.
     */
    @MainThread
    public void setGestureEnabled(@NonNull Gesture gesture, boolean enabled) {
        if (postedToMainThread("setGestureEnabled", () -> setGestureEnabled(gesture, enabled))) {
            return;
        }
        if (enabled) {
            mEnabledGestures.add(gesture);
        } else {
            mEnabledGestures.remove(gesture);
        }
    }

    /** Whether a gesture is on. See {@link #setGestureEnabled}. */
    @MainThread
    public boolean isGestureEnabled(@NonNull Gesture gesture) {
        return mEnabledGestures.contains(gesture);
    }

    /** Sets the listener the gestures turned on with {@link #setGestureEnabled} are reported to. */
    @MainThread
    public void setOnGestureListener(@Nullable OnGestureListener listener) {
        if (postedToMainThread("setOnGestureListener", () -> setOnGestureListener(listener))) {
            return;
        }
        mOnGestureListener = listener;
    }

    /**
     * Zooms to a ratio in the camera's own terms, where 1 is the main lens.
     *
     * <p>Held to {@link #getMinZoomRatio()} and {@link #getMaxZoomRatio()}. On a phone with
     * several lenses the camera switches between them as the ratio crosses from one to the next,
     * so the whole range is one smooth zoom.</p>
     */
    @MainThread
    public void setZoomRatio(float zoomRatio) {
        setZoomRatio(zoomRatio, false /* animate */);
    }

    /**
     * Zooms to a ratio, easing over to it when animate is true rather than jumping, as a phone's
     * camera app does on a tap of a zoom button.
     *
     * <p>The animation passes through every ratio in between, on a log scale so that 0.6x to 1x
     * moves like 1x to 3x. A phone with several lenses switches between them along the way, and
     * {@link #setOnZoomChangedListener} hears each step. A pinch, a zoom that is not animated or
     * a lens switch stops it where it is; closing the camera lands it on the ratio it was heading
     * for. Before the camera is open there is nothing to watch, so the zoom is set at once.</p>
     */
    @MainThread
    public void setZoomRatio(float zoomRatio, boolean animate) {
        if (postedToMainThread("setZoomRatio", () -> setZoomRatio(zoomRatio, animate))) {
            return;
        }
        if (!(zoomRatio > 0f) || Float.isInfinite(zoomRatio)) {
            Log.w(TAG, "Ignoring a zoom ratio of " + zoomRatio);
            return;
        }
        if (!animate || !isOpen() || !isZoomSupported()) {
            cancelZoomAnimation();
            mCameraModule.setZoomRatio(zoomRatio);
            return;
        }

        // Held to the range first, so the animation spends its whole length moving rather than
        // reaching the end of the range early and sitting there.
        float target = ZoomMath.clamp(zoomRatio, getMinZoomRatio(), getMaxZoomRatio());
        if (mZoomAnimator != null && target == mZoomAnimationTarget) {
            // Already on its way there. Starting again would only slow it down.
            return;
        }
        cancelZoomAnimation();
        float from = getZoomRatio();
        if (from == target) {
            return;
        }

        ValueAnimator animator = ValueAnimator.ofFloat(0f, 1f);
        animator.setDuration(ZOOM_ANIMATION_MILLIS);
        animator.setInterpolator(new AccelerateDecelerateInterpolator());
        // Each step goes to the module rather than to setZoomRatio, which would cancel this
        // animation.
        animator.addUpdateListener(animation -> mCameraModule.setZoomRatio(
                ZoomMath.interpolate(from, target, (Float) animation.getAnimatedValue())));
        animator.addListener(new AnimatorListenerAdapter() {
            @Override
            public void onAnimationEnd(Animator animation) {
                if (mZoomAnimator == animation) {
                    mZoomAnimator = null;
                }
            }
        });
        mZoomAnimator = animator;
        mZoomAnimationTarget = target;
        animator.start();
    }

    /** Stops a running zoom animation wherever it has got to. */
    private void cancelZoomAnimation() {
        ValueAnimator animator = mZoomAnimator;
        if (animator == null) {
            return;
        }
        mZoomAnimator = null;
        animator.cancel();
    }

    /** Stops a running zoom animation at the ratio it was heading for. */
    private void finishZoomAnimation() {
        if (mZoomAnimator == null) {
            return;
        }
        float target = mZoomAnimationTarget;
        cancelZoomAnimation();
        mCameraModule.setZoomRatio(target);
    }

    /** The current zoom. See {@link #setZoomRatio}. */
    @MainThread
    public float getZoomRatio() {
        return mCameraModule.getZoomRatio();
    }

    /** The widest the camera can see: below 1 on a phone with an ultra-wide lens, otherwise 1. */
    @MainThread
    public float getMinZoomRatio() {
        return mCameraModule.getMinZoomRatio();
    }

    /** The furthest the camera can zoom in, or 1 if it cannot zoom. */
    @MainThread
    public float getMaxZoomRatio() {
        return mCameraModule.getMaxZoomRatio();
    }

    /**
     * The zoom stops worth a button each, in increasing order, such as 0.6, 1, 3 and 5. Each has
     * the exact ratio to zoom to and a rounded label to show, so a 2.74x lens is labelled "3".
     *
     * <p>Android does not publish the stops a phone's own camera app offers, so these are worked
     * out from its lenses: always 1, the wide end when it is below 1, one stop per lens, and 2
     * where the main sensor can crop to it without upscaling. They belong to the lens in use, so
     * read them again after switching.</p>
     */
    @MainThread
    @NonNull
    public List<ZoomPreset> getZoomPresets() {
        return ZoomPreset.of(mCameraModule.getZoomPresets(), Locale.getDefault());
    }

    /**
     * The physical lenses behind the open camera, such as its ultra-wide, main and telephoto,
     * widest first, for {@link #setLens}. Empty where there is no choice: a camera with one lens,
     * one before Android 9, or the old camera API. They belong to the camera in use, so read them
     * again after switching.
     */
    @MainThread
    @NonNull
    public List<CameraLens> getLenses() {
        return mCameraModule.getLenses();
    }

    /**
     * Draws the preview, pictures and recordings from one lens, or with null, the default, lets the
     * camera switch lenses as it zooms. A lens picked stays put: the zoom is held at its
     * {@link CameraLens#getZoomRatio()}, and {@link #isZoomSupported()} says false meanwhile.
     *
     * <p>Picking one reconfigures the camera. A lens of the other camera is kept, and applies when
     * that camera is in use again; meanwhile this camera behaves as with null.</p>
     */
    @MainThread
    public void setLens(@Nullable CameraLens lens) {
        if (postedToMainThread("setLens", () -> setLens(lens))) {
            return;
        }
        mCameraModule.setLens(lens);
    }

    /** The lens picked, whether or not it is the camera in use's, or null. */
    @MainThread
    @Nullable
    public CameraLens getLens() {
        return mCameraModule.getLens();
    }

    /**
     * Zooms to a position from 0 to {@link #getMaxZoomLevel()}, for a slider.
     *
     * <p>The levels span the same range as {@link #setZoomRatio}, from the minimum ratio at 0 to
     * the maximum at the top, on a log scale so that equal travel multiplies the zoom by the same
     * amount.</p>
     */
    @MainThread
    public void setZoomLevel(int zoomLevel) {
        if (postedToMainThread("setZoomLevel", () -> setZoomLevel(zoomLevel))) {
            return;
        }
        cancelZoomAnimation();
        mCameraModule.setZoomLevel(zoomLevel);
    }

    /** The current zoom, as a level. See {@link #setZoomLevel}. */
    @MainThread
    public int getZoomLevel() {
        return mCameraModule.getZoomLevel();
    }

    /** The top of the zoom level scale, which is the same on every camera. */
    @MainThread
    public int getMaxZoomLevel() {
        return mCameraModule.getMaxZoomLevel();
    }

    /**
     * @return True if the camera supports zooming.
     */
    @MainThread
    public boolean isZoomSupported() {
        return mCameraModule.isZoomSupported();
    }

    /**
     * Reports every change of zoom, however it came about: {@link #setZoomRatio}, each step of an
     * animated one, {@link #setZoomLevel}, a pinch, or a lens switch to a camera that cannot reach
     * the old zoom. This is what keeps preset buttons in step with a pinch.
     */
    @MainThread
    public void setOnZoomChangedListener(@Nullable OnZoomChangedListener listener) {
        if (postedToMainThread("setOnZoomChangedListener",
                () -> setOnZoomChangedListener(listener))) {
            return;
        }
        mOnZoomChangedListener = listener;
    }

    /** Passes a zoom change on to the listener, unless it is the ratio last passed on. */
    @MainThread
    void onZoomChanged(float zoomRatio) {
        if (zoomRatio == mLastReportedZoomRatio) {
            return;
        }
        mLastReportedZoomRatio = zoomRatio;
        if (mOnZoomChangedListener != null) {
            mOnZoomChangedListener.onZoomChanged(zoomRatio);
        }
    }

    /**
     * Enables listening for image-related callbacks.
     */
    @MainThread
    public void setOnImageCapturedListener(OnImageCapturedListener l) {
        if (postedToMainThread("setOnImageCapturedListener", () -> setOnImageCapturedListener(l))) {
            return;
        }
        mOnImageCapturedListener = l;
        mCameraModule.setOnImageCapturedListener(l);
    }

    @MainThread
    protected OnImageCapturedListener getOnImageCapturedListener() {
        return mOnImageCapturedListener;
    }

    /**
     * Enables listening for video-related callbacks.
     */
    @MainThread
    public void setOnVideoCapturedListener(OnVideoCapturedListener l) {
        if (postedToMainThread("setOnVideoCapturedListener", () -> setOnVideoCapturedListener(l))) {
            return;
        }
        mOnVideoCapturedListener = l;
        mCameraModule.setOnVideoCapturedListener(l);
    }

    @MainThread
    protected OnVideoCapturedListener getOnVideoCapturedListener() {
        return mOnVideoCapturedListener;
    }

    /**
     * Enables listening for callbacks about the camera being opened or closed.
     */
    @MainThread
    public void setOnCameraStateChangedListener(OnCameraStateChangedListener l) {
        if (postedToMainThread("setOnCameraStateChangedListener",
                () -> setOnCameraStateChangedListener(l))) {
            return;
        }
        mOnCameraStateChangedListener = l;
    }

    @MainThread
    protected OnCameraStateChangedListener getOnCameraStateChangedListener() {
        return mOnCameraStateChangedListener;
    }

    /**
     * Hears how a picture turned out. One taken with {@link CameraView#takePicture(File)}
     * arrives at {@link #onImageCaptured(File)}, and one taken with
     * {@link CameraView#takePicture()} at {@link #onImageSaved(Uri)}, so an implementation
     * overrides whichever its pictures use.
     */
    public interface OnImageCapturedListener {
        /**
         * Called as the picture is exposed, before it is saved. This is the moment for a shutter
         * animation, or for a sound of the app's own with {@link #setShutterSoundEnabled} off.
         */
        default void onShutter() {}

        /** A picture is showing in the preview, waiting for confirmPicture or rejectPicture. */
        void onImageConfirmation();

        /**
         * A picture from {@link CameraView#takePicture(File)} has been written to that file.
         *
         * @deprecated Take the picture with
         *     {@link CameraView#takePicture(File, OnCaptureResultListener)}, whose
         *     {@link CaptureResult.Success} has the file and its metadata.
         */
        @Deprecated
        default void onImageCaptured(File file) {}

        /**
         * A picture from {@link CameraView#takePicture()} has been filed in the gallery.
         *
         * <p>Called once for each file filed. {@link PictureFormat#RAW_JPEG} files two, and this
         * hears the JPEG first and then the DNG, only once both are filed.</p>
         *
         * @deprecated Take the picture with
         *     {@link CameraView#takePicture(OnCaptureResultListener)}, whose
         *     {@link CaptureResult.Success} has every uri it was filed under.
         */
        @Deprecated
        default void onImageSaved(@NonNull Uri uri) {}

        /**
         * The picture could not be taken, or could not be filed. A picture of two files that
         * loses either is filed as neither.
         *
         * @deprecated Take the picture with
         *     {@link CameraView#takePicture(File, OnCaptureResultListener)}, whose
         *     {@link CaptureResult.Failure} says why it failed.
         */
        @Deprecated
        default void onFailure() {}
    }

    /**
     * Hears the pictures of a burst as they land, on the main thread. A burst started with
     * {@link CameraView#startBurst(File, int, OnBurstListener)} reports each picture to
     * {@link #onBurstImageCaptured(File)}, and one started with
     * {@link CameraView#startBurst(int, OnBurstListener)} to {@link #onBurstImageSaved(Uri)}.
     */
    public interface OnBurstListener {
        /** A picture has been written into the directory the burst was given. */
        @MainThread
        default void onBurstImageCaptured(@NonNull File file) {}

        /** A picture has been filed in the gallery. */
        @MainThread
        default void onBurstImageSaved(@NonNull Uri uri) {}

        /** The burst is over, and count pictures arrived. Nothing more arrives after this. */
        @MainThread
        void onBurstFinished(int count);
    }

    /**
     * Hears how a video turned out. One recorded with {@link CameraView#startRecording(File)}
     * arrives at {@link #onVideoCaptured(File)}, and one recorded with
     * {@link CameraView#startRecording()} at {@link #onVideoSaved(Uri)}, so an implementation
     * overrides whichever its videos use.
     */
    public interface OnVideoCapturedListener {
        /** A video is playing in the preview, waiting for confirmVideo or rejectVideo. */
        void onVideoConfirmation();

        /**
         * A video from {@link CameraView#startRecording(File)} has been written to that file.
         *
         * @deprecated Record the video with
         *     {@link CameraView#startRecording(File, OnCaptureResultListener)}, whose
         *     {@link CaptureResult.Success} has the file and its metadata.
         */
        @Deprecated
        default void onVideoCaptured(File file) {}

        /**
         * A video from {@link CameraView#startRecording()} has been filed in the gallery.
         * {@link VideoView#setUri(Uri)} plays it.
         *
         * @deprecated Record the video with
         *     {@link CameraView#startRecording(OnCaptureResultListener)}, whose
         *     {@link CaptureResult.Success} has the uri it was filed under.
         */
        @Deprecated
        default void onVideoSaved(@NonNull Uri uri) {}

        /**
         * The video could not be recorded, or could not be filed.
         *
         * @deprecated Record the video with
         *     {@link CameraView#startRecording(File, OnCaptureResultListener)}, whose
         *     {@link CaptureResult.Failure} says why it failed.
         */
        @Deprecated
        default void onFailure() {}
    }

    /**
     * Hears what one picture or recording came to: a {@link CaptureResult.Success} or a
     * {@link CaptureResult.Failure}. Handed to {@link CameraView#takePicture(File,
     * OnCaptureResultListener)} and {@link CameraView#startRecording(File,
     * OnCaptureResultListener)} and their gallery forms, and told exactly once for the capture it
     * was handed with.
     */
    public interface OnCaptureResultListener {
        /** Called once, on the main thread, when the capture is written or has failed. */
        @MainThread
        void onCaptureResult(@NonNull CaptureResult result);
    }

    /**
     * Hears a picture or recording count down to its {@link CameraView#setCaptureDelay delay},
     * on the main thread. Its own listener rather than methods on the capture listeners, which an
     * app often implements both of in one class.
     */
    public interface OnCountdownListener {
        /**
         * A delayed picture or recording is counting down: called as it starts and then once a
         * second, with how long is left.
         */
        @MainThread
        void onCountdown(long remainingMillis);

        /**
         * A picture or recording counting down was cancelled before it was taken: by a tap on
         * the preview, {@link CameraView#cancelCapture()}, asking for another capture,
         * {@link CameraView#stopRecording()}, the camera closing, or the view leaving the screen.
         */
        @MainThread
        default void onCountdownCancelled() {}
    }

    public interface OnCameraStateChangedListener {
        void onCameraOpened();
        void onCameraClosed();

        /**
         * The preview is showing frames: its first frame has reached the view, after
         * {@link #onCameraOpened} and again after each switch of lens. Told once each time, and
         * not for a rebind on the same lens.
         */
        @MainThread
        default void onPreviewStarted() {}

        /**
         * The camera failed to open, or failed while open, and the library has stopped trying.
         * Told once per failure; a retry that works tells nothing. A capture asked for afterwards
         * fails with the same error, until {@link CameraView#open} is called again.
         */
        @MainThread
        default void onCameraError(@NonNull CameraError error) {}

        /**
         * A camera was plugged in or out, such as a USB webcam, while this one was open, so a
         * lens picker can offer what {@link CameraView#hasCamera} says is there now.
         */
        @MainThread
        default void onCamerasChanged() {}
    }

    /** Hears every change of zoom. See {@link #setOnZoomChangedListener}. */
    public interface OnZoomChangedListener {
        /** Called on the main thread, once per change. */
        @MainThread
        void onZoomChanged(float zoomRatio);
    }

    /** Hears the level of the sound being recorded. See {@link #setOnAudioLevelListener}. */
    public interface OnAudioLevelListener {
        /**
         * Called on the main thread with the last 50 ms of sound's level, in dBFS: its loudest
         * sample, 0 at full scale, and its RMS, where a full-scale sine wave reads -3. Both are
         * negative infinity in silence, as while muted.
         */
        @MainThread
        void onAudioLevel(float peakDbfs, float rmsDbfs);
    }

    /** Hears the preview's histogram. See {@link #setOnHistogramListener}. */
    public interface OnHistogramListener {
        /** Called on the main thread, at most ten times a second. */
        @MainThread
        void onHistogram(@NonNull Histogram histogram);
    }

    /** Hears the preview's waveform. See {@link #setOnWaveformListener}. */
    public interface OnWaveformListener {
        /** Called on the main thread, at most ten times a second. */
        @MainThread
        void onWaveform(@NonNull Waveform waveform);
    }

    private class PinchToZoomGestureDetector extends ScaleGestureDetector implements ScaleGestureDetector.OnScaleGestureListener {
        /**
         * The zoom the pinch has reached, which each step of it multiplies.
         *
         * <p>Kept here rather than read back from the camera each step: the old camera API snaps
         * to the nearest entry of its zoom table, and the small steps of a pinch multiplied onto a
         * snapped zoom would never leave it.</p>
         */
        private float mZoomRatio = 1f;
        /** The bottom of the range the pinch is held to, read once as it starts. */
        private float mMinZoomRatio = 1f;
        /** The top of the range the pinch is held to, read once as it starts. */
        private float mMaxZoomRatio = 1f;

        PinchToZoomGestureDetector(Context context) {
            this(context, new S());
        }

        PinchToZoomGestureDetector(Context context, S s) {
            super(context, s);
            s.setRealGestureDetector(this);
        }

        @Override
        public boolean onScaleBegin(ScaleGestureDetector detector) {
            if (!isPinchToZoomEnabled() || !isZoomSupported()) {
                return false;
            }
            // The fingers take over from wherever an animation has got to, and its next frame
            // would otherwise move the zoom out from under them.
            cancelZoomAnimation();
            mZoomRatio = getZoomRatio();
            mMinZoomRatio = getMinZoomRatio();
            mMaxZoomRatio = getMaxZoomRatio();
            return true;
        }

        @Override
        public boolean onScale(ScaleGestureDetector detector) {
            // Multiplied, so spreading the fingers twice as far apart zooms in twice as far from
            // wherever the zoom started. Held to the range at every step rather than once at the
            // end, so a pinch that overshoots turns around as soon as the fingers do.
            mZoomRatio = ZoomMath.clamp(
                    mZoomRatio * detector.getScaleFactor(), mMinZoomRatio, mMaxZoomRatio);
            setZoomRatio(mZoomRatio);
            return true;
        }

        @Override
        public void onScaleEnd(ScaleGestureDetector detector) {}
    }

    private static class S extends ScaleGestureDetector.SimpleOnScaleGestureListener {
        private ScaleGestureDetector.OnScaleGestureListener listener;

        void setRealGestureDetector(ScaleGestureDetector.OnScaleGestureListener l) {
            listener = l;
        }

        @Override
        public boolean onScaleBegin(ScaleGestureDetector detector) {
            return listener.onScaleBegin(detector);
        }

        @Override
        public boolean onScale(ScaleGestureDetector detector) {
            return listener.onScale(detector);
        }
    }
}
