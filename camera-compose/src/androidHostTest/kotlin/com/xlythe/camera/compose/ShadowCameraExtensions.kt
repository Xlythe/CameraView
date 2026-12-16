package com.xlythe.camera.compose

import android.hardware.camera2.CameraExtensionCharacteristics
import org.robolectric.annotation.Implementation
import org.robolectric.annotation.Implements
import org.robolectric.annotation.Resetter
import java.util.concurrent.CountDownLatch

/**
 * The phone maker's extension service, which lists no photo modes of its own, or, once told to,
 * never answers, as a slow or broken one on some phones doesn't.
 *
 * The real class binds to the service and waits for it on a condition variable timed by the
 * system clock, which never moves under Robolectric, so it never answers here either; this one
 * answers unless told not to, and lets the question go once the test is over.
 */
@Implements(value = CameraExtensionCharacteristics::class, minSdk = 31)
class ShadowCameraExtensions {
    @Implementation
    protected fun getSupportedExtensions(): List<Int> {
        asked++
        withheld?.await()
        return emptyList()
    }

    companion object {
        /** Holds every question until the test is over, while the service never answers. */
        @Volatile
        private var withheld: CountDownLatch? = null

        /** How many times the service has been asked, since the last reset. */
        @Volatile
        var asked = 0
            private set

        /** Has the service answer no question until the test is over. */
        fun neverAnswer() {
            withheld = CountDownLatch(1)
        }

        /**
         * Lets every question held go, unanswered, and answers again. A test that holds questions
         * calls it as it ends too, as Robolectric may not.
         */
        @Resetter
        @JvmStatic
        fun reset() {
            withheld?.countDown()
            withheld = null
            asked = 0
        }
    }
}
