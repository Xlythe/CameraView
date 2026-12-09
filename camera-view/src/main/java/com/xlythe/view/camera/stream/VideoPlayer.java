package com.xlythe.view.camera.stream;

import android.media.MediaCodec;
import android.media.MediaCodecInfo;
import android.media.MediaCodecList;
import android.media.MediaFormat;
import android.os.Build;
import android.util.Log;
import android.view.Surface;

import androidx.annotation.AnyThread;
import androidx.annotation.GuardedBy;
import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import androidx.annotation.RequiresApi;
import androidx.annotation.RestrictTo;
import androidx.annotation.WorkerThread;

import com.xlythe.view.camera.CameraView;

import java.io.IOException;
import java.io.InputStream;
import java.nio.ByteBuffer;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;

import static android.media.MediaCodec.INFO_OUTPUT_BUFFERS_CHANGED;
import static android.media.MediaCodec.INFO_OUTPUT_FORMAT_CHANGED;
import static android.media.MediaCodec.INFO_TRY_AGAIN_LATER;
import static android.os.Process.THREAD_PRIORITY_DISPLAY;
import static android.os.Process.THREAD_PRIORITY_VIDEO;
import static android.os.Process.setThreadPriority;

/**
 * A fire-once class. When created, you must pass a {@link InputStream}. Once {@link #start()} is
 * called, the input stream will be read from until either {@link #stop()} is called or the stream
 * ends.
 */
@RequiresApi(18)
public class VideoPlayer {
  private static final String TAG = CameraView.class.getSimpleName();

  private static final String MIME_TYPE = "video/avc";    // H.264 Advanced Video Coding

  private static final int INFO_SUCCESS = 0;
  private static final int TIMEOUT_USEC = 10000;
  private static final int NO_TIMEOUT = -1;

  /**
   * The most a player holds while it has no surface. Past this it drops what it holds and waits
   * for the next key frame. One group of pictures at the recorder's defaults, 10 s at 6 Mbit/s,
   * is 7.5 MB.
   */
  static final int MAX_HELD_BYTES = 8 * 1024 * 1024;

  /** Guards the surface, which the main thread hands over while the player's thread reads it. */
  private final Object mSurfaceLock = new Object();

  /** The surface we're drawing to, or null until one is handed over. */
  @GuardedBy("mSurfaceLock")
  @Nullable private Surface mSurface;

  /** Whether the surface was released, after which one handed over is released at once. */
  @GuardedBy("mSurfaceLock")
  private boolean mSurfaceReleased;

  /** The video stream we're reading from. */
  private final InputStream mInputStream;

  /** The decoder that parses bytes off the InputStream. */
  @Nullable private volatile MediaCodec mDecoder;

  /** A callback that fires once we know what the video parameters are. */
  @Nullable private volatile OnMetadataAvailableListener mOnMetadataAvailableListener;

  /** An optional listener that fires when the InputStream has ended. */
  @Nullable private volatile VideoPlayer.StreamEndListener mStreamEndListener;

  /**
   * If true, the background thread will continue to loop and play video. Once false, the thread
   * will shut down.
   */
  private volatile boolean mIsAlive;
  /** Ensures the input stream is closed exactly once. */
  private final AtomicBoolean mStopped = new AtomicBoolean();

  /** The background thread playing video for us. */
  private volatile Thread mThread;

  /**
   * A simple audio player.
   *
   * @param inputStream The input stream of the recording.
   */
  public VideoPlayer(Surface surface, InputStream inputStream) {
    this.mSurface = surface;
    this.mInputStream = inputStream;
  }

  /**
   * A player with nowhere to draw yet. It reads the stream from {@link #start()} all the same,
   * and decodes once {@link #setSurface} gives it a surface.
   *
   * @param inputStream The input stream of the recording.
   */
  @RestrictTo(RestrictTo.Scope.LIBRARY)
  public VideoPlayer(InputStream inputStream) {
    this(null, inputStream);
  }

