package com.marrow.hostcore;

import java.lang.invoke.MethodHandle;
import java.lang.invoke.MethodHandles;
import java.lang.invoke.MethodType;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.FloatBuffer;
import java.nio.IntBuffer;
import java.util.Arrays;

/**
 * Standalone JVM-side GPU terrain region and Multi-Draw Indirect / BaseVertex
 * render driver for Vessel across Minecraft {@code 1.7.10}, {@code 1.21.1}, and
 * {@code 26.1.2}.
 *
 * <p>Consumes the packed 20-byte little-endian {@code FastTerrainVertex} format,
 * 28 {@code (pass, facing)} bucket slices, and 36-bit symmetric CaveGraph
 * visibility masks emitted by {@code packages/engine/chunk/fast_mesher.blood}.
 *
 * <p>Pure Java 8 with zero compile-time OpenGL, Minecraft, or external loader
 * imports. All OpenGL calls resolve once through reflective {@link MethodHandle}
 * bindings in {@link Lwjgl3TerrainGl} and {@link Lwjgl2TerrainGl}. Methods that
 * touch OpenGL must be invoked on the active OpenGL context thread.
 */
public final class VesselChunkRenderDriver {

    // -----------------------------------------------------------------------
    // Vertex layout, passes, faces, and CaveGraph constants (fast_mesher.blood)
    // -----------------------------------------------------------------------

    /** Exact byte size of one packed little-endian {@code FastTerrainVertex}. */
    public static final int VERTEX_BYTES = 20;

    /** Number of vertices per terrain quad. */
    public static final int VERTS_PER_QUAD = 4;

    /** Number of triangle indices per terrain quad ({@code 0,1,2, 0,2,3}). */
    public static final int INDICES_PER_QUAD = 6;

    /** Exact byte size of one emitted quad ({@code 4 * 20 = 80} bytes). */
    public static final int QUAD_BYTES = VERTEX_BYTES * VERTS_PER_QUAD;

    /** Byte size of one unsigned 16-bit per-vertex {@code mc_Entity} sidecar element. */
    public static final int MC_ENTITY_ELEMENT_BYTES = 2;

    /** Default {@code mc_Entity} ID when no sidecar VBO is attached ({@code 0 -> 0.0f}). */
    public static final int DEFAULT_MC_ENTITY = 0;

    /** Render pass 0: opaque solid terrain. */
    public static final int PASS_SOLID = 0;

    /** Render pass 1: mipmapped alpha-tested cutout terrain. */
    public static final int PASS_CUTOUT_MIPPED = 1;

    /** Render pass 2: non-mipmapped alpha-tested cutout terrain. */
    public static final int PASS_CUTOUT = 2;

    /** Render pass 3: alpha-blended translucent terrain. */
    public static final int PASS_TRANSLUCENT = 3;

    /** Total number of terrain render passes. */
    public static final int PASS_COUNT = 4;

    /** Canonical outward face 0: downward ({@code -Y}). */
    public static final int FACE_DOWN = 0;

    /** Canonical outward face 1: upward ({@code +Y}). */
    public static final int FACE_UP = 1;

    /** Canonical outward face 2: north ({@code -Z}). */
    public static final int FACE_NORTH = 2;

    /** Canonical outward face 3: south ({@code +Z}). */
    public static final int FACE_SOUTH = 3;

    /** Canonical outward face 4: west ({@code -X}). */
    public static final int FACE_WEST = 4;

    /** Canonical outward face 5: east ({@code +X}). */
    public static final int FACE_EAST = 5;

    /** Number of canonical cardinal faces. */
    public static final int FACE_COUNT = 6;

    /** Bucket slot {@code 6} for unculled non-axis-aligned quads (never backface-culled). */
    public static final int FACE_UNASSIGNED = 6;

    /** Number of facing buckets per pass ({@code 6} cardinal faces plus {@link #FACE_UNASSIGNED}). */
    public static final int BUCKETS_PER_PASS = FACE_COUNT + 1;

    /** Total number of {@code (pass, facing)} buckets per section ({@code 4 * 7 = 28}). */
    public static final int BUCKET_COUNT = PASS_COUNT * BUCKETS_PER_PASS;

    /** Legacy {@code (pass, facing)} bucket count ({@code 4 * 6 = 24}) accepted and expanded on upload. */
    public static final int LEGACY_BUCKET_COUNT_24 = PASS_COUNT * FACE_COUNT;

    /** 7-bit facing mask covering all 6 cardinal faces plus {@link #FACE_UNASSIGNED} ({@code 0x7F}). */
    public static final int ALL_BUCKET_FACE_MASK = 0x7F;

    /** Bitmask for {@link #FACE_UNASSIGNED} ({@code 1 << 6 = 0x40}). */
    private static final int FACE_BIT_UNASSIGNED = 1 << FACE_UNASSIGNED;

    /** 36-bit CaveGraph visibility mask with all {@code 6 x 6} face pairs open. */
    public static final long CAVE_VIS_ALL = 0x0000_000F_FFFF_FFFFL;

    /** 36-bit CaveGraph visibility mask with all {@code 6 x 6} face pairs sealed. */
    public static final long CAVE_VIS_NONE = 0L;

    /** Alpha test cutoff for {@link #PASS_SOLID}. */
    public static final float ALPHA_CUTOFF_SOLID = 0.0f;

    /** Alpha test cutoff for {@link #PASS_CUTOUT_MIPPED}. */
    public static final float ALPHA_CUTOFF_CUTOUT_MIPPED =
            ShaderGbufferBridge.DEFAULT_ALPHA_TEST_REF_CUTOUT_MIPPED;

    /** Alpha test cutoff for {@link #PASS_CUTOUT}. */
    public static final float ALPHA_CUTOFF_CUTOUT =
            ShaderGbufferBridge.DEFAULT_ALPHA_TEST_REF_CUTOUT;

    /** Alpha test cutoff for {@link #PASS_TRANSLUCENT}. */
    public static final float ALPHA_CUTOFF_TRANSLUCENT = 0.0f;

    // -----------------------------------------------------------------------
    // Region geometry, EBO/VBO arena limits, and indirect command sizing
    // -----------------------------------------------------------------------

    /** Edge length of one chunk section in blocks. */
    public static final int SECTION_BLOCKS = 16;

    /** Log2 of region width in sections ({@code 8} sections = {@code 128} blocks). */
    public static final int REGION_SHIFT_X = 3;

    /** Log2 of region height in sections ({@code 4} sections = {@code 64} blocks). */
    public static final int REGION_SHIFT_Y = 2;

    /** Log2 of region depth in sections ({@code 8} sections = {@code 128} blocks). */
    public static final int REGION_SHIFT_Z = 3;

    /** Region width in sections ({@code 8}). */
    public static final int REGION_DIM_X = 1 << REGION_SHIFT_X;

    /** Region height in sections ({@code 4}). */
    public static final int REGION_DIM_Y = 1 << REGION_SHIFT_Y;

    /** Region depth in sections ({@code 8}). */
    public static final int REGION_DIM_Z = 1 << REGION_SHIFT_Z;

    /** Region width in blocks ({@code 128}). */
    public static final int REGION_BLOCKS_X = REGION_DIM_X * SECTION_BLOCKS;

    /** Region height in blocks ({@code 64}). */
    public static final int REGION_BLOCKS_Y = REGION_DIM_Y * SECTION_BLOCKS;

    /** Region depth in blocks ({@code 128}). */
    public static final int REGION_BLOCKS_Z = REGION_DIM_Z * SECTION_BLOCKS;

    /** Number of {@code 16x16x16} sections packed into one {@code 8x4x8} region ({@code 256}). */
    public static final int REGION_SECTION_COUNT = REGION_DIM_X * REGION_DIM_Y * REGION_DIM_Z;

    /** Default initial vertex capacity of a newly allocated region VBO ({@code 320 KiB}). */
    public static final int DEFAULT_INITIAL_REGION_VERTICES = 16_384;

    /** Minimum configurable initial vertex capacity of a region VBO (aligned to 1 quad). */
    public static final int MIN_INITIAL_REGION_VERTICES = 64;

    /** Default maximum unload-generation tombstones retained per dimension for stale-job rejection. */
    public static final int DEFAULT_MAX_UNLOAD_TOMBSTONES = 65_536;

    /** Maximum vertex capacity of a single region VBO ({@code 2,097,152} vertices = {@code 40 MiB}). */
    public static final int MAX_REGION_VERTICES = 2_097_152;

    /** Maximum quad capacity of a single region VBO ({@code 524,288} quads). */
    public static final int MAX_REGION_QUADS = MAX_REGION_VERTICES / VERTS_PER_QUAD;

    /** Maximum quad count encoded with {@code GL_UNSIGNED_SHORT} in the shared quad EBO. */
    public static final int MAX_U16_QUADS = 16_383;

    /** Initial quad capacity allocated when creating the shared quad EBO. */
    public static final int INITIAL_EBO_QUADS = 1_024;

    /** Default external fragmentation ratio above which compaction runs ({@code 0.35}). */
    public static final float COMPACTION_FRAGMENTATION_THRESHOLD = 0.35f;

    /** Exact byte size of one OpenGL {@code DrawElementsIndirectCommand} ({@code 5 x u32}). */
    public static final int INDIRECT_COMMAND_BYTES = 20;

    /** Number of draw commands held in the reusable indirect command buffer. */
    public static final int MAX_INDIRECT_COMMANDS = 4_096;

    /** Texture unit for the terrain block atlas sampler ({@code u_BlockAtlas}). */
    public static final int TEX_UNIT_BLOCK_ATLAS = 0;

    /** Texture unit for the vanilla {@code 16x16} lightmap sampler ({@code u_Lightmap}). */
    public static final int TEX_UNIT_LIGHTMAP = 2;

    /** Spherical fog distance shape ({@code length(camRel)}). */
    public static final int FOG_SHAPE_SPHERICAL = 0;

    /** Cylindrical fog distance shape ({@code max(length(camRel.xz), abs(camRel.y))}). */
    public static final int FOG_SHAPE_CYLINDRICAL = 1;

    // -----------------------------------------------------------------------
    // OpenGL constants (zero compile-time org.lwjgl.* dependency)
    // -----------------------------------------------------------------------

    /** {@code GL_FALSE}. */
    public static final int GL_FALSE = 0;

    /** {@code GL_TRUE}. */
    public static final int GL_TRUE = 1;

    /** {@code GL_TRIANGLES}. */
    public static final int GL_TRIANGLES = 0x0004;

    /** {@code GL_TEXTURE_2D}. */
    public static final int GL_TEXTURE_2D = ShaderGbufferBridge.GL_TEXTURE_2D;

    /** {@code GL_UNSIGNED_BYTE}. */
    public static final int GL_UNSIGNED_BYTE = 0x1401;

    /** {@code GL_UNSIGNED_SHORT}. */
    public static final int GL_UNSIGNED_SHORT = 0x1403;

    /** {@code GL_UNSIGNED_INT}. */
    public static final int GL_UNSIGNED_INT = 0x1405;

    /** {@code GL_TEXTURE_BINDING_2D}. */
    public static final int GL_TEXTURE_BINDING_2D = 0x8069;

    /** {@code GL_TEXTURE0}. */
    public static final int GL_TEXTURE0 = ShaderGbufferBridge.GL_TEXTURE0;

    /** {@code GL_ACTIVE_TEXTURE}. */
    public static final int GL_ACTIVE_TEXTURE = 0x84E0;

    /** {@code GL_VERTEX_ARRAY_BINDING}. */
    public static final int GL_VERTEX_ARRAY_BINDING = 0x85B5;

    /** {@code GL_ARRAY_BUFFER}. */
    public static final int GL_ARRAY_BUFFER = 0x8892;

    /** {@code GL_ELEMENT_ARRAY_BUFFER}. */
    public static final int GL_ELEMENT_ARRAY_BUFFER = 0x8893;

    /** {@code GL_ARRAY_BUFFER_BINDING}. */
    public static final int GL_ARRAY_BUFFER_BINDING = 0x8894;

    /** {@code GL_ELEMENT_ARRAY_BUFFER_BINDING}. */
    public static final int GL_ELEMENT_ARRAY_BUFFER_BINDING = 0x8895;

    /** {@code GL_STREAM_DRAW}. */
    public static final int GL_STREAM_DRAW = 0x88E0;

    /** {@code GL_STATIC_DRAW}. */
    public static final int GL_STATIC_DRAW = 0x88E4;

    /** {@code GL_DYNAMIC_DRAW}. */
    public static final int GL_DYNAMIC_DRAW = 0x88E8;

    /** {@code GL_FRAGMENT_SHADER}. */
    public static final int GL_FRAGMENT_SHADER = 0x8B30;

    /** {@code GL_VERTEX_SHADER}. */
    public static final int GL_VERTEX_SHADER = 0x8B31;

    /** {@code GL_COMPILE_STATUS}. */
    public static final int GL_COMPILE_STATUS = 0x8B81;

    /** {@code GL_LINK_STATUS}. */
    public static final int GL_LINK_STATUS = 0x8B82;

    /** {@code GL_INFO_LOG_LENGTH}. */
    public static final int GL_INFO_LOG_LENGTH = 0x8B84;

    /** {@code GL_CURRENT_PROGRAM}. */
    public static final int GL_CURRENT_PROGRAM = ShaderGbufferBridge.GL_CURRENT_PROGRAM;

    /** {@code GL_COPY_READ_BUFFER} and {@code GL_COPY_READ_BUFFER_BINDING}. */
    public static final int GL_COPY_READ_BUFFER = 0x8F36;

    /** {@code GL_COPY_WRITE_BUFFER} and {@code GL_COPY_WRITE_BUFFER_BINDING}. */
    public static final int GL_COPY_WRITE_BUFFER = 0x8F37;

    /** {@code GL_COPY_READ_BUFFER_BINDING}. */
    public static final int GL_COPY_READ_BUFFER_BINDING = 0x8F36;

    /** {@code GL_COPY_WRITE_BUFFER_BINDING}. */
    public static final int GL_COPY_WRITE_BUFFER_BINDING = 0x8F37;

    /** {@code GL_DRAW_INDIRECT_BUFFER}. */
    public static final int GL_DRAW_INDIRECT_BUFFER = 0x8F3F;

    /** {@code GL_DRAW_INDIRECT_BUFFER_BINDING}. */
    public static final int GL_DRAW_INDIRECT_BUFFER_BINDING = 0x8F43;

    // -----------------------------------------------------------------------
    // Built-in GLSL 430 / 410 / 330 Core terrain shaders
    // -----------------------------------------------------------------------

    /** GLSL 430 Core profile version tag. */
    public static final int GLSL_430 = 430;

    /** GLSL 410 Core profile version tag (macOS OpenGL 4.1 Core). */
    public static final int GLSL_410 = 410;

    /** GLSL 330 Core profile version tag (OpenGL 3.3 Core fallback). */
    public static final int GLSL_330 = 330;

    private static final String VERTEX_SHADER_BODY =
            "layout(location = 0) in uvec4 a_PosChunkId;\n"
            + "layout(location = 1) in vec4 a_Color;\n"
            + "layout(location = 2) in vec2 a_Uv;\n"
            + "layout(location = 3) in vec2 a_Light;\n"
            + "layout(location = 4) in uvec2 a_MatFacing;\n"
            + "\n"
            + "uniform mat4 u_ModelView;\n"
            + "uniform mat4 u_Projection;\n"
            + "uniform vec3 u_RegionOrigin;\n"
            + "uniform vec3 u_ChunkOffsets[256];\n"
            + "\n"
            + "out vec4 v_Color;\n"
            + "out vec2 v_Uv;\n"
            + "out vec2 v_LightUv;\n"
            + "out vec3 v_CameraRelPos;\n"
            + "out vec3 v_Normal;\n"
            + "flat out uint v_MaterialBits;\n"
            + "\n"
            + "const vec3 FACE_NORMALS[7] = vec3[7](\n"
            + "    vec3( 0.0, -1.0,  0.0),\n"
            + "    vec3( 0.0,  1.0,  0.0),\n"
            + "    vec3( 0.0,  0.0, -1.0),\n"
            + "    vec3( 0.0,  0.0,  1.0),\n"
            + "    vec3(-1.0,  0.0,  0.0),\n"
            + "    vec3( 1.0,  0.0,  0.0),\n"
            + "    vec3( 0.0,  1.0,  0.0)\n"
            + ");\n"
            + "\n"
            + "void main() {\n"
            + "    vec3 localPos = vec3(a_PosChunkId.xyz) * (16.0 / 65535.0);\n"
            + "    uint chunkId = a_PosChunkId.w & 255u;\n"
            + "    vec3 camRel = u_RegionOrigin + u_ChunkOffsets[chunkId] + localPos;\n"
            + "    uint faceIdx = min(a_MatFacing.y, 6u);\n"
            + "    v_Color = a_Color;\n"
            + "    v_Uv = a_Uv;\n"
            + "    v_LightUv = (a_Light * 255.0 + 8.0) * (1.0 / 256.0);\n"
            + "    v_CameraRelPos = camRel;\n"
            + "    v_Normal = FACE_NORMALS[faceIdx];\n"
            + "    v_MaterialBits = a_MatFacing.x;\n"
            + "    gl_Position = u_Projection * (u_ModelView * vec4(camRel, 1.0));\n"
            + "}\n";

    private static final String FRAGMENT_SHADER_BODY =
            "uniform sampler2D u_BlockAtlas;\n"
            + "uniform sampler2D u_Lightmap;\n"
            + "uniform float u_AlphaCutoff;\n"
            + "uniform vec4 u_FogColor;\n"
            + "uniform float u_FogStart;\n"
            + "uniform float u_FogEnd;\n"
            + "uniform int u_FogShape;\n"
            + "\n"
            + "in vec4 v_Color;\n"
            + "in vec2 v_Uv;\n"
            + "in vec2 v_LightUv;\n"
            + "in vec3 v_CameraRelPos;\n"
            + "in vec3 v_Normal;\n"
            + "flat in uint v_MaterialBits;\n"
            + "\n"
            + "layout(location = 0) out vec4 o_FragColor;\n"
            + "\n"
            + "void main() {\n"
            + "    vec4 texColor = texture(u_BlockAtlas, v_Uv);\n"
            + "    if (u_AlphaCutoff > 0.0 && texColor.a < u_AlphaCutoff) {\n"
            + "        discard;\n"
            + "    }\n"
            + "    vec3 lightColor = texture(u_Lightmap, clamp(v_LightUv, vec2(0.03125), vec2(0.96875))).rgb;\n"
            + "    vec3 litColor = texColor.rgb * v_Color.rgb * lightColor;\n"
            + "    float fogFactor = 0.0;\n"
            + "    if (u_FogEnd > 0.0) {\n"
            + "        float fogDist = (u_FogShape == 1)\n"
            + "            ? max(length(v_CameraRelPos.xz), abs(v_CameraRelPos.y))\n"
            + "            : length(v_CameraRelPos);\n"
            + "        float fogSpan = u_FogEnd - u_FogStart;\n"
            + "        if (fogSpan > 0.0001) {\n"
            + "            fogFactor = clamp((fogDist - u_FogStart) / fogSpan, 0.0, 1.0);\n"
            + "        } else if (fogDist >= u_FogEnd) {\n"
            + "            fogFactor = 1.0;\n"
            + "        }\n"
            + "        fogFactor *= u_FogColor.a;\n"
            + "    }\n"
            + "    float outAlpha = texColor.a * v_Color.a;\n"
            + "    o_FragColor = vec4(mix(litColor, u_FogColor.rgb, fogFactor), outAlpha);\n"
            + "}\n";

    /** Built-in GLSL 430 Core terrain vertex shader. */
    public static final String VERTEX_SHADER_430 = "#version 430 core\n" + VERTEX_SHADER_BODY;

    /** Built-in GLSL 430 Core terrain fragment shader. */
    public static final String FRAGMENT_SHADER_430 = "#version 430 core\n" + FRAGMENT_SHADER_BODY;

    /** Built-in GLSL 410 Core terrain vertex shader (macOS OpenGL 4.1 Core). */
    public static final String VERTEX_SHADER_410 = "#version 410 core\n" + VERTEX_SHADER_BODY;

    /** Built-in GLSL 410 Core terrain fragment shader (macOS OpenGL 4.1 Core). */
    public static final String FRAGMENT_SHADER_410 = "#version 410 core\n" + FRAGMENT_SHADER_BODY;

    /** Built-in GLSL 330 Core terrain vertex shader (OpenGL 3.3 Core fallback). */
    public static final String VERTEX_SHADER_330 = "#version 330 core\n" + VERTEX_SHADER_BODY;

    /** Built-in GLSL 330 Core terrain fragment shader (OpenGL 3.3 Core fallback). */
    public static final String FRAGMENT_SHADER_330 = "#version 330 core\n" + FRAGMENT_SHADER_BODY;

    private static final String[] CHUNK_OFFSET_UNIFORM_NAMES = buildChunkOffsetNames();

    private static final int[] FACE_DX = { 0, 0, 0, 0, -1, 1 };
    private static final int[] FACE_DY = { -1, 1, 0, 0, 0, 0 };
    private static final int[] FACE_DZ = { 0, 0, -1, 1, 0, 0 };

    private static final int PROGRAM_CACHE_SIZE = 8;
    private static final int EBO_STAGE_QUADS = 2_048;
    private static final int UPLOAD_STAGE_BYTES = 65_536;
    private static final int MAX_BFS_NODES = 16_384;
    private static final int BFS_MAP_CAP = 65_536;
    private static final int MAX_COLUMN_PROBE_SPAN = 256;
    private static final int MAX_SHADER_LOG_BYTES = 8_192;
    private static final int BFS_FLAG_REACHABLE = 1 << 6;
    private static final int BFS_FLAG_IN_QUEUE = 1 << 7;
    private static final int BFS_FLAG_SEED = 1 << 14;
    private static final int BFS_PENDING_SHIFT = 8;
    private static final int BFS_FACE_MASK = 0x3F;
    private static final byte CAP_UNKNOWN = 0;
    private static final byte CAP_FALSE = 1;
    private static final byte CAP_TRUE = 2;

    private static String[] buildChunkOffsetNames() {
        String[] names = new String[REGION_SECTION_COUNT];
        for (int i = 0; i < REGION_SECTION_COUNT; i++) {
            names[i] = "u_ChunkOffsets[" + i + "]";
        }
        return names;
    }

    /** Returns the built-in vertex shader source for GLSL {@code 430}, {@code 410}, or {@code 330}. */
    public static String vertexShaderSource(int glslVersion) {
        switch (glslVersion) {
            case GLSL_430:
                return VERTEX_SHADER_430;
            case GLSL_410:
                return VERTEX_SHADER_410;
            case GLSL_330:
                return VERTEX_SHADER_330;
            default:
                throw new IllegalArgumentException("Unsupported GLSL version: " + glslVersion);
        }
    }

    /** Returns the built-in fragment shader source for GLSL {@code 430}, {@code 410}, or {@code 330}. */
    public static String fragmentShaderSource(int glslVersion) {
        switch (glslVersion) {
            case GLSL_430:
                return FRAGMENT_SHADER_430;
            case GLSL_410:
                return FRAGMENT_SHADER_410;
            case GLSL_330:
                return FRAGMENT_SHADER_330;
            default:
                throw new IllegalArgumentException("Unsupported GLSL version: " + glslVersion);
        }
    }

    // -----------------------------------------------------------------------
    // Pure coordinate, layout, and CaveGraph helpers
    // -----------------------------------------------------------------------

    /** Maps a section X coordinate to its owning {@code 8x4x8} region X coordinate (floor division). */
    public static int regionX(int sx) {
        return sx >> REGION_SHIFT_X;
    }

    /** Maps a section Y coordinate to its owning {@code 8x4x8} region Y coordinate (floor division). */
    public static int regionY(int sy) {
        return sy >> REGION_SHIFT_Y;
    }

    /** Maps a section Z coordinate to its owning {@code 8x4x8} region Z coordinate (floor division). */
    public static int regionZ(int sz) {
        return sz >> REGION_SHIFT_Z;
    }

    /**
     * Returns the canonical {@code 0..255} slot index for section {@code (sx, sy, sz)}
     * inside its owning {@code 8x4x8} region ({@code ((sy & 3) << 6) | ((sz & 7) << 3) | (sx & 7)}).
     */
    public static int sectionSlot(int sx, int sy, int sz) {
        return ((sy & (REGION_DIM_Y - 1)) << (REGION_SHIFT_X + REGION_SHIFT_Z))
                | ((sz & (REGION_DIM_Z - 1)) << REGION_SHIFT_X)
                | (sx & (REGION_DIM_X - 1));
    }

    /** Returns the region-local X offset in blocks ({@code 0..112}) for region slot {@code slot}. */
    public static int slotOffsetX(int slot) {
        return (slot & (REGION_DIM_X - 1)) * SECTION_BLOCKS;
    }

    /** Returns the region-local Y offset in blocks ({@code 0..48}) for region slot {@code slot}. */
    public static int slotOffsetY(int slot) {
        return ((slot >>> (REGION_SHIFT_X + REGION_SHIFT_Z)) & (REGION_DIM_Y - 1)) * SECTION_BLOCKS;
    }

    /** Returns the region-local Z offset in blocks ({@code 0..112}) for region slot {@code slot}. */
    public static int slotOffsetZ(int slot) {
        return ((slot >>> REGION_SHIFT_X) & (REGION_DIM_Z - 1)) * SECTION_BLOCKS;
    }

    /** Returns the flat bucket index {@code pass * 7 + facing} in {@code 0..27}. */
    public static int bucketIndex(int pass, int facing) {
        return pass * BUCKETS_PER_PASS + facing;
    }

    /** Returns the opposite cardinal face ({@code face ^ 1}). */
    public static int oppositeFace(int face) {
        return face ^ 1;
    }

    /** Returns the alpha test cutoff for {@code pass}. */
    public static float alphaCutoffForPass(int pass) {
        switch (pass) {
            case PASS_CUTOUT_MIPPED:
                return ALPHA_CUTOFF_CUTOUT_MIPPED;
            case PASS_CUTOUT:
                return ALPHA_CUTOFF_CUTOUT;
            case PASS_TRANSLUCENT:
                return ALPHA_CUTOFF_TRANSLUCENT;
            default:
                return ALPHA_CUTOFF_SOLID;
        }
    }

    /** Returns the single-bit CaveGraph mask {@code 1L << (fromFace * 6 + toFace)}. */
    public static long caveVisBit(int fromFace, int toFace) {
        if (fromFace < 0 || fromFace >= FACE_COUNT || toFace < 0 || toFace >= FACE_COUNT) {
            return 0L;
        }
        return 1L << (fromFace * FACE_COUNT + toFace);
    }

    /** Returns {@code true} when {@code mask36} permits visibility from {@code fromFace} to {@code toFace}. */
    public static boolean caveVisCanSee(long mask36, int fromFace, int toFace) {
        long bit = caveVisBit(fromFace, toFace);
        return bit != 0L && (mask36 & bit) != 0L;
    }

    /**
     * Computes the camera-relative {@code u_RegionOrigin} in {@code double} precision
     * before narrowing to {@code float}, preventing jitter at large world coordinates.
     */
    public static void computeRegionOriginCameraRelative(
            int rx, int ry, int rz, double camX, double camY, double camZ, float[] out3) {
        out3[0] = (float) ((double) ((long) rx * REGION_BLOCKS_X) - camX);
        out3[1] = (float) ((double) ((long) ry * REGION_BLOCKS_Y) - camY);
        out3[2] = (float) ((double) ((long) rz * REGION_BLOCKS_Z) - camZ);
    }

    private static int floorDiv16(double coord) {
        return (int) Math.floor(coord * 0.0625d);
    }

    // -----------------------------------------------------------------------
    // Driver fields and lifecycle
    // -----------------------------------------------------------------------

    private final HostDiagRing diag;
    private volatile TerrainGl gl;
    private volatile TerrainGl owningGl;
    private boolean enabled = true;
    private boolean caveCullingEnabled = true;
    private boolean backfaceCullingEnabled = true;
    private boolean autoCompact = true;
    private boolean forceDisableMdi;
    private boolean forceDisableMultiBaseVertex;
    private boolean shaderPackVertexAdapterCompatible;
    private int defaultWaterEntityId;
    private int initialRegionVertices = DEFAULT_INITIAL_REGION_VERTICES;
    private int maxUnloadTombstones = DEFAULT_MAX_UNLOAD_TOMBSTONES;

    private final FogParams defaultFog = new FogParams();
    private final RenderStats lastStats = new RenderStats();
    private long staleUploadsRejected;
    private long totalGrowCount;
    private long totalCompactionCount;

    private int sharedEboId;
    private int sharedEboQuadCapacity;
    private boolean sharedEboIsU32;
    private int indirectBufferId;
    private int builtInProgramId;
    private int activeGlslVersion;
    private boolean shaderCompileFailed;

    private final CachedProgram[] programCache = new CachedProgram[PROGRAM_CACHE_SIZE];
    private int programCacheCursor;

    private static final DimensionState[] EMPTY_DIMENSIONS = new DimensionState[0];

    // Primitive-keyed dimension table (typically 1..3 entries; zero boxing on renderPass).
    // Copy-on-write volatile snapshots ensure concurrent readers never observe an unfilled
    // slot or a swap-removed surviving dimension shifting past their scan index.
    private volatile DimensionState[] dimensions = EMPTY_DIMENSIONS;
    // Monotonic per-dimension load epochs (retained across onWorldUnload so retired jobs are rejected).
    private final LongLongMap dimensionLoadEpochs = new LongLongMap(8);

    // Reusable zero-allocation scratch buffers for renderPass and staged uploads.
    private final ByteBuffer indirectBuf =
            ByteBuffer.allocateDirect(MAX_INDIRECT_COMMANDS * INDIRECT_COMMAND_BYTES)
                    .order(ByteOrder.nativeOrder());
    private final int[] scratchCounts = new int[MAX_INDIRECT_COMMANDS];
    private final int[] scratchIndices = new int[MAX_INDIRECT_COMMANDS];
    private final int[] scratchBaseVertices = new int[MAX_INDIRECT_COMMANDS];
    private final float[] scratchVp16 = new float[16];
    private final float[] scratchPlanes24 = new float[24];
    private final float[] scratchOrigin3 = new float[3];
    private GpuRegion[] scratchVisRegions = new GpuRegion[64];
    private double[] scratchRegionDistSq = new double[64];
    private final SectionEntry[] scratchVisSections = new SectionEntry[REGION_SECTION_COUNT];
    private final double[] scratchSectionDistSq = new double[REGION_SECTION_COUNT];
    private ByteBuffer eboStageBuf;
    private ByteBuffer uploadStageBuf;
    private byte[] uploadStageHeap;

    // Lazily allocated stamp-based CaveGraph BFS state (allocated once when a sealed section exists).
    private BfsVisitedMap bfsVisited;
    private int[] bfsQueueX;
    private int[] bfsQueueY;
    private int[] bfsQueueZ;

