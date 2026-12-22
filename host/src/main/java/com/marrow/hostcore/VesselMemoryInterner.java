package com.marrow.hostcore;

import java.lang.invoke.MethodHandle;
import java.lang.ref.Reference;
import java.lang.ref.ReferenceQueue;
import java.lang.ref.WeakReference;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.BitSet;
import java.util.List;
import java.util.Objects;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReferenceArray;
import java.util.concurrent.atomic.LongAdder;

/**
 * Pure Java 8, standalone, striped weak-reference canonical interner for
 * long-lived Minecraft model, voxel shape, blockstate neighbor row, identifier,
 * and multipart selector data.
 *
 * <p>Designed to avoid pinning unloaded modpacks or stale resource-reload
 * buffers on the JVM heap: every pool holds only {@link WeakReference} entries
 * paired with per-stripe {@link ReferenceQueue} queues that are drained
 * opportunistically on writes and explicitly on {@link #expunge()} or stats
 * queries (no background reaper thread is spawned).
 *
 * <p>Cache-hit lookups execute completely lock-free with zero heap allocation
 * and no wrapper key objects. Cache misses acquire only the single owning
 * stripe lock, drain stale references, re-check the bucket, and resize
 * lock-free-reader-safely by publishing a fresh {@link AtomicReferenceArray}
 * without mutating the prior table's linked-list pointers.
 *
 * <p>Callers must treat interned arrays and {@link BitSet} instances as
 * immutable unless they pass {@code defensiveCopy = true}, which stores and
 * returns a private clone on insert.
 */
public final class VesselMemoryInterner {
    /** Default number of independent concurrency stripes per pool (64). */
    public static final int DEFAULT_STRIPE_COUNT = 64;
    /** Minimum allowed stripe count (1). */
    public static final int MIN_STRIPE_COUNT = 1;
    /** Maximum allowed stripe count (1,024). */
    public static final int MAX_STRIPE_COUNT = 1024;
    /** Default hard cap on live entries in the bounded identifier string pool (262,144). */
    public static final int DEFAULT_MAX_IDENTIFIER_STRINGS = 262_144;

    private static final int INITIAL_STRIPE_CAPACITY = 16;
    private static final int MAX_STRIPE_TABLE_CAPACITY = 1 << 24;
    private static final long GLOBAL_DRAIN_COOLDOWN_NS = 10_000_000L;

    // HotSpot 64-bit compressed-OOPs conservative shallow-size constants.
    private static final long OBJ_HEADER_BYTES = 12L;
    private static final long ARRAY_HEADER_BYTES = 16L;
    private static final long REF_BYTES = 4L;
    private static final long INT_BYTES = 4L;
    private static final long LONG_BYTES = 8L;
    private static final long DOUBLE_BYTES = 8L;
    private static final long STRING_SHELL_BYTES = align8(OBJ_HEADER_BYTES + REF_BYTES + INT_BYTES + 1L);
    private static final long BITSET_SHELL_BYTES = align8(OBJ_HEADER_BYTES + REF_BYTES + INT_BYTES + 1L);

    // 64-bit mixing constants (XXH64 primes and SplitMix64 finalizer multipliers).
    private static final long P1 = 0x9E3779B185EBCA87L;
    private static final long P2 = 0xC2B2AE3D27D4EB4FL;
    private static final long P3 = 0x165667B19E3779F9L;
    private static final long P4 = 0x85EBCA77C2B2AE63L;
    private static final long P5 = 0x27D4EB2F165667C5L;
    private static final long SM1 = 0xBF58476D1CE4E5B9L;
    private static final long SM2 = 0x94D049BB133111EBL;

    private static final long SEED_QUAD = 0x243F6A8885A308D3L;
    private static final long SEED_DOUBLE = 0x13198A2E03707344L;
    private static final long SEED_LONG = 0xA4093822299F31D0L;
    private static final long SEED_ROW_EQ = 0x082EFA98EC4E6C89L;
    private static final long SEED_ROW_ID = 0x452821E638D01377L;
    private static final long SEED_STRING = 0xBE5466CF34E90C6CL;
    private static final long SEED_BITSET = 0x517CC1B727220A95L;

    private static final InternOps<int[]> INT_ARRAY_OPS = new InternOps<int[]>() {
        @Override
        public long hash64(int[] value) {
            return hashIntArray(value);
        }

        @Override
        public boolean equals(int[] a, int[] b) {
            return Arrays.equals(a, b);
        }

        @Override
        public int[] copy(int[] value) {
            return value.clone();
        }

        @Override
        public long estimateBytes(int[] value) {
            return align8(ARRAY_HEADER_BYTES + INT_BYTES * (long) value.length);
        }
    };

    private static final InternOps<double[]> DOUBLE_ARRAY_OPS = new InternOps<double[]>() {
        @Override
        public long hash64(double[] value) {
            return hashDoubleArray(value);
        }

        @Override
        public boolean equals(double[] a, double[] b) {
            return Arrays.equals(a, b);
        }

        @Override
        public double[] copy(double[] value) {
            return value.clone();
        }

        @Override
        public long estimateBytes(double[] value) {
            return align8(ARRAY_HEADER_BYTES + DOUBLE_BYTES * (long) value.length);
        }
    };

    private static final InternOps<long[]> LONG_ARRAY_OPS = new InternOps<long[]>() {
        @Override
        public long hash64(long[] value) {
            return hashLongArray(value);
        }

        @Override
        public boolean equals(long[] a, long[] b) {
            return Arrays.equals(a, b);
        }

        @Override
        public long[] copy(long[] value) {
            return value.clone();
        }

        @Override
        public long estimateBytes(long[] value) {
            return align8(ARRAY_HEADER_BYTES + LONG_BYTES * (long) value.length);
        }
    };

