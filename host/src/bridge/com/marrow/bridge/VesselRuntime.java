package com.marrow.bridge;

import java.lang.invoke.MethodHandle;
import java.lang.invoke.MethodHandles;
import java.lang.invoke.MethodType;
import java.lang.ref.Reference;
import java.lang.ref.ReferenceQueue;
import java.lang.ref.WeakReference;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.BitSet;
import java.util.Collections;
import java.util.HashMap;
import java.util.IdentityHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.BiConsumer;
import java.util.function.Function;
import java.util.function.Supplier;

/**
 * Pure Java 8, zero-FFM, {@code java.base}-only bootstrap-classloader runtime helpers invoked
 * directly via {@code INVOKESTATIC} by {@code MCPT1} AOT-patched Minecraft classes.
 *
 * <p>All hot paths execute without reflection: default structural binders and key extractors
 * perform one-time class-layout discovery inside a {@link ClassValue}-cached helper
 * ({@code LayoutInspector}) and invoke pre-adapted {@link MethodHandle}s via {@code invokeExact}.
 *
 * <p>Packaged inside {@code marrow-bridge-core.jar} alongside {@link MarrowBridge} and compiled
 * with {@code --release 8} against {@code java.base} only so transformed vanilla classes across
 * bootstrap, application, and named JPMS modules can invoke it without reflection or external
 * dependencies.
 *
 * <p>Provides four in-JVM primitives:
 * <ul>
 *   <li>{@link SharedStateMatrix}: compact mixed-radix {@code Object[]} shared per block or fluid,
 *       replacing per-state Guava {@code ArrayTable} graphs on 1.21.1 and per-state {@code S[][]}
 *       neighbor matrices on 26.1.2 with zero-allocation lookups.</li>
 *   <li>Reload-scoped deduplication ({@link #beginReload()}, {@link #dedupQuad(int[])},
 *       {@link #internBakedQuad(Object)}, {@link #dedupShape(Object)},
 *       {@link #internVoxelShape(Object)}, {@link #endReload()}) that nulls its backing pools on
 *       reload completion so zero bytes are retained during gameplay.</li>
 *   <li>Lazy {@code DataFixers} initialization ({@link #lazyDataFixer()},
 *       {@link #lazyDataFixerResult()}, {@link #getOrCreateLazy(Supplier)}) and boot-time
 *       optimization deferral ({@link #deferDataFixerOptimize(Set)}).</li>
 *   <li>{@code O(1)} epoch-based renderer caching ({@link #rendererEpoch},
 *       {@link #currentRendererEpoch()}, {@link #bumpRendererEpoch()},
 *       {@link #resolveEntityRenderer(Object, Object)},
 *       {@link #resolveBlockEntityRenderer(Object, Object)}) including caching of {@code null}
 *       renderers, plus {@link #onTerrainDraw} head-veto delegates matching
 *       {@code com/marrow/bridge/MarrowBridge.onTerrainDraw}.</li>
 * </ul>
 */
public final class VesselRuntime {
    /** Canonical hook bit for terrain layer draw dispatch ({@code wire.HOOK_TERRAIN_DRAW}). */
    public static final long HOOK_TERRAIN_DRAW = 1L << 41;

    private static final long MAX_LOGGED_ERRORS = 16L;
    private static final long OBJ_HEADER_BYTES = 12L;
    private static final long ARRAY_HEADER_BYTES = 16L;
    private static final long REF_BYTES = 4L;
    private static final long INT_BYTES = 4L;
    private static final long MIN_OBJECT_BYTES = align8(OBJ_HEADER_BYTES);
    private static final long STRING_SHELL_BYTES = align8(OBJ_HEADER_BYTES + REF_BYTES + INT_BYTES + 1L);

    private static final Object[] EMPTY_OBJECTS = new Object[0];
    private static final Object[][] EMPTY_OBJECT_MATRIX = new Object[0][];
    private static final int[] EMPTY_INTS = new int[0];
    /**
     * Sentinel marking a cached {@code null} renderer lookup (for example block entities such as
     * furnaces and hoppers that have no renderer). Shared by {@link VesselRuntime} fallback caches
     * and inline {@code MCPT1} bytecode so absent renderers stay cached without leaking out of
     * {@link #getEntityRendererCached} or {@link #getBlockEntityRendererCached}.
     */
    public static final Object NULL_RENDERER_SENTINEL = new Object();
    private static final CompletableFuture<Void> COMPLETED_VOID = CompletableFuture.completedFuture(null);

    /**
     * Global renderer cache invalidation epoch. Starts at {@code 1} so freshly constructed
     * {@code EntityType} and {@code BlockEntityType} instances whose injected
     * {@code marrow$rendererEpoch} field defaults to {@code 0} always populate on first lookup.
     */
    public static volatile int rendererEpoch = 1;

    /**
     * Default {@link ClassValue}-cached {@link StateFieldBinder} that reads and writes injected
     * {@code StateHolder} synthetic fields ({@code marrow$matrix}/{@code marrow$stateIdx},
     * {@code marrow$stateMatrix}/{@code marrow$stateIndex}, or
     * {@code marrow$compactState}/{@code marrow$neighbors}) with zero {@code WeakIdentityKey}
     * allocations, falling back to the weak-identity store only for un-injected classes.
     */
    public static final StateFieldBinder DEFAULT_STATE_FIELD_BINDER = new DefaultStateFieldBinder();

    /**
     * Default {@link ClassValue}-cached {@link StructuralKeyExtractor} for {@code BakedQuad}
     * objects. Computes a 64-bit structural hash plus exact equality over the {@code int[]}
     * vertex buffer and metadata fields, and interns duplicate {@code int[]} vertex buffers
     * in-place through the reload-scoped weak vertex pool when writable.
     */
    public static final StructuralKeyExtractor DEFAULT_QUAD_KEY_EXTRACTOR = new DefaultQuadKeyExtractor();

    /**
     * Default {@link ClassValue}-cached {@link StructuralKeyExtractor} for {@code VoxelShape} and
     * {@code DiscreteVoxelShape} objects. Returns objects that already override {@code equals} and
     * {@code hashCode} directly; otherwise encodes coordinates, {@link BitSet} words, and
     * primitive/nested structural fields without hardcoded obfuscated names.
     */
    public static final StructuralKeyExtractor DEFAULT_SHAPE_KEY_EXTRACTOR = new DefaultShapeKeyExtractor();

    /**
     * Default {@link ClassValue}-cached {@link RendererCacheAdapter} reading and writing injected
     * {@code (marrow$cachedRenderer, marrow$rendererEpoch)} fields on {@code EntityType}.
     */
    public static final RendererCacheAdapter DEFAULT_ENTITY_RENDERER_CACHE =
        new DefaultRendererCacheAdapter(true);

    /**
     * Default {@link ClassValue}-cached {@link RendererCacheAdapter} reading and writing injected
     * {@code (marrow$cachedRenderer, marrow$rendererEpoch)} fields on {@code BlockEntityType}.
     */
    public static final RendererCacheAdapter DEFAULT_BLOCK_ENTITY_RENDERER_CACHE =
        new DefaultRendererCacheAdapter(false);

    /** Default no-op {@link TerrainDrawHandler} that always returns {@code false} (no veto). */
    public static final TerrainDrawHandler DEFAULT_TERRAIN_DRAW_HANDLER = new TerrainDrawHandler() {};

    /**
     * Bootstrap-registered writer for injected {@code StateHolder} synthetic fields.
     * Defaults to {@link #DEFAULT_STATE_FIELD_BINDER}.
     */
    public static volatile StateFieldBinder stateFieldBinder = DEFAULT_STATE_FIELD_BINDER;

    /**
     * Bootstrap-registered structural key extractor for non-record {@code BakedQuad} objects
     * (such as Minecraft 1.21.1 {@code BakedQuad}). Defaults to {@link #DEFAULT_QUAD_KEY_EXTRACTOR}.
     */
    public static volatile StructuralKeyExtractor quadKeyExtractor = DEFAULT_QUAD_KEY_EXTRACTOR;

    /**
     * Bootstrap-registered structural key extractor for {@code VoxelShape} instances.
     * Defaults to {@link #DEFAULT_SHAPE_KEY_EXTRACTOR}.
     */
    public static volatile StructuralKeyExtractor shapeKeyExtractor = DEFAULT_SHAPE_KEY_EXTRACTOR;

    /**
     * Bootstrap-registered accessor for injected {@code EntityType}
     * {@code (marrow$cachedRenderer, marrow$rendererEpoch)} fields.
     * Defaults to {@link #DEFAULT_ENTITY_RENDERER_CACHE}.
     */
    public static volatile RendererCacheAdapter entityRendererCache = DEFAULT_ENTITY_RENDERER_CACHE;

    /**
     * Bootstrap-registered accessor for injected {@code BlockEntityType}
     * {@code (marrow$cachedRenderer, marrow$rendererEpoch)} fields.
     * Defaults to {@link #DEFAULT_BLOCK_ENTITY_RENDERER_CACHE}.
     */
    public static volatile RendererCacheAdapter blockEntityRendererCache =
        DEFAULT_BLOCK_ENTITY_RENDERER_CACHE;

    /**
     * Terrain-draw head-veto delegate invoked when {@link #HOOK_TERRAIN_DRAW} is active.
     * Defaults to {@link #DEFAULT_TERRAIN_DRAW_HANDLER}.
     */
    public static volatile TerrainDrawHandler terrainDrawHandler = DEFAULT_TERRAIN_DRAW_HANDLER;

    // Reload-scoped deduplication pools. All four are null after endReload; SHAPE_POOL may also
    // open lazily during initial boot (bounded by BOOT_SHAPE_CAP) until beginReload/endReload.
    private static final int BOOT_SHAPE_CAP = 65_536;
    private static final Object RELOAD_LOCK = new Object();
    private static volatile boolean bootShapePoolOpen = true;
    private static volatile ConcurrentHashMap<IntArrayKey, int[]> QUAD_POOL;
    private static volatile ConcurrentHashMap<Object, Object> BAKED_QUAD_POOL;
    private static volatile ConcurrentHashMap<Object, Object> SHAPE_POOL;
    private static volatile WeakIntArrayPool VERTEX_INTERN_POOL;
    private static final AtomicLong INTERNED_COUNT = new AtomicLong();
    private static final AtomicLong DEDUP_HITS = new AtomicLong();
    private static final AtomicLong BYTES_SAVED = new AtomicLong();
    private static final AtomicLong QUAD_DEDUP_HITS = new AtomicLong();
    private static final AtomicLong QUAD_DEDUP_MISSES = new AtomicLong();
    private static final AtomicLong SHAPE_DEDUP_HITS = new AtomicLong();
    private static final AtomicLong SHAPE_DEDUP_MISSES = new AtomicLong();
    private static final AtomicLong VERTEX_INTERN_HITS = new AtomicLong();
    private static final AtomicLong WEAK_KEY_FALLBACKS = new AtomicLong();
    private static final AtomicLong WEAK_KEY_ALLOCATIONS = new AtomicLong();

    // Per-class structural descriptors cached via ClassValue (no reflection on hot paths).
    private static final ClassValue<StateClassBinding> STATE_BINDINGS =
        new ClassValue<StateClassBinding>() {
            @Override
            protected StateClassBinding computeValue(Class<?> type) {
                return LayoutInspector.inspectStateHolder(type);
            }
        };
    private static final ClassValue<RendererFieldBinding> RENDERER_BINDINGS =
        new ClassValue<RendererFieldBinding>() {
            @Override
            protected RendererFieldBinding computeValue(Class<?> type) {
                return LayoutInspector.inspectRendererType(type);
            }
        };
    private static final ClassValue<QuadClassLayout> QUAD_LAYOUTS =
        new ClassValue<QuadClassLayout>() {
            @Override
            protected QuadClassLayout computeValue(Class<?> type) {
                return LayoutInspector.inspectBakedQuad(type);
            }
        };
    private static final ClassValue<ShapeClassLayout> SHAPE_LAYOUTS =
        new ClassValue<ShapeClassLayout>() {
            @Override
            protected ShapeClassLayout computeValue(Class<?> type) {
                return LayoutInspector.inspectShape(type);
            }
        };
    private static final ClassValue<DoubleListAccessor> DOUBLE_LIST_ACCESSORS =
        new ClassValue<DoubleListAccessor>() {
            @Override
            protected DoubleListAccessor computeValue(Class<?> type) {
                return LayoutInspector.inspectDoubleList(type);
            }
        };
    // Immutable renderer member-name snapshot paired with its own ClassValue caches so
    // registerRendererMemberNames(...) replaces lookups atomically without stale cache entries.
    private static volatile RendererMemberConfig rendererMembers = RendererMemberConfig.DEFAULT;

    // Reusable per-thread lookup probes (all cleared in finally blocks so zero referents leak).
    private static final int SHAPE_BUFFER_TRIM_THRESHOLD = 4096;
    private static final AtomicLong SHAPE_BUFFER_GENERATION = new AtomicLong();
    private static final ThreadLocal<IdentityProbe> IDENTITY_PROBE =
        new ThreadLocal<IdentityProbe>() {
            @Override
            protected IdentityProbe initialValue() {
                return new IdentityProbe();
            }
        };
    private static final ThreadLocal<IntArrayProbe> INT_ARRAY_PROBE =
        new ThreadLocal<IntArrayProbe>() {
            @Override
            protected IntArrayProbe initialValue() {
                return new IntArrayProbe();
            }
        };
    private static final ThreadLocal<ShapeBuffer> SHAPE_BUFFER =
        new ThreadLocal<ShapeBuffer>() {
            @Override
            protected ShapeBuffer initialValue() {
                return new ShapeBuffer();
            }
        };

    // Thread-local 1-slot builders for amortized O(1) SharedStateMatrix assembly during StateDefinition init.
    private static final ThreadLocal<Builder121> STATE_BUILDER_121 = new ThreadLocal<Builder121>();
    private static final ThreadLocal<Builder26> STATE_BUILDER_26 = new ThreadLocal<Builder26>();

    // Lazy weak-identity fallback store used only when stateFieldBinder is not installed.
    private static final Object STATE_FALLBACK_LOCK = new Object();
    private static volatile WeakIdentityCache<StateSlot> stateFallbackCache;

    // Lazy DataFixers double-checked volatile singleton and deferred optimize types.
    private static final Object DFU_LOCK = new Object();
    private static volatile Object lazyDfuValue;
    private static volatile Supplier<Object> lazyDfuSupplier;
    private static boolean dfuInitializing;
    private static volatile Set<Object> pendingOptimizeTypes = Collections.emptySet();
    private static final AtomicLong DEFERRED_OPTIMIZE_COUNT = new AtomicLong();

    // Renderer epoch lock and lazy fallback caches used only when RendererCacheAdapter is null.
    private static final Object EPOCH_LOCK = new Object();
    private static volatile EpochFallbackCache entityFallbackCache;
    private static volatile EpochFallbackCache blockEntityFallbackCache;

    // Bootstrap render-gate delegate for HEAD_VETO hooks (null fast path returns false).
    private static volatile RenderGateAdapter renderGateAdapter;

    /**
     * Bootstrap hot-loop gate delegate consulted by the {@code <= 35 B} inline-sized static
     * entrypoints (for example {@link #vetoSectionCompile}, {@link #onHudRenderHead},
     * {@link #runLightUpdates}, and {@link #shouldSkipBlockEntityRender(Object)}).
     * {@code null} by default so every entrypoint takes a single volatile-read fail-open fast
     * path. Cleared automatically by {@link #onShutdown()} and {@link #reset()}.
     */
    public static volatile HotLoopGateAdapter hotLoopGate;

    private static final WeakReference<?>[] EMPTY_SECTION_TASK_LISTENERS = new WeakReference<?>[0];
    private static final Object SECTION_TASK_LISTENERS_LOCK = new Object();
    private static volatile WeakReference<?>[] sectionTaskListeners = EMPTY_SECTION_TASK_LISTENERS;

    private static final int SECTION_TASK_EVENT_COMPLETED = 0;
    private static final int SECTION_TASK_EVENT_STARTED = 1;
    private static final int SECTION_TASK_EVENT_CANCELLED = 2;
    private static final Function<Object, Object> SECTION_TASK_IDENTITY =
        new Function<Object, Object>() {
            @Override
            public Object apply(Object value) {
                return value;
            }
        };

    // Bounded error telemetry (mirrors MarrowBridge).
    private static final AtomicLong ERROR_COUNT = new AtomicLong();
    private static volatile Throwable lastError;

    private VesselRuntime() {}

    /** Writes the injected {@code (marrow$matrix, marrow$stateIdx)} fields on a {@code StateHolder}. */
    @FunctionalInterface
    public interface StateFieldBinder {
        /** Associates {@code stateHolder} with {@code matrix} and its flat {@code stateIndex}. */
        void bind(Object stateHolder, SharedStateMatrix matrix, int stateIndex);
    }

    /** Produces a structural equality/hash key for a value being deduplicated during reload. */
    @FunctionalInterface
    public interface StructuralKeyExtractor {
        /**
         * Returns an immutable key with value-based {@code hashCode}/{@code equals}, or
         * {@code null} to skip deduplication for {@code value}.
         */
        Object extractKey(Object value);
    }

    /**
     * Reads and writes injected {@code (marrow$cachedRenderer, marrow$rendererEpoch)} fields on
     * {@code EntityType} or {@code BlockEntityType} instances without reflection inside
     * {@link VesselRuntime}.
     */
    public interface RendererCacheAdapter {
        /** Returns the cached {@code marrow$rendererEpoch} stored on {@code type}. */
        int getEpoch(Object type);

        /** Returns the cached {@code marrow$cachedRenderer} stored on {@code type} (may be {@code null}). */
        Object getRenderer(Object type);

        /**
         * Stores {@code renderer} (may be {@code null}, wrapped in {@link RendererCacheEntry} with
         * a {@link WeakReference} to the backing map by {@link VesselRuntime} so obsolete maps stay
         * eligible for garbage collection) and {@code epoch} on {@code type}. Implementations should
         * write the renderer reference before updating the epoch field. Values returned by
         * {@link #getRenderer} that are not a {@link RendererCacheEntry} matching the current epoch
         * and live map identity (including cleared weak references) are treated as cache misses.
         */
        void set(Object type, Object renderer, int epoch);
    }

    /**
     * Immutable renderer cache entry binding a backing renderer {@link Map} identity and global
     * {@link #rendererEpoch} to the resolved renderer reference (or {@code null} when absent).
     * Published through a single {@code volatile} reference so concurrent reloads and cache fills
     * never pair an older renderer with a newer epoch or a different renderer map.
     */
    public static final class RendererCacheEntry {
        /**
         * Identity-compared backing renderer map from which {@link #renderer} was resolved, or a
         * {@link WeakReference} wrapping that map for custom {@link RendererCacheAdapter} slots.
         */
        public final Object map;

        /** Global {@link VesselRuntime#rendererEpoch} sampled before reading {@link #map}. */
        public final int epoch;

        /** Cached renderer instance, or {@code null} when absent (never {@link #NULL_RENDERER_SENTINEL}). */
        public final Object renderer;

        /** Creates an immutable cache entry, unwrapping {@link #NULL_RENDERER_SENTINEL} to {@code null}. */
        public RendererCacheEntry(Object map, int epoch, Object renderer) {
            this.map = map;
            this.epoch = epoch;
            this.renderer = renderer == NULL_RENDERER_SENTINEL ? null : renderer;
        }
    }

    /** Head-veto handler for terrain section/group rendering passes. */
    public interface TerrainDrawHandler {
        /**
         * Handles Minecraft 1.21.1 {@code LevelRenderer.renderSectionLayer}.
         *
         * @return {@code true} to veto vanilla terrain drawing, {@code false} to proceed normally.
         */
        default boolean onTerrainDraw(
            Object levelRenderer,
            Object renderType,
            double camX,
            double camY,
            double camZ,
            Object modelView,
            Object projection,
            int versionTag
        ) {
            return false;
        }

        /**
         * Handles Minecraft 26.1.2 {@code ChunkSectionsToRender.renderGroup}.
         *
         * @return {@code true} to veto vanilla terrain drawing, {@code false} to proceed normally.
         */
        default boolean onTerrainDraw(
            Object sectionsToRender,
            Object layerGroup,
            Object sampler,
            int versionTag
        ) {
            return false;
        }
    }

    /**
     * Bootstrap render-gate delegate consulted by {@code MCPT1} {@code HEAD_VETO} hooks on
     * {@code LightTexture.updateLightTexture}, {@code Lightmap.render},
     * {@code EntityRenderDispatcher.shouldRender}, and
     * {@code BlockEntityRenderDispatcher.render}.
     *
     * <p>Uses inverted {@code HEAD_VETO} polarity: returning {@code true} skips vanilla work and
     * returning {@code false} allows vanilla execution to proceed normally.
     */
    public interface RenderGateAdapter {
        /** Returns {@code true} to skip vanilla {@code LightTexture.updateLightTexture}. */
        boolean shouldSkipLightmapUpdate(float partialTick);

        /**
         * Returns {@code true} to skip vanilla {@code Lightmap.render} (Minecraft 26.1.2+).
         * Defaults to delegating to {@link #shouldSkipLightmapUpdate(float)} with {@code 0.0f}.
         */
        default boolean shouldSkipLightmapRender(Object renderState) {
            return shouldSkipLightmapUpdate(0.0f);
        }

        /** Returns {@code true} to skip vanilla entity rendering for {@code entity}. */
        boolean shouldSkipEntityRender(Object entity, double camX, double camY, double camZ);

        /** Returns {@code true} to skip vanilla block-entity rendering for {@code blockEntity}. */
        boolean shouldSkipBlockEntityRender(Object blockEntity, double camX, double camY, double camZ);
    }

    /**
     * Listener notified of chunk section rebuild task lifecycle transitions emitted by patched
     * Minecraft 1.21.x {@code SectionRenderDispatcher$RenderSection$RebuildTask} methods.
     *
     * <p>Listeners are held weakly via {@link #registerSectionTaskCompletionListener} so
     * unreachable delegates are reclaimed automatically on GC, and all registrations are cleared
     * by {@link #onShutdown()} and {@link #reset()}.
     */
    @FunctionalInterface
    public interface SectionTaskCompletionListener {
        /** Called when {@code task} reaches terminal completion after its last section write. */
        void onSectionTaskCompleted(Object task);

        /** Called at {@code RebuildTask.doTask} entry before its first cancellation check. */
        default void onSectionTaskStarted(Object task) {}

        /** Called when {@code RebuildTask.cancel} exits after marking the task cancelled. */
        default void onSectionTaskCancelled(Object task) {}
    }

    /**
     * Bootstrap delegate for hot-loop section compile, immediate batching, HUD cache, light
     * engine, server tick, and single-arg block-entity cull gates.
     *
     * <p>Every method is a Java 8 {@code default} returning a safe fail-open value ({@code false},
     * no-op, {@code -1}, or {@code null}) so callers can implement only the hooks they enable and
     * vanilla execution proceeds untouched when absent or disabled.
     */
    public interface HotLoopGateAdapter {
        /** Returns {@code true} to veto scheduling or compiling a chunk section task. */
        default boolean vetoSectionCompile(Object task) {
            return false;
        }

        /** Notification hook fired when an immediate buffer source finishes a batch. */
        default void onBufferSourceEndBatch(Object source) {}

        /** Returns {@code true} to veto vanilla HUD rendering (for example on a cached HUD hit). */
        default boolean onHudRenderHead(Object gui, Object arg) {
            return false;
        }

        /** Tail notification hook fired after HUD rendering completes. */
        default void onHudRenderTail(Object gui) {}

        /**
         * Runs accelerated light updates for {@code engine}. Returns a non-negative update count
         * when handled, or a negative value (default {@code -1}) to fall through to vanilla.
         */
        default int runLightUpdates(Object engine) {
            return -1;
        }

        /** Notification hook fired when a block position is queued for light re-evaluation. */
        default void onCheckLightBlock(Object engine, Object pos) {}

        /** Returns {@code true} to veto vanilla hopper push-items tick execution. */
        default boolean onHopperPushTick(Object level, Object pos, Object state, Object hopper) {
            return false;
        }

        /**
         * Looks up a cached recipe result. Returns a non-null {@link Optional} when handled, or
         * {@code null} to fall through to vanilla lookup. Any non-null value that is not an
         * {@link Optional} is treated as {@code null} by {@link VesselRuntime#onGetRecipeFor}.
         */
        default Object onGetRecipeFor(Object mgr, Object type, Object input, Object level) {
            return null;
        }

        /** Returns {@code true} to veto vanilla {@code GoalSelector.tick} execution. */
        default boolean onGoalSelectorTick(Object selector) {
            return false;
        }

        /** Returns {@code true} to veto vanilla entity section manager tick execution. */
        default boolean onEntitySectionTick(Object manager) {
            return false;
        }

        /** Returns {@code true} to skip vanilla block-entity rendering for {@code blockEntity}. */
        default boolean shouldSkipBlockEntityRender(Object blockEntity) {
            return false;
        }
    }

    /**
     * Compact mixed-radix state array shared across every state of a single block or fluid.
     *
     * <p>For standard Cartesian state definitions ({@code P_0 x P_1 x ... x P_{K-1}} with
     * row-major strides where the last property varies fastest), changing property {@code p} from
     * current value index {@code curV} to {@code newV} maps {@code stateIdx} to
     * {@code stateIdx + (newV - curV) * strides[p]} with zero allocations. Non-Cartesian state
     * definitions automatically fall back to a flat {@code N * sum(radices)} table.
     */
    public static final class SharedStateMatrix {
        /** Empty singleton shared by zero-state or empty-map definitions. */
        public static final SharedStateMatrix SINGLETON = new SharedStateMatrix(
            EMPTY_OBJECTS,
            EMPTY_OBJECTS,
            EMPTY_OBJECT_MATRIX,
            EMPTY_INTS,
            EMPTY_INTS,
            null,
            EMPTY_INTS,
            0
        );

        final int stateCount;
        // Normal (field-injected) matrices store strong references in states/fallbackFlat with zero
        // WeakReference overhead. Matrices stored inside stateFallbackCache switch once to
        // weakStates/weakFallbackFlat (published before clearing strong arrays) so a cache value
        // never retains its own weak holder key.
        private volatile Object[] states;
        private volatile WeakReference<Object>[] weakStates;
        final Object[] props;
        final Object[][] propValues;
        final int[] radices;
        final int[] strides;
        final int[] fallbackOffsets;
        final int fallbackRowStride;
        private volatile Object[] fallbackFlat;
        private volatile WeakReference<Object>[] weakFallbackFlat;