    /** Creates a driver with no initial {@link TerrainGl} binding or diagnostic ring. */
    public VesselChunkRenderDriver() {
        this(null, null);
    }

    /** Creates a driver bound to {@code gl} with no diagnostic ring. */
    public VesselChunkRenderDriver(TerrainGl gl) {
        this(gl, null);
    }

    /** Creates a driver bound to {@code gl} with optional diagnostic ring {@code diag}. */
    public VesselChunkRenderDriver(TerrainGl gl, HostDiagRing diag) {
        this.gl = gl;
        this.owningGl = gl;
        this.diag = diag;
    }

    /** Returns whether the driver is enabled. */
    public boolean isEnabled() {
        return enabled;
    }

    /** Enables or disables terrain rendering (when disabled, {@code renderPass} returns {@code false}). */
    public void setEnabled(boolean enabled) {
        this.enabled = enabled;
    }

    /** Returns the currently attached {@link TerrainGl} backend, or {@code null}. */
    public TerrainGl gl() {
        return gl;
    }

    /**
     * Returns the {@link TerrainGl} backend currently owning live GL handles allocated by this
     * driver (including when {@link #gl()} is {@code null} after an explicit-backend upload or
     * detach), or {@code null} when no live handles are held.
     */
    public TerrainGl owningGl() {
        TerrainGl owner = this.owningGl;
        return (owner != null && hasLiveGlHandles()) ? owner : null;
    }

    /** Attaches or replaces the {@link TerrainGl} backend used by default overloads. */
    public void setGl(TerrainGl gl) {
        if (gl != null && (this.owningGl == null || !hasLiveGlHandles())) {
            this.owningGl = gl;
        }
        this.gl = gl;
        this.shaderCompileFailed = false;
    }

    private void ensureOwningBackend(TerrainGl targetGl, String operation) {
        TerrainGl owner = this.owningGl;
        if (owner != null && targetGl != owner && hasLiveGlHandles()) {
            throw new IllegalStateException(
                    "Cannot " + operation + " on a different TerrainGl while live GL handles are"
                            + " owned by another backend; destroy the driver on its owning backend"
                            + " first");
        }
    }

    private boolean hasLiveGlHandles() {
        if (sharedEboId > 0 || indirectBufferId > 0 || builtInProgramId > 0) {
            return true;
        }
        DimensionState[] arr = dimensions;
        for (int i = 0; i < arr.length; i++) {
            DimensionState state = arr[i];
            if (state == null) {
                continue;
            }
            GpuRegion[] regs = state.activeRegions;
            int rLimit = Math.min(state.activeRegionCount, regs.length);
            for (int r = 0; r < rLimit; r++) {
                GpuRegion reg = regs[r];
                if (reg != null && (reg.vboId > 0 || reg.vaoId > 0)) {
                    return true;
                }
            }
        }
        return false;
    }

    /** Returns whether 36-bit CaveGraph BFS occlusion culling is enabled. */
    public boolean isCaveCullingEnabled() {
        return caveCullingEnabled;
    }

    /** Enables or disables 36-bit CaveGraph BFS occlusion culling. */
    public void setCaveCullingEnabled(boolean caveCullingEnabled) {
        this.caveCullingEnabled = caveCullingEnabled;
    }

    /** Returns whether 6-face normal bucket backface culling is enabled. */
    public boolean isBackfaceCullingEnabled() {
        return backfaceCullingEnabled;
    }

    /** Enables or disables 6-face normal bucket backface culling. */
    public void setBackfaceCullingEnabled(boolean backfaceCullingEnabled) {
        this.backfaceCullingEnabled = backfaceCullingEnabled;
    }

    /** Returns whether regions exceeding {@link #COMPACTION_FRAGMENTATION_THRESHOLD} compact during upload. */
    public boolean isAutoCompact() {
        return autoCompact;
    }

    /** Enables or disables automatic compaction when fragmentation exceeds 35% during upload. */
    public void setAutoCompact(boolean autoCompact) {
        this.autoCompact = autoCompact;
    }

    /** Forces the driver to skip MDI even when {@link TerrainGl#isMdiSupported()} returns {@code true}. */
    public void setForceDisableMdi(boolean forceDisableMdi) {
        this.forceDisableMdi = forceDisableMdi;
    }

    /** Forces the driver to skip {@code multiDrawElementsBaseVertex} and use the single-draw loop. */
    public void setForceDisableMultiBaseVertex(boolean forceDisableMultiBaseVertex) {
        this.forceDisableMultiBaseVertex = forceDisableMultiBaseVertex;
    }

    /**
     * Returns whether external {@link ShaderGbufferBridge} terrain/water/shadow programs accept
     * the packed 20-byte {@code FastTerrainVertex} layout. Defaults to {@code false}.
     */
    public boolean isShaderPackVertexAdapterCompatible() {
        return shaderPackVertexAdapterCompatible;
    }

    /**
     * Sets whether external {@link ShaderGbufferBridge} terrain/water/shadow programs provide a
     * compatible {@code FastTerrainVertex} vertex shader adapter. When {@code false} (default),
     * {@code renderPass} declines the pass ({@code return false}, {@code 0} draws) whenever an
     * external shaderpack program is active so vanilla chunk rendering feeds it cleanly.
     */
    public void setShaderPackVertexAdapterCompatible(boolean compatible) {
        this.shaderPackVertexAdapterCompatible = compatible;
    }

    /**
     * Returns the default unsigned 16-bit {@code mc_Entity} ID applied as the generic attribute
     * value {@code (id, 0, 0, 0)} at location {@code 5} when drawing {@link #PASS_TRANSLUCENT}
     * regions without an attached sidecar VBO. Defaults to {@code 0}.
     */
    public int defaultWaterEntityId() {
        return defaultWaterEntityId;
    }

    /**
     * Sets the default unsigned 16-bit {@code mc_Entity} ID applied on {@link #PASS_TRANSLUCENT}
     * regions without an attached sidecar VBO (clamped to {@code 0..65535}).
     */
    public void setDefaultWaterEntityId(int entityId) {
        if (entityId <= 0) {
            this.defaultWaterEntityId = DEFAULT_MC_ENTITY;
        } else {
            this.defaultWaterEntityId = Math.min(0xFFFF, entityId);
        }
    }

    /**
     * Attaches a caller-owned per-vertex {@code u16} {@code mc_Entity} sidecar VBO to
     * {@link GpuRegion} {@code (dim, rx, ry, rz)} at attribute location {@code 5} using
     * the currently attached {@link TerrainGl} backend.
     *
     * @return {@code true} if the region is resident and its VAO was updated
     */
    public boolean attachEntitySidecarVbo(int dim, int rx, int ry, int rz, int sidecarVboId) {
        return attachEntitySidecarVbo(this.gl, dim, rx, ry, rz, sidecarVboId);
    }

    /**
     * Attaches a caller-owned per-vertex {@code u16} {@code mc_Entity} sidecar VBO to
     * {@link GpuRegion} {@code (dim, rx, ry, rz)} at attribute location {@code 5}
     * ({@code GL_UNSIGNED_SHORT}, size {@code 1}, non-normalized, stride {@code 2}, offset {@code 0}).
     *
     * <p>The caller retains ownership of {@code sidecarVboId}; this driver never deletes it on
     * detach, compaction, region unload, or {@link #destroy}. Growing or compacting a region
     * clears the attachment and disables location {@code 5} so shifted vertex slices never read
     * stale IDs.
     *
     * @param sidecarVboId positive OpenGL buffer object name holding packed {@code u16} IDs
     * @return {@code true} if {@code targetGl} is non-null, the region is resident, and its VAO was updated
     */
    public boolean attachEntitySidecarVbo(
            TerrainGl targetGl, int dim, int rx, int ry, int rz, int sidecarVboId) {
        if (sidecarVboId <= 0) {
            throw new IllegalArgumentException("sidecarVboId must be > 0, got " + sidecarVboId);
        }
        if (targetGl == null) {
            return false;
        }
        ensureOwningBackend(targetGl, "attach entity sidecar VBO");
        DimensionState state = findDimension(dim);
        if (state == null) {
            return false;
        }
        GpuRegion region = state.regions.get(VesselAotRuntime.packSectionKey(rx, ry, rz));
        if (region == null || region.vaoId <= 0) {
            return false;
        }
        if (sidecarVboId == region.vboId) {
            throw new IllegalArgumentException(
                    "sidecarVboId must be separate from region vertex VBO " + region.vboId);
        }
        int savedVao = targetGl.getInteger(GL_VERTEX_ARRAY_BINDING);
        int savedArrayBuf = targetGl.getInteger(GL_ARRAY_BUFFER_BINDING);
        int savedElemBuf = savedVao != 0 ? targetGl.getInteger(GL_ELEMENT_ARRAY_BUFFER_BINDING) : 0;
        Throwable primary = null;
        Throwable restore = null;
        try {
            targetGl.bindVertexArray(region.vaoId);
            targetGl.bindBuffer(GL_ARRAY_BUFFER, sidecarVboId);
            targetGl.vertexAttribPointer(
                    ShaderGbufferBridge.ATTR_LOC_MC_ENTITY,
                    1,
                    GL_UNSIGNED_SHORT,
                    false,
                    MC_ENTITY_ELEMENT_BYTES,
                    0L);
            targetGl.enableVertexAttribArray(ShaderGbufferBridge.ATTR_LOC_MC_ENTITY);
            region.entitySidecarVboId = sidecarVboId;
        } catch (Throwable t) {
            primary = t;
            throw rethrowUnchecked(t);
        } finally {
            restore = restoreBufferAndVaoState(
                    targetGl, savedVao, savedArrayBuf, savedElemBuf, primary, restore);
        }
        if (primary == null && restore != null) {
            throw rethrowUnchecked(restore);
        }
        return true;
    }

    /**
     * Detaches any {@code mc_Entity} sidecar VBO from {@link GpuRegion} {@code (dim, rx, ry, rz)}
     * and disables attribute location {@code 5} using the currently attached {@link TerrainGl}.
     *
     * @return {@code true} if a sidecar VBO was attached and detached
     */
    public boolean detachEntitySidecarVbo(int dim, int rx, int ry, int rz) {
        return detachEntitySidecarVbo(this.gl, dim, rx, ry, rz);
    }

    /**
     * Detaches any {@code mc_Entity} sidecar VBO from {@link GpuRegion} {@code (dim, rx, ry, rz)}
     * and disables attribute location {@code 5} without deleting the caller-owned buffer.
     *
     * @return {@code true} if {@code targetGl} is non-null and a sidecar VBO was detached
     */
    public boolean detachEntitySidecarVbo(TerrainGl targetGl, int dim, int rx, int ry, int rz) {
        if (targetGl == null) {
            return false;
        }
        ensureOwningBackend(targetGl, "detach entity sidecar VBO");
        DimensionState state = findDimension(dim);
        if (state == null) {
            return false;
        }
        GpuRegion region = state.regions.get(VesselAotRuntime.packSectionKey(rx, ry, rz));
        if (region == null || region.vaoId <= 0 || region.entitySidecarVboId <= 0) {
            return false;
        }
        int savedVao = targetGl.getInteger(GL_VERTEX_ARRAY_BINDING);
        int savedArrayBuf = targetGl.getInteger(GL_ARRAY_BUFFER_BINDING);
        int savedElemBuf = savedVao != 0 ? targetGl.getInteger(GL_ELEMENT_ARRAY_BUFFER_BINDING) : 0;
        Throwable primary = null;
        Throwable restore = null;
        try {
            targetGl.bindVertexArray(region.vaoId);
            targetGl.disableVertexAttribArray(ShaderGbufferBridge.ATTR_LOC_MC_ENTITY);
            region.entitySidecarVboId = 0;
        } catch (Throwable t) {
            primary = t;
            throw rethrowUnchecked(t);
        } finally {
            restore = restoreBufferAndVaoState(
                    targetGl, savedVao, savedArrayBuf, savedElemBuf, primary, restore);
        }
        if (primary == null && restore != null) {
            throw rethrowUnchecked(restore);
        }
        return true;
    }

    /** Returns the maximum number of unload-generation tombstones kept per dimension. */
    public int maxUnloadTombstones() {
        return maxUnloadTombstones;
    }

    /**
     * Configures the maximum unload-generation tombstones kept per dimension (clamped to {@code >= 0}).
     *
     * <p>Whenever an entry is evicted to stay within the bound, that map's monotonic
     * {@link #evictedWatermarkFloor(int)} rises to {@code max(floor, evictedGen)} so stale uploads
     * for evicted sections or columns at or below the floor remain rejected.
     */
    public void setMaxUnloadTombstones(int maxUnloadTombstones) {
        int clamped = Math.max(0, maxUnloadTombstones);
        this.maxUnloadTombstones = clamped;
        DimensionState[] arr = dimensions;
        for (int i = 0; i < arr.length; i++) {
            DimensionState state = arr[i];
            if (state != null) {
                state.unloadedSectionGenerations.setMaxEntries(clamped);
                state.unloadedColumnGenerations.setMaxEntries(clamped);
            }
        }
    }

    /** Returns the current monotonic load epoch for dimension {@code dim} (starts at {@code 0}). */
    public long loadEpoch(int dim) {
        return dimensionLoadEpochs.get(dim, 0L);
    }

    /**
     * Advances and returns the monotonic load epoch for dimension {@code dim}, retiring all prior
     * epochs so in-flight {@link #uploadSectionWithEpoch} calls scheduled before this point are
     * rejected (including uploads for sections unloaded before their first upload).
     */
    public long advanceLoadEpoch(int dim) {
        long cur = dimensionLoadEpochs.get(dim, 0L);
        long next = cur == Long.MAX_VALUE ? Long.MAX_VALUE : cur + 1L;
        dimensionLoadEpochs.put(dim, next);
        return next;
    }

    /**
     * Returns the highest unload-generation watermark evicted from dimension {@code dim}'s bounded
     * section or column tombstone map, or {@link Long#MIN_VALUE} when no entry has been evicted.
     */
    public long evictedWatermarkFloor(int dim) {
        DimensionState state = findDimension(dim);
        if (state == null) {
            return Long.MIN_VALUE;
        }
        boolean hasSec = state.unloadedSectionGenerations.hasEvictedFloor();
        boolean hasCol = state.unloadedColumnGenerations.hasEvictedFloor();
        if (!hasSec && !hasCol) {
            return Long.MIN_VALUE;
        }
        if (!hasCol) {
            return state.unloadedSectionGenerations.evictedFloor();
        }
        if (!hasSec) {
            return state.unloadedColumnGenerations.evictedFloor();
        }
        return Math.max(
                state.unloadedSectionGenerations.evictedFloor(),
                state.unloadedColumnGenerations.evictedFloor());
    }

    /** Configures the initial vertex capacity for newly allocated region VBOs (rounded up to a quad multiple). */
    public void setInitialRegionVertices(int vertices) {
        int clamped = Math.max(MIN_INITIAL_REGION_VERTICES, Math.min(MAX_REGION_VERTICES, vertices));
        this.initialRegionVertices = (clamped + (VERTS_PER_QUAD - 1)) & ~(VERTS_PER_QUAD - 1);
    }

    /** Updates the default fog parameters used when {@code renderPass} receives a {@code null} {@link FogParams}. */
    public void setDefaultFog(
            float start, float end, int shape, float r, float g, float b, float a) {
        this.defaultFog.set(start, end, shape, r, g, b, a);
    }

    /** Returns the reusable {@link RenderStats} snapshot populated by the most recent {@code renderPass}. */
    public RenderStats lastStats() {
        return lastStats;
    }

    /** Returns the total number of section uploads rejected because {@code generation < currentGen}. */
    public long staleUploadsRejected() {
        return staleUploadsRejected;
    }

    /** Returns the total number of region VBO geometric grow operations performed. */
    public long totalGrowCount() {
        return totalGrowCount;
    }

    /** Returns the total number of region VBO compaction operations performed. */
    public long totalCompactionCount() {
        return totalCompactionCount;
    }

    /** Returns the shared quad index EBO handle, or {@code 0} if not yet created. */
    public int sharedEboId() {
        return sharedEboId;
    }

    /** Returns the number of quads currently indexed by the shared quad EBO. */
    public int sharedEboQuadCapacity() {
        return sharedEboQuadCapacity;
    }

    /** Returns {@code GL_UNSIGNED_INT} when the shared EBO exceeds {@link #MAX_U16_QUADS}, else {@code GL_UNSIGNED_SHORT}. */
    public int sharedEboIndexType() {
        return sharedEboIsU32 ? GL_UNSIGNED_INT : GL_UNSIGNED_SHORT;
    }

    /** Returns {@code true} when the shared quad EBO stores 32-bit unsigned indices. */
    public boolean isSharedEboU32() {
        return sharedEboIsU32;
    }

    /** Returns the compiled built-in terrain program handle, or {@code 0} if not yet compiled. */
    public int builtInProgramId() {
        return builtInProgramId;
    }

    /** Returns the GLSL version ({@code 430}, {@code 410}, or {@code 330}) of the compiled built-in program, or {@code 0}. */
    public int activeGlslVersion() {
        return activeGlslVersion;
    }

    /** Clears cached uniform locations for built-in and external programs (call after a shaderpack reload). */
    public void invalidateProgramCache() {
        Arrays.fill(programCache, null);
        programCacheCursor = 0;
    }

    /** Returns the {@link GpuRegion} for {@code (dim, rx, ry, rz)}, or {@code null} if not resident. */
    public GpuRegion region(int dim, int rx, int ry, int rz) {
        DimensionState state = findDimension(dim);
        if (state == null) {
            return null;
        }
        return state.regions.get(VesselAotRuntime.packSectionKey(rx, ry, rz));
    }

    /** Returns the total number of active {@link GpuRegion} arenas across all dimensions. */
    public int activeRegionCount() {
        DimensionState[] arr = dimensions;
        int total = 0;
        for (int i = 0; i < arr.length; i++) {
            DimensionState state = arr[i];
            if (state != null) {
                total += state.activeRegionCount;
            }
        }
        return total;
    }

    /** Returns the total number of active geometry-bearing sections across all dimensions. */
    public int activeSectionCount() {
        DimensionState[] arr = dimensions;
        int total = 0;
        for (int i = 0; i < arr.length; i++) {
            DimensionState state = arr[i];
            if (state != null) {
                total += state.activeSectionCount;
            }
        }
        return total;
    }

    /** Returns total live vertex bytes allocated inside active region VBOs across all dimensions. */
    public long vramBytesUsed() {
        DimensionState[] arr = dimensions;
        long total = 0L;
        for (int i = 0; i < arr.length; i++) {
            DimensionState state = arr[i];
            if (state == null) {
                continue;
            }
            GpuRegion[] regs = state.activeRegions;
            int rLimit = Math.min(state.activeRegionCount, regs.length);
            for (int r = 0; r < rLimit; r++) {
                GpuRegion reg = regs[r];
                if (reg != null) {
                    total += (long) reg.usedVertices * VERTEX_BYTES;
                }
            }
        }
        return total;
    }

    /** Returns total region VBO capacity bytes across all dimensions. */
    public long vramBytesCapacity() {
        DimensionState[] arr = dimensions;
        long total = 0L;
        for (int i = 0; i < arr.length; i++) {
            DimensionState state = arr[i];
            if (state == null) {
                continue;
            }
            GpuRegion[] regs = state.activeRegions;
            int rLimit = Math.min(state.activeRegionCount, regs.length);
            for (int r = 0; r < rLimit; r++) {
                GpuRegion reg = regs[r];
                if (reg != null) {
                    total += (long) reg.capacityVertices * VERTEX_BYTES;
                }
            }
        }
        return total;
    }

    // -----------------------------------------------------------------------
    // Section upload, removal, compaction, unload, and destroy
    // -----------------------------------------------------------------------

    /**
     * Uploads or replaces one packed {@code 16x16x16} chunk section in its owning
     * {@code 8x4x8} {@link GpuRegion} VBO arena using the attached {@link TerrainGl}.
     *
     * <p>Rejects stale updates where {@code generation < currentGen} and returns {@code false}.
     * Direct {@link ByteBuffer} payloads are passed straight to {@link TerrainGl#bufferSubData}
     * without copying on the heap; their position and limit are preserved on return.
     *
     * @return {@code true} when accepted and applied, or {@code false} when rejected or unattached.
     */
    public boolean uploadSection(
            int dim,
            int sx,
            int sy,
            int sz,
            long generation,
            ByteBuffer packedVertices20B,
            int[] bucketFirstVertex,
            int[] bucketVertexCount,
            long caveVisMask36) {
        return uploadSection(
                this.gl,
                dim,
                sx,
                sy,
                sz,
                generation,
                packedVertices20B,
                bucketFirstVertex,
                bucketVertexCount,
                caveVisMask36);
    }

    /**
     * Uploads or replaces one packed {@code 16x16x16} chunk section using an explicit {@link TerrainGl}.
     *
     * @return {@code true} when accepted and applied, or {@code false} when rejected or {@code targetGl == null}.
     * @throws IllegalStateException if a different non-null {@link TerrainGl} is attached or owns live GL handles.
     */
    public boolean uploadSection(
            TerrainGl targetGl,
            int dim,
            int sx,
            int sy,
            int sz,
            long generation,
            ByteBuffer packedVertices20B,
            int[] bucketFirstVertex,
            int[] bucketVertexCount,
            long caveVisMask36) {
        return uploadSectionInternal(
                targetGl,
                dim,
                sx,
                sy,
                sz,
                generation,
                packedVertices20B,
                bucketFirstVertex,
                bucketVertexCount,
                caveVisMask36,
                false,
                0L);
    }

    /**
     * Uploads or replaces one packed {@code 16x16x16} chunk section bound to {@code epoch}.
     *
     * <p>Rejects uploads whose {@code epoch != loadEpoch(dim)} (incrementing
     * {@link #staleUploadsRejected()} and returning {@code false}) without modifying GPU buffers
     * or creating dimension state.
     *
     * @return {@code true} when accepted and applied, or {@code false} when rejected or unattached.
     */
    public boolean uploadSectionWithEpoch(
            int dim,
            int sx,
            int sy,
            int sz,
            long generation,
            ByteBuffer packedVertices20B,
            int[] bucketFirstVertex,
            int[] bucketVertexCount,
            long caveVisMask36,
            long epoch) {
        return uploadSectionWithEpoch(
                this.gl,
                dim,
                sx,
                sy,
                sz,
                generation,
                packedVertices20B,
                bucketFirstVertex,
                bucketVertexCount,
                caveVisMask36,
                epoch);
    }

    /**
     * Uploads or replaces one packed {@code 16x16x16} chunk section using an explicit
     * {@link TerrainGl}, rejecting uploads whose {@code epoch != loadEpoch(dim)}.
     *
     * @return {@code true} when accepted and applied, or {@code false} when rejected or {@code targetGl == null}.
     * @throws IllegalStateException if a different non-null {@link TerrainGl} is attached or owns live GL handles.
     */
    public boolean uploadSectionWithEpoch(
            TerrainGl targetGl,
            int dim,
            int sx,
            int sy,
            int sz,
            long generation,
            ByteBuffer packedVertices20B,
            int[] bucketFirstVertex,
            int[] bucketVertexCount,
            long caveVisMask36,
            long epoch) {
        return uploadSectionInternal(
                targetGl,
                dim,
                sx,
                sy,
                sz,
                generation,
                packedVertices20B,
                bucketFirstVertex,
                bucketVertexCount,
                caveVisMask36,
                true,
                epoch);
    }

    private boolean uploadSectionInternal(
            TerrainGl targetGl,
            int dim,
            int sx,
            int sy,
            int sz,
            long generation,
            ByteBuffer packedVertices20B,
            int[] bucketFirstVertex,
            int[] bucketVertexCount,
            long caveVisMask36,
            boolean checkEpoch,
            long epoch) {
        if (bucketFirstVertex == null
                || (bucketFirstVertex.length != BUCKET_COUNT
                        && bucketFirstVertex.length != LEGACY_BUCKET_COUNT_24)) {
            throw new IllegalArgumentException(
                    "bucketFirstVertex must have length " + BUCKET_COUNT
                            + " (or legacy " + LEGACY_BUCKET_COUNT_24 + ")");
        }
        if (bucketVertexCount == null || bucketVertexCount.length != bucketFirstVertex.length) {
            throw new IllegalArgumentException(
                    "bucketVertexCount must match bucketFirstVertex length " + bucketFirstVertex.length);
        }
        boolean legacy24 = bucketFirstVertex.length == LEGACY_BUCKET_COUNT_24;
        int remainingBytes = packedVertices20B != null ? packedVertices20B.remaining() : 0;
        if (remainingBytes % VERTEX_BYTES != 0) {
            throw new IllegalArgumentException(
                    "packedVertices20B remaining bytes must be a multiple of " + VERTEX_BYTES
                            + ", got " + remainingBytes);
        }
        int totalVertices = remainingBytes / VERTEX_BYTES;
        int maxBucketQuads = 0;
        int nonEmptyBucketMask = 0;
        int srcPerPass = legacy24 ? FACE_COUNT : BUCKETS_PER_PASS;
        for (int p = 0; p < PASS_COUNT; p++) {
            int srcBase = p * srcPerPass;
            int dstBase = p * BUCKETS_PER_PASS;
            for (int f = 0; f < srcPerPass; f++) {
                int sb = srcBase + f;
                int first = bucketFirstVertex[sb];
                int count = bucketVertexCount[sb];
                if (first < 0 || count < 0 || (count & (VERTS_PER_QUAD - 1)) != 0) {
                    throw new IllegalArgumentException(
                            "Invalid bucket[" + sb + "] range: first=" + first + " count=" + count);
                }
                if ((long) first + count > totalVertices) {
                    throw new IllegalArgumentException(
                            "Bucket[" + sb + "] exceeds vertex buffer: first=" + first
                                    + " count=" + count + " totalVertices=" + totalVertices);
                }
                if (count > 0) {
                    nonEmptyBucketMask |= (1 << (dstBase + f));
                    int quads = count >>> 2;
                    if (quads > maxBucketQuads) {
                        maxBucketQuads = quads;
                    }
                }
            }
        }
        if (targetGl == null) {
            return false;
        }
        TerrainGl attached = this.gl;
        if (attached != null && targetGl != attached) {
            throw new IllegalStateException(
                    "Cannot upload on a different TerrainGl than the attached backend");
        }
        ensureOwningBackend(targetGl, "upload");
        if (totalVertices > MAX_REGION_VERTICES) {
            logWarn(diag, "VESSEL_SECTION_TOO_LARGE",
                    "Section (" + sx + "," + sy + "," + sz + ") has " + totalVertices
                            + " vertices, exceeding MAX_REGION_VERTICES=" + MAX_REGION_VERTICES);
            return false;
        }

        if (checkEpoch && epoch != loadEpoch(dim)) {
            staleUploadsRejected++;
            return false;
        }

        long secKey = VesselAotRuntime.packSectionKey(sx, sy, sz);
        long maskedCave = caveVisMask36 & CAVE_VIS_ALL;
        DimensionState state = getOrCreateDimension(dim);

        boolean isLive = state.sectionGenerations.containsKey(secKey);
        if (isLive) {
            long currentGen = state.sectionGenerations.get(secKey, Long.MIN_VALUE);
            if (generation < currentGen) {
                staleUploadsRejected++;
                return false;
            }
        }
        if (isStaleAgainstUnloadWatermarks(state, secKey, sx, sz, generation, isLive)) {
            staleUploadsRejected++;
            return false;
        }

        int rx = regionX(sx);
        int ry = regionY(sy);
        int rz = regionZ(sz);
        long regKey = VesselAotRuntime.packSectionKey(rx, ry, rz);
        int slot = sectionSlot(sx, sy, sz);
        GpuRegion region = state.regions.get(regKey);
        SectionEntry existing = region != null ? region.sections[slot] : null;

        // Empty-geometry section: free any prior GPU slice while retaining generation and sealed CaveGraph mask.
        if (totalVertices == 0) {
            if (existing != null) {
                removeSectionFromRegion(resolveCleanupGl(targetGl, region), state, region, slot, secKey);
            }
            state.sectionGenerations.put(secKey, generation);
            state.unloadedSectionGenerations.remove(secKey);
            state.recordSy(sy);
            updateEmptySealedMask(state, secKey, maskedCave);
            return true;
        }

        int oldCount = existing != null ? existing.vertexCount : 0;
        if (region != null && (long) region.usedVertices - oldCount + totalVertices > MAX_REGION_VERTICES) {
            logWarn(diag, "VESSEL_REGION_FULL",
                    "Region (" + rx + "," + ry + "," + rz + ") cannot fit " + totalVertices
                            + " vertices (used=" + (region.usedVertices - oldCount)
                            + ", max=" + MAX_REGION_VERTICES + ")");
            return false;
        }

        int savedVao = targetGl.getInteger(GL_VERTEX_ARRAY_BINDING);
        int savedArrayBuf = targetGl.getInteger(GL_ARRAY_BUFFER_BINDING);
        int savedElemBuf = savedVao != 0 ? targetGl.getInteger(GL_ELEMENT_ARRAY_BUFFER_BINDING) : 0;
        int savedSharedEbo = sharedEboId;
        int savedPos = packedVertices20B.position();
        int savedLimit = packedVertices20B.limit();
        boolean createdRegion = false;
        int allocatedFirst = -1;
        boolean oldReplacedInNewVbo = false;
        Throwable primaryFailure = null;
        Throwable restoreFailure = null;

        try {
            if (maxBucketQuads > sharedEboQuadCapacity || sharedEboId == 0) {
                int needQuads = Math.max(1, maxBucketQuads);
                ensureSharedEboUnrestored(targetGl, needQuads);
            }
            if (region == null) {
                region = new GpuRegion(rx, ry, rz);
                createdRegion = true;
            }
            if (region.vboId == 0) {
                int initCap = computeGrownCapacity(0, 0, totalVertices, initialRegionVertices);
                allocateFreshRegionBuffersUnrestored(targetGl, region, initCap);
            }

            // Stage and upload the replacement slice BEFORE releasing the existing section so
            // any allocation, compaction, grow, or upload failure preserves the old rendered mesh.
            if (autoCompact
                    && region.vboId != 0
                    && region.freeSpanCount > 1
                    && region.fragmentationRatio() > COMPACTION_FRAGMENTATION_THRESHOLD) {
                compactOrGrowRegionUnrestored(targetGl, region, region.capacityVertices);
                totalCompactionCount++;
            }

            allocatedFirst = region.allocateSlice(totalVertices);
            if (allocatedFirst < 0) {
                if (region.freeVertices() >= totalVertices && region.freeSpanCount > 1) {
                    compactOrGrowRegionUnrestored(targetGl, region, region.capacityVertices);
                    totalCompactionCount++;
                    allocatedFirst = region.allocateSlice(totalVertices);
                }
                if (allocatedFirst < 0) {
                    if (existing != null && (long) region.usedVertices + totalVertices > MAX_REGION_VERTICES) {
                        int newCap = computeGrownCapacity(
                                region.capacityVertices,
                                region.usedVertices - oldCount,
                                totalVertices,
                                initialRegionVertices);
                        boolean grew = newCap > region.capacityVertices;
                        allocatedFirst = compactOrGrowReplacingSlotUnrestored(
                                targetGl, region, newCap, slot, totalVertices, packedVertices20B);
                        if (grew) {
                            totalGrowCount++;
                        } else {
                            totalCompactionCount++;
                        }
                        oldReplacedInNewVbo = true;
                    } else {
                        int newCap = computeGrownCapacity(
                                region.capacityVertices,
                                region.usedVertices,
                                totalVertices,
                                initialRegionVertices);
                        compactOrGrowRegionUnrestored(targetGl, region, newCap);
                        totalGrowCount++;
                        allocatedFirst = region.allocateSlice(totalVertices);
                    }
                }
            }
            if (allocatedFirst < 0) {
                throw new IllegalStateException("Region arena allocation failed after grow");
            }

            if (!oldReplacedInNewVbo) {
                targetGl.bindBuffer(GL_ARRAY_BUFFER, region.vboId);
                uploadBufferData(targetGl, (long) allocatedFirst * VERTEX_BYTES, packedVertices20B);
            }

            SectionEntry entry;
            if (existing != null) {
                if (existing.caveVisMask36 != CAVE_VIS_ALL) {
                    state.sealedSectionCount--;
                }
                if (!oldReplacedInNewVbo) {
                    region.freeSlice(existing.sliceFirstVertex, existing.vertexCount);
                }
                entry = existing;
            } else {
                clearEmptySealedMask(state, secKey);
                entry = new SectionEntry();
                region.sections[slot] = entry;
                region.sectionCount++;
                state.activeSectionCount++;
                state.sections.put(secKey, entry);
            }
            entry.key = secKey;
            entry.sx = sx;
            entry.sy = sy;
            entry.sz = sz;
            entry.slot = slot;
            entry.generation = generation;
            entry.sliceFirstVertex = allocatedFirst;
            entry.vertexCount = totalVertices;
            entry.caveVisMask36 = maskedCave;
            entry.nonEmptyBucketMask = nonEmptyBucketMask;
            copyBucketsToEntry(bucketFirstVertex, bucketVertexCount, legacy24, entry);

            state.sectionGenerations.put(secKey, generation);
            state.unloadedSectionGenerations.remove(secKey);
            state.recordSy(sy);
            if (maskedCave != CAVE_VIS_ALL) {
                state.sealedSectionCount++;
            }
            if (createdRegion) {
                state.addRegion(regKey, region);
            }
            allocatedFirst = -1;
        } catch (Throwable t) {
            primaryFailure = t;
            if (allocatedFirst >= 0 && region != null) {
                region.freeSlice(allocatedFirst, totalVertices);
            }
            if (region != null && region.sectionCount == 0 && (createdRegion || region.vboId != 0 || region.vaoId != 0)) {
                restoreFailure = deleteRegionBuffersQuietly(targetGl, region, primaryFailure, restoreFailure);
                if (!createdRegion) {
                    state.removeRegion(regKey, region);
                }
            }
            throw rethrowUnchecked(t);
        } finally {
            packedVertices20B.limit(savedLimit);
            packedVertices20B.position(savedPos);
            int arrayToRestore = remapReplacedBuffer(savedArrayBuf, savedSharedEbo, sharedEboId);
            int elemToRestore = savedVao != 0
                    ? remapReplacedBuffer(savedElemBuf, savedSharedEbo, sharedEboId)
                    : savedElemBuf;
            restoreFailure = restoreBufferAndVaoState(
                    targetGl, savedVao, arrayToRestore, elemToRestore, primaryFailure, restoreFailure);
        }
        if (primaryFailure == null && restoreFailure != null) {
            throw rethrowUnchecked(restoreFailure);
        }
        return true;
    }

