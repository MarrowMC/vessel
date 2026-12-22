package com.marrow.hostcore;

import com.marrow.bridge.MarrowBridge;
import com.marrow.bridge.VesselRuntime;
import com.marrow.hostcore.VesselChunkIoPool.IoStats;
import com.marrow.hostcore.VesselChunkRenderDriver.RenderStats;
import com.marrow.hostcore.VesselChunkRenderDriver.TerrainGl;
import com.marrow.hostcore.VesselCullBridge.AsyncOcclusionCache;
import com.marrow.hostcore.VesselCullBridge.CullBridgeStats;
import com.marrow.hostcore.VesselCullBridge.SectionVisBitset;
import com.marrow.hostcore.VesselDynamicFramePacer.PacerStats;
import com.marrow.hostcore.VesselHudCacheBridge.HudCacheStats;
import com.marrow.hostcore.VesselHudCacheBridge.HudGl;
import com.marrow.hostcore.VesselHudCacheBridge.HudTarget;
import com.marrow.hostcore.VesselImmediateBatcher.BatchFlushSink;
import com.marrow.hostcore.VesselImmediateBatcher.BatchStats;
import com.marrow.hostcore.VesselMmdl2Exporter.ExportResult;
import com.marrow.hostcore.VesselMmdl2Exporter.ExportStats;
import com.marrow.hostcore.VesselMmdl2Exporter.ModelExportSource;
import com.marrow.hostcore.VesselSimIoBridge.ChunkTickSkipper;
import com.marrow.hostcore.VesselSimIoBridge.PoiLookupAdapter;
import com.marrow.hostcore.VesselSimIoBridge.SimIoStats;
import com.marrow.hostcore.VesselStartupAccel.StartupPhaseTimer;
import java.nio.ByteBuffer;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.LongSupplier;

/**
 * Unified lifecycle facade connecting Vessel's JVM-side optimization engines.
 *
 * <p>Gives {@code HostCoreAgent}, {@code HostCoreRuntime}, and the per-version Minecraft adapters
 * a single entry point to initialize, configure, broadcast lifecycle events to, inspect via RFC
 * 8259 JSON, and shut down:
 * <ul>
 *   <li>{@link VesselDynamicFramePacer} and its {@link VesselDynamicFramePacer.RenderFactorCache},
 *       bound into {@link VesselPatchHooks}.</li>
 *   <li>{@link VesselStartupAccel.StartupPhaseTimer}, recording the {@value #PHASE_VESSEL_INIT}
 *       phase across initialization.</li>
 *   <li>{@link VesselChunkIoPool}, started eagerly when requested or lazily via
 *       {@link #ensureChunkIoPool()}.</li>
 *   <li>{@link VesselCullBridge}, created on {@link #initialize(int, boolean)} with a lazily
 *       started async DDA worker, exposed via {@link #cullBridge()}, and synced into
 *       {@link VesselPatchHooks} when a frame publishes a visibility bitset.</li>
 *   <li>{@link VesselHudCacheBridge}, created on {@link #initialize(int, boolean)}, exposed via
 *       {@link #hudCacheBridge()}, invalidated on world unload and resource reload, and destroyed
 *       on shutdown (using any {@link VesselHudCacheBridge.HudGl} attached via
 *       {@link #setHudGl(VesselHudCacheBridge.HudGl)} so zero GL handles leak).</li>
 *   <li>{@link VesselSimIoBridge}, receiving section-dirty, chunk-unload, world-unload, and
 *       shutdown lifecycle notifications and exposed via {@link #chunkTickSkipper()} and
 *       {@link #poiAdapter()}.</li>
 *   <li>{@link VesselConfigBridge}, loading {@code -Dvessel.*} system properties and
 *       {@code MARROW_BENCH_AB} on startup and propagating live updates.</li>
 *   <li>{@link VesselChunkRenderDriver}, lazily created on first {@link #chunkRenderDriver()} call
 *       while initialized (never touching OpenGL during {@link #initialize(int, boolean)}), bound
 *       to any {@link TerrainGl} attached via {@link #setTerrainGl(TerrainGl)}, notified on chunk
 *       unload, world unload, and resource reload ({@link VesselChunkRenderDriver#invalidateProgramCache()}),
 *       and destroyed on shutdown so zero GL handles leak.</li>
 *   <li>{@link VesselMmdl2Exporter}, accessed via {@link #exportMmdl2(ModelExportSource, boolean)}
 *       with cached CRC-32, byte length, and {@link ExportStats} telemetry cleared on resource
 *       reload and shutdown.</li>
 *   <li>{@link VesselMemoryInterner}, created on {@link #initialize(int, boolean)}, exposed via
 *       {@link #memoryInterner()}, wired as the default {@link VesselPatchHooks.QuadInterner} when
 *       no explicit override was set via {@link #setQuadInterner(VesselPatchHooks.QuadInterner)},
 *       and purged on world unload, resource reload, and shutdown.</li>
 *   <li>{@link VesselImmediateBatcher}, lazily created on first {@link #immediateBatcher()} call
 *       while initialized, forwarding flushes to any {@link BatchFlushSink} attached via
 *       {@link #setImmediateBatchSink(BatchFlushSink)}, and destroyed on shutdown.</li>
 *   <li>{@link VesselPatchHooks}, {@link VesselAotRuntime}, and {@link VesselRuntime} lifecycle
 *       hooks, including a fault-isolated {@link VesselRuntime.RenderGateAdapter} registered during
 *       initialization and cleared during {@code STATE_CLOSING} shutdown and {@link #resetForTest()}.</li>
 *   <li>Optional pluggable subsystems registered via {@link #registerSubsystem(String, LifecycleListener)}
 *       and {@link #setQuadInterner(VesselPatchHooks.QuadInterner)}.</li>
 * </ul>
 *
 * <p>Use {@link #getInstance()} for the shared JVM-wide suite, or construct an isolated instance
 * via {@link #VesselSuite()} or {@link #VesselSuite(int, String)}.
 *
 * <p>Lock hierarchy (strictly acyclic):
 * {@code this.terrainDriverLock -> this.lock -> VesselConfigBridge.LOCK -> VesselPatchHooks.CONFIG_LOCK -> RenderFactorCache}.
 * {@code this.cullSyncLock} and {@code this.batcherFlushLock} are strictly disjoint from
 * {@code this.lock} and {@code this.terrainDriverLock}. {@code this.terrainDriverLock} serializes
 * suite-mediated {@link VesselChunkRenderDriver} mutations, backend replacement, shutdown, and
 * {@link #formatStatusJson()} snapshots. {@code this.cullSyncLock} is only acquired off the
 * steady-state fast path to serialize {@link VesselCullBridge#syncToPatchHooks()} and dimension
 * transitions against lifecycle invalidation and shutdown. {@code this.batcherFlushLock} tracks
 * active {@link BatchFlushSink} invocations and deferred {@link VesselImmediateBatcher} destroys
 * and is never held while invoking a sink callback. Registered {@link LifecycleListener}
 * callbacks, {@link VesselCullBridge#shutdown(long)}, and {@link VesselChunkIoPool#shutdown(long)}
 * are always invoked outside {@code this.lock}. Per-frame listener fan-out reads a copy-on-write
 * array snapshot with zero locking and zero allocations.
 */
public final class VesselSuite implements AutoCloseable {
    /** Startup timer phase recorded during {@link #initialize(int, boolean)}. */
    public static final String PHASE_VESSEL_INIT = "vessel_init";

    /** Default timeout (milliseconds) when waiting for {@link VesselChunkIoPool} workers on shutdown. */
    public static final long DEFAULT_SHUTDOWN_TIMEOUT_MS = VesselChunkIoPool.DEFAULT_SHUTDOWN_TIMEOUT_MS;

    private static final double INV_CHUNK_EXTENT = 1.0d / 16.0d;
    private static final long MAX_LOGGED_ERRORS = 16L;
    private static final RegisteredSubsystem[] EMPTY_SUBSYSTEMS = new RegisteredSubsystem[0];
    private static final Lease NEWLY_INITIALIZED_SENTINEL = new Lease(null, -1L, true);
    private static final Lease ALREADY_INITIALIZED_SENTINEL = new Lease(null, -1L, false);
    private static final LongSupplier SYSTEM_NANO_CLOCK = new LongSupplier() {
        @Override
        public long getAsLong() {
            return System.nanoTime();
        }
    };

    private static final ThreadLocal<GateScratch> GATE_SCRATCH = new ThreadLocal<GateScratch>() {
        @Override
        protected GateScratch initialValue() {
            return new GateScratch();
        }
    };

    private static final VesselSuite INSTANCE = new VesselSuite();

    private static final class GateScratch {
        final double[] aabb6 = new double[6];
        final int[] pos3 = new int[3];
        final long[] key1 = new long[1];
    }

    /**
     * Optional zero-allocation reader extracting an entity's world-space axis-aligned bounding box
     * and cull flags for {@link VesselRuntime.RenderGateAdapter#shouldSkipEntityRender}.
     */
    @FunctionalInterface
    public interface EntityAabbReader {
        /**
         * Writes {@code [minX, minY, minZ, maxX, maxY, maxZ]} into {@code outMinMax6[0..5]} for
         * {@code entity} and returns {@code true}, or returns {@code false} to fail open and let
         * vanilla render the entity.
         */
        boolean readEntityAabb(Object entity, double[] outMinMax6);

        /**
         * Returns {@link VesselPatchHooks} cull flags (such as {@link VesselPatchHooks#CULL_FLAG_BOSS}
         * or {@link VesselPatchHooks#CULL_FLAG_GLOWING}) for {@code entity}.
         */
        default int readCullFlags(Object entity) {
            return VesselPatchHooks.CULL_FLAG_NONE;
        }
    }

    /**
     * Optional zero-allocation reader extracting a block entity's integer block coordinates and
     * cull flags for {@link VesselRuntime.RenderGateAdapter#shouldSkipBlockEntityRender}.
     */
    @FunctionalInterface
    public interface BlockEntityPosReader {
        /**
         * Writes {@code [bx, by, bz]} into {@code outXyz3[0..2]} for {@code blockEntity} and
         * returns {@code true}, or returns {@code false} to fail open and let vanilla render the
         * block entity.
         */
        boolean readBlockEntityPos(Object blockEntity, int[] outXyz3);

        /**
         * Returns {@link VesselPatchHooks} cull flags (such as {@link VesselPatchHooks#CULL_FLAG_BEACON}
         * or {@link VesselPatchHooks#CULL_FLAG_END_PORTAL}) for {@code blockEntity}.
         */
        default int readCullFlags(Object blockEntity) {
            return VesselPatchHooks.CULL_FLAG_NONE;
        }
    }

    /**
     * Optional zero-allocation supplier computing the 64-bit lightmap environment key passed to
     * {@link VesselPatchHooks#shouldRecomputeLightmap(long)}.
     *
     * <p>{@code LightTexture.updateLightTexture(float)} only receives {@code partialTick}, which is
     * insufficient on its own to determine whether the lightmap changed; the full key required by
     * {@link VesselDynamicFramePacer.RenderFactorCache#shouldRecomputeLightmap} covers
     * {@code (dimension, worldTime, rainLevel, thunderLevel, gamma, nightVision, darkness, skyFlash)}.
     * When no provider is attached, {@code shouldSkipLightmapUpdate} fails open to {@code false}.
     */
    @FunctionalInterface
    public interface LightmapKeyProvider {
        /**
         * Writes the packed 64-bit lightmap environment key into {@code outEnvKey1[0]} and returns
         * {@code true}, or returns {@code false} when environment state is unavailable (failing open
         * to recompute the lightmap).
         */
        boolean readLightmapEnvKey(float partialTick, long[] outEnvKey1);
    }

    /**
     * Optional lifecycle callback interface for pluggable JVM-side Vessel subsystems (such as
     * memory interners, immediate batchers, light engines, simulation accelerators, server
     * accelerators, chunk render drivers, cull bridges, and mesh exporters).
     *
     * <p>Every method has an empty default implementation so modules override only the events they
     * require. Non-VM failures thrown by a listener are caught, recorded, and reported without
     * blocking sibling listeners or shutdown cleanup.
     */
    public interface LifecycleListener {
        /** Called at the start of each rendered frame. */
        default void onFrameBegin(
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
        }

        /** Called when a 16x16x16 chunk section is marked dirty. */
        default void onSectionDirty(int dim, int sx, int sy, int sz) {
        }

        /** Called when a chunk column {@code (dim, cx, cz)} is unloaded. */
        default void onChunkUnload(int dim, int cx, int cz) {
        }

        /** Called when dimension {@code dim} is unloaded. */
        default void onWorldUnload(int dim) {
        }

        /** Called when client resources or shader packs reload. */
        default void onResourceReload() {
        }

        /**
         * Called after a valid {@code vessel.*} configuration update is applied, or once right after
         * {@link VesselSuite#initialize(int, boolean)} when a listener was registered before init.
         *
         * @param key configuration key that changed, or {@code null} for the post-init sync
         * @param value raw configuration value that changed, or {@code null} for the post-init sync
         * @param benchmarkMode current {@link VesselConfigBridge#isBenchmarkMode()} state
         * @param mdiTerrain current {@link VesselConfigBridge#isMdiTerrainEnabled()} state
         * @param serverAccel current {@link VesselConfigBridge#isServerAccelEnabled()} state
         */
        default void onConfigChanged(
            String key,
            String value,
            boolean benchmarkMode,
            boolean mdiTerrain,
            boolean serverAccel
        ) {
        }

        /** Called during {@link VesselSuite#shutdown(long)} in reverse registration order. */
        default void onShutdown() {
        }
    }

