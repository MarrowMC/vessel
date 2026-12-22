package com.marrow.hostcore;

import java.util.Arrays;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicIntegerArray;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicLongArray;
import java.util.concurrent.atomic.AtomicReferenceArray;
import java.util.concurrent.atomic.LongAdder;
import java.util.concurrent.locks.LockSupport;

/**
 * Pure Java 8, zero-allocation-fast-path entity and block-entity occlusion culling bridge for
 * Vessel across Minecraft 1.7.10, 1.21.1, and 26.1.2.
 *
 * <p>Combines two conservative, fail-open culling stages with zero JNI or FFM crossings per
 * entity query:
 * <ol>
 *   <li>{@link SectionVisBitset}: a double-buffered {@code long[]} snapshot (optionally populated
 *       from a shared little-endian {@link OffHeapRegion} once per frame and synced straight into
 *       {@link VesselPatchHooks#setVisibleSectionGrid}) using the repository's canonical
 *       {@code (ly * sizeZ + lz) * sizeX + lx} stride.</li>
 *   <li>{@link AsyncOcclusionCache} + {@link DdaRaycaster}: a lock-free, primitive open-addressed
 *       cache (default capacity {@code 8,192}, zero boxing) fed by a bounded zero-allocation
 *       Vyukov MPSC ring drained asynchronously by a single low-priority daemon worker running
 *       exact Amanatides-Woo 9-ray 3D DDA voxel traversal against {@link ChunkOpacityLookup}.</li>
 * </ol>
 *
 * <p>Every uncertain or exempt case fails open to {@code true} (visible): exempt flags
 * (beacons, end portals, bosses, glowing, always-visible, off-screen-rendered, leashed),
 * immediate proximity ({@code <= 2.0} blocks or same chunk section), oversized AABBs
 * ({@code > 16.0} blocks on any axis or spanning {@code > 8} sections), unloaded chunks
 * ({@code -1}), {@code NaN}/{@code Infinity} coordinates, step-budget exhaustion, cache misses,
 * dimension mismatches, full async queues, and runtime errors in caller-supplied lookups.
 */
public final class VesselCullBridge implements AutoCloseable {
    /** Cull flag bitmask for ordinary cullable targets. */
    public static final int CULL_FLAG_NONE = VesselAotRuntime.CULL_FLAG_NONE;
    /** Cull flag bit for glowing targets whose outlines remain visible through walls. */
    public static final int CULL_FLAG_GLOWING = VesselAotRuntime.CULL_FLAG_GLOWING;
    /** Cull flag bit for beacons and global-render block entities with beams outside their box. */
    public static final int CULL_FLAG_BEACON = VesselAotRuntime.CULL_FLAG_BEACON;
    /** Cull flag bit for boss entities. */
    public static final int CULL_FLAG_BOSS = VesselAotRuntime.CULL_FLAG_BOSS;
    /** Cull flag bit for caller-marked targets that must never be culled. */
    public static final int CULL_FLAG_ALWAYS_VISIBLE = VesselAotRuntime.CULL_FLAG_ALWAYS_VISIBLE;
    /** Cull flag bit for end portals and gateways whose beams or planes exceed one block. */
    public static final int CULL_FLAG_END_PORTAL = VesselAotRuntime.CULL_FLAG_END_PORTAL;
    /** Cull flag bit for transparent targets. */
    public static final int CULL_FLAG_TRANSPARENT = VesselAotRuntime.CULL_FLAG_TRANSPARENT;
    /** Cull flag bit for chunk-border leaf blocks. */
    public static final int CULL_FLAG_CHUNK_BORDER_LEAF =
        VesselAotRuntime.CULL_FLAG_CHUNK_BORDER_LEAF;
    /** Cull flag bit for targets with {@code shouldRenderOffScreen} or {@code noCulling} set. */
    public static final int CULL_FLAG_SHOULD_RENDER_OFF_SCREEN = 1 << 7;
    /** Cull flag bit for leashed entities or entities holding a leash. */
    public static final int CULL_FLAG_LEASHED = 1 << 8;

    /** Combined mask of cull flags that unconditionally exempt a target from occlusion culling. */
    public static final int CULL_FLAG_EXEMPT_MASK = VesselAotRuntime.CULL_FLAG_EXEMPT_MASK
        | CULL_FLAG_SHOULD_RENDER_OFF_SCREEN
        | CULL_FLAG_LEASHED;

    /**
     * Maximum number of chunk sections accepted in a {@link SectionVisBitset}
     * ({@code 1,048,576} sections = {@code 128 KiB} packed, matching {@link VesselPatchHooks}).
     */
    public static final int MAX_VISIBLE_GRID_SECTIONS = VesselPatchHooks.MAX_VISIBLE_GRID_SECTIONS;

    /** Maximum number of packed {@code long} words in a {@link SectionVisBitset} ({@code 16,384}). */
    public static final int MAX_VISIBLE_GRID_WORDS = MAX_VISIBLE_GRID_SECTIONS >>> 6;

    /**
     * Maximum number of chunk sections an entity AABB may span before occlusion culling fails open
     * ({@code 8} sections = {@code 2x2x2} corner, matching {@link VesselPatchHooks}).
     */
    public static final int MAX_ENTITY_AABB_SECTIONS = VesselPatchHooks.MAX_ENTITY_CAVE_SECTIONS;

    /**
     * Size in bytes of the canonical off-heap {@link SectionVisBitset} header:
     * eight little-endian 32-bit integers
     * {@code [frameEpoch, minSx, minSy, minSz, dimX, dimY, dimZ, worldEditGen]}.
     */
    public static final int OFFHEAP_HEADER_BYTES = 32;
    /** Byte offset of {@code frameEpoch} ({@code i32}) in the off-heap bitset header. */
    public static final int OFFHEAP_OFF_FRAME_EPOCH = 0;
    /** Byte offset of {@code minSx} ({@code i32}) in the off-heap bitset header. */
    public static final int OFFHEAP_OFF_MIN_SX = 4;
    /** Byte offset of {@code minSy} ({@code i32}) in the off-heap bitset header. */
    public static final int OFFHEAP_OFF_MIN_SY = 8;
    /** Byte offset of {@code minSz} ({@code i32}) in the off-heap bitset header. */
    public static final int OFFHEAP_OFF_MIN_SZ = 12;
    /** Byte offset of {@code dimX} ({@code i32}) in the off-heap bitset header. */
    public static final int OFFHEAP_OFF_DIM_X = 16;
    /** Byte offset of {@code dimY} ({@code i32}) in the off-heap bitset header. */
    public static final int OFFHEAP_OFF_DIM_Y = 20;
    /** Byte offset of {@code dimZ} ({@code i32}) in the off-heap bitset header. */
    public static final int OFFHEAP_OFF_DIM_Z = 24;
    /** Byte offset of {@code worldEditGen} ({@code i32}) in the off-heap bitset header. */
    public static final int OFFHEAP_OFF_WORLD_EDIT_GEN = 28;
    /** Byte offset where packed {@code u64} visibility words begin after the 32-byte header. */
    public static final int OFFHEAP_OFF_BITS = OFFHEAP_HEADER_BYTES;

    /** {@link ChunkOpacityLookup} return code for an unknown or unloaded voxel (fail-open). */
    public static final int OPACITY_UNKNOWN = -1;
    /** {@link ChunkOpacityLookup} return code for a transparent or non-full-cube voxel. */
    public static final int OPACITY_TRANSPARENT = 0;
    /** {@link ChunkOpacityLookup} return code for an opaque full-cube occluder voxel. */
    public static final int OPACITY_OPAQUE = 1;

    /** Maximum number of rays cast per AABB (1 center + 8 padded corners). */
    public static final int MAX_RAYS_PER_AABB = 9;
    /** Default and maximum DDA voxel-traversal step cap per ray ({@code 128}). */
    public static final int DEFAULT_MAX_STEPS = 128;
    /** Hard upper bound on DDA voxel-traversal steps per ray ({@code 128}). */
    public static final int MAX_DDA_STEPS = 128;
    /** Default conservative AABB expansion padding in blocks ({@code 1/16 = 0.0625}). */
    public static final double DEFAULT_AABB_PAD = 0.0625d;
    /** Default immediate-proximity skip distance in blocks ({@code 2.0}). */
    public static final double DEFAULT_SKIP_DIST = 2.0d;
    /** Default maximum AABB side length in blocks before culling fails open ({@code 16.0}). */
    public static final double DEFAULT_MAX_BOX_SIZE = 16.0d;
    /** Default displacement threshold in blocks above which cached visibility invalidates. */
    public static final double DEFAULT_MOVE_THRESHOLD = 0.5d;

    /** Minimum allowed power-of-two capacity for {@link AsyncOcclusionCache}. */
    public static final int MIN_CACHE_CAPACITY = 16;
    /** Default power-of-two capacity for {@link AsyncOcclusionCache} ({@code 8,192}). */
    public static final int DEFAULT_CACHE_CAPACITY = 8_192;
    /** Maximum allowed power-of-two capacity for {@link AsyncOcclusionCache} ({@code 1,048,576}). */
    public static final int MAX_CACHE_CAPACITY = 1 << 20;
    /** Default cache entry lifetime in game ticks ({@code 4}). */
    public static final long DEFAULT_TTL_TICKS = 4L;
    /** Default power-of-two capacity for the bounded async DDA job ring ({@code 4,096}). */
    public static final int DEFAULT_QUEUE_CAPACITY = 4_096;
    /** Default shutdown join timeout in milliseconds ({@code 5,000}). */
    public static final long DEFAULT_SHUTDOWN_TIMEOUT_MS = 5_000L;

    /** Minimum allowed power-of-two capacity for {@link ChunkIngestOpacityLookup}. */
    public static final int MIN_SECTION_OPACITY_CAPACITY = 16;
    /** Default power-of-two capacity for {@link ChunkIngestOpacityLookup} ({@code 16,384} sections). */
    public static final int DEFAULT_SECTION_OPACITY_CAPACITY = 16_384;
    /** Maximum allowed power-of-two capacity for {@link ChunkIngestOpacityLookup} ({@code 1,048,576} sections). */
    public static final int MAX_SECTION_OPACITY_CAPACITY = 1 << 20;

    /** Minimum supported finite world coordinate accepted by culling math. */
    public static final double MIN_WORLD_COORD = -1_000_000_000.0d;
    /** Maximum supported finite world coordinate accepted by culling math. */
    public static final double MAX_WORLD_COORD = 1_000_000_000.0d;

    /** Thread name prefix assigned to every async DDA worker daemon thread. */
    public static final String WORKER_THREAD_PREFIX = "Marrow-VesselCull-Worker-";

    private static final double INV_SECTION_EXTENT = 0.0625d;
    private static final double DDA_TIE_EPS = 1.0e-12d;
    private static final int CACHE_PROBE_WINDOW = 8;
    private static final long MAX_LOGGED_ERRORS = 16L;

    private static final byte STATE_EMPTY = 0;
    private static final byte STATE_VISIBLE = 1;
    private static final byte STATE_CULLED = 2;

    private static final AtomicLong WORKER_SEQ = new AtomicLong(0L);

    private final SectionVisBitset sectionVis;
    private final DdaRaycaster raycaster;
    private final AsyncOcclusionCache cache;
    private final double skipDist;
    private final double skipDistSq;
    private final double maxBoxSize;
    private volatile boolean enabled = true;

    private final LongAdder fastQueries = new LongAdder();
    private final LongAdder sectionBitsetCulled = new LongAdder();
    private final LongAdder cacheHits = new LongAdder();
    private final LongAdder cacheMisses = new LongAdder();
    private final LongAdder exemptPasses = new LongAdder();

    /** Creates a bridge with no initial opacity lookup and default table, TTL, and DDA sizing. */
    public VesselCullBridge() {
        this(null);
    }

    /** Creates a bridge with the given opacity lookup and default sizing. */
    public VesselCullBridge(ChunkOpacityLookup opacityLookup) {
        this(
            opacityLookup,
            DEFAULT_CACHE_CAPACITY,
            DEFAULT_TTL_TICKS,
            DEFAULT_MAX_STEPS,
            DEFAULT_AABB_PAD,
            DEFAULT_SKIP_DIST,
            DEFAULT_MAX_BOX_SIZE,
            DEFAULT_QUEUE_CAPACITY
        );
    }

    /** Creates a bridge with explicit cache capacity, TTL, DDA step cap, and job ring capacity. */
    public VesselCullBridge(
        ChunkOpacityLookup opacityLookup,
        int cacheCapacity,
        long ttlTicks,
        int maxSteps,
        int queueCapacity
    ) {
        this(
            opacityLookup,
            cacheCapacity,
            ttlTicks,
            maxSteps,
            DEFAULT_AABB_PAD,
            DEFAULT_SKIP_DIST,
            DEFAULT_MAX_BOX_SIZE,
            queueCapacity
        );
    }

    /** Creates a fully configured culling bridge instance. */
    public VesselCullBridge(
        ChunkOpacityLookup opacityLookup,
        int cacheCapacity,
        long ttlTicks,
        int maxSteps,
        double aabbPad,
        double skipDist,
        double maxBoxSize,
        int queueCapacity
    ) {
        if (!Double.isFinite(skipDist) || skipDist < 0.0d) {
            throw new IllegalArgumentException("skipDist must be finite and >= 0: " + skipDist);
        }
        if (!Double.isFinite(maxBoxSize) || maxBoxSize <= 0.0d) {
            throw new IllegalArgumentException("maxBoxSize must be finite and > 0: " + maxBoxSize);
        }
        this.sectionVis = new SectionVisBitset();
        this.raycaster = new DdaRaycaster(aabbPad, maxSteps);
        this.cache = new AsyncOcclusionCache(
            cacheCapacity,
            ttlTicks,
            queueCapacity,
            aabbPad,
            maxSteps,
            DEFAULT_MOVE_THRESHOLD,
            opacityLookup
        );
        this.skipDist = skipDist;
        this.skipDistSq = skipDist * skipDist;
        this.maxBoxSize = maxBoxSize;
    }

    /** Returns {@code true} when {@code flags} carries any unconditional cull-exemption bit. */
    public static boolean isCullExempt(int flags) {
        return (flags & CULL_FLAG_EXEMPT_MASK) != 0;
    }

    /**
     * Converts a 32-bit Minecraft entity ID into an unsigned 64-bit cache key with high bit
     * cleared so it never collides with keys returned by {@link #blockEntityKey(int, int, int)}.
     */
    public static long entityKey(int entityId) {
        return ((long) entityId) & 0xFFFF_FFFFL;
    }

    /**
     * Packs block-entity coordinates {@code (bx, by, bz)} into a 64-bit cache key with bit 63 set
     * so it stays disjoint from {@link #entityKey(int)}. Supports {@code bx, bz} in
     * {@code [-33,554,432, 33,554,431]} and {@code by} in {@code [-1,024, 1,023]} losslessly.
     */
    public static long blockEntityKey(int bx, int by, int bz) {
        return 0x8000_0000_0000_0000L
            | ((((long) bx) & 0x03FF_FFFFL) << 37)
            | ((((long) bz) & 0x03FF_FFFFL) << 11)
            | (((long) by) & 0x07FFL);
    }

