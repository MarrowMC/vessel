package com.marrow.hostcore;

import com.marrow.bridge.MarrowBridge;
import com.marrow.hostcore.VesselChunkIoPool.Compression;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.lang.invoke.MethodHandle;
import java.lang.invoke.MethodHandles;
import java.lang.invoke.MethodType;
import java.lang.reflect.Constructor;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.util.Arrays;
import java.util.Locale;
import java.util.Objects;
import java.util.Optional;
import java.util.concurrent.Callable;
import java.util.concurrent.CancellationException;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.locks.ReentrantReadWriteLock;
import java.util.function.BiConsumer;
import java.util.function.Predicate;
import java.util.zip.DataFormatException;
import java.util.zip.Deflater;
import java.util.zip.GZIPOutputStream;

/**
 * Reflective, {@link SymbolTable}-driven adapter bridging vanilla Minecraft 1.7.10, 1.21.1, and
 * 26.1.2 simulation and chunk I/O paths onto {@link VesselChunkIoPool}, {@link VesselPatchHooks},
 * and zero-allocation primitive fast paths.
 *
 * <p>All classes, fields, and methods are resolved strictly through {@link SymbolTable} using
 * canonical Mojang/MCP internal names with zero hardcoded obfuscated literals and zero external
 * compile dependencies.
 *
 * <p>Provides four cohesive subsystems:
 * <ul>
 *   <li>Single-box {@code Shapes.collide} fast paths ({@link #collideCubeAxis} and
 *       {@link #collideUnitCube}) matching vanilla IEEE-754 {@code 1.0E-7} tie-breaking with zero
 *       heap allocations, plus an optional {@link SymbolTable}-bound {@code AABB}/{@code
 *       AxisAlignedBB} adapter.</li>
 *   <li>{@link PoiStore} and {@link PoiLookupAdapter}: zero-{@code Stream} pluggable POI lookup
 *       delegation (configured via {@link #setPoiStore(PoiStore)}) with an optional reflective
 *       {@code PoiManager} fallback for 1.21.1 and 26.1.2.</li>
 *   <li>{@link ChunkTickSkipper}: fixed-capacity striped primitive cache of per-section
 *       {@code nonEmptyTickableCount} with reflective {@code LevelChunkSection.isRandomlyTicking}
 *       (1.21.1/26.1.2) and {@code ExtendedBlockStorage.getNeedsRandomTick} (1.7.10) fallback,
 *       delegating skip decisions through {@link VesselPatchHooks#shouldRandomTickSection}.</li>
 *   <li>{@link ChunkCodecBridge}: vanilla Anvil {@code .mca} compression-type byte dispatch
 *       ({@code 1 = GZIP}, {@code 2 = ZLIB}, {@code 3 = UNCOMPRESSED}) wrapping
 *       {@link VesselChunkIoPool} with strict unknown-type rejection and a 4 MiB payload cap.</li>
 * </ul>
 */
public final class VesselSimIoBridge {
    /** Axis constant representing the X axis ({@code Direction.Axis.X.ordinal()}). */
    public static final int AXIS_X = 0;
    /** Axis constant representing the Y axis ({@code Direction.Axis.Y.ordinal()}). */
    public static final int AXIS_Y = 1;
    /** Axis constant representing the Z axis ({@code Direction.Axis.Z.ordinal()}). */
    public static final int AXIS_Z = 2;

    /** Vanilla {@code Shapes.EPSILON} tolerance ({@code 1.0E-7}) for axis-aligned collisions. */
    public static final double EPSILON = 1.0E-7d;

    /** Sentinel returned by POI lookups when no point of interest matches. */
    public static final long NO_POI = Long.MIN_VALUE;

    /** Vanilla Anvil {@code .mca} sector compression type byte for RFC 1952 GZIP. */
    public static final int COMPRESSION_GZIP = 1;
    /** Vanilla Anvil {@code .mca} sector compression type byte for RFC 1950 Zlib. */
    public static final int COMPRESSION_ZLIB = 2;
    /** Vanilla Anvil {@code .mca} sector compression type byte for uncompressed raw payloads. */
    public static final int COMPRESSION_UNCOMPRESSED = 3;

    /** Maximum permitted chunk payload size in bytes (4 MiB). */
    public static final int MAX_CHUNK_BYTES = 4 * 1024 * 1024;

    private static final int MC_FLATTENING_CODE = 11300;
    private static final long MAX_LOGGED_ERRORS = 16L;
    private static final byte[] EMPTY_BYTES = new byte[0];

    private static final String CLS_AABB = "net/minecraft/world/phys/AABB";
    private static final String CLS_AXIS_ALIGNED_BB_17 = "net/minecraft/util/AxisAlignedBB";
    private static final String CLS_BLOCK_POS = "net/minecraft/core/BlockPos";
    private static final String CLS_POI_MANAGER = "net/minecraft/world/entity/ai/village/poi/PoiManager";
    private static final String CLS_POI_OCCUPANCY =
        "net/minecraft/world/entity/ai/village/poi/PoiManager$Occupancy";
    private static final String CLS_LEVEL_CHUNK_SECTION =
        "net/minecraft/world/level/chunk/LevelChunkSection";
    private static final String CLS_EXTENDED_BLOCK_STORAGE_17 =
        "net/minecraft/world/chunk/storage/ExtendedBlockStorage";
    private static final String CLS_IO_WORKER = "net/minecraft/world/level/chunk/storage/IOWorker";
    private static final String CLS_ANVIL_CHUNK_LOADER_17 =
        "net/minecraft/world/chunk/storage/AnvilChunkLoader";
    private static final String CLS_REGION_FILE_CACHE_17 =
        "net/minecraft/world/chunk/storage/RegionFileCache";

    private static final String DESC_POI_FIND_CLOSEST =
        "(Ljava/util/function/Predicate;L" + CLS_BLOCK_POS + ";IL" + CLS_POI_OCCUPANCY
            + ";)Ljava/util/Optional;";

    private static final MethodType MT_O_Z = MethodType.methodType(boolean.class, Object.class);
    private static final MethodType MT_O_I = MethodType.methodType(int.class, Object.class);
    private static final MethodType MT_O_J = MethodType.methodType(long.class, Object.class);
    private static final MethodType MT_O_D = MethodType.methodType(double.class, Object.class);
    private static final MethodType MT_III_O =
        MethodType.methodType(Object.class, int.class, int.class, int.class);
    private static final MethodType MT_POI_FIND_CLOSEST = MethodType.methodType(
        Object.class, Object.class, Object.class, Object.class, int.class, Object.class);

    private static final Predicate<Object> ALWAYS_TRUE_PREDICATE = new Predicate<Object>() {
        @Override
        public boolean test(Object ignored) {
            return true;
        }
    };

    private static final AtomicLong CUBE_COLLISIONS = new AtomicLong();
    private static final AtomicLong CUBE_EARLY_OUTS = new AtomicLong();
    private static final AtomicLong POI_LOOKUPS = new AtomicLong();
    private static final AtomicLong TICK_SECTIONS_SKIPPED = new AtomicLong();
    private static final AtomicLong CHUNKS_DECODED = new AtomicLong();
    private static final AtomicLong CHUNKS_ENCODED = new AtomicLong();

    private static final AtomicLong ERROR_COUNT = new AtomicLong();
    private static volatile Throwable lastError;

    private static final PoiLookupAdapter SHARED_POI_ADAPTER = new PoiLookupAdapter();
    private static final ChunkTickSkipper SHARED_TICK_SKIPPER = new ChunkTickSkipper();
    private static final Object SHARED_LOCK = new Object();

    private static volatile ShapeBinding sharedShapeBinding;
    private static volatile IoWorkerBinding sharedIoWorkerBinding;
    private static volatile ChunkCodecBridge sharedCodecBridge;
    private static volatile HostDiagRing sharedDiag;
    private static volatile int boundMcCode;

    private VesselSimIoBridge() {
    }

    /**
     * Immutable telemetry snapshot for {@link VesselSimIoBridge} and all {@link PoiLookupAdapter},
     * {@link ChunkTickSkipper}, and {@link ChunkCodecBridge} instances created in this JVM.
     */
    public static final class SimIoStats {
        private final long cubeCollisions;
        private final long cubeEarlyOuts;
        private final long poiLookups;
        private final long tickSectionsSkipped;
        private final long chunksDecoded;
        private final long chunksEncoded;

        SimIoStats(
            long cubeCollisions,
            long cubeEarlyOuts,
            long poiLookups,
            long tickSectionsSkipped,
            long chunksDecoded,
            long chunksEncoded
        ) {
            this.cubeCollisions = cubeCollisions;
            this.cubeEarlyOuts = cubeEarlyOuts;
            this.poiLookups = poiLookups;
            this.tickSectionsSkipped = tickSectionsSkipped;
            this.chunksDecoded = chunksDecoded;
            this.chunksEncoded = chunksEncoded;
        }

        /** Total single-box collision evaluations invoked. */
        public long cubeCollisions() {
            return cubeCollisions;
        }

        /** Collision evaluations that returned early before the movement-axis face clamp. */
        public long cubeEarlyOuts() {
            return cubeEarlyOuts;
        }

        /** Total nearest-POI lookup queries issued. */
        public long poiLookups() {
            return poiLookups;
        }

        /** Total empty chunk sections skipped through {@link VesselPatchHooks}. */
        public long tickSectionsSkipped() {
            return tickSectionsSkipped;
        }

        /** Total Anvil chunk payloads decoded successfully. */
        public long chunksDecoded() {
            return chunksDecoded;
        }

        /** Total Anvil chunk payloads encoded successfully. */
        public long chunksEncoded() {
            return chunksEncoded;
        }

        @Override
        public boolean equals(Object obj) {
            if (this == obj) {
                return true;
            }
            if (!(obj instanceof SimIoStats)) {
                return false;
            }
            SimIoStats other = (SimIoStats) obj;
            return cubeCollisions == other.cubeCollisions
                && cubeEarlyOuts == other.cubeEarlyOuts
                && poiLookups == other.poiLookups
                && tickSectionsSkipped == other.tickSectionsSkipped
                && chunksDecoded == other.chunksDecoded
                && chunksEncoded == other.chunksEncoded;
        }

        @Override
        public int hashCode() {
            int h = Long.hashCode(cubeCollisions);
            h = 31 * h + Long.hashCode(cubeEarlyOuts);
            h = 31 * h + Long.hashCode(poiLookups);
            h = 31 * h + Long.hashCode(tickSectionsSkipped);
            h = 31 * h + Long.hashCode(chunksDecoded);
            h = 31 * h + Long.hashCode(chunksEncoded);
            return h;
        }

        @Override
        public String toString() {
            return "SimIoStats{cubeCollisions=" + cubeCollisions
                + ", cubeEarlyOuts=" + cubeEarlyOuts
                + ", poiLookups=" + poiLookups
                + ", tickSectionsSkipped=" + tickSectionsSkipped
                + ", chunksDecoded=" + chunksDecoded
                + ", chunksEncoded=" + chunksEncoded
                + "}";
        }
    }

    /** Immutable summary reporting which reflective {@link SymbolTable} bindings succeeded. */
    public static final class BindingReport {
        private final int mcCode;
        private final boolean shapeBound;
        private final boolean poiReflectiveBound;
        private final boolean sectionTickBound;
        private final boolean ioWorkerBound;

        BindingReport(
            int mcCode,
            boolean shapeBound,
            boolean poiReflectiveBound,
            boolean sectionTickBound,
            boolean ioWorkerBound
        ) {
            this.mcCode = mcCode;
            this.shapeBound = shapeBound;
            this.poiReflectiveBound = poiReflectiveBound;
            this.sectionTickBound = sectionTickBound;
            this.ioWorkerBound = ioWorkerBound;
        }

        /** Packed Minecraft version code from the {@link SymbolTable} passed to {@link #bind}. */
        public int mcCode() {
            return mcCode;
        }

        /** {@code true} when {@code AABB} or {@code AxisAlignedBB} field getters are bound. */
        public boolean isShapeBound() {
            return shapeBound;
        }

        /** {@code true} when reflective {@code PoiManager.findClosest} handles are bound. */
        public boolean isPoiReflectiveBound() {
            return poiReflectiveBound;
        }

        /** {@code true} when {@code LevelChunkSection} or {@code ExtendedBlockStorage} is bound. */
        public boolean isSectionTickBound() {
            return sectionTickBound;
        }

        /** {@code true} when the version's chunk I/O worker/loader class resolved cleanly. */
        public boolean isIoWorkerBound() {
            return ioWorkerBound;
        }

        @Override
        public String toString() {
            return "BindingReport{mcCode=" + mcCode
                + ", shapeBound=" + shapeBound
                + ", poiReflectiveBound=" + poiReflectiveBound
                + ", sectionTickBound=" + sectionTickBound
                + ", ioWorkerBound=" + ioWorkerBound
                + "}";
        }
    }

    /**
     * Zero-allocation, stream-free POI lookup backend pluggable into {@link VesselSimIoBridge}
     * via {@link #setPoiStore(PoiStore)}.
     *
     * <p>Packed block positions use Minecraft's canonical 26-26-12 layout
     * ({@link WorldEventGate#packBlockPos(int, int, int)}). Return {@link #NO_POI} when no entry
     * matches.
     */
    @FunctionalInterface
    public interface PoiStore {
        /**
         * Finds the nearest point of interest in {@code dim} within {@code radius} blocks of
         * {@code (x, y, z)} matching {@code typeId} (or any type when {@code typeId < 0}).
         *
         * @param dim dimension identifier
         * @param x query origin block X
         * @param y query origin block Y
         * @param z query origin block Z
         * @param radius non-negative search radius in blocks
         * @param typeId canonical POI type identifier, or negative to match any type
         * @param requireFreeTicket when {@code true}, require at least one free ticket
         * @return packed 64-bit block position, or {@link VesselSimIoBridge#NO_POI} on miss
         */
        long findNearestPacked(
            int dim,
            int x,
            int y,
            int z,
            int radius,
            int typeId,
            boolean requireFreeTicket
        );
    }

    // -------------------------------------------------------------------------
    // Shared binding and lifecycle
    // -------------------------------------------------------------------------

    /**
     * Resolves optional reflective handles for all subsystems from {@code symbols} using
     * {@link MethodHandles#publicLookup()} and no diagnostic ring.
     */
    public static BindingReport bind(SymbolTable symbols, ClassLoader loader) {
        return bind(symbols, loader, MethodHandles.publicLookup(), null);
    }

