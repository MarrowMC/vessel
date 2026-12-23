package com.marrow.hostcore;

import java.lang.invoke.MethodHandle;
import java.lang.invoke.MethodHandles;
import java.lang.invoke.MethodType;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.lang.ref.Reference;
import java.lang.ref.ReferenceQueue;
import java.lang.ref.WeakReference;
import java.lang.reflect.Modifier;
import java.math.BigInteger;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.function.Predicate;
import java.util.zip.CRC32;

/**
 * Standalone JVM-side baked-model and biome-color exporter producing Vessel's
 * canonical little-endian {@code MMD2} v1 binary table for native chunk meshing
 * across Minecraft 1.7.10, 1.21.1, and 26.1.2.
 *
 * <p>Pure Java 8 with zero hardcoded obfuscated literals and zero third-party
 * mod-loader dependencies. Every Minecraft class, field, and method accessed by
 * {@link ReflectiveModelExportSource} resolves strictly through
 * {@link SymbolTable}.
 *
 * <p>Binary layout (matches {@code packages/engine/chunk/mmdl2_codec.blood}
 * byte-for-byte; all multi-byte integers are little-endian, tightly packed):
 * <ul>
 *   <li>Header (32 B): {@code u32 magic = 0x32444D4D} ("MMD2"), {@code u32 version = 1},
 *       {@code u32 flags} ({@code bit 0 = PACK_FLAG_NETHER_SHADE}),
 *       {@code u32 state_count}, {@code u32 variant_count}, {@code u32 quad_count},
 *       {@code u32 biome_count}, {@code u32 total_bytes}. No inline CRC is embedded
 *       in the 32-byte header (and trailing bytes are rejected); use
 *       {@link #computeCrc32(byte[])} and {@link #verify(byte[], int)} for transport
 *       integrity checks.</li>
 *   <li>{@code StateEntry} (16 B): {@code u32 first_variant}, {@code u16 variant_count},
 *       {@code u8 render_pass}, {@code u8 flags} ({@code 0..0x7F}; {@code cull_self}
 *       lives on {@code PaddedSection18.flags}), {@code u16 fast_cube_id},
 *       {@code u16 pad} (0), {@code u32 constant_tint_abgr8}.</li>
 *   <li>{@code VariantEntry} (10 B): {@code u16 weight}, {@code u32 first_quad},
 *       {@code u16 quad_count}, {@code u8 cull_face_mask}, {@code u8 pad} (0).</li>
 *   <li>{@code QuadEntry} (56 B): 4 vertices of 13 B each ({@code u16 x, y, z}
 *       encoded as {@code POS_BIAS + round(blocks * POS_SCALE)} with
 *       {@code POS_BIAS = 16384, POS_SCALE = 4096}, covering {@code [-4.0, +11.99975]}
 *       and enclosing vanilla {@code [-1.0, 2.0]} bounds; {@code u16 u, v} normalized
 *       {@code [0.0, 1.0]}; {@code i8 nx, ny, nz} in {@code [-127, 127]}), followed by
 *       4 B metadata ({@code u8 cull_face}, {@code u8 tint_channel}, {@code u8 shade},
 *       {@code u8 sprite_flags}).</li>
 *   <li>{@code BiomeColorEntry} (12 B): {@code u32 grass_abgr8},
 *       {@code u32 foliage_abgr8}, {@code u32 water_abgr8}.</li>
 * </ul>
 */
public final class VesselMmdl2Exporter {
    /** Little-endian magic word {@code "MMD2"} ({@code 0x4D, 0x4D, 0x44, 0x32}). */
    public static final int MAGIC = 0x32444D4D;

    /** Supported {@code MMD2} wire format version ({@code MMDL2_VERSION}). */
    public static final int VERSION = 1;

    /** Default empty pack header flags. */
    public static final int PACK_FLAGS_NONE = 0;

    /** Pack header flag: use vanilla Nether directional shading ({@code UP/DOWN = 0.9}). */
    public static final int PACK_FLAG_NETHER_SHADE = 1 << 0;

    /** Fixed {@code MMD2} header size in bytes ({@code 8 * 4 = 32 B}). */
    public static final int HEADER_BYTES = 32;

    /** Fixed {@code StateEntry} stride in bytes ({@code MMDL2_STATE_BYTES}). */
    public static final int STATE_ENTRY_BYTES = 16;

    /** Fixed {@code VariantEntry} stride in bytes ({@code MMDL2_VARIANT_BYTES}). */
    public static final int VARIANT_ENTRY_BYTES = 10;

    /** Fixed vertex stride in bytes ({@code 5 x u16 + 3 x i8 = 13 B}, {@code MMDL2_VERTEX_BYTES}). */
    public static final int VERTEX_BYTES = 13;

    /** Number of vertices in a quad. */
    public static final int VERTS_PER_QUAD = 4;

    /** Trailing metadata byte count per {@code QuadEntry}. */
    public static final int QUAD_META_BYTES = 4;

    /** Fixed {@code QuadEntry} stride in bytes ({@code 4 * 13 + 4 = 56 B}, {@code MMDL2_QUAD_BYTES}). */
    public static final int QUAD_ENTRY_BYTES = VERTS_PER_QUAD * VERTEX_BYTES + QUAD_META_BYTES;

    /** Fixed {@code BiomeColorEntry} stride in bytes ({@code MMDL2_BIOME_BYTES}). */
    public static final int BIOME_ENTRY_BYTES = 12;

    /** Maximum image byte length representable in a single JVM {@code byte[]}. */
    public static final int MAX_TOTAL_BYTES = Integer.MAX_VALUE - 8;

    /** Maximum unsigned 16-bit integer value. */
    public static final int U16_MAX = 0xFFFF;

    /** Sentinel {@code fast_cube_id} marking a custom or non-fast-cube block state. */
    public static final int NO_FAST_CUBE = 0xFFFF;

    /** Fixed-point vertex position scale: {@code 4096} units equal {@code 1.0} block ({@code MMDL2_POS_SCALE}). */
    public static final int POS_SCALE = 4096;

    /** Unsigned fixed-point bias: {@code 0.0} blocks equals {@code 16384} ({@code MMDL2_POS_BIAS}). */
    public static final int POS_BIAS = 16384;

    /** Vanilla baked-model minimum block-local coordinate clamp ({@code -1.0}, matching {@code -16}). */
    public static final float POS_MIN = -1.0f;

    /** Vanilla baked-model maximum block-local coordinate clamp ({@code 2.0}, matching {@code 32}). */
    public static final float POS_MAX = 2.0f;

    /** Vanilla baked-model coordinate span ({@code 3.0}, matching {@code 48}). */
    public static final float POS_SPAN = 3.0f;

    /** Exact quantized {@code u16} value representing {@code 0.0} ({@code 16384}). */
    public static final int QUANT_ZERO = POS_BIAS;

    /** Exact quantized {@code u16} value representing {@code 1.0} ({@code 20480}). */
    public static final int QUANT_ONE = POS_BIAS + POS_SCALE;

    /** Default vanilla plains water tint in ABGR8 byte order (fallback before biome export). */
    private static final int DEFAULT_WATER_COLOR_ABGR8 = rgbToAbgr8(0x3F76E4);
    /** Default opaque white constant state tint in ABGR8 byte order. */
    public static final int DEFAULT_CONSTANT_TINT_ABGR8 = 0xFFFFFFFF;

    /** Render pass 0: opaque solid geometry. */
    public static final int PASS_SOLID = 0;

    /** Render pass 1: alpha-tested mipped cutout geometry. */
    public static final int PASS_CUTOUT_MIPPED = 1;

    /** Render pass 2: alpha-tested non-mipped cutout geometry. */
    public static final int PASS_CUTOUT = 2;

    /** Render pass 3: alpha-blended translucent geometry. */
    public static final int PASS_TRANSLUCENT = 3;

    /** Highest valid v1 render pass value. */
    public static final int MAX_RENDER_PASS = PASS_TRANSLUCENT;

    /** {@code StateEntry.flags} bit 0: vanilla horizontal ({@code XZ}) position jitter. */
    public static final int STATE_FLAG_OFFSET_XZ = 1 << 0;

    /** {@code StateEntry.flags} bit 1: vanilla 3D ({@code XYZ}) position jitter. */
    public static final int STATE_FLAG_OFFSET_XYZ = 1 << 1;

    /** {@code StateEntry.flags} bit 2: full opaque unit cube occluding all 6 neighbors. */
    public static final int STATE_FLAG_OPAQUE_FULL = 1 << 2;

    /** {@code StateEntry.flags} bit 3: select among variants using seeded position hash. */
    public static final int STATE_FLAG_RANDOM_VARIANT = 1 << 3;

    /** {@code StateEntry.flags} bit 4: block state is a fluid. */
    public static final int STATE_FLAG_FLUID = 1 << 4;

    /** {@code StateEntry.flags} bit 5: emit all listed variants together (multipart model). */
    public static final int STATE_FLAG_MULTIPART = 1 << 5;

    /**
     * {@code StateEntry.flags} bit 6: non-opaque state casting vanilla {@code 0.2} smooth AO shade
     * without culling adjacent faces (for example leaves, ice, slime, or spawner).
     */
    public static final int STATE_FLAG_OCCLUDES_LIGHT = 1 << 6;

    /** Bitmask of all defined v1 {@code StateEntry.flags} bits ({@code MMDL2_STATE_FLAGS_MASK}). */
    public static final int STATE_FLAGS_VALID_MASK = 0x7F;

    /** Downward face index ({@code -Y}). */
    public static final int FACE_DOWN = 0;

    /** Upward face index ({@code +Y}). */
    public static final int FACE_UP = 1;

    /** Northward face index ({@code -Z}). */
    public static final int FACE_NORTH = 2;

    /** Southward face index ({@code +Z}). */
    public static final int FACE_SOUTH = 3;

    /** Westward face index ({@code -X}). */
    public static final int FACE_WEST = 4;

    /** Eastward face index ({@code +X}). */
    public static final int FACE_EAST = 5;

    /** Sentinel {@code cull_face} value for unculled quads. */
    public static final int FACE_NONE = 6;

    /** Number of cardinal cube faces ({@code 0..5}). */
    public static final int FACE_COUNT = 6;

    /** Bitmask covering all 6 cardinal faces ({@code 0x3F}). */
    public static final int CULL_MASK_ALL = 0x3F;

    /** {@code QuadEntry.tint_channel} 0: untinted. */
    public static final int TINT_NONE = 0;

    /** {@code QuadEntry.tint_channel} 1: biome grass tint. */
    public static final int TINT_GRASS = 1;

    /** {@code QuadEntry.tint_channel} 2: biome foliage tint. */
    public static final int TINT_FOLIAGE = 2;

    /** {@code QuadEntry.tint_channel} 3: biome water tint. */
    public static final int TINT_WATER = 3;

    /** {@code QuadEntry.tint_channel} 4: constant per-block or block-color tint. */
    public static final int TINT_CONSTANT = 4;

    /** Highest valid v1 {@code tint_channel} value. */
    public static final int MAX_TINT_CHANNEL = TINT_CONSTANT;

    /** {@code QuadEntry.sprite_flags} bit 0: animated atlas sprite. */
    public static final int SPRITE_FLAG_ANIMATED = 1 << 0;

    /** {@code QuadEntry.sprite_flags} bit 1: cutout alpha-tested sprite. */
    public static final int SPRITE_FLAG_CUTOUT = 1 << 1;

    /** {@code QuadEntry.sprite_flags} bit 2: emissive full-bright sprite. */
    public static final int SPRITE_FLAG_EMISSIVE = 1 << 2;

    /** Bitmask of all defined v1 {@code sprite_flags} bits. */
    public static final int SPRITE_FLAGS_VALID_MASK = 0x07;

    /** Number of 32-bit ints in one vanilla {@code DefaultVertexFormat.BLOCK} baked quad. */
    public static final int BAKED_QUAD_INTS = 32;

    /** Number of 32-bit ints per vertex in {@code DefaultVertexFormat.BLOCK}. */
    public static final int BAKED_VERTEX_STRIDE_INTS = 8;

    /** Vanilla {@code BlockBehaviour.getMaxHorizontalOffset()} default ({@code 0.25}). */
    public static final float DEFAULT_MAX_HORIZONTAL_OFFSET = 0.25f;

    /** Vanilla {@code BlockBehaviour.getMaxVerticalOffset()} default ({@code 0.2}). */
    public static final float DEFAULT_MAX_VERTICAL_OFFSET = 0.2f;

    /** Deterministic {@code RandomSource} seed matching vanilla {@code ModelBlockRenderer}. */
    public static final long DEFAULT_MODEL_SEED = 42L;

    /** Default opaque white biome tint in ABGR8 byte order. */
    public static final int DEFAULT_BIOME_COLOR_ABGR8 = 0xFFFFFFFF;

    private static final double POS_SCALE_D = 4096.0;
    private static final double POS_BIAS_D = 16384.0;
    private static final float POS_SCALE_F = 4096.0f;
    private static final double U16_MAX_D = 65535.0;
    private static final double INV_U16_D = 1.0 / 65535.0;
    private static final BigInteger BIG_U16_MAX = BigInteger.valueOf(U16_MAX);
    private static final double HALF_TIE_EPS = 1.0e-9;
    private static final long U32_MAX = 0xFFFFFFFFL;
    private static final long LCG_MULT = 25214903917L;
    private static final long LCG_ADD = 11L;
    private static final long LCG_MASK = 0xFFFFFFFFFFFFL;
    private static final int MAX_MODEL_DEPTH = 8;
    private static final int MAX_AUTO_EXPORT_STATES = 1_048_576;
    private static final int LEGACY_MAX_BLOCK_IDS = 4096;
    private static final int LEGACY_META_COUNT = 16;
    private static final int LEGACY_RENDER_INVISIBLE = -1;
    private static final int LEGACY_RENDER_FLUID = 4;

    private static final Object EXPORT_GUARD_LOCK = new Object();
    private static final ReferenceQueue<OffHeapRegion> EXPORT_GUARD_QUEUE = new ReferenceQueue<OffHeapRegion>();
    private static final Map<WeakRegionKey, ReloadGuardSlot> EXPORT_GUARDS = new HashMap<WeakRegionKey, ReloadGuardSlot>();
    private static final String[] DIRECTION_FIELD_NAMES = {
        "DOWN", "UP", "NORTH", "SOUTH", "WEST", "EAST"
    };

    private static final byte[][] CUBE_FACE_NORMALS = {
        {0, -127, 0},
        {0, 127, 0},
        {0, 0, -127},
        {0, 0, 127},
        {-127, 0, 0},
        {127, 0, 0}
    };

    // Right-handed CCW outward corner coordinates [face][corner][xyz] matching mesher.blood.
    private static final float[][][] CUBE_FACE_POS = {
        {{0f, 0f, 0f}, {1f, 0f, 0f}, {1f, 0f, 1f}, {0f, 0f, 1f}},
        {{0f, 1f, 0f}, {0f, 1f, 1f}, {1f, 1f, 1f}, {1f, 1f, 0f}},
        {{1f, 1f, 0f}, {1f, 0f, 0f}, {0f, 0f, 0f}, {0f, 1f, 0f}},
        {{0f, 1f, 1f}, {0f, 0f, 1f}, {1f, 0f, 1f}, {1f, 1f, 1f}},
        {{0f, 1f, 0f}, {0f, 0f, 0f}, {0f, 0f, 1f}, {0f, 1f, 1f}},
        {{1f, 1f, 1f}, {1f, 0f, 1f}, {1f, 0f, 0f}, {1f, 1f, 0f}}
    };

    // UV selector [face][corner][uvIndex] where 0 picks min (u0/v0) and 1 picks max (u1/v1).
    private static final int[][][] CUBE_FACE_UV_SEL = {
        {{0, 0}, {1, 0}, {1, 1}, {0, 1}},
        {{0, 0}, {0, 1}, {1, 1}, {1, 0}},
        {{0, 0}, {0, 1}, {1, 1}, {1, 0}},
        {{0, 0}, {0, 1}, {1, 1}, {1, 0}},
        {{0, 0}, {0, 1}, {1, 1}, {1, 0}},
        {{0, 0}, {0, 1}, {1, 1}, {1, 0}}
    };

    private VesselMmdl2Exporter() {}

    // -------------------------------------------------------------------------
    // Public data types
    // -------------------------------------------------------------------------

    /** Decoded 32-byte {@code MMD2} v1 header and computed section byte offsets. */
    public static final class Header {
        private final int magic;
        private final int version;
        private final int flags;
        private final long stateCount;
        private final long variantCount;
        private final long quadCount;
        private final long biomeCount;
        private final long totalBytes;

        Header(
            int magic,
            int version,
            int flags,
            long stateCount,
            long variantCount,
            long quadCount,
            long biomeCount,
            long totalBytes
        ) {
            this.magic = magic;
            this.version = version;
            this.flags = flags;
            this.stateCount = stateCount;
            this.variantCount = variantCount;
            this.quadCount = quadCount;
            this.biomeCount = biomeCount;
            this.totalBytes = totalBytes;
        }

        /** Magic word ({@link #MAGIC}). */
        public int magic() {
            return magic;
        }

        /** Format version ({@link #VERSION}). */
        public int version() {
            return version;
        }

        /** Pack-level header flags (for example {@link #PACK_FLAG_NETHER_SHADE}). */
        public int flags() {
            return flags;
        }

        /** Unsigned 32-bit number of {@code StateEntry} records. */
        public long stateCount() {
            return stateCount;
        }

        /** Unsigned 32-bit number of {@code VariantEntry} records. */
        public long variantCount() {
            return variantCount;
        }

        /** Unsigned 32-bit number of {@code QuadEntry} records. */
        public long quadCount() {
            return quadCount;
        }

        /** Unsigned 32-bit number of {@code BiomeColorEntry} records. */
        public long biomeCount() {
            return biomeCount;
        }

        /** Unsigned 32-bit total byte length of the {@code MMD2} image. */
        public long totalBytes() {
            return totalBytes;
        }

        /** Byte offset of the first {@code StateEntry} ({@code 32}). */
        public long statesOffset() {
            return HEADER_BYTES;
        }

        /** Byte offset of the first {@code VariantEntry}. */
        public long variantsOffset() {
            return HEADER_BYTES + stateCount * STATE_ENTRY_BYTES;
        }

        /** Byte offset of the first {@code QuadEntry}. */
        public long quadsOffset() {
            return variantsOffset() + variantCount * VARIANT_ENTRY_BYTES;
        }

        /** Byte offset of the first {@code BiomeColorEntry}. */
        public long biomesOffset() {
            return quadsOffset() + quadCount * QUAD_ENTRY_BYTES;
        }

        @Override
        public boolean equals(Object o) {
            if (this == o) {
                return true;
            }
            if (!(o instanceof Header)) {
                return false;
            }
            Header other = (Header) o;
            return magic == other.magic
                && version == other.version
                && flags == other.flags
                && stateCount == other.stateCount
                && variantCount == other.variantCount
                && quadCount == other.quadCount
                && biomeCount == other.biomeCount
                && totalBytes == other.totalBytes;
        }

        @Override
        public int hashCode() {
            int h = magic;
            h = 31 * h + version;
            h = 31 * h + flags;
            h = 31 * h + Long.hashCode(stateCount);
            h = 31 * h + Long.hashCode(variantCount);
            h = 31 * h + Long.hashCode(quadCount);
            h = 31 * h + Long.hashCode(biomeCount);
            h = 31 * h + Long.hashCode(totalBytes);
            return h;
        }

        @Override
        public String toString() {
            return "Header{version=" + version
                + ", flags=0x" + Integer.toHexString(flags)
                + ", states=" + stateCount
                + ", variants=" + variantCount
                + ", quads=" + quadCount
                + ", biomes=" + biomeCount
                + ", totalBytes=" + totalBytes + "}";
        }
    }

    /** Immutable 16-byte {@code StateEntry} record. */
    public static final class StateEntry {
        private final long firstVariant;
        private final int variantCount;
        private final int renderPass;
        private final int flags;
        private final int fastCubeId;
        private final int pad;
        private final int constantTintAbgr8;

        /** Creates a {@code StateEntry} record. */
        public StateEntry(
            long firstVariant,
            int variantCount,
            int renderPass,
            int flags,
            int fastCubeId,
            int pad,
            int constantTintAbgr8
        ) {
            this.firstVariant = firstVariant;
            this.variantCount = variantCount;
            this.renderPass = renderPass;
            this.flags = flags;
            this.fastCubeId = fastCubeId;
            this.pad = pad;
            this.constantTintAbgr8 = constantTintAbgr8;
        }

        /** Index of the first {@code VariantEntry} for this state. */
        public long firstVariant() {
            return firstVariant;
        }

        /** Number of {@code VariantEntry} records referenced by this state. */
        public int variantCount() {
            return variantCount;
        }

        /** Render pass ({@code 0=Solid, 1=CutoutMipped, 2=Cutout, 3=Translucent}). */
        public int renderPass() {
            return renderPass;
        }

        /** Bitmask of {@code STATE_FLAG_*} bits. */
        public int flags() {
            return flags;
        }

        /** Fast-cube atlas ID, or {@link #NO_FAST_CUBE} ({@code 0xFFFF}). */
        public int fastCubeId() {
            return fastCubeId;
        }

        /** Reserved alignment padding ({@code 0} in v1). */
        public int pad() {
            return pad;
        }

        /** Alias for {@link #pad()}. */
        public int reserved() {
            return pad;
        }

        /** Constant ABGR8 tint used when {@code QuadEntry.tintChannel() == TINT_CONSTANT}. */
        public int constantTintAbgr8() {
            return constantTintAbgr8;
        }

        @Override
        public boolean equals(Object o) {
            if (this == o) {
                return true;
            }
            if (!(o instanceof StateEntry)) {
                return false;
            }
            StateEntry other = (StateEntry) o;
            return firstVariant == other.firstVariant
                && variantCount == other.variantCount
                && renderPass == other.renderPass
                && flags == other.flags
                && fastCubeId == other.fastCubeId
                && pad == other.pad
                && constantTintAbgr8 == other.constantTintAbgr8;
        }

        @Override
        public int hashCode() {
            int h = Long.hashCode(firstVariant);
            h = 31 * h + variantCount;
            h = 31 * h + renderPass;
            h = 31 * h + flags;
            h = 31 * h + fastCubeId;
            h = 31 * h + pad;
            h = 31 * h + constantTintAbgr8;
            return h;
        }
    }

    /** Immutable 10-byte {@code VariantEntry} record. */
    public static final class VariantEntry {
        private final int weight;
        private final int quadCount;
        private final long firstQuad;
        private final int cullFaceMask;

        /** Creates a {@code VariantEntry} record. */
        public VariantEntry(int weight, int quadCount, long firstQuad, int cullFaceMask) {
            this.weight = weight;
            this.quadCount = quadCount;
            this.firstQuad = firstQuad;
            this.cullFaceMask = cullFaceMask;
        }

        /** Unsigned 16-bit selection weight. */
        public int weight() {
            return weight;
        }

        /** Unsigned 16-bit quad count. */
        public int quadCount() {
            return quadCount;
        }

        /** Unsigned 32-bit index of the first {@code QuadEntry}. */
        public long firstQuad() {
            return firstQuad;
        }

        /** 6-bit mask of cardinal faces carrying cullable quads ({@code bits 0..5 = -Y/+Y/-Z/+Z/-X/+X}). */
        public int cullFaceMask() {
            return cullFaceMask;
        }

        @Override
        public boolean equals(Object o) {
            if (this == o) {
                return true;
            }
            if (!(o instanceof VariantEntry)) {
                return false;
            }
            VariantEntry other = (VariantEntry) o;
            return weight == other.weight
                && quadCount == other.quadCount
                && firstQuad == other.firstQuad
                && cullFaceMask == other.cullFaceMask;
        }

        @Override
        public int hashCode() {
            int h = weight;
            h = 31 * h + quadCount;
            h = 31 * h + Long.hashCode(firstQuad);
            h = 31 * h + cullFaceMask;
            return h;
        }
    }

    /** Immutable quantized 13-byte quad vertex. */
    public static final class QuadVertex {
        private final int x;
        private final int y;
        private final int z;
        private final int u;
        private final int v;
        private final byte nx;
        private final byte ny;
        private final byte nz;

        private QuadVertex(int x, int y, int z, int u, int v, byte nx, byte ny, byte nz) {
            this.x = x;
            this.y = y;
            this.z = z;
            this.u = u;
            this.v = v;
            this.nx = nx;
            this.ny = ny;
            this.nz = nz;
        }

        /** Creates a vertex from already-quantized unsigned 16-bit coords/UVs and signed normals. */
        public static QuadVertex ofQuantized(int x, int y, int z, int u, int v, byte nx, byte ny, byte nz) {
            checkU16("x", x);
            checkU16("y", y);
            checkU16("z", z);
            checkU16("u", u);
            checkU16("v", v);
            return new QuadVertex(x, y, z, u, v, clampNormalByte(nx), clampNormalByte(ny), clampNormalByte(nz));
        }

        /** Quantizes floating-point position ({@code [-1.0, 2.0]}), UV ({@code [0.0, 1.0]}), and normal. */
        public static QuadVertex fromFloats(float x, float y, float z, float u, float v, float nx, float ny, float nz) {
            return new QuadVertex(
                quantizePos(x),
                quantizePos(y),
                quantizePos(z),
                quantizeUv(u),
                quantizeUv(v),
                quantizeNormal(nx),
                quantizeNormal(ny),
                quantizeNormal(nz)
            );
        }

        /** Quantized {@code x} in {@code [0, 65535]}. */
        public int x() {
            return x;
        }

        /** Quantized {@code y} in {@code [0, 65535]}. */
        public int y() {
            return y;
        }

        /** Quantized {@code z} in {@code [0, 65535]}. */
        public int z() {
            return z;
        }

        /** Quantized {@code u} in {@code [0, 65535]}. */
        public int u() {
            return u;
        }

        /** Quantized {@code v} in {@code [0, 65535]}. */
        public int v() {
            return v;
        }

        /** Signed normal X in {@code [-127, 127]}. */
        public byte nx() {
            return nx;
        }

        /** Signed normal Y in {@code [-127, 127]}. */
        public byte ny() {
            return ny;
        }

        /** Signed normal Z in {@code [-127, 127]}. */
        public byte nz() {
            return nz;
        }

        /** Dequantized X position in {@code [-1.0, 2.0]}. */
        public float posX() {
            return dequantizePos(x);
        }

        /** Dequantized Y position in {@code [-1.0, 2.0]}. */
        public float posY() {
            return dequantizePos(y);
        }

        /** Dequantized Z position in {@code [-1.0, 2.0]}. */
        public float posZ() {
            return dequantizePos(z);
        }

        /** Dequantized U coordinate in {@code [0.0, 1.0]}. */
        public float texU() {
            return dequantizeUv(u);
        }

        /** Dequantized V coordinate in {@code [0.0, 1.0]}. */
        public float texV() {
            return dequantizeUv(v);
        }

        /** Dequantized normal X in {@code [-1.0, 1.0]}. */
        public float normX() {
            return dequantizeNormal(nx);
        }

        /** Dequantized normal Y in {@code [-1.0, 1.0]}. */
        public float normY() {
            return dequantizeNormal(ny);
        }

        /** Dequantized normal Z in {@code [-1.0, 1.0]}. */
        public float normZ() {
            return dequantizeNormal(nz);
        }

        @Override
        public boolean equals(Object o) {
            if (this == o) {
                return true;
            }
            if (!(o instanceof QuadVertex)) {
                return false;
            }
            QuadVertex other = (QuadVertex) o;
            return x == other.x
                && y == other.y
                && z == other.z
                && u == other.u
                && v == other.v
                && nx == other.nx
                && ny == other.ny
                && nz == other.nz;
        }

        @Override
        public int hashCode() {
            int h = x;
            h = 31 * h + y;
            h = 31 * h + z;
            h = 31 * h + u;
            h = 31 * h + v;
            h = 31 * h + nx;
            h = 31 * h + ny;
            h = 31 * h + nz;
            return h;
        }
    }

    /** Immutable 56-byte {@code QuadEntry} (4 vertices + 4-byte metadata). */
    public static final class QuadEntry {
        private final QuadVertex v0;
        private final QuadVertex v1;
        private final QuadVertex v2;
        private final QuadVertex v3;
        private final int cullFace;
        private final int tintChannel;
        private final boolean shade;
        private final int spriteFlags;

        /** Creates a validated {@code QuadEntry} from four vertices and metadata. */
        public QuadEntry(
            QuadVertex v0,
            QuadVertex v1,
            QuadVertex v2,
            QuadVertex v3,
            int cullFace,
            int tintChannel,
            boolean shade,
            int spriteFlags
        ) {
            this.v0 = Objects.requireNonNull(v0, "v0");
            this.v1 = Objects.requireNonNull(v1, "v1");
            this.v2 = Objects.requireNonNull(v2, "v2");
            this.v3 = Objects.requireNonNull(v3, "v3");
            if (cullFace < 0 || cullFace > FACE_NONE) {
                throw new IllegalArgumentException("Invalid cullFace: " + cullFace);
            }
            if (tintChannel < 0 || tintChannel > MAX_TINT_CHANNEL) {
                throw new IllegalArgumentException("Invalid tintChannel: " + tintChannel);
            }
            if ((spriteFlags & ~SPRITE_FLAGS_VALID_MASK) != 0) {
                throw new IllegalArgumentException("Invalid spriteFlags: 0x" + Integer.toHexString(spriteFlags));
            }
            this.cullFace = cullFace;
            this.tintChannel = tintChannel;
            this.shade = shade;
            this.spriteFlags = spriteFlags;
        }

        /** Creates a validated {@code QuadEntry} from a 4-element vertex array. */
        public static QuadEntry of(QuadVertex[] vertices, int cullFace, int tintChannel, boolean shade, int spriteFlags) {
            if (vertices == null || vertices.length != VERTS_PER_QUAD) {
                throw new IllegalArgumentException(
                    "Quad requires exactly 4 vertices, got " + (vertices == null ? "null" : vertices.length));
            }
            return new QuadEntry(vertices[0], vertices[1], vertices[2], vertices[3], cullFace, tintChannel, shade, spriteFlags);
        }

        /** Returns vertex {@code index} in {@code 0..3}. */
        public QuadVertex vertex(int index) {
            switch (index) {
                case 0: return v0;
                case 1: return v1;
                case 2: return v2;
                case 3: return v3;
                default: throw new IndexOutOfBoundsException("Vertex index out of range: " + index);
            }
        }

        /** Cull face ({@code 0..5} = {@code -Y/+Y/-Z/+Z/-X/+X}, {@code 6} = none). */
        public int cullFace() {
            return cullFace;
        }

        /** Tint channel ({@code 0=none, 1=grass, 2=foliage, 3=water, 4=constant}). */
        public int tintChannel() {
            return tintChannel;
        }

        /** Whether directional diffuse shading applies. */
        public boolean shade() {
            return shade;
        }

        /** Encoded shade byte ({@code 1} if shaded, {@code 0} otherwise). */
        public int shadeByte() {
            return shade ? 1 : 0;
        }

        /** Sprite flag bitmask ({@code bit0=animated, bit1=cutout, bit2=emissive}). */
        public int spriteFlags() {
            return spriteFlags;
        }

        @Override
        public boolean equals(Object o) {
            if (this == o) {
                return true;
            }
            if (!(o instanceof QuadEntry)) {
                return false;
            }
            QuadEntry other = (QuadEntry) o;
            return cullFace == other.cullFace
                && tintChannel == other.tintChannel
                && shade == other.shade
                && spriteFlags == other.spriteFlags
                && v0.equals(other.v0)
                && v1.equals(other.v1)
                && v2.equals(other.v2)
                && v3.equals(other.v3);
        }

