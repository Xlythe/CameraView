package com.xlythe.view.camera;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertSame;
import static org.junit.Assert.assertTrue;

import android.Manifest;
import android.hardware.camera2.CameraAccessException;
import android.system.ErrnoException;
import android.system.OsConstants;

import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.annotation.Config;

import java.io.File;
import java.io.IOException;

/** The failures backends see, read as the errors an app is told. */
@RunWith(RobolectricTestRunner.class)
@Config(sdk = 37)
public class CameraErrorsTest {
    /** The system's ENOSPC, as an errno or as the message older releases give, is a full disc. */
    @Test
    public void noSpaceIsAFullDisc() {
        IOException errno = new IOException("write failed",
                new ErrnoException("write", OsConstants.ENOSPC));
        IOException message = new IOException("write failed: ENOSPC (No space left on device)");

        CameraError fromErrno = CameraErrors.fromThrowable("failed", errno);
        assertTrue(fromErrno instanceof CameraError.StorageFull);
        assertSame("the cause is kept", errno, fromErrno.getCause());
        assertTrue(CameraErrors.fromThrowable("failed", message)
                instanceof CameraError.StorageFull);
        assertFalse(CameraErrors.isStorageFull(
                new IOException("open failed", new ErrnoException("open", OsConstants.EACCES))));
    }

    /** Camera2's refusals read by their reason. */
    @Test
    public void cameraAccessReasonsAreRead() {
        assertTrue(CameraErrors.fromThrowable("failed", new IllegalStateException("wrapped",
                new CameraAccessException(CameraAccessException.CAMERA_IN_USE)))
                instanceof CameraError.CameraBusy);
        assertTrue(CameraErrors.fromThrowable("failed",
                new CameraAccessException(CameraAccessException.MAX_CAMERAS_IN_USE))
                instanceof CameraError.CameraBusy);
        assertTrue(CameraErrors.fromThrowable("failed",
                new CameraAccessException(CameraAccessException.CAMERA_DISCONNECTED))
                instanceof CameraError.CameraDisconnected);
        assertTrue(CameraErrors.fromThrowable("failed",
                new CameraAccessException(CameraAccessException.CAMERA_ERROR))
                instanceof CameraError.Unknown);
    }

    /** A security exception from the camera is the camera permission. */
    @Test
    public void aSecurityExceptionIsTheCameraPermission() {
        CameraError error = CameraErrors.fromThrowable("failed", new SecurityException("no"));

        assertTrue(error instanceof CameraError.PermissionDenied);
        assertEquals(Manifest.permission.CAMERA,
                ((CameraError.PermissionDenied) error).getPermission());
    }

    /** An error already read is passed on as it is, wherever it sits in the chain. */
    @Test
    public void anErrorAlreadyReadIsKept() {
        CameraError busy = new CameraError.CameraBusy("held");

        assertSame(busy, CameraErrors.fromThrowable("failed",
                new IllegalStateException("Failed to open", busy)));
    }

    /** Anything else is unknown, with what it was as the cause. */
    @Test
    public void anythingElseIsUnknown() {
        RuntimeException cause = new RuntimeException("start failed");

        CameraError error = CameraErrors.fromThrowable("failed", cause);

        assertTrue(error instanceof CameraError.Unknown);
        assertSame(cause, error.getCause());
        assertEquals("failed", error.getMessage());
        assertTrue(CameraErrors.fromThrowable("failed", null) instanceof CameraError.Unknown);
    }

    /**
     * A volume with next to no room left is full; one that reports no size at all cannot be asked
     * and is not.
     */
    @Test
    public void littleRoomIsReadFromTheVolume() {
        assertTrue(CameraErrors.hasLittleRoom(volume(1L << 40, 1024)));
        assertFalse(CameraErrors.hasLittleRoom(volume(1L << 40, 1L << 30)));
        assertFalse(CameraErrors.hasLittleRoom(volume(0, 0)));
    }

    /** A write that failed with a cause saying ENOSPC is a full disc whatever the volume says. */
    @Test
    public void aWriteFailureReadsItsCauseFirst() {
        CameraError error = CameraErrors.writeFailed("failed", null,
                new IOException("write failed: ENOSPC (No space left on device)"));

        assertTrue(error instanceof CameraError.StorageFull);
        assertTrue(CameraErrors.writeFailed("failed", null, null)
                instanceof CameraError.Unknown);
    }

    /** A directory that reports the given size and room. */
    private static File volume(long total, long usable) {
        return new File("volume") {
            @Override
            public long getTotalSpace() {
                return total;
            }

            @Override
            public long getUsableSpace() {
                return usable;
            }
        };
    }
}
