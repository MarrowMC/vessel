package com.marrow.hostcore;

import com.marrow.bridge.MarrowBridge;
import java.util.concurrent.atomic.AtomicLong;

/**
 * Thin, zero-allocation, JIT-inlineable static JVM hook facade connecting vanilla Minecraft
 * hot loops (1.7.10, 1.21.1, and 26.1.2) to Vessel optimization engines.
 *
 * <p>When {@link #ENABLED} is {@code false}, every public {@code INVOKESTATIC} entry point
 * returns its fail-open default immediately in a single predicted-not-taken branch without
 * allocating, locking, or mutating counters. Public entry points delegate enabled work to
 * small private helpers so HotSpot C2 can inline the disabled fast path unconditionally.
 *
 * <p>Individual optimizations are gated by the volatile {@link #featureMask} bitmask so any
 * subsystem can be toggled live for A/B bisection. Optional JVM engines (such as quad vertex
 * interning, dynamic frame pacing, and external render-factor caching) plug in via lightweight
 * interfaces without introducing compile-time or circular dependencies.
 *
 * <p>Framing and rendering hooks ({@link #beginFrame}, {@link #shouldRenderEntity},
 * {@link #shouldRenderBlockEntity}, {@link #shouldRenderSection},
 * {@link #shouldRecomputeLightmap}, {@link #shouldRecomputeFog}, {@link #shouldRecomputeSky})
 * store their per-frame frustum and dirty-key state in a reusable {@link ThreadLocal} holder.
 * All telemetry counters use {@link AtomicLong} with a reset-generation sequence check so
 * cross-thread {@link #snapshot()} calls never observe torn or stale 64-bit values, and the
 * CaveGraph visibility bitset snapshot is published via a single lock-free {@code volatile}
 * reference.
 */
public final class VesselPatchHooks {
    /** Per-subsystem mask bit enabling entity frustum and optional CaveGraph culling. */
    public static final int MASK_ENTITY_CULL = 1 << 0;
    /** Per-subsystem mask bit enabling block-entity frustum and optional CaveGraph culling. */
    public static final int MASK_BE_CULL = 1 << 1;
    /** Per-subsystem mask bit enabling chunk-section frustum and optional CaveGraph culling. */
    public static final int MASK_SECTION_CULL = 1 << 2;
    /** Per-subsystem mask bit enabling dirty-key lightmap recomputation skipping. */
    public static final int MASK_LIGHTMAP_CACHE = 1 << 3;
    /** Per-subsystem mask bit enabling dirty-key fog recomputation skipping. */
    public static final int MASK_FOG_CACHE = 1 << 4;
    /** Per-subsystem mask bit enabling quad vertex array interning via {@link QuadInterner}. */
    public static final int MASK_QUAD_INTERN = 1 << 5;
    /** Per-subsystem mask bit enabling empty-section random-tick skipping. */
    public static final int MASK_RANDOM_TICK = 1 << 6;
    /** Per-subsystem mask bit enabling immediate-mode draw batching. */
    public static final int MASK_IMMEDIATE_BATCH = 1 << 7;
    /**
     * Per-subsystem mask bit enabling CaveGraph visibility-bitset checks inside
     * {@link #shouldRenderEntity}, {@link #shouldRenderBlockEntity}, and
     * {@link #shouldRenderSection} when their respective cull bits are also set.
     */
    public static final int MASK_CAVE_GRAPH = 1 << 8;
    /** Per-subsystem mask bit enabling dirty-key sky recomputation skipping. */
    public static final int MASK_SKY_CACHE = 1 << 9;
    /** Per-subsystem mask bit enabling idle/unfocused frame pacing via {@link FramePacer}. */
    public static final int MASK_FRAME_PACER = 1 << 10;

    /** Combined bitmask covering every toggleable subsystem in {@link VesselPatchHooks}. */
    public static final int MASK_ALL = MASK_ENTITY_CULL
        | MASK_BE_CULL
        | MASK_SECTION_CULL
        | MASK_LIGHTMAP_CACHE
        | MASK_FOG_CACHE
        | MASK_QUAD_INTERN
        | MASK_RANDOM_TICK
        | MASK_IMMEDIATE_BATCH
        | MASK_CAVE_GRAPH
        | MASK_SKY_CACHE
        | MASK_FRAME_PACER;

    private static final int RENDER_FACTOR_CACHE_MASK =
        MASK_LIGHTMAP_CACHE | MASK_FOG_CACHE | MASK_SKY_CACHE;

    /** Cull flag alias matching {@link VesselAotRuntime#CULL_FLAG_NONE}. */
    public static final int CULL_FLAG_NONE = VesselAotRuntime.CULL_FLAG_NONE;
    /** Cull flag alias matching {@link VesselAotRuntime#CULL_FLAG_GLOWING}. */
    public static final int CULL_FLAG_GLOWING = VesselAotRuntime.CULL_FLAG_GLOWING;
    /** Cull flag alias matching {@link VesselAotRuntime#CULL_FLAG_BEACON}. */
    public static final int CULL_FLAG_BEACON = VesselAotRuntime.CULL_FLAG_BEACON;
    /** Cull flag alias matching {@link VesselAotRuntime#CULL_FLAG_BOSS}. */
    public static final int CULL_FLAG_BOSS = VesselAotRuntime.CULL_FLAG_BOSS;
    /** Cull flag alias matching {@link VesselAotRuntime#CULL_FLAG_ALWAYS_VISIBLE}. */
    public static final int CULL_FLAG_ALWAYS_VISIBLE = VesselAotRuntime.CULL_FLAG_ALWAYS_VISIBLE;
    /** Cull flag alias matching {@link VesselAotRuntime#CULL_FLAG_END_PORTAL}. */
    public static final int CULL_FLAG_END_PORTAL = VesselAotRuntime.CULL_FLAG_END_PORTAL;
    /** Cull flag alias matching {@link VesselAotRuntime#CULL_FLAG_TRANSPARENT}. */
    public static final int CULL_FLAG_TRANSPARENT = VesselAotRuntime.CULL_FLAG_TRANSPARENT;
    /** Cull flag alias matching {@link VesselAotRuntime#CULL_FLAG_CHUNK_BORDER_LEAF}. */
    public static final int CULL_FLAG_CHUNK_BORDER_LEAF = VesselAotRuntime.CULL_FLAG_CHUNK_BORDER_LEAF;
    /** Cull flag bit for targets with {@code shouldRenderOffScreen} or {@code noCulling} set. */
    public static final int CULL_FLAG_SHOULD_RENDER_OFF_SCREEN = 1 << 7;
    /** Cull flag bit for leashed entities or entities holding a leash. */
    public static final int CULL_FLAG_LEASHED = 1 << 8;
    /** Combined exempt-flag mask including {@link VesselAotRuntime#CULL_FLAG_EXEMPT_MASK}, off-screen, and leashed bits. */
    public static final int CULL_FLAG_EXEMPT_MASK = VesselAotRuntime.CULL_FLAG_EXEMPT_MASK
        | CULL_FLAG_SHOULD_RENDER_OFF_SCREEN
        | CULL_FLAG_LEASHED;

