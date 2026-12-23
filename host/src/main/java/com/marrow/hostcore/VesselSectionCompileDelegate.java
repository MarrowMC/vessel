package com.marrow.hostcore;

import com.marrow.bridge.VesselRuntime;
import java.lang.invoke.MethodHandle;
import java.lang.invoke.MethodHandles;
import java.lang.invoke.MethodType;
import java.lang.ref.WeakReference;
import java.lang.reflect.Constructor;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.ConcurrentModificationException;
import java.util.List;
import java.util.Map;
import java.util.NoSuchElementException;
import java.util.Objects;
import java.util.Queue;
import java.util.Set;
import java.util.WeakHashMap;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import java.util.concurrent.locks.Lock;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;

/**
 * {@link VesselRuntime.HotLoopGateAdapter} delegate that safely vetoes vanilla chunk-section
 * terrain rebuild tasks owned by Marrow's multi-draw indirect terrain pipeline while preserving
 * task completion and block-entity/visibility metadata.
 *
 * <p>Supports both Minecraft 1.21.1 ({@code SectionRenderDispatcher$CompiledSection}) and
 * Minecraft 26.1.2+ ({@code SectionMesh} / {@code CompiledSectionMesh}) layouts exclusively
 * through {@link SymbolTable}-resolved {@link MethodHandle}s, with zero hardcoded obfuscated
 * names and zero LWJGL or third-party loader dependencies.
 *
 * <p>Fail-open and zero-stranded-task contract:
 * <ul>
 *   <li>Returns {@code false} immediately for {@code null} tasks, closed delegates, unbound
 *       symbol handles, {@code ResortTransparencyTask} instances, unrecognized task types,
 *       already-cancelled or already-completed tasks, and sections not owned by Marrow.</li>
 *   <li>Requires explicit fresh {@code renderableBlockEntities} metadata for dirty or uncompiled
 *       sections (and when dirty state cannot be inspected), returning {@code false} when fresh
 *       metadata is unavailable so vanilla block-entity discovery runs normally.</li>
 *   <li>Builds the replacement metadata-only {@code CompiledSection} or
 *       {@code CompiledSectionMesh} (with zero vanilla terrain layers) before mutating any vanilla
 *       section or task state.</li>
 *   <li>Publishes the replacement with an expected-reference CAS followed by vanilla notifications
 *       ({@code LevelRenderer.addRecentlyCompiledSection}, plus {@code uploadedTime} on 26.1.2+ or
 *       {@code initialCompilationCancelCount} reset on 1.21.x). Declines on snapshot mismatch and
 *       rolls back only to the exact displaced reference if a notification throws before release.</li>
 *   <li>On 26.1.2+, treats a swapped and notified mesh as committed. Releases the displaced mesh
 *       under {@code copyLock} and retains any failed cleanup (per allocation when
 *       {@code chunkUberBuffers} bindings are present) for safe retry without restoring a partially
 *       closed mesh.</li>
 * </ul>
 *
 * <p>Counter invariant: {@code acceptedCount() + passedThroughCount()} equals the total number
 * of {@link #vetoSectionCompile(Object)} calls since creation or the last {@link #resetForTest()};
 * {@link #resortPassThroughCount()} and {@link #errorPassThroughCount()} are disjoint subsets of
 * {@link #passedThroughCount()}.
 */
