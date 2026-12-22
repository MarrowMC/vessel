package com.marrow.hostcore;

import java.lang.invoke.MethodHandle;
import java.lang.invoke.MethodHandles;
import java.lang.invoke.MethodType;
import java.lang.invoke.WrongMethodTypeException;
import java.lang.ref.WeakReference;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.util.Arrays;
import java.util.Objects;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;

/**
 * Standalone, pure Java 8, Lithium-class server-tick acceleration engine for Marrow hostcore.
 *
 * <p>Provides five bounded, primitive-backed, fail-open subsystems with zero heap allocations on
 * steady-state hot paths and zero external or version-specific dependencies:
 * <ul>
 *   <li>{@link HopperSleepCache}: skips repeated no-op hopper ticks in O(1) while source revision,
 *       destination revision, pickup item-entity epoch, block state, and redstone lock state are
 *       all unchanged within {@code maxSleepTicks}.</li>
 *   <li>{@link RecipeLookupCache}: bounded LRU open-addressed cache mapping canonical recipe
 *       tuples to cached recipe references (or {@link RecipeLookupCache#NO_MATCH}) with exact
 *       {@code long[]} ingredient verification to reject hash collisions.</li>
 *   <li>{@link GoalCooldownTable}: bounded primitive open-addressed table mapping
 *       {@code (entityId, sensorOrGoalId)} to a saturating {@code nextEligibleTick} timestamp.</li>
 *   <li>{@link EntitySectionBucket}: compact primitive spatial index mapping
 *       {@code (dim, sx, sy, sz)} to {@code int[]} entity IDs and a monotonic section generation
 *       counter for O(1) empty-section and hopper-pickup checks.</li>
 *   <li>{@link FluidTickTracker}: compact bounded per-section tracker recording whether a
 *       {@code 16x16x16} section has active or pending fluid ticks, failing open to {@code true}
 *       whenever a section is unknown or evicted.</li>
 * </ul>
 *
 * <p>Every subsystem guards its own state with a private leaf lock (uncontended when confined to
 * the server thread, and safe across concurrent telemetry, reload, or shutdown callers). Subsystem
 * locks are never nested with each other, and {@code lifecycleLock} always precedes individual
 * subsystem locks, keeping the lock hierarchy strictly acyclic.
 */
public final class VesselServerAccel implements VesselSuite.LifecycleListener, AutoCloseable {
    /** Hard upper bound on entries or sections for any single subsystem table (4,194,304). */
    public static final int MAX_TABLE_ENTRIES = 1 << 22;

    private static final int EMPTY = -1;
    private static final long[] EMPTY_LONGS = new long[0];
    private static final int[] EMPTY_INTS = new int[0];

    private final HopperSleepCache hopperSleepCache;
    private final RecipeLookupCache recipeLookupCache;
    private final GoalCooldownTable goalCooldownTable;
    private final EntitySectionBucket entitySectionBucket;
    private final FluidTickTracker fluidTickTracker;
    private final Object lifecycleLock = new Object();

    private volatile boolean enabled = true;
    private volatile boolean shutdown;

    /** Creates an engine using each subsystem's default capacities and sleep limits. */
    public VesselServerAccel() {
        this(
            HopperSleepCache.DEFAULT_MAX_ENTRIES,
            HopperSleepCache.DEFAULT_MAX_SLEEP_TICKS,
            RecipeLookupCache.DEFAULT_MAX_ENTRIES,
            GoalCooldownTable.DEFAULT_MAX_ENTRIES,
            EntitySectionBucket.DEFAULT_MAX_SECTIONS,
            FluidTickTracker.DEFAULT_MAX_SECTIONS
        );
    }

    /**
     * Creates an engine with explicit bounds for each subsystem.
     *
     * @param hopperMaxEntries    maximum cached hopper entries ({@code 1..MAX_TABLE_ENTRIES})
     * @param hopperMaxSleepTicks maximum consecutive ticks a hopper may sleep ({@code >= 0})
     * @param recipeMaxEntries    maximum cached recipe lookup entries ({@code 1..MAX_TABLE_ENTRIES})
     * @param goalMaxEntries      maximum cached goal cooldown entries ({@code 1..MAX_TABLE_ENTRIES})
     * @param entityMaxSections   maximum tracked entity sections ({@code 1..MAX_TABLE_ENTRIES})
     * @param fluidMaxSections    maximum tracked fluid-tick sections ({@code 1..MAX_TABLE_ENTRIES})
     */
    public VesselServerAccel(
        int hopperMaxEntries,
        int hopperMaxSleepTicks,
        int recipeMaxEntries,
        int goalMaxEntries,
        int entityMaxSections,
        int fluidMaxSections
    ) {
        this.hopperSleepCache = new HopperSleepCache(hopperMaxEntries, hopperMaxSleepTicks);
        this.recipeLookupCache = new RecipeLookupCache(recipeMaxEntries);
        this.goalCooldownTable = new GoalCooldownTable(goalMaxEntries);
        this.entitySectionBucket = new EntitySectionBucket(entityMaxSections);
        this.fluidTickTracker = new FluidTickTracker(fluidMaxSections);
    }

    /** Returns the owned {@link HopperSleepCache}. */
    public HopperSleepCache hopperSleepCache() {
        return hopperSleepCache;
    }

    /** Returns the owned {@link RecipeLookupCache}. */
    public RecipeLookupCache recipeLookupCache() {
        return recipeLookupCache;
    }

    /** Returns the owned {@link GoalCooldownTable}. */
    public GoalCooldownTable goalCooldownTable() {
        return goalCooldownTable;
    }

    /** Returns the owned {@link EntitySectionBucket}. */
    public EntitySectionBucket entitySectionBucket() {
        return entitySectionBucket;
    }

    /** Returns the owned {@link FluidTickTracker}. */
    public FluidTickTracker fluidTickTracker() {
        return fluidTickTracker;
    }

    /** Returns {@code true} when acceleration is active and {@link #onShutdown()} has not run. */
    public boolean isEnabled() {
        return enabled && !shutdown;
    }

    /** Returns {@code true} after {@link #onShutdown()} has been called. */
    public boolean isShutdown() {
        return shutdown;
    }

    /**
     * Enables or disables all five subsystems. Disabling clears all cached state so a subsequent
     * re-enable cannot serve stale entries. Ignored after {@link #onShutdown()}.
     */
    public void setEnabled(boolean value) {
        synchronized (lifecycleLock) {
            if (shutdown || this.enabled == value) {
                return;
            }
            this.enabled = value;
            applyEnabledLocked(value);
        }
    }

    /**
     * Evaluates whether a hopper at {@code (dim, x, y, z)} may skip its tick, sourcing the pickup
     * entity epoch from {@link #entitySectionBucket()}. Fails open ({@code false}) if the pickup
     * section column is untracked.
     */
    public boolean canSkipHopperTick(
        int dim,
        int x,
        int y,
        int z,
        long sourceRev,
        long destRev,
        int blockState,
        boolean redstoneLocked,
        long currentTick
    ) {
        long epoch = entitySectionBucket.pickupEpoch(dim, x, y, z);
        if (epoch == EntitySectionBucket.UNKNOWN_SECTION_GENERATION) {
            hopperSleepCache.recordFailOpenRun(dim, x, y, z);
            return false;
        }
        return hopperSleepCache.canSkipHopperTick(
            dim, x, y, z, sourceRev, destRev, epoch, blockState, redstoneLocked, currentTick
        );
    }

    /**
     * Records the result of a hopper tick using the current pickup entity epoch from
     * {@link #entitySectionBucket()}. Invalidates the entry if {@code fullNoOp} is {@code false}
     * or if the pickup section column is untracked.
     */
    public void recordHopperTick(
        int dim,
        int x,
        int y,
        int z,
        long sourceRev,
        long destRev,
        int blockState,
        boolean redstoneLocked,
        boolean fullNoOp,
        long currentTick
    ) {
        if (!fullNoOp) {
            hopperSleepCache.invalidateHopper(dim, x, y, z);
            return;
        }
        long epoch = entitySectionBucket.pickupEpoch(dim, x, y, z);
        if (epoch == EntitySectionBucket.UNKNOWN_SECTION_GENERATION) {
            hopperSleepCache.invalidateHopper(dim, x, y, z);
            return;
        }
        hopperSleepCache.recordHopperTick(
            dim, x, y, z, sourceRev, destRev, epoch, blockState, redstoneLocked, true, currentTick
        );
    }

    /** Wakes any sleeping hopper whose pickup region can intersect an item entity at {@code (dim, x, y, z)}. */
    public void onItemEntityMoved(int dim, int x, int y, int z) {
        hopperSleepCache.onItemEntityMoved(dim, x, y, z);
    }

    /** Wakes any sleeping hopper whose pickup region can intersect an item entity at {@code (dim, x, y, z)}. */
    public void onItemEntityMoved(int dim, double x, double y, double z) {
        hopperSleepCache.onItemEntityMoved(dim, x, y, z);
    }

    /** Invalidates hopper sleep entries and quiet fluid-tick sections affected by a block change. */
    public void onBlockChanged(int dim, int x, int y, int z) {
        hopperSleepCache.onBlockChanged(dim, x, y, z);
        fluidTickTracker.invalidateAroundBlock(dim, x, y, z);
    }

    /** Invalidates the hopper at {@code (dim, x, y, z)} and its six cardinal hopper neighbors. */
    public void onInventoryChanged(int dim, int x, int y, int z) {
        hopperSleepCache.onInventoryChanged(dim, x, y, z);
    }

    @Override
    public void onSectionDirty(int dim, int sx, int sy, int sz) {
        hopperSleepCache.onSectionDirty(dim, sx, sy, sz);
        fluidTickTracker.invalidateSection(dim, sx, sy, sz);
    }

    @Override
    public void onChunkUnload(int dim, int cx, int cz) {
        hopperSleepCache.onChunkUnload(dim, cx, cz);
        entitySectionBucket.onChunkUnload(dim, cx, cz);
        fluidTickTracker.onChunkUnload(dim, cx, cz);
    }

    @Override
    public void onWorldUnload(int dim) {
        hopperSleepCache.onWorldUnload(dim);
        // GoalCooldownTable is keyed by (entityId, goalId) without dim; fail open across all entries.
        goalCooldownTable.onWorldUnload();
        entitySectionBucket.onWorldUnload(dim);
        fluidTickTracker.onWorldUnload(dim);
    }

    /** Clears all world-scoped caches across every loaded dimension (retaining the recipe cache). */
    public void onWorldUnload() {
        hopperSleepCache.onWorldUnload();
        goalCooldownTable.onWorldUnload();
        entitySectionBucket.onWorldUnload();
        fluidTickTracker.onWorldUnload();
    }

    @Override
    public void onResourceReload() {
        recipeLookupCache.onResourceReload();
    }

    /** Clears the recipe cache when server datapacks or recipes reload. */
    public void onDatapackReload() {
        recipeLookupCache.onDatapackReload();
    }

    @Override
    public void onConfigChanged(
        String key,
        String value,
        boolean benchmarkMode,
        boolean mdiTerrain,
        boolean serverAccel
    ) {
        setEnabled(serverAccel);
    }

    /**
     * Permanently disables this engine and clears all five subsystems so cached references are
     * released immediately. Telemetry counters remain readable until {@link #resetStats()}.
     */
    @Override
    public void onShutdown() {
        synchronized (lifecycleLock) {
            if (shutdown) {
                return;
            }
            shutdown = true;
            enabled = false;
            applyEnabledLocked(false);
        }
    }

    private void applyEnabledLocked(boolean value) {
        hopperSleepCache.setEnabled(value);
        recipeLookupCache.setEnabled(value);
        goalCooldownTable.setEnabled(value);
        entitySectionBucket.setEnabled(value);
        fluidTickTracker.setEnabled(value);
    }

    @Override
    public void close() {
        onShutdown();
    }

    /** Resets all telemetry counters across all five subsystems to zero. */
    public void resetStats() {
        hopperSleepCache.resetStats();
        recipeLookupCache.resetStats();
        goalCooldownTable.resetStats();
        entitySectionBucket.resetStats();
        fluidTickTracker.resetStats();
    }

    /** Returns an immutable snapshot of aggregate telemetry counters across all five subsystems. */
    public ServerAccelStats stats() {
        long hSkips;
        long hRuns;
        long hEvict;
        synchronized (hopperSleepCache.lock) {
            hSkips = hopperSleepCache.skips;
            hRuns = hopperSleepCache.runs;
            hEvict = hopperSleepCache.evictions;
        }
        long rHits;
        long rMisses;
        long rEvict;
        synchronized (recipeLookupCache.lock) {
            rHits = recipeLookupCache.hits;
            rMisses = recipeLookupCache.misses;
            rEvict = recipeLookupCache.evictions;
        }
        long gSkips;
        long gRuns;
        long gEvict;
        synchronized (goalCooldownTable.lock) {
            gSkips = goalCooldownTable.skips;
            gRuns = goalCooldownTable.runs;
            gEvict = goalCooldownTable.evictions;
        }
        long eEvict;
        synchronized (entitySectionBucket.lock) {
            eEvict = entitySectionBucket.evictions;
        }
        long fSkips;
        long fEvict;
        synchronized (fluidTickTracker.lock) {
            fSkips = fluidTickTracker.sectionSkips;
            fEvict = fluidTickTracker.evictions;
        }
        return new ServerAccelStats(
            hSkips,
            hRuns,
            rHits,
            rMisses,
            gSkips,
            gRuns,
            fSkips,
            hEvict + rEvict + gEvict + eEvict + fEvict
        );
    }

    // -------------------------------------------------------------------------
    // Immutable telemetry snapshot
    // -------------------------------------------------------------------------

    /** Immutable telemetry snapshot aggregated across all five {@link VesselServerAccel} subsystems. */
    public static final class ServerAccelStats {
        private final long hopperSkips;
        private final long hopperRuns;
        private final long recipeHits;
        private final long recipeMisses;
        private final long goalSkips;
        private final long goalRuns;
        private final long fluidSectionSkips;
        private final long evictions;

        /** Constructs an immutable stats snapshot. */
        public ServerAccelStats(
            long hopperSkips,
            long hopperRuns,
            long recipeHits,
            long recipeMisses,
            long goalSkips,
            long goalRuns,
            long fluidSectionSkips,
            long evictions
        ) {
            this.hopperSkips = hopperSkips;
            this.hopperRuns = hopperRuns;
            this.recipeHits = recipeHits;
            this.recipeMisses = recipeMisses;
            this.goalSkips = goalSkips;
            this.goalRuns = goalRuns;
            this.fluidSectionSkips = fluidSectionSkips;
            this.evictions = evictions;
        }

        /** Total hopper ticks skipped because cached state remained unchanged. */
        public long hopperSkips() { return hopperSkips; }
        /** Total hopper ticks executed because the hopper was unknown, dirty, unlocked, or expired. */
        public long hopperRuns() { return hopperRuns; }
        /** Total recipe lookup cache hits (including {@link RecipeLookupCache#NO_MATCH} hits). */
        public long recipeHits() { return recipeHits; }
        /** Total recipe lookup cache misses. */
        public long recipeMisses() { return recipeMisses; }
        /** Total AI goal/sensor evaluations skipped because the cooldown had not elapsed. */
        public long goalSkips() { return goalSkips; }
        /** Total AI goal/sensor evaluations allowed to run. */
        public long goalRuns() { return goalRuns; }
        /** Total fluid-tick section queries skipped because the section was tracked and quiet. */
        public long fluidSectionSkips() { return fluidSectionSkips; }
        /** Total LRU evictions across all five bounded subsystem tables. */
        public long evictions() { return evictions; }

        /** Serializes this snapshot as a compact RFC 8259 JSON object. */
        public String toJson() {
            return "{\"hopper_skips\":" + hopperSkips
                + ",\"hopper_runs\":" + hopperRuns
                + ",\"recipe_hits\":" + recipeHits
                + ",\"recipe_misses\":" + recipeMisses
                + ",\"goal_skips\":" + goalSkips
                + ",\"goal_runs\":" + goalRuns
                + ",\"fluid_section_skips\":" + fluidSectionSkips
                + ",\"evictions\":" + evictions
                + "}";
        }

        @Override
        public boolean equals(Object obj) {
            if (this == obj) {
                return true;
            }
            if (!(obj instanceof ServerAccelStats)) {
                return false;
            }
            ServerAccelStats other = (ServerAccelStats) obj;
            return hopperSkips == other.hopperSkips
                && hopperRuns == other.hopperRuns
                && recipeHits == other.recipeHits
                && recipeMisses == other.recipeMisses
                && goalSkips == other.goalSkips
                && goalRuns == other.goalRuns
                && fluidSectionSkips == other.fluidSectionSkips
                && evictions == other.evictions;
        }

        @Override
        public int hashCode() {
            int h = Long.hashCode(hopperSkips);
            h = 31 * h + Long.hashCode(hopperRuns);
            h = 31 * h + Long.hashCode(recipeHits);
            h = 31 * h + Long.hashCode(recipeMisses);
            h = 31 * h + Long.hashCode(goalSkips);
            h = 31 * h + Long.hashCode(goalRuns);
            h = 31 * h + Long.hashCode(fluidSectionSkips);
            h = 31 * h + Long.hashCode(evictions);
            return h;
        }

        @Override
        public String toString() {
            return "ServerAccelStats{hopperSkips=" + hopperSkips
                + ", hopperRuns=" + hopperRuns
                + ", recipeHits=" + recipeHits
                + ", recipeMisses=" + recipeMisses
                + ", goalSkips=" + goalSkips
                + ", goalRuns=" + goalRuns
                + ", fluidSectionSkips=" + fluidSectionSkips
                + ", evictions=" + evictions
                + "}";
        }
    }

    // -------------------------------------------------------------------------
    // 1. HopperSleepCache
    // -------------------------------------------------------------------------

    /**
     * Bounded, zero-allocation hopper sleep cache keyed by exact {@code (dim, x, y, z)}.
     *
     * <p>A hopper may skip a tick only when its prior recorded tick was a full no-op, its
     * {@code sourceRev}, {@code destRev}, {@code entityEpoch}, {@code blockState}, and
     * {@code redstoneLocked} flag all match, and fewer than {@code maxSleepTicks} ticks have
     * elapsed since the sleep window started. Any mismatch, invalidation event, chunk/world
     * unload, eviction, or clock rollback removes the entry and fails open ({@code false}).
     *
     * <p>{@link #onChunkUnload(int, int, int)} also invalidates hoppers on the one-block cardinal
     * border of adjacent chunks because they may push into containers inside the unloaded chunk.
     */
    public static final class HopperSleepCache {
        /** Default maximum tracked sleeping hoppers (8,192). */
        public static final int DEFAULT_MAX_ENTRIES = 8_192;
        /** Default maximum consecutive ticks before a sleeping hopper must re-verify (80). */
        public static final int DEFAULT_MAX_SLEEP_TICKS = 80;