    /**
     * Maximum number of chunk sections accepted in a CaveGraph visibility snapshot
     * (1,048,576 sections = 128 KiB packed, matching {@code perf_terrain} and {@code entitycull}).
     */
    public static final int MAX_VISIBLE_GRID_SECTIONS = 1_048_576;

    /**
     * Maximum number of chunk sections an entity AABB may span before CaveGraph lookup fails
     * open to {@code true} (2x2x2 corner, matching {@code entitycull.MAX_BFS_AABB_SECTIONS}).
     */
    public static final int MAX_ENTITY_CAVE_SECTIONS = 8;

    private static final double INV_SECTION_EXTENT = 0.0625d;
    private static final long MAX_LOGGED_ERRORS = 16L;

    /**
     * Master volatile gate controlling all hooks. Defaults to {@code false} so bare Marrow
     * pays only a single predicted-not-taken branch per hook site.
     */
    public static volatile boolean ENABLED = false;

    /**
     * Active per-subsystem optimization bitmask. Defaults to {@link #MASK_ALL}. Prefer
     * {@link #setFeatureMask(int)}, {@link #enableFeature(int)}, or {@link #disableFeature(int)}
     * when updating from a control-plane thread so affected render-factor caches invalidate
     * cleanly.
     */
    public static volatile int featureMask = MASK_ALL;

    static final Object CONFIG_LOCK = new Object();
    private static final Object COUNTER_LOCK = new Object();
    private static final int SNAPSHOT_SPIN_ATTEMPTS = 8;

    private static volatile VisibleSectionGrid visibleSectionGrid;
    private static volatile QuadInterner quadInterner;
    private static volatile FramePacer framePacer;
    private static volatile RenderFactorCache renderFactorCache;

    private static final AtomicLong FRAME_GENERATION = new AtomicLong(1L);
    private static final AtomicLong LIGHTMAP_GENERATION = new AtomicLong(1L);
    private static final AtomicLong FOG_GENERATION = new AtomicLong(1L);
    private static final AtomicLong SKY_GENERATION = new AtomicLong(1L);
    private static final AtomicLong DIRECT_GATE_VERSION = new AtomicLong();
    private static final AtomicLong COUNTER_RESET_GEN = new AtomicLong();

    private static final ThreadLocal<FrameState> FRAME_STATE = new ThreadLocal<FrameState>() {
        @Override
        protected FrameState initialValue() {
            return new FrameState();
        }
    };

    // Cross-thread-safe telemetry counters.
    private static final AtomicLong ENTITIES_TESTED = new AtomicLong();
    private static final AtomicLong ENTITIES_CULLED = new AtomicLong();
    private static final AtomicLong BLOCK_ENTITIES_TESTED = new AtomicLong();
    private static final AtomicLong BLOCK_ENTITIES_CULLED = new AtomicLong();
    private static final AtomicLong SECTIONS_TESTED = new AtomicLong();
    private static final AtomicLong SECTIONS_CULLED = new AtomicLong();
    private static final AtomicLong LIGHTMAP_SKIPS = new AtomicLong();
    private static final AtomicLong FOG_SKIPS = new AtomicLong();
    private static final AtomicLong SKY_SKIPS = new AtomicLong();
    private static final AtomicLong QUADS_INTERNED = new AtomicLong();
    private static final AtomicLong RANDOM_TICK_SKIPS = new AtomicLong();

    static final class GateState {
        final boolean enabled;
        final int featureMask;
        final long directGateVersion;

        GateState(boolean enabled, int featureMask, long directGateVersion) {
            this.enabled = enabled;
            this.featureMask = featureMask;
            this.directGateVersion = directGateVersion;
        }
    }

    static final class GateUpdateResult {
        final boolean notifyCache;
        final long directGateVersion;

        GateUpdateResult(boolean notifyCache, long directGateVersion) {
            this.notifyCache = notifyCache;
            this.directGateVersion = directGateVersion;
        }
    }

    private static final AtomicLong ERROR_COUNT = new AtomicLong();
    private static volatile Throwable lastError;

    /**
     * Optional delegate that canonicalizes immutable packed quad vertex arrays (for example
     * {@code BakedQuad.vertices}) during model loading or baking.
     */
    @FunctionalInterface
    public interface QuadInterner {
        /**
         * Returns a canonical {@code int[]} with identical contents to {@code vertices}, or
         * {@code vertices} itself if not deduplicated.
         */
        int[] intern(int[] vertices);
    }

    /**
     * Optional delegate that computes idle/unfocused frame sleep intervals in nanoseconds.
     */
    @FunctionalInterface
    public interface FramePacer {
        /**
         * Returns the desired sleep duration in nanoseconds ({@code <= 0} means do not sleep).
         */
        long computeFrameSleepNs(
            boolean focused,
            boolean minimized,
            boolean hovered,
            boolean worldLoading,
            boolean benchmarkMode,
            double secondsSinceInput
        );
    }

    /**
     * Optional delegate overriding the built-in dirty-key lightmap, fog, and sky caches.
     */
    public interface RenderFactorCache {
        /** Returns {@code true} when the lightmap must be recomputed for {@code envKey}. */
        boolean shouldRecomputeLightmap(long envKey);

        /** Returns {@code true} when fog parameters must be recomputed for {@code envKey}. */
        boolean shouldRecomputeFog(long envKey);

        /** Returns {@code true} when sky color must be recomputed for {@code envKey}. */
        boolean shouldRecomputeSky(long envKey);

        /** Invalidates all retained render-factor cache entries. */
        default void invalidateAll() {
        }
    }

    /** Immutable snapshot of {@link VesselPatchHooks} telemetry counters and gate state. */
    public static final class TelemetrySnapshot {
        private final long entitiesTested;
        private final long entitiesCulled;
        private final long blockEntitiesTested;
        private final long blockEntitiesCulled;
        private final long sectionsTested;
        private final long sectionsCulled;
        private final long lightmapSkips;
        private final long fogSkips;
        private final long skySkips;
        private final long quadsInterned;
        private final long randomTickSkips;
        private final boolean enabled;
        private final int featureMask;

        TelemetrySnapshot(
            long entitiesTested,
            long entitiesCulled,
            long blockEntitiesTested,
            long blockEntitiesCulled,
            long sectionsTested,
            long sectionsCulled,
            long lightmapSkips,
            long fogSkips,
            long skySkips,
            long quadsInterned,
            long randomTickSkips,
            boolean enabled,
            int featureMask
        ) {
            this.entitiesTested = entitiesTested;
            this.entitiesCulled = entitiesCulled;
            this.blockEntitiesTested = blockEntitiesTested;
            this.blockEntitiesCulled = blockEntitiesCulled;
            this.sectionsTested = sectionsTested;
            this.sectionsCulled = sectionsCulled;
            this.lightmapSkips = lightmapSkips;
            this.fogSkips = fogSkips;
            this.skySkips = skySkips;
            this.quadsInterned = quadsInterned;
            this.randomTickSkips = randomTickSkips;
            this.enabled = enabled;
            this.featureMask = featureMask;
        }

