package com.marrow.hostcore;

import java.util.Arrays;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicLongArray;
import java.util.function.Supplier;

/**
 * Pure Java 8, zero-FFM in-JVM runtime helpers invoked directly by {@code MCPT1}
 * AOT-patched Minecraft classes.
 *
 * <p>Provides three allocation-conscious primitives with zero external dependencies:
 * <ul>
 *   <li>{@link CompactStateSchema} and {@link CompactStateTable}: shared mixed-radix
 *       blockstate lookup tables replacing per-state Guava {@code ArrayTable} graphs.</li>
 *   <li>{@link StartupDeduplicator}: transient reload-scoped canonicalizer for immutable
 *       {@code int[]} buffers (such as {@code BakedQuad.vertices}) and objects, releasing
 *       its backing maps immediately on {@link StartupDeduplicator#endReload()}.</li>
 *   <li>{@link LazyDfuHolder}: double-checked volatile lazy initializer wrapper for
 *       deferring {@code DataFixers} construction until first use.</li>
 * </ul>
 */
public final class VesselAotRuntime {
    /** Packed Minecraft version tag for 1.7.10. */
    public static final int MC_1_7_10 = 10710;
    /** Packed Minecraft version tag for 1.21.1. */
    public static final int MC_1_21_1 = 12101;
    /** Packed Minecraft version tag for 26.1.2. */
    public static final int MC_26_1_2 = 260102;

    /** Minimum conservative frustum plane epsilon in blocks to avoid sub-millimeter pop-in. */
    public static final double FRUSTUM_EPSILON = 1.0e-3d;
    /** Relative half-extent scale factor added to absorb float32 frustum plane rounding. */
    public static final double FRUSTUM_EXTENT_EPS_SCALE = 1.0e-4d;
    /** Outward AABB expansion (1/16 block) applied to chunk-border leaves and overhanging foliage. */
    public static final double CHUNK_BORDER_LEAF_PAD = 0.0625d;
    /** Vertical AABB height threshold in blocks above which entities receive tall-entity padding. */
    public static final double TALL_ENTITY_HEIGHT_THRESHOLD = 2.0d;
    /** Outward vertical safety padding (1/16 block) applied to tall entity AABBs. */
    public static final double TALL_ENTITY_PAD = 0.0625d;

    /** Cull flag bitmask for ordinary cullable targets. */
    public static final int CULL_FLAG_NONE = 0;
    /** Cull flag bit for glowing entities whose outlines remain visible through walls. */
    public static final int CULL_FLAG_GLOWING = 1 << 0;
    /** Cull flag bit for beacons and global-render block entities with beams outside their AABB. */
    public static final int CULL_FLAG_BEACON = 1 << 1;
    /** Cull flag bit for boss entities (Ender Dragon, Wither, Elder Guardian, Warden). */
    public static final int CULL_FLAG_BOSS = 1 << 2;
    /** Cull flag bit for caller-marked targets that must never be culled. */
    public static final int CULL_FLAG_ALWAYS_VISIBLE = 1 << 3;
    /** Cull flag bit for end portals and end gateways whose beams/planes exceed a 1x1x1 block. */
    public static final int CULL_FLAG_END_PORTAL = 1 << 4;
    /** Cull flag bit for transparent/translucent targets receiving conservative padding. */
    public static final int CULL_FLAG_TRANSPARENT = 1 << 5;
    /** Cull flag bit for chunk-border leaves receiving {@link #CHUNK_BORDER_LEAF_PAD}. */
    public static final int CULL_FLAG_CHUNK_BORDER_LEAF = 1 << 6;
    /** Combined mask of cull flags that unconditionally exempt a target from culling. */
    public static final int CULL_FLAG_EXEMPT_MASK = CULL_FLAG_GLOWING
        | CULL_FLAG_BEACON
        | CULL_FLAG_BOSS
        | CULL_FLAG_ALWAYS_VISIBLE
        | CULL_FLAG_END_PORTAL;

    private static final long OBJ_HEADER_BYTES = 12L;
    private static final long ARRAY_HEADER_BYTES = 16L;
    private static final long REF_BYTES = 4L;
    private static final long INT_BYTES = 4L;
    private static final long LONG_BYTES = 8L;
    private static final double SECTION_EXTENT = 16.0d;
    private static final double DEG_TO_RAD = Math.PI / 180.0d;

    private static final DrawStateCache SHARED_DRAW_CACHE = new DrawStateCache();
    private static final StartupDeduplicator SHARED_DEDUPLICATOR = new StartupDeduplicator();
    private static final ConcurrentHashMap<CompactStateSchema, CompactStateSchema> SHARED_SCHEMA_POOL =
        new ConcurrentHashMap<CompactStateSchema, CompactStateSchema>();

    private VesselAotRuntime() {}

    /**
     * Returns the lowest default Overworld chunk-section Y coordinate for {@code mcVersion}
     * ({@code 0} on 1.7.10, {@code -4} on 1.21.1 and 26.1.2).
     */
    public static int minSectionY(int mcVersion) {
        return mcVersion > 0 && mcVersion < 11800 ? 0 : -4;
    }

    /**
     * Returns the highest default Overworld chunk-section Y coordinate (inclusive) for
     * {@code mcVersion} ({@code 15} on 1.7.10, {@code 19} on 1.21.1 and 26.1.2).
     */
    public static int maxSectionY(int mcVersion) {
        return mcVersion > 0 && mcVersion < 11800 ? 15 : 19;
    }

    /** Packs section coordinates {@code (sx, sy, sz)} using Minecraft's 22-20-22 bit layout. */
    public static long packSectionKey(int sx, int sy, int sz) {
        return (((long) sx & 0x3FFFFFL) << 42)
            | (((long) sz & 0x3FFFFFL) << 20)
            | ((long) sy & 0xFFFFFL);
    }

    /** Packs chunk column coordinates {@code (cx, cz)} into a unique 64-bit key. */
    public static long packChunkKey(int cx, int cz) {
        return (((long) cx) << 32) | ((long) cz & 0xFFFFFFFFL);
    }

    /** Returns {@code true} when {@code flags} carries any unconditional cull-exemption bit. */
    public static boolean isCullExempt(int flags) {
        return (flags & CULL_FLAG_EXEMPT_MASK) != 0;
    }

    /** Returns the shared process-wide {@link DrawStateCache}. */
    public static DrawStateCache drawStateCache() {
        return SHARED_DRAW_CACHE;
    }

    /** Returns the shared process-wide {@link StartupDeduplicator}. */
    public static StartupDeduplicator sharedDeduplicator() {
        return SHARED_DEDUPLICATOR;
    }

    /**
     * Canonicalizes {@code schema} in the shared {@link CompactStateSchema} pool so blocks
     * with identical property cardinalities share a single immutable schema object.
     * Returns {@code null} when {@code schema} is {@code null}.
     */
    public static CompactStateSchema internSchema(CompactStateSchema schema) {
        if (schema == null) {
            return null;
        }
        CompactStateSchema existing = SHARED_SCHEMA_POOL.get(schema);
        if (existing != null) {
            return existing;
        }
        CompactStateSchema raced = SHARED_SCHEMA_POOL.putIfAbsent(schema, schema);
        return raced != null ? raced : schema;
    }

    /** Returns the number of canonical {@link CompactStateSchema} entries currently retained. */
    public static int sharedSchemaCount() {
        return SHARED_SCHEMA_POOL.size();
    }

    /** Marks chunk section {@code (dim, sx, sy, sz)} dirty in the shared draw-state cache. */
    public static int onSectionDirty(int dim, int sx, int sy, int sz) {
        return SHARED_DRAW_CACHE.onSectionDirty(dim, sx, sy, sz);
    }

    /** Marks Overworld ({@code dim = 0}) chunk section {@code (sx, sy, sz)} dirty. */
    public static int onSectionDirty(int sx, int sy, int sz) {
        return SHARED_DRAW_CACHE.onSectionDirty(0, sx, sy, sz);
    }

    /** Evicts all cached draw sections in chunk column {@code (dim, cx, cz)}. */
    public static int onChunkUnload(int dim, int cx, int cz) {
        return SHARED_DRAW_CACHE.onChunkUnload(dim, cx, cz);
    }

    /** Evicts all cached draw sections in Overworld ({@code dim = 0}) chunk column {@code (cx, cz)}. */
    public static int onChunkUnload(int cx, int cz) {
        return SHARED_DRAW_CACHE.onChunkUnload(0, cx, cz);
    }

    /** Evicts all cached draw sections for dimension {@code dim}. */
    public static int onWorldUnload(int dim) {
        return SHARED_DRAW_CACHE.onWorldUnload(dim);
    }

    /**
     * Evicts all cached draw sections across every dimension and releases any active reload
     * deduplication tables so zero world-scoped references remain retained.
     */
    public static int onWorldUnload() {
        int removed = SHARED_DRAW_CACHE.clear();
        SHARED_DEDUPLICATOR.endReload();
        return removed;
    }

    /**
     * Releases all shared caches retained by {@link VesselAotRuntime} (draw-state cache,
     * active reload deduplication tables, and shared schema pool).
     */
    public static void onShutdown() {
        SHARED_DRAW_CACHE.clear();
        SHARED_DEDUPLICATOR.endReload();
        SHARED_SCHEMA_POOL.clear();
    }

    /** Returns the total number of entries currently retained across shared Vessel AOT caches. */
    public static long totalRetainedEntries() {
        return (long) SHARED_DRAW_CACHE.sectionCount()
            + SHARED_DEDUPLICATOR.retainedEntryCount()
            + SHARED_SCHEMA_POOL.mappingCount();
    }