        final Object lock = new Object();
        private final IntrusiveLruIndex index;
        private final int maxSleepTicks;
        private final int[] dims;
        private final int[] xs;
        private final int[] ys;
        private final int[] zs;
        private final long[] sourceRevs;
        private final long[] destRevs;
        private final long[] entityEpochs;
        private final int[] blockStates;
        private final boolean[] redstoneLockedFlags;
        private final long[] sleepStartTicks;
        private final long[] lastObservedTicks;

        private boolean enabled = true;
        long skips;
        long runs;
        long evictions;

        /** Creates a cache with {@link #DEFAULT_MAX_ENTRIES} and {@link #DEFAULT_MAX_SLEEP_TICKS}. */
        public HopperSleepCache() {
            this(DEFAULT_MAX_ENTRIES, DEFAULT_MAX_SLEEP_TICKS);
        }

        /** Creates a cache with an explicit entry cap and {@link #DEFAULT_MAX_SLEEP_TICKS}. */
        public HopperSleepCache(int maxEntries) {
            this(maxEntries, DEFAULT_MAX_SLEEP_TICKS);
        }

        /**
         * Creates a cache with explicit entry capacity and sleep duration bound.
         *
         * @param maxEntries    maximum cached hoppers ({@code 1..MAX_TABLE_ENTRIES})
         * @param maxSleepTicks maximum consecutive skipped ticks ({@code >= 0}; {@code 0} never sleeps)
         */
        public HopperSleepCache(int maxEntries, int maxSleepTicks) {
            validateMaxEntries("hopperMaxEntries", maxEntries);
            if (maxSleepTicks < 0) {
                throw new IllegalArgumentException("maxSleepTicks must be >= 0, got " + maxSleepTicks);
            }
            this.index = new IntrusiveLruIndex(maxEntries);
            this.maxSleepTicks = maxSleepTicks;
            this.dims = new int[maxEntries];
            this.xs = new int[maxEntries];
            this.ys = new int[maxEntries];
            this.zs = new int[maxEntries];
            this.sourceRevs = new long[maxEntries];
            this.destRevs = new long[maxEntries];
            this.entityEpochs = new long[maxEntries];
            this.blockStates = new int[maxEntries];
            this.redstoneLockedFlags = new boolean[maxEntries];
            this.sleepStartTicks = new long[maxEntries];
            this.lastObservedTicks = new long[maxEntries];
        }

        /** Returns the configured maximum entry count. */
        public int capacity() {
            return index.maxEntries;
        }

        /** Returns the configured maximum sleep window in ticks. */
        public int maxSleepTicks() {
            return maxSleepTicks;
        }

        /** Returns the number of currently sleeping hoppers in the table. */
        public int size() {
            synchronized (lock) {
                return index.size;
            }
        }

        /** Returns total skipped hopper ticks since construction or {@link #resetStats()}. */
        public long skips() {
            synchronized (lock) {
                return skips;
            }
        }

        /** Returns total executed (fail-open) hopper ticks since construction or {@link #resetStats()}. */
        public long runs() {
            synchronized (lock) {
                return runs;
            }
        }

        /** Returns total LRU evictions since construction or {@link #resetStats()}. */
        public long evictions() {
            synchronized (lock) {
                return evictions;
            }
        }

        void setEnabled(boolean value) {
            synchronized (lock) {
                this.enabled = value;
                if (!value) {
                    index.clear();
                }
            }
        }

        void recordFailOpenRun(int dim, int x, int y, int z) {
            synchronized (lock) {
                invalidateAtUnlocked(dim, x, y, z);
                runs++;
            }
        }

        /**
         * Returns {@code true} in O(1) with zero allocation when the hopper at {@code (dim, x, y, z)}
         * can safely skip ticking at {@code currentTick}; otherwise returns {@code false}.
         */
        public boolean canSkipHopperTick(
            int dim,
            int x,
            int y,
            int z,
            long sourceRev,
            long destRev,
            long entityEpoch,
            int blockState,
            boolean redstoneLocked,
            long currentTick
        ) {
            synchronized (lock) {
                if (!enabled || maxSleepTicks == 0) {
                    runs++;
                    return false;
                }
                int hash = hashCoord4(dim, x, y, z);
                int e = findUnlocked(dim, x, y, z, hash);
                if (e == EMPTY) {
                    runs++;
                    return false;
                }
                long start = sleepStartTicks[e];
                long elapsed = currentTick - start;
                boolean matches = currentTick >= start
                    && currentTick >= lastObservedTicks[e]
                    && elapsed >= 0L
                    && elapsed < maxSleepTicks
                    && sourceRevs[e] == sourceRev
                    && destRevs[e] == destRev
                    && entityEpochs[e] == entityEpoch
                    && blockStates[e] == blockState
                    && redstoneLockedFlags[e] == redstoneLocked;
                if (!matches) {
                    // Remove immediately on mismatch, expiry, or clock regression (prevents A -> B -> A).
                    index.remove(e);
                    runs++;
                    return false;
                }
                lastObservedTicks[e] = currentTick;
                index.moveToHead(e);
                skips++;
                return true;
            }
        }

        /**
         * Records the outcome of a completed hopper tick. When {@code fullNoOp} is {@code true},
         * arms or refreshes the sleep entry starting at {@code currentTick}. When {@code false},
         * removes any existing sleep entry so the hopper keeps ticking.
         */
        public void recordHopperTick(
            int dim,
            int x,
            int y,
            int z,
            long sourceRev,
            long destRev,
            long entityEpoch,
            int blockState,
            boolean redstoneLocked,
            boolean fullNoOp,
            long currentTick
        ) {
            synchronized (lock) {
                if (!enabled || maxSleepTicks == 0) {
                    return;
                }
                int hash = hashCoord4(dim, x, y, z);
                int slot = index.firstSlot(hash);
                while (true) {
                    int e = index.entryAt(slot);
                    if (e == EMPTY) {
                        break;
                    }
                    if (dims[e] == dim && xs[e] == x && ys[e] == y && zs[e] == z) {
                        if (!fullNoOp) {
                            index.remove(e);
                            return;
                        }
                        writePayloadUnlocked(
                            e, sourceRev, destRev, entityEpoch, blockState, redstoneLocked, currentTick
                        );
                        index.moveToHead(e);
                        return;
                    }
                    slot = index.nextSlot(slot);
                }
                if (!fullNoOp) {
                    return;
                }
                if (index.size == index.maxEntries) {
                    index.evictLru();
                    evictions++;
                    slot = index.findEmptySlot(hash);
                }
                int e = index.allocSlot();
                dims[e] = dim;
                xs[e] = x;
                ys[e] = y;
                zs[e] = z;
                writePayloadUnlocked(
                    e, sourceRev, destRev, entityEpoch, blockState, redstoneLocked, currentTick
                );
                index.insert(e, slot, hash);
            }
        }

        /** Invalidates the exact hopper at {@code (dim, x, y, z)}, if cached. */
        public boolean invalidateHopper(int dim, int x, int y, int z) {
            synchronized (lock) {
                return invalidateAtUnlocked(dim, x, y, z);
            }
        }

        /** Invalidates the hopper at {@code (dim, x, y, z)} after a redstone signal change. */
        public boolean onRedstoneChanged(int dim, int x, int y, int z) {
            synchronized (lock) {
                return invalidateAtUnlocked(dim, x, y, z);
            }
        }

        /** Invalidates the hopper at {@code (dim, x, y, z)} and all six cardinal neighbors. */
        public int onInventoryChanged(int dim, int x, int y, int z) {
            synchronized (lock) {
                return invalidateCrossUnlocked(dim, x, y, z);
            }
        }

        /** Invalidates the hopper at {@code (dim, x, y, z)} and all six cardinal neighbors. */
        public int onBlockChanged(int dim, int x, int y, int z) {
            synchronized (lock) {
                return invalidateCrossUnlocked(dim, x, y, z);
            }
        }

        /**
         * Invalidates any hopper whose pickup AABB can touch an item entity at block
         * {@code (dim, x, y, z)} (covers {@code hx in [x-1..x+1]}, {@code hy in [y-2..y]},
         * {@code hz in [z-1..z+1]}).
         */
        public int onItemEntityMoved(int dim, int x, int y, int z) {
            long minX = Math.max((long) Integer.MIN_VALUE, (long) x - 1L);
            long maxX = Math.min((long) Integer.MAX_VALUE, (long) x + 1L);
            long minY = Math.max((long) Integer.MIN_VALUE, (long) y - 2L);
            long maxY = Math.min((long) Integer.MAX_VALUE, (long) y);
            long minZ = Math.max((long) Integer.MIN_VALUE, (long) z - 1L);
            long maxZ = Math.min((long) Integer.MAX_VALUE, (long) z + 1L);
            synchronized (lock) {
                if (index.size == 0) {
                    return 0;
                }
                if (index.size <= 27) {
                    return invalidateBoxScanUnlocked(dim, minX, maxX, minY, maxY, minZ, maxZ);
                }
                int removed = 0;
                for (long bx = minX; bx <= maxX; bx++) {
                    for (long by = minY; by <= maxY; by++) {
                        for (long bz = minZ; bz <= maxZ; bz++) {
                            if (invalidateAtUnlocked(dim, (int) bx, (int) by, (int) bz)) {
                                removed++;
                            }
                        }
                    }
                }
                return removed;
            }
        }

        /**
         * Invalidates any hopper whose pickup AABB can touch an item entity at world coordinates
         * {@code (dim, x, y, z)}. Fails open by invalidating the whole dimension if any coordinate
         * is non-finite or outside the 32-bit integer block range.
         */
        public int onItemEntityMoved(int dim, double x, double y, double z) {
            double fx = Math.floor(x);
            double fy = Math.floor(y);
            double fz = Math.floor(z);
            if (!Double.isFinite(fx) || !Double.isFinite(fy) || !Double.isFinite(fz)
                || fx < Integer.MIN_VALUE || fx > Integer.MAX_VALUE
                || fy < Integer.MIN_VALUE || fy > Integer.MAX_VALUE
                || fz < Integer.MIN_VALUE || fz > Integer.MAX_VALUE) {
                return onWorldUnload(dim);
            }
            return onItemEntityMoved(dim, (int) fx, (int) fy, (int) fz);
        }

        /** Invalidates hoppers whose pickup region can intersect section {@code (dim, sx, sy, sz)}. */
        public int onItemEntityMovedSection(int dim, int sx, int sy, int sz) {
            long minX = ((long) sx << 4) - 1L;
            long maxX = ((long) sx << 4) + 16L;
            long minY = ((long) sy << 4) - 2L;
            long maxY = ((long) sy << 4) + 16L;
            long minZ = ((long) sz << 4) - 1L;
            long maxZ = ((long) sz << 4) + 16L;
            synchronized (lock) {
                return invalidateBoxScanUnlocked(dim, minX, maxX, minY, maxY, minZ, maxZ);
            }
        }

        /** Invalidates hoppers touching the dirty section {@code (dim, sx, sy, sz)}. */
        public int onSectionDirty(int dim, int sx, int sy, int sz) {
            return onItemEntityMovedSection(dim, sx, sy, sz);
        }

        /**
         * Invalidates hoppers inside chunk {@code (dim, cx, cz)} and hoppers on the immediate
         * one-block cardinal border of adjacent chunks.
         */
        public int onChunkUnload(int dim, int cx, int cz) {
            long minX = (long) cx << 4;
            long maxX = minX + 15L;
            long minZ = (long) cz << 4;
            long maxZ = minZ + 15L;
            synchronized (lock) {
                int removed = 0;
                for (int e = index.lruHead; e != EMPTY; ) {
                    int next = index.lruNext[e];
                    if (dims[e] == dim) {
                        int hx = xs[e];
                        int hz = zs[e];
                        boolean inX = hx >= minX && hx <= maxX;
                        boolean inZ = hz >= minZ && hz <= maxZ;
                        boolean adjX = hx == minX - 1L || hx == maxX + 1L;
                        boolean adjZ = hz == minZ - 1L || hz == maxZ + 1L;
                        if ((inX && (inZ || adjZ)) || (adjX && inZ)) {
                            index.remove(e);
                            removed++;
                        }
                    }
                    e = next;
                }
                return removed;
            }
        }

        /** Invalidates all sleeping hoppers in dimension {@code dim}. */
        public int onWorldUnload(int dim) {
            synchronized (lock) {
                int removed = 0;
                for (int e = index.lruHead; e != EMPTY; ) {
                    int next = index.lruNext[e];
                    if (dims[e] == dim) {
                        index.remove(e);
                        removed++;
                    }
                    e = next;
                }
                return removed;
            }
        }

        /** Invalidates all sleeping hoppers across every dimension. */
        public void onWorldUnload() {
            clear();
        }

        /** Clears all cached entries without resetting telemetry counters. */
        public void clear() {
            synchronized (lock) {
                index.clear();
            }
        }

        /** Resets telemetry counters to zero without clearing cached entries. */
        public void resetStats() {
            synchronized (lock) {
                skips = 0L;
                runs = 0L;
                evictions = 0L;
            }
        }

        private void writePayloadUnlocked(
            int e,
            long sourceRev,
            long destRev,
            long entityEpoch,
            int blockState,
            boolean redstoneLocked,
            long currentTick
        ) {
            sourceRevs[e] = sourceRev;
            destRevs[e] = destRev;
            entityEpochs[e] = entityEpoch;
            blockStates[e] = blockState;
            redstoneLockedFlags[e] = redstoneLocked;
            sleepStartTicks[e] = currentTick;
            lastObservedTicks[e] = currentTick;
        }

        private int findUnlocked(int dim, int x, int y, int z, int hash) {
            int slot = index.firstSlot(hash);
            while (true) {
                int e = index.entryAt(slot);
                if (e == EMPTY) {
                    return EMPTY;
                }
                if (dims[e] == dim && xs[e] == x && ys[e] == y && zs[e] == z) {
                    return e;
                }
                slot = index.nextSlot(slot);
            }
        }

        private boolean invalidateAtUnlocked(int dim, int x, int y, int z) {
            if (index.size == 0) {
                return false;
            }
            int e = findUnlocked(dim, x, y, z, hashCoord4(dim, x, y, z));
            if (e == EMPTY) {
                return false;
            }
            index.remove(e);
            return true;
        }

        private int invalidateCrossUnlocked(int dim, int x, int y, int z) {
            if (index.size == 0) {
                return 0;
            }
            int removed = 0;
            if (invalidateAtUnlocked(dim, x, y, z)) {
                removed++;
            }
            if (x > Integer.MIN_VALUE && invalidateAtUnlocked(dim, x - 1, y, z)) {
                removed++;
            }
            if (x < Integer.MAX_VALUE && invalidateAtUnlocked(dim, x + 1, y, z)) {
                removed++;
            }
            if (y > Integer.MIN_VALUE && invalidateAtUnlocked(dim, x, y - 1, z)) {
                removed++;
            }
            if (y < Integer.MAX_VALUE && invalidateAtUnlocked(dim, x, y + 1, z)) {
                removed++;
            }
            if (z > Integer.MIN_VALUE && invalidateAtUnlocked(dim, x, y, z - 1)) {
                removed++;
            }
            if (z < Integer.MAX_VALUE && invalidateAtUnlocked(dim, x, y, z + 1)) {
                removed++;
            }
            return removed;
        }

        private int invalidateBoxScanUnlocked(
            int dim,
            long minX,
            long maxX,
            long minY,
            long maxY,
            long minZ,
            long maxZ
        ) {
            if (index.size == 0) {
                return 0;
            }
            int removed = 0;
            for (int e = index.lruHead; e != EMPTY; ) {
                int next = index.lruNext[e];
                if (dims[e] == dim
                    && xs[e] >= minX && xs[e] <= maxX
                    && ys[e] >= minY && ys[e] <= maxY
                    && zs[e] >= minZ && zs[e] <= maxZ) {
                    index.remove(e);
                    removed++;
                }
                e = next;
            }
            return removed;
        }
    }

    // -------------------------------------------------------------------------
    // 2. RecipeLookupCache
    // -------------------------------------------------------------------------

    /**
     * Bounded LRU open-addressed recipe lookup cache keyed by canonical
     * {@code (recipeTypeId, width, height, ingredientKeyHash, exactKeyLen)} with exact
     * {@code long[]} element-by-element verification to prevent 64-bit hash-collision false hits.
     *
     * <p>Lookups return {@code null} on cache miss, {@link #NO_MATCH} when the query is cached as
     * matching no recipe, or the cached recipe {@link Object} reference on hit. Hits perform zero
     * heap allocations.
     */
    public static final class RecipeLookupCache {
        /** Default maximum cached recipe entries (4,096). */
        public static final int DEFAULT_MAX_ENTRIES = 4_096;

        /** Sentinel returned for cached lookups that matched no recipe (distinguished from miss {@code null}). */
        public static final Object NO_MATCH = new Object() {
            @Override
            public String toString() {
                return "RecipeLookupCache.NO_MATCH";
            }
        };

        private static final long HASH_SEED = 0x243F6A8885A308D3L;

        final Object lock = new Object();
        private final IntrusiveLruIndex index;
        private final int[] recipeTypeIds;
        private final int[] widths;
        private final int[] heights;
        private final long[] ingredientHashes;
        private final int[] exactKeyLens;
        private final long[][] exactKeys;
        private final Object[] values;

        private boolean enabled = true;
        private long reloadGeneration = 0L;
        private WeakReference<Object> ownerManager;
        private boolean hasOwnerManager;
        long hits;
        long misses;
        long evictions;

        /** Creates a recipe cache with {@link #DEFAULT_MAX_ENTRIES}. */
        public RecipeLookupCache() {
            this(DEFAULT_MAX_ENTRIES);
        }

        /** Creates a recipe cache with an explicit entry cap ({@code 1..MAX_TABLE_ENTRIES}). */
        public RecipeLookupCache(int maxEntries) {
            validateMaxEntries("recipeMaxEntries", maxEntries);
            this.index = new IntrusiveLruIndex(maxEntries);
            this.recipeTypeIds = new int[maxEntries];
            this.widths = new int[maxEntries];
            this.heights = new int[maxEntries];
            this.ingredientHashes = new long[maxEntries];
            this.exactKeyLens = new int[maxEntries];
            this.exactKeys = new long[maxEntries][];
            this.values = new Object[maxEntries];
        }

        /** Computes a deterministic 64-bit hash over all elements of {@code keys}. */
        public static long hashIngredients(long[] keys) {
            if (keys == null) {
                return hashIngredients(EMPTY_LONGS, 0, 0);
            }
            return hashIngredients(keys, 0, keys.length);
        }

