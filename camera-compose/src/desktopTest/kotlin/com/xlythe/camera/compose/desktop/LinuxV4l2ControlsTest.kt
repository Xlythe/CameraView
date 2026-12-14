package com.xlythe.camera.compose.desktop

import com.sun.jna.Platform
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

class LinuxV4l2ControlsTest {
    @Test
    fun theRequestsAreTheKernelsOwn() {
        // As videodev2.h's _IOR and _IOWR build them, which also checks each struct's size.
        assertEquals(0x80685600L, VIDIOC_QUERYCAP)
        assertEquals(0xc008561bL, VIDIOC_G_CTRL)
        assertEquals(0xc008561cL, VIDIOC_S_CTRL)
        assertEquals(0xc0445624L, VIDIOC_QUERYCTRL)
        assertEquals(0xc02c5625L, VIDIOC_QUERYMENU)
    }

    @Test
    fun aNodeThatIsntACameraHasNoControls() {
        // Windows has no device nodes and no C library by that name.
        if (Platform.isWindows()) return
        assertNull(LinuxV4l2Controls.open("/dev/null"))
    }

    @Test
    fun aMissingNodeHasNoControls() {
        if (Platform.isWindows()) return
        assertNull(LinuxV4l2Controls.open("/dev/no-such-camera"))
    }
}