        @Override
        public int hashCode() {
            int h = v0.hashCode();
            h = 31 * h + v1.hashCode();
            h = 31 * h + v2.hashCode();
            h = 31 * h + v3.hashCode();
            h = 31 * h + cullFace;
            h = 31 * h + tintChannel;
            h = 31 * h + (shade ? 1 : 0);
            h = 31 * h + spriteFlags;
            return h;
        }
    }

    /** Immutable 12-byte {@code BiomeColorEntry} record (ABGR8 little-endian). */
    public static final class BiomeColorEntry {
        private final int grassAbgr8;
        private final int foliageAbgr8;
        private final int waterAbgr8;

        /** Creates a biome entry from pre-packed ABGR8 colors. */
        public BiomeColorEntry(int grassAbgr8, int foliageAbgr8, int waterAbgr8) {
            this.grassAbgr8 = grassAbgr8;
            this.foliageAbgr8 = foliageAbgr8;
            this.waterAbgr8 = waterAbgr8;
        }

        /** Creates a biome entry from Minecraft's opaque {@code 0xRRGGBB} colors. */
        public static BiomeColorEntry fromRgb(int grassRgb, int foliageRgb, int waterRgb) {
            return new BiomeColorEntry(rgbToAbgr8(grassRgb), rgbToAbgr8(foliageRgb), rgbToAbgr8(waterRgb));
        }

        /** Grass tint in ABGR8 order. */
        public int grassAbgr8() {
            return grassAbgr8;
        }

        /** Foliage tint in ABGR8 order. */
        public int foliageAbgr8() {
            return foliageAbgr8;
        }

        /** Water tint in ABGR8 order. */
        public int waterAbgr8() {
            return waterAbgr8;
        }

        @Override
        public boolean equals(Object o) {
            if (this == o) {
                return true;
            }
            if (!(o instanceof BiomeColorEntry)) {
                return false;
            }
            BiomeColorEntry other = (BiomeColorEntry) o;
            return grassAbgr8 == other.grassAbgr8
                && foliageAbgr8 == other.foliageAbgr8
                && waterAbgr8 == other.waterAbgr8;
        }

        @Override
        public int hashCode() {
            return 31 * (31 * grassAbgr8 + foliageAbgr8) + waterAbgr8;
        }
    }

    /** Unpacked variant description passed to {@link Mmdl2Builder}. */
    public static final class VariantSpec {
        private final int weight;
        private final int cullFaceMask;
        private final List<QuadEntry> quads;

        private VariantSpec(int weight, int cullFaceMask, List<QuadEntry> quads) {
            this.weight = weight;
            this.cullFaceMask = cullFaceMask;
            this.quads = quads;
        }

        /** Creates a validated variant specification. */
        public static VariantSpec of(int weight, int cullFaceMask, List<QuadEntry> quads) {
            checkU16("weight", weight);
            if ((cullFaceMask & ~CULL_MASK_ALL) != 0) {
                throw new IllegalArgumentException("Invalid cullFaceMask: 0x" + Integer.toHexString(cullFaceMask));
            }
            Objects.requireNonNull(quads, "quads");
            if (quads.size() > U16_MAX) {
                throw new IllegalArgumentException("Variant quad count exceeds u16: " + quads.size());
            }
            List<QuadEntry> copy = new ArrayList<QuadEntry>(quads.size());
            for (int i = 0; i < quads.size(); i++) {
                copy.add(Objects.requireNonNull(quads.get(i), "quad[" + i + "]"));
            }
            return new VariantSpec(weight, cullFaceMask, Collections.unmodifiableList(copy));
        }

        /** Creates a variant with default weight {@code 1}. */
        public static VariantSpec of(int cullFaceMask, List<QuadEntry> quads) {
            return of(1, cullFaceMask, quads);
        }

        /** Selection weight in {@code [0, 65535]}. */
        public int weight() {
            return weight;
        }

        /** 6-bit mask of occluded full faces. */
        public int cullFaceMask() {
            return cullFaceMask;
        }

        /** Unmodifiable list of quads in this variant. */
        public List<QuadEntry> quads() {
            return quads;
        }
    }

    /** Unpacked block-state description passed to {@link Mmdl2Builder}. */
    public static final class StateSpec {
        private static final StateSpec EMPTY = new StateSpec(
            PASS_SOLID, 0, NO_FAST_CUBE, DEFAULT_CONSTANT_TINT_ABGR8, Collections.<VariantSpec>emptyList());

        private final int renderPass;
        private final int flags;
        private final int fastCubeId;
        private final int constantTintAbgr8;
        private final List<VariantSpec> variants;

        private StateSpec(int renderPass, int flags, int fastCubeId, int constantTintAbgr8, List<VariantSpec> variants) {
            this.renderPass = renderPass;
            this.flags = flags;
            this.fastCubeId = fastCubeId;
            this.constantTintAbgr8 = constantTintAbgr8;
            this.variants = variants;
        }

        /** Returns the canonical empty state (air or invisible block, 0 variants). */
        public static StateSpec empty() {
            return EMPTY;
        }

        /** Creates a validated state specification with default opaque-white constant tint. */
        public static StateSpec of(int renderPass, int flags, int fastCubeId, List<VariantSpec> variants) {
            return of(renderPass, flags, fastCubeId, DEFAULT_CONSTANT_TINT_ABGR8, variants);
        }

        /** Creates a validated state specification with an explicit constant ABGR8 tint. */
        public static StateSpec of(
            int renderPass,
            int flags,
            int fastCubeId,
            int constantTintAbgr8,
            List<VariantSpec> variants
        ) {
            if (renderPass < 0 || renderPass > MAX_RENDER_PASS) {
                throw new IllegalArgumentException("Invalid renderPass: " + renderPass);
            }
            if ((flags & ~STATE_FLAGS_VALID_MASK) != 0) {
                throw new IllegalArgumentException("Invalid state flags: 0x" + Integer.toHexString(flags));
            }
            checkU16("fastCubeId", fastCubeId);
            Objects.requireNonNull(variants, "variants");
            if (variants.size() > U16_MAX) {
                throw new IllegalArgumentException("State variant count exceeds u16: " + variants.size());
            }
            if (variants.isEmpty()
                && renderPass == PASS_SOLID
                && flags == 0
                && fastCubeId == NO_FAST_CUBE
                && constantTintAbgr8 == DEFAULT_CONSTANT_TINT_ABGR8) {
                return EMPTY;
            }
            List<VariantSpec> copy = new ArrayList<VariantSpec>(variants.size());
            for (int i = 0; i < variants.size(); i++) {
                copy.add(Objects.requireNonNull(variants.get(i), "variant[" + i + "]"));
            }
            return new StateSpec(renderPass, flags, fastCubeId, constantTintAbgr8, Collections.unmodifiableList(copy));
        }

        /** Creates a single-variant state specification with weight {@code 1}. */
        public static StateSpec single(int renderPass, int flags, int fastCubeId, int cullFaceMask, List<QuadEntry> quads) {
            return of(renderPass, flags, fastCubeId, Collections.singletonList(VariantSpec.of(1, cullFaceMask, quads)));
        }

        /** Render pass ({@code 0..3}). */
        public int renderPass() {
            return renderPass;
        }

        /** State flag bitmask ({@code STATE_FLAG_*}). */
        public int flags() {
            return flags;
        }

        /** Fast-cube atlas ID, or {@link #NO_FAST_CUBE}. */
        public int fastCubeId() {
            return fastCubeId;
        }

        /** Constant ABGR8 tint ({@code 0xAABBGGRR}). */
        public int constantTintAbgr8() {
            return constantTintAbgr8;
        }

        /** Unmodifiable list of variants for this state. */
        public List<VariantSpec> variants() {
            return variants;
        }
    }

    /** Export and deduplication statistics reported by {@link Mmdl2Builder}. */
    public static final class ExportStats {
        private final int stateCount;
        private final int variantCount;
        private final int quadCount;
        private final int biomeCount;
        private final int totalBytes;
        private final long inputVariantCount;
        private final long inputQuadCount;
        private final long dedupedVariantSpans;
        private final long dedupedQuadRuns;
        private final long savedBytes;

        ExportStats(
            int stateCount,
            int variantCount,
            int quadCount,
            int biomeCount,
            int totalBytes,
            long inputVariantCount,
            long inputQuadCount,
            long dedupedVariantSpans,
            long dedupedQuadRuns,
            long savedBytes
        ) {
            this.stateCount = stateCount;
            this.variantCount = variantCount;
            this.quadCount = quadCount;
            this.biomeCount = biomeCount;
            this.totalBytes = totalBytes;
            this.inputVariantCount = inputVariantCount;
            this.inputQuadCount = inputQuadCount;
            this.dedupedVariantSpans = dedupedVariantSpans;
            this.dedupedQuadRuns = dedupedQuadRuns;
            this.savedBytes = savedBytes;
        }

        public int stateCount() { return stateCount; }
        public int variantCount() { return variantCount; }
        public int quadCount() { return quadCount; }
        public int biomeCount() { return biomeCount; }
        public int totalBytes() { return totalBytes; }
        public long inputVariantCount() { return inputVariantCount; }
        public long inputQuadCount() { return inputQuadCount; }
        public long dedupedVariantSpans() { return dedupedVariantSpans; }
        public long dedupedQuadRuns() { return dedupedQuadRuns; }
        public long savedBytes() { return savedBytes; }

        @Override
        public String toString() {
            return "ExportStats{states=" + stateCount
                + ", variants=" + variantCount + "/" + inputVariantCount
                + ", quads=" + quadCount + "/" + inputQuadCount
                + ", biomes=" + biomeCount
                + ", totalBytes=" + totalBytes
                + ", savedBytes=" + savedBytes + "}";
        }
    }

    /** Completed export payload with verified header and deduplication statistics. */
    public static final class ExportResult {
        private final byte[] bytes;
        private final Header header;
        private final ExportStats stats;
        private final int crc32;
        private final List<String> missingBindings;

        ExportResult(byte[] bytes, Header header, ExportStats stats) {
            this(bytes, header, stats, Collections.<String>emptyList());
        }

        ExportResult(byte[] bytes, Header header, ExportStats stats, List<String> missingBindings) {
            this.bytes = bytes;
            this.header = header;
            this.stats = stats;
            this.crc32 = computeCrc32(bytes, 0, bytes.length);
            this.missingBindings = (missingBindings == null || missingBindings.isEmpty())
                ? Collections.<String>emptyList()
                : Collections.unmodifiableList(new ArrayList<String>(missingBindings));
        }

        /** Required reflective bindings that were unavailable during export (empty when complete). */
        public List<String> missingBindings() {
            return missingBindings;
        }

        /** IEEE CRC-32 checksum over the complete encoded image (for external transport checks). */
        public int crc32() {
            return crc32;
        }

        /** Returns a defensive copy of the encoded {@code MMD2} bytes. */
        public byte[] bytes() {
            return bytes.clone();
        }

        /** Encoded payload byte length. */
        public int byteLength() {
            return bytes.length;
        }

        /** Header describing the encoded payload. */
        public Header header() {
            return header;
        }

        /** Deduplication and sizing statistics for the export. */
        public ExportStats stats() {
            return stats;
        }

        /** Copies the encoded image into {@code region} at {@code offset}. */
        public int writeTo(OffHeapRegion region, long offset) {
            Objects.requireNonNull(region, "region");
            if (offset < 0L || offset > region.byteSize() - bytes.length) {
                throw new IllegalArgumentException(
                    "OffHeapRegion too small: offset=" + offset + ", need=" + bytes.length + ", cap=" + region.byteSize());
            }
            region.putBytes(offset, bytes, 0, bytes.length);
            return bytes.length;
        }

        /** Allocates an aligned off-heap region from {@code backend} and copies this image into it. */
        public OffHeapRegion toOffHeap(NativeBackend backend) {
            Objects.requireNonNull(backend, "backend");
            OffHeapRegion region = backend.allocAligned(bytes.length, HostAbi.ALIGNMENT);
            region.putBytes(0L, bytes, 0, bytes.length);
            return region;
        }
    }

    /** Immutable vanilla block-position offset vector. */
    public static final class BlockOffset {
        /** Zero offset vector {@code (0, 0, 0)}. */
        public static final BlockOffset ZERO = new BlockOffset(0.0, 0.0, 0.0);

        private final double x;
        private final double y;
        private final double z;

        /** Creates an offset vector. */
        public BlockOffset(double x, double y, double z) {
            this.x = x;
            this.y = y;
            this.z = z;
        }

        public double x() { return x; }
        public double y() { return y; }
        public double z() { return z; }

        @Override
        public boolean equals(Object o) {
            if (this == o) {
                return true;
            }
            if (!(o instanceof BlockOffset)) {
                return false;
            }
            BlockOffset other = (BlockOffset) o;
            return Double.compare(x, other.x) == 0
                && Double.compare(y, other.y) == 0
                && Double.compare(z, other.z) == 0;
        }

        @Override
        public int hashCode() {
            int h = Double.hashCode(x);
            h = 31 * h + Double.hashCode(y);
            h = 31 * h + Double.hashCode(z);
            return h;
        }

        @Override
        public String toString() {
            return "BlockOffset{x=" + x + ", y=" + y + ", z=" + z + "}";
        }
    }

    /** Immutable verified view over a decoded {@code MMD2} v1 binary image. */
    public static final class Mmdl2Image {
        private final byte[] data;
        private final Header header;
        private final int statesOff;
        private final int variantsOff;
        private final int quadsOff;
        private final int biomesOff;

        Mmdl2Image(byte[] data, Header header) {
            this.data = data;
            this.header = header;
            this.statesOff = (int) header.statesOffset();
            this.variantsOff = (int) header.variantsOffset();
            this.quadsOff = (int) header.quadsOffset();
            this.biomesOff = (int) header.biomesOffset();
        }

        public Header header() { return header; }
        public int stateCount() { return (int) header.stateCount(); }
        public int variantCount() { return (int) header.variantCount(); }
        public int quadCount() { return (int) header.quadCount(); }
        public int biomeCount() { return (int) header.biomeCount(); }

        /** Reads {@code StateEntry} at {@code index}. */
        public StateEntry state(int index) {
            if (index < 0 || index >= stateCount()) {
                throw new IndexOutOfBoundsException("state index=" + index + ", count=" + stateCount());
            }
            int off = statesOff + index * STATE_ENTRY_BYTES;
            return new StateEntry(
                Integer.toUnsignedLong(Xxh64.le32(data, off)),
                le16(data, off + 4),
                data[off + 6] & 0xFF,
                data[off + 7] & 0xFF,
                le16(data, off + 8),
                le16(data, off + 10),
                Xxh64.le32(data, off + 12)
            );
        }

        /** Reads {@code VariantEntry} at {@code index}. */
        public VariantEntry variant(int index) {
            if (index < 0 || index >= variantCount()) {
                throw new IndexOutOfBoundsException("variant index=" + index + ", count=" + variantCount());
            }
            int off = variantsOff + index * VARIANT_ENTRY_BYTES;
            long firstQuad = Integer.toUnsignedLong(Xxh64.le32(data, off + 2));
            int quadCount = le16(data, off + 6);
            return new VariantEntry(
                le16(data, off),
                quadCount,
                firstQuad,
                data[off + 8] & 0xFF
            );
        }

        /** Reads {@code QuadEntry} at {@code index}. */
        public QuadEntry quad(int index) {
            if (index < 0 || index >= quadCount()) {
                throw new IndexOutOfBoundsException("quad index=" + index + ", count=" + quadCount());
            }
            int off = quadsOff + index * QUAD_ENTRY_BYTES;
            QuadVertex[] verts = new QuadVertex[VERTS_PER_QUAD];
            for (int v = 0; v < VERTS_PER_QUAD; v++) {
                int vo = off + v * VERTEX_BYTES;
                verts[v] = QuadVertex.ofQuantized(
                    le16(data, vo),
                    le16(data, vo + 2),
                    le16(data, vo + 4),
                    le16(data, vo + 6),
                    le16(data, vo + 8),
                    data[vo + 10],
                    data[vo + 11],
                    data[vo + 12]
                );
            }
            int mo = off + VERTS_PER_QUAD * VERTEX_BYTES;
            return QuadEntry.of(
                verts,
                data[mo] & 0xFF,
                data[mo + 1] & 0xFF,
                data[mo + 2] != 0,
                data[mo + 3] & 0xFF
            );
        }

        /** Reads {@code BiomeColorEntry} at {@code index}. */
        public BiomeColorEntry biome(int index) {
            if (index < 0 || index >= biomeCount()) {
                throw new IndexOutOfBoundsException("biome index=" + index + ", count=" + biomeCount());
            }
            int off = biomesOff + index * BIOME_ENTRY_BYTES;
            return new BiomeColorEntry(
                Xxh64.le32(data, off),
                Xxh64.le32(data, off + 4),
                Xxh64.le32(data, off + 8)
            );
        }

        /** Returns a defensive copy of the underlying binary image. */
        public byte[] toBytes() {
            return data.clone();
        }
    }

    /** Source adapter supplying block-state models and biome tint colors for export. */
    public interface ModelExportSource {
        /** Total number of block states indexed {@code 0 .. stateCount() - 1}. */
        int stateCount();

        /** Returns the state specification for {@code stateId}, or {@code null} for an empty state. */
        StateSpec exportState(int stateId);

        /** Total number of biomes indexed {@code 0 .. biomeCount() - 1}. */
        int biomeCount();

        /** Returns the biome color entry for {@code biomeId}. */
        BiomeColorEntry exportBiome(int biomeId);
    }

    /** Maps a vanilla {@code BakedQuad} tint index to an {@code MMD2} {@code tint_channel}. */
    @FunctionalInterface
    public interface TintChannelResolver {
        /** Returns a {@code TINT_*} channel in {@code 0..4}. */
        int resolve(int stateId, Object blockState, int tintIndex, boolean isFluid);

        /** Default mapping: {@code < 0 -> NONE}, fluid {@code -> WATER}, otherwise {@code CONSTANT}. */
        TintChannelResolver DEFAULT = new TintChannelResolver() {
            @Override
            public int resolve(int stateId, Object blockState, int tintIndex, boolean isFluid) {
                if (tintIndex < 0) {
                    return TINT_NONE;
                }
                return isFluid ? TINT_WATER : TINT_CONSTANT;
            }
        };
    }

    /** Optional resolver assigning compact {@code fast_cube_id} values to full-cube states. */
    @FunctionalInterface
    public interface FastCubeResolver {
        /** Returns a {@code u16} ID in {@code 0..0xFFFE}, or {@link #NO_FAST_CUBE}. */
        int resolve(int stateId, Object blockState, int renderPass, int flags, List<VariantSpec> variants);
    }

    /** Legacy 1.7.10 {@code (Block, metadata)} pair for one exported state slot. */
    public static final class LegacyBlockEntry {
        private final Object block;
        private final int meta;

        /** Creates a legacy entry; {@code block} may be {@code null} for an empty slot. */
        public LegacyBlockEntry(Object block, int meta) {
            if (meta < 0 || meta > 15) {
                throw new IllegalArgumentException("Legacy 1.7.10 metadata must be in 0..15, got " + meta);
            }
            this.block = block;
            this.meta = meta;
        }

        public Object block() { return block; }
        public int meta() { return meta; }
    }

    // -------------------------------------------------------------------------
    // Top-level export, verification, and decode entry points
    // -------------------------------------------------------------------------

    /**
     * Reflectively exports baked block-state models into {@code targetRegion} at offset {@code 0}
     * with deduplication enabled, executing at most once per {@code reloadGen} per target region.
     *
     * <p>Fail-closed and idempotent: returns {@code 0} without modifying {@code targetRegion} or
     * advancing the reload guard if {@code targetRegion} or {@code sym} is {@code null},
     * {@code mcVersion} is unsupported, {@code modelManager} is {@code null} on modern versions,
     * {@code reloadGen} is less than or equal to the last completed generation for this region,
     * any required {@link SymbolTable} binding is missing, the state registry is empty, or
     * {@code targetRegion} is smaller than the encoded {@code MMD2} image.
     *
     * @param mcVersion packed Minecraft version ({@link HostAbi#MC_1_7_10}, {@link HostAbi#MC_1_21_1}, or {@link HostAbi#MC_26_1_2})
     * @param sym verified symbol table for {@code mcVersion}
     * @param loader class loader holding Minecraft classes (falls back to {@code modelManager}'s loader when {@code null})
     * @param modelManager {@code ModelManager}, {@code BlockModelShaper}, or {@code BlockStateModelSet} on modern versions (ignored on 1.7.10)
     * @param targetRegion destination off-heap region receiving the {@code MMD2} v1 image
     * @param reloadGen monotonic resource-reload generation guard
     * @param diag optional diagnostic ring for skip and error notices
     * @return exported block-state count ({@code header.stateCount()}), or {@code 0} on graceful skip
     */
    public static int exportIntoOffHeapIfReady(
        int mcVersion,
        SymbolTable sym,
        ClassLoader loader,
        Object modelManager,
        OffHeapRegion targetRegion,
        long reloadGen,
        HostDiagRing diag
    ) {
        return exportIntoOffHeapIfReady(
            mcVersion, sym, loader, modelManager, targetRegion, 0L, reloadGen, true, null, diag
        );
    }

    /**
     * Reflectively exports baked block-state models into {@code targetRegion} starting at
     * {@code targetOffset}, executing at most once per {@code reloadGen} per {@code (targetRegion, targetOffset)}.
     *
     * <p>Fail-closed: never throws for missing symbols, missing registry data, incompatible
     * {@code modelManager}, or insufficient region capacity; returns {@code 0} without modifying
     * {@code targetRegion} or recording {@code reloadGen}.
     *
     * @param mcVersion packed Minecraft version ({@link HostAbi#MC_1_7_10}, {@link HostAbi#MC_1_21_1}, or {@link HostAbi#MC_26_1_2})
     * @param sym verified symbol table for {@code mcVersion}
     * @param loader class loader holding Minecraft classes (falls back to {@code modelManager}'s loader when {@code null})
     * @param modelManager {@code ModelManager}, {@code BlockModelShaper}, or {@code BlockStateModelSet} on modern versions (ignored on 1.7.10)
     * @param targetRegion destination off-heap region receiving the {@code MMD2} v1 image
     * @param targetOffset non-negative byte offset inside {@code targetRegion}
     * @param reloadGen monotonic resource-reload generation guard
     * @param deduplicate whether to deduplicate identical quad runs and variant spans
     * @param biomes optional biome list to include in the pack (may be {@code null})
     * @param diag optional diagnostic ring for skip and error notices
     * @return exported block-state count ({@code header.stateCount()}), or {@code 0} on graceful skip
     */
    public static int exportIntoOffHeapIfReady(
        int mcVersion,
        SymbolTable sym,
        ClassLoader loader,
        Object modelManager,
        OffHeapRegion targetRegion,
        long targetOffset,
        long reloadGen,
        boolean deduplicate,
        List<?> biomes,
        HostDiagRing diag
    ) {
        if (targetRegion == null) {
            logExportInfo(diag, "MMDL2_EXPORT_SKIP", "Skipping MMD2 export: targetRegion is null");
            return 0;
        }
        long regionCap;
        try {
            regionCap = targetRegion.byteSize();
        } catch (RuntimeException e) {
            logExportWarn(diag, "MMDL2_EXPORT_REGION_ERR", "Failed to read targetRegion byteSize: " + e);
            return 0;
        }
        if (targetOffset < 0L || targetOffset > regionCap) {
            logExportWarn(diag, "MMDL2_EXPORT_BAD_OFFSET",
                "Skipping MMD2 export: targetOffset=" + targetOffset + " out of [0, " + regionCap + "]");
            return 0;
        }
        if (sym == null) {
            logExportInfo(diag, "MMDL2_EXPORT_SKIP", "Skipping MMD2 export: symbol table is null");
            return 0;
        }
        if (mcVersion != HostAbi.MC_1_7_10
            && mcVersion != HostAbi.MC_1_21_1
            && mcVersion != HostAbi.MC_26_1_2) {
            logExportWarn(diag, "MMDL2_EXPORT_UNSUPPORTED_MC",
                "Skipping MMD2 export: unsupported mcVersion=" + mcVersion);
            return 0;
        }
        if (mcVersion != HostAbi.MC_1_7_10 && modelManager == null) {
            logExportInfo(diag, "MMDL2_EXPORT_SKIP",
                "Skipping MMD2 export: modelManager is null for mcVersion=" + mcVersion);
            return 0;
        }
        ClassLoader effLoader = (loader != null || modelManager == null)
            ? loader
            : modelManager.getClass().getClassLoader();
        List<?> effBiomes = biomes != null ? biomes : Collections.emptyList();

        ReloadGuardSlot slot = acquireReloadGuardSlot(targetRegion);
        synchronized (slot) {
            Long offsetKey = Long.valueOf(targetOffset);
            Long prevGen = slot.lastGenByOffset.get(offsetKey);
            if (prevGen != null && reloadGen <= prevGen.longValue()) {
                return 0;
            }
            ReflectiveModelExportSource source = ReflectiveModelExportSource.createIfReady(
                mcVersion, sym, effLoader, modelManager, effBiomes, diag
            );
            if (source == null || !source.hasRequiredBindings() || source.stateCount() <= 0) {
                return 0;
            }
            ExportResult result;
            try {
                result = export(source, deduplicate);
            } catch (RuntimeException e) {
                logExportWarn(diag, "MMDL2_EXPORT_FAIL", "MMD2 export failed: " + e);
                return 0;
            }
            int stateCount = result.stats().stateCount();
            if (stateCount <= 0) {
                return 0;
            }
            long avail = regionCap - targetOffset;
            if (result.byteLength() > avail) {
                logExportWarn(diag, "MMDL2_EXPORT_TOO_SMALL",
                    "Target OffHeapRegion too small for MMD2 export: need=" + result.byteLength()
                        + ", avail=" + avail + ", states=" + stateCount);
                return 0;
            }
            try {
                result.writeTo(targetRegion, targetOffset);
            } catch (RuntimeException e) {
                logExportWarn(diag, "MMDL2_EXPORT_WRITE_FAIL", "Failed writing MMD2 image to OffHeapRegion: " + e);
                return 0;
            }
            slot.lastGenByOffset.put(offsetKey, Long.valueOf(reloadGen));
            return stateCount;
        }
    }

    /**
     * Clears the recorded reload-generation history for {@code targetRegion} while keeping its
     * per-region slot registered so concurrent exports stay serialized on the same monitor.
     * Unreachable region slots are removed when polled from {@code EXPORT_GUARD_QUEUE}.
     */
    public static void clearReloadGuard(OffHeapRegion targetRegion) {
        if (targetRegion == null) {
            return;
        }
        ReloadGuardSlot slot;
        synchronized (EXPORT_GUARD_LOCK) {
            expungeStaleReloadGuardsLocked();
            slot = EXPORT_GUARDS.get(new WeakRegionKey(targetRegion, null));
        }
        if (slot != null) {
            synchronized (slot) {
                slot.lastGenByOffset.clear();
            }
        }
    }

    /** Exports all states and biomes from {@code source} with deduplication enabled. */
    public static ExportResult export(ModelExportSource source) {
        return export(source, true);
    }

    /** Exports all states and biomes from {@code source}. */
    public static ExportResult export(ModelExportSource source, boolean deduplicate) {
        Objects.requireNonNull(source, "source");
        Mmdl2Builder builder = new Mmdl2Builder();
        builder.setDeduplicate(deduplicate);
        exportInto(source, builder);
        byte[] bytes = builder.build();
        Header header = decodeHeader(bytes);
        List<String> missing = (source instanceof ReflectiveModelExportSource)
            ? ((ReflectiveModelExportSource) source).missingBindings()
            : Collections.<String>emptyList();
        return new ExportResult(bytes, header, builder.stats(), missing);
    }

    /** Appends all states and biomes from {@code source} into {@code builder}. */
    public static void exportInto(ModelExportSource source, Mmdl2Builder builder) {
        Objects.requireNonNull(source, "source");
        Objects.requireNonNull(builder, "builder");
        int states = source.stateCount();
        if (states < 0) {
            throw new IllegalArgumentException("Negative stateCount: " + states);
        }
        for (int i = 0; i < states; i++) {
            StateSpec spec = source.exportState(i);
            builder.addState(spec == null ? StateSpec.empty() : spec);
        }
        int biomes = source.biomeCount();
        if (biomes < 0) {
            throw new IllegalArgumentException("Negative biomeCount: " + biomes);
        }
        for (int i = 0; i < biomes; i++) {
            BiomeColorEntry entry = source.exportBiome(i);
            builder.addBiome(entry == null
                ? new BiomeColorEntry(DEFAULT_BIOME_COLOR_ABGR8, DEFAULT_BIOME_COLOR_ABGR8, DEFAULT_BIOME_COLOR_ABGR8)
                : entry);
        }
    }

    /**
     * Builds a new {@link ExportResult} keeping the header, state, variant, and quad tables from
     * {@code existing} byte-for-byte while replacing the trailing {@code BiomeColorEntry} table
     * with {@code biomes}.
     */
    public static ExportResult replaceBiomes(byte[] existing, BiomeColorEntry[] biomes, ExportStats prevStats) {
        Objects.requireNonNull(existing, "existing");
        Header hdr = decodeHeader(existing);
        if (hdr.totalBytes() != existing.length) {
            throw new IllegalArgumentException(
                "MMD2 length mismatch: declared=" + hdr.totalBytes() + ", actual=" + existing.length);
        }
        long prefixLong = HEADER_BYTES
            + hdr.stateCount() * STATE_ENTRY_BYTES
            + hdr.variantCount() * VARIANT_ENTRY_BYTES
            + hdr.quadCount() * QUAD_ENTRY_BYTES;
        int biomeCount = biomes == null ? 0 : biomes.length;
        long totalLong = prefixLong + (long) biomeCount * BIOME_ENTRY_BYTES;
        if (prefixLong > existing.length || totalLong > Integer.MAX_VALUE || totalLong > U32_MAX) {
            throw new IllegalArgumentException("MMD2 biome replacement exceeds size limit: " + totalLong);
        }
        int prefixLen = (int) prefixLong;
        int total = (int) totalLong;
        byte[] out = new byte[total];
        System.arraycopy(existing, 0, out, 0, prefixLen);
        Xxh64.putLe32(out, 24, biomeCount);
        Xxh64.putLe32(out, 28, total);
        int cursor = prefixLen;
        for (int i = 0; i < biomeCount; i++) {
            BiomeColorEntry entry = biomes[i];
            int g = entry != null ? entry.grassAbgr8() : DEFAULT_BIOME_COLOR_ABGR8;
            int f = entry != null ? entry.foliageAbgr8() : DEFAULT_BIOME_COLOR_ABGR8;
            int w = entry != null ? entry.waterAbgr8() : DEFAULT_BIOME_COLOR_ABGR8;
            Xxh64.putLe32(out, cursor, g);
            Xxh64.putLe32(out, cursor + 4, f);
            Xxh64.putLe32(out, cursor + 8, w);
            cursor += BIOME_ENTRY_BYTES;
        }
        Header nextHdr = decodeHeader(out);
        ExportStats nextStats = new ExportStats(
            (int) hdr.stateCount(),
            (int) hdr.variantCount(),
            (int) hdr.quadCount(),
            biomeCount,
            total,
            prevStats != null ? prevStats.inputVariantCount() : hdr.variantCount(),
            prevStats != null ? prevStats.inputQuadCount() : hdr.quadCount(),
            prevStats != null ? prevStats.dedupedVariantSpans() : 0L,
            prevStats != null ? prevStats.dedupedQuadRuns() : 0L,
            prevStats != null ? prevStats.savedBytes() : 0L
        );
        return new ExportResult(out, nextHdr, nextStats);
    }