        /** Computes a deterministic 64-bit hash over {@code keys[offset .. offset + length)}. */
        public static long hashIngredients(long[] keys, int offset, int length) {
            if (length < 0 || offset < 0 || (length > 0 && (keys == null || offset > keys.length - length))) {
                throw new IndexOutOfBoundsException("offset=" + offset + ", length=" + length);
            }
            long h = mix64(HASH_SEED ^ (length & 0xFFFFFFFFL));
            for (int i = 0; i < length; i++) {
                h = mix64(h ^ mix64(keys[offset + i] + 0x9E3779B97F4A7C15L * (i + 1L)));
            }
            return mix64(h ^ ((long) length << 32));
        }

        /** Returns the configured maximum entry count. */
        public int capacity() {
            return index.maxEntries;
        }

        /** Returns the number of currently cached entries. */
        public int size() {
            synchronized (lock) {
                return index.size;
            }
        }

        /** Returns total cache hits (including {@link #NO_MATCH}) since construction or {@link #resetStats()}. */
        public long hits() {
            synchronized (lock) {
                return hits;
            }
        }

        /** Returns total cache misses since construction or {@link #resetStats()}. */
        public long misses() {
            synchronized (lock) {
                return misses;
            }
        }

        /** Returns total LRU evictions since construction or {@link #resetStats()}. */
        public long evictions() {
            synchronized (lock) {
                return evictions;
            }
        }

        /**
         * Returns the monotonic generation incremented by {@link #onResourceReload()},
         * {@link #onDatapackReload()}, {@link #clear()}, disabling the cache, replacing an
         * existing entry's cached value with a different value, and evicting an entry.
         */
        public long reloadGeneration() {
            synchronized (lock) {
                return reloadGeneration;
            }
        }

        boolean isEnabledUnlocked() {
            return enabled;
        }

        long reloadGenerationUnlocked() {
            return reloadGeneration;
        }

        Object currentOwnerManagerUnlocked() {
            return hasOwnerManager && ownerManager != null ? ownerManager.get() : null;
        }

        void syncRecipeManagerUnlocked(Object recipeManager) {
            if (hasOwnerManager) {
                Object prev = ownerManager != null ? ownerManager.get() : null;
                if (prev == recipeManager) {
                    return;
                }
                clearUnlocked();
            }
            if (enabled) {
                ownerManager = new WeakReference<Object>(recipeManager);
                hasOwnerManager = true;
            }
        }

        void setEnabled(boolean value) {
            synchronized (lock) {
                this.enabled = value;
                if (!value) {
                    clearUnlocked();
                }
            }
        }

        /**
         * Looks up a cached recipe for {@code exactKey[0 .. exactKeyLen)} with zero allocation.
         * Returns {@code null} on miss, {@link #NO_MATCH} on cached negative match, or the recipe.
         */
        public Object get(
            int recipeTypeId,
            int width,
            int height,
            long ingredientKeyHash,
            long[] exactKey,
            int exactKeyLen
        ) {
            return get(recipeTypeId, width, height, ingredientKeyHash, exactKey, 0, exactKeyLen);
        }

        /**
         * Looks up a cached recipe for {@code exactKey[exactKeyOffset .. exactKeyOffset + exactKeyLen)}
         * with zero allocation. Invalid dimensions or array slices fail open to {@code null} (miss).
         */
        public Object get(
            int recipeTypeId,
            int width,
            int height,
            long ingredientKeyHash,
            long[] exactKey,
            int exactKeyOffset,
            int exactKeyLen
        ) {
            synchronized (lock) {
                return getUnlocked(
                    recipeTypeId, width, height, ingredientKeyHash, exactKey, exactKeyOffset, exactKeyLen
                );
            }
        }

        Object getUnlocked(
            int recipeTypeId,
            int width,
            int height,
            long ingredientKeyHash,
            long[] exactKey,
            int exactKeyOffset,
            int exactKeyLen
        ) {
            if (!enabled || !isValidKey(width, height, exactKey, exactKeyOffset, exactKeyLen)) {
                misses++;
                return null;
            }
            int hash = hashRecipeKey(recipeTypeId, width, height, ingredientKeyHash, exactKeyLen);
            int slot = index.firstSlot(hash);
            while (true) {
                int e = index.entryAt(slot);
                if (e == EMPTY) {
                    misses++;
                    return null;
                }
                if (matchesUnlocked(
                    e, recipeTypeId, width, height, ingredientKeyHash, exactKey, exactKeyOffset, exactKeyLen
                )) {
                    index.moveToHead(e);
                    hits++;
                    return values[e];
                }
                slot = index.nextSlot(slot);
            }
        }

        /**
         * Inserts or updates a cached recipe for {@code exactKey[0 .. exactKeyLen)}. Passing
         * {@code null} or {@link #NO_MATCH} caches the negative-match sentinel {@link #NO_MATCH}.
         */
        public boolean put(
            int recipeTypeId,
            int width,
            int height,
            long ingredientKeyHash,
            long[] exactKey,
            int exactKeyLen,
            Object recipeOrNull
        ) {
            return put(recipeTypeId, width, height, ingredientKeyHash, exactKey, 0, exactKeyLen, recipeOrNull);
        }

        /**
         * Inserts or updates a cached recipe for
         * {@code exactKey[exactKeyOffset .. exactKeyOffset + exactKeyLen)}. Defensively copies the
         * key slice on insert so callers may reuse scratch arrays safely. Returns {@code false} if
         * disabled or if the key dimensions/slice are invalid.
         */
        public boolean put(
            int recipeTypeId,
            int width,
            int height,
            long ingredientKeyHash,
            long[] exactKey,
            int exactKeyOffset,
            int exactKeyLen,
            Object recipeOrNull
        ) {
            return putInternal(
                recipeTypeId, width, height, ingredientKeyHash, exactKey, exactKeyOffset, exactKeyLen,
                recipeOrNull, false, 0L
            );
        }

        /**
         * Inserts or updates a cached recipe for {@code exactKey[0 .. exactKeyLen)} only if
         * {@link #reloadGeneration()} still equals {@code expectedGeneration} under the cache lock.
         */
        public boolean putIfGeneration(
            int recipeTypeId,
            int width,
            int height,
            long ingredientKeyHash,
            long[] exactKey,
            int exactKeyLen,
            Object recipeOrNull,
            long expectedGeneration
        ) {
            return putIfGeneration(
                recipeTypeId, width, height, ingredientKeyHash, exactKey, 0, exactKeyLen,
                recipeOrNull, expectedGeneration
            );
        }

        /**
         * Inserts or updates a cached recipe for
         * {@code exactKey[exactKeyOffset .. exactKeyOffset + exactKeyLen)} only if
         * {@link #reloadGeneration()} still equals {@code expectedGeneration} under the cache lock.
         * Returns {@code false} if disabled, invalid, or rejected due to a concurrent reload/clear.
         */
        public boolean putIfGeneration(
            int recipeTypeId,
            int width,
            int height,
            long ingredientKeyHash,
            long[] exactKey,
            int exactKeyOffset,
            int exactKeyLen,
            Object recipeOrNull,
            long expectedGeneration
        ) {
            return putInternal(
                recipeTypeId, width, height, ingredientKeyHash, exactKey, exactKeyOffset, exactKeyLen,
                recipeOrNull, true, expectedGeneration
            );
        }

        boolean putIfGenerationAndManager(
            Object recipeManager,
            int recipeTypeId,
            int width,
            int height,
            long ingredientKeyHash,
            long[] exactKey,
            int exactKeyOffset,
            int exactKeyLen,
            Object recipeOrNull,
            long expectedGeneration
        ) {
            if (!isValidKey(width, height, exactKey, exactKeyOffset, exactKeyLen)) {
                return false;
            }
            Object stored = recipeOrNull == null ? NO_MATCH : recipeOrNull;
            synchronized (lock) {
                if (!enabled || reloadGeneration != expectedGeneration) {
                    return false;
                }
                if (!hasOwnerManager || ownerManager == null || ownerManager.get() != recipeManager) {
                    return false;
                }
                return putUnlocked(
                    recipeTypeId, width, height, ingredientKeyHash, exactKey, exactKeyOffset, exactKeyLen, stored
                );
            }
        }

        private boolean putInternal(
            int recipeTypeId,
            int width,
            int height,
            long ingredientKeyHash,
            long[] exactKey,
            int exactKeyOffset,
            int exactKeyLen,
            Object recipeOrNull,
            boolean checkGeneration,
            long expectedGeneration
        ) {
            if (!isValidKey(width, height, exactKey, exactKeyOffset, exactKeyLen)) {
                return false;
            }
            Object stored = recipeOrNull == null ? NO_MATCH : recipeOrNull;
            synchronized (lock) {
                if (!enabled || (checkGeneration && reloadGeneration != expectedGeneration)) {
                    return false;
                }
                return putUnlocked(
                    recipeTypeId, width, height, ingredientKeyHash, exactKey, exactKeyOffset, exactKeyLen, stored
                );
            }
        }

        private boolean putUnlocked(
            int recipeTypeId,
            int width,
            int height,
            long ingredientKeyHash,
            long[] exactKey,
            int exactKeyOffset,
            int exactKeyLen,
            Object stored
        ) {
            int hash = hashRecipeKey(recipeTypeId, width, height, ingredientKeyHash, exactKeyLen);
            int slot = index.firstSlot(hash);
            while (true) {
                int e = index.entryAt(slot);
                if (e == EMPTY) {
                    break;
                }
                if (matchesUnlocked(
                    e, recipeTypeId, width, height, ingredientKeyHash, exactKey, exactKeyOffset, exactKeyLen
                )) {
                    if (values[e] != stored) {
                        values[e] = stored;
                        reloadGeneration++;
                    }
                    index.moveToHead(e);
                    return true;
                }
                slot = index.nextSlot(slot);
            }
            long[] copiedKey;
            if (exactKeyLen == 0) {
                copiedKey = EMPTY_LONGS;
            } else {
                copiedKey = new long[exactKeyLen];
                System.arraycopy(exactKey, exactKeyOffset, copiedKey, 0, exactKeyLen);
            }
            if (index.size == index.maxEntries) {
                int victim = index.lruTail;
                exactKeys[victim] = null;
                values[victim] = null;
                index.remove(victim);
                evictions++;
                reloadGeneration++;
                slot = index.findEmptySlot(hash);
            }
            int e = index.allocSlot();
            recipeTypeIds[e] = recipeTypeId;
            widths[e] = width;
            heights[e] = height;
            ingredientHashes[e] = ingredientKeyHash;
            exactKeyLens[e] = exactKeyLen;
            exactKeys[e] = copiedKey;
            values[e] = stored;
            index.insert(e, slot, hash);
            return true;
        }

        /** Clears all cached recipes and releases object references on resource reload. */
        public void onResourceReload() {
            clear();
        }

        /** Clears all cached recipes and releases object references on datapack reload. */
        public void onDatapackReload() {
            clear();
        }

        /** Clears all cached recipes and releases all stored key arrays and recipe references. */
        public void clear() {
            synchronized (lock) {
                clearUnlocked();
            }
        }

        /** Resets hit, miss, and eviction counters without clearing cached entries. */
        public void resetStats() {
            synchronized (lock) {
                hits = 0L;
                misses = 0L;
                evictions = 0L;
            }
        }

        private void clearUnlocked() {
            reloadGeneration++;
            ownerManager = null;
            hasOwnerManager = false;
            for (int e = index.lruHead; e != EMPTY; e = index.lruNext[e]) {
                exactKeys[e] = null;
                values[e] = null;
            }
            index.clear();
        }

        private boolean matchesUnlocked(
            int e,
            int recipeTypeId,
            int width,
            int height,
            long ingredientKeyHash,
            long[] exactKey,
            int exactKeyOffset,
            int exactKeyLen
        ) {
            if (recipeTypeIds[e] != recipeTypeId
                || widths[e] != width
                || heights[e] != height
                || ingredientHashes[e] != ingredientKeyHash
                || exactKeyLens[e] != exactKeyLen) {
                return false;
            }
            long[] stored = exactKeys[e];
            for (int i = 0; i < exactKeyLen; i++) {
                if (stored[i] != exactKey[exactKeyOffset + i]) {
                    return false;
                }
            }
            return true;
        }

        private static boolean isValidKey(
            int width,
            int height,
            long[] exactKey,
            int exactKeyOffset,
            int exactKeyLen
        ) {
            if (width < 0 || height < 0 || exactKeyLen < 0 || exactKeyOffset < 0) {
                return false;
            }
            if (exactKeyLen == 0) {
                return exactKey == null || exactKeyOffset <= exactKey.length;
            }
            return exactKey != null && exactKeyOffset <= exactKey.length - exactKeyLen;
        }

        private static int hashRecipeKey(
            int recipeTypeId,
            int width,
            int height,
            long ingredientKeyHash,
            int exactKeyLen
        ) {
            long a = mix64(((long) recipeTypeId << 32) ^ (width & 0xFFFFFFFFL));
            long b = mix64(((long) height << 32) ^ (exactKeyLen & 0xFFFFFFFFL));
            return fold64(a ^ mix64(b ^ 0x9E3779B97F4A7C15L) ^ mix64(ingredientKeyHash));
        }
    }

    // -------------------------------------------------------------------------
    // 3. GoalCooldownTable
    // -------------------------------------------------------------------------

    /**
     * Bounded primitive open-addressed table keyed by {@code (entityId, sensorOrGoalId)} storing
     * {@code nextEligibleTick} with zero per-tick allocations.
     *
     * <p>Fails open ({@code true} = run goal) when an entry is absent, evicted, expired
     * ({@code currentTick >= nextEligibleTick}), or disabled. Negative cooldowns are rejected
     * (returning {@code false} and removing any prior entry). Tick addition saturates at
     * {@link Long#MAX_VALUE} instead of wrapping negative; if {@code currentTick} is already
     * {@link Long#MAX_VALUE}, cooldown arming returns {@code false} so the goal never stalls.
     */
    public static final class GoalCooldownTable {
        /** Default maximum tracked cooldown entries (16,384). */
        public static final int DEFAULT_MAX_ENTRIES = 16_384;
        /** Sentinel returned by {@link #nextEligibleTick(int, int)} when no cooldown is stored. */
        public static final long NO_COOLDOWN = Long.MIN_VALUE;

        final Object lock = new Object();
        private final IntrusiveLruIndex index;
        private final int[] entityIds;
        private final int[] goalIds;
        private final long[] nextEligibleTicks;
        private final long[] lastObservedTicks;

        private boolean enabled = true;
        long skips;
        long runs;
        long evictions;

        /** Creates a cooldown table with {@link #DEFAULT_MAX_ENTRIES}. */
        public GoalCooldownTable() {
            this(DEFAULT_MAX_ENTRIES);
        }

        /** Creates a cooldown table with an explicit entry cap ({@code 1..MAX_TABLE_ENTRIES}). */
        public GoalCooldownTable(int maxEntries) {
            validateMaxEntries("goalMaxEntries", maxEntries);
            this.index = new IntrusiveLruIndex(maxEntries);
            this.entityIds = new int[maxEntries];
            this.goalIds = new int[maxEntries];
            this.nextEligibleTicks = new long[maxEntries];
            this.lastObservedTicks = new long[maxEntries];
        }

        /**
         * Adds a non-negative {@code cooldownTicks} offset to {@code currentTick}, saturating at
         * {@link Long#MAX_VALUE} on overflow.
         *
         * @throws IllegalArgumentException if {@code cooldownTicks < 0}
         */
        public static long saturatingAddTick(long currentTick, long cooldownTicks) {
            if (cooldownTicks < 0L) {
                throw new IllegalArgumentException("cooldownTicks must be >= 0, got " + cooldownTicks);
            }
            if (currentTick > Long.MAX_VALUE - cooldownTicks) {
                return Long.MAX_VALUE;
            }
            return currentTick + cooldownTicks;
        }

        /** Returns the configured maximum entry count. */
        public int capacity() {
            return index.maxEntries;
        }

        /** Returns the number of active stored cooldown entries. */
        public int size() {
            synchronized (lock) {
                return index.size;
            }
        }

        /** Returns total skipped goal evaluations since construction or {@link #resetStats()}. */
        public long skips() {
            synchronized (lock) {
                return skips;
            }
        }

        /** Returns total allowed goal evaluations since construction or {@link #resetStats()}. */
        public long runs() {
            synchronized (lock) {
                return runs;
            }
        }

        /** Returns total LRU evictions since construction or {@link #resetStats()}. */
        public long evictions() {
            synchronized (lock) {
                return evictions;
            }
        }

        void setEnabled(boolean value) {
            synchronized (lock) {
                this.enabled = value;
                if (!value) {
                    index.clear();
                }
            }
        }

        /**
         * Returns the stored {@code nextEligibleTick} for {@code (entityId, sensorOrGoalId)}, or
         * {@link #NO_COOLDOWN} if absent or disabled.
         */
        public long nextEligibleTick(int entityId, int sensorOrGoalId) {
            synchronized (lock) {
                if (!enabled) {
                    return NO_COOLDOWN;
                }
                int e = findUnlocked(entityId, sensorOrGoalId, hashPair(entityId, sensorOrGoalId));
                return e == EMPTY ? NO_COOLDOWN : nextEligibleTicks[e];
            }
        }

        /**
         * Returns {@code true} if the goal or sensor should execute at {@code currentTick} (absent,
         * evicted, disabled, or {@code currentTick >= nextEligibleTick}), or {@code false} if still
         * on cooldown. Zero heap allocations.
         */
        public boolean shouldRunGoal(int entityId, int sensorOrGoalId, long currentTick) {
            synchronized (lock) {
                if (!enabled) {
                    runs++;
                    return true;
                }
                int e = findUnlocked(entityId, sensorOrGoalId, hashPair(entityId, sensorOrGoalId));
                if (e == EMPTY) {
                    runs++;
                    return true;
                }
                if (currentTick < lastObservedTicks[e] || currentTick >= nextEligibleTicks[e]) {
                    index.remove(e);
                    runs++;
                    return true;
                }
                lastObservedTicks[e] = currentTick;
                index.moveToHead(e);
                skips++;
                return false;
            }
        }

        /**
         * Arms a cooldown of {@code cooldownTicks} starting at {@code currentTick} using
         * {@link Long#MAX_VALUE} saturating arithmetic.
         *
         * <p>Rejects negative cooldowns ({@code cooldownTicks < 0}) by clearing any existing entry
         * and returning {@code false}. Rejects arming when {@code currentTick == Long.MAX_VALUE}
         * (returning {@code false}) so the goal remains eligible instead of stalling. A zero
         * cooldown clears any existing entry and returns {@code true}.
         */
        public boolean setCooldown(
            int entityId,
            int sensorOrGoalId,
            long currentTick,
            long cooldownTicks
        ) {
            synchronized (lock) {
                return setCooldownUnlocked(entityId, sensorOrGoalId, currentTick, cooldownTicks);
            }
        }