    /** Returns the double-buffered {@link SectionVisBitset} owned by this bridge. */
    public SectionVisBitset sectionVis() {
        return sectionVis;
    }

    /** Returns the configured {@link DdaRaycaster} associated with this bridge. */
    public DdaRaycaster raycaster() {
        return raycaster;
    }

    /** Returns the {@link AsyncOcclusionCache} owned by this bridge. */
    public AsyncOcclusionCache cache() {
        return cache;
    }

    /** Returns the configured immediate-proximity skip distance in blocks. */
    public double skipDist() {
        return skipDist;
    }

    /** Returns the configured maximum cullable AABB side length in blocks. */
    public double maxBoxSize() {
        return maxBoxSize;
    }

    /** Enables or disables culling on this bridge; disabled bridges always return {@code true}. */
    public void setEnabled(boolean enabled) {
        this.enabled = enabled;
    }

    /** Returns {@code true} when culling is currently enabled on this bridge. */
    public boolean isEnabled() {
        return enabled;
    }

    /**
     * Installs or replaces the {@link ChunkOpacityLookup} read by the async DDA worker. Passing
     * {@code null} disables async DDA queueing (Stage 1 bitset culling and fail-open behavior
     * remain active).
     */
    public void setOpacityLookup(ChunkOpacityLookup opacityLookup) {
        cache.setOpacityLookup(opacityLookup);
    }

    /**
     * Updates the current camera dimension and world-space position. Advances the atomic camera
     * generation stamp whenever the dimension changes, the camera enters a different chunk
     * section, or the camera moves more than {@link #DEFAULT_MOVE_THRESHOLD} blocks from the
     * current generation's anchor, immediately invalidating stale cached DDA entries and in-flight
     * async jobs. Non-finite or out-of-range coordinates mark the camera invalid (fail-open).
     */
    public void updateCamera(int dim, double camX, double camY, double camZ) {
        cache.updateCamera(dim, camX, camY, camZ);
    }

    /**
     * O(1) section visibility query delegating to {@link SectionVisBitset#isSectionVisible}.
     * Fails open to {@code true} on null snapshot, dimension mismatch, or out-of-bounds section.
     */
    public boolean isSectionVisible(int dim, int sx, int sy, int sz) {
        return sectionVis.isSectionVisible(dim, sx, sy, sz);
    }

    /**
     * Lock-free, zero-allocation render-thread visibility query for an entity AABB.
     *
     * <p>Returns {@code true} (visible) on disabled bridge, exempt flags, invalid/oversized AABB,
     * same-section or immediate proximity ({@code <= skipDist}), missing camera state, visible
     * cache hit, or cache miss (after asynchronously queueing a DDA raycast job). Returns
     * {@code false} only when every overlapped section is hidden in {@link SectionVisBitset} or a
     * fresh cached DDA result recorded occlusion.
     */
    public boolean isEntityVisibleFast(
        int entityId,
        int dim,
        double minX,
        double minY,
        double minZ,
        double maxX,
        double maxY,
        double maxZ,
        int flags,
        long tick
    ) {
        return isEntityVisibleFast(
            entityKey(entityId),
            dim,
            minX,
            minY,
            minZ,
            maxX,
            maxY,
            maxZ,
            flags,
            false,
            tick
        );
    }

    /**
     * Lock-free, zero-allocation render-thread visibility query for an entity AABB with an
     * explicit {@code shouldRenderOffScreen} bypass flag.
     */
    public boolean isEntityVisibleFast(
        int entityId,
        int dim,
        double minX,
        double minY,
        double minZ,
        double maxX,
        double maxY,
        double maxZ,
        int flags,
        boolean shouldRenderOffScreen,
        long tick
    ) {
        return isEntityVisibleFast(
            entityKey(entityId),
            dim,
            minX,
            minY,
            minZ,
            maxX,
            maxY,
            maxZ,
            flags,
            shouldRenderOffScreen,
            tick
        );
    }

    /**
     * Lock-free, zero-allocation render-thread visibility query keyed by an arbitrary 64-bit
     * entity or block-entity ID.
     */
    public boolean isEntityVisibleFast(
        long id,
        int dim,
        double minX,
        double minY,
        double minZ,
        double maxX,
        double maxY,
        double maxZ,
        int flags,
        boolean shouldRenderOffScreen,
        long tick
    ) {
        if (!enabled) {
            return true;
        }
        fastQueries.increment();
        if (shouldRenderOffScreen || (flags & CULL_FLAG_EXEMPT_MASK) != 0) {
            exemptPasses.increment();
            return true;
        }
        if (!isCoordInRange(minX) || !isCoordInRange(minY) || !isCoordInRange(minZ)
            || !isCoordInRange(maxX) || !isCoordInRange(maxY) || !isCoordInRange(maxZ)
            || minX > maxX || minY > maxY || minZ > maxZ) {
            exemptPasses.increment();
            return true;
        }
        double width = maxX - minX;
        double height = maxY - minY;
        double depth = maxZ - minZ;
        if (width > maxBoxSize || height > maxBoxSize || depth > maxBoxSize) {
            exemptPasses.increment();
            return true;
        }
        int minSx = (int) Math.floor(minX * INV_SECTION_EXTENT);
        int minSy = (int) Math.floor(minY * INV_SECTION_EXTENT);
        int minSz = (int) Math.floor(minZ * INV_SECTION_EXTENT);
        int maxSx = (int) Math.floor(maxX * INV_SECTION_EXTENT);
        int maxSy = (int) Math.floor(maxY * INV_SECTION_EXTENT);
        int maxSz = (int) Math.floor(maxZ * INV_SECTION_EXTENT);
        long spanX = (long) maxSx - (long) minSx + 1L;
        long spanY = (long) maxSy - (long) minSy + 1L;
        long spanZ = (long) maxSz - (long) minSz + 1L;
        if (spanX > MAX_ENTITY_AABB_SECTIONS
            || spanY > MAX_ENTITY_AABB_SECTIONS
            || spanZ > MAX_ENTITY_AABB_SECTIONS
            || spanX * spanY * spanZ > MAX_ENTITY_AABB_SECTIONS) {
            exemptPasses.increment();
            return true;
        }
        CameraState cam = cache.cameraState();
        if (!cam.valid || cam.dim != dim) {
            exemptPasses.increment();
            return true;
        }
        if (cam.sx >= minSx && cam.sx <= maxSx
            && cam.sy >= minSy && cam.sy <= maxSy
            && cam.sz >= minSz && cam.sz <= maxSz) {
            exemptPasses.increment();
            return true;
        }
        double closestX = clamp(cam.x, minX, maxX);
        double closestY = clamp(cam.y, minY, maxY);
        double closestZ = clamp(cam.z, minZ, maxZ);
        double pdx = cam.x - closestX;
        double pdy = cam.y - closestY;
        double pdz = cam.z - closestZ;
        if (pdx * pdx + pdy * pdy + pdz * pdz <= skipDistSq) {
            exemptPasses.increment();
            return true;
        }
        if (!sectionVis.isAnySectionVisible(dim, minSx, minSy, minSz, maxSx, maxSy, maxSz)) {
            sectionBitsetCulled.increment();
            return false;
        }
        double centerX = minX + width * 0.5d;
        double centerY = minY + height * 0.5d;
        double centerZ = minZ + depth * 0.5d;
        byte cached = cache.lookup(id, dim, cam.generation, flags, tick, centerX, centerY, centerZ);
        if (cached != STATE_EMPTY) {
            cacheHits.increment();
            return cached == STATE_VISIBLE;
        }
        cacheMisses.increment();
        cache.enqueue(
            id,
            dim,
            cam,
            flags,
            tick,
            minX,
            minY,
            minZ,
            maxX,
            maxY,
            maxZ
        );
        return true;
    }

    /**
     * Convenience render-thread visibility query for a unit {@code 1x1x1} block entity at integer
     * block coordinates {@code (bx, by, bz)}.
     */
    public boolean isBlockEntityVisibleFast(
        long id,
        int dim,
        int bx,
        int by,
        int bz,
        boolean shouldRenderOffScreen,
        int flags,
        long tick
    ) {
        return isEntityVisibleFast(
            id,
            dim,
            bx,
            by,
            bz,
            bx + 1.0d,
            by + 1.0d,
            bz + 1.0d,
            flags,
            shouldRenderOffScreen,
            tick
        );
    }

    /**
     * Publishes an immutable copy of the active {@link SectionVisBitset} into
     * {@link VesselPatchHooks#setVisibleSectionGrid}, or clears it when no snapshot is active.
     *
     * @return {@code true} when a snapshot was published; {@code false} when cleared
     */
    public boolean syncToPatchHooks() {
        return sectionVis.syncToPatchHooks();
    }

    /**
     * Immediately invalidates cached DDA entries in {@code dim} whose entity section or
     * camera-to-entity section envelope (expanded by 1 section) includes {@code (sx, sy, sz)},
     * and rejects any in-flight async DDA job that began before this edit.
     */
    public void onSectionDirty(int dim, int sx, int sy, int sz) {
        cache.onSectionDirty(dim, sx, sy, sz);
    }

    /**
     * Unloads chunk column {@code (cx, cz)} from any installed {@link ChunkIngestOpacityLookup},
     * then immediately invalidates cached DDA entries in {@code dim} whose camera-to-entity XZ
     * column envelope (expanded by 1 section) includes chunk {@code (cx, cz)}.
     */
    public void onChunkUnload(int dim, int cx, int cz) {
        cache.onChunkUnload(dim, cx, cz);
    }

    /**
     * Clears any active {@link SectionVisBitset} belonging to {@code dim}, unloads all sections for
     * {@code dim} from any installed {@link ChunkIngestOpacityLookup}, drops camera state if it
     * targeted {@code dim}, and invalidates all cached DDA entries in {@code dim}.
     */
    public void onWorldUnload(int dim) {
        sectionVis.clearIfDim(dim);
        cache.onWorldUnload(dim);
    }

    /**
     * Waits up to {@code timeoutMs} milliseconds for all async DDA jobs enqueued prior to this
     * call to finish draining (or for the cache to shut down).
     */
    public boolean awaitDrain(long timeoutMs) throws InterruptedException {
        return cache.awaitDrain(timeoutMs);
    }

    /** Returns {@code true} if the async DDA daemon worker thread is currently alive. */
    public boolean isWorkerAlive() {
        return cache.isWorkerAlive();
    }

    /** Returns {@code true} if {@link #shutdown()} has been requested. */
    public boolean isShutdown() {
        return cache.isShutdown();
    }

    /** Returns an immutable snapshot of cumulative culling telemetry counters. */
    public CullBridgeStats stats() {
        return new CullBridgeStats(
            fastQueries.sum(),
            sectionBitsetCulled.sum(),
            cache.ddaCulled(),
            cache.ddaVisible(),
            cacheHits.sum(),
            cacheMisses.sum(),
            exemptPasses.sum(),
            cache.asyncJobsRun(),
            cache.raysCast()
        );
    }

    /** Resets all telemetry counters to zero without altering cached entries or worker state. */
    public void resetStats() {
        fastQueries.reset();
        sectionBitsetCulled.reset();
        cacheHits.reset();
        cacheMisses.reset();
        exemptPasses.reset();
        cache.resetStats();
    }

    /** Returns the total number of runtime exceptions caught from {@link ChunkOpacityLookup}. */
    public long errorCount() {
        return cache.errorCount();
    }

    /** Returns the most recent runtime exception caught from {@link ChunkOpacityLookup}, or null. */
    public Throwable lastError() {
        return cache.lastError();
    }

    /**
     * Stops the async DDA worker daemon thread and waits up to {@link #DEFAULT_SHUTDOWN_TIMEOUT_MS}
     * milliseconds for it to terminate. Safe to call multiple times.
     */
    public boolean shutdown() {
        return shutdown(DEFAULT_SHUTDOWN_TIMEOUT_MS);
    }

    /**
     * Stops the async DDA worker daemon thread and waits up to {@code timeoutMs} milliseconds for
     * it to terminate. Safe to call multiple times.
     */
    public boolean shutdown(long timeoutMs) {
        sectionVis.clear();
        return cache.shutdown(timeoutMs);
    }

    @Override
    public void close() {
        shutdown();
    }

    // -------------------------------------------------------------------------
    // Public contracts and telemetry
    // -------------------------------------------------------------------------

    /**
     * Voxel opacity lookup queried by {@link DdaRaycaster}.
     *
     * <p>Implementations invoked by {@link AsyncOcclusionCache} must be safe to read from the
     * single async DDA worker thread concurrently with the render thread.
     */
    @FunctionalInterface
    public interface ChunkOpacityLookup {
        /**
         * Returns the occlusion state of the block at world coordinates {@code (bx, by, bz)}:
         * {@link #OPACITY_UNKNOWN} ({@code -1}) for unknown or unloaded chunks (fail-open visible),
         * {@link #OPACITY_TRANSPARENT} ({@code 0}) for transparent/non-full blocks, or
         * {@link #OPACITY_OPAQUE} ({@code 1}) for opaque full cubes.
         */
        int isOpaque(int bx, int by, int bz);
    }

    /**
     * Lock-free-read, zero-allocation-on-query {@link ChunkOpacityLookup} backed by chunk section
     * opacity bitsets ingested through {@link ChunkIngestBridge} (supporting {@code OP_UNIFORM},
     * {@code OP_INDIRECT_PALETTED}, {@code OP_DIRECT_GLOBAL}, {@code OP_LEGACY_1710_SPLIT},
     * {@code OP_UNLOAD_SECTION}, and {@code OP_UNLOAD_COLUMN}).
     *
     * <p>Every unloaded, evicted, missing, malformed, or concurrently contended section fails open
     * to {@link #OPACITY_UNKNOWN} ({@code -1}) so {@link DdaRaycaster} never falsely culls a
     * visible entity or block entity across unknown geometry. Uniform all-air and all-opaque
     * sections occupy zero bitset words; mixed sections lazily allocate and reuse a single 64-word
     * {@link AtomicLongArray} per occupied table slot guarded by a per-slot sequence counter.
     *
     * <p>When installed on {@link VesselCullBridge#setOpacityLookup(ChunkOpacityLookup)}, the
     * async DDA worker automatically queries {@link #isOpaque(int, int, int, int)} using each
     * job's exact dimension with zero heap allocations.
     */
    public static final class ChunkIngestOpacityLookup implements ChunkOpacityLookup {
        private static final int PROBE_WINDOW = 8;
        private static final int READ_RETRY_LIMIT = 4;
        private static final int SLOT_RETRY_MISS = 2;

        private static final int SLOT_EMPTY = 0;
        private static final int SLOT_UNIFORM_TRANSPARENT = 1;
        private static final int SLOT_UNIFORM_OPAQUE = 2;
        private static final int SLOT_BITSET = 3;

