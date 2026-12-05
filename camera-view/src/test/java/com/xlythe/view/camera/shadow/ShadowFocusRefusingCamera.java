package com.xlythe.view.camera.shadow;

import android.hardware.Camera;

import org.robolectric.annotation.Implementation;
import org.robolectric.annotation.Implements;
import org.robolectric.shadows.ShadowCamera;

/**
 * A camera whose service turns down parameters, an autofocus or a read of its parameters, as
 * the old API's camera service does while it is busy. Each refusal throws what the old API
 * throws for it.
 *
 * <p>Its state is static, as the camera service's is: call {@link #reset()} before each test.</p>
 */
@Implements(Camera.class)
public class ShadowFocusRefusingCamera extends ShadowCamera {
    /** Whether setParameters is turned down. */
    private static boolean sRefuseParameters;
    /** Whether autoFocus is turned down. */
    private static boolean sRefuseAutoFocus;
    /** Whether getParameters is turned down. */
    private static boolean sRefuseReads;

    /** Takes everything again. */
    public static void reset() {
        sRefuseParameters = false;
        sRefuseAutoFocus = false;
        sRefuseReads = false;
    }

    /** Turns setParameters down, or takes it again. */
    public static void refuseParameters(boolean refuse) {
        sRefuseParameters = refuse;
    }

    /** Turns autoFocus down, or takes it again. */
    public static void refuseAutoFocus(boolean refuse) {
        sRefuseAutoFocus = refuse;
    }

    /** Turns getParameters down, or answers it again. */
    public static void refuseReads(boolean refuse) {
        sRefuseReads = refuse;
    }

    @Implementation
    @Override
    protected Camera.Parameters getParameters() {
        if (sRefuseReads) {
            throw new RuntimeException("getParameters failed (empty parameters)");
        }
        return super.getParameters();
    }

    @Implementation
    @Override
    protected void setParameters(Camera.Parameters parameters) {
        if (sRefuseParameters) {
            throw new RuntimeException("setParameters failed");
        }
        super.setParameters(parameters);
    }

    @Implementation
    @Override
    protected void autoFocus(Camera.AutoFocusCallback callback) {
        if (sRefuseAutoFocus) {
            throw new RuntimeException("autoFocus failed");
        }
        super.autoFocus(callback);
    }
}