        /**
         * Atomically checks {@link #shouldRunGoal(int, int, long)} and, when eligible and
         * {@code cooldownTicks > 0}, arms the next cooldown in a single lock acquisition.
         */
        public boolean tryStartGoal(
            int entityId,
            int sensorOrGoalId,
            long currentTick,
            long cooldownTicks
        ) {
            synchronized (lock) {
                if (!enabled) {
                    runs++;
                    return true;
                }
                int e = findUnlocked(entityId, sensorOrGoalId, hashPair(entityId, sensorOrGoalId));
                if (e != EMPTY) {
                    if (currentTick >= lastObservedTicks[e] && currentTick < nextEligibleTicks[e]) {
                        lastObservedTicks[e] = currentTick;
                        index.moveToHead(e);
                        skips++;
                        return false;
                    }
                    index.remove(e);
                }
                runs++;
                if (cooldownTicks > 0L) {
                    setCooldownUnlocked(entityId, sensorOrGoalId, currentTick, cooldownTicks);
                }
                return true;
            }
        }

        /** Removes every cooldown entry belonging to {@code entityId} and returns the count removed. */
        public int onEntityRemoved(int entityId) {
            synchronized (lock) {
                int removed = 0;
                for (int e = index.lruHead; e != EMPTY; ) {
                    int next = index.lruNext[e];
                    if (entityIds[e] == entityId) {
                        index.remove(e);
                        removed++;
                    }
                    e = next;
                }
                return removed;
            }
        }

        /** Clears all cooldown entries on world unload without resetting telemetry counters. */
        public void onWorldUnload() {
            clear();
        }

        /** Clears all cooldown entries without resetting telemetry counters. */
        public void clear() {
            synchronized (lock) {
                index.clear();
            }
        }

        /** Resets telemetry counters to zero without clearing stored entries. */
        public void resetStats() {
            synchronized (lock) {
                skips = 0L;
                runs = 0L;
                evictions = 0L;
            }
        }

        private boolean setCooldownUnlocked(
            int entityId,
            int sensorOrGoalId,
            long currentTick,
            long cooldownTicks
        ) {
            if (!enabled) {
                return false;
            }
            int hash = hashPair(entityId, sensorOrGoalId);
            if (cooldownTicks < 0L) {
                removeUnlocked(entityId, sensorOrGoalId, hash);
                return false;
            }
            if (cooldownTicks == 0L) {
                removeUnlocked(entityId, sensorOrGoalId, hash);
                return true;
            }
            long nextEligible = currentTick > Long.MAX_VALUE - cooldownTicks
                ? Long.MAX_VALUE
                : currentTick + cooldownTicks;
            if (nextEligible <= currentTick) {
                // currentTick is already Long.MAX_VALUE; reject so the goal never stalls forever.
                removeUnlocked(entityId, sensorOrGoalId, hash);
                return false;
            }
            int slot = index.firstSlot(hash);
            while (true) {
                int e = index.entryAt(slot);
                if (e == EMPTY) {
                    break;
                }
                if (entityIds[e] == entityId && goalIds[e] == sensorOrGoalId) {
                    nextEligibleTicks[e] = nextEligible;
                    lastObservedTicks[e] = currentTick;
                    index.moveToHead(e);
                    return true;
                }
                slot = index.nextSlot(slot);
            }
            if (index.size == index.maxEntries) {
                index.evictLru();
                evictions++;
                slot = index.findEmptySlot(hash);
            }
            int e = index.allocSlot();
            entityIds[e] = entityId;
            goalIds[e] = sensorOrGoalId;
            nextEligibleTicks[e] = nextEligible;
            lastObservedTicks[e] = currentTick;
            index.insert(e, slot, hash);
            return true;
        }

        private int findUnlocked(int entityId, int sensorOrGoalId, int hash) {
            int slot = index.firstSlot(hash);
            while (true) {
                int e = index.entryAt(slot);
                if (e == EMPTY) {
                    return EMPTY;
                }
                if (entityIds[e] == entityId && goalIds[e] == sensorOrGoalId) {
                    return e;
                }
                slot = index.nextSlot(slot);
            }
        }

        private void removeUnlocked(int entityId, int sensorOrGoalId, int hash) {
            int e = findUnlocked(entityId, sensorOrGoalId, hash);
            if (e != EMPTY) {
                index.remove(e);
            }
        }
    }

    // -------------------------------------------------------------------------
    // 4. EntitySectionBucket
    // -------------------------------------------------------------------------

    /**
     * Compact primitive spatial index mapping {@code (dim, sx, sy, sz)} to dense {@code int[]}
     * entity ID arrays and a monotonic generation counter.
     *
     * <p>{@link #sectionEntityCount(int, int, int, int)} returns {@code 0} strictly for tracked
     * empty sections and {@link #UNKNOWN_SECTION_COUNT} ({@code -1}) whenever a section is unknown,
     * evicted, unloaded, or disabled so callers fail open. {@link #sectionGeneration(int, int, int, int)}
     * returns {@link #UNKNOWN_SECTION_GENERATION} ({@code 0L}) when unknown and a non-zero
     * monotonic generation when tracked (never reusing an earlier generation after unload/re-track).
     */
    public static final class EntitySectionBucket {
        /** Default maximum tracked sections (16,384). */
        public static final int DEFAULT_MAX_SECTIONS = 16_384;
        /** Sentinel returned by {@link #sectionEntityCount(int, int, int, int)} for unknown sections. */
        public static final int UNKNOWN_SECTION_COUNT = -1;
        /** Sentinel returned by {@link #sectionGeneration(int, int, int, int)} for unknown sections. */
        public static final long UNKNOWN_SECTION_GENERATION = 0L;

        private static final int INITIAL_BUCKET_CAP = 8;
        private static final int SHRINK_THRESHOLD = 64;

        final Object lock = new Object();
        private final IntrusiveLruIndex index;
        private final int[] dims;
        private final int[] sxs;
        private final int[] sys;
        private final int[] szs;
        private final int[] counts;
        private final long[] generations;
        private final int[][] entityArrays;

        private long nextGeneration = 1L;
        private boolean enabled = true;
        long evictions;

        /** Creates a bucket index with {@link #DEFAULT_MAX_SECTIONS}. */
        public EntitySectionBucket() {
            this(DEFAULT_MAX_SECTIONS);
        }

        /** Creates a bucket index with an explicit section cap ({@code 1..MAX_TABLE_ENTRIES}). */
        public EntitySectionBucket(int maxSections) {
            validateMaxEntries("entityMaxSections", maxSections);
            this.index = new IntrusiveLruIndex(maxSections);
            this.dims = new int[maxSections];
            this.sxs = new int[maxSections];
            this.sys = new int[maxSections];
            this.szs = new int[maxSections];
            this.counts = new int[maxSections];
            this.generations = new long[maxSections];
            this.entityArrays = new int[maxSections][];
        }

        /** Returns the configured maximum tracked section count. */
        public int capacity() {
            return index.maxEntries;
        }

        /** Returns the number of currently tracked sections (including tracked empty sections). */
        public int size() {
            synchronized (lock) {
                return index.size;
            }
        }

        /** Returns total LRU evictions since construction or {@link #resetStats()}. */
        public long evictions() {
            synchronized (lock) {
                return evictions;
            }
        }

        void setEnabled(boolean value) {
            synchronized (lock) {
                this.enabled = value;
                if (!value) {
                    clearUnlocked();
                }
            }
        }

        /**
         * Explicitly registers a confirmed-empty tracked section (for example after loading a chunk
         * with no entities in that section), or promotes an unknown-membership entry to confirmed
         * empty. Returns {@code true} if newly tracked (or promoted from unknown), {@code false} if
         * membership was already tracked or disabled.
         */
        public boolean markSectionTracked(int dim, int sx, int sy, int sz) {
            synchronized (lock) {
                if (!enabled) {
                    return false;
                }
                int hash = hashCoord4(dim, sx, sy, sz);
                int e = findUnlocked(dim, sx, sy, sz, hash);
                if (e != EMPTY) {
                    if (counts[e] == UNKNOWN_SECTION_COUNT) {
                        counts[e] = 0;
                        entityArrays[e] = EMPTY_INTS;
                        generations[e] = nextGenUnlocked();
                        index.moveToHead(e);
                        return true;
                    }
                    index.moveToHead(e);
                    return false;
                }
                createSectionUnlocked(dim, sx, sy, sz, hash, 0);
                return true;
            }
        }

        /**
         * Replaces section {@code (dim, sx, sy, sz)} with a complete snapshot of {@code entityIds}
         * (deduplicated; {@code null} or empty marks the section tracked and empty) and bumps its
         * generation counter.
         */
        public void setSectionSnapshot(int dim, int sx, int sy, int sz, int[] entityIds) {
            if (entityIds == null) {
                setSectionSnapshot(dim, sx, sy, sz, EMPTY_INTS, 0, 0);
                return;
            }
            setSectionSnapshot(dim, sx, sy, sz, entityIds, 0, entityIds.length);
        }

        /**
         * Replaces section {@code (dim, sx, sy, sz)} with a complete deduplicated snapshot of
         * {@code entityIds[0 .. length)} and bumps its generation counter.
         */
        public void setSectionSnapshot(int dim, int sx, int sy, int sz, int[] entityIds, int length) {
            setSectionSnapshot(dim, sx, sy, sz, entityIds, 0, length);
        }

        /**
         * Replaces section {@code (dim, sx, sy, sz)} with a complete deduplicated snapshot of
         * {@code entityIds[offset .. offset + length)} and bumps its generation counter.
         */
        public void setSectionSnapshot(
            int dim,
            int sx,
            int sy,
            int sz,
            int[] entityIds,
            int offset,
            int length
        ) {
            if (length < 0 || offset < 0 || (length > 0 && (entityIds == null || offset > entityIds.length - length))) {
                throw new IndexOutOfBoundsException("offset=" + offset + ", length=" + length);
            }
            int[] uniqueIds;
            int uniqueCount;
            if (length == 0) {
                uniqueIds = EMPTY_INTS;
                uniqueCount = 0;
            } else {
                int[] copy = Arrays.copyOfRange(entityIds, offset, offset + length);
                Arrays.sort(copy);
                int w = 1;
                for (int r = 1; r < copy.length; r++) {
                    if (copy[r] != copy[w - 1]) {
                        copy[w++] = copy[r];
                    }
                }
                uniqueIds = w == copy.length ? copy : Arrays.copyOf(copy, w);
                uniqueCount = w;
            }
            synchronized (lock) {
                if (!enabled) {
                    return;
                }
                int hash = hashCoord4(dim, sx, sy, sz);
                int e = findUnlocked(dim, sx, sy, sz, hash);
                if (e == EMPTY) {
                    e = createSectionUnlocked(dim, sx, sy, sz, hash, uniqueCount);
                    entityArrays[e] = uniqueIds;
                } else {
                    counts[e] = uniqueCount;
                    entityArrays[e] = uniqueIds;
                    generations[e] = nextGenUnlocked();
                    index.moveToHead(e);
                }
            }
        }

        /**
         * Adds {@code entityId} to section {@code (dim, sx, sy, sz)} and bumps its generation
         * counter. When the section is untracked or evicted, records an unknown-membership entry
         * ({@link #UNKNOWN_SECTION_COUNT}) so {@link #pickupEpoch} advances without silently
         * promoting membership to tracked, and returns {@code false}. Duplicate adds in a tracked
         * section are ignored and return {@code false}.
         */
        public boolean addEntity(int dim, int sx, int sy, int sz, int entityId) {
            synchronized (lock) {
                if (!enabled) {
                    return false;
                }
                return addEntityUnlocked(dim, sx, sy, sz, entityId);
            }
        }

        /**
         * Removes {@code entityId} from section {@code (dim, sx, sy, sz)} and bumps its generation
         * counter. Keeps a tracked section at count {@code 0} when the last entity leaves. When
         * the section is untracked or evicted, keeps membership as {@link #UNKNOWN_SECTION_COUNT}
         * while advancing {@link #pickupEpoch}, and returns {@code false}.
         */
        public boolean removeEntity(int dim, int sx, int sy, int sz, int entityId) {
            synchronized (lock) {
                if (!enabled) {
                    return false;
                }
                return removeEntityUnlocked(dim, sx, sy, sz, entityId);
            }
        }

        /** Moves {@code entityId} within the same dimension between section coordinates. */
        public boolean moveEntity(
            int dim,
            int fromSx,
            int fromSy,
            int fromSz,
            int toSx,
            int toSy,
            int toSz,
            int entityId
        ) {
            return moveEntity(dim, fromSx, fromSy, fromSz, dim, toSx, toSy, toSz, entityId);
        }

        /**
         * Moves {@code entityId} from {@code (fromDim, fromSx, fromSy, fromSz)} to
         * {@code (toDim, toSx, toSy, toSz)}. When source and destination are identical, bumps the
         * section generation so overlapping pickup-AABB checks wake up.
         */
        public boolean moveEntity(
            int fromDim,
            int fromSx,
            int fromSy,
            int fromSz,
            int toDim,
            int toSx,
            int toSy,
            int toSz,
            int entityId
        ) {
            synchronized (lock) {
                if (!enabled) {
                    return false;
                }
                if (fromDim == toDim && fromSx == toSx && fromSy == toSy && fromSz == toSz) {
                    int hash = hashCoord4(fromDim, fromSx, fromSy, fromSz);
                    int e = findUnlocked(fromDim, fromSx, fromSy, fromSz, hash);
                    if (e == EMPTY) {
                        createSectionUnlocked(fromDim, fromSx, fromSy, fromSz, hash, UNKNOWN_SECTION_COUNT);
                        return true;
                    }
                    if (counts[e] == UNKNOWN_SECTION_COUNT) {
                        generations[e] = nextGenUnlocked();
                        index.moveToHead(e);
                        return true;
                    }
                    if (indexOf(entityArrays[e], counts[e], entityId) < 0) {
                        appendEntityUnlocked(e, entityId);
                    }
                    generations[e] = nextGenUnlocked();
                    index.moveToHead(e);
                    return true;
                }
                removeEntityUnlocked(fromDim, fromSx, fromSy, fromSz, entityId);
                addEntityUnlocked(toDim, toSx, toSy, toSz, entityId);
                return true;
            }
        }

        /**
         * Returns the monotonic generation counter for {@code (dim, sx, sy, sz)}, or
         * {@link #UNKNOWN_SECTION_GENERATION} ({@code 0L}) if the section is unknown or disabled.
         */
        public long sectionGeneration(int dim, int sx, int sy, int sz) {
            synchronized (lock) {
                if (!enabled) {
                    return UNKNOWN_SECTION_GENERATION;
                }
                int e = findUnlocked(dim, sx, sy, sz, hashCoord4(dim, sx, sy, sz));
                if (e == EMPTY) {
                    return UNKNOWN_SECTION_GENERATION;
                }
                index.moveToHead(e);
                return generations[e];
            }
        }

        /**
         * Returns the entity count in {@code (dim, sx, sy, sz)}: {@code 0} only for tracked empty
         * sections, {@code > 0} for tracked populated sections, and {@link #UNKNOWN_SECTION_COUNT}
         * ({@code -1}) when unknown, evicted, unloaded, or disabled.
         */
        public int sectionEntityCount(int dim, int sx, int sy, int sz) {
            synchronized (lock) {
                if (!enabled) {
                    return UNKNOWN_SECTION_COUNT;
                }
                int e = findUnlocked(dim, sx, sy, sz, hashCoord4(dim, sx, sy, sz));
                if (e == EMPTY) {
                    return UNKNOWN_SECTION_COUNT;
                }
                index.moveToHead(e);
                return counts[e];
            }
        }

        /**
         * Returns {@code false} only when {@code (dim, sx, sy, sz)} is tracked and empty; returns
         * {@code true} otherwise (fail open for unknown or disabled sections).
         */
        public boolean hasAnyEntity(int dim, int sx, int sy, int sz) {
            return sectionEntityCount(dim, sx, sy, sz) != 0;
        }

        /**
         * Copies up to {@code out.length} entity IDs from {@code (dim, sx, sy, sz)} into
         * {@code out} with zero allocation and returns the total entity count, or
         * {@link #UNKNOWN_SECTION_COUNT} ({@code -1}) if unknown or disabled.
         */
        public int copyEntities(int dim, int sx, int sy, int sz, int[] out) {
            synchronized (lock) {
                if (!enabled) {
                    return UNKNOWN_SECTION_COUNT;
                }
                int e = findUnlocked(dim, sx, sy, sz, hashCoord4(dim, sx, sy, sz));
                if (e == EMPTY) {
                    return UNKNOWN_SECTION_COUNT;
                }
                index.moveToHead(e);
                int cnt = counts[e];
                if (out != null && cnt > 0) {
                    int n = Math.min(cnt, out.length);
                    System.arraycopy(entityArrays[e], 0, out, 0, n);
                }
                return cnt;
            }
        }

        /**
         * Atomically reads a combined non-zero generation epoch covering the hopper's vertical
         * pickup column ({@code y} and {@code y + 1}), returning {@link #UNKNOWN_SECTION_GENERATION}
         * ({@code 0L}) if either intersecting section is untracked or disabled.
         */
        public long pickupEpoch(int dim, int x, int y, int z) {
            int sx = x >> 4;
            int sy = y >> 4;
            int sz = z >> 4;
            synchronized (lock) {
                if (!enabled) {
                    return UNKNOWN_SECTION_GENERATION;
                }
                int e0 = findUnlocked(dim, sx, sy, sz, hashCoord4(dim, sx, sy, sz));
                if (e0 == EMPTY) {
                    return UNKNOWN_SECTION_GENERATION;
                }
                long g0 = generations[e0];
                index.moveToHead(e0);
                if (y < Integer.MAX_VALUE) {
                    int syAbove = (y + 1) >> 4;
                    if (syAbove != sy) {
                        int e1 = findUnlocked(dim, sx, syAbove, sz, hashCoord4(dim, sx, syAbove, sz));
                        if (e1 == EMPTY) {
                            return UNKNOWN_SECTION_GENERATION;
                        }
                        long g1 = generations[e1];
                        index.moveToHead(e1);
                        long combined = mix64(g0) ^ mix64(g1 ^ 0x9E3779B97F4A7C15L);
                        return combined == UNKNOWN_SECTION_GENERATION ? 1L : combined;
                    }
                }
                return g0;
            }
        }

        /** Removes all tracked sections in chunk column {@code (dim, cx, cz)}. */
        public int onChunkUnload(int dim, int cx, int cz) {
            synchronized (lock) {
                int removed = 0;
                for (int e = index.lruHead; e != EMPTY; ) {
                    int next = index.lruNext[e];
                    if (dims[e] == dim && sxs[e] == cx && szs[e] == cz) {
                        entityArrays[e] = null;
                        counts[e] = 0;
                        generations[e] = UNKNOWN_SECTION_GENERATION;
                        index.remove(e);
                        removed++;
                    }
                    e = next;
                }
                return removed;
            }
        }