    /**
     * Immutable mixed-radix property schema shared across all states of a block
     * (or across distinct blocks with identical property cardinalities).
     *
     * <p>Uses row-major (big-endian) strides where the last property varies fastest,
     * matching Minecraft's {@code StateDefinition} cartesian product order:
     * {@code strides[n - 1] = 1} and {@code strides[i] = strides[i + 1] * cards[i + 1]}.
     * A zero-property schema represents a single state ({@code stateCount() == 1}).
     */
    public static final class CompactStateSchema {
        final int[] cards;
        final int[] strides;
        final int stateCount;

        /**
         * Builds a schema from the ordered list of property value cardinalities.
         *
         * @param cardinalities non-null array where every entry is strictly positive and the
         *                      product fits in a signed 32-bit {@code int}.
         * @throws NullPointerException     if {@code cardinalities} is {@code null}.
         * @throws IllegalArgumentException if any cardinality is {@code <= 0} or the product overflows {@code int}.
         */
        public CompactStateSchema(int... cardinalities) {
            Objects.requireNonNull(cardinalities, "cardinalities");
            int n = cardinalities.length;
            int[] copiedCards = new int[n];
            int[] computedStrides = new int[n];
            long product = 1L;
            for (int i = n - 1; i >= 0; i--) {
                int card = cardinalities[i];
                if (card <= 0) {
                    throw new IllegalArgumentException(
                        "cardinality[" + i + "] must be positive, got " + card
                    );
                }
                copiedCards[i] = card;
                computedStrides[i] = (int) product;
                product *= card;
                if (product > Integer.MAX_VALUE) {
                    throw new IllegalArgumentException(
                        "state count overflow while adding cardinality[" + i + "]=" + card
                    );
                }
            }
            this.cards = copiedCards;
            this.strides = computedStrides;
            this.stateCount = (int) product;
        }

        /** Returns the number of properties in this schema. */
        public int propertyCount() {
            return cards.length;
        }

        /** Returns the total number of distinct states ({@code >= 1}). */
        public int stateCount() {
            return stateCount;
        }

        /** Returns the cardinality (number of valid values) of property {@code propIndex}. */
        public int cardinality(int propIndex) {
            checkPropIndex(propIndex);
            return cards[propIndex];
        }

        /** Returns the flat-array stride of property {@code propIndex}. */
        public int stride(int propIndex) {
            checkPropIndex(propIndex);
            return strides[propIndex];
        }

        /** Returns a defensive copy of the property cardinalities array. */
        public int[] cardinalities() {
            return cards.clone();
        }

        /** Returns a defensive copy of the mixed-radix strides array. */
        public int[] strides() {
            return strides.clone();
        }

        /** Returns the value index of {@code propIndex} encoded inside {@code stateIndex}. */
        public int valueIndex(int stateIndex, int propIndex) {
            checkStateIndex(stateIndex);
            checkPropIndex(propIndex);
            return (stateIndex / strides[propIndex]) % cards[propIndex];
        }

        /**
         * Computes the flat index of the state obtained by replacing property {@code propIndex}
         * of {@code stateIndex} with {@code newValueIndex}.
         *
         * <p>Performs pure integer arithmetic with zero allocation and zero map lookup.
         *
         * @throws IndexOutOfBoundsException if any index is outside its valid range.
         */
        public int neighborIndex(int stateIndex, int propIndex, int newValueIndex) {
            checkStateIndex(stateIndex);
            checkPropIndex(propIndex);
            int card = cards[propIndex];
            if (newValueIndex < 0 || newValueIndex >= card) {
                throw new IndexOutOfBoundsException(
                    "newValueIndex=" + newValueIndex + " out of bounds for cardinality " + card
                );
            }
            int stride = strides[propIndex];
            int current = (stateIndex / stride) % card;
            return stateIndex + (newValueIndex - current) * stride;
        }

        /**
         * Encodes a full tuple of property value indices into a flat state index.
         *
         * @throws NullPointerException      if {@code valueIndices} is {@code null}.
         * @throws IllegalArgumentException  if {@code valueIndices.length != propertyCount()}.
         * @throws IndexOutOfBoundsException if any value index is outside {@code [0, cards[i])}.
         */
        public int indexOf(int... valueIndices) {
            Objects.requireNonNull(valueIndices, "valueIndices");
            if (valueIndices.length != cards.length) {
                throw new IllegalArgumentException(
                    "valueIndices.length (" + valueIndices.length + ") != propertyCount (" + cards.length + ")"
                );
            }
            int index = 0;
            for (int i = 0; i < cards.length; i++) {
                int v = valueIndices[i];
                int card = cards[i];
                if (v < 0 || v >= card) {
                    throw new IndexOutOfBoundsException(
                        "valueIndices[" + i + "]=" + v + " out of bounds for cardinality " + card
                    );
                }
                index += v * strides[i];
            }
            return index;
        }

        /** Decodes {@code stateIndex} into a newly allocated array of property value indices. */
        public int[] decode(int stateIndex) {
            int[] out = new int[cards.length];
            decodeInto(stateIndex, out);
            return out;
        }

        /**
         * Decodes {@code stateIndex} into the caller-supplied {@code out} array without allocating.
         *
         * @throws NullPointerException      if {@code out} is {@code null}.
         * @throws IllegalArgumentException  if {@code out.length < propertyCount()}.
         * @throws IndexOutOfBoundsException if {@code stateIndex} is outside {@code [0, stateCount())}.
         */
        public void decodeInto(int stateIndex, int[] out) {
            checkStateIndex(stateIndex);
            Objects.requireNonNull(out, "out");
            if (out.length < cards.length) {
                throw new IllegalArgumentException(
                    "out.length (" + out.length + ") < propertyCount (" + cards.length + ")"
                );
            }
            for (int i = 0; i < cards.length; i++) {
                out[i] = (stateIndex / strides[i]) % cards[i];
            }
        }

        void checkStateIndex(int stateIndex) {
            if (stateIndex < 0 || stateIndex >= stateCount) {
                throw new IndexOutOfBoundsException(
                    "stateIndex=" + stateIndex + " out of bounds for stateCount " + stateCount
                );
            }
        }

        private void checkPropIndex(int propIndex) {
            if (propIndex < 0 || propIndex >= cards.length) {
                throw new IndexOutOfBoundsException(
                    "propIndex=" + propIndex + " out of bounds for propertyCount " + cards.length
                );
            }
        }

        @Override
        public boolean equals(Object o) {
            if (this == o) {
                return true;
            }
            if (!(o instanceof CompactStateSchema)) {
                return false;
            }
            CompactStateSchema other = (CompactStateSchema) o;
            return Arrays.equals(this.cards, other.cards);
        }

        @Override
        public int hashCode() {
            return Arrays.hashCode(cards);
        }

        @Override
        public String toString() {
            return "CompactStateSchema{cards=" + Arrays.toString(cards)
                + ", strides=" + Arrays.toString(strides)
                + ", stateCount=" + stateCount + "}";
        }
    }

    /**
     * Single flat shared state array paired with a {@link CompactStateSchema}, replacing
     * per-state Guava {@code ArrayTable} neighbor matrices on the JVM heap.
     */
    public static final class CompactStateTable {
        // HotSpot 64-bit compressed-OOPs shallow sizes (12 B header, 4 B ref, 8 B alignment).
        // Guava ArrayTable holds 5 structural refs (rowList, columnList, rowKeyToIndex,
        // columnKeyToIndex, array) plus 2 cached map view refs (columnMap, rowMap).
        private static final long ARRAY_TABLE_SHELL_BYTES = align8(OBJ_HEADER_BYTES + 7L * REF_BYTES);
        private static final long IMMUTABLE_LIST_SHELL_BYTES = align8(OBJ_HEADER_BYTES + REF_BYTES);
        // RegularImmutableMap shell (header + entry array ref + hash table ref + size int).
        private static final long IMMUTABLE_MAP_SHELL_BYTES = align8(OBJ_HEADER_BYTES + 2L * REF_BYTES + INT_BYTES);
        private static final long SCHEMA_SHELL_BYTES = align8(OBJ_HEADER_BYTES + 2L * REF_BYTES + INT_BYTES);
        private static final long TABLE_SHELL_BYTES = align8(OBJ_HEADER_BYTES + 2L * REF_BYTES);

        private final CompactStateSchema schema;
        private final Object[] states;

        /**
         * Creates a compact state table holding a defensive copy of {@code states}.
         *
         * @param schema shared mixed-radix property schema.
         * @param states flat state array of length {@code schema.stateCount()} with no {@code null} slots.
         * @throws NullPointerException     if {@code schema}, {@code states}, or any entry in {@code states} is {@code null}.
         * @throws IllegalArgumentException if {@code states.length != schema.stateCount()}.
         */
        public CompactStateTable(CompactStateSchema schema, Object[] states) {
            this.schema = Objects.requireNonNull(schema, "schema");
            Objects.requireNonNull(states, "states");
            if (states.length != schema.stateCount) {
                throw new IllegalArgumentException(
                    "states.length (" + states.length + ") != schema.stateCount (" + schema.stateCount + ")"
                );
            }
            Object[] copy = states.clone();
            for (int i = 0; i < copy.length; i++) {
                if (copy[i] == null) {
                    throw new NullPointerException("states[" + i + "] must not be null");
                }
            }
            this.states = copy;
        }

        /** Returns the schema describing this table's mixed-radix layout. */
        public CompactStateSchema schema() {
            return schema;
        }