    /**
     * Idempotent reference-counted lifecycle lease returned by {@link #acquire(int, boolean)}.
     *
     * <p>Multiple callers (for example sibling {@code HostCoreRuntime} instances sharing
     * {@link #getInstance()}) may each hold a {@code Lease}. Calling {@link #release(long)} or
     * {@link #close()} is idempotent per lease instance; the underlying {@link VesselSuite} shuts
     * down only when the final active lease for its current lifecycle is released. A stale lease
     * from a lifecycle already ended by {@link #shutdown(long)} or {@link #resetForTest()} never
     * affects a subsequent lifecycle.
     */
    public static final class Lease implements AutoCloseable {
        private final VesselSuite suite;
        private final long generation;
        private final boolean initialized;
        private final AtomicBoolean released = new AtomicBoolean(false);

        Lease(VesselSuite suite, long generation, boolean initialized) {
            this.suite = suite;
            this.generation = generation;
            this.initialized = initialized;
        }

        /**
         * Returns {@code true} if the {@link VesselSuite#acquire(int, boolean)} call that created
         * this lease transitioned the suite from stopped to running, or {@code false} if it
         * attached to an already-running suite.
         */
        public boolean didInitialize() {
            return initialized;
        }

        /** Returns {@code true} if this lease has already been released. */
        public boolean isReleased() {
            return released.get();
        }

        /**
         * Releases this lease using {@link #DEFAULT_SHUTDOWN_TIMEOUT_MS}.
         *
         * @return {@code true} if already released, other leases remain, or shutdown completed
         *     cleanly
         */
        public boolean release() {
            return release(DEFAULT_SHUTDOWN_TIMEOUT_MS);
        }

        /**
         * Releases this lease at most once, shutting down the owning {@link VesselSuite} if and
         * only if this was the last active lease for its lifecycle.
         *
         * @param timeoutMs maximum time in milliseconds to wait for shutdown if this release
         *     triggers or joins teardown ({@code >= 0})
         * @return {@code true} if already released, other leases remain, or shutdown completed
         *     cleanly
         * @throws IllegalArgumentException if {@code timeoutMs < 0}
         */
        public boolean release(long timeoutMs) {
            if (timeoutMs < 0L) {
                throw new IllegalArgumentException("timeoutMs must be >= 0, got " + timeoutMs);
            }
            if (!released.compareAndSet(false, true)) {
                return true;
            }
            return suite.releaseLease(generation, timeoutMs);
        }

        /** Calls {@link #release(long)} with {@link #DEFAULT_SHUTDOWN_TIMEOUT_MS}. */
        @Override
        public void close() {
            release(DEFAULT_SHUTDOWN_TIMEOUT_MS);
        }
    }

    private static final class RegisteredSubsystem {
        final String name;
        final LifecycleListener listener;

        RegisteredSubsystem(String name, LifecycleListener listener) {
            this.name = name;
            this.listener = listener;
        }
    }

    private static final class FramePacerAdapter implements VesselPatchHooks.FramePacer {
        private final VesselDynamicFramePacer delegate;

        FramePacerAdapter(VesselDynamicFramePacer delegate) {
            this.delegate = delegate;
        }

        @Override
        public synchronized long computeFrameSleepNs(
            boolean focused,
            boolean minimized,
            boolean hovered,
            boolean worldLoading,
            boolean benchmarkMode,
            double secondsSinceInput
        ) {
            // Apply minimized/worldLoading/hovered/focused before secondsSinceInput so a focus
            // transition does not overwrite an explicit idle duration, and so unfocused transitions
            // after restoring from minimized clear wakePending properly.
            delegate.setMinimized(minimized);
            delegate.setWorldLoading(worldLoading);
            delegate.setHovered(hovered);
            delegate.setFocused(focused);
            delegate.setSecondsSinceInput(secondsSinceInput);
            if (benchmarkMode) {
                return 0L;
            }
            // Do not overwrite delegate.isBenchmarkMode() with the per-call false argument; when
            // benchmark mode was enabled via config, delegate.computeTargetSleepNs returns 0L.
            return delegate.computeTargetSleepNs(0L);
        }
    }

    private static final class RenderFactorCacheAdapter implements VesselPatchHooks.RenderFactorCache {
        private final VesselDynamicFramePacer.RenderFactorCache delegate;
        private volatile int currentDim;
        private volatile boolean hasDim;

        RenderFactorCacheAdapter(VesselDynamicFramePacer.RenderFactorCache delegate) {
            this.delegate = delegate;
        }

        void setDimension(int dim) {
            if (!hasDim) {
                currentDim = dim;
                hasDim = true;
                return;
            }
            if (currentDim != dim) {
                currentDim = dim;
                delegate.onDimensionChange(dim);
            }
        }

        @Override
        public boolean shouldRecomputeLightmap(long envKey) {
            return delegate.shouldRecomputeLightmap(
                currentDim, envKey, 0.0f, 0.0f, 0.0f, 0.0f, 0.0f, 0
            );
        }

        @Override
        public boolean shouldRecomputeFog(long envKey) {
            return delegate.shouldRecomputeFogColor(
                currentDim, envKey, 0.0f, 0.0f, 0.0f, 0.0f, 0, 0, 0, 0, 0L, 0.0d
            );
        }

        @Override
        public boolean shouldRecomputeSky(long envKey) {
            return delegate.shouldRecomputeSkyColor(
                currentDim, envKey, 0.0f, 0.0f, 0, 0, 0, 0, 0L, 0.0d
            );
        }

        @Override
        public void invalidateAll() {
            delegate.invalidateAll();
        }
    }

    private final Object lock = new Object();
    private final Object cullSyncLock = new Object();
    private final Object terrainDriverLock = new Object();
    private final Object batcherFlushLock = new Object();
    private final ArrayList<Thread> activeBatcherFlushThreads = new ArrayList<Thread>();
    private final ArrayList<VesselImmediateBatcher> deferredBatchers =
        new ArrayList<VesselImmediateBatcher>();
    private volatile boolean hasDeferredBatchers;
    private final int chunkIoWorkerCount;
    private final String chunkIoThreadPrefix;
    private final LongSupplier nanoClock;
    private final LinkedHashMap<String, LifecycleListener> subsystems =
        new LinkedHashMap<String, LifecycleListener>();

    private static final int STATE_STOPPED = 0;
    private static final int STATE_RUNNING = 1;
    private static final int STATE_CLOSING = 2;

    private volatile RegisteredSubsystem[] subsystemSnapshot = EMPTY_SUBSYSTEMS;
    private volatile int state = STATE_STOPPED;
    private int refCount = 0;
    private Thread closingThread;
    private long shutdownGeneration;
    private boolean lastShutdownResult = true;
    private volatile int mcVersion;
    private volatile int lastAppliedSystemProperties;
    private volatile VesselDynamicFramePacer framePacer;
    private volatile VesselDynamicFramePacer.RenderFactorCache renderFactorCache;
    private volatile FramePacerAdapter framePacerAdapter;
    private volatile RenderFactorCacheAdapter renderFactorCacheAdapter;
    private volatile VesselChunkIoPool chunkIoPool;
    private volatile VesselCullBridge cullBridge;
    private final class SuiteRenderGateAdapter implements VesselRuntime.RenderGateAdapter {
        @Override
        public boolean shouldSkipLightmapUpdate(float partialTick) {
            // VesselPatchHooks.shouldRecomputeLightmap(long) requires a precomputed 64-bit key
            // covering VesselDynamicFramePacer.RenderFactorCache's 8-tuple:
            // (dimension, worldTime, rainLevel, thunderLevel, gamma, nightVision, darkness, skyFlash).
            // Because no single-float partialTick query exists, fail open unless a provider is bound.
            if (state != STATE_RUNNING || !VesselPatchHooks.ENABLED || !Float.isFinite(partialTick)) {
                return false;
            }
            LightmapKeyProvider provider = lightmapKeyProvider;
            if (provider == null) {
                return false;
            }
            long[] keyOut = GATE_SCRATCH.get().key1;
            try {
                if (!provider.readLightmapEnvKey(partialTick, keyOut)) {
                    return false;
                }
                return !VesselPatchHooks.shouldRecomputeLightmap(keyOut[0]);
            } catch (Throwable t) {
                recordFailure("shouldSkipLightmapUpdate", "RenderGateAdapter", t);
                return false;
            }
        }

        @Override
        public boolean shouldSkipEntityRender(Object entity, double camX, double camY, double camZ) {
            if (state != STATE_RUNNING
                || entity == null
                || !VesselPatchHooks.ENABLED
                || (VesselPatchHooks.featureMask & VesselPatchHooks.MASK_ENTITY_CULL) == 0
                || !Double.isFinite(camX)
                || !Double.isFinite(camY)
                || !Double.isFinite(camZ)) {
                return false;
            }
            EntityAabbReader reader = entityAabbReader;
            if (reader == null) {
                return false;
            }
            double[] aabb = GATE_SCRATCH.get().aabb6;
            try {
                if (!reader.readEntityAabb(entity, aabb)) {
                    return false;
                }
                int flags = reader.readCullFlags(entity);
                return !VesselPatchHooks.shouldRenderEntity(
                    aabb[0], aabb[1], aabb[2], aabb[3], aabb[4], aabb[5], flags
                );
            } catch (Throwable t) {
                recordFailure("shouldSkipEntityRender", "RenderGateAdapter", t);
                return false;
            }
        }

        @Override
        public boolean shouldSkipBlockEntityRender(
            Object blockEntity,
            double camX,
            double camY,
            double camZ
        ) {
            if (state != STATE_RUNNING
                || blockEntity == null
                || !VesselPatchHooks.ENABLED
                || (VesselPatchHooks.featureMask & VesselPatchHooks.MASK_BE_CULL) == 0
                || !Double.isFinite(camX)
                || !Double.isFinite(camY)
                || !Double.isFinite(camZ)) {
                return false;
            }
            BlockEntityPosReader reader = blockEntityPosReader;
            if (reader == null) {
                return false;
            }
            int[] pos = GATE_SCRATCH.get().pos3;
            try {
                if (!reader.readBlockEntityPos(blockEntity, pos)) {
                    return false;
                }
                int flags = reader.readCullFlags(blockEntity);
                return !VesselPatchHooks.shouldRenderBlockEntity(pos[0], pos[1], pos[2], flags);
            } catch (Throwable t) {
                recordFailure("shouldSkipBlockEntityRender", "RenderGateAdapter", t);
                return false;
            }
        }
    }

    private volatile VesselHudCacheBridge hudCacheBridge;
    private volatile HudGl hudGl;
    private volatile VesselChunkRenderDriver chunkRenderDriver;
    private volatile TerrainGl terrainGl;
    private volatile VesselMemoryInterner memoryInterner;
    private volatile VesselImmediateBatcher immediateBatcher;
    private volatile BatchFlushSink immediateBatchSink;
    private volatile SuiteRenderGateAdapter renderGateAdapter;
    private volatile EntityAabbReader entityAabbReader;
    private volatile BlockEntityPosReader blockEntityPosReader;
    private volatile LightmapKeyProvider lightmapKeyProvider;
    private volatile boolean hasMmdl2Export;
    private volatile int lastMmdl2Crc32;
    private volatile int lastMmdl2Bytes;
    private volatile ExportStats lastMmdl2Stats;
    private volatile boolean cullSyncedToHooks;
    private volatile int lastCullFrameEpoch;
    private volatile int lastCullWorldEditGen;
    private volatile boolean hasCullDim;
    private volatile int lastCullDim;
    private volatile StartupPhaseTimer startupTimer;
    private volatile VesselPatchHooks.QuadInterner quadInterner;

    private final AtomicLong errorCount = new AtomicLong();
    private volatile Throwable lastError;
    private volatile String lastErrorSource;

    /** Returns the shared process-wide {@link VesselSuite} singleton. */
    public static VesselSuite getInstance() {
        return INSTANCE;
    }

    /**
     * Creates a new {@link VesselSuite} using {@link VesselChunkIoPool#defaultWorkerCount()} and
     * {@link VesselChunkIoPool#DEFAULT_THREAD_PREFIX}.
     */
    public VesselSuite() {
        this(VesselChunkIoPool.defaultWorkerCount(), VesselChunkIoPool.DEFAULT_THREAD_PREFIX, SYSTEM_NANO_CLOCK);
    }

    /**
     * Creates a new {@link VesselSuite} with explicit chunk I/O pool sizing and thread prefix.
     *
     * @param chunkIoWorkerCount number of daemon workers in
     *     {@code [VesselChunkIoPool.MIN_WORKERS, VesselChunkIoPool.MAX_WORKERS]}
     * @param chunkIoThreadPrefix non-empty prefix for chunk I/O worker thread names
     */
    public VesselSuite(int chunkIoWorkerCount, String chunkIoThreadPrefix) {
        this(chunkIoWorkerCount, chunkIoThreadPrefix, SYSTEM_NANO_CLOCK);
    }

    VesselSuite(int chunkIoWorkerCount, String chunkIoThreadPrefix, LongSupplier nanoClock) {
        if (chunkIoWorkerCount < VesselChunkIoPool.MIN_WORKERS
            || chunkIoWorkerCount > VesselChunkIoPool.MAX_WORKERS) {
            throw new IllegalArgumentException(
                "chunkIoWorkerCount must be in ["
                    + VesselChunkIoPool.MIN_WORKERS
                    + ", "
                    + VesselChunkIoPool.MAX_WORKERS
                    + "], got "
                    + chunkIoWorkerCount
            );
        }
        Objects.requireNonNull(chunkIoThreadPrefix, "chunkIoThreadPrefix");
        if (chunkIoThreadPrefix.isEmpty()) {
            throw new IllegalArgumentException("chunkIoThreadPrefix must not be empty");
        }
        this.chunkIoWorkerCount = chunkIoWorkerCount;
        this.chunkIoThreadPrefix = chunkIoThreadPrefix;
        this.nanoClock = Objects.requireNonNull(nanoClock, "nanoClock");
    }

