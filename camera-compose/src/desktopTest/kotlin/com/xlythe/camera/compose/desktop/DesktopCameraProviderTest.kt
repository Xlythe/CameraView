package com.xlythe.camera.compose.desktop

import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.runComposeUiTest
import com.sun.jna.Pointer
import com.xlythe.camera.compose.CameraCallback
import com.xlythe.camera.compose.CameraCapabilities
import com.xlythe.camera.compose.CameraFacing
import com.xlythe.camera.compose.CameraFailure
import com.xlythe.camera.compose.CameraFormat
import com.xlythe.camera.compose.CameraId
import com.xlythe.camera.compose.Capability
import com.xlythe.camera.compose.InterruptionReason
import com.xlythe.camera.compose.LocalCameraProvider
import com.xlythe.camera.compose.OpenedCamera
import com.xlythe.camera.compose.Permission
import com.xlythe.camera.compose.PermissionStatus
import com.xlythe.camera.compose.PictureFormat
import com.xlythe.camera.compose.Resolution
import com.xlythe.camera.compose.media.DesktopOs
import com.xlythe.camera.compose.platformMatteAvailability
import com.xlythe.camera.compose.rememberCameraSession
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.runBlocking
import java.util.concurrent.CountDownLatch
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.test.fail

/**
 * The provider's state machine, over a fake OS, fake devices and fake streams: what the session
 * hears for each open, failure and recovery, mapped as Android's bridge maps them.
 */
class DesktopCameraProviderTest {
    /** The fake OS. */
    private val system = FakeSystem()

    /** The fake devices, with one webcam listed. */
    private val devices = FakeDevices(listOf(webcam(key = 1)))

    /** The fake streams. */
    private val streams = FakeStreams()

    /** The provider under test, kept off any real camera's controls. */
    private val provider = DesktopCameraProvider(
        system, devices, streams, permissionPollMillis = 50, retryMillis = 50,
        v4l2Controls = { null })

    @AfterTest
    fun closeTheProvider() {
        provider.close()
    }

    @Test
    fun askingShowsTheOsPromptThenReadsTheAnswerAndListsTheDevicesAgain() {
        system.permissions[Permission.CAMERA] = PermissionStatus.REQUESTABLE
        system.answer = PermissionStatus.GRANTED
        val refreshes = devices.refreshes

        runBlocking { provider.request(Permission.CAMERA) }

        assertEquals(listOf(Permission.CAMERA), system.requests)
        assertEquals(PermissionStatus.GRANTED, provider.permissionStatus(Permission.CAMERA).value)
        assertTrue(devices.refreshes > refreshes, "the answer may have opened up devices")
    }

    @OptIn(ExperimentalTestApi::class)
    @Test
    fun aRememberedSessionAsksThroughTheDesktopsPrompt() = runComposeUiTest {
        system.permissions[Permission.CAMERA] = PermissionStatus.REQUESTABLE
        system.answer = PermissionStatus.DENIED
        var answers by mutableStateOf(emptyList<PermissionStatus>())
        setContent {
            CompositionLocalProvider(LocalCameraProvider provides provider) {
                val session = rememberCameraSession()
                LaunchedEffect(session) {
                    answers = listOf(
                        session.requestPermission(Permission.CAMERA),
                        // Refused, so not asked again.
                        session.requestPermission(Permission.CAMERA),
                    )
                }
            }
        }
        waitUntil(timeoutMillis = 5_000) { answers.isNotEmpty() }

        assertEquals(listOf(PermissionStatus.DENIED, PermissionStatus.DENIED), answers)
        assertEquals(listOf(Permission.CAMERA), system.requests)
    }

    @Test
    fun camerasFollowTheDevicesAsTheyComeAndGo() {
        assertEquals(listOf(CameraId("v4l2:cam1")), provider.cameras.value.map { it.id })
        val info = provider.cameras.value.single()
        assertEquals("Webcam", info.name)
        assertEquals(Resolution(1280, 720), info.formats.first().resolution)

        devices.records.value = listOf(webcam(key = 1), webcam(key = 2, serial = "cam2"))
        awaitTrue { provider.cameras.value.size == 2 }

        devices.records.value = emptyList()
        awaitTrue { provider.cameras.value.isEmpty() }
    }

