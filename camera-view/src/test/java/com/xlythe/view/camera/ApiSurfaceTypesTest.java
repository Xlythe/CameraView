package com.xlythe.view.camera;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

import java.io.File;
import java.io.IOException;
import java.lang.reflect.Constructor;
import java.lang.reflect.Field;
import java.lang.reflect.GenericArrayType;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.lang.reflect.ParameterizedType;
import java.lang.reflect.Type;
import java.lang.reflect.TypeVariable;
import java.lang.reflect.WildcardType;
import java.net.JarURLConnection;
import java.net.URISyntaxException;
import java.net.URL;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.Enumeration;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.TreeSet;
import java.util.jar.JarEntry;
import java.util.jar.JarFile;

/**
 * Every public signature in the library names only types an app already has: the platform,
 * androidx, kotlinx.coroutines and the library's own.
 *
 * <p>A type from CameraX's internals, ML Kit, Guava or media3's dependencies in a public
 * signature is a dependency the app has to add and a version it has to match, and for the
 * optional ones a class the app may not have at all. So this reads every compiled class of the
 * library, not only what can be reached from CameraView, since a public class that nothing
 * public mentions is still API. Each public or protected method, constructor and field of a
 * public class is checked, with its generic arguments, bounds and thrown types, and so is what
 * the class extends and implements.</p>
 */
public class ApiSurfaceTypesTest {
    /** What an Android app already compiles against, and so may appear in a signature. */
    private static final List<String> ALLOWED = Arrays.asList(
            // The platform: android.jar holds these as well as android.*.
            "android.", "dalvik.", "java.", "javax.", "org.json.", "org.w3c.dom.",
            "org.xml.sax.", "org.xmlpull.v1.",
            // What every Kotlin and Compose app has.
            "androidx.", "kotlin.", "kotlinx.coroutines.",
            // The library itself.
            "com.xlythe.");

    @Test
    public void everyPublicSignatureNamesOnlyAllowedTypes() throws Exception {
        Set<String> names = mainClassNames();
        Set<String> leaks = new TreeSet<>();
        int classes = 0;
        for (String name : names) {
            Class<?> type = Class.forName(name, false, getClass().getClassLoader());
            if (isApi(type)) {
                classes++;
                leaks.addAll(leaksIn(type));
            }
        }
        assertTrue("found only " + classes + " public classes, so this read the wrong place",
                classes > 50);
        assertTrue("didn't read the Compose API",
                names.contains("com.xlythe.compose.camera.CameraKt") || !hasCompose());
        assertEquals("public signatures name types an app would have to add a dependency for",
                Collections.emptySet(), leaks);
    }

    /** The check itself: it has to see a leak to be worth passing. */
    @Test
    public void aLeakIsSeenWhereverItIsInASignature() {
        Set<String> leaks = leaksIn(Leaky.class);

        assertEquals(new TreeSet<>(Arrays.asList(
                "ApiSurfaceTypesTest$Leaky extends org.junit.rules.ExternalResource",
                "ApiSurfaceTypesTest$Leaky field rule: org.junit.rules.TemporaryFolder",
                "ApiSurfaceTypesTest$Leaky constructor: org.junit.rules.TestName",
                "ApiSurfaceTypesTest$Leaky returned(): org.junit.runner.Description",
                "ApiSurfaceTypesTest$Leaky inList(): org.junit.runner.Result",
                "ApiSurfaceTypesTest$Leaky bounded(): org.junit.runner.Runner",
                "ApiSurfaceTypesTest$Leaky array(): org.junit.runner.Request",
                "ApiSurfaceTypesTest$Leaky thrown(): org.junit.AssumptionViolatedException",
                "ApiSurfaceTypesTest$Leaky inProtected(): org.junit.runner.notification.Failure")),
                strip(leaks));
    }

    /** And it lets the allowed types, and what isn't API, through. */
    @Test
    public void allowedTypesAndPrivateMembersPass() {
        assertTrue(leaksIn(Clean.class).isEmpty());
        assertTrue(isApi(Clean.class));
        assertTrue(!isApi(Hidden.class));
    }

    /** Names a JUnit type, which stands in for a foreign one, everywhere a signature can. */
    public static class Leaky extends org.junit.rules.ExternalResource {
        public org.junit.rules.TemporaryFolder rule;
        private org.junit.runner.Computer hidden;

