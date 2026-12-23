package com.marrow.hostcore;

import java.lang.invoke.MethodHandle;
import java.lang.invoke.MethodHandles;
import java.lang.invoke.MethodType;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.Arrays;
import java.util.Locale;
import java.util.Objects;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.locks.ReentrantLock;

/**
 * Pure Java 8, standalone immediate-mode vertex batcher for HUD text, GUI
 * sprites, item icons, and 3D block entities.
 *
 * <p>Groups interleaved {@link #begin(long)} / {@code emitQuad(...)} /
 * {@link #end()} submissions by packed 64-bit {@link RenderKey} while strictly
 * preserving painter's-algorithm visual order via the pairwise-disjoint bucket
 * invariant: no two pending buckets overlap at any time. Before appending a
 * quad to its target bucket, any other pending bucket whose bounds overlap the
 * new quad is flushed in ascending first-submission order.
 *
 * <p>Vertex bytes are staged into a reusable, slab-allocated direct
 * {@link ByteBuffer} arena that grows geometrically up to a hard cap of
 * {@link #HARD_MAX_ARENA_BYTES} (16 MiB) and auto-flushes oldest pending
 * buckets before overflow. When a bucket's chunks are contiguous, it is
 * dispatched to {@link BatchFlushSink} directly via a pre-allocated read-only
 * buffer view with zero copy and zero heap allocation. Non-contiguous
 * interleaved buckets are gathered into a single reusable direct scratch buffer.
 *
 * <p>Intended for single-threaded submission on the render thread. Lifecycle state
 * transitions, active-flush guards, and {@link #destroy()} are synchronized so concurrent
 * or re-entrant teardown during a flush never races bucket cleanup or leaks buffers.
 */
public final class VesselImmediateBatcher {
    /** Default initial staging arena size (64 KiB). */
    public static final int DEFAULT_INITIAL_ARENA_BYTES = 64 * 1024;
    /** Default maximum staging arena size (16 MiB). */
    public static final int DEFAULT_MAX_ARENA_BYTES = 16 * 1024 * 1024;
    /** Hard upper cap on staging arena capacity (16 MiB). */
    public static final int HARD_MAX_ARENA_BYTES = 16 * 1024 * 1024;
    /** Default slab chunk size inside the staging arena (4 KiB). */
    public static final int DEFAULT_CHUNK_BYTES = 4096;
    /** Minimum slab chunk size (64 bytes). */
    public static final int MIN_CHUNK_BYTES = 64;
    /** Default vertex count per emitted quad (4). */
    public static final int DEFAULT_QUAD_VERTICES = 4;
    /**
     * Conservative Z separation margin strictly larger than two 24-bit unsigned normalized
     * depth buffer ULPs ({@code 1 / 2^22 > 2 / (2^24 - 1)}). Overlapping opaque depth-ordered
     * quads whose Z gap is not strictly greater than this margin may quantize to the same D24
     * value and flip {@code GL_LESS} / {@code GL_LEQUAL} tie-breaking if reordered, so they
     * flush in submission order.
     */
    public static final float D24_EPSILON = 1.0f / (float) (1 << 22);

    private static final int INITIAL_BUCKET_CAPACITY = 16;
    private static final int INITIAL_MAP_CAPACITY = 32;
    private static final int INITIAL_SCISSOR_CAPACITY = 16;
    private static final int INITIAL_FINE_AABB_CAPACITY = 16;
    private static final int MAX_FINE_AABBS_PER_BUCKET = 4096;
    private static final int FLOATS_PER_AABB = 6;
    private static final int SLOT_EMPTY = -1;
    private static final int SLOT_TOMBSTONE = -2;
    private static final int NO_CHUNK = -1;
    private static final int STATE_OPEN = 0;
    private static final int STATE_DESTROY_PENDING = 1;
    private static final int STATE_DESTROYED = 2;

    /**
     * Bit-packing helpers for 64-bit {@code RenderKey} values.
     *
     * <p>Layout (LSB to MSB):
     * <ul>
     *   <li>bits 0..19: {@code textureId} (20 bits, {@code 0..1,048,575})</li>
     *   <li>bits 20..31: {@code shaderId} (12 bits, {@code 0..4,095})</li>
     *   <li>bits 32..35: {@code blendMode} (4 bits, {@code 0..15})</li>
     *   <li>bits 36..39: {@code depthTest} (4 bits, {@code 0..15})</li>
     *   <li>bits 40..55: {@code scissorHash} (16 bits, {@code 0..65,535}, masked)</li>
     *   <li>bits 56..63: {@code layerOrder} (8 bits, {@code 0..255})</li>
     * </ul>
     */
    public static final class RenderKey {
        /** Blend mode constant: blending disabled (opaque). */
        public static final int BLEND_NONE = 0;
        /** Blend mode constant: standard alpha blending ({@code SRC_ALPHA, ONE_MINUS_SRC_ALPHA}). */
        public static final int BLEND_TRANSLUCENT = 1;
        /** Blend mode constant: additive blending. */
        public static final int BLEND_ADDITIVE = 2;
        /** Blend mode constant: premultiplied alpha blending. */
        public static final int BLEND_PREMULTIPLIED = 3;

        /** Depth test constant: depth testing disabled. */
        public static final int DEPTH_DISABLED = 0;
        /**
         * Depth test constant: {@code GL_LEQUAL}. Paired with {@link #BLEND_NONE}, this assumes
         * depth writes are enabled ({@code glDepthMask(true)}) unless {@link #DEPTH_NO_WRITE}
         * is OR'd into {@code depthTest}.
         */
        public static final int DEPTH_LEQUAL = 1;
        /**
         * Depth test constant: {@code GL_LESS}. Paired with {@link #BLEND_NONE}, this assumes
         * depth writes are enabled ({@code glDepthMask(true)}) unless {@link #DEPTH_NO_WRITE}
         * is OR'd into {@code depthTest}.
         */
        public static final int DEPTH_LESS = 2;
        /** Depth test constant: {@code GL_ALWAYS}. */
        public static final int DEPTH_ALWAYS = 3;
        /**
         * Optional flag OR'd into {@code depthTest} (bit 3, value {@code 8}) when depth writes
         * are disabled ({@code glDepthMask(false)}). Disables Z-disjoint reordering so
         * XY-overlapping quads flush strictly in submission order.
         */
        public static final int DEPTH_NO_WRITE = 1 << 3;

        public static final int TEXTURE_SHIFT = 0;
        public static final int SHADER_SHIFT = 20;
        public static final int BLEND_SHIFT = 32;
        public static final int DEPTH_SHIFT = 36;
        public static final int SCISSOR_SHIFT = 40;
        public static final int LAYER_SHIFT = 56;

        public static final long TEXTURE_MASK = 0xFFFFFL;
        public static final long SHADER_MASK = 0xFFFL;
        public static final long BLEND_MASK = 0xFL;
        public static final long DEPTH_MASK = 0xFL;
        public static final long SCISSOR_MASK = 0xFFFFL;
        public static final long LAYER_MASK = 0xFFL;

        public static final int MAX_TEXTURE_ID = (int) TEXTURE_MASK;
        public static final int MAX_SHADER_ID = (int) SHADER_MASK;
        public static final int MAX_BLEND_MODE = (int) BLEND_MASK;
        public static final int MAX_DEPTH_TEST = (int) DEPTH_MASK;
        public static final int MAX_LAYER_ORDER = (int) LAYER_MASK;

        private RenderKey() {}

        /**
         * Packs render state fields into a 64-bit {@code RenderKey}.
         *
         * @throws IllegalArgumentException if {@code shaderId}, {@code textureId},
         *                                  {@code blendMode}, {@code depthTest}, or
         *                                  {@code layerOrder} is outside its bit range.
         */
        public static long pack(
            int shaderId,
            int textureId,
            int blendMode,
            int depthTest,
            int scissorHash,
            int layerOrder
        ) {
            checkRange("shaderId", shaderId, MAX_SHADER_ID);
            checkRange("textureId", textureId, MAX_TEXTURE_ID);
            checkRange("blendMode", blendMode, MAX_BLEND_MODE);
            checkRange("depthTest", depthTest, MAX_DEPTH_TEST);
            checkRange("layerOrder", layerOrder, MAX_LAYER_ORDER);
            return (((long) textureId) << TEXTURE_SHIFT)
                | (((long) shaderId) << SHADER_SHIFT)
                | (((long) blendMode) << BLEND_SHIFT)
                | (((long) depthTest) << DEPTH_SHIFT)
                | ((((long) scissorHash) & SCISSOR_MASK) << SCISSOR_SHIFT)
                | (((long) layerOrder) << LAYER_SHIFT);
        }

        /** Convenience overload accepting a boolean {@code depthTest} ({@link #DEPTH_LEQUAL} or {@link #DEPTH_DISABLED}). */
        public static long pack(
            int shaderId,
            int textureId,
            int blendMode,
            boolean depthTest,
            int scissorHash,
            int layerOrder
        ) {
            return pack(
                shaderId,
                textureId,
                blendMode,
                depthTest ? DEPTH_LEQUAL : DEPTH_DISABLED,
                scissorHash,
                layerOrder
            );
        }

        /** Unpacks {@code textureId} ({@code 0..1,048,575}). */
        public static int textureId(long key) {
            return (int) ((key >>> TEXTURE_SHIFT) & TEXTURE_MASK);
        }

        /** Unpacks {@code shaderId} ({@code 0..4,095}). */
        public static int shaderId(long key) {
            return (int) ((key >>> SHADER_SHIFT) & SHADER_MASK);
        }

        /** Unpacks {@code blendMode} ({@code 0..15}). */
        public static int blendMode(long key) {
            return (int) ((key >>> BLEND_SHIFT) & BLEND_MASK);
        }

        /** Unpacks {@code depthTest} ({@code 0..15}). */
        public static int depthTest(long key) {
            return (int) ((key >>> DEPTH_SHIFT) & DEPTH_MASK);
        }

        /** Unpacks the 16-bit {@code scissorHash} ({@code 0..65,535}). */
        public static int scissorHash(long key) {
            return (int) ((key >>> SCISSOR_SHIFT) & SCISSOR_MASK);
        }

        /** Unpacks {@code layerOrder} ({@code 0..255}). */
        public static int layerOrder(long key) {
            return (int) ((key >>> LAYER_SHIFT) & LAYER_MASK);
        }

        /** Returns a copy of {@code key} with its 16-bit {@code scissorHash} replaced. */
        public static long withScissorHash(long key, int scissorHash) {
            return (key & ~(SCISSOR_MASK << SCISSOR_SHIFT))
                | ((((long) scissorHash) & SCISSOR_MASK) << SCISSOR_SHIFT);
        }

        /** Returns a copy of {@code key} with its {@code layerOrder} replaced. */
        public static long withLayerOrder(long key, int layerOrder) {
            checkRange("layerOrder", layerOrder, MAX_LAYER_ORDER);
            return (key & ~(LAYER_MASK << LAYER_SHIFT))
                | (((long) layerOrder) << LAYER_SHIFT);
        }

        private static boolean isOpaqueDepthOrdered(long key) {
            if (blendMode(key) != BLEND_NONE) {
                return false;
            }
            int depth = depthTest(key);
            // DEPTH_LEQUAL and DEPTH_LESS (without DEPTH_NO_WRITE) assume glDepthMask(true)
            // so strictly Z-disjoint opaque quads commute past D24 quantization.
            return depth == DEPTH_LEQUAL || depth == DEPTH_LESS;
        }

        private static void checkRange(String name, int value, int max) {
            if (value < 0 || value > max) {
                throw new IllegalArgumentException(
                    name + " must be in [0, " + max + "], got " + value
                );
            }
        }
    }

    /** Consumer invoked whenever a contiguous vertex batch is flushed. */
    @FunctionalInterface
    public interface BatchFlushSink {
        /**
         * Receives one contiguous, read-only slice of vertex bytes sharing {@code renderKey}.
         *
         * <p>The {@code vertices} buffer is positioned at the first byte of the batch with
         * {@code limit} set at the end of the batch. Its backing memory is reused by the
         * batcher after this call returns, so callers must upload or copy the bytes before
         * returning. Batches composed exclusively of raw {@link #DEFAULT_QUAD_VERTICES}-vertex
         * quads report their positive {@code quadCount}; batches containing explicit non-quad
         * vertex counts (such as triangles) report {@code quadCount == 0}.
         */
        void flush(long renderKey, ByteBuffer vertices, int vertexCount, int quadCount);
    }

