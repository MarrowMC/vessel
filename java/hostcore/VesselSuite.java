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
import com.marrow.hostcore.VesselLightEngine.LevelLightEngineBridge;
import com.marrow.hostcore.VesselLightEngine.LightStats;
import com.marrow.hostcore.VesselMmdl2Exporter.ExportResult;
import com.marrow.hostcore.VesselMmdl2Exporter.ExportStats;
import com.marrow.hostcore.VesselServerAccel.RecipeLookupCache;
import com.marrow.hostcore.VesselServerAccel.ServerAccelStats;
import com.marrow.hostcore.VesselServerAccel.ServerTickBridge;
import com.marrow.hostcore.VesselMmdl2Exporter.ModelExportSource;
import com.marrow.hostcore.VesselSimIoBridge.ChunkTickSkipper;
import com.marrow.hostcore.VesselSimIoBridge.PoiLookupAdapter;
import com.marrow.hostcore.VesselSimIoBridge.SimIoStats;
import com.marrow.hostcore.VesselStartupAccel.StartupPhaseTimer;
import java.lang.ref.WeakReference;
import java.nio.ByteBuffer;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Consumer;
import java.util.function.IntFunction;
import java.util.function.LongSupplier;
import java.util.function.Supplier;
import java.util.function.ToLongFunction;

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
 *   <li>{@link VesselLightEngine} ({@code "light-engine"}), created for the default dimension
 *       ({@code 0}) on {@link #initialize(int, boolean)} via
 *       {@link VesselLightEngine#forVersion(int)} and exposed via {@link #lightEngine()}, with
 *       lazily created per-dimension instances exposed via {@link #lightEngine(int)} so distinct
 *       dimensions never share internal skylight heightmap entries; chunk and world unloads route
 *       strictly to the matching dimension, and all instances are released on shutdown.</li>
 *   <li>{@link VesselServerAccel} ({@code "server-accel"}), created when
 *       {@link VesselConfigBridge#isServerAccelEnabled()} is {@code true} (at initialization or on a
 *       subsequent {@link #applyConfig(String, String)} toggle), exposed via {@link #serverAccel()}
 *       only while running and enabled, notified on section dirty, chunk unload, world unload,
 *       resource reload, and datapack reload, and shut down on suite shutdown.</li>
 *   <li>{@link VesselPatchHooks}, {@link VesselAotRuntime}, and {@link VesselRuntime} lifecycle
 *       hooks, including fault-isolated {@link VesselRuntime.RenderGateAdapter} and
 *       {@link VesselRuntime.HotLoopGateAdapter} instances registered during initialization and
 *       cleared during {@code STATE_CLOSING} shutdown, startup rollback, and
 *       {@link #resetForTest()}.</li>
 *   <li>Optional pluggable subsystems registered via {@link #registerSubsystem(String, LifecycleListener)}
 *       and {@link #setQuadInterner(VesselPatchHooks.QuadInterner)}.</li>
 * </ul>
 *
 * <p>Use {@link #getInstance()} for the shared JVM-wide suite, or construct an isolated instance
 * via {@link #VesselSuite()} or {@link #VesselSuite(int, String)}.
 *
 * <p>Lock hierarchy (strictly acyclic):
 * {@code this.terrainDriverLock -> this.lock -> VesselConfigBridge.LOCK -> VesselPatchHooks.CONFIG_LOCK}
 * and {@code this.lock -> LevelLightEngineBridge.pendingLock} (via
 * {@code LevelLightEngineBridge.onWorldUnloadIfEngine(VesselLightEngine)}, which is an atomic leaf
 * engine-check and queue-clear with no callbacks or nested locks). {@link VesselLightEngine#onWorldUnload()} and
 * {@link VesselLightEngine#onShutdown()} always execute outside {@code this.lock}.
 * {@code VesselConfigBridge#applyConfig(String, String)} and
 * {@code VesselConfigBridge#applySystemProperties()} are always invoked outside {@code this.lock}
 * so custom {@link VesselPatchHooks.RenderFactorCache#invalidateAll()} delegates never run under
 * {@code this.lock} and cannot deadlock against {@code terrainDriverLock -> this.lock}.
 * {@code this.cullSyncLock}, {@code this.batcherFlushLock}, and {@code this.serverAccelSyncLock}
 * are strictly disjoint from each other and from {@code this.lock} and
 * {@code this.terrainDriverLock}. {@code this.serverAccelSyncLock} serializes
 * {@link VesselServerAccel#setEnabled(boolean)} updates outside {@code this.lock} against
 * concurrent {@link #applyConfig(String, String)} calls. The direct {@link ServerTickBridge}
 * recipe fallback also acquires {@code RecipeLookupCache.lock} strictly as a leaf lock outside
 * {@code this.lock} and {@code this.terrainDriverLock} (and never while calling
 * {@link ServerTickBridge} or {@link ServerTickKeyReader}) to verify owner-manager identity and
 * snapshot the reload generation. {@code this.terrainDriverLock} serializes
 * suite-mediated {@link VesselChunkRenderDriver} operations ({@link #withChunkRenderDriver(Consumer)}),
 * backend replacement, shutdown, and {@link #formatStatusJson()} snapshots.
 * {@code this.cullSyncLock} is only acquired off the steady-state fast path to serialize
 * {@link VesselCullBridge#syncToPatchHooks()} and dimension transitions against lifecycle
 * invalidation and shutdown. {@code this.batcherFlushLock} tracks active
 * {@link VesselImmediateBatcher} operations (mirrored by a lock-free per-thread depth counter so
 * blocking lifecycle waits reject calls from active batcher callbacks without acquiring
 * {@code batcherFlushLock} under {@code this.lock}), serializes
 * {@link VesselImmediateBatcher#destroy()}, and defers busy batcher destruction when called
 * reentrantly, with zero timeout, or while holding {@code terrainDriverLock}, without ever being
 * held while invoking a {@link BatchFlushSink} or user action. Registered {@link LifecycleListener} callbacks,
 * {@link VesselCullBridge#shutdown(long)}, and {@link VesselChunkIoPool#shutdown(long)} are always
 * invoked outside {@code this.lock}. Per-frame listener fan-out reads a copy-on-write array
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
    private static final Lease NEWLY_INITIALIZED_SENTINEL = new Lease(null, -1L, true);
    private static final Lease ALREADY_INITIALIZED_SENTINEL = new Lease(null, -1L, false);
    private static final LongSupplier SYSTEM_NANO_CLOCK = new LongSupplier() {
        @Override
        public long getAsLong() {
            return System.nanoTime();
        }
    };
    private static final IntFunction<VesselLightEngine> DEFAULT_LIGHT_ENGINE_FACTORY =
        new IntFunction<VesselLightEngine>() {
            @Override
            public VesselLightEngine apply(int mcVersion) {
                return VesselLightEngine.forVersion(mcVersion);
            }
        };
    private static final Supplier<VesselServerAccel> DEFAULT_SERVER_ACCEL_FACTORY =
        new Supplier<VesselServerAccel>() {
            @Override
            public VesselServerAccel get() {
                return new VesselServerAccel();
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
        final HopperTickKey hopperKey = new HopperTickKey();
        final RecipeLookupKey recipeKey = new RecipeLookupKey();
        final GoalTickKey goalKey = new GoalTickKey();
        boolean inHopperFallback;
        boolean inRecipeFallback;
        boolean inGoalFallback;
    }

    private static final class ServerAccelSlot {
        final VesselServerAccel accel;
        volatile long syncedDisableGen;
        volatile long syncedConfigDisableGen;

        ServerAccelSlot(
            VesselServerAccel accel,
            long initialDisableGen,
            long initialConfigDisableGen
        ) {
            this.accel = accel;
            this.syncedDisableGen = initialDisableGen;
            this.syncedConfigDisableGen = initialConfigDisableGen;
        }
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
     * Reusable per-thread scratch container populated by {@link ServerTickKeyReader#readHopperTick}
     * for non-reentrant {@link ServerTickBridge#canSkipHopperPushItemsTick} lookups.
     *
     * <p>All fields are cleared before and after every lookup so values never leak across calls.
     */
    public static final class HopperTickKey {
        /** Dimension identifier matching {@link VesselServerAccel.HopperSleepCache}. */
        public int dim;
        /** Hopper block X coordinate. */
        public int x;
        /** Hopper block Y coordinate. */
        public int y;
        /** Hopper block Z coordinate. */
        public int z;
        /** Source container inventory revision counter. */
        public long sourceRev;
        /** Destination container inventory revision counter. */
        public long destRev;
        /** Explicit pickup entity epoch used when {@link #hasEntityEpoch} is {@code true}. */
        public long entityEpoch;
        /**
         * {@code true} to pass {@link #entityEpoch} directly instead of querying
         * {@link VesselServerAccel#entitySectionBucket()}.
         */
        public boolean hasEntityEpoch;
        /** Encoded block state matching entries recorded in {@code HopperSleepCache}. */
        public int blockState;
        /** {@code true} when the hopper is locked by redstone power. */
        public boolean redstoneLocked;
        /** Current authoritative server tick. */
        public long currentTick;

        HopperTickKey() {
        }

        /** Sets {@link #entityEpoch} and marks {@link #hasEntityEpoch} {@code true}. */
        public void setEntityEpoch(long entityEpoch) {
            this.entityEpoch = entityEpoch;
            this.hasEntityEpoch = true;
        }

        void reset() {
            this.dim = 0;
            this.x = 0;
            this.y = 0;
            this.z = 0;
            this.sourceRev = 0L;
            this.destRev = 0L;
            this.entityEpoch = 0L;
            this.hasEntityEpoch = false;
            this.blockState = 0;
            this.redstoneLocked = false;
            this.currentTick = 0L;
        }
    }

    /**
     * Reusable per-thread scratch container populated by {@link ServerTickKeyReader#readRecipeKey}
     * for non-reentrant {@link ServerTickBridge#lookupCachedRecipe} lookups.
     *
     * <p>All fields and the {@link #exactKey} array reference are cleared before and after every
     * lookup, and internal scratch buffers larger than 64 elements are released immediately so no
     * thread-local retains oversized arrays or caller-owned buffers.
     */
    public static final class RecipeLookupKey {
        private static final int DEFAULT_BUFFER_LEN = 16;
        private static final int MAX_RETAINED_BUFFER_LEN = 64;
        private static final long[] EMPTY_LONGS = new long[0];

        private long[] buffer = new long[DEFAULT_BUFFER_LEN];
        /** Numeric recipe-type identifier matching {@link RecipeLookupCache}. */
        public int recipeTypeId;
        /** Crafting grid width (must be {@code >= 0}). */
        public int width;
        /** Crafting grid height (must be {@code >= 0}). */
        public int height;
        /** Optional precomputed ingredient hash; set via {@link #setIngredientKeyHash(long)}. */
        public long ingredientKeyHash;
        /**
         * {@code true} when {@link #ingredientKeyHash} was supplied by the reader; otherwise the
         * hash is computed via {@link RecipeLookupCache#hashIngredients(long[], int, int)}.
         */
        public boolean hasIngredientKeyHash;
        /** Array holding the exact ingredient key slice (cleared in {@code finally}). */
        public long[] exactKey;
        /** Starting offset inside {@link #exactKey} (must be {@code >= 0}). */
        public int exactKeyOffset;
        /** Number of {@code long} elements in {@link #exactKey} (must be {@code >= 0}). */
        public int exactKeyLen;

        RecipeLookupKey() {
        }

        /** Sets {@link #ingredientKeyHash} and marks {@link #hasIngredientKeyHash} {@code true}. */
        public void setIngredientKeyHash(long hash) {
            this.ingredientKeyHash = hash;
            this.hasIngredientKeyHash = true;
        }

        /**
         * Returns a reusable scratch array of at least {@code minLen} elements, assigning it to
         * {@link #exactKey} with {@link #exactKeyOffset} reset to {@code 0}.
         *
         * @throws IllegalArgumentException if {@code minLen < 0}
         */
        public long[] ensureExactKeyCapacity(int minLen) {
            if (minLen < 0) {
                throw new IllegalArgumentException("minLen must be >= 0, got " + minLen);
            }
            if (buffer.length < minLen) {
                int doubled = buffer.length << 1;
                int floor = Math.max(DEFAULT_BUFFER_LEN, doubled);
                int next = Math.max(minLen, floor);
                buffer = new long[next];
            }
            this.exactKey = buffer;
            this.exactKeyOffset = 0;
            return buffer;
        }

        boolean isValid() {
            if (width < 0 || height < 0 || exactKeyLen < 0 || exactKeyOffset < 0) {
                return false;
            }
            if (exactKeyLen == 0) {
                return exactKey == null || exactKeyOffset <= exactKey.length;
            }
            return exactKey != null && exactKeyOffset <= exactKey.length - exactKeyLen;
        }

        void reset() {
            this.recipeTypeId = 0;
            this.width = 0;
            this.height = 0;
            this.ingredientKeyHash = 0L;
            this.hasIngredientKeyHash = false;
            this.exactKey = null;
            this.exactKeyOffset = 0;
            this.exactKeyLen = 0;
            if (buffer.length > MAX_RETAINED_BUFFER_LEN) {
                buffer = EMPTY_LONGS;
            }
        }
    }

    /**
     * Reusable per-thread scratch container populated by {@link ServerTickKeyReader#readGoalTick}
     * for non-reentrant {@link ServerTickBridge#shouldRunGoalTick} checks.
     *
     * <p>All fields are cleared before and after every lookup so values never leak across calls.
     */
    public static final class GoalTickKey {
        /** Entity identifier matching {@link VesselServerAccel.GoalCooldownTable}. */
        public int entityId;
        /** Goal or selector identifier matching {@link VesselServerAccel.GoalCooldownTable}. */
        public int goalOrSelectorId;
        /** Current authoritative server tick. */
        public long currentTick;

        GoalTickKey() {
        }

        void reset() {
            this.entityId = 0;
            this.goalOrSelectorId = 0;
            this.currentTick = 0L;
        }
    }

    /**
     * Optional zero-allocation reader supplying authoritative typed keys for the direct,
     * non-reentrant {@link ServerTickBridge} fallback used when {@link #hotLoopGateDelegate()} is
     * {@code null}.
     *
     * <p>Every method is a Java 8 {@code default} returning {@code false} (fail open) so adapters
     * can implement only the server-tick hooks they bind. {@code PersistentEntitySectionManager.tick}
     * is intentionally omitted because {@link ServerTickBridge} has no non-reentrant manager-level
     * skip predicate.
     */
    public interface ServerTickKeyReader {
        /**
         * Populates {@code out} for {@code HopperBlockEntity.pushItemsTick} and returns
         * {@code true}, or returns {@code false} to fail open to vanilla execution.
         */
        default boolean readHopperTick(
            Object level,
            Object pos,
            Object blockState,
            Object hopper,
            HopperTickKey out
        ) {
            return false;
        }

        /**
         * Populates {@code out} for a pure cached {@code RecipeManager.getRecipeFor} lookup and
         * returns {@code true}, or returns {@code false} to fail open to vanilla execution.
         */
        default boolean readRecipeKey(
            Object mgr,
            Object type,
            Object input,
            Object level,
            RecipeLookupKey out
        ) {
            return false;
        }

        /**
         * Populates {@code out} for a pure {@code GoalSelector.tick} cooldown check and returns
         * {@code true}, or returns {@code false} to fail open to vanilla execution.
         */
        default boolean readGoalTick(Object selector, GoalTickKey out) {
            return false;
        }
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

        /** Called when server datapacks or recipes reload. */
        default void onDatapackReload() {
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
    private final Object serverAccelSyncLock = new Object();
    private final ArrayList<VesselImmediateBatcher> activeBatcherOpBatchers =
        new ArrayList<VesselImmediateBatcher>();
    private final ArrayList<Thread> activeBatcherOpThreads = new ArrayList<Thread>();
    private final ArrayList<VesselImmediateBatcher> deferredBatchers =
        new ArrayList<VesselImmediateBatcher>();
    private final ArrayList<BatcherSinkProxy> deferredBatcherProxies =
        new ArrayList<BatcherSinkProxy>();
    private final ThreadLocal<int[]> batcherOpDepth = new ThreadLocal<int[]>();
    private volatile boolean hasDeferredBatchers;
    private final HashMap<Integer, VesselLightEngine> dimLightEngines =
        new HashMap<Integer, VesselLightEngine>();
    private volatile boolean hasExtraDimLightEngines;
    private long retiredLightBlockUpdates;
    private long retiredLightSkyUpdates;
    private long retiredLightNodesVisited;
    private long retiredLightSectionsTouched;
    private long retiredLightSkippedUniformSections;
    private final AtomicLong serverAccelDisableGen = new AtomicLong();
    private final AtomicInteger inFlightServerAccelDisables = new AtomicInteger();
    volatile Runnable beforeServerAccelSyncHookForTest;
    volatile Runnable beforeLightUnloadHookForTest;
    volatile Runnable afterLightUnloadMatchHookForTest;
    volatile Runnable afterVetoDelegateReadHookForTest;
    private final int chunkIoWorkerCount;
    private final String chunkIoThreadPrefix;
    private final LongSupplier nanoClock;
    private final IntFunction<VesselLightEngine> lightEngineFactory;
    private final Supplier<VesselServerAccel> serverAccelFactory;
    private final LinkedHashMap<String, LifecycleListener> subsystems =
        new LinkedHashMap<String, LifecycleListener>();

    private static final int STATE_STOPPED = 0;
    private static final int STATE_RUNNING = 1;
    private static final int STATE_CLOSING = 2;
    private static final int STATE_STARTING = 3;

    private volatile RegisteredSubsystem[] subsystemSnapshot = EMPTY_SUBSYSTEMS;
    private volatile int state = STATE_STOPPED;
    private int refCount = 0;
    private Thread startingThread;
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
        public boolean shouldSkipLightmapRender(Object renderState) {
            // Minecraft 26.1.2+ reuses and mutates LightmapRenderState in place (including
            // tick-driven blockFactor flicker and mutable vector fields) while inheriting
            // Object.hashCode(). Fail open unless a dedicated render-state key provider is bound.
            if (!VesselPatchHooks.ENABLED || state != STATE_RUNNING || renderState == null) {
                return false;
            }
            ToLongFunction<Object> stateProvider = lightmapRenderStateKeyProvider;
            if (stateProvider == null) {
                return false;
            }
            try {
                long key = stateProvider.applyAsLong(renderState);
                return !VesselPatchHooks.shouldRecomputeLightmap(key);
            } catch (Throwable t) {
                recordFailure("shouldSkipLightmapRender", "RenderGateAdapter", t);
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
            if (!VesselPatchHooks.ENABLED
                || state != STATE_RUNNING
                || !Double.isFinite(camX)
                || !Double.isFinite(camY)
                || !Double.isFinite(camZ)) {
                return false;
            }
            return evaluateSkipBlockEntityRender(blockEntity, "RenderGateAdapter");
        }
    }

    private final class SuiteHotLoopGateAdapter implements VesselRuntime.HotLoopGateAdapter {
        @Override
        public boolean vetoSectionCompile(Object task) {
            if (!VesselPatchHooks.ENABLED
                || state != STATE_RUNNING
                || hotLoopGateAdapter != this
                || task == null) {
                return false;
            }
            if (!VesselConfigBridge.isMdiTerrainEnabled()) {
                return false;
            }
            VesselRuntime.HotLoopGateAdapter dedicated = sectionCompileDelegate;
            boolean useDedicated = dedicated != null;
            VesselRuntime.HotLoopGateAdapter delegate = useDedicated ? dedicated : hotLoopGateDelegate;
            if (delegate == null) {
                return false;
            }
            Runnable pauseHook = afterVetoDelegateReadHookForTest;
            if (pauseHook != null) {
                pauseHook.run();
            }
            VesselChunkRenderDriver driver = chunkRenderDriver;
            if (useDedicated && driver == null) {
                // Native MDI owns terrain without allocating the Java VesselChunkRenderDriver.
                // Fail open while a shader pack owns the G-buffer or when a live bridge dispatcher
                // is mounted without a HOOK_TERRAIN_DRAW subscriber.
                if (MarrowBridge.gbufferListener != null
                    || MarrowBridge.gbufferDrawListener != null) {
                    return false;
                }
                if (MarrowBridge.dispatcher != null
                    && (MarrowBridge.activeHooksMask & HostAbi.HOOK_TERRAIN_DRAW) == 0L) {
                    return false;
                }
            } else {
                TerrainGl attached = terrainGl;
                if (attached == null || driver == null || driver.gl() != attached || !driver.isEnabled()) {
                    return false;
                }
            }
            if (state != STATE_RUNNING || hotLoopGateAdapter != this) {
                return false;
            }
            try {
                return delegate.vetoSectionCompile(task);
            } catch (Throwable t) {
                recordFailure("vetoSectionCompile", "HotLoopGateAdapter", t);
                return false;
            }
        }

        @Override
        public void onBufferSourceEndBatch(Object source) {
            if (!VesselPatchHooks.ENABLED || state != STATE_RUNNING) {
                return;
            }
            VesselRuntime.HotLoopGateAdapter delegate = hotLoopGateDelegate;
            if (delegate != null) {
                try {
                    delegate.onBufferSourceEndBatch(source);
                } catch (Throwable t) {
                    recordFailure("onBufferSourceEndBatch", "HotLoopGateAdapter", t);
                    return;
                }
            }
            if ((VesselPatchHooks.featureMask & VesselPatchHooks.MASK_IMMEDIATE_BATCH) != 0
                && immediateBatcher != null
                && immediateBatchSink != null
                && !isInBatcherOp()) {
                try {
                    flushImmediateBatcher();
                } catch (Throwable t) {
                    recordFailure("onBufferSourceEndBatch", "VesselImmediateBatcher", t);
                }
            }
        }

        @Override
        public boolean onHudRenderHead(Object gui, Object arg) {
            if (!VesselPatchHooks.ENABLED || state != STATE_RUNNING) {
                return false;
            }
            VesselRuntime.HotLoopGateAdapter delegate = hotLoopGateDelegate;
            if (delegate == null) {
                return false;
            }
            try {
                return delegate.onHudRenderHead(gui, arg);
            } catch (Throwable t) {
                recordFailure("onHudRenderHead", "HotLoopGateAdapter", t);
                return false;
            }
        }

        @Override
        public void onHudRenderTail(Object gui) {
            if (!VesselPatchHooks.ENABLED || state != STATE_RUNNING) {
                return;
            }
            VesselRuntime.HotLoopGateAdapter delegate = hotLoopGateDelegate;
            if (delegate == null) {
                return;
            }
            try {
                delegate.onHudRenderTail(gui);
            } catch (Throwable t) {
                recordFailure("onHudRenderTail", "HotLoopGateAdapter", t);
            }
        }

        @Override
        public int runLightUpdates(Object engine) {
            if (!VesselPatchHooks.ENABLED || state != STATE_RUNNING) {
                return LevelLightEngineBridge.FAIL_OPEN;
            }
            VesselRuntime.HotLoopGateAdapter delegate = hotLoopGateDelegate;
            if (delegate != null) {
                try {
                    int handled = delegate.runLightUpdates(engine);
                    if (handled >= 0) {
                        return handled;
                    }
                } catch (Throwable t) {
                    recordFailure("runLightUpdates", "HotLoopGateAdapter", t);
                    return LevelLightEngineBridge.FAIL_OPEN;
                }
            }
            LightBridgeBinding binding = lightBridgeBinding;
            if (binding != null && binding.matchesReceiver(engine)) {
                try {
                    // LevelLightEngine.checkBlock is a notification hook, so vanilla also enqueues
                    // every dirty block. Drain the bound bridge, then return FAIL_OPEN so vanilla
                    // drains its own queue until a delegate above returns >= 0 to own all work.
                    binding.bridge.runLightUpdates(engine);
                } catch (Throwable t) {
                    recordFailure("runLightUpdates", "LevelLightEngineBridge", t);
                }
            }
            return LevelLightEngineBridge.FAIL_OPEN;
        }

        @Override
        public void onCheckLightBlock(Object engine, Object pos) {
            if (!VesselPatchHooks.ENABLED || state != STATE_RUNNING) {
                return;
            }
            VesselRuntime.HotLoopGateAdapter delegate = hotLoopGateDelegate;
            if (delegate != null) {
                try {
                    delegate.onCheckLightBlock(engine, pos);
                } catch (Throwable t) {
                    recordFailure("onCheckLightBlock", "HotLoopGateAdapter", t);
                }
            }
            LightBridgeBinding binding = lightBridgeBinding;
            if (binding != null && binding.matchesReceiver(engine)) {
                try {
                    binding.bridge.checkBlock(engine, pos);
                } catch (Throwable t) {
                    recordFailure("onCheckLightBlock", "LevelLightEngineBridge", t);
                }
            }
        }

        @Override
        public boolean onHopperPushTick(Object level, Object pos, Object blockState, Object hopper) {
            if (!VesselPatchHooks.ENABLED
                || state != STATE_RUNNING
                || !VesselConfigBridge.isServerAccelEnabled()) {
                return false;
            }
            VesselRuntime.HotLoopGateAdapter delegate = hotLoopGateDelegate;
            if (delegate != null) {
                try {
                    return delegate.onHopperPushTick(level, pos, blockState, hopper);
                } catch (Throwable t) {
                    recordFailure("onHopperPushTick", "HotLoopGateAdapter", t);
                    return false;
                }
            }
            return evaluateHopperPushTickViaBridge(level, pos, blockState, hopper);
        }

        @Override
        public Object onGetRecipeFor(Object mgr, Object type, Object input, Object level) {
            if (!VesselPatchHooks.ENABLED
                || state != STATE_RUNNING
                || !VesselConfigBridge.isServerAccelEnabled()) {
                return null;
            }
            VesselRuntime.HotLoopGateAdapter delegate = hotLoopGateDelegate;
            if (delegate != null) {
                try {
                    return delegate.onGetRecipeFor(mgr, type, input, level);
                } catch (Throwable t) {
                    recordFailure("onGetRecipeFor", "HotLoopGateAdapter", t);
                    return null;
                }
            }
            return evaluateRecipeLookupViaBridge(mgr, type, input, level);
        }

        @Override
        public boolean onGoalSelectorTick(Object selector) {
            if (!VesselPatchHooks.ENABLED
                || state != STATE_RUNNING
                || !VesselConfigBridge.isServerAccelEnabled()) {
                return false;
            }
            VesselRuntime.HotLoopGateAdapter delegate = hotLoopGateDelegate;
            if (delegate != null) {
                try {
                    return delegate.onGoalSelectorTick(selector);
                } catch (Throwable t) {
                    recordFailure("onGoalSelectorTick", "HotLoopGateAdapter", t);
                    return false;
                }
            }
            return evaluateGoalSelectorTickViaBridge(selector);
        }

        @Override
        public boolean onEntitySectionTick(Object manager) {
            if (!VesselPatchHooks.ENABLED
                || state != STATE_RUNNING
                || !VesselConfigBridge.isServerAccelEnabled()) {
                return false;
            }
            VesselRuntime.HotLoopGateAdapter delegate = hotLoopGateDelegate;
            if (delegate == null) {
                // ServerTickBridge exposes no strictly safe non-reentrant skip predicate for
                // PersistentEntitySectionManager.tick(): shouldTickEntitySection only covers one
                // section (and must not suppress manager-wide load/unload work), while
                // tickEntitySectionManager invokes the vanilla handle directly and converts
                // non-Error Throwables into RESULT_FAIL_OPEN (risking double execution or
                // swallowed errors inside a HEAD_VETO hook). Fail open without a delegate.
                return false;
            }
            try {
                return delegate.onEntitySectionTick(manager);
            } catch (Throwable t) {
                recordFailure("onEntitySectionTick", "HotLoopGateAdapter", t);
                return false;
            }
        }

        @Override
        public boolean shouldSkipBlockEntityRender(Object blockEntity) {
            if (!VesselPatchHooks.ENABLED || state != STATE_RUNNING) {
                return false;
            }
            return evaluateSkipBlockEntityRender(blockEntity, "HotLoopGateAdapter");
        }
    }

    private boolean isServerTickBridgeReady(ServerTickBridge bridge, ServerAccelSlot suiteSlot) {
        if (suiteSlot != null && serverAccel() != suiteSlot.accel) {
            return false;
        }
        return bridge.isEnabled();
    }

    private boolean isSuiteServerAccelConsistent(
        ServerAccelSlot slot,
        long expectedDisableGen,
        long expectedConfigDisableGen
    ) {
        return state == STATE_RUNNING
            && this.serverAccelSlot == slot
            && VesselConfigBridge.isServerAccelEnabled()
            && inFlightServerAccelDisables.get() == 0
            && serverAccelDisableGen.get() == expectedDisableGen
            && slot.syncedDisableGen == expectedDisableGen
            && VesselConfigBridge.serverAccelDisableGeneration() == expectedConfigDisableGen
            && slot.syncedConfigDisableGen == expectedConfigDisableGen;
    }

    private boolean evaluateHopperPushTickViaBridge(
        Object level,
        Object pos,
        Object blockState,
        Object hopper
    ) {
        ServerTickBridge bridge = serverTickBridge;
        ServerTickKeyReader reader = serverTickKeyReader;
        if (bridge == null
            || reader == null
            || level == null
            || pos == null
            || blockState == null
            || hopper == null
            || bridge.isClosed()
            || !bridge.isHopperBound()) {
            return false;
        }
        ServerAccelSlot slot = this.serverAccelSlot;
        ServerAccelSlot suiteSlot = (slot != null && slot.accel == bridge.accel()) ? slot : null;
        if (!isServerTickBridgeReady(bridge, suiteSlot)) {
            return false;
        }
        long disableGen = suiteSlot != null ? serverAccelDisableGen.get() : 0L;
        long configDisableGen = suiteSlot != null
            ? VesselConfigBridge.serverAccelDisableGeneration()
            : 0L;
        if (suiteSlot != null
            && !isSuiteServerAccelConsistent(suiteSlot, disableGen, configDisableGen)) {
            return false;
        }
        GateScratch scratch = GATE_SCRATCH.get();
        if (scratch.inHopperFallback) {
            return false;
        }
        HopperTickKey key = scratch.hopperKey;
        scratch.inHopperFallback = true;
        try {
            key.reset();
            if (!reader.readHopperTick(level, pos, blockState, hopper, key)) {
                return false;
            }
            boolean skip = key.hasEntityEpoch
                ? bridge.canSkipHopperPushItemsTick(
                    key.dim, key.x, key.y, key.z,
                    key.sourceRev, key.destRev, key.entityEpoch,
                    key.blockState, key.redstoneLocked, key.currentTick
                )
                : bridge.canSkipHopperPushItemsTick(
                    key.dim, key.x, key.y, key.z,
                    key.sourceRev, key.destRev,
                    key.blockState, key.redstoneLocked, key.currentTick
                );
            if (!skip) {
                return false;
            }
            return suiteSlot == null
                || isSuiteServerAccelConsistent(suiteSlot, disableGen, configDisableGen);
        } catch (Throwable t) {
            recordFailure("onHopperPushTick", "ServerTickBridge", t);
            return false;
        } finally {
            key.reset();
            scratch.inHopperFallback = false;
        }
    }

    private Object evaluateRecipeLookupViaBridge(
        Object mgr,
        Object type,
        Object input,
        Object level
    ) {
        ServerTickBridge bridge = serverTickBridge;
        ServerTickKeyReader reader = serverTickKeyReader;
        if (bridge == null
            || reader == null
            || mgr == null
            || bridge.isClosed()
            || !bridge.isRecipeBound()) {
            return null;
        }
        ServerAccelSlot slot = this.serverAccelSlot;
        ServerAccelSlot suiteSlot = (slot != null && slot.accel == bridge.accel()) ? slot : null;
        if (!isServerTickBridgeReady(bridge, suiteSlot)) {
            return null;
        }
        long disableGen = suiteSlot != null ? serverAccelDisableGen.get() : 0L;
        long configDisableGen = suiteSlot != null
            ? VesselConfigBridge.serverAccelDisableGeneration()
            : 0L;
        if (suiteSlot != null
            && !isSuiteServerAccelConsistent(suiteSlot, disableGen, configDisableGen)) {
            return null;
        }
        RecipeLookupCache cache = bridge.accel().recipeLookupCache();
        final long genBefore;
        synchronized (cache.lock) {
            if (!cache.isEnabledUnlocked() || cache.currentOwnerManagerUnlocked() != mgr) {
                return null;
            }
            genBefore = cache.reloadGenerationUnlocked();
        }
        GateScratch scratch = GATE_SCRATCH.get();
        if (scratch.inRecipeFallback) {
            return null;
        }
        RecipeLookupKey key = scratch.recipeKey;
        scratch.inRecipeFallback = true;
        try {
            key.reset();
            if (!reader.readRecipeKey(mgr, type, input, level, key) || !key.isValid()) {
                return null;
            }
            long hash = key.hasIngredientKeyHash
                ? key.ingredientKeyHash
                : RecipeLookupCache.hashIngredients(key.exactKey, key.exactKeyOffset, key.exactKeyLen);
            Object cached = bridge.lookupCachedRecipe(
                key.recipeTypeId,
                key.width,
                key.height,
                hash,
                key.exactKey,
                key.exactKeyOffset,
                key.exactKeyLen
            );
            if (cached == null || cache.reloadGeneration() != genBefore) {
                return null;
            }
            if (suiteSlot != null
                && !isSuiteServerAccelConsistent(suiteSlot, disableGen, configDisableGen)) {
                return null;
            }
            return cached == RecipeLookupCache.NO_MATCH
                ? Optional.empty()
                : Optional.of(cached);
        } catch (Throwable t) {
            recordFailure("onGetRecipeFor", "ServerTickBridge", t);
            return null;
        } finally {
            key.reset();
            scratch.inRecipeFallback = false;
        }
    }

    private boolean evaluateGoalSelectorTickViaBridge(Object selector) {
        ServerTickBridge bridge = serverTickBridge;
        ServerTickKeyReader reader = serverTickKeyReader;
        if (bridge == null
            || reader == null
            || selector == null
            || bridge.isClosed()
            || !bridge.isGoalSelectorBound()) {
            return false;
        }
        ServerAccelSlot slot = this.serverAccelSlot;
        ServerAccelSlot suiteSlot = (slot != null && slot.accel == bridge.accel()) ? slot : null;
        if (!isServerTickBridgeReady(bridge, suiteSlot)) {
            return false;
        }
        long disableGen = suiteSlot != null ? serverAccelDisableGen.get() : 0L;
        long configDisableGen = suiteSlot != null
            ? VesselConfigBridge.serverAccelDisableGeneration()
            : 0L;
        if (suiteSlot != null
            && !isSuiteServerAccelConsistent(suiteSlot, disableGen, configDisableGen)) {
            return false;
        }
        GateScratch scratch = GATE_SCRATCH.get();
        if (scratch.inGoalFallback) {
            return false;
        }
        GoalTickKey key = scratch.goalKey;
        scratch.inGoalFallback = true;
        try {
            key.reset();
            if (!reader.readGoalTick(selector, key)) {
                return false;
            }
            if (bridge.shouldRunGoalTick(key.entityId, key.goalOrSelectorId, key.currentTick)) {
                return false;
            }
            return suiteSlot == null
                || isSuiteServerAccelConsistent(suiteSlot, disableGen, configDisableGen);
        } catch (Throwable t) {
            recordFailure("onGoalSelectorTick", "ServerTickBridge", t);
            return false;
        } finally {
            key.reset();
            scratch.inGoalFallback = false;
        }
    }

    private boolean evaluateSkipBlockEntityRender(Object blockEntity, String errorTarget) {
        if (blockEntity == null
            || (VesselPatchHooks.featureMask & VesselPatchHooks.MASK_BE_CULL) == 0) {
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
            recordFailure("shouldSkipBlockEntityRender", errorTarget, t);
            return false;
        }
    }

    private static final class LightBridgeBinding {
        final LevelLightEngineBridge bridge;
        private final WeakReference<Object> receiverRef;

        LightBridgeBinding(LevelLightEngineBridge bridge, Object vanillaLightEngine) {
            this.bridge = bridge;
            this.receiverRef = vanillaLightEngine != null
                ? new WeakReference<Object>(vanillaLightEngine)
                : null;
        }

        Object receiver() {
            return receiverRef != null ? receiverRef.get() : null;
        }

        boolean matchesReceiver(Object engine) {
            return engine != null && receiverRef != null && receiverRef.get() == engine;
        }
    }

    private volatile VesselHudCacheBridge hudCacheBridge;
    private volatile HudGl hudGl;
    private volatile VesselChunkRenderDriver chunkRenderDriver;
    private volatile TerrainGl terrainGl;
    private TerrainGl owningTerrainGl;
    private TerrainDriverSnapshot lastTerrainDriverSnapshot;
    private volatile VesselMemoryInterner memoryInterner;
    private volatile VesselImmediateBatcher immediateBatcher;
    private BatcherSinkProxy immediateBatchSinkProxy;
    private volatile VesselLightEngine lightEngine;
    private volatile ServerAccelSlot serverAccelSlot;
    private volatile BatchFlushSink immediateBatchSink;
    private volatile SuiteRenderGateAdapter renderGateAdapter;
    private volatile SuiteHotLoopGateAdapter hotLoopGateAdapter;
    private volatile VesselRuntime.HotLoopGateAdapter hotLoopGateDelegate;
    private volatile VesselRuntime.HotLoopGateAdapter sectionCompileDelegate;
    private volatile LightBridgeBinding lightBridgeBinding;
    private volatile ServerTickBridge serverTickBridge;
    private volatile ServerTickKeyReader serverTickKeyReader;
    private volatile EntityAabbReader entityAabbReader;
    private volatile BlockEntityPosReader blockEntityPosReader;
    private volatile LightmapKeyProvider lightmapKeyProvider;
    private volatile ToLongFunction<Object> lightmapRenderStateKeyProvider;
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
        this(
            chunkIoWorkerCount,
            chunkIoThreadPrefix,
            nanoClock,
            DEFAULT_LIGHT_ENGINE_FACTORY,
            DEFAULT_SERVER_ACCEL_FACTORY
        );
    }

    VesselSuite(
        int chunkIoWorkerCount,
        String chunkIoThreadPrefix,
        LongSupplier nanoClock,
        IntFunction<VesselLightEngine> lightEngineFactory,
        Supplier<VesselServerAccel> serverAccelFactory
    ) {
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
        this.lightEngineFactory = Objects.requireNonNull(lightEngineFactory, "lightEngineFactory");
        this.serverAccelFactory = Objects.requireNonNull(serverAccelFactory, "serverAccelFactory");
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
     * <p>Concurrent callers wait until initialization (including initial
     * {@link LifecycleListener#onConfigChanged} notifications) completes; reentrant calls on the
     * initializing thread throw {@link IllegalStateException}. If a failure occurs
     * mid-initialization or during initial notifications, all partially created resources, lease
     * count, and hook registrations are rolled back to stopped before waking waiters or propagating
     * the exception.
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
     * <p>If another thread is currently initializing or shutting down this suite, this call waits
     * until that transition finishes. Calling this method reentrantly from the thread executing
     * initialization or shutdown throws {@link IllegalStateException} without changing the active
     * lease count. If initialization or initial {@link LifecycleListener#onConfigChanged}
     * notification throws, partially created resources are rolled back and the active lease count
     * remains {@code 0} before waiting callers wake.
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
            drainDeferredBatchers(0L, 0L, null);
        }
        Thread current = Thread.currentThread();
        Lease result;
        VesselPatchHooks.QuadInterner pendingInterner;

        synchronized (lock) {
            awaitNotTransitioningLocked(takeLease);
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
            result = takeLease
                ? new Lease(this, this.shutdownGeneration, true)
                : NEWLY_INITIALIZED_SENTINEL;
            pendingInterner = this.quadInterner;
            this.refCount = 0;
            this.startingThread = current;
            this.state = STATE_STARTING;
        }

        StartupPhaseTimer timer;
        StartupPhaseTimer.PhaseScope initScope = null;
        boolean initScopeClosed = false;
        VesselChunkIoPool pool = null;
        VesselCullBridge cull = null;
        VesselHudCacheBridge hudCache = null;
        VesselMemoryInterner memInterner = null;
        VesselLightEngine light = null;
        VesselServerAccel srvAccel = null;
        VesselServerAccel discardedSrvAccel = null;
        FramePacerAdapter pacerAdapter = null;
        RenderFactorCacheAdapter cacheAdapter = null;
        SuiteRenderGateAdapter gateAdapter = null;
        SuiteHotLoopGateAdapter hotLoopAdapter = null;
        VesselPatchHooks.QuadInterner activeInterner = null;
        VesselDynamicFramePacer pacer = null;
        boolean hooksBound = false;
        boolean renderGateBound = false;
        boolean hotLoopGateBound = false;
        boolean publishedForStarting = false;
        boolean publishedRunning = false;
        RegisteredSubsystem[] initialListeners = null;
        boolean initialBench = false;
        boolean initialMdi = false;
        boolean initialServerAccel = false;

        try {
            timer = new StartupPhaseTimer(nanoClock);
            initScope = timer.open(PHASE_VESSEL_INIT);
            pacer = new VesselDynamicFramePacer();
            VesselDynamicFramePacer.RenderFactorCache factorCache = pacer.renderFactorCache();
            pacerAdapter = new FramePacerAdapter(pacer);
            cacheAdapter = new RenderFactorCacheAdapter(factorCache);
            memInterner = new VesselMemoryInterner();
            activeInterner = pendingInterner != null
                ? pendingInterner
                : memInterner::internQuadVertices;
            gateAdapter = new SuiteRenderGateAdapter();
            hotLoopAdapter = new SuiteHotLoopGateAdapter();

            VesselPatchHooks.registerFramePacer(pacerAdapter);
            VesselPatchHooks.registerRenderFactorCache(cacheAdapter);
            VesselPatchHooks.registerQuadInterner(activeInterner);
            hooksBound = true;

            VesselRuntime.registerRenderGateAdapter(gateAdapter);
            renderGateBound = true;
            VesselRuntime.setHotLoopGateAdapter(hotLoopAdapter);
            hotLoopGateBound = true;

            hudCache = new VesselHudCacheBridge();
            cull = new VesselCullBridge();
            light = Objects.requireNonNull(lightEngineFactory.apply(mcVersion), "lightEngine");

            if (startChunkIoPool) {
                pool = new VesselChunkIoPool(chunkIoWorkerCount, chunkIoThreadPrefix);
            }

            // Invoke outside this.lock so any custom RenderFactorCache.invalidateAll() delegate
            // cannot deadlock against terrainDriverLock -> this.lock.
            int applied = VesselConfigBridge.applySystemProperties();
            VesselConfigBridge.SettingsSnapshot cfgSnap = VesselConfigBridge.settingsSnapshot();
            boolean bench = cfgSnap.benchmarkMode();
            boolean mdi = cfgSnap.mdiTerrain();
            boolean srv = cfgSnap.serverAccel();
            pacer.setBenchmarkMode(bench);
            if (srv) {
                srvAccel = Objects.requireNonNull(serverAccelFactory.get(), "serverAccel");
            }

            // Close initScope before publishing fields so a failing clock triggers full rollback.
            initScopeClosed = true;
            initScope.close();

            while (true) {
                boolean needSrvAccel = false;
                synchronized (lock) {
                    // Re-sync config and quadInterner if updated concurrently while starting.
                    // Snapshot disable generations before settings so a concurrent direct disable
                    // can never be skipped on first reuse.
                    long suiteDisableGen = serverAccelDisableGen.get();
                    long configDisableGen = VesselConfigBridge.serverAccelDisableGeneration();
                    VesselConfigBridge.SettingsSnapshot latestCfg = VesselConfigBridge.settingsSnapshot();
                    bench = latestCfg.benchmarkMode();
                    mdi = latestCfg.mdiTerrain();
                    srv = latestCfg.serverAccel();
                    if (srv && srvAccel == null) {
                        needSrvAccel = true;
                    } else {
                        if (!srv && srvAccel != null) {
                            discardedSrvAccel = srvAccel;
                            srvAccel = null;
                        }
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
                        this.owningTerrainGl = null;
                        this.memoryInterner = memInterner;
                        this.immediateBatcher = null;
                        this.immediateBatchSinkProxy = null;
                        this.lightEngine = light;
                        this.dimLightEngines.clear();
                        this.hasExtraDimLightEngines = false;
                        this.retiredLightBlockUpdates = 0L;
                        this.retiredLightSkyUpdates = 0L;
                        this.retiredLightNodesVisited = 0L;
                        this.retiredLightSectionsTouched = 0L;
                        this.retiredLightSkippedUniformSections = 0L;
                        this.serverAccelSlot = srvAccel != null
                            ? new ServerAccelSlot(srvAccel, suiteDisableGen, configDisableGen)
                            : null;
                        srvAccel = null;
                        this.renderGateAdapter = gateAdapter;
                        this.hotLoopGateAdapter = hotLoopAdapter;
                        this.cullSyncedToHooks = false;
                        this.lastCullFrameEpoch = 0;
                        this.lastCullWorldEditGen = 0;
                        this.hasCullDim = false;
                        this.lastCullDim = 0;
                        this.lastAppliedSystemProperties = applied;
                        pacer.setBenchmarkMode(bench);
                        if (this.quadInterner != pendingInterner) {
                            VesselPatchHooks.QuadInterner nextInterner = this.quadInterner != null
                                ? this.quadInterner
                                : memInterner::internQuadVertices;
                            VesselPatchHooks.registerQuadInterner(nextInterner);
                            pendingInterner = this.quadInterner;
                        }
                        publishedForStarting = true;
                        if (this.subsystemSnapshot.length > 0) {
                            initialListeners = this.subsystemSnapshot;
                            initialBench = bench;
                            initialMdi = mdi;
                            initialServerAccel = srv;
                        } else {
                            this.refCount = 1;
                            this.startingThread = null;
                            this.state = STATE_RUNNING;
                            publishedRunning = true;
                            lock.notifyAll();
                        }
                        break;
                    }
                }
                if (needSrvAccel) {
                    srvAccel = Objects.requireNonNull(serverAccelFactory.get(), "serverAccel");
                }
            }
        } catch (Throwable t) {
            if (!publishedForStarting) {
                rollbackUnpublishedStart(
                    t,
                    pool,
                    cull,
                    hudCache,
                    memInterner,
                    light,
                    srvAccel,
                    renderGateBound,
                    hotLoopGateBound,
                    hooksBound,
                    pacerAdapter,
                    cacheAdapter,
                    activeInterner,
                    initScope,
                    initScopeClosed
                );
            } else if (!publishedRunning) {
                rollbackStartingState(t);
            }
            throw t;
        }
        if (discardedSrvAccel != null) {
            closeServerAccelSafely(discardedSrvAccel, "initialize");
        }

        if (initialListeners != null) {
            boolean started = false;
            VesselServerAccel pendingSrvAccel = null;
            VesselServerAccel retiredSrvAccel = null;
            try {
                notifyConfigChanged(
                    initialListeners, null, null, initialBench, initialMdi, initialServerAccel
                );
                while (true) {
                    boolean needSrvAccel = false;
                    synchronized (lock) {
                        long suiteDisableGen = serverAccelDisableGen.get();
                        long configDisableGen = VesselConfigBridge.serverAccelDisableGeneration();
                        VesselConfigBridge.SettingsSnapshot latestCfg = VesselConfigBridge.settingsSnapshot();
                        boolean latestSrv = latestCfg.serverAccel();
                        ServerAccelSlot existingSlot = this.serverAccelSlot;
                        if (latestSrv && existingSlot == null && pendingSrvAccel == null) {
                            needSrvAccel = true;
                        } else {
                            if (pendingSrvAccel != null) {
                                if (latestSrv && existingSlot == null) {
                                    this.serverAccelSlot = new ServerAccelSlot(
                                        pendingSrvAccel, suiteDisableGen, configDisableGen
                                    );
                                } else {
                                    retiredSrvAccel = pendingSrvAccel;
                                }
                                pendingSrvAccel = null;
                            } else if (!latestSrv && existingSlot != null) {
                                retiredSrvAccel = existingSlot.accel;
                                this.serverAccelSlot = null;
                            } else if (latestSrv && existingSlot != null) {
                                existingSlot.syncedDisableGen = suiteDisableGen;
                                existingSlot.syncedConfigDisableGen = configDisableGen;
                            }
                            pacer.setBenchmarkMode(latestCfg.benchmarkMode());
                            if (this.quadInterner != pendingInterner) {
                                VesselPatchHooks.QuadInterner nextInterner = this.quadInterner != null
                                    ? this.quadInterner
                                    : memInterner::internQuadVertices;
                                VesselPatchHooks.registerQuadInterner(nextInterner);
                            }
                            this.refCount = 1;
                            this.startingThread = null;
                            this.state = STATE_RUNNING;
                            started = true;
                            lock.notifyAll();
                            break;
                        }
                    }
                    if (needSrvAccel) {
                        pendingSrvAccel = Objects.requireNonNull(serverAccelFactory.get(), "serverAccel");
                    }
                }
            } catch (Throwable t) {
                if (pendingSrvAccel != null) {
                    try {
                        pendingSrvAccel.onShutdown();
                    } catch (Throwable closeErr) {
                        t.addSuppressed(closeErr);
                    }
                }
                if (!started) {
                    rollbackStartingState(t);
                }
                throw t;
            }
            if (retiredSrvAccel != null) {
                closeServerAccelSafely(retiredSrvAccel, "initialize");
            }
        }
        return result;
    }

    private void rollbackUnpublishedStart(
        Throwable t,
        VesselChunkIoPool pool,
        VesselCullBridge cull,
        VesselHudCacheBridge hudCache,
        VesselMemoryInterner memInterner,
        VesselLightEngine light,
        VesselServerAccel srvAccel,
        boolean renderGateBound,
        boolean hotLoopGateBound,
        boolean hooksBound,
        FramePacerAdapter pacerAdapter,
        RenderFactorCacheAdapter cacheAdapter,
        VesselPatchHooks.QuadInterner activeInterner,
        StartupPhaseTimer.PhaseScope initScope,
        boolean initScopeClosed
    ) {
        try {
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
            if (light != null) {
                try {
                    light.onShutdown();
                } catch (Throwable closeErr) {
                    t.addSuppressed(closeErr);
                }
            }
            if (srvAccel != null) {
                try {
                    srvAccel.onShutdown();
                } catch (Throwable closeErr) {
                    t.addSuppressed(closeErr);
                }
            }
            if (hotLoopGateBound) {
                try {
                    VesselRuntime.setHotLoopGateAdapter(null);
                } catch (Throwable closeErr) {
                    t.addSuppressed(closeErr);
                }
            }
            if (renderGateBound) {
                try {
                    VesselRuntime.registerRenderGateAdapter(null);
                } catch (Throwable closeErr) {
                    t.addSuppressed(closeErr);
                }
            }
            if (hooksBound) {
                try {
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
                } catch (Throwable closeErr) {
                    t.addSuppressed(closeErr);
                }
            }
            if (initScope != null && !initScopeClosed) {
                try {
                    initScope.close();
                } catch (Throwable closeErr) {
                    t.addSuppressed(closeErr);
                }
            }
        } finally {
            synchronized (lock) {
                this.refCount = 0;
                this.startingThread = null;
                this.state = STATE_STOPPED;
                lock.notifyAll();
            }
        }
    }

    private void rollbackStartingState(Throwable t) {
        try {
            shutdownInternal(DEFAULT_SHUTDOWN_TIMEOUT_MS, true, 0L, true);
        } catch (Throwable rollbackErr) {
            t.addSuppressed(rollbackErr);
        }
    }

    private void awaitNotTransitioningLocked(boolean takeLease) {
        if (state != STATE_CLOSING && state != STATE_STARTING) {
            return;
        }
        boolean interrupted = false;
        try {
            while (state == STATE_CLOSING || state == STATE_STARTING) {
                if (state == STATE_CLOSING && Thread.currentThread() == closingThread) {
                    throw new IllegalStateException(
                        takeLease
                            ? "Cannot acquire VesselSuite lease reentrantly while shutdown is in progress"
                            : "Cannot initialize VesselSuite reentrantly while shutdown is in progress"
                    );
                }
                if (state == STATE_STARTING && Thread.currentThread() == startingThread) {
                    throw new IllegalStateException(
                        takeLease
                            ? "Cannot acquire VesselSuite lease reentrantly while initialization is in progress"
                            : "Cannot initialize VesselSuite reentrantly while initialization is in progress"
                    );
                }
                if (Thread.holdsLock(terrainDriverLock)) {
                    throw new IllegalStateException(
                        takeLease
                            ? "Cannot wait for VesselSuite lifecycle transition while holding terrainDriverLock (acquire)"
                            : "Cannot wait for VesselSuite lifecycle transition while holding terrainDriverLock (initialize)"
                    );
                }
                if (isInBatcherOp()) {
                    throw new IllegalStateException(
                        takeLease
                            ? "Cannot wait for VesselSuite lifecycle transition during active batcher operation (acquire)"
                            : "Cannot wait for VesselSuite lifecycle transition during active batcher operation (initialize)"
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
     *
     * <p>{@link VesselChunkRenderDriver} is not internally synchronized. Callers that upload,
     * unload, or render concurrently with {@link #formatStatusJson()} or suite lifecycle calls
     * should run those operations through {@link #withChunkRenderDriver(Consumer)} so they
     * serialize on {@code terrainDriverLock}.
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
     * Runs {@code action} against this suite's {@link VesselChunkRenderDriver} (creating it lazily
     * without invoking OpenGL) while holding {@code terrainDriverLock} so mutations serialize
     * against {@link #formatStatusJson()}, {@link #setTerrainGl(TerrainGl)}, unloads, and shutdown.
     *
     * @param action non-null callback receiving the live driver
     * @return {@code true} if the suite was running and {@code action} executed; {@code false} when
     *     not initialized or shutting down
     */
    public boolean withChunkRenderDriver(Consumer<VesselChunkRenderDriver> action) {
        Objects.requireNonNull(action, "action");
        synchronized (terrainDriverLock) {
            VesselChunkRenderDriver driver;
            synchronized (lock) {
                if (state != STATE_RUNNING) {
                    return false;
                }
                if (this.chunkRenderDriver == null) {
                    this.chunkRenderDriver = new VesselChunkRenderDriver(this.terrainGl);
                }
                driver = this.chunkRenderDriver;
                detachMismatchedTerrainGlLocked(driver);
            }
            Throwable primary = null;
            try {
                action.accept(driver);
            } catch (Throwable t) {
                primary = t;
                rethrowUnchecked(t);
                return false;
            } finally {
                TerrainGl mismatchedOwner = null;
                synchronized (lock) {
                    if (this.chunkRenderDriver == driver) {
                        mismatchedOwner = detachMismatchedTerrainGlLocked(driver);
                    }
                }
                if (mismatchedOwner != null) {
                    IllegalStateException mismatch = new IllegalStateException(
                        "VesselChunkRenderDriver owns live GL handles on a different TerrainGl"
                            + " than the attached backend; detached mismatched backend to prevent"
                            + " cross-context rendering"
                    );
                    if (primary != null) {
                        primary.addSuppressed(mismatch);
                    } else {
                        throw mismatch;
                    }
                }
            }
            return true;
        }
    }

    /**
     * Attaches (or clears when {@code null}) the {@link TerrainGl} backend passed to the lazily
     * created {@link VesselChunkRenderDriver} and to {@link VesselChunkRenderDriver#destroy(TerrainGl)}
     * on shutdown so GPU terrain handles are released cleanly. Does not invoke any OpenGL method.
     *
     * <p>The owning backend is retained across {@code setTerrainGl(null)} detaches while the live
     * {@link VesselChunkRenderDriver} holds GPU handles. Binding a different non-null backend while
     * live handles remain throws {@link IllegalStateException} so a new context never deletes GL
     * IDs owned by the previous context. Destroy the driver on its owning context (or shut down the
     * suite) so zero live handles remain before binding another backend.
     *
     * @throws IllegalStateException if binding a different non-null backend while live terrain GL
     *     handles remain allocated
     */
    public void setTerrainGl(TerrainGl terrainGl) {
        synchronized (terrainDriverLock) {
            synchronized (lock) {
                VesselChunkRenderDriver driver = this.chunkRenderDriver;
                boolean liveHandles = driver != null && hasLiveTerrainGlHandles(driver);
                TerrainGl driverOwner = driver != null ? driver.owningGl() : null;
                TerrainGl currentOwner;
                if (driver == null || !liveHandles) {
                    currentOwner = null;
                    this.owningTerrainGl = null;
                } else if (driverOwner != null) {
                    currentOwner = driverOwner;
                } else if (this.owningTerrainGl != null) {
                    currentOwner = this.owningTerrainGl;
                } else {
                    currentOwner = this.terrainGl != null ? this.terrainGl : driver.gl();
                }
                if (liveHandles
                    && terrainGl != null
                    && (currentOwner == null || currentOwner != terrainGl)) {
                    if (currentOwner != null) {
                        this.owningTerrainGl = currentOwner;
                        if (driver.gl() != null && driver.gl() != currentOwner) {
                            this.terrainGl = null;
                            driver.setGl(null);
                        }
                    }
                    throw new IllegalStateException(
                        "Cannot replace active TerrainGl while VesselChunkRenderDriver holds live"
                            + " GL handles; destroy the driver on its owning context first"
                    );
                }
                if (liveHandles && currentOwner != null) {
                    this.owningTerrainGl = currentOwner;
                } else {
                    this.owningTerrainGl = null;
                }
                if (driver != null) {
                    driver.setGl(terrainGl);
                }
                this.terrainGl = terrainGl;
            }
        }
    }

    private TerrainGl detachMismatchedTerrainGlLocked(VesselChunkRenderDriver driver) {
        TerrainGl liveOwner = driver.owningGl();
        if (liveOwner == null) {
            if (!hasLiveTerrainGlHandles(driver)) {
                this.owningTerrainGl = null;
            }
            return null;
        }
        this.owningTerrainGl = liveOwner;
        TerrainGl attached = driver.gl();
        if ((attached != null && attached != liveOwner)
            || (this.terrainGl != null && this.terrainGl != liveOwner)) {
            if (attached != null && attached != liveOwner) {
                driver.setGl(null);
            }
            this.terrainGl = null;
            return liveOwner;
        }
        return null;
    }

    private static TerrainGl resolveTerrainCleanupGl(
        VesselChunkRenderDriver driver,
        TerrainGl savedOwner,
        TerrainGl savedGl
    ) {
        TerrainGl driverOwner = driver.owningGl();
        if (driverOwner != null) {
            return driverOwner;
        }
        return savedOwner != null ? savedOwner : savedGl;
    }

    private static boolean hasLiveTerrainGlHandles(VesselChunkRenderDriver driver) {
        return driver.owningGl() != null
            || driver.activeRegionCount() > 0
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
     * Returns the active {@link VesselLightEngine} owned by this suite for the default dimension
     * ({@code 0}), or {@code null} when stopped, starting, or shutting down. Callers operating on
     * multiple dimensions without external heightmaps should use {@link #lightEngine(int)} so each
     * dimension keeps an isolated internal heightmap cache.
     */
    public VesselLightEngine lightEngine() {
        return state == STATE_RUNNING ? lightEngine : null;
    }

    /**
     * Returns the active {@link VesselLightEngine} scoped to dimension {@code dim}, or
     * {@code null} when stopped, starting, or shutting down.
     *
     * <p>Dimension {@code 0} returns the default engine from {@link #lightEngine()}. Non-zero
     * dimensions lazily create distinct {@link VesselLightEngine} instances outside
     * {@code this.lock} so columns sharing {@code (cx, cz)} never overwrite each other's internal
     * skylight heightmap cache, and {@link #onChunkUnload(int, int, int)} and
     * {@link #onWorldUnload(int)} route strictly to the matching dimension.
     */
    public VesselLightEngine lightEngine(int dim) {
        if (state != STATE_RUNNING) {
            return null;
        }
        if (dim == 0) {
            return state == STATE_RUNNING ? lightEngine : null;
        }
        Integer key = Integer.valueOf(dim);
        int version;
        long gen;
        synchronized (lock) {
            if (state != STATE_RUNNING) {
                return null;
            }
            VesselLightEngine existing = dimLightEngines.get(key);
            if (existing != null) {
                return existing;
            }
            version = this.mcVersion;
            gen = this.shutdownGeneration;
        }
        VesselLightEngine created = Objects.requireNonNull(
            lightEngineFactory.apply(version), "lightEngine"
        );
        VesselLightEngine winner = null;
        VesselLightEngine discard = null;
        synchronized (lock) {
            if (state == STATE_RUNNING && this.shutdownGeneration == gen) {
                VesselLightEngine existing = dimLightEngines.get(key);
                if (existing != null) {
                    winner = existing;
                    discard = created;
                } else {
                    dimLightEngines.put(key, created);
                    hasExtraDimLightEngines = true;
                    winner = created;
                }
            } else {
                discard = created;
            }
        }
        if (discard != null) {
            closeLightEngineSafely(discard, "lightEngine");
        }
        return winner;
    }

    /**
     * Returns the active {@link VesselServerAccel} owned by this suite when server-side
     * acceleration is enabled, or {@code null} when stopped, starting, shutting down, or disabled.
     */
    public VesselServerAccel serverAccel() {
        if (state != STATE_RUNNING) {
            return null;
        }
        ServerAccelSlot slot = this.serverAccelSlot;
        if (slot == null) {
            return null;
        }
        if (!VesselConfigBridge.isServerAccelEnabled()) {
            if (slot.accel.isEnabled()) {
                long synced = slot.syncedDisableGen;
                serverAccelDisableGen.compareAndSet(synced, synced + 1L);
            }
            return null;
        }
        if (slot.syncedDisableGen != serverAccelDisableGen.get()
            || slot.syncedConfigDisableGen != VesselConfigBridge.serverAccelDisableGeneration()
            || inFlightServerAccelDisables.get() > 0) {
            if (Thread.holdsLock(lock) || Thread.holdsLock(terrainDriverLock)) {
                return null;
            }
            syncServerAccelEnabled(slot);
            if (state != STATE_RUNNING
                || this.serverAccelSlot != slot
                || !VesselConfigBridge.isServerAccelEnabled()) {
                return null;
            }
        }
        return slot.accel.isEnabled() ? slot.accel : null;
    }

    /**
     * Returns the {@link VesselImmediateBatcher} owned by this suite, creating it lazily on first
     * call while initialized, or {@code null} when not initialized or after shutdown. Flushes
     * dispatch to the {@link BatchFlushSink} attached via {@link #setImmediateBatchSink(BatchFlushSink)}.
     *
     * <p>{@link VesselImmediateBatcher} is not internally synchronized and releases each flushed
     * bucket after {@link BatchFlushSink#flush} returns. Callers that may race with cross-thread
     * or reentrant {@link #shutdown(long)} should execute batcher operations through
     * {@link #withImmediateBatcher(Consumer)}, {@link #flushImmediateBatcher()}, or
     * {@link #flushImmediateBatcherForKey(long)} so shutdown tracks the full outer operation and
     * any deferred destruction drains immediately on exit.
     */
    public VesselImmediateBatcher immediateBatcher() {
        if (hasDeferredBatchers) {
            drainDeferredBatchers(0L, 0L, null);
        }
        synchronized (lock) {
            return ensureImmediateBatcherLocked();
        }
    }

    /**
     * Executes {@code action} against this suite's {@link VesselImmediateBatcher} (creating it
     * lazily while running) while tracking the full outer operation under {@code batcherFlushLock}
     * (including post-sink bucket release). Concurrent shutdown waits until {@code action} exits,
     * and any batcher destruction deferred by a reentrant or timed-out shutdown drains immediately
     * when the outermost operation on this thread returns.
     *
     * @param action non-null callback receiving the active batcher
     * @return {@code true} if the suite was running and {@code action} executed; {@code false} when
     *     not initialized or shutting down
     */
    public boolean withImmediateBatcher(Consumer<VesselImmediateBatcher> action) {
        Objects.requireNonNull(action, "action");
        if (hasDeferredBatchers) {
            drainDeferredBatchers(0L, 0L, null);
        }
        VesselImmediateBatcher batcher;
        synchronized (lock) {
            batcher = ensureImmediateBatcherLocked();
        }
        if (!tryEnterBatcherOp(batcher)) {
            return false;
        }
        Throwable primary = null;
        try {
            action.accept(batcher);
            return true;
        } catch (Throwable t) {
            primary = t;
            rethrowUnchecked(t);
            return false;
        } finally {
            try {
                exitBatcherOp(batcher, null);
            } catch (Throwable exitErr) {
                if (primary != null) {
                    primary.addSuppressed(exitErr);
                } else {
                    rethrowUnchecked(exitErr);
                }
            }
        }
    }

    /**
     * Flushes all pending batches on this suite's {@link VesselImmediateBatcher} (if created) while
     * tracking the full outer operation including post-sink bucket release, draining any deferred
     * batcher destruction on exit. Does not lazily create a batcher when none exists.
     *
     * @return number of batches flushed, or {@code 0} if not initialized or no batcher exists
     */
    public int flushImmediateBatcher() {
        if (hasDeferredBatchers) {
            drainDeferredBatchers(0L, 0L, null);
        }
        VesselImmediateBatcher batcher;
        synchronized (lock) {
            batcher = state == STATE_RUNNING ? this.immediateBatcher : null;
        }
        if (!tryEnterBatcherOp(batcher)) {
            return 0;
        }
        Throwable primary = null;
        try {
            return batcher.flushAll();
        } catch (Throwable t) {
            primary = t;
            rethrowUnchecked(t);
            return 0;
        } finally {
            try {
                exitBatcherOp(batcher, null);
            } catch (Throwable exitErr) {
                if (primary != null) {
                    primary.addSuppressed(exitErr);
                } else {
                    rethrowUnchecked(exitErr);
                }
            }
        }
    }

    /**
     * Flushes the pending batch matching {@code renderKey} on this suite's
     * {@link VesselImmediateBatcher} (if created) while tracking the full outer operation including
     * post-sink bucket release, draining any deferred batcher destruction on exit. Does not lazily
     * create a batcher when none exists.
     *
     * @return {@code true} if a batch was flushed; {@code false} otherwise
     */
    public boolean flushImmediateBatcherForKey(long renderKey) {
        if (hasDeferredBatchers) {
            drainDeferredBatchers(0L, 0L, null);
        }
        VesselImmediateBatcher batcher;
        synchronized (lock) {
            batcher = state == STATE_RUNNING ? this.immediateBatcher : null;
        }
        if (!tryEnterBatcherOp(batcher)) {
            return false;
        }
        Throwable primary = null;
        try {
            return batcher.flushForKey(renderKey);
        } catch (Throwable t) {
            primary = t;
            rethrowUnchecked(t);
            return false;
        } finally {
            try {
                exitBatcherOp(batcher, null);
            } catch (Throwable exitErr) {
                if (primary != null) {
                    primary.addSuppressed(exitErr);
                } else {
                    rethrowUnchecked(exitErr);
                }
            }
        }
    }

    private VesselImmediateBatcher ensureImmediateBatcherLocked() {
        if (state != STATE_RUNNING) {
            return null;
        }
        if (this.immediateBatcher == null) {
            BatcherSinkProxy proxy = new BatcherSinkProxy(this.immediateBatchSink);
            VesselImmediateBatcher created = new VesselImmediateBatcher(proxy);
            proxy.owner = created;
            this.immediateBatcher = created;
            this.immediateBatchSinkProxy = proxy;
        }
        return this.immediateBatcher;
    }

    /**
     * Attaches (or clears when {@code null}) the {@link BatchFlushSink} that receives flushed
     * batches from {@link #immediateBatcher()}.
     */
    public void setImmediateBatchSink(BatchFlushSink sink) {
        synchronized (lock) {
            this.immediateBatchSink = sink;
            if (this.immediateBatchSinkProxy != null) {
                this.immediateBatchSinkProxy.sink = sink;
            }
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
     * Returns the active {@link VesselRuntime.HotLoopGateAdapter} registered by this suite, or
     * {@code null} when not running or after shutdown.
     */
    public VesselRuntime.HotLoopGateAdapter hotLoopGateAdapter() {
        return state == STATE_RUNNING ? hotLoopGateAdapter : null;
    }

    /**
     * Attaches (or clears when {@code null}) an optional delegate for hot-loop callbacks
     * ({@code vetoSectionCompile}, {@code onBufferSourceEndBatch}, {@code onHudRenderHead},
     * {@code onHudRenderTail}, {@code runLightUpdates}, {@code onCheckLightBlock},
     * {@code onHopperPushTick}, {@code onGetRecipeFor}, {@code onGoalSelectorTick}, and
     * {@code onEntitySectionTick}).
     *
     * <p>All callbacks fail open when {@link VesselPatchHooks#ENABLED} is {@code false} or this
     * suite is not running; {@code vetoSectionCompile} additionally requires a non-null task,
     * {@link VesselConfigBridge#isMdiTerrainEnabled()}, an attached {@link TerrainGl}, and a
     * created enabled {@link VesselChunkRenderDriver} bound to that {@link TerrainGl} (without
     * lazily allocating the driver), returning {@code false} whenever no delegate explicitly
     * accepts the task. When a dedicated {@link #sectionCompileDelegate()} is attached,
     * {@code vetoSectionCompile} routes to that slot instead of this delegate while leaving all
     * other callbacks on this slot (or their direct bridge fallbacks). Server-tick callbacks
     * additionally require {@link VesselConfigBridge#isServerAccelEnabled()}; when a delegate is
     * attached it takes strict priority over the direct {@link ServerTickBridge} fallback, and
     * {@code onEntitySectionTick} always requires a delegate. Callers that also attach a
     * {@link LevelLightEngineBridge} via
     * {@link #setLevelLightEngineBridge(LevelLightEngineBridge, Object)} should not call that same
     * bridge again from {@code onCheckLightBlock}.
     */
    public void setHotLoopGateDelegate(VesselRuntime.HotLoopGateAdapter delegate) {
        synchronized (lock) {
            this.hotLoopGateDelegate = delegate;
        }
    }

    /** Returns the currently attached hot-loop gate delegate, or {@code null}. */
    public VesselRuntime.HotLoopGateAdapter hotLoopGateDelegate() {
        return hotLoopGateDelegate;
    }

    /**
     * Attaches (or clears when {@code null}) a dedicated delegate for
     * {@link VesselRuntime.HotLoopGateAdapter#vetoSectionCompile(Object)} without occupying
     * {@link #hotLoopGateDelegate()} or displacing the direct {@link ServerTickBridge} fallback.
     *
     * <p>When non-null, {@code vetoSectionCompile} consults this delegate instead of
     * {@link #hotLoopGateDelegate()} while keeping suite running and MDI terrain preconditions
     * intact without lazily allocating {@link VesselChunkRenderDriver}. When no Java
     * {@link VesselChunkRenderDriver} has been created, native MDI ownership is permitted without
     * requiring a Java {@link TerrainGl} backend (failing open while a shader pack owns the
     * G-buffer or while a live {@link MarrowBridge#dispatcher} lacks
     * {@link HostAbi#HOOK_TERRAIN_DRAW}). Once a Java {@link VesselChunkRenderDriver} exists, it
     * must remain enabled and bound to the suite's attached {@link TerrainGl}. All other hot-loop
     * callbacks ignore this slot and continue routing through {@link #hotLoopGateDelegate()} or
     * their direct bridge fallbacks.
     *
     * <p>Cleared automatically on shutdown, published startup rollback, and {@link #resetForTest()}
     * without closing the caller-owned delegate. Attaching a non-null delegate while shutdown is in
     * progress ({@code STATE_CLOSING}) throws {@link IllegalStateException}; passing {@code null}
     * while closing clears the slot without throwing.
     *
     * @throws IllegalStateException if {@code delegate} is non-null while shutdown is in progress
     */
    public void setSectionCompileDelegate(VesselRuntime.HotLoopGateAdapter delegate) {
        synchronized (lock) {
            if (this.state == STATE_CLOSING) {
                if (delegate == null) {
                    this.sectionCompileDelegate = null;
                    return;
                }
                throw new IllegalStateException(
                    "Cannot attach sectionCompileDelegate while VesselSuite shutdown is in progress"
                );
            }
            this.sectionCompileDelegate = delegate;
        }
    }

    boolean setSectionCompileDelegateIfAbsent(
        VesselRuntime.HotLoopGateAdapter delegate,
        long expectedGeneration
    ) {
        if (delegate == null) {
            return false;
        }
        synchronized (lock) {
            if (this.state == STATE_CLOSING
                || this.shutdownGeneration != expectedGeneration
                || this.sectionCompileDelegate != null) {
                return false;
            }
            this.sectionCompileDelegate = delegate;
            return true;
        }
    }

    /** Returns the currently attached dedicated section-compile delegate, or {@code null}. */
    public VesselRuntime.HotLoopGateAdapter sectionCompileDelegate() {
        return sectionCompileDelegate;
    }

    /**
     * Attaches (or clears when {@code null}) a caller-owned {@link LevelLightEngineBridge} without
     * binding a specific vanilla {@code LevelLightEngine} receiver.
     *
     * <p>Without a bound vanilla receiver, {@link VesselRuntime.HotLoopGateAdapter#runLightUpdates}
     * and {@link VesselRuntime.HotLoopGateAdapter#onCheckLightBlock} fail open so callbacks from
     * another world or dimension cannot enter or drain this bridge's queue. Use
     * {@link #setLevelLightEngineBridge(LevelLightEngineBridge, Object)} to bind the exact vanilla
     * receiver instance by reference identity.
     *
     * <p>Callers remain responsible for attaching a {@link VesselLightEngine} and
     * {@link VesselLightEngine.SectionLightStore} and for closing the bridge after detach or
     * shutdown. When the matching dimension's engine unloads in {@link #onWorldUnload(int)}, the
     * bridge's pending queue is cleared atomically via
     * {@code LevelLightEngineBridge.onWorldUnloadIfEngine(VesselLightEngine)} while holding the
     * suite lock, before releasing it to unload or shut down the engine.
     */
    public void setLevelLightEngineBridge(LevelLightEngineBridge bridge) {
        setLevelLightEngineBridge(bridge, null);
    }

    /**
     * Attaches (or clears when {@code bridge} is {@code null}) a caller-owned
     * {@link LevelLightEngineBridge} bound strictly by reference identity to
     * {@code vanillaLightEngine}.
     *
     * <p>{@link VesselRuntime.HotLoopGateAdapter#runLightUpdates} and
     * {@link VesselRuntime.HotLoopGateAdapter#onCheckLightBlock} forward to {@code bridge} only
     * when {@code vanillaLightEngine} is non-null and identical ({@code ==}) to the callback
     * receiver; all other receivers (including {@code null} or another world's
     * {@code LevelLightEngine} of the same class) fail open without modifying {@code bridge}.
     * Because {@code LevelLightEngine.checkBlock} is a notification hook and vanilla also enqueues
     * the dirty block, {@code runLightUpdates} drains the matching {@code bridge} and still returns
     * {@link LevelLightEngineBridge#FAIL_OPEN} so vanilla drains its own queue unless a
     * {@link #hotLoopGateDelegate()} returns a non-negative count. The receiver is held via a
     * {@link WeakReference} so a retired instance is not pinned if a caller forgets to detach it.
     *
     * <p>Cleared automatically on shutdown, published startup rollback, and {@link #resetForTest()}
     * without closing the caller-owned bridge.
     */
    public void setLevelLightEngineBridge(LevelLightEngineBridge bridge, Object vanillaLightEngine) {
        LightBridgeBinding binding = bridge != null
            ? new LightBridgeBinding(bridge, vanillaLightEngine)
            : null;
        synchronized (lock) {
            this.lightBridgeBinding = binding;
        }
    }

    /** Returns the currently attached {@link LevelLightEngineBridge}, or {@code null}. */
    public LevelLightEngineBridge levelLightEngineBridge() {
        LightBridgeBinding binding = this.lightBridgeBinding;
        return binding != null ? binding.bridge : null;
    }

    /**
     * Returns the vanilla {@code LevelLightEngine} receiver currently bound to
     * {@link #levelLightEngineBridge()}, or {@code null} when unset, unbound, or collected.
     */
    public Object levelLightEngineReceiver() {
        LightBridgeBinding binding = this.lightBridgeBinding;
        return binding != null ? binding.receiver() : null;
    }

    /**
     * Attaches (or clears when {@code null}) a caller-owned {@link ServerTickBridge} for
     * version-specific hot-loop delegates to consult via {@link #serverTickBridge()} and for the
     * direct non-reentrant {@code HEAD_VETO} fallback when {@link #hotLoopGateDelegate()} is
     * {@code null} and a {@link ServerTickKeyReader} is attached.
     *
     * <p>Cleared automatically on shutdown, published startup rollback, and {@link #resetForTest()}
     * without closing the caller-owned bridge.
     */
    public void setServerTickBridge(ServerTickBridge bridge) {
        synchronized (lock) {
            this.serverTickBridge = bridge;
        }
    }

    /** Returns the currently attached {@link ServerTickBridge}, or {@code null}. */
    public ServerTickBridge serverTickBridge() {
        return serverTickBridge;
    }

    long shutdownGeneration() {
        synchronized (lock) {
            return this.shutdownGeneration;
        }
    }

    /**
     * Attaches (or clears when {@code null}) the {@link ServerTickKeyReader} used by the direct,
     * non-reentrant {@link ServerTickBridge} fallback for {@code onHopperPushTick}
     * ({@link ServerTickBridge#canSkipHopperPushItemsTick}), {@code onGetRecipeFor}
     * ({@link ServerTickBridge#lookupCachedRecipe}, scoped strictly to the cache's owning
     * {@code RecipeManager}), and {@code onGoalSelectorTick}
     * ({@link ServerTickBridge#shouldRunGoalTick}) when {@link #hotLoopGateDelegate()} is
     * {@code null}.
     *
     * <p>When unset, those callbacks fail open whenever no delegate is attached. Cleared
     * automatically on shutdown, published startup rollback, and {@link #resetForTest()}.
     */
    public void setServerTickKeyReader(ServerTickKeyReader reader) {
        synchronized (lock) {
            this.serverTickKeyReader = reader;
        }
    }

    boolean setServerTickKeyReaderIfAbsent(ServerTickKeyReader reader) {
        if (reader == null) {
            return false;
        }
        synchronized (lock) {
            if (this.state == STATE_CLOSING || this.serverTickKeyReader != null) {
                return false;
            }
            this.serverTickKeyReader = reader;
            return true;
        }
    }

    boolean setServerTickKeyReaderIfAbsent(ServerTickKeyReader reader, long expectedGeneration) {
        if (reader == null) {
            return false;
        }
        synchronized (lock) {
            if (this.state == STATE_CLOSING
                || this.shutdownGeneration != expectedGeneration
                || this.serverTickKeyReader != null) {
                return false;
            }
            this.serverTickKeyReader = reader;
            return true;
        }
    }

    /** Returns the currently attached {@link ServerTickKeyReader}, or {@code null}. */
    public ServerTickKeyReader serverTickKeyReader() {
        return serverTickKeyReader;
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

    boolean setEntityAabbReaderIfAbsent(EntityAabbReader reader) {
        if (reader == null) {
            return false;
        }
        synchronized (lock) {
            if (this.state == STATE_CLOSING || this.entityAabbReader != null) {
                return false;
            }
            this.entityAabbReader = reader;
            return true;
        }
    }

    boolean setEntityAabbReaderIfAbsent(EntityAabbReader reader, long expectedGeneration) {
        if (reader == null) {
            return false;
        }
        synchronized (lock) {
            if (this.state == STATE_CLOSING
                || this.shutdownGeneration != expectedGeneration
                || this.entityAabbReader != null) {
                return false;
            }
            this.entityAabbReader = reader;
            return true;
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

    boolean setBlockEntityPosReaderIfAbsent(BlockEntityPosReader reader) {
        if (reader == null) {
            return false;
        }
        synchronized (lock) {
            if (this.state == STATE_CLOSING || this.blockEntityPosReader != null) {
                return false;
            }
            this.blockEntityPosReader = reader;
            return true;
        }
    }

    boolean setBlockEntityPosReaderIfAbsent(BlockEntityPosReader reader, long expectedGeneration) {
        if (reader == null) {
            return false;
        }
        synchronized (lock) {
            if (this.state == STATE_CLOSING
                || this.shutdownGeneration != expectedGeneration
                || this.blockEntityPosReader != null) {
                return false;
            }
            this.blockEntityPosReader = reader;
            return true;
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
     * Attaches (or clears when {@code null}) the optional Minecraft 26.1.2+ lightmap render-state
     * key provider used by {@link VesselRuntime.RenderGateAdapter#shouldSkipLightmapRender(Object)}
     * to compute the 64-bit key passed to {@link VesselPatchHooks#shouldRecomputeLightmap(long)}.
     *
     * <p>Callers must key all actual lightmap inputs read from the render state, including fields
     * mutated in place on a reused instance such as tick-driven {@code blockFactor} and mutable
     * vector values. When unset (or when {@code renderState} is {@code null}),
     * {@code shouldSkipLightmapRender(Object)} fails open and returns {@code false} so vanilla
     * rendering always proceeds.
     */
    public void setLightmapRenderStateKeyProvider(ToLongFunction<Object> provider) {
        synchronized (lock) {
            this.lightmapRenderStateKeyProvider = provider;
        }
    }

    boolean setLightmapRenderStateKeyProviderIfAbsent(ToLongFunction<Object> provider) {
        if (provider == null) {
            return false;
        }
        synchronized (lock) {
            if (this.state == STATE_CLOSING || this.lightmapRenderStateKeyProvider != null) {
                return false;
            }
            this.lightmapRenderStateKeyProvider = provider;
            return true;
        }
    }

    boolean setLightmapRenderStateKeyProviderIfAbsent(
        ToLongFunction<Object> provider,
        long expectedGeneration
    ) {
        if (provider == null) {
            return false;
        }
        synchronized (lock) {
            if (this.state == STATE_CLOSING
                || this.shutdownGeneration != expectedGeneration
                || this.lightmapRenderStateKeyProvider != null) {
                return false;
            }
            this.lightmapRenderStateKeyProvider = provider;
            return true;
        }
    }

    /** Returns the currently attached lightmap render-state key provider, or {@code null}. */
    public ToLongFunction<Object> lightmapRenderStateKeyProvider() {
        return lightmapRenderStateKeyProvider;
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
        // Apply outside this.lock so VesselConfigBridge invokes any external
        // RenderFactorCache.invalidateAll() delegate without holding this.lock (avoiding
        // deadlock if a delegate calls setTerrainGl against terrainDriverLock -> this.lock).
        boolean disablesServerAccel = isServerAccelDisableRequest(key, value);
        if (disablesServerAccel) {
            serverAccelDisableGen.incrementAndGet();
            inFlightServerAccelDisables.incrementAndGet();
        }
        boolean accepted = false;
        try {
            accepted = VesselConfigBridge.applyConfig(key, value);
        } finally {
            if (disablesServerAccel) {
                if (accepted) {
                    serverAccelDisableGen.incrementAndGet();
                }
                inFlightServerAccelDisables.decrementAndGet();
            }
        }
        if (!accepted) {
            return false;
        }
        RegisteredSubsystem[] listeners;
        boolean bench;
        boolean mdi;
        boolean srv;
        ServerAccelSlot slotToSync = null;
        VesselServerAccel createdAccel = null;
        while (true) {
            boolean needCreate = false;
            synchronized (lock) {
                long suiteDisableGen = serverAccelDisableGen.get();
                long configDisableGen = VesselConfigBridge.serverAccelDisableGeneration();
                VesselConfigBridge.SettingsSnapshot snap = VesselConfigBridge.settingsSnapshot();
                bench = snap.benchmarkMode();
                mdi = snap.mdiTerrain();
                srv = snap.serverAccel();
                VesselDynamicFramePacer pacer = this.framePacer;
                if (pacer != null) {
                    pacer.setBenchmarkMode(bench);
                }
                if (this.state == STATE_RUNNING) {
                    if (srv && this.serverAccelSlot == null) {
                        if (createdAccel != null) {
                            ServerAccelSlot createdSlot = new ServerAccelSlot(
                                createdAccel, suiteDisableGen, configDisableGen
                            );
                            this.serverAccelSlot = createdSlot;
                            slotToSync = createdSlot;
                            createdAccel = null;
                        } else {
                            needCreate = true;
                        }
                    } else {
                        slotToSync = this.serverAccelSlot;
                    }
                }
                listeners = this.subsystemSnapshot;
            }
            if (!needCreate) {
                break;
            }
            try {
                createdAccel = Objects.requireNonNull(serverAccelFactory.get(), "serverAccel");
            } catch (Throwable t) {
                recordFailure("applyConfig", "VesselServerAccel", t);
                break;
            }
        }
        if (createdAccel != null) {
            closeServerAccelSafely(createdAccel, "applyConfig");
        }
        if (slotToSync != null) {
            try {
                Runnable hook = this.beforeServerAccelSyncHookForTest;
                if (hook != null) {
                    hook.run();
                }
                syncServerAccelEnabled(slotToSync);
            } catch (Throwable t) {
                recordFailure("applyConfig", "VesselServerAccel", t);
            }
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
            drainDeferredBatchers(0L, 0L, null);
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
        VesselServerAccel accel = currentServerAccel();
        if (accel != null) {
            try {
                accel.onSectionDirty(dim, sx, sy, sz);
            } catch (Throwable t) {
                recordFailure("onSectionDirty", "VesselServerAccel", t);
            }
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
        final long gen;
        synchronized (lock) {
            if (state != STATE_RUNNING) {
                return;
            }
            gen = this.shutdownGeneration;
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
        runBeforeLightUnloadHookForTest();
        VesselLightEngine light = findLightEngineForDim(dim, gen);
        if (light != null) {
            try {
                light.onChunkUnload(cx, cz);
            } catch (Throwable t) {
                recordFailure("onChunkUnload", "VesselLightEngine", t);
            }
        }
        VesselServerAccel accel = currentServerAccel();
        if (accel != null) {
            try {
                accel.onChunkUnload(dim, cx, cz);
            } catch (Throwable t) {
                recordFailure("onChunkUnload", "VesselServerAccel", t);
            }
        }
        if (this.chunkRenderDriver != null) {
            try {
                synchronized (terrainDriverLock) {
                    VesselChunkRenderDriver driver;
                    TerrainGl gl;
                    TerrainGl owner;
                    synchronized (lock) {
                        if (state == STATE_RUNNING && this.shutdownGeneration == gen) {
                            driver = this.chunkRenderDriver;
                            gl = this.terrainGl;
                            owner = this.owningTerrainGl;
                        } else {
                            driver = null;
                            gl = null;
                            owner = null;
                        }
                    }
                    if (driver != null) {
                        driver.onChunkUnload(dim, cx, cz, resolveTerrainCleanupGl(driver, owner, gl));
                    }
                }
            } catch (Throwable t) {
                recordFailure("onChunkUnload", "VesselChunkRenderDriver", t);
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
        final long gen;
        synchronized (lock) {
            if (state != STATE_RUNNING) {
                return;
            }
            gen = this.shutdownGeneration;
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
            try {
                synchronized (terrainDriverLock) {
                    VesselChunkRenderDriver driver;
                    TerrainGl gl;
                    TerrainGl owner;
                    synchronized (lock) {
                        if (state == STATE_RUNNING && this.shutdownGeneration == gen) {
                            driver = this.chunkRenderDriver;
                            gl = this.terrainGl;
                            owner = this.owningTerrainGl;
                        } else {
                            driver = null;
                            gl = null;
                            owner = null;
                        }
                    }
                    if (driver != null) {
                        driver.onWorldUnload(dim, resolveTerrainCleanupGl(driver, owner, gl));
                    }
                }
            } catch (Throwable t) {
                recordFailure("onWorldUnload", "VesselChunkRenderDriver", t);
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
        runBeforeLightUnloadHookForTest();
        if (dim == 0) {
            VesselLightEngine light = null;
            Throwable bridgeUnloadErr = null;
            synchronized (lock) {
                if (state == STATE_RUNNING && this.shutdownGeneration == gen) {
                    light = this.lightEngine;
                    LightBridgeBinding binding = this.lightBridgeBinding;
                    if (binding != null && light != null) {
                        bridgeUnloadErr = unloadLightBridgeLocked(binding.bridge, light);
                    }
                }
            }
            if (light != null) {
                runAfterLightUnloadMatchHookForTest();
            }
            if (bridgeUnloadErr != null) {
                recordFailure("onWorldUnload", "LevelLightEngineBridge", bridgeUnloadErr);
            }
            if (light != null) {
                try {
                    light.onWorldUnload();
                } catch (Throwable t) {
                    recordFailure("onWorldUnload", "VesselLightEngine", t);
                }
            }
        } else {
            unloadExtraDimLightEngine(dim, gen);
        }
        VesselServerAccel accel = currentServerAccel();
        if (accel != null) {
            try {
                accel.onWorldUnload(dim);
            } catch (Throwable t) {
                recordFailure("onWorldUnload", "VesselServerAccel", t);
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
        VesselServerAccel accel = currentServerAccel();
        if (accel != null) {
            try {
                accel.onResourceReload();
            } catch (Throwable t) {
                recordFailure("onResourceReload", "VesselServerAccel", t);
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
     * Broadcasts a server datapack or recipe reload to {@link VesselServerAccel} (if created) and
     * all registered {@link LifecycleListener}s. No-op when not initialized.
     */
    public void onDatapackReload() {
        if (state != STATE_RUNNING) {
            return;
        }
        VesselServerAccel accel = currentServerAccel();
        if (accel != null) {
            try {
                accel.onDatapackReload();
            } catch (Throwable t) {
                recordFailure("onDatapackReload", "VesselServerAccel", t);
            }
        }
        RegisteredSubsystem[] snap = this.subsystemSnapshot;
        for (int i = 0; i < snap.length; i++) {
            RegisteredSubsystem entry = snap[i];
            try {
                entry.listener.onDatapackReload();
            } catch (Throwable t) {
                recordFailure("onDatapackReload", entry.name, t);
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
        return shutdownInternal(timeoutMs, true, 0L, false);
    }

    private boolean releaseLease(long leaseGeneration, long timeoutMs) {
        return shutdownInternal(timeoutMs, false, leaseGeneration, false);
    }

    private boolean shutdownInternal(
        long timeoutMs,
        boolean force,
        long expectedGeneration,
        boolean allowFromStarting
    ) {
        if (timeoutMs < 0L) {
            throw new IllegalArgumentException("timeoutMs must be >= 0, got " + timeoutMs);
        }
        VesselChunkIoPool poolToClose;
        VesselCullBridge cullToClose;
        VesselHudCacheBridge hudCacheToClose;
        HudGl hudGlToRelease;
        VesselChunkRenderDriver driverToClose;
        TerrainGl savedTerrainGl;
        TerrainGl savedOwningTerrainGl;
        VesselMemoryInterner memInternerToClose;
        VesselImmediateBatcher batcherToClose;
        BatcherSinkProxy batcherProxyToClose;
        VesselLightEngine lightEngineToClose;
        VesselLightEngine[] extraLightEnginesToClose = null;
        VesselServerAccel serverAccelToClose;
        VesselDynamicFramePacer pacerToWake;
        VesselDynamicFramePacer.RenderFactorCache cacheToInvalidate;
        RenderFactorCacheAdapter myCacheAdapter;
        RegisteredSubsystem[] snapshot;
        boolean alreadyStopped = false;
        boolean waitedOnClosing = false;
        boolean waitedResult = true;
        boolean waitUnbounded = timeoutMs >= (Long.MAX_VALUE / 1_000_000L);
        long waitStartNs = (waitUnbounded || timeoutMs == 0L) ? 0L : System.nanoTime();
        long waitLimitNs = (waitUnbounded || timeoutMs == 0L) ? 0L : timeoutMs * 1_000_000L;

        synchronized (lock) {
            if (!force && state != STATE_STOPPED && this.shutdownGeneration != expectedGeneration) {
                return true;
            }
            if (state == STATE_STARTING && !allowFromStarting) {
                if (!awaitNotStartingLocked(waitUnbounded, waitStartNs, waitLimitNs, timeoutMs)) {
                    return false;
                }
            }
            if (state == STATE_STOPPED) {
                this.refCount = 0;
                alreadyStopped = true;
                poolToClose = null;
                cullToClose = null;
                hudCacheToClose = null;
                hudGlToRelease = null;
                driverToClose = null;
                savedTerrainGl = null;
                savedOwningTerrainGl = null;
                memInternerToClose = null;
                batcherToClose = null;
                batcherProxyToClose = null;
                lightEngineToClose = null;
                serverAccelToClose = null;
                cacheToInvalidate = null;
                myCacheAdapter = null;
                snapshot = EMPTY_SUBSYSTEMS;
            } else if (!force && this.shutdownGeneration != expectedGeneration) {
                return true;
            } else if (state == STATE_CLOSING) {
                long remClosingMs = waitUnbounded
                    ? timeoutMs
                    : (timeoutMs == 0L ? 0L : remainingTimeoutMs(waitStartNs, timeoutMs));
                waitedOnClosing = true;
                waitedResult = awaitClosingLocked(remClosingMs);
                poolToClose = null;
                cullToClose = null;
                hudCacheToClose = null;
                hudGlToRelease = null;
                driverToClose = null;
                savedTerrainGl = null;
                savedOwningTerrainGl = null;
                memInternerToClose = null;
                batcherToClose = null;
                batcherProxyToClose = null;
                lightEngineToClose = null;
                serverAccelToClose = null;
                cacheToInvalidate = null;
                myCacheAdapter = null;
                snapshot = EMPTY_SUBSYSTEMS;
            } else if (state == STATE_STARTING
                && (!allowFromStarting || Thread.currentThread() != startingThread)) {
                throw new IllegalStateException(
                    "Cannot shut down VesselSuite while another thread is initializing"
                );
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
                this.startingThread = null;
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
                savedTerrainGl = this.terrainGl;
                savedOwningTerrainGl = this.owningTerrainGl;
                this.terrainGl = null;
                this.owningTerrainGl = null;
                memInternerToClose = this.memoryInterner;
                this.memoryInterner = null;
                batcherToClose = this.immediateBatcher;
                this.immediateBatcher = null;
                batcherProxyToClose = this.immediateBatchSinkProxy;
                this.immediateBatchSinkProxy = null;
                lightEngineToClose = this.lightEngine;
                this.lightEngine = null;
                if (!this.dimLightEngines.isEmpty()) {
                    extraLightEnginesToClose = this.dimLightEngines.values().toArray(
                        new VesselLightEngine[this.dimLightEngines.size()]
                    );
                    this.dimLightEngines.clear();
                    this.hasExtraDimLightEngines = false;
                }
                this.retiredLightBlockUpdates = 0L;
                this.retiredLightSkyUpdates = 0L;
                this.retiredLightNodesVisited = 0L;
                this.retiredLightSectionsTouched = 0L;
                this.retiredLightSkippedUniformSections = 0L;
                ServerAccelSlot slotToClose = this.serverAccelSlot;
                this.serverAccelSlot = null;
                serverAccelToClose = slotToClose != null ? slotToClose.accel : null;
                if (batcherToClose != null) {
                    batcherToClose.cancelPendingFlushes();
                }
                this.immediateBatchSink = null;
                this.renderGateAdapter = null;
                this.hotLoopGateAdapter = null;
                this.hotLoopGateDelegate = null;
                this.sectionCompileDelegate = null;
                this.lightBridgeBinding = null;
                this.serverTickBridge = null;
                this.serverTickKeyReader = null;
                this.entityAabbReader = null;
                this.blockEntityPosReader = null;
                this.lightmapKeyProvider = null;
                this.lightmapRenderStateKeyProvider = null;
                clearMmdl2ExportLocked();
                VesselRuntime.registerRenderGateAdapter(null);
                VesselRuntime.setHotLoopGateAdapter(null);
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
            return hasDeferredBatchers ? drainDeferredBatchers(System.nanoTime(), timeoutMs, null) : true;
        }
        if (waitedOnClosing) {
            if (waitedResult && hasDeferredBatchers) {
                return drainDeferredBatchers(0L, 0L, null);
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
                try {
                    VesselRuntime.setHotLoopGateAdapter(null);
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
                            try {
                                driverToClose.destroy(
                                    resolveTerrainCleanupGl(
                                        driverToClose, savedOwningTerrainGl, savedTerrainGl
                                    )
                                );
                            } finally {
                                this.lastTerrainDriverSnapshot = null;
                            }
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
                if (lightEngineToClose != null) {
                    try {
                        lightEngineToClose.onShutdown();
                    } catch (Throwable t) {
                        primaryError = recordOrSuppressShutdownError(primaryError, t);
                    }
                }
                if (extraLightEnginesToClose != null) {
                    for (int i = 0; i < extraLightEnginesToClose.length; i++) {
                        try {
                            extraLightEnginesToClose[i].onShutdown();
                        } catch (Throwable t) {
                            primaryError = recordOrSuppressShutdownError(primaryError, t);
                        }
                    }
                }
                if (serverAccelToClose != null) {
                    try {
                        serverAccelToClose.onShutdown();
                    } catch (Throwable t) {
                        primaryError = recordOrSuppressShutdownError(primaryError, t);
                    }
                }
                if (hasDeferredBatchers) {
                    try {
                        if (!drainDeferredBatchers(closeStartNs, timeoutMs, null)) {
                            batcherStopped = false;
                        }
                    } catch (Throwable t) {
                        batcherStopped = false;
                        primaryError = recordOrSuppressShutdownError(primaryError, t);
                    }
                }
                if (batcherToClose != null) {
                    try {
                        if (!destroyBatcherOrDefer(
                            batcherToClose, batcherProxyToClose, closeStartNs, timeoutMs, true
                        )) {
                            batcherStopped = false;
                        }
                    } catch (Throwable t) {
                        batcherStopped = false;
                        primaryError = recordOrSuppressShutdownError(primaryError, t);
                    }
                } else if (batcherProxyToClose != null) {
                    batcherProxyToClose.sink = null;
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

    private boolean awaitNotStartingLocked(
        boolean unbounded,
        long startNs,
        long limitNs,
        long timeoutMs
    ) {
        if (Thread.currentThread() == startingThread) {
            throw new IllegalStateException(
                "Cannot shut down VesselSuite reentrantly while initialization is in progress"
            );
        }
        if (timeoutMs == 0L) {
            return state != STATE_STARTING;
        }
        boolean interrupted = false;
        try {
            while (state == STATE_STARTING) {
                if (Thread.holdsLock(terrainDriverLock)) {
                    throw new IllegalStateException(
                        "Cannot wait for VesselSuite initialization to finish while holding terrainDriverLock"
                    );
                }
                if (isInBatcherOp()) {
                    throw new IllegalStateException(
                        "Cannot wait for VesselSuite initialization to finish during active batcher operation"
                    );
                }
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
            return true;
        } finally {
            if (interrupted) {
                Thread.currentThread().interrupt();
            }
        }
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
                    if (Thread.holdsLock(terrainDriverLock)) {
                        throw new IllegalStateException(
                            "Cannot wait for VesselSuite shutdown to finish while holding terrainDriverLock"
                        );
                    }
                    if (isInBatcherOp()) {
                        throw new IllegalStateException(
                            "Cannot wait for VesselSuite shutdown to finish during active batcher operation"
                        );
                    }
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
                    if (Thread.holdsLock(terrainDriverLock)) {
                        throw new IllegalStateException(
                            "Cannot wait for VesselSuite shutdown to finish while holding terrainDriverLock"
                        );
                    }
                    if (isInBatcherOp()) {
                        throw new IllegalStateException(
                            "Cannot wait for VesselSuite shutdown to finish during active batcher operation"
                        );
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
     * {@link VesselImmediateBatcher} stats (or {@code null}), {@link VesselLightEngine} stats (or
     * {@code null}), {@link VesselServerAccel} stats (or {@code null}), and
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
        VesselLightEngine light;
        VesselLightEngine[] extraLights = null;
        long lightBlock = 0L;
        long lightSky = 0L;
        long lightNodes = 0L;
        long lightSections = 0L;
        long lightSkipped = 0L;
        ServerAccelSlot srvAccelSlot;
        boolean mmdl2Present;
        int mmdl2Crc;
        int mmdl2Bytes;
        ExportStats mmdl2Stats;
        StartupPhaseTimer timer;
        synchronized (lock) {
            init = this.state == STATE_RUNNING;
            leases = init ? this.refCount : 0;
            ver = this.mcVersion;
            snap = this.subsystemSnapshot;
            if (init) {
                pool = this.chunkIoPool;
                pacer = this.framePacer;
                cull = this.cullBridge;
                hudCache = this.hudCacheBridge;
                driver = this.chunkRenderDriver;
                terrainGlAttached = this.terrainGl != null;
                memInterner = this.memoryInterner;
                batcher = this.immediateBatcher;
                batchSinkAttached = this.immediateBatchSink != null;
                light = this.lightEngine;
                if (hasExtraDimLightEngines && !this.dimLightEngines.isEmpty()) {
                    extraLights = this.dimLightEngines.values().toArray(
                        new VesselLightEngine[this.dimLightEngines.size()]
                    );
                }
                lightBlock = this.retiredLightBlockUpdates;
                lightSky = this.retiredLightSkyUpdates;
                lightNodes = this.retiredLightNodesVisited;
                lightSections = this.retiredLightSectionsTouched;
                lightSkipped = this.retiredLightSkippedUniformSections;
                srvAccelSlot = this.serverAccelSlot;
                mmdl2Present = this.hasMmdl2Export;
                mmdl2Crc = this.lastMmdl2Crc32;
                mmdl2Bytes = this.lastMmdl2Bytes;
                mmdl2Stats = this.lastMmdl2Stats;
            } else {
                pool = null;
                pacer = null;
                cull = null;
                hudCache = null;
                driver = null;
                terrainGlAttached = false;
                memInterner = null;
                batcher = null;
                batchSinkAttached = false;
                light = null;
                srvAccelSlot = null;
                mmdl2Present = false;
                mmdl2Crc = 0;
                mmdl2Bytes = 0;
                mmdl2Stats = null;
            }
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
        TerrainDriverSnapshot drvSnap = driver != null
            ? readTerrainDriverSnapshot(driver, terrainGlAttached)
            : null;
        VesselMemoryInterner.StatsSnapshot memStats = memInterner != null ? memInterner.stats() : null;
        boolean memShutdown = memInterner != null && memInterner.isShutdown();
        int memStripes = memInterner != null ? memInterner.stripeCount() : 0;
        int memMaxIds = memInterner != null ? memInterner.maxIdentifierStrings() : 0;
        BatchStats batchStats = null;
        boolean batchDestroyed = false;
        int batchPendingDraws = 0;
        int batchPendingQuads = 0;
        int batchPendingBytes = 0;
        int batchArenaCap = 0;
        int batchArenaMax = 0;
        if (batcher != null) {
            synchronized (batcherFlushLock) {
                batchStats = batcher.stats();
                batchDestroyed = batcher.isDestroyed();
                batchPendingDraws = batcher.pendingDrawCount();
                batchPendingQuads = batcher.pendingQuadCount();
                batchPendingBytes = batcher.pendingByteCount();
                batchArenaCap = batcher.arenaCapacityBytes();
                batchArenaMax = batcher.arenaCapBytes();
            }
        }
        boolean hasLightStats = light != null || extraLights != null;
        if (light != null) {
            LightStats baseLight = light.stats();
            lightBlock += baseLight.blockUpdates();
            lightSky += baseLight.skyUpdates();
            lightNodes += baseLight.nodesVisited();
            lightSections += baseLight.sectionsTouched();
            lightSkipped += baseLight.skippedUniformSections();
        }
        if (extraLights != null) {
            for (int i = 0; i < extraLights.length; i++) {
                LightStats extra = extraLights[i].stats();
                lightBlock += extra.blockUpdates();
                lightSky += extra.skyUpdates();
                lightNodes += extra.nodesVisited();
                lightSections += extra.sectionsTouched();
                lightSkipped += extra.skippedUniformSections();
            }
        }
        VesselServerAccel srvAccel = srvAccelSlot != null ? srvAccelSlot.accel : null;
        ServerAccelStats srvAccelStats = srvAccel != null ? srvAccel.stats() : null;
        boolean srvAccelEnabled = srvAccelSlot != null
            && srvAccel.isEnabled()
            && VesselConfigBridge.isServerAccelEnabled()
            && srvAccelSlot.syncedDisableGen == serverAccelDisableGen.get()
            && srvAccelSlot.syncedConfigDisableGen == VesselConfigBridge.serverAccelDisableGeneration()
            && inFlightServerAccelDisables.get() == 0;
        boolean srvAccelShutdown = srvAccel != null && srvAccel.isShutdown();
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
        if (drvSnap == null) {
            sb.append("null");
        } else {
            sb.append("{\"enabled\":").append(drvSnap.enabled)
                .append(",\"gl_attached\":").append(drvSnap.glAttached)
                .append(",\"active_regions\":").append(drvSnap.activeRegions)
                .append(",\"active_sections\":").append(drvSnap.activeSections)
                .append(",\"vram_bytes_used\":").append(drvSnap.vramUsed)
                .append(",\"vram_bytes_capacity\":").append(drvSnap.vramCap)
                .append(",\"stale_uploads_rejected\":").append(drvSnap.staleUploads)
                .append(",\"total_grow_count\":").append(drvSnap.grows)
                .append(",\"total_compaction_count\":").append(drvSnap.compactions)
                .append(",\"shared_ebo_id\":").append(drvSnap.sharedEboId)
                .append(",\"shared_ebo_quad_capacity\":").append(drvSnap.sharedEboCap)
                .append(",\"shared_ebo_u32\":").append(drvSnap.sharedEboU32)
                .append(",\"built_in_program_id\":").append(drvSnap.programId)
                .append(",\"active_glsl_version\":").append(drvSnap.glslVersion)
                .append(",\"regions_visible\":").append(drvSnap.regionsVis)
                .append(",\"regions_culled\":").append(drvSnap.regionsCulled)
                .append(",\"sections_visible\":").append(drvSnap.sectionsVis)
                .append(",\"sections_frustum_culled\":").append(drvSnap.sectionsFrustum)
                .append(",\"sections_cave_culled\":").append(drvSnap.sectionsCave)
                .append(",\"draw_calls\":").append(drvSnap.drawCalls)
                .append(",\"quads_drawn\":").append(drvSnap.quadsDrawn)
                .append(",\"used_mdi\":").append(drvSnap.usedMdi)
                .append(",\"used_multi_base_vertex\":").append(drvSnap.usedMultiBv)
                .append(",\"used_external_program\":").append(drvSnap.usedExtProg)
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
        sb.append(",\"light_engine\":");
        if (!hasLightStats) {
            sb.append("null");
        } else {
            sb.append("{\"block_updates\":").append(lightBlock)
                .append(",\"sky_updates\":").append(lightSky)
                .append(",\"nodes_visited\":").append(lightNodes)
                .append(",\"sections_touched\":").append(lightSections)
                .append(",\"skipped_uniform_sections\":").append(lightSkipped)
                .append('}');
        }
        sb.append(",\"server_accel\":");
        if (srvAccelStats == null) {
            sb.append("null");
        } else {
            sb.append("{\"enabled\":").append(srvAccelEnabled)
                .append(",\"shutdown\":").append(srvAccelShutdown)
                .append(",\"hopper_skips\":").append(srvAccelStats.hopperSkips())
                .append(",\"hopper_runs\":").append(srvAccelStats.hopperRuns())
                .append(",\"recipe_hits\":").append(srvAccelStats.recipeHits())
                .append(",\"recipe_misses\":").append(srvAccelStats.recipeMisses())
                .append(",\"goal_skips\":").append(srvAccelStats.goalSkips())
                .append(",\"goal_runs\":").append(srvAccelStats.goalRuns())
                .append(",\"fluid_section_skips\":").append(srvAccelStats.fluidSectionSkips())
                .append(",\"evictions\":").append(srvAccelStats.evictions())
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
        synchronized (terrainDriverLock) {
            this.lastTerrainDriverSnapshot = null;
            synchronized (lock) {
                this.owningTerrainGl = null;
                this.terrainGl = null;
                this.refCount = 0;
                this.mcVersion = 0;
                this.lastAppliedSystemProperties = 0;
                this.startupTimer = null;
                this.quadInterner = null;
                this.hudGl = null;
                this.immediateBatchSink = null;
                this.immediateBatchSinkProxy = null;
                this.renderGateAdapter = null;
                this.hotLoopGateAdapter = null;
                this.hotLoopGateDelegate = null;
                this.sectionCompileDelegate = null;
                this.lightBridgeBinding = null;
                this.serverTickBridge = null;
                this.serverTickKeyReader = null;
                this.entityAabbReader = null;
                this.blockEntityPosReader = null;
                this.lightmapKeyProvider = null;
                this.lightmapRenderStateKeyProvider = null;
                clearMmdl2ExportLocked();
                this.cullSyncedToHooks = false;
                this.lastCullFrameEpoch = 0;
                this.lastCullWorldEditGen = 0;
                this.hasCullDim = false;
                this.lastCullDim = 0;
                this.subsystems.clear();
                this.subsystemSnapshot = EMPTY_SUBSYSTEMS;
            }
        }
        this.beforeServerAccelSyncHookForTest = null;
        this.beforeLightUnloadHookForTest = null;
        this.afterLightUnloadMatchHookForTest = null;
        this.afterVetoDelegateReadHookForTest = null;
        GATE_SCRATCH.remove();
        VesselRuntime.registerRenderGateAdapter(null);
        VesselRuntime.setHotLoopGateAdapter(null);
        resetErrorsForTest();
        VesselConfigBridge.resetForTest();
        VesselAotRuntime.onShutdown();
        VesselSimIoBridge.resetForTest();
        VesselRuntime.onShutdown();
    }

    private VesselServerAccel currentServerAccel() {
        ServerAccelSlot slot = this.serverAccelSlot;
        return slot != null ? slot.accel : null;
    }

    private static boolean isServerAccelDisableRequest(String key, String value) {
        if (key == null || value == null) {
            return false;
        }
        String trimmed = value.trim();
        if (trimmed.isEmpty()) {
            return false;
        }
        if (VesselConfigBridge.KEY_SERVER_ACCEL.equals(key)) {
            return VesselConfigBridge.parseBoolean(trimmed) == 0;
        }
        return VesselConfigBridge.KEY_PROFILE.equals(key)
            && VesselConfigBridge.PROFILE_OFF.equalsIgnoreCase(trimmed);
    }

    private void syncServerAccelEnabled(ServerAccelSlot slot) {
        synchronized (serverAccelSyncLock) {
            while (this.serverAccelSlot == slot && !slot.accel.isShutdown()) {
                long targetGen = serverAccelDisableGen.get();
                long targetConfigGen = VesselConfigBridge.serverAccelDisableGeneration();
                boolean pendingInFlight = inFlightServerAccelDisables.get() > 0;
                boolean targetEnabled = VesselConfigBridge.isServerAccelEnabled();
                if (!targetEnabled
                    || targetGen != slot.syncedDisableGen
                    || targetConfigGen != slot.syncedConfigDisableGen
                    || pendingInFlight) {
                    slot.accel.setEnabled(false);
                    slot.syncedDisableGen = targetGen;
                    slot.syncedConfigDisableGen = targetConfigGen;
                }
                if (targetEnabled) {
                    slot.accel.setEnabled(true);
                    if (VesselConfigBridge.isServerAccelEnabled()
                        && serverAccelDisableGen.get() == targetGen
                        && VesselConfigBridge.serverAccelDisableGeneration() == targetConfigGen) {
                        return;
                    }
                } else if (!VesselConfigBridge.isServerAccelEnabled()
                    && serverAccelDisableGen.get() == targetGen
                    && VesselConfigBridge.serverAccelDisableGeneration() == targetConfigGen) {
                    return;
                }
            }
        }
    }

    private void runBeforeLightUnloadHookForTest() {
        Runnable hook = this.beforeLightUnloadHookForTest;
        if (hook != null) {
            hook.run();
        }
    }

    private void runAfterLightUnloadMatchHookForTest() {
        Runnable hook = this.afterLightUnloadMatchHookForTest;
        if (hook != null) {
            hook.run();
        }
    }

    private static Throwable unloadLightBridgeLocked(
        LevelLightEngineBridge bridge,
        VesselLightEngine expectedEngine
    ) {
        try {
            bridge.onWorldUnloadIfEngine(expectedEngine);
            return null;
        } catch (Throwable t) {
            if (t instanceof VirtualMachineError) {
                throw (VirtualMachineError) t;
            }
            if (t instanceof ThreadDeath) {
                throw (ThreadDeath) t;
            }
            return t;
        }
    }

    private VesselLightEngine findLightEngineForDim(int dim, long expectedGen) {
        if (state != STATE_RUNNING) {
            return null;
        }
        if (dim != 0 && !hasExtraDimLightEngines) {
            return null;
        }
        synchronized (lock) {
            if (state != STATE_RUNNING || this.shutdownGeneration != expectedGen) {
                return null;
            }
            return dim == 0 ? this.lightEngine : dimLightEngines.get(Integer.valueOf(dim));
        }
    }

    private void unloadExtraDimLightEngine(int dim, long expectedGen) {
        if (!hasExtraDimLightEngines) {
            return;
        }
        VesselLightEngine removed = null;
        Throwable bridgeUnloadErr = null;
        synchronized (lock) {
            if (state == STATE_RUNNING && this.shutdownGeneration == expectedGen) {
                removed = dimLightEngines.remove(Integer.valueOf(dim));
                hasExtraDimLightEngines = !dimLightEngines.isEmpty();
                if (removed != null) {
                    LightBridgeBinding binding = this.lightBridgeBinding;
                    if (binding != null) {
                        bridgeUnloadErr = unloadLightBridgeLocked(binding.bridge, removed);
                    }
                }
            }
        }
        if (removed == null) {
            return;
        }
        runAfterLightUnloadMatchHookForTest();
        if (bridgeUnloadErr != null) {
            recordFailure("onWorldUnload", "LevelLightEngineBridge", bridgeUnloadErr);
        }
        try {
            removed.onShutdown();
        } catch (Throwable t) {
            recordFailure("onWorldUnload", "VesselLightEngine", t);
        }
        try {
            LightStats stats = removed.stats();
            synchronized (lock) {
                if (state == STATE_RUNNING && this.shutdownGeneration == expectedGen) {
                    retiredLightBlockUpdates += stats.blockUpdates();
                    retiredLightSkyUpdates += stats.skyUpdates();
                    retiredLightNodesVisited += stats.nodesVisited();
                    retiredLightSectionsTouched += stats.sectionsTouched();
                    retiredLightSkippedUniformSections += stats.skippedUniformSections();
                }
            }
        } catch (Throwable t) {
            recordFailure("onWorldUnload", "VesselLightEngine", t);
        }
    }

    private void closeLightEngineSafely(VesselLightEngine light, String event) {
        try {
            light.onShutdown();
        } catch (Throwable t) {
            recordFailure(event, "VesselLightEngine", t);
        }
    }

    private void closeServerAccelSafely(VesselServerAccel accel, String event) {
        try {
            accel.onShutdown();
        } catch (Throwable t) {
            recordFailure(event, "VesselServerAccel", t);
        }
    }

    private void clearMmdl2ExportLocked() {
        this.hasMmdl2Export = false;
        this.lastMmdl2Crc32 = 0;
        this.lastMmdl2Bytes = 0;
        this.lastMmdl2Stats = null;
    }

    private static final class TerrainDriverSnapshot {
        final VesselChunkRenderDriver driver;
        final boolean enabled;
        final boolean glAttached;
        final int activeRegions;
        final int activeSections;
        final long vramUsed;
        final long vramCap;
        final long staleUploads;
        final long grows;
        final long compactions;
        final int sharedEboId;
        final int sharedEboCap;
        final boolean sharedEboU32;
        final int programId;
        final int glslVersion;
        final int regionsVis;
        final int regionsCulled;
        final int sectionsVis;
        final int sectionsFrustum;
        final int sectionsCave;
        final int drawCalls;
        final int quadsDrawn;
        final boolean usedMdi;
        final boolean usedMultiBv;
        final boolean usedExtProg;

        TerrainDriverSnapshot(
            VesselChunkRenderDriver driver,
            boolean enabled,
            boolean glAttached,
            int activeRegions,
            int activeSections,
            long vramUsed,
            long vramCap,
            long staleUploads,
            long grows,
            long compactions,
            int sharedEboId,
            int sharedEboCap,
            boolean sharedEboU32,
            int programId,
            int glslVersion,
            int regionsVis,
            int regionsCulled,
            int sectionsVis,
            int sectionsFrustum,
            int sectionsCave,
            int drawCalls,
            int quadsDrawn,
            boolean usedMdi,
            boolean usedMultiBv,
            boolean usedExtProg
        ) {
            this.driver = driver;
            this.enabled = enabled;
            this.glAttached = glAttached;
            this.activeRegions = activeRegions;
            this.activeSections = activeSections;
            this.vramUsed = vramUsed;
            this.vramCap = vramCap;
            this.staleUploads = staleUploads;
            this.grows = grows;
            this.compactions = compactions;
            this.sharedEboId = sharedEboId;
            this.sharedEboCap = sharedEboCap;
            this.sharedEboU32 = sharedEboU32;
            this.programId = programId;
            this.glslVersion = glslVersion;
            this.regionsVis = regionsVis;
            this.regionsCulled = regionsCulled;
            this.sectionsVis = sectionsVis;
            this.sectionsFrustum = sectionsFrustum;
            this.sectionsCave = sectionsCave;
            this.drawCalls = drawCalls;
            this.quadsDrawn = quadsDrawn;
            this.usedMdi = usedMdi;
            this.usedMultiBv = usedMultiBv;
            this.usedExtProg = usedExtProg;
        }
    }

    private TerrainDriverSnapshot readTerrainDriverSnapshot(
        VesselChunkRenderDriver driver,
        boolean terrainGlAttached
    ) {
        // Direct callers of chunkRenderDriver().uploadSection(...) do not hold terrainDriverLock,
        // so unsynchronized dimension/region array growth can transiently throw NPE or AIOOBE.
        // Retry briefly, then record the failure and fall back to the last clean snapshot for this
        // driver so formatStatusJson() still emits valid RFC 8259 JSON.
        RuntimeException lastRace = null;
        for (int attempt = 0; attempt < 4; attempt++) {
            try {
                synchronized (terrainDriverLock) {
                    TerrainDriverSnapshot snap =
                        captureTerrainDriverSnapshotLocked(driver, terrainGlAttached);
                    if (this.chunkRenderDriver == driver) {
                        this.lastTerrainDriverSnapshot = snap;
                    }
                    return snap;
                }
            } catch (NullPointerException | ArrayIndexOutOfBoundsException race) {
                lastRace = race;
                Thread.yield();
            }
        }
        recordFailure("formatStatusJson", "VesselChunkRenderDriver", lastRace);
        synchronized (terrainDriverLock) {
            TerrainDriverSnapshot cached = this.lastTerrainDriverSnapshot;
            return (cached != null && cached.driver == driver) ? cached : null;
        }
    }

    private static TerrainDriverSnapshot captureTerrainDriverSnapshotLocked(
        VesselChunkRenderDriver driver,
        boolean terrainGlAttached
    ) {
        boolean enabled = driver.isEnabled();
        boolean glAttached = terrainGlAttached || driver.gl() != null;
        int activeRegions = driver.activeRegionCount();
        int activeSections = driver.activeSectionCount();
        long vramUsed = driver.vramBytesUsed();
        long vramCap = driver.vramBytesCapacity();
        long staleUploads = driver.staleUploadsRejected();
        long grows = driver.totalGrowCount();
        long compactions = driver.totalCompactionCount();
        int sharedEboId = driver.sharedEboId();
        int sharedEboCap = driver.sharedEboQuadCapacity();
        boolean sharedEboU32 = driver.isSharedEboU32();
        int programId = driver.builtInProgramId();
        int glslVersion = driver.activeGlslVersion();
        int regionsVis = 0;
        int regionsCulled = 0;
        int sectionsVis = 0;
        int sectionsFrustum = 0;
        int sectionsCave = 0;
        int drawCalls = 0;
        int quadsDrawn = 0;
        boolean usedMdi = false;
        boolean usedMultiBv = false;
        boolean usedExtProg = false;
        RenderStats drvStats = driver.lastStats();
        if (drvStats != null) {
            regionsVis = drvStats.regionsVisible;
            regionsCulled = drvStats.regionsCulled;
            sectionsVis = drvStats.sectionsVisible;
            sectionsFrustum = drvStats.sectionsFrustumCulled;
            sectionsCave = drvStats.sectionsCaveCulled;
            drawCalls = drvStats.drawCalls;
            quadsDrawn = drvStats.quadsDrawn;
            usedMdi = drvStats.usedMdi;
            usedMultiBv = drvStats.usedMultiBaseVertex;
            usedExtProg = drvStats.usedExternalProgram;
        }
        return new TerrainDriverSnapshot(
            driver,
            enabled,
            glAttached,
            activeRegions,
            activeSections,
            vramUsed,
            vramCap,
            staleUploads,
            grows,
            compactions,
            sharedEboId,
            sharedEboCap,
            sharedEboU32,
            programId,
            glslVersion,
            regionsVis,
            regionsCulled,
            sectionsVis,
            sectionsFrustum,
            sectionsCave,
            drawCalls,
            quadsDrawn,
            usedMdi,
            usedMultiBv,
            usedExtProg
        );
    }

    private final class BatcherSinkProxy implements BatchFlushSink {
        VesselImmediateBatcher owner;
        volatile BatchFlushSink sink;

        BatcherSinkProxy(BatchFlushSink initialSink) {
            this.sink = initialSink;
        }

        @Override
        public void flush(long renderKey, ByteBuffer vertices, int vertexCount, int quadCount) {
            dispatchImmediateBatchFlush(this, renderKey, vertices, vertexCount, quadCount);
        }
    }

    private void incrementBatcherOpDepth() {
        int[] depth = batcherOpDepth.get();
        if (depth == null) {
            batcherOpDepth.set(new int[] {1});
        } else {
            depth[0]++;
        }
    }

    private void decrementBatcherOpDepth() {
        int[] depth = batcherOpDepth.get();
        if (depth != null) {
            if (depth[0] <= 1) {
                batcherOpDepth.remove();
            } else {
                depth[0]--;
            }
        }
    }

    private boolean isInBatcherOp() {
        int[] depth = batcherOpDepth.get();
        return depth != null && depth[0] > 0;
    }

    private void pushBatcherOpLocked(VesselImmediateBatcher batcher, Thread current) {
        activeBatcherOpBatchers.add(batcher);
        boolean threadAdded = false;
        try {
            activeBatcherOpThreads.add(current);
            threadAdded = true;
            incrementBatcherOpDepth();
        } catch (Throwable t) {
            if (threadAdded) {
                activeBatcherOpThreads.remove(activeBatcherOpThreads.size() - 1);
            }
            activeBatcherOpBatchers.remove(activeBatcherOpBatchers.size() - 1);
            throw t;
        }
    }

    private boolean tryEnterBatcherOp(VesselImmediateBatcher batcher) {
        if (batcher == null) {
            return false;
        }
        Thread current = Thread.currentThread();
        synchronized (batcherFlushLock) {
            if (this.immediateBatcher != batcher
                || batcher.isDestroyed()
                || isDeferredBatcherLocked(batcher)) {
                return false;
            }
            pushBatcherOpLocked(batcher, current);
            return true;
        }
    }

    private void exitBatcherOp(
        VesselImmediateBatcher batcher,
        VesselImmediateBatcher skipDrainBatcher
    ) {
        Thread current = Thread.currentThread();
        boolean shouldDrain = false;
        synchronized (batcherFlushLock) {
            boolean removed = false;
            for (int i = activeBatcherOpThreads.size() - 1; i >= 0; i--) {
                if (activeBatcherOpThreads.get(i) == current
                    && activeBatcherOpBatchers.get(i) == batcher) {
                    activeBatcherOpThreads.remove(i);
                    activeBatcherOpBatchers.remove(i);
                    removed = true;
                    break;
                }
            }
            if (removed) {
                decrementBatcherOpDepth();
            }
            batcherFlushLock.notifyAll();
            if (hasDeferredBatchers && !deferredBatchers.isEmpty()) {
                for (int i = 0; i < deferredBatchers.size(); i++) {
                    VesselImmediateBatcher candidate = deferredBatchers.get(i);
                    if (candidate != skipDrainBatcher
                        && !hasActiveBatcherOpOnThreadLocked(candidate, current)) {
                        shouldDrain = true;
                        break;
                    }
                }
            }
        }
        if (shouldDrain) {
            drainDeferredBatchers(0L, 0L, skipDrainBatcher);
        }
    }

    private void dispatchImmediateBatchFlush(
        BatcherSinkProxy proxy,
        long renderKey,
        ByteBuffer vertices,
        int vertexCount,
        int quadCount
    ) {
        BatchFlushSink sink = proxy.sink;
        VesselImmediateBatcher owner = proxy.owner;
        if (sink == null) {
            if (owner != null && owner.isFlushCancelled()) {
                return;
            }
            throw new IllegalStateException(
                "No BatchFlushSink attached to VesselSuite; call setImmediateBatchSink(...) before flushing"
            );
        }
        Thread current = Thread.currentThread();
        synchronized (batcherFlushLock) {
            pushBatcherOpLocked(owner, current);
        }
        Throwable primary = null;
        try {
            sink.flush(renderKey, vertices, vertexCount, quadCount);
        } catch (Throwable t) {
            primary = t;
            rethrowUnchecked(t);
        } finally {
            // Skip destroying owner on sink exit because VesselImmediateBatcher clears flushing
            // and runs releaseBucket() immediately after this callback returns. When invoked inside
            // withImmediateBatcher/flushImmediateBatcher, the outer exitBatcherOp drains owner.
            try {
                exitBatcherOp(owner, owner);
            } catch (Throwable exitErr) {
                if (primary != null) {
                    primary.addSuppressed(exitErr);
                } else {
                    rethrowUnchecked(exitErr);
                }
            }
        }
    }

    private int indexOfDeferredBatcherLocked(VesselImmediateBatcher batcher) {
        for (int i = 0; i < deferredBatchers.size(); i++) {
            if (deferredBatchers.get(i) == batcher) {
                return i;
            }
        }
        return -1;
    }

    private boolean isDeferredBatcherLocked(VesselImmediateBatcher batcher) {
        return indexOfDeferredBatcherLocked(batcher) >= 0;
    }

    private void enqueueDeferredBatcherLocked(
        VesselImmediateBatcher batcher,
        BatcherSinkProxy proxy
    ) {
        int existing = indexOfDeferredBatcherLocked(batcher);
        if (existing < 0) {
            deferredBatchers.add(batcher);
            deferredBatcherProxies.add(proxy);
        } else if (proxy != null && deferredBatcherProxies.get(existing) == null) {
            deferredBatcherProxies.set(existing, proxy);
        }
        hasDeferredBatchers = true;
    }

    private boolean hasActiveBatcherOpOnThreadLocked(VesselImmediateBatcher batcher, Thread thread) {
        for (int i = 0; i < activeBatcherOpBatchers.size(); i++) {
            if (activeBatcherOpBatchers.get(i) == batcher
                && activeBatcherOpThreads.get(i) == thread) {
                return true;
            }
        }
        return false;
    }

    private boolean destroyBatcherOrDefer(
        VesselImmediateBatcher batcher,
        BatcherSinkProxy proxy,
        long closeStartNs,
        long timeoutMs,
        boolean recordBusy
    ) {
        if (batcher == null) {
            if (proxy != null) {
                proxy.sink = null;
            }
            return true;
        }
        boolean unbounded = timeoutMs >= (Long.MAX_VALUE / 1_000_000L);
        boolean holdsTerrainLock = Thread.holdsLock(terrainDriverLock);
        Thread current = Thread.currentThread();
        int postFlushRetries = 0;
        IllegalStateException busyFailure = null;
        boolean deferred = false;
        boolean interrupted = false;
        try {
            synchronized (batcherFlushLock) {
                while (true) {
                    if (batcher.isDestroyed()) {
                        return true;
                    }
                    boolean selfActive = false;
                    boolean otherActive = false;
                    for (int i = 0; i < activeBatcherOpBatchers.size(); i++) {
                        if (activeBatcherOpBatchers.get(i) == batcher) {
                            if (activeBatcherOpThreads.get(i) == current) {
                                selfActive = true;
                            } else {
                                otherActive = true;
                            }
                        }
                    }
                    if (!selfActive && !otherActive) {
                        try {
                            batcher.destroy();
                            return true;
                        } catch (IllegalStateException busy) {
                            // A direct caller bypassed withImmediateBatcher/flushImmediateBatcher
                            // and is between flushing=true and entering dispatchImmediateBatchFlush.
                            busyFailure = busy;
                            if (timeoutMs <= 0L || holdsTerrainLock || postFlushRetries >= 10) {
                                enqueueDeferredBatcherLocked(batcher, proxy);
                                deferred = true;
                                break;
                            }
                            postFlushRetries++;
                            long rem = unbounded ? 1L : remainingTimeoutMs(closeStartNs, timeoutMs);
                            if (rem <= 0L) {
                                enqueueDeferredBatcherLocked(batcher, proxy);
                                deferred = true;
                                break;
                            }
                            try {
                                batcherFlushLock.wait(1L);
                            } catch (InterruptedException e) {
                                interrupted = true;
                            }
                            continue;
                        }
                    }
                    if (selfActive || holdsTerrainLock || timeoutMs <= 0L) {
                        busyFailure = new IllegalStateException(
                            holdsTerrainLock && !selfActive
                                ? "Cannot wait for active VesselImmediateBatcher operation while holding terrainDriverLock"
                                : "Cannot destroy VesselImmediateBatcher during active flush or batch operation"
                        );
                        enqueueDeferredBatcherLocked(batcher, proxy);
                        deferred = true;
                        break;
                    }
                    long rem = unbounded ? 50L : remainingTimeoutMs(closeStartNs, timeoutMs);
                    if (rem <= 0L) {
                        busyFailure = new IllegalStateException(
                            "Timed out waiting for active VesselImmediateBatcher operation before destroy"
                        );
                        enqueueDeferredBatcherLocked(batcher, proxy);
                        deferred = true;
                        break;
                    }
                    postFlushRetries = 0;
                    try {
                        batcherFlushLock.wait(Math.min(rem, 50L));
                    } catch (InterruptedException e) {
                        interrupted = true;
                    }
                }
            }
        } finally {
            if (!deferred && proxy != null) {
                proxy.sink = null;
            }
            if (interrupted) {
                current.interrupt();
            }
        }
        if (recordBusy && busyFailure != null) {
            recordFailure("onShutdown", "VesselImmediateBatcher", busyFailure);
        }
        return false;
    }

    private boolean drainDeferredBatchers(
        long closeStartNs,
        long timeoutMs,
        VesselImmediateBatcher skipBatcher
    ) {
        if (!hasDeferredBatchers) {
            return true;
        }
        List<VesselImmediateBatcher> pending = null;
        List<BatcherSinkProxy> pendingProxies = null;
        boolean skippedAny = false;
        synchronized (batcherFlushLock) {
            if (deferredBatchers.isEmpty()) {
                deferredBatcherProxies.clear();
                hasDeferredBatchers = false;
                return true;
            }
            if (skipBatcher == null) {
                pending = new ArrayList<VesselImmediateBatcher>(deferredBatchers);
                pendingProxies = new ArrayList<BatcherSinkProxy>(deferredBatcherProxies);
                deferredBatchers.clear();
                deferredBatcherProxies.clear();
                hasDeferredBatchers = false;
            } else {
                for (int i = deferredBatchers.size() - 1; i >= 0; i--) {
                    VesselImmediateBatcher item = deferredBatchers.get(i);
                    BatcherSinkProxy itemProxy = deferredBatcherProxies.get(i);
                    if (item == skipBatcher) {
                        skippedAny = true;
                    } else {
                        if (pending == null) {
                            pending = new ArrayList<VesselImmediateBatcher>();
                            pendingProxies = new ArrayList<BatcherSinkProxy>();
                        }
                        pending.add(item);
                        pendingProxies.add(itemProxy);
                        deferredBatchers.remove(i);
                        deferredBatcherProxies.remove(i);
                    }
                }
                hasDeferredBatchers = !deferredBatchers.isEmpty();
            }
        }
        if (pending == null) {
            return !skippedAny;
        }
        boolean allDestroyed = !skippedAny;
        Throwable fatal = null;
        for (int i = 0; i < pending.size(); i++) {
            VesselImmediateBatcher batcher = pending.get(i);
            BatcherSinkProxy proxy = pendingProxies.get(i);
            try {
                if (!destroyBatcherOrDefer(batcher, proxy, closeStartNs, timeoutMs, false)) {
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
        throw new IllegalStateException("Unexpected checked exception", t);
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
