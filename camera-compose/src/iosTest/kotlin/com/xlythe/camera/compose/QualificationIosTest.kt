@file:OptIn(ExperimentalForeignApi::class, NativeRuntimeApi::class)

package com.xlythe.camera.compose

import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.cinterop.alloc
import kotlinx.cinterop.memScoped
import kotlinx.cinterop.ptr
import kotlinx.cinterop.reinterpret
import kotlinx.cinterop.sizeOf
import kotlinx.cinterop.value
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import platform.Foundation.NSProcessInfo
import platform.Foundation.NSProcessInfoThermalState
import platform.Foundation.thermalState
import platform.Foundation.NSThread
import platform.UIKit.UIDevice
import platform.darwin.KERN_SUCCESS
import platform.darwin.TASK_VM_INFO
import platform.darwin.mach_msg_type_number_tVar
import platform.darwin.mach_task_self_
import platform.darwin.natural_tVar
import platform.darwin.task_info
import platform.darwin.task_vm_info
import platform.posix.RUSAGE_SELF
import platform.posix.getrusage
import platform.posix.rusage
import kotlin.native.runtime.GC
import kotlin.native.runtime.NativeRuntimeApi
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.time.Duration
import kotlin.time.DurationUnit
import kotlin.time.TimeSource

/**
 * Qualifies this machine's AVFoundation cameras with [QualificationSuite], through the provider
 * an app gets. In the simulator, which has no camera, that's discovery, the permission and a
 * camera that isn't there; the report lists what a camera would still have to show.
 *
 * The report is printed between [BEGIN] and [END], which the test results keep.
 */
class QualificationIosTest : PlatformTest() {
    @Test
    fun qualifyThisMachine() = runBlocking {
        val provider = IosCameraProvider(AvfCaptureSystem, dispatchQueue(QUEUE), mainQueue)
        provider.watch()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val session = CameraSession(provider, scope)
        try {
            val report = QualificationSuite(IosHost(session)).run()
            println(BEGIN)
            println(report.toJson())
            println(END)
            assertTrue(report.passed, report.toJson())
            if (report.cameras.isEmpty()) {
                // Where nothing can be opened, every check that needs a camera says so.
                assertEquals(
                    listOf(
                        "open-close", "switching", "interruption", "frame-rate", "resources",
                        "recording-analysis", "capture", "sustained-recording", "av-sync", "thermals"),
                    report.checks.filter { it.status == CheckStatus.SKIPPED }.map { it.name })
            }
        } finally {
            session.close()
            scope.cancel()
            provider.unwatch()
        }
    }

    /** This machine as [QualificationSuite] drives it. */
    private class IosHost(override val session: CameraSession) : QualificationHost {
        override val platform = "ios"

        override val machine = mapOf(
            "model" to UIDevice.currentDevice.model,
            "system" to "${UIDevice.currentDevice.systemName} ${UIDevice.currentDevice.systemVersion}",
            "simulator" to (NSProcessInfo.processInfo.environment["SIMULATOR_DEVICE_NAME"]
                ?.toString() ?: "no"),
        )

        override val source = QualificationSource.CAMERA

        override fun countFrames(clock: TimeSource.WithComparableMarks): FrameCount? = null

        override val noFrameCount =
            "AVCaptureVideoPreviewLayer draws frames without reporting them; counting them needs " +
                "a video data output beside it, which the shared frame analysis (#714) adds"

        override val interruption: InterruptionDriver? = null

        override val noInterruption =
            "iOS interrupts a camera for a call, another app or multitasking, none of which a " +
                "test can cause"

        override val processors = NSProcessInfo.processInfo.activeProcessorCount.toInt()

        override fun thermal(): String = when (val state = NSProcessInfo.processInfo.thermalState) {
            NSProcessInfoThermalState.NSProcessInfoThermalStateNominal -> "nominal"
            NSProcessInfoThermalState.NSProcessInfoThermalStateFair -> "fair"
            NSProcessInfoThermalState.NSProcessInfoThermalStateSerious -> "serious"
            NSProcessInfoThermalState.NSProcessInfoThermalStateCritical -> "critical"
            else -> "state $state"
        }

        override val memoryMeasure = "physical footprint"

        override val notes = listOf(
            "This runner runs the suite on the test's main thread, so on a device, where an open " +
                "camera's preview needs the main queue, the suite has to run in an app instead.",
        )

        override fun resources() = ResourceSample(cpuNanos(), footprintBytes())

        override fun collectGarbage() = GC.collect()

        override fun stall(duration: Duration) {
            NSThread.sleepForTimeInterval(duration.toDouble(DurationUnit.SECONDS))
        }

        // A recording written through AVAssetWriter plays no sound.
        override fun silence() = Unit
    }

    private companion object {
        /** The label of the queue the provider's sessions run on. */
        const val QUEUE = "com.xlythe.camera.compose.qualification"

        /** The line before the report. */
        const val BEGIN = "--- camera qualification report ---"

        /** The line after it. */
        const val END = "--- end of camera qualification report ---"

        /** The CPU time the process has used, user and system, or null where it can't be read. */
        fun cpuNanos(): Long? = memScoped {
            val usage = alloc<rusage>()
            if (getrusage(RUSAGE_SELF, usage.ptr) != 0) return@memScoped null
            val user = usage.ru_utime.tv_sec * 1_000_000_000L + usage.ru_utime.tv_usec * 1_000L
            val system = usage.ru_stime.tv_sec * 1_000_000_000L + usage.ru_stime.tv_usec * 1_000L
            user + system
        }

        /** The process's physical footprint, as Xcode's memory gauge shows it. */
        fun footprintBytes(): Long? = memScoped {
            val info = alloc<task_vm_info>()
            val count = alloc<mach_msg_type_number_tVar>()
            count.value = (sizeOf<task_vm_info>() / sizeOf<natural_tVar>()).toUInt()
            val result = task_info(mach_task_self_, TASK_VM_INFO.toUInt(), info.ptr.reinterpret(), count.ptr)
            if (result == KERN_SUCCESS) info.phys_footprint.toLong() else null
        }
    }
}
