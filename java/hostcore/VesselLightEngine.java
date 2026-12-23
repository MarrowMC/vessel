package com.marrow.hostcore;

import java.lang.invoke.MethodHandle;
import java.lang.invoke.MethodHandles;
import java.lang.invoke.MethodType;
import java.lang.ref.Reference;
import java.lang.ref.ReferenceQueue;
import java.lang.ref.WeakReference;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.util.Arrays;
import java.util.Objects;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;

/**
 * Standalone, pure Java 8 flat nibble-array BFS light propagation engine for Vessel.
 *
 * <p>Implements both block light and sky light propagation directly over vanilla 2048-byte
 * nibble arrays ({@code (y << 8) | (z << 4) | x}, low nibble for even indices and high nibble for
 * odd indices) across a cached {@code 3x3} chunk-column window spanning the full vertical section
 * range plus one below-world and one above-world sky-border section:
 * <ul>
 *   <li>Minecraft 1.7.10 ({@code mcVersion = 10710}): world sections {@code 0..15}, light
 *       sections {@code -1..16} (18 total).</li>
 *   <li>Minecraft 1.21.1 / 26.1.2 ({@code 12101} / {@code 260102}): world sections {@code -4..19},
 *       light sections {@code -5..20} (26 total).</li>
 * </ul>
 *
 * <p>Uses reusable circular primitive {@code long[]} increase and decrease queues packing
 * {@code (localIdx, oldLevel, propagatedLevel, directionBitmask, flags)} so BFS traversal allocates
 * zero {@code BlockPos} objects and skips back-propagation toward the parent face (5 neighbor
 * checks instead of 6).
 *
 * <p>Includes {@link DataLayerAdapter}, a {@link SymbolTable}-driven reflective adapter for
 * vanilla {@code DataLayer} (1.14+) and {@code NibbleArray} (1.7.10) with zero hardcoded obfuscated
 * literals and zero third-party loader dependencies.
 */
public final class VesselLightEngine {
    /** Voxels per chunk section edge. */
    public static final int SECTION_SIZE = 16;
    /** Bitmask for local coordinates {@code 0..15}. */
    public static final int SECTION_MASK = 15;
    /** Bit shift between block and section coordinates. */
    public static final int SECTION_SHIFT = 4;
    /** Total voxels in a {@code 16x16x16} chunk section. */
    public static final int SECTION_VOXELS = 4096;
    /** Byte length of a vanilla packed 4-bit nibble array ({@code 4096 / 2}). */
    public static final int NIBBLE_ARRAY_BYTES = ChunkIngestBridge.LIGHT_ARRAY_BYTES;
    /** Horizontal area of a {@code 16x16} chunk column. */
    public static final int COLUMN_AREA = 256;

    /** Minimum valid light level. */
    public static final int MIN_LIGHT = 0;
    /** Maximum valid light level. */
    public static final int MAX_LIGHT = 15;

    /** Packed Minecraft version code for 1.7.10. */
    public static final int MC_1_7_10 = SymbolTable.MC_1_7_10;
    /** Packed Minecraft version code for 1.21.1. */
    public static final int MC_1_21_1 = SymbolTable.MC_1_21_1;
    /** Packed Minecraft version code for 26.1.2. */
    public static final int MC_26_1_2 = SymbolTable.MC_26_1_2;

    /** Direction index for negative Y ({@code -Y}). */
    public static final int DIR_DOWN = 0;
    /** Direction index for positive Y ({@code +Y}). */
    public static final int DIR_UP = 1;
    /** Direction index for negative Z ({@code -Z}). */
    public static final int DIR_NORTH = 2;
    /** Direction index for positive Z ({@code +Z}). */
    public static final int DIR_SOUTH = 3;
    /** Direction index for negative X ({@code -X}). */
    public static final int DIR_WEST = 4;
    /** Direction index for positive X ({@code +X}). */
    public static final int DIR_EAST = 5;

    /** 6-bit mask covering all six cardinal directions. */
    public static final int ALL_DIRECTIONS_MASK = 0x3F;
    /** 6-bit mask covering the four horizontal directions (north, south, west, east). */
    public static final int HORIZONTAL_DIRECTIONS_MASK =
        (1 << DIR_NORTH) | (1 << DIR_SOUTH) | (1 << DIR_WEST) | (1 << DIR_EAST);

    /** Directional occlusion mask for blocks with no partial occluding faces (including full cubes). */
    public static final int OCCLUDE_NONE = 0;
    /** Directional occlusion bit for a solid full bottom face ({@code -Y}), e.g. a bottom slab. */
    public static final int OCCLUDE_DOWN = 1 << DIR_DOWN;
    /** Directional occlusion bit for a solid full top face ({@code +Y}), e.g. a top slab. */
    public static final int OCCLUDE_UP = 1 << DIR_UP;
    /** Directional occlusion bit for a solid full north face ({@code -Z}). */
    public static final int OCCLUDE_NORTH = 1 << DIR_NORTH;
    /** Directional occlusion bit for a solid full south face ({@code +Z}). */
    public static final int OCCLUDE_SOUTH = 1 << DIR_SOUTH;
    /** Directional occlusion bit for a solid full west face ({@code -X}). */
    public static final int OCCLUDE_WEST = 1 << DIR_WEST;
    /** Directional occlusion bit for a solid full east face ({@code +X}). */
    public static final int OCCLUDE_EAST = 1 << DIR_EAST;
    /** Directional occlusion mask with all six faces occluding. */
    public static final int OCCLUDE_ALL = ALL_DIRECTIONS_MASK;

    /** Default initial capacity (entries) for each reusable circular BFS queue. */
    public static final int DEFAULT_QUEUE_CAPACITY = 1024;
    /** Maximum retained queue capacity after {@link #onWorldUnload()}. */
    public static final int MAX_RETAINED_QUEUE_CAPACITY = 4096;

    private static final int WINDOW_CHUNKS = 3;
    private static final int WINDOW_COLS = WINDOW_CHUNKS * WINDOW_CHUNKS;
    private static final int WINDOW_XZ = WINDOW_CHUNKS * SECTION_SIZE;
    private static final int MAX_SUPPORTED_SECTIONS = 4096;
    private static final int DIR_DOWN_BIT = 1 << DIR_DOWN;
    private static final int DIR_UP_BIT = 1 << DIR_UP;
    private static final int VERTICAL_OCCLUDE_MASK = OCCLUDE_UP | OCCLUDE_DOWN;

    private static final int[] DIR_DX = {0, 0, 0, 0, -1, 1};
    private static final int[] DIR_DY = {-1, 1, 0, 0, 0, 0};
    private static final int[] DIR_DZ = {0, 0, -1, 1, 0, 0};

    private static final byte SEC_UNLOADED = 0;
    private static final byte SEC_UNIFORM = 1;
    private static final byte SEC_ARRAY = 2;
    private static final byte SEC_ABSENT = 3;

    // Queue entry bit layout:
    //   bits  0..31 : localIdx = (ly << 12) | (lz << 6) | lx
    //   bits 32..35 : oldLevel (0..15)
    //   bits 36..39 : propagatedLevel (0..15)
    //   bits 40..45 : directionBitmask (0..63)
    //   bit  46     : FLAG_ORIGIN (skip outgoing face occlusion check during decrease)
    //   bit  47     : FLAG_REEMIT (emitter restoration during increase BFS)
    private static final int SHIFT_OLD = 32;
    private static final int SHIFT_PROP = 36;
    private static final int SHIFT_DIR = 40;
    private static final long FLAG_ORIGIN = 1L << 46;
    private static final long FLAG_REEMIT = 1L << 47;

    private static final long[] EMPTY_LONGS = new long[0];
    private static final int INITIAL_HM_CAP = 16;
    private static final int INITIAL_HM_STORE_BUCKETS = 4;

    private static final int MC_1_14_DATA_LAYER = 11400;
    private static final int MC_1_18_WORLD_HEIGHT = 11800;

    /**
     * Storage and block-property contract supplied by the host world for light updates.
     */
    public interface SectionLightStore {
        /**
         * Returns the backing 2048-byte nibble array for section {@code (sx, sy, sz)}, or
         * {@code null} when the section is currently uniform or absent.
         */
        byte[] getLightArray(boolean isSky, int sx, int sy, int sz);

        /**
         * Returns the uniform fill level {@code 0..15} when {@link #getLightArray} returned
         * {@code null}, or {@code -1} if the section is absent (chunk not loaded) and must not be
         * materialized or written.
         */
        default int getUniformLight(boolean isSky, int sx, int sy, int sz) {
            return 0;
        }

        /**
         * Ensures a writable 2048-byte nibble array exists for {@code (sx, sy, sz)}, initialized to
         * {@code fillLevel} ({@code 0..15}) if newly allocated, or returns {@code null} if the
         * section cannot be written (for example, an unloaded chunk).
         */
        byte[] getOrCreateLightArray(boolean isSky, int sx, int sy, int sz, int fillLevel);

        /**
         * Stores a uniform fill level {@code 0..15} for {@code (sx, sy, sz)}. Stores supporting
         * compact homogeneous layers (such as 1.14+ {@code DataLayer}) may drop the dense 2048-byte
         * array; dense stores fill their backing array.
         */
        default void setUniformLight(boolean isSky, int sx, int sy, int sz, int level) {
            byte[] arr = getOrCreateLightArray(isSky, sx, sy, sz, level);
            if (arr != null && arr.length >= NIBBLE_ARRAY_BYTES) {
                fillNibble(arr, level);
            }
        }

        /**
         * Returns {@code true} if the chunk section is known to contain only air, allowing sky
         * heightmap scans to skip the entire section in O(1).
         */
        default boolean isSectionEmpty(int sx, int sy, int sz) {
            return false;
        }

        /** Returns emitted block light {@code 0..15} at world block coordinates {@code (wx, wy, wz)}. */
        int getBlockEmission(int wx, int wy, int wz);

        /** Returns light opacity {@code 0..15} at world block coordinates {@code (wx, wy, wz)}. */
        int getBlockOpacity(int wx, int wy, int wz);

        /**
         * Returns the 6-bit directional face occlusion mask ({@link #OCCLUDE_DOWN} through
         * {@link #OCCLUDE_EAST}) for partial-occlusion blocks such as slabs and stairs. Full cubes
         * return {@link #OCCLUDE_NONE} because their opacity alone governs transmission (matching
         * vanilla {@code useShapeForLightOcclusion() == false}).
         */
        default int getOcclusionMask(int wx, int wy, int wz) {
            return OCCLUDE_NONE;
        }

        /**
         * Optional 256-entry heightmap indexed by {@code (z << 4) | x} holding the highest
         * skylight-blocking world Y in chunk column {@code (cx, cz)}, or {@code null} to let
         * {@link VesselLightEngine} retain an internal store-identity-keyed heightmap cache
         * backed by weak references so unloaded stores are never retained.
         */
        default int[] getHeightmap(int cx, int cz) {
            return null;
        }

        /** Called once per modified section after a light update flushes its window. */
        default void markSectionDirty(boolean isSky, int sx, int sy, int sz) {}
    }

    /**
     * Immutable snapshot of cumulative counters recorded by a {@link VesselLightEngine}.
     */
    public static final class LightStats {
        /** Total calls to {@link #updateBlockLight}. */
        public final long blockUpdates;
        /** Total calls to {@link #initSkyLightColumn} and {@link #updateSkyLight}. */
        public final long skyUpdates;
        /** Total BFS queue entries popped across block and sky light updates. */
        public final long nodesVisited;
        /** Total dirty sections flushed across all updates (counted once per section per update). */
        public final long sectionsTouched;
        /** Total uniform sections handled without materializing a 2048-byte nibble array. */
        public final long skippedUniformSections;

        /** Creates an immutable {@link LightStats} snapshot. */
        public LightStats(
            long blockUpdates,
            long skyUpdates,
            long nodesVisited,
            long sectionsTouched,
            long skippedUniformSections
        ) {
            this.blockUpdates = blockUpdates;
            this.skyUpdates = skyUpdates;
            this.nodesVisited = nodesVisited;
            this.sectionsTouched = sectionsTouched;
            this.skippedUniformSections = skippedUniformSections;
        }

        /** Returns {@link #blockUpdates}. */
        public long blockUpdates() {
            return blockUpdates;
        }

        /** Returns {@link #skyUpdates}. */
        public long skyUpdates() {
            return skyUpdates;
        }

        /** Returns {@link #nodesVisited}. */
        public long nodesVisited() {
            return nodesVisited;
        }

        /** Returns {@link #sectionsTouched}. */
        public long sectionsTouched() {
            return sectionsTouched;
        }

        /** Returns {@link #skippedUniformSections}. */
        public long skippedUniformSections() {
            return skippedUniformSections;
        }

        @Override
        public boolean equals(Object o) {
            if (this == o) {
                return true;
            }
            if (!(o instanceof LightStats)) {
                return false;
            }
            LightStats other = (LightStats) o;
            return blockUpdates == other.blockUpdates
                && skyUpdates == other.skyUpdates
                && nodesVisited == other.nodesVisited
                && sectionsTouched == other.sectionsTouched
                && skippedUniformSections == other.skippedUniformSections;
        }

        @Override
        public int hashCode() {
            long h = blockUpdates;
            h = 31L * h + skyUpdates;
            h = 31L * h + nodesVisited;
            h = 31L * h + sectionsTouched;
            h = 31L * h + skippedUniformSections;
            return (int) (h ^ (h >>> 32));
        }

        @Override
        public String toString() {
            return "LightStats{blockUpdates=" + blockUpdates
                + ", skyUpdates=" + skyUpdates
                + ", nodesVisited=" + nodesVisited
                + ", sectionsTouched=" + sectionsTouched
                + ", skippedUniformSections=" + skippedUniformSections
                + "}";
        }
    }

    /**
     * Reflective {@link MethodHandle} adapter for vanilla {@code DataLayer} (1.14+) and
     * {@code NibbleArray} (1.7.10), resolved strictly through {@link SymbolTable} using canonical
     * Mojang/MCP internal names with zero hardcoded obfuscated literals.
     */
    public static final class DataLayerAdapter {
        /** Canonical internal name for Minecraft 1.14+ {@code DataLayer}. */
        public static final String CLS_DATA_LAYER = "net/minecraft/world/level/chunk/DataLayer";
        /** Canonical internal name for Minecraft 1.7.10 {@code NibbleArray}. */
        public static final String CLS_NIBBLE_ARRAY = "net/minecraft/world/chunk/NibbleArray";

        private static final Method PRIVATE_LOOKUP_IN = resolvePrivateLookupIn();
        private static final MethodHandles.Lookup CALLER_LOOKUP = MethodHandles.lookup();
        private static final MethodHandles.Lookup PUBLIC_LOOKUP = MethodHandles.publicLookup();

        private static final MethodType MT_BA_O = MethodType.methodType(byte[].class, Object.class);
        private static final MethodType MT_V_OBA = MethodType.methodType(void.class, Object.class, byte[].class);
        private static final MethodType MT_I_O = MethodType.methodType(int.class, Object.class);
        private static final MethodType MT_V_OI = MethodType.methodType(void.class, Object.class, int.class);
        private static final MethodType MT_Z_O = MethodType.methodType(boolean.class, Object.class);
        private static final MethodType MT_I_OIII = MethodType.methodType(
            int.class, Object.class, int.class, int.class, int.class);
        private static final MethodType MT_V_OIIII = MethodType.methodType(
            void.class, Object.class, int.class, int.class, int.class, int.class);

        private final boolean modern;
        private final Class<?> layerClass;
        private final MethodHandle dataGetter;
        private final MethodHandle dataSetter;
        private final MethodHandle defaultValueGetter;
        private final MethodHandle defaultValueSetter;
        private final MethodHandle getDataMethod;
        private final MethodHandle isEmptyMethod;
        private final MethodHandle isHomogenousMethod;
        private final MethodHandle fillMethod;
        private final MethodHandle getMethod;
        private final MethodHandle setMethod;
        private final HostDiagRing diag;
        private final AtomicLong errorCount = new AtomicLong();
        private final AtomicReference<String> lastError = new AtomicReference<String>();

        private DataLayerAdapter(
            boolean modern,
            Class<?> layerClass,
            MethodHandle dataGetter,
            MethodHandle dataSetter,
            MethodHandle defaultValueGetter,
            MethodHandle defaultValueSetter,
            MethodHandle getDataMethod,
            MethodHandle isEmptyMethod,
            MethodHandle isHomogenousMethod,
            MethodHandle fillMethod,
            MethodHandle getMethod,
            MethodHandle setMethod,
            HostDiagRing diag
        ) {
            this.modern = modern;
            this.layerClass = layerClass;
            this.dataGetter = dataGetter;
            this.dataSetter = dataSetter;
            this.defaultValueGetter = defaultValueGetter;
            this.defaultValueSetter = defaultValueSetter;
            this.getDataMethod = getDataMethod;
            this.isEmptyMethod = isEmptyMethod;
            this.isHomogenousMethod = isHomogenousMethod;
            this.fillMethod = fillMethod;
            this.getMethod = getMethod;
            this.setMethod = setMethod;
            this.diag = diag;
        }

        /**
         * Binds the appropriate adapter for {@code symbols.mcCode()} ({@code NibbleArray} below
         * 1.14, {@code DataLayer} for 1.14 and newer).
         */
        public static DataLayerAdapter bind(SymbolTable symbols, ClassLoader loader, HostDiagRing diag) {
            Objects.requireNonNull(symbols, "symbols");
            int mc = symbols.mcCode();
            if (mc > 0 && mc < MC_1_14_DATA_LAYER) {
                return bind17(symbols, loader, diag);
            }
            return bindModern(symbols, loader, diag);
        }

        /** Binds Minecraft 1.7.10 {@code NibbleArray} handles via {@code symbols}. */
        public static DataLayerAdapter bind17(SymbolTable symbols, ClassLoader loader, HostDiagRing diag) {
            Objects.requireNonNull(symbols, "symbols");
            Class<?> cls = loadClassOpt(symbols, loader, CLS_NIBBLE_ARRAY, diag);
            if (cls == null) {
                return new DataLayerAdapter(
                    false, null, null, null, null, null, null, null, null, null, null, null, diag);
            }
            MethodHandles.Lookup priv = privateLookupFor(cls, diag);
            MethodHandle dataGet = adapt(
                bindFieldOpt(symbols, loader, priv, cls, CLS_NIBBLE_ARRAY, "data", byte[].class, true, diag),
                MT_BA_O);
            MethodHandle dataSet = adapt(
                bindFieldOpt(symbols, loader, priv, cls, CLS_NIBBLE_ARRAY, "data", byte[].class, false, diag),
                MT_V_OBA);
            MethodHandle mGet = adapt(
                bindMethodOpt(symbols, loader, priv, cls, CLS_NIBBLE_ARRAY, "get", "(III)I", diag),
                MT_I_OIII);
            MethodHandle mSet = adapt(
                bindMethodOpt(symbols, loader, priv, cls, CLS_NIBBLE_ARRAY, "set", "(IIII)V", diag),
                MT_V_OIIII);
            return new DataLayerAdapter(
                false, cls, dataGet, dataSet, null, null, null, null, null, null, mGet, mSet, diag);
        }

