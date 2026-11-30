package com.xlythe.view.camera.shadow;

import android.opengl.EGL14;
import android.opengl.EGLConfig;
import android.opengl.EGLContext;
import android.opengl.EGLDisplay;
import android.opengl.EGLSurface;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;

import org.robolectric.annotation.Implementation;
import org.robolectric.annotation.Implements;
import org.robolectric.annotation.Resetter;
import org.robolectric.shadows.ShadowEGL14;
import org.robolectric.util.ReflectionHelpers;
import org.robolectric.util.ReflectionHelpers.ClassParameter;

import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * An EGL 1.4 whose configs, extensions and window surfaces a test describes: which configs there
 * are and what each holds, what {@code eglQueryString(EGL_EXTENSIONS)} says, how large a window
 * surface is, and which window surface attributes, such as a colour space, are refused.
 *
 * <p>Robolectric's own shadow hands out one config with no attributes, answers no query, and
 * accepts every surface, so code that picks a config by its sizes (a 10-bit one, say), looks for
 * an extension, or asks a surface its size cannot be reached. This answers
 * {@code eglChooseConfig} the way EGL does - sizes at least those asked for, bit masks containing
 * those asked for, other attributes equal, larger colour buffers first - and
 * {@code eglGetConfigAttrib}, {@code eglQueryString} and {@code eglQuerySurface} from what the test
 * set, and records every window surface's attributes.</p>
 *
 * <p>Calls may arrive on a render thread, so state is guarded by one lock.</p>
 */
@Implements(EGL14.class)
public class ShadowConfiguredEgl14 extends ShadowEGL14 {
    /** The attribute that names a window surface's colour space, from EGL_KHR_gl_colorspace. */
    public static final int EGL_GL_COLORSPACE_KHR = 0x309D;

    /** Attributes compared as bit masks rather than sizes. */
    private static final Set<Integer> MASKS = new HashSet<>(Collections.singletonList(
            EGL14.EGL_RENDERABLE_TYPE));

    /** Attributes compared as at-least sizes. */
    private static final Set<Integer> SIZES = new HashSet<>(java.util.Arrays.asList(
            EGL14.EGL_RED_SIZE, EGL14.EGL_GREEN_SIZE, EGL14.EGL_BLUE_SIZE, EGL14.EGL_ALPHA_SIZE,
            EGL14.EGL_DEPTH_SIZE, EGL14.EGL_STENCIL_SIZE));

    /** Guards everything below. */
    private static final Object sLock = new Object();

    /** The configs, by handle, each with its attributes. */
    private static final Map<Long, Map<Integer, Integer>> sConfigs = new LinkedHashMap<>();

    /** The window surfaces made, by handle, each with its config and attributes. */
    private static final Map<Long, WindowSurface> sWindowSurfaces = new LinkedHashMap<>();

    /** Window surface attribute values refused, by attribute. */
    private static final Map<Integer, Set<Integer>> sRefused = new HashMap<>();

    /** What {@code eglQueryString(EGL_EXTENSIONS)} says, or null for nothing. */
    @Nullable
    private static String sExtensions;

    /** A window surface's width. */
    private static int sSurfaceWidth = 1080;

    /** A window surface's height. */
    private static int sSurfaceHeight = 1920;

    /** The next handle handed out. */
    private static long sNextHandle = 100;

    /** The error the last refused call left. */
    private static int sError = EGL14.EGL_SUCCESS;

    /** One window surface, as it was asked for. */
    public static final class WindowSurface {
        /** What it draws into. */
        @NonNull public final Object window;
        /** Its config's attributes. */
        @NonNull public final Map<Integer, Integer> config;
        /** The attributes it was made with, without the terminating EGL_NONE. */
        @NonNull public final Map<Integer, Integer> attributes;
        /** Whether it has been destroyed. */
        public boolean destroyed;

        WindowSurface(@NonNull Object window, @NonNull Map<Integer, Integer> config,
                @NonNull Map<Integer, Integer> attributes) {
            this.window = window;
            this.config = config;
            this.attributes = attributes;
        }
    }

