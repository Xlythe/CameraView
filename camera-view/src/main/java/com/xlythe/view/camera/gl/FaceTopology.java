package com.xlythe.view.camera.gl;

import androidx.annotation.NonNull;
import androidx.annotation.RestrictTo;
import androidx.annotation.VisibleForTesting;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.Charset;
import java.util.zip.DataFormatException;
import java.util.zip.Inflater;

/**
 * How a face's landmarks join up into a surface, and where each lands on a mask's texture: the
 * triangles of the canonical face mesh and its texture coordinates.
 *
 * <p>Read from the face landmarker's own model bundle rather than kept in this library, so the
 * mesh is always the one the model's landmarks were numbered for, and a mask is painted over the
 * same texture layout every MediaPipe face effect uses: the front of a face unwrapped flat, the
 * forehead at the top and the subject's right eye on the left, as a camera facing them sees it.
 * </p>
 *
 * @hide
 */
@RestrictTo(RestrictTo.Scope.LIBRARY)
public final class FaceTopology {
    /** The bundle entry that holds the canonical mesh, beside the models that use it. */
    @VisibleForTesting
    static final String GEOMETRY_ENTRY = "geometry_pipeline_metadata_landmarks.binarypb";

    /** The floats each vertex of the canonical mesh has: x, y and z, then u and v. */
    private static final int FLOATS_PER_VERTEX = 5;
    /** The vertices in a triangle. */
    private static final int TRIANGLE = 3;
    /** The largest bundle entry read, well above the 19 KB the canonical mesh takes. */
    private static final int MAX_ENTRY_BYTES = 1 << 20;

    /** The zip record that ends the file and says where its directory is. */
    private static final int END_SIGNATURE = 0x06054b50;
    /** A zip directory entry. */
    private static final int CENTRAL_SIGNATURE = 0x02014b50;
    /** A zip entry's own header, before its bytes. */
    private static final int LOCAL_SIGNATURE = 0x04034b50;
    /** The end record's size, without its comment. */
    private static final int END_RECORD_SIZE = 22;
    /** The longest comment an end record can have, which bounds the search for it. */
    private static final int MAX_COMMENT = 0xFFFF;
    /** A directory entry's size, without its name, extra field and comment. */
    private static final int CENTRAL_HEADER_SIZE = 46;
    /** An entry header's size, without its name and extra field. */
    private static final int LOCAL_HEADER_SIZE = 30;
    /** An entry kept as it is. */
    private static final int METHOD_STORED = 0;
    /** An entry deflated. */
    private static final int METHOD_DEFLATED = 8;

    /** The pipeline metadata's field that holds the canonical mesh. */
    private static final int FIELD_CANONICAL_MESH = 1;
    /** The mesh's field that says what each vertex holds; 0 is a position and a texture point. */
    private static final int FIELD_VERTEX_TYPE = 1;
    /** The mesh's field that says how vertices join; 0 is a list of triangles. */
    private static final int FIELD_PRIMITIVE_TYPE = 2;
    /** The mesh's field of vertex floats. */
    private static final int FIELD_VERTEX_BUFFER = 3;
    /** The mesh's field of vertex indices. */
    private static final int FIELD_INDEX_BUFFER = 4;

    /** A protobuf varint. */
    private static final int WIRE_VARINT = 0;
    /** A protobuf 64-bit value. */
    private static final int WIRE_FIXED64 = 1;
    /** A protobuf length-delimited value: a message, bytes or a packed array. */
    private static final int WIRE_LENGTH = 2;
    /** A protobuf 32-bit value, which is how an unpacked float arrives. */
    private static final int WIRE_FIXED32 = 5;

    /** The vertices of the mesh, which are the first landmarks of each face. */
    private final int mVertexCount;
    /** Each triangle's three vertex indices. */
    private final short[] mTriangles;
    /** Each vertex's u and v, from 0 to 1, v growing downwards as an image's rows do. */
    private final float[] mTextureCoordinates;
    /**
     * Each vertex's x, y and z on the canonical face, in centimetres, y up and z out of the
     * face, which a {@link FaceProp} hides behind; empty for a mesh made without them.
     */
    private final float[] mPositions;
    /**
     * Which way round each triangle goes when the face looks straight at the camera: 1 when
     * clockwise on the texture, which reads top row first, and -1 when anticlockwise. A triangle
     * that turns the other way in a frame is facing away.
     */
    private final byte[] mFrontWinding;