        /** Binds Minecraft 1.14+ / 1.21.1 / 26.1.2 {@code DataLayer} handles via {@code symbols}. */
        public static DataLayerAdapter bindModern(SymbolTable symbols, ClassLoader loader, HostDiagRing diag) {
            Objects.requireNonNull(symbols, "symbols");
            Class<?> cls = loadClassOpt(symbols, loader, CLS_DATA_LAYER, diag);
            if (cls == null) {
                return new DataLayerAdapter(
                    true, null, null, null, null, null, null, null, null, null, null, null, diag);
            }
            MethodHandles.Lookup priv = privateLookupFor(cls, diag);
            MethodHandle dataGet = adapt(
                bindFieldOpt(symbols, loader, priv, cls, CLS_DATA_LAYER, "data", byte[].class, true, diag),
                MT_BA_O);
            MethodHandle dataSet = adapt(
                bindFieldOpt(symbols, loader, priv, cls, CLS_DATA_LAYER, "data", byte[].class, false, diag),
                MT_V_OBA);
            MethodHandle defGet = adapt(
                bindFieldOpt(symbols, loader, priv, cls, CLS_DATA_LAYER, "defaultValue", int.class, true, diag),
                MT_I_O);
            MethodHandle defSet = adapt(
                bindFieldOpt(symbols, loader, priv, cls, CLS_DATA_LAYER, "defaultValue", int.class, false, diag),
                MT_V_OI);
            MethodHandle mGetData = adapt(
                bindMethodOpt(symbols, loader, priv, cls, CLS_DATA_LAYER, "getData", "()[B", diag),
                MT_BA_O);
            MethodHandle mIsEmpty = adapt(
                bindMethodOpt(symbols, loader, priv, cls, CLS_DATA_LAYER, "isEmpty", "()Z", diag),
                MT_Z_O);
            MethodHandle mIsHomo = adapt(
                bindMethodOpt(symbols, loader, priv, cls, CLS_DATA_LAYER, "isDefinitelyHomogenous", "()Z", diag),
                MT_Z_O);
            MethodHandle mFill = adapt(
                bindMethodOpt(symbols, loader, priv, cls, CLS_DATA_LAYER, "fill", "(I)V", diag),
                MT_V_OI);
            MethodHandle mGet = adapt(
                bindMethodOpt(symbols, loader, priv, cls, CLS_DATA_LAYER, "get", "(III)I", diag),
                MT_I_OIII);
            MethodHandle mSet = adapt(
                bindMethodOpt(symbols, loader, priv, cls, CLS_DATA_LAYER, "set", "(IIII)V", diag),
                MT_V_OIIII);
            return new DataLayerAdapter(
                true, cls, dataGet, dataSet, defGet, defSet, mGetData, mIsEmpty, mIsHomo, mFill, mGet, mSet, diag);
        }

        /** Returns {@code true} when this adapter targets 1.14+ {@code DataLayer}. */
        public boolean isModern() {
            return modern;
        }

        /** Returns the resolved target class, or {@code null} if unresolved. */
        public Class<?> layerClass() {
            return layerClass;
        }

        /** Returns {@code true} when the minimum backing-array handle was resolved. */
        public boolean isBound() {
            return layerClass != null && (dataGetter != null || getDataMethod != null);
        }

        /** Returns the total number of reflective invocation errors observed by this adapter. */
        public long errorCount() {
            return errorCount.get();
        }

        /** Returns the most recent reflective error message, or {@code null} if none occurred. */
        public String lastError() {
            return lastError.get();
        }

        /**
         * Returns the backing {@code byte[2048]} without forcing materialization of a homogeneous
         * {@code DataLayer}, or {@code null} when absent, empty, or homogeneous.
         */
        public byte[] peekData(Object layer) {
            if (layer == null || layerClass == null || !layerClass.isInstance(layer)) {
                return null;
            }
            try {
                if (modern) {
                    if (isEmptyMethod != null && (boolean) isEmptyMethod.invokeExact(layer)) {
                        return null;
                    }
                    if (isHomogenousMethod != null && (boolean) isHomogenousMethod.invokeExact(layer)) {
                        return null;
                    }
                }
                if (dataGetter != null) {
                    byte[] raw = (byte[]) dataGetter.invokeExact(layer);
                    return (raw != null && raw.length >= NIBBLE_ARRAY_BYTES) ? raw : null;
                }
            } catch (Throwable t) {
                recordFailure("peekData", t);
            }
            return null;
        }

        /**
         * Returns the uniform fill level {@code 0..15} when {@code layer} is empty or definitely
         * homogeneous, or {@code -1} when materialized, mixed, or null.
         */
        public int getUniformLevel(Object layer) {
            if (layer == null || layerClass == null || !layerClass.isInstance(layer)) {
                return -1;
            }
            try {
                if (modern) {
                    if (isEmptyMethod != null && (boolean) isEmptyMethod.invokeExact(layer)) {
                        return 0;
                    }
                    if (isHomogenousMethod != null && (boolean) isHomogenousMethod.invokeExact(layer)) {
                        if (defaultValueGetter != null) {
                            return ((int) defaultValueGetter.invokeExact(layer)) & MAX_LIGHT;
                        }
                        if (getMethod != null) {
                            return ((int) getMethod.invokeExact(layer, 0, 0, 0)) & MAX_LIGHT;
                        }
                        return 0;
                    }
                }
                if (dataGetter != null) {
                    byte[] raw = (byte[]) dataGetter.invokeExact(layer);
                    if (raw == null) {
                        if (defaultValueGetter != null) {
                            return ((int) defaultValueGetter.invokeExact(layer)) & MAX_LIGHT;
                        }
                        return 0;
                    }
                    return raw.length >= NIBBLE_ARRAY_BYTES ? uniformValue(raw) : -1;
                }
            } catch (Throwable t) {
                recordFailure("getUniformLevel", t);
            }
            return -1;
        }

        /**
         * Returns a writable {@code byte[2048]} backing {@code layer}, materializing a homogeneous
         * {@code DataLayer} if needed, or {@code null} when unavailable.
         */
        public byte[] getOrCreateData(Object layer) {
            if (layer == null || layerClass == null || !layerClass.isInstance(layer)) {
                return null;
            }
            try {
                if (dataGetter != null) {
                    byte[] raw = (byte[]) dataGetter.invokeExact(layer);
                    if (raw != null && raw.length >= NIBBLE_ARRAY_BYTES) {
                        return raw;
                    }
                }
                if (getDataMethod != null) {
                    byte[] raw = (byte[]) getDataMethod.invokeExact(layer);
                    if (raw != null && raw.length >= NIBBLE_ARRAY_BYTES) {
                        return raw;
                    }
                }
                if (dataSetter != null) {
                    int fill = defaultValueGetter != null
                        ? (((int) defaultValueGetter.invokeExact(layer)) & MAX_LIGHT)
                        : 0;
                    byte[] fresh = new byte[NIBBLE_ARRAY_BYTES];
                    if (fill != 0) {
                        fillNibble(fresh, fill);
                    }
                    dataSetter.invokeExact(layer, fresh);
                    return fresh;
                }
            } catch (Throwable t) {
                recordFailure("getOrCreateData", t);
            }
            return null;
        }

        /**
         * Sets {@code layer} to a uniform {@code level} ({@code 0..15}), using vanilla
         * {@code fill(int)} or dropping the array when supported. Returns {@code true} on success.
         */
        public boolean fillUniform(Object layer, int level) {
            if (layer == null || layerClass == null || !layerClass.isInstance(layer)) {
                return false;
            }
            int clamped = clampLight(level);
            try {
                if (modern && fillMethod != null) {
                    fillMethod.invokeExact(layer, clamped);
                    return true;
                }
                if (modern && dataSetter != null && defaultValueSetter != null) {
                    dataSetter.invokeExact(layer, (byte[]) null);
                    defaultValueSetter.invokeExact(layer, clamped);
                    return true;
                }
                byte[] raw = getOrCreateData(layer);
                if (raw != null) {
                    fillNibble(raw, clamped);
                    return true;
                }
            } catch (Throwable t) {
                recordFailure("fillUniform", t);
            }
            return false;
        }

        /** Reads the nibble at section-local {@code (x, y, z)} from {@code layer}. */
        public int get(Object layer, int x, int y, int z) {
            byte[] raw = peekData(layer);
            if (raw != null) {
                return getNibble(raw, x, y, z);
            }
            int uniform = getUniformLevel(layer);
            if (uniform >= 0) {
                return uniform;
            }
            if (layer != null && layerClass != null && layerClass.isInstance(layer) && getMethod != null) {
                try {
                    return ((int) getMethod.invokeExact(layer, x & 15, y & 15, z & 15)) & MAX_LIGHT;
                } catch (Throwable t) {
                    recordFailure("get", t);
                }
            }
            return 0;
        }

        /** Writes {@code level} ({@code 0..15}) at section-local {@code (x, y, z)} into {@code layer}. */
        public boolean set(Object layer, int x, int y, int z, int level) {
            int clamped = clampLight(level);
            byte[] raw = getOrCreateData(layer);
            if (raw != null) {
                setNibble(raw, x, y, z, clamped);
                return true;
            }
            if (layer != null && layerClass != null && layerClass.isInstance(layer) && setMethod != null) {
                try {
                    setMethod.invokeExact(layer, x & 15, y & 15, z & 15, clamped);
                    return true;
                } catch (Throwable t) {
                    recordFailure("set", t);
                }
            }
            return false;
        }

        private void recordFailure(String op, Throwable t) {
            if (t instanceof Error) {
                throw (Error) t;
            }
            errorCount.incrementAndGet();
            String msg = "DataLayerAdapter." + op + " failed: " + t;
            lastError.set(msg);
            if (diag != null) {
                diag.warn("VESSEL_LIGHT_ADAPTER_ERR", msg);
            }
        }

        private static MethodHandle adapt(MethodHandle raw, MethodType target) {
            return raw == null ? null : raw.asType(target);
        }

        private static Method resolvePrivateLookupIn() {
            try {
                return MethodHandles.class.getMethod(
                    "privateLookupIn", Class.class, MethodHandles.Lookup.class);
            } catch (NoSuchMethodException e) {
                return null;
            }
        }

        private static MethodHandles.Lookup privateLookupFor(Class<?> target, HostDiagRing diag) {
            if (PRIVATE_LOOKUP_IN == null) {
                return PUBLIC_LOOKUP;
            }
            try {
                return (MethodHandles.Lookup) PRIVATE_LOOKUP_IN.invoke(null, target, CALLER_LOOKUP);
            } catch (ReflectiveOperationException | SecurityException | IllegalArgumentException e) {
                if (diag != null) {
                    diag.info("VESSEL_LIGHT_LOOKUP", "privateLookupIn skipped for " + target.getName() + ": " + e);
                }
                return PUBLIC_LOOKUP;
            }
        }

        private static Class<?> loadClassOpt(
            SymbolTable symbols, ClassLoader loader, String mojangInternal, HostDiagRing diag
        ) {
            String mapped = symbols.findClass(mojangInternal);
            if (mapped == null) {
                return null;
            }
            try {
                return Class.forName(mapped.replace('/', '.'), false, loader);
            } catch (ClassNotFoundException | LinkageError e) {
                if (diag != null) {
                    diag.info("VESSEL_LIGHT_CLASS_MISS", "Class absent: " + mapped + " (" + e + ")");
                }
                return null;
            }
        }

        private static MethodHandle bindFieldOpt(
            SymbolTable symbols,
            ClassLoader loader,
            MethodHandles.Lookup priv,
            Class<?> ownerClass,
            String ownerInternal,
            String fieldName,
            Class<?> fieldType,
            boolean isGetter,
            HostDiagRing diag
        ) {
            try {
                return isGetter
                    ? symbols.bindFieldGetter(loader, priv, ownerInternal, fieldName, fieldType, false)
                    : symbols.bindFieldSetter(loader, priv, ownerInternal, fieldName, fieldType, false);
            } catch (IllegalStateException firstErr) {
                SymbolTable.Entry entry = symbols.findField(ownerInternal, fieldName);
                if (entry == null) {
                    return null;
                }
                Field f = findDeclaredFieldHierarchy(ownerClass, entry.name());
                if (f == null || !fieldType.isAssignableFrom(f.getType())) {
                    if (diag != null) {
                        diag.info(
                            "VESSEL_LIGHT_FIELD_MISS",
                            "Field absent: " + ownerInternal + "." + fieldName + " (" + firstErr.getMessage() + ")");
                    }
                    return null;
                }
                try {
                    f.setAccessible(true);
                    return isGetter ? CALLER_LOOKUP.unreflectGetter(f) : CALLER_LOOKUP.unreflectSetter(f);
                } catch (IllegalAccessException | RuntimeException e) {
                    if (diag != null) {
                        diag.info(
                            "VESSEL_LIGHT_FIELD_FAIL",
                            "Cannot unreflect " + ownerInternal + "." + fieldName + ": " + e);
                    }
                    return null;
                }
            }
        }

        private static MethodHandle bindMethodOpt(
            SymbolTable symbols,
            ClassLoader loader,
            MethodHandles.Lookup priv,
            Class<?> ownerClass,
            String ownerInternal,
            String methodName,
            String desc,
            HostDiagRing diag
        ) {
            try {
                return symbols.bindMethod(loader, priv, ownerInternal, methodName, desc, false);
            } catch (IllegalStateException firstErr) {
                SymbolTable.Entry entry = symbols.findMethod(ownerInternal, methodName, desc);
                if (entry == null) {
                    return null;
                }
                String obfDesc = entry.desc().isEmpty() ? desc : entry.desc();
                try {
                    Class<?>[] params = MethodType.fromMethodDescriptorString(obfDesc, loader).parameterArray();
                    Method m = findDeclaredMethodHierarchy(ownerClass, entry.name(), params);
                    if (m == null) {
                        if (diag != null) {
                            diag.info(
                                "VESSEL_LIGHT_METHOD_MISS",
                                "Method absent: " + ownerInternal + "." + methodName + desc
                                    + " (" + firstErr.getMessage() + ")");
                        }
                        return null;
                    }
                    m.setAccessible(true);
                    return CALLER_LOOKUP.unreflect(m);
                } catch (ReflectiveOperationException | RuntimeException | LinkageError e) {
                    if (diag != null) {
                        diag.info(
                            "VESSEL_LIGHT_METHOD_FAIL",
                            "Cannot unreflect " + ownerInternal + "." + methodName + desc + ": " + e);
                    }
                    return null;
                }
            }
        }

        private static Field findDeclaredFieldHierarchy(Class<?> start, String name) {
            for (Class<?> cur = start; cur != null; cur = cur.getSuperclass()) {
                try {
                    return cur.getDeclaredField(name);
                } catch (NoSuchFieldException e) {
                    // Walk superclass chain.
                }
            }
            return null;
        }

        private static Method findDeclaredMethodHierarchy(Class<?> start, String name, Class<?>[] params) {
            for (Class<?> cur = start; cur != null; cur = cur.getSuperclass()) {
                try {
                    return cur.getDeclaredMethod(name, params);
                } catch (NoSuchMethodException e) {
                    // Walk superclass chain.
                }
            }
            return null;
        }
    }

    /**
     * Block-light property oracle supplied by a host world when wrapping live vanilla
     * {@code DataLayer} / {@code NibbleArray} instances through
     * {@link LevelLightEngineBridge#createDataLayerStore(Object, BlockLightOracle)}.
     */
    public interface BlockLightOracle {
        /** Returns emitted block light {@code 0..15} at world block coordinates {@code (wx, wy, wz)}. */
        int getBlockEmission(int wx, int wy, int wz);

        /** Returns light opacity {@code 0..15} at world block coordinates {@code (wx, wy, wz)}. */
        int getBlockOpacity(int wx, int wy, int wz);

        /**
         * Returns the 6-bit directional face occlusion mask ({@link #OCCLUDE_DOWN} through
         * {@link #OCCLUDE_EAST}) for partial-occlusion blocks, or {@link #OCCLUDE_NONE}.
         */
        default int getOcclusionMask(int wx, int wy, int wz) {
            return OCCLUDE_NONE;
        }

        /** Returns {@code true} when chunk section {@code (sx, sy, sz)} is known to contain only air. */
        default boolean isSectionEmpty(int sx, int sy, int sz) {
            return false;
        }

        /** Called once per modified section after a light update flushes its window. */
        default void markSectionDirty(boolean isSky, int sx, int sy, int sz) {}
    }

    /**
     * {@link SymbolTable}-bound live adapter bridging vanilla Minecraft 1.21.1 and 26.1.2
     * {@code LevelLightEngine} ({@code runLightUpdates()I}, {@code checkBlock(BlockPos)V}) onto
     * {@link VesselLightEngine} while reading and writing section nibbles through
     * {@link DataLayerAdapter} ({@link DataLayerAdapter#bindModern} on 1.14+,
     * {@link DataLayerAdapter#bind17} on 1.7.10).
     *
     * <p>Strictly fails open whenever disabled, closed, missing any required handle, missing an
     * attached {@link VesselLightEngine} or {@link SectionLightStore}, or given a mismatched host
     * instance: {@link #runLightUpdates} returns {@code -1} and {@link #checkBlock} returns
     * {@code false} so the caller falls through cleanly to vanilla.
     */
    public static final class LevelLightEngineBridge implements AutoCloseable {
        /** Canonical internal name for {@code LevelLightEngine} (1.14+). */
        public static final String CLS_LEVEL_LIGHT_ENGINE =
            "net/minecraft/world/level/lighting/LevelLightEngine";
        /** Canonical internal name for {@code LayerLightEventListener} (1.14+). */
        public static final String CLS_LAYER_LIGHT_EVENT_LISTENER =
            "net/minecraft/world/level/lighting/LayerLightEventListener";
        /** Canonical internal name for {@code LightLayer} (1.14+). */
        public static final String CLS_LIGHT_LAYER = "net/minecraft/world/level/LightLayer";
        /** Canonical internal name for {@code BlockPos}. */
        public static final String CLS_BLOCK_POS = "net/minecraft/core/BlockPos";
        /** Canonical internal name for {@code SectionPos}. */
        public static final String CLS_SECTION_POS = "net/minecraft/core/SectionPos";

        /** Return value from {@link #runLightUpdates} signaling fail-open fallthrough to vanilla. */
        public static final int FAIL_OPEN = -1;
        /** Default maximum number of queued {@link #checkBlock} coordinates before failing open. */
        public static final int DEFAULT_MAX_PENDING = 65_536;
        private static final int INITIAL_PENDING_CAP = 64;
        private static final int MAX_RETAINED_PENDING_CAP = 4096;
        private static final int ENQUEUE_OK = 0;
        private static final int ENQUEUE_OVERFLOW = 1;
        private static final int ENQUEUE_FAIL_OPEN = 2;

        private static final String DESC_CHECK_BLOCK = "(L" + CLS_BLOCK_POS + ";)V";
        private static final String DESC_GET_LAYER_LISTENER =
            "(L" + CLS_LIGHT_LAYER + ";)L" + CLS_LAYER_LIGHT_EVENT_LISTENER + ";";
        private static final String DESC_GET_DATA_LAYER =
            "(L" + CLS_SECTION_POS + ";)L" + DataLayerAdapter.CLS_DATA_LAYER + ";";
        private static final String DESC_SECTION_POS_OF = "(III)L" + CLS_SECTION_POS + ";";