    /**
     * Resolves optional reflective handles for all subsystems from {@code symbols}.
     *
     * <p>Missing optional symbols (for example {@code PoiManager} on Minecraft 1.7.10) leave the
     * corresponding reflective fallback unbound without throwing; primitive fast paths and
     * pluggable stores remain fully operational.
     */
    public static BindingReport bind(
        SymbolTable symbols,
        ClassLoader loader,
        MethodHandles.Lookup lookup,
        HostDiagRing diag
    ) {
        Objects.requireNonNull(symbols, "symbols");
        Objects.requireNonNull(lookup, "lookup");
        ClassLoader effectiveLoader = loader != null ? loader : VesselSimIoBridge.class.getClassLoader();

        ShapeBinding shapes = ShapeBinding.tryBind(symbols, effectiveLoader, lookup, diag);
        boolean poiBound = SHARED_POI_ADAPTER.bindSymbols(symbols, effectiveLoader, lookup, diag);
        boolean tickBound = SHARED_TICK_SKIPPER.bindSymbols(symbols, effectiveLoader, lookup, diag);
        IoWorkerBinding ioWorker = IoWorkerBinding.tryBind(symbols, effectiveLoader, diag);

        synchronized (SHARED_LOCK) {
            sharedDiag = diag;
            boundMcCode = symbols.mcCode();
            sharedShapeBinding = shapes;
            sharedIoWorkerBinding = ioWorker;
        }
        return new BindingReport(
            symbols.mcCode(),
            shapes != null,
            poiBound,
            tickBound,
            ioWorker != null
        );
    }

    /** Returns the packed {@code mcCode} from the most recent {@link #bind}, or {@code 0}. */
    public static int boundMcCode() {
        return boundMcCode;
    }

    /** Returns {@code true} when reflective {@code AABB}/{@code AxisAlignedBB} getters are bound. */
    public static boolean isShapeBound() {
        return sharedShapeBinding != null;
    }

    /** Returns {@code true} when the host version's chunk I/O worker/loader class is bound. */
    public static boolean isIoWorkerBound() {
        return sharedIoWorkerBinding != null;
    }

    /** Returns the resolved chunk I/O worker/loader class, or {@code null} when unbound. */
    public static Class<?> boundIoWorkerClass() {
        IoWorkerBinding b = sharedIoWorkerBinding;
        return b != null ? b.workerClass : null;
    }

    /** Returns the shared {@link PoiLookupAdapter}. */
    public static PoiLookupAdapter poiAdapter() {
        return SHARED_POI_ADAPTER;
    }

    /** Registers (or clears when {@code null}) the pluggable {@link PoiStore}. */
    public static void setPoiStore(PoiStore store) {
        synchronized (SHARED_LOCK) {
            SHARED_POI_ADAPTER.setStore(store);
        }
    }

    /** Returns the currently registered {@link PoiStore}, or {@code null} when unset. */
    public static PoiStore poiStore() {
        return SHARED_POI_ADAPTER.store();
    }

    /** Delegates a nearest-POI lookup to the shared {@link PoiLookupAdapter}. */
    public static long findNearestPoiPacked(
        int dim,
        int x,
        int y,
        int z,
        int radius,
        int typeId,
        boolean requireFreeTicket
    ) {
        return SHARED_POI_ADAPTER.findNearestPacked(
            dim, x, y, z, radius, typeId, requireFreeTicket);
    }

    /** Returns the shared {@link ChunkTickSkipper}. */
    public static ChunkTickSkipper chunkTickSkipper() {
        return SHARED_TICK_SKIPPER;
    }

    /** Delegates a random-tick section check to the shared {@link ChunkTickSkipper}. */
    public static boolean shouldRandomTickSection(int dim, int sx, int sy, int sz) {
        return SHARED_TICK_SKIPPER.shouldRandomTickSection(dim, sx, sy, sz);
    }

    /**
     * Delegates a random-tick section check to the shared {@link ChunkTickSkipper} with an
     * optional vanilla {@code LevelChunkSection} or {@code ExtendedBlockStorage} fallback object.
     */
    public static boolean shouldRandomTickSection(
        int dim,
        int sx,
        int sy,
        int sz,
        Object chunkSection
    ) {
        return SHARED_TICK_SKIPPER.shouldRandomTickSection(dim, sx, sy, sz, chunkSection);
    }

    /** Registers (or clears when {@code null}) the shared {@link ChunkCodecBridge}. */
    public static void setChunkCodecBridge(ChunkCodecBridge bridge) {
        synchronized (SHARED_LOCK) {
            sharedCodecBridge = bridge;
        }
    }

    /** Returns the shared {@link ChunkCodecBridge}, or {@code null} when unset. */
    public static ChunkCodecBridge chunkCodecBridge() {
        return sharedCodecBridge;
    }

    /**
     * Returns the shared {@link ChunkCodecBridge} if set and open, or lazily creates and installs
     * a new {@link ChunkCodecBridge} owning a lazy {@link VesselChunkIoPool} (zero worker threads
     * spawned until the first asynchronous submission).
     */
    public static ChunkCodecBridge ensureChunkCodecBridge() {
        ChunkCodecBridge existing = sharedCodecBridge;
        if (existing != null && !existing.isClosed()) {
            return existing;
        }
        synchronized (SHARED_LOCK) {
            existing = sharedCodecBridge;
            if (existing != null && !existing.isClosed()) {
                return existing;
            }
            ChunkCodecBridge created = new ChunkCodecBridge();
            sharedCodecBridge = created;
            return created;
        }
    }

    /**
     * Returns the installed {@link SectionPoiIndex} if one is already registered, installs and
     * returns a new {@link SectionPoiIndex} when no {@link PoiStore} is registered, or returns
     * {@code null} if a custom non-{@link SectionPoiIndex} {@link PoiStore} is installed.
     */
    public static SectionPoiIndex ensureSectionPoiIndex() {
        synchronized (SHARED_LOCK) {
            PoiStore existing = SHARED_POI_ADAPTER.store();
            if (existing instanceof SectionPoiIndex) {
                return (SectionPoiIndex) existing;
            }
            if (existing != null) {
                return null;
            }
            SectionPoiIndex created = new SectionPoiIndex();
            SHARED_POI_ADAPTER.setStore(created);
            return created;
        }
    }

    /** Returns an immutable snapshot of cumulative {@link VesselSimIoBridge} counters. */
    public static SimIoStats stats() {
        return new SimIoStats(
            CUBE_COLLISIONS.get(),
            CUBE_EARLY_OUTS.get(),
            POI_LOOKUPS.get(),
            TICK_SECTIONS_SKIPPED.get(),
            CHUNKS_DECODED.get(),
            CHUNKS_ENCODED.get()
        );
    }

    /** Resets all six {@link SimIoStats} counters to zero. */
    public static void resetStats() {
        CUBE_COLLISIONS.set(0L);
        CUBE_EARLY_OUTS.set(0L);
        POI_LOOKUPS.set(0L);
        TICK_SECTIONS_SKIPPED.set(0L);
        CHUNKS_DECODED.set(0L);
        CHUNKS_ENCODED.set(0L);
    }

    /** Returns total errors reported across delegate and reflective invocations. */
    public static long errorCount() {
        return ERROR_COUNT.get();
    }

    /** Returns the most recent reported error, or {@code null} when none occurred. */
    public static Throwable lastError() {
        return lastError;
    }

    /** Invalidates cached random-tick state for the dirty chunk section {@code (dim, sx, sy, sz)}. */
    public static void onSectionDirty(int dim, int sx, int sy, int sz) {
        SHARED_TICK_SKIPPER.onSectionDirty(dim, sx, sy, sz);
    }

    /**
     * Evicts cached random-tick entries for chunk column {@code (dim, cx, cz)} and cancels any
     * queued I/O load for that chunk on the shared {@link ChunkCodecBridge}.
     */
    public static void onChunkUnload(int dim, int cx, int cz) {
        SHARED_TICK_SKIPPER.onChunkUnload(dim, cx, cz);
        PoiStore store = SHARED_POI_ADAPTER.store();
        if (store instanceof SectionPoiIndex) {
            ((SectionPoiIndex) store).removeColumn(dim, cx, cz);
        }
        ChunkCodecBridge codec = sharedCodecBridge;
        if (codec != null) {
            codec.cancel(dim, cx, cz);
        }
    }

    /**
     * Evicts cached random-tick entries for dimension {@code dim}, evicts {@code dim} from the
     * installed {@link SectionPoiIndex} (if any), and cancels in-flight I/O loads for {@code dim}
     * on the shared {@link ChunkCodecBridge}.
     */
    public static void onWorldUnload(int dim) {
        SHARED_TICK_SKIPPER.onWorldUnload(dim);
        PoiStore store = SHARED_POI_ADAPTER.store();
        if (store instanceof SectionPoiIndex) {
            ((SectionPoiIndex) store).removeDimension(dim);
        }
        ChunkCodecBridge codec = sharedCodecBridge;
        if (codec != null) {
            codec.onWorldUnload(dim);
        }
    }

    /**
     * Detaches pluggable stores and reflective bindings, clears the shared tick cache, shuts down
     * the shared {@link ChunkCodecBridge} (if owned), and releases the calling thread's native
     * codec handles. Telemetry counters remain readable until {@link #resetStats()} is called.
     */
    public static void shutdown() {
        shutdown(VesselChunkIoPool.DEFAULT_SHUTDOWN_TIMEOUT_MS);
    }

    /**
     * Shuts down shared resources, waiting up to {@code timeoutMs} milliseconds for an owned
     * {@link VesselChunkIoPool} attached through the shared {@link ChunkCodecBridge}.
     *
     * @return {@code true} if no owned pool remained running after shutdown
     */
    public static boolean shutdown(long timeoutMs) {
        ChunkCodecBridge codec;
        synchronized (SHARED_LOCK) {
            codec = sharedCodecBridge;
            sharedCodecBridge = null;
            sharedShapeBinding = null;
            sharedIoWorkerBinding = null;
            sharedDiag = null;
            boundMcCode = 0;
        }
        SHARED_POI_ADAPTER.setStore(null);
        SHARED_POI_ADAPTER.clearBindings();
        SHARED_TICK_SKIPPER.clear();
        SHARED_TICK_SKIPPER.clearBindings();
        boolean terminated = true;
        if (codec != null) {
            terminated = codec.shutdown(timeoutMs);
        }
        VesselChunkIoPool.releaseCurrentThreadCodec();
        return terminated;
    }

    /** Shuts down shared state and resets all telemetry and error counters (for tests). */
    public static void resetForTest() {
        shutdown(VesselChunkIoPool.DEFAULT_SHUTDOWN_TIMEOUT_MS);
        resetStats();
        ERROR_COUNT.set(0L);
        lastError = null;
    }

    // -------------------------------------------------------------------------
    // 1. Single-box Shapes.collide fast paths
    // -------------------------------------------------------------------------

    /**
     * Computes swept axis-aligned collision distance for an entity AABB against a single static
     * axis-aligned box, matching vanilla {@code Shapes.collide} / {@code VoxelShape.collide}
     * IEEE-754 {@link #EPSILON} ({@code 1.0E-7}) tie-breaking with zero heap allocations.
     *
     * <p>Fail-safe contract:
     * <ul>
     *   <li>If {@code axis} is not {@link #AXIS_X}, {@link #AXIS_Y}, or {@link #AXIS_Z}, throws
     *       {@link IllegalArgumentException}.</li>
     *   <li>If {@code maxDist} is {@code NaN}, returns {@code 0.0d} so motion never becomes
     *       {@code NaN}.</li>
     *   <li>If the static box is empty, inverted, or contains any {@code NaN}, returns
     *       {@code maxDist} unchanged.</li>
     *   <li>If {@code Math.abs(maxDist) < EPSILON} (including {@code +0.0d} and {@code -0.0d}),
     *       returns {@code 0.0d}.</li>
     *   <li>If the entity box is inverted or contains any {@code NaN}, returns {@code maxDist}
     *       unchanged.</li>
     * </ul>
     */
    public static double collideCubeAxis(
        int axis,
        double boxMinX,
        double boxMinY,
        double boxMinZ,
        double boxMaxX,
        double boxMaxY,
        double boxMaxZ,
        double entityMinX,
        double entityMinY,
        double entityMinZ,
        double entityMaxX,
        double entityMaxY,
        double entityMaxZ,
        double maxDist
    ) {
        if (axis < AXIS_X || axis > AXIS_Z) {
            throw new IllegalArgumentException("axis must be 0 (X), 1 (Y), or 2 (Z), got " + axis);
        }
        CUBE_COLLISIONS.incrementAndGet();
        if (Double.isNaN(maxDist)) {
            CUBE_EARLY_OUTS.incrementAndGet();
            return 0.0d;
        }
        if (!(boxMinX < boxMaxX && boxMinY < boxMaxY && boxMinZ < boxMaxZ)) {
            CUBE_EARLY_OUTS.incrementAndGet();
            return maxDist;
        }
        if (Math.abs(maxDist) < EPSILON) {
            CUBE_EARLY_OUTS.incrementAndGet();
            return 0.0d;
        }
        if (!(entityMinX <= entityMaxX && entityMinY <= entityMaxY && entityMinZ <= entityMaxZ)) {
            CUBE_EARLY_OUTS.incrementAndGet();
            return maxDist;
        }

        if (axis == AXIS_X) {
            return collideOrderedAxis(
                boxMinX, boxMaxX, entityMinX, entityMaxX,
                boxMinY, boxMaxY, entityMinY, entityMaxY,
                boxMinZ, boxMaxZ, entityMinZ, entityMaxZ,
                maxDist
            );
        }
        if (axis == AXIS_Y) {
            return collideOrderedAxis(
                boxMinY, boxMaxY, entityMinY, entityMaxY,
                boxMinZ, boxMaxZ, entityMinZ, entityMaxZ,
                boxMinX, boxMaxX, entityMinX, entityMaxX,
                maxDist
            );
        }
        return collideOrderedAxis(
            boxMinZ, boxMaxZ, entityMinZ, entityMaxZ,
            boxMinX, boxMaxX, entityMinX, entityMaxX,
            boxMinY, boxMaxY, entityMinY, entityMaxY,
            maxDist
        );
    }

    /**
     * Evaluates swept collision against the unit block cube {@code [bx, bx+1] x [by, by+1] x
     * [bz, bz+1]} without any {@code VoxelShape} lookup or heap allocation.
     */
    public static double collideUnitCube(
        int axis,
        int bx,
        int by,
        int bz,
        double minX,
        double minY,
        double minZ,
        double maxX,
        double maxY,
        double maxZ,
        double maxDist
    ) {
        double x0 = bx;
        double y0 = by;
        double z0 = bz;
        return collideCubeAxis(
            axis,
            x0, y0, z0, x0 + 1.0d, y0 + 1.0d, z0 + 1.0d,
            minX, minY, minZ, maxX, maxY, maxZ,
            maxDist
        );
    }