    /**
     * Initializes the suite if not already initialized (idempotent and thread-safe).
     *
     * <p>Creates and registers a live {@link VesselDynamicFramePacer} and its
     * {@link VesselDynamicFramePacer.RenderFactorCache} into {@link VesselPatchHooks}, records the
     * {@value #PHASE_VESSEL_INIT} startup timer phase, optionally starts {@link VesselChunkIoPool},
     * and applies {@code -Dvessel.*} system properties (plus {@code MARROW_BENCH_AB}) via
     * {@link VesselConfigBridge#applySystemProperties()}.
     *
     * <p>If a failure occurs mid-initialization, all partially created resources and hook
     * registrations are rolled back before the exception propagates.
     *
     * @param mcVersion Minecraft version identifier (for example {@link HostAbi#MC_1_21_1})
     * @param startChunkIoPool {@code true} to start {@link VesselChunkIoPool} immediately;
     *     {@code false} to leave it unstarted until {@link #ensureChunkIoPool()} is called
     * @return {@code true} if this call performed initialization; {@code false} if already initialized
     */
    public boolean initialize(int mcVersion, boolean startChunkIoPool) {
        return initializeInternal(mcVersion, startChunkIoPool, false) == NEWLY_INITIALIZED_SENTINEL;
    }

    /**
     * Acquires a reference-counted lifecycle {@link Lease} on this suite, initializing it if it is
     * currently stopped (thread-safe).
     *
     * <p>If another thread is currently shutting down this suite, this call waits until shutdown
     * finishes before initializing a fresh lifecycle. Calling this method reentrantly from the
     * thread executing shutdown throws {@link IllegalStateException} without changing the active
     * lease count. If initialization throws, partially created resources are rolled back and the
     * active lease count remains {@code 0}.
     *
     * @param mcVersion Minecraft version identifier (for example {@link HostAbi#MC_1_21_1})
     * @param startChunkIoPool {@code true} to start {@link VesselChunkIoPool} immediately when
     *     this call initializes the suite; {@code false} to leave it unstarted until
     *     {@link #ensureChunkIoPool()} is called
     * @return a fresh, idempotent {@link Lease} that must be released via
     *     {@link Lease#release(long)} or {@link Lease#close()}
     * @throws IllegalStateException if invoked reentrantly on the thread currently shutting down
     *     this suite, or if the active lease count would overflow {@link Integer#MAX_VALUE}
     */
    public Lease acquire(int mcVersion, boolean startChunkIoPool) {
        return initializeInternal(mcVersion, startChunkIoPool, true);
    }

    private Lease initializeInternal(int mcVersion, boolean startChunkIoPool, boolean takeLease) {
        if (hasDeferredBatchers) {
            drainDeferredBatchers(0L, 0L);
        }
        RegisteredSubsystem[] initialListeners = null;
        boolean initialBench = false;
        boolean initialMdi = false;
        boolean initialServerAccel = false;
        Lease result;

        synchronized (lock) {
            awaitNotClosingLocked(takeLease);
            if (state == STATE_RUNNING) {
                if (takeLease) {
                    if (this.refCount == Integer.MAX_VALUE) {
                        throw new IllegalStateException("VesselSuite active lease count overflow");
                    }
                    Lease lease = new Lease(this, this.shutdownGeneration, false);
                    this.refCount++;
                    return lease;
                }
                if (this.refCount < 1) {
                    this.refCount = 1;
                }
                return ALREADY_INITIALIZED_SENTINEL;
            }
            Lease lease = takeLease
                ? new Lease(this, this.shutdownGeneration, true)
                : NEWLY_INITIALIZED_SENTINEL;
            StartupPhaseTimer timer = new StartupPhaseTimer(nanoClock);
            StartupPhaseTimer.PhaseScope initScope = timer.open(PHASE_VESSEL_INIT);
            VesselChunkIoPool pool = null;
            VesselCullBridge cull = null;
            VesselHudCacheBridge hudCache = null;
            VesselMemoryInterner memInterner = null;
            FramePacerAdapter pacerAdapter = null;
            RenderFactorCacheAdapter cacheAdapter = null;
            SuiteRenderGateAdapter gateAdapter = null;
            VesselPatchHooks.QuadInterner pendingInterner = this.quadInterner;
            VesselPatchHooks.QuadInterner activeInterner = null;
            boolean hooksBound = false;
            boolean renderGateBound = false;
            try {
                VesselDynamicFramePacer pacer = new VesselDynamicFramePacer();
                VesselDynamicFramePacer.RenderFactorCache factorCache = pacer.renderFactorCache();
                pacerAdapter = new FramePacerAdapter(pacer);
                cacheAdapter = new RenderFactorCacheAdapter(factorCache);
                memInterner = new VesselMemoryInterner();
                activeInterner = pendingInterner != null
                    ? pendingInterner
                    : memInterner::internQuadVertices;
                gateAdapter = new SuiteRenderGateAdapter();

                VesselPatchHooks.registerFramePacer(pacerAdapter);
                VesselPatchHooks.registerRenderFactorCache(cacheAdapter);
                VesselPatchHooks.registerQuadInterner(activeInterner);
                hooksBound = true;

                VesselRuntime.registerRenderGateAdapter(gateAdapter);
                renderGateBound = true;

                hudCache = new VesselHudCacheBridge();
                cull = new VesselCullBridge();

                if (startChunkIoPool) {
                    pool = new VesselChunkIoPool(chunkIoWorkerCount, chunkIoThreadPrefix);
                }

                int applied = VesselConfigBridge.applySystemProperties();
                boolean bench = VesselConfigBridge.isBenchmarkMode();
                boolean mdi = VesselConfigBridge.isMdiTerrainEnabled();
                boolean srv = VesselConfigBridge.isServerAccelEnabled();
                pacer.setBenchmarkMode(bench);

                // Close initScope before publishing STATE_RUNNING so a failing clock triggers
                // full rollback and leaves refCount at 0.
                initScope.close();

                this.mcVersion = mcVersion;
                this.startupTimer = timer;
                this.framePacer = pacer;
                this.renderFactorCache = factorCache;
                this.framePacerAdapter = pacerAdapter;
                this.renderFactorCacheAdapter = cacheAdapter;
                this.chunkIoPool = pool;
                this.cullBridge = cull;
                this.hudCacheBridge = hudCache;
                this.chunkRenderDriver = null;
                this.memoryInterner = memInterner;
                this.immediateBatcher = null;
                this.renderGateAdapter = gateAdapter;
                this.cullSyncedToHooks = false;
                this.lastCullFrameEpoch = 0;
                this.lastCullWorldEditGen = 0;
                this.hasCullDim = false;
                this.lastCullDim = 0;
                this.lastAppliedSystemProperties = applied;
                this.refCount = 1;
                this.state = STATE_RUNNING;

                if (this.subsystemSnapshot.length > 0) {
                    initialListeners = this.subsystemSnapshot;
                    initialBench = bench;
                    initialMdi = mdi;
                    initialServerAccel = srv;
                }
                result = lease;
            } catch (Throwable t) {
                this.refCount = 0;
                if (pool != null) {
                    try {
                        pool.shutdown(DEFAULT_SHUTDOWN_TIMEOUT_MS);
                    } catch (Throwable closeErr) {
                        t.addSuppressed(closeErr);
                    }
                }
                if (cull != null) {
                    try {
                        cull.shutdown(DEFAULT_SHUTDOWN_TIMEOUT_MS);
                    } catch (Throwable closeErr) {
                        t.addSuppressed(closeErr);
                    }
                }
                if (hudCache != null) {
                    try {
                        hudCache.destroy(null);
                    } catch (Throwable closeErr) {
                        t.addSuppressed(closeErr);
                    }
                }
                if (memInterner != null) {
                    try {
                        memInterner.onShutdown();
                    } catch (Throwable closeErr) {
                        t.addSuppressed(closeErr);
                    }
                }
                if (renderGateBound) {
                    VesselRuntime.registerRenderGateAdapter(null);
                }
                if (hooksBound) {
                    if (VesselPatchHooks.framePacer() == pacerAdapter) {
                        VesselPatchHooks.registerFramePacer(null);
                    }
                    if (VesselPatchHooks.renderFactorCache() == cacheAdapter) {
                        VesselPatchHooks.registerRenderFactorCache(null);
                    }
                    if (activeInterner != null
                        && VesselPatchHooks.quadInterner() == activeInterner) {
                        VesselPatchHooks.registerQuadInterner(null);
                    }
                }
                try {
                    initScope.close();
                } catch (Throwable closeErr) {
                    t.addSuppressed(closeErr);
                }
                throw t;
            }
        }

        if (initialListeners != null) {
            try {
                notifyConfigChanged(
                    initialListeners, null, null, initialBench, initialMdi, initialServerAccel
                );
            } catch (Throwable t) {
                if (takeLease) {
                    try {
                        result.release(DEFAULT_SHUTDOWN_TIMEOUT_MS);
                    } catch (Throwable releaseErr) {
                        t.addSuppressed(releaseErr);
                    }
                }
                throw t;
            }
        }
        return result;
    }

    private void awaitNotClosingLocked(boolean takeLease) {
        if (state != STATE_CLOSING) {
            return;
        }
        boolean interrupted = false;
        try {
            while (state == STATE_CLOSING) {
                if (Thread.currentThread() == closingThread) {
                    throw new IllegalStateException(
                        takeLease
                            ? "Cannot acquire VesselSuite lease reentrantly while shutdown is in progress"
                            : "Cannot initialize VesselSuite reentrantly while shutdown is in progress"
                    );
                }
                try {
                    lock.wait();
                } catch (InterruptedException e) {
                    interrupted = true;
                }
            }
        } finally {
            if (interrupted) {
                Thread.currentThread().interrupt();
            }
        }
    }

    /** Returns {@code true} if the suite is currently initialized and has not been shut down. */
    public boolean isInitialized() {
        return state == STATE_RUNNING;
    }

    /** Returns the number of active lifecycle leases currently holding this suite initialized. */
    public int activeLeaseCount() {
        synchronized (lock) {
            return refCount;
        }
    }

    /** Returns the Minecraft version identifier passed to {@link #initialize(int, boolean)}. */
    public int mcVersion() {
        return mcVersion;
    }

    /** Returns the active {@link VesselDynamicFramePacer}, or {@code null} when not initialized. */
    public VesselDynamicFramePacer framePacer() {
        return framePacer;
    }

    /**
     * Returns the active {@link VesselDynamicFramePacer.RenderFactorCache}, or {@code null} when
     * not initialized.
     */
    public VesselDynamicFramePacer.RenderFactorCache renderFactorCache() {
        return renderFactorCache;
    }

    /** Returns the active {@link VesselChunkIoPool}, or {@code null} if not started or shut down. */
    public VesselChunkIoPool chunkIoPool() {
        return chunkIoPool;
    }

    /**
     * Returns the active {@link VesselCullBridge} owned by this suite, or {@code null} when not
     * initialized or after shutdown.
     */
    public VesselCullBridge cullBridge() {
        return cullBridge;
    }

    /**
     * Returns the active {@link VesselHudCacheBridge} owned by this suite, or {@code null} when
     * not initialized or after shutdown.
     */
    public VesselHudCacheBridge hudCacheBridge() {
        return hudCacheBridge;
    }

    /**
     * Attaches (or clears when {@code null}) the {@link VesselHudCacheBridge.HudGl} backend to
     * pass to {@link VesselHudCacheBridge#destroy(VesselHudCacheBridge.HudGl)} on shutdown so
     * offscreen HUD GL handles are released cleanly.
     */
    public void setHudGl(HudGl hudGl) {
        synchronized (lock) {
            this.hudGl = hudGl;
        }
    }

    /** Returns the currently attached {@link VesselHudCacheBridge.HudGl}, or {@code null}. */
    public HudGl hudGl() {
        return hudGl;
    }

    /**
     * Returns the {@link VesselChunkRenderDriver} owned by this suite, creating it lazily on first
     * call while initialized (without invoking any OpenGL method), or {@code null} when not
     * initialized or after shutdown.
     */
    public VesselChunkRenderDriver chunkRenderDriver() {
        synchronized (lock) {
            if (state != STATE_RUNNING) {
                return null;
            }
            if (this.chunkRenderDriver == null) {
                this.chunkRenderDriver = new VesselChunkRenderDriver(this.terrainGl);
            }
            return this.chunkRenderDriver;
        }
    }

    /**
     * Attaches (or clears when {@code null}) the {@link TerrainGl} backend passed to the lazily
     * created {@link VesselChunkRenderDriver} and to {@link VesselChunkRenderDriver#destroy(TerrainGl)}
     * on shutdown so GPU terrain handles are released cleanly. Does not invoke any OpenGL method.
     *
     * <p>Replacing a non-null backend with a different non-null backend while the live
     * {@link VesselChunkRenderDriver} holds GPU handles throws {@link IllegalStateException} so a
     * new context never deletes GL IDs owned by the previous context; destroy the driver on its
     * owning context or detach with {@code null} first.
     *
     * @throws IllegalStateException if swapping to a different non-null backend while live terrain
     *     GL handles remain allocated
     */
    public void setTerrainGl(TerrainGl terrainGl) {
        synchronized (terrainDriverLock) {
            synchronized (lock) {
                VesselChunkRenderDriver driver = this.chunkRenderDriver;
                TerrainGl activeGl = this.terrainGl != null
                    ? this.terrainGl
                    : (driver != null ? driver.gl() : null);
                if (activeGl != null
                    && terrainGl != null
                    && activeGl != terrainGl
                    && driver != null
                    && hasLiveTerrainGlHandles(driver)) {
                    throw new IllegalStateException(
                        "Cannot replace active TerrainGl while VesselChunkRenderDriver holds live"
                            + " GL handles; destroy the driver on its owning context or detach to"
                            + " null first"
                    );
                }
                this.terrainGl = terrainGl;
                if (driver != null) {
                    driver.setGl(terrainGl);
                }
            }
        }
    }