        /** Returns total entities tested while {@link #MASK_ENTITY_CULL} was active. */
        public long entitiesTested() { return entitiesTested; }
        /** Returns total entities culled by frustum or CaveGraph checks. */
        public long entitiesCulled() { return entitiesCulled; }
        /** Returns total block entities tested while {@link #MASK_BE_CULL} was active. */
        public long blockEntitiesTested() { return blockEntitiesTested; }
        /** Returns total block entities culled by frustum or CaveGraph checks. */
        public long blockEntitiesCulled() { return blockEntitiesCulled; }
        /** Returns total chunk sections tested while {@link #MASK_SECTION_CULL} was active. */
        public long sectionsTested() { return sectionsTested; }
        /** Returns total chunk sections culled by frustum or CaveGraph checks. */
        public long sectionsCulled() { return sectionsCulled; }
        /** Returns total lightmap recomputations skipped on matching environment keys. */
        public long lightmapSkips() { return lightmapSkips; }
        /** Returns total fog recomputations skipped on matching environment keys. */
        public long fogSkips() { return fogSkips; }
        /** Returns total sky recomputations skipped on matching environment keys. */
        public long skySkips() { return skySkips; }
        /**
         * Returns total quad vertex arrays replaced by a distinct canonical instance from the
         * registered {@link QuadInterner}.
         */
        public long quadsInterned() { return quadsInterned; }
        /** Returns total empty chunk sections skipped by {@link #shouldRandomTickSection(int)}. */
        public long randomTickSkips() { return randomTickSkips; }
        /** Returns the sampled value of {@link #ENABLED}. */
        public boolean enabled() { return enabled; }
        /** Returns the sampled value of {@link #featureMask}. */
        public int featureMask() { return featureMask; }

        @Override
        public String toString() {
            return "TelemetrySnapshot{enabled=" + enabled
                + ", featureMask=0x" + Integer.toHexString(featureMask)
                + ", entities=" + entitiesCulled + "/" + entitiesTested
                + ", blockEntities=" + blockEntitiesCulled + "/" + blockEntitiesTested
                + ", sections=" + sectionsCulled + "/" + sectionsTested
                + ", lightmapSkips=" + lightmapSkips
                + ", fogSkips=" + fogSkips
                + ", skySkips=" + skySkips
                + ", quadsInterned=" + quadsInterned
                + ", randomTickSkips=" + randomTickSkips
                + "}";
        }
    }

    private static final class FrameState {
        final float[] planes = new float[24];
        long frameGeneration;
        long frameIndex;
        int dim;
        boolean hasDim;
        boolean frustumValid;
        double camX;
        double camY;
        double camZ;
        int camSx;
        int camSy;
        int camSz;
        long lightmapGen;
        long lightmapKey;
        long fogGen;
        long fogKey;
        long skyGen;
        long skyKey;

        FrameState() {
        }
    }

    private static final class VisibleSectionGrid {
        final int originSx;
        final int originSy;
        final int originSz;
        final int sizeX;
        final int sizeY;
        final int sizeZ;
        final long[] bits;

        VisibleSectionGrid(
            int originSx,
            int originSy,
            int originSz,
            int sizeX,
            int sizeY,
            int sizeZ,
            long[] bits
        ) {
            this.originSx = originSx;
            this.originSy = originSy;
            this.originSz = originSz;
            this.sizeX = sizeX;
            this.sizeY = sizeY;
            this.sizeZ = sizeZ;
            this.bits = bits;
        }

        boolean isVisibleOrOutside(int sx, int sy, int sz) {
            long dx = (long) sx - (long) originSx;
            long dy = (long) sy - (long) originSy;
            long dz = (long) sz - (long) originSz;
            if (dx < 0L || dy < 0L || dz < 0L || dx >= sizeX || dy >= sizeY || dz >= sizeZ) {
                return true;
            }
            int slot = (int) ((dy * (long) sizeZ + dz) * (long) sizeX + dx);
            return (bits[slot >>> 6] & (1L << (slot & 63))) != 0L;
        }

        boolean isAnySectionVisibleOrOutside(
            int minSx,
            int minSy,
            int minSz,
            int maxSx,
            int maxSy,
            int maxSz
        ) {
            long spanX = (long) maxSx - (long) minSx + 1L;
            long spanY = (long) maxSy - (long) minSy + 1L;
            long spanZ = (long) maxSz - (long) minSz + 1L;
            if (spanX > MAX_ENTITY_CAVE_SECTIONS
                || spanY > MAX_ENTITY_CAVE_SECTIONS
                || spanZ > MAX_ENTITY_CAVE_SECTIONS
                || spanX * spanY * spanZ > MAX_ENTITY_CAVE_SECTIONS) {
                return true;
            }
            for (int sy = minSy; ; sy++) {
                for (int sz = minSz; ; sz++) {
                    for (int sx = minSx; ; sx++) {
                        if (isVisibleOrOutside(sx, sy, sz)) {
                            return true;
                        }
                        if (sx == maxSx) {
                            break;
                        }
                    }
                    if (sz == maxSz) {
                        break;
                    }
                }
                if (sy == maxSy) {
                    break;
                }
            }
            return false;
        }
    }

    private VesselPatchHooks() {
    }

    // -------------------------------------------------------------------------
    // Gate and feature-mask control
    // -------------------------------------------------------------------------

    /**
     * Enables or disables all hooks globally. Invalidates render-factor caches whenever the
     * enabled state changes so stale keys from before a disabled interval are never reused.
     */
    public static void setEnabled(boolean enabled) {
        boolean changed;
        synchronized (CONFIG_LOCK) {
            changed = ENABLED != enabled;
            if (changed) {
                FRAME_GENERATION.incrementAndGet();
                DIRECT_GATE_VERSION.incrementAndGet();
            }
            ENABLED = enabled;
        }
        if (changed) {
            invalidateRenderFactorCaches();
        }
    }

    /** Returns {@code true} when the global {@link #ENABLED} gate is set. */
    public static boolean isEnabled() {
        return ENABLED;
    }

    /**
     * Replaces {@link #featureMask} with {@code mask & MASK_ALL} and invalidates only the
     * render-factor caches whose mask bits changed.
     */
    public static void setFeatureMask(int mask) {
        int normalized = mask & MASK_ALL;
        int prev;
        synchronized (CONFIG_LOCK) {
            prev = featureMask;
            featureMask = normalized;
            if (prev != normalized) {
                DIRECT_GATE_VERSION.incrementAndGet();
            }
        }
        invalidateChangedCacheBits(prev ^ normalized);
    }

    /** Sets every bit present in {@code mask & MASK_ALL} atomically. */
    public static void enableFeature(int mask) {
        int bits = mask & MASK_ALL;
        int prev;
        int next;
        synchronized (CONFIG_LOCK) {
            prev = featureMask;
            next = prev | bits;
            featureMask = next;
            if (prev != next) {
                DIRECT_GATE_VERSION.incrementAndGet();
            }
        }
        invalidateChangedCacheBits(prev ^ next);
    }