        SharedStateMatrix(
            Object[] states,
            Object[] props,
            Object[][] propValues,
            int[] radices,
            int[] strides,
            Object[] fallbackFlat,
            int[] fallbackOffsets,
            int fallbackRowStride
        ) {
            this.stateCount = states.length;
            this.states = states;
            this.props = props;
            this.propValues = propValues;
            this.radices = radices;
            this.strides = strides;
            this.fallbackFlat = fallbackFlat;
            this.fallbackOffsets = fallbackOffsets;
            this.fallbackRowStride = fallbackRowStride;
        }

        /** Creates a single-state matrix for a zero-property block or fluid (such as stone). */
        public static SharedStateMatrix ofSingleton(Object state) {
            Objects.requireNonNull(state, "state");
            return new SharedStateMatrix(
                new Object[] { state },
                EMPTY_OBJECTS,
                EMPTY_OBJECT_MATRIX,
                EMPTY_INTS,
                EMPTY_INTS,
                null,
                EMPTY_INTS,
                0
            );
        }

        /**
         * Creates a Cartesian matrix indexed by integer property/value indices (26.1.2 layout).
         *
         * <p>Defensive copies are made of {@code states} and {@code radices}. Passing an empty
         * {@code radices} array constructs a single-state matrix requiring {@code states.length == 1}.
         */
        public static SharedStateMatrix ofRadices(Object[] states, int... radices) {
            Objects.requireNonNull(states, "states");
            Objects.requireNonNull(radices, "radices");
            int n = radices.length;
            int[] copiedRadices = new int[n];
            int[] computedStrides = new int[n];
            int stateCount = computeStrides(radices, copiedRadices, computedStrides);
            Object[] copiedStates = copyAndValidateStates(states, stateCount);
            return new SharedStateMatrix(
                copiedStates,
                EMPTY_OBJECTS,
                EMPTY_OBJECT_MATRIX,
                copiedRadices,
                computedStrides,
                null,
                EMPTY_INTS,
                0
            );
        }

        /**
         * Creates a Cartesian matrix supporting both integer-index and property/value lookups
         * (1.21.1 layout).
         */
        public static SharedStateMatrix ofProperties(Object[] states, Object[] props, Object[][] propValues) {
            Objects.requireNonNull(states, "states");
            Objects.requireNonNull(props, "props");
            Objects.requireNonNull(propValues, "propValues");
            int k = props.length;
            if (propValues.length != k) {
                throw new IllegalArgumentException(
                    "propValues.length (" + propValues.length + ") != props.length (" + k + ")"
                );
            }
            Object[] copiedProps = new Object[k];
            Object[][] copiedValues = new Object[k][];
            int[] radices = new int[k];
            for (int p = 0; p < k; p++) {
                copiedProps[p] = Objects.requireNonNull(props[p], "props[" + p + "]");
                Object[] row = Objects.requireNonNull(propValues[p], "propValues[" + p + "]");
                if (row.length == 0) {
                    throw new IllegalArgumentException("propValues[" + p + "] must not be empty");
                }
                Object[] copiedRow = new Object[row.length];
                for (int v = 0; v < row.length; v++) {
                    copiedRow[v] = Objects.requireNonNull(row[v], "propValues[" + p + "][" + v + "]");
                }
                copiedValues[p] = copiedRow;
                radices[p] = copiedRow.length;
            }
            int[] computedStrides = new int[k];
            int stateCount = computeStrides(radices, radices, computedStrides);
            Object[] copiedStates = copyAndValidateStates(states, stateCount);
            return new SharedStateMatrix(
                copiedStates,
                copiedProps,
                copiedValues,
                radices,
                computedStrides,
                null,
                EMPTY_INTS,
                0
            );
        }

        /**
         * Builds a {@link SharedStateMatrix} from a {@code StateDefinition} map pairing each
         * state's property-value map ({@code Map<Property<?>, Comparable<?>>}) to its canonical
         * {@code StateHolder} instance.
         */
        public static SharedStateMatrix fromStateMap(Map<?, ?> fullMap) {
            if (fullMap == null || fullMap.isEmpty()) {
                return SINGLETON;
            }
            int entryCount = fullMap.size();
            List<Map<?, ?>> keys = new ArrayList<Map<?, ?>>(entryCount);
            Object[] rawStates = new Object[entryCount];
            int idx = 0;
            for (Map.Entry<?, ?> entry : fullMap.entrySet()) {
                Object rawKey = entry.getKey();
                if (!(rawKey instanceof Map<?, ?>)) {
                    throw new IllegalArgumentException(
                        "fullMap key at index " + idx + " must be a Map, got "
                            + (rawKey == null ? "null" : rawKey.getClass().getName())
                    );
                }
                Object state = entry.getValue();
                if (state == null) {
                    throw new NullPointerException("fullMap value at index " + idx + " must not be null");
                }
                keys.add((Map<?, ?>) rawKey);
                rawStates[idx++] = state;
            }
            entryCount = idx;
            if (entryCount == 0) {
                return SINGLETON;
            }

            // Collect canonical property list in first-seen order across all entries.
            List<Object> propList = new ArrayList<Object>();
            List<List<Object>> valueLists = new ArrayList<List<Object>>();
            Map<?, ?> firstKey = keys.get(0);
            for (Object prop : firstKey.keySet()) {
                if (prop == null) {
                    throw new NullPointerException("Property key in fullMap must not be null");
                }
                propList.add(prop);
                valueLists.add(new ArrayList<Object>());
            }
            boolean exactPropertySet = true;
            for (int i = 0; i < entryCount; i++) {
                Map<?, ?> keyMap = keys.get(i);
                if (keyMap.size() != propList.size()) {
                    exactPropertySet = false;
                }
                for (Map.Entry<?, ?> kv : keyMap.entrySet()) {
                    Object prop = Objects.requireNonNull(kv.getKey(), "Property key must not be null");
                    Object val = Objects.requireNonNull(kv.getValue(), "Property value must not be null");
                    int pIdx = findInList(propList, prop);
                    if (pIdx < 0) {
                        exactPropertySet = false;
                        pIdx = propList.size();
                        propList.add(prop);
                        valueLists.add(new ArrayList<Object>());
                    }
                    List<Object> vals = valueLists.get(pIdx);
                    if (findInList(vals, val) < 0) {
                        vals.add(val);
                    }
                }
            }

            int k = propList.size();
            if (k == 0) {
                if (entryCount != 1) {
                    throw new IllegalArgumentException(
                        "Zero-property state map must have 1 entry, got " + entryCount
                    );
                }
                return ofSingleton(rawStates[0]);
            }

            Object[] props = propList.toArray(new Object[k]);
            Object[][] propValues = new Object[k][];
            int[] radices = new int[k];
            for (int p = 0; p < k; p++) {
                List<Object> vals = valueLists.get(p);
                propValues[p] = vals.toArray(new Object[vals.size()]);
                radices[p] = propValues[p].length;
            }

            // Check whether entries form a complete, duplicate-free Cartesian product.
            long product = 1L;
            boolean productFits = true;
            int[] strides = new int[k];
            for (int p = k - 1; p >= 0; p--) {
                strides[p] = (int) product;
                product *= radices[p];
                if (product > Integer.MAX_VALUE) {
                    productFits = false;
                    break;
                }
            }

            if (exactPropertySet && productFits && product == (long) entryCount) {
                Object[] arranged = new Object[entryCount];
                boolean cartesian = true;
                for (int i = 0; i < entryCount; i++) {
                    Map<?, ?> keyMap = keys.get(i);
                    int flat = 0;
                    for (int p = 0; p < k; p++) {
                        Object val = keyMap.get(props[p]);
                        if (val == null) {
                            cartesian = false;
                            break;
                        }
                        int vIdx = findInArray(propValues[p], val);
                        if (vIdx < 0) {
                            cartesian = false;
                            break;
                        }
                        flat += vIdx * strides[p];
                    }
                    if (!cartesian || arranged[flat] != null) {
                        cartesian = false;
                        break;
                    }
                    arranged[flat] = rawStates[i];
                }
                if (cartesian) {
                    return new SharedStateMatrix(
                        arranged,
                        props,
                        propValues,
                        radices,
                        strides,
                        null,
                        EMPTY_INTS,
                        0
                    );
                }
            }

            // Non-Cartesian fallback: build flat N * sum(radices) neighbor table.
            int[] offsets = new int[k];
            int rowStride = computeOffsets(radices, offsets);
            long totalSlots = (long) entryCount * (long) rowStride;
            if (totalSlots > Integer.MAX_VALUE) {
                throw new IllegalArgumentException(
                    "Non-Cartesian fallback table overflows int: " + entryCount + " * " + rowStride
                );
            }
            Object[] fallback = new Object[(int) totalSlots];
            HashMap<Object, Object> probe = new HashMap<Object, Object>(k * 2);
            for (int i = 0; i < entryCount; i++) {
                Map<?, ?> keyMap = keys.get(i);
                int base = i * rowStride;
                for (int p = 0; p < k; p++) {
                    Object prop = props[p];
                    if (!keyMap.containsKey(prop)) {
                        continue;
                    }
                    Object curVal = keyMap.get(prop);
                    Object[] row = propValues[p];
                    int off = base + offsets[p];
                    for (int v = 0; v < row.length; v++) {
                        Object cand = row[v];
                        if (cand == curVal || cand.equals(curVal)) {
                            fallback[off + v] = rawStates[i];
                            continue;
                        }
                        probe.clear();
                        probe.putAll(keyMap);
                        probe.put(prop, cand);
                        fallback[off + v] = fullMap.get(probe);
                    }
                }
            }
            Object[] finalStates = (rawStates.length == entryCount)
                ? rawStates
                : Arrays.copyOf(rawStates, entryCount);
            return new SharedStateMatrix(
                finalStates,
                props,
                propValues,
                radices,
                EMPTY_INTS,
                fallback,
                offsets,
                rowStride
            );
        }

        /** Returns the number of properties represented by this matrix. */
        public int propertyCount() {
            return radices.length;
        }

        /** Returns the total number of states stored in this matrix. */
        public int stateCount() {
            return stateCount;
        }

        /** Returns {@code true} when lookups use pure mixed-radix arithmetic with no fallback table. */
        public boolean isCartesian() {
            if (this.fallbackFlat != null) {
                return false;
            }
            return this.weakFallbackFlat == null;
        }

        /** Returns the number of values for property {@code propIdx}. */
        public int radix(int propIdx) {
            checkPropIndex(propIdx);
            return radices[propIdx];
        }

        /** Returns the mixed-radix stride for property {@code propIdx}. */
        public int stride(int propIdx) {
            checkPropIndex(propIdx);
            if (!isCartesian() || strides.length == 0) {
                throw new UnsupportedOperationException("Non-Cartesian matrix has no mixed-radix strides");
            }
            return strides[propIdx];
        }

        /** Returns a defensive copy of the property radices array. */
        public int[] radices() {
            return radices.clone();
        }

        /** Returns a defensive copy of the mixed-radix strides array. */
        public int[] strides() {
            return strides.clone();
        }

        /** Returns the canonical state at flat index {@code stateIdx}. */
        public Object state(int stateIdx) {
            checkStateIndex(stateIdx);
            return readState(stateIdx);
        }

        /** Returns the value index of property {@code propIdx} encoded inside {@code stateIdx}. */
        public int valueIndex(int stateIdx, int propIdx) {
            checkStateIndex(stateIdx);
            checkPropIndex(propIdx);
            if (!isCartesian()) {
                throw new UnsupportedOperationException("valueIndex requires a Cartesian SharedStateMatrix");
            }
            return (stateIdx / strides[propIdx]) % radices[propIdx];
        }

        /**
         * Computes the flat neighbor state index when changing property {@code propIdx} of
         * {@code stateIdx} to {@code newValIdx}.
         */
        public int neighborIndex(int stateIdx, int propIdx, int newValIdx) {
            checkStateIndex(stateIdx);
            checkPropIndex(propIdx);
            if (!isCartesian()) {
                throw new UnsupportedOperationException("neighborIndex requires a Cartesian SharedStateMatrix");
            }
            int card = radices[propIdx];
            if (newValIdx < 0 || newValIdx >= card) {
                throw new IndexOutOfBoundsException(
                    "newValIdx=" + newValIdx + " out of bounds for radix " + card
                );
            }
            int stride = strides[propIdx];
            int curV = (stateIdx / stride) % card;
            return stateIdx + (newValIdx - curV) * stride;
        }

        /** Encodes a full tuple of property value indices into a flat Cartesian state index. */
        public int indexOf(int... valueIndices) {
            Objects.requireNonNull(valueIndices, "valueIndices");
            if (!isCartesian()) {
                throw new UnsupportedOperationException("indexOf requires a Cartesian SharedStateMatrix");
            }
            if (valueIndices.length != radices.length) {
                throw new IllegalArgumentException(
                    "valueIndices.length (" + valueIndices.length + ") != propertyCount (" + radices.length + ")"
                );
            }
            int index = 0;
            for (int p = 0; p < radices.length; p++) {
                int v = valueIndices[p];
                int card = radices[p];
                if (v < 0 || v >= card) {
                    throw new IndexOutOfBoundsException(
                        "valueIndices[" + p + "]=" + v + " out of bounds for radix " + card
                    );
                }
                index += v * strides[p];
            }
            return index;
        }

        /** Decodes a flat Cartesian {@code stateIdx} into its property value indices. */
        public int[] decode(int stateIdx) {
            checkStateIndex(stateIdx);
            if (!isCartesian()) {
                throw new UnsupportedOperationException("decode requires a Cartesian SharedStateMatrix");
            }
            int[] out = new int[radices.length];
            for (int p = 0; p < radices.length; p++) {
                out[p] = (stateIdx / strides[p]) % radices[p];
            }
            return out;
        }

        /**
         * Returns the neighbor state for {@code (stateIdx, propIdx, newValIdx)} with zero
         * allocation.
         */
        public Object getNeighbor(int stateIdx, int propIdx, int newValIdx) {
            if (stateIdx < 0 || stateIdx >= stateCount) {
                throw new IndexOutOfBoundsException(
                    "stateIdx=" + stateIdx + " out of bounds for stateCount " + stateCount
                );
            }
            if (propIdx < 0 || propIdx >= radices.length) {
                throw new IndexOutOfBoundsException(
                    "propIdx=" + propIdx + " out of bounds for propertyCount " + radices.length
                );
            }
            int card = radices[propIdx];
            if (newValIdx < 0 || newValIdx >= card) {
                throw new IndexOutOfBoundsException(
                    "newValIdx=" + newValIdx + " out of bounds for radix " + card
                );
            }
            Object[] fb = this.fallbackFlat;
            if (fb != null) {
                return fb[stateIdx * fallbackRowStride + fallbackOffsets[propIdx] + newValIdx];
            }
            WeakReference<Object>[] wfb = this.weakFallbackFlat;
            if (wfb != null) {
                WeakReference<Object> ref = wfb[stateIdx * fallbackRowStride + fallbackOffsets[propIdx] + newValIdx];
                return ref == null ? null : ref.get();
            }
            int stride = strides[propIdx];
            int curV = (stateIdx / stride) % card;
            return readState(stateIdx + (newValIdx - curV) * stride);
        }

        /**
         * Returns the neighbor state for {@code (stateIdx, prop, val)} matching vanilla
         * {@code Table.get(prop, val)} semantics (returns {@code null} if {@code prop} or
         * {@code val} is absent or {@code null}).
         */
        public Object getNeighborByProperty(int stateIdx, Object prop, Object val) {
            if (prop == null || val == null || stateIdx < 0 || stateIdx >= stateCount) {
                return null;
            }
            int propIdx = findInArray(props, prop);
            if (propIdx < 0) {
                return null;
            }
            int valIdx = findInArray(propValues[propIdx], val);
            if (valIdx < 0) {
                return null;
            }
            Object[] fb = this.fallbackFlat;
            if (fb != null) {
                return fb[stateIdx * fallbackRowStride + fallbackOffsets[propIdx] + valIdx];
            }
            WeakReference<Object>[] wfb = this.weakFallbackFlat;
            if (wfb != null) {
                WeakReference<Object> ref = wfb[stateIdx * fallbackRowStride + fallbackOffsets[propIdx] + valIdx];
                return ref == null ? null : ref.get();
            }
            int stride = strides[propIdx];
            int curV = (stateIdx / stride) % radices[propIdx];
            return readState(stateIdx + (valIdx - curV) * stride);
        }

        /** Returns the index of {@code prop} (identity first, then {@code equals}), or {@code -1}. */
        public int propertyIndex(Object prop) {
            return prop == null ? -1 : findInArray(props, prop);
        }

        /** Returns the index of {@code val} within property {@code propIdx}, or {@code -1}. */
        public int propertyValueIndex(int propIdx, Object val) {
            checkPropIndex(propIdx);
            if (val == null || propIdx >= propValues.length) {
                return -1;
            }
            return findInArray(propValues[propIdx], val);
        }

        /** Returns the flat index of {@code state} by reference identity, or {@code -1}. */
        public int indexOfState(Object state) {
            if (state == null) {
                return -1;
            }
            for (int i = 0; i < stateCount; i++) {
                if (readState(i) == state) {
                    return i;
                }
            }
            return -1;
        }

        boolean isWeakBacked() {
            return this.states == null;
        }

        boolean isNeighborCleared(int stateIdx, int propIdx, int valIdx) {
            if (stateIdx < 0 || stateIdx >= stateCount || this.fallbackFlat != null) {
                return false;
            }
            WeakReference<Object>[] wfb = this.weakFallbackFlat;
            if (wfb != null) {
                WeakReference<Object> ref = wfb[stateIdx * fallbackRowStride + fallbackOffsets[propIdx] + valIdx];
                return ref != null && ref.get() == null;
            }
            if (this.states != null) {
                return false;
            }
            int stride = strides[propIdx];
            int curV = (stateIdx / stride) % radices[propIdx];
            WeakReference<Object> ref = this.weakStates[stateIdx + (valIdx - curV) * stride];
            return ref != null && ref.get() == null;
        }

        Object readState(int idx) {
            Object[] strong = this.states;
            if (strong != null) {
                return strong[idx];
            }
            WeakReference<Object> ref = this.weakStates[idx];
            return ref == null ? null : ref.get();
        }

        synchronized void writeState(int idx, Object value) {
            Object[] strong = this.states;
            if (strong != null) {
                strong[idx] = value;
                return;
            }
            this.weakStates[idx] = value == null ? null : new WeakReference<Object>(value);
        }

        synchronized void installFallbackFlat(Object[] fb) {
            if (this.weakStates != null) {
                this.weakFallbackFlat = toWeakArray(fb);
                this.fallbackFlat = null;
            } else {
                this.fallbackFlat = fb;
            }
        }

        synchronized void writeFallback(int slot, Object value) {
            WeakReference<Object>[] wfb = this.weakFallbackFlat;
            if (wfb != null) {
                wfb[slot] = value == null ? null : new WeakReference<Object>(value);
                return;
            }
            this.fallbackFlat[slot] = value;
        }

        void makeWeakBacked() {
            if (this.states == null || this.stateCount == 0) {
                return;
            }
            synchronized (this) {
                Object[] strong = this.states;
                if (strong == null) {
                    return;
                }
                Object[] strongFb = this.fallbackFlat;
                if (strongFb != null) {
                    this.weakFallbackFlat = toWeakArray(strongFb);
                    this.fallbackFlat = null;
                }
                this.weakStates = toWeakArray(strong);
                this.states = null;
            }
        }

        private static WeakReference<Object>[] toWeakArray(Object[] src) {
            @SuppressWarnings("unchecked")
            WeakReference<Object>[] out = (WeakReference<Object>[]) new WeakReference<?>[src.length];
            for (int i = 0; i < src.length; i++) {
                Object v = src[i];
                if (v != null) {
                    out[i] = new WeakReference<Object>(v);
                }
            }
            return out;
        }

        private void checkStateIndex(int stateIdx) {
            if (stateIdx < 0 || stateIdx >= stateCount) {
                throw new IndexOutOfBoundsException(
                    "stateIdx=" + stateIdx + " out of bounds for stateCount " + stateCount
                );
            }
        }

        private void checkPropIndex(int propIdx) {
            if (propIdx < 0 || propIdx >= radices.length) {
                throw new IndexOutOfBoundsException(
                    "propIdx=" + propIdx + " out of bounds for propertyCount " + radices.length
                );
            }
        }
    }

    // -------------------------------------------------------------------------
    // 1. StateHolder compact shared neighbor matrix entrypoints (MCPT1 + 5A.1)
    // -------------------------------------------------------------------------

    /**
     * Installs a shared compact {@link SharedStateMatrix} for a 1.21.1 {@code StateHolder}
     * ({@code populateNeighbours(Map)}). Exact {@code spec.blood} descriptor:
     * {@code (Ljava/lang/Object;Ljava/util/Map;)V}.
     */
    public static void installCompactNeighbours(Object self, Map<?, ?> fullMap) {
        installCompactNeighbours(self, null, fullMap);
    }

    /**
     * Three-argument overload accepting {@code StateHolder.values} ({@code ownValues}) alongside
     * the shared {@code fullMap}. Descriptor: {@code (Ljava/lang/Object;Ljava/util/Map;Ljava/util/Map;)V}.
     */
    public static void installCompactNeighbours(Object self, Map<?, ?> ownValues, Map<?, ?> fullMap) {
        if (self == null) {
            return;
        }
        if (fullMap == null || fullMap.isEmpty()) {
            bindStateSlot(self, SharedStateMatrix.SINGLETON, 0);
            return;
        }
        Builder121 builder = STATE_BUILDER_121.get();
        if (builder == null || builder.fullMapRef.get() != fullMap) {
            builder = new Builder121(fullMap);
            STATE_BUILDER_121.set(builder);
        }
        Integer idxObj = builder.indexByState.get(self);
        if (idxObj == null) {
            throw new IllegalArgumentException("StateHolder instance not found in fullMap values");
        }
        int stateIdx = idxObj.intValue();
        SharedStateMatrix matrix = builder.matrix;
        if (builder.markAssigned(stateIdx)) {
            STATE_BUILDER_121.remove();
        }
        bindStateSlot(self, matrix, stateIdx);
    }

    /**
     * Installs a shared compact {@link SharedStateMatrix} for a 26.1.2 {@code StateHolder}
     * ({@code initializeNeighbors(Object[][])}). Exact {@code spec.blood} descriptor:
     * {@code (Ljava/lang/Object;[[Ljava/lang/Object;)V}.
     */
    public static void installCompactNeighborMatrix(Object self, Object[][] neighbors) {
        installCompactNeighborMatrix(self, null, neighbors);
    }

    /**
     * Three-argument overload accepting {@code StateHolder.owner} alongside {@code neighbors}.
     * Descriptor: {@code (Ljava/lang/Object;Ljava/lang/Object;[[Ljava/lang/Object;)V}.
     */
    public static void installCompactNeighborMatrix(Object self, Object owner, Object[][] neighbors) {
        if (self == null) {
            return;
        }
        if (neighbors == null || neighbors.length == 0) {
            bindStateSlot(self, SharedStateMatrix.ofSingleton(self), 0);
            return;
        }
        int k = neighbors.length;
        int[] radices = new int[k];
        for (int p = 0; p < k; p++) {
            Object[] row = neighbors[p];
            if (row == null || row.length == 0) {
                throw new IllegalArgumentException("neighbors[" + p + "] must be non-null and non-empty");
            }
            radices[p] = row.length;
        }
        Builder26 builder = STATE_BUILDER_26.get();
        if (builder == null || !builder.matches(owner, self, radices)) {
            builder = new Builder26(owner, radices);
            STATE_BUILDER_26.set(builder);
        }
        int stateIdx = builder.accept(self, neighbors);
        SharedStateMatrix matrix = builder.matrix;
        if (builder.assignedCount >= builder.totalStates) {
            STATE_BUILDER_26.remove();
        }
        bindStateSlot(self, matrix, stateIdx);
    }

    /**
     * Looks up a neighbor state by property and value object (1.21.1 {@code setValue} /
     * {@code trySetValue}). Descriptor:
     * {@code (Ljava/lang/Object;ILjava/lang/Object;Ljava/lang/Object;)Ljava/lang/Object;}.
     */
    public static Object lookupNeighbour(Object matrixObj, int stateIdx, Object prop, Object val) {
        if (matrixObj == null) {
            return null;
        }
        return ((SharedStateMatrix) matrixObj).getNeighborByProperty(stateIdx, prop, val);
    }

    /**
     * Looks up a neighbor state for a 1.21.1 {@code StateHolder} instance from the fallback
     * weak-identity cache populated by {@link #installCompactNeighbours(Object, Map)} when
     * {@link #stateFieldBinder} is {@code null}.
     *
     * <p>Returns {@code null} if {@code self} is unbound or does not own {@code prop} (so the
     * caller can fall through to vanilla {@code setValue}/{@code trySetValue} handling). Throws
     * {@link IllegalArgumentException} if {@code prop} belongs to {@code self}'s matrix but
     * {@code val} is absent or {@code null}, matching vanilla {@code StateHolder} semantics
     * without touching an unpopulated legacy {@code Table} field. Descriptor:
     * {@code (Ljava/lang/Object;Ljava/lang/Object;Ljava/lang/Object;)Ljava/lang/Object;}.
     */
    public static Object lookupNeighbour(Object self, Object prop, Object val) {
        if (self == null || prop == null) {
            return null;
        }
        SharedStateMatrix matrix = null;
        int stateIdx = -1;
        StateFieldBinder binder = stateFieldBinder;
        if (binder == DEFAULT_STATE_FIELD_BINDER) {
            StateClassBinding binding = STATE_BINDINGS.get(self.getClass());
            if (binding.mode == StateClassBinding.MODE_PAIR) {
                matrix = binding.readMatrix(self);
                if (matrix == null) {
                    return null;
                }
                stateIdx = binding.readIndex(self);
            } else if (binding.mode == StateClassBinding.MODE_SLOT) {
                StateSlot slot = binding.readSlot(self);
                if (slot == null) {
                    return null;
                }
                matrix = slot.matrix;
                stateIdx = slot.stateIndex;
            }
        }
        if (matrix == null) {
            StateSlot slot = getFallbackStateSlot(self);
            if (slot == null) {
                return null;
            }
            matrix = slot.matrix;
            stateIdx = slot.stateIndex;
        }
        Object neighbor = matrix.getNeighborByProperty(stateIdx, prop, val);
        if (neighbor != null) {
            return neighbor;
        }
        int propIdx = matrix.propertyIndex(prop);
        if (propIdx >= 0) {
            if (val != null && matrix.isWeakBacked()) {
                int valIdx = matrix.propertyValueIndex(propIdx, val);
                if (valIdx >= 0 && matrix.isNeighborCleared(stateIdx, propIdx, valIdx)) {
                    return null;
                }
            }
            throw new IllegalArgumentException(
                "Cannot set property " + prop + " to " + val + " on " + self
            );
        }
        return null;
    }

