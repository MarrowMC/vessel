package com.marrow.bridge;

import java.lang.ref.Reference;
import java.lang.ref.ReferenceQueue;
import java.lang.ref.WeakReference;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashMap;
import java.util.IdentityHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Supplier;

/**
 * Pure Java 8, zero-FFM, zero-reflection bootstrap-classloader runtime helpers invoked directly
 * via {@code INVOKESTATIC} by {@code MCPT1} AOT-patched Minecraft classes.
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
    private static final Object NULL_RENDERER = new Object();
    private static final CompletableFuture<Void> COMPLETED_VOID = CompletableFuture.completedFuture(null);

    /**
     * Global renderer cache invalidation epoch. Starts at {@code 1} so freshly constructed
     * {@code EntityType} and {@code BlockEntityType} instances whose injected
     * {@code marrow$rendererEpoch} field defaults to {@code 0} always populate on first lookup.
     */
    public static volatile int rendererEpoch = 1;

    /**
     * Optional bootstrap-registered writer for injected {@code StateHolder.marrow$matrix} and
     * {@code StateHolder.marrow$stateIdx} fields.
     */
    public static volatile StateFieldBinder stateFieldBinder;

    /**
     * Optional bootstrap-registered structural key extractor for non-record {@code BakedQuad}
     * objects (such as Minecraft 1.21.1 {@code BakedQuad}).
     */
    public static volatile StructuralKeyExtractor quadKeyExtractor;

    /**
     * Optional bootstrap-registered structural key extractor for {@code VoxelShape} instances.
     */
    public static volatile StructuralKeyExtractor shapeKeyExtractor;

    /**
     * Optional bootstrap-registered accessor for injected {@code EntityType}
     * {@code (marrow$cachedRenderer, marrow$rendererEpoch)} fields.
     */
    public static volatile RendererCacheAdapter entityRendererCache;

    /**
     * Optional bootstrap-registered accessor for injected {@code BlockEntityType}
     * {@code (marrow$cachedRenderer, marrow$rendererEpoch)} fields.
     */
    public static volatile RendererCacheAdapter blockEntityRendererCache;

    /** Optional terrain-draw head-veto delegate invoked when {@link #HOOK_TERRAIN_DRAW} is active. */
    public static volatile TerrainDrawHandler terrainDrawHandler;

    // Reload-scoped deduplication pools. All three are strictly null outside beginReload..endReload.
    private static final Object RELOAD_LOCK = new Object();
    private static volatile ConcurrentHashMap<IntArrayKey, int[]> QUAD_POOL;
    private static volatile ConcurrentHashMap<Object, Object> BAKED_QUAD_POOL;
    private static volatile ConcurrentHashMap<Object, Object> SHAPE_POOL;
    private static final AtomicLong INTERNED_COUNT = new AtomicLong();
    private static final AtomicLong DEDUP_HITS = new AtomicLong();
    private static final AtomicLong BYTES_SAVED = new AtomicLong();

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
         * Stores {@code renderer} (may be {@code null}) and {@code epoch} on {@code type}.
         * Implementations should write the renderer reference before updating the epoch field.
         */
        void set(Object type, Object renderer, int epoch);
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

        final Object[] states;
        final Object[] props;
        final Object[][] propValues;
        final int[] radices;
        final int[] strides;
        final int[] fallbackOffsets;
        final int fallbackRowStride;
        volatile Object[] fallbackFlat;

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
            return states.length;
        }

        /** Returns {@code true} when lookups use pure mixed-radix arithmetic with no fallback table. */
        public boolean isCartesian() {
            return fallbackFlat == null;
        }

        /** Returns the number of values for property {@code propIdx}. */
        public int radix(int propIdx) {
            checkPropIndex(propIdx);
            return radices[propIdx];
        }

        /** Returns the mixed-radix stride for property {@code propIdx}. */
        public int stride(int propIdx) {
            checkPropIndex(propIdx);
            if (fallbackFlat != null || strides.length == 0) {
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
            return states[stateIdx];
        }

        /** Returns the value index of property {@code propIdx} encoded inside {@code stateIdx}. */
        public int valueIndex(int stateIdx, int propIdx) {
            checkStateIndex(stateIdx);
            checkPropIndex(propIdx);
            if (fallbackFlat != null) {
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
            if (fallbackFlat != null) {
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
            if (fallbackFlat != null) {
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
            if (fallbackFlat != null) {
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
            if (stateIdx < 0 || stateIdx >= states.length) {
                throw new IndexOutOfBoundsException(
                    "stateIdx=" + stateIdx + " out of bounds for stateCount " + states.length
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
            int stride = strides[propIdx];
            int curV = (stateIdx / stride) % card;
            return states[stateIdx + (newValIdx - curV) * stride];
        }

        /**
         * Returns the neighbor state for {@code (stateIdx, prop, val)} matching vanilla
         * {@code Table.get(prop, val)} semantics (returns {@code null} if {@code prop} or
         * {@code val} is absent or {@code null}).
         */
        public Object getNeighborByProperty(int stateIdx, Object prop, Object val) {
            if (prop == null || val == null || stateIdx < 0 || stateIdx >= states.length) {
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
            int stride = strides[propIdx];
            int curV = (stateIdx / stride) % radices[propIdx];
            return states[stateIdx + (valIdx - curV) * stride];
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
            for (int i = 0; i < states.length; i++) {
                if (states[i] == state) {
                    return i;
                }
            }
            return -1;
        }

        private void checkStateIndex(int stateIdx) {
            if (stateIdx < 0 || stateIdx >= states.length) {
                throw new IndexOutOfBoundsException(
                    "stateIdx=" + stateIdx + " out of bounds for stateCount " + states.length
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
        StateSlot slot = getFallbackStateSlot(self);
        if (slot == null) {
            return null;
        }
        SharedStateMatrix matrix = slot.matrix;
        Object neighbor = matrix.getNeighborByProperty(slot.stateIndex, prop, val);
        if (neighbor != null) {
            return neighbor;
        }
        if (matrix.propertyIndex(prop) >= 0) {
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
     * Returns the {@link SharedStateMatrix} stored in the fallback weak-identity cache for
     * {@code stateHolder} when {@link #stateFieldBinder} is {@code null}, or {@code null}.
     */
    public static SharedStateMatrix installedMatrixOf(Object stateHolder) {
        StateSlot slot = getFallbackStateSlot(stateHolder);
        return slot == null ? null : slot.matrix;
    }

    /**
     * Returns the flat state index stored in the fallback weak-identity cache for
     * {@code stateHolder} when {@link #stateFieldBinder} is {@code null}, or {@code -1}.
     */
    public static int installedStateIndexOf(Object stateHolder) {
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

    private static StateSlot getFallbackStateSlot(Object stateHolder) {
        if (stateHolder == null) {
            return null;
        }
        WeakIdentityCache<StateSlot> cache = stateFallbackCache;
        return cache == null ? null : cache.get(stateHolder);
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
            QUAD_POOL = new ConcurrentHashMap<IntArrayKey, int[]>();
            BAKED_QUAD_POOL = new ConcurrentHashMap<Object, Object>();
            SHAPE_POOL = new ConcurrentHashMap<Object, Object>();
        }
    }

    /**
     * Closes the active reload-scoped deduplication window by setting {@code QUAD_POOL},
     * {@code BAKED_QUAD_POOL}, and {@code SHAPE_POOL} to {@code null} so zero bytes are retained
     * during gameplay. Atomic counters remain readable. Safe to call repeatedly.
     *
     * <p>Exact {@code spec.blood} descriptor: {@code ()V}.
     */
    public static void endReload() {
        synchronized (RELOAD_LOCK) {
            QUAD_POOL = null;
            BAKED_QUAD_POOL = null;
            SHAPE_POOL = null;
        }
        STATE_BUILDER_121.remove();
        STATE_BUILDER_26.remove();
    }

    /** Returns {@code true} when a reload deduplication window is currently active. */
    public static boolean isReloadActive() {
        return QUAD_POOL != null;
    }

    /** Returns {@code true} if any reload-scoped deduplication pool reference is non-null. */
    public static boolean hasRetainedPools() {
        return QUAD_POOL != null || BAKED_QUAD_POOL != null || SHAPE_POOL != null;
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
                return vertices;
            }
        }
        DEDUP_HITS.incrementAndGet();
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
        if (shape == null) {
            return null;
        }
        ConcurrentHashMap<Object, Object> pool = SHAPE_POOL;
        if (pool == null) {
            return shape;
        }
        Object key = extractStructuralKey(shapeKeyExtractor, shape, "dedupShape");
        if (key == null) {
            return shape;
        }
        return internInPool(pool, key, shape);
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
            return quad;
        }
        return internInPool(pool, key, quad);
    }

    /**
     * Canonicalizes a {@code VoxelShape} returned by {@code Shapes.create} or
     * {@code VoxelShape.optimize} during reload. Exact {@code spec.blood} descriptor:
     * {@code (Ljava/lang/Object;)Ljava/lang/Object;}.
     */
    public static Object internVoxelShape(Object shape) {
        return dedupShape(shape);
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

    /** Returns the total number of entries currently retained across all reload-scoped pools. */
    public static long retainedEntryCount() {
        return retainedQuadCount() + retainedBakedQuadCount() + retainedShapeCount();
    }

    /** Resets {@code internedCount}, {@code dedupHits}, and {@code bytesSaved} to {@code 0}. */
    public static void resetDedupCounters() {
        INTERNED_COUNT.set(0L);
        DEDUP_HITS.set(0L);
        BYTES_SAVED.set(0L);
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

    private static Object internInPool(ConcurrentHashMap<Object, Object> pool, Object key, Object value) {
        Object existing = pool.get(key);
        if (existing == null) {
            existing = pool.putIfAbsent(key, value);
            if (existing == null) {
                INTERNED_COUNT.incrementAndGet();
                return value;
            }
        }
        if (!value.getClass().isInstance(existing)) {
            return value;
        }
        DEDUP_HITS.incrementAndGet();
        if (existing != value) {
            BYTES_SAVED.addAndGet(estimatedObjectBytes(value));
        }
        return existing;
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
        Supplier<Object> supplier = lazyDfuSupplier;
        if (supplier == null) {
            synchronized (DFU_LOCK) {
                result = lazyDfuValue;
                if (result != null) {
                    return result;
                }
                supplier = lazyDfuSupplier;
                if (supplier == null) {
                    return null;
                }
            }
        }
        return getOrCreateLazy(supplier);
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
     * Slow-path cache fill invoked after an inline {@code type.marrow$rendererEpoch != epoch}
     * check misses on an {@code EntityType}. Descriptor:
     * {@code (Ljava/lang/Object;Ljava/lang/Object;I)Ljava/lang/Object;}.
     */
    public static Object cacheEntityRenderer(Object type, Object rendererMap, int epoch) {
        return cacheRenderer(type, rendererMap, epoch, true);
    }

    /**
     * Slow-path cache fill invoked after an inline {@code type.marrow$rendererEpoch != epoch}
     * check misses on a {@code BlockEntityType}. Descriptor:
     * {@code (Ljava/lang/Object;Ljava/lang/Object;I)Ljava/lang/Object;}.
     */
    public static Object cacheBlockEntityRenderer(Object type, Object rendererMap, int epoch) {
        return cacheRenderer(type, rendererMap, epoch, false);
    }

    private static Object resolveRenderer(Object type, Object rendererMap, boolean isEntity) {
        if (type == null) {
            return null;
        }
        int ep = rendererEpoch;
        RendererCacheAdapter adapter = isEntity ? entityRendererCache : blockEntityRendererCache;
        if (adapter != null) {
            if (adapter.getEpoch(type) == ep) {
                return adapter.getRenderer(type);
            }
            Object resolved = lookupRendererMap(rendererMap, type);
            if (rendererEpoch == ep) {
                adapter.set(type, resolved, ep);
            }
            return resolved;
        }
        EpochFallbackCache cache = isEntity ? entityFallbackCache : blockEntityFallbackCache;
        if (cache != null && cache.epoch == ep) {
            Object cached = cache.entries.get(type);
            if (cached != null) {
                return cached == NULL_RENDERER ? null : cached;
            }
        }
        Object resolved = lookupRendererMap(rendererMap, type);
        storeFallbackRenderer(type, resolved, ep, isEntity);
        return resolved;
    }

    private static Object cacheRenderer(Object type, Object rendererMap, int epoch, boolean isEntity) {
        if (type == null) {
            return null;
        }
        Object resolved = lookupRendererMap(rendererMap, type);
        if (epoch != rendererEpoch) {
            return resolved;
        }
        RendererCacheAdapter adapter = isEntity ? entityRendererCache : blockEntityRendererCache;
        if (adapter != null) {
            adapter.set(type, resolved, epoch);
        } else {
            storeFallbackRenderer(type, resolved, epoch, isEntity);
        }
        return resolved;
    }

    private static Object lookupRendererMap(Object rendererMap, Object type) {
        if (rendererMap instanceof Map<?, ?>) {
            return ((Map<?, ?>) rendererMap).get(type);
        }
        return null;
    }

    private static void storeFallbackRenderer(Object type, Object resolved, int epoch, boolean isEntity) {
        if (rendererEpoch != epoch) {
            return;
        }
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
        cache.entries.put(type, resolved == null ? NULL_RENDERER : resolved);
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
            int n = matrix.states.length;
            this.indexByState = new IdentityHashMap<Object, Integer>(n * 2);
            for (int i = 0; i < n; i++) {
                this.indexByState.put(matrix.states[i], Integer.valueOf(i));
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
            Object existingSelf = matrix.states[stateIdx];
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
                    Object existingNbr = matrix.states[nbrIdx];
                    if (existingNbr != null && existingNbr != nbr) {
                        return -1;
                    }
                    Integer prevNbr = seenStates.get(nbr);
                    if (prevNbr != null && prevNbr.intValue() != nbrIdx) {
                        return -1;
                    }
                }
            }
            matrix.states[stateIdx] = self;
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
                    matrix.states[nbrIdx] = nbr;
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
                        fb[off + v] = matrix.states[s + (v - curV) * stride];
                    }
                }
            }
            cartesian = false;
            matrix.fallbackFlat = fb;
        }

        private int acceptFallback(Object self, Object[][] neighbors) {
            Integer existing = seenStates.get(self);
            int idx;
            if (existing != null) {
                idx = existing.intValue();
            } else {
                idx = -1;
                for (int s = 0; s < totalStates; s++) {
                    if (matrix.states[s] == null) {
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
            matrix.states[idx] = self;
            seenStates.put(self, Integer.valueOf(idx));
            Object[] fb = matrix.fallbackFlat;
            int base = idx * rowStride;
            reachableStates.put(self, Boolean.TRUE);
            for (int p = 0; p < radices.length; p++) {
                Object[] row = neighbors[p];
                int off = base + propOffsets[p];
                for (int v = 0; v < row.length; v++) {
                    Object nbr = row[v];
                    fb[off + v] = nbr;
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
            return map.get(new WeakIdentityKey(key, null));
        }

        void put(Object key, V value) {
            expunge();
            map.put(new WeakIdentityKey(key, queue), value);
        }

        private void expunge() {
            Reference<?> ref;
            while ((ref = queue.poll()) != null) {
                map.remove(ref);
            }
        }
    }

    private static final class WeakIdentityKey extends WeakReference<Object> {
        private final int hash;

        WeakIdentityKey(Object referent, ReferenceQueue<Object> queue) {
            super(referent, queue);
            this.hash = System.identityHashCode(referent);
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
            if (!(o instanceof WeakIdentityKey)) {
                return false;
            }
            WeakIdentityKey other = (WeakIdentityKey) o;
            if (this.hash != other.hash) {
                return false;
            }
            Object a = this.get();
            Object b = other.get();
            return a != null && a == b;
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
}