    /** Removes section {@code (dim, sx, sy, sz)} and frees its {@link GpuRegion} when empty. */
    public boolean removeSection(int dim, int sx, int sy, int sz) {
        return removeSection(dim, sx, sy, sz, this.gl);
    }

    /** Removes section {@code (dim, sx, sy, sz)} using an explicit {@link TerrainGl} backend. */
    public boolean removeSection(int dim, int sx, int sy, int sz, TerrainGl targetGl) {
        return removeSectionInternal(dim, sx, sy, sz, targetGl, false, 0L);
    }

    /**
     * Removes section {@code (dim, sx, sy, sz)} and records an explicit unload generation watermark
     * so stale jobs at or below {@code unloadedGeneration} are rejected (including unload before first upload).
     */
    public boolean removeSection(
            int dim, int sx, int sy, int sz, TerrainGl targetGl, long unloadedGeneration) {
        return removeSectionInternal(dim, sx, sy, sz, targetGl, true, unloadedGeneration);
    }

    private boolean removeSectionInternal(
            int dim, int sx, int sy, int sz, TerrainGl targetGl, boolean hasWatermark, long explicitWatermark) {
        DimensionState state = getOrCreateDimension(dim);
        long secKey = VesselAotRuntime.packSectionKey(sx, sy, sz);
        boolean existed = state.sectionGenerations.containsKey(secKey);
        long prevGen = existed ? state.sectionGenerations.get(secKey, Long.MIN_VALUE) : Long.MIN_VALUE;
        if (existed) {
            state.sectionGenerations.remove(secKey);
        }
        long watermark;
        if (hasWatermark) {
            watermark = existed ? Math.max(prevGen, explicitWatermark) : explicitWatermark;
        } else {
            watermark = existed ? prevGen : 0L;
        }
        state.unloadedSectionGenerations.putMax(secKey, watermark);

        boolean hadSealed = clearEmptySealedMask(state, secKey);
        int rx = regionX(sx);
        int ry = regionY(sy);
        int rz = regionZ(sz);
        long regKey = VesselAotRuntime.packSectionKey(rx, ry, rz);
        GpuRegion region = state.regions.get(regKey);
        int slot = sectionSlot(sx, sy, sz);
        if (region != null && region.sections[slot] != null) {
            removeSectionFromRegion(resolveCleanupGl(targetGl, region), state, region, slot, secKey);
            return true;
        }
        return existed || hadSealed;
    }

    /** Unloads every section in chunk column {@code (dim, cx, cz)} and frees empty regions. */
    public int onChunkUnload(int dim, int cx, int cz) {
        return onChunkUnload(dim, cx, cz, this.gl);
    }

    /** Unloads every section in chunk column {@code (dim, cx, cz)} using an explicit {@link TerrainGl}. */
    public int onChunkUnload(int dim, int cx, int cz, TerrainGl targetGl) {
        return onChunkUnloadInternal(dim, cx, cz, targetGl, false, 0L);
    }

    /**
     * Unloads every section in chunk column {@code (dim, cx, cz)} and records an explicit column
     * unload generation watermark so stale jobs at or below {@code unloadedGeneration} are rejected
     * (including sections unloaded before their first upload).
     */
    public int onChunkUnload(int dim, int cx, int cz, TerrainGl targetGl, long unloadedGeneration) {
        return onChunkUnloadInternal(dim, cx, cz, targetGl, true, unloadedGeneration);
    }

    private int onChunkUnloadInternal(
            int dim, int cx, int cz, TerrainGl targetGl, boolean hasWatermark, long explicitWatermark) {
        DimensionState state = getOrCreateDimension(dim);
        long colKey = packColumnKey(cx, cz);
        state.unloadedColumnGenerations.putMax(colKey, hasWatermark ? explicitWatermark : 0L);

        int rx = regionX(cx);
        int rz = regionZ(cz);
        int lx = cx & (REGION_DIM_X - 1);
        int lz = cz & (REGION_DIM_Z - 1);
        int removed = 0;

        for (int i = state.activeRegionCount - 1; i >= 0; i--) {
            GpuRegion region = state.activeRegions[i];
            if (region.rx != rx || region.rz != rz) {
                continue;
            }
            for (int ly = 0; ly < REGION_DIM_Y; ly++) {
                int slot = (ly << (REGION_SHIFT_X + REGION_SHIFT_Z)) | (lz << REGION_SHIFT_X) | lx;
                SectionEntry entry = region.sections[slot];
                if (entry != null) {
                    long secKey = entry.key;
                    tombstoneAndRemoveGeneration(state, secKey, entry.generation, hasWatermark, explicitWatermark);
                    boolean regionRemoved = removeSectionFromRegion(
                            resolveCleanupGl(targetGl, region), state, region, slot, secKey);
                    removed++;
                    if (regionRemoved) {
                        break;
                    }
                }
            }
        }

        if (state.hasSyBounds) {
            long span = (long) state.maxSySeen - (long) state.minSySeen;
            if (span >= 0L && span <= MAX_COLUMN_PROBE_SPAN) {
                for (int sy = state.minSySeen; sy <= state.maxSySeen; sy++) {
                    long secKey = VesselAotRuntime.packSectionKey(cx, sy, cz);
                    boolean genRemoved = tombstoneAndRemoveGeneration(
                            state, secKey, Long.MIN_VALUE, hasWatermark, explicitWatermark);
                    boolean sealedRemoved = clearEmptySealedMask(state, secKey);
                    if (genRemoved || sealedRemoved) {
                        removed++;
                    }
                }
            } else {
                removed += purgeColumnFromLongMaps(state, cx, cz, hasWatermark, explicitWatermark);
            }
        }
        return removed;
    }

    /** Returns the active unload tombstone count for dimension {@code dim} (section + column). */
    public int unloadTombstoneCount(int dim) {
        DimensionState state = findDimension(dim);
        if (state == null) {
            return 0;
        }
        return state.unloadedSectionGenerations.size() + state.unloadedColumnGenerations.size();
    }

    /**
     * Compacts the VBO of {@link GpuRegion} {@code (dim, rx, ry, rz)} when its external
     * fragmentation ratio is strictly greater than {@code threshold}.
     *
     * @return {@code true} if the region was compacted.
     */
    public boolean compactRegion(int dim, int rx, int ry, int rz, float threshold) {
        return compactRegion(this.gl, dim, rx, ry, rz, threshold);
    }

    /**
     * Compacts the VBO of {@link GpuRegion} {@code (dim, rx, ry, rz)} using {@code targetGl}
     * when its fragmentation ratio is strictly greater than {@code threshold}.
     *
     * @return {@code true} if the region was compacted.
     */
    public boolean compactRegion(
            TerrainGl targetGl, int dim, int rx, int ry, int rz, float threshold) {
        if (targetGl == null) {
            return false;
        }
        ensureOwningBackend(targetGl, "compact region");
        DimensionState state = findDimension(dim);
        if (state == null) {
            return false;
        }
        GpuRegion region = state.regions.get(VesselAotRuntime.packSectionKey(rx, ry, rz));
        if (region == null
                || region.vboId == 0
                || region.freeSpanCount <= 1
                || region.fragmentationRatio() <= threshold) {
            return false;
        }
        int savedVao = targetGl.getInteger(GL_VERTEX_ARRAY_BINDING);
        int savedArrayBuf = targetGl.getInteger(GL_ARRAY_BUFFER_BINDING);
        int savedElemBuf = savedVao != 0 ? targetGl.getInteger(GL_ELEMENT_ARRAY_BUFFER_BINDING) : 0;
        Throwable primary = null;
        Throwable restore = null;
        try {
            compactOrGrowRegionUnrestored(targetGl, region, region.capacityVertices);
            totalCompactionCount++;
        } catch (Throwable t) {
            primary = t;
            throw rethrowUnchecked(t);
        } finally {
            restore = restoreBufferAndVaoState(targetGl, savedVao, savedArrayBuf, savedElemBuf, primary, restore);
        }
        if (primary == null && restore != null) {
            throw rethrowUnchecked(restore);
        }
        return true;
    }

    /** Compacts all regions in dimension {@code dim} whose fragmentation ratio exceeds {@code threshold}. */
    public int compactFragmentedRegions(TerrainGl targetGl, int dim, float threshold) {
        TerrainGl effectiveGl = targetGl != null ? targetGl : this.gl;
        if (effectiveGl == null) {
            return 0;
        }
        ensureOwningBackend(effectiveGl, "compact fragmented regions");
        DimensionState state = findDimension(dim);
        if (state == null || state.activeRegionCount == 0) {
            return 0;
        }
        int compacted = 0;
        int savedVao = -1;
        int savedArrayBuf = -1;
        int savedElemBuf = -1;
        boolean saved = false;
        Throwable primary = null;
        Throwable restore = null;
        try {
            for (int i = 0; i < state.activeRegionCount; i++) {
                GpuRegion region = state.activeRegions[i];
                if (region.vboId != 0
                        && region.freeSpanCount > 1
                        && region.fragmentationRatio() > threshold) {
                    if (!saved) {
                        savedVao = effectiveGl.getInteger(GL_VERTEX_ARRAY_BINDING);
                        savedArrayBuf = effectiveGl.getInteger(GL_ARRAY_BUFFER_BINDING);
                        savedElemBuf = savedVao != 0 ? effectiveGl.getInteger(GL_ELEMENT_ARRAY_BUFFER_BINDING) : 0;
                        saved = true;
                    }
                    compactOrGrowRegionUnrestored(effectiveGl, region, region.capacityVertices);
                    totalCompactionCount++;
                    compacted++;
                }
            }
        } catch (Throwable t) {
            primary = t;
            throw rethrowUnchecked(t);
        } finally {
            if (saved) {
                restore = restoreBufferAndVaoState(
                        effectiveGl, savedVao, savedArrayBuf, savedElemBuf, primary, restore);
            }
        }
        if (primary == null && restore != null) {
            throw rethrowUnchecked(restore);
        }
        return compacted;
    }

    /**
     * Unloads all regions, sections, and metadata for dimension {@code dim}, deleting
     * every region VBO and VAO owned by that dimension without leaking handles.
     */
    public void onWorldUnload(int dim, TerrainGl targetGl) {
        advanceLoadEpoch(dim);
        DimensionState[] arr = dimensions;
        int idx = findDimensionIndex(arr, dim);
        if (idx < 0) {
            return;
        }
        DimensionState state = arr[idx];
        int last = arr.length - 1;
        DimensionState[] next;
        if (last == 0) {
            next = EMPTY_DIMENSIONS;
        } else {
            next = new DimensionState[last];
            System.arraycopy(arr, 0, next, 0, idx);
            System.arraycopy(arr, idx + 1, next, idx, last - idx);
        }
        dimensions = next;

        Throwable failure = null;
        for (int i = 0; i < state.activeRegionCount; i++) {
            GpuRegion region = state.activeRegions[i];
            TerrainGl regionGl = resolveCleanupGl(targetGl, region);
            if (regionGl != null) {
                failure = deleteRegionBuffersQuietly(regionGl, region, null, failure);
            } else {
                region.vboId = 0;
                region.vaoId = 0;
                region.entitySidecarVboId = 0;
                region.owningGl = null;
            }
            state.activeRegions[i] = null;
        }
        state.activeRegionCount = 0;
        state.activeSectionCount = 0;
        state.sealedSectionCount = 0;
        if (failure != null) {
            throw rethrowUnchecked(failure);
        }
    }

    /**
     * Deletes every GL buffer, VAO, shared quad EBO, indirect command buffer, and built-in
     * shader program owned by this driver across all dimensions, leaving zero leaked handles.
     */
    public void destroy(TerrainGl targetGl) {
        if (targetGl != null) {
            ensureOwningBackend(targetGl, "destroy");
        }
        TerrainGl effectiveGl = resolveCleanupGl(targetGl, null);
        Throwable failure = null;
        while (dimensions.length > 0) {
            DimensionState[] cur = dimensions;
            int dim = cur[cur.length - 1].dim;
            try {
                onWorldUnload(dim, targetGl);
            } catch (Throwable t) {
                failure = recordRestoreFailure(diag, "destroy.onWorldUnload", null, failure, t);
            }
        }
        if (effectiveGl != null) {
            if (indirectBufferId > 0) {
                int id = indirectBufferId;
                indirectBufferId = 0;
                try {
                    effectiveGl.deleteBuffers(id);
                } catch (Throwable t) {
                    failure = recordRestoreFailure(diag, "destroy.indirectBuffer", null, failure, t);
                }
            }
            if (sharedEboId > 0) {
                int id = sharedEboId;
                sharedEboId = 0;
                sharedEboQuadCapacity = 0;
                sharedEboIsU32 = false;
                try {
                    effectiveGl.deleteBuffers(id);
                } catch (Throwable t) {
                    failure = recordRestoreFailure(diag, "destroy.sharedEbo", null, failure, t);
                }
            }
            if (builtInProgramId > 0) {
                int id = builtInProgramId;
                builtInProgramId = 0;
                activeGlslVersion = 0;
                try {
                    effectiveGl.deleteProgram(id);
                } catch (Throwable t) {
                    failure = recordRestoreFailure(diag, "destroy.builtInProgram", null, failure, t);
                }
            }
        } else {
            indirectBufferId = 0;
            sharedEboId = 0;
            sharedEboQuadCapacity = 0;
            sharedEboIsU32 = false;
            builtInProgramId = 0;
            activeGlslVersion = 0;
        }
        this.owningGl = this.gl;
        Arrays.fill(programCache, null);
        programCacheCursor = 0;
        shaderCompileFailed = false;
        lastStats.resetAll();
        if (failure != null) {
            throw rethrowUnchecked(failure);
        }
    }

    // -----------------------------------------------------------------------
    // Zero-allocation renderPass with 3-level culling and safe GL restore
    // -----------------------------------------------------------------------

    /** Convenience overload rendering {@code pass} with default fog and no external shader bridge. */
    public boolean renderPass(
            int dim,
            int pass,
            double camX,
            double camY,
            double camZ,
            float[] modelView16,
            float[] projection16,
            float[] frustumPlanes24) {
        return renderPass(
                dim, pass, camX, camY, camZ, modelView16, projection16, frustumPlanes24,
                null, 0, 0, null, null);
    }

    /** Convenience overload rendering {@code pass} with optional {@link ShaderGbufferBridge} and stats sink. */
    public boolean renderPass(
            int dim,
            int pass,
            double camX,
            double camY,
            double camZ,
            float[] modelView16,
            float[] projection16,
            float[] frustumPlanes24,
            ShaderGbufferBridge gbufferBridge,
            RenderStats outStats) {
        return renderPass(
                dim, pass, camX, camY, camZ, modelView16, projection16, frustumPlanes24,
                null, 0, 0, gbufferBridge, outStats);
    }

    /**
     * Renders one terrain pass for dimension {@code dim} with per-region coarse frustum culling,
     * per-section frustum and 36-bit CaveGraph BFS occlusion culling, front-to-back (or
     * back-to-front for translucent) ordering, 6-face normal bucket backface culling, and
     * automatic MDI / {@code multiDrawElementsBaseVertex} / {@code drawElementsBaseVertex}
     * dispatch.
     *
     * <p>Performs zero steady-state heap allocations and restores every modified OpenGL binding
     * inside {@code finally} even if a draw call throws.
     *
     * @return {@code false} when disabled, unattached, no sections are loaded in {@code dim}, or
     *         shader creation fails (caller should let vanilla render); {@code true} when Vessel
     *         handled the pass (including when all sections were culled).
     */
    public boolean renderPass(
            int dim,
            int pass,
            double camX,
            double camY,
            double camZ,
            float[] modelView16,
            float[] projection16,
            float[] frustumPlanes24,
            FogParams fog,
            int blockAtlasTex,
            int lightmapTex,
            ShaderGbufferBridge gbufferBridge,
            RenderStats outStats) {
        RenderStats stats = this.lastStats;
        stats.resetFrame();

        TerrainGl targetGl = this.gl;
        DimensionState state = findDimension(dim);
        if (!enabled
                || targetGl == null
                || pass < 0
                || pass >= PASS_COUNT) {
            populateResidentStats(stats, state);
            if (outStats != null && outStats != stats) {
                outStats.copyFrom(stats);
            }
            return false;
        }
        ensureOwningBackend(targetGl, "render");
        if (state == null
                || state.activeRegionCount == 0
                || state.activeSectionCount == 0) {
            populateResidentStats(stats, state);
            if (outStats != null && outStats != stats) {
                outStats.copyFrom(stats);
            }
            return false;
        }

        float[] planes = frustumPlanes24;
        if ((planes == null || planes.length < 24)
                && modelView16 != null
                && modelView16.length >= 16
                && projection16 != null
                && projection16.length >= 16) {
            ShaderGbufferBridge.multiply4x4(projection16, modelView16, scratchVp16);
            VesselAotRuntime.frustumFromViewProj(scratchVp16, scratchPlanes24);
            planes = scratchPlanes24;
        }

        boolean finiteCam = Double.isFinite(camX) && Double.isFinite(camY) && Double.isFinite(camZ);
        int camSx = finiteCam ? floorDiv16(camX) : 0;
        int camSy = finiteCam ? floorDiv16(camY) : 0;
        int camSz = finiteCam ? floorDiv16(camZ) : 0;
        boolean descending = (pass == PASS_TRANSLUCENT);
        int passBucketBase = pass * BUCKETS_PER_PASS;

        // Level 1: per-region coarse camera-relative frustum cull.
        int visRegionCount = 0;
        long usedBytes = 0L;
        long capBytes = 0L;
        int bfsMinSx = camSx;
        int bfsMaxSx = camSx;
        int bfsMinSy = camSy;
        int bfsMaxSy = camSy;
        int bfsMinSz = camSz;
        int bfsMaxSz = camSz;

        ensureVisRegionScratch(state.activeRegionCount);
        for (int i = 0; i < state.activeRegionCount; i++) {
            GpuRegion region = state.activeRegions[i];
            usedBytes += (long) region.usedVertices * VERTEX_BYTES;
            capBytes += (long) region.capacityVertices * VERTEX_BYTES;
            if (region.sectionCount == 0 || region.vaoId == 0) {
                continue;
            }
            double minX = (double) ((long) region.rx * REGION_BLOCKS_X);
            double minY = (double) ((long) region.ry * REGION_BLOCKS_Y);
            double minZ = (double) ((long) region.rz * REGION_BLOCKS_Z);
            boolean visible = VesselAotRuntime.isAabbVisibleCameraRelative(
                    planes,
                    minX,
                    minY,
                    minZ,
                    minX + REGION_BLOCKS_X,
                    minY + REGION_BLOCKS_Y,
                    minZ + REGION_BLOCKS_Z,
                    camX,
                    camY,
                    camZ,
                    VesselAotRuntime.FRUSTUM_EPSILON,
                    VesselAotRuntime.CULL_FLAG_NONE);
            if (!visible) {
                stats.regionsCulled++;
                continue;
            }
            double cx = (minX + REGION_BLOCKS_X * 0.5d) - camX;
            double cy = (minY + REGION_BLOCKS_Y * 0.5d) - camY;
            double cz = (minZ + REGION_BLOCKS_Z * 0.5d) - camZ;
            scratchVisRegions[visRegionCount] = region;
            scratchRegionDistSq[visRegionCount] = finiteCam ? (cx * cx + cy * cy + cz * cz) : 0.0d;
            visRegionCount++;

            int rMinSx = region.rx << REGION_SHIFT_X;
            int rMinSy = region.ry << REGION_SHIFT_Y;
            int rMinSz = region.rz << REGION_SHIFT_Z;
            if (rMinSx < bfsMinSx) bfsMinSx = rMinSx;
            if (rMinSx + REGION_DIM_X - 1 > bfsMaxSx) bfsMaxSx = rMinSx + REGION_DIM_X - 1;
            if (rMinSy < bfsMinSy) bfsMinSy = rMinSy;
            if (rMinSy + REGION_DIM_Y - 1 > bfsMaxSy) bfsMaxSy = rMinSy + REGION_DIM_Y - 1;
            if (rMinSz < bfsMinSz) bfsMinSz = rMinSz;
            if (rMinSz + REGION_DIM_Z - 1 > bfsMaxSz) bfsMaxSz = rMinSz + REGION_DIM_Z - 1;
        }

        stats.regionsVisible = visRegionCount;
        stats.vramBytesUsed = usedBytes;
        stats.vramBytesCapacity = capBytes;
        stats.activeRegions = state.activeRegionCount;
        stats.activeSections = state.activeSectionCount;

        if (visRegionCount == 0) {
            if (outStats != null && outStats != stats) {
                outStats.copyFrom(stats);
            }
            return true;
        }

        if (visRegionCount > 1 && finiteCam) {
            sortRegionsByDistance(scratchVisRegions, scratchRegionDistSq, visRegionCount, descending);
        }

        // Level 2a: 36-bit CaveGraph monotonic BFS when any sealed section exists in the dimension.
        boolean bfsActive = false;
        if (caveCullingEnabled && finiteCam && state.sealedSectionCount > 0) {
            bfsActive = runCaveGraphBfs(
                    state, planes, camX, camY, camZ, camSx, camSy, camSz,
                    bfsMinSx, bfsMaxSx, bfsMinSy, bfsMaxSy, bfsMinSz, bfsMaxSz);
        }

        boolean mdiCap = targetGl.isMdiSupported();
        boolean useMdi = mdiCap && !forceDisableMdi;
        boolean useMultiBaseVertex = !useMdi
                && targetGl.isMultiBaseVertexSupported()
                && !forceDisableMultiBaseVertex;
        int indexType = sharedEboIsU32 ? GL_UNSIGNED_INT : GL_UNSIGNED_SHORT;

        int savedProgram = targetGl.getInteger(GL_CURRENT_PROGRAM);
        int savedVao = targetGl.getInteger(GL_VERTEX_ARRAY_BINDING);
        int savedArrayBuf = targetGl.getInteger(GL_ARRAY_BUFFER_BINDING);
        int savedElemBuf = savedVao != 0 ? targetGl.getInteger(GL_ELEMENT_ARRAY_BUFFER_BINDING) : 0;
        int savedIndirectBuf = mdiCap ? targetGl.getInteger(GL_DRAW_INDIRECT_BUFFER_BINDING) : 0;
        boolean touchTextures = blockAtlasTex > 0 || lightmapTex > 0;
        int savedActiveTex = 0;
        int savedTex0 = 0;
        int savedTex2 = 0;
        boolean activeTexSaved = false;
        boolean tex0Saved = false;
        boolean tex2Saved = false;
        boolean tex0Bound = false;
        boolean tex2Bound = false;

        boolean handled = true;
        boolean indirectBound = false;
        boolean programChanged = false;
        boolean mcEntityGenericSet = false;
        boolean mcEntityGenericNonZero = false;
        int lastBoundVao = -1;
        Throwable primaryFailure = null;
        Throwable restoreFailure = null;

        try {
            int externalProg = resolveExternalProgram(gbufferBridge, pass);
            int activeProg = 0;
            boolean usedExternal;
            if (externalProg > 0 && savedProgram == externalProg) {
                activeProg = savedProgram;
                usedExternal = true;
            } else if (externalProg > 0 && gbufferBridge != null && gbufferBridge.isInFrame()) {
                activeProg = externalProg;
                usedExternal = true;
            } else {
                usedExternal = false;
            }
            if (usedExternal && !shaderPackVertexAdapterCompatible) {
                // Standard shaderpack programs expect vanilla terrain attribute layout rather
                // than packed FastTerrainVertex; decline so vanilla chunk rendering draws it.
                handled = false;
            } else if (!usedExternal) {
                activeProg = ensureBuiltInProgram(targetGl, useMdi, useMultiBaseVertex);
                if (activeProg <= 0) {
                    handled = false;
                }
            }
            if (handled && touchTextures) {
                savedActiveTex = targetGl.getInteger(GL_ACTIVE_TEXTURE);
                activeTexSaved = true;
                if (blockAtlasTex > 0) {
                    targetGl.activeTexture(GL_TEXTURE0 + TEX_UNIT_BLOCK_ATLAS);
                    savedTex0 = targetGl.getInteger(GL_TEXTURE_BINDING_2D);
                    tex0Saved = true;
                }
                if (lightmapTex > 0) {
                    targetGl.activeTexture(GL_TEXTURE0 + TEX_UNIT_LIGHTMAP);
                    savedTex2 = targetGl.getInteger(GL_TEXTURE_BINDING_2D);
                    tex2Saved = true;
                }
            }
            if (handled) {
                stats.usedExternalProgram = usedExternal;

                if (activeProg != savedProgram) {
                    targetGl.useProgram(activeProg);
                    programChanged = true;
                }

                if (blockAtlasTex > 0) {
                    targetGl.activeTexture(GL_TEXTURE0 + TEX_UNIT_BLOCK_ATLAS);
                    tex0Bound = true;
                    targetGl.bindTexture(GL_TEXTURE_2D, blockAtlasTex);
                }
                if (lightmapTex > 0) {
                    targetGl.activeTexture(GL_TEXTURE0 + TEX_UNIT_LIGHTMAP);
                    tex2Bound = true;
                    targetGl.bindTexture(GL_TEXTURE_2D, lightmapTex);
                }

                CachedProgram progInfo = lookupOrInitProgram(targetGl, activeProg, !usedExternal);
                uploadPerPassUniforms(targetGl, progInfo, pass, modelView16, projection16,
                        fog != null ? fog : defaultFog);

                if (useMdi && indirectBufferId == 0) {
                    ensureIndirectBuffer(targetGl);
                    indirectBound = true;
                }

                for (int r = 0; r < visRegionCount; r++) {
                    GpuRegion region = scratchVisRegions[r];
                    int visSecCount = 0;
                    for (int slot = 0; slot < REGION_SECTION_COUNT; slot++) {
                        SectionEntry sec = region.sections[slot];
                        if (sec == null) {
                            continue;
                        }
                        if (!VesselAotRuntime.isSectionVisible(
                                planes, sec.sx, sec.sy, sec.sz, camX, camY, camZ, 0.0d)) {
                            stats.sectionsFrustumCulled++;
                            continue;
                        }
                        if (bfsActive && !bfsVisited.isReachable(sec.key)) {
                            stats.sectionsCaveCulled++;
                            continue;
                        }
                        stats.sectionsVisible++;
                        if (finiteCam) {
                            double dx = (sec.sx * 16.0d + 8.0d) - camX;
                            double dy = (sec.sy * 16.0d + 8.0d) - camY;
                            double dz = (sec.sz * 16.0d + 8.0d) - camZ;
                            scratchSectionDistSq[visSecCount] = dx * dx + dy * dy + dz * dz;
                        } else {
                            scratchSectionDistSq[visSecCount] = 0.0d;
                        }
                        scratchVisSections[visSecCount] = sec;
                        visSecCount++;
                    }
                    if (visSecCount == 0) {
                        continue;
                    }
                    if (visSecCount > 1 && finiteCam) {
                        sortSectionsByDistance(scratchVisSections, scratchSectionDistSq, visSecCount, descending);
                    }

                    int cmdCount = 0;
                    if (useMdi) {
                        indirectBuf.clear();
                    }
                    int passMask = ALL_BUCKET_FACE_MASK << passBucketBase;
                    for (int s = 0; s < visSecCount; s++) {
                        SectionEntry sec = scratchVisSections[s];
                        if ((sec.nonEmptyBucketMask & passMask) == 0) {
                            continue;
                        }
                        int visibleFaces = (backfaceCullingEnabled && finiteCam)
                                ? computeVisibleFaceMask(sec.sx, sec.sy, sec.sz, camSx, camSy, camSz)
                                : ALL_BUCKET_FACE_MASK;
                        for (int face = 0; face < BUCKETS_PER_PASS; face++) {
                            int b = passBucketBase + face;
                            int vCount = sec.bucketVertexCount[b];
                            if (vCount == 0) {
                                continue;
                            }
                            int quads = vCount >>> 2;
                            if ((visibleFaces & (1 << face)) == 0) {
                                stats.facesBackfaceCulled += quads;
                                continue;
                            }
                            int idxCount = quads * INDICES_PER_QUAD;
                            int baseVertex = sec.sliceFirstVertex + sec.bucketFirstVertex[b];
                            if (useMdi) {
                                int off = cmdCount * INDIRECT_COMMAND_BYTES;
                                indirectBuf.putInt(off, idxCount);
                                indirectBuf.putInt(off + 4, 1);
                                indirectBuf.putInt(off + 8, 0);
                                indirectBuf.putInt(off + 12, baseVertex);
                                indirectBuf.putInt(off + 16, 0);
                            } else {
                                scratchCounts[cmdCount] = idxCount;
                                scratchIndices[cmdCount] = 0;
                                scratchBaseVertices[cmdCount] = baseVertex;
                            }
                            cmdCount++;
                            stats.bucketsSubmitted++;
                            stats.quadsDrawn += quads;
                            if (cmdCount == MAX_INDIRECT_COMMANDS) {
                                if (lastBoundVao != region.vaoId) {
                                    targetGl.bindVertexArray(region.vaoId);
                                    lastBoundVao = region.vaoId;
                                    uploadRegionOrigin(targetGl, progInfo, region, camX, camY, camZ);
                                    if (region.entitySidecarVboId == 0 && !mcEntityGenericSet) {
                                        int genericEntityId = (pass == PASS_TRANSLUCENT)
                                                ? defaultWaterEntityId : DEFAULT_MC_ENTITY;
                                        targetGl.vertexAttrib4f(
                                                ShaderGbufferBridge.ATTR_LOC_MC_ENTITY,
                                                (float) genericEntityId, 0.0f, 0.0f, 0.0f);
                                        mcEntityGenericSet = true;
                                        mcEntityGenericNonZero = (genericEntityId != DEFAULT_MC_ENTITY);
                                    }
                                }
                                indirectBound = flushCommands(
                                        targetGl, useMdi, useMultiBaseVertex, indexType,
                                        cmdCount, indirectBound, stats);
                                cmdCount = 0;
                                if (useMdi) {
                                    indirectBuf.clear();
                                }
                            }
                        }
                    }
                    if (cmdCount > 0) {
                        if (lastBoundVao != region.vaoId) {
                            targetGl.bindVertexArray(region.vaoId);
                            lastBoundVao = region.vaoId;
                            uploadRegionOrigin(targetGl, progInfo, region, camX, camY, camZ);
                            if (region.entitySidecarVboId == 0 && !mcEntityGenericSet) {
                                int genericEntityId = (pass == PASS_TRANSLUCENT)
                                        ? defaultWaterEntityId : DEFAULT_MC_ENTITY;
                                targetGl.vertexAttrib4f(
                                        ShaderGbufferBridge.ATTR_LOC_MC_ENTITY,
                                        (float) genericEntityId, 0.0f, 0.0f, 0.0f);
                                mcEntityGenericSet = true;
                                mcEntityGenericNonZero = (genericEntityId != DEFAULT_MC_ENTITY);
                            }
                        }
                        indirectBound = flushCommands(
                                targetGl, useMdi, useMultiBaseVertex, indexType,
                                cmdCount, indirectBound, stats);
                    }
                }
            }
        } catch (Throwable t) {
            primaryFailure = t;
            throw rethrowUnchecked(t);
        } finally {
            // Clear transient object references in scratch arrays so unloaded regions/sections can be collected.
            for (int i = 0; i < visRegionCount; i++) {
                scratchVisRegions[i] = null;
            }
            Arrays.fill(scratchVisSections, null);

            if (mdiCap) {
                try {
                    targetGl.bindBuffer(GL_DRAW_INDIRECT_BUFFER, savedIndirectBuf);
                } catch (Throwable t) {
                    restoreFailure = recordRestoreFailure(
                            diag, "renderPass.indirectBuffer", primaryFailure, restoreFailure, t);
                }
            }
            boolean vaoRestored = false;
            try {
                targetGl.bindVertexArray(savedVao);
                vaoRestored = true;
            } catch (Throwable t) {
                restoreFailure = recordRestoreFailure(
                        diag, "renderPass.vao", primaryFailure, restoreFailure, t);
            }
            if (savedVao != 0 && vaoRestored) {
                try {
                    targetGl.bindBuffer(GL_ELEMENT_ARRAY_BUFFER, savedElemBuf);
                } catch (Throwable t) {
                    restoreFailure = recordRestoreFailure(
                            diag, "renderPass.elementArrayBuffer", primaryFailure, restoreFailure, t);
                }
            }
            try {
                targetGl.bindBuffer(GL_ARRAY_BUFFER, savedArrayBuf);
            } catch (Throwable t) {
                restoreFailure = recordRestoreFailure(
                        diag, "renderPass.arrayBuffer", primaryFailure, restoreFailure, t);
            }
            if (activeTexSaved) {
                if (tex2Saved && tex2Bound) {
                    try {
                        targetGl.activeTexture(GL_TEXTURE0 + TEX_UNIT_LIGHTMAP);
                        targetGl.bindTexture(GL_TEXTURE_2D, savedTex2);
                    } catch (Throwable t) {
                        restoreFailure = recordRestoreFailure(
                                diag, "renderPass.lightmapTex", primaryFailure, restoreFailure, t);
                    }
                }
                if (tex0Saved && tex0Bound) {
                    try {
                        targetGl.activeTexture(GL_TEXTURE0 + TEX_UNIT_BLOCK_ATLAS);
                        targetGl.bindTexture(GL_TEXTURE_2D, savedTex0);
                    } catch (Throwable t) {
                        restoreFailure = recordRestoreFailure(
                                diag, "renderPass.blockAtlasTex", primaryFailure, restoreFailure, t);
                    }
                }
                try {
                    targetGl.activeTexture(savedActiveTex);
                } catch (Throwable t) {
                    restoreFailure = recordRestoreFailure(
                            diag, "renderPass.activeTexture", primaryFailure, restoreFailure, t);
                }
            }
            if (mcEntityGenericNonZero) {
                try {
                    targetGl.vertexAttrib4f(
                            ShaderGbufferBridge.ATTR_LOC_MC_ENTITY, 0.0f, 0.0f, 0.0f, 0.0f);
                } catch (Throwable t) {
                    restoreFailure = recordRestoreFailure(
                            diag, "renderPass.mcEntityAttrib", primaryFailure, restoreFailure, t);
                }
            }
            if (programChanged) {
                try {
                    targetGl.useProgram(savedProgram);
                } catch (Throwable t) {
                    restoreFailure = recordRestoreFailure(
                            diag, "renderPass.program", primaryFailure, restoreFailure, t);
                }
            }
            if (outStats != null && outStats != stats) {
                outStats.copyFrom(stats);
            }
        }
        if (primaryFailure == null && restoreFailure != null) {
            throw rethrowUnchecked(restoreFailure);
        }
        return handled;
    }

