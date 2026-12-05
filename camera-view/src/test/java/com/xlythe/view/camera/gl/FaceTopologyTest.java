package com.xlythe.view.camera.gl;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertThrows;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.util.zip.CRC32;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

/**
 * The face mesh comes out of the model bundle the app supplies: its triangles and texture
 * coordinates, read from the protobuf MediaPipe stores beside the models, in either of the
 * layouts protobuf allows, and refused when it is not the mesh a mask can be drawn on.
 */
public class FaceTopologyTest {
    private static final float TOLERANCE = 1e-6f;

    @Test
    public void theMeshIsReadFromTheBundleAsMediaPipeWritesIt() throws IOException {
        FaceTopology topology = read(FaceMeshFixtures.metadata());

        assertMesh(topology);
    }

    @Test
    public void packedArraysAreReadTheSame() throws IOException {
        FaceTopology topology = read(FaceMeshFixtures.metadata(true, 0, false));

        assertMesh(topology);
    }

    @Test
    public void aBundleStoredAfterTwoLeadingBytesIsRead() throws IOException {
        // Google's own face_landmarker.task starts with two zero bytes before its first entry,
        // and keeps every entry stored rather than deflated.
        byte[] metadata = FaceMeshFixtures.metadata();
        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        try (ZipOutputStream zip = new ZipOutputStream(bytes)) {
            zip.setMethod(ZipOutputStream.STORED);
            putStored(zip, "face_detector.tflite", new byte[] {1, 2, 3});
            putStored(zip, FaceTopology.GEOMETRY_ENTRY, metadata);
        }
        byte[] zip = bytes.toByteArray();
        byte[] bundle = new byte[zip.length + 2];
        System.arraycopy(zip, 0, bundle, 2, zip.length);

        assertMesh(FaceTopology.read(bundle));
        assertMesh(FaceTopology.read(new ByteArrayInputStream(bundle)));
    }

    @Test
    public void aBundleWithoutTheMeshIsRefused() throws IOException {
        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        try (ZipOutputStream zip = new ZipOutputStream(bytes)) {
            zip.putNextEntry(new ZipEntry("hand_landmarker.tflite"));
            zip.write(new byte[] {1, 2, 3});
            zip.closeEntry();
        }

        assertThrows(IOException.class,
                () -> FaceTopology.read(new ByteArrayInputStream(bytes.toByteArray())));
    }

    @Test
    public void aFileThatIsNotABundleIsRefused() {
        assertThrows(IOException.class, () -> FaceTopology.read(
                new ByteArrayInputStream("not a zip".getBytes())));
    }

    @Test
    public void aMeshOfAnythingButTrianglesIsRefused() {
        assertThrows(IOException.class,
                () -> FaceTopology.parse(FaceMeshFixtures.metadata(false, 1, false)));
    }

    @Test
    public void aMeshCutShortIsRefused() {
        byte[] metadata = FaceMeshFixtures.metadata();
        byte[] truncated = new byte[metadata.length / 2];
        System.arraycopy(metadata, 0, truncated, 0, truncated.length);

        assertThrows(IOException.class, () -> FaceTopology.parse(truncated));
    }

    @Test
    public void aTriangleNamingAVertexThatIsNotThereIsRefused() {
        assertThrows(IllegalArgumentException.class,
                () -> new FaceTopology(new short[] {0, 1, 4}, new float[] {0, 0, 1, 0, 1, 1}));
    }

    @Test
    public void bothWindingsFaceTheCameraWhenTheFaceLooksAtIt() {
        FaceTopology topology = FaceMeshFixtures.topology();
        float[] face = FaceMeshFixtures.face(1f);

        assertTrue("the clockwise triangle", facesCamera(topology, 0, face));
        assertTrue("the anticlockwise triangle", facesCamera(topology, 1, face));
    }

    @Test
    public void bothWindingsFaceAwayWhenTheFaceIsSeenFromBehind() {
        FaceTopology topology = FaceMeshFixtures.topology();
        float[] face = FaceMeshFixtures.faceFromBehind();

        assertFalse(facesCamera(topology, 0, face));
        assertFalse(facesCamera(topology, 1, face));
    }

    private static boolean facesCamera(FaceTopology topology, int triangle, float[] face) {
        int a = topology.getVertex(triangle, 0) * 3;
        int b = topology.getVertex(triangle, 1) * 3;
        int c = topology.getVertex(triangle, 2) * 3;
        return topology.facesCamera(triangle, face[a], face[a + 1], face[b], face[b + 1],
                face[c], face[c + 1]);
    }

    private static void putStored(ZipOutputStream zip, String name, byte[] data)
            throws IOException {
        ZipEntry entry = new ZipEntry(name);
        CRC32 crc = new CRC32();
        crc.update(data);
        entry.setMethod(ZipEntry.STORED);
        entry.setSize(data.length);
        entry.setCompressedSize(data.length);
        entry.setCrc(crc.getValue());
        zip.putNextEntry(entry);
        zip.write(data);
        zip.closeEntry();
    }

    private static FaceTopology read(byte[] metadata) throws IOException {
        return FaceTopology.read(new ByteArrayInputStream(FaceMeshFixtures.bundle(metadata)));
    }

    private static void assertMesh(FaceTopology topology) {
        assertEquals(4, topology.getVertexCount());
        assertEquals(2, topology.getTriangleCount());
        for (int i = 0; i < FaceMeshFixtures.TRIANGLES.length; i++) {
            assertEquals("index " + i, FaceMeshFixtures.TRIANGLES[i],
                    topology.getVertex(i / 3, i % 3));
        }
        for (int v = 0; v < 4; v++) {
            assertEquals("u of " + v, FaceMeshFixtures.VERTICES[v * 5 + 3], topology.getU(v),
                    TOLERANCE);
            assertEquals("v of " + v, FaceMeshFixtures.VERTICES[v * 5 + 4], topology.getV(v),
                    TOLERANCE);
        }
    }
}