    @Test
    fun anOpenStreamsTheDefaultFormatThroughTheBestSourceAndSaysWhatItCanDo() {
        val callback = RecordingCallback()

        provider.open(provider.cameras.value.single(), null, callback)

        val opened = callback.next<Event.Opened>()
        assertEquals(Resolution(1280, 720), opened.format.resolution)
        assertEquals(
            CameraCapabilities(
                photo = Capability.NotImplemented,
                video = Capability.NotImplemented,
                audio = Capability.NotImplemented,
                zoomRatio = Capability.NotImplemented,
                exposureCompensation = Capability.NotImplemented,
                look = Capability.Supported(Unit),
                overlays = Capability.Supported(Unit),
                // Without a capture, no picture in any format.
                pictureFormats = PictureFormat.entries.associateWith { Capability.NotImplemented },
                // Drawn wherever the segmenter's model is.
                background = platformMatteAvailability(),
                // The desktop's only camera, so there's no other to inset.
                recordingInset = Capability.Unsupported,
                // No desktop has an AR runtime.
                ar = Capability.Unsupported,
                arDepth = Capability.Unsupported,
            ),
            opened.capabilities)
        val start = streams.started.single()
        assertEquals(1L, start.source.key)
        assertEquals("image/jpeg,width=1280,height=720,framerate=30/1", start.choice.caps)
        assertTrue(devices.refreshes > 0, "the devices are listed again before an open")
        val preview = assertIs<DesktopPreview>(opened.camera.preview)
        assertNull(preview.geometry.value, "no frame has come yet")

        opened.camera.close()
        awaitTrue { start.stream.closed }
        callback.assertQuiet()
    }

    @Test
    fun aFrontCamerasPreviewMirrorsAndOthersDont() {
        system.facing = CameraFacing.FRONT
        devices.records.value = listOf(webcam(key = 5, serial = "front", facing = CameraFacing.FRONT))
        awaitTrue { provider.cameras.value.singleOrNull()?.id == CameraId("v4l2:front") }
        val callback = RecordingCallback()

        provider.open(provider.cameras.value.single(), null, callback)

        val preview = assertIs<DesktopPreview>(callback.next<Event.Opened>().camera.preview)
        preview.sized(1280, 720)
        assertEquals(true, preview.geometry.value?.mirrored)
        assertEquals(0, preview.geometry.value?.rotationDegrees)
    }

    @Test
    fun aChosenFormatOpensAtItsFastestRate() {
        val callback = RecordingCallback()
        val camera = provider.cameras.value.single()
        val vga = camera.formats.first { it.resolution == Resolution(640, 480) }

        provider.open(camera, vga, callback)

        assertEquals(vga, callback.next<Event.Opened>().format)
        assertEquals("video/x-raw,format=YUY2,width=640,height=480,framerate=30/1",
            streams.started.single().choice.caps)
    }

    @Test
    fun anOpenIsRefusedWithoutThePermission() {
        for (status in listOf(PermissionStatus.REQUESTABLE, PermissionStatus.DENIED, PermissionStatus.RESTRICTED)) {
            system.permissions[Permission.CAMERA] = status
            val callback = RecordingCallback()

            provider.open(provider.cameras.value.single(), null, callback)

            assertEquals(Event.Failed(CameraFailure.PermissionDenied(status)), callback.next<Event.Failed>())
        }
        assertTrue(streams.started.isEmpty())
        assertEquals(PermissionStatus.RESTRICTED, provider.permissionStatus(Permission.CAMERA).value)
    }

    @Test
    fun aPermissionChangeShowsWithinAPoll() {
        val status: StateFlow<PermissionStatus> = provider.permissionStatus(Permission.CAMERA)
        assertEquals(PermissionStatus.GRANTED, status.value)

        system.permissions[Permission.CAMERA] = PermissionStatus.DENIED

        awaitTrue { status.value == PermissionStatus.DENIED }
    }