        public Leaky(org.junit.rules.TestName name) {}

        public org.junit.runner.Description returned() {
            return null;
        }

        public List<? extends org.junit.runner.Result> inList() {
            return null;
        }

        public <T extends org.junit.runner.Runner> T bounded() {
            return null;
        }

        public org.junit.runner.Request[] array() {
            return null;
        }

        public void thrown() throws org.junit.AssumptionViolatedException {}

        protected void inProtected(org.junit.runner.notification.Failure failure) {}

        private void privately(org.junit.runner.JUnitCore core) {}

        void packagePrivately(org.junit.runner.JUnitCore core) {}
    }

    /** Only allowed types in public view. */
    public static class Clean implements Runnable {
        public android.net.Uri uri;
        public kotlin.jvm.functions.Function0<android.net.Uri> lambda;

        public List<java.io.File> files(org.json.JSONObject json) {
            return null;
        }

        @Override
        public void run() {}

        private org.junit.runner.JUnitCore hidden() {
            return null;
        }
    }

    /** Not public, so not API whatever it names. */
    static class Hidden {
        public org.junit.runner.JUnitCore core;
    }

    /** The leaks, without the package of this test, which the expectations leave out. */
    private static Set<String> strip(Set<String> leaks) {
        Set<String> stripped = new TreeSet<>();
        for (String leak : leaks) {
            stripped.add(leak.replace(ApiSurfaceTypesTest.class.getPackage().getName() + ".", ""));
        }
        return stripped;
    }

    /**
     * Whether a class is API: public, and if nested, inside public classes all the way out.
     * Kotlin's synthetic classes, such as a lambda's, aren't.
     */
    private static boolean isApi(Class<?> type) {
        for (Class<?> at = type; at != null; at = at.getEnclosingClass()) {
            if (!Modifier.isPublic(at.getModifiers()) || at.isSynthetic()
                    || at.isAnonymousClass() || at.isLocalClass()) {
                return false;
            }
        }
        return true;
    }

    /** Every foreign type a public class names in what an app can see of it. */
    private static Set<String> leaksIn(Class<?> type) {
        Set<String> leaks = new TreeSet<>();
        String owner = type.getName();
        if (type.getGenericSuperclass() != null) {
            for (String name : foreign(type.getGenericSuperclass())) {
                leaks.add(owner + " extends " + name);
            }
        }
        for (Type implemented : type.getGenericInterfaces()) {
            for (String name : foreign(implemented)) {
                leaks.add(owner + " implements " + name);
            }
        }
        for (Field field : type.getDeclaredFields()) {
            if (visible(field.getModifiers()) && !field.isSynthetic()) {
                for (String name : foreign(field.getGenericType())) {
                    leaks.add(owner + " field " + field.getName() + ": " + name);
                }
            }
        }
        for (Constructor<?> constructor : type.getDeclaredConstructors()) {
            if (visible(constructor.getModifiers()) && !constructor.isSynthetic()) {
                List<Type> types = new ArrayList<>(Arrays.asList(
                        constructor.getGenericParameterTypes()));
                types.addAll(Arrays.asList(constructor.getGenericExceptionTypes()));
                for (Type named : types) {
                    for (String name : foreign(named)) {
                        leaks.add(owner + " constructor: " + name);
                    }
                }
            }
        }
        for (Method method : type.getDeclaredMethods()) {
            // Kotlin compiles internal members to public ones whose names carry a '$'.
            if (!visible(method.getModifiers()) || method.isSynthetic() || method.isBridge()
                    || method.getName().contains("$")) {
                continue;
            }
            List<Type> types = new ArrayList<>();
            types.add(method.getGenericReturnType());
            types.addAll(Arrays.asList(method.getGenericParameterTypes()));
            types.addAll(Arrays.asList(method.getGenericExceptionTypes()));
            types.addAll(Arrays.asList(method.getTypeParameters()));
            for (Type named : types) {
                for (String name : foreign(named)) {
                    leaks.add(owner + " " + method.getName() + "(): " + name);
                }
            }
        }
        return leaks;
    }

    private static boolean visible(int modifiers) {
        return Modifier.isPublic(modifiers) || Modifier.isProtected(modifiers);
    }