    private static boolean hasLiveTerrainGlHandles(VesselChunkRenderDriver driver) {
        return driver.activeRegionCount() > 0
            || driver.activeSectionCount() > 0
            || driver.sharedEboId() != 0
            || driver.builtInProgramId() != 0
            || driver.vramBytesCapacity() > 0L;
    }

    /** Returns the currently attached {@link TerrainGl}, or {@code null}. */
    public TerrainGl terrainGl() {
        return terrainGl;
    }

    /**
     * Exports an {@code MMD2} model pack with deduplication enabled via
     * {@link VesselMmdl2Exporter#export(ModelExportSource)} and caches its CRC-32, byte length, and
     * {@link ExportStats} for telemetry.
     */
    public ExportResult exportMmdl2(ModelExportSource source) {
        return exportMmdl2(source, true);
    }

    /**
     * Exports an {@code MMD2} model pack via
     * {@link VesselMmdl2Exporter#export(ModelExportSource, boolean)} and caches its CRC-32, byte
     * length, and {@link ExportStats} for telemetry.
     */
    public ExportResult exportMmdl2(ModelExportSource source, boolean deduplicate) {
        ExportResult result = VesselMmdl2Exporter.export(source, deduplicate);
        recordMmdl2Export(result);
        return result;
    }

    /**
     * Records (or clears when {@code null}) the most recent {@link ExportResult} metadata for
     * {@link #lastMmdl2Crc32()}, {@link #lastMmdl2Bytes()}, and {@link #formatStatusJson()}.
     */
    public void recordMmdl2Export(ExportResult result) {
        synchronized (lock) {
            if (result == null) {
                clearMmdl2ExportLocked();
            } else {
                this.lastMmdl2Crc32 = result.crc32();
                this.lastMmdl2Bytes = result.byteLength();
                this.lastMmdl2Stats = result.stats();
                this.hasMmdl2Export = true;
            }
        }
    }

    /** Returns {@code true} if an {@code MMD2} export result is currently recorded. */
    public boolean hasMmdl2Export() {
        return hasMmdl2Export;
    }

    /** Returns the IEEE CRC-32 of the most recently recorded {@code MMD2} export, or {@code 0}. */
    public int lastMmdl2Crc32() {
        return lastMmdl2Crc32;
    }

    /** Returns the byte length of the most recently recorded {@code MMD2} export, or {@code 0}. */
    public int lastMmdl2Bytes() {
        return lastMmdl2Bytes;
    }

    /** Returns the {@link ExportStats} of the most recently recorded {@code MMD2} export, or {@code null}. */
    public ExportStats lastMmdl2Stats() {
        return lastMmdl2Stats;
    }

    /**
     * Returns the active {@link VesselMemoryInterner} owned by this suite, or {@code null} when not
     * initialized or after shutdown.
     */
    public VesselMemoryInterner memoryInterner() {
        return memoryInterner;
    }

    /**
     * Returns the {@link VesselImmediateBatcher} owned by this suite, creating it lazily on first
     * call while initialized, or {@code null} when not initialized or after shutdown. Flushes
     * dispatch to the {@link BatchFlushSink} attached via {@link #setImmediateBatchSink(BatchFlushSink)}.
     */
    public VesselImmediateBatcher immediateBatcher() {
        if (hasDeferredBatchers) {
            drainDeferredBatchers(0L, 0L);
        }
        synchronized (lock) {
            if (state != STATE_RUNNING) {
                return null;
            }
            if (this.immediateBatcher == null) {
                this.immediateBatcher = new VesselImmediateBatcher(this::dispatchImmediateBatchFlush);
            }
            return this.immediateBatcher;
        }
    }

    /**
     * Attaches (or clears when {@code null}) the {@link BatchFlushSink} that receives flushed
     * batches from {@link #immediateBatcher()}.
     */
    public void setImmediateBatchSink(BatchFlushSink sink) {
        synchronized (lock) {
            this.immediateBatchSink = sink;
        }
    }

    /** Returns the currently attached {@link BatchFlushSink}, or {@code null}. */
    public BatchFlushSink immediateBatchSink() {
        return immediateBatchSink;
    }

    /**
     * Returns the active {@link VesselRuntime.RenderGateAdapter} registered by this suite, or
     * {@code null} when not initialized or after shutdown.
     */
    public VesselRuntime.RenderGateAdapter renderGateAdapter() {
        return renderGateAdapter;
    }

    /**
     * Attaches (or clears when {@code null}) the {@link EntityAabbReader} used by this suite's
     * {@link VesselRuntime.RenderGateAdapter} to forward entity culling checks to
     * {@link VesselPatchHooks#shouldRenderEntity}.
     */
    public void setEntityAabbReader(EntityAabbReader reader) {
        synchronized (lock) {
            this.entityAabbReader = reader;
        }
    }

    /** Returns the currently attached {@link EntityAabbReader}, or {@code null}. */
    public EntityAabbReader entityAabbReader() {
        return entityAabbReader;
    }

    /**
     * Attaches (or clears when {@code null}) the {@link BlockEntityPosReader} used by this suite's
     * {@link VesselRuntime.RenderGateAdapter} to forward block-entity culling checks to
     * {@link VesselPatchHooks#shouldRenderBlockEntity}.
     */
    public void setBlockEntityPosReader(BlockEntityPosReader reader) {
        synchronized (lock) {
            this.blockEntityPosReader = reader;
        }
    }

    /** Returns the currently attached {@link BlockEntityPosReader}, or {@code null}. */
    public BlockEntityPosReader blockEntityPosReader() {
        return blockEntityPosReader;
    }

    /**
     * Attaches (or clears when {@code null}) the {@link LightmapKeyProvider} used by this suite's
     * {@link VesselRuntime.RenderGateAdapter} to forward lightmap skip checks to
     * {@link VesselPatchHooks#shouldRecomputeLightmap(long)}.
     */
    public void setLightmapKeyProvider(LightmapKeyProvider provider) {
        synchronized (lock) {
            this.lightmapKeyProvider = provider;
        }
    }

    /** Returns the currently attached {@link LightmapKeyProvider}, or {@code null}. */
    public LightmapKeyProvider lightmapKeyProvider() {
        return lightmapKeyProvider;
    }

    /**
     * Returns the shared {@link VesselSimIoBridge.ChunkTickSkipper}, or {@code null} when this
     * suite is not initialized.
     */
    public ChunkTickSkipper chunkTickSkipper() {
        return state == STATE_RUNNING ? VesselSimIoBridge.chunkTickSkipper() : null;
    }

    /**
     * Returns the shared {@link VesselSimIoBridge.PoiLookupAdapter}, or {@code null} when this
     * suite is not initialized.
     */
    public PoiLookupAdapter poiAdapter() {
        return state == STATE_RUNNING ? VesselSimIoBridge.poiAdapter() : null;
    }

    /**
     * Returns the active {@link VesselChunkIoPool}, starting it lazily if {@code startChunkIoPool}
     * was {@code false} during {@link #initialize(int, boolean)}.
     *
     * @throws IllegalStateException if this suite is not currently initialized
     */
    public VesselChunkIoPool ensureChunkIoPool() {
        VesselChunkIoPool existing = this.chunkIoPool;
        if (existing != null && this.state == STATE_RUNNING) {
            return existing;
        }
        synchronized (lock) {
            if (state != STATE_RUNNING) {
                throw new IllegalStateException("VesselSuite is not initialized");
            }
            if (this.chunkIoPool == null) {
                this.chunkIoPool = new VesselChunkIoPool(chunkIoWorkerCount, chunkIoThreadPrefix);
            }
            return this.chunkIoPool;
        }
    }

    /**
     * Returns the {@link StartupPhaseTimer} created on initialization, or {@code null} before first
     * initialization (or after {@link #resetForTest()}).
     */
    public StartupPhaseTimer startupTimer() {
        return startupTimer;
    }

    /**
     * Returns the number of valid configuration entries applied by
     * {@link VesselConfigBridge#applySystemProperties()} during the most recent initialization.
     */
    public int lastAppliedSystemProperties() {
        return lastAppliedSystemProperties;
    }

    /**
     * Registers or replaces a named pluggable {@link LifecycleListener}.
     *
     * <p>Listeners may be registered before or after {@link #initialize(int, boolean)}. Listeners
     * registered before initialization receive an initial
     * {@link LifecycleListener#onConfigChanged(String, String, boolean, boolean, boolean)} callback
     * with {@code key == null} once initialization finishes.
     *
     * @param name non-empty unique subsystem identifier
     * @param listener non-null lifecycle listener
     * @return the previous listener registered under {@code name}, or {@code null}
     */
    public LifecycleListener registerSubsystem(String name, LifecycleListener listener) {
        if (name == null || name.isEmpty()) {
            throw new IllegalArgumentException("subsystem name must not be null or empty");
        }
        Objects.requireNonNull(listener, "listener");
        synchronized (lock) {
            LifecycleListener previous = subsystems.put(name, listener);
            rebuildSnapshotLocked();
            return previous;
        }
    }

    /**
     * Unregisters a previously registered subsystem by name.
     *
     * @param name subsystem identifier
     * @return the removed listener, or {@code null} if not registered
     */
    public LifecycleListener unregisterSubsystem(String name) {
        if (name == null || name.isEmpty()) {
            return null;
        }
        synchronized (lock) {
            LifecycleListener removed = subsystems.remove(name);
            if (removed != null) {
                rebuildSnapshotLocked();
            }
            return removed;
        }
    }

    /** Returns {@code true} if a subsystem with the given name is currently registered. */
    public boolean hasSubsystem(String name) {
        if (name == null || name.isEmpty()) {
            return false;
        }
        synchronized (lock) {
            return subsystems.containsKey(name);
        }
    }

    /** Returns the number of currently registered pluggable subsystems. */
    public int subsystemCount() {
        return subsystemSnapshot.length;
    }

    /** Returns an immutable snapshot of registered subsystem names in registration order. */
    public List<String> subsystemNames() {
        RegisteredSubsystem[] snap = this.subsystemSnapshot;
        if (snap.length == 0) {
            return Collections.emptyList();
        }
        List<String> names = new ArrayList<String>(snap.length);
        for (int i = 0; i < snap.length; i++) {
            names.add(snap[i].name);
        }
        return Collections.unmodifiableList(names);
    }

    /**
     * Sets (or clears when {@code null}) an explicit {@link VesselPatchHooks.QuadInterner} delegate.
     *
     * <p>When already initialized, binds directly into {@link VesselPatchHooks#registerQuadInterner}.
     * When called before initialization, remembers the delegate and binds it on initialize; if left
     * unset before initialization, {@link #initialize(int, boolean)} binds
     * {@link VesselMemoryInterner#internQuadVertices(int[])} by default.
     */
    public void setQuadInterner(VesselPatchHooks.QuadInterner interner) {
        synchronized (lock) {
            this.quadInterner = interner;
            if (state == STATE_RUNNING) {
                VesselPatchHooks.registerQuadInterner(interner);
            }
        }
    }

    /** Returns the currently configured {@link VesselPatchHooks.QuadInterner}, or {@code null}. */
    public VesselPatchHooks.QuadInterner quadInterner() {
        return quadInterner;
    }

    /**
     * Delegates {@code (key, value)} to {@link VesselConfigBridge#applyConfig(String, String)}.
     *
     * <p>When accepted, propagates {@link VesselConfigBridge#isBenchmarkMode()} to the live
     * {@link VesselDynamicFramePacer} (if initialized) and notifies every registered
     * {@link LifecycleListener} of the updated {@code benchmarkMode}, {@code mdi_terrain}, and
     * {@code server_accel} flags.
     *
     * @param key configuration key
     * @param value raw configuration value
     * @return {@code true} if the key and value were accepted and applied; {@code false} otherwise
     */
    public boolean applyConfig(String key, String value) {
        RegisteredSubsystem[] listeners;
        boolean bench;
        boolean mdi;
        boolean srv;
        synchronized (lock) {
            if (!VesselConfigBridge.applyConfig(key, value)) {
                return false;
            }
            bench = VesselConfigBridge.isBenchmarkMode();
            mdi = VesselConfigBridge.isMdiTerrainEnabled();
            srv = VesselConfigBridge.isServerAccelEnabled();
            VesselDynamicFramePacer pacer = this.framePacer;
            if (pacer != null) {
                pacer.setBenchmarkMode(bench);
            }
            listeners = this.subsystemSnapshot;
        }
        if (listeners.length > 0) {
            notifyConfigChanged(listeners, key, value, bench, mdi, srv);
        }
        return true;
    }