        private static final MethodType MT_I_O = MethodType.methodType(int.class, Object.class);
        private static final MethodType MT_J_O = MethodType.methodType(long.class, Object.class);
        private static final MethodType MT_V_OO = MethodType.methodType(void.class, Object.class, Object.class);
        private static final MethodType MT_O_OO = MethodType.methodType(Object.class, Object.class, Object.class);
        private static final MethodType MT_O_III =
            MethodType.methodType(Object.class, int.class, int.class, int.class);

        private final int mcCode;
        private final boolean modern;
        private final DataLayerAdapter dataLayerAdapter;
        private final Class<?> levelLightEngineClass;
        private final MethodHandle runLightUpdatesHandle;
        private final MethodHandle checkBlockHandle;
        private final MethodHandle getLayerListenerHandle;
        private final MethodHandle getDataLayerDataHandle;
        private final MethodHandle sectionPosOfHandle;
        private final Object lightLayerSky;
        private final Object lightLayerBlock;
        private final Class<?> blockPosClass;
        private final MethodHandle blockPosCtorHandle;
        private final MethodHandle blockPosAsLongHandle;
        private final MethodHandle blockPosGetXHandle;
        private final MethodHandle blockPosGetYHandle;
        private final MethodHandle blockPosGetZHandle;
        private final int maxPending;
        private final HostDiagRing diag;

        private final Object drainLock = new Object();
        private final Object pendingLock = new Object();
        private volatile boolean inDrain;
        private int[] pendingX;
        private int[] pendingY;
        private int[] pendingZ;
        private int pendingHead;
        private int pendingTail;
        private int pendingCount;
        private long pendingEpoch;
        private long worldEpoch;
        private boolean vanillaPending;

        private volatile VesselLightEngine engine;
        private volatile SectionLightStore sectionStore;
        private volatile boolean enabled = true;
        private volatile boolean skyLightEnabled = true;
        private volatile boolean closed;

        private final AtomicLong handledUpdates = new AtomicLong();
        private final AtomicLong failOpenCount = new AtomicLong();
        private final AtomicLong errorCount = new AtomicLong();
        private final AtomicReference<String> lastError = new AtomicReference<String>();

        private LevelLightEngineBridge(
            int mcCode,
            boolean modern,
            DataLayerAdapter dataLayerAdapter,
            Class<?> levelLightEngineClass,
            MethodHandle runLightUpdatesHandle,
            MethodHandle checkBlockHandle,
            MethodHandle getLayerListenerHandle,
            MethodHandle getDataLayerDataHandle,
            MethodHandle sectionPosOfHandle,
            Object lightLayerSky,
            Object lightLayerBlock,
            Class<?> blockPosClass,
            MethodHandle blockPosCtorHandle,
            MethodHandle blockPosAsLongHandle,
            MethodHandle blockPosGetXHandle,
            MethodHandle blockPosGetYHandle,
            MethodHandle blockPosGetZHandle,
            int maxPending,
            HostDiagRing diag
        ) {
            this.mcCode = mcCode;
            this.modern = modern;
            this.dataLayerAdapter = dataLayerAdapter;
            this.levelLightEngineClass = levelLightEngineClass;
            this.runLightUpdatesHandle = runLightUpdatesHandle;
            this.checkBlockHandle = checkBlockHandle;
            this.getLayerListenerHandle = getLayerListenerHandle;
            this.getDataLayerDataHandle = getDataLayerDataHandle;
            this.sectionPosOfHandle = sectionPosOfHandle;
            this.lightLayerSky = lightLayerSky;
            this.lightLayerBlock = lightLayerBlock;
            this.blockPosClass = blockPosClass;
            this.blockPosCtorHandle = blockPosCtorHandle;
            this.blockPosAsLongHandle = blockPosAsLongHandle;
            this.blockPosGetXHandle = blockPosGetXHandle;
            this.blockPosGetYHandle = blockPosGetYHandle;
            this.blockPosGetZHandle = blockPosGetZHandle;
            this.maxPending = maxPending;
            this.diag = diag;
        }

        /** Binds {@code LevelLightEngine} and {@link DataLayerAdapter} handles using {@code symbols}. */
        public static LevelLightEngineBridge bind(SymbolTable symbols, ClassLoader loader) {
            return bind(symbols, loader, DEFAULT_MAX_PENDING, null);
        }

        /** Binds {@code LevelLightEngine} and {@link DataLayerAdapter} handles with optional diagnostics. */
        public static LevelLightEngineBridge bind(SymbolTable symbols, ClassLoader loader, HostDiagRing diag) {
            return bind(symbols, loader, DEFAULT_MAX_PENDING, diag);
        }

        /**
         * Binds {@code LevelLightEngine} and {@link DataLayerAdapter} handles with an explicit
         * pending-queue bound ({@code maxPending >= 1}).
         */
        public static LevelLightEngineBridge bind(
            SymbolTable symbols,
            ClassLoader loader,
            int maxPending,
            HostDiagRing diag
        ) {
            Objects.requireNonNull(symbols, "symbols");
            if (maxPending < 1) {
                throw new IllegalArgumentException("maxPending must be >= 1, got " + maxPending);
            }
            ClassLoader cl = loader != null ? loader : LevelLightEngineBridge.class.getClassLoader();
            int mc = symbols.mcCode();
            boolean isModern = !(mc > 0 && mc < MC_1_14_DATA_LAYER);
            DataLayerAdapter adapter = isModern
                ? DataLayerAdapter.bindModern(symbols, cl, diag)
                : DataLayerAdapter.bind17(symbols, cl, diag);
            if (!isModern) {
                return new LevelLightEngineBridge(
                    mc, false, adapter,
                    null, null, null, null, null, null, null, null,
                    null, null, null, null, null, null,
                    maxPending, diag
                );
            }

            Class<?> lleCls = DataLayerAdapter.loadClassOpt(symbols, cl, CLS_LEVEL_LIGHT_ENGINE, diag);
            MethodHandle mRun = null;
            MethodHandle mCheck = null;
            MethodHandle mGetListener = null;
            if (lleCls != null) {
                MethodHandles.Lookup llePriv = DataLayerAdapter.privateLookupFor(lleCls, diag);
                mRun = adaptOpt(
                    DataLayerAdapter.bindMethodOpt(
                        symbols, cl, llePriv, lleCls, CLS_LEVEL_LIGHT_ENGINE,
                        "runLightUpdates", "()I", diag),
                    MT_I_O, diag, "LevelLightEngine.runLightUpdates");
                mCheck = adaptOpt(
                    DataLayerAdapter.bindMethodOpt(
                        symbols, cl, llePriv, lleCls, CLS_LEVEL_LIGHT_ENGINE,
                        "checkBlock", DESC_CHECK_BLOCK, diag),
                    MT_V_OO, diag, "LevelLightEngine.checkBlock");
                mGetListener = adaptOpt(
                    DataLayerAdapter.bindMethodOpt(
                        symbols, cl, llePriv, lleCls, CLS_LEVEL_LIGHT_ENGINE,
                        "getLayerListener", DESC_GET_LAYER_LISTENER, diag),
                    MT_O_OO, diag, "LevelLightEngine.getLayerListener");
            }

            Class<?> listenerCls = DataLayerAdapter.loadClassOpt(
                symbols, cl, CLS_LAYER_LIGHT_EVENT_LISTENER, diag);
            MethodHandle mGetDataLayer = null;
            if (listenerCls != null) {
                MethodHandles.Lookup listenerPriv = DataLayerAdapter.privateLookupFor(listenerCls, diag);
                mGetDataLayer = adaptOpt(
                    DataLayerAdapter.bindMethodOpt(
                        symbols, cl, listenerPriv, listenerCls, CLS_LAYER_LIGHT_EVENT_LISTENER,
                        "getDataLayerData", DESC_GET_DATA_LAYER, diag),
                    MT_O_OO, diag, "LayerLightEventListener.getDataLayerData");
            }

            Class<?> sectionPosCls = DataLayerAdapter.loadClassOpt(symbols, cl, CLS_SECTION_POS, diag);
            MethodHandle mSectionPosOf = null;
            if (sectionPosCls != null) {
                mSectionPosOf = bindStaticMethodOpt(
                    symbols, cl, sectionPosCls, CLS_SECTION_POS, "of", DESC_SECTION_POS_OF, MT_O_III, diag);
            }

            Object skyLayer = null;
            Object blockLayer = null;
            Class<?> lightLayerCls = resolveInitializedClassOpt(symbols, cl, CLS_LIGHT_LAYER, diag);
            if (lightLayerCls != null) {
                skyLayer = readLightLayerConstant(symbols, cl, lightLayerCls, "SKY", 0, diag);
                blockLayer = readLightLayerConstant(symbols, cl, lightLayerCls, "BLOCK", 1, diag);
            }

            Class<?> blockPosCls = DataLayerAdapter.loadClassOpt(symbols, cl, CLS_BLOCK_POS, diag);
            MethodHandle mBpCtor = null;
            MethodHandle mBpAsLong = null;
            MethodHandle mBpGetX = null;
            MethodHandle mBpGetY = null;
            MethodHandle mBpGetZ = null;
            if (blockPosCls != null) {
                MethodHandles.Lookup bpPriv = DataLayerAdapter.privateLookupFor(blockPosCls, diag);
                mBpCtor = bindCtorOpt(symbols, cl, blockPosCls, CLS_BLOCK_POS, "(III)V", MT_O_III, diag);
                mBpAsLong = adaptOpt(
                    DataLayerAdapter.bindMethodOpt(
                        symbols, cl, bpPriv, blockPosCls, CLS_BLOCK_POS, "asLong", "()J", diag),
                    MT_J_O, diag, "BlockPos.asLong");
                mBpGetX = adaptOpt(
                    DataLayerAdapter.bindMethodOpt(
                        symbols, cl, bpPriv, blockPosCls, CLS_BLOCK_POS, "getX", "()I", diag),
                    MT_I_O, diag, "BlockPos.getX");
                mBpGetY = adaptOpt(
                    DataLayerAdapter.bindMethodOpt(
                        symbols, cl, bpPriv, blockPosCls, CLS_BLOCK_POS, "getY", "()I", diag),
                    MT_I_O, diag, "BlockPos.getY");
                mBpGetZ = adaptOpt(
                    DataLayerAdapter.bindMethodOpt(
                        symbols, cl, bpPriv, blockPosCls, CLS_BLOCK_POS, "getZ", "()I", diag),
                    MT_I_O, diag, "BlockPos.getZ");
            }

            return new LevelLightEngineBridge(
                mc, true, adapter,
                lleCls, mRun, mCheck, mGetListener, mGetDataLayer, mSectionPosOf, skyLayer, blockLayer,
                blockPosCls, mBpCtor, mBpAsLong, mBpGetX, mBpGetY, mBpGetZ,
                maxPending, diag
            );
        }

        /** Returns the packed {@code mcCode} from the {@link SymbolTable} used to bind this bridge. */
        public int mcCode() {
            return mcCode;
        }

        /** Returns {@code true} when bound for Minecraft 1.14+ ({@code LevelLightEngine} / {@code DataLayer}). */
        public boolean isModern() {
            return modern;
        }

        /** Returns the underlying {@link DataLayerAdapter} ({@code bindModern} or {@code bind17}). */
        public DataLayerAdapter dataLayerAdapter() {
            return dataLayerAdapter;
        }

        /** Returns the resolved {@code LevelLightEngine} class, or {@code null} when unbound. */
        public Class<?> levelLightEngineClass() {
            return levelLightEngineClass;
        }

        /** Returns {@code true} when the underlying {@link DataLayerAdapter} is bound. */
        public boolean isDataLayerBound() {
            return dataLayerAdapter.isBound();
        }

        /**
         * Returns {@code true} when {@code LevelLightEngine}, {@code runLightUpdates()I},
         * {@code checkBlock(BlockPos)V}, and {@link DataLayerAdapter} are all bound.
         */
        public boolean isBound() {
            return levelLightEngineClass != null
                && runLightUpdatesHandle != null
                && checkBlockHandle != null
                && dataLayerAdapter.isBound();
        }

        /** Returns {@code true} when {@code BlockPos} coordinate extraction handles are bound. */
        public boolean isBlockPosBound() {
            return blockPosClass != null
                && ((blockPosGetXHandle != null && blockPosGetYHandle != null && blockPosGetZHandle != null)
                    || blockPosAsLongHandle != null);
        }

        /**
         * Returns {@code true} when {@code getLayerListener}, {@code getDataLayerData},
         * {@code SectionPos.of}, {@code LightLayer.SKY}/{@code BLOCK}, and {@link DataLayerAdapter}
         * are all bound.
         */
        public boolean isLayerLookupBound() {
            return levelLightEngineClass != null
                && getLayerListenerHandle != null
                && getDataLayerDataHandle != null
                && sectionPosOfHandle != null
                && lightLayerSky != null
                && lightLayerBlock != null
                && dataLayerAdapter.isBound();
        }

        /** Returns {@code true} when enabled and not closed. */
        public boolean isEnabled() {
            return enabled && !closed;
        }

        /** Enables or disables interception. Disabling drops queued pending coordinates. */
        public void setEnabled(boolean value) {
            synchronized (pendingLock) {
                if (closed) {
                    return;
                }
                this.enabled = value;
                if (!value) {
                    clearPendingLocked(false, false);
                }
            }
        }

        /** Returns {@code true} when {@link #runLightUpdates} also propagates sky light. */
        public boolean isSkyLightEnabled() {
            return skyLightEnabled;
        }

        /** Controls whether {@link #runLightUpdates} runs sky-light updates alongside block light. */
        public void setSkyLightEnabled(boolean value) {
            this.skyLightEnabled = value;
        }

        /** Returns the attached {@link VesselLightEngine}, or {@code null} when unset. */
        public VesselLightEngine engine() {
            return engine;
        }

        /** Attaches (or clears when {@code null}) the {@link VesselLightEngine} used by this bridge. */
        public void setEngine(VesselLightEngine engine) {
            synchronized (pendingLock) {
                if (closed) {
                    return;
                }
                boolean changed = this.engine != engine;
                this.engine = engine;
                if (engine == null) {
                    clearPendingLocked(false, false);
                } else if (changed) {
                    pendingEpoch++;
                }
            }
        }

        /** Returns the attached {@link SectionLightStore}, or {@code null} when unset. */
        public SectionLightStore sectionStore() {
            return sectionStore;
        }

        /** Attaches (or clears when {@code null}) the {@link SectionLightStore} used by this bridge. */
        public void setSectionStore(SectionLightStore store) {
            synchronized (pendingLock) {
                if (closed) {
                    return;
                }
                boolean changed = this.sectionStore != store;
                this.sectionStore = store;
                if (store == null) {
                    clearPendingLocked(false, false);
                } else if (changed) {
                    pendingEpoch++;
                }
            }
        }

        /** Convenience attaching both {@code engine} and {@code store}. */
        public void attach(VesselLightEngine engine, SectionLightStore store) {
            synchronized (pendingLock) {
                if (closed) {
                    return;
                }
                boolean changed = this.engine != engine || this.sectionStore != store;
                this.engine = engine;
                this.sectionStore = store;
                if (engine == null || store == null) {
                    clearPendingLocked(false, false);
                } else if (changed) {
                    pendingEpoch++;
                }
            }
        }

        /** Returns the current number of queued block positions awaiting {@link #runLightUpdates}. */
        public int pendingCount() {
            synchronized (pendingLock) {
                return pendingCount;
            }
        }

        /** Returns the configured upper bound on queued block positions. */
        public int maxPending() {
            return maxPending;
        }

        /** Clears all queued block positions and releases oversized ring backing arrays. */
        public void clearPending() {
            synchronized (pendingLock) {
                clearPendingLocked(false, false);
            }
        }

        /** Clears queued updates and pending vanilla-fallback state on world unload. */
        public void onWorldUnload() {
            synchronized (pendingLock) {
                clearPendingLocked(true, false);
            }
        }

        /** Clears queued updates and pending vanilla-fallback state when {@code expected} is still attached. */
        void onWorldUnloadIfEngine(VesselLightEngine expected) {
            synchronized (pendingLock) {
                if (expected != null && this.engine == expected) {
                    clearPendingLocked(true, false);
                }
            }
        }

        /** Disables the bridge, detaches engine and section store, and clears queued updates. */
        @Override
        public void close() {
            synchronized (pendingLock) {
                closed = true;
                enabled = false;
                engine = null;
                sectionStore = null;
                clearPendingLocked(true, true);
            }
        }

        private void clearPendingLocked(boolean clearVanilla, boolean releaseAll) {
            pendingHead = 0;
            pendingTail = 0;
            pendingCount = 0;
            pendingEpoch++;
            if (clearVanilla) {
                worldEpoch++;
                vanillaPending = false;
            }
            if (releaseAll || (pendingX != null && pendingX.length > MAX_RETAINED_PENDING_CAP)) {
                pendingX = null;
                pendingY = null;
                pendingZ = null;
            }
        }

        /** Returns cumulative block updates executed by {@link #runLightUpdates}. */
        public long handledUpdates() {
            return handledUpdates.get();
        }

        /** Returns cumulative fail-open fallbacks returned to vanilla. */
        public long failOpenCount() {
            return failOpenCount.get();
        }

        /** Returns cumulative reflective or store error count recorded by this bridge. */
        public long errorCount() {
            return errorCount.get();
        }

        /** Returns the most recent error message, or {@code null} if none occurred. */
        public String lastError() {
            return lastError.get();
        }

        /**
         * Intercepts {@code LevelLightEngine.checkBlock(BlockPos)V}. Returns {@code true} if the
         * position was accepted and queued for {@link #runLightUpdates}, or {@code false} to fail
         * open to vanilla whenever disabled, unbound, missing a store/engine, mismatched, or full.
         */
        public boolean checkBlock(Object levelLightEngine, Object blockPos) {
            boolean validLle = isValidLightEngineInstance(levelLightEngine);
            boolean maybeValidPos = blockPos != null
                && (blockPosClass == null || blockPosClass.isInstance(blockPos));
            long callEpoch;
            long callWorldEpoch;
            synchronized (pendingLock) {
                callEpoch = this.pendingEpoch;
                callWorldEpoch = this.worldEpoch;
                if (!canHandle(levelLightEngine, this.engine, this.sectionStore)
                    || !isBlockPosBound()
                    || blockPos == null
                    || !blockPosClass.isInstance(blockPos)) {
                    if (validLle && maybeValidPos && !closed) {
                        vanillaPending = true;
                    }
                    failOpenCount.incrementAndGet();
                    return false;
                }
            }
            int wx;
            int wy;
            int wz;
            try {
                if (blockPosGetXHandle != null && blockPosGetYHandle != null && blockPosGetZHandle != null) {
                    wx = (int) blockPosGetXHandle.invokeExact(blockPos);
                    wy = (int) blockPosGetYHandle.invokeExact(blockPos);
                    wz = (int) blockPosGetZHandle.invokeExact(blockPos);
                } else {
                    long packed = (long) blockPosAsLongHandle.invokeExact(blockPos);
                    wx = WorldEventGate.unpackX(packed);
                    wy = WorldEventGate.unpackY(packed);
                    wz = WorldEventGate.unpackZ(packed);
                }
            } catch (Throwable t) {
                recordFailure("checkBlock.unpackPos", t);
                handoffOverflowToVanilla(levelLightEngine, callEpoch, callWorldEpoch);
                failOpenCount.incrementAndGet();
                return false;
            }
            return enqueueOrHandoff(levelLightEngine, wx, wy, wz, callEpoch, callWorldEpoch);
        }