    // -----------------------------------------------------------------------
    // Internal rendering, culling, sorting, and shader helpers
    // -----------------------------------------------------------------------

    private boolean flushCommands(
            TerrainGl targetGl,
            boolean useMdi,
            boolean useMultiBaseVertex,
            int indexType,
            int cmdCount,
            boolean indirectBound,
            RenderStats stats) {
        if (useMdi) {
            if (!indirectBound) {
                targetGl.bindBuffer(GL_DRAW_INDIRECT_BUFFER, indirectBufferId);
                indirectBound = true;
            }
            indirectBuf.limit(cmdCount * INDIRECT_COMMAND_BYTES);
            indirectBuf.position(0);
            targetGl.bufferSubData(GL_DRAW_INDIRECT_BUFFER, 0L, indirectBuf);
            targetGl.multiDrawElementsIndirect(
                    GL_TRIANGLES, indexType, 0L, cmdCount, INDIRECT_COMMAND_BYTES);
            stats.drawCalls++;
            stats.usedMdi = true;
        } else if (useMultiBaseVertex) {
            targetGl.multiDrawElementsBaseVertex(
                    GL_TRIANGLES, scratchCounts, indexType, scratchIndices, scratchBaseVertices, cmdCount);
            stats.drawCalls++;
            stats.usedMultiBaseVertex = true;
        } else {
            for (int i = 0; i < cmdCount; i++) {
                targetGl.drawElementsBaseVertex(
                        GL_TRIANGLES,
                        scratchCounts[i],
                        indexType,
                        scratchIndices[i] & 0xFFFFFFFFL,
                        scratchBaseVertices[i]);
                stats.drawCalls++;
            }
        }
        return indirectBound;
    }

    private void uploadRegionOrigin(
            TerrainGl targetGl,
            CachedProgram progInfo,
            GpuRegion region,
            double camX,
            double camY,
            double camZ) {
        if (progInfo.locRegionOrigin >= 0) {
            computeRegionOriginCameraRelative(
                    region.rx, region.ry, region.rz, camX, camY, camZ, scratchOrigin3);
            targetGl.uniform3f(
                    progInfo.locRegionOrigin, scratchOrigin3[0], scratchOrigin3[1], scratchOrigin3[2]);
        }
    }

    private static void copyBucketsToEntry(
            int[] srcFirst, int[] srcCount, boolean legacy24, SectionEntry entry) {
        if (!legacy24) {
            System.arraycopy(srcFirst, 0, entry.bucketFirstVertex, 0, BUCKET_COUNT);
            System.arraycopy(srcCount, 0, entry.bucketVertexCount, 0, BUCKET_COUNT);
            return;
        }
        for (int p = 0; p < PASS_COUNT; p++) {
            int srcBase = p * FACE_COUNT;
            int dstBase = p * BUCKETS_PER_PASS;
            System.arraycopy(srcFirst, srcBase, entry.bucketFirstVertex, dstBase, FACE_COUNT);
            System.arraycopy(srcCount, srcBase, entry.bucketVertexCount, dstBase, FACE_COUNT);
            entry.bucketFirstVertex[dstBase + FACE_UNASSIGNED] = 0;
            entry.bucketVertexCount[dstBase + FACE_UNASSIGNED] = 0;
        }
    }

    private static int computeVisibleFaceMask(int sx, int sy, int sz, int camSx, int camSy, int camSz) {
        int mask = FACE_BIT_UNASSIGNED;
        if (camSy <= sy) mask |= (1 << FACE_DOWN);
        if (camSy >= sy) mask |= (1 << FACE_UP);
        if (camSz <= sz) mask |= (1 << FACE_NORTH);
        if (camSz >= sz) mask |= (1 << FACE_SOUTH);
        if (camSx <= sx) mask |= (1 << FACE_WEST);
        if (camSx >= sx) mask |= (1 << FACE_EAST);
        return mask;
    }

    private boolean runCaveGraphBfs(
            DimensionState state,
            float[] planes,
            double camX,
            double camY,
            double camZ,
            int camSx,
            int camSy,
            int camSz,
            int minSx,
            int maxSx,
            int minSy,
            int maxSy,
            int minSz,
            int maxSz) {
        ensureBfsBuffers();
        BfsVisitedMap map = this.bfsVisited;
        map.clear();

        long seedKey = VesselAotRuntime.packSectionKey(camSx, camSy, camSz);
        map.put(seedKey, BFS_FLAG_REACHABLE | BFS_FLAG_IN_QUEUE | BFS_FLAG_SEED);
        bfsQueueX[0] = camSx;
        bfsQueueY[0] = camSy;
        bfsQueueZ[0] = camSz;
        int head = 0;
        int tail = 1;

        while (head != tail) {
            int sx = bfsQueueX[head];
            int sy = bfsQueueY[head];
            int sz = bfsQueueZ[head];
            head++;
            if (head == MAX_BFS_NODES) {
                head = 0;
            }
            long key = VesselAotRuntime.packSectionKey(sx, sy, sz);
            int val = map.get(key);
            int pending = (val >>> BFS_PENDING_SHIFT) & BFS_FACE_MASK;
            boolean isSeed = (val & BFS_FLAG_SEED) != 0;
            int updated = (val & ~(BFS_FLAG_IN_QUEUE | BFS_FLAG_SEED | (BFS_FACE_MASK << BFS_PENDING_SHIFT)))
                    | pending;
            map.put(key, updated);

            int allowedOut;
            if (isSeed) {
                allowedOut = BFS_FACE_MASK;
            } else {
                long caveMask = lookupCaveMask(state, key);
                if (caveMask == CAVE_VIS_ALL) {
                    allowedOut = BFS_FACE_MASK;
                } else if (caveMask == CAVE_VIS_NONE) {
                    continue;
                } else {
                    allowedOut = 0;
                    for (int f = 0; f < FACE_COUNT; f++) {
                        if ((pending & (1 << f)) != 0) {
                            allowedOut |= (int) ((caveMask >>> (f * FACE_COUNT)) & BFS_FACE_MASK);
                        }
                    }
                    if (allowedOut == 0) {
                        continue;
                    }
                }
            }

            // Monotonic outward traversal (no reversing back along an axis toward the camera section).
            if (sy > camSy || sy - 1 < minSy) allowedOut &= ~(1 << FACE_DOWN);
            if (sy < camSy || sy + 1 > maxSy) allowedOut &= ~(1 << FACE_UP);
            if (sz > camSz || sz - 1 < minSz) allowedOut &= ~(1 << FACE_NORTH);
            if (sz < camSz || sz + 1 > maxSz) allowedOut &= ~(1 << FACE_SOUTH);
            if (sx > camSx || sx - 1 < minSx) allowedOut &= ~(1 << FACE_WEST);
            if (sx < camSx || sx + 1 > maxSx) allowedOut &= ~(1 << FACE_EAST);

            for (int outFace = 0; outFace < FACE_COUNT; outFace++) {
                if ((allowedOut & (1 << outFace)) == 0) {
                    continue;
                }
                int nx = sx + FACE_DX[outFace];
                int ny = sy + FACE_DY[outFace];
                int nz = sz + FACE_DZ[outFace];
                if (!VesselAotRuntime.isSectionVisible(planes, nx, ny, nz, camX, camY, camZ, 0.0d)) {
                    continue;
                }
                int inFace = outFace ^ 1;
                long nKey = VesselAotRuntime.packSectionKey(nx, ny, nz);
                int nVal = map.get(nKey);
                int inBit = 1 << inFace;
                int pendingBit = 1 << (BFS_PENDING_SHIFT + inFace);
                if ((nVal & (inBit | pendingBit)) != 0) {
                    continue;
                }
                nVal |= BFS_FLAG_REACHABLE | pendingBit;
                if ((nVal & BFS_FLAG_IN_QUEUE) == 0) {
                    int nextTail = tail + 1;
                    if (nextTail == MAX_BFS_NODES) {
                        nextTail = 0;
                    }
                    if (nextTail == head) {
                        // Queue full: fail open conservatively so nothing visible is culled.
                        return false;
                    }
                    bfsQueueX[tail] = nx;
                    bfsQueueY[tail] = ny;
                    bfsQueueZ[tail] = nz;
                    tail = nextTail;
                    nVal |= BFS_FLAG_IN_QUEUE;
                }
                if (!map.put(nKey, nVal)) {
                    // Hash map saturated: fail open conservatively.
                    return false;
                }
            }
        }
        return true;
    }

    private static long lookupCaveMask(DimensionState state, long secKey) {
        SectionEntry entry = state.sections.get(secKey);
        if (entry != null) {
            return entry.caveVisMask36;
        }
        return state.emptySealedMasks.get(secKey, CAVE_VIS_ALL);
    }

    private void ensureBfsBuffers() {
        if (bfsVisited == null) {
            bfsVisited = new BfsVisitedMap(BFS_MAP_CAP);
            bfsQueueX = new int[MAX_BFS_NODES];
            bfsQueueY = new int[MAX_BFS_NODES];
            bfsQueueZ = new int[MAX_BFS_NODES];
        }
    }

    private static void sortRegionsByDistance(
            GpuRegion[] items, double[] keys, int count, boolean descending) {
        for (int i = 1; i < count; i++) {
            GpuRegion item = items[i];
            double key = keys[i];
            int j = i - 1;
            while (j >= 0 && (descending ? keys[j] < key : keys[j] > key)) {
                items[j + 1] = items[j];
                keys[j + 1] = keys[j];
                j--;
            }
            items[j + 1] = item;
            keys[j + 1] = key;
        }
    }

    private static void sortSectionsByDistance(
            SectionEntry[] items, double[] keys, int count, boolean descending) {
        for (int i = 1; i < count; i++) {
            SectionEntry item = items[i];
            double key = keys[i];
            int j = i - 1;
            while (j >= 0 && (descending ? keys[j] < key : keys[j] > key)) {
                items[j + 1] = items[j];
                keys[j + 1] = keys[j];
                j--;
            }
            items[j + 1] = item;
            keys[j + 1] = key;
        }
    }

    private static int resolveExternalProgram(ShaderGbufferBridge bridge, int pass) {
        if (bridge == null || !bridge.isEnabled()) {
            return 0;
        }
        int stage = bridge.isInShadowPass() ? shadowStageForPass(pass) : terrainStageForPass(pass);
        int prog = bridge.getResolvedProgramId(stage);
        if (prog > 0) {
            return prog;
        }
        int curStage = bridge.getCurrentStage();
        if (curStage == ShaderGbufferBridge.STAGE_GBUFFERS_TERRAIN
                || curStage == ShaderGbufferBridge.STAGE_GBUFFERS_WATER
                || ShaderGbufferBridge.isShadowStage(curStage)) {
            return bridge.getResolvedProgramId(curStage);
        }
        return 0;
    }

    private static int terrainStageForPass(int pass) {
        return pass == PASS_TRANSLUCENT
                ? ShaderGbufferBridge.STAGE_GBUFFERS_WATER
                : ShaderGbufferBridge.STAGE_GBUFFERS_TERRAIN;
    }

    private static int shadowStageForPass(int pass) {
        switch (pass) {
            case PASS_CUTOUT_MIPPED:
            case PASS_CUTOUT:
                return ShaderGbufferBridge.STAGE_SHADOW_CUTOUT;
            case PASS_TRANSLUCENT:
                return ShaderGbufferBridge.STAGE_SHADOW_WATER;
            default:
                return ShaderGbufferBridge.STAGE_SHADOW_SOLID;
        }
    }

    private int ensureBuiltInProgram(TerrainGl targetGl, boolean useMdi, boolean useMultiBaseVertex) {
        if (builtInProgramId > 0) {
            return builtInProgramId;
        }
        if (shaderCompileFailed) {
            return 0;
        }
        int[] order;
        if (useMdi) {
            order = new int[] { GLSL_430, GLSL_410, GLSL_330 };
        } else if (useMultiBaseVertex) {
            order = new int[] { GLSL_410, GLSL_330 };
        } else {
            order = new int[] { GLSL_330, GLSL_410 };
        }
        for (int i = 0; i < order.length; i++) {
            int ver = order[i];
            int prog = targetGl.createProgram(vertexShaderSource(ver), fragmentShaderSource(ver));
            if (prog > 0) {
                builtInProgramId = prog;
                activeGlslVersion = ver;
                this.owningGl = targetGl;
                return prog;
            }
        }
        shaderCompileFailed = true;
        logWarn(diag, "VESSEL_SHADER_COMPILE_FAILED",
                "Failed to compile built-in Vessel terrain shader for GLSL 430/410/330");
        return 0;
    }

    private CachedProgram lookupOrInitProgram(
            TerrainGl targetGl, int programId, boolean bindDefaultSamplers) {
        for (int i = 0; i < PROGRAM_CACHE_SIZE; i++) {
            CachedProgram cp = programCache[i];
            if (cp != null && cp.programId == programId) {
                return cp;
            }
        }
        CachedProgram cp = new CachedProgram(programId);
        cp.locModelView = targetGl.getUniformLocation(programId, "u_ModelView");
        cp.locProjection = targetGl.getUniformLocation(programId, "u_Projection");
        cp.locRegionOrigin = targetGl.getUniformLocation(programId, "u_RegionOrigin");
        cp.locAlphaCutoff = targetGl.getUniformLocation(programId, "u_AlphaCutoff");
        cp.locBlockAtlas = targetGl.getUniformLocation(programId, "u_BlockAtlas");
        cp.locLightmap = targetGl.getUniformLocation(programId, "u_Lightmap");
        cp.locFogColor = targetGl.getUniformLocation(programId, "u_FogColor");
        cp.locFogStart = targetGl.getUniformLocation(programId, "u_FogStart");
        cp.locFogEnd = targetGl.getUniformLocation(programId, "u_FogEnd");
        cp.locFogShape = targetGl.getUniformLocation(programId, "u_FogShape");

        if (bindDefaultSamplers) {
            if (cp.locBlockAtlas >= 0) {
                targetGl.uniform1i(cp.locBlockAtlas, TEX_UNIT_BLOCK_ATLAS);
            }
            if (cp.locLightmap >= 0) {
                targetGl.uniform1i(cp.locLightmap, TEX_UNIT_LIGHTMAP);
            }
        }
        // Populate static region-local chunk offsets once per program (zero per-frame uploads).
        int loc0 = targetGl.getUniformLocation(programId, CHUNK_OFFSET_UNIFORM_NAMES[0]);
        if (loc0 >= 0) {
            for (int slot = 0; slot < REGION_SECTION_COUNT; slot++) {
                int loc = slot == 0
                        ? loc0
                        : targetGl.getUniformLocation(programId, CHUNK_OFFSET_UNIFORM_NAMES[slot]);
                if (loc >= 0) {
                    targetGl.uniform3f(
                            loc,
                            (float) slotOffsetX(slot),
                            (float) slotOffsetY(slot),
                            (float) slotOffsetZ(slot));
                }
            }
        }
        programCache[programCacheCursor] = cp;
        programCacheCursor = (programCacheCursor + 1) % PROGRAM_CACHE_SIZE;
        return cp;
    }

    private static void uploadPerPassUniforms(
            TerrainGl targetGl,
            CachedProgram cp,
            int pass,
            float[] modelView16,
            float[] projection16,
            FogParams fog) {
        if (cp.locModelView >= 0 && modelView16 != null && modelView16.length >= 16) {
            targetGl.uniformMatrix4fv(cp.locModelView, false, modelView16);
        }
        if (cp.locProjection >= 0 && projection16 != null && projection16.length >= 16) {
            targetGl.uniformMatrix4fv(cp.locProjection, false, projection16);
        }
        if (cp.locAlphaCutoff >= 0) {
            targetGl.uniform1f(cp.locAlphaCutoff, alphaCutoffForPass(pass));
        }
        if (fog != null) {
            if (cp.locFogColor >= 0) {
                targetGl.uniform4f(cp.locFogColor, fog.r, fog.g, fog.b, fog.a);
            }
            if (cp.locFogStart >= 0) {
                targetGl.uniform1f(cp.locFogStart, fog.start);
            }
            if (cp.locFogEnd >= 0) {
                targetGl.uniform1f(cp.locFogEnd, fog.end);
            }
            if (cp.locFogShape >= 0) {
                targetGl.uniform1i(cp.locFogShape, fog.shape);
            }
        }
    }

    private void ensureIndirectBuffer(TerrainGl targetGl) {
        if (indirectBufferId != 0) {
            return;
        }
        int id = targetGl.genBuffers();
        try {
            targetGl.bindBuffer(GL_DRAW_INDIRECT_BUFFER, id);
            targetGl.bufferData(
                    GL_DRAW_INDIRECT_BUFFER,
                    (long) MAX_INDIRECT_COMMANDS * INDIRECT_COMMAND_BYTES,
                    GL_STREAM_DRAW);
            indirectBufferId = id;
            this.owningGl = targetGl;
        } catch (Throwable t) {
            try {
                targetGl.deleteBuffers(id);
            } catch (Throwable suppressed) {
                t.addSuppressed(suppressed);
            }
            throw rethrowUnchecked(t);
        }
    }

    private void ensureSharedEboUnrestored(TerrainGl targetGl, int requiredQuads) {
        if (sharedEboId != 0 && sharedEboQuadCapacity >= requiredQuads) {
            return;
        }
        int clampedReq = Math.min(MAX_REGION_QUADS, Math.max(1, requiredQuads));
        int newCap;
        if (sharedEboQuadCapacity == 0) {
            newCap = INITIAL_EBO_QUADS;
            while (newCap < clampedReq) {
                newCap <<= 1;
            }
        } else {
            newCap = sharedEboQuadCapacity;
            while (newCap < clampedReq) {
                if (newCap < MAX_U16_QUADS && (newCap << 1) > MAX_U16_QUADS) {
                    newCap = MAX_U16_QUADS;
                } else {
                    newCap <<= 1;
                }
            }
        }
        if (clampedReq <= MAX_U16_QUADS && newCap > MAX_U16_QUADS) {
            newCap = MAX_U16_QUADS;
        }
        if (newCap > MAX_REGION_QUADS) {
            newCap = MAX_REGION_QUADS;
        }
        boolean useU32 = newCap > MAX_U16_QUADS;
        int indexBytes = useU32 ? 4 : 2;
        long totalBytes = (long) newCap * INDICES_PER_QUAD * indexBytes;

        int oldEbo = sharedEboId;
        int newEbo = 0;
        int reboundCount = 0;
        int currentRebindVao = 0;
        int savedArrayBuf = targetGl.getInteger(GL_ARRAY_BUFFER_BINDING);
        Throwable primary = null;
        Throwable restore = null;
        try {
            // Allocate and fully populate a separate replacement buffer before touching sharedEboId
            // or any live region VAO, so any bufferData/bufferSubData failure leaves the old EBO
            // store, capacity, index type, and region VAO bindings completely intact.
            newEbo = targetGl.genBuffers();
            if (newEbo <= 0) {
                newEbo = 0;
                throw new IllegalStateException("genBuffers returned invalid handle for shared quad EBO");
            }
            // Upload via GL_ARRAY_BUFFER (never GL_ELEMENT_ARRAY_BUFFER) so initialization and
            // growth remain valid when VAO 0 is bound on strict OpenGL Core contexts without
            // mutating any caller VAO's element array buffer binding.
            targetGl.bindBuffer(GL_ARRAY_BUFFER, newEbo);
            if (eboStageBuf == null) {
                eboStageBuf = ByteBuffer.allocateDirect(EBO_STAGE_QUADS * INDICES_PER_QUAD * 4)
                        .order(ByteOrder.nativeOrder());
            }
            if (newCap <= EBO_STAGE_QUADS) {
                fillQuadIndices(eboStageBuf, 0, newCap, useU32);
                targetGl.bufferData(GL_ARRAY_BUFFER, eboStageBuf, GL_STATIC_DRAW);
            } else {
                targetGl.bufferData(GL_ARRAY_BUFFER, totalBytes, GL_STATIC_DRAW);
                int quadOffset = 0;
                while (quadOffset < newCap) {
                    int batch = Math.min(EBO_STAGE_QUADS, newCap - quadOffset);
                    fillQuadIndices(eboStageBuf, quadOffset, batch, useU32);
                    long byteOffset = (long) quadOffset * INDICES_PER_QUAD * indexBytes;
                    targetGl.bufferSubData(GL_ARRAY_BUFFER, byteOffset, eboStageBuf);
                    quadOffset += batch;
                }
            }
            // Rebind every live region VAO (strictly > 0, never VAO 0) from oldEbo to newEbo
            // before publishing newEbo and retiring oldEbo.
            if (oldEbo > 0) {
                DimensionState[] arr = dimensions;
                for (int d = 0; d < arr.length; d++) {
                    DimensionState state = arr[d];
                    for (int i = 0; i < state.activeRegionCount; i++) {
                        int vao = state.activeRegions[i].vaoId;
                        if (vao > 0) {
                            targetGl.bindVertexArray(vao);
                            currentRebindVao = vao;
                            targetGl.bindBuffer(GL_ELEMENT_ARRAY_BUFFER, newEbo);
                            currentRebindVao = 0;
                            reboundCount++;
                        }
                    }
                }
            }
            // Publish new EBO ownership before deleting oldEbo so a deleteBuffers failure neither
            // deletes the live newEbo nor rolls VAOs back to oldEbo.
            sharedEboId = newEbo;
            sharedEboQuadCapacity = newCap;
            sharedEboIsU32 = useU32;
            this.owningGl = targetGl;
            newEbo = 0;
            reboundCount = 0;
            if (oldEbo > 0) {
                targetGl.deleteBuffers(oldEbo);
            }
        } catch (Throwable t) {
            primary = t;
            if (oldEbo > 0 && (reboundCount > 0 || currentRebindVao > 0)) {
                rollbackRegionVaoEbos(targetGl, oldEbo, reboundCount, currentRebindVao, t);
            }
            if (newEbo > 0) {
                try {
                    targetGl.deleteBuffers(newEbo);
                } catch (Throwable suppressed) {
                    recordRestoreFailure(diag, "sharedEbo.deleteFailedNew", t, null, suppressed);
                }
            }
            throw rethrowUnchecked(t);
        } finally {
            int arrayToRestore = remapReplacedBuffer(savedArrayBuf, oldEbo, sharedEboId);
            try {
                targetGl.bindBuffer(GL_ARRAY_BUFFER, arrayToRestore);
            } catch (Throwable t) {
                restore = recordRestoreFailure(diag, "sharedEbo.arrayBuffer", primary, restore, t);
            }
        }
        if (primary == null && restore != null) {
            throw rethrowUnchecked(restore);
        }
    }