    /**
     * Broadcasts frame start to {@link VesselDynamicFramePacer.RenderFactorCache} (dimension
     * tracking), {@link VesselPatchHooks#beginFrame}, {@link VesselChunkIoPool#setFocusChunk},
     * {@link VesselCullBridge#updateCamera}, all registered {@link LifecycleListener}s, and syncs
     * {@link VesselCullBridge#syncToPatchHooks()} whenever a visibility bitset has been published
     * (either before or during listener fan-out). No-op when not initialized.
     */
    public void onFrameBegin(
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
        if (state != STATE_RUNNING) {
            return;
        }
        if (hasDeferredBatchers) {
            drainDeferredBatchers(0L, 0L);
        }
        RenderFactorCacheAdapter cache = this.renderFactorCacheAdapter;
        if (cache != null) {
            cache.setDimension(dim);
        }
        VesselPatchHooks.beginFrame(
            dim, camX, camY, camZ, yawDeg, pitchDeg, fovDeg, aspect, near, far, frameIndex
        );
        VesselChunkIoPool pool = this.chunkIoPool;
        if (pool != null && Double.isFinite(camX) && Double.isFinite(camZ)) {
            double cxD = Math.floor(camX * INV_CHUNK_EXTENT);
            double czD = Math.floor(camZ * INV_CHUNK_EXTENT);
            if (cxD >= Integer.MIN_VALUE && cxD <= Integer.MAX_VALUE
                && czD >= Integer.MIN_VALUE && czD <= Integer.MAX_VALUE) {
                pool.setFocusChunk(dim, (int) cxD, (int) czD);
            }
        }
        VesselCullBridge cull = this.cullBridge;
        boolean cullDimChanged = false;
        if (cull != null) {
            try {
                if (!this.hasCullDim || this.lastCullDim != dim) {
                    synchronized (cullSyncLock) {
                        if (this.hasCullDim && this.lastCullDim != dim) {
                            cullDimChanged = true;
                            cull.sectionVis().clearIfDim(this.lastCullDim);
                        }
                        this.lastCullDim = dim;
                        this.hasCullDim = true;
                    }
                }
                cull.updateCamera(dim, camX, camY, camZ);
            } catch (Throwable t) {
                recordFailure("onFrameBegin", "VesselCullBridge", t);
            }
        }
        RegisteredSubsystem[] snap = this.subsystemSnapshot;
        for (int i = 0; i < snap.length; i++) {
            RegisteredSubsystem entry = snap[i];
            try {
                entry.listener.onFrameBegin(
                    dim, camX, camY, camZ, yawDeg, pitchDeg, fovDeg, aspect, near, far, frameIndex
                );
            } catch (Throwable t) {
                recordFailure("onFrameBegin", entry.name, t);
            }
        }
        if (cull != null) {
            try {
                syncCullBitsetIfPublished(cull, cullDimChanged);
            } catch (Throwable t) {
                recordFailure("onFrameBegin", "VesselCullBridge", t);
            }
        }
    }

    /**
     * Broadcasts a dirty chunk-section notification to {@link VesselPatchHooks} (which forwards to
     * {@link VesselAotRuntime}), {@link VesselCullBridge}, and all registered
     * {@link LifecycleListener}s. No-op when not initialized.
     */
    public void onSectionDirty(int dim, int sx, int sy, int sz) {
        if (state != STATE_RUNNING) {
            return;
        }
        VesselPatchHooks.onSectionDirty(dim, sx, sy, sz);
        VesselCullBridge cull = this.cullBridge;
        if (cull != null) {
            try {
                cull.onSectionDirty(dim, sx, sy, sz);
            } catch (Throwable t) {
                recordFailure("onSectionDirty", "VesselCullBridge", t);
            }
        }
        try {
            VesselSimIoBridge.onSectionDirty(dim, sx, sy, sz);
        } catch (Throwable t) {
            recordFailure("onSectionDirty", "VesselSimIoBridge", t);
        }
        RegisteredSubsystem[] snap = this.subsystemSnapshot;
        for (int i = 0; i < snap.length; i++) {
            RegisteredSubsystem entry = snap[i];
            try {
                entry.listener.onSectionDirty(dim, sx, sy, sz);
            } catch (Throwable t) {
                recordFailure("onSectionDirty", entry.name, t);
            }
        }
    }

    /**
     * Broadcasts a chunk-column unload to {@link VesselPatchHooks} (which forwards to
     * {@link VesselAotRuntime}), cancels any queued read in {@link VesselChunkIoPool}, notifies
     * {@link VesselCullBridge}, and notifies all registered {@link LifecycleListener}s. No-op when
     * not initialized.
     */
    public void onChunkUnload(int dim, int cx, int cz) {
        if (state != STATE_RUNNING) {
            return;
        }
        VesselPatchHooks.onChunkUnload(dim, cx, cz);
        VesselChunkIoPool pool = this.chunkIoPool;
        if (pool != null) {
            pool.cancel(dim, cx, cz);
        }
        VesselCullBridge cull = this.cullBridge;
        if (cull != null) {
            try {
                cull.onChunkUnload(dim, cx, cz);
            } catch (Throwable t) {
                recordFailure("onChunkUnload", "VesselCullBridge", t);
            }
        }
        try {
            VesselSimIoBridge.onChunkUnload(dim, cx, cz);
        } catch (Throwable t) {
            recordFailure("onChunkUnload", "VesselSimIoBridge", t);
        }
        if (this.chunkRenderDriver != null) {
            VesselChunkRenderDriver driver;
            TerrainGl gl;
            synchronized (lock) {
                if (state == STATE_RUNNING) {
                    driver = this.chunkRenderDriver;
                    gl = this.terrainGl;
                } else {
                    driver = null;
                    gl = null;
                }
            }
            if (driver != null) {
                try {
                    synchronized (terrainDriverLock) {
                        driver.onChunkUnload(dim, cx, cz, gl);
                    }
                } catch (Throwable t) {
                    recordFailure("onChunkUnload", "VesselChunkRenderDriver", t);
                }
            }
        }
        RegisteredSubsystem[] snap = this.subsystemSnapshot;
        for (int i = 0; i < snap.length; i++) {
            RegisteredSubsystem entry = snap[i];
            try {
                entry.listener.onChunkUnload(dim, cx, cz);
            } catch (Throwable t) {
                recordFailure("onChunkUnload", entry.name, t);
            }
        }
    }

    /**
     * Broadcasts a dimension unload to {@link VesselPatchHooks} (which forwards to
     * {@link VesselAotRuntime} and invalidates the attached render-factor cache),
     * {@link VesselDynamicFramePacer.RenderFactorCache} (if detached from hooks),
     * {@link VesselChunkIoPool}, {@link VesselCullBridge}, {@link VesselRuntime}, and all
     * registered {@link LifecycleListener}s. No-op when not initialized.
     */
    public void onWorldUnload(int dim) {
        if (state != STATE_RUNNING) {
            return;
        }
        RenderFactorCacheAdapter myAdapter = this.renderFactorCacheAdapter;
        VesselDynamicFramePacer.RenderFactorCache rawCache = this.renderFactorCache;
        boolean cacheDetached = rawCache != null && VesselPatchHooks.renderFactorCache() != myAdapter;
        VesselPatchHooks.onWorldUnload(dim);
        if (cacheDetached) {
            rawCache.invalidateAll();
        }
        VesselChunkIoPool pool = this.chunkIoPool;
        if (pool != null) {
            pool.onWorldUnload(dim);
        }
        VesselCullBridge cull = this.cullBridge;
        if (cull != null) {
            try {
                synchronized (cullSyncLock) {
                    cull.onWorldUnload(dim);
                    this.cullSyncedToHooks = false;
                }
            } catch (Throwable t) {
                recordFailure("onWorldUnload", "VesselCullBridge", t);
            }
        }
        VesselHudCacheBridge hudCache = this.hudCacheBridge;
        if (hudCache != null) {
            try {
                hudCache.onWorldUnload();
            } catch (Throwable t) {
                recordFailure("onWorldUnload", "VesselHudCacheBridge", t);
            }
        }
        try {
            VesselSimIoBridge.onWorldUnload(dim);
        } catch (Throwable t) {
            recordFailure("onWorldUnload", "VesselSimIoBridge", t);
        }
        if (this.chunkRenderDriver != null) {
            VesselChunkRenderDriver driver;
            TerrainGl gl;
            synchronized (lock) {
                if (state == STATE_RUNNING) {
                    driver = this.chunkRenderDriver;
                    gl = this.terrainGl;
                } else {
                    driver = null;
                    gl = null;
                }
            }
            if (driver != null) {
                try {
                    synchronized (terrainDriverLock) {
                        driver.onWorldUnload(dim, gl);
                    }
                } catch (Throwable t) {
                    recordFailure("onWorldUnload", "VesselChunkRenderDriver", t);
                }
            }
        }
        VesselMemoryInterner interner = this.memoryInterner;
        if (interner != null) {
            try {
                interner.onWorldUnload();
            } catch (Throwable t) {
                recordFailure("onWorldUnload", "VesselMemoryInterner", t);
            }
        }
        try {
            VesselRuntime.onWorldUnload();
        } catch (Throwable t) {
            recordFailure("onWorldUnload", "VesselRuntime", t);
        }
        RegisteredSubsystem[] snap = this.subsystemSnapshot;
        for (int i = 0; i < snap.length; i++) {
            RegisteredSubsystem entry = snap[i];
            try {
                entry.listener.onWorldUnload(dim);
            } catch (Throwable t) {
                recordFailure("onWorldUnload", entry.name, t);
            }
        }
    }

    /**
     * Broadcasts a resource or shader-pack reload to {@link VesselPatchHooks} (which clears
     * {@link VesselAotRuntime#drawStateCache()} and invalidates the attached render-factor cache),
     * {@link VesselDynamicFramePacer.RenderFactorCache} (if detached from hooks),
     * {@link VesselCullBridge}, {@link VesselRuntime}, and all registered
     * {@link LifecycleListener}s. No-op when not initialized.
     */
    public void onResourceReload() {
        if (state != STATE_RUNNING) {
            return;
        }
        RenderFactorCacheAdapter myAdapter = this.renderFactorCacheAdapter;
        VesselDynamicFramePacer.RenderFactorCache rawCache = this.renderFactorCache;
        boolean cacheDetached = rawCache != null && VesselPatchHooks.renderFactorCache() != myAdapter;
        VesselPatchHooks.onResourceReload();
        if (cacheDetached) {
            rawCache.onResourceReload();
        }
        VesselCullBridge cull = this.cullBridge;
        if (cull != null) {
            try {
                synchronized (cullSyncLock) {
                    cull.sectionVis().clear();
                    cull.cache().clear();
                    this.cullSyncedToHooks = false;
                }
            } catch (Throwable t) {
                recordFailure("onResourceReload", "VesselCullBridge", t);
            }
        }
        VesselHudCacheBridge hudCache = this.hudCacheBridge;
        if (hudCache != null) {
            try {
                hudCache.onResourceReload();
            } catch (Throwable t) {
                recordFailure("onResourceReload", "VesselHudCacheBridge", t);
            }
        }
        if (this.chunkRenderDriver != null) {
            VesselChunkRenderDriver driver;
            synchronized (lock) {
                driver = state == STATE_RUNNING ? this.chunkRenderDriver : null;
            }
            if (driver != null) {
                try {
                    synchronized (terrainDriverLock) {
                        driver.invalidateProgramCache();
                    }
                } catch (Throwable t) {
                    recordFailure("onResourceReload", "VesselChunkRenderDriver", t);
                }
            }
        }
        VesselMemoryInterner interner = this.memoryInterner;
        if (interner != null) {
            try {
                interner.onResourceReload();
            } catch (Throwable t) {
                recordFailure("onResourceReload", "VesselMemoryInterner", t);
            }
        }
        synchronized (lock) {
            clearMmdl2ExportLocked();
        }
        try {
            VesselRuntime.onResourceReload();
        } catch (Throwable t) {
            recordFailure("onResourceReload", "VesselRuntime", t);
        }
        RegisteredSubsystem[] snap = this.subsystemSnapshot;
        for (int i = 0; i < snap.length; i++) {
            RegisteredSubsystem entry = snap[i];
            try {
                entry.listener.onResourceReload();
            } catch (Throwable t) {
                recordFailure("onResourceReload", entry.name, t);
            }
        }
    }

    /**
     * Shuts down this suite with {@link #DEFAULT_SHUTDOWN_TIMEOUT_MS}. Idempotent.
     *
     * @return {@code true} if no chunk I/O pool was running or all worker threads terminated cleanly
     */
    public boolean shutdown() {
        return shutdown(DEFAULT_SHUTDOWN_TIMEOUT_MS);
    }

    /**
     * Shuts down this suite and joins any running {@link VesselChunkIoPool} and
     * {@link VesselCullBridge} worker threads up to {@code timeoutMs}. Idempotent and thread-safe.
     *
     * <p>Registered listeners are notified in reverse registration order outside {@code this.lock}.
     * Non-VM failures in one listener are recorded and never prevent notifying sibling listeners,
     * shutting down {@link VesselPatchHooks}, {@link VesselAotRuntime}, {@link VesselRuntime}, and
     * {@link VesselSimIoBridge}, destroying {@link VesselHudCacheBridge}, or terminating
     * {@link VesselChunkIoPool} and {@link VesselCullBridge}.
     *
     * @param timeoutMs maximum time in milliseconds to wait for worker threads ({@code >= 0})
     * @return {@code true} if no worker threads were running or all terminated cleanly
     */
    public boolean shutdown(long timeoutMs) {
        return shutdownInternal(timeoutMs, true, 0L);
    }

    private boolean releaseLease(long leaseGeneration, long timeoutMs) {
        return shutdownInternal(timeoutMs, false, leaseGeneration);
    }