    /** Clears every bit present in {@code mask & MASK_ALL} atomically. */
    public static void disableFeature(int mask) {
        int bits = mask & MASK_ALL;
        int prev;
        int next;
        synchronized (CONFIG_LOCK) {
            prev = featureMask;
            next = prev & ~bits;
            featureMask = next;
            if (prev != next) {
                DIRECT_GATE_VERSION.incrementAndGet();
            }
        }
        invalidateChangedCacheBits(prev ^ next);
    }

    static long directGateVersion() {
        return DIRECT_GATE_VERSION.get();
    }

    static GateState readGateState() {
        synchronized (CONFIG_LOCK) {
            return new GateState(ENABLED, featureMask, DIRECT_GATE_VERSION.get());
        }
    }

    static GateUpdateResult updateGateStateNoNotify(boolean enabled, int mask, boolean invalidateAll) {
        int normalized = mask & MASK_ALL;
        boolean enabledChanged;
        int changedBits;
        long directVer;
        synchronized (CONFIG_LOCK) {
            enabledChanged = ENABLED != enabled;
            int prevMask = featureMask;
            changedBits = prevMask ^ normalized;
            if (enabled && enabledChanged) {
                FRAME_GENERATION.incrementAndGet();
                featureMask = normalized;
                ENABLED = true;
            } else if (!enabled && enabledChanged) {
                ENABLED = false;
                featureMask = normalized;
                FRAME_GENERATION.incrementAndGet();
            } else {
                featureMask = normalized;
            }
            directVer = DIRECT_GATE_VERSION.get();
        }
        boolean notify;
        if (invalidateAll) {
            visibleSectionGrid = null;
            FRAME_GENERATION.incrementAndGet();
            LIGHTMAP_GENERATION.incrementAndGet();
            FOG_GENERATION.incrementAndGet();
            SKY_GENERATION.incrementAndGet();
            notify = true;
        } else if (enabledChanged) {
            LIGHTMAP_GENERATION.incrementAndGet();
            FOG_GENERATION.incrementAndGet();
            SKY_GENERATION.incrementAndGet();
            notify = true;
        } else {
            notify = invalidateChangedCacheBitsNoNotify(changedBits);
        }
        return new GateUpdateResult(notify, directVer);
    }

    /** Returns the current {@link #featureMask}. */
    public static int featureMask() {
        return featureMask;
    }

    /** Returns {@code true} when every bit in {@code mask} is currently set in {@link #featureMask}. */
    public static boolean isFeatureEnabled(int mask) {
        return mask != 0 && (featureMask & mask) == mask;
    }

    /** Returns {@code true} when hooks are enabled and {@link #MASK_IMMEDIATE_BATCH} is set. */
    public static boolean shouldBatchImmediate() {
        return ENABLED && (featureMask & MASK_IMMEDIATE_BATCH) != 0;
    }

    // -------------------------------------------------------------------------
    // Hot-path INVOKESTATIC entry points
    // -------------------------------------------------------------------------

    /**
     * Updates the current thread's reusable camera-relative frustum and camera section for the
     * upcoming frame. Automatically invalidates visibility and render-factor caches when
     * {@code dim} changes relative to the previous frame.
     */
    public static void beginFrame(
        int dim,
        double camX,
        double camY,
        double camZ,
        float yawDeg,
        float pitchDeg,
        float fovDeg,
        float aspect,
        float near,
        float far,
        long frameIndex
    ) {
        if (!ENABLED) {
            return;
        }
        beginFrameEnabled(dim, camX, camY, camZ, yawDeg, pitchDeg, fovDeg, aspect, near, far, frameIndex);
    }

    private static void beginFrameEnabled(
        int dim,
        double camX,
        double camY,
        double camZ,
        float yawDeg,
        float pitchDeg,
        float fovDeg,
        float aspect,
        float near,
        float far,
        long frameIndex
    ) {
        FrameState state = FRAME_STATE.get();
        long curFrameGen = FRAME_GENERATION.get();
        if (state.frameGeneration != curFrameGen) {
            state.frameGeneration = curFrameGen;
            state.hasDim = false;
            state.frustumValid = false;
            state.lightmapGen = 0L;
            state.fogGen = 0L;
            state.skyGen = 0L;
        }
        state.frameIndex = frameIndex;
        if (!state.hasDim) {
            state.dim = dim;
            state.hasDim = true;
        } else if (state.dim != dim) {
            state.dim = dim;
            state.lightmapGen = 0L;
            state.fogGen = 0L;
            state.skyGen = 0L;
            state.frameGeneration = invalidateAllInternal();
        }
        if (!Double.isFinite(camX) || !Double.isFinite(camY) || !Double.isFinite(camZ)) {
            state.frustumValid = false;
            return;
        }
        double csxD = Math.floor(camX * INV_SECTION_EXTENT);
        double csyD = Math.floor(camY * INV_SECTION_EXTENT);
        double cszD = Math.floor(camZ * INV_SECTION_EXTENT);
        if (!inIntRange(csxD) || !inIntRange(csyD) || !inIntRange(cszD)) {
            state.frustumValid = false;
            return;
        }
        state.camX = camX;
        state.camY = camY;
        state.camZ = camZ;
        state.camSx = (int) csxD;
        state.camSy = (int) csyD;
        state.camSz = (int) cszD;
        state.frustumValid = VesselAotRuntime.frustumFromCameraPose(
            yawDeg, pitchDeg, fovDeg, aspect, near, far, state.planes
        );
    }

    /**
     * Returns {@code true} when an entity with world-space AABB
     * {@code [minX, minY, minZ]..[maxX, maxY, maxZ]} should be rendered.
     *
     * <p>Fails open to {@code true} when disabled, when {@link #MASK_ENTITY_CULL} is cleared,
     * when {@code cullFlags} sets any bit in {@link #CULL_FLAG_EXEMPT_MASK}, when bounds are
     * non-finite or inverted, when no valid frustum is active, or when the AABB intersects the
     * 1-section immediate-proximity neighborhood around the camera.
     */
    public static boolean shouldRenderEntity(
        double minX,
        double minY,
        double minZ,
        double maxX,
        double maxY,
        double maxZ,
        int cullFlags
    ) {
        if (!ENABLED) {
            return true;
        }
        return shouldRenderEntityEnabled(minX, minY, minZ, maxX, maxY, maxZ, cullFlags);
    }