    @Test
    fun aCameraThatsGoneIsNotFoundAndAFormatItLacksIsUnsupported() {
        val camera = provider.cameras.value.single()
        devices.records.value = emptyList()
        val gone = RecordingCallback()
        provider.open(camera, null, gone)
        assertEquals(Event.Failed(CameraFailure.NotFound), gone.next<Event.Failed>())

        devices.records.value = listOf(webcam(key = 1))
        val unsupported = RecordingCallback()
        provider.open(camera, CameraFormat(Resolution(4000, 3000), listOf(30f..30f)), unsupported)
        assertEquals(Event.Failed(CameraFailure.UnsupportedFormat), unsupported.next<Event.Failed>())
    }

    @Test
    fun aSourceThatCantStreamTheCameraHandsOverToTheNext() {
        // Windows: Media Foundation can't negotiate, so kernel streaming opens the same camera.
        system.os = DesktopOs.WINDOWS
        val provider = DesktopCameraProvider(
            system,
            FakeDevices(listOf(windows(key = 1, api = "mediafoundation"), windows(key = 2, api = "ks"))),
            streams, permissionPollMillis = 50, retryMillis = 50)
        try {
            streams.script += StreamStart.Failed(StreamError(StreamError.STREAM, 4, "not negotiated", null))
            val callback = RecordingCallback()

            provider.open(provider.cameras.value.single(), null, callback)

            callback.next<Event.Opened>()
            assertEquals(listOf(1L, 2L), streams.started.map { it.source.key })
        } finally {
            provider.close()
        }
    }

    @Test
    fun aBusyCameraIsInUseWithoutTryingAnotherSource() {
        streams.script += StreamStart.Failed(
            StreamError(StreamError.RESOURCE, StreamError.RESOURCE_BUSY, "busy", null))
        devices.records.value = listOf(webcam(key = 1), pipewire(key = 2))
        awaitTrue { provider.cameras.value.size == 1 && devices.records.value.size == 2 }
        val callback = RecordingCallback()

        provider.open(provider.cameras.value.single(), null, callback)

        assertEquals(Event.Failed(CameraFailure.InUse), callback.next<Event.Failed>())
        assertEquals(listOf(1L), streams.started.map { it.source.key })
    }

    @Test
    fun anOpenThatThrowsFailsAndTheNextOneStillOpens() {
        streams.throwing = UnsatisfiedLinkError("Unable to load library 'gstreamer-1.0'")
        val failed = RecordingCallback()

        provider.open(provider.cameras.value.single(), null, failed)

        assertEquals(Event.Failed(CameraFailure.SystemError(0)), failed.next<Event.Failed>())
        failed.assertQuiet()
        // The provider's thread goes on to the next open.
        val callback = RecordingCallback()
        provider.open(provider.cameras.value.single(), null, callback)
        assertIs<DesktopPreview>(callback.next<Event.Opened>().camera.preview).frames.close()
    }

    @Test
    fun aRetryThatThrowsFailsTheCameraItWasBringingBack() {
        val callback = RecordingCallback()
        provider.open(provider.cameras.value.single(), null, callback)
        val opened = callback.next<Event.Opened>()
        val first = streams.started.single()
        streams.throwing = IllegalStateException("the pipeline went away")

        first.events.onFailed(StreamError(StreamError.RESOURCE, StreamError.RESOURCE_BUSY, "busy", null))

        assertEquals(Event.Interrupted(InterruptionReason.IN_USE_BY_ANOTHER_APP), callback.next<Event.Interrupted>())
        assertEquals(Event.Failed(CameraFailure.SystemError(0)), callback.next<Event.Failed>())
        assertTrue(first.stream.closed)
        assertIs<DesktopPreview>(opened.camera.preview).frames.close()
    }