    private void rollbackRegionVaoEbos(
            TerrainGl targetGl, int oldEbo, int reboundCount, int currentRebindVao, Throwable primary) {
        if (currentRebindVao > 0) {
            try {
                targetGl.bindVertexArray(currentRebindVao);
                targetGl.bindBuffer(GL_ELEMENT_ARRAY_BUFFER, oldEbo);
            } catch (Throwable suppressed) {
                recordRestoreFailure(diag, "sharedEbo.rollbackCurrentVao", primary, null, suppressed);
            }
        }
        int remaining = reboundCount;
        DimensionState[] arr = dimensions;
        for (int d = 0; d < arr.length && remaining > 0; d++) {
            DimensionState state = arr[d];
            for (int i = 0; i < state.activeRegionCount && remaining > 0; i++) {
                int vao = state.activeRegions[i].vaoId;
                if (vao > 0) {
                    remaining--;
                    try {
                        targetGl.bindVertexArray(vao);
                        targetGl.bindBuffer(GL_ELEMENT_ARRAY_BUFFER, oldEbo);
                    } catch (Throwable suppressed) {
                        recordRestoreFailure(diag, "sharedEbo.rollbackVao", primary, null, suppressed);
                    }
                }
            }
        }
    }

    private static void fillQuadIndices(ByteBuffer dst, int startQuad, int quadCount, boolean useU32) {
        dst.clear();
        if (useU32) {
            for (int q = 0; q < quadCount; q++) {
                int base = (startQuad + q) * VERTS_PER_QUAD;
                dst.putInt(base);
                dst.putInt(base + 1);
                dst.putInt(base + 2);
                dst.putInt(base);
                dst.putInt(base + 2);
                dst.putInt(base + 3);
            }
        } else {
            for (int q = 0; q < quadCount; q++) {
                int base = (startQuad + q) * VERTS_PER_QUAD;
                dst.putShort((short) base);
                dst.putShort((short) (base + 1));
                dst.putShort((short) (base + 2));
                dst.putShort((short) base);
                dst.putShort((short) (base + 2));
                dst.putShort((short) (base + 3));
            }
        }
        dst.flip();
    }

    private void allocateFreshRegionBuffersUnrestored(
            TerrainGl targetGl, GpuRegion region, int capacityVertices) {
        int vbo = 0;
        int vao = 0;
        try {
            vbo = targetGl.genBuffers();
            targetGl.bindBuffer(GL_ARRAY_BUFFER, vbo);
            targetGl.bufferData(GL_ARRAY_BUFFER, (long) capacityVertices * VERTEX_BYTES, GL_DYNAMIC_DRAW);
            vao = targetGl.genVertexArrays();
            configureRegionVao(targetGl, vao, vbo, sharedEboId);
            region.vboId = vbo;
            region.vaoId = vao;
            region.owningGl = targetGl;
            this.owningGl = targetGl;
            region.resetFreeList(capacityVertices, 0);
        } catch (Throwable t) {
            if (vao > 0) {
                try {
                    targetGl.deleteVertexArrays(vao);
                } catch (Throwable suppressed) {
                    t.addSuppressed(suppressed);
                }
            }
            if (vbo > 0) {
                try {
                    targetGl.deleteBuffers(vbo);
                } catch (Throwable suppressed) {
                    t.addSuppressed(suppressed);
                }
            }
            throw rethrowUnchecked(t);
        }
    }

    private void compactOrGrowRegionUnrestored(
            TerrainGl targetGl, GpuRegion region, int newCapacityVertices) {
        int oldVbo = region.vboId;
        int savedCopyRead = targetGl.getInteger(GL_COPY_READ_BUFFER_BINDING);
        int savedCopyWrite = targetGl.getInteger(GL_COPY_WRITE_BUFFER_BINDING);
        int newVbo = 0;
        Throwable primary = null;
        try {
            newVbo = targetGl.genBuffers();
            targetGl.bindBuffer(GL_COPY_WRITE_BUFFER, newVbo);
            targetGl.bufferData(
                    GL_COPY_WRITE_BUFFER, (long) newCapacityVertices * VERTEX_BYTES, GL_DYNAMIC_DRAW);
            int cursor = 0;
            if (oldVbo != 0 && region.usedVertices > 0) {
                targetGl.bindBuffer(GL_COPY_READ_BUFFER, oldVbo);
                for (int slot = 0; slot < REGION_SECTION_COUNT; slot++) {
                    SectionEntry sec = region.sections[slot];
                    if (sec != null && sec.vertexCount > 0) {
                        targetGl.copyBufferSubData(
                                GL_COPY_READ_BUFFER,
                                GL_COPY_WRITE_BUFFER,
                                (long) sec.sliceFirstVertex * VERTEX_BYTES,
                                (long) cursor * VERTEX_BYTES,
                                (long) sec.vertexCount * VERTEX_BYTES);
                        cursor += sec.vertexCount;
                    }
                }
            }
            configureRegionVao(targetGl, region.vaoId, newVbo, sharedEboId);
            // Commit updated slice offsets only after GL copy and VAO rebind succeed.
            int commitCursor = 0;
            for (int slot = 0; slot < REGION_SECTION_COUNT; slot++) {
                SectionEntry sec = region.sections[slot];
                if (sec != null && sec.vertexCount > 0) {
                    sec.sliceFirstVertex = commitCursor;
                    commitCursor += sec.vertexCount;
                }
            }
            region.vboId = newVbo;
            region.entitySidecarVboId = 0;
            region.owningGl = targetGl;
            region.resetFreeList(newCapacityVertices, commitCursor);
            newVbo = 0;
            if (oldVbo != 0) {
                targetGl.deleteBuffers(oldVbo);
            }
        } catch (Throwable t) {
            primary = t;
            if (newVbo > 0) {
                try {
                    targetGl.deleteBuffers(newVbo);
                } catch (Throwable suppressed) {
                    t.addSuppressed(suppressed);
                }
            }
            throw rethrowUnchecked(t);
        } finally {
            try {
                targetGl.bindBuffer(GL_COPY_READ_BUFFER, savedCopyRead);
            } catch (Throwable t) {
                recordRestoreFailure(diag, "region.copyReadBuffer", primary, null, t);
            }
            try {
                targetGl.bindBuffer(GL_COPY_WRITE_BUFFER, savedCopyWrite);
            } catch (Throwable t) {
                recordRestoreFailure(diag, "region.copyWriteBuffer", primary, null, t);
            }
        }
    }

    /**
     * Stages a replacement VBO when {@code region.usedVertices + newVertexCount > MAX_REGION_VERTICES}
     * prevents old and replacement slices from coexisting in the same VBO. Copies all other live
     * sections and uploads {@code packedVertices20B} into the new VBO before switching the region VAO
     * and deleting the old VBO so any failure leaves the prior section intact.
     */
    private int compactOrGrowReplacingSlotUnrestored(
            TerrainGl targetGl,
            GpuRegion region,
            int newCapacityVertices,
            int replacedSlot,
            int newVertexCount,
            ByteBuffer packedVertices20B) {
        int oldVbo = region.vboId;
        int savedCopyRead = targetGl.getInteger(GL_COPY_READ_BUFFER_BINDING);
        int savedCopyWrite = targetGl.getInteger(GL_COPY_WRITE_BUFFER_BINDING);
        int newVbo = 0;
        Throwable primary = null;
        Throwable restore = null;
        try {
            newVbo = targetGl.genBuffers();
            targetGl.bindBuffer(GL_COPY_WRITE_BUFFER, newVbo);
            targetGl.bufferData(
                    GL_COPY_WRITE_BUFFER, (long) newCapacityVertices * VERTEX_BYTES, GL_DYNAMIC_DRAW);
            int cursor = 0;
            if (oldVbo != 0) {
                boolean readBound = false;
                for (int slot = 0; slot < REGION_SECTION_COUNT; slot++) {
                    if (slot == replacedSlot) {
                        continue;
                    }
                    SectionEntry sec = region.sections[slot];
                    if (sec != null && sec.vertexCount > 0) {
                        if (!readBound) {
                            targetGl.bindBuffer(GL_COPY_READ_BUFFER, oldVbo);
                            readBound = true;
                        }
                        targetGl.copyBufferSubData(
                                GL_COPY_READ_BUFFER,
                                GL_COPY_WRITE_BUFFER,
                                (long) sec.sliceFirstVertex * VERTEX_BYTES,
                                (long) cursor * VERTEX_BYTES,
                                (long) sec.vertexCount * VERTEX_BYTES);
                        cursor += sec.vertexCount;
                    }
                }
            }
            int newFirst = cursor;
            targetGl.bindBuffer(GL_ARRAY_BUFFER, newVbo);
            uploadBufferData(targetGl, (long) newFirst * VERTEX_BYTES, packedVertices20B);
            configureRegionVao(targetGl, region.vaoId, newVbo, sharedEboId);
            int commitCursor = 0;
            for (int slot = 0; slot < REGION_SECTION_COUNT; slot++) {
                if (slot == replacedSlot) {
                    continue;
                }
                SectionEntry sec = region.sections[slot];
                if (sec != null && sec.vertexCount > 0) {
                    sec.sliceFirstVertex = commitCursor;
                    commitCursor += sec.vertexCount;
                }
            }
            region.vboId = newVbo;
            region.entitySidecarVboId = 0;
            region.owningGl = targetGl;
            region.resetFreeList(newCapacityVertices, commitCursor + newVertexCount);
            newVbo = 0;
            if (oldVbo != 0) {
                targetGl.deleteBuffers(oldVbo);
            }
            return newFirst;
        } catch (Throwable t) {
            primary = t;
            if (newVbo > 0) {
                try {
                    targetGl.deleteBuffers(newVbo);
                } catch (Throwable suppressed) {
                    t.addSuppressed(suppressed);
                }
            }
            throw rethrowUnchecked(t);
        } finally {
            try {
                targetGl.bindBuffer(GL_COPY_READ_BUFFER, savedCopyRead);
            } catch (Throwable t) {
                restore = recordRestoreFailure(diag, "region.copyReadBuffer", primary, restore, t);
            }
            try {
                targetGl.bindBuffer(GL_COPY_WRITE_BUFFER, savedCopyWrite);
            } catch (Throwable t) {
                restore = recordRestoreFailure(diag, "region.copyWriteBuffer", primary, restore, t);
            }
        }
    }

    private static void configureRegionVao(TerrainGl targetGl, int vao, int vbo, int ebo) {
        if (vao <= 0) {
            throw new IllegalStateException("Cannot attach GL_ELEMENT_ARRAY_BUFFER to VAO 0");
        }
        targetGl.bindVertexArray(vao);
        targetGl.bindBuffer(GL_ARRAY_BUFFER, vbo);
        targetGl.bindBuffer(GL_ELEMENT_ARRAY_BUFFER, ebo);
        // loc 0: u16x3 pos (offset 0) + u16 chunk_draw_id (offset 6) as uvec4 integer.
        targetGl.enableVertexAttribArray(0);
        targetGl.vertexAttribIPointer(0, 4, GL_UNSIGNED_SHORT, VERTEX_BYTES, 0L);
        // loc 1: u8x4 normalized color_abgr8 (offset 8).
        targetGl.enableVertexAttribArray(1);
        targetGl.vertexAttribPointer(1, 4, GL_UNSIGNED_BYTE, true, VERTEX_BYTES, 8L);
        // loc 2: u16x2 normalized atlas UV (offset 12).
        targetGl.enableVertexAttribArray(2);
        targetGl.vertexAttribPointer(2, 2, GL_UNSIGNED_SHORT, true, VERTEX_BYTES, 12L);
        // loc 3: u8x2 normalized light_uv2 (offset 16), mapped via (uv2 + 8.0) / 256.0 in shader.
        targetGl.enableVertexAttribArray(3);
        targetGl.vertexAttribPointer(3, 2, GL_UNSIGNED_BYTE, true, VERTEX_BYTES, 16L);
        // loc 4: u8x2 integer (material_bits, facing) (offset 18).
        targetGl.enableVertexAttribArray(4);
        targetGl.vertexAttribIPointer(4, 2, GL_UNSIGNED_BYTE, VERTEX_BYTES, 18L);
        // loc 5 (mc_Entity) must not alias byte offset 6 (a_PosChunkId.w / chunk_id).
        // Keep it disabled unless a separate per-vertex u16 sidecar VBO is attached.
        targetGl.disableVertexAttribArray(ShaderGbufferBridge.ATTR_LOC_MC_ENTITY);
    }

    private void uploadBufferData(TerrainGl targetGl, long offsetBytes, ByteBuffer src) {
        if (src.isDirect()) {
            targetGl.bufferSubData(GL_ARRAY_BUFFER, offsetBytes, src);
            return;
        }
        if (uploadStageBuf == null) {
            uploadStageBuf = ByteBuffer.allocateDirect(UPLOAD_STAGE_BYTES).order(ByteOrder.nativeOrder());
            uploadStageHeap = new byte[UPLOAD_STAGE_BYTES];
        }
        int remaining = src.remaining();
        long dstOff = offsetBytes;
        while (remaining > 0) {
            int chunk = Math.min(UPLOAD_STAGE_BYTES, remaining);
            src.get(uploadStageHeap, 0, chunk);
            uploadStageBuf.clear();
            uploadStageBuf.put(uploadStageHeap, 0, chunk);
            uploadStageBuf.flip();
            targetGl.bufferSubData(GL_ARRAY_BUFFER, dstOff, uploadStageBuf);
            dstOff += chunk;
            remaining -= chunk;
        }
    }

    private static int computeGrownCapacity(
            int currentCap, int usedVertices, int neededVertices, int initialCap) {
        int minRequired = usedVertices + neededVertices;
        if (minRequired > MAX_REGION_VERTICES) {
            return MAX_REGION_VERTICES;
        }
        int cap = currentCap > 0 ? currentCap : initialCap;
        while (cap < minRequired) {
            if (cap >= MAX_REGION_VERTICES / 2) {
                return MAX_REGION_VERTICES;
            }
            cap <<= 1;
        }
        return cap;
    }

    private boolean removeSectionFromRegion(
            TerrainGl targetGl, DimensionState state, GpuRegion region, int slot, long secKey) {
        SectionEntry entry = region.sections[slot];
        if (entry == null) {
            return false;
        }
        region.sections[slot] = null;
        region.sectionCount--;
        state.activeSectionCount--;
        state.sections.remove(secKey);
        if (entry.caveVisMask36 != CAVE_VIS_ALL) {
            state.sealedSectionCount--;
        }
        region.freeSlice(entry.sliceFirstVertex, entry.vertexCount);
        if (region.sectionCount == 0) {
            long regKey = VesselAotRuntime.packSectionKey(region.rx, region.ry, region.rz);
            state.removeRegion(regKey, region);
            if (targetGl != null) {
                Throwable failure = deleteRegionBuffersQuietly(targetGl, region, null, null);
                if (failure != null) {
                    throw rethrowUnchecked(failure);
                }
            }
            return true;
        }
        return false;
    }

    private static void updateEmptySealedMask(DimensionState state, long secKey, long maskedCave) {
        boolean had = state.emptySealedMasks.containsKey(secKey);
        if (maskedCave == CAVE_VIS_ALL) {
            if (had) {
                state.emptySealedMasks.remove(secKey);
                state.sealedSectionCount--;
            }
        } else {
            state.emptySealedMasks.put(secKey, maskedCave);
            if (!had) {
                state.sealedSectionCount++;
            }
        }
    }

    private static boolean clearEmptySealedMask(DimensionState state, long secKey) {
        if (state.emptySealedMasks.remove(secKey)) {
            state.sealedSectionCount--;
            return true;
        }
        return false;
    }

    private TerrainGl resolveCleanupGl(TerrainGl targetGl, GpuRegion region) {
        if (region != null && region.owningGl != null) {
            return region.owningGl;
        }
        TerrainGl owner = this.owningGl;
        if (owner != null) {
            return owner;
        }
        if (targetGl != null) {
            return targetGl;
        }
        return this.gl;
    }

    private static long packColumnKey(int cx, int cz) {
        return (((long) cx & 0xFFFFFFFFL) << 32) | ((long) cz & 0xFFFFFFFFL);
    }

    private static boolean isStaleAgainstUnloadWatermarks(
            DimensionState state, long secKey, int sx, int sz, long generation, boolean isLive) {
        if (state.unloadedSectionGenerations.containsKey(secKey)) {
            long wm = state.unloadedSectionGenerations.get(secKey, Long.MIN_VALUE);
            if (generation <= wm) {
                return true;
            }
        } else if (!isLive && state.unloadedSectionGenerations.isAtOrBelowEvictedFloor(generation)) {
            return true;
        }
        long colKey = packColumnKey(sx, sz);
        if (state.unloadedColumnGenerations.containsKey(colKey)) {
            long cwm = state.unloadedColumnGenerations.get(colKey, Long.MIN_VALUE);
            if (generation <= cwm) {
                return true;
            }
        } else if (!isLive && state.unloadedColumnGenerations.isAtOrBelowEvictedFloor(generation)) {
            return true;
        }
        return false;
    }

    private static boolean tombstoneAndRemoveGeneration(
            DimensionState state,
            long secKey,
            long entryGen,
            boolean hasWatermark,
            long explicitWatermark) {
        boolean had = state.sectionGenerations.containsKey(secKey);
        if (!had && entryGen == Long.MIN_VALUE) {
            return false;
        }
        long prevGen = had ? state.sectionGenerations.get(secKey, Long.MIN_VALUE) : Long.MIN_VALUE;
        if (had) {
            state.sectionGenerations.remove(secKey);
        }
        long wm = had ? Math.max(prevGen, entryGen) : entryGen;
        if (hasWatermark) {
            wm = Math.max(wm, explicitWatermark);
        }
        state.unloadedSectionGenerations.putMax(secKey, wm);
        return had;
    }

    private static int purgeColumnFromLongMaps(
            DimensionState state, int cx, int cz, boolean hasWatermark, long explicitWatermark) {
        int removed = state.sectionGenerations.removeColumnIntoTombstones(
                cx, cz, state.unloadedSectionGenerations, hasWatermark, explicitWatermark);
        int sealedRemoved = state.emptySealedMasks.removeColumn(cx, cz);
        state.sealedSectionCount -= sealedRemoved;
        return Math.max(removed, sealedRemoved);
    }

    private Throwable deleteRegionBuffersQuietly(
            TerrainGl targetGl, GpuRegion region, Throwable primary, Throwable firstRestore) {
        int vao = region.vaoId;
        int vbo = region.vboId;
        region.vaoId = 0;
        region.vboId = 0;
        region.entitySidecarVboId = 0;
        region.owningGl = null;
        region.capacityVertices = 0;
        region.usedVertices = 0;
        region.freeSpanCount = 0;
        if (vao > 0) {
            try {
                targetGl.deleteVertexArrays(vao);
            } catch (Throwable t) {
                firstRestore = recordRestoreFailure(diag, "region.deleteVao", primary, firstRestore, t);
            }
        }
        if (vbo > 0) {
            try {
                targetGl.deleteBuffers(vbo);
            } catch (Throwable t) {
                firstRestore = recordRestoreFailure(diag, "region.deleteVbo", primary, firstRestore, t);
            }
        }
        return firstRestore;
    }

    private Throwable restoreBufferAndVaoState(
            TerrainGl targetGl,
            int savedVao,
            int savedArrayBuf,
            int savedElemBuf,
            Throwable primary,
            Throwable firstRestore) {
        boolean vaoRestored = false;
        try {
            targetGl.bindVertexArray(savedVao);
            vaoRestored = true;
        } catch (Throwable t) {
            firstRestore = recordRestoreFailure(diag, "restore.vao", primary, firstRestore, t);
        }
        if (savedVao != 0 && vaoRestored) {
            try {
                targetGl.bindBuffer(GL_ELEMENT_ARRAY_BUFFER, savedElemBuf);
            } catch (Throwable t) {
                firstRestore = recordRestoreFailure(diag, "restore.elementArrayBuffer", primary, firstRestore, t);
            }
        }
        try {
            targetGl.bindBuffer(GL_ARRAY_BUFFER, savedArrayBuf);
        } catch (Throwable t) {
            firstRestore = recordRestoreFailure(diag, "restore.arrayBuffer", primary, firstRestore, t);
        }
        return firstRestore;
    }

    private void populateResidentStats(RenderStats stats, DimensionState state) {
        if (state == null) {
            return;
        }
        long used = 0L;
        long cap = 0L;
        for (int i = 0; i < state.activeRegionCount; i++) {
            GpuRegion r = state.activeRegions[i];
            used += (long) r.usedVertices * VERTEX_BYTES;
            cap += (long) r.capacityVertices * VERTEX_BYTES;
        }
        stats.vramBytesUsed = used;
        stats.vramBytesCapacity = cap;
        stats.activeRegions = state.activeRegionCount;
        stats.activeSections = state.activeSectionCount;
    }

    private void ensureVisRegionScratch(int needed) {
        if (scratchVisRegions.length < needed) {
            int cap = scratchVisRegions.length;
            while (cap < needed) {
                cap <<= 1;
            }
            scratchVisRegions = new GpuRegion[cap];
            scratchRegionDistSq = new double[cap];
        }
    }

    private static int remapReplacedBuffer(int savedBuf, int previousSharedEbo, int currentSharedEbo) {
        return (previousSharedEbo > 0 && savedBuf == previousSharedEbo && currentSharedEbo != previousSharedEbo)
                ? currentSharedEbo
                : savedBuf;
    }

    private static int findDimensionIndex(DimensionState[] arr, int dim) {
        for (int i = 0; i < arr.length; i++) {
            DimensionState state = arr[i];
            if (state != null && state.dim == dim) {
                return i;
            }
        }
        return -1;
    }

    private DimensionState findDimension(int dim) {
        DimensionState[] arr = dimensions;
        for (int i = 0; i < arr.length; i++) {
            DimensionState state = arr[i];
            if (state != null && state.dim == dim) {
                return state;
            }
        }
        return null;
    }

    private DimensionState getOrCreateDimension(int dim) {
        DimensionState[] arr = dimensions;
        int idx = findDimensionIndex(arr, dim);
        if (idx >= 0) {
            return arr[idx];
        }
        DimensionState created = new DimensionState(dim, maxUnloadTombstones);
        DimensionState[] next = Arrays.copyOf(arr, arr.length + 1);
        next[arr.length] = created;
        dimensions = next;
        return created;
    }

    // -----------------------------------------------------------------------
    // Public data types: RenderStats, FogParams, FreeSpan, GpuRegion
    // -----------------------------------------------------------------------

    /** Per-pass culling, submission, and residency counters populated without allocating. */
    public static final class RenderStats {
        /** Number of {@code 8x4x8} regions passing coarse frustum culling. */
        public int regionsVisible;
        /** Number of {@code 8x4x8} regions rejected by coarse frustum culling. */
        public int regionsCulled;
        /** Number of occupied sections passing both frustum and CaveGraph culling. */
        public int sectionsVisible;
        /** Number of occupied sections inside visible regions rejected by frustum culling. */
        public int sectionsFrustumCulled;
        /** Number of frustum-visible sections rejected by 36-bit CaveGraph BFS culling. */
        public int sectionsCaveCulled;
        /** Number of block-face quads skipped by 6-face normal bucket backface culling. */
        public int facesBackfaceCulled;
        /** Number of OpenGL draw calls issued during the pass. */
        public int drawCalls;
        /** Total number of terrain quads submitted to OpenGL during the pass. */
        public int quadsDrawn;
        /** Number of non-empty {@code (pass, facing)} bucket slices submitted. */
        public int bucketsSubmitted;
        /** Total live vertex bytes occupied inside region VBOs for the rendered dimension. */
        public long vramBytesUsed;
        /** Total capacity bytes of region VBOs for the rendered dimension. */
        public long vramBytesCapacity;
        /** Number of active {@code 8x4x8} regions in the rendered dimension. */
        public int activeRegions;
        /** Number of active geometry-bearing sections in the rendered dimension. */
        public int activeSections;
        /** {@code true} when {@code multiDrawElementsIndirect} was used to submit draws. */
        public boolean usedMdi;
        /** {@code true} when {@code multiDrawElementsBaseVertex} was used to submit draws. */
        public boolean usedMultiBaseVertex;
        /** {@code true} when an external {@link ShaderGbufferBridge} program was retained/bound. */
        public boolean usedExternalProgram;

        /** Creates a zero-initialized stats snapshot. */
        public RenderStats() {
        }

        /** Resets per-frame counters while preserving resident counts to be refilled. */
        public void resetFrame() {
            regionsVisible = 0;
            regionsCulled = 0;
            sectionsVisible = 0;
            sectionsFrustumCulled = 0;
            sectionsCaveCulled = 0;
            facesBackfaceCulled = 0;
            drawCalls = 0;
            quadsDrawn = 0;
            bucketsSubmitted = 0;
            vramBytesUsed = 0L;
            vramBytesCapacity = 0L;
            activeRegions = 0;
            activeSections = 0;
            usedMdi = false;
            usedMultiBaseVertex = false;
            usedExternalProgram = false;
        }

        /** Resets all fields to zero. */
        public void resetAll() {
            resetFrame();
        }

        /** Copies all fields from {@code other}. */
        public void copyFrom(RenderStats other) {
            this.regionsVisible = other.regionsVisible;
            this.regionsCulled = other.regionsCulled;
            this.sectionsVisible = other.sectionsVisible;
            this.sectionsFrustumCulled = other.sectionsFrustumCulled;
            this.sectionsCaveCulled = other.sectionsCaveCulled;
            this.facesBackfaceCulled = other.facesBackfaceCulled;
            this.drawCalls = other.drawCalls;
            this.quadsDrawn = other.quadsDrawn;
            this.bucketsSubmitted = other.bucketsSubmitted;
            this.vramBytesUsed = other.vramBytesUsed;
            this.vramBytesCapacity = other.vramBytesCapacity;
            this.activeRegions = other.activeRegions;
            this.activeSections = other.activeSections;
            this.usedMdi = other.usedMdi;
            this.usedMultiBaseVertex = other.usedMultiBaseVertex;
            this.usedExternalProgram = other.usedExternalProgram;
        }
    }

    /** Reusable linear spherical/cylindrical fog configuration matching Minecraft terrain passes. */
    public static final class FogParams {
        /** Fog start distance in blocks. */
        public float start;
        /** Fog end distance in blocks ({@code <= 0} disables fog). */
        public float end;
        /** {@link #FOG_SHAPE_SPHERICAL} or {@link #FOG_SHAPE_CYLINDRICAL}. */
        public int shape;
        /** Fog red channel in {@code [0, 1]}. */
        public float r;
        /** Fog green channel in {@code [0, 1]}. */
        public float g;
        /** Fog blue channel in {@code [0, 1]}. */
        public float b;
        /** Fog alpha/opacity factor in {@code [0, 1]}. */
        public float a = 1.0f;

        /** Creates a disabled fog parameter block ({@code end = 0}). */
        public FogParams() {
        }

        /** Updates all fog fields in place. */
        public void set(float start, float end, int shape, float r, float g, float b, float a) {
            this.start = start;
            this.end = end;
            this.shape = shape == FOG_SHAPE_CYLINDRICAL ? FOG_SHAPE_CYLINDRICAL : FOG_SHAPE_SPHERICAL;
            this.r = r;
            this.g = g;
            this.b = b;
            this.a = a;
        }
    }

    /** Contiguous free vertex span inside a {@link GpuRegion} VBO arena. */
    public static final class FreeSpan {
        /** First vertex index of the free span. */
        public int firstVertex;
        /** Number of contiguous free vertices in the span. */
        public int vertexCount;

        FreeSpan(int firstVertex, int vertexCount) {
            this.firstVertex = firstVertex;
            this.vertexCount = vertexCount;
        }
    }

    /**
     * Coalescing VBO/VAO arena holding up to {@code 256} chunk sections in an
     * {@code 8x4x8} region ({@code 128 x 64 x 128} blocks).
     */
    public static final class GpuRegion {
        final int rx;
        final int ry;
        final int rz;
        int indexInDim = -1;
        int vboId;
        int vaoId;
        int entitySidecarVboId;
        TerrainGl owningGl;
        int capacityVertices;
        int usedVertices;
        int sectionCount;
        final SectionEntry[] sections = new SectionEntry[REGION_SECTION_COUNT];
        FreeSpan[] freeSpans = new FreeSpan[16];
        int freeSpanCount;

        GpuRegion(int rx, int ry, int rz) {
            this.rx = rx;
            this.ry = ry;
            this.rz = rz;
        }

        /** Region X coordinate ({@code sx >> 3}). */
        public int rx() { return rx; }

        /** Region Y coordinate ({@code sy >> 2}). */
        public int ry() { return ry; }

        /** Region Z coordinate ({@code sz >> 3}). */
        public int rz() { return rz; }

        /** OpenGL vertex buffer object handle, or {@code 0} when unallocated. */
        public int vboId() { return vboId; }

        /** OpenGL vertex array object handle, or {@code 0} when unallocated. */
        public int vaoId() { return vaoId; }

        /** Attached caller-owned {@code mc_Entity} sidecar VBO handle, or {@code 0} if detached. */
        public int entitySidecarVboId() { return entitySidecarVboId; }

        /** Current VBO capacity in 20-byte vertices. */
        public int capacityVertices() { return capacityVertices; }

        /** Number of currently allocated (live) vertices. */
        public int usedVertices() { return usedVertices; }

        /** Number of currently free vertices ({@code capacityVertices - usedVertices}). */
        public int freeVertices() { return capacityVertices - usedVertices; }

        /** Number of occupied geometry-bearing section slots in this region ({@code 0..256}). */
        public int sectionCount() { return sectionCount; }

        /** Number of disjoint coalesced spans in the free list. */
        public int freeSpanCount() { return freeSpanCount; }

        /** Returns the {@code index}-th free span (sorted ascending by {@code firstVertex}). */
        public FreeSpan freeSpan(int index) {
            if (index < 0 || index >= freeSpanCount) {
                throw new IndexOutOfBoundsException("freeSpan index " + index);
            }
            return freeSpans[index];
        }

        /**
         * Returns external fragmentation ratio {@code 1.0 - largestFreeSpan / totalFreeVertices}
         * in {@code [0.0, 1.0]}, or {@code 0.0} when zero or one free span exists.
         */
        public float fragmentationRatio() {
            int free = capacityVertices - usedVertices;
            if (free <= 0 || freeSpanCount <= 1) {
                return 0.0f;
            }
            int largest = 0;
            for (int i = 0; i < freeSpanCount; i++) {
                int len = freeSpans[i].vertexCount;
                if (len > largest) {
                    largest = len;
                }
            }
            return 1.0f - ((float) largest / (float) free);
        }

        void resetFreeList(int newCapacity, int newUsed) {
            this.capacityVertices = newCapacity;
            this.usedVertices = newUsed;
            int tailFree = newCapacity - newUsed;
            if (tailFree > 0) {
                if (freeSpans[0] == null) {
                    freeSpans[0] = new FreeSpan(newUsed, tailFree);
                } else {
                    freeSpans[0].firstVertex = newUsed;
                    freeSpans[0].vertexCount = tailFree;
                }
                freeSpanCount = 1;
            } else {
                freeSpanCount = 0;
            }
        }