        /** Returns the total number of states stored in this table. */
        public int stateCount() {
            return states.length;
        }

        /** Returns the number of properties in the backing schema. */
        public int propertyCount() {
            return schema.cards.length;
        }

        /** Returns the state at flat index {@code stateIndex}. */
        public Object state(int stateIndex) {
            schema.checkStateIndex(stateIndex);
            return states[stateIndex];
        }

        /**
         * Delegates to {@link CompactStateSchema#neighborIndex(int, int, int)}.
         *
         * @throws IndexOutOfBoundsException if any index is outside its valid range.
         */
        public int neighborIndex(int stateIndex, int propIndex, int newValueIndex) {
            return schema.neighborIndex(stateIndex, propIndex, newValueIndex);
        }

        /**
         * Validates all indices and returns {@code states[neighborIndex(stateIndex, propIndex, newValueIndex)]}.
         *
         * @throws IndexOutOfBoundsException if any index is outside its valid range.
         */
        public Object getNeighbor(int stateIndex, int propIndex, int newValueIndex) {
            return states[schema.neighborIndex(stateIndex, propIndex, newValueIndex)];
        }

        /**
         * Returns a conservative estimate of JVM heap bytes saved (HotSpot 64-bit with
         * compressed OOPs: 12 B object header, 16 B array header, 4 B reference, 8 B alignment)
         * by storing one shared {@link CompactStateTable} plus a per-state {@code int} index
         * instead of one Guava {@code ArrayTable} per state.
         *
         * <p>Because individual property cardinalities are not supplied, the distinct column
         * count is lower-bounded by {@code ceil(stateCount^(1 / propCount))}, and extra
         * {@code RegularImmutableMap} hash-table arrays and {@code StateHolder.values} maps
         * are omitted. When {@code stateCount <= 1} or {@code propCount == 0}, vanilla shares
         * an empty singleton table (0 bytes), so the returned delta is negative to reflect the
         * fixed cost of the compact table honestly.
         *
         * @param stateCount non-negative total state count.
         * @param propCount  non-negative property count.
         * @return signed estimated bytes saved (negative when the compact table is larger);
         *         returns {@code 0} when {@code stateCount == 0}.
         * @throws IllegalArgumentException if {@code stateCount < 0} or {@code propCount < 0}.
         */
        public static long estimatedBytesSaved(int stateCount, int propCount) {
            if (stateCount < 0) {
                throw new IllegalArgumentException("stateCount must be >= 0, got " + stateCount);
            }
            if (propCount < 0) {
                throw new IllegalArgumentException("propCount must be >= 0, got " + propCount);
            }
            if (stateCount == 0) {
                return 0L;
            }
            long props = propCount;
            long count = stateCount;

            long propIntArray = align8(ARRAY_HEADER_BYTES + satMul(INT_BYTES, props));
            long statesRefArray = align8(ARRAY_HEADER_BYTES + satMul(REF_BYTES, count));
            long perStateIndexField = satMul(INT_BYTES, count);
            long compactBytes = satAdd(
                satAdd(SCHEMA_SHELL_BYTES, satMul(2L, propIntArray)),
                satAdd(TABLE_SHELL_BYTES, satAdd(statesRefArray, perStateIndexField))
            );

            if (stateCount == 1 || propCount == 0) {
                return -compactBytes;
            }

            long cols = minDistinctColumns(stateCount, propCount);
            long rowRefArray = align8(ARRAY_HEADER_BYTES + satMul(REF_BYTES, props));
            long colRefArray = align8(ARRAY_HEADER_BYTES + satMul(REF_BYTES, cols));
            long rowMapEntries = align8(ARRAY_HEADER_BYTES + satMul(2L * REF_BYTES, props));
            long colMapEntries = align8(ARRAY_HEADER_BYTES + satMul(2L * REF_BYTES, cols));

            long perStateVanilla = ARRAY_TABLE_SHELL_BYTES;
            perStateVanilla = satAdd(perStateVanilla, satAdd(IMMUTABLE_LIST_SHELL_BYTES, rowRefArray));
            perStateVanilla = satAdd(perStateVanilla, satAdd(IMMUTABLE_LIST_SHELL_BYTES, colRefArray));
            perStateVanilla = satAdd(perStateVanilla, satAdd(IMMUTABLE_MAP_SHELL_BYTES, rowMapEntries));
            perStateVanilla = satAdd(perStateVanilla, satAdd(IMMUTABLE_MAP_SHELL_BYTES, colMapEntries));
            // Outer V[][] array + propCount inner V[] row arrays.
            perStateVanilla = satAdd(perStateVanilla, rowRefArray);
            perStateVanilla = satAdd(perStateVanilla, satMul(props, colRefArray));

            long vanillaBytes = satMul(count, perStateVanilla);
            return vanillaBytes - compactBytes;
        }
    }

    /**
     * Thread-safe, reload-scoped canonicalizer for immutable {@code int[]} buffers
     * (such as {@code BakedQuad.vertices}) and value objects (such as {@code VoxelShape}
     * and {@code ResourceLocation} strings).
     *
     * <p>Outside an active reload window ({@link #beginReload()} .. {@link #endReload()}),
     * calls return their argument untouched without allocating or updating counters.
     * Calling {@link #endReload()} clears the table reference to {@code null} so the maps
     * retain zero bytes during gameplay, while keeping atomic counters readable.
     *
     * <p>Callers must treat every array passed to {@link #internIntArray(int[])} as
     * immutable once interned.
     */
    public static final class StartupDeduplicator {
        private static final long MIN_OBJECT_BYTES = align8(OBJ_HEADER_BYTES);
        private static final long STRING_SHELL_BYTES = align8(OBJ_HEADER_BYTES + REF_BYTES + INT_BYTES + 1L);

        private final Object lifecycleLock = new Object();
        private volatile ReloadTables activeTables;
        private final AtomicLong internedCount = new AtomicLong();
        private final AtomicLong dedupHits = new AtomicLong();
        private final AtomicLong bytesSaved = new AtomicLong();
        private final AtomicLong blockStateHits = new AtomicLong();
        private final AtomicLong voxelShapeHits = new AtomicLong();
        private final AtomicLong multipartHits = new AtomicLong();
        private final AtomicLong chunkSectionHits = new AtomicLong();

        /** Creates an inactive deduplicator with zero retained maps and zeroed counters. */
        public StartupDeduplicator() {}

        /**
         * Opens a fresh reload deduplication window backed by new {@link ConcurrentHashMap}
         * instances. Any prior active map reference is replaced and left for GC.
         */
        public void beginReload() {
            synchronized (lifecycleLock) {
                activeTables = new ReloadTables();
            }
        }

        /**
         * Closes the active reload window by setting the map reference to {@code null}.
         * Counters remain intact so callers can log summary metrics after reload completes.
         * Safe to call repeatedly when already inactive.
         */
        public void endReload() {
            synchronized (lifecycleLock) {
                activeTables = null;
            }
        }

        /** Returns {@code true} when a reload window is currently open. */
        public boolean isReloadActive() {
            return activeTables != null;
        }

        /**
         * Interns {@code arr} by structural content when a reload is active.
         *
         * <p>Returns {@code arr} untouched when {@code arr} is {@code null} or no reload
         * is active.
         */
        public int[] internIntArray(int[] arr) {
            if (arr == null) {
                return null;
            }
            ReloadTables tables = activeTables;
            if (tables == null) {
                return arr;
            }
            IntArrayKey key = new IntArrayKey(arr);
            int[] existing = tables.intArrays.get(key);
            if (existing == null) {
                existing = tables.intArrays.putIfAbsent(key, arr);
                if (existing == null) {
                    internedCount.incrementAndGet();
                    return arr;
                }
            }
            dedupHits.incrementAndGet();
            if (existing != arr) {
                bytesSaved.addAndGet(estimatedIntArrayBytes(arr.length));
            }
            return existing;
        }

        /**
         * Interns {@code obj} using its {@code hashCode}/{@code equals} contract when a
         * reload is active.
         *
         * <p>Returns {@code obj} untouched when {@code obj} is {@code null} or no reload
         * is active. If an equal entry already exists with an incompatible runtime subclass,
         * {@code obj} is returned unchanged to avoid a {@link ClassCastException}.
         */
        public <T> T internObject(T obj) {
            if (obj == null) {
                return null;
            }
            ReloadTables tables = activeTables;
            if (tables == null) {
                return obj;
            }
            Object existing = tables.objects.get(obj);
            if (existing == null) {
                existing = tables.objects.putIfAbsent(obj, obj);
                if (existing == null) {
                    internedCount.incrementAndGet();
                    return obj;
                }
            }
            if (!obj.getClass().isInstance(existing)) {
                return obj;
            }
            dedupHits.incrementAndGet();
            if (existing != obj) {
                bytesSaved.addAndGet(estimatedObjectBytes(obj));
            }
            @SuppressWarnings("unchecked")
            T canonical = (T) existing;
            return canonical;
        }

        /** Returns the number of distinct canonical entries inserted across active reloads. */
        public long internedCount() {
            return internedCount.get();
        }

        /** Returns the number of active-reload lookups satisfied by an existing canonical entry. */
        public long dedupHits() {
            return dedupHits.get();
        }

        /**
         * Returns the conservative cumulative bytes saved by replacing distinct duplicate
         * references with existing canonical instances (HotSpot 64-bit compressed-OOPs
         * lower bound: exact aligned {@code int[]} size for arrays, compact Latin-1 lower
         * bound for {@link String}, and 16 B minimum shallow object size for other objects).
         */
        public long bytesSaved() {
            return bytesSaved.get();
        }