    @VisibleForTesting
    FaceTopology(@NonNull short[] triangles, @NonNull float[] textureCoordinates) {
        this(triangles, textureCoordinates, new float[0]);
    }

    /**
     * @param positions each vertex's x, y and z on the canonical face, or empty for none
     */
    @VisibleForTesting
    FaceTopology(@NonNull short[] triangles, @NonNull float[] textureCoordinates,
            @NonNull float[] positions) {
        boolean positioned = positions.length == 0
                || positions.length == textureCoordinates.length / 2 * 3;
        if (triangles.length % TRIANGLE != 0 || textureCoordinates.length % 2 != 0
                || !positioned) {
            throw new IllegalArgumentException("Not a triangle mesh");
        }
        mPositions = positions;
        mVertexCount = textureCoordinates.length / 2;
        for (short index : triangles) {
            if (index < 0 || index >= mVertexCount) {
                throw new IllegalArgumentException("Triangle vertex " + index + " is not one of "
                        + mVertexCount);
            }
        }
        mTriangles = triangles;
        mTextureCoordinates = textureCoordinates;
        mFrontWinding = new byte[triangles.length / TRIANGLE];
        for (int t = 0; t < mFrontWinding.length; t++) {
            float area = signedArea(textureCoordinates, triangles, t);
            mFrontWinding[t] = (byte) (area >= 0 ? 1 : -1);
        }
    }

    /**
     * Reads the canonical mesh from a face landmarker's model bundle.
     *
     * @param bundle the {@code .task} file, which is a zip
     * @throws IOException if it is not a bundle, or has no canonical mesh this can read
     */
    @NonNull
    public static FaceTopology read(@NonNull InputStream bundle) throws IOException {
        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        byte[] buffer = new byte[64 * 1024];
        int read;
        while ((read = bundle.read(buffer)) != -1) {
            bytes.write(buffer, 0, read);
        }
        return read(bytes.toByteArray());
    }

    /**
     * Reads the canonical mesh from a face landmarker's model bundle, already in memory.
     *
     * <p>The bundle is found through the zip's central directory, from its end, because Google's
     * own bundle starts with two bytes before its first entry: a reader that walks the entries
     * from the front, as {@link java.util.zip.ZipInputStream} does, finds none.</p>
     *
     * @throws IOException if it is not a bundle, or has no canonical mesh this can read
     */
    @NonNull
    public static FaceTopology read(@NonNull byte[] bundle) throws IOException {
        return parse(zipEntry(bundle, GEOMETRY_ENTRY));
    }

    /** The vertices of the mesh. A face's landmarks start with these, in this order. */
    public int getVertexCount() {
        return mVertexCount;
    }

    /** How many triangles the mesh has. */
    public int getTriangleCount() {
        return mTriangles.length / TRIANGLE;
    }

    /** The index of a triangle's vertex: {@code corner} is 0, 1 or 2. */
    public int getVertex(int triangle, int corner) {
        return mTriangles[triangle * TRIANGLE + corner];
    }

    /** A vertex's u, from 0 at the texture's left to 1 at its right. */
    public float getU(int vertex) {
        return mTextureCoordinates[vertex * 2];
    }

    /** A vertex's v, from 0 at the texture's top to 1 at its bottom. */
    public float getV(int vertex) {
        return mTextureCoordinates[vertex * 2 + 1];
    }

    /** Whether the mesh has its vertices' places on the canonical face. */
    public boolean hasPositions() {
        return mPositions.length != 0;
    }

    /**
     * Each vertex's x, y and z on the canonical face, in centimetres, as {@link FaceProp}'s
     * space has them; empty when {@link #hasPositions} is false. Read it; do not write to it.
     */
    @NonNull
    public float[] getPositions() {
        return mPositions;
    }

