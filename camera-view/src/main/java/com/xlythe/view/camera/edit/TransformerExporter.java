package com.xlythe.view.camera.edit;

import android.content.Context;
import android.os.Looper;
import android.util.Log;

import androidx.annotation.IntRange;
import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import androidx.annotation.OptIn;
import androidx.annotation.RequiresApi;
import androidx.annotation.VisibleForTesting;
import androidx.media3.common.C;
import androidx.media3.common.util.UnstableApi;
import androidx.media3.transformer.Codec;
import androidx.media3.transformer.Composition;
import androidx.media3.transformer.DefaultEncoderFactory;
import androidx.media3.transformer.DefaultMuxer;
import androidx.media3.transformer.ExportException;
import androidx.media3.transformer.ExportResult;
import androidx.media3.transformer.ProgressHolder;
import androidx.media3.transformer.Transformer;
import androidx.media3.transformer.VideoEncoderSettings;

import com.xlythe.view.camera.CameraView;

/**
 * Runs an export with androidx.media3's {@link Transformer}.
 *
 * <p>The one thing here that no unit test reaches is {@link #start}, which hands the composition
 * to Transformer: that needs a hardware decoder, encoder and muxer, so it only runs on a device
 * and the device suite is what covers it. Everything around it - the Transformer this builds, and
 * the translation of its callbacks into the editor's - is exercised off one.</p>
 */
@RequiresApi(23)
@OptIn(markerClass = UnstableApi.class)
final class TransformerExporter implements VideoEditor.Exporter, Transformer.Listener {
    private static final String TAG = TransformerExporter.class.getSimpleName();

    private final Transformer mTransformer;

    /** The encoders the Transformer was given. */
    @NonNull private final Codec.EncoderFactory mEncoderFactory;

    /** The video MIME type asked of the Transformer, or null for its own choice. */
    @Nullable private final String mVideoMimeType;

    @Nullable private Callback mCallback;

    TransformerExporter(Context context) {
        this(context, null, CameraView.VIDEO_BIT_RATE_AUTO);
    }

    /**
     * @param videoMimeType the video's MIME type, or null for Transformer's own choice, which
     *     keeps the input's where it can
     * @param videoBitRate the video's bit rate, or 0 for the encoder's own
     */
    TransformerExporter(Context context, @Nullable String videoMimeType,
            @IntRange(from = 0) int videoBitRate) {
        DefaultEncoderFactory.Builder encoders = new DefaultEncoderFactory.Builder(context);
        if (videoBitRate > 0) {
            // Settings other than the default also make Transformer re-encode a video it would
            // otherwise copy as it is, so the rate holds for a plain copy too.
            encoders.setRequestedVideoEncoderSettings(videoEncoderSettings(videoBitRate));
        }
        // Transformer's own encoders, with the old platform AAC encoder's priming said, so
        // re-encoded sound stays with the picture. They fall back to a codec and a rate this
        // device can encode where it can't the one asked for.
        mEncoderFactory = new PrimingEncoderFactory(encoders.build());
        mVideoMimeType = muxable(videoMimeType);
        Transformer.Builder transformer = new Transformer.Builder(context)
                // A Transformer is driven from, and reports on, one looper. Left alone it takes
                // the building thread's, so the main one is named for an editor built anywhere
                // else.
                .setLooper(Looper.getMainLooper())
                .setEncoderFactory(mEncoderFactory)
                .addListener(this);
        if (mVideoMimeType != null) {
            transformer.setVideoMimeType(mVideoMimeType);
        }
        mTransformer = transformer.build();
    }

    /** The encoder settings for a bit rate. */
    @VisibleForTesting
    @NonNull
    static VideoEncoderSettings videoEncoderSettings(int bitRate) {
        return new VideoEncoderSettings.Builder().setBitrate(bitRate).build();
    }

    /**
     * A MIME type the muxer writes, or null where it writes no such video, as an older Android's
     * MP4 muxer writes no AV1: Transformer refuses to be built for one, so it chooses itself.
     */
    @Nullable
    private static String muxable(@Nullable String videoMimeType) {
        if (videoMimeType == null) {
            return null;
        }
        if (!new DefaultMuxer.Factory().getSupportedSampleMimeTypes(C.TRACK_TYPE_VIDEO)
                .contains(videoMimeType)) {
            Log.w(TAG, "This device cannot write " + videoMimeType + " video into an MP4, so the"
                    + " editor chooses the codec");
            return null;
        }
        return videoMimeType;
    }

    /** The encoders the Transformer was given. */
    @VisibleForTesting
    @NonNull
    Codec.EncoderFactory getEncoderFactory() {
        return mEncoderFactory;
    }

    /** The video MIME type asked of the Transformer, or null for its own choice. */
    @VisibleForTesting
    @Nullable
    String getVideoMimeType() {
        return mVideoMimeType;
    }

    @Override
    public void setCallback(@NonNull Callback callback) {
        mCallback = callback;
    }

    @Override
    public void start(@NonNull Composition composition, @NonNull String outputPath) {
        mTransformer.start(composition, outputPath);
    }

    @Override
    public void cancel() {
        mTransformer.cancel();
    }

    @Override
    public int getProgress() {
        ProgressHolder progress = new ProgressHolder();
        return mTransformer.getProgress(progress) == Transformer.PROGRESS_STATE_AVAILABLE
                ? progress.progress : VideoEditor.PROGRESS_UNKNOWN;
    }

    @Override
    public void onCompleted(@NonNull Composition composition, @NonNull ExportResult result) {
        if (mCallback != null) {
            mCallback.onCompleted(result.videoMimeType);
        }
    }

    @Override
    public void onError(@NonNull Composition composition, @NonNull ExportResult result,
                        @NonNull ExportException exception) {
        if (mCallback == null) {
            Log.w(TAG, "An export failed with nothing listening", exception);
            return;
        }
        mCallback.onFailed(exception);
    }
}
