package com.xlythe.view.camera.shadow;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;

import org.robolectric.annotation.Resetter;

import java.io.File;
import java.io.IOException;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.net.JarURLConnection;
import java.net.URL;
import java.net.URLDecoder;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Enumeration;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.jar.JarEntry;
import java.util.jar.JarFile;

/**
 * Resets every shadow in this package before each test.
 *
 * <p>Robolectric resets its own shadows between tests, through the ShadowProviders its annotation
 * processor generates. It calls no {@code @Resetter} of a shadow a test names in
 * {@code @Config(shadows = ...)}, and this module generates no provider. Such a shadow's static
 * fields live as long as the SDK's sandbox, which every class run on that SDK shares. What one
 * class leaves in them then reaches the next class on that SDK to use the shadow, and which class
 * that is follows the order Gradle runs the classes in: the file system's, which differs between
 * CI's ext4 and a Mac's APFS.</p>
 */
public final class TestShadows {
    /** Each shadow's static {@code reset()}, found once per sandbox. */
    private static List<Method> sResets;

    private TestShadows() {}

    /** Resets every shadow in this package, and returns the shadows it reset. */
    @NonNull
    public static synchronized List<Class<?>> resetAll() {
        if (sResets == null) {
            sResets = findResets();
        }
        List<Class<?>> reset = new ArrayList<>();
        for (Method method : sResets) {
            try {
                method.invoke(null);
            } catch (IllegalAccessException e) {
                throw new IllegalStateException(e);
            } catch (InvocationTargetException e) {
                throw new IllegalStateException("Failed to reset " + method.getDeclaringClass(),
                        e.getCause());
            }
            reset.add(method.getDeclaringClass());
        }
        return reset;
    }

    /** The static no-argument {@code reset()} of every class in this package that has one. */
    @NonNull
    private static List<Method> findResets() {
        List<Method> resets = new ArrayList<>();
        for (String name : classesInThisPackage()) {
            Method reset;
            try {
                reset = resetterOf(Class.forName(name, false, TestShadows.class.getClassLoader()));
            } catch (ClassNotFoundException | LinkageError unavailable) {
                // A shadow of a class this SDK lacks can't run on it, so has nothing to reset.
                continue;
            }
            if (reset != null) {
                reset.setAccessible(true);
                resets.add(reset);
            }
        }
        if (resets.isEmpty()) {
            throw new IllegalStateException("Found no shadows to reset");
        }
        return Collections.unmodifiableList(resets);
    }

    /**
     * A shadow's static no-argument {@code @Resetter}, else its static {@code reset()}, or null
     * for a class with neither.
     */
    @Nullable
    private static Method resetterOf(@NonNull Class<?> shadow) {
        Method named = null;
        for (Method method : shadow.getDeclaredMethods()) {
            if (!Modifier.isStatic(method.getModifiers()) || method.getParameterCount() != 0) {
                continue;
            }
            if (method.isAnnotationPresent(Resetter.class)) {
                return method;
            }
            if ("reset".equals(method.getName())) {
                named = method;
            }
        }
        return named;
    }

    /** The top-level classes in this package that this SDK can load. */
    @NonNull
    static List<Class<?>> classesInThisPackageForTesting() {
        List<Class<?>> classes = new ArrayList<>();
        for (String name : classesInThisPackage()) {
            try {
                classes.add(Class.forName(name, false, TestShadows.class.getClassLoader()));
            } catch (ClassNotFoundException | LinkageError unavailable) {
                // As in findResets: a shadow this SDK can't load has nothing to reset on it.
            }
        }
        return classes;
    }

    /** The names of the top-level classes in this package, from where they were compiled to. */
    @NonNull
    private static List<String> classesInThisPackage() {
        String packageName = TestShadows.class.getPackage().getName();
        String path = packageName.replace('.', '/');
        Set<String> names = new LinkedHashSet<>();
        try {
            Enumeration<URL> roots = TestShadows.class.getClassLoader().getResources(path);
            while (roots.hasMoreElements()) {
                URL root = roots.nextElement();
                if ("file".equals(root.getProtocol())) {
                    File[] files = new File(URLDecoder.decode(root.getPath(), "UTF-8"))
                            .listFiles();
                    if (files == null) continue;
                    for (File file : files) {
                        addTopLevelClass(names, packageName, file.getName());
                    }
                } else if ("jar".equals(root.getProtocol())) {
                    try (JarFile jar = ((JarURLConnection) root.openConnection()).getJarFile()) {
                        Enumeration<JarEntry> entries = jar.entries();
                        while (entries.hasMoreElements()) {
                            String entry = entries.nextElement().getName();
                            if (entry.startsWith(path + "/")
                                    && entry.indexOf('/', path.length() + 1) < 0) {
                                addTopLevelClass(names, packageName,
                                        entry.substring(path.length() + 1));
                            }
                        }
                    }
                }
            }
        } catch (IOException e) {
            throw new IllegalStateException("Failed to list " + packageName, e);
        }
        return new ArrayList<>(names);
    }

    /** Adds a class file's class name, unless it is a test or a nested or anonymous class. */
    private static void addTopLevelClass(@NonNull Set<String> names, @NonNull String packageName,
            @NonNull String fileName) {
        if (fileName.endsWith(".class") && fileName.indexOf('$') < 0
                && !fileName.endsWith("Test.class")) {
            names.add(packageName + "." + fileName.substring(0, fileName.length() - 6));
        }
    }
}