        /**
         * Interns {@code arr} by structural content when a reload is active (for example
         * bit-packed {@code PalettedContainer} or {@code SimpleBitStorage} backing arrays).
         * Returns {@code arr} untouched when {@code arr} is {@code null} or no reload is active.
         */
        public long[] internLongArray(long[] arr) {
            if (arr == null) {
                return null;
            }
            ReloadTables tables = activeTables;
            if (tables == null) {
                return arr;
            }
            LongArrayKey key = new LongArrayKey(arr);
            long[] existing = tables.longArrays.get(key);
            if (existing == null) {
                existing = tables.longArrays.putIfAbsent(key, arr);
                if (existing == null) {
                    internedCount.incrementAndGet();
                    return arr;
                }
            }
            dedupHits.incrementAndGet();
            if (existing != arr) {
                bytesSaved.addAndGet(estimatedLongArrayBytes(arr.length));
            }
            return existing;
        }

        /**
         * Interns {@code arr} by structural content when a reload is active (for example
         * 1.7.10 chunk-section LSB/nibble byte buffers or compact palette payloads).
         * Returns {@code arr} untouched when {@code arr} is {@code null} or no reload is active.
         */
        public byte[] internByteArray(byte[] arr) {
            if (arr == null) {
                return null;
            }
            ReloadTables tables = activeTables;
            if (tables == null) {
                return arr;
            }
            ByteArrayKey key = new ByteArrayKey(arr);
            byte[] existing = tables.byteArrays.get(key);
            if (existing == null) {
                existing = tables.byteArrays.putIfAbsent(key, arr);
                if (existing == null) {
                    internedCount.incrementAndGet();
                    return arr;
                }
            }
            dedupHits.incrementAndGet();
            if (existing != arr) {
                bytesSaved.addAndGet(estimatedByteArrayBytes(arr.length));
            }
            return existing;
        }

        /**
         * Interns a {@code BlockState} value (or descriptor) inside a dedicated reload-scoped
         * table so it cannot collide with other dedup categories.
         */
        public <T> T internBlockState(T state) {
            ReloadTables tables = activeTables;
            return tables == null ? state : internInMap(tables.blockStates, state, blockStateHits);
        }

        /**
         * Interns a {@code VoxelShape} (or structural shape key) inside a dedicated reload-scoped
         * table.
         */
        public <T> T internVoxelShape(T shape) {
            ReloadTables tables = activeTables;
            return tables == null ? shape : internInMap(tables.voxelShapes, shape, voxelShapeHits);
        }

        /**
         * Interns a multipart model selector/baked value inside a dedicated reload-scoped table.
         */
        public <T> T internMultipart(T multipart) {
            ReloadTables tables = activeTables;
            return tables == null ? multipart : internInMap(tables.multiparts, multipart, multipartHits);
        }

        /**
         * Interns an immutable {@code ChunkSection} value inside a dedicated reload-scoped table.
         */
        public <T> T internChunkSection(T section) {
            ReloadTables tables = activeTables;
            return tables == null ? section : internInMap(tables.chunkSections, section, chunkSectionHits);
        }

        /** Interns an immutable {@link CompactStateSchema} inside the active reload window. */
        public CompactStateSchema internSchema(CompactStateSchema schema) {
            return internObject(schema);
        }

        private <T> T internInMap(
            ConcurrentHashMap<Object, Object> map,
            T obj,
            AtomicLong categoryHits
        ) {
            if (obj == null) {
                return null;
            }
            Object existing = map.get(obj);
            if (existing == null) {
                existing = map.putIfAbsent(obj, obj);
                if (existing == null) {
                    internedCount.incrementAndGet();
                    return obj;
                }
            }
            if (!obj.getClass().isInstance(existing)) {
                return obj;
            }
            dedupHits.incrementAndGet();
            categoryHits.incrementAndGet();
            if (existing != obj) {
                bytesSaved.addAndGet(estimatedObjectBytes(obj));
            }
            @SuppressWarnings("unchecked")
            T canonical = (T) existing;
            return canonical;
        }

        /** Closes any active reload table on world unload without discarding counters. */
        public void onWorldUnload() {
            endReload();
        }

        /** Closes any active reload table on shutdown so zero tables remain retained. */
        public void onShutdown() {
            endReload();
        }

        /** Returns a thread-safe immutable snapshot of deduplicator state and counters. */
        public DedupSnapshot snapshot() {
            ReloadTables tables = activeTables;
            boolean active = tables != null;
            long retained = active ? countTables(tables) : 0L;
            return new DedupSnapshot(
                active,
                retained,
                internedCount.get(),
                dedupHits.get(),
                bytesSaved.get(),
                blockStateHits.get(),
                voxelShapeHits.get(),
                multipartHits.get(),
                chunkSectionHits.get()
            );
        }

        /** Returns the number of entries currently held in active maps, or {@code 0} outside reload. */
        public long retainedEntryCount() {
            ReloadTables tables = activeTables;
            if (tables == null) {
                return 0L;
            }
            return countTables(tables);
        }

        private static long countTables(ReloadTables tables) {
            return tables.intArrays.mappingCount()
                + tables.longArrays.mappingCount()
                + tables.byteArrays.mappingCount()
                + tables.objects.mappingCount()
                + tables.blockStates.mappingCount()
                + tables.voxelShapes.mappingCount()
                + tables.multiparts.mappingCount()
                + tables.chunkSections.mappingCount();
        }

        /** Resets all deduplication counters to {@code 0}. */
        public void resetCounters() {
            internedCount.set(0L);
            dedupHits.set(0L);
            bytesSaved.set(0L);
            blockStateHits.set(0L);
            voxelShapeHits.set(0L);
            multipartHits.set(0L);
            chunkSectionHits.set(0L);
        }

        private static long estimatedIntArrayBytes(int length) {
            return align8(ARRAY_HEADER_BYTES + INT_BYTES * (long) length);
        }

        private static long estimatedLongArrayBytes(int length) {
            return align8(ARRAY_HEADER_BYTES + LONG_BYTES * (long) length);
        }

        private static long estimatedByteArrayBytes(int length) {
            return align8(ARRAY_HEADER_BYTES + (long) length);
        }

        private static long estimatedObjectBytes(Object obj) {
            if (obj instanceof String) {
                int len = ((String) obj).length();
                return STRING_SHELL_BYTES + align8(ARRAY_HEADER_BYTES + (long) len);
            }
            if (obj instanceof int[]) {
                return estimatedIntArrayBytes(((int[]) obj).length);
            }
            if (obj instanceof long[]) {
                return estimatedLongArrayBytes(((long[]) obj).length);
            }
            if (obj instanceof byte[]) {
                return estimatedByteArrayBytes(((byte[]) obj).length);
            }
            return MIN_OBJECT_BYTES;
        }

        private static final class ReloadTables {
            final ConcurrentHashMap<IntArrayKey, int[]> intArrays =
                new ConcurrentHashMap<IntArrayKey, int[]>();
            final ConcurrentHashMap<LongArrayKey, long[]> longArrays =
                new ConcurrentHashMap<LongArrayKey, long[]>();
            final ConcurrentHashMap<ByteArrayKey, byte[]> byteArrays =
                new ConcurrentHashMap<ByteArrayKey, byte[]>();
            final ConcurrentHashMap<Object, Object> objects =
                new ConcurrentHashMap<Object, Object>();
            final ConcurrentHashMap<Object, Object> blockStates =
                new ConcurrentHashMap<Object, Object>();
            final ConcurrentHashMap<Object, Object> voxelShapes =
                new ConcurrentHashMap<Object, Object>();
            final ConcurrentHashMap<Object, Object> multiparts =
                new ConcurrentHashMap<Object, Object>();
            final ConcurrentHashMap<Object, Object> chunkSections =
                new ConcurrentHashMap<Object, Object>();
        }

        private static final class LongArrayKey {
            private final long[] values;
            private final int hash;

            LongArrayKey(long[] values) {
                this.values = values;
                this.hash = hashLongArray(values);
            }

            @Override
            public int hashCode() {
                return hash;
            }

            @Override
            public boolean equals(Object o) {
                if (this == o) {
                    return true;
                }
                if (!(o instanceof LongArrayKey)) {
                    return false;
                }
                LongArrayKey other = (LongArrayKey) o;
                return this.hash == other.hash && Arrays.equals(this.values, other.values);
            }
        }

        private static final class ByteArrayKey {
            private final byte[] values;
            private final int hash;

            ByteArrayKey(byte[] values) {
                this.values = values;
                this.hash = Arrays.hashCode(values);
            }

            @Override
            public int hashCode() {
                return hash;
            }

            @Override
            public boolean equals(Object o) {
                if (this == o) {
                    return true;
                }
                if (!(o instanceof ByteArrayKey)) {
                    return false;
                }
                ByteArrayKey other = (ByteArrayKey) o;
                return this.hash == other.hash && Arrays.equals(this.values, other.values);
            }
        }

        private static int hashLongArray(long[] values) {
            int h = 0x811C9DC5 ^ values.length;
            for (int i = 0; i < values.length; i++) {
                long v = values[i];
                int lo = (int) v;
                int hi = (int) (v >>> 32);
                h = mixMurmur(h, lo);
                h = mixMurmur(h, hi);
            }
            h ^= values.length;
            h ^= h >>> 16;
            h *= 0x85EBCA6B;
            h ^= h >>> 13;
            h *= 0xC2B2AE3D;
            h ^= h >>> 16;
            return h;
        }