    /**
     * Looks up a neighbor state by integer property and value indices (26.1.2
     * {@code setValueInternal}). Descriptor: {@code (Ljava/lang/Object;III)Ljava/lang/Object;}.
     */
    public static Object lookupNeighborMatrix(Object matrixObj, int stateIdx, int propIdx, int valIdx) {
        SharedStateMatrix matrix = (SharedStateMatrix) Objects.requireNonNull(matrixObj, "matrix");
        return matrix.getNeighbor(stateIdx, propIdx, valIdx);
    }

    /**
     * Returns the {@link SharedStateMatrix} bound to {@code stateHolder} via injected fields (when
     * {@link #DEFAULT_STATE_FIELD_BINDER} is active) or the fallback weak-identity cache, or
     * {@code null} if unbound.
     */
    public static SharedStateMatrix installedMatrixOf(Object stateHolder) {
        if (stateHolder == null) {
            return null;
        }
        if (stateFieldBinder == DEFAULT_STATE_FIELD_BINDER) {
            StateClassBinding binding = STATE_BINDINGS.get(stateHolder.getClass());
            if (binding.mode == StateClassBinding.MODE_PAIR) {
                return binding.readMatrix(stateHolder);
            }
            if (binding.mode == StateClassBinding.MODE_SLOT) {
                StateSlot slot = binding.readSlot(stateHolder);
                return slot == null ? null : slot.matrix;
            }
        }
        StateSlot slot = getFallbackStateSlot(stateHolder);
        return slot == null ? null : slot.matrix;
    }

    /**
     * Returns the flat state index bound to {@code stateHolder} via injected fields (when
     * {@link #DEFAULT_STATE_FIELD_BINDER} is active) or the fallback weak-identity cache, or
     * {@code -1} if unbound.
     */
    public static int installedStateIndexOf(Object stateHolder) {
        if (stateHolder == null) {
            return -1;
        }
        if (stateFieldBinder == DEFAULT_STATE_FIELD_BINDER) {
            StateClassBinding binding = STATE_BINDINGS.get(stateHolder.getClass());
            if (binding.mode == StateClassBinding.MODE_PAIR) {
                return binding.readMatrix(stateHolder) == null ? -1 : binding.readIndex(stateHolder);
            }
            if (binding.mode == StateClassBinding.MODE_SLOT) {
                StateSlot slot = binding.readSlot(stateHolder);
                return slot == null ? -1 : slot.stateIndex;
            }
        }
        StateSlot slot = getFallbackStateSlot(stateHolder);
        return slot == null ? -1 : slot.stateIndex;
    }

    /** Clears the fallback weak-identity state cache and calling-thread assembly builders. */
    public static void clearInstalledStateFallbackForTest() {
        synchronized (STATE_FALLBACK_LOCK) {
            stateFallbackCache = null;
        }
        STATE_BUILDER_121.remove();
        STATE_BUILDER_26.remove();
    }

    private static void bindStateSlot(Object self, SharedStateMatrix matrix, int stateIdx) {
        StateFieldBinder binder = stateFieldBinder;
        if (binder != null) {
            binder.bind(self, matrix, stateIdx);
            return;
        }
        putFallbackStateSlot(self, matrix, stateIdx);
    }

    private static void putFallbackStateSlot(Object self, SharedStateMatrix matrix, int stateIdx) {
        WEAK_KEY_FALLBACKS.incrementAndGet();
        if (matrix != null) {
            // Break the value -> matrix -> states -> key cycle so un-injected holders (including
            // singletons) remain eligible for GC without waiting for explicit shutdown cleanup.
            matrix.makeWeakBacked();
        }
        WeakIdentityCache<StateSlot> cache = stateFallbackCache;
        if (cache == null) {
            synchronized (STATE_FALLBACK_LOCK) {
                cache = stateFallbackCache;
                if (cache == null) {
                    cache = new WeakIdentityCache<StateSlot>();
                    stateFallbackCache = cache;
                }
            }
        }
        cache.put(self, new StateSlot(matrix, stateIdx));
    }

    private static void expungeStateFallbackCache() {
        WeakIdentityCache<StateSlot> cache = stateFallbackCache;
        if (cache != null) {
            cache.expunge();
        }
    }

    private static StateSlot getFallbackStateSlot(Object stateHolder) {
        if (stateHolder == null) {
            return null;
        }
        WeakIdentityCache<StateSlot> cache = stateFallbackCache;
        if (cache == null) {
            return null;
        }
        WEAK_KEY_FALLBACKS.incrementAndGet();
        return cache.get(stateHolder);
    }

    // -------------------------------------------------------------------------
    // 2. Reload-scoped quad and shape deduplication (MCPT1 + 5A.2)
    // -------------------------------------------------------------------------

    /**
     * Opens a fresh reload-scoped deduplication window backed by new concurrent tables.
     * Any prior active tables are replaced and become eligible for garbage collection.
     */
    public static void beginReload() {
        synchronized (RELOAD_LOCK) {
            // Publish pools before clearing bootShapePoolOpen so lock-free SHAPE_POOL reads in
            // internVoxelShape never observe both null SHAPE_POOL and false bootShapePoolOpen.
            QUAD_POOL = new ConcurrentHashMap<IntArrayKey, int[]>();
            BAKED_QUAD_POOL = new ConcurrentHashMap<Object, Object>();
            SHAPE_POOL = new ConcurrentHashMap<Object, Object>();
            VERTEX_INTERN_POOL = new WeakIntArrayPool();
            bootShapePoolOpen = false;
        }
    }

    /**
     * Closes the active reload-scoped (and initial boot) deduplication window by setting
     * {@code QUAD_POOL}, {@code BAKED_QUAD_POOL}, {@code SHAPE_POOL}, and the weak vertex intern
     * pool to {@code null} so zero bytes are retained during gameplay, clears calling-thread
     * builders, and bumps the renderer cache epoch. Atomic counters remain readable. Safe to call
     * repeatedly.
     *
     * <p>Exact {@code spec.blood} descriptor: {@code ()V}.
     */
    public static void endReload() {
        synchronized (RELOAD_LOCK) {
            // Clear bootShapePoolOpen before nulling SHAPE_POOL so concurrent internVoxelShape
            // calls cannot observe a null SHAPE_POOL and lazily re-open the boot pool.
            bootShapePoolOpen = false;
            QUAD_POOL = null;
            BAKED_QUAD_POOL = null;
            SHAPE_POOL = null;
            VERTEX_INTERN_POOL = null;
        }
        SHAPE_BUFFER_GENERATION.incrementAndGet();
        SHAPE_BUFFER.remove();
        STATE_BUILDER_121.remove();
        STATE_BUILDER_26.remove();
        expungeStateFallbackCache();
        bumpRendererEpoch();
    }

    /**
     * Resource-reload cleanup hook. Clears all reload-scoped deduplication pools (including the
     * weak vertex intern pool) and bumps the global renderer cache epoch so zero entries remain
     * retained after reload completion.
     */
    public static void onResourceReload() {
        endReload();
    }

    /**
     * World-unload cleanup hook. Releases the weak vertex intern pool and calling-thread state
     * assembly builders without disturbing active static state bindings or telemetry counters.
     */
    public static void onWorldUnload() {
        synchronized (RELOAD_LOCK) {
            VERTEX_INTERN_POOL = null;
        }
        STATE_BUILDER_121.remove();
        STATE_BUILDER_26.remove();
        expungeStateFallbackCache();
    }

    /**
     * Shutdown cleanup hook. Clears all reload-scoped deduplication pools, the weak-identity state
     * fallback cache, renderer fallback caches (via epoch bump), the bootstrap render-gate and
     * hot-loop gate adapters, thread-local assembly builders, and any pending deferred
     * {@code DataFixers} optimize types.
     */
    public static void onShutdown() {
        renderGateAdapter = null;
        hotLoopGate = null;
        synchronized (SECTION_TASK_LISTENERS_LOCK) {
            sectionTaskListeners = EMPTY_SECTION_TASK_LISTENERS;
        }
        endReload();
        clearInstalledStateFallbackForTest();
        synchronized (DFU_LOCK) {
            pendingOptimizeTypes = Collections.emptySet();
        }
    }

    /**
     * Full runtime reset for isolated host restarts or tests. Performs {@link #onShutdown()},
     * restores all six adapter hooks and renderer member names to their built-in defaults, and
     * resets telemetry counters, error state, and lazy {@code DataFixers} state.
     */
    public static void reset() {
        onShutdown();
        rendererMembers = RendererMemberConfig.DEFAULT;
        installDefaultHooks();
        resetDedupCounters();
        resetErrorsForTest();
        resetLazyDataFixerForTest();
    }

    /** Restores all six adapter hook fields to their non-null built-in {@code DEFAULT_*} values. */
    public static void installDefaultHooks() {
        stateFieldBinder = DEFAULT_STATE_FIELD_BINDER;
        quadKeyExtractor = DEFAULT_QUAD_KEY_EXTRACTOR;
        shapeKeyExtractor = DEFAULT_SHAPE_KEY_EXTRACTOR;
        entityRendererCache = DEFAULT_ENTITY_RENDERER_CACHE;
        blockEntityRendererCache = DEFAULT_BLOCK_ENTITY_RENDERER_CACHE;
        terrainDrawHandler = DEFAULT_TERRAIN_DRAW_HANDLER;
    }

    /**
     * Convenience installer for {@code HostCoreRuntime} to register all six adapter hooks at once.
     * Any {@code null} argument selects the corresponding non-null built-in {@code DEFAULT_*} hook.
     */
    public static void install(
        StateFieldBinder stateBinder,
        StructuralKeyExtractor quadExtractor,
        StructuralKeyExtractor shapeExtractor,
        RendererCacheAdapter entityCache,
        RendererCacheAdapter blockEntityCache,
        TerrainDrawHandler terrainHandler
    ) {
        stateFieldBinder = stateBinder != null ? stateBinder : DEFAULT_STATE_FIELD_BINDER;
        quadKeyExtractor = quadExtractor != null ? quadExtractor : DEFAULT_QUAD_KEY_EXTRACTOR;
        shapeKeyExtractor = shapeExtractor != null ? shapeExtractor : DEFAULT_SHAPE_KEY_EXTRACTOR;
        entityRendererCache = entityCache != null ? entityCache : DEFAULT_ENTITY_RENDERER_CACHE;
        blockEntityRendererCache = blockEntityCache != null ? blockEntityCache : DEFAULT_BLOCK_ENTITY_RENDERER_CACHE;
        terrainDrawHandler = terrainHandler != null ? terrainHandler : DEFAULT_TERRAIN_DRAW_HANDLER;
    }

    /** Returns {@code true} when a reload deduplication window is currently active. */
    public static boolean isReloadActive() {
        return QUAD_POOL != null;
    }

    /** Returns {@code true} if any reload-scoped deduplication pool reference is non-null. */
    public static boolean hasRetainedPools() {
        return QUAD_POOL != null
            || BAKED_QUAD_POOL != null
            || SHAPE_POOL != null
            || VERTEX_INTERN_POOL != null;
    }

    /**
     * Deduplicates an immutable {@code int[]} quad vertex buffer by structural content while a
     * reload window is active. Returns {@code vertices} untouched when {@code null} or outside
     * a reload window.
     */
    public static int[] dedupQuad(int[] vertices) {
        if (vertices == null) {
            return null;
        }
        ConcurrentHashMap<IntArrayKey, int[]> pool = QUAD_POOL;
        if (pool == null) {
            return vertices;
        }
        IntArrayKey key = new IntArrayKey(vertices);
        int[] existing = pool.get(key);
        if (existing == null) {
            existing = pool.putIfAbsent(key, vertices);
            if (existing == null) {
                INTERNED_COUNT.incrementAndGet();
                QUAD_DEDUP_MISSES.incrementAndGet();
                return vertices;
            }
        }
        DEDUP_HITS.incrementAndGet();
        QUAD_DEDUP_HITS.incrementAndGet();
        if (existing != vertices) {
            BYTES_SAVED.addAndGet(estimatedIntArrayBytes(vertices.length));
        }
        return existing;
    }

    /**
     * Deduplicates a {@code VoxelShape} (or arbitrary immutable value object) while a reload
     * window is active, using {@link #shapeKeyExtractor} when installed or value
     * {@code hashCode}/{@code equals} otherwise. Preserves runtime subclass compatibility so
     * caller {@code CHECKCAST} instructions cannot fail.
     */
    public static Object dedupShape(Object shape) {
        return dedupShapeInternal(shape, false);
    }

    private static Object dedupShapeInternal(Object shape, boolean allowBootOpen) {
        if (shape == null) {
            return null;
        }
        ConcurrentHashMap<Object, Object> pool = getOrOpenShapePool(allowBootOpen);
        if (pool == null) {
            return shape;
        }
        int maxEntries = (allowBootOpen && QUAD_POOL == null) ? BOOT_SHAPE_CAP : 0;
        StructuralKeyExtractor extractor = shapeKeyExtractor;
        if (extractor == DEFAULT_SHAPE_KEY_EXTRACTOR) {
            return dedupShapeDefault(pool, shape, maxEntries);
        }
        Object key = extractStructuralKey(extractor, shape, "dedupShape");
        if (key == null) {
            SHAPE_DEDUP_MISSES.incrementAndGet();
            return shape;
        }
        return internInPool(pool, key, shape, SHAPE_DEDUP_HITS, SHAPE_DEDUP_MISSES, maxEntries);
    }

    private static ConcurrentHashMap<Object, Object> getOrOpenShapePool(boolean allowBootOpen) {
        if (!allowBootOpen) {
            return QUAD_POOL != null ? SHAPE_POOL : null;
        }
        ConcurrentHashMap<Object, Object> pool = SHAPE_POOL;
        if (pool != null || !bootShapePoolOpen) {
            return pool;
        }
        synchronized (RELOAD_LOCK) {
            pool = SHAPE_POOL;
            if (pool == null && bootShapePoolOpen) {
                pool = new ConcurrentHashMap<Object, Object>();
                SHAPE_POOL = pool;
            }
            return pool;
        }
    }

    private static Object dedupShapeDefault(
        ConcurrentHashMap<Object, Object> pool,
        Object shape,
        int maxEntries
    ) {
        Class<?> cls = shape.getClass();
        ShapeClassLayout layout = SHAPE_LAYOUTS.get(cls);
        if (layout.mode == ShapeClassLayout.MODE_VALUE) {
            return internInPool(pool, shape, shape, SHAPE_DEDUP_HITS, SHAPE_DEDUP_MISSES, maxEntries);
        }
        if (layout.mode == ShapeClassLayout.MODE_UNSUPPORTED) {
            SHAPE_DEDUP_MISSES.incrementAndGet();
            return shape;
        }
        ShapeBuffer buf = SHAPE_BUFFER.get();
        buf.begin(cls);
        try {
            if (!buf.encodeRoot(shape, layout)) {
                SHAPE_DEDUP_MISSES.incrementAndGet();
                return shape;
            }
            buf.finishHash();
            Object existing = pool.get(buf);
            if (existing == null) {
                if (maxEntries > 0 && pool.mappingCount() >= maxEntries) {
                    SHAPE_DEDUP_MISSES.incrementAndGet();
                    return shape;
                }
                VoxelShapeKey key = buf.snapshot();
                existing = pool.putIfAbsent(key, shape);
                if (existing == null) {
                    INTERNED_COUNT.incrementAndGet();
                    SHAPE_DEDUP_MISSES.incrementAndGet();
                    return shape;
                }
            }
            if (!cls.isInstance(existing)) {
                SHAPE_DEDUP_MISSES.incrementAndGet();
                return shape;
            }
            DEDUP_HITS.incrementAndGet();
            SHAPE_DEDUP_HITS.incrementAndGet();
            if (existing != shape) {
                BYTES_SAVED.addAndGet(estimatedObjectBytes(shape));
            }
            return existing;
        } catch (Throwable t) {
            reportError("dedupShape", t);
            if (t instanceof VirtualMachineError) {
                throw (VirtualMachineError) t;
            }
            SHAPE_DEDUP_MISSES.incrementAndGet();
            return shape;
        } finally {
            buf.clearRefs();
        }
    }

    /**
     * Canonicalizes a {@code BakedQuad} returned by {@code FaceBakery.bakeQuad} during reload.
     * Exact {@code spec.blood} descriptor: {@code (Ljava/lang/Object;)Ljava/lang/Object;}.
     */
    public static Object internBakedQuad(Object quad) {
        if (quad == null) {
            return null;
        }
        if (quad instanceof int[]) {
            return dedupQuad((int[]) quad);
        }
        ConcurrentHashMap<Object, Object> pool = BAKED_QUAD_POOL;
        if (pool == null) {
            return quad;
        }
        Object key = extractStructuralKey(quadKeyExtractor, quad, "internBakedQuad");
        if (key == null) {
            QUAD_DEDUP_MISSES.incrementAndGet();
            return quad;
        }
        return internInPool(pool, key, quad, QUAD_DEDUP_HITS, QUAD_DEDUP_MISSES, 0);
    }

    /**
     * Canonicalizes a {@code VoxelShape} returned by {@code Shapes.create} or
     * {@code VoxelShape.optimize} during initial boot (lazily opening a bounded pool capped at
     * {@value #BOOT_SHAPE_CAP} entries until {@link #beginReload()} or {@link #endReload()}) and
     * during active reload windows. Returns {@code shape} untouched once {@link #endReload()}
     * closes the pool. Exact {@code spec.blood} descriptor:
     * {@code (Ljava/lang/Object;)Ljava/lang/Object;}.
     */
    public static Object internVoxelShape(Object shape) {
        return dedupShapeInternal(shape, true);
    }

    /** Returns the cumulative number of distinct canonical entries inserted across reloads. */
    public static long internedCount() {
        return INTERNED_COUNT.get();
    }

    /** Returns the cumulative number of reload lookups satisfied by an existing canonical entry. */
    public static long dedupHits() {
        return DEDUP_HITS.get();
    }

    /** Returns the conservative cumulative JVM heap bytes saved by deduplicating distinct objects. */
    public static long bytesSaved() {
        return BYTES_SAVED.get();
    }

    /** Returns the cumulative number of quad ({@code int[]} and {@code BakedQuad}) dedup hits. */
    public static long quadDedupHits() {
        return QUAD_DEDUP_HITS.get();
    }

    /** Returns the cumulative number of quad ({@code int[]} and {@code BakedQuad}) dedup misses. */
    public static long quadDedupMisses() {
        return QUAD_DEDUP_MISSES.get();
    }

    /** Returns the cumulative number of {@code VoxelShape} dedup hits. */
    public static long shapeDedupHits() {
        return SHAPE_DEDUP_HITS.get();
    }

    /** Returns the cumulative number of {@code VoxelShape} dedup misses. */
    public static long shapeDedupMisses() {
        return SHAPE_DEDUP_MISSES.get();
    }

    /** Returns the cumulative number of duplicate {@code int[]} vertex arrays interned in-place. */
    public static long vertexInternHits() {
        return VERTEX_INTERN_HITS.get();
    }

    /**
     * Returns the cumulative number of times state-holder or renderer-cache operations fell back
     * to a weak-identity map instead of reading/writing injected {@code marrow$*} fields directly.
     */
    public static long weakKeyFallbacks() {
        return WEAK_KEY_FALLBACKS.get();
    }

    /**
     * Returns the cumulative number of {@code WeakIdentityKey} instances allocated (only on map
     * insertions; lookups reuse a per-thread zero-allocation identity probe).
     */
    public static long weakKeyAllocations() {
        return WEAK_KEY_ALLOCATIONS.get();
    }

    /** Returns the number of entries currently retained in the quad vertex pool. */
    public static long retainedQuadCount() {
        ConcurrentHashMap<IntArrayKey, int[]> pool = QUAD_POOL;
        return pool == null ? 0L : pool.mappingCount();
    }

    /** Returns the number of entries currently retained in the baked-quad object pool. */
    public static long retainedBakedQuadCount() {
        ConcurrentHashMap<Object, Object> pool = BAKED_QUAD_POOL;
        return pool == null ? 0L : pool.mappingCount();
    }

    /** Returns the number of entries currently retained in the shape pool. */
    public static long retainedShapeCount() {
        ConcurrentHashMap<Object, Object> pool = SHAPE_POOL;
        return pool == null ? 0L : pool.mappingCount();
    }

    /** Returns the number of live entries currently retained in the weak vertex intern pool. */
    public static long retainedVertexCount() {
        WeakIntArrayPool pool = VERTEX_INTERN_POOL;
        return pool == null ? 0L : pool.size();
    }

    /** Returns the total number of entries currently retained across all reload-scoped pools. */
    public static long retainedEntryCount() {
        return retainedQuadCount()
            + retainedBakedQuadCount()
            + retainedShapeCount()
            + retainedVertexCount();
    }

    /** Resets all deduplication and weak-key fallback telemetry counters to {@code 0}. */
    public static void resetDedupCounters() {
        INTERNED_COUNT.set(0L);
        DEDUP_HITS.set(0L);
        BYTES_SAVED.set(0L);
        QUAD_DEDUP_HITS.set(0L);
        QUAD_DEDUP_MISSES.set(0L);
        SHAPE_DEDUP_HITS.set(0L);
        SHAPE_DEDUP_MISSES.set(0L);
        VERTEX_INTERN_HITS.set(0L);
        WEAK_KEY_FALLBACKS.set(0L);
        WEAK_KEY_ALLOCATIONS.set(0L);
    }

    private static Object extractStructuralKey(StructuralKeyExtractor extractor, Object value, String hook) {
        if (extractor == null) {
            return value;
        }
        try {
            return extractor.extractKey(value);
        } catch (Throwable t) {
            reportError(hook, t);
            if (t instanceof VirtualMachineError) {
                throw (VirtualMachineError) t;
            }
            return null;
        }
    }

    private static Object internInPool(
        ConcurrentHashMap<Object, Object> pool,
        Object key,
        Object value,
        AtomicLong kindHits,
        AtomicLong kindMisses,
        int maxEntries
    ) {
        Object existing = pool.get(key);
        if (existing == null) {
            if (maxEntries > 0 && pool.mappingCount() >= maxEntries) {
                kindMisses.incrementAndGet();
                return value;
            }
            existing = pool.putIfAbsent(key, value);
            if (existing == null) {
                INTERNED_COUNT.incrementAndGet();
                kindMisses.incrementAndGet();
                return value;
            }
        }
        if (!value.getClass().isInstance(existing)) {
            kindMisses.incrementAndGet();
            return value;
        }
        DEDUP_HITS.incrementAndGet();
        kindHits.incrementAndGet();
        if (existing != value) {
            BYTES_SAVED.addAndGet(estimatedObjectBytes(value));
        }
        return existing;
    }

    private static int[] internVerticesInPlace(Object quad, int[] vertices, MethodHandle setter) {
        if (vertices == null) {
            return null;
        }
        WeakIntArrayPool pool = VERTEX_INTERN_POOL;
        if (pool == null) {
            return vertices;
        }
        int[] canonical = pool.intern(vertices);
        if (canonical != vertices && setter != null) {
            try {
                setter.invokeExact(quad, canonical);
                VERTEX_INTERN_HITS.incrementAndGet();
                BYTES_SAVED.addAndGet(estimatedIntArrayBytes(vertices.length));
            } catch (Throwable t) {
                reportError("internVerticesInPlace", t);
                if (t instanceof VirtualMachineError) {
                    throw (VirtualMachineError) t;
                }
            }
        }
        return canonical;
    }

    // -------------------------------------------------------------------------
    // 3. DataFixers lazy initialization and deferred optimize (MCPT1 + 5A.3)
    // -------------------------------------------------------------------------

    /**
     * Registers the factory invoked lazily on the first call to {@link #lazyDataFixer()} or
     * {@link #lazyDataFixerResult()}. Ignored if the lazy value has already been initialized.
     */
    public static void registerDataFixerSupplier(Supplier<Object> supplier) {
        Objects.requireNonNull(supplier, "supplier");
        synchronized (DFU_LOCK) {
            if (lazyDfuValue == null) {
                lazyDfuSupplier = supplier;
            }
        }
    }

    /**
     * Returns the lazily initialized {@code DataFixerBuilder$Result} singleton using a
     * double-checked volatile guard. Releases the registered supplier after successful creation.
     *
     * @throws NullPointerException  if {@code supplier} is {@code null} while uninitialized or
     *                               returns {@code null}.
     * @throws IllegalStateException if invoked recursively from inside {@code supplier}.
     */
    public static Object getOrCreateLazy(Supplier<Object> supplier) {
        Object result = lazyDfuValue;
        if (result != null) {
            return result;
        }
        Objects.requireNonNull(supplier, "supplier");
        synchronized (DFU_LOCK) {
            result = lazyDfuValue;
            if (result != null) {
                return result;
            }
            return createLazyLocked(supplier);
        }
    }

    private static Object createLazyLocked(Supplier<Object> supplier) {
        if (dfuInitializing) {
            throw new IllegalStateException("Recursive lazy DataFixer initialization");
        }
        dfuInitializing = true;
        try {
            Object created = Objects.requireNonNull(
                supplier.get(),
                "Lazy DataFixer supplier returned null"
            );
            lazyDfuValue = created;
            lazyDfuSupplier = null;
            return created;
        } finally {
            dfuInitializing = false;
        }
    }

    /**
     * Returns {@code true} if a lazy {@code DataFixers} supplier is currently registered via
     * {@link #registerDataFixerSupplier(Supplier)} (cleared once initialization succeeds).
     */
    public static boolean hasDataFixerSupplier() {
        return lazyDfuSupplier != null;
    }

    /**
     * Returns the lazily built 1.21.1 {@code DataFixers.createFixerUpper()} result using the
     * supplier registered via {@link #registerDataFixerSupplier(Supplier)}, or {@code null} when
     * no supplier has been registered and no value is initialized yet (allowing patched callers
     * to fall through safely to Minecraft's original {@code DataFixers} path). Exact
     * {@code spec.blood} descriptor: {@code ()Ljava/lang/Object;}.
     */
    public static Object lazyDataFixer() {
        Object result = lazyDfuValue;
        if (result != null) {
            return result;
        }
        synchronized (DFU_LOCK) {
            result = lazyDfuValue;
            if (result != null) {
                return result;
            }
            Supplier<Object> supplier = lazyDfuSupplier;
            if (supplier == null) {
                return null;
            }
            return createLazyLocked(supplier);
        }
    }