    private static boolean shouldRenderEntityEnabled(
        double minX,
        double minY,
        double minZ,
        double maxX,
        double maxY,
        double maxZ,
        int cullFlags
    ) {
        int mask = featureMask;
        if ((mask & MASK_ENTITY_CULL) == 0) {
            return true;
        }
        ENTITIES_TESTED.incrementAndGet();
        if ((cullFlags & CULL_FLAG_EXEMPT_MASK) != 0) {
            return true;
        }
        if (!Double.isFinite(minX) || !Double.isFinite(minY) || !Double.isFinite(minZ)
            || !Double.isFinite(maxX) || !Double.isFinite(maxY) || !Double.isFinite(maxZ)
            || minX > maxX || minY > maxY || minZ > maxZ) {
            return true;
        }
        FrameState state = FRAME_STATE.get();
        if (state.frameGeneration != FRAME_GENERATION.get() || !state.frustumValid) {
            return true;
        }
        double minSxD = Math.floor(minX * INV_SECTION_EXTENT);
        double minSyD = Math.floor(minY * INV_SECTION_EXTENT);
        double minSzD = Math.floor(minZ * INV_SECTION_EXTENT);
        double maxSxD = Math.floor(maxX * INV_SECTION_EXTENT);
        double maxSyD = Math.floor(maxY * INV_SECTION_EXTENT);
        double maxSzD = Math.floor(maxZ * INV_SECTION_EXTENT);
        if (!inIntRange(minSxD) || !inIntRange(minSyD) || !inIntRange(minSzD)
            || !inIntRange(maxSxD) || !inIntRange(maxSyD) || !inIntRange(maxSzD)) {
            return true;
        }
        int minSx = (int) minSxD;
        int minSy = (int) minSyD;
        int minSz = (int) minSzD;
        int maxSx = (int) maxSxD;
        int maxSy = (int) maxSyD;
        int maxSz = (int) maxSzD;
        if (overlapsOneSection(minSx, maxSx, state.camSx)
            && overlapsOneSection(minSy, maxSy, state.camSy)
            && overlapsOneSection(minSz, maxSz, state.camSz)) {
            return true;
        }
        if (!VesselAotRuntime.isAabbVisibleCameraRelative(
            state.planes,
            minX, minY, minZ,
            maxX, maxY, maxZ,
            state.camX, state.camY, state.camZ,
            0.0d,
            cullFlags
        )) {
            ENTITIES_CULLED.incrementAndGet();
            return false;
        }
        if ((mask & MASK_CAVE_GRAPH) != 0) {
            VisibleSectionGrid grid = visibleSectionGrid;
            if (grid != null && !grid.isAnySectionVisibleOrOutside(minSx, minSy, minSz, maxSx, maxSy, maxSz)) {
                ENTITIES_CULLED.incrementAndGet();
                return false;
            }
        }
        return true;
    }

    /**
     * Returns {@code true} when a block entity at block coordinates {@code (bx, by, bz)} should
     * be rendered.
     *
     * <p>Applies the same fail-open guarantees as {@link #shouldRenderEntity}, including the
     * 1-section immediate-proximity guard and unconditional exemptions for beacons, end portals,
     * bosses, glowing, and always-visible targets.
     */
    public static boolean shouldRenderBlockEntity(int bx, int by, int bz, int cullFlags) {
        if (!ENABLED) {
            return true;
        }
        return shouldRenderBlockEntityEnabled(bx, by, bz, cullFlags);
    }

    private static boolean shouldRenderBlockEntityEnabled(int bx, int by, int bz, int cullFlags) {
        int mask = featureMask;
        if ((mask & MASK_BE_CULL) == 0) {
            return true;
        }
        BLOCK_ENTITIES_TESTED.incrementAndGet();
        if ((cullFlags & CULL_FLAG_EXEMPT_MASK) != 0) {
            return true;
        }
        FrameState state = FRAME_STATE.get();
        if (state.frameGeneration != FRAME_GENERATION.get() || !state.frustumValid) {
            return true;
        }
        int sx = bx >> 4;
        int sy = by >> 4;
        int sz = bz >> 4;
        if (isWithinOneSection(sx, state.camSx)
            && isWithinOneSection(sy, state.camSy)
            && isWithinOneSection(sz, state.camSz)) {
            return true;
        }
        if (!VesselAotRuntime.isAabbVisibleCameraRelative(
            state.planes,
            bx, by, bz,
            (double) bx + 1.0d, (double) by + 1.0d, (double) bz + 1.0d,
            state.camX, state.camY, state.camZ,
            0.0d,
            cullFlags
        )) {
            BLOCK_ENTITIES_CULLED.incrementAndGet();
            return false;
        }
        if ((mask & MASK_CAVE_GRAPH) != 0) {
            VisibleSectionGrid grid = visibleSectionGrid;
            if (grid != null && !grid.isVisibleOrOutside(sx, sy, sz)) {
                BLOCK_ENTITIES_CULLED.incrementAndGet();
                return false;
            }
        }
        return true;
    }

    /**
     * Returns {@code true} when chunk section {@code (sx, sy, sz)} should be rendered, using
     * {@link VesselAotRuntime#isSectionVisible} with the 1/16-block
     * {@link VesselAotRuntime#CHUNK_BORDER_LEAF_PAD} followed by the optional CaveGraph
     * visibility bitset when {@link #MASK_CAVE_GRAPH} is set.
     */
    public static boolean shouldRenderSection(int sx, int sy, int sz) {
        if (!ENABLED) {
            return true;
        }
        return shouldRenderSectionEnabled(sx, sy, sz);
    }

    private static boolean shouldRenderSectionEnabled(int sx, int sy, int sz) {
        int mask = featureMask;
        if ((mask & MASK_SECTION_CULL) == 0) {
            return true;
        }
        SECTIONS_TESTED.incrementAndGet();
        FrameState state = FRAME_STATE.get();
        if (state.frameGeneration != FRAME_GENERATION.get() || !state.frustumValid) {
            return true;
        }
        if (!VesselAotRuntime.isSectionVisible(
            state.planes,
            sx, sy, sz,
            state.camX, state.camY, state.camZ,
            VesselAotRuntime.CHUNK_BORDER_LEAF_PAD
        )) {
            SECTIONS_CULLED.incrementAndGet();
            return false;
        }
        if ((mask & MASK_CAVE_GRAPH) != 0) {
            VisibleSectionGrid grid = visibleSectionGrid;
            if (grid != null && !grid.isVisibleOrOutside(sx, sy, sz)) {
                SECTIONS_CULLED.incrementAndGet();
                return false;
            }
        }
        return true;
    }

    /**
     * Returns {@code true} when the lightmap must be recomputed for {@code envKey} (first frame,
     * dimension switch, invalidation, or key change), or {@code false} on a steady match.
     */
    public static boolean shouldRecomputeLightmap(long envKey) {
        if (!ENABLED) {
            return true;
        }
        return shouldRecomputeLightmapEnabled(envKey);
    }

    private static boolean shouldRecomputeLightmapEnabled(long envKey) {
        if ((featureMask & MASK_LIGHTMAP_CACHE) == 0) {
            FRAME_STATE.get().lightmapGen = 0L;
            return true;
        }
        RenderFactorCache delegate = renderFactorCache;
        if (delegate != null) {
            try {
                if (!delegate.shouldRecomputeLightmap(envKey)) {
                    LIGHTMAP_SKIPS.incrementAndGet();
                    return false;
                }
                return true;
            } catch (Throwable t) {
                reportError("shouldRecomputeLightmap", t);
                return true;
            }
        }
        FrameState state = FRAME_STATE.get();
        long gen = LIGHTMAP_GENERATION.get();
        if (state.lightmapGen == gen && state.lightmapKey == envKey) {
            LIGHTMAP_SKIPS.incrementAndGet();
            return false;
        }
        state.lightmapGen = gen;
        state.lightmapKey = envKey;
        return true;
    }