    @Test
    fun aCameraTakenWhileStreamingIsInterruptedThenResumes() {
        val callback = RecordingCallback()
        provider.open(provider.cameras.value.single(), null, callback)
        callback.next<Event.Opened>()
        val first = streams.started.single()
        streams.script += StreamStart.Failed(
            StreamError(StreamError.RESOURCE, StreamError.RESOURCE_BUSY, "busy", null))

        first.events.onFailed(StreamError(StreamError.RESOURCE, StreamError.RESOURCE_BUSY, "busy", null))

        assertEquals(Event.Interrupted(InterruptionReason.IN_USE_BY_ANOTHER_APP), callback.next<Event.Interrupted>())
        assertEquals(Event.InterruptionEnded, callback.next<Event.InterruptionEnded>())
        assertTrue(first.stream.closed)
        assertEquals(3, streams.started.size, "one start, one busy retry, one that streams")
        callback.assertQuiet()
    }

    @Test
    fun aCameraStopsAsSoonAsTheOsSaysItsPermissionWasTakenBack() {
        // A poll too slow to see it, so only the OS's word stops the camera. Like the other
        // providers here, it's kept off any real camera's controls.
        val provider = DesktopCameraProvider(
            system, devices, streams, permissionPollMillis = 60_000, retryMillis = 50,
            v4l2Controls = { null })
        try {
            val callback = RecordingCallback()
            provider.open(provider.cameras.value.single(), null, callback)
            val opened = callback.next<Event.Opened>()
            val running = streams.started.single()

            system.permissions[Permission.CAMERA] = PermissionStatus.DENIED
            system.watcher!!()

            assertEquals(
                Event.Failed(CameraFailure.PermissionDenied(PermissionStatus.DENIED)),
                callback.next<Event.Failed>())
            assertTrue(running.stream.closed)
            assertEquals(PermissionStatus.DENIED, provider.permissionStatus(Permission.CAMERA).value)
            assertIs<DesktopPreview>(opened.camera.preview).frames.close()
        } finally {
            provider.close()
        }
        assertNull(system.watcher, "the provider stops watching as it closes")
    }

    @Test
    fun aCameraStopsWithinAPollWhereTheOsNeverSaysItsPermissionWasTakenBack() {
        val callback = RecordingCallback()
        provider.open(provider.cameras.value.single(), null, callback)
        val opened = callback.next<Event.Opened>()
        val running = streams.started.single()

        // A reset, after which the OS would ask again.
        system.permissions[Permission.CAMERA] = PermissionStatus.REQUESTABLE

        assertEquals(
            Event.Failed(CameraFailure.PermissionDenied(PermissionStatus.REQUESTABLE)),
            callback.next<Event.Failed>())
        assertTrue(running.stream.closed)
        assertIs<DesktopPreview>(opened.camera.preview).frames.close()

        // Given back, the camera opens again.
        system.permissions[Permission.CAMERA] = PermissionStatus.GRANTED
        val again = RecordingCallback()
        provider.open(provider.cameras.value.single(), null, again)
        assertIs<DesktopPreview>(again.next<Event.Opened>().camera.preview).frames.close()
    }

    @Test
    fun aCameraUnpluggedWhileStreamingIsDisconnected() {
        val callback = RecordingCallback()
        provider.open(provider.cameras.value.single(), null, callback)
        val opened = callback.next<Event.Opened>()
        val running = streams.started.single()

        devices.records.value = emptyList()
        awaitTrue { provider.cameras.value.isEmpty() }
        running.events.onEnded()

        assertEquals(Event.Failed(CameraFailure.Disconnected), callback.next<Event.Failed>())
        assertTrue(running.stream.closed)
        val preview = assertIs<DesktopPreview>(opened.camera.preview)
        preview.frames.close()
    }

    @Test
    fun aFailureWhileStreamingIsReportedOnceAndLateReportsAreIgnored() {
        val callback = RecordingCallback()
        provider.open(provider.cameras.value.single(), null, callback)
        callback.next<Event.Opened>()
        val running = streams.started.single()

        running.events.onFailed(StreamError(StreamError.RESOURCE, StreamError.RESOURCE_SETTINGS, "x", "hr: 0xc00d5212"))
        running.events.onEnded()

        assertEquals(Event.Failed(CameraFailure.SystemError(0xc00d5212.toInt())), callback.next<Event.Failed>())
        callback.assertQuiet()
    }