    private static final InternOps<Object[]> ROW_EQUALS_OPS = new InternOps<Object[]>() {
        @Override
        public long hash64(Object[] value) {
            return hashObjectArrayEquals(value);
        }

        @Override
        public boolean equals(Object[] a, Object[] b) {
            if (a.getClass() != b.getClass() || a.length != b.length) {
                return false;
            }
            for (int i = 0; i < a.length; i++) {
                if (!Objects.equals(a[i], b[i])) {
                    return false;
                }
            }
            return true;
        }

        @Override
        public Object[] copy(Object[] value) {
            return value.clone();
        }

        @Override
        public long estimateBytes(Object[] value) {
            return align8(ARRAY_HEADER_BYTES + REF_BYTES * (long) value.length);
        }
    };

    private static final InternOps<Object[]> ROW_IDENTITY_OPS = new InternOps<Object[]>() {
        @Override
        public long hash64(Object[] value) {
            return hashObjectArrayIdentity(value);
        }

        @Override
        public boolean equals(Object[] a, Object[] b) {
            if (a.getClass() != b.getClass() || a.length != b.length) {
                return false;
            }
            for (int i = 0; i < a.length; i++) {
                if (a[i] != b[i]) {
                    return false;
                }
            }
            return true;
        }

        @Override
        public Object[] copy(Object[] value) {
            return value.clone();
        }

        @Override
        public long estimateBytes(Object[] value) {
            return align8(ARRAY_HEADER_BYTES + REF_BYTES * (long) value.length);
        }
    };

    private static final InternOps<String> STRING_OPS = new InternOps<String>() {
        @Override
        public long hash64(String value) {
            return hashString(value);
        }

        @Override
        public boolean equals(String a, String b) {
            return a.equals(b);
        }

        @Override
        public String copy(String value) {
            return value;
        }

        @Override
        public long estimateBytes(String value) {
            return STRING_SHELL_BYTES + align8(ARRAY_HEADER_BYTES + (long) value.length());
        }
    };

    private static final InternOps<BitSet> BITSET_OPS = new InternOps<BitSet>() {
        @Override
        public long hash64(BitSet value) {
            return hashBitSet(value);
        }

        @Override
        public boolean equals(BitSet a, BitSet b) {
            return a.equals(b);
        }

        @Override
        public BitSet copy(BitSet value) {
            return (BitSet) value.clone();
        }

        @Override
        public long estimateBytes(BitSet value) {
            long words = ((long) value.length() + 63L) >>> 6;
            if (words == 0L) {
                words = 1L;
            }
            return BITSET_SHELL_BYTES + align8(ARRAY_HEADER_BYTES + LONG_BYTES * words);
        }
    };

    /** Identifies an individual intern pool inside {@link VesselMemoryInterner}. */
    public enum PoolKind {
        /** {@code BakedQuad} vertex {@code int[]} buffers. */
        QUAD_VERTICES,
        /** {@code VoxelShape} coordinate {@code double[]} arrays. */
        SHAPE_COORDS,
        /** {@code BitSetDiscreteVoxelShape} packed {@code long[]} bitsets. */
        SHAPE_BITSETS,
        /** {@code BlockState} neighbor-table rows compared by {@link Objects#equals}. */
        STATE_ROWS,
        /** {@code BlockState} neighbor-table rows compared by reference identity ({@code ==}). */
        STATE_ROWS_IDENTITY,
        /** Bounded {@code ResourceLocation} / {@code Identifier} namespace and path strings. */
        IDENTIFIER_STRINGS,
        /** {@code MultipartBakedModel} selector {@link BitSet} masks. */
        MULTIPART_MASKS,
        /** {@code MultipartBakedModel} packed {@code long[]} selector bitmask keys. */
        MULTIPART_KEYS
    }

    /** Immutable snapshot of interner counters and live occupancy. */
    public static final class StatsSnapshot {
        private final long totalRequests;
        private final long hits;
        private final long misses;
        private final long liveEntries;
        private final long estimatedBytesSaved;
        private final long rejectedCount;

        /** Creates an immutable stats snapshot. */
        public StatsSnapshot(
            long hits,
            long misses,
            long liveEntries,
            long estimatedBytesSaved,
            long rejectedCount
        ) {
            this.hits = hits;
            this.misses = misses;
            this.totalRequests = hits + misses;
            this.liveEntries = liveEntries;
            this.estimatedBytesSaved = estimatedBytesSaved;
            this.rejectedCount = rejectedCount;
        }

        /** Total intern requests ({@code hits() + misses()}). */
        public long totalRequests() {
            return totalRequests;
        }

        /** Number of lookups satisfied by an existing canonical entry. */
        public long hits() {
            return hits;
        }

        /** Number of lookups that missed and inserted (or were rejected at capacity). */
        public long misses() {
            return misses;
        }

        /** Current number of live weak entries retained after draining reference queues. */
        public long liveEntries() {
            return liveEntries;
        }

        /** Conservative HotSpot compressed-OOPs estimate of heap bytes saved on distinct hits. */
        public long estimatedBytesSaved() {
            return estimatedBytesSaved;
        }

        /** Number of misses not inserted because a bounded pool reached its hard cap. */
        public long rejectedCount() {
            return rejectedCount;
        }

        /** Ratio of hits to total requests in {@code [0.0, 1.0]}, or {@code 0.0} when empty. */
        public double hitRate() {
            if (totalRequests <= 0L) {
                return 0.0;
            }
            return (double) hits / (double) totalRequests;
        }

        @Override
        public boolean equals(Object o) {
            if (this == o) {
                return true;
            }
            if (!(o instanceof StatsSnapshot)) {
                return false;
            }
            StatsSnapshot other = (StatsSnapshot) o;
            return totalRequests == other.totalRequests
                && hits == other.hits
                && misses == other.misses
                && liveEntries == other.liveEntries
                && estimatedBytesSaved == other.estimatedBytesSaved
                && rejectedCount == other.rejectedCount;
        }