  /**
   * Gives a player made without a surface the one to decode onto.
   *
   * <p>Until then the player reads the stream and holds only what decoding can start from: the
   * codec configuration and the frames from the last key frame on. What writes the stream is
   * never held up by a view with nowhere to draw, which can be for good. A transport such as a
   * Nearby payload stops sending anything else until the stream is read.</p>
   *
   * <p>The player releases the surface when it stops. A second surface, or one handed over
   * after the player stopped, is released at once.</p>
   */
  @RestrictTo(RestrictTo.Scope.LIBRARY)
  @AnyThread
  public void setSurface(@NonNull Surface surface) {
    synchronized (mSurfaceLock) {
      if (mSurface == null && !mSurfaceReleased) {
        mSurface = surface;
        return;
      }
    }
    surface.release();
  }

  /** The surface to decode onto, or null while there is none. */
  @AnyThread
  @Nullable
  private Surface surface() {
    synchronized (mSurfaceLock) {
      return mSurfaceReleased ? null : mSurface;
    }
  }

  public void setStreamEndListener(@Nullable VideoPlayer.StreamEndListener listener) {
    mStreamEndListener = listener;
  }

  public void setOnMetadataAvailableListener(OnMetadataAvailableListener l) {
    mOnMetadataAvailableListener = l;
  }

  /** @return True if currently playing. */
  public boolean isPlaying() {
    return mIsAlive;
  }

