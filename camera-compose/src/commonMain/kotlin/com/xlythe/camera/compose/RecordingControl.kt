package com.xlythe.camera.compose

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.TimeMark
import kotlin.time.TimeSource

/**
 * What a [Recording] does: it passes the app's commands to the platform's recording one at a
 * time, counts the time recorded on [timeSource], and holds how the recording ended.
 *
 * The session runs the recording in a coroutine of its own, which calls [started] once the
 * platform records, [ended] once the platform has finished the file, and [finish] with the
 * result. Commands may come from any thread; [commands] puts them in order.
 */
internal class RecordingControl(
    /** The clock the time recorded is counted on. */
    private val timeSource: TimeSource,
    /** Where the size of the recording's file is read. */
    private val io: MediaIo,
    /** Whether the camera can pause a recording now. */
    private val pauseCapability: () -> Capability<Unit>,
) {
    /** Written under [commands], and by [finish]. */
    private val mutableState = MutableStateFlow(RecordingState.RECORDING)

    /** Where the recording stands. */
    val state: StateFlow<RecordingState> = mutableState.asStateFlow()

    /** Written under [commands]. */
    private val mutableProgress = MutableStateFlow(RecordingProgress(Duration.ZERO, 0L))

    /** How far the recording has got. */
    val progress: StateFlow<RecordingProgress> = mutableProgress.asStateFlow()

    /** Completes once the platform records, or fails with why it never will. */
    private val start = CompletableDeferred<Unit>()

    /** How the recording ended: the video, or why there's none. */
    private val result = CompletableDeferred<Media>()

    /** Puts commands, and the progress they change, in order. */
    private val commands = Mutex()

    /** The platform's recording, once it has started. Read under [commands]. */
    private var platform: PlatformRecording? = null

    /** The file the platform records into, once it has started. */
    private var path: String? = null

    /** When the platform started recording. */
    private var startedAt: TimeMark? = null

    /** When the current pause began, while paused. */
    private var pausedAt: TimeMark? = null

    /** How long the pauses before the current one lasted. */
    private var paused = Duration.ZERO

    /** The time recorded once the recording stopped counting, after which it never changes. */
    private var stoppedAfter: Duration? = null

    /** The coroutine the recording runs in, which [cancel] cancels. Set before [started]. */
    var job: Job? = null

    /**
     * Records that the platform has started recording into [path], and updates the progress in
     * [scope] until the recording stops counting.
     */
    fun started(recording: PlatformRecording, path: String, scope: CoroutineScope) {
        platform = recording
        this.path = path
        startedAt = timeSource.markNow()
        scope.launch {
            while (true) {
                commands.withLock {
                    if (!counting()) return@launch
                    publishProgress()
                }
                delay(PROGRESS_INTERVAL)
            }
        }
        start.complete(Unit)
    }

    /** Waits for the platform to start recording, or throws why it never will. */
    suspend fun awaitStarted() {
        start.await()
    }

    /** See [Recording.pause]. */
    suspend fun pause(): Unit = commands.withLock {
        if (mutableState.value != RecordingState.RECORDING) return@withLock
        pauseCapability().failure()?.let { throw CaptureException(it) }
        checkNotNull(platform).pause()
        pausedAt = timeSource.markNow()
        mutableState.value = RecordingState.PAUSED
        publishProgress()
    }

    /** See [Recording.resume]. */
    suspend fun resume(): Unit = commands.withLock {
        if (mutableState.value != RecordingState.PAUSED) return@withLock
        checkNotNull(platform).resume()
        paused += checkNotNull(pausedAt).elapsedNow()
        pausedAt = null
        mutableState.value = RecordingState.RECORDING
        publishProgress()
    }

    /** See [Recording.stop]. */
    suspend fun stop(): Media {
        end()
        return await()
    }

    /** Asks the platform to end the recording, unless it's already ending. */
    suspend fun end(): Unit = commands.withLock {
        if (!counting()) return@withLock
        stopCounting()
        checkNotNull(platform).stop()
    }

    /** Records that the platform has ended the recording, as it does at a limit. */
    suspend fun ended(): Unit = commands.withLock {
        if (counting()) stopCounting()
    }

    /** See [Recording.cancel]. */
    fun cancel() {
        job?.cancel()
    }

    /** See [Recording.await]. */
    suspend fun await(): Media = result.await()

    /** Ends the recording with [outcome]: the video, or a [CaptureException] saying why not. */
    fun finish(outcome: Result<Media>) {
        mutableState.value = RecordingState.ENDED
        outcome.fold(
            onSuccess = { result.complete(it) },
            onFailure = {
                start.completeExceptionally(it)
                result.completeExceptionally(it)
            },
        )
    }

    /** Whether the time recorded still counts up, as it does until the recording ends. */
    private fun counting(): Boolean =
        mutableState.value == RecordingState.RECORDING ||
            mutableState.value == RecordingState.PAUSED

    /** Stops counting the time recorded, and publishes where it stopped. */
    private suspend fun stopCounting() {
        stoppedAfter = recorded()
        mutableState.value = RecordingState.STOPPING
        publishProgress()
    }

    /** The time recorded so far, not counting pauses. */
    private fun recorded(): Duration {
        stoppedAfter?.let { return it }
        val start = startedAt ?: return Duration.ZERO
        return start.elapsedNow() - paused - (pausedAt?.elapsedNow() ?: Duration.ZERO)
    }

    /** Publishes the time recorded and the size the file has reached. */
    private suspend fun publishProgress() {
        val bytes = path?.let { io.sizeOf(it) } ?: mutableProgress.value.bytesWritten
        mutableProgress.value = RecordingProgress(recorded(), bytes)
    }

    private companion object {
        /** How often the progress is updated while recording. */
        val PROGRESS_INTERVAL = 100.milliseconds
    }
}