    /**
     * LWJGL 3 {@link MethodHandle}-bound (zero compile-time {@code org.lwjgl.*} dependency)
     * {@link BatchFlushSink} backed by an orphaned streaming ring VBO ({@code GL_STREAM_DRAW}) for
     * stall-free immediate-mode uploads.
     *
     * <p>Use {@link #bindAuto(ClassLoader, int, int, RenderStateBinder, HostDiagRing)} with a
     * non-null {@link RenderStateBinder} to bind live LWJGL 3 entry points (returning {@code null}
     * cleanly when LWJGL 3 or a binder is absent), or construct with a custom {@link GlOps} for
     * headless testing. When configured with {@link #GL_TRIANGLES} (the default) and flushed a
     * batch of four-vertex quads ({@code quadCount > 0} and
     * {@code vertexCount == quadCount * DEFAULT_QUAD_VERTICES}), each quad
     * {@code (v0, v1, v2, v3)} is expanded into two triangles
     * {@code (v0, v1, v2, v0, v2, v3)} in a reusable direct scratch buffer before upload.
     * Explicit triangle input (for example {@code quadCount == 0}, 3 vertices per primitive, or
     * 6 vertices per pre-triangulated quad) and {@link #GL_QUADS} batches are uploaded verbatim.
     * VAO/VBO handles are allocated lazily on the first non-empty flush, previous VAO and
     * {@code GL_ARRAY_BUFFER} bindings are restored after every flush, and {@link #close()}
     * idempotently deletes both objects.
     */
    public static final class StreamingVboFlushSink implements BatchFlushSink, AutoCloseable {
        /** {@code GL_TRIANGLES}. */
        public static final int GL_TRIANGLES = 0x0004;
        /** {@code GL_QUADS}. */
        public static final int GL_QUADS = 0x0007;
        private static final int TRIANGLE_VERTICES_PER_QUAD = 6;
        /** {@code GL_VERTEX_ARRAY_BINDING}. */
        public static final int GL_VERTEX_ARRAY_BINDING = 0x85B5;
        /** {@code GL_ARRAY_BUFFER}. */
        public static final int GL_ARRAY_BUFFER = 0x8892;
        /** {@code GL_ARRAY_BUFFER_BINDING}. */
        public static final int GL_ARRAY_BUFFER_BINDING = 0x8894;
        /** {@code GL_STREAM_DRAW}. */
        public static final int GL_STREAM_DRAW = 0x88E0;

        /** Default initial streaming ring VBO capacity in bytes (1 MiB). */
        public static final int DEFAULT_RING_CAPACITY_BYTES = 1024 * 1024;
        /** Minimum streaming ring VBO capacity in bytes (4 KiB). */
        public static final int MIN_RING_CAPACITY_BYTES = 4096;
        /** Hard upper bound on initial streaming ring VBO capacity (64 MiB). */
        public static final int MAX_RING_CAPACITY_BYTES = 64 * 1024 * 1024;

        /**
         * Minimal OpenGL subset required by {@link StreamingVboFlushSink}. Implemented via
         * {@link MethodHandle} against LWJGL 3 or mocked in headless tests.
         */
        public interface GlOps {
            /** Allocates and returns a vertex array object name ({@code glGenVertexArrays}). */
            int genVertexArrays();

            /** Deletes a vertex array object name ({@code glDeleteVertexArrays}). */
            void deleteVertexArrays(int vao);

            /** Binds {@code vao} ({@code glBindVertexArray}). */
            void bindVertexArray(int vao);

            /** Allocates and returns a buffer object name ({@code glGenBuffers}). */
            int genBuffers();

            /** Deletes a buffer object name ({@code glDeleteBuffers}). */
            void deleteBuffers(int buffer);

            /** Binds {@code buffer} to {@code target} ({@code glBindBuffer}). */
            void bindBuffer(int target, int buffer);

            /** Allocates/orphans uninitialized storage ({@code glBufferData(target, size, usage)}). */
            void bufferData(int target, long sizeBytes, int usage);

            /** Uploads {@code data} into a sub-range ({@code glBufferSubData}). */
            void bufferSubData(int target, long offsetBytes, ByteBuffer data);

            /** Issues a non-indexed draw call ({@code glDrawArrays}). */
            void drawArrays(int mode, int first, int count);

            /** Queries a single integer OpenGL state parameter ({@code glGetInteger}). */
            int getInteger(int pname);
        }

        /**
         * Callback invoked after vertex bytes are uploaded and immediately before
         * {@link GlOps#drawArrays(int, int, int)} so the host can bind shader/texture/blend state
         * and configure vertex attribute pointers for {@code renderKey} on the bound sink VAO.
         * Required for live LWJGL 3 sinks created via {@link #bindAuto} or {@link #bindLwjgl3}.
         */
        @FunctionalInterface
        public interface RenderStateBinder {
            /** Prepares pipeline and vertex-attribute state for the upcoming draw call. */
            void bind(long renderKey, int vao, int vbo, int strideBytes, int vertexCount, int quadCount);
        }

        private static final class Lwjgl3GlOps implements GlOps {
            private final MethodHandle glGenVertexArrays;
            private final MethodHandle glDeleteVertexArrays;
            private final MethodHandle glBindVertexArray;
            private final MethodHandle glGenBuffers;
            private final MethodHandle glDeleteBuffers;
            private final MethodHandle glBindBuffer;
            private final MethodHandle glBufferDataSize;
            private final MethodHandle glBufferSubData;
            private final MethodHandle glDrawArrays;
            private final MethodHandle glGetInteger;
            final boolean requiresStateBinder;
            private final HostDiagRing diag;

            Lwjgl3GlOps(
                MethodHandle glGenVertexArrays,
                MethodHandle glDeleteVertexArrays,
                MethodHandle glBindVertexArray,
                MethodHandle glGenBuffers,
                MethodHandle glDeleteBuffers,
                MethodHandle glBindBuffer,
                MethodHandle glBufferDataSize,
                MethodHandle glBufferSubData,
                MethodHandle glDrawArrays,
                MethodHandle glGetInteger,
                boolean requiresStateBinder,
                HostDiagRing diag
            ) {
                this.glGenVertexArrays = glGenVertexArrays;
                this.glDeleteVertexArrays = glDeleteVertexArrays;
                this.glBindVertexArray = glBindVertexArray;
                this.glGenBuffers = glGenBuffers;
                this.glDeleteBuffers = glDeleteBuffers;
                this.glBindBuffer = glBindBuffer;
                this.glBufferDataSize = glBufferDataSize;
                this.glBufferSubData = glBufferSubData;
                this.glDrawArrays = glDrawArrays;
                this.glGetInteger = glGetInteger;
                this.requiresStateBinder = requiresStateBinder;
                this.diag = diag;
            }

            @Override
            public int genVertexArrays() {
                try {
                    return (int) glGenVertexArrays.invokeExact();
                } catch (Throwable t) {
                    throw wrapGlFailure(diag, "glGenVertexArrays", t);
                }
            }

            @Override
            public void deleteVertexArrays(int vao) {
                try {
                    glDeleteVertexArrays.invokeExact(vao);
                } catch (Throwable t) {
                    throw wrapGlFailure(diag, "glDeleteVertexArrays", t);
                }
            }

            @Override
            public void bindVertexArray(int vao) {
                try {
                    glBindVertexArray.invokeExact(vao);
                } catch (Throwable t) {
                    throw wrapGlFailure(diag, "glBindVertexArray", t);
                }
            }

            @Override
            public int genBuffers() {
                try {
                    return (int) glGenBuffers.invokeExact();
                } catch (Throwable t) {
                    throw wrapGlFailure(diag, "glGenBuffers", t);
                }
            }

            @Override
            public void deleteBuffers(int buffer) {
                try {
                    glDeleteBuffers.invokeExact(buffer);
                } catch (Throwable t) {
                    throw wrapGlFailure(diag, "glDeleteBuffers", t);
                }
            }

            @Override
            public void bindBuffer(int target, int buffer) {
                try {
                    glBindBuffer.invokeExact(target, buffer);
                } catch (Throwable t) {
                    throw wrapGlFailure(diag, "glBindBuffer", t);
                }
            }

            @Override
            public void bufferData(int target, long sizeBytes, int usage) {
                try {
                    glBufferDataSize.invokeExact(target, sizeBytes, usage);
                } catch (Throwable t) {
                    throw wrapGlFailure(diag, "glBufferData", t);
                }
            }

            @Override
            public void bufferSubData(int target, long offsetBytes, ByteBuffer data) {
                try {
                    glBufferSubData.invokeExact(target, offsetBytes, data);
                } catch (Throwable t) {
                    throw wrapGlFailure(diag, "glBufferSubData", t);
                }
            }

            @Override
            public void drawArrays(int mode, int first, int count) {
                try {
                    glDrawArrays.invokeExact(mode, first, count);
                } catch (Throwable t) {
                    throw wrapGlFailure(diag, "glDrawArrays", t);
                }
            }

            @Override
            public int getInteger(int pname) {
                try {
                    return (int) glGetInteger.invokeExact(pname);
                } catch (Throwable t) {
                    throw wrapGlFailure(diag, "glGetInteger", t);
                }
            }
        }

        private final GlOps gl;
        private final int drawMode;
        private final RenderStateBinder stateBinder;
        private final HostDiagRing diag;

        private int vaoId;
        private int vboId;
        private int capacityBytes;
        private int writeOffsetBytes;
        private boolean bufferAllocated;
        private boolean forceOrphan;
        private boolean closed;
        private ByteBuffer uploadScratch;

        private long flushCount;
        private long drawCount;
        private long totalVertexCount;
        private long totalBytesUploaded;
        private long bufferAllocations;
        private long orphanCount;
        private long lastRenderKey;

        /** Creates a sink backed by {@code gl} with default 1 MiB ring capacity and {@link #GL_TRIANGLES}. */
        public StreamingVboFlushSink(GlOps gl) {
            this(gl, DEFAULT_RING_CAPACITY_BYTES, GL_TRIANGLES, null, null);
        }

        /** Creates a sink backed by {@code gl} with {@code initialCapacityBytes} and {@link #GL_TRIANGLES}. */
        public StreamingVboFlushSink(GlOps gl, int initialCapacityBytes) {
            this(gl, initialCapacityBytes, GL_TRIANGLES, null, null);
        }

        /**
         * Creates a sink backed by {@code gl} with explicit ring capacity, OpenGL draw mode,
         * optional {@link RenderStateBinder}, and optional {@link HostDiagRing}.
         */
        public StreamingVboFlushSink(
            GlOps gl,
            int initialCapacityBytes,
            int drawMode,
            RenderStateBinder stateBinder,
            HostDiagRing diag
        ) {
            this.gl = Objects.requireNonNull(gl, "gl");
            if (gl instanceof Lwjgl3GlOps && ((Lwjgl3GlOps) gl).requiresStateBinder && stateBinder == null) {
                throw new IllegalArgumentException(
                    "stateBinder must not be null for live LWJGL 3 draws");
            }
            if (initialCapacityBytes < MIN_RING_CAPACITY_BYTES
                || initialCapacityBytes > MAX_RING_CAPACITY_BYTES) {
                throw new IllegalArgumentException(
                    "initialCapacityBytes must be in [" + MIN_RING_CAPACITY_BYTES
                        + ", " + MAX_RING_CAPACITY_BYTES + "], got " + initialCapacityBytes);
            }
            this.capacityBytes = initialCapacityBytes;
            this.drawMode = drawMode;
            this.stateBinder = stateBinder;
            this.diag = diag;
        }

        /**
         * Returns {@code null} because live LWJGL 3 draws allocate a fresh VAO and require a
         * {@link RenderStateBinder} to configure the shader and vertex attribute layout. Call
         * {@link #bindAuto(ClassLoader, int, int, RenderStateBinder, HostDiagRing)} with a binder,
         * or leave the sink unset to keep vanilla drawing.
         */
        public static StreamingVboFlushSink bindAuto(ClassLoader loader) {
            return bindAuto(loader, DEFAULT_RING_CAPACITY_BYTES, GL_TRIANGLES, null, null);
        }

        /**
         * Binds LWJGL 3 entry points from {@code loader}, returning {@code null} cleanly when
         * {@code stateBinder} is {@code null}, LWJGL 3 is absent, or any required OpenGL entry
         * point is missing so callers keep vanilla drawing.
         */
        public static StreamingVboFlushSink bindAuto(
            ClassLoader loader,
            int initialCapacityBytes,
            int drawMode,
            RenderStateBinder stateBinder,
            HostDiagRing diag
        ) {
            if (stateBinder == null) {
                if (diag != null) {
                    diag.info(
                        "VESSEL_BATCHER_NO_STATE_BINDER",
                        "StreamingVboFlushSink requires a RenderStateBinder for live draws");
                }
                return null;
            }
            GlOps bound = bindLwjgl3(loader, diag);
            if (bound == null) {
                return null;
            }
            return new StreamingVboFlushSink(bound, initialCapacityBytes, drawMode, stateBinder, diag);
        }

        /**
         * Binds LWJGL 3 static methods from {@code loader} via {@link MethodHandle}, returning
         * {@code null} cleanly if LWJGL 3 classes or methods are unavailable. Sinks constructed
         * from the returned {@link GlOps} require a non-null {@link RenderStateBinder}.
         */
        public static GlOps bindLwjgl3(ClassLoader loader, HostDiagRing diag) {
            ClassLoader cl = loader != null ? loader : StreamingVboFlushSink.class.getClassLoader();
            Class<?> gl11 = loadClassOptional("org.lwjgl.opengl.GL11", cl);
            Class<?> gl15 = loadClassOptional("org.lwjgl.opengl.GL15", cl);
            Class<?> gl30 = loadClassOptional("org.lwjgl.opengl.GL30", cl);
            Class<?> arbVao = loadClassOptional("org.lwjgl.opengl.ARBVertexArrayObject", cl);
            if (gl11 == null || gl15 == null || (gl30 == null && arbVao == null)) {
                if (diag != null) {
                    diag.info("VESSEL_BATCHER_LWJGL3_UNAVAILABLE", "LWJGL 3 OpenGL classes unavailable");
                }
                return null;
            }
            return bindGlFromClasses(gl11, gl15, gl30, arbVao, true, diag);
        }

