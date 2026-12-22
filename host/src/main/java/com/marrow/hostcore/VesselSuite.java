package com.marrow.hostcore;

import com.marrow.bridge.MarrowBridge;
import com.marrow.bridge.VesselRuntime;
import com.marrow.hostcore.VesselChunkIoPool.IoStats;
import com.marrow.hostcore.VesselCullBridge.AsyncOcclusionCache;
import com.marrow.hostcore.VesselCullBridge.CullBridgeStats;
import com.marrow.hostcore.VesselCullBridge.SectionVisBitset;
import com.marrow.hostcore.VesselDynamicFramePacer.PacerStats;
import com.marrow.hostcore.VesselHudCacheBridge.HudCacheStats;
import com.marrow.hostcore.VesselHudCacheBridge.HudGl;
import com.marrow.hostcore.VesselHudCacheBridge.HudTarget;
import com.marrow.hostcore.VesselSimIoBridge.ChunkTickSkipper;
import com.marrow.hostcore.VesselSimIoBridge.PoiLookupAdapter;
import com.marrow.hostcore.VesselSimIoBridge.SimIoStats;
import com.marrow.hostcore.VesselStartupAccel.StartupPhaseTimer;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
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
 *   <li>{@link VesselPatchHooks}, {@link VesselAotRuntime}, and {@link VesselRuntime} lifecycle
 *       hooks.</li>
 *   <li>Optional pluggable subsystems registered via {@link #registerSubsystem(String, LifecycleListener)}
 *       and {@link #setQuadInterner(VesselPatchHooks.QuadInterner)}.</li>
 * </ul>
 *
 * <p>Use {@link #getInstance()} for the shared JVM-wide suite, or construct an isolated instance
 * via {@link #VesselSuite()} or {@link #VesselSuite(int, String)}.
 *
 * <p>Lock hierarchy (strictly acyclic):
 * {@code this.lock -> VesselConfigBridge.LOCK -> VesselPatchHooks.CONFIG_LOCK -> RenderFactorCache}.
 * {@code this.cullSyncLock} is strictly disjoint from {@code this.lock} and is only acquired off
 * the steady-state fast path to serialize {@link VesselCullBridge#syncToPatchHooks()} and dimension
 * transitions against lifecycle invalidation and shutdown. Registered {@link LifecycleListener}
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
    private static final LongSupplier SYSTEM_NANO_CLOCK = new LongSupplier() {
        @Override
        public long getAsLong() {
            return System.nanoTime();
        }
    };

    private static final VesselSuite INSTANCE = new VesselSuite();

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
    private volatile VesselHudCacheBridge hudCacheBridge;
    private volatile HudGl hudGl;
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
        RegisteredSubsystem[] initialListeners = null;
        boolean initialBench = false;
        boolean initialMdi = false;
        boolean initialServerAccel = false;

        synchronized (lock) {
            if (state == STATE_CLOSING) {
                boolean interrupted = false;
                try {
                    while (state == STATE_CLOSING) {
                        if (Thread.currentThread() == closingThread) {
                            throw new IllegalStateException(
                                "Cannot initialize VesselSuite reentrantly while shutdown is in progress"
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
            if (state == STATE_RUNNING) {
                return false;
            }
            StartupPhaseTimer timer = new StartupPhaseTimer(nanoClock);
            StartupPhaseTimer.PhaseScope initScope = timer.open(PHASE_VESSEL_INIT);
            VesselChunkIoPool pool = null;
            VesselCullBridge cull = null;
            VesselHudCacheBridge hudCache = null;
            FramePacerAdapter pacerAdapter = null;
            RenderFactorCacheAdapter cacheAdapter = null;
            VesselPatchHooks.QuadInterner pendingInterner = this.quadInterner;
            boolean hooksBound = false;
            try {
                VesselDynamicFramePacer pacer = new VesselDynamicFramePacer();
                VesselDynamicFramePacer.RenderFactorCache factorCache = pacer.renderFactorCache();
                pacerAdapter = new FramePacerAdapter(pacer);
                cacheAdapter = new RenderFactorCacheAdapter(factorCache);

                VesselPatchHooks.registerFramePacer(pacerAdapter);
                VesselPatchHooks.registerRenderFactorCache(cacheAdapter);
                if (pendingInterner != null) {
                    VesselPatchHooks.registerQuadInterner(pendingInterner);
                }
                hooksBound = true;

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

                this.mcVersion = mcVersion;
                this.startupTimer = timer;
                this.framePacer = pacer;
                this.renderFactorCache = factorCache;
                this.framePacerAdapter = pacerAdapter;
                this.renderFactorCacheAdapter = cacheAdapter;
                this.chunkIoPool = pool;
                this.cullBridge = cull;
                this.hudCacheBridge = hudCache;
                this.cullSyncedToHooks = false;
                this.lastCullFrameEpoch = 0;
                this.lastCullWorldEditGen = 0;
                this.hasCullDim = false;
                this.lastCullDim = 0;
                this.lastAppliedSystemProperties = applied;
                this.state = STATE_RUNNING;

                if (this.subsystemSnapshot.length > 0) {
                    initialListeners = this.subsystemSnapshot;
                    initialBench = bench;
                    initialMdi = mdi;
                    initialServerAccel = srv;
                }
            } catch (Throwable t) {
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
                if (hooksBound) {
                    if (VesselPatchHooks.framePacer() == pacerAdapter) {
                        VesselPatchHooks.registerFramePacer(null);
                    }
                    if (VesselPatchHooks.renderFactorCache() == cacheAdapter) {
                        VesselPatchHooks.registerRenderFactorCache(null);
                    }
                    if (pendingInterner != null
                        && VesselPatchHooks.quadInterner() == pendingInterner) {
                        VesselPatchHooks.registerQuadInterner(null);
                    }
                }
                throw t;
            } finally {
                initScope.close();
            }
        }

        if (initialListeners != null) {
            notifyConfigChanged(
                initialListeners, null, null, initialBench, initialMdi, initialServerAccel
            );
        }
        return true;
    }

    /** Returns {@code true} if the suite is currently initialized and has not been shut down. */
    public boolean isInitialized() {
        return state == STATE_RUNNING;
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
     * Sets (or clears when {@code null}) the {@link VesselPatchHooks.QuadInterner} delegate.
     *
     * <p>When already initialized, binds directly into {@link VesselPatchHooks#registerQuadInterner}.
     * When called before initialization, remembers the delegate and binds it on initialize.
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
        if (timeoutMs < 0L) {
            throw new IllegalArgumentException("timeoutMs must be >= 0, got " + timeoutMs);
        }
        VesselChunkIoPool poolToClose;
        VesselCullBridge cullToClose;
        VesselHudCacheBridge hudCacheToClose;
        HudGl hudGlToRelease;
        VesselDynamicFramePacer pacerToWake;
        VesselDynamicFramePacer.RenderFactorCache cacheToInvalidate;
        RenderFactorCacheAdapter myCacheAdapter;
        RegisteredSubsystem[] snapshot;

        synchronized (lock) {
            if (state == STATE_STOPPED) {
                return true;
            }
            if (state == STATE_CLOSING) {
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

        boolean simIoStopped = true;
        boolean poolStopped = true;
        boolean cullStopped = true;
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
            try {
                boolean cacheDetached = cacheToInvalidate != null
                    && VesselPatchHooks.renderFactorCache() != myCacheAdapter;
                VesselPatchHooks.onShutdown();
                if (cacheDetached) {
                    cacheToInvalidate.invalidateAll();
                }
            } catch (Throwable t) {
                recordFailure("onShutdown", "VesselPatchHooks", t);
                try {
                    VesselAotRuntime.onShutdown();
                } catch (Throwable aotErr) {
                    recordFailure("onShutdown", "VesselAotRuntime", aotErr);
                }
            }
            try {
                VesselRuntime.onShutdown();
            } catch (Throwable t) {
                recordFailure("onShutdown", "VesselRuntime", t);
            }
        } catch (Throwable t) {
            primaryError = t;
            throw t;
        } finally {
            try {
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
            } finally {
                boolean clean = simIoStopped && poolStopped && cullStopped;
                synchronized (lock) {
                    this.lastShutdownResult = clean;
                    this.shutdownGeneration++;
                    this.closingThread = null;
                    this.state = STATE_STOPPED;
                    lock.notifyAll();
                }
            }
            if (primaryError != null) {
                rethrowUnchecked(primaryError);
            }
        }
        return simIoStopped && poolStopped && cullStopped;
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
     * stats (or {@code null}), {@link VesselSimIoBridge} stats (or {@code null}), and
     * {@link StartupPhaseTimer#formatJson()} (or {@code null}).
     */
    public String formatStatusJson() {
        boolean init;
        int ver;
        RegisteredSubsystem[] snap;
        VesselChunkIoPool pool;
        VesselDynamicFramePacer pacer;
        VesselCullBridge cull;
        VesselHudCacheBridge hudCache;
        StartupPhaseTimer timer;
        synchronized (lock) {
            init = this.state == STATE_RUNNING;
            ver = this.mcVersion;
            snap = this.subsystemSnapshot;
            pool = this.chunkIoPool;
            pacer = this.framePacer;
            cull = this.cullBridge;
            hudCache = this.hudCacheBridge;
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
        String startupJson = timer != null ? timer.formatJson() : null;

        StringBuilder sb = new StringBuilder(2048);
        sb.append("{\"initialized\":").append(init)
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
            this.mcVersion = 0;
            this.lastAppliedSystemProperties = 0;
            this.startupTimer = null;
            this.quadInterner = null;
            this.hudGl = null;
            this.cullSyncedToHooks = false;
            this.lastCullFrameEpoch = 0;
            this.lastCullWorldEditGen = 0;
            this.hasCullDim = false;
            this.lastCullDim = 0;
            this.subsystems.clear();
            this.subsystemSnapshot = EMPTY_SUBSYSTEMS;
        }
        resetErrorsForTest();
        VesselConfigBridge.resetForTest();
        VesselAotRuntime.onShutdown();
        VesselSimIoBridge.resetForTest();
        VesselRuntime.onShutdown();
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