        /**
         * Primitive-coordinate {@code checkBlock} entry point. Returns {@code true} if queued, or
         * {@code false} to fail open to vanilla.
         */
        public boolean checkBlock(Object levelLightEngine, int wx, int wy, int wz) {
            int status;
            long callEpoch;
            long callWorldEpoch;
            synchronized (pendingLock) {
                callEpoch = this.pendingEpoch;
                callWorldEpoch = this.worldEpoch;
                if (!canHandle(levelLightEngine, this.engine, this.sectionStore)) {
                    if (isValidLightEngineInstance(levelLightEngine) && !closed) {
                        vanillaPending = true;
                    }
                    failOpenCount.incrementAndGet();
                    return false;
                }
                status = enqueuePendingLocked(wx, wy, wz);
            }
            if (status == ENQUEUE_OK) {
                return true;
            }
            if (status == ENQUEUE_OVERFLOW) {
                handoffOverflowToVanilla(levelLightEngine, callEpoch, callWorldEpoch);
            }
            failOpenCount.incrementAndGet();
            return false;
        }

        /**
         * Drains all queued {@link #checkBlock} positions through the attached
         * {@link VesselLightEngine} and {@link SectionLightStore}. Returns the number of processed
         * updates ({@code >= 0}), or {@link #FAIL_OPEN} ({@code -1}) when any required handle,
         * engine, or section store is missing, disabled, fails, or when vanilla has pending
         * fail-open work to drain.
         */
        public int runLightUpdates(Object levelLightEngine) {
            return runLightUpdates(levelLightEngine, Integer.MAX_VALUE);
        }

        /**
         * Drains up to {@code maxUpdates} queued positions (non-positive values drain all) through
         * the attached engine and store, returning {@code >= 0} on success or {@link #FAIL_OPEN}.
         */
        public int runLightUpdates(Object levelLightEngine, int maxUpdates) {
            VesselLightEngine targetEngine;
            SectionLightStore targetStore;
            long drainEpoch;
            synchronized (pendingLock) {
                targetEngine = this.engine;
                targetStore = this.sectionStore;
                drainEpoch = this.pendingEpoch;
            }
            return runLightUpdatesWithEpoch(levelLightEngine, targetEngine, targetStore, maxUpdates, drainEpoch);
        }

        /**
         * Drains up to {@code maxUpdates} queued positions (non-positive values drain all) through
         * the supplied {@code targetEngine} and {@code targetStore}, returning {@code >= 0} on
         * success or {@link #FAIL_OPEN} ({@code -1}) to fall through to vanilla.
         *
         * <p>Each coordinate stays queued until its update succeeds or is handed off to vanilla.
         * If the store throws, queued coordinates are forwarded to vanilla when possible (or
         * retained for retry otherwise) before returning {@link #FAIL_OPEN}. Once the bridge queue
         * is empty, {@link #FAIL_OPEN} is also returned whenever earlier {@link #checkBlock} calls
         * failed open to vanilla so the caller drains them.
         */
        public int runLightUpdates(
            Object levelLightEngine,
            VesselLightEngine targetEngine,
            SectionLightStore targetStore,
            int maxUpdates
        ) {
            long drainEpoch;
            synchronized (pendingLock) {
                drainEpoch = this.pendingEpoch;
            }
            return runLightUpdatesWithEpoch(levelLightEngine, targetEngine, targetStore, maxUpdates, drainEpoch);
        }

        private int runLightUpdatesWithEpoch(
            Object levelLightEngine,
            VesselLightEngine targetEngine,
            SectionLightStore targetStore,
            int maxUpdates,
            long drainEpoch
        ) {
            if (!canHandle(levelLightEngine, targetEngine, targetStore)) {
                if (isValidLightEngineInstance(levelLightEngine)) {
                    synchronized (pendingLock) {
                        if (!inDrain && pendingEpoch == drainEpoch) {
                            vanillaPending = false;
                        }
                    }
                }
                failOpenCount.incrementAndGet();
                return FAIL_OPEN;
            }
            int budget = maxUpdates > 0 ? maxUpdates : Integer.MAX_VALUE;
            boolean doSky = this.skyLightEnabled;
            synchronized (drainLock) {
                if (inDrain) {
                    failOpenCount.incrementAndGet();
                    return FAIL_OPEN;
                }
                inDrain = true;
                int processed = 0;
                boolean epochChanged = false;
                try {
                    while (processed < budget) {
                        int wx;
                        int wy;
                        int wz;
                        synchronized (pendingLock) {
                            if (pendingEpoch != drainEpoch) {
                                epochChanged = true;
                                break;
                            }
                            if (pendingCount == 0) {
                                break;
                            }
                            int idx = pendingHead;
                            wx = pendingX[idx];
                            wy = pendingY[idx];
                            wz = pendingZ[idx];
                        }
                        try {
                            targetEngine.updateBlockLight(targetStore, wx, wy, wz);
                            if (doSky) {
                                targetEngine.updateSkyLight(targetStore, wx, wy, wz);
                            }
                        } catch (RuntimeException e) {
                            recordFailure("runLightUpdates", e);
                            if (processed > 0) {
                                handledUpdates.addAndGet(processed);
                            }
                            handoffPendingToVanillaLocked(levelLightEngine, drainEpoch);
                            synchronized (pendingLock) {
                                if (pendingEpoch == drainEpoch) {
                                    vanillaPending = false;
                                }
                            }
                            failOpenCount.incrementAndGet();
                            return FAIL_OPEN;
                        }
                        processed++;
                        synchronized (pendingLock) {
                            if (pendingEpoch != drainEpoch) {
                                epochChanged = true;
                                break;
                            }
                            if (pendingCount > 0) {
                                pendingHead = (pendingHead + 1) & (pendingX.length - 1);
                                pendingCount--;
                            }
                        }
                    }
                } finally {
                    inDrain = false;
                }
                if (processed > 0) {
                    handledUpdates.addAndGet(processed);
                }
                boolean delegateVanilla;
                synchronized (pendingLock) {
                    if (!epochChanged && pendingEpoch == drainEpoch && pendingCount == 0 && vanillaPending) {
                        vanillaPending = false;
                        delegateVanilla = true;
                    } else {
                        delegateVanilla = false;
                    }
                }
                if (delegateVanilla) {
                    failOpenCount.incrementAndGet();
                    return FAIL_OPEN;
                }
                return processed;
            }
        }

        /**
         * Invokes the bound vanilla {@code LevelLightEngine.runLightUpdates()I} handle directly.
         * Returns {@link #FAIL_OPEN} ({@code -1}) when unbound, mismatched, or if invocation fails.
         */
        public int invokeVanillaRunLightUpdates(Object levelLightEngine) {
            if (runLightUpdatesHandle == null
                || levelLightEngineClass == null
                || levelLightEngine == null
                || !levelLightEngineClass.isInstance(levelLightEngine)) {
                return FAIL_OPEN;
            }
            long callEpoch;
            synchronized (pendingLock) {
                callEpoch = this.pendingEpoch;
            }
            try {
                int result = (int) runLightUpdatesHandle.invokeExact(levelLightEngine);
                synchronized (pendingLock) {
                    if (!inDrain && pendingEpoch == callEpoch) {
                        vanillaPending = false;
                    }
                }
                return result;
            } catch (Throwable t) {
                recordFailure("invokeVanillaRunLightUpdates", t);
                return FAIL_OPEN;
            }
        }

        /**
         * Invokes the bound vanilla {@code LevelLightEngine.checkBlock(BlockPos)V} handle directly.
         * Returns {@code false} when unbound, mismatched, or if invocation fails.
         */
        public boolean invokeVanillaCheckBlock(Object levelLightEngine, Object blockPos) {
            if (checkBlockHandle == null
                || levelLightEngineClass == null
                || levelLightEngine == null
                || !levelLightEngineClass.isInstance(levelLightEngine)
                || blockPos == null
                || (blockPosClass != null && !blockPosClass.isInstance(blockPos))) {
                return false;
            }
            try {
                checkBlockHandle.invokeExact(levelLightEngine, blockPos);
                return true;
            } catch (Throwable t) {
                recordFailure("invokeVanillaCheckBlock", t);
                return false;
            }
        }

        /**
         * Invokes the bound vanilla {@code LevelLightEngine.checkBlock(BlockPos)V} for primitive
         * world coordinates using the bound {@code BlockPos(int, int, int)} constructor.
         */
        public boolean invokeVanillaCheckBlock(Object levelLightEngine, int wx, int wy, int wz) {
            if (blockPosCtorHandle == null || checkBlockHandle == null) {
                return false;
            }
            try {
                Object pos = blockPosCtorHandle.invokeExact(wx, wy, wz);
                return invokeVanillaCheckBlock(levelLightEngine, pos);
            } catch (Throwable t) {
                recordFailure("invokeVanillaCheckBlock.ctor", t);
                return false;
            }
        }

        /**
         * Fetches the live vanilla {@code DataLayer} for section {@code (sx, sy, sz)}, or returns
         * {@code null} when layer-lookup handles are unbound, the section is absent, or invocation
         * fails.
         */
        public Object getDataLayer(Object levelLightEngine, boolean isSky, int sx, int sy, int sz) {
            if (!isLayerLookupBound()
                || levelLightEngine == null
                || !levelLightEngineClass.isInstance(levelLightEngine)) {
                return null;
            }
            Object layerEnum = isSky ? lightLayerSky : lightLayerBlock;
            try {
                Object listener = getLayerListenerHandle.invokeExact(levelLightEngine, layerEnum);
                if (listener == null) {
                    return null;
                }
                Object secPos = sectionPosOfHandle.invokeExact(sx, sy, sz);
                if (secPos == null) {
                    return null;
                }
                return getDataLayerDataHandle.invokeExact(listener, secPos);
            } catch (Throwable t) {
                recordFailure("getDataLayer", t);
                return null;
            }
        }

        /**
         * Reads the 4-bit light nibble at world block coordinates {@code (wx, wy, wz)} from
         * {@code levelLightEngine} via {@link DataLayerAdapter}, or returns {@link #FAIL_OPEN}
         * ({@code -1}) when unbound or the section layer is absent.
         */
        public int readNibble(Object levelLightEngine, boolean isSky, int wx, int wy, int wz) {
            Object layer = getDataLayer(
                levelLightEngine, isSky, wx >> SECTION_SHIFT, wy >> SECTION_SHIFT, wz >> SECTION_SHIFT);
            if (layer == null) {
                return FAIL_OPEN;
            }
            return readLayerNibble(layer, wx & SECTION_MASK, wy & SECTION_MASK, wz & SECTION_MASK);
        }

        /**
         * Writes a bit-exact 4-bit light nibble {@code level} ({@code 0..15}) at world block
         * coordinates {@code (wx, wy, wz)} into {@code levelLightEngine} via
         * {@link DataLayerAdapter}. Returns {@code false} when unbound or absent.
         */
        public boolean writeNibble(
            Object levelLightEngine,
            boolean isSky,
            int wx,
            int wy,
            int wz,
            int level
        ) {
            Object layer = getDataLayer(
                levelLightEngine, isSky, wx >> SECTION_SHIFT, wy >> SECTION_SHIFT, wz >> SECTION_SHIFT);
            if (layer == null) {
                return false;
            }
            return writeLayerNibble(layer, wx & SECTION_MASK, wy & SECTION_MASK, wz & SECTION_MASK, level);
        }

        /**
         * Reads a 4-bit light nibble at section-local {@code (lx, ly, lz)} directly from a
         * {@code DataLayer} (1.14+) or {@code NibbleArray} (1.7.10), or returns {@link #FAIL_OPEN}.
         */
        public int readLayerNibble(Object layer, int lx, int ly, int lz) {
            Class<?> cls = dataLayerAdapter.layerClass();
            if (!dataLayerAdapter.isBound() || layer == null || cls == null || !cls.isInstance(layer)) {
                return FAIL_OPEN;
            }
            return dataLayerAdapter.get(layer, lx & SECTION_MASK, ly & SECTION_MASK, lz & SECTION_MASK);
        }

        /**
         * Writes a bit-exact 4-bit light nibble {@code level} ({@code 0..15}) at section-local
         * {@code (lx, ly, lz)} directly into a {@code DataLayer} (1.14+) or {@code NibbleArray}
         * (1.7.10) via {@link DataLayerAdapter}.
         */
        public boolean writeLayerNibble(Object layer, int lx, int ly, int lz, int level) {
            Class<?> cls = dataLayerAdapter.layerClass();
            if (!dataLayerAdapter.isBound() || layer == null || cls == null || !cls.isInstance(layer)) {
                return false;
            }
            return dataLayerAdapter.set(
                layer, lx & SECTION_MASK, ly & SECTION_MASK, lz & SECTION_MASK, clampLight(level));
        }

        /**
         * Creates a {@link SectionLightStore} view backed directly by {@code levelLightEngine}'s
         * live {@code DataLayer} instances and {@link #dataLayerAdapter()}, or returns {@code null}
         * when {@link #isLayerLookupBound()} is {@code false} or {@code levelLightEngine} is null /
         * mismatched.
         */
        public SectionLightStore createDataLayerStore(
            final Object levelLightEngine,
            final BlockLightOracle oracle
        ) {
            Objects.requireNonNull(oracle, "oracle");
            if (!isLayerLookupBound()
                || levelLightEngine == null
                || !levelLightEngineClass.isInstance(levelLightEngine)) {
                return null;
            }
            return new SectionLightStore() {
                @Override
                public byte[] getLightArray(boolean isSky, int sx, int sy, int sz) {
                    Object layer = getDataLayer(levelLightEngine, isSky, sx, sy, sz);
                    return layer == null ? null : dataLayerAdapter.peekData(layer);
                }

                @Override
                public int getUniformLight(boolean isSky, int sx, int sy, int sz) {
                    Object layer = getDataLayer(levelLightEngine, isSky, sx, sy, sz);
                    if (layer == null) {
                        return -1;
                    }
                    return dataLayerAdapter.getUniformLevel(layer);
                }

                @Override
                public byte[] getOrCreateLightArray(boolean isSky, int sx, int sy, int sz, int fillLevel) {
                    Object layer = getDataLayer(levelLightEngine, isSky, sx, sy, sz);
                    if (layer == null) {
                        return null;
                    }
                    return dataLayerAdapter.getOrCreateData(layer);
                }

                @Override
                public void setUniformLight(boolean isSky, int sx, int sy, int sz, int level) {
                    Object layer = getDataLayer(levelLightEngine, isSky, sx, sy, sz);
                    if (layer != null) {
                        dataLayerAdapter.fillUniform(layer, clampLight(level));
                    }
                }

                @Override
                public boolean isSectionEmpty(int sx, int sy, int sz) {
                    return oracle.isSectionEmpty(sx, sy, sz);
                }

                @Override
                public int getBlockEmission(int wx, int wy, int wz) {
                    return oracle.getBlockEmission(wx, wy, wz);
                }

                @Override
                public int getBlockOpacity(int wx, int wy, int wz) {
                    return oracle.getBlockOpacity(wx, wy, wz);
                }

                @Override
                public int getOcclusionMask(int wx, int wy, int wz) {
                    return oracle.getOcclusionMask(wx, wy, wz);
                }

                @Override
                public void markSectionDirty(boolean isSky, int sx, int sy, int sz) {
                    oracle.markSectionDirty(isSky, sx, sy, sz);
                }
            };
        }

        private boolean isValidLightEngineInstance(Object levelLightEngine) {
            return levelLightEngine != null
                && levelLightEngineClass != null
                && levelLightEngineClass.isInstance(levelLightEngine);
        }

        private boolean enqueueOrHandoff(
            Object levelLightEngine,
            int wx,
            int wy,
            int wz,
            long callEpoch,
            long callWorldEpoch
        ) {
            int status;
            synchronized (pendingLock) {
                if (pendingEpoch != callEpoch) {
                    if (!closed && worldEpoch == callWorldEpoch) {
                        vanillaPending = true;
                    }
                    status = ENQUEUE_FAIL_OPEN;
                } else {
                    status = enqueuePendingLocked(wx, wy, wz);
                }
            }
            if (status == ENQUEUE_OK) {
                return true;
            }
            if (status == ENQUEUE_OVERFLOW) {
                handoffOverflowToVanilla(levelLightEngine, callEpoch, callWorldEpoch);
            }
            failOpenCount.incrementAndGet();
            return false;
        }

        private void handoffOverflowToVanilla(
            Object levelLightEngine,
            long startEpoch,
            long startWorldEpoch
        ) {
            synchronized (pendingLock) {
                if (closed || pendingEpoch != startEpoch) {
                    if (!closed && worldEpoch == startWorldEpoch) {
                        vanillaPending = true;
                    }
                    return;
                }
                vanillaPending = true;
            }
            synchronized (drainLock) {
                if (!inDrain) {
                    boolean sameEpoch;
                    synchronized (pendingLock) {
                        sameEpoch = !closed && pendingEpoch == startEpoch;
                    }
                    if (sameEpoch) {
                        inDrain = true;
                        try {
                            handoffPendingToVanillaLocked(levelLightEngine, startEpoch);
                        } finally {
                            inDrain = false;
                        }
                    }
                }
                synchronized (pendingLock) {
                    if (!closed && worldEpoch == startWorldEpoch) {
                        vanillaPending = true;
                    }
                }
            }
        }

        private boolean handoffPendingToVanillaLocked(Object levelLightEngine, long expectedEpoch) {
            if (blockPosCtorHandle == null || checkBlockHandle == null
                || !isValidLightEngineInstance(levelLightEngine)) {
                return false;
            }
            while (true) {
                int wx;
                int wy;
                int wz;
                synchronized (pendingLock) {
                    if (pendingEpoch != expectedEpoch || pendingCount == 0) {
                        return true;
                    }
                    int idx = pendingHead;
                    wx = pendingX[idx];
                    wy = pendingY[idx];
                    wz = pendingZ[idx];
                }
                if (!invokeVanillaCheckBlock(levelLightEngine, wx, wy, wz)) {
                    // Retain failed and remaining coordinates until processed or handed off.
                    return false;
                }
                synchronized (pendingLock) {
                    if (pendingEpoch != expectedEpoch) {
                        return true;
                    }
                    if (pendingCount > 0) {
                        pendingHead = (pendingHead + 1) & (pendingX.length - 1);
                        pendingCount--;
                    }
                }
            }
        }

        private boolean canHandle(
            Object levelLightEngine,
            VesselLightEngine targetEngine,
            SectionLightStore targetStore
        ) {
            return enabled
                && !closed
                && isBound()
                && targetEngine != null
                && targetStore != null
                && isValidLightEngineInstance(levelLightEngine);
        }