    /**
     * Returns the lazily built {@code DataFixers} result, throwing {@link IllegalStateException}
     * when no supplier has been registered and no value is initialized yet.
     */
    public static Object lazyDataFixerOrThrow() {
        Object result = lazyDataFixer();
        if (result == null) {
            throw new IllegalStateException(
                "DataFixer supplier not registered; call VesselRuntime.registerDataFixerSupplier first"
            );
        }
        return result;
    }

    /**
     * Returns the lazily built 26.1.2 {@code DataFixers.DATA_FIXER} result, or {@code null} when
     * no supplier has been registered and no value is initialized yet. Exact {@code spec.blood}
     * descriptor: {@code ()Ljava/lang/Object;}.
     */
    public static Object lazyDataFixerResult() {
        return lazyDataFixer();
    }

    /**
     * Defers boot-time {@code DataFixers.optimize(Set)} rule compilation without initializing
     * {@code DATA_FIXER}. Stores an unmodifiable snapshot of {@code types} and returns a shared,
     * already-completed non-null {@link CompletableFuture}.
     *
     * <p>Exact {@code spec.blood} descriptor:
     * {@code (Ljava/util/Set;)Ljava/util/concurrent/CompletableFuture;}.
     */
    public static CompletableFuture<Void> deferDataFixerOptimize(Set<?> types) {
        Set<Object> snapshot = (types != null && !types.isEmpty())
            ? Collections.unmodifiableSet(new LinkedHashSet<Object>(types))
            : Collections.emptySet();
        synchronized (DFU_LOCK) {
            pendingOptimizeTypes = snapshot;
        }
        DEFERRED_OPTIMIZE_COUNT.incrementAndGet();
        return COMPLETED_VOID;
    }

    /**
     * Three-argument overload matching {@code DataFixerBuilder$Result.optimize(Set, Executor)}
     * invoke redirects; delegates directly to {@link #deferDataFixerOptimize(Set)}.
     */
    public static CompletableFuture<Void> deferDataFixerOptimize(
        Object builder,
        Set<?> types,
        Object executor
    ) {
        return deferDataFixerOptimize(types);
    }

    /** Returns an unmodifiable snapshot of the most recently deferred optimize type set. */
    public static Set<Object> pendingOptimizeTypes() {
        return pendingOptimizeTypes;
    }

    /** Returns and clears the currently stored deferred optimize type set. */
    public static Set<Object> consumePendingOptimizeTypes() {
        synchronized (DFU_LOCK) {
            Set<Object> current = pendingOptimizeTypes;
            pendingOptimizeTypes = Collections.emptySet();
            return current;
        }
    }

    /** Returns the number of times {@link #deferDataFixerOptimize(Set)} has been invoked. */
    public static long deferredOptimizeCount() {
        return DEFERRED_OPTIMIZE_COUNT.get();
    }

    /** Returns {@code true} if the lazy {@code DataFixers} value has been initialized. */
    public static boolean isDataFixerInitialized() {
        return lazyDfuValue != null;
    }

    /** Returns the initialized {@code DataFixers} value, or {@code null} if not yet built. */
    public static Object getDataFixerIfInitialized() {
        return lazyDfuValue;
    }

    /** Resets lazy {@code DataFixers} state and deferred optimize telemetry for isolated tests. */
    public static void resetLazyDataFixerForTest() {
        synchronized (DFU_LOCK) {
            lazyDfuValue = null;
            lazyDfuSupplier = null;
            dfuInitializing = false;
            pendingOptimizeTypes = Collections.emptySet();
            DEFERRED_OPTIMIZE_COUNT.set(0L);
        }
    }

    // -------------------------------------------------------------------------
    // 4. Renderer epoch caching and terrain draw head-veto (MCPT1 + 5A.4/5A.5)
    // -------------------------------------------------------------------------

    /** Returns the current global renderer cache epoch (never {@code 0}). */
    public static int currentRendererEpoch() {
        return rendererEpoch;
    }

    /**
     * Advances the global renderer cache epoch in {@code O(1)}, invalidating all cached
     * entity and block-entity renderers and dropping any fallback cache maps. Skips {@code 0}
     * on 32-bit wraparound so fresh fields defaulting to {@code 0} always miss.
     *
     * @return the new non-zero renderer epoch.
     */
    public static int bumpRendererEpoch() {
        synchronized (EPOCH_LOCK) {
            int next = rendererEpoch + 1;
            if (next == 0) {
                next = 1;
            }
            entityFallbackCache = null;
            blockEntityFallbackCache = null;
            rendererEpoch = next;
            return next;
        }
    }

    /**
     * Resolves and caches the renderer for an {@code EntityType}, including caching {@code null}
     * results for types without a registered renderer. Exact {@code spec.blood} descriptor:
     * {@code (Ljava/lang/Object;Ljava/lang/Object;)Ljava/lang/Object;}.
     *
     * @param type        the {@code EntityType} key.
     * @param rendererMap backing {@link Map} from {@code EntityType} to renderer (may be {@code null}).
     */
    public static Object resolveEntityRenderer(Object type, Object rendererMap) {
        return resolveRenderer(type, rendererMap, true);
    }

    /**
     * Resolves and caches the renderer for a {@code BlockEntityType}, including caching
     * {@code null} results (for example furnaces and hoppers) so repeated lookups avoid hash
     * misses. Exact {@code spec.blood} descriptor:
     * {@code (Ljava/lang/Object;Ljava/lang/Object;)Ljava/lang/Object;}.
     *
     * @param type        the {@code BlockEntityType} key.
     * @param rendererMap backing {@link Map} from {@code BlockEntityType} to renderer (may be {@code null}).
     */
    public static Object resolveBlockEntityRenderer(Object type, Object rendererMap) {
        return resolveRenderer(type, rendererMap, false);
    }

    /**
     * Slow-path cache fill invoked after an inline {@link RendererCacheEntry} lookup misses on an
     * {@code EntityType}. Descriptor:
     * {@code (Ljava/lang/Object;Ljava/lang/Object;I)Ljava/lang/Object;}.
     */
    public static Object cacheEntityRenderer(Object type, Object rendererMap, int epoch) {
        return cacheRenderer(type, rendererMap, epoch, true);
    }

    /**
     * Slow-path cache fill invoked after an inline {@link RendererCacheEntry} lookup misses on a
     * {@code BlockEntityType}. Descriptor:
     * {@code (Ljava/lang/Object;Ljava/lang/Object;I)Ljava/lang/Object;}.
     */
    public static Object cacheBlockEntityRenderer(Object type, Object rendererMap, int epoch) {
        return cacheRenderer(type, rendererMap, epoch, false);
    }

    /**
     * Resolves and caches the renderer for an {@code Entity} from {@code dispatcher.renderers}
     * via {@link #entityRendererCache} and {@code entity.getType()}. Returns {@code null} for
     * {@code Player} or {@code Mannequin} entities, {@code null} inputs, or absent accessors and
     * maps so {@code EntityRenderDispatcher.getRenderer} falls through to vanilla lookup.
     *
     * <p>Descriptor: {@code (Ljava/lang/Object;Ljava/lang/Object;)Ljava/lang/Object;}.
     */
    public static Object getEntityRendererCached(Object dispatcher, Object entity) {
        return getRendererCached(dispatcher, entity, true);
    }

    /**
     * Resolves and caches the renderer for a {@code BlockEntity} from {@code dispatcher.renderers}
     * via {@link #blockEntityRendererCache} and {@code be.getType()}. Returns {@code null} when
     * no renderer is registered, inputs are {@code null}, or accessors and maps are absent so
     * {@code BlockEntityRenderDispatcher.getRenderer} falls through cleanly to vanilla lookup.
     *
     * <p>Descriptor: {@code (Ljava/lang/Object;Ljava/lang/Object;)Ljava/lang/Object;}.
     */
    public static Object getBlockEntityRendererCached(Object dispatcher, Object be) {
        return getRendererCached(dispatcher, be, false);
    }

    /**
     * Registers resolved member and class names used by {@link #getEntityRendererCached} and
     * {@link #getBlockEntityRendererCached} (typically supplied from {@code SymbolTable} during
     * host adapter initialization).
     *
     * <p>Any {@code null} or empty method/field argument defaults to its Mojang name
     * ({@code getType} / {@code renderers}); {@code null} or empty descriptor arguments accept any
     * zero-argument reference return type; {@code null} or empty {@code playerClass} /
     * {@code mannequinClass} arguments fall back to matching simple class names ending in
     * {@code Player} / {@code Mannequin}. Internal JVM class names ({@code a/b/C}) are normalized
     * to binary names ({@code a.b.C}). Passing all {@code null}/default values restores the
     * built-in default configuration (which also retains the {@code javap}-verified 1.21.1
     * fallback names inside {@code LayoutInspector}).
     */
    public static void registerRendererMemberNames(
        String entityGetType,
        String entityGetTypeDesc,
        String beGetType,
        String beGetTypeDesc,
        String entityRenderersField,
        String beRenderersField,
        String playerClass,
        String mannequinClass
    ) {
        String eMethod = normalizeMember(entityGetType, "getType");
        String eDesc = normalizeOptional(entityGetTypeDesc);
        String bMethod = normalizeMember(beGetType, "getType");
        String bDesc = normalizeOptional(beGetTypeDesc);
        String eField = normalizeMember(entityRenderersField, "renderers");
        String bField = normalizeMember(beRenderersField, "renderers");
        String pClass = normalizeClassName(playerClass);
        String mClass = normalizeClassName(mannequinClass);

        if (RendererMemberConfig.DEFAULT.matches(
            eMethod, eDesc, bMethod, bDesc, eField, bField, pClass, mClass
        )) {
            rendererMembers = RendererMemberConfig.DEFAULT;
            return;
        }
        RendererMemberConfig current = rendererMembers;
        if (current.matches(eMethod, eDesc, bMethod, bDesc, eField, bField, pClass, mClass)) {
            return;
        }
        rendererMembers = new RendererMemberConfig(
            eMethod, eDesc, bMethod, bDesc, eField, bField, pClass, mClass, false
        );
    }

    private static String normalizeMember(String raw, String fallback) {
        return (raw == null || raw.isEmpty()) ? fallback : raw;
    }

    private static String normalizeOptional(String raw) {
        return (raw == null || raw.isEmpty()) ? null : raw;
    }

    private static String normalizeClassName(String raw) {
        return (raw == null || raw.isEmpty()) ? null : raw.replace('/', '.');
    }

    private static Object getRendererCached(Object dispatcher, Object target, boolean isEntity) {
        if (dispatcher == null || target == null) {
            return null;
        }
        RendererMemberConfig config = rendererMembers;
        ObjectHandleAccessor typeAccessor =
            (isEntity ? config.entityTypeAccessors : config.blockEntityTypeAccessors)
                .get(target.getClass());
        if (!typeAccessor.isAvailable()) {
            return null;
        }
        ObjectHandleAccessor dispAccessor =
            (isEntity ? config.entityDispatcherAccessors : config.blockEntityDispatcherAccessors)
                .get(dispatcher.getClass());
        if (!dispAccessor.isAvailable()) {
            return null;
        }
        Object renderers = dispAccessor.get(
            dispatcher,
            isEntity ? "getEntityRendererCached.renderers" : "getBlockEntityRendererCached.renderers"
        );
        if (!(renderers instanceof Map<?, ?>)) {
            return null;
        }
        Object type = typeAccessor.get(
            target,
            isEntity ? "getEntityRendererCached.type" : "getBlockEntityRendererCached.type"
        );
        if (type == null) {
            return null;
        }
        return resolveRenderer(type, renderers, isEntity);
    }

    private static Object resolveRenderer(Object type, Object rendererMap, boolean isEntity) {
        if (type == null) {
            return null;
        }
        int ep = rendererEpoch;
        RendererCacheAdapter adapter = isEntity ? entityRendererCache : blockEntityRendererCache;
        if (adapter instanceof DefaultRendererCacheAdapter) {
            RendererFieldBinding binding = RENDERER_BINDINGS.get(type.getClass());
            if (binding.hasFields()) {
                Object raw = binding.getRenderer(type);
                if (raw instanceof RendererCacheEntry) {
                    RendererCacheEntry entry = (RendererCacheEntry) raw;
                    if (entry.epoch == ep && entry.map == rendererMap) {
                        return entry.renderer;
                    }
                }
                Object resolved = lookupRendererMap(rendererMap, type);
                if (rendererEpoch == ep && rendererMap instanceof Map<?, ?>) {
                    binding.setEntry(type, new RendererCacheEntry(rendererMap, ep, resolved));
                }
                return resolved;
            }
        } else if (adapter != null) {
            if (adapter.getEpoch(type) == ep) {
                Object cached = adapter.getRenderer(type);
                if (cached instanceof RendererCacheEntry) {
                    RendererCacheEntry entry = (RendererCacheEntry) cached;
                    if (rendererMap instanceof Map<?, ?> && entry.epoch == ep) {
                        Object entryMap = entry.map instanceof WeakReference<?>
                            ? ((WeakReference<?>) entry.map).get()
                            : entry.map;
                        if (entryMap != null && entryMap == rendererMap) {
                            return entry.renderer;
                        }
                    }
                }
            }
            Object resolved = lookupRendererMap(rendererMap, type);
            if (rendererEpoch == ep && rendererMap instanceof Map<?, ?>) {
                adapter.set(
                    type,
                    new RendererCacheEntry(new WeakReference<Object>(rendererMap), ep, resolved),
                    ep
                );
            }
            return resolved;
        }
        EpochFallbackCache cache = isEntity ? entityFallbackCache : blockEntityFallbackCache;
        if (cache != null && cache.epoch == ep) {
            WEAK_KEY_FALLBACKS.incrementAndGet();
            Object cached = cache.entries.get(type);
            if (cached instanceof RendererCacheEntry) {
                RendererCacheEntry entry = (RendererCacheEntry) cached;
                if (entry.epoch == ep && entry.map == rendererMap) {
                    return entry.renderer;
                }
            }
        }
        Object resolved = lookupRendererMap(rendererMap, type);
        if (rendererMap instanceof Map<?, ?>) {
            storeFallbackRenderer(type, rendererMap, resolved, ep, isEntity);
        }
        return resolved;
    }

    private static Object cacheRenderer(Object type, Object rendererMap, int epoch, boolean isEntity) {
        if (type == null) {
            return null;
        }
        Object resolved = lookupRendererMap(rendererMap, type);
        if (epoch != rendererEpoch || !(rendererMap instanceof Map<?, ?>)) {
            return resolved;
        }
        RendererCacheAdapter adapter = isEntity ? entityRendererCache : blockEntityRendererCache;
        if (adapter instanceof DefaultRendererCacheAdapter) {
            RendererFieldBinding binding = RENDERER_BINDINGS.get(type.getClass());
            if (binding.hasFields()) {
                binding.setEntry(type, new RendererCacheEntry(rendererMap, epoch, resolved));
            } else {
                storeFallbackRenderer(type, rendererMap, resolved, epoch, isEntity);
            }
        } else if (adapter != null) {
            adapter.set(
                type,
                new RendererCacheEntry(new WeakReference<Object>(rendererMap), epoch, resolved),
                epoch
            );
        } else {
            storeFallbackRenderer(type, rendererMap, resolved, epoch, isEntity);
        }
        return resolved;
    }

    private static Object lookupRendererMap(Object rendererMap, Object type) {
        if (rendererMap instanceof Map<?, ?>) {
            return ((Map<?, ?>) rendererMap).get(type);
        }
        return null;
    }

    private static void storeFallbackRenderer(
        Object type,
        Object rendererMap,
        Object resolved,
        int epoch,
        boolean isEntity
    ) {
        if (rendererEpoch != epoch) {
            return;
        }
        WEAK_KEY_FALLBACKS.incrementAndGet();
        EpochFallbackCache cache;
        synchronized (EPOCH_LOCK) {
            if (rendererEpoch != epoch) {
                return;
            }
            cache = isEntity ? entityFallbackCache : blockEntityFallbackCache;
            if (cache == null || cache.epoch != epoch) {
                cache = new EpochFallbackCache(epoch);
                if (isEntity) {
                    entityFallbackCache = cache;
                } else {
                    blockEntityFallbackCache = cache;
                }
            }
        }
        Object stored = rendererMap != null
            ? new RendererCacheEntry(rendererMap, epoch, resolved)
            : (resolved == null ? NULL_RENDERER_SENTINEL : resolved);
        cache.entries.put(type, stored);
    }

    /**
     * Terrain draw head-veto delegate matching {@code com/marrow/bridge/MarrowBridge.onTerrainDraw}
     * for Minecraft 1.21.1 {@code LevelRenderer.renderSectionLayer}. Exact {@code spec.blood}
     * descriptor: {@code (Ljava/lang/Object;Ljava/lang/Object;DDDLjava/lang/Object;Ljava/lang/Object;I)Z}.
     */
    public static boolean onTerrainDraw(
        Object levelRenderer,
        Object renderType,
        double camX,
        double camY,
        double camZ,
        Object modelView,
        Object projection,
        int versionTag
    ) {
        if ((MarrowBridge.activeHooksMask & HOOK_TERRAIN_DRAW) == 0L) {
            return false;
        }
        TerrainDrawHandler handler = terrainDrawHandler;
        if (handler == null) {
            return false;
        }
        try {
            return handler.onTerrainDraw(
                levelRenderer, renderType, camX, camY, camZ, modelView, projection, versionTag
            );
        } catch (Throwable t) {
            reportError("onTerrainDraw", t);
            if (t instanceof VirtualMachineError) {
                throw (VirtualMachineError) t;
            }
            return false;
        }
    }

    /**
     * Terrain draw head-veto delegate matching {@code com/marrow/bridge/MarrowBridge.onTerrainDraw}
     * for Minecraft 26.1.2 {@code ChunkSectionsToRender.renderGroup}. Exact {@code spec.blood}
     * descriptor: {@code (Ljava/lang/Object;Ljava/lang/Object;Ljava/lang/Object;I)Z}.
     */
    public static boolean onTerrainDraw(
        Object sectionsToRender,
        Object layerGroup,
        Object sampler,
        int versionTag
    ) {
        if ((MarrowBridge.activeHooksMask & HOOK_TERRAIN_DRAW) == 0L) {
            return false;
        }
        TerrainDrawHandler handler = terrainDrawHandler;
        if (handler == null) {
            return false;
        }
        try {
            return handler.onTerrainDraw(sectionsToRender, layerGroup, sampler, versionTag);
        } catch (Throwable t) {
            reportError("onTerrainDraw", t);
            if (t instanceof VirtualMachineError) {
                throw (VirtualMachineError) t;
            }
            return false;
        }
    }

    /**
     * Registers (or clears when {@code null}) the bootstrap {@link RenderGateAdapter} consulted by
     * {@link #shouldSkipLightmapUpdate}, {@link #shouldSkipLightmapRender},
     * {@link #shouldSkipEntityRender}, and
     * {@link #shouldSkipBlockEntityRender}. Cleared automatically by {@link #onShutdown()} and
     * {@link #reset()}.
     */
    public static void registerRenderGateAdapter(RenderGateAdapter adapter) {
        renderGateAdapter = adapter;
    }

    /**
     * Bootstrap {@code HEAD_VETO} entrypoint for {@code LightTexture.updateLightTexture}.
     * Returns {@code true} to skip vanilla execution, or {@code false} to proceed (always
     * {@code false} when no {@link RenderGateAdapter} is registered). Descriptor: {@code (F)Z}.
     */
    public static boolean shouldSkipLightmapUpdate(float partialTick) {
        final RenderGateAdapter a = renderGateAdapter;
        if (a == null) {
            return false;
        }
        return shouldSkipLightmapUpdateSlow(a, partialTick);
    }

    /**
     * Bootstrap {@code HEAD_VETO} entrypoint for {@code Lightmap.render} (Minecraft 26.1.2+).
     * Returns {@code true} to skip vanilla execution, or {@code false} to proceed (always
     * {@code false} when no {@link RenderGateAdapter} is registered).
     * Descriptor: {@code (Ljava/lang/Object;)Z}.
     */
    public static boolean shouldSkipLightmapRender(Object renderState) {
        final RenderGateAdapter a = renderGateAdapter;
        if (a == null) {
            return false;
        }
        return shouldSkipLightmapRenderSlow(a, renderState);
    }

    /**
     * Bootstrap {@code HEAD_VETO} entrypoint for {@code EntityRenderDispatcher.shouldRender}.
     * Returns {@code true} to skip vanilla execution, or {@code false} to proceed (always
     * {@code false} when no {@link RenderGateAdapter} is registered).
     * Descriptor: {@code (Ljava/lang/Object;DDD)Z}.
     */
    public static boolean shouldSkipEntityRender(Object entity, double camX, double camY, double camZ) {
        final RenderGateAdapter a = renderGateAdapter;
        if (a == null) {
            return false;
        }
        return shouldSkipEntityRenderSlow(a, entity, camX, camY, camZ);
    }

    /**
     * Bootstrap {@code HEAD_VETO} entrypoint matching Minecraft's 5-argument
     * {@code EntityRenderDispatcher.shouldRender(Entity, Frustum, double, double, double)}.
     * Returns {@code true} to skip vanilla execution, or {@code false} to proceed (always
     * {@code false} when no {@link RenderGateAdapter} is registered).
     * Descriptor: {@code (Ljava/lang/Object;Ljava/lang/Object;DDD)Z}.
     */
    public static boolean shouldSkipEntityRender(
        Object entity,
        Object frustum,
        double camX,
        double camY,
        double camZ
    ) {
        final RenderGateAdapter a = renderGateAdapter;
        if (a == null) {
            return false;
        }
        return shouldSkipEntityRenderSlow(a, entity, camX, camY, camZ);
    }

    /**
     * Bootstrap {@code HEAD_VETO} entrypoint for {@code BlockEntityRenderDispatcher.render}.
     * Returns {@code true} to skip vanilla execution, or {@code false} to proceed (always
     * {@code false} when no {@link RenderGateAdapter} is registered).
     * Descriptor: {@code (Ljava/lang/Object;DDD)Z}.
     */
    public static boolean shouldSkipBlockEntityRender(
        Object blockEntity,
        double camX,
        double camY,
        double camZ
    ) {
        final RenderGateAdapter a = renderGateAdapter;
        if (a == null) {
            return false;
        }
        return shouldSkipBlockEntityRenderSlow(a, blockEntity, camX, camY, camZ);
    }

    private static boolean shouldSkipLightmapUpdateSlow(RenderGateAdapter adapter, float partialTick) {
        try {
            return adapter.shouldSkipLightmapUpdate(partialTick);
        } catch (Throwable t) {
            reportError("shouldSkipLightmapUpdate", t);
            if (t instanceof VirtualMachineError) {
                throw (VirtualMachineError) t;
            }
            return false;
        }
    }

    private static boolean shouldSkipLightmapRenderSlow(RenderGateAdapter adapter, Object renderState) {
        try {
            return adapter.shouldSkipLightmapRender(renderState);
        } catch (Throwable t) {
            reportError("shouldSkipLightmapRender", t);
            if (t instanceof VirtualMachineError) {
                throw (VirtualMachineError) t;
            }
            return false;
        }
    }

    private static boolean shouldSkipEntityRenderSlow(
        RenderGateAdapter adapter,
        Object entity,
        double camX,
        double camY,
        double camZ
    ) {
        try {
            return adapter.shouldSkipEntityRender(entity, camX, camY, camZ);
        } catch (Throwable t) {
            reportError("shouldSkipEntityRender", t);
            if (t instanceof VirtualMachineError) {
                throw (VirtualMachineError) t;
            }
            return false;
        }
    }

    private static boolean shouldSkipBlockEntityRenderSlow(
        RenderGateAdapter adapter,
        Object blockEntity,
        double camX,
        double camY,
        double camZ
    ) {
        try {
            return adapter.shouldSkipBlockEntityRender(blockEntity, camX, camY, camZ);
        } catch (Throwable t) {
            reportError("shouldSkipBlockEntityRender", t);
            if (t instanceof VirtualMachineError) {
                throw (VirtualMachineError) t;
            }
            return false;
        }
    }

    /**
     * Registers (or clears when {@code null}) the bootstrap {@link HotLoopGateAdapter} consulted
     * by the hot-loop gate entrypoints. Cleared automatically by {@link #onShutdown()} and
     * {@link #reset()}.
     */
    public static void setHotLoopGateAdapter(HotLoopGateAdapter adapter) {
        hotLoopGate = adapter;
    }

    /**
     * Bootstrap gate for chunk section compile scheduling. Returns {@code false} when
     * {@link #hotLoopGate} is {@code null}. Descriptor: {@code (Ljava/lang/Object;)Z}.
     */
    public static boolean vetoSectionCompile(Object task) {
        final HotLoopGateAdapter g = hotLoopGate;
        if (g == null) {
            return false;
        }
        return vetoSectionCompileSlow(g, task);
    }

    /**
     * Weakly registers a {@link SectionTaskCompletionListener} (deduplicated by identity).
     * No-op when {@code listener} is {@code null}. Cleared by {@link #onShutdown()} and
     * {@link #reset()}.
     */
    public static void registerSectionTaskCompletionListener(SectionTaskCompletionListener listener) {
        if (listener == null) {
            return;
        }
        synchronized (SECTION_TASK_LISTENERS_LOCK) {
            WeakReference<?>[] cur = sectionTaskListeners;
            WeakReference<?>[] kept = new WeakReference<?>[cur.length + 1];
            int count = 0;
            boolean present = false;
            boolean pruned = false;
            for (int i = 0; i < cur.length; i++) {
                Object existing = cur[i].get();
                if (existing == null) {
                    pruned = true;
                    continue;
                }
                if (existing == listener) {
                    present = true;
                }
                kept[count++] = cur[i];
            }
            if (present) {
                if (pruned) {
                    sectionTaskListeners = count == 0
                        ? EMPTY_SECTION_TASK_LISTENERS
                        : Arrays.copyOf(kept, count);
                }
                return;
            }
            kept[count++] = new WeakReference<SectionTaskCompletionListener>(listener);
            sectionTaskListeners = count == kept.length ? kept : Arrays.copyOf(kept, count);
        }
    }