        /** Removes all tracked sections in dimension {@code dim}. */
        public int onWorldUnload(int dim) {
            synchronized (lock) {
                int removed = 0;
                for (int e = index.lruHead; e != EMPTY; ) {
                    int next = index.lruNext[e];
                    if (dims[e] == dim) {
                        entityArrays[e] = null;
                        counts[e] = 0;
                        generations[e] = UNKNOWN_SECTION_GENERATION;
                        index.remove(e);
                        removed++;
                    }
                    e = next;
                }
                return removed;
            }
        }

        /** Removes all tracked sections across every dimension. */
        public void onWorldUnload() {
            clear();
        }

        /** Clears all tracked sections and releases all entity ID arrays. */
        public void clear() {
            synchronized (lock) {
                clearUnlocked();
            }
        }

        /** Resets the eviction counter without clearing tracked sections. */
        public void resetStats() {
            synchronized (lock) {
                evictions = 0L;
            }
        }

        private void clearUnlocked() {
            for (int e = index.lruHead; e != EMPTY; e = index.lruNext[e]) {
                entityArrays[e] = null;
                counts[e] = 0;
                generations[e] = UNKNOWN_SECTION_GENERATION;
            }
            index.clear();
        }

        private boolean addEntityUnlocked(int dim, int sx, int sy, int sz, int entityId) {
            int hash = hashCoord4(dim, sx, sy, sz);
            int e = findUnlocked(dim, sx, sy, sz, hash);
            if (e == EMPTY) {
                createSectionUnlocked(dim, sx, sy, sz, hash, UNKNOWN_SECTION_COUNT);
                return false;
            }
            int cnt = counts[e];
            if (cnt == UNKNOWN_SECTION_COUNT) {
                generations[e] = nextGenUnlocked();
                index.moveToHead(e);
                return false;
            }
            if (indexOf(entityArrays[e], cnt, entityId) >= 0) {
                index.moveToHead(e);
                return false;
            }
            index.moveToHead(e);
            appendEntityUnlocked(e, entityId);
            generations[e] = nextGenUnlocked();
            return true;
        }

        private boolean removeEntityUnlocked(int dim, int sx, int sy, int sz, int entityId) {
            int hash = hashCoord4(dim, sx, sy, sz);
            int e = findUnlocked(dim, sx, sy, sz, hash);
            if (e == EMPTY) {
                createSectionUnlocked(dim, sx, sy, sz, hash, UNKNOWN_SECTION_COUNT);
                return false;
            }
            int cnt = counts[e];
            if (cnt == UNKNOWN_SECTION_COUNT) {
                generations[e] = nextGenUnlocked();
                index.moveToHead(e);
                return false;
            }
            int[] arr = entityArrays[e];
            int pos = indexOf(arr, cnt, entityId);
            if (pos < 0) {
                return false;
            }
            int last = cnt - 1;
            if (pos != last) {
                arr[pos] = arr[last];
            }
            counts[e] = last;
            if (last == 0 && arr.length > INITIAL_BUCKET_CAP) {
                entityArrays[e] = EMPTY_INTS;
            } else if (arr.length >= SHRINK_THRESHOLD && last <= (arr.length >>> 2)) {
                entityArrays[e] = Arrays.copyOf(arr, Math.max(INITIAL_BUCKET_CAP, arr.length >>> 1));
            }
            generations[e] = nextGenUnlocked();
            index.moveToHead(e);
            return true;
        }

        private int createSectionUnlocked(int dim, int sx, int sy, int sz, int hash, int initialCount) {
            if (index.size == index.maxEntries) {
                int victim = index.lruTail;
                entityArrays[victim] = null;
                counts[victim] = 0;
                generations[victim] = UNKNOWN_SECTION_GENERATION;
                index.remove(victim);
                evictions++;
            }
            int slot = index.findEmptySlot(hash);
            int e = index.allocSlot();
            dims[e] = dim;
            sxs[e] = sx;
            sys[e] = sy;
            szs[e] = sz;
            counts[e] = initialCount;
            entityArrays[e] = EMPTY_INTS;
            generations[e] = nextGenUnlocked();
            index.insert(e, slot, hash);
            return e;
        }

        private void appendEntityUnlocked(int e, int entityId) {
            int cnt = counts[e];
            int[] arr = entityArrays[e];
            if (cnt == arr.length) {
                int newCap = arr.length == 0 ? INITIAL_BUCKET_CAP : growCapacity(arr.length);
                arr = Arrays.copyOf(arr, newCap);
                entityArrays[e] = arr;
            }
            arr[cnt] = entityId;
            counts[e] = cnt + 1;
        }

        private int findUnlocked(int dim, int sx, int sy, int sz, int hash) {
            int slot = index.firstSlot(hash);
            while (true) {
                int e = index.entryAt(slot);
                if (e == EMPTY) {
                    return EMPTY;
                }
                if (dims[e] == dim && sxs[e] == sx && sys[e] == sy && szs[e] == sz) {
                    return e;
                }
                slot = index.nextSlot(slot);
            }
        }

        private long nextGenUnlocked() {
            long g = nextGeneration++;
            if (nextGeneration == UNKNOWN_SECTION_GENERATION) {
                nextGeneration = 1L;
            }
            if (g == UNKNOWN_SECTION_GENERATION) {
                g = nextGeneration++;
            }
            return g;
        }

        private static int indexOf(int[] arr, int count, int target) {
            for (int i = 0; i < count; i++) {
                if (arr[i] == target) {
                    return i;
                }
            }
            return -1;
        }

        private static int growCapacity(int current) {
            int doubled = current << 1;
            if (doubled > current) {
                return doubled;
            }
            if (current == Integer.MAX_VALUE - 8) {
                throw new OutOfMemoryError("EntitySectionBucket section array overflow");
            }
            return Integer.MAX_VALUE - 8;
        }
    }

    // -------------------------------------------------------------------------
    // 5. FluidTickTracker
    // -------------------------------------------------------------------------

    /**
     * Compact bounded per-section tracker recording whether a {@code 16x16x16} section has
     * scheduled or pending active fluid ticks.
     *
     * <p>{@link #hasActiveFluidTicks(int, int, int, int)} fails open to {@code true} whenever a
     * section is unknown, evicted, unloaded, or disabled; it returns {@code false} (and increments
     * {@link #sectionSkips()}) only for sections explicitly tracked as quiet.
     */
    public static final class FluidTickTracker {
        /** Default maximum tracked sections (16,384). */
        public static final int DEFAULT_MAX_SECTIONS = 16_384;

        final Object lock = new Object();
        private final IntrusiveLruIndex index;
        private final int[] dims;
        private final int[] sxs;
        private final int[] sys;
        private final int[] szs;
        private final int[] pendingCounts;
        private final long[] activeBits;

        private boolean enabled = true;
        long sectionSkips;
        long evictions;

        /** Creates a fluid tick tracker with {@link #DEFAULT_MAX_SECTIONS}. */
        public FluidTickTracker() {
            this(DEFAULT_MAX_SECTIONS);
        }

        /** Creates a fluid tick tracker with an explicit section cap ({@code 1..MAX_TABLE_ENTRIES}). */
        public FluidTickTracker(int maxSections) {
            validateMaxEntries("fluidMaxSections", maxSections);
            this.index = new IntrusiveLruIndex(maxSections);
            this.dims = new int[maxSections];
            this.sxs = new int[maxSections];
            this.sys = new int[maxSections];
            this.szs = new int[maxSections];
            this.pendingCounts = new int[maxSections];
            this.activeBits = new long[(maxSections + 63) >>> 6];
        }

        /** Returns the configured maximum tracked section count. */
        public int capacity() {
            return index.maxEntries;
        }

        /** Returns the number of currently tracked sections. */
        public int size() {
            synchronized (lock) {
                return index.size;
            }
        }

        /** Returns total quiet-section skips since construction or {@link #resetStats()}. */
        public long sectionSkips() {
            synchronized (lock) {
                return sectionSkips;
            }
        }

        /** Returns total LRU evictions since construction or {@link #resetStats()}. */
        public long evictions() {
            synchronized (lock) {
                return evictions;
            }
        }

        void setEnabled(boolean value) {
            synchronized (lock) {
                this.enabled = value;
                if (!value) {
                    index.clear();
                }
            }
        }

        /** Marks section {@code (dim, sx, sy, sz)} as having at least one active/pending fluid tick. */
        public void markActive(int dim, int sx, int sy, int sz) {
            synchronized (lock) {
                if (!enabled) {
                    return;
                }
                int e = getOrCreateUnlocked(dim, sx, sy, sz);
                if (pendingCounts[e] <= 0) {
                    pendingCounts[e] = 1;
                }
                setActiveBitUnlocked(e, true);
            }
        }

        /** Marks section {@code (dim, sx, sy, sz)} as quiet (zero scheduled/pending fluid ticks). */
        public void markQuiet(int dim, int sx, int sy, int sz) {
            synchronized (lock) {
                if (!enabled) {
                    return;
                }
                int e = getOrCreateUnlocked(dim, sx, sy, sz);
                pendingCounts[e] = 0;
                setActiveBitUnlocked(e, false);
            }
        }

        /**
         * Sets the exact pending fluid-tick count for {@code (dim, sx, sy, sz)}. A negative count
         * removes the section entry so future queries fail open to {@code true}.
         */
        public void setPendingCount(int dim, int sx, int sy, int sz, int count) {
            synchronized (lock) {
                if (!enabled) {
                    return;
                }
                if (count < 0) {
                    invalidateSectionUnlocked(dim, sx, sy, sz);
                    return;
                }
                int e = getOrCreateUnlocked(dim, sx, sy, sz);
                pendingCounts[e] = count;
                setActiveBitUnlocked(e, count > 0);
            }
        }

        /**
         * Returns the tracked pending fluid-tick count for {@code (dim, sx, sy, sz)}, or {@code -1}
         * if the section is unknown, evicted, or disabled.
         */
        public int pendingCount(int dim, int sx, int sy, int sz) {
            synchronized (lock) {
                if (!enabled) {
                    return -1;
                }
                int e = findUnlocked(dim, sx, sy, sz, hashCoord4(dim, sx, sy, sz));
                return e == EMPTY ? -1 : pendingCounts[e];
            }
        }

        /**
         * Returns {@code false} (and increments {@link #sectionSkips()}) only when
         * {@code (dim, sx, sy, sz)} is tracked and quiet. Fails open to {@code true} whenever the
         * section is active, unknown, evicted, unloaded, or disabled. Zero heap allocations.
         */
        public boolean hasActiveFluidTicks(int dim, int sx, int sy, int sz) {
            synchronized (lock) {
                if (!enabled) {
                    return true;
                }
                int e = findUnlocked(dim, sx, sy, sz, hashCoord4(dim, sx, sy, sz));
                if (e == EMPTY) {
                    return true;
                }
                index.moveToHead(e);
                if (!isActiveBitUnlocked(e)) {
                    sectionSkips++;
                    return false;
                }
                return true;
            }
        }

        /** Removes {@code (dim, sx, sy, sz)} from tracking so subsequent queries fail open to {@code true}. */
        public boolean invalidateSection(int dim, int sx, int sy, int sz) {
            synchronized (lock) {
                return invalidateSectionUnlocked(dim, sx, sy, sz);
            }
        }

        /**
         * Invalidates the section containing block {@code (dim, x, y, z)} and any cardinally
         * adjacent section when the block lies on a {@code 16x16x16} section face. Does not insert
         * entries for untracked sections.
         */
        public int invalidateAroundBlock(int dim, int x, int y, int z) {
            synchronized (lock) {
                if (index.size == 0) {
                    return 0;
                }
                int sx = x >> 4;
                int sy = y >> 4;
                int sz = z >> 4;
                int removed = 0;
                if (invalidateSectionUnlocked(dim, sx, sy, sz)) {
                    removed++;
                }
                int lx = x & 15;
                if (lx == 0 && x > Integer.MIN_VALUE && invalidateSectionUnlocked(dim, (x - 1) >> 4, sy, sz)) {
                    removed++;
                } else if (lx == 15 && x < Integer.MAX_VALUE && invalidateSectionUnlocked(dim, (x + 1) >> 4, sy, sz)) {
                    removed++;
                }
                int ly = y & 15;
                if (ly == 0 && y > Integer.MIN_VALUE && invalidateSectionUnlocked(dim, sx, (y - 1) >> 4, sz)) {
                    removed++;
                } else if (ly == 15 && y < Integer.MAX_VALUE && invalidateSectionUnlocked(dim, sx, (y + 1) >> 4, sz)) {
                    removed++;
                }
                int lz = z & 15;
                if (lz == 0 && z > Integer.MIN_VALUE && invalidateSectionUnlocked(dim, sx, sy, (z - 1) >> 4)) {
                    removed++;
                } else if (lz == 15 && z < Integer.MAX_VALUE && invalidateSectionUnlocked(dim, sx, sy, (z + 1) >> 4)) {
                    removed++;
                }
                return removed;
            }
        }

        /** Removes all tracked sections in chunk column {@code (dim, cx, cz)}. */
        public int onChunkUnload(int dim, int cx, int cz) {
            synchronized (lock) {
                int removed = 0;
                for (int e = index.lruHead; e != EMPTY; ) {
                    int next = index.lruNext[e];
                    if (dims[e] == dim && sxs[e] == cx && szs[e] == cz) {
                        index.remove(e);
                        removed++;
                    }
                    e = next;
                }
                return removed;
            }
        }

        /** Removes all tracked sections in dimension {@code dim}. */
        public int onWorldUnload(int dim) {
            synchronized (lock) {
                int removed = 0;
                for (int e = index.lruHead; e != EMPTY; ) {
                    int next = index.lruNext[e];
                    if (dims[e] == dim) {
                        index.remove(e);
                        removed++;
                    }
                    e = next;
                }
                return removed;
            }
        }

        /** Removes all tracked sections across every dimension. */
        public void onWorldUnload() {
            clear();
        }

        /** Clears all tracked sections without resetting telemetry counters. */
        public void clear() {
            synchronized (lock) {
                index.clear();
            }
        }

        /** Resets telemetry counters to zero without clearing tracked sections. */
        public void resetStats() {
            synchronized (lock) {
                sectionSkips = 0L;
                evictions = 0L;
            }
        }

        private int getOrCreateUnlocked(int dim, int sx, int sy, int sz) {
            int hash = hashCoord4(dim, sx, sy, sz);
            int slot = index.firstSlot(hash);
            while (true) {
                int e = index.entryAt(slot);
                if (e == EMPTY) {
                    break;
                }
                if (dims[e] == dim && sxs[e] == sx && sys[e] == sy && szs[e] == sz) {
                    index.moveToHead(e);
                    return e;
                }
                slot = index.nextSlot(slot);
            }
            if (index.size == index.maxEntries) {
                index.evictLru();
                evictions++;
                slot = index.findEmptySlot(hash);
            }
            int e = index.allocSlot();
            dims[e] = dim;
            sxs[e] = sx;
            sys[e] = sy;
            szs[e] = sz;
            pendingCounts[e] = 0;
            setActiveBitUnlocked(e, false);
            index.insert(e, slot, hash);
            return e;
        }

        private int findUnlocked(int dim, int sx, int sy, int sz, int hash) {
            int slot = index.firstSlot(hash);
            while (true) {
                int e = index.entryAt(slot);
                if (e == EMPTY) {
                    return EMPTY;
                }
                if (dims[e] == dim && sxs[e] == sx && sys[e] == sy && szs[e] == sz) {
                    return e;
                }
                slot = index.nextSlot(slot);
            }
        }

        private boolean invalidateSectionUnlocked(int dim, int sx, int sy, int sz) {
            if (index.size == 0) {
                return false;
            }
            int e = findUnlocked(dim, sx, sy, sz, hashCoord4(dim, sx, sy, sz));
            if (e == EMPTY) {
                return false;
            }
            index.remove(e);
            return true;
        }

        private void setActiveBitUnlocked(int e, boolean active) {
            int word = e >>> 6;
            long bit = 1L << (e & 63);
            if (active) {
                activeBits[word] |= bit;
            } else {
                activeBits[word] &= ~bit;
            }
        }

        private boolean isActiveBitUnlocked(int e) {
            return (activeBits[e >>> 6] & (1L << (e & 63))) != 0L;
        }
    }

    // -------------------------------------------------------------------------
    // Shared zero-allocation open-addressed index + intrusive LRU
    // -------------------------------------------------------------------------

    /**
     * Fixed-capacity linear-probing index with backward-shift deletion (zero tombstones) paired
     * with an intrusive doubly-linked LRU list and free list over dense entry indices
     * {@code 0 .. maxEntries - 1}. Load factor is strictly capped at {@code <= 0.5}.
     */
    private static final class IntrusiveLruIndex {
        final int maxEntries;
        final int mask;
        final int[] buckets;
        final int[] bucketPos;
        final int[] hashes;
        final int[] lruPrev;
        final int[] lruNext;

        int size;
        int highWater;
        int freeHead = EMPTY;
        int lruHead = EMPTY;
        int lruTail = EMPTY;

        IntrusiveLruIndex(int maxEntries) {
            this.maxEntries = maxEntries;
            int tableSize = nextPowerOfTwo(Math.max(4, maxEntries << 1));
            this.mask = tableSize - 1;
            this.buckets = new int[tableSize];
            Arrays.fill(this.buckets, EMPTY);
            this.bucketPos = new int[maxEntries];
            this.hashes = new int[maxEntries];
            this.lruPrev = new int[maxEntries];
            this.lruNext = new int[maxEntries];
        }

        int firstSlot(int hash) {
            return hash & mask;
        }

        int nextSlot(int slot) {
            return (slot + 1) & mask;
        }

        int entryAt(int slot) {
            return buckets[slot];
        }

        int findEmptySlot(int hash) {
            int slot = hash & mask;
            while (buckets[slot] != EMPTY) {
                slot = (slot + 1) & mask;
            }
            return slot;
        }

        int allocSlot() {
            if (freeHead != EMPTY) {
                int e = freeHead;
                freeHead = lruNext[e];
                lruNext[e] = EMPTY;
                return e;
            }
            return highWater++;
        }

        void insert(int entry, int slot, int hash) {
            buckets[slot] = entry;
            bucketPos[entry] = slot;
            hashes[entry] = hash;
            linkHead(entry);
            size++;
        }

        void moveToHead(int entry) {
            if (entry == lruHead) {
                return;
            }
            unlinkLru(entry);
            linkHead(entry);
        }

        int evictLru() {
            int victim = lruTail;
            remove(victim);
            return victim;
        }

        void remove(int entry) {
            unlinkBucket(bucketPos[entry]);
            bucketPos[entry] = EMPTY;
            unlinkLru(entry);
            lruNext[entry] = freeHead;
            freeHead = entry;
            size--;
        }