        private final int capacity;
        private final int mask;
        private final int probeWindow;
        private final AtomicIntegerArray slotSeq;
        private final AtomicIntegerArray slotDim;
        private final AtomicIntegerArray slotSx;
        private final AtomicIntegerArray slotSy;
        private final AtomicIntegerArray slotSz;
        private final AtomicIntegerArray slotState;
        private final AtomicReferenceArray<AtomicLongArray> slotBits;

        private final Object writeLock = new Object();
        private final long[] slotWriteStamp;
        private long writeClock;
        private int activeCount;
        private long evictions;
        private short[] scratchStates;
        private long[] scratchBits;
        private ChunkIngestBridge.SectionRecord scratchRecord;

        private volatile int activeSections;
        private volatile long evictionCount;
        private volatile int activeDim;

        /** Creates an opacity lookup table with {@link #DEFAULT_SECTION_OPACITY_CAPACITY} slots. */
        public ChunkIngestOpacityLookup() {
            this(DEFAULT_SECTION_OPACITY_CAPACITY);
        }

        /**
         * Creates an opacity lookup table with the given power-of-two slot capacity in
         * {@code [MIN_SECTION_OPACITY_CAPACITY, MAX_SECTION_OPACITY_CAPACITY]}.
         */
        public ChunkIngestOpacityLookup(int capacity) {
            if (capacity < MIN_SECTION_OPACITY_CAPACITY
                || capacity > MAX_SECTION_OPACITY_CAPACITY
                || (capacity & (capacity - 1)) != 0) {
                throw new IllegalArgumentException(
                    "capacity must be a power of two in ["
                        + MIN_SECTION_OPACITY_CAPACITY + ", " + MAX_SECTION_OPACITY_CAPACITY
                        + "]: " + capacity
                );
            }
            this.capacity = capacity;
            this.mask = capacity - 1;
            this.probeWindow = Math.min(PROBE_WINDOW, capacity);
            this.slotSeq = new AtomicIntegerArray(capacity);
            this.slotDim = new AtomicIntegerArray(capacity);
            this.slotSx = new AtomicIntegerArray(capacity);
            this.slotSy = new AtomicIntegerArray(capacity);
            this.slotSz = new AtomicIntegerArray(capacity);
            this.slotState = new AtomicIntegerArray(capacity);
            this.slotBits = new AtomicReferenceArray<AtomicLongArray>(capacity);
            this.slotWriteStamp = new long[capacity];
        }

        /** Returns the fixed power-of-two section slot capacity. */
        public int capacity() {
            return capacity;
        }

        /** Returns the number of currently stored non-empty section entries. */
        public int loadedSectionCount() {
            return activeSections;
        }

        /** Returns the total number of section entries evicted due to probe-window saturation. */
        public long evictionCount() {
            return evictionCount;
        }

        /** Returns the default dimension used by {@link #isOpaque(int, int, int)}. */
        public int activeDim() {
            return activeDim;
        }

        /** Sets the default dimension used by {@link #isOpaque(int, int, int)}. */
        public void setActiveDim(int dim) {
            this.activeDim = dim;
        }

        /**
         * Returns a lightweight zero-allocation-on-query {@link ChunkOpacityLookup} bound strictly
         * to {@code dim}.
         */
        public ChunkOpacityLookup forDimension(final int dim) {
            final ChunkIngestOpacityLookup self = this;
            return new ChunkOpacityLookup() {
                @Override
                public int isOpaque(int bx, int by, int bz) {
                    return self.isOpaque(dim, bx, by, bz);
                }
            };
        }

        @Override
        public int isOpaque(int bx, int by, int bz) {
            return isOpaque(activeDim, bx, by, bz);
        }

        /**
         * Returns {@code true} only when the voxel at {@code (dim, bx, by, bz)} resides in a
         * loaded section and is marked opaque full-cube; returns {@code false} for transparent,
         * unloaded, evicted, or contended voxels. Zero allocations.
         */
        public boolean isVoxelOpaque(int dim, int bx, int by, int bz) {
            return isOpaque(dim, bx, by, bz) == OPACITY_OPAQUE;
        }

        /**
         * Lock-free, zero-allocation voxel opacity query for world block {@code (dim, bx, by, bz)}.
         *
         * @return {@link #OPACITY_OPAQUE} ({@code 1}), {@link #OPACITY_TRANSPARENT} ({@code 0}),
         *     or {@link #OPACITY_UNKNOWN} ({@code -1}) when unloaded or contended (fail-open)
         */
        public int isOpaque(int dim, int bx, int by, int bz) {
            int sx = bx >> 4;
            int sy = by >> 4;
            int sz = bz >> 4;
            int voxelIdx = ((by & 15) << 8) | ((bz & 15) << 4) | (bx & 15);
            int wordIdx = voxelIdx >>> 6;
            long bitMask = 1L << (voxelIdx & 63);
            int base = sectionBucket(dim, sx, sy, sz, mask);
            for (int p = 0; p < probeWindow; p++) {
                int idx = (base + p) & mask;
                int s1 = slotSeq.get(idx);
                if ((s1 & 1) != 0) {
                    int retry = readSlotWithRetry(idx, dim, sx, sy, sz, wordIdx, bitMask);
                    if (retry != SLOT_RETRY_MISS) {
                        return retry;
                    }
                    continue;
                }
                int st = slotState.get(idx);
                if (st == SLOT_EMPTY) {
                    if (slotSeq.get(idx) == s1) {
                        continue;
                    }
                    int retry = readSlotWithRetry(idx, dim, sx, sy, sz, wordIdx, bitMask);
                    if (retry != SLOT_RETRY_MISS) {
                        return retry;
                    }
                    continue;
                }
                if (slotDim.get(idx) == dim
                    && slotSx.get(idx) == sx
                    && slotSy.get(idx) == sy
                    && slotSz.get(idx) == sz) {
                    int val = decodeSlotState(idx, st, wordIdx, bitMask);
                    if (slotSeq.get(idx) == s1) {
                        return val;
                    }
                    int retry = readSlotWithRetry(idx, dim, sx, sy, sz, wordIdx, bitMask);
                    if (retry != SLOT_RETRY_MISS) {
                        return retry;
                    }
                    continue;
                }
                if (slotSeq.get(idx) != s1) {
                    int retry = readSlotWithRetry(idx, dim, sx, sy, sz, wordIdx, bitMask);
                    if (retry != SLOT_RETRY_MISS) {
                        return retry;
                    }
                }
            }
            return OPACITY_UNKNOWN;
        }

        /** Stores a uniform section whose 4,096 voxels are all opaque or all transparent. */
        public void putUniform(int dim, int sx, int sy, int sz, boolean opaque) {
            int newState = opaque ? SLOT_UNIFORM_OPAQUE : SLOT_UNIFORM_TRANSPARENT;
            synchronized (writeLock) {
                writeSlotLocked(dim, sx, sy, sz, newState, null);
            }
        }

        /**
         * Stores a uniform section resolved against {@code opaqueByState}. Out-of-range state IDs
         * are treated as transparent (fail-open). If {@code opaqueByState} is {@code null}, any
         * previously cached opacity for {@code (dim, sx, sy, sz)} is removed and {@code false} is
         * returned.
         */
        public boolean recordUniform(int dim, int sx, int sy, int sz, int stateIdU16, boolean[] opaqueByState) {
            if (opaqueByState == null) {
                unloadSection(dim, sx, sy, sz);
                return false;
            }
            boolean opaque = stateIdU16 >= 0 && stateIdU16 < opaqueByState.length && opaqueByState[stateIdU16];
            putUniform(dim, sx, sy, sz, opaque);
            return true;
        }

        /**
         * Stores a precomputed 64-word {@code YZX} opaque bitset (as produced by
         * {@link ChunkIngestBridge#buildOpaqueBits}). Passing {@code null} unloads the section so
         * stale opacity is never retained.
         */
        public void putOpaqueBits(int dim, int sx, int sy, int sz, long[] opaqueBits64) {
            if (opaqueBits64 == null) {
                unloadSection(dim, sx, sy, sz);
                return;
            }
            if (opaqueBits64.length < ChunkIngestBridge.OPAQUE_WORDS) {
                throw new IllegalArgumentException(
                    "opaqueBits64 must have length >= " + ChunkIngestBridge.OPAQUE_WORDS
                );
            }
            long anyOne = 0L;
            long allOne = -1L;
            for (int w = 0; w < ChunkIngestBridge.OPAQUE_WORDS; w++) {
                long v = opaqueBits64[w];
                anyOne |= v;
                allOne &= v;
            }
            int newState;
            if (anyOne == 0L) {
                newState = SLOT_UNIFORM_TRANSPARENT;
            } else if (allOne == -1L) {
                newState = SLOT_UNIFORM_OPAQUE;
            } else {
                newState = SLOT_BITSET;
            }
            synchronized (writeLock) {
                writeSlotLocked(dim, sx, sy, sz, newState, opaqueBits64);
            }
        }

        /**
         * Applies a decoded {@link ChunkIngestBridge.SectionRecord} without steady-state heap
         * allocations. Unload records remove matching sections or columns; malformed records or a
         * {@code null} {@code opaqueByState} remove any stale entry for the target section and
         * return {@code false} (fail-open).
         */
        public boolean recordSection(ChunkIngestBridge.SectionRecord rec, boolean[] opaqueByState) {
            if (rec == null) {
                return false;
            }
            synchronized (writeLock) {
                return recordSectionLocked(rec, opaqueByState);
            }
        }

        /**
         * Applies a modern paletted, direct-global, uniform, or unload section using the same
         * parameters passed to {@link ChunkIngestBridge#writeSection}, without allocating a
         * {@link ChunkIngestBridge.SectionRecord}.
         */
        public boolean recordSection(
            int dim,
            int sx,
            int sy,
            int sz,
            int opMode,
            int bpe,
            short[] palette,
            int paletteLen,
            long[] longs,
            int longCount,
            boolean[] opaqueByState
        ) {
            synchronized (writeLock) {
                ChunkIngestBridge.SectionRecord rec = ensureScratchRecordLocked();
                rec.opMode = opMode;
                rec.bpe = bpe;
                rec.flags = 0;
                rec.dim = dim;
                rec.sx = sx;
                rec.sy = sy;
                rec.sz = sz;
                rec.paletteLen = paletteLen;
                rec.longCount = longCount;
                rec.palette = palette;
                rec.longs = longs;
                rec.legacyLsb = null;
                rec.legacyMsb = null;
                rec.legacyMeta = null;
                try {
                    return recordSectionLocked(rec, opaqueByState);
                } finally {
                    rec.palette = null;
                    rec.longs = null;
                }
            }
        }

        /**
         * Applies a legacy 1.7.10 split section using the same arrays passed to
         * {@link ChunkIngestBridge#writeLegacy1710Section}.
         */
        public boolean recordLegacy1710Section(
            int dim,
            int sx,
            int sy,
            int sz,
            byte[] lsb4096,
            byte[] msb2048,
            byte[] meta2048,
            boolean[] opaqueByState
        ) {
            synchronized (writeLock) {
                ChunkIngestBridge.SectionRecord rec = ensureScratchRecordLocked();
                rec.opMode = ChunkIngestBridge.OP_LEGACY_1710_SPLIT;
                rec.bpe = 0;
                rec.flags = msb2048 != null ? ChunkIngestBridge.FLAG_LEGACY_HAS_MSB : 0;
                rec.dim = dim;
                rec.sx = sx;
                rec.sy = sy;
                rec.sz = sz;
                rec.paletteLen = 0;
                rec.longCount = 0;
                rec.palette = null;
                rec.longs = null;
                rec.legacyLsb = lsb4096;
                rec.legacyMsb = msb2048;
                rec.legacyMeta = meta2048;
                try {
                    return recordSectionLocked(rec, opaqueByState);
                } finally {
                    rec.legacyLsb = null;
                    rec.legacyMsb = null;
                    rec.legacyMeta = null;
                }
            }
        }

        /** Removes the section at {@code (dim, sx, sy, sz)}; returns {@code true} if present. */
        public boolean unloadSection(int dim, int sx, int sy, int sz) {
            synchronized (writeLock) {
                return unloadSectionLocked(dim, sx, sy, sz);
            }
        }

        /** Removes every loaded section in chunk column {@code (dim, cx, cz)}; returns count removed. */
        public int unloadColumn(int dim, int cx, int cz) {
            synchronized (writeLock) {
                return unloadColumnLocked(dim, cx, cz);
            }
        }

        /** Removes every loaded section belonging to {@code dim}; returns count removed. */
        public int unloadWorld(int dim) {
            synchronized (writeLock) {
                if (activeCount == 0) {
                    return 0;
                }
                int removed = 0;
                for (int i = 0; i < capacity; i++) {
                    if (slotState.get(i) != SLOT_EMPTY && slotDim.get(i) == dim) {
                        clearSlotLocked(i);
                        removed++;
                    }
                }
                return removed;
            }
        }

        /** Removes all loaded sections from this lookup table. */
        public void clear() {
            synchronized (writeLock) {
                if (activeCount == 0) {
                    return;
                }
                for (int i = 0; i < capacity; i++) {
                    if (slotState.get(i) != SLOT_EMPTY) {
                        clearSlotLocked(i);
                    }
                }
            }
        }

        private boolean recordSectionLocked(ChunkIngestBridge.SectionRecord rec, boolean[] opaqueByState) {
            switch (rec.opMode) {
                case ChunkIngestBridge.OP_UNLOAD_SECTION:
                    unloadSectionLocked(rec.dim, rec.sx, rec.sy, rec.sz);
                    return true;
                case ChunkIngestBridge.OP_UNLOAD_COLUMN:
                    unloadColumnLocked(rec.dim, rec.sx, rec.sz);
                    return true;
                case ChunkIngestBridge.OP_UNIFORM: {
                    if (opaqueByState == null
                        || rec.bpe != 0
                        || rec.paletteLen != 1
                        || rec.longCount != 0
                        || (rec.flags & ~ChunkIngestBridge.VALID_FLAGS_MASK) != 0
                        || (rec.flags & ChunkIngestBridge.FLAG_LEGACY_HAS_MSB) != 0
                        || rec.palette == null
                        || rec.palette.length < 1) {
                        unloadSectionLocked(rec.dim, rec.sx, rec.sy, rec.sz);
                        return false;
                    }
                    int st = rec.palette[0] & 0xFFFF;
                    boolean opaque = st < opaqueByState.length && opaqueByState[st];
                    writeSlotLocked(
                        rec.dim, rec.sx, rec.sy, rec.sz,
                        opaque ? SLOT_UNIFORM_OPAQUE : SLOT_UNIFORM_TRANSPARENT,
                        null
                    );
                    return true;
                }
                case ChunkIngestBridge.OP_INDIRECT_PALETTED:
                case ChunkIngestBridge.OP_DIRECT_GLOBAL:
                case ChunkIngestBridge.OP_LEGACY_1710_SPLIT: {
                    if (opaqueByState == null) {
                        unloadSectionLocked(rec.dim, rec.sx, rec.sy, rec.sz);
                        return false;
                    }
                    if (scratchStates == null) {
                        scratchStates = new short[ChunkIngestBridge.SECTION_VOLUME];
                        scratchBits = new long[ChunkIngestBridge.OPAQUE_WORDS];
                    }
                    try {
                        ChunkIngestBridge.unpackStates(rec, scratchStates);
                    } catch (IllegalArgumentException e) {
                        unloadSectionLocked(rec.dim, rec.sx, rec.sy, rec.sz);
                        return false;
                    }
                    int opaqueCount = ChunkIngestBridge.buildOpaqueBits(scratchStates, opaqueByState, scratchBits);
                    int newState;
                    if (opaqueCount == 0) {
                        newState = SLOT_UNIFORM_TRANSPARENT;
                    } else if (opaqueCount == ChunkIngestBridge.SECTION_VOLUME) {
                        newState = SLOT_UNIFORM_OPAQUE;
                    } else {
                        newState = SLOT_BITSET;
                    }
                    writeSlotLocked(rec.dim, rec.sx, rec.sy, rec.sz, newState, scratchBits);
                    return true;
                }
                default:
                    unloadSectionLocked(rec.dim, rec.sx, rec.sy, rec.sz);
                    return false;
            }
        }