        private int enqueuePendingLocked(int wx, int wy, int wz) {
            if (closed || !enabled) {
                if (!closed) {
                    vanillaPending = true;
                }
                return ENQUEUE_FAIL_OPEN;
            }
            if (vanillaPending) {
                return ENQUEUE_FAIL_OPEN;
            }
            if (pendingCount >= maxPending) {
                vanillaPending = true;
                return ENQUEUE_OVERFLOW;
            }
            if (pendingX == null) {
                int cap = Math.min(nextPow2(Math.min(INITIAL_PENDING_CAP, maxPending)), nextPow2(maxPending));
                pendingX = new int[cap];
                pendingY = new int[cap];
                pendingZ = new int[cap];
                pendingHead = 0;
                pendingTail = 0;
            } else if (pendingCount == pendingX.length) {
                int oldCap = pendingX.length;
                if (oldCap >= (1 << 30)) {
                    vanillaPending = true;
                    return ENQUEUE_OVERFLOW;
                }
                int newCap = oldCap << 1;
                int[] nx = new int[newCap];
                int[] ny = new int[newCap];
                int[] nz = new int[newCap];
                int first = oldCap - pendingHead;
                if (first >= pendingCount) {
                    System.arraycopy(pendingX, pendingHead, nx, 0, pendingCount);
                    System.arraycopy(pendingY, pendingHead, ny, 0, pendingCount);
                    System.arraycopy(pendingZ, pendingHead, nz, 0, pendingCount);
                } else {
                    System.arraycopy(pendingX, pendingHead, nx, 0, first);
                    System.arraycopy(pendingY, pendingHead, ny, 0, first);
                    System.arraycopy(pendingZ, pendingHead, nz, 0, first);
                    int rest = pendingCount - first;
                    System.arraycopy(pendingX, 0, nx, first, rest);
                    System.arraycopy(pendingY, 0, ny, first, rest);
                    System.arraycopy(pendingZ, 0, nz, first, rest);
                }
                pendingX = nx;
                pendingY = ny;
                pendingZ = nz;
                pendingHead = 0;
                pendingTail = pendingCount;
            }
            pendingX[pendingTail] = wx;
            pendingY[pendingTail] = wy;
            pendingZ[pendingTail] = wz;
            pendingTail = (pendingTail + 1) & (pendingX.length - 1);
            pendingCount++;
            return ENQUEUE_OK;
        }

        private void recordFailure(String op, Throwable t) {
            if (t instanceof Error) {
                throw (Error) t;
            }
            errorCount.incrementAndGet();
            String msg = "LevelLightEngineBridge." + op + " failed: " + t;
            lastError.set(msg);
            if (diag != null) {
                diag.warn("VESSEL_LIGHT_BRIDGE_ERR", msg);
            }
        }

        private static MethodHandle adaptOpt(
            MethodHandle raw, MethodType target, HostDiagRing diag, String label
        ) {
            if (raw == null) {
                return null;
            }
            try {
                return raw.asType(target);
            } catch (RuntimeException e) {
                if (diag != null) {
                    diag.info("VESSEL_LIGHT_ADAPT_FAIL", "Cannot adapt " + label + ": " + e);
                }
                return null;
            }
        }

        private static int nextPow2(int value) {
            if (value <= 1) {
                return 1;
            }
            int v = value - 1;
            v |= v >>> 1;
            v |= v >>> 2;
            v |= v >>> 4;
            v |= v >>> 8;
            v |= v >>> 16;
            return v >= (1 << 30) ? (1 << 30) : (v + 1);
        }

        private static Class<?> resolveInitializedClassOpt(
            SymbolTable symbols, ClassLoader loader, String mojangInternal, HostDiagRing diag
        ) {
            String mapped = symbols.findClass(mojangInternal);
            if (mapped == null) {
                return null;
            }
            try {
                return Class.forName(mapped.replace('/', '.'), true, loader);
            } catch (ClassNotFoundException | LinkageError e) {
                if (diag != null) {
                    diag.info("VESSEL_LIGHT_CLASS_MISS", "Class absent: " + mapped + " (" + e + ")");
                }
                return null;
            } catch (RuntimeException e) {
                if (diag != null) {
                    diag.warn("VESSEL_LIGHT_CLASS_ERR", "Class init failed: " + mapped + " (" + e + ")");
                }
                return null;
            }
        }

        private static Object readLightLayerConstant(
            SymbolTable symbols,
            ClassLoader loader,
            Class<?> lightLayerCls,
            String canonicalName,
            int fallbackOrdinal,
            HostDiagRing diag
        ) {
            try {
                MethodHandle getter = symbols.bindFieldGetter(
                    loader, MethodHandles.publicLookup(), CLS_LIGHT_LAYER, canonicalName, true);
                return getter.asType(MethodType.methodType(Object.class)).invokeExact();
            } catch (IllegalStateException miss) {
                // Fall through to enum-constant inspection below when field entry is omitted.
                if (diag != null) {
                    diag.info("VESSEL_LIGHT_ENUM_FALLBACK",
                        "LightLayer." + canonicalName + " field unbound: " + miss.getMessage());
                }
            } catch (Throwable t) {
                if (t instanceof Error) {
                    throw (Error) t;
                }
                if (diag != null) {
                    diag.warn("VESSEL_LIGHT_ENUM_ERR", "LightLayer." + canonicalName + " read failed: " + t);
                }
            }
            Object[] constants = lightLayerCls.getEnumConstants();
            if (constants == null || constants.length <= fallbackOrdinal) {
                return null;
            }
            for (int i = 0; i < constants.length; i++) {
                Object c = constants[i];
                if (c instanceof Enum<?> && canonicalName.equals(((Enum<?>) c).name())) {
                    return c;
                }
            }
            return constants[fallbackOrdinal];
        }

        private static MethodHandle bindStaticMethodOpt(
            SymbolTable symbols,
            ClassLoader loader,
            Class<?> ownerClass,
            String ownerInternal,
            String methodName,
            String desc,
            MethodType adapted,
            HostDiagRing diag
        ) {
            SymbolTable.Entry entry = symbols.findMethod(ownerInternal, methodName, desc);
            if (entry == null) {
                return null;
            }
            MethodHandles.Lookup priv = DataLayerAdapter.privateLookupFor(ownerClass, diag);
            try {
                return symbols.bindMethod(loader, priv, ownerInternal, methodName, desc, true).asType(adapted);
            } catch (IllegalStateException firstErr) {
                String obfDesc = entry.desc().isEmpty() ? desc : entry.desc();
                try {
                    Class<?>[] params = MethodType.fromMethodDescriptorString(obfDesc, loader).parameterArray();
                    Method m = DataLayerAdapter.findDeclaredMethodHierarchy(ownerClass, entry.name(), params);
                    if (m == null || !java.lang.reflect.Modifier.isStatic(m.getModifiers())) {
                        if (diag != null) {
                            diag.info("VESSEL_LIGHT_METHOD_MISS",
                                "Static method absent: " + ownerInternal + "." + methodName + desc
                                    + " (" + firstErr.getMessage() + ")");
                        }
                        return null;
                    }
                    m.setAccessible(true);
                    return MethodHandles.lookup().unreflect(m).asType(adapted);
                } catch (ReflectiveOperationException | RuntimeException | LinkageError e) {
                    if (diag != null) {
                        diag.info("VESSEL_LIGHT_METHOD_FAIL",
                            "Cannot bind static " + ownerInternal + "." + methodName + desc + ": " + e);
                    }
                    return null;
                }
            } catch (RuntimeException e) {
                if (diag != null) {
                    diag.info("VESSEL_LIGHT_METHOD_FAIL",
                        "Cannot adapt static " + ownerInternal + "." + methodName + desc + ": " + e);
                }
                return null;
            }
        }

        private static MethodHandle bindCtorOpt(
            SymbolTable symbols,
            ClassLoader loader,
            Class<?> ownerClass,
            String ownerInternal,
            String desc,
            MethodType adapted,
            HostDiagRing diag
        ) {
            SymbolTable.Entry entry = symbols.findMethod(ownerInternal, "<init>", desc);
            MethodHandles.Lookup priv = DataLayerAdapter.privateLookupFor(ownerClass, diag);
            if (entry != null) {
                try {
                    return symbols.bindMethod(loader, priv, ownerInternal, "<init>", desc, false)
                        .asType(adapted);
                } catch (RuntimeException ignored) {
                    // Fall through to descriptor-based constructor lookup below.
                    if (diag != null) {
                        diag.info("VESSEL_LIGHT_CTOR_FALLBACK",
                            "Ctor bind fallback for " + ownerInternal + desc + ": " + ignored.getMessage());
                    }
                }
            }
            try {
                MethodType mt = MethodType.fromMethodDescriptorString(desc, loader);
                try {
                    return priv.findConstructor(ownerClass, mt).asType(adapted);
                } catch (IllegalAccessException access) {
                    java.lang.reflect.Constructor<?> ctor =
                        ownerClass.getDeclaredConstructor(mt.parameterArray());
                    ctor.setAccessible(true);
                    return MethodHandles.lookup().unreflectConstructor(ctor).asType(adapted);
                }
            } catch (ReflectiveOperationException | RuntimeException | LinkageError e) {
                if (diag != null) {
                    diag.info("VESSEL_LIGHT_CTOR_MISS",
                        "Ctor absent: " + ownerInternal + desc + ": " + e);
                }
                return null;
            }
        }
    }

    private final int minWorldSectionY;
    private final int maxWorldSectionY;
    private final int minLightSectionY;
    private final int maxLightSectionY;
    private final int totalLightSections;
    private final int minWorldY;
    private final int maxWorldY;
    private final int minLightY;
    private final int maxLightY;
    private final int windowHeight;
    private final int slotCount;

    // Reusable 3x3 chunk-column x totalLightSections window cache (cleared after every update).
    private final byte[][] secData;
    private final byte[] secState;
    private final byte[] secUniform;
    private final boolean[] secDirty;
    private final int[] loadedSlots;
    private final int[] touchedSlots;
    private int loadedCount;
    private int touchedCount;

    private SectionLightStore windowStore;
    private boolean windowIsSky;
    private int windowOriginCx;
    private int windowOriginCz;
    private int windowOriginBx;
    private int windowOriginBz;

    // Reusable circular primitive BFS queues.
    private long[] incQueue;
    private int incHead;
    private int incTail;
    private long[] decQueue;
    private int decHead;
    private int decTail;

    // Internal store-identity-keyed column heightmap cache used when store.getHeightmap returns null.
    // Entries hold WeakReference<SectionLightStore> so unloaded stores are never retained.
    private final ReferenceQueue<SectionLightStore> hmRefQueue = new ReferenceQueue<SectionLightStore>();
    private StoreHeightmapEntry[] hmBuckets;
    private int hmStoreCount;
    private int hmSize;

    // Cumulative stats counters.
    private long statBlockUpdates;
    private long statSkyUpdates;
    private long statNodesVisited;
    private long statSectionsTouched;
    private long statSkippedUniformSections;

    /**
     * Creates a light engine covering world sections {@code [minWorldSectionY, maxWorldSectionY]}
     * plus one below-world and one above-world sky-border section.
     */
    public VesselLightEngine(int minWorldSectionY, int maxWorldSectionY) {
        if (maxWorldSectionY < minWorldSectionY) {
            throw new IllegalArgumentException(
                "maxWorldSectionY (" + maxWorldSectionY + ") < minWorldSectionY (" + minWorldSectionY + ")");
        }
        long lightSpan = (long) maxWorldSectionY - (long) minWorldSectionY + 3L;
        if (lightSpan > MAX_SUPPORTED_SECTIONS) {
            throw new IllegalArgumentException(
                "Light section span " + lightSpan + " exceeds maximum " + MAX_SUPPORTED_SECTIONS);
        }
        this.minWorldSectionY = minWorldSectionY;
        this.maxWorldSectionY = maxWorldSectionY;
        this.minLightSectionY = minWorldSectionY - 1;
        this.maxLightSectionY = maxWorldSectionY + 1;
        this.totalLightSections = (int) lightSpan;
        this.minWorldY = minWorldSectionY << SECTION_SHIFT;
        this.maxWorldY = ((maxWorldSectionY + 1) << SECTION_SHIFT) - 1;
        this.minLightY = this.minLightSectionY << SECTION_SHIFT;
        this.maxLightY = ((this.maxLightSectionY + 1) << SECTION_SHIFT) - 1;
        this.windowHeight = this.totalLightSections << SECTION_SHIFT;
        this.slotCount = WINDOW_COLS * this.totalLightSections;

        this.secData = new byte[this.slotCount][];
        this.secState = new byte[this.slotCount];
        this.secUniform = new byte[this.slotCount];
        this.secDirty = new boolean[this.slotCount];
        this.loadedSlots = new int[this.slotCount];
        this.touchedSlots = new int[this.slotCount];

        this.incQueue = new long[DEFAULT_QUEUE_CAPACITY];
        this.decQueue = new long[DEFAULT_QUEUE_CAPACITY];
    }

    /**
     * Creates a light engine sized for the default Overworld height of {@code mcVersion}
     * ({@code 0..15} for 1.7.10, {@code -4..19} for 1.21.1 and 26.1.2).
     */
    public static VesselLightEngine forVersion(int mcVersion) {
        if (mcVersion > 0 && mcVersion < MC_1_18_WORLD_HEIGHT) {
            return new VesselLightEngine(0, 15);
        }
        return new VesselLightEngine(-4, 19);
    }

    // -------------------------------------------------------------------------
    // Static nibble & queue-packing primitives
    // -------------------------------------------------------------------------

    /** Computes the vanilla nibble index {@code (y << 8) | (z << 4) | x} for local coords. */
    public static int nibbleIndex(int x, int y, int z) {
        return ((y & SECTION_MASK) << 8) | ((z & SECTION_MASK) << 4) | (x & SECTION_MASK);
    }

    /** Reads a 4-bit light nibble at {@code index} ({@code 0..4095}) from a 2048-byte array. */
    public static int getNibble(byte[] data, int index) {
        return (data[index >>> 1] >>> ((index & 1) << 2)) & MAX_LIGHT;
    }

    /** Reads a 4-bit light nibble at section-local {@code (x, y, z)} from a 2048-byte array. */
    public static int getNibble(byte[] data, int x, int y, int z) {
        return getNibble(data, nibbleIndex(x, y, z));
    }

    /** Writes a 4-bit light nibble {@code value} ({@code 0..15}) at {@code index} ({@code 0..4095}). */
    public static void setNibble(byte[] data, int index, int value) {
        int byteIdx = index >>> 1;
        int shift = (index & 1) << 2;
        data[byteIdx] = (byte) ((data[byteIdx] & ~(MAX_LIGHT << shift)) | ((value & MAX_LIGHT) << shift));
    }

    /** Writes a 4-bit light nibble {@code value} at section-local {@code (x, y, z)}. */
    public static void setNibble(byte[] data, int x, int y, int z, int value) {
        setNibble(data, nibbleIndex(x, y, z), value);
    }

    /** Fills all 4096 nibbles of a 2048-byte array with {@code level} ({@code 0..15}). */
    public static void fillNibble(byte[] data, int level) {
        int v = level & MAX_LIGHT;
        Arrays.fill(data, 0, NIBBLE_ARRAY_BYTES, (byte) ((v << 4) | v));
    }

    /**
     * Returns {@code 0..15} if all 4096 nibbles in {@code data} equal that value, or {@code -1}
     * if {@code data} contains mixed values.
     */
    public static int uniformValue(byte[] data) {
        int first = data[0] & 0xFF;
        int lo = first & MAX_LIGHT;
        if (lo != (first >>> 4)) {
            return -1;
        }
        byte expected = (byte) first;
        for (int i = 1; i < NIBBLE_ARRAY_BYTES; i++) {
            if (data[i] != expected) {
                return -1;
            }
        }
        return lo;
    }

    /** Returns the opposite cardinal direction index ({@code dir ^ 1}). */
    public static int oppositeDirection(int dir) {
        return dir ^ 1;
    }

    /** Packs {@code (lx, ly, lz)} inside the {@code 3x3} window into a 32-bit local index. */
    public static int packLocalIndex(int lx, int ly, int lz) {
        return (ly << 12) | ((lz & 0x3F) << 6) | (lx & 0x3F);
    }

    /** Packs a BFS queue entry into a single primitive {@code long}. */
    public static long packQueueEntry(int localIdx, int oldLevel, int propagatedLevel, int directionMask) {
        return (localIdx & 0xFFFFFFFFL)
            | ((long) (oldLevel & MAX_LIGHT) << SHIFT_OLD)
            | ((long) (propagatedLevel & MAX_LIGHT) << SHIFT_PROP)
            | ((long) (directionMask & ALL_DIRECTIONS_MASK) << SHIFT_DIR);
    }

    /** Unpacks {@code localIdx} from a packed BFS queue entry. */
    public static int unpackLocalIndex(long entry) {
        return (int) entry;
    }

    /** Unpacks {@code oldLevel} ({@code 0..15}) from a packed BFS queue entry. */
    public static int unpackOldLevel(long entry) {
        return (int) ((entry >>> SHIFT_OLD) & MAX_LIGHT);
    }

    /** Unpacks {@code propagatedLevel} ({@code 0..15}) from a packed BFS queue entry. */
    public static int unpackPropagatedLevel(long entry) {
        return (int) ((entry >>> SHIFT_PROP) & MAX_LIGHT);
    }

    /** Unpacks {@code directionBitmask} ({@code 0..63}) from a packed BFS queue entry. */
    public static int unpackDirectionMask(long entry) {
        return (int) ((entry >>> SHIFT_DIR) & ALL_DIRECTIONS_MASK);
    }

    /** Clamps {@code level} into {@code [0, 15]}. */
    public static int clampLight(int level) {
        if (level <= MIN_LIGHT) {
            return MIN_LIGHT;
        }
        return level >= MAX_LIGHT ? MAX_LIGHT : level;
    }

    /** Returns {@code true} when propagation from {@code occFrom} to {@code occTo} along {@code dir} is blocked. */
    public static boolean isFaceOccluded(int occFrom, int occTo, int dir) {
        return ((occFrom & (1 << dir)) != 0) || ((occTo & (1 << (dir ^ 1))) != 0);
    }

    // -------------------------------------------------------------------------
    // Configuration & stats accessors
    // -------------------------------------------------------------------------

    /** Lowest playable world section Y (inclusive). */
    public int minWorldSectionY() {
        return minWorldSectionY;
    }

    /** Highest playable world section Y (inclusive). */
    public int maxWorldSectionY() {
        return maxWorldSectionY;
    }

    /** Lowest light section Y (inclusive, equal to {@code minWorldSectionY - 1}). */
    public int minLightSectionY() {
        return minLightSectionY;
    }

    /** Highest light section Y (inclusive, equal to {@code maxWorldSectionY + 1}). */
    public int maxLightSectionY() {
        return maxLightSectionY;
    }

    /** Total vertical light sections including both below-world and above-world sky borders. */
    public int totalLightSections() {
        return totalLightSections;
    }