    /**
     * Reflective convenience overload of {@link #collideUnitCube} reading {@code minX..maxZ} from
     * a vanilla {@code AABB} (1.21.1/26.1.2) or {@code AxisAlignedBB} (1.7.10) bound via
     * {@link #bind}. Fails open (returning {@code maxDist}, or {@code 0.0d} for {@code NaN}) when
     * unbound, when {@code aabb} is {@code null}, or when reflective field access fails.
     */
    public static double collideUnitCubeAabb(
        int axis,
        int bx,
        int by,
        int bz,
        Object aabb,
        double maxDist
    ) {
        if (axis < AXIS_X || axis > AXIS_Z) {
            throw new IllegalArgumentException("axis must be 0 (X), 1 (Y), or 2 (Z), got " + axis);
        }
        if (Double.isNaN(maxDist)) {
            CUBE_COLLISIONS.incrementAndGet();
            CUBE_EARLY_OUTS.incrementAndGet();
            return 0.0d;
        }
        ShapeBinding binding = sharedShapeBinding;
        if (binding == null || aabb == null || !binding.aabbClass.isInstance(aabb)) {
            return maxDist;
        }
        try {
            double minX = (double) binding.minX.invokeExact(aabb);
            double minY = (double) binding.minY.invokeExact(aabb);
            double minZ = (double) binding.minZ.invokeExact(aabb);
            double maxX = (double) binding.maxX.invokeExact(aabb);
            double maxY = (double) binding.maxY.invokeExact(aabb);
            double maxZ = (double) binding.maxZ.invokeExact(aabb);
            return collideUnitCube(axis, bx, by, bz, minX, minY, minZ, maxX, maxY, maxZ, maxDist);
        } catch (Throwable t) {
            rethrowIfVmError(t);
            reportError("collideUnitCubeAabb", t, sharedDiag);
            return maxDist;
        }
    }

    /**
     * Converts a vanilla {@code Direction.Axis} enum instance into {@link #AXIS_X},
     * {@link #AXIS_Y}, or {@link #AXIS_Z}, returning {@code -1} if unrecognized.
     */
    public static int axisOrdinal(Object directionAxis) {
        if (!(directionAxis instanceof Enum<?>)) {
            return -1;
        }
        int ord = ((Enum<?>) directionAxis).ordinal();
        return ord >= AXIS_X && ord <= AXIS_Z ? ord : -1;
    }

    /**
     * Mirrors vanilla {@code VoxelShape.collideX} for a single filled cell {@code [sMin, sMax]}:
     * preserves exact operand ordering ({@code eMin + EPSILON} and {@code eMax - EPSILON}) so
     * IEEE-754 rounding and boundary tie-breaking match {@code VoxelShape.findIndex} bit-for-bit.
     */
    private static double collideOrderedAxis(
        double sMin1,
        double sMax1,
        double eMin1,
        double eMax1,
        double sMin2,
        double sMax2,
        double eMin2,
        double eMax2,
        double sMin3,
        double sMax3,
        double eMin3,
        double eMax3,
        double maxDist
    ) {
        // Matches findIndex(a2, eMin2 + EPS) < 1 and findIndex(a2, eMax2 - EPS) >= 0.
        if (!(eMin2 + EPSILON < sMax2 && eMax2 - EPSILON >= sMin2)
            || !(eMin3 + EPSILON < sMax3 && eMax3 - EPSILON >= sMin3)) {
            CUBE_EARLY_OUTS.incrementAndGet();
            return maxDist;
        }
        if (maxDist > 0.0d) {
            // Matches j = findIndex(a1, eMax1 - EPS); j + 1 < 1 iff eMax1 - EPS < sMin1.
            if (eMax1 - EPSILON < sMin1) {
                double dist = sMin1 - eMax1;
                if (dist >= -EPSILON) {
                    return Math.min(maxDist, dist);
                }
            }
            return maxDist;
        }
        if (maxDist < 0.0d) {
            // Matches i = findIndex(a1, eMin1 + EPS); i - 1 >= 0 iff eMin1 + EPS >= sMax1.
            if (eMin1 + EPSILON >= sMax1) {
                double dist = sMax1 - eMin1;
                if (dist <= EPSILON) {
                    return Math.max(maxDist, dist);
                }
            }
            return maxDist;
        }
        return maxDist;
    }

    // -------------------------------------------------------------------------
    // 2. PoiManager zero-Stream delegation
    // -------------------------------------------------------------------------

    /**
     * Built-in, zero-dependency, thread-safe {@link PoiStore} backed by a primitive
     * {@code long}-keyed open-addressed section map with backward-shift deletion (no tombstones).
     *
     * <p>Section keys pack {@code (sx, sy, sz)} using Minecraft's canonical 22-22-20
     * {@code SectionPos} layout alongside an exact 32-bit dimension ID to prevent cross-dimension
     * aliasing. Each occupied section stores compact primitive parallel arrays of packed 64-bit
     * block positions ({@link WorldEventGate#packBlockPos(int, int, int)}), {@code typeId}, and
     * {@code freeTickets}. Nearest-POI queries probe only intersecting sections for small radii
     * (O(1) per section) and fall back to scanning occupied slots for very large radii so extreme
     * queries remain bounded by table size.
     */
    public static final class SectionPoiIndex implements PoiStore {
        /** Default initial power-of-two capacity of the open-addressed section table. */
        public static final int DEFAULT_INITIAL_CAPACITY = 64;
        /** Hard upper bound on initial capacity accepted by the constructor. */
        public static final int MAX_INITIAL_CAPACITY = 1 << 24;

        private static final int MIN_BLOCK_XZ = -(1 << 25);
        private static final int MAX_BLOCK_XZ = (1 << 25) - 1;
        private static final int MIN_BLOCK_Y = -(1 << 11);
        private static final int MAX_BLOCK_Y = (1 << 11) - 1;
        private static final int MIN_SECTION_XZ = MIN_BLOCK_XZ >> 4;
        private static final int MAX_SECTION_XZ = MAX_BLOCK_XZ >> 4;
        private static final int MIN_SECTION_Y = MIN_BLOCK_Y >> 4;
        private static final int MAX_SECTION_Y = MAX_BLOCK_Y >> 4;
        private static final int INITIAL_SECTION_ENTRIES = 4;

        private static final class PoiSection {
            long[] packedPos;
            int[] typeIds;
            int[] freeTickets;
            int count;

            PoiSection() {
                this.packedPos = new long[INITIAL_SECTION_ENTRIES];
                this.typeIds = new int[INITIAL_SECTION_ENTRIES];
                this.freeTickets = new int[INITIAL_SECTION_ENTRIES];
            }

            boolean put(long packed, int typeId, int free) {
                for (int i = 0; i < count; i++) {
                    if (packedPos[i] == packed) {
                        typeIds[i] = typeId;
                        freeTickets[i] = free;
                        return false;
                    }
                }
                if (count == packedPos.length) {
                    int next = packedPos.length << 1;
                    packedPos = Arrays.copyOf(packedPos, next);
                    typeIds = Arrays.copyOf(typeIds, next);
                    freeTickets = Arrays.copyOf(freeTickets, next);
                }
                packedPos[count] = packed;
                typeIds[count] = typeId;
                freeTickets[count] = free;
                count++;
                return true;
            }

            int indexOf(long packed) {
                for (int i = 0; i < count; i++) {
                    if (packedPos[i] == packed) {
                        return i;
                    }
                }
                return -1;
            }

            boolean remove(long packed) {
                int idx = indexOf(packed);
                if (idx < 0) {
                    return false;
                }
                int last = --count;
                if (idx != last) {
                    packedPos[idx] = packedPos[last];
                    typeIds[idx] = typeIds[last];
                    freeTickets[idx] = freeTickets[last];
                }
                if (count > 0 && count * 4 <= packedPos.length && packedPos.length > 8) {
                    int next = packedPos.length >>> 1;
                    packedPos = Arrays.copyOf(packedPos, next);
                    typeIds = Arrays.copyOf(typeIds, next);
                    freeTickets = Arrays.copyOf(freeTickets, next);
                }
                return true;
            }
        }

        private final ReentrantReadWriteLock lock = new ReentrantReadWriteLock();
        private final int initialCapacity;
        private long[] keys;
        private int[] dims;
        private boolean[] occupied;
        private PoiSection[] values;
        private int sectionCount;
        private int poiCount;

        /** Creates an empty index with {@link #DEFAULT_INITIAL_CAPACITY} section slots. */
        public SectionPoiIndex() {
            this(DEFAULT_INITIAL_CAPACITY);
        }

        /**
         * Creates an empty index sized to hold at least {@code initialCapacity} sections without
         * immediate rehashing (rounded up to a power of two).
         */
        public SectionPoiIndex(int initialCapacity) {
            if (initialCapacity < 1 || initialCapacity > MAX_INITIAL_CAPACITY) {
                throw new IllegalArgumentException(
                    "initialCapacity must be in 1.." + MAX_INITIAL_CAPACITY + ", got " + initialCapacity);
            }
            int cap = nextPowerOfTwo(Math.max(4, initialCapacity));
            this.initialCapacity = cap;
            allocateTableLocked(cap);
        }

        /** Packs section coordinates {@code (sx, sy, sz)} using the 22-22-20 {@code SectionPos} layout. */
        public static long packSectionKey(int sx, int sy, int sz) {
            return (((long) sx & 0x3FFFFFL) << 42)
                | (((long) sz & 0x3FFFFFL) << 20)
                | ((long) sy & 0xFFFFFL);
        }

        /** Unpacks signed section X from a 22-22-20 packed section key. */
        public static int unpackSectionX(long sectionKey) {
            return (int) (sectionKey >> 42);
        }

        /** Unpacks signed section Y from a 22-22-20 packed section key. */
        public static int unpackSectionY(long sectionKey) {
            return (int) ((sectionKey << 44) >> 44);
        }

        /** Unpacks signed section Z from a 22-22-20 packed section key. */
        public static int unpackSectionZ(long sectionKey) {
            return (int) ((sectionKey << 22) >> 42);
        }

        /**
         * Inserts or updates a POI in {@code dim} at block {@code (x, y, z)}.
         *
         * @return {@code true} if a new entry was inserted, {@code false} if an existing entry at
         *         the same coordinate was updated
         */
        public boolean put(int dim, int x, int y, int z, int typeId, int freeTickets) {
            if (typeId < 0) {
                throw new IllegalArgumentException("typeId must be >= 0, got " + typeId);
            }
            if (freeTickets < 0) {
                throw new IllegalArgumentException("freeTickets must be >= 0, got " + freeTickets);
            }
            long packed = validateAndPackBlockPos(x, y, z);
            long secKey = packSectionKey(x >> 4, y >> 4, z >> 4);
            lock.writeLock().lock();
            try {
                PoiSection sec = getOrCreateSectionLocked(dim, secKey);
                boolean added = sec.put(packed, typeId, freeTickets);
                if (added) {
                    poiCount++;
                }
                return added;
            } finally {
                lock.writeLock().unlock();
            }
        }

        /** Inserts or updates a POI in {@code dim} with {@code 1} or {@code 0} free tickets. */
        public boolean put(int dim, int x, int y, int z, int typeId, boolean hasFreeTicket) {
            return put(dim, x, y, z, typeId, hasFreeTicket ? 1 : 0);
        }

        /** Inserts or updates a POI in dimension {@code 0} with {@code freeTickets}. */
        public boolean put(int x, int y, int z, int typeId, int freeTickets) {
            return put(0, x, y, z, typeId, freeTickets);
        }

        /** Inserts or updates a POI in dimension {@code 0} with {@code 1} or {@code 0} free tickets. */
        public boolean put(int x, int y, int z, int typeId, boolean hasFreeTicket) {
            return put(0, x, y, z, typeId, hasFreeTicket ? 1 : 0);
        }

        /**
         * Updates {@code freeTickets} for an existing POI at {@code (dim, x, y, z)}. Returns
         * {@code true} if the entry existed and was updated.
         */
        public boolean setFreeTickets(int dim, int x, int y, int z, int freeTickets) {
            if (freeTickets < 0) {
                throw new IllegalArgumentException("freeTickets must be >= 0, got " + freeTickets);
            }
            if (!isInBlockBounds(x, y, z)) {
                return false;
            }
            long packed = WorldEventGate.packBlockPos(x, y, z);
            if (packed == NO_POI) {
                return false;
            }
            long secKey = packSectionKey(x >> 4, y >> 4, z >> 4);
            lock.writeLock().lock();
            try {
                int slot = findSlotLocked(dim, secKey);
                if (slot < 0) {
                    return false;
                }
                PoiSection sec = values[slot];
                int idx = sec.indexOf(packed);
                if (idx < 0) {
                    return false;
                }
                sec.freeTickets[idx] = freeTickets;
                return true;
            } finally {
                lock.writeLock().unlock();
            }
        }

        /**
         * Removes the POI at {@code (dim, x, y, z)}, removing its section via backward-shift
         * deletion if it becomes empty.
         */
        public boolean remove(int dim, int x, int y, int z) {
            if (!isInBlockBounds(x, y, z)) {
                return false;
            }
            long packed = WorldEventGate.packBlockPos(x, y, z);
            if (packed == NO_POI) {
                return false;
            }
            long secKey = packSectionKey(x >> 4, y >> 4, z >> 4);
            lock.writeLock().lock();
            try {
                int slot = findSlotLocked(dim, secKey);
                if (slot < 0) {
                    return false;
                }
                PoiSection sec = values[slot];
                if (!sec.remove(packed)) {
                    return false;
                }
                poiCount--;
                if (sec.count == 0) {
                    removeSlotLocked(slot);
                }
                return true;
            } finally {
                lock.writeLock().unlock();
            }
        }

        /** Removes the POI at {@code (x, y, z)} in dimension {@code 0}. */
        public boolean remove(int x, int y, int z) {
            return remove(0, x, y, z);
        }

        /** Returns {@code true} if a POI is stored at {@code (dim, x, y, z)}. */
        public boolean contains(int dim, int x, int y, int z) {
            return getTypeId(dim, x, y, z) >= 0;
        }

        /** Returns the stored {@code typeId} at {@code (dim, x, y, z)}, or {@code -1} if absent. */
        public int getTypeId(int dim, int x, int y, int z) {
            if (!isInBlockBounds(x, y, z)) {
                return -1;
            }
            long packed = WorldEventGate.packBlockPos(x, y, z);
            if (packed == NO_POI) {
                return -1;
            }
            long secKey = packSectionKey(x >> 4, y >> 4, z >> 4);
            lock.readLock().lock();
            try {
                int slot = findSlotLocked(dim, secKey);
                if (slot < 0) {
                    return -1;
                }
                PoiSection sec = values[slot];
                int idx = sec.indexOf(packed);
                return idx < 0 ? -1 : sec.typeIds[idx];
            } finally {
                lock.readLock().unlock();
            }
        }