    /** Computes the standard IEEE CRC-32 over the entire byte array. */
    public static int computeCrc32(byte[] data) {
        Objects.requireNonNull(data, "data");
        return computeCrc32(data, 0, data.length);
    }

    /** Computes the standard IEEE CRC-32 over {@code data[offset .. offset + length)}. */
    public static int computeCrc32(byte[] data, int offset, int length) {
        Objects.requireNonNull(data, "data");
        if (offset < 0 || length < 0 || offset > data.length - length) {
            throw new IllegalArgumentException(
                "Invalid CRC range: offset=" + offset + ", length=" + length + ", len=" + data.length);
        }
        CRC32 crc = new CRC32();
        crc.update(data, offset, length);
        return (int) crc.getValue();
    }

    /** Decodes and validates the 32-byte header prefix from {@code data}. */
    public static Header decodeHeader(byte[] data) {
        return decodeHeader(data, 0);
    }

    /** Decodes and validates the 32-byte header starting at {@code data[offset]}. */
    public static Header decodeHeader(byte[] data, int offset) {
        if (data == null) {
            throw new IllegalArgumentException("MMD2 buffer is null");
        }
        if (offset < 0 || data.length - offset < HEADER_BYTES) {
            throw new IllegalArgumentException(
                "MMD2 header truncated: available=" + (data.length - offset) + ", need=" + HEADER_BYTES);
        }
        int magic = Xxh64.le32(data, offset);
        if (magic != MAGIC) {
            throw new IllegalArgumentException(
                "MMD2 bad magic: 0x" + Integer.toHexString(magic) + " (expected 0x" + Integer.toHexString(MAGIC) + ")");
        }
        int version = Xxh64.le32(data, offset + 4);
        if (version != VERSION) {
            throw new IllegalArgumentException("MMD2 unsupported version: " + Integer.toUnsignedString(version));
        }
        int flags = Xxh64.le32(data, offset + 8);
        long stateCount = Integer.toUnsignedLong(Xxh64.le32(data, offset + 12));
        long variantCount = Integer.toUnsignedLong(Xxh64.le32(data, offset + 16));
        long quadCount = Integer.toUnsignedLong(Xxh64.le32(data, offset + 20));
        long biomeCount = Integer.toUnsignedLong(Xxh64.le32(data, offset + 24));
        long declaredTotal = Integer.toUnsignedLong(Xxh64.le32(data, offset + 28));

        // Max unsigned u32 * 56 = ~2.40e11; sum of 4 sections cannot overflow signed long.
        long expectedTotal = HEADER_BYTES
            + stateCount * STATE_ENTRY_BYTES
            + variantCount * VARIANT_ENTRY_BYTES
            + quadCount * QUAD_ENTRY_BYTES
            + biomeCount * BIOME_ENTRY_BYTES;
        if (expectedTotal > U32_MAX) {
            throw new IllegalArgumentException("MMD2 total_bytes overflows u32: " + expectedTotal);
        }
        if (expectedTotal != declaredTotal) {
            throw new IllegalArgumentException(
                "MMD2 total_bytes mismatch: declared=" + declaredTotal + ", expected=" + expectedTotal);
        }
        return new Header(magic, version, flags, stateCount, variantCount, quadCount, biomeCount, declaredTotal);
    }

    /** Decodes and validates a 32-byte {@code MMD2} header from {@code region} at {@code offset}. */
    public static Header decodeHeader(OffHeapRegion region, long offset) {
        if (region == null) {
            throw new IllegalArgumentException("OffHeapRegion is null");
        }
        if (offset < 0L || region.byteSize() - offset < HEADER_BYTES) {
            throw new IllegalArgumentException(
                "MMD2 off-heap header truncated: offset=" + offset + ", size=" + region.byteSize());
        }
        byte[] hdr = new byte[HEADER_BYTES];
        region.getBytes(offset, hdr, 0, HEADER_BYTES);
        return decodeHeader(hdr, 0);
    }

    /**
     * Fully verifies an {@code MMD2} v1 image matching {@code mmdl2_codec.blood}:
     * header, exact length, CSR span indices, enum domains, and zero padding bytes.
     *
     * @throws IllegalArgumentException if any check fails
     */
    public static Header verify(byte[] data) {
        Header h = decodeHeader(data, 0);
        if (h.totalBytes() > MAX_TOTAL_BYTES) {
            throw new IllegalArgumentException("MMD2 total_bytes exceeds JVM array limit: " + h.totalBytes());
        }
        int total = (int) h.totalBytes();
        if (data.length < total) {
            throw new IllegalArgumentException("MMD2 truncated: len=" + data.length + ", declared=" + total);
        }
        if (data.length > total) {
            throw new IllegalArgumentException("MMD2 trailing bytes: len=" + data.length + ", declared=" + total);
        }
        validateBody(data, h);
        return h;
    }

    /** Verifies both structural validity and an external IEEE CRC-32 over the full image. */
    public static Header verify(byte[] data, int expectedCrc32) {
        Header h = verify(data);
        int computed = computeCrc32(data, 0, data.length);
        if (computed != expectedCrc32) {
            throw new IllegalArgumentException(
                "MMD2 CRC-32 mismatch: expected=0x" + Integer.toHexString(expectedCrc32)
                    + ", computed=0x" + Integer.toHexString(computed));
        }
        return h;
    }

    /** Copies {@code length} bytes from {@code region} at {@code offset} and verifies the image. */
    public static Header verify(OffHeapRegion region, long offset, long length) {
        if (region == null) {
            throw new IllegalArgumentException("OffHeapRegion is null");
        }
        if (offset < 0L || length < HEADER_BYTES || length > MAX_TOTAL_BYTES || offset > region.byteSize() - length) {
            throw new IllegalArgumentException(
                "MMD2 off-heap bounds invalid: offset=" + offset + ", length=" + length + ", size=" + region.byteSize());
        }
        byte[] copy = new byte[(int) length];
        region.getBytes(offset, copy, 0, copy.length);
        return verify(copy);
    }

    /** Clones, verifies, and wraps an {@code MMD2} v1 image for indexed reads. */
    public static Mmdl2Image decode(byte[] data) {
        if (data == null) {
            throw new IllegalArgumentException("MMD2 buffer is null");
        }
        byte[] copy = data.clone();
        Header h = verify(copy);
        return new Mmdl2Image(copy, h);
    }

    private static void validateBody(byte[] data, Header h) {
        int statesOff = (int) h.statesOffset();
        int variantsOff = (int) h.variantsOffset();
        int quadsOff = (int) h.quadsOffset();
        long sc = h.stateCount();
        long vc = h.variantCount();
        long qc = h.quadCount();

        for (long i = 0L; i < sc; i++) {
            int off = statesOff + (int) (i * STATE_ENTRY_BYTES);
            long firstVar = Integer.toUnsignedLong(Xxh64.le32(data, off));
            long varCnt = le16(data, off + 4);
            int pass = data[off + 6] & 0xFF;
            int flags = data[off + 7] & 0xFF;
            int reserved = le16(data, off + 10);
            if (firstVar > vc || varCnt > vc - firstVar) {
                throw new IllegalArgumentException(
                    "MMD2 state[" + i + "] variant span out of bounds: first=" + firstVar
                        + ", count=" + varCnt + ", total=" + vc);
            }
            if (pass > MAX_RENDER_PASS) {
                throw new IllegalArgumentException("MMD2 state[" + i + "] invalid render_pass: " + pass);
            }
            if ((flags & ~STATE_FLAGS_VALID_MASK) != 0) {
                throw new IllegalArgumentException(
                    "MMD2 state[" + i + "] reserved flags set: 0x" + Integer.toHexString(flags));
            }
            if (reserved != 0) {
                throw new IllegalArgumentException(
                    "MMD2 state[" + i + "] non-zero reserved field: 0x" + Integer.toHexString(reserved));
            }
        }

        for (long i = 0L; i < vc; i++) {
            int off = variantsOff + (int) (i * VARIANT_ENTRY_BYTES);
            long firstQuad = Integer.toUnsignedLong(Xxh64.le32(data, off + 2));
            long quadCnt = le16(data, off + 6);
            int cullMask = data[off + 8] & 0xFF;
            if (firstQuad > qc || quadCnt > qc - firstQuad) {
                throw new IllegalArgumentException(
                    "MMD2 variant[" + i + "] quad span out of bounds: first=" + firstQuad
                        + ", count=" + quadCnt + ", total=" + qc);
            }
            if ((cullMask & ~CULL_MASK_ALL) != 0) {
                throw new IllegalArgumentException(
                    "MMD2 variant[" + i + "] reserved cull_face_mask bits: 0x" + Integer.toHexString(cullMask));
            }
            if (data[off + 9] != 0) {
                throw new IllegalArgumentException("MMD2 variant[" + i + "] non-zero padding");
            }
        }

        for (long i = 0L; i < qc; i++) {
            int off = quadsOff + (int) (i * QUAD_ENTRY_BYTES);
            int mo = off + VERTS_PER_QUAD * VERTEX_BYTES;
            int cullFace = data[mo] & 0xFF;
            int tintChannel = data[mo + 1] & 0xFF;
            int shade = data[mo + 2] & 0xFF;
            int spriteFlags = data[mo + 3] & 0xFF;
            if (cullFace > FACE_NONE) {
                throw new IllegalArgumentException("MMD2 quad[" + i + "] invalid cull_face: " + cullFace);
            }
            if (tintChannel > MAX_TINT_CHANNEL) {
                throw new IllegalArgumentException("MMD2 quad[" + i + "] invalid tint_channel: " + tintChannel);
            }
            if (shade > 1) {
                throw new IllegalArgumentException("MMD2 quad[" + i + "] invalid shade: " + shade);
            }
            if ((spriteFlags & ~SPRITE_FLAGS_VALID_MASK) != 0) {
                throw new IllegalArgumentException(
                    "MMD2 quad[" + i + "] reserved sprite_flags: 0x" + Integer.toHexString(spriteFlags));
            }
        }
    }

    // -------------------------------------------------------------------------
    // Quantization, color conversion, and BakedQuad unpacker
    // -------------------------------------------------------------------------

    /**
     * Quantizes a finite block-local coordinate using {@code mmdl2_pos_encode}
     * ({@code POS_BIAS + round(value * POS_SCALE)}, clamped to {@code [0, 65535]}).
     * Covers {@code [-4.0, +11.99975]} blocks; vanilla {@code [-1.0, 2.0]} maps to
     * {@code [12288, 24576]} with every {@code 1/16} pixel exact.
     */
    public static int quantizePos(float value) {
        checkFinite("position", value);
        double scaled = (double) value * POS_SCALE_D + POS_BIAS_D;
        if (!(scaled > 0.0)) {
            return 0;
        }
        if (scaled >= U16_MAX_D) {
            return U16_MAX;
        }
        int q = (int) (scaled + 0.5);
        return q > U16_MAX ? U16_MAX : q;
    }

    /** Dequantizes a {@code u16} position using {@code mmdl2_pos_decode}. */
    public static float dequantizePos(int q) {
        return ((q & U16_MAX) - POS_BIAS) / POS_SCALE_F;
    }

    /** Quantizes a finite normalized UV coordinate in {@code [0.0, 1.0]} (clamped) to {@code 0..65535}. */
    public static int quantizeUv(float value) {
        checkFinite("uv", value);
        double clamped = value;
        if (clamped < 0.0) {
            clamped = 0.0;
        } else if (clamped > 1.0) {
            clamped = 1.0;
        }
        int q = (int) Math.round(clamped * U16_MAX_D);
        return q < 0 ? 0 : (q > U16_MAX ? U16_MAX : q);
    }

    /** Dequantizes a {@code u16} UV coordinate back to {@code [0.0, 1.0]}. */
    public static float dequantizeUv(int q) {
        return (float) ((q & U16_MAX) * INV_U16_D);
    }

    /** Quantizes a finite normal component in {@code [-1.0, 1.0]} matching {@code mmdl2_normal_encode}. */
    public static byte quantizeNormal(float value) {
        checkFinite("normal", value);
        float clamped = value < -1.0f ? -1.0f : (value > 1.0f ? 1.0f : value);
        float scaled = clamped * 127.0f;
        int rounded = scaled >= 0.0f ? (int) (scaled + 0.5f) : (int) (scaled - 0.5f);
        return clampNormalInt(rounded);
    }

    /** Dequantizes a signed normal byte in {@code [-127, 127]} to {@code [-1.0, 1.0]}. */
    public static float dequantizeNormal(byte q) {
        return q <= -127 ? -1.0f : q / 127.0f;
    }

    /** Packs three signed normal bytes into Minecraft's {@code DefaultVertexFormat.BLOCK} normal int. */
    public static int packNormal(byte nx, byte ny, byte nz) {
        return (clampNormalByte(nx) & 0xFF)
            | ((clampNormalByte(ny) & 0xFF) << 8)
            | ((clampNormalByte(nz) & 0xFF) << 16);
    }

    /** Quantizes and packs three float normal components into a packed 24-bit normal int. */
    public static int packNormal(float nx, float ny, float nz) {
        return packNormal(quantizeNormal(nx), quantizeNormal(ny), quantizeNormal(nz));
    }

    /** Converts an opaque {@code 0xRRGGBB} integer to little-endian ABGR8 ({@code 0xFFBBGGRR}). */
    public static int rgbToAbgr8(int rgb) {
        return 0xFF000000 | ((rgb & 0xFF) << 16) | (rgb & 0x0000FF00) | ((rgb >>> 16) & 0xFF);
    }

    /** Converts {@code 0xAARRGGBB} to {@code 0xAABBGGRR}. */
    public static int argbToAbgr8(int argb) {
        return (argb & 0xFF00FF00) | ((argb & 0x00FF0000) >>> 16) | ((argb & 0x000000FF) << 16);
    }

    /** Converts {@code 0xAABBGGRR} to {@code 0x00RRGGBB}. */
    public static int abgr8ToRgb(int abgr) {
        return ((abgr & 0xFF) << 16) | (abgr & 0x0000FF00) | ((abgr >>> 16) & 0xFF);
    }

    /**
     * Unpacks Minecraft's {@code int[32]} ({@code DefaultVertexFormat.BLOCK}, 4 vertices x 8 ints)
     * into 4 quantized {@link QuadVertex} records.
     *
     * <p>Rejects {@code NaN} and infinite floats, clamps positions to {@code [-1.0, 2.0]} and UVs
     * to {@code [0.0, 1.0]}, and computes the unit face normal from {@code (v1 - v0) x (v2 - v0)}
     * (falling back to {@code (v2 - v0) x (v3 - v0)} when the first triangle is degenerate) for
     * any vertex whose packed normal is zero.
     */
    public static QuadVertex[] unpackBakedQuad32(int[] vertices) {
        if (vertices == null || vertices.length != BAKED_QUAD_INTS) {
            throw new IllegalArgumentException(
                "BakedQuad vertices must have length 32, got " + (vertices == null ? "null" : vertices.length));
        }
        return unpackBakedQuad32(vertices, 0);
    }

    /** Unpacks 32 ints starting at {@code vertices[offset]} into 4 {@link QuadVertex} records. */
    public static QuadVertex[] unpackBakedQuad32(int[] vertices, int offset) {
        if (vertices == null || offset < 0 || vertices.length - offset < BAKED_QUAD_INTS) {
            throw new IllegalArgumentException(
                "BakedQuad slice out of range: offset=" + offset
                    + ", len=" + (vertices == null ? -1 : vertices.length));
        }
        float[] px = new float[VERTS_PER_QUAD];
        float[] py = new float[VERTS_PER_QUAD];
        float[] pz = new float[VERTS_PER_QUAD];
        float[] pu = new float[VERTS_PER_QUAD];
        float[] pv = new float[VERTS_PER_QUAD];
        int[] packedNormals = new int[VERTS_PER_QUAD];
        boolean needFaceNormal = false;

        for (int i = 0; i < VERTS_PER_QUAD; i++) {
            int b = offset + i * BAKED_VERTEX_STRIDE_INTS;
            float x = Float.intBitsToFloat(vertices[b]);
            float y = Float.intBitsToFloat(vertices[b + 1]);
            float z = Float.intBitsToFloat(vertices[b + 2]);
            // vertices[b + 3] is vertex color (ABGR8), vertices[b + 6] is lightmap uv2.
            float u = Float.intBitsToFloat(vertices[b + 4]);
            float v = Float.intBitsToFloat(vertices[b + 5]);
            checkFinite("v" + i + ".x", x);
            checkFinite("v" + i + ".y", y);
            checkFinite("v" + i + ".z", z);
            checkFinite("v" + i + ".u", u);
            checkFinite("v" + i + ".v", v);
            px[i] = x;
            py[i] = y;
            pz[i] = z;
            pu[i] = u;
            pv[i] = v;
            int pn = vertices[b + 7];
            packedNormals[i] = pn;
            if ((pn & 0x00FFFFFF) == 0) {
                needFaceNormal = true;
            }
        }

        byte fnx = 0;
        byte fny = 0;
        byte fnz = 0;
        if (needFaceNormal) {
            byte[] fn = computeFaceNormal(px, py, pz);
            fnx = fn[0];
            fny = fn[1];
            fnz = fn[2];
        }

        QuadVertex[] out = new QuadVertex[VERTS_PER_QUAD];
        for (int i = 0; i < VERTS_PER_QUAD; i++) {
            int pn = packedNormals[i];
            byte nx;
            byte ny;
            byte nz;
            if ((pn & 0x00FFFFFF) == 0) {
                nx = fnx;
                ny = fny;
                nz = fnz;
            } else {
                nx = clampNormalByte((byte) (pn & 0xFF));
                ny = clampNormalByte((byte) ((pn >>> 8) & 0xFF));
                nz = clampNormalByte((byte) ((pn >>> 16) & 0xFF));
            }
            out[i] = QuadVertex.ofQuantized(
                quantizePos(clampVanillaPos(px[i])),
                quantizePos(clampVanillaPos(py[i])),
                quantizePos(clampVanillaPos(pz[i])),
                quantizeUv(pu[i]),
                quantizeUv(pv[i]),
                nx,
                ny,
                nz
            );
        }
        return out;
    }

    /** Convenience overload returning a validated {@link QuadEntry} directly. */
    public static QuadEntry unpackBakedQuad32(
        int[] vertices,
        int cullFace,
        int tintChannel,
        boolean shade,
        int spriteFlags
    ) {
        return QuadEntry.of(unpackBakedQuad32(vertices), cullFace, tintChannel, shade, spriteFlags);
    }

    private static byte[] computeFaceNormal(float[] px, float[] py, float[] pz) {
        double e1x = (double) px[1] - px[0];
        double e1y = (double) py[1] - py[0];
        double e1z = (double) pz[1] - pz[0];
        double e2x = (double) px[2] - px[0];
        double e2y = (double) py[2] - py[0];
        double e2z = (double) pz[2] - pz[0];
        double cx = e1y * e2z - e1z * e2y;
        double cy = e1z * e2x - e1x * e2z;
        double cz = e1x * e2y - e1y * e2x;
        double len = Math.sqrt(cx * cx + cy * cy + cz * cz);
        if (len == 0.0 || !Double.isFinite(len)) {
            double f1x = (double) px[2] - px[0];
            double f1y = (double) py[2] - py[0];
            double f1z = (double) pz[2] - pz[0];
            double f2x = (double) px[3] - px[0];
            double f2y = (double) py[3] - py[0];
            double f2z = (double) pz[3] - pz[0];
            cx = f1y * f2z - f1z * f2y;
            cy = f1z * f2x - f1x * f2z;
            cz = f1x * f2y - f1y * f2x;
            len = Math.sqrt(cx * cx + cy * cy + cz * cz);
            if (len == 0.0 || !Double.isFinite(len)) {
                return new byte[] {0, 0, 0};
            }
        }
        double inv = 127.0 / len;
        return new byte[] {
            clampNormalInt((int) Math.round(cx * inv)),
            clampNormalInt((int) Math.round(cy * inv)),
            clampNormalInt((int) Math.round(cz * inv))
        };
    }

    /**
     * Builds a canonical right-handed CCW unit-cube face quad for {@code face} in {@code 0..5}.
     * Winding satisfies {@code (v1 - v0) x (v2 - v0) == outwardNormal}.
     */
    public static QuadEntry buildCubeFaceQuad(
        int face,
        float u0,
        float v0,
        float u1,
        float v1,
        int tintChannel,
        boolean shade,
        int spriteFlags
    ) {
        if (face < 0 || face >= FACE_COUNT) {
            throw new IllegalArgumentException("Invalid face index: " + face);
        }
        byte[] n = CUBE_FACE_NORMALS[face];
        float[][] corners = CUBE_FACE_POS[face];
        int[][] uvSel = CUBE_FACE_UV_SEL[face];
        QuadVertex[] verts = new QuadVertex[VERTS_PER_QUAD];
        for (int i = 0; i < VERTS_PER_QUAD; i++) {
            float u = uvSel[i][0] == 0 ? u0 : u1;
            float v = uvSel[i][1] == 0 ? v0 : v1;
            verts[i] = QuadVertex.ofQuantized(
                quantizePos(corners[i][0]),
                quantizePos(corners[i][1]),
                quantizePos(corners[i][2]),
                quantizeUv(u),
                quantizeUv(v),
                n[0],
                n[1],
                n[2]
            );
        }
        return QuadEntry.of(verts, face, tintChannel, shade, spriteFlags);
    }

    private static List<QuadEntry> buildFluidCubeQuads(
        float[] uv,
        float yTop,
        int tintChannel,
        boolean shade,
        int spriteFlags
    ) {
        List<QuadEntry> out = new ArrayList<QuadEntry>(FACE_COUNT);
        float u0 = uv[0];
        float v0 = uv[1];
        float u1 = uv[2];
        float v1 = uv[3];
        for (int face = 0; face < FACE_COUNT; face++) {
            byte[] n = CUBE_FACE_NORMALS[face];
            float[][] corners = CUBE_FACE_POS[face];
            int[][] uvSel = CUBE_FACE_UV_SEL[face];
            QuadVertex[] verts = new QuadVertex[VERTS_PER_QUAD];
            for (int i = 0; i < VERTS_PER_QUAD; i++) {
                float py = corners[i][1] > 0.5f ? yTop : 0.0f;
                float u = uvSel[i][0] == 0 ? u0 : u1;
                float v = uvSel[i][1] == 0 ? v0 : v1;
                verts[i] = QuadVertex.ofQuantized(
                    quantizePos(corners[i][0]),
                    quantizePos(py),
                    quantizePos(corners[i][2]),
                    quantizeUv(u),
                    quantizeUv(v),
                    n[0],
                    n[1],
                    n[2]
                );
            }
            out.add(QuadEntry.of(verts, face, tintChannel, shade, spriteFlags));
        }
        return out;
    }

    /**
     * Computes the 6-bit mask of cardinal faces carrying cullable quads
     * ({@code 1 << q.cullFace()} for {@code q.cullFace() < 6}), matching
     * {@code mmdl2_variant_cull_mask} in {@code mmdl2_codec.blood}.
     */
    public static int computeCullFaceMask(List<QuadEntry> quads) {
        if (quads == null || quads.isEmpty()) {
            return 0;
        }
        int mask = 0;
        for (int i = 0; i < quads.size(); i++) {
            QuadEntry q = quads.get(i);
            if (q != null) {
                int face = q.cullFace();
                if (face < FACE_COUNT) {
                    mask |= (1 << face);
                    if (mask == CULL_MASK_ALL) {
                        break;
                    }
                }
            }
        }
        return mask;
    }

    /**
     * Computes the 6-bit mask of cardinal faces completely covered by a non-cutout quad
     * lying on that face's unit-cube boundary plane (used to classify {@link #STATE_FLAG_OPAQUE_FULL}).
     */
    public static int computeOccludingFaceMask(List<QuadEntry> quads) {
        if (quads == null || quads.isEmpty()) {
            return 0;
        }
        int mask = 0;
        for (int i = 0; i < quads.size(); i++) {
            QuadEntry q = quads.get(i);
            if (q == null) {
                continue;
            }
            int face = q.cullFace();
            if (face >= FACE_COUNT || (mask & (1 << face)) != 0) {
                continue;
            }
            if ((q.spriteFlags() & SPRITE_FLAG_CUTOUT) != 0) {
                continue;
            }
            if (coversUnitFace(q, face)) {
                mask |= (1 << face);
                if (mask == CULL_MASK_ALL) {
                    break;
                }
            }
        }
        return mask;
    }

    private static boolean coversUnitFace(QuadEntry q, int face) {
        int axis = face / 2; // 0 = Y, 1 = Z, 2 = X
        int target = (face & 1) == 0 ? QUANT_ZERO : QUANT_ONE;
        long[] ux = new long[VERTS_PER_QUAD];
        long[] uy = new long[VERTS_PER_QUAD];
        for (int i = 0; i < VERTS_PER_QUAD; i++) {
            QuadVertex v = q.vertex(i);
            int coord;
            int p0;
            int p1;
            if (axis == 0) {
                coord = v.y();
                p0 = v.x() - POS_BIAS;
                p1 = v.z() - POS_BIAS;
            } else if (axis == 1) {
                coord = v.z();
                p0 = v.x() - POS_BIAS;
                p1 = v.y() - POS_BIAS;
            } else {
                coord = v.x();
                p0 = v.y() - POS_BIAS;
                p1 = v.z() - POS_BIAS;
            }
            if (Math.abs(coord - target) > 1) {
                return false;
            }
            ux[i] = p0;
            uy[i] = p1;
        }
        // Require a non-degenerate, non-reversing weakly convex projected quad in exact fixed-point
        // coordinates (|coord| <= 49151, so every cross product fits well within 64-bit long).
        boolean hasPos = false;
        boolean hasNeg = false;
        for (int i = 0; i < VERTS_PER_QUAD; i++) {
            int j = (i + 1) & 3;
            int k = (i + 2) & 3;
            long e1x = ux[j] - ux[i];
            long e1y = uy[j] - uy[i];
            long e2x = ux[k] - ux[j];
            long e2y = uy[k] - uy[j];
            long turn = e1x * e2y - e1y * e2x;
            if (turn > 0L) {
                hasPos = true;
            } else if (turn < 0L) {
                hasNeg = true;
            } else if (e1x * e2x + e1y * e2y < 0L) {
                return false;
            }
        }
        if (hasPos == hasNeg) {
            return false;
        }
        // A convex polygon covers [0, POS_SCALE]^2 if and only if it contains all four corners.
        long sign = hasPos ? 1L : -1L;
        long unit = POS_SCALE;
        for (int i = 0; i < VERTS_PER_QUAD; i++) {
            int j = (i + 1) & 3;
            long ex = ux[j] - ux[i];
            long ey = uy[j] - uy[i];
            long vx = ux[i];
            long vy = uy[i];
            if ((ex * (-vy) - ey * (-vx)) * sign < 0L
                || (ex * (-vy) - ey * (unit - vx)) * sign < 0L
                || (ex * (unit - vy) - ey * (unit - vx)) * sign < 0L
                || (ex * (unit - vy) - ey * (-vx)) * sign < 0L) {
                return false;
            }
        }
        return true;
    }

    /**
     * Classifies a Minecraft {@code RenderType} or pipeline name into {@code PASS_SOLID..PASS_TRANSLUCENT},
     * returning {@code -1} when unrecognized.
     */
    public static int classifyRenderPassOrUnknown(String name) {
        if (name == null || name.isEmpty()) {
            return -1;
        }
        String lower = name.toLowerCase(Locale.ROOT);
        if (lower.contains("cutout_mipped") || lower.contains("cutoutmipped") || lower.contains("cutout_mip")) {
            return PASS_CUTOUT_MIPPED;
        }
        if (lower.contains("cutout") || lower.contains("tripwire")) {
            return PASS_CUTOUT;
        }
        if (lower.contains("translucent")) {
            return PASS_TRANSLUCENT;
        }
        if (lower.contains("solid")) {
            return PASS_SOLID;
        }
        return -1;
    }

    /** Classifies a render-type name, defaulting to {@link #PASS_SOLID}. */
    public static int classifyRenderPass(String name) {
        int pass = classifyRenderPassOrUnknown(name);
        return pass < 0 ? PASS_SOLID : pass;
    }

    // -------------------------------------------------------------------------
    // Deterministic vanilla Mth.getSeed and BlockBehaviour offset parity helpers
    // -------------------------------------------------------------------------

    /**
     * Exact vanilla {@code net.minecraft.util.Mth.getSeed(int, int, int)}.
     *
     * <p>Preserves Minecraft's 32-bit signed overflow on {@code x * 3129871} followed by
     * sign extension to {@code long}, 64-bit multiplication on {@code z}, and arithmetic
     * right shift by 16.
     */
    public static long mthGetSeed(int x, int y, int z) {
        long l = (long) (x * 3129871) ^ (long) z * 116129781L ^ (long) y;
        l = l * l * 42317861L + l * 11L;
        return l >> 16;
    }

    /** Computes the vanilla {@code BlockBehaviour} positional jitter offset with default bounds. */
    public static BlockOffset computeBlockOffset(int x, int y, int z, int stateFlags) {
        return computeBlockOffset(x, y, z, stateFlags, DEFAULT_MAX_HORIZONTAL_OFFSET, DEFAULT_MAX_VERTICAL_OFFSET);
    }

    /** Computes the vanilla {@code BlockBehaviour} positional jitter offset with explicit bounds. */
    public static BlockOffset computeBlockOffset(
        int x,
        int y,
        int z,
        int stateFlags,
        float maxHorizontalOffset,
        float maxVerticalOffset
    ) {
        checkFinite("maxHorizontalOffset", maxHorizontalOffset);
        checkFinite("maxVerticalOffset", maxVerticalOffset);
        boolean xyz = (stateFlags & STATE_FLAG_OFFSET_XYZ) != 0;
        boolean xz = (stateFlags & STATE_FLAG_OFFSET_XZ) != 0;
        if (!xyz && !xz) {
            return BlockOffset.ZERO;
        }
        // Match mmdl2_block_offset_xz/xyz: clamp negative bounds to 0 and round final components to float32.
        double mh = maxHorizontalOffset > 0.0f ? (double) maxHorizontalOffset : 0.0;
        double mv = maxVerticalOffset > 0.0f ? (double) maxVerticalOffset : 0.0;
        long seed = mthGetSeed(x, 0, z);
        double fx = (double) ((float) (seed & 15L) / 15.0f);
        double fz = (double) ((float) ((seed >>> 8) & 15L) / 15.0f);
        double dx = mh > 0.0 ? (float) clampDouble((fx - 0.5) * 0.5, -mh, mh) : 0.0;
        double dz = mh > 0.0 ? (float) clampDouble((fz - 0.5) * 0.5, -mh, mh) : 0.0;
        double dy = (xyz && mv > 0.0) ? (double) (float) (((double) ((float) ((seed >>> 4) & 15L) / 15.0f) - 1.0) * mv) : 0.0;
        return new BlockOffset(dx, dy, dz);
    }