        @Override
        public int hashCode() {
            return Objects.hash(
                Long.valueOf(totalRequests),
                Long.valueOf(hits),
                Long.valueOf(misses),
                Long.valueOf(liveEntries),
                Long.valueOf(estimatedBytesSaved),
                Long.valueOf(rejectedCount)
            );
        }

        @Override
        public String toString() {
            return "StatsSnapshot{totalRequests=" + totalRequests
                + ", hits=" + hits
                + ", misses=" + misses
                + ", liveEntries=" + liveEntries
                + ", estimatedBytesSaved=" + estimatedBytesSaved
                + ", rejectedCount=" + rejectedCount
                + ", hitRate=" + String.format(java.util.Locale.ROOT, "%.4f", Double.valueOf(hitRate()))
                + "}";
        }
    }

    private final int stripeCount;
    private final int maxIdentifierStrings;
    private final WeakInternPool<int[]> quadPool;
    private final WeakInternPool<double[]> shapeCoordPool;
    private final WeakInternPool<long[]> shapeBitSetPool;
    private final WeakInternPool<Object[]> stateRowEqualsPool;
    private final WeakInternPool<Object[]> stateRowIdentityPool;
    private final WeakInternPool<String> identifierPool;
    private final WeakInternPool<BitSet> multipartMaskPool;
    private final WeakInternPool<long[]> multipartKeyPool;
    private final WeakInternPool<?>[] allPools;
    private volatile boolean shutdown;

    /**
     * Creates an interner with {@link #DEFAULT_STRIPE_COUNT} stripes per pool
     * and {@link #DEFAULT_MAX_IDENTIFIER_STRINGS} maximum live identifier strings.
     */
    public VesselMemoryInterner() {
        this(DEFAULT_STRIPE_COUNT, DEFAULT_MAX_IDENTIFIER_STRINGS);
    }

    /**
     * Creates an interner with the requested stripe count (rounded up to a power
     * of two within {@code [1, 1024]}) and hard cap on identifier strings.
     *
     * @param stripeCount          desired concurrency stripes per pool (must be {@code >= 1}).
     * @param maxIdentifierStrings hard cap on live identifier strings (must be {@code >= 1}).
     * @throws IllegalArgumentException if either argument is {@code <= 0}.
     */
    public VesselMemoryInterner(int stripeCount, int maxIdentifierStrings) {
        if (stripeCount < MIN_STRIPE_COUNT) {
            throw new IllegalArgumentException("stripeCount must be >= 1, got " + stripeCount);
        }
        if (maxIdentifierStrings < 1) {
            throw new IllegalArgumentException(
                "maxIdentifierStrings must be >= 1, got " + maxIdentifierStrings
            );
        }
        int clamped = Math.min(stripeCount, MAX_STRIPE_COUNT);
        this.stripeCount = nextPowerOfTwo(clamped);
        this.maxIdentifierStrings = maxIdentifierStrings;

        this.quadPool = new WeakInternPool<int[]>(this.stripeCount, 0L, INT_ARRAY_OPS);
        this.shapeCoordPool = new WeakInternPool<double[]>(this.stripeCount, 0L, DOUBLE_ARRAY_OPS);
        this.shapeBitSetPool = new WeakInternPool<long[]>(this.stripeCount, 0L, LONG_ARRAY_OPS);
        this.stateRowEqualsPool = new WeakInternPool<Object[]>(this.stripeCount, 0L, ROW_EQUALS_OPS);
        this.stateRowIdentityPool = new WeakInternPool<Object[]>(this.stripeCount, 0L, ROW_IDENTITY_OPS);
        this.identifierPool = new WeakInternPool<String>(
            this.stripeCount, (long) this.maxIdentifierStrings, STRING_OPS
        );
        this.multipartMaskPool = new WeakInternPool<BitSet>(this.stripeCount, 0L, BITSET_OPS);
        this.multipartKeyPool = new WeakInternPool<long[]>(this.stripeCount, 0L, LONG_ARRAY_OPS);

        this.allPools = new WeakInternPool<?>[] {
            this.quadPool,
            this.shapeCoordPool,
            this.shapeBitSetPool,
            this.stateRowEqualsPool,
            this.stateRowIdentityPool,
            this.identifierPool,
            this.multipartMaskPool,
            this.multipartKeyPool
        };
    }

    /** Returns the power-of-two stripe count configured for each pool. */
    public int stripeCount() {
        return stripeCount;
    }

    /** Returns the hard entry cap configured for the identifier string pool. */
    public int maxIdentifierStrings() {
        return maxIdentifierStrings;
    }

    /** Returns {@code true} after {@link #onShutdown()} has been called. */
    public boolean isShutdown() {
        return shutdown;
    }

    /**
     * Interns a {@code BakedQuad} vertex {@code int[]} array without cloning on insert.
     * Supports {@code int[32]} and arbitrary lengths. Returns {@code null} for {@code null}.
     */
    public int[] internQuadVertices(int[] vertices) {
        return internQuadVertices(vertices, false);
    }

    /**
     * Interns a {@code BakedQuad} vertex {@code int[]} array by 64-bit structural hash
     * and exact {@link Arrays#equals(int[], int[])}.
     *
     * @param vertices      vertex buffer, or {@code null}.
     * @param defensiveCopy when {@code true}, stores and returns a clone on cache miss so
     *                      later mutations of {@code vertices} cannot corrupt the pool.
     * @return canonical {@code int[]}, or {@code null} if {@code vertices} is {@code null}.
     */
    public int[] internQuadVertices(int[] vertices, boolean defensiveCopy) {
        return quadPool.intern(vertices, defensiveCopy);
    }

