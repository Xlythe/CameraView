package com.xlythe.view.camera.x;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertSame;
import static org.junit.Assert.assertTrue;

import androidx.camera.core.CameraState;

import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.annotation.Config;

/**
 * Which critical camera errors CameraX recovers from on its own.
 *
 * <p>The sequence these tests replay is the one an API 37 emulator recorded with its camera HALs
 * stopped for 8 s during a cold start (#540): the open timed out, CameraX reported a fatal error
 * as it closed the camera, and 700 ms later it opened the camera again for the same use cases.</p>
 */
@RunWith(RobolectricTestRunner.class)
@Config(sdk = {29, 37})
public class CameraRecoveryTest {
    /** The fatal error an open that times out is reported as, while CameraX closes the camera. */
    private static final CameraState FATAL_WHILE_CLOSING = CameraState.create(
            CameraState.Type.CLOSING,
            CameraState.StateError.create(CameraState.ERROR_CAMERA_FATAL_ERROR));

    /** The same error, as CameraX waits to open the camera again. */
    private static final CameraState FATAL_WHILE_PENDING = CameraState.create(
            CameraState.Type.PENDING_OPEN,
            CameraState.StateError.create(CameraState.ERROR_CAMERA_FATAL_ERROR));

    /** The camera opening again. */
    private static final CameraState OPENING = CameraState.create(CameraState.Type.OPENING);

    /** The camera open again. */
    private static final CameraState OPEN = CameraState.create(CameraState.Type.OPEN);

    /** An open that times out starts a recovery, which the camera opening again ends. */
    @Test
    public void aCameraThatOpensAgainRecovers() {
        CameraRecovery recovery = new CameraRecovery();

        assertEquals(CameraRecovery.STARTED, recovery.onStateChanged(FATAL_WHILE_CLOSING));
        assertTrue(recovery.isRecovering());
        assertEquals(CameraRecovery.NONE, recovery.onStateChanged(FATAL_WHILE_PENDING));
        assertEquals(CameraRecovery.NONE, recovery.onStateChanged(OPENING));
        assertTrue("opening isn't open yet", recovery.isRecovering());
        assertEquals(CameraRecovery.RECOVERED, recovery.onStateChanged(OPEN));
        assertFalse(recovery.isRecovering());
        assertNull("nothing is left to report", recovery.giveUp());
    }

    /** An open that fails again during a recovery is part of it, not another. */
    @Test
    public void anotherFailedOpenIsPartOfTheSameRecovery() {
        CameraRecovery recovery = new CameraRecovery();

        recovery.onStateChanged(FATAL_WHILE_CLOSING);
        recovery.onStateChanged(FATAL_WHILE_PENDING);
        recovery.onStateChanged(OPENING);
        assertEquals(CameraRecovery.NONE, recovery.onStateChanged(FATAL_WHILE_CLOSING));
        assertEquals(CameraRecovery.NONE, recovery.onStateChanged(FATAL_WHILE_PENDING));
        assertEquals(CameraRecovery.NONE, recovery.onStateChanged(OPENING));
        assertEquals(CameraRecovery.RECOVERED, recovery.onStateChanged(OPEN));
    }

    /** Once one recovery ends, the next fatal error starts another. */
    @Test
    public void aFatalErrorAfterARecoveryStartsAnother() {
        CameraRecovery recovery = new CameraRecovery();
        recovery.onStateChanged(FATAL_WHILE_CLOSING);
        recovery.onStateChanged(OPEN);

        assertEquals(CameraRecovery.STARTED, recovery.onStateChanged(FATAL_WHILE_CLOSING));
    }

    /** A camera that closes during a recovery has been given up on, with the first error. */
    @Test
    public void aCameraThatClosesHasBeenGivenUpOn() {
        CameraRecovery recovery = new CameraRecovery();
        recovery.onStateChanged(FATAL_WHILE_CLOSING);
        recovery.onStateChanged(FATAL_WHILE_PENDING);

        assertEquals(CameraRecovery.GAVE_UP,
                recovery.onStateChanged(CameraState.create(CameraState.Type.CLOSED)));
        assertSame(FATAL_WHILE_CLOSING.getError(), recovery.giveUp());
        assertFalse(recovery.isRecovering());
    }

    /** A fatal error that comes as the camera closes for good starts nothing to wait for. */
    @Test
    public void aFatalErrorOnAClosedCameraIsNoRecovery() {
        CameraRecovery recovery = new CameraRecovery();

        assertEquals(CameraRecovery.NONE, recovery.onStateChanged(CameraState.create(
                CameraState.Type.CLOSED,
                CameraState.StateError.create(CameraState.ERROR_CAMERA_FATAL_ERROR))));
        assertFalse(recovery.isRecovering());
    }

    /** CameraX doesn't open the camera again after any other critical error. */
    @Test
    public void otherCriticalErrorsAreNoRecovery() {
        int[] critical = {CameraState.ERROR_STREAM_CONFIG, CameraState.ERROR_CAMERA_DISABLED,
                CameraState.ERROR_DO_NOT_DISTURB_MODE_ENABLED, CameraState.ERROR_CAMERA_REMOVED};
        for (int code : critical) {
            CameraRecovery recovery = new CameraRecovery();

            assertEquals("error " + code, CameraRecovery.NONE, recovery.onStateChanged(
                    CameraState.create(CameraState.Type.CLOSING,
                            CameraState.StateError.create(code))));
            assertFalse("error " + code, recovery.isRecovering());
        }
    }

    /** Nor are recoverable errors, which CameraX already reports as such. */
    @Test
    public void recoverableErrorsAreNoRecoveryOfThisKind() {
        CameraRecovery recovery = new CameraRecovery();

        assertEquals(CameraRecovery.NONE, recovery.onStateChanged(CameraState.create(
                CameraState.Type.OPENING,
                CameraState.StateError.create(CameraState.ERROR_CAMERA_IN_USE))));
        assertFalse(recovery.isRecovering());
    }
}