        private static int mixMurmur(int h, int k) {
            k *= 0xCC9E2D51;
            k = Integer.rotateLeft(k, 15);
            k *= 0x1B873593;
            h ^= k;
            h = Integer.rotateLeft(h, 13);
            return h * 5 + 0xE6546B64;
        }

        /**
         * Structural key wrapper for {@code int[]} using MurmurHash3 32-bit mixing to avoid
         * polynomial hash collisions on nearly identical baked quad vertex buffers.
         */
        private static final class IntArrayKey {
            private final int[] values;
            private final int hash;

            IntArrayKey(int[] values) {
                this.values = values;
                this.hash = hashIntArray(values);
            }

            @Override
            public int hashCode() {
                return hash;
            }

            @Override
            public boolean equals(Object o) {
                if (this == o) {
                    return true;
                }
                if (!(o instanceof IntArrayKey)) {
                    return false;
                }
                IntArrayKey other = (IntArrayKey) o;
                return this.hash == other.hash && Arrays.equals(this.values, other.values);
            }
        }

        private static int hashIntArray(int[] values) {
            int h = 0x811C9DC5 ^ values.length;
            for (int i = 0; i < values.length; i++) {
                int k = values[i];
                k *= 0xCC9E2D51;
                k = Integer.rotateLeft(k, 15);
                k *= 0x1B873593;
                h ^= k;
                h = Integer.rotateLeft(h, 13);
                h = h * 5 + 0xE6546B64;
            }
            h ^= values.length;
            h ^= h >>> 16;
            h *= 0x85EBCA6B;
            h ^= h >>> 13;
            h *= 0xC2B2AE3D;
            h ^= h >>> 16;
            return h;
        }
    }

    /**
     * Thread-safe, double-checked volatile lazy initializer wrapper intended for deferring
     * {@code DataFixers} construction until a world actually triggers a schema upgrade.
     *
     * <p>Releases the supplier reference once initialization succeeds so captured state
     * can be garbage-collected. If the supplier throws or returns {@code null}, the failure
     * propagates and the holder remains uninitialized.
     *
     * @param <T> type of the lazily initialized non-null value.
     */
    public static final class LazyDfuHolder<T> {
        private final Object initLock = new Object();
        private volatile T value;
        private Supplier<T> supplier;
        private boolean initializing;

        /**
         * Creates an uninitialized holder backed by {@code supplier}.
         *
         * @throws NullPointerException if {@code supplier} is {@code null}.
         */
        public LazyDfuHolder(Supplier<T> supplier) {
            this.supplier = Objects.requireNonNull(supplier, "supplier");
        }

        /**
         * Returns the initialized value, invoking the supplier at most once upon the first
         * successful initialization.
         *
         * @throws NullPointerException  if the supplier returns {@code null}.
         * @throws IllegalStateException if the supplier recursively invokes {@link #get()}.
         */
        public T get() {
            T result = this.value;
            if (result != null) {
                return result;
            }
            synchronized (this.initLock) {
                result = this.value;
                if (result != null) {
                    return result;
                }
                if (this.initializing) {
                    throw new IllegalStateException("Recursive LazyDfuHolder initialization");
                }
                this.initializing = true;
                try {
                    T created = Objects.requireNonNull(
                        this.supplier.get(),
                        "LazyDfuHolder supplier returned null"
                    );
                    this.value = created;
                    this.supplier = null;
                    return created;
                } finally {
                    this.initializing = false;
                }
            }
        }

        /** Returns {@code true} if the value has already been initialized. */
        public boolean isInitialized() {
            return this.value != null;
        }

        /** Returns the initialized value, or {@code null} if not yet initialized. */
        public T getIfInitialized() {
            return this.value;
        }
    }

    /** Immutable thread-safe snapshot of {@link StartupDeduplicator} counters and status. */
    public static final class DedupSnapshot {
        private final boolean reloadActive;
        private final long retainedEntries;
        private final long internedCount;
        private final long dedupHits;
        private final long bytesSaved;
        private final long blockStateHits;
        private final long voxelShapeHits;
        private final long multipartHits;
        private final long chunkSectionHits;

        DedupSnapshot(
            boolean reloadActive,
            long retainedEntries,
            long internedCount,
            long dedupHits,
            long bytesSaved,
            long blockStateHits,
            long voxelShapeHits,
            long multipartHits,
            long chunkSectionHits
        ) {
            this.reloadActive = reloadActive;
            this.retainedEntries = retainedEntries;
            this.internedCount = internedCount;
            this.dedupHits = dedupHits;
            this.bytesSaved = bytesSaved;
            this.blockStateHits = blockStateHits;
            this.voxelShapeHits = voxelShapeHits;
            this.multipartHits = multipartHits;
            this.chunkSectionHits = chunkSectionHits;
        }

        /** Returns {@code true} when a reload window was open at snapshot time. */
        public boolean isReloadActive() { return reloadActive; }
        /** Returns total entries held across all active reload tables. */
        public long retainedEntries() { return retainedEntries; }
        /** Returns total distinct canonical entries inserted. */
        public long internedCount() { return internedCount; }
        /** Returns total deduplication hits across all categories. */
        public long dedupHits() { return dedupHits; }
        /** Returns conservative cumulative bytes saved. */
        public long bytesSaved() { return bytesSaved; }
        /** Returns deduplication hits from {@link StartupDeduplicator#internBlockState}. */
        public long blockStateHits() { return blockStateHits; }
        /** Returns deduplication hits from {@link StartupDeduplicator#internVoxelShape}. */
        public long voxelShapeHits() { return voxelShapeHits; }
        /** Returns deduplication hits from {@link StartupDeduplicator#internMultipart}. */
        public long multipartHits() { return multipartHits; }
        /** Returns deduplication hits from {@link StartupDeduplicator#internChunkSection}. */
        public long chunkSectionHits() { return chunkSectionHits; }
    }

    /**
     * Extracts six normalized inward-pointing OpenGL view-projection frustum planes
     * ({@code [left, right, bottom, top, near, far]}, 4 floats each) from column-major {@code vp16}
     * into {@code outPlanes24} without allocating. Combines and normalizes in {@code double}.
     *
     * @return {@code true} when {@code vp16} and {@code outPlanes24} are valid and written.
     */
    public static boolean frustumFromViewProj(float[] vp16, float[] outPlanes24) {
        if (vp16 == null || vp16.length < 16 || outPlanes24 == null || outPlanes24.length < 24) {
            return false;
        }
        for (int i = 0; i < 16; i++) {
            if (!Float.isFinite(vp16[i])) {
                Arrays.fill(outPlanes24, 0, 24, 0.0f);
                return false;
            }
        }
        double r3x = vp16[3];
        double r3y = vp16[7];
        double r3z = vp16[11];
        double r3w = vp16[15];
        writeNormalizedPlane(outPlanes24, 0, r3x + vp16[0], r3y + vp16[4], r3z + vp16[8], r3w + vp16[12]);
        writeNormalizedPlane(outPlanes24, 4, r3x - vp16[0], r3y - vp16[4], r3z - vp16[8], r3w - vp16[12]);
        writeNormalizedPlane(outPlanes24, 8, r3x + vp16[1], r3y + vp16[5], r3z + vp16[9], r3w + vp16[13]);
        writeNormalizedPlane(outPlanes24, 12, r3x - vp16[1], r3y - vp16[5], r3z - vp16[9], r3w - vp16[13]);
        writeNormalizedPlane(outPlanes24, 16, r3x + vp16[2], r3y + vp16[6], r3z + vp16[10], r3w + vp16[14]);
        writeNormalizedPlane(outPlanes24, 20, r3x - vp16[2], r3y - vp16[6], r3z - vp16[10], r3w - vp16[14]);
        return true;
    }

    /** Convenience overload allocating and returning a 24-float frustum plane array. */
    public static float[] frustumFromViewProj(float[] vp16) {
        float[] out = new float[24];
        frustumFromViewProj(vp16, out);
        return out;
    }

    /**
     * Builds six normalized camera-relative inward-pointing frustum planes from Minecraft's
     * {@code (yawDeg, pitchDeg)} convention into {@code outPlanes24} without allocating.
     *
     * <p>In Minecraft coordinates, {@code yaw = 0} looks toward {@code +Z} (south),
     * {@code yaw = 90} looks toward {@code -X} (west), and positive {@code pitch} looks downward.
     *
     * @return {@code true} when all parameters are valid and planes were written.
     */
    public static boolean frustumFromCameraPose(
        float yawDeg,
        float pitchDeg,
        float fovYDeg,
        float aspect,
        float near,
        float far,
        float[] outPlanes24
    ) {
        if (outPlanes24 == null || outPlanes24.length < 24) {
            return false;
        }
        if (!Double.isFinite(yawDeg) || !Double.isFinite(pitchDeg)
            || !Double.isFinite(fovYDeg) || !Double.isFinite(aspect)
            || !Double.isFinite(near) || !Double.isFinite(far)) {
            return false;
        }
        if (fovYDeg <= 0.0f || fovYDeg >= 180.0f || aspect <= 0.0f || near <= 0.0f || far <= near) {
            return false;
        }
        double yaw = yawDeg * DEG_TO_RAD;
        double pitch = Math.max(-89.999d, Math.min(89.999d, (double) pitchDeg)) * DEG_TO_RAD;
        double cosPitch = Math.cos(pitch);
        double fx = -Math.sin(yaw) * cosPitch;
        double fy = -Math.sin(pitch);
        double fz = Math.cos(yaw) * cosPitch;

        // Right = normalize(forward x worldUp(0, 1, 0)) = (-fz, 0, fx) / len.
        double rx = -fz;
        double ry = 0.0d;
        double rz = fx;
        double rLen = Math.sqrt(rx * rx + rz * rz);
        if (rLen <= 0.0d) {
            rx = 1.0d;
            rz = 0.0d;
        } else {
            rx /= rLen;
            rz /= rLen;
        }

        // Up = right x forward.
        double ux = ry * fz - rz * fy;
        double uy = rz * fx - rx * fz;
        double uz = rx * fy - ry * fx;

        double halfV = Math.tan(0.5d * fovYDeg * DEG_TO_RAD);
        double halfH = halfV * aspect;

        // Inward plane normals around the origin (camera-relative).
        writeNormalizedPlane(outPlanes24, 0, rx + fx * halfH, ry + fy * halfH, rz + fz * halfH, 0.0d);
        writeNormalizedPlane(outPlanes24, 4, -rx + fx * halfH, -ry + fy * halfH, -rz + fz * halfH, 0.0d);
        writeNormalizedPlane(outPlanes24, 8, ux + fx * halfV, uy + fy * halfV, uz + fz * halfV, 0.0d);
        writeNormalizedPlane(outPlanes24, 12, -ux + fx * halfV, -uy + fy * halfV, -uz + fz * halfV, 0.0d);
        writeNormalizedPlane(outPlanes24, 16, fx, fy, fz, -near);
        writeNormalizedPlane(outPlanes24, 20, -fx, -fy, -fz, far);
        return true;
    }