        /** Returns the stored {@code freeTickets} at {@code (dim, x, y, z)}, or {@code -1} if absent. */
        public int getFreeTickets(int dim, int x, int y, int z) {
            if (!isInBlockBounds(x, y, z)) {
                return -1;
            }
            long packed = WorldEventGate.packBlockPos(x, y, z);
            if (packed == NO_POI) {
                return -1;
            }
            long secKey = packSectionKey(x >> 4, y >> 4, z >> 4);
            lock.readLock().lock();
            try {
                int slot = findSlotLocked(dim, secKey);
                if (slot < 0) {
                    return -1;
                }
                PoiSection sec = values[slot];
                int idx = sec.indexOf(packed);
                return idx < 0 ? -1 : sec.freeTickets[idx];
            } finally {
                lock.readLock().unlock();
            }
        }

        /**
         * Returns the number of POIs stored in section {@code (dim, sx, sy, sz)} in O(1), or
         * {@code 0} if the section coordinates fall outside the valid packed range.
         */
        public int sectionPoiCount(int dim, int sx, int sy, int sz) {
            if (!isInSectionBounds(sx, sy, sz)) {
                return 0;
            }
            long secKey = packSectionKey(sx, sy, sz);
            lock.readLock().lock();
            try {
                int slot = findSlotLocked(dim, secKey);
                return slot < 0 ? 0 : values[slot].count;
            } finally {
                lock.readLock().unlock();
            }
        }

        /**
         * Removes an entire section via backward-shift deletion, returning POIs removed, or
         * {@code 0} if the section coordinates fall outside the valid packed range.
         */
        public int removeSection(int dim, int sx, int sy, int sz) {
            if (!isInSectionBounds(sx, sy, sz)) {
                return 0;
            }
            long secKey = packSectionKey(sx, sy, sz);
            lock.writeLock().lock();
            try {
                int slot = findSlotLocked(dim, secKey);
                if (slot < 0) {
                    return 0;
                }
                int removed = values[slot].count;
                poiCount -= removed;
                removeSlotLocked(slot);
                return removed;
            } finally {
                lock.writeLock().unlock();
            }
        }

        /**
         * Removes all sections in {@code dim} belonging to chunk column {@code (cx, cz)} using
         * backward-shift deletion, returning the number of POIs removed.
         */
        public int removeColumn(int dim, int cx, int cz) {
            if (cx < MIN_SECTION_XZ || cx > MAX_SECTION_XZ || cz < MIN_SECTION_XZ || cz > MAX_SECTION_XZ) {
                return 0;
            }
            lock.writeLock().lock();
            try {
                if (sectionCount == 0) {
                    return 0;
                }
                int removedPois = 0;
                int i = 0;
                while (i < occupied.length) {
                    if (occupied[i] && dims[i] == dim) {
                        long k = keys[i];
                        if (unpackSectionX(k) == cx && unpackSectionZ(k) == cz) {
                            removedPois += values[i].count;
                            poiCount -= values[i].count;
                            removeSlotLocked(i);
                            continue;
                        }
                    }
                    i++;
                }
                return removedPois;
            } finally {
                lock.writeLock().unlock();
            }
        }

        /** Removes all sections in dimension {@code 0} belonging to chunk column {@code (cx, cz)}. */
        public int removeColumn(int cx, int cz) {
            return removeColumn(0, cx, cz);
        }

        /**
         * Removes all sections belonging to {@code dim} using backward-shift deletion, returning
         * the number of POIs removed.
         */
        public int removeDimension(int dim) {
            lock.writeLock().lock();
            try {
                if (sectionCount == 0) {
                    return 0;
                }
                int removedPois = 0;
                int i = 0;
                while (i < occupied.length) {
                    if (occupied[i] && dims[i] == dim) {
                        removedPois += values[i].count;
                        poiCount -= values[i].count;
                        removeSlotLocked(i);
                        continue;
                    }
                    i++;
                }
                return removedPois;
            } finally {
                lock.writeLock().unlock();
            }
        }

        /** Removes all entries and resets the backing table to its initial capacity. */
        public void clear() {
            lock.writeLock().lock();
            try {
                allocateTableLocked(initialCapacity);
                sectionCount = 0;
                poiCount = 0;
            } finally {
                lock.writeLock().unlock();
            }
        }

        /** Returns the number of currently occupied non-empty sections. */
        public int sectionCount() {
            lock.readLock().lock();
            try {
                return sectionCount;
            } finally {
                lock.readLock().unlock();
            }
        }

        /** Returns the total number of stored POIs across all dimensions and sections. */
        public int size() {
            lock.readLock().lock();
            try {
                return poiCount;
            } finally {
                lock.readLock().unlock();
            }
        }

        /** Returns {@code true} when no POIs are stored. */
        public boolean isEmpty() {
            return size() == 0;
        }

        @Override
        public long findNearestPacked(
            int dim,
            int x,
            int y,
            int z,
            int radius,
            int typeId,
            boolean requireFreeTicket
        ) {
            if (radius < 0) {
                return NO_POI;
            }
            long minX = Math.max((long) x - radius, MIN_BLOCK_XZ);
            long maxX = Math.min((long) x + radius, MAX_BLOCK_XZ);
            long minY = Math.max((long) y - radius, MIN_BLOCK_Y);
            long maxY = Math.min((long) y + radius, MAX_BLOCK_Y);
            long minZ = Math.max((long) z - radius, MIN_BLOCK_XZ);
            long maxZ = Math.min((long) z + radius, MAX_BLOCK_XZ);
            if (minX > maxX || minY > maxY || minZ > maxZ) {
                return NO_POI;
            }
            int loSx = (int) (minX >> 4);
            int hiSx = (int) (maxX >> 4);
            int loSy = (int) (minY >> 4);
            int hiSy = (int) (maxY >> 4);
            int loSz = (int) (minZ >> 4);
            int hiSz = (int) (maxZ >> 4);
            long maxDistSq = (long) radius * (long) radius;

            long bestPacked = NO_POI;
            long bestDistSq = Long.MAX_VALUE;

            lock.readLock().lock();
            try {
                if (sectionCount == 0) {
                    return NO_POI;
                }
                long volX = (long) hiSx - loSx + 1L;
                long volY = (long) hiSy - loSy + 1L;
                long volZ = (long) hiSz - loSz + 1L;
                int probeThreshold = Math.max(8, keys.length >>> 1);
                boolean probeDirect = volX <= probeThreshold
                    && volY <= probeThreshold
                    && volZ <= probeThreshold
                    && volX * volY <= probeThreshold
                    && volX * volY * volZ <= probeThreshold;

                if (probeDirect) {
                    for (int sy = loSy; sy <= hiSy; sy++) {
                        for (int sz = loSz; sz <= hiSz; sz++) {
                            for (int sx = loSx; sx <= hiSx; sx++) {
                                int slot = findSlotLocked(dim, packSectionKey(sx, sy, sz));
                                if (slot < 0) {
                                    continue;
                                }
                                PoiSection sec = values[slot];
                                for (int i = 0; i < sec.count; i++) {
                                    if (typeId >= 0 && sec.typeIds[i] != typeId) {
                                        continue;
                                    }
                                    if (requireFreeTicket && sec.freeTickets[i] <= 0) {
                                        continue;
                                    }
                                    long packed = sec.packedPos[i];
                                    long distSq = boundedDistSq(packed, x, y, z, radius, maxDistSq);
                                    if (distSq < 0L) {
                                        continue;
                                    }
                                    if (bestPacked == NO_POI
                                        || distSq < bestDistSq
                                        || (distSq == bestDistSq
                                            && Long.compareUnsigned(packed, bestPacked) < 0)) {
                                        bestDistSq = distSq;
                                        bestPacked = packed;
                                    }
                                }
                            }
                        }
                    }
                } else {
                    for (int s = 0; s < occupied.length; s++) {
                        if (!occupied[s] || dims[s] != dim) {
                            continue;
                        }
                        long k = keys[s];
                        int sx = unpackSectionX(k);
                        if (sx < loSx || sx > hiSx) {
                            continue;
                        }
                        int sz = unpackSectionZ(k);
                        if (sz < loSz || sz > hiSz) {
                            continue;
                        }
                        int sy = unpackSectionY(k);
                        if (sy < loSy || sy > hiSy) {
                            continue;
                        }
                        PoiSection sec = values[s];
                        for (int i = 0; i < sec.count; i++) {
                            if (typeId >= 0 && sec.typeIds[i] != typeId) {
                                continue;
                            }
                            if (requireFreeTicket && sec.freeTickets[i] <= 0) {
                                continue;
                            }
                            long packed = sec.packedPos[i];
                            long distSq = boundedDistSq(packed, x, y, z, radius, maxDistSq);
                            if (distSq < 0L) {
                                continue;
                            }
                            if (bestPacked == NO_POI
                                || distSq < bestDistSq
                                || (distSq == bestDistSq
                                    && Long.compareUnsigned(packed, bestPacked) < 0)) {
                                bestDistSq = distSq;
                                bestPacked = packed;
                            }
                        }
                    }
                }
                return bestPacked;
            } finally {
                lock.readLock().unlock();
            }
        }

        private static long boundedDistSq(long packed, int x, int y, int z, int radius, long maxDistSq) {
            long adx = Math.abs((long) WorldEventGate.unpackX(packed) - x);
            if (adx > radius) {
                return -1L;
            }
            long ady = Math.abs((long) WorldEventGate.unpackY(packed) - y);
            if (ady > radius) {
                return -1L;
            }
            long adz = Math.abs((long) WorldEventGate.unpackZ(packed) - z);
            if (adz > radius) {
                return -1L;
            }
            long dx2 = adx * adx;
            long rem = maxDistSq - dx2;
            if (rem < 0L) {
                return -1L;
            }
            long dy2 = ady * ady;
            if (dy2 > rem) {
                return -1L;
            }
            rem -= dy2;
            long dz2 = adz * adz;
            if (dz2 > rem) {
                return -1L;
            }
            return dx2 + dy2 + dz2;
        }

        private static boolean isInBlockBounds(int x, int y, int z) {
            return x >= MIN_BLOCK_XZ && x <= MAX_BLOCK_XZ
                && y >= MIN_BLOCK_Y && y <= MAX_BLOCK_Y
                && z >= MIN_BLOCK_XZ && z <= MAX_BLOCK_XZ;
        }

        private static boolean isInSectionBounds(int sx, int sy, int sz) {
            return sx >= MIN_SECTION_XZ && sx <= MAX_SECTION_XZ
                && sy >= MIN_SECTION_Y && sy <= MAX_SECTION_Y
                && sz >= MIN_SECTION_XZ && sz <= MAX_SECTION_XZ;
        }

        private static long validateAndPackBlockPos(int x, int y, int z) {
            if (!isInBlockBounds(x, y, z)) {
                throw new IllegalArgumentException(
                    "BlockPos out of 26-26-12 packed range: (" + x + ", " + y + ", " + z + ")");
            }
            long packed = WorldEventGate.packBlockPos(x, y, z);
            if (packed == NO_POI) {
                throw new IllegalArgumentException(
                    "BlockPos collides with NO_POI sentinel: (" + x + ", " + y + ", " + z + ")");
            }
            return packed;
        }

        private void allocateTableLocked(int cap) {
            this.keys = new long[cap];
            this.dims = new int[cap];
            this.occupied = new boolean[cap];
            this.values = new PoiSection[cap];
        }

        private int findSlotLocked(int dim, long secKey) {
            int mask = keys.length - 1;
            int slot = mixSectionDim(dim, secKey) & mask;
            while (occupied[slot]) {
                if (keys[slot] == secKey && dims[slot] == dim) {
                    return slot;
                }
                slot = (slot + 1) & mask;
            }
            return -1;
        }

        private PoiSection getOrCreateSectionLocked(int dim, long secKey) {
            int existing = findSlotLocked(dim, secKey);
            if (existing >= 0) {
                return values[existing];
            }
            if ((sectionCount + 1) * 8 > keys.length * 5) {
                rehashLocked(keys.length << 1);
            }
            int mask = keys.length - 1;
            int slot = mixSectionDim(dim, secKey) & mask;
            while (occupied[slot]) {
                slot = (slot + 1) & mask;
            }
            PoiSection created = new PoiSection();
            occupied[slot] = true;
            keys[slot] = secKey;
            dims[slot] = dim;
            values[slot] = created;
            sectionCount++;
            return created;
        }

        private void removeSlotLocked(int slot) {
            int mask = keys.length - 1;
            int hole = slot;
            int cur = (hole + 1) & mask;
            while (occupied[cur]) {
                int home = mixSectionDim(dims[cur], keys[cur]) & mask;
                if (((cur - hole) & mask) <= ((cur - home) & mask)) {
                    keys[hole] = keys[cur];
                    dims[hole] = dims[cur];
                    values[hole] = values[cur];
                    hole = cur;
                }
                cur = (cur + 1) & mask;
            }
            occupied[hole] = false;
            values[hole] = null;
            sectionCount--;
        }

        private void rehashLocked(int newCap) {
            long[] oldKeys = this.keys;
            int[] oldDims = this.dims;
            boolean[] oldOcc = this.occupied;
            PoiSection[] oldVals = this.values;
            allocateTableLocked(newCap);
            int mask = newCap - 1;
            for (int i = 0; i < oldOcc.length; i++) {
                if (oldOcc[i]) {
                    int slot = mixSectionDim(oldDims[i], oldKeys[i]) & mask;
                    while (occupied[slot]) {
                        slot = (slot + 1) & mask;
                    }
                    occupied[slot] = true;
                    keys[slot] = oldKeys[i];
                    dims[slot] = oldDims[i];
                    values[slot] = oldVals[i];
                }
            }
        }

        private static int mixSectionDim(int dim, long secKey) {
            long h = secKey ^ (((long) dim) * 0x9E3779B97F4A7C15L);
            h = (h ^ (h >>> 30)) * 0xBF58476D1CE4E5B9L;
            h = (h ^ (h >>> 27)) * 0x94D049BB133111EBL;
            h ^= (h >>> 31);
            return (int) (h ^ (h >>> 32));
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
    }

    /**
     * Zero-{@code Stream} POI lookup adapter supporting a pluggable {@link PoiStore} fast path
     * and an optional {@link SymbolTable}-bound reflective {@code PoiManager} fallback for
     * Minecraft 1.21.1 and 26.1.2.
     */
    public static final class PoiLookupAdapter {
        private volatile PoiStore store;
        private volatile PoiReflectiveBinding binding;
        private volatile HostDiagRing diag;

        /** Creates an empty adapter with no {@link PoiStore} or reflective bindings. */
        public PoiLookupAdapter() {
        }

        /** Creates an adapter backed by {@code initialStore} (may be {@code null}). */
        public PoiLookupAdapter(PoiStore initialStore) {
            this.store = initialStore;
        }