        void clear() {
            if (size == 0) {
                highWater = 0;
                freeHead = EMPTY;
                return;
            }
            if (size < (buckets.length >>> 3)) {
                for (int e = lruHead; e != EMPTY; e = lruNext[e]) {
                    int bp = bucketPos[e];
                    if (bp != EMPTY) {
                        buckets[bp] = EMPTY;
                        bucketPos[e] = EMPTY;
                    }
                }
            } else {
                Arrays.fill(buckets, EMPTY);
            }
            size = 0;
            highWater = 0;
            freeHead = EMPTY;
            lruHead = EMPTY;
            lruTail = EMPTY;
        }

        private void unlinkBucket(int pos) {
            int hole = pos;
            int cur = (hole + 1) & mask;
            while (true) {
                int moved = buckets[cur];
                if (moved == EMPTY) {
                    buckets[hole] = EMPTY;
                    return;
                }
                int home = hashes[moved] & mask;
                if (((hole - home) & mask) < ((cur - home) & mask)) {
                    buckets[hole] = moved;
                    bucketPos[moved] = hole;
                    hole = cur;
                }
                cur = (cur + 1) & mask;
            }
        }

        private void linkHead(int entry) {
            lruPrev[entry] = EMPTY;
            lruNext[entry] = lruHead;
            if (lruHead != EMPTY) {
                lruPrev[lruHead] = entry;
            } else {
                lruTail = entry;
            }
            lruHead = entry;
        }

        private void unlinkLru(int entry) {
            int p = lruPrev[entry];
            int n = lruNext[entry];
            if (p != EMPTY) {
                lruNext[p] = n;
            } else {
                lruHead = n;
            }
            if (n != EMPTY) {
                lruPrev[n] = p;
            } else {
                lruTail = p;
            }
            lruPrev[entry] = EMPTY;
            lruNext[entry] = EMPTY;
        }
    }

    // -------------------------------------------------------------------------
    // 6. ServerTickBridge (SymbolTable-bound live hook adapters)
    // -------------------------------------------------------------------------

    /**
     * {@link SymbolTable}-bound, fail-open {@link MethodHandle} hook adapter wiring vanilla
     * Minecraft server-tick hot paths onto a caller-owned {@link VesselServerAccel}:
     * <ul>
     *   <li>{@code HopperBlockEntity.pushItemsTick} via {@link HopperSleepCache} (and
     *       {@link EntitySectionBucket} pickup epoch when using the epoch-less overload).</li>
     *   <li>{@code RecipeManager.getRecipeFor} via a generation-guarded 1-slot thread-local cache
     *       layered over {@link RecipeLookupCache} ({@link RecipeLookupCache#reloadGeneration()}
     *       and {@link RecipeLookupCache#putIfGeneration}).</li>
     *   <li>{@code GoalSelector.tick} via {@link GoalCooldownTable}.</li>
     *   <li>{@code PersistentEntitySectionManager.tick} via {@link EntitySectionBucket}.</li>
     * </ul>
     *
     * <p>All classes and methods are resolved strictly through {@link SymbolTable} using canonical
     * Mojang internal names with zero hardcoded obfuscated literals. Missing handles, disabled
     * state, closed state, mismatched host instances, invalid keys, or reflective exceptions all
     * fail open cleanly without poisoning caches.
     */
    public static final class ServerTickBridge implements AutoCloseable {
        /** Canonical internal name for {@code HopperBlockEntity}. */
        public static final String CLS_HOPPER_BLOCK_ENTITY =
            "net/minecraft/world/level/block/entity/HopperBlockEntity";
        /** Canonical internal name for {@code RecipeManager}. */
        public static final String CLS_RECIPE_MANAGER =
            "net/minecraft/world/item/crafting/RecipeManager";
        /** Canonical internal name for {@code RecipeType}. */
        public static final String CLS_RECIPE_TYPE =
            "net/minecraft/world/item/crafting/RecipeType";
        /** Canonical internal name for {@code RecipeInput}. */
        public static final String CLS_RECIPE_INPUT =
            "net/minecraft/world/item/crafting/RecipeInput";
        /** Canonical internal name for {@code GoalSelector}. */
        public static final String CLS_GOAL_SELECTOR =
            "net/minecraft/world/entity/ai/goal/GoalSelector";
        /** Canonical internal name for {@code PersistentEntitySectionManager}. */
        public static final String CLS_PERSISTENT_ENTITY_SECTION_MANAGER =
            "net/minecraft/world/level/entity/PersistentEntitySectionManager";
        /** Canonical internal name for {@code Level}. */
        public static final String CLS_LEVEL = "net/minecraft/world/level/Level";
        /** Canonical internal name for {@code BlockPos}. */
        public static final String CLS_BLOCK_POS = "net/minecraft/core/BlockPos";
        /** Canonical internal name for {@code BlockState}. */
        public static final String CLS_BLOCK_STATE = "net/minecraft/world/level/block/state/BlockState";

        /** Canonical descriptor for {@code HopperBlockEntity.pushItemsTick}. */
        public static final String DESC_HOPPER_PUSH_ITEMS_TICK =
            "(L" + CLS_LEVEL + ";L" + CLS_BLOCK_POS + ";L" + CLS_BLOCK_STATE
                + ";L" + CLS_HOPPER_BLOCK_ENTITY + ";)V";
        /** Canonical descriptor for {@code RecipeManager.getRecipeFor(RecipeType, RecipeInput, Level)}. */
        public static final String DESC_RECIPE_GET_RECIPE_FOR =
            "(L" + CLS_RECIPE_TYPE + ";L" + CLS_RECIPE_INPUT + ";L" + CLS_LEVEL
                + ";)Ljava/util/Optional;";

        /** Return code indicating fail-open fallthrough (disabled, unbound, mismatched, or error). */
        public static final int RESULT_FAIL_OPEN = -1;
        /** Return code indicating the bound vanilla tick handle executed. */
        public static final int RESULT_EXECUTED = 0;
        /** Return code indicating the tick was safely skipped via Vessel cache state. */
        public static final int RESULT_SKIPPED = 1;

        private static final int MC_FLATTENING_CODE = 11300;
        private static final int MAX_RETAINED_SLOT_KEY_LEN = 64;
        private static final int MAX_TRACKED_ENTITY_MANAGERS = 1024;

        private static final MethodType MT_V_O = MethodType.methodType(void.class, Object.class);
        private static final MethodType MT_I_O = MethodType.methodType(int.class, Object.class);
        private static final MethodType MT_J_O = MethodType.methodType(long.class, Object.class);
        private static final MethodType MT_V_OOOO = MethodType.methodType(
            void.class, Object.class, Object.class, Object.class, Object.class);
        private static final MethodType MT_O_OOOO = MethodType.methodType(
            Object.class, Object.class, Object.class, Object.class, Object.class);

        private static final class ManagerTickEntry extends WeakReference<Object> {
            long lastTick;
            long lastToken;

            ManagerTickEntry(Object manager, long lastTick, long lastToken) {
                super(manager);
                this.lastTick = lastTick;
                this.lastToken = lastToken;
            }
        }

        private static final class RecipeThreadSlot {
            long generation = -1L;
            long bridgeEpoch = -1L;
            boolean hasManager;
            WeakReference<Object> managerRef;
            int recipeTypeId;
            int width;
            int height;
            long ingredientHash;
            long[] exactKey = EMPTY_LONGS;
            int exactKeyLen;
            Object value;
            Optional<?> optional;

            boolean matchesManager(Object manager) {
                return this.hasManager && this.managerRef != null && this.managerRef.get() == manager;
            }

            boolean matches(
                int recipeTypeId,
                int width,
                int height,
                long ingredientHash,
                long[] key,
                int offset,
                int len
            ) {
                if (this.recipeTypeId != recipeTypeId
                    || this.width != width
                    || this.height != height
                    || this.ingredientHash != ingredientHash
                    || this.exactKeyLen != len) {
                    return false;
                }
                for (int i = 0; i < len; i++) {
                    if (this.exactKey[i] != key[offset + i]) {
                        return false;
                    }
                }
                return true;
            }

            void store(
                long generation,
                long bridgeEpoch,
                Object manager,
                int recipeTypeId,
                int width,
                int height,
                long ingredientHash,
                long[] key,
                int offset,
                int len,
                Object value,
                Optional<?> optional
            ) {
                this.generation = generation;
                this.bridgeEpoch = bridgeEpoch;
                if (manager == null) {
                    this.hasManager = false;
                    this.managerRef = null;
                } else if (!this.hasManager || this.managerRef == null || this.managerRef.get() != manager) {
                    this.hasManager = true;
                    this.managerRef = new WeakReference<Object>(manager);
                }
                this.recipeTypeId = recipeTypeId;
                this.width = width;
                this.height = height;
                this.ingredientHash = ingredientHash;
                this.exactKeyLen = len;
                if (len == 0) {
                    if (this.exactKey.length > MAX_RETAINED_SLOT_KEY_LEN) {
                        this.exactKey = EMPTY_LONGS;
                    }
                } else {
                    if (this.exactKey.length < len) {
                        this.exactKey = new long[len];
                    }
                    System.arraycopy(key, offset, this.exactKey, 0, len);
                }
                this.value = value;
                this.optional = optional;
            }

            void clear() {
                this.generation = -1L;
                this.bridgeEpoch = -1L;
                this.hasManager = false;
                this.managerRef = null;
                this.exactKeyLen = 0;
                if (this.exactKey.length > MAX_RETAINED_SLOT_KEY_LEN) {
                    this.exactKey = EMPTY_LONGS;
                }
                this.value = null;
                this.optional = null;
            }
        }

        private final VesselServerAccel accel;
        private final int mcCode;
        private final Class<?> hopperClass;
        private final MethodHandle hopperPushItemsTick;
        private final Class<?> blockPosClass;
        private final MethodHandle blockPosAsLong;
        private final MethodHandle blockPosGetX;
        private final MethodHandle blockPosGetY;
        private final MethodHandle blockPosGetZ;
        private final Class<?> recipeManagerClass;
        private final MethodHandle recipeGetRecipeFor;
        private final Class<?> goalSelectorClass;
        private final MethodHandle goalSelectorTick;
        private final Class<?> entitySectionManagerClass;
        private final MethodHandle entitySectionManagerTick;
        private final HostDiagRing diag;

        private final Object recipeStateLock = new Object();
        private final Object entityManagerTickLock = new Object();
        private ManagerTickEntry[] entityManagerTicks = new ManagerTickEntry[4];
        private int entityManagerTickCount;
        private Object[] inFlightEntityManagers = new Object[4];
        private long[] inFlightEntityManagerTicks = new long[4];
        private long[] inFlightEntityManagerTokens = new long[4];
        private int inFlightEntityManagerTickCount;
        private long nextEntityManagerTickToken;
        private long entityManagerTickGeneration;
        volatile Runnable beforeRecipePublishForTest;
        private final ThreadLocal<RecipeThreadSlot> recipeThreadSlot = new ThreadLocal<RecipeThreadSlot>();
        private final AtomicLong bridgeEpoch = new AtomicLong();
        private final AtomicLong recipeThreadLocalHits = new AtomicLong();
        private final AtomicLong entitySectionSkips = new AtomicLong();
        private final AtomicLong failOpenCount = new AtomicLong();
        private final AtomicLong errorCount = new AtomicLong();
        private final AtomicReference<String> lastError = new AtomicReference<String>();

        private volatile boolean enabled = true;
        private volatile boolean closed;

        private ServerTickBridge(
            VesselServerAccel accel,
            int mcCode,
            Class<?> hopperClass,
            MethodHandle hopperPushItemsTick,
            Class<?> blockPosClass,
            MethodHandle blockPosAsLong,
            MethodHandle blockPosGetX,
            MethodHandle blockPosGetY,
            MethodHandle blockPosGetZ,
            Class<?> recipeManagerClass,
            MethodHandle recipeGetRecipeFor,
            Class<?> goalSelectorClass,
            MethodHandle goalSelectorTick,
            Class<?> entitySectionManagerClass,
            MethodHandle entitySectionManagerTick,
            HostDiagRing diag
        ) {
            this.accel = accel;
            this.mcCode = mcCode;
            this.hopperClass = hopperClass;
            this.hopperPushItemsTick = hopperPushItemsTick;
            this.blockPosClass = blockPosClass;
            this.blockPosAsLong = blockPosAsLong;
            this.blockPosGetX = blockPosGetX;
            this.blockPosGetY = blockPosGetY;
            this.blockPosGetZ = blockPosGetZ;
            this.recipeManagerClass = recipeManagerClass;
            this.recipeGetRecipeFor = recipeGetRecipeFor;
            this.goalSelectorClass = goalSelectorClass;
            this.goalSelectorTick = goalSelectorTick;
            this.entitySectionManagerClass = entitySectionManagerClass;
            this.entitySectionManagerTick = entitySectionManagerTick;
            this.diag = diag;
        }

        /** Binds optional server-tick handles using {@link MethodHandles#publicLookup()}. */
        public static ServerTickBridge bind(
            VesselServerAccel accel,
            SymbolTable symbols,
            ClassLoader loader
        ) {
            return bind(accel, symbols, loader, MethodHandles.publicLookup(), null);
        }

        /** Binds optional server-tick handles with optional diagnostics. */
        public static ServerTickBridge bind(
            VesselServerAccel accel,
            SymbolTable symbols,
            ClassLoader loader,
            HostDiagRing diag
        ) {
            return bind(accel, symbols, loader, MethodHandles.publicLookup(), diag);
        }

        /**
         * Resolves optional {@link MethodHandle}s for {@code HopperBlockEntity.pushItemsTick},
         * {@code RecipeManager.getRecipeFor}, {@code GoalSelector.tick}, and
         * {@code PersistentEntitySectionManager.tick} from {@code symbols}. Missing symbols leave
         * the corresponding hook unbound and fail open cleanly without throwing.
         */
        public static ServerTickBridge bind(
            VesselServerAccel accel,
            SymbolTable symbols,
            ClassLoader loader,
            MethodHandles.Lookup lookup,
            HostDiagRing diag
        ) {
            Objects.requireNonNull(accel, "accel");
            Objects.requireNonNull(symbols, "symbols");
            Objects.requireNonNull(lookup, "lookup");
            int mc = symbols.mcCode();
            if (mc > 0 && mc < MC_FLATTENING_CODE) {
                return new ServerTickBridge(
                    accel, mc,
                    null, null, null, null, null, null, null,
                    null, null, null, null, null, null, diag
                );
            }
            ClassLoader cl = loader != null ? loader : ServerTickBridge.class.getClassLoader();

            Class<?> hopperCls = resolveClassOpt(symbols, cl, CLS_HOPPER_BLOCK_ENTITY, diag);
            MethodHandle mHopper = hopperCls == null ? null : bindMethodOpt(
                symbols, cl, lookup, hopperCls, CLS_HOPPER_BLOCK_ENTITY,
                "pushItemsTick", DESC_HOPPER_PUSH_ITEMS_TICK, true, MT_V_OOOO, diag);
            if (mHopper == null) {
                hopperCls = null;
            }

            Class<?> bpCls = resolveClassOpt(symbols, cl, CLS_BLOCK_POS, diag);
            MethodHandle mBpAsLong = null;
            MethodHandle mBpGetX = null;
            MethodHandle mBpGetY = null;
            MethodHandle mBpGetZ = null;
            if (bpCls != null) {
                mBpAsLong = bindMethodOpt(
                    symbols, cl, lookup, bpCls, CLS_BLOCK_POS, "asLong", "()J", false, MT_J_O, diag);
                mBpGetX = bindMethodOpt(
                    symbols, cl, lookup, bpCls, CLS_BLOCK_POS, "getX", "()I", false, MT_I_O, diag);
                mBpGetY = bindMethodOpt(
                    symbols, cl, lookup, bpCls, CLS_BLOCK_POS, "getY", "()I", false, MT_I_O, diag);
                mBpGetZ = bindMethodOpt(
                    symbols, cl, lookup, bpCls, CLS_BLOCK_POS, "getZ", "()I", false, MT_I_O, diag);
            }

            Class<?> rmCls = resolveClassOpt(symbols, cl, CLS_RECIPE_MANAGER, diag);
            MethodHandle mRecipe = rmCls == null ? null : bindMethodOpt(
                symbols, cl, lookup, rmCls, CLS_RECIPE_MANAGER,
                "getRecipeFor", DESC_RECIPE_GET_RECIPE_FOR, false, MT_O_OOOO, diag);
            if (mRecipe == null) {
                rmCls = null;
            }

            Class<?> gsCls = resolveClassOpt(symbols, cl, CLS_GOAL_SELECTOR, diag);
            MethodHandle mGoal = gsCls == null ? null : bindMethodOpt(
                symbols, cl, lookup, gsCls, CLS_GOAL_SELECTOR, "tick", "()V", false, MT_V_O, diag);
            if (mGoal == null) {
                gsCls = null;
            }

            Class<?> pesmCls = resolveClassOpt(symbols, cl, CLS_PERSISTENT_ENTITY_SECTION_MANAGER, diag);
            MethodHandle mPesm = pesmCls == null ? null : bindMethodOpt(
                symbols, cl, lookup, pesmCls, CLS_PERSISTENT_ENTITY_SECTION_MANAGER,
                "tick", "()V", false, MT_V_O, diag);
            if (mPesm == null) {
                pesmCls = null;
            }

            return new ServerTickBridge(
                accel, mc,
                hopperCls, mHopper,
                bpCls, mBpAsLong, mBpGetX, mBpGetY, mBpGetZ,
                rmCls, mRecipe,
                gsCls, mGoal,
                pesmCls, mPesm,
                diag
            );
        }

        /** Returns the backing {@link VesselServerAccel} engine. */
        public VesselServerAccel accel() {
            return accel;
        }

        /** Returns the packed {@code mcCode} from the {@link SymbolTable} used to bind this bridge. */
        public int mcCode() {
            return mcCode;
        }

        /** Returns {@code true} when this bridge is enabled, not closed, and {@link #accel()} is enabled. */
        public boolean isEnabled() {
            return enabled && !closed && accel.isEnabled();
        }

        /** Enables or disables this bridge. Disabling invalidates the 1-slot thread-local recipe cache. */
        public void setEnabled(boolean value) {
            boolean disabled = false;
            synchronized (recipeStateLock) {
                if (closed) {
                    return;
                }
                this.enabled = value;
                if (!value) {
                    bridgeEpoch.incrementAndGet();
                    clearEntityManagerTicks();
                    disabled = true;
                }
            }
            if (disabled) {
                clearCurrentThreadRecipeCache();
            }
        }

        /** Returns {@code true} after {@link #close()} has been called. */
        public boolean isClosed() {
            return closed;
        }

        /** Returns {@code true} when {@code HopperBlockEntity.pushItemsTick} is bound. */
        public boolean isHopperBound() {
            return hopperClass != null && hopperPushItemsTick != null;
        }