    /**
     * Returns {@code true} when fog parameters must be recomputed for {@code envKey}, or
     * {@code false} on a steady match.
     */
    public static boolean shouldRecomputeFog(long envKey) {
        if (!ENABLED) {
            return true;
        }
        return shouldRecomputeFogEnabled(envKey);
    }

    private static boolean shouldRecomputeFogEnabled(long envKey) {
        if ((featureMask & MASK_FOG_CACHE) == 0) {
            FRAME_STATE.get().fogGen = 0L;
            return true;
        }
        RenderFactorCache delegate = renderFactorCache;
        if (delegate != null) {
            try {
                if (!delegate.shouldRecomputeFog(envKey)) {
                    FOG_SKIPS.incrementAndGet();
                    return false;
                }
                return true;
            } catch (Throwable t) {
                reportError("shouldRecomputeFog", t);
                return true;
            }
        }
        FrameState state = FRAME_STATE.get();
        long gen = FOG_GENERATION.get();
        if (state.fogGen == gen && state.fogKey == envKey) {
            FOG_SKIPS.incrementAndGet();
            return false;
        }
        state.fogGen = gen;
        state.fogKey = envKey;
        return true;
    }

    /**
     * Returns {@code true} when sky color must be recomputed for {@code envKey}, or
     * {@code false} on a steady match.
     */
    public static boolean shouldRecomputeSky(long envKey) {
        if (!ENABLED) {
            return true;
        }
        return shouldRecomputeSkyEnabled(envKey);
    }

    private static boolean shouldRecomputeSkyEnabled(long envKey) {
        if ((featureMask & MASK_SKY_CACHE) == 0) {
            FRAME_STATE.get().skyGen = 0L;
            return true;
        }
        RenderFactorCache delegate = renderFactorCache;
        if (delegate != null) {
            try {
                if (!delegate.shouldRecomputeSky(envKey)) {
                    SKY_SKIPS.incrementAndGet();
                    return false;
                }
                return true;
            } catch (Throwable t) {
                reportError("shouldRecomputeSky", t);
                return true;
            }
        }
        FrameState state = FRAME_STATE.get();
        long gen = SKY_GENERATION.get();
        if (state.skyGen == gen && state.skyKey == envKey) {
            SKY_SKIPS.incrementAndGet();
            return false;
        }
        state.skyGen = gen;
        state.skyKey = envKey;
        return true;
    }

    /**
     * Clears the active CaveGraph visibility snapshot, retires cached per-thread frustum planes
     * until the next {@link #beginFrame}, and invalidates all built-in and delegated render-factor
     * caches (lightmap, fog, and sky).
     */
    public static void invalidateAll() {
        invalidateAllInternal();
    }

    private static long invalidateAllInternal() {
        visibleSectionGrid = null;
        long nextGen = FRAME_GENERATION.incrementAndGet();
        invalidateRenderFactorCaches();
        return nextGen;
    }

    /**
     * Delegates {@code vertices} to the registered {@link QuadInterner} when enabled and
     * {@link #MASK_QUAD_INTERN} is set; otherwise returns {@code vertices} untouched.
     *
     * <p>Increments {@link TelemetrySnapshot#quadsInterned()} whenever the delegate returns a
     * non-null canonical array distinct from {@code vertices}. Fails open to {@code vertices}
     * if the delegate returns {@code null} or throws.
     */
    public static int[] internQuadVertices(int[] vertices) {
        if (!ENABLED) {
            return vertices;
        }
        return internQuadVerticesEnabled(vertices);
    }

    private static int[] internQuadVerticesEnabled(int[] vertices) {
        if (vertices == null || (featureMask & MASK_QUAD_INTERN) == 0) {
            return vertices;
        }
        QuadInterner interner = quadInterner;
        if (interner == null) {
            return vertices;
        }
        try {
            int[] canonical = interner.intern(vertices);
            if (canonical == null) {
                return vertices;
            }
            if (canonical != vertices) {
                QUADS_INTERNED.incrementAndGet();
            }
            return canonical;
        } catch (Throwable t) {
            reportError("internQuadVertices", t);
            return vertices;
        }
    }

    /**
     * Returns {@code true} when a chunk section with {@code nonEmptyTickableCount} tickable
     * blocks should execute random ticks. Returns {@code true} (fail-open) when disabled or
     * when {@link #MASK_RANDOM_TICK} is cleared; otherwise returns
     * {@code nonEmptyTickableCount > 0} and increments {@link TelemetrySnapshot#randomTickSkips()}
     * on skipped sections.
     */
    public static boolean shouldRandomTickSection(int nonEmptyTickableCount) {
        if (!ENABLED) {
            return true;
        }
        return shouldRandomTickSectionEnabled(nonEmptyTickableCount);
    }

    private static boolean shouldRandomTickSectionEnabled(int nonEmptyTickableCount) {
        if ((featureMask & MASK_RANDOM_TICK) == 0) {
            return true;
        }
        if (nonEmptyTickableCount > 0) {
            return true;
        }
        RANDOM_TICK_SKIPS.incrementAndGet();
        return false;
    }

    /**
     * Computes the idle/unfocused frame sleep duration in nanoseconds via the registered
     * {@link FramePacer}. Always returns {@code 0L} when disabled, when {@code benchmarkMode}
     * is {@code true}, when {@link #MASK_FRAME_PACER} is cleared, when no pacer is registered,
     * or when the pacer returns a non-positive value or throws.
     */
    public static long computeFrameSleepNs(
        boolean focused,
        boolean minimized,
        boolean hovered,
        boolean worldLoading,
        boolean benchmarkMode,
        double secondsSinceInput
    ) {
        if (!ENABLED || benchmarkMode) {
            return 0L;
        }
        return computeFrameSleepNsEnabled(focused, minimized, hovered, worldLoading, secondsSinceInput);
    }

    private static long computeFrameSleepNsEnabled(
        boolean focused,
        boolean minimized,
        boolean hovered,
        boolean worldLoading,
        double secondsSinceInput
    ) {
        if ((featureMask & MASK_FRAME_PACER) == 0) {
            return 0L;
        }
        FramePacer pacer = framePacer;
        if (pacer == null) {
            return 0L;
        }
        double safeIdle = Double.isFinite(secondsSinceInput) && secondsSinceInput > 0.0d
            ? secondsSinceInput
            : 0.0d;
        try {
            long sleepNs = pacer.computeFrameSleepNs(
                focused, minimized, hovered, worldLoading, false, safeIdle
            );
            return sleepNs > 0L ? sleepNs : 0L;
        } catch (Throwable t) {
            reportError("computeFrameSleepNs", t);
            return 0L;
        }
    }

    // -------------------------------------------------------------------------
    // CaveGraph visibility bitset snapshot
    // -------------------------------------------------------------------------