    /**
     * Reads {@code bakedQuad}'s vertex {@code int[]} via {@code getVertices}, interns it,
     * and writes the canonical array back via {@code setVertices} only when a distinct
     * canonical instance was returned.
     *
     * <p>Returns {@code false} if {@code bakedQuad} is {@code null}, its vertices array is
     * {@code null}, the interner has been shut down, or the array is already canonical.
     *
     * @param bakedQuad   target {@code BakedQuad} instance, or {@code null}.
     * @param getVertices handle returning the vertex {@code int[]} for {@code bakedQuad}.
     * @param setVertices handle assigning a canonical {@code int[]} onto {@code bakedQuad}.
     * @return {@code true} if {@code setVertices} replaced a duplicate array.
     * @throws NullPointerException     if {@code getVertices} or {@code setVertices} is {@code null}.
     * @throws IllegalArgumentException if {@code getVertices} returns a non-{@code int[]} object.
     * @throws IllegalStateException    if either handle throws a checked {@link Throwable}.
     */
    public boolean deduplicateBakedQuad(
        Object bakedQuad,
        MethodHandle getVertices,
        MethodHandle setVertices
    ) {
        return deduplicateBakedQuad(bakedQuad, getVertices, setVertices, false);
    }

    /**
     * Variant of {@link #deduplicateBakedQuad(Object, MethodHandle, MethodHandle)} with
     * optional defensive cloning on cache miss.
     */
    public boolean deduplicateBakedQuad(
        Object bakedQuad,
        MethodHandle getVertices,
        MethodHandle setVertices,
        boolean defensiveCopy
    ) {
        Objects.requireNonNull(getVertices, "getVertices");
        Objects.requireNonNull(setVertices, "setVertices");
        if (bakedQuad == null || shutdown) {
            return false;
        }
        Object raw;
        try {
            raw = getVertices.invoke(bakedQuad);
        } catch (Error e) {
            throw e;
        } catch (RuntimeException e) {
            throw e;
        } catch (Throwable t) {
            throw new IllegalStateException("Failed to read BakedQuad vertices", t);
        }
        if (raw == null) {
            return false;
        }
        if (!(raw instanceof int[])) {
            throw new IllegalArgumentException(
                "getVertices returned " + raw.getClass().getName() + ", expected int[]"
            );
        }
        int[] current = (int[]) raw;
        int[] canonical = quadPool.intern(current, defensiveCopy);
        if (canonical == current) {
            return false;
        }
        try {
            setVertices.invoke(bakedQuad, canonical);
        } catch (Error e) {
            throw e;
        } catch (RuntimeException e) {
            throw e;
        } catch (Throwable t) {
            throw new IllegalStateException("Failed to write canonical BakedQuad vertices", t);
        }
        return true;
    }

    /** Interns a {@code VoxelShape} coordinate {@code double[]} array without cloning. */
    public double[] internShapeCoords(double[] coords) {
        return internShapeCoords(coords, false);
    }

    /**
     * Interns a {@code VoxelShape} coordinate {@code double[]} array using
     * {@link Double#doubleToLongBits(double)} hashing and {@link Arrays#equals(double[], double[])}.
     */
    public double[] internShapeCoords(double[] coords, boolean defensiveCopy) {
        return shapeCoordPool.intern(coords, defensiveCopy);
    }

    /** Interns a {@code BitSetDiscreteVoxelShape} {@code long[]} bitset without cloning. */
    public long[] internShapeBitSet(long[] bits) {
        return internShapeBitSet(bits, false);
    }

    /** Interns a {@code BitSetDiscreteVoxelShape} {@code long[]} bitset with optional clone on miss. */
    public long[] internShapeBitSet(long[] bits, boolean defensiveCopy) {
        return shapeBitSetPool.intern(bits, defensiveCopy);
    }

    /**
     * Interns an immutable {@code BlockState} neighbor-table row or value tuple using
     * exact runtime array class equality and {@link Objects#equals(Object, Object)}.
     */
    public Object[] internStateRow(Object[] row) {
        return internStateRow(row, false);
    }

    /**
     * Interns an immutable {@code BlockState} neighbor-table row or value tuple using
     * exact runtime array class equality and {@link Objects#equals(Object, Object)},
     * with optional shallow clone on miss.
     */
    public Object[] internStateRow(Object[] row, boolean defensiveCopy) {
        return stateRowEqualsPool.intern(row, defensiveCopy);
    }

    // Package-private for deterministic cross-stripe concurrency tests.
    int stateRowStripeIndex(Object[] row) {
        return stateRowEqualsPool.stripeIndex(row);
    }

    /**
     * Interns an immutable {@code BlockState} neighbor-table row using exact runtime
     * array class equality and element reference identity ({@code ==}).
     */
    public Object[] internStateRowIdentity(Object[] row) {
        return internStateRowIdentity(row, false);
    }

    /**
     * Interns an immutable {@code BlockState} neighbor-table row using element reference
     * identity ({@code ==}), with optional shallow clone on miss.
     */
    public Object[] internStateRowIdentity(Object[] row, boolean defensiveCopy) {
        return stateRowIdentityPool.intern(row, defensiveCopy);
    }

    /**
     * Interns a {@code ResourceLocation} / {@code Identifier} namespace string in the
     * bounded identifier pool. Returns {@code namespace} un-interned if the hard cap is full.
     */
    public String internNamespace(String namespace) {
        return identifierPool.intern(namespace, false);
    }

    /**
     * Interns a {@code ResourceLocation} / {@code Identifier} path string in the
     * bounded identifier pool. Returns {@code path} un-interned if the hard cap is full.
     */
    public String internPath(String path) {
        return identifierPool.intern(path, false);
    }

    /**
     * Interns any {@code ResourceLocation} / {@code Identifier} string component
     * (namespace, path, or full {@code "ns:path"}) in the bounded identifier pool.
     */
    public String internIdentifier(String value) {
        return identifierPool.intern(value, false);
    }

    /**
     * Interns a {@code MultipartBakedModel} selector {@link BitSet} without cloning on miss.
     * Hashing traverses {@link BitSet#nextSetBit(int)} with zero heap allocation.
     */
    public BitSet internMultipartMask(BitSet mask) {
        return internMultipartMask(mask, false);
    }