        int allocateSlice(int count) {
            if (count <= 0) {
                return 0;
            }
            int bestIdx = -1;
            int bestLen = Integer.MAX_VALUE;
            for (int i = 0; i < freeSpanCount; i++) {
                int len = freeSpans[i].vertexCount;
                if (len >= count && len < bestLen) {
                    bestLen = len;
                    bestIdx = i;
                    if (len == count) {
                        break;
                    }
                }
            }
            if (bestIdx < 0) {
                return -1;
            }
            FreeSpan span = freeSpans[bestIdx];
            int first = span.firstVertex;
            if (span.vertexCount == count) {
                removeFreeSpan(bestIdx);
            } else {
                span.firstVertex += count;
                span.vertexCount -= count;
            }
            usedVertices += count;
            return first;
        }

        void freeSlice(int first, int count) {
            if (count <= 0) {
                return;
            }
            usedVertices -= count;
            int end = first + count;
            int lo = 0;
            int hi = freeSpanCount;
            while (lo < hi) {
                int mid = (lo + hi) >>> 1;
                if (freeSpans[mid].firstVertex < first) {
                    lo = mid + 1;
                } else {
                    hi = mid;
                }
            }
            boolean mergeLeft = lo > 0
                    && freeSpans[lo - 1].firstVertex + freeSpans[lo - 1].vertexCount == first;
            boolean mergeRight = lo < freeSpanCount
                    && end == freeSpans[lo].firstVertex;
            if (mergeLeft && mergeRight) {
                freeSpans[lo - 1].vertexCount += count + freeSpans[lo].vertexCount;
                removeFreeSpan(lo);
            } else if (mergeLeft) {
                freeSpans[lo - 1].vertexCount += count;
            } else if (mergeRight) {
                freeSpans[lo].firstVertex = first;
                freeSpans[lo].vertexCount += count;
            } else {
                if (freeSpanCount == freeSpans.length) {
                    freeSpans = Arrays.copyOf(freeSpans, freeSpans.length * 2);
                }
                FreeSpan recycled = freeSpans[freeSpanCount];
                System.arraycopy(freeSpans, lo, freeSpans, lo + 1, freeSpanCount - lo);
                if (recycled != null) {
                    recycled.firstVertex = first;
                    recycled.vertexCount = count;
                    freeSpans[lo] = recycled;
                } else {
                    freeSpans[lo] = new FreeSpan(first, count);
                }
                freeSpanCount++;
            }
        }

        private void removeFreeSpan(int idx) {
            FreeSpan removed = freeSpans[idx];
            int last = freeSpanCount - 1;
            System.arraycopy(freeSpans, idx + 1, freeSpans, idx, last - idx);
            // Keep removed FreeSpan instance past freeSpanCount for zero-alloc reuse on next split.
            freeSpans[last] = removed;
            freeSpanCount = last;
        }
    }

    // -----------------------------------------------------------------------
    // TerrainGl interface + reflective LWJGL 3 & LWJGL 2 MethodHandle bindings
    // -----------------------------------------------------------------------

    /**
     * Minimal OpenGL callback surface for Vessel terrain rendering with zero
     * compile-time OpenGL binding imports.
     */
    public interface TerrainGl {
        /** Allocates one OpenGL buffer object name ({@code glGenBuffers}). */
        int genBuffers();

        /** Deletes one OpenGL buffer object ({@code glDeleteBuffers}). */
        void deleteBuffers(int buffer);

        /** Binds {@code buffer} to {@code target} ({@code glBindBuffer}). */
        void bindBuffer(int target, int buffer);

        /** Allocates uninitialized buffer storage ({@code glBufferData}). */
        void bufferData(int target, long sizeBytes, int usage);

        /** Allocates and initializes buffer storage from {@code data} ({@code glBufferData}). */
        void bufferData(int target, ByteBuffer data, int usage);

        /** Updates a sub-range of the bound buffer ({@code glBufferSubData}). */
        void bufferSubData(int target, long offsetBytes, ByteBuffer data);

        /** Copies bytes between bound read and write buffer targets ({@code glCopyBufferSubData}). */
        void copyBufferSubData(
                int readTarget, int writeTarget, long readOffset, long writeOffset, long sizeBytes);

        /** Allocates one vertex array object name ({@code glGenVertexArrays}). */
        int genVertexArrays();

        /** Deletes one vertex array object ({@code glDeleteVertexArrays}). */
        void deleteVertexArrays(int vao);

        /** Binds vertex array object {@code vao} ({@code glBindVertexArray}). */
        void bindVertexArray(int vao);

        /** Enables generic vertex attribute array {@code index} ({@code glEnableVertexAttribArray}). */
        void enableVertexAttribArray(int index);

        /** Disables generic vertex attribute array {@code index} ({@code glDisableVertexAttribArray}). */
        default void disableVertexAttribArray(int index) {
        }

        /** Sets the default generic 4-float value for attribute {@code index} ({@code glVertexAttrib4f}). */
        default void vertexAttrib4f(int index, float x, float y, float z, float w) {
        }

        /** Configures an integer generic vertex attribute ({@code glVertexAttribIPointer}). */
        void vertexAttribIPointer(int index, int size, int type, int stride, long pointerOffset);

        /** Configures a floating-point or normalized vertex attribute ({@code glVertexAttribPointer}). */
        void vertexAttribPointer(
                int index, int size, int type, boolean normalized, int stride, long pointerOffset);

        /** Issues an OpenGL 4.3+ / ARB multi-draw indirect call ({@code glMultiDrawElementsIndirect}). */
        void multiDrawElementsIndirect(
                int mode, int indexType, long indirectOffset, int drawCount, int stride);

        /** Issues an OpenGL 3.2+ / macOS 4.1 batched indexed draw ({@code glMultiDrawElementsBaseVertex}). */
        void multiDrawElementsBaseVertex(
                int mode, int[] counts, int indexType, int[] indices, int[] baseVertices, int drawCount);

        /** Issues a single indexed base-vertex draw ({@code glDrawElementsBaseVertex}). */
        void drawElementsBaseVertex(
                int mode, int count, int indexType, long indexByteOffset, int baseVertex);

        /** Compiles and links a shader program from vertex and fragment GLSL source, or returns {@code 0}. */
        int createProgram(String vertexSource, String fragmentSource);

        /** Installs shader program {@code program} ({@code 0} unbinds). */
        void useProgram(int program);

        /** Deletes shader program {@code program}. */
        void deleteProgram(int program);

        /** Queries a uniform location by name, or returns {@code -1} if inactive. */
        int getUniformLocation(int program, String name);

        /** Uploads one 4x4 float matrix uniform. */
        void uniformMatrix4fv(int location, boolean transpose, float[] matrix16);

        /** Uploads a {@code vec3} float uniform. */
        void uniform3f(int location, float x, float y, float z);

        /** Uploads a {@code vec4} float uniform. */
        void uniform4f(int location, float x, float y, float z, float w);

        /** Uploads an {@code int} or sampler uniform. */
        void uniform1i(int location, int value);

        /** Uploads a {@code float} uniform. */
        void uniform1f(int location, float value);

        /** Queries a single OpenGL integer state value ({@code glGetInteger}). */
        int getInteger(int pname);

        /** Selects the active texture unit ({@code glActiveTexture}). */
        void activeTexture(int textureUnit);

        /** Binds a texture object to {@code target} ({@code glBindTexture}). */
        void bindTexture(int target, int texture);

        /** Returns {@code true} when {@link #multiDrawElementsIndirect} is supported by the context. */
        boolean isMdiSupported();

        /** Returns {@code true} when {@link #multiDrawElementsBaseVertex} is supported by the context. */
        boolean isMultiBaseVertexSupported();

        /**
         * Resolves LWJGL 3 (first on 1.21.1/26.1.2) or LWJGL 2 (first on 1.7.10) bindings
         * from {@code loader}, returning {@code null} when neither is available.
         */
        static TerrainGl bindAuto(int mcVersion, ClassLoader loader, HostDiagRing diag) {
            if (mcVersion == HostAbi.MC_1_7_10) {
                TerrainGl gl2 = Lwjgl2TerrainGl.bind(loader, diag);
                return gl2 != null ? gl2 : Lwjgl3TerrainGl.bind(loader, diag);
            }
            TerrainGl gl3 = Lwjgl3TerrainGl.bind(loader, diag);
            return gl3 != null ? gl3 : Lwjgl2TerrainGl.bind(loader, diag);
        }
    }

    /**
     * Reflective LWJGL 3 implementation of {@link TerrainGl} (Minecraft {@code 1.21.1}
     * and {@code 26.1.2}) bound once via {@link MethodHandle}.
     */
    public static final class Lwjgl3TerrainGl implements TerrainGl {
        private final MethodHandle glGenBuffers;
        private final MethodHandle glDeleteBuffers;
        private final MethodHandle glBindBuffer;
        private final MethodHandle glBufferDataSize;
        private final MethodHandle glBufferDataBuf;
        private final MethodHandle glBufferSubData;
        private final MethodHandle glCopyBufferSubData;
        private final MethodHandle glGenVertexArrays;
        private final MethodHandle glDeleteVertexArrays;
        private final MethodHandle glBindVertexArray;
        private final MethodHandle glEnableVertexAttribArray;
        private final MethodHandle glDisableVertexAttribArray;
        private final MethodHandle glVertexAttrib4f;
        private final MethodHandle glVertexAttribIPointer;
        private final MethodHandle glVertexAttribPointer;
        private final MethodHandle glMultiDrawElementsIndirect;
        private final MethodHandle glMultiDrawElementsBaseVertex;
        private final MethodHandle glDrawElementsBaseVertex;
        private final MethodHandle glUseProgram;
        private final MethodHandle glDeleteProgram;
        private final MethodHandle glGetUniformLocation;
        private final MethodHandle glUniformMatrix4fvArray;
        private final MethodHandle glUniformMatrix4fvBuf;
        private final MethodHandle glUniform3f;
        private final MethodHandle glUniform4f;
        private final MethodHandle glUniform1i;
        private final MethodHandle glUniform1f;
        private final MethodHandle glGetInteger;
        private final MethodHandle glActiveTexture;
        private final MethodHandle glBindTexture;
        private final ShaderCompileHandles shaderHandles;
        private final MethodHandle ptrAllocateDirect;
        private final MethodHandle ptrPut;
        private final MethodHandle ptrPosition;
        private final MethodHandle ptrLimit;
        private final CapProbe capProbe;
        private final HostDiagRing diag;

        private final FloatBuffer matScratch =
                ByteBuffer.allocateDirect(16 * 4).order(ByteOrder.nativeOrder()).asFloatBuffer();
        private IntBuffer countsScratch;
        private IntBuffer baseVertsScratch;
        private Object pointerScratch;
        private int multiDrawCap;
        private byte mdiCapState;
        private byte mdebvCapState;

        private Lwjgl3TerrainGl(
                MethodHandle glGenBuffers,
                MethodHandle glDeleteBuffers,
                MethodHandle glBindBuffer,
                MethodHandle glBufferDataSize,
                MethodHandle glBufferDataBuf,
                MethodHandle glBufferSubData,
                MethodHandle glCopyBufferSubData,
                MethodHandle glGenVertexArrays,
                MethodHandle glDeleteVertexArrays,
                MethodHandle glBindVertexArray,
                MethodHandle glEnableVertexAttribArray,
                MethodHandle glDisableVertexAttribArray,
                MethodHandle glVertexAttrib4f,
                MethodHandle glVertexAttribIPointer,
                MethodHandle glVertexAttribPointer,
                MethodHandle glMultiDrawElementsIndirect,
                MethodHandle glMultiDrawElementsBaseVertex,
                MethodHandle glDrawElementsBaseVertex,
                MethodHandle glUseProgram,
                MethodHandle glDeleteProgram,
                MethodHandle glGetUniformLocation,
                MethodHandle glUniformMatrix4fvArray,
                MethodHandle glUniformMatrix4fvBuf,
                MethodHandle glUniform3f,
                MethodHandle glUniform4f,
                MethodHandle glUniform1i,
                MethodHandle glUniform1f,
                MethodHandle glGetInteger,
                MethodHandle glActiveTexture,
                MethodHandle glBindTexture,
                ShaderCompileHandles shaderHandles,
                MethodHandle ptrAllocateDirect,
                MethodHandle ptrPut,
                MethodHandle ptrPosition,
                MethodHandle ptrLimit,
                CapProbe capProbe,
                Boolean mdiOverride,
                Boolean mdebvOverride,
                HostDiagRing diag) {
            this.glGenBuffers = glGenBuffers;
            this.glDeleteBuffers = glDeleteBuffers;
            this.glBindBuffer = glBindBuffer;
            this.glBufferDataSize = glBufferDataSize;
            this.glBufferDataBuf = glBufferDataBuf;
            this.glBufferSubData = glBufferSubData;
            this.glCopyBufferSubData = glCopyBufferSubData;
            this.glGenVertexArrays = glGenVertexArrays;
            this.glDeleteVertexArrays = glDeleteVertexArrays;
            this.glBindVertexArray = glBindVertexArray;
            this.glEnableVertexAttribArray = glEnableVertexAttribArray;
            this.glDisableVertexAttribArray = glDisableVertexAttribArray;
            this.glVertexAttrib4f = glVertexAttrib4f;
            this.glVertexAttribIPointer = glVertexAttribIPointer;
            this.glVertexAttribPointer = glVertexAttribPointer;
            this.glMultiDrawElementsIndirect = glMultiDrawElementsIndirect;
            this.glMultiDrawElementsBaseVertex = glMultiDrawElementsBaseVertex;
            this.glDrawElementsBaseVertex = glDrawElementsBaseVertex;
            this.glUseProgram = glUseProgram;
            this.glDeleteProgram = glDeleteProgram;
            this.glGetUniformLocation = glGetUniformLocation;
            this.glUniformMatrix4fvArray = glUniformMatrix4fvArray;
            this.glUniformMatrix4fvBuf = glUniformMatrix4fvBuf;
            this.glUniform3f = glUniform3f;
            this.glUniform4f = glUniform4f;
            this.glUniform1i = glUniform1i;
            this.glUniform1f = glUniform1f;
            this.glGetInteger = glGetInteger;
            this.glActiveTexture = glActiveTexture;
            this.glBindTexture = glBindTexture;
            this.shaderHandles = shaderHandles;
            this.ptrAllocateDirect = ptrAllocateDirect;
            this.ptrPut = ptrPut;
            this.ptrPosition = ptrPosition;
            this.ptrLimit = ptrLimit;
            this.capProbe = capProbe;
            this.mdiCapState = glMultiDrawElementsIndirect == null
                    ? CAP_FALSE
                    : (mdiOverride == null ? CAP_UNKNOWN : (mdiOverride.booleanValue() ? CAP_TRUE : CAP_FALSE));
            this.mdebvCapState = (glMultiDrawElementsBaseVertex == null || ptrAllocateDirect == null)
                    ? CAP_FALSE
                    : (mdebvOverride == null ? CAP_UNKNOWN : (mdebvOverride.booleanValue() ? CAP_TRUE : CAP_FALSE));
            this.diag = diag;
        }

        /** Binds LWJGL 3 entry points from {@code loader}, or returns {@code null} when unavailable. */
        public static Lwjgl3TerrainGl bind(ClassLoader loader, HostDiagRing diag) {
            ClassLoader cl = loader != null ? loader : VesselChunkRenderDriver.class.getClassLoader();
            Class<?> gl11 = loadClassOptional("org.lwjgl.opengl.GL11", cl);
            Class<?> gl13 = loadClassOptional("org.lwjgl.opengl.GL13", cl);
            Class<?> gl15 = loadClassOptional("org.lwjgl.opengl.GL15", cl);
            Class<?> gl20 = loadClassOptional("org.lwjgl.opengl.GL20", cl);
            Class<?> gl30 = loadClassOptional("org.lwjgl.opengl.GL30", cl);
            Class<?> gl31 = loadClassOptional("org.lwjgl.opengl.GL31", cl);
            Class<?> gl32 = loadClassOptional("org.lwjgl.opengl.GL32", cl);
            Class<?> gl43 = loadClassOptional("org.lwjgl.opengl.GL43", cl);
            Class<?> arbVao = loadClassOptional("org.lwjgl.opengl.ARBVertexArrayObject", cl);
            Class<?> arbCopy = loadClassOptional("org.lwjgl.opengl.ARBCopyBuffer", cl);
            Class<?> arbDebv = loadClassOptional("org.lwjgl.opengl.ARBDrawElementsBaseVertex", cl);
            Class<?> arbMdi = loadClassOptional("org.lwjgl.opengl.ARBMultiDrawIndirect", cl);
            Class<?> ptrBuf = loadClassOptional("org.lwjgl.PointerBuffer", cl);
            Class<?> glClass = loadClassOptional("org.lwjgl.opengl.GL", cl);
            if (gl11 == null || gl13 == null || gl15 == null || gl20 == null) {
                logInfo(diag, "VESSEL_LWJGL3_UNAVAILABLE", "LWJGL 3 core OpenGL classes unavailable");
                return null;
            }
            return bindFromClasses(
                    gl11, gl13, gl15, gl20, gl30, gl31, gl32, gl43,
                    arbVao, arbCopy, arbDebv, arbMdi, ptrBuf, glClass, null, null, diag);
        }

        static Lwjgl3TerrainGl bindFromClasses(
                Class<?> gl11,
                Class<?> gl13,
                Class<?> gl15,
                Class<?> gl20,
                Class<?> gl30,
                Class<?> gl31,
                Class<?> gl32,
                Class<?> gl43,
                Class<?> arbVao,
                Class<?> arbCopy,
                Class<?> arbDebv,
                Class<?> arbMdi,
                Class<?> ptrBufClass,
                Class<?> glClass,
                Boolean mdiOverride,
                Boolean mdebvOverride,
                HostDiagRing diag) {
            if (gl11 == null || gl13 == null || gl15 == null || gl20 == null) {
                return null;
            }
            MethodHandles.Lookup pub = MethodHandles.publicLookup();
            MethodHandle genBuf = findStaticOptional(pub, gl15, "glGenBuffers", MethodType.methodType(int.class));
            MethodHandle delBuf = findStaticOptional(pub, gl15, "glDeleteBuffers", MethodType.methodType(void.class, int.class));
            MethodHandle bindBuf = findStaticOptional(pub, gl15, "glBindBuffer", MethodType.methodType(void.class, int.class, int.class));
            MethodHandle bufDataSize = findStaticOptional(pub, gl15, "glBufferData", MethodType.methodType(void.class, int.class, long.class, int.class));
            MethodHandle bufDataBuf = findStaticOptional(pub, gl15, "glBufferData", MethodType.methodType(void.class, int.class, ByteBuffer.class, int.class));
            MethodHandle bufSub = findStaticOptional(pub, gl15, "glBufferSubData", MethodType.methodType(void.class, int.class, long.class, ByteBuffer.class));
            MethodHandle copyBuf = findStaticPair(pub, gl31, "glCopyBufferSubData", arbCopy, "glCopyBufferSubData",
                    MethodType.methodType(void.class, int.class, int.class, long.class, long.class, long.class));
            MethodHandle genVao = findStaticPair(pub, gl30, "glGenVertexArrays", arbVao, "glGenVertexArrays", MethodType.methodType(int.class));
            MethodHandle delVao = findStaticPair(pub, gl30, "glDeleteVertexArrays", arbVao, "glDeleteVertexArrays", MethodType.methodType(void.class, int.class));
            MethodHandle bindVao = findStaticPair(pub, gl30, "glBindVertexArray", arbVao, "glBindVertexArray", MethodType.methodType(void.class, int.class));
            MethodHandle enableAttr = findStaticOptional(pub, gl20, "glEnableVertexAttribArray", MethodType.methodType(void.class, int.class));
            MethodHandle disableAttr = findStaticOptional(pub, gl20, "glDisableVertexAttribArray", MethodType.methodType(void.class, int.class));
            MethodHandle attr4f = findStaticOptional(pub, gl20, "glVertexAttrib4f",
                    MethodType.methodType(void.class, int.class, float.class, float.class, float.class, float.class));
            MethodHandle attrIPtr = findStaticOptional(pub, gl30, "glVertexAttribIPointer",
                    MethodType.methodType(void.class, int.class, int.class, int.class, int.class, long.class));
            MethodHandle attrPtr = findStaticOptional(pub, gl20, "glVertexAttribPointer",
                    MethodType.methodType(void.class, int.class, int.class, int.class, boolean.class, int.class, long.class));
            MethodHandle useProg = findStaticOptional(pub, gl20, "glUseProgram", MethodType.methodType(void.class, int.class));
            MethodHandle delProg = findStaticOptional(pub, gl20, "glDeleteProgram", MethodType.methodType(void.class, int.class));
            MethodHandle getUnif = findUniformLocHandle(pub, gl20);
            MethodHandle matArr = findStaticOptional(pub, gl20, "glUniformMatrix4fv",
                    MethodType.methodType(void.class, int.class, boolean.class, float[].class));
            MethodHandle matBuf = findStaticOptional(pub, gl20, "glUniformMatrix4fv",
                    MethodType.methodType(void.class, int.class, boolean.class, FloatBuffer.class));
            MethodHandle u3f = findStaticOptional(pub, gl20, "glUniform3f",
                    MethodType.methodType(void.class, int.class, float.class, float.class, float.class));
            MethodHandle u4f = findStaticOptional(pub, gl20, "glUniform4f",
                    MethodType.methodType(void.class, int.class, float.class, float.class, float.class, float.class));
            MethodHandle u1i = findStaticOptional(pub, gl20, "glUniform1i",
                    MethodType.methodType(void.class, int.class, int.class));
            MethodHandle u1f = findStaticOptional(pub, gl20, "glUniform1f",
                    MethodType.methodType(void.class, int.class, float.class));
            MethodHandle getInt = findStaticOptional(pub, gl11, "glGetInteger", MethodType.methodType(int.class, int.class));
            MethodHandle activeTex = findStaticOptional(pub, gl13, "glActiveTexture", MethodType.methodType(void.class, int.class));
            MethodHandle bindTex = findStaticOptional(pub, gl11, "glBindTexture", MethodType.methodType(void.class, int.class, int.class));
            MethodHandle debv = findStaticPair(pub, gl32, "glDrawElementsBaseVertex", arbDebv, "glDrawElementsBaseVertex",
                    MethodType.methodType(void.class, int.class, int.class, int.class, long.class, int.class));
            ShaderCompileHandles shaders = bindShaderCompileHandles(pub, gl20);

            if (genBuf == null || delBuf == null || bindBuf == null || bufDataSize == null
                    || bufDataBuf == null || bufSub == null || copyBuf == null || genVao == null
                    || delVao == null || bindVao == null || enableAttr == null || attrIPtr == null
                    || attrPtr == null || useProg == null || delProg == null || getUnif == null
                    || (matArr == null && matBuf == null) || u3f == null || u4f == null || u1i == null
                    || u1f == null || getInt == null || activeTex == null || bindTex == null
                    || debv == null || shaders == null) {
                logInfo(diag, "VESSEL_LWJGL3_BIND_FAILED", "Required LWJGL 3 terrain GL methods missing");
                return null;
            }

            MethodType mdiType = MethodType.methodType(void.class, int.class, int.class, long.class, int.class, int.class);
            MethodHandle mdi = findStaticOptional(pub, gl43, "glMultiDrawElementsIndirect", mdiType);
            boolean mdiIsCore = mdi != null;
            if (mdi == null) {
                mdi = findStaticPair(pub, arbMdi, "glMultiDrawElementsIndirect",
                        arbMdi, "glMultiDrawElementsIndirectARB", mdiType);
            }

            PointerBufferHandles ptr = bindPointerBufferHandles(pub, ptrBufClass);
            MethodHandle mdebv = null;
            boolean mdebvIsCore = false;
            if (ptr != null) {
                MethodType mdebvType = MethodType.methodType(
                        void.class, int.class, IntBuffer.class, int.class, ptrBufClass, IntBuffer.class);
                MethodHandle raw = findStaticOptional(pub, gl32, "glMultiDrawElementsBaseVertex", mdebvType);
                if (raw != null) {
                    mdebvIsCore = true;
                } else {
                    raw = findStaticOptional(pub, arbDebv, "glMultiDrawElementsBaseVertex", mdebvType);
                }
                if (raw != null) {
                    mdebv = raw.asType(MethodType.methodType(
                            void.class, int.class, IntBuffer.class, int.class, Object.class, IntBuffer.class));
                }
            }

            CapProbe probe = CapProbe.create(pub, glClass, mdiIsCore, mdebvIsCore);
            return new Lwjgl3TerrainGl(
                    genBuf, delBuf, bindBuf, bufDataSize, bufDataBuf, bufSub, copyBuf,
                    genVao, delVao, bindVao, enableAttr, disableAttr, attr4f, attrIPtr, attrPtr,
                    mdi, mdebv, debv, useProg, delProg, getUnif, matArr, matBuf,
                    u3f, u4f, u1i, u1f, getInt, activeTex, bindTex, shaders,
                    ptr != null ? ptr.allocateDirect : null,
                    ptr != null ? ptr.put : null,
                    ptr != null ? ptr.position : null,
                    ptr != null ? ptr.limit : null,
                    probe, mdiOverride, mdebvOverride, diag);
        }

        /** Clears cached context capability flags (call after recreating an OpenGL context). */
        public void invalidateCapabilities() {
            if (glMultiDrawElementsIndirect != null) {
                mdiCapState = CAP_UNKNOWN;
            }
            if (glMultiDrawElementsBaseVertex != null && ptrAllocateDirect != null) {
                mdebvCapState = CAP_UNKNOWN;
            }
        }

        @Override public int genBuffers() {
            try { return (int) glGenBuffers.invokeExact(); }
            catch (Throwable t) { throw wrapGlFailure(diag, "glGenBuffers", t); }
        }

        @Override public void deleteBuffers(int buffer) {
            try { glDeleteBuffers.invokeExact(buffer); }
            catch (Throwable t) { throw wrapGlFailure(diag, "glDeleteBuffers", t); }
        }

        @Override public void bindBuffer(int target, int buffer) {
            try { glBindBuffer.invokeExact(target, buffer); }
            catch (Throwable t) { throw wrapGlFailure(diag, "glBindBuffer", t); }
        }

        @Override public void bufferData(int target, long sizeBytes, int usage) {
            try { glBufferDataSize.invokeExact(target, sizeBytes, usage); }
            catch (Throwable t) { throw wrapGlFailure(diag, "glBufferData(size)", t); }
        }

        @Override public void bufferData(int target, ByteBuffer data, int usage) {
            try { glBufferDataBuf.invokeExact(target, data, usage); }
            catch (Throwable t) { throw wrapGlFailure(diag, "glBufferData(buf)", t); }
        }

        @Override public void bufferSubData(int target, long offsetBytes, ByteBuffer data) {
            try { glBufferSubData.invokeExact(target, offsetBytes, data); }
            catch (Throwable t) { throw wrapGlFailure(diag, "glBufferSubData", t); }
        }

        @Override public void copyBufferSubData(
                int readTarget, int writeTarget, long readOffset, long writeOffset, long sizeBytes) {
            try { glCopyBufferSubData.invokeExact(readTarget, writeTarget, readOffset, writeOffset, sizeBytes); }
            catch (Throwable t) { throw wrapGlFailure(diag, "glCopyBufferSubData", t); }
        }

        @Override public int genVertexArrays() {
            try { return (int) glGenVertexArrays.invokeExact(); }
            catch (Throwable t) { throw wrapGlFailure(diag, "glGenVertexArrays", t); }
        }

        @Override public void deleteVertexArrays(int vao) {
            try { glDeleteVertexArrays.invokeExact(vao); }
            catch (Throwable t) { throw wrapGlFailure(diag, "glDeleteVertexArrays", t); }
        }

        @Override public void bindVertexArray(int vao) {
            try { glBindVertexArray.invokeExact(vao); }
            catch (Throwable t) { throw wrapGlFailure(diag, "glBindVertexArray", t); }
        }

        @Override public void enableVertexAttribArray(int index) {
            try { glEnableVertexAttribArray.invokeExact(index); }
            catch (Throwable t) { throw wrapGlFailure(diag, "glEnableVertexAttribArray", t); }
        }

        @Override public void disableVertexAttribArray(int index) {
            if (glDisableVertexAttribArray == null) {
                return;
            }
            try { glDisableVertexAttribArray.invokeExact(index); }
            catch (Throwable t) { throw wrapGlFailure(diag, "glDisableVertexAttribArray", t); }
        }

        @Override public void vertexAttrib4f(int index, float x, float y, float z, float w) {
            if (glVertexAttrib4f == null) {
                return;
            }
            try { glVertexAttrib4f.invokeExact(index, x, y, z, w); }
            catch (Throwable t) { throw wrapGlFailure(diag, "glVertexAttrib4f", t); }
        }

        @Override public void vertexAttribIPointer(
                int index, int size, int type, int stride, long pointerOffset) {
            try { glVertexAttribIPointer.invokeExact(index, size, type, stride, pointerOffset); }
            catch (Throwable t) { throw wrapGlFailure(diag, "glVertexAttribIPointer", t); }
        }

        @Override public void vertexAttribPointer(
                int index, int size, int type, boolean normalized, int stride, long pointerOffset) {
            try { glVertexAttribPointer.invokeExact(index, size, type, normalized, stride, pointerOffset); }
            catch (Throwable t) { throw wrapGlFailure(diag, "glVertexAttribPointer", t); }
        }

        @Override public void multiDrawElementsIndirect(
                int mode, int indexType, long indirectOffset, int drawCount, int stride) {
            if (glMultiDrawElementsIndirect == null) {
                throw new UnsupportedOperationException("glMultiDrawElementsIndirect is unavailable");
            }
            try { glMultiDrawElementsIndirect.invokeExact(mode, indexType, indirectOffset, drawCount, stride); }
            catch (Throwable t) { throw wrapGlFailure(diag, "glMultiDrawElementsIndirect", t); }
        }

        @Override public void multiDrawElementsBaseVertex(
                int mode, int[] counts, int indexType, int[] indices, int[] baseVertices, int drawCount) {
            if (glMultiDrawElementsBaseVertex == null || ptrAllocateDirect == null) {
                throw new UnsupportedOperationException("glMultiDrawElementsBaseVertex is unavailable");
            }
            if (drawCount <= 0) {
                return;
            }
            try {
                if (multiDrawCap < drawCount) {
                    int newCap = Math.max(MAX_INDIRECT_COMMANDS, drawCount);
                    countsScratch = ByteBuffer.allocateDirect(newCap * 4)
                            .order(ByteOrder.nativeOrder()).asIntBuffer();
                    baseVertsScratch = ByteBuffer.allocateDirect(newCap * 4)
                            .order(ByteOrder.nativeOrder()).asIntBuffer();
                    pointerScratch = ptrAllocateDirect.invokeExact(newCap);
                    multiDrawCap = newCap;
                }
                countsScratch.clear();
                countsScratch.put(counts, 0, drawCount);
                countsScratch.flip();
                baseVertsScratch.clear();
                baseVertsScratch.put(baseVertices, 0, drawCount);
                baseVertsScratch.flip();
                ptrPosition.invokeExact(pointerScratch, 0);
                ptrLimit.invokeExact(pointerScratch, drawCount);
                for (int i = 0; i < drawCount; i++) {
                    ptrPut.invokeExact(pointerScratch, i, indices[i] & 0xFFFFFFFFL);
                }
                glMultiDrawElementsBaseVertex.invokeExact(
                        mode, countsScratch, indexType, pointerScratch, baseVertsScratch);
            } catch (Throwable t) {
                throw wrapGlFailure(diag, "glMultiDrawElementsBaseVertex", t);
            }
        }