        /** Sets (or clears when {@code null}) the pluggable {@link PoiStore}. */
        public void setStore(PoiStore store) {
            this.store = store;
        }

        /** Returns the currently installed {@link PoiStore}, or {@code null}. */
        public PoiStore store() {
            return store;
        }

        /** Returns {@code true} when reflective {@code PoiManager.findClosest} handles are bound. */
        public boolean isReflectiveBound() {
            return binding != null;
        }

        /** Clears reflective {@code PoiManager} bindings without touching the pluggable store. */
        public void clearBindings() {
            this.binding = null;
            this.diag = null;
        }

        /**
         * Resolves reflective {@code PoiManager}, {@code PoiManager$Occupancy}, and
         * {@code BlockPos} handles from {@code symbols}. Returns {@code false} cleanly when
         * unavailable (for example on Minecraft 1.7.10).
         */
        public boolean bindSymbols(
            SymbolTable symbols,
            ClassLoader loader,
            MethodHandles.Lookup lookup,
            HostDiagRing diagRing
        ) {
            Objects.requireNonNull(symbols, "symbols");
            Objects.requireNonNull(lookup, "lookup");
            this.diag = diagRing;
            if (symbols.mcCode() > 0 && symbols.mcCode() < MC_FLATTENING_CODE) {
                this.binding = null;
                return false;
            }
            ClassLoader effectiveLoader =
                loader != null ? loader : PoiLookupAdapter.class.getClassLoader();
            PoiReflectiveBinding resolved =
                PoiReflectiveBinding.tryBind(symbols, effectiveLoader, lookup, diagRing);
            this.binding = resolved;
            return resolved != null;
        }

        /**
         * Queries the installed {@link PoiStore} for the nearest POI matching the given arguments.
         *
         * <p>Zero heap allocations and zero {@code Stream} usage on the fast path. Returns
         * {@link VesselSimIoBridge#NO_POI} when {@code radius < 0}, when no store is installed,
         * on miss, or if the store throws (the error is reported via {@link MarrowBridge#errorSink}
         * and never swallowed silently).
         */
        public long findNearestPacked(
            int dim,
            int x,
            int y,
            int z,
            int radius,
            int typeId,
            boolean requireFreeTicket
        ) {
            POI_LOOKUPS.incrementAndGet();
            if (radius < 0) {
                return NO_POI;
            }
            PoiStore active = this.store;
            if (active == null) {
                return NO_POI;
            }
            try {
                return active.findNearestPacked(dim, x, y, z, radius, typeId, requireFreeTicket);
            } catch (Throwable t) {
                rethrowIfVmError(t);
                reportError("PoiStore.findNearestPacked", t, this.diag);
                return NO_POI;
            }
        }

        /**
         * Queries the installed {@link PoiStore} first; when no store is installed, falls back to
         * the {@link SymbolTable}-bound {@code PoiManager.findClosest} method using
         * {@code typePredicate} (or an always-true predicate when {@code typePredicate == null &&
         * typeId < 0}).
         *
         * <p>When {@code store == null}, {@code typePredicate == null}, and {@code typeId >= 0},
         * returns {@link VesselSimIoBridge#NO_POI} because a numeric {@code typeId} cannot be
         * matched against vanilla {@code Holder<PoiType>} instances without a predicate.
         */
        public long findNearestPacked(
            Object poiManager,
            Predicate<Object> typePredicate,
            int dim,
            int x,
            int y,
            int z,
            int radius,
            int typeId,
            boolean requireFreeTicket
        ) {
            POI_LOOKUPS.incrementAndGet();
            if (radius < 0) {
                return NO_POI;
            }
            PoiStore active = this.store;
            if (active != null) {
                try {
                    return active.findNearestPacked(
                        dim, x, y, z, radius, typeId, requireFreeTicket);
                } catch (Throwable t) {
                    rethrowIfVmError(t);
                    reportError("PoiStore.findNearestPacked", t, this.diag);
                    return NO_POI;
                }
            }
            PoiReflectiveBinding ref = this.binding;
            if (ref == null || poiManager == null || !ref.poiManagerClass.isInstance(poiManager)) {
                return NO_POI;
            }
            Object predicate = typePredicate;
            if (predicate == null) {
                if (typeId >= 0) {
                    return NO_POI;
                }
                predicate = ALWAYS_TRUE_PREDICATE;
            }
            Object occupancy = requireFreeTicket ? ref.occHasSpace : ref.occAny;
            try {
                Object origin = ref.blockPosCtor.invokeExact(x, y, z);
                Object optObj = ref.findClosest.invokeExact(
                    poiManager, predicate, origin, radius, occupancy);
                if (!(optObj instanceof Optional<?>)) {
                    return NO_POI;
                }
                Optional<?> opt = (Optional<?>) optObj;
                if (!opt.isPresent()) {
                    return NO_POI;
                }
                Object foundPos = opt.get();
                if (!ref.blockPosClass.isInstance(foundPos)) {
                    return NO_POI;
                }
                return (long) ref.blockPosAsLong.invokeExact(foundPos);
            } catch (Throwable t) {
                rethrowIfVmError(t);
                reportError("PoiManager.findClosest", t, this.diag);
                return NO_POI;
            }
        }
    }

    // -------------------------------------------------------------------------
    // 3. ServerLevel.tickChunk empty-section skip
    // -------------------------------------------------------------------------

    /**
     * Bounded, zero-allocation striped primitive cache of per-section {@code nonEmptyTickableCount}
     * with an optional {@link SymbolTable}-bound reflective fallback for
     * {@code LevelChunkSection.isRandomlyTicking()} (1.21.1/26.1.2) and
     * {@code ExtendedBlockStorage.getNeedsRandomTick()} (1.7.10).
     *
     * <p>Every slot stores exact 128-bit {@code (dim, sx, sy, sz)} coordinates so cross-dimension
     * and extreme-coordinate aliasing is impossible. All skip decisions delegate through
     * {@link VesselPatchHooks#shouldRandomTickSection(int)}; unknown entries always fail open
     * ({@code true}).
     */
    public static final class ChunkTickSkipper {
        /** Sentinel returned when a chunk section is not currently cached. */
        public static final int UNKNOWN_COUNT = -1;
        /** Default number of independent lock stripes (power of two). */
        public static final int DEFAULT_STRIPES = 64;
        /** Default number of 4-way sets per stripe (power of two). */
        public static final int DEFAULT_SETS_PER_STRIPE = 64;
        /** Associativity per cache set. */
        public static final int WAYS = 4;
        /** Maximum allowed lock stripe count. */
        public static final int MAX_STRIPES = 1024;
        /** Maximum allowed 4-way sets per stripe. */
        public static final int MAX_SETS_PER_STRIPE = 4096;

        private final Stripe[] stripes;
        private final int stripeMask;
        private final int capacity;
        private volatile SectionTickBinding binding;
        private volatile HostDiagRing diag;

        private static final class Stripe {
            final int setMask;
            final int totalSlots;
            final int[] dims;
            final int[] sxs;
            final int[] sys;
            final int[] szs;
            final int[] counts;
            final byte[] victims;
            int occupied;
            long invalidationGen;

            Stripe(int setsPerStripe) {
                this.setMask = setsPerStripe - 1;
                this.totalSlots = setsPerStripe * WAYS;
                this.dims = new int[totalSlots];
                this.sxs = new int[totalSlots];
                this.sys = new int[totalSlots];
                this.szs = new int[totalSlots];
                this.counts = new int[totalSlots];
                this.victims = new byte[setsPerStripe];
                Arrays.fill(this.counts, UNKNOWN_COUNT);
            }

            synchronized int get(int dim, int sx, int sy, int sz, int setIdx) {
                return getLocked(dim, sx, sy, sz, setIdx);
            }

            int getLocked(int dim, int sx, int sy, int sz, int setIdx) {
                int base = (setIdx & setMask) * WAYS;
                for (int i = 0; i < WAYS; i++) {
                    int slot = base + i;
                    int c = counts[slot];
                    if (c != UNKNOWN_COUNT
                        && dims[slot] == dim
                        && sxs[slot] == sx
                        && sys[slot] == sy
                        && szs[slot] == sz) {
                        return c;
                    }
                }
                return UNKNOWN_COUNT;
            }

            synchronized void put(int dim, int sx, int sy, int sz, int setIdx, int count) {
                invalidationGen++;
                putLocked(dim, sx, sy, sz, setIdx, count);
            }

            synchronized boolean putIfGeneration(
                int dim, int sx, int sy, int sz, int setIdx, int count, long expectedGen
            ) {
                if (invalidationGen != expectedGen) {
                    return false;
                }
                invalidationGen++;
                putLocked(dim, sx, sy, sz, setIdx, count);
                return true;
            }

            synchronized void bumpGeneration() {
                invalidationGen++;
            }

            private void putLocked(int dim, int sx, int sy, int sz, int setIdx, int count) {
                int set = setIdx & setMask;
                int base = set * WAYS;
                int freeSlot = -1;
                for (int i = 0; i < WAYS; i++) {
                    int slot = base + i;
                    int c = counts[slot];
                    if (c == UNKNOWN_COUNT) {
                        if (freeSlot < 0) {
                            freeSlot = slot;
                        }
                    } else if (dims[slot] == dim
                        && sxs[slot] == sx
                        && sys[slot] == sy
                        && szs[slot] == sz) {
                        counts[slot] = count;
                        return;
                    }
                }
                int target;
                if (freeSlot >= 0) {
                    target = freeSlot;
                    occupied++;
                } else {
                    int v = victims[set] & (WAYS - 1);
                    victims[set] = (byte) ((v + 1) & (WAYS - 1));
                    target = base + v;
                }
                dims[target] = dim;
                sxs[target] = sx;
                sys[target] = sy;
                szs[target] = sz;
                counts[target] = count;
            }

            synchronized boolean remove(int dim, int sx, int sy, int sz, int setIdx) {
                invalidationGen++;
                int base = (setIdx & setMask) * WAYS;
                for (int i = 0; i < WAYS; i++) {
                    int slot = base + i;
                    if (counts[slot] != UNKNOWN_COUNT
                        && dims[slot] == dim
                        && sxs[slot] == sx
                        && sys[slot] == sy
                        && szs[slot] == sz) {
                        counts[slot] = UNKNOWN_COUNT;
                        occupied--;
                        return true;
                    }
                }
                return false;
            }

            synchronized int removeChunk(int dim, int cx, int cz) {
                invalidationGen++;
                if (occupied == 0) {
                    return 0;
                }
                int removed = 0;
                for (int slot = 0; slot < totalSlots; slot++) {
                    if (counts[slot] != UNKNOWN_COUNT
                        && dims[slot] == dim
                        && sxs[slot] == cx
                        && szs[slot] == cz) {
                        counts[slot] = UNKNOWN_COUNT;
                        occupied--;
                        removed++;
                    }
                }
                return removed;
            }

            synchronized int removeWorld(int dim) {
                invalidationGen++;
                if (occupied == 0) {
                    return 0;
                }
                int removed = 0;
                for (int slot = 0; slot < totalSlots; slot++) {
                    if (counts[slot] != UNKNOWN_COUNT && dims[slot] == dim) {
                        counts[slot] = UNKNOWN_COUNT;
                        occupied--;
                        removed++;
                    }
                }
                return removed;
            }

            synchronized void clear() {
                invalidationGen++;
                if (occupied == 0) {
                    return;
                }
                Arrays.fill(counts, UNKNOWN_COUNT);
                Arrays.fill(victims, (byte) 0);
                occupied = 0;
            }

            synchronized int occupied() {
                return occupied;
            }
        }

        /** Creates a skipper with {@link #DEFAULT_STRIPES} stripes and {@link #DEFAULT_SETS_PER_STRIPE} sets per stripe. */
        public ChunkTickSkipper() {
            this(DEFAULT_STRIPES, DEFAULT_SETS_PER_STRIPE);
        }

        /**
         * Creates a skipper with explicit power-of-two {@code stripeCount} and {@code setsPerStripe}.
         */
        public ChunkTickSkipper(int stripeCount, int setsPerStripe) {
            if (!isPowerOfTwoInRange(stripeCount, MAX_STRIPES)) {
                throw new IllegalArgumentException(
                    "stripeCount must be a power of two in [1, " + MAX_STRIPES + "], got " + stripeCount);
            }
            if (!isPowerOfTwoInRange(setsPerStripe, MAX_SETS_PER_STRIPE)) {
                throw new IllegalArgumentException(
                    "setsPerStripe must be a power of two in [1, " + MAX_SETS_PER_STRIPE
                        + "], got " + setsPerStripe);
            }
            this.stripes = new Stripe[stripeCount];
            for (int i = 0; i < stripeCount; i++) {
                this.stripes[i] = new Stripe(setsPerStripe);
            }
            this.stripeMask = stripeCount - 1;
            this.capacity = stripeCount * setsPerStripe * WAYS;
        }

        /** Returns total slot capacity across all stripes. */
        public int capacity() {
            return capacity;
        }

        /** Returns the number of cached sections currently held across all stripes. */
        public int cachedSectionCount() {
            int sum = 0;
            for (int i = 0; i < stripes.length; i++) {
                sum += stripes[i].occupied();
            }
            return sum;
        }

        /** Returns {@code true} when reflective section-tick probing handles are bound. */
        public boolean isReflectiveBound() {
            return binding != null;
        }

        /** Clears reflective section-tick bindings without touching cached counts. */
        public void clearBindings() {
            this.binding = null;
            this.diag = null;
            bumpAllGenerations();
        }

        private void bumpAllGenerations() {
            for (int i = 0; i < stripes.length; i++) {
                stripes[i].bumpGeneration();
            }
        }

        /**
         * Binds reflective section-tick handles from {@code symbols}
         * ({@code ExtendedBlockStorage} for 1.7.10, {@code LevelChunkSection} for 1.21.1/26.1.2).
         */
        public boolean bindSymbols(
            SymbolTable symbols,
            ClassLoader loader,
            MethodHandles.Lookup lookup,
            HostDiagRing diagRing
        ) {
            Objects.requireNonNull(symbols, "symbols");
            Objects.requireNonNull(lookup, "lookup");
            this.diag = diagRing;
            ClassLoader effectiveLoader =
                loader != null ? loader : ChunkTickSkipper.class.getClassLoader();
            SectionTickBinding resolved =
                SectionTickBinding.tryBind(symbols, effectiveLoader, lookup, diagRing);
            this.binding = resolved;
            bumpAllGenerations();
            return resolved != null;
        }