        /** Returns {@code true} when {@code BlockPos} coordinate extraction is bound. */
        public boolean isBlockPosBound() {
            return blockPosClass != null
                && ((blockPosGetX != null && blockPosGetY != null && blockPosGetZ != null)
                    || blockPosAsLong != null);
        }

        /** Returns {@code true} when {@code RecipeManager.getRecipeFor} is bound. */
        public boolean isRecipeBound() {
            return recipeManagerClass != null && recipeGetRecipeFor != null;
        }

        /** Returns {@code true} when {@code GoalSelector.tick} is bound. */
        public boolean isGoalSelectorBound() {
            return goalSelectorClass != null && goalSelectorTick != null;
        }

        /** Returns {@code true} when {@code PersistentEntitySectionManager.tick} is bound. */
        public boolean isEntitySectionManagerBound() {
            return entitySectionManagerClass != null && entitySectionManagerTick != null;
        }

        /** Returns {@code true} when at least one of the four server-tick hooks is bound. */
        public boolean isAnyBound() {
            return isHopperBound() || isRecipeBound() || isGoalSelectorBound() || isEntitySectionManagerBound();
        }

        /** Returns {@code true} when all four server-tick hooks are bound. */
        public boolean isAllBound() {
            return isHopperBound() && isRecipeBound() && isGoalSelectorBound() && isEntitySectionManagerBound();
        }

        /** Removes the calling thread's 1-slot recipe cache entry. */
        public void clearCurrentThreadRecipeCache() {
            recipeThreadSlot.remove();
        }

        /**
         * Disables this bridge, bumps its epoch to invalidate all thread-local recipe slots, and
         * removes the calling thread's slot. Does not shut down the caller-owned {@link #accel()}.
         */
        @Override
        public void close() {
            synchronized (recipeStateLock) {
                if (!closed) {
                    closed = true;
                    enabled = false;
                    bridgeEpoch.incrementAndGet();
                    clearEntityManagerTicks();
                }
            }
            recipeThreadSlot.remove();
        }

        /** Returns cumulative hits served directly from the 1-slot thread-local recipe cache. */
        public long recipeThreadLocalHits() {
            return recipeThreadLocalHits.get();
        }

        /** Returns cumulative empty-section skips returned for tracked entity sections. */
        public long entitySectionSkips() {
            return entitySectionSkips.get();
        }

        /** Returns cumulative fail-open fallbacks returned by this bridge. */
        public long failOpenCount() {
            return failOpenCount.get();
        }

        /** Returns cumulative reflective invocation errors recorded by this bridge. */
        public long errorCount() {
            return errorCount.get();
        }

        /** Returns the most recent reflective error message, or {@code null} if none occurred. */
        public String lastError() {
            return lastError.get();
        }

        /** Resets bridge-local counters without modifying the underlying {@link VesselServerAccel}. */
        public void resetStats() {
            recipeThreadLocalHits.set(0L);
            entitySectionSkips.set(0L);
            failOpenCount.set(0L);
            errorCount.set(0L);
            lastError.set(null);
        }

        // -- HopperBlockEntity.pushItemsTick ----------------------------------

        /**
         * Returns {@code true} if the hopper at {@code (dim, x, y, z)} may skip its tick, sourcing
         * the pickup entity epoch from {@link VesselServerAccel#entitySectionBucket()}. Fails open
         * ({@code false}) when disabled, unbound, or untracked.
         */
        public boolean canSkipHopperPushItemsTick(
            int dim,
            int x,
            int y,
            int z,
            long sourceRev,
            long destRev,
            int blockState,
            boolean redstoneLocked,
            long currentTick
        ) {
            if (!isEnabled() || !isHopperBound()) {
                failOpenCount.incrementAndGet();
                return false;
            }
            return accel.canSkipHopperTick(
                dim, x, y, z, sourceRev, destRev, blockState, redstoneLocked, currentTick);
        }

        /**
         * Returns {@code true} if the hopper at {@code (dim, x, y, z)} may skip its tick using an
         * explicit {@code entityEpoch}. Fails open ({@code false}) when disabled or unbound.
         */
        public boolean canSkipHopperPushItemsTick(
            int dim,
            int x,
            int y,
            int z,
            long sourceRev,
            long destRev,
            long entityEpoch,
            int blockState,
            boolean redstoneLocked,
            long currentTick
        ) {
            if (!isEnabled() || !isHopperBound()) {
                failOpenCount.incrementAndGet();
                return false;
            }
            return accel.hopperSleepCache().canSkipHopperTick(
                dim, x, y, z, sourceRev, destRev, entityEpoch, blockState, redstoneLocked, currentTick);
        }

        /** Records a completed hopper tick into {@link HopperSleepCache} when enabled and bound. */
        public void recordHopperPushItemsTick(
            int dim,
            int x,
            int y,
            int z,
            long sourceRev,
            long destRev,
            long entityEpoch,
            int blockState,
            boolean redstoneLocked,
            boolean fullNoOp,
            long currentTick
        ) {
            if (!isEnabled() || !isHopperBound()) {
                return;
            }
            accel.hopperSleepCache().recordHopperTick(
                dim, x, y, z, sourceRev, destRev, entityEpoch, blockState, redstoneLocked, fullNoOp, currentTick);
        }

        /**
         * Records a completed hopper tick using {@link VesselServerAccel#entitySectionBucket()} for
         * the pickup epoch when enabled and bound.
         */
        public void recordHopperPushItemsTick(
            int dim,
            int x,
            int y,
            int z,
            long sourceRev,
            long destRev,
            int blockState,
            boolean redstoneLocked,
            boolean fullNoOp,
            long currentTick
        ) {
            if (!isEnabled() || !isHopperBound()) {
                return;
            }
            accel.recordHopperTick(
                dim, x, y, z, sourceRev, destRev, blockState, redstoneLocked, fullNoOp, currentTick);
        }

        /**
         * Executes the hopper tick adapter: checks {@link HopperSleepCache} first (unpacking
         * {@code blockPos} via the bound handle), returning {@link #RESULT_SKIPPED} on hit,
         * {@link #RESULT_EXECUTED} after invoking vanilla {@code pushItemsTick} on miss, or
         * {@link #RESULT_FAIL_OPEN} when disabled, unbound, mismatched, or if invocation throws.
         */
        public int runHopperPushItemsTick(
            Object level,
            Object blockPos,
            Object blockState,
            Object hopper,
            int dim,
            long sourceRev,
            long destRev,
            long entityEpoch,
            int blockStateHash,
            boolean redstoneLocked,
            long currentTick
        ) {
            if (!isEnabled()
                || !isHopperBound()
                || !isBlockPosBound()
                || level == null
                || blockPos == null
                || blockState == null
                || hopper == null
                || !blockPosClass.isInstance(blockPos)
                || !hopperClass.isInstance(hopper)) {
                failOpenCount.incrementAndGet();
                return RESULT_FAIL_OPEN;
            }
            int x;
            int y;
            int z;
            try {
                if (blockPosGetX != null && blockPosGetY != null && blockPosGetZ != null) {
                    x = (int) blockPosGetX.invokeExact(blockPos);
                    y = (int) blockPosGetY.invokeExact(blockPos);
                    z = (int) blockPosGetZ.invokeExact(blockPos);
                } else {
                    long packed = (long) blockPosAsLong.invokeExact(blockPos);
                    x = WorldEventGate.unpackX(packed);
                    y = WorldEventGate.unpackY(packed);
                    z = WorldEventGate.unpackZ(packed);
                }
            } catch (Throwable t) {
                recordFailure("BlockPos.unpack", t);
                failOpenCount.incrementAndGet();
                return RESULT_FAIL_OPEN;
            }
            return runHopperPushItemsTick(
                level, blockPos, blockState, hopper,
                dim, x, y, z,
                sourceRev, destRev, entityEpoch, blockStateHash, redstoneLocked, currentTick);
        }

        /**
         * Primitive-coordinate hopper tick adapter returning {@link #RESULT_SKIPPED},
         * {@link #RESULT_EXECUTED}, or {@link #RESULT_FAIL_OPEN}.
         */
        public int runHopperPushItemsTick(
            Object level,
            Object blockPos,
            Object blockState,
            Object hopper,
            int dim,
            int x,
            int y,
            int z,
            long sourceRev,
            long destRev,
            long entityEpoch,
            int blockStateHash,
            boolean redstoneLocked,
            long currentTick
        ) {
            if (!isEnabled()
                || !isHopperBound()
                || level == null
                || blockPos == null
                || blockState == null
                || hopper == null
                || !hopperClass.isInstance(hopper)) {
                failOpenCount.incrementAndGet();
                return RESULT_FAIL_OPEN;
            }
            if (accel.hopperSleepCache().canSkipHopperTick(
                dim, x, y, z, sourceRev, destRev, entityEpoch, blockStateHash, redstoneLocked, currentTick)) {
                return RESULT_SKIPPED;
            }
            if (!invokeVanillaHopperPushItemsTick(level, blockPos, blockState, hopper)) {
                failOpenCount.incrementAndGet();
                return RESULT_FAIL_OPEN;
            }
            return RESULT_EXECUTED;
        }

        /** Invokes the bound vanilla {@code HopperBlockEntity.pushItemsTick} handle directly. */
        public boolean invokeVanillaHopperPushItemsTick(
            Object level,
            Object blockPos,
            Object blockState,
            Object hopper
        ) {
            if (!isHopperBound()
                || level == null
                || blockPos == null
                || blockState == null
                || hopper == null
                || !hopperClass.isInstance(hopper)) {
                return false;
            }
            try {
                hopperPushItemsTick.invokeExact(level, blockPos, blockState, hopper);
                return true;
            } catch (Throwable t) {
                recordFailure("HopperBlockEntity.pushItemsTick", t);
                return false;
            }
        }

        // -- RecipeManager.getRecipeFor ---------------------------------------

        /**
         * Resolves a recipe using the 1-slot thread-local cache, {@link RecipeLookupCache}, and on
         * miss the bound {@code RecipeManager.getRecipeFor} handle guarded by
         * {@link RecipeLookupCache#reloadGeneration()}.
         *
         * @return a non-null {@link Optional} (present match or {@link Optional#empty()} for
         *         no match), or {@code null} to fail open to vanilla when disabled, unbound, given
         *         invalid arguments, or if the bound handle throws
         */
        public Optional<?> getRecipeFor(
            Object recipeManager,
            Object recipeType,
            Object recipeInput,
            Object level,
            int recipeTypeId,
            int width,
            int height,
            long ingredientKeyHash,
            long[] exactKey,
            int exactKeyLen
        ) {
            return getRecipeFor(
                recipeManager, recipeType, recipeInput, level,
                recipeTypeId, width, height, ingredientKeyHash, exactKey, 0, exactKeyLen);
        }

        /**
         * Slice-based overload of {@link #getRecipeFor}. Returns {@code null} to fail open to
         * vanilla. Concurrent datapack/resource reloads are detected via
         * {@link RecipeLookupCache#reloadGeneration()} and {@link RecipeLookupCache#putIfGeneration}
         * so stale lookups never populate either the shared cache or the 1-slot thread-local cache.
         */
        public Optional<?> getRecipeFor(
            Object recipeManager,
            Object recipeType,
            Object recipeInput,
            Object level,
            int recipeTypeId,
            int width,
            int height,
            long ingredientKeyHash,
            long[] exactKey,
            int exactKeyOffset,
            int exactKeyLen
        ) {
            if (!isEnabled()
                || !isRecipeBound()
                || recipeManager == null
                || !recipeManagerClass.isInstance(recipeManager)
                || !RecipeLookupCache.isValidKey(width, height, exactKey, exactKeyOffset, exactKeyLen)) {
                failOpenCount.incrementAndGet();
                return null;
            }
            RecipeLookupCache cache = accel.recipeLookupCache();
            long epoch = bridgeEpoch.get();
            long gen = cache.reloadGeneration();

            RecipeThreadSlot slot = recipeThreadSlot.get();
            if (slot != null && slot.value != null) {
                if (slot.generation == gen
                    && slot.bridgeEpoch == epoch
                    && slot.matchesManager(recipeManager)
                    && slot.matches(
                        recipeTypeId, width, height, ingredientKeyHash, exactKey, exactKeyOffset, exactKeyLen)) {
                    recipeThreadLocalHits.incrementAndGet();
                    return slot.optional;
                }
                if (slot.generation != gen || slot.bridgeEpoch != epoch || !slot.matchesManager(recipeManager)) {
                    slot.clear();
                }
            }

            long lookupEpoch;
            long lookupGen;
            Object cached;
            synchronized (recipeStateLock) {
                if (closed) {
                    recipeThreadSlot.remove();
                    failOpenCount.incrementAndGet();
                    return null;
                }
                if (!enabled || !accel.isEnabled()) {
                    if (slot != null) {
                        slot.clear();
                    }
                    failOpenCount.incrementAndGet();
                    return null;
                }
                lookupEpoch = bridgeEpoch.get();
                synchronized (cache.lock) {
                    if (!cache.isEnabledUnlocked()) {
                        if (slot != null) {
                            slot.clear();
                        }
                        failOpenCount.incrementAndGet();
                        return null;
                    }
                    cache.syncRecipeManagerUnlocked(recipeManager);
                    lookupGen = cache.reloadGenerationUnlocked();
                    cached = cache.getUnlocked(
                        recipeTypeId, width, height, ingredientKeyHash, exactKey, exactKeyOffset, exactKeyLen);
                }
                if (cached != null) {
                    Optional<?> opt = cached == RecipeLookupCache.NO_MATCH
                        ? Optional.empty()
                        : Optional.of(cached);
                    storeThreadSlot(
                        slot, lookupGen, lookupEpoch, recipeManager,
                        recipeTypeId, width, height, ingredientKeyHash,
                        exactKey, exactKeyOffset, exactKeyLen, cached, opt);
                    return opt;
                }
            }

            Object raw;
            try {
                raw = recipeGetRecipeFor.invokeExact(recipeManager, recipeType, recipeInput, level);
            } catch (Throwable t) {
                recordFailure("RecipeManager.getRecipeFor", t);
                failOpenCount.incrementAndGet();
                return null;
            }
            if (!(raw instanceof Optional<?>)) {
                recordFailure("RecipeManager.getRecipeFor",
                    new IllegalStateException("Unexpected non-Optional return: " + raw));
                failOpenCount.incrementAndGet();
                return null;
            }
            Optional<?> opt = (Optional<?>) raw;
            Object recipeOrNull = opt.isPresent() ? opt.get() : null;
            Object storedVal = recipeOrNull == null ? RecipeLookupCache.NO_MATCH : recipeOrNull;
            Optional<?> canonicalOpt = recipeOrNull == null ? Optional.empty() : opt;

            Runnable publishHook = this.beforeRecipePublishForTest;
            if (publishHook != null) {
                publishHook.run();
            }

            synchronized (recipeStateLock) {
                if (closed) {
                    recipeThreadSlot.remove();
                } else {
                    RecipeThreadSlot curSlot = recipeThreadSlot.get();
                    if (enabled && accel.isEnabled() && bridgeEpoch.get() == lookupEpoch) {
                        boolean inserted = cache.putIfGenerationAndManager(
                            recipeManager,
                            recipeTypeId, width, height, ingredientKeyHash, exactKey, exactKeyOffset, exactKeyLen,
                            recipeOrNull, lookupGen);
                        if (inserted && accel.isEnabled()) {
                            storeThreadSlot(
                                curSlot, lookupGen, lookupEpoch, recipeManager,
                                recipeTypeId, width, height, ingredientKeyHash,
                                exactKey, exactKeyOffset, exactKeyLen, storedVal, canonicalOpt);
                        } else if (curSlot != null) {
                            curSlot.clear();
                        }
                    } else if (curSlot != null) {
                        curSlot.clear();
                    }
                }
            }
            return canonicalOpt;
        }

        /**
         * Queries the generation-guarded 1-slot thread-local cache and {@link RecipeLookupCache}
         * without invoking vanilla {@code RecipeManager.getRecipeFor}. Returns {@code null} on
         * miss/disabled/unbound/invalid key, {@link RecipeLookupCache#NO_MATCH} on cached negative
         * hit, or the cached recipe reference.
         */
        public Object lookupCachedRecipe(
            int recipeTypeId,
            int width,
            int height,
            long ingredientKeyHash,
            long[] exactKey,
            int exactKeyOffset,
            int exactKeyLen
        ) {
            if (!isEnabled()
                || !isRecipeBound()
                || !RecipeLookupCache.isValidKey(width, height, exactKey, exactKeyOffset, exactKeyLen)) {
                return null;
            }
            RecipeLookupCache cache = accel.recipeLookupCache();
            long epoch = bridgeEpoch.get();
            long gen = cache.reloadGeneration();
            RecipeThreadSlot slot = recipeThreadSlot.get();
            if (slot != null && slot.value != null) {
                if (slot.generation == gen
                    && slot.bridgeEpoch == epoch
                    && slot.matches(
                        recipeTypeId, width, height, ingredientKeyHash, exactKey, exactKeyOffset, exactKeyLen)) {
                    recipeThreadLocalHits.incrementAndGet();
                    return slot.value;
                }
                if (slot.generation != gen || slot.bridgeEpoch != epoch) {
                    slot.clear();
                }
            }
            synchronized (recipeStateLock) {
                if (closed) {
                    recipeThreadSlot.remove();
                    return null;
                }
                if (!enabled || !accel.isEnabled()) {
                    return null;
                }
                long lookupEpoch = bridgeEpoch.get();
                long lookupGen;
                Object owner;
                Object cached;
                synchronized (cache.lock) {
                    if (!cache.isEnabledUnlocked()) {
                        return null;
                    }
                    lookupGen = cache.reloadGenerationUnlocked();
                    owner = cache.currentOwnerManagerUnlocked();
                    cached = cache.getUnlocked(
                        recipeTypeId, width, height, ingredientKeyHash, exactKey, exactKeyOffset, exactKeyLen);
                }
                if (cached != null && accel.isEnabled()) {
                    Optional<?> opt = cached == RecipeLookupCache.NO_MATCH
                        ? Optional.empty()
                        : Optional.of(cached);
                    storeThreadSlot(
                        slot, lookupGen, lookupEpoch, owner,
                        recipeTypeId, width, height, ingredientKeyHash,
                        exactKey, exactKeyOffset, exactKeyLen, cached, opt);
                }
                return cached;
            }
        }

        // -- GoalSelector.tick ------------------------------------------------

        /**
         * Returns {@code true} if the goal selector may run at {@code currentTick}, failing open
         * ({@code true}) when disabled, unbound, absent, or expired.
         */
        public boolean shouldRunGoalTick(int entityId, int goalOrSelectorId, long currentTick) {
            if (!isEnabled() || !isGoalSelectorBound()) {
                failOpenCount.incrementAndGet();
                return true;
            }
            return accel.goalCooldownTable().shouldRunGoal(entityId, goalOrSelectorId, currentTick);
        }