        static StreamingVboFlushSink bindFromClasses(
            Class<?> gl11,
            Class<?> gl15,
            Class<?> gl30,
            Class<?> arbVao,
            int initialCapacityBytes,
            int drawMode,
            RenderStateBinder stateBinder,
            HostDiagRing diag
        ) {
            GlOps bound = bindGlFromClasses(gl11, gl15, gl30, arbVao, false, diag);
            if (bound == null) {
                return null;
            }
            return new StreamingVboFlushSink(bound, initialCapacityBytes, drawMode, stateBinder, diag);
        }

        static StreamingVboFlushSink bindAutoFromClasses(
            Class<?> gl11,
            Class<?> gl15,
            Class<?> gl30,
            Class<?> arbVao,
            int initialCapacityBytes,
            int drawMode,
            RenderStateBinder stateBinder,
            HostDiagRing diag
        ) {
            if (stateBinder == null) {
                if (diag != null) {
                    diag.info(
                        "VESSEL_BATCHER_NO_STATE_BINDER",
                        "StreamingVboFlushSink requires a RenderStateBinder for live draws");
                }
                return null;
            }
            GlOps bound = bindGlFromClasses(gl11, gl15, gl30, arbVao, true, diag);
            if (bound == null) {
                return null;
            }
            return new StreamingVboFlushSink(bound, initialCapacityBytes, drawMode, stateBinder, diag);
        }

        static GlOps bindLiveGlFromClasses(
            Class<?> gl11,
            Class<?> gl15,
            Class<?> gl30,
            Class<?> arbVao,
            HostDiagRing diag
        ) {
            return bindGlFromClasses(gl11, gl15, gl30, arbVao, true, diag);
        }

        private static GlOps bindGlFromClasses(
            Class<?> gl11,
            Class<?> gl15,
            Class<?> gl30,
            Class<?> arbVao,
            boolean requiresStateBinder,
            HostDiagRing diag
        ) {
            if (gl11 == null || gl15 == null) {
                return null;
            }
            MethodHandles.Lookup pub = MethodHandles.publicLookup();
            MethodHandle genVao = findStaticPair(
                pub, gl30, "glGenVertexArrays", arbVao, "glGenVertexArrays",
                MethodType.methodType(int.class));
            MethodHandle delVao = findStaticPair(
                pub, gl30, "glDeleteVertexArrays", arbVao, "glDeleteVertexArrays",
                MethodType.methodType(void.class, int.class));
            MethodHandle bindVao = findStaticPair(
                pub, gl30, "glBindVertexArray", arbVao, "glBindVertexArray",
                MethodType.methodType(void.class, int.class));
            MethodHandle genBuf = findStaticOptional(
                pub, gl15, "glGenBuffers", MethodType.methodType(int.class));
            MethodHandle delBuf = findStaticOptional(
                pub, gl15, "glDeleteBuffers", MethodType.methodType(void.class, int.class));
            MethodHandle bindBuf = findStaticOptional(
                pub, gl15, "glBindBuffer", MethodType.methodType(void.class, int.class, int.class));
            MethodHandle bufDataSize = findStaticOptional(
                pub, gl15, "glBufferData", MethodType.methodType(void.class, int.class, long.class, int.class));
            MethodHandle bufSub = findStaticOptional(
                pub, gl15, "glBufferSubData",
                MethodType.methodType(void.class, int.class, long.class, ByteBuffer.class));
            MethodHandle drawArrays = findStaticOptional(
                pub, gl11, "glDrawArrays", MethodType.methodType(void.class, int.class, int.class, int.class));
            MethodHandle getInt = findStaticOptional(
                pub, gl11, "glGetInteger", MethodType.methodType(int.class, int.class));

            if (genVao == null || delVao == null || bindVao == null
                || genBuf == null || delBuf == null || bindBuf == null
                || bufDataSize == null || bufSub == null
                || drawArrays == null || getInt == null) {
                if (diag != null) {
                    diag.info("VESSEL_BATCHER_LWJGL3_BIND_FAILED", "Required LWJGL 3 batcher GL methods missing");
                }
                return null;
            }
            return new Lwjgl3GlOps(
                genVao, delVao, bindVao, genBuf, delBuf, bindBuf,
                bufDataSize, bufSub, drawArrays, getInt, requiresStateBinder, diag);
        }

        /**
         * Requests that the next non-empty {@link #flush} orphan the ring VBO (for example at the
         * start of a new frame) without requiring a current OpenGL context immediately.
         */
        public void orphan() {
            if (bufferAllocated && !closed) {
                forceOrphan = true;
            }
        }

        @Override
        public void flush(long renderKey, ByteBuffer vertices, int vertexCount, int quadCount) {
            if (closed) {
                throw new IllegalStateException("StreamingVboFlushSink is closed");
            }
            if (vertices == null) {
                throw new IllegalArgumentException("vertices must not be null");
            }
            int byteLen = vertices.remaining();
            if (byteLen == 0 || vertexCount <= 0) {
                return;
            }
            int strideBytes = (byteLen % vertexCount == 0) ? (byteLen / vertexCount) : 0;
            boolean expandQuads = drawMode == GL_TRIANGLES
                && quadCount > 0
                && (long) vertexCount == (long) quadCount * (long) DEFAULT_QUAD_VERTICES;
            int drawVertexCount = vertexCount;
            int uploadBytes = byteLen;
            if (expandQuads) {
                if (strideBytes <= 0) {
                    throw new IllegalArgumentException(
                        "Quad vertex byte length (" + byteLen
                            + ") is not divisible by vertexCount (" + vertexCount + ")");
                }
                long expandedVertsLong = (long) quadCount * (long) TRIANGLE_VERTICES_PER_QUAD;
                long expandedBytesLong = expandedVertsLong * (long) strideBytes;
                if (expandedVertsLong > Integer.MAX_VALUE || expandedBytesLong > (Integer.MAX_VALUE - 8)) {
                    throw new IllegalArgumentException(
                        "Expanded quad batch exceeds maximum upload size: vertices="
                            + expandedVertsLong + ", bytes=" + expandedBytesLong);
                }
                drawVertexCount = (int) expandedVertsLong;
                uploadBytes = (int) expandedBytesLong;
            }
            ensureObjectsAllocated();

            int savedPos = vertices.position();
            int savedLim = vertices.limit();
            int prevVao = gl.getInteger(GL_VERTEX_ARRAY_BINDING);
            int prevArrayBuf = gl.getInteger(GL_ARRAY_BUFFER_BINDING);
            Throwable primary = null;
            Throwable restoreErr = null;
            try {
                ByteBuffer uploadBuf = vertices;
                if (expandQuads) {
                    uploadBuf = expandQuadsToTriangles(vertices, savedPos, savedLim, quadCount, strideBytes, uploadBytes);
                } else if (!vertices.isDirect()) {
                    ByteBuffer scratch = ensureUploadScratch(uploadBytes);
                    scratch.clear();
                    scratch.put(vertices);
                    scratch.flip();
                    uploadBuf = scratch;
                }

                if (prevVao != vaoId) {
                    gl.bindVertexArray(vaoId);
                }
                if (prevArrayBuf != vboId) {
                    gl.bindBuffer(GL_ARRAY_BUFFER, vboId);
                }

                int alignedOffset;
                boolean needOrphan = !bufferAllocated || forceOrphan;
                if (needOrphan) {
                    alignedOffset = 0;
                } else if (strideBytes > 0) {
                    int rem = writeOffsetBytes % strideBytes;
                    int pad = rem == 0 ? 0 : (strideBytes - rem);
                    long candidate = (long) writeOffsetBytes + pad;
                    if (candidate > capacityBytes || uploadBytes > capacityBytes - (int) candidate) {
                        needOrphan = true;
                        alignedOffset = 0;
                    } else {
                        alignedOffset = (int) candidate;
                    }
                } else {
                    if (writeOffsetBytes != 0 || uploadBytes > capacityBytes) {
                        needOrphan = true;
                    }
                    alignedOffset = 0;
                }

                if (uploadBytes > capacityBytes) {
                    capacityBytes = growCapacity(capacityBytes, uploadBytes);
                    needOrphan = true;
                    alignedOffset = 0;
                }

                if (needOrphan) {
                    boolean wasAllocated = bufferAllocated;
                    gl.bufferData(GL_ARRAY_BUFFER, (long) capacityBytes, GL_STREAM_DRAW);
                    bufferAllocated = true;
                    forceOrphan = false;
                    writeOffsetBytes = 0;
                    bufferAllocations++;
                    if (wasAllocated) {
                        orphanCount++;
                    }
                }

                gl.bufferSubData(GL_ARRAY_BUFFER, (long) alignedOffset, uploadBuf);
                writeOffsetBytes = alignedOffset + uploadBytes;
                int firstVertex = strideBytes > 0 ? (alignedOffset / strideBytes) : 0;

                if (stateBinder != null) {
                    stateBinder.bind(renderKey, vaoId, vboId, strideBytes, drawVertexCount, quadCount);
                }
                gl.drawArrays(drawMode, firstVertex, drawVertexCount);

                flushCount++;
                drawCount++;
                totalVertexCount += drawVertexCount;
                totalBytesUploaded += uploadBytes;
                lastRenderKey = renderKey;
            } catch (Throwable t) {
                primary = t;
                throw rethrowUnchecked(t);
            } finally {
                vertices.limit(savedLim);
                vertices.position(savedPos);
                if (prevArrayBuf != vboId) {
                    try {
                        gl.bindBuffer(GL_ARRAY_BUFFER, prevArrayBuf);
                    } catch (Throwable t) {
                        restoreErr = combineRestoreFailure(diag, "bindBuffer(restore)", primary, restoreErr, t);
                    }
                }
                if (prevVao != vaoId) {
                    try {
                        gl.bindVertexArray(prevVao);
                    } catch (Throwable t) {
                        restoreErr = combineRestoreFailure(diag, "bindVertexArray(restore)", primary, restoreErr, t);
                    }
                }
                if (primary == null && restoreErr != null) {
                    throw rethrowUnchecked(restoreErr);
                }
            }
        }

        /** Idempotently releases the allocated VBO and VAO and marks this sink closed. */
        @Override
        public void close() {
            if (closed) {
                return;
            }
            closed = true;
            int vbo = this.vboId;
            int vao = this.vaoId;
            this.vboId = 0;
            this.vaoId = 0;
            this.bufferAllocated = false;
            this.forceOrphan = false;
            this.writeOffsetBytes = 0;
            this.uploadScratch = null;
            Throwable firstErr = null;
            if (vbo != 0) {
                try {
                    gl.deleteBuffers(vbo);
                } catch (Throwable t) {
                    if (t instanceof VirtualMachineError) {
                        throw (VirtualMachineError) t;
                    }
                    firstErr = t;
                }
            }
            if (vao != 0) {
                try {
                    gl.deleteVertexArrays(vao);
                } catch (Throwable t) {
                    if (t instanceof VirtualMachineError) {
                        throw (VirtualMachineError) t;
                    }
                    if (firstErr != null) {
                        firstErr.addSuppressed(t);
                    } else {
                        firstErr = t;
                    }
                }
            }
            if (firstErr != null) {
                throw rethrowUnchecked(firstErr);
            }
        }

        /** Returns the allocated VAO name, or {@code 0} before the first flush or after {@link #close()}. */
        public int vaoId() {
            return vaoId;
        }

        /** Returns the allocated VBO name, or {@code 0} before the first flush or after {@link #close()}. */
        public int vboId() {
            return vboId;
        }

        /** Returns the current streaming ring VBO capacity in bytes. */
        public int ringCapacityBytes() {
            return capacityBytes;
        }

        /** Returns the current write cursor offset inside the streaming ring VBO in bytes. */
        public int writeOffsetBytes() {
            return writeOffsetBytes;
        }

        /** Returns the configured OpenGL primitive draw mode. */
        public int drawMode() {
            return drawMode;
        }

        /** Returns {@code true} after {@link #close()} has been called. */
        public boolean isClosed() {
            return closed;
        }

        /** Returns total non-empty {@link #flush} calls completed. */
        public long flushCount() {
            return flushCount;
        }

        /** Returns total {@link GlOps#drawArrays} calls issued. */
        public long drawCount() {
            return drawCount;
        }

        /** Returns cumulative vertices uploaded and drawn. */
        public long totalVertexCount() {
            return totalVertexCount;
        }

        /** Returns cumulative vertex bytes uploaded via {@link GlOps#bufferSubData}. */
        public long totalBytesUploaded() {
            return totalBytesUploaded;
        }

        /** Returns total {@link GlOps#bufferData} allocations (initial plus orphans). */
        public long bufferAllocations() {
            return bufferAllocations;
        }

        /** Returns total ring-buffer orphan reallocations after the initial allocation. */
        public long orphanCount() {
            return orphanCount;
        }

        /** Returns the most recently flushed {@link RenderKey}. */
        public long lastRenderKey() {
            return lastRenderKey;
        }

        /** Resets cumulative upload/draw counters without releasing GPU buffers. */
        public void resetStats() {
            flushCount = 0L;
            drawCount = 0L;
            totalVertexCount = 0L;
            totalBytesUploaded = 0L;
            bufferAllocations = 0L;
            orphanCount = 0L;
        }

        private void ensureObjectsAllocated() {
            if (vaoId != 0 && vboId != 0) {
                return;
            }
            int newVao = gl.genVertexArrays();
            if (newVao == 0) {
                throw new IllegalStateException("glGenVertexArrays returned 0");
            }
            int newVbo = 0;
            try {
                newVbo = gl.genBuffers();
                if (newVbo == 0) {
                    throw new IllegalStateException("glGenBuffers returned 0");
                }
            } catch (Throwable t) {
                try {
                    gl.deleteVertexArrays(newVao);
                } catch (Throwable delErr) {
                    if (delErr instanceof VirtualMachineError) {
                        throw (VirtualMachineError) delErr;
                    }
                    t.addSuppressed(delErr);
                }
                throw rethrowUnchecked(t);
            }
            this.vaoId = newVao;
            this.vboId = newVbo;
        }

