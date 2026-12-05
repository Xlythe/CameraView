package com.xlythe.view.camera;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNotEquals;

import android.os.Parcel;

import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.annotation.Config;

/** A lens's optics, its identity, and its trip through a parcel. */
@RunWith(RobolectricTestRunner.class)
@Config(sdk = 37)
public class CameraLensTest {
    /** A typical main lens: 6.3 mm on a sensor 12.24 mm across, which is 22 mm equivalent. */
    @Test
    public void theEquivalentFocalLengthIsMeasuredAcrossTheDiagonal() {
        CameraLens lens = CameraLens.of("0", "5", 1f, 6.3f, 12.24f);

        assertEquals(22, lens.getEquivalentFocalLength());
        assertEquals(6.3f, lens.getFocalLength(), 0f);
        assertEquals(1f, lens.getZoomRatio(), 0f);
    }

    @Test
    public void aSensorOfUnknownSizeHasNoEquivalent() {
        assertEquals(0, CameraLens.of("0", "5", 1f, 6.3f, 0f).getEquivalentFocalLength());
    }

    /** The same lens on the same camera, however its optics were read. */
    @Test
    public void lensesAreEqualByTheirIds() {
        assertEquals(CameraLens.of("0", "5", 1f, 6.3f, 12.24f),
                CameraLens.of("0", "5", 1.01f, 6.3f, 12.24f));
        assertEquals(CameraLens.of("0", "5", 1f, 6.3f, 12.24f).hashCode(),
                CameraLens.of("0", "5", 1.01f, 6.3f, 12.24f).hashCode());
        assertNotEquals(CameraLens.of("0", "5", 1f, 6.3f, 12.24f),
                CameraLens.of("0", "6", 1f, 6.3f, 12.24f));
        assertNotEquals(CameraLens.of("0", "5", 1f, 6.3f, 12.24f),
                CameraLens.of("1", "5", 1f, 6.3f, 12.24f));
    }

    @Test
    public void aLensSurvivesAParcel() {
        CameraLens lens = CameraLens.of("0", "6", 2.74f, 7.9f, 5.6f);
        Parcel parcel = Parcel.obtain();
        try {
            lens.writeToParcel(parcel, 0);
            parcel.setDataPosition(0);
            CameraLens read = CameraLens.CREATOR.createFromParcel(parcel);

            assertEquals(lens, read);
            assertEquals(2.74f, read.getZoomRatio(), 0f);
            assertEquals(7.9f, read.getFocalLength(), 0f);
            assertEquals(61, read.getEquivalentFocalLength());
        } finally {
            parcel.recycle();
        }
    }
}
