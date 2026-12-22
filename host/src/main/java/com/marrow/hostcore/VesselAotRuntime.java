package com.marrow.hostcore;

import java.util.Arrays;
import java.util.Objects;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicLong;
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
    private static final long OBJ_HEADER_BYTES = 12L;
    private static final long ARRAY_HEADER_BYTES = 16L;
    private static final long REF_BYTES = 4L;
    private static final long INT_BYTES = 4L;

    private VesselAotRuntime() {}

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
            checkStateIndex(stateIndex);
            int[] out = new int[cards.length];
            for (int i = 0; i < cards.length; i++) {
                out[i] = (stateIndex / strides[i]) % cards[i];
            }
            return out;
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

        /** Returns the number of entries currently held in active maps, or {@code 0} outside reload. */
        public long retainedEntryCount() {
            ReloadTables tables = activeTables;
            if (tables == null) {
                return 0L;
            }
            return tables.intArrays.mappingCount() + tables.objects.mappingCount();
        }

        /** Resets {@code internedCount}, {@code dedupHits}, and {@code bytesSaved} to {@code 0}. */
        public void resetCounters() {
            internedCount.set(0L);
            dedupHits.set(0L);
            bytesSaved.set(0L);
        }

        private static long estimatedIntArrayBytes(int length) {
            return align8(ARRAY_HEADER_BYTES + INT_BYTES * (long) length);
        }

        private static long estimatedObjectBytes(Object obj) {
            if (obj instanceof String) {
                int len = ((String) obj).length();
                return STRING_SHELL_BYTES + align8(ARRAY_HEADER_BYTES + (long) len);
            }
            if (obj instanceof int[]) {
                return estimatedIntArrayBytes(((int[]) obj).length);
            }
            return MIN_OBJECT_BYTES;
        }

        private static final class ReloadTables {
            final ConcurrentHashMap<IntArrayKey, int[]> intArrays =
                new ConcurrentHashMap<IntArrayKey, int[]>();
            final ConcurrentHashMap<Object, Object> objects =
                new ConcurrentHashMap<Object, Object>();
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