    /** Lowest playable world block Y (inclusive). */
    public int minWorldY() {
        return minWorldY;
    }

    /** Highest playable world block Y (inclusive). */
    public int maxWorldY() {
        return maxWorldY;
    }

    /** Returns the combined allocated length of the increase and decrease BFS queues. */
    public synchronized int cachedQueueCapacity() {
        return incQueue.length + decQueue.length;
    }

    /** Returns the number of internally cached column heightmaps across live stores. */
    public synchronized int cachedHeightmapCount() {
        pruneClearedStores();
        return hmSize;
    }

    /** Returns an immutable snapshot of cumulative light statistics. */
    public synchronized LightStats stats() {
        return new LightStats(
            statBlockUpdates,
            statSkyUpdates,
            statNodesVisited,
            statSectionsTouched,
            statSkippedUniformSections);
    }

    /** Resets all cumulative light statistics counters to zero. */
    public synchronized void resetStats() {
        statBlockUpdates = 0L;
        statSkyUpdates = 0L;
        statNodesVisited = 0L;
        statSectionsTouched = 0L;
        statSkippedUniformSections = 0L;
    }

    /**
     * Reads the cached heightmap value for {@code (cx, cz, localX, localZ)} (from {@code store}
     * if it provides one, otherwise from {@code store}'s own identity-keyed internal heightmap
     * cache), or returns {@link Integer#MIN_VALUE} when no heightmap has been computed yet.
     *
     * <p>When {@code store} is {@code null}, returns the value only if exactly one live store in
     * the internal cache holds column {@code (cx, cz)}, or {@link Integer#MIN_VALUE} otherwise.
     */
    public synchronized int getHeightmapValue(SectionLightStore store, int cx, int cz, int localX, int localZ) {
        int[] hm = store != null ? store.getHeightmap(cx, cz) : null;
        if (hm == null || hm.length < COLUMN_AREA) {
            long key = packChunkKey(cx, cz);
            if (store != null) {
                StoreHeightmapEntry entry = findStoreEntry(store);
                hm = entry != null ? entry.get(key) : null;
                if (hmStoreCount == 0) {
                    hmBuckets = null;
                }
            } else {
                hm = getUniqueInternalHeightmap(key);
            }
        }
        if (hm == null) {
            return Integer.MIN_VALUE;
        }
        return hm[((localZ & SECTION_MASK) << SECTION_SHIFT) | (localX & SECTION_MASK)];
    }

    // -------------------------------------------------------------------------
    // Lifecycle hooks
    // -------------------------------------------------------------------------

    /** Evicts any internally cached heightmap for chunk column {@code (cx, cz)} across all stores. */
    public synchronized void onChunkUnload(int cx, int cz) {
        removeInternalHeightmapAll(packChunkKey(cx, cz));
    }

    /**
     * Evicts any internally cached heightmap for chunk column {@code (cx, cz)} belonging to
     * {@code store} (matched by object identity). No-op when {@code store} is {@code null}.
     */
    public synchronized void onChunkUnload(SectionLightStore store, int cx, int cz) {
        if (store == null) {
            return;
        }
        removeInternalHeightmap(store, packChunkKey(cx, cz));
    }

    /**
     * Clears cached heightmaps for all stores, drops any transient section references, resets queue
     * cursors, and shrinks oversized BFS queues back to {@link #DEFAULT_QUEUE_CAPACITY}.
     */
    public synchronized void onWorldUnload() {
        clearWindowOnly();
        incHead = 0;
        incTail = 0;
        decHead = 0;
        decTail = 0;
        if (incQueue.length > MAX_RETAINED_QUEUE_CAPACITY) {
            incQueue = new long[DEFAULT_QUEUE_CAPACITY];
        }
        if (decQueue.length > MAX_RETAINED_QUEUE_CAPACITY) {
            decQueue = new long[DEFAULT_QUEUE_CAPACITY];
        }
        resetInternalHeightmaps();
    }

    /**
     * Clears all internally cached heightmaps belonging to {@code store} (matched by object
     * identity) without affecting other stores or BFS queue buffers. No-op when {@code store} is
     * {@code null}.
     */
    public synchronized void onWorldUnload(SectionLightStore store) {
        if (store == null) {
            return;
        }
        StoreHeightmapEntry entry = findStoreEntry(store);
        if (entry != null) {
            unlinkStoreEntry(entry);
        }
        if (hmStoreCount == 0) {
            hmBuckets = null;
        }
    }

    /**
     * Releases all cached BFS queue arrays, heightmaps, and window references. The engine remains
     * cleanly reusable on subsequent updates (queues reallocate on demand).
     */
    public synchronized void onShutdown() {
        clearWindowOnly();
        incHead = 0;
        incTail = 0;
        decHead = 0;
        decTail = 0;
        incQueue = EMPTY_LONGS;
        decQueue = EMPTY_LONGS;
        resetInternalHeightmaps();
    }

    // -------------------------------------------------------------------------
    // Block light propagation
    // -------------------------------------------------------------------------

    /**
     * Recomputes block light after a block change at world coordinates {@code (wx, wy, wz)}.
     *
     * <p>The caller must update the block's emission, opacity, and occlusion mask in {@code store}
     * before calling this method.
     */
    public synchronized void updateBlockLight(SectionLightStore store, int wx, int wy, int wz) {
        Objects.requireNonNull(store, "store");
        if (wy < minLightY || wy > maxLightY) {
            return;
        }
        statBlockUpdates++;
        beginWindow(store, false, wx >> SECTION_SHIFT, wz >> SECTION_SHIFT);
        try {
            int lx = wx - windowOriginBx;
            int ly = wy - minLightY;
            int lz = wz - windowOriginBz;
            int originIdx = packLocalIndex(lx, ly, lz);

            int oldLevel = getLight(lx, ly, lz);
            int newEmission = queryEmission(wx, wy, wz);
            int newOpacity = queryOpacity(wx, wy, wz);
            int newOcc = queryOcclusion(wx, wy, wz);

            int atten = newOpacity > 1 ? newOpacity : 1;
            if (newEmission > 0 && newEmission >= oldLevel && newOcc == OCCLUDE_NONE
                && newEmission >= MAX_LIGHT - atten) {
                // Fast path: emission placement or upgrade where no neighbor can exceed newEmission.
                if (newEmission != oldLevel) {
                    setLight(lx, ly, lz, newEmission);
                }
                if (newEmission > 1) {
                    pushIncrease(packQueueEntry(originIdx, oldLevel, newEmission, ALL_DIRECTIONS_MASK));
                    runBlockIncreaseBfs();
                }
                return;
            }

            if (oldLevel == 0 && newEmission == 0) {
                // Fast path: dark block changed (e.g. stone placed in dark air or stone broken).
                if (atten < MAX_LIGHT) {
                    int best = 0;
                    for (int d = 0; d < 6; d++) {
                        int nx = lx + DIR_DX[d];
                        int ny = ly + DIR_DY[d];
                        int nz = lz + DIR_DZ[d];
                        if (ny < 0 || ny >= windowHeight) {
                            continue;
                        }
                        int nLevel = getLight(nx, ny, nz);
                        if (nLevel <= best + atten) {
                            continue;
                        }
                        int nOcc = queryOcclusion(windowOriginBx + nx, minLightY + ny, windowOriginBz + nz);
                        if (!isFaceOccluded(nOcc, newOcc, d ^ 1)) {
                            best = nLevel - atten;
                        }
                    }
                    if (best > 0) {
                        setLight(lx, ly, lz, best);
                        if (best > 1) {
                            pushIncrease(packQueueEntry(originIdx, 0, best, ALL_DIRECTIONS_MASK));
                            runBlockIncreaseBfs();
                        }
                    }
                }
                return;
            }

            if (oldLevel > 0) {
                setLight(lx, ly, lz, 0);
                pushDecrease(packQueueEntry(originIdx, oldLevel, 0, ALL_DIRECTIONS_MASK) | FLAG_ORIGIN);
            }
            if (newEmission > 0) {
                pushIncrease(packQueueEntry(originIdx, 0, newEmission, ALL_DIRECTIONS_MASK) | FLAG_REEMIT);
            }

            // Re-seed from surviving neighbors into the changed block (stale entries are dropped
            // automatically during increase BFS if a neighbor is cleared by decrease BFS).
            if (atten < MAX_LIGHT) {
                for (int d = 0; d < 6; d++) {
                    int nx = lx + DIR_DX[d];
                    int ny = ly + DIR_DY[d];
                    int nz = lz + DIR_DZ[d];
                    if (ny < 0 || ny >= windowHeight) {
                        continue;
                    }
                    int nLevel = getLight(nx, ny, nz);
                    if (nLevel - atten <= newEmission) {
                        continue;
                    }
                    int opp = d ^ 1;
                    int nOcc = queryOcclusion(windowOriginBx + nx, minLightY + ny, windowOriginBz + nz);
                    if (!isFaceOccluded(nOcc, newOcc, opp)) {
                        pushIncrease(packQueueEntry(packLocalIndex(nx, ny, nz), nLevel, nLevel, 1 << opp));
                    }
                }
            }

            if (decHead != decTail) {
                runBlockDecreaseBfs();
            }
            if (incHead != incTail) {
                runBlockIncreaseBfs();
            }
        } finally {
            finishWindow();
        }
    }

    private void runBlockDecreaseBfs() {
        while (decHead != decTail) {
            long entry = popDecrease();
            statNodesVisited++;

            int idx = (int) entry;
            int lx = idx & 0x3F;
            int lz = (idx >>> 6) & 0x3F;
            int ly = idx >>> 12;
            int oldLevel = (int) ((entry >>> SHIFT_OLD) & MAX_LIGHT);
            int dirMask = (int) ((entry >>> SHIFT_DIR) & ALL_DIRECTIONS_MASK);
            boolean isOrigin = (entry & FLAG_ORIGIN) != 0L;
            int occU = isOrigin
                ? OCCLUDE_NONE
                : queryOcclusion(windowOriginBx + lx, minLightY + ly, windowOriginBz + lz);

            for (int d = 0; d < 6; d++) {
                if ((dirMask & (1 << d)) == 0) {
                    continue;
                }
                int nx = lx + DIR_DX[d];
                int ny = ly + DIR_DY[d];
                int nz = lz + DIR_DZ[d];
                if (nx < 0 || nx >= WINDOW_XZ || nz < 0 || nz >= WINDOW_XZ || ny < 0 || ny >= windowHeight) {
                    continue;
                }
                int nLevel = getLight(nx, ny, nz);
                if (nLevel == 0) {
                    continue;
                }
                int nwx = windowOriginBx + nx;
                int nwy = minLightY + ny;
                int nwz = windowOriginBz + nz;
                int nIdx = packLocalIndex(nx, ny, nz);

                if (oldLevel <= 1) {
                    // Nothing at nLevel >= 1 can be strictly dimmer than oldLevel = 1; re-seed bright neighbors.
                    if (nLevel > 1) {
                        pushIncrease(packQueueEntry(nIdx, nLevel, nLevel, ALL_DIRECTIONS_MASK));
                    }
                    continue;
                }

                if (!isOrigin) {
                    int occN = queryOcclusion(nwx, nwy, nwz);
                    if (isFaceOccluded(occU, occN, d)) {
                        continue;
                    }
                }

                int nOp = queryOpacity(nwx, nwy, nwz);
                int atten = nOp > 1 ? nOp : 1;
                if (nLevel <= oldLevel - atten) {
                    setLight(nx, ny, nz, 0);
                    int nEmit = queryEmission(nwx, nwy, nwz);
                    if (nEmit > 0) {
                        pushIncrease(packQueueEntry(nIdx, 0, nEmit, ALL_DIRECTIONS_MASK) | FLAG_REEMIT);
                    }
                    pushDecrease(packQueueEntry(nIdx, nLevel, 0, ALL_DIRECTIONS_MASK ^ (1 << (d ^ 1))));
                } else if (nLevel > 1) {
                    pushIncrease(packQueueEntry(nIdx, nLevel, nLevel, ALL_DIRECTIONS_MASK));
                }
            }
        }
    }

    private void runBlockIncreaseBfs() {
        while (incHead != incTail) {
            long entry = popIncrease();
            statNodesVisited++;

            int idx = (int) entry;
            int lx = idx & 0x3F;
            int lz = (idx >>> 6) & 0x3F;
            int ly = idx >>> 12;
            int propLevel = (int) ((entry >>> SHIFT_PROP) & MAX_LIGHT);
            boolean isReemit = (entry & FLAG_REEMIT) != 0L;

            int cur = getLight(lx, ly, lz);
            if (isReemit) {
                if (cur >= propLevel) {
                    continue;
                }
                setLight(lx, ly, lz, propLevel);
            } else if (cur != propLevel) {
                continue;
            }
            if (propLevel <= 1) {
                continue;
            }

            int dirMask = (int) ((entry >>> SHIFT_DIR) & ALL_DIRECTIONS_MASK);
            int occU = queryOcclusion(windowOriginBx + lx, minLightY + ly, windowOriginBz + lz);
            int maxNeighbor = propLevel - 1;

            for (int d = 0; d < 6; d++) {
                if ((dirMask & (1 << d)) == 0) {
                    continue;
                }
                int nx = lx + DIR_DX[d];
                int ny = ly + DIR_DY[d];
                int nz = lz + DIR_DZ[d];
                if (nx < 0 || nx >= WINDOW_XZ || nz < 0 || nz >= WINDOW_XZ || ny < 0 || ny >= windowHeight) {
                    continue;
                }
                int nCur = getLight(nx, ny, nz);
                if (nCur >= maxNeighbor) {
                    continue;
                }
                int nwx = windowOriginBx + nx;
                int nwy = minLightY + ny;
                int nwz = windowOriginBz + nz;
                int occN = queryOcclusion(nwx, nwy, nwz);
                if (isFaceOccluded(occU, occN, d)) {
                    continue;
                }
                int nOp = queryOpacity(nwx, nwy, nwz);
                int atten = nOp > 1 ? nOp : 1;
                int newLevel = propLevel - atten;
                if (newLevel > nCur) {
                    if (setLight(nx, ny, nz, newLevel) && newLevel > 1) {
                        int nIdx = packLocalIndex(nx, ny, nz);
                        pushIncrease(packQueueEntry(nIdx, nCur, newLevel, ALL_DIRECTIONS_MASK ^ (1 << (d ^ 1))));
                    }
                }
            }
        }
    }

    // -------------------------------------------------------------------------
    // Sky light propagation
    // -------------------------------------------------------------------------

    /**
     * Initializes sky light for chunk column {@code (cx, cz)}, computes its 256-entry skylight
     * heightmap, fills sections strictly above the heightmap with uniform {@code 15} without BFS,
     * leaves sections fully below as uniform {@code 0} until touched, and propagates across
     * shaded boundaries and loaded neighbor chunks.
     */
    public synchronized void initSkyLightColumn(SectionLightStore store, int cx, int cz) {
        Objects.requireNonNull(store, "store");
        statSkyUpdates++;
        beginWindow(store, true, cx, cz);
        try {
            int[] hm = obtainHeightmap(store, cx, cz, true);
            int openSentinel = minWorldY - 1;
            Arrays.fill(hm, 0, COLUMN_AREA, openSentinel);

            int baseBx = cx << SECTION_SHIFT;
            int baseBz = cz << SECTION_SHIFT;
            int remaining = COLUMN_AREA;
            int maxHm = openSentinel;

            for (int sy = maxWorldSectionY; sy >= minWorldSectionY && remaining > 0; sy--) {
                if (store.isSectionEmpty(cx, sy, cz)) {
                    continue;
                }
                int secBaseY = sy << SECTION_SHIFT;
                for (int by = SECTION_MASK; by >= 0 && remaining > 0; by--) {
                    int wy = secBaseY + by;
                    for (int bz = 0; bz < SECTION_SIZE; bz++) {
                        int row = bz << SECTION_SHIFT;
                        int wz = baseBz + bz;
                        for (int bx = 0; bx < SECTION_SIZE; bx++) {
                            int col = row | bx;
                            if (hm[col] != openSentinel) {
                                continue;
                            }
                            if (blocksDirectSky(baseBx + bx, wy, wz)) {
                                hm[col] = wy;
                                if (wy > maxHm) {
                                    maxHm = wy;
                                }
                                remaining--;
                            }
                        }
                    }
                }
            }

            int minHm;
            if (remaining > 0) {
                minHm = openSentinel;
            } else {
                minHm = maxWorldY;
                for (int i = 0; i < COLUMN_AREA; i++) {
                    if (hm[i] < minHm) {
                        minHm = hm[i];
                    }
                }
            }

            int centerCol = 4; // ocx = 1, ocz = 1
            for (int osy = totalLightSections - 1; osy >= 0; osy--) {
                int sy = minLightSectionY + osy;
                int secMinY = sy << SECTION_SHIFT;
                int secMaxY = secMinY + SECTION_MASK;
                int slot = centerCol * totalLightSections + osy;
                if (maxHm < minWorldY || secMinY > maxHm) {
                    setSectionUniform(slot, MAX_LIGHT);
                } else if (minHm >= minWorldY && secMaxY <= minHm) {
                    setSectionUniform(slot, 0);
                } else {
                    byte[] arr = ensureSectionArray(slot, 0);
                    if (arr == null) {
                        continue;
                    }
                    fillNibble(arr, 0);
                    for (int bz = 0; bz < SECTION_SIZE; bz++) {
                        int row = bz << SECTION_SHIFT;
                        for (int bx = 0; bx < SECTION_SIZE; bx++) {
                            int h = hm[row | bx];
                            int startBy = h < minWorldY ? 0 : (h + 1) - secMinY;
                            if (startBy < 0) {
                                startBy = 0;
                            }
                            if (startBy >= SECTION_SIZE) {
                                continue;
                            }
                            for (int by = startBy; by < SECTION_SIZE; by++) {
                                setNibble(arr, (by << 8) | row | bx, MAX_LIGHT);
                            }
                        }
                    }
                    markDirty(slot);
                }
            }

            // Seed downward into each column's highest blocker (e.g. leaves or bottom slab) and
            // horizontally into adjacent shaded columns inside the center chunk.
            for (int bz = 0; bz < SECTION_SIZE; bz++) {
                int row = bz << SECTION_SHIFT;
                int lz = SECTION_SIZE + bz;
                for (int bx = 0; bx < SECTION_SIZE; bx++) {
                    int lx = SECTION_SIZE + bx;
                    int h = hm[row | bx];
                    int litStartY = h < minWorldY ? minLightY : h + 1;

                    if (h >= minWorldY && h + 1 <= maxLightY) {
                        int aboveIdx = packLocalIndex(lx, (h + 1) - minLightY, lz);
                        pushIncrease(packQueueEntry(aboveIdx, MAX_LIGHT, MAX_LIGHT, DIR_DOWN_BIT));
                    }

                    for (int d = DIR_NORTH; d <= DIR_EAST; d++) {
                        int nlx = lx + DIR_DX[d];
                        int nlz = lz + DIR_DZ[d];
                        if (nlx < SECTION_SIZE || nlx >= 2 * SECTION_SIZE
                            || nlz < SECTION_SIZE || nlz >= 2 * SECTION_SIZE) {
                            continue;
                        }
                        int nh = hm[((nlz - SECTION_SIZE) << SECTION_SHIFT) | (nlx - SECTION_SIZE)];
                        int nLitStartY = nh < minWorldY ? minLightY : nh + 1;
                        if (nLitStartY > litStartY) {
                            int dirBit = 1 << d;
                            int endY = Math.min(nLitStartY - 1, maxLightY);
                            for (int wy = litStartY; wy <= endY; wy++) {
                                pushIncrease(
                                    packQueueEntry(packLocalIndex(lx, wy - minLightY, lz), MAX_LIGHT, MAX_LIGHT, dirBit));
                            }
                        }
                    }
                }
            }

            // Exchange sky light across the four chunk-column borders, skipping uniform pairs.
            seedSkyChunkBorders(hm);

            if (incHead != incTail) {
                runSkyIncreaseBfs();
            }
        } finally {
            finishWindow();
        }
    }