    private boolean shutdownInternal(long timeoutMs, boolean force, long expectedGeneration) {
        if (timeoutMs < 0L) {
            throw new IllegalArgumentException("timeoutMs must be >= 0, got " + timeoutMs);
        }
        VesselChunkIoPool poolToClose;
        VesselCullBridge cullToClose;
        VesselHudCacheBridge hudCacheToClose;
        HudGl hudGlToRelease;
        VesselChunkRenderDriver driverToClose;
        TerrainGl terrainGlToRelease;
        VesselMemoryInterner memInternerToClose;
        VesselImmediateBatcher batcherToClose;
        VesselDynamicFramePacer pacerToWake;
        VesselDynamicFramePacer.RenderFactorCache cacheToInvalidate;
        RenderFactorCacheAdapter myCacheAdapter;
        RegisteredSubsystem[] snapshot;
        boolean alreadyStopped = false;
        boolean waitedOnClosing = false;
        boolean waitedResult = true;

        synchronized (lock) {
            if (state == STATE_STOPPED) {
                this.refCount = 0;
                alreadyStopped = true;
                poolToClose = null;
                cullToClose = null;
                hudCacheToClose = null;
                hudGlToRelease = null;
                driverToClose = null;
                terrainGlToRelease = null;
                memInternerToClose = null;
                batcherToClose = null;
                cacheToInvalidate = null;
                myCacheAdapter = null;
                snapshot = EMPTY_SUBSYSTEMS;
            } else if (!force && this.shutdownGeneration != expectedGeneration) {
                return true;
            } else if (state == STATE_CLOSING) {
                waitedOnClosing = true;
                waitedResult = awaitClosingLocked(timeoutMs);
                poolToClose = null;
                cullToClose = null;
                hudCacheToClose = null;
                hudGlToRelease = null;
                driverToClose = null;
                terrainGlToRelease = null;
                memInternerToClose = null;
                batcherToClose = null;
                cacheToInvalidate = null;
                myCacheAdapter = null;
                snapshot = EMPTY_SUBSYSTEMS;
            } else {
                if (force) {
                    this.refCount = 0;
                } else {
                    if (this.refCount > 0) {
                        this.refCount--;
                    }
                    if (this.refCount > 0) {
                        return true;
                    }
                }
                state = STATE_CLOSING;
                closingThread = Thread.currentThread();
                poolToClose = this.chunkIoPool;
                this.chunkIoPool = null;
                cullToClose = this.cullBridge;
                this.cullBridge = null;
                hudCacheToClose = this.hudCacheBridge;
                this.hudCacheBridge = null;
                hudGlToRelease = this.hudGl;
                this.hudGl = null;
                driverToClose = this.chunkRenderDriver;
                this.chunkRenderDriver = null;
                terrainGlToRelease = this.terrainGl;
                this.terrainGl = null;
                memInternerToClose = this.memoryInterner;
                this.memoryInterner = null;
                batcherToClose = this.immediateBatcher;
                this.immediateBatcher = null;
                this.immediateBatchSink = null;
                this.renderGateAdapter = null;
                this.entityAabbReader = null;
                this.blockEntityPosReader = null;
                this.lightmapKeyProvider = null;
                clearMmdl2ExportLocked();
                VesselRuntime.registerRenderGateAdapter(null);
                pacerToWake = this.framePacer;
                this.framePacer = null;
                cacheToInvalidate = this.renderFactorCache;
                this.renderFactorCache = null;
                this.framePacerAdapter = null;
                myCacheAdapter = this.renderFactorCacheAdapter;
                this.renderFactorCacheAdapter = null;
                this.quadInterner = null;
                if (this.startupTimer != null) {
                    this.startupTimer.finish();
                }
                snapshot = this.subsystemSnapshot;
                this.subsystems.clear();
                this.subsystemSnapshot = EMPTY_SUBSYSTEMS;
                if (pacerToWake != null) {
                    pacerToWake.wake();
                }
            }
        }

        if (alreadyStopped) {
            return hasDeferredBatchers ? drainDeferredBatchers(System.nanoTime(), timeoutMs) : true;
        }
        if (waitedOnClosing) {
            if (waitedResult && hasDeferredBatchers) {
                return drainDeferredBatchers(0L, 0L);
            }
            return waitedResult;
        }

        boolean simIoStopped = true;
        boolean poolStopped = true;
        boolean cullStopped = true;
        boolean batcherStopped = true;
        Throwable primaryError = null;
        try {
            synchronized (cullSyncLock) {
                this.cullSyncedToHooks = false;
                this.lastCullFrameEpoch = 0;
                this.lastCullWorldEditGen = 0;
                this.hasCullDim = false;
                this.lastCullDim = 0;
            }
            for (int i = snapshot.length - 1; i >= 0; i--) {
                RegisteredSubsystem entry = snapshot[i];
                try {
                    entry.listener.onShutdown();
                } catch (Throwable t) {
                    recordFailure("onShutdown", entry.name, t);
                }
            }
        } catch (Throwable t) {
            primaryError = t;
        } finally {
            try {
                try {
                    boolean cacheDetached = cacheToInvalidate != null
                        && VesselPatchHooks.renderFactorCache() != myCacheAdapter;
                    VesselPatchHooks.onShutdown();
                    if (cacheDetached) {
                        cacheToInvalidate.invalidateAll();
                    }
                } catch (Throwable t) {
                    primaryError = recordShutdownFailure("VesselPatchHooks", primaryError, t);
                    try {
                        VesselAotRuntime.onShutdown();
                    } catch (Throwable aotErr) {
                        primaryError = recordShutdownFailure("VesselAotRuntime", primaryError, aotErr);
                    }
                }
                try {
                    VesselRuntime.onShutdown();
                } catch (Throwable t) {
                    primaryError = recordShutdownFailure("VesselRuntime", primaryError, t);
                }
                // Keep the bootstrap render-gate cleared inside STATE_CLOSING strictly before
                // transitioning back to STATE_STOPPED, even if a shutdown callback threw.
                try {
                    VesselRuntime.registerRenderGateAdapter(null);
                } catch (Throwable t) {
                    primaryError = recordOrSuppressShutdownError(primaryError, t);
                }
                GATE_SCRATCH.remove();
                long closeStartNs = System.nanoTime();
                try {
                    simIoStopped = VesselSimIoBridge.shutdown(timeoutMs);
                } catch (Throwable t) {
                    simIoStopped = false;
                    primaryError = recordOrSuppressShutdownError(primaryError, t);
                }
                if (poolToClose != null) {
                    try {
                        poolStopped = poolToClose.shutdown(remainingTimeoutMs(closeStartNs, timeoutMs));
                    } catch (Throwable t) {
                        poolStopped = false;
                        primaryError = recordOrSuppressShutdownError(primaryError, t);
                    }
                }
                if (cullToClose != null) {
                    try {
                        cullStopped = cullToClose.shutdown(remainingTimeoutMs(closeStartNs, timeoutMs));
                    } catch (Throwable t) {
                        cullStopped = false;
                        primaryError = recordOrSuppressShutdownError(primaryError, t);
                    }
                }
                if (hudCacheToClose != null) {
                    try {
                        hudCacheToClose.destroy(hudGlToRelease);
                    } catch (Throwable t) {
                        primaryError = recordOrSuppressShutdownError(primaryError, t);
                    }
                }
                if (driverToClose != null) {
                    try {
                        synchronized (terrainDriverLock) {
                            driverToClose.destroy(terrainGlToRelease);
                        }
                    } catch (Throwable t) {
                        primaryError = recordShutdownFailure("VesselChunkRenderDriver", primaryError, t);
                    }
                }
                if (memInternerToClose != null) {
                    try {
                        memInternerToClose.onShutdown();
                    } catch (Throwable t) {
                        primaryError = recordOrSuppressShutdownError(primaryError, t);
                    }
                }
                if (hasDeferredBatchers) {
                    try {
                        if (!drainDeferredBatchers(closeStartNs, timeoutMs)) {
                            batcherStopped = false;
                        }
                    } catch (Throwable t) {
                        batcherStopped = false;
                        primaryError = recordOrSuppressShutdownError(primaryError, t);
                    }
                }
                if (batcherToClose != null) {
                    try {
                        if (!destroyBatcherOrDefer(batcherToClose, closeStartNs, timeoutMs, true)) {
                            batcherStopped = false;
                        }
                    } catch (Throwable t) {
                        batcherStopped = false;
                        primaryError = recordOrSuppressShutdownError(primaryError, t);
                    }
                }
            } finally {
                boolean clean = simIoStopped && poolStopped && cullStopped && batcherStopped;
                synchronized (lock) {
                    this.lastShutdownResult = clean;
                    this.shutdownGeneration++;
                    this.closingThread = null;
                    this.refCount = 0;
                    this.state = STATE_STOPPED;
                    lock.notifyAll();
                }
            }
            if (primaryError != null) {
                rethrowUnchecked(primaryError);
            }
        }
        return simIoStopped && poolStopped && cullStopped && batcherStopped;
    }

    private boolean awaitClosingLocked(long timeoutMs) {
        if (Thread.currentThread() == closingThread) {
            return true;
        }
        long targetGen = this.shutdownGeneration;
        boolean unbounded = timeoutMs >= (Long.MAX_VALUE / 1_000_000L);
        long startNs = unbounded ? 0L : System.nanoTime();
        long limitNs = unbounded ? 0L : timeoutMs * 1_000_000L;
        boolean interrupted = false;
        try {
            while (state == STATE_CLOSING && shutdownGeneration == targetGen) {
                if (unbounded) {
                    try {
                        lock.wait();
                    } catch (InterruptedException e) {
                        interrupted = true;
                    }
                } else {
                    long remNs = limitNs - (System.nanoTime() - startNs);
                    if (remNs <= 0L) {
                        return false;
                    }
                    long remMs = remNs / 1_000_000L;
                    int remExtraNs = (int) (remNs - remMs * 1_000_000L);
                    try {
                        lock.wait(remMs, remExtraNs);
                    } catch (InterruptedException e) {
                        interrupted = true;
                    }
                }
            }
            return shutdownGeneration != targetGen ? this.lastShutdownResult : true;
        } finally {
            if (interrupted) {
                Thread.currentThread().interrupt();
            }
        }
    }

    private Throwable recordShutdownFailure(String target, Throwable primaryError, Throwable t) {
        if (t instanceof VirtualMachineError || t instanceof ThreadDeath) {
            return recordOrSuppressShutdownError(primaryError, t);
        }
        try {
            recordFailure("onShutdown", target, t);
        } catch (Throwable fatal) {
            return recordOrSuppressShutdownError(primaryError, fatal);
        }
        return primaryError;
    }

    /** Calls {@link #shutdown(long)} with {@link #DEFAULT_SHUTDOWN_TIMEOUT_MS}. */
    @Override
    public void close() {
        shutdown(DEFAULT_SHUTDOWN_TIMEOUT_MS);
    }

