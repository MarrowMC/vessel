package com.marrow.hostcore;

import com.marrow.bridge.VesselRuntime;
import java.lang.invoke.MethodHandle;
import java.lang.invoke.MethodHandles;
import java.lang.invoke.MethodType;
import java.lang.reflect.Constructor;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.List;
import java.util.Objects;
import java.util.concurrent.atomic.AtomicBoolean;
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
 *   <li>Builds the replacement metadata-only {@code CompiledSection} or
 *       {@code CompiledSectionMesh} (preserving {@code renderableBlockEntities} and
 *       {@code visibilitySet}, with zero vanilla terrain layers) before mutating any vanilla
 *       section or task state.</li>
 *   <li>Installs the replacement metadata on the target {@code RenderSection} before marking
 *       {@code isCompleted} {@code true} (and rolls back the section reference via CAS if
 *       installation throws before completion), so an exception never strands a task.</li>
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
         * existing block entities and visibility set (falling back to an open visibility set when
         * the section is uncompiled or empty).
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
    private static final String CLS_BLOCK_POS = "net/minecraft/core/BlockPos";
    private static final String CLS_SECTION_POS = "net/minecraft/core/SectionPos";

    private static final MethodHandles.Lookup CALLER_LOOKUP = MethodHandles.lookup();
    private static final MethodHandles.Lookup PUBLIC_LOOKUP = MethodHandles.publicLookup();
    private static final Method PRIVATE_LOOKUP_IN = resolvePrivateLookupIn();

    private static final MethodType MT_O_O = MethodType.methodType(Object.class, Object.class);
    private static final MethodType MT_O_0 = MethodType.methodType(Object.class);
    private static final MethodType MT_O_OO =
            MethodType.methodType(Object.class, Object.class, Object.class);
    private static final MethodType MT_V_OO =
            MethodType.methodType(void.class, Object.class, Object.class);
    private static final MethodType MT_V_OZ =
            MethodType.methodType(void.class, Object.class, boolean.class);
    private static final MethodType MT_J_O = MethodType.methodType(long.class, Object.class);
    private static final MethodType MT_I_O = MethodType.methodType(int.class, Object.class);
    private static final MethodType MT_AB_O =
            MethodType.methodType(AtomicBoolean.class, Object.class);
    private static final MethodType MT_AR_O =
            MethodType.methodType(AtomicReference.class, Object.class);

    private static final long COORD_MASK_22 = 0x3FFFFFL;
    private static final long COORD_MASK_20 = 0xFFFFFL;

    private final int mcCode;
    private final Layout layout;
    private final String unbindReason;
    private final HostDiagRing diag;

    private final BooleanSupplier owningPredicate;
    private final SectionOwnershipPredicate sectionOwnership;
    private final SectionMetadataProvider metadataProvider;
    private final Consumer<Object> completionHandler;

    private final Class<?> rebuildTaskClass;
    private final Class<?> resortTaskClass;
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

    // Shared visibility-set handles.
    private final Class<?> visibilitySetClass;
    private final MethodHandle visibilitySetCtor;
    private final MethodHandle visibilitySetSetAll;

    // 1.21.x CompiledSection handles.
    private final Class<?> compiledSectionClass;
    private final MethodHandle compiledSectionCtor;
    private final MethodHandle compiledBeGetter;
    private final MethodHandle compiledVisGetter;
    private final MethodHandle compiledVisSetter;
    private final MethodHandle renderSectionCompiledGetter;
    private final MethodHandle renderSectionSetCompiled;
    private final MethodHandle renderSectionUpdateGlobalBe;
    private final MethodHandle rebuildRegionSetter;
    private final Object compiledUncompiled;
    private final Object compiledEmpty;

    // 26.1.2+ SectionMesh / CompiledSectionMesh handles.
    private final Class<?> compiledSectionMeshClass;
    private final MethodHandle sectionMeshGetBe;
    private final MethodHandle compiledMeshVisGetter;
    private final MethodHandle compiledMeshCtor;
    private final MethodHandle compilerResultsCtor;
    private final MethodHandle resultsBeGetter;
    private final MethodHandle resultsVisSetter;
    private final MethodHandle translucencyPovCtor;
    private final MethodHandle renderSectionMeshGetter;
    private final MethodHandle renderSectionSetMesh;
    private final MethodHandle renderSectionReleaseMesh;
    private final MethodHandle renderSectionDispatcherGetter;
    private final MethodHandle dispatcherCopyLockGetter;
    private final Object meshUncompiled;
    private final Object meshEmpty;

    private final Object commitLock = new Object();
    private volatile boolean closed;
    private volatile String lastError;

    private final AtomicLong acceptedCount = new AtomicLong();
    private final AtomicLong passedThroughCount = new AtomicLong();
    private final AtomicLong resortPassThroughCount = new AtomicLong();
    private final AtomicLong errorPassThroughCount = new AtomicLong();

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
            Class<?> compiledSectionClass,
            MethodHandle compiledSectionCtor,
            MethodHandle compiledBeGetter,
            MethodHandle compiledVisGetter,
            MethodHandle compiledVisSetter,
            MethodHandle renderSectionCompiledGetter,
            MethodHandle renderSectionSetCompiled,
            MethodHandle renderSectionUpdateGlobalBe,
            MethodHandle rebuildRegionSetter,
            Object compiledUncompiled,
            Object compiledEmpty,
            Class<?> compiledSectionMeshClass,
            MethodHandle sectionMeshGetBe,
            MethodHandle compiledMeshVisGetter,
            MethodHandle compiledMeshCtor,
            MethodHandle compilerResultsCtor,
            MethodHandle resultsBeGetter,
            MethodHandle resultsVisSetter,
            MethodHandle translucencyPovCtor,
            MethodHandle renderSectionMeshGetter,
            MethodHandle renderSectionSetMesh,
            MethodHandle renderSectionReleaseMesh,
            MethodHandle renderSectionDispatcherGetter,
            MethodHandle dispatcherCopyLockGetter,
            Object meshUncompiled,
            Object meshEmpty) {
        this.mcCode = mcCode;
        this.layout = layout;
        this.unbindReason = unbindReason;
        this.diag = diag;
        this.owningPredicate = owningPredicate;
        this.sectionOwnership = sectionOwnership;
        this.metadataProvider = metadataProvider;
        this.completionHandler = completionHandler;
        this.rebuildTaskClass = rebuildTaskClass;
        this.resortTaskClass = resortTaskClass;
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
        this.compiledSectionClass = compiledSectionClass;
        this.compiledSectionCtor = compiledSectionCtor;
        this.compiledBeGetter = compiledBeGetter;
        this.compiledVisGetter = compiledVisGetter;
        this.compiledVisSetter = compiledVisSetter;
        this.renderSectionCompiledGetter = renderSectionCompiledGetter;
        this.renderSectionSetCompiled = renderSectionSetCompiled;
        this.renderSectionUpdateGlobalBe = renderSectionUpdateGlobalBe;
        this.rebuildRegionSetter = rebuildRegionSetter;
        this.compiledUncompiled = compiledUncompiled;
        this.compiledEmpty = compiledEmpty;
        this.compiledSectionMeshClass = compiledSectionMeshClass;
        this.sectionMeshGetBe = sectionMeshGetBe;
        this.compiledMeshVisGetter = compiledMeshVisGetter;
        this.compiledMeshCtor = compiledMeshCtor;
        this.compilerResultsCtor = compilerResultsCtor;
        this.resultsBeGetter = resultsBeGetter;
        this.resultsVisSetter = resultsVisSetter;
        this.translucencyPovCtor = translucencyPovCtor;
        this.renderSectionMeshGetter = renderSectionMeshGetter;
        this.renderSectionSetMesh = renderSectionSetMesh;
        this.renderSectionReleaseMesh = renderSectionReleaseMesh;
        this.renderSectionDispatcherGetter = renderSectionDispatcherGetter;
        this.dispatcherCopyLockGetter = dispatcherCopyLockGetter;
        this.meshUncompiled = meshUncompiled;
        this.meshEmpty = meshEmpty;
    }

    /**
     * Binds a delegate using {@code symbols} and a per-section ownership predicate, preserving
     * existing {@code renderableBlockEntities} and {@code visibilitySet} when vetoing rebuilds.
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

        if (needsCoords) {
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
            if (sectionNodeGetter == null && !hasOriginDecoder) {
                return unbound(mc, resortTaskCls, "missing section coordinate mapping", diag);
            }
        }

        Layout resolvedLayout = sectionMeshMode ? Layout.SECTION_MESH : Layout.COMPILED_SECTION;
        if (completionHandler != null) {
            return new VesselSectionCompileDelegate(
                    mc, resolvedLayout, null, diag,
                    owningPredicate, sectionOwnership, null, completionHandler,
                    rebuildTaskCls, resortTaskCls, isCancelled, isCompleted, renderSectionGetter,
                    sectionNodeGetter, renderOriginGetter, blockPosAsLong,
                    sectionPosOfBlockPos, sectionPosX, sectionPosY, sectionPosZ,
                    null, null, null,
                    null, null, null, null, null, null, null, null, null, null, null,
                    null, null, null, null, null, null, null, null, null, null, null, null, null,
                    null, null);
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
        if (sectionMeshMode) {
            Class<?> dispatcherCls = loadClassOpt(symbols, cl, CLS_DISPATCHER, diag);
            Class<?> meshCls = loadClassOpt(symbols, cl, CLS_SECTION_MESH, diag);
            Class<?> compiledMeshCls = loadClassOpt(symbols, cl, CLS_COMPILED_SECTION_MESH, diag);
            Class<?> resultsCls = loadClassOpt(symbols, cl, CLS_COMPILER_RESULTS, diag);
            Class<?> povCls = loadClassOpt(symbols, cl, CLS_TRANSLUCENCY_POV, diag);
            if (dispatcherCls == null || meshCls == null || compiledMeshCls == null
                    || resultsCls == null || povCls == null) {
                return unbound(mc, resortTaskCls, "missing 26.1.2+ SectionMesh class mapping", diag);
            }
            MethodHandles.Lookup meshPriv = privateLookupFor(meshCls, diag);
            MethodHandles.Lookup cmPriv = privateLookupFor(compiledMeshCls, diag);
            MethodHandles.Lookup resPriv = privateLookupFor(resultsCls, diag);
            MethodHandles.Lookup povPriv = privateLookupFor(povCls, diag);
            MethodHandles.Lookup dispPriv = privateLookupFor(dispatcherCls, diag);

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
            MethodHandle renderSectionSetMesh = adaptOpt(
                    bindMethodOpt(
                            symbols, cl, rsPriv, renderSectionCls, CLS_RENDER_SECTION,
                            "setSectionMesh",
                            "(L" + CLS_SECTION_MESH + ";)L" + CLS_SECTION_MESH + ";",
                            false, diag),
                    MT_O_OO, diag, "RenderSection.setSectionMesh");
            MethodHandle renderSectionReleaseMesh = adaptOpt(
                    bindMethodOpt(
                            symbols, cl, rsPriv, renderSectionCls, CLS_RENDER_SECTION,
                            "releaseSectionMesh",
                            "(L" + CLS_SECTION_MESH + ";)V", false, diag),
                    MT_V_OO, diag, "RenderSection.releaseSectionMesh");
            MethodHandle renderSectionDispatcherGetter = adaptOpt(
                    bindFieldOpt(
                            symbols, cl, rsPriv, renderSectionCls, CLS_RENDER_SECTION,
                            "this$0", dispatcherCls, false, true, diag),
                    MT_O_O, diag, "RenderSection.this$0");
            MethodHandle dispatcherCopyLockGetter = adaptOpt(
                    bindFieldOpt(
                            symbols, cl, dispPriv, dispatcherCls, CLS_DISPATCHER,
                            "copyLock", Lock.class, false, true, diag),
                    MT_O_O, diag, "SectionRenderDispatcher.copyLock");

            if (sectionMeshGetBe == null || compiledMeshVisGetter == null
                    || compiledMeshCtor == null || compilerResultsCtor == null
                    || resultsBeGetter == null || resultsVisSetter == null
                    || translucencyPovCtor == null || renderSectionMeshGetter == null
                    || renderSectionSetMesh == null || renderSectionReleaseMesh == null
                    || renderSectionDispatcherGetter == null || dispatcherCopyLockGetter == null) {
                return unbound(
                        mc, resortTaskCls, "missing 26.1.2+ SectionMesh member mapping", diag);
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
                    rebuildTaskCls, resortTaskCls, isCancelled, isCompleted, renderSectionGetter,
                    sectionNodeGetter, renderOriginGetter, blockPosAsLong,
                    sectionPosOfBlockPos, sectionPosX, sectionPosY, sectionPosZ,
                    visCls, visCtor, visSetAll,
                    null, null, null, null, null, null, null, null, null, null, null,
                    compiledMeshCls, sectionMeshGetBe, compiledMeshVisGetter, compiledMeshCtor,
                    compilerResultsCtor, resultsBeGetter, resultsVisSetter, translucencyPovCtor,
                    renderSectionMeshGetter, renderSectionSetMesh, renderSectionReleaseMesh,
                    renderSectionDispatcherGetter, dispatcherCopyLockGetter,
                    meshUncompiled, meshEmpty);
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
        MethodHandle renderSectionSetCompiled = adaptOpt(
                bindMethodOpt(
                        symbols, cl, rsPriv, renderSectionCls, CLS_RENDER_SECTION,
                        "setCompiled", "(L" + CLS_COMPILED_SECTION + ";)V", false, diag),
                MT_V_OO, diag, "RenderSection.setCompiled");

        if (compiledCtor == null || compiledBeGetter == null || compiledVisGetter == null
                || compiledVisSetter == null || renderSectionCompiledGetter == null
                || renderSectionSetCompiled == null) {
            return unbound(mc, resortTaskCls, "missing 1.21.x CompiledSection member mapping", diag);
        }

        MethodHandle updateGlobalBe = adaptOpt(
                bindMethodOpt(
                        symbols, cl, rsPriv, renderSectionCls, CLS_RENDER_SECTION,
                        "updateGlobalBlockEntities", "(Ljava/util/Collection;)V", false, diag),
                MT_V_OO, diag, "RenderSection.updateGlobalBlockEntities");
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
                rebuildTaskCls, resortTaskCls, isCancelled, isCompleted, renderSectionGetter,
                sectionNodeGetter, renderOriginGetter, blockPosAsLong,
                sectionPosOfBlockPos, sectionPosX, sectionPosY, sectionPosZ,
                visCls, visCtor, visSetAll,
                compiledCls, compiledCtor, compiledBeGetter, compiledVisGetter, compiledVisSetter,
                renderSectionCompiledGetter, renderSectionSetCompiled, updateGlobalBe,
                regionSetter, compiledUncompiled, compiledEmpty,
                null, null, null, null, null, null, null, null, null, null, null, null, null,
                null, null);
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
                null, null, null, null, null, null, null,
                null, null, null,
                null, null, null, null, null, null, null, null, null, null, null,
                null, null, null, null, null, null, null, null, null, null, null, null, null,
                null, null);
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
                recordErrorPassThrough("owningPredicate", t);
                return false;
            }
            if (!globalOwned) {
                passedThroughCount.incrementAndGet();
                return false;
            }
        }

        final Object renderSection;
        int sx = 0;
        int sy = 0;
        int sz = 0;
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
            if (sectionOwnership != null || metadataProvider != null) {
                try {
                    if (sectionNodeGetter != null) {
                        long node = (long) sectionNodeGetter.invokeExact(renderSection);
                        sx = unpackSectionX(node);
                        sy = unpackSectionY(node);
                        sz = unpackSectionZ(node);
                    } else {
                        Object origin = renderOriginGetter.invokeExact(renderSection);
                        if (origin == null) {
                            passedThroughCount.incrementAndGet();
                            return false;
                        }
                        if (blockPosAsLong != null) {
                            long bp = (long) blockPosAsLong.invokeExact(origin);
                            sx = ((int) (bp >> 38)) >> 4;
                            sy = ((int) ((bp << 52) >> 52)) >> 4;
                            sz = ((int) ((bp << 26) >> 38)) >> 4;
                        } else {
                            Object sp = sectionPosOfBlockPos.invokeExact(origin);
                            if (sp == null) {
                                passedThroughCount.incrementAndGet();
                                return false;
                            }
                            sx = (int) sectionPosX.invokeExact(sp);
                            sy = (int) sectionPosY.invokeExact(sp);
                            sz = (int) sectionPosZ.invokeExact(sp);
                        }
                    }
                } catch (Throwable t) {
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
                recordErrorPassThrough("isSectionOwned", t);
                return false;
            }
            if (!owned) {
                passedThroughCount.incrementAndGet();
                return false;
            }
        }

        if (completionHandler != null) {
            return commitWithCustomHandler(compileTask, cancelled, completed);
        }

        if (layout == Layout.SECTION_MESH) {
            return commitSectionMesh(compileTask, renderSection, sx, sy, sz, cancelled, completed);
        }
        return commitCompiledSection(compileTask, renderSection, sx, sy, sz, cancelled, completed);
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
            AtomicBoolean cancelled,
            AtomicBoolean completed) {
        final AtomicReference<?> compiledRef;
        final Object existing;
        final Object replacement;
        final List<Object> globalBeCopy;
        try {
            compiledRef = (AtomicReference<?>) renderSectionCompiledGetter.invokeExact(renderSection);
            if (compiledRef == null) {
                recordErrorPassThrough(
                        "RenderSection.compiled", new IllegalStateException("null AtomicReference"));
                return false;
            }
            existing = compiledRef.get();
            SectionMetadata meta = null;
            if (metadataProvider != null) {
                meta = metadataProvider.collect(compileTask, renderSection, sx, sy, sz, existing);
                if (meta == null) {
                    passedThroughCount.incrementAndGet();
                    return false;
                }
            }
            List<?> blockEntities = resolveCompiledBlockEntities(existing, meta);
            Object visSet = resolveCompiledVisibilitySet(existing, meta);
            replacement = compiledSectionCtor.invokeExact();
            Object targetList = compiledBeGetter.invokeExact(replacement);
            if (!copyIntoList(targetList, blockEntities)) {
                recordErrorPassThrough(
                        "CompiledSection.renderableBlockEntities",
                        new IllegalStateException("expected non-null mutable List"));
                return false;
            }
            compiledVisSetter.invokeExact(replacement, visSet);
            globalBeCopy = (meta != null && meta.globalBlockEntities() != null
                    && renderSectionUpdateGlobalBe != null)
                    ? copyNonNull(meta.globalBlockEntities())
                    : null;
        } catch (Throwable t) {
            recordErrorPassThrough("buildCompiledSection", t);
            return false;
        }

        synchronized (commitLock) {
            if (closed || cancelled.get() || (completed != null && completed.get())) {
                passedThroughCount.incrementAndGet();
                return false;
            }
            try {
                renderSectionSetCompiled.invokeExact(renderSection, replacement);
            } catch (Throwable t) {
                casRestore(compiledRef, replacement, existing);
                recordErrorPassThrough("setCompiled", t);
                return false;
            }
            if (globalBeCopy != null) {
                try {
                    renderSectionUpdateGlobalBe.invokeExact(renderSection, (Object) globalBeCopy);
                } catch (Throwable t) {
                    casRestore(compiledRef, replacement, existing);
                    recordErrorPassThrough("updateGlobalBlockEntities", t);
                    return false;
                }
            }
            if (completed != null) {
                completed.set(true);
            }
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
            AtomicBoolean cancelled,
            AtomicBoolean completed) {
        final AtomicReference<?> meshRef;
        final Object existing;
        final Object replacement;
        final Lock copyLock;
        try {
            meshRef = (AtomicReference<?>) renderSectionMeshGetter.invokeExact(renderSection);
            if (meshRef == null) {
                recordErrorPassThrough(
                        "RenderSection.sectionMesh", new IllegalStateException("null AtomicReference"));
                return false;
            }
            Object dispatcher = renderSectionDispatcherGetter.invokeExact(renderSection);
            Object lockObj = dispatcher != null
                    ? dispatcherCopyLockGetter.invokeExact(dispatcher)
                    : null;
            if (!(lockObj instanceof Lock)) {
                recordErrorPassThrough(
                        "SectionRenderDispatcher.copyLock",
                        new IllegalStateException("missing copyLock on dispatcher"));
                return false;
            }
            copyLock = (Lock) lockObj;

            existing = meshRef.get();
            SectionMetadata meta = null;
            if (metadataProvider != null) {
                meta = metadataProvider.collect(compileTask, renderSection, sx, sy, sz, existing);
                if (meta == null) {
                    passedThroughCount.incrementAndGet();
                    return false;
                }
            }
            List<?> blockEntities = resolveMeshBlockEntities(existing, meta);
            Object visSet = resolveMeshVisibilitySet(existing, meta);

            Object results = compilerResultsCtor.invokeExact();
            Object targetList = resultsBeGetter.invokeExact(results);
            if (!copyIntoList(targetList, blockEntities)) {
                recordErrorPassThrough(
                        "SectionCompiler$Results.blockEntities",
                        new IllegalStateException("expected non-null mutable List"));
                return false;
            }
            resultsVisSetter.invokeExact(results, visSet);
            Object pov = translucencyPovCtor.invokeExact();
            replacement = compiledMeshCtor.invokeExact(pov, results);
        } catch (Throwable t) {
            recordErrorPassThrough("buildSectionMesh", t);
            return false;
        }

        synchronized (commitLock) {
            if (closed || cancelled.get() || (completed != null && completed.get())) {
                passedThroughCount.incrementAndGet();
                return false;
            }
            final Object previous;
            try {
                previous = renderSectionSetMesh.invokeExact(renderSection, replacement);
            } catch (Throwable t) {
                casRestore(meshRef, replacement, existing);
                recordErrorPassThrough("setSectionMesh", t);
                return false;
            }
            if (previous != null && previous != replacement) {
                try {
                    copyLock.lock();
                    try {
                        renderSectionReleaseMesh.invokeExact(renderSection, previous);
                    } finally {
                        copyLock.unlock();
                    }
                } catch (Throwable t) {
                    recordErrorPassThrough("releaseSectionMesh", t);
                    return false;
                }
            }
            if (completed != null) {
                completed.set(true);
            }
            acceptedCount.incrementAndGet();
            return true;
        }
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
        return Collections.emptyList();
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
        return Collections.emptyList();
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

    /** Returns the most recent error summary recorded by this delegate, or {@code null}. */
    public String lastError() {
        return lastError;
    }

    /** Resets counters, closed state, and {@link #lastError()} for isolated unit tests. */
    public void resetForTest() {
        synchronized (commitLock) {
            closed = false;
            lastError = null;
            acceptedCount.set(0L);
            passedThroughCount.set(0L);
            resortPassThroughCount.set(0L);
            errorPassThroughCount.set(0L);
        }
    }

    /** Marks this delegate closed so subsequent {@link #vetoSectionCompile} calls fail open. */
    @Override
    public void close() {
        synchronized (commitLock) {
            closed = true;
        }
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

    private static void rethrowFatal(Throwable t) {
        if (t instanceof VirtualMachineError) {
            throw (VirtualMachineError) t;
        }
        if (t instanceof ThreadDeath) {
            throw (ThreadDeath) t;
        }
    }

    @SuppressWarnings("unchecked")
    private static void casRestore(AtomicReference<?> ref, Object expected, Object replacement) {
        ((AtomicReference<Object>) ref).compareAndSet(expected, replacement);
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