package com.xlythe.view.camera.x;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertTrue;

import androidx.annotation.NonNull;
import androidx.camera.core.DynamicRange;

import com.xlythe.view.camera.gl.GlFrame;
import com.xlythe.view.camera.gl.HdrFrameRenderer;
import com.xlythe.view.camera.shadow.ShadowFrameSurfaceTexture;
import com.xlythe.view.camera.shadow.ShadowRecordingGles20;

import org.junit.After;
import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.annotation.Config;

import java.util.ArrayList;
import java.util.List;

/**
 * HDR through CameraX's effect, as on Camera2: frames are streamed and drawn in HLG only where
 * HDR is wanted, the effect's context draws HLG into an HLG output, and the camera streams HLG10;
 * otherwise the preview and the recording through the effect are SDR. The effect's context is
 * made able to draw HLG only when asked, since that is fixed as it starts.
 *
 * <p>CameraX itself can't bind in a JVM (see {@code CameraXHarnessTest}), so the bind's choice is
 * tested as the rule it follows, and the effect against Robolectric's EGL, which has no ES 3.0
 * and so never draws HLG.</p>
 */
@RunWith(RobolectricTestRunner.class)
@Config(sdk = {34, 37}, shadows = {ShadowFrameSurfaceTexture.class, ShadowRecordingGles20.class})
public class CameraXHdrEffectTest {
    /** Every effect a test made, so none outlives it. */
    private final List<FrameEffect> effects = new ArrayList<>();

    /** One of the library's own renderers, which draw HLG as well as SDR. */
    private static final class LibraryRenderer implements HdrFrameRenderer {
        @Override
        public boolean onDrawFrame(@NonNull GlFrame frame) {
            return false;
        }
    }

    @Before
    public void setUp() {
        ShadowFrameSurfaceTexture.reset();
        ShadowRecordingGles20.reset();
    }

    @After
    public void tearDown() {
        for (FrameEffect effect : effects) {
            effect.release();
        }
    }

    /** HLG only with HDR wanted, an effect that draws HLG, and a camera that streams it. */
    @Test
    public void framesAreDrawnInHlgOnlyWhereAllThreeAllow() {
        assertEquals(DynamicRange.HLG_10_BIT, CameraXModule.drawnRange(true, true, true));
        assertEquals("SDR wanted", DynamicRange.SDR, CameraXModule.drawnRange(false, true, true));
        assertEquals("an effect that can't draw HLG", DynamicRange.SDR,
                CameraXModule.drawnRange(true, false, true));
        assertEquals("a camera without HLG10, such as one whose HDR is PQ alone",
                DynamicRange.SDR, CameraXModule.drawnRange(true, true, false));
    }

    /** The effect's context is made able to draw HLG when asked, and says so. */
    @Test
    public void anEffectIsMadeForHdrOnlyWhenAsked() {
        FrameEffect plain = create(false);
        assertFalse(plain.isHdrInputAllowed());

        FrameEffect hdr = create(true);
        assertTrue(hdr.isHdrInputAllowed());
    }

    /**
     * An effect whose context can't draw HLG, as Robolectric's has no ES 3.0, says so, and the
     * camera then streams SDR into it and records SDR through it.
     */
    @Test
    public void anEffectThatCannotDrawHlgSaysSo() {
        FrameEffect effect = create(true);
        assertFalse(effect.drawsHlg());
        assertEquals(DynamicRange.SDR,
                CameraXModule.drawnRange(true, effect.drawsHlg(), true));
    }

    private FrameEffect create(boolean hdrInputAllowed) {
        FrameEffect effect = FrameEffect.create(FrameEffect.TARGETS, Runnable::run,
                new LibraryRenderer(), null, null, hdrInputAllowed, error -> {
                    throw new AssertionError("CameraX reported an error", error);
                });
        assertNotNull("Robolectric's EGL should give the effect a context", effect);
        effects.add(effect);
        return effect;
    }
}
