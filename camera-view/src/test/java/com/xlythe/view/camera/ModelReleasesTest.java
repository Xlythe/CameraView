package com.xlythe.view.camera;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotSame;
import static org.junit.Assert.assertTrue;

import org.junit.After;
import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.annotation.Config;

import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

/**
 * Models are released on a thread of their own, one at a time and in the order they were let go,
 * and a model loaded again can wait for the ones before it; a model is released only once the
 * frame it is reading is done, and never twice.
 */
@RunWith(RobolectricTestRunner.class)
@Config(sdk = {29, 37})
public class ModelReleasesTest {
    /** Long enough that a release still waiting is plainly held back, not slow to run. */
    private static final long STILL_WAITING_MILLIS = 300;
    /** Longer than anything here should take once nothing holds it back. */
    private static final long TIMEOUT_SECONDS = 5;

    @Before
    public void useTheLibrarysOwnThread() {
        ModelReleases.setReleaser(null);
    }

    @After
    public void restoreTheLibrarysOwnThread() {
        ModelReleases.setReleaser(null);
    }

    @Test
    public void releasesRunInOrderOffTheCallersThread() throws Exception {
        List<String> ran = new CopyOnWriteArrayList<>();
        AtomicReference<Thread> releasedOn = new AtomicReference<>();
        CountDownLatch hold = new CountDownLatch(1);

        ModelReleases.release(() -> {
            awaitQuietly(hold);
            releasedOn.set(Thread.currentThread());
            ran.add("first");
        });
        ModelReleases.release(() -> ran.add("second"));

        assertFalse("a held release holds back the ones after it",
                ModelReleases.awaitReleased(STILL_WAITING_MILLIS, TimeUnit.MILLISECONDS));
        assertTrue(ran.isEmpty());
        hold.countDown();
        assertTrue(ModelReleases.awaitReleased(TIMEOUT_SECONDS, TimeUnit.SECONDS));
        assertEquals("first,second", String.join(",", ran));
        assertNotSame("released off the caller's thread", Thread.currentThread(),
                releasedOn.get());
    }

    @Test
    public void aReleaseThatThrowsLeavesTheNextToRun() throws Exception {
        CountDownLatch next = new CountDownLatch(1);

        ModelReleases.release(() -> {
            throw new IllegalStateException("the model would not tear down");
        });
        ModelReleases.release(next::countDown);

        assertTrue("the next release ran", next.await(TIMEOUT_SECONDS, TimeUnit.SECONDS));
    }

    @Test
    public void closingTheGateReturnsAtOnceAndReleasesAfterTheFrameUnderWay() throws Exception {
        ReleaseGate gate = new ReleaseGate();
        CountDownLatch released = new CountDownLatch(1);
        assertTrue("a frame gets through an open gate", gate.enter());

        gate.closeThenRelease(released::countDown);

        assertFalse("no frame gets through once it is closed", gate.enter());
        assertTrue(gate.isClosed());
        assertFalse("the model is not released under the frame it is reading",
                released.await(STILL_WAITING_MILLIS, TimeUnit.MILLISECONDS));
        gate.exit();
        assertTrue("and is released once that frame is done",
                released.await(TIMEOUT_SECONDS, TimeUnit.SECONDS));
    }

    @Test
    public void aGateClosedTwiceReleasesOnce() throws Exception {
        ReleaseGate gate = new ReleaseGate();
        List<String> releases = new CopyOnWriteArrayList<>();

        gate.closeThenRelease(() -> releases.add("release"));
        gate.closeThenRelease(() -> releases.add("release"));

        assertTrue(ModelReleases.awaitReleased(TIMEOUT_SECONDS, TimeUnit.SECONDS));
        assertEquals(1, releases.size());
    }

    @Test
    public void anIdleGateIsDoneAtOnceAndABusyOneOnlyOnceItsFramesAre() {
        ReleaseGate gate = new ReleaseGate();
        assertTrue("nothing under way", gate.awaitIdle(0));

        assertTrue(gate.enter());
        assertTrue(gate.enter());
        assertFalse(gate.awaitIdle(STILL_WAITING_MILLIS));
        gate.exit();
        assertFalse("one frame is still under way", gate.awaitIdle(STILL_WAITING_MILLIS));
        gate.exit();
        assertTrue(gate.awaitIdle(0));
    }

    /** Waits for a latch, for a release to hold the release thread on. */
    private static void awaitQuietly(CountDownLatch latch) {
        try {
            latch.await(TIMEOUT_SECONDS, TimeUnit.SECONDS);
        } catch (InterruptedException error) {
            Thread.currentThread().interrupt();
        }
    }
}