    @Test
    fun anOpenGivenUpWhileItStartsSaysNothingAndReleasesItsStream() {
        val gate = CountDownLatch(1)
        streams.gate = gate
        val callback = RecordingCallback()

        val pending = provider.open(provider.cameras.value.single(), null, callback)
        awaitTrue { streams.waiting }
        pending.cancel()
        gate.countDown()

        awaitTrue { streams.cancelledStarts == 1 }
        callback.assertQuiet()
    }

    @Test
    fun closingTheProviderStopsEveryCamera() {
        val callback = RecordingCallback()
        provider.open(provider.cameras.value.single(), null, callback)
        callback.next<Event.Opened>()

        provider.close()

        assertTrue(streams.started.single().stream.closed)
        assertTrue(devices.closed)
        val late = RecordingCallback()
        provider.open(provider.cameras.value.single(), null, late)
        assertEquals(Event.Failed(CameraFailure.NotFound), late.next<Event.Failed>())
    }

    /** What a callback heard. */
    internal sealed interface Event {
        data class Opened(val camera: OpenedCamera, val format: CameraFormat, val capabilities: CameraCapabilities) : Event
        data class Interrupted(val reason: InterruptionReason) : Event
        data object InterruptionEnded : Event
        data class Failed(val failure: CameraFailure) : Event
        data class CapabilitiesChanged(val capabilities: CameraCapabilities) : Event
    }

    /** Records what the provider says, in order, from whichever thread says it. */
    internal class RecordingCallback : CameraCallback {
        /** What it heard, not yet taken. */
        private val events = LinkedBlockingQueue<Event>()

        override fun onOpened(camera: OpenedCamera, format: CameraFormat, capabilities: CameraCapabilities) {
            events += Event.Opened(camera, format, capabilities)
        }

        override fun onCapabilitiesChanged(capabilities: CameraCapabilities) {
            events += Event.CapabilitiesChanged(capabilities)
        }

        override fun onInterrupted(reason: InterruptionReason) {
            events += Event.Interrupted(reason)
        }

        override fun onInterruptionEnded() {
            events += Event.InterruptionEnded
        }

        override fun onFailed(failure: CameraFailure) {
            events += Event.Failed(failure)
        }

        /** The next event, which must be a [T]. */
        inline fun <reified T : Event> next(): T {
            val event = take() ?: fail("Nothing was heard")
            return event as? T ?: fail("Heard $event")
        }

        /** The next event within a few seconds, or null. */
        fun take(): Event? = events.poll(WAIT_SECONDS, TimeUnit.SECONDS)

        /** Checks nothing more is heard for a moment. */
        fun assertQuiet() {
            assertNull(events.poll(QUIET_MILLIS, TimeUnit.MILLISECONDS))
        }
    }

    /** An OS whose answers the test sets. */
    internal class FakeSystem : DesktopSystem {
        override var os: DesktopOs = DesktopOs.LINUX

        override val sandboxed: Boolean = false

        /** Where each permission stands. */
        val permissions = java.util.concurrent.ConcurrentHashMap(
            Permission.entries.associateWith { PermissionStatus.GRANTED })

        /** Which way every camera faces. */
        @Volatile
        var facing: CameraFacing = CameraFacing.EXTERNAL

        /** The answer the OS's prompt gives, or null where it shows none. */
        @Volatile
        var answer: PermissionStatus? = null

        /** Every prompt shown, in order. */
        val requests: MutableList<Permission> = java.util.concurrent.CopyOnWriteArrayList()

        /** Takes the OS's word that a permission changed, while the provider watches. */
        @Volatile
        var watcher: (() -> Unit)? = null

        override fun permission(permission: Permission): PermissionStatus = permissions.getValue(permission)

        override fun watchPermissions(changed: () -> Unit): AutoCloseable {
            watcher = changed
            return AutoCloseable { watcher = null }
        }

        override suspend fun request(permission: Permission) {
            requests += permission
            answer?.let { permissions[permission] = it }
        }