        @Override public void drawElementsBaseVertex(
                int mode, int count, int indexType, long indexByteOffset, int baseVertex) {
            try { glDrawElementsBaseVertex.invokeExact(mode, count, indexType, indexByteOffset, baseVertex); }
            catch (Throwable t) { throw wrapGlFailure(diag, "glDrawElementsBaseVertex", t); }
        }

        @Override public int createProgram(String vertexSource, String fragmentSource) {
            return compileAndLinkProgram(shaderHandles, vertexSource, fragmentSource, diag);
        }

        @Override public void useProgram(int program) {
            try { glUseProgram.invokeExact(program); }
            catch (Throwable t) { throw wrapGlFailure(diag, "glUseProgram", t); }
        }

        @Override public void deleteProgram(int program) {
            try { glDeleteProgram.invokeExact(program); }
            catch (Throwable t) { throw wrapGlFailure(diag, "glDeleteProgram", t); }
        }

        @Override public int getUniformLocation(int program, String name) {
            try { return (int) glGetUniformLocation.invokeExact(program, (CharSequence) name); }
            catch (Throwable t) { throw wrapGlFailure(diag, "glGetUniformLocation", t); }
        }

        @Override public void uniformMatrix4fv(int location, boolean transpose, float[] matrix16) {
            try {
                if (glUniformMatrix4fvArray != null) {
                    glUniformMatrix4fvArray.invokeExact(location, transpose, matrix16);
                } else {
                    matScratch.clear();
                    matScratch.put(matrix16, 0, 16);
                    matScratch.flip();
                    glUniformMatrix4fvBuf.invokeExact(location, transpose, matScratch);
                }
            } catch (Throwable t) {
                throw wrapGlFailure(diag, "glUniformMatrix4fv", t);
            }
        }

        @Override public void uniform3f(int location, float x, float y, float z) {
            try { glUniform3f.invokeExact(location, x, y, z); }
            catch (Throwable t) { throw wrapGlFailure(diag, "glUniform3f", t); }
        }

        @Override public void uniform4f(int location, float x, float y, float z, float w) {
            try { glUniform4f.invokeExact(location, x, y, z, w); }
            catch (Throwable t) { throw wrapGlFailure(diag, "glUniform4f", t); }
        }

        @Override public void uniform1i(int location, int value) {
            try { glUniform1i.invokeExact(location, value); }
            catch (Throwable t) { throw wrapGlFailure(diag, "glUniform1i", t); }
        }

        @Override public void uniform1f(int location, float value) {
            try { glUniform1f.invokeExact(location, value); }
            catch (Throwable t) { throw wrapGlFailure(diag, "glUniform1f", t); }
        }

        @Override public int getInteger(int pname) {
            try { return (int) glGetInteger.invokeExact(pname); }
            catch (Throwable t) { throw wrapGlFailure(diag, "glGetInteger", t); }
        }

        @Override public void activeTexture(int textureUnit) {
            try { glActiveTexture.invokeExact(textureUnit); }
            catch (Throwable t) { throw wrapGlFailure(diag, "glActiveTexture", t); }
        }

        @Override public void bindTexture(int target, int texture) {
            try { glBindTexture.invokeExact(target, texture); }
            catch (Throwable t) { throw wrapGlFailure(diag, "glBindTexture", t); }
        }

        @Override public boolean isMdiSupported() {
            if (mdiCapState != CAP_UNKNOWN) {
                return mdiCapState == CAP_TRUE;
            }
            if (capProbe == null) {
                return false;
            }
            byte probed = capProbe.probeMdi();
            if (probed != CAP_UNKNOWN) {
                mdiCapState = probed;
            }
            return probed == CAP_TRUE;
        }

        @Override public boolean isMultiBaseVertexSupported() {
            if (mdebvCapState != CAP_UNKNOWN) {
                return mdebvCapState == CAP_TRUE;
            }
            if (capProbe == null) {
                return false;
            }
            byte probed = capProbe.probeMultiBaseVertex();
            if (probed != CAP_UNKNOWN) {
                mdebvCapState = probed;
            }
            return probed == CAP_TRUE;
        }
    }

    /**
     * Reflective LWJGL 2 implementation of {@link TerrainGl} (Minecraft {@code 1.7.10})
     * bound once via {@link MethodHandle}, falling back to {@code ARB*} extensions and
     * {@link #drawElementsBaseVertex} when multi-draw entry points are absent.
     */
    public static final class Lwjgl2TerrainGl implements TerrainGl {
        private final MethodHandle glGenBuffers;
        private final MethodHandle glDeleteBuffers;
        private final MethodHandle glBindBuffer;
        private final MethodHandle glBufferDataSize;
        private final MethodHandle glBufferDataBuf;
        private final MethodHandle glBufferSubData;
        private final MethodHandle glCopyBufferSubData;
        private final MethodHandle glGenVertexArrays;
        private final MethodHandle glDeleteVertexArrays;
        private final MethodHandle glBindVertexArray;
        private final MethodHandle glEnableVertexAttribArray;
        private final MethodHandle glDisableVertexAttribArray;
        private final MethodHandle glVertexAttrib4f;
        private final MethodHandle glVertexAttribIPointer;
        private final MethodHandle glVertexAttribPointer;
        private final MethodHandle glMultiDrawElementsIndirect;
        private final MethodHandle glDrawElementsBaseVertex;
        private final MethodHandle glUseProgram;
        private final MethodHandle glDeleteProgram;
        private final MethodHandle glGetUniformLocation;
        private final MethodHandle glUniformMatrix4Buf;
        private final MethodHandle glUniform3f;
        private final MethodHandle glUniform4f;
        private final MethodHandle glUniform1i;
        private final MethodHandle glUniform1f;
        private final MethodHandle glGetInteger;
        private final MethodHandle glActiveTexture;
        private final MethodHandle glBindTexture;
        private final ShaderCompileHandles shaderHandles;
        private final CapProbe capProbe;
        private final HostDiagRing diag;

        private final FloatBuffer matScratch =
                ByteBuffer.allocateDirect(16 * 4).order(ByteOrder.nativeOrder()).asFloatBuffer();
        private byte mdiCapState;

        private Lwjgl2TerrainGl(
                MethodHandle glGenBuffers,
                MethodHandle glDeleteBuffers,
                MethodHandle glBindBuffer,
                MethodHandle glBufferDataSize,
                MethodHandle glBufferDataBuf,
                MethodHandle glBufferSubData,
                MethodHandle glCopyBufferSubData,
                MethodHandle glGenVertexArrays,
                MethodHandle glDeleteVertexArrays,
                MethodHandle glBindVertexArray,
                MethodHandle glEnableVertexAttribArray,
                MethodHandle glDisableVertexAttribArray,
                MethodHandle glVertexAttrib4f,
                MethodHandle glVertexAttribIPointer,
                MethodHandle glVertexAttribPointer,
                MethodHandle glMultiDrawElementsIndirect,
                MethodHandle glDrawElementsBaseVertex,
                MethodHandle glUseProgram,
                MethodHandle glDeleteProgram,
                MethodHandle glGetUniformLocation,
                MethodHandle glUniformMatrix4Buf,
                MethodHandle glUniform3f,
                MethodHandle glUniform4f,
                MethodHandle glUniform1i,
                MethodHandle glUniform1f,
                MethodHandle glGetInteger,
                MethodHandle glActiveTexture,
                MethodHandle glBindTexture,
                ShaderCompileHandles shaderHandles,
                CapProbe capProbe,
                Boolean mdiOverride,
                HostDiagRing diag) {
            this.glGenBuffers = glGenBuffers;
            this.glDeleteBuffers = glDeleteBuffers;
            this.glBindBuffer = glBindBuffer;
            this.glBufferDataSize = glBufferDataSize;
            this.glBufferDataBuf = glBufferDataBuf;
            this.glBufferSubData = glBufferSubData;
            this.glCopyBufferSubData = glCopyBufferSubData;
            this.glGenVertexArrays = glGenVertexArrays;
            this.glDeleteVertexArrays = glDeleteVertexArrays;
            this.glBindVertexArray = glBindVertexArray;
            this.glEnableVertexAttribArray = glEnableVertexAttribArray;
            this.glDisableVertexAttribArray = glDisableVertexAttribArray;
            this.glVertexAttrib4f = glVertexAttrib4f;
            this.glVertexAttribIPointer = glVertexAttribIPointer;
            this.glVertexAttribPointer = glVertexAttribPointer;
            this.glMultiDrawElementsIndirect = glMultiDrawElementsIndirect;
            this.glDrawElementsBaseVertex = glDrawElementsBaseVertex;
            this.glUseProgram = glUseProgram;
            this.glDeleteProgram = glDeleteProgram;
            this.glGetUniformLocation = glGetUniformLocation;
            this.glUniformMatrix4Buf = glUniformMatrix4Buf;
            this.glUniform3f = glUniform3f;
            this.glUniform4f = glUniform4f;
            this.glUniform1i = glUniform1i;
            this.glUniform1f = glUniform1f;
            this.glGetInteger = glGetInteger;
            this.glActiveTexture = glActiveTexture;
            this.glBindTexture = glBindTexture;
            this.shaderHandles = shaderHandles;
            this.capProbe = capProbe;
            this.mdiCapState = glMultiDrawElementsIndirect == null
                    ? CAP_FALSE
                    : (mdiOverride == null ? CAP_UNKNOWN : (mdiOverride.booleanValue() ? CAP_TRUE : CAP_FALSE));
            this.diag = diag;
        }

        /** Binds LWJGL 2 entry points from {@code loader}, or returns {@code null} when unavailable. */
        public static Lwjgl2TerrainGl bind(ClassLoader loader, HostDiagRing diag) {
            ClassLoader cl = loader != null ? loader : VesselChunkRenderDriver.class.getClassLoader();
            Class<?> gl11 = loadClassOptional("org.lwjgl.opengl.GL11", cl);
            Class<?> gl13 = loadClassOptional("org.lwjgl.opengl.GL13", cl);
            Class<?> gl15 = loadClassOptional("org.lwjgl.opengl.GL15", cl);
            Class<?> gl20 = loadClassOptional("org.lwjgl.opengl.GL20", cl);
            Class<?> gl30 = loadClassOptional("org.lwjgl.opengl.GL30", cl);
            Class<?> gl31 = loadClassOptional("org.lwjgl.opengl.GL31", cl);
            Class<?> gl32 = loadClassOptional("org.lwjgl.opengl.GL32", cl);
            Class<?> gl43 = loadClassOptional("org.lwjgl.opengl.GL43", cl);
            Class<?> arbVao = loadClassOptional("org.lwjgl.opengl.ARBVertexArrayObject", cl);
            Class<?> arbCopy = loadClassOptional("org.lwjgl.opengl.ARBCopyBuffer", cl);
            Class<?> arbDebv = loadClassOptional("org.lwjgl.opengl.ARBDrawElementsBaseVertex", cl);
            Class<?> arbMdi = loadClassOptional("org.lwjgl.opengl.ARBMultiDrawIndirect", cl);
            Class<?> glCtx = loadClassOptional("org.lwjgl.opengl.GLContext", cl);
            if (gl11 == null || gl13 == null || gl15 == null || gl20 == null) {
                logInfo(diag, "VESSEL_LWJGL2_UNAVAILABLE", "LWJGL 2 core OpenGL classes unavailable");
                return null;
            }
            return bindFromClasses(
                    gl11, gl13, gl15, gl20, gl30, gl31, gl32, gl43,
                    arbVao, arbCopy, arbDebv, arbMdi, glCtx, null, diag);
        }

        static Lwjgl2TerrainGl bindFromClasses(
                Class<?> gl11,
                Class<?> gl13,
                Class<?> gl15,
                Class<?> gl20,
                Class<?> gl30,
                Class<?> gl31,
                Class<?> gl32,
                Class<?> gl43,
                Class<?> arbVao,
                Class<?> arbCopy,
                Class<?> arbDebv,
                Class<?> arbMdi,
                Class<?> glCtxClass,
                Boolean mdiOverride,
                HostDiagRing diag) {
            if (gl11 == null || gl13 == null || gl15 == null || gl20 == null) {
                return null;
            }
            MethodHandles.Lookup pub = MethodHandles.publicLookup();
            MethodHandle genBuf = findStaticOptional(pub, gl15, "glGenBuffers", MethodType.methodType(int.class));
            MethodHandle delBuf = findStaticOptional(pub, gl15, "glDeleteBuffers", MethodType.methodType(void.class, int.class));
            MethodHandle bindBuf = findStaticOptional(pub, gl15, "glBindBuffer", MethodType.methodType(void.class, int.class, int.class));
            MethodHandle bufDataSize = findStaticOptional(pub, gl15, "glBufferData", MethodType.methodType(void.class, int.class, long.class, int.class));
            MethodHandle bufDataBuf = findStaticOptional(pub, gl15, "glBufferData", MethodType.methodType(void.class, int.class, ByteBuffer.class, int.class));
            MethodHandle bufSub = findStaticOptional(pub, gl15, "glBufferSubData", MethodType.methodType(void.class, int.class, long.class, ByteBuffer.class));
            MethodHandle copyBuf = findStaticPair(pub, gl31, "glCopyBufferSubData", arbCopy, "glCopyBufferSubData",
                    MethodType.methodType(void.class, int.class, int.class, long.class, long.class, long.class));
            MethodHandle genVao = findStaticPair(pub, gl30, "glGenVertexArrays", arbVao, "glGenVertexArrays", MethodType.methodType(int.class));
            MethodHandle delVao = findStaticPair(pub, gl30, "glDeleteVertexArrays", arbVao, "glDeleteVertexArrays", MethodType.methodType(void.class, int.class));
            MethodHandle bindVao = findStaticPair(pub, gl30, "glBindVertexArray", arbVao, "glBindVertexArray", MethodType.methodType(void.class, int.class));
            MethodHandle enableAttr = findStaticOptional(pub, gl20, "glEnableVertexAttribArray", MethodType.methodType(void.class, int.class));
            MethodHandle disableAttr = findStaticOptional(pub, gl20, "glDisableVertexAttribArray", MethodType.methodType(void.class, int.class));
            MethodHandle attr4f = findStaticOptional(pub, gl20, "glVertexAttrib4f",
                    MethodType.methodType(void.class, int.class, float.class, float.class, float.class, float.class));
            MethodHandle attrIPtr = findStaticOptional(pub, gl30, "glVertexAttribIPointer",
                    MethodType.methodType(void.class, int.class, int.class, int.class, int.class, long.class));
            MethodHandle attrPtr = findStaticOptional(pub, gl20, "glVertexAttribPointer",
                    MethodType.methodType(void.class, int.class, int.class, int.class, boolean.class, int.class, long.class));
            MethodHandle useProg = findStaticOptional(pub, gl20, "glUseProgram", MethodType.methodType(void.class, int.class));
            MethodHandle delProg = findStaticOptional(pub, gl20, "glDeleteProgram", MethodType.methodType(void.class, int.class));
            MethodHandle getUnif = findUniformLocHandle(pub, gl20);
            MethodType matBufType = MethodType.methodType(void.class, int.class, boolean.class, FloatBuffer.class);
            MethodHandle matBuf = findStaticPair(pub, gl20, "glUniformMatrix4", gl20, "glUniformMatrix4fv", matBufType);
            MethodHandle u3f = findStaticOptional(pub, gl20, "glUniform3f",
                    MethodType.methodType(void.class, int.class, float.class, float.class, float.class));
            MethodHandle u4f = findStaticOptional(pub, gl20, "glUniform4f",
                    MethodType.methodType(void.class, int.class, float.class, float.class, float.class, float.class));
            MethodHandle u1i = findStaticOptional(pub, gl20, "glUniform1i",
                    MethodType.methodType(void.class, int.class, int.class));
            MethodHandle u1f = findStaticOptional(pub, gl20, "glUniform1f",
                    MethodType.methodType(void.class, int.class, float.class));
            MethodHandle getInt = findStaticOptional(pub, gl11, "glGetInteger", MethodType.methodType(int.class, int.class));
            MethodHandle activeTex = findStaticOptional(pub, gl13, "glActiveTexture", MethodType.methodType(void.class, int.class));
            MethodHandle bindTex = findStaticOptional(pub, gl11, "glBindTexture", MethodType.methodType(void.class, int.class, int.class));
            MethodHandle debv = findStaticPair(pub, gl32, "glDrawElementsBaseVertex", arbDebv, "glDrawElementsBaseVertex",
                    MethodType.methodType(void.class, int.class, int.class, int.class, long.class, int.class));
            ShaderCompileHandles shaders = bindShaderCompileHandles(pub, gl20);

            if (genBuf == null || delBuf == null || bindBuf == null || bufDataSize == null
                    || bufDataBuf == null || bufSub == null || copyBuf == null || genVao == null
                    || delVao == null || bindVao == null || enableAttr == null || attrIPtr == null
                    || attrPtr == null || useProg == null || delProg == null || getUnif == null
                    || matBuf == null || u3f == null || u4f == null || u1i == null || u1f == null
                    || getInt == null || activeTex == null || bindTex == null || debv == null
                    || shaders == null) {
                logInfo(diag, "VESSEL_LWJGL2_BIND_FAILED", "Required LWJGL 2 terrain GL methods missing");
                return null;
            }

            MethodType mdiType = MethodType.methodType(void.class, int.class, int.class, long.class, int.class, int.class);
            MethodHandle mdi = findStaticOptional(pub, gl43, "glMultiDrawElementsIndirect", mdiType);
            boolean mdiIsCore = mdi != null;
            if (mdi == null) {
                mdi = findStaticPair(pub, arbMdi, "glMultiDrawElementsIndirect",
                        arbMdi, "glMultiDrawElementsIndirectARB", mdiType);
            }
            CapProbe probe = CapProbe.create(pub, glCtxClass, mdiIsCore, false);
            return new Lwjgl2TerrainGl(
                    genBuf, delBuf, bindBuf, bufDataSize, bufDataBuf, bufSub, copyBuf,
                    genVao, delVao, bindVao, enableAttr, disableAttr, attr4f, attrIPtr, attrPtr,
                    mdi, debv, useProg, delProg, getUnif, matBuf, u3f, u4f, u1i, u1f,
                    getInt, activeTex, bindTex, shaders, probe, mdiOverride, diag);
        }

        @Override public int genBuffers() {
            try { return (int) glGenBuffers.invokeExact(); }
            catch (Throwable t) { throw wrapGlFailure(diag, "glGenBuffers", t); }
        }

        @Override public void deleteBuffers(int buffer) {
            try { glDeleteBuffers.invokeExact(buffer); }
            catch (Throwable t) { throw wrapGlFailure(diag, "glDeleteBuffers", t); }
        }

        @Override public void bindBuffer(int target, int buffer) {
            try { glBindBuffer.invokeExact(target, buffer); }
            catch (Throwable t) { throw wrapGlFailure(diag, "glBindBuffer", t); }
        }

        @Override public void bufferData(int target, long sizeBytes, int usage) {
            try { glBufferDataSize.invokeExact(target, sizeBytes, usage); }
            catch (Throwable t) { throw wrapGlFailure(diag, "glBufferData(size)", t); }
        }

        @Override public void bufferData(int target, ByteBuffer data, int usage) {
            try { glBufferDataBuf.invokeExact(target, data, usage); }
            catch (Throwable t) { throw wrapGlFailure(diag, "glBufferData(buf)", t); }
        }

        @Override public void bufferSubData(int target, long offsetBytes, ByteBuffer data) {
            try { glBufferSubData.invokeExact(target, offsetBytes, data); }
            catch (Throwable t) { throw wrapGlFailure(diag, "glBufferSubData", t); }
        }

        @Override public void copyBufferSubData(
                int readTarget, int writeTarget, long readOffset, long writeOffset, long sizeBytes) {
            try { glCopyBufferSubData.invokeExact(readTarget, writeTarget, readOffset, writeOffset, sizeBytes); }
            catch (Throwable t) { throw wrapGlFailure(diag, "glCopyBufferSubData", t); }
        }

        @Override public int genVertexArrays() {
            try { return (int) glGenVertexArrays.invokeExact(); }
            catch (Throwable t) { throw wrapGlFailure(diag, "glGenVertexArrays", t); }
        }

        @Override public void deleteVertexArrays(int vao) {
            try { glDeleteVertexArrays.invokeExact(vao); }
            catch (Throwable t) { throw wrapGlFailure(diag, "glDeleteVertexArrays", t); }
        }

        @Override public void bindVertexArray(int vao) {
            try { glBindVertexArray.invokeExact(vao); }
            catch (Throwable t) { throw wrapGlFailure(diag, "glBindVertexArray", t); }
        }

        @Override public void enableVertexAttribArray(int index) {
            try { glEnableVertexAttribArray.invokeExact(index); }
            catch (Throwable t) { throw wrapGlFailure(diag, "glEnableVertexAttribArray", t); }
        }

        @Override public void disableVertexAttribArray(int index) {
            if (glDisableVertexAttribArray == null) {
                return;
            }
            try { glDisableVertexAttribArray.invokeExact(index); }
            catch (Throwable t) { throw wrapGlFailure(diag, "glDisableVertexAttribArray", t); }
        }

        @Override public void vertexAttrib4f(int index, float x, float y, float z, float w) {
            if (glVertexAttrib4f == null) {
                return;
            }
            try { glVertexAttrib4f.invokeExact(index, x, y, z, w); }
            catch (Throwable t) { throw wrapGlFailure(diag, "glVertexAttrib4f", t); }
        }

        @Override public void vertexAttribIPointer(
                int index, int size, int type, int stride, long pointerOffset) {
            try { glVertexAttribIPointer.invokeExact(index, size, type, stride, pointerOffset); }
            catch (Throwable t) { throw wrapGlFailure(diag, "glVertexAttribIPointer", t); }
        }

        @Override public void vertexAttribPointer(
                int index, int size, int type, boolean normalized, int stride, long pointerOffset) {
            try { glVertexAttribPointer.invokeExact(index, size, type, normalized, stride, pointerOffset); }
            catch (Throwable t) { throw wrapGlFailure(diag, "glVertexAttribPointer", t); }
        }

        @Override public void multiDrawElementsIndirect(
                int mode, int indexType, long indirectOffset, int drawCount, int stride) {
            if (glMultiDrawElementsIndirect == null) {
                throw new UnsupportedOperationException("glMultiDrawElementsIndirect is unavailable");
            }
            try { glMultiDrawElementsIndirect.invokeExact(mode, indexType, indirectOffset, drawCount, stride); }
            catch (Throwable t) { throw wrapGlFailure(diag, "glMultiDrawElementsIndirect", t); }
        }

        @Override public void multiDrawElementsBaseVertex(
                int mode, int[] counts, int indexType, int[] indices, int[] baseVertices, int drawCount) {
            for (int i = 0; i < drawCount; i++) {
                drawElementsBaseVertex(mode, counts[i], indexType, indices[i] & 0xFFFFFFFFL, baseVertices[i]);
            }
        }

        @Override public void drawElementsBaseVertex(
                int mode, int count, int indexType, long indexByteOffset, int baseVertex) {
            try { glDrawElementsBaseVertex.invokeExact(mode, count, indexType, indexByteOffset, baseVertex); }
            catch (Throwable t) { throw wrapGlFailure(diag, "glDrawElementsBaseVertex", t); }
        }

        @Override public int createProgram(String vertexSource, String fragmentSource) {
            return compileAndLinkProgram(shaderHandles, vertexSource, fragmentSource, diag);
        }

        @Override public void useProgram(int program) {
            try { glUseProgram.invokeExact(program); }
            catch (Throwable t) { throw wrapGlFailure(diag, "glUseProgram", t); }
        }

        @Override public void deleteProgram(int program) {
            try { glDeleteProgram.invokeExact(program); }
            catch (Throwable t) { throw wrapGlFailure(diag, "glDeleteProgram", t); }
        }

        @Override public int getUniformLocation(int program, String name) {
            try { return (int) glGetUniformLocation.invokeExact(program, (CharSequence) name); }
            catch (Throwable t) { throw wrapGlFailure(diag, "glGetUniformLocation", t); }
        }

        @Override public void uniformMatrix4fv(int location, boolean transpose, float[] matrix16) {
            matScratch.clear();
            matScratch.put(matrix16, 0, 16);
            matScratch.flip();
            try { glUniformMatrix4Buf.invokeExact(location, transpose, matScratch); }
            catch (Throwable t) { throw wrapGlFailure(diag, "glUniformMatrix4", t); }
        }

        @Override public void uniform3f(int location, float x, float y, float z) {
            try { glUniform3f.invokeExact(location, x, y, z); }
            catch (Throwable t) { throw wrapGlFailure(diag, "glUniform3f", t); }
        }

        @Override public void uniform4f(int location, float x, float y, float z, float w) {
            try { glUniform4f.invokeExact(location, x, y, z, w); }
            catch (Throwable t) { throw wrapGlFailure(diag, "glUniform4f", t); }
        }

        @Override public void uniform1i(int location, int value) {
            try { glUniform1i.invokeExact(location, value); }
            catch (Throwable t) { throw wrapGlFailure(diag, "glUniform1i", t); }
        }

        @Override public void uniform1f(int location, float value) {
            try { glUniform1f.invokeExact(location, value); }
            catch (Throwable t) { throw wrapGlFailure(diag, "glUniform1f", t); }
        }

        @Override public int getInteger(int pname) {
            try { return (int) glGetInteger.invokeExact(pname); }
            catch (Throwable t) { throw wrapGlFailure(diag, "glGetInteger", t); }
        }

        @Override public void activeTexture(int textureUnit) {
            try { glActiveTexture.invokeExact(textureUnit); }
            catch (Throwable t) { throw wrapGlFailure(diag, "glActiveTexture", t); }
        }

        @Override public void bindTexture(int target, int texture) {
            try { glBindTexture.invokeExact(target, texture); }
            catch (Throwable t) { throw wrapGlFailure(diag, "glBindTexture", t); }
        }

        @Override public boolean isMdiSupported() {
            if (mdiCapState != CAP_UNKNOWN) {
                return mdiCapState == CAP_TRUE;
            }
            if (capProbe == null) {
                return false;
            }
            byte probed = capProbe.probeMdi();
            if (probed != CAP_UNKNOWN) {
                mdiCapState = probed;
            }
            return probed == CAP_TRUE;
        }

        @Override public boolean isMultiBaseVertexSupported() {
            // LWJGL 2.9 does not expose glMultiDrawElementsBaseVertex; driver loops drawElementsBaseVertex.
            return false;
        }
    }

    // -----------------------------------------------------------------------
    // Internal reflective binding helpers
    // -----------------------------------------------------------------------

    private static final class ShaderCompileHandles {
        final MethodHandle createShader;
        final MethodHandle shaderSource;
        final MethodHandle compileShader;
        final MethodHandle getShaderi;
        final MethodHandle getShaderInfoLog;
        final boolean shaderLogHasMaxLen;
        final MethodHandle deleteShader;
        final MethodHandle createProgram;
        final MethodHandle attachShader;
        final MethodHandle detachShader;
        final MethodHandle linkProgram;
        final MethodHandle getProgrami;
        final MethodHandle getProgramInfoLog;
        final boolean programLogHasMaxLen;
        final MethodHandle deleteProgram;

        ShaderCompileHandles(
                MethodHandle createShader,
                MethodHandle shaderSource,
                MethodHandle compileShader,
                MethodHandle getShaderi,
                MethodHandle getShaderInfoLog,
                boolean shaderLogHasMaxLen,
                MethodHandle deleteShader,
                MethodHandle createProgram,
                MethodHandle attachShader,
                MethodHandle detachShader,
                MethodHandle linkProgram,
                MethodHandle getProgrami,
                MethodHandle getProgramInfoLog,
                boolean programLogHasMaxLen,
                MethodHandle deleteProgram) {
            this.createShader = createShader;
            this.shaderSource = shaderSource;
            this.compileShader = compileShader;
            this.getShaderi = getShaderi;
            this.getShaderInfoLog = getShaderInfoLog;
            this.shaderLogHasMaxLen = shaderLogHasMaxLen;
            this.deleteShader = deleteShader;
            this.createProgram = createProgram;
            this.attachShader = attachShader;
            this.detachShader = detachShader;
            this.linkProgram = linkProgram;
            this.getProgrami = getProgrami;
            this.getProgramInfoLog = getProgramInfoLog;
            this.programLogHasMaxLen = programLogHasMaxLen;
            this.deleteProgram = deleteProgram;
        }
    }

    private static ShaderCompileHandles bindShaderCompileHandles(MethodHandles.Lookup pub, Class<?> gl20) {
        MethodHandle createShader = findStaticOptional(pub, gl20, "glCreateShader", MethodType.methodType(int.class, int.class));
        MethodHandle shaderSource = findStaticOptional(pub, gl20, "glShaderSource", MethodType.methodType(void.class, int.class, CharSequence.class));
        if (shaderSource == null) {
            MethodHandle raw = findStaticOptional(pub, gl20, "glShaderSource", MethodType.methodType(void.class, int.class, String.class));
            if (raw != null) {
                shaderSource = raw.asType(MethodType.methodType(void.class, int.class, CharSequence.class));
            }
        }
        MethodHandle compileShader = findStaticOptional(pub, gl20, "glCompileShader", MethodType.methodType(void.class, int.class));
        MethodHandle getShaderi = findStaticPair(pub, gl20, "glGetShaderi", gl20, "glGetShader",
                MethodType.methodType(int.class, int.class, int.class));
        MethodHandle getShaderLog = findStaticOptional(pub, gl20, "glGetShaderInfoLog",
                MethodType.methodType(String.class, int.class, int.class));
        boolean shaderLogHasMax = getShaderLog != null;
        if (getShaderLog == null) {
            getShaderLog = findStaticOptional(pub, gl20, "glGetShaderInfoLog", MethodType.methodType(String.class, int.class));
        }
        MethodHandle deleteShader = findStaticOptional(pub, gl20, "glDeleteShader", MethodType.methodType(void.class, int.class));
        MethodHandle createProg = findStaticOptional(pub, gl20, "glCreateProgram", MethodType.methodType(int.class));
        MethodHandle attach = findStaticOptional(pub, gl20, "glAttachShader", MethodType.methodType(void.class, int.class, int.class));
        MethodHandle detach = findStaticOptional(pub, gl20, "glDetachShader", MethodType.methodType(void.class, int.class, int.class));
        MethodHandle link = findStaticOptional(pub, gl20, "glLinkProgram", MethodType.methodType(void.class, int.class));
        MethodHandle getProgi = findStaticPair(pub, gl20, "glGetProgrami", gl20, "glGetProgram",
                MethodType.methodType(int.class, int.class, int.class));
        MethodHandle getProgLog = findStaticOptional(pub, gl20, "glGetProgramInfoLog",
                MethodType.methodType(String.class, int.class, int.class));
        boolean progLogHasMax = getProgLog != null;
        if (getProgLog == null) {
            getProgLog = findStaticOptional(pub, gl20, "glGetProgramInfoLog", MethodType.methodType(String.class, int.class));
        }
        MethodHandle deleteProg = findStaticOptional(pub, gl20, "glDeleteProgram", MethodType.methodType(void.class, int.class));
        if (createShader == null || shaderSource == null || compileShader == null || getShaderi == null
                || deleteShader == null || createProg == null || attach == null || link == null
                || getProgi == null || deleteProg == null) {
            return null;
        }
        return new ShaderCompileHandles(
                createShader, shaderSource, compileShader, getShaderi, getShaderLog, shaderLogHasMax,
                deleteShader, createProg, attach, detach, link, getProgi, getProgLog, progLogHasMax,
                deleteProg);
    }