    /**
     * Removes a previously registered {@link SectionTaskCompletionListener} by identity.
     * No-op when {@code listener} is {@code null} or absent.
     */
    public static void unregisterSectionTaskCompletionListener(SectionTaskCompletionListener listener) {
        if (listener == null) {
            return;
        }
        synchronized (SECTION_TASK_LISTENERS_LOCK) {
            WeakReference<?>[] cur = sectionTaskListeners;
            if (cur.length == 0) {
                return;
            }
            WeakReference<?>[] kept = new WeakReference<?>[cur.length];
            int count = 0;
            boolean changed = false;
            for (int i = 0; i < cur.length; i++) {
                Object existing = cur[i].get();
                if (existing == null || existing == listener) {
                    changed = true;
                    continue;
                }
                kept[count++] = cur[i];
            }
            if (changed) {
                sectionTaskListeners = count == 0
                    ? EMPTY_SECTION_TASK_LISTENERS
                    : Arrays.copyOf(kept, count);
            }
        }
    }

    /**
     * Bootstrap hook invoked at {@code RebuildTask.doTask} entry before its cancellation check.
     * Descriptor: {@code (Ljava/lang/Object;)V}.
     */
    public static void notifySectionTaskStarted(Object task) {
        final WeakReference<?>[] ls = sectionTaskListeners;
        if (ls.length == 0 || task == null) {
            return;
        }
        dispatchSectionTaskEvent(ls, task, SECTION_TASK_EVENT_STARTED);
    }

    /**
     * Bootstrap hook invoked when {@code RebuildTask.cancel} exits after setting cancellation.
     * Descriptor: {@code (Ljava/lang/Object;)V}.
     */
    public static void notifySectionTaskCancelled(Object task) {
        final WeakReference<?>[] ls = sectionTaskListeners;
        if (ls.length == 0 || task == null) {
            return;
        }
        dispatchSectionTaskEvent(ls, task, SECTION_TASK_EVENT_CANCELLED);
    }

    /**
     * Bootstrap hook invoked when a section rebuild task finishes execution after its last
     * possible section write (including synchronous failure).
     * Descriptor: {@code (Ljava/lang/Object;)V}.
     */
    public static void notifySectionTaskCompleted(Object task) {
        final WeakReference<?>[] ls = sectionTaskListeners;
        if (ls.length == 0 || task == null) {
            return;
        }
        dispatchSectionTaskEvent(ls, task, SECTION_TASK_EVENT_COMPLETED);
    }

    /**
     * Bootstrap hook invoked immediately before each {@code areturn} of {@code RebuildTask.doTask}.
     * Notifies listeners immediately when {@code future} is {@code null} or already done, or when
     * {@code future} completes (normally or exceptionally) after pending upload callbacks finish.
     * Keeps the observation stage private so cancelling or completing the returned future cannot
     * suppress notification.
     * Descriptor: {@code (Ljava/util/concurrent/CompletableFuture;Ljava/lang/Object;)Ljava/util/concurrent/CompletableFuture;}.
     */
    public static CompletableFuture<?> onSectionTaskReturn(CompletableFuture<?> future, Object task) {
        final WeakReference<?>[] ls = sectionTaskListeners;
        if (ls.length == 0 || task == null) {
            return future;
        }
        return onSectionTaskReturnSlow(ls, future, task);
    }

    /**
     * Bootstrap hook fired on immediate buffer source {@code endBatch}. No-op when
     * {@link #hotLoopGate} is {@code null}. Descriptor: {@code (Ljava/lang/Object;)V}.
     */
    public static void onBufferSourceEndBatch(Object source) {
        final HotLoopGateAdapter g = hotLoopGate;
        if (g == null) {
            return;
        }
        onBufferSourceEndBatchSlow(g, source);
    }

    /**
     * Bootstrap {@code HEAD_VETO} gate for HUD rendering. Returns {@code false} when
     * {@link #hotLoopGate} is {@code null}.
     * Descriptor: {@code (Ljava/lang/Object;Ljava/lang/Object;)Z}.
     */
    public static boolean onHudRenderHead(Object gui, Object arg) {
        final HotLoopGateAdapter g = hotLoopGate;
        if (g == null) {
            return false;
        }
        return onHudRenderHeadSlow(g, gui, arg);
    }

    /**
     * Bootstrap tail hook fired after HUD rendering. No-op when {@link #hotLoopGate} is
     * {@code null}. Descriptor: {@code (Ljava/lang/Object;)V}.
     */
    public static void onHudRenderTail(Object gui) {
        final HotLoopGateAdapter g = hotLoopGate;
        if (g == null) {
            return;
        }
        onHudRenderTailSlow(g, gui);
    }

    /**
     * Bootstrap gate for {@code LevelLightEngine.runLightUpdates}. Returns {@code -1} (fall
     * through to vanilla) when {@link #hotLoopGate} is {@code null}.
     * Descriptor: {@code (Ljava/lang/Object;)I}.
     */
    public static int runLightUpdates(Object engine) {
        final HotLoopGateAdapter g = hotLoopGate;
        if (g == null) {
            return -1;
        }
        return runLightUpdatesSlow(g, engine);
    }

    /**
     * Bootstrap hook fired when a block position is checked for lighting updates. No-op when
     * {@link #hotLoopGate} is {@code null}.
     * Descriptor: {@code (Ljava/lang/Object;Ljava/lang/Object;)V}.
     */
    public static void onCheckLightBlock(Object engine, Object pos) {
        final HotLoopGateAdapter g = hotLoopGate;
        if (g == null) {
            return;
        }
        onCheckLightBlockSlow(g, engine, pos);
    }

    /**
     * Bootstrap {@code HEAD_VETO} gate for {@code HopperBlockEntity.pushItemsTick}. Returns
     * {@code false} when {@link #hotLoopGate} is {@code null}.
     * Descriptor: {@code (Ljava/lang/Object;Ljava/lang/Object;Ljava/lang/Object;Ljava/lang/Object;)Z}.
     */
    public static boolean onHopperPushTick(Object level, Object pos, Object state, Object hopper) {
        final HotLoopGateAdapter g = hotLoopGate;
        if (g == null) {
            return false;
        }
        return onHopperPushTickSlow(g, level, pos, state, hopper);
    }

    /**
     * Bootstrap gate for {@code RecipeManager.getRecipeFor}. Returns {@code null} (fall through to
     * vanilla) when {@link #hotLoopGate} is {@code null} or returns a non-{@link Optional} object.
     * Descriptor: {@code (Ljava/lang/Object;Ljava/lang/Object;Ljava/lang/Object;Ljava/lang/Object;)Ljava/lang/Object;}.
     */
    public static Object onGetRecipeFor(Object mgr, Object type, Object input, Object level) {
        final HotLoopGateAdapter g = hotLoopGate;
        if (g == null) {
            return null;
        }
        return onGetRecipeForSlow(g, mgr, type, input, level);
    }

    /**
     * Bootstrap {@code HEAD_VETO} gate for {@code GoalSelector.tick}. Returns {@code false} when
     * {@link #hotLoopGate} is {@code null}. Descriptor: {@code (Ljava/lang/Object;)Z}.
     */
    public static boolean onGoalSelectorTick(Object selector) {
        final HotLoopGateAdapter g = hotLoopGate;
        if (g == null) {
            return false;
        }
        return onGoalSelectorTickSlow(g, selector);
    }

    /**
     * Bootstrap {@code HEAD_VETO} gate for entity section manager tick. Returns {@code false} when
     * {@link #hotLoopGate} is {@code null}. Descriptor: {@code (Ljava/lang/Object;)Z}.
     */
    public static boolean onEntitySectionTick(Object manager) {
        final HotLoopGateAdapter g = hotLoopGate;
        if (g == null) {
            return false;
        }
        return onEntitySectionTickSlow(g, manager);
    }

    /**
     * Single-argument bootstrap {@code HEAD_VETO} gate for block-entity rendering (for example
     * {@code BlockEntityRenderDispatcher.render} or {@code tryExtractRenderState}). Returns
     * {@code false} when {@link #hotLoopGate} is {@code null}.
     * Descriptor: {@code (Ljava/lang/Object;)Z}.
     */
    public static boolean shouldSkipBlockEntityRender(Object blockEntity) {
        final HotLoopGateAdapter g = hotLoopGate;
        if (g == null) {
            return false;
        }
        return shouldSkipBlockEntityRenderSlow(g, blockEntity);
    }

    private static boolean vetoSectionCompileSlow(HotLoopGateAdapter adapter, Object task) {
        try {
            return adapter.vetoSectionCompile(task);
        } catch (Throwable t) {
            reportError("vetoSectionCompile", t);
            if (t instanceof VirtualMachineError) {
                throw (VirtualMachineError) t;
            }
            return false;
        }
    }

    private static CompletableFuture<?> onSectionTaskReturnSlow(
        WeakReference<?>[] ls,
        CompletableFuture<?> future,
        final Object task
    ) {
        if (future == null || future.isDone()) {
            dispatchSectionTaskEvent(ls, task, SECTION_TASK_EVENT_COMPLETED);
            return future;
        }
        if (!hasLiveSectionTaskListener(ls)) {
            return future;
        }
        CompletableFuture<?> observed = future.whenComplete(new BiConsumer<Object, Throwable>() {
            @Override
            public void accept(Object result, Throwable err) {
                notifySectionTaskCompleted(task);
            }
        });
        return observed.thenApply(SECTION_TASK_IDENTITY);
    }

    private static boolean hasLiveSectionTaskListener(WeakReference<?>[] ls) {
        boolean sawCleared = false;
        for (int i = 0; i < ls.length; i++) {
            if (ls[i].get() != null) {
                return true;
            }
            sawCleared = true;
        }
        if (sawCleared) {
            pruneClearedSectionTaskListeners();
        }
        return false;
    }

    private static void dispatchSectionTaskEvent(WeakReference<?>[] ls, Object task, int kind) {
        boolean sawCleared = false;
        for (int i = 0; i < ls.length; i++) {
            SectionTaskCompletionListener listener = (SectionTaskCompletionListener) ls[i].get();
            if (listener == null) {
                sawCleared = true;
                continue;
            }
            try {
                if (kind == SECTION_TASK_EVENT_COMPLETED) {
                    listener.onSectionTaskCompleted(task);
                } else if (kind == SECTION_TASK_EVENT_STARTED) {
                    listener.onSectionTaskStarted(task);
                } else {
                    listener.onSectionTaskCancelled(task);
                }
            } catch (Throwable t) {
                String hook = kind == SECTION_TASK_EVENT_COMPLETED
                    ? "notifySectionTaskCompleted"
                    : (kind == SECTION_TASK_EVENT_STARTED
                        ? "notifySectionTaskStarted"
                        : "notifySectionTaskCancelled");
                reportError(hook, t);
                if (t instanceof VirtualMachineError) {
                    throw (VirtualMachineError) t;
                }
            }
        }
        if (sawCleared) {
            pruneClearedSectionTaskListeners();
        }
    }

    private static void pruneClearedSectionTaskListeners() {
        synchronized (SECTION_TASK_LISTENERS_LOCK) {
            WeakReference<?>[] cur = sectionTaskListeners;
            if (cur.length == 0) {
                return;
            }
            WeakReference<?>[] kept = new WeakReference<?>[cur.length];
            int count = 0;
            boolean changed = false;
            for (int i = 0; i < cur.length; i++) {
                if (cur[i].get() == null) {
                    changed = true;
                    continue;
                }
                kept[count++] = cur[i];
            }
            if (changed) {
                sectionTaskListeners = count == 0
                    ? EMPTY_SECTION_TASK_LISTENERS
                    : Arrays.copyOf(kept, count);
            }
        }
    }

    private static void onBufferSourceEndBatchSlow(HotLoopGateAdapter adapter, Object source) {
        try {
            adapter.onBufferSourceEndBatch(source);
        } catch (Throwable t) {
            reportError("onBufferSourceEndBatch", t);
            if (t instanceof VirtualMachineError) {
                throw (VirtualMachineError) t;
            }
        }
    }

    private static boolean onHudRenderHeadSlow(HotLoopGateAdapter adapter, Object gui, Object arg) {
        try {
            return adapter.onHudRenderHead(gui, arg);
        } catch (Throwable t) {
            reportError("onHudRenderHead", t);
            if (t instanceof VirtualMachineError) {
                throw (VirtualMachineError) t;
            }
            return false;
        }
    }

    private static void onHudRenderTailSlow(HotLoopGateAdapter adapter, Object gui) {
        try {
            adapter.onHudRenderTail(gui);
        } catch (Throwable t) {
            reportError("onHudRenderTail", t);
            if (t instanceof VirtualMachineError) {
                throw (VirtualMachineError) t;
            }
        }
    }

    private static int runLightUpdatesSlow(HotLoopGateAdapter adapter, Object engine) {
        try {
            return adapter.runLightUpdates(engine);
        } catch (Throwable t) {
            reportError("runLightUpdates", t);
            if (t instanceof VirtualMachineError) {
                throw (VirtualMachineError) t;
            }
            return -1;
        }
    }

    private static void onCheckLightBlockSlow(HotLoopGateAdapter adapter, Object engine, Object pos) {
        try {
            adapter.onCheckLightBlock(engine, pos);
        } catch (Throwable t) {
            reportError("onCheckLightBlock", t);
            if (t instanceof VirtualMachineError) {
                throw (VirtualMachineError) t;
            }
        }
    }

    private static boolean onHopperPushTickSlow(
        HotLoopGateAdapter adapter,
        Object level,
        Object pos,
        Object state,
        Object hopper
    ) {
        try {
            return adapter.onHopperPushTick(level, pos, state, hopper);
        } catch (Throwable t) {
            reportError("onHopperPushTick", t);
            if (t instanceof VirtualMachineError) {
                throw (VirtualMachineError) t;
            }
            return false;
        }
    }

    private static Object onGetRecipeForSlow(
        HotLoopGateAdapter adapter,
        Object mgr,
        Object type,
        Object input,
        Object level
    ) {
        try {
            Object result = adapter.onGetRecipeFor(mgr, type, input, level);
            return result instanceof Optional<?> ? result : null;
        } catch (Throwable t) {
            reportError("onGetRecipeFor", t);
            if (t instanceof VirtualMachineError) {
                throw (VirtualMachineError) t;
            }
            return null;
        }
    }

    private static boolean onGoalSelectorTickSlow(HotLoopGateAdapter adapter, Object selector) {
        try {
            return adapter.onGoalSelectorTick(selector);
        } catch (Throwable t) {
            reportError("onGoalSelectorTick", t);
            if (t instanceof VirtualMachineError) {
                throw (VirtualMachineError) t;
            }
            return false;
        }
    }

    private static boolean onEntitySectionTickSlow(HotLoopGateAdapter adapter, Object manager) {
        try {
            return adapter.onEntitySectionTick(manager);
        } catch (Throwable t) {
            reportError("onEntitySectionTick", t);
            if (t instanceof VirtualMachineError) {
                throw (VirtualMachineError) t;
            }
            return false;
        }
    }

    private static boolean shouldSkipBlockEntityRenderSlow(HotLoopGateAdapter adapter, Object blockEntity) {
        try {
            return adapter.shouldSkipBlockEntityRender(blockEntity);
        } catch (Throwable t) {
            reportError("shouldSkipBlockEntityRender", t);
            if (t instanceof VirtualMachineError) {
                throw (VirtualMachineError) t;
            }
            return false;
        }
    }

    /** Returns the total number of callback errors caught by {@link VesselRuntime}. */
    public static long errorCount() {
        return ERROR_COUNT.get();
    }

    /** Returns the most recent callback error caught by {@link VesselRuntime}, or {@code null}. */
    public static Throwable lastError() {
        return lastError;
    }

    /** Resets recorded error count and last error for isolated tests. */
    public static void resetErrorsForTest() {
        ERROR_COUNT.set(0L);
        lastError = null;
    }

    private static void reportError(String hook, Throwable t) {
        lastError = t;
        long count = ERROR_COUNT.incrementAndGet();
        MarrowBridge.ErrorSink sink = MarrowBridge.errorSink;
        if (sink != null) {
            try {
                sink.onHookError("VesselRuntime." + hook, t);
            } catch (Throwable sinkErr) {
                if (sinkErr instanceof VirtualMachineError) {
                    throw (VirtualMachineError) sinkErr;
                }
                System.err.println("[Marrow] errorSink failed in VesselRuntime." + hook + ": " + sinkErr);
            }
        }
        if (count <= MAX_LOGGED_ERRORS) {
            System.err.println("[Marrow] VesselRuntime error in " + hook + " (#" + count + "): " + t);
        } else if (count == MAX_LOGGED_ERRORS + 1L) {
            System.err.println("[Marrow] further VesselRuntime errors suppressed on stderr (see errorCount/errorSink)");
        }
    }

    // -------------------------------------------------------------------------
    // Internal helpers and assembly builders
    // -------------------------------------------------------------------------

    static int computeStrides(int[] radices, int[] outRadices, int[] outStrides) {
        long product = 1L;
        for (int p = radices.length - 1; p >= 0; p--) {
            int card = radices[p];
            if (card <= 0) {
                throw new IllegalArgumentException("radix[" + p + "] must be positive, got " + card);
            }
            outRadices[p] = card;
            outStrides[p] = (int) product;
            product *= card;
            if (product > Integer.MAX_VALUE) {
                throw new IllegalArgumentException(
                    "state count overflow while adding radix[" + p + "]=" + card
                );
            }
        }
        return (int) product;
    }

    static int computeOffsets(int[] radices, int[] outOffsets) {
        long sum = 0L;
        for (int p = 0; p < radices.length; p++) {
            outOffsets[p] = (int) sum;
            sum += radices[p];
            if (sum > Integer.MAX_VALUE) {
                throw new IllegalArgumentException("fallback row stride overflow at property " + p);
            }
        }
        return (int) sum;
    }

    private static Object[] copyAndValidateStates(Object[] states, int expectedCount) {
        if (states.length != expectedCount) {
            throw new IllegalArgumentException(
                "states.length (" + states.length + ") != expected stateCount (" + expectedCount + ")"
            );
        }
        Object[] copy = new Object[expectedCount];
        for (int i = 0; i < expectedCount; i++) {
            copy[i] = Objects.requireNonNull(states[i], "states[" + i + "] must not be null");
        }
        return copy;
    }

    static int findInArray(Object[] items, Object target) {
        for (int i = 0; i < items.length; i++) {
            if (items[i] == target) {
                return i;
            }
        }
        for (int i = 0; i < items.length; i++) {
            if (items[i].equals(target)) {
                return i;
            }
        }
        return -1;
    }

    private static int findInList(List<Object> items, Object target) {
        int size = items.size();
        for (int i = 0; i < size; i++) {
            if (items.get(i) == target) {
                return i;
            }
        }
        for (int i = 0; i < size; i++) {
            if (items.get(i).equals(target)) {
                return i;
            }
        }
        return -1;
    }

    private static long estimatedIntArrayBytes(int length) {
        return align8(ARRAY_HEADER_BYTES + INT_BYTES * (long) length);
    }

    private static long estimatedObjectBytes(Object obj) {
        if (obj instanceof String) {
            return STRING_SHELL_BYTES + align8(ARRAY_HEADER_BYTES + (long) ((String) obj).length());
        }
        if (obj instanceof int[]) {
            return estimatedIntArrayBytes(((int[]) obj).length);
        }
        return MIN_OBJECT_BYTES;
    }

    static long align8(long bytes) {
        if (bytes >= Long.MAX_VALUE - 7L) {
            return Long.MAX_VALUE;
        }
        return (bytes + 7L) & ~7L;
    }

    private static final class StateSlot {
        final SharedStateMatrix matrix;
        final int stateIndex;

        StateSlot(SharedStateMatrix matrix, int stateIndex) {
            this.matrix = matrix;
            this.stateIndex = stateIndex;
        }
    }

    private static final class Builder121 {
        final WeakReference<Map<?, ?>> fullMapRef;
        final SharedStateMatrix matrix;
        final IdentityHashMap<Object, Integer> indexByState;
        final boolean[] assigned;
        int assignedCount;

        Builder121(Map<?, ?> fullMap) {
            this.fullMapRef = new WeakReference<Map<?, ?>>(fullMap);
            this.matrix = SharedStateMatrix.fromStateMap(fullMap);
            int n = matrix.stateCount;
            this.indexByState = new IdentityHashMap<Object, Integer>(n * 2);
            for (int i = 0; i < n; i++) {
                this.indexByState.put(matrix.readState(i), Integer.valueOf(i));
            }
            this.assigned = new boolean[n];
        }

        boolean markAssigned(int stateIdx) {
            if (!assigned[stateIdx]) {
                assigned[stateIdx] = true;
                assignedCount++;
            }
            return assignedCount >= assigned.length;
        }
    }

    private static final class Builder26 {
        final WeakReference<Object> ownerRef;
        final int[] radices;
        final int[] strides;
        final int[] propOffsets;
        final int rowStride;
        final int totalStates;
        final SharedStateMatrix matrix;
        final IdentityHashMap<Object, Integer> seenStates;
        final IdentityHashMap<Object, Boolean> reachableStates;
        final boolean[] assigned;
        final int[] curCoordsScratch;
        int assignedCount;
        boolean cartesian = true;

        Builder26(Object owner, int[] radices) {
            this.ownerRef = owner == null ? null : new WeakReference<Object>(owner);
            int k = radices.length;
            this.radices = new int[k];
            this.strides = new int[k];
            this.totalStates = computeStrides(radices, this.radices, this.strides);
            this.propOffsets = new int[k];
            this.rowStride = computeOffsets(this.radices, this.propOffsets);
            this.matrix = new SharedStateMatrix(
                new Object[totalStates],
                EMPTY_OBJECTS,
                EMPTY_OBJECT_MATRIX,
                this.radices,
                this.strides,
                null,
                this.propOffsets,
                this.rowStride
            );
            this.seenStates = new IdentityHashMap<Object, Integer>(totalStates * 2);
            this.reachableStates = new IdentityHashMap<Object, Boolean>(totalStates * 2);
            this.assigned = new boolean[totalStates];
            this.curCoordsScratch = new int[k];
        }

        boolean matches(Object owner, Object self, int[] candidateRadices) {
            if (!Arrays.equals(this.radices, candidateRadices)) {
                return false;
            }
            if (owner != null && this.ownerRef != null) {
                return this.ownerRef.get() == owner;
            }
            return this.ownerRef == null
                && owner == null
                && (this.seenStates.containsKey(self) || this.reachableStates.containsKey(self));
        }

        int accept(Object self, Object[][] neighbors) {
            if (cartesian) {
                int inferred = tryAcceptCartesian(self, neighbors);
                if (inferred >= 0) {
                    return inferred;
                }
                switchToFallback();
            }
            return acceptFallback(self, neighbors);
        }

        private int tryAcceptCartesian(Object self, Object[][] neighbors) {
            int k = radices.length;
            int stateIdx = 0;
            for (int p = 0; p < k; p++) {
                Object[] row = neighbors[p];
                int curV = inferSelfIndex(row, self);
                if (curV < 0) {
                    return -1;
                }
                curCoordsScratch[p] = curV;
                stateIdx += curV * strides[p];
            }
            Integer prevSelf = seenStates.get(self);
            if (prevSelf != null && prevSelf.intValue() != stateIdx) {
                return -1;
            }
            Object existingSelf = matrix.readState(stateIdx);
            if (existingSelf != null && existingSelf != self) {
                return -1;
            }
            for (int p = 0; p < k; p++) {
                Object[] row = neighbors[p];
                int curV = curCoordsScratch[p];
                int stride = strides[p];
                for (int v = 0; v < row.length; v++) {
                    if (v == curV) {
                        continue;
                    }
                    Object nbr = row[v];
                    if (nbr == null) {
                        return -1;
                    }
                    int nbrIdx = stateIdx + (v - curV) * stride;
                    Object existingNbr = matrix.readState(nbrIdx);
                    if (existingNbr != null && existingNbr != nbr) {
                        return -1;
                    }
                    Integer prevNbr = seenStates.get(nbr);
                    if (prevNbr != null && prevNbr.intValue() != nbrIdx) {
                        return -1;
                    }
                }
            }
            matrix.writeState(stateIdx, self);
            seenStates.put(self, Integer.valueOf(stateIdx));
            for (int p = 0; p < k; p++) {
                Object[] row = neighbors[p];
                int curV = curCoordsScratch[p];
                int stride = strides[p];
                for (int v = 0; v < row.length; v++) {
                    if (v == curV) {
                        continue;
                    }
                    Object nbr = row[v];
                    int nbrIdx = stateIdx + (v - curV) * stride;
                    matrix.writeState(nbrIdx, nbr);
                    seenStates.put(nbr, Integer.valueOf(nbrIdx));
                }
            }
            if (!assigned[stateIdx]) {
                assigned[stateIdx] = true;
                assignedCount++;
            }
            return stateIdx;
        }

        private void switchToFallback() {
            long totalSlots = (long) totalStates * (long) rowStride;
            if (totalSlots > Integer.MAX_VALUE) {
                throw new IllegalStateException(
                    "Non-Cartesian fallback table overflows int: " + totalStates + " * " + rowStride
                );
            }
            Object[] fb = new Object[(int) totalSlots];
            int k = radices.length;
            for (int s = 0; s < totalStates; s++) {
                if (!assigned[s]) {
                    continue;
                }
                int base = s * rowStride;
                for (int p = 0; p < k; p++) {
                    int card = radices[p];
                    int stride = strides[p];
                    int curV = (s / stride) % card;
                    int off = base + propOffsets[p];
                    for (int v = 0; v < card; v++) {
                        fb[off + v] = matrix.readState(s + (v - curV) * stride);
                    }
                }
            }
            cartesian = false;
            matrix.installFallbackFlat(fb);
        }

        private int acceptFallback(Object self, Object[][] neighbors) {
            Integer existing = seenStates.get(self);
            int idx;
            if (existing != null) {
                idx = existing.intValue();
            } else {
                idx = -1;
                for (int s = 0; s < totalStates; s++) {
                    if (matrix.readState(s) == null) {
                        idx = s;
                        break;
                    }
                }
                if (idx < 0) {
                    throw new IllegalStateException(
                        "Non-Cartesian state count exceeded radix product " + totalStates
                    );
                }
            }
            matrix.writeState(idx, self);
            seenStates.put(self, Integer.valueOf(idx));
            int base = idx * rowStride;
            reachableStates.put(self, Boolean.TRUE);
            for (int p = 0; p < radices.length; p++) {
                Object[] row = neighbors[p];
                int off = base + propOffsets[p];
                for (int v = 0; v < row.length; v++) {
                    Object nbr = row[v];
                    matrix.writeFallback(off + v, nbr);
                    if (nbr != null) {
                        reachableStates.put(nbr, Boolean.TRUE);
                    }
                }
            }
            if (!assigned[idx]) {
                assigned[idx] = true;
                assignedCount++;
            }
            return idx;
        }

