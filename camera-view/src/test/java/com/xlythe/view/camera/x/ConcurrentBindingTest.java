package com.xlythe.view.camera.x;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertSame;
import static org.junit.Assert.assertThrows;
import static org.junit.Assert.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import androidx.annotation.NonNull;
import androidx.camera.core.Camera;
import androidx.camera.core.CameraSelector;
import androidx.camera.core.ConcurrentCamera;
import androidx.camera.core.UseCaseGroup;
import androidx.camera.lifecycle.ProcessCameraProvider;
import androidx.lifecycle.LifecycleOwner;

import org.junit.After;
import org.junit.Before;
import org.junit.Test;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

/**
 * Binding two views' cameras together, against fake members and a provider that records what it
 * is asked: nothing is unbound or bound again while a member records, since that ends the
 * recording.
 */
public class ConcurrentBindingTest {
    /** A view's backend that remembers what it was told. */
    private static final class FakeMember implements ConcurrentBinding.Member {
        /** The lifecycle its camera is bound to. */
        final LifecycleOwner owner = mock(LifecycleOwner.class);
        /** Cameras another member's bind handed it, in order. */
        final List<Camera> rebound = new ArrayList<>();
        /** Whether it still has its camera. */
        boolean holds = true;
        /** Whether a recording runs on its camera. */
        boolean recording;
        /** How many times it was told it can bind. */
        int allowed;

        @NonNull
        @Override
        public LifecycleOwner lifecycleOwner() {
            return owner;
        }

        @Override
        public void onRebound(@NonNull Camera camera) {
            rebound.add(camera);
        }

        @Override
        public boolean holdsCamera() {
            return holds;
        }

        @Override
        public boolean isRecording() {
            return recording;
        }

        @Override
        public void onBindAllowed() {
            allowed++;
        }
    }

    /** The provider every bind goes through. */
    private final ProcessCameraProvider mProvider = mock(ProcessCameraProvider.class);
    /** The back camera's selector. */
    private final CameraSelector mBack = mock(CameraSelector.class);
    /** The front camera's selector. */
    private final CameraSelector mFront = mock(CameraSelector.class);
    /** What the back view binds. */
    private final UseCaseGroup mBackGroup = mock(UseCaseGroup.class);
    /** What the front view binds. */
    private final UseCaseGroup mFrontGroup = mock(UseCaseGroup.class);
    /** The back camera, bound alone. */
    private final Camera mBackAlone = mock(Camera.class);
    /** The back camera, bound together with the front. */
    private final Camera mBackTogether = mock(Camera.class);
    /** The front camera, bound together with the back. */
    private final Camera mFrontTogether = mock(Camera.class);
    /** The view showing the back camera. */
    private final FakeMember mBackView = new FakeMember();
    /** The view showing the front camera. */
    private final FakeMember mFrontView = new FakeMember();

    @Before
    public void setUp() {
        ConcurrentBinding.resetForTesting();
        when(mProvider.bindToLifecycle(any(LifecycleOwner.class), any(CameraSelector.class),
                any(UseCaseGroup.class))).thenReturn(mBackAlone);
        ConcurrentCamera together = mock(ConcurrentCamera.class);
        when(together.getCameras()).thenReturn(Arrays.asList(mBackTogether, mFrontTogether));
        when(mProvider.bindToLifecycle(anyList())).thenReturn(together);
    }

    @After
    public void tearDown() {
        ConcurrentBinding.resetForTesting();
    }

    /** Back then front: the back binds alone, then both are unbound and bound as one. */
    private void bindBoth() {
        assertSame(mBackAlone, ConcurrentBinding.bind(mProvider, mBackView, mBack, mBackGroup));
        assertSame(mFrontTogether,
                ConcurrentBinding.bind(mProvider, mFrontView, mFront, mFrontGroup));
    }

    @Test
    public void theSecondViewBindsBothCamerasTogether() {
        bindBoth();

        verify(mProvider).bindToLifecycle(mBackView.owner, mBack, mBackGroup);
        verify(mProvider, times(1)).unbindAll();
        verify(mProvider, times(1)).bindToLifecycle(anyList());
        assertEquals(Arrays.asList(mBackTogether), mBackView.rebound);
        assertTrue(ConcurrentBinding.isMember(mBackView));
        assertTrue(ConcurrentBinding.isMember(mFrontView));
    }