public final class VesselSectionCompileDelegate
        implements VesselRuntime.HotLoopGateAdapter, AutoCloseable {

    /** Binding layout resolved from {@link SymbolTable}. */
    public enum Layout {
        /** One or more required symbols failed to bind; all tasks fail open. */
        UNBOUND,
        /** Minecraft 1.21.x {@code SectionRenderDispatcher$CompiledSection} layout. */
        COMPILED_SECTION,
        /** Minecraft 26.1.2+ {@code SectionMesh} / {@code CompiledSectionMesh} layout. */
        SECTION_MESH
    }

    /** Per-section ownership predicate consulted before vetoing a rebuild task. */
    @FunctionalInterface
    public interface SectionOwnershipPredicate {
        /**
         * Returns {@code true} when Marrow's MDI terrain pipeline owns chunk section
         * {@code (sx, sy, sz)} and should suppress vanilla's terrain VBO rebuild.
         */
        boolean isSectionOwned(int sx, int sy, int sz);
    }

    /**
     * Metadata supplied to populate a replacement empty-terrain {@code CompiledSection} or
     * {@code CompiledSectionMesh}.
     */
    public static final class SectionMetadata {
        private static final SectionMetadata PRESERVE_EXISTING =
                new SectionMetadata(null, null, null);

        private final List<?> renderableBlockEntities;
        private final Object visibilitySet;
        private final Collection<?> globalBlockEntities;

        private SectionMetadata(
                List<?> renderableBlockEntities,
                Object visibilitySet,
                Collection<?> globalBlockEntities) {
            this.renderableBlockEntities = renderableBlockEntities != null
                    ? Collections.unmodifiableList(new ArrayList<Object>(renderableBlockEntities))
                    : null;
            this.visibilitySet = visibilitySet;
            this.globalBlockEntities = globalBlockEntities != null
                    ? Collections.unmodifiableList(new ArrayList<Object>(globalBlockEntities))
                    : null;
        }

        /**
         * Returns a metadata descriptor instructing the delegate to preserve the section's
         * existing block entities and visibility set on clean, already compiled sections. When a
         * section is dirty or uncompiled (or its dirty state cannot be inspected), the delegate
         * declines the veto and lets vanilla compile the section.
         */
        public static SectionMetadata preserveExisting() {
            return PRESERVE_EXISTING;
        }

        /**
         * Creates metadata for a replacement section.
         *
         * @param renderableBlockEntities block entities in this section (e.g. chests, signs, beds,
         *     banners), an empty list when none remain, or {@code null} to preserve the existing
         *     section's list.
         * @param visibilitySet vanilla {@code VisibilitySet} instance, or {@code null} to preserve
         *     a previously compiled section's set (or allocate an open all-visible set).
         */
        public static SectionMetadata of(List<?> renderableBlockEntities, Object visibilitySet) {
            return new SectionMetadata(renderableBlockEntities, visibilitySet, null);
        }

        /**
         * Creates metadata including optional global off-screen block entities (used on Minecraft
         * 1.21.x via {@code RenderSection.updateGlobalBlockEntities}).
         */
        public static SectionMetadata of(
                List<?> renderableBlockEntities,
                Object visibilitySet,
                Collection<?> globalBlockEntities) {
            return new SectionMetadata(renderableBlockEntities, visibilitySet, globalBlockEntities);
        }

        /** Replacement renderable block entities, or {@code null} to preserve existing ones. */
        public List<?> renderableBlockEntities() {
            return renderableBlockEntities;
        }

        /** Replacement vanilla {@code VisibilitySet}, or {@code null} to preserve or open. */
        public Object visibilitySet() {
            return visibilitySet;
        }

        /** Optional global block entities (1.21.x), or {@code null} to leave unchanged. */
        public Collection<?> globalBlockEntities() {
            return globalBlockEntities;
        }
    }

    /** Optional provider supplying live block-entity and visibility metadata for a rebuild task. */
    @FunctionalInterface
    public interface SectionMetadataProvider {
        /**
         * Collects metadata for {@code renderSection} at section coordinates {@code (sx, sy, sz)}.
         * Returning {@code null} declines the veto and lets vanilla compile the section normally.
         */
        SectionMetadata collect(
                Object compileTask,
                Object renderSection,
                int sx,
                int sy,
                int sz,
                Object existingCompiledOrMesh);
    }

    private static final String CLS_DISPATCHER =
            "net/minecraft/client/renderer/chunk/SectionRenderDispatcher";
    private static final String CLS_COMPILED_SECTION =
            "net/minecraft/client/renderer/chunk/SectionRenderDispatcher$CompiledSection";
    private static final String CLS_RENDER_SECTION =
            "net/minecraft/client/renderer/chunk/SectionRenderDispatcher$RenderSection";
    private static final String CLS_COMPILE_TASK =
            "net/minecraft/client/renderer/chunk/SectionRenderDispatcher$RenderSection$CompileTask";
    private static final String CLS_REBUILD_TASK =
            "net/minecraft/client/renderer/chunk/SectionRenderDispatcher$RenderSection$RebuildTask";
    private static final String CLS_RESORT_TASK =
            "net/minecraft/client/renderer/chunk/SectionRenderDispatcher$RenderSection$ResortTransparencyTask";
    private static final String CLS_SECTION_MESH =
            "net/minecraft/client/renderer/chunk/SectionMesh";
    private static final String CLS_COMPILED_SECTION_MESH =
            "net/minecraft/client/renderer/chunk/CompiledSectionMesh";
    private static final String CLS_COMPILER_RESULTS =
            "net/minecraft/client/renderer/chunk/SectionCompiler$Results";
    private static final String CLS_TRANSLUCENCY_POV =
            "net/minecraft/client/renderer/chunk/TranslucencyPointOfView";
    private static final String CLS_VISIBILITY_SET =
            "net/minecraft/client/renderer/chunk/VisibilitySet";
    private static final String CLS_LEVEL_RENDERER =
            "net/minecraft/client/renderer/LevelRenderer";
    private static final String CLS_SECTION_UBER_BUFFERS =
            "net/minecraft/client/renderer/chunk/SectionRenderDispatcher$SectionUberBuffers";
    private static final String CLS_UBER_GPU_BUFFER =
            "com/mojang/blaze3d/vertex/UberGpuBuffer";
    private static final String CLS_STAGED_ALLOC_ENTRY =
            "com/mojang/blaze3d/vertex/UberGpuBuffer$StagedAllocationEntry";
    private static final String CLS_COMPILE_QUEUE =
            "net/minecraft/client/renderer/chunk/CompileTaskDynamicQueue";
    private static final String CLS_UTIL = "net/minecraft/util/Util";

    private static final Object OWNER_UNKNOWN = new Object();
    private static final Object OWNER_NONE = new Object();
    private static final String CLS_BLOCK_POS = "net/minecraft/core/BlockPos";
    private static final String CLS_SECTION_POS = "net/minecraft/core/SectionPos";
    private static final String CLS_VEC3I = "net/minecraft/core/Vec3i";
    private static final String CLS_MINECRAFT = "net/minecraft/client/Minecraft";
    private static final String CLS_CLIENT_LEVEL = "net/minecraft/client/multiplayer/ClientLevel";
    private static final String CLS_LEVEL_ACCESSOR = "net/minecraft/world/level/LevelAccessor";
    private static final String CLS_CHUNK_SOURCE = "net/minecraft/world/level/chunk/ChunkSource";
    private static final String CLS_LEVEL_CHUNK = "net/minecraft/world/level/chunk/LevelChunk";

    private static final MethodHandles.Lookup CALLER_LOOKUP = MethodHandles.lookup();
    private static final MethodHandles.Lookup PUBLIC_LOOKUP = MethodHandles.publicLookup();
    private static final Method PRIVATE_LOOKUP_IN = resolvePrivateLookupIn();

    private static final MethodType MT_O_O = MethodType.methodType(Object.class, Object.class);
    private static final MethodType MT_O_0 = MethodType.methodType(Object.class);
    private static final MethodType MT_O_OO =
            MethodType.methodType(Object.class, Object.class, Object.class);
    private static final MethodType MT_O_OII =
            MethodType.methodType(Object.class, Object.class, int.class, int.class);
    private static final MethodType MT_V_O = MethodType.methodType(void.class, Object.class);
    private static final MethodType MT_V_OO =
            MethodType.methodType(void.class, Object.class, Object.class);
    private static final MethodType MT_V_OJ =
            MethodType.methodType(void.class, Object.class, long.class);
    private static final MethodType MT_V_OZ =
            MethodType.methodType(void.class, Object.class, boolean.class);
    private static final MethodType MT_J_0 = MethodType.methodType(long.class);
    private static final MethodType MT_J_O = MethodType.methodType(long.class, Object.class);
    private static final MethodType MT_Z_O = MethodType.methodType(boolean.class, Object.class);
    private static final MethodType MT_I_O = MethodType.methodType(int.class, Object.class);
    private static final MethodType MT_AB_O =
            MethodType.methodType(AtomicBoolean.class, Object.class);
    private static final MethodType MT_AI_O =
            MethodType.methodType(AtomicInteger.class, Object.class);
    private static final MethodType MT_AR_O =
            MethodType.methodType(AtomicReference.class, Object.class);

    private static final long COORD_MASK_22 = 0x3FFFFFL;
    private static final long COORD_MASK_20 = 0xFFFFFL;

    private static final class PendingRelease {
        final Object dispatcher;
        final Lock copyLock;
        final Object renderSection;
        final Object mesh;
        final boolean wholeRelease;
        boolean rescanPending;
        boolean closePending;
        List<Object> removedBuffers;
        List<Object> remainingBuffers;
        boolean inFlight;

        PendingRelease(
                Object dispatcher,
                Lock copyLock,
                Object renderSection,
                Object mesh,
                boolean wholeRelease,
                boolean rescanPending,
                boolean closePending,
                List<Object> removedBuffers,
                List<Object> remainingBuffers) {
            this.dispatcher = dispatcher;
            this.copyLock = copyLock;
            this.renderSection = renderSection;
            this.mesh = mesh;
            this.wholeRelease = wholeRelease;
            this.rescanPending = rescanPending;
            this.closePending = closePending;
            this.removedBuffers = removedBuffers;
            this.remainingBuffers = remainingBuffers;
        }

        boolean isComplete() {
            return !wholeRelease && !rescanPending && !closePending
                    && (remainingBuffers == null || remainingBuffers.isEmpty());
        }
    }

    private static final class TrackedVanillaTask {
        final WeakReference<Object> taskRef;
        final AtomicBoolean cancelled;
        final AtomicBoolean completed;
        boolean started;

        TrackedVanillaTask(Object task, AtomicBoolean cancelled, AtomicBoolean completed) {
            this.taskRef = new WeakReference<Object>(task);
            this.cancelled = cancelled;
            this.completed = completed;
        }
    }

    private static final class SectionFlightState {
        final List<TrackedVanillaTask> tasks = new ArrayList<TrackedVanillaTask>(2);
        boolean hasUnverifiedUpload;
    }

    private static final class LevelChunkMetadataReader {
        private final MethodHandle mcGetInstance;
        private final MethodHandle mcLevelGetter;
        private final MethodHandle mcLevelRendererGetter;
        private final MethodHandle levelGetChunkSource;
        private final MethodHandle chunkSourceGetChunkNow;
        private final MethodHandle levelChunkGetBlockEntities;
        private final MethodHandle blockPosAsLong;
        private final MethodHandle vec3iGetX;
        private final MethodHandle vec3iGetY;
        private final MethodHandle vec3iGetZ;

        LevelChunkMetadataReader(
                MethodHandle mcGetInstance,
                MethodHandle mcLevelGetter,
                MethodHandle mcLevelRendererGetter,
                MethodHandle levelGetChunkSource,
                MethodHandle chunkSourceGetChunkNow,
                MethodHandle levelChunkGetBlockEntities,
                MethodHandle blockPosAsLong,
                MethodHandle vec3iGetX,
                MethodHandle vec3iGetY,
                MethodHandle vec3iGetZ) {
            this.mcGetInstance = mcGetInstance;
            this.mcLevelGetter = mcLevelGetter;
            this.mcLevelRendererGetter = mcLevelRendererGetter;
            this.levelGetChunkSource = levelGetChunkSource;
            this.chunkSourceGetChunkNow = chunkSourceGetChunkNow;
            this.levelChunkGetBlockEntities = levelChunkGetBlockEntities;
            this.blockPosAsLong = blockPosAsLong;
            this.vec3iGetX = vec3iGetX;
            this.vec3iGetY = vec3iGetY;
            this.vec3iGetZ = vec3iGetZ;
        }

        List<?> readSectionBlockEntities(Object renderer, int sx, int sy, int sz) throws Throwable {
            Object mc = mcGetInstance.invokeExact();
            if (mc == null) {
                return null;
            }
            Object mcRenderer = mcLevelRendererGetter.invokeExact(mc);
            if (mcRenderer != renderer) {
                return null;
            }
            Object level = mcLevelGetter.invokeExact(mc);
            if (level == null) {
                return null;
            }
            Object chunkSource = levelGetChunkSource.invokeExact(level);
            if (chunkSource == null) {
                return null;
            }
            Object chunk = chunkSourceGetChunkNow.invokeExact(chunkSource, sx, sz);
            if (chunk == null) {
                return null;
            }
            Object beMapObj = levelChunkGetBlockEntities.invokeExact(chunk);
            if (!(beMapObj instanceof Map<?, ?>)) {
                return null;
            }
            Map<?, ?> beMap = (Map<?, ?>) beMapObj;
            if (beMap.isEmpty()) {
                return Collections.emptyList();
            }
            List<Object> out = null;
            for (Map.Entry<?, ?> entry : beMap.entrySet()) {
                Object be = entry.getValue();
                if (be == null) {
                    continue;
                }
                Object pos = entry.getKey();
                if (pos == null) {
                    return null;
                }
                final int bx;
                final int by;
                final int bz;
                if (blockPosAsLong != null) {
                    long packed = (long) blockPosAsLong.invokeExact(pos);
                    bx = (int) (packed >> 38);
                    by = (int) ((packed << 52) >> 52);
                    bz = (int) ((packed << 26) >> 38);
                } else {
                    bx = (int) vec3iGetX.invokeExact(pos);
                    by = (int) vec3iGetY.invokeExact(pos);
                    bz = (int) vec3iGetZ.invokeExact(pos);
                }
                if ((bx >> 4) == sx && (by >> 4) == sy && (bz >> 4) == sz) {
                    if (out == null) {
                        out = new ArrayList<Object>(4);
                    }
                    out.add(be);
                }
            }
            return out != null ? out : Collections.emptyList();
        }
    }

    private static LevelChunkMetadataReader bindLevelChunkMetadataReader(
            SymbolTable symbols,
            ClassLoader cl,
            Class<?> levelRendererCls,
            MethodHandle existingBlockPosAsLong) {
        Class<?> mcCls = loadClassOpt(symbols, cl, CLS_MINECRAFT, null);
        Class<?> levelAccessorCls = loadClassOpt(symbols, cl, CLS_LEVEL_ACCESSOR, null);
        Class<?> chunkSourceCls = loadClassOpt(symbols, cl, CLS_CHUNK_SOURCE, null);
        Class<?> levelChunkCls = loadClassOpt(symbols, cl, CLS_LEVEL_CHUNK, null);
        if (mcCls == null || levelAccessorCls == null || chunkSourceCls == null
                || levelChunkCls == null || levelRendererCls == null) {
            return null;
        }
        Class<?> clientLevelCls = loadClassOpt(symbols, cl, CLS_CLIENT_LEVEL, null);
        Class<?> expectedLevelCls = (clientLevelCls != null && levelAccessorCls.isAssignableFrom(clientLevelCls))
                ? clientLevelCls
                : levelAccessorCls;
        MethodHandles.Lookup mcPriv = privateLookupFor(mcCls, null);
        MethodHandles.Lookup laPriv = privateLookupFor(levelAccessorCls, null);
        MethodHandles.Lookup csPriv = privateLookupFor(chunkSourceCls, null);
        MethodHandles.Lookup lcPriv = privateLookupFor(levelChunkCls, null);

        MethodHandle mcGetInstance = adaptOpt(
                bindMethodOpt(
                        symbols, cl, mcPriv, mcCls, CLS_MINECRAFT,
                        "getInstance", "()L" + CLS_MINECRAFT + ";", true, null),
                MT_O_0, null, "Minecraft.getInstance");
        MethodHandle mcLevelGetter = adaptOpt(
                bindFieldOpt(
                        symbols, cl, mcPriv, mcCls, CLS_MINECRAFT,
                        "level", expectedLevelCls, false, true, null),
                MT_O_O, null, "Minecraft.level");
        MethodHandle mcLevelRendererGetter = adaptOpt(
                bindFieldOpt(
                        symbols, cl, mcPriv, mcCls, CLS_MINECRAFT,
                        "levelRenderer", levelRendererCls, false, true, null),
                MT_O_O, null, "Minecraft.levelRenderer");
        MethodHandle levelGetChunkSource = adaptOpt(
                bindMethodOpt(
                        symbols, cl, laPriv, levelAccessorCls, CLS_LEVEL_ACCESSOR,
                        "getChunkSource", "()L" + CLS_CHUNK_SOURCE + ";", false, null),
                MT_O_O, null, "LevelAccessor.getChunkSource");
        MethodHandle chunkSourceGetChunkNow = adaptOpt(
                bindMethodOpt(
                        symbols, cl, csPriv, chunkSourceCls, CLS_CHUNK_SOURCE,
                        "getChunkNow", "(II)L" + CLS_LEVEL_CHUNK + ";", false, null),
                MT_O_OII, null, "ChunkSource.getChunkNow");
        MethodHandle levelChunkGetBlockEntities = adaptOpt(
                bindMethodOpt(
                        symbols, cl, lcPriv, levelChunkCls, CLS_LEVEL_CHUNK,
                        "getBlockEntities", "()Ljava/util/Map;", false, null),
                MT_O_O, null, "LevelChunk.getBlockEntities");
        if (mcGetInstance == null || mcLevelGetter == null || mcLevelRendererGetter == null
                || levelGetChunkSource == null || chunkSourceGetChunkNow == null
                || levelChunkGetBlockEntities == null) {
            return null;
        }

        MethodHandle bpAsLong = existingBlockPosAsLong;
        if (bpAsLong == null) {
            Class<?> bpCls = loadClassOpt(symbols, cl, CLS_BLOCK_POS, null);
            if (bpCls != null) {
                MethodHandles.Lookup bpPriv = privateLookupFor(bpCls, null);
                bpAsLong = adaptOpt(
                        bindMethodOpt(
                                symbols, cl, bpPriv, bpCls, CLS_BLOCK_POS,
                                "asLong", "()J", false, null),
                        MT_J_O, null, "BlockPos.asLong");
            }
        }
        MethodHandle vx = null;
        MethodHandle vy = null;
        MethodHandle vz = null;
        if (bpAsLong == null) {
            Class<?> vecCls = loadClassOpt(symbols, cl, CLS_VEC3I, null);
            if (vecCls != null) {
                MethodHandles.Lookup vecPriv = privateLookupFor(vecCls, null);
                vx = adaptOpt(
                        bindMethodOpt(symbols, cl, vecPriv, vecCls, CLS_VEC3I, "getX", "()I", false, null),
                        MT_I_O, null, "Vec3i.getX");
                vy = adaptOpt(
                        bindMethodOpt(symbols, cl, vecPriv, vecCls, CLS_VEC3I, "getY", "()I", false, null),
                        MT_I_O, null, "Vec3i.getY");
                vz = adaptOpt(
                        bindMethodOpt(symbols, cl, vecPriv, vecCls, CLS_VEC3I, "getZ", "()I", false, null),
                        MT_I_O, null, "Vec3i.getZ");
            }
            if (vx == null || vy == null || vz == null) {
                return null;
            }
        }
        return new LevelChunkMetadataReader(
                mcGetInstance, mcLevelGetter, mcLevelRendererGetter,
                levelGetChunkSource, chunkSourceGetChunkNow, levelChunkGetBlockEntities,
                bpAsLong, vx, vy, vz);
    }

    private static final class CallbackOwnerExtractor {
        static final CallbackOwnerExtractor UNKNOWN = new CallbackOwnerExtractor(false, null);

        final boolean accessible;
        final MethodHandle[] getters;

        CallbackOwnerExtractor(boolean accessible, MethodHandle[] getters) {
            this.accessible = accessible;
            this.getters = getters;
        }
    }

    private final int mcCode;
    private final Layout layout;
    private final String unbindReason;
    private final HostDiagRing diag;

    private final BooleanSupplier owningPredicate;
    private final SectionOwnershipPredicate sectionOwnership;
    private final SectionMetadataProvider metadataProvider;
    private final LevelChunkMetadataReader levelChunkMetaReader;
    private final Consumer<Object> completionHandler;

    private final Class<?> rebuildTaskClass;
    private final Class<?> resortTaskClass;
    private final Class<?> renderSectionClass;
    private final MethodHandle isCancelledGetter;
    private final MethodHandle isCompletedGetter;
    private final MethodHandle renderSectionGetter;

    // Coordinate extraction handles (packed 22/20/22 SectionPos or BlockPos.asLong / SectionPos).
    private final MethodHandle sectionNodeGetter;
    private final MethodHandle renderOriginGetter;
    private final MethodHandle blockPosAsLong;
    private final MethodHandle sectionPosOfBlockPos;
    private final MethodHandle sectionPosX;
    private final MethodHandle sectionPosY;
    private final MethodHandle sectionPosZ;

    // Shared section state, visibility-set, and vanilla notification handles.
    private final Class<?> visibilitySetClass;
    private final MethodHandle visibilitySetCtor;
    private final MethodHandle visibilitySetSetAll;
    private final MethodHandle renderSectionIsDirtyGetter;
    private final MethodHandle renderSectionDispatcherGetter;
    private final MethodHandle dispatcherRendererGetter;
    private final MethodHandle levelRendererAddRecentlyCompiled;

    // 1.21.x CompiledSection handles.
    private final Class<?> compiledSectionClass;
    private final MethodHandle compiledSectionCtor;
    private final MethodHandle compiledBeGetter;
    private final MethodHandle compiledVisGetter;
    private final MethodHandle compiledVisSetter;
    private final MethodHandle renderSectionCompiledGetter;
    private final MethodHandle renderSectionCancelCountGetter;
    private final MethodHandle renderSectionUpdateGlobalBe;
    private final MethodHandle dispatcherToBatchHighGetter;
    private final MethodHandle dispatcherToBatchLowGetter;
    private final MethodHandle rebuildRegionSetter;
    private final Object compiledUncompiled;
    private final Object compiledEmpty;

    // 26.1.2+ SectionMesh / CompiledSectionMesh handles.
    private final Class<?> compiledSectionMeshClass;
    private final MethodHandle sectionMeshGetBe;
    private final MethodHandle sectionMeshClose;
    private final MethodHandle compiledMeshVisGetter;
    private final MethodHandle compiledMeshCtor;
    private final MethodHandle compilerResultsCtor;
    private final MethodHandle resultsBeGetter;
    private final MethodHandle resultsVisSetter;
    private final MethodHandle translucencyPovCtor;
    private final MethodHandle renderSectionMeshGetter;
    private final MethodHandle renderSectionReleaseMesh;
    private final MethodHandle renderSectionUploadedTimeGetter;
    private final MethodHandle renderSectionUploadedTimeSetter;
    private final MethodHandle utilGetMillis;
    private final MethodHandle dispatcherCopyLockGetter;
    private final MethodHandle dispatcherCompileQueueGetter;
    private final MethodHandle compileQueueTasksGetter;
    private final MethodHandle dispatcherUberBuffersGetter;
    private final MethodHandle uberVertexBufferGetter;
    private final MethodHandle uberIndexBufferGetter;
    private final MethodHandle uberRemoveAllocation;
    private final MethodHandle uberStagedAllocationsGetter;
    private final MethodHandle uberSkippedStagedAllocationsGetter;
    private final MethodHandle stagedEntryCallbackGetter;
    private final ClassValue<CallbackOwnerExtractor> callbackOwnerCache;
    private final Object meshUncompiled;
    private final Object meshEmpty;

    // Lock order: commitLock -> copyLock -> pendingReleaseLock.
    // CompileTaskDynamicQueue (when inspecting queued cancelled tasks) is only locked under
    // commitLock before acquiring copyLock.
    private final Object commitLock = new Object();
    private final WeakHashMap<Object, SectionFlightState> sectionFlights =
            new WeakHashMap<Object, SectionFlightState>();
    private volatile boolean hasTrackedTasks;
    private final VesselRuntime.SectionTaskCompletionListener taskCompletionListener;
    private final Object pendingReleaseLock = new Object();
    private final List<PendingRelease> pendingReleases = new ArrayList<PendingRelease>();
    private final AtomicInteger pendingReleaseCount = new AtomicInteger();
    private long pendingGeneration;

    private volatile boolean closed;
    private volatile String lastError;

    private final AtomicLong acceptedCount = new AtomicLong();
    private final AtomicLong passedThroughCount = new AtomicLong();
    private final AtomicLong resortPassThroughCount = new AtomicLong();
    private final AtomicLong errorPassThroughCount = new AtomicLong();
    private final AtomicLong releaseFailureCount = new AtomicLong();

    private VesselSectionCompileDelegate(
            int mcCode,
            Layout layout,
            String unbindReason,
            HostDiagRing diag,
            BooleanSupplier owningPredicate,
            SectionOwnershipPredicate sectionOwnership,
            SectionMetadataProvider metadataProvider,
            Consumer<Object> completionHandler,
            Class<?> rebuildTaskClass,
            Class<?> resortTaskClass,
            Class<?> renderSectionClass,
            MethodHandle isCancelledGetter,
            MethodHandle isCompletedGetter,
            MethodHandle renderSectionGetter,
            MethodHandle sectionNodeGetter,
            MethodHandle renderOriginGetter,
            MethodHandle blockPosAsLong,
            MethodHandle sectionPosOfBlockPos,
            MethodHandle sectionPosX,
            MethodHandle sectionPosY,
            MethodHandle sectionPosZ,
            Class<?> visibilitySetClass,
            MethodHandle visibilitySetCtor,
            MethodHandle visibilitySetSetAll,
            MethodHandle renderSectionIsDirtyGetter,
            MethodHandle renderSectionDispatcherGetter,
            MethodHandle dispatcherRendererGetter,
            MethodHandle levelRendererAddRecentlyCompiled,
            Class<?> compiledSectionClass,
            MethodHandle compiledSectionCtor,
            MethodHandle compiledBeGetter,
            MethodHandle compiledVisGetter,
            MethodHandle compiledVisSetter,
            MethodHandle renderSectionCompiledGetter,
            MethodHandle renderSectionCancelCountGetter,
            MethodHandle renderSectionUpdateGlobalBe,
            MethodHandle dispatcherToBatchHighGetter,
            MethodHandle dispatcherToBatchLowGetter,
            MethodHandle rebuildRegionSetter,
            Object compiledUncompiled,
            Object compiledEmpty,
            Class<?> compiledSectionMeshClass,
            MethodHandle sectionMeshGetBe,
            MethodHandle sectionMeshClose,
            MethodHandle compiledMeshVisGetter,
            MethodHandle compiledMeshCtor,
            MethodHandle compilerResultsCtor,
            MethodHandle resultsBeGetter,
            MethodHandle resultsVisSetter,
            MethodHandle translucencyPovCtor,
            MethodHandle renderSectionMeshGetter,
            MethodHandle renderSectionReleaseMesh,
            MethodHandle renderSectionUploadedTimeGetter,
            MethodHandle renderSectionUploadedTimeSetter,
            MethodHandle utilGetMillis,
            MethodHandle dispatcherCopyLockGetter,
            MethodHandle dispatcherCompileQueueGetter,
            MethodHandle compileQueueTasksGetter,
            MethodHandle dispatcherUberBuffersGetter,
            MethodHandle uberVertexBufferGetter,
            MethodHandle uberIndexBufferGetter,
            MethodHandle uberRemoveAllocation,
            MethodHandle uberStagedAllocationsGetter,
            MethodHandle uberSkippedStagedAllocationsGetter,
            MethodHandle stagedEntryCallbackGetter,
            Object meshUncompiled,
            Object meshEmpty,
            LevelChunkMetadataReader levelChunkMetaReader) {
        this.mcCode = mcCode;
        this.layout = layout;
        this.unbindReason = unbindReason;
        this.diag = diag;
        this.owningPredicate = owningPredicate;
        this.sectionOwnership = sectionOwnership;
        this.metadataProvider = metadataProvider;
        this.levelChunkMetaReader = levelChunkMetaReader;
        this.completionHandler = completionHandler;
        this.rebuildTaskClass = rebuildTaskClass;
        this.resortTaskClass = resortTaskClass;
        this.renderSectionClass = renderSectionClass;
        this.isCancelledGetter = isCancelledGetter;
        this.isCompletedGetter = isCompletedGetter;
        this.renderSectionGetter = renderSectionGetter;
        this.sectionNodeGetter = sectionNodeGetter;
        this.renderOriginGetter = renderOriginGetter;
        this.blockPosAsLong = blockPosAsLong;
        this.sectionPosOfBlockPos = sectionPosOfBlockPos;
        this.sectionPosX = sectionPosX;
        this.sectionPosY = sectionPosY;
        this.sectionPosZ = sectionPosZ;
        this.visibilitySetClass = visibilitySetClass;
        this.visibilitySetCtor = visibilitySetCtor;
        this.visibilitySetSetAll = visibilitySetSetAll;
        this.renderSectionIsDirtyGetter = renderSectionIsDirtyGetter;
        this.renderSectionDispatcherGetter = renderSectionDispatcherGetter;
        this.dispatcherRendererGetter = dispatcherRendererGetter;
        this.levelRendererAddRecentlyCompiled = levelRendererAddRecentlyCompiled;
        this.compiledSectionClass = compiledSectionClass;
        this.compiledSectionCtor = compiledSectionCtor;
        this.compiledBeGetter = compiledBeGetter;
        this.compiledVisGetter = compiledVisGetter;
        this.compiledVisSetter = compiledVisSetter;
        this.renderSectionCompiledGetter = renderSectionCompiledGetter;
        this.renderSectionCancelCountGetter = renderSectionCancelCountGetter;
        this.renderSectionUpdateGlobalBe = renderSectionUpdateGlobalBe;
        this.dispatcherToBatchHighGetter = dispatcherToBatchHighGetter;
        this.dispatcherToBatchLowGetter = dispatcherToBatchLowGetter;
        this.rebuildRegionSetter = rebuildRegionSetter;
        this.compiledUncompiled = compiledUncompiled;
        this.compiledEmpty = compiledEmpty;
        this.compiledSectionMeshClass = compiledSectionMeshClass;
        this.sectionMeshGetBe = sectionMeshGetBe;
        this.sectionMeshClose = sectionMeshClose;
        this.compiledMeshVisGetter = compiledMeshVisGetter;
        this.compiledMeshCtor = compiledMeshCtor;
        this.compilerResultsCtor = compilerResultsCtor;
        this.resultsBeGetter = resultsBeGetter;
        this.resultsVisSetter = resultsVisSetter;
        this.translucencyPovCtor = translucencyPovCtor;
        this.renderSectionMeshGetter = renderSectionMeshGetter;
        this.renderSectionReleaseMesh = renderSectionReleaseMesh;
        this.renderSectionUploadedTimeGetter = renderSectionUploadedTimeGetter;
        this.renderSectionUploadedTimeSetter = renderSectionUploadedTimeSetter;
        this.utilGetMillis = utilGetMillis;
        this.dispatcherCopyLockGetter = dispatcherCopyLockGetter;
        this.dispatcherCompileQueueGetter = dispatcherCompileQueueGetter;
        this.compileQueueTasksGetter = compileQueueTasksGetter;
        this.dispatcherUberBuffersGetter = dispatcherUberBuffersGetter;
        this.uberVertexBufferGetter = uberVertexBufferGetter;
        this.uberIndexBufferGetter = uberIndexBufferGetter;
        this.uberRemoveAllocation = uberRemoveAllocation;
        this.uberStagedAllocationsGetter = uberStagedAllocationsGetter;
        this.uberSkippedStagedAllocationsGetter = uberSkippedStagedAllocationsGetter;
        this.stagedEntryCallbackGetter = stagedEntryCallbackGetter;
        final Class<?> rsCls = renderSectionClass;
        this.callbackOwnerCache = (layout == Layout.SECTION_MESH && completionHandler == null
                && rsCls != null && stagedEntryCallbackGetter != null)
                ? new ClassValue<CallbackOwnerExtractor>() {
                    @Override
                    protected CallbackOwnerExtractor computeValue(Class<?> type) {
                        return buildCallbackOwnerExtractor(type, rsCls);
                    }
                }
                : null;
        this.meshUncompiled = meshUncompiled;
        this.meshEmpty = meshEmpty;
        this.taskCompletionListener =
                (layout != Layout.UNBOUND && completionHandler == null && renderSectionGetter != null)
                        ? new VesselRuntime.SectionTaskCompletionListener() {
                            @Override
                            public void onSectionTaskCompleted(Object task) {
                                notifyTaskCompleted(task);
                            }

                            @Override
                            public void onSectionTaskStarted(Object task) {
                                notifyTaskStarted(task);
                            }

                            @Override
                            public void onSectionTaskCancelled(Object task) {
                                notifyTaskCancelled(task);
                            }
                        }
                        : null;
    }

    private VesselSectionCompileDelegate registerCompletionListener() {
        if (taskCompletionListener != null && !closed) {
            VesselRuntime.registerSectionTaskCompletionListener(taskCompletionListener);
        }
        return this;
    }

    /**
     * Binds a delegate using {@code symbols} and a per-section ownership predicate. Clean, already
     * compiled sections preserve existing {@code renderableBlockEntities} and
     * {@code visibilitySet}. Dirty or uncompiled sections read fresh block entities from the loaded
     * client {@code LevelChunk.getBlockEntities()} (with an open {@code VisibilitySet}) when those
     * symbols are mapped and match the dispatcher's {@code LevelRenderer}; otherwise they fail open
     * to vanilla unless a {@link SectionMetadataProvider} supplies fresh
     * {@code renderableBlockEntities}.
     */
    public static VesselSectionCompileDelegate bind(
            SymbolTable symbols,
            ClassLoader loader,
            SectionOwnershipPredicate sectionOwnership,
            HostDiagRing diag) {
        return bind(symbols, loader, null, sectionOwnership, null, diag);
    }

    /**
     * Binds a delegate using {@code symbols} with optional global and per-section ownership checks
     * and an optional {@link SectionMetadataProvider}.
     *
     * <p>If any required symbol fails to bind, or if both {@code owningPredicate} and
     * {@code sectionOwnership} are {@code null}, returns a valid fail-open instance whose
     * {@link #isBound()} returns {@code false}.
     */
    public static VesselSectionCompileDelegate bind(
            SymbolTable symbols,
            ClassLoader loader,
            BooleanSupplier owningPredicate,
            SectionOwnershipPredicate sectionOwnership,
            SectionMetadataProvider metadataProvider,
            HostDiagRing diag) {
        return bindInternal(
                symbols, loader, owningPredicate, sectionOwnership, metadataProvider, null, diag);
    }

    /**
     * Binds a delegate that verifies task type, cancellation/completion state, and ownership via
     * {@code symbols}, then delegates metadata-only installation to {@code completionHandler}
     * before atomically marking {@code isCompleted} {@code true}.
     *
     * <p>If {@code completionHandler} throws, the delegate fails open ({@code return false})
     * without setting {@code isCompleted}.
     */
    public static VesselSectionCompileDelegate bindWithCompletionHandler(
            SymbolTable symbols,
            ClassLoader loader,
            BooleanSupplier owningPredicate,
            SectionOwnershipPredicate sectionOwnership,
            Consumer<Object> completionHandler,
            HostDiagRing diag) {
        Objects.requireNonNull(completionHandler, "completionHandler");
        return bindInternal(
                symbols, loader, owningPredicate, sectionOwnership, null, completionHandler, diag);
    }

    private static VesselSectionCompileDelegate bindInternal(
            SymbolTable symbols,
            ClassLoader loader,
            BooleanSupplier owningPredicate,
            SectionOwnershipPredicate sectionOwnership,
            SectionMetadataProvider metadataProvider,
            Consumer<Object> completionHandler,
            HostDiagRing diag) {
        Objects.requireNonNull(symbols, "symbols");
        ClassLoader cl = loader != null
                ? loader
                : VesselSectionCompileDelegate.class.getClassLoader();
        int mc = symbols.mcCode();
        boolean sectionMeshMode =
                Integer.compareUnsigned(mc, SymbolTable.IDENTITY_MIN_MC_CODE) >= 0;

        Class<?> resortTaskCls = loadClassOpt(symbols, cl, CLS_RESORT_TASK, diag);
        if (owningPredicate == null && sectionOwnership == null) {
            return unbound(mc, resortTaskCls, "no ownership predicate configured", diag);
        }

        Class<?> rebuildTaskCls = loadClassOpt(symbols, cl, CLS_REBUILD_TASK, diag);
        if (rebuildTaskCls == null) {
            return unbound(mc, resortTaskCls, "missing class " + CLS_REBUILD_TASK, diag);
        }
        if (resortTaskCls == null) {
            return unbound(mc, null, "missing class " + CLS_RESORT_TASK, diag);
        }
        if (resortTaskCls.isAssignableFrom(rebuildTaskCls)) {
            return unbound(
                    mc,
                    resortTaskCls,
                    "invalid mapping: ResortTransparencyTask is assignable from RebuildTask",
                    diag);
        }

        Class<?> compileTaskCls = loadClassOpt(symbols, cl, CLS_COMPILE_TASK, diag);
        if (compileTaskCls == null) {
            return unbound(mc, resortTaskCls, "missing class " + CLS_COMPILE_TASK, diag);
        }
        if (!compileTaskCls.isAssignableFrom(rebuildTaskCls)) {
            return unbound(
                    mc,
                    resortTaskCls,
                    "invalid mapping: RebuildTask does not extend CompileTask",
                    diag);
        }

        MethodHandles.Lookup compilePriv = privateLookupFor(compileTaskCls, diag);
        MethodHandle isCancelled = adaptOpt(
                bindFieldOpt(
                        symbols, cl, compilePriv, compileTaskCls, CLS_COMPILE_TASK,
                        "isCancelled", AtomicBoolean.class, false, true, diag),
                MT_AB_O, diag, "CompileTask.isCancelled");
        if (isCancelled == null) {
            return unbound(mc, resortTaskCls, "missing field CompileTask.isCancelled", diag);
        }

        MethodHandle isCompleted = adaptOpt(
                bindFieldOpt(
                        symbols, cl, compilePriv, compileTaskCls, CLS_COMPILE_TASK,
                        "isCompleted", AtomicBoolean.class, false, true, diag),
                MT_AB_O, diag, "CompileTask.isCompleted");
        if (sectionMeshMode && isCompleted == null) {
            return unbound(mc, resortTaskCls, "missing field CompileTask.isCompleted", diag);
        }

        boolean needsRenderSection =
                completionHandler == null || sectionOwnership != null || metadataProvider != null;
        boolean needsCoords = sectionOwnership != null || metadataProvider != null;

        Class<?> renderSectionCls = null;
        MethodHandle renderSectionGetter = null;
        MethodHandle sectionNodeGetter = null;
        MethodHandle renderOriginGetter = null;
        MethodHandle blockPosAsLong = null;
        MethodHandle sectionPosOfBlockPos = null;
        MethodHandle sectionPosX = null;
        MethodHandle sectionPosY = null;
        MethodHandle sectionPosZ = null;

        if (needsRenderSection) {
            renderSectionCls = loadClassOpt(symbols, cl, CLS_RENDER_SECTION, diag);
            if (renderSectionCls == null) {
                return unbound(mc, resortTaskCls, "missing class " + CLS_RENDER_SECTION, diag);
            }
            MethodHandles.Lookup rebuildPriv = privateLookupFor(rebuildTaskCls, diag);
            renderSectionGetter = adaptOpt(
                    bindFieldOpt(
                            symbols, cl, rebuildPriv, rebuildTaskCls, CLS_REBUILD_TASK,
                            "this$1", renderSectionCls, false, true, diag),
                    MT_O_O, diag, "RebuildTask.this$1");
            if (renderSectionGetter == null) {
                renderSectionGetter = adaptOpt(
                        bindFieldOpt(
                                symbols, cl, compilePriv, compileTaskCls, CLS_COMPILE_TASK,
                                "this$1", renderSectionCls, false, true, diag),
                        MT_O_O, diag, "CompileTask.this$1");
            }
            if (renderSectionGetter == null) {
                return unbound(mc, resortTaskCls, "missing field RebuildTask.this$1", diag);
            }
        }

        if (needsCoords || (!sectionMeshMode && completionHandler == null)) {
            MethodHandles.Lookup rsPriv = privateLookupFor(renderSectionCls, diag);
            if (sectionMeshMode) {
                sectionNodeGetter = adaptOpt(
                        bindMethodOpt(
                                symbols, cl, rsPriv, renderSectionCls, CLS_RENDER_SECTION,
                                "getSectionNode", "()J", false, diag),
                        MT_J_O, diag, "RenderSection.getSectionNode");
                if (sectionNodeGetter == null) {
                    sectionNodeGetter = adaptOpt(
                            bindFieldOpt(
                                    symbols, cl, rsPriv, renderSectionCls, CLS_RENDER_SECTION,
                                    "sectionNode", long.class, false, true, diag),
                            MT_J_O, diag, "RenderSection.sectionNode");
                }
            }
            if (sectionNodeGetter == null) {
                String originMethod = sectionMeshMode ? "getRenderOrigin" : "getOrigin";
                renderOriginGetter = adaptOpt(
                        bindMethodOpt(
                                symbols, cl, rsPriv, renderSectionCls, CLS_RENDER_SECTION,
                                originMethod, "()L" + CLS_BLOCK_POS + ";", false, diag),
                        MT_O_O, diag, "RenderSection." + originMethod);
                if (renderOriginGetter == null) {
                    Class<?> bpCls = loadClassOpt(symbols, cl, CLS_BLOCK_POS, diag);
                    if (bpCls != null) {
                        String originField = sectionMeshMode ? "renderOrigin" : "origin";
                        renderOriginGetter = adaptOpt(
                                bindFieldOpt(
                                        symbols, cl, rsPriv, renderSectionCls, CLS_RENDER_SECTION,
                                        originField, bpCls, false, true, diag),
                                MT_O_O, diag, "RenderSection." + originField);
                    }
                }
                if (renderOriginGetter != null) {
                    Class<?> bpCls = loadClassOpt(symbols, cl, CLS_BLOCK_POS, diag);
                    if (bpCls != null) {
                        MethodHandles.Lookup bpPriv = privateLookupFor(bpCls, diag);
                        blockPosAsLong = adaptOpt(
                                bindMethodOpt(
                                        symbols, cl, bpPriv, bpCls, CLS_BLOCK_POS,
                                        "asLong", "()J", false, diag),
                                MT_J_O, diag, "BlockPos.asLong");
                    }
                    if (blockPosAsLong == null) {
                        Class<?> spCls = loadClassOpt(symbols, cl, CLS_SECTION_POS, diag);
                        if (spCls != null) {
                            MethodHandles.Lookup spPriv = privateLookupFor(spCls, diag);
                            sectionPosOfBlockPos = adaptOpt(
                                    bindMethodOpt(
                                            symbols, cl, spPriv, spCls, CLS_SECTION_POS,
                                            "of",
                                            "(L" + CLS_BLOCK_POS + ";)L" + CLS_SECTION_POS + ";",
                                            true, diag),
                                    MT_O_O, diag, "SectionPos.of");
                            sectionPosX = adaptOpt(
                                    bindMethodOpt(
                                            symbols, cl, spPriv, spCls, CLS_SECTION_POS,
                                            "x", "()I", false, diag),
                                    MT_I_O, diag, "SectionPos.x");
                            sectionPosY = adaptOpt(
                                    bindMethodOpt(
                                            symbols, cl, spPriv, spCls, CLS_SECTION_POS,
                                            "y", "()I", false, diag),
                                    MT_I_O, diag, "SectionPos.y");
                            sectionPosZ = adaptOpt(
                                    bindMethodOpt(
                                            symbols, cl, spPriv, spCls, CLS_SECTION_POS,
                                            "z", "()I", false, diag),
                                    MT_I_O, diag, "SectionPos.z");
                        }
                    }
                }
            }
            boolean hasOriginDecoder = renderOriginGetter != null
                    && (blockPosAsLong != null
                            || (sectionPosOfBlockPos != null
                                    && sectionPosX != null
                                    && sectionPosY != null
                                    && sectionPosZ != null));
            if (!hasOriginDecoder) {
                renderOriginGetter = null;
                blockPosAsLong = null;
                sectionPosOfBlockPos = null;
                sectionPosX = null;
                sectionPosY = null;
                sectionPosZ = null;
            }
            if (needsCoords && sectionNodeGetter == null && !hasOriginDecoder) {
                return unbound(mc, resortTaskCls, "missing section coordinate mapping", diag);
            }
        }

        Layout resolvedLayout = sectionMeshMode ? Layout.SECTION_MESH : Layout.COMPILED_SECTION;
        if (completionHandler != null) {
            return new VesselSectionCompileDelegate(
                    mc, resolvedLayout, null, diag,
                    owningPredicate, sectionOwnership, null, completionHandler,
                    rebuildTaskCls, resortTaskCls, renderSectionCls, isCancelled, isCompleted,
                    renderSectionGetter, sectionNodeGetter, renderOriginGetter, blockPosAsLong,
                    sectionPosOfBlockPos, sectionPosX, sectionPosY, sectionPosZ,
                    null, null, null, null, null, null, null,
                    null, null, null, null, null, null, null, null, null, null, null, null, null,
                    null, null, null, null, null, null, null, null, null, null, null, null, null,
                    null, null, null, null, null, null, null, null, null, null, null, null, null,
                    null);
        }

        Class<?> visCls = loadClassOpt(symbols, cl, CLS_VISIBILITY_SET, diag);
        if (visCls == null) {
            return unbound(mc, resortTaskCls, "missing class " + CLS_VISIBILITY_SET, diag);
        }
        MethodHandles.Lookup visPriv = privateLookupFor(visCls, diag);
        MethodHandle visCtor = bindCtorOpt(
                symbols, cl, visPriv, visCls, CLS_VISIBILITY_SET, "()V",
                new Class<?>[0], MT_O_0, diag);
        MethodHandle visSetAll = adaptOpt(
                bindMethodOpt(
                        symbols, cl, visPriv, visCls, CLS_VISIBILITY_SET,
                        "setAll", "(Z)V", false, diag),
                MT_V_OZ, diag, "VisibilitySet.setAll");
        if (visCtor == null || visSetAll == null) {
            return unbound(mc, resortTaskCls, "missing VisibilitySet ctor or setAll", diag);
        }

        MethodHandles.Lookup rsPriv = privateLookupFor(renderSectionCls, diag);
        MethodHandle renderSectionIsDirty = adaptOpt(
                bindMethodOpt(
                        symbols, cl, rsPriv, renderSectionCls, CLS_RENDER_SECTION,
                        "isDirty", "()Z", false, diag),
                MT_Z_O, diag, "RenderSection.isDirty");
        if (renderSectionIsDirty == null) {
            renderSectionIsDirty = adaptOpt(
                    bindFieldOpt(
                            symbols, cl, rsPriv, renderSectionCls, CLS_RENDER_SECTION,
                            "dirty", boolean.class, false, true, diag),
                    MT_Z_O, diag, "RenderSection.dirty");
        }

        Class<?> dispatcherCls = loadClassOpt(symbols, cl, CLS_DISPATCHER, diag);
        Class<?> levelRendererCls = loadClassOpt(symbols, cl, CLS_LEVEL_RENDERER, diag);
        if (dispatcherCls == null || levelRendererCls == null) {
            return unbound(
                    mc,
                    resortTaskCls,
                    "missing class " + (dispatcherCls == null ? CLS_DISPATCHER : CLS_LEVEL_RENDERER),
                    diag);
        }
        MethodHandles.Lookup dispPriv = privateLookupFor(dispatcherCls, diag);
        MethodHandles.Lookup lrPriv = privateLookupFor(levelRendererCls, diag);
        MethodHandle renderSectionDispatcherGetter = adaptOpt(
                bindFieldOpt(
                        symbols, cl, rsPriv, renderSectionCls, CLS_RENDER_SECTION,
                        "this$0", dispatcherCls, false, true, diag),
                MT_O_O, diag, "RenderSection.this$0");
        MethodHandle dispatcherRendererGetter = adaptOpt(
                bindFieldOpt(
                        symbols, cl, dispPriv, dispatcherCls, CLS_DISPATCHER,
                        "renderer", levelRendererCls, false, true, diag),
                MT_O_O, diag, "SectionRenderDispatcher.renderer");
        MethodHandle levelRendererAddRecentlyCompiled = adaptOpt(
                bindMethodOpt(
                        symbols, cl, lrPriv, levelRendererCls, CLS_LEVEL_RENDERER,
                        "addRecentlyCompiledSection",
                        "(L" + CLS_RENDER_SECTION + ";)V", false, diag),
                MT_V_OO, diag, "LevelRenderer.addRecentlyCompiledSection");
        if (renderSectionDispatcherGetter == null
                || dispatcherRendererGetter == null
                || levelRendererAddRecentlyCompiled == null) {
            return unbound(mc, resortTaskCls, "missing section notification mapping", diag);
        }

        LevelChunkMetadataReader levelChunkMetaReader = (metadataProvider == null)
                ? bindLevelChunkMetadataReader(symbols, cl, levelRendererCls, blockPosAsLong)
                : null;

        if (sectionMeshMode) {
            Class<?> meshCls = loadClassOpt(symbols, cl, CLS_SECTION_MESH, diag);
            Class<?> compiledMeshCls = loadClassOpt(symbols, cl, CLS_COMPILED_SECTION_MESH, diag);
            Class<?> resultsCls = loadClassOpt(symbols, cl, CLS_COMPILER_RESULTS, diag);
            Class<?> povCls = loadClassOpt(symbols, cl, CLS_TRANSLUCENCY_POV, diag);
            if (meshCls == null || compiledMeshCls == null
                    || resultsCls == null || povCls == null) {
                return unbound(mc, resortTaskCls, "missing 26.1.2+ SectionMesh class mapping", diag);
            }
            MethodHandles.Lookup meshPriv = privateLookupFor(meshCls, diag);
            MethodHandles.Lookup cmPriv = privateLookupFor(compiledMeshCls, diag);
            MethodHandles.Lookup resPriv = privateLookupFor(resultsCls, diag);
            MethodHandles.Lookup povPriv = privateLookupFor(povCls, diag);

            MethodHandle sectionMeshGetBe = adaptOpt(
                    bindMethodOpt(
                            symbols, cl, meshPriv, meshCls, CLS_SECTION_MESH,
                            "getRenderableBlockEntities", "()Ljava/util/List;", false, diag),
                    MT_O_O, diag, "SectionMesh.getRenderableBlockEntities");
            MethodHandle compiledMeshVisGetter = adaptOpt(
                    bindFieldOpt(
                            symbols, cl, cmPriv, compiledMeshCls, CLS_COMPILED_SECTION_MESH,
                            "visibilitySet", visCls, false, true, diag),
                    MT_O_O, diag, "CompiledSectionMesh.visibilitySet");
            MethodHandle compiledMeshCtor = bindCtorOpt(
                    symbols, cl, cmPriv, compiledMeshCls, CLS_COMPILED_SECTION_MESH,
                    "(L" + CLS_TRANSLUCENCY_POV + ";L" + CLS_COMPILER_RESULTS + ";)V",
                    new Class<?>[]{povCls, resultsCls}, MT_O_OO, diag);
            MethodHandle compilerResultsCtor = bindCtorOpt(
                    symbols, cl, resPriv, resultsCls, CLS_COMPILER_RESULTS, "()V",
                    new Class<?>[0], MT_O_0, diag);
            MethodHandle resultsBeGetter = adaptOpt(
                    bindFieldOpt(
                            symbols, cl, resPriv, resultsCls, CLS_COMPILER_RESULTS,
                            "blockEntities", List.class, false, true, diag),
                    MT_O_O, diag, "SectionCompiler$Results.blockEntities");
            MethodHandle resultsVisSetter = adaptOpt(
                    bindFieldOpt(
                            symbols, cl, resPriv, resultsCls, CLS_COMPILER_RESULTS,
                            "visibilitySet", visCls, false, false, diag),
                    MT_V_OO, diag, "SectionCompiler$Results.visibilitySet");
            MethodHandle translucencyPovCtor = bindCtorOpt(
                    symbols, cl, povPriv, povCls, CLS_TRANSLUCENCY_POV, "()V",
                    new Class<?>[0], MT_O_0, diag);
            MethodHandle renderSectionMeshGetter = adaptOpt(
                    bindFieldOpt(
                            symbols, cl, rsPriv, renderSectionCls, CLS_RENDER_SECTION,
                            "sectionMesh", AtomicReference.class, false, true, diag),
                    MT_AR_O, diag, "RenderSection.sectionMesh");
            MethodHandle renderSectionReleaseMesh = adaptOpt(
                    bindMethodOpt(
                            symbols, cl, rsPriv, renderSectionCls, CLS_RENDER_SECTION,
                            "releaseSectionMesh",
                            "(L" + CLS_SECTION_MESH + ";)V", false, diag),
                    MT_V_OO, diag, "RenderSection.releaseSectionMesh");
            MethodHandle dispatcherCopyLockGetter = adaptOpt(
                    bindFieldOpt(
                            symbols, cl, dispPriv, dispatcherCls, CLS_DISPATCHER,
                            "copyLock", Lock.class, false, true, diag),
                    MT_O_O, diag, "SectionRenderDispatcher.copyLock");

            if (sectionMeshGetBe == null || compiledMeshVisGetter == null
                    || compiledMeshCtor == null || compilerResultsCtor == null
                    || resultsBeGetter == null || resultsVisSetter == null
                    || translucencyPovCtor == null || renderSectionMeshGetter == null
                    || renderSectionReleaseMesh == null || dispatcherCopyLockGetter == null) {
                return unbound(
                        mc, resortTaskCls, "missing 26.1.2+ SectionMesh member mapping", diag);
            }

            if (sectionNodeGetter == null) {
                sectionNodeGetter = adaptOpt(
                        bindMethodOpt(
                                symbols, cl, rsPriv, renderSectionCls, CLS_RENDER_SECTION,
                                "getSectionNode", "()J", false, diag),
                        MT_J_O, diag, "RenderSection.getSectionNode");
                if (sectionNodeGetter == null) {
                    sectionNodeGetter = adaptOpt(
                            bindFieldOpt(
                                    symbols, cl, rsPriv, renderSectionCls, CLS_RENDER_SECTION,
                                    "sectionNode", long.class, false, true, diag),
                            MT_J_O, diag, "RenderSection.sectionNode");
                }
            }

            MethodHandle uploadedTimeGetter = adaptOpt(
                    bindFieldOpt(
                            symbols, cl, rsPriv, renderSectionCls, CLS_RENDER_SECTION,
                            "uploadedTime", long.class, false, true, diag),
                    MT_J_O, diag, "RenderSection.uploadedTime");
            MethodHandle uploadedTimeSetter = adaptOpt(
                    bindFieldOpt(
                            symbols, cl, rsPriv, renderSectionCls, CLS_RENDER_SECTION,
                            "uploadedTime", long.class, false, false, diag),
                    MT_V_OJ, diag, "RenderSection.uploadedTime");
            MethodHandle utilGetMillis = null;
            Class<?> utilCls = loadClassOpt(symbols, cl, CLS_UTIL, diag);
            if (utilCls != null) {
                MethodHandles.Lookup utilPriv = privateLookupFor(utilCls, diag);
                utilGetMillis = adaptOpt(
                        bindMethodOpt(
                                symbols, cl, utilPriv, utilCls, CLS_UTIL,
                                "getMillis", "()J", true, diag),
                        MT_J_0, diag, "Util.getMillis");
            }

            MethodHandle sectionMeshClose = adaptOpt(
                    bindMethodOpt(
                            symbols, cl, meshPriv, meshCls, CLS_SECTION_MESH,
                            "close", "()V", false, diag),
                    MT_V_O, diag, "SectionMesh.close");
            MethodHandle dispatcherUberBuffersGetter = adaptOpt(
                    bindFieldOpt(
                            symbols, cl, dispPriv, dispatcherCls, CLS_DISPATCHER,
                            "chunkUberBuffers", Map.class, false, true, diag),
                    MT_O_O, diag, "SectionRenderDispatcher.chunkUberBuffers");
            MethodHandle dispatcherCompileQueueGetter = null;
            MethodHandle compileQueueTasksGetter = null;
            Class<?> compileQueueCls = loadClassOpt(symbols, cl, CLS_COMPILE_QUEUE, diag);
            if (compileQueueCls != null) {
                dispatcherCompileQueueGetter = adaptOpt(
                        bindFieldOpt(
                                symbols, cl, dispPriv, dispatcherCls, CLS_DISPATCHER,
                                "compileQueue", compileQueueCls, false, true, diag),
                        MT_O_O, diag, "SectionRenderDispatcher.compileQueue");
                if (dispatcherCompileQueueGetter != null) {
                    MethodHandles.Lookup cqPriv = privateLookupFor(compileQueueCls, diag);
                    compileQueueTasksGetter = adaptOpt(
                            bindFieldOpt(
                                    symbols, cl, cqPriv, compileQueueCls, CLS_COMPILE_QUEUE,
                                    "tasks", List.class, false, true, diag),
                            MT_O_O, diag, "CompileTaskDynamicQueue.tasks");
                }
            }

            MethodHandle uberVertexBufferGetter = null;
            MethodHandle uberIndexBufferGetter = null;
            MethodHandle uberRemoveAllocation = null;
            MethodHandle uberStagedAllocationsGetter = null;
            MethodHandle uberSkippedStagedAllocationsGetter = null;
            MethodHandle stagedEntryCallbackGetter = null;
            Class<?> uberGroupCls = loadClassOpt(symbols, cl, CLS_SECTION_UBER_BUFFERS, diag);
            Class<?> uberBufCls = loadClassOpt(symbols, cl, CLS_UBER_GPU_BUFFER, diag);
            if (uberGroupCls != null && uberBufCls != null) {
                MethodHandles.Lookup ugPriv = privateLookupFor(uberGroupCls, diag);
                MethodHandles.Lookup ubPriv = privateLookupFor(uberBufCls, diag);
                uberVertexBufferGetter = adaptOpt(
                        bindFieldOpt(
                                symbols, cl, ugPriv, uberGroupCls, CLS_SECTION_UBER_BUFFERS,
                                "vertexBuffer", uberBufCls, false, true, diag),
                        MT_O_O, diag, "SectionUberBuffers.vertexBuffer");
                uberIndexBufferGetter = adaptOpt(
                        bindFieldOpt(
                                symbols, cl, ugPriv, uberGroupCls, CLS_SECTION_UBER_BUFFERS,
                                "indexBuffer", uberBufCls, false, true, diag),
                        MT_O_O, diag, "SectionUberBuffers.indexBuffer");
                uberRemoveAllocation = adaptOpt(
                        bindMethodOpt(
                                symbols, cl, ubPriv, uberBufCls, CLS_UBER_GPU_BUFFER,
                                "removeAllocation", "(Ljava/lang/Object;)V", false, diag),
                        MT_V_OO, diag, "UberGpuBuffer.removeAllocation");
                uberStagedAllocationsGetter = adaptOpt(
                        bindFieldOpt(
                                symbols, cl, ubPriv, uberBufCls, CLS_UBER_GPU_BUFFER,
                                "stagedAllocations", Map.class, false, true, diag),
                        MT_O_O, diag, "UberGpuBuffer.stagedAllocations");
                uberSkippedStagedAllocationsGetter = adaptOpt(
                        bindFieldOpt(
                                symbols, cl, ubPriv, uberBufCls, CLS_UBER_GPU_BUFFER,
                                "skippedStagedAllocations", Set.class, false, true, diag),
                        MT_O_O, diag, "UberGpuBuffer.skippedStagedAllocations");
                Class<?> stagedEntryCls = loadClassOpt(symbols, cl, CLS_STAGED_ALLOC_ENTRY, diag);
                if (stagedEntryCls != null) {
                    MethodHandles.Lookup sePriv = privateLookupFor(stagedEntryCls, diag);
                    stagedEntryCallbackGetter = adaptOpt(
                            bindFieldOpt(
                                    symbols, cl, sePriv, stagedEntryCls, CLS_STAGED_ALLOC_ENTRY,
                                    "callback", Object.class, false, true, diag),
                            MT_O_O, diag, "UberGpuBuffer$StagedAllocationEntry.callback");
                }
            }

            Object meshUncompiled = readStaticFieldOpt(
                    symbols, cl, cmPriv, compiledMeshCls, CLS_COMPILED_SECTION_MESH,
                    "UNCOMPILED", meshCls, diag);
            Object meshEmpty = readStaticFieldOpt(
                    symbols, cl, cmPriv, compiledMeshCls, CLS_COMPILED_SECTION_MESH,
                    "EMPTY", meshCls, diag);

            return new VesselSectionCompileDelegate(
                    mc, Layout.SECTION_MESH, null, diag,
                    owningPredicate, sectionOwnership, metadataProvider, null,
                    rebuildTaskCls, resortTaskCls, renderSectionCls, isCancelled, isCompleted,
                    renderSectionGetter, sectionNodeGetter, renderOriginGetter, blockPosAsLong,
                    sectionPosOfBlockPos, sectionPosX, sectionPosY, sectionPosZ,
                    visCls, visCtor, visSetAll, renderSectionIsDirty,
                    renderSectionDispatcherGetter, dispatcherRendererGetter,
                    levelRendererAddRecentlyCompiled,
                    null, null, null, null, null, null, null, null, null, null, null, null, null,
                    compiledMeshCls, sectionMeshGetBe, sectionMeshClose, compiledMeshVisGetter,
                    compiledMeshCtor, compilerResultsCtor, resultsBeGetter, resultsVisSetter,
                    translucencyPovCtor, renderSectionMeshGetter, renderSectionReleaseMesh,
                    uploadedTimeGetter, uploadedTimeSetter, utilGetMillis,
                    dispatcherCopyLockGetter, dispatcherCompileQueueGetter, compileQueueTasksGetter,
                    dispatcherUberBuffersGetter, uberVertexBufferGetter, uberIndexBufferGetter,
                    uberRemoveAllocation, uberStagedAllocationsGetter,
                    uberSkippedStagedAllocationsGetter, stagedEntryCallbackGetter,
                    meshUncompiled, meshEmpty, levelChunkMetaReader).registerCompletionListener();
        }

        Class<?> compiledCls = loadClassOpt(symbols, cl, CLS_COMPILED_SECTION, diag);
        if (compiledCls == null) {
            return unbound(mc, resortTaskCls, "missing class " + CLS_COMPILED_SECTION, diag);
        }
        MethodHandles.Lookup csPriv = privateLookupFor(compiledCls, diag);
        MethodHandle compiledCtor = bindCtorOpt(
                symbols, cl, csPriv, compiledCls, CLS_COMPILED_SECTION, "()V",
                new Class<?>[0], MT_O_0, diag);
        MethodHandle compiledBeGetter = adaptOpt(
                bindFieldOpt(
                        symbols, cl, csPriv, compiledCls, CLS_COMPILED_SECTION,
                        "renderableBlockEntities", List.class, false, true, diag),
                MT_O_O, diag, "CompiledSection.renderableBlockEntities");
        MethodHandle compiledVisGetter = adaptOpt(
                bindFieldOpt(
                        symbols, cl, csPriv, compiledCls, CLS_COMPILED_SECTION,
                        "visibilitySet", visCls, false, true, diag),
                MT_O_O, diag, "CompiledSection.visibilitySet");
        MethodHandle compiledVisSetter = adaptOpt(
                bindFieldOpt(
                        symbols, cl, csPriv, compiledCls, CLS_COMPILED_SECTION,
                        "visibilitySet", visCls, false, false, diag),
                MT_V_OO, diag, "CompiledSection.visibilitySet");
        MethodHandle renderSectionCompiledGetter = adaptOpt(
                bindFieldOpt(
                        symbols, cl, rsPriv, renderSectionCls, CLS_RENDER_SECTION,
                        "compiled", AtomicReference.class, false, true, diag),
                MT_AR_O, diag, "RenderSection.compiled");

        if (compiledCtor == null || compiledBeGetter == null || compiledVisGetter == null
                || compiledVisSetter == null || renderSectionCompiledGetter == null) {
            return unbound(mc, resortTaskCls, "missing 1.21.x CompiledSection member mapping", diag);
        }

        MethodHandle cancelCountGetter = adaptOpt(
                bindFieldOpt(
                        symbols, cl, rsPriv, renderSectionCls, CLS_RENDER_SECTION,
                        "initialCompilationCancelCount", AtomicInteger.class, false, true, diag),
                MT_AI_O, diag, "RenderSection.initialCompilationCancelCount");
        MethodHandle updateGlobalBe = adaptOpt(
                bindMethodOpt(
                        symbols, cl, rsPriv, renderSectionCls, CLS_RENDER_SECTION,
                        "updateGlobalBlockEntities", "(Ljava/util/Collection;)V", false, diag),
                MT_V_OO, diag, "RenderSection.updateGlobalBlockEntities");
        MethodHandle toBatchHighGetter = adaptOpt(
                bindFieldOpt(
                        symbols, cl, dispPriv, dispatcherCls, CLS_DISPATCHER,
                        "toBatchHighPriority", Queue.class, false, true, diag),
                MT_O_O, diag, "SectionRenderDispatcher.toBatchHighPriority");
        MethodHandle toBatchLowGetter = adaptOpt(
                bindFieldOpt(
                        symbols, cl, dispPriv, dispatcherCls, CLS_DISPATCHER,
                        "toBatchLowPriority", Queue.class, false, true, diag),
                MT_O_O, diag, "SectionRenderDispatcher.toBatchLowPriority");
        MethodHandles.Lookup rebuildPriv = privateLookupFor(rebuildTaskCls, diag);
        MethodHandle regionSetter = adaptOpt(
                bindNonFinalFieldSetterOpt(
                        symbols, cl, rebuildPriv, rebuildTaskCls, CLS_REBUILD_TASK, "region", diag),
                MT_V_OO, diag, "RebuildTask.region");
        Object compiledUncompiled = readStaticFieldOpt(
                symbols, cl, csPriv, compiledCls, CLS_COMPILED_SECTION,
                "UNCOMPILED", compiledCls, diag);
        Object compiledEmpty = readStaticFieldOpt(
                symbols, cl, csPriv, compiledCls, CLS_COMPILED_SECTION,
                "EMPTY", compiledCls, diag);

        return new VesselSectionCompileDelegate(
                mc, Layout.COMPILED_SECTION, null, diag,
                owningPredicate, sectionOwnership, metadataProvider, null,
                rebuildTaskCls, resortTaskCls, renderSectionCls, isCancelled, isCompleted,
                renderSectionGetter, sectionNodeGetter, renderOriginGetter, blockPosAsLong,
                sectionPosOfBlockPos, sectionPosX, sectionPosY, sectionPosZ,
                visCls, visCtor, visSetAll, renderSectionIsDirty,
                renderSectionDispatcherGetter, dispatcherRendererGetter,
                levelRendererAddRecentlyCompiled,
                compiledCls, compiledCtor, compiledBeGetter, compiledVisGetter, compiledVisSetter,
                renderSectionCompiledGetter, cancelCountGetter, updateGlobalBe,
                toBatchHighGetter, toBatchLowGetter,
                regionSetter, compiledUncompiled, compiledEmpty,
                null, null, null, null, null, null, null, null, null, null, null, null, null,
                null, null, null, null, null, null, null, null, null, null, null, null, null,
                levelChunkMetaReader)
                .registerCompletionListener();
    }

    private static VesselSectionCompileDelegate unbound(
            int mcCode, Class<?> resortTaskCls, String reason, HostDiagRing diag) {
        if (diag != null) {
            diag.info("VESSEL_SECTION_COMPILE_UNBOUND", "mc=" + mcCode + ": " + reason);
        }
        return new VesselSectionCompileDelegate(
                mcCode, Layout.UNBOUND, reason, diag,
                null, null, null, null,
                null, resortTaskCls, null, null, null,
                null, null, null, null, null, null, null, null,
                null, null, null, null, null, null, null,
                null, null, null, null, null, null, null, null, null, null, null, null, null,
                null, null, null, null, null, null, null, null, null, null, null, null, null,
                null, null, null, null, null, null, null, null, null, null, null, null, null,
                null);
    }

    @Override
    public boolean vetoSectionCompile(Object compileTask) {
        if (compileTask == null || closed) {
            passedThroughCount.incrementAndGet();
            return false;
        }
        if (resortTaskClass != null && resortTaskClass.isInstance(compileTask)) {
            resortPassThroughCount.incrementAndGet();
            passedThroughCount.incrementAndGet();
            return false;
        }
        if (layout == Layout.UNBOUND || !rebuildTaskClass.isInstance(compileTask)) {
            passedThroughCount.incrementAndGet();
            return false;
        }
        if (owningPredicate == null && sectionOwnership == null) {
            passedThroughCount.incrementAndGet();
            return false;
        }

        final AtomicBoolean cancelled;
        final AtomicBoolean completed;
        try {
            cancelled = (AtomicBoolean) isCancelledGetter.invokeExact(compileTask);
            if (cancelled == null) {
                recordErrorPassThrough("isCancelled", new IllegalStateException("null AtomicBoolean"));
                return false;
            }
            if (cancelled.get()) {
                passedThroughCount.incrementAndGet();
                return false;
            }
            if (isCompletedGetter != null) {
                completed = (AtomicBoolean) isCompletedGetter.invokeExact(compileTask);
                if (completed == null) {
                    recordErrorPassThrough(
                            "isCompleted", new IllegalStateException("null AtomicBoolean"));
                    return false;
                }
                if (completed.get()) {
                    passedThroughCount.incrementAndGet();
                    return false;
                }
            } else {
                completed = null;
            }
        } catch (Throwable t) {
            recordErrorPassThrough("readTaskFlags", t);
            return false;
        }

        if (owningPredicate != null) {
            final boolean globalOwned;
            try {
                globalOwned = owningPredicate.getAsBoolean();
            } catch (Throwable t) {
                rethrowFatal(t);
                recordPassedThroughFromTask(compileTask, cancelled, completed);
                recordErrorPassThrough("owningPredicate", t);
                return false;
            }
            if (!globalOwned) {
                recordPassedThroughFromTask(compileTask, cancelled, completed);
                passedThroughCount.incrementAndGet();
                return false;
            }
        }

        final Object renderSection;
        int sx = 0;
        int sy = 0;
        int sz = 0;
        boolean hasSectionNode = false;
        long snapshotSectionNode = 0L;
        boolean hasOriginCoords = false;
        long snapshotOriginBlockPos = 0L;
        if (renderSectionGetter != null) {
            try {
                renderSection = renderSectionGetter.invokeExact(compileTask);
            } catch (Throwable t) {
                recordErrorPassThrough("readRenderSection", t);
                return false;
            }
            if (renderSection == null) {
                passedThroughCount.incrementAndGet();
                return false;
            }
            if (sectionOwnership != null || metadataProvider != null
                    || (completionHandler == null
                            && (sectionNodeGetter != null || renderOriginGetter != null))) {
                try {
                    if (sectionNodeGetter != null) {
                        snapshotSectionNode = (long) sectionNodeGetter.invokeExact(renderSection);
                        hasSectionNode = true;
                        sx = unpackSectionX(snapshotSectionNode);
                        sy = unpackSectionY(snapshotSectionNode);
                        sz = unpackSectionZ(snapshotSectionNode);
                    } else if (renderOriginGetter != null) {
                        Object origin = renderOriginGetter.invokeExact(renderSection);
                        if (origin == null) {
                            recordPassedThrough(renderSection, compileTask, cancelled, completed);
                            passedThroughCount.incrementAndGet();
                            return false;
                        }
                        if (blockPosAsLong != null) {
                            snapshotOriginBlockPos = (long) blockPosAsLong.invokeExact(origin);
                            sx = ((int) (snapshotOriginBlockPos >> 38)) >> 4;
                            sy = ((int) ((snapshotOriginBlockPos << 52) >> 52)) >> 4;
                            sz = ((int) ((snapshotOriginBlockPos << 26) >> 38)) >> 4;
                        } else {
                            Object sp = sectionPosOfBlockPos.invokeExact(origin);
                            if (sp == null) {
                                recordPassedThrough(renderSection, compileTask, cancelled, completed);
                                passedThroughCount.incrementAndGet();
                                return false;
                            }
                            sx = (int) sectionPosX.invokeExact(sp);
                            sy = (int) sectionPosY.invokeExact(sp);
                            sz = (int) sectionPosZ.invokeExact(sp);
                        }
                        hasOriginCoords = true;
                    }
                } catch (Throwable t) {
                    rethrowFatal(t);
                    recordPassedThrough(renderSection, compileTask, cancelled, completed);
                    recordErrorPassThrough("readSectionCoords", t);
                    return false;
                }
            }
        } else {
            renderSection = null;
        }

        if (sectionOwnership != null) {
            final boolean owned;
            try {
                owned = sectionOwnership.isSectionOwned(sx, sy, sz);
            } catch (Throwable t) {
                rethrowFatal(t);
                recordPassedThrough(renderSection, compileTask, cancelled, completed);
                recordErrorPassThrough("isSectionOwned", t);
                return false;
            }
            if (!owned) {
                recordPassedThrough(renderSection, compileTask, cancelled, completed);
                passedThroughCount.incrementAndGet();
                return false;
            }
        }

        if (completionHandler != null) {
            return commitWithCustomHandler(compileTask, cancelled, completed);
        }

        if (layout == Layout.SECTION_MESH) {
            return commitSectionMesh(
                    compileTask, renderSection, sx, sy, sz,
                    hasSectionNode, snapshotSectionNode, hasOriginCoords, cancelled, completed);
        }
        return commitCompiledSection(
                compileTask, renderSection, sx, sy, sz,
                hasOriginCoords, snapshotOriginBlockPos, cancelled, completed);
    }

    private boolean commitWithCustomHandler(
            Object compileTask, AtomicBoolean cancelled, AtomicBoolean completed) {
        synchronized (commitLock) {
            if (closed || cancelled.get() || (completed != null && completed.get())) {
                passedThroughCount.incrementAndGet();
                return false;
            }
            try {
                completionHandler.accept(compileTask);
            } catch (Throwable t) {
                recordErrorPassThrough("completionHandler", t);
                return false;
            }
            if (completed != null) {
                completed.set(true);
            }
            acceptedCount.incrementAndGet();
            return true;
        }
    }

    private boolean commitCompiledSection(
            Object compileTask,
            Object renderSection,
            int sx,
            int sy,
            int sz,
            boolean hasOriginCoords,
            long snapshotOriginBlockPos,
            AtomicBoolean cancelled,
            AtomicBoolean completed) {
        final AtomicReference<?> compiledRef;
        final Object dispatcher;
        final Object renderer;
        final AtomicInteger cancelCounter;
        final Object existing;
        final boolean hasFreshBlockEntities;
        final Object replacement;
        final List<Object> globalBeCopy;
        try {
            compiledRef = (AtomicReference<?>) renderSectionCompiledGetter.invokeExact(renderSection);
            if (compiledRef == null) {
                recordPassedThrough(renderSection, compileTask, cancelled, completed);
                recordErrorPassThrough(
                        "RenderSection.compiled", new IllegalStateException("null AtomicReference"));
                return false;
            }
            dispatcher = renderSectionDispatcherGetter.invokeExact(renderSection);
            renderer = dispatcher != null ? dispatcherRendererGetter.invokeExact(dispatcher) : null;
            if (renderer == null) {
                recordPassedThrough(renderSection, compileTask, cancelled, completed);
                recordErrorPassThrough(
                        "SectionRenderDispatcher.renderer",
                        new IllegalStateException("missing renderer on dispatcher"));
                return false;
            }
            cancelCounter = renderSectionCancelCountGetter != null
                    ? (AtomicInteger) renderSectionCancelCountGetter.invokeExact(renderSection)
                    : null;

            existing = compiledRef.get();
            boolean uncompiled = isCompiledUncompiled(existing);
            boolean dirty = isSectionDirty(renderSection);
            SectionMetadata meta = null;
            List<?> chunkBlockEntities = null;
            if (metadataProvider != null) {
                meta = metadataProvider.collect(compileTask, renderSection, sx, sy, sz, existing);
                if (meta == null) {
                    recordPassedThrough(renderSection, compileTask, cancelled, completed);
                    passedThroughCount.incrementAndGet();
                    return false;
                }
                if (compiledRef.get() != existing) {
                    recordPassedThrough(renderSection, compileTask, cancelled, completed);
                    passedThroughCount.incrementAndGet();
                    return false;
                }
            } else if (uncompiled || dirty) {
                if (!hasOriginCoords || levelChunkMetaReader == null) {
                    recordPassedThrough(renderSection, compileTask, cancelled, completed);
                    passedThroughCount.incrementAndGet();
                    return false;
                }
                try {
                    chunkBlockEntities = levelChunkMetaReader.readSectionBlockEntities(renderer, sx, sy, sz);
                } catch (ConcurrentModificationException | NoSuchElementException e) {
                    recordPassedThrough(renderSection, compileTask, cancelled, completed);
                    passedThroughCount.incrementAndGet();
                    return false;
                }
                if (chunkBlockEntities == null || compiledRef.get() != existing) {
                    recordPassedThrough(renderSection, compileTask, cancelled, completed);
                    passedThroughCount.incrementAndGet();
                    return false;
                }
            }
            hasFreshBlockEntities = chunkBlockEntities != null
                    || (meta != null && meta.renderableBlockEntities() != null);
            if (!hasFreshBlockEntities && (uncompiled || dirty)) {
                recordPassedThrough(renderSection, compileTask, cancelled, completed);
                passedThroughCount.incrementAndGet();
                return false;
            }
            if (meta != null && meta.globalBlockEntities() != null) {
                if (renderSectionUpdateGlobalBe == null) {
                    recordPassedThrough(renderSection, compileTask, cancelled, completed);
                    passedThroughCount.incrementAndGet();
                    return false;
                }
                globalBeCopy = copyNonNull(meta.globalBlockEntities());
            } else {
                globalBeCopy = null;
            }
            List<?> blockEntities = chunkBlockEntities != null
                    ? chunkBlockEntities
                    : resolveCompiledBlockEntities(existing, meta);
            Object visSet = chunkBlockEntities != null
                    ? createOpenVisibilitySet()
                    : resolveCompiledVisibilitySet(existing, meta);
            replacement = compiledSectionCtor.invokeExact();
            Object targetList = compiledBeGetter.invokeExact(replacement);
            if (!copyIntoList(targetList, blockEntities)) {
                recordPassedThrough(renderSection, compileTask, cancelled, completed);
                recordErrorPassThrough(
                        "CompiledSection.renderableBlockEntities",
                        new IllegalStateException("expected non-null mutable List"));
                return false;
            }
            compiledVisSetter.invokeExact(replacement, visSet);
        } catch (Throwable t) {
            rethrowFatal(t);
            recordPassedThrough(renderSection, compileTask, cancelled, completed);
            recordErrorPassThrough("buildCompiledSection", t);
            return false;
        }

        synchronized (commitLock) {
            if (closed || cancelled.get() || (completed != null && completed.get())) {
                passedThroughCount.incrementAndGet();
                return false;
            }
            if (hasActivePriorVanillaRebuildLocked(dispatcher, renderSection, compileTask)) {
                recordPassedThroughLocked(renderSection, compileTask, cancelled, completed);
                passedThroughCount.incrementAndGet();
                return false;
            }
            if (!hasFreshBlockEntities) {
                final boolean dirtyNow;
                try {
                    dirtyNow = isSectionDirty(renderSection);
                } catch (Throwable t) {
                    rethrowFatal(t);
                    recordPassedThroughLocked(renderSection, compileTask, cancelled, completed);
                    recordErrorPassThrough("isDirty", t);
                    return false;
                }
                if (dirtyNow) {
                    recordPassedThroughLocked(renderSection, compileTask, cancelled, completed);
                    passedThroughCount.incrementAndGet();
                    return false;
                }
            }
            if (hasSectionOriginChanged(
                    renderSection, hasOriginCoords, snapshotOriginBlockPos, sx, sy, sz)) {
                recordPassedThroughLocked(renderSection, compileTask, cancelled, completed);
                passedThroughCount.incrementAndGet();
                return false;
            }
            if (!casSwap(compiledRef, existing, replacement)) {
                recordPassedThroughLocked(renderSection, compileTask, cancelled, completed);
                passedThroughCount.incrementAndGet();
                return false;
            }
            if (cancelled.get()
                    || hasSectionOriginChanged(
                            renderSection, hasOriginCoords, snapshotOriginBlockPos, sx, sy, sz)) {
                casSwap(compiledRef, replacement, existing);
                recordPassedThroughLocked(renderSection, compileTask, cancelled, completed);
                passedThroughCount.incrementAndGet();
                return false;
            }
            int prevCancelCount = 0;
            boolean resetCancelCount = false;
            if (cancelCounter != null) {
                prevCancelCount = cancelCounter.getAndSet(0);
                resetCancelCount = true;
            }
            try {
                levelRendererAddRecentlyCompiled.invokeExact(renderer, renderSection);
            } catch (Throwable t) {
                rethrowFatal(t);
                if (casSwap(compiledRef, replacement, existing) && resetCancelCount) {
                    cancelCounter.compareAndSet(0, prevCancelCount);
                }
                recordPassedThroughLocked(renderSection, compileTask, cancelled, completed);
                recordErrorPassThrough("addRecentlyCompiledSection", t);
                return false;
            }
            if (globalBeCopy != null) {
                try {
                    renderSectionUpdateGlobalBe.invokeExact(renderSection, (Object) globalBeCopy);
                } catch (Throwable t) {
                    rethrowFatal(t);
                    if (casSwap(compiledRef, replacement, existing) && resetCancelCount) {
                        cancelCounter.compareAndSet(0, prevCancelCount);
                    }
                    recordPassedThroughLocked(renderSection, compileTask, cancelled, completed);
                    recordErrorPassThrough("updateGlobalBlockEntities", t);
                    return false;
                }
            }
            if (completed != null) {
                completed.set(true);
            }
            removeTrackedTaskLocked(renderSection, compileTask);
            acceptedCount.incrementAndGet();
        }

        clearRebuildRegionHint(compileTask);
        return true;
    }

    private boolean commitSectionMesh(
            Object compileTask,
            Object renderSection,
            int sx,
            int sy,
            int sz,
            boolean hasSectionNode,
            long snapshotSectionNode,
            boolean hasOriginCoords,
            AtomicBoolean cancelled,
            AtomicBoolean completed) {
        final AtomicReference<?> meshRef;
        final Object dispatcher;
        final Object renderer;
        final Object existing;
        final boolean hasFreshBlockEntities;
        final Object replacement;
        final Lock copyLock;
        try {
            meshRef = (AtomicReference<?>) renderSectionMeshGetter.invokeExact(renderSection);
            if (meshRef == null) {
                recordPassedThrough(renderSection, compileTask, cancelled, completed);
                recordErrorPassThrough(
                        "RenderSection.sectionMesh", new IllegalStateException("null AtomicReference"));
                return false;
            }
            dispatcher = renderSectionDispatcherGetter.invokeExact(renderSection);
            Object lockObj = dispatcher != null
                    ? dispatcherCopyLockGetter.invokeExact(dispatcher)
                    : null;
            if (!(lockObj instanceof Lock)) {
                recordPassedThrough(renderSection, compileTask, cancelled, completed);
                recordErrorPassThrough(
                        "SectionRenderDispatcher.copyLock",
                        new IllegalStateException("missing copyLock on dispatcher"));
                return false;
            }
            copyLock = (Lock) lockObj;
            renderer = dispatcherRendererGetter.invokeExact(dispatcher);
            if (renderer == null) {
                recordPassedThrough(renderSection, compileTask, cancelled, completed);
                recordErrorPassThrough(
                        "SectionRenderDispatcher.renderer",
                        new IllegalStateException("missing renderer on dispatcher"));
                return false;
            }

            existing = meshRef.get();
            boolean uncompiled = isMeshUncompiled(existing);
            boolean dirty = isSectionDirty(renderSection);
            SectionMetadata meta = null;
            List<?> chunkBlockEntities = null;
            if (metadataProvider != null) {
                meta = metadataProvider.collect(compileTask, renderSection, sx, sy, sz, existing);
                if (meta == null) {
                    recordPassedThrough(renderSection, compileTask, cancelled, completed);
                    passedThroughCount.incrementAndGet();
                    return false;
                }
                if (meshRef.get() != existing) {
                    recordPassedThrough(renderSection, compileTask, cancelled, completed);
                    passedThroughCount.incrementAndGet();
                    return false;
                }
            } else if (uncompiled || dirty) {
                if ((!hasSectionNode && !hasOriginCoords) || levelChunkMetaReader == null) {
                    recordPassedThrough(renderSection, compileTask, cancelled, completed);
                    passedThroughCount.incrementAndGet();
                    return false;
                }
                try {
                    chunkBlockEntities = levelChunkMetaReader.readSectionBlockEntities(renderer, sx, sy, sz);
                } catch (ConcurrentModificationException | NoSuchElementException e) {
                    recordPassedThrough(renderSection, compileTask, cancelled, completed);
                    passedThroughCount.incrementAndGet();
                    return false;
                }
                if (chunkBlockEntities == null || meshRef.get() != existing) {
                    recordPassedThrough(renderSection, compileTask, cancelled, completed);
                    passedThroughCount.incrementAndGet();
                    return false;
                }
            }
            hasFreshBlockEntities = chunkBlockEntities != null
                    || (meta != null && meta.renderableBlockEntities() != null);
            if (!hasFreshBlockEntities && (uncompiled || dirty)) {
                recordPassedThrough(renderSection, compileTask, cancelled, completed);
                passedThroughCount.incrementAndGet();
                return false;
            }
            List<?> blockEntities = chunkBlockEntities != null
                    ? chunkBlockEntities
                    : resolveMeshBlockEntities(existing, meta);
            Object visSet = chunkBlockEntities != null
                    ? createOpenVisibilitySet()
                    : resolveMeshVisibilitySet(existing, meta);

            Object results = compilerResultsCtor.invokeExact();
            Object targetList = resultsBeGetter.invokeExact(results);
            if (!copyIntoList(targetList, blockEntities)) {
                recordPassedThrough(renderSection, compileTask, cancelled, completed);
                recordErrorPassThrough(
                        "SectionCompiler$Results.blockEntities",
                        new IllegalStateException("expected non-null mutable List"));
                return false;
            }
            resultsVisSetter.invokeExact(results, visSet);
            Object pov = translucencyPovCtor.invokeExact();
            replacement = compiledMeshCtor.invokeExact(pov, results);
        } catch (Throwable t) {
            rethrowFatal(t);
            recordPassedThrough(renderSection, compileTask, cancelled, completed);
            recordErrorPassThrough("buildSectionMesh", t);
            return false;
        }

        synchronized (commitLock) {
            if (closed || cancelled.get() || (completed != null && completed.get())) {
                passedThroughCount.incrementAndGet();
                return false;
            }
            if (hasActivePriorVanillaRebuildLocked(dispatcher, renderSection, compileTask)) {
                recordPassedThroughLocked(renderSection, compileTask, cancelled, completed);
                passedThroughCount.incrementAndGet();
                return false;
            }
            try {
                copyLock.lock();
            } catch (Throwable t) {
                rethrowFatal(t);
                recordPassedThroughLocked(renderSection, compileTask, cancelled, completed);
                recordErrorPassThrough("copyLock.lock", t);
                return false;
            }
            try {
                if (cancelled.get()
                        || hasSectionNodeChanged(renderSection, hasSectionNode, snapshotSectionNode)) {
                    recordPassedThroughLocked(renderSection, compileTask, cancelled, completed);
                    passedThroughCount.incrementAndGet();
                    return false;
                }
                drainPendingForLocked(copyLock);
                if (hasStagedUploadForSectionLocked(dispatcher, renderSection, existing)) {
                    recordPassedThroughLocked(renderSection, compileTask, cancelled, completed);
                    passedThroughCount.incrementAndGet();
                    return false;
                }
                if (!hasFreshBlockEntities) {
                    final boolean dirtyNow;
                    try {
                        dirtyNow = isSectionDirty(renderSection);
                    } catch (Throwable t) {
                        rethrowFatal(t);
                        recordPassedThroughLocked(renderSection, compileTask, cancelled, completed);
                        recordErrorPassThrough("isDirty", t);
                        return false;
                    }
                    if (dirtyNow) {
                        recordPassedThroughLocked(renderSection, compileTask, cancelled, completed);
                        passedThroughCount.incrementAndGet();
                        return false;
                    }
                }
                if (!casSwap(meshRef, existing, replacement)) {
                    recordPassedThroughLocked(renderSection, compileTask, cancelled, completed);
                    passedThroughCount.incrementAndGet();
                    return false;
                }
                if (cancelled.get()
                        || hasSectionNodeChanged(renderSection, hasSectionNode, snapshotSectionNode)) {
                    if (!casSwap(meshRef, replacement, existing)
                            && existing != null && existing != replacement) {
                        releaseOrEnqueueLocked(dispatcher, copyLock, renderSection, existing);
                    }
                    recordPassedThroughLocked(renderSection, compileTask, cancelled, completed);
                    passedThroughCount.incrementAndGet();
                    return false;
                }
                boolean updatedUploadedTime = false;
                try {
                    levelRendererAddRecentlyCompiled.invokeExact(renderer, renderSection);
                    if (renderSectionUploadedTimeGetter != null
                            && renderSectionUploadedTimeSetter != null) {
                        long prevUploaded =
                                (long) renderSectionUploadedTimeGetter.invokeExact(renderSection);
                        if (prevUploaded == 0L) {
                            long nowMillis = readMillis();
                            renderSectionUploadedTimeSetter.invokeExact(renderSection, nowMillis);
                            updatedUploadedTime = true;
                        }
                    }
                } catch (Throwable t) {
                    rethrowFatal(t);
                    if (updatedUploadedTime) {
                        try {
                            renderSectionUploadedTimeSetter.invokeExact(renderSection, 0L);
                        } catch (Throwable restoreErr) {
                            recordReleaseFailure("restoreUploadedTime", restoreErr);
                        }
                    }
                    if (!casSwap(meshRef, replacement, existing)
                            && existing != null && existing != replacement) {
                        releaseOrEnqueueLocked(dispatcher, copyLock, renderSection, existing);
                    }
                    recordPassedThroughLocked(renderSection, compileTask, cancelled, completed);
                    recordErrorPassThrough("addRecentlyCompiledSection", t);
                    return false;
                }
                if (completed != null) {
                    completed.set(true);
                }
                removeTrackedTaskLocked(renderSection, compileTask);
                acceptedCount.incrementAndGet();
                if (existing != null && existing != replacement) {
                    releaseOrEnqueueLocked(dispatcher, copyLock, renderSection, existing);
                }
            } finally {
                copyLock.unlock();
            }
            return true;
        }
    }

    private boolean isSectionDirty(Object renderSection) throws Throwable {
        if (renderSectionIsDirtyGetter == null) {
            return true;
        }
        return (boolean) renderSectionIsDirtyGetter.invokeExact(renderSection);
    }

    private boolean isCompiledUncompiled(Object existing) {
        if (existing == null || compiledUncompiled == null || existing == compiledUncompiled) {
            return true;
        }
        if (compiledEmpty != null && existing == compiledEmpty) {
            return false;
        }
        return existing.getClass() != compiledSectionClass;
    }

    private boolean isMeshUncompiled(Object existing) {
        if (existing == null || meshUncompiled == null || existing == meshUncompiled) {
            return true;
        }
        if (meshEmpty != null && existing == meshEmpty) {
            return false;
        }
        return !compiledSectionMeshClass.isInstance(existing);
    }

    private boolean hasSectionNodeChanged(
            Object renderSection, boolean hasSectionNode, long snapshotSectionNode) {
        if (!hasSectionNode || sectionNodeGetter == null) {
            return false;
        }
        try {
            return (long) sectionNodeGetter.invokeExact(renderSection) != snapshotSectionNode;
        } catch (Throwable t) {
            rethrowFatal(t);
            String msg = "VesselSectionCompileDelegate.getSectionNode failed: " + t;
            lastError = msg;
            if (diag != null) {
                diag.warn("VESSEL_SECTION_COMPILE_ERR", msg);
            }
            return true;
        }
    }

    private boolean hasSectionOriginChanged(
            Object renderSection,
            boolean hasOriginCoords,
            long snapshotOriginBlockPos,
            int sx,
            int sy,
            int sz) {
        if (!hasOriginCoords || renderOriginGetter == null) {
            return false;
        }
        try {
            Object origin = renderOriginGetter.invokeExact(renderSection);
            if (origin == null) {
                return true;
            }
            if (blockPosAsLong != null) {
                return (long) blockPosAsLong.invokeExact(origin) != snapshotOriginBlockPos;
            }
            Object sp = sectionPosOfBlockPos.invokeExact(origin);
            if (sp == null) {
                return true;
            }
            int curSx = (int) sectionPosX.invokeExact(sp);
            int curSy = (int) sectionPosY.invokeExact(sp);
            int curSz = (int) sectionPosZ.invokeExact(sp);
            return curSx != sx || curSy != sy || curSz != sz;
        } catch (Throwable t) {
            rethrowFatal(t);
            String msg = "VesselSectionCompileDelegate.getOrigin failed: " + t;
            lastError = msg;
            if (diag != null) {
                diag.warn("VESSEL_SECTION_COMPILE_ERR", msg);
            }
            return true;
        }
    }

    private long readMillis() {
        if (utilGetMillis != null) {
            try {
                return (long) utilGetMillis.invokeExact();
            } catch (Throwable t) {
                rethrowFatal(t);
                if (diag != null) {
                    diag.warn("VESSEL_SECTION_COMPILE_CLOCK", "Util.getMillis failed: " + t);
                }
            }
        }
        return System.nanoTime() / 1_000_000L;
    }

    private boolean hasPerAllocationReleaseHandles() {
        return sectionMeshClose != null
                && dispatcherUberBuffersGetter != null
                && uberVertexBufferGetter != null
                && uberIndexBufferGetter != null
                && uberRemoveAllocation != null;
    }

    private boolean hasStagedUploadHandles() {
        return dispatcherUberBuffersGetter != null
                && uberVertexBufferGetter != null
                && uberIndexBufferGetter != null
                && uberStagedAllocationsGetter != null
                && uberSkippedStagedAllocationsGetter != null;
    }

    private void recordPassedThroughFromTask(
            Object compileTask, AtomicBoolean cancelled, AtomicBoolean completed) {
        if (completionHandler != null || renderSectionGetter == null || closed
                || cancelled.get() || (completed != null && completed.get())) {
            return;
        }
        try {
            Object rs = renderSectionGetter.invokeExact(compileTask);
            if (rs != null) {
                recordPassedThrough(rs, compileTask, cancelled, completed);
            }
        } catch (Throwable t) {
            rethrowFatal(t);
        }
    }

    private void recordPassedThrough(
            Object renderSection,
            Object compileTask,
            AtomicBoolean cancelled,
            AtomicBoolean completed) {
        if (completionHandler != null || renderSection == null || compileTask == null || closed
                || cancelled == null || cancelled.get()
                || (completed != null && completed.get())) {
            return;
        }
        synchronized (commitLock) {
            recordPassedThroughLocked(renderSection, compileTask, cancelled, completed);
        }
    }

    private void recordPassedThroughLocked(
            Object renderSection,
            Object compileTask,
            AtomicBoolean cancelled,
            AtomicBoolean completed) {
        if (completionHandler != null || renderSection == null || compileTask == null || closed
                || cancelled == null) {
            return;
        }
        // Publish hasTrackedTasks before re-checking cancelled so a concurrent cancel() tail
        // (which sets isCancelled before reading hasTrackedTasks) cannot skip this entry.
        hasTrackedTasks = true;
        if (cancelled.get() || (completed != null && completed.get())) {
            hasTrackedTasks = !sectionFlights.isEmpty();
            return;
        }
        SectionFlightState state = sectionFlights.get(renderSection);
        if (state == null) {
            state = new SectionFlightState();
            sectionFlights.put(renderSection, state);
        } else {
            int i = 0;
            while (i < state.tasks.size()) {
                TrackedVanillaTask t = state.tasks.get(i);
                Object ref = t.taskRef.get();
                if (ref == null) {
                    state.tasks.remove(i);
                    if (layout == Layout.SECTION_MESH && !hasStagedUploadHandles()) {
                        state.hasUnverifiedUpload = true;
                    }
                    continue;
                }
                if (ref == compileTask) {
                    return;
                }
                i++;
            }
        }
        state.tasks.add(new TrackedVanillaTask(compileTask, cancelled, completed));
    }

    private boolean removeTrackedTaskLocked(Object renderSection, Object compileTask) {
        SectionFlightState state = sectionFlights.get(renderSection);
        if (state == null) {
            return false;
        }
        boolean removed = false;
        for (int i = state.tasks.size() - 1; i >= 0; i--) {
            Object ref = state.tasks.get(i).taskRef.get();
            if (ref == null) {
                state.tasks.remove(i);
                if (layout == Layout.SECTION_MESH && !hasStagedUploadHandles()) {
                    state.hasUnverifiedUpload = true;
                }
            } else if (ref == compileTask) {
                state.tasks.remove(i);
                removed = true;
            }
        }
        if (state.tasks.isEmpty() && !state.hasUnverifiedUpload) {
            sectionFlights.remove(renderSection);
        }
        hasTrackedTasks = !sectionFlights.isEmpty();
        return removed;
    }

    private boolean hasActivePriorVanillaRebuildLocked(
            Object dispatcher, Object renderSection, Object currentTask) {
        SectionFlightState state = sectionFlights.get(renderSection);
        if (state == null) {
            return false;
        }
        boolean active = false;
        int i = 0;
        while (i < state.tasks.size()) {
            TrackedVanillaTask entry = state.tasks.get(i);
            Object task = entry.taskRef.get();
            if (task == null) {
                state.tasks.remove(i);
                if (layout == Layout.SECTION_MESH && !hasStagedUploadHandles()) {
                    state.hasUnverifiedUpload = true;
                }
                continue;
            }
            if (task == currentTask) {
                i++;
                continue;
            }
            if (entry.completed != null && entry.completed.get()) {
                state.tasks.remove(i);
                if (layout == Layout.SECTION_MESH && !hasStagedUploadHandles()) {
                    state.hasUnverifiedUpload = true;
                }
                continue;
            }
            if (entry.cancelled.get() && isTaskQueuedForVanilla(dispatcher, task)) {
                state.tasks.remove(i);
                continue;
            }
            active = true;
            i++;
        }
        boolean blocked = active || state.hasUnverifiedUpload;
        if (state.tasks.isEmpty() && !state.hasUnverifiedUpload) {
            sectionFlights.remove(renderSection);
        }
        hasTrackedTasks = !sectionFlights.isEmpty();
        return blocked;
    }

    private boolean isTaskQueuedForVanilla(Object dispatcher, Object task) {
        if (dispatcher == null || task == null) {
            return false;
        }
        if (layout == Layout.SECTION_MESH) {
            if (dispatcherCompileQueueGetter == null || compileQueueTasksGetter == null) {
                return false;
            }
            try {
                Object queue = dispatcherCompileQueueGetter.invokeExact(dispatcher);
                if (queue == null) {
                    return false;
                }
                synchronized (queue) {
                    Object tasksObj = compileQueueTasksGetter.invokeExact(queue);
                    if (!(tasksObj instanceof List<?>)) {
                        return false;
                    }
                    List<?> tasks = (List<?>) tasksObj;
                    for (int i = 0, n = tasks.size(); i < n; i++) {
                        if (tasks.get(i) == task) {
                            return true;
                        }
                    }
                    return false;
                }
            } catch (Throwable t) {
                rethrowFatal(t);
                return false;
            }
        }
        return queueContainsIdentity(dispatcherToBatchHighGetter, dispatcher, task)
                || queueContainsIdentity(dispatcherToBatchLowGetter, dispatcher, task);
    }

    private static boolean queueContainsIdentity(
            MethodHandle queueGetter, Object dispatcher, Object target) {
        if (queueGetter == null) {
            return false;
        }
        try {
            Object qObj = queueGetter.invokeExact(dispatcher);
            if (!(qObj instanceof Queue<?>)) {
                return false;
            }
            for (Object item : (Queue<?>) qObj) {
                if (item == target) {
                    return true;
                }
            }
            return false;
        } catch (Throwable t) {
            rethrowFatal(t);
            return false;
        }
    }

    private boolean hasStagedUploadForSectionLocked(
            Object dispatcher, Object renderSection, Object existing) {
        if (!hasStagedUploadHandles()) {
            return false;
        }
        try {
            Object mapObj = dispatcherUberBuffersGetter.invokeExact(dispatcher);
            if (!(mapObj instanceof Map<?, ?>)) {
                return true;
            }
            for (Object group : ((Map<?, ?>) mapObj).values()) {
                if (group == null) {
                    continue;
                }
                Object vb = uberVertexBufferGetter.invokeExact(group);
                if (vb != null && bufferHasStagedUploadForSection(vb, renderSection, existing, false)) {
                    return true;
                }
                Object ib = uberIndexBufferGetter.invokeExact(group);
                if (ib != null && bufferHasStagedUploadForSection(ib, renderSection, existing, true)) {
                    return true;
                }
            }
            return false;
        } catch (Throwable t) {
            rethrowFatal(t);
            String msg = "VesselSectionCompileDelegate.checkStagedUploads failed: " + t;
            lastError = msg;
            if (diag != null) {
                diag.warn("VESSEL_SECTION_COMPILE_STAGED_ERR", msg);
            }
            return true;
        }
    }

    private boolean bufferHasStagedUploadForSection(
            Object buffer, Object renderSection, Object existing, boolean allowExisting)
            throws Throwable {
        Object stagedObj = uberStagedAllocationsGetter.invokeExact(buffer);
        if (!(stagedObj instanceof Map<?, ?>)) {
            return true;
        }
        Map<?, ?> staged = (Map<?, ?>) stagedObj;
        if (staged.isEmpty()) {
            return false;
        }
        Object skippedObj = uberSkippedStagedAllocationsGetter.invokeExact(buffer);
        if (!(skippedObj instanceof Set<?>)) {
            return true;
        }
        Set<?> skipped = (Set<?>) skippedObj;
        for (Map.Entry<?, ?> entry : staged.entrySet()) {
            Object stagedMesh = entry.getKey();
            if (stagedMesh == null) {
                continue;
            }
            if (allowExisting && stagedMesh == existing) {
                continue;
            }
            if (skipped.contains(stagedMesh)) {
                continue;
            }
            if (stagedEntryCallbackGetter == null || callbackOwnerCache == null) {
                return true;
            }
            Object entryVal = entry.getValue();
            if (entryVal == null) {
                return true;
            }
            Object callback = stagedEntryCallbackGetter.invokeExact(entryVal);
            if (callback == null) {
                continue;
            }
            Object owner = resolveCallbackOwner(callback, renderSection);
            if (owner == renderSection || owner == OWNER_UNKNOWN) {
                return true;
            }
        }
        return false;
    }

    private Object resolveCallbackOwner(Object callback, Object renderSection) {
        CallbackOwnerExtractor ext = callbackOwnerCache.get(callback.getClass());
        if (!ext.accessible || ext.getters == null || ext.getters.length == 0) {
            return OWNER_UNKNOWN;
        }
        boolean sawOtherSection = false;
        for (int i = 0; i < ext.getters.length; i++) {
            final Object val;
            try {
                val = ext.getters[i].invokeExact(callback);
            } catch (Throwable t) {
                rethrowFatal(t);
                return OWNER_UNKNOWN;
            }
            if (val == renderSection) {
                return renderSection;
            }
            if (renderSectionClass.isInstance(val)) {
                sawOtherSection = true;
            }
        }
        return sawOtherSection ? OWNER_NONE : OWNER_UNKNOWN;
    }

    private static CallbackOwnerExtractor buildCallbackOwnerExtractor(
            Class<?> callbackClass, Class<?> renderSectionClass) {
        List<MethodHandle> getters = new ArrayList<MethodHandle>(2);
        Class<?> c = callbackClass;
        while (c != null && c != Object.class) {
            Field[] fields = c.getDeclaredFields();
            for (int i = 0; i < fields.length; i++) {
                Field f = fields[i];
                int mods = f.getModifiers();
                if (Modifier.isStatic(mods)) {
                    continue;
                }
                Class<?> ft = f.getType();
                if (ft.isPrimitive()) {
                    continue;
                }
                if (ft != Object.class
                        && !renderSectionClass.isAssignableFrom(ft)
                        && !ft.isAssignableFrom(renderSectionClass)) {
                    continue;
                }
                try {
                    f.setAccessible(true);
                    MethodHandle mh = CALLER_LOOKUP.unreflectGetter(f).asType(MT_O_O);
                    getters.add(mh);
                } catch (IllegalAccessException | RuntimeException e) {
                    return CallbackOwnerExtractor.UNKNOWN;
                }
            }
            c = c.getSuperclass();
        }
        if (getters.isEmpty()) {
            return CallbackOwnerExtractor.UNKNOWN;
        }
        return new CallbackOwnerExtractor(
                true, getters.toArray(new MethodHandle[getters.size()]));
    }

    private boolean scanAndRemoveBuffersLocked(PendingRelease entry) {
        final Object mapObj;
        try {
            mapObj = dispatcherUberBuffersGetter.invokeExact(entry.dispatcher);
            if (!(mapObj instanceof Map<?, ?>)) {
                recordReleaseFailure(
                        "chunkUberBuffers",
                        new IllegalStateException("expected non-null Map"));
                return false;
            }
        } catch (Throwable t) {
            recordReleaseFailure("chunkUberBuffers", t);
            return false;
        }
        try {
            for (Object group : ((Map<?, ?>) mapObj).values()) {
                if (group == null) {
                    continue;
                }
                Object vb = uberVertexBufferGetter.invokeExact(group);
                if (vb != null && !containsIdentity(entry.removedBuffers, vb)) {
                    if (tryRemoveAllocation(vb, entry.mesh)) {
                        entry.removedBuffers = addIdentityUnique(entry.removedBuffers, vb);
                        removeIdentity(entry.remainingBuffers, vb);
                    } else {
                        entry.remainingBuffers = addIdentityUnique(entry.remainingBuffers, vb);
                    }
                }
                Object ib = uberIndexBufferGetter.invokeExact(group);
                if (ib != null && !containsIdentity(entry.removedBuffers, ib)) {
                    if (tryRemoveAllocation(ib, entry.mesh)) {
                        entry.removedBuffers = addIdentityUnique(entry.removedBuffers, ib);
                        removeIdentity(entry.remainingBuffers, ib);
                    } else {
                        entry.remainingBuffers = addIdentityUnique(entry.remainingBuffers, ib);
                    }
                }
            }
            return true;
        } catch (Throwable t) {
            recordReleaseFailure("readSectionUberBuffers", t);
            return false;
        }
    }

    private void releaseOrEnqueueLocked(
            Object dispatcher, Lock copyLock, Object renderSection, Object mesh) {
        if (hasPerAllocationReleaseHandles()) {
            // Remove or suppress every staged allocation before closing the mesh so an upload
            // callback cannot observe cleared upload-flag maps if a removal fails.
            PendingRelease work = new PendingRelease(
                    dispatcher, copyLock, renderSection, mesh, false, true, true, null, null);
            boolean scanOk = scanAndRemoveBuffersLocked(work);
            if (!scanOk) {
                enqueuePendingRelease(work);
                return;
            }
            work.rescanPending = false;
            if (work.remainingBuffers != null && !work.remainingBuffers.isEmpty()) {
                work.removedBuffers = null;
                enqueuePendingRelease(work);
                return;
            }
            try {
                sectionMeshClose.invokeExact(mesh);
            } catch (Throwable t) {
                recordReleaseFailure("sectionMeshClose", t);
                work.removedBuffers = null;
                enqueuePendingRelease(work);
            }
            return;
        }
        try {
            renderSectionReleaseMesh.invokeExact(renderSection, mesh);
        } catch (Throwable t) {
            recordReleaseFailure("releaseSectionMesh", t);
            enqueuePendingRelease(new PendingRelease(
                    dispatcher, copyLock, renderSection, mesh, true, false, false, null, null));
        }
    }

    private boolean tryRemoveAllocation(Object buffer, Object mesh) {
        try {
            uberRemoveAllocation.invokeExact(buffer, mesh);
            return true;
        } catch (Throwable t) {
            recordReleaseFailure("removeAllocation", t);
            return false;
        }
    }

    private boolean retryPendingEntryLocked(PendingRelease entry) {
        if (entry.wholeRelease) {
            try {
                renderSectionReleaseMesh.invokeExact(entry.renderSection, entry.mesh);
                return true;
            } catch (Throwable t) {
                recordReleaseFailure("retryReleaseSectionMesh", t);
                return false;
            }
        }
        if (entry.rescanPending) {
            if (!scanAndRemoveBuffersLocked(entry)) {
                return false;
            }
            entry.rescanPending = false;
            entry.removedBuffers = null;
            if (entry.remainingBuffers != null && !entry.remainingBuffers.isEmpty()) {
                return false;
            }
        } else if (entry.remainingBuffers != null && !entry.remainingBuffers.isEmpty()) {
            int i = 0;
            while (i < entry.remainingBuffers.size()) {
                Object buf = entry.remainingBuffers.get(i);
                try {
                    uberRemoveAllocation.invokeExact(buf, entry.mesh);
                    entry.remainingBuffers.remove(i);
                } catch (Throwable t) {
                    recordReleaseFailure("retryRemoveAllocation", t);
                    i++;
                }
            }
            if (!entry.remainingBuffers.isEmpty()) {
                return false;
            }
        }
        if (entry.closePending) {
            try {
                sectionMeshClose.invokeExact(entry.mesh);
                entry.closePending = false;
            } catch (Throwable t) {
                recordReleaseFailure("retrySectionMeshClose", t);
            }
        }
        return entry.isComplete();
    }

    private void enqueuePendingRelease(PendingRelease entry) {
        synchronized (pendingReleaseLock) {
            pendingReleases.add(entry);
            pendingReleaseCount.set(pendingReleases.size());
        }
    }

    private void drainPendingForLocked(Lock heldLock) {
        if (pendingReleaseCount.get() == 0) {
            return;
        }
        final List<PendingRelease> batch;
        final long gen;
        synchronized (pendingReleaseLock) {
            if (pendingReleases.isEmpty()) {
                return;
            }
            gen = pendingGeneration;
            batch = new ArrayList<PendingRelease>();
            for (int i = 0, n = pendingReleases.size(); i < n; i++) {
                PendingRelease entry = pendingReleases.get(i);
                if (!entry.inFlight && entry.copyLock == heldLock) {
                    entry.inFlight = true;
                    batch.add(entry);
                }
            }
        }
        for (int i = 0, n = batch.size(); i < n; i++) {
            PendingRelease entry = batch.get(i);
            boolean complete = false;
            try {
                complete = retryPendingEntryLocked(entry);
            } finally {
                finishPendingEntry(entry, gen, complete);
            }
        }
    }

    private void finishPendingEntry(PendingRelease entry, long gen, boolean complete) {
        synchronized (pendingReleaseLock) {
            entry.inFlight = false;
            if (gen == pendingGeneration && complete) {
                for (int i = 0, n = pendingReleases.size(); i < n; i++) {
                    if (pendingReleases.get(i) == entry) {
                        pendingReleases.remove(i);
                        break;
                    }
                }
                pendingReleaseCount.set(pendingReleases.size());
            }
        }
    }

    private static boolean containsIdentity(List<Object> list, Object item) {
        if (list == null) {
            return false;
        }
        for (int i = 0, n = list.size(); i < n; i++) {
            if (list.get(i) == item) {
                return true;
            }
        }
        return false;
    }

    private static void removeIdentity(List<Object> list, Object item) {
        if (list == null) {
            return;
        }
        for (int i = list.size() - 1; i >= 0; i--) {
            if (list.get(i) == item) {
                list.remove(i);
            }
        }
    }

    private static List<Object> addIdentityUnique(List<Object> list, Object item) {
        if (list == null) {
            List<Object> created = new ArrayList<Object>(4);
            created.add(item);
            return created;
        }
        if (containsIdentity(list, item)) {
            return list;
        }
        list.add(item);
        return list;
    }

    private List<?> resolveCompiledBlockEntities(Object existing, SectionMetadata meta)
            throws Throwable {
        if (meta != null && meta.renderableBlockEntities() != null) {
            return meta.renderableBlockEntities();
        }
        if (existing != null && compiledSectionClass.isInstance(existing)) {
            Object listObj = compiledBeGetter.invokeExact(existing);
            if (listObj instanceof List<?>) {
                return (List<?>) listObj;
            }
        }
        throw new IllegalStateException("expected non-null renderableBlockEntities List");
    }

    private Object resolveCompiledVisibilitySet(Object existing, SectionMetadata meta)
            throws Throwable {
        if (meta != null && meta.visibilitySet() != null) {
            if (!visibilitySetClass.isInstance(meta.visibilitySet())) {
                throw new IllegalArgumentException(
                        "metadata visibilitySet has incompatible type "
                                + meta.visibilitySet().getClass().getName());
            }
            return meta.visibilitySet();
        }
        if (existing != null && existing != compiledUncompiled && existing != compiledEmpty
                && existing.getClass() == compiledSectionClass) {
            Object existingVis = compiledVisGetter.invokeExact(existing);
            if (existingVis != null && visibilitySetClass.isInstance(existingVis)) {
                return existingVis;
            }
        }
        return createOpenVisibilitySet();
    }

    private List<?> resolveMeshBlockEntities(Object existing, SectionMetadata meta)
            throws Throwable {
        if (meta != null && meta.renderableBlockEntities() != null) {
            return meta.renderableBlockEntities();
        }
        if (existing != null) {
            Object listObj = sectionMeshGetBe.invokeExact(existing);
            if (listObj instanceof List<?>) {
                return (List<?>) listObj;
            }
        }
        throw new IllegalStateException("expected non-null renderableBlockEntities List");
    }

    private Object resolveMeshVisibilitySet(Object existing, SectionMetadata meta)
            throws Throwable {
        if (meta != null && meta.visibilitySet() != null) {
            if (!visibilitySetClass.isInstance(meta.visibilitySet())) {
                throw new IllegalArgumentException(
                        "metadata visibilitySet has incompatible type "
                                + meta.visibilitySet().getClass().getName());
            }
            return meta.visibilitySet();
        }
        if (existing != null && existing != meshUncompiled && existing != meshEmpty
                && compiledSectionMeshClass.isInstance(existing)) {
            Object existingVis = compiledMeshVisGetter.invokeExact(existing);
            if (existingVis != null && visibilitySetClass.isInstance(existingVis)) {
                return existingVis;
            }
        }
        return createOpenVisibilitySet();
    }

    private Object createOpenVisibilitySet() throws Throwable {
        Object vis = visibilitySetCtor.invokeExact();
        visibilitySetSetAll.invokeExact(vis, true);
        return vis;
    }

    private void clearRebuildRegionHint(Object compileTask) {
        if (rebuildRegionSetter == null) {
            return;
        }
        try {
            rebuildRegionSetter.invokeExact(compileTask, (Object) null);
        } catch (Throwable t) {
            rethrowFatal(t);
            if (diag != null) {
                diag.info("VESSEL_SECTION_COMPILE_REGION_CLEAR",
                        "Failed to clear RebuildTask.region: " + t);
            }
        }
    }

    /** Packs section coordinates using vanilla {@code SectionPos.asLong} (22/20/22 bits). */
    static long packSectionNode(int sx, int sy, int sz) {
        return (((long) sx & COORD_MASK_22) << 42)
                | (((long) sz & COORD_MASK_22) << 20)
                | ((long) sy & COORD_MASK_20);
    }

    /** Unpacks signed section X from vanilla {@code SectionPos.asLong}. */
    static int unpackSectionX(long node) {
        return (int) (node >> 42);
    }

    /** Unpacks signed section Y from vanilla {@code SectionPos.asLong}. */
    static int unpackSectionY(long node) {
        return (int) ((node << 44) >> 44);
    }

    /** Unpacks signed section Z from vanilla {@code SectionPos.asLong}. */
    static int unpackSectionZ(long node) {
        return (int) ((node << 22) >> 42);
    }

    /** Returns the packed Minecraft version code from the {@link SymbolTable} used to bind. */
    public int mcCode() {
        return mcCode;
    }

    /** Returns {@code true} when all required reflection handles bound cleanly. */
    public boolean isBound() {
        return layout != Layout.UNBOUND;
    }

    /** Returns {@code true} when built-in {@code LevelChunk} block-entity discovery is bound. */
    boolean hasLevelChunkMetadataReader() {
        return levelChunkMetaReader != null;
    }

    /** Returns the resolved binding {@link Layout}. */
    public Layout layout() {
        return layout;
    }

    /** Returns the human-readable reason binding failed, or {@code null} when bound. */
    public String unbindReason() {
        return unbindReason;
    }

    /** Returns {@code true} after {@link #close()} and until {@link #resetForTest()}. */
    public boolean isClosed() {
        return closed;
    }

    /** Returns the number of rebuild tasks vetoed and completed with metadata-only sections. */
    public long acceptedCount() {
        return acceptedCount.get();
    }

    /**
     * Returns the total number of tasks passed through to vanilla (including resort tasks,
     * unowned sections, null/closed/unbound calls, and error pass-throughs).
     */
    public long passedThroughCount() {
        return passedThroughCount.get();
    }

    /** Returns the number of {@code ResortTransparencyTask} instances passed through to vanilla. */
    public long resortPassThroughCount() {
        return resortPassThroughCount.get();
    }

    /** Returns the number of tasks passed through due to an error or missing runtime invariant. */
    public long errorPassThroughCount() {
        return errorPassThroughCount.get();
    }

    /**
     * Returns the number of non-fatal mesh cleanup failures recorded after a committed 26.1.2+
     * swap. This counter is distinct from {@link #errorPassThroughCount()}.
     */
    public long releaseFailureCount() {
        return releaseFailureCount.get();
    }

    /**
     * Returns the number of displaced 26.1.2+ {@code SectionMesh} instances still awaiting cleanup
     * retry after a prior release failure.
     */
    public int pendingReleaseCount() {
        return pendingReleaseCount.get();
    }

    /**
     * Attempts one cleanup pass under each entry's {@code copyLock} for every pending displaced
     * 26.1.2+ mesh, returning the number of entries still pending afterward.
     */
    public int drainPendingReleases() {
        if (pendingReleaseCount.get() == 0) {
            return 0;
        }
        final List<PendingRelease> batch;
        final long gen;
        synchronized (pendingReleaseLock) {
            if (pendingReleases.isEmpty()) {
                return 0;
            }
            gen = pendingGeneration;
            batch = new ArrayList<PendingRelease>(pendingReleases.size());
            for (int i = 0, n = pendingReleases.size(); i < n; i++) {
                PendingRelease entry = pendingReleases.get(i);
                if (!entry.inFlight) {
                    entry.inFlight = true;
                    batch.add(entry);
                }
            }
        }
        for (int i = 0, n = batch.size(); i < n; i++) {
            PendingRelease entry = batch.get(i);
            boolean locked = false;
            boolean complete = false;
            try {
                try {
                    entry.copyLock.lock();
                    locked = true;
                } catch (Throwable t) {
                    recordReleaseFailure("retryCopyLock.lock", t);
                }
                if (locked) {
                    try {
                        complete = retryPendingEntryLocked(entry);
                    } finally {
                        entry.copyLock.unlock();
                    }
                }
            } finally {
                finishPendingEntry(entry, gen, complete);
            }
        }
        return pendingReleaseCount.get();
    }

    /** Returns the most recent error summary recorded by this delegate, or {@code null}. */
    public String lastError() {
        return lastError;
    }

    /**
     * Notifies this delegate that a previously passed-through vanilla rebuild task has exited
     * its worker execution method.
     *
     * <p>On 26.1.2+, this clears only worker-execution tracking; staged {@code UberGpuBuffer}
     * allocations remain inspected under {@code copyLock} until their upload callbacks finish.
     */
    public void notifyTaskCompleted(Object compileTask) {
        final Object renderSection = resolveTrackedRenderSection(compileTask);
        if (renderSection == null) {
            return;
        }
        synchronized (commitLock) {
            if (closed) {
                return;
            }
            boolean removed = removeTrackedTaskLocked(renderSection, compileTask);
            if (removed && layout == Layout.SECTION_MESH && !hasStagedUploadHandles()) {
                SectionFlightState state = sectionFlights.get(renderSection);
                if (state == null) {
                    state = new SectionFlightState();
                    sectionFlights.put(renderSection, state);
                }
                state.hasUnverifiedUpload = true;
            }
            hasTrackedTasks = !sectionFlights.isEmpty();
        }
    }

    void notifyTaskStarted(Object compileTask) {
        final Object renderSection = resolveTrackedRenderSection(compileTask);
        if (renderSection == null) {
            return;
        }
        synchronized (commitLock) {
            if (closed) {
                return;
            }
            SectionFlightState state = sectionFlights.get(renderSection);
            if (state == null) {
                return;
            }
            for (int i = state.tasks.size() - 1; i >= 0; i--) {
                TrackedVanillaTask entry = state.tasks.get(i);
                Object ref = entry.taskRef.get();
                if (ref == null) {
                    state.tasks.remove(i);
                    if (layout == Layout.SECTION_MESH && !hasStagedUploadHandles()) {
                        state.hasUnverifiedUpload = true;
                    }
                } else if (ref == compileTask) {
                    entry.started = true;
                    break;
                }
            }
            if (state.tasks.isEmpty() && !state.hasUnverifiedUpload) {
                sectionFlights.remove(renderSection);
            }
            hasTrackedTasks = !sectionFlights.isEmpty();
        }
    }

    void notifyTaskCancelled(Object compileTask) {
        final Object renderSection = resolveTrackedRenderSection(compileTask);
        if (renderSection == null) {
            return;
        }
        synchronized (commitLock) {
            if (closed) {
                return;
            }
            SectionFlightState state = sectionFlights.get(renderSection);
            if (state == null) {
                return;
            }
            for (int i = state.tasks.size() - 1; i >= 0; i--) {
                TrackedVanillaTask entry = state.tasks.get(i);
                Object ref = entry.taskRef.get();
                if (ref == null) {
                    state.tasks.remove(i);
                    if (layout == Layout.SECTION_MESH && !hasStagedUploadHandles()) {
                        state.hasUnverifiedUpload = true;
                    }
                } else if (ref == compileTask) {
                    // Only retire on cancel when doTask has not started (paired with started-before-
                    // isCancelled ordering at doTask entry so an active worker is never unblocked early).
                    if (entry.cancelled.get() && !entry.started) {
                        state.tasks.remove(i);
                    }
                    break;
                }
            }
            if (state.tasks.isEmpty() && !state.hasUnverifiedUpload) {
                sectionFlights.remove(renderSection);
            }
            hasTrackedTasks = !sectionFlights.isEmpty();
        }
    }

    private Object resolveTrackedRenderSection(Object compileTask) {
        if (!hasTrackedTasks || compileTask == null || renderSectionGetter == null
                || completionHandler != null || closed) {
            return null;
        }
        if (rebuildTaskClass != null && !rebuildTaskClass.isInstance(compileTask)) {
            return null;
        }
        try {
            return renderSectionGetter.invokeExact(compileTask);
        } catch (Throwable t) {
            rethrowFatal(t);
            return null;
        }
    }

    /**
     * Resets counters, closed state, pending release queue, in-flight vanilla task tracking, and
     * {@link #lastError()} for isolated unit tests.
     */
    public void resetForTest() {
        synchronized (commitLock) {
            closed = false;
            lastError = null;
            sectionFlights.clear();
            hasTrackedTasks = false;
            acceptedCount.set(0L);
            passedThroughCount.set(0L);
            resortPassThroughCount.set(0L);
            errorPassThroughCount.set(0L);
            releaseFailureCount.set(0L);
            synchronized (pendingReleaseLock) {
                pendingGeneration++;
                pendingReleases.clear();
                pendingReleaseCount.set(0);
            }
        }
        registerCompletionListener();
    }

    /**
     * Marks this delegate closed so subsequent {@link #vetoSectionCompile} calls fail open, and
     * performs a best-effort cleanup pass for any pending displaced meshes.
     */
    @Override
    public void close() {
        if (taskCompletionListener != null) {
            VesselRuntime.unregisterSectionTaskCompletionListener(taskCompletionListener);
        }
        synchronized (commitLock) {
            closed = true;
            sectionFlights.clear();
            hasTrackedTasks = false;
        }
        drainPendingReleases();
    }

    private void recordErrorPassThrough(String op, Throwable t) {
        rethrowFatal(t);
        errorPassThroughCount.incrementAndGet();
        passedThroughCount.incrementAndGet();
        String msg = "VesselSectionCompileDelegate." + op + " failed: " + t;
        lastError = msg;
        if (diag != null) {
            diag.warn("VESSEL_SECTION_COMPILE_ERR", msg);
        }
    }

    private void recordReleaseFailure(String op, Throwable t) {
        rethrowFatal(t);
        releaseFailureCount.incrementAndGet();
        String msg = "VesselSectionCompileDelegate." + op + " failed: " + t;
        lastError = msg;
        if (diag != null) {
            diag.warn("VESSEL_SECTION_COMPILE_RELEASE_ERR", msg);
        }
    }

    private static void rethrowFatal(Throwable t) {
        if (t instanceof VirtualMachineError) {
            throw (VirtualMachineError) t;
        }
        if (t instanceof ThreadDeath) {
            throw (ThreadDeath) t;
        }
    }

    @SuppressWarnings("unchecked")
    private static boolean casSwap(AtomicReference<?> ref, Object expected, Object replacement) {
        return ((AtomicReference<Object>) ref).compareAndSet(expected, replacement);
    }

    @SuppressWarnings("unchecked")
    private static boolean copyIntoList(Object targetListObj, List<?> source) {
        if (!(targetListObj instanceof List<?>)) {
            return false;
        }
        List<Object> target = (List<Object>) targetListObj;
        for (int i = 0, n = source.size(); i < n; i++) {
            Object item = source.get(i);
            if (item != null) {
                target.add(item);
            }
        }
        return true;
    }

    private static List<Object> copyNonNull(Collection<?> source) {
        List<Object> out = new ArrayList<Object>(source.size());
        for (Object item : source) {
            if (item != null) {
                out.add(item);
            }
        }
        return out;
    }

    private static Method resolvePrivateLookupIn() {
        try {
            return MethodHandles.class.getMethod(
                    "privateLookupIn", Class.class, MethodHandles.Lookup.class);
        } catch (NoSuchMethodException e) {
            return null;
        }
    }

    private static MethodHandles.Lookup privateLookupFor(Class<?> target, HostDiagRing diag) {
        if (PRIVATE_LOOKUP_IN == null) {
            return PUBLIC_LOOKUP;
        }
        try {
            return (MethodHandles.Lookup) PRIVATE_LOOKUP_IN.invoke(null, target, CALLER_LOOKUP);
        } catch (ReflectiveOperationException | SecurityException | IllegalArgumentException e) {
            if (diag != null) {
                diag.info("VESSEL_SECTION_COMPILE_LOOKUP",
                        "privateLookupIn skipped for " + target.getName() + ": " + e);
            }
            return PUBLIC_LOOKUP;
        }
    }

    private static Class<?> loadClassOpt(
            SymbolTable symbols, ClassLoader loader, String mojangInternal, HostDiagRing diag) {
        String mapped = symbols.findClass(mojangInternal);
        if (mapped == null) {
            return null;
        }
        try {
            return Class.forName(mapped.replace('/', '.'), false, loader);
        } catch (ClassNotFoundException | LinkageError e) {
            if (diag != null) {
                diag.info("VESSEL_SECTION_COMPILE_CLASS_MISS",
                        "Class absent: " + mapped + " (" + e + ")");
            }
            return null;
        }
    }

    private static MethodHandle bindFieldOpt(
            SymbolTable symbols,
            ClassLoader loader,
            MethodHandles.Lookup priv,
            Class<?> ownerClass,
            String ownerInternal,
            String fieldName,
            Class<?> expectedType,
            boolean isStatic,
            boolean isGetter,
            HostDiagRing diag) {
        try {
            MethodHandle direct = isGetter
                    ? symbols.bindFieldGetter(loader, priv, ownerInternal, fieldName, isStatic)
                    : symbols.bindFieldSetter(loader, priv, ownerInternal, fieldName, isStatic);
            Class<?> actualType = isGetter
                    ? direct.type().returnType()
                    : direct.type().parameterType(isStatic ? 0 : 1);
            boolean directOk = isGetter
                    ? expectedType.isAssignableFrom(actualType)
                    : actualType.isAssignableFrom(expectedType);
            if (directOk) {
                return direct;
            }
            if (diag != null) {
                diag.info("VESSEL_SECTION_COMPILE_FIELD_TYPE",
                        "Field type mismatch for " + ownerInternal + "." + fieldName
                                + ": found " + actualType.getName());
            }
            return null;
        } catch (IllegalStateException firstErr) {
            SymbolTable.Entry entry = symbols.findField(ownerInternal, fieldName);
            if (entry == null) {
                return null;
            }
            Field f = findDeclaredFieldHierarchy(ownerClass, entry.name(), isStatic);
            if (f == null) {
                if (diag != null) {
                    diag.info("VESSEL_SECTION_COMPILE_FIELD_MISS",
                            "Field absent: " + ownerInternal + "." + fieldName
                                    + " (" + firstErr.getMessage() + ")");
                }
                return null;
            }
            boolean typeOk = isGetter
                    ? expectedType.isAssignableFrom(f.getType())
                    : f.getType().isAssignableFrom(expectedType);
            if (!typeOk) {
                if (diag != null) {
                    diag.info("VESSEL_SECTION_COMPILE_FIELD_TYPE",
                            "Field type mismatch for " + ownerInternal + "." + fieldName
                                    + ": found " + f.getType().getName());
                }
                return null;
            }
            if (!isGetter && Modifier.isFinal(f.getModifiers())) {
                return null;
            }
            try {
                f.setAccessible(true);
                return isGetter ? CALLER_LOOKUP.unreflectGetter(f) : CALLER_LOOKUP.unreflectSetter(f);
            } catch (IllegalAccessException | RuntimeException e) {
                if (diag != null) {
                    diag.info("VESSEL_SECTION_COMPILE_FIELD_FAIL",
                            "Cannot unreflect " + ownerInternal + "." + fieldName + ": " + e);
                }
                return null;
            }
        }
    }

    private static MethodHandle bindNonFinalFieldSetterOpt(
            SymbolTable symbols,
            ClassLoader loader,
            MethodHandles.Lookup priv,
            Class<?> ownerClass,
            String ownerInternal,
            String fieldName,
            HostDiagRing diag) {
        SymbolTable.Entry entry = symbols.findField(ownerInternal, fieldName);
        if (entry == null) {
            return null;
        }
        Field f = findDeclaredFieldHierarchy(ownerClass, entry.name(), false);
        if (f == null || f.getType().isPrimitive() || Modifier.isFinal(f.getModifiers())) {
            return null;
        }
        try {
            return symbols.bindFieldSetter(loader, priv, ownerInternal, fieldName, false);
        } catch (IllegalStateException firstErr) {
            try {
                f.setAccessible(true);
                return CALLER_LOOKUP.unreflectSetter(f);
            } catch (IllegalAccessException | RuntimeException e) {
                if (diag != null) {
                    diag.info("VESSEL_SECTION_COMPILE_FIELD_FAIL",
                            "Cannot unreflect setter " + ownerInternal + "." + fieldName + ": " + e);
                }
                return null;
            }
        }
    }

    private static Object readStaticFieldOpt(
            SymbolTable symbols,
            ClassLoader loader,
            MethodHandles.Lookup priv,
            Class<?> ownerClass,
            String ownerInternal,
            String fieldName,
            Class<?> expectedType,
            HostDiagRing diag) {
        MethodHandle getter = adaptOpt(
                bindFieldOpt(
                        symbols, loader, priv, ownerClass, ownerInternal,
                        fieldName, expectedType, true, true, diag),
                MT_O_0, diag, ownerInternal + "." + fieldName);
        if (getter == null) {
            return null;
        }
        try {
            return getter.invokeExact();
        } catch (Throwable t) {
            rethrowFatal(t);
            if (diag != null) {
                diag.info("VESSEL_SECTION_COMPILE_STATIC_READ",
                        "Cannot read " + ownerInternal + "." + fieldName + ": " + t);
            }
            return null;
        }
    }

    private static MethodHandle bindMethodOpt(
            SymbolTable symbols,
            ClassLoader loader,
            MethodHandles.Lookup priv,
            Class<?> ownerClass,
            String ownerInternal,
            String methodName,
            String desc,
            boolean isStatic,
            HostDiagRing diag) {
        try {
            return symbols.bindMethod(loader, priv, ownerInternal, methodName, desc, isStatic);
        } catch (IllegalStateException firstErr) {
            SymbolTable.Entry entry = symbols.findMethod(ownerInternal, methodName, desc);
            if (entry == null) {
                return null;
            }
            String obfDesc = entry.desc().isEmpty() ? desc : entry.desc();
            try {
                Class<?>[] params =
                        MethodType.fromMethodDescriptorString(obfDesc, loader).parameterArray();
                Method m = findDeclaredMethodHierarchy(ownerClass, entry.name(), params, isStatic);
                if (m == null) {
                    if (diag != null) {
                        diag.info("VESSEL_SECTION_COMPILE_METHOD_MISS",
                                "Method absent: " + ownerInternal + "." + methodName + desc
                                        + " (" + firstErr.getMessage() + ")");
                    }
                    return null;
                }
                m.setAccessible(true);
                return CALLER_LOOKUP.unreflect(m);
            } catch (ReflectiveOperationException | RuntimeException | LinkageError e) {
                if (diag != null) {
                    diag.info("VESSEL_SECTION_COMPILE_METHOD_FAIL",
                            "Cannot unreflect " + ownerInternal + "." + methodName + desc
                                    + ": " + e);
                }
                return null;
            }
        }
    }

    private static MethodHandle bindCtorOpt(
            SymbolTable symbols,
            ClassLoader loader,
            MethodHandles.Lookup priv,
            Class<?> ownerClass,
            String ownerInternal,
            String desc,
            Class<?>[] resolvedParams,
            MethodType adapted,
            HostDiagRing diag) {
        SymbolTable.Entry entry = symbols.findMethod(ownerInternal, "<init>", desc);
        if (entry != null) {
            try {
                return symbols.bindMethod(loader, priv, ownerInternal, "<init>", desc, false)
                        .asType(adapted);
            } catch (RuntimeException | LinkageError firstErr) {
                if (diag != null) {
                    diag.info("VESSEL_SECTION_COMPILE_CTOR_FALLBACK",
                            "Ctor bind fallback for " + ownerInternal + desc
                                    + ": " + firstErr.getMessage());
                }
            }
        }
        try {
            MethodType mt = MethodType.methodType(void.class, resolvedParams);
            try {
                return priv.findConstructor(ownerClass, mt).asType(adapted);
            } catch (IllegalAccessException access) {
                Constructor<?> ctor = ownerClass.getDeclaredConstructor(resolvedParams);
                ctor.setAccessible(true);
                return CALLER_LOOKUP.unreflectConstructor(ctor).asType(adapted);
            }
        } catch (ReflectiveOperationException | RuntimeException | LinkageError e) {
            if (diag != null) {
                diag.info("VESSEL_SECTION_COMPILE_CTOR_MISS",
                        "Ctor absent: " + ownerInternal + desc + ": " + e);
            }
            return null;
        }
    }

    private static MethodHandle adaptOpt(
            MethodHandle raw, MethodType target, HostDiagRing diag, String label) {
        if (raw == null) {
            return null;
        }
        try {
            return raw.asType(target);
        } catch (RuntimeException e) {
            if (diag != null) {
                diag.info("VESSEL_SECTION_COMPILE_ADAPT",
                        "Cannot adapt " + label + " to " + target + ": " + e);
            }
            return null;
        }
    }

    private static Field findDeclaredFieldHierarchy(
            Class<?> start, String name, boolean isStatic) {
        for (Class<?> cur = start; cur != null; cur = cur.getSuperclass()) {
            try {
                Field f = cur.getDeclaredField(name);
                if (Modifier.isStatic(f.getModifiers()) == isStatic) {
                    return f;
                }
            } catch (NoSuchFieldException e) {
                // Walk superclass chain.
            }
        }
        return null;
    }

    private static Method findDeclaredMethodHierarchy(
            Class<?> start, String name, Class<?>[] params, boolean isStatic) {
        for (Class<?> cur = start; cur != null; cur = cur.getSuperclass()) {
            try {
                Method m = cur.getDeclaredMethod(name, params);
                if (Modifier.isStatic(m.getModifiers()) == isStatic) {
                    return m;
                }
            } catch (NoSuchMethodException e) {
                // Walk superclass chain.
            }
        }
        if (start.isInterface() && !isStatic) {
            try {
                Method m = start.getMethod(name, params);
                if (!Modifier.isStatic(m.getModifiers())) {
                    return m;
                }
            } catch (NoSuchMethodException e) {
                // Absent from interface hierarchy.
            }
        }
        return null;
    }
}