    private static void writeNormalizedPlane(
        float[] out,
        int offset,
        double a,
        double b,
        double c,
        double d
    ) {
        if (!Double.isFinite(a) || !Double.isFinite(b) || !Double.isFinite(c) || !Double.isFinite(d)) {
            out[offset] = 0.0f;
            out[offset + 1] = 0.0f;
            out[offset + 2] = 0.0f;
            out[offset + 3] = 0.0f;
            return;
        }
        double len = Math.sqrt(a * a + b * b + c * c);
        if (!(len > 0.0d) || !Double.isFinite(len)) {
            out[offset] = 0.0f;
            out[offset + 1] = 0.0f;
            out[offset + 2] = 0.0f;
            out[offset + 3] = 0.0f;
            return;
        }
        float nx = (float) (a / len);
        float ny = (float) (b / len);
        float nz = (float) (c / len);
        float nw = (float) (d / len);
        if (!Float.isFinite(nx) || !Float.isFinite(ny) || !Float.isFinite(nz) || !Float.isFinite(nw)) {
            out[offset] = 0.0f;
            out[offset + 1] = 0.0f;
            out[offset + 2] = 0.0f;
            out[offset + 3] = 0.0f;
            return;
        }
        out[offset] = nx;
        out[offset + 1] = ny;
        out[offset + 2] = nz;
        out[offset + 3] = nw;
    }

    /**
     * Conservative, zero-allocation frustum visibility test for a camera-relative AABB against
     * six inward-pointing float planes {@code planes24}. Fails open ({@code true}) for exempt
     * flags (beacons, end portals, bosses, glowing, always-visible), non-finite values,
     * inverted bounds, or degenerate zero-normal planes.
     */
    public static boolean isAabbVisible(
        float[] planes24,
        double minX,
        double minY,
        double minZ,
        double maxX,
        double maxY,
        double maxZ,
        double epsilon,
        int flags
    ) {
        if (isCullExempt(flags) || planes24 == null || planes24.length < 24) {
            return true;
        }
        if (!Double.isFinite(epsilon) || !isValidAabb(minX, minY, minZ, maxX, maxY, maxZ)) {
            return true;
        }
        // Validate every plane for finiteness before rejecting on any single plane so a
        // corrupt frustum containing NaN/Inf in a later plane always fails open.
        for (int i = 0; i < 24; i++) {
            if (!Float.isFinite(planes24[i])) {
                return true;
            }
        }
        double padXZ = (flags & CULL_FLAG_CHUNK_BORDER_LEAF) != 0 ? CHUNK_BORDER_LEAF_PAD : 0.0d;
        double padY = padXZ;
        if ((flags & CULL_FLAG_TRANSPARENT) != 0) {
            padXZ = Math.max(padXZ, FRUSTUM_EPSILON);
            padY = Math.max(padY, FRUSTUM_EPSILON);
        }
        if ((maxY - minY) > TALL_ENTITY_HEIGHT_THRESHOLD) {
            padY = Math.max(padY, TALL_ENTITY_PAD);
        }
        double x0 = minX - padXZ;
        double y0 = minY - padY;
        double z0 = minZ - padXZ;
        double x1 = maxX + padXZ;
        double y1 = maxY + padY;
        double z1 = maxZ + padXZ;

        double safeEps = sanitizeEpsilon(epsilon);
        double halfExtentSum = 0.5d * ((x1 - x0) + (y1 - y0) + (z1 - z0));
        double effectiveEps = Math.max(safeEps, FRUSTUM_EPSILON + FRUSTUM_EXTENT_EPS_SCALE * halfExtentSum);

        for (int i = 0; i < 24; i += 4) {
            if (!planeAcceptsAabb(
                planes24[i], planes24[i + 1], planes24[i + 2], planes24[i + 3],
                x0, y0, z0, x1, y1, z1, effectiveEps
            )) {
                return false;
            }
        }
        return true;
    }

    /**
     * Conservative, zero-allocation frustum visibility test for a camera-relative AABB against
     * six inward-pointing double planes {@code planes24}.
     */
    public static boolean isAabbVisible(
        double[] planes24,
        double minX,
        double minY,
        double minZ,
        double maxX,
        double maxY,
        double maxZ,
        double epsilon,
        int flags
    ) {
        if (isCullExempt(flags) || planes24 == null || planes24.length < 24) {
            return true;
        }
        if (!Double.isFinite(epsilon) || !isValidAabb(minX, minY, minZ, maxX, maxY, maxZ)) {
            return true;
        }
        for (int i = 0; i < 24; i++) {
            if (!Double.isFinite(planes24[i])) {
                return true;
            }
        }
        double padXZ = (flags & CULL_FLAG_CHUNK_BORDER_LEAF) != 0 ? CHUNK_BORDER_LEAF_PAD : 0.0d;
        double padY = padXZ;
        if ((flags & CULL_FLAG_TRANSPARENT) != 0) {
            padXZ = Math.max(padXZ, FRUSTUM_EPSILON);
            padY = Math.max(padY, FRUSTUM_EPSILON);
        }
        if ((maxY - minY) > TALL_ENTITY_HEIGHT_THRESHOLD) {
            padY = Math.max(padY, TALL_ENTITY_PAD);
        }
        double x0 = minX - padXZ;
        double y0 = minY - padY;
        double z0 = minZ - padXZ;
        double x1 = maxX + padXZ;
        double y1 = maxY + padY;
        double z1 = maxZ + padXZ;

        double safeEps = sanitizeEpsilon(epsilon);
        double effectiveEps = Math.max(safeEps, FRUSTUM_EPSILON);

        for (int i = 0; i < 24; i += 4) {
            if (!planeAcceptsAabb(
                planes24[i], planes24[i + 1], planes24[i + 2], planes24[i + 3],
                x0, y0, z0, x1, y1, z1, effectiveEps
            )) {
                return false;
            }
        }
        return true;
    }

    /**
     * Subtracts {@code (camX, camY, camZ)} in {@code double} before testing a world-space AABB
     * against camera-relative frustum planes {@code planes24}, preventing precision drift far
     * from the world origin.
     */
    public static boolean isAabbVisibleCameraRelative(
        float[] planes24,
        double minX,
        double minY,
        double minZ,
        double maxX,
        double maxY,
        double maxZ,
        double camX,
        double camY,
        double camZ,
        double epsilon,
        int flags
    ) {
        if (isCullExempt(flags)) {
            return true;
        }
        if (!Double.isFinite(camX) || !Double.isFinite(camY) || !Double.isFinite(camZ)) {
            return true;
        }
        if (!isValidAabb(minX, minY, minZ, maxX, maxY, maxZ)) {
            return true;
        }
        return isAabbVisible(
            planes24,
            minX - camX,
            minY - camY,
            minZ - camZ,
            maxX - camX,
            maxY - camY,
            maxZ - camZ,
            epsilon,
            flags
        );
    }

    /**
     * Conservative visibility test for chunk section {@code (sx, sy, sz)} relative to
     * {@code (camX, camY, camZ)}, expanding by {@code max(pad, CHUNK_BORDER_LEAF_PAD)} so
     * chunk-border leaves and rotated cameras never pop out prematurely.
     */
    public static boolean isSectionVisible(
        float[] planes24,
        int sx,
        int sy,
        int sz,
        double camX,
        double camY,
        double camZ,
        double pad
    ) {
        if (!Double.isFinite(camX) || !Double.isFinite(camY) || !Double.isFinite(camZ)) {
            return true;
        }
        double wx0 = sx * SECTION_EXTENT;
        double wy0 = sy * SECTION_EXTENT;
        double wz0 = sz * SECTION_EXTENT;
        if (!Double.isFinite(pad)) {
            return true;
        }
        double safePad = pad > 0.0d ? pad : 0.0d;
        double borderPad = Math.max(safePad, CHUNK_BORDER_LEAF_PAD);
        return isAabbVisible(
            planes24,
            wx0 - camX - borderPad,
            wy0 - camY - borderPad,
            wz0 - camZ - borderPad,
            wx0 + SECTION_EXTENT - camX + borderPad,
            wy0 + SECTION_EXTENT - camY + borderPad,
            wz0 + SECTION_EXTENT - camZ + borderPad,
            FRUSTUM_EPSILON,
            CULL_FLAG_NONE
        );
    }