        /**
         * Stores {@code nonEmptyTickableCount} for section {@code (dim, sx, sy, sz)}.
         *
         * <p>Negative values are treated as unknown and invalidate any cached entry so an unknown
         * section can never be mistaken for an empty ({@code 0}) section.
         */
        public void recordSectionTickableCount(
            int dim,
            int sx,
            int sy,
            int sz,
            int nonEmptyTickableCount
        ) {
            if (nonEmptyTickableCount < 0) {
                onSectionDirty(dim, sx, sy, sz);
                return;
            }
            int chunkHash = mixChunk(dim, sx, sz);
            int setHash = mixSection(chunkHash, sy);
            stripes[chunkHash & stripeMask].put(dim, sx, sy, sz, setHash, nonEmptyTickableCount);
        }

        /** Convenience wrapper recording {@code 1} when {@code randomlyTicking} is {@code true}, else {@code 0}. */
        public void recordSectionRandomTicking(
            int dim,
            int sx,
            int sy,
            int sz,
            boolean randomlyTicking
        ) {
            recordSectionTickableCount(dim, sx, sy, sz, randomlyTicking ? 1 : 0);
        }

        /** Returns the cached {@code nonEmptyTickableCount}, or {@link #UNKNOWN_COUNT} ({@code -1}). */
        public int getCachedTickableCount(int dim, int sx, int sy, int sz) {
            int chunkHash = mixChunk(dim, sx, sz);
            int setHash = mixSection(chunkHash, sy);
            return stripes[chunkHash & stripeMask].get(dim, sx, sy, sz, setHash);
        }

        /**
         * Returns {@code true} if section {@code (dim, sx, sy, sz)} should execute random ticks,
         * or {@code false} when it is known empty and {@link VesselPatchHooks} permits skipping.
         *
         * <p>Unknown sections always fail open ({@code true}).
         */
        public boolean shouldRandomTickSection(int dim, int sx, int sy, int sz) {
            if (!VesselPatchHooks.ENABLED
                || !VesselPatchHooks.isFeatureEnabled(VesselPatchHooks.MASK_RANDOM_TICK)) {
                return true;
            }
            int count = getCachedTickableCount(dim, sx, sy, sz);
            if (count == UNKNOWN_COUNT) {
                return true;
            }
            return delegateToPatchHooks(count);
        }

        /**
         * Returns {@code true} if section {@code (dim, sx, sy, sz)} should execute random ticks.
         * On a cache miss when {@code chunkSection} is non-null and reflective bindings are
         * installed, probes {@code isRandomlyTicking()} / {@code getNeedsRandomTick()} via
         * {@link SymbolTable} and caches the result. Unknown or errored probes fail open
         * ({@code true}).
         */
        public boolean shouldRandomTickSection(
            int dim,
            int sx,
            int sy,
            int sz,
            Object chunkSection
        ) {
            if (!VesselPatchHooks.ENABLED
                || !VesselPatchHooks.isFeatureEnabled(VesselPatchHooks.MASK_RANDOM_TICK)) {
                return true;
            }
            int chunkHash = mixChunk(dim, sx, sz);
            int setHash = mixSection(chunkHash, sy);
            Stripe stripe = stripes[chunkHash & stripeMask];
            int count;
            long probeGen;
            synchronized (stripe) {
                count = stripe.getLocked(dim, sx, sy, sz, setHash);
                probeGen = stripe.invalidationGen;
            }
            if (count == UNKNOWN_COUNT) {
                if (chunkSection == null) {
                    return true;
                }
                count = probeSection(chunkSection);
                if (count == UNKNOWN_COUNT) {
                    return true;
                }
                if (!stripe.putIfGeneration(dim, sx, sy, sz, setHash, count, probeGen)) {
                    return true;
                }
            }
            return delegateToPatchHooks(count);
        }

        /** Evicts cached state for section {@code (dim, sx, sy, sz)}. */
        public boolean onSectionDirty(int dim, int sx, int sy, int sz) {
            int chunkHash = mixChunk(dim, sx, sz);
            int setHash = mixSection(chunkHash, sy);
            return stripes[chunkHash & stripeMask].remove(dim, sx, sy, sz, setHash);
        }

        /** Evicts all cached sections belonging to chunk column {@code (dim, cx, cz)}. */
        public int onChunkUnload(int dim, int cx, int cz) {
            int chunkHash = mixChunk(dim, cx, cz);
            return stripes[chunkHash & stripeMask].removeChunk(dim, cx, cz);
        }

        /** Evicts all cached sections belonging to dimension {@code dim}. */
        public int onWorldUnload(int dim) {
            int removed = 0;
            for (int i = 0; i < stripes.length; i++) {
                removed += stripes[i].removeWorld(dim);
            }
            return removed;
        }

        /** Clears all cached entries across every stripe. */
        public void clear() {
            for (int i = 0; i < stripes.length; i++) {
                stripes[i].clear();
            }
        }

        private boolean delegateToPatchHooks(int count) {
            boolean shouldTick = VesselPatchHooks.shouldRandomTickSection(count);
            if (!shouldTick) {
                TICK_SECTIONS_SKIPPED.incrementAndGet();
            }
            return shouldTick;
        }

        private int probeSection(Object chunkSection) {
            SectionTickBinding ref = this.binding;
            if (ref == null || !ref.sectionClass.isInstance(chunkSection)) {
                return UNKNOWN_COUNT;
            }
            try {
                if (ref.isRandomlyTicking != null) {
                    boolean ticking = (boolean) ref.isRandomlyTicking.invokeExact(chunkSection);
                    if (!ticking) {
                        return 0;
                    }
                    int count = readOptionalCounts(ref, chunkSection);
                    return count > 0 ? count : 1;
                }
                return readOptionalCounts(ref, chunkSection);
            } catch (Throwable t) {
                rethrowIfVmError(t);
                reportError("ChunkTickSkipper.probeSection", t, this.diag);
                return UNKNOWN_COUNT;
            }
        }

        private static int readOptionalCounts(SectionTickBinding ref, Object chunkSection)
            throws Throwable {
            if (ref.tickingBlockCount == null && ref.tickingFluidCount == null) {
                return UNKNOWN_COUNT;
            }
            if (ref.requiresBothCounts
                && (ref.tickingBlockCount == null || ref.tickingFluidCount == null)) {
                return UNKNOWN_COUNT;
            }
            int blocks = ref.tickingBlockCount != null
                ? (int) ref.tickingBlockCount.invokeExact(chunkSection)
                : 0;
            int fluids = ref.tickingFluidCount != null
                ? (int) ref.tickingFluidCount.invokeExact(chunkSection)
                : 0;
            if (blocks < 0 || fluids < 0) {
                return UNKNOWN_COUNT;
            }
            long sum = (long) blocks + (long) fluids;
            return sum > Integer.MAX_VALUE ? Integer.MAX_VALUE : (int) sum;
        }
    }

    // -------------------------------------------------------------------------
    // 4. IOWorker parallel deflate/inflate bridge
    // -------------------------------------------------------------------------

    /**
     * Vanilla Anvil {@code .mca} chunk codec and parallel read/decode bridge wrapping
     * {@link VesselChunkIoPool}.
     *
     * <p>Dispatches the canonical {@code .mca} sector compression-type byte ({@code 1 = GZIP},
     * {@code 2 = ZLIB}, {@code 3 = UNCOMPRESSED}), rejects every unknown type with
     * {@link IllegalArgumentException}, and enforces a strict {@value #MAX_CHUNK_BYTES} (4 MiB)
     * payload ceiling against compression bombs.
     */
    public static final class ChunkCodecBridge implements AutoCloseable {
        /** Canonical Anvil GZIP scheme ({@code 1}). */
        public static final int TYPE_GZIP = COMPRESSION_GZIP;
        /** Canonical Anvil Zlib scheme ({@code 2}). */
        public static final int TYPE_ZLIB = COMPRESSION_ZLIB;
        /** Canonical Anvil uncompressed scheme ({@code 3}). */
        public static final int TYPE_UNCOMPRESSED = COMPRESSION_UNCOMPRESSED;
        /** Hard 4 MiB payload cap matching {@link VesselSimIoBridge#MAX_CHUNK_BYTES}. */
        public static final int MAX_BYTES = MAX_CHUNK_BYTES;

        private final Object poolLock = new Object();
        private final boolean ownsPool;
        private volatile VesselChunkIoPool pool;
        private volatile boolean closed;

        /**
         * Creates a bridge whose owned {@link VesselChunkIoPool} is instantiated lazily on the
         * first asynchronous submission (synchronous decode/encode spawns zero worker threads).
         */
        public ChunkCodecBridge() {
            this.pool = null;
            this.ownsPool = true;
        }

        /**
         * Creates a bridge wrapping an externally managed {@link VesselChunkIoPool}. Calling
         * {@link #close()} or {@link #shutdown(long)} does not shut down the supplied pool.
         */
        public ChunkCodecBridge(VesselChunkIoPool pool) {
            this(Objects.requireNonNull(pool, "pool"), false);
        }

        private ChunkCodecBridge(VesselChunkIoPool pool, boolean ownsPool) {
            this.pool = pool;
            this.ownsPool = ownsPool;
        }

        /**
         * Creates a bridge that takes ownership of {@code pool} and shuts it down on
         * {@link #close()} or {@link #shutdown(long)}.
         */
        public static ChunkCodecBridge owning(VesselChunkIoPool pool) {
            return new ChunkCodecBridge(Objects.requireNonNull(pool, "pool"), true);
        }

        /**
         * Maps a vanilla Anvil {@code .mca} compression-type byte ({@code 1}, {@code 2}, or
         * {@code 3}) to its {@link Compression} enum value.
         *
         * @throws IllegalArgumentException for any compression type other than 1, 2, or 3
         */
        public static Compression toPoolCompression(int compressionType) {
            if (compressionType == TYPE_GZIP) {
                return Compression.GZIP;
            }
            if (compressionType == TYPE_ZLIB) {
                return Compression.ZLIB;
            }
            if (compressionType == TYPE_UNCOMPRESSED) {
                return Compression.NONE;
            }
            throw new IllegalArgumentException(
                "Unsupported Anvil chunk compression type: " + compressionType);
        }

        /** Decodes a full payload array with the given Anvil compression-type byte and 4 MiB cap. */
        public static byte[] decodeChunk(byte compressionType, byte[] payload)
            throws DataFormatException {
            Objects.requireNonNull(payload, "payload");
            return decodeChunk(compressionType & 0xFF, payload, 0, payload.length, MAX_BYTES);
        }

        /** Decodes a full payload array with the given Anvil compression type and 4 MiB cap. */
        public static byte[] decodeChunk(int compressionType, byte[] payload)
            throws DataFormatException {
            Objects.requireNonNull(payload, "payload");
            return decodeChunk(compressionType, payload, 0, payload.length, MAX_BYTES);
        }

        /** Decodes a payload slice with the given Anvil compression type and 4 MiB cap. */
        public static byte[] decodeChunk(
            int compressionType,
            byte[] payload,
            int offset,
            int length
        ) throws DataFormatException {
            return decodeChunk(compressionType, payload, offset, length, MAX_BYTES);
        }

        /**
         * Decodes a payload slice using the specified Anvil compression type and an explicit
         * {@code maxOutputBytes} cap in {@code [0, MAX_CHUNK_BYTES]}.
         *
         * @throws IllegalArgumentException if {@code compressionType} is unsupported or
         *     {@code maxOutputBytes} is outside {@code [0, MAX_CHUNK_BYTES]}
         * @throws DataFormatException if the stream is corrupt, truncated, or exceeds the cap
         */
        public static byte[] decodeChunk(
            int compressionType,
            byte[] payload,
            int offset,
            int length,
            int maxOutputBytes
        ) throws DataFormatException {
            Compression comp = toPoolCompression(compressionType);
            validateSlice(payload, offset, length);
            validateMaxBytes(maxOutputBytes);
            byte[] decoded;
            if (comp == Compression.GZIP) {
                decoded = VesselChunkIoPool.decompressChunkGzip(
                    payload, offset, length, maxOutputBytes);
            } else if (comp == Compression.ZLIB) {
                decoded = VesselChunkIoPool.decompressChunkZlib(
                    payload, offset, length, maxOutputBytes);
            } else {
                if (length > maxOutputBytes) {
                    throw new DataFormatException(
                        "Uncompressed chunk exceeds maxOutputBytes ("
                            + maxOutputBytes + "): " + length);
                }
                decoded = length == 0
                    ? EMPTY_BYTES
                    : Arrays.copyOfRange(payload, offset, offset + length);
            }
            CHUNKS_DECODED.incrementAndGet();
            return decoded;
        }

        /**
         * Decodes an Anvil sector body whose leading byte is the compression type
         * ({@code [typeByte, payload...]}).
         */
        public static byte[] decodeSector(byte[] sector) throws DataFormatException {
            Objects.requireNonNull(sector, "sector");
            return decodeSector(sector, 0, sector.length, MAX_BYTES);
        }

        /**
         * Decodes an Anvil sector slice whose leading byte is the compression type
         * ({@code [typeByte, payload...]}).
         */
        public static byte[] decodeSector(
            byte[] sector,
            int offset,
            int length,
            int maxOutputBytes
        ) throws DataFormatException {
            validateSlice(sector, offset, length);
            if (length < 1) {
                throw new IllegalArgumentException(
                    "Anvil chunk sector must contain at least 1 compression-type byte");
            }
            int type = sector[offset] & 0xFF;
            return decodeChunk(type, sector, offset + 1, length - 1, maxOutputBytes);
        }

        /** Compresses {@code raw} to RFC 1950 Zlib at {@link Deflater#DEFAULT_COMPRESSION}. */
        public static byte[] encodeChunkZlib(byte[] raw) {
            Objects.requireNonNull(raw, "raw");
            return encodeChunkZlib(raw, 0, raw.length, Deflater.DEFAULT_COMPRESSION);
        }

        /** Compresses a slice of {@code raw} to RFC 1950 Zlib, enforcing {@link #MAX_BYTES}. */
        public static byte[] encodeChunkZlib(byte[] raw, int offset, int length, int level) {
            validateSlice(raw, offset, length);
            validateEncodeLength(length);
            byte[] encoded = VesselChunkIoPool.compressChunkZlib(raw, offset, length, level);
            CHUNKS_ENCODED.incrementAndGet();
            return encoded;
        }

        /** Compresses {@code raw} to RFC 1952 GZIP, enforcing {@link #MAX_BYTES}. */
        public static byte[] encodeChunkGzip(byte[] raw) {
            Objects.requireNonNull(raw, "raw");
            return encodeChunkGzip(raw, 0, raw.length);
        }

        /** Compresses a slice of {@code raw} to RFC 1952 GZIP, enforcing {@link #MAX_BYTES}. */
        public static byte[] encodeChunkGzip(byte[] raw, int offset, int length) {
            validateSlice(raw, offset, length);
            validateEncodeLength(length);
            ByteArrayOutputStream baos = new ByteArrayOutputStream(Math.max(32, Math.min(length, 65_536)));
            try (GZIPOutputStream gz = new GZIPOutputStream(baos)) {
                gz.write(raw, offset, length);
            } catch (IOException e) {
                throw new IllegalStateException("In-memory GZIP compression failed", e);
            }
            CHUNKS_ENCODED.incrementAndGet();
            return baos.toByteArray();
        }