    /**
     * Exact match for {@code mmdl2_seed_next_int} in {@code mmdl2_codec.blood}
     * (vanilla {@code SingleThreadedRandomSource.setSeed(seed)} followed by {@code nextInt(bound)}).
     */
    public static long seedNextInt(long seed, long bound) {
        if (bound <= 1L) {
            return 0L;
        }
        long state = (seed ^ LCG_MULT) & LCG_MASK;
        if (bound <= Integer.MAX_VALUE) {
            if ((bound & (bound - 1L)) == 0L) {
                long next = (state * LCG_MULT + LCG_ADD) & LCG_MASK;
                long bits = next >>> 17;
                return (bound * bits) >>> 31;
            }
            long s = state;
            long bm1 = bound - 1L;
            while (true) {
                s = (s * LCG_MULT + LCG_ADD) & LCG_MASK;
                long bits = s >>> 17;
                long val = bits % bound;
                if (bits - val + bm1 <= Integer.MAX_VALUE) {
                    return val;
                }
            }
        }
        long s1 = (state * LCG_MULT + LCG_ADD) & LCG_MASK;
        long hi = s1 >>> 17;
        long s2 = (s1 * LCG_MULT + LCG_ADD) & LCG_MASK;
        long lo = s2 >>> 17;
        return ((hi << 31) | lo) % bound;
    }

    /**
     * Exact match for {@code mmdl2_select_variant_index} relative to {@code weights[0..len)}.
     * Returns {@code -1} when {@code weights} is empty.
     */
    public static int selectVariantIndex(int[] weights, int stateFlags, int x, int y, int z) {
        if (weights == null || weights.length == 0) {
            return -1;
        }
        if (weights.length == 1 || (stateFlags & STATE_FLAG_RANDOM_VARIANT) == 0) {
            return 0;
        }
        long total = 0L;
        for (int i = 0; i < weights.length; i++) {
            total += weights[i] & U16_MAX;
        }
        if (total == 0L) {
            return 0;
        }
        long roll = seedNextInt(mthGetSeed(x, y, z), total);
        long acc = 0L;
        for (int i = 0; i < weights.length; i++) {
            long w = weights[i] & U16_MAX;
            if (w > 0L) {
                acc += w;
                if (roll < acc) {
                    return i;
                }
            }
        }
        return 0;
    }

    /** Verifies a native block offset against vanilla {@code BlockBehaviour} parity within {@code epsilon}. */
    public static boolean verifyBlockOffsetParity(
        int x,
        int y,
        int z,
        int stateFlags,
        double actualX,
        double actualY,
        double actualZ,
        double epsilon
    ) {
        return verifyBlockOffsetParity(
            x, y, z, stateFlags,
            DEFAULT_MAX_HORIZONTAL_OFFSET, DEFAULT_MAX_VERTICAL_OFFSET,
            actualX, actualY, actualZ, epsilon
        );
    }

    /** Verifies a native block offset against vanilla parity with custom horizontal/vertical clamps. */
    public static boolean verifyBlockOffsetParity(
        int x,
        int y,
        int z,
        int stateFlags,
        float maxHorizontalOffset,
        float maxVerticalOffset,
        double actualX,
        double actualY,
        double actualZ,
        double epsilon
    ) {
        if (!Double.isFinite(epsilon) || epsilon < 0.0) {
            throw new IllegalArgumentException("Invalid epsilon: " + epsilon);
        }
        if (!Double.isFinite(actualX) || !Double.isFinite(actualY) || !Double.isFinite(actualZ)) {
            return false;
        }
        BlockOffset expected = computeBlockOffset(x, y, z, stateFlags, maxHorizontalOffset, maxVerticalOffset);
        return Math.abs(expected.x() - actualX) <= epsilon
            && Math.abs(expected.y() - actualY) <= epsilon
            && Math.abs(expected.z() - actualZ) <= epsilon;
    }

    /** Verifies a {@link BlockOffset} against vanilla parity within {@code epsilon}. */
    public static boolean verifyBlockOffsetParity(
        int x,
        int y,
        int z,
        int stateFlags,
        BlockOffset actual,
        double epsilon
    ) {
        if (actual == null) {
            return false;
        }
        return verifyBlockOffsetParity(x, y, z, stateFlags, actual.x(), actual.y(), actual.z(), epsilon);
    }

    // -------------------------------------------------------------------------
    // Mmdl2Builder (with exact structural variant-span and quad-run dedup)
    // -------------------------------------------------------------------------

    /**
     * Incremental little-endian {@code MMD2} v1 encoder supporting structural
     * deduplication of identical {@code VariantEntry} spans and {@code QuadEntry} runs.
     */
    public static final class Mmdl2Builder {
        private final ByteSlab states = new ByteSlab(1024);
        private final ByteSlab variants = new ByteSlab(1024);
        private final ByteSlab quads = new ByteSlab(4096);
        private final ByteSlab biomes = new ByteSlab(512);
        private final SpanIndex quadIndex = new SpanIndex(256);
        private final SpanIndex variantIndex = new SpanIndex(256);
        private byte[] quadScratch = new byte[QUAD_ENTRY_BYTES * 8];
        private byte[] variantScratch = new byte[VARIANT_ENTRY_BYTES * 8];

        private boolean deduplicate = true;
        private int packFlags = PACK_FLAGS_NONE;
        private int stateCount;
        private int variantCount;
        private int quadCount;
        private int biomeCount;
        private long inputVariantCount;
        private long inputQuadCount;
        private long dedupedVariantSpans;
        private long dedupedQuadRuns;
        private long savedBytes;

        /** Creates an empty builder with deduplication enabled. */
        public Mmdl2Builder() {}

        /** Enables or disables structural deduplication for subsequent {@code addState} calls. */
        public Mmdl2Builder setDeduplicate(boolean deduplicate) {
            this.deduplicate = deduplicate;
            return this;
        }

        /** Returns {@code true} when structural deduplication is enabled. */
        public boolean isDeduplicate() {
            return deduplicate;
        }

        /** Sets pack-level header flags (for example {@link #PACK_FLAG_NETHER_SHADE}). */
        public Mmdl2Builder setPackFlags(int packFlags) {
            this.packFlags = packFlags;
            return this;
        }

        /** Returns the configured pack-level header flags. */
        public int packFlags() {
            return packFlags;
        }

        /** Appends an empty block state (0 variants) and returns its assigned state index. */
        public int addEmptyState() {
            return addState(StateSpec.empty());
        }

        /** Appends a block state and returns its assigned state index. */
        public int addState(StateSpec spec) {
            Objects.requireNonNull(spec, "spec");
            return addState(
                spec.renderPass(), spec.flags(), spec.fastCubeId(), spec.constantTintAbgr8(), spec.variants());
        }

        /** Appends a block state with default opaque-white constant tint. */
        public int addState(int renderPass, int flags, int fastCubeId, List<VariantSpec> variantList) {
            return addState(renderPass, flags, fastCubeId, DEFAULT_CONSTANT_TINT_ABGR8, variantList);
        }

        /** Appends a block state with explicit fields and returns its assigned state index. */
        public int addState(
            int renderPass,
            int flags,
            int fastCubeId,
            int constantTintAbgr8,
            List<VariantSpec> variantList
        ) {
            if (renderPass < 0 || renderPass > MAX_RENDER_PASS) {
                throw new IllegalArgumentException("Invalid renderPass: " + renderPass);
            }
            if ((flags & ~STATE_FLAGS_VALID_MASK) != 0) {
                throw new IllegalArgumentException("Invalid state flags: 0x" + Integer.toHexString(flags));
            }
            checkU16("fastCubeId", fastCubeId);
            Objects.requireNonNull(variantList, "variants");
            int m = variantList.size();
            if (m > U16_MAX) {
                throw new IllegalArgumentException("State variant count exceeds u16: " + m);
            }
            inputVariantCount += m;

            int firstVariant;
            if (m == 0) {
                firstVariant = 0;
            } else {
                int vBytesLen = m * VARIANT_ENTRY_BYTES;
                if (variantScratch.length < vBytesLen) {
                    variantScratch = new byte[nextPow2(vBytesLen)];
                }
                for (int i = 0; i < m; i++) {
                    VariantSpec vs = Objects.requireNonNull(variantList.get(i), "variant[" + i + "]");
                    List<QuadEntry> qList = vs.quads();
                    int n = qList.size();
                    inputQuadCount += n;
                    int firstQuad = internQuads(qList);
                    int vo = i * VARIANT_ENTRY_BYTES;
                    putLe16(variantScratch, vo, vs.weight());
                    Xxh64.putLe32(variantScratch, vo + 2, firstQuad);
                    putLe16(variantScratch, vo + 6, n);
                    variantScratch[vo + 8] = (byte) vs.cullFaceMask();
                    variantScratch[vo + 9] = 0;
                }
                firstVariant = internVariantSpan(m, vBytesLen);
            }

            checkCapacityForGrowth(STATE_ENTRY_BYTES);
            int off = states.reserve(STATE_ENTRY_BYTES);
            byte[] dst = states.buf;
            Xxh64.putLe32(dst, off, firstVariant);
            putLe16(dst, off + 4, m);
            dst[off + 6] = (byte) renderPass;
            dst[off + 7] = (byte) flags;
            putLe16(dst, off + 8, fastCubeId);
            putLe16(dst, off + 10, 0);
            Xxh64.putLe32(dst, off + 12, constantTintAbgr8);
            return stateCount++;
        }

        private int internQuads(List<QuadEntry> qList) {
            int n = qList.size();
            if (n == 0) {
                return 0;
            }
            int byteLen = n * QUAD_ENTRY_BYTES;
            if (quadScratch.length < byteLen) {
                quadScratch = new byte[nextPow2(byteLen)];
            }
            for (int i = 0; i < n; i++) {
                encodeQuad(qList.get(i), quadScratch, i * QUAD_ENTRY_BYTES);
            }
            long hash = deduplicate ? Xxh64.hash(quadScratch, 0, byteLen, 0L) : 0L;
            if (deduplicate) {
                int existing = quadIndex.find(hash, n, quads.buf, QUAD_ENTRY_BYTES, quadScratch, byteLen);
                if (existing >= 0) {
                    dedupedQuadRuns++;
                    savedBytes += byteLen;
                    return existing;
                }
            }
            checkCapacityForGrowth(byteLen);
            int first = quadCount;
            int off = quads.reserve(byteLen);
            System.arraycopy(quadScratch, 0, quads.buf, off, byteLen);
            quadCount += n;
            if (deduplicate) {
                quadIndex.insert(hash, first, n);
                if (n > 1) {
                    for (int i = 0; i < n; i++) {
                        int qOff = i * QUAD_ENTRY_BYTES;
                        long singleHash = Xxh64.hash(quadScratch, qOff, QUAD_ENTRY_BYTES, 0L);
                        quadIndex.insertIfAbsentSingle(singleHash, first + i, quads.buf, QUAD_ENTRY_BYTES);
                    }
                }
            }
            return first;
        }

        private int internVariantSpan(int m, int byteLen) {
            long hash = deduplicate ? Xxh64.hash(variantScratch, 0, byteLen, 0L) : 0L;
            if (deduplicate) {
                int existing = variantIndex.find(hash, m, variants.buf, VARIANT_ENTRY_BYTES, variantScratch, byteLen);
                if (existing >= 0) {
                    dedupedVariantSpans++;
                    savedBytes += byteLen;
                    return existing;
                }
            }
            checkCapacityForGrowth(byteLen);
            int first = variantCount;
            int off = variants.reserve(byteLen);
            System.arraycopy(variantScratch, 0, variants.buf, off, byteLen);
            variantCount += m;
            if (deduplicate) {
                variantIndex.insert(hash, first, m);
                if (m > 1) {
                    for (int i = 0; i < m; i++) {
                        int vOff = i * VARIANT_ENTRY_BYTES;
                        long singleHash = Xxh64.hash(variantScratch, vOff, VARIANT_ENTRY_BYTES, 0L);
                        variantIndex.insertIfAbsentSingle(singleHash, first + i, variants.buf, VARIANT_ENTRY_BYTES);
                    }
                }
            }
            return first;
        }

        /** Appends a biome color entry and returns its assigned biome index. */
        public int addBiome(BiomeColorEntry entry) {
            Objects.requireNonNull(entry, "entry");
            return addBiome(entry.grassAbgr8(), entry.foliageAbgr8(), entry.waterAbgr8());
        }

        /** Appends a biome color entry with pre-packed ABGR8 colors. */
        public int addBiome(int grassAbgr8, int foliageAbgr8, int waterAbgr8) {
            checkCapacityForGrowth(BIOME_ENTRY_BYTES);
            int off = biomes.reserve(BIOME_ENTRY_BYTES);
            byte[] dst = biomes.buf;
            Xxh64.putLe32(dst, off, grassAbgr8);
            Xxh64.putLe32(dst, off + 4, foliageAbgr8);
            Xxh64.putLe32(dst, off + 8, waterAbgr8);
            return biomeCount++;
        }

        /** Appends a biome color entry from Minecraft {@code 0xRRGGBB} colors. */
        public int addBiomeRgb(int grassRgb, int foliageRgb, int waterRgb) {
            return addBiome(rgbToAbgr8(grassRgb), rgbToAbgr8(foliageRgb), rgbToAbgr8(waterRgb));
        }

        public int stateCount() { return stateCount; }
        public int variantCount() { return variantCount; }
        public int quadCount() { return quadCount; }
        public int biomeCount() { return biomeCount; }

        /** Returns the exact encoded image byte length for the currently added entries. */
        public int byteSize() {
            long total = (long) HEADER_BYTES + states.len + variants.len + quads.len + biomes.len;
            if (total > MAX_TOTAL_BYTES) {
                throw new IllegalStateException("MMD2 image exceeds maximum byte size: " + total);
            }
            return (int) total;
        }

        /** Returns a snapshot of current counts and deduplication statistics. */
        public ExportStats stats() {
            return new ExportStats(
                stateCount,
                variantCount,
                quadCount,
                biomeCount,
                byteSize(),
                inputVariantCount,
                inputQuadCount,
                dedupedVariantSpans,
                dedupedQuadRuns,
                savedBytes
            );
        }

        /** Builds and returns the complete {@code MMD2} v1 binary image. */
        public byte[] build() {
            int total = byteSize();
            byte[] out = new byte[total];
            Xxh64.putLe32(out, 0, MAGIC);
            Xxh64.putLe32(out, 4, VERSION);
            Xxh64.putLe32(out, 8, packFlags);
            Xxh64.putLe32(out, 12, stateCount);
            Xxh64.putLe32(out, 16, variantCount);
            Xxh64.putLe32(out, 20, quadCount);
            Xxh64.putLe32(out, 24, biomeCount);
            Xxh64.putLe32(out, 28, total);

            int cursor = HEADER_BYTES;
            if (states.len > 0) {
                System.arraycopy(states.buf, 0, out, cursor, states.len);
                cursor += states.len;
            }
            if (variants.len > 0) {
                System.arraycopy(variants.buf, 0, out, cursor, variants.len);
                cursor += variants.len;
            }
            if (quads.len > 0) {
                System.arraycopy(quads.buf, 0, out, cursor, quads.len);
                cursor += quads.len;
            }
            if (biomes.len > 0) {
                System.arraycopy(biomes.buf, 0, out, cursor, biomes.len);
            }
            return out;
        }

        /** Builds and writes the image into {@code region} starting at offset {@code 0}. */
        public int buildInto(OffHeapRegion region) {
            return buildInto(region, 0L);
        }

        /** Builds and writes the image into {@code region} starting at {@code offset}. */
        public int buildInto(OffHeapRegion region, long offset) {
            Objects.requireNonNull(region, "region");
            int total = byteSize();
            if (offset < 0L || offset > region.byteSize() - total) {
                throw new IllegalArgumentException(
                    "OffHeapRegion too small: offset=" + offset + ", need=" + total + ", cap=" + region.byteSize());
            }
            byte[] encoded = build();
            region.putBytes(offset, encoded, 0, encoded.length);
            return encoded.length;
        }

        /** Builds the image into a freshly allocated {@link HostAbi#ALIGNMENT}-aligned off-heap region. */
        public OffHeapRegion buildOffHeap(NativeBackend backend) {
            return buildOffHeap(backend, HostAbi.ALIGNMENT);
        }

        /** Builds the image into a freshly allocated off-heap region with the given alignment. */
        public OffHeapRegion buildOffHeap(NativeBackend backend, long align) {
            Objects.requireNonNull(backend, "backend");
            byte[] encoded = build();
            OffHeapRegion region = backend.allocAligned(encoded.length, align);
            region.putBytes(0L, encoded, 0, encoded.length);
            return region;
        }

        private void checkCapacityForGrowth(int delta) {
            long next = (long) HEADER_BYTES + states.len + variants.len + quads.len + biomes.len + delta;
            if (next > MAX_TOTAL_BYTES) {
                throw new IllegalStateException("MMD2 image exceeds maximum byte size: " + next);
            }
        }
    }

    private static void encodeQuad(QuadEntry q, byte[] dst, int off) {
        for (int v = 0; v < VERTS_PER_QUAD; v++) {
            QuadVertex qv = q.vertex(v);
            int vo = off + v * VERTEX_BYTES;
            putLe16(dst, vo, qv.x());
            putLe16(dst, vo + 2, qv.y());
            putLe16(dst, vo + 4, qv.z());
            putLe16(dst, vo + 6, qv.u());
            putLe16(dst, vo + 8, qv.v());
            dst[vo + 10] = qv.nx();
            dst[vo + 11] = qv.ny();
            dst[vo + 12] = qv.nz();
        }
        int mo = off + VERTS_PER_QUAD * VERTEX_BYTES;
        dst[mo] = (byte) q.cullFace();
        dst[mo + 1] = (byte) q.tintChannel();
        dst[mo + 2] = (byte) q.shadeByte();
        dst[mo + 3] = (byte) q.spriteFlags();
    }

    private static final class ByteSlab {
        byte[] buf;
        int len;

        ByteSlab(int initialCap) {
            this.buf = new byte[Math.max(64, initialCap)];
        }

        int reserve(int bytes) {
            int pos = len;
            long need = (long) pos + bytes;
            if (need > MAX_TOTAL_BYTES) {
                throw new IllegalStateException("Buffer growth overflow: " + need);
            }
            if ((int) need > buf.length) {
                int cap = buf.length;
                while (cap < (int) need) {
                    cap = cap >= (MAX_TOTAL_BYTES >>> 1) ? MAX_TOTAL_BYTES : (cap << 1);
                }
                buf = Arrays.copyOf(buf, cap);
            }
            len = (int) need;
            return pos;
        }
    }

    // Open-addressing hash table mapping XXH64(span) -> (firstIndex, count) with exact byte equality check.
    private static final class SpanIndex {
        private long[] hashes;
        private int[] firsts;
        private int[] counts;
        private boolean[] occupied;
        private int size;
        private int threshold;

        SpanIndex(int initialCap) {
            int cap = nextPow2(Math.max(16, initialCap));
            this.hashes = new long[cap];
            this.firsts = new int[cap];
            this.counts = new int[cap];
            this.occupied = new boolean[cap];
            this.threshold = (int) (cap * 0.65);
        }

        int find(long hash, int count, byte[] backing, int stride, byte[] needle, int needleLen) {
            int mask = occupied.length - 1;
            int slot = mixSlot(hash, mask);
            while (occupied[slot]) {
                if (hashes[slot] == hash && counts[slot] == count) {
                    int base = firsts[slot] * stride;
                    if (bytesEqual(backing, base, needle, 0, needleLen)) {
                        return firsts[slot];
                    }
                }
                slot = (slot + 1) & mask;
            }
            return -1;
        }

        void insert(long hash, int first, int count) {
            if (size >= threshold) {
                rehash();
            }
            int mask = occupied.length - 1;
            int slot = mixSlot(hash, mask);
            while (occupied[slot]) {
                slot = (slot + 1) & mask;
            }
            occupied[slot] = true;
            hashes[slot] = hash;
            firsts[slot] = first;
            counts[slot] = count;
            size++;
        }

        void insertIfAbsentSingle(long hash, int first, byte[] backing, int stride) {
            int mask = occupied.length - 1;
            int slot = mixSlot(hash, mask);
            int targetOff = first * stride;
            while (occupied[slot]) {
                if (hashes[slot] == hash && counts[slot] == 1) {
                    if (bytesEqual(backing, firsts[slot] * stride, backing, targetOff, stride)) {
                        return;
                    }
                }
                slot = (slot + 1) & mask;
            }
            if (size >= threshold) {
                rehash();
                insert(hash, first, 1);
                return;
            }
            occupied[slot] = true;
            hashes[slot] = hash;
            firsts[slot] = first;
            counts[slot] = 1;
            size++;
        }

        private void rehash() {
            int oldCap = occupied.length;
            if (oldCap >= (1 << 29)) {
                throw new IllegalStateException("SpanIndex capacity exhausted");
            }
            int newCap = oldCap << 1;
            long[] nh = new long[newCap];
            int[] nf = new int[newCap];
            int[] nc = new int[newCap];
            boolean[] no = new boolean[newCap];
            int mask = newCap - 1;
            for (int i = 0; i < oldCap; i++) {
                if (!occupied[i]) {
                    continue;
                }
                int slot = mixSlot(hashes[i], mask);
                while (no[slot]) {
                    slot = (slot + 1) & mask;
                }
                no[slot] = true;
                nh[slot] = hashes[i];
                nf[slot] = firsts[i];
                nc[slot] = counts[i];
            }
            this.hashes = nh;
            this.firsts = nf;
            this.counts = nc;
            this.occupied = no;
            this.threshold = (int) (newCap * 0.65);
        }

        private static int mixSlot(long hash, int mask) {
            long x = hash ^ (hash >>> 33);
            return ((int) x) & mask;
        }
    }

    // -------------------------------------------------------------------------
    // SymbolTable-driven reflective ModelExportSource (1.21.1/26.1.2 + 1.7.10)
    // -------------------------------------------------------------------------

    /**
     * {@link SymbolTable}-driven reflective implementation of {@link ModelExportSource}
     * supporting both modern ({@code 1.21.1} / {@code 26.1.2}) baked models and legacy
     * {@code 1.7.10} {@code Block.getIcon(side, meta)} full-cube models.
     *
     * <p>Contains zero hardcoded obfuscated literals. Any reflective failure is counted
     * via {@link #errorCount()} and recorded to the optional {@link HostDiagRing}.
     */
    public static final class ReflectiveModelExportSource implements ModelExportSource {
        // Canonical Mojang internal names (1.21.1 / 26.1.2).
        private static final String CLS_BLOCK_STATE_BASE = "net/minecraft/world/level/block/state/BlockBehaviour$BlockStateBase";
        private static final String CLS_BLOCK_BEHAVIOUR = "net/minecraft/world/level/block/state/BlockBehaviour";
        private static final String CLS_OFFSET_TYPE = "net/minecraft/world/level/block/state/BlockBehaviour$OffsetType";
        private static final String CLS_BLOCK_STATE = "net/minecraft/world/level/block/state/BlockState";
        private static final String CLS_BLOCK = "net/minecraft/world/level/block/Block";
        private static final String CLS_FLUID_STATE = "net/minecraft/world/level/material/FluidState";
        private static final String CLS_DIRECTION = "net/minecraft/core/Direction";
        private static final String CLS_RANDOM_SOURCE = "net/minecraft/util/RandomSource";
        private static final String CLS_MODEL_SHAPER = "net/minecraft/client/renderer/block/BlockModelShaper";
        private static final String CLS_BAKED_MODEL = "net/minecraft/client/resources/model/BakedModel";
        private static final String CLS_WEIGHTED_MODEL = "net/minecraft/client/resources/model/WeightedBakedModel";
        private static final String CLS_MULTIPART_MODEL = "net/minecraft/client/resources/model/MultiPartBakedModel";
        private static final String CLS_WEIGHTED_WRAPPER = "net/minecraft/util/random/WeightedEntry$Wrapper";
        private static final String CLS_WEIGHT = "net/minecraft/util/random/Weight";
        private static final String CLS_PAIR = "org/apache/commons/lang3/tuple/Pair";
        private static final String CLS_BAKED_QUAD = "net/minecraft/client/renderer/block/model/BakedQuad";
        private static final String CLS_SPRITE = "net/minecraft/client/renderer/texture/TextureAtlasSprite";
        private static final String CLS_SPRITE_CONTENTS = "net/minecraft/client/renderer/texture/SpriteContents";
        private static final String CLS_RENDER_TYPES = "net/minecraft/client/renderer/ItemBlockRenderTypes";
        private static final String CLS_RENDER_TYPE = "net/minecraft/client/renderer/RenderType";
        private static final String CLS_RENDER_SHARD = "net/minecraft/client/renderer/RenderStateShard";
        private static final String CLS_BIOME = "net/minecraft/world/level/biome/Biome";
        private static final String CLS_BIOME_EFFECTS = "net/minecraft/world/level/biome/BiomeSpecialEffects";

        // Canonical Mojang internal names (26.1.2 BlockStateModelSet + record BakedQuad pipeline).
        private static final String CLS_STATE_MODEL_SET_26 = "net/minecraft/client/renderer/block/BlockStateModelSet";
        private static final String CLS_BLOCK_STATE_MODEL_26 = "net/minecraft/client/renderer/block/dispatch/BlockStateModel";
        private static final String CLS_BLOCK_STATE_MODEL_PART_26 = "net/minecraft/client/renderer/block/dispatch/BlockStateModelPart";
        private static final String CLS_WEIGHTED_VARIANTS_26 = "net/minecraft/client/renderer/block/dispatch/WeightedVariants";
        private static final String CLS_WEIGHTED_LIST_26 = "net/minecraft/util/random/WeightedList";
        private static final String CLS_WEIGHTED_26 = "net/minecraft/util/random/Weighted";
        private static final String CLS_MULTIPART_MODEL_26 = "net/minecraft/client/renderer/block/dispatch/multipart/MultiPartModel";
        private static final String CLS_MULTIPART_SHARED_26 = "net/minecraft/client/renderer/block/dispatch/multipart/MultiPartModel$SharedBakedState";
        private static final String CLS_MULTIPART_SELECTOR_26 = "net/minecraft/client/renderer/block/dispatch/multipart/MultiPartModel$Selector";
        private static final String CLS_BAKED_QUAD_26 = "net/minecraft/client/resources/model/geometry/BakedQuad";
        private static final String CLS_MATERIAL_INFO_26 = "net/minecraft/client/resources/model/geometry/BakedQuad$MaterialInfo";
        private static final String CLS_CHUNK_SECTION_LAYER_26 = "net/minecraft/client/renderer/chunk/ChunkSectionLayer";
        private static final String CLS_VEC3FC = "org/joml/Vector3fc";
        private static final int BAKED_QUAD_26_FLAG_ANIMATED = 2;

        /**
         * Maximum flat weighted variant combinations emitted when expanding a multipart model
         * containing nested weighted children into {@link VesselMmdl2Exporter#STATE_FLAG_RANDOM_VARIANT}.
         *
         * <p>{@code MMD2} v1 represents each state as either a union of all variants
         * ({@code STATE_FLAG_MULTIPART}) or a single weighted seeded pick
         * ({@code STATE_FLAG_RANDOM_VARIANT}). To preserve nested weighted alternatives without
         * altering the v1 wire format, multipart states with at least one weighted child are
         * expanded as the Cartesian product of active selector groups up to this cap (keeping the
         * highest-weight alternatives when capped and emitting a {@code WARN} diagnostic).
         */
        public static final int MAX_MULTIPART_WEIGHTED_COMBINATIONS = 256;

        // Canonical Mojang internal names used by exportIntoOffHeapIfReady.
        private static final String CLS_MODEL_MANAGER = "net/minecraft/client/resources/model/ModelManager";
        private static final String CLS_ID_MAPPER = "net/minecraft/core/IdMapper";

        // Canonical MCP internal names (1.7.10).
        private static final String CLS_LEGACY_BLOCK = "net/minecraft/block/Block";
        private static final String CLS_LEGACY_ICON = "net/minecraft/util/IIcon";
        private static final String CLS_LEGACY_BIOME = "net/minecraft/world/biome/BiomeGenBase";
        private static final String CLS_REGISTRY_NAMESPACED = "net/minecraft/util/RegistryNamespaced";
        private static final String CLS_OBJECT_INT_MAP = "net/minecraft/util/ObjectIntIdentityMap";

        private final boolean legacy17;
        private final boolean useModelSet26;
        private final HostDiagRing diag;
        private final List<?> modernStates;
        private final List<LegacyBlockEntry> legacyEntries;
        private final List<?> biomes;
        private final Object modelShaper;
        private final TintChannelResolver tintResolver;
        private final FastCubeResolver fastCubeResolver;
        private final Object blockColors;
        private final float[] waterStillUv;
        private final float[] lavaStillUv;
        private final int fancyLeavesOverride;
        private final Class<?> leavesBlockClass;
        private final ModernHandles modern;
        private final LegacyHandles legacy;
        private final List<String> missingBindings;
        private int errors;
        private int cappedMultipartStates;

        private ReflectiveModelExportSource(
            boolean legacy17,
            HostDiagRing diag,
            List<?> modernStates,
            List<LegacyBlockEntry> legacyEntries,
            List<?> biomes,
            Object modelShaper,
            TintChannelResolver tintResolver,
            FastCubeResolver fastCubeResolver,
            ModernHandles modern,
            LegacyHandles legacy
        ) {
            this(legacy17, diag, modernStates, legacyEntries, biomes, modelShaper,
                tintResolver, fastCubeResolver, null, null, null, FANCY_LEAVES_UNKNOWN, null, modern, legacy);
        }

        private ReflectiveModelExportSource(
            boolean legacy17,
            HostDiagRing diag,
            List<?> modernStates,
            List<LegacyBlockEntry> legacyEntries,
            List<?> biomes,
            Object modelShaper,
            TintChannelResolver tintResolver,
            FastCubeResolver fastCubeResolver,
            Object blockColors,
            float[] waterStillUv,
            float[] lavaStillUv,
            int fancyLeavesOverride,
            Class<?> leavesBlockClass,
            ModernHandles modern,
            LegacyHandles legacy
        ) {
            this.legacy17 = legacy17;
            this.diag = diag;
            this.modernStates = modernStates;
            this.legacyEntries = legacyEntries;
            this.biomes = biomes;
            this.modelShaper = modelShaper;
            this.tintResolver = tintResolver != null ? tintResolver : TintChannelResolver.DEFAULT;
            this.fastCubeResolver = fastCubeResolver;
            this.blockColors = blockColors;
            this.waterStillUv = waterStillUv;
            this.lavaStillUv = lavaStillUv;
            this.fancyLeavesOverride = fancyLeavesOverride;
            this.leavesBlockClass = leavesBlockClass;
            this.modern = modern;
            this.legacy = legacy;
            this.useModelSet26 = !legacy17
                && modern != null
                && modern.mStateModelSetGet != null
                && ((modern.clsStateModelSet != null && modern.clsStateModelSet.isInstance(modelShaper))
                    || modern.mGetBlockModel == null);
            List<String> missing = legacy17
                ? computeMissingLegacyBindings(legacy)
                : computeMissingModernBindings(modern, this.useModelSet26);
            this.missingBindings = missing.isEmpty()
                ? Collections.<String>emptyList()
                : Collections.unmodifiableList(missing);
            if (!this.missingBindings.isEmpty()) {
                recordDiag(
                    "MMDL2_MISSING_BINDINGS",
                    "Missing required model export bindings (exported pack may be empty): "
                        + joinComma(this.missingBindings)
                );
            }
        }

        /** Creates a modern ({@code 1.21.1} / {@code 26.1.2}) exporter using public lookup and default tint mapping. */
        public static ReflectiveModelExportSource forModern(
            SymbolTable symbols,
            ClassLoader loader,
            Object blockModelShaper,
            List<?> blockStates,
            List<?> biomes
        ) {
            return forModern(symbols, loader, MethodHandles.publicLookup(), blockModelShaper, blockStates, biomes, null, null, null);
        }