    /**
     * Adds a config with these attributes, as alternating keys and values.
     *
     * @return the config's handle
     */
    public static long addConfig(int... attributes) {
        synchronized (sLock) {
            Map<Integer, Integer> config = new HashMap<>();
            for (int i = 0; i + 1 < attributes.length; i += 2) {
                config.put(attributes[i], attributes[i + 1]);
            }
            long handle = sNextHandle++;
            sConfigs.put(handle, config);
            return handle;
        }
    }

    /** Sets what {@code eglQueryString(EGL_EXTENSIONS)} says. */
    public static void setExtensions(@Nullable String extensions) {
        synchronized (sLock) {
            sExtensions = extensions;
        }
    }

    /** Sets the size every window surface reports. */
    public static void setSurfaceSize(int width, int height) {
        synchronized (sLock) {
            sSurfaceWidth = width;
            sSurfaceHeight = height;
        }
    }

    /** Refuses window surfaces asked for with this value of an attribute. */
    public static void refuseWindowAttribute(int attribute, int value) {
        synchronized (sLock) {
            Set<Integer> values = sRefused.get(attribute);
            if (values == null) {
                values = new HashSet<>();
                sRefused.put(attribute, values);
            }
            values.add(value);
        }
    }

    /** Every window surface made, in order. */
    @NonNull
    public static List<WindowSurface> getWindowSurfaces() {
        synchronized (sLock) {
            return new ArrayList<>(sWindowSurfaces.values());
        }
    }

    /** The window surfaces made and not yet destroyed, in order. */
    @NonNull
    public static List<WindowSurface> getLiveWindowSurfaces() {
        synchronized (sLock) {
            List<WindowSurface> live = new ArrayList<>();
            for (WindowSurface surface : sWindowSurfaces.values()) {
                if (!surface.destroyed) {
                    live.add(surface);
                }
            }
            return live;
        }
    }

    @Resetter
    public static void reset() {
        synchronized (sLock) {
            sConfigs.clear();
            sWindowSurfaces.clear();
            sRefused.clear();
            sExtensions = null;
            sSurfaceWidth = 1080;
            sSurfaceHeight = 1920;
            sError = EGL14.EGL_SUCCESS;
        }
    }

    @Implementation
    protected static boolean eglChooseConfig(EGLDisplay display, int[] attributes,
            int attributesOffset, EGLConfig[] configs, int configsOffset, int configSize,
            int[] count, int countOffset) {
        Map<Integer, Integer> wanted = new HashMap<>();
        for (int i = attributesOffset; i + 1 < attributes.length
                && attributes[i] != EGL14.EGL_NONE; i += 2) {
            wanted.put(attributes[i], attributes[i + 1]);
        }
        List<Map.Entry<Long, Map<Integer, Integer>>> matches = new ArrayList<>();
        synchronized (sLock) {
            for (Map.Entry<Long, Map<Integer, Integer>> config : sConfigs.entrySet()) {
                if (matches(config.getValue(), wanted)) {
                    matches.add(config);
                }
            }
        }
        // Larger colour buffers first, as EGL sorts them.
        Collections.sort(matches, (a, b) -> colorBits(b.getValue()) - colorBits(a.getValue()));
        int found = 0;
        for (int i = 0; i < matches.size() && configs != null && found < configSize; i++) {
            configs[configsOffset + found++] = ReflectionHelpers.callConstructor(EGLConfig.class,
                    ClassParameter.from(long.class, matches.get(i).getKey()));
        }
        count[countOffset] = configs == null ? matches.size() : found;
        return true;
    }

    @Implementation
    protected static boolean eglGetConfigAttrib(EGLDisplay display, EGLConfig config,
            int attribute, int[] value, int offset) {
        synchronized (sLock) {
            Map<Integer, Integer> attributes = sConfigs.get(config.getNativeHandle());
            if (attributes == null) {
                sError = EGL14.EGL_BAD_CONFIG;
                return false;
            }
            Integer found = attributes.get(attribute);
            value[offset] = found == null ? 0 : found;
            return true;
        }
    }