        /**
         * Encodes {@code raw[offset..offset+length)} using Anvil compression type {@code 1},
         * {@code 2}, or {@code 3}, enforcing {@link #MAX_BYTES}.
         */
        public static byte[] encodeChunk(
            int compressionType,
            byte[] raw,
            int offset,
            int length,
            int level
        ) {
            Compression comp = toPoolCompression(compressionType);
            if (comp == Compression.ZLIB) {
                return encodeChunkZlib(raw, offset, length, level);
            }
            if (comp == Compression.GZIP) {
                return encodeChunkGzip(raw, offset, length);
            }
            validateSlice(raw, offset, length);
            validateEncodeLength(length);
            byte[] copy = length == 0
                ? EMPTY_BYTES
                : Arrays.copyOfRange(raw, offset, offset + length);
            CHUNKS_ENCODED.incrementAndGet();
            return copy;
        }

        /** Encodes {@code raw} prefixed with its 1-byte Anvil compression-type header. */
        public static byte[] encodeSector(int compressionType, byte[] raw) {
            Objects.requireNonNull(raw, "raw");
            byte[] body = encodeChunk(
                compressionType, raw, 0, raw.length, Deflater.DEFAULT_COMPRESSION);
            byte[] sector = new byte[1 + body.length];
            sector[0] = (byte) compressionType;
            System.arraycopy(body, 0, sector, 1, body.length);
            return sector;
        }

        /** Returns the backing pool, or {@code null} if this bridge owns a lazy unstarted pool. */
        public VesselChunkIoPool pool() {
            return pool;
        }

        /** Returns {@code true} if {@link #shutdown(long)} or {@link #close()} has been called. */
        public boolean isClosed() {
            return closed;
        }

        /**
         * Submits an asynchronous read-and-decode at {@link VesselChunkIoPool#PRIORITY_NORMAL}
         * with the default {@link #MAX_BYTES} (4 MiB) cap.
         */
        public CompletableFuture<byte[]> submitReadAndDecode(
            int dim,
            int cx,
            int cz,
            int compressionType,
            Callable<byte[]> rawLoader
        ) {
            return submitReadAndDecode(
                dim, cx, cz, VesselChunkIoPool.PRIORITY_NORMAL, compressionType, MAX_BYTES, rawLoader);
        }

        /**
         * Submits an asynchronous read-and-decode at {@code priorityTier} with the default
         * {@link #MAX_BYTES} (4 MiB) cap.
         */
        public CompletableFuture<byte[]> submitReadAndDecode(
            int dim,
            int cx,
            int cz,
            int priorityTier,
            int compressionType,
            Callable<byte[]> rawLoader
        ) {
            return submitReadAndDecode(
                dim, cx, cz, priorityTier, compressionType, MAX_BYTES, rawLoader);
        }

        /**
         * Submits an asynchronous read-and-decompress task via
         * {@link VesselChunkIoPool#submitReadAndDecompress}.
         */
        public CompletableFuture<byte[]> submitReadAndDecode(
            int dim,
            int cx,
            int cz,
            int priorityTier,
            int compressionType,
            int maxOutputBytes,
            final Callable<byte[]> rawLoader
        ) {
            Compression comp = toPoolCompression(compressionType);
            Objects.requireNonNull(rawLoader, "rawLoader");
            validateMaxBytes(maxOutputBytes);
            VesselChunkIoPool active = acquirePoolOrNull();
            if (active == null) {
                return failedFuture(new RejectedExecutionException("ChunkCodecBridge is closed"));
            }
            final AtomicBoolean loaderRan = new AtomicBoolean(false);
            final CompletableFuture<byte[]> upstream = active.submitReadAndDecompress(
                dim,
                cx,
                cz,
                priorityTier,
                comp,
                maxOutputBytes,
                new Callable<byte[]>() {
                    @Override
                    public byte[] call() throws Exception {
                        loaderRan.set(true);
                        return rawLoader.call();
                    }
                }
            );
            final CompletableFuture<byte[]> tracked = new CompletableFuture<byte[]>();
            upstream.whenComplete(new BiConsumer<byte[], Throwable>() {
                @Override
                public void accept(byte[] bytes, Throwable err) {
                    if (err != null) {
                        if (err instanceof CancellationException || upstream.isCancelled()) {
                            tracked.cancel(false);
                        } else {
                            Throwable cause = (err instanceof CompletionException && err.getCause() != null)
                                ? err.getCause()
                                : err;
                            tracked.completeExceptionally(cause);
                        }
                        return;
                    }
                    if (bytes != null && loaderRan.get()) {
                        CHUNKS_DECODED.incrementAndGet();
                    }
                    tracked.complete(bytes);
                }
            });
            return tracked;
        }

        /**
         * Submits an asynchronous read-and-decode task for a framed Anvil sector at
         * {@link VesselChunkIoPool#PRIORITY_NORMAL}.
         */
        public CompletableFuture<byte[]> submitReadAndDecodeSector(
            int dim,
            int cx,
            int cz,
            Callable<byte[]> sectorLoader
        ) {
            return submitReadAndDecodeSector(
                dim, cx, cz, VesselChunkIoPool.PRIORITY_NORMAL, sectorLoader);
        }

        /**
         * Submits an asynchronous read-and-decode task whose loader returns a framed Anvil sector
         * ({@code [typeByte, payload...]}) or {@code null} when absent.
         */
        public CompletableFuture<byte[]> submitReadAndDecodeSector(
            int dim,
            int cx,
            int cz,
            int priorityTier,
            final Callable<byte[]> sectorLoader
        ) {
            Objects.requireNonNull(sectorLoader, "sectorLoader");
            VesselChunkIoPool active = acquirePoolOrNull();
            if (active == null) {
                return failedFuture(new RejectedExecutionException("ChunkCodecBridge is closed"));
            }
            return active.submit(dim, cx, cz, priorityTier, new Callable<byte[]>() {
                @Override
                public byte[] call() throws Exception {
                    byte[] sector = sectorLoader.call();
                    if (sector == null) {
                        return null;
                    }
                    return decodeSector(sector);
                }
            });
        }

        /** Cancels a queued chunk load for {@code (dim, cx, cz)} on the backing pool, if any. */
        public boolean cancel(int dim, int cx, int cz) {
            VesselChunkIoPool active = this.pool;
            return active != null && active.cancel(dim, cx, cz);
        }

        /** Cancels queued and running chunk loads for {@code dim} on the backing pool, if any. */
        public int onWorldUnload(int dim) {
            VesselChunkIoPool active = this.pool;
            return active != null ? active.onWorldUnload(dim) : 0;
        }

        /** Marks this bridge closed and shuts down the backing pool if owned by this bridge. */
        public boolean shutdown(long timeoutMs) {
            VesselChunkIoPool toStop = null;
            synchronized (poolLock) {
                closed = true;
                if (ownsPool) {
                    toStop = pool;
                }
            }
            return toStop == null || toStop.shutdown(timeoutMs);
        }

        @Override
        public void close() {
            shutdown(VesselChunkIoPool.DEFAULT_SHUTDOWN_TIMEOUT_MS);
        }

        private VesselChunkIoPool acquirePoolOrNull() {
            VesselChunkIoPool existing = this.pool;
            if (closed) {
                return null;
            }
            if (existing != null) {
                return existing;
            }
            synchronized (poolLock) {
                if (closed) {
                    return null;
                }
                if (pool == null) {
                    pool = new VesselChunkIoPool();
                }
                return pool;
            }
        }

        private static void validateMaxBytes(int maxOutputBytes) {
            if (maxOutputBytes < 0 || maxOutputBytes > MAX_BYTES) {
                throw new IllegalArgumentException(
                    "maxOutputBytes must be in [0, " + MAX_BYTES + "], got " + maxOutputBytes);
            }
        }

        private static void validateEncodeLength(int length) {
            if (length > MAX_BYTES) {
                throw new IllegalArgumentException(
                    "Chunk payload exceeds MAX_CHUNK_BYTES (" + MAX_BYTES + "): " + length);
            }
        }

        private static void validateSlice(byte[] data, int offset, int length) {
            Objects.requireNonNull(data, "data");
            if (offset < 0 || length < 0 || offset > data.length - length) {
                throw new IndexOutOfBoundsException(
                    "Invalid slice offset=" + offset + ", length=" + length
                        + " for array length=" + data.length);
            }
        }
    }

    // -------------------------------------------------------------------------
    // Reflective SymbolTable bindings (zero hardcoded obfuscated literals)
    // -------------------------------------------------------------------------

    private static final class ShapeBinding {
        final Class<?> aabbClass;
        final MethodHandle minX;
        final MethodHandle minY;
        final MethodHandle minZ;
        final MethodHandle maxX;
        final MethodHandle maxY;
        final MethodHandle maxZ;

        ShapeBinding(
            Class<?> aabbClass,
            MethodHandle minX,
            MethodHandle minY,
            MethodHandle minZ,
            MethodHandle maxX,
            MethodHandle maxY,
            MethodHandle maxZ
        ) {
            this.aabbClass = aabbClass;
            this.minX = minX;
            this.minY = minY;
            this.minZ = minZ;
            this.maxX = maxX;
            this.maxY = maxY;
            this.maxZ = maxZ;
        }

        static ShapeBinding tryBind(
            SymbolTable symbols,
            ClassLoader loader,
            MethodHandles.Lookup lookup,
            HostDiagRing diag
        ) {
            boolean legacy = symbols.mcCode() > 0 && symbols.mcCode() < MC_FLATTENING_CODE;
            String owner = legacy ? CLS_AXIS_ALIGNED_BB_17 : CLS_AABB;
            ShapeBinding b = tryBindOwner(symbols, loader, lookup, owner, diag);
            if (b != null) {
                return b;
            }
            return tryBindOwner(
                symbols, loader, lookup, legacy ? CLS_AABB : CLS_AXIS_ALIGNED_BB_17, diag);
        }

        private static ShapeBinding tryBindOwner(
            SymbolTable symbols,
            ClassLoader loader,
            MethodHandles.Lookup lookup,
            String owner,
            HostDiagRing diag
        ) {
            Class<?> cls = resolveClassOptional(symbols, loader, owner, false, diag);
            if (cls == null) {
                return null;
            }
            MethodHandle gMinX = bindFieldGetterOptional(symbols, loader, lookup, owner, "minX", MT_O_D, diag);
            MethodHandle gMinY = bindFieldGetterOptional(symbols, loader, lookup, owner, "minY", MT_O_D, diag);
            MethodHandle gMinZ = bindFieldGetterOptional(symbols, loader, lookup, owner, "minZ", MT_O_D, diag);
            MethodHandle gMaxX = bindFieldGetterOptional(symbols, loader, lookup, owner, "maxX", MT_O_D, diag);
            MethodHandle gMaxY = bindFieldGetterOptional(symbols, loader, lookup, owner, "maxY", MT_O_D, diag);
            MethodHandle gMaxZ = bindFieldGetterOptional(symbols, loader, lookup, owner, "maxZ", MT_O_D, diag);
            if (gMinX == null || gMinY == null || gMinZ == null
                || gMaxX == null || gMaxY == null || gMaxZ == null) {
                return null;
            }
            return new ShapeBinding(cls, gMinX, gMinY, gMinZ, gMaxX, gMaxY, gMaxZ);
        }
    }

    private static final class PoiReflectiveBinding {
        final Class<?> poiManagerClass;
        final Class<?> blockPosClass;
        final MethodHandle blockPosCtor;
        final MethodHandle blockPosAsLong;
        final MethodHandle findClosest;
        final Object occHasSpace;
        final Object occAny;

        PoiReflectiveBinding(
            Class<?> poiManagerClass,
            Class<?> blockPosClass,
            MethodHandle blockPosCtor,
            MethodHandle blockPosAsLong,
            MethodHandle findClosest,
            Object occHasSpace,
            Object occAny
        ) {
            this.poiManagerClass = poiManagerClass;
            this.blockPosClass = blockPosClass;
            this.blockPosCtor = blockPosCtor;
            this.blockPosAsLong = blockPosAsLong;
            this.findClosest = findClosest;
            this.occHasSpace = occHasSpace;
            this.occAny = occAny;
        }

        static PoiReflectiveBinding tryBind(
            SymbolTable symbols,
            ClassLoader loader,
            MethodHandles.Lookup lookup,
            HostDiagRing diag
        ) {
            Class<?> poiCls = resolveClassOptional(symbols, loader, CLS_POI_MANAGER, false, diag);
            Class<?> posCls = resolveClassOptional(symbols, loader, CLS_BLOCK_POS, false, diag);
            Class<?> occCls = resolveClassOptional(symbols, loader, CLS_POI_OCCUPANCY, true, diag);
            if (poiCls == null || posCls == null || occCls == null) {
                return null;
            }
            Object[] constants = occCls.getEnumConstants();
            if (constants == null || constants.length < 3) {
                return null;
            }
            Object hasSpace = findEnumConstant(constants, "HAS_SPACE", 0);
            Object any = findEnumConstant(constants, "ANY", 2);
            MethodHandle posCtor = bindCtorOptional(
                symbols, loader, lookup, CLS_BLOCK_POS, "(III)V", MT_III_O, diag);
            MethodHandle posAsLong = bindMethodOptional(
                symbols, loader, lookup, CLS_BLOCK_POS, "asLong", "()J", false, MT_O_J, diag);
            MethodHandle findClosest = bindMethodOptional(
                symbols, loader, lookup, CLS_POI_MANAGER, "findClosest",
                DESC_POI_FIND_CLOSEST, false, MT_POI_FIND_CLOSEST, diag);
            if (posCtor == null || posAsLong == null || findClosest == null) {
                return null;
            }
            return new PoiReflectiveBinding(
                poiCls, posCls, posCtor, posAsLong, findClosest, hasSpace, any);
        }

        private static Object findEnumConstant(Object[] constants, String canonicalName, int ordinal) {
            for (int i = 0; i < constants.length; i++) {
                Object c = constants[i];
                if (c instanceof Enum<?> && canonicalName.equals(((Enum<?>) c).name())) {
                    return c;
                }
            }
            return constants[ordinal];
        }
    }

    private static final class SectionTickBinding {
        final Class<?> sectionClass;
        final MethodHandle isRandomlyTicking;
        final MethodHandle tickingBlockCount;
        final MethodHandle tickingFluidCount;
        final boolean requiresBothCounts;