        private ChunkIngestBridge.SectionRecord ensureScratchRecordLocked() {
            if (scratchRecord == null) {
                scratchRecord = new ChunkIngestBridge.SectionRecord();
            }
            return scratchRecord;
        }

        private boolean unloadSectionLocked(int dim, int sx, int sy, int sz) {
            if (activeCount == 0) {
                return false;
            }
            int base = sectionBucket(dim, sx, sy, sz, mask);
            for (int p = 0; p < probeWindow; p++) {
                int idx = (base + p) & mask;
                if (slotState.get(idx) != SLOT_EMPTY
                    && slotDim.get(idx) == dim
                    && slotSx.get(idx) == sx
                    && slotSy.get(idx) == sy
                    && slotSz.get(idx) == sz) {
                    clearSlotLocked(idx);
                    return true;
                }
            }
            return false;
        }

        private int unloadColumnLocked(int dim, int cx, int cz) {
            if (activeCount == 0) {
                return 0;
            }
            int removed = 0;
            for (int i = 0; i < capacity; i++) {
                if (slotState.get(i) != SLOT_EMPTY
                    && slotDim.get(i) == dim
                    && slotSx.get(i) == cx
                    && slotSz.get(i) == cz) {
                    clearSlotLocked(i);
                    removed++;
                }
            }
            return removed;
        }

        private void clearSlotLocked(int idx) {
            int seq = slotSeq.get(idx);
            slotSeq.set(idx, seq + 1);
            slotState.set(idx, SLOT_EMPTY);
            slotWriteStamp[idx] = 0L;
            slotSeq.set(idx, seq + 2);
            activeSections = --activeCount;
        }

        private void writeSlotLocked(int dim, int sx, int sy, int sz, int newState, long[] bits64) {
            int base = sectionBucket(dim, sx, sy, sz, mask);
            int emptyIdx = -1;
            int victimIdx = base;
            long victimStamp = Long.MAX_VALUE;
            int targetIdx = -1;
            for (int p = 0; p < probeWindow; p++) {
                int idx = (base + p) & mask;
                int st = slotState.get(idx);
                if (st == SLOT_EMPTY) {
                    if (emptyIdx < 0) {
                        emptyIdx = idx;
                    }
                } else if (slotDim.get(idx) == dim
                    && slotSx.get(idx) == sx
                    && slotSy.get(idx) == sy
                    && slotSz.get(idx) == sz) {
                    targetIdx = idx;
                    break;
                } else {
                    long stamp = slotWriteStamp[idx];
                    if (stamp < victimStamp) {
                        victimStamp = stamp;
                        victimIdx = idx;
                    }
                }
            }
            boolean isNew = false;
            boolean evicted = false;
            if (targetIdx < 0) {
                if (emptyIdx >= 0) {
                    targetIdx = emptyIdx;
                    isNew = true;
                } else {
                    targetIdx = victimIdx;
                    evicted = true;
                }
            }
            int seq = slotSeq.get(targetIdx);
            slotSeq.set(targetIdx, seq + 1);
            if (newState == SLOT_BITSET) {
                AtomicLongArray bits = slotBits.get(targetIdx);
                if (bits == null) {
                    bits = new AtomicLongArray(ChunkIngestBridge.OPAQUE_WORDS);
                    slotBits.set(targetIdx, bits);
                }
                for (int w = 0; w < ChunkIngestBridge.OPAQUE_WORDS; w++) {
                    bits.lazySet(w, bits64[w]);
                }
            }
            slotDim.set(targetIdx, dim);
            slotSx.set(targetIdx, sx);
            slotSy.set(targetIdx, sy);
            slotSz.set(targetIdx, sz);
            slotState.set(targetIdx, newState);
            slotWriteStamp[targetIdx] = ++writeClock;
            slotSeq.set(targetIdx, seq + 2);
            if (isNew) {
                activeSections = ++activeCount;
            } else if (evicted) {
                evictionCount = ++evictions;
            }
        }

        private int readSlotWithRetry(int idx, int dim, int sx, int sy, int sz, int wordIdx, long bitMask) {
            for (int attempt = 0; attempt < READ_RETRY_LIMIT; attempt++) {
                int s1 = slotSeq.get(idx);
                if ((s1 & 1) != 0) {
                    continue;
                }
                int st = slotState.get(idx);
                if (st == SLOT_EMPTY) {
                    if (slotSeq.get(idx) == s1) {
                        return SLOT_RETRY_MISS;
                    }
                    continue;
                }
                if (slotDim.get(idx) == dim
                    && slotSx.get(idx) == sx
                    && slotSy.get(idx) == sy
                    && slotSz.get(idx) == sz) {
                    int val = decodeSlotState(idx, st, wordIdx, bitMask);
                    if (slotSeq.get(idx) == s1) {
                        return val;
                    }
                    continue;
                }
                if (slotSeq.get(idx) == s1) {
                    return SLOT_RETRY_MISS;
                }
            }
            return OPACITY_UNKNOWN;
        }

        private int decodeSlotState(int idx, int st, int wordIdx, long bitMask) {
            if (st == SLOT_UNIFORM_OPAQUE) {
                return OPACITY_OPAQUE;
            }
            if (st == SLOT_UNIFORM_TRANSPARENT) {
                return OPACITY_TRANSPARENT;
            }
            if (st == SLOT_BITSET) {
                AtomicLongArray bits = slotBits.get(idx);
                if (bits == null) {
                    return OPACITY_UNKNOWN;
                }
                return (bits.get(wordIdx) & bitMask) != 0L ? OPACITY_OPAQUE : OPACITY_TRANSPARENT;
            }
            return OPACITY_UNKNOWN;
        }

        private static int sectionBucket(int dim, int sx, int sy, int sz, int mask) {
            long h = mix64(((long) dim * 0x9E3779B97F4A7C15L) ^ sx);
            h = mix64(h ^ ((long) sy * 0xBF58476D1CE4E5B9L));
            h = mix64(h ^ ((long) sz * 0x94D049BB133111EBL));
            return ((int) h) & mask;
        }
    }

    /** Immutable snapshot of {@link VesselCullBridge} telemetry counters. */
    public static final class CullBridgeStats {
        private final long fastQueries;
        private final long sectionBitsetCulled;
        private final long ddaCulled;
        private final long ddaVisible;
        private final long cacheHits;
        private final long cacheMisses;
        private final long exemptPasses;
        private final long asyncJobsRun;
        private final long raysCast;

        /** Constructs an immutable telemetry snapshot. */
        public CullBridgeStats(
            long fastQueries,
            long sectionBitsetCulled,
            long ddaCulled,
            long ddaVisible,
            long cacheHits,
            long cacheMisses,
            long exemptPasses,
            long asyncJobsRun,
            long raysCast
        ) {
            this.fastQueries = fastQueries;
            this.sectionBitsetCulled = sectionBitsetCulled;
            this.ddaCulled = ddaCulled;
            this.ddaVisible = ddaVisible;
            this.cacheHits = cacheHits;
            this.cacheMisses = cacheMisses;
            this.exemptPasses = exemptPasses;
            this.asyncJobsRun = asyncJobsRun;
            this.raysCast = raysCast;
        }

        /** Total enabled calls to {@code isEntityVisibleFast} / {@code isBlockEntityVisibleFast}. */
        public long fastQueries() {
            return fastQueries;
        }

        /** Total targets culled directly by Stage 1 {@link SectionVisBitset}. */
        public long sectionBitsetCulled() {
            return sectionBitsetCulled;
        }

        /** Total async DDA evaluations that confirmed occlusion across all tested rays. */
        public long ddaCulled() {
            return ddaCulled;
        }

        /** Total async DDA evaluations that reported visible (including fail-open results). */
        public long ddaVisible() {
            return ddaVisible;
        }

        /** Total Stage 2 cache hits served directly on the render thread. */
        public long cacheHits() {
            return cacheHits;
        }

        /** Total Stage 2 cache misses that failed open and queued async DDA work. */
        public long cacheMisses() {
            return cacheMisses;
        }

        /** Total fast queries bypassed via exempt flags, proximity, size, or invalid state. */
        public long exemptPasses() {
            return exemptPasses;
        }

        /** Total async DDA jobs actually raycast by the background worker thread. */
        public long asyncJobsRun() {
            return asyncJobsRun;
        }

        /** Total individual DDA rays cast by the background worker thread. */
        public long raysCast() {
            return raysCast;
        }

        @Override
        public String toString() {
            return "CullBridgeStats{fastQueries=" + fastQueries
                + ", sectionBitsetCulled=" + sectionBitsetCulled
                + ", ddaCulled=" + ddaCulled
                + ", ddaVisible=" + ddaVisible
                + ", cacheHits=" + cacheHits
                + ", cacheMisses=" + cacheMisses
                + ", exemptPasses=" + exemptPasses
                + ", asyncJobsRun=" + asyncJobsRun
                + ", raysCast=" + raysCast + '}';
        }
    }

    // -------------------------------------------------------------------------
    // Stage 1: Double-buffered SectionVisBitset
    // -------------------------------------------------------------------------

    /**
     * Double-buffered, lock-free-read packed chunk-section visibility bitset.
     *
     * <p>Covers {@code [originSx..originSx+sizeX) x [originSy..originSy+sizeY) x
     * [originSz..originSz+sizeZ)} with canonical bit index
     * {@code (ly * sizeZ + lz) * sizeX + lx}, matching {@link VesselPatchHooks#sectionGridSlot},
     * {@code perf_terrain}, and {@code entitycull}. Bit {@code 1} means visible; bit {@code 0}
     * means hidden.
     *
     * <p>Each {@code publish*} call copies into the inactive backing {@code long[]} buffer (zero
     * array allocation after warmup once sized for the current view volume) and atomically swaps
     * a single {@code volatile} snapshot reference. Publishers should invoke {@code publish*} at
     * most once per frame (serialized externally or on the render thread).
     */
    public static final class SectionVisBitset {
        private final Object publishLock = new Object();
        private long[] bufferA;
        private long[] bufferB;
        private volatile Snapshot active;

        /** Creates an empty bitset (all queries fail open to {@code true}). */
        public SectionVisBitset() {
        }

        /**
         * Computes the canonical packed bit index {@code (ly * sizeZ + lz) * sizeX + lx}, or
         * {@code -1} if outside bounds or if the dimensions are invalid.
         */
        public static int slot(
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
            return VesselPatchHooks.sectionGridSlot(
                originSx, originSy, originSz, sizeX, sizeY, sizeZ, sx, sy, sz
            );
        }

        /**
         * Returns the number of packed {@code long} words required for {@code (sizeX, sizeY, sizeZ)},
         * or {@code 0} if any dimension is non-positive or exceeds
         * {@link #MAX_VISIBLE_GRID_SECTIONS}.
         */
        public static int requiredWords(int sizeX, int sizeY, int sizeZ) {
            return VesselPatchHooks.requiredVisibleGridWords(sizeX, sizeY, sizeZ);
        }

        /** Publishes a packed {@code long[]} snapshot starting at index {@code 0}. */
        public boolean publish(
            int dim,
            int originSx,
            int originSy,
            int originSz,
            int sizeX,
            int sizeY,
            int sizeZ,
            long[] srcBits
        ) {
            return publish(dim, originSx, originSy, originSz, sizeX, sizeY, sizeZ, srcBits, 0, 0, 0);
        }

        /**
         * Publishes a packed {@code long[]} snapshot into the inactive double-buffer slot and
         * swaps it live. Clears the snapshot and returns {@code false} if the arguments are invalid.
         */
        public boolean publish(
            int dim,
            int originSx,
            int originSy,
            int originSz,
            int sizeX,
            int sizeY,
            int sizeZ,
            long[] srcBits,
            int srcOffset,
            int frameEpoch,
            int worldEditGen
        ) {
            int words = requiredWords(sizeX, sizeY, sizeZ);
            if (words <= 0 || srcBits == null || srcOffset < 0 || srcOffset > srcBits.length - words) {
                clear();
                return false;
            }
            long totalSections = (long) sizeX * (long) sizeY * (long) sizeZ;
            synchronized (publishLock) {
                long[] dst = acquireBackBufferLocked(words);
                System.arraycopy(srcBits, srcOffset, dst, 0, words);
                maskTrailingBits(dst, words, totalSections);
                active = new Snapshot(
                    dim, originSx, originSy, originSz, sizeX, sizeY, sizeZ,
                    words, frameEpoch, worldEditGen, dst
                );
            }
            return true;
        }

        /**
         * Publishes a snapshot from a little-endian {@link OffHeapRegion} beginning with the
         * canonical 32-byte header
         * {@code [frameEpoch, minSx, minSy, minSz, dimX, dimY, dimZ, worldEditGen]} followed by
         * packed little-endian {@code u64} visibility words. Clears the snapshot and returns
         * {@code false} when the region is null, truncated, or contains invalid dimensions.
         */
        public boolean publishFromOffHeap(int dim, OffHeapRegion region, long baseOffset) {
            if (region == null || baseOffset < 0L) {
                clear();
                return false;
            }
            long byteSize = region.byteSize();
            if (baseOffset > byteSize - OFFHEAP_HEADER_BYTES) {
                clear();
                return false;
            }
            int frameEpoch;
            int minSx;
            if ((baseOffset & 7L) == 0L) {
                long w0 = region.loadLongAcquire(baseOffset);
                frameEpoch = (int) w0;
                minSx = (int) (w0 >>> 32);
            } else {
                frameEpoch = region.getInt(baseOffset + OFFHEAP_OFF_FRAME_EPOCH);
                minSx = region.getInt(baseOffset + OFFHEAP_OFF_MIN_SX);
            }
            int minSy = region.getInt(baseOffset + OFFHEAP_OFF_MIN_SY);
            int minSz = region.getInt(baseOffset + OFFHEAP_OFF_MIN_SZ);
            int dimX = region.getInt(baseOffset + OFFHEAP_OFF_DIM_X);
            int dimY = region.getInt(baseOffset + OFFHEAP_OFF_DIM_Y);
            int dimZ = region.getInt(baseOffset + OFFHEAP_OFF_DIM_Z);
            int worldEditGen = region.getInt(baseOffset + OFFHEAP_OFF_WORLD_EDIT_GEN);
            return publishFromOffHeap(
                dim, minSx, minSy, minSz, dimX, dimY, dimZ,
                region, baseOffset + OFFHEAP_OFF_BITS, frameEpoch, worldEditGen
            );
        }