    /** The foreign classes a type names, through its arguments, bounds and components. */
    private static Set<String> foreign(Type type) {
        Set<String> found = new TreeSet<>();
        collect(type, found, new HashSet<>());
        return found;
    }

    private static void collect(Type type, Set<String> found, Set<Type> seen) {
        if (type == null || !seen.add(type)) {
            return;
        }
        if (type instanceof Class) {
            Class<?> type1 = (Class<?>) type;
            while (type1.isArray()) {
                type1 = type1.getComponentType();
            }
            if (!type1.isPrimitive() && !isAllowed(type1.getName())) {
                found.add(type1.getName());
            }
        } else if (type instanceof ParameterizedType) {
            ParameterizedType parameterized = (ParameterizedType) type;
            collect(parameterized.getRawType(), found, seen);
            collect(parameterized.getOwnerType(), found, seen);
            for (Type argument : parameterized.getActualTypeArguments()) {
                collect(argument, found, seen);
            }
        } else if (type instanceof WildcardType) {
            for (Type bound : ((WildcardType) type).getUpperBounds()) {
                collect(bound, found, seen);
            }
            for (Type bound : ((WildcardType) type).getLowerBounds()) {
                collect(bound, found, seen);
            }
        } else if (type instanceof GenericArrayType) {
            collect(((GenericArrayType) type).getGenericComponentType(), found, seen);
        } else if (type instanceof TypeVariable) {
            for (Type bound : ((TypeVariable<?>) type).getBounds()) {
                collect(bound, found, seen);
            }
        }
    }

    private static boolean isAllowed(String name) {
        for (String prefix : ALLOWED) {
            if (name.startsWith(prefix)) {
                return true;
            }
        }
        return false;
    }

    /** Whether this build has the Compose API, which the core build leaves out. */
    private static boolean hasCompose() {
        return ApiSurfaceTypesTest.class.getClassLoader()
                .getResource("com/xlythe/compose/camera/CameraKt.class") != null;
    }

    /**
     * The name of every class the library compiled, Java and Kotlin. Found from where a class
     * known to be in each was loaded from, which is a folder of classes or a jar depending on the
     * Android Gradle plugin's version, rather than from a build path it keeps moving.
     */
    private static Set<String> mainClassNames() throws IOException, URISyntaxException {
        Set<String> names = new TreeSet<>();
        for (String known : new String[] {
                "com/xlythe/view/camera/CameraView.class",
                "com/xlythe/compose/camera/CameraKt.class"}) {
            URL url = ApiSurfaceTypesTest.class.getClassLoader().getResource(known);
            if (url == null) {
                continue;
            }
            if ("jar".equals(url.getProtocol())) {
                JarURLConnection connection = (JarURLConnection) url.openConnection();
                connection.setUseCaches(false);
                try (JarFile jar = connection.getJarFile()) {
                    Enumeration<JarEntry> entries = jar.entries();
                    while (entries.hasMoreElements()) {
                        addClass(entries.nextElement().getName(), names);
                    }
                }
            } else if ("file".equals(url.getProtocol())) {
                File root = new File(url.toURI());
                for (int depth = known.split("/").length; depth > 0; depth--) {
                    root = root.getParentFile();
                }
                collectNames(root, root, names);
            }
        }
        assertTrue("can't find the library's classes", !names.isEmpty());
        return names;
    }

    private static void collectNames(File root, File at, Set<String> names) {
        File[] children = at.listFiles();
        if (children == null) {
            return;
        }
        for (File child : children) {
            if (child.isDirectory()) {
                collectNames(root, child, names);
            } else {
                addClass(root.toURI().relativize(child.toURI()).getPath(), names);
            }
        }
    }

    /** Adds a class by its path in a folder or jar, unless it is the build's rather than ours. */
    private static void addClass(String path, Set<String> names) {
        if (!path.endsWith(".class")) {
            return;
        }
        String name = path.substring(0, path.length() - ".class".length()).replace('/', '.');
        // Generated classes, such as R and BuildConfig, are the build's, not the API's.
        if (name.startsWith("com.xlythe.") && !name.endsWith(".R") && !name.contains(".R$")
                && !name.endsWith(".BuildConfig")) {
            names.add(name);
        }
    }
}