        /** Creates a modern ({@code 1.21.1} / {@code 26.1.2}) exporter with full configuration hooks. */
        public static ReflectiveModelExportSource forModern(
            SymbolTable symbols,
            ClassLoader loader,
            MethodHandles.Lookup lookup,
            Object blockModelShaper,
            List<?> blockStates,
            List<?> biomes,
            TintChannelResolver tintResolver,
            FastCubeResolver fastCubeResolver,
            HostDiagRing diag
        ) {
            Objects.requireNonNull(symbols, "symbols");
            Objects.requireNonNull(lookup, "lookup");
            Objects.requireNonNull(blockModelShaper, "blockModelShaper");
            Objects.requireNonNull(blockStates, "blockStates");
            Objects.requireNonNull(biomes, "biomes");
            Binder binder = new Binder(symbols, loader, lookup, diag);
            ModernHandles handles = ModernHandles.bind(binder);
            return new ReflectiveModelExportSource(
                false,
                diag,
                new ArrayList<Object>(blockStates),
                null,
                new ArrayList<Object>(biomes),
                blockModelShaper,
                tintResolver,
                fastCubeResolver,
                handles,
                null
            );
        }

        /** Creates a legacy {@code 1.7.10} full-cube exporter using {@code Block.getIcon(side, meta)}. */
        public static ReflectiveModelExportSource forLegacy17(
            SymbolTable symbols,
            ClassLoader loader,
            List<LegacyBlockEntry> blockEntries,
            List<?> biomes
        ) {
            return forLegacy17(symbols, loader, MethodHandles.publicLookup(), blockEntries, biomes, null, null);
        }

        /** Creates a legacy {@code 1.7.10} exporter with optional fast-cube resolver and diagnostic ring. */
        public static ReflectiveModelExportSource forLegacy17(
            SymbolTable symbols,
            ClassLoader loader,
            MethodHandles.Lookup lookup,
            List<LegacyBlockEntry> blockEntries,
            List<?> biomes,
            FastCubeResolver fastCubeResolver,
            HostDiagRing diag
        ) {
            Objects.requireNonNull(symbols, "symbols");
            Objects.requireNonNull(lookup, "lookup");
            Objects.requireNonNull(blockEntries, "blockEntries");
            Objects.requireNonNull(biomes, "biomes");
            Binder binder = new Binder(symbols, loader, lookup, diag);
            LegacyHandles handles = LegacyHandles.bind(binder);
            return new ReflectiveModelExportSource(
                true,
                diag,
                null,
                new ArrayList<LegacyBlockEntry>(blockEntries),
                new ArrayList<Object>(biomes),
                null,
                TintChannelResolver.DEFAULT,
                fastCubeResolver,
                null,
                handles
            );
        }

        static final int FANCY_LEAVES_UNKNOWN = -1;
        static final int FANCY_LEAVES_FAST = 0;
        static final int FANCY_LEAVES_FANCY = 1;

        static final class FancyLeavesProbe {
            private final MethodHandle mGetChunkRenderType;
            private final Object oakLeavesState;
            private final Object rtSolid;
            private final Field renderCutoutField;
            final Class<?> leavesBlockClass;

            private FancyLeavesProbe(
                MethodHandle mGetChunkRenderType,
                Object oakLeavesState,
                Object rtSolid,
                Field renderCutoutField,
                Class<?> leavesBlockClass
            ) {
                this.mGetChunkRenderType = mGetChunkRenderType;
                this.oakLeavesState = oakLeavesState;
                this.rtSolid = rtSolid;
                this.renderCutoutField = renderCutoutField;
                this.leavesBlockClass = leavesBlockClass;
            }

            boolean canOverrideLeaves() {
                return mGetChunkRenderType != null && leavesBlockClass != null;
            }

            int probe() {
                try {
                    if (mGetChunkRenderType != null && oakLeavesState != null && rtSolid != null) {
                        Object rt = mGetChunkRenderType.invokeExact(oakLeavesState);
                        if (rt != null) {
                            return (rt != rtSolid && !rt.equals(rtSolid)) ? FANCY_LEAVES_FANCY : FANCY_LEAVES_FAST;
                        }
                    }
                    if (renderCutoutField != null) {
                        return renderCutoutField.getBoolean(null) ? FANCY_LEAVES_FANCY : FANCY_LEAVES_FAST;
                    }
                } catch (Throwable t) {
                    if (t instanceof VirtualMachineError) {
                        throw (VirtualMachineError) t;
                    }
                }
                return FANCY_LEAVES_UNKNOWN;
            }

            static FancyLeavesProbe create(
                int mcVersion,
                SymbolTable symbols,
                ClassLoader loader,
                HostDiagRing diag
            ) {
                if (mcVersion == HostAbi.MC_1_7_10 || symbols == null || loader == null) {
                    return null;
                }
                Binder b = new Binder(symbols, loader, MethodHandles.publicLookup(), diag);
                Class<?> clsRt = b.loadMappedClass(CLS_RENDER_TYPES);
                if (clsRt == null) {
                    return null;
                }
                MethodHandle rawGet = b.bindMethod(CLS_RENDER_TYPES, "getChunkRenderType",
                    "(L" + CLS_BLOCK_STATE + ";)L" + CLS_RENDER_TYPE + ";", true);
                MethodHandle adaptedGet = rawGet != null
                    ? rawGet.asType(MethodType.methodType(Object.class, Object.class))
                    : null;
                Object rtSolid = b.evalStatic("RenderType.solid",
                    b.bindMethod(CLS_RENDER_TYPE, "solid", "()L" + CLS_RENDER_TYPE + ";", true));
                Object oakBlock = resolveOakLeavesBlock(b);
                Object oakState = null;
                Class<?> leavesCls = null;
                if (oakBlock != null) {
                    MethodHandle mDefault = b.bindMethod(CLS_BLOCK, "defaultBlockState",
                        "()L" + CLS_BLOCK_STATE + ";", false);
                    if (mDefault != null) {
                        oakState = b.invokeSafe("Block.defaultBlockState", mDefault, oakBlock);
                    }
                    leavesCls = resolveLeavesBlockClass(b, oakBlock);
                }
                Field cutoutField = findUniqueStaticBooleanField(clsRt);
                if ((adaptedGet == null || oakState == null || rtSolid == null) && cutoutField == null) {
                    return null;
                }
                return new FancyLeavesProbe(adaptedGet, oakState, rtSolid, cutoutField, leavesCls);
            }
        }

        static int probeFancyLeaves(
            int mcVersion,
            SymbolTable symbols,
            ClassLoader loader,
            HostDiagRing diag
        ) {
            FancyLeavesProbe probe = FancyLeavesProbe.create(mcVersion, symbols, loader, diag);
            return probe != null ? probe.probe() : FANCY_LEAVES_UNKNOWN;
        }

        private static Object resolveOakLeavesBlock(Binder b) {
            MethodHandle gReg = b.bindFieldGetter("net/minecraft/core/registries/BuiltInRegistries", "BLOCK", true);
            Object reg = b.evalStatic("BuiltInRegistries.BLOCK", gReg);
            if (reg == null) {
                return null;
            }
            MethodHandle mTryParse = b.bindMethod("net/minecraft/resources/ResourceLocation", "tryParse",
                "(Ljava/lang/String;)Lnet/minecraft/resources/ResourceLocation;", true);
            MethodHandle mGet = b.bindMethod("net/minecraft/core/Registry", "get",
                "(Lnet/minecraft/resources/ResourceLocation;)Ljava/lang/Object;", false);
            if (mTryParse == null || mGet == null) {
                return null;
            }
            Object oakRl = b.invokeSafe("ResourceLocation.tryParse", mTryParse, "minecraft:oak_leaves");
            if (oakRl == null) {
                return null;
            }
            MethodHandle mContains = b.bindMethod("net/minecraft/core/Registry", "containsKey",
                "(Lnet/minecraft/resources/ResourceLocation;)Z", false);
            if (mContains != null) {
                Object present = b.invokeSafe("Registry.containsKey", mContains, reg, oakRl);
                if (present instanceof Boolean && !((Boolean) present).booleanValue()) {
                    return null;
                }
            }
            return b.invokeSafe("Registry.get", mGet, reg, oakRl);
        }

        private static Class<?> resolveLeavesBlockClass(Binder b, Object oakBlock) {
            if (oakBlock == null) {
                return null;
            }
            Class<?> clsBlock = b.loadMappedClass(CLS_BLOCK);
            Class<?> c = oakBlock.getClass();
            if (clsBlock == null || !clsBlock.isAssignableFrom(c) || c == clsBlock) {
                return null;
            }
            while (c.getSuperclass() != null && c.getSuperclass() != clsBlock) {
                c = c.getSuperclass();
            }
            return c;
        }

        private static Field findUniqueStaticBooleanField(Class<?> cls) {
            Field found = null;
            try {
                Field[] fields = cls.getDeclaredFields();
                for (int i = 0; i < fields.length; i++) {
                    Field f = fields[i];
                    int mods = f.getModifiers();
                    if (Modifier.isStatic(mods) && !Modifier.isFinal(mods)
                        && !f.isSynthetic() && f.getType() == boolean.class) {
                        if (found != null) {
                            return null;
                        }
                        found = f;
                    }
                }
                if (found != null) {
                    found.setAccessible(true);
                }
            } catch (Throwable t) {
                if (t instanceof VirtualMachineError) {
                    throw (VirtualMachineError) t;
                }
                return null;
            }
            return found;
        }

        static BiomeColorEntry[] exportBiomesOnly(
            int mcVersion,
            SymbolTable symbols,
            ClassLoader loader,
            List<?> biomes,
            HostDiagRing diag
        ) {
            int count = biomes == null ? 0 : biomes.size();
            BiomeColorEntry[] out = new BiomeColorEntry[count];
            if (count == 0) {
                return out;
            }
            Binder b = new Binder(symbols, loader, MethodHandles.publicLookup(), diag);
            boolean isLegacy = mcVersion == HostAbi.MC_1_7_10;
            MethodHandle mGrass = isLegacy
                ? b.bindMethod(CLS_LEGACY_BIOME, "getBiomeGrassColor", "(III)I", false)
                : b.bindMethod(CLS_BIOME, "getGrassColor", "(DD)I", false);
            MethodHandle mFoliage = isLegacy
                ? b.bindMethod(CLS_LEGACY_BIOME, "getBiomeFoliageColor", "(III)I", false)
                : b.bindMethod(CLS_BIOME, "getFoliageColor", "()I", false);
            MethodHandle mWater = isLegacy
                ? b.bindMethod(CLS_LEGACY_BIOME, "getWaterColorMultiplier", "()I", false)
                : b.bindMethod(CLS_BIOME, "getWaterColor", "()I", false);
            MethodHandle gLegacyWater = isLegacy
                ? b.bindFieldGetter(CLS_LEGACY_BIOME, "waterColorMultiplier", false)
                : null;
            MethodHandle mEffects = isLegacy
                ? null
                : b.bindMethod(CLS_BIOME, "getSpecialEffects", "()L" + CLS_BIOME_EFFECTS + ";", false);
            MethodHandle mEffectsWater = isLegacy
                ? null
                : b.bindMethod(CLS_BIOME_EFFECTS, "getWaterColor", "()I", false);
            for (int i = 0; i < count; i++) {
                Object biome = biomes.get(i);
                if (biome == null) {
                    out[i] = new BiomeColorEntry(DEFAULT_BIOME_COLOR_ABGR8, DEFAULT_BIOME_COLOR_ABGR8, DEFAULT_BIOME_COLOR_ABGR8);
                    continue;
                }
                int grass = DEFAULT_BIOME_COLOR_ABGR8;
                int foliage = DEFAULT_BIOME_COLOR_ABGR8;
                int water = DEFAULT_BIOME_COLOR_ABGR8;
                try {
                    if (mGrass != null) {
                        Object r = isLegacy
                            ? mGrass.invokeWithArguments(biome, Integer.valueOf(0), Integer.valueOf(64), Integer.valueOf(0))
                            : mGrass.invokeWithArguments(biome, Double.valueOf(0.0), Double.valueOf(0.0));
                        if (r instanceof Number) {
                            grass = rgbToAbgr8(((Number) r).intValue());
                        }
                    }
                    if (mFoliage != null) {
                        Object r = isLegacy
                            ? mFoliage.invokeWithArguments(biome, Integer.valueOf(0), Integer.valueOf(64), Integer.valueOf(0))
                            : mFoliage.invokeWithArguments(biome);
                        if (r instanceof Number) {
                            foliage = rgbToAbgr8(((Number) r).intValue());
                        }
                    }
                    if (mWater != null) {
                        Object r = mWater.invokeWithArguments(biome);
                        if (r instanceof Number) {
                            water = rgbToAbgr8(((Number) r).intValue());
                        }
                    } else if (isLegacy && gLegacyWater != null) {
                        Object r = gLegacyWater.invokeWithArguments(biome);
                        if (r instanceof Number) {
                            water = rgbToAbgr8(((Number) r).intValue());
                        }
                    } else if (!isLegacy && mEffects != null && mEffectsWater != null) {
                        Object fx = mEffects.invokeWithArguments(biome);
                        if (fx != null) {
                            Object r = mEffectsWater.invokeWithArguments(fx);
                            if (r instanceof Number) {
                                water = rgbToAbgr8(((Number) r).intValue());
                            }
                        }
                    }
                } catch (Throwable t) {
                    if (t instanceof VirtualMachineError) {
                        throw (VirtualMachineError) t;
                    }
                    if (diag != null) {
                        diag.warn("MMDL2_BIOME_ERR", "Biome export failed: " + t);
                    }
                }
                out[i] = new BiomeColorEntry(grass, foliage, water);
            }
            return out;
        }

        static ReflectiveModelExportSource createIfReady(
            int mcVersion,
            SymbolTable symbols,
            ClassLoader loader,
            Object modelManager,
            List<?> biomes,
            HostDiagRing diag
        ) {
            return createIfReady(mcVersion, symbols, loader, modelManager, null, biomes, diag);
        }

        static ReflectiveModelExportSource createIfReady(
            int mcVersion,
            SymbolTable symbols,
            ClassLoader loader,
            Object modelManager,
            Object blockColors,
            List<?> biomes,
            HostDiagRing diag
        ) {
            return createIfReady(mcVersion, symbols, loader, modelManager, blockColors, biomes, FANCY_LEAVES_UNKNOWN, diag);
        }

        static ReflectiveModelExportSource createIfReady(
            int mcVersion,
            SymbolTable symbols,
            ClassLoader loader,
            Object modelManager,
            Object blockColors,
            List<?> biomes,
            int fancyLeavesOverride,
            HostDiagRing diag
        ) {
            Binder binder = new Binder(symbols, loader, MethodHandles.publicLookup(), diag);
            if (mcVersion == HostAbi.MC_1_7_10) {
                LegacyHandles handles = LegacyHandles.bind(binder);
                List<String> missing = computeMissingLegacyBindings(handles);
                if (!missing.isEmpty()) {
                    logExportWarn(diag, "MMDL2_MISSING_BINDINGS",
                        "Skipping 1.7.10 MMD2 export; missing required bindings: " + joinComma(missing));
                    return null;
                }
                List<LegacyBlockEntry> entries = readLegacy17BlockEntries(binder, diag);
                if (entries == null || entries.isEmpty()) {
                    logExportInfo(diag, "MMDL2_EXPORT_SKIP",
                        "Skipping 1.7.10 MMD2 export: block registry unavailable or empty");
                    return null;
                }
                return new ReflectiveModelExportSource(
                    true,
                    diag,
                    null,
                    entries,
                    new ArrayList<Object>(biomes),
                    null,
                    TintChannelResolver.DEFAULT,
                    null,
                    null,
                    handles
                );
            }

            boolean is26 = mcVersion == HostAbi.MC_26_1_2;
            Object shaper = resolveModernModelShaper(binder, modelManager, is26, diag);
            if (shaper == null) {
                return null;
            }
            ModernHandles handles = ModernHandles.bind(binder);
            boolean hasPrimary = is26 ? handles.mStateModelSetGet != null : handles.mGetBlockModel != null;
            List<String> missing = computeMissingModernBindings(handles, is26);
            if (!hasPrimary || !missing.isEmpty()) {
                String detail = !missing.isEmpty()
                    ? joinComma(missing)
                    : (is26 ? "BlockStateModelSet.get" : "BlockModelShaper.getBlockModel");
                logExportWarn(diag, "MMDL2_MISSING_BINDINGS",
                    "Skipping MMD2 export for mcVersion=" + mcVersion
                        + "; missing required bindings: " + detail);
                return null;
            }
            List<Object> states = readModernBlockStates(binder, diag);
            if (states == null || states.isEmpty()) {
                return null;
            }
            List<Object> biomeCopy = new ArrayList<Object>(biomes);
            TintChannelResolver resolver = (handles.gRegBlock != null && handles.mRegGetKey != null
                && handles.mStateGetBlock != null)
                ? buildModernTintResolver(binder, handles)
                : TintChannelResolver.DEFAULT;
            float[] waterUv = resolveBlockAtlasSpriteUv(binder, handles, modelManager, "minecraft:block/water_still");
            float[] lavaUv = resolveBlockAtlasSpriteUv(binder, handles, modelManager, "minecraft:block/lava_still");
            int normOverride = (fancyLeavesOverride >= 0 && !is26 && handles.mGetChunkRenderType != null)
                ? (fancyLeavesOverride != 0 ? FANCY_LEAVES_FANCY : FANCY_LEAVES_FAST)
                : FANCY_LEAVES_UNKNOWN;
            Class<?> leavesCls = resolveLeavesBlockClass(binder, resolveOakLeavesBlock(binder));
            return new ReflectiveModelExportSource(
                false,
                diag,
                states,
                null,
                biomeCopy,
                shaper,
                resolver,
                null,
                blockColors,
                waterUv,
                lavaUv,
                normOverride,
                leavesCls,
                handles,
                null
            );
        }

        private static String lookupBlockPath(Binder b, ModernHandles h, Object state) {
            if (state == null || h.mStateGetBlock == null || h.gRegBlock == null || h.mRegGetKey == null) {
                return null;
            }
            Object block = b.invokeSafe("BlockState.getBlock", h.mStateGetBlock, state);
            if (block == null) {
                return null;
            }
            Object reg = b.evalStatic("BuiltInRegistries.BLOCK", h.gRegBlock);
            if (reg == null) {
                return null;
            }
            Object key = b.invokeSafe("Registry.getKey", h.mRegGetKey, reg, block);
            if (key == null) {
                return null;
            }
            if (h.mRlGetPath != null) {
                Object p = b.invokeSafe("ResourceLocation.getPath", h.mRlGetPath, key);
                if (p instanceof String) {
                    return (String) p;
                }
            }
            String s = key.toString();
            int colon = s.indexOf(':');
            return colon >= 0 ? s.substring(colon + 1) : s;
        }

        private static TintChannelResolver buildModernTintResolver(
            final Binder b,
            final ModernHandles h
        ) {
            return new TintChannelResolver() {
                @Override
                public int resolve(int stateId, Object blockState, int tintIndex, boolean isFluid) {
                    if (tintIndex < 0) {
                        return TINT_NONE;
                    }
                    if (isFluid) {
                        return TINT_WATER;
                    }
                    String path = lookupBlockPath(b, h, blockState);
                    if (path != null) {
                        if ("grass_block".equals(path) || "short_grass".equals(path)
                            || "tall_grass".equals(path) || "fern".equals(path)
                            || "large_fern".equals(path) || "potted_fern".equals(path)
                            || "sugar_cane".equals(path) || "pink_petals".equals(path)
                            || "bush".equals(path) || "short_dry_grass".equals(path)
                            || "tall_dry_grass".equals(path) || "leaf_litter".equals(path)
                            || "wildflowers".equals(path)) {
                            return TINT_GRASS;
                        }
                        if ("oak_leaves".equals(path) || "jungle_leaves".equals(path)
                            || "acacia_leaves".equals(path) || "dark_oak_leaves".equals(path)
                            || "mangrove_leaves".equals(path) || "vine".equals(path)) {
                            return TINT_FOLIAGE;
                        }
                        if ("water".equals(path) || "flowing_water".equals(path)
                            || "bubble_column".equals(path) || "water_cauldron".equals(path)) {
                            return TINT_WATER;
                        }
                    }
                    return TINT_CONSTANT;
                }
            };
        }

        private static float[] resolveBlockAtlasSpriteUv(
            Binder b,
            ModernHandles h,
            Object modelManager,
            String spriteRl
        ) {
            if (modelManager == null || h.mModelManagerGetAtlas == null || h.gAtlasLocationBlocks == null
                || h.mAtlasGetSprite == null || h.mRlTryParse == null
                || h.mSpriteGetU0 == null || h.mSpriteGetV0 == null
                || h.mSpriteGetU1 == null || h.mSpriteGetV1 == null) {
                return null;
            }
            Object atlasLoc = b.evalStatic("TextureAtlas.LOCATION_BLOCKS", h.gAtlasLocationBlocks);
            Object spLoc = b.invokeSafe("ResourceLocation.tryParse", h.mRlTryParse, spriteRl);
            if (atlasLoc == null || spLoc == null) {
                return null;
            }
            Object atlas = b.invokeSafe("ModelManager.getAtlas", h.mModelManagerGetAtlas, modelManager, atlasLoc);
            if (atlas == null) {
                return null;
            }
            Object sprite = b.invokeSafe("TextureAtlas.getSprite", h.mAtlasGetSprite, atlas, spLoc);
            if (sprite == null) {
                return null;
            }
            Object u0 = b.invokeSafe("TextureAtlasSprite.getU0", h.mSpriteGetU0, sprite);
            Object v0 = b.invokeSafe("TextureAtlasSprite.getV0", h.mSpriteGetV0, sprite);
            Object u1 = b.invokeSafe("TextureAtlasSprite.getU1", h.mSpriteGetU1, sprite);
            Object v1 = b.invokeSafe("TextureAtlasSprite.getV1", h.mSpriteGetV1, sprite);
            if (!(u0 instanceof Number) || !(v0 instanceof Number)
                || !(u1 instanceof Number) || !(v1 instanceof Number)) {
                return null;
            }
            float fu0 = ((Number) u0).floatValue();
            float fv0 = ((Number) v0).floatValue();
            float fu1 = ((Number) u1).floatValue();
            float fv1 = ((Number) v1).floatValue();
            if (!Float.isFinite(fu0) || !Float.isFinite(fv0) || !Float.isFinite(fu1) || !Float.isFinite(fv1)
                || (fu0 == fu1 && fv0 == fv1)) {
                return null;
            }
            return new float[] { fu0, fv0, fu1, fv1 };
        }

        private static Object resolveModernModelShaper(
            Binder binder,
            Object modelManager,
            boolean is26,
            HostDiagRing diag
        ) {
            String shaperName = is26 ? CLS_STATE_MODEL_SET_26 : CLS_MODEL_SHAPER;
            Class<?> clsShaper = binder.loadMappedClass(shaperName);
            if (clsShaper == null) {
                logExportInfo(diag, "MMDL2_EXPORT_SKIP",
                    "Skipping MMD2 export: class unavailable: " + shaperName);
                return null;
            }
            Object shaper;
            if (clsShaper.isInstance(modelManager)) {
                shaper = modelManager;
            } else {
                Class<?> clsModelManager = binder.loadMappedClass(CLS_MODEL_MANAGER);
                if (clsModelManager == null || !clsModelManager.isInstance(modelManager)) {
                    logExportInfo(diag, "MMDL2_EXPORT_SKIP",
                        "Skipping MMD2 export: ModelManager mapping or instance unavailable");
                    return null;
                }
                String getter = is26 ? "getBlockStateModelSet" : "getBlockModelShaper";
                MethodHandle mhGet = binder.bindMethod(
                    CLS_MODEL_MANAGER, getter, "()L" + shaperName + ";", false
                );
                if (mhGet == null) {
                    logExportInfo(diag, "MMDL2_EXPORT_SKIP",
                        "Skipping MMD2 export: ModelManager." + getter + " missing");
                    return null;
                }
                shaper = binder.invokeSafe("ModelManager." + getter, mhGet, modelManager);
            }
            if (shaper == null || !clsShaper.isInstance(shaper)) {
                logExportInfo(diag, "MMDL2_EXPORT_SKIP",
                    "Skipping MMD2 export: resolved " + shaperName + " is null or incompatible");
                return null;
            }
            return shaper;
        }

        private static List<Object> readModernBlockStates(Binder binder, HostDiagRing diag) {
            MethodHandle gReg = binder.bindFieldGetter(CLS_BLOCK, "BLOCK_STATE_REGISTRY", true);
            if (gReg == null) {
                logExportInfo(diag, "MMDL2_EXPORT_SKIP",
                    "Skipping MMD2 export: Block.BLOCK_STATE_REGISTRY missing");
                return null;
            }
            Object reg = binder.evalStatic("Block.BLOCK_STATE_REGISTRY", gReg);
            Class<?> clsIdMapper = binder.loadMappedClass(CLS_ID_MAPPER);
            if (reg == null || clsIdMapper == null || !clsIdMapper.isInstance(reg)) {
                logExportInfo(diag, "MMDL2_EXPORT_SKIP",
                    "Skipping MMD2 export: BLOCK_STATE_REGISTRY is null or IdMapper mismatch");
                return null;
            }
            MethodHandle mSize = binder.bindMethod(CLS_ID_MAPPER, "size", "()I", false);
            MethodHandle mById = binder.bindMethod(CLS_ID_MAPPER, "byId", "(I)Ljava/lang/Object;", false);
            if (mSize == null || mById == null) {
                logExportInfo(diag, "MMDL2_EXPORT_SKIP",
                    "Skipping MMD2 export: IdMapper.size/byId missing");
                return null;
            }
            Object sizeObj = binder.invokeSafe("IdMapper.size", mSize, reg);
            if (!(sizeObj instanceof Number)) {
                return null;
            }
            int size = ((Number) sizeObj).intValue();
            if (size <= 0 || size > MAX_AUTO_EXPORT_STATES) {
                logExportWarn(diag, "MMDL2_EXPORT_BAD_SIZE",
                    "Skipping MMD2 export: block state registry size out of range: " + size);
                return null;
            }
            List<Object> states = new ArrayList<Object>(size);
            for (int i = 0; i < size; i++) {
                Object state = binder.invokeChecked("IdMapper.byId", mById, reg, Integer.valueOf(i));
                if (state == Binder.INVOKE_FAILED) {
                    logExportWarn(diag, "MMDL2_EXPORT_FAIL",
                        "Aborting MMD2 export: IdMapper.byId failed at id=" + i);
                    return null;
                }
                states.add(state);
            }
            return states;
        }

        private static List<LegacyBlockEntry> readLegacy17BlockEntries(Binder binder, HostDiagRing diag) {
            MethodHandle gReg = binder.bindFieldGetter(CLS_LEGACY_BLOCK, "blockRegistry", true);
            Object reg = gReg != null ? binder.evalStatic("Block.blockRegistry", gReg) : null;
            Object[] blocksById = new Object[LEGACY_MAX_BLOCK_IDS];
            int maxId = -1;
            boolean resolved = false;
            Class<?> clsReg = binder.loadMappedClass(CLS_REGISTRY_NAMESPACED);
            if (reg != null && clsReg != null && clsReg.isInstance(reg)) {
                MethodHandle gMap = binder.bindFieldGetter(CLS_REGISTRY_NAMESPACED, "underlyingIntegerMap", false);
                Object intMap = gMap != null
                    ? binder.invokeSafe("RegistryNamespaced.underlyingIntegerMap", gMap, reg)
                    : null;
                Class<?> clsIntMap = binder.loadMappedClass(CLS_OBJECT_INT_MAP);
                if (intMap != null && clsIntMap != null && clsIntMap.isInstance(intMap)) {
                    MethodHandle gList = binder.bindFieldGetter(CLS_OBJECT_INT_MAP, "objectList", false);
                    Object rawList = gList != null
                        ? binder.invokeSafe("ObjectIntIdentityMap.objectList", gList, intMap)
                        : null;
                    if (rawList instanceof List<?>) {
                        List<?> list = (List<?>) rawList;
                        resolved = true;
                        int limit = Math.min(list.size(), LEGACY_MAX_BLOCK_IDS);
                        for (int i = 0; i < limit; i++) {
                            Object blk = list.get(i);
                            if (blk != null) {
                                blocksById[i] = blk;
                                maxId = i;
                            }
                        }
                    }
                }
                if (!resolved) {
                    MethodHandle mById = binder.bindMethod(
                        CLS_REGISTRY_NAMESPACED, "getObjectById", "(I)Ljava/lang/Object;", false
                    );
                    if (mById != null) {
                        resolved = true;
                        for (int i = 0; i < LEGACY_MAX_BLOCK_IDS; i++) {
                            Object blk = binder.invokeChecked(
                                "RegistryNamespaced.getObjectById", mById, reg, Integer.valueOf(i)
                            );
                            if (blk == Binder.INVOKE_FAILED) {
                                logExportWarn(diag, "MMDL2_EXPORT_FAIL",
                                    "Aborting 1.7.10 MMD2 export: RegistryNamespaced.getObjectById failed at id=" + i);
                                return null;
                            }
                            if (blk != null) {
                                blocksById[i] = blk;
                                maxId = i;
                            }
                        }
                    }
                }
            }
            if (!resolved) {
                MethodHandle mGetBlockById = binder.bindMethod(
                    CLS_LEGACY_BLOCK, "getBlockById", "(I)L" + CLS_LEGACY_BLOCK + ";", true
                );
                if (mGetBlockById != null) {
                    resolved = true;
                    for (int i = 0; i < LEGACY_MAX_BLOCK_IDS; i++) {
                        Object blk = binder.invokeChecked(
                            "Block.getBlockById", mGetBlockById, Integer.valueOf(i)
                        );
                        if (blk == Binder.INVOKE_FAILED) {
                            logExportWarn(diag, "MMDL2_EXPORT_FAIL",
                                "Aborting 1.7.10 MMD2 export: Block.getBlockById failed at id=" + i);
                            return null;
                        }
                        if (blk != null) {
                            blocksById[i] = blk;
                            maxId = i;
                        }
                    }
                }
            }
            if (!resolved || maxId < 0) {
                if (diag != null && !resolved) {
                    diag.info("MMDL2_EXPORT_SKIP", "No 1.7.10 block registry lookup bound");
                }
                return null;
            }
            List<LegacyBlockEntry> entries = new ArrayList<LegacyBlockEntry>((maxId + 1) * LEGACY_META_COUNT);
            for (int id = 0; id <= maxId; id++) {
                Object blk = blocksById[id];
                for (int meta = 0; meta < LEGACY_META_COUNT; meta++) {
                    entries.add(new LegacyBlockEntry(blk, meta));
                }
            }
            return entries;
        }

        /** Returns the number of non-fatal reflective invocation errors encountered so far. */
        public int errorCount() {
            return errors;
        }

        /** Returns {@code true} if this adapter was configured for legacy 1.7.10 mode. */
        public boolean isLegacy17() {
            return legacy17;
        }

        /** Returns {@code true} when bound to the Minecraft 26.1.2 {@code BlockStateModelSet} pipeline. */
        public boolean isModelSet26() {
            return useModelSet26;
        }

        /** Returns an unmodifiable list of required reflective bindings that failed to resolve. */
        public List<String> missingBindings() {
            return missingBindings;
        }

        /** Returns {@code true} when all required reflective bindings resolved cleanly. */
        public boolean hasRequiredBindings() {
            return missingBindings.isEmpty();
        }