    /**
     * Whether a triangle whose corners lie at these points, in a frame read top row first and
     * unmirrored, faces the camera. A face turned away from the camera shows the back of the
     * triangles on its far side, and those wind the other way round from how they lie on the
     * texture.
     */
    public boolean facesCamera(int triangle, float x0, float y0, float x1, float y1, float x2,
            float y2) {
        float area = (x1 - x0) * (y2 - y0) - (x2 - x0) * (y1 - y0);
        return area * mFrontWinding[triangle] > 0;
    }

    /** Parses the pipeline metadata message for its canonical mesh. */
    @VisibleForTesting
    @NonNull
    static FaceTopology parse(@NonNull byte[] metadata) throws IOException {
        ProtoReader reader = new ProtoReader(metadata, 0, metadata.length);
        while (reader.hasMore()) {
            int key = reader.readVarint32();
            if (key >>> 3 == FIELD_CANONICAL_MESH && (key & 7) == WIRE_LENGTH) {
                int length = reader.readVarint32();
                return parseMesh(reader.sub(length));
            }
            reader.skip(key & 7);
        }
        throw new IOException("The face model's metadata has no canonical mesh");
    }

    /** Parses a Mesh3d message of positions with texture points, joined as triangles. */
    @NonNull
    private static FaceTopology parseMesh(@NonNull ProtoReader reader) throws IOException {
        FloatList vertices = new FloatList();
        IntList indices = new IntList();
        while (reader.hasMore()) {
            int key = reader.readVarint32();
            int field = key >>> 3;
            int wire = key & 7;
            if ((field == FIELD_VERTEX_TYPE || field == FIELD_PRIMITIVE_TYPE)
                    && wire == WIRE_VARINT) {
                if (reader.readVarint32() != 0) {
                    throw new IOException("The canonical mesh is not textured triangles");
                }
            } else if (field == FIELD_VERTEX_BUFFER && wire == WIRE_FIXED32) {
                vertices.add(reader.readFloat());
            } else if (field == FIELD_VERTEX_BUFFER && wire == WIRE_LENGTH) {
                ProtoReader packed = reader.sub(reader.readVarint32());
                while (packed.hasMore()) {
                    vertices.add(packed.readFloat());
                }
            } else if (field == FIELD_INDEX_BUFFER && wire == WIRE_VARINT) {
                indices.add(reader.readVarint32());
            } else if (field == FIELD_INDEX_BUFFER && wire == WIRE_LENGTH) {
                ProtoReader packed = reader.sub(reader.readVarint32());
                while (packed.hasMore()) {
                    indices.add(packed.readVarint32());
                }
            } else {
                reader.skip(wire);
            }
        }
        if (vertices.size == 0 || vertices.size % FLOATS_PER_VERTEX != 0
                || indices.size == 0 || indices.size % TRIANGLE != 0) {
            throw new IOException("The canonical mesh is incomplete");
        }
        int vertexCount = vertices.size / FLOATS_PER_VERTEX;
        float[] textureCoordinates = new float[vertexCount * 2];
        float[] positions = new float[vertexCount * 3];
        for (int v = 0; v < vertexCount; v++) {
            positions[v * 3] = vertices.values[v * FLOATS_PER_VERTEX];
            positions[v * 3 + 1] = vertices.values[v * FLOATS_PER_VERTEX + 1];
            positions[v * 3 + 2] = vertices.values[v * FLOATS_PER_VERTEX + 2];
            textureCoordinates[v * 2] = vertices.values[v * FLOATS_PER_VERTEX + 3];
            textureCoordinates[v * 2 + 1] = vertices.values[v * FLOATS_PER_VERTEX + 4];
        }
        short[] triangles = new short[indices.size];
        for (int i = 0; i < indices.size; i++) {
            if (indices.values[i] >= vertexCount) {
                throw new IOException("The canonical mesh names a vertex it does not have");
            }
            triangles[i] = (short) indices.values[i];
        }
        return new FaceTopology(triangles, textureCoordinates, positions);
    }

    /** The signed area of a triangle on the texture, positive when clockwise as rows read down. */
    private static float signedArea(@NonNull float[] points, @NonNull short[] triangles,
            int triangle) {
        int a = triangles[triangle * TRIANGLE] * 2;
        int b = triangles[triangle * TRIANGLE + 1] * 2;
        int c = triangles[triangle * TRIANGLE + 2] * 2;
        return (points[b] - points[a]) * (points[c + 1] - points[a + 1])
                - (points[c] - points[a]) * (points[b + 1] - points[a + 1]);
    }