    /** Interns a {@code MultipartBakedModel} selector {@link BitSet} with optional clone on miss. */
    public BitSet internMultipartMask(BitSet mask, boolean defensiveCopy) {
        return multipartMaskPool.intern(mask, defensiveCopy);
    }

    /** Interns a {@code MultipartBakedModel} packed {@code long[]} selector key without cloning. */
    public long[] internMultipartKey(long[] bitmaskWords) {
        return internMultipartKey(bitmaskWords, false);
    }

    /** Interns a {@code MultipartBakedModel} packed {@code long[]} selector key with optional clone on miss. */
    public long[] internMultipartKey(long[] bitmaskWords, boolean defensiveCopy) {
        return multipartKeyPool.intern(bitmaskWords, defensiveCopy);
    }

    /**
     * Drains every {@link ReferenceQueue} and sweeps any cleared {@link WeakReference}
     * buckets across all pools.
     *
     * @return total number of stale entries removed.
     */
    public long expunge() {
        long removed = 0L;
        for (int i = 0; i < allPools.length; i++) {
            removed += allPools[i].expunge();
        }
        return removed;
    }

    /**
     * Purges all cached weak entries across all pools when a resource reload begins or ends.
     * Counters remain readable until {@link #resetStats()} is called.
     */
    public void onResourceReload() {
        purgeAll();
    }

    /**
     * Purges all cached weak entries across all pools when a world unloads.
     * Counters remain readable until {@link #resetStats()} is called.
     */
    public void onWorldUnload() {
        purgeAll();
    }

    /**
     * Marks this interner shut down and purges all cached weak entries across all pools.
     * Subsequent intern calls return their input untouched without allocating or recording entries.
     */
    public void onShutdown() {
        shutdown = true;
        for (int i = 0; i < allPools.length; i++) {
            allPools[i].closeAndClear();
        }
    }

    /** Resets cumulative request, hit, miss, saved-byte, and rejection counters across all pools. */
    public void resetStats() {
        for (int i = 0; i < allPools.length; i++) {
            allPools[i].resetStats();
        }
    }

    /** Returns an aggregate {@link StatsSnapshot} across all pools. */
    public StatsSnapshot stats() {
        long hits = 0L;
        long misses = 0L;
        long live = 0L;
        long saved = 0L;
        long rejected = 0L;
        for (int i = 0; i < allPools.length; i++) {
            StatsSnapshot s = allPools[i].stats();
            hits += s.hits;
            misses += s.misses;
            live += s.liveEntries;
            saved += s.estimatedBytesSaved;
            rejected += s.rejectedCount;
        }
        return new StatsSnapshot(hits, misses, live, saved, rejected);
    }

    /** Returns a {@link StatsSnapshot} for a single pool. */
    public StatsSnapshot stats(PoolKind kind) {
        Objects.requireNonNull(kind, "kind");
        switch (kind) {
            case QUAD_VERTICES:
                return quadPool.stats();
            case SHAPE_COORDS:
                return shapeCoordPool.stats();
            case SHAPE_BITSETS:
                return shapeBitSetPool.stats();
            case STATE_ROWS:
                return stateRowEqualsPool.stats();
            case STATE_ROWS_IDENTITY:
                return stateRowIdentityPool.stats();
            case IDENTIFIER_STRINGS:
                return identifierPool.stats();
            case MULTIPART_MASKS:
                return multipartMaskPool.stats();
            case MULTIPART_KEYS:
                return multipartKeyPool.stats();
            default:
                throw new IllegalArgumentException("Unknown pool kind: " + kind);
        }
    }

    private void purgeAll() {
        for (int i = 0; i < allPools.length; i++) {
            allPools[i].clear();
        }
    }

    private static int nextPowerOfTwo(int n) {
        int v = n - 1;
        v |= v >>> 1;
        v |= v >>> 2;
        v |= v >>> 4;
        v |= v >>> 8;
        v |= v >>> 16;
        return v + 1;
    }

    private static long align8(long bytes) {
        return (bytes + 7L) & ~7L;
    }

    private static long finalize64(long h) {
        h ^= h >>> 30;
        h *= SM1;
        h ^= h >>> 27;
        h *= SM2;
        return h ^ (h >>> 31);
    }

    private static long hashIntArray(int[] a) {
        int len = a.length;
        long h = SEED_QUAD ^ ((long) len * P5);
        int i = 0;
        int lim = len & ~1;
        while (i < lim) {
            long lane = (a[i] & 0xFFFFFFFFL) | (((long) a[i + 1]) << 32);
            h = Long.rotateLeft(h ^ (lane * P2), 27) * P1 + P4;
            i += 2;
        }
        if (i < len) {
            h = Long.rotateLeft(h ^ ((a[i] & 0xFFFFFFFFL) * P3), 23) * P2 + P1;
        }
        return finalize64(h ^ ((long) len * P1));
    }

    private static long hashDoubleArray(double[] a) {
        int len = a.length;
        long h = SEED_DOUBLE ^ ((long) len * P5);
        for (int i = 0; i < len; i++) {
            long bits = Double.doubleToLongBits(a[i]);
            h = Long.rotateLeft(h ^ (bits * P2), 27) * P1 + P4;
        }
        return finalize64(h ^ ((long) len * P1));
    }

    private static long hashLongArray(long[] a) {
        int len = a.length;
        long h = SEED_LONG ^ ((long) len * P5);
        for (int i = 0; i < len; i++) {
            h = Long.rotateLeft(h ^ (a[i] * P2), 27) * P1 + P4;
        }
        return finalize64(h ^ ((long) len * P1));
    }