    /**
     * Emits a compact, deterministic, strict RFC 8259 JSON status object combining suite state,
     * registered subsystems, listener error count, {@link VesselConfigBridge#formatTelemetryJson()},
     * {@link VesselChunkIoPool} stats (or {@code null}), {@link VesselDynamicFramePacer} stats (or
     * {@code null}), {@link VesselCullBridge} stats (or {@code null}), {@link VesselHudCacheBridge}
     * stats (or {@code null}), {@link VesselSimIoBridge} stats (or {@code null}),
     * {@link VesselChunkRenderDriver} stats (or {@code null}), cached {@link VesselMmdl2Exporter}
     * telemetry (or {@code null}), {@link VesselMemoryInterner} stats (or {@code null}),
     * {@link VesselImmediateBatcher} stats (or {@code null}), and
     * {@link StartupPhaseTimer#formatJson()} (or {@code null}).
     */
    public String formatStatusJson() {
        boolean init;
        int leases;
        int ver;
        RegisteredSubsystem[] snap;
        VesselChunkIoPool pool;
        VesselDynamicFramePacer pacer;
        VesselCullBridge cull;
        VesselHudCacheBridge hudCache;
        VesselChunkRenderDriver driver;
        boolean terrainGlAttached;
        VesselMemoryInterner memInterner;
        VesselImmediateBatcher batcher;
        boolean batchSinkAttached;
        boolean mmdl2Present;
        int mmdl2Crc;
        int mmdl2Bytes;
        ExportStats mmdl2Stats;
        StartupPhaseTimer timer;
        synchronized (lock) {
            init = this.state == STATE_RUNNING;
            leases = this.refCount;
            ver = this.mcVersion;
            snap = this.subsystemSnapshot;
            pool = this.chunkIoPool;
            pacer = this.framePacer;
            cull = this.cullBridge;
            hudCache = this.hudCacheBridge;
            driver = this.chunkRenderDriver;
            terrainGlAttached = this.terrainGl != null;
            memInterner = this.memoryInterner;
            batcher = this.immediateBatcher;
            batchSinkAttached = this.immediateBatchSink != null;
            mmdl2Present = init && this.hasMmdl2Export;
            mmdl2Crc = this.lastMmdl2Crc32;
            mmdl2Bytes = this.lastMmdl2Bytes;
            mmdl2Stats = this.lastMmdl2Stats;
            timer = this.startupTimer;
        }
        long errors = this.errorCount.get();
        String telemetryJson = VesselConfigBridge.formatTelemetryJson();
        IoStats ioStats = pool != null ? pool.stats() : null;
        int ioWorkers = pool != null ? pool.workerCount() : 0;
        boolean ioShutdown = pool != null && pool.isShutdown();
        boolean ioTerminated = pool != null && pool.isTerminated();
        int ioInFlight = pool != null ? pool.inFlightCount() : 0;
        int ioCodecs = pool != null ? pool.activeNativeCodecHandles() : 0;
        PacerStats pacerStats = pacer != null ? pacer.stats() : null;
        boolean pacerBench = pacer != null && pacer.isBenchmarkMode();
        int pacerTargetFps = pacer != null ? pacer.computeTargetFps() : 0;
        CullBridgeStats cullStats = cull != null ? cull.stats() : null;
        SectionVisBitset cullVis = cull != null ? cull.sectionVis() : null;
        AsyncOcclusionCache cullCache = cull != null ? cull.cache() : null;
        boolean cullEnabled = cull != null && cull.isEnabled();
        boolean cullShutdown = cull != null && cull.isShutdown();
        boolean cullWorkerAlive = cull != null && cull.isWorkerAlive();
        boolean cullHasSnapshot = cullVis != null && cullVis.hasSnapshot();
        int cullFrameEpoch = cullVis != null ? cullVis.frameEpoch() : 0;
        int cullWorldEditGen = cullVis != null ? cullVis.worldEditGen() : 0;
        int cullActiveEntries = cullCache != null ? cullCache.activeEntries() : 0;
        int cullCacheCapacity = cullCache != null ? cullCache.capacity() : 0;
        int cullCameraGen = cullCache != null ? cullCache.cameraGeneration() : 0;
        long cullQueueDrops = cullCache != null ? cullCache.queueDrops() : 0L;
        long cullErrors = cull != null ? cull.errorCount() : 0L;
        HudCacheStats hudStats = hudCache != null ? hudCache.stats() : null;
        HudTarget hudTarget = hudCache != null ? hudCache.target() : null;
        boolean hudEnabled = hudCache != null && hudCache.isEnabled();
        boolean hudHasFrame = hudCache != null && hudCache.hasCachedFrame();
        boolean hudDirty = hudCache != null && hudCache.isDirty();
        int hudFramesSince = hudCache != null ? hudCache.framesSinceRedraw() : 0;
        int hudMaxDim = hudCache != null ? hudCache.maxFboDim() : 0;
        boolean hudTargetValid = hudTarget != null && hudTarget.isValid();
        int hudTargetW = hudTarget != null ? hudTarget.width() : 0;
        int hudTargetH = hudTarget != null ? hudTarget.height() : 0;
        SimIoStats simIoStats = init ? VesselSimIoBridge.stats() : null;
        int simIoMcCode = init ? VesselSimIoBridge.boundMcCode() : 0;
        boolean simIoShapeBound = init && VesselSimIoBridge.isShapeBound();
        boolean simIoWorkerBound = init && VesselSimIoBridge.isIoWorkerBound();
        int simIoCachedSections = init ? VesselSimIoBridge.chunkTickSkipper().cachedSectionCount() : 0;
        boolean simIoCodecAttached = init && VesselSimIoBridge.chunkCodecBridge() != null;
        long simIoErrors = init ? VesselSimIoBridge.errorCount() : 0L;
        boolean drvPresent = driver != null;
        boolean drvEnabled = false;
        boolean drvGlAttached = false;
        int drvActiveRegions = 0;
        int drvActiveSections = 0;
        long drvVramUsed = 0L;
        long drvVramCap = 0L;
        long drvStaleUploads = 0L;
        long drvGrows = 0L;
        long drvCompactions = 0L;
        int drvSharedEboId = 0;
        int drvSharedEboCap = 0;
        boolean drvSharedEboU32 = false;
        int drvProgramId = 0;
        int drvGlslVersion = 0;
        int drvRegionsVis = 0;
        int drvRegionsCulled = 0;
        int drvSectionsVis = 0;
        int drvSectionsFrustum = 0;
        int drvSectionsCave = 0;
        int drvDrawCalls = 0;
        int drvQuadsDrawn = 0;
        boolean drvUsedMdi = false;
        boolean drvUsedMultiBv = false;
        boolean drvUsedExtProg = false;
        if (drvPresent) {
            synchronized (terrainDriverLock) {
                drvEnabled = driver.isEnabled();
                drvGlAttached = terrainGlAttached || driver.gl() != null;
                drvActiveRegions = driver.activeRegionCount();
                drvActiveSections = driver.activeSectionCount();
                drvVramUsed = driver.vramBytesUsed();
                drvVramCap = driver.vramBytesCapacity();
                drvStaleUploads = driver.staleUploadsRejected();
                drvGrows = driver.totalGrowCount();
                drvCompactions = driver.totalCompactionCount();
                drvSharedEboId = driver.sharedEboId();
                drvSharedEboCap = driver.sharedEboQuadCapacity();
                drvSharedEboU32 = driver.isSharedEboU32();
                drvProgramId = driver.builtInProgramId();
                drvGlslVersion = driver.activeGlslVersion();
                RenderStats drvStats = driver.lastStats();
                if (drvStats != null) {
                    drvRegionsVis = drvStats.regionsVisible;
                    drvRegionsCulled = drvStats.regionsCulled;
                    drvSectionsVis = drvStats.sectionsVisible;
                    drvSectionsFrustum = drvStats.sectionsFrustumCulled;
                    drvSectionsCave = drvStats.sectionsCaveCulled;
                    drvDrawCalls = drvStats.drawCalls;
                    drvQuadsDrawn = drvStats.quadsDrawn;
                    drvUsedMdi = drvStats.usedMdi;
                    drvUsedMultiBv = drvStats.usedMultiBaseVertex;
                    drvUsedExtProg = drvStats.usedExternalProgram;
                }
            }
        }
        VesselMemoryInterner.StatsSnapshot memStats = memInterner != null ? memInterner.stats() : null;
        boolean memShutdown = memInterner != null && memInterner.isShutdown();
        int memStripes = memInterner != null ? memInterner.stripeCount() : 0;
        int memMaxIds = memInterner != null ? memInterner.maxIdentifierStrings() : 0;
        BatchStats batchStats = batcher != null ? batcher.stats() : null;
        boolean batchDestroyed = batcher != null && batcher.isDestroyed();
        int batchPendingDraws = batcher != null ? batcher.pendingDrawCount() : 0;
        int batchPendingQuads = batcher != null ? batcher.pendingQuadCount() : 0;
        int batchPendingBytes = batcher != null ? batcher.pendingByteCount() : 0;
        int batchArenaCap = batcher != null ? batcher.arenaCapacityBytes() : 0;
        int batchArenaMax = batcher != null ? batcher.arenaCapBytes() : 0;
        String startupJson = timer != null ? timer.formatJson() : null;

        StringBuilder sb = new StringBuilder(4096);
        sb.append("{\"initialized\":").append(init)
            .append(",\"active_leases\":").append(leases)
            .append(",\"mc_version\":").append(ver)
            .append(",\"subsystem_count\":").append(snap.length)
            .append(",\"subsystems\":[");
        for (int i = 0; i < snap.length; i++) {
            if (i > 0) {
                sb.append(',');
            }
            HostDiagRing.appendJsonString(sb, snap[i].name);
        }
        sb.append("],\"listener_errors\":").append(errors)
            .append(",\"telemetry\":").append(telemetryJson)
            .append(",\"chunk_io\":");
        if (ioStats == null) {
            sb.append("null");
        } else {
            sb.append("{\"workers\":").append(ioWorkers)
                .append(",\"shutdown\":").append(ioShutdown)
                .append(",\"terminated\":").append(ioTerminated)
                .append(",\"in_flight\":").append(ioInFlight)
                .append(",\"queue_depth\":").append(ioStats.queueDepth())
                .append(",\"submitted\":").append(ioStats.submitted())
                .append(",\"coalesced\":").append(ioStats.coalesced())
                .append(",\"completed\":").append(ioStats.completed())
                .append(",\"cancelled\":").append(ioStats.cancelled())
                .append(",\"failed\":").append(ioStats.failed())
                .append(",\"bytes_read\":").append(ioStats.bytesRead())
                .append(",\"bytes_decompressed\":").append(ioStats.bytesDecompressed())
                .append(",\"active_codec_handles\":").append(ioCodecs)
                .append('}');
        }
        sb.append(",\"pacer\":");
        if (pacerStats == null) {
            sb.append("null");
        } else {
            sb.append("{\"benchmark_mode\":").append(pacerBench)
                .append(",\"target_fps\":").append(pacerTargetFps)
                .append(",\"frames_evaluated\":").append(pacerStats.framesEvaluated())
                .append(",\"frames_throttled\":").append(pacerStats.framesThrottled())
                .append(",\"lightmap_skips\":").append(pacerStats.lightmapSkips())
                .append(",\"lightmap_recomputes\":").append(pacerStats.lightmapRecomputes())
                .append(",\"sky_skips\":").append(pacerStats.skySkips())
                .append(",\"fog_skips\":").append(pacerStats.fogSkips())
                .append('}');
        }
        sb.append(",\"cull\":");
        if (cullStats == null) {
            sb.append("null");
        } else {
            sb.append("{\"enabled\":").append(cullEnabled)
                .append(",\"shutdown\":").append(cullShutdown)
                .append(",\"worker_alive\":").append(cullWorkerAlive)
                .append(",\"has_snapshot\":").append(cullHasSnapshot)
                .append(",\"frame_epoch\":").append(cullFrameEpoch)
                .append(",\"world_edit_gen\":").append(cullWorldEditGen)
                .append(",\"active_entries\":").append(cullActiveEntries)
                .append(",\"cache_capacity\":").append(cullCacheCapacity)
                .append(",\"camera_generation\":").append(cullCameraGen)
                .append(",\"queue_drops\":").append(cullQueueDrops)
                .append(",\"errors\":").append(cullErrors)
                .append(",\"fast_queries\":").append(cullStats.fastQueries())
                .append(",\"section_bitset_culled\":").append(cullStats.sectionBitsetCulled())
                .append(",\"dda_culled\":").append(cullStats.ddaCulled())
                .append(",\"dda_visible\":").append(cullStats.ddaVisible())
                .append(",\"cache_hits\":").append(cullStats.cacheHits())
                .append(",\"cache_misses\":").append(cullStats.cacheMisses())
                .append(",\"exempt_passes\":").append(cullStats.exemptPasses())
                .append(",\"async_jobs_run\":").append(cullStats.asyncJobsRun())
                .append(",\"rays_cast\":").append(cullStats.raysCast())
                .append('}');
        }
        sb.append(",\"hud_cache\":");
        if (hudStats == null) {
            sb.append("null");
        } else {
            sb.append("{\"enabled\":").append(hudEnabled)
                .append(",\"has_cached_frame\":").append(hudHasFrame)
                .append(",\"dirty\":").append(hudDirty)
                .append(",\"frames_since_redraw\":").append(hudFramesSince)
                .append(",\"max_fbo_dim\":").append(hudMaxDim)
                .append(",\"target_valid\":").append(hudTargetValid)
                .append(",\"target_width\":").append(hudTargetW)
                .append(",\"target_height\":").append(hudTargetH)
                .append(",\"hits\":").append(hudStats.hits())
                .append(",\"misses\":").append(hudStats.misses())
                .append(",\"bypasses\":").append(hudStats.bypasses())
                .append(",\"resizes\":").append(hudStats.resizes())
                .append(",\"invalidations\":").append(hudStats.invalidations())
                .append(",\"skipped_hidden\":").append(hudStats.skippedHidden())
                .append(",\"creates\":").append(hudStats.creates())
                .append('}');
        }
        sb.append(",\"sim_io\":");
        if (simIoStats == null) {
            sb.append("null");
        } else {
            sb.append("{\"bound_mc_code\":").append(simIoMcCode)
                .append(",\"shape_bound\":").append(simIoShapeBound)
                .append(",\"io_worker_bound\":").append(simIoWorkerBound)
                .append(",\"cached_tick_sections\":").append(simIoCachedSections)
                .append(",\"codec_bridge_attached\":").append(simIoCodecAttached)
                .append(",\"cube_collisions\":").append(simIoStats.cubeCollisions())
                .append(",\"cube_early_outs\":").append(simIoStats.cubeEarlyOuts())
                .append(",\"poi_lookups\":").append(simIoStats.poiLookups())
                .append(",\"tick_sections_skipped\":").append(simIoStats.tickSectionsSkipped())
                .append(",\"chunks_decoded\":").append(simIoStats.chunksDecoded())
                .append(",\"chunks_encoded\":").append(simIoStats.chunksEncoded())
                .append(",\"errors\":").append(simIoErrors)
                .append('}');
        }
        sb.append(",\"terrain_driver\":");
        if (!drvPresent) {
            sb.append("null");
        } else {
            sb.append("{\"enabled\":").append(drvEnabled)
                .append(",\"gl_attached\":").append(drvGlAttached)
                .append(",\"active_regions\":").append(drvActiveRegions)
                .append(",\"active_sections\":").append(drvActiveSections)
                .append(",\"vram_bytes_used\":").append(drvVramUsed)
                .append(",\"vram_bytes_capacity\":").append(drvVramCap)
                .append(",\"stale_uploads_rejected\":").append(drvStaleUploads)
                .append(",\"total_grow_count\":").append(drvGrows)
                .append(",\"total_compaction_count\":").append(drvCompactions)
                .append(",\"shared_ebo_id\":").append(drvSharedEboId)
                .append(",\"shared_ebo_quad_capacity\":").append(drvSharedEboCap)
                .append(",\"shared_ebo_u32\":").append(drvSharedEboU32)
                .append(",\"built_in_program_id\":").append(drvProgramId)
                .append(",\"active_glsl_version\":").append(drvGlslVersion)
                .append(",\"regions_visible\":").append(drvRegionsVis)
                .append(",\"regions_culled\":").append(drvRegionsCulled)
                .append(",\"sections_visible\":").append(drvSectionsVis)
                .append(",\"sections_frustum_culled\":").append(drvSectionsFrustum)
                .append(",\"sections_cave_culled\":").append(drvSectionsCave)
                .append(",\"draw_calls\":").append(drvDrawCalls)
                .append(",\"quads_drawn\":").append(drvQuadsDrawn)
                .append(",\"used_mdi\":").append(drvUsedMdi)
                .append(",\"used_multi_base_vertex\":").append(drvUsedMultiBv)
                .append(",\"used_external_program\":").append(drvUsedExtProg)
                .append('}');
        }
        sb.append(",\"mmdl2\":");
        if (!mmdl2Present) {
            sb.append("null");
        } else {
            sb.append("{\"crc32\":").append(Integer.toUnsignedLong(mmdl2Crc))
                .append(",\"bytes\":").append(mmdl2Bytes)
                .append(",\"states\":").append(mmdl2Stats != null ? mmdl2Stats.stateCount() : 0)
                .append(",\"variants\":").append(mmdl2Stats != null ? mmdl2Stats.variantCount() : 0)
                .append(",\"quads\":").append(mmdl2Stats != null ? mmdl2Stats.quadCount() : 0)
                .append(",\"biomes\":").append(mmdl2Stats != null ? mmdl2Stats.biomeCount() : 0)
                .append(",\"saved_bytes\":").append(mmdl2Stats != null ? mmdl2Stats.savedBytes() : 0L)
                .append('}');
        }
        sb.append(",\"memory_interner\":");
        if (memStats == null) {
            sb.append("null");
        } else {
            sb.append("{\"shutdown\":").append(memShutdown)
                .append(",\"stripe_count\":").append(memStripes)
                .append(",\"max_identifier_strings\":").append(memMaxIds)
                .append(",\"total_requests\":").append(memStats.totalRequests())
                .append(",\"hits\":").append(memStats.hits())
                .append(",\"misses\":").append(memStats.misses())
                .append(",\"live_entries\":").append(memStats.liveEntries())
                .append(",\"estimated_bytes_saved\":").append(memStats.estimatedBytesSaved())
                .append(",\"rejected_count\":").append(memStats.rejectedCount())
                .append('}');
        }
        sb.append(",\"immediate_batcher\":");
        if (batchStats == null) {
            sb.append("null");
        } else {
            sb.append("{\"sink_attached\":").append(batchSinkAttached)
                .append(",\"destroyed\":").append(batchDestroyed)
                .append(",\"pending_draws\":").append(batchPendingDraws)
                .append(",\"pending_quads\":").append(batchPendingQuads)
                .append(",\"pending_bytes\":").append(batchPendingBytes)
                .append(",\"arena_capacity_bytes\":").append(batchArenaCap)
                .append(",\"arena_cap_bytes\":").append(batchArenaMax)
                .append(",\"submitted_quads\":").append(batchStats.submittedQuads())
                .append(",\"submitted_draws\":").append(batchStats.submittedDraws())
                .append(",\"flushed_draws\":").append(batchStats.flushedDraws())
                .append(",\"bytes_staged\":").append(batchStats.bytesStaged())
                .append(",\"max_arena_bytes\":").append(batchStats.maxArenaBytes())
                .append(",\"overlap_flushes\":").append(batchStats.overlapFlushes())
                .append(",\"scissor_flushes\":").append(batchStats.scissorFlushes())
                .append(",\"capacity_flushes\":").append(batchStats.capacityFlushes())
                .append('}');
        }
        sb.append(",\"startup\":");
        if (startupJson == null) {
            sb.append("null");
        } else {
            sb.append(startupJson);
        }
        sb.append('}');
        return sb.toString();
    }