    /**
     * One entry of a zip, found through its central directory. Bytes before the zip itself are
     * allowed for, as every zip reader that starts from the end allows for them.
     */
    @NonNull
    private static byte[] zipEntry(@NonNull byte[] zip, @NonNull String name) throws IOException {
        int end = -1;
        for (int i = zip.length - END_RECORD_SIZE; i >= Math.max(0,
                zip.length - END_RECORD_SIZE - MAX_COMMENT); i--) {
            if (int32(zip, i) == END_SIGNATURE) {
                end = i;
                break;
            }
        }
        if (end < 0) {
            throw new IOException("The model is not a bundle");
        }
        int entries = int16(zip, end + 10);
        long directorySize = int32(zip, end + 12) & 0xFFFFFFFFL;
        long directoryOffset = int32(zip, end + 16) & 0xFFFFFFFFL;
        // How far the zip starts into the file: where its directory is, less where it says.
        long shift = end - directorySize - directoryOffset;
        if (shift < 0) {
            throw new IOException("The bundle's directory is out of place");
        }
        long at = directoryOffset + shift;
        byte[] wanted = name.getBytes(Charset.forName("UTF-8"));
        for (int e = 0; e < entries; e++) {
            requireRange(zip, at, CENTRAL_HEADER_SIZE);
            int p = (int) at;
            if (int32(zip, p) != CENTRAL_SIGNATURE) {
                throw new IOException("The bundle's directory is damaged");
            }
            int method = int16(zip, p + 10);
            long compressed = int32(zip, p + 20) & 0xFFFFFFFFL;
            long size = int32(zip, p + 24) & 0xFFFFFFFFL;
            int nameLength = int16(zip, p + 28);
            int extraLength = int16(zip, p + 30);
            int commentLength = int16(zip, p + 32);
            long local = (int32(zip, p + 42) & 0xFFFFFFFFL) + shift;
            requireRange(zip, p + CENTRAL_HEADER_SIZE, nameLength);
            if (nameLength == wanted.length && regionMatches(zip,
                    p + CENTRAL_HEADER_SIZE, wanted)) {
                if (size > MAX_ENTRY_BYTES) {
                    throw new IOException(name + " is too large to be a face mesh");
                }
                requireRange(zip, local, LOCAL_HEADER_SIZE);
                int q = (int) local;
                if (int32(zip, q) != LOCAL_SIGNATURE) {
                    throw new IOException("The bundle's entry is damaged");
                }
                long data = local + LOCAL_HEADER_SIZE + int16(zip, q + 26) + int16(zip, q + 28);
                requireRange(zip, data, compressed);
                return unpack(zip, (int) data, (int) compressed, (int) size, method);
            }
            at += CENTRAL_HEADER_SIZE + nameLength + extraLength + commentLength;
        }
        throw new IOException("The model has no " + name
                + "; it is not MediaPipe's face landmarker");
    }

    /** An entry's bytes, stored as they are or deflated. */
    @NonNull
    private static byte[] unpack(@NonNull byte[] zip, int offset, int compressed, int size,
            int method) throws IOException {
        if (method == METHOD_STORED) {
            byte[] entry = new byte[compressed];
            System.arraycopy(zip, offset, entry, 0, compressed);
            return entry;
        }
        if (method != METHOD_DEFLATED) {
            throw new IOException("The bundle's entry is compressed in a way this cannot read");
        }
        Inflater inflater = new Inflater(true /* no zlib wrapper, as in a zip */);
        try {
            inflater.setInput(zip, offset, compressed);
            byte[] entry = new byte[size];
            int read = 0;
            while (read < size && !inflater.finished()) {
                int inflated = inflater.inflate(entry, read, size - read);
                if (inflated == 0 && (inflater.needsInput() || inflater.needsDictionary())) {
                    break;
                }
                read += inflated;
            }
            if (read != size) {
                throw new IOException("The bundle's entry is cut short");
            }
            return entry;
        } catch (DataFormatException error) {
            throw new IOException("The bundle's entry is damaged", error);
        } finally {
            inflater.end();
        }
    }