        /** Returns the count of multipart states whose weighted expansion exceeded {@link #MAX_MULTIPART_WEIGHTED_COMBINATIONS}. */
        public int cappedMultipartStates() {
            return cappedMultipartStates;
        }

        @Override
        public int stateCount() {
            return legacy17 ? legacyEntries.size() : modernStates.size();
        }

        @Override
        public int biomeCount() {
            return biomes.size();
        }

        @Override
        public StateSpec exportState(int stateId) {
            return legacy17 ? exportLegacyState(stateId) : exportModernState(stateId);
        }

        @Override
        public BiomeColorEntry exportBiome(int biomeId) {
            Object biome = biomes.get(biomeId);
            if (biome == null) {
                return new BiomeColorEntry(DEFAULT_BIOME_COLOR_ABGR8, DEFAULT_BIOME_COLOR_ABGR8, DEFAULT_BIOME_COLOR_ABGR8);
            }
            return legacy17 ? exportLegacyBiome(biome) : exportModernBiome(biome);
        }

        private StateSpec exportModernState(int stateId) {
            Object state = modernStates.get(stateId);
            if (state == null) {
                return StateSpec.empty();
            }
            Object model;
            if (useModelSet26) {
                model = invoke("BlockStateModelSet.get", modern.mStateModelSetGet, modelShaper, state);
            } else if (modern.mGetBlockModel != null) {
                model = invoke("BlockModelShaper.getBlockModel", modern.mGetBlockModel, modelShaper, state);
            } else {
                return StateSpec.empty();
            }
            if (model == null) {
                return StateSpec.empty();
            }

            int renderPass = resolveModernRenderPass(state);
            boolean canOcclude = resolveModernCanOcclude(state);
            boolean isFluid = resolveModernIsFluid(state);
            int flags = resolveModernOffsetFlag(state);
            if (isFluid) {
                flags |= STATE_FLAG_FLUID;
            }
            boolean isCutoutPass = renderPass == PASS_CUTOUT || renderPass == PASS_CUTOUT_MIPPED;

            boolean[] metaFlags = new boolean[2]; // [0] = randomVariant, [1] = multipart
            int[] observedPass = new int[] { -1 };
            List<VariantSpec> variants = collectModernVariants(
                stateId, state, model, isFluid, isCutoutPass, observedPass, metaFlags, 0);
            if (modern.mGetChunkRenderType == null && observedPass[0] >= 0) {
                renderPass = observedPass[0];
            }
            if (metaFlags[1]) {
                flags |= STATE_FLAG_MULTIPART;
            } else if (metaFlags[0]) {
                flags |= STATE_FLAG_RANDOM_VARIANT;
            }
            if (variants.isEmpty()) {
                if (isFluid && (waterStillUv != null || lavaStillUv != null)) {
                    String fpath = resolveStateBlockPath(state);
                    if ("water".equals(fpath) && waterStillUv != null) {
                        List<QuadEntry> fq = buildFluidCubeQuads(waterStillUv, 0.875f, TINT_WATER, true, SPRITE_FLAG_ANIMATED);
                        return StateSpec.of(PASS_TRANSLUCENT, flags, NO_FAST_CUBE, DEFAULT_WATER_COLOR_ABGR8,
                            Collections.singletonList(VariantSpec.of(1, CULL_MASK_ALL, fq)));
                    }
                    if ("lava".equals(fpath) && lavaStillUv != null) {
                        List<QuadEntry> fq = buildFluidCubeQuads(lavaStillUv, 0.875f, TINT_NONE, false,
                            SPRITE_FLAG_EMISSIVE | SPRITE_FLAG_ANIMATED);
                        return StateSpec.of(PASS_SOLID, flags, NO_FAST_CUBE, DEFAULT_CONSTANT_TINT_ABGR8,
                            Collections.singletonList(VariantSpec.of(1, CULL_MASK_ALL, fq)));
                    }
                }
                return StateSpec.of(renderPass, flags, NO_FAST_CUBE, Collections.<VariantSpec>emptyList());
            }
            if (canOcclude && renderPass == PASS_SOLID && !isFluid) {
                if ((flags & STATE_FLAG_MULTIPART) != 0) {
                    int combinedOcc = 0;
                    for (int i = 0; i < variants.size(); i++) {
                        combinedOcc |= computeOccludingFaceMask(variants.get(i).quads());
                    }
                    if (combinedOcc == CULL_MASK_ALL) {
                        flags |= STATE_FLAG_OPAQUE_FULL;
                    }
                } else {
                    boolean allFull = true;
                    for (int i = 0; i < variants.size(); i++) {
                        if (computeOccludingFaceMask(variants.get(i).quads()) != CULL_MASK_ALL) {
                            allFull = false;
                            break;
                        }
                    }
                    if (allFull) {
                        flags |= STATE_FLAG_OPAQUE_FULL;
                    }
                }
            }
            if ((flags & STATE_FLAG_OPAQUE_FULL) == 0 && !isFluid && resolveModernOccludesLight(state)) {
                flags |= STATE_FLAG_OCCLUDES_LIGHT;
            }
            int fastCubeId = fastCubeResolver != null
                ? fastCubeResolver.resolve(stateId, state, renderPass, flags, variants)
                : NO_FAST_CUBE;
            int constantTint = DEFAULT_CONSTANT_TINT_ABGR8;
            if (blockColors != null && modern.mBlockColorsGetColor != null && hasAnyTintedQuad(variants)) {
                Object cr = invoke("BlockColors.getColor", modern.mBlockColorsGetColor,
                    blockColors, state, null, null, Integer.valueOf(0));
                if (cr instanceof Number) {
                    int rgb = ((Number) cr).intValue();
                    if (rgb != -1) {
                        constantTint = rgbToAbgr8(rgb);
                    }
                }
            }
            return StateSpec.of(renderPass, flags, fastCubeId, constantTint, variants);
        }

        private String resolveStateBlockPath(Object state) {
            if (state == null || modern.mStateGetBlock == null || modern.gRegBlock == null || modern.mRegGetKey == null) {
                return null;
            }
            Object block = invoke("BlockState.getBlock", modern.mStateGetBlock, state);
            if (block == null) {
                return null;
            }
            Object reg = modern.cachedBlockRegistry;
            if (reg == null) {
                return null;
            }
            Object key = invoke("Registry.getKey", modern.mRegGetKey, reg, block);
            if (key == null) {
                return null;
            }
            if (modern.mRlGetPath != null) {
                Object p = invoke("ResourceLocation.getPath", modern.mRlGetPath, key);
                if (p instanceof String) {
                    return (String) p;
                }
            }
            String s = key.toString();
            int colon = s.indexOf(':');
            return colon >= 0 ? s.substring(colon + 1) : s;
        }

        private static boolean hasAnyTintedQuad(List<VariantSpec> variants) {
            for (int i = 0; i < variants.size(); i++) {
                List<QuadEntry> qs = variants.get(i).quads();
                for (int j = 0; j < qs.size(); j++) {
                    if (qs.get(j).tintChannel() != TINT_NONE) {
                        return true;
                    }
                }
            }
            return false;
        }

        private List<VariantSpec> collectModernVariants(
            int stateId,
            Object state,
            Object model,
            boolean isFluid,
            boolean isCutoutPass,
            int[] observedPass,
            boolean[] metaFlags,
            int depth
        ) {
            if (model == null || depth > MAX_MODEL_DEPTH) {
                return Collections.emptyList();
            }

            // 1.21.1 WeightedBakedModel.
            if (modern.clsWeightedModel != null
                && modern.clsWeightedModel.isInstance(model)
                && modern.gWeightedList != null) {
                Object rawList = invoke("WeightedBakedModel.list", modern.gWeightedList, model);
                if (rawList instanceof List) {
                    List<VariantSpec> weighted = collectWeightedEntries(
                        stateId, state, (List<?>) rawList, false, isFluid, isCutoutPass, observedPass, metaFlags, depth);
                    if (weighted != null) {
                        return weighted;
                    }
                }
            }

            // 26.1.2 WeightedVariants (WeightedList<BlockStateModel>).
            if (modern.clsWeightedVariants26 != null
                && modern.clsWeightedVariants26.isInstance(model)
                && modern.gWeightedVariantsList26 != null) {
                Object wList = invoke("WeightedVariants.list", modern.gWeightedVariantsList26, model);
                List<?> entries = unwrapWeightedList26(wList);
                if (entries != null) {
                    List<VariantSpec> weighted = collectWeightedEntries(
                        stateId, state, entries, true, isFluid, isCutoutPass, observedPass, metaFlags, depth);
                    if (weighted != null) {
                        return weighted;
                    }
                }
            }

            // 1.21.1 MultiPartBakedModel.
            if (modern.clsMultiPartModel != null
                && modern.clsMultiPartModel.isInstance(model)
                && modern.gMultiPartSelectors != null) {
                Object rawSelectors = invoke("MultiPartBakedModel.selectors", modern.gMultiPartSelectors, model);
                if (rawSelectors instanceof List) {
                    List<?> selectors = (List<?>) rawSelectors;
                    List<Object> activeModels = new ArrayList<Object>(selectors.size());
                    for (int i = 0; i < selectors.size(); i++) {
                        Object selector = selectors.get(i);
                        if (selector == null) {
                            continue;
                        }
                        Object pred = extractSelectorPredicate(selector);
                        Object subModel = extractSelectorModel(selector);
                        if (pred != null && !evalPredicate(pred, state)) {
                            continue;
                        }
                        if (subModel != null) {
                            activeModels.add(subModel);
                        }
                    }
                    return collectMultiPartVariants(
                        stateId, state, activeModels, isFluid, isCutoutPass, observedPass, metaFlags, depth);
                }
            }

            // 26.1.2 MultiPartModel.
            if (modern.clsMultiPartModel26 != null && modern.clsMultiPartModel26.isInstance(model)) {
                List<Object> activeModels = resolveMultiPartModels26(model, state);
                if (activeModels != null) {
                    return collectMultiPartVariants(
                        stateId, state, activeModels, isFluid, isCutoutPass, observedPass, metaFlags, depth);
                }
            }

            List<QuadEntry> quads = collectModelQuads(stateId, state, model, isFluid, isCutoutPass, observedPass);
            if (quads.isEmpty()) {
                return Collections.emptyList();
            }
            int cullMask = computeCullFaceMask(quads);
            return Collections.singletonList(VariantSpec.of(1, cullMask, quads));
        }

        private List<VariantSpec> collectWeightedEntries(
            int stateId,
            Object state,
            List<?> entries,
            boolean format26,
            boolean isFluid,
            boolean isCutoutPass,
            int[] observedPass,
            boolean[] metaFlags,
            int depth
        ) {
            if (entries.isEmpty()) {
                return null;
            }
            List<VariantSpec> out = new ArrayList<VariantSpec>(entries.size());
            for (int i = 0; i < entries.size(); i++) {
                Object entry = entries.get(i);
                if (entry == null) {
                    continue;
                }
                Object subModel = format26 ? extractWeightedData26(entry) : extractWeightedData(entry);
                int weight = format26 ? extractWeightedInt26(entry) : extractWeightedInt(entry);
                boolean[] subMeta = new boolean[2];
                List<VariantSpec> subVariants = collectModernVariants(
                    stateId, state, subModel, isFluid, isCutoutPass, observedPass, subMeta, depth + 1);
                if (subVariants.isEmpty()) {
                    out.add(VariantSpec.of(clampWeight(weight), 0, Collections.<QuadEntry>emptyList()));
                } else if (subMeta[1]) {
                    // Merge a deterministic multipart child into one alternative so the outer
                    // weighted choice keeps all parts of that alternative together.
                    int totalQuads = 0;
                    for (int j = 0; j < subVariants.size(); j++) {
                        int sqSize = subVariants.get(j).quads().size();
                        if (sqSize > U16_MAX - totalQuads) {
                            long overflowTotal = (long) totalQuads + (long) sqSize;
                            throw new IllegalArgumentException(
                                "Weighted multipart alternative quad count exceeds u16: "
                                    + overflowTotal + " (state " + stateId + ", limit " + U16_MAX + ")");
                        }
                        totalQuads += sqSize;
                    }
                    List<QuadEntry> merged = new ArrayList<QuadEntry>(totalQuads);
                    int cullMask = 0;
                    for (int j = 0; j < subVariants.size(); j++) {
                        VariantSpec sv = subVariants.get(j);
                        cullMask |= sv.cullFaceMask();
                        merged.addAll(sv.quads());
                    }
                    out.add(VariantSpec.of(clampWeight(weight), cullMask, merged));
                } else {
                    for (int j = 0; j < subVariants.size(); j++) {
                        VariantSpec sv = subVariants.get(j);
                        int combinedW = clampWeight((long) weight * Math.max(1, sv.weight()));
                        out.add(VariantSpec.of(combinedW, sv.cullFaceMask(), sv.quads()));
                    }
                }
            }
            if (out.size() > 1) {
                metaFlags[0] = true;
            }
            return out;
        }

        private List<Object> resolveMultiPartModels26(Object model, Object state) {
            if (modern.gMultiPartModels26 != null) {
                Object cached = invoke("MultiPartModel.models", modern.gMultiPartModels26, model);
                if (cached instanceof List) {
                    List<?> list = (List<?>) cached;
                    List<Object> out = new ArrayList<Object>(list.size());
                    for (int i = 0; i < list.size(); i++) {
                        Object item = list.get(i);
                        if (item != null) {
                            out.add(item);
                        }
                    }
                    return out;
                }
            }
            if (modern.gMultiPartShared26 == null) {
                return null;
            }
            Object shared = invoke("MultiPartModel.shared", modern.gMultiPartShared26, model);
            if (shared == null) {
                return null;
            }
            if (modern.mMultiPartSelectModels26 != null) {
                Object selected = invoke(
                    "MultiPartModel$SharedBakedState.selectModels", modern.mMultiPartSelectModels26, shared, state);
                if (selected instanceof List) {
                    List<?> list = (List<?>) selected;
                    List<Object> out = new ArrayList<Object>(list.size());
                    for (int i = 0; i < list.size(); i++) {
                        Object item = list.get(i);
                        if (item != null) {
                            out.add(item);
                        }
                    }
                    return out;
                }
            }
            if (modern.gMultiPartSharedSelectors26 != null) {
                Object raw = invoke(
                    "MultiPartModel$SharedBakedState.selectors", modern.gMultiPartSharedSelectors26, shared);
                if (raw instanceof List) {
                    List<?> selectors = (List<?>) raw;
                    List<Object> out = new ArrayList<Object>(selectors.size());
                    for (int i = 0; i < selectors.size(); i++) {
                        Object sel = selectors.get(i);
                        if (sel == null) {
                            continue;
                        }
                        Object pred = modern.mSelectorCondition26 != null
                            ? invoke("MultiPartModel$Selector.condition", modern.mSelectorCondition26, sel)
                            : null;
                        if (pred != null && !evalPredicate(pred, state)) {
                            continue;
                        }
                        Object sub = modern.mSelectorModel26 != null
                            ? invoke("MultiPartModel$Selector.model", modern.mSelectorModel26, sel)
                            : null;
                        if (sub != null) {
                            out.add(sub);
                        }
                    }
                    return out;
                }
            }
            return null;
        }

        // MMD2 v1 invariant: STATE_FLAG_MULTIPART emits every listed variant unconditionally
        // (no nested weighted group tag). When every active selector is deterministic, emit one
        // variant per active part with STATE_FLAG_MULTIPART for maximum part-level deduplication.
        // When any active selector is a weighted group, expand the Cartesian product across active
        // groups (bounded by MAX_MULTIPART_WEIGHTED_COMBINATIONS) into flat weighted variants with
        // STATE_FLAG_RANDOM_VARIANT so every weighted alternative is preserved for seeded selection.
        private List<VariantSpec> collectMultiPartVariants(
            int stateId,
            Object state,
            List<Object> activeModels,
            boolean isFluid,
            boolean isCutoutPass,
            int[] observedPass,
            boolean[] metaFlags,
            int depth
        ) {
            List<List<VariantSpec>> groups = new ArrayList<List<VariantSpec>>(activeModels.size());
            boolean hasWeightedGroup = false;
            for (int i = 0; i < activeModels.size(); i++) {
                Object subModel = activeModels.get(i);
                if (subModel == null) {
                    continue;
                }
                boolean[] subMeta = new boolean[2];
                List<VariantSpec> sub = collectModernVariants(
                    stateId, state, subModel, isFluid, isCutoutPass, observedPass, subMeta, depth + 1);
                if (sub.isEmpty()) {
                    continue;
                }
                if (subMeta[1]) {
                    for (int j = 0; j < sub.size(); j++) {
                        groups.add(Collections.singletonList(sub.get(j)));
                    }
                } else {
                    groups.add(sub);
                    if (sub.size() > 1) {
                        hasWeightedGroup = true;
                    }
                }
            }
            if (groups.isEmpty()) {
                metaFlags[1] = true;
                return Collections.emptyList();
            }
            if (!hasWeightedGroup) {
                metaFlags[1] = true;
                List<VariantSpec> out = new ArrayList<VariantSpec>(groups.size());
                for (int i = 0; i < groups.size(); i++) {
                    out.add(groups.get(i).get(0));
                }
                return out;
            }

            // Normalize each active group by its max weight before multiplying so large products
            // cannot overflow or saturate to U16_MAX, then quantize once at the end. Keep exact
            // integer products while the max product fits in [1, U16_MAX] to avoid rounding drift.
            List<WeightedCombo> combos = new ArrayList<WeightedCombo>();
            combos.add(new WeightedCombo(1, 1.0, 0, Collections.<QuadEntry>emptyList()));
            boolean exactFitsU16 = true;
            int exactMaxProduct = 1;
            boolean capped = false;
            List<int[]> keptMultiGroups = null;
            for (int gi = 0; gi < groups.size(); gi++) {
                List<VariantSpec> group = groups.get(gi);
                int maxKeep = group.size();
                if (group.size() > 1 && (long) combos.size() * group.size() > MAX_MULTIPART_WEIGHTED_COMBINATIONS) {
                    maxKeep = Math.max(1, MAX_MULTIPART_WEIGHTED_COMBINATIONS / combos.size());
                    capped = true;
                    group = topWeightedAlternatives(group, maxKeep);
                }
                int groupSize = group.size();
                int[] groupWeights = groupSize > 1 ? new int[groupSize] : null;
                int groupMaxW = 1;
                for (int ai = 0; ai < groupSize; ai++) {
                    int altW = Math.max(1, group.get(ai).weight());
                    if (groupWeights != null) {
                        groupWeights[ai] = altW;
                    }
                    if (altW > groupMaxW) {
                        groupMaxW = altW;
                    }
                }
                if (groupWeights != null) {
                    if (keptMultiGroups == null) {
                        keptMultiGroups = new ArrayList<int[]>(8);
                    }
                    keptMultiGroups.add(groupWeights);
                }
                if (exactFitsU16) {
                    if (exactMaxProduct > U16_MAX / groupMaxW) {
                        exactFitsU16 = false;
                    } else {
                        exactMaxProduct *= groupMaxW;
                    }
                }
                List<WeightedCombo> next = new ArrayList<WeightedCombo>(combos.size() * group.size());
                for (int ci = 0; ci < combos.size(); ci++) {
                    WeightedCombo base = combos.get(ci);
                    for (int ai = 0; ai < group.size(); ai++) {
                        VariantSpec alt = group.get(ai);
                        int altW = Math.max(1, alt.weight());
                        int combinedExact = exactFitsU16 ? (base.exactWeight * altW) : 0;
                        double normAlt = altW == groupMaxW ? 1.0 : ((double) altW / (double) groupMaxW);
                        double combinedNorm = base.normWeight * normAlt;
                        List<QuadEntry> altQuads = alt.quads();
                        List<QuadEntry> merged = new ArrayList<QuadEntry>(
                            Math.min(U16_MAX, base.quads.size() + altQuads.size()));
                        merged.addAll(base.quads);
                        int room = U16_MAX - merged.size();
                        if (altQuads.size() > room) {
                            capped = true;
                        }
                        int take = Math.min(room, altQuads.size());
                        for (int qi = 0; qi < take; qi++) {
                            merged.add(altQuads.get(qi));
                        }
                        next.add(new WeightedCombo(
                            combinedExact, combinedNorm, base.cullMask | alt.cullFaceMask(), merged));
                    }
                }
                combos = next;
            }
            if (capped) {
                cappedMultipartStates++;
                if (diag != null) {
                    diag.warn(
                        "MMDL2_MULTIPART_COMBINATIONS_CAPPED",
                        "state=" + stateId + " nested weighted multipart expanded past "
                            + MAX_MULTIPART_WEIGHTED_COMBINATIONS + " combinations or 65535 quads"
                    );
                }
            }
            double maxNorm = 0.0;
            if (!exactFitsU16) {
                for (int i = 0; i < combos.size(); i++) {
                    double nw = combos.get(i).normWeight;
                    if (Double.isFinite(nw) && nw > maxNorm) {
                        maxNorm = nw;
                    }
                }
            }
            List<VariantSpec> out = new ArrayList<VariantSpec>(combos.size());
            BigInteger exactMaxBig = null;
            for (int i = 0; i < combos.size(); i++) {
                WeightedCombo c = combos.get(i);
                int w;
                if (exactFitsU16) {
                    w = clampWeight(c.exactWeight);
                } else {
                    w = quantizeNormalizedWeight(c.normWeight, maxNorm);
                    if (keptMultiGroups != null
                            && maxNorm > 0.0 && Double.isFinite(maxNorm)
                            && c.normWeight > 0.0 && Double.isFinite(c.normWeight)
                            && c.normWeight < maxNorm) {
                        double scaled = (c.normWeight / maxNorm) * U16_MAX_D;
                        double floorD = Math.floor(scaled);
                        if (Double.isFinite(scaled) && Math.abs(scaled - floorD - 0.5) < HALF_TIE_EPS) {
                            if (exactMaxBig == null) {
                                exactMaxBig = computeMaxWeightProduct(keptMultiGroups);
                            }
                            BigInteger prod = computeComboWeightProduct(keptMultiGroups, i);
                            w = resolveExactHalfTie(prod, exactMaxBig, (long) floorD);
                        }
                    }
                }
                out.add(VariantSpec.of(w, c.cullMask, c.quads));
            }
            if (out.size() > 1) {
                metaFlags[0] = true;
            }
            metaFlags[1] = false;
            return out;
        }

        private List<QuadEntry> collectModelQuads(
            int stateId,
            Object state,
            Object model,
            boolean isFluid,
            boolean isCutoutPass,
            int[] observedPass
        ) {
            boolean useLegacy21 = modern.mGetQuads != null
                && (modern.clsBakedModel == null || modern.clsBakedModel.isInstance(model));
            if (useLegacy21) {
                Object rng = createRandom();
                List<QuadEntry> out = new ArrayList<QuadEntry>();
                for (int face = 0; face <= FACE_COUNT; face++) {
                    Object dir = face < FACE_COUNT ? modern.directions[face] : null;
                    if (face < FACE_COUNT && dir == null) {
                        continue;
                    }
                    if (rng != null && modern.mRandomSetSeed != null) {
                        invoke("RandomSource.setSeed", modern.mRandomSetSeed, rng, Long.valueOf(DEFAULT_MODEL_SEED));
                    }
                    Object rawQuads = invoke("BakedModel.getQuads", modern.mGetQuads, model, state, dir, rng);
                    appendConvertedQuads(rawQuads, stateId, state, face, isFluid, isCutoutPass, observedPass, out);
                }
                return out;
            }
            if (modern.mStateModelPartGetQuads != null) {
                List<Object> parts = new ArrayList<Object>();
                if (modern.clsBlockStateModelPart != null && modern.clsBlockStateModelPart.isInstance(model)) {
                    parts.add(model);
                } else if (modern.mStateModelCollectParts != null) {
                    Object rng = createRandom();
                    if (rng != null && modern.mRandomSetSeed != null) {
                        invoke("RandomSource.setSeed", modern.mRandomSetSeed, rng, Long.valueOf(DEFAULT_MODEL_SEED));
                    }
                    invoke("BlockStateModel.collectParts", modern.mStateModelCollectParts, model, rng, parts);
                } else {
                    return Collections.emptyList();
                }
                List<QuadEntry> out = new ArrayList<QuadEntry>();
                for (int pi = 0; pi < parts.size(); pi++) {
                    Object part = parts.get(pi);
                    if (part == null) {
                        continue;
                    }
                    for (int face = 0; face <= FACE_COUNT; face++) {
                        Object dir = face < FACE_COUNT ? modern.directions[face] : null;
                        if (face < FACE_COUNT && dir == null) {
                            continue;
                        }
                        Object rawQuads = invoke(
                            "BlockStateModelPart.getQuads", modern.mStateModelPartGetQuads, part, dir);
                        appendConvertedQuads(
                            rawQuads, stateId, state, face, isFluid, isCutoutPass, observedPass, out);
                    }
                }
                return out;
            }
            return Collections.emptyList();
        }

        private void appendConvertedQuads(
            Object rawQuads,
            int stateId,
            Object state,
            int face,
            boolean isFluid,
            boolean isCutoutPass,
            int[] observedPass,
            List<QuadEntry> out
        ) {
            if (!(rawQuads instanceof List)) {
                return;
            }
            List<?> quadList = (List<?>) rawQuads;
            int cullFace = face < FACE_COUNT ? face : FACE_NONE;
            for (int i = 0; i < quadList.size(); i++) {
                Object bq = quadList.get(i);
                if (bq == null) {
                    continue;
                }
                QuadEntry converted = convertBakedQuad(
                    stateId, state, bq, cullFace, isFluid, isCutoutPass, observedPass);
                if (converted != null) {
                    out.add(converted);
                }
            }
        }

        private QuadEntry convertBakedQuad(
            int stateId,
            Object state,
            Object bq,
            int cullFace,
            boolean isFluid,
            boolean isCutoutPass,
            int[] observedPass
        ) {
            boolean isRecordQuad26 = modern.hasRecordQuadBindings26()
                && ((modern.clsBakedQuad26 != null && modern.clsBakedQuad26.isInstance(bq))
                    || (modern.mQuadGetVertices == null && modern.gQuadVertices == null));
            if (isRecordQuad26) {
                return convertBakedQuad26(stateId, state, bq, cullFace, isFluid, isCutoutPass, observedPass);
            }
            Object rawVerts = modern.mQuadGetVertices != null
                ? invoke("BakedQuad.getVertices", modern.mQuadGetVertices, bq)
                : (modern.gQuadVertices != null ? invoke("BakedQuad.vertices", modern.gQuadVertices, bq) : null);
            if (!(rawVerts instanceof int[])) {
                return null;
            }
            int[] verts = (int[]) rawVerts;
            if (verts.length != BAKED_QUAD_INTS) {
                recordDiag("MMDL2_BAD_QUAD_LEN", "state=" + stateId + " vertices.length=" + verts.length);
                return null;
            }
            int tintIndex = -1;
            if (modern.mQuadGetTintIndex != null) {
                Object r = invoke("BakedQuad.getTintIndex", modern.mQuadGetTintIndex, bq);
                if (r instanceof Number) {
                    tintIndex = ((Number) r).intValue();
                }
            } else if (modern.gQuadTintIndex != null) {
                Object r = invoke("BakedQuad.tintIndex", modern.gQuadTintIndex, bq);
                if (r instanceof Number) {
                    tintIndex = ((Number) r).intValue();
                }
            }
            boolean shade = true;
            if (modern.mQuadIsShade != null) {
                Object r = invoke("BakedQuad.isShade", modern.mQuadIsShade, bq);
                if (r instanceof Boolean) {
                    shade = ((Boolean) r).booleanValue();
                }
            } else if (modern.gQuadShade != null) {
                Object r = invoke("BakedQuad.shade", modern.gQuadShade, bq);
                if (r instanceof Boolean) {
                    shade = ((Boolean) r).booleanValue();
                }
            }
            int spriteFlags = isCutoutPass ? SPRITE_FLAG_CUTOUT : 0;
            Object sprite = modern.mQuadGetSprite != null
                ? invoke("BakedQuad.getSprite", modern.mQuadGetSprite, bq)
                : (modern.gQuadSprite != null ? invoke("BakedQuad.sprite", modern.gQuadSprite, bq) : null);
            if (sprite != null && isSpriteAnimated(sprite)) {
                spriteFlags |= SPRITE_FLAG_ANIMATED;
            }
            int tintChannel = tintResolver.resolve(stateId, state, tintIndex, isFluid);
            if (tintChannel < 0 || tintChannel > MAX_TINT_CHANNEL) {
                recordDiag("MMDL2_BAD_TINT", "state=" + stateId + " tintChannel=" + tintChannel);
                tintChannel = TINT_NONE;
            }
            try {
                return unpackBakedQuad32(verts, cullFace, tintChannel, shade, spriteFlags);
            } catch (IllegalArgumentException e) {
                recordDiag("MMDL2_BAD_QUAD", "state=" + stateId + ": " + e.getMessage());
                return null;
            }
        }