        private static int inferSelfIndex(Object[] row, Object self) {
            int selfHit = -1;
            int nullHit = -1;
            int nullCount = 0;
            for (int v = 0; v < row.length; v++) {
                Object entry = row[v];
                if (entry == self) {
                    if (selfHit >= 0) {
                        return -1;
                    }
                    selfHit = v;
                } else if (entry == null) {
                    nullHit = v;
                    nullCount++;
                }
            }
            if (selfHit >= 0) {
                return selfHit;
            }
            return nullCount == 1 ? nullHit : -1;
        }
    }

    private static final class EpochFallbackCache {
        final int epoch;
        final WeakIdentityCache<Object> entries = new WeakIdentityCache<Object>();

        EpochFallbackCache(int epoch) {
            this.epoch = epoch;
        }
    }

    private static final class WeakIdentityCache<V> {
        private final ConcurrentHashMap<WeakIdentityKey, V> map = new ConcurrentHashMap<WeakIdentityKey, V>();
        private final ReferenceQueue<Object> queue = new ReferenceQueue<Object>();

        V get(Object key) {
            expunge();
            IdentityProbe probe = IDENTITY_PROBE.get();
            probe.referent = key;
            probe.hash = System.identityHashCode(key);
            try {
                return map.get(probe);
            } finally {
                probe.referent = null;
            }
        }

        void put(Object key, V value) {
            expunge();
            map.put(new WeakIdentityKey(key, queue), value);
        }

        void expunge() {
            Reference<?> ref;
            while ((ref = queue.poll()) != null) {
                map.remove(ref);
            }
        }
    }

    private static final class IdentityProbe {
        Object referent;
        int hash;

        @Override
        public int hashCode() {
            return hash;
        }

        @Override
        public boolean equals(Object o) {
            if (o instanceof WeakIdentityKey) {
                WeakIdentityKey other = (WeakIdentityKey) o;
                return this.hash == other.hash && this.referent != null && this.referent == other.get();
            }
            return this == o;
        }
    }

    private static final class WeakIdentityKey extends WeakReference<Object> {
        final int hash;

        WeakIdentityKey(Object referent, ReferenceQueue<Object> queue) {
            super(referent, queue);
            this.hash = System.identityHashCode(referent);
            WEAK_KEY_ALLOCATIONS.incrementAndGet();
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
            if (o instanceof WeakIdentityKey) {
                WeakIdentityKey other = (WeakIdentityKey) o;
                if (this.hash != other.hash) {
                    return false;
                }
                Object a = this.get();
                Object b = other.get();
                return a != null && a == b;
            }
            if (o instanceof IdentityProbe) {
                IdentityProbe probe = (IdentityProbe) o;
                if (this.hash != probe.hash) {
                    return false;
                }
                Object a = this.get();
                return a != null && a == probe.referent;
            }
            return false;
        }
    }

    /** Weak canonical pool for duplicate {@code int[]} quad vertex buffers. */
    private static final class WeakIntArrayPool {
        private final ConcurrentHashMap<WeakIntArrayKey, WeakIntArrayKey> map =
            new ConcurrentHashMap<WeakIntArrayKey, WeakIntArrayKey>();
        private final ReferenceQueue<int[]> queue = new ReferenceQueue<int[]>();

        int[] intern(int[] values) {
            expunge();
            int hash = hashIntArray(values);
            IntArrayProbe probe = INT_ARRAY_PROBE.get();
            probe.values = values;
            probe.hash = hash;
            try {
                while (true) {
                    WeakIntArrayKey existingKey = map.get(probe);
                    if (existingKey != null) {
                        int[] existing = existingKey.get();
                        if (existing != null) {
                            return existing;
                        }
                        map.remove(existingKey, existingKey);
                        continue;
                    }
                    WeakIntArrayKey fresh = new WeakIntArrayKey(values, hash, queue);
                    WeakIntArrayKey raced = map.putIfAbsent(fresh, fresh);
                    if (raced == null) {
                        return values;
                    }
                    int[] existing = raced.get();
                    if (existing != null) {
                        return existing;
                    }
                    map.remove(raced, raced);
                }
            } finally {
                probe.values = null;
            }
        }

        long size() {
            expunge();
            return map.mappingCount();
        }

        private void expunge() {
            Reference<?> ref;
            while ((ref = queue.poll()) != null) {
                map.remove(ref);
            }
        }
    }

    private static final class IntArrayProbe {
        int[] values;
        int hash;

        @Override
        public int hashCode() {
            return hash;
        }

        @Override
        public boolean equals(Object o) {
            if (o instanceof WeakIntArrayKey) {
                WeakIntArrayKey other = (WeakIntArrayKey) o;
                if (this.hash != other.hash) {
                    return false;
                }
                int[] b = other.get();
                return b != null && this.values != null && (this.values == b || Arrays.equals(this.values, b));
            }
            return this == o;
        }
    }

    private static final class WeakIntArrayKey extends WeakReference<int[]> {
        final int hash;

        WeakIntArrayKey(int[] values, int hash, ReferenceQueue<int[]> queue) {
            super(values, queue);
            this.hash = hash;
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
            if (o instanceof WeakIntArrayKey) {
                WeakIntArrayKey other = (WeakIntArrayKey) o;
                if (this.hash != other.hash) {
                    return false;
                }
                int[] a = this.get();
                int[] b = other.get();
                return a != null && b != null && (a == b || Arrays.equals(a, b));
            }
            if (o instanceof IntArrayProbe) {
                IntArrayProbe probe = (IntArrayProbe) o;
                if (this.hash != probe.hash) {
                    return false;
                }
                int[] a = this.get();
                int[] b = probe.values;
                return a != null && b != null && (a == b || Arrays.equals(a, b));
            }
            return false;
        }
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

    private static long mix64(long h, long k) {
        k *= 0xBF58476D1CE4E5B9L;
        k ^= k >>> 31;
        k *= 0x94D049BB133111EBL;
        h ^= k;
        h = Long.rotateLeft(h, 27) * 0x9E3779B97F4A7C15L + 0x52DCE729L;
        return h;
    }

    private static long fmix64(long h) {
        h ^= h >>> 30;
        h *= 0xBF58476D1CE4E5B9L;
        h ^= h >>> 27;
        h *= 0x94D049BB133111EBL;
        h ^= h >>> 31;
        return h;
    }

    private static long mixIntArray64(long h, int[] values) {
        if (values == null) {
            return mix64(h, 0x517CC1B727220A95L);
        }
        int len = values.length;
        h = mix64(h, (long) len + 1L);
        int i = 0;
        while (i + 1 < len) {
            long pair = (((long) values[i]) << 32) | (values[i + 1] & 0xFFFFFFFFL);
            h = mix64(h, pair);
            i += 2;
        }
        if (i < len) {
            h = mix64(h, values[i] & 0xFFFFFFFFL);
        }
        return h;
    }

    private static long canonicalDoubleBits(double d) {
        return d == 0.0d ? 0L : Double.doubleToLongBits(d);
    }

    // -------------------------------------------------------------------------
    // Default ClassValue-cached adapter implementations and structural layouts
    // -------------------------------------------------------------------------

    private static final class DefaultStateFieldBinder implements StateFieldBinder {
        @Override
        public void bind(Object stateHolder, SharedStateMatrix matrix, int stateIndex) {
            if (stateHolder == null) {
                return;
            }
            StateClassBinding binding = STATE_BINDINGS.get(stateHolder.getClass());
            if (binding.mode == StateClassBinding.MODE_PAIR) {
                if (binding.writePair(stateHolder, matrix, stateIndex)) {
                    return;
                }
            } else if (binding.mode == StateClassBinding.MODE_SLOT) {
                if (binding.writeSlot(stateHolder, new StateSlot(matrix, stateIndex))) {
                    return;
                }
            }
            putFallbackStateSlot(stateHolder, matrix, stateIndex);
        }
    }

    private static final class StateClassBinding {
        static final int MODE_NONE = 0;
        static final int MODE_PAIR = 1;
        static final int MODE_SLOT = 2;
        static final StateClassBinding NONE = new StateClassBinding(MODE_NONE, null, null, null, null);

        final int mode;
        final MethodHandle refGetter;
        final MethodHandle refSetter;
        final MethodHandle idxGetter;
        final MethodHandle idxSetter;

        StateClassBinding(
            int mode,
            MethodHandle refGetter,
            MethodHandle refSetter,
            MethodHandle idxGetter,
            MethodHandle idxSetter
        ) {
            this.mode = mode;
            this.refGetter = refGetter;
            this.refSetter = refSetter;
            this.idxGetter = idxGetter;
            this.idxSetter = idxSetter;
        }

        boolean writePair(Object self, SharedStateMatrix matrix, int stateIdx) {
            try {
                // Write index before matrix so readers seeing a non-null matrix observe the index.
                idxSetter.invokeExact(self, stateIdx);
                Object matObj = matrix;
                refSetter.invokeExact(self, matObj);
                return true;
            } catch (Throwable t) {
                reportError("stateFieldBinder.writePair", t);
                if (t instanceof VirtualMachineError) {
                    throw (VirtualMachineError) t;
                }
                return false;
            }
        }

        boolean writeSlot(Object self, StateSlot slot) {
            try {
                Object slotObj = slot;
                refSetter.invokeExact(self, slotObj);
                return true;
            } catch (Throwable t) {
                reportError("stateFieldBinder.writeSlot", t);
                if (t instanceof VirtualMachineError) {
                    throw (VirtualMachineError) t;
                }
                return false;
            }
        }

        SharedStateMatrix readMatrix(Object self) {
            try {
                Object raw = refGetter.invokeExact(self);
                return raw instanceof SharedStateMatrix ? (SharedStateMatrix) raw : null;
            } catch (Throwable t) {
                reportError("stateFieldBinder.readMatrix", t);
                if (t instanceof VirtualMachineError) {
                    throw (VirtualMachineError) t;
                }
                return null;
            }
        }

        int readIndex(Object self) {
            try {
                return (int) idxGetter.invokeExact(self);
            } catch (Throwable t) {
                reportError("stateFieldBinder.readIndex", t);
                if (t instanceof VirtualMachineError) {
                    throw (VirtualMachineError) t;
                }
                return -1;
            }
        }

        StateSlot readSlot(Object self) {
            try {
                Object raw = refGetter.invokeExact(self);
                return raw instanceof StateSlot ? (StateSlot) raw : null;
            } catch (Throwable t) {
                reportError("stateFieldBinder.readSlot", t);
                if (t instanceof VirtualMachineError) {
                    throw (VirtualMachineError) t;
                }
                return null;
            }
        }
    }

    private static final class DefaultRendererCacheAdapter implements RendererCacheAdapter {
        private final boolean isEntity;

        DefaultRendererCacheAdapter(boolean isEntity) {
            this.isEntity = isEntity;
        }

        @Override
        public int getEpoch(Object type) {
            if (type == null) {
                return 0;
            }
            RendererFieldBinding binding = RENDERER_BINDINGS.get(type.getClass());
            if (binding.hasFields()) {
                Object raw = binding.getRenderer(type);
                if (raw instanceof RendererCacheEntry) {
                    return ((RendererCacheEntry) raw).epoch;
                }
                return binding.getEpoch(type);
            }
            EpochFallbackCache cache = isEntity ? entityFallbackCache : blockEntityFallbackCache;
            if (cache == null) {
                return 0;
            }
            WEAK_KEY_FALLBACKS.incrementAndGet();
            Object cached = cache.entries.get(type);
            if (cached instanceof RendererCacheEntry) {
                return ((RendererCacheEntry) cached).epoch;
            }
            return cached != null ? cache.epoch : 0;
        }

        @Override
        public Object getRenderer(Object type) {
            if (type == null) {
                return null;
            }
            RendererFieldBinding binding = RENDERER_BINDINGS.get(type.getClass());
            if (binding.hasFields()) {
                Object cached = binding.getRenderer(type);
                if (cached instanceof RendererCacheEntry) {
                    cached = ((RendererCacheEntry) cached).renderer;
                }
                return cached == NULL_RENDERER_SENTINEL ? null : cached;
            }
            EpochFallbackCache cache = isEntity ? entityFallbackCache : blockEntityFallbackCache;
            if (cache == null) {
                return null;
            }
            WEAK_KEY_FALLBACKS.incrementAndGet();
            Object cached = cache.entries.get(type);
            if (cached instanceof RendererCacheEntry) {
                cached = ((RendererCacheEntry) cached).renderer;
            }
            return cached == NULL_RENDERER_SENTINEL ? null : cached;
        }

        @Override
        public void set(Object type, Object renderer, int epoch) {
            if (type == null) {
                return;
            }
            RendererFieldBinding binding = RENDERER_BINDINGS.get(type.getClass());
            if (binding.hasFields()) {
                binding.set(type, renderer, epoch);
                return;
            }
            storeFallbackRenderer(type, null, renderer, epoch, isEntity);
        }
    }

    private static final class RendererFieldBinding {
        static final RendererFieldBinding NONE = new RendererFieldBinding(null, null, null, null);

        private final MethodHandle rendererGetter;
        private final MethodHandle rendererSetter;
        private final MethodHandle epochGetter;
        private final MethodHandle epochSetter;

        RendererFieldBinding(
            MethodHandle rendererGetter,
            MethodHandle rendererSetter,
            MethodHandle epochGetter,
            MethodHandle epochSetter
        ) {
            this.rendererGetter = rendererGetter;
            this.rendererSetter = rendererSetter;
            this.epochGetter = epochGetter;
            this.epochSetter = epochSetter;
        }

        boolean hasFields() {
            return epochGetter != null;
        }

        int getEpoch(Object type) {
            try {
                return (int) epochGetter.invokeExact(type);
            } catch (Throwable t) {
                reportError("rendererCache.getEpoch", t);
                if (t instanceof VirtualMachineError) {
                    throw (VirtualMachineError) t;
                }
                return 0;
            }
        }

        Object getRenderer(Object type) {
            try {
                return rendererGetter.invokeExact(type);
            } catch (Throwable t) {
                reportError("rendererCache.getRenderer", t);
                if (t instanceof VirtualMachineError) {
                    throw (VirtualMachineError) t;
                }
                return null;
            }
        }

        void set(Object type, Object renderer, int epoch) {
            try {
                rendererSetter.invokeExact(type, renderer);
                epochSetter.invokeExact(type, epoch);
            } catch (Throwable t) {
                reportError("rendererCache.set", t);
                if (t instanceof VirtualMachineError) {
                    throw (VirtualMachineError) t;
                }
            }
        }

        void setEntry(Object type, RendererCacheEntry entry) {
            try {
                Object boxed = entry;
                rendererSetter.invokeExact(type, boxed);
                if (epochSetter != null && rendererEpoch == entry.epoch) {
                    epochSetter.invokeExact(type, entry.epoch);
                }
            } catch (Throwable t) {
                reportError("rendererCache.set", t);
                if (t instanceof VirtualMachineError) {
                    throw (VirtualMachineError) t;
                }
            }
        }
    }

    private static final class RendererMemberConfig {
        static final RendererMemberConfig DEFAULT = new RendererMemberConfig(
            "getType", null, "getType", null, "renderers", "renderers", null, null, true
        );

        final String entityGetType;
        final String entityGetTypeDesc;
        final String beGetType;
        final String beGetTypeDesc;
        final String entityRenderersField;
        final String beRenderersField;
        final String playerClass;
        final String mannequinClass;
        final boolean allowLegacy121Fallback;
        final AccessorClassValue entityTypeAccessors;
        final AccessorClassValue blockEntityTypeAccessors;
        final AccessorClassValue entityDispatcherAccessors;
        final AccessorClassValue blockEntityDispatcherAccessors;

        RendererMemberConfig(
            String entityGetType,
            String entityGetTypeDesc,
            String beGetType,
            String beGetTypeDesc,
            String entityRenderersField,
            String beRenderersField,
            String playerClass,
            String mannequinClass,
            boolean allowLegacy121Fallback
        ) {
            this.entityGetType = entityGetType;
            this.entityGetTypeDesc = entityGetTypeDesc;
            this.beGetType = beGetType;
            this.beGetTypeDesc = beGetTypeDesc;
            this.entityRenderersField = entityRenderersField;
            this.beRenderersField = beRenderersField;
            this.playerClass = playerClass;
            this.mannequinClass = mannequinClass;
            this.allowLegacy121Fallback = allowLegacy121Fallback;
            this.entityTypeAccessors = new AccessorClassValue(AccessorClassValue.KIND_ENTITY_TYPE, this);
            this.blockEntityTypeAccessors = new AccessorClassValue(AccessorClassValue.KIND_BE_TYPE, this);
            this.entityDispatcherAccessors = new AccessorClassValue(AccessorClassValue.KIND_ENTITY_DISP, this);
            this.blockEntityDispatcherAccessors = new AccessorClassValue(AccessorClassValue.KIND_BE_DISP, this);
        }

        boolean matches(
            String eMethod,
            String eDesc,
            String bMethod,
            String bDesc,
            String eField,
            String bField,
            String pClass,
            String mClass
        ) {
            return entityGetType.equals(eMethod)
                && Objects.equals(entityGetTypeDesc, eDesc)
                && beGetType.equals(bMethod)
                && Objects.equals(beGetTypeDesc, bDesc)
                && entityRenderersField.equals(eField)
                && beRenderersField.equals(bField)
                && Objects.equals(playerClass, pClass)
                && Objects.equals(mannequinClass, mClass);
        }
    }

    private static final class AccessorClassValue extends ClassValue<ObjectHandleAccessor> {
        static final int KIND_ENTITY_TYPE = 0;
        static final int KIND_BE_TYPE = 1;
        static final int KIND_ENTITY_DISP = 2;
        static final int KIND_BE_DISP = 3;

        private final int kind;
        private final RendererMemberConfig config;

        AccessorClassValue(int kind, RendererMemberConfig config) {
            this.kind = kind;
            this.config = config;
        }

        @Override
        protected ObjectHandleAccessor computeValue(Class<?> type) {
            switch (kind) {
                case KIND_ENTITY_TYPE:
                    return LayoutInspector.inspectRendererTypeAccessor(type, true, config);
                case KIND_BE_TYPE:
                    return LayoutInspector.inspectRendererTypeAccessor(type, false, config);
                case KIND_ENTITY_DISP:
                    return LayoutInspector.inspectDispatcherRenderers(type, true, config);
                case KIND_BE_DISP:
                    return LayoutInspector.inspectDispatcherRenderers(type, false, config);
                default:
                    return ObjectHandleAccessor.NONE;
            }
        }
    }

    private static final class ObjectHandleAccessor {
        static final ObjectHandleAccessor NONE = new ObjectHandleAccessor(null);

        private final MethodHandle getter;

        ObjectHandleAccessor(MethodHandle getter) {
            this.getter = getter;
        }

        boolean isAvailable() {
            return getter != null;
        }

        Object get(Object target, String hook) {
            try {
                return getter.invokeExact(target);
            } catch (Throwable t) {
                reportError(hook, t);
                if (t instanceof VirtualMachineError) {
                    throw (VirtualMachineError) t;
                }
                return null;
            }
        }
    }

    private static final class DefaultQuadKeyExtractor implements StructuralKeyExtractor {
        @Override
        public Object extractKey(Object quad) {
            if (quad == null) {
                return null;
            }
            Class<?> cls = quad.getClass();
            QuadClassLayout layout = QUAD_LAYOUTS.get(cls);
            if (layout.mode == QuadClassLayout.MODE_VALUE) {
                return quad;
            }
            if (layout.mode == QuadClassLayout.MODE_UNSUPPORTED) {
                return null;
            }
            try {
                if (layout.mode == QuadClassLayout.MODE_CANONICAL) {
                    int[] vertices = (int[]) layout.verticesGetter.invokeExact(quad);
                    if (vertices == null) {
                        return null;
                    }
                    vertices = internVerticesInPlace(quad, vertices, layout.verticesSetter);
                    int tint = (int) layout.tintGetter.invokeExact(quad);
                    Object dir = layout.directionGetter.invokeExact(quad);
                    Object sprite = layout.spriteGetter.invokeExact(quad);
                    boolean shade = (boolean) layout.shadeGetter.invokeExact(quad);
                    return new CanonicalBakedQuadKey(cls, vertices, tint, dir, sprite, shade);
                }
                return layout.extractGeneral(cls, quad);
            } catch (Throwable t) {
                reportError("quadKeyExtractor", t);
                if (t instanceof VirtualMachineError) {
                    throw (VirtualMachineError) t;
                }
                return null;
            }
        }
    }

    private static final class QuadClassLayout {
        static final int MODE_UNSUPPORTED = 0;
        static final int MODE_VALUE = 1;
        static final int MODE_CANONICAL = 2;
        static final int MODE_GENERAL = 3;
        static final int MIN_QUAD_VERTEX_INTS = 32;
        static final QuadClassLayout UNSUPPORTED = new QuadClassLayout(MODE_UNSUPPORTED);
        static final QuadClassLayout VALUE = new QuadClassLayout(MODE_VALUE);

        final int mode;
        // Canonical 5-field layout: (int[] vertices, int tintIndex, Enum direction, Object sprite, boolean shade).
        final MethodHandle verticesGetter;
        final MethodHandle verticesSetter;
        final MethodHandle tintGetter;
        final MethodHandle directionGetter;
        final MethodHandle spriteGetter;
        final MethodHandle shadeGetter;

        // General layout.
        final MethodHandle[] intArrayGetters;
        final MethodHandle[] intArraySetters;
        final MethodHandle getVerticesMethod;
        final MethodHandle[] intGetters;
        final MethodHandle[] longGetters;
        final MethodHandle[] floatGetters;
        final MethodHandle[] doubleGetters;
        final MethodHandle[] boolGetters;
        final MethodHandle[] refGetters;

        private QuadClassLayout(int mode) {
            this.mode = mode;
            this.verticesGetter = null;
            this.verticesSetter = null;
            this.tintGetter = null;
            this.directionGetter = null;
            this.spriteGetter = null;
            this.shadeGetter = null;
            this.intArrayGetters = null;
            this.intArraySetters = null;
            this.getVerticesMethod = null;
            this.intGetters = null;
            this.longGetters = null;
            this.floatGetters = null;
            this.doubleGetters = null;
            this.boolGetters = null;
            this.refGetters = null;
        }

        QuadClassLayout(
            MethodHandle verticesGetter,
            MethodHandle verticesSetter,
            MethodHandle tintGetter,
            MethodHandle directionGetter,
            MethodHandle spriteGetter,
            MethodHandle shadeGetter
        ) {
            this.mode = MODE_CANONICAL;
            this.verticesGetter = verticesGetter;
            this.verticesSetter = verticesSetter;
            this.tintGetter = tintGetter;
            this.directionGetter = directionGetter;
            this.spriteGetter = spriteGetter;
            this.shadeGetter = shadeGetter;
            this.intArrayGetters = null;
            this.intArraySetters = null;
            this.getVerticesMethod = null;
            this.intGetters = null;
            this.longGetters = null;
            this.floatGetters = null;
            this.doubleGetters = null;
            this.boolGetters = null;
            this.refGetters = null;
        }

        QuadClassLayout(
            MethodHandle[] intArrayGetters,
            MethodHandle[] intArraySetters,
            MethodHandle getVerticesMethod,
            MethodHandle[] intGetters,
            MethodHandle[] longGetters,
            MethodHandle[] floatGetters,
            MethodHandle[] doubleGetters,
            MethodHandle[] boolGetters,
            MethodHandle[] refGetters
        ) {
            this.mode = MODE_GENERAL;
            this.verticesGetter = null;
            this.verticesSetter = null;
            this.tintGetter = null;
            this.directionGetter = null;
            this.spriteGetter = null;
            this.shadeGetter = null;
            this.intArrayGetters = intArrayGetters;
            this.intArraySetters = intArraySetters;
            this.getVerticesMethod = getVerticesMethod;
            this.intGetters = intGetters;
            this.longGetters = longGetters;
            this.floatGetters = floatGetters;
            this.doubleGetters = doubleGetters;
            this.boolGetters = boolGetters;
            this.refGetters = refGetters;
        }

        Object extractGeneral(Class<?> cls, Object quad) throws Throwable {
            int[][] intArrays = new int[intArrayGetters.length][];
            int primaryIdx = -1;
            int firstNonNull = -1;
            for (int i = 0; i < intArrayGetters.length; i++) {
                int[] arr = (int[]) intArrayGetters[i].invokeExact(quad);
                intArrays[i] = arr;
                if (arr != null) {
                    if (firstNonNull < 0) {
                        firstNonNull = i;
                    }
                    if (primaryIdx < 0 && arr.length >= MIN_QUAD_VERTEX_INTS) {
                        primaryIdx = i;
                    }
                }
            }
            int[] primary = null;
            if (primaryIdx >= 0) {
                primary = internVerticesInPlace(quad, intArrays[primaryIdx], intArraySetters[primaryIdx]);
                intArrays[primaryIdx] = primary;
            } else if (getVerticesMethod != null) {
                int[] viaMethod = (int[]) getVerticesMethod.invokeExact(quad);
                if (viaMethod != null) {
                    primary = internVerticesInPlace(quad, viaMethod, null);
                }
            }
            if (primary == null && firstNonNull >= 0) {
                primary = internVerticesInPlace(quad, intArrays[firstNonNull], intArraySetters[firstNonNull]);
                intArrays[firstNonNull] = primary;
            }
            if (primary == null) {
                return null;
            }

            long h = mix64(0x243F6A8885A308D3L, System.identityHashCode(cls));
            h = mixIntArray64(h, primary);
            for (int i = 0; i < intArrays.length; i++) {
                h = mixIntArray64(h, intArrays[i]);
            }

            int boolWords = (boolGetters.length + 63) >>> 6;
            int primLen = intGetters.length + longGetters.length + floatGetters.length
                + doubleGetters.length + boolWords;
            long[] prims = primLen == 0 ? EMPTY_LONGS : new long[primLen];
            int pi = 0;
            for (int i = 0; i < intGetters.length; i++) {
                long v = (int) intGetters[i].invokeExact(quad);
                prims[pi++] = v;
                h = mix64(h, v);
            }
            for (int i = 0; i < longGetters.length; i++) {
                long v = (long) longGetters[i].invokeExact(quad);
                prims[pi++] = v;
                h = mix64(h, v);
            }
            for (int i = 0; i < floatGetters.length; i++) {
                float f = (float) floatGetters[i].invokeExact(quad);
                long v = f == 0.0f ? 0L : Float.floatToIntBits(f);
                prims[pi++] = v;
                h = mix64(h, v);
            }
            for (int i = 0; i < doubleGetters.length; i++) {
                double d = (double) doubleGetters[i].invokeExact(quad);
                long v = canonicalDoubleBits(d);
                prims[pi++] = v;
                h = mix64(h, v);
            }
            for (int w = 0; w < boolWords; w++) {
                long bits = 0L;
                int base = w << 6;
                int end = Math.min(boolGetters.length, base + 64);
                for (int i = base; i < end; i++) {
                    if ((boolean) boolGetters[i].invokeExact(quad)) {
                        bits |= 1L << (i - base);
                    }
                }
                prims[pi++] = bits;
                h = mix64(h, bits);
            }

            Object[] refs = refGetters.length == 0 ? EMPTY_OBJECTS : new Object[refGetters.length];
            for (int i = 0; i < refGetters.length; i++) {
                Object r = refGetters[i].invokeExact(quad);
                refs[i] = r;
                h = mixRef64(h, r);
            }
            return new GeneralBakedQuadKey(cls, fmix64(h), primary, intArrays, prims, refs);
        }
    }