    private void seedSkyChunkBorders(int[] hm) {
        int[] borderDirs = {DIR_NORTH, DIR_SOUTH, DIR_WEST, DIR_EAST};
        for (int bi = 0; bi < borderDirs.length; bi++) {
            int d = borderDirs[bi];
            int opp = d ^ 1;
            int outBit = 1 << d;
            int inBit = 1 << opp;
            int nocx = 1 + DIR_DX[d];
            int nocz = 1 + DIR_DZ[d];
            int nCol = nocz * WINDOW_CHUNKS + nocx;

            for (int osy = 0; osy < totalLightSections; osy++) {
                int nSlot = nCol * totalLightSections + osy;
                byte nState = loadSection(nSlot);
                if (nState == SEC_ABSENT) {
                    continue;
                }
                int cSlot = 4 * totalLightSections + osy;
                byte cState = loadSection(cSlot);
                boolean nUniform15 = nState == SEC_UNIFORM && (secUniform[nSlot] & 0xFF) == MAX_LIGHT;
                boolean nUniformLow = nState == SEC_UNIFORM && (secUniform[nSlot] & 0xFF) <= 1;
                boolean cUniform15 = cState == SEC_UNIFORM && (secUniform[cSlot] & 0xFF) == MAX_LIGHT;
                boolean cUniformLow = cState == SEC_UNIFORM && (secUniform[cSlot] & 0xFF) <= 1;
                if ((cUniform15 && nUniform15) || (cUniformLow && nUniformLow)) {
                    continue;
                }

                int secMinY = (minLightSectionY + osy) << SECTION_SHIFT;
                int baseLy = osy << SECTION_SHIFT;
                for (int i = 0; i < SECTION_SIZE; i++) {
                    int bx = d == DIR_WEST ? 0 : (d == DIR_EAST ? SECTION_MASK : i);
                    int bz = d == DIR_NORTH ? 0 : (d == DIR_SOUTH ? SECTION_MASK : i);
                    int lx = SECTION_SIZE + bx;
                    int lz = SECTION_SIZE + bz;
                    int nlx = lx + DIR_DX[d];
                    int nlz = lz + DIR_DZ[d];
                    int h = hm[(bz << SECTION_SHIFT) | bx];
                    int litStartY = h < minWorldY ? minLightY : h + 1;

                    for (int by = 0; by < SECTION_SIZE; by++) {
                        int wy = secMinY + by;
                        int ly = baseLy + by;
                        if (wy >= litStartY) {
                            if (!nUniform15 && getLight(nlx, ly, nlz) < MAX_LIGHT - 1) {
                                pushIncrease(
                                    packQueueEntry(packLocalIndex(lx, ly, lz), MAX_LIGHT, MAX_LIGHT, outBit));
                            }
                        } else if (!nUniformLow) {
                            int nLevel = getLight(nlx, ly, nlz);
                            if (nLevel > 1) {
                                pushIncrease(
                                    packQueueEntry(packLocalIndex(nlx, ly, nlz), nLevel, nLevel, inBit));
                            }
                        }
                    }
                }
            }
        }
    }

    /**
     * Updates sky light after a block change at world coordinates {@code (wx, wy, wz)}.
     *
     * <p>The caller must update the block's opacity and occlusion mask in {@code store} before
     * calling this method.
     */
    public synchronized void updateSkyLight(SectionLightStore store, int wx, int wy, int wz) {
        Objects.requireNonNull(store, "store");
        if (wy < minLightY || wy > maxLightY) {
            return;
        }
        statSkyUpdates++;
        int cx = wx >> SECTION_SHIFT;
        int cz = wz >> SECTION_SHIFT;
        beginWindow(store, true, cx, cz);
        try {
            int lx = wx - windowOriginBx;
            int ly = wy - minLightY;
            int lz = wz - windowOriginBz;
            int bx = wx & SECTION_MASK;
            int bz = wz & SECTION_MASK;
            int col = (bz << SECTION_SHIFT) | bx;
            int openSentinel = minWorldY - 1;

            int[] hm = obtainHeightmap(store, cx, cz, false);
            int oldHm;
            if (hm != null) {
                oldHm = hm[col];
            } else {
                // Lazy inference when updateSkyLight is invoked without prior initSkyLightColumn.
                hm = obtainHeightmap(store, cx, cz, true);
                inferHeightmapFromCurrentSky(hm, cx, cz);
                oldHm = hm[col];
            }

            int newOp = queryOpacity(wx, wy, wz);
            int newOcc = queryOcclusion(wx, wy, wz);
            boolean newBlocksSky = newOp > 0 || (newOcc & VERTICAL_OCCLUDE_MASK) != 0;

            int newHm = oldHm;
            if (wy >= minWorldY && wy <= maxWorldY) {
                if (wy > oldHm && newBlocksSky) {
                    newHm = wy;
                } else if (wy == oldHm && !newBlocksSky) {
                    newHm = findNextBlockerDown(store, cx, cz, bx, bz, wy - 1);
                }
            }
            if (newHm == openSentinel) {
                hm[col] = openSentinel;
            } else {
                hm[col] = newHm;
            }

            if (newHm < oldHm) {
                // Skylight hole opened: flood 15 straight down to the next blocker without vertical BFS.
                int bottomY = newHm < minWorldY ? minLightY : newHm + 1;
                for (int y = bottomY; y <= oldHm; y++) {
                    int yLy = y - minLightY;
                    int prev = getLight(lx, yLy, lz);
                    if (prev != MAX_LIGHT) {
                        setLight(lx, yLy, lz, MAX_LIGHT);
                    }
                    int mask = HORIZONTAL_DIRECTIONS_MASK;
                    if (y == bottomY && newHm >= minWorldY) {
                        mask |= DIR_DOWN_BIT;
                    }
                    pushIncrease(packQueueEntry(packLocalIndex(lx, yLy, lz), prev, MAX_LIGHT, mask));
                }
            } else if (newHm > oldHm) {
                // Skylight hole plugged: clear the former direct shaft and propagate decrease outward.
                int bottomY = oldHm < minWorldY ? minLightY : oldHm + 1;
                for (int y = bottomY; y <= newHm; y++) {
                    int yLy = y - minLightY;
                    int prev = getLight(lx, yLy, lz);
                    if (prev > 0) {
                        setLight(lx, yLy, lz, 0);
                        int mask = HORIZONTAL_DIRECTIONS_MASK;
                        long extra = 0L;
                        if (y == bottomY && oldHm >= minWorldY) {
                            mask |= DIR_DOWN_BIT;
                        }
                        if (y == newHm) {
                            mask |= DIR_DOWN_BIT | DIR_UP_BIT;
                            extra = FLAG_ORIGIN;
                        }
                        pushDecrease(packQueueEntry(packLocalIndex(lx, yLy, lz), prev, 0, mask) | extra);
                    }
                }
                // Re-seed directly from the lit voxel above the new plug (e.g. leaves or bottom slab).
                if (newHm + 1 <= maxLightY) {
                    int aboveLy = (newHm + 1) - minLightY;
                    int aboveLevel = getLight(lx, aboveLy, lz);
                    if (aboveLevel > 1) {
                        pushIncrease(
                            packQueueEntry(packLocalIndex(lx, aboveLy, lz), aboveLevel, aboveLevel, DIR_DOWN_BIT));
                    }
                }
            } else {
                // Heightmap unchanged.
                if (wy > oldHm && !newBlocksSky) {
                    return;
                }
                int originIdx = packLocalIndex(lx, ly, lz);
                int oldLevel = getLight(lx, ly, lz);
                if (oldLevel > 0) {
                    setLight(lx, ly, lz, 0);
                    pushDecrease(packQueueEntry(originIdx, oldLevel, 0, ALL_DIRECTIONS_MASK) | FLAG_ORIGIN);
                }
                for (int d = 0; d < 6; d++) {
                    int nx = lx + DIR_DX[d];
                    int ny = ly + DIR_DY[d];
                    int nz = lz + DIR_DZ[d];
                    if (ny < 0 || ny >= windowHeight) {
                        continue;
                    }
                    int nLevel = getLight(nx, ny, nz);
                    if (nLevel <= 1) {
                        continue;
                    }
                    int opp = d ^ 1;
                    int nOcc = queryOcclusion(windowOriginBx + nx, minLightY + ny, windowOriginBz + nz);
                    if (isFaceOccluded(nOcc, newOcc, opp)) {
                        continue;
                    }
                    int atten = (opp == DIR_DOWN && nLevel == MAX_LIGHT && newOp == 0)
                        ? 0
                        : (newOp > 1 ? newOp : 1);
                    if (nLevel - atten > 0) {
                        pushIncrease(packQueueEntry(packLocalIndex(nx, ny, nz), nLevel, nLevel, 1 << opp));
                    }
                }
            }

            if (decHead != decTail) {
                runSkyDecreaseBfs();
            }
            if (incHead != incTail) {
                runSkyIncreaseBfs();
            }
        } finally {
            finishWindow();
        }
    }

    private void runSkyDecreaseBfs() {
        while (decHead != decTail) {
            long entry = popDecrease();
            statNodesVisited++;

            int idx = (int) entry;
            int lx = idx & 0x3F;
            int lz = (idx >>> 6) & 0x3F;
            int ly = idx >>> 12;
            int oldLevel = (int) ((entry >>> SHIFT_OLD) & MAX_LIGHT);
            int dirMask = (int) ((entry >>> SHIFT_DIR) & ALL_DIRECTIONS_MASK);
            boolean isOrigin = (entry & FLAG_ORIGIN) != 0L;
            int occU = isOrigin
                ? OCCLUDE_NONE
                : queryOcclusion(windowOriginBx + lx, minLightY + ly, windowOriginBz + lz);

            for (int d = 0; d < 6; d++) {
                if ((dirMask & (1 << d)) == 0) {
                    continue;
                }
                int nx = lx + DIR_DX[d];
                int ny = ly + DIR_DY[d];
                int nz = lz + DIR_DZ[d];
                if (nx < 0 || nx >= WINDOW_XZ || nz < 0 || nz >= WINDOW_XZ || ny < 0 || ny >= windowHeight) {
                    continue;
                }
                int nLevel = getLight(nx, ny, nz);
                if (nLevel == 0) {
                    continue;
                }
                int nIdx = packLocalIndex(nx, ny, nz);
                if (oldLevel <= 1) {
                    if (nLevel > 1) {
                        pushIncrease(packQueueEntry(nIdx, nLevel, nLevel, ALL_DIRECTIONS_MASK));
                    }
                    continue;
                }
                int nwx = windowOriginBx + nx;
                int nwy = minLightY + ny;
                int nwz = windowOriginBz + nz;
                if (!isOrigin) {
                    int occN = queryOcclusion(nwx, nwy, nwz);
                    if (isFaceOccluded(occU, occN, d)) {
                        continue;
                    }
                }
                int nOp = queryOpacity(nwx, nwy, nwz);
                int atten = (d == DIR_DOWN && oldLevel == MAX_LIGHT && nOp == 0)
                    ? 0
                    : (nOp > 1 ? nOp : 1);
                if (nLevel <= oldLevel - atten) {
                    if (setLight(nx, ny, nz, 0)) {
                        pushDecrease(packQueueEntry(nIdx, nLevel, 0, ALL_DIRECTIONS_MASK ^ (1 << (d ^ 1))));
                    }
                } else if (nLevel > 1) {
                    pushIncrease(packQueueEntry(nIdx, nLevel, nLevel, ALL_DIRECTIONS_MASK));
                }
            }
        }
    }

    private void runSkyIncreaseBfs() {
        while (incHead != incTail) {
            long entry = popIncrease();
            statNodesVisited++;

            int idx = (int) entry;
            int lx = idx & 0x3F;
            int lz = (idx >>> 6) & 0x3F;
            int ly = idx >>> 12;
            int propLevel = (int) ((entry >>> SHIFT_PROP) & MAX_LIGHT);
            if (getLight(lx, ly, lz) != propLevel) {
                continue;
            }
            if (propLevel <= 1) {
                continue;
            }

            int dirMask = (int) ((entry >>> SHIFT_DIR) & ALL_DIRECTIONS_MASK);
            int occU = queryOcclusion(windowOriginBx + lx, minLightY + ly, windowOriginBz + lz);
            boolean canDropZero = propLevel == MAX_LIGHT;

            for (int d = 0; d < 6; d++) {
                if ((dirMask & (1 << d)) == 0) {
                    continue;
                }
                int nx = lx + DIR_DX[d];
                int ny = ly + DIR_DY[d];
                int nz = lz + DIR_DZ[d];
                if (nx < 0 || nx >= WINDOW_XZ || nz < 0 || nz >= WINDOW_XZ || ny < 0 || ny >= windowHeight) {
                    continue;
                }
                int nCur = getLight(nx, ny, nz);
                int maxPossible = (canDropZero && d == DIR_DOWN) ? MAX_LIGHT : (propLevel - 1);
                if (nCur >= maxPossible) {
                    continue;
                }
                int nwx = windowOriginBx + nx;
                int nwy = minLightY + ny;
                int nwz = windowOriginBz + nz;
                int occN = queryOcclusion(nwx, nwy, nwz);
                if (isFaceOccluded(occU, occN, d)) {
                    continue;
                }
                int nOp = queryOpacity(nwx, nwy, nwz);
                int atten = (canDropZero && d == DIR_DOWN && nOp == 0)
                    ? 0
                    : (nOp > 1 ? nOp : 1);
                int newLevel = propLevel - atten;
                if (newLevel > nCur) {
                    if (setLight(nx, ny, nz, newLevel) && newLevel > 1) {
                        int nIdx = packLocalIndex(nx, ny, nz);
                        pushIncrease(packQueueEntry(nIdx, nCur, newLevel, ALL_DIRECTIONS_MASK ^ (1 << (d ^ 1))));
                    }
                }
            }
        }
    }

    private boolean blocksDirectSky(int wx, int wy, int wz) {
        return queryOpacity(wx, wy, wz) > 0 || (queryOcclusion(wx, wy, wz) & VERTICAL_OCCLUDE_MASK) != 0;
    }

    private int findNextBlockerDown(SectionLightStore store, int cx, int cz, int bx, int bz, int startY) {
        if (startY < minWorldY) {
            return minWorldY - 1;
        }
        int wx = (cx << SECTION_SHIFT) + bx;
        int wz = (cz << SECTION_SHIFT) + bz;
        int startSy = startY >> SECTION_SHIFT;
        if (startSy > maxWorldSectionY) {
            startSy = maxWorldSectionY;
        }
        for (int sy = startSy; sy >= minWorldSectionY; sy--) {
            if (store.isSectionEmpty(cx, sy, cz)) {
                continue;
            }
            int secMin = sy << SECTION_SHIFT;
            int top = Math.min(startY, secMin + SECTION_MASK);
            for (int y = top; y >= secMin; y--) {
                if (blocksDirectSky(wx, y, wz)) {
                    return y;
                }
            }
        }
        return minWorldY - 1;
    }

    private void inferHeightmapFromCurrentSky(int[] hm, int cx, int cz) {
        int openSentinel = minWorldY - 1;
        int baseBx = cx << SECTION_SHIFT;
        int baseBz = cz << SECTION_SHIFT;
        for (int bz = 0; bz < SECTION_SIZE; bz++) {
            int row = bz << SECTION_SHIFT;
            int lz = SECTION_SIZE + bz;
            int wz = baseBz + bz;
            for (int bx = 0; bx < SECTION_SIZE; bx++) {
                int lx = SECTION_SIZE + bx;
                int wx = baseBx + bx;
                int found = openSentinel;
                for (int y = maxWorldY; y >= minWorldY; y--) {
                    int lvl = getLight(lx, y - minLightY, lz);
                    if (lvl < MAX_LIGHT) {
                        found = y;
                        break;
                    }
                    if ((queryOcclusion(wx, y, wz) & OCCLUDE_DOWN) != 0
                        && y - 1 >= minLightY
                        && getLight(lx, (y - 1) - minLightY, lz) < MAX_LIGHT) {
                        found = y;
                        break;
                    }
                }
                hm[row | bx] = found;
            }
        }
    }

    // -------------------------------------------------------------------------
    // Window cache & store queries
    // -------------------------------------------------------------------------

    private void beginWindow(SectionLightStore store, boolean isSky, int centerCx, int centerCz) {
        this.windowStore = store;
        this.windowIsSky = isSky;
        this.windowOriginCx = centerCx - 1;
        this.windowOriginCz = centerCz - 1;
        this.windowOriginBx = this.windowOriginCx << SECTION_SHIFT;
        this.windowOriginBz = this.windowOriginCz << SECTION_SHIFT;
        this.loadedCount = 0;
        this.touchedCount = 0;
        this.incHead = 0;
        this.incTail = 0;
        this.decHead = 0;
        this.decTail = 0;
    }

    private void finishWindow() {
        SectionLightStore store = this.windowStore;
        if (store != null) {
            for (int i = 0; i < touchedCount; i++) {
                int slot = touchedSlots[i];
                int col = slot / totalLightSections;
                int osy = slot - col * totalLightSections;
                int ocz = col / WINDOW_CHUNKS;
                int ocx = col - ocz * WINDOW_CHUNKS;
                int sx = windowOriginCx + ocx;
                int sy = minLightSectionY + osy;
                int sz = windowOriginCz + ocz;
                if (secState[slot] == SEC_UNIFORM) {
                    store.setUniformLight(windowIsSky, sx, sy, sz, secUniform[slot] & 0xFF);
                }
                store.markSectionDirty(windowIsSky, sx, sy, sz);
                statSectionsTouched++;
            }
            for (int i = 0; i < loadedCount; i++) {
                int slot = loadedSlots[i];
                if (secState[slot] == SEC_UNIFORM) {
                    statSkippedUniformSections++;
                }
                secState[slot] = SEC_UNLOADED;
                secData[slot] = null;
                secUniform[slot] = 0;
                secDirty[slot] = false;
            }
        }
        loadedCount = 0;
        touchedCount = 0;
        windowStore = null;
        incHead = 0;
        incTail = 0;
        decHead = 0;
        decTail = 0;
    }

    private void clearWindowOnly() {
        for (int i = 0; i < loadedCount; i++) {
            int slot = loadedSlots[i];
            secState[slot] = SEC_UNLOADED;
            secData[slot] = null;
            secUniform[slot] = 0;
            secDirty[slot] = false;
        }
        loadedCount = 0;
        touchedCount = 0;
        windowStore = null;
    }