        private QuadEntry convertBakedQuad26(
            int stateId,
            Object state,
            Object bq,
            int cullFace,
            boolean isFluid,
            boolean isCutoutPass,
            int[] observedPass
        ) {
            float[] px = new float[VERTS_PER_QUAD];
            float[] py = new float[VERTS_PER_QUAD];
            float[] pz = new float[VERTS_PER_QUAD];
            float[] pu = new float[VERTS_PER_QUAD];
            float[] pv = new float[VERTS_PER_QUAD];
            for (int i = 0; i < VERTS_PER_QUAD; i++) {
                Integer idx = Integer.valueOf(i);
                Object pos = invoke("BakedQuad.position", modern.mQuad26Position, bq, idx);
                Object uvObj = invoke("BakedQuad.packedUV", modern.mQuad26PackedUv, bq, idx);
                if (pos == null || !(uvObj instanceof Number)) {
                    recordDiag("MMDL2_BAD_QUAD", "state=" + stateId + " missing record vertex " + i);
                    return null;
                }
                Object rx = invoke("Vector3fc.x", modern.mVec3fcX, pos);
                Object ry = invoke("Vector3fc.y", modern.mVec3fcY, pos);
                Object rz = invoke("Vector3fc.z", modern.mVec3fcZ, pos);
                if (!(rx instanceof Number) || !(ry instanceof Number) || !(rz instanceof Number)) {
                    recordDiag("MMDL2_BAD_QUAD", "state=" + stateId + " invalid Vector3fc at vertex " + i);
                    return null;
                }
                long uvBits = ((Number) uvObj).longValue();
                px[i] = ((Number) rx).floatValue();
                py[i] = ((Number) ry).floatValue();
                pz[i] = ((Number) rz).floatValue();
                // Verified against 26.1.2 net.minecraft.client.model.geom.builders.UVPair: unpackU (>>> 32), unpackV (low 32-bit word).
                pu[i] = Float.intBitsToFloat((int) (uvBits >>> 32));
                pv[i] = Float.intBitsToFloat((int) uvBits);
            }
            int tintIndex = -1;
            boolean shade = true;
            Object sprite = null;
            int matFlags = 0;
            int quadPass = -1;
            if (modern.mQuad26MaterialInfo != null) {
                Object matInfo = invoke("BakedQuad.materialInfo", modern.mQuad26MaterialInfo, bq);
                if (matInfo != null) {
                    if (modern.mMat26TintIndex != null) {
                        Object r = invoke("BakedQuad$MaterialInfo.tintIndex", modern.mMat26TintIndex, matInfo);
                        if (r instanceof Number) {
                            tintIndex = ((Number) r).intValue();
                        }
                    }
                    if (modern.mMat26Shade != null) {
                        Object r = invoke("BakedQuad$MaterialInfo.shade", modern.mMat26Shade, matInfo);
                        if (r instanceof Boolean) {
                            shade = ((Boolean) r).booleanValue();
                        }
                    }
                    if (modern.mMat26Sprite != null) {
                        sprite = invoke("BakedQuad$MaterialInfo.sprite", modern.mMat26Sprite, matInfo);
                    }
                    if (modern.mMat26Flags != null) {
                        Object r = invoke("BakedQuad$MaterialInfo.flags", modern.mMat26Flags, matInfo);
                        if (r instanceof Number) {
                            matFlags = ((Number) r).intValue();
                        }
                    }
                    if (modern.mMat26Layer != null) {
                        Object layer = invoke("BakedQuad$MaterialInfo.layer", modern.mMat26Layer, matInfo);
                        if (layer != null) {
                            String name = (layer instanceof Enum)
                                ? ((Enum<?>) layer).name()
                                : layer.toString();
                            quadPass = classifyRenderPassOrUnknown(name);
                            if (quadPass >= 0 && observedPass != null && observedPass.length > 0) {
                                if (observedPass[0] < 0 || quadPass > observedPass[0]) {
                                    observedPass[0] = quadPass;
                                }
                            }
                        }
                    }
                }
            }
            int spriteFlags = (isCutoutPass || quadPass == PASS_CUTOUT || quadPass == PASS_CUTOUT_MIPPED)
                ? SPRITE_FLAG_CUTOUT
                : 0;
            if ((matFlags & BAKED_QUAD_26_FLAG_ANIMATED) != 0 || (sprite != null && isSpriteAnimated(sprite))) {
                spriteFlags |= SPRITE_FLAG_ANIMATED;
            }
            int tintChannel = tintResolver.resolve(stateId, state, tintIndex, isFluid);
            if (tintChannel < 0 || tintChannel > MAX_TINT_CHANNEL) {
                recordDiag("MMDL2_BAD_TINT", "state=" + stateId + " tintChannel=" + tintChannel);
                tintChannel = TINT_NONE;
            }
            try {
                for (int i = 0; i < VERTS_PER_QUAD; i++) {
                    checkFinite("v" + i + ".x", px[i]);
                    checkFinite("v" + i + ".y", py[i]);
                    checkFinite("v" + i + ".z", pz[i]);
                    checkFinite("v" + i + ".u", pu[i]);
                    checkFinite("v" + i + ".v", pv[i]);
                }
                byte[] fn = computeFaceNormal(px, py, pz);
                QuadVertex[] qVerts = new QuadVertex[VERTS_PER_QUAD];
                for (int i = 0; i < VERTS_PER_QUAD; i++) {
                    qVerts[i] = QuadVertex.ofQuantized(
                        quantizePos(clampVanillaPos(px[i])),
                        quantizePos(clampVanillaPos(py[i])),
                        quantizePos(clampVanillaPos(pz[i])),
                        quantizeUv(pu[i]),
                        quantizeUv(pv[i]),
                        fn[0],
                        fn[1],
                        fn[2]
                    );
                }
                return QuadEntry.of(qVerts, cullFace, tintChannel, shade, spriteFlags);
            } catch (IllegalArgumentException e) {
                recordDiag("MMDL2_BAD_QUAD", "state=" + stateId + ": " + e.getMessage());
                return null;
            }
        }

        private boolean isSpriteAnimated(Object sprite) {
            if (modern.mSpriteIsAnimated != null) {
                Object r = invoke("TextureAtlasSprite.isAnimated", modern.mSpriteIsAnimated, sprite);
                if (r instanceof Boolean) {
                    return ((Boolean) r).booleanValue();
                }
            }
            if (modern.mSpriteContents != null) {
                Object contents = invoke("TextureAtlasSprite.contents", modern.mSpriteContents, sprite);
                if (contents != null) {
                    if (modern.mContentsIsAnimated != null) {
                        Object r = invoke("SpriteContents.isAnimated", modern.mContentsIsAnimated, contents);
                        if (r instanceof Boolean) {
                            return ((Boolean) r).booleanValue();
                        }
                    }
                    if (modern.gContentsAnimatedTexture != null) {
                        Object anim = invoke("SpriteContents.animatedTexture", modern.gContentsAnimatedTexture, contents);
                        return anim != null;
                    }
                }
            }
            return false;
        }

        int appliedFancyLeaves(int probedFancy) {
            if (fancyLeavesOverride >= 0 && !legacy17 && !useModelSet26
                && modern != null && modern.mGetChunkRenderType != null && leavesBlockClass != null) {
                return fancyLeavesOverride;
            }
            return probedFancy;
        }

        private int resolveModernRenderPass(Object state) {
            if (modern.mGetChunkRenderType == null) {
                return PASS_SOLID;
            }
            if (fancyLeavesOverride >= 0 && leavesBlockClass != null && modern.mStateGetBlock != null) {
                Object block = invoke("BlockState.getBlock", modern.mStateGetBlock, state);
                if (block != null && leavesBlockClass.isInstance(block)) {
                    return fancyLeavesOverride != 0 ? PASS_CUTOUT_MIPPED : PASS_SOLID;
                }
            }
            Object rt = invoke("ItemBlockRenderTypes.getChunkRenderType", modern.mGetChunkRenderType, state);
            if (rt == null) {
                return PASS_SOLID;
            }
            if (rt == modern.rtSolid) {
                return PASS_SOLID;
            }
            if (rt == modern.rtCutoutMipped) {
                return PASS_CUTOUT_MIPPED;
            }
            if (rt == modern.rtCutout) {
                return PASS_CUTOUT;
            }
            if (rt == modern.rtTranslucent) {
                return PASS_TRANSLUCENT;
            }
            if (modern.rtSolid != null && rt.equals(modern.rtSolid)) {
                return PASS_SOLID;
            }
            if (modern.rtCutoutMipped != null && rt.equals(modern.rtCutoutMipped)) {
                return PASS_CUTOUT_MIPPED;
            }
            if (modern.rtCutout != null && rt.equals(modern.rtCutout)) {
                return PASS_CUTOUT;
            }
            if (modern.rtTranslucent != null && rt.equals(modern.rtTranslucent)) {
                return PASS_TRANSLUCENT;
            }
            if (modern.gRenderShardName != null) {
                Object n = invoke("RenderStateShard.name", modern.gRenderShardName, rt);
                if (n instanceof String) {
                    int p = classifyRenderPassOrUnknown((String) n);
                    if (p >= 0) {
                        return p;
                    }
                }
            }
            return classifyRenderPass(rt.toString());
        }

        private boolean resolveModernCanOcclude(Object state) {
            if (modern.mCanOcclude == null) {
                return false;
            }
            Object r = invoke("BlockState.canOcclude", modern.mCanOcclude, state);
            return (r instanceof Boolean) && ((Boolean) r).booleanValue();
        }

        private boolean resolveModernOccludesLight(Object state) {
            if (modern.mGetShadeBrightness != null && modern.emptyBlockGetter != null && modern.blockPosZero != null) {
                Object r = invoke("BlockState.getShadeBrightness", modern.mGetShadeBrightness,
                    state, modern.emptyBlockGetter, modern.blockPosZero);
                return (r instanceof Number) && ((Number) r).floatValue() < 0.5f;
            }
            if (leavesBlockClass != null && modern.mStateGetBlock != null) {
                Object block = invoke("BlockState.getBlock", modern.mStateGetBlock, state);
                return block != null && leavesBlockClass.isInstance(block);
            }
            return false;
        }

        private boolean resolveModernIsFluid(Object state) {
            if (modern.mGetFluidState == null || modern.mFluidIsEmpty == null) {
                return false;
            }
            Object fs = invoke("BlockState.getFluidState", modern.mGetFluidState, state);
            if (fs == null) {
                return false;
            }
            Object empty = invoke("FluidState.isEmpty", modern.mFluidIsEmpty, fs);
            return (empty instanceof Boolean) && !((Boolean) empty).booleanValue();
        }

        private int resolveModernOffsetFlag(Object state) {
            Object offsetType = null;
            if (modern.mStateGetOffsetType != null) {
                offsetType = invoke("BlockState.getOffsetType", modern.mStateGetOffsetType, state);
            } else if (modern.mBlockGetOffsetType != null && modern.mStateGetBlock != null) {
                Object block = invoke("BlockState.getBlock", modern.mStateGetBlock, state);
                if (block != null) {
                    offsetType = invoke("Block.getOffsetType", modern.mBlockGetOffsetType, block);
                }
            }
            if (offsetType == null) {
                return 0;
            }
            if (offsetType == modern.offsetXyz) {
                return STATE_FLAG_OFFSET_XYZ;
            }
            if (offsetType == modern.offsetXz) {
                return STATE_FLAG_OFFSET_XZ;
            }
            String name = (offsetType instanceof Enum)
                ? ((Enum<?>) offsetType).name()
                : offsetType.toString();
            if ("XYZ".equalsIgnoreCase(name)) {
                return STATE_FLAG_OFFSET_XYZ;
            }
            if ("XZ".equalsIgnoreCase(name)) {
                return STATE_FLAG_OFFSET_XZ;
            }
            return 0;
        }

        private Object extractWeightedData(Object wrapper) {
            if (modern.mWeightedGetData != null) {
                return invoke("WeightedEntry$Wrapper.getData", modern.mWeightedGetData, wrapper);
            }
            if (modern.gWeightedData != null) {
                return invoke("WeightedEntry$Wrapper.data", modern.gWeightedData, wrapper);
            }
            return null;
        }

        private int extractWeightedInt(Object wrapper) {
            Object wObj = null;
            if (modern.mWeightedGetWeight != null) {
                wObj = invoke("WeightedEntry$Wrapper.getWeight", modern.mWeightedGetWeight, wrapper);
            } else if (modern.gWeightedWeight != null) {
                wObj = invoke("WeightedEntry$Wrapper.weight", modern.gWeightedWeight, wrapper);
            }
            if (wObj instanceof Number) {
                return ((Number) wObj).intValue();
            }
            if (wObj != null && modern.mWeightAsInt != null) {
                Object v = invoke("Weight.asInt", modern.mWeightAsInt, wObj);
                if (v instanceof Number) {
                    return ((Number) v).intValue();
                }
            }
            if (wObj != null && modern.gWeightValue != null) {
                Object v = invoke("Weight.value", modern.gWeightValue, wObj);
                if (v instanceof Number) {
                    return ((Number) v).intValue();
                }
            }
            return 1;
        }

        private List<?> unwrapWeightedList26(Object wList) {
            if (wList == null) {
                return null;
            }
            if (wList instanceof List) {
                return (List<?>) wList;
            }
            if (modern.mWeightedListUnwrap26 != null) {
                Object r = invoke("WeightedList.unwrap", modern.mWeightedListUnwrap26, wList);
                if (r instanceof List) {
                    return (List<?>) r;
                }
            }
            if (modern.gWeightedListItems26 != null) {
                Object r = invoke("WeightedList.items", modern.gWeightedListItems26, wList);
                if (r instanceof List) {
                    return (List<?>) r;
                }
            }
            return null;
        }

        private Object extractWeightedData26(Object entry) {
            if (modern.mWeightedValue26 != null) {
                return invoke("Weighted.value", modern.mWeightedValue26, entry);
            }
            if (modern.gWeightedValue26 != null) {
                return invoke("Weighted.value", modern.gWeightedValue26, entry);
            }
            return extractWeightedData(entry);
        }

        private int extractWeightedInt26(Object entry) {
            if (modern.mWeightedWeight26 != null) {
                Object r = invoke("Weighted.weight", modern.mWeightedWeight26, entry);
                if (r instanceof Number) {
                    return ((Number) r).intValue();
                }
            }
            if (modern.gWeightedWeight26 != null) {
                Object r = invoke("Weighted.weight", modern.gWeightedWeight26, entry);
                if (r instanceof Number) {
                    return ((Number) r).intValue();
                }
            }
            return extractWeightedInt(entry);
        }

        private static final class WeightedCombo {
            final int exactWeight;
            final double normWeight;
            final int cullMask;
            final List<QuadEntry> quads;

            WeightedCombo(int exactWeight, double normWeight, int cullMask, List<QuadEntry> quads) {
                this.exactWeight = exactWeight;
                this.normWeight = normWeight;
                this.cullMask = cullMask;
                this.quads = quads;
            }
        }

        private static List<VariantSpec> topWeightedAlternatives(List<VariantSpec> group, int keep) {
            int n = group.size();
            boolean[] picked = new boolean[n];
            List<VariantSpec> out = new ArrayList<VariantSpec>(keep);
            for (int k = 0; k < keep; k++) {
                int bestIdx = -1;
                int bestW = -1;
                for (int i = 0; i < n; i++) {
                    if (!picked[i] && group.get(i).weight() > bestW) {
                        bestW = group.get(i).weight();
                        bestIdx = i;
                    }
                }
                if (bestIdx < 0) {
                    break;
                }
                picked[bestIdx] = true;
                out.add(group.get(bestIdx));
            }
            return out;
        }

        // Quantizes a normalized combination weight relative to maxWeight into [1, U16_MAX].
        // Package-private for unit tests; zero, negative, and non-finite inputs clamp to 1.
        static int quantizeNormalizedWeight(double weight, double maxWeight) {
            if (!(maxWeight > 0.0) || !Double.isFinite(maxWeight)
                || !(weight > 0.0) || !Double.isFinite(weight)) {
                return 1;
            }
            if (weight >= maxWeight) {
                return U16_MAX;
            }
            double ratio = weight / maxWeight;
            if (!(ratio > 0.0) || !Double.isFinite(ratio)) {
                return 1;
            }
            return clampWeight(Math.round(ratio * U16_MAX_D));
        }

        // Resolves a near-half tie for (product * U16_MAX) / maxProduct using exact BigInteger math.
        // Rounds half up: 2 * product * U16_MAX >= (2 * floor + 1) * maxProduct -> floor + 1.
        // Package-private for unit tests.
        static int resolveExactHalfTie(BigInteger product, BigInteger maxProduct, long floor) {
            BigInteger lhs = product.multiply(BIG_U16_MAX).shiftLeft(1);
            BigInteger rhs = maxProduct.multiply(BigInteger.valueOf(floor * 2L + 1L));
            return clampWeight(lhs.compareTo(rhs) >= 0 ? floor + 1L : floor);
        }

        private static BigInteger computeMaxWeightProduct(List<int[]> keptMultiGroups) {
            BigInteger maxProd = BigInteger.ONE;
            for (int k = 0; k < keptMultiGroups.size(); k++) {
                int[] gw = keptMultiGroups.get(k);
                int gMax = 1;
                for (int ai = 0; ai < gw.length; ai++) {
                    if (gw[ai] > gMax) {
                        gMax = gw[ai];
                    }
                }
                maxProd = maxProd.multiply(BigInteger.valueOf(gMax));
            }
            return maxProd;
        }

        private static BigInteger computeComboWeightProduct(List<int[]> keptMultiGroups, int comboIndex) {
            BigInteger prod = BigInteger.ONE;
            int rem = comboIndex;
            for (int k = keptMultiGroups.size() - 1; k >= 0; k--) {
                int[] gw = keptMultiGroups.get(k);
                int ai = rem % gw.length;
                rem /= gw.length;
                prod = prod.multiply(BigInteger.valueOf(gw[ai]));
            }
            return prod;
        }

        private static List<String> computeMissingModernBindings(ModernHandles m, boolean is26) {
            List<String> missing = new ArrayList<String>();
            if (m == null) {
                missing.add("ModernHandles");
                return missing;
            }
            boolean hasAnyDir = false;
            for (int i = 0; i < FACE_COUNT; i++) {
                if (m.directions[i] != null) {
                    hasAnyDir = true;
                    break;
                }
            }
            if (!hasAnyDir) {
                missing.add("Direction.from3DDataValue");
            }
            if (m.mGetBlockModel == null && m.mStateModelSetGet == null) {
                missing.add("BlockModelShaper.getBlockModel / BlockStateModelSet.get");
                if (m.mGetQuads == null && (m.mStateModelCollectParts == null || m.mStateModelPartGetQuads == null)) {
                    missing.add("BakedModel.getQuads / BlockStateModel.collectParts+BlockStateModelPart.getQuads");
                }
                if (m.mQuadGetVertices == null && m.gQuadVertices == null && !m.hasRecordQuadBindings26()) {
                    missing.add("BakedQuad vertex accessors");
                }
                return missing;
            }
            if (is26) {
                if (m.mStateModelCollectParts == null) {
                    missing.add("BlockStateModel.collectParts");
                }
                if (m.mStateModelPartGetQuads == null) {
                    missing.add("BlockStateModelPart.getQuads");
                }
                if (m.mQuad26Position == null) {
                    missing.add("geometry.BakedQuad.position(int)");
                }
                if (m.mQuad26PackedUv == null) {
                    missing.add("geometry.BakedQuad.packedUV(int)");
                }
                if (m.mQuad26MaterialInfo == null) {
                    missing.add("geometry.BakedQuad.materialInfo()");
                }
                if (m.mVec3fcX == null || m.mVec3fcY == null || m.mVec3fcZ == null) {
                    missing.add("org.joml.Vector3fc.x/y/z");
                }
            } else {
                if (m.mGetQuads == null) {
                    missing.add("BakedModel.getQuads");
                }
                if (m.mQuadGetVertices == null && m.gQuadVertices == null) {
                    missing.add("BakedQuad.getVertices/vertices");
                }
            }
            return missing;
        }

        private static List<String> computeMissingLegacyBindings(LegacyHandles l) {
            List<String> missing = new ArrayList<String>();
            if (l == null) {
                missing.add("LegacyHandles");
                return missing;
            }
            if (l.mBlockGetIcon == null) {
                missing.add("Block.getIcon");
            }
            if (l.mIconMinU == null || l.mIconMaxU == null || l.mIconMinV == null || l.mIconMaxV == null) {
                missing.add("IIcon.getMinU/getMaxU/getMinV/getMaxV");
            }
            return missing;
        }

        private static String joinComma(List<String> items) {
            StringBuilder sb = new StringBuilder();
            for (int i = 0; i < items.size(); i++) {
                if (i > 0) {
                    sb.append(", ");
                }
                sb.append(items.get(i));
            }
            return sb.toString();
        }

        private Object extractSelectorPredicate(Object selector) {
            if (selector instanceof Map.Entry) {
                return ((Map.Entry<?, ?>) selector).getKey();
            }
            if (modern.mPairGetLeft != null && modern.clsPair != null && modern.clsPair.isInstance(selector)) {
                return invoke("Pair.getLeft", modern.mPairGetLeft, selector);
            }
            return null;
        }

        private Object extractSelectorModel(Object selector) {
            if (selector instanceof Map.Entry) {
                return ((Map.Entry<?, ?>) selector).getValue();
            }
            if (modern.mPairGetRight != null && modern.clsPair != null && modern.clsPair.isInstance(selector)) {
                return invoke("Pair.getRight", modern.mPairGetRight, selector);
            }
            return null;
        }

        @SuppressWarnings("unchecked")
        private boolean evalPredicate(Object pred, Object state) {
            if (pred instanceof Predicate) {
                try {
                    return ((Predicate<Object>) pred).test(state);
                } catch (RuntimeException e) {
                    recordDiag("MMDL2_PRED_ERR", "MultiPart predicate failed: " + e);
                    return false;
                }
            }
            return false;
        }

        private Object createRandom() {
            if (modern.mRandomCreateSeeded != null) {
                return invoke("RandomSource.create(long)", modern.mRandomCreateSeeded, Long.valueOf(DEFAULT_MODEL_SEED));
            }
            if (modern.mRandomCreate != null) {
                return invoke("RandomSource.create()", modern.mRandomCreate);
            }
            return null;
        }

        private BiomeColorEntry exportModernBiome(Object biome) {
            int grass = DEFAULT_BIOME_COLOR_ABGR8;
            int foliage = DEFAULT_BIOME_COLOR_ABGR8;
            int water = DEFAULT_BIOME_COLOR_ABGR8;
            if (modern.mBiomeGrassColor != null) {
                Object r = invoke("Biome.getGrassColor", modern.mBiomeGrassColor, biome, Double.valueOf(0.0), Double.valueOf(0.0));
                if (r instanceof Number) {
                    grass = rgbToAbgr8(((Number) r).intValue());
                }
            }
            if (modern.mBiomeFoliageColor != null) {
                Object r = invoke("Biome.getFoliageColor", modern.mBiomeFoliageColor, biome);
                if (r instanceof Number) {
                    foliage = rgbToAbgr8(((Number) r).intValue());
                }
            }
            if (modern.mBiomeWaterColor != null) {
                Object r = invoke("Biome.getWaterColor", modern.mBiomeWaterColor, biome);
                if (r instanceof Number) {
                    water = rgbToAbgr8(((Number) r).intValue());
                }
            } else if (modern.mBiomeSpecialEffects != null && modern.mEffectsWaterColor != null) {
                Object fx = invoke("Biome.getSpecialEffects", modern.mBiomeSpecialEffects, biome);
                if (fx != null) {
                    Object r = invoke("BiomeSpecialEffects.getWaterColor", modern.mEffectsWaterColor, fx);
                    if (r instanceof Number) {
                        water = rgbToAbgr8(((Number) r).intValue());
                    }
                }
            }
            return new BiomeColorEntry(grass, foliage, water);
        }

        private StateSpec exportLegacyState(int stateId) {
            LegacyBlockEntry entry = legacyEntries.get(stateId);
            if (entry == null || entry.block() == null || legacy.mBlockGetIcon == null) {
                return StateSpec.empty();
            }
            Object block = entry.block();
            int meta = entry.meta();
            int legacyRenderType = 0;
            if (legacy.mBlockGetRenderType != null) {
                Object rt = invoke("Block.getRenderType", legacy.mBlockGetRenderType, block);
                if (rt instanceof Number) {
                    legacyRenderType = ((Number) rt).intValue();
                }
            }
            if (legacyRenderType == LEGACY_RENDER_INVISIBLE) {
                return StateSpec.empty();
            }
            boolean opaque = true;
            if (legacy.mBlockIsOpaqueCube != null) {
                Object r = invoke("Block.isOpaqueCube", legacy.mBlockIsOpaqueCube, block);
                if (r instanceof Boolean) {
                    opaque = ((Boolean) r).booleanValue();
                }
            }
            boolean normal = true;
            if (legacy.mBlockRenderAsNormal != null) {
                Object r = invoke("Block.renderAsNormalBlock", legacy.mBlockRenderAsNormal, block);
                if (r instanceof Boolean) {
                    normal = ((Boolean) r).booleanValue();
                }
            }
            int passIdx = 0;
            if (legacy.mBlockGetRenderBlockPass != null) {
                Object r = invoke("Block.getRenderBlockPass", legacy.mBlockGetRenderBlockPass, block);
                if (r instanceof Number) {
                    passIdx = ((Number) r).intValue();
                }
            }
            boolean isFluid = legacyRenderType == LEGACY_RENDER_FLUID;
            int renderPass = passIdx >= 1 ? PASS_TRANSLUCENT : (opaque ? PASS_SOLID : PASS_CUTOUT_MIPPED);
            int spriteFlags = renderPass == PASS_CUTOUT_MIPPED ? SPRITE_FLAG_CUTOUT : 0;

            List<QuadEntry> quads = new ArrayList<QuadEntry>(FACE_COUNT);
            for (int side = 0; side < FACE_COUNT; side++) {
                Object icon = invoke("Block.getIcon", legacy.mBlockGetIcon, block, Integer.valueOf(side), Integer.valueOf(meta));
                if (icon == null) {
                    continue;
                }
                float u0 = readIconFloat("IIcon.getMinU", legacy.mIconMinU, icon, 0.0f);
                float u1 = readIconFloat("IIcon.getMaxU", legacy.mIconMaxU, icon, 1.0f);
                float v0 = readIconFloat("IIcon.getMinV", legacy.mIconMinV, icon, 0.0f);
                float v1 = readIconFloat("IIcon.getMaxV", legacy.mIconMaxV, icon, 1.0f);
                try {
                    quads.add(buildCubeFaceQuad(side, u0, v0, u1, v1, isFluid ? TINT_WATER : TINT_NONE, true, spriteFlags));
                } catch (IllegalArgumentException e) {
                    recordDiag("MMDL2_LEGACY_ICON", "state=" + stateId + " side=" + side + ": " + e.getMessage());
                }
            }
            if (quads.isEmpty()) {
                return StateSpec.empty();
            }
            int flags = isFluid ? STATE_FLAG_FLUID : 0;
            int cullMask = computeCullFaceMask(quads);
            if (opaque && normal && !isFluid && renderPass == PASS_SOLID
                && computeOccludingFaceMask(quads) == CULL_MASK_ALL) {
                flags |= STATE_FLAG_OPAQUE_FULL;
            }
            List<VariantSpec> variants = Collections.singletonList(VariantSpec.of(1, cullMask, quads));
            int fastCubeId = fastCubeResolver != null
                ? fastCubeResolver.resolve(stateId, block, renderPass, flags, variants)
                : NO_FAST_CUBE;
            return StateSpec.of(renderPass, flags, fastCubeId, variants);
        }

        private float readIconFloat(String tag, MethodHandle mh, Object icon, float fallback) {
            if (mh == null) {
                return fallback;
            }
            Object r = invoke(tag, mh, icon);
            return r instanceof Number ? ((Number) r).floatValue() : fallback;
        }

        private BiomeColorEntry exportLegacyBiome(Object biome) {
            int grass = DEFAULT_BIOME_COLOR_ABGR8;
            int foliage = DEFAULT_BIOME_COLOR_ABGR8;
            int water = DEFAULT_BIOME_COLOR_ABGR8;
            if (legacy.mBiomeGrass != null) {
                Object r = invoke("BiomeGenBase.getBiomeGrassColor", legacy.mBiomeGrass,
                    biome, Integer.valueOf(0), Integer.valueOf(64), Integer.valueOf(0));
                if (r instanceof Number) {
                    grass = rgbToAbgr8(((Number) r).intValue());
                }
            }
            if (legacy.mBiomeFoliage != null) {
                Object r = invoke("BiomeGenBase.getBiomeFoliageColor", legacy.mBiomeFoliage,
                    biome, Integer.valueOf(0), Integer.valueOf(64), Integer.valueOf(0));
                if (r instanceof Number) {
                    foliage = rgbToAbgr8(((Number) r).intValue());
                }
            }
            if (legacy.mBiomeWater != null) {
                Object r = invoke("BiomeGenBase.getWaterColorMultiplier", legacy.mBiomeWater, biome);
                if (r instanceof Number) {
                    water = rgbToAbgr8(((Number) r).intValue());
                }
            } else if (legacy.gBiomeWater != null) {
                Object r = invoke("BiomeGenBase.waterColorMultiplier", legacy.gBiomeWater, biome);
                if (r instanceof Number) {
                    water = rgbToAbgr8(((Number) r).intValue());
                }
            }
            return new BiomeColorEntry(grass, foliage, water);
        }

        private Object invoke(String tag, MethodHandle mh, Object... args) {
            try {
                return mh.invokeWithArguments(args);
            } catch (Error e) {
                if (e instanceof LinkageError) {
                    recordDiag("MMDL2_LINK_ERR", tag + ": " + e);
                    return null;
                }
                throw e;
            } catch (RuntimeException e) {
                recordDiag("MMDL2_RUNTIME_ERR", tag + ": " + e);
                return null;
            } catch (Throwable t) {
                recordDiag("MMDL2_INVOKE_ERR", tag + ": " + t);
                return null;
            }
        }

        private void recordDiag(String code, String message) {
            errors++;
            if (diag != null) {
                diag.warn(code, message);
            }
        }

        private static int clampWeight(long w) {
            if (w <= 1L) {
                return 1;
            }
            if (w > U16_MAX) {
                return U16_MAX;
            }
            return (int) w;
        }

        private static final class Binder {
            final SymbolTable symbols;
            final ClassLoader loader;
            final MethodHandles.Lookup lookup;
            final HostDiagRing diag;

            Binder(SymbolTable symbols, ClassLoader loader, MethodHandles.Lookup lookup, HostDiagRing diag) {
                this.symbols = symbols;
                this.loader = loader;
                this.lookup = lookup;
                this.diag = diag;
            }

            Class<?> loadMappedClass(String mojang) {
                String obf = symbols.findClass(mojang);
                if (obf == null) {
                    return null;
                }
                try {
                    return Class.forName(obf.replace('/', '.'), false, loader);
                } catch (ClassNotFoundException | LinkageError e) {
                    logInfo("MMDL2_CLS_LOAD", mojang + " -> " + obf + ": " + e);
                    return null;
                }
            }

            Class<?> loadExternalClass(String internalName) {
                try {
                    return Class.forName(internalName.replace('/', '.'), false, loader);
                } catch (ClassNotFoundException | LinkageError e) {
                    return null;
                }
            }

            MethodHandle bindMethod(String owner, String name, String desc, boolean isStatic) {
                String obfOwner = symbols.findClass(owner);
                if (obfOwner == null) {
                    return null;
                }
                SymbolTable.Entry entry = symbols.findMethod(owner, name, desc);
                if (entry == null) {
                    return null;
                }
                try {
                    return symbols.bindMethod(loader, lookup, owner, name, desc, isStatic);
                } catch (IllegalStateException first) {
                    String obfDesc = entry.desc().isEmpty() ? desc : entry.desc();
                    try {
                        Class<?> cls = Class.forName(obfOwner.replace('/', '.'), false, loader);
                        MethodType mt = MethodType.fromMethodDescriptorString(obfDesc, loader);
                        Method m = findMethod(cls, entry.name(), mt.parameterArray(), isStatic);
                        if (m != null) {
                            m.setAccessible(true);
                            return unreflectMethod(lookup, m);
                        }
                    } catch (ReflectiveOperationException | IllegalArgumentException
                        | TypeNotPresentException | LinkageError | SecurityException e) {
                        logInfo("MMDL2_METHOD_BIND", owner + "." + name + desc + ": " + e);
                        return null;
                    }
                    logInfo("MMDL2_METHOD_BIND", first.getMessage());
                    return null;
                }
            }

            MethodHandle bindMethodFallback(String primaryOwner, String fallbackOwner, String name, String desc, boolean isStatic) {
                MethodHandle mh = bindMethod(primaryOwner, name, desc, isStatic);
                return mh != null ? mh : bindMethod(fallbackOwner, name, desc, isStatic);
            }

            MethodHandle bindFieldGetter(String owner, String name, boolean isStatic) {
                String obfOwner = symbols.findClass(owner);
                if (obfOwner == null) {
                    return null;
                }
                SymbolTable.Entry entry = symbols.findField(owner, name);
                if (entry == null) {
                    return null;
                }
                try {
                    return symbols.bindFieldGetter(loader, lookup, owner, name, isStatic);
                } catch (IllegalStateException first) {
                    try {
                        Class<?> cls = Class.forName(obfOwner.replace('/', '.'), false, loader);
                        Field f = findField(cls, entry.name(), isStatic);
                        if (f != null) {
                            f.setAccessible(true);
                            return unreflectFieldGetter(lookup, f);
                        }
                    } catch (ReflectiveOperationException | LinkageError | SecurityException e) {
                        logInfo("MMDL2_FIELD_BIND", owner + "." + name + ": " + e);
                        return null;
                    }
                    logInfo("MMDL2_FIELD_BIND", first.getMessage());
                    return null;
                }
            }