  /** Starts playing the stream. */
  public synchronized void start() {
    if (mThread != null || mStopped.get()) {
      Log.w(TAG, "VideoPlayer cannot be started more than once");
      return;
    }

    mIsAlive = true;
    mThread =
            new Thread() {
              @Override
              public void run() {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                  setThreadPriority(THREAD_PRIORITY_VIDEO);
                } else {
                  setThreadPriority(THREAD_PRIORITY_DISPLAY);
                }

                try {
                  VideoFrame header = readHeader();

                  MediaFormat format = MediaFormat.createVideoFormat(MIME_TYPE, header.getWidth(), header.getHeight());

                  // Failing to specify some of these can cause the MediaCodec configure() call to
                  // throw an unhelpful exception.
                  format.setInteger(MediaFormat.KEY_COLOR_FORMAT, MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface);
                  format.setInteger(MediaFormat.KEY_BIT_RATE, header.getBitRate());
                  format.setInteger(MediaFormat.KEY_FRAME_RATE, header.getFrameRate());
                  format.setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, header.getIFrameInterval());
                  if (Build.VERSION.SDK_INT >= 30) {
                    format.setInteger(MediaFormat.KEY_LOW_LATENCY, /*true=*/1);
                  }
                  if (Build.VERSION.SDK_INT >= 31) {
                    format.setInteger(MediaFormat.KEY_ALLOW_FRAME_DROP, /*true=*/1);
                  }
                  boolean orientationFixed = false;
                  if (Build.VERSION.SDK_INT >= 23) {
                    orientationFixed = true;
                    format.setInteger(MediaFormat.KEY_ROTATION, header.getOrientation());
                  }

                  OnMetadataAvailableListener listener = mOnMetadataAvailableListener;
                  if (listener != null) {
                    listener.onMetadataAvailable(header.getWidth(), header.getHeight(), orientationFixed ? 0 : header.getOrientation(), header.isFlipped());
                  }

                  // Frames wait here while there is no surface, so the stream is read either way.
                  HeldFrames held = new HeldFrames();
                  MediaCodec decoder = null;
                  VideoFrame dataFrame;
                  do {
                    dataFrame = readFrame();
                    if (decoder != null) {
                      // MediaCodec will consume data through #queueInputBuffer,
                      // while transforming/caching the data in the output buffer.
                      // MediaCodec only draws to the surface after calling
                      // #releaseOutputBuffer(..., true).
                      // Before we start writing more data into the input buffer,
                      // we must first make sure the output buffer is drained
                      // so that we have space to write.
                      drainOutputBuffer(decoder);

                      // Now that we have space, we can write the next few bytes.
                      queueFrame(decoder, dataFrame);
                      continue;
                    }

                    held.add(dataFrame);
                    Surface surface = surface();
                    if (surface == null || !held.canStart()) {
                      continue;
                    }
                    // The decoder learns the rest of the format from the first frame, which
                    // holds the encoder's configuration.
                    List<VideoFrame> frames = held.take();
                    decoder = startDecoder(format, surface, frames.get(0));
                    if (decoder == null) {
                      return;
                    }
                    Log.d(TAG, "Started playing video");
                    for (VideoFrame frame : frames.subList(1, frames.size())) {
                      drainOutputBuffer(decoder);
                      queueFrame(decoder, frame);
                    }
                  } while (isPlaying() && !isEndOfStream(dataFrame.getFlags()));
                } catch (IOException | IllegalArgumentException | IllegalStateException e) {
                  Log.e(TAG, "Exception with playing video stream", e);
                } finally {
                  stopInternal();

                  VideoPlayer.StreamEndListener listener = mStreamEndListener;
                  if (listener != null) {
                    listener.onStreamEnded();
                  }
                }
              }
            };
    mThread.start();
  }

  /**
   * Starts a decoder for the stream and gives it the stream's first frame.
   *
   * <p>Decoders are tried hardware first and software last. One that fails to configure, start
   * or take the first frame is released and the next is tried, because a device can list a
   * decoder that does not work for an app: the API 37 arm64 emulator's c2.goldfish.h264.decoder
   * starts, then refuses every input buffer an app sends it.</p>
   *
   * @return the decoder, which has taken the first frame, or null if playback stopped first
   * @throws IOException if no decoder takes the stream
   */
  @WorkerThread
  @Nullable
  private MediaCodec startDecoder(MediaFormat format, Surface surface, VideoFrame firstFrame)
          throws IOException {
    Exception failure = null;
    for (String name : decoderNames()) {
      try {
        MediaCodec decoder;
        // Held until start() returns, because closeDecoder() takes the same lock.
        // Before API 29, MediaCodec aborts the whole process when a release() overtakes
        // a start() that is still completing on another thread.
        synchronized (this) {
          if (!isPlaying()) {
            return null;
          }
          decoder = MediaCodec.createByCodecName(name);
          mDecoder = decoder;
          decoder.configure(format, surface, null, 0);
          decoder.start();
        }
        queueFrame(decoder, firstFrame);
        Log.d(TAG, "Decoding video with " + name);
        return decoder;
      } catch (IOException | IllegalArgumentException | IllegalStateException e) {
        if (!isPlaying()) {
          // Stopped from another thread, which released the decoder under it.
          return null;
        }
        Log.w(TAG, "Video decoder " + name + " failed, trying the next one", e);
        failure = e;
        closeDecoder();
      }
    }
    throw new IOException("No decoder takes this " + MIME_TYPE + " stream", failure);
  }

  /**
   * The names of the decoders this device lists for {@link #MIME_TYPE}, hardware first and
   * software last, each in the device's own order. Aliases are left out, so none is tried twice.
   */
  @WorkerThread
  @SuppressWarnings("deprecation")
  private static List<String> decoderNames() {
    MediaCodecInfo[] infos;
    if (Build.VERSION.SDK_INT >= 21) {
      infos = new MediaCodecList(MediaCodecList.REGULAR_CODECS).getCodecInfos();
    } else {
      infos = new MediaCodecInfo[MediaCodecList.getCodecCount()];
      for (int i = 0; i < infos.length; i++) {
        infos[i] = MediaCodecList.getCodecInfoAt(i);
      }
    }
    List<String> hardware = new ArrayList<>();
    List<String> software = new ArrayList<>();
    for (MediaCodecInfo info : infos) {
      if (info.isEncoder()
              || (Build.VERSION.SDK_INT >= 29 && info.isAlias())
              || !supportsMimeType(info)) {
        continue;
      }
      (isSoftware(info) ? software : hardware).add(info.getName());
    }
    hardware.addAll(software);
    return hardware;
  }

  /** Whether a codec lists {@link #MIME_TYPE} among the types it takes. */
  @AnyThread
  private static boolean supportsMimeType(MediaCodecInfo info) {
    for (String type : info.getSupportedTypes()) {
      if (MIME_TYPE.equalsIgnoreCase(type)) {
        return true;
      }
    }
    return false;
  }

  /**
   * Whether a decoder runs only on the CPU. Before API 29 the platform does not say, so the
   * platform's own decoders, the only software ones most devices list, are recognised by name.
   */
  @AnyThread
  private static boolean isSoftware(MediaCodecInfo info) {
    if (Build.VERSION.SDK_INT >= 29) {
      return info.isSoftwareOnly();
    }
    String name = info.getName();
    return name.startsWith("OMX.google.") || name.startsWith("c2.android.");
  }

  /** Waits for space in the decoder, then gives it a frame. */
  @WorkerThread
  private void queueFrame(MediaCodec decoder, VideoFrame frame) throws IOException {
    int index = decoder.dequeueInputBuffer(NO_TIMEOUT);
    if (index < 0) {
      throw new IOException("No space left to decode");
    }
    ByteBuffer inputBuffer = decoder.getInputBuffers()[index];
    inputBuffer.clear();
    inputBuffer.put(frame.getData());
    decoder.queueInputBuffer(index, 0, frame.getData().length, frame.getPresentationTimeUs(), frame.getFlags());
  }

  private synchronized void closeDecoder() {
    MediaCodec decoder = mDecoder;
    mDecoder = null;
    if (decoder != null) {
      try {
        decoder.stop();
      } catch (IllegalStateException e) {
        Log.e(TAG, "Exception with playing video stream", e);
      }
      try {
        decoder.release();
      } catch (IllegalStateException e) {
        Log.e(TAG, "Failed to release video decoder", e);
      }
    }
  }

  private void drainOutputBuffer(MediaCodec decoder) throws IOException {
    MediaCodec.BufferInfo info = new MediaCodec.BufferInfo();
    while (isPlaying()) {
      // This grabs the next frame off of the MediaCodec. If no frame is ready yet,
      // MediaCodec#INFO_TRY_AGAIN_LATER is returned. #TIMEOUT_USEC is purposefully
      // small, because this will otherwise block until data is ready.
      int statusOrIndex = decoder.dequeueOutputBuffer(info, TIMEOUT_USEC);
      int status = getStatus(statusOrIndex);
      int index = getIndex(statusOrIndex);

      switch (status) {
        case INFO_SUCCESS:
          boolean doRender = info.size != 0;
          decoder.releaseOutputBuffer(index, doRender);
          break;
        case INFO_TRY_AGAIN_LATER:
          // Fully drained. We're done here.
          return;
        case INFO_OUTPUT_FORMAT_CHANGED:
          Log.d(TAG, "Video decoder output format changed: " + decoder.getOutputFormat());
          break;
        case INFO_OUTPUT_BUFFERS_CHANGED:
          Log.d(TAG, "Video decoder output buffers changed");
          break;
        default:
          throw new IOException("Unknown decoder status " + status);
      }
    }
  }

  private int getStatus(int statusOrIndex) {
    return Math.min(statusOrIndex, 0);
  }

  private int getIndex(int statusOrIndex) {
    return Math.max(statusOrIndex, 0);
  }

  private VideoFrame readHeader() throws IOException {
    VideoFrame frame = readFrame();
    if (frame.getType() != VideoFrame.Type.HEADER) {
      throw new IOException("Received frame of unexpected type " + frame.getType());
    }
    return frame;
  }

  private VideoFrame readFrame() throws IOException {
    int len = readInt();
    if (len < 0) {
      throw new IOException("Negative length");
    }

    byte[] buffer = new byte[len];
    readFully(buffer);
    return VideoFrame.fromBytes(buffer);
  }

  private int readInt() throws IOException {
    byte[] buffer = new byte[4];
    readFully(buffer);
    return ByteBuffer.wrap(buffer).getInt();
  }

  private void readFully(byte[] buffer) throws IOException {
    int bytesRead = 0;
    while (bytesRead != buffer.length) {
      int off = bytesRead;
      int len = buffer.length - off;
      int read = mInputStream.read(buffer, off, len);
      if (read == -1) {
        throw new IOException("Stream closed");
      }
      bytesRead += read;
    }
  }

  private void stopInternal() {
    mIsAlive = false;
    if (mStopped.compareAndSet(false, true)) {
      try {
        mInputStream.close();
      } catch (IOException e) {
        Log.e(TAG, "Failed to close video input stream", e);
      }
      Log.d(TAG, "Stopped playing video");
    }
    Surface surface;
    synchronized (mSurfaceLock) {
      surface = mSurfaceReleased ? null : mSurface;
      mSurfaceReleased = true;
    }
    if (surface != null) {
      surface.release();
    }
    closeDecoder();
  }

  /** Stops playing the stream. */
  public void stop() {
    stopInternal();
    Thread thread = mThread;
    if (thread == null || thread == Thread.currentThread()) {
      return;
    }
    try {
      thread.join(300);
    } catch (InterruptedException e) {
      Log.e(TAG, "Interrupted while joining VideoPlayer thread", e);
      Thread.currentThread().interrupt();
    }
  }

  private boolean isEndOfStream(int flags) {
    return (flags & MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0;
  }

  /**
   * The frames read while there is no surface to decode them onto: the latest codec
   * configuration, and the frames from the last key frame on, where decoding can begin.
   *
   * <p>Until anything is dropped it holds the stream from its start, so a surface that comes
   * soon after the stream, as a view's usually does, misses nothing.</p>
   */
  @WorkerThread
  private static final class HeldFrames {
    /** The latest codec configuration, which the decoder takes first; null until one comes. */
    @Nullable private VideoFrame mConfig;

    /** The frames from the last key frame on, or from the stream's start until one comes. */
    private final List<VideoFrame> mFrames = new ArrayList<>();

    /** How many bytes of frame data {@link #mFrames} holds. */
    private int mBytes;

    /** Whether {@link #mFrames} begins with a key frame. */
    private boolean mFromKeyFrame;

    /** Whether frames were dropped, after which only a key frame can begin the decoding. */
    private boolean mDropped;

    /** Holds a frame, dropping whatever it makes useless or what no longer fits. */
    void add(VideoFrame frame) {
      int flags = frame.getFlags();
      if ((flags & MediaCodec.BUFFER_FLAG_CODEC_CONFIG) != 0) {
        mConfig = frame;
        return;
      }
      if ((flags & MediaCodec.BUFFER_FLAG_KEY_FRAME) != 0) {
        // Decoding can begin here, so nothing before it is needed.
        clearFrames();
        mFromKeyFrame = true;
      } else if (mDropped && !mFromKeyFrame) {
        // Its reference frame was dropped, so it cannot be decoded.
        return;
      }
      int size = frame.getData().length;
      if (mBytes + size > MAX_HELD_BYTES) {
        clearFrames();
        mDropped = true;
        return;
      }
      mFrames.add(frame);
      mBytes += size;
    }

    /** Whether a decoder can start from what is held. */
    boolean canStart() {
      return mFromKeyFrame || (!mDropped && (mConfig != null || !mFrames.isEmpty()));
    }

    /** Hands over what is held, the configuration first, and holds nothing more. */
    List<VideoFrame> take() {
      List<VideoFrame> frames = new ArrayList<>(mFrames.size() + 1);
      if (mConfig != null) {
        frames.add(mConfig);
      }
      frames.addAll(mFrames);
      mConfig = null;
      clearFrames();
      return frames;
    }

    private void clearFrames() {
      mFrames.clear();
      mBytes = 0;
      mFromKeyFrame = false;
    }
  }

  public interface OnMetadataAvailableListener {
    void onMetadataAvailable(int width, int height, int orientation, boolean isFlipped);
  }

  public interface StreamEndListener {
    void onStreamEnded();
  }
}