    private static int compileAndLinkProgram(
            ShaderCompileHandles h, String vertexSource, String fragmentSource, HostDiagRing diag) {
        if (vertexSource == null || fragmentSource == null) {
            return 0;
        }
        int vs = 0;
        int fs = 0;
        int prog = 0;
        boolean attachedVs = false;
        boolean attachedFs = false;
        try {
            vs = (int) h.createShader.invokeExact(GL_VERTEX_SHADER);
            if (vs <= 0) {
                return 0;
            }
            h.shaderSource.invokeExact(vs, (CharSequence) vertexSource);
            h.compileShader.invokeExact(vs);
            if ((int) h.getShaderi.invokeExact(vs, GL_COMPILE_STATUS) != GL_TRUE) {
                logWarn(diag, "VESSEL_VSH_COMPILE_FAILED", "Vertex shader compile failed: " + readShaderLog(h, vs));
                return 0;
            }

            fs = (int) h.createShader.invokeExact(GL_FRAGMENT_SHADER);
            if (fs <= 0) {
                return 0;
            }
            h.shaderSource.invokeExact(fs, (CharSequence) fragmentSource);
            h.compileShader.invokeExact(fs);
            if ((int) h.getShaderi.invokeExact(fs, GL_COMPILE_STATUS) != GL_TRUE) {
                logWarn(diag, "VESSEL_FSH_COMPILE_FAILED", "Fragment shader compile failed: " + readShaderLog(h, fs));
                return 0;
            }

            prog = (int) h.createProgram.invokeExact();
            if (prog <= 0) {
                return 0;
            }
            h.attachShader.invokeExact(prog, vs);
            attachedVs = true;
            h.attachShader.invokeExact(prog, fs);
            attachedFs = true;
            h.linkProgram.invokeExact(prog);
            if ((int) h.getProgrami.invokeExact(prog, GL_LINK_STATUS) != GL_TRUE) {
                logWarn(diag, "VESSEL_PROG_LINK_FAILED", "Terrain program link failed: " + readProgramLog(h, prog));
                int failedProg = prog;
                prog = 0;
                if (h.detachShader != null) {
                    if (attachedVs) {
                        h.detachShader.invokeExact(failedProg, vs);
                        attachedVs = false;
                    }
                    if (attachedFs) {
                        h.detachShader.invokeExact(failedProg, fs);
                        attachedFs = false;
                    }
                }
                h.deleteProgram.invokeExact(failedProg);
                return 0;
            }
            return prog;
        } catch (Throwable t) {
            if (prog > 0) {
                try {
                    h.deleteProgram.invokeExact(prog);
                } catch (Throwable suppressed) {
                    t.addSuppressed(suppressed);
                }
            }
            throw wrapGlFailure(diag, "createProgram", t);
        } finally {
            if (prog > 0 && h.detachShader != null) {
                if (attachedVs) {
                    try {
                        h.detachShader.invokeExact(prog, vs);
                    } catch (Throwable t) {
                        logWarn(diag, "VESSEL_SHADER_CLEANUP_FAILED", "glDetachShader(vs) failed: " + t);
                    }
                }
                if (attachedFs) {
                    try {
                        h.detachShader.invokeExact(prog, fs);
                    } catch (Throwable t) {
                        logWarn(diag, "VESSEL_SHADER_CLEANUP_FAILED", "glDetachShader(fs) failed: " + t);
                    }
                }
            }
            if (vs > 0) {
                try {
                    h.deleteShader.invokeExact(vs);
                } catch (Throwable t) {
                    logWarn(diag, "VESSEL_SHADER_CLEANUP_FAILED", "glDeleteShader(vs) failed: " + t);
                }
            }
            if (fs > 0) {
                try {
                    h.deleteShader.invokeExact(fs);
                } catch (Throwable t) {
                    logWarn(diag, "VESSEL_SHADER_CLEANUP_FAILED", "glDeleteShader(fs) failed: " + t);
                }
            }
        }
    }

    private static String readShaderLog(ShaderCompileHandles h, int shader) {
        if (h.getShaderInfoLog == null) {
            return "";
        }
        try {
            if (h.shaderLogHasMaxLen) {
                int len = (int) h.getShaderi.invokeExact(shader, GL_INFO_LOG_LENGTH);
                int max = Math.max(1, Math.min(MAX_SHADER_LOG_BYTES, len > 0 ? len : MAX_SHADER_LOG_BYTES));
                return (String) h.getShaderInfoLog.invokeExact(shader, max);
            }
            return (String) h.getShaderInfoLog.invokeExact(shader);
        } catch (Throwable t) {
            return "<log unavailable: " + t + ">";
        }
    }

    private static String readProgramLog(ShaderCompileHandles h, int program) {
        if (h.getProgramInfoLog == null) {
            return "";
        }
        try {
            if (h.programLogHasMaxLen) {
                int len = (int) h.getProgrami.invokeExact(program, GL_INFO_LOG_LENGTH);
                int max = Math.max(1, Math.min(MAX_SHADER_LOG_BYTES, len > 0 ? len : MAX_SHADER_LOG_BYTES));
                return (String) h.getProgramInfoLog.invokeExact(program, max);
            }
            return (String) h.getProgramInfoLog.invokeExact(program);
        } catch (Throwable t) {
            return "<log unavailable: " + t + ">";
        }
    }

    private static final class PointerBufferHandles {
        final MethodHandle allocateDirect;
        final MethodHandle put;
        final MethodHandle position;
        final MethodHandle limit;

        PointerBufferHandles(
                MethodHandle allocateDirect,
                MethodHandle put,
                MethodHandle position,
                MethodHandle limit) {
            this.allocateDirect = allocateDirect;
            this.put = put;
            this.position = position;
            this.limit = limit;
        }
    }

    private static PointerBufferHandles bindPointerBufferHandles(
            MethodHandles.Lookup pub, Class<?> ptrBufClass) {
        if (ptrBufClass == null) {
            return null;
        }
        MethodHandle alloc = findStaticOptional(
                pub, ptrBufClass, "allocateDirect", MethodType.methodType(ptrBufClass, int.class));
        MethodHandle put = findVirtualOptional(
                pub, ptrBufClass, "put", MethodType.methodType(ptrBufClass, int.class, long.class));
        if (put == null) {
            put = findVirtualOptional(
                    pub, ptrBufClass, "put", MethodType.methodType(void.class, int.class, long.class));
        }
        MethodHandle pos = findVirtualWithSelfReturn(pub, ptrBufClass, "position", int.class);
        MethodHandle lim = findVirtualWithSelfReturn(pub, ptrBufClass, "limit", int.class);
        if (alloc == null || put == null || pos == null || lim == null) {
            return null;
        }
        return new PointerBufferHandles(
                alloc.asType(MethodType.methodType(Object.class, int.class)),
                put.asType(MethodType.methodType(void.class, Object.class, int.class, long.class)),
                pos.asType(MethodType.methodType(void.class, Object.class, int.class)),
                lim.asType(MethodType.methodType(void.class, Object.class, int.class)));
    }

    private static MethodHandle findVirtualWithSelfReturn(
            MethodHandles.Lookup pub, Class<?> cls, String name, Class<?> argType) {
        for (Class<?> c = cls; c != null; c = c.getSuperclass()) {
            MethodHandle mh = findVirtualOptional(pub, cls, name, MethodType.methodType(c, argType));
            if (mh != null) {
                return mh;
            }
        }
        return findVirtualOptional(pub, cls, name, MethodType.methodType(void.class, argType));
    }

    private static MethodHandle findUniformLocHandle(MethodHandles.Lookup pub, Class<?> gl20) {
        MethodHandle mh = findStaticOptional(
                pub, gl20, "glGetUniformLocation", MethodType.methodType(int.class, int.class, CharSequence.class));
        if (mh != null) {
            return mh;
        }
        MethodHandle raw = findStaticOptional(
                pub, gl20, "glGetUniformLocation", MethodType.methodType(int.class, int.class, String.class));
        return raw != null
                ? raw.asType(MethodType.methodType(int.class, int.class, CharSequence.class))
                : null;
    }

    private static final class CapProbe {
        private final MethodHandle getCapabilities;
        private final MethodHandle mdiGetter;
        private final MethodHandle mdebvGetter;

        private CapProbe(MethodHandle getCapabilities, MethodHandle mdiGetter, MethodHandle mdebvGetter) {
            this.getCapabilities = getCapabilities;
            this.mdiGetter = mdiGetter;
            this.mdebvGetter = mdebvGetter;
        }

        static CapProbe create(
                MethodHandles.Lookup pub, Class<?> glOrCtxClass, boolean mdiCore, boolean mdebvCore) {
            if (glOrCtxClass == null) {
                return null;
            }
            java.lang.reflect.Method m;
            try {
                m = glOrCtxClass.getMethod("getCapabilities");
            } catch (NoSuchMethodException e) {
                return null;
            }
            Class<?> capsClass = m.getReturnType();
            MethodHandle getCaps = findStaticOptional(
                    pub, glOrCtxClass, "getCapabilities", MethodType.methodType(capsClass));
            if (getCaps == null) {
                return null;
            }
            MethodHandle getCapsObj = getCaps.asType(MethodType.methodType(Object.class));
            MethodHandle mdiGet = findGetterOptional(
                    pub, capsClass, mdiCore ? "OpenGL43" : "GL_ARB_multi_draw_indirect");
            MethodHandle mdebvGet = findGetterOptional(
                    pub, capsClass, mdebvCore ? "OpenGL32" : "GL_ARB_draw_elements_base_vertex");
            return new CapProbe(getCapsObj, mdiGet, mdebvGet);
        }

        private static MethodHandle findGetterOptional(
                MethodHandles.Lookup pub, Class<?> capsClass, String fieldName) {
            try {
                MethodHandle raw = pub.findGetter(capsClass, fieldName, boolean.class);
                return raw.asType(MethodType.methodType(boolean.class, Object.class));
            } catch (NoSuchFieldException | IllegalAccessException | LinkageError e) {
                return null;
            }
        }

        byte probeMdi() {
            return probeField(mdiGetter);
        }

        byte probeMultiBaseVertex() {
            return probeField(mdebvGetter);
        }

        private byte probeField(MethodHandle getter) {
            if (getter == null) {
                return CAP_FALSE;
            }
            try {
                Object caps = getCapabilities.invokeExact();
                if (caps == null) {
                    return CAP_UNKNOWN;
                }
                return ((boolean) getter.invokeExact(caps)) ? CAP_TRUE : CAP_FALSE;
            } catch (IllegalStateException e) {
                // No OpenGL context is current on this thread yet; retry on next call.
                return CAP_UNKNOWN;
            } catch (Throwable t) {
                if (t instanceof Error) {
                    throw (Error) t;
                }
                return CAP_FALSE;
            }
        }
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
            MethodType type) {
        if (primary != null) {
            MethodHandle mh = findStaticOptional(lookup, primary, primaryName, type);
            if (mh != null) {
                return mh;
            }
        }
        return fallback != null ? findStaticOptional(lookup, fallback, fallbackName, type) : null;
    }

    private static MethodHandle findStaticOptional(
            MethodHandles.Lookup lookup, Class<?> owner, String name, MethodType type) {
        if (owner == null) {
            return null;
        }
        try {
            return lookup.findStatic(owner, name, type);
        } catch (NoSuchMethodException | IllegalAccessException | LinkageError e) {
            return null;
        }
    }

    private static MethodHandle findVirtualOptional(
            MethodHandles.Lookup lookup, Class<?> owner, String name, MethodType type) {
        if (owner == null) {
            return null;
        }
        try {
            return lookup.findVirtual(owner, name, type);
        } catch (NoSuchMethodException | IllegalAccessException | LinkageError e) {
            return null;
        }
    }

    private static Throwable recordRestoreFailure(
            HostDiagRing diag, String site, Throwable primary, Throwable firstRestore, Throwable t) {
        if (t instanceof VirtualMachineError) {
            throw (VirtualMachineError) t;
        }
        logWarn(diag, "VESSEL_GL_RESTORE_FAILED", site + " failed: " + t);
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

    private static RuntimeException wrapGlFailure(HostDiagRing diag, String callName, Throwable t) {
        if (t instanceof Error) {
            throw (Error) t;
        }
        logWarn(diag, "VESSEL_GL_CALL_FAILED", callName + " failed: " + t);
        if (t instanceof RuntimeException) {
            return (RuntimeException) t;
        }
        return new IllegalStateException(callName + " failed", t);
    }

    private static RuntimeException rethrowUnchecked(Throwable t) {
        if (t instanceof Error) {
            throw (Error) t;
        }
        if (t instanceof RuntimeException) {
            return (RuntimeException) t;
        }
        return new IllegalStateException("Unexpected Vessel terrain driver failure", t);
    }

    private static void logInfo(HostDiagRing diag, String code, String message) {
        if (diag != null) {
            diag.info(code, message);
        }
    }

    private static void logWarn(HostDiagRing diag, String code, String message) {
        if (diag != null) {
            diag.warn(code, message);
        }
    }

    // -----------------------------------------------------------------------
    // Internal zero-boxing primitive maps and resident section records
    // -----------------------------------------------------------------------

    private static final class SectionEntry {
        long key;
        int sx;
        int sy;
        int sz;
        int slot;
        long generation;
        int sliceFirstVertex;
        int vertexCount;
        long caveVisMask36;
        int nonEmptyBucketMask;
        final int[] bucketFirstVertex = new int[BUCKET_COUNT];
        final int[] bucketVertexCount = new int[BUCKET_COUNT];
    }

    private static final class CachedProgram {
        final int programId;
        int locModelView = -1;
        int locProjection = -1;
        int locRegionOrigin = -1;
        int locAlphaCutoff = -1;
        int locBlockAtlas = -1;
        int locLightmap = -1;
        int locFogColor = -1;
        int locFogStart = -1;
        int locFogEnd = -1;
        int locFogShape = -1;

        CachedProgram(int programId) {
            this.programId = programId;
        }
    }

    private static final class DimensionState {
        final int dim;
        final LongObjMap<GpuRegion> regions = new LongObjMap<GpuRegion>(16);
        final LongObjMap<SectionEntry> sections = new LongObjMap<SectionEntry>(256);
        final LongLongMap sectionGenerations = new LongLongMap(256);
        final LongLongMap emptySealedMasks = new LongLongMap(64);
        final BoundedLongWatermarkMap unloadedSectionGenerations;
        final BoundedLongWatermarkMap unloadedColumnGenerations;
        GpuRegion[] activeRegions = new GpuRegion[16];
        int activeRegionCount;
        int activeSectionCount;
        int sealedSectionCount;
        boolean hasSyBounds;
        int minSySeen;
        int maxSySeen;

        DimensionState(int dim, int maxUnloadTombstones) {
            this.dim = dim;
            this.unloadedSectionGenerations = new BoundedLongWatermarkMap(maxUnloadTombstones);
            this.unloadedColumnGenerations = new BoundedLongWatermarkMap(maxUnloadTombstones);
        }

        void recordSy(int sy) {
            if (!hasSyBounds) {
                hasSyBounds = true;
                minSySeen = sy;
                maxSySeen = sy;
            } else {
                if (sy < minSySeen) minSySeen = sy;
                if (sy > maxSySeen) maxSySeen = sy;
            }
        }

        void addRegion(long regKey, GpuRegion region) {
            if (activeRegionCount == activeRegions.length) {
                activeRegions = Arrays.copyOf(activeRegions, activeRegions.length * 2);
            }
            region.indexInDim = activeRegionCount;
            activeRegions[activeRegionCount++] = region;
            regions.put(regKey, region);
        }

        void removeRegion(long regKey, GpuRegion region) {
            regions.remove(regKey);
            int idx = region.indexInDim;
            if (idx >= 0 && idx < activeRegionCount) {
                int last = activeRegionCount - 1;
                GpuRegion moved = activeRegions[last];
                activeRegions[idx] = moved;
                activeRegions[last] = null;
                if (moved != null && idx != last) {
                    moved.indexInDim = idx;
                }
                activeRegionCount = last;
                region.indexInDim = -1;
            }
        }
    }

    private static int mix64To32(long k) {
        long h = k * 0x9E3779B97F4A7C15L;
        h ^= (h >>> 32);
        return (int) (h ^ (h >>> 16));
    }

    private static final class LongObjMap<V> {
        private static final byte EMPTY = 0;
        private static final byte USED = 1;
        private static final byte TOMB = 2;

        private long[] keys;
        private Object[] vals;
        private byte[] states;
        private int mask;
        private int size;
        private int occupied;

        LongObjMap(int initialCap) {
            int cap = 16;
            while (cap < initialCap) {
                cap <<= 1;
            }
            this.keys = new long[cap];
            this.vals = new Object[cap];
            this.states = new byte[cap];
            this.mask = cap - 1;
        }

        @SuppressWarnings("unchecked")
        V get(long key) {
            int idx = mix64To32(key) & mask;
            while (true) {
                byte st = states[idx];
                if (st == EMPTY) {
                    return null;
                }
                if (st == USED && keys[idx] == key) {
                    return (V) vals[idx];
                }
                idx = (idx + 1) & mask;
            }
        }

        void put(long key, V value) {
            if ((occupied + 1) * 10 >= keys.length * 7) {
                rehash(size * 2 >= keys.length ? keys.length * 2 : keys.length);
            }
            int idx = mix64To32(key) & mask;
            int firstTomb = -1;
            while (true) {
                byte st = states[idx];
                if (st == EMPTY) {
                    int target = firstTomb >= 0 ? firstTomb : idx;
                    if (states[target] == EMPTY) {
                        occupied++;
                    }
                    keys[target] = key;
                    vals[target] = value;
                    states[target] = USED;
                    size++;
                    return;
                }
                if (st == USED) {
                    if (keys[idx] == key) {
                        vals[idx] = value;
                        return;
                    }
                } else if (firstTomb < 0) {
                    firstTomb = idx;
                }
                idx = (idx + 1) & mask;
            }
        }

        void remove(long key) {
            int idx = mix64To32(key) & mask;
            while (true) {
                byte st = states[idx];
                if (st == EMPTY) {
                    return;
                }
                if (st == USED && keys[idx] == key) {
                    states[idx] = TOMB;
                    vals[idx] = null;
                    size--;
                    return;
                }
                idx = (idx + 1) & mask;
            }
        }

        private void rehash(int newCap) {
            long[] oldKeys = keys;
            Object[] oldVals = vals;
            byte[] oldStates = states;
            keys = new long[newCap];
            vals = new Object[newCap];
            states = new byte[newCap];
            mask = newCap - 1;
            size = 0;
            occupied = 0;
            for (int i = 0; i < oldKeys.length; i++) {
                if (oldStates[i] == USED) {
                    int idx = mix64To32(oldKeys[i]) & mask;
                    while (states[idx] == USED) {
                        idx = (idx + 1) & mask;
                    }
                    keys[idx] = oldKeys[i];
                    vals[idx] = oldVals[i];
                    states[idx] = USED;
                    size++;
                    occupied++;
                }
            }
        }
    }

    private static final class LongLongMap {
        private static final byte EMPTY = 0;
        private static final byte USED = 1;
        private static final byte TOMB = 2;

        private long[] keys;
        private long[] vals;
        private byte[] states;
        private int mask;
        private int size;
        private int occupied;

        LongLongMap(int initialCap) {
            int cap = 16;
            while (cap < initialCap) {
                cap <<= 1;
            }
            this.keys = new long[cap];
            this.vals = new long[cap];
            this.states = new byte[cap];
            this.mask = cap - 1;
        }

        boolean containsKey(long key) {
            int idx = mix64To32(key) & mask;
            while (true) {
                byte st = states[idx];
                if (st == EMPTY) {
                    return false;
                }
                if (st == USED && keys[idx] == key) {
                    return true;
                }
                idx = (idx + 1) & mask;
            }
        }

        long get(long key, long defaultValue) {
            int idx = mix64To32(key) & mask;
            while (true) {
                byte st = states[idx];
                if (st == EMPTY) {
                    return defaultValue;
                }
                if (st == USED && keys[idx] == key) {
                    return vals[idx];
                }
                idx = (idx + 1) & mask;
            }
        }

        void put(long key, long value) {
            if ((occupied + 1) * 10 >= keys.length * 7) {
                rehash(size * 2 >= keys.length ? keys.length * 2 : keys.length);
            }
            int idx = mix64To32(key) & mask;
            int firstTomb = -1;
            while (true) {
                byte st = states[idx];
                if (st == EMPTY) {
                    int target = firstTomb >= 0 ? firstTomb : idx;
                    if (states[target] == EMPTY) {
                        occupied++;
                    }
                    keys[target] = key;
                    vals[target] = value;
                    states[target] = USED;
                    size++;
                    return;
                }
                if (st == USED) {
                    if (keys[idx] == key) {
                        vals[idx] = value;
                        return;
                    }
                } else if (firstTomb < 0) {
                    firstTomb = idx;
                }
                idx = (idx + 1) & mask;
            }
        }

        boolean remove(long key) {
            int idx = mix64To32(key) & mask;
            while (true) {
                byte st = states[idx];
                if (st == EMPTY) {
                    return false;
                }
                if (st == USED && keys[idx] == key) {
                    states[idx] = TOMB;
                    size--;
                    return true;
                }
                idx = (idx + 1) & mask;
            }
        }

        int removeColumn(int cx, int cz) {
            long targetPrefix = (((long) cx & 0x3FFFFFL) << 42) | (((long) cz & 0x3FFFFFL) << 20);
            long prefixMask = ~0xFFFFFL;
            int removed = 0;
            for (int i = 0; i < keys.length; i++) {
                if (states[i] == USED && (keys[i] & prefixMask) == targetPrefix) {
                    states[i] = TOMB;
                    size--;
                    removed++;
                }
            }
            return removed;
        }

        int removeColumnIntoTombstones(
                int cx,
                int cz,
                BoundedLongWatermarkMap tombstones,
                boolean hasWatermark,
                long explicitWatermark) {
            long targetPrefix = (((long) cx & 0x3FFFFFL) << 42) | (((long) cz & 0x3FFFFFL) << 20);
            long prefixMask = ~0xFFFFFL;
            int removed = 0;
            for (int i = 0; i < keys.length; i++) {
                if (states[i] == USED && (keys[i] & prefixMask) == targetPrefix) {
                    long wm = hasWatermark ? Math.max(vals[i], explicitWatermark) : vals[i];
                    tombstones.putMax(keys[i], wm);
                    states[i] = TOMB;
                    size--;
                    removed++;
                }
            }
            return removed;
        }

        void clear() {
            Arrays.fill(states, EMPTY);
            size = 0;
            occupied = 0;
        }

        private void rehash(int newCap) {
            long[] oldKeys = keys;
            long[] oldVals = vals;
            byte[] oldStates = states;
            keys = new long[newCap];
            vals = new long[newCap];
            states = new byte[newCap];
            mask = newCap - 1;
            size = 0;
            occupied = 0;
            for (int i = 0; i < oldKeys.length; i++) {
                if (oldStates[i] == USED) {
                    int idx = mix64To32(oldKeys[i]) & mask;
                    while (states[idx] == USED) {
                        idx = (idx + 1) & mask;
                    }
                    keys[idx] = oldKeys[i];
                    vals[idx] = oldVals[i];
                    states[idx] = USED;
                    size++;
                    occupied++;
                }
            }
        }
    }

    private static final class BoundedLongWatermarkMap {
        private final LongLongMap map = new LongLongMap(16);
        private final LongLongMap seqMap = new LongLongMap(16);
        private long[] ringKeys = new long[16];
        private long[] ringSeqs = new long[16];
        private int ringHead;
        private int ringCount;
        private long nextSeq;
        private int maxEntries;
        private volatile boolean hasEvictedFloor;
        private volatile long evictedWatermarkFloor = Long.MIN_VALUE;

        BoundedLongWatermarkMap(int maxEntries) {
            this.maxEntries = Math.max(0, maxEntries);
        }

        int size() {
            return map.size;
        }

        boolean containsKey(long key) {
            return map.size > 0 && map.containsKey(key);
        }

        long get(long key, long defaultValue) {
            return map.size > 0 ? map.get(key, defaultValue) : defaultValue;
        }

        boolean hasEvictedFloor() {
            return hasEvictedFloor;
        }

        long evictedFloor() {
            return evictedWatermarkFloor;
        }

        boolean isAtOrBelowEvictedFloor(long generation) {
            return hasEvictedFloor && generation <= evictedWatermarkFloor;
        }

        private void recordEvicted(long watermark) {
            if (!hasEvictedFloor || watermark > evictedWatermarkFloor) {
                evictedWatermarkFloor = watermark;
                hasEvictedFloor = true;
            }
        }

        void putMax(long key, long watermark) {
            if (maxEntries <= 0) {
                recordEvicted(watermark);
                return;
            }
            if (map.containsKey(key)) {
                long prev = map.get(key, Long.MIN_VALUE);
                if (watermark > prev) {
                    map.put(key, watermark);
                }
                long seq = ++nextSeq;
                seqMap.put(key, seq);
                appendRing(key, seq);
                return;
            }
            evictTo(maxEntries - 1);
            // Clamp newly inserted untracked keys up to evictedWatermarkFloor so an unstamped
            // removal of a previously evicted key cannot lower its effective watermark below floor.
            long effective = hasEvictedFloor && evictedWatermarkFloor > watermark
                    ? evictedWatermarkFloor
                    : watermark;
            long seq = ++nextSeq;
            map.put(key, effective);
            seqMap.put(key, seq);
            appendRing(key, seq);
        }

        private void appendRing(long key, long seq) {
            if (ringCount == ringKeys.length) {
                compactOrGrowRing();
            }
            int tail = (ringHead + ringCount) % ringKeys.length;
            ringKeys[tail] = key;
            ringSeqs[tail] = seq;
            ringCount++;
        }

        void remove(long key) {
            if (map.size > 0 && map.remove(key)) {
                seqMap.remove(key);
                if (map.size == 0) {
                    ringHead = 0;
                    ringCount = 0;
                }
            }
        }

        void setMaxEntries(int newMax) {
            this.maxEntries = Math.max(0, newMax);
            evictTo(this.maxEntries);
            if (this.maxEntries == 0) {
                map.clear();
                seqMap.clear();
                ringHead = 0;
                ringCount = 0;
            }
        }

        private void evictTo(int targetSize) {
            while (map.size > targetSize && ringCount > 0) {
                long oldestKey = ringKeys[ringHead];
                long oldestSeq = ringSeqs[ringHead];
                ringHead++;
                if (ringHead == ringKeys.length) {
                    ringHead = 0;
                }
                ringCount--;
                if (seqMap.size > 0
                        && seqMap.containsKey(oldestKey)
                        && seqMap.get(oldestKey, 0L) == oldestSeq) {
                    long evictedWm = map.get(oldestKey, Long.MIN_VALUE);
                    map.remove(oldestKey);
                    seqMap.remove(oldestKey);
                    recordEvicted(evictedWm);
                }
            }
        }

        private void compactOrGrowRing() {
            int needed = map.size + 1;
            int newCap = ringKeys.length;
            if (needed > newCap) {
                int capLimit = maxEntries > Integer.MAX_VALUE / 2 ? Integer.MAX_VALUE : maxEntries * 2;
                if (capLimit < 16) {
                    capLimit = 16;
                }
                if (needed > capLimit) {
                    capLimit = needed;
                }
                int doubled = newCap > Integer.MAX_VALUE / 2 ? Integer.MAX_VALUE : newCap * 2;
                newCap = Math.min(capLimit, Math.max(doubled, needed));
            }
            long[] nextKeys = new long[newCap];
            long[] nextSeqs = new long[newCap];
            int written = 0;
            for (int i = 0; i < ringCount; i++) {
                int pos = (ringHead + i) % ringKeys.length;
                long k = ringKeys[pos];
                long s = ringSeqs[pos];
                if (seqMap.size > 0 && seqMap.containsKey(k) && seqMap.get(k, 0L) == s) {
                    nextKeys[written] = k;
                    nextSeqs[written] = s;
                    written++;
                }
            }
            ringKeys = nextKeys;
            ringSeqs = nextSeqs;
            ringHead = 0;
            ringCount = written;
        }
    }

    private static final class BfsVisitedMap {
        private final long[] keys;
        private final int[] vals;
        private final int[] stamps;
        private final int mask;
        private final int maxEntries;
        private int stamp = 1;
        private int count;

        BfsVisitedMap(int capacity) {
            this.keys = new long[capacity];
            this.vals = new int[capacity];
            this.stamps = new int[capacity];
            this.mask = capacity - 1;
            this.maxEntries = (capacity * 3) >>> 2;
        }

        void clear() {
            if (stamp == Integer.MAX_VALUE) {
                Arrays.fill(stamps, 0);
                stamp = 1;
            } else {
                stamp++;
            }
            count = 0;
        }

        int get(long key) {
            int idx = mix64To32(key) & mask;
            while (stamps[idx] == stamp) {
                if (keys[idx] == key) {
                    return vals[idx];
                }
                idx = (idx + 1) & mask;
            }
            return 0;
        }

        boolean isReachable(long key) {
            return (get(key) & BFS_FLAG_REACHABLE) != 0;
        }

        boolean put(long key, int value) {
            int idx = mix64To32(key) & mask;
            while (stamps[idx] == stamp) {
                if (keys[idx] == key) {
                    vals[idx] = value;
                    return true;
                }
                idx = (idx + 1) & mask;
            }
            if (count >= maxEntries) {
                return false;
            }
            keys[idx] = key;
            vals[idx] = value;
            stamps[idx] = stamp;
            count++;
            return true;
        }
    }
}