        private ByteBuffer ensureUploadScratch(int requiredBytes) {
            if (uploadScratch == null || uploadScratch.capacity() < requiredBytes) {
                uploadScratch = ByteBuffer.allocateDirect(growCapacity(MIN_RING_CAPACITY_BYTES, requiredBytes))
                    .order(ByteOrder.nativeOrder());
            }
            return uploadScratch;
        }

        private ByteBuffer expandQuadsToTriangles(
            ByteBuffer src,
            int savedPos,
            int savedLim,
            int quadCount,
            int strideBytes,
            int uploadBytes
        ) {
            ByteBuffer dst = ensureUploadScratch(uploadBytes);
            dst.clear();
            int triRun = strideBytes * 3;
            int pairRun = strideBytes * 2;
            int quadBytes = strideBytes * DEFAULT_QUAD_VERTICES;
            if (src.hasArray()) {
                byte[] arr = src.array();
                int base = src.arrayOffset() + savedPos;
                for (int q = 0; q < quadCount; q++) {
                    int qOff = base + q * quadBytes;
                    dst.put(arr, qOff, triRun);
                    dst.put(arr, qOff, strideBytes);
                    dst.put(arr, qOff + pairRun, pairRun);
                }
            } else {
                for (int q = 0; q < quadCount; q++) {
                    int qOff = savedPos + q * quadBytes;
                    src.limit(savedLim);
                    src.position(qOff);
                    src.limit(qOff + triRun);
                    dst.put(src);
                    src.limit(savedLim);
                    src.position(qOff);
                    src.limit(qOff + strideBytes);
                    dst.put(src);
                    src.limit(savedLim);
                    src.position(qOff + pairRun);
                    src.limit(qOff + quadBytes);
                    dst.put(src);
                }
            }
            dst.flip();
            return dst;
        }

        private static int growCapacity(int current, int required) {
            int cap = current > 0 ? current : MIN_RING_CAPACITY_BYTES;
            while (cap < required) {
                if (cap >= (1 << 30)) {
                    return required;
                }
                cap <<= 1;
            }
            return cap;
        }

        private static Class<?> loadClassOptional(String name, ClassLoader loader) {
            try {
                return Class.forName(name, false, loader);
            } catch (ClassNotFoundException | LinkageError e) {
                return null;
            }
        }

        private static MethodHandle findStaticPair(
            MethodHandles.Lookup lookup,
            Class<?> primary,
            String primaryName,
            Class<?> fallback,
            String fallbackName,
            MethodType type
        ) {
            MethodHandle mh = findStaticOptional(lookup, primary, primaryName, type);
            if (mh != null) {
                return mh;
            }
            return findStaticOptional(lookup, fallback, fallbackName, type);
        }

        private static MethodHandle findStaticOptional(
            MethodHandles.Lookup lookup,
            Class<?> owner,
            String name,
            MethodType type
        ) {
            if (owner == null) {
                return null;
            }
            try {
                return lookup.findStatic(owner, name, type);
            } catch (NoSuchMethodException | IllegalAccessException | LinkageError e) {
                return null;
            }
        }

        private static RuntimeException wrapGlFailure(HostDiagRing diag, String callName, Throwable t) {
            if (t instanceof Error) {
                throw (Error) t;
            }
            if (diag != null) {
                diag.warn("VESSEL_BATCHER_GL_FAILED", callName + " failed: " + t);
            }
            if (t instanceof RuntimeException) {
                return (RuntimeException) t;
            }
            return new IllegalStateException(callName + " failed", t);
        }

        private static Throwable combineRestoreFailure(
            HostDiagRing diag, String site, Throwable primary, Throwable firstRestore, Throwable t
        ) {
            if (t instanceof VirtualMachineError) {
                throw (VirtualMachineError) t;
            }
            if (diag != null) {
                diag.warn("VESSEL_BATCHER_GL_RESTORE_FAILED", site + " failed: " + t);
            }
            if (primary != null) {
                primary.addSuppressed(t);
                return firstRestore;
            }
            if (firstRestore != null) {
                firstRestore.addSuppressed(t);
                return firstRestore;
            }
            return t;
        }

        private static RuntimeException rethrowUnchecked(Throwable t) {
            if (t instanceof Error) {
                throw (Error) t;
            }
            if (t instanceof RuntimeException) {
                return (RuntimeException) t;
            }
            return new IllegalStateException("Unexpected StreamingVboFlushSink failure", t);
        }
    }

    /** Immutable snapshot of batcher throughput and flush counters. */
    public static final class BatchStats {
        private final long submittedQuads;
        private final long submittedDraws;
        private final long flushedDraws;
        private final long bytesStaged;
        private final long maxArenaBytes;
        private final long overlapFlushes;
        private final long scissorFlushes;
        private final long capacityFlushes;

        /** Creates an immutable batch stats snapshot. */
        public BatchStats(
            long submittedQuads,
            long submittedDraws,
            long flushedDraws,
            long bytesStaged,
            long maxArenaBytes,
            long overlapFlushes,
            long scissorFlushes,
            long capacityFlushes
        ) {
            this.submittedQuads = submittedQuads;
            this.submittedDraws = submittedDraws;
            this.flushedDraws = flushedDraws;
            this.bytesStaged = bytesStaged;
            this.maxArenaBytes = maxArenaBytes;
            this.overlapFlushes = overlapFlushes;
            this.scissorFlushes = scissorFlushes;
            this.capacityFlushes = capacityFlushes;
        }

        /** Total non-empty quads submitted. */
        public long submittedQuads() {
            return submittedQuads;
        }

        /** Total non-empty {@code begin()..end()} draw calls submitted. */
        public long submittedDraws() {
            return submittedDraws;
        }

        /** Total batched draw calls dispatched to {@link BatchFlushSink}. */
        public long flushedDraws() {
            return flushedDraws;
        }

        /** Percentage draw call reduction: {@code 100 * (submittedDraws - flushedDraws) / submittedDraws}. */
        public double drawCallReductionPct() {
            if (submittedDraws <= 0L) {
                return 0.0;
            }
            return 100.0 * (double) (submittedDraws - flushedDraws) / (double) submittedDraws;
        }

        /** Cumulative vertex bytes staged into the arena. */
        public long bytesStaged() {
            return bytesStaged;
        }

        /** High-water mark of direct staging arena capacity in bytes (never exceeds the configured cap). */
        public long maxArenaBytes() {
            return maxArenaBytes;
        }

        /** Number of flush events triggered by AABB overlap with a different {@link RenderKey}. */
        public long overlapFlushes() {
            return overlapFlushes;
        }

        /** Number of flush events triggered by a scissor rectangle change. */
        public long scissorFlushes() {
            return scissorFlushes;
        }

        /** Number of auto-flush events triggered because the arena reached its hard cap. */
        public long capacityFlushes() {
            return capacityFlushes;
        }

        @Override
        public boolean equals(Object o) {
            if (this == o) {
                return true;
            }
            if (!(o instanceof BatchStats)) {
                return false;
            }
            BatchStats other = (BatchStats) o;
            return submittedQuads == other.submittedQuads
                && submittedDraws == other.submittedDraws
                && flushedDraws == other.flushedDraws
                && bytesStaged == other.bytesStaged
                && maxArenaBytes == other.maxArenaBytes
                && overlapFlushes == other.overlapFlushes
                && scissorFlushes == other.scissorFlushes
                && capacityFlushes == other.capacityFlushes;
        }

        @Override
        public int hashCode() {
            return Objects.hash(
                Long.valueOf(submittedQuads),
                Long.valueOf(submittedDraws),
                Long.valueOf(flushedDraws),
                Long.valueOf(bytesStaged),
                Long.valueOf(maxArenaBytes),
                Long.valueOf(overlapFlushes),
                Long.valueOf(scissorFlushes),
                Long.valueOf(capacityFlushes)
            );
        }

        @Override
        public String toString() {
            return "BatchStats{submittedQuads=" + submittedQuads
                + ", submittedDraws=" + submittedDraws
                + ", flushedDraws=" + flushedDraws
                + ", reductionPct=" + String.format(Locale.ROOT, "%.2f", Double.valueOf(drawCallReductionPct()))
                + ", bytesStaged=" + bytesStaged
                + ", maxArenaBytes=" + maxArenaBytes
                + ", overlapFlushes=" + overlapFlushes
                + ", scissorFlushes=" + scissorFlushes
                + ", capacityFlushes=" + capacityFlushes
                + "}";
        }
    }

    private static final class Bucket {
        long renderKey;
        boolean opaqueDepthOrdered;
        boolean rawQuads;
        int quadCount;
        int vertexCount;
        int byteCount;
        int firstChunk = NO_CHUNK;
        int lastChunk = NO_CHUNK;
        int lastChunkUsed;
        boolean contiguous = true;
        boolean active;
        boolean hasBounds;
        boolean unbounded;
        float minX;
        float minY;
        float minZ;
        float maxX;
        float maxY;
        float maxZ;
        float[] fineAabbs;
        // -1 indicates fine tracking overflowed and overlap falls back to the coarse union AABB.
        int fineAabbCount;

        void activate(long key, boolean rawQuads) {
            this.renderKey = key;
            this.opaqueDepthOrdered = RenderKey.isOpaqueDepthOrdered(key);
            this.rawQuads = rawQuads;
            this.quadCount = 0;
            this.vertexCount = 0;
            this.byteCount = 0;
            this.firstChunk = NO_CHUNK;
            this.lastChunk = NO_CHUNK;
            this.lastChunkUsed = 0;
            this.contiguous = true;
            this.active = true;
            this.hasBounds = false;
            this.unbounded = false;
            this.fineAabbCount = 0;
        }

        void deactivate() {
            this.active = false;
            this.rawQuads = false;
            this.quadCount = 0;
            this.vertexCount = 0;
            this.byteCount = 0;
            this.firstChunk = NO_CHUNK;
            this.lastChunk = NO_CHUNK;
            this.lastChunkUsed = 0;
            this.contiguous = true;
            this.hasBounds = false;
            this.unbounded = false;
            this.fineAabbCount = 0;
        }

        void destroy() {
            deactivate();
            this.fineAabbs = null;
        }

        void addUnbounded() {
            this.unbounded = true;
            this.fineAabbCount = -1;
        }

        void addBounds(float x0, float y0, float z0, float x1, float y1, float z1) {
            if (this.unbounded) {
                return;
            }
            if (!this.hasBounds) {
                this.minX = x0;
                this.minY = y0;
                this.minZ = z0;
                this.maxX = x1;
                this.maxY = y1;
                this.maxZ = z1;
                this.hasBounds = true;
            } else {
                if (x0 < this.minX) {
                    this.minX = x0;
                }
                if (y0 < this.minY) {
                    this.minY = y0;
                }
                if (z0 < this.minZ) {
                    this.minZ = z0;
                }
                if (x1 > this.maxX) {
                    this.maxX = x1;
                }
                if (y1 > this.maxY) {
                    this.maxY = y1;
                }
                if (z1 > this.maxZ) {
                    this.maxZ = z1;
                }
            }
            int count = this.fineAabbCount;
            if (count < 0) {
                return;
            }
            if (count >= MAX_FINE_AABBS_PER_BUCKET) {
                this.fineAabbCount = -1;
                return;
            }
            int needed = (count + 1) * FLOATS_PER_AABB;
            if (this.fineAabbs == null) {
                this.fineAabbs = new float[INITIAL_FINE_AABB_CAPACITY * FLOATS_PER_AABB];
            } else if (needed > this.fineAabbs.length) {
                int nextCap = Math.min(
                    MAX_FINE_AABBS_PER_BUCKET * FLOATS_PER_AABB,
                    this.fineAabbs.length << 1
                );
                this.fineAabbs = Arrays.copyOf(this.fineAabbs, Math.max(nextCap, needed));
            }
            int base = count * FLOATS_PER_AABB;
            this.fineAabbs[base] = x0;
            this.fineAabbs[base + 1] = y0;
            this.fineAabbs[base + 2] = z0;
            this.fineAabbs[base + 3] = x1;
            this.fineAabbs[base + 4] = y1;
            this.fineAabbs[base + 5] = z1;
            this.fineAabbCount = count + 1;
        }

        boolean overlaps(
            boolean qUnbounded,
            boolean checkZ,
            float qx0,
            float qy0,
            float qz0,
            float qx1,
            float qy1,
            float qz1
        ) {
            if (this.quadCount == 0) {
                return false;
            }
            if (qUnbounded || this.unbounded) {
                return true;
            }
            if (!this.hasBounds) {
                return false;
            }
            if (!boxOverlaps(
                this.minX, this.minY, this.minZ, this.maxX, this.maxY, this.maxZ,
                qx0, qy0, qz0, qx1, qy1, qz1,
                checkZ
            )) {
                return false;
            }
            int count = this.fineAabbCount;
            if (count < 0) {
                return true;
            }
            float[] boxes = this.fineAabbs;
            for (int i = 0, lim = count * FLOATS_PER_AABB; i < lim; i += FLOATS_PER_AABB) {
                if (boxOverlaps(
                    boxes[i], boxes[i + 1], boxes[i + 2], boxes[i + 3], boxes[i + 4], boxes[i + 5],
                    qx0, qy0, qz0, qx1, qy1, qz1,
                    checkZ
                )) {
                    return true;
                }
            }
            return false;
        }