    /** Returns the total number of non-VM listener or shutdown failures recorded by this suite. */
    public long errorCount() {
        return errorCount.get();
    }

    /** Returns the most recent recorded non-VM failure, or {@code null}. */
    public Throwable lastError() {
        return lastError;
    }

    /** Returns the source label ({@code "<event>:<name>"}) of {@link #lastError()}, or {@code null}. */
    public String lastErrorSource() {
        return lastErrorSource;
    }

    /** Clears recorded listener failure counters and last-error fields for isolated tests. */
    public void resetErrorsForTest() {
        errorCount.set(0L);
        lastError = null;
        lastErrorSource = null;
    }

    /**
     * Shuts down this suite and clears its metadata, registered listeners, error counters,
     * {@link VesselConfigBridge}, {@link VesselPatchHooks}, {@link VesselAotRuntime},
     * {@link VesselSimIoBridge}, and {@link VesselRuntime} state for isolated tests.
     */
    public void resetForTest() {
        shutdown(DEFAULT_SHUTDOWN_TIMEOUT_MS);
        synchronized (lock) {
            this.refCount = 0;
            this.mcVersion = 0;
            this.lastAppliedSystemProperties = 0;
            this.startupTimer = null;
            this.quadInterner = null;
            this.hudGl = null;
            this.terrainGl = null;
            this.immediateBatchSink = null;
            this.renderGateAdapter = null;
            this.entityAabbReader = null;
            this.blockEntityPosReader = null;
            this.lightmapKeyProvider = null;
            clearMmdl2ExportLocked();
            this.cullSyncedToHooks = false;
            this.lastCullFrameEpoch = 0;
            this.lastCullWorldEditGen = 0;
            this.hasCullDim = false;
            this.lastCullDim = 0;
            this.subsystems.clear();
            this.subsystemSnapshot = EMPTY_SUBSYSTEMS;
        }
        GATE_SCRATCH.remove();
        VesselRuntime.registerRenderGateAdapter(null);
        resetErrorsForTest();
        VesselConfigBridge.resetForTest();
        VesselAotRuntime.onShutdown();
        VesselSimIoBridge.resetForTest();
        VesselRuntime.onShutdown();
    }

    private void clearMmdl2ExportLocked() {
        this.hasMmdl2Export = false;
        this.lastMmdl2Crc32 = 0;
        this.lastMmdl2Bytes = 0;
        this.lastMmdl2Stats = null;
    }

    private void dispatchImmediateBatchFlush(
        long renderKey,
        ByteBuffer vertices,
        int vertexCount,
        int quadCount
    ) {
        BatchFlushSink sink = this.immediateBatchSink;
        if (sink == null) {
            throw new IllegalStateException(
                "No BatchFlushSink attached to VesselSuite; call setImmediateBatchSink(...) before flushing"
            );
        }
        Thread current = Thread.currentThread();
        synchronized (batcherFlushLock) {
            activeBatcherFlushThreads.add(current);
        }
        try {
            sink.flush(renderKey, vertices, vertexCount, quadCount);
        } finally {
            synchronized (batcherFlushLock) {
                for (int i = activeBatcherFlushThreads.size() - 1; i >= 0; i--) {
                    if (activeBatcherFlushThreads.get(i) == current) {
                        activeBatcherFlushThreads.remove(i);
                        break;
                    }
                }
                batcherFlushLock.notifyAll();
            }
        }
    }

    private void enqueueDeferredBatcher(VesselImmediateBatcher batcher) {
        synchronized (batcherFlushLock) {
            for (int i = 0; i < deferredBatchers.size(); i++) {
                if (deferredBatchers.get(i) == batcher) {
                    hasDeferredBatchers = true;
                    return;
                }
            }
            deferredBatchers.add(batcher);
            hasDeferredBatchers = true;
        }
    }

    private boolean destroyBatcherOrDefer(
        VesselImmediateBatcher batcher,
        long closeStartNs,
        long timeoutMs,
        boolean recordBusy
    ) {
        if (batcher == null || batcher.isDestroyed()) {
            return true;
        }
        boolean unbounded = timeoutMs >= (Long.MAX_VALUE / 1_000_000L);
        Thread current = Thread.currentThread();
        int postFlushRetries = 0;
        while (true) {
            try {
                batcher.destroy();
                return true;
            } catch (IllegalStateException busy) {
                if (timeoutMs <= 0L) {
                    enqueueDeferredBatcher(batcher);
                    if (recordBusy) {
                        recordFailure("onShutdown", "VesselImmediateBatcher", busy);
                    }
                    return false;
                }
                boolean waited = false;
                boolean interrupted = false;
                synchronized (batcherFlushLock) {
                    boolean selfFlushing = false;
                    boolean otherFlushing = false;
                    for (int i = 0; i < activeBatcherFlushThreads.size(); i++) {
                        if (activeBatcherFlushThreads.get(i) == current) {
                            selfFlushing = true;
                        } else {
                            otherFlushing = true;
                        }
                    }
                    if (!selfFlushing && otherFlushing) {
                        long rem = unbounded ? 50L : remainingTimeoutMs(closeStartNs, timeoutMs);
                        if (rem > 0L) {
                            try {
                                batcherFlushLock.wait(Math.min(rem, 50L));
                            } catch (InterruptedException e) {
                                interrupted = true;
                            }
                            waited = true;
                            postFlushRetries = 0;
                        }
                    } else if (!selfFlushing && !otherFlushing && postFlushRetries < 10) {
                        postFlushRetries++;
                        long rem = unbounded ? 1L : remainingTimeoutMs(closeStartNs, timeoutMs);
                        if (rem > 0L) {
                            try {
                                batcherFlushLock.wait(1L);
                            } catch (InterruptedException e) {
                                interrupted = true;
                            }
                            waited = true;
                        }
                    }
                }
                if (interrupted) {
                    current.interrupt();
                }
                if (!waited) {
                    enqueueDeferredBatcher(batcher);
                    if (recordBusy) {
                        recordFailure("onShutdown", "VesselImmediateBatcher", busy);
                    }
                    return false;
                }
            }
        }
    }

    private boolean drainDeferredBatchers(long closeStartNs, long timeoutMs) {
        if (!hasDeferredBatchers) {
            return true;
        }
        List<VesselImmediateBatcher> pending;
        synchronized (batcherFlushLock) {
            if (deferredBatchers.isEmpty()) {
                hasDeferredBatchers = false;
                return true;
            }
            pending = new ArrayList<VesselImmediateBatcher>(deferredBatchers);
            deferredBatchers.clear();
            hasDeferredBatchers = false;
        }
        boolean allDestroyed = true;
        Throwable fatal = null;
        for (int i = 0; i < pending.size(); i++) {
            VesselImmediateBatcher batcher = pending.get(i);
            try {
                if (!destroyBatcherOrDefer(batcher, closeStartNs, timeoutMs, false)) {
                    allDestroyed = false;
                }
            } catch (Throwable t) {
                allDestroyed = false;
                fatal = recordShutdownFailure("VesselImmediateBatcher", fatal, t);
            }
        }
        if (fatal != null) {
            rethrowUnchecked(fatal);
        }
        return allDestroyed;
    }

    private static Throwable recordOrSuppressShutdownError(Throwable primary, Throwable next) {
        if (primary == null) {
            return next;
        }
        primary.addSuppressed(next);
        return primary;
    }

    private static void rethrowUnchecked(Throwable t) {
        if (t instanceof RuntimeException) {
            throw (RuntimeException) t;
        }
        if (t instanceof Error) {
            throw (Error) t;
        }
        throw new IllegalStateException("Unexpected checked exception during shutdown", t);
    }

    private void syncCullBitsetIfPublished(VesselCullBridge cull, boolean forceSync) {
        if (this.state != STATE_RUNNING || this.cullBridge != cull || cull.isShutdown()) {
            return;
        }
        SectionVisBitset vis = cull.sectionVis();
        if (!vis.hasSnapshot()) {
            if (!this.cullSyncedToHooks) {
                return;
            }
            synchronized (cullSyncLock) {
                if (this.state != STATE_RUNNING || this.cullBridge != cull || cull.isShutdown()) {
                    return;
                }
                if (!vis.hasSnapshot() && this.cullSyncedToHooks) {
                    this.cullSyncedToHooks = false;
                    cull.syncToPatchHooks();
                }
            }
            return;
        }
        int epoch = vis.frameEpoch();
        int editGen = vis.worldEditGen();
        boolean unversioned = (epoch == 0 && editGen == 0);
        if (!forceSync
            && !unversioned
            && this.cullSyncedToHooks
            && this.lastCullFrameEpoch == epoch
            && this.lastCullWorldEditGen == editGen
            && VesselPatchHooks.hasVisibleSectionGrid()) {
            return;
        }
        synchronized (cullSyncLock) {
            if (this.state != STATE_RUNNING || this.cullBridge != cull || cull.isShutdown()) {
                return;
            }
            if (!vis.hasSnapshot()) {
                if (this.cullSyncedToHooks) {
                    this.cullSyncedToHooks = false;
                    cull.syncToPatchHooks();
                }
                return;
            }
            int curEpoch = vis.frameEpoch();
            int curEditGen = vis.worldEditGen();
            if (cull.syncToPatchHooks()) {
                this.lastCullFrameEpoch = curEpoch;
                this.lastCullWorldEditGen = curEditGen;
                this.cullSyncedToHooks = true;
            } else {
                this.cullSyncedToHooks = false;
            }
        }
    }

    private static long remainingTimeoutMs(long startNs, long totalTimeoutMs) {
        if (totalTimeoutMs <= 0L) {
            return 0L;
        }
        long elapsedNs = System.nanoTime() - startNs;
        if (elapsedNs <= 0L) {
            return totalTimeoutMs;
        }
        long elapsedMs = elapsedNs / 1_000_000L;
        return elapsedMs >= totalTimeoutMs ? 0L : totalTimeoutMs - elapsedMs;
    }

    private void rebuildSnapshotLocked() {
        int size = subsystems.size();
        if (size == 0) {
            this.subsystemSnapshot = EMPTY_SUBSYSTEMS;
            return;
        }
        RegisteredSubsystem[] next = new RegisteredSubsystem[size];
        int i = 0;
        for (Map.Entry<String, LifecycleListener> entry : subsystems.entrySet()) {
            next[i++] = new RegisteredSubsystem(entry.getKey(), entry.getValue());
        }
        this.subsystemSnapshot = next;
    }

    private void notifyConfigChanged(
        RegisteredSubsystem[] listeners,
        String key,
        String value,
        boolean benchmarkMode,
        boolean mdiTerrain,
        boolean serverAccel
    ) {
        for (int i = 0; i < listeners.length; i++) {
            RegisteredSubsystem entry = listeners[i];
            try {
                entry.listener.onConfigChanged(key, value, benchmarkMode, mdiTerrain, serverAccel);
            } catch (Throwable t) {
                recordFailure("onConfigChanged", entry.name, t);
            }
        }
    }

    private void recordFailure(String event, String target, Throwable t) {
        if (t instanceof VirtualMachineError) {
            throw (VirtualMachineError) t;
        }
        if (t instanceof ThreadDeath) {
            throw (ThreadDeath) t;
        }
        String source = event + ":" + target;
        this.lastError = t;
        this.lastErrorSource = source;
        long count = this.errorCount.incrementAndGet();
        MarrowBridge.ErrorSink sink = MarrowBridge.errorSink;
        if (sink != null) {
            try {
                sink.onHookError("VesselSuite." + source, t);
            } catch (Throwable sinkErr) {
                if (sinkErr instanceof VirtualMachineError) {
                    throw (VirtualMachineError) sinkErr;
                }
                if (sinkErr instanceof ThreadDeath) {
                    throw (ThreadDeath) sinkErr;
                }
                System.err.println(
                    "[Marrow] errorSink failed in VesselSuite." + source + ": " + sinkErr
                );
            }
        }
        if (count <= MAX_LOGGED_ERRORS) {
            System.err.println(
                "[Marrow] VesselSuite error in " + source + " (#" + count + "): " + t
            );
        } else if (count == MAX_LOGGED_ERRORS + 1L) {
            System.err.println(
                "[Marrow] further VesselSuite errors suppressed on stderr (see errorCount/errorSink)"
            );
        }
    }
}
