package com.marrow.hostcore;

import com.marrow.bridge.VesselRuntime;
import com.marrow.hostcore.ShaderGbufferBridge.GlCallbacks;
import com.marrow.hostcore.VesselChunkRenderDriver.FogParams;
import com.marrow.hostcore.VesselChunkRenderDriver.FreeSpan;
import com.marrow.hostcore.VesselChunkRenderDriver.GpuRegion;
import com.marrow.hostcore.VesselChunkRenderDriver.Lwjgl2TerrainGl;
import com.marrow.hostcore.VesselChunkRenderDriver.Lwjgl3TerrainGl;
import com.marrow.hostcore.VesselChunkRenderDriver.RenderStats;
import com.marrow.hostcore.VesselChunkRenderDriver.TerrainGl;
import com.marrow.hostcore.VanillaChunkEntityAttrib21.Lwjgl3SidecarGl;
import com.marrow.hostcore.VanillaChunkEntityAttrib21.SidecarGl;
import java.lang.invoke.MethodHandle;
import java.lang.reflect.Field;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.FloatBuffer;
import java.nio.IntBuffer;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Queue;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.concurrent.locks.ReentrantLock;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Pure Java 8 standalone test suite for {@link VesselChunkRenderDriver}.
 */
public final class VesselChunkRenderDriverTest {
    private static int passed;
    private static int failed;

    private VesselChunkRenderDriverTest() {
    }

    /** Runs all verification checks and exits non-zero if any check fails. */
    public static void main(String[] args) {
        testFastExitBypassWhenDisabledNullOrEmpty();
        testCoordinateMappingAndNegativeFloorDiv();
        testVaoLayoutAndSharedQuadEboGrowth();
        testFullRegion256SectionsMdiAndFallbacks();
        testRegionBehindCameraCoarseFrustumCull();
        testCaveGraphOcclusionCullSealedAndOpen();
        testLargeCoordinateCameraRelativeRegionOrigin();
        testFreeListCoalescingGrowCompactionAndStaleGeneration();
        testChunkUnloadWorldUnloadAndDestroyZeroLeaks();
        testExceptionSafetyAndGlStateRestoreOnThrow();
        testSortingOrderAlphaCutoffsAndFogUniforms();
        testShaderGbufferBridgePassthrough();
        testGlslShaderSourceSanityAndVersionFallback();
        testReflectiveLwjgl3AndLwjgl2Bindings();
        testValidationErrorsAndMaxRegionGuard();
        testStrictCoreNoEboBindWithVaoZero();
        testUnloadGenerationWatermarksAndBoundedTombstones();
        testFailedReplacementUploadPreservesExistingMesh();
        testExplicitUploadOwningBackendDestroyNullZeroLeaks();
        testTextureCaptureThrowRestoresActiveTextureUnit();
        testUnassignedSlot6VisibleFromAllSixCardinalDirections();
        testWatermarkEvictionFloorRingRefreshAndLoadEpoch();
        testSharedEboAtomicGrowthAndVaoRollback();
        testDimensionTablePublishVisibleWithoutNullSlot();
        testSharedEboGrowthDoesNotRebindRetiredEboToBoundRegionVao();
        testPerDimensionTelemetrySnapshotAndConcurrentUnload();
        testOwningGlExposedAndRejectsCrossBackendUploadOrDestroy();
        testCrossBackendRenderAndCompactionRejectedBeforeGlCalls();
        testSharedEboGrowthRemapsSavedArrayBufferBinding();
        testConcurrentUnloadDoesNotHideSurvivingDimension();
        testExplicitUploadRejectsMismatchedAttachedBackend();
        testSectionCompileDelegateNullResortUnrecognizedAndUnbound();
        testSectionCompileDelegate26AcceptedAndOwnershipAndMetadata();
        testSectionCompileDelegate121ObfuscatedCompiledSection();
        testSectionCompileDelegateExceptionsCustomHandlerCloseAndCounters();
        testSectionCompileDelegateRequiresFreshBlockEntitiesWhenDirtyOrUncompiled();
        testSectionCompileDelegateCompetingInstallAndRollbackSafety();
        testSectionCompileDelegateReleaseFailurePerAllocationRetryAndCommit();
        testSectionCompileDelegate26DeclinesWhilePriorUploadOrWorkerPending();
        testSectionCompileDelegate121DeclinesWhilePriorWorkerCanWriteGlobals();
        testSectionCompileDelegate121RuntimeLifecycleUnblocksWithoutGc();
        testSectionCompileDelegate26DefersMeshCloseUntilAllRemovalsSucceed();
        testSectionCompileDelegate121DeclinesExplicitGlobalsWithoutUpdater();
        testTerrainVaoLoc5AfterGrowCompactAndDefaultZero();
        testVanillaChunkEntityAttrib21LifecycleRebindAndZeroLeaks();
        testVanillaChunkEntityAttrib21OwnerReuseEvictionAndFailureSafety();
        testVanillaChunkEntityAttrib21LutStagingAndReflection();

        System.out.println(
                "[VesselChunkRenderDriverTest] passed=" + passed + " failed=" + failed);
        if (failed != 0) {
            System.exit(1);
        }
    }

    // -----------------------------------------------------------------------
    // Tests
    // -----------------------------------------------------------------------

    // -----------------------------------------------------------------------
    // VesselSectionCompileDelegate tests
    // -----------------------------------------------------------------------

    private static final String VSC_DISPATCHER =
            "net/minecraft/client/renderer/chunk/SectionRenderDispatcher";
    private static final String VSC_COMPILED_SECTION =
            "net/minecraft/client/renderer/chunk/SectionRenderDispatcher$CompiledSection";
    private static final String VSC_RENDER_SECTION =
            "net/minecraft/client/renderer/chunk/SectionRenderDispatcher$RenderSection";
    private static final String VSC_COMPILE_TASK =
            "net/minecraft/client/renderer/chunk/SectionRenderDispatcher$RenderSection$CompileTask";
    private static final String VSC_REBUILD_TASK =
            "net/minecraft/client/renderer/chunk/SectionRenderDispatcher$RenderSection$RebuildTask";
    private static final String VSC_RESORT_TASK =
            "net/minecraft/client/renderer/chunk/SectionRenderDispatcher$RenderSection$ResortTransparencyTask";
    private static final String VSC_SECTION_MESH =
            "net/minecraft/client/renderer/chunk/SectionMesh";
    private static final String VSC_COMPILED_SECTION_MESH =
            "net/minecraft/client/renderer/chunk/CompiledSectionMesh";
    private static final String VSC_COMPILER_RESULTS =
            "net/minecraft/client/renderer/chunk/SectionCompiler$Results";
    private static final String VSC_TRANSLUCENCY_POV =
            "net/minecraft/client/renderer/chunk/TranslucencyPointOfView";
    private static final String VSC_VISIBILITY_SET =
            "net/minecraft/client/renderer/chunk/VisibilitySet";
    private static final String VSC_LEVEL_RENDERER =
            "net/minecraft/client/renderer/LevelRenderer";
    private static final String VSC_SECTION_UBER_BUFFERS =
            "net/minecraft/client/renderer/chunk/SectionRenderDispatcher$SectionUberBuffers";
    private static final String VSC_UBER_GPU_BUFFER =
            "com/mojang/blaze3d/vertex/UberGpuBuffer";
    private static final String VSC_STAGED_ALLOC_ENTRY =
            "com/mojang/blaze3d/vertex/UberGpuBuffer$StagedAllocationEntry";
    private static final String VSC_COMPILE_QUEUE =
            "net/minecraft/client/renderer/chunk/CompileTaskDynamicQueue";
    private static final String VSC_BLOCK_POS = "net/minecraft/core/BlockPos";

    private static String internalName(Class<?> cls) {
        return cls.getName().replace('.', '/');
    }

    private static String descOf(Class<?> cls) {
        return "L" + internalName(cls) + ";";
    }

    private static long packBlockPos(int x, int y, int z) {
        return (((long) x & 0x3FFFFFFL) << 38)
                | (((long) z & 0x3FFFFFFL) << 12)
                | ((long) y & 0xFFFL);
    }

    // Synthetic 26.1.2 reflection fakes (matching vanilla field/method visibility).
    private interface Fake26SectionMesh extends AutoCloseable {
        default List<Object> getRenderableBlockEntities() {
            return Collections.emptyList();
        }
        default boolean hasRenderableLayers() {
            return false;
        }
        @Override
        default void close() { }
    }

    private static final class Fake26VisibilitySet {
        final String label;
        boolean allVisible;

        Fake26VisibilitySet() {
            this.label = "fresh";
        }

        Fake26VisibilitySet(String label) {
            this.label = label;
        }

        public void setAll(boolean visible) {
            this.allVisible = visible;
        }
    }

    private static final class Fake26Pov {
        Fake26Pov() { }
    }

    private static final class Fake26Results {
        public final List<Object> blockEntities = new ArrayList<Object>();
        public final List<String> renderedLayers = new ArrayList<String>();
        public Fake26VisibilitySet visibilitySet = new Fake26VisibilitySet("results-default");

        Fake26Results() { }
    }

    private static final class Fake26CompiledSectionMesh implements Fake26SectionMesh {
        public static final Fake26SectionMesh UNCOMPILED = new Fake26SectionMesh() { };
        public static final Fake26SectionMesh EMPTY = new Fake26SectionMesh() { };

        final List<Object> renderableBlockEntities;
        private final Fake26VisibilitySet visibilitySet;
        final Fake26Pov pov;
        final boolean hasLayers;
        boolean returnNullBlockEntities;
        boolean throwOnClose;
        boolean closed;
        int closeCalls;
        Fake26Dispatcher lockSource;
        List<String> eventLog;
        String logTag = "mesh";
        final List<Boolean> closeWithLockHeld = new ArrayList<Boolean>();
        final Map<String, AtomicBoolean> vertexBufferUploaded = new LinkedHashMap<String, AtomicBoolean>();
        final Map<String, AtomicBoolean> indexBufferUploaded = new LinkedHashMap<String, AtomicBoolean>();

        Fake26CompiledSectionMesh(Fake26Pov pov, Fake26Results results) {
            this.pov = pov;
            this.renderableBlockEntities = results.blockEntities;
            this.visibilitySet = results.visibilitySet;
            this.hasLayers = !results.renderedLayers.isEmpty();
            for (int i = 0; i < results.renderedLayers.size(); i++) {
                String layer = results.renderedLayers.get(i);
                this.vertexBufferUploaded.put(layer, new AtomicBoolean(false));
                this.indexBufferUploaded.put(layer, new AtomicBoolean(false));
            }
        }

        void setVertexBufferUploaded(String layer) {
            vertexBufferUploaded.get(layer).set(true);
        }

        void setIndexBufferUploaded(String layer) {
            indexBufferUploaded.get(layer).set(true);
        }

        @Override
        public List<Object> getRenderableBlockEntities() {
            if (returnNullBlockEntities) {
                return null;
            }
            return renderableBlockEntities;
        }

        @Override
        public boolean hasRenderableLayers() {
            return hasLayers;
        }

        @Override
        public void close() {
            closeCalls++;
            if (eventLog != null) {
                eventLog.add(logTag + ":close");
            }
            if (lockSource != null) {
                closeWithLockHeld.add(Boolean.valueOf(lockSource.copyLock.isHeldByCurrentThread()));
            }
            if (throwOnClose) {
                throw new IllegalStateException("boom-close");
            }
            vertexBufferUploaded.clear();
            indexBufferUploaded.clear();
            closed = true;
        }

        Fake26VisibilitySet visibility() {
            return visibilitySet;
        }
    }

    private static final class Fake26StagedEntry {
        @SuppressWarnings("unused")
        Object callback;

        Fake26StagedEntry(Object callback) {
            this.callback = callback;
        }
    }

    private static final class Fake26CompileQueue {
        private final List<Object> tasks = new ArrayList<Object>();
    }

    private static final class Fake26UberBuffer {
        final Fake26Dispatcher dispatcher;
        final List<Object> removedMeshes = new ArrayList<Object>();
        final List<Boolean> removedWithLockHeld = new ArrayList<Boolean>();
        final Map<Object, Fake26StagedEntry> stagedAllocations =
                new LinkedHashMap<Object, Fake26StagedEntry>();
        final Set<Object> skippedStagedAllocations = new HashSet<Object>();
        List<String> eventLog;
        String logTag = "buf";
        boolean throwOnRemove;
        int removeCalls;

        Fake26UberBuffer(Fake26Dispatcher dispatcher) {
            this.dispatcher = dispatcher;
        }

        @SuppressWarnings("unused")
        public void removeAllocation(Object mesh) {
            removeCalls++;
            removedWithLockHeld.add(Boolean.valueOf(dispatcher.copyLock.isHeldByCurrentThread()));
            if (throwOnRemove) {
                throw new IllegalStateException("boom-remove-allocation");
            }
            if (eventLog != null) {
                eventLog.add(logTag + ":remove");
            }
            skippedStagedAllocations.add(mesh);
            removedMeshes.add(mesh);
        }
    }

    private static final class Fake26UberBuffers {
        @SuppressWarnings("unused")
        private final Fake26UberBuffer vertexBuffer;
        @SuppressWarnings("unused")
        private final Fake26UberBuffer indexBuffer;

        Fake26UberBuffers(Fake26UberBuffer vertexBuffer, Fake26UberBuffer indexBuffer) {
            this.vertexBuffer = vertexBuffer;
            this.indexBuffer = indexBuffer;
        }
    }

    private static final class Fake26LevelRenderer {
        final List<Fake26RenderSection> recentlyCompiled = new ArrayList<Fake26RenderSection>();
        boolean throwOnNotify;
        Consumer<Fake26RenderSection> onNotify;

        @SuppressWarnings("unused")
        public void addRecentlyCompiledSection(Fake26RenderSection section) {
            recentlyCompiled.add(section);
            if (onNotify != null) {
                onNotify.accept(section);
            }
            if (throwOnNotify) {
                throw new IllegalStateException("boom-notify-26");
            }
        }
    }

    private static final class Fake26Dispatcher {
        private final ReentrantLock copyLock = new ReentrantLock();
        private final Fake26CompileQueue compileQueue = new Fake26CompileQueue();
        private Fake26LevelRenderer renderer = new Fake26LevelRenderer();
        private Map<String, Fake26UberBuffers> chunkUberBuffers =
                new LinkedHashMap<String, Fake26UberBuffers>();
    }

    private static final class Fake26RenderSection {
        public final AtomicReference<Fake26SectionMesh> sectionMesh =
                new AtomicReference<Fake26SectionMesh>(Fake26CompiledSectionMesh.UNCOMPILED);
        final Fake26Dispatcher this$0;
        private volatile long sectionNode;
        private boolean dirty = true;
        private long uploadedTime;
        int isDirtyCalls;
        Runnable onIsDirty;
        int getSectionNodeCalls;
        Runnable onGetSectionNode;
        boolean throwOnRelease;
        final List<Fake26SectionMesh> releasedMeshes = new ArrayList<Fake26SectionMesh>();
        final List<Boolean> releasedWithLockHeld = new ArrayList<Boolean>();

        Fake26RenderSection(Fake26Dispatcher dispatcher, long sectionNode) {
            this.this$0 = dispatcher;
            this.sectionNode = sectionNode;
        }

        public long getSectionNode() {
            getSectionNodeCalls++;
            if (onGetSectionNode != null) {
                onGetSectionNode.run();
            }
            return sectionNode;
        }

        public boolean isDirty() {
            isDirtyCalls++;
            if (onIsDirty != null) {
                onIsDirty.run();
            }
            return dirty;
        }

        @SuppressWarnings("unused")
        private void releaseSectionMesh(Fake26SectionMesh prev) {
            releasedMeshes.add(prev);
            releasedWithLockHeld.add(Boolean.valueOf(this$0.copyLock.isHeldByCurrentThread()));
            if (throwOnRelease) {
                throw new IllegalStateException("boom-release");
            }
        }
    }

    private abstract static class Fake26CompileTask {
        protected final AtomicBoolean isCancelled = new AtomicBoolean();
        protected final AtomicBoolean isCompleted = new AtomicBoolean();
        final Fake26RenderSection this$1;

        Fake26CompileTask(Fake26RenderSection section) {
            this.this$1 = section;
        }
    }

    private static final class Fake26RebuildTask extends Fake26CompileTask {
        Fake26RebuildTask(Fake26RenderSection section) {
            super(section);
        }
    }

    private static final class Fake26ResortTask extends Fake26CompileTask {
        Fake26ResortTask(Fake26RenderSection section) {
            super(section);
        }
    }

    private static final class Fake26OtherTask extends Fake26CompileTask {
        Fake26OtherTask(Fake26RenderSection section) {
            super(section);
        }
    }

    private abstract static class Fake26CompileTaskNoCompleted {
        @SuppressWarnings("unused")
        protected final AtomicBoolean isCancelled = new AtomicBoolean();
    }

    private static final class Fake26RebuildTaskNoCompleted extends Fake26CompileTaskNoCompleted { }

    private static SymbolTable buildFake26SymbolTable(
            boolean includeMeshMembers, boolean includeCompleted) {
        return buildFake26SymbolTable(includeMeshMembers, includeCompleted, true, false);
    }

    private static SymbolTable buildFake26SymbolTable(
            boolean includeMeshMembers,
            boolean includeCompleted,
            boolean includeLevelRenderer,
            boolean includeUberBuffers) {
        List<String[]> entries = new ArrayList<String[]>();
        entries.add(new String[]{"C\t" + VSC_DISPATCHER, internalName(Fake26Dispatcher.class), ""});
        entries.add(new String[]{"C\t" + VSC_RENDER_SECTION, internalName(Fake26RenderSection.class), ""});
        if (includeCompleted) {
            entries.add(new String[]{"C\t" + VSC_COMPILE_TASK, internalName(Fake26CompileTask.class), ""});
            entries.add(new String[]{"C\t" + VSC_REBUILD_TASK, internalName(Fake26RebuildTask.class), ""});
        } else {
            entries.add(new String[]{"C\t" + VSC_COMPILE_TASK, internalName(Fake26CompileTaskNoCompleted.class), ""});
            entries.add(new String[]{"C\t" + VSC_REBUILD_TASK, internalName(Fake26RebuildTaskNoCompleted.class), ""});
        }
        entries.add(new String[]{"C\t" + VSC_RESORT_TASK, internalName(Fake26ResortTask.class), ""});
        if (includeLevelRenderer) {
            entries.add(new String[]{"C\t" + VSC_LEVEL_RENDERER, internalName(Fake26LevelRenderer.class), ""});
            entries.add(new String[]{
                "M\t" + VSC_LEVEL_RENDERER + "\taddRecentlyCompiledSection\t(L" + VSC_RENDER_SECTION + ";)V",
                "addRecentlyCompiledSection",
                "(" + descOf(Fake26RenderSection.class) + ")V"
            });
        }
        if (includeMeshMembers) {
            entries.add(new String[]{"C\t" + VSC_SECTION_MESH, internalName(Fake26SectionMesh.class), ""});
            entries.add(new String[]{"C\t" + VSC_COMPILED_SECTION_MESH, internalName(Fake26CompiledSectionMesh.class), ""});
            entries.add(new String[]{"C\t" + VSC_COMPILER_RESULTS, internalName(Fake26Results.class), ""});
            entries.add(new String[]{"C\t" + VSC_TRANSLUCENCY_POV, internalName(Fake26Pov.class), ""});
            entries.add(new String[]{"C\t" + VSC_VISIBILITY_SET, internalName(Fake26VisibilitySet.class), ""});
            entries.add(new String[]{
                "M\t" + VSC_RENDER_SECTION + "\treleaseSectionMesh\t(L" + VSC_SECTION_MESH + ";)V",
                "releaseSectionMesh",
                "(" + descOf(Fake26SectionMesh.class) + ")V"
            });
        }
        entries.add(new String[]{"C\t" + VSC_COMPILE_QUEUE, internalName(Fake26CompileQueue.class), ""});
        if (includeUberBuffers) {
            entries.add(new String[]{"C\t" + VSC_SECTION_UBER_BUFFERS, internalName(Fake26UberBuffers.class), ""});
            entries.add(new String[]{"C\t" + VSC_UBER_GPU_BUFFER, internalName(Fake26UberBuffer.class), ""});
            entries.add(new String[]{"C\t" + VSC_STAGED_ALLOC_ENTRY, internalName(Fake26StagedEntry.class), ""});
        }
        return VesselLightSimTest.buildSyntheticSymbolTable(
                SymbolTable.MC_26_1_2, entries.toArray(new String[entries.size()][]));
    }

    // Synthetic 1.21.1 renamed reflection fakes (mapped exclusively via SymbolTable).
    private static final class Fake21BlockPos {
        private volatile long packed;

        Fake21BlockPos(int x, int y, int z) {
            this.packed = packBlockPos(x, y, z);
        }

        void set(int x, int y, int z) {
            this.packed = packBlockPos(x, y, z);
        }

        @SuppressWarnings("unused")
        public long p() {
            return packed;
        }
    }

    private static final class Fake21Vis {
        final String label;
        boolean allVisible;

        Fake21Vis() {
            this.label = "fresh-21";
        }

        Fake21Vis(String label) {
            this.label = label;
        }

        @SuppressWarnings("unused")
        public void sa(boolean v) {
            this.allVisible = v;
        }
    }

    private static class Fake21Compiled {
        public static final Fake21Compiled U = new Fake21Compiled() { };
        public static final Fake21Compiled E = new Fake21Compiled() { };

        final Set<String> hb = new HashSet<String>();
        final List<Object> be = new ArrayList<Object>();
        Fake21Vis vs = new Fake21Vis("default-closed");

        Fake21Compiled() { }
    }

    private static final class Fake21LevelRenderer {
        final List<Fake21RenderSection> recentlyCompiled = new ArrayList<Fake21RenderSection>();
        boolean throwOnNotify;
        Consumer<Fake21RenderSection> onNotify;

        @SuppressWarnings("unused")
        void arc(Fake21RenderSection section) {
            recentlyCompiled.add(section);
            if (onNotify != null) {
                onNotify.accept(section);
            }
            if (throwOnNotify) {
                throw new IllegalStateException("boom-notify-21");
            }
        }
    }

    private static final class Fake21Dispatcher {
        final Fake21LevelRenderer lr = new Fake21LevelRenderer();
        final Queue<Object> qh = new ConcurrentLinkedQueue<Object>();
        final Queue<Object> ql = new ConcurrentLinkedQueue<Object>();
    }

    private static final class Fake21RenderSection {
        public final AtomicReference<Fake21Compiled> c =
                new AtomicReference<Fake21Compiled>(Fake21Compiled.U);
        final Fake21Dispatcher d;
        final AtomicInteger ic = new AtomicInteger();
        volatile Fake21BlockPos origin;
        int getOriginCalls;
        Runnable onGetOrigin;
        boolean dirty = true;
        int isDirtyCalls;
        Runnable onIsDirty;
        List<Object> globalBe;
        boolean throwOnGlobalBe;
        Runnable onGlobalBe;

        Fake21RenderSection(int sx, int sy, int sz) {
            this(new Fake21Dispatcher(), sx, sy, sz);
        }

        Fake21RenderSection(Fake21Dispatcher dispatcher, int sx, int sy, int sz) {
            this.d = dispatcher;
            this.origin = new Fake21BlockPos(sx << 4, sy << 4, sz << 4);
        }

        @SuppressWarnings("unused")
        public Fake21BlockPos go() {
            getOriginCalls++;
            if (onGetOrigin != null) {
                onGetOrigin.run();
            }
            return origin;
        }

        @SuppressWarnings("unused")
        public boolean id() {
            isDirtyCalls++;
            if (onIsDirty != null) {
                onIsDirty.run();
            }
            return dirty;
        }

        @SuppressWarnings("unused")
        void ug(java.util.Collection<Object> globals) {
            if (onGlobalBe != null) {
                onGlobalBe.run();
            }
            if (throwOnGlobalBe) {
                throw new IllegalStateException("boom-global-be-21");
            }
            this.globalBe = new ArrayList<Object>(globals);
        }
    }

    private abstract static class Fake21CompileTask {
        @SuppressWarnings("unused")
        protected final AtomicBoolean b = new AtomicBoolean();
    }

    private static final class Fake21RebuildTask extends Fake21CompileTask {
        protected Object r;
        @SuppressWarnings("unused")
        final Fake21RenderSection e;

        Fake21RebuildTask(Fake21RenderSection section, Object region) {
            this.e = section;
            this.r = region;
        }
    }

    private static final class Fake21ResortTask extends Fake21CompileTask { }

    private static SymbolTable buildFake21SymbolTable(boolean includeCompiled) {
        return buildFake21SymbolTable(includeCompiled, true, true);
    }

    private static SymbolTable buildFake21SymbolTable(
            boolean includeCompiled, boolean includeLevelRenderer, boolean includeIsDirty) {
        return buildFake21SymbolTable(includeCompiled, includeLevelRenderer, includeIsDirty, true);
    }

    private static SymbolTable buildFake21SymbolTable(
            boolean includeCompiled,
            boolean includeLevelRenderer,
            boolean includeIsDirty,
            boolean includeUpdateGlobal) {
        List<String[]> entries = new ArrayList<String[]>();
        entries.add(new String[]{"C\t" + VSC_RENDER_SECTION, internalName(Fake21RenderSection.class), ""});
        entries.add(new String[]{"C\t" + VSC_COMPILE_TASK, internalName(Fake21CompileTask.class), ""});
        entries.add(new String[]{"C\t" + VSC_REBUILD_TASK, internalName(Fake21RebuildTask.class), ""});
        entries.add(new String[]{"C\t" + VSC_RESORT_TASK, internalName(Fake21ResortTask.class), ""});
        entries.add(new String[]{"C\t" + VSC_BLOCK_POS, internalName(Fake21BlockPos.class), ""});
        entries.add(new String[]{
            "F\t" + VSC_COMPILE_TASK + "\tisCancelled", "b", "Ljava/util/concurrent/atomic/AtomicBoolean;"
        });
        entries.add(new String[]{
            "F\t" + VSC_REBUILD_TASK + "\tthis$1", "e", descOf(Fake21RenderSection.class)
        });
        entries.add(new String[]{
            "F\t" + VSC_REBUILD_TASK + "\tregion", "r", "Ljava/lang/Object;"
        });
        entries.add(new String[]{
            "M\t" + VSC_RENDER_SECTION + "\tgetOrigin\t()L" + VSC_BLOCK_POS + ";",
            "go", "()" + descOf(Fake21BlockPos.class)
        });
        entries.add(new String[]{"M\t" + VSC_BLOCK_POS + "\tasLong\t()J", "p", "()J"});
        if (includeIsDirty) {
            entries.add(new String[]{"M\t" + VSC_RENDER_SECTION + "\tisDirty\t()Z", "id", "()Z"});
        }
        if (includeCompiled) {
            entries.add(new String[]{"C\t" + VSC_DISPATCHER, internalName(Fake21Dispatcher.class), ""});
            entries.add(new String[]{"C\t" + VSC_COMPILED_SECTION, internalName(Fake21Compiled.class), ""});
            entries.add(new String[]{"C\t" + VSC_VISIBILITY_SET, internalName(Fake21Vis.class), ""});
            entries.add(new String[]{
                "F\t" + VSC_RENDER_SECTION + "\tthis$0", "d", descOf(Fake21Dispatcher.class)
            });
            entries.add(new String[]{
                "F\t" + VSC_RENDER_SECTION + "\tinitialCompilationCancelCount",
                "ic",
                "Ljava/util/concurrent/atomic/AtomicInteger;"
            });
            if (includeLevelRenderer) {
                entries.add(new String[]{"C\t" + VSC_LEVEL_RENDERER, internalName(Fake21LevelRenderer.class), ""});
                entries.add(new String[]{
                    "F\t" + VSC_DISPATCHER + "\trenderer", "lr", descOf(Fake21LevelRenderer.class)
                });
                entries.add(new String[]{
                    "M\t" + VSC_LEVEL_RENDERER + "\taddRecentlyCompiledSection\t(L" + VSC_RENDER_SECTION + ";)V",
                    "arc", "(" + descOf(Fake21RenderSection.class) + ")V"
                });
            }
            entries.add(new String[]{"F\t" + VSC_COMPILED_SECTION + "\tUNCOMPILED", "U", descOf(Fake21Compiled.class)});
            entries.add(new String[]{"F\t" + VSC_COMPILED_SECTION + "\tEMPTY", "E", descOf(Fake21Compiled.class)});
            entries.add(new String[]{"F\t" + VSC_COMPILED_SECTION + "\trenderableBlockEntities", "be", "Ljava/util/List;"});
            entries.add(new String[]{"F\t" + VSC_COMPILED_SECTION + "\tvisibilitySet", "vs", descOf(Fake21Vis.class)});
            entries.add(new String[]{"M\t" + VSC_VISIBILITY_SET + "\tsetAll\t(Z)V", "sa", "(Z)V"});
            entries.add(new String[]{
                "F\t" + VSC_RENDER_SECTION + "\tcompiled", "c", "Ljava/util/concurrent/atomic/AtomicReference;"
            });
            entries.add(new String[]{
                "F\t" + VSC_DISPATCHER + "\ttoBatchHighPriority", "qh", "Ljava/util/Queue;"
            });
            entries.add(new String[]{
                "F\t" + VSC_DISPATCHER + "\ttoBatchLowPriority", "ql", "Ljava/util/Queue;"
            });
            if (includeUpdateGlobal) {
                entries.add(new String[]{
                    "M\t" + VSC_RENDER_SECTION + "\tupdateGlobalBlockEntities\t(Ljava/util/Collection;)V",
                    "ug", "(Ljava/util/Collection;)V"
                });
            }
        }
        return VesselLightSimTest.buildSyntheticSymbolTable(
                SymbolTable.MC_1_21_1, entries.toArray(new String[entries.size()][]));
    }

    private static void testSectionCompileDelegateNullResortUnrecognizedAndUnbound() {
        ClassLoader cl = VesselChunkRenderDriverTest.class.getClassLoader();
        HostDiagRing diag = new HostDiagRing();
        SymbolTable sym26 = buildFake26SymbolTable(true, true);
        VesselSectionCompileDelegate del = VesselSectionCompileDelegate.bind(
                sym26, cl, (sx, sy, sz) -> true, diag);
        check(del.isBound(), "vsc26 bound");
        checkEq(VesselSectionCompileDelegate.Layout.SECTION_MESH, del.layout(), "vsc26 layout");
        check(del.unbindReason() == null, "vsc26 unbindReason null");
        checkEq(SymbolTable.MC_26_1_2, del.mcCode(), "vsc26 mcCode");

        Fake26Dispatcher disp = new Fake26Dispatcher();
        Fake26RenderSection sec = new Fake26RenderSection(disp, 0L);

        check(!del.vetoSectionCompile(null), "vsc null task passes through");
        Fake26ResortTask resort = new Fake26ResortTask(sec);
        check(!del.vetoSectionCompile(resort), "vsc resort task passes through");
        check(!resort.isCompleted.get(), "vsc resort isCompleted untouched");
        check(!del.vetoSectionCompile(new Object()), "vsc unrecognized object passes through");
        Fake26OtherTask other = new Fake26OtherTask(sec);
        check(!del.vetoSectionCompile(other), "vsc non-rebuild CompileTask passes through");
        check(!other.isCompleted.get(), "vsc non-rebuild isCompleted untouched");
        checkEq(0, disp.renderer.recentlyCompiled.size(), "vsc no notifications on pass-through");
        checkEq(0L, del.acceptedCount(), "vsc accepted=0");
        checkEq(4L, del.passedThroughCount(), "vsc passed=4");
        checkEq(1L, del.resortPassThroughCount(), "vsc resort=1");
        checkEq(0L, del.errorPassThroughCount(), "vsc error=0");

        // Unbound cases.
        SymbolTable empty21 = VesselLightSimTest.buildSyntheticSymbolTable(
                SymbolTable.MC_1_21_1, new String[0][]);
        VesselSectionCompileDelegate unboundEmpty = VesselSectionCompileDelegate.bind(
                empty21, cl, (sx, sy, sz) -> true, diag);
        check(!unboundEmpty.isBound(), "vsc empty 1.21.1 unbound");
        checkEq(VesselSectionCompileDelegate.Layout.UNBOUND, unboundEmpty.layout(), "vsc empty layout");
        check(unboundEmpty.unbindReason() != null, "vsc empty reason present");
        check(!unboundEmpty.vetoSectionCompile(new Fake26RebuildTask(sec)), "vsc unbound passes through");

        SymbolTable noCompleted26 = buildFake26SymbolTable(true, false);
        VesselSectionCompileDelegate unboundNoComp = VesselSectionCompileDelegate.bind(
                noCompleted26, cl, (sx, sy, sz) -> true, diag);
        check(!unboundNoComp.isBound(), "vsc 26 missing isCompleted unbound");

        SymbolTable noMesh26 = buildFake26SymbolTable(false, true);
        VesselSectionCompileDelegate unboundNoMesh = VesselSectionCompileDelegate.bind(
                noMesh26, cl, (sx, sy, sz) -> true, diag);
        check(!unboundNoMesh.isBound(), "vsc 26 missing mesh members unbound");

        SymbolTable noLr26 = buildFake26SymbolTable(true, true, false, false);
        VesselSectionCompileDelegate unboundNoLr26 = VesselSectionCompileDelegate.bind(
                noLr26, cl, (sx, sy, sz) -> true, diag);
        check(!unboundNoLr26.isBound(), "vsc 26 missing LevelRenderer unbound");

        SymbolTable aliasedResort = VesselLightSimTest.buildSyntheticSymbolTable(
                SymbolTable.MC_26_1_2,
                new String[][]{
                    {"C\t" + VSC_REBUILD_TASK, internalName(Fake26RebuildTask.class), ""},
                    {"C\t" + VSC_RESORT_TASK, internalName(Fake26RebuildTask.class), ""},
                });
        VesselSectionCompileDelegate unboundAliased = VesselSectionCompileDelegate.bind(
                aliasedResort, cl, (sx, sy, sz) -> true, diag);
        check(!unboundAliased.isBound(), "vsc aliased resort/rebuild rejected");

        VesselSectionCompileDelegate unboundNoPred = VesselSectionCompileDelegate.bind(
                sym26, cl, null, null, null, diag);
        check(!unboundNoPred.isBound(), "vsc null predicates rejected");

        SymbolTable noLr21 = buildFake21SymbolTable(true, false, true);
        VesselSectionCompileDelegate unboundNoLr21 = VesselSectionCompileDelegate.bind(
                noLr21, cl, (sx, sy, sz) -> true, diag);
        check(!unboundNoLr21.isBound(), "vsc 1.21.1 missing LevelRenderer unbound");

        SymbolTable partial21 = buildFake21SymbolTable(false);
        VesselSectionCompileDelegate unboundPartial21 = VesselSectionCompileDelegate.bind(
                partial21, cl, (sx, sy, sz) -> true, diag);
        check(!unboundPartial21.isBound(), "vsc partial 1.21.1 unbound");
        check(!unboundPartial21.vetoSectionCompile(new Fake21ResortTask()),
                "vsc partial 1.21.1 resort passes through");
        checkEq(1L, unboundPartial21.resortPassThroughCount(),
                "vsc partial 1.21.1 still tracks resort count");
    }

    private static void testSectionCompileDelegate26AcceptedAndOwnershipAndMetadata() {
        ClassLoader cl = VesselChunkRenderDriverTest.class.getClassLoader();
        SymbolTable sym26 = buildFake26SymbolTable(true, true);
        AtomicBoolean globalOwned = new AtomicBoolean(false);
        final int[] lastCoords = new int[3];
        final int[] ownerCalls = new int[1];
        AtomicBoolean allowSection = new AtomicBoolean(false);
        AtomicReference<VesselSectionCompileDelegate.SectionMetadata> nextMeta =
                new AtomicReference<VesselSectionCompileDelegate.SectionMetadata>(
                        VesselSectionCompileDelegate.SectionMetadata.preserveExisting());

        VesselSectionCompileDelegate del = VesselSectionCompileDelegate.bind(
                sym26,
                cl,
                globalOwned::get,
                (sx, sy, sz) -> {
                    ownerCalls[0]++;
                    lastCoords[0] = sx;
                    lastCoords[1] = sy;
                    lastCoords[2] = sz;
                    return allowSection.get();
                },
                (task, section, sx, sy, sz, existing) -> nextMeta.get(),
                new HostDiagRing());
        check(del.isBound(), "vsc26 full bound");

        Fake26Dispatcher disp = new Fake26Dispatcher();
        long node = VesselSectionCompileDelegate.packSectionNode(-3, -4, 7);
        Fake26RenderSection sec = new Fake26RenderSection(disp, node);

        // Pre-populate compiled mesh with terrain layers, block entities, and custom visibility.
        Fake26Results prevResults = new Fake26Results();
        Object chest = "chest-be";
        Object sign = "sign-be";
        prevResults.blockEntities.add(chest);
        prevResults.blockEntities.add(sign);
        prevResults.renderedLayers.add("solid");
        Fake26VisibilitySet customVis = new Fake26VisibilitySet("custom-vis");
        prevResults.visibilitySet = customVis;
        Fake26CompiledSectionMesh prevMesh = new Fake26CompiledSectionMesh(new Fake26Pov(), prevResults);
        sec.sectionMesh.set(prevMesh);
        sec.dirty = false;

        // 1. Global predicate false -> fail open without querying sectionOwnership.
        Fake26RebuildTask t1 = new Fake26RebuildTask(sec);
        check(!del.vetoSectionCompile(t1), "vsc26 global false -> pass through");
        checkEq(0, ownerCalls[0], "vsc26 global false skips section ownership");
        check(!t1.isCompleted.get(), "vsc26 global false keeps isCompleted false");

        // 2. Global true, section unowned -> fail open and verify negative coords.
        globalOwned.set(true);
        check(!del.vetoSectionCompile(t1), "vsc26 unowned section -> pass through");
        checkEq(1, ownerCalls[0], "vsc26 section ownership invoked");
        checkEq(-3, lastCoords[0], "vsc26 sx=-3");
        checkEq(-4, lastCoords[1], "vsc26 sy=-4");
        checkEq(7, lastCoords[2], "vsc26 sz=7");
        check(!t1.isCompleted.get(), "vsc26 unowned keeps isCompleted false");

        // 3. Clean owned compiled section with preserveExisting -> installs mesh, notifies, releases prev.
        allowSection.set(true);
        check(del.vetoSectionCompile(t1), "vsc26 owned rebuild accepted");
        check(t1.isCompleted.get(), "vsc26 accepted marks isCompleted true");
        check(!t1.isCancelled.get(), "vsc26 accepted keeps isCancelled false");
        Fake26SectionMesh installedObj = sec.sectionMesh.get();
        check(installedObj instanceof Fake26CompiledSectionMesh, "vsc26 installed compiled mesh");
        Fake26CompiledSectionMesh installed = (Fake26CompiledSectionMesh) installedObj;
        check(installed != prevMesh, "vsc26 installed is fresh instance");
        check(!installed.hasRenderableLayers(), "vsc26 installed has 0 terrain layers");
        checkEq(Arrays.asList(chest, sign), installed.getRenderableBlockEntities(),
                "vsc26 preserved renderableBlockEntities");
        check(installed.getRenderableBlockEntities() != prevMesh.getRenderableBlockEntities(),
                "vsc26 block entities copied into fresh list");
        check(installed.visibility() == customVis, "vsc26 preserved visibilitySet");
        checkEq(1, disp.renderer.recentlyCompiled.size(), "vsc26 notified LevelRenderer once");
        check(disp.renderer.recentlyCompiled.get(0) == sec, "vsc26 notified exact RenderSection");
        check(sec.uploadedTime != 0L, "vsc26 initialized uploadedTime");
        long firstUploadedTime = sec.uploadedTime;
        checkEq(1, sec.releasedMeshes.size(), "vsc26 released previous mesh once");
        check(sec.releasedMeshes.get(0) == prevMesh, "vsc26 released exact previous mesh");
        check(Boolean.TRUE.equals(sec.releasedWithLockHeld.get(0)),
                "vsc26 release held copyLock");
        check(!disp.copyLock.isLocked(), "vsc26 copyLock unlocked after accept");

        // 4. Already-completed and already-cancelled tasks fail open without mutating.
        int notifiesBefore = disp.renderer.recentlyCompiled.size();
        check(!del.vetoSectionCompile(t1), "vsc26 already completed passes through");
        Fake26RebuildTask cancelled = new Fake26RebuildTask(sec);
        cancelled.isCancelled.set(true);
        check(!del.vetoSectionCompile(cancelled), "vsc26 cancelled passes through");
        check(!cancelled.isCompleted.get(), "vsc26 cancelled stays incomplete");
        checkEq(notifiesBefore, disp.renderer.recentlyCompiled.size(),
                "vsc26 no notifications for completed/cancelled");

        // 5. Explicit metadata replacement (bed + banner + newVis) works even when dirty.
        sec.dirty = true;
        Object bed = "bed-be";
        Object banner = "banner-be";
        Fake26VisibilitySet newVis = new Fake26VisibilitySet("new-vis");
        nextMeta.set(VesselSectionCompileDelegate.SectionMetadata.of(
                Arrays.asList(bed, banner), newVis));
        Fake26RebuildTask t2 = new Fake26RebuildTask(sec);
        check(del.vetoSectionCompile(t2), "vsc26 explicit metadata accepted");
        Fake26CompiledSectionMesh m2 = (Fake26CompiledSectionMesh) sec.sectionMesh.get();
        checkEq(Arrays.asList(bed, banner), m2.getRenderableBlockEntities(),
                "vsc26 replaced block entities");
        check(m2.visibility() == newVis, "vsc26 replaced visibilitySet");
        checkEq(firstUploadedTime, sec.uploadedTime, "vsc26 preserves non-zero uploadedTime");

        // 6. Explicit empty list clears stale block entities on dirty section while preserving newVis.
        nextMeta.set(VesselSectionCompileDelegate.SectionMetadata.of(
                Collections.emptyList(), null));
        Fake26RebuildTask t3 = new Fake26RebuildTask(sec);
        check(del.vetoSectionCompile(t3), "vsc26 empty be list accepted");
        Fake26CompiledSectionMesh m3 = (Fake26CompiledSectionMesh) sec.sectionMesh.get();
        checkEq(0, m3.getRenderableBlockEntities().size(), "vsc26 cleared block entities");
        check(m3.visibility() == newVis, "vsc26 preserved visibilitySet when null");

        // 7. Provider returning null declines veto without incrementing error counter.
        nextMeta.set(null);
        Fake26RebuildTask t4 = new Fake26RebuildTask(sec);
        check(!del.vetoSectionCompile(t4), "vsc26 null metadata declines veto");
        check(!t4.isCompleted.get(), "vsc26 declined task stays incomplete");
        checkEq(0L, del.errorPassThroughCount(), "vsc26 null metadata is not an error");

        // 8. UNCOMPILED section at Long.MIN_VALUE node (-2097152, 0, 0) with explicit metadata gets open VisibilitySet.
        long minNode = VesselSectionCompileDelegate.packSectionNode(-2097152, 0, 0);
        checkEq(Long.MIN_VALUE, minNode, "vsc26 packSectionNode matches Long.MIN_VALUE");
        Fake26RenderSection uncompSec = new Fake26RenderSection(disp, minNode);
        nextMeta.set(VesselSectionCompileDelegate.SectionMetadata.of(
                Collections.singletonList("chest-initial"), null));
        Fake26RebuildTask t5 = new Fake26RebuildTask(uncompSec);
        check(del.vetoSectionCompile(t5), "vsc26 Long.MIN_VALUE section accepted");
        checkEq(-2097152, lastCoords[0], "vsc26 min sx=-2097152");
        checkEq(0, lastCoords[1], "vsc26 min sy=0");
        checkEq(0, lastCoords[2], "vsc26 min sz=0");
        Fake26CompiledSectionMesh m5 = (Fake26CompiledSectionMesh) uncompSec.sectionMesh.get();
        check(m5.visibility().allVisible, "vsc26 UNCOMPILED gets open VisibilitySet");
        checkEq(Collections.singletonList("chest-initial"), m5.getRenderableBlockEntities(),
                "vsc26 UNCOMPILED stores supplied block entities");
    }

    private static void testSectionCompileDelegate121ObfuscatedCompiledSection() {
        ClassLoader cl = VesselChunkRenderDriverTest.class.getClassLoader();
        SymbolTable sym21 = buildFake21SymbolTable(true);
        final int[] coords = new int[3];
        AtomicReference<VesselSectionCompileDelegate.SectionMetadata> metaRef =
                new AtomicReference<VesselSectionCompileDelegate.SectionMetadata>(
                        VesselSectionCompileDelegate.SectionMetadata.preserveExisting());
        VesselSectionCompileDelegate del = VesselSectionCompileDelegate.bind(
                sym21,
                cl,
                null,
                (sx, sy, sz) -> {
                    coords[0] = sx;
                    coords[1] = sy;
                    coords[2] = sz;
                    return true;
                },
                (task, section, sx, sy, sz, existing) -> metaRef.get(),
                new HostDiagRing());
        check(del.isBound(), "vsc21 bound");
        checkEq(VesselSectionCompileDelegate.Layout.COMPILED_SECTION, del.layout(), "vsc21 layout");

        Fake21RenderSection sec = new Fake21RenderSection(-2, -1, 3);
        Fake21Compiled prev = new Fake21Compiled();
        prev.hb.add("solid");
        prev.be.add("chest-21");
        prev.be.add("sign-21");
        Fake21Vis customVis = new Fake21Vis("vis-21");
        prev.vs = customVis;
        sec.c.set(prev);
        sec.dirty = false;
        sec.ic.set(4);

        Fake21RebuildTask task = new Fake21RebuildTask(sec, new Object());
        check(del.vetoSectionCompile(task), "vsc21 rebuild accepted");
        checkEq(-2, coords[0], "vsc21 sx=-2");
        checkEq(-1, coords[1], "vsc21 sy=-1");
        checkEq(3, coords[2], "vsc21 sz=3");
        Fake21Compiled next = sec.c.get();
        check(next != prev, "vsc21 installed fresh CompiledSection");
        checkEq(0, next.hb.size(), "vsc21 installed has 0 terrain layers");
        checkEq(Arrays.asList("chest-21", "sign-21"), next.be, "vsc21 preserved block entities");
        check(next.vs == customVis, "vsc21 preserved visibilitySet");
        checkEq(0, sec.ic.get(), "vsc21 reset initialCompilationCancelCount");
        checkEq(1, sec.d.lr.recentlyCompiled.size(), "vsc21 notified LevelRenderer");
        check(sec.d.lr.recentlyCompiled.get(0) == sec, "vsc21 notified exact RenderSection");
        check(task.r == null, "vsc21 cleared RebuildTask.region after install");

        // Clean EMPTY anonymous subclass gets fresh open VisibilitySet, plus global block entities updated.
        sec.c.set(Fake21Compiled.E);
        sec.dirty = false;
        metaRef.set(VesselSectionCompileDelegate.SectionMetadata.of(
                null, null, Collections.singletonList("beacon-21")));
        Fake21RebuildTask taskEmpty = new Fake21RebuildTask(sec, new Object());
        check(del.vetoSectionCompile(taskEmpty), "vsc21 clean EMPTY rebuild accepted");
        Fake21Compiled fromEmpty = sec.c.get();
        check(fromEmpty.vs.allVisible, "vsc21 EMPTY gets fresh open VisibilitySet");
        checkEq(Collections.singletonList("beacon-21"), sec.globalBe,
                "vsc21 updated globalBlockEntities");

        // Resort passes through.
        check(!del.vetoSectionCompile(new Fake21ResortTask()), "vsc21 resort passes through");
        checkEq(1L, del.resortPassThroughCount(), "vsc21 resort count=1");

        // Notification throw rolls back via CAS, restores cancel count, and keeps region intact.
        Fake21Compiled beforeThrow = sec.c.get();
        sec.ic.set(3);
        Object retainedRegion = new Object();
        Fake21RebuildTask taskThrow = new Fake21RebuildTask(sec, retainedRegion);
        sec.d.lr.throwOnNotify = true;
        metaRef.set(VesselSectionCompileDelegate.SectionMetadata.preserveExisting());
        check(!del.vetoSectionCompile(taskThrow), "vsc21 notify throw fails open");
        check(sec.c.get() == beforeThrow, "vsc21 notify throw rolled back compiled ref");
        checkEq(3, sec.ic.get(), "vsc21 notify throw restored cancel count");
        check(taskThrow.r == retainedRegion, "vsc21 notify throw keeps region intact");
        checkEq(1L, del.errorPassThroughCount(), "vsc21 error count=1");
        sec.d.lr.throwOnNotify = false;
    }

    private static void testSectionCompileDelegateExceptionsCustomHandlerCloseAndCounters() {
        ClassLoader cl = VesselChunkRenderDriverTest.class.getClassLoader();
        HostDiagRing diag = new HostDiagRing();
        SymbolTable sym26 = buildFake26SymbolTable(true, true, true, true);
        AtomicBoolean failCollect = new AtomicBoolean(false);
        AtomicReference<Object> badVis = new AtomicReference<Object>(null);

        VesselSectionCompileDelegate del = VesselSectionCompileDelegate.bind(
                sym26,
                cl,
                () -> true,
                (sx, sy, sz) -> true,
                (task, section, sx, sy, sz, existing) -> {
                    if (failCollect.get()) {
                        throw new RuntimeException("boom-collect");
                    }
                    if (badVis.get() != null) {
                        return VesselSectionCompileDelegate.SectionMetadata.of(
                                Collections.emptyList(), badVis.get());
                    }
                    return VesselSectionCompileDelegate.SectionMetadata.of(
                            Collections.emptyList(), null);
                },
                diag);

        Fake26Dispatcher disp = new Fake26Dispatcher();
        Fake26RenderSection sec = new Fake26RenderSection(disp, 0L);
        Fake26SectionMesh initial = sec.sectionMesh.get();

        // 1. Metadata provider throws.
        failCollect.set(true);
        Fake26RebuildTask tCollect = new Fake26RebuildTask(sec);
        check(!del.vetoSectionCompile(tCollect), "vsc err collect fails open");
        check(!tCollect.isCompleted.get(), "vsc err collect leaves isCompleted false");
        check(sec.sectionMesh.get() == initial, "vsc err collect leaves mesh untouched");
        tCollect.isCompleted.set(true);
        failCollect.set(false);

        // 2. Incompatible visibilitySet type.
        badVis.set(new Object());
        Fake26RebuildTask tBadVis = new Fake26RebuildTask(sec);
        check(!del.vetoSectionCompile(tBadVis), "vsc err badVis fails open");
        check(!tBadVis.isCompleted.get(), "vsc err badVis leaves isCompleted false");
        tBadVis.isCompleted.set(true);
        badVis.set(null);

        // 3. Missing renderer fails open before swap.
        Fake26LevelRenderer savedRenderer = disp.renderer;
        disp.renderer = null;
        Fake26RebuildTask tBefore = new Fake26RebuildTask(sec);
        check(!del.vetoSectionCompile(tBefore), "vsc err null renderer fails open");
        check(!tBefore.isCompleted.get(), "vsc err null renderer leaves isCompleted false");
        check(sec.sectionMesh.get() == initial, "vsc err null renderer leaves mesh untouched");
        tBefore.isCompleted.set(true);
        disp.renderer = savedRenderer;

        // 4. addRecentlyCompiledSection throws after CAS -> rolled back to displaced initial, not released.
        disp.renderer.throwOnNotify = true;
        Fake26RebuildTask tAfter = new Fake26RebuildTask(sec);
        check(!del.vetoSectionCompile(tAfter), "vsc err notify fails open");
        check(!tAfter.isCompleted.get(), "vsc err notify leaves isCompleted false");
        check(sec.sectionMesh.get() == initial, "vsc err notify rolled back mesh");
        checkEq(0, sec.releasedMeshes.size(), "vsc err notify did not release prev");
        check(!disp.copyLock.isLocked(), "vsc err notify unlocked copyLock");
        tAfter.isCompleted.set(true);
        disp.renderer.throwOnNotify = false;

        // 5. Release failure -> swap stays committed, isCompleted true, copyLock unlocked, queued.
        Fake26UberBuffer errVb = new Fake26UberBuffer(disp);
        errVb.throwOnRemove = true;
        disp.chunkUberBuffers.put("solid", new Fake26UberBuffers(errVb, null));
        Fake26RebuildTask tRel = new Fake26RebuildTask(sec);
        check(del.vetoSectionCompile(tRel), "vsc release throw keeps committed veto");
        check(tRel.isCompleted.get(), "vsc release throw sets isCompleted true");
        check(sec.sectionMesh.get() != initial, "vsc release throw leaves replacement installed");
        check(!disp.copyLock.isLocked(), "vsc release throw unlocked copyLock");
        checkEq(1, del.pendingReleaseCount(), "vsc release throw queued pending cleanup");
        checkEq(1L, del.releaseFailureCount(), "vsc release throw incremented releaseFailureCount");
        errVb.throwOnRemove = false;
        checkEq(0, del.drainPendingReleases(), "vsc drain releases queued mesh");
        checkEq(0, del.pendingReleaseCount(), "vsc pending count zero after drain");
        checkEq(2, errVb.removeCalls, "vsc retry invoked removeAllocation once more");
        check(Boolean.TRUE.equals(errVb.removedWithLockHeld.get(1)), "vsc retry held copyLock");

        checkEq(1L, del.acceptedCount(), "vsc err accepted=1");
        checkEq(4L, del.passedThroughCount(), "vsc err passed=4");
        checkEq(4L, del.errorPassThroughCount(), "vsc err error=4");
        checkEq(0L, del.resortPassThroughCount(), "vsc err resort=0");
        check(del.lastError() != null, "vsc err lastError recorded");

        // 6. Custom completion handler (works even without mesh class mappings).
        SymbolTable taskOnly26 = buildFake26SymbolTable(false, true);
        List<Object> handled = new ArrayList<Object>();
        AtomicBoolean failHandler = new AtomicBoolean(false);
        Consumer<Object> handler = t -> {
            if (failHandler.get()) {
                throw new IllegalStateException("boom-handler");
            }
            handled.add(t);
        };
        BooleanSupplier alwaysOwned = () -> true;
        VesselSectionCompileDelegate custom = VesselSectionCompileDelegate.bindWithCompletionHandler(
                taskOnly26, cl, alwaysOwned, null, handler, diag);
        check(custom.isBound(), "vsc custom handler bound");

        failHandler.set(true);
        Fake26RebuildTask tFailH = new Fake26RebuildTask(sec);
        check(!custom.vetoSectionCompile(tFailH), "vsc custom throw fails open");
        check(!tFailH.isCompleted.get(), "vsc custom throw leaves isCompleted false");
        checkEq(1L, custom.errorPassThroughCount(), "vsc custom error=1");

        failHandler.set(false);
        Fake26RebuildTask tOkH = new Fake26RebuildTask(sec);
        check(custom.vetoSectionCompile(tOkH), "vsc custom ok accepted");
        check(tOkH.isCompleted.get(), "vsc custom ok sets isCompleted true");
        checkEq(1, handled.size(), "vsc custom handler invoked once");
        check(handled.get(0) == tOkH, "vsc custom handler received exact task");
        checkEq(1L, custom.acceptedCount(), "vsc custom accepted=1");
        checkEq(1L, custom.passedThroughCount(), "vsc custom passed=1");

        // 7. VesselRuntime integration and close/resetForTest lifecycle.
        VesselRuntime.HotLoopGateAdapter prevAdapter = VesselRuntime.hotLoopGate;
        VesselRuntime.setHotLoopGateAdapter(custom);
        try {
            Fake26RebuildTask tRt = new Fake26RebuildTask(sec);
            check(VesselRuntime.vetoSectionCompile(tRt), "vsc runtime accepts owned rebuild");
            check(tRt.isCompleted.get(), "vsc runtime marks isCompleted true");
            check(!VesselRuntime.vetoSectionCompile(new Fake26ResortTask(sec)),
                    "vsc runtime passes through resort");
        } finally {
            VesselRuntime.setHotLoopGateAdapter(prevAdapter);
        }

        custom.close();
        check(custom.isClosed(), "vsc closed flag set");
        Fake26RebuildTask tClosed = new Fake26RebuildTask(sec);
        check(!custom.vetoSectionCompile(tClosed), "vsc closed fails open");
        check(!tClosed.isCompleted.get(), "vsc closed leaves isCompleted false");
        checkEq(5L, custom.acceptedCount() + custom.passedThroughCount(),
                "vsc custom accepted+passed equals total calls");
        checkEq(2L, custom.acceptedCount(), "vsc custom accepted=2 before reset");
        checkEq(3L, custom.passedThroughCount(), "vsc custom passed=3 before reset");
        checkEq(1L, custom.resortPassThroughCount(), "vsc custom resort=1 before reset");
        checkEq(1L, custom.errorPassThroughCount(), "vsc custom error=1 before reset");

        custom.resetForTest();
        check(!custom.isClosed(), "vsc reset clears closed flag");
        check(custom.lastError() == null, "vsc reset clears lastError");
        checkEq(0L, custom.acceptedCount(), "vsc reset accepted=0");
        checkEq(0L, custom.passedThroughCount(), "vsc reset passed=0");
        checkEq(0L, custom.resortPassThroughCount(), "vsc reset resort=0");
        checkEq(0L, custom.errorPassThroughCount(), "vsc reset error=0");
        checkEq(0L, custom.releaseFailureCount(), "vsc reset releaseFailure=0");
        checkEq(0, custom.pendingReleaseCount(), "vsc reset pendingRelease=0");
        Fake26RebuildTask tAfterReset = new Fake26RebuildTask(sec);
        check(custom.vetoSectionCompile(tAfterReset), "vsc accepts again after reset");
        check(tAfterReset.isCompleted.get(), "vsc marks isCompleted after reset");
    }

    private static void testSectionCompileDelegateRequiresFreshBlockEntitiesWhenDirtyOrUncompiled() {
        ClassLoader cl = VesselChunkRenderDriverTest.class.getClassLoader();
        HostDiagRing diag = new HostDiagRing();

        // 26.1.2 four-argument bind (no metadata provider).
        SymbolTable sym26 = buildFake26SymbolTable(true, true, true, true);
        VesselSectionCompileDelegate del26NoMeta = VesselSectionCompileDelegate.bind(
                sym26, cl, (sx, sy, sz) -> true, diag);
        check(del26NoMeta.isBound(), "vsc fresh26 4-arg bound");

        Fake26Dispatcher disp = new Fake26Dispatcher();
        Fake26RenderSection sec26 = new Fake26RenderSection(disp, 0L);

        // UNCOMPILED + dirty=true (first async rebuild of a section with a chest) -> must decline.
        Fake26RebuildTask tUncomp = new Fake26RebuildTask(sec26);
        check(!del26NoMeta.vetoSectionCompile(tUncomp), "vsc fresh26 UNCOMPILED declines without metadata");
        check(!tUncomp.isCompleted.get(), "vsc fresh26 UNCOMPILED stays incomplete");
        check(sec26.sectionMesh.get() == Fake26CompiledSectionMesh.UNCOMPILED,
                "vsc fresh26 UNCOMPILED mesh untouched");
        tUncomp.isCompleted.set(true);

        // UNCOMPILED + dirty=false -> still must decline.
        sec26.dirty = false;
        Fake26RebuildTask tCleanUncomp = new Fake26RebuildTask(sec26);
        check(!del26NoMeta.vetoSectionCompile(tCleanUncomp),
                "vsc fresh26 clean UNCOMPILED still declines without metadata");
        tCleanUncomp.isCompleted.set(true);

        // EMPTY + dirty=true -> must decline.
        sec26.sectionMesh.set(Fake26CompiledSectionMesh.EMPTY);
        sec26.dirty = true;
        Fake26RebuildTask tDirtyEmpty = new Fake26RebuildTask(sec26);
        check(!del26NoMeta.vetoSectionCompile(tDirtyEmpty),
                "vsc fresh26 dirty EMPTY declines without metadata");
        tDirtyEmpty.isCompleted.set(true);

        // Previously compiled mesh + dirty=true (sign added) -> must decline.
        Fake26Results r0 = new Fake26Results();
        r0.blockEntities.add("chest-0");
        Fake26CompiledSectionMesh m0 = new Fake26CompiledSectionMesh(new Fake26Pov(), r0);
        sec26.sectionMesh.set(m0);
        sec26.dirty = true;
        Fake26RebuildTask tDirtyComp = new Fake26RebuildTask(sec26);
        check(!del26NoMeta.vetoSectionCompile(tDirtyComp),
                "vsc fresh26 dirty compiled declines without metadata");
        check(sec26.sectionMesh.get() == m0, "vsc fresh26 dirty compiled mesh untouched");
        checkEq(0L, del26NoMeta.errorPassThroughCount(), "vsc fresh26 declines are not errors");
        tDirtyComp.isCompleted.set(true);

        // Previously compiled mesh + dirty=false -> allowed and preserves chest-0.
        sec26.dirty = false;
        Fake26RebuildTask tClean = new Fake26RebuildTask(sec26);
        check(del26NoMeta.vetoSectionCompile(tClean), "vsc fresh26 clean compiled accepted");
        check(tClean.isCompleted.get(), "vsc fresh26 clean compiled marks completed");
        checkEq(Collections.singletonList("chest-0"), sec26.sectionMesh.get().getRenderableBlockEntities(),
                "vsc fresh26 clean compiled preserved chest-0");

        // 26.1.2 provider returning preserveExisting() on dirty/uncompiled declines; flipping dirty during collect declines.
        AtomicReference<VesselSectionCompileDelegate.SectionMetadata> meta26 =
                new AtomicReference<VesselSectionCompileDelegate.SectionMetadata>(
                        VesselSectionCompileDelegate.SectionMetadata.preserveExisting());
        AtomicBoolean dirtyDuringCollect = new AtomicBoolean(false);
        VesselSectionCompileDelegate del26Meta = VesselSectionCompileDelegate.bind(
                sym26,
                cl,
                null,
                (sx, sy, sz) -> true,
                (task, section, sx, sy, sz, existing) -> {
                    if (dirtyDuringCollect.get()) {
                        ((Fake26RenderSection) section).dirty = true;
                    }
                    return meta26.get();
                },
                diag);

        sec26.dirty = true;
        meta26.set(VesselSectionCompileDelegate.SectionMetadata.preserveExisting());
        Fake26RebuildTask tm1 = new Fake26RebuildTask(sec26);
        check(!del26Meta.vetoSectionCompile(tm1),
                "vsc fresh26 provider preserveExisting declines when dirty");
        tm1.isCompleted.set(true);
        meta26.set(VesselSectionCompileDelegate.SectionMetadata.of(null, new Fake26VisibilitySet("v")));
        Fake26RebuildTask tm2 = new Fake26RebuildTask(sec26);
        check(!del26Meta.vetoSectionCompile(tm2),
                "vsc fresh26 provider null BE list declines when dirty");
        tm2.isCompleted.set(true);

        // Clean on entry, dirtied during collect before commit -> must decline.
        sec26.dirty = false;
        dirtyDuringCollect.set(true);
        meta26.set(VesselSectionCompileDelegate.SectionMetadata.preserveExisting());
        Fake26SectionMesh beforeFlip = sec26.sectionMesh.get();
        Fake26RebuildTask tm3 = new Fake26RebuildTask(sec26);
        check(!del26Meta.vetoSectionCompile(tm3),
                "vsc fresh26 dirtied during collect declines");
        check(sec26.sectionMesh.get() == beforeFlip, "vsc fresh26 dirtied during collect untouched");
        tm3.isCompleted.set(true);
        dirtyDuringCollect.set(false);
        checkEq(0L, del26Meta.errorPassThroughCount(), "vsc fresh26 provider declines are not errors");

        // Clean compiled mesh with null renderableBlockEntities fails open as error (never silent empty).
        Fake26CompiledSectionMesh badMesh = new Fake26CompiledSectionMesh(new Fake26Pov(), new Fake26Results());
        badMesh.returnNullBlockEntities = true;
        sec26.sectionMesh.set(badMesh);
        sec26.dirty = false;
        check(!del26Meta.vetoSectionCompile(new Fake26RebuildTask(sec26)),
                "vsc fresh26 null existing BE list fails open");
        checkEq(1L, del26Meta.errorPassThroughCount(), "vsc fresh26 null existing BE list counts as error");

        // 1.21.1 four-argument bind (no metadata provider).
        SymbolTable sym21 = buildFake21SymbolTable(true);
        VesselSectionCompileDelegate del21NoMeta = VesselSectionCompileDelegate.bind(
                sym21, cl, (sx, sy, sz) -> true, diag);
        check(del21NoMeta.isBound(), "vsc fresh21 4-arg bound");

        Fake21RenderSection sec21 = new Fake21RenderSection(0, 0, 0);
        Object reg = new Object();
        Fake21RebuildTask t21u = new Fake21RebuildTask(sec21, reg);
        check(!del21NoMeta.vetoSectionCompile(t21u), "vsc fresh21 UNCOMPILED declines without metadata");
        check(sec21.c.get() == Fake21Compiled.U, "vsc fresh21 UNCOMPILED untouched");
        check(t21u.r == reg, "vsc fresh21 UNCOMPILED keeps region");

        sec21.dirty = false;
        check(!del21NoMeta.vetoSectionCompile(new Fake21RebuildTask(sec21, reg)),
                "vsc fresh21 clean UNCOMPILED still declines without metadata");

        Fake21Compiled c0 = new Fake21Compiled();
        c0.be.add("chest-21");
        sec21.c.set(c0);
        sec21.dirty = true;
        check(!del21NoMeta.vetoSectionCompile(new Fake21RebuildTask(sec21, reg)),
                "vsc fresh21 dirty compiled declines without metadata");
        check(sec21.c.get() == c0, "vsc fresh21 dirty compiled untouched");

        sec21.c.set(Fake21Compiled.E);
        sec21.dirty = true;
        check(!del21NoMeta.vetoSectionCompile(new Fake21RebuildTask(sec21, reg)),
                "vsc fresh21 dirty EMPTY declines without metadata");
        checkEq(0L, del21NoMeta.errorPassThroughCount(), "vsc fresh21 declines are not errors");

        // 1.21.1 without isDirty mapping -> conservatively treats section as dirty.
        SymbolTable sym21NoDirty = buildFake21SymbolTable(true, true, false);
        AtomicReference<VesselSectionCompileDelegate.SectionMetadata> meta21 =
                new AtomicReference<VesselSectionCompileDelegate.SectionMetadata>(
                        VesselSectionCompileDelegate.SectionMetadata.preserveExisting());
        VesselSectionCompileDelegate del21NoDirty = VesselSectionCompileDelegate.bind(
                sym21NoDirty,
                cl,
                null,
                (sx, sy, sz) -> true,
                (task, section, sx, sy, sz, existing) -> meta21.get(),
                diag);
        check(del21NoDirty.isBound(), "vsc fresh21 without isDirty still binds");
        sec21.c.set(c0);
        sec21.dirty = false;
        Fake21RebuildTask t21NoDirty = new Fake21RebuildTask(sec21, reg);
        check(!del21NoDirty.vetoSectionCompile(t21NoDirty),
                "vsc fresh21 unmapped isDirty declines preserveExisting");
        sec21.d.ql.add(t21NoDirty);
        t21NoDirty.b.set(true);
        meta21.set(VesselSectionCompileDelegate.SectionMetadata.of(
                Collections.singletonList("sign-21"), null));
        check(del21NoDirty.vetoSectionCompile(new Fake21RebuildTask(sec21, reg)),
                "vsc fresh21 unmapped isDirty accepts explicit fresh metadata");
        checkEq(Collections.singletonList("sign-21"), sec21.c.get().be,
                "vsc fresh21 unmapped isDirty installed explicit sign-21");
    }

    private static void testSectionCompileDelegateCompetingInstallAndRollbackSafety() {
        ClassLoader cl = VesselChunkRenderDriverTest.class.getClassLoader();
        HostDiagRing diag = new HostDiagRing();

        // 26.1.2: pause rebuild A inside collect after reading M0; thread B installs M1 (with sign) and closes M0.
        SymbolTable sym26 = buildFake26SymbolTable(true, true, true, true);
        Fake26Dispatcher disp = new Fake26Dispatcher();
        Fake26UberBuffer vb = new Fake26UberBuffer(disp);
        disp.chunkUberBuffers.put("solid", new Fake26UberBuffers(vb, null));
        Fake26RenderSection sec26 = new Fake26RenderSection(disp, VesselSectionCompileDelegate.packSectionNode(1, 2, 3));

        Fake26Results r0 = new Fake26Results();
        r0.blockEntities.add("chest-0");
        Fake26CompiledSectionMesh m0 = new Fake26CompiledSectionMesh(new Fake26Pov(), r0);
        m0.lockSource = disp;
        sec26.sectionMesh.set(m0);
        sec26.dirty = false;

        Fake26Results r1 = new Fake26Results();
        r1.blockEntities.add("chest-0");
        r1.blockEntities.add("sign-1");
        Fake26CompiledSectionMesh m1 = new Fake26CompiledSectionMesh(new Fake26Pov(), r1);
        m1.lockSource = disp;

        CountDownLatch enteredCollect = new CountDownLatch(1);
        CountDownLatch allowResume = new CountDownLatch(1);
        VesselSectionCompileDelegate del26Race = VesselSectionCompileDelegate.bind(
                sym26,
                cl,
                null,
                (sx, sy, sz) -> true,
                (task, section, sx, sy, sz, existing) -> {
                    enteredCollect.countDown();
                    try {
                        allowResume.await(5L, TimeUnit.SECONDS);
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                        throw new RuntimeException(e);
                    }
                    return VesselSectionCompileDelegate.SectionMetadata.preserveExisting();
                },
                diag);

        Fake26RebuildTask taskA = new Fake26RebuildTask(sec26);
        AtomicBoolean resultA = new AtomicBoolean(true);
        AtomicReference<Throwable> errA = new AtomicReference<Throwable>();
        Thread threadA = new Thread(() -> {
            try {
                resultA.set(del26Race.vetoSectionCompile(taskA));
            } catch (Throwable t) {
                errA.set(t);
            }
        });
        threadA.start();
        try {
            check(enteredCollect.await(5L, TimeUnit.SECONDS), "vsc race26 A entered collect");
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new RuntimeException(e);
        }
        // Competing writer installs M1 and releases M0.
        sec26.sectionMesh.set(m1);
        disp.copyLock.lock();
        try {
            m0.close();
            vb.removeAllocation(m0);
        } finally {
            disp.copyLock.unlock();
        }
        allowResume.countDown();
        try {
            threadA.join(5000L);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new RuntimeException(e);
        }
        check(errA.get() == null, "vsc race26 A threw no exception");
        check(!resultA.get(), "vsc race26 A declined after M0->M1 swap");
        check(!taskA.isCompleted.get(), "vsc race26 A stays incomplete");
        check(sec26.sectionMesh.get() == m1, "vsc race26 M1 remains installed");
        checkEq(1, m0.closeCalls, "vsc race26 M0 not double-closed");
        checkEq(0, m1.closeCalls, "vsc race26 M1 not closed");
        checkEq(0, disp.renderer.recentlyCompiled.size(), "vsc race26 no notification on mismatch");
        checkEq(0L, del26Race.errorPassThroughCount(), "vsc race26 mismatch is not an error");

        // 26.1.2: swap right before atomic CAS (after collect and build, inside commitLock/copyLock).
        VesselSectionCompileDelegate del26 = VesselSectionCompileDelegate.bind(
                sym26, cl, (sx, sy, sz) -> true, diag);
        Fake26CompiledSectionMesh m2 = new Fake26CompiledSectionMesh(new Fake26Pov(), new Fake26Results());
        m2.lockSource = disp;
        sec26.sectionMesh.set(m1);
        sec26.dirty = false;
        sec26.isDirtyCalls = 0;
        sec26.onIsDirty = () -> {
            if (sec26.isDirtyCalls == 2) {
                sec26.sectionMesh.set(m2);
            }
        };
        Fake26RebuildTask taskPreCas = new Fake26RebuildTask(sec26);
        check(!del26.vetoSectionCompile(taskPreCas), "vsc race26 pre-CAS swap declines");
        check(sec26.sectionMesh.get() == m2, "vsc race26 pre-CAS M2 remains installed");
        check(!taskPreCas.isCompleted.get(), "vsc race26 pre-CAS stays incomplete");
        checkEq(0, m1.closeCalls, "vsc race26 pre-CAS M1 not released");
        checkEq(0, disp.renderer.recentlyCompiled.size(), "vsc race26 pre-CAS no notification");
        taskPreCas.isCompleted.set(true);
        sec26.onIsDirty = null;

        // 26.1.2: concurrent swap R -> M3 inside addRecentlyCompiledSection followed by throw.
        // Rollback CAS(R, M2) must fail, leaving M3 installed, while M2 (actual displaced mesh) is released.
        Fake26CompiledSectionMesh m3 = new Fake26CompiledSectionMesh(new Fake26Pov(), new Fake26Results());
        m3.lockSource = disp;
        sec26.sectionMesh.set(m2);
        sec26.dirty = false;
        int vbCallsBefore = vb.removeCalls;
        disp.renderer.onNotify = s -> s.sectionMesh.set(m3);
        disp.renderer.throwOnNotify = true;
        Fake26RebuildTask taskPostSwap = new Fake26RebuildTask(sec26);
        check(!del26.vetoSectionCompile(taskPostSwap), "vsc race26 post-swap throw fails open");
        check(sec26.sectionMesh.get() == m3, "vsc race26 M3 kept (not rolled back to M2)");
        checkEq(1, m2.closeCalls, "vsc race26 displaced M2 closed after failed rollback");
        check(vb.removeCalls > vbCallsBefore && vb.removedMeshes.contains(m2),
                "vsc race26 displaced M2 allocation removed after failed rollback");
        checkEq(0, m3.closeCalls, "vsc race26 winning M3 not closed");
        check(!disp.copyLock.isLocked(), "vsc race26 copyLock unlocked");
        disp.renderer.onNotify = null;
        disp.renderer.throwOnNotify = false;

        // 26.1.2: post-CAS sectionNode change (UNCOMPILED ABA guard) rolls back to UNCOMPILED without notifying.
        Fake26RenderSection secAba = new Fake26RenderSection(disp, 10L);
        VesselSectionCompileDelegate del26Fresh = VesselSectionCompileDelegate.bind(
                sym26,
                cl,
                null,
                (sx, sy, sz) -> true,
                (task, section, sx, sy, sz, existing) ->
                        VesselSectionCompileDelegate.SectionMetadata.of(Collections.emptyList(), null),
                diag);
        int notifiesBeforeAba = disp.renderer.recentlyCompiled.size();
        secAba.onGetSectionNode = () -> {
            // 1: initial read, 2: pre-CAS guard, 3: post-CAS guard.
            if (secAba.getSectionNodeCalls == 3) {
                secAba.sectionNode = 20L;
            }
        };
        check(!del26Fresh.vetoSectionCompile(new Fake26RebuildTask(secAba)),
                "vsc race26 post-CAS sectionNode relocation declines");
        check(secAba.sectionMesh.get() == Fake26CompiledSectionMesh.UNCOMPILED,
                "vsc race26 post-CAS relocation restored UNCOMPILED");
        checkEq(notifiesBeforeAba, disp.renderer.recentlyCompiled.size(),
                "vsc race26 post-CAS relocation did not notify");
        secAba.onGetSectionNode = null;

        // 1.21.1: competing swap during collect and pre-CAS declines without overwriting M1.
        SymbolTable sym21 = buildFake21SymbolTable(true);
        Fake21RenderSection sec21 = new Fake21RenderSection(0, 0, 0);
        Fake21Compiled c0 = new Fake21Compiled();
        c0.be.add("chest-0");
        Fake21Compiled c1 = new Fake21Compiled();
        c1.be.add("chest-0");
        c1.be.add("sign-1");
        sec21.c.set(c0);
        sec21.dirty = false;
        VesselSectionCompileDelegate del21Race = VesselSectionCompileDelegate.bind(
                sym21,
                cl,
                null,
                (sx, sy, sz) -> true,
                (task, section, sx, sy, sz, existing) -> {
                    ((Fake21RenderSection) section).c.set(c1);
                    return VesselSectionCompileDelegate.SectionMetadata.preserveExisting();
                },
                diag);
        Object reg21 = new Object();
        Fake21RebuildTask t21Race = new Fake21RebuildTask(sec21, reg21);
        check(!del21Race.vetoSectionCompile(t21Race), "vsc race21 collect swap declines");
        check(sec21.c.get() == c1, "vsc race21 C1 remains installed");
        check(t21Race.r == reg21, "vsc race21 region intact on decline");
        checkEq(0L, del21Race.errorPassThroughCount(), "vsc race21 mismatch is not an error");

        // 1.21.1: post-swap throw after concurrent R -> C2 must leave C2 installed (never restore stale C1).
        Fake21Compiled c2 = new Fake21Compiled();
        sec21.c.set(c1);
        sec21.dirty = false;
        sec21.ic.set(5);
        VesselSectionCompileDelegate del21 = VesselSectionCompileDelegate.bind(
                sym21,
                cl,
                null,
                (sx, sy, sz) -> true,
                (task, section, sx, sy, sz, existing) ->
                        VesselSectionCompileDelegate.SectionMetadata.of(
                                Collections.emptyList(), null, Collections.singletonList("beacon")),
                diag);
        sec21.onGlobalBe = () -> sec21.c.set(c2);
        sec21.throwOnGlobalBe = true;
        check(!del21.vetoSectionCompile(new Fake21RebuildTask(sec21, reg21)),
                "vsc race21 updateGlobalBlockEntities throw fails open");
        check(sec21.c.get() == c2, "vsc race21 C2 kept (not rolled back to stale C1)");
        checkEq(0, sec21.ic.get(), "vsc race21 cancel count not reverted when C2 won");
        sec21.onGlobalBe = null;
        sec21.throwOnGlobalBe = false;

        // 1.21.1: section relocated during collect (in-place MutableBlockPos) with same UNCOMPILED sentinel declines.
        Fake21RenderSection secReloc = new Fake21RenderSection(0, 0, 0);
        secReloc.ic.set(3);
        int notifiesBeforeReloc = secReloc.d.lr.recentlyCompiled.size();
        VesselSectionCompileDelegate del21RelocCollect = VesselSectionCompileDelegate.bind(
                sym21,
                cl,
                null,
                (sx, sy, sz) -> true,
                (task, section, sx, sy, sz, existing) -> {
                    ((Fake21RenderSection) section).origin.set(3 << 4, 0, 0);
                    return VesselSectionCompileDelegate.SectionMetadata.of(
                            Collections.singletonList("chest-A"), null, Collections.singletonList("beacon-A"));
                },
                diag);
        Fake21RebuildTask tRelocCollect = new Fake21RebuildTask(secReloc, reg21);
        check(!del21RelocCollect.vetoSectionCompile(tRelocCollect),
                "vsc race21 relocation during collect declines");
        check(secReloc.c.get() == Fake21Compiled.U,
                "vsc race21 relocation during collect leaves UNCOMPILED intact");
        check(secReloc.globalBe == null, "vsc race21 relocation during collect skips globalBe update");
        checkEq(3, secReloc.ic.get(), "vsc race21 relocation during collect keeps cancel count");
        checkEq(notifiesBeforeReloc, secReloc.d.lr.recentlyCompiled.size(),
                "vsc race21 relocation during collect does not notify");
        check(tRelocCollect.r == reg21, "vsc race21 relocation during collect keeps region intact");
        checkEq(0L, del21RelocCollect.errorPassThroughCount(),
                "vsc race21 relocation during collect is not an error");

        // 1.21.1: post-CAS relocation while replacement is still installed rolls back to UNCOMPILED.
        Fake21RenderSection secPostCas = new Fake21RenderSection(1, 0, 0);
        secPostCas.ic.set(4);
        final boolean[] sawReplacementInstalled = new boolean[1];
        secPostCas.onGetOrigin = () -> {
            // 1: initial read, 2: pre-CAS guard, 3: post-CAS guard.
            if (secPostCas.getOriginCalls == 3) {
                sawReplacementInstalled[0] = secPostCas.c.get() != Fake21Compiled.U;
                secPostCas.origin.set(5 << 4, 0, 0);
            }
        };
        VesselSectionCompileDelegate del21Fresh = VesselSectionCompileDelegate.bind(
                sym21,
                cl,
                null,
                (sx, sy, sz) -> true,
                (task, section, sx, sy, sz, existing) ->
                        VesselSectionCompileDelegate.SectionMetadata.of(
                                Collections.singletonList("chest-A"), null, Collections.singletonList("beacon-A")),
                diag);
        Fake21RebuildTask tPostCas = new Fake21RebuildTask(secPostCas, reg21);
        check(!del21Fresh.vetoSectionCompile(tPostCas),
                "vsc race21 post-CAS relocation declines");
        check(sawReplacementInstalled[0],
                "vsc race21 post-CAS test observed replacement installed before rollback");
        check(secPostCas.c.get() == Fake21Compiled.U,
                "vsc race21 post-CAS relocation rolled back to UNCOMPILED");
        check(secPostCas.globalBe == null, "vsc race21 post-CAS relocation skips globalBe update");
        checkEq(4, secPostCas.ic.get(), "vsc race21 post-CAS relocation keeps cancel count");
        checkEq(0, secPostCas.d.lr.recentlyCompiled.size(),
                "vsc race21 post-CAS relocation does not notify");
        check(tPostCas.r == reg21, "vsc race21 post-CAS relocation keeps region intact");
        checkEq(0L, del21Fresh.errorPassThroughCount(),
                "vsc race21 post-CAS relocation is not an error");
        secPostCas.onGetOrigin = null;

        // 1.21.1: post-CAS relocation after concurrent winner replaces slot keeps the winner intact.
        Fake21RenderSection secPostCasWinner = new Fake21RenderSection(2, 0, 0);
        Fake21Compiled cWinner = new Fake21Compiled();
        cWinner.be.add("chest-B");
        secPostCasWinner.onGetOrigin = () -> {
            if (secPostCasWinner.getOriginCalls == 3) {
                secPostCasWinner.origin.set(6 << 4, 0, 0);
                secPostCasWinner.c.set(cWinner);
            }
        };
        Fake21RebuildTask tPostCasWinner = new Fake21RebuildTask(secPostCasWinner, reg21);
        check(!del21Fresh.vetoSectionCompile(tPostCasWinner),
                "vsc race21 post-CAS relocation with winner declines");
        check(secPostCasWinner.c.get() == cWinner,
                "vsc race21 post-CAS rollback does not clobber concurrent winner");
        check(secPostCasWinner.globalBe == null,
                "vsc race21 post-CAS relocation with winner skips globalBe update");
        checkEq(0, secPostCasWinner.d.lr.recentlyCompiled.size(),
                "vsc race21 post-CAS relocation with winner does not notify");
        secPostCasWinner.onGetOrigin = null;

        // 1.21.1: post-CAS origin getter returning null fails closed and rolls back.
        Fake21RenderSection secNullOrigin = new Fake21RenderSection(3, 0, 0);
        secNullOrigin.onGetOrigin = () -> {
            if (secNullOrigin.getOriginCalls == 3) {
                secNullOrigin.origin = null;
            }
        };
        check(!del21Fresh.vetoSectionCompile(new Fake21RebuildTask(secNullOrigin, reg21)),
                "vsc race21 post-CAS null origin fails closed");
        check(secNullOrigin.c.get() == Fake21Compiled.U,
                "vsc race21 post-CAS null origin restored UNCOMPILED");
        checkEq(0, secNullOrigin.d.lr.recentlyCompiled.size(),
                "vsc race21 post-CAS null origin does not notify");
        secNullOrigin.onGetOrigin = null;

        // 1.21.1: global owningPredicate (no sectionOwnership/metadataProvider) still guards origin relocation.
        VesselSectionCompileDelegate del21Global = VesselSectionCompileDelegate.bind(
                sym21, cl, () -> true, null, null, diag);
        Fake21RenderSection secGlobal = new Fake21RenderSection(4, 0, 0);
        Fake21Compiled cClean = new Fake21Compiled();
        secGlobal.c.set(cClean);
        secGlobal.dirty = false;
        secGlobal.onGetOrigin = () -> {
            if (secGlobal.getOriginCalls == 3) {
                secGlobal.origin.set(7 << 4, 0, 0);
            }
        };
        check(!del21Global.vetoSectionCompile(new Fake21RebuildTask(secGlobal, reg21)),
                "vsc race21 global-predicate post-CAS relocation declines");
        check(secGlobal.c.get() == cClean,
                "vsc race21 global-predicate post-CAS relocation restored prior compiled section");
        secGlobal.onGetOrigin = null;
    }

    private static void testSectionCompileDelegateReleaseFailurePerAllocationRetryAndCommit() {
        ClassLoader cl = VesselChunkRenderDriverTest.class.getClassLoader();
        HostDiagRing diag = new HostDiagRing();
        SymbolTable sym26 = buildFake26SymbolTable(true, true, true, true);
        VesselSectionCompileDelegate del = VesselSectionCompileDelegate.bind(
                sym26,
                cl,
                null,
                (sx, sy, sz) -> true,
                (task, section, sx, sy, sz, existing) ->
                        VesselSectionCompileDelegate.SectionMetadata.of(Collections.emptyList(), null),
                diag);
        check(del.isBound(), "vsc rel26 bound with uber buffers");

        Fake26Dispatcher disp = new Fake26Dispatcher();
        Fake26UberBuffer vbSolid = new Fake26UberBuffer(disp);
        Fake26UberBuffer ibSolid = new Fake26UberBuffer(disp);
        Fake26UberBuffer vbCutout = new Fake26UberBuffer(disp);
        disp.chunkUberBuffers.put("solid", new Fake26UberBuffers(vbSolid, ibSolid));
        disp.chunkUberBuffers.put("cutout", new Fake26UberBuffers(vbCutout, null));

        Fake26RenderSection sec = new Fake26RenderSection(disp, 0L);
        Fake26Results gpuRes = new Fake26Results();
        gpuRes.renderedLayers.add("solid");
        gpuRes.renderedLayers.add("cutout");
        Fake26CompiledSectionMesh gpuMesh = new Fake26CompiledSectionMesh(new Fake26Pov(), gpuRes);
        gpuMesh.lockSource = disp;
        gpuMesh.throwOnClose = true;
        vbSolid.throwOnRemove = true;
        sec.sectionMesh.set(gpuMesh);

        // 1. vbSolid.removeAllocation() throws; ibSolid and vbCutout succeed immediately.
        //    close() must stay deferred until every buffer removal succeeds.
        Fake26RebuildTask t1 = new Fake26RebuildTask(sec);
        check(del.vetoSectionCompile(t1), "vsc rel26 returns true on committed swap despite release error");
        check(t1.isCompleted.get(), "vsc rel26 marks isCompleted true");
        Fake26SectionMesh replacement = sec.sectionMesh.get();
        check(replacement != gpuMesh && replacement instanceof Fake26CompiledSectionMesh,
                "vsc rel26 keeps replacement installed (never restores partially closed mesh)");
        check(!disp.copyLock.isLocked(), "vsc rel26 copyLock unlocked");
        checkEq(1, del.pendingReleaseCount(), "vsc rel26 tracks 1 pending mesh");
        checkEq(1L, del.releaseFailureCount(), "vsc rel26 recorded vbSolid failure only while close stays deferred");
        checkEq(0L, del.errorPassThroughCount(), "vsc rel26 release failure does not inflate errorPassThrough");
        checkEq(1L, del.acceptedCount(), "vsc rel26 accepted=1");
        checkEq(0L, del.passedThroughCount(), "vsc rel26 passed=0");
        checkEq(0, gpuMesh.closeCalls, "vsc rel26 close deferred while vbSolid removal is pending");
        check(!gpuMesh.closed, "vsc rel26 gpuMesh remains open while vbSolid removal is pending");
        checkEq(1, vbSolid.removeCalls, "vsc rel26 vbSolid attempted once");
        checkEq(1, ibSolid.removeCalls, "vsc rel26 ibSolid freed despite vbSolid failure");
        checkEq(1, vbCutout.removeCalls, "vsc rel26 vbCutout freed despite vbSolid failure");
        check(ibSolid.removedMeshes.contains(gpuMesh), "vsc rel26 ibSolid removed gpuMesh");
        check(vbCutout.removedMeshes.contains(gpuMesh), "vsc rel26 vbCutout removed gpuMesh");
        check(!vbSolid.removedMeshes.contains(gpuMesh), "vsc rel26 vbSolid still pending");

        // 2. Subsequent swap while vbSolid still fails keeps both meshes open until vbSolid succeeds.
        Fake26RebuildTask t2 = new Fake26RebuildTask(sec);
        check(del.vetoSectionCompile(t2), "vsc rel26 second rebuild succeeds");
        check(!gpuMesh.closed, "vsc rel26 gpuMesh still open while vbSolid still fails");
        checkEq(0, gpuMesh.closeCalls, "vsc rel26 gpuMesh close still deferred on second rebuild");
        checkEq(0, ((Fake26CompiledSectionMesh) replacement).closeCalls,
                "vsc rel26 replacement close deferred while vbSolid still fails");
        checkEq(2, del.pendingReleaseCount(), "vsc rel26 gpuMesh and replacement both pending for vbSolid");
        // ibSolid and vbCutout saw replacement only (call #2), not a duplicate for gpuMesh.
        checkEq(2, ibSolid.removeCalls, "vsc rel26 ibSolid not re-called for gpuMesh");
        checkEq(2, vbCutout.removeCalls, "vsc rel26 vbCutout not re-called for gpuMesh");
        checkEq(3, vbSolid.removeCalls, "vsc rel26 vbSolid retried gpuMesh and tried replacement");

        // 3. Clearing vbSolid fault retries ONLY vbSolid, then attempts close() (gpuMesh.throwOnClose still true).
        vbSolid.throwOnRemove = false;
        int remainingAfterVb = del.drainPendingReleases();
        checkEq(1, remainingAfterVb, "vsc rel26 gpuMesh remains pending only for failing close()");
        checkEq(1, del.pendingReleaseCount(), "vsc rel26 pending count 1 after close failure");
        checkEq(1, gpuMesh.closeCalls, "vsc rel26 gpuMesh close attempted once all removals succeeded");
        check(!gpuMesh.closed, "vsc rel26 gpuMesh close threw as injected");
        checkEq(1, ((Fake26CompiledSectionMesh) replacement).closeCalls,
                "vsc rel26 replacement closed once vbSolid succeeded");
        check(((Fake26CompiledSectionMesh) replacement).closed, "vsc rel26 replacement is now closed");
        checkEq(2, ibSolid.removeCalls, "vsc rel26 ibSolid not called again on drain");
        checkEq(2, vbCutout.removeCalls, "vsc rel26 vbCutout not called again on drain");
        checkEq(5, vbSolid.removeCalls, "vsc rel26 vbSolid retried once for gpuMesh and once for replacement");

        // 4. Clearing gpuMesh.throwOnClose retries ONLY close() with zero duplicate removeAllocation calls.
        gpuMesh.throwOnClose = false;
        int remaining = del.drainPendingReleases();
        checkEq(0, remaining, "vsc rel26 drain cleared final pending close");
        checkEq(0, del.pendingReleaseCount(), "vsc rel26 pending count zero");
        checkEq(2, gpuMesh.closeCalls, "vsc rel26 gpuMesh close retried and succeeded");
        check(gpuMesh.closed, "vsc rel26 gpuMesh is now closed");
        checkEq(5, vbSolid.removeCalls, "vsc rel26 vbSolid not re-called when only close was pending");
        check(vbSolid.removedMeshes.contains(gpuMesh), "vsc rel26 vbSolid removed gpuMesh on drain");
        check(vbSolid.removedMeshes.contains(replacement), "vsc rel26 vbSolid removed replacement on drain");
        for (Boolean held : vbSolid.removedWithLockHeld) {
            check(Boolean.TRUE.equals(held), "vsc rel26 every removeAllocation held copyLock");
        }
        check(!disp.copyLock.isLocked(), "vsc rel26 copyLock unlocked after drain");

        // 4. Whole-release retry via close() when chunkUberBuffers is not mapped.
        SymbolTable sym26Simple = buildFake26SymbolTable(true, true, true, false);
        VesselSectionCompileDelegate delSimple = VesselSectionCompileDelegate.bind(
                sym26Simple,
                cl,
                null,
                (sx, sy, sz) -> true,
                (task, section, sx, sy, sz, existing) ->
                        VesselSectionCompileDelegate.SectionMetadata.of(Collections.emptyList(), null),
                diag);
        Fake26Dispatcher disp2 = new Fake26Dispatcher();
        Fake26RenderSection sec2 = new Fake26RenderSection(disp2, 0L);
        Fake26CompiledSectionMesh old2 = new Fake26CompiledSectionMesh(new Fake26Pov(), new Fake26Results());
        sec2.sectionMesh.set(old2);
        sec2.throwOnRelease = true;
        check(delSimple.vetoSectionCompile(new Fake26RebuildTask(sec2)),
                "vsc rel26 simple accepts committed swap");
        checkEq(1, delSimple.pendingReleaseCount(), "vsc rel26 simple queued 1");
        sec2.throwOnRelease = false;
        delSimple.close();
        check(delSimple.isClosed(), "vsc rel26 simple closed");
        checkEq(0, delSimple.pendingReleaseCount(), "vsc rel26 simple close drained pending release");
        checkEq(2, sec2.releasedMeshes.size(), "vsc rel26 simple close retried releaseSectionMesh");
        check(Boolean.TRUE.equals(sec2.releasedWithLockHeld.get(1)),
                "vsc rel26 simple close retry held copyLock");
    }


    private static void testSectionCompileDelegate26DeclinesWhilePriorUploadOrWorkerPending() {
        ClassLoader cl = VesselChunkRenderDriverTest.class.getClassLoader();
        HostDiagRing diag = new HostDiagRing();
        SymbolTable sym26 = buildFake26SymbolTable(true, true, true, true);
        AtomicReference<VesselSectionCompileDelegate.SectionMetadata> metaRef =
                new AtomicReference<VesselSectionCompileDelegate.SectionMetadata>(
                        VesselSectionCompileDelegate.SectionMetadata.preserveExisting());
        AtomicBoolean globalOwned = new AtomicBoolean(true);
        VesselSectionCompileDelegate del = VesselSectionCompileDelegate.bind(
                sym26,
                cl,
                globalOwned::get,
                (sx, sy, sz) -> true,
                (task, section, sx, sy, sz, existing) -> metaRef.get(),
                diag);
        check(del.isBound(), "vsc26 flight bound");

        Fake26Dispatcher disp = new Fake26Dispatcher();
        Fake26UberBuffer vbSolid = new Fake26UberBuffer(disp);
        Fake26UberBuffer vbTrans = new Fake26UberBuffer(disp);
        Fake26UberBuffer ibTrans = new Fake26UberBuffer(disp);
        disp.chunkUberBuffers.put("solid", new Fake26UberBuffers(vbSolid, null));
        disp.chunkUberBuffers.put("translucent", new Fake26UberBuffers(vbTrans, ibTrans));

        Fake26RenderSection sec = new Fake26RenderSection(disp, VesselSectionCompileDelegate.packSectionNode(1, 0, 1));
        Fake26RenderSection otherSec = new Fake26RenderSection(disp, VesselSectionCompileDelegate.packSectionNode(2, 0, 1));
        Fake26Results initRes = new Fake26Results();
        initRes.blockEntities.add("initial-chest");
        Fake26CompiledSectionMesh meshM = new Fake26CompiledSectionMesh(new Fake26Pov(), initRes);
        sec.sectionMesh.set(meshM);
        sec.dirty = true;

        // 1. Rebuild A is declined while dirty with preserveExisting and runs on a worker.
        Fake26RebuildTask taskA = new Fake26RebuildTask(sec);
        check(!del.vetoSectionCompile(taskA), "vsc26 flight A declined");
        // B cancels A while A is still in flight (not in compileQueue, not yet completed).
        taskA.isCancelled.set(true);
        metaRef.set(VesselSectionCompileDelegate.SectionMetadata.of(
                Collections.singletonList("fresh-sign"), null));
        Fake26RebuildTask taskB1 = new Fake26RebuildTask(sec);
        check(!del.vetoSectionCompile(taskB1), "vsc26 flight B1 declined while cancelled A still executes");
        check(!taskB1.isCompleted.get(), "vsc26 flight B1 remains incomplete");
        check(sec.sectionMesh.get() == meshM, "vsc26 flight meshM kept while A runs");
        taskB1.isCancelled.set(true);
        disp.compileQueue.tasks.add(taskB1);

        // 2. A finishes staging its layers and sets isCompleted=true BEFORE GPU upload runs.
        Fake26Results resA = new Fake26Results();
        resA.renderedLayers.add("solid");
        resA.renderedLayers.add("translucent");
        Fake26CompiledSectionMesh meshA = new Fake26CompiledSectionMesh(new Fake26Pov(), resA);
        final Fake26RenderSection capturedSec = sec;
        Consumer<Object> solidCb = m -> capturedSec.sectionMesh.set((Fake26SectionMesh) m);
        Consumer<Object> transCb = m -> capturedSec.sectionMesh.set((Fake26SectionMesh) m);
        vbSolid.stagedAllocations.put(meshA, new Fake26StagedEntry(solidCb));
        vbTrans.stagedAllocations.put(meshA, new Fake26StagedEntry(transCb));
        taskA.isCompleted.set(true);

        Fake26RebuildTask taskB2 = new Fake26RebuildTask(sec);
        check(!del.vetoSectionCompile(taskB2),
                "vsc26 flight B2 declined after A completed while A still has staged uploads");
        check(!taskB2.isCompleted.get(), "vsc26 flight B2 stays incomplete");
        check(sec.sectionMesh.get() == meshM, "vsc26 flight meshM untouched during staged upload");
        checkEq(0L, del.errorPassThroughCount(), "vsc26 flight staged decline is not an error");
        taskB2.isCancelled.set(true);
        disp.compileQueue.tasks.add(taskB2);

        // 3. Partial frame flush: solid uploaded, translucent still staged -> must still decline.
        vbSolid.stagedAllocations.clear();
        Fake26RebuildTask taskB3 = new Fake26RebuildTask(sec);
        check(!del.vetoSectionCompile(taskB3),
                "vsc26 flight B3 declined while translucent layer of A remains staged");
        taskB3.isCancelled.set(true);
        disp.compileQueue.tasks.add(taskB3);

        // 4. Staged upload belonging to a DIFFERENT section does NOT block sec once sec's upload is skipped.
        vbTrans.skippedStagedAllocations.add(meshA);
        Fake26CompiledSectionMesh meshOther = new Fake26CompiledSectionMesh(new Fake26Pov(), new Fake26Results());
        final Fake26RenderSection capturedOther = otherSec;
        Consumer<Object> otherCb = m -> capturedOther.sectionMesh.set((Fake26SectionMesh) m);
        vbSolid.stagedAllocations.put(meshOther, new Fake26StagedEntry(otherCb));

        // 5. Also verify a task cancelled while still in compileQueue does not block C.
        Fake26RebuildTask taskC = new Fake26RebuildTask(sec);
        check(del.vetoSectionCompile(taskC),
                "vsc26 flight C accepted once A skipped, B* cancelled in queue, and only otherSec is staged");
        check(taskC.isCompleted.get(), "vsc26 flight C marked completed");
        checkEq(Collections.singletonList("fresh-sign"), sec.sectionMesh.get().getRenderableBlockEntities(),
                "vsc26 flight C installed fresh-sign");

        // 6. Opaque staged callback with no RenderSection field conservatively declines.
        vbSolid.stagedAllocations.clear();
        vbSolid.stagedAllocations.put(new Fake26CompiledSectionMesh(new Fake26Pov(), new Fake26Results()),
                new Fake26StagedEntry(new Object()));
        Fake26RebuildTask taskOpaque = new Fake26RebuildTask(sec);
        check(!del.vetoSectionCompile(taskOpaque), "vsc26 flight opaque staged callback declines");
        taskOpaque.isCompleted.set(true);
        vbSolid.stagedAllocations.clear();

        // 7. Task declined when global owningPredicate is false is still tracked once ownership turns back on.
        globalOwned.set(false);
        Fake26RebuildTask taskUnowned = new Fake26RebuildTask(sec);
        check(!del.vetoSectionCompile(taskUnowned), "vsc26 flight unowned declined");
        globalOwned.set(true);
        Fake26RebuildTask taskAfterUnowned = new Fake26RebuildTask(sec);
        check(!del.vetoSectionCompile(taskAfterUnowned),
                "vsc26 flight declines while earlier unowned rebuild is still in flight");
        taskUnowned.isCompleted.set(true);
        taskAfterUnowned.isCancelled.set(true);
        disp.compileQueue.tasks.add(taskAfterUnowned);
        Fake26RebuildTask taskReady = new Fake26RebuildTask(sec);
        check(del.vetoSectionCompile(taskReady), "vsc26 flight accepts once earlier unowned rebuild completes");

        // 8. Partial 26.1.2 table without UberGpuBuffer declines subsequent rebuild after a prior rebuild ran.
        SymbolTable symNoUber = buildFake26SymbolTable(true, true, true, false);
        VesselSectionCompileDelegate delNoUber = VesselSectionCompileDelegate.bind(
                symNoUber,
                cl,
                null,
                (sx, sy, sz) -> true,
                (task, section, sx, sy, sz, existing) -> metaRef.get(),
                diag);
        Fake26RenderSection secNoUber = new Fake26RenderSection(new Fake26Dispatcher(), 0L);
        metaRef.set(null);
        Fake26RebuildTask tFirst = new Fake26RebuildTask(secNoUber);
        check(!delNoUber.vetoSectionCompile(tFirst), "vsc26 no-uber first declined");
        tFirst.isCompleted.set(true);
        metaRef.set(VesselSectionCompileDelegate.SectionMetadata.of(Collections.emptyList(), null));
        check(!delNoUber.vetoSectionCompile(new Fake26RebuildTask(secNoUber)),
                "vsc26 no-uber declines follow-up when staged uploads cannot be inspected");
    }

    private static void testSectionCompileDelegate121DeclinesWhilePriorWorkerCanWriteGlobals() {
        ClassLoader cl = VesselChunkRenderDriverTest.class.getClassLoader();
        HostDiagRing diag = new HostDiagRing();
        SymbolTable sym21 = buildFake21SymbolTable(true);
        AtomicReference<VesselSectionCompileDelegate.SectionMetadata> metaRef =
                new AtomicReference<VesselSectionCompileDelegate.SectionMetadata>(null);
        VesselSectionCompileDelegate del = VesselSectionCompileDelegate.bind(
                sym21,
                cl,
                null,
                (sx, sy, sz) -> true,
                (task, section, sx, sy, sz, existing) -> metaRef.get(),
                diag);
        check(del.isBound(), "vsc21 flight bound");

        Fake21RenderSection sec = new Fake21RenderSection(0, 1, 0);
        Fake21Compiled initial = new Fake21Compiled();
        sec.c.set(initial);
        sec.dirty = false;
        sec.globalBe = new ArrayList<Object>(Collections.singletonList("old-beacon"));

        // 1. Rebuild A is declined and picked up by a worker thread paused right before updateGlobalBlockEntities.
        final Fake21RebuildTask taskA = new Fake21RebuildTask(sec, new Object());
        check(!del.vetoSectionCompile(taskA), "vsc21 flight A declined");
        final CountDownLatch workerStarted = new CountDownLatch(1);
        final CountDownLatch allowWorkerWrite = new CountDownLatch(1);
        final AtomicReference<Throwable> workerErr = new AtomicReference<Throwable>();
        Thread workerA = new Thread(() -> {
            try {
                workerStarted.countDown();
                allowWorkerWrite.await(5L, TimeUnit.SECONDS);
                // Vanilla 1.21.1 calls updateGlobalBlockEntities before checking isCancelled.
                sec.ug(Collections.singletonList("old-beacon"));
            } catch (Throwable t) {
                workerErr.set(t);
            }
        });
        workerA.start();
        try {
            check(workerStarted.await(5L, TimeUnit.SECONDS), "vsc21 flight worker A started");
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new RuntimeException(e);
        }

        // B cancels A and tries to publish an empty global list after the beacon was removed.
        taskA.b.set(true);
        metaRef.set(VesselSectionCompileDelegate.SectionMetadata.of(
                Collections.emptyList(), null, Collections.emptyList()));
        Fake21RebuildTask taskB = new Fake21RebuildTask(sec, new Object());
        check(!del.vetoSectionCompile(taskB),
                "vsc21 flight B declined while cancelled worker A can still write stale globals");
        check(sec.c.get() == initial, "vsc21 flight compiled ref untouched on decline");
        checkEq(Collections.singletonList("old-beacon"), sec.globalBe,
                "vsc21 flight globals untouched on decline");
        checkEq(0L, del.errorPassThroughCount(), "vsc21 flight decline is not an error");

        // Release worker A and mark it finished; B is cancelled while still sitting in toBatchHighPriority.
        allowWorkerWrite.countDown();
        try {
            workerA.join(5000L);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new RuntimeException(e);
        }
        check(workerErr.get() == null, "vsc21 flight worker A exited cleanly");
        del.notifyTaskCompleted(taskA);
        sec.d.qh.add(taskB);
        taskB.b.set(true);

        // 2. Once A finished and B was cancelled in queue, C is accepted and clears the global set.
        Fake21RebuildTask taskC = new Fake21RebuildTask(sec, new Object());
        check(del.vetoSectionCompile(taskC), "vsc21 flight C accepted after A exits and B cancelled in queue");
        check(sec.globalBe != null && sec.globalBe.isEmpty(), "vsc21 flight C cleared global block entities");
    }

    private static void testSectionCompileDelegate121RuntimeLifecycleUnblocksWithoutGc() {
        ClassLoader cl = VesselChunkRenderDriverTest.class.getClassLoader();
        HostDiagRing diag = new HostDiagRing();
        SymbolTable sym21 = buildFake21SymbolTable(true);
        AtomicReference<VesselSectionCompileDelegate.SectionMetadata> metaRef =
                new AtomicReference<VesselSectionCompileDelegate.SectionMetadata>(null);
        VesselSectionCompileDelegate del = VesselSectionCompileDelegate.bind(
                sym21,
                cl,
                null,
                (sx, sy, sz) -> true,
                (task, section, sx, sy, sz, existing) -> metaRef.get(),
                diag);
        // Keep strong references to every task so GC cannot retire them.
        List<Fake21RebuildTask> pinned = new ArrayList<Fake21RebuildTask>();
        try {
            check(del.isBound(), "vsc21 rt lifecycle bound");
            Fake21RenderSection sec = new Fake21RenderSection(1, 2, 3);
            sec.c.set(new Fake21Compiled());
            sec.dirty = false;

            // 1. Declined task starts, gets cancelled mid-flight, and returns an incomplete upload future.
            Fake21RebuildTask taskA = new Fake21RebuildTask(sec, new Object());
            pinned.add(taskA);
            check(!del.vetoSectionCompile(taskA), "vsc21 rt taskA declined");
            VesselRuntime.notifySectionTaskStarted(taskA);
            taskA.b.set(true);
            VesselRuntime.notifySectionTaskCancelled(taskA);

            CompletableFuture<String> futA = new CompletableFuture<String>();
            CompletableFuture<?> wrappedA = VesselRuntime.onSectionTaskReturn(futA, taskA);
            check(wrappedA != futA, "vsc21 rt pending future wrapped while delegate is active");

            // While futA is incomplete (async setCompiled still pending), taskA remains blocking.
            metaRef.set(VesselSectionCompileDelegate.SectionMetadata.of(Collections.emptyList(), null));
            Fake21RebuildTask probeA = new Fake21RebuildTask(sec, new Object());
            pinned.add(probeA);
            check(!del.vetoSectionCompile(probeA),
                    "vsc21 rt started task cancelled mid-flight still blocks while future is pending");
            probeA.b.set(true);
            VesselRuntime.notifySectionTaskCancelled(probeA);

            // Completing futA unblocks taskA immediately without GC.
            futA.complete("SUCCESSFUL");
            Fake21RebuildTask cleanAfterA = new Fake21RebuildTask(sec, new Object());
            pinned.add(cleanAfterA);
            check(del.vetoSectionCompile(cleanAfterA),
                    "vsc21 rt future completion unblocks rebuild without GC");

            // 2. Exceptional future completion unblocks immediately without GC.
            metaRef.set(null);
            Fake21RebuildTask taskE = new Fake21RebuildTask(sec, new Object());
            pinned.add(taskE);
            check(!del.vetoSectionCompile(taskE), "vsc21 rt taskE declined");
            VesselRuntime.notifySectionTaskStarted(taskE);
            CompletableFuture<String> futE = new CompletableFuture<String>();
            VesselRuntime.onSectionTaskReturn(futE, taskE);
            futE.completeExceptionally(new IllegalStateException("upload-err"));
            metaRef.set(VesselSectionCompileDelegate.SectionMetadata.of(Collections.emptyList(), null));
            Fake21RebuildTask cleanAfterE = new Fake21RebuildTask(sec, new Object());
            pinned.add(cleanAfterE);
            check(del.vetoSectionCompile(cleanAfterE),
                    "vsc21 rt exceptional future completion unblocks rebuild without GC");

            // 3. Synchronous exception (catch-all calling notifySectionTaskCompleted) unblocks without GC.
            metaRef.set(null);
            Fake21RebuildTask taskX = new Fake21RebuildTask(sec, new Object());
            pinned.add(taskX);
            check(!del.vetoSectionCompile(taskX), "vsc21 rt taskX declined");
            VesselRuntime.notifySectionTaskStarted(taskX);
            VesselRuntime.notifySectionTaskCompleted(taskX);
            metaRef.set(VesselSectionCompileDelegate.SectionMetadata.of(Collections.emptyList(), null));
            Fake21RebuildTask cleanAfterX = new Fake21RebuildTask(sec, new Object());
            pinned.add(cleanAfterX);
            check(del.vetoSectionCompile(cleanAfterX),
                    "vsc21 rt synchronous exception notification unblocks rebuild without GC");

            // 4. Already-done future returns the same instance and unblocks immediately.
            metaRef.set(null);
            Fake21RebuildTask taskD = new Fake21RebuildTask(sec, new Object());
            pinned.add(taskD);
            check(!del.vetoSectionCompile(taskD), "vsc21 rt taskD declined");
            VesselRuntime.notifySectionTaskStarted(taskD);
            CompletableFuture<String> doneD = CompletableFuture.completedFuture("CANCELLED");
            check(VesselRuntime.onSectionTaskReturn(doneD, taskD) == doneD,
                    "vsc21 rt already-done future returned directly");
            metaRef.set(VesselSectionCompileDelegate.SectionMetadata.of(Collections.emptyList(), null));
            Fake21RebuildTask cleanAfterD = new Fake21RebuildTask(sec, new Object());
            pinned.add(cleanAfterD);
            check(del.vetoSectionCompile(cleanAfterD),
                    "vsc21 rt already-done future unblocks rebuild without GC");

            // 5. Pre-start cancel unblocks even when dispatcher queues are empty, only when isCancelled is true.
            metaRef.set(null);
            Fake21RebuildTask taskQ = new Fake21RebuildTask(sec, new Object());
            pinned.add(taskQ);
            check(!del.vetoSectionCompile(taskQ), "vsc21 rt taskQ declined");
            VesselRuntime.notifySectionTaskCancelled(taskQ); // isCancelled still false -> ignored.
            metaRef.set(VesselSectionCompileDelegate.SectionMetadata.of(Collections.emptyList(), null));
            Fake21RebuildTask probeQ = new Fake21RebuildTask(sec, new Object());
            pinned.add(probeQ);
            check(!del.vetoSectionCompile(probeQ),
                    "vsc21 rt cancel notification ignored while isCancelled is false");
            probeQ.b.set(true);
            VesselRuntime.notifySectionTaskCancelled(probeQ);
            taskQ.b.set(true);
            VesselRuntime.notifySectionTaskCancelled(taskQ);
            Fake21RebuildTask cleanAfterQ = new Fake21RebuildTask(sec, new Object());
            pinned.add(cleanAfterQ);
            check(del.vetoSectionCompile(cleanAfterQ),
                    "vsc21 rt pre-start cancel unblocks without GC or queue lookup");

            // 6. close() unregisters from VesselRuntime; resetForTest() re-registers.
            del.close();
            del.resetForTest();
            metaRef.set(null);
            Fake21RebuildTask taskR = new Fake21RebuildTask(sec, new Object());
            pinned.add(taskR);
            check(!del.vetoSectionCompile(taskR), "vsc21 rt taskR declined after resetForTest");
            VesselRuntime.notifySectionTaskCompleted(taskR);
            metaRef.set(VesselSectionCompileDelegate.SectionMetadata.of(Collections.emptyList(), null));
            Fake21RebuildTask cleanAfterR = new Fake21RebuildTask(sec, new Object());
            pinned.add(cleanAfterR);
            check(del.vetoSectionCompile(cleanAfterR),
                    "vsc21 rt resetForTest re-registers VesselRuntime completion listener");
        } finally {
            del.close();
            check(!pinned.isEmpty(), "vsc21 rt pinned task list retained until test end");
        }
    }

    private static void testSectionCompileDelegate26DefersMeshCloseUntilAllRemovalsSucceed() {
        ClassLoader cl = VesselChunkRenderDriverTest.class.getClassLoader();
        HostDiagRing diag = new HostDiagRing();
        SymbolTable sym26 = buildFake26SymbolTable(true, true, true, true);
        VesselSectionCompileDelegate del = VesselSectionCompileDelegate.bind(
                sym26,
                cl,
                null,
                (sx, sy, sz) -> true,
                (task, section, sx, sy, sz, existing) ->
                        VesselSectionCompileDelegate.SectionMetadata.of(Collections.emptyList(), null),
                diag);

        Fake26Dispatcher disp = new Fake26Dispatcher();
        List<String> eventLog = new ArrayList<String>();
        Fake26UberBuffer vbSolid = new Fake26UberBuffer(disp);
        vbSolid.eventLog = eventLog;
        vbSolid.logTag = "vb";
        Fake26UberBuffer ibTrans = new Fake26UberBuffer(disp);
        ibTrans.eventLog = eventLog;
        ibTrans.logTag = "ib";
        disp.chunkUberBuffers.put("solid", new Fake26UberBuffers(vbSolid, null));
        disp.chunkUberBuffers.put("translucent", new Fake26UberBuffers(new Fake26UberBuffer(disp), ibTrans));

        Fake26RenderSection sec = new Fake26RenderSection(disp, 0L);
        Fake26Results res = new Fake26Results();
        res.renderedLayers.add("solid");
        res.renderedLayers.add("translucent");
        Fake26CompiledSectionMesh meshM = new Fake26CompiledSectionMesh(new Fake26Pov(), res);
        meshM.eventLog = eventLog;
        meshM.logTag = "mesh";
        meshM.lockSource = disp;
        sec.sectionMesh.set(meshM);

        // Transparency resort has staged an index buffer for meshM, and ibTrans.removeAllocation fails.
        final Fake26RenderSection captured = sec;
        ibTrans.stagedAllocations.put(meshM, new Fake26StagedEntry(
                (Consumer<Object>) m -> {
                    if (captured != null) {
                        ((Fake26CompiledSectionMesh) m).setIndexBufferUploaded("translucent");
                    }
                }));
        ibTrans.throwOnRemove = true;

        Fake26RebuildTask t1 = new Fake26RebuildTask(sec);
        check(del.vetoSectionCompile(t1), "vsc26 close-deferral accepts replacement swap");
        check(!meshM.closed, "vsc26 close-deferral keeps meshM open while index removal failed");
        checkEq(0, meshM.closeCalls, "vsc26 close-deferral does not call close() before removal succeeds");
        checkEq(1, del.pendingReleaseCount(), "vsc26 close-deferral retains 1 pending release");

        // Staged resort callback runs before retry: must NOT throw on cleared indexBufferUploaded map.
        meshM.setIndexBufferUploaded("translucent");
        check(meshM.indexBufferUploaded.get("translucent").get(),
                "vsc26 close-deferral resort callback updated upload flag without throwing");

        // Retry while ibTrans still fails keeps meshM open.
        checkEq(1, del.drainPendingReleases(), "vsc26 close-deferral stays pending while ibTrans fails");
        checkEq(0, meshM.closeCalls, "vsc26 close-deferral still defers close() on failing retry");

        // Clearing ibTrans fault removes allocation strictly before calling close().
        ibTrans.throwOnRemove = false;
        checkEq(0, del.drainPendingReleases(), "vsc26 close-deferral drains cleanly once ibTrans recovers");
        check(meshM.closed && meshM.closeCalls == 1, "vsc26 close-deferral closed meshM once after removal");
        checkEq(Arrays.asList("vb:remove", "ib:remove", "mesh:close"), eventLog,
                "vsc26 close-deferral ran all removals strictly before close()");

        // Rescan path: null chunkUberBuffers keeps mesh open until rescan succeeds.
        Fake26CompiledSectionMesh meshM2 = new Fake26CompiledSectionMesh(new Fake26Pov(), res);
        sec.sectionMesh.set(meshM2);
        Map<String, Fake26UberBuffers> savedMap = disp.chunkUberBuffers;
        disp.chunkUberBuffers = null;
        // Ensure prior staged check also uses null-safe behavior: use a fresh delegate without uber map?
        // Actually null chunkUberBuffers is treated as possibly staged on commitSectionMesh; simulate a
        // mid-scan failure by returning a map that fails only during release (second read).
        final int[] valuesCalls = new int[1];
        disp.chunkUberBuffers = new LinkedHashMap<String, Fake26UberBuffers>(savedMap) {
            private static final long serialVersionUID = 1L;
            @Override
            public java.util.Collection<Fake26UberBuffers> values() {
                valuesCalls[0]++;
                if (valuesCalls[0] == 2) {
                    throw new IllegalStateException("boom-scan-values");
                }
                return super.values();
            }
        };
        check(del.vetoSectionCompile(new Fake26RebuildTask(sec)), "vsc26 rescan swap accepted");
        check(!meshM2.closed && meshM2.closeCalls == 0,
                "vsc26 rescan keeps meshM2 open when buffer scan throws");
        checkEq(1, del.pendingReleaseCount(), "vsc26 rescan queued pending entry");
        checkEq(0, del.drainPendingReleases(), "vsc26 rescan drains once map scan succeeds");
        check(meshM2.closed && meshM2.closeCalls == 1, "vsc26 rescan closed meshM2 once after rescan");
        disp.chunkUberBuffers = savedMap;
    }

    private static void testSectionCompileDelegate121DeclinesExplicitGlobalsWithoutUpdater() {
        ClassLoader cl = VesselChunkRenderDriverTest.class.getClassLoader();
        HostDiagRing diag = new HostDiagRing();
        SymbolTable symNoGlobal = buildFake21SymbolTable(true, true, true, false);
        AtomicReference<VesselSectionCompileDelegate.SectionMetadata> metaRef =
                new AtomicReference<VesselSectionCompileDelegate.SectionMetadata>(
                        VesselSectionCompileDelegate.SectionMetadata.of(
                                Collections.singletonList("chest"), null, Collections.emptyList()));
        VesselSectionCompileDelegate del = VesselSectionCompileDelegate.bind(
                symNoGlobal,
                cl,
                null,
                (sx, sy, sz) -> true,
                (task, section, sx, sy, sz, existing) -> metaRef.get(),
                diag);
        check(del.isBound(), "vsc21 partial without updateGlobalBlockEntities still binds");

        Fake21RenderSection sec = new Fake21RenderSection(0, 0, 0);
        Fake21Compiled initial = new Fake21Compiled();
        sec.c.set(initial);
        sec.ic.set(2);
        sec.globalBe = new ArrayList<Object>(Collections.singletonList("existing-beacon"));

        // Explicit empty global list (clear request) must decline before CAS when updater is absent.
        Fake21RebuildTask tClear = new Fake21RebuildTask(sec, new Object());
        check(!del.vetoSectionCompile(tClear),
                "vsc21 explicit empty global list declines when updateGlobalBlockEntities is unmapped");
        check(sec.c.get() == initial, "vsc21 explicit empty globals left compiled ref untouched");
        checkEq(2, sec.ic.get(), "vsc21 explicit empty globals left cancel count untouched");
        checkEq(0, sec.d.lr.recentlyCompiled.size(), "vsc21 explicit empty globals did not notify");
        checkEq(0L, del.errorPassThroughCount(), "vsc21 explicit empty globals decline is not an error");
        sec.d.ql.add(tClear);
        tClear.b.set(true);

        // Explicit non-empty global list must also decline when updater is absent.
        metaRef.set(VesselSectionCompileDelegate.SectionMetadata.of(
                Collections.singletonList("chest"), null, Collections.singletonList("new-beacon")));
        Fake21RebuildTask tAdd = new Fake21RebuildTask(sec, new Object());
        check(!del.vetoSectionCompile(tAdd),
                "vsc21 explicit non-empty global list declines when updateGlobalBlockEntities is unmapped");
        check(sec.c.get() == initial, "vsc21 explicit non-empty globals left compiled ref untouched");
        sec.d.ql.add(tAdd);
        tAdd.b.set(true);

        // Null globalBlockEntities (preserve existing) still succeeds without updater.
        metaRef.set(VesselSectionCompileDelegate.SectionMetadata.of(
                Collections.singletonList("chest"), null, null));
        Fake21RebuildTask tNull = new Fake21RebuildTask(sec, new Object());
        check(del.vetoSectionCompile(tNull),
                "vsc21 null global list accepted when updateGlobalBlockEntities is unmapped");
        check(sec.c.get() != initial, "vsc21 null global list swapped compiled ref");
        checkEq(Collections.singletonList("existing-beacon"), sec.globalBe,
                "vsc21 null global list preserved existing global block entities");
    }
    private static void testFastExitBypassWhenDisabledNullOrEmpty() {
        FakeTerrainGl gl = new FakeTerrainGl(true, true);
        float[] id = identity4x4();
        float[] planes = new float[24];

        VesselChunkRenderDriver driver = new VesselChunkRenderDriver(gl);
        check(!driver.renderPass(0, VesselChunkRenderDriver.PASS_SOLID, 0, 0, 0, id, id, planes),
                "empty dimension returns false");
        checkEq(0, gl.totalCalls, "empty dimension performs zero GL calls");

        driver.setEnabled(false);
        check(!driver.renderPass(0, VesselChunkRenderDriver.PASS_SOLID, 0, 0, 0, id, id, planes),
                "disabled driver returns false");
        checkEq(0, gl.totalCalls, "disabled driver performs zero GL calls");

        driver.setEnabled(true);
        driver.setGl(null);
        check(!driver.renderPass(0, VesselChunkRenderDriver.PASS_SOLID, 0, 0, 0, id, id, planes),
                "null gl returns false");
        check(!driver.uploadSection(0, 0, 0, 0, 1L, ByteBuffer.allocateDirect(0),
                new int[VesselChunkRenderDriver.BUCKET_COUNT], new int[VesselChunkRenderDriver.BUCKET_COUNT], VesselChunkRenderDriver.CAVE_VIS_ALL),
                "upload with null gl returns false");
    }

    private static void testCoordinateMappingAndNegativeFloorDiv() {
        checkEq(0, VesselChunkRenderDriver.regionX(0), "regionX(0)");
        checkEq(0, VesselChunkRenderDriver.regionX(7), "regionX(7)");
        checkEq(1, VesselChunkRenderDriver.regionX(8), "regionX(8)");
        checkEq(-1, VesselChunkRenderDriver.regionX(-1), "regionX(-1)");
        checkEq(-1, VesselChunkRenderDriver.regionX(-8), "regionX(-8)");
        checkEq(-2, VesselChunkRenderDriver.regionX(-9), "regionX(-9)");
        checkEq(-1, VesselChunkRenderDriver.regionY(-1), "regionY(-1)");
        checkEq(-1, VesselChunkRenderDriver.regionY(-4), "regionY(-4)");
        checkEq(-2, VesselChunkRenderDriver.regionY(-5), "regionY(-5)");

        int negSlot = VesselChunkRenderDriver.sectionSlot(-1, -1, -1);
        checkEq(255, negSlot, "sectionSlot(-1,-1,-1) == 255");
        checkEq(112, VesselChunkRenderDriver.slotOffsetX(negSlot), "slotOffsetX(255)");
        checkEq(48, VesselChunkRenderDriver.slotOffsetY(negSlot), "slotOffsetY(255)");
        checkEq(112, VesselChunkRenderDriver.slotOffsetZ(negSlot), "slotOffsetZ(255)");

        Set<Integer> slots = new HashSet<Integer>();
        for (int sy = 0; sy < 4; sy++) {
            for (int sz = 0; sz < 8; sz++) {
                for (int sx = 0; sx < 8; sx++) {
                    int s = VesselChunkRenderDriver.sectionSlot(sx, sy, sz);
                    slots.add(Integer.valueOf(s));
                    checkEq(sx * 16, VesselChunkRenderDriver.slotOffsetX(s), "slotOffsetX " + s);
                    checkEq(sy * 16, VesselChunkRenderDriver.slotOffsetY(s), "slotOffsetY " + s);
                    checkEq(sz * 16, VesselChunkRenderDriver.slotOffsetZ(s), "slotOffsetZ " + s);
                }
            }
        }
        checkEq(256, slots.size(), "all 256 slots distinct");
    }

    private static void testVaoLayoutAndSharedQuadEboGrowth() {
        FakeTerrainGl gl = new FakeTerrainGl(true, true);
        VesselChunkRenderDriver driver = new VesselChunkRenderDriver(gl);

        int[] first = new int[VesselChunkRenderDriver.BUCKET_COUNT];
        int[] count = new int[VesselChunkRenderDriver.BUCKET_COUNT];
        count[0] = 4;
        ByteBuffer buf = makePackedVertices(4, (byte) 0x11, 0);
        check(driver.uploadSection(0, 0, 0, 0, 1L, buf, first, count, VesselChunkRenderDriver.CAVE_VIS_ALL),
                "initial upload succeeds");

        int eboId = driver.sharedEboId();
        check(eboId > 0, "shared EBO created");
        check(!driver.isSharedEboU32(), "shared EBO starts as u16");
        checkEq(VesselChunkRenderDriver.GL_UNSIGNED_SHORT, driver.sharedEboIndexType(), "EBO index type u16");
        checkEq(VesselChunkRenderDriver.INITIAL_EBO_QUADS, driver.sharedEboQuadCapacity(), "EBO initial cap");

        // Verify exact 0,1,2, 0,2,3 repeating u16 indices in the shared EBO.
        byte[] eboBytes = gl.buffers.get(Integer.valueOf(eboId));
        check(eboBytes != null && eboBytes.length == driver.sharedEboQuadCapacity() * 6 * 2,
                "u16 EBO byte size");
        ByteBuffer eboView = ByteBuffer.wrap(eboBytes).order(ByteOrder.nativeOrder());
        int[] expected = { 0, 1, 2, 0, 2, 3, 4, 5, 6, 4, 6, 7 };
        for (int i = 0; i < expected.length; i++) {
            checkEq(expected[i], eboView.getShort(i * 2) & 0xFFFF, "u16 EBO index " + i);
        }

        // Verify exact 20-byte VAO attribute layout.
        GpuRegion r0 = driver.region(0, 0, 0, 0);
        FakeVao vao = gl.vaos.get(Integer.valueOf(r0.vaoId()));
        check(vao != null, "region VAO exists");
        checkEq(eboId, vao.boundEbo, "region VAO binds shared EBO");
        assertAttr(vao, 0, true, 4, VesselChunkRenderDriver.GL_UNSIGNED_SHORT, false, 20, 0L);
        assertAttr(vao, 1, false, 4, VesselChunkRenderDriver.GL_UNSIGNED_BYTE, true, 20, 8L);
        assertAttr(vao, 2, false, 2, VesselChunkRenderDriver.GL_UNSIGNED_SHORT, true, 20, 12L);
        assertAttr(vao, 3, false, 2, VesselChunkRenderDriver.GL_UNSIGNED_BYTE, true, 20, 16L);
        assertAttr(vao, 4, true, 2, VesselChunkRenderDriver.GL_UNSIGNED_BYTE, false, 20, 18L);
        FakeAttr loc5 = vao.attrs.get(Integer.valueOf(ShaderGbufferBridge.ATTR_LOC_MC_ENTITY));
        check(loc5 == null || !loc5.enabled, "attr 5 disabled until separate sidecar VBO attached");

        // Second region shares the exact same EBO handle.
        check(driver.uploadSection(0, 8, 0, 0, 1L, buf, first, count, VesselChunkRenderDriver.CAVE_VIS_ALL),
                "second region upload succeeds");
        GpuRegion r1 = driver.region(0, 1, 0, 0);
        checkEq(eboId, gl.vaos.get(Integer.valueOf(r1.vaoId())).boundEbo, "second region shares EBO");
        checkEq(eboId, driver.sharedEboId(), "shared EBO handle unchanged");

        // Growing to MAX_U16_QUADS stays u16 and swaps atomically to a fresh EBO handle.
        int u16Quads = VesselChunkRenderDriver.MAX_U16_QUADS;
        int[] bigCount = new int[VesselChunkRenderDriver.BUCKET_COUNT];
        bigCount[0] = u16Quads * 4;
        ByteBuffer u16Buf = ByteBuffer.allocateDirect(bigCount[0] * 20).order(ByteOrder.LITTLE_ENDIAN);
        check(driver.uploadSection(0, 0, 0, 1, 1L, u16Buf, new int[VesselChunkRenderDriver.BUCKET_COUNT], bigCount,
                VesselChunkRenderDriver.CAVE_VIS_ALL), "upload 16383 quads");
        check(!driver.isSharedEboU32(), "16383 quads stays u16");
        checkEq(u16Quads, driver.sharedEboQuadCapacity(), "EBO cap matches 16383");
        int u16EboId = driver.sharedEboId();
        check(u16EboId != eboId, "u16 growth allocates a fresh shared EBO handle");
        check(!gl.buffers.containsKey(Integer.valueOf(eboId)), "initial EBO deleted after atomic u16 growth");
        checkEq(u16EboId, gl.vaos.get(Integer.valueOf(r0.vaoId())).boundEbo, "r0 VAO rebound to u16 EBO");
        checkEq(u16EboId, gl.vaos.get(Integer.valueOf(r1.vaoId())).boundEbo, "r1 VAO rebound to u16 EBO");

        // Exceeding MAX_U16_QUADS promotes to u32 by swapping atomically to a fresh EBO handle.
        int u32Quads = VesselChunkRenderDriver.MAX_U16_QUADS + 1;
        bigCount[0] = u32Quads * 4;
        ByteBuffer u32Buf = ByteBuffer.allocateDirect(bigCount[0] * 20).order(ByteOrder.LITTLE_ENDIAN);
        check(driver.uploadSection(0, 0, 0, 2, 1L, u32Buf, new int[VesselChunkRenderDriver.BUCKET_COUNT], bigCount,
                VesselChunkRenderDriver.CAVE_VIS_ALL), "upload 16384 quads");
        check(driver.isSharedEboU32(), "16384 quads promotes to u32");
        checkEq(VesselChunkRenderDriver.GL_UNSIGNED_INT, driver.sharedEboIndexType(), "EBO index type u32");
        int u32EboId = driver.sharedEboId();
        check(u32EboId != u16EboId, "u32 promotion allocates a fresh shared EBO handle");
        check(!gl.buffers.containsKey(Integer.valueOf(u16EboId)), "u16 EBO deleted after atomic u32 promotion");
        checkEq(u32EboId, gl.vaos.get(Integer.valueOf(r0.vaoId())).boundEbo, "r0 VAO rebound to u32 EBO");
        checkEq(u32EboId, gl.vaos.get(Integer.valueOf(r1.vaoId())).boundEbo, "r1 VAO rebound to u32 EBO");
        byte[] eboBytes32 = gl.buffers.get(Integer.valueOf(u32EboId));
        ByteBuffer view32 = ByteBuffer.wrap(eboBytes32).order(ByteOrder.nativeOrder());
        int lastQuad = u32Quads - 1;
        int baseV = lastQuad * 4;
        checkEq(baseV, view32.getInt((lastQuad * 6) * 4), "u32 EBO index q.0");
        checkEq(baseV + 3, view32.getInt((lastQuad * 6 + 5) * 4), "u32 EBO index q.5");

        driver.destroy(gl);
        assertZeroGlLeaks(gl, "testVaoLayoutAndSharedQuadEboGrowth");
    }

    private static void testFullRegion256SectionsMdiAndFallbacks() {
        FakeTerrainGl gl = new FakeTerrainGl(true, true);
        VesselChunkRenderDriver driver = new VesselChunkRenderDriver(gl);
        int[] first = new int[VesselChunkRenderDriver.BUCKET_COUNT];
        int[] count = new int[VesselChunkRenderDriver.BUCKET_COUNT];
        // One quad in every one of the 6 facing buckets for PASS_SOLID (6 quads = 24 vertices).
        for (int f = 0; f < 6; f++) {
            first[f] = f * 4;
            count[f] = 4;
        }
        ByteBuffer verts = makePackedVertices(24, (byte) 0x22, 0);
        for (int sy = 0; sy < 4; sy++) {
            for (int sz = 0; sz < 8; sz++) {
                for (int sx = 0; sx < 8; sx++) {
                    check(driver.uploadSection(0, sx, sy, sz, 1L, verts, first, count,
                            VesselChunkRenderDriver.CAVE_VIS_ALL), "upload section " + sx + "," + sy + "," + sz);
                }
            }
        }
        checkEq(0, verts.position(), "direct buffer position preserved");
        checkEq(24 * 20, verts.limit(), "direct buffer limit preserved");
        checkEq(1, driver.activeRegionCount(), "256 sections packed into 1 region");
        checkEq(256, driver.activeSectionCount(), "256 active sections");

        // All-open frustum (zero planes fail open) with camera strictly outside region at (-32, -32, -32).
        float[] openPlanes = new float[24];
        float[] id = identity4x4();
        RenderStats stats = new RenderStats();

        // 1. MDI path: 1 draw call for the entire 256-section region.
        gl.resetDrawCounters();
        check(driver.renderPass(0, VesselChunkRenderDriver.PASS_SOLID,
                -32.0d, -32.0d, -32.0d, id, id, openPlanes, null, stats), "MDI renderPass true");
        checkEq(1, stats.regionsVisible, "MDI regionsVisible");
        checkEq(0, stats.regionsCulled, "MDI regionsCulled");
        checkEq(256, stats.sectionsVisible, "MDI sectionsVisible");
        checkEq(1, stats.drawCalls, "MDI drawCalls == 1 for 256 sections");
        check(stats.usedMdi, "MDI flag set");
        checkEq(1, gl.mdiDrawCalls, "GL MDI calls == 1");
        checkEq(0, gl.mdebvDrawCalls, "GL MDEBV calls == 0");
        checkEq(0, gl.debvDrawCalls, "GL DEBV calls == 0");
        // Camera is strictly < min(x, y, z): +Y, +Z, +X faces all point strictly away -> 3 * 256 = 768 culled!
        checkEq(768, stats.facesBackfaceCulled, "back-facing quads culled (3 * 256)");
        checkEq(768, stats.quadsDrawn, "front-facing quads drawn (3 * 256)");
        checkEq(768, gl.lastMdiCommands.size(), "MDI command count == 768");

        // 2. multiDrawElementsBaseVertex fallback (macOS GL 4.1): also 1 draw call.
        gl.mdiSupported = false;
        gl.multiBaseVertexSupported = true;
        gl.resetDrawCounters();
        check(driver.renderPass(0, VesselChunkRenderDriver.PASS_SOLID,
                -32.0d, -32.0d, -32.0d, id, id, openPlanes, null, stats), "MDEBV renderPass true");
        checkEq(1, stats.drawCalls, "MDEBV drawCalls == 1 for 256 sections");
        check(!stats.usedMdi, "MDEBV usedMdi false");
        check(stats.usedMultiBaseVertex, "MDEBV flag set");
        checkEq(0, gl.mdiDrawCalls, "MDEBV GL MDI calls == 0");
        checkEq(1, gl.mdebvDrawCalls, "MDEBV GL calls == 1");
        checkEq(768, stats.facesBackfaceCulled, "MDEBV backface culled == 768");
        checkEq(768, stats.quadsDrawn, "MDEBV quads drawn == 768");

        // 3. drawElementsBaseVertex single-draw loop fallback.
        gl.multiBaseVertexSupported = false;
        gl.resetDrawCounters();
        check(driver.renderPass(0, VesselChunkRenderDriver.PASS_SOLID,
                -32.0d, -32.0d, -32.0d, id, id, openPlanes, null, stats), "DEBV renderPass true");
        checkEq(768, stats.drawCalls, "DEBV loop drawCalls == 768");
        checkEq(768, gl.debvDrawCalls, "DEBV GL calls == 768");
        checkEq(768, stats.quadsDrawn, "DEBV quads drawn == 768");

        driver.destroy(gl);
        assertZeroGlLeaks(gl, "testFullRegion256SectionsMdiAndFallbacks");
    }

    private static void testRegionBehindCameraCoarseFrustumCull() {
        FakeTerrainGl gl = new FakeTerrainGl(true, true);
        VesselChunkRenderDriver driver = new VesselChunkRenderDriver(gl);
        uploadSingleQuadSection(driver, 0, 0, 0, 0, 1L, VesselChunkRenderDriver.PASS_SOLID,
                VesselChunkRenderDriver.FACE_EAST, VesselChunkRenderDriver.CAVE_VIS_ALL);
        uploadSingleQuadSection(driver, 0, 1, 0, 0, 1L, VesselChunkRenderDriver.PASS_SOLID,
                VesselChunkRenderDriver.FACE_EAST, VesselChunkRenderDriver.CAVE_VIS_ALL);

        // Camera at (200, 8, 8) looking +X (yaw = -90) -> region [0..128] is strictly behind camera.
        float[] planes = new float[24];
        check(VesselAotRuntime.frustumFromCameraPose(-90.0f, 0.0f, 70.0f, 16.0f / 9.0f, 0.05f, 512.0f, planes),
                "frustum built");
        float[] id = identity4x4();
        RenderStats stats = new RenderStats();
        check(driver.renderPass(0, VesselChunkRenderDriver.PASS_SOLID,
                200.0d, 8.0d, 8.0d, id, id, planes, null, stats), "renderPass handled when culled");
        checkEq(1, stats.regionsCulled, "region behind camera culled in 1 coarse check");
        checkEq(0, stats.regionsVisible, "zero visible regions");
        checkEq(0, stats.sectionsFrustumCulled, "sections skipped without per-section test");
        checkEq(0, stats.drawCalls, "zero draw calls when region culled");
        checkEq(0, gl.mdiDrawCalls, "zero GL draws");

        driver.destroy(gl);
        assertZeroGlLeaks(gl, "testRegionBehindCameraCoarseFrustumCull");
    }

    private static void testCaveGraphOcclusionCullSealedAndOpen() {
        FakeTerrainGl gl = new FakeTerrainGl(true, true);
        VesselChunkRenderDriver driver = new VesselChunkRenderDriver(gl);

        // Camera at (8, 8, 8) in section (0,0,0), looking +X (yaw = -90).
        // Wall at (1,0,0) with caveVisMask36 == 0 seals line of sight to (2,0,0).
        uploadSingleQuadSection(driver, 0, 1, 0, 0, 1L, VesselChunkRenderDriver.PASS_SOLID,
                VesselChunkRenderDriver.FACE_WEST, VesselChunkRenderDriver.CAVE_VIS_NONE);
        uploadSingleQuadSection(driver, 0, 2, 0, 0, 1L, VesselChunkRenderDriver.PASS_SOLID,
                VesselChunkRenderDriver.FACE_WEST, VesselChunkRenderDriver.CAVE_VIS_ALL);
        // Also place an unoccluded side section at (1,0,1) which BFS reaches via (0,0,0)->(0,0,1)->(1,0,1).
        uploadSingleQuadSection(driver, 0, 1, 0, 1, 1L, VesselChunkRenderDriver.PASS_SOLID,
                VesselChunkRenderDriver.FACE_WEST, VesselChunkRenderDriver.CAVE_VIS_ALL);

        float[] planes = new float[24];
        VesselAotRuntime.frustumFromCameraPose(-90.0f, 0.0f, 110.0f, 1.5f, 0.05f, 512.0f, planes);
        float[] id = identity4x4();
        RenderStats stats = new RenderStats();

        check(driver.renderPass(0, VesselChunkRenderDriver.PASS_SOLID,
                8.0d, 8.0d, 8.0d, id, id, planes, null, stats), "cave cull renderPass");
        checkEq(1, stats.sectionsCaveCulled, "section (2,0,0) culled behind sealed wall (1,0,0)");
        checkEq(2, stats.sectionsVisible, "wall (1,0,0) and side (1,0,1) remain visible");
        checkEq(2, stats.quadsDrawn, "only 2 quads drawn");

        // Opening WEST -> EAST on (1,0,0) exposes (2,0,0).
        long openWE = VesselChunkRenderDriver.caveVisBit(
                VesselChunkRenderDriver.FACE_WEST, VesselChunkRenderDriver.FACE_EAST);
        uploadSingleQuadSection(driver, 0, 1, 0, 0, 2L, VesselChunkRenderDriver.PASS_SOLID,
                VesselChunkRenderDriver.FACE_WEST, openWE);
        check(driver.renderPass(0, VesselChunkRenderDriver.PASS_SOLID,
                8.0d, 8.0d, 8.0d, id, id, planes, null, stats), "open tunnel renderPass");
        checkEq(0, stats.sectionsCaveCulled, "no sections cave-culled once WEST->EAST is open");
        checkEq(3, stats.sectionsVisible, "all 3 sections visible");

        // Zero-vertex sealed underground stone section at (1,0,0) still culls (2,0,0).
        check(driver.uploadSection(0, 1, 0, 0, 3L, ByteBuffer.allocateDirect(0),
                new int[VesselChunkRenderDriver.BUCKET_COUNT], new int[VesselChunkRenderDriver.BUCKET_COUNT], VesselChunkRenderDriver.CAVE_VIS_NONE), "empty sealed upload");
        check(driver.renderPass(0, VesselChunkRenderDriver.PASS_SOLID,
                8.0d, 8.0d, 8.0d, id, id, planes, null, stats), "empty sealed renderPass");
        checkEq(1, stats.sectionsCaveCulled, "zero-vertex sealed section still culls (2,0,0)");
        checkEq(1, stats.sectionsVisible, "only (1,0,1) visible");

        // Removing the sealed wall restores visibility of (2,0,0).
        check(driver.removeSection(0, 1, 0, 0), "remove sealed section");
        check(driver.renderPass(0, VesselChunkRenderDriver.PASS_SOLID,
                8.0d, 8.0d, 8.0d, id, id, planes, null, stats), "unsealed renderPass");
        checkEq(0, stats.sectionsCaveCulled, "zero cave-culled after wall removal");
        checkEq(2, stats.sectionsVisible, "both (2,0,0) and (1,0,1) visible");

        driver.destroy(gl);
        assertZeroGlLeaks(gl, "testCaveGraphOcclusionCullSealedAndOpen");
    }

    private static void testLargeCoordinateCameraRelativeRegionOrigin() {
        FakeTerrainGl gl = new FakeTerrainGl(true, true);
        VesselChunkRenderDriver driver = new VesselChunkRenderDriver(gl);

        double camX = 12_345_678.25d;
        double camY = 64.5d;
        double camZ = -9_876_543.75d;
        int sx = (int) Math.floor(camX / 16.0d);
        int sy = (int) Math.floor(camY / 16.0d);
        int sz = (int) Math.floor(camZ / 16.0d);
        int rx = VesselChunkRenderDriver.regionX(sx);
        int ry = VesselChunkRenderDriver.regionY(sy);
        int rz = VesselChunkRenderDriver.regionZ(sz);

        // Sanity check that naive float32 subtraction would actually lose the 0.25 fraction!
        float naiveX = (float) ((long) rx * 128L) - (float) camX;
        double exactX = (double) ((long) rx * 128L) - camX;
        double exactY = (double) ((long) ry * 64L) - camY;
        double exactZ = (double) ((long) rz * 128L) - camZ;
        check(Math.abs(naiveX - exactX) >= 0.2d, "naive float32 loses sub-block precision at 12.3M");

        uploadSingleQuadSection(driver, 0, sx, sy, sz, 1L, VesselChunkRenderDriver.PASS_SOLID,
                VesselChunkRenderDriver.FACE_UP, VesselChunkRenderDriver.CAVE_VIS_ALL);

        float[] id = identity4x4();
        float[] openPlanes = new float[24];
        check(driver.renderPass(0, VesselChunkRenderDriver.PASS_SOLID,
                camX, camY, camZ, id, id, openPlanes), "far-coord renderPass");

        float[] uploaded = gl.lastUniform3f("u_RegionOrigin");
        check(uploaded != null, "u_RegionOrigin uploaded");
        check(Math.abs(uploaded[0] - (float) exactX) < 1.0e-6f,
                "u_RegionOrigin.x exact: got=" + uploaded[0] + " expected=" + (float) exactX);
        check(Math.abs(uploaded[1] - (float) exactY) < 1.0e-6f,
                "u_RegionOrigin.y exact: got=" + uploaded[1] + " expected=" + (float) exactY);
        check(Math.abs(uploaded[2] - (float) exactZ) < 1.0e-6f,
                "u_RegionOrigin.z exact: got=" + uploaded[2] + " expected=" + (float) exactZ);

        driver.destroy(gl);
        assertZeroGlLeaks(gl, "testLargeCoordinateCameraRelativeRegionOrigin");
    }

    private static void testFreeListCoalescingGrowCompactionAndStaleGeneration() {
        FakeTerrainGl gl = new FakeTerrainGl(true, true);
        VesselChunkRenderDriver driver = new VesselChunkRenderDriver(gl);
        driver.setInitialRegionVertices(64);
        driver.setAutoCompact(false);

        int[] first = new int[VesselChunkRenderDriver.BUCKET_COUNT];
        int[] count = new int[VesselChunkRenderDriver.BUCKET_COUNT];
        count[0] = 8; // 8 vertices (2 quads) per section.

        // Upload A, B, C, D (32 of 64 vertices used).
        driver.uploadSection(0, 0, 0, 0, 5L, makePackedVertices(8, (byte) 0xA1, 0),
                first, count, VesselChunkRenderDriver.CAVE_VIS_ALL);
        driver.uploadSection(0, 1, 0, 0, 5L, makePackedVertices(8, (byte) 0xB2, 1),
                first, count, VesselChunkRenderDriver.CAVE_VIS_ALL);
        driver.uploadSection(0, 2, 0, 0, 5L, makePackedVertices(8, (byte) 0xC3, 2),
                first, count, VesselChunkRenderDriver.CAVE_VIS_ALL);
        driver.uploadSection(0, 3, 0, 0, 5L, makePackedVertices(8, (byte) 0xD4, 3),
                first, count, VesselChunkRenderDriver.CAVE_VIS_ALL);

        // Stale generation rejection (< 5 rejected, == 5 and > 5 accepted).
        check(!driver.uploadSection(0, 0, 0, 0, 4L, makePackedVertices(8, (byte) 0xFF, 0),
                first, count, VesselChunkRenderDriver.CAVE_VIS_ALL), "gen 4 rejected (< 5)");
        checkEq(1L, driver.staleUploadsRejected(), "staleUploadsRejected == 1");
        GpuRegion region = driver.region(0, 0, 0, 0);
        checkEq((byte) 0xA1, gl.buffers.get(Integer.valueOf(region.vboId()))[0], "stale upload did not overwrite bytes");
        check(driver.uploadSection(0, 0, 0, 0, 6L, makePackedVertices(8, (byte) 0xA6, 0),
                first, count, VesselChunkRenderDriver.CAVE_VIS_ALL), "gen 6 accepted");

        // Coalescing check: remove A (0..8) and C (16..24) -> spans [0,8], [16,8], [32,32].
        driver.removeSection(0, 0, 0, 0);
        driver.removeSection(0, 2, 0, 0);
        checkEq(3, region.freeSpanCount(), "3 disjoint free spans after removing A and C");
        // Remove B (8..16) -> coalesces left & right into [0,24], leaving [0,24], [32,32].
        driver.removeSection(0, 1, 0, 0);
        checkEq(2, region.freeSpanCount(), "2 free spans after coalescing A+B+C");
        FreeSpan span0 = region.freeSpan(0);
        checkEq(0, span0.firstVertex, "coalesced span0 starts at 0");
        checkEq(24, span0.vertexCount, "coalesced span0 length == 24");

        // Remove D -> empty region deleted immediately (0 live region VBO/VAO).
        driver.removeSection(0, 3, 0, 0);
        checkEq(0, driver.activeRegionCount(), "empty region removed");
        checkEq(0, gl.vaos.size(), "empty region VAO deleted");
        checkEq(1, gl.buffers.size(), "only shared EBO remains");

        // Fragmentation & manual compaction: fill all 64 vertices (8 x 8), delete 0, 2, 4, 6 -> 4 holes of 8.
        // free = 32, largest = 8 -> fragmentation = 1 - 8/32 = 0.75 > 0.35.
        // Use generation 10 (> removed gen 5/6 watermark) so reload is accepted after unload.
        for (int i = 0; i < 8; i++) {
            check(driver.uploadSection(0, i, 0, 0, 10L, makePackedVertices(8, (byte) (0x30 + i), i),
                    first, count, VesselChunkRenderDriver.CAVE_VIS_ALL), "reload sec " + i + " gen 10");
        }
        region = driver.region(0, 0, 0, 0);
        for (int i = 0; i < 8; i += 2) {
            driver.removeSection(0, i, 0, 0);
        }
        checkEq(4, region.freeSpanCount(), "4 alternating holes");
        check(region.fragmentationRatio() > VesselChunkRenderDriver.COMPACTION_FRAGMENTATION_THRESHOLD,
                "fragmentation > 0.35 (got " + region.fragmentationRatio() + ")");
        int oldVbo = region.vboId();
        int copiesBefore = gl.copyBufferSubDataCalls;
        check(driver.compactRegion(0, 0, 0, 0, VesselChunkRenderDriver.COMPACTION_FRAGMENTATION_THRESHOLD),
                "compactRegion returns true");
        checkEq(1, region.freeSpanCount(), "compacted region has 1 free span");
        check(region.fragmentationRatio() == 0.0f, "compacted fragmentation == 0.0");
        check(gl.copyBufferSubDataCalls > copiesBefore, "compaction used copyBufferSubData");
        check(region.vboId() != oldVbo, "compaction allocated new VBO");
        check(!gl.buffers.containsKey(Integer.valueOf(oldVbo)), "old VBO deleted after compaction");
        checkEq(1L, driver.totalCompactionCount(), "totalCompactionCount == 1");
        // Surviving odd sections (1, 3, 5, 7) packed tightly at 0, 8, 16, 24 with exact bytes preserved!
        byte[] compactedBytes = gl.buffers.get(Integer.valueOf(region.vboId()));
        checkEq((byte) 0x31, compactedBytes[0], "surviving sec 1 tag intact");
        checkEq((byte) 0x33, compactedBytes[8 * 20], "surviving sec 3 tag intact");
        checkEq((byte) 0x35, compactedBytes[16 * 20], "surviving sec 5 tag intact");
        checkEq((byte) 0x37, compactedBytes[24 * 20], "surviving sec 7 tag intact");

        // Geometric VBO grow via copyBufferSubData (used 32, upload 48 -> needs 80 -> cap 128).
        int[] bigCount = new int[VesselChunkRenderDriver.BUCKET_COUNT];
        bigCount[0] = 48;
        int preGrowCopies = gl.copyBufferSubDataCalls;
        check(driver.uploadSection(0, 0, 1, 0, 1L, makePackedVertices(48, (byte) 0x7E, 64),
                new int[VesselChunkRenderDriver.BUCKET_COUNT], bigCount, VesselChunkRenderDriver.CAVE_VIS_ALL), "grow upload succeeds");
        checkEq(128, region.capacityVertices(), "capacity doubled from 64 to 128");
        checkEq(80, region.usedVertices(), "used vertices == 80");
        checkEq(1L, driver.totalGrowCount(), "totalGrowCount == 1");
        check(gl.copyBufferSubDataCalls > preGrowCopies, "grow used copyBufferSubData");
        byte[] grownBytes = gl.buffers.get(Integer.valueOf(region.vboId()));
        checkEq((byte) 0x31, grownBytes[0], "grown sec 1 tag preserved");
        checkEq((byte) 0x7E, grownBytes[32 * 20], "newly uploaded sec tag present");

        // Auto-compact on upload when fragmentation > 35%.
        driver.setAutoCompact(true);
        driver.removeSection(0, 1, 0, 0);
        driver.removeSection(0, 5, 0, 0);
        driver.removeSection(0, 7, 0, 0);
        // Remove the big section too and build fresh holes in a new region (0, 0, 1).
        driver.setInitialRegionVertices(64);
        for (int i = 0; i < 6; i++) {
            driver.uploadSection(0, i, 0, 8, 1L, makePackedVertices(8, (byte) (0x50 + i), i),
                    first, count, VesselChunkRenderDriver.CAVE_VIS_ALL);
        }
        driver.removeSection(0, 0, 0, 8);
        driver.removeSection(0, 2, 0, 8);
        driver.removeSection(0, 4, 0, 8);
        GpuRegion rAuto = driver.region(0, 0, 0, 1);
        check(rAuto.fragmentationRatio() > 0.35f, "rAuto fragmented before auto-compact upload");
        long compactionsBefore = driver.totalCompactionCount();
        driver.uploadSection(0, 6, 0, 8, 1L, makePackedVertices(8, (byte) 0x59, 6),
                first, count, VesselChunkRenderDriver.CAVE_VIS_ALL);
        checkEq(compactionsBefore + 1L, driver.totalCompactionCount(), "auto-compact fired on upload");
        checkEq(1, rAuto.freeSpanCount(), "rAuto has 1 free span after auto-compact");

        // Empty-section upload rejects stale older generation.
        check(driver.uploadSection(0, 0, 0, 8, 10L, ByteBuffer.allocateDirect(0),
                new int[VesselChunkRenderDriver.BUCKET_COUNT], new int[VesselChunkRenderDriver.BUCKET_COUNT], VesselChunkRenderDriver.CAVE_VIS_ALL), "empty gen 10 accepted");
        check(!driver.uploadSection(0, 0, 0, 8, 9L, makePackedVertices(8, (byte) 0x99, 0),
                first, count, VesselChunkRenderDriver.CAVE_VIS_ALL), "stale gen 9 rejected after empty gen 10");

        // Heap ByteBuffer upload fallback (non-direct) writes exact bytes and preserves position/limit.
        ByteBuffer heapBuf = ByteBuffer.allocate(8 * 20).order(ByteOrder.LITTLE_ENDIAN);
        heapBuf.put(0, (byte) 0x42);
        heapBuf.put(8 * 20 - 1, (byte) 0x24);
        check(driver.uploadSection(0, 7, 0, 8, 1L, heapBuf, first, count, VesselChunkRenderDriver.CAVE_VIS_ALL),
                "heap ByteBuffer upload succeeds");
        checkEq(0, heapBuf.position(), "heap buffer position preserved");
        checkEq(8 * 20, heapBuf.limit(), "heap buffer limit preserved");

        driver.destroy(gl);
        assertZeroGlLeaks(gl, "testFreeListCoalescingGrowCompactionAndStaleGeneration");
    }

    private static void testChunkUnloadWorldUnloadAndDestroyZeroLeaks() {
        FakeTerrainGl gl = new FakeTerrainGl(true, true);
        VesselChunkRenderDriver driver = new VesselChunkRenderDriver(gl);

        // Column (2, 3) spanning 3 vertical regions (sy = -1, 0, 4).
        uploadSingleQuadSection(driver, 0, 2, -1, 3, 1L, 0, 0, VesselChunkRenderDriver.CAVE_VIS_ALL);
        uploadSingleQuadSection(driver, 0, 2, 0, 3, 1L, 0, 0, VesselChunkRenderDriver.CAVE_VIS_ALL);
        uploadSingleQuadSection(driver, 0, 2, 4, 3, 1L, 0, 0, VesselChunkRenderDriver.CAVE_VIS_ALL);
        // Neighbor column (3, 3) in sy = 0 stays alive.
        uploadSingleQuadSection(driver, 0, 3, 0, 3, 1L, 0, 0, VesselChunkRenderDriver.CAVE_VIS_ALL);
        // Second dimension (-1).
        uploadSingleQuadSection(driver, -1, 0, 0, 0, 1L, 0, 0, VesselChunkRenderDriver.CAVE_VIS_ALL);

        int removed = driver.onChunkUnload(0, 2, 3);
        checkEq(3, removed, "onChunkUnload removed 3 sections in column (2,3)");
        check(driver.region(0, 0, -1, 0) == null, "region ry=-1 freed");
        check(driver.region(0, 0, 1, 0) == null, "region ry=1 freed");
        check(driver.region(0, 0, 0, 0) != null, "region ry=0 kept for neighbor column");
        checkEq(1, driver.region(0, 0, 0, 0).sectionCount(), "neighbor section kept");

        // Render once so built-in shader program and indirect buffer are allocated.
        float[] id = identity4x4();
        driver.renderPass(0, 0, 0, 0, 0, id, id, new float[24]);
        check(driver.builtInProgramId() > 0, "built-in program allocated");

        driver.onWorldUnload(0, gl);
        checkEq(1, driver.activeRegionCount(), "only dim -1 region remains after dim 0 unload");
        driver.onWorldUnload(-1, gl);
        checkEq(0, driver.activeRegionCount(), "zero active regions after all dims unloaded");
        checkEq(0, driver.activeSectionCount(), "zero active sections");
        checkEq(0, gl.vaos.size(), "zero VAOs after world unload");

        driver.destroy(gl);
        assertZeroGlLeaks(gl, "testChunkUnloadWorldUnloadAndDestroyZeroLeaks");
        checkEq(0, driver.builtInProgramId(), "built-in program cleared");
        checkEq(0, driver.sharedEboId(), "shared EBO cleared");
    }

    private static void testExceptionSafetyAndGlStateRestoreOnThrow() {
        FakeTerrainGl gl = new FakeTerrainGl(true, true);
        VesselChunkRenderDriver driver = new VesselChunkRenderDriver(gl);
        uploadSingleQuadSection(driver, 0, 0, 0, 0, 1L, 0, 1, VesselChunkRenderDriver.CAVE_VIS_ALL);

        // Pre-populate distinctive caller bindings.
        gl.currentProgram = 501;
        gl.boundVao = 502;
        gl.boundArrayBuffer = 503;
        gl.boundElementArrayBuffer = 504;
        gl.boundIndirectBuffer = 505;
        gl.activeTexture = VesselChunkRenderDriver.GL_TEXTURE0 + 1;
        gl.boundTextures2D.put(Integer.valueOf(VesselChunkRenderDriver.GL_TEXTURE0), Integer.valueOf(600));
        gl.boundTextures2D.put(Integer.valueOf(VesselChunkRenderDriver.GL_TEXTURE0 + 2), Integer.valueOf(602));
        gl.throwOnDraw = true;
        gl.throwOnRestoreArrayBuffer = true;

        float[] id = identity4x4();
        RuntimeException caught = null;
        try {
            driver.renderPass(0, 0, 8, 8, 8, id, id, new float[24], null, 700, 702, null, null);
        } catch (RuntimeException ex) {
            caught = ex;
        }
        check(caught != null, "primary draw exception propagated");
        check(caught != null && caught.getSuppressed().length == 1,
                "restore failure attached as suppressed exception");
        checkEq(501, gl.currentProgram, "GL_CURRENT_PROGRAM restored on throw");
        checkEq(502, gl.boundVao, "GL_VERTEX_ARRAY_BINDING restored on throw");
        checkEq(504, gl.boundElementArrayBuffer, "GL_ELEMENT_ARRAY_BUFFER_BINDING restored on throw");
        checkEq(505, gl.boundIndirectBuffer, "GL_DRAW_INDIRECT_BUFFER_BINDING restored on throw");
        checkEq(VesselChunkRenderDriver.GL_TEXTURE0 + 1, gl.activeTexture, "GL_ACTIVE_TEXTURE restored");
        checkEq(Integer.valueOf(600), gl.boundTextures2D.get(Integer.valueOf(VesselChunkRenderDriver.GL_TEXTURE0)),
                "texture unit 0 restored");
        checkEq(Integer.valueOf(602), gl.boundTextures2D.get(Integer.valueOf(VesselChunkRenderDriver.GL_TEXTURE0 + 2)),
                "texture unit 2 restored");

        // Normal throw without restore error restores GL_ARRAY_BUFFER_BINDING too.
        gl.throwOnRestoreArrayBuffer = false;
        gl.boundArrayBuffer = 503;
        try {
            driver.renderPass(0, 0, 8, 8, 8, id, id, new float[24]);
        } catch (RuntimeException expected) {
            check(expected.getMessage().contains("draw"), "expected draw failure message");
        }
        checkEq(503, gl.boundArrayBuffer, "GL_ARRAY_BUFFER_BINDING restored on throw");

        gl.throwOnDraw = false;
        driver.destroy(gl);
        assertZeroGlLeaks(gl, "testExceptionSafetyAndGlStateRestoreOnThrow");
    }

    private static void testSortingOrderAlphaCutoffsAndFogUniforms() {
        FakeTerrainGl gl = new FakeTerrainGl(true, true);
        VesselChunkRenderDriver driver = new VesselChunkRenderDriver(gl);

        // Upload far (sx=4) first so sliceFirstVertex=0, then near (sx=1) so sliceFirstVertex=4.
        uploadSingleQuadSection(driver, 0, 4, 0, 0, 1L, VesselChunkRenderDriver.PASS_SOLID,
                VesselChunkRenderDriver.FACE_WEST, VesselChunkRenderDriver.CAVE_VIS_ALL);
        uploadSingleQuadSection(driver, 0, 1, 0, 0, 1L, VesselChunkRenderDriver.PASS_SOLID,
                VesselChunkRenderDriver.FACE_WEST, VesselChunkRenderDriver.CAVE_VIS_ALL);

        float[] id = identity4x4();
        float[] openPlanes = new float[24];
        FogParams fog = new FogParams();
        fog.set(16.0f, 96.0f, VesselChunkRenderDriver.FOG_SHAPE_CYLINDRICAL, 0.7f, 0.8f, 0.9f, 1.0f);

        driver.renderPass(0, VesselChunkRenderDriver.PASS_SOLID, 0, 8, 8, id, id, openPlanes,
                fog, 0, 0, null, null);
        checkEq(2, gl.lastMdiCommands.size(), "2 solid commands");
        checkEq(4, gl.lastMdiCommands.get(0).baseVertex, "solid sorts front-to-back (near baseVertex=4 first)");
        checkEq(0, gl.lastMdiCommands.get(1).baseVertex, "solid sorts front-to-back (far baseVertex=0 second)");
        check(Math.abs(gl.lastUniform1f("u_AlphaCutoff") - 0.0f) < 1e-6f, "solid alpha cutoff 0.0");
        check(Math.abs(gl.lastUniform1f("u_FogStart") - 16.0f) < 1e-6f, "u_FogStart");
        check(Math.abs(gl.lastUniform1f("u_FogEnd") - 96.0f) < 1e-6f, "u_FogEnd");
        checkEq(VesselChunkRenderDriver.FOG_SHAPE_CYLINDRICAL, gl.lastUniform1i("u_FogShape"), "u_FogShape");

        // Cutout (0.1) and CutoutMipped (0.5).
        driver.renderPass(0, VesselChunkRenderDriver.PASS_CUTOUT, 0, 8, 8, id, id, openPlanes);
        check(Math.abs(gl.lastUniform1f("u_AlphaCutoff") - 0.1f) < 1e-6f, "cutout alpha cutoff 0.1");
        driver.renderPass(0, VesselChunkRenderDriver.PASS_CUTOUT_MIPPED, 0, 8, 8, id, id, openPlanes);
        check(Math.abs(gl.lastUniform1f("u_AlphaCutoff") - 0.5f) < 1e-6f, "cutout_mipped alpha cutoff 0.5");

        // Translucent sorts back-to-front (far before near).
        uploadSingleQuadSection(driver, 0, 1, 1, 0, 1L, VesselChunkRenderDriver.PASS_TRANSLUCENT,
                VesselChunkRenderDriver.FACE_WEST, VesselChunkRenderDriver.CAVE_VIS_ALL); // baseVertex 8
        uploadSingleQuadSection(driver, 0, 5, 1, 0, 1L, VesselChunkRenderDriver.PASS_TRANSLUCENT,
                VesselChunkRenderDriver.FACE_WEST, VesselChunkRenderDriver.CAVE_VIS_ALL); // baseVertex 12
        driver.renderPass(0, VesselChunkRenderDriver.PASS_TRANSLUCENT, 0, 24, 8, id, id, openPlanes);
        checkEq(2, gl.lastMdiCommands.size(), "2 translucent commands");
        checkEq(12, gl.lastMdiCommands.get(0).baseVertex, "translucent sorts back-to-front (far first)");
        checkEq(8, gl.lastMdiCommands.get(1).baseVertex, "translucent sorts back-to-front (near second)");
        check(Math.abs(gl.lastUniform1f("u_AlphaCutoff") - 0.0f) < 1e-6f, "translucent alpha cutoff 0.0");

        // Static u_ChunkOffsets[255] was populated once with (112, 48, 112).
        float[] off255 = gl.lastUniform3f("u_ChunkOffsets[255]");
        check(off255 != null, "u_ChunkOffsets[255] uploaded");
        check(Math.abs(off255[0] - 112.0f) < 1e-6f
                && Math.abs(off255[1] - 48.0f) < 1e-6f
                && Math.abs(off255[2] - 112.0f) < 1e-6f, "u_ChunkOffsets[255] == (112,48,112)");

        driver.destroy(gl);
        assertZeroGlLeaks(gl, "testSortingOrderAlphaCutoffsAndFogUniforms");
    }

    private static void testShaderGbufferBridgePassthrough() {
        FakeTerrainGl gl = new FakeTerrainGl(true, true);
        VesselChunkRenderDriver driver = new VesselChunkRenderDriver(gl);
        uploadSingleQuadSection(driver, 0, 0, 0, 0, 1L, VesselChunkRenderDriver.PASS_SOLID,
                VesselChunkRenderDriver.FACE_UP, VesselChunkRenderDriver.CAVE_VIS_ALL);

        ShaderGbufferBridge bridge = new ShaderGbufferBridge(new NoopGbufferGl());
        bridge.setEnabled(true);
        bridge.setStageProgram(ShaderGbufferBridge.STAGE_GBUFFERS_TERRAIN, 77);
        bridge.setStageProgram(ShaderGbufferBridge.STAGE_GBUFFERS_WATER, 88);

        // Default (shaderPackVertexAdapterCompatible == false): decline active external programs
        // with 0 GL draws so vanilla chunk rendering feeds standard shaderpacks cleanly.
        check(!driver.isShaderPackVertexAdapterCompatible(), "adapter compat defaults to false");
        RenderStats stats = new RenderStats();
        float[] id = identity4x4();
        gl.currentProgram = 77;
        gl.resetDrawCounters();
        gl.useProgramCalls = 0;
        check(!driver.renderPass(0, VesselChunkRenderDriver.PASS_SOLID, 0, 8, 0, id, id,
                new float[24], bridge, stats), "declines active external terrain program without adapter");
        checkEq(0, stats.drawCalls, "0 draw calls when declining external terrain program");
        checkEq(0, gl.mdiDrawCalls + gl.mdebvDrawCalls + gl.debvDrawCalls, "0 GL draws on decline");
        check(!stats.usedExternalProgram, "usedExternalProgram false on decline");
        checkEq(0, gl.useProgramCalls, "did not switch program on decline");

        bridge.beginFrame();
        gl.currentProgram = 0;
        gl.resetDrawCounters();
        gl.useProgramCalls = 0;
        check(!driver.renderPass(0, VesselChunkRenderDriver.PASS_TRANSLUCENT, 0, 8, 0, id, id,
                new float[24], bridge, stats), "declines in-frame external water program without adapter");
        checkEq(0, gl.mdiDrawCalls + gl.mdebvDrawCalls + gl.debvDrawCalls, "0 GL draws on water decline");
        checkEq(0, gl.useProgramCalls, "did not bind external water program on decline");
        bridge.endFrame();

        // Opt-in compatible FastTerrainVertex vertex adapter enables passthrough/binding.
        driver.setShaderPackVertexAdapterCompatible(true);
        check(driver.isShaderPackVertexAdapterCompatible(), "adapter compat enabled");

        // Case 1: external gbuffers_terrain program (77) already active -> skip glUseProgram.
        gl.currentProgram = 77;
        gl.useProgramCalls = 0;
        check(driver.renderPass(0, VesselChunkRenderDriver.PASS_SOLID, 0, 8, 0, id, id,
                new float[24], bridge, stats), "passthrough renderPass");
        check(stats.usedExternalProgram, "usedExternalProgram true");
        checkEq(0, gl.useProgramCalls, "did not replace already-active external program");
        checkEq(77, gl.currentProgram, "program 77 remains active");

        // Case 2: inside frame with program 0 -> binds bridge's 88 for translucent, restores 0 in finally.
        bridge.beginFrame();
        gl.currentProgram = 0;
        gl.useProgramCalls = 0;
        gl.boundProgramsHistory.clear();
        check(driver.renderPass(0, VesselChunkRenderDriver.PASS_TRANSLUCENT, 0, 8, 0, id, id,
                new float[24], bridge, stats), "bridge water pass");
        check(stats.usedExternalProgram, "usedExternalProgram true for water");
        check(gl.boundProgramsHistory.contains(Integer.valueOf(88)), "bound water program 88");
        checkEq(0, gl.currentProgram, "restored program 0 in finally");
        bridge.endFrame();

        // Case 3: bridge disabled -> uses built-in Vessel program.
        bridge.setEnabled(false);
        gl.currentProgram = 0;
        check(driver.renderPass(0, VesselChunkRenderDriver.PASS_SOLID, 0, 8, 0, id, id,
                new float[24], bridge, stats), "built-in when bridge disabled");
        check(!stats.usedExternalProgram, "usedExternalProgram false when disabled");
        check(driver.builtInProgramId() > 0, "built-in program compiled");

        driver.destroy(gl);
        assertZeroGlLeaks(gl, "testShaderGbufferBridgePassthrough");
    }

    private static void testGlslShaderSourceSanityAndVersionFallback() {
        int[] versions = {
                VesselChunkRenderDriver.GLSL_430,
                VesselChunkRenderDriver.GLSL_410,
                VesselChunkRenderDriver.GLSL_330
        };
        for (int i = 0; i < versions.length; i++) {
            int ver = versions[i];
            String vs = VesselChunkRenderDriver.vertexShaderSource(ver);
            String fs = VesselChunkRenderDriver.fragmentShaderSource(ver);
            String expectedLine1 = "#version " + ver + " core";
            checkEq(expectedLine1, firstLine(vs), "vs " + ver + " line 1");
            checkEq(expectedLine1, firstLine(fs), "fs " + ver + " line 1");
            check(vs.contains("u_ChunkOffsets[256]"), "vs " + ver + " declares u_ChunkOffsets[256]");
            check(vs.contains("u_RegionOrigin"), "vs " + ver + " declares u_RegionOrigin");
            check(vs.contains("u_ModelView") && vs.contains("u_Projection"), "vs " + ver + " matrices");
            check(vs.contains("layout(location = 0)") && vs.contains("layout(location = 4)"),
                    "vs " + ver + " attribute locations 0..4");
            check(!vs.contains("gl_DrawID") && !vs.contains("gl_BaseInstance"),
                    "vs " + ver + " avoids gl_DrawID/gl_BaseInstance");
            check(!vs.contains("layout(binding =") && !fs.contains("layout(binding ="),
                    "shaders " + ver + " avoid GL 4.2 layout(binding)");
            check(fs.contains("u_AlphaCutoff"), "fs " + ver + " declares u_AlphaCutoff");
            check(fs.contains("u_BlockAtlas") && fs.contains("u_Lightmap"), "fs " + ver + " samplers");
            check(fs.contains("u_FogStart") && fs.contains("u_FogEnd") && fs.contains("u_FogShape")
                    && fs.contains("u_FogColor"), "fs " + ver + " fog uniforms");
        }

        // Fallback chain: reject 430 -> picks 410.
        FakeTerrainGl gl = new FakeTerrainGl(true, true);
        gl.rejectShaderVersion = "#version 430 core";
        VesselChunkRenderDriver driver = new VesselChunkRenderDriver(gl);
        uploadSingleQuadSection(driver, 0, 0, 0, 0, 1L, 0, 1, VesselChunkRenderDriver.CAVE_VIS_ALL);
        float[] id = identity4x4();
        check(driver.renderPass(0, 0, 0, 0, 0, id, id, new float[24]), "fallback 430->410 succeeds");
        checkEq(VesselChunkRenderDriver.GLSL_410, driver.activeGlslVersion(), "fell back to GLSL 410");
        driver.destroy(gl);

        // Reject all shader versions -> returns false and restores saved GL program.
        gl.rejectAllShaders = true;
        gl.currentProgram = 42;
        uploadSingleQuadSection(driver, 0, 0, 0, 0, 1L, 0, 1, VesselChunkRenderDriver.CAVE_VIS_ALL);
        check(!driver.renderPass(0, 0, 0, 0, 0, id, id, new float[24]), "all shaders rejected returns false");
        checkEq(42, gl.currentProgram, "saved program restored on shader compile failure");
        driver.destroy(gl);
        assertZeroGlLeaks(gl, "testGlslShaderSourceSanityAndVersionFallback");
    }

    private static void testReflectiveLwjgl3AndLwjgl2Bindings() {
        HostDiagRing diag = new HostDiagRing();
        // On the plain JDK test classpath without LWJGL jars, bindAuto returns null cleanly.
        ClassLoader emptyLoader = new ClassLoader(null) { };
        check(TerrainGl.bindAuto(HostAbi.MC_1_21_1, emptyLoader, diag) == null, "bindAuto 1.21.1 null without jars");
        check(TerrainGl.bindAuto(HostAbi.MC_1_7_10, emptyLoader, diag) == null, "bindAuto 1.7.10 null without jars");

        StubGlStatic.reset();
        Lwjgl3TerrainGl gl3 = Lwjgl3TerrainGl.bindFromClasses(
                StubGlStatic.class, StubGlStatic.class, StubGlStatic.class, StubGlStatic.class,
                StubGlStatic.class, StubGlStatic.class, StubGlStatic.class, StubGlStatic.class,
                null, null, null, null, StubPointerBuffer.class, StubGlStatic.class,
                Boolean.TRUE, Boolean.TRUE, diag);
        check(gl3 != null, "Lwjgl3TerrainGl.bindFromClasses succeeds");
        check(gl3.isMdiSupported(), "gl3 MDI supported");
        check(gl3.isMultiBaseVertexSupported(), "gl3 MDEBV supported");
        int prog3 = gl3.createProgram(VesselChunkRenderDriver.VERTEX_SHADER_430,
                VesselChunkRenderDriver.FRAGMENT_SHADER_430);
        check(prog3 > 0, "gl3 createProgram succeeds");
        checkEq(0, StubGlStatic.liveShaders, "gl3 createProgram deletes temporary shaders");
        gl3.uniformMatrix4fv(1, false, identity4x4());
        gl3.multiDrawElementsBaseVertex(VesselChunkRenderDriver.GL_TRIANGLES,
                new int[] { 6 }, VesselChunkRenderDriver.GL_UNSIGNED_SHORT,
                new int[] { 0 }, new int[] { 4 }, 1);
        checkEq(1, StubGlStatic.mdebvCalls, "gl3 multiDrawElementsBaseVertex invoked via PointerBuffer");
        gl3.disableVertexAttribArray(5);
        gl3.vertexAttrib4f(5, 32000.0f, 0.0f, 0.0f, 0.0f);
        checkEq(1, StubGlStatic.disableAttrCalls, "gl3 disableVertexAttribArray invoked");
        checkEq(1, StubGlStatic.attrib4fCalls, "gl3 vertexAttrib4f invoked");
        check(StubGlStatic.lastAttrib4fX == 32000.0f && StubGlStatic.lastAttrib4fW == 0.0f,
                "gl3 vertexAttrib4f forwarded (32000,0,0,0)");
        gl3.deleteProgram(prog3);

        // Failed shader compile cleans up shader handles and returns 0.
        StubGlStatic.failCompile = true;
        checkEq(0, gl3.createProgram("bad", "bad"), "gl3 failed compile returns 0");
        checkEq(0, StubGlStatic.liveShaders, "gl3 failed compile deletes shaders");
        StubGlStatic.failCompile = false;

        // LWJGL 2 reflective bind using ARB fallback classes for VAO/CopyBuffer/DEBV.
        StubGlStatic.reset();
        Lwjgl2TerrainGl gl2 = Lwjgl2TerrainGl.bindFromClasses(
                StubGlStatic.class, StubGlStatic.class, StubGlStatic.class, StubGlStatic.class,
                StubGlStatic.class, null, null, null,
                StubGlStatic.class, StubGlStatic.class, StubGlStatic.class, null,
                StubGlStatic.class, Boolean.FALSE, diag);
        check(gl2 != null, "Lwjgl2TerrainGl.bindFromClasses succeeds");
        check(!gl2.isMdiSupported(), "gl2 MDI disabled when GL43/ARB absent");
        check(!gl2.isMultiBaseVertexSupported(), "gl2 MDEBV false");
        int prog2 = gl2.createProgram(VesselChunkRenderDriver.VERTEX_SHADER_330,
                VesselChunkRenderDriver.FRAGMENT_SHADER_330);
        check(prog2 > 0, "gl2 createProgram succeeds");
        gl2.uniformMatrix4fv(1, false, identity4x4());
        checkEq(1, StubGlStatic.mat4BufCalls, "gl2 uniformMatrix4fv uses FloatBuffer overload");
        gl2.multiDrawElementsBaseVertex(VesselChunkRenderDriver.GL_TRIANGLES,
                new int[] { 6, 12 }, VesselChunkRenderDriver.GL_UNSIGNED_SHORT,
                new int[] { 0, 0 }, new int[] { 0, 4 }, 2);
        checkEq(2, StubGlStatic.debvCalls, "gl2 multiDrawElementsBaseVertex loops drawElementsBaseVertex");
        gl2.disableVertexAttribArray(5);
        gl2.vertexAttrib4f(5, 0.0f, 0.0f, 0.0f, 0.0f);
        checkEq(1, StubGlStatic.disableAttrCalls, "gl2 disableVertexAttribArray invoked");
        checkEq(1, StubGlStatic.attrib4fCalls, "gl2 vertexAttrib4f invoked");
        gl2.deleteProgram(prog2);
        checkEq(0, StubGlStatic.liveShaders, "gl2 shaders cleaned up");
        checkEq(0, StubGlStatic.livePrograms, "gl2 programs cleaned up");

        // Dynamic CapProbe path (null overrides -> reads StubGlStatic.getCapabilities()).
        Lwjgl3TerrainGl gl3Probed = Lwjgl3TerrainGl.bindFromClasses(
                StubGlStatic.class, StubGlStatic.class, StubGlStatic.class, StubGlStatic.class,
                StubGlStatic.class, StubGlStatic.class, StubGlStatic.class, StubGlStatic.class,
                null, null, null, null, StubPointerBuffer.class, StubGlStatic.class,
                null, null, diag);
        check(gl3Probed != null && gl3Probed.isMdiSupported() && gl3Probed.isMultiBaseVertexSupported(),
                "gl3 CapProbe detects OpenGL43 and OpenGL32");
        gl3Probed.invalidateCapabilities();
        check(gl3Probed.isMdiSupported(), "gl3 CapProbe re-probes after invalidateCapabilities");
    }

    private static void testValidationErrorsAndMaxRegionGuard() {
        FakeTerrainGl gl = new FakeTerrainGl(true, true);
        VesselChunkRenderDriver driver = new VesselChunkRenderDriver(gl);
        expectThrows(IllegalArgumentException.class, "short bucketFirstVertex (23)",
                new Runnable() {
                    @Override public void run() {
                        driver.uploadSection(0, 0, 0, 0, 1L, ByteBuffer.allocateDirect(0),
                                new int[23], new int[VesselChunkRenderDriver.BUCKET_COUNT], 0L);
                    }
                });
        expectThrows(IllegalArgumentException.class, "short bucketFirstVertex (27)",
                new Runnable() {
                    @Override public void run() {
                        driver.uploadSection(0, 0, 0, 0, 1L, ByteBuffer.allocateDirect(0),
                                new int[27], new int[27], 0L);
                    }
                });
        expectThrows(IllegalArgumentException.class, "oversized bucketFirstVertex (29)",
                new Runnable() {
                    @Override public void run() {
                        driver.uploadSection(0, 0, 0, 0, 1L, ByteBuffer.allocateDirect(0),
                                new int[29], new int[29], 0L);
                    }
                });
        expectThrows(IllegalArgumentException.class, "mismatched legacy 24 vs 28 bucket lengths",
                new Runnable() {
                    @Override public void run() {
                        driver.uploadSection(0, 0, 0, 0, 1L, ByteBuffer.allocateDirect(0),
                                new int[24], new int[28], 0L);
                    }
                });
        expectThrows(IllegalArgumentException.class, "misaligned vertex buffer",
                new Runnable() {
                    @Override public void run() {
                        driver.uploadSection(0, 0, 0, 0, 1L, ByteBuffer.allocateDirect(21),
                                new int[VesselChunkRenderDriver.BUCKET_COUNT], new int[VesselChunkRenderDriver.BUCKET_COUNT], 0L);
                    }
                });
        expectThrows(IllegalArgumentException.class, "non-quad bucket count",
                new Runnable() {
                    @Override public void run() {
                        int[] c = new int[VesselChunkRenderDriver.BUCKET_COUNT];
                        c[0] = 3;
                        driver.uploadSection(0, 0, 0, 0, 1L, ByteBuffer.allocateDirect(80),
                                new int[VesselChunkRenderDriver.BUCKET_COUNT], c, 0L);
                    }
                });
        expectThrows(IllegalArgumentException.class, "bucket out of bounds",
                new Runnable() {
                    @Override public void run() {
                        int[] f = new int[VesselChunkRenderDriver.BUCKET_COUNT];
                        int[] c = new int[VesselChunkRenderDriver.BUCKET_COUNT];
                        f[0] = 4;
                        c[0] = 4;
                        driver.uploadSection(0, 0, 0, 0, 1L, ByteBuffer.allocateDirect(80), f, c, 0L);
                    }
                });
        expectThrows(IllegalArgumentException.class, "unsupported GLSL version",
                new Runnable() {
                    @Override public void run() {
                        VesselChunkRenderDriver.vertexShaderSource(120);
                    }
                });
        // Zero-vertex sealed section unloaded by onChunkUnload counts once and leaves 0 leaks.
        check(driver.uploadSection(0, 1, 2, 3, 1L, ByteBuffer.allocateDirect(0),
                new int[VesselChunkRenderDriver.BUCKET_COUNT], new int[VesselChunkRenderDriver.BUCKET_COUNT], VesselChunkRenderDriver.CAVE_VIS_NONE), "empty sealed upload");
        checkEq(1, driver.onChunkUnload(0, 1, 3), "onChunkUnload counts empty sealed section once");
        // Wide Y span (> 256) column purge path also avoids double-counting.
        check(driver.uploadSection(0, 2, -200, 4, 1L, ByteBuffer.allocateDirect(0),
                new int[VesselChunkRenderDriver.BUCKET_COUNT], new int[VesselChunkRenderDriver.BUCKET_COUNT], VesselChunkRenderDriver.CAVE_VIS_NONE), "wide-span low sealed");
        check(driver.uploadSection(0, 2, 200, 4, 1L, ByteBuffer.allocateDirect(0),
                new int[VesselChunkRenderDriver.BUCKET_COUNT], new int[VesselChunkRenderDriver.BUCKET_COUNT], VesselChunkRenderDriver.CAVE_VIS_NONE), "wide-span high sealed");
        checkEq(2, driver.onChunkUnload(0, 2, 4), "wide-span onChunkUnload counts each section once");
        // compactFragmentedRegions + invalidateProgramCache + null frustumPlanes derived from P*MV.
        driver.setInitialRegionVertices(64);
        driver.setAutoCompact(false);
        for (int i = 0; i < 6; i++) {
            uploadSingleQuadSection(driver, 0, i, 0, 0, 1L, 0, 1, VesselChunkRenderDriver.CAVE_VIS_ALL);
        }
        driver.removeSection(0, 0, 0, 0);
        driver.removeSection(0, 2, 0, 0);
        driver.removeSection(0, 4, 0, 0);
        checkEq(0, driver.compactFragmentedRegions(gl, 0, 0.99f), "no compact above threshold");
        float[] id = identity4x4();
        check(driver.renderPass(0, 0, 0, 0, 0, id, id, null), "renderPass with null frustumPlanes");
        int lookupsBefore = gl.totalCalls;
        driver.invalidateProgramCache();
        check(driver.renderPass(0, 0, 0, 0, 0, id, id, null), "renderPass after invalidateProgramCache");
        check(gl.totalCalls - lookupsBefore > 20, "invalidateProgramCache re-queried uniforms");
        driver.destroy(gl);
        assertZeroGlLeaks(gl, "testValidationErrorsAndMaxRegionGuard");
    }

    private static void testStrictCoreNoEboBindWithVaoZero() {
        FakeTerrainGl gl = new FakeTerrainGl(true, true);
        gl.forbidEboBindWithVaoZero = true;
        gl.boundVao = 0;
        gl.boundArrayBuffer = 99;
        VesselChunkRenderDriver driver = new VesselChunkRenderDriver(gl);

        int[] first = new int[VesselChunkRenderDriver.BUCKET_COUNT];
        int[] count = new int[VesselChunkRenderDriver.BUCKET_COUNT];
        count[0] = 4;
        ByteBuffer buf = makePackedVertices(4, (byte) 0x22, 0);
        check(driver.uploadSection(0, 0, 0, 0, 1L, buf, first, count, VesselChunkRenderDriver.CAVE_VIS_ALL),
                "initial upload with VAO 0 succeeds on strict Core GL");
        checkEq(0, gl.boundVao, "caller VAO 0 restored after upload");
        checkEq(99, gl.boundArrayBuffer, "caller GL_ARRAY_BUFFER restored after upload");
        checkEq(0, gl.eboBindWithVaoZeroCount, "zero GL_ELEMENT_ARRAY_BUFFER binds while VAO 0");

        // Grow shared EBO from u16 to u32 with a non-zero caller VAO: must not mutate caller VAO's EBO.
        FakeVao callerVao = new FakeVao();
        callerVao.boundEbo = 777;
        gl.vaos.put(Integer.valueOf(50), callerVao);
        gl.boundVao = 50;
        gl.boundElementArrayBuffer = 777;
        gl.boundArrayBuffer = 88;
        int u32Quads = VesselChunkRenderDriver.MAX_U16_QUADS + 1;
        int[] bigCount = new int[VesselChunkRenderDriver.BUCKET_COUNT];
        bigCount[0] = u32Quads * 4;
        ByteBuffer bigBuf = ByteBuffer.allocateDirect(bigCount[0] * 20).order(ByteOrder.LITTLE_ENDIAN);
        check(driver.uploadSection(0, 0, 0, 1, 1L, bigBuf, new int[VesselChunkRenderDriver.BUCKET_COUNT], bigCount,
                VesselChunkRenderDriver.CAVE_VIS_ALL), "EBO growth succeeds on strict Core GL");
        checkEq(50, gl.boundVao, "caller VAO 50 restored after growth");
        checkEq(777, callerVao.boundEbo, "caller VAO 50 EBO binding preserved across growth");
        checkEq(88, gl.boundArrayBuffer, "caller GL_ARRAY_BUFFER restored after growth");

        // renderPass with VAO 0 bound on entry must never rebind GL_ELEMENT_ARRAY_BUFFER in finally.
        gl.boundVao = 0;
        gl.boundElementArrayBuffer = 0;
        float[] id = identity4x4();
        check(driver.renderPass(0, 0, 8, 8, 8, id, id, new float[24]), "renderPass with VAO 0 succeeds");
        checkEq(0, gl.boundVao, "VAO 0 restored after renderPass");
        checkEq(0, gl.eboBindWithVaoZeroCount, "zero GL_ELEMENT_ARRAY_BUFFER binds while VAO 0 after renderPass");

        gl.vaos.remove(Integer.valueOf(50));
        driver.destroy(gl);
        assertZeroGlLeaks(gl, "testStrictCoreNoEboBindWithVaoZero");
    }

    private static void testUnloadGenerationWatermarksAndBoundedTombstones() {
        FakeTerrainGl gl = new FakeTerrainGl(true, true);
        VesselChunkRenderDriver driver = new VesselChunkRenderDriver(gl);
        int[] first = new int[VesselChunkRenderDriver.BUCKET_COUNT];
        int[] count = new int[VesselChunkRenderDriver.BUCKET_COUNT];
        count[0] = 4;

        // Upload gen 7, remove last section (region pruned), then stale gen 6 and duplicate gen 7 rejected.
        check(driver.uploadSection(0, 1, 2, 3, 7L, makePackedVertices(4, (byte) 0x71, 0),
                first, count, VesselChunkRenderDriver.CAVE_VIS_ALL), "upload gen 7");
        check(driver.removeSection(0, 1, 2, 3), "remove last section");
        checkEq(0, driver.activeRegionCount(), "region pruned after removing last section");
        check(!driver.uploadSection(0, 1, 2, 3, 6L, makePackedVertices(4, (byte) 0x61, 0),
                first, count, VesselChunkRenderDriver.CAVE_VIS_ALL), "stale gen 6 rejected after prune");
        check(!driver.uploadSection(0, 1, 2, 3, 7L, makePackedVertices(4, (byte) 0x72, 0),
                first, count, VesselChunkRenderDriver.CAVE_VIS_ALL), "duplicate gen 7 rejected after prune");
        checkEq(0, driver.activeRegionCount(), "stale upload did not recreate pruned region");
        check(driver.uploadSection(0, 1, 2, 3, 8L, makePackedVertices(4, (byte) 0x81, 0),
                first, count, VesselChunkRenderDriver.CAVE_VIS_ALL), "fresh gen 8 accepted after prune");

        // Column unload preserves per-section watermark (both normal and wide-span purge).
        check(driver.uploadSection(0, 1, 400, 3, 12L, makePackedVertices(4, (byte) 0x12, 0),
                first, count, VesselChunkRenderDriver.CAVE_VIS_ALL), "upload wide-span gen 12");
        checkEq(2, driver.onChunkUnload(0, 1, 3), "onChunkUnload removed both sections");
        check(!driver.uploadSection(0, 1, 2, 3, 7L, makePackedVertices(4, (byte) 0x07, 0),
                first, count, VesselChunkRenderDriver.CAVE_VIS_ALL), "stale gen 7 rejected after column unload");
        check(!driver.uploadSection(0, 1, 400, 3, 11L, makePackedVertices(4, (byte) 0x11, 0),
                first, count, VesselChunkRenderDriver.CAVE_VIS_ALL), "stale wide-span gen 11 rejected");

        // Unload before first upload records watermark and rejects older/equal generations.
        check(!driver.removeSection(0, 9, 0, 9, gl, 5L), "remove before first upload returns false");
        check(!driver.uploadSection(0, 9, 0, 9, 4L, makePackedVertices(4, (byte) 0x04, 0),
                first, count, VesselChunkRenderDriver.CAVE_VIS_ALL), "gen 4 rejected by pre-upload remove watermark");
        check(!driver.uploadSection(0, 9, 0, 9, 5L, makePackedVertices(4, (byte) 0x05, 0),
                first, count, VesselChunkRenderDriver.CAVE_VIS_ALL), "gen 5 rejected by pre-upload remove watermark");
        check(driver.uploadSection(0, 9, 0, 9, 6L, makePackedVertices(4, (byte) 0x06, 0),
                first, count, VesselChunkRenderDriver.CAVE_VIS_ALL), "gen 6 accepted after pre-upload watermark");

        // Column unload before first upload rejects stale jobs across any sy in that column.
        checkEq(0, driver.onChunkUnload(0, 20, 20, gl, 9L), "column unload before first upload returns 0");
        check(!driver.uploadSection(0, 20, 5, 20, 8L, makePackedVertices(4, (byte) 0x08, 0),
                first, count, VesselChunkRenderDriver.CAVE_VIS_ALL), "gen 8 rejected by pre-upload column watermark");
        check(driver.uploadSection(0, 20, 5, 20, 10L, makePackedVertices(4, (byte) 0x0A, 0),
                first, count, VesselChunkRenderDriver.CAVE_VIS_ALL), "gen 10 accepted after column watermark");

        // Default unload before first upload (no explicit watermark) records watermark 0.
        check(!driver.removeSection(2, 0, 0, 0), "default remove before first upload returns false");
        check(!driver.uploadSection(2, 0, 0, 0, 0L, makePackedVertices(4, (byte) 0x00, 0),
                first, count, VesselChunkRenderDriver.CAVE_VIS_ALL), "gen 0 rejected after default pre-upload remove");
        check(driver.uploadSection(2, 0, 0, 0, 1L, makePackedVertices(4, (byte) 0x01, 0),
                first, count, VesselChunkRenderDriver.CAVE_VIS_ALL), "gen 1 accepted after default pre-upload remove");

        // Bounded tombstone map evicts oldest entries once capacity is reached.
        driver.setMaxUnloadTombstones(4);
        checkEq(4, driver.maxUnloadTombstones(), "maxUnloadTombstones updated to 4");
        for (int i = 0; i < 10; i++) {
            driver.removeSection(3, i, 0, 0, gl, 50L);
        }
        checkEq(4, driver.unloadTombstoneCount(3), "tombstone map bounded at 4 entries");
        check(!driver.uploadSection(3, 9, 0, 0, 49L, makePackedVertices(4, (byte) 0x49, 0),
                first, count, VesselChunkRenderDriver.CAVE_VIS_ALL), "most recent tombstone retained");
        checkEq(50L, driver.evictedWatermarkFloor(3), "evicted watermark floor raised to 50");
        check(!driver.uploadSection(3, 0, 0, 0, 49L, makePackedVertices(4, (byte) 0x49, 0),
                first, count, VesselChunkRenderDriver.CAVE_VIS_ALL), "evicted tombstone floor rejects stale gen 49");
        check(!driver.uploadSection(3, 0, 0, 0, 50L, makePackedVertices(4, (byte) 0x50, 0),
                first, count, VesselChunkRenderDriver.CAVE_VIS_ALL), "evicted tombstone floor rejects equal gen 50");
        check(driver.uploadSection(3, 0, 0, 0, 51L, makePackedVertices(4, (byte) 0x51, 0),
                first, count, VesselChunkRenderDriver.CAVE_VIS_ALL), "gen 51 above evicted watermark floor accepted");

        driver.destroy(gl);
        assertZeroGlLeaks(gl, "testUnloadGenerationWatermarksAndBoundedTombstones");
    }

    private static void testWatermarkEvictionFloorRingRefreshAndLoadEpoch() {
        FakeTerrainGl gl = new FakeTerrainGl(true, true);
        VesselChunkRenderDriver driver = new VesselChunkRenderDriver(gl);
        int[] first = new int[VesselChunkRenderDriver.BUCKET_COUNT];
        int[] count = new int[VesselChunkRenderDriver.BUCKET_COUNT];
        count[0] = 4;

        // 1. Cap 2: remove A:100, B:1, C:2 -> A:100 is evicted, raising floor to 100.
        //    A:99 and A:100 must be rejected; A:101 accepted.
        driver.setMaxUnloadTombstones(2);
        // Live section D (gen 5) uploaded before eviction must remain updatable to gen 6.
        check(driver.uploadSection(10, 99, 0, 0, 5L, makePackedVertices(4, (byte) 0x05, 0),
                first, count, VesselChunkRenderDriver.CAVE_VIS_ALL), "live D gen 5 accepted");
        driver.removeSection(10, 0, 0, 0, gl, 100L);
        driver.removeSection(10, 1, 0, 0, gl, 1L);
        checkEq(Long.MIN_VALUE, driver.evictedWatermarkFloor(10), "no floor before eviction");
        driver.removeSection(10, 2, 0, 0, gl, 2L);
        checkEq(2, driver.unloadTombstoneCount(10), "tombstone map stays capped at 2");
        checkEq(100L, driver.evictedWatermarkFloor(10), "evicting A:100 sets floor to 100");
        check(!driver.uploadSection(10, 0, 0, 0, 99L, makePackedVertices(4, (byte) 0x63, 0),
                first, count, VesselChunkRenderDriver.CAVE_VIS_ALL), "A:99 rejected after A:100 evicted");
        check(!driver.uploadSection(10, 0, 0, 0, 100L, makePackedVertices(4, (byte) 0x64, 0),
                first, count, VesselChunkRenderDriver.CAVE_VIS_ALL), "A:100 rejected after A:100 evicted");
        // Unstamped remove of a forgotten/evicted section must not lower its watermark below floor.
        driver.removeSection(10, 0, 0, 0);
        check(!driver.uploadSection(10, 0, 0, 0, 50L, makePackedVertices(4, (byte) 0x32, 0),
                first, count, VesselChunkRenderDriver.CAVE_VIS_ALL), "unstamped remove cannot reset floor for A");
        check(driver.uploadSection(10, 0, 0, 0, 101L, makePackedVertices(4, (byte) 0x65, 0),
                first, count, VesselChunkRenderDriver.CAVE_VIS_ALL), "A:101 accepted above floor");
        check(driver.uploadSection(10, 99, 0, 0, 6L, makePackedVertices(4, (byte) 0x06, 0),
                first, count, VesselChunkRenderDriver.CAVE_VIS_ALL), "live D still updatable to gen 6");

        // 2. Updating A refreshes its ring position: A:100, B:1, A:105, C:2 -> evicts B:1, keeps A:105.
        driver.removeSection(11, 0, 0, 0, gl, 100L);
        driver.removeSection(11, 1, 0, 0, gl, 1L);
        driver.removeSection(11, 0, 0, 0, gl, 105L);
        driver.removeSection(11, 2, 0, 0, gl, 2L);
        checkEq(1L, driver.evictedWatermarkFloor(11), "refreshing A caused B:1 (not A:105) to evict");
        check(!driver.uploadSection(11, 0, 0, 0, 104L, makePackedVertices(4, (byte) 0x68, 0),
                first, count, VesselChunkRenderDriver.CAVE_VIS_ALL), "A:104 rejected by retained A:105");
        check(!driver.uploadSection(11, 0, 0, 0, 105L, makePackedVertices(4, (byte) 0x69, 0),
                first, count, VesselChunkRenderDriver.CAVE_VIS_ALL), "A:105 rejected by retained A:105");
        check(!driver.uploadSection(11, 1, 0, 0, 1L, makePackedVertices(4, (byte) 0x01, 0),
                first, count, VesselChunkRenderDriver.CAVE_VIS_ALL), "B:1 rejected by floor 1");
        check(driver.uploadSection(11, 0, 0, 0, 106L, makePackedVertices(4, (byte) 0x6A, 0),
                first, count, VesselChunkRenderDriver.CAVE_VIS_ALL), "A:106 accepted");

        // 3. Removing and reinserting A leaves a stale ring entry that must NOT evict the new A.
        driver.removeSection(12, 0, 0, 0, gl, 100L);
        driver.removeSection(12, 1, 0, 0, gl, 1L);
        check(driver.uploadSection(12, 0, 0, 0, 101L, makePackedVertices(4, (byte) 0x65, 0),
                first, count, VesselChunkRenderDriver.CAVE_VIS_ALL), "re-upload A:101 clears A tombstone");
        check(driver.removeSection(12, 0, 0, 0, gl, 101L), "re-remove A:101 inserts fresh sequence");
        driver.removeSection(12, 2, 0, 0, gl, 2L);
        checkEq(1L, driver.evictedWatermarkFloor(12), "stale (A, seq1) skipped so B:1 evicted instead of A:101");
        check(!driver.uploadSection(12, 0, 0, 0, 101L, makePackedVertices(4, (byte) 0x65, 0),
                first, count, VesselChunkRenderDriver.CAVE_VIS_ALL), "new A:101 tombstone preserved");
        check(driver.uploadSection(12, 0, 0, 0, 102L, makePackedVertices(4, (byte) 0x66, 0),
                first, count, VesselChunkRenderDriver.CAVE_VIS_ALL), "A:102 accepted after A:101");

        // 4. Repeated updates trigger ring compaction cleanly without exceeding capacity.
        for (int i = 0; i < 64; i++) {
            driver.removeSection(13, 0, 0, 0, gl, 10L + i);
            driver.removeSection(13, 1, 0, 0, gl, 10L + i);
        }
        checkEq(2, driver.unloadTombstoneCount(13), "repeated updates keep map size at cap 2");
        checkEq(Long.MIN_VALUE, driver.evictedWatermarkFloor(13), "updating existing keys causes zero evictions");
        driver.removeSection(13, 2, 0, 0, gl, 1L);
        checkEq(73L, driver.evictedWatermarkFloor(13), "evicting after 64 updates raises floor to 73");

        // 5. Load epoch rejects retired pre-upload and post-world-unload uploads without creating state.
        checkEq(0L, driver.loadEpoch(14), "initial loadEpoch is 0");
        long ep1 = driver.advanceLoadEpoch(14);
        checkEq(1L, ep1, "advanceLoadEpoch returns 1");
        long rejectedBefore = driver.staleUploadsRejected();
        int regionsBefore = driver.activeRegionCount();
        check(!driver.uploadSectionWithEpoch(14, 0, 0, 0, 1L, makePackedVertices(4, (byte) 0x01, 0),
                first, count, VesselChunkRenderDriver.CAVE_VIS_ALL, 0L), "retired epoch 0 rejected");
        check(!driver.uploadSectionWithEpoch(14, 0, 0, 0, 1L, makePackedVertices(4, (byte) 0x01, 0),
                first, count, VesselChunkRenderDriver.CAVE_VIS_ALL, 99L), "unissued epoch 99 rejected");
        checkEq(rejectedBefore + 2L, driver.staleUploadsRejected(), "stale counter incremented for bad epochs");
        checkEq(regionsBefore, driver.activeRegionCount(), "rejected epoch did not create region");
        check(driver.uploadSectionWithEpoch(14, 0, 0, 0, 1L, makePackedVertices(4, (byte) 0x01, 0),
                first, count, VesselChunkRenderDriver.CAVE_VIS_ALL, ep1), "current epoch 1 accepted");
        driver.onWorldUnload(14, gl);
        long ep2 = driver.loadEpoch(14);
        check(ep2 > ep1, "onWorldUnload advances loadEpoch");
        check(!driver.uploadSectionWithEpoch(14, 0, 0, 0, 2L, makePackedVertices(4, (byte) 0x02, 0),
                first, count, VesselChunkRenderDriver.CAVE_VIS_ALL, ep1), "pre-unload epoch 1 rejected");
        check(driver.uploadSectionWithEpoch(14, 0, 0, 0, 2L, makePackedVertices(4, (byte) 0x02, 0),
                first, count, VesselChunkRenderDriver.CAVE_VIS_ALL, ep2), "post-unload epoch 2 accepted");

        // 6. Shrinking maxUnloadTombstones to 0 records floor for evicted entries.
        driver.setMaxUnloadTombstones(0);
        checkEq(0, driver.unloadTombstoneCount(13), "shrinking cap to 0 empties map");
        check(!driver.uploadSection(13, 2, 0, 0, 73L, makePackedVertices(4, (byte) 0x49, 0),
                first, count, VesselChunkRenderDriver.CAVE_VIS_ALL), "floor retained after shrinking cap to 0");

        driver.destroy(gl);
        assertZeroGlLeaks(gl, "testWatermarkEvictionFloorRingRefreshAndLoadEpoch");
    }

    private static void testSharedEboAtomicGrowthAndVaoRollback() {
        FakeTerrainGl gl = new FakeTerrainGl(true, true);
        gl.forbidEboBindWithVaoZero = true;
        VesselChunkRenderDriver driver = new VesselChunkRenderDriver(gl);

        int[] first = new int[VesselChunkRenderDriver.BUCKET_COUNT];
        int[] smallCount = new int[VesselChunkRenderDriver.BUCKET_COUNT];
        smallCount[0] = 4;
        ByteBuffer smallBuf = makePackedVertices(4, (byte) 0x33, 0);
        check(driver.uploadSection(0, 0, 0, 0, 1L, smallBuf, first, smallCount,
                VesselChunkRenderDriver.CAVE_VIS_ALL), "upload region 0 in dim 0");
        check(driver.uploadSection(1, 0, 0, 0, 1L, smallBuf, first, smallCount,
                VesselChunkRenderDriver.CAVE_VIS_ALL), "upload region 1 in dim 1");

        GpuRegion r0 = driver.region(0, 0, 0, 0);
        GpuRegion r1 = driver.region(1, 0, 0, 0);
        int oldEbo = driver.sharedEboId();
        checkEq(VesselChunkRenderDriver.INITIAL_EBO_QUADS, driver.sharedEboQuadCapacity(), "initial 1024-quad EBO");
        check(!driver.isSharedEboU32(), "initial EBO is u16");
        byte[] oldEboBytes = Arrays.copyOf(gl.buffers.get(Integer.valueOf(oldEbo)),
                gl.buffers.get(Integer.valueOf(oldEbo)).length);
        int bufCountBefore = gl.buffers.size();

        FakeVao callerVao = new FakeVao();
        callerVao.boundEbo = 777;
        gl.vaos.put(Integer.valueOf(50), callerVao);
        gl.boundVao = 50;
        gl.boundElementArrayBuffer = 777;
        gl.boundArrayBuffer = 88;

        int growQuads = 2049;
        int[] growCount = new int[VesselChunkRenderDriver.BUCKET_COUNT];
        growCount[0] = growQuads * 4;
        ByteBuffer growBuf = ByteBuffer.allocateDirect(growCount[0] * 20).order(ByteOrder.LITTLE_ENDIAN);

        // (a) Fail first bufferSubData during 1024 -> 4096 growth.
        gl.throwOnNextBufferSubData = true;
        boolean threw = false;
        try {
            driver.uploadSection(0, 0, 0, 1, 1L, growBuf, first, growCount, VesselChunkRenderDriver.CAVE_VIS_ALL);
        } catch (RuntimeException expected) {
            threw = true;
        }
        check(threw, "EBO bufferSubData failure propagated");
        checkEq(oldEbo, driver.sharedEboId(), "old EBO handle kept after bufferSubData throw");
        checkEq(VesselChunkRenderDriver.INITIAL_EBO_QUADS, driver.sharedEboQuadCapacity(),
                "old 1024 capacity kept after bufferSubData throw");
        check(!driver.isSharedEboU32(), "old u16 index type kept after bufferSubData throw");
        check(Arrays.equals(oldEboBytes, gl.buffers.get(Integer.valueOf(oldEbo))),
                "old 1024-quad EBO bytes completely intact after bufferSubData throw");
        checkEq(oldEbo, gl.vaos.get(Integer.valueOf(r0.vaoId())).boundEbo, "r0 VAO still binds old EBO");
        checkEq(oldEbo, gl.vaos.get(Integer.valueOf(r1.vaoId())).boundEbo, "r1 VAO still binds old EBO");
        checkEq(bufCountBefore, gl.buffers.size(), "failed new EBO deleted without leak");
        checkEq(50, gl.boundVao, "caller VAO 50 restored");
        checkEq(777, callerVao.boundEbo, "caller VAO 50 EBO untouched");
        checkEq(88, gl.boundArrayBuffer, "caller GL_ARRAY_BUFFER restored");

        // (b) Fail bufferData during EBO growth.
        gl.throwOnNextBufferData = true;
        threw = false;
        try {
            driver.uploadSection(0, 0, 0, 1, 1L, growBuf, first, growCount, VesselChunkRenderDriver.CAVE_VIS_ALL);
        } catch (RuntimeException expected) {
            threw = true;
        }
        check(threw, "EBO bufferData failure propagated");
        checkEq(oldEbo, driver.sharedEboId(), "old EBO handle kept after bufferData throw");
        check(Arrays.equals(oldEboBytes, gl.buffers.get(Integer.valueOf(oldEbo))),
                "old EBO bytes intact after bufferData throw");
        checkEq(bufCountBefore, gl.buffers.size(), "failed new EBO deleted after bufferData throw");

        // (c) genBuffers returning 0 during EBO growth.
        gl.returnZeroOnNextGenBuffers = true;
        threw = false;
        try {
            driver.uploadSection(0, 0, 0, 1, 1L, growBuf, first, growCount, VesselChunkRenderDriver.CAVE_VIS_ALL);
        } catch (RuntimeException expected) {
            threw = true;
        }
        check(threw, "EBO genBuffers=0 failure propagated");
        checkEq(oldEbo, driver.sharedEboId(), "old EBO handle kept after genBuffers=0");
        checkEq(bufCountBefore, gl.buffers.size(), "no leaked buffer after genBuffers=0");

        // (d) Add a 3rd region; fail binding newEbo on the 2nd region VAO -> rollback all VAOs to oldEbo.
        check(driver.uploadSection(0, 8, 0, 0, 1L, smallBuf, first, smallCount,
                VesselChunkRenderDriver.CAVE_VIS_ALL), "upload region 2 in dim 0");
        GpuRegion r2 = driver.region(0, 1, 0, 0);
        int bufCountWithR2 = gl.buffers.size();
        gl.throwOnElementBufferBindVao = r1.vaoId();
        gl.throwOnElementBufferBindSkipBuf = oldEbo;
        threw = false;
        try {
            driver.uploadSection(0, 0, 0, 1, 1L, growBuf, first, growCount, VesselChunkRenderDriver.CAVE_VIS_ALL);
        } catch (RuntimeException expected) {
            threw = true;
        }
        gl.throwOnElementBufferBindVao = 0;
        check(threw, "VAO rebind failure propagated");
        checkEq(oldEbo, driver.sharedEboId(), "old EBO handle kept after VAO rebind throw");
        checkEq(VesselChunkRenderDriver.INITIAL_EBO_QUADS, driver.sharedEboQuadCapacity(),
                "old capacity kept after VAO rebind throw");
        checkEq(oldEbo, gl.vaos.get(Integer.valueOf(r0.vaoId())).boundEbo, "r0 VAO rolled back to old EBO");
        checkEq(oldEbo, gl.vaos.get(Integer.valueOf(r1.vaoId())).boundEbo, "r1 VAO remains on old EBO");
        checkEq(oldEbo, gl.vaos.get(Integer.valueOf(r2.vaoId())).boundEbo, "r2 VAO remains on old EBO");
        checkEq(bufCountWithR2, gl.buffers.size(), "new EBO deleted after VAO rebind rollback");
        checkEq(50, gl.boundVao, "caller VAO 50 restored after rollback");
        checkEq(777, callerVao.boundEbo, "caller VAO 50 EBO untouched after rollback");

        // (e) Retry with no faults (also with VAO 0 bound) -> succeeds, all VAOs rebound, old EBO deleted.
        gl.boundVao = 0;
        gl.boundElementArrayBuffer = 0;
        check(driver.uploadSection(0, 0, 0, 1, 1L, growBuf, first, growCount,
                VesselChunkRenderDriver.CAVE_VIS_ALL), "retry 2049-quad upload succeeds");
        int newEbo = driver.sharedEboId();
        check(newEbo != oldEbo, "successful growth switched to new EBO handle");
        checkEq(4096, driver.sharedEboQuadCapacity(), "grown EBO capacity is 4096");
        check(!gl.buffers.containsKey(Integer.valueOf(oldEbo)), "old EBO deleted after successful swap");
        checkEq(newEbo, gl.vaos.get(Integer.valueOf(r0.vaoId())).boundEbo, "r0 VAO bound to new EBO");
        checkEq(newEbo, gl.vaos.get(Integer.valueOf(r1.vaoId())).boundEbo, "r1 VAO bound to new EBO");
        checkEq(newEbo, gl.vaos.get(Integer.valueOf(r2.vaoId())).boundEbo, "r2 VAO bound to new EBO");
        checkEq(0, gl.eboBindWithVaoZeroCount, "zero EBO binds with VAO 0 across growth and rollback");

        gl.vaos.remove(Integer.valueOf(50));
        driver.destroy(gl);
        assertZeroGlLeaks(gl, "testSharedEboAtomicGrowthAndVaoRollback");
    }

    private static void testDimensionTablePublishVisibleWithoutNullSlot() {
        FakeTerrainGl gl = new FakeTerrainGl(true, true);
        final VesselChunkRenderDriver driver = new VesselChunkRenderDriver(gl);
        final AtomicBoolean running = new AtomicBoolean(true);
        final AtomicReference<Throwable> readerErr = new AtomicReference<Throwable>();
        Thread reader = new Thread(new Runnable() {
            @Override public void run() {
                try {
                    while (running.get()) {
                        int rc = driver.activeRegionCount();
                        int sc = driver.activeSectionCount();
                        long used = driver.vramBytesUsed();
                        long cap = driver.vramBytesCapacity();
                        if (rc < 0 || sc < 0 || used < 0L || cap < 0L) {
                            throw new AssertionError("negative telemetry");
                        }
                    }
                } catch (Throwable t) {
                    readerErr.set(t);
                }
            }
        });
        reader.setDaemon(true);
        reader.start();
        try {
            int[] first = new int[VesselChunkRenderDriver.BUCKET_COUNT];
            int[] count = new int[VesselChunkRenderDriver.BUCKET_COUNT];
            count[0] = 4;
            ByteBuffer buf = makePackedVertices(4, (byte) 0x44, 0);
            for (int round = 0; round < 32; round++) {
                for (int d = 0; d < 10; d++) {
                    driver.uploadSection(d, 0, 0, 0, 1L + round, buf, first, count,
                            VesselChunkRenderDriver.CAVE_VIS_ALL);
                }
                for (int d = 0; d < 10; d++) {
                    driver.onWorldUnload(d, gl);
                }
            }
        } finally {
            running.set(false);
            try {
                reader.join(2000L);
            } catch (InterruptedException ie) {
                Thread.currentThread().interrupt();
            }
        }
        check(readerErr.get() == null, "concurrent telemetry reader threw: " + readerErr.get());
        driver.destroy(gl);
        assertZeroGlLeaks(gl, "testDimensionTablePublishVisibleWithoutNullSlot");
    }

    private static void testSharedEboGrowthDoesNotRebindRetiredEboToBoundRegionVao() {
        FakeTerrainGl gl = new FakeTerrainGl(true, true);
        gl.forbidEboBindWithVaoZero = true;
        gl.forbidDeletedElementBufferBind = true;
        VesselChunkRenderDriver driver = new VesselChunkRenderDriver(gl);

        int[] first = new int[VesselChunkRenderDriver.BUCKET_COUNT];
        int[] smallCount = new int[VesselChunkRenderDriver.BUCKET_COUNT];
        smallCount[0] = 4;
        ByteBuffer smallBuf = makePackedVertices(4, (byte) 0x21, 0);

        // (a) Initial upload while unrelated caller VAO has EBO 0 must keep caller EBO 0.
        FakeVao zeroCaller = new FakeVao();
        zeroCaller.boundEbo = 0;
        gl.vaos.put(Integer.valueOf(51), zeroCaller);
        gl.bindVertexArray(51);
        check(driver.uploadSection(0, 0, 0, 0, 1L, smallBuf, first, smallCount,
                VesselChunkRenderDriver.CAVE_VIS_ALL), "initial upload with caller VAO bound to EBO 0");
        checkEq(51, gl.boundVao, "caller VAO 51 restored after initial upload");
        checkEq(0, zeroCaller.boundEbo, "caller VAO 51 keeps unbound EBO 0 after initial EBO creation");

        GpuRegion r0 = driver.region(0, 0, 0, 0);
        int oldEbo = driver.sharedEboId();
        check(oldEbo > 0, "shared EBO created");
        checkEq(oldEbo, gl.vaos.get(Integer.valueOf(r0.vaoId())).boundEbo, "r0 VAO initially bound to oldEbo");

        // (b) Bind r0's VAO and fail growth before publish: oldEbo remains live and bound.
        int growQuads = 2049;
        int[] growCount = new int[VesselChunkRenderDriver.BUCKET_COUNT];
        growCount[0] = growQuads * 4;
        ByteBuffer growBuf = ByteBuffer.allocateDirect(growCount[0] * 20).order(ByteOrder.LITTLE_ENDIAN);
        gl.bindVertexArray(r0.vaoId());
        checkEq(oldEbo, gl.getInteger(VesselChunkRenderDriver.GL_ELEMENT_ARRAY_BUFFER_BINDING),
                "binding r0 VAO exposes oldEbo");
        gl.throwOnNextBufferSubData = true;
        boolean threw = false;
        try {
            driver.uploadSection(0, 8, 0, 0, 1L, growBuf, first, growCount, VesselChunkRenderDriver.CAVE_VIS_ALL);
        } catch (RuntimeException expected) {
            threw = true;
        }
        check(threw, "failed growth propagated");
        checkEq(oldEbo, driver.sharedEboId(), "oldEbo retained after failed growth");
        checkEq(r0.vaoId(), gl.boundVao, "r0 VAO restored after failed growth");
        checkEq(oldEbo, gl.vaos.get(Integer.valueOf(r0.vaoId())).boundEbo, "r0 VAO keeps oldEbo on rollback");

        // (c) Bind r0's VAO and grow shared EBO in another region: finally must restore newEbo, not deleted oldEbo.
        gl.bindVertexArray(r0.vaoId());
        check(driver.uploadSection(0, 8, 0, 0, 1L, growBuf, first, growCount,
                VesselChunkRenderDriver.CAVE_VIS_ALL), "2049-quad upload in second region grows shared EBO");
        int newEbo = driver.sharedEboId();
        check(newEbo != oldEbo && newEbo > 0, "shared EBO handle replaced on growth");
        check(!gl.buffers.containsKey(Integer.valueOf(oldEbo)), "oldEbo deleted");
        checkEq(r0.vaoId(), gl.boundVao, "original r0 VAO remains bound after growth");
        checkEq(newEbo, gl.vaos.get(Integer.valueOf(r0.vaoId())).boundEbo,
                "original r0 VAO uses replacement newEbo");
        checkEq(newEbo, gl.getInteger(VesselChunkRenderDriver.GL_ELEMENT_ARRAY_BUFFER_BINDING),
                "active EBO binding matches replacement newEbo");
        checkEq(0, gl.deletedElementBufferBindCount, "retired oldEbo never rebound after deletion");

        // (d) Unrelated caller VAO binding is still preserved across a subsequent shared EBO growth (4096 -> 8192).
        FakeVao unrelatedCaller = new FakeVao();
        unrelatedCaller.boundEbo = 777;
        gl.vaos.put(Integer.valueOf(52), unrelatedCaller);
        gl.bindVertexArray(52);
        int growQuads2 = 4097;
        int[] growCount2 = new int[VesselChunkRenderDriver.BUCKET_COUNT];
        growCount2[0] = growQuads2 * 4;
        ByteBuffer growBuf2 = ByteBuffer.allocateDirect(growCount2[0] * 20).order(ByteOrder.LITTLE_ENDIAN);
        check(driver.uploadSection(0, 16, 0, 0, 1L, growBuf2, first, growCount2,
                VesselChunkRenderDriver.CAVE_VIS_ALL), "4097-quad upload grows shared EBO again");
        int newestEbo = driver.sharedEboId();
        check(newestEbo != newEbo, "shared EBO replaced on second growth");
        checkEq(52, gl.boundVao, "unrelated caller VAO 52 restored");
        checkEq(777, unrelatedCaller.boundEbo, "unrelated caller VAO 52 keeps its EBO 777");
        checkEq(newestEbo, gl.vaos.get(Integer.valueOf(r0.vaoId())).boundEbo, "r0 VAO updated to newestEbo");

        // (e) Growth succeeds, then region VBO allocation throws while r0 VAO is bound:
        //     finally still restores the new shared EBO rather than the deleted predecessor.
        gl.bindVertexArray(r0.vaoId());
        int growQuads3 = 8193;
        int[] growCount3 = new int[VesselChunkRenderDriver.BUCKET_COUNT];
        growCount3[0] = growQuads3 * 4;
        ByteBuffer growBuf3 = ByteBuffer.allocateDirect(growCount3[0] * 20).order(ByteOrder.LITTLE_ENDIAN);
        driver.setInitialRegionVertices(64);
        int prevEbo3 = driver.sharedEboId();
        gl.throwOnBufferDataSizeBytes = 65536L * 20L;
        boolean postGrowthThrew = false;
        try {
            driver.uploadSection(0, 24, 0, 0, 1L, growBuf3, first, growCount3,
                    VesselChunkRenderDriver.CAVE_VIS_ALL);
        } catch (RuntimeException expected) {
            postGrowthThrew = true;
        }
        gl.throwOnBufferDataSizeBytes = 0L;
        check(postGrowthThrew, "region VBO bufferData failure propagated after EBO growth");
        int ebo3 = driver.sharedEboId();
        check(ebo3 != prevEbo3, "shared EBO replaced before region VBO failure");
        check(!gl.buffers.containsKey(Integer.valueOf(prevEbo3)), "prevEbo3 deleted");
        checkEq(r0.vaoId(), gl.boundVao, "r0 VAO restored after post-growth failure");
        checkEq(ebo3, gl.vaos.get(Integer.valueOf(r0.vaoId())).boundEbo, "r0 VAO bound to ebo3 after throw");
        checkEq(0, gl.deletedElementBufferBindCount, "zero deleted EBO binds across all growths");

        gl.vaos.remove(Integer.valueOf(51));
        gl.vaos.remove(Integer.valueOf(52));
        driver.destroy(gl);
        assertZeroGlLeaks(gl, "testSharedEboGrowthDoesNotRebindRetiredEboToBoundRegionVao");
    }

    private static void testPerDimensionTelemetrySnapshotAndConcurrentUnload() {
        FakeTerrainGl gl = new FakeTerrainGl(true, true);
        final VesselChunkRenderDriver driver = new VesselChunkRenderDriver(gl);
        driver.setMaxUnloadTombstones(0);

        // (a) Deterministic mid-unload torn-slot simulation: count still includes a cleared null slot.
        driver.removeSection(0, 0, 0, 0, gl, 100L);
        driver.removeSection(1, 0, 0, 0, gl, 200L);
        checkEq(100L, driver.evictedWatermarkFloor(0), "dim 0 evicted floor before torn slot");
        checkEq(200L, driver.evictedWatermarkFloor(1), "dim 1 evicted floor before torn slot");
        try {
            Field dimsField = VesselChunkRenderDriver.class.getDeclaredField("dimensions");
            dimsField.setAccessible(true);
            Object[] dims = (Object[]) dimsField.get(driver);
            Object savedDim0 = dims[0];
            dims[0] = null;
            try {
                checkEq(Long.MIN_VALUE, driver.evictedWatermarkFloor(0),
                        "evictedWatermarkFloor returns MIN_VALUE when slot is cleared");
                checkEq(200L, driver.evictedWatermarkFloor(1),
                        "evictedWatermarkFloor skips cleared slot and reads dim 1");
                checkEq(0, driver.unloadTombstoneCount(0),
                        "unloadTombstoneCount returns 0 when slot is cleared");
                check(driver.region(0, 0, 0, 0) == null,
                        "region lookup returns null when slot is cleared");
            } finally {
                dims[0] = savedDim0;
            }
        } catch (ReflectiveOperationException e) {
            throw new AssertionError("reflection access to dimensions failed", e);
        }
        driver.destroy(gl);

        // (b) Concurrent reader/writer stress with distinct per-dimension watermark floors and swap-removes.
        final VesselChunkRenderDriver stress = new VesselChunkRenderDriver(gl);
        stress.setMaxUnloadTombstones(0);
        final int dimCount = 8;
        final AtomicBoolean running = new AtomicBoolean(true);
        final AtomicReference<Throwable> readerErr = new AtomicReference<Throwable>();
        Thread reader = new Thread(new Runnable() {
            @Override public void run() {
                try {
                    while (running.get()) {
                        for (int d = 0; d < dimCount; d++) {
                            long expected = 1000L * (d + 1);
                            long floor = stress.evictedWatermarkFloor(d);
                            if (floor != Long.MIN_VALUE && floor != expected) {
                                throw new AssertionError(
                                        "dim " + d + " observed floor " + floor + " expected " + expected);
                            }
                            if (stress.unloadTombstoneCount(d) < 0) {
                                throw new AssertionError("negative unloadTombstoneCount");
                            }
                        }
                    }
                } catch (Throwable t) {
                    readerErr.set(t);
                }
            }
        });
        reader.setDaemon(true);
        reader.start();
        try {
            for (int round = 0; round < 64; round++) {
                for (int d = 0; d < dimCount; d++) {
                    stress.removeSection(d, 0, 0, 0, gl, 1000L * (d + 1));
                }
                for (int d = 0; d < dimCount; d++) {
                    stress.onWorldUnload(d, gl);
                }
            }
        } finally {
            running.set(false);
            try {
                reader.join(2000L);
            } catch (InterruptedException ie) {
                Thread.currentThread().interrupt();
            }
        }
        check(readerErr.get() == null, "concurrent per-dimension telemetry threw: " + readerErr.get());
        stress.destroy(gl);
        assertZeroGlLeaks(gl, "testPerDimensionTelemetrySnapshotAndConcurrentUnload");
    }

    private static void testOwningGlExposedAndRejectsCrossBackendUploadOrDestroy() {
        FakeTerrainGl glA = new FakeTerrainGl(true, true);
        FakeTerrainGl glB = new FakeTerrainGl(true, true);
        VesselChunkRenderDriver driver = new VesselChunkRenderDriver();
        check(driver.gl() == null && driver.owningGl() == null, "fresh driver has no gl or owningGl");

        int[] first = new int[VesselChunkRenderDriver.BUCKET_COUNT];
        int[] count = new int[VesselChunkRenderDriver.BUCKET_COUNT];
        count[0] = 4;
        ByteBuffer buf = makePackedVertices(4, (byte) 0x66, 0);

        check(driver.uploadSection(glA, 0, 0, 0, 0, 1L, buf, first, count,
                VesselChunkRenderDriver.CAVE_VIS_ALL), "explicit upload on glA succeeds");
        check(driver.gl() == null, "default gl() stays null after explicit upload");
        check(driver.owningGl() == glA, "owningGl() reports glA while glA owns live handles");

        // Explicit upload on a different backend while glA holds live handles must be rejected.
        boolean uploadRejected = false;
        try {
            driver.uploadSection(glB, 0, 1, 0, 0, 1L, buf, first, count, VesselChunkRenderDriver.CAVE_VIS_ALL);
        } catch (IllegalStateException expected) {
            uploadRejected = true;
        }
        check(uploadRejected, "explicit upload on glB rejected while glA owns live handles");
        checkEq(0, glB.totalCalls, "rejected upload on glB touched glB zero times");

        // Attaching glB while glA owns live handles must not erase owningGl() or let destroy(glB) hit glB.
        driver.setGl(glB);
        check(driver.owningGl() == glA, "owningGl() stays glA across setGl(glB) while handles remain live");
        boolean destroyRejected = false;
        try {
            driver.destroy(glB);
        } catch (IllegalStateException expected) {
            destroyRejected = true;
        }
        check(destroyRejected, "destroy(glB) rejected while glA owns live handles");
        checkEq(0, glB.totalCalls, "rejected destroy(glB) touched glB zero times");
        check(!glA.buffers.isEmpty() && !glA.vaos.isEmpty(), "glA handles intact after rejected destroy(glB)");

        // Destroying via null cleans up glA (the recorded owner), never glB.
        driver.destroy(null);
        assertZeroGlLeaks(glA, "testOwningGlExposedAndRejectsCrossBackendUploadOrDestroy");
        checkEq(0, glB.totalCalls, "destroy(null) touched glB zero times");
        check(driver.owningGl() == null, "owningGl() is null once handles are destroyed");

        // Now glB can upload and own fresh handles.
        check(driver.uploadSection(glB, 0, 0, 0, 0, 2L, buf, first, count,
                VesselChunkRenderDriver.CAVE_VIS_ALL), "upload on glB succeeds after destroying glA handles");
        check(driver.owningGl() == glB, "owningGl() now reports glB");
        driver.destroy(glB);
        assertZeroGlLeaks(glB, "testOwningGlExposedAndRejectsCrossBackendUploadOrDestroy-glB");
    }

    private static void testCrossBackendRenderAndCompactionRejectedBeforeGlCalls() {
        FakeTerrainGl glA = new FakeTerrainGl(true, true);
        FakeTerrainGl glB = new FakeTerrainGl(true, true);
        VesselChunkRenderDriver driver = new VesselChunkRenderDriver(glA);
        driver.setInitialRegionVertices(64);
        driver.setAutoCompact(false);

        int[] first = new int[VesselChunkRenderDriver.BUCKET_COUNT];
        int[] count = new int[VesselChunkRenderDriver.BUCKET_COUNT];
        count[0] = 8;
        for (int i = 0; i < 8; i++) {
            check(driver.uploadSection(0, i, 0, 0, 1L, makePackedVertices(8, (byte) (0x40 + i), i),
                    first, count, VesselChunkRenderDriver.CAVE_VIS_ALL), "upload sec " + i + " on glA");
        }
        // Create 4 holes so the region is fragmented (fragmentation > 0).
        for (int i = 0; i < 8; i += 2) {
            driver.removeSection(0, i, 0, 0, glA);
        }
        GpuRegion region = driver.region(0, 0, 0, 0);
        check(region != null && region.fragmentationRatio() > 0.0f, "region fragmented on glA");
        int origVbo = region.vboId();
        int origVao = region.vaoId();

        // Explicit compaction on foreign backend glB while default gl is still glA must fail before any GL call.
        boolean explicitCompactRegionRejected = false;
        try {
            driver.compactRegion(glB, 0, 0, 0, 0, 0.0f);
        } catch (IllegalStateException expected) {
            explicitCompactRegionRejected = true;
        }
        check(explicitCompactRegionRejected, "explicit compactRegion(glB) rejected while glA owns handles");
        checkEq(0, glB.totalCalls, "explicit compactRegion(glB) made zero GL calls");

        boolean explicitCompactAllRejected = false;
        try {
            driver.compactFragmentedRegions(glB, 0, 0.0f);
        } catch (IllegalStateException expected) {
            explicitCompactAllRejected = true;
        }
        check(explicitCompactAllRejected, "explicit compactFragmentedRegions(glB) rejected while glA owns handles");
        checkEq(0, glB.totalCalls, "explicit compactFragmentedRegions(glB) made zero GL calls");

        // Switch default backend to glB while glA still owns live handles.
        driver.setGl(glB);
        check(driver.owningGl() == glA, "owningGl() remains glA after setGl(glB)");

        float[] id = identity4x4();
        float[] openPlanes = new float[24];
        for (int i = 0; i < 6; i++) {
            openPlanes[i * 4 + 3] = 1000000.0f;
        }
        boolean renderRejected = false;
        try {
            driver.renderPass(0, VesselChunkRenderDriver.PASS_SOLID, 8.0d, 8.0d, 8.0d, id, id, openPlanes);
        } catch (IllegalStateException expected) {
            renderRejected = true;
        }
        check(renderRejected, "renderPass on glB rejected while glA owns live handles");
        checkEq(0, glB.totalCalls, "rejected renderPass made zero GL calls on glB");
        checkEq(0, driver.builtInProgramId(), "rejected renderPass did not compile built-in program on glB");
        check(driver.owningGl() == glA, "owningGl() unchanged after rejected renderPass");

        boolean defaultCompactRegionRejected = false;
        try {
            driver.compactRegion(0, 0, 0, 0, 0.0f);
        } catch (IllegalStateException expected) {
            defaultCompactRegionRejected = true;
        }
        check(defaultCompactRegionRejected, "default compactRegion via setGl(glB) rejected");
        checkEq(0, glB.totalCalls, "default compactRegion via setGl(glB) made zero GL calls");

        boolean defaultCompactAllRejected = false;
        try {
            driver.compactFragmentedRegions(null, 0, 0.0f);
        } catch (IllegalStateException expected) {
            defaultCompactAllRejected = true;
        }
        check(defaultCompactAllRejected, "compactFragmentedRegions(null) via setGl(glB) rejected");
        checkEq(0, glB.totalCalls, "compactFragmentedRegions(null) via setGl(glB) made zero GL calls");

        // Also reject explicit compaction on glB when default gl is null.
        driver.setGl(null);
        boolean nullDefaultExplicitRejected = false;
        try {
            driver.compactRegion(glB, 0, 0, 0, 0, 0.0f);
        } catch (IllegalStateException expected) {
            nullDefaultExplicitRejected = true;
        }
        check(nullDefaultExplicitRejected, "explicit compactRegion(glB) rejected with null default gl");
        checkEq(0, glB.totalCalls, "explicit compactRegion(glB) with null default gl made zero GL calls");

        // Empty-dimension renderPass with foreign glB is also rejected when enabled.
        driver.setGl(glB);
        boolean emptyDimRenderRejected = false;
        try {
            driver.renderPass(99, VesselChunkRenderDriver.PASS_SOLID, 0.0d, 0.0d, 0.0d, id, id, openPlanes);
        } catch (IllegalStateException expected) {
            emptyDimRenderRejected = true;
        }
        check(emptyDimRenderRejected, "empty-dimension renderPass on glB rejected while glA owns live handles");
        checkEq(0, glB.totalCalls, "empty-dimension renderPass on glB made zero GL calls");

        // glA handles remain untouched and destroy(null) cleans them up strictly on glA.
        checkEq(origVbo, region.vboId(), "glA region VBO preserved");
        checkEq(origVao, region.vaoId(), "glA region VAO preserved");
        check(glA.buffers.containsKey(Integer.valueOf(origVbo)), "glA VBO still live");
        driver.destroy(null);
        checkEq(0, glB.totalCalls, "destroy(null) touched glB zero times");
        assertZeroGlLeaks(glA, "testCrossBackendRenderAndCompactionRejectedBeforeGlCalls-glA");
    }

    private static void testSharedEboGrowthRemapsSavedArrayBufferBinding() {
        FakeTerrainGl gl = new FakeTerrainGl(true, true);
        gl.forbidEboBindWithVaoZero = true;
        gl.forbidDeletedElementBufferBind = true;
        gl.forbidDeletedArrayBufferBind = true;
        VesselChunkRenderDriver driver = new VesselChunkRenderDriver(gl);

        int[] first = new int[VesselChunkRenderDriver.BUCKET_COUNT];
        int[] smallCount = new int[VesselChunkRenderDriver.BUCKET_COUNT];
        smallCount[0] = 4;
        ByteBuffer smallBuf = makePackedVertices(4, (byte) 0x15, 0);

        // (a) Initial creation while GL_ARRAY_BUFFER is 0 preserves 0.
        gl.bindBuffer(VesselChunkRenderDriver.GL_ARRAY_BUFFER, 0);
        check(driver.uploadSection(0, 0, 0, 0, 1L, smallBuf, first, smallCount,
                VesselChunkRenderDriver.CAVE_VIS_ALL), "initial upload with array buffer 0");
        checkEq(0, gl.getInteger(VesselChunkRenderDriver.GL_ARRAY_BUFFER_BINDING),
                "GL_ARRAY_BUFFER stays 0 after initial EBO creation");
        GpuRegion r0 = driver.region(0, 0, 0, 0);
        int oldEbo = driver.sharedEboId();
        check(oldEbo > 0, "initial shared EBO created");

        // (b) Failed growth while sharedEboId is bound to GL_ARRAY_BUFFER preserves oldEbo.
        int[] growCount = new int[VesselChunkRenderDriver.BUCKET_COUNT];
        growCount[0] = 2049 * 4;
        ByteBuffer growBuf = ByteBuffer.allocateDirect(growCount[0] * 20).order(ByteOrder.LITTLE_ENDIAN);
        gl.bindVertexArray(r0.vaoId());
        gl.bindBuffer(VesselChunkRenderDriver.GL_ARRAY_BUFFER, oldEbo);
        gl.throwOnNextBufferSubData = true;
        boolean failedGrowth = false;
        try {
            driver.uploadSection(0, 8, 0, 0, 1L, growBuf, first, growCount, VesselChunkRenderDriver.CAVE_VIS_ALL);
        } catch (RuntimeException expected) {
            failedGrowth = true;
        }
        check(failedGrowth, "simulated EBO growth failure propagated");
        checkEq(oldEbo, driver.sharedEboId(), "oldEbo stays live on failed growth");
        checkEq(oldEbo, gl.getInteger(VesselChunkRenderDriver.GL_ARRAY_BUFFER_BINDING),
                "GL_ARRAY_BUFFER stays oldEbo on failed growth");
        checkEq(oldEbo, gl.getInteger(VesselChunkRenderDriver.GL_ELEMENT_ARRAY_BUFFER_BINDING),
                "GL_ELEMENT_ARRAY_BUFFER stays oldEbo on failed growth");

        // (c) Successful 2049-quad growth while sharedEboId is bound to both EBO and GL_ARRAY_BUFFER.
        gl.bindVertexArray(r0.vaoId());
        gl.bindBuffer(VesselChunkRenderDriver.GL_ARRAY_BUFFER, oldEbo);
        check(driver.uploadSection(0, 8, 0, 0, 1L, growBuf, first, growCount,
                VesselChunkRenderDriver.CAVE_VIS_ALL), "2049-quad growth succeeds");
        int newEbo = driver.sharedEboId();
        check(newEbo > 0 && newEbo != oldEbo, "shared EBO replaced with newEbo");
        checkEq(newEbo, gl.getInteger(VesselChunkRenderDriver.GL_ARRAY_BUFFER_BINDING),
                "GL_ARRAY_BUFFER remapped to newEbo across both finally blocks");
        checkEq(newEbo, gl.getInteger(VesselChunkRenderDriver.GL_ELEMENT_ARRAY_BUFFER_BINDING),
                "GL_ELEMENT_ARRAY_BUFFER remapped to newEbo");
        checkEq(0, gl.deletedArrayBufferBindCount, "zero deleted GL_ARRAY_BUFFER binds on growth");
        checkEq(0, gl.deletedElementBufferBindCount, "zero deleted GL_ELEMENT_ARRAY_BUFFER binds on growth");

        // (d) Unrelated GL_ARRAY_BUFFER name is preserved across growth.
        int[] growCount2 = new int[VesselChunkRenderDriver.BUCKET_COUNT];
        growCount2[0] = 4097 * 4;
        ByteBuffer growBuf2 = ByteBuffer.allocateDirect(growCount2[0] * 20).order(ByteOrder.LITTLE_ENDIAN);
        gl.bindVertexArray(0);
        gl.bindBuffer(VesselChunkRenderDriver.GL_ARRAY_BUFFER, 888);
        check(driver.uploadSection(0, 16, 0, 0, 1L, growBuf2, first, growCount2,
                VesselChunkRenderDriver.CAVE_VIS_ALL), "4097-quad growth with unrelated array buffer");
        int ebo3 = driver.sharedEboId();
        check(ebo3 != newEbo, "shared EBO replaced on second growth");
        checkEq(888, gl.getInteger(VesselChunkRenderDriver.GL_ARRAY_BUFFER_BINDING),
                "unrelated GL_ARRAY_BUFFER 888 preserved across growth");

        // (e) Growth succeeds with VAO 0 and GL_ARRAY_BUFFER == ebo3, then region VBO upload throws:
        //     GL_ARRAY_BUFFER still remaps to ebo4 with zero deleted-buffer binds.
        int[] growCount3 = new int[VesselChunkRenderDriver.BUCKET_COUNT];
        growCount3[0] = 8193 * 4;
        ByteBuffer growBuf3 = ByteBuffer.allocateDirect(growCount3[0] * 20).order(ByteOrder.LITTLE_ENDIAN);
        driver.setInitialRegionVertices(64);
        gl.bindVertexArray(0);
        gl.bindBuffer(VesselChunkRenderDriver.GL_ARRAY_BUFFER, ebo3);
        gl.throwOnBufferDataSizeBytes = 65536L * 20L;
        boolean postGrowthThrew = false;
        try {
            driver.uploadSection(0, 24, 0, 0, 1L, growBuf3, first, growCount3,
                    VesselChunkRenderDriver.CAVE_VIS_ALL);
        } catch (RuntimeException expected) {
            postGrowthThrew = true;
        }
        gl.throwOnBufferDataSizeBytes = 0L;
        check(postGrowthThrew, "post-growth region VBO failure propagated");
        int ebo4 = driver.sharedEboId();
        check(ebo4 != ebo3, "shared EBO replaced before region VBO failure");
        checkEq(ebo4, gl.getInteger(VesselChunkRenderDriver.GL_ARRAY_BUFFER_BINDING),
                "GL_ARRAY_BUFFER remapped to ebo4 after post-growth throw");
        checkEq(0, gl.deletedArrayBufferBindCount, "zero deleted GL_ARRAY_BUFFER binds overall");
        checkEq(0, gl.deletedElementBufferBindCount, "zero deleted GL_ELEMENT_ARRAY_BUFFER binds overall");

        // (f) Zero GL_ARRAY_BUFFER stays zero on growth too.
        int[] growCount4 = new int[VesselChunkRenderDriver.BUCKET_COUNT];
        growCount4[0] = 16385 * 4;
        ByteBuffer growBuf4 = ByteBuffer.allocateDirect(growCount4[0] * 20).order(ByteOrder.LITTLE_ENDIAN);
        gl.bindBuffer(VesselChunkRenderDriver.GL_ARRAY_BUFFER, 0);
        check(driver.uploadSection(0, 32, 0, 0, 1L, growBuf4, first, growCount4,
                VesselChunkRenderDriver.CAVE_VIS_ALL), "16385-quad growth with zero array buffer");
        checkEq(0, gl.getInteger(VesselChunkRenderDriver.GL_ARRAY_BUFFER_BINDING),
                "zero GL_ARRAY_BUFFER stays zero after growth");

        driver.destroy(gl);
        assertZeroGlLeaks(gl, "testSharedEboGrowthRemapsSavedArrayBufferBinding");
    }

    private static void testConcurrentUnloadDoesNotHideSurvivingDimension() {
        FakeTerrainGl gl = new FakeTerrainGl(true, true);
        final VesselChunkRenderDriver driver = new VesselChunkRenderDriver(gl);
        driver.setMaxUnloadTombstones(0);

        // (a) Deterministic snapshot immutability: unloading A leaves prior [A, B] snapshot intact.
        driver.removeSection(10, 0, 0, 0, gl, 111L);
        driver.removeSection(20, 0, 0, 0, gl, 222L);
        try {
            Field dimsField = VesselChunkRenderDriver.class.getDeclaredField("dimensions");
            dimsField.setAccessible(true);
            Object[] snapBefore = (Object[]) dimsField.get(driver);
            checkEq(2, snapBefore.length, "snapshot contains [10, 20]");
            Object refA = snapBefore[0];
            Object refB = snapBefore[1];
            check(refA != null && refB != null, "both snapshot slots populated");

            driver.onWorldUnload(10, gl);
            Object[] snapAfterUnload = (Object[]) dimsField.get(driver);
            check(snapAfterUnload != snapBefore, "onWorldUnload publishes a new dimension array");
            check(snapBefore[0] == refA && snapBefore[1] == refB,
                    "prior [A, B] snapshot is not mutated or cleared in place by unload");
            checkEq(1, snapAfterUnload.length, "new snapshot contains only surviving B");
            check(snapAfterUnload[0] == refB, "new snapshot retains B instance");
            checkEq(Long.MIN_VALUE, driver.evictedWatermarkFloor(10), "unloaded dim 10 floor cleared");
            checkEq(222L, driver.evictedWatermarkFloor(20), "surviving dim 20 floor remains 222");

            driver.removeSection(30, 0, 0, 0, gl, 333L);
            Object[] snapAfterAdd = (Object[]) dimsField.get(driver);
            check(snapAfterAdd != snapAfterUnload, "getOrCreateDimension publishes a new dimension array");
            checkEq(1, snapAfterUnload.length, "post-unload snapshot length stays 1 after adding dim 30");
            check(snapAfterUnload[0] == refB, "post-unload snapshot slot 0 untouched after adding dim 30");
        } catch (ReflectiveOperationException e) {
            throw new AssertionError("reflection access to dimensions failed", e);
        }
        driver.destroy(gl);

        // (b) Concurrent stress: surviving dim 1 floor must never transiently read as Long.MIN_VALUE
        //     while sibling dimensions 0, 2, 3, 4 are repeatedly added and unloaded.
        final VesselChunkRenderDriver stress = new VesselChunkRenderDriver(gl);
        stress.setMaxUnloadTombstones(0);
        stress.removeSection(1, 0, 0, 0, gl, 9999L);
        final AtomicBoolean running = new AtomicBoolean(true);
        final AtomicReference<Throwable> readerErr = new AtomicReference<Throwable>();
        Thread reader = new Thread(new Runnable() {
            @Override public void run() {
                try {
                    while (running.get()) {
                        long floor = stress.evictedWatermarkFloor(1);
                        if (floor != 9999L) {
                            throw new AssertionError(
                                    "surviving dim 1 floor vanished: observed " + floor + " expected 9999");
                        }
                    }
                } catch (Throwable t) {
                    readerErr.set(t);
                }
            }
        });
        reader.setDaemon(true);
        reader.start();
        try {
            int[] siblings = new int[] { 0, 2, 3, 4 };
            for (int round = 0; round < 512; round++) {
                for (int i = 0; i < siblings.length; i++) {
                    stress.removeSection(siblings[i], 0, 0, 0, gl, 100L + siblings[i]);
                }
                for (int i = 0; i < siblings.length; i++) {
                    stress.onWorldUnload(siblings[i], gl);
                }
            }
        } finally {
            running.set(false);
            try {
                reader.join(2000L);
            } catch (InterruptedException ie) {
                Thread.currentThread().interrupt();
            }
        }
        check(readerErr.get() == null, "surviving dim concurrent lookup failed: " + readerErr.get());
        stress.destroy(gl);
        assertZeroGlLeaks(gl, "testConcurrentUnloadDoesNotHideSurvivingDimension");
    }

    private static void testExplicitUploadRejectsMismatchedAttachedBackend() {
        final String expectedMsg = "Cannot upload on a different TerrainGl than the attached backend";
        FakeTerrainGl glA = new FakeTerrainGl(true, true);
        FakeTerrainGl glB = new FakeTerrainGl(true, true);
        VesselChunkRenderDriver driver = new VesselChunkRenderDriver(glB);

        int[] first = new int[VesselChunkRenderDriver.BUCKET_COUNT];
        int[] count = new int[VesselChunkRenderDriver.BUCKET_COUNT];
        count[0] = 4;
        ByteBuffer buf = makePackedVertices(4, (byte) 0x77, 0);
        long epoch = driver.loadEpoch(0);

        String uploadMsg = null;
        try {
            driver.uploadSection(glA, 0, 0, 0, 0, 1L, buf, first, count,
                    VesselChunkRenderDriver.CAVE_VIS_ALL);
        } catch (IllegalStateException expected) {
            uploadMsg = expected.getMessage();
        }
        checkEq(expectedMsg, uploadMsg, "uploadSection rejects mismatched attached backend");
        checkEq(0, glA.totalCalls, "rejected uploadSection made zero GL calls on glA");
        checkEq(0, glB.totalCalls, "rejected uploadSection made zero GL calls on glB");
        check(glA.buffers.isEmpty() && glA.vaos.isEmpty(), "rejected uploadSection allocated nothing on glA");
        check(glB.buffers.isEmpty() && glB.vaos.isEmpty(), "rejected uploadSection allocated nothing on glB");
        check(driver.gl() == glB && driver.owningGl() == null, "glB stays attached with no owningGl");
        checkEq(0, driver.activeRegionCount(), "no region allocated after rejected uploadSection");
        checkEq(0, driver.sharedEboId(), "no shared EBO allocated after rejected uploadSection");

        String epochMsg = null;
        try {
            driver.uploadSectionWithEpoch(glA, 0, 0, 0, 0, 1L, buf, first, count,
                    VesselChunkRenderDriver.CAVE_VIS_ALL, epoch);
        } catch (IllegalStateException expected) {
            epochMsg = expected.getMessage();
        }
        checkEq(expectedMsg, epochMsg, "uploadSectionWithEpoch rejects mismatched attached backend");
        checkEq(0, glA.totalCalls, "rejected uploadSectionWithEpoch made zero GL calls on glA");
        checkEq(0, glB.totalCalls, "rejected uploadSectionWithEpoch made zero GL calls on glB");

        String staleEpochMsg = null;
        try {
            driver.uploadSectionWithEpoch(glA, 0, 0, 0, 0, 1L, buf, first, count,
                    VesselChunkRenderDriver.CAVE_VIS_ALL, epoch + 99L);
        } catch (IllegalStateException expected) {
            staleEpochMsg = expected.getMessage();
        }
        checkEq(expectedMsg, staleEpochMsg, "uploadSectionWithEpoch rejects mismatch before epoch check");
        checkEq(0L, driver.staleUploadsRejected(), "staleUploadsRejected unchanged on backend mismatch");
        checkEq(0, glA.totalCalls, "stale-epoch rejected upload made zero GL calls on glA");
        checkEq(0, glB.totalCalls, "stale-epoch rejected upload made zero GL calls on glB");

        String emptyMsg = null;
        try {
            driver.uploadSection(glA, 0, 0, 0, 0, 1L, ByteBuffer.allocateDirect(0),
                    new int[VesselChunkRenderDriver.BUCKET_COUNT],
                    new int[VesselChunkRenderDriver.BUCKET_COUNT],
                    VesselChunkRenderDriver.CAVE_VIS_NONE);
        } catch (IllegalStateException expected) {
            emptyMsg = expected.getMessage();
        }
        checkEq(expectedMsg, emptyMsg, "empty uploadSection rejects mismatched attached backend");
        checkEq(0, glA.totalCalls, "empty rejected upload made zero GL calls on glA");
        checkEq(0, glB.totalCalls, "empty rejected upload made zero GL calls on glB");

        check(!driver.uploadSection(null, 0, 0, 0, 0, 1L, buf, first, count,
                VesselChunkRenderDriver.CAVE_VIS_ALL), "explicit null targetGl still returns false");
        check(!driver.uploadSectionWithEpoch(null, 0, 0, 0, 0, 1L, buf, first, count,
                VesselChunkRenderDriver.CAVE_VIS_ALL, epoch),
                "explicit null targetGl with epoch still returns false");
        checkEq(0, glB.totalCalls, "explicit null targetGl made zero GL calls on glB");

        // Matching attached backend succeeds for both overloads.
        check(driver.uploadSection(glB, 0, 0, 0, 0, 1L, buf, first, count,
                VesselChunkRenderDriver.CAVE_VIS_ALL), "uploadSection succeeds on matching glB");
        check(driver.uploadSectionWithEpoch(glB, 0, 1, 0, 0, 1L, buf, first, count,
                VesselChunkRenderDriver.CAVE_VIS_ALL, epoch),
                "uploadSectionWithEpoch succeeds on matching glB");
        check(driver.owningGl() == glB, "owningGl is glB after matching uploads");
        checkEq(2, driver.activeSectionCount(), "two sections active on glB");
        checkEq(0, glA.totalCalls, "glA untouched after matching glB uploads");

        int glBCallsBeforeMismatch = glB.totalCalls;
        String liveMismatchMsg = null;
        try {
            driver.uploadSection(glA, 0, 2, 0, 0, 1L, buf, first, count,
                    VesselChunkRenderDriver.CAVE_VIS_ALL);
        } catch (IllegalStateException expected) {
            liveMismatchMsg = expected.getMessage();
        }
        checkEq(expectedMsg, liveMismatchMsg, "uploadSection rejects glA while glB is attached and live");
        checkEq(0, glA.totalCalls, "glA untouched after mismatch with live glB");
        checkEq(glBCallsBeforeMismatch, glB.totalCalls, "glB untouched after mismatch with live glB");

        driver.destroy(glB);
        assertZeroGlLeaks(glB, "testExplicitUploadRejectsMismatchedAttachedBackend-glB");

        // After detaching glB via setGl(null), explicit uploads on glA succeed without touching glB.
        FakeTerrainGl glA2 = new FakeTerrainGl(true, true);
        FakeTerrainGl glB2 = new FakeTerrainGl(true, true);
        VesselChunkRenderDriver driver2 = new VesselChunkRenderDriver();
        driver2.setGl(glB2);
        driver2.setGl(null);
        check(driver2.gl() == null && driver2.owningGl() == null, "driver2 detached with no owner");
        check(driver2.uploadSection(glA2, 0, 0, 0, 0, 1L, buf, first, count,
                VesselChunkRenderDriver.CAVE_VIS_ALL), "uploadSection on glA2 succeeds after setGl(null)");
        check(driver2.uploadSectionWithEpoch(glA2, 0, 1, 0, 0, 1L, buf, first, count,
                VesselChunkRenderDriver.CAVE_VIS_ALL, driver2.loadEpoch(0)),
                "uploadSectionWithEpoch on glA2 succeeds after setGl(null)");
        check(driver2.gl() == null, "driver2.gl() remains null after detached explicit uploads");
        check(driver2.owningGl() == glA2, "driver2.owningGl() is glA2");
        checkEq(2, driver2.activeSectionCount(), "two sections active on glA2");
        checkEq(0, glB2.totalCalls, "glB2 untouched after detach and glA2 upload");
        driver2.destroy(null);
        assertZeroGlLeaks(glA2, "testExplicitUploadRejectsMismatchedAttachedBackend-glA2");
        checkEq(0, glB2.totalCalls, "glB2 untouched across glA2 destroy");
    }

    private static void testFailedReplacementUploadPreservesExistingMesh() {
        FakeTerrainGl gl = new FakeTerrainGl(true, true);
        VesselChunkRenderDriver driver = new VesselChunkRenderDriver(gl);
        driver.setInitialRegionVertices(64);
        driver.setAutoCompact(false);

        int[] first = new int[VesselChunkRenderDriver.BUCKET_COUNT];
        int[] count = new int[VesselChunkRenderDriver.BUCKET_COUNT];
        count[0] = 8;
        check(driver.uploadSection(0, 0, 0, 0, 1L, makePackedVertices(8, (byte) 0xAA, 0),
                first, count, VesselChunkRenderDriver.CAVE_VIS_ALL), "initial gen 1 upload");
        GpuRegion region = driver.region(0, 0, 0, 0);
        int usedBefore = region.usedVertices();
        int vboBefore = region.vboId();

        // Fail replacement upload (bufferSubData) -> old mesh, bytes, region, and sectionCount stay intact.
        gl.throwOnNextBufferSubData = true;
        int[] bigCount = new int[VesselChunkRenderDriver.BUCKET_COUNT];
        bigCount[0] = 16;
        boolean threw = false;
        try {
            driver.uploadSection(0, 0, 0, 0, 2L, makePackedVertices(16, (byte) 0xBB, 0),
                    first, bigCount, VesselChunkRenderDriver.CAVE_VIS_NONE);
        } catch (RuntimeException expected) {
            threw = true;
        }
        check(threw, "replacement upload failure propagated");
        checkEq(1, driver.activeRegionCount(), "region kept alive on failed replacement");
        checkEq(1, driver.activeSectionCount(), "section count kept on failed replacement");
        checkEq(usedBefore, region.usedVertices(), "staged replacement slice freed on failure");
        checkEq(vboBefore, region.vboId(), "VBO handle unchanged when replacement fit");
        checkEq((byte) 0xAA, gl.buffers.get(Integer.valueOf(region.vboId()))[0], "old gen 1 bytes preserved");

        // Retry with same gen 2 succeeds and frees old slice.
        check(driver.uploadSection(0, 0, 0, 0, 2L, makePackedVertices(16, (byte) 0xBB, 0),
                first, bigCount, VesselChunkRenderDriver.CAVE_VIS_NONE), "retry gen 2 succeeds");
        checkEq(16, region.usedVertices(), "old 8-vertex slice released after gen 2 commit");
        checkEq(1, driver.activeSectionCount(), "section count still 1");

        // Replacement that requires grow also preserves old mesh when bufferSubData throws.
        gl.throwOnNextBufferSubData = true;
        int[] hugeCount = new int[VesselChunkRenderDriver.BUCKET_COUNT];
        hugeCount[0] = 80;
        threw = false;
        try {
            driver.uploadSection(0, 0, 0, 0, 3L, makePackedVertices(80, (byte) 0xCC, 0),
                    first, hugeCount, VesselChunkRenderDriver.CAVE_VIS_ALL);
        } catch (RuntimeException expected) {
            threw = true;
        }
        check(threw, "grown replacement upload failure propagated");
        checkEq(1, driver.activeSectionCount(), "section preserved after failed grown replacement");
        checkEq(16, region.usedVertices(), "old 16-vertex mesh preserved after failed grown replacement");

        driver.destroy(gl);
        assertZeroGlLeaks(gl, "testFailedReplacementUploadPreservesExistingMesh");
    }

    private static void testExplicitUploadOwningBackendDestroyNullZeroLeaks() {
        FakeTerrainGl explicitGl = new FakeTerrainGl(true, true);
        VesselChunkRenderDriver unattached = new VesselChunkRenderDriver();
        check(unattached.gl() == null, "driver starts unattached");

        int[] first = new int[VesselChunkRenderDriver.BUCKET_COUNT];
        int[] count = new int[VesselChunkRenderDriver.BUCKET_COUNT];
        count[0] = 4;
        check(unattached.uploadSection(explicitGl, 0, 0, 0, 0, 1L, makePackedVertices(4, (byte) 0x55, 0),
                first, count, VesselChunkRenderDriver.CAVE_VIS_ALL), "explicit upload on unattached driver");
        check(explicitGl.buffers.size() == 2 && explicitGl.vaos.size() == 1, "explicit GL owns 2 buffers and 1 VAO");
        check(unattached.gl() == null, "default gl() remains null");

        unattached.destroy(null);
        assertZeroGlLeaks(explicitGl, "testExplicitUploadOwningBackendDestroyNullZeroLeaks");
        checkEq(0, unattached.activeRegionCount(), "activeRegionCount 0 after destroy(null)");
        checkEq(0, unattached.sharedEboId(), "sharedEboId 0 after destroy(null)");
    }

    private static void testTextureCaptureThrowRestoresActiveTextureUnit() {
        FakeTerrainGl gl = new FakeTerrainGl(true, true);
        VesselChunkRenderDriver driver = new VesselChunkRenderDriver(gl);
        uploadSingleQuadSection(driver, 0, 0, 0, 0, 1L, 0, 1, VesselChunkRenderDriver.CAVE_VIS_ALL);

        int initialUnit = VesselChunkRenderDriver.GL_TEXTURE0 + 5;
        gl.activeTexture = initialUnit;
        gl.boundTextures2D.put(Integer.valueOf(VesselChunkRenderDriver.GL_TEXTURE0), Integer.valueOf(301));
        gl.boundTextures2D.put(Integer.valueOf(VesselChunkRenderDriver.GL_TEXTURE0 + 2), Integer.valueOf(302));
        gl.throwOnNextGetTexBinding2D = true;

        boolean threw = false;
        try {
            float[] id = identity4x4();
            driver.renderPass(0, 0, 8, 8, 8, id, id, new float[24], null, 700, 702, null, null);
        } catch (RuntimeException expected) {
            threw = true;
        }
        check(threw, "texture binding query failure propagated");
        checkEq(initialUnit, gl.activeTexture, "GL_ACTIVE_TEXTURE restored when capture throws");
        checkEq(Integer.valueOf(301), gl.boundTextures2D.get(Integer.valueOf(VesselChunkRenderDriver.GL_TEXTURE0)),
                "unit 0 texture not clobbered when capture throws");
        checkEq(Integer.valueOf(302), gl.boundTextures2D.get(Integer.valueOf(VesselChunkRenderDriver.GL_TEXTURE0 + 2)),
                "unit 2 texture not clobbered when capture throws");

        driver.destroy(gl);
        assertZeroGlLeaks(gl, "testTextureCaptureThrowRestoresActiveTextureUnit");
    }

    private static void testUnassignedSlot6VisibleFromAllSixCardinalDirections() {
        checkEq(7, VesselChunkRenderDriver.BUCKETS_PER_PASS, "BUCKETS_PER_PASS == 7");
        checkEq(28, VesselChunkRenderDriver.BUCKET_COUNT, "BUCKET_COUNT == 28");
        checkEq(6, VesselChunkRenderDriver.FACE_UNASSIGNED, "FACE_UNASSIGNED == 6");
        checkEq(27, VesselChunkRenderDriver.bucketIndex(
                VesselChunkRenderDriver.PASS_TRANSLUCENT, VesselChunkRenderDriver.FACE_UNASSIGNED),
                "bucketIndex(TRANSLUCENT, UNASSIGNED) == 27");

        FakeTerrainGl gl = new FakeTerrainGl(true, true);
        VesselChunkRenderDriver driver = new VesselChunkRenderDriver(gl);
        int[] first = new int[VesselChunkRenderDriver.BUCKET_COUNT];
        int[] count = new int[VesselChunkRenderDriver.BUCKET_COUNT];
        int cursor = 0;
        for (int f = 0; f < VesselChunkRenderDriver.BUCKETS_PER_PASS; f++) {
            int b = VesselChunkRenderDriver.bucketIndex(VesselChunkRenderDriver.PASS_SOLID, f);
            first[b] = cursor;
            count[b] = 4;
            cursor += 4;
        }
        int cutUnassigned = VesselChunkRenderDriver.bucketIndex(
                VesselChunkRenderDriver.PASS_CUTOUT, VesselChunkRenderDriver.FACE_UNASSIGNED);
        first[cutUnassigned] = cursor;
        count[cutUnassigned] = 4;
        cursor += 4;
        int tlUnassigned = VesselChunkRenderDriver.bucketIndex(
                VesselChunkRenderDriver.PASS_TRANSLUCENT, VesselChunkRenderDriver.FACE_UNASSIGNED);
        first[tlUnassigned] = cursor;
        count[tlUnassigned] = 4;
        cursor += 4;

        ByteBuffer verts = makePackedVertices(cursor, (byte) 0x33, 0);
        check(driver.uploadSection(0, 0, 0, 0, 1L, verts, first, count, VesselChunkRenderDriver.CAVE_VIS_ALL),
                "upload 28-bucket section with slot 6 quads");

        float[] openPlanes = new float[24];
        float[] id = identity4x4();
        RenderStats stats = new RenderStats();
        double[][] cams = {
                { 8.0d, -24.0d, 8.0d },
                { 8.0d, 40.0d, 8.0d },
                { 8.0d, 8.0d, -24.0d },
                { 8.0d, 8.0d, 40.0d },
                { -24.0d, 8.0d, 8.0d },
                { 40.0d, 8.0d, 8.0d }
        };
        for (int d = 0; d < cams.length; d++) {
            double cx = cams[d][0];
            double cy = cams[d][1];
            double cz = cams[d][2];
            check(driver.renderPass(0, VesselChunkRenderDriver.PASS_SOLID, cx, cy, cz, id, id, openPlanes, null, stats),
                    "solid dir " + d);
            checkEq(6, stats.quadsDrawn, "solid dir " + d + " draws 5 cardinal + 1 unassigned");
            checkEq(1, stats.facesBackfaceCulled, "solid dir " + d + " culls 1 opposite cardinal face");

            check(driver.renderPass(0, VesselChunkRenderDriver.PASS_CUTOUT, cx, cy, cz, id, id, openPlanes, null, stats),
                    "cutout dir " + d);
            checkEq(1, stats.quadsDrawn, "cutout dir " + d + " keeps slot 6 quad");
            checkEq(0, stats.facesBackfaceCulled, "cutout dir " + d + " culls 0");

            check(driver.renderPass(0, VesselChunkRenderDriver.PASS_TRANSLUCENT, cx, cy, cz, id, id, openPlanes, null, stats),
                    "translucent dir " + d);
            checkEq(1, stats.quadsDrawn, "translucent dir " + d + " keeps slot 27 quad");
            checkEq(0, stats.facesBackfaceCulled, "translucent dir " + d + " culls 0");
        }

        // Diagonal corner culls 3 cardinal faces while keeping the other 3 plus slot 6.
        check(driver.renderPass(0, VesselChunkRenderDriver.PASS_SOLID, -24.0d, -24.0d, -24.0d, id, id, openPlanes, null, stats),
                "solid diagonal");
        checkEq(4, stats.quadsDrawn, "solid diagonal draws 3 cardinal + 1 unassigned");
        checkEq(3, stats.facesBackfaceCulled, "solid diagonal culls 3 cardinal");
        check(driver.renderPass(0, VesselChunkRenderDriver.PASS_CUTOUT, -24.0d, -24.0d, -24.0d, id, id, openPlanes, null, stats),
                "cutout diagonal");
        checkEq(1, stats.quadsDrawn, "cutout diagonal keeps slot 6");

        driver.setBackfaceCullingEnabled(false);
        check(driver.renderPass(0, VesselChunkRenderDriver.PASS_SOLID, -24.0d, -24.0d, -24.0d, id, id, openPlanes, null, stats),
                "solid cull disabled");
        checkEq(7, stats.quadsDrawn, "solid cull disabled draws all 7 buckets");
        driver.setBackfaceCullingEnabled(true);

        // Legacy 24-element upload expands cleanly into 28 slots and clears prior slot 6 quads.
        int[] legacyFirst = new int[24];
        int[] legacyCount = new int[24];
        int legacyCutNorth = VesselChunkRenderDriver.PASS_CUTOUT * 6 + VesselChunkRenderDriver.FACE_NORTH;
        int legacyTlEast = VesselChunkRenderDriver.PASS_TRANSLUCENT * 6 + VesselChunkRenderDriver.FACE_EAST;
        legacyFirst[legacyCutNorth] = 0;
        legacyCount[legacyCutNorth] = 4;
        legacyFirst[legacyTlEast] = 4;
        legacyCount[legacyTlEast] = 4;
        ByteBuffer legacyVerts = makePackedVertices(8, (byte) 0x44, 0);
        check(driver.uploadSection(0, 0, 0, 0, 2L, legacyVerts, legacyFirst, legacyCount, VesselChunkRenderDriver.CAVE_VIS_ALL),
                "legacy 24-bucket replacement accepted");
        check(driver.renderPass(0, VesselChunkRenderDriver.PASS_SOLID, 8.0d, 8.0d, 8.0d, id, id, openPlanes, null, stats),
                "legacy solid empty");
        checkEq(0, stats.quadsDrawn, "legacy replacement clears old solid slot 6");
        check(driver.renderPass(0, VesselChunkRenderDriver.PASS_CUTOUT, 8.0d, 8.0d, -24.0d, id, id, openPlanes, null, stats),
                "legacy cutout north visible from north");
        checkEq(1, stats.quadsDrawn, "legacy cutout north drawn");
        check(driver.renderPass(0, VesselChunkRenderDriver.PASS_CUTOUT, 8.0d, 8.0d, 40.0d, id, id, openPlanes, null, stats),
                "legacy cutout north culled from south");
        checkEq(0, stats.quadsDrawn, "legacy cutout north culled from south");
        checkEq(1, stats.facesBackfaceCulled, "legacy cutout north recorded as backface culled");
        check(driver.renderPass(0, VesselChunkRenderDriver.PASS_TRANSLUCENT, 40.0d, 8.0d, 8.0d, id, id, openPlanes, null, stats),
                "legacy translucent east visible from east");
        checkEq(1, stats.quadsDrawn, "legacy translucent east drawn");
        check(driver.renderPass(0, VesselChunkRenderDriver.PASS_TRANSLUCENT, -24.0d, 8.0d, 8.0d, id, id, openPlanes, null, stats),
                "legacy translucent east culled from west");
        checkEq(0, stats.quadsDrawn, "legacy translucent east culled from west");

        driver.destroy(gl);
        assertZeroGlLeaks(gl, "testUnassignedSlot6VisibleFromAllSixCardinalDirections");
    }

    private static void testTerrainVaoLoc5AfterGrowCompactAndDefaultZero() {
        final FakeTerrainGl gl = new FakeTerrainGl(true, true);
        final VesselChunkRenderDriver driver = new VesselChunkRenderDriver(gl);
        driver.setInitialRegionVertices(64);
        checkEq(0, driver.defaultWaterEntityId(), "defaultWaterEntityId initially 0");
        driver.setDefaultWaterEntityId(-5);
        checkEq(0, driver.defaultWaterEntityId(), "defaultWaterEntityId clamps negative to 0");
        driver.setDefaultWaterEntityId(70000);
        checkEq(65535, driver.defaultWaterEntityId(), "defaultWaterEntityId clamps > 65535");
        driver.setDefaultWaterEntityId(0);

        int[] first = new int[VesselChunkRenderDriver.BUCKET_COUNT];
        int[] count = new int[VesselChunkRenderDriver.BUCKET_COUNT];
        count[0] = 4;
        // Upload section in slot 7: byte offset 6 holds chunk_id = 7, never aliased as mc_Entity.
        int slot7 = VesselChunkRenderDriver.sectionSlot(7, 0, 0);
        checkEq(7, slot7, "section (7,0,0) maps to slot 7");
        ByteBuffer slot7Buf = makePackedVertices(4, (byte) 0x05, slot7);
        check(driver.uploadSection(0, 7, 0, 0, 1L, slot7Buf, first, count, VesselChunkRenderDriver.CAVE_VIS_ALL),
                "loc5 initial slot-7 upload");

        final GpuRegion region = driver.region(0, 0, 0, 0);
        int initialVbo = region.vboId();
        checkEq(0, region.entitySidecarVboId(), "no sidecar VBO attached initially");
        FakeVao vao = gl.vaos.get(Integer.valueOf(region.vaoId()));
        assertAttr(vao, 0, true, 4, VesselChunkRenderDriver.GL_UNSIGNED_SHORT, false, 20, 0L);
        FakeAttr loc5 = vao.attrs.get(Integer.valueOf(ShaderGbufferBridge.ATTR_LOC_MC_ENTITY));
        check(loc5 == null || !loc5.enabled, "loc5 stays disabled without sidecar VBO");
        check(loc5 == null || loc5.boundBuffer != initialVbo, "loc5 never points at main 20B VBO");

        // Byte offset 6 remains strictly chunk_id (7) for a_PosChunkId.w.
        byte[] rawInitial = gl.buffers.get(Integer.valueOf(initialVbo));
        ByteBuffer viewInitial = ByteBuffer.wrap(rawInitial).order(ByteOrder.LITTLE_ENDIAN);
        for (int v = 0; v < 4; v++) {
            checkEq(7, viewInitial.getShort(v * 20 + 6) & 0xFFFF, "offset 6 stays chunk_id 7 on vertex " + v);
        }

        // Drawing without a sidecar sets generic loc 5 to (0,0,0,0), overwriting any stale value.
        gl.genericAttrib5 = new float[] { 9999.0f, 1.0f, 2.0f, 3.0f };
        gl.genericAttrib5Calls = 0;
        float[] id = identity4x4();
        float[] openPlanes = new float[24];
        for (int i = 0; i < 6; i++) {
            openPlanes[i * 4 + 3] = 1000.0f;
        }
        check(driver.renderPass(0, VesselChunkRenderDriver.PASS_SOLID, 0.0d, 0.0d, 0.0d, id, id, openPlanes),
                "solid renderPass without sidecar succeeds");
        checkEq(1, gl.genericAttrib5Calls, "solid renderPass wrote generic loc 5 once");
        check(gl.genericAttrib5AtLastDraw[0] == 0.0f && gl.genericAttrib5AtLastDraw[1] == 0.0f
                && gl.genericAttrib5AtLastDraw[2] == 0.0f && gl.genericAttrib5AtLastDraw[3] == 0.0f,
                "solid renderPass draws with generic loc 5 = (0,0,0,0)");
        check(gl.genericAttrib5[0] == 0.0f && gl.genericAttrib5[3] == 0.0f,
                "generic loc 5 stays (0,0,0,0) after solid pass");

        // Translucent pass applies configured defaultWaterEntityId during draw and resets to (0,0,0,0).
        int[] waterCount = new int[VesselChunkRenderDriver.BUCKET_COUNT];
        waterCount[VesselChunkRenderDriver.bucketIndex(
                VesselChunkRenderDriver.PASS_TRANSLUCENT, VesselChunkRenderDriver.FACE_UP)] = 4;
        ByteBuffer waterBuf = makePackedVertices(4, (byte) 0x09, VesselChunkRenderDriver.sectionSlot(1, 0, 0));
        check(driver.uploadSection(0, 1, 0, 0, 1L, waterBuf, first, waterCount, VesselChunkRenderDriver.CAVE_VIS_ALL),
                "upload translucent section");
        driver.setDefaultWaterEntityId(32000);
        gl.genericAttrib5Calls = 0;
        check(driver.renderPass(0, VesselChunkRenderDriver.PASS_TRANSLUCENT, 16.0d, 32.0d, 16.0d, id, id, openPlanes),
                "translucent renderPass with defaultWaterEntityId succeeds");
        check(gl.genericAttrib5AtLastDraw[0] == 32000.0f && gl.genericAttrib5AtLastDraw[1] == 0.0f
                && gl.genericAttrib5AtLastDraw[2] == 0.0f && gl.genericAttrib5AtLastDraw[3] == 0.0f,
                "translucent renderPass draws with generic loc 5 = (32000,0,0,0)");
        check(gl.genericAttrib5[0] == 0.0f && gl.genericAttrib5[1] == 0.0f
                && gl.genericAttrib5[2] == 0.0f && gl.genericAttrib5[3] == 0.0f,
                "generic loc 5 reset to (0,0,0,0) after translucent pass");
        // Solid pass still receives (0,0,0,0) even when defaultWaterEntityId is non-zero.
        check(driver.renderPass(0, VesselChunkRenderDriver.PASS_SOLID, 0.0d, 0.0d, 0.0d, id, id, openPlanes),
                "solid renderPass ignores defaultWaterEntityId");
        check(gl.genericAttrib5AtLastDraw[0] == 0.0f, "solid pass still sees (0,0,0,0)");

        // Validation for attachEntitySidecarVbo / detachEntitySidecarVbo.
        expectThrows(IllegalArgumentException.class, "attach sidecarVboId=0 rejected", new Runnable() {
            @Override public void run() {
                driver.attachEntitySidecarVbo(0, 0, 0, 0, 0);
            }
        });
        expectThrows(IllegalArgumentException.class, "attach sidecarVboId=-1 rejected", new Runnable() {
            @Override public void run() {
                driver.attachEntitySidecarVbo(0, 0, 0, 0, -1);
            }
        });
        expectThrows(IllegalArgumentException.class, "attach region main VBO as sidecar rejected", new Runnable() {
            @Override public void run() {
                driver.attachEntitySidecarVbo(0, 0, 0, 0, region.vboId());
            }
        });
        final FakeTerrainGl otherGl = new FakeTerrainGl(true, true);
        expectThrows(IllegalStateException.class, "attach on wrong TerrainGl rejected", new Runnable() {
            @Override public void run() {
                driver.attachEntitySidecarVbo(otherGl, 0, 0, 0, 0, 999);
            }
        });
        checkEq(0, otherGl.totalCalls, "rejected attach made 0 GL calls on otherGl");
        check(!driver.attachEntitySidecarVbo(null, 0, 0, 0, 0, 999), "attach null gl returns false");
        check(!driver.attachEntitySidecarVbo(99, 0, 0, 0, 999), "attach missing dim returns false");
        check(!driver.attachEntitySidecarVbo(0, 9, 0, 0, 999), "attach missing region returns false");
        check(!driver.detachEntitySidecarVbo(0, 0, 0, 0), "detach when none attached returns false");
        check(!driver.detachEntitySidecarVbo(null, 0, 0, 0, 0), "detach null gl returns false");
        expectThrows(IllegalStateException.class, "detach on wrong TerrainGl rejected", new Runnable() {
            @Override public void run() {
                driver.detachEntitySidecarVbo(otherGl, 0, 0, 0, 0);
            }
        });
        checkEq(0, otherGl.totalCalls, "rejected detach made 0 GL calls on otherGl");

        // Allocate a separate caller-owned u16 sidecar VBO with high unsigned IDs (32000, 40000, 65535, 0).
        int sidecar1 = gl.genBuffers();
        ByteBuffer scBytes = ByteBuffer.allocateDirect(8).order(ByteOrder.nativeOrder());
        scBytes.putShort((short) 32000);
        scBytes.putShort((short) 40000);
        scBytes.putShort((short) 65535);
        scBytes.putShort((short) 0);
        scBytes.flip();
        gl.bindBuffer(VesselChunkRenderDriver.GL_ARRAY_BUFFER, sidecar1);
        gl.bufferData(VesselChunkRenderDriver.GL_ARRAY_BUFFER, scBytes, 0x88E4);
        int sidecar2 = gl.genBuffers();

        FakeVao callerVao = new FakeVao();
        callerVao.boundEbo = 555;
        gl.vaos.put(Integer.valueOf(500), callerVao);
        gl.boundVao = 500;
        gl.boundElementArrayBuffer = 555;
        gl.boundArrayBuffer = 501;

        check(driver.attachEntitySidecarVbo(0, 0, 0, 0, sidecar1), "attach sidecar1 succeeds");
        checkEq(sidecar1, region.entitySidecarVboId(), "region tracks sidecar1");
        checkEq(500, gl.boundVao, "attach restored caller VAO");
        checkEq(501, gl.boundArrayBuffer, "attach restored caller ARRAY_BUFFER");
        checkEq(555, gl.boundElementArrayBuffer, "attach restored caller EBO");
        assertAttr(vao, 5, false, 1, VesselChunkRenderDriver.GL_UNSIGNED_SHORT, false, 2, 0L);
        checkEq(sidecar1, vao.attrs.get(Integer.valueOf(5)).boundBuffer, "loc5 points to sidecar1");
        // Verify sidecar data and untouched main VBO chunk_id at byte 6.
        byte[] scRaw = gl.buffers.get(Integer.valueOf(sidecar1));
        ByteBuffer scView = ByteBuffer.wrap(scRaw).order(ByteOrder.nativeOrder());
        checkEq(32000, scView.getShort(0) & 0xFFFF, "sidecar1 elem 0 = 32000");
        checkEq(40000, scView.getShort(2) & 0xFFFF, "sidecar1 elem 1 = 40000");
        checkEq(65535, scView.getShort(4) & 0xFFFF, "sidecar1 elem 2 = 65535");
        checkEq(0, scView.getShort(6) & 0xFFFF, "sidecar1 elem 3 = 0");
        ByteBuffer mainCheck = ByteBuffer.wrap(gl.buffers.get(Integer.valueOf(region.vboId())))
                .order(ByteOrder.LITTLE_ENDIAN);
        checkEq(7, mainCheck.getShort(6) & 0xFFFF, "main VBO offset 6 still holds chunk_id 7");

        // Drawing when sidecar is attached skips generic vertexAttrib4f(5, ...).
        gl.genericAttrib5Calls = 0;
        check(driver.renderPass(0, VesselChunkRenderDriver.PASS_TRANSLUCENT, 16.0d, 32.0d, 16.0d, id, id, openPlanes),
                "translucent renderPass with sidecar succeeds");
        checkEq(0, gl.genericAttrib5Calls, "renderPass skips generic loc 5 write when sidecar attached");

        // Re-attaching swaps to sidecar2; detach disables loc 5 without deleting caller-owned VBOs.
        check(driver.attachEntitySidecarVbo(0, 0, 0, 0, sidecar2), "re-attach sidecar2 succeeds");
        checkEq(sidecar2, region.entitySidecarVboId(), "region tracks sidecar2");
        checkEq(sidecar2, vao.attrs.get(Integer.valueOf(5)).boundBuffer, "loc5 points to sidecar2");
        check(driver.detachEntitySidecarVbo(0, 0, 0, 0), "detach sidecar2 succeeds");
        checkEq(0, region.entitySidecarVboId(), "region sidecar cleared after detach");
        check(!vao.attrs.get(Integer.valueOf(5)).enabled, "loc5 disabled after detach");
        checkEq(500, gl.boundVao, "detach restored caller VAO");
        checkEq(501, gl.boundArrayBuffer, "detach restored caller ARRAY_BUFFER");
        check(gl.buffers.containsKey(Integer.valueOf(sidecar1)), "sidecar1 not deleted by driver");
        check(gl.buffers.containsKey(Integer.valueOf(sidecar2)), "sidecar2 not deleted by driver");
        check(!driver.detachEntitySidecarVbo(0, 0, 0, 0), "second detach returns false");

        // Growing the region while sidecar1 is attached clears the attachment and disables loc 5
        // without deleting sidecar1 so shifted/grown slices never read stale sidecar IDs.
        check(driver.attachEntitySidecarVbo(0, 0, 0, 0, sidecar1), "attach sidecar1 before grow");
        int growVerts = region.capacityVertices() + 4;
        int[] growCount = new int[VesselChunkRenderDriver.BUCKET_COUNT];
        growCount[0] = growVerts;
        ByteBuffer growBuf = ByteBuffer.allocateDirect(growVerts * 20).order(ByteOrder.LITTLE_ENDIAN);
        check(driver.uploadSection(0, 2, 0, 0, 1L, growBuf, first, growCount, VesselChunkRenderDriver.CAVE_VIS_ALL),
                "loc5 grow upload");
        int grownVbo = region.vboId();
        check(grownVbo != initialVbo, "loc5 region VBO grew to new handle");
        checkEq(0, region.entitySidecarVboId(), "grow clears sidecar attachment");
        check(!vao.attrs.get(Integer.valueOf(5)).enabled, "loc5 disabled after grow");
        check(gl.buffers.containsKey(Integer.valueOf(sidecar1)), "grow does not delete caller-owned sidecar1");

        // Re-attach before explicit compaction, verify compaction also clears attachment cleanly.
        check(driver.attachEntitySidecarVbo(0, 0, 0, 0, sidecar2), "re-attach sidecar2 before compact");
        driver.setAutoCompact(false);
        check(driver.removeSection(0, 7, 0, 0), "loc5 remove section 7");
        check(driver.removeSection(0, 1, 0, 0), "loc5 remove section 1");
        int preCompactVbo = region.vboId();
        check(driver.compactRegion(0, 0, 0, 0, 0.0f), "loc5 explicit compaction succeeds");
        int postCompactVbo = region.vboId();
        check(postCompactVbo != preCompactVbo, "loc5 compaction swapped VBO");
        checkEq(0, region.entitySidecarVboId(), "compaction clears sidecar attachment");
        check(!vao.attrs.get(Integer.valueOf(5)).enabled, "loc5 disabled after compaction");
        check(gl.buffers.containsKey(Integer.valueOf(sidecar2)), "compaction does not delete caller-owned sidecar2");

        // Re-attach after compaction, then destroy: caller-owned sidecar stays intact for caller cleanup.
        check(driver.attachEntitySidecarVbo(0, 0, 0, 0, sidecar2), "re-attach sidecar2 after compact");
        driver.destroy(gl);
        check(gl.buffers.containsKey(Integer.valueOf(sidecar2)), "destroy does not delete caller-owned sidecar2");
        gl.deleteBuffers(sidecar1);
        gl.deleteBuffers(sidecar2);
        gl.vaos.remove(Integer.valueOf(500));
        assertZeroGlLeaks(gl, "testTerrainVaoLoc5AfterGrowCompactAndDefaultZero");
    }
    private static void testVanillaChunkEntityAttrib21LifecycleRebindAndZeroLeaks() {
        FakeSidecarGl gl = new FakeSidecarGl();
        gl.createVao(10);
        gl.createVao(11);
        gl.boundVao = 77;
        gl.boundArrayBuffer = 88;

        VanillaChunkEntityAttrib21 mgr = new VanillaChunkEntityAttrib21(gl);
        check(!mgr.isClosed(), "sidecar initially open");
        checkEq(0, mgr.trackedCount(), "sidecar initially empty");
        checkEq(0, mgr.bufferIdForVao(10), "untracked VAO buffer is 0");
        checkEq(0, mgr.vertexCountForVao(10), "untracked VAO vertexCount is 0");

        // Non-positive VAO IDs are no-ops.
        short[] sample = new short[] { 0, 8, 10008, 20000, 32000, (short) 40000, (short) 65535 };
        check(!mgr.upload(0, sample), "upload vao=0 returns false");
        check(!mgr.upload(-1, sample), "upload vao=-1 returns false");
        checkEq(0, gl.totalCalls, "upload invalid VAO makes 0 GL calls");

        // First upload allocates VBO, binds loc 5, uploads exact u16 bytes, restores bindings.
        check(mgr.upload(10, sample), "upload vao=10 succeeds");
        checkEq(77, gl.boundVao, "saved VAO restored after upload");
        checkEq(88, gl.boundArrayBuffer, "saved ARRAY_BUFFER restored after upload");
        checkEq(1, mgr.trackedCount(), "trackedCount=1");
        checkEq(1L, mgr.totalUploads(), "totalUploads=1");
        int vbo10 = mgr.bufferIdForVao(10);
        check(vbo10 > 0, "sidecar VBO allocated");
        checkEq(sample.length, mgr.vertexCountForVao(10), "vertexCount matches sample");
        assertSidecarAttr(gl, 10, true, vbo10, 0);
        assertSidecarData(gl, vbo10, new int[] { 0, 8, 10008, 20000, 32000, 40000, 65535 });
        checkEq(VanillaChunkEntityAttrib21.GL_STATIC_DRAW, gl.lastUsage, "upload uses GL_STATIC_DRAW");

        // Uploading when VAO 10 is already bound skips redundant bindVertexArray.
        gl.boundVao = 10;
        int bindVaoBefore = gl.bindVaoCalls;
        int genBefore = gl.genBufferCalls;
        check(mgr.upload(10, sample, 2, 3), "re-upload slice on vao=10 succeeds");
        checkEq(bindVaoBefore, gl.bindVaoCalls, "already-bound VAO skips bindVertexArray");
        checkEq(genBefore, gl.genBufferCalls, "re-upload reuses existing VBO");
        checkEq(vbo10, mgr.bufferIdForVao(10), "VBO handle reused on re-upload");
        checkEq(1, gl.buffers.size(), "no leaked buffer on re-upload");
        checkEq(3, mgr.vertexCountForVao(10), "vertexCount updated to slice length");
        checkEq(88, gl.boundArrayBuffer, "saved ARRAY_BUFFER restored on re-upload");
        assertSidecarData(gl, vbo10, new int[] { 10008, 20000, 32000 });

        // Simulate external VAO state reset, then rebind.
        FakeSidecarVao vao10 = gl.vaos.get(Integer.valueOf(10));
        vao10.enabled = false;
        vao10.boundBuffer = 0;
        vao10.stride = 0;
        vao10.divisor = 3;
        gl.boundVao = 77;
        check(mgr.rebind(10), "rebind vao=10 succeeds");
        assertSidecarAttr(gl, 10, true, vbo10, 0);
        checkEq(77, gl.boundVao, "saved VAO restored after rebind");
        checkEq(88, gl.boundArrayBuffer, "saved ARRAY_BUFFER restored after rebind");
        check(!mgr.rebind(999), "rebind untracked VAO returns false");
        check(!mgr.rebind(0), "rebind vao=0 returns false");

        // Empty/null upload detaches live VAO, disables loc 5, deletes VBO.
        check(!mgr.upload(10, null, 0, 0), "null upload detaches vao=10");
        check(!vao10.enabled, "loc 5 disabled after null upload detach");
        checkEq(0, mgr.trackedCount(), "trackedCount=0 after detach");
        checkEq(0, gl.buffers.size(), "0 leaked buffers after detach");
        checkEq(77, gl.boundVao, "saved VAO restored after detach");
        check(!mgr.detach(10), "second detach returns false");

        // release(vaoId) deletes VBO without calling bindVertexArray (safe on already-deleted VAO).
        check(mgr.upload(10, new short[] { 0, 0, 0, 0 }), "all-zero upload tracked");
        assertSidecarData(gl, mgr.bufferIdForVao(10), new int[] { 0, 0, 0, 0 });
        gl.deleteVao(10);
        int bindBeforeRelease = gl.bindVaoCalls;
        check(mgr.release(10), "release deleted vao=10 returns true");
        checkEq(bindBeforeRelease, gl.bindVaoCalls, "release does not bind VAO");
        check(!mgr.release(10), "second release returns false");
        checkEq(0, gl.buffers.size(), "0 leaked buffers after release");

        // releaseAll() disables loc 5 and deletes while each live VAO is bound, skips destroyed VAOs, and restores caller VAO.
        gl.createVao(10);
        gl.createVao(12);
        gl.boundVao = 77;
        check(mgr.upload(10, new short[] { 1 }), "upload 10 before releaseAll");
        check(mgr.upload(11, new short[] { 2 }), "upload 11 before releaseAll");
        check(mgr.upload(12, new short[] { 3 }), "upload 12 before releaseAll");
        int relVbo10 = mgr.bufferIdForVao(10);
        int relVbo11 = mgr.bufferIdForVao(11);
        int relVbo12 = mgr.bufferIdForVao(12);
        gl.deleteVao(12);
        gl.boundVaoHistory.clear();
        gl.retainedByUnboundVao.clear();
        checkEq(3, mgr.releaseAll(), "releaseAll freed 3 VBOs");
        checkEq(0, mgr.trackedCount(), "trackedCount=0 after releaseAll");
        checkEq(0, gl.buffers.size(), "0 leaked buffers after releaseAll");
        checkEq(77, gl.boundVao, "releaseAll restored caller VAO 77");
        check(!gl.vaos.get(Integer.valueOf(10)).enabled, "releaseAll disabled loc 5 on live vao=10");
        check(!gl.vaos.get(Integer.valueOf(11)).enabled, "releaseAll disabled loc 5 on live vao=11");
        checkEq(0, gl.vaos.get(Integer.valueOf(10)).boundBuffer, "releaseAll cleared vao=10 buffer ref");
        checkEq(0, gl.vaos.get(Integer.valueOf(11)).boundBuffer, "releaseAll cleared vao=11 buffer ref");
        checkEq(Integer.valueOf(10), gl.boundVaoAtDelete.get(Integer.valueOf(relVbo10)),
                "releaseAll deleted vbo10 while vao=10 was bound");
        checkEq(Integer.valueOf(11), gl.boundVaoAtDelete.get(Integer.valueOf(relVbo11)),
                "releaseAll deleted vbo11 while vao=11 was bound");
        check(!gl.boundVaoHistory.contains(Integer.valueOf(12)),
                "releaseAll did not bind destroyed vao=12");
        check(gl.boundVaoAtDelete.containsKey(Integer.valueOf(relVbo12)),
                "releaseAll still deleted vbo12 for destroyed vao=12");
        check(gl.retainedByUnboundVao.isEmpty(), "releaseAll left zero buffers retained by live VAOs");
        check(!mgr.isClosed(), "manager remains open after releaseAll");

        // detach() on a live VAO deletes while that VAO is bound; detach() on a destroyed VAO skips binding.
        check(mgr.upload(10, new short[] { 4 }), "upload 10 before detach order check");
        int detVbo10 = mgr.bufferIdForVao(10);
        gl.boundVao = 11;
        gl.retainedByUnboundVao.clear();
        check(mgr.detach(10), "detach live vao=10 succeeds");
        checkEq(Integer.valueOf(10), gl.boundVaoAtDelete.get(Integer.valueOf(detVbo10)),
                "detach deleted vbo10 while vao=10 was bound (before restoring vao=11)");
        checkEq(0, gl.vaos.get(Integer.valueOf(10)).boundBuffer, "detach cleared vao=10 buffer ref");
        check(gl.retainedByUnboundVao.isEmpty(), "detach left zero retained buffers");
        checkEq(11, gl.boundVao, "detach restored caller VAO 11");

        check(mgr.upload(10, new short[] { 4 }), "upload 10 before destroyed detach");
        gl.deleteVao(10);
        int bindBeforeDestroyedDetach = gl.bindVaoCalls;
        check(mgr.detach(10), "detach destroyed vao=10 returns true");
        checkEq(bindBeforeDestroyedDetach, gl.bindVaoCalls, "detach destroyed vao=10 does not bind VAO");
        checkEq(0, gl.buffers.size(), "detach destroyed vao=10 deletes VBO");
        gl.createVao(10);

        // close() frees remaining VBOs, is idempotent, and rejects further upload/rebind.
        check(mgr.upload(10, new short[] { 5 }), "upload after releaseAll");
        check(mgr.upload(11, new short[] { 6 }), "upload 11 after releaseAll");
        mgr.close();
        check(mgr.isClosed(), "manager closed");
        checkEq(0, mgr.trackedCount(), "trackedCount=0 after close");
        checkEq(0, gl.buffers.size(), "0 leaked buffers after close");
        mgr.close(); // idempotent
        checkEq(0, gl.buffers.size(), "second close is no-op");
        check(!mgr.release(10), "release after close returns false");
        expectThrows(IllegalStateException.class, "upload after close throws", new Runnable() {
            @Override public void run() {
                mgr.upload(10, new short[] { 1 });
            }
        });
        expectThrows(IllegalStateException.class, "rebind after close throws", new Runnable() {
            @Override public void run() {
                mgr.rebind(10);
            }
        });
    }

    private static void testVanillaChunkEntityAttrib21OwnerReuseEvictionAndFailureSafety() {
        FakeSidecarGl gl = new FakeSidecarGl();
        for (int i = 1; i <= 5; i++) {
            gl.createVao(i);
        }
        gl.boundVao = 90;
        gl.boundArrayBuffer = 91;

        VanillaChunkEntityAttrib21 mgr = new VanillaChunkEntityAttrib21(gl, 2, null);
        checkEq(2, mgr.maxEntries(), "maxEntries=2");

        Object vb1 = new Object();
        Object vb2 = new Object();
        Object vb3 = new Object();

        // VAO 1 owned by vb1, then recycled by vb2 without releasing vb1.
        check(mgr.upload(vb1, 1, new short[] { 100 }, 0, 1), "vb1 uploads vao=1");
        int vbo1 = mgr.bufferIdForOwner(vb1);
        check(vbo1 > 0, "vb1 has VBO");
        check(mgr.upload(vb2, 1, new short[] { 200, 201 }, 0, 2), "vb2 reuses vao=1");
        checkEq(vbo1, mgr.bufferIdForOwner(vb2), "vb2 reuses sidecar VBO handle");
        checkEq(0, mgr.bufferIdForOwner(vb1), "vb1 detached on VAO reuse");
        checkEq(1, gl.buffers.size(), "0 leaked buffers on VAO reuse");
        check(!mgr.release(vb1), "late release(vb1) is no-op and protects vb2");
        checkEq(vbo1, mgr.bufferIdForOwner(vb2), "vb2 VBO still alive after late release(vb1)");

        // Owner vb2 moves from VAO 1 to VAO 2: old VBO deleted cleanly.
        check(mgr.upload(vb2, 2, new short[] { 300 }, 0, 1), "vb2 moves to vao=2");
        checkEq(0, mgr.bufferIdForVao(1), "old vao=1 untracked after owner moved");
        int vbo2 = mgr.bufferIdForVao(2);
        check(vbo2 > 0 && vbo2 != vbo1, "fresh VBO allocated for vao=2");
        checkEq(1, gl.buffers.size(), "0 leaked buffers when owner moves VAOs");

        // Owner rebind and detach.
        gl.vaos.get(Integer.valueOf(2)).enabled = false;
        check(mgr.rebind(vb2), "rebind(vb2) succeeds");
        check(gl.vaos.get(Integer.valueOf(2)).enabled, "rebind(vb2) re-enabled loc 5");
        check(mgr.detach(vb2), "detach(vb2) succeeds");
        check(!gl.vaos.get(Integer.valueOf(2)).enabled, "detach(vb2) disabled loc 5");
        checkEq(0, gl.buffers.size(), "0 leaked buffers after detach(vb2)");

        // LRU eviction with maxEntries=2: upload 1, 2; inspect 1 (must NOT bump LRU); upload 3 -> evicts 1.
        check(mgr.upload(1, new short[] { 11 }), "lru upload 1");
        check(mgr.upload(2, new short[] { 22 }), "lru upload 2");
        check(mgr.bufferIdForVao(1) > 0, "read-only bufferIdForVao(1)");
        checkEq(1, mgr.vertexCountForVao(1), "read-only vertexCountForVao(1)");
        int lruVbo1 = mgr.bufferIdForVao(1);
        gl.boundVao = 2;
        gl.retainedByUnboundVao.clear();
        check(mgr.upload(3, new short[] { 33 }), "lru upload 3 evicts 1");
        checkEq(0, mgr.bufferIdForVao(1), "vao=1 evicted despite read-only lookup");
        check(!gl.vaos.get(Integer.valueOf(1)).enabled, "evicted vao=1 had loc 5 disabled");
        checkEq(Integer.valueOf(1), gl.boundVaoAtDelete.get(Integer.valueOf(lruVbo1)),
                "eviction deleted vao=1 VBO while vao=1 was bound");
        checkEq(0, gl.vaos.get(Integer.valueOf(1)).boundBuffer, "eviction cleared vao=1 buffer ref");
        check(gl.retainedByUnboundVao.isEmpty(), "eviction left zero retained buffers");
        checkEq(2, gl.boundVao, "eviction restored caller VAO 2");
        gl.boundVao = 90;
        check(mgr.bufferIdForVao(2) > 0, "vao=2 kept");
        check(mgr.bufferIdForVao(3) > 0, "vao=3 kept");
        checkEq(1L, mgr.totalEvictions(), "totalEvictions=1");
        checkEq(2, mgr.trackedCount(), "trackedCount=2");
        checkEq(2, gl.buffers.size(), "only 2 live VBOs");

        // Touch vao=2 via rebind(2), then upload vao=4 -> evicts vao=3.
        check(mgr.rebind(2), "rebind(2) bumps LRU");
        check(mgr.upload(4, new short[] { 44 }), "lru upload 4 evicts 3");
        checkEq(0, mgr.bufferIdForVao(3), "vao=3 evicted");
        check(mgr.bufferIdForVao(2) > 0, "vao=2 retained after rebind touch");
        check(mgr.bufferIdForVao(4) > 0, "vao=4 retained");
        checkEq(2L, mgr.totalEvictions(), "totalEvictions=2");

        // Updating an already-tracked VAO does not evict its neighbor.
        check(mgr.upload(2, new short[] { 23, 24 }), "update existing vao=2 does not evict");
        checkEq(2L, mgr.totalEvictions(), "totalEvictions stays 2");
        checkEq(2, mgr.trackedCount(), "trackedCount stays 2");
        checkEq(2, gl.buffers.size(), "still 2 live VBOs");

        // Owner release.
        mgr.releaseAll();
        check(mgr.upload(vb3, 5, new short[] { 55 }, 0, 1), "upload vb3");
        check(mgr.release(vb3), "release(vb3) succeeds");
        checkEq(0, gl.buffers.size(), "0 leaked buffers after release(vb3)");

        // Failure safety: genBuffers returns 0.
        gl.returnZeroOnNextGenBuffers = true;
        expectThrows(IllegalStateException.class, "genBuffers=0 throws", new Runnable() {
            @Override public void run() {
                mgr.upload(1, new short[] { 1 });
            }
        });
        checkEq(0, mgr.trackedCount(), "no entry tracked on genBuffers=0");
        checkEq(0, gl.buffers.size(), "0 leaked buffers on genBuffers=0");
        checkEq(90, gl.boundVao, "VAO restored on genBuffers=0");
        checkEq(91, gl.boundArrayBuffer, "ARRAY_BUFFER restored on genBuffers=0");

        // Failure safety: bufferData throws on fresh VBO -> deletes new VBO and restores bindings.
        gl.throwOnNextBufferData = true;
        expectThrows(RuntimeException.class, "bufferData throw on fresh VBO", new Runnable() {
            @Override public void run() {
                mgr.upload(1, new short[] { 1 });
            }
        });
        checkEq(0, mgr.trackedCount(), "fresh entry not tracked on bufferData throw");
        checkEq(0, gl.buffers.size(), "fresh VBO deleted on bufferData throw");
        checkEq(90, gl.boundVao, "VAO restored on bufferData throw");
        checkEq(91, gl.boundArrayBuffer, "ARRAY_BUFFER restored on bufferData throw");

        // Failure safety: bufferData throws on existing VBO -> keeps VBO tracked so close() frees it.
        check(mgr.upload(1, new short[] { 7 }), "seed vao=1 before failure");
        gl.throwOnNextBufferData = true;
        expectThrows(RuntimeException.class, "bufferData throw on existing VBO", new Runnable() {
            @Override public void run() {
                mgr.upload(1, new short[] { 8 });
            }
        });
        checkEq(1, mgr.trackedCount(), "existing entry remains tracked on bufferData throw");
        checkEq(90, gl.boundVao, "VAO restored on existing VBO bufferData throw");
        checkEq(91, gl.boundArrayBuffer, "ARRAY_BUFFER restored on existing VBO bufferData throw");

        // Invalid slice arguments rejected without GL calls.
        int callsBefore = gl.totalCalls;
        expectThrows(IllegalArgumentException.class, "negative offset rejected", new Runnable() {
            @Override public void run() {
                mgr.upload(1, new short[] { 1, 2 }, -1, 1);
            }
        });
        expectThrows(IllegalArgumentException.class, "out-of-range slice rejected", new Runnable() {
            @Override public void run() {
                mgr.upload(1, new short[] { 1, 2 }, 1, 2);
            }
        });
        checkEq(callsBefore, gl.totalCalls, "invalid slices make 0 GL calls");

        // Failure safety: deleteBuffers throws on one VBO during close() -> other VBO still deleted.
        check(mgr.upload(2, new short[] { 9 }), "seed vao=2 before close throw");
        int failVbo = mgr.bufferIdForVao(1);
        gl.throwOnDeleteBufferId = failVbo;
        expectThrows(RuntimeException.class, "close propagates deleteBuffers throw", new Runnable() {
            @Override public void run() {
                mgr.close();
            }
        });
        check(mgr.isClosed(), "manager marked closed even on deleteBuffers throw");
        checkEq(0, mgr.trackedCount(), "all entries cleared on deleteBuffers throw");
        checkEq(0, gl.buffers.size(), "all remaining VBOs deleted despite single deleteBuffers throw");

        // Constructor validation.
        expectThrows(NullPointerException.class, "null gl rejected", new Runnable() {
            @Override public void run() {
                new VanillaChunkEntityAttrib21(null);
            }
        });
        expectThrows(IllegalArgumentException.class, "maxEntries=0 rejected", new Runnable() {
            @Override public void run() {
                new VanillaChunkEntityAttrib21(gl, 0, null);
            }
        });
    }

    private static void testVanillaChunkEntityAttrib21LutStagingAndReflection() {
        FakeSidecarGl gl = new FakeSidecarGl();
        gl.createVao(21);
        gl.createVao(22);

        HostDiagRing diag = new HostDiagRing();
        VanillaChunkEntityAttrib21 mgr = new VanillaChunkEntityAttrib21(gl, diag);

        // Empty LUT defaults every state to 0 and skips recording (0 GL work when shaders are off).
        check(!mgr.hasActiveLut(), "LUT initially inactive");
        checkEq(0, mgr.lutEpoch(), "initial LUT epoch 0");
        checkEq(0, mgr.lookupEntityId(0), "empty LUT state 0 -> 0");
        checkEq(0, mgr.lookupEntityId(42), "empty LUT state 42 -> 0");
        checkEq(0, mgr.lookupEntityId(-1), "negative state -> 0");

        Object builder0 = new Object();
        Object mesh0 = new Object();
        mgr.recordVertices(builder0, 1, 4);
        checkEq(0, mgr.finishBuilder(builder0, mesh0), "empty LUT stages 0 vertices");
        checkEq(0, mgr.pendingMeshCount(), "no pending mesh when LUT empty");

        // clampEntityId bounds.
        checkEq(0, VanillaChunkEntityAttrib21.clampEntityId(-10), "clamp -10 -> 0");
        checkEq(0, VanillaChunkEntityAttrib21.clampEntityId(0), "clamp 0 -> 0");
        checkEq(32000, VanillaChunkEntityAttrib21.clampEntityId(32000), "clamp 32000 -> 32000");
        checkEq(65535, VanillaChunkEntityAttrib21.clampEntityId(70000), "clamp 70000 -> 65535");

        // Install LUT (defensive copy).
        short[] lut = new short[] { 0, (short) 32000, (short) 40000, 0, 8 };
        mgr.setStateEntityLut(7, lut);
        lut[1] = 123; // mutate caller array
        check(mgr.hasActiveLut(), "LUT active");
        checkEq(7, mgr.lutEpoch(), "LUT epoch 7");
        checkEq(5, mgr.lutLength(), "LUT length 5");
        checkEq(32000, mgr.lookupEntityId(1), "state 1 -> 32000 (defensive copy intact)");
        checkEq(40000, mgr.lookupEntityId(2), "state 2 -> 40000 unsigned");
        checkEq(0, mgr.lookupEntityId(3), "state 3 -> 0 unmapped");
        checkEq(0, mgr.lookupEntityId(99), "out-of-range state -> 0");

        // Accumulate spans including gap zero-fill, truncation on reused builder, and trailing zero-pad.
        Object builder = new Object();
        Object mesh = new Object();
        mgr.recordVertices(builder, 1, 2);        // [32000, 32000]
        mgr.recordVertexSpan(builder, 2, 4, 6);   // gap [2,4) -> 0: [32000, 32000, 0, 0, 40000, 40000]
        mgr.recordVertexSpan(builder, 4, 5, 7);   // truncate back to 5, then [8, 8]
        checkEq(8, mgr.finishBuilder(builder, mesh, 8), "finishBuilder pads to expectedVertexCount 8");
        checkEq(1, mgr.pendingMeshCount(), "1 pending mesh");

        // Bind private arrayObjectId getter via SymbolTable (identity mode).
        SymbolTable identity = SymbolTable.identity(SymbolTable.MC_26_1_2);
        String fakeVbName = FakeVertexBufferObj.class.getName().replace('.', '/');
        String fakeBbName = FakeBufferBuilderObj.class.getName().replace('.', '/');
        MethodHandle vaoGetter = VanillaChunkEntityAttrib21.bindIntFieldGetter(
                identity, FakeVertexBufferObj.class.getClassLoader(), fakeVbName, "arrayObjectId", diag);
        MethodHandle vertsGetter = VanillaChunkEntityAttrib21.bindIntFieldGetter(
                identity, FakeBufferBuilderObj.class.getClassLoader(), fakeBbName, "vertices", diag);
        check(vaoGetter != null, "bindIntFieldGetter resolves private arrayObjectId");
        check(vertsGetter != null, "bindIntFieldGetter resolves private vertices");
        mgr.setArrayObjectIdGetter(vaoGetter);

        FakeVertexBufferObj vb = new FakeVertexBufferObj(21);
        FakeVertexBufferObj otherVb = new FakeVertexBufferObj(22);
        checkEq(21, mgr.readVaoId(vb), "readVaoId reads private field");
        try {
            FakeBufferBuilderObj bb = new FakeBufferBuilderObj(64);
            checkEq(64, (int) vertsGetter.invokeExact((Object) bb), "vertsGetter reads private field");
        } catch (Throwable t) {
            throw new AssertionError(t);
        }

        // beginUpload / mismatched endUpload / matching endUpload.
        check(mgr.beginUpload(vb, mesh), "beginUpload returns true for staged mesh");
        checkEq(0, mgr.pendingMeshCount(), "pending mesh consumed by beginUpload");
        check(!mgr.endUpload(otherVb), "mismatched endUpload does not consume vb latch");
        check(mgr.endUpload(vb), "matching endUpload uploads via readVaoId");
        int vbo21 = mgr.bufferIdForVao(21);
        assertSidecarData(gl, vbo21, new int[] { 32000, 32000, 0, 0, 40000, 8, 8, 0 });

        // Reusing vb for an un-staged mesh detaches stale sidecar VBO and disables loc 5.
        Object unstagedMesh = new Object();
        check(!mgr.beginUpload(vb, unstagedMesh), "beginUpload returns false for unstaged mesh");
        check(!mgr.endUpload(vb, 21), "endUpload detaches stale sidecar VBO");
        checkEq(0, mgr.bufferIdForVao(21), "stale sidecar VBO removed");
        check(!gl.vaos.get(Integer.valueOf(21)).enabled, "loc 5 disabled for unstaged mesh");
        checkEq(0, gl.buffers.size(), "0 leaked buffers");

        // discardBuilder and clearPending.
        mgr.recordVertices(builder, 1, 4);
        mgr.discardBuilder(builder);
        checkEq(0, mgr.finishBuilder(builder, new Object()), "discarded builder stages 0");
        mgr.recordVertices(builder, 1, 4);
        Object droppedMesh = new Object();
        checkEq(4, mgr.finishBuilder(builder, droppedMesh), "staged dropped mesh");
        mgr.clearPending();
        checkEq(0, mgr.pendingMeshCount(), "clearPending empties pending meshes");

        // Reflective missing bindings return null cleanly.
        check(VanillaChunkEntityAttrib21.bindArrayObjectIdGetter(null, null, diag) == null,
                "null SymbolTable returns null getter");
        check(VanillaChunkEntityAttrib21.bindArrayObjectIdGetter(identity, null, diag) == null,
                "missing VertexBuffer class returns null getter");
        check(VanillaChunkEntityAttrib21.bindBufferBuilderVerticesGetter(identity, null, diag) == null,
                "missing BufferBuilder class returns null getter");

        // Owner verification: closed/reassigned VertexBuffer VAO is never bound on releaseAll or detach.
        FakeVertexBufferObj ownedVb = new FakeVertexBufferObj(21);
        FakeVertexBufferObj staleVb = new FakeVertexBufferObj(22);
        check(mgr.upload(ownedVb, 21, new short[] { 7 }, 0, 1), "upload ownedVb on vao=21");
        check(mgr.upload(staleVb, 22, new short[] { 8 }, 0, 1), "upload staleVb on vao=22");
        staleVb.arrayObjectId = -1; // Simulate VertexBuffer.close() before releaseAll().
        gl.boundVao = 0;
        gl.boundVaoHistory.clear();
        checkEq(2, mgr.releaseAll(), "releaseAll deletes both owned and stale owner VBOs");
        check(!gl.vaos.get(Integer.valueOf(21)).enabled, "still-owned vao=21 had loc 5 disabled");
        check(gl.vaos.get(Integer.valueOf(22)).enabled, "no-longer-owned vao=22 was not touched");
        check(!gl.boundVaoHistory.contains(Integer.valueOf(22)), "releaseAll did not bind unowned vao=22");

        // disableVertexAttribArray failure during detach still deletes VBO while VAO is bound and restores caller VAO.
        gl.vaos.get(Integer.valueOf(21)).enabled = true;
        check(mgr.upload(21, new short[] { 9 }), "upload 21 before disable throw");
        int failDisVbo = mgr.bufferIdForVao(21);
        gl.boundVao = 22;
        gl.throwOnNextDisableAttrib = true;
        expectThrows(RuntimeException.class, "detach propagates disableVertexAttribArray failure", new Runnable() {
            @Override public void run() {
                mgr.detach(21);
            }
        });
        checkEq(Integer.valueOf(21), gl.boundVaoAtDelete.get(Integer.valueOf(failDisVbo)),
                "VBO deleted while vao=21 bound despite disable failure");
        checkEq(22, gl.boundVao, "caller VAO 22 restored after disable failure");
        checkEq(0, gl.buffers.size(), "no leaked VBO after disable failure");

        // Reflective Lwjgl3SidecarGl binding with capability-gated divisor selection.
        StubSidecarGlStatic.reset();
        StubSidecarGlStatic.currentCaps = new StubSidecarCaps(true, true);
        Lwjgl3SidecarGl bound = Lwjgl3SidecarGl.bindFromClasses(
                StubSidecarGlStatic.class, StubSidecarGlStatic.class, StubSidecarGlStatic.class,
                StubSidecarGlStatic.class, null, StubSidecarGlStatic.class, StubSidecarGlStatic.class,
                StubSidecarGlStatic.class, diag);
        check(bound != null, "Lwjgl3SidecarGl binds complete stub");
        check(bound.hasVertexAttribDivisor(), "OpenGL33=true enables divisor");
        VanillaChunkEntityAttrib21 reflMgr = new VanillaChunkEntityAttrib21(bound, diag);
        check(reflMgr.upload(30, new short[] { 10, 20 }), "Lwjgl3SidecarGl upload succeeds");
        checkEq(1, StubSidecarGlStatic.genCalls, "Lwjgl3SidecarGl called glGenBuffers");
        checkEq(1, StubSidecarGlStatic.bufferDataCalls, "Lwjgl3SidecarGl called glBufferData");
        checkEq(1, StubSidecarGlStatic.enableCalls, "Lwjgl3SidecarGl called glEnableVertexAttribArray");
        checkEq(1, StubSidecarGlStatic.ptrCalls, "Lwjgl3SidecarGl called glVertexAttribPointer");
        checkEq(1, StubSidecarGlStatic.divisorCalls, "OpenGL33=true called core glVertexAttribDivisor");
        checkEq(0, StubSidecarGlStatic.arbDivisorCalls, "OpenGL33=true did not call ARB divisor");
        check(reflMgr.detach(30), "Lwjgl3SidecarGl detach succeeds");
        checkEq(1, StubSidecarGlStatic.disableCalls, "Lwjgl3SidecarGl called glDisableVertexAttribArray");
        checkEq(1, StubSidecarGlStatic.deleteCalls, "Lwjgl3SidecarGl called glDeleteBuffers");
        bound.deleteBuffers(0);
        checkEq(1, StubSidecarGlStatic.deleteCalls, "Lwjgl3SidecarGl ignores deleteBuffers(0)");
        check(!bound.isVertexArray(0), "Lwjgl3SidecarGl.isVertexArray(0) is false");
        reflMgr.close();

        // OpenGL 3.2 with GL_ARB_instanced_arrays (GL33 class still present on classpath) selects ARB.
        StubSidecarGlStatic.reset();
        StubSidecarGlStatic.currentCaps = new StubSidecarCaps(false, true);
        Lwjgl3SidecarGl arbOnly = Lwjgl3SidecarGl.bindFromClasses(
                StubSidecarGlStatic.class, StubSidecarGlStatic.class, StubSidecarGlStatic.class,
                StubSidecarGlStatic.class, null, StubSidecarGlStatic.class, StubSidecarGlStatic.class,
                StubSidecarGlStatic.class, diag);
        check(arbOnly != null && arbOnly.hasVertexAttribDivisor(), "ARB_instanced_arrays enables ARB divisor");
        arbOnly.vertexAttribDivisor(5, 0);
        checkEq(0, StubSidecarGlStatic.divisorCalls, "GL33 core divisor skipped on OpenGL 3.2");
        checkEq(1, StubSidecarGlStatic.arbDivisorCalls, "ARB divisor invoked when OpenGL33=false");

        // OpenGL 3.2 without GL_ARB_instanced_arrays leaves divisor handle null even when GL33/ARB classes exist.
        StubSidecarGlStatic.reset();
        StubSidecarGlStatic.currentCaps = new StubSidecarCaps(false, false);
        Lwjgl3SidecarGl gl32NoInst = Lwjgl3SidecarGl.bindFromClasses(
                StubSidecarGlStatic.class, StubSidecarGlStatic.class, StubSidecarGlStatic.class,
                StubSidecarGlStatic.class, null, StubSidecarGlStatic.class, StubSidecarGlStatic.class,
                StubSidecarGlStatic.class, diag);
        check(gl32NoInst != null && !gl32NoInst.hasVertexAttribDivisor(),
                "OpenGL 3.2 without instanced arrays leaves divisor null");
        gl32NoInst.vertexAttribDivisor(5, 0);
        checkEq(0, StubSidecarGlStatic.divisorCalls, "core divisor skipped on plain OpenGL 3.2");
        checkEq(0, StubSidecarGlStatic.arbDivisorCalls, "ARB divisor skipped on plain OpenGL 3.2");

        // Switching to a 3.3 context re-selects core; switching back to 3.2 skips again.
        StubSidecarGlStatic.currentCaps = new StubSidecarCaps(true, false);
        gl32NoInst.vertexAttribDivisor(5, 0);
        checkEq(1, StubSidecarGlStatic.divisorCalls, "context upgrade to 3.3 enables core divisor");
        StubSidecarGlStatic.currentCaps = new StubSidecarCaps(false, false);
        gl32NoInst.vertexAttribDivisor(5, 0);
        checkEq(1, StubSidecarGlStatic.divisorCalls, "context downgrade to 3.2 skips core divisor");
        StubSidecarGlStatic.currentCaps.OpenGL33 = true;
        gl32NoInst.invalidateCapabilities();
        gl32NoInst.vertexAttribDivisor(5, 0);
        checkEq(2, StubSidecarGlStatic.divisorCalls, "invalidateCapabilities re-probes mutated caps");

        // Binding with no current context (IllegalStateException) defers probing until a context is current.
        StubSidecarGlStatic.reset();
        StubSidecarGlStatic.throwNoContextOnCaps = true;
        Lwjgl3SidecarGl deferred = Lwjgl3SidecarGl.bindFromClasses(
                StubSidecarGlStatic.class, StubSidecarGlStatic.class, StubSidecarGlStatic.class,
                StubSidecarGlStatic.class, null, StubSidecarGlStatic.class, StubSidecarGlStatic.class,
                StubSidecarGlStatic.class, diag);
        check(deferred != null && !deferred.hasVertexAttribDivisor(), "no-context bind leaves divisor null");
        deferred.vertexAttribDivisor(5, 0);
        checkEq(0, StubSidecarGlStatic.divisorCalls + StubSidecarGlStatic.arbDivisorCalls,
                "no-context divisor call is safe no-op");
        StubSidecarGlStatic.throwNoContextOnCaps = false;
        StubSidecarGlStatic.currentCaps = new StubSidecarCaps(false, true);
        deferred.vertexAttribDivisor(5, 0);
        checkEq(1, StubSidecarGlStatic.arbDivisorCalls, "deferred probe selects ARB once context is current");

        // Without GL capabilities class (8-arg bindFromClasses), divisor is left null (never assumed supported).
        StubSidecarGlStatic.reset();
        Lwjgl3SidecarGl noCaps = Lwjgl3SidecarGl.bindFromClasses(
                StubSidecarGlStatic.class, StubSidecarGlStatic.class, StubSidecarGlStatic.class,
                StubSidecarGlStatic.class, null, StubSidecarGlStatic.class, StubSidecarGlStatic.class, diag);
        check(noCaps != null && !noCaps.hasVertexAttribDivisor(), "missing GL class leaves divisor null");
        noCaps.vertexAttribDivisor(5, 0);
        checkEq(0, StubSidecarGlStatic.divisorCalls + StubSidecarGlStatic.arbDivisorCalls,
                "missing GL class never calls divisor");

        // Optional GL33 divisor absent still binds cleanly via ARBVertexArrayObject.
        Lwjgl3SidecarGl noDivisor = Lwjgl3SidecarGl.bindFromClasses(
                StubSidecarGlStatic.class, StubSidecarGlStatic.class, StubSidecarGlStatic.class,
                null, StubSidecarGlStatic.class, null, null, StubSidecarGlStatic.class, diag);
        check(noDivisor != null && !noDivisor.hasVertexAttribDivisor(),
                "Lwjgl3SidecarGl binds via ARBVertexArrayObject without GL33");
        noDivisor.vertexAttribDivisor(5, 0);
        checkEq(0, StubSidecarGlStatic.divisorCalls, "no-op divisor when GL33 absent");

        // Missing required methods return null.
        check(Lwjgl3SidecarGl.bindFromClasses(
                Object.class, Object.class, Object.class, Object.class, null, null, null, diag) == null,
                "Lwjgl3SidecarGl returns null when required methods missing");
        check(Lwjgl3SidecarGl.bindFromClasses(
                null, StubSidecarGlStatic.class, StubSidecarGlStatic.class,
                StubSidecarGlStatic.class, null, null, null, diag) == null,
                "Lwjgl3SidecarGl returns null when gl11 is null");

        // Resetting LUT to empty clears active flag and preserves default 0 lookup.
        mgr.setStateEntityLut(8, null);
        check(!mgr.hasActiveLut(), "null LUT disables active flag");
        checkEq(8, mgr.lutEpoch(), "LUT epoch updated to 8");
        checkEq(0, mgr.lookupEntityId(1), "cleared LUT returns 0");
        mgr.clearThreadBuilders();
        mgr.close();
        checkEq(0, gl.buffers.size(), "0 leaked buffers at end of LUT/staging test");
    }

    private static void assertSidecarAttr(
            FakeSidecarGl gl, int vaoId, boolean enabled, int expectedVbo, int expectedDivisor) {
        FakeSidecarVao v = gl.vaos.get(Integer.valueOf(vaoId));
        check(v != null, "sidecar VAO " + vaoId + " exists");
        checkEq(Boolean.valueOf(enabled), Boolean.valueOf(v.enabled), "sidecar loc5 enabled");
        checkEq(VanillaChunkEntityAttrib21.ATTR_LOC_MC_ENTITY, v.attrIndex, "sidecar attr index 5");
        checkEq(1, v.size, "sidecar attr size 1");
        checkEq(VanillaChunkEntityAttrib21.GL_UNSIGNED_SHORT, v.type, "sidecar attr GL_UNSIGNED_SHORT");
        checkEq(Boolean.FALSE, Boolean.valueOf(v.normalized), "sidecar attr non-normalized");
        checkEq(2, v.stride, "sidecar attr stride 2");
        checkEq(0L, v.offset, "sidecar attr offset 0");
        checkEq(expectedVbo, v.boundBuffer, "sidecar attr bound VBO");
        checkEq(expectedDivisor, v.divisor, "sidecar attr divisor");
    }

    private static void assertSidecarData(FakeSidecarGl gl, int vboId, int[] expectedUnsigned) {
        byte[] raw = gl.buffers.get(Integer.valueOf(vboId));
        check(raw != null && raw.length == expectedUnsigned.length * 2,
                "sidecar VBO " + vboId + " byte len");
        ByteBuffer view = ByteBuffer.wrap(raw).order(ByteOrder.nativeOrder());
        for (int i = 0; i < expectedUnsigned.length; i++) {
            checkEq(expectedUnsigned[i], view.getShort(i * 2) & 0xFFFF,
                    "sidecar VBO " + vboId + " elem " + i);
        }
    }

    // -----------------------------------------------------------------------
    // Helpers
    // -----------------------------------------------------------------------

    private static void uploadSingleQuadSection(
            VesselChunkRenderDriver driver,
            int dim,
            int sx,
            int sy,
            int sz,
            long gen,
            int pass,
            int face,
            long caveMask) {
        int[] first = new int[VesselChunkRenderDriver.BUCKET_COUNT];
        int[] count = new int[VesselChunkRenderDriver.BUCKET_COUNT];
        count[VesselChunkRenderDriver.bucketIndex(pass, face)] = 4;
        ByteBuffer verts = makePackedVertices(4, (byte) (0x10 + (sx & 0xF)),
                VesselChunkRenderDriver.sectionSlot(sx, sy, sz));
        check(driver.uploadSection(dim, sx, sy, sz, gen, verts, first, count, caveMask),
                "uploadSingleQuadSection (" + sx + "," + sy + "," + sz + ")");
    }

    private static ByteBuffer makePackedVertices(int vertexCount, byte tag, int chunkSlot) {
        ByteBuffer buf = ByteBuffer.allocateDirect(vertexCount * 20).order(ByteOrder.LITTLE_ENDIAN);
        for (int i = 0; i < vertexCount; i++) {
            int off = i * 20;
            buf.put(off, tag);
            buf.put(off + 1, (byte) (i & 0xFF));
            buf.putShort(off + 6, (short) chunkSlot);
            buf.putInt(off + 8, 0xFFFFFFFF);
            buf.put(off + 16, (byte) 240);
            buf.put(off + 17, (byte) 240);
        }
        buf.position(0);
        buf.limit(vertexCount * 20);
        return buf;
    }

    private static float[] identity4x4() {
        float[] m = new float[16];
        ShaderGbufferBridge.setIdentity4x4(m);
        return m;
    }

    private static String firstLine(String s) {
        int nl = s.indexOf('\n');
        return nl >= 0 ? s.substring(0, nl) : s;
    }

    private static void assertAttr(
            FakeVao vao,
            int index,
            boolean integer,
            int size,
            int type,
            boolean normalized,
            int stride,
            long offset) {
        FakeAttr a = vao.attrs.get(Integer.valueOf(index));
        check(a != null && a.enabled, "attr " + index + " enabled");
        checkEq(Boolean.valueOf(integer), Boolean.valueOf(a.integer), "attr " + index + " integer");
        checkEq(size, a.size, "attr " + index + " size");
        checkEq(type, a.type, "attr " + index + " type");
        checkEq(Boolean.valueOf(normalized), Boolean.valueOf(a.normalized), "attr " + index + " normalized");
        checkEq(stride, a.stride, "attr " + index + " stride");
        checkEq(Long.valueOf(offset), Long.valueOf(a.offset), "attr " + index + " offset");
    }

    private static void assertZeroGlLeaks(FakeTerrainGl gl, String label) {
        checkEq(0, gl.buffers.size(), label + ": 0 leaked buffers");
        checkEq(0, gl.vaos.size(), label + ": 0 leaked VAOs");
        checkEq(0, gl.programs.size(), label + ": 0 leaked programs");
    }

    private static void check(boolean cond, String label) {
        if (cond) {
            passed++;
        } else {
            failed++;
            System.err.println("[FAIL] " + label);
        }
    }

    private static void checkEq(int expected, int actual, String label) {
        if (expected == actual) {
            passed++;
        } else {
            failed++;
            System.err.println("[FAIL] " + label + ": expected=" + expected + " actual=" + actual);
        }
    }

    private static void checkEq(long expected, long actual, String label) {
        if (expected == actual) {
            passed++;
        } else {
            failed++;
            System.err.println("[FAIL] " + label + ": expected=" + expected + " actual=" + actual);
        }
    }

    private static void checkEq(Object expected, Object actual, String label) {
        if (expected == null ? actual == null : expected.equals(actual)) {
            passed++;
        } else {
            failed++;
            System.err.println("[FAIL] " + label + ": expected=" + expected + " actual=" + actual);
        }
    }

    private static void expectThrows(Class<? extends Throwable> expected, String label, Runnable r) {
        try {
            r.run();
            failed++;
            System.err.println("[FAIL] " + label + ": expected " + expected.getSimpleName());
        } catch (Throwable t) {
            if (expected.isInstance(t)) {
                passed++;
            } else {
                failed++;
                System.err.println("[FAIL] " + label + ": expected " + expected.getSimpleName() + ", got " + t);
            }
        }
    }

    // -----------------------------------------------------------------------
    // Fake TerrainGl and reflective LWJGL static stubs
    // -----------------------------------------------------------------------

    private static final class FakeAttr {
        boolean enabled;
        boolean integer;
        int size;
        int type;
        boolean normalized;
        int stride;
        long offset;
        int boundBuffer;
    }

    private static final class FakeVao {
        int boundEbo;
        final Map<Integer, FakeAttr> attrs = new HashMap<Integer, FakeAttr>();
    }

    private static final class MdiCmd {
        final int count;
        final int instanceCount;
        final int firstIndex;
        final int baseVertex;
        final int baseInstance;

        MdiCmd(int count, int instanceCount, int firstIndex, int baseVertex, int baseInstance) {
            this.count = count;
            this.instanceCount = instanceCount;
            this.firstIndex = firstIndex;
            this.baseVertex = baseVertex;
            this.baseInstance = baseInstance;
        }
    }

    private static final class FakeTerrainGl implements TerrainGl {
        boolean mdiSupported;
        boolean multiBaseVertexSupported;
        boolean throwOnDraw;
        boolean throwOnRestoreArrayBuffer;
        boolean throwOnNextBufferSubData;
        boolean throwOnNextBufferData;
        long throwOnBufferDataSizeBytes;
        boolean returnZeroOnNextGenBuffers;
        int throwOnElementBufferBindVao;
        int throwOnElementBufferBindSkipBuf;
        boolean throwOnNextGetTexBinding2D;
        boolean forbidEboBindWithVaoZero;
        int eboBindWithVaoZeroCount;
        boolean forbidDeletedElementBufferBind;
        int deletedElementBufferBindCount;
        boolean forbidDeletedArrayBufferBind;
        int deletedArrayBufferBindCount;
        final Set<Integer> deletedBuffers = new HashSet<Integer>();
        boolean rejectAllShaders;
        String rejectShaderVersion;

        int nextBuf = 1;
        int nextVao = 100;
        int nextProg = 1000;
        int currentProgram;
        int boundVao;
        int boundArrayBuffer;
        int boundElementArrayBuffer;
        int boundIndirectBuffer;
        int boundCopyRead;
        int boundCopyWrite;
        int activeTexture = VesselChunkRenderDriver.GL_TEXTURE0;

        int totalCalls;
        int mdiDrawCalls;
        int mdebvDrawCalls;
        int debvDrawCalls;
        int copyBufferSubDataCalls;
        int useProgramCalls;
        int genericAttrib5Calls;
        float[] genericAttrib5 = new float[4];
        float[] genericAttrib5AtLastDraw = new float[4];
        final List<Integer> boundProgramsHistory = new ArrayList<Integer>();
        final List<MdiCmd> lastMdiCommands = new ArrayList<MdiCmd>();

        final Map<Integer, byte[]> buffers = new HashMap<Integer, byte[]>();
        final Map<Integer, FakeVao> vaos = new HashMap<Integer, FakeVao>();
        final Set<Integer> programs = new HashSet<Integer>();
        final Map<Integer, Integer> boundTextures2D = new HashMap<Integer, Integer>();
        final Map<String, Integer> uniformLocs = new HashMap<String, Integer>();
        final Map<Integer, String> locToName = new HashMap<Integer, String>();
        final Map<String, float[]> uniform3fValues = new HashMap<String, float[]>();
        final Map<String, Float> uniform1fValues = new HashMap<String, Float>();
        final Map<String, Integer> uniform1iValues = new HashMap<String, Integer>();
        int nextUniformLoc = 1;

        FakeTerrainGl(boolean mdiSupported, boolean multiBaseVertexSupported) {
            this.mdiSupported = mdiSupported;
            this.multiBaseVertexSupported = multiBaseVertexSupported;
        }

        void resetDrawCounters() {
            mdiDrawCalls = 0;
            mdebvDrawCalls = 0;
            debvDrawCalls = 0;
            lastMdiCommands.clear();
        }

        float[] lastUniform3f(String name) {
            return uniform3fValues.get(name);
        }

        float lastUniform1f(String name) {
            Float v = uniform1fValues.get(name);
            return v != null ? v.floatValue() : Float.NaN;
        }

        int lastUniform1i(String name) {
            Integer v = uniform1iValues.get(name);
            return v != null ? v.intValue() : -1;
        }

        private int bufferForTarget(int target) {
            switch (target) {
                case VesselChunkRenderDriver.GL_ARRAY_BUFFER: return boundArrayBuffer;
                case VesselChunkRenderDriver.GL_ELEMENT_ARRAY_BUFFER: return boundElementArrayBuffer;
                case VesselChunkRenderDriver.GL_DRAW_INDIRECT_BUFFER: return boundIndirectBuffer;
                case VesselChunkRenderDriver.GL_COPY_READ_BUFFER: return boundCopyRead;
                case VesselChunkRenderDriver.GL_COPY_WRITE_BUFFER: return boundCopyWrite;
                default: throw new IllegalArgumentException("Unknown target " + target);
            }
        }

        @Override public int genBuffers() {
            totalCalls++;
            if (returnZeroOnNextGenBuffers) {
                returnZeroOnNextGenBuffers = false;
                return 0;
            }
            int id = nextBuf++;
            buffers.put(Integer.valueOf(id), new byte[0]);
            return id;
        }

        @Override public void deleteBuffers(int buffer) {
            totalCalls++;
            if (buffers.remove(Integer.valueOf(buffer)) == null) {
                throw new IllegalStateException("Double/unknown deleteBuffers(" + buffer + ")");
            }
            deletedBuffers.add(Integer.valueOf(buffer));
        }

        @Override public void bindBuffer(int target, int buffer) {
            totalCalls++;
            switch (target) {
                case VesselChunkRenderDriver.GL_ARRAY_BUFFER:
                    if (buffer > 0 && deletedBuffers.contains(Integer.valueOf(buffer))) {
                        deletedArrayBufferBindCount++;
                        if (forbidDeletedArrayBufferBind) {
                            throw new IllegalStateException(
                                    "GL_INVALID_OPERATION: GL_ARRAY_BUFFER bind to deleted buffer " + buffer);
                        }
                    }
                    if (throwOnRestoreArrayBuffer && buffer == 503) {
                        throw new RuntimeException("simulated restore failure");
                    }
                    boundArrayBuffer = buffer;
                    break;
                case VesselChunkRenderDriver.GL_ELEMENT_ARRAY_BUFFER:
                    if (boundVao == 0) {
                        eboBindWithVaoZeroCount++;
                        if (forbidEboBindWithVaoZero) {
                            throw new IllegalStateException("GL_INVALID_OPERATION: EBO bind while VAO 0");
                        }
                    }
                    if (buffer > 0 && deletedBuffers.contains(Integer.valueOf(buffer))) {
                        deletedElementBufferBindCount++;
                        if (forbidDeletedElementBufferBind) {
                            throw new IllegalStateException(
                                    "GL_INVALID_OPERATION: EBO bind to deleted buffer " + buffer);
                        }
                    }
                    if (throwOnElementBufferBindVao > 0
                            && boundVao == throwOnElementBufferBindVao
                            && buffer != throwOnElementBufferBindSkipBuf) {
                        throwOnElementBufferBindVao = 0;
                        throw new RuntimeException("simulated EBO bind failure on VAO " + boundVao);
                    }
                    boundElementArrayBuffer = buffer;
                    FakeVao v = vaos.get(Integer.valueOf(boundVao));
                    if (v != null) {
                        v.boundEbo = buffer;
                    }
                    break;
                case VesselChunkRenderDriver.GL_DRAW_INDIRECT_BUFFER:
                    boundIndirectBuffer = buffer;
                    break;
                case VesselChunkRenderDriver.GL_COPY_READ_BUFFER:
                    boundCopyRead = buffer;
                    break;
                case VesselChunkRenderDriver.GL_COPY_WRITE_BUFFER:
                    boundCopyWrite = buffer;
                    break;
                default:
                    throw new IllegalArgumentException("Unknown buffer target " + target);
            }
        }

        @Override public void bufferData(int target, long sizeBytes, int usage) {
            totalCalls++;
            if (throwOnNextBufferData) {
                throwOnNextBufferData = false;
                throw new RuntimeException("simulated bufferData failure");
            }
            if (throwOnBufferDataSizeBytes > 0L && sizeBytes == throwOnBufferDataSizeBytes) {
                throwOnBufferDataSizeBytes = 0L;
                throw new RuntimeException("simulated bufferData size failure " + sizeBytes);
            }
            int id = bufferForTarget(target);
            buffers.put(Integer.valueOf(id), new byte[(int) sizeBytes]);
        }

        @Override public void bufferData(int target, ByteBuffer data, int usage) {
            totalCalls++;
            if (throwOnNextBufferData) {
                throwOnNextBufferData = false;
                throw new RuntimeException("simulated bufferData failure");
            }
            int id = bufferForTarget(target);
            byte[] arr = new byte[data.remaining()];
            int pos = data.position();
            data.get(arr);
            data.position(pos);
            buffers.put(Integer.valueOf(id), arr);
        }

        @Override public void bufferSubData(int target, long offsetBytes, ByteBuffer data) {
            totalCalls++;
            if (throwOnNextBufferSubData) {
                throwOnNextBufferSubData = false;
                throw new RuntimeException("simulated bufferSubData failure");
            }
            int id = bufferForTarget(target);
            byte[] arr = buffers.get(Integer.valueOf(id));
            int len = data.remaining();
            int pos = data.position();
            data.get(arr, (int) offsetBytes, len);
            data.position(pos);
        }

        @Override public void copyBufferSubData(
                int readTarget, int writeTarget, long readOffset, long writeOffset, long sizeBytes) {
            totalCalls++;
            copyBufferSubDataCalls++;
            byte[] src = buffers.get(Integer.valueOf(bufferForTarget(readTarget)));
            byte[] dst = buffers.get(Integer.valueOf(bufferForTarget(writeTarget)));
            System.arraycopy(src, (int) readOffset, dst, (int) writeOffset, (int) sizeBytes);
        }

        @Override public int genVertexArrays() {
            totalCalls++;
            int id = nextVao++;
            vaos.put(Integer.valueOf(id), new FakeVao());
            return id;
        }

        @Override public void deleteVertexArrays(int vao) {
            totalCalls++;
            if (vaos.remove(Integer.valueOf(vao)) == null) {
                throw new IllegalStateException("Double/unknown deleteVertexArrays(" + vao + ")");
            }
        }

        @Override public void bindVertexArray(int vao) {
            totalCalls++;
            boundVao = vao;
            FakeVao v = vaos.get(Integer.valueOf(vao));
            if (v != null) {
                boundElementArrayBuffer = v.boundEbo;
            }
        }

        private FakeAttr attr(int index) {
            FakeVao v = vaos.get(Integer.valueOf(boundVao));
            FakeAttr a = v.attrs.get(Integer.valueOf(index));
            if (a == null) {
                a = new FakeAttr();
                v.attrs.put(Integer.valueOf(index), a);
            }
            return a;
        }

        @Override public void enableVertexAttribArray(int index) {
            totalCalls++;
            attr(index).enabled = true;
        }

        @Override public void disableVertexAttribArray(int index) {
            totalCalls++;
            FakeVao v = vaos.get(Integer.valueOf(boundVao));
            if (v != null) {
                FakeAttr a = v.attrs.get(Integer.valueOf(index));
                if (a != null) {
                    a.enabled = false;
                }
            }
        }

        @Override public void vertexAttrib4f(int index, float x, float y, float z, float w) {
            totalCalls++;
            if (index == ShaderGbufferBridge.ATTR_LOC_MC_ENTITY) {
                genericAttrib5Calls++;
                genericAttrib5[0] = x;
                genericAttrib5[1] = y;
                genericAttrib5[2] = z;
                genericAttrib5[3] = w;
            }
        }

        @Override public void vertexAttribIPointer(
                int index, int size, int type, int stride, long pointerOffset) {
            totalCalls++;
            FakeAttr a = attr(index);
            a.integer = true;
            a.size = size;
            a.type = type;
            a.normalized = false;
            a.stride = stride;
            a.offset = pointerOffset;
        }

        @Override public void vertexAttribPointer(
                int index, int size, int type, boolean normalized, int stride, long pointerOffset) {
            totalCalls++;
            FakeAttr a = attr(index);
            a.integer = false;
            a.size = size;
            a.type = type;
            a.normalized = normalized;
            a.stride = stride;
            a.offset = pointerOffset;
            a.boundBuffer = boundArrayBuffer;
        }

        @Override public void multiDrawElementsIndirect(
                int mode, int indexType, long indirectOffset, int drawCount, int stride) {
            totalCalls++;
            if (throwOnDraw) {
                throw new RuntimeException("simulated draw failure");
            }
            System.arraycopy(genericAttrib5, 0, genericAttrib5AtLastDraw, 0, 4);
            mdiDrawCalls++;
            byte[] raw = buffers.get(Integer.valueOf(boundIndirectBuffer));
            ByteBuffer view = ByteBuffer.wrap(raw).order(ByteOrder.nativeOrder());
            lastMdiCommands.clear();
            int s = stride == 0 ? 20 : stride;
            for (int i = 0; i < drawCount; i++) {
                int off = (int) indirectOffset + i * s;
                lastMdiCommands.add(new MdiCmd(
                        view.getInt(off),
                        view.getInt(off + 4),
                        view.getInt(off + 8),
                        view.getInt(off + 12),
                        view.getInt(off + 16)));
            }
        }

        @Override public void multiDrawElementsBaseVertex(
                int mode, int[] counts, int indexType, int[] indices, int[] baseVertices, int drawCount) {
            totalCalls++;
            if (throwOnDraw) {
                throw new RuntimeException("simulated draw failure");
            }
            System.arraycopy(genericAttrib5, 0, genericAttrib5AtLastDraw, 0, 4);
            mdebvDrawCalls++;
            lastMdiCommands.clear();
            for (int i = 0; i < drawCount; i++) {
                lastMdiCommands.add(new MdiCmd(counts[i], 1, indices[i], baseVertices[i], 0));
            }
        }

        @Override public void drawElementsBaseVertex(
                int mode, int count, int indexType, long indexByteOffset, int baseVertex) {
            totalCalls++;
            if (throwOnDraw) {
                throw new RuntimeException("simulated draw failure");
            }
            System.arraycopy(genericAttrib5, 0, genericAttrib5AtLastDraw, 0, 4);
            debvDrawCalls++;
        }

        @Override public int createProgram(String vertexSource, String fragmentSource) {
            totalCalls++;
            if (rejectAllShaders) {
                return 0;
            }
            if (rejectShaderVersion != null && vertexSource.startsWith(rejectShaderVersion)) {
                return 0;
            }
            int id = nextProg++;
            programs.add(Integer.valueOf(id));
            return id;
        }

        @Override public void useProgram(int program) {
            totalCalls++;
            useProgramCalls++;
            currentProgram = program;
            boundProgramsHistory.add(Integer.valueOf(program));
        }

        @Override public void deleteProgram(int program) {
            totalCalls++;
            if (!programs.remove(Integer.valueOf(program))) {
                throw new IllegalStateException("Double/unknown deleteProgram(" + program + ")");
            }
        }

        @Override public int getUniformLocation(int program, String name) {
            totalCalls++;
            Integer loc = uniformLocs.get(name);
            if (loc == null) {
                loc = Integer.valueOf(nextUniformLoc++);
                uniformLocs.put(name, loc);
                locToName.put(loc, name);
            }
            return loc.intValue();
        }

        @Override public void uniformMatrix4fv(int location, boolean transpose, float[] matrix16) {
            totalCalls++;
        }

        @Override public void uniform3f(int location, float x, float y, float z) {
            totalCalls++;
            String name = locToName.get(Integer.valueOf(location));
            if (name != null) {
                uniform3fValues.put(name, new float[] { x, y, z });
            }
        }

        @Override public void uniform4f(int location, float x, float y, float z, float w) {
            totalCalls++;
        }

        @Override public void uniform1i(int location, int value) {
            totalCalls++;
            String name = locToName.get(Integer.valueOf(location));
            if (name != null) {
                uniform1iValues.put(name, Integer.valueOf(value));
            }
        }

        @Override public void uniform1f(int location, float value) {
            totalCalls++;
            String name = locToName.get(Integer.valueOf(location));
            if (name != null) {
                uniform1fValues.put(name, Float.valueOf(value));
            }
        }

        @Override public int getInteger(int pname) {
            totalCalls++;
            switch (pname) {
                case VesselChunkRenderDriver.GL_CURRENT_PROGRAM: return currentProgram;
                case VesselChunkRenderDriver.GL_VERTEX_ARRAY_BINDING: return boundVao;
                case VesselChunkRenderDriver.GL_ARRAY_BUFFER_BINDING: return boundArrayBuffer;
                case VesselChunkRenderDriver.GL_ELEMENT_ARRAY_BUFFER_BINDING: return boundElementArrayBuffer;
                case VesselChunkRenderDriver.GL_DRAW_INDIRECT_BUFFER_BINDING: return boundIndirectBuffer;
                case VesselChunkRenderDriver.GL_COPY_READ_BUFFER_BINDING: return boundCopyRead;
                case VesselChunkRenderDriver.GL_COPY_WRITE_BUFFER_BINDING: return boundCopyWrite;
                case VesselChunkRenderDriver.GL_ACTIVE_TEXTURE: return activeTexture;
                case VesselChunkRenderDriver.GL_TEXTURE_BINDING_2D:
                    if (throwOnNextGetTexBinding2D) {
                        throwOnNextGetTexBinding2D = false;
                        throw new RuntimeException("simulated texture binding query failure");
                    }
                    Integer t = boundTextures2D.get(Integer.valueOf(activeTexture));
                    return t != null ? t.intValue() : 0;
                default:
                    throw new IllegalArgumentException("Unexpected getInteger pname 0x" + Integer.toHexString(pname));
            }
        }

        @Override public void activeTexture(int textureUnit) {
            totalCalls++;
            activeTexture = textureUnit;
        }

        @Override public void bindTexture(int target, int texture) {
            totalCalls++;
            boundTextures2D.put(Integer.valueOf(activeTexture), Integer.valueOf(texture));
        }

        @Override public boolean isMdiSupported() {
            return mdiSupported;
        }

        @Override public boolean isMultiBaseVertexSupported() {
            return multiBaseVertexSupported;
        }
    }

    private static final class NoopGbufferGl implements GlCallbacks {
        @Override public void bindFramebuffer(int target, int framebuffer) { }
        @Override public void drawBuffers(int[] buffers) { }
        @Override public void useProgram(int program) { }
        @Override public void viewport(int x, int y, int width, int height) { }
        @Override public void activeTexture(int textureUnit) { }
        @Override public void bindTexture2D(int texture) { }
        @Override public void blitDepth(int s, int d, int sw, int sh, int dw, int dh) { }
        @Override public int getBoundFramebuffer() { return 0; }
        @Override public int getBoundProgram() { return 0; }
    }

    /** Public stub mimicking LWJGL 3 {@code PointerBuffer} for reflective binding verification. */
    public static final class StubPointerBuffer {
        private final long[] data;

        private StubPointerBuffer(int cap) {
            this.data = new long[cap];
        }

        /** Allocates a stub pointer buffer. */
        public static StubPointerBuffer allocateDirect(int cap) {
            return new StubPointerBuffer(cap);
        }

        /** Writes one pointer offset. */
        public StubPointerBuffer put(int index, long value) {
            data[index] = value;
            return this;
        }

        /** Sets position. */
        public StubPointerBuffer position(int pos) {
            return this;
        }

        /** Sets limit. */
        public StubPointerBuffer limit(int lim) {
            return this;
        }
    }

    /** Public stub mimicking static LWJGL OpenGL methods for reflective {@code bindFromClasses}. */
    public static final class StubGlStatic {
        /** Simulated OpenGL 4.3 capability flag. */
        public boolean OpenGL43 = true;
        /** Simulated OpenGL 3.2 capability flag. */
        public boolean OpenGL32 = true;
        static int nextId = 1;
        static int liveShaders;
        static int livePrograms;
        static int mdebvCalls;
        static int debvCalls;
        static int mat4BufCalls;
        static int disableAttrCalls;
        static int attrib4fCalls;
        static float lastAttrib4fX;
        static float lastAttrib4fW;
        static boolean failCompile;

        static void reset() {
            nextId = 1;
            liveShaders = 0;
            livePrograms = 0;
            mdebvCalls = 0;
            debvCalls = 0;
            mat4BufCalls = 0;
            disableAttrCalls = 0;
            attrib4fCalls = 0;
            lastAttrib4fX = 0.0f;
            lastAttrib4fW = 0.0f;
            failCompile = false;
        }

        /** Stub capability query. */
        public static StubGlStatic getCapabilities() { return new StubGlStatic(); }
        /** Stub glGenBuffers. */
        public static int glGenBuffers() { return nextId++; }
        /** Stub glDeleteBuffers. */
        public static void glDeleteBuffers(int id) { }
        /** Stub glBindBuffer. */
        public static void glBindBuffer(int t, int id) { }
        /** Stub glBufferData(size). */
        public static void glBufferData(int t, long size, int u) { }
        /** Stub glBufferData(buf). */
        public static void glBufferData(int t, ByteBuffer b, int u) { }
        /** Stub glBufferSubData. */
        public static void glBufferSubData(int t, long o, ByteBuffer b) { }
        /** Stub glCopyBufferSubData. */
        public static void glCopyBufferSubData(int rt, int wt, long ro, long wo, long sz) { }
        /** Stub glGenVertexArrays. */
        public static int glGenVertexArrays() { return nextId++; }
        /** Stub glDeleteVertexArrays. */
        public static void glDeleteVertexArrays(int id) { }
        /** Stub glBindVertexArray. */
        public static void glBindVertexArray(int id) { }
        /** Stub glEnableVertexAttribArray. */
        public static void glEnableVertexAttribArray(int i) { }
        /** Stub glDisableVertexAttribArray. */
        public static void glDisableVertexAttribArray(int i) { disableAttrCalls++; }
        /** Stub glVertexAttrib4f. */
        public static void glVertexAttrib4f(int i, float x, float y, float z, float w) {
            attrib4fCalls++;
            lastAttrib4fX = x;
            lastAttrib4fW = w;
        }
        /** Stub glVertexAttribIPointer. */
        public static void glVertexAttribIPointer(int i, int s, int t, int st, long p) { }
        /** Stub glVertexAttribPointer. */
        public static void glVertexAttribPointer(int i, int s, int t, boolean n, int st, long p) { }
        /** Stub glMultiDrawElementsIndirect. */
        public static void glMultiDrawElementsIndirect(int m, int t, long o, int c, int s) { }
        /** Stub glMultiDrawElementsBaseVertex. */
        public static void glMultiDrawElementsBaseVertex(
                int m, IntBuffer c, int t, StubPointerBuffer idx, IntBuffer bv) {
            mdebvCalls++;
        }
        /** Stub glDrawElementsBaseVertex. */
        public static void glDrawElementsBaseVertex(int m, int c, int t, long o, int bv) {
            debvCalls++;
        }
        /** Stub glCreateShader. */
        public static int glCreateShader(int type) {
            liveShaders++;
            return nextId++;
        }
        /** Stub glShaderSource. */
        public static void glShaderSource(int s, CharSequence src) { }
        /** Stub glCompileShader. */
        public static void glCompileShader(int s) { }
        /** Stub glGetShaderi. */
        public static int glGetShaderi(int s, int p) {
            if (p == VesselChunkRenderDriver.GL_COMPILE_STATUS) {
                return failCompile ? 0 : 1;
            }
            return 16;
        }
        /** Stub glGetShaderInfoLog. */
        public static String glGetShaderInfoLog(int s, int max) { return "stub-log"; }
        /** Stub glDeleteShader. */
        public static void glDeleteShader(int s) { liveShaders--; }
        /** Stub glCreateProgram. */
        public static int glCreateProgram() {
            livePrograms++;
            return nextId++;
        }
        /** Stub glAttachShader. */
        public static void glAttachShader(int p, int s) { }
        /** Stub glDetachShader. */
        public static void glDetachShader(int p, int s) { }
        /** Stub glLinkProgram. */
        public static void glLinkProgram(int p) { }
        /** Stub glGetProgrami. */
        public static int glGetProgrami(int p, int pname) { return 1; }
        /** Stub glGetProgramInfoLog. */
        public static String glGetProgramInfoLog(int p, int max) { return ""; }
        /** Stub glUseProgram. */
        public static void glUseProgram(int p) { }
        /** Stub glDeleteProgram. */
        public static void glDeleteProgram(int p) { livePrograms--; }
        /** Stub glGetUniformLocation. */
        public static int glGetUniformLocation(int p, CharSequence name) { return 1; }
        /** Stub glUniformMatrix4fv (LWJGL 3 array). */
        public static void glUniformMatrix4fv(int l, boolean t, float[] m) { }
        /** Stub glUniformMatrix4 (LWJGL 2 FloatBuffer). */
        public static void glUniformMatrix4(int l, boolean t, FloatBuffer m) { mat4BufCalls++; }
        /** Stub glUniform3f. */
        public static void glUniform3f(int l, float x, float y, float z) { }
        /** Stub glUniform4f. */
        public static void glUniform4f(int l, float x, float y, float z, float w) { }
        /** Stub glUniform1i. */
        public static void glUniform1i(int l, int v) { }
        /** Stub glUniform1f. */
        public static void glUniform1f(int l, float v) { }
        /** Stub glGetInteger. */
        public static int glGetInteger(int p) { return 0; }
        /** Stub glActiveTexture. */
        public static void glActiveTexture(int u) { }
        /** Stub glBindTexture. */
        public static void glBindTexture(int t, int id) { }
    }

    private static final class FakeVertexBufferObj {
        private int arrayObjectId;

        FakeVertexBufferObj(int arrayObjectId) {
            this.arrayObjectId = arrayObjectId;
        }
    }

    private static final class FakeBufferBuilderObj {
        private final int vertices;

        FakeBufferBuilderObj(int vertices) {
            this.vertices = vertices;
        }
    }

    private static final class FakeSidecarVao {
        boolean enabled;
        int attrIndex = -1;
        int size;
        int type;
        boolean normalized = true;
        int stride = -1;
        long offset = -1L;
        int boundBuffer;
        int divisor = -1;
    }

    private static final class FakeSidecarGl implements SidecarGl {
        final Map<Integer, byte[]> buffers = new HashMap<Integer, byte[]>();
        final Map<Integer, FakeSidecarVao> vaos = new HashMap<Integer, FakeSidecarVao>();
        final Map<Integer, Integer> boundVaoAtDelete = new HashMap<Integer, Integer>();
        final List<Integer> boundVaoHistory = new ArrayList<Integer>();
        final Set<Integer> retainedByUnboundVao = new HashSet<Integer>();
        int nextBuf = 1;
        int boundVao;
        int boundArrayBuffer;
        int totalCalls;
        int genBufferCalls;
        int bindVaoCalls;
        int lastUsage;
        boolean returnZeroOnNextGenBuffers;
        boolean throwOnNextBufferData;
        boolean throwOnNextDisableAttrib;
        int throwOnDeleteBufferId;

        void createVao(int vaoId) {
            vaos.put(Integer.valueOf(vaoId), new FakeSidecarVao());
        }

        void deleteVao(int vaoId) {
            vaos.remove(Integer.valueOf(vaoId));
        }

        @Override public int genBuffers() {
            totalCalls++;
            genBufferCalls++;
            if (returnZeroOnNextGenBuffers) {
                returnZeroOnNextGenBuffers = false;
                return 0;
            }
            int id = nextBuf++;
            buffers.put(Integer.valueOf(id), new byte[0]);
            return id;
        }

        @Override public void deleteBuffers(int buffer) {
            totalCalls++;
            boundVaoAtDelete.put(Integer.valueOf(buffer), Integer.valueOf(boundVao));
            if (buffers.remove(Integer.valueOf(buffer)) == null) {
                throw new IllegalStateException("Double/unknown sidecar deleteBuffers(" + buffer + ")");
            }
            FakeSidecarVao bound = vaos.get(Integer.valueOf(boundVao));
            if (bound != null && bound.boundBuffer == buffer) {
                bound.boundBuffer = 0;
            }
            for (Map.Entry<Integer, FakeSidecarVao> e : vaos.entrySet()) {
                if (e.getKey().intValue() != boundVao && e.getValue().boundBuffer == buffer) {
                    retainedByUnboundVao.add(Integer.valueOf(buffer));
                }
            }
            if (throwOnDeleteBufferId != 0 && buffer == throwOnDeleteBufferId) {
                throwOnDeleteBufferId = 0;
                throw new RuntimeException("simulated sidecar deleteBuffers failure " + buffer);
            }
        }

        @Override public void bindBuffer(int target, int buffer) {
            totalCalls++;
            if (target != VanillaChunkEntityAttrib21.GL_ARRAY_BUFFER) {
                throw new IllegalArgumentException("Unexpected target " + target);
            }
            boundArrayBuffer = buffer;
        }

        @Override public void bufferData(int target, ByteBuffer data, int usage) {
            totalCalls++;
            if (!data.isDirect()) {
                throw new IllegalArgumentException("sidecar bufferData requires direct ByteBuffer");
            }
            if (throwOnNextBufferData) {
                throwOnNextBufferData = false;
                throw new RuntimeException("simulated sidecar bufferData failure");
            }
            if (target != VanillaChunkEntityAttrib21.GL_ARRAY_BUFFER) {
                throw new IllegalArgumentException("Unexpected target " + target);
            }
            lastUsage = usage;
            byte[] copy = new byte[data.remaining()];
            int pos = data.position();
            data.get(copy);
            data.position(pos);
            buffers.put(Integer.valueOf(boundArrayBuffer), copy);
        }

        @Override public void bindVertexArray(int vao) {
            totalCalls++;
            bindVaoCalls++;
            boundVao = vao;
            boundVaoHistory.add(Integer.valueOf(vao));
        }

        @Override public boolean isVertexArray(int vao) {
            totalCalls++;
            return vaos.containsKey(Integer.valueOf(vao));
        }

        private FakeSidecarVao currentVao() {
            FakeSidecarVao v = vaos.get(Integer.valueOf(boundVao));
            if (v == null) {
                throw new IllegalStateException("Bound VAO " + boundVao + " does not exist");
            }
            return v;
        }

        @Override public void enableVertexAttribArray(int index) {
            totalCalls++;
            FakeSidecarVao v = currentVao();
            v.enabled = true;
            v.attrIndex = index;
        }

        @Override public void disableVertexAttribArray(int index) {
            totalCalls++;
            if (throwOnNextDisableAttrib) {
                throwOnNextDisableAttrib = false;
                throw new RuntimeException("simulated sidecar disableVertexAttribArray failure");
            }
            FakeSidecarVao v = currentVao();
            v.enabled = false;
            v.attrIndex = index;
        }

        @Override public void vertexAttribPointer(
                int index, int size, int type, boolean normalized, int stride, long pointerOffset) {
            totalCalls++;
            FakeSidecarVao v = currentVao();
            v.attrIndex = index;
            v.size = size;
            v.type = type;
            v.normalized = normalized;
            v.stride = stride;
            v.offset = pointerOffset;
            v.boundBuffer = boundArrayBuffer;
        }

        @Override public void vertexAttribDivisor(int index, int divisor) {
            totalCalls++;
            FakeSidecarVao v = currentVao();
            v.attrIndex = index;
            v.divisor = divisor;
        }

        @Override public int getInteger(int pname) {
            totalCalls++;
            if (pname == VanillaChunkEntityAttrib21.GL_VERTEX_ARRAY_BINDING) {
                return boundVao;
            }
            if (pname == VanillaChunkEntityAttrib21.GL_ARRAY_BUFFER_BINDING) {
                return boundArrayBuffer;
            }
            throw new IllegalArgumentException("Unexpected pname " + pname);
        }
    }

    /** Public stub mimicking LWJGL 3 {@code GLCapabilities} fields for {@link Lwjgl3SidecarGl}. */
    public static final class StubSidecarCaps {
        /** Simulated OpenGL 3.3 capability flag. */
        public boolean OpenGL33;
        /** Simulated {@code GL_ARB_instanced_arrays} capability flag. */
        public boolean GL_ARB_instanced_arrays;

        StubSidecarCaps(boolean openGl33, boolean arbInstanced) {
            this.OpenGL33 = openGl33;
            this.GL_ARB_instanced_arrays = arbInstanced;
        }
    }

    /** Public static stub mimicking LWJGL 3 entry points for {@link Lwjgl3SidecarGl}. */
    public static final class StubSidecarGlStatic {
        static int nextId = 1;
        static int genCalls;
        static int deleteCalls;
        static int bufferDataCalls;
        static int enableCalls;
        static int disableCalls;
        static int ptrCalls;
        static int divisorCalls;
        static int arbDivisorCalls;
        static boolean throwNoContextOnCaps;
        static StubSidecarCaps currentCaps = new StubSidecarCaps(true, true);

        static void reset() {
            nextId = 1;
            genCalls = 0;
            deleteCalls = 0;
            bufferDataCalls = 0;
            enableCalls = 0;
            disableCalls = 0;
            ptrCalls = 0;
            divisorCalls = 0;
            arbDivisorCalls = 0;
            throwNoContextOnCaps = false;
            currentCaps = new StubSidecarCaps(true, true);
        }

        /** Stub capability query. */
        public static StubSidecarCaps getCapabilities() {
            if (throwNoContextOnCaps) {
                throw new IllegalStateException("No OpenGL context is current");
            }
            return currentCaps;
        }
        /** Stub glGenBuffers. */
        public static int glGenBuffers() { genCalls++; return nextId++; }
        /** Stub glDeleteBuffers. */
        public static void glDeleteBuffers(int id) { deleteCalls++; }
        /** Stub glBindBuffer. */
        public static void glBindBuffer(int t, int id) { }
        /** Stub glBufferData. */
        public static void glBufferData(int t, ByteBuffer b, int u) { bufferDataCalls++; }
        /** Stub glBindVertexArray. */
        public static void glBindVertexArray(int vao) { }
        /** Stub glIsVertexArray. */
        public static boolean glIsVertexArray(int vao) { return vao > 0; }
        /** Stub glEnableVertexAttribArray. */
        public static void glEnableVertexAttribArray(int i) { enableCalls++; }
        /** Stub glDisableVertexAttribArray. */
        public static void glDisableVertexAttribArray(int i) { disableCalls++; }
        /** Stub glVertexAttribPointer. */
        public static void glVertexAttribPointer(int i, int s, int t, boolean n, int st, long p) { ptrCalls++; }
        /** Stub glVertexAttribDivisor. */
        public static void glVertexAttribDivisor(int i, int d) { divisorCalls++; }
        /** Stub glVertexAttribDivisorARB. */
        public static void glVertexAttribDivisorARB(int i, int d) { arbDivisorCalls++; }
        /** Stub glGetInteger. */
        public static int glGetInteger(int p) { return 0; }
    }
}