        /**
         * Publishes packed little-endian {@code u64} visibility words from an {@link OffHeapRegion}
         * using explicit origin and dimensions.
         */
        public boolean publishFromOffHeap(
            int dim,
            int originSx,
            int originSy,
            int originSz,
            int sizeX,
            int sizeY,
            int sizeZ,
            OffHeapRegion region,
            long bitsOffset,
            int frameEpoch,
            int worldEditGen
        ) {
            int words = requiredWords(sizeX, sizeY, sizeZ);
            if (words <= 0 || region == null || bitsOffset < 0L) {
                clear();
                return false;
            }
            long payloadBytes = ((long) words) << 3;
            if (bitsOffset > region.byteSize() - payloadBytes) {
                clear();
                return false;
            }
            long totalSections = (long) sizeX * (long) sizeY * (long) sizeZ;
            synchronized (publishLock) {
                long[] dst = acquireBackBufferLocked(words);
                for (int i = 0; i < words; i++) {
                    dst[i] = region.getLong(bitsOffset + (((long) i) << 3));
                }
                maskTrailingBits(dst, words, totalSections);
                active = new Snapshot(
                    dim, originSx, originSy, originSz, sizeX, sizeY, sizeZ,
                    words, frameEpoch, worldEditGen, dst
                );
            }
            return true;
        }

        /** Clears the active snapshot so every lookup fails open to {@code true}. */
        public void clear() {
            synchronized (publishLock) {
                active = null;
            }
        }

        /** Clears the active snapshot only if it belongs to {@code dim}. */
        public void clearIfDim(int dim) {
            Snapshot snap = active;
            if (snap == null || snap.dim != dim) {
                return;
            }
            synchronized (publishLock) {
                if (active != null && active.dim == dim) {
                    active = null;
                }
            }
        }

        /** Returns {@code true} when a visibility snapshot is currently active. */
        public boolean hasSnapshot() {
            return active != null;
        }

        /** Returns the frame epoch of the active snapshot, or {@code 0} if empty. */
        public int frameEpoch() {
            Snapshot snap = active;
            return snap != null ? snap.frameEpoch : 0;
        }

        /** Returns the world-edit generation of the active snapshot, or {@code 0} if empty. */
        public int worldEditGen() {
            Snapshot snap = active;
            return snap != null ? snap.worldEditGen : 0;
        }

        /**
         * O(1) single bit-test for chunk section {@code (sx, sy, sz)} in dimension {@code dim}.
         * Fails open to {@code true} when empty, when {@code dim} does not match, or when the
         * section lies outside the published grid box.
         */
        public boolean isSectionVisible(int dim, int sx, int sy, int sz) {
            Snapshot snap = active;
            if (snap == null || snap.dim != dim) {
                return true;
            }
            return snap.isVisibleOrOutside(sx, sy, sz);
        }