    private int slotFor(int lx, int ly, int lz) {
        int col = (lz >>> SECTION_SHIFT) * WINDOW_CHUNKS + (lx >>> SECTION_SHIFT);
        return col * totalLightSections + (ly >>> SECTION_SHIFT);
    }

    private byte loadSection(int slot) {
        byte state = secState[slot];
        if (state != SEC_UNLOADED) {
            return state;
        }
        loadedSlots[loadedCount++] = slot;
        int col = slot / totalLightSections;
        int osy = slot - col * totalLightSections;
        int ocz = col / WINDOW_CHUNKS;
        int ocx = col - ocz * WINDOW_CHUNKS;
        int sx = windowOriginCx + ocx;
        int sy = minLightSectionY + osy;
        int sz = windowOriginCz + ocz;

        byte[] arr = windowStore.getLightArray(windowIsSky, sx, sy, sz);
        if (arr != null && arr.length >= NIBBLE_ARRAY_BYTES) {
            secData[slot] = arr;
            secState[slot] = SEC_ARRAY;
            return SEC_ARRAY;
        }
        int uniform = windowStore.getUniformLight(windowIsSky, sx, sy, sz);
        if (uniform < 0) {
            secState[slot] = SEC_ABSENT;
            secUniform[slot] = (byte) ((windowIsSky && sy == maxLightSectionY) ? MAX_LIGHT : 0);
            return SEC_ABSENT;
        }
        secState[slot] = SEC_UNIFORM;
        secUniform[slot] = (byte) clampLight(uniform);
        return SEC_UNIFORM;
    }

    private int getLight(int lx, int ly, int lz) {
        int slot = slotFor(lx, ly, lz);
        byte state = loadSection(slot);
        if (state == SEC_ARRAY) {
            return getNibble(secData[slot], ((ly & SECTION_MASK) << 8) | ((lz & SECTION_MASK) << 4) | (lx & SECTION_MASK));
        }
        return secUniform[slot] & 0xFF;
    }

    private boolean setLight(int lx, int ly, int lz, int value) {
        int slot = slotFor(lx, ly, lz);
        byte state = loadSection(slot);
        if (state == SEC_ABSENT) {
            return false;
        }
        if (state == SEC_UNIFORM) {
            int cur = secUniform[slot] & 0xFF;
            if (cur == value) {
                return true;
            }
            byte[] arr = ensureSectionArray(slot, cur);
            if (arr == null) {
                return false;
            }
            setNibble(arr, ((ly & SECTION_MASK) << 8) | ((lz & SECTION_MASK) << 4) | (lx & SECTION_MASK), value);
            markDirty(slot);
            return true;
        }
        setNibble(secData[slot], ((ly & SECTION_MASK) << 8) | ((lz & SECTION_MASK) << 4) | (lx & SECTION_MASK), value);
        markDirty(slot);
        return true;
    }

    private void setSectionUniform(int slot, int level) {
        byte state = loadSection(slot);
        if (state == SEC_ABSENT) {
            return;
        }
        int clamped = clampLight(level);
        if (state == SEC_UNIFORM && (secUniform[slot] & 0xFF) == clamped) {
            return;
        }
        secData[slot] = null;
        secState[slot] = SEC_UNIFORM;
        secUniform[slot] = (byte) clamped;
        markDirty(slot);
    }

    private byte[] ensureSectionArray(int slot, int fillLevel) {
        byte state = loadSection(slot);
        if (state == SEC_ABSENT) {
            return null;
        }
        if (state == SEC_ARRAY) {
            return secData[slot];
        }
        boolean pendingUniform = secDirty[slot];
        int level = pendingUniform ? (secUniform[slot] & 0xFF) : fillLevel;
        int col = slot / totalLightSections;
        int osy = slot - col * totalLightSections;
        int ocz = col / WINDOW_CHUNKS;
        int ocx = col - ocz * WINDOW_CHUNKS;
        byte[] arr = windowStore.getOrCreateLightArray(
            windowIsSky, windowOriginCx + ocx, minLightSectionY + osy, windowOriginCz + ocz, level);
        if (arr == null || arr.length < NIBBLE_ARRAY_BYTES) {
            secState[slot] = SEC_ABSENT;
            secData[slot] = null;
            return null;
        }
        if (pendingUniform) {
            // A deferred setSectionUniform changed this slot without flushing to the store yet, so
            // getOrCreateLightArray may return a stale existing array or one filled with the
            // store's previous uniform level.
            fillNibble(arr, level);
        }
        secData[slot] = arr;
        secState[slot] = SEC_ARRAY;
        return arr;
    }

    private void markDirty(int slot) {
        if (!secDirty[slot]) {
            secDirty[slot] = true;
            touchedSlots[touchedCount++] = slot;
        }
    }

    private int queryEmission(int wx, int wy, int wz) {
        if (wy < minWorldY || wy > maxWorldY) {
            return 0;
        }
        return clampLight(windowStore.getBlockEmission(wx, wy, wz));
    }

    private int queryOpacity(int wx, int wy, int wz) {
        if (wy < minWorldY || wy > maxWorldY) {
            return 0;
        }
        return clampLight(windowStore.getBlockOpacity(wx, wy, wz));
    }

    private int queryOcclusion(int wx, int wy, int wz) {
        if (wy < minWorldY || wy > maxWorldY) {
            return OCCLUDE_NONE;
        }
        return windowStore.getOcclusionMask(wx, wy, wz) & ALL_DIRECTIONS_MASK;
    }

    // -------------------------------------------------------------------------
    // Circular primitive BFS queues
    // -------------------------------------------------------------------------

    private void pushIncrease(long entry) {
        long[] q = incQueue;
        int cap = q.length;
        if (cap == 0) {
            q = new long[DEFAULT_QUEUE_CAPACITY];
            incQueue = q;
            cap = DEFAULT_QUEUE_CAPACITY;
        }
        int mask = cap - 1;
        int nextTail = (incTail + 1) & mask;
        if (nextTail == incHead) {
            q = growQueue(q, incHead, incTail);
            incQueue = q;
            incHead = 0;
            incTail = cap - 1;
            nextTail = cap;
        }
        q[incTail] = entry;
        incTail = nextTail;
    }

    private long popIncrease() {
        long[] q = incQueue;
        long val = q[incHead];
        incHead = (incHead + 1) & (q.length - 1);
        return val;
    }

    private void pushDecrease(long entry) {
        long[] q = decQueue;
        int cap = q.length;
        if (cap == 0) {
            q = new long[DEFAULT_QUEUE_CAPACITY];
            decQueue = q;
            cap = DEFAULT_QUEUE_CAPACITY;
        }
        int mask = cap - 1;
        int nextTail = (decTail + 1) & mask;
        if (nextTail == decHead) {
            q = growQueue(q, decHead, decTail);
            decQueue = q;
            decHead = 0;
            decTail = cap - 1;
            nextTail = cap;
        }
        q[decTail] = entry;
        decTail = nextTail;
    }

    private long popDecrease() {
        long[] q = decQueue;
        long val = q[decHead];
        decHead = (decHead + 1) & (q.length - 1);
        return val;
    }

    private static long[] growQueue(long[] old, int head, int tail) {
        int cap = old.length;
        int newCap = cap << 1;
        if (newCap <= cap) {
            throw new OutOfMemoryError("VesselLightEngine BFS queue exceeded maximum capacity");
        }
        long[] grown = new long[newCap];
        int first = cap - head;
        System.arraycopy(old, head, grown, 0, first);
        System.arraycopy(old, 0, grown, first, tail);
        return grown;
    }

    // -------------------------------------------------------------------------
    // Store-identity-keyed internal heightmap cache (weak store references)
    // -------------------------------------------------------------------------

    private static final class StoreHeightmapEntry extends WeakReference<SectionLightStore> {
        final int identityHash;
        long[] keys;
        boolean[] occupied;
        int[][] values;
        int size;
        boolean unlinked;
        StoreHeightmapEntry next;

        StoreHeightmapEntry(
            SectionLightStore store,
            int identityHash,
            ReferenceQueue<SectionLightStore> queue,
            StoreHeightmapEntry next
        ) {
            super(store, queue);
            this.identityHash = identityHash;
            this.keys = new long[INITIAL_HM_CAP];
            this.occupied = new boolean[INITIAL_HM_CAP];
            this.values = new int[INITIAL_HM_CAP][];
            this.next = next;
        }

        int[] get(long key) {
            if (size == 0 || keys == null || keys.length == 0) {
                return null;
            }
            int mask = keys.length - 1;
            int slot = mixChunkKey(key) & mask;
            while (occupied[slot]) {
                if (keys[slot] == key) {
                    return values[slot];
                }
                slot = (slot + 1) & mask;
            }
            return null;
        }

        boolean put(long key, int[] val) {
            if (keys == null || keys.length == 0) {
                keys = new long[INITIAL_HM_CAP];
                occupied = new boolean[INITIAL_HM_CAP];
                values = new int[INITIAL_HM_CAP][];
            } else if ((size + 1) * 8 > keys.length * 5) {
                rehash(keys.length << 1);
            }
            int mask = keys.length - 1;
            int slot = mixChunkKey(key) & mask;
            while (occupied[slot]) {
                if (keys[slot] == key) {
                    values[slot] = val;
                    return false;
                }
                slot = (slot + 1) & mask;
            }
            occupied[slot] = true;
            keys[slot] = key;
            values[slot] = val;
            size++;
            return true;
        }

        boolean remove(long key) {
            if (size == 0 || keys == null || keys.length == 0) {
                return false;
            }
            int mask = keys.length - 1;
            int slot = mixChunkKey(key) & mask;
            while (occupied[slot]) {
                if (keys[slot] == key) {
                    int hole = slot;
                    int cur = (hole + 1) & mask;
                    while (occupied[cur]) {
                        int home = mixChunkKey(keys[cur]) & mask;
                        if (((cur - hole) & mask) <= ((cur - home) & mask)) {
                            keys[hole] = keys[cur];
                            values[hole] = values[cur];
                            hole = cur;
                        }
                        cur = (cur + 1) & mask;
                    }
                    occupied[hole] = false;
                    values[hole] = null;
                    size--;
                    return true;
                }
                slot = (slot + 1) & mask;
            }
            return false;
        }

        private void rehash(int newCap) {
            long[] oldKeys = keys;
            boolean[] oldOcc = occupied;
            int[][] oldVals = values;
            keys = new long[newCap];
            occupied = new boolean[newCap];
            values = new int[newCap][];
            int mask = newCap - 1;
            for (int i = 0; i < oldKeys.length; i++) {
                if (oldOcc[i]) {
                    int slot = mixChunkKey(oldKeys[i]) & mask;
                    while (occupied[slot]) {
                        slot = (slot + 1) & mask;
                    }
                    occupied[slot] = true;
                    keys[slot] = oldKeys[i];
                    values[slot] = oldVals[i];
                }
            }
        }

        void releaseArrays() {
            keys = null;
            occupied = null;
            values = null;
            size = 0;
        }
    }

    private static long packChunkKey(int cx, int cz) {
        return (((long) cx) << 32) | ((long) cz & 0xFFFFFFFFL);
    }

    private static int mixChunkKey(long k) {
        k ^= k >>> 33;
        k *= 0xFF51AFD7ED558CCDL;
        k ^= k >>> 33;
        return (int) k;
    }

    private static int mixIdentityHash(int h) {
        h ^= h >>> 16;
        h *= 0x7FEB352D;
        h ^= h >>> 15;
        return h;
    }

    private int[] obtainHeightmap(SectionLightStore store, int cx, int cz, boolean create) {
        int[] ext = store.getHeightmap(cx, cz);
        if (ext != null && ext.length >= COLUMN_AREA) {
            return ext;
        }
        long key = packChunkKey(cx, cz);
        StoreHeightmapEntry entry = findStoreEntry(store);
        int[] existing = entry != null ? entry.get(key) : null;
        if (existing != null || !create) {
            if (hmStoreCount == 0) {
                hmBuckets = null;
            }
            return existing;
        }
        if (entry == null) {
            entry = createStoreEntry(store);
        }
        int[] fresh = new int[COLUMN_AREA];
        if (entry.put(key, fresh)) {
            hmSize++;
        }
        return fresh;
    }

    private void expungeStaleStores() {
        Reference<? extends SectionLightStore> ref;
        while ((ref = hmRefQueue.poll()) != null) {
            StoreHeightmapEntry stale = (StoreHeightmapEntry) ref;
            if (!stale.unlinked) {
                unlinkStoreEntry(stale);
            }
        }
    }

    private void pruneClearedStores() {
        expungeStaleStores();
        StoreHeightmapEntry[] buckets = hmBuckets;
        if (buckets == null || hmStoreCount == 0) {
            return;
        }
        for (int i = 0; i < buckets.length; i++) {
            StoreHeightmapEntry prev = null;
            StoreHeightmapEntry cur = buckets[i];
            while (cur != null) {
                StoreHeightmapEntry next = cur.next;
                if (cur.get() == null) {
                    retireStoreEntry(i, prev, cur);
                } else {
                    prev = cur;
                }
                cur = next;
            }
        }
        if (hmStoreCount == 0) {
            hmBuckets = null;
        }
    }

    private StoreHeightmapEntry findStoreEntry(SectionLightStore store) {
        expungeStaleStores();
        StoreHeightmapEntry[] buckets = hmBuckets;
        if (buckets == null || hmStoreCount == 0) {
            return null;
        }
        int hash = mixIdentityHash(System.identityHashCode(store));
        int bucket = hash & (buckets.length - 1);
        StoreHeightmapEntry prev = null;
        StoreHeightmapEntry cur = buckets[bucket];
        while (cur != null) {
            StoreHeightmapEntry next = cur.next;
            SectionLightStore ref = cur.get();
            if (ref == null) {
                retireStoreEntry(bucket, prev, cur);
            } else if (cur.identityHash == hash && ref == store) {
                return cur;
            } else {
                prev = cur;
            }
            cur = next;
        }
        return null;
    }

    private StoreHeightmapEntry createStoreEntry(SectionLightStore store) {
        if (hmBuckets == null) {
            hmBuckets = new StoreHeightmapEntry[INITIAL_HM_STORE_BUCKETS];
        } else if (hmBuckets.length < (1 << 30) && hmStoreCount * 4L >= hmBuckets.length * 3L) {
            rehashStoreBuckets(hmBuckets.length << 1);
        }
        int hash = mixIdentityHash(System.identityHashCode(store));
        int bucket = hash & (hmBuckets.length - 1);
        StoreHeightmapEntry created = new StoreHeightmapEntry(store, hash, hmRefQueue, hmBuckets[bucket]);
        hmBuckets[bucket] = created;
        hmStoreCount++;
        return created;
    }

    private int[] getUniqueInternalHeightmap(long key) {
        pruneClearedStores();
        StoreHeightmapEntry[] buckets = hmBuckets;
        if (buckets == null || hmStoreCount == 0) {
            return null;
        }
        int[] match = null;
        for (int i = 0; i < buckets.length; i++) {
            StoreHeightmapEntry cur = buckets[i];
            while (cur != null) {
                int[] hm = cur.get(key);
                if (hm != null) {
                    if (match != null) {
                        return null;
                    }
                    match = hm;
                }
                cur = cur.next;
            }
        }
        return match;
    }

    private void removeInternalHeightmap(SectionLightStore store, long key) {
        StoreHeightmapEntry entry = findStoreEntry(store);
        if (entry != null && entry.remove(key)) {
            hmSize--;
            if (entry.size == 0) {
                unlinkStoreEntry(entry);
            }
        }
        if (hmStoreCount == 0) {
            hmBuckets = null;
        }
    }

    private void removeInternalHeightmapAll(long key) {
        expungeStaleStores();
        StoreHeightmapEntry[] buckets = hmBuckets;
        if (buckets == null || hmStoreCount == 0) {
            return;
        }
        for (int i = 0; i < buckets.length; i++) {
            StoreHeightmapEntry prev = null;
            StoreHeightmapEntry cur = buckets[i];
            while (cur != null) {
                StoreHeightmapEntry next = cur.next;
                if (cur.get() == null) {
                    retireStoreEntry(i, prev, cur);
                } else if (cur.remove(key)) {
                    hmSize--;
                    if (cur.size == 0) {
                        retireStoreEntry(i, prev, cur);
                    } else {
                        prev = cur;
                    }
                } else {
                    prev = cur;
                }
                cur = next;
            }
        }
        if (hmStoreCount == 0) {
            hmBuckets = null;
        }
    }

    private void unlinkStoreEntry(StoreHeightmapEntry target) {
        if (target.unlinked) {
            return;
        }
        StoreHeightmapEntry[] buckets = hmBuckets;
        if (buckets != null) {
            int bucket = target.identityHash & (buckets.length - 1);
            StoreHeightmapEntry prev = null;
            StoreHeightmapEntry cur = buckets[bucket];
            while (cur != null) {
                if (cur == target) {
                    retireStoreEntry(bucket, prev, cur);
                    return;
                }
                prev = cur;
                cur = cur.next;
            }
        }
        target.unlinked = true;
        target.releaseArrays();
        target.clear();
    }

    private void retireStoreEntry(int bucket, StoreHeightmapEntry prev, StoreHeightmapEntry cur) {
        if (prev == null) {
            hmBuckets[bucket] = cur.next;
        } else {
            prev.next = cur.next;
        }
        cur.next = null;
        cur.unlinked = true;
        hmSize -= cur.size;
        hmStoreCount--;
        cur.releaseArrays();
        cur.clear();
    }

    private void rehashStoreBuckets(int newCap) {
        StoreHeightmapEntry[] oldBuckets = hmBuckets;
        StoreHeightmapEntry[] nextBuckets = new StoreHeightmapEntry[newCap];
        int mask = newCap - 1;
        for (int i = 0; i < oldBuckets.length; i++) {
            StoreHeightmapEntry cur = oldBuckets[i];
            while (cur != null) {
                StoreHeightmapEntry next = cur.next;
                if (cur.get() == null) {
                    cur.next = null;
                    cur.unlinked = true;
                    hmSize -= cur.size;
                    hmStoreCount--;
                    cur.releaseArrays();
                    cur.clear();
                } else {
                    int bucket = cur.identityHash & mask;
                    cur.next = nextBuckets[bucket];
                    nextBuckets[bucket] = cur;
                }
                cur = next;
            }
        }
        hmBuckets = nextBuckets;
    }

    private void resetInternalHeightmaps() {
        StoreHeightmapEntry[] buckets = hmBuckets;
        if (buckets != null) {
            for (int i = 0; i < buckets.length; i++) {
                StoreHeightmapEntry cur = buckets[i];
                while (cur != null) {
                    StoreHeightmapEntry next = cur.next;
                    cur.next = null;
                    cur.unlinked = true;
                    cur.releaseArrays();
                    cur.clear();
                    cur = next;
                }
                buckets[i] = null;
            }
            hmBuckets = null;
        }
        hmStoreCount = 0;
        hmSize = 0;
        while (hmRefQueue.poll() != null) {
            // Drain enqueued stale references.
        }
    }
}