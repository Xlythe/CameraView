package com.xlythe.view.camera;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import androidx.annotation.NonNull;

import org.junit.After;
import org.junit.Before;
import org.junit.Test;

import java.lang.ref.WeakReference;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collection;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

/**
 * The process-wide record of open cameras, against fake holders and the concurrent sets a
 * device might list: a phone that streams its back and front cameras together, and one that
 * streams nothing beside anything.
 */
public class OpenCamerasTest {
    /** A phone listing its main back camera with its front one, and the front with a second back. */
    private static final Collection<Set<String>> PHONE = Arrays.asList(
            new HashSet<>(Arrays.asList("0", "1")),
            new HashSet<>(Arrays.asList("1", "2")));

    /** A device that streams one camera at a time. */
    private static final Collection<Set<String>> NONE = Collections.emptyList();

    /** A view's backend that remembers what it was told. */
    private static final class FakeHolder implements OpenCameras.Holder {
        /** Every change of company, in order. */
        final List<Boolean> told = new ArrayList<>();
        /** Whether it can take a camera beside it. */
        boolean canShare = true;
        /** Whether it still has its camera. */
        boolean holds = true;

        @Override
        public void onCompanyChanged(boolean hasCompany) {
            told.add(hasCompany);
        }

        @Override
        public boolean canShare() {
            return canShare;
        }

        @Override
        public boolean holdsCamera() {
            return holds;
        }
    }

    private final FakeHolder back = new FakeHolder();
    private final FakeHolder front = new FakeHolder();
    private final FakeHolder third = new FakeHolder();

    @Before
    @After
    public void forget() {
        OpenCameras.resetForTesting();
    }

    @NonNull
    private static Collection<String> held(String... ids) {
        return Arrays.asList(ids);
    }

    // The verdict.

    @Test
    public void theFirstCameraOpensAlone() {
        assertEquals(OpenCameras.ALONE, OpenCameras.verdict(PHONE, held(), "0"));
        assertEquals(OpenCameras.ALONE, OpenCameras.verdict(NONE, held(), "0"));
    }

    @Test
    public void aCameraInTheSameSetAsTheOpenOneOpensBesideIt() {
        assertEquals(OpenCameras.BESIDE, OpenCameras.verdict(PHONE, held("0"), "1"));
        assertEquals(OpenCameras.BESIDE, OpenCameras.verdict(PHONE, held("1"), "2"));
    }

    @Test
    public void aCameraOutsideEverySetWithTheOpenOneIsBusy() {
        assertEquals("no set has 0 with 2", OpenCameras.BUSY,
                OpenCameras.verdict(PHONE, held("0"), "2"));
        assertEquals("a device without sets streams one camera", OpenCameras.BUSY,
                OpenCameras.verdict(NONE, held("0"), "1"));
        assertEquals("three is more than any set holds", OpenCameras.BUSY,
                OpenCameras.verdict(PHONE, held("0", "1"), "2"));
    }

    @Test
    public void aCameraAlreadyOpenIsBusy() {
        assertEquals(OpenCameras.BUSY, OpenCameras.verdict(PHONE, held("0"), "0"));
    }

    // The record.

    @Test
    public void openingBesideAnotherTellsItItHasCompany() {
        assertEquals(OpenCameras.ALONE, OpenCameras.claim(back, "0", PHONE));
        assertTrue(back.told.isEmpty());
        assertFalse(OpenCameras.hasCompany(back));

        assertEquals(OpenCameras.BESIDE, OpenCameras.claim(front, "1", PHONE));
        assertEquals(Collections.singletonList(true), back.told);
        assertTrue("the newcomer is told by its verdict, not called back", front.told.isEmpty());
        assertTrue(OpenCameras.hasCompany(back));
        assertTrue(OpenCameras.hasCompany(front));
    }

    @Test
    public void theLastCameraLeftIsToldItIsAlone() {
        OpenCameras.claim(back, "0", PHONE);
        OpenCameras.claim(front, "1", PHONE);

        OpenCameras.release(front);
        assertEquals(Arrays.asList(true, false), back.told);
        assertFalse(OpenCameras.hasCompany(back));

        OpenCameras.release(back);
        assertEquals("nobody is left to tell", 2, back.told.size());
    }

    @Test
    public void aBusyCameraIsNotRecorded() {
        OpenCameras.claim(back, "0", NONE);
        assertEquals(OpenCameras.BUSY, OpenCameras.claim(front, "1", NONE));

        assertTrue(back.told.isEmpty());
        assertFalse(OpenCameras.hasCompany(back));
        assertTrue(OpenCameras.heldByOthers(back).isEmpty());
        // Releasing what was never recorded changes nothing.
        OpenCameras.release(front);
        assertTrue(back.told.isEmpty());
    }