        boolean overlapsXY(Bucket other) {
            if (this.quadCount == 0 || other.quadCount == 0) {
                return false;
            }
            if (this.unbounded || other.unbounded) {
                return true;
            }
            if (!this.hasBounds || !other.hasBounds) {
                return false;
            }
            return boxOverlaps(
                this.minX, this.minY, 0f, this.maxX, this.maxY, 0f,
                other.minX, other.minY, 0f, other.maxX, other.maxY, 0f,
                false
            );
        }

        private static boolean boxOverlaps(
            float ax0, float ay0, float az0, float ax1, float ay1, float az1,
            float bx0, float by0, float bz0, float bx1, float by1, float bz1,
            boolean checkZ
        ) {
            if (!(ax0 < bx1 && bx0 < ax1 && ay0 < by1 && by0 < ay1)) {
                return false;
            }
            if (!checkZ) {
                return true;
            }
            // Compute separation in double to avoid float rounding loss or overflow.
            // NaN (including Inf - Inf) yields false on both comparisons and flushes conservatively.
            double gapA = (double) bz0 - (double) az1;
            double gapB = (double) az0 - (double) bz1;
            return !(gapA > (double) D24_EPSILON || gapB > (double) D24_EPSILON);
        }
    }

    private final BatchFlushSink sink;
    private final ByteOrder byteOrder;
    private final int chunkBytes;
    private final int initialArenaBytes;
    private final int maxArenaCap;

    private ByteBuffer arena;
    private ByteBuffer arenaReadView;
    private ByteBuffer arenaFlushView;
    private ByteBuffer flushScratch;
    private ByteBuffer scratchFlushView;
    private int totalChunks;
    private int nextFreshChunk;
    private int[] chunkNext;
    private int[] freeChunks;
    private int freeTop;

    private Bucket[] buckets;
    private int[] freeBuckets;
    private int freeBucketTop;
    private int[] activeList;
    private int activeCount;
    private int[] flushOrderScratch;

    private long[] keyTable;
    private int[] slotTable;
    private int mapUsed;
    private int mapTombstones;

    private int[] scissorStack;
    private int scissorDepth;
    private int currentScissorHash;

    private boolean inDraw;
    private long currentKey;
    private boolean currentKeyOpaqueDepth;
    private boolean currentDrawEmitted;
    private final ReentrantLock lifecycleLock = new ReentrantLock();
    private final AtomicInteger lifecycleState = new AtomicInteger(STATE_OPEN);
    private volatile boolean flushCancelled;
    private volatile boolean opActive;
    private volatile boolean flushing;
    private Thread flushingThread;
    volatile Runnable beforeFlushSinkHookForTest;
    volatile Runnable afterSinkHookForTest;
    volatile Runnable inReleaseHookForTest;

    private int totalPendingQuads;
    private int totalPendingBytes;

    private long submittedQuads;
    private long submittedDraws;
    private long flushedDraws;
    private long bytesStaged;
    private long maxArenaBytes;
    private long overlapFlushes;
    private long scissorFlushes;
    private long capacityFlushes;

    /**
     * Creates a batcher with default arena sizing (64 KiB initial, 16 MiB hard cap,
     * 4 KiB slab chunks, little-endian byte order).
     */
    public VesselImmediateBatcher(BatchFlushSink sink) {
        this(sink, DEFAULT_INITIAL_ARENA_BYTES, DEFAULT_MAX_ARENA_BYTES, DEFAULT_CHUNK_BYTES);
    }

    /**
     * Creates a batcher with the given initial and maximum arena capacity (at most 16 MiB)
     * and an automatically chosen power-of-two slab chunk size.
     */
    public VesselImmediateBatcher(BatchFlushSink sink, int initialArenaBytes, int maxArenaBytes) {
        this(sink, initialArenaBytes, maxArenaBytes, pickAutoChunkBytes(initialArenaBytes));
    }

    /**
     * Creates a batcher with explicit initial capacity, hard cap, and slab chunk size.
     *
     * @param sink              flush consumer (must not be {@code null}).
     * @param initialArenaBytes initial direct arena capacity in bytes (must be {@code >= MIN_CHUNK_BYTES}).
     * @param maxArenaBytes     maximum direct arena capacity in bytes ({@code [initialArenaBytes, 16 MiB]}).
     * @param chunkBytes        slab chunk size in bytes (power of two in {@code [64, initialArenaBytes]}).
     */
    public VesselImmediateBatcher(
        BatchFlushSink sink,
        int initialArenaBytes,
        int maxArenaBytes,
        int chunkBytes
    ) {
        this.sink = Objects.requireNonNull(sink, "sink");
        if (initialArenaBytes < MIN_CHUNK_BYTES) {
            throw new IllegalArgumentException(
                "initialArenaBytes must be >= " + MIN_CHUNK_BYTES + ", got " + initialArenaBytes
            );
        }
        if (maxArenaBytes < initialArenaBytes || maxArenaBytes > HARD_MAX_ARENA_BYTES) {
            throw new IllegalArgumentException(
                "maxArenaBytes must be in [" + initialArenaBytes + ", " + HARD_MAX_ARENA_BYTES
                    + "], got " + maxArenaBytes
            );
        }
        if (chunkBytes < MIN_CHUNK_BYTES || (chunkBytes & (chunkBytes - 1)) != 0 || chunkBytes > initialArenaBytes) {
            throw new IllegalArgumentException(
                "chunkBytes must be a power of two in [" + MIN_CHUNK_BYTES + ", "
                    + initialArenaBytes + "], got " + chunkBytes
            );
        }
        this.byteOrder = ByteOrder.LITTLE_ENDIAN;
        this.chunkBytes = chunkBytes;
        this.initialArenaBytes = (initialArenaBytes / chunkBytes) * chunkBytes;
        this.maxArenaCap = (maxArenaBytes / chunkBytes) * chunkBytes;
        if (this.initialArenaBytes <= 0 || this.maxArenaCap < this.initialArenaBytes) {
            throw new IllegalArgumentException(
                "Arena capacities must align to positive multiples of chunkBytes (" + chunkBytes + ")"
            );
        }

        this.totalChunks = this.initialArenaBytes / chunkBytes;
        this.arena = ByteBuffer.allocateDirect(this.initialArenaBytes).order(this.byteOrder);
        this.arenaReadView = this.arena.duplicate().order(this.byteOrder);
        this.arenaFlushView = this.arena.asReadOnlyBuffer().order(this.byteOrder);
        this.maxArenaBytes = (long) this.initialArenaBytes;
        this.chunkNext = new int[this.totalChunks];
        this.freeChunks = new int[this.totalChunks];
        Arrays.fill(this.chunkNext, NO_CHUNK);

        this.buckets = new Bucket[INITIAL_BUCKET_CAPACITY];
        this.freeBuckets = new int[INITIAL_BUCKET_CAPACITY];
        for (int i = 0; i < INITIAL_BUCKET_CAPACITY; i++) {
            this.buckets[i] = new Bucket();
            this.freeBuckets[i] = INITIAL_BUCKET_CAPACITY - 1 - i;
        }
        this.freeBucketTop = INITIAL_BUCKET_CAPACITY;
        this.activeList = new int[INITIAL_BUCKET_CAPACITY];
        this.flushOrderScratch = new int[INITIAL_BUCKET_CAPACITY];

        this.keyTable = new long[INITIAL_MAP_CAPACITY];
        this.slotTable = new int[INITIAL_MAP_CAPACITY];
        Arrays.fill(this.slotTable, SLOT_EMPTY);

        this.scissorStack = new int[INITIAL_SCISSOR_CAPACITY * 4];
        this.lifecycleState.set(STATE_OPEN);
    }

    private static int pickAutoChunkBytes(int initialArenaBytes) {
        if (initialArenaBytes < MIN_CHUNK_BYTES) {
            return MIN_CHUNK_BYTES;
        }
        int quarter = initialArenaBytes >>> 2;
        if (quarter < MIN_CHUNK_BYTES) {
            return MIN_CHUNK_BYTES;
        }
        int pow2 = Integer.highestOneBit(quarter);
        return Math.min(DEFAULT_CHUNK_BYTES, Math.max(MIN_CHUNK_BYTES, pow2));
    }

    /** Begins an immediate-mode draw group sharing {@code renderKey}. */
    public void begin(long renderKey) {
        checkOpenFast();
        lifecycleLock.lock();
        try {
            checkUsableLocked();
            if (inDraw) {
                throw new IllegalStateException("Nested begin() call without matching end()");
            }
            inDraw = true;
            currentKey = renderKey;
            currentKeyOpaqueDepth = RenderKey.isOpaqueDepthOrdered(renderKey);
            currentDrawEmitted = false;
        } finally {
            unlockLifecycleLocked();
        }
    }

    /** Ends the active {@link #begin(long)} draw group. */
    public void end() {
        checkOpenFast();
        lifecycleLock.lock();
        try {
            checkUsableLocked();
            if (!inDraw) {
                throw new IllegalStateException("end() called without matching begin()");
            }
            inDraw = false;
            currentDrawEmitted = false;
        } finally {
            unlockLifecycleLocked();
        }
    }

    /** Emits an unbounded 4-vertex quad from {@code verts[0 .. byteLen)}. Conservatively flushes other keys. */
    public void emitQuad(byte[] verts, int byteLen) {
        emitQuadBytesInternal(verts, 0, byteLen, DEFAULT_QUAD_VERTICES, true, 0f, 0f, 0f, 0f, 0f, 0f);
    }

    /** Emits an unbounded 4-vertex quad from {@code verts[off .. off + byteLen)}. */
    public void emitQuad(byte[] verts, int off, int byteLen) {
        emitQuadBytesInternal(verts, off, byteLen, DEFAULT_QUAD_VERTICES, true, 0f, 0f, 0f, 0f, 0f, 0f);
    }

    /** Emits a 4-vertex 2D-bounded quad ({@code z = 0}) from {@code verts[0 .. byteLen)}. */
    public void emitQuad(byte[] verts, int byteLen, float minX, float minY, float maxX, float maxY) {
        emitQuadBytesInternal(verts, 0, byteLen, DEFAULT_QUAD_VERTICES, false, minX, minY, 0f, maxX, maxY, 0f);
    }

    /** Emits a 4-vertex 2D-bounded quad ({@code z = 0}) from {@code verts[off .. off + byteLen)}. */
    public void emitQuad(byte[] verts, int off, int byteLen, float minX, float minY, float maxX, float maxY) {
        emitQuadBytesInternal(verts, off, byteLen, DEFAULT_QUAD_VERTICES, false, minX, minY, 0f, maxX, maxY, 0f);
    }

    /** Emits a 4-vertex 3D-bounded quad from {@code verts[off .. off + byteLen)}. */
    public void emitQuad(
        byte[] verts,
        int off,
        int byteLen,
        float minX,
        float minY,
        float minZ,
        float maxX,
        float maxY,
        float maxZ
    ) {
        emitQuadBytesInternal(
            verts, off, byteLen, DEFAULT_QUAD_VERTICES, false, minX, minY, minZ, maxX, maxY, maxZ
        );
    }

    /** Emits a 3D-bounded quad with an explicit {@code vertexCount} from {@code verts[off .. off + byteLen)}. */
    public void emitQuad(
        byte[] verts,
        int off,
        int byteLen,
        int vertexCount,
        float minX,
        float minY,
        float minZ,
        float maxX,
        float maxY,
        float maxZ
    ) {
        emitQuadBytesInternal(verts, off, byteLen, vertexCount, false, minX, minY, minZ, maxX, maxY, maxZ);
    }

    /**
     * Emits an unbounded 4-vertex quad from {@code verts} starting at index {@code 0}.
     * {@code byteLen} is specified in bytes and must be a multiple of 4.
     */
    public void emitQuad(float[] verts, int byteLen) {
        emitQuadFloatsInternal(verts, 0, byteLen, DEFAULT_QUAD_VERTICES, true, 0f, 0f, 0f, 0f, 0f, 0f);
    }

    /**
     * Emits an unbounded 4-vertex quad from {@code verts} starting at {@code floatOff}.
     * {@code byteLen} is specified in bytes and must be a multiple of 4.
     */
    public void emitQuad(float[] verts, int floatOff, int byteLen) {
        emitQuadFloatsInternal(verts, floatOff, byteLen, DEFAULT_QUAD_VERTICES, true, 0f, 0f, 0f, 0f, 0f, 0f);
    }

    /**
     * Emits a 4-vertex 2D-bounded quad ({@code z = 0}) from {@code verts} starting at {@code 0}.
     * {@code byteLen} is specified in bytes and must be a multiple of 4.
     */
    public void emitQuad(float[] verts, int byteLen, float minX, float minY, float maxX, float maxY) {
        emitQuadFloatsInternal(verts, 0, byteLen, DEFAULT_QUAD_VERTICES, false, minX, minY, 0f, maxX, maxY, 0f);
    }

    /**
     * Emits a 4-vertex 2D-bounded quad ({@code z = 0}) from {@code verts} starting at {@code floatOff}.
     * {@code byteLen} is specified in bytes and must be a multiple of 4.
     */
    public void emitQuad(float[] verts, int floatOff, int byteLen, float minX, float minY, float maxX, float maxY) {
        emitQuadFloatsInternal(verts, floatOff, byteLen, DEFAULT_QUAD_VERTICES, false, minX, minY, 0f, maxX, maxY, 0f);
    }