        /**
         * Atomically checks and arms a cooldown when eligible, failing open ({@code true}) when
         * disabled or unbound.
         */
        public boolean tryStartGoalTick(
            int entityId,
            int goalOrSelectorId,
            long currentTick,
            long cooldownTicks
        ) {
            if (!isEnabled() || !isGoalSelectorBound()) {
                failOpenCount.incrementAndGet();
                return true;
            }
            return accel.goalCooldownTable().tryStartGoal(
                entityId, goalOrSelectorId, currentTick, cooldownTicks);
        }

        /**
         * Executes {@code GoalSelector.tick()} when eligible according to {@link GoalCooldownTable},
         * arming {@code cooldownTicks} only after the tick succeeds. Returns {@link #RESULT_SKIPPED},
         * {@link #RESULT_EXECUTED}, or {@link #RESULT_FAIL_OPEN}.
         */
        public int tickGoalSelector(
            Object goalSelector,
            int entityId,
            int goalOrSelectorId,
            long currentTick,
            long cooldownTicks
        ) {
            if (!isEnabled()
                || !isGoalSelectorBound()
                || goalSelector == null
                || !goalSelectorClass.isInstance(goalSelector)) {
                failOpenCount.incrementAndGet();
                return RESULT_FAIL_OPEN;
            }
            GoalCooldownTable table = accel.goalCooldownTable();
            if (!table.shouldRunGoal(entityId, goalOrSelectorId, currentTick)) {
                return RESULT_SKIPPED;
            }
            if (!invokeVanillaGoalSelectorTick(goalSelector)) {
                failOpenCount.incrementAndGet();
                return RESULT_FAIL_OPEN;
            }
            if (cooldownTicks > 0L) {
                table.setCooldown(entityId, goalOrSelectorId, currentTick, cooldownTicks);
            }
            return RESULT_EXECUTED;
        }

        /** Invokes the bound vanilla {@code GoalSelector.tick()V} handle directly. */
        public boolean invokeVanillaGoalSelectorTick(Object goalSelector) {
            if (!isGoalSelectorBound()
                || goalSelector == null
                || !goalSelectorClass.isInstance(goalSelector)) {
                return false;
            }
            try {
                goalSelectorTick.invokeExact(goalSelector);
                return true;
            } catch (Throwable t) {
                recordFailure("GoalSelector.tick", t);
                return false;
            }
        }

        // -- PersistentEntitySectionManager.tick ------------------------------

        /**
         * Returns {@code true} if entity section {@code (dim, sx, sy, sz)} should be ticked,
         * failing open ({@code true}) when disabled, unbound, untracked, or non-empty. Returns
         * {@code false} only when tracked in {@link EntitySectionBucket} with count {@code 0}.
         */
        public boolean shouldTickEntitySection(int dim, int sx, int sy, int sz) {
            if (!isEnabled() || !isEntitySectionManagerBound()) {
                failOpenCount.incrementAndGet();
                return true;
            }
            int count = accel.entitySectionBucket().sectionEntityCount(dim, sx, sy, sz);
            if (count == 0) {
                entitySectionSkips.incrementAndGet();
                return false;
            }
            return true;
        }

        /**
         * Invokes the bound {@code PersistentEntitySectionManager.tick()V} when enabled and bound,
         * returning {@link #RESULT_EXECUTED} or {@link #RESULT_FAIL_OPEN}.
         */
        public int tickEntitySectionManager(Object manager) {
            if (!isEnabled()
                || !isEntitySectionManagerBound()
                || manager == null
                || !entitySectionManagerClass.isInstance(manager)) {
                failOpenCount.incrementAndGet();
                return RESULT_FAIL_OPEN;
            }
            if (!invokeVanillaEntitySectionManagerTick(manager)) {
                failOpenCount.incrementAndGet();
                return RESULT_FAIL_OPEN;
            }
            return RESULT_EXECUTED;
        }

        /**
         * Invokes the bound {@code PersistentEntitySectionManager.tick()V} at most once per
         * manager instance for {@code currentTick}. Reserves {@code (manager, currentTick)} under
         * {@code entityManagerTickLock} before invoking vanilla, returning {@link #RESULT_EXECUTED}
         * when the manager ticked, {@link #RESULT_SKIPPED} when the same manager already completed
         * or is currently executing {@code currentTick}, or {@link #RESULT_FAIL_OPEN} when
         * disabled, unbound, mismatched, or throwing (in which case the reservation is released so
         * a retry can run).
         */
        public int tickEntitySectionManager(Object manager, long currentTick) {
            if (!isEnabled()
                || !isEntitySectionManagerBound()
                || manager == null
                || !entitySectionManagerClass.isInstance(manager)) {
                failOpenCount.incrementAndGet();
                return RESULT_FAIL_OPEN;
            }
            long reservationToken;
            long reservationGen;
            synchronized (entityManagerTickLock) {
                if (!isEnabled()) {
                    reservationToken = 0L;
                    reservationGen = 0L;
                } else if (isEntityManagerTickInFlightLocked(manager, currentTick)
                    || wasEntityManagerTickedLocked(manager, currentTick)) {
                    return RESULT_SKIPPED;
                } else {
                    reservationGen = entityManagerTickGeneration;
                    reservationToken = reserveEntityManagerTickLocked(manager, currentTick);
                }
            }
            if (reservationToken == 0L) {
                failOpenCount.incrementAndGet();
                return RESULT_FAIL_OPEN;
            }
            boolean succeeded = false;
            try {
                succeeded = invokeVanillaEntitySectionManagerTick(manager);
            } finally {
                finishEntityManagerTick(manager, currentTick, reservationToken, reservationGen, succeeded);
            }
            if (!succeeded) {
                failOpenCount.incrementAndGet();
                return RESULT_FAIL_OPEN;
            }
            return RESULT_EXECUTED;
        }

        /**
         * Delegates to {@link #tickEntitySectionManager(Object)}.
         *
         * <p>{@code PersistentEntitySectionManager.tick()V} performs manager-wide work (such as
         * draining pending section loads and unloads), so an individual empty section
         * {@code (dim, sx, sy, sz)} must not suppress it. Call {@link #tickEntitySectionManager}
         * once per manager per tick, and use {@link #shouldTickEntitySection(int, int, int, int)}
         * or {@link #runEntitySectionIfNonEmpty(int, int, int, int, Runnable)} only for work
         * scoped to a single section.
         */
        public int tickEntitySectionIfNonEmpty(Object manager, int dim, int sx, int sy, int sz) {
            return tickEntitySectionManager(manager);
        }

        /**
         * Runs {@code sectionWork} only when section {@code (dim, sx, sy, sz)} is not explicitly
         * tracked as empty in {@link EntitySectionBucket}. Returns {@link #RESULT_SKIPPED} when
         * tracked empty, {@link #RESULT_EXECUTED} when {@code sectionWork} completed normally, or
         * {@link #RESULT_FAIL_OPEN} when disabled, unbound, {@code sectionWork} is {@code null},
         * or {@code sectionWork} throws.
         */
        public int runEntitySectionIfNonEmpty(
            int dim, int sx, int sy, int sz, Runnable sectionWork
        ) {
            if (!isEnabled() || !isEntitySectionManagerBound() || sectionWork == null) {
                failOpenCount.incrementAndGet();
                return RESULT_FAIL_OPEN;
            }
            int count = accel.entitySectionBucket().sectionEntityCount(dim, sx, sy, sz);
            if (count == 0) {
                entitySectionSkips.incrementAndGet();
                return RESULT_SKIPPED;
            }
            try {
                sectionWork.run();
                return RESULT_EXECUTED;
            } catch (Throwable t) {
                recordFailure("EntitySection.work", t);
                failOpenCount.incrementAndGet();
                return RESULT_FAIL_OPEN;
            }
        }

        /** Invokes the bound vanilla {@code PersistentEntitySectionManager.tick()V} handle directly. */
        public boolean invokeVanillaEntitySectionManagerTick(Object manager) {
            if (!isEntitySectionManagerBound()
                || manager == null
                || !entitySectionManagerClass.isInstance(manager)) {
                return false;
            }
            try {
                entitySectionManagerTick.invokeExact(manager);
                return true;
            } catch (Throwable t) {
                recordFailure("PersistentEntitySectionManager.tick", t);
                return false;
            }
        }

        // -- Internal helpers -------------------------------------------------

        private boolean isEntityManagerTickInFlightLocked(Object manager, long currentTick) {
            for (int i = 0; i < inFlightEntityManagerTickCount; i++) {
                if (inFlightEntityManagers[i] == manager && inFlightEntityManagerTicks[i] == currentTick) {
                    return true;
                }
            }
            return false;
        }

        private long reserveEntityManagerTickLocked(Object manager, long currentTick) {
            if (inFlightEntityManagerTickCount == inFlightEntityManagers.length) {
                int nextCap = inFlightEntityManagers.length << 1;
                inFlightEntityManagers = Arrays.copyOf(inFlightEntityManagers, nextCap);
                inFlightEntityManagerTicks = Arrays.copyOf(inFlightEntityManagerTicks, nextCap);
                inFlightEntityManagerTokens = Arrays.copyOf(inFlightEntityManagerTokens, nextCap);
            }
            long token = ++nextEntityManagerTickToken;
            if (token == 0L) {
                token = ++nextEntityManagerTickToken;
            }
            int idx = inFlightEntityManagerTickCount++;
            inFlightEntityManagers[idx] = manager;
            inFlightEntityManagerTicks[idx] = currentTick;
            inFlightEntityManagerTokens[idx] = token;
            return token;
        }

        private void finishEntityManagerTick(
            Object manager, long currentTick, long token, long generation, boolean succeeded
        ) {
            synchronized (entityManagerTickLock) {
                for (int i = 0; i < inFlightEntityManagerTickCount; i++) {
                    if (inFlightEntityManagerTokens[i] == token) {
                        int last = --inFlightEntityManagerTickCount;
                        if (i != last) {
                            inFlightEntityManagers[i] = inFlightEntityManagers[last];
                            inFlightEntityManagerTicks[i] = inFlightEntityManagerTicks[last];
                            inFlightEntityManagerTokens[i] = inFlightEntityManagerTokens[last];
                        }
                        inFlightEntityManagers[last] = null;
                        break;
                    }
                }
                if (succeeded && isEnabled() && entityManagerTickGeneration == generation) {
                    recordEntityManagerTickLocked(manager, currentTick, token);
                }
            }
        }

        private boolean wasEntityManagerTickedLocked(Object manager, long currentTick) {
            int write = 0;
            boolean found = false;
            for (int i = 0; i < entityManagerTickCount; i++) {
                ManagerTickEntry entry = entityManagerTicks[i];
                Object ref = entry.get();
                if (ref == null) {
                    continue;
                }
                if (ref == manager && entry.lastTick == currentTick) {
                    found = true;
                }
                entityManagerTicks[write++] = entry;
            }
            for (int i = write; i < entityManagerTickCount; i++) {
                entityManagerTicks[i] = null;
            }
            entityManagerTickCount = write;
            return found;
        }

        private static boolean isNewerTickToken(long candidate, long current) {
            return (candidate - current) > 0L;
        }

        private void recordEntityManagerTickLocked(Object manager, long currentTick, long token) {
            int write = 0;
            ManagerTickEntry existing = null;
            for (int i = 0; i < entityManagerTickCount; i++) {
                ManagerTickEntry entry = entityManagerTicks[i];
                Object ref = entry.get();
                if (ref == null) {
                    continue;
                }
                if (ref == manager) {
                    if (isNewerTickToken(token, entry.lastToken)) {
                        entry.lastTick = currentTick;
                        entry.lastToken = token;
                    }
                    existing = entry;
                }
                entityManagerTicks[write++] = entry;
            }
            for (int i = write; i < entityManagerTickCount; i++) {
                entityManagerTicks[i] = null;
            }
            entityManagerTickCount = write;
            if (existing != null) {
                return;
            }
            if (entityManagerTickCount == MAX_TRACKED_ENTITY_MANAGERS) {
                System.arraycopy(entityManagerTicks, 1, entityManagerTicks, 0, MAX_TRACKED_ENTITY_MANAGERS - 1);
                entityManagerTickCount = MAX_TRACKED_ENTITY_MANAGERS - 1;
            } else if (entityManagerTickCount == entityManagerTicks.length) {
                int nextCap = Math.min(MAX_TRACKED_ENTITY_MANAGERS, entityManagerTicks.length << 1);
                entityManagerTicks = Arrays.copyOf(entityManagerTicks, nextCap);
            }
            entityManagerTicks[entityManagerTickCount++] = new ManagerTickEntry(manager, currentTick, token);
        }

        private void clearEntityManagerTicks() {
            synchronized (entityManagerTickLock) {
                Arrays.fill(entityManagerTicks, 0, entityManagerTickCount, null);
                entityManagerTickCount = 0;
                // Keep live in-flight reservations until their own finally blocks remove them so
                // disabling and re-enabling cannot allow concurrent execution of the same tick.
                // Advancing the generation ensures stale completions are not recorded on exit.
                entityManagerTickGeneration++;
            }
        }

        private RecipeThreadSlot storeThreadSlot(
            RecipeThreadSlot existing,
            long gen,
            long epoch,
            Object manager,
            int recipeTypeId,
            int width,
            int height,
            long ingredientKeyHash,
            long[] exactKey,
            int exactKeyOffset,
            int exactKeyLen,
            Object value,
            Optional<?> optional
        ) {
            RecipeThreadSlot target = existing;
            if (target == null) {
                target = new RecipeThreadSlot();
                recipeThreadSlot.set(target);
            }
            target.store(
                gen, epoch, manager, recipeTypeId, width, height, ingredientKeyHash,
                exactKey, exactKeyOffset, exactKeyLen, value, optional);
            return target;
        }

        private void recordFailure(String op, Throwable t) {
            if (t instanceof Error) {
                throw (Error) t;
            }
            errorCount.incrementAndGet();
            String msg = "ServerTickBridge." + op + " failed: " + t;
            lastError.set(msg);
            if (diag != null) {
                diag.warn("VESSEL_SERVER_BRIDGE_ERR", msg);
            }
        }

        private static Class<?> resolveClassOpt(
            SymbolTable symbols, ClassLoader loader, String mojangInternal, HostDiagRing diag
        ) {
            String obf = symbols.findClass(mojangInternal);
            if (obf == null) {
                return null;
            }
            try {
                return Class.forName(obf.replace('/', '.'), false, loader);
            } catch (ClassNotFoundException | LinkageError e) {
                if (diag != null) {
                    diag.info("VESSEL_SERVER_CLASS_MISS", "Class absent: " + mojangInternal + " (" + e + ")");
                }
                return null;
            }
        }

        private static MethodHandle bindMethodOpt(
            SymbolTable symbols,
            ClassLoader loader,
            MethodHandles.Lookup lookup,
            Class<?> ownerClass,
            String ownerInternal,
            String name,
            String mojangDesc,
            boolean isStatic,
            MethodType adapted,
            HostDiagRing diag
        ) {
            SymbolTable.Entry entry = symbols.findMethod(ownerInternal, name, mojangDesc);
            if (entry == null) {
                return null;
            }
            try {
                return symbols.bindMethod(loader, lookup, ownerInternal, name, mojangDesc, isStatic)
                    .asType(adapted);
            } catch (IllegalStateException ex) {
                if (!(ex.getCause() instanceof IllegalAccessException)) {
                    if (diag != null) {
                        diag.info("VESSEL_SERVER_METHOD_MISS", ex.getMessage());
                    }
                    return null;
                }
                String obfDesc = entry.desc().isEmpty() ? mojangDesc : entry.desc();
                try {
                    Class<?>[] params = MethodType.fromMethodDescriptorString(obfDesc, loader).parameterArray();
                    Method m = findDeclaredMethod(ownerClass, entry.name(), params, isStatic);
                    if (m == null) {
                        return null;
                    }
                    m.setAccessible(true);
                    return MethodHandles.lookup().unreflect(m).asType(adapted);
                } catch (ReflectiveOperationException | WrongMethodTypeException
                    | TypeNotPresentException | IllegalArgumentException | SecurityException
                    | LinkageError e) {
                    if (diag != null) {
                        diag.info("VESSEL_SERVER_METHOD_FAIL",
                            "Cannot bind " + ownerInternal + "." + name + mojangDesc + ": " + e);
                    }
                    return null;
                }
            } catch (RuntimeException e) {
                if (diag != null) {
                    diag.info("VESSEL_SERVER_METHOD_FAIL",
                        "Cannot adapt " + ownerInternal + "." + name + mojangDesc + ": " + e);
                }
                return null;
            }
        }

        private static Method findDeclaredMethod(
            Class<?> start, String name, Class<?>[] params, boolean isStatic
        ) {
            for (Class<?> cur = start; cur != null; cur = cur.getSuperclass()) {
                try {
                    Method m = cur.getDeclaredMethod(name, params);
                    if (Modifier.isStatic(m.getModifiers()) == isStatic) {
                        return m;
                    }
                } catch (NoSuchMethodException ignored) {
                    // Walk superclass chain for inherited declarations.
                }
            }
            return null;
        }
    }

    // -------------------------------------------------------------------------
    // Primitive hashing & validation helpers
    // -------------------------------------------------------------------------

    private static void validateMaxEntries(String name, int maxEntries) {
        if (maxEntries < 1 || maxEntries > MAX_TABLE_ENTRIES) {
            throw new IllegalArgumentException(
                name + " must be in 1.." + MAX_TABLE_ENTRIES + ", got " + maxEntries
            );
        }
    }

    private static int nextPowerOfTwo(int value) {
        int v = value - 1;
        v |= v >>> 1;
        v |= v >>> 2;
        v |= v >>> 4;
        v |= v >>> 8;
        v |= v >>> 16;
        return v + 1;
    }

    private static long mix64(long z) {
        z = (z ^ (z >>> 30)) * 0xBF58476D1CE4E5B9L;
        z = (z ^ (z >>> 27)) * 0x94D049BB133111EBL;
        return z ^ (z >>> 31);
    }

    private static int fold64(long z) {
        return (int) (z ^ (z >>> 32));
    }

    private static int hashPair(int a, int b) {
        return fold64(mix64(((long) a << 32) ^ (b & 0xFFFFFFFFL)));
    }

    private static int hashCoord4(int a, int b, int c, int d) {
        long h = mix64((((long) a << 32) ^ (b & 0xFFFFFFFFL)) ^ 0x9E3779B97F4A7C15L);
        h ^= ((long) c << 32) ^ (d & 0xFFFFFFFFL);
        return fold64(mix64(h ^ 0xBF58476D1CE4E5B9L));
    }
}