    @Test
    public void aHolderThatCannotShareMakesTheNewcomerBusy() {
        OpenCameras.claim(back, "0", PHONE);
        back.canShare = false;

        assertEquals(OpenCameras.BUSY, OpenCameras.claim(front, "1", PHONE));
        assertTrue(back.told.isEmpty());

        back.canShare = true;
        assertEquals(OpenCameras.BESIDE, OpenCameras.claim(front, "1", PHONE));
    }

    @Test
    public void switchingLensesInPlaceKeepsTheCompany() {
        OpenCameras.claim(back, "0", PHONE);
        OpenCameras.claim(front, "1", PHONE);
        back.told.clear();
        front.told.clear();

        // The front view turns to the second back camera, which also streams beside... nothing
        // the first view holds: 0 and 2 share no set.
        assertEquals(OpenCameras.BUSY, OpenCameras.claim(front, "2", PHONE));
        assertEquals("its camera is let go, which leaves the first alone",
                Collections.singletonList(false), back.told);

        // And back to the front camera, beside the first again.
        assertEquals(OpenCameras.BESIDE, OpenCameras.claim(front, "1", PHONE));
        assertEquals(Arrays.asList(false, true), back.told);
    }

    @Test
    public void aHolderReclaimingItsOwnCameraIsNotBusyWithItself() {
        OpenCameras.claim(back, "0", PHONE);
        assertEquals(OpenCameras.ALONE, OpenCameras.claim(back, "0", PHONE));
        assertTrue(back.told.isEmpty());
    }

    @Test
    public void aThirdCameraIsBusyAndLeavesThePairAlone() {
        OpenCameras.claim(back, "0", PHONE);
        OpenCameras.claim(front, "1", PHONE);
        back.told.clear();

        assertEquals(OpenCameras.BUSY, OpenCameras.claim(third, "2", PHONE));
        assertTrue(back.told.isEmpty());
        assertTrue(front.told.isEmpty());
        assertEquals(Collections.singleton("1"), OpenCameras.heldByOthers(back));
    }

    // Holders that let their cameras go without saying so.

    @Test
    public void aCameraClosedWithoutReleaseDoesNotKeepTheNextViewOut() {
        OpenCameras.claim(back, "0", NONE);
        // Disconnected, failed or closed, and nobody called release().
        back.holds = false;

        assertEquals(OpenCameras.ALONE, OpenCameras.claim(front, "0", NONE));
        assertTrue(OpenCameras.heldByOthers(front).isEmpty());
        assertTrue("it lost its camera itself, so it is not told", back.told.isEmpty());
    }

    @Test
    public void aCompanionThatLetItsCameraGoLeavesTheOtherAlone() {
        OpenCameras.claim(back, "0", PHONE);
        OpenCameras.claim(front, "1", PHONE);
        front.holds = false;
        assertFalse("asked, nothing stale counts", OpenCameras.hasCompany(back));

        // The next view to ask finds the front camera free, and the back one is told twice: alone
        // once the front is forgotten, then beside the newcomer.
        assertEquals(OpenCameras.BESIDE, OpenCameras.claim(third, "1", PHONE));
        assertEquals(Arrays.asList(true, false, true), back.told);
        assertTrue(front.told.isEmpty());
    }

    @Test
    public void aReleaseAlsoForgetsTheStale() {
        OpenCameras.claim(back, "0", PHONE);
        OpenCameras.claim(front, "1", PHONE);
        back.told.clear();
        front.holds = false;

        OpenCameras.release(third);
        assertEquals(Collections.singletonList(false), back.told);
    }

    @Test
    public void aViewDroppedWithoutCloseIsForgotten() throws InterruptedException {
        WeakReference<OpenCameras.Holder> dropped = claimAndDrop("0");
        for (int i = 0; i < 50 && dropped.get() != null; i++) {
            System.gc();
            Thread.sleep(10);
        }
        assertNull("the record keeps nothing alive", dropped.get());

        assertEquals(OpenCameras.ALONE, OpenCameras.claim(front, "0", NONE));
    }

    /** Claims a camera for a holder nothing else refers to, as an app that drops its view. */
    @NonNull
    private static WeakReference<OpenCameras.Holder> claimAndDrop(@NonNull String cameraId) {
        FakeHolder holder = new FakeHolder();
        OpenCameras.claim(holder, cameraId, NONE);
        return new WeakReference<>(holder);
    }
}