    private static boolean isValidAabb(
        double minX,
        double minY,
        double minZ,
        double maxX,
        double maxY,
        double maxZ
    ) {
        return Double.isFinite(minX) && Double.isFinite(minY) && Double.isFinite(minZ)
            && Double.isFinite(maxX) && Double.isFinite(maxY) && Double.isFinite(maxZ)
            && minX <= maxX && minY <= maxY && minZ <= maxZ;
    }

    private static double sanitizeEpsilon(double epsilon) {
        if (!Double.isFinite(epsilon) || epsilon < 0.0d) {
            return FRUSTUM_EPSILON;
        }
        return epsilon;
    }

    private static boolean planeAcceptsAabb(
        double a,
        double b,
        double c,
        double d,
        double x0,
        double y0,
        double z0,
        double x1,
        double y1,
        double z1,
        double eps
    ) {
        double lenSq = a * a + b * b + c * c;
        if (!(lenSq > 0.0d) || !Double.isFinite(lenSq)) {
            // Degenerate zero-normal or overflowed-normal plane: always fail open.
            return true;
        }
        double px = a >= 0.0d ? x1 : x0;
        double py = b >= 0.0d ? y1 : y0;
        double pz = c >= 0.0d ? z1 : z0;
        double dist = a * px + b * py + c * pz + d;
        double len = Math.abs(lenSq - 1.0d) <= 1.0e-5d ? 1.0d : Math.sqrt(lenSq);
        return !(dist + eps * len < 0.0d);
    }

    /** Immutable snapshot of a single cached section's entity/block-entity draw batch. */
    public static final class SectionDrawSnapshot {
        private final int dim;
        private final int sx;
        private final int sy;
        private final int sz;
        private final long revision;
        private final long tick;
        private final Object drawBatch;

        SectionDrawSnapshot(int dim, int sx, int sy, int sz, long revision, long tick, Object drawBatch) {
            this.dim = dim;
            this.sx = sx;
            this.sy = sy;
            this.sz = sz;
            this.revision = revision;
            this.tick = tick;
            this.drawBatch = drawBatch;
        }

        /** Returns the dimension identifier of this section. */
        public int dim() { return dim; }
        /** Returns the section X coordinate. */
        public int sx() { return sx; }
        /** Returns the section Y coordinate. */
        public int sy() { return sy; }
        /** Returns the section Z coordinate. */
        public int sz() { return sz; }
        /** Returns the section revision stamped when this batch was built. */
        public long revision() { return revision; }
        /** Returns the game tick recorded when this batch was stored. */
        public long tick() { return tick; }
        /** Returns the immutable cached draw batch payload (never {@code null}). */
        public Object drawBatch() { return drawBatch; }
    }

    /** Immutable thread-safe summary counters for {@link DrawStateCache}. */
    public static final class DrawCacheSnapshot {
        private final int dimensionCount;
        private final int sectionCount;
        private final long hits;
        private final long misses;
        private final long invalidations;
        private final long staleRejections;
        private final long unloads;
        private final long globalRevision;

        DrawCacheSnapshot(
            int dimensionCount,
            int sectionCount,
            long hits,
            long misses,
            long invalidations,
            long staleRejections,
            long unloads,
            long globalRevision
        ) {
            this.dimensionCount = dimensionCount;
            this.sectionCount = sectionCount;
            this.hits = hits;
            this.misses = misses;
            this.invalidations = invalidations;
            this.staleRejections = staleRejections;
            this.unloads = unloads;
            this.globalRevision = globalRevision;
        }

        /** Returns the number of dimensions currently holding cached sections. */
        public int dimensionCount() { return dimensionCount; }
        /** Returns the total number of cached sections across all dimensions. */
        public int sectionCount() { return sectionCount; }
        /** Returns cumulative lock-free cache hits. */
        public long hits() { return hits; }
        /** Returns cumulative cache misses (absent or invalidated). */
        public long misses() { return misses; }
        /** Returns cumulative section dirty invalidations. */
        public long invalidations() { return invalidations; }
        /** Returns cumulative stale async builds rejected by {@code putSectionIfCurrent}. */
        public long staleRejections() { return staleRejections; }
        /** Returns cumulative sections removed by chunk or world unloads. */
        public long unloads() { return unloads; }
        /** Returns the current global invalidation revision counter. */
        public long globalRevision() { return globalRevision; }
    }

    /**
     * Thread-safe, zero-leak cache of immutable per-section entity and block-entity draw state
     * batches with lock-free snapshot reads and tombstone-free dirty/unload invalidation.
     *
     * <p>Per-section invalidation revisions live in a fixed-size striped {@link AtomicLongArray}
     * combined with a global unload revision, so {@link #onSectionDirty} and
     * {@link #onChunkUnload} never retain per-section tombstones in heap maps.
     */
    public static final class DrawStateCache {
        private static final int REVISION_STRIPES = 4096;
        private static final int STRIPE_MASK = REVISION_STRIPES - 1;

        private final ConcurrentHashMap<Integer, DimensionBucket> dims =
            new ConcurrentHashMap<Integer, DimensionBucket>();
        private static final int DIM_STRIPES = 256;
        private static final int DIM_STRIPE_MASK = DIM_STRIPES - 1;

        private final AtomicLongArray stripeRevisions = new AtomicLongArray(REVISION_STRIPES);
        private final AtomicLongArray chunkRevisions = new AtomicLongArray(REVISION_STRIPES);
        private final AtomicLongArray dimRevisions = new AtomicLongArray(DIM_STRIPES);
        private final AtomicLong globalRevision = new AtomicLong(1L);
        private final AtomicLong hits = new AtomicLong();
        private final AtomicLong misses = new AtomicLong();
        private final AtomicLong invalidations = new AtomicLong();
        private final AtomicLong staleRejections = new AtomicLong();
        private final AtomicLong unloads = new AtomicLong();

        /** Creates an empty {@link DrawStateCache}. */
        public DrawStateCache() {}

        /**
         * Returns the monotonic combined revision for {@code (dim, sx, sy, sz)}.
         * Callers building a section batch off-thread capture this token before reading world
         * state and pass it to {@link #putSectionIfCurrent}.
         */
        public long sectionRevision(int dim, int sx, int sy, int sz) {
            return globalRevision.get()
                + dimRevisions.get(dimStripeIndex(dim))
                + chunkRevisions.get(chunkStripeIndex(dim, sx, sz))
                + stripeRevisions.get(stripeIndex(dim, sx, sy, sz));
        }

        /**
         * Stores {@code drawBatch} for {@code (dim, sx, sy, sz)} only when the section's
         * revision still equals {@code expectedRevision}. Returns {@code false} and increments
         * {@link DrawCacheSnapshot#staleRejections()} if the section was dirtied or unloaded
         * concurrently.
         *
         * @throws NullPointerException if {@code drawBatch} is {@code null}.
         */
        public boolean putSectionIfCurrent(
            int dim,
            int sx,
            int sy,
            int sz,
            long expectedRevision,
            Object drawBatch,
            long tick
        ) {
            Objects.requireNonNull(drawBatch, "drawBatch");
            Integer dimKey = Integer.valueOf(dim);
            long secKey = packSectionKey(sx, sy, sz);
            long chunkKey = packChunkKey(sx, sz);
            for (;;) {
                if (sectionRevision(dim, sx, sy, sz) != expectedRevision) {
                    staleRejections.incrementAndGet();
                    return false;
                }
                DimensionBucket bucket = dims.get(dimKey);
                if (bucket == null) {
                    DimensionBucket created = new DimensionBucket();
                    DimensionBucket raced = dims.putIfAbsent(dimKey, created);
                    bucket = raced != null ? raced : created;
                }
                synchronized (bucket.lifecycleLock) {
                    if (bucket.unloaded || dims.get(dimKey) != bucket) {
                        continue;
                    }
                    if (sectionRevision(dim, sx, sy, sz) != expectedRevision) {
                        staleRejections.incrementAndGet();
                        return false;
                    }
                    SectionDrawSnapshot snap = new SectionDrawSnapshot(
                        dim, sx, sy, sz, expectedRevision, tick, drawBatch
                    );
                    Long secBox = Long.valueOf(secKey);
                    Long chunkBox = Long.valueOf(chunkKey);
                    bucket.sections.put(secBox, snap);
                    Set<Long> col = bucket.chunkIndex.get(chunkBox);
                    if (col == null) {
                        col = ConcurrentHashMap.<Long>newKeySet();
                        bucket.chunkIndex.put(chunkBox, col);
                    }
                    col.add(secBox);
                    return true;
                }
            }
        }

        /** Stores {@code drawBatch} unconditionally at the current section revision. */
        public void putSection(int dim, int sx, int sy, int sz, Object drawBatch, long tick) {
            Objects.requireNonNull(drawBatch, "drawBatch");
            Integer dimKey = Integer.valueOf(dim);
            long secKey = packSectionKey(sx, sy, sz);
            long chunkKey = packChunkKey(sx, sz);
            for (;;) {
                DimensionBucket bucket = dims.get(dimKey);
                if (bucket == null) {
                    DimensionBucket created = new DimensionBucket();
                    DimensionBucket raced = dims.putIfAbsent(dimKey, created);
                    bucket = raced != null ? raced : created;
                }
                synchronized (bucket.lifecycleLock) {
                    if (bucket.unloaded || dims.get(dimKey) != bucket) {
                        continue;
                    }
                    long rev = sectionRevision(dim, sx, sy, sz);
                    SectionDrawSnapshot snap = new SectionDrawSnapshot(
                        dim, sx, sy, sz, rev, tick, drawBatch
                    );
                    Long secBox = Long.valueOf(secKey);
                    Long chunkBox = Long.valueOf(chunkKey);
                    bucket.sections.put(secBox, snap);
                    Set<Long> col = bucket.chunkIndex.get(chunkBox);
                    if (col == null) {
                        col = ConcurrentHashMap.<Long>newKeySet();
                        bucket.chunkIndex.put(chunkBox, col);
                    }
                    col.add(secBox);
                    return;
                }
            }
        }