    private static final long[] EMPTY_LONGS = new long[0];

    private static long mixRef64(long h, Object r) {
        if (r == null) {
            return mix64(h, 0x9E3779B97F4A7C15L);
        }
        if (r instanceof Enum<?>) {
            Enum<?> e = (Enum<?>) r;
            h = mix64(h, System.identityHashCode(e.getDeclaringClass()));
            return mix64(h, (long) e.ordinal() + 1L);
        }
        if (r instanceof int[]) {
            return mixIntArray64(h, (int[]) r);
        }
        if (r instanceof float[]) {
            float[] a = (float[]) r;
            h = mix64(h, (long) a.length + 1L);
            for (int i = 0; i < a.length; i++) {
                h = mix64(h, a[i] == 0.0f ? 0L : Float.floatToIntBits(a[i]));
            }
            return h;
        }
        if (r instanceof double[]) {
            double[] a = (double[]) r;
            h = mix64(h, (long) a.length + 1L);
            for (int i = 0; i < a.length; i++) {
                h = mix64(h, canonicalDoubleBits(a[i]));
            }
            return h;
        }
        if (r instanceof boolean[]) {
            return mix64(h, Arrays.hashCode((boolean[]) r));
        }
        if (r instanceof byte[]) {
            return mix64(h, Arrays.hashCode((byte[]) r));
        }
        if (r instanceof short[]) {
            return mix64(h, Arrays.hashCode((short[]) r));
        }
        if (r instanceof char[]) {
            return mix64(h, Arrays.hashCode((char[]) r));
        }
        if (r instanceof long[]) {
            return mix64(h, Arrays.hashCode((long[]) r));
        }
        if (r instanceof Object[]) {
            return mix64(h, Arrays.deepHashCode((Object[]) r));
        }
        return mix64(h, r.hashCode());
    }

    private static boolean deepFieldEquals(Object a, Object b) {
        if (a == b) {
            return true;
        }
        if (a == null || b == null) {
            return false;
        }
        if (a.getClass().isArray() && b.getClass().isArray()) {
            if (a instanceof int[] && b instanceof int[]) {
                return Arrays.equals((int[]) a, (int[]) b);
            }
            if (a instanceof float[] && b instanceof float[]) {
                return Arrays.equals((float[]) a, (float[]) b);
            }
            if (a instanceof double[] && b instanceof double[]) {
                return Arrays.equals((double[]) a, (double[]) b);
            }
            if (a instanceof long[] && b instanceof long[]) {
                return Arrays.equals((long[]) a, (long[]) b);
            }
            if (a instanceof boolean[] && b instanceof boolean[]) {
                return Arrays.equals((boolean[]) a, (boolean[]) b);
            }
            if (a instanceof byte[] && b instanceof byte[]) {
                return Arrays.equals((byte[]) a, (byte[]) b);
            }
            if (a instanceof short[] && b instanceof short[]) {
                return Arrays.equals((short[]) a, (short[]) b);
            }
            if (a instanceof char[] && b instanceof char[]) {
                return Arrays.equals((char[]) a, (char[]) b);
            }
            if (a instanceof Object[] && b instanceof Object[]) {
                return Arrays.deepEquals((Object[]) a, (Object[]) b);
            }
            return false;
        }
        return a.equals(b);
    }

    private static final class CanonicalBakedQuadKey {
        private final Class<?> type;
        private final long hash64;
        private final int hash32;
        private final int[] vertices;
        private final int tintIndex;
        private final Object direction;
        private final Object sprite;
        private final boolean shade;

        CanonicalBakedQuadKey(
            Class<?> type,
            int[] vertices,
            int tintIndex,
            Object direction,
            Object sprite,
            boolean shade
        ) {
            this.type = type;
            this.vertices = vertices;
            this.tintIndex = tintIndex;
            this.direction = direction;
            this.sprite = sprite;
            this.shade = shade;
            long h = mix64(0x13198A2E03707344L, System.identityHashCode(type));
            h = mixIntArray64(h, vertices);
            h = mix64(h, tintIndex);
            h = mixRef64(h, direction);
            h = mix64(h, sprite == null ? 0L : sprite.hashCode());
            h = mix64(h, shade ? 1L : 2L);
            this.hash64 = fmix64(h);
            this.hash32 = (int) (this.hash64 ^ (this.hash64 >>> 32));
        }

        @Override
        public int hashCode() {
            return hash32;
        }

        @Override
        public boolean equals(Object o) {
            if (this == o) {
                return true;
            }
            if (!(o instanceof CanonicalBakedQuadKey)) {
                return false;
            }
            CanonicalBakedQuadKey other = (CanonicalBakedQuadKey) o;
            return this.hash64 == other.hash64
                && this.type == other.type
                && this.tintIndex == other.tintIndex
                && this.shade == other.shade
                && Objects.equals(this.direction, other.direction)
                && Objects.equals(this.sprite, other.sprite)
                && (this.vertices == other.vertices || Arrays.equals(this.vertices, other.vertices));
        }
    }

    private static final class GeneralBakedQuadKey {
        private final Class<?> type;
        private final long hash64;
        private final int hash32;
        private final int[] primary;
        private final int[][] intArrays;
        private final long[] primitives;
        private final Object[] refs;

        GeneralBakedQuadKey(
            Class<?> type,
            long hash64,
            int[] primary,
            int[][] intArrays,
            long[] primitives,
            Object[] refs
        ) {
            this.type = type;
            this.hash64 = hash64;
            this.hash32 = (int) (hash64 ^ (hash64 >>> 32));
            this.primary = primary;
            this.intArrays = intArrays;
            this.primitives = primitives;
            this.refs = refs;
        }

        @Override
        public int hashCode() {
            return hash32;
        }

        @Override
        public boolean equals(Object o) {
            if (this == o) {
                return true;
            }
            if (!(o instanceof GeneralBakedQuadKey)) {
                return false;
            }
            GeneralBakedQuadKey other = (GeneralBakedQuadKey) o;
            if (this.hash64 != other.hash64
                || this.type != other.type
                || this.intArrays.length != other.intArrays.length
                || this.refs.length != other.refs.length
                || !(this.primary == other.primary || Arrays.equals(this.primary, other.primary))
                || !Arrays.equals(this.primitives, other.primitives)) {
                return false;
            }
            for (int i = 0; i < this.intArrays.length; i++) {
                if (this.intArrays[i] != other.intArrays[i]
                    && !Arrays.equals(this.intArrays[i], other.intArrays[i])) {
                    return false;
                }
            }
            for (int i = 0; i < this.refs.length; i++) {
                if (!deepFieldEquals(this.refs[i], other.refs[i])) {
                    return false;
                }
            }
            return true;
        }
    }

    private static final class DefaultShapeKeyExtractor implements StructuralKeyExtractor {
        @Override
        public Object extractKey(Object shape) {
            if (shape == null) {
                return null;
            }
            Class<?> cls = shape.getClass();
            ShapeClassLayout layout = SHAPE_LAYOUTS.get(cls);
            if (layout.mode == ShapeClassLayout.MODE_VALUE) {
                return shape;
            }
            if (layout.mode == ShapeClassLayout.MODE_UNSUPPORTED) {
                return null;
            }
            ShapeBuffer buf = SHAPE_BUFFER.get();
            buf.begin(cls);
            try {
                if (!buf.encodeRoot(shape, layout)) {
                    return null;
                }
                buf.finishHash();
                return buf.snapshot();
            } catch (Throwable t) {
                reportError("shapeKeyExtractor", t);
                if (t instanceof VirtualMachineError) {
                    throw (VirtualMachineError) t;
                }
                return null;
            } finally {
                buf.clearRefs();
            }
        }
    }

    private static final class ShapeClassLayout {
        static final int MODE_UNSUPPORTED = 0;
        static final int MODE_VALUE = 1;
        static final int MODE_STRUCTURAL = 2;
        static final byte KIND_INT = 1;
        static final byte KIND_LONG = 2;
        static final byte KIND_FLOAT = 3;
        static final byte KIND_DOUBLE = 4;
        static final byte KIND_BOOL = 5;
        static final byte KIND_REF = 6;
        static final ShapeClassLayout UNSUPPORTED = new ShapeClassLayout(MODE_UNSUPPORTED, false, null, null);
        static final ShapeClassLayout VALUE = new ShapeClassLayout(MODE_VALUE, false, null, null);

        final int mode;
        final boolean hasShapeTypedField;
        final byte[] kinds;
        final MethodHandle[] getters;

        ShapeClassLayout(int mode, boolean hasShapeTypedField, byte[] kinds, MethodHandle[] getters) {
            this.mode = mode;
            this.hasShapeTypedField = hasShapeTypedField;
            this.kinds = kinds;
            this.getters = getters;
        }
    }

    private static final class DoubleListAccessor {
        static final int MODE_NONE = 0;
        static final int MODE_TO_ARRAY = 1;
        static final int MODE_INDEXED = 2;
        static final int MODE_LIST = 3;
        static final int MAX_ELEMENTS = 16384;
        static final DoubleListAccessor NONE = new DoubleListAccessor(MODE_NONE, null, null);
        static final DoubleListAccessor LIST = new DoubleListAccessor(MODE_LIST, null, null);

        final int mode;
        final MethodHandle primary;
        final MethodHandle secondary;

        DoubleListAccessor(int mode, MethodHandle primary, MethodHandle secondary) {
            this.mode = mode;
            this.primary = primary;
            this.secondary = secondary;
        }

        boolean appendTo(Object obj, ShapeBuffer buf) throws Throwable {
            if (mode == MODE_TO_ARRAY) {
                double[] arr = (double[]) primary.invokeExact(obj);
                if (arr == null || arr.length > MAX_ELEMENTS) {
                    return false;
                }
                buf.appendLong(ShapeBuffer.TAG_DOUBLE_LIST);
                buf.appendLong(arr.length);
                for (int i = 0; i < arr.length; i++) {
                    buf.appendLong(canonicalDoubleBits(arr[i]));
                }
                return true;
            }
            if (mode == MODE_INDEXED) {
                int size = (int) primary.invokeExact(obj);
                if (size < 0 || size > MAX_ELEMENTS) {
                    return false;
                }
                buf.appendLong(ShapeBuffer.TAG_DOUBLE_LIST);
                buf.appendLong(size);
                for (int i = 0; i < size; i++) {
                    double d = (double) secondary.invokeExact(obj, i);
                    buf.appendLong(canonicalDoubleBits(d));
                }
                return true;
            }
            if (mode == MODE_LIST) {
                List<?> list = (List<?>) obj;
                int size = list.size();
                if (size < 0 || size > MAX_ELEMENTS) {
                    return false;
                }
                buf.appendLong(ShapeBuffer.TAG_DOUBLE_LIST);
                buf.appendLong(size);
                for (int i = 0; i < size; i++) {
                    Object elem = list.get(i);
                    if (!(elem instanceof Number)) {
                        return false;
                    }
                    buf.appendLong(canonicalDoubleBits(((Number) elem).doubleValue()));
                }
                return true;
            }
            return false;
        }
    }

    private static final class ShapeBuffer {
        static final int MAX_DEPTH = 4;
        static final long TAG_NULL = 0x1001L;
        static final long TAG_BITSET = 0x1002L;
        static final long TAG_DOUBLE_ARRAY = 0x1003L;
        static final long TAG_DOUBLE_LIST = 0x1004L;
        static final long TAG_FLOAT_ARRAY = 0x1005L;
        static final long TAG_INT_ARRAY = 0x1006L;
        static final long TAG_LONG_ARRAY = 0x1007L;
        static final long TAG_BOOL_ARRAY = 0x1008L;
        static final long TAG_BYTE_ARRAY = 0x1009L;
        static final long TAG_SHORT_ARRAY = 0x100AL;
        static final long TAG_CHAR_ARRAY = 0x100BL;
        static final long TAG_REF = 0x100CL;
        static final long TAG_NESTED = 0x100DL;

        static final int INITIAL_DATA_CAPACITY = 64;
        static final int INITIAL_REF_CAPACITY = 8;
        static final int MAX_RETAINED_CAPACITY = SHAPE_BUFFER_TRIM_THRESHOLD;

        long generation = SHAPE_BUFFER_GENERATION.get();
        Class<?> type;
        long[] data = new long[INITIAL_DATA_CAPACITY];
        int dataLen;
        Object[] refs = new Object[INITIAL_REF_CAPACITY];
        int refLen;
        Object[] stack = new Object[MAX_DEPTH + 1];
        int stackDepth;
        boolean sawShapeSignal;
        long hash64;
        int hash32;

        void begin(Class<?> rootType) {
            long currentGen = SHAPE_BUFFER_GENERATION.get();
            if (this.generation != currentGen) {
                this.generation = currentGen;
                trimOversized();
            }
            this.type = rootType;
            this.dataLen = 0;
            this.refLen = 0;
            this.stackDepth = 0;
            this.sawShapeSignal = false;
            this.hash64 = mix64(0xA4093822299F31D0L, System.identityHashCode(rootType));
        }

        void trimOversized() {
            if (data.length > MAX_RETAINED_CAPACITY) {
                data = new long[INITIAL_DATA_CAPACITY];
            }
            if (refs.length > MAX_RETAINED_CAPACITY) {
                refs = new Object[INITIAL_REF_CAPACITY];
            }
        }

        void appendLong(long v) {
            if (dataLen == data.length) {
                data = Arrays.copyOf(data, data.length << 1);
            }
            data[dataLen++] = v;
            hash64 = mix64(hash64, v);
        }

        void appendRef(Object r) {
            if (refLen == refs.length) {
                refs = Arrays.copyOf(refs, refs.length << 1);
            }
            refs[refLen++] = r;
            hash64 = mixRef64(hash64, r);
        }

        boolean encodeRoot(Object root, ShapeClassLayout layout) throws Throwable {
            stack[stackDepth++] = root;
            try {
                if (!encodeFields(root, layout, 0)) {
                    return false;
                }
                return sawShapeSignal;
            } finally {
                stack[--stackDepth] = null;
            }
        }

        private boolean encodeFields(Object obj, ShapeClassLayout layout, int depth) throws Throwable {
            if (layout.hasShapeTypedField) {
                sawShapeSignal = true;
            }
            byte[] kinds = layout.kinds;
            MethodHandle[] getters = layout.getters;
            for (int i = 0; i < kinds.length; i++) {
                switch (kinds[i]) {
                    case ShapeClassLayout.KIND_INT:
                        appendLong((int) getters[i].invokeExact(obj));
                        break;
                    case ShapeClassLayout.KIND_LONG:
                        appendLong((long) getters[i].invokeExact(obj));
                        break;
                    case ShapeClassLayout.KIND_FLOAT: {
                        float f = (float) getters[i].invokeExact(obj);
                        appendLong(f == 0.0f ? 0L : Float.floatToIntBits(f));
                        break;
                    }
                    case ShapeClassLayout.KIND_DOUBLE:
                        appendLong(canonicalDoubleBits((double) getters[i].invokeExact(obj)));
                        break;
                    case ShapeClassLayout.KIND_BOOL:
                        appendLong((boolean) getters[i].invokeExact(obj) ? 1L : 0L);
                        break;
                    case ShapeClassLayout.KIND_REF: {
                        Object val = getters[i].invokeExact(obj);
                        if (!encodeObject(val, depth)) {
                            return false;
                        }
                        break;
                    }
                    default:
                        return false;
                }
            }
            return true;
        }

        private boolean encodeObject(Object val, int depth) throws Throwable {
            if (val == null) {
                appendLong(TAG_NULL);
                return true;
            }
            if (val instanceof BitSet) {
                sawShapeSignal = true;
                long[] words = ((BitSet) val).toLongArray();
                if (words.length > DoubleListAccessor.MAX_ELEMENTS) {
                    return false;
                }
                appendLong(TAG_BITSET);
                appendLong(words.length);
                for (int i = 0; i < words.length; i++) {
                    appendLong(words[i]);
                }
                return true;
            }
            if (val instanceof double[]) {
                sawShapeSignal = true;
                double[] a = (double[]) val;
                if (a.length > DoubleListAccessor.MAX_ELEMENTS) {
                    return false;
                }
                appendLong(TAG_DOUBLE_ARRAY);
                appendLong(a.length);
                for (int i = 0; i < a.length; i++) {
                    appendLong(canonicalDoubleBits(a[i]));
                }
                return true;
            }
            if (val instanceof float[]) {
                sawShapeSignal = true;
                float[] a = (float[]) val;
                if (a.length > DoubleListAccessor.MAX_ELEMENTS) {
                    return false;
                }
                appendLong(TAG_FLOAT_ARRAY);
                appendLong(a.length);
                for (int i = 0; i < a.length; i++) {
                    appendLong(a[i] == 0.0f ? 0L : Float.floatToIntBits(a[i]));
                }
                return true;
            }
            if (val instanceof int[]) {
                sawShapeSignal = true;
                int[] a = (int[]) val;
                if (a.length > DoubleListAccessor.MAX_ELEMENTS) {
                    return false;
                }
                appendLong(TAG_INT_ARRAY);
                appendLong(a.length);
                for (int i = 0; i < a.length; i++) {
                    appendLong(a[i]);
                }
                return true;
            }
            if (val instanceof long[]) {
                sawShapeSignal = true;
                long[] a = (long[]) val;
                if (a.length > DoubleListAccessor.MAX_ELEMENTS) {
                    return false;
                }
                appendLong(TAG_LONG_ARRAY);
                appendLong(a.length);
                for (int i = 0; i < a.length; i++) {
                    appendLong(a[i]);
                }
                return true;
            }
            if (val instanceof boolean[]) {
                boolean[] a = (boolean[]) val;
                if (a.length > DoubleListAccessor.MAX_ELEMENTS) {
                    return false;
                }
                appendLong(TAG_BOOL_ARRAY);
                appendLong(a.length);
                for (int i = 0; i < a.length; i++) {
                    appendLong(a[i] ? 1L : 0L);
                }
                return true;
            }
            if (val instanceof byte[]) {
                byte[] a = (byte[]) val;
                if (a.length > DoubleListAccessor.MAX_ELEMENTS) {
                    return false;
                }
                appendLong(TAG_BYTE_ARRAY);
                appendLong(a.length);
                for (int i = 0; i < a.length; i++) {
                    appendLong(a[i]);
                }
                return true;
            }
            if (val instanceof short[]) {
                short[] a = (short[]) val;
                if (a.length > DoubleListAccessor.MAX_ELEMENTS) {
                    return false;
                }
                appendLong(TAG_SHORT_ARRAY);
                appendLong(a.length);
                for (int i = 0; i < a.length; i++) {
                    appendLong(a[i]);
                }
                return true;
            }
            if (val instanceof char[]) {
                char[] a = (char[]) val;
                if (a.length > DoubleListAccessor.MAX_ELEMENTS) {
                    return false;
                }
                appendLong(TAG_CHAR_ARRAY);
                appendLong(a.length);
                for (int i = 0; i < a.length; i++) {
                    appendLong(a[i]);
                }
                return true;
            }
            if (val instanceof Enum<?>
                || val instanceof Number
                || val instanceof Boolean
                || val instanceof String
                || val instanceof Character
                || val instanceof Class<?>) {
                appendLong(TAG_REF);
                appendRef(val);
                return true;
            }
            Class<?> valCls = val.getClass();
            if (valCls.isArray()) {
                return false;
            }
            DoubleListAccessor dla = DOUBLE_LIST_ACCESSORS.get(valCls);
            if (dla.mode != DoubleListAccessor.MODE_NONE) {
                sawShapeSignal = true;
                return dla.appendTo(val, this);
            }
            if (depth >= MAX_DEPTH) {
                return false;
            }
            for (int i = 0; i < stackDepth; i++) {
                if (stack[i] == val) {
                    return false;
                }
            }
            ShapeClassLayout nested = SHAPE_LAYOUTS.get(valCls);
            if (nested.mode == ShapeClassLayout.MODE_VALUE) {
                appendLong(TAG_REF);
                appendRef(val);
                return true;
            }
            if (nested.mode == ShapeClassLayout.MODE_UNSUPPORTED) {
                return false;
            }
            appendLong(TAG_NESTED);
            appendRef(valCls);
            stack[stackDepth++] = val;
            try {
                return encodeFields(val, nested, depth + 1);
            } finally {
                stack[--stackDepth] = null;
            }
        }

        void finishHash() {
            this.hash64 = fmix64(this.hash64 ^ (long) dataLen ^ ((long) refLen << 32));
            this.hash32 = (int) (this.hash64 ^ (this.hash64 >>> 32));
        }

        VoxelShapeKey snapshot() {
            long[] copiedData = dataLen == 0 ? EMPTY_LONGS : Arrays.copyOf(data, dataLen);
            Object[] copiedRefs = refLen == 0 ? EMPTY_OBJECTS : Arrays.copyOf(refs, refLen);
            return new VoxelShapeKey(type, hash64, hash32, copiedData, copiedRefs);
        }

        void clearRefs() {
            type = null;
            if (refLen > 0) {
                Arrays.fill(refs, 0, refLen, null);
                refLen = 0;
            }
            if (stackDepth > 0) {
                Arrays.fill(stack, 0, stackDepth, null);
                stackDepth = 0;
            }
            dataLen = 0;
            if (data.length > MAX_RETAINED_CAPACITY || refs.length > MAX_RETAINED_CAPACITY) {
                long currentGen = SHAPE_BUFFER_GENERATION.get();
                if (this.generation != currentGen) {
                    this.generation = currentGen;
                    trimOversized();
                }
            }
        }

        boolean matchesKey(VoxelShapeKey key) {
            if (this.hash64 != key.hash64
                || this.type != key.type
                || this.dataLen != key.data.length
                || this.refLen != key.refs.length) {
                return false;
            }
            for (int i = 0; i < dataLen; i++) {
                if (this.data[i] != key.data[i]) {
                    return false;
                }
            }
            for (int i = 0; i < refLen; i++) {
                if (!Objects.equals(this.refs[i], key.refs[i])) {
                    return false;
                }
            }
            return true;
        }

        @Override
        public int hashCode() {
            return hash32;
        }

        @Override
        public boolean equals(Object o) {
            if (o instanceof VoxelShapeKey) {
                return matchesKey((VoxelShapeKey) o);
            }
            return this == o;
        }
    }

    private static final class VoxelShapeKey {
        final Class<?> type;
        final long hash64;
        final int hash32;
        final long[] data;
        final Object[] refs;

        VoxelShapeKey(Class<?> type, long hash64, int hash32, long[] data, Object[] refs) {
            this.type = type;
            this.hash64 = hash64;
            this.hash32 = hash32;
            this.data = data;
            this.refs = refs;
        }

        @Override
        public int hashCode() {
            return hash32;
        }

        @Override
        public boolean equals(Object o) {
            if (this == o) {
                return true;
            }
            if (o instanceof VoxelShapeKey) {
                VoxelShapeKey other = (VoxelShapeKey) o;
                return this.hash64 == other.hash64
                    && this.type == other.type
                    && Arrays.equals(this.data, other.data)
                    && Arrays.equals(this.refs, other.refs);
            }
            if (o instanceof ShapeBuffer) {
                return ((ShapeBuffer) o).matchesKey(this);
            }
            return false;
        }
    }

    /**
     * Cold, one-time class-layout discovery helper invoked strictly inside {@link ClassValue}.
     * Confines {@code java.lang.reflect} usage to a nested class so {@code VesselRuntime.class}
     * itself stays free of reflection references and all hot paths execute via pre-adapted
     * {@link MethodHandle}s.
     */
    private static final class LayoutInspector {
        private static final String[] STATE_MATRIX_FIELDS = new String[] {
            "marrow$matrix",
            "marrow$stateMatrix",
            "marrow$compactState",
            "marrow$neighbors"
        };
        private static final String[] STATE_INDEX_FIELDS = new String[] {
            "marrow$stateIdx",
            "marrow$stateIndex",
            "marrow$compactStateIdx",
            "marrow$neighbors"
        };
        private static final String RENDERER_CACHE_FIELD = "marrow$cachedRenderer";
        private static final String RENDERER_EPOCH_FIELD = "marrow$rendererEpoch";
        // Verified via javap -p -s against minecraft-1.21.1-client.jar and
        // client-1.21.1-20240808.144430-mappings.txt; used only before
        // registerRendererMemberNames supplies explicit SymbolTable overrides.
        private static final String OBF_121_ENTITY_CLASS = "bsr";
        private static final String OBF_121_ENTITY_GET_TYPE = "am";
        private static final String OBF_121_ENTITY_GET_TYPE_DESC = "()Lbsx;";
        private static final String OBF_121_BE_CLASS = "dqh";
        private static final String OBF_121_BE_GET_TYPE = "r";
        private static final String OBF_121_BE_GET_TYPE_DESC = "()Ldqj;";
        private static final String OBF_121_ENTITY_DISPATCHER_CLASS = "gkh";
        private static final String OBF_121_ENTITY_RENDERERS_FIELD = "h";
        private static final String OBF_121_BE_DISPATCHER_CLASS = "ggy";
        private static final String OBF_121_BE_RENDERERS_FIELD = "d";
        private static final String OBF_121_PLAYER_CLASS = "cmx";
        private static final MethodHandle[] EMPTY_HANDLES = new MethodHandle[0];