    @Implementation
    protected static String eglQueryString(EGLDisplay display, int name) {
        synchronized (sLock) {
            return name == EGL14.EGL_EXTENSIONS ? sExtensions : "";
        }
    }

    @Implementation
    protected static EGLSurface eglCreateWindowSurface(EGLDisplay display, EGLConfig config,
            Object window, int[] attributes, int offset) {
        Map<Integer, Integer> asked = new LinkedHashMap<>();
        for (int i = offset; attributes != null && i + 1 < attributes.length
                && attributes[i] != EGL14.EGL_NONE; i += 2) {
            asked.put(attributes[i], attributes[i + 1]);
        }
        synchronized (sLock) {
            for (Map.Entry<Integer, Integer> attribute : asked.entrySet()) {
                Set<Integer> refused = sRefused.get(attribute.getKey());
                if (refused != null && refused.contains(attribute.getValue())) {
                    sError = EGL14.EGL_BAD_ATTRIBUTE;
                    return EGL14.EGL_NO_SURFACE;
                }
            }
            Map<Integer, Integer> configAttributes = sConfigs.get(config.getNativeHandle());
            long handle = sNextHandle++;
            sWindowSurfaces.put(handle, new WindowSurface(window,
                    configAttributes == null ? new HashMap<>() : configAttributes, asked));
            return ReflectionHelpers.callConstructor(EGLSurface.class,
                    ClassParameter.from(long.class, handle));
        }
    }

    @Implementation
    protected static boolean eglQuerySurface(EGLDisplay display, EGLSurface surface,
            int attribute, int[] value, int offset) {
        synchronized (sLock) {
            if (attribute == EGL14.EGL_WIDTH) {
                value[offset] = sSurfaceWidth;
                return true;
            }
            if (attribute == EGL14.EGL_HEIGHT) {
                value[offset] = sSurfaceHeight;
                return true;
            }
            return false;
        }
    }

    @Implementation
    protected static boolean eglDestroySurface(EGLDisplay display, EGLSurface surface) {
        synchronized (sLock) {
            WindowSurface windowSurface = sWindowSurfaces.get(surface.getNativeHandle());
            if (windowSurface != null) {
                windowSurface.destroyed = true;
            }
            return true;
        }
    }

    @Implementation
    protected static boolean eglDestroyContext(EGLDisplay display, EGLContext context) {
        return true;
    }

    @Implementation
    protected static boolean eglTerminate(EGLDisplay display) {
        return true;
    }

    @Implementation
    protected static boolean eglReleaseThread() {
        return true;
    }

    @Implementation
    protected static int eglGetError() {
        synchronized (sLock) {
            int error = sError;
            sError = EGL14.EGL_SUCCESS;
            return error;
        }
    }

    private static boolean matches(@NonNull Map<Integer, Integer> config,
            @NonNull Map<Integer, Integer> wanted) {
        for (Map.Entry<Integer, Integer> attribute : wanted.entrySet()) {
            int key = attribute.getKey();
            int want = attribute.getValue();
            Integer has = config.get(key);
            int value = has == null ? 0 : has;
            if (SIZES.contains(key)) {
                if (value < want) {
                    return false;
                }
            } else if (MASKS.contains(key) || key == EGL14.EGL_SURFACE_TYPE) {
                if ((value & want) != want) {
                    return false;
                }
            } else if (value != want) {
                return false;
            }
        }
        return true;
    }

    private static int colorBits(@NonNull Map<Integer, Integer> config) {
        int bits = 0;
        for (int key : new int[] {EGL14.EGL_RED_SIZE, EGL14.EGL_GREEN_SIZE, EGL14.EGL_BLUE_SIZE,
                EGL14.EGL_ALPHA_SIZE}) {
            Integer value = config.get(key);
            bits += value == null ? 0 : value;
        }
        return bits;
    }
}
