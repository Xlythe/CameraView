package com.xlythe.camera.compose

import platform.Foundation.NSDate
import platform.Foundation.NSRunLoop
import platform.Foundation.dateWithTimeIntervalSinceNow
import platform.Foundation.runUntilDate
import platform.UIKit.UIInterfaceOrientationPortrait
import kotlin.test.Test
import kotlin.test.assertEquals

/**
 * UIKit's interface orientation where no app runs, as in this test process: there are no scenes to
 * read, so it stays as it starts, in portrait.
 */
class UiInterfaceOrientationTest {
    @Test
    fun withNoAppTheInterfaceStaysInPortrait() {
        val following = UiInterfaceOrientation.follow()
        // Following starts and stops on the main thread, which this test holds until it runs the loop.
        NSRunLoop.currentRunLoop.runUntilDate(NSDate.dateWithTimeIntervalSinceNow(0.1))
        assertEquals(UIInterfaceOrientationPortrait, UiInterfaceOrientation.value)
        following.close()
        NSRunLoop.currentRunLoop.runUntilDate(NSDate.dateWithTimeIntervalSinceNow(0.1))
    }
}