    private static long hashObjectArrayEquals(Object[] a) {
        int len = a.length;
        long h = SEED_ROW_EQ ^ ((long) len * P5) ^ ((long) System.identityHashCode(a.getClass()) * P3);
        for (int i = 0; i < len; i++) {
            Object elem = a[i];
            long eh = elem == null ? 0x55555555L : (long) elem.hashCode();
            h = Long.rotateLeft(h ^ (eh * P2), 27) * P1 + P4;
        }
        return finalize64(h ^ ((long) len * P1));
    }

    private static long hashObjectArrayIdentity(Object[] a) {
        int len = a.length;
        long h = SEED_ROW_ID ^ ((long) len * P5) ^ ((long) System.identityHashCode(a.getClass()) * P3);
        for (int i = 0; i < len; i++) {
            long eh = (long) System.identityHashCode(a[i]);
            h = Long.rotateLeft(h ^ (eh * P2), 27) * P1 + P4;
        }
        return finalize64(h ^ ((long) len * P1));
    }

    private static long hashString(String s) {
        int len = s.length();
        long h = SEED_STRING ^ ((long) len * P5);
        int i = 0;
        int lim = len & ~3;
        while (i < lim) {
            long lane = (long) s.charAt(i)
                | (((long) s.charAt(i + 1)) << 16)
                | (((long) s.charAt(i + 2)) << 32)
                | (((long) s.charAt(i + 3)) << 48);
            h = Long.rotateLeft(h ^ (lane * P2), 27) * P1 + P4;
            i += 4;
        }
        while (i < len) {
            h = Long.rotateLeft(h ^ ((long) s.charAt(i) * P3), 19) * P2 + P4;
            i++;
        }
        return finalize64(h ^ ((long) len * P1));
    }

    private static long hashBitSet(BitSet bs) {
        long h = SEED_BITSET ^ ((long) bs.length() * P1) ^ ((long) bs.cardinality() * P2);
        for (int bit = bs.nextSetBit(0); bit >= 0; bit = bs.nextSetBit(bit + 1)) {
            h = Long.rotateLeft(h ^ ((long) bit * P3), 23) * P1 + P4;
            if (bit == Integer.MAX_VALUE) {
                break;
            }
        }
        return finalize64(h);
    }

    private interface InternOps<T> {
        long hash64(T value);

        boolean equals(T a, T b);

        T copy(T value);

        long estimateBytes(T value);
    }

    private static final class WeakEntry<T> extends WeakReference<T> {
        final long hash64;
        final int generation;
        volatile WeakEntry<T> next;
        // Guarded exclusively by the owning Stripe monitor.
        boolean linked;

        WeakEntry(T referent, ReferenceQueue<T> queue, long hash64, WeakEntry<T> next, int generation) {
            super(referent, queue);
            this.hash64 = hash64;
            this.next = next;
            this.generation = generation;
            this.linked = true;
        }
    }

    private static final class WeakInternPool<T> {
        private final Stripe<T>[] stripes;
        private final int stripeMask;
        private final int stripeShift;
        private final long maxEntries;
        private final InternOps<T> ops;
        private final AtomicLong globalLive;
        private final AtomicLong lastGlobalDrainNs;
        final LongAdder hits = new LongAdder();
        final LongAdder misses = new LongAdder();
        final LongAdder bytesSaved = new LongAdder();
        final LongAdder rejectedCount = new LongAdder();
        volatile boolean closed;

        WeakInternPool(int stripeCount, long maxEntries, InternOps<T> ops) {
            this.stripeMask = stripeCount - 1;
            this.stripeShift = Integer.numberOfTrailingZeros(stripeCount);
            this.maxEntries = maxEntries;
            this.ops = ops;
            this.globalLive = maxEntries > 0L ? new AtomicLong() : null;
            this.lastGlobalDrainNs = maxEntries > 0L ? new AtomicLong() : null;
            @SuppressWarnings("unchecked")
            Stripe<T>[] arr = (Stripe<T>[]) new Stripe<?>[stripeCount];
            for (int i = 0; i < stripeCount; i++) {
                arr[i] = new Stripe<T>(this.stripeShift);
            }
            this.stripes = arr;
        }

        int stripeIndex(T value) {
            return (int) ops.hash64(value) & stripeMask;
        }

        T intern(T value, boolean defensiveCopy) {
            if (value == null || closed) {
                return value;
            }
            long h = ops.hash64(value);
            Stripe<T> stripe = stripes[(int) h & stripeMask];
            AtomicReferenceArray<WeakEntry<T>> tab = stripe.table;
            int idx = (int) (h >>> stripeShift) & (tab.length() - 1);
            for (WeakEntry<T> e = tab.get(idx); e != null; e = e.next) {
                if (e.hash64 == h) {
                    T existing = e.get();
                    if (existing != null && (existing == value || ops.equals(existing, value))) {
                        hits.increment();
                        if (existing != value) {
                            bytesSaved.add(ops.estimateBytes(value));
                        }
                        return existing;
                    }
                }
            }
            T result = stripe.internSlow(value, h, defensiveCopy, ops, this, false);
            if (result == null && maxEntries > 0L) {
                maybeDrainAllQueues();
                result = stripe.internSlow(value, h, defensiveCopy, ops, this, true);
            }
            return result == null ? value : result;
        }

        boolean tryReserveSlot() {
            if (globalLive == null) {
                return true;
            }
            while (true) {
                long cur = globalLive.get();
                if (cur >= maxEntries) {
                    return false;
                }
                if (globalLive.compareAndSet(cur, cur + 1L)) {
                    return true;
                }
            }
        }

        void addGlobalLive(long delta) {
            if (globalLive != null && delta != 0L) {
                globalLive.addAndGet(delta);
            }
        }

        private void maybeDrainAllQueues() {
            if (lastGlobalDrainNs == null) {
                return;
            }
            long now = System.nanoTime();
            long prev = lastGlobalDrainNs.get();
            if (now - prev < GLOBAL_DRAIN_COOLDOWN_NS) {
                return;
            }
            if (lastGlobalDrainNs.compareAndSet(prev, now)) {
                for (int i = 0; i < stripes.length; i++) {
                    stripes[i].drainQueue(this);
                }
            }
        }

