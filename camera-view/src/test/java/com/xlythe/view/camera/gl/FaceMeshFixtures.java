package com.xlythe.view.camera.gl;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.Collections;
import java.util.List;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

/**
 * A face landmarker bundle small enough to reason about: a square of four vertices, split into
 * two triangles, written in the protobuf layout MediaPipe's own model carries.
 *
 * <p>The texture coordinates put vertex 0 at the top left, 1 at the top right, 2 at the bottom
 * right and 3 at the bottom left. The first triangle is listed clockwise and the second
 * anticlockwise, as the real mesh mixes them, so both windings are exercised.</p>
 */
public final class FaceMeshFixtures {
    /** Each vertex's x, y, z, u and v, as the canonical mesh stores them. */
    public static final float[] VERTICES = {
            -1f, 1f, 0f, 0.25f, 0.25f,
            1f, 1f, 0f, 0.75f, 0.25f,
            1f, -1f, 0f, 0.75f, 0.75f,
            -1f, -1f, 0f, 0.25f, 0.75f,
    };
    /** The two triangles: clockwise, then anticlockwise, on the texture. */
    public static final int[] TRIANGLES = {0, 1, 2, 0, 3, 2};

    private FaceMeshFixtures() {}

    /** The pipeline metadata, as MediaPipe writes it: every value unpacked. */
    public static byte[] metadata() {
        return metadata(false, 0, true);
    }

    /**
     * The pipeline metadata.
     *
     * @param packed whether the arrays are packed, which protobuf readers must also accept
     * @param primitiveType 0 for triangles, as the real mesh is
     * @param withProcrustes whether to follow the mesh with the fields a reader must skip
     */
    public static byte[] metadata(boolean packed, int primitiveType, boolean withProcrustes) {
        ByteArrayOutputStream mesh = new ByteArrayOutputStream();
        mesh.write(0x08);
        mesh.write(0);
        mesh.write(0x10);
        mesh.write(primitiveType);
        if (packed) {
            ByteArrayOutputStream floats = new ByteArrayOutputStream();
            for (float value : VERTICES) {
                writeFloat(floats, value);
            }
            mesh.write(0x1A);
            writeVarint(mesh, floats.size());
            mesh.write(floats.toByteArray(), 0, floats.size());
            ByteArrayOutputStream indices = new ByteArrayOutputStream();
            for (int index : TRIANGLES) {
                writeVarint(indices, index);
            }
            mesh.write(0x22);
            writeVarint(mesh, indices.size());
            mesh.write(indices.toByteArray(), 0, indices.size());
        } else {
            for (float value : VERTICES) {
                mesh.write(0x1D);
                writeFloat(mesh, value);
            }
            for (int index : TRIANGLES) {
                mesh.write(0x20);
                writeVarint(mesh, index);
            }
        }
        ByteArrayOutputStream metadata = new ByteArrayOutputStream();
        metadata.write(0x0A);
        writeVarint(metadata, mesh.size());
        metadata.write(mesh.toByteArray(), 0, mesh.size());
        if (withProcrustes) {
            // A landmark index and its weight, as the real file follows the mesh with.
            byte[] basis = {0x08, 0x04, 0x15, 0, 0, (byte) 0x80, 0x3F};
            metadata.write(0x12);
            writeVarint(metadata, basis.length);
            metadata.write(basis, 0, basis.length);
            // The input source, a varint.
            metadata.write(0x18);
            metadata.write(1);
        }
        return metadata.toByteArray();
    }

    /** A model bundle holding the metadata among the models, as a {@code .task} file does. */
    public static byte[] bundle(byte[] metadata) {
        try {
            ByteArrayOutputStream bytes = new ByteArrayOutputStream();
            try (ZipOutputStream zip = new ZipOutputStream(bytes)) {
                zip.putNextEntry(new ZipEntry("face_detector.tflite"));
                zip.write(new byte[] {1, 2, 3});
                zip.closeEntry();
                zip.putNextEntry(new ZipEntry(FaceTopology.GEOMETRY_ENTRY));
                zip.write(metadata);
                zip.closeEntry();
                zip.putNextEntry(new ZipEntry("face_blendshapes.tflite"));
                zip.write(new byte[] {4, 5, 6});
                zip.closeEntry();
            }
            return bytes.toByteArray();
        } catch (IOException e) {
            throw new AssertionError(e);
        }
    }

    /** The square's topology, read the way a real bundle is. */
    public static FaceTopology topology() {
        try {
            return FaceTopology.read(new ByteArrayInputStream(bundle(metadata())));
        } catch (IOException e) {
            throw new AssertionError(e);
        }
    }

    /**
     * A face looking straight at the camera: each landmark where its texture point is, scaled
     * about the frame's centre, at the given depths.
     */
    public static float[] face(float scale, float... depths) {
        float[] face = new float[4 * TrackedFaces.FLOATS_PER_LANDMARK];
        for (int v = 0; v < 4; v++) {
            face[v * 3] = 0.5f + (VERTICES[v * 5 + 3] - 0.5f) * scale;
            face[v * 3 + 1] = 0.5f + (VERTICES[v * 5 + 4] - 0.5f) * scale;
            face[v * 3 + 2] = depths.length > v ? depths[v] : 0f;
        }
        return face;
    }

    /** The same face seen from behind: its left and right swapped, so every triangle turns. */
    public static float[] faceFromBehind() {
        float[] face = face(1f);
        for (int v = 0; v < 4; v++) {
            face[v * 3] = 1f - face[v * 3];
        }
        return face;
    }

    /** One face in a frame of the given shape. */
    public static TrackedFaces tracked(float[] face, int width, int height, boolean mirrored,
            long timestampNanos) {
        return new TrackedFaces(topology(), Collections.singletonList(face), width, height,
                mirrored, timestampNanos);
    }

    /** No faces in a frame. */
    public static TrackedFaces none(long timestampNanos) {
        List<float[]> faces = Collections.emptyList();
        return new TrackedFaces(topology(), faces, 640, 480, false, timestampNanos);
    }

    private static void writeFloat(ByteArrayOutputStream out, float value) {
        byte[] bytes = ByteBuffer.allocate(4).order(ByteOrder.LITTLE_ENDIAN).putFloat(value)
                .array();
        out.write(bytes, 0, 4);
    }

    private static void writeVarint(ByteArrayOutputStream out, int value) {
        while ((value & ~0x7F) != 0) {
            out.write((value & 0x7F) | 0x80);
            value >>>= 7;
        }
        out.write(value);
    }
}