    /**
     * Atomically publishes a new packed CaveGraph visibility bitset snapshot via a single
     * {@code volatile} reference write.
     *
     * <p>Covers {@code [originSx..originSx+sizeX) x [originSy..originSy+sizeY) x
     * [originSz..originSz+sizeZ)} using the repository's canonical {@code (ly * sizeZ + lz) *
     * sizeX + lx} stride (matching {@code perf_terrain.SectionGrid} and
     * {@code entitycull.SectionVisBitset}). Bit {@code 1} means visible; bit {@code 0} means
     * occluded. Queries outside the box fail open to {@code true}.
     *
     * <p>If {@code bits} is {@code null}, any dimension is {@code <= 0}, the total section
     * count exceeds {@link #MAX_VISIBLE_GRID_SECTIONS}, or {@code bits.length} is smaller than
     * {@link #requiredVisibleGridWords(int, int, int)}, the snapshot is cleared to {@code null}
     * so all lookups fail open. Callers must not mutate {@code bits} after publishing it.
     */
    public static void setVisibleSectionGrid(
        int originSx,
        int originSy,
        int originSz,
        int sizeX,
        int sizeY,
        int sizeZ,
        long[] bits
    ) {
        int requiredWords = requiredVisibleGridWords(sizeX, sizeY, sizeZ);
        if (requiredWords <= 0 || bits == null || bits.length < requiredWords) {
            visibleSectionGrid = null;
            return;
        }
        visibleSectionGrid = new VisibleSectionGrid(
            originSx, originSy, originSz, sizeX, sizeY, sizeZ, bits
        );
    }

    /** Clears the active CaveGraph visibility snapshot so all lookups fail open. */
    public static void clearVisibleSectionGrid() {
        visibleSectionGrid = null;
    }

    /** Returns {@code true} when a CaveGraph visibility snapshot is currently attached. */
    public static boolean hasVisibleSectionGrid() {
        return visibleSectionGrid != null;
    }

    /**
     * Returns the number of {@code long} words required for a visibility bitset of dimensions
     * {@code (sizeX, sizeY, sizeZ)}, or {@code 0} if any dimension is non-positive or the
     * total section count exceeds {@link #MAX_VISIBLE_GRID_SECTIONS}.
     */
    public static int requiredVisibleGridWords(int sizeX, int sizeY, int sizeZ) {
        if (sizeX <= 0 || sizeY <= 0 || sizeZ <= 0) {
            return 0;
        }
        long xy = (long) sizeX * (long) sizeY;
        if (xy > MAX_VISIBLE_GRID_SECTIONS) {
            return 0;
        }
        long total = xy * (long) sizeZ;
        if (total > MAX_VISIBLE_GRID_SECTIONS) {
            return 0;
        }
        return (int) (((total - 1L) >>> 6) + 1L);
    }

    /**
     * Computes the canonical packed bit index {@code (ly * sizeZ + lz) * sizeX + lx} for world
     * section {@code (sx, sy, sz)} inside the box rooted at {@code (originSx, originSy, originSz)},
     * or {@code -1} if outside bounds or if the grid dimensions are invalid.
     */
    public static int sectionGridSlot(
        int originSx,
        int originSy,
        int originSz,
        int sizeX,
        int sizeY,
        int sizeZ,
        int sx,
        int sy,
        int sz
    ) {
        if (requiredVisibleGridWords(sizeX, sizeY, sizeZ) <= 0) {
            return -1;
        }
        long dx = (long) sx - (long) originSx;
        long dy = (long) sy - (long) originSy;
        long dz = (long) sz - (long) originSz;
        if (dx < 0L || dy < 0L || dz < 0L || dx >= sizeX || dy >= sizeY || dz >= sizeZ) {
            return -1;
        }
        return (int) ((dy * (long) sizeZ + dz) * (long) sizeX + dx);
    }

    // -------------------------------------------------------------------------
    // Lifecycle hooks
    // -------------------------------------------------------------------------

    /** Forwards chunk-section dirty notification to {@link VesselAotRuntime#onSectionDirty}. */
    public static void onSectionDirty(int dim, int sx, int sy, int sz) {
        VesselAotRuntime.onSectionDirty(dim, sx, sy, sz);
    }

    /** Forwards chunk-column unload notification to {@link VesselAotRuntime#onChunkUnload}. */
    public static void onChunkUnload(int dim, int cx, int cz) {
        VesselAotRuntime.onChunkUnload(dim, cx, cz);
    }

    /**
     * Evicts cached draw state for {@code dim}, clears the active CaveGraph visibility snapshot,
     * and invalidates all render-factor caches.
     */
    public static void onWorldUnload(int dim) {
        VesselAotRuntime.onWorldUnload(dim);
        invalidateAll();
    }

    /**
     * Clears cached draw state and visibility snapshots and invalidates all render-factor caches
     * across a resource-pack or shader reload.
     */
    public static void onResourceReload() {
        VesselAotRuntime.drawStateCache().clear();
        invalidateAll();
    }

    /**
     * Disables all hooks, clears the visibility snapshot, invalidates and detaches optional
     * delegates, retires per-thread frustum state, and shuts down {@link VesselAotRuntime}.
     * Telemetry counters remain readable until {@link #resetCounters()} is called.
     */
    public static void onShutdown() {
        synchronized (CONFIG_LOCK) {
            if (ENABLED) {
                DIRECT_GATE_VERSION.incrementAndGet();
            }
            ENABLED = false;
            FRAME_GENERATION.incrementAndGet();
        }
        visibleSectionGrid = null;
        quadInterner = null;
        framePacer = null;
        try {
            invalidateRenderFactorCaches();
        } finally {
            renderFactorCache = null;
            FRAME_STATE.remove();
            VesselAotRuntime.onShutdown();
        }
    }

    // -------------------------------------------------------------------------
    // Pluggable delegates
    // -------------------------------------------------------------------------

    /** Registers (or clears when {@code null}) the {@link QuadInterner} delegate. */
    public static void registerQuadInterner(QuadInterner interner) {
        quadInterner = interner;
    }

    /** Returns the currently registered {@link QuadInterner}, or {@code null}. */
    public static QuadInterner quadInterner() {
        return quadInterner;
    }

    /** Registers (or clears when {@code null}) the {@link FramePacer} delegate. */
    public static void registerFramePacer(FramePacer pacer) {
        framePacer = pacer;
    }

    /** Returns the currently registered {@link FramePacer}, or {@code null}. */
    public static FramePacer framePacer() {
        return framePacer;
    }

    /**
     * Registers (or clears when {@code null}) the {@link RenderFactorCache} delegate and
     * invalidates built-in dirty-key generations so switching back to {@code null} starts fresh.
     */
    public static void registerRenderFactorCache(RenderFactorCache cache) {
        renderFactorCache = cache;
        LIGHTMAP_GENERATION.incrementAndGet();
        FOG_GENERATION.incrementAndGet();
        SKY_GENERATION.incrementAndGet();
    }

    /** Returns the currently registered {@link RenderFactorCache}, or {@code null}. */
    public static RenderFactorCache renderFactorCache() {
        return renderFactorCache;
    }