    @Test
    public void aRecordingIsSeenOnlyBesideIt() {
        bindBoth();
        mBackView.recording = true;

        assertTrue(ConcurrentBinding.isRecordingBeside(mFrontView));
        assertFalse("Its own recording doesn't hold it",
                ConcurrentBinding.isRecordingBeside(mBackView));
    }

    @Test
    public void nothingIsBoundAgainWhileAMemberRecords() {
        bindBoth();
        mBackView.recording = true;

        // The front view asking for a recording of its own, or anything else a bind changes.
        assertThrows(IllegalStateException.class,
                () -> ConcurrentBinding.bind(mProvider, mFrontView, mFront, mFrontGroup));

        verify(mProvider, times(1)).unbindAll();
        verify(mProvider, times(1)).bindToLifecycle(anyList());
        assertEquals("The recording view's camera wasn't replaced",
                Arrays.asList(mBackTogether), mBackView.rebound);
    }

    @Test
    public void aWaitingViewIsToldOnceTheRecordingEnds() {
        bindBoth();
        mBackView.recording = true;
        ConcurrentBinding.await(mFrontView);

        // The recording view binds again while it still records, as it does when it starts.
        ConcurrentBinding.bind(mProvider, mBackView, mBack, mBackGroup);
        assertEquals("Told while the recording still runs", 0, mFrontView.allowed);

        mBackView.recording = false;
        ConcurrentBinding.bind(mProvider, mBackView, mBack, mBackGroup);
        assertEquals(1, mFrontView.allowed);

        // And only once.
        ConcurrentBinding.bind(mProvider, mBackView, mBack, mBackGroup);
        assertEquals(1, mFrontView.allowed);
    }

    @Test
    public void aViewThatLeavesUnbindsEverything() {
        bindBoth();

        ConcurrentBinding.leave(mProvider, mFrontView);

        verify(mProvider, times(2)).unbindAll();
        assertFalse(ConcurrentBinding.isMember(mFrontView));
    }

    @Test
    public void aViewThatLeavesBesideARecordingUnbindsNothing() {
        bindBoth();
        mBackView.recording = true;

        ConcurrentBinding.leave(mProvider, mFrontView);
        // The back view is told it has no company left.
        ConcurrentBinding.dissolve(mProvider);

        verify(mProvider, times(1)).unbindAll();
        assertFalse(ConcurrentBinding.isMember(mFrontView));
        assertTrue("Its camera is still bound together", ConcurrentBinding.isMember(mBackView));

        // Once the recording ends, the back view binds alone, and what was left goes first.
        mBackView.recording = false;
        ConcurrentBinding.forget(mBackView);
        ConcurrentBinding.releaseLeftovers(mProvider);
        verify(mProvider, times(2)).unbindAll();

        // And only once.
        ConcurrentBinding.releaseLeftovers(mProvider);
        verify(mProvider, times(2)).unbindAll();
    }

    @Test
    public void leftoversAreKeptWhileTheirCamerasStillStreamTogether() {
        bindBoth();

        // A third view, binding alone.
        ConcurrentBinding.releaseLeftovers(mProvider);

        verify(mProvider, times(1)).unbindAll();
        assertTrue(ConcurrentBinding.isMember(mBackView));
    }

    @Test
    public void leftoversOfViewsThatWentAreUnbound() {
        bindBoth();
        mBackView.holds = false;
        mFrontView.holds = false;

        ConcurrentBinding.releaseLeftovers(mProvider);

        verify(mProvider, times(2)).unbindAll();
    }

    @Test
    public void nothingIsLeftOverWhenNothingWasBoundTogether() {
        ConcurrentBinding.bind(mProvider, mBackView, mBack, mBackGroup);
        ConcurrentBinding.forget(mBackView);

        ConcurrentBinding.releaseLeftovers(mProvider);

        verify(mProvider, never()).unbindAll();
    }

    @Test
    public void aViewThatLeavesIsNotToldItCanBind() {
        bindBoth();
        mBackView.recording = true;
        ConcurrentBinding.await(mFrontView);

        ConcurrentBinding.leave(mProvider, mFrontView);
        mBackView.recording = false;
        ConcurrentBinding.bind(mProvider, mBackView, mBack, mBackGroup);

        assertEquals(0, mFrontView.allowed);
    }
}