        long expunge() {
            long removed = 0L;
            for (int i = 0; i < stripes.length; i++) {
                removed += stripes[i].expunge(this);
            }
            return removed;
        }

        void clear() {
            for (int i = 0; i < stripes.length; i++) {
                stripes[i].clear(this);
            }
        }

        void closeAndClear() {
            closed = true;
            clear();
        }

        void resetStats() {
            hits.reset();
            misses.reset();
            bytesSaved.reset();
            rejectedCount.reset();
        }

        StatsSnapshot stats() {
            long live = 0L;
            for (int i = 0; i < stripes.length; i++) {
                live += stripes[i].liveCount(this);
            }
            long h = hits.sum();
            long m = misses.sum();
            long saved = bytesSaved.sum();
            long rejected = rejectedCount.sum();
            return new StatsSnapshot(h, m, live, saved, rejected);
        }
    }

    private static final class Stripe<T> {
        private final int stripeShift;
        private final ReferenceQueue<T> queue = new ReferenceQueue<T>();
        volatile AtomicReferenceArray<WeakEntry<T>> table;
        private static final int MAX_REENTRANT_RETRIES = 4;
        private int liveCount;
        private int threshold;
        private int generation;
        // Monotonic counter bumped on every structural mutation (clear, resize, insert, unlink)
        // so mutations while the monitor is released for user equals() or copy() force a retry.
        private long modCount;

        Stripe(int stripeShift) {
            this.stripeShift = stripeShift;
            this.table = new AtomicReferenceArray<WeakEntry<T>>(INITIAL_STRIPE_CAPACITY);
            this.threshold = computeThreshold(INITIAL_STRIPE_CAPACITY);
        }

        private int bucketIndex(long hash64, int length) {
            return (int) (hash64 >>> stripeShift) & (length - 1);
        }

        private static int computeThreshold(int capacity) {
            if (capacity >= MAX_STRIPE_TABLE_CAPACITY) {
                return Integer.MAX_VALUE;
            }
            return capacity - (capacity >>> 2);
        }

        /**
         * Slow path on lookup miss. Snapshots colliding bucket candidates under this stripe
         * monitor and invokes user {@link InternOps#equals} and {@link InternOps#copy} strictly
         * outside the monitor so cross-stripe {@code clear()}/{@code onShutdown()} callbacks can
         * never form a lock cycle. Returns {@code null} only when a bounded pool is full on the
         * first attempt ({@code !finalAttempt}) so the caller may opportunistically drain peer
         * stripe queues outside this monitor before retrying.
         */
        T internSlow(
            T value,
            long hash64,
            boolean defensiveCopy,
            InternOps<T> ops,
            WeakInternPool<T> pool,
            boolean finalAttempt
        ) {
            if (pool.closed) {
                return value;
            }
            T stored = defensiveCopy ? ops.copy(value) : value;
            int retries = 0;
            boolean validatedSnapshot = false;
            int snapGen = 0;
            long snapMod = 0L;
            AtomicReferenceArray<WeakEntry<T>> snapTab = null;
            while (true) {
                T singleCandidate = null;
                List<T> extraCandidates = null;
                T identityMatch = null;
                boolean hasCandidates = false;
                synchronized (this) {
                    if (pool.closed) {
                        return value;
                    }
                    if (validatedSnapshot
                        && (this.generation != snapGen || this.table != snapTab || this.modCount != snapMod)) {
                        validatedSnapshot = false;
                        if (++retries > MAX_REENTRANT_RETRIES) {
                            return value;
                        }
                    }
                    if (!validatedSnapshot) {
                        drainQueueLocked(pool);
                        int gen = this.generation;
                        AtomicReferenceArray<WeakEntry<T>> tab = this.table;
                        int idx = bucketIndex(hash64, tab.length());
                        long dropped = 0L;
                        WeakEntry<T> prev = null;
                        WeakEntry<T> e = tab.get(idx);
                        while (e != null) {
                            WeakEntry<T> next = e.next;
                            T existing = e.get();
                            if (existing == null) {
                                if (e.linked && e.generation == this.generation) {
                                    e.linked = false;
                                    this.liveCount--;
                                    this.modCount++;
                                    dropped++;
                                }
                                if (prev == null) {
                                    tab.set(idx, next);
                                } else {
                                    prev.next = next;
                                }
                            } else {
                                if (e.hash64 == hash64) {
                                    if (existing == value) {
                                        identityMatch = existing;
                                        break;
                                    }
                                    if (singleCandidate == null) {
                                        singleCandidate = existing;
                                    } else {
                                        if (extraCandidates == null) {
                                            extraCandidates = new ArrayList<T>(4);
                                        }
                                        extraCandidates.add(existing);
                                    }
                                }
                                prev = e;
                            }
                            e = next;
                        }
                        if (dropped > 0L) {
                            pool.addGlobalLive(-dropped);
                        }
                        if (identityMatch == null && singleCandidate != null) {
                            snapGen = gen;
                            snapTab = tab;
                            snapMod = this.modCount;
                            hasCandidates = true;
                        }
                    }
                    if (identityMatch == null && !hasCandidates) {
                        if (!pool.tryReserveSlot()) {
                            if (sweepLocked(pool) <= 0L || !pool.tryReserveSlot()) {
                                if (!finalAttempt) {
                                    return null;
                                }
                                pool.misses.increment();
                                pool.rejectedCount.increment();
                                return value;
                            }
                        }
                        boolean inserted = false;
                        try {
                            if (this.liveCount >= this.threshold) {
                                sweepLocked(pool);
                                if (this.liveCount >= this.threshold) {
                                    resizeLocked(pool);
                                }
                            }
                            AtomicReferenceArray<WeakEntry<T>> tab = this.table;
                            int idx = bucketIndex(hash64, tab.length());
                            WeakEntry<T> entry = new WeakEntry<T>(
                                stored, this.queue, hash64, tab.get(idx), this.generation
                            );
                            tab.set(idx, entry);
                            this.liveCount++;
                            this.modCount++;
                            inserted = true;
                            pool.misses.increment();
                            return stored;
                        } finally {
                            if (!inserted) {
                                pool.addGlobalLive(-1L);
                            }
                        }
                    }
                }

                if (identityMatch != null) {
                    if (pool.closed) {
                        return value;
                    }
                    pool.hits.increment();
                    return identityMatch;
                }

                T matched = null;
                if (ops.equals(singleCandidate, value)) {
                    matched = singleCandidate;
                } else if (!pool.closed && extraCandidates != null) {
                    for (int i = 0; i < extraCandidates.size(); i++) {
                        T cand = extraCandidates.get(i);
                        if (ops.equals(cand, value)) {
                            matched = cand;
                            break;
                        }
                        if (pool.closed) {
                            return value;
                        }
                    }
                }
                if (pool.closed) {
                    return value;
                }
                if (matched != null) {
                    pool.hits.increment();
                    pool.bytesSaved.add(ops.estimateBytes(value));
                    return matched;
                }
                validatedSnapshot = true;
            }
        }