        private static final MethodType OBJ_TO_OBJ = MethodType.methodType(Object.class, Object.class);
        private static final MethodType OBJ_TO_INT = MethodType.methodType(int.class, Object.class);
        private static final MethodType OBJ_TO_LONG = MethodType.methodType(long.class, Object.class);
        private static final MethodType OBJ_TO_FLOAT = MethodType.methodType(float.class, Object.class);
        private static final MethodType OBJ_TO_DOUBLE = MethodType.methodType(double.class, Object.class);
        private static final MethodType OBJ_TO_BOOL = MethodType.methodType(boolean.class, Object.class);
        private static final MethodType OBJ_TO_INT_ARR = MethodType.methodType(int[].class, Object.class);
        private static final MethodType OBJ_TO_DBL_ARR = MethodType.methodType(double[].class, Object.class);
        private static final MethodType OBJ_INT_TO_DBL = MethodType.methodType(double.class, Object.class, int.class);
        private static final MethodType SET_OBJ = MethodType.methodType(void.class, Object.class, Object.class);
        private static final MethodType SET_INT = MethodType.methodType(void.class, Object.class, int.class);
        private static final MethodType SET_INT_ARR = MethodType.methodType(void.class, Object.class, int[].class);

        private LayoutInspector() {}

        static StateClassBinding inspectStateHolder(Class<?> cls) {
            if (cls == null || cls == Object.class || cls.isInterface() || cls.isArray() || cls.isPrimitive()) {
                return StateClassBinding.NONE;
            }
            java.lang.reflect.Field matrixField = findNamedField(cls, STATE_MATRIX_FIELDS, true);
            java.lang.reflect.Field indexField = findNamedField(cls, STATE_INDEX_FIELDS, false);
            if (matrixField == null) {
                return StateClassBinding.NONE;
            }
            MethodHandle matGet = unreflectGetter(matrixField, OBJ_TO_OBJ);
            MethodHandle matSet = unreflectSetter(matrixField, SET_OBJ, false);
            if (matGet == null || matSet == null) {
                return StateClassBinding.NONE;
            }
            if (indexField != null && indexField != matrixField) {
                MethodHandle idxGet = unreflectGetter(indexField, OBJ_TO_INT);
                MethodHandle idxSet = unreflectSetter(indexField, SET_INT, false);
                if (idxGet != null && idxSet != null) {
                    return new StateClassBinding(StateClassBinding.MODE_PAIR, matGet, matSet, idxGet, idxSet);
                }
            }
            if (matrixField.getType() == Object.class) {
                return new StateClassBinding(StateClassBinding.MODE_SLOT, matGet, matSet, null, null);
            }
            return StateClassBinding.NONE;
        }

        static RendererFieldBinding inspectRendererType(Class<?> cls) {
            if (cls == null || cls == Object.class || cls.isInterface() || cls.isArray() || cls.isPrimitive()) {
                return RendererFieldBinding.NONE;
            }
            java.lang.reflect.Field refField = findDeclaredInstanceField(cls, RENDERER_CACHE_FIELD);
            java.lang.reflect.Field epochField = findDeclaredInstanceField(cls, RENDERER_EPOCH_FIELD);
            if (refField == null || epochField == null
                || refField.getType() != Object.class
                || epochField.getType() != int.class
                || !java.lang.reflect.Modifier.isVolatile(refField.getModifiers())
                || !java.lang.reflect.Modifier.isVolatile(epochField.getModifiers())) {
                return RendererFieldBinding.NONE;
            }
            MethodHandle rg = unreflectGetter(refField, OBJ_TO_OBJ);
            MethodHandle rs = unreflectSetter(refField, SET_OBJ, false);
            MethodHandle eg = unreflectGetter(epochField, OBJ_TO_INT);
            MethodHandle es = unreflectSetter(epochField, SET_INT, false);
            if (rg == null || rs == null || eg == null || es == null) {
                return RendererFieldBinding.NONE;
            }
            return new RendererFieldBinding(rg, rs, eg, es);
        }

        static ObjectHandleAccessor inspectRendererTypeAccessor(
            Class<?> cls,
            boolean isEntity,
            RendererMemberConfig config
        ) {
            if (cls == null || cls == Object.class || cls.isInterface() || cls.isArray()
                || cls.isPrimitive() || isJdkInternalOrCore(cls)) {
                return ObjectHandleAccessor.NONE;
            }
            if (isEntity && isSkippedEntityClass(cls, config)) {
                return ObjectHandleAccessor.NONE;
            }
            String methodName = isEntity ? config.entityGetType : config.beGetType;
            String methodDesc = isEntity ? config.entityGetTypeDesc : config.beGetTypeDesc;
            MethodHandle getter = findZeroArgRefMethod(cls, methodName, methodDesc);
            if (getter == null && config.allowLegacy121Fallback) {
                if (isEntity && hasSuperclassNamed(cls, OBF_121_ENTITY_CLASS)) {
                    getter = findZeroArgRefMethod(cls, OBF_121_ENTITY_GET_TYPE, OBF_121_ENTITY_GET_TYPE_DESC);
                } else if (!isEntity && hasSuperclassNamed(cls, OBF_121_BE_CLASS)) {
                    getter = findZeroArgRefMethod(cls, OBF_121_BE_GET_TYPE, OBF_121_BE_GET_TYPE_DESC);
                }
            }
            return getter != null ? new ObjectHandleAccessor(getter) : ObjectHandleAccessor.NONE;
        }

        static ObjectHandleAccessor inspectDispatcherRenderers(
            Class<?> cls,
            boolean isEntity,
            RendererMemberConfig config
        ) {
            if (cls == null || cls == Object.class || cls.isInterface() || cls.isArray()
                || cls.isPrimitive() || isJdkInternalOrCore(cls)) {
                return ObjectHandleAccessor.NONE;
            }
            String fieldName = isEntity ? config.entityRenderersField : config.beRenderersField;
            java.lang.reflect.Field field = findMapInstanceField(cls, fieldName);
            if (field == null && config.allowLegacy121Fallback) {
                if (isEntity && hasSuperclassNamed(cls, OBF_121_ENTITY_DISPATCHER_CLASS)) {
                    field = findMapInstanceField(cls, OBF_121_ENTITY_RENDERERS_FIELD);
                } else if (!isEntity && hasSuperclassNamed(cls, OBF_121_BE_DISPATCHER_CLASS)) {
                    field = findMapInstanceField(cls, OBF_121_BE_RENDERERS_FIELD);
                }
            }
            if (field == null) {
                return ObjectHandleAccessor.NONE;
            }
            MethodHandle getter = unreflectGetter(field, OBJ_TO_OBJ);
            return getter != null ? new ObjectHandleAccessor(getter) : ObjectHandleAccessor.NONE;
        }

        private static java.lang.reflect.Field findMapInstanceField(Class<?> cls, String name) {
            java.lang.reflect.Field f = findDeclaredInstanceField(cls, name);
            if (f != null && Map.class.isAssignableFrom(f.getType())) {
                return f;
            }
            return null;
        }

        private static MethodHandle findZeroArgRefMethod(
            Class<?> cls,
            String name,
            String requiredDesc
        ) {
            try {
                java.lang.reflect.Method m = cls.getMethod(name);
                if (isMatchingRefMethod(m, requiredDesc)) {
                    MethodHandle h = unreflectMethod(m, OBJ_TO_OBJ);
                    if (h != null) {
                        return h;
                    }
                }
            } catch (NoSuchMethodException ignored) {
                // Check declared hierarchy below.
            }
            for (Class<?> c = cls; c != null && c != Object.class; c = c.getSuperclass()) {
                try {
                    java.lang.reflect.Method m = c.getDeclaredMethod(name);
                    if (isMatchingRefMethod(m, requiredDesc)) {
                        return unreflectMethod(m, OBJ_TO_OBJ);
                    }
                } catch (NoSuchMethodException ignored) {
                    // Continue searching superclass hierarchy.
                }
            }
            return null;
        }

        private static boolean isMatchingRefMethod(java.lang.reflect.Method m, String requiredDesc) {
            if (java.lang.reflect.Modifier.isStatic(m.getModifiers())) {
                return false;
            }
            Class<?> ret = m.getReturnType();
            if (ret.isPrimitive() || ret == void.class) {
                return false;
            }
            if (requiredDesc == null) {
                return true;
            }
            return requiredDesc.equals("()" + toFieldDescriptor(ret));
        }

        private static String toFieldDescriptor(Class<?> type) {
            if (type.isArray()) {
                return type.getName().replace('.', '/');
            }
            return "L" + type.getName().replace('.', '/') + ";";
        }

        private static boolean hasSuperclassNamed(Class<?> cls, String binaryName) {
            for (Class<?> c = cls; c != null && c != Object.class; c = c.getSuperclass()) {
                if (binaryName.equals(c.getName())) {
                    return true;
                }
            }
            return false;
        }

        private static boolean isSkippedEntityClass(Class<?> cls, RendererMemberConfig config) {
            boolean obfEntity = config.allowLegacy121Fallback
                && hasSuperclassNamed(cls, OBF_121_ENTITY_CLASS);
            for (Class<?> c = cls; c != null && c != Object.class; c = c.getSuperclass()) {
                String name = c.getName();
                if (obfEntity && OBF_121_PLAYER_CLASS.equals(name)) {
                    return true;
                }
                if (config.playerClass != null && config.playerClass.equals(name)) {
                    return true;
                }
                if (config.mannequinClass != null && config.mannequinClass.equals(name)) {
                    return true;
                }
                if (config.playerClass == null || config.mannequinClass == null) {
                    int sep = Math.max(name.lastIndexOf('.'), name.lastIndexOf('$'));
                    String simple = sep >= 0 ? name.substring(sep + 1) : name;
                    if (config.playerClass == null && simple.endsWith("Player")) {
                        return true;
                    }
                    if (config.mannequinClass == null && simple.endsWith("Mannequin")) {
                        return true;
                    }
                }
            }
            return false;
        }

        static QuadClassLayout inspectBakedQuad(Class<?> cls) {
            if (cls == null || cls == Object.class || cls.isInterface() || cls.isArray() || cls.isPrimitive()) {
                return QuadClassLayout.UNSUPPORTED;
            }
            if (isJdkInternalOrCore(cls)) {
                return overridesEqualsAndHashCode(cls) ? QuadClassLayout.VALUE : QuadClassLayout.UNSUPPORTED;
            }
            List<java.lang.reflect.Field> fields = collectInstanceFields(cls, false);
            List<java.lang.reflect.Field> intArrayFields = new ArrayList<java.lang.reflect.Field>();
            List<MethodHandle> intGetters = new ArrayList<MethodHandle>();
            List<MethodHandle> longGetters = new ArrayList<MethodHandle>();
            List<MethodHandle> floatGetters = new ArrayList<MethodHandle>();
            List<MethodHandle> doubleGetters = new ArrayList<MethodHandle>();
            List<MethodHandle> boolGetters = new ArrayList<MethodHandle>();
            List<MethodHandle> refGetters = new ArrayList<MethodHandle>();
            List<Class<?>> refTypes = new ArrayList<Class<?>>();
            boolean sawInaccessibleNonArray = false;

            for (int i = 0; i < fields.size(); i++) {
                java.lang.reflect.Field f = fields.get(i);
                Class<?> ft = f.getType();
                if (ft == int[].class) {
                    intArrayFields.add(f);
                } else if (ft == int.class || ft == short.class || ft == byte.class || ft == char.class) {
                    MethodHandle g = unreflectGetter(f, OBJ_TO_INT);
                    if (g == null) {
                        sawInaccessibleNonArray = true;
                        break;
                    }
                    intGetters.add(g);
                } else if (ft == long.class) {
                    MethodHandle g = unreflectGetter(f, OBJ_TO_LONG);
                    if (g == null) {
                        sawInaccessibleNonArray = true;
                        break;
                    }
                    longGetters.add(g);
                } else if (ft == float.class) {
                    MethodHandle g = unreflectGetter(f, OBJ_TO_FLOAT);
                    if (g == null) {
                        sawInaccessibleNonArray = true;
                        break;
                    }
                    floatGetters.add(g);
                } else if (ft == double.class) {
                    MethodHandle g = unreflectGetter(f, OBJ_TO_DOUBLE);
                    if (g == null) {
                        sawInaccessibleNonArray = true;
                        break;
                    }
                    doubleGetters.add(g);
                } else if (ft == boolean.class) {
                    MethodHandle g = unreflectGetter(f, OBJ_TO_BOOL);
                    if (g == null) {
                        sawInaccessibleNonArray = true;
                        break;
                    }
                    boolGetters.add(g);
                } else {
                    MethodHandle g = unreflectGetter(f, OBJ_TO_OBJ);
                    if (g == null) {
                        sawInaccessibleNonArray = true;
                        break;
                    }
                    refGetters.add(g);
                    refTypes.add(ft);
                }
            }

            if (sawInaccessibleNonArray) {
                return overridesEqualsAndHashCode(cls) ? QuadClassLayout.VALUE : QuadClassLayout.UNSUPPORTED;
            }

            // Prefer field explicitly named "vertices" when un-obfuscated; otherwise declaration order.
            List<MethodHandle> iaGetters = new ArrayList<MethodHandle>(intArrayFields.size());
            List<MethodHandle> iaSetters = new ArrayList<MethodHandle>(intArrayFields.size());
            int namedIdx = -1;
            for (int i = 0; i < intArrayFields.size(); i++) {
                if ("vertices".equals(intArrayFields.get(i).getName())) {
                    namedIdx = i;
                    break;
                }
            }
            if (namedIdx >= 0) {
                java.lang.reflect.Field vf = intArrayFields.get(namedIdx);
                MethodHandle vg = unreflectGetter(vf, OBJ_TO_INT_ARR);
                if (vg != null) {
                    iaGetters.add(vg);
                    iaSetters.add(unreflectSetter(vf, SET_INT_ARR, true));
                }
            }
            for (int i = 0; i < intArrayFields.size(); i++) {
                if (i == namedIdx) {
                    continue;
                }
                java.lang.reflect.Field vf = intArrayFields.get(i);
                MethodHandle vg = unreflectGetter(vf, OBJ_TO_INT_ARR);
                if (vg != null) {
                    iaGetters.add(vg);
                    iaSetters.add(unreflectSetter(vf, SET_INT_ARR, true));
                }
            }

            MethodHandle getVerticesMethod = findZeroArgMethod(cls, "getVertices", int[].class, OBJ_TO_INT_ARR);
            if (iaGetters.isEmpty() && getVerticesMethod == null) {
                return overridesEqualsAndHashCode(cls) ? QuadClassLayout.VALUE : QuadClassLayout.UNSUPPORTED;
            }
            if (iaGetters.size() != intArrayFields.size() && getVerticesMethod == null) {
                return QuadClassLayout.UNSUPPORTED;
            }

            // Fast path for standard 5-field BakedQuad: (int[], int, Enum, Object, boolean).
            if (iaGetters.size() == 1
                && intArrayFields.size() == 1
                && intGetters.size() == 1
                && longGetters.isEmpty()
                && floatGetters.isEmpty()
                && doubleGetters.isEmpty()
                && boolGetters.size() == 1
                && refGetters.size() == 2) {
                int enumIdx = -1;
                if (Enum.class.isAssignableFrom(refTypes.get(0)) && !Enum.class.isAssignableFrom(refTypes.get(1))) {
                    enumIdx = 0;
                } else if (Enum.class.isAssignableFrom(refTypes.get(1)) && !Enum.class.isAssignableFrom(refTypes.get(0))) {
                    enumIdx = 1;
                }
                if (enumIdx >= 0) {
                    int spriteIdx = 1 - enumIdx;
                    if (!refTypes.get(spriteIdx).isArray()) {
                        return new QuadClassLayout(
                            iaGetters.get(0),
                            iaSetters.get(0),
                            intGetters.get(0),
                            refGetters.get(enumIdx),
                            refGetters.get(spriteIdx),
                            boolGetters.get(0)
                        );
                    }
                }
            }

            return new QuadClassLayout(
                toArray(iaGetters),
                toArray(iaSetters),
                getVerticesMethod,
                toArray(intGetters),
                toArray(longGetters),
                toArray(floatGetters),
                toArray(doubleGetters),
                toArray(boolGetters),
                toArray(refGetters)
            );
        }

        static ShapeClassLayout inspectShape(Class<?> cls) {
            if (cls == null || cls == Object.class || cls.isInterface() || cls.isArray() || cls.isPrimitive()) {
                return ShapeClassLayout.UNSUPPORTED;
            }
            if (overridesEqualsAndHashCode(cls)) {
                return ShapeClassLayout.VALUE;
            }
            if (isJdkInternalOrCore(cls)) {
                return ShapeClassLayout.UNSUPPORTED;
            }
            List<java.lang.reflect.Field> fields = collectInstanceFields(cls, true);
            if (fields.isEmpty()) {
                return ShapeClassLayout.UNSUPPORTED;
            }
            byte[] kinds = new byte[fields.size()];
            MethodHandle[] getters = new MethodHandle[fields.size()];
            boolean hasShapeTypedField = false;
            for (int i = 0; i < fields.size(); i++) {
                java.lang.reflect.Field f = fields.get(i);
                Class<?> ft = f.getType();
                MethodHandle g;
                byte kind;
                if (ft == int.class || ft == short.class || ft == byte.class || ft == char.class) {
                    kind = ShapeClassLayout.KIND_INT;
                    g = unreflectGetter(f, OBJ_TO_INT);
                } else if (ft == long.class) {
                    kind = ShapeClassLayout.KIND_LONG;
                    g = unreflectGetter(f, OBJ_TO_LONG);
                } else if (ft == float.class) {
                    kind = ShapeClassLayout.KIND_FLOAT;
                    g = unreflectGetter(f, OBJ_TO_FLOAT);
                    hasShapeTypedField = true;
                } else if (ft == double.class) {
                    kind = ShapeClassLayout.KIND_DOUBLE;
                    g = unreflectGetter(f, OBJ_TO_DOUBLE);
                    hasShapeTypedField = true;
                } else if (ft == boolean.class) {
                    kind = ShapeClassLayout.KIND_BOOL;
                    g = unreflectGetter(f, OBJ_TO_BOOL);
                } else {
                    kind = ShapeClassLayout.KIND_REF;
                    g = unreflectGetter(f, OBJ_TO_OBJ);
                    if (ft == BitSet.class
                        || ft == double[].class
                        || ft == float[].class
                        || ft == int[].class
                        || ft == long[].class
                        || List.class.isAssignableFrom(ft)) {
                        hasShapeTypedField = true;
                    }
                }
                if (g == null) {
                    return ShapeClassLayout.UNSUPPORTED;
                }
                kinds[i] = kind;
                getters[i] = g;
            }
            return new ShapeClassLayout(ShapeClassLayout.MODE_STRUCTURAL, hasShapeTypedField, kinds, getters);
        }

        static DoubleListAccessor inspectDoubleList(Class<?> cls) {
            if (cls == null || cls.isArray() || cls.isPrimitive()) {
                return DoubleListAccessor.NONE;
            }
            MethodHandle toArr = findZeroArgMethod(cls, "toDoubleArray", double[].class, OBJ_TO_DBL_ARR);
            if (toArr != null) {
                return new DoubleListAccessor(DoubleListAccessor.MODE_TO_ARRAY, toArr, null);
            }
            MethodHandle size = findZeroArgMethod(cls, "size", int.class, OBJ_TO_INT);
            MethodHandle getDouble = findOneIntArgMethod(cls, "getDouble", double.class, OBJ_INT_TO_DBL);
            if (size != null && getDouble != null) {
                return new DoubleListAccessor(DoubleListAccessor.MODE_INDEXED, size, getDouble);
            }
            if (List.class.isAssignableFrom(cls)) {
                return DoubleListAccessor.LIST;
            }
            return DoubleListAccessor.NONE;
        }

        private static java.lang.reflect.Field findNamedField(Class<?> cls, String[] names, boolean wantMatrix) {
            for (int n = 0; n < names.length; n++) {
                java.lang.reflect.Field f = findDeclaredInstanceField(cls, names[n]);
                if (f == null) {
                    continue;
                }
                Class<?> ft = f.getType();
                if (wantMatrix) {
                    if (ft == SharedStateMatrix.class || ft == Object.class) {
                        return f;
                    }
                } else {
                    if (ft == int.class) {
                        return f;
                    }
                }
            }
            return null;
        }

        private static java.lang.reflect.Field findDeclaredInstanceField(Class<?> cls, String name) {
            for (Class<?> c = cls; c != null && c != Object.class; c = c.getSuperclass()) {
                try {
                    java.lang.reflect.Field f = c.getDeclaredField(name);
                    if (!java.lang.reflect.Modifier.isStatic(f.getModifiers())) {
                        return f;
                    }
                } catch (NoSuchFieldException ignored) {
                    // Continue searching superclass hierarchy.
                }
            }
            return null;
        }

        private static List<java.lang.reflect.Field> collectInstanceFields(Class<?> cls, boolean skipSelfArrays) {
            List<Class<?>> chain = new ArrayList<Class<?>>(4);
            for (Class<?> c = cls; c != null && c != Object.class; c = c.getSuperclass()) {
                chain.add(c);
            }
            List<java.lang.reflect.Field> out = new ArrayList<java.lang.reflect.Field>(8);
            for (int ci = chain.size() - 1; ci >= 0; ci--) {
                Class<?> c = chain.get(ci);
                java.lang.reflect.Field[] declared = c.getDeclaredFields();
                for (int i = 0; i < declared.length; i++) {
                    java.lang.reflect.Field f = declared[i];
                    int mods = f.getModifiers();
                    if (java.lang.reflect.Modifier.isStatic(mods)
                        || java.lang.reflect.Modifier.isTransient(mods)
                        || f.isSynthetic()
                        || f.getName().startsWith("marrow$")) {
                        continue;
                    }
                    if (skipSelfArrays && f.getType().isArray()) {
                        Class<?> comp = f.getType().getComponentType();
                        if (comp != Object.class && comp.isAssignableFrom(cls)) {
                            continue;
                        }
                    }
                    out.add(f);
                }
            }
            return out;
        }

        private static boolean overridesEqualsAndHashCode(Class<?> cls) {
            try {
                java.lang.reflect.Method eq = cls.getMethod("equals", Object.class);
                java.lang.reflect.Method hc = cls.getMethod("hashCode");
                return eq.getDeclaringClass() != Object.class && hc.getDeclaringClass() != Object.class;
            } catch (NoSuchMethodException e) {
                return false;
            }
        }

        private static boolean isJdkInternalOrCore(Class<?> cls) {
            String name = cls.getName();
            return name.startsWith("java.")
                || name.startsWith("javax.")
                || name.startsWith("jdk.")
                || name.startsWith("sun.");
        }

        private static MethodHandle unreflectGetter(java.lang.reflect.Field f, MethodType adapted) {
            try {
                return MethodHandles.publicLookup().unreflectGetter(f).asType(adapted);
            } catch (IllegalAccessException | RuntimeException ignored) {
                // Fall back to private lookup after setAccessible.
            }
            try {
                f.setAccessible(true);
                return MethodHandles.lookup().unreflectGetter(f).asType(adapted);
            } catch (IllegalAccessException | RuntimeException ignored) {
                return null;
            }
        }

        private static MethodHandle unreflectSetter(
            java.lang.reflect.Field f,
            MethodType adapted,
            boolean allowFinal
        ) {
            boolean isFinal = java.lang.reflect.Modifier.isFinal(f.getModifiers());
            if (isFinal && !allowFinal) {
                return null;
            }
            if (!isFinal) {
                try {
                    return MethodHandles.publicLookup().unreflectSetter(f).asType(adapted);
                } catch (IllegalAccessException | RuntimeException ignored) {
                    // Fall back to private lookup after setAccessible.
                }
            }
            try {
                f.setAccessible(true);
                return MethodHandles.lookup().unreflectSetter(f).asType(adapted);
            } catch (IllegalAccessException | RuntimeException ignored) {
                return null;
            }
        }

        private static MethodHandle findZeroArgMethod(
            Class<?> cls,
            String name,
            Class<?> returnType,
            MethodType adapted
        ) {
            try {
                java.lang.reflect.Method m = cls.getMethod(name);
                if (!java.lang.reflect.Modifier.isStatic(m.getModifiers()) && m.getReturnType() == returnType) {
                    MethodHandle h = unreflectMethod(m, adapted);
                    if (h != null) {
                        return h;
                    }
                }
            } catch (NoSuchMethodException ignored) {
                // Check declared hierarchy below.
            }
            for (Class<?> c = cls; c != null && c != Object.class; c = c.getSuperclass()) {
                try {
                    java.lang.reflect.Method m = c.getDeclaredMethod(name);
                    if (!java.lang.reflect.Modifier.isStatic(m.getModifiers()) && m.getReturnType() == returnType) {
                        return unreflectMethod(m, adapted);
                    }
                } catch (NoSuchMethodException ignored) {
                    // Continue searching superclass hierarchy.
                }
            }
            return null;
        }

        private static MethodHandle findOneIntArgMethod(
            Class<?> cls,
            String name,
            Class<?> returnType,
            MethodType adapted
        ) {
            try {
                java.lang.reflect.Method m = cls.getMethod(name, int.class);
                if (!java.lang.reflect.Modifier.isStatic(m.getModifiers()) && m.getReturnType() == returnType) {
                    MethodHandle h = unreflectMethod(m, adapted);
                    if (h != null) {
                        return h;
                    }
                }
            } catch (NoSuchMethodException ignored) {
                // Check declared hierarchy below.
            }
            for (Class<?> c = cls; c != null && c != Object.class; c = c.getSuperclass()) {
                try {
                    java.lang.reflect.Method m = c.getDeclaredMethod(name, int.class);
                    if (!java.lang.reflect.Modifier.isStatic(m.getModifiers()) && m.getReturnType() == returnType) {
                        return unreflectMethod(m, adapted);
                    }
                } catch (NoSuchMethodException ignored) {
                    // Continue searching superclass hierarchy.
                }
            }
            return null;
        }

        private static MethodHandle unreflectMethod(java.lang.reflect.Method m, MethodType adapted) {
            try {
                return MethodHandles.publicLookup().unreflect(m).asType(adapted);
            } catch (IllegalAccessException | RuntimeException ignored) {
                // Fall back to private lookup after setAccessible.
            }
            try {
                m.setAccessible(true);
                return MethodHandles.lookup().unreflect(m).asType(adapted);
            } catch (IllegalAccessException | RuntimeException ignored) {
                return null;
            }
        }

        private static MethodHandle[] toArray(List<MethodHandle> list) {
            return list.isEmpty() ? EMPTY_HANDLES : list.toArray(new MethodHandle[list.size()]);
        }
    }
}