            MethodHandle bindExternalVirtual(Class<?> cls, String name, String desc) {
                if (cls == null) {
                    return null;
                }
                try {
                    MethodType mt = MethodType.fromMethodDescriptorString(desc, loader);
                    Method m = findMethod(cls, name, mt.parameterArray(), false);
                    if (m == null) {
                        return null;
                    }
                    m.setAccessible(true);
                    return lookup.unreflect(m);
                } catch (ReflectiveOperationException | IllegalArgumentException
                    | TypeNotPresentException | LinkageError | SecurityException e) {
                    return null;
                }
            }

            Object evalStatic(String tag, MethodHandle mh) {
                if (mh == null) {
                    return null;
                }
                try {
                    return mh.invokeWithArguments();
                } catch (Error e) {
                    if (e instanceof LinkageError) {
                        logInfo("MMDL2_STATIC_LINK", tag + ": " + e);
                        return null;
                    }
                    throw e;
                } catch (Throwable t) {
                    logInfo("MMDL2_STATIC_ERR", tag + ": " + t);
                    return null;
                }
            }

            static final Object INVOKE_FAILED = new Object();

            Object invokeChecked(String tag, MethodHandle mh, Object... args) {
                if (mh == null) {
                    return INVOKE_FAILED;
                }
                try {
                    return mh.invokeWithArguments(args);
                } catch (Error e) {
                    if (e instanceof LinkageError) {
                        logInfo("MMDL2_LINK_ERR", tag + ": " + e);
                        return INVOKE_FAILED;
                    }
                    throw e;
                } catch (Throwable t) {
                    logInfo("MMDL2_INVOKE_ERR", tag + ": " + t);
                    return INVOKE_FAILED;
                }
            }

            Object invokeSafe(String tag, MethodHandle mh, Object... args) {
                Object result = invokeChecked(tag, mh, args);
                return result == INVOKE_FAILED ? null : result;
            }

            private static MethodHandle unreflectMethod(MethodHandles.Lookup l, Method m)
                throws IllegalAccessException {
                try {
                    return l.unreflect(m);
                } catch (IllegalAccessException e) {
                    return MethodHandles.lookup().unreflect(m);
                }
            }

            private static MethodHandle unreflectFieldGetter(MethodHandles.Lookup l, Field f)
                throws IllegalAccessException {
                try {
                    return l.unreflectGetter(f);
                } catch (IllegalAccessException e) {
                    return MethodHandles.lookup().unreflectGetter(f);
                }
            }

            private void logInfo(String code, String message) {
                if (diag != null) {
                    diag.info(code, message);
                }
            }

            private static Method findMethod(Class<?> cls, String name, Class<?>[] params, boolean isStatic) {
                for (Class<?> cur = cls; cur != null; cur = cur.getSuperclass()) {
                    try {
                        Method m = cur.getDeclaredMethod(name, params);
                        if (Modifier.isStatic(m.getModifiers()) == isStatic) {
                            return m;
                        }
                    } catch (NoSuchMethodException e) {
                        // Continue climbing class hierarchy.
                    }
                }
                if (!isStatic) {
                    try {
                        Method m = cls.getMethod(name, params);
                        if (!Modifier.isStatic(m.getModifiers())) {
                            return m;
                        }
                    } catch (NoSuchMethodException e) {
                        return null;
                    }
                }
                return null;
            }

            private static Field findField(Class<?> cls, String name, boolean isStatic) {
                for (Class<?> cur = cls; cur != null; cur = cur.getSuperclass()) {
                    try {
                        Field f = cur.getDeclaredField(name);
                        if (Modifier.isStatic(f.getModifiers()) == isStatic) {
                            return f;
                        }
                    } catch (NoSuchFieldException e) {
                        // Continue climbing class hierarchy.
                    }
                }
                return null;
            }
        }

        private static final class ModernHandles {
            final Object[] directions = new Object[FACE_COUNT];
            final MethodHandle mRandomCreateSeeded;
            final MethodHandle mRandomCreate;
            final MethodHandle mRandomSetSeed;
            final Class<?> clsBakedModel;
            final MethodHandle mGetBlockModel;
            final MethodHandle mGetQuads;

            final Class<?> clsStateModelSet;
            final MethodHandle mStateModelSetGet;
            final Class<?> clsBlockStateModelPart;
            final MethodHandle mStateModelCollectParts;
            final MethodHandle mStateModelPartGetQuads;
            final Class<?> clsWeightedVariants26;
            final MethodHandle gWeightedVariantsList26;
            final MethodHandle mWeightedListUnwrap26;
            final MethodHandle gWeightedListItems26;
            final MethodHandle mWeightedValue26;
            final MethodHandle gWeightedValue26;
            final MethodHandle mWeightedWeight26;
            final MethodHandle gWeightedWeight26;
            final Class<?> clsMultiPartModel26;
            final MethodHandle gMultiPartModels26;
            final MethodHandle gMultiPartShared26;
            final MethodHandle mMultiPartSelectModels26;
            final MethodHandle gMultiPartSharedSelectors26;
            final MethodHandle mSelectorCondition26;
            final MethodHandle mSelectorModel26;
            final Class<?> clsBakedQuad26;
            final MethodHandle mQuad26Position;
            final MethodHandle mQuad26PackedUv;
            final MethodHandle mQuad26MaterialInfo;
            final MethodHandle mMat26Sprite;
            final MethodHandle mMat26Layer;
            final MethodHandle mMat26TintIndex;
            final MethodHandle mMat26Shade;
            final MethodHandle mMat26Flags;
            final MethodHandle mVec3fcX;
            final MethodHandle mVec3fcY;
            final MethodHandle mVec3fcZ;

            final Class<?> clsWeightedModel;
            final MethodHandle gWeightedList;
            final MethodHandle mWeightedGetData;
            final MethodHandle gWeightedData;
            final MethodHandle mWeightedGetWeight;
            final MethodHandle gWeightedWeight;
            final MethodHandle mWeightAsInt;
            final MethodHandle gWeightValue;

            final Class<?> clsMultiPartModel;
            final MethodHandle gMultiPartSelectors;
            final Class<?> clsPair;
            final MethodHandle mPairGetLeft;
            final MethodHandle mPairGetRight;

            final MethodHandle mQuadGetVertices;
            final MethodHandle gQuadVertices;
            final MethodHandle mQuadGetTintIndex;
            final MethodHandle gQuadTintIndex;
            final MethodHandle mQuadIsShade;
            final MethodHandle gQuadShade;
            final MethodHandle mQuadGetSprite;
            final MethodHandle gQuadSprite;

            final MethodHandle mSpriteIsAnimated;
            final MethodHandle mSpriteContents;
            final MethodHandle mContentsIsAnimated;
            final MethodHandle gContentsAnimatedTexture;

            final MethodHandle mGetChunkRenderType;
            final Object rtSolid;
            final Object rtCutoutMipped;
            final Object rtCutout;
            final Object rtTranslucent;
            final MethodHandle gRenderShardName;

            final MethodHandle mCanOcclude;
            final MethodHandle mGetShadeBrightness;
            final Object emptyBlockGetter;
            final Object blockPosZero;
            final MethodHandle mGetFluidState;
            final MethodHandle mFluidIsEmpty;
            final MethodHandle mStateGetOffsetType;
            final MethodHandle mStateGetBlock;
            final MethodHandle mBlockGetOffsetType;
            final Object offsetXz;
            final Object offsetXyz;

            final MethodHandle mBiomeGrassColor;
            final MethodHandle mBiomeFoliageColor;
            final MethodHandle mBiomeWaterColor;
            final MethodHandle mBiomeSpecialEffects;
            final MethodHandle mEffectsWaterColor;
            final MethodHandle mBlockColorsGetColor;
            final MethodHandle gRegBlock;
            final Object cachedBlockRegistry;
            final MethodHandle mRegGetKey;
            final MethodHandle mRlGetPath;
            final MethodHandle mRlTryParse;
            final MethodHandle gAtlasLocationBlocks;
            final MethodHandle mModelManagerGetAtlas;
            final MethodHandle mAtlasGetSprite;
            final MethodHandle mSpriteGetU0;
            final MethodHandle mSpriteGetV0;
            final MethodHandle mSpriteGetU1;
            final MethodHandle mSpriteGetV1;

            private ModernHandles(Binder b) {
                MethodHandle mFrom3d = b.bindMethod(CLS_DIRECTION, "from3DDataValue",
                    "(I)L" + CLS_DIRECTION + ";", true);
                for (int i = 0; i < FACE_COUNT; i++) {
                    Object dir = null;
                    if (mFrom3d != null) {
                        try {
                            dir = mFrom3d.invokeWithArguments(Integer.valueOf(i));
                        } catch (Error e) {
                            if (!(e instanceof LinkageError)) {
                                throw e;
                            }
                            b.logInfo("MMDL2_DIR_ERR", "from3DDataValue(" + i + "): " + e);
                        } catch (Throwable t) {
                            b.logInfo("MMDL2_DIR_ERR", "from3DDataValue(" + i + "): " + t);
                        }
                    }
                    if (dir == null) {
                        MethodHandle gf = b.bindFieldGetter(CLS_DIRECTION, DIRECTION_FIELD_NAMES[i], true);
                        dir = b.evalStatic("Direction." + DIRECTION_FIELD_NAMES[i], gf);
                    }
                    directions[i] = dir;
                }

                this.mRandomCreateSeeded = b.bindMethod(CLS_RANDOM_SOURCE, "create",
                    "(J)L" + CLS_RANDOM_SOURCE + ";", true);
                this.mRandomCreate = b.bindMethod(CLS_RANDOM_SOURCE, "create",
                    "()L" + CLS_RANDOM_SOURCE + ";", true);
                this.mRandomSetSeed = b.bindMethod(CLS_RANDOM_SOURCE, "setSeed", "(J)V", false);

                this.clsBakedModel = b.loadMappedClass(CLS_BAKED_MODEL);
                this.mGetBlockModel = b.bindMethod(CLS_MODEL_SHAPER, "getBlockModel",
                    "(L" + CLS_BLOCK_STATE + ";)L" + CLS_BAKED_MODEL + ";", false);
                this.mGetQuads = b.bindMethod(CLS_BAKED_MODEL, "getQuads",
                    "(L" + CLS_BLOCK_STATE + ";L" + CLS_DIRECTION + ";L" + CLS_RANDOM_SOURCE + ";)Ljava/util/List;",
                    false);

                this.clsStateModelSet = b.loadMappedClass(CLS_STATE_MODEL_SET_26);
                this.mStateModelSetGet = b.bindMethod(CLS_STATE_MODEL_SET_26, "get",
                    "(L" + CLS_BLOCK_STATE + ";)L" + CLS_BLOCK_STATE_MODEL_26 + ";", false);
                this.clsBlockStateModelPart = b.loadMappedClass(CLS_BLOCK_STATE_MODEL_PART_26);
                this.mStateModelCollectParts = b.bindMethod(CLS_BLOCK_STATE_MODEL_26, "collectParts",
                    "(L" + CLS_RANDOM_SOURCE + ";Ljava/util/List;)V", false);
                this.mStateModelPartGetQuads = b.bindMethod(CLS_BLOCK_STATE_MODEL_PART_26, "getQuads",
                    "(L" + CLS_DIRECTION + ";)Ljava/util/List;", false);
                this.clsWeightedVariants26 = b.loadMappedClass(CLS_WEIGHTED_VARIANTS_26);
                this.gWeightedVariantsList26 = b.bindFieldGetter(CLS_WEIGHTED_VARIANTS_26, "list", false);
                this.mWeightedListUnwrap26 = b.bindMethod(CLS_WEIGHTED_LIST_26, "unwrap", "()Ljava/util/List;", false);
                this.gWeightedListItems26 = b.bindFieldGetter(CLS_WEIGHTED_LIST_26, "items", false);
                this.mWeightedValue26 = b.bindMethod(CLS_WEIGHTED_26, "value", "()Ljava/lang/Object;", false);
                this.gWeightedValue26 = b.bindFieldGetter(CLS_WEIGHTED_26, "value", false);
                this.mWeightedWeight26 = b.bindMethod(CLS_WEIGHTED_26, "weight", "()I", false);
                this.gWeightedWeight26 = b.bindFieldGetter(CLS_WEIGHTED_26, "weight", false);
                this.clsMultiPartModel26 = b.loadMappedClass(CLS_MULTIPART_MODEL_26);
                this.gMultiPartModels26 = b.bindFieldGetter(CLS_MULTIPART_MODEL_26, "models", false);
                this.gMultiPartShared26 = b.bindFieldGetter(CLS_MULTIPART_MODEL_26, "shared", false);
                this.mMultiPartSelectModels26 = b.bindMethod(CLS_MULTIPART_SHARED_26, "selectModels",
                    "(L" + CLS_BLOCK_STATE + ";)Ljava/util/List;", false);
                this.gMultiPartSharedSelectors26 = b.bindFieldGetter(CLS_MULTIPART_SHARED_26, "selectors", false);
                this.mSelectorCondition26 = b.bindMethod(CLS_MULTIPART_SELECTOR_26, "condition",
                    "()Ljava/util/function/Predicate;", false);
                this.mSelectorModel26 = b.bindMethod(CLS_MULTIPART_SELECTOR_26, "model", "()Ljava/lang/Object;", false);
                this.clsBakedQuad26 = b.loadMappedClass(CLS_BAKED_QUAD_26);
                this.mQuad26Position = b.bindMethod(CLS_BAKED_QUAD_26, "position",
                    "(I)L" + CLS_VEC3FC + ";", false);
                this.mQuad26PackedUv = b.bindMethod(CLS_BAKED_QUAD_26, "packedUV", "(I)J", false);
                this.mQuad26MaterialInfo = b.bindMethod(CLS_BAKED_QUAD_26, "materialInfo",
                    "()L" + CLS_MATERIAL_INFO_26 + ";", false);
                this.mMat26Sprite = b.bindMethod(CLS_MATERIAL_INFO_26, "sprite",
                    "()L" + CLS_SPRITE + ";", false);
                this.mMat26Layer = b.bindMethod(CLS_MATERIAL_INFO_26, "layer",
                    "()L" + CLS_CHUNK_SECTION_LAYER_26 + ";", false);
                this.mMat26TintIndex = b.bindMethod(CLS_MATERIAL_INFO_26, "tintIndex", "()I", false);
                this.mMat26Shade = b.bindMethod(CLS_MATERIAL_INFO_26, "shade", "()Z", false);
                this.mMat26Flags = b.bindMethod(CLS_MATERIAL_INFO_26, "flags", "()I", false);

                Class<?> vecCls = b.loadMappedClass(CLS_VEC3FC);
                MethodHandle vx = b.bindMethod(CLS_VEC3FC, "x", "()F", false);
                MethodHandle vy = b.bindMethod(CLS_VEC3FC, "y", "()F", false);
                MethodHandle vz = b.bindMethod(CLS_VEC3FC, "z", "()F", false);
                if (vecCls == null) {
                    vecCls = b.loadExternalClass(CLS_VEC3FC);
                }
                if (vx == null && vecCls != null) {
                    vx = b.bindExternalVirtual(vecCls, "x", "()F");
                }
                if (vy == null && vecCls != null) {
                    vy = b.bindExternalVirtual(vecCls, "y", "()F");
                }
                if (vz == null && vecCls != null) {
                    vz = b.bindExternalVirtual(vecCls, "z", "()F");
                }
                this.mVec3fcX = vx;
                this.mVec3fcY = vy;
                this.mVec3fcZ = vz;

                this.clsWeightedModel = b.loadMappedClass(CLS_WEIGHTED_MODEL);
                this.gWeightedList = b.bindFieldGetter(CLS_WEIGHTED_MODEL, "list", false);
                this.mWeightedGetData = b.bindMethod(CLS_WEIGHTED_WRAPPER, "getData", "()Ljava/lang/Object;", false);
                this.gWeightedData = b.bindFieldGetter(CLS_WEIGHTED_WRAPPER, "data", false);
                this.mWeightedGetWeight = b.bindMethod(CLS_WEIGHTED_WRAPPER, "getWeight",
                    "()L" + CLS_WEIGHT + ";", false);
                this.gWeightedWeight = b.bindFieldGetter(CLS_WEIGHTED_WRAPPER, "weight", false);
                this.mWeightAsInt = b.bindMethod(CLS_WEIGHT, "asInt", "()I", false);
                this.gWeightValue = b.bindFieldGetter(CLS_WEIGHT, "value", false);

                this.clsMultiPartModel = b.loadMappedClass(CLS_MULTIPART_MODEL);
                this.gMultiPartSelectors = b.bindFieldGetter(CLS_MULTIPART_MODEL, "selectors", false);
                Class<?> pairCls = b.loadMappedClass(CLS_PAIR);
                MethodHandle pLeft = b.bindMethod(CLS_PAIR, "getLeft", "()Ljava/lang/Object;", false);
                MethodHandle pRight = b.bindMethod(CLS_PAIR, "getRight", "()Ljava/lang/Object;", false);
                if (pairCls == null) {
                    pairCls = b.loadExternalClass(CLS_PAIR);
                }
                if (pLeft == null && pairCls != null) {
                    pLeft = b.bindExternalVirtual(pairCls, "getLeft", "()Ljava/lang/Object;");
                }
                if (pRight == null && pairCls != null) {
                    pRight = b.bindExternalVirtual(pairCls, "getRight", "()Ljava/lang/Object;");
                }
                this.clsPair = pairCls;
                this.mPairGetLeft = pLeft;
                this.mPairGetRight = pRight;

                this.mQuadGetVertices = b.bindMethod(CLS_BAKED_QUAD, "getVertices", "()[I", false);
                this.gQuadVertices = b.bindFieldGetter(CLS_BAKED_QUAD, "vertices", false);
                this.mQuadGetTintIndex = b.bindMethod(CLS_BAKED_QUAD, "getTintIndex", "()I", false);
                this.gQuadTintIndex = b.bindFieldGetter(CLS_BAKED_QUAD, "tintIndex", false);
                this.mQuadIsShade = b.bindMethod(CLS_BAKED_QUAD, "isShade", "()Z", false);
                this.gQuadShade = b.bindFieldGetter(CLS_BAKED_QUAD, "shade", false);
                this.mQuadGetSprite = b.bindMethod(CLS_BAKED_QUAD, "getSprite", "()L" + CLS_SPRITE + ";", false);
                this.gQuadSprite = b.bindFieldGetter(CLS_BAKED_QUAD, "sprite", false);

                this.mSpriteIsAnimated = b.bindMethod(CLS_SPRITE, "isAnimated", "()Z", false);
                this.mSpriteContents = b.bindMethod(CLS_SPRITE, "contents", "()L" + CLS_SPRITE_CONTENTS + ";", false);
                this.mContentsIsAnimated = b.bindMethod(CLS_SPRITE_CONTENTS, "isAnimated", "()Z", false);
                this.gContentsAnimatedTexture = b.bindFieldGetter(CLS_SPRITE_CONTENTS, "animatedTexture", false);

                this.mGetChunkRenderType = b.bindMethod(CLS_RENDER_TYPES, "getChunkRenderType",
                    "(L" + CLS_BLOCK_STATE + ";)L" + CLS_RENDER_TYPE + ";", true);
                this.rtSolid = b.evalStatic("RenderType.solid",
                    b.bindMethod(CLS_RENDER_TYPE, "solid", "()L" + CLS_RENDER_TYPE + ";", true));
                this.rtCutoutMipped = b.evalStatic("RenderType.cutoutMipped",
                    b.bindMethod(CLS_RENDER_TYPE, "cutoutMipped", "()L" + CLS_RENDER_TYPE + ";", true));
                this.rtCutout = b.evalStatic("RenderType.cutout",
                    b.bindMethod(CLS_RENDER_TYPE, "cutout", "()L" + CLS_RENDER_TYPE + ";", true));
                this.rtTranslucent = b.evalStatic("RenderType.translucent",
                    b.bindMethod(CLS_RENDER_TYPE, "translucent", "()L" + CLS_RENDER_TYPE + ";", true));
                this.gRenderShardName = b.bindFieldGetter(CLS_RENDER_SHARD, "name", false);

                this.mCanOcclude = b.bindMethodFallback(CLS_BLOCK_STATE_BASE, CLS_BLOCK_STATE, "canOcclude", "()Z", false);
                this.mGetShadeBrightness = b.bindMethodFallback(CLS_BLOCK_STATE_BASE, CLS_BLOCK_STATE,
                    "getShadeBrightness", "(Lnet/minecraft/world/level/BlockGetter;Lnet/minecraft/core/BlockPos;)F", false);
                this.emptyBlockGetter = b.evalStatic("EmptyBlockGetter.INSTANCE",
                    b.bindFieldGetter("net/minecraft/world/level/EmptyBlockGetter", "INSTANCE", true));
                this.blockPosZero = b.evalStatic("BlockPos.ZERO",
                    b.bindFieldGetter("net/minecraft/core/BlockPos", "ZERO", true));
                this.mGetFluidState = b.bindMethodFallback(CLS_BLOCK_STATE_BASE, CLS_BLOCK_STATE,
                    "getFluidState", "()L" + CLS_FLUID_STATE + ";", false);
                this.mFluidIsEmpty = b.bindMethod(CLS_FLUID_STATE, "isEmpty", "()Z", false);
                this.mStateGetOffsetType = b.bindMethodFallback(CLS_BLOCK_STATE_BASE, CLS_BLOCK_STATE,
                    "getOffsetType", "()L" + CLS_OFFSET_TYPE + ";", false);
                this.mStateGetBlock = b.bindMethodFallback(CLS_BLOCK_STATE_BASE, CLS_BLOCK_STATE,
                    "getBlock", "()L" + CLS_BLOCK + ";", false);
                this.mBlockGetOffsetType = b.bindMethodFallback(CLS_BLOCK, CLS_BLOCK_BEHAVIOUR,
                    "getOffsetType", "()L" + CLS_OFFSET_TYPE + ";", false);
                this.offsetXz = b.evalStatic("OffsetType.XZ", b.bindFieldGetter(CLS_OFFSET_TYPE, "XZ", true));
                this.offsetXyz = b.evalStatic("OffsetType.XYZ", b.bindFieldGetter(CLS_OFFSET_TYPE, "XYZ", true));

                this.mBiomeGrassColor = b.bindMethod(CLS_BIOME, "getGrassColor", "(DD)I", false);
                this.mBiomeFoliageColor = b.bindMethod(CLS_BIOME, "getFoliageColor", "()I", false);
                this.mBiomeWaterColor = b.bindMethod(CLS_BIOME, "getWaterColor", "()I", false);
                this.mBiomeSpecialEffects = b.bindMethod(CLS_BIOME, "getSpecialEffects",
                    "()L" + CLS_BIOME_EFFECTS + ";", false);
                this.mEffectsWaterColor = b.bindMethod(CLS_BIOME_EFFECTS, "getWaterColor", "()I", false);
                this.mBlockColorsGetColor = b.bindMethod("net/minecraft/client/color/block/BlockColors", "getColor",
                    "(L" + CLS_BLOCK_STATE + ";Lnet/minecraft/world/level/BlockAndTintGetter;Lnet/minecraft/core/BlockPos;I)I", false);
                this.gRegBlock = b.bindFieldGetter("net/minecraft/core/registries/BuiltInRegistries", "BLOCK", true);
                this.cachedBlockRegistry = b.evalStatic("BuiltInRegistries.BLOCK", this.gRegBlock);
                this.mRegGetKey = b.bindMethod("net/minecraft/core/Registry", "getKey",
                    "(Ljava/lang/Object;)Lnet/minecraft/resources/ResourceLocation;", false);
                this.mRlGetPath = b.bindMethod("net/minecraft/resources/ResourceLocation", "getPath", "()Ljava/lang/String;", false);
                this.mRlTryParse = b.bindMethod("net/minecraft/resources/ResourceLocation", "tryParse",
                    "(Ljava/lang/String;)Lnet/minecraft/resources/ResourceLocation;", true);
                this.gAtlasLocationBlocks = b.bindFieldGetter("net/minecraft/client/renderer/texture/TextureAtlas", "LOCATION_BLOCKS", true);
                this.mModelManagerGetAtlas = b.bindMethod(CLS_MODEL_MANAGER, "getAtlas",
                    "(Lnet/minecraft/resources/ResourceLocation;)Lnet/minecraft/client/renderer/texture/TextureAtlas;", false);
                this.mAtlasGetSprite = b.bindMethod("net/minecraft/client/renderer/texture/TextureAtlas", "getSprite",
                    "(Lnet/minecraft/resources/ResourceLocation;)L" + CLS_SPRITE + ";", false);
                this.mSpriteGetU0 = b.bindMethod(CLS_SPRITE, "getU0", "()F", false);
                this.mSpriteGetV0 = b.bindMethod(CLS_SPRITE, "getV0", "()F", false);
                this.mSpriteGetU1 = b.bindMethod(CLS_SPRITE, "getU1", "()F", false);
                this.mSpriteGetV1 = b.bindMethod(CLS_SPRITE, "getV1", "()F", false);
            }

            boolean hasRecordQuadBindings26() {
                return mQuad26Position != null
                    && mQuad26PackedUv != null
                    && mVec3fcX != null
                    && mVec3fcY != null
                    && mVec3fcZ != null;
            }

            static ModernHandles bind(Binder b) {
                return new ModernHandles(b);
            }
        }

        private static final class LegacyHandles {
            final MethodHandle mBlockGetIcon;
            final MethodHandle mBlockIsOpaqueCube;
            final MethodHandle mBlockRenderAsNormal;
            final MethodHandle mBlockGetRenderBlockPass;
            final MethodHandle mBlockGetRenderType;
            final MethodHandle mIconMinU;
            final MethodHandle mIconMaxU;
            final MethodHandle mIconMinV;
            final MethodHandle mIconMaxV;
            final MethodHandle mBiomeGrass;
            final MethodHandle mBiomeFoliage;
            final MethodHandle mBiomeWater;
            final MethodHandle gBiomeWater;

            private LegacyHandles(Binder b) {
                this.mBlockGetIcon = b.bindMethod(CLS_LEGACY_BLOCK, "getIcon",
                    "(II)L" + CLS_LEGACY_ICON + ";", false);
                this.mBlockIsOpaqueCube = b.bindMethod(CLS_LEGACY_BLOCK, "isOpaqueCube", "()Z", false);
                this.mBlockRenderAsNormal = b.bindMethod(CLS_LEGACY_BLOCK, "renderAsNormalBlock", "()Z", false);
                this.mBlockGetRenderBlockPass = b.bindMethod(CLS_LEGACY_BLOCK, "getRenderBlockPass", "()I", false);
                this.mBlockGetRenderType = b.bindMethod(CLS_LEGACY_BLOCK, "getRenderType", "()I", false);
                this.mIconMinU = b.bindMethod(CLS_LEGACY_ICON, "getMinU", "()F", false);
                this.mIconMaxU = b.bindMethod(CLS_LEGACY_ICON, "getMaxU", "()F", false);
                this.mIconMinV = b.bindMethod(CLS_LEGACY_ICON, "getMinV", "()F", false);
                this.mIconMaxV = b.bindMethod(CLS_LEGACY_ICON, "getMaxV", "()F", false);
                this.mBiomeGrass = b.bindMethod(CLS_LEGACY_BIOME, "getBiomeGrassColor", "(III)I", false);
                this.mBiomeFoliage = b.bindMethod(CLS_LEGACY_BIOME, "getBiomeFoliageColor", "(III)I", false);
                this.mBiomeWater = b.bindMethod(CLS_LEGACY_BIOME, "getWaterColorMultiplier", "()I", false);
                this.gBiomeWater = b.bindFieldGetter(CLS_LEGACY_BIOME, "waterColorMultiplier", false);
            }

            static LegacyHandles bind(Binder b) {
                return new LegacyHandles(b);
            }
        }
    }

    // -------------------------------------------------------------------------
    // Internal helpers
    // -------------------------------------------------------------------------

    private static void checkU16(String name, int value) {
        if (value < 0 || value > U16_MAX) {
            throw new IllegalArgumentException(name + " out of u16 range [0, 65535]: " + value);
        }
    }

    private static void checkFinite(String name, float value) {
        if (!Float.isFinite(value)) {
            throw new IllegalArgumentException("Non-finite " + name + ": " + value);
        }
    }

    private static byte clampNormalByte(byte b) {
        return b == Byte.MIN_VALUE ? (byte) -127 : b;
    }

    private static byte clampNormalInt(int v) {
        if (v < -127) {
            return (byte) -127;
        }
        if (v > 127) {
            return (byte) 127;
        }
        return (byte) v;
    }

    private static float clampVanillaPos(float v) {
        return v < POS_MIN ? POS_MIN : (v > POS_MAX ? POS_MAX : v);
    }

    private static double clampDouble(double v, double lo, double hi) {
        return v < lo ? lo : (v > hi ? hi : v);
    }

    private static int le16(byte[] d, int i) {
        return (d[i] & 0xFF) | ((d[i + 1] & 0xFF) << 8);
    }

    private static void putLe16(byte[] d, int i, int v) {
        d[i] = (byte) v;
        d[i + 1] = (byte) (v >>> 8);
    }

    private static boolean bytesEqual(byte[] a, int aOff, byte[] b, int bOff, int len) {
        for (int i = 0; i < len; i++) {
            if (a[aOff + i] != b[bOff + i]) {
                return false;
            }
        }
        return true;
    }

    private static ReloadGuardSlot acquireReloadGuardSlot(OffHeapRegion region) {
        synchronized (EXPORT_GUARD_LOCK) {
            expungeStaleReloadGuardsLocked();
            WeakRegionKey probe = new WeakRegionKey(region, null);
            ReloadGuardSlot slot = EXPORT_GUARDS.get(probe);
            if (slot == null) {
                slot = new ReloadGuardSlot();
                EXPORT_GUARDS.put(new WeakRegionKey(region, EXPORT_GUARD_QUEUE), slot);
            }
            return slot;
        }
    }

    private static void expungeStaleReloadGuardsLocked() {
        for (;;) {
            Reference<? extends OffHeapRegion> ref = EXPORT_GUARD_QUEUE.poll();
            if (ref == null) {
                return;
            }
            EXPORT_GUARDS.remove(ref);
        }
    }

    private static void logExportInfo(HostDiagRing diag, String code, String message) {
        if (diag != null) {
            diag.info(code, message);
        }
    }

    private static void logExportWarn(HostDiagRing diag, String code, String message) {
        if (diag != null) {
            diag.warn(code, message);
        }
    }

    private static final class ReloadGuardSlot {
        final Map<Long, Long> lastGenByOffset = new HashMap<Long, Long>(4);
    }

    private static final class WeakRegionKey extends WeakReference<OffHeapRegion> {
        private final int identityHash;

        WeakRegionKey(OffHeapRegion referent, ReferenceQueue<OffHeapRegion> queue) {
            super(referent, queue);
            this.identityHash = System.identityHashCode(referent);
        }

        @Override
        public int hashCode() {
            return identityHash;
        }

        @Override
        public boolean equals(Object obj) {
            if (this == obj) {
                return true;
            }
            if (!(obj instanceof WeakRegionKey)) {
                return false;
            }
            OffHeapRegion a = get();
            OffHeapRegion b = ((WeakRegionKey) obj).get();
            return a != null && a == b;
        }
    }

    private static int nextPow2(int n) {
        int v = Math.max(1, n - 1);
        v |= v >>> 1;
        v |= v >>> 2;
        v |= v >>> 4;
        v |= v >>> 8;
        v |= v >>> 16;
        return v >= (MAX_TOTAL_BYTES >>> 1) ? MAX_TOTAL_BYTES : (v + 1);
    }
}