        /**
         * Performs a lock-free snapshot lookup for {@code (dim, sx, sy, sz)}, returning
         * {@code null} when absent or stale.
         */
        public SectionDrawSnapshot getSectionSnapshot(int dim, int sx, int sy, int sz) {
            DimensionBucket bucket = dims.get(Integer.valueOf(dim));
            if (bucket == null || bucket.unloaded) {
                misses.incrementAndGet();
                return null;
            }
            SectionDrawSnapshot snap = bucket.sections.get(Long.valueOf(packSectionKey(sx, sy, sz)));
            if (snap == null
                || snap.sx != sx
                || snap.sy != sy
                || snap.sz != sz
                || snap.revision != sectionRevision(dim, sx, sy, sz)) {
                misses.incrementAndGet();
                return null;
            }
            hits.incrementAndGet();
            return snap;
        }

        /** Lock-free lookup returning the cached draw batch payload, or {@code null} on miss. */
        public Object getSection(int dim, int sx, int sy, int sz) {
            SectionDrawSnapshot snap = getSectionSnapshot(dim, sx, sy, sz);
            return snap != null ? snap.drawBatch : null;
        }

        /**
         * Invalidates {@code (dim, sx, sy, sz)}, bumping its striped revision and removing any
         * cached entry without retaining a tombstone. Returns {@code 1} if an entry was removed,
         * or {@code 0} otherwise.
         */
        public int onSectionDirty(int dim, int sx, int sy, int sz) {
            stripeRevisions.incrementAndGet(stripeIndex(dim, sx, sy, sz));
            invalidations.incrementAndGet();
            Integer dimKey = Integer.valueOf(dim);
            DimensionBucket bucket = dims.get(dimKey);
            if (bucket == null) {
                return 0;
            }
            Long secBox = Long.valueOf(packSectionKey(sx, sy, sz));
            Long chunkBox = Long.valueOf(packChunkKey(sx, sz));
            synchronized (bucket.lifecycleLock) {
                if (bucket.unloaded) {
                    return 0;
                }
                SectionDrawSnapshot removed = bucket.sections.remove(secBox);
                Set<Long> col = bucket.chunkIndex.get(chunkBox);
                if (col != null) {
                    col.remove(secBox);
                    if (col.isEmpty()) {
                        bucket.chunkIndex.remove(chunkBox);
                    }
                }
                if (bucket.sections.isEmpty() && bucket.chunkIndex.isEmpty()) {
                    bucket.unloaded = true;
                    dims.remove(dimKey, bucket);
                }
                return removed != null ? 1 : 0;
            }
        }

        /**
         * Evicts every cached section in chunk column {@code (dim, cx, cz)} and removes its
         * empty index entry. Returns the number of cached sections evicted.
         */
        public int onChunkUnload(int dim, int cx, int cz) {
            chunkRevisions.incrementAndGet(chunkStripeIndex(dim, cx, cz));
            Integer dimKey = Integer.valueOf(dim);
            DimensionBucket bucket = dims.get(dimKey);
            if (bucket == null) {
                return 0;
            }
            Long chunkBox = Long.valueOf(packChunkKey(cx, cz));
            int removedCount = 0;
            synchronized (bucket.lifecycleLock) {
                if (bucket.unloaded) {
                    return 0;
                }
                Set<Long> col = bucket.chunkIndex.remove(chunkBox);
                if (col != null) {
                    for (Long secBox : col) {
                        SectionDrawSnapshot removed = bucket.sections.remove(secBox);
                        if (removed != null) {
                            stripeRevisions.incrementAndGet(
                                stripeIndex(dim, removed.sx, removed.sy, removed.sz)
                            );
                            removedCount++;
                        }
                    }
                }
                if (bucket.sections.isEmpty() && bucket.chunkIndex.isEmpty()) {
                    bucket.unloaded = true;
                    dims.remove(dimKey, bucket);
                }
            }
            if (removedCount > 0) {
                unloads.addAndGet(removedCount);
            }
            return removedCount;
        }

        /**
         * Evicts all cached sections for dimension {@code dim} and bumps the global revision.
         * Returns the number of cached sections evicted.
         */
        public int onWorldUnload(int dim) {
            dimRevisions.incrementAndGet(dimStripeIndex(dim));
            DimensionBucket bucket = dims.remove(Integer.valueOf(dim));
            if (bucket == null) {
                return 0;
            }
            int removedCount;
            synchronized (bucket.lifecycleLock) {
                if (bucket.unloaded) {
                    return 0;
                }
                bucket.unloaded = true;
                removedCount = bucket.sections.size();
                bucket.sections.clear();
                bucket.chunkIndex.clear();
            }
            if (removedCount > 0) {
                unloads.addAndGet(removedCount);
            }
            return removedCount;
        }

        /** Evicts all cached sections across all dimensions and bumps the global revision. */
        public int clear() {
            globalRevision.incrementAndGet();
            int total = 0;
            for (Integer dimKey : dims.keySet()) {
                total += onWorldUnload(dimKey.intValue());
            }
            return total;
        }

        /** Returns the number of dimensions currently holding at least one cached section. */
        public int dimensionCount() {
            return dims.size();
        }

        /** Returns the approximate total number of cached sections across all dimensions. */
        public int sectionCount() {
            int total = 0;
            for (DimensionBucket bucket : dims.values()) {
                if (!bucket.unloaded) {
                    total += bucket.sections.size();
                }
            }
            return total;
        }

        /** Returns an immutable thread-safe counter snapshot. */
        public DrawCacheSnapshot snapshot() {
            return new DrawCacheSnapshot(
                dimensionCount(),
                sectionCount(),
                hits.get(),
                misses.get(),
                invalidations.get(),
                staleRejections.get(),
                unloads.get(),
                globalRevision.get()
            );
        }

        /** Resets telemetry counters to {@code 0} without removing cached entries. */
        public void resetCounters() {
            hits.set(0L);
            misses.set(0L);
            invalidations.set(0L);
            staleRejections.set(0L);
            unloads.set(0L);
        }

        private static int dimStripeIndex(int dim) {
            int h = dim * 0x9E3779B9;
            h ^= h >>> 16;
            return h & DIM_STRIPE_MASK;
        }

        private static int chunkStripeIndex(int dim, int cx, int cz) {
            int h = dim * 0x9E3779B9;
            h ^= cx * 0x85EBCA6B;
            h = Integer.rotateLeft(h, 13) * 5;
            h ^= cz * 0x27D4EB2F;
            h ^= h >>> 16;
            return h & STRIPE_MASK;
        }

        private static int stripeIndex(int dim, int sx, int sy, int sz) {
            int h = dim * 0x9E3779B9;
            h ^= sx * 0x85EBCA6B;
            h = Integer.rotateLeft(h, 13) * 5;
            h ^= sy * 0xC2B2AE3D;
            h = Integer.rotateLeft(h, 15) * 5;
            h ^= sz * 0x27D4EB2F;
            h ^= h >>> 16;
            return h & STRIPE_MASK;
        }

        private static final class DimensionBucket {
            final Object lifecycleLock = new Object();
            volatile boolean unloaded;
            final ConcurrentHashMap<Long, SectionDrawSnapshot> sections =
                new ConcurrentHashMap<Long, SectionDrawSnapshot>();
            final ConcurrentHashMap<Long, Set<Long>> chunkIndex =
                new ConcurrentHashMap<Long, Set<Long>>();
        }
    }

    static long align8(long bytes) {
        if (bytes >= Long.MAX_VALUE - 7L) {
            return Long.MAX_VALUE;
        }
        return (bytes + 7L) & ~7L;
    }

    private static long satAdd(long a, long b) {
        long r = a + b;
        if (((a ^ r) & (b ^ r)) < 0L) {
            return Long.MAX_VALUE;
        }
        return r;
    }

    private static long satMul(long a, long b) {
        if (a == 0L || b == 0L) {
            return 0L;
        }
        if (a > Long.MAX_VALUE / b) {
            return Long.MAX_VALUE;
        }
        return a * b;
    }

    private static long minDistinctColumns(int stateCount, int propCount) {
        if (propCount == 1) {
            return stateCount;
        }
        long est = Math.max(2L, (long) Math.ceil(Math.pow(stateCount, 1.0d / propCount)));
        while (est > 2L && powAtLeast(est - 1L, propCount, stateCount)) {
            est--;
        }
        while (!powAtLeast(est, propCount, stateCount)) {
            est++;
        }
        return est;
    }

    private static boolean powAtLeast(long base, int exp, int target) {
        long acc = 1L;
        long factor = base;
        int e = exp;
        while (e > 0) {
            if ((e & 1) != 0) {
                if (acc >= (target + factor - 1L) / factor) {
                    return true;
                }
                acc *= factor;
            }
            e >>>= 1;
            if (e > 0) {
                if (factor >= target) {
                    return true;
                }
                factor *= factor;
            }
        }
        return acc >= target;
    }
}