        SectionTickBinding(
            Class<?> sectionClass,
            MethodHandle isRandomlyTicking,
            MethodHandle tickingBlockCount,
            MethodHandle tickingFluidCount,
            boolean requiresBothCounts
        ) {
            this.sectionClass = sectionClass;
            this.isRandomlyTicking = isRandomlyTicking;
            this.tickingBlockCount = tickingBlockCount;
            this.tickingFluidCount = tickingFluidCount;
            this.requiresBothCounts = requiresBothCounts;
        }

        static SectionTickBinding tryBind(
            SymbolTable symbols,
            ClassLoader loader,
            MethodHandles.Lookup lookup,
            HostDiagRing diag
        ) {
            boolean legacy = symbols.mcCode() > 0 && symbols.mcCode() < MC_FLATTENING_CODE;
            if (legacy) {
                SectionTickBinding b17 = tryBindLegacy(symbols, loader, lookup, diag);
                return b17 != null ? b17 : tryBindModern(symbols, loader, lookup, diag);
            }
            SectionTickBinding bMod = tryBindModern(symbols, loader, lookup, diag);
            return bMod != null ? bMod : tryBindLegacy(symbols, loader, lookup, diag);
        }

        private static SectionTickBinding tryBindModern(
            SymbolTable symbols,
            ClassLoader loader,
            MethodHandles.Lookup lookup,
            HostDiagRing diag
        ) {
            Class<?> cls = resolveClassOptional(
                symbols, loader, CLS_LEVEL_CHUNK_SECTION, false, diag);
            if (cls == null) {
                return null;
            }
            MethodHandle ticking = bindMethodOptional(
                symbols, loader, lookup, CLS_LEVEL_CHUNK_SECTION,
                "isRandomlyTicking", "()Z", false, MT_O_Z, diag);
            MethodHandle blocks = bindFieldGetterOptional(
                symbols, loader, lookup, CLS_LEVEL_CHUNK_SECTION,
                "tickingBlockCount", MT_O_I, diag);
            MethodHandle fluids = bindFieldGetterOptional(
                symbols, loader, lookup, CLS_LEVEL_CHUNK_SECTION,
                "tickingFluidCount", MT_O_I, diag);
            if (ticking == null && (blocks == null || fluids == null)) {
                return null;
            }
            return new SectionTickBinding(cls, ticking, blocks, fluids, true);
        }

        private static SectionTickBinding tryBindLegacy(
            SymbolTable symbols,
            ClassLoader loader,
            MethodHandles.Lookup lookup,
            HostDiagRing diag
        ) {
            Class<?> cls = resolveClassOptional(
                symbols, loader, CLS_EXTENDED_BLOCK_STORAGE_17, false, diag);
            if (cls == null) {
                return null;
            }
            MethodHandle ticking = bindMethodOptional(
                symbols, loader, lookup, CLS_EXTENDED_BLOCK_STORAGE_17,
                "getNeedsRandomTick", "()Z", false, MT_O_Z, diag);
            MethodHandle blocks = bindFieldGetterOptional(
                symbols, loader, lookup, CLS_EXTENDED_BLOCK_STORAGE_17,
                "tickRefCount", MT_O_I, diag);
            if (ticking == null && blocks == null) {
                return null;
            }
            return new SectionTickBinding(cls, ticking, blocks, null, false);
        }
    }

    private static final class IoWorkerBinding {
        final Class<?> workerClass;

        IoWorkerBinding(Class<?> workerClass) {
            this.workerClass = workerClass;
        }

        static IoWorkerBinding tryBind(
            SymbolTable symbols,
            ClassLoader loader,
            HostDiagRing diag
        ) {
            boolean legacy = symbols.mcCode() > 0 && symbols.mcCode() < MC_FLATTENING_CODE;
            if (legacy) {
                Class<?> cls = resolveClassOptional(
                    symbols, loader, CLS_ANVIL_CHUNK_LOADER_17, false, diag);
                if (cls == null) {
                    cls = resolveClassOptional(
                        symbols, loader, CLS_REGION_FILE_CACHE_17, false, diag);
                }
                return cls != null ? new IoWorkerBinding(cls) : null;
            }
            Class<?> cls = resolveClassOptional(symbols, loader, CLS_IO_WORKER, false, diag);
            return cls != null ? new IoWorkerBinding(cls) : null;
        }
    }

    private static Class<?> resolveClassOptional(
        SymbolTable symbols,
        ClassLoader loader,
        String mojangInternal,
        boolean initialize,
        HostDiagRing diag
    ) {
        String obf = symbols.findClass(mojangInternal);
        if (obf == null) {
            return null;
        }
        try {
            return Class.forName(obf.replace('/', '.'), initialize, loader);
        } catch (ClassNotFoundException | LinkageError e) {
            logBindMiss(diag, "class " + mojangInternal + " (" + obf + "): " + e);
            return null;
        } catch (Throwable t) {
            rethrowIfVmError(t);
            reportError("resolveClass." + mojangInternal, t, diag);
            return null;
        }
    }

    private static MethodHandle bindCtorOptional(
        SymbolTable symbols,
        ClassLoader loader,
        MethodHandles.Lookup lookup,
        String owner,
        String mojangDesc,
        MethodType adapted,
        HostDiagRing diag
    ) {
        if (symbols.findMethod(owner, "<init>", mojangDesc) != null) {
            return bindMethodOptional(symbols, loader, lookup, owner, "<init>", mojangDesc, false, adapted, diag);
        }
        String obfOwner = symbols.findClass(owner);
        String obfDesc = remapDescriptor(mojangDesc, symbols);
        if (obfOwner == null || obfDesc == null) {
            return null;
        }
        try {
            Class<?> cls = Class.forName(obfOwner.replace('/', '.'), false, loader);
            MethodType mt = MethodType.fromMethodDescriptorString(obfDesc, loader);
            try {
                return lookup.findConstructor(cls, mt).asType(adapted);
            } catch (IllegalAccessException access) {
                Constructor<?> ctor = cls.getDeclaredConstructor(mt.parameterArray());
                ctor.setAccessible(true);
                return MethodHandles.lookup().unreflectConstructor(ctor).asType(adapted);
            }
        } catch (ClassNotFoundException | NoSuchMethodException | IllegalAccessException
            | TypeNotPresentException | IllegalArgumentException | SecurityException
            | LinkageError e) {
            logBindMiss(diag, "ctor " + owner + mojangDesc + " (" + obfOwner + obfDesc + "): " + e);
            return null;
        } catch (RuntimeException e) {
            logBindMiss(diag, "ctor " + owner + mojangDesc + " (" + obfOwner + obfDesc + "): " + e);
            return null;
        }
    }

    private static MethodHandle bindMethodOptional(
        SymbolTable symbols,
        ClassLoader loader,
        MethodHandles.Lookup lookup,
        String owner,
        String name,
        String mojangDesc,
        boolean isStatic,
        MethodType adapted,
        HostDiagRing diag
    ) {
        SymbolTable.Entry entry = symbols.findMethod(owner, name, mojangDesc);
        if (entry == null) {
            return null;
        }
        try {
            return symbols.bindMethod(loader, lookup, owner, name, mojangDesc, isStatic)
                .asType(adapted);
        } catch (IllegalStateException ex) {
            if (!(ex.getCause() instanceof IllegalAccessException)) {
                logBindMiss(diag, ex.getMessage());
                return null;
            }
            return bindInaccessibleMethod(symbols, loader, owner, name, mojangDesc, entry, isStatic, adapted, diag);
        } catch (RuntimeException e) {
            logBindMiss(diag, "method " + owner + "." + name + mojangDesc + ": " + e);
            return null;
        }
    }

    private static MethodHandle bindInaccessibleMethod(
        SymbolTable symbols,
        ClassLoader loader,
        String owner,
        String name,
        String mojangDesc,
        SymbolTable.Entry entry,
        boolean isStatic,
        MethodType adapted,
        HostDiagRing diag
    ) {
        String obfOwner = symbols.findClass(owner);
        if (obfOwner == null) {
            return null;
        }
        String obfName = entry.name();
        String obfDesc = entry.desc().isEmpty() ? mojangDesc : entry.desc();
        try {
            Class<?> cls = Class.forName(obfOwner.replace('/', '.'), false, loader);
            MethodType mt = MethodType.fromMethodDescriptorString(obfDesc, loader);
            if ("<init>".equals(obfName) && !isStatic) {
                Constructor<?> ctor = cls.getDeclaredConstructor(mt.parameterArray());
                ctor.setAccessible(true);
                return MethodHandles.lookup().unreflectConstructor(ctor).asType(adapted);
            }
            Method m = findDeclaredMethod(cls, obfName, mt.parameterArray(), isStatic);
            if (m == null) {
                return null;
            }
            m.setAccessible(true);
            return MethodHandles.lookup().unreflect(m).asType(adapted);
        } catch (ClassNotFoundException | NoSuchMethodException | IllegalAccessException
            | TypeNotPresentException | IllegalArgumentException | SecurityException
            | LinkageError e) {
            logBindMiss(diag, "private method " + owner + "." + name + mojangDesc + ": " + e);
            return null;
        } catch (RuntimeException e) {
            logBindMiss(diag, "private method " + owner + "." + name + mojangDesc + ": " + e);
            return null;
        }
    }

    private static MethodHandle bindFieldGetterOptional(
        SymbolTable symbols,
        ClassLoader loader,
        MethodHandles.Lookup lookup,
        String owner,
        String name,
        MethodType adapted,
        HostDiagRing diag
    ) {
        SymbolTable.Entry entry = symbols.findField(owner, name);
        if (entry == null) {
            return null;
        }
        try {
            return symbols.bindFieldGetter(loader, lookup, owner, name, false).asType(adapted);
        } catch (IllegalStateException ex) {
            if (!(ex.getCause() instanceof IllegalAccessException)) {
                logBindMiss(diag, ex.getMessage());
                return null;
            }
            String obfOwner = symbols.findClass(owner);
            if (obfOwner == null) {
                return null;
            }
            try {
                Class<?> cls = Class.forName(obfOwner.replace('/', '.'), false, loader);
                Field f = findDeclaredField(cls, entry.name(), false);
                if (f == null) {
                    return null;
                }
                f.setAccessible(true);
                return MethodHandles.lookup().unreflectGetter(f).asType(adapted);
            } catch (ClassNotFoundException | IllegalAccessException | SecurityException
                | LinkageError e) {
                logBindMiss(diag, "private field " + owner + "." + name + ": " + e);
                return null;
            } catch (RuntimeException e) {
                logBindMiss(diag, "private field " + owner + "." + name + ": " + e);
                return null;
            }
        } catch (RuntimeException e) {
            logBindMiss(diag, "field " + owner + "." + name + ": " + e);
            return null;
        }
    }

    private static Method findDeclaredMethod(
        Class<?> cls,
        String name,
        Class<?>[] params,
        boolean isStatic
    ) {
        for (Class<?> cur = cls; cur != null; cur = cur.getSuperclass()) {
            try {
                Method m = cur.getDeclaredMethod(name, params);
                if (Modifier.isStatic(m.getModifiers()) == isStatic) {
                    return m;
                }
            } catch (NoSuchMethodException ignored) {
                // Continue walking superclasses for inherited method declarations.
            }
        }
        return null;
    }

    private static Field findDeclaredField(Class<?> cls, String name, boolean isStatic) {
        for (Class<?> cur = cls; cur != null; cur = cur.getSuperclass()) {
            try {
                Field f = cur.getDeclaredField(name);
                if (Modifier.isStatic(f.getModifiers()) == isStatic) {
                    return f;
                }
            } catch (NoSuchFieldException ignored) {
                // Continue walking superclasses for inherited field declarations.
            }
        }
        return null;
    }

    private static String remapDescriptor(String mojangDesc, SymbolTable symbols) {
        StringBuilder sb = new StringBuilder(mojangDesc.length());
        int len = mojangDesc.length();
        int i = 0;
        while (i < len) {
            char c = mojangDesc.charAt(i);
            if (c == 'L') {
                int semi = mojangDesc.indexOf(';', i + 1);
                if (semi < 0) {
                    return null;
                }
                String internal = mojangDesc.substring(i + 1, semi);
                String mapped = symbols.findClass(internal);
                sb.append('L').append(mapped != null ? mapped : internal).append(';');
                i = semi + 1;
            } else {
                sb.append(c);
                i++;
            }
        }
        return sb.toString();
    }

    private static void logBindMiss(HostDiagRing diag, String message) {
        if (diag != null && message != null) {
            diag.info("VESSEL_SIM_IO_BIND_MISS", message);
        }
    }

    // -------------------------------------------------------------------------
    // Internal helpers
    // -------------------------------------------------------------------------

    private static boolean isPowerOfTwoInRange(int value, int max) {
        return value >= 1 && value <= max && (value & (value - 1)) == 0;
    }

    private static int mixChunk(int dim, int cx, int cz) {
        int h = dim * 0x9E3779B9;
        h ^= cx * 0x85EBCA6B;
        h = Integer.rotateLeft(h, 13) * 0xC2B2AE35;
        h ^= cz * 0x27D4EB2F;
        h ^= (h >>> 16);
        return h;
    }

    private static int mixSection(int chunkHash, int sy) {
        int h = chunkHash ^ (sy * 0x165667B1);
        h = Integer.rotateLeft(h, 15) * 0x9E3779B9;
        h ^= (h >>> 16);
        return h;
    }

    private static CompletableFuture<byte[]> failedFuture(Throwable error) {
        CompletableFuture<byte[]> f = new CompletableFuture<byte[]>();
        f.completeExceptionally(error);
        return f;
    }

    private static void rethrowIfVmError(Throwable t) {
        if (t instanceof VirtualMachineError) {
            throw (VirtualMachineError) t;
        }
    }

    private static void reportError(String hook, Throwable t, HostDiagRing diag) {
        lastError = t;
        long count = ERROR_COUNT.incrementAndGet();
        if (diag != null) {
            diag.error("VESSEL_SIM_IO_" + hook.toUpperCase(Locale.ROOT), String.valueOf(t));
        }
        MarrowBridge.ErrorSink sink = MarrowBridge.errorSink;
        if (sink != null) {
            try {
                sink.onHookError("VesselSimIoBridge." + hook, t);
            } catch (Throwable sinkErr) {
                rethrowIfVmError(sinkErr);
                System.err.println(
                    "[Marrow] errorSink failed in VesselSimIoBridge." + hook + ": " + sinkErr);
            }
        }
        if (count <= MAX_LOGGED_ERRORS) {
            System.err.println(
                "[Marrow] VesselSimIoBridge error in " + hook + " (#" + count + "): " + t);
        } else if (count == MAX_LOGGED_ERRORS + 1L) {
            System.err.println(
                "[Marrow] further VesselSimIoBridge errors suppressed on stderr "
                    + "(see errorCount/errorSink)");
        }
    }
}