        /**
         * Returns {@code true} when any section in the inclusive box
         * {@code [minSx..maxSx] x [minSy..maxSy] x [minSz..maxSz]} is visible or outside bounds,
         * or when the query is empty, inverted, mismatched in dimension, or spans more than
         * {@link #MAX_ENTITY_AABB_SECTIONS} sections.
         */
        public boolean isAnySectionVisible(
            int dim,
            int minSx,
            int minSy,
            int minSz,
            int maxSx,
            int maxSy,
            int maxSz
        ) {
            Snapshot snap = active;
            if (snap == null || snap.dim != dim) {
                return true;
            }
            if (minSx > maxSx || minSy > maxSy || minSz > maxSz) {
                return true;
            }
            long spanX = (long) maxSx - (long) minSx + 1L;
            long spanY = (long) maxSy - (long) minSy + 1L;
            long spanZ = (long) maxSz - (long) minSz + 1L;
            if (spanX > MAX_ENTITY_AABB_SECTIONS
                || spanY > MAX_ENTITY_AABB_SECTIONS
                || spanZ > MAX_ENTITY_AABB_SECTIONS
                || spanX * spanY * spanZ > MAX_ENTITY_AABB_SECTIONS) {
                return true;
            }
            for (int sy = minSy; ; sy++) {
                for (int sz = minSz; ; sz++) {
                    for (int sx = minSx; ; sx++) {
                        if (snap.isVisibleOrOutside(sx, sy, sz)) {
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

        /**
         * Copies the active snapshot into a fresh {@code long[]} and publishes it to
         * {@link VesselPatchHooks#setVisibleSectionGrid} (preserving {@link VesselPatchHooks}'s
         * immutability requirement across subsequent double-buffer swaps), or clears it if empty.
         */
        public boolean syncToPatchHooks() {
            Snapshot snap;
            long[] copy;
            synchronized (publishLock) {
                snap = active;
                if (snap == null) {
                    copy = null;
                } else {
                    copy = Arrays.copyOf(snap.bits, snap.wordCount);
                }
            }
            if (snap == null || copy == null) {
                VesselPatchHooks.clearVisibleSectionGrid();
                return false;
            }
            VesselPatchHooks.setVisibleSectionGrid(
                snap.originSx,
                snap.originSy,
                snap.originSz,
                snap.sizeX,
                snap.sizeY,
                snap.sizeZ,
                copy
            );
            return true;
        }

        private long[] acquireBackBufferLocked(int requiredWords) {
            Snapshot cur = active;
            boolean useA = (cur == null || cur.bits != bufferA);
            long[] buf = useA ? bufferA : bufferB;
            if (buf == null || buf.length < requiredWords) {
                buf = new long[requiredWords];
                if (useA) {
                    bufferA = buf;
                } else {
                    bufferB = buf;
                }
            }
            return buf;
        }

        private static void maskTrailingBits(long[] dst, int words, long totalSections) {
            int rem = (int) (totalSections & 63L);
            if (rem != 0) {
                dst[words - 1] &= (1L << rem) - 1L;
            }
        }

        private static final class Snapshot {
            final int dim;
            final int originSx;
            final int originSy;
            final int originSz;
            final int sizeX;
            final int sizeY;
            final int sizeZ;
            final int wordCount;
            final int frameEpoch;
            final int worldEditGen;
            final long[] bits;

            Snapshot(
                int dim,
                int originSx,
                int originSy,
                int originSz,
                int sizeX,
                int sizeY,
                int sizeZ,
                int wordCount,
                int frameEpoch,
                int worldEditGen,
                long[] bits
            ) {
                this.dim = dim;
                this.originSx = originSx;
                this.originSy = originSy;
                this.originSz = originSz;
                this.sizeX = sizeX;
                this.sizeY = sizeY;
                this.sizeZ = sizeZ;
                this.wordCount = wordCount;
                this.frameEpoch = frameEpoch;
                this.worldEditGen = worldEditGen;
                this.bits = bits;
            }

            boolean isVisibleOrOutside(int sx, int sy, int sz) {
                long dx = (long) sx - (long) originSx;
                long dy = (long) sy - (long) originSy;
                long dz = (long) sz - (long) originSz;
                if (dx < 0L || dy < 0L || dz < 0L
                    || dx >= sizeX || dy >= sizeY || dz >= sizeZ) {
                    return true;
                }
                int slot = (int) ((dy * (long) sizeZ + dz) * (long) sizeX + dx);
                return (bits[slot >>> 6] & (1L << (slot & 63))) != 0L;
            }
        }
    }

    // -------------------------------------------------------------------------
    // Stage 2A: Exact Amanatides-Woo 9-ray DDA voxel occlusion raycaster
    // -------------------------------------------------------------------------

    /**
     * Zero-allocation, double-precision Amanatides-Woo (1987) 3D DDA 9-ray voxel occlusion
     * raycaster.
     *
     * <p>Casts rays from camera {@code (camX, camY, camZ)} to the center and up to 8 corners of
     * the target AABB expanded by {@code pad} (default {@code 0.0625} blocks). Returns visible on
     * the very first ray that reaches the target AABB without hitting a known-opaque voxel, and
     * returns occluded only when every tested ray terminates in a known-opaque voxel
     * ({@code > 0}) within {@code maxSteps} ({@code <= 128}).
     *
     * <p>Simultaneously advances all axes tied within {@code 1e-12} on voxel-boundary crossings so
     * diagonal rays grazing a shared edge never suffer axis-order false culls.
     */
    public static final class DdaRaycaster {
        private final double aabbPad;
        private final int maxSteps;
        private final LongAdder totalRaysCast = new LongAdder();

        /** Creates a raycaster with default pad ({@code 0.0625}) and step cap ({@code 128}). */
        public DdaRaycaster() {
            this(DEFAULT_AABB_PAD, DEFAULT_MAX_STEPS);
        }

        /** Creates a raycaster with explicit AABB padding and step cap ({@code 1..128}). */
        public DdaRaycaster(double aabbPad, int maxSteps) {
            if (!Double.isFinite(aabbPad) || aabbPad < 0.0d) {
                throw new IllegalArgumentException("aabbPad must be finite and >= 0: " + aabbPad);
            }
            if (maxSteps <= 0 || maxSteps > MAX_DDA_STEPS) {
                throw new IllegalArgumentException(
                    "maxSteps must be in [1, " + MAX_DDA_STEPS + "]: " + maxSteps
                );
            }
            this.aabbPad = aabbPad;
            this.maxSteps = maxSteps;
        }

        /** Returns the configured conservative AABB expansion pad in blocks. */
        public double aabbPad() {
            return aabbPad;
        }

        /** Returns the configured per-ray DDA step cap. */
        public int maxSteps() {
            return maxSteps;
        }

        /** Returns the cumulative number of rays cast through this raycaster instance. */
        public long totalRaysCast() {
            return totalRaysCast.sum();
        }

        /** Resets {@link #totalRaysCast()} to zero. */
        public void resetStats() {
            totalRaysCast.reset();
        }

        /**
         * Returns {@code true} when a packed result from {@link #traceAabbPacked} represents a
         * visible target (including fail-open {@code 0}).
         */
        public static boolean isVisibleResult(int packed) {
            return packed >= 0;
        }

        /** Extracts the non-negative ray count from a packed {@link #traceAabbPacked} result. */
        public static int raysCastFromResult(int packed) {
            return packed < 0 ? -packed : packed;
        }

        /** Tests AABB visibility using this raycaster's configured pad and step cap. */
        public boolean isAabbVisible(
            ChunkOpacityLookup lookup,
            double camX,
            double camY,
            double camZ,
            double minX,
            double minY,
            double minZ,
            double maxX,
            double maxY,
            double maxZ
        ) {
            int packed = traceAabbPacked(
                lookup, camX, camY, camZ, minX, minY, minZ, maxX, maxY, maxZ, aabbPad, maxSteps
            );
            int rays = raysCastFromResult(packed);
            if (rays > 0) {
                totalRaysCast.add(rays);
            }
            return packed >= 0;
        }

        /** Tests AABB visibility with an explicit step cap, returning a packed visibility/ray count. */
        public int traceAabb(
            ChunkOpacityLookup lookup,
            double camX,
            double camY,
            double camZ,
            double minX,
            double minY,
            double minZ,
            double maxX,
            double maxY,
            double maxZ,
            int maxStepsOverride
        ) {
            int packed = traceAabbPacked(
                lookup, camX, camY, camZ, minX, minY, minZ, maxX, maxY, maxZ,
                aabbPad, maxStepsOverride
            );
            int rays = raysCastFromResult(packed);
            if (rays > 0) {
                totalRaysCast.add(rays);
            }
            return packed;
        }

        /**
         * Static zero-allocation visibility test using {@link #DEFAULT_AABB_PAD} ({@code 0.0625})
         * and {@code maxSteps} (clamped to {@code <= 128}).
         */
        public static boolean isAabbVisible(
            ChunkOpacityLookup lookup,
            double camX,
            double camY,
            double camZ,
            double minX,
            double minY,
            double minZ,
            double maxX,
            double maxY,
            double maxZ,
            int maxSteps
        ) {
            return traceAabbPacked(
                lookup, camX, camY, camZ, minX, minY, minZ, maxX, maxY, maxZ,
                DEFAULT_AABB_PAD, maxSteps
            ) >= 0;
        }

        /**
         * Static zero-allocation 9-ray DDA trace returning a packed {@code int}:
         * <ul>
         *   <li>{@code 0}: visible via immediate fail-open (0 rays cast).</li>
         *   <li>{@code +1..+9}: visible on the {@code k}-th ray (early-out).</li>
         *   <li>{@code -1..-9}: occluded after all {@code k} rays hit known-opaque voxels.</li>
         * </ul>
         */
        public static int traceAabbPacked(
            ChunkOpacityLookup lookup,
            double camX,
            double camY,
            double camZ,
            double minX,
            double minY,
            double minZ,
            double maxX,
            double maxY,
            double maxZ,
            double pad,
            int maxSteps
        ) {
            if (lookup == null || maxSteps <= 0 || !Double.isFinite(pad) || pad < 0.0d) {
                return 0;
            }
            if (!isCoordInRange(camX) || !isCoordInRange(camY) || !isCoordInRange(camZ)
                || !isCoordInRange(minX) || !isCoordInRange(minY) || !isCoordInRange(minZ)
                || !isCoordInRange(maxX) || !isCoordInRange(maxY) || !isCoordInRange(maxZ)
                || minX > maxX || minY > maxY || minZ > maxZ) {
                return 0;
            }
            double pMinX = minX - pad;
            double pMinY = minY - pad;
            double pMinZ = minZ - pad;
            double pMaxX = maxX + pad;
            double pMaxY = maxY + pad;
            double pMaxZ = maxZ + pad;
            if (!isCoordInRange(pMinX) || !isCoordInRange(pMinY) || !isCoordInRange(pMinZ)
                || !isCoordInRange(pMaxX) || !isCoordInRange(pMaxY) || !isCoordInRange(pMaxZ)) {
                return 0;
            }
            int limit = maxSteps > MAX_DDA_STEPS ? MAX_DDA_STEPS : maxSteps;
            int camVx = (int) Math.floor(camX);
            int camVy = (int) Math.floor(camY);
            int camVz = (int) Math.floor(camZ);
            int boxVx0 = (int) Math.floor(pMinX);
            int boxVy0 = (int) Math.floor(pMinY);
            int boxVz0 = (int) Math.floor(pMinZ);
            int boxVx1 = (int) Math.floor(pMaxX);
            int boxVy1 = (int) Math.floor(pMaxY);
            int boxVz1 = (int) Math.floor(pMaxZ);
            if (camVx >= boxVx0 && camVx <= boxVx1
                && camVy >= boxVy0 && camVy <= boxVy1
                && camVz >= boxVz0 && camVz <= boxVz1) {
                return 0;
            }

            double midX = minX + (maxX - minX) * 0.5d;
            double midY = minY + (maxY - minY) * 0.5d;
            double midZ = minZ + (maxZ - minZ) * 0.5d;
            int rays = 1;
            if (isRayVisibleToBox(
                lookup, camX, camY, camZ, camVx, camVy, camVz,
                midX, midY, midZ, boxVx0, boxVy0, boxVz0, boxVx1, boxVy1, boxVz1, limit
            )) {
                return rays;
            }
            if (pMinX == pMaxX && pMinY == pMaxY && pMinZ == pMaxZ) {
                return -rays;
            }

            // 8 padded AABB corners without allocating any array.
            for (int corner = 0; corner < 8; corner++) {
                double tx = (corner & 1) == 0 ? pMinX : pMaxX;
                double ty = (corner & 2) == 0 ? pMinY : pMaxY;
                double tz = (corner & 4) == 0 ? pMinZ : pMaxZ;
                rays++;
                if (isRayVisibleToBox(
                    lookup, camX, camY, camZ, camVx, camVy, camVz,
                    tx, ty, tz, boxVx0, boxVy0, boxVz0, boxVx1, boxVy1, boxVz1, limit
                )) {
                    return rays;
                }
            }
            return -rays;
        }

        /**
         * Traces a single ray from {@code (camX, camY, camZ)} to {@code (dstX, dstY, dstZ)}.
         * Returns {@code true} (visible) unless a strictly intermediate voxel is known opaque
         * ({@code > 0}) within {@code maxSteps} ({@code <= 128}).
         */
        public static boolean isRayVisible(
            ChunkOpacityLookup lookup,
            double camX,
            double camY,
            double camZ,
            double dstX,
            double dstY,
            double dstZ,
            int maxSteps
        ) {
            if (lookup == null || maxSteps <= 0) {
                return true;
            }
            if (!isCoordInRange(camX) || !isCoordInRange(camY) || !isCoordInRange(camZ)
                || !isCoordInRange(dstX) || !isCoordInRange(dstY) || !isCoordInRange(dstZ)) {
                return true;
            }
            int limit = maxSteps > MAX_DDA_STEPS ? MAX_DDA_STEPS : maxSteps;
            int camVx = (int) Math.floor(camX);
            int camVy = (int) Math.floor(camY);
            int camVz = (int) Math.floor(camZ);
            int dstVx = (int) Math.floor(dstX);
            int dstVy = (int) Math.floor(dstY);
            int dstVz = (int) Math.floor(dstZ);
            return isRayVisibleToBox(
                lookup, camX, camY, camZ, camVx, camVy, camVz,
                dstX, dstY, dstZ, dstVx, dstVy, dstVz, dstVx, dstVy, dstVz, limit
            );
        }

        private static boolean isRayVisibleToBox(
            ChunkOpacityLookup lookup,
            double camX,
            double camY,
            double camZ,
            int vx,
            int vy,
            int vz,
            double dstX,
            double dstY,
            double dstZ,
            int boxVx0,
            int boxVy0,
            int boxVz0,
            int boxVx1,
            int boxVy1,
            int boxVz1,
            int maxSteps
        ) {
            int tx = (int) Math.floor(dstX);
            int ty = (int) Math.floor(dstY);
            int tz = (int) Math.floor(dstZ);
            if (vx == tx && vy == ty && vz == tz) {
                return true;
            }
            double dx = dstX - camX;
            double dy = dstY - camY;
            double dz = dstZ - camZ;

            int stepX;
            double tMaxX;
            double tDeltaX;
            if (vx == tx || dx == 0.0d) {
                stepX = 0;
                tMaxX = Double.POSITIVE_INFINITY;
                tDeltaX = Double.POSITIVE_INFINITY;
            } else if ((dx > 0.0d && tx < vx) || (dx < 0.0d && tx > vx)) {
                return true;
            } else {
                double inv = 1.0d / Math.abs(dx);
                if (!Double.isFinite(inv)) {
                    return true;
                }
                if (dx > 0.0d) {
                    double dist = (vx + 1.0d) - camX;
                    stepX = 1;
                    tMaxX = (dist > 0.0d ? dist : 0.0d) * inv;
                } else {
                    double dist = camX - vx;
                    stepX = -1;
                    tMaxX = (dist > 0.0d ? dist : 0.0d) * inv;
                }
                tDeltaX = inv;
            }

            int stepY;
            double tMaxY;
            double tDeltaY;
            if (vy == ty || dy == 0.0d) {
                stepY = 0;
                tMaxY = Double.POSITIVE_INFINITY;
                tDeltaY = Double.POSITIVE_INFINITY;
            } else if ((dy > 0.0d && ty < vy) || (dy < 0.0d && ty > vy)) {
                return true;
            } else {
                double inv = 1.0d / Math.abs(dy);
                if (!Double.isFinite(inv)) {
                    return true;
                }
                if (dy > 0.0d) {
                    double dist = (vy + 1.0d) - camY;
                    stepY = 1;
                    tMaxY = (dist > 0.0d ? dist : 0.0d) * inv;
                } else {
                    double dist = camY - vy;
                    stepY = -1;
                    tMaxY = (dist > 0.0d ? dist : 0.0d) * inv;
                }
                tDeltaY = inv;
            }

            int stepZ;
            double tMaxZ;
            double tDeltaZ;
            if (vz == tz || dz == 0.0d) {
                stepZ = 0;
                tMaxZ = Double.POSITIVE_INFINITY;
                tDeltaZ = Double.POSITIVE_INFINITY;
            } else if ((dz > 0.0d && tz < vz) || (dz < 0.0d && tz > vz)) {
                return true;
            } else {
                double inv = 1.0d / Math.abs(dz);
                if (!Double.isFinite(inv)) {
                    return true;
                }
                if (dz > 0.0d) {
                    double dist = (vz + 1.0d) - camZ;
                    stepZ = 1;
                    tMaxZ = (dist > 0.0d ? dist : 0.0d) * inv;
                } else {
                    double dist = camZ - vz;
                    stepZ = -1;
                    tMaxZ = (dist > 0.0d ? dist : 0.0d) * inv;
                }
                tDeltaZ = inv;
            }

            for (int step = 0; step < maxSteps; step++) {
                double tMin = Math.min(tMaxX, Math.min(tMaxY, tMaxZ));
                if (!Double.isFinite(tMin)) {
                    return true;
                }
                double cutoff = tMin + DDA_TIE_EPS;
                if (stepX != 0 && tMaxX <= cutoff) {
                    vx += stepX;
                    if (vx == tx) {
                        stepX = 0;
                        tMaxX = Double.POSITIVE_INFINITY;
                    } else {
                        tMaxX += tDeltaX;
                    }
                }
                if (stepY != 0 && tMaxY <= cutoff) {
                    vy += stepY;
                    if (vy == ty) {
                        stepY = 0;
                        tMaxY = Double.POSITIVE_INFINITY;
                    } else {
                        tMaxY += tDeltaY;
                    }
                }
                if (stepZ != 0 && tMaxZ <= cutoff) {
                    vz += stepZ;
                    if (vz == tz) {
                        stepZ = 0;
                        tMaxZ = Double.POSITIVE_INFINITY;
                    } else {
                        tMaxZ += tDeltaZ;
                    }
                }
                if (vx >= boxVx0 && vx <= boxVx1
                    && vy >= boxVy0 && vy <= boxVy1
                    && vz >= boxVz0 && vz <= boxVz1) {
                    return true;
                }
                int opacity = lookup.isOpaque(vx, vy, vz);
                if (opacity > OPACITY_TRANSPARENT) {
                    return false;
                }
                if (opacity < OPACITY_TRANSPARENT) {
                    return true;
                }
            }
            return true;
        }
    }

    // -------------------------------------------------------------------------
    // Stage 2B: Lock-free primitive open-addressed async occlusion cache
    // -------------------------------------------------------------------------

    /**
     * Bounded, lock-free-read primitive open-addressed occlusion cache backed by a single
     * low-priority daemon worker thread and a zero-allocation bounded Vyukov MPSC job ring.
     *
     * <p>Every slot is guarded by a monotonic per-slot sequence counter in {@link AtomicIntegerArray}
     * paired with atomic primitive arrays so concurrent readers on any CPU memory model observe a
     * strictly consistent tuple with zero locks, zero boxing, and zero CAS operations on reads.
     */
    public static final class AsyncOcclusionCache implements AutoCloseable {
        private final int capacity;
        private final int mask;
        private final long ttlTicks;
        private final double aabbPad;
        private final int maxSteps;
        private final double moveThresholdSq;

        // Lock-free reader-visible primitive open-addressed table (strict JMM sync order).
        private final AtomicIntegerArray seqs;
        private final AtomicLongArray keys;
        private final AtomicLongArray dimAndGen;
        private final AtomicLongArray ticks;
        private final AtomicLongArray stateAndFlags;
        private final AtomicLongArray centerXBits;
        private final AtomicLongArray centerYBits;
        private final AtomicLongArray centerZBits;

        // Writer-only metadata guarded by tableWriteLock (never touched on render-thread reads).
        private final Object tableWriteLock = new Object();
        private final byte[] slotOccupied;
        private final long[] slotKeys;
        private final int[] slotDims;
        private final long[] slotTicks;
        private final int[] slotMinSx;
        private final int[] slotMinSy;
        private final int[] slotMinSz;
        private final int[] slotMaxSx;
        private final int[] slotMaxSy;
        private final int[] slotMaxSz;
        private final int[] slotCamSx;
        private final int[] slotCamSy;
        private final int[] slotCamSz;
        private int activeCount;

        // Bounded zero-allocation Vyukov MPSC job ring.
        private final int queueCapacity;
        private final int queueMask;
        private final AtomicLongArray qSeq;
        private final AtomicLong qTail = new AtomicLong(0L);
        private long qHead;
        volatile Runnable beforeTailCasForTest;
        volatile Runnable afterTailCasForTest;
        volatile Runnable afterDrainTargetReadForTest;
        private final long[] jId;
        private final int[] jDim;
        private final int[] jFlags;
        private final long[] jTick;
        private final int[] jCamGen;
        private final long[] jDirtySeq;
        private final int[] jInFlightBucket;
        private final long[] jInFlightStamp;
        private final double[] jCamX;
        private final double[] jCamY;
        private final double[] jCamZ;
        private final double[] jMinX;
        private final double[] jMinY;
        private final double[] jMinZ;
        private final double[] jMaxX;
        private final double[] jMaxY;
        private final double[] jMaxZ;

        // In-flight deduplication table (best-effort 64-bit stamp).
        private final int inFlightMask;
        private final AtomicLongArray inFlightStamps;

        // Camera and edit-invalidation generations.
        private final Object cameraLock = new Object();
        private final AtomicInteger cameraGeneration = new AtomicInteger(1);
        private final AtomicLong dirtySeq = new AtomicLong(1L);
        private volatile CameraState camera = CameraState.INVALID;
        private volatile ChunkOpacityLookup opacityLookup;
        // Worker-thread-only reusable adapter binding ChunkIngestOpacityLookup to each job's dim.
        private final WorkerDimLookup workerDimLookup = new WorkerDimLookup();

        // Worker lifecycle and drain barrier.
        private final Object workerLifecycleLock = new Object();
        private final AtomicBoolean workerStarted = new AtomicBoolean(false);
        private final AtomicBoolean shutdownRequested = new AtomicBoolean(false);
        private final AtomicBoolean workerParked = new AtomicBoolean(false);
        private volatile Thread workerThread;

        private final Object drainLock = new Object();
        private final AtomicInteger drainWaiters = new AtomicInteger(0);
        // Exclusive upper bound (pos + 1) of completed FIFO ring slots; written only by the worker.
        private final AtomicLong completedSeq = new AtomicLong(0L);

        // Worker telemetry and error tracking.
        private final LongAdder ddaCulled = new LongAdder();
        private final LongAdder ddaVisible = new LongAdder();
        private final LongAdder asyncJobsRun = new LongAdder();
        private final LongAdder raysCast = new LongAdder();
        private final LongAdder queueDrops = new LongAdder();
        private final AtomicLong errorCount = new AtomicLong(0L);
        private volatile Throwable lastError;

        /** Creates a cache with default sizing and the given opacity lookup. */
        public AsyncOcclusionCache(ChunkOpacityLookup opacityLookup) {
            this(
                DEFAULT_CACHE_CAPACITY,
                DEFAULT_TTL_TICKS,
                DEFAULT_QUEUE_CAPACITY,
                DEFAULT_AABB_PAD,
                DEFAULT_MAX_STEPS,
                DEFAULT_MOVE_THRESHOLD,
                opacityLookup
            );
        }

        /** Creates a cache with explicit capacity, TTL, queue capacity, DDA parameters, and lookup. */
        public AsyncOcclusionCache(
            int capacity,
            long ttlTicks,
            int queueCapacity,
            double aabbPad,
            int maxSteps,
            double moveThreshold,
            ChunkOpacityLookup opacityLookup
        ) {
            if (capacity < MIN_CACHE_CAPACITY
                || capacity > MAX_CACHE_CAPACITY
                || (capacity & (capacity - 1)) != 0) {
                throw new IllegalArgumentException(
                    "capacity must be a power of two in [" + MIN_CACHE_CAPACITY
                        + ", " + MAX_CACHE_CAPACITY + "]: " + capacity
                );
            }
            if (ttlTicks <= 0L) {
                throw new IllegalArgumentException("ttlTicks must be > 0: " + ttlTicks);
            }
            if (queueCapacity < 16
                || queueCapacity > MAX_CACHE_CAPACITY
                || (queueCapacity & (queueCapacity - 1)) != 0) {
                throw new IllegalArgumentException(
                    "queueCapacity must be a power of two in [16, "
                        + MAX_CACHE_CAPACITY + "]: " + queueCapacity
                );
            }
            if (!Double.isFinite(aabbPad) || aabbPad < 0.0d) {
                throw new IllegalArgumentException("aabbPad must be finite and >= 0: " + aabbPad);
            }
            if (maxSteps <= 0 || maxSteps > MAX_DDA_STEPS) {
                throw new IllegalArgumentException(
                    "maxSteps must be in [1, " + MAX_DDA_STEPS + "]: " + maxSteps
                );
            }
            if (!Double.isFinite(moveThreshold) || moveThreshold < 0.0d) {
                throw new IllegalArgumentException(
                    "moveThreshold must be finite and >= 0: " + moveThreshold
                );
            }
            this.capacity = capacity;
            this.mask = capacity - 1;
            this.ttlTicks = ttlTicks;
            this.aabbPad = aabbPad;
            this.maxSteps = maxSteps;
            this.moveThresholdSq = moveThreshold * moveThreshold;
            this.opacityLookup = opacityLookup;

            this.seqs = new AtomicIntegerArray(capacity);
            this.keys = new AtomicLongArray(capacity);
            this.dimAndGen = new AtomicLongArray(capacity);
            this.ticks = new AtomicLongArray(capacity);
            this.stateAndFlags = new AtomicLongArray(capacity);
            this.centerXBits = new AtomicLongArray(capacity);
            this.centerYBits = new AtomicLongArray(capacity);
            this.centerZBits = new AtomicLongArray(capacity);

            this.slotOccupied = new byte[capacity];
            this.slotKeys = new long[capacity];
            this.slotDims = new int[capacity];
            this.slotTicks = new long[capacity];
            this.slotMinSx = new int[capacity];
            this.slotMinSy = new int[capacity];
            this.slotMinSz = new int[capacity];
            this.slotMaxSx = new int[capacity];
            this.slotMaxSy = new int[capacity];
            this.slotMaxSz = new int[capacity];
            this.slotCamSx = new int[capacity];
            this.slotCamSy = new int[capacity];
            this.slotCamSz = new int[capacity];

            this.queueCapacity = queueCapacity;
            this.queueMask = queueCapacity - 1;
            this.qSeq = new AtomicLongArray(queueCapacity);
            for (int i = 0; i < queueCapacity; i++) {
                this.qSeq.set(i, i);
            }
            this.jId = new long[queueCapacity];
            this.jDim = new int[queueCapacity];
            this.jFlags = new int[queueCapacity];
            this.jTick = new long[queueCapacity];
            this.jCamGen = new int[queueCapacity];
            this.jDirtySeq = new long[queueCapacity];
            this.jInFlightBucket = new int[queueCapacity];
            this.jInFlightStamp = new long[queueCapacity];
            this.jCamX = new double[queueCapacity];
            this.jCamY = new double[queueCapacity];
            this.jCamZ = new double[queueCapacity];
            this.jMinX = new double[queueCapacity];
            this.jMinY = new double[queueCapacity];
            this.jMinZ = new double[queueCapacity];
            this.jMaxX = new double[queueCapacity];
            this.jMaxY = new double[queueCapacity];
            this.jMaxZ = new double[queueCapacity];

            this.inFlightMask = capacity - 1;
            this.inFlightStamps = new AtomicLongArray(capacity);
        }

        /** Returns the power-of-two slot capacity of this cache. */
        public int capacity() {
            return capacity;
        }

        /** Returns the entry lifetime in game ticks. */
        public long ttlTicks() {
            return ttlTicks;
        }

        /** Returns the power-of-two capacity of the bounded async job ring. */
        public int queueCapacity() {
            return queueCapacity;
        }

        /** Returns the current atomic camera generation stamp. */
        public int cameraGeneration() {
            return camera.generation;
        }

        /** Returns the number of currently occupied cache slots. */
        public int activeEntries() {
            synchronized (tableWriteLock) {
                return activeCount;
            }
        }

        /** Replaces the {@link ChunkOpacityLookup} read by the background worker. */
        public void setOpacityLookup(ChunkOpacityLookup opacityLookup) {
            this.opacityLookup = opacityLookup;
        }

        /** Updates camera state and bumps the atomic generation stamp on dim/section/move change. */
        public void updateCamera(int dim, double camX, double camY, double camZ) {
            if (!isCoordInRange(camX) || !isCoordInRange(camY) || !isCoordInRange(camZ)) {
                synchronized (cameraLock) {
                    int nextGen = nextCameraGen();
                    camera = new CameraState(
                        0, 0.0d, 0.0d, 0.0d, 0.0d, 0.0d, 0.0d, 0, 0, 0, nextGen, false
                    );
                }
                return;
            }
            int sx = (int) Math.floor(camX * INV_SECTION_EXTENT);
            int sy = (int) Math.floor(camY * INV_SECTION_EXTENT);
            int sz = (int) Math.floor(camZ * INV_SECTION_EXTENT);
            CameraState prev = camera;
            if (prev.valid && prev.dim == dim
                && prev.x == camX && prev.y == camY && prev.z == camZ) {
                return;
            }
            synchronized (cameraLock) {
                prev = camera;
                if (prev.valid && prev.dim == dim
                    && prev.x == camX && prev.y == camY && prev.z == camZ) {
                    return;
                }
                double adx = camX - prev.anchorX;
                double ady = camY - prev.anchorY;
                double adz = camZ - prev.anchorZ;
                boolean moved = !prev.valid
                    || prev.dim != dim
                    || prev.sx != sx || prev.sy != sy || prev.sz != sz
                    || (adx * adx + ady * ady + adz * adz) > moveThresholdSq;
                if (moved) {
                    int nextGen = nextCameraGen();
                    camera = new CameraState(
                        dim, camX, camY, camZ, camX, camY, camZ, sx, sy, sz, nextGen, true
                    );
                } else {
                    camera = new CameraState(
                        dim, camX, camY, camZ,
                        prev.anchorX, prev.anchorY, prev.anchorZ,
                        sx, sy, sz, prev.generation, true
                    );
                }
            }
        }

        CameraState cameraState() {
            return camera;
        }

        /**
         * Lock-free cache lookup returning {@code 1} (visible), {@code 2} (culled), or {@code 0}
         * (miss or stale). Never allocates and never acquires any lock.
         */
        byte lookup(
            long id,
            int dim,
            int camGen,
            int flags,
            long tick,
            double centerX,
            double centerY,
            double centerZ
        ) {
            int base = (int) (mixKey(id, dim) & mask);
            long expectedDimGen = (((long) dim) << 32) | (camGen & 0xFFFF_FFFFL);
            for (int p = 0; p < CACHE_PROBE_WINDOW; p++) {
                int idx = (base + p) & mask;
                int s1 = seqs.get(idx);
                if (s1 == 0) {
                    return STATE_EMPTY;
                }
                if ((s1 & 1) != 0) {
                    continue;
                }
                if (keys.get(idx) != id) {
                    continue;
                }
                long dg = dimAndGen.get(idx);
                long t = ticks.get(idx);
                long sf = stateAndFlags.get(idx);
                double cx = Double.longBitsToDouble(centerXBits.get(idx));
                double cy = Double.longBitsToDouble(centerYBits.get(idx));
                double cz = Double.longBitsToDouble(centerZBits.get(idx));
                if (seqs.get(idx) != s1) {
                    return STATE_EMPTY;
                }
                if (((int) (dg >>> 32)) != dim) {
                    continue;
                }
                byte state = (byte) (sf & 0x3L);
                if (state == STATE_EMPTY) {
                    continue;
                }
                if (dg != expectedDimGen) {
                    return STATE_EMPTY;
                }
                if (((int) (sf >>> 2)) != flags) {
                    return STATE_EMPTY;
                }
                long age = tick - t;
                if (age < 0L || age >= ttlTicks) {
                    return STATE_EMPTY;
                }
                double dx = centerX - cx;
                double dy = centerY - cy;
                double dz = centerZ - cz;
                if (dx * dx + dy * dy + dz * dz > moveThresholdSq) {
                    return STATE_EMPTY;
                }
                return state;
            }
            return STATE_EMPTY;
        }

        /**
         * Enqueues a DDA visibility job into the bounded zero-allocation ring buffer. Returns
         * {@code false} when shut down, no lookup is installed, an identical job is already in
         * flight, or the ring buffer is full (caller fails open to visible).
         */
        boolean enqueue(
            long id,
            int dim,
            CameraState cam,
            int flags,
            long tick,
            double minX,
            double minY,
            double minZ,
            double maxX,
            double maxY,
            double maxZ
        ) {
            if (shutdownRequested.get() || opacityLookup == null) {
                return false;
            }
            long dSeq = dirtySeq.get();
            long h = mixKey(id, dim);
            int bucket = (int) (h & inFlightMask);
            long stamp = mix64(h ^ (((long) cam.generation) * 0xBF58_476D_1CE4_E5B9L) ^ dSeq);
            if (stamp == 0L) {
                stamp = 1L;
            }
            if (inFlightStamps.get(bucket) == stamp) {
                return false;
            }
            if (!workerStarted.get()) {
                ensureWorkerStarted();
                if (shutdownRequested.get()) {
                    return false;
                }
            }
            long pos = qTail.get();
            for (;;) {
                int idx = (int) (pos & queueMask);
                long seq = qSeq.get(idx);
                long diff = seq - pos;
                if (diff == 0L) {
                    Runnable beforeCas = this.beforeTailCasForTest;
                    if (beforeCas != null) {
                        beforeCas.run();
                    }
                    if (qTail.compareAndSet(pos, pos + 1L)) {
                        Runnable afterCas = this.afterTailCasForTest;
                        if (afterCas != null) {
                            afterCas.run();
                        }
                        break;
                    }
                    pos = qTail.get();
                } else if (diff < 0L) {
                    queueDrops.increment();
                    return false;
                } else {
                    pos = qTail.get();
                }
            }
            int idx = (int) (pos & queueMask);
            jId[idx] = id;
            jDim[idx] = dim;
            jFlags[idx] = flags;
            jTick[idx] = tick;
            jCamGen[idx] = cam.generation;
            jDirtySeq[idx] = dSeq;
            jInFlightBucket[idx] = bucket;
            jInFlightStamp[idx] = stamp;
            jCamX[idx] = cam.x;
            jCamY[idx] = cam.y;
            jCamZ[idx] = cam.z;
            jMinX[idx] = minX;
            jMinY[idx] = minY;
            jMinZ[idx] = minZ;
            jMaxX[idx] = maxX;
            jMaxY[idx] = maxY;
            jMaxZ[idx] = maxZ;
            inFlightStamps.set(bucket, stamp);
            qSeq.set(idx, pos + 1L);
            if (workerParked.get() && workerParked.compareAndSet(true, false)) {
                Thread t = workerThread;
                if (t != null) {
                    LockSupport.unpark(t);
                }
            }
            return true;
        }

        /**
         * Immediately invalidates cached entries in {@code dim} whose camera-to-entity section
         * envelope (expanded by 1 section) covers {@code (sx, sy, sz)}, and bumps the dirty
         * sequence so in-flight jobs that started earlier are discarded.
         */
        public void onSectionDirty(int dim, int sx, int sy, int sz) {
            synchronized (tableWriteLock) {
                dirtySeq.incrementAndGet();
                if (activeCount == 0) {
                    return;
                }
                for (int i = 0; i < capacity; i++) {
                    if (slotOccupied[i] == 0 || slotDims[i] != dim) {
                        continue;
                    }
                    int envMinX = Math.min(slotMinSx[i], slotCamSx[i]);
                    int envMaxX = Math.max(slotMaxSx[i], slotCamSx[i]);
                    int envMinY = Math.min(slotMinSy[i], slotCamSy[i]);
                    int envMaxY = Math.max(slotMaxSy[i], slotCamSy[i]);
                    int envMinZ = Math.min(slotMinSz[i], slotCamSz[i]);
                    int envMaxZ = Math.max(slotMaxSz[i], slotCamSz[i]);
                    if ((long) sx >= (long) envMinX - 1L && (long) sx <= (long) envMaxX + 1L
                        && (long) sy >= (long) envMinY - 1L && (long) sy <= (long) envMaxY + 1L
                        && (long) sz >= (long) envMinZ - 1L && (long) sz <= (long) envMaxZ + 1L) {
                        invalidateSlotLocked(i);
                    }
                }
            }
        }

        /**
         * Immediately invalidates cached entries in {@code dim} whose camera-to-entity XZ chunk
         * envelope (expanded by 1 chunk) covers {@code (cx, cz)}.
         */
        public void onChunkUnload(int dim, int cx, int cz) {
            ChunkOpacityLookup lookup = this.opacityLookup;
            if (lookup instanceof ChunkIngestOpacityLookup) {
                ((ChunkIngestOpacityLookup) lookup).unloadColumn(dim, cx, cz);
            }
            synchronized (tableWriteLock) {
                dirtySeq.incrementAndGet();
                if (activeCount == 0) {
                    return;
                }
                for (int i = 0; i < capacity; i++) {
                    if (slotOccupied[i] == 0 || slotDims[i] != dim) {
                        continue;
                    }
                    int envMinX = Math.min(slotMinSx[i], slotCamSx[i]);
                    int envMaxX = Math.max(slotMaxSx[i], slotCamSx[i]);
                    int envMinZ = Math.min(slotMinSz[i], slotCamSz[i]);
                    int envMaxZ = Math.max(slotMaxSz[i], slotCamSz[i]);
                    if ((long) cx >= (long) envMinX - 1L && (long) cx <= (long) envMaxX + 1L
                        && (long) cz >= (long) envMinZ - 1L && (long) cz <= (long) envMaxZ + 1L) {
                        invalidateSlotLocked(i);
                    }
                }
            }
        }

        /**
         * Unloads all sections for {@code dim} from any installed {@link ChunkIngestOpacityLookup},
         * invalidates camera state if it targeted {@code dim}, and clears cached entries in {@code dim}.
         */
        public void onWorldUnload(int dim) {
            ChunkOpacityLookup lookup = this.opacityLookup;
            if (lookup instanceof ChunkIngestOpacityLookup) {
                ((ChunkIngestOpacityLookup) lookup).unloadWorld(dim);
            }
            synchronized (cameraLock) {
                if (camera.valid && camera.dim == dim) {
                    int nextGen = nextCameraGen();
                    camera = new CameraState(
                        0, 0.0d, 0.0d, 0.0d, 0.0d, 0.0d, 0.0d, 0, 0, 0, nextGen, false
                    );
                }
            }
            synchronized (tableWriteLock) {
                dirtySeq.incrementAndGet();
                if (activeCount == 0) {
                    return;
                }
                for (int i = 0; i < capacity; i++) {
                    if (slotOccupied[i] != 0 && slotDims[i] == dim) {
                        invalidateSlotLocked(i);
                    }
                }
            }
        }

        /** Clears every entry in the cache and discards in-flight jobs. */
        public void clear() {
            synchronized (tableWriteLock) {
                dirtySeq.incrementAndGet();
                if (activeCount == 0) {
                    return;
                }
                for (int i = 0; i < capacity; i++) {
                    if (slotOccupied[i] != 0) {
                        invalidateSlotLocked(i);
                    }
                }
            }
        }

        /**
         * Waits up to {@code timeoutMs} milliseconds until every job enqueued prior to this call
         * has completed (or until shutdown).
         */
        public boolean awaitDrain(long timeoutMs) throws InterruptedException {
            if (timeoutMs < 0L) {
                throw new IllegalArgumentException("timeoutMs must be >= 0: " + timeoutMs);
            }
            long target = qTail.get();
            Runnable afterTarget = this.afterDrainTargetReadForTest;
            if (afterTarget != null) {
                afterTarget.run();
            }
            if (completedSeq.get() - target >= 0L) {
                return true;
            }
            long deadlineNs = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(timeoutMs);
            drainWaiters.incrementAndGet();
            try {
                synchronized (drainLock) {
                    while (completedSeq.get() - target < 0L) {
                        if ((shutdownRequested.get() && !isWorkerAlive())
                            || (workerStarted.get() && workerThread == null)) {
                            return false;
                        }
                        long remNs = deadlineNs - System.nanoTime();
                        if (remNs <= 0L) {
                            return false;
                        }
                        long remMs = remNs / 1_000_000L;
                        int remExtraNs = (int) (remNs - remMs * 1_000_000L);
                        drainLock.wait(remMs, remExtraNs);
                    }
                    return true;
                }
            } finally {
                drainWaiters.decrementAndGet();
            }
        }

        /** Returns {@code true} if the background daemon worker thread is alive. */
        public boolean isWorkerAlive() {
            Thread t = workerThread;
            return t != null && t.isAlive();
        }

        /** Returns {@code true} if shutdown has been requested. */
        public boolean isShutdown() {
            return shutdownRequested.get();
        }

        /** Returns total jobs classified as occluded by the async DDA worker. */
        public long ddaCulled() {
            return ddaCulled.sum();
        }

        /** Returns total jobs classified as visible by the async DDA worker. */
        public long ddaVisible() {
            return ddaVisible.sum();
        }

        /** Returns total jobs actually raycast by the async DDA worker. */
        public long asyncJobsRun() {
            return asyncJobsRun.sum();
        }

        /** Returns total individual DDA rays cast by the async DDA worker. */
        public long raysCast() {
            return raysCast.sum();
        }

        /** Returns total jobs dropped because the bounded job ring was full. */
        public long queueDrops() {
            return queueDrops.sum();
        }

        /** Returns total runtime exceptions caught from {@link ChunkOpacityLookup}. */
        public long errorCount() {
            return errorCount.get();
        }

        /** Returns the most recent runtime exception caught from {@link ChunkOpacityLookup}, or null. */
        public Throwable lastError() {
            return lastError;
        }

        /** Resets worker telemetry counters and error tracking without clearing cached entries. */
        public void resetStats() {
            ddaCulled.reset();
            ddaVisible.reset();
            asyncJobsRun.reset();
            raysCast.reset();
            queueDrops.reset();
            errorCount.set(0L);
            lastError = null;
        }

        /** Stops and joins the background daemon worker thread. Idempotent. */
        public boolean shutdown(long timeoutMs) {
            if (timeoutMs < 0L) {
                throw new IllegalArgumentException("timeoutMs must be >= 0: " + timeoutMs);
            }
            Thread t;
            synchronized (workerLifecycleLock) {
                shutdownRequested.set(true);
                t = workerThread;
            }
            if (t == null) {
                clear();
                notifyDrainWaiters();
                return true;
            }
            LockSupport.unpark(t);
            boolean terminated = false;
            boolean interrupted = false;
            try {
                if (timeoutMs > 0L) {
                    t.join(timeoutMs);
                } else {
                    t.join(1L);
                }
                if (t.isAlive()) {
                    t.interrupt();
                    LockSupport.unpark(t);
                    t.join(Math.max(1L, Math.min(timeoutMs, 1_000L)));
                }
                terminated = !t.isAlive();
            } catch (InterruptedException e) {
                interrupted = true;
                t.interrupt();
                LockSupport.unpark(t);
            } finally {
                if (!t.isAlive()) {
                    synchronized (workerLifecycleLock) {
                        if (workerThread == t) {
                            workerThread = null;
                        }
                    }
                }
                clear();
                notifyDrainWaiters();
                if (interrupted) {
                    Thread.currentThread().interrupt();
                }
            }
            return terminated;
        }

        @Override
        public void close() {
            shutdown(DEFAULT_SHUTDOWN_TIMEOUT_MS);
        }

        private int nextCameraGen() {
            int g = cameraGeneration.incrementAndGet();
            if (g == 0) {
                g = cameraGeneration.incrementAndGet();
            }
            return g;
        }

        private void ensureWorkerStarted() {
            synchronized (workerLifecycleLock) {
                if (workerStarted.get() || shutdownRequested.get()) {
                    return;
                }
                Thread t = new Thread(new Runnable() {
                    @Override
                    public void run() {
                        workerLoop();
                    }
                }, WORKER_THREAD_PREFIX + WORKER_SEQ.incrementAndGet());
                t.setDaemon(true);
                t.setPriority(Math.max(Thread.MIN_PRIORITY, Thread.NORM_PRIORITY - 2));
                workerThread = t;
                try {
                    t.start();
                } catch (Throwable ex) {
                    workerThread = null;
                    throw ex;
                }
                workerStarted.set(true);
            }
        }

        private void workerLoop() {
            try {
                while (!shutdownRequested.get()) {
                    if (pollAndRunOne()) {
                        continue;
                    }
                    workerParked.set(true);
                    if (shutdownRequested.get() || hasPendingJob()) {
                        workerParked.set(false);
                        continue;
                    }
                    LockSupport.park();
                    workerParked.set(false);
                }
            } finally {
                synchronized (workerLifecycleLock) {
                    if (workerThread == Thread.currentThread()) {
                        workerThread = null;
                    }
                }
                notifyDrainWaiters();
            }
        }

        private boolean hasPendingJob() {
            long pos = qHead;
            int idx = (int) (pos & queueMask);
            return qSeq.get(idx) == pos + 1L;
        }

        private boolean pollAndRunOne() {
            long pos = qHead;
            int idx = (int) (pos & queueMask);
            long seq = qSeq.get(idx);
            if (seq - (pos + 1L) < 0L) {
                return false;
            }
            long id = jId[idx];
            int dim = jDim[idx];
            int flags = jFlags[idx];
            long tick = jTick[idx];
            int camGen = jCamGen[idx];
            long dSeq = jDirtySeq[idx];
            int bucket = jInFlightBucket[idx];
            long stamp = jInFlightStamp[idx];
            double camX = jCamX[idx];
            double camY = jCamY[idx];
            double camZ = jCamZ[idx];
            double minX = jMinX[idx];
            double minY = jMinY[idx];
            double minZ = jMinZ[idx];
            double maxX = jMaxX[idx];
            double maxY = jMaxY[idx];
            double maxZ = jMaxZ[idx];
            qSeq.set(idx, pos + queueCapacity);
            qHead = pos + 1L;

            try {
                if (shutdownRequested.get()) {
                    return true;
                }
                CameraState curCam = camera;
                if (!curCam.valid || curCam.dim != dim || curCam.generation != camGen) {
                    return true;
                }
                if (dirtySeq.get() != dSeq) {
                    return true;
                }
                ChunkOpacityLookup lookup = opacityLookup;
                if (lookup == null) {
                    return true;
                }
                ChunkOpacityLookup traceLookup = lookup;
                boolean boundDim = false;
                if (lookup instanceof ChunkIngestOpacityLookup) {
                    workerDimLookup.target = (ChunkIngestOpacityLookup) lookup;
                    workerDimLookup.dim = dim;
                    traceLookup = workerDimLookup;
                    boundDim = true;
                }
                int packed;
                try {
                    packed = DdaRaycaster.traceAabbPacked(
                        traceLookup, camX, camY, camZ, minX, minY, minZ, maxX, maxY, maxZ,
                        aabbPad, maxSteps
                    );
                } catch (RuntimeException e) {
                    recordError(e);
                    packed = 0;
                } finally {
                    if (boundDim) {
                        workerDimLookup.target = null;
                    }
                }
                int rays = DdaRaycaster.raysCastFromResult(packed);
                asyncJobsRun.increment();
                if (rays > 0) {
                    raysCast.add(rays);
                }
                boolean visible = packed >= 0;
                if (visible) {
                    ddaVisible.increment();
                } else {
                    ddaCulled.increment();
                }
                byte state = visible ? STATE_VISIBLE : STATE_CULLED;
                double centerX = minX + (maxX - minX) * 0.5d;
                double centerY = minY + (maxY - minY) * 0.5d;
                double centerZ = minZ + (maxZ - minZ) * 0.5d;
                int minSx = (int) Math.floor(minX * INV_SECTION_EXTENT);
                int minSy = (int) Math.floor(minY * INV_SECTION_EXTENT);
                int minSz = (int) Math.floor(minZ * INV_SECTION_EXTENT);
                int maxSx = (int) Math.floor(maxX * INV_SECTION_EXTENT);
                int maxSy = (int) Math.floor(maxY * INV_SECTION_EXTENT);
                int maxSz = (int) Math.floor(maxZ * INV_SECTION_EXTENT);
                int camSx = (int) Math.floor(camX * INV_SECTION_EXTENT);
                int camSy = (int) Math.floor(camY * INV_SECTION_EXTENT);
                int camSz = (int) Math.floor(camZ * INV_SECTION_EXTENT);
                synchronized (tableWriteLock) {
                    if (shutdownRequested.get() || dirtySeq.get() != dSeq) {
                        return true;
                    }
                    CameraState postCam = camera;
                    if (!postCam.valid || postCam.dim != dim || postCam.generation != camGen) {
                        return true;
                    }
                    storeLocked(
                        id, dim, camGen, flags, tick, state,
                        centerX, centerY, centerZ,
                        minSx, minSy, minSz, maxSx, maxSy, maxSz,
                        camSx, camSy, camSz
                    );
                }
            } finally {
                inFlightStamps.compareAndSet(bucket, stamp, 0L);
                completedSeq.set(pos + 1L);
                if (drainWaiters.get() > 0) {
                    notifyDrainWaiters();
                }
            }
            return true;
        }

        private void storeLocked(
            long id,
            int dim,
            int camGen,
            int flags,
            long tick,
            byte state,
            double centerX,
            double centerY,
            double centerZ,
            int minSx,
            int minSy,
            int minSz,
            int maxSx,
            int maxSy,
            int maxSz,
            int camSx,
            int camSy,
            int camSz
        ) {
            int base = (int) (mixKey(id, dim) & mask);
            int target = -1;
            int emptyIdx = -1;
            int oldestIdx = -1;
            long oldestTick = 0L;
            for (int p = 0; p < CACHE_PROBE_WINDOW; p++) {
                int idx = (base + p) & mask;
                if (slotOccupied[idx] != 0) {
                    if (slotKeys[idx] == id && slotDims[idx] == dim) {
                        target = idx;
                        break;
                    }
                    if (oldestIdx < 0 || slotTicks[idx] < oldestTick) {
                        oldestIdx = idx;
                        oldestTick = slotTicks[idx];
                    }
                } else if (emptyIdx < 0) {
                    emptyIdx = idx;
                }
            }
            if (target < 0) {
                target = emptyIdx >= 0 ? emptyIdx : oldestIdx;
            }
            int s = seqs.get(target);
            int writing = s + 1;
            int nextEven = (s + 2) & 0x7FFF_FFFE;
            if (nextEven == 0) {
                nextEven = 2;
            }
            seqs.set(target, writing);
            keys.set(target, id);
            dimAndGen.set(target, (((long) dim) << 32) | (camGen & 0xFFFF_FFFFL));
            ticks.set(target, tick);
            stateAndFlags.set(target, (((long) flags) << 2) | (state & 0x3L));
            centerXBits.set(target, Double.doubleToRawLongBits(centerX));
            centerYBits.set(target, Double.doubleToRawLongBits(centerY));
            centerZBits.set(target, Double.doubleToRawLongBits(centerZ));
            seqs.set(target, nextEven);

            if (slotOccupied[target] == 0) {
                slotOccupied[target] = 1;
                activeCount++;
            }
            slotKeys[target] = id;
            slotDims[target] = dim;
            slotTicks[target] = tick;
            slotMinSx[target] = minSx;
            slotMinSy[target] = minSy;
            slotMinSz[target] = minSz;
            slotMaxSx[target] = maxSx;
            slotMaxSy[target] = maxSy;
            slotMaxSz[target] = maxSz;
            slotCamSx[target] = camSx;
            slotCamSy[target] = camSy;
            slotCamSz[target] = camSz;
        }

        private void invalidateSlotLocked(int idx) {
            int s = seqs.get(idx);
            int writing = s + 1;
            int nextEven = (s + 2) & 0x7FFF_FFFE;
            if (nextEven == 0) {
                nextEven = 2;
            }
            seqs.set(idx, writing);
            stateAndFlags.set(idx, STATE_EMPTY);
            seqs.set(idx, nextEven);
            slotOccupied[idx] = 0;
            activeCount--;
        }

        private void notifyDrainWaiters() {
            synchronized (drainLock) {
                drainLock.notifyAll();
            }
        }

        private void recordError(RuntimeException e) {
            lastError = e;
            long count = errorCount.incrementAndGet();
            if (count <= MAX_LOGGED_ERRORS) {
                System.err.println(
                    "[VesselCullBridge] ChunkOpacityLookup threw (fail-open): " + e
                );
            }
        }
    }

    // -------------------------------------------------------------------------
    // Internal helpers
    // -------------------------------------------------------------------------

    private static final class WorkerDimLookup implements ChunkOpacityLookup {
        ChunkIngestOpacityLookup target;
        int dim;

        @Override
        public int isOpaque(int bx, int by, int bz) {
            return target.isOpaque(dim, bx, by, bz);
        }
    }

    private static final class CameraState {
        static final CameraState INVALID = new CameraState(
            0, 0.0d, 0.0d, 0.0d, 0.0d, 0.0d, 0.0d, 0, 0, 0, 0, false
        );

        final int dim;
        final double x;
        final double y;
        final double z;
        final double anchorX;
        final double anchorY;
        final double anchorZ;
        final int sx;
        final int sy;
        final int sz;
        final int generation;
        final boolean valid;

        CameraState(
            int dim,
            double x,
            double y,
            double z,
            double anchorX,
            double anchorY,
            double anchorZ,
            int sx,
            int sy,
            int sz,
            int generation,
            boolean valid
        ) {
            this.dim = dim;
            this.x = x;
            this.y = y;
            this.z = z;
            this.anchorX = anchorX;
            this.anchorY = anchorY;
            this.anchorZ = anchorZ;
            this.sx = sx;
            this.sy = sy;
            this.sz = sz;
            this.generation = generation;
            this.valid = valid;
        }
    }

    private static boolean isCoordInRange(double v) {
        return Double.isFinite(v) && v >= MIN_WORLD_COORD && v <= MAX_WORLD_COORD;
    }

    private static double clamp(double v, double lo, double hi) {
        if (v < lo) {
            return lo;
        }
        if (v > hi) {
            return hi;
        }
        return v;
    }

    private static long mixKey(long id, int dim) {
        return mix64(id ^ (((long) dim) * 0x9E37_79B9_7F4A_7C15L));
    }

    private static long mix64(long z) {
        z = (z ^ (z >>> 30)) * 0xBF58_476D_1CE4_E5B9L;
        z = (z ^ (z >>> 27)) * 0x94D0_49BB_1331_11EBL;
        return z ^ (z >>> 31);
    }
}