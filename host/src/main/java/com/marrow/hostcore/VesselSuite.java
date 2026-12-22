package com.marrow.hostcore;

import com.marrow.bridge.MarrowBridge;
import com.marrow.hostcore.VesselChunkIoPool.IoStats;
import com.marrow.hostcore.VesselDynamicFramePacer.PacerStats;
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
 *   <li>{@link VesselConfigBridge}, loading {@code -Dvessel.*} system properties and
 *       {@code MARROW_BENCH_AB} on startup and propagating live updates.</li>
 *   <li>{@link VesselPatchHooks} and {@link VesselAotRuntime} lifecycle hooks.</li>
 *   <li>Optional pluggable subsystems registered via {@link #registerSubsystem(String, LifecycleListener)}
 *       and {@link #setQuadInterner(VesselPatchHooks.QuadInterner)}.</li>
 * </ul>
 *
 * <p>Use {@link #getInstance()} for the shared JVM-wide suite, or construct an isolated instance
 * via {@link #VesselSuite()} or {@link #VesselSuite(int, String)}.
 *
 * <p>Lock hierarchy (strictly acyclic):
 * {@code this.lock -> VesselConfigBridge.LOCK -> VesselPatchHooks.CONFIG_LOCK -> RenderFactorCache}.
 * Registered {@link LifecycleListener} callbacks and {@link VesselChunkIoPool#shutdown(long)} are
 * always invoked outside {@code this.lock}. Per-frame listener fan-out reads a copy-on-write array
 * snapshot with zero locking and zero allocations.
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
    private final int chunkIoWorkerCount;
    private final String chunkIoThreadPrefix;
    private final LongSupplier nanoClock;
    private final LinkedHashMap<String, LifecycleListener> subsystems =
        new LinkedHashMap<String, LifecycleListener>();

    private volatile RegisteredSubsystem[] subsystemSnapshot = EMPTY_SUBSYSTEMS;
    private volatile boolean initialized;
    private volatile int mcVersion;
    private volatile int lastAppliedSystemProperties;
    private volatile VesselDynamicFramePacer framePacer;
    private volatile VesselDynamicFramePacer.RenderFactorCache renderFactorCache;
    private volatile FramePacerAdapter framePacerAdapter;
    private volatile RenderFactorCacheAdapter renderFactorCacheAdapter;
    private volatile VesselChunkIoPool chunkIoPool;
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
            if (initialized) {
                return false;
            }
            StartupPhaseTimer timer = new StartupPhaseTimer(nanoClock);
            StartupPhaseTimer.PhaseScope initScope = timer.open(PHASE_VESSEL_INIT);
            VesselChunkIoPool pool = null;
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
                this.lastAppliedSystemProperties = applied;
                this.initialized = true;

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
        return initialized;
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
     * Returns the active {@link VesselChunkIoPool}, starting it lazily if {@code startChunkIoPool}
     * was {@code false} during {@link #initialize(int, boolean)}.
     *
     * @throws IllegalStateException if this suite is not currently initialized
     */
    public VesselChunkIoPool ensureChunkIoPool() {
        VesselChunkIoPool existing = this.chunkIoPool;
        if (existing != null && this.initialized) {
            return existing;
        }
        synchronized (lock) {
            if (!initialized) {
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
            if (initialized) {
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
     * tracking), {@link VesselPatchHooks#beginFrame}, {@link VesselChunkIoPool#setFocusChunk}, and
     * all registered {@link LifecycleListener}s. No-op when not initialized.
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
        if (!initialized) {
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
    }

    /**
     * Broadcasts a dirty chunk-section notification to {@link VesselPatchHooks} (which forwards to
     * {@link VesselAotRuntime}) and all registered {@link LifecycleListener}s. No-op when not
     * initialized.
     */
    public void onSectionDirty(int dim, int sx, int sy, int sz) {
        if (!initialized) {
            return;
        }
        VesselPatchHooks.onSectionDirty(dim, sx, sy, sz);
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
     * {@link VesselAotRuntime}), cancels any queued read in {@link VesselChunkIoPool}, and notifies
     * all registered {@link LifecycleListener}s. No-op when not initialized.
     */
    public void onChunkUnload(int dim, int cx, int cz) {
        if (!initialized) {
            return;
        }
        VesselPatchHooks.onChunkUnload(dim, cx, cz);
        VesselChunkIoPool pool = this.chunkIoPool;
        if (pool != null) {
            pool.cancel(dim, cx, cz);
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
     * {@link VesselChunkIoPool}, and all registered {@link LifecycleListener}s. No-op when not
     * initialized.
     */
    public void onWorldUnload(int dim) {
        if (!initialized) {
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
     * {@link VesselDynamicFramePacer.RenderFactorCache} (if detached from hooks), and all
     * registered {@link LifecycleListener}s. No-op when not initialized.
     */
    public void onResourceReload() {
        if (!initialized) {
            return;
        }
        RenderFactorCacheAdapter myAdapter = this.renderFactorCacheAdapter;
        VesselDynamicFramePacer.RenderFactorCache rawCache = this.renderFactorCache;
        boolean cacheDetached = rawCache != null && VesselPatchHooks.renderFactorCache() != myAdapter;
        VesselPatchHooks.onResourceReload();
        if (cacheDetached) {
            rawCache.onResourceReload();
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
     * Shuts down this suite and joins any running {@link VesselChunkIoPool} worker threads up to
     * {@code timeoutMs}. Idempotent and thread-safe.
     *
     * <p>Registered listeners are notified in reverse registration order outside {@code this.lock}.
     * Non-VM failures in one listener are recorded and never prevent notifying sibling listeners,
     * shutting down {@link VesselPatchHooks} and {@link VesselAotRuntime}, or terminating
     * {@link VesselChunkIoPool}.
     *
     * @param timeoutMs maximum time in milliseconds to wait for chunk I/O worker threads ({@code >= 0})
     * @return {@code true} if no chunk I/O pool was running or all worker threads terminated cleanly
     */
    public boolean shutdown(long timeoutMs) {
        if (timeoutMs < 0L) {
            throw new IllegalArgumentException("timeoutMs must be >= 0, got " + timeoutMs);
        }
        VesselChunkIoPool poolToClose;
        VesselDynamicFramePacer pacerToWake;
        VesselDynamicFramePacer.RenderFactorCache cacheToInvalidate;
        RenderFactorCacheAdapter myCacheAdapter;
        RegisteredSubsystem[] snapshot;

        synchronized (lock) {
            if (!initialized) {
                return true;
            }
            initialized = false;
            poolToClose = this.chunkIoPool;
            this.chunkIoPool = null;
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

        boolean poolStopped = true;
        try {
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
        } finally {
            if (poolToClose != null) {
                poolStopped = poolToClose.shutdown(timeoutMs);
            }
        }
        return poolStopped;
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
     * {@code null}), and {@link StartupPhaseTimer#formatJson()} (or {@code null}).
     */
    public String formatStatusJson() {
        boolean init;
        int ver;
        RegisteredSubsystem[] snap;
        VesselChunkIoPool pool;
        VesselDynamicFramePacer pacer;
        StartupPhaseTimer timer;
        synchronized (lock) {
            init = this.initialized;
            ver = this.mcVersion;
            snap = this.subsystemSnapshot;
            pool = this.chunkIoPool;
            pacer = this.framePacer;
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
        String startupJson = timer != null ? timer.formatJson() : null;

        StringBuilder sb = new StringBuilder(1024);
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
     * {@link VesselConfigBridge}, {@link VesselPatchHooks}, and {@link VesselAotRuntime} state
     * for isolated tests.
     */
    public void resetForTest() {
        shutdown(DEFAULT_SHUTDOWN_TIMEOUT_MS);
        synchronized (lock) {
            this.mcVersion = 0;
            this.lastAppliedSystemProperties = 0;
            this.startupTimer = null;
            this.quadInterner = null;
            this.subsystems.clear();
            this.subsystemSnapshot = EMPTY_SUBSYSTEMS;
        }
        resetErrorsForTest();
        VesselConfigBridge.resetForTest();
        VesselAotRuntime.onShutdown();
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
