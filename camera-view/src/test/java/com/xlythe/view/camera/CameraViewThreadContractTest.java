package com.xlythe.view.camera;

import static org.junit.Assert.assertTrue;

import androidx.annotation.MainThread;

import org.junit.Test;
import org.objectweb.asm.AnnotationVisitor;
import org.objectweb.asm.ClassReader;
import org.objectweb.asm.ClassVisitor;
import org.objectweb.asm.MethodVisitor;
import org.objectweb.asm.Opcodes;
import org.objectweb.asm.Type;

import java.io.IOException;
import java.io.InputStream;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

/**
 * Holds every method CameraView adds to View to one threading contract, so that a method added
 * later cannot leave it out. View's own methods, which CameraView overrides, keep View's.
 *
 * <p>The annotation is read from the class file, because {@code @MainThread} is kept there but
 * not at runtime, where reflection would look.</p>
 */
public class CameraViewThreadContractTest {
    /** How a class file names {@code @MainThread}. */
    private static final String MAIN_THREAD = Type.getDescriptor(MainThread.class);

    @Test
    public void everyPublicAndProtectedMethodIsMainThread() throws IOException {
        Annotations annotations = readAnnotations();
        List<String> checked = new ArrayList<>();
        List<String> unannotated = new ArrayList<>();
        for (Method method : CameraView.class.getDeclaredMethods()) {
            int modifiers = method.getModifiers();
            if (method.isSynthetic() || method.isBridge()
                    || !(Modifier.isPublic(modifiers) || Modifier.isProtected(modifiers))
                    || overridesTheFramework(method)) {
                continue;
            }
            String name = method.getName() + Type.getMethodDescriptor(method);
            checked.add(name);
            if (!annotations.onClass && !annotations.methods.contains(name)) {
                unannotated.add(name);
            }
        }
        assertTrue("found nothing to check", checked.contains("open()V"));
        assertTrue("not @MainThread: " + unannotated, unannotated.isEmpty());
    }

    /** Whether a method overrides one a superclass makes visible to CameraView. */
    private static boolean overridesTheFramework(Method method) {
        for (Class<?> type = CameraView.class.getSuperclass(); type != null;
                type = type.getSuperclass()) {
            try {
                int modifiers = type.getDeclaredMethod(
                        method.getName(), method.getParameterTypes()).getModifiers();
                if (Modifier.isPublic(modifiers) || Modifier.isProtected(modifiers)) {
                    return true;
                }
            } catch (NoSuchMethodException notHere) {
                // Declared further up, or nowhere above CameraView.
            }
        }
        return false;
    }

    /** Reads which of CameraView's declarations carry {@code @MainThread}. */
    private static Annotations readAnnotations() throws IOException {
        Annotations annotations = new Annotations();
        try (InputStream in = CameraView.class.getResourceAsStream("CameraView.class")) {
            new ClassReader(in).accept(new ClassVisitor(Opcodes.ASM9) {
                @Override
                public AnnotationVisitor visitAnnotation(String descriptor, boolean visible) {
                    if (MAIN_THREAD.equals(descriptor)) {
                        annotations.onClass = true;
                    }
                    return null;
                }

                @Override
                public MethodVisitor visitMethod(int access, String name, String descriptor,
                        String signature, String[] exceptions) {
                    return new MethodVisitor(Opcodes.ASM9) {
                        @Override
                        public AnnotationVisitor visitAnnotation(
                                String annotation, boolean visible) {
                            if (MAIN_THREAD.equals(annotation)) {
                                annotations.methods.add(name + descriptor);
                            }
                            return null;
                        }
                    };
                }
            }, ClassReader.SKIP_CODE | ClassReader.SKIP_DEBUG | ClassReader.SKIP_FRAMES);
        }
        return annotations;
    }

    /** Which of CameraView's declarations carry {@code @MainThread}. */
    private static final class Annotations {
        /** Whether the class does, which covers each of its methods. */
        boolean onClass;

        /** The methods that do, each as its name followed by its descriptor. */
        final Set<String> methods = new HashSet<>();
    }
}