    private static void requireRange(@NonNull byte[] zip, long offset, long length)
            throws IOException {
        if (offset < 0 || length < 0 || offset + length > zip.length) {
            throw new IOException("The bundle is cut short");
        }
    }

    private static boolean regionMatches(@NonNull byte[] zip, int offset, @NonNull byte[] name) {
        for (int i = 0; i < name.length; i++) {
            if (zip[offset + i] != name[i]) {
                return false;
            }
        }
        return true;
    }

    /** A little-endian 16-bit field, as zip writes them. */
    private static int int16(@NonNull byte[] zip, int offset) {
        return (zip[offset] & 0xFF) | (zip[offset + 1] & 0xFF) << 8;
    }

    /** A little-endian 32-bit field, as zip writes them. */
    private static int int32(@NonNull byte[] zip, int offset) {
        return int16(zip, offset) | int16(zip, offset + 2) << 16;
    }

    /** Reads protobuf's wire format, as much of it as a mesh needs. */
    private static final class ProtoReader {
        /** The message's bytes. */
        private final byte[] mBytes;
        /** The next byte to read. */
        private int mPosition;
        /** The end of this message within {@link #mBytes}. */
        private final int mEnd;

        ProtoReader(@NonNull byte[] bytes, int start, int end) {
            mBytes = bytes;
            mPosition = start;
            mEnd = end;
        }

        boolean hasMore() {
            return mPosition < mEnd;
        }

        int readVarint32() throws IOException {
            long value = 0;
            for (int shift = 0; shift < 64; shift += 7) {
                if (mPosition >= mEnd) {
                    throw new IOException("A number runs off the end of the face mesh");
                }
                byte b = mBytes[mPosition++];
                value |= (long) (b & 0x7F) << shift;
                if ((b & 0x80) == 0) {
                    if (value < 0 || value > Integer.MAX_VALUE) {
                        throw new IOException("The face mesh has a number out of range");
                    }
                    return (int) value;
                }
            }
            throw new IOException("The face mesh has a number too long to read");
        }

        float readFloat() throws IOException {
            require(4);
            float value = ByteBuffer.wrap(mBytes, mPosition, 4).order(ByteOrder.LITTLE_ENDIAN)
                    .getFloat();
            mPosition += 4;
            return value;
        }

        /** The next {@code length} bytes as a message of their own, which this then passes. */
        @NonNull
        ProtoReader sub(int length) throws IOException {
            require(length);
            ProtoReader sub = new ProtoReader(mBytes, mPosition, mPosition + length);
            mPosition += length;
            return sub;
        }

        void skip(int wire) throws IOException {
            switch (wire) {
                case WIRE_VARINT:
                    readVarint32();
                    break;
                case WIRE_FIXED64:
                    require(8);
                    mPosition += 8;
                    break;
                case WIRE_LENGTH:
                    sub(readVarint32());
                    break;
                case WIRE_FIXED32:
                    require(4);
                    mPosition += 4;
                    break;
                default:
                    throw new IOException("The face mesh has a field this cannot read");
            }
        }

        private void require(int length) throws IOException {
            if (length < 0 || mEnd - mPosition < length) {
                throw new IOException("A field runs off the end of the face mesh");
            }
        }
    }

    /** A growing array of floats, without boxing 2340 of them. */
    private static final class FloatList {
        /** The values, of which the first {@link #size} are set. */
        float[] values = new float[64];
        /** How many values are set. */
        int size;

        void add(float value) {
            if (size == values.length) {
                float[] grown = new float[size * 2];
                System.arraycopy(values, 0, grown, 0, size);
                values = grown;
            }
            values[size++] = value;
        }
    }

    /** A growing array of ints, without boxing 2694 of them. */
    private static final class IntList {
        /** The values, of which the first {@link #size} are set. */
        int[] values = new int[64];
        /** How many values are set. */
        int size;

        void add(int value) {
            if (size == values.length) {
                int[] grown = new int[size * 2];
                System.arraycopy(values, 0, grown, 0, size);
                values = grown;
            }
            values[size++] = value;
        }
    }
}