        override fun facing(properties: Map<String, String>): CameraFacing = facing
    }

    /** Devices the test lists. */
    internal class FakeDevices(initial: List<DeviceRecord>) : DeviceSource {
        override val records = MutableStateFlow(initial)

        /** How often the provider asked for a fresh list. */
        @Volatile
        var refreshes = 0

        /** Whether the provider closed it. */
        @Volatile
        var closed = false

        override fun createSource(record: DeviceRecord): Pointer? = null

        override fun refresh() {
            refreshes++
        }

        override fun close() {
            closed = true
        }
    }

    /** Streams that start as the test scripts, streaming by default. */
    internal class FakeStreams : StreamFactory {
        /** One start the provider asked for. */
        class Start(
            val source: DeviceRecord,
            val choice: StreamChoice,
            val events: StreamEvents,
            val stream: FakeStream,
        )

        /** A stream that only notes it was closed. */
        class FakeStream : CameraStream {
            @Volatile
            var closed = false

            override fun close() {
                closed = true
            }
        }

        /** Every start asked for, in order. */
        val started: MutableList<Start> = java.util.concurrent.CopyOnWriteArrayList()

        /** How the next starts go, in order; once it's empty they stream. */
        val script: MutableList<StreamStart> = java.util.concurrent.CopyOnWriteArrayList()

        /** Holds each start until it opens, where set. */
        @Volatile
        var gate: CountDownLatch? = null

        /** Whether a start is held at [gate]. */
        @Volatile
        var waiting = false

        /** Starts that found their caller had given up. */
        @Volatile
        var cancelledStarts = 0

        /** What the next start throws, where set, as a broken binding to GStreamer would. */
        @Volatile
        var throwing: Throwable? = null

        override fun start(
            source: DeviceRecord,
            choice: StreamChoice,
            preview: DesktopPreview,
            events: StreamEvents,
            cancelled: () -> Boolean,
        ): StreamStart {
            val stream = FakeStream()
            started += Start(source, choice, events, stream)
            throwing?.let {
                throwing = null
                throw it
            }
            gate?.let {
                waiting = true
                it.await(WAIT_SECONDS, TimeUnit.SECONDS)
            }
            if (cancelled()) {
                cancelledStarts++
                return StreamStart.Cancelled
            }
            val scripted = if (script.isEmpty()) null else script.removeAt(0)
            return scripted ?: StreamStart.Streaming(stream, choice.option.width, choice.option.height)
        }
    }

    internal companion object {
        /** How long anything the test waits for may take. */
        const val WAIT_SECONDS = 5L

        /** How long nothing must be heard to count as quiet. */
        const val QUIET_MILLIS = 300L

        /** A webcam's caps: JPEG at 720p, raw at VGA. */
        const val CAPS = "image/jpeg, width=(int)1280, height=(int)720, framerate=(fraction){ 30/1, 15/1 }; " +
            "video/x-raw, format=(string)YUY2, width=(int)640, height=(int)480, framerate=(fraction)30/1"

        fun webcam(key: Long, serial: String = "cam1", facing: CameraFacing = CameraFacing.EXTERNAL) = DeviceRecord(
            key, "Webcam", "Video/Source", CAPS,
            mapOf("device.api" to "v4l2", "device.path" to "/dev/video${key * 2}", "device.serial" to serial),
            facing)

        fun pipewire(key: Long) = DeviceRecord(
            key, "Webcam", "Video/Source", CAPS,
            mapOf("node.name" to "v4l2_input.cam", "api.v4l2.path" to "/dev/video2", "object.serial" to "40"))

        fun windows(key: Long, api: String) = DeviceRecord(
            key, "Webcam", "Video/Source", CAPS,
            mapOf("device.api" to api, "device.path" to "\\\\?\\usb#vid_1&pid_2#5&abc#{${api}}\\global"))

        fun awaitTrue(condition: () -> Boolean) {
            val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(WAIT_SECONDS)
            while (!condition()) {
                if (System.nanoTime() > deadline) fail("Timed out")
                Thread.sleep(10)
            }
        }
    }
}