        synchronized void drainQueue(WeakInternPool<T> pool) {
            drainQueueLocked(pool);
        }

        synchronized long expunge(WeakInternPool<T> pool) {
            long removed = drainQueueLocked(pool);
            removed += sweepLocked(pool);
            return removed;
        }

        synchronized long liveCount(WeakInternPool<T> pool) {
            drainQueueLocked(pool);
            return (long) this.liveCount;
        }

        synchronized void clear(WeakInternPool<T> pool) {
            long removed = (long) this.liveCount;
            this.liveCount = 0;
            this.generation++;
            this.modCount++;
            this.table = new AtomicReferenceArray<WeakEntry<T>>(INITIAL_STRIPE_CAPACITY);
            this.threshold = computeThreshold(INITIAL_STRIPE_CAPACITY);
            while (this.queue.poll() != null) {
                // Discard stale references belonging to prior generations.
            }
            if (removed > 0L) {
                pool.addGlobalLive(-removed);
            }
        }

        private long drainQueueLocked(WeakInternPool<T> pool) {
            long removed = 0L;
            AtomicReferenceArray<WeakEntry<T>> tab = this.table;
            int len = tab.length();
            Reference<? extends T> ref;
            while ((ref = this.queue.poll()) != null) {
                @SuppressWarnings("unchecked")
                WeakEntry<T> stale = (WeakEntry<T>) ref;
                if (!stale.linked || stale.generation != this.generation) {
                    continue;
                }
                int idx = bucketIndex(stale.hash64, len);
                WeakEntry<T> prev = null;
                WeakEntry<T> cur = tab.get(idx);
                while (cur != null) {
                    WeakEntry<T> next = cur.next;
                    if (cur == stale) {
                        if (prev == null) {
                            tab.set(idx, next);
                        } else {
                            prev.next = next;
                        }
                        break;
                    }
                    prev = cur;
                    cur = next;
                }
                stale.linked = false;
                this.liveCount--;
                removed++;
            }
            if (removed > 0L) {
                this.modCount++;
                pool.addGlobalLive(-removed);
            }
            return removed;
        }

        private long sweepLocked(WeakInternPool<T> pool) {
            AtomicReferenceArray<WeakEntry<T>> tab = this.table;
            int len = tab.length();
            long removed = 0L;
            for (int i = 0; i < len; i++) {
                WeakEntry<T> prev = null;
                WeakEntry<T> cur = tab.get(i);
                while (cur != null) {
                    WeakEntry<T> next = cur.next;
                    if (cur.get() == null) {
                        if (cur.linked && cur.generation == this.generation) {
                            cur.linked = false;
                            this.liveCount--;
                            removed++;
                        }
                        if (prev == null) {
                            tab.set(i, next);
                        } else {
                            prev.next = next;
                        }
                    } else {
                        prev = cur;
                    }
                    cur = next;
                }
            }
            if (removed > 0L) {
                this.modCount++;
                pool.addGlobalLive(-removed);
            }
            return removed;
        }

        private void resizeLocked(WeakInternPool<T> pool) {
            AtomicReferenceArray<WeakEntry<T>> oldTab = this.table;
            int oldCap = oldTab.length();
            if (oldCap >= MAX_STRIPE_TABLE_CAPACITY) {
                this.threshold = Integer.MAX_VALUE;
                return;
            }
            int newCap = Math.min(MAX_STRIPE_TABLE_CAPACITY, oldCap << 1);
            AtomicReferenceArray<WeakEntry<T>> newTab = new AtomicReferenceArray<WeakEntry<T>>(newCap);
            long dropped = 0L;
            // Allocate fresh WeakEntry nodes so concurrent lock-free readers traversing
            // oldTab observe intact linked lists with unmodified next pointers.
            for (int i = 0; i < oldCap; i++) {
                for (WeakEntry<T> e = oldTab.get(i); e != null; e = e.next) {
                    if (!e.linked || e.generation != this.generation) {
                        continue;
                    }
                    e.linked = false;
                    T val = e.get();
                    if (val == null) {
                        this.liveCount--;
                        dropped++;
                    } else {
                        int newIdx = bucketIndex(e.hash64, newCap);
                        WeakEntry<T> copy = new WeakEntry<T>(
                            val, this.queue, e.hash64, newTab.get(newIdx), this.generation
                        );
                        newTab.lazySet(newIdx, copy);
                    }
                }
            }
            this.table = newTab;
            this.modCount++;
            this.threshold = computeThreshold(newCap);
            if (dropped > 0L) {
                pool.addGlobalLive(-dropped);
            }
        }
    }
}