    /**
     * Emits a 4-vertex 3D-bounded quad from {@code verts} starting at {@code floatOff}.
     * {@code byteLen} is specified in bytes and must be a multiple of 4.
     */
    public void emitQuad(
        float[] verts,
        int floatOff,
        int byteLen,
        float minX,
        float minY,
        float minZ,
        float maxX,
        float maxY,
        float maxZ
    ) {
        emitQuadFloatsInternal(
            verts, floatOff, byteLen, DEFAULT_QUAD_VERTICES, false, minX, minY, minZ, maxX, maxY, maxZ
        );
    }

    /**
     * Emits a 3D-bounded quad with an explicit {@code vertexCount} from {@code verts}
     * starting at {@code floatOff}. {@code byteLen} is specified in bytes and must be a multiple of 4.
     */
    public void emitQuad(
        float[] verts,
        int floatOff,
        int byteLen,
        int vertexCount,
        float minX,
        float minY,
        float minZ,
        float maxX,
        float maxY,
        float maxZ
    ) {
        emitQuadFloatsInternal(verts, floatOff, byteLen, vertexCount, false, minX, minY, minZ, maxX, maxY, maxZ);
    }

    /**
     * Pushes a scissor rectangle (intersected with the active parent scissor if present).
     * Flushes all pending batches immediately when the effective scissor state changes.
     */
    public void pushScissor(int x, int y, int w, int h) {
        beginOperationLocked();
        try {
            if (w < 0 || h < 0) {
                throw new IllegalArgumentException("Scissor dimensions must be >= 0, got " + w + "x" + h);
            }
            int ex = x;
            int ey = y;
            int ew = w;
            int eh = h;
            boolean changed;
            if (scissorDepth == 0) {
                changed = true;
            } else {
                int base = (scissorDepth - 1) * 4;
                int px = scissorStack[base];
                int py = scissorStack[base + 1];
                int pw = scissorStack[base + 2];
                int ph = scissorStack[base + 3];
                long x0 = Math.max((long) px, (long) x);
                long y0 = Math.max((long) py, (long) y);
                long x1 = Math.min((long) px + (long) pw, (long) x + (long) w);
                long y1 = Math.min((long) py + (long) ph, (long) y + (long) h);
                ex = (int) x0;
                ey = (int) y0;
                ew = x1 > x0 ? (int) (x1 - x0) : 0;
                eh = y1 > y0 ? (int) (y1 - y0) : 0;
                changed = ex != px || ey != py || ew != pw || eh != ph;
            }
            if (changed && activeCount > 0) {
                flushAllInternal();
                scissorFlushes++;
                if (isFlushStopped()) {
                    throw stoppedException();
                }
            }
            int needed = (scissorDepth + 1) * 4;
            if (needed > scissorStack.length) {
                scissorStack = Arrays.copyOf(scissorStack, scissorStack.length << 1);
            }
            int top = scissorDepth * 4;
            scissorStack[top] = ex;
            scissorStack[top + 1] = ey;
            scissorStack[top + 2] = ew;
            scissorStack[top + 3] = eh;
            scissorDepth++;
            currentScissorHash = computeScissorHash(ex, ey, ew, eh);
        } finally {
            finishOperationLocked();
        }
    }

    /**
     * Pops the active scissor rectangle. Flushes all pending batches immediately when the
     * effective scissor state changes.
     */
    public void popScissor() {
        beginOperationLocked();
        try {
            if (scissorDepth == 0) {
                throw new IllegalStateException("popScissor() called with empty scissor stack");
            }
            boolean changed;
            if (scissorDepth == 1) {
                changed = true;
            } else {
                int curBase = (scissorDepth - 1) * 4;
                int prevBase = (scissorDepth - 2) * 4;
                changed = scissorStack[curBase] != scissorStack[prevBase]
                    || scissorStack[curBase + 1] != scissorStack[prevBase + 1]
                    || scissorStack[curBase + 2] != scissorStack[prevBase + 2]
                    || scissorStack[curBase + 3] != scissorStack[prevBase + 3];
            }
            if (changed && activeCount > 0) {
                flushAllInternal();
                scissorFlushes++;
                if (isFlushStopped()) {
                    throw stoppedException();
                }
            }
            scissorDepth--;
            if (scissorDepth == 0) {
                currentScissorHash = 0;
            } else {
                int base = (scissorDepth - 1) * 4;
                currentScissorHash = computeScissorHash(
                    scissorStack[base], scissorStack[base + 1], scissorStack[base + 2], scissorStack[base + 3]
                );
            }
        } finally {
            finishOperationLocked();
        }
    }

    /** Returns the current scissor stack depth. */
    public int scissorDepth() {
        lifecycleLock.lock();
        try {
            return scissorDepth;
        } finally {
            unlockLifecycleLocked();
        }
    }

    /** Returns {@code true} when at least one scissor rectangle is active. */
    public boolean hasScissor() {
        lifecycleLock.lock();
        try {
            return scissorDepth > 0;
        } finally {
            unlockLifecycleLocked();
        }
    }

    /** Returns the 16-bit hash of the active effective scissor rectangle, or {@code 0} when none is active. */
    public int currentScissorHash() {
        lifecycleLock.lock();
        try {
            return currentScissorHash;
        } finally {
            unlockLifecycleLocked();
        }
    }

    /** Returns the active scissor X coordinate, or {@code 0} when no scissor is active. */
    public int scissorX() {
        return scissorComponent(0);
    }

    /** Returns the active scissor Y coordinate, or {@code 0} when no scissor is active. */
    public int scissorY() {
        return scissorComponent(1);
    }

    /** Returns the active scissor width, or {@code 0} when no scissor is active. */
    public int scissorWidth() {
        return scissorComponent(2);
    }

    /** Returns the active scissor height, or {@code 0} when no scissor is active. */
    public int scissorHeight() {
        return scissorComponent(3);
    }

    private int scissorComponent(int offset) {
        lifecycleLock.lock();
        try {
            return scissorDepth == 0 ? 0 : scissorStack[(scissorDepth - 1) * 4 + offset];
        } finally {
            unlockLifecycleLocked();
        }
    }

    /**
     * Flushes all pending batches in ascending first-submission order.
     *
     * @return number of batches flushed.
     */
    public int flushAll() {
        beginOperationLocked();
        try {
            return flushAllInternal();
        } finally {
            finishOperationLocked();
        }
    }

    /**
     * Flushes only the pending batch matching {@code renderKey}, if present.
     * Safe under the pairwise-disjoint bucket invariant.
     *
     * @return {@code true} if a batch was flushed.
     */
    public boolean flushForKey(long renderKey) {
        beginOperationLocked();
        try {
            if (isFlushStopped()) {
                return false;
            }
            int bucketIdx = findBucketIndex(renderKey);
            if (bucketIdx < 0) {
                return false;
            }
            return flushBucket(bucketIdx);
        } finally {
            finishOperationLocked();
        }
    }

    /** Returns the number of currently pending distinct {@link RenderKey} batches. */
    public int pendingDrawCount() {
        lifecycleLock.lock();
        try {
            return lifecycleState.get() == STATE_DESTROYED ? 0 : activeCount;
        } finally {
            unlockLifecycleLocked();
        }
    }

    /** Returns the number of currently pending quads across all batches. */
    public int pendingQuadCount() {
        lifecycleLock.lock();
        try {
            return lifecycleState.get() == STATE_DESTROYED ? 0 : totalPendingQuads;
        } finally {
            unlockLifecycleLocked();
        }
    }

    /** Returns the total number of currently pending vertex bytes across all batches. */
    public int pendingByteCount() {
        lifecycleLock.lock();
        try {
            return lifecycleState.get() == STATE_DESTROYED ? 0 : totalPendingBytes;
        } finally {
            unlockLifecycleLocked();
        }
    }

    /** Returns the current allocated direct arena capacity in bytes, or {@code 0} after {@link #destroy()}. */
    public int arenaCapacityBytes() {
        lifecycleLock.lock();
        try {
            return arena == null ? 0 : arena.capacity();
        } finally {
            unlockLifecycleLocked();
        }
    }

    /** Returns the configured maximum direct arena cap in bytes (aligned to {@link #chunkBytes()}). */
    public int arenaCapBytes() {
        return maxArenaCap;
    }

    /** Returns the slab chunk size in bytes. */
    public int chunkBytes() {
        return chunkBytes;
    }

    /** Returns the byte order used for staged vertex buffers ({@link ByteOrder#LITTLE_ENDIAN}). */
    public ByteOrder byteOrder() {
        return byteOrder;
    }

    /**
     * Returns {@code true} once {@link #destroy()} has released the batcher's backing buffers
     * and bucket arrays. Returns {@code false} while a deferred {@link #destroy()} waits for
     * an active flush operation to finish.
     */
    public boolean isDestroyed() {
        return lifecycleState.get() == STATE_DESTROYED;
    }

    /**
     * Discards all pending un-flushed batches, closes any open {@link #begin(long)},
     * clears the scissor stack, and resets statistics while retaining allocated direct
     * buffers and bucket pools for zero-allocation reuse on subsequent frames.
     */
    public void reset() {
        checkOpenFast();
        lifecycleLock.lock();
        try {
            checkUsableLocked();
            for (int i = 0; i < activeCount; i++) {
                int idx = activeList[i];
                buckets[idx].deactivate();
                freeBuckets[freeBucketTop++] = idx;
            }
            activeCount = 0;
            Arrays.fill(slotTable, SLOT_EMPTY);
            mapUsed = 0;
            mapTombstones = 0;
            nextFreshChunk = 0;
            freeTop = 0;
            scissorDepth = 0;
            currentScissorHash = 0;
            inDraw = false;
            currentDrawEmitted = false;
            totalPendingQuads = 0;
            totalPendingBytes = 0;
            resetStatsLocked();
            maxArenaBytes = (long) arena.capacity();
        } finally {
            unlockLifecycleLocked();
        }
    }

    /** Resets cumulative statistics without discarding pending staged batches. */
    public void resetStats() {
        checkOpenFast();
        lifecycleLock.lock();
        try {
            checkUsableLocked();
            resetStatsLocked();
        } finally {
            unlockLifecycleLocked();
        }
    }

    private void resetStatsLocked() {
        submittedQuads = 0L;
        submittedDraws = 0L;
        flushedDraws = 0L;
        bytesStaged = 0L;
        overlapFlushes = 0L;
        scissorFlushes = 0L;
        capacityFlushes = 0L;
    }

    /**
     * Signals active and subsequent flushes to stop dispatching remaining queued batches
     * without releasing backing storage or forcing teardown on inner flush exit.
     *
     * <p>Lock-free so callers such as {@link VesselSuite} can cancel remaining dispatches
     * before clearing the attached sink while keeping final {@link #destroy()} at the
     * outermost operation exit.
     */
    void cancelPendingFlushes() {
        flushCancelled = true;
    }

    /** Returns {@code true} once {@link #cancelPendingFlushes()} or {@link #destroy()} has been requested. */
    boolean isFlushCancelled() {
        return flushCancelled || lifecycleState.get() != STATE_OPEN;
    }

    /**
     * Releases all references to direct vertex buffers, scratch buffers, and bucket arrays.
     * Idempotent once destroyed. Any subsequent mutating call throws {@link IllegalStateException}.
     *
     * <p>If called concurrently or re-entrantly while a flush or mutating operation is active,
     * marks destruction pending so new mutating calls are rejected immediately and remaining
     * queued batches are not dispatched, then throws {@link IllegalStateException} without
     * blocking. The active outer operation releases all pooled buckets and buffers automatically
     * when it exits, even if {@code destroy()} is never called again.
     */
    public void destroy() {
        // Publish the close request atomically before contending on lifecycleLock so an active
        // flush holding the lock inside releaseBucket stops before dispatching the next bucket.
        while (true) {
            int state = lifecycleState.get();
            if (state == STATE_DESTROYED) {
                return;
            }
            if (state == STATE_DESTROY_PENDING || lifecycleState.compareAndSet(STATE_OPEN, STATE_DESTROY_PENDING)) {
                break;
            }
        }
        while (true) {
            if (lifecycleState.get() == STATE_DESTROYED) {
                return;
            }
            if (opActive) {
                throw activeDestroyException();
            }
            if (lifecycleLock.tryLock()) {
                try {
                    if (lifecycleState.get() == STATE_DESTROYED) {
                        return;
                    }
                    if (opActive) {
                        throw activeDestroyException();
                    }
                    completeDestroyLocked();
                    return;
                } finally {
                    lifecycleLock.unlock();
                }
            }
            Thread.yield();
        }
    }

    private void completeDestroyLocked() {
        if (lifecycleState.get() == STATE_DESTROYED) {
            return;
        }
        if (buckets != null) {
            for (int i = 0; i < buckets.length; i++) {
                if (buckets[i] != null) {
                    buckets[i].destroy();
                    buckets[i] = null;
                }
            }
            buckets = null;
        }
        arena = null;
        arenaReadView = null;
        arenaFlushView = null;
        flushScratch = null;
        scratchFlushView = null;
        chunkNext = null;
        freeChunks = null;
        freeBuckets = null;
        activeList = null;
        flushOrderScratch = null;
        keyTable = null;
        slotTable = null;
        scissorStack = null;
        totalChunks = 0;
        nextFreshChunk = 0;
        freeTop = 0;
        freeBucketTop = 0;
        activeCount = 0;
        mapUsed = 0;
        mapTombstones = 0;
        scissorDepth = 0;
        currentScissorHash = 0;
        inDraw = false;
        currentDrawEmitted = false;
        totalPendingQuads = 0;
        totalPendingBytes = 0;
        flushCancelled = true;
        lifecycleState.set(STATE_DESTROYED);
    }

    /** Returns an immutable snapshot of current batcher statistics. */
    public BatchStats stats() {
        lifecycleLock.lock();
        try {
            return new BatchStats(
                submittedQuads,
                submittedDraws,
                flushedDraws,
                bytesStaged,
                maxArenaBytes,
                overlapFlushes,
                scissorFlushes,
                capacityFlushes
            );
        } finally {
            unlockLifecycleLocked();
        }
    }

    private void emitQuadBytesInternal(
        byte[] verts,
        int off,
        int byteLen,
        int vertexCount,
        boolean unbounded,
        float minX,
        float minY,
        float minZ,
        float maxX,
        float maxY,
        float maxZ
    ) {
        Objects.requireNonNull(verts, "verts");
        beginOperationLocked();
        try {
            if (!inDraw) {
                throw new IllegalStateException("emitQuad() called outside begin()/end()");
            }
            if (vertexCount < 0) {
                throw new IllegalArgumentException("vertexCount must be >= 0, got " + vertexCount);
            }
            if (off < 0 || byteLen < 0 || off > verts.length - byteLen) {
                throw new IndexOutOfBoundsException(
                    "off=" + off + ", byteLen=" + byteLen + ", arrayLen=" + verts.length
                );
            }
            if (byteLen == 0) {
                return;
            }
            if (byteLen > maxArenaCap) {
                throw new IllegalArgumentException(
                    "quad byteLen (" + byteLen + ") exceeds maxArenaBytes (" + maxArenaCap + ")"
                );
            }
            boolean rawQuads = vertexCount == DEFAULT_QUAD_VERTICES;
            Bucket target = prepareBucketForQuad(byteLen, rawQuads, unbounded, minX, minY, minZ, maxX, maxY, maxZ);
            writeBytes(target, verts, off, byteLen);
            recordQuad(target, byteLen, vertexCount, unbounded, minX, minY, minZ, maxX, maxY, maxZ);
        } finally {
            finishOperationLocked();
        }
    }

    private void emitQuadFloatsInternal(
        float[] verts,
        int floatOff,
        int byteLen,
        int vertexCount,
        boolean unbounded,
        float minX,
        float minY,
        float minZ,
        float maxX,
        float maxY,
        float maxZ
    ) {
        Objects.requireNonNull(verts, "verts");
        beginOperationLocked();
        try {
            if (!inDraw) {
                throw new IllegalStateException("emitQuad() called outside begin()/end()");
            }
            if (vertexCount < 0) {
                throw new IllegalArgumentException("vertexCount must be >= 0, got " + vertexCount);
            }
            if (byteLen < 0 || (byteLen & 3) != 0) {
                throw new IllegalArgumentException(
                    "byteLen for float[] must be a non-negative multiple of 4, got " + byteLen
                );
            }
            int floatCount = byteLen >>> 2;
            if (floatOff < 0 || floatCount > verts.length - floatOff) {
                throw new IndexOutOfBoundsException(
                    "floatOff=" + floatOff + ", floatCount=" + floatCount + ", arrayLen=" + verts.length
                );
            }
            if (byteLen == 0) {
                return;
            }
            if (byteLen > maxArenaCap) {
                throw new IllegalArgumentException(
                    "quad byteLen (" + byteLen + ") exceeds maxArenaBytes (" + maxArenaCap + ")"
                );
            }
            boolean rawQuads = vertexCount == DEFAULT_QUAD_VERTICES;
            Bucket target = prepareBucketForQuad(byteLen, rawQuads, unbounded, minX, minY, minZ, maxX, maxY, maxZ);
            writeFloats(target, verts, floatOff, floatCount);
            recordQuad(target, byteLen, vertexCount, unbounded, minX, minY, minZ, maxX, maxY, maxZ);
        } finally {
            finishOperationLocked();
        }
    }

    private Bucket prepareBucketForQuad(
        int byteLen,
        boolean rawQuads,
        boolean unbounded,
        float minX,
        float minY,
        float minZ,
        float maxX,
        float maxY,
        float maxZ
    ) {
        boolean effUnbounded = unbounded
            || Float.isNaN(minX) || Float.isNaN(minY) || Float.isNaN(minZ)
            || Float.isNaN(maxX) || Float.isNaN(maxY) || Float.isNaN(maxZ);
        float x0 = minX <= maxX ? minX : maxX;
        float x1 = minX <= maxX ? maxX : minX;
        float y0 = minY <= maxY ? minY : maxY;
        float y1 = minY <= maxY ? maxY : minY;
        float z0 = minZ <= maxZ ? minZ : maxZ;
        float z1 = minZ <= maxZ ? maxZ : minZ;

        // Flush every other pending bucket overlapping this quad in ascending submission order.
        if (activeCount > 0) {
            int flushCount = 0;
            int targetBucketIdx = -1;
            int firstFlushAfterTarget = -1;
            for (int i = 0; i < activeCount; i++) {
                int idx = activeList[i];
                Bucket b = buckets[idx];
                if (b.renderKey == currentKey) {
                    if (b.quadCount > 0 && b.rawQuads != rawQuads) {
                        // Split the bucket when switching between raw 4-vertex quads and explicit
                        // non-quad vertex counts so mixed submissions preserve their topology.
                        flushOrderScratch[flushCount++] = idx;
                    } else {
                        targetBucketIdx = idx;
                    }
                    continue;
                }
                boolean checkZ = currentKeyOpaqueDepth && b.opaqueDepthOrdered;
                if (b.overlaps(effUnbounded, checkZ, x0, y0, z0, x1, y1, z1)) {
                    if (targetBucketIdx >= 0 && firstFlushAfterTarget < 0) {
                        firstFlushAfterTarget = flushCount;
                    }
                    flushOrderScratch[flushCount++] = idx;
                }
            }
            if (flushCount > 0) {
                // If an opaque depth-ordered key has an earlier pending bucket whose XY bounds
                // overlap a later conflicting opaque bucket being flushed, flush the earlier target
                // bucket before it so draws stay in exact submission order (e.g. A1, B, A2).
                if (currentKeyOpaqueDepth && targetBucketIdx >= 0 && firstFlushAfterTarget >= 0) {
                    Bucket targetBucket = buckets[targetBucketIdx];
                    boolean targetOverlapsFlushed = false;
                    for (int i = firstFlushAfterTarget; i < flushCount; i++) {
                        Bucket fb = buckets[flushOrderScratch[i]];
                        if (fb.opaqueDepthOrdered && targetBucket.overlapsXY(fb)) {
                            targetOverlapsFlushed = true;
                            break;
                        }
                    }
                    if (targetOverlapsFlushed) {
                        System.arraycopy(
                            flushOrderScratch, firstFlushAfterTarget,
                            flushOrderScratch, firstFlushAfterTarget + 1,
                            flushCount - firstFlushAfterTarget
                        );
                        flushOrderScratch[firstFlushAfterTarget] = targetBucketIdx;
                        flushCount++;
                    }
                }
                boolean flushedOtherKeyOverlap = false;
                for (int i = 0; i < flushCount; i++) {
                    if (isFlushStopped()) {
                        if (flushedOtherKeyOverlap) {
                            overlapFlushes++;
                        }
                        throw stoppedException();
                    }
                    int idx = flushOrderScratch[i];
                    boolean isOtherKey = buckets[idx].renderKey != currentKey;
                    if (flushBucket(idx) && isOtherKey) {
                        flushedOtherKeyOverlap = true;
                    }
                    if (isFlushStopped()) {
                        if (flushedOtherKeyOverlap) {
                            overlapFlushes++;
                        }
                        throw stoppedException();
                    }
                }
                if (flushedOtherKeyOverlap) {
                    overlapFlushes++;
                }
            }
        }

        // Ensure enough slab chunks are available, growing geometrically up to maxArenaCap
        // and auto-flushing the oldest pending buckets before overflow.
        int targetIdx = findBucketIndex(currentKey);
        int neededChunks = computeNeededChunks(targetIdx, byteLen);
        boolean didCapacityFlush = false;
        while (freeChunkCount() < neededChunks) {
            if (arena.capacity() < maxArenaCap) {
                growArena(neededChunks - freeChunkCount());
            } else {
                if (activeCount == 0) {
                    throw new IllegalStateException(
                        "Insufficient arena capacity (" + maxArenaCap + ") for " + byteLen + " bytes"
                    );
                }
                if (isFlushStopped()) {
                    if (didCapacityFlush) {
                        capacityFlushes++;
                    }
                    throw stoppedException();
                }
                if (flushBucket(activeList[0])) {
                    didCapacityFlush = true;
                }
                if (isFlushStopped()) {
                    if (didCapacityFlush) {
                        capacityFlushes++;
                    }
                    throw stoppedException();
                }
                targetIdx = findBucketIndex(currentKey);
                neededChunks = computeNeededChunks(targetIdx, byteLen);
            }
        }
        if (didCapacityFlush) {
            capacityFlushes++;
        }
        if (targetIdx < 0) {
            targetIdx = allocateBucket(currentKey, rawQuads);
        }
        return buckets[targetIdx];
    }

    private int computeNeededChunks(int targetIdx, int byteLen) {
        int tailAvail = 0;
        if (targetIdx >= 0) {
            Bucket b = buckets[targetIdx];
            if (b.lastChunk != NO_CHUNK) {
                tailAvail = chunkBytes - b.lastChunkUsed;
            }
        }
        int extra = byteLen - tailAvail;
        if (extra <= 0) {
            return 0;
        }
        return (extra + chunkBytes - 1) / chunkBytes;
    }

    private void recordQuad(
        Bucket target,
        int byteLen,
        int vertexCount,
        boolean unbounded,
        float minX,
        float minY,
        float minZ,
        float maxX,
        float maxY,
        float maxZ
    ) {
        boolean effUnbounded = unbounded
            || Float.isNaN(minX) || Float.isNaN(minY) || Float.isNaN(minZ)
            || Float.isNaN(maxX) || Float.isNaN(maxY) || Float.isNaN(maxZ);
        if (effUnbounded) {
            target.addUnbounded();
        } else {
            float x0 = minX <= maxX ? minX : maxX;
            float x1 = minX <= maxX ? maxX : minX;
            float y0 = minY <= maxY ? minY : maxY;
            float y1 = minY <= maxY ? maxY : minY;
            float z0 = minZ <= maxZ ? minZ : maxZ;
            float z1 = minZ <= maxZ ? maxZ : minZ;
            target.addBounds(x0, y0, z0, x1, y1, z1);
        }
        target.quadCount++;
        target.vertexCount += vertexCount;
        target.byteCount += byteLen;
        totalPendingQuads++;
        totalPendingBytes += byteLen;
        submittedQuads++;
        bytesStaged += (long) byteLen;
        if (!currentDrawEmitted) {
            currentDrawEmitted = true;
            submittedDraws++;
        }
    }

    private int flushAllInternal() {
        int count = activeCount;
        if (count == 0) {
            return 0;
        }
        System.arraycopy(activeList, 0, flushOrderScratch, 0, count);
        int flushed = 0;
        for (int i = 0; i < count; i++) {
            if (isFlushStopped()) {
                break;
            }
            if (flushBucket(flushOrderScratch[i])) {
                flushed++;
            } else if (isFlushStopped()) {
                break;
            }
        }
        return flushed;
    }

    private boolean flushBucket(int bucketIdx) {
        if (isFlushStopped()) {
            return false;
        }
        Bucket b = buckets[bucketIdx];
        if (!b.active || b.byteCount == 0) {
            if (b.active) {
                releaseBucket(bucketIdx);
            }
            return false;
        }
        ByteBuffer view;
        if (b.contiguous) {
            int start = b.firstChunk * chunkBytes;
            arenaFlushView.clear();
            arenaFlushView.limit(start + b.byteCount);
            arenaFlushView.position(start);
            view = arenaFlushView;
        } else {
            ensureFlushScratch(b.byteCount);
            flushScratch.clear();
            int chunk = b.firstChunk;
            while (chunk != NO_CHUNK) {
                int used = chunk == b.lastChunk ? b.lastChunkUsed : chunkBytes;
                int base = chunk * chunkBytes;
                arenaReadView.clear();
                arenaReadView.limit(base + used);
                arenaReadView.position(base);
                flushScratch.put(arenaReadView);
                chunk = chunkNext[chunk];
            }
            scratchFlushView.clear();
            scratchFlushView.limit(b.byteCount);
            scratchFlushView.position(0);
            view = scratchFlushView;
        }
        Runnable beforeFlushSink = this.beforeFlushSinkHookForTest;
        if (beforeFlushSink != null) {
            beforeFlushSink.run();
        }
        long key = b.renderKey;
        int vCount = b.vertexCount;
        int qCount = b.rawQuads ? b.quadCount : 0;
        flushingThread = Thread.currentThread();
        flushing = true;
        if (isFlushStopped()) {
            flushing = false;
            flushingThread = null;
            return false;
        }
        flushedDraws++;
        lifecycleLock.unlock();
        try {
            sink.flush(key, view, vCount, qCount);
            return true;
        } finally {
            try {
                Runnable afterSink = this.afterSinkHookForTest;
                if (afterSink != null) {
                    afterSink.run();
                }
            } finally {
                lifecycleLock.lock();
                flushing = false;
                flushingThread = null;
                releaseBucket(bucketIdx);
            }
        }
    }