    // -------------------------------------------------------------------------
    // Telemetry and diagnostics
    // -------------------------------------------------------------------------

    /** Returns an immutable snapshot of current telemetry counters and gate configuration. */
    public static TelemetrySnapshot snapshot() {
        for (int attempt = 0; attempt < SNAPSHOT_SPIN_ATTEMPTS; attempt++) {
            long genBefore = COUNTER_RESET_GEN.get();
            if ((genBefore & 1L) != 0L) {
                continue;
            }
            TelemetrySnapshot snap = captureSnapshot();
            if (genBefore == COUNTER_RESET_GEN.get()) {
                return snap;
            }
        }
        synchronized (COUNTER_LOCK) {
            return captureSnapshot();
        }
    }

    private static TelemetrySnapshot captureSnapshot() {
        boolean en = ENABLED;
        int mask = featureMask;
        // Read culled before tested so an atomic increment between reads never yields culled > tested.
        long ec = ENTITIES_CULLED.get();
        long et = ENTITIES_TESTED.get();
        long bec = BLOCK_ENTITIES_CULLED.get();
        long bet = BLOCK_ENTITIES_TESTED.get();
        long sc = SECTIONS_CULLED.get();
        long st = SECTIONS_TESTED.get();
        return new TelemetrySnapshot(
            et,
            Math.min(ec, et),
            bet,
            Math.min(bec, bet),
            st,
            Math.min(sc, st),
            LIGHTMAP_SKIPS.get(),
            FOG_SKIPS.get(),
            SKY_SKIPS.get(),
            QUADS_INTERNED.get(),
            RANDOM_TICK_SKIPS.get(),
            en,
            mask
        );
    }

    /** Resets all telemetry counters to {@code 0} without changing gates or delegates. */
    public static void resetCounters() {
        synchronized (COUNTER_LOCK) {
            COUNTER_RESET_GEN.incrementAndGet();
            try {
                ENTITIES_TESTED.set(0L);
                ENTITIES_CULLED.set(0L);
                BLOCK_ENTITIES_TESTED.set(0L);
                BLOCK_ENTITIES_CULLED.set(0L);
                SECTIONS_TESTED.set(0L);
                SECTIONS_CULLED.set(0L);
                LIGHTMAP_SKIPS.set(0L);
                FOG_SKIPS.set(0L);
                SKY_SKIPS.set(0L);
                QUADS_INTERNED.set(0L);
                RANDOM_TICK_SKIPS.set(0L);
            } finally {
                COUNTER_RESET_GEN.incrementAndGet();
            }
        }
    }

    /** Returns the total number of delegate exceptions caught by {@link VesselPatchHooks}. */
    public static long errorCount() {
        return ERROR_COUNT.get();
    }

    /** Returns the most recent delegate exception caught, or {@code null}. */
    public static Throwable lastError() {
        return lastError;
    }

    /** Resets recorded error count and last error for isolated tests. */
    public static void resetErrorsForTest() {
        ERROR_COUNT.set(0L);
        lastError = null;
    }

    /**
     * Resets gates, feature mask, snapshot, delegates, generations, current thread frame state,
     * telemetry counters, and error tracking back to initial defaults for isolated tests.
     */
    public static void resetForTest() {
        synchronized (CONFIG_LOCK) {
            ENABLED = false;
            featureMask = MASK_ALL;
            DIRECT_GATE_VERSION.incrementAndGet();
        }
        visibleSectionGrid = null;
        quadInterner = null;
        framePacer = null;
        renderFactorCache = null;
        LIGHTMAP_GENERATION.incrementAndGet();
        FOG_GENERATION.incrementAndGet();
        SKY_GENERATION.incrementAndGet();
        FRAME_GENERATION.incrementAndGet();
        FRAME_STATE.remove();
        resetCounters();
        resetErrorsForTest();
    }

    // -------------------------------------------------------------------------
    // Internal helpers
    // -------------------------------------------------------------------------

    private static boolean inIntRange(double v) {
        return v >= Integer.MIN_VALUE && v <= Integer.MAX_VALUE;
    }

    private static boolean isWithinOneSection(int coord, int camCoord) {
        long delta = (long) coord - (long) camCoord;
        return delta >= -1L && delta <= 1L;
    }

    private static boolean overlapsOneSection(int minCoord, int maxCoord, int camCoord) {
        return (long) maxCoord >= (long) camCoord - 1L
            && (long) minCoord <= (long) camCoord + 1L;
    }

    private static void invalidateChangedCacheBits(int changedBits) {
        if (invalidateChangedCacheBitsNoNotify(changedBits)) {
            notifyRenderFactorCacheInvalidate();
        }
    }

    private static boolean invalidateChangedCacheBitsNoNotify(int changedBits) {
        if ((changedBits & MASK_LIGHTMAP_CACHE) != 0) {
            LIGHTMAP_GENERATION.incrementAndGet();
        }
        if ((changedBits & MASK_FOG_CACHE) != 0) {
            FOG_GENERATION.incrementAndGet();
        }
        if ((changedBits & MASK_SKY_CACHE) != 0) {
            SKY_GENERATION.incrementAndGet();
        }
        return (changedBits & RENDER_FACTOR_CACHE_MASK) != 0;
    }

    /** Invalidates lightmap, fog, and sky caches (built-in and delegate) without clearing frame culling. */
    static void invalidateRenderFactorCaches() {
        LIGHTMAP_GENERATION.incrementAndGet();
        FOG_GENERATION.incrementAndGet();
        SKY_GENERATION.incrementAndGet();
        notifyRenderFactorCacheInvalidate();
    }

    static void notifyRenderFactorCacheInvalidate() {
        RenderFactorCache delegate = renderFactorCache;
        if (delegate != null) {
            try {
                delegate.invalidateAll();
            } catch (Throwable t) {
                reportError("RenderFactorCache.invalidateAll", t);
            }
        }
    }

    private static void reportError(String hook, Throwable t) {
        lastError = t;
        long count = ERROR_COUNT.incrementAndGet();
        MarrowBridge.ErrorSink sink = MarrowBridge.errorSink;
        if (sink != null) {
            try {
                sink.onHookError("VesselPatchHooks." + hook, t);
            } catch (Throwable sinkErr) {
                if (sinkErr instanceof VirtualMachineError) {
                    throw (VirtualMachineError) sinkErr;
                }
                System.err.println(
                    "[Marrow] errorSink failed in VesselPatchHooks." + hook + ": " + sinkErr
                );
            }
        }
        if (count <= MAX_LOGGED_ERRORS) {
            System.err.println(
                "[Marrow] VesselPatchHooks error in " + hook + " (#" + count + "): " + t
            );
        } else if (count == MAX_LOGGED_ERRORS + 1L) {
            System.err.println(
                "[Marrow] further VesselPatchHooks errors suppressed on stderr (see errorCount/errorSink)"
            );
        }
        if (t instanceof VirtualMachineError) {
            throw (VirtualMachineError) t;
        }
    }
}