    private void releaseBucket(int bucketIdx) {
        try {
            Runnable inRelease = this.inReleaseHookForTest;
            if (inRelease != null) {
                inRelease.run();
            }
        } finally {
            Bucket b = buckets[bucketIdx];
            removeKey(b.renderKey);
            int chunk = b.firstChunk;
            while (chunk != NO_CHUNK) {
                int next = chunkNext[chunk];
                chunkNext[chunk] = NO_CHUNK;
                freeChunks[freeTop++] = chunk;
                chunk = next;
            }
            totalPendingQuads -= b.quadCount;
            totalPendingBytes -= b.byteCount;
            b.deactivate();
            freeBuckets[freeBucketTop++] = bucketIdx;

            // Compact activeList preserving ascending first-submission order.
            for (int i = 0; i < activeCount; i++) {
                if (activeList[i] == bucketIdx) {
                    int tail = activeCount - 1 - i;
                    if (tail > 0) {
                        System.arraycopy(activeList, i + 1, activeList, i, tail);
                    }
                    activeCount--;
                    break;
                }
            }
            if (activeCount == 0) {
                nextFreshChunk = 0;
                freeTop = 0;
                if (mapTombstones > 0) {
                    Arrays.fill(slotTable, SLOT_EMPTY);
                    mapUsed = 0;
                    mapTombstones = 0;
                }
            }
        }
    }

    private int freeChunkCount() {
        return (totalChunks - nextFreshChunk) + freeTop;
    }

    private int allocChunk() {
        int chunk;
        if (freeTop > 0) {
            chunk = freeChunks[--freeTop];
        } else {
            chunk = nextFreshChunk++;
        }
        chunkNext[chunk] = NO_CHUNK;
        return chunk;
    }

    private void appendChunk(Bucket b, int chunk) {
        if (b.firstChunk == NO_CHUNK) {
            b.firstChunk = chunk;
            b.contiguous = true;
        } else {
            chunkNext[b.lastChunk] = chunk;
            if (chunk != b.lastChunk + 1) {
                b.contiguous = false;
            }
        }
        b.lastChunk = chunk;
        b.lastChunkUsed = 0;
    }

    private void writeBytes(Bucket b, byte[] src, int srcOff, int byteLen) {
        int remaining = byteLen;
        int pos = srcOff;
        while (remaining > 0) {
            if (b.lastChunk == NO_CHUNK || b.lastChunkUsed == chunkBytes) {
                appendChunk(b, allocChunk());
            }
            int space = chunkBytes - b.lastChunkUsed;
            int take = Math.min(space, remaining);
            arena.clear();
            arena.position(b.lastChunk * chunkBytes + b.lastChunkUsed);
            arena.put(src, pos, take);
            b.lastChunkUsed += take;
            pos += take;
            remaining -= take;
        }
    }

    private void writeFloats(Bucket b, float[] src, int floatOff, int floatCount) {
        int remaining = floatCount;
        int pos = floatOff;
        while (remaining > 0) {
            if (b.lastChunk == NO_CHUNK || b.lastChunkUsed == chunkBytes) {
                appendChunk(b, allocChunk());
            }
            int space = chunkBytes - b.lastChunkUsed;
            if (space >= 4) {
                int take = Math.min(space >>> 2, remaining);
                arena.clear();
                arena.position(b.lastChunk * chunkBytes + b.lastChunkUsed);
                for (int i = 0; i < take; i++) {
                    arena.putFloat(src[pos++]);
                }
                b.lastChunkUsed += take << 2;
                remaining -= take;
            } else {
                int bits = Float.floatToRawIntBits(src[pos++]);
                for (int byteIdx = 0; byteIdx < 4; byteIdx++) {
                    if (b.lastChunkUsed == chunkBytes) {
                        appendChunk(b, allocChunk());
                    }
                    int shift = byteOrder == ByteOrder.LITTLE_ENDIAN ? (byteIdx * 8) : ((3 - byteIdx) * 8);
                    arena.put(b.lastChunk * chunkBytes + b.lastChunkUsed, (byte) (bits >>> shift));
                    b.lastChunkUsed++;
                }
                remaining--;
            }
        }
    }

    private void growArena(int minExtraChunks) {
        long curCap = (long) arena.capacity();
        long neededBytes = curCap + (long) minExtraChunks * (long) chunkBytes;
        long nextCap = curCap;
        while (nextCap < neededBytes && nextCap < (long) maxArenaCap) {
            nextCap = Math.min((long) maxArenaCap, nextCap << 1);
        }
        int newCap = (int) ((nextCap / (long) chunkBytes) * (long) chunkBytes);
        ByteBuffer next = ByteBuffer.allocateDirect(newCap).order(byteOrder);
        int copyBytes = nextFreshChunk * chunkBytes;
        if (copyBytes > 0) {
            arenaReadView.clear();
            arenaReadView.limit(copyBytes);
            arenaReadView.position(0);
            next.put(arenaReadView);
        }
        arena = next;
        arenaReadView = next.duplicate().order(byteOrder);
        arenaFlushView = next.asReadOnlyBuffer().order(byteOrder);
        int newTotalChunks = newCap / chunkBytes;
        int oldTotal = chunkNext.length;
        chunkNext = Arrays.copyOf(chunkNext, newTotalChunks);
        Arrays.fill(chunkNext, oldTotal, newTotalChunks, NO_CHUNK);
        freeChunks = Arrays.copyOf(freeChunks, newTotalChunks);
        totalChunks = newTotalChunks;
        if ((long) newCap > maxArenaBytes) {
            maxArenaBytes = (long) newCap;
        }
    }

    private void ensureFlushScratch(int requiredBytes) {
        if (flushScratch != null && flushScratch.capacity() >= requiredBytes) {
            return;
        }
        long cap = flushScratch == null
            ? (long) Math.max(chunkBytes << 1, Math.min(initialArenaBytes, maxArenaCap))
            : (long) flushScratch.capacity();
        while (cap < (long) requiredBytes && cap < (long) maxArenaCap) {
            cap = Math.min((long) maxArenaCap, cap << 1);
        }
        int newCap = (int) Math.max((long) requiredBytes, Math.min(cap, (long) maxArenaCap));
        flushScratch = ByteBuffer.allocateDirect(newCap).order(byteOrder);
        scratchFlushView = flushScratch.asReadOnlyBuffer().order(byteOrder);
    }

    private int allocateBucket(long renderKey, boolean rawQuads) {
        if (freeBucketTop == 0) {
            int oldCap = buckets.length;
            int newCap = oldCap << 1;
            buckets = Arrays.copyOf(buckets, newCap);
            freeBuckets = Arrays.copyOf(freeBuckets, newCap);
            activeList = Arrays.copyOf(activeList, newCap);
            flushOrderScratch = Arrays.copyOf(flushOrderScratch, newCap);
            for (int i = oldCap; i < newCap; i++) {
                buckets[i] = new Bucket();
                freeBuckets[freeBucketTop++] = newCap - 1 - (i - oldCap);
            }
        }
        int idx = freeBuckets[--freeBucketTop];
        buckets[idx].activate(renderKey, rawQuads);
        activeList[activeCount++] = idx;
        putKey(renderKey, idx);
        return idx;
    }

    private int findBucketIndex(long key) {
        int mask = slotTable.length - 1;
        int pos = mixKey(key) & mask;
        while (true) {
            int slot = slotTable[pos];
            if (slot == SLOT_EMPTY) {
                return -1;
            }
            if (slot >= 0 && keyTable[pos] == key) {
                return slot;
            }
            pos = (pos + 1) & mask;
        }
    }

    private void putKey(long key, int bucketIdx) {
        if ((mapUsed + mapTombstones + 1) * 10 >= slotTable.length * 6) {
            int nextCap = mapUsed * 4 >= slotTable.length ? slotTable.length << 1 : slotTable.length;
            rehashMap(nextCap);
        }
        int mask = slotTable.length - 1;
        int pos = mixKey(key) & mask;
        int firstTombstone = -1;
        while (true) {
            int slot = slotTable[pos];
            if (slot == SLOT_EMPTY) {
                int dst = firstTombstone >= 0 ? firstTombstone : pos;
                if (firstTombstone >= 0) {
                    mapTombstones--;
                }
                keyTable[dst] = key;
                slotTable[dst] = bucketIdx;
                mapUsed++;
                return;
            }
            if (slot == SLOT_TOMBSTONE) {
                if (firstTombstone < 0) {
                    firstTombstone = pos;
                }
            } else if (keyTable[pos] == key) {
                slotTable[pos] = bucketIdx;
                return;
            }
            pos = (pos + 1) & mask;
        }
    }

    private void removeKey(long key) {
        int mask = slotTable.length - 1;
        int pos = mixKey(key) & mask;
        while (true) {
            int slot = slotTable[pos];
            if (slot == SLOT_EMPTY) {
                return;
            }
            if (slot >= 0 && keyTable[pos] == key) {
                slotTable[pos] = SLOT_TOMBSTONE;
                mapUsed--;
                mapTombstones++;
                return;
            }
            pos = (pos + 1) & mask;
        }
    }

    private void rehashMap(int newCap) {
        long[] oldKeys = keyTable;
        int[] oldSlots = slotTable;
        long[] newKeys = new long[newCap];
        int[] newSlots = new int[newCap];
        Arrays.fill(newSlots, SLOT_EMPTY);
        int mask = newCap - 1;
        for (int i = 0; i < oldSlots.length; i++) {
            int slot = oldSlots[i];
            if (slot >= 0) {
                long k = oldKeys[i];
                int pos = mixKey(k) & mask;
                while (newSlots[pos] != SLOT_EMPTY) {
                    pos = (pos + 1) & mask;
                }
                newKeys[pos] = k;
                newSlots[pos] = slot;
            }
        }
        keyTable = newKeys;
        slotTable = newSlots;
        mapTombstones = 0;
    }

    private static int mixKey(long k) {
        k ^= k >>> 33;
        k *= 0xFF51AFD7ED558CCDL;
        k ^= k >>> 33;
        return (int) k;
    }

    private static int computeScissorHash(int x, int y, int w, int h) {
        int v = 0x811C9DC5;
        v = (v ^ x) * 0x01000193;
        v = (v ^ y) * 0x01000193;
        v = (v ^ w) * 0x01000193;
        v = (v ^ h) * 0x01000193;
        v ^= v >>> 16;
        int masked = v & (int) RenderKey.SCISSOR_MASK;
        return masked == 0 ? 1 : masked;
    }

    private void beginOperationLocked() {
        checkOpenFast();
        lifecycleLock.lock();
        boolean entered = false;
        try {
            checkUsableLocked();
            opActive = true;
            entered = true;
        } finally {
            if (!entered) {
                unlockLifecycleLocked();
            }
        }
    }

    private void finishOperationLocked() {
        if (!lifecycleLock.isHeldByCurrentThread()) {
            return;
        }
        opActive = false;
        unlockLifecycleLocked();
    }

    private void unlockLifecycleLocked() {
        while (true) {
            try {
                if (!opActive && lifecycleState.get() == STATE_DESTROY_PENDING) {
                    completeDestroyLocked();
                }
            } finally {
                lifecycleLock.unlock();
            }
            if (lifecycleState.get() != STATE_DESTROY_PENDING || !lifecycleLock.tryLock()) {
                return;
            }
            if (opActive) {
                lifecycleLock.unlock();
                return;
            }
        }
    }

    private void checkOpenFast() {
        if (lifecycleState.get() != STATE_OPEN) {
            throw destroyedException();
        }
    }

    private boolean isFlushStopped() {
        return flushCancelled || lifecycleState.get() != STATE_OPEN;
    }

    private IllegalStateException stoppedException() {
        if (lifecycleState.get() != STATE_OPEN) {
            return destroyedException();
        }
        return new IllegalStateException("VesselImmediateBatcher flush was cancelled");
    }

    private IllegalStateException activeDestroyException() {
        return new IllegalStateException(
            flushing
                ? "Cannot destroy VesselImmediateBatcher during flush"
                : "Cannot destroy VesselImmediateBatcher while an operation is active"
        );
    }

    private void checkUsableLocked() {
        if (lifecycleState.get() != STATE_OPEN) {
            throw destroyedException();
        }
        if (opActive) {
            if (flushing) {
                if (flushingThread == Thread.currentThread()) {
                    throw new IllegalStateException("Re-entrant call during BatchFlushSink.flush");
                }
                throw new IllegalStateException("Concurrent call during BatchFlushSink.flush");
            }
            throw new IllegalStateException("Concurrent call on VesselImmediateBatcher");
        }
    }

    private static IllegalStateException destroyedException() {
        return new IllegalStateException("VesselImmediateBatcher has been destroyed");
    }

    boolean isDestroyPendingForTest() {
        return lifecycleState.get() == STATE_DESTROY_PENDING;
    }

    boolean hasBackingStorageForTest() {
        lifecycleLock.lock();
        try {
            return buckets != null
                || arena != null
                || arenaReadView != null
                || arenaFlushView != null
                || flushScratch != null
                || scratchFlushView != null
                || chunkNext != null
                || freeChunks != null
                || freeBuckets != null
                || activeList != null
                || flushOrderScratch != null
                || keyTable != null
                || slotTable != null
                || scissorStack != null;
        } finally {
            unlockLifecycleLocked();
        }
    }
}