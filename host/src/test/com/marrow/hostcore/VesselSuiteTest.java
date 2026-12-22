package com.marrow.hostcore;

import com.marrow.bridge.MarrowBridge;
import com.marrow.bridge.VesselRuntime;
import com.marrow.hostcore.VesselChunkRenderDriver.TerrainGl;
import com.marrow.hostcore.VesselCullBridge.ChunkOpacityLookup;
import com.marrow.hostcore.VesselCullBridge.SectionVisBitset;
import com.marrow.hostcore.VesselHudCacheBridge.HudGl;
import com.marrow.hostcore.VesselHudCacheBridge.HudStateKey;
import com.marrow.hostcore.VesselHudCacheBridge.Outcome;
import com.marrow.hostcore.VesselImmediateBatcher.BatchFlushSink;
import com.marrow.hostcore.VesselImmediateBatcher.RenderKey;
import com.marrow.hostcore.VesselLightEngine.DataLayerAdapter;
import com.marrow.hostcore.VesselLightEngine.LevelLightEngineBridge;
import com.marrow.hostcore.VesselLightEngine.LightStats;
import com.marrow.hostcore.VesselLightEngine.SectionLightStore;
import com.marrow.hostcore.VesselMmdl2Exporter.BiomeColorEntry;
import com.marrow.hostcore.VesselServerAccel.RecipeLookupCache;
import com.marrow.hostcore.VesselServerAccel.ServerAccelStats;
import com.marrow.hostcore.VesselServerAccel.ServerTickBridge;
import com.marrow.hostcore.VesselMmdl2Exporter.ExportResult;
import com.marrow.hostcore.VesselMmdl2Exporter.ModelExportSource;
import com.marrow.hostcore.VesselMmdl2Exporter.StateSpec;
import com.marrow.hostcore.VesselSuite.BlockEntityPosReader;
import com.marrow.hostcore.VesselSuite.EntityAabbReader;
import com.marrow.hostcore.VesselSuite.GoalTickKey;
import com.marrow.hostcore.VesselSuite.HopperTickKey;
import com.marrow.hostcore.VesselSuite.Lease;
import com.marrow.hostcore.VesselSuite.LifecycleListener;
import com.marrow.hostcore.VesselSuite.LightmapKeyProvider;
import com.marrow.hostcore.VesselSuite.RecipeLookupKey;
import com.marrow.hostcore.VesselSuite.ServerTickKeyReader;
import java.lang.reflect.Field;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.AbstractMap;
import java.util.Collections;
import java.util.ConcurrentModificationException;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Properties;
import java.util.Set;
import java.util.concurrent.Callable;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.locks.ReentrantLock;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;
import java.util.function.IntConsumer;
import java.util.function.IntFunction;
import java.util.function.LongSupplier;
import java.util.function.Supplier;
import java.util.function.ToLongFunction;

/**
 * Pure Java 8 verification suite for {@link VesselSuite}.
 */
public final class VesselSuiteTest {
    private static final String TEST_THREAD_PREFIX = "vessel-suite-test-io-";
    private static final long TIMEOUT_MS = 5_000L;

    private static int passed;
    private static int failed;

    private VesselSuiteTest() {
    }

    /** Entry point; exits with code {@code 0} when all checks pass, {@code 1} otherwise. */
    public static void main(String[] args) throws Exception {
        MarrowBridge.ErrorSink savedSink = MarrowBridge.errorSink;
        try {
            testFullLifecycleAndHookDelegation();
            testApplyConfigPropagation();
            testLifecycleFanOutAndThrowingListenerIsolation();
            testChunkIoLazyStartCancellationAndCleanup();
            testFormatStatusJsonStrictRfc8259();
            testSystemPropertiesAndPreInitRegistration();
            testSingletonAndConcurrentInitShutdown();
            testReinitializeAfterShutdown();
            testClosingStateBlocksConcurrentInitializeUntilDone();
            testVirtualMachineErrorPropagatesAndClosesPool();
            testCullBridgeLifecycleSyncAndShutdown();
            testHudCacheAndSimIoLifecycle();
            testVesselRuntimeLifecycleForwarding();
            testChunkRenderDriverLifecycleAndFaultIsolation();
            testRenderGateAdapterLifecycleAndDelegation();
            testMmdl2MemoryInternerAndImmediateBatcherLifecycle();
            testLeaseAcquireReleaseAndDoubleRelease();
            testLeaseClosingBlocksConcurrentAcquireAndRejectsReentrant();
            testLeaseFailedInitializeRollsBackRefCountAndResources();
            testLeaseLegacyInteropStaleGenerationAndConcurrency();
            testTerrainGlSwapGuardAndConcurrentStatusJson();
            testTerrainGlOwningBackendRetainedAcrossDetach();
            testApplyConfigDoesNotDeadlockWithSetTerrainGl();
            testShutdownFinallyHooksAndDeferredBatcherDestroy();
            testImmediateBatcherOuterOperationAndExitDrain();
            testStartingStateBlocksConcurrentWaitersRejectsReentrantAndRollsBack();
            testTerrainDriverSnapshotGuardAndWithChunkRenderDriver();
            testLightEngineAndServerAccelLifecycleAndJson();
            testLightEngineAndServerAccelStartingRollbackAndToggle();
            testShutdownDeadlockRejectedInsideWithChunkRenderDriver();
            testTerrainGlExplicitUploadOwnerGuardAndShutdown();
            testImmediateBatcherSinkIsolatedAcrossLifecycleRestart();
            testBatcherCallbackLifecycleWaitAndTerrainLockDeferral();
            testTerrainGlMismatchedExplicitUploadDetachedInSuite();
            testServerAccelOverlappingDisableEnableInvalidatesCache();
            testLightEnginePerDimensionIsolationAndUnloadRouting();
            testHotLoopGateAdapterLifecycleAndRollback();
            testHotLoopGateAdapterDelegationAndFailOpen();
            testLightmapRenderStateGate();
            testLightBridgeReceiverIdentityIsolation();
            testLightBridgeDrainsAndFailsOpenWithoutDelegate();
            testDelayedUnloadFromPriorLifecycleDoesNotTouchNewLightEngine();
            testUnloadAfterMatchReleasePreservesReattachedBridgeQueue();
            testServerTickBridgeDirectFallbackAndIsolation();
            testDirectConfigToggleClearsServerAccelCachesAndVetoes();
            testDirectDisablePublishesSettingsBeforeGeneration();
            testAllEngineSettersClearedWithoutClosingCallerBridges();
            testAttachAllIfReadyRejectsClosingAndRestartedSuite();
            testSectionCompileDelegateSlotIsolationAndLifecycle();
            testNativeMdiSectionCompileDelegateLevelChunkBlockEntities();
            testRetiredHotLoopAdapterCannotVetoWithNextRunDriver();
            testConstructorAndArgumentValidation();
        } finally {
            MarrowBridge.errorSink = savedSink;
            VesselSuite.getInstance().resetForTest();
            VesselConfigBridge.resetForTest();
            VesselPatchHooks.resetForTest();
            VesselAotRuntime.onShutdown();
            VesselAotRuntime.drawStateCache().resetCounters();
            VesselSimIoBridge.resetForTest();
            VesselRuntime.reset();
        }
        System.out.println("[VesselSuiteTest] passed=" + passed + " failed=" + failed);
        if (failed != 0) {
            System.exit(1);
        }
    }

    private static void resetGlobals() {
        MarrowBridge.errorSink = null;
        VesselConfigBridge.resetForTest();
        VesselPatchHooks.resetForTest();
        VesselAotRuntime.onShutdown();
        VesselAotRuntime.drawStateCache().resetCounters();
        VesselSimIoBridge.resetForTest();
        VesselRuntime.reset();
    }

    private static VesselSuite newTestSuite(int workers, String suffix) {
        return new VesselSuite(workers, TEST_THREAD_PREFIX + suffix + "-");
    }

    private static int countLiveThreads(String prefix) {
        Map<Thread, StackTraceElement[]> traces = Thread.getAllStackTraces();
        int count = 0;
        for (Thread t : traces.keySet()) {
            if (t.isAlive() && t.getName().startsWith(prefix)) {
                count++;
            }
        }
        return count;
    }

    private static boolean isEnvBenchAbTruthy() {
        String env = System.getenv(VesselConfigBridge.ENV_BENCH_AB);
        if (env == null) {
            return false;
        }
        String trimmed = env.trim().toLowerCase();
        return "1".equals(trimmed) || "true".equals(trimmed) || "yes".equals(trimmed) || "on".equals(trimmed);
    }

    private static void testFullLifecycleAndHookDelegation() throws Exception {
        resetGlobals();
        String prefix = TEST_THREAD_PREFIX + "full-";
        VesselSuite suite = new VesselSuite(2, prefix);
        try {
            checkEq(0, countLiveThreads(prefix), "no threads before init");
            checkEq(0, countLiveThreads(VesselCullBridge.WORKER_THREAD_PREFIX), "no cull worker before init");
            check(!suite.isInitialized(), "not initialized initially");
            checkEq(0, suite.mcVersion(), "mcVersion 0 initially");
            check(suite.framePacer() == null, "framePacer null initially");
            check(suite.renderFactorCache() == null, "renderFactorCache null initially");
            check(suite.chunkIoPool() == null, "chunkIoPool null initially");
            check(suite.cullBridge() == null, "cullBridge null initially");
            check(suite.hudCacheBridge() == null, "hudCacheBridge null initially");
            check(suite.chunkRenderDriver() == null, "chunkRenderDriver null initially");
            check(suite.memoryInterner() == null, "memoryInterner null initially");
            check(suite.immediateBatcher() == null, "immediateBatcher null initially");
            check(suite.lightEngine() == null, "lightEngine null initially");
            check(suite.serverAccel() == null, "serverAccel null initially");
            check(suite.renderGateAdapter() == null, "renderGateAdapter null initially");
            check(!suite.hasMmdl2Export(), "hasMmdl2Export false initially");
            checkEq(0, suite.lastMmdl2Crc32(), "lastMmdl2Crc32 0 initially");
            checkEq(0, suite.lastMmdl2Bytes(), "lastMmdl2Bytes 0 initially");
            check(suite.lastMmdl2Stats() == null, "lastMmdl2Stats null initially");
            check(suite.chunkTickSkipper() == null, "chunkTickSkipper null initially");
            check(suite.poiAdapter() == null, "poiAdapter null initially");
            check(suite.startupTimer() == null, "startupTimer null initially");

            Map<String, Object> preJson = asObject(StrictJsonParser.parse(suite.formatStatusJson()));
            checkEq(Boolean.FALSE, preJson.get("initialized"), "pre-init JSON initialized=false");
            checkEq(Long.valueOf(0L), preJson.get("mc_version"), "pre-init JSON mc_version=0");
            check(preJson.containsKey("chunk_io") && preJson.get("chunk_io") == null, "pre-init chunk_io null");
            check(preJson.containsKey("pacer") && preJson.get("pacer") == null, "pre-init pacer null");
            check(preJson.containsKey("cull") && preJson.get("cull") == null, "pre-init cull null");
            check(preJson.containsKey("hud_cache") && preJson.get("hud_cache") == null, "pre-init hud_cache null");
            check(preJson.containsKey("sim_io") && preJson.get("sim_io") == null, "pre-init sim_io null");
            check(preJson.containsKey("terrain_driver") && preJson.get("terrain_driver") == null, "pre-init terrain_driver null");
            check(preJson.containsKey("mmdl2") && preJson.get("mmdl2") == null, "pre-init mmdl2 null");
            check(preJson.containsKey("memory_interner") && preJson.get("memory_interner") == null, "pre-init memory_interner null");
            check(preJson.containsKey("immediate_batcher") && preJson.get("immediate_batcher") == null, "pre-init immediate_batcher null");
            check(preJson.containsKey("light_engine") && preJson.get("light_engine") == null, "pre-init light_engine null");
            check(preJson.containsKey("server_accel") && preJson.get("server_accel") == null, "pre-init server_accel null");
            check(preJson.containsKey("startup") && preJson.get("startup") == null, "pre-init startup null");

            // No-op lifecycle calls before init must not throw or increment errors.
            suite.onFrameBegin(0, 0, 0, 0, 0f, 0f, 70f, 1.0f, 0.1f, 100f, 0L);
            suite.onSectionDirty(0, 1, 2, 3);
            suite.onChunkUnload(0, 1, 2);
            suite.onWorldUnload(0);
            suite.onResourceReload();
            suite.onDatapackReload();
            checkEq(0L, suite.errorCount(), "no errors on pre-init no-ops");

            check(suite.initialize(HostAbi.MC_1_21_1, true), "first initialize returns true");
            check(suite.isInitialized(), "initialized after init");
            checkEq(HostAbi.MC_1_21_1, suite.mcVersion(), "mcVersion recorded");
            check(suite.framePacer() != null, "framePacer created");
            check(suite.renderFactorCache() != null, "renderFactorCache created");
            check(suite.chunkIoPool() != null, "chunkIoPool created");
            check(suite.cullBridge() != null, "cullBridge created");
            check(!suite.cullBridge().isWorkerAlive(), "cullBridge worker starts lazily");
            checkEq(0, countLiveThreads(VesselCullBridge.WORKER_THREAD_PREFIX), "0 cull worker threads before DDA enqueue");
            check(suite.startupTimer() != null, "startupTimer created");
            checkEq(1, suite.startupTimer().phaseCount(), "vessel_init recorded once");
            checkEq(2, countLiveThreads(prefix), "2 chunk IO worker threads started");

            check(suite.memoryInterner() != null, "memoryInterner created");
            check(suite.lightEngine() != null, "lightEngine created");
            check(suite.serverAccel() == null, "serverAccel null when disabled by default");
            check(suite.renderGateAdapter() != null, "renderGateAdapter created");
            checkEq(0, suite.subsystemCount(), "built-in subsystems do not alter subsystemCount");
            checkEq(Collections.<String>emptyList(), suite.subsystemNames(), "built-in subsystems do not alter subsystemNames");

            // Idempotent double-init keeps original state and pool.
            VesselDynamicFramePacer firstPacer = suite.framePacer();
            VesselChunkIoPool firstPool = suite.chunkIoPool();
            VesselCullBridge firstCull = suite.cullBridge();
            VesselMemoryInterner firstMem = suite.memoryInterner();
            VesselLightEngine firstLight = suite.lightEngine();
            VesselRuntime.RenderGateAdapter firstGate = suite.renderGateAdapter();
            check(!suite.initialize(HostAbi.MC_1_7_10, true), "second initialize returns false");
            checkEq(HostAbi.MC_1_21_1, suite.mcVersion(), "double-init preserves mcVersion");
            check(suite.framePacer() == firstPacer, "double-init preserves framePacer");
            check(suite.chunkIoPool() == firstPool, "double-init preserves chunkIoPool");
            check(suite.cullBridge() == firstCull, "double-init preserves cullBridge");
            check(suite.memoryInterner() == firstMem, "double-init preserves memoryInterner");
            check(suite.lightEngine() == firstLight, "double-init preserves lightEngine");
            check(suite.renderGateAdapter() == firstGate, "double-init preserves renderGateAdapter");
            checkEq(2, countLiveThreads(prefix), "double-init does not leak threads");

            // Delegates are bound in VesselPatchHooks immediately.
            check(VesselPatchHooks.framePacer() != null, "VesselPatchHooks framePacer bound");
            check(VesselPatchHooks.renderFactorCache() != null, "VesselPatchHooks renderFactorCache bound");
            check(VesselPatchHooks.quadInterner() != null, "VesselPatchHooks default quadInterner bound");

            // Disabled by default: hooks fail open without calling delegates.
            check(!VesselPatchHooks.isEnabled(), "VesselPatchHooks disabled by default");
            checkEq(0L, VesselPatchHooks.computeFrameSleepNs(false, false, false, false, false, 0.0d), "disabled pacer returns 0");
            check(VesselPatchHooks.shouldRecomputeLightmap(0x42L), "disabled lightmap returns true");

            // Enable safe profile so frame pacer and render-factor caches execute.
            check(suite.applyConfig(VesselConfigBridge.KEY_PROFILE, VesselConfigBridge.PROFILE_SAFE), "apply safe profile");
            if (!isEnvBenchAbTruthy()) {
                long unfocusedNs = VesselPatchHooks.computeFrameSleepNs(false, false, false, false, false, 0.0d);
                checkEq(1_000_000_000L / VesselDynamicFramePacer.DEFAULT_UNFOCUSED_FPS, unfocusedNs, "unfocused sleep delegates to live pacer");
                long minimizedNs = VesselPatchHooks.computeFrameSleepNs(false, true, false, false, false, 0.0d);
                checkEq(1_000_000_000L / VesselDynamicFramePacer.DEFAULT_MINIMIZED_FPS, minimizedNs, "minimized sleep delegates to live pacer");
                long idleNs = VesselPatchHooks.computeFrameSleepNs(true, false, false, false, false, 120.0d);
                checkEq(1_000_000_000L / VesselDynamicFramePacer.DEFAULT_IDLE_FPS, idleNs, "idle sleep delegates to live pacer");
                long focusedNs = VesselPatchHooks.computeFrameSleepNs(true, false, false, false, false, 0.0d);
                checkEq(0L, focusedNs, "focused sleep is uncapped");
                checkEq(4L, suite.framePacer().stats().framesEvaluated(), "pacer evaluated 4 frames");
                checkEq(3L, suite.framePacer().stats().framesThrottled(), "pacer throttled 3 frames");
            }

            // Lightmap, fog, and sky caches delegate losslessly to live RenderFactorCache.
            long keyA = 0xCAFEBABE12345678L;
            long keyB = 0xCAFEBABE12345679L;
            check(VesselPatchHooks.shouldRecomputeLightmap(keyA), "lightmap first keyA recomputes");
            check(!VesselPatchHooks.shouldRecomputeLightmap(keyA), "lightmap repeat keyA skips");
            check(VesselPatchHooks.shouldRecomputeLightmap(keyB), "lightmap 1-bit changed keyB recomputes");
            checkEq(2L, suite.renderFactorCache().lightmapRecomputes(), "live lightmapRecomputes=2");
            checkEq(1L, suite.renderFactorCache().lightmapSkips(), "live lightmapSkips=1");

            check(VesselPatchHooks.shouldRecomputeFog(Long.MIN_VALUE), "fog MIN_VALUE recomputes");
            check(!VesselPatchHooks.shouldRecomputeFog(Long.MIN_VALUE), "fog MIN_VALUE skips");
            checkEq(1L, suite.renderFactorCache().fogSkips(), "live fogSkips=1");

            check(VesselPatchHooks.shouldRecomputeSky(Long.MAX_VALUE), "sky MAX_VALUE recomputes");
            check(!VesselPatchHooks.shouldRecomputeSky(Long.MAX_VALUE), "sky MAX_VALUE skips");
            checkEq(1L, suite.renderFactorCache().skySkips(), "live skySkips=1");

            // Default QuadInterner delegates to VesselMemoryInterner.
            int[] defaultQuadA = new int[] {7, 8, 9, 10};
            int[] defaultQuadB = new int[] {7, 8, 9, 10};
            check(VesselPatchHooks.internQuadVertices(defaultQuadA) == defaultQuadA, "default quad interner records first");
            check(VesselPatchHooks.internQuadVertices(defaultQuadB) == defaultQuadA, "default quad interner deduplicates via VesselMemoryInterner");

            // Explicit QuadInterner override.
            final int[] canonical = new int[] {1, 2, 3, 4};
            suite.setQuadInterner(new VesselPatchHooks.QuadInterner() {
                @Override
                public int[] intern(int[] vertices) {
                    return Arrays.equals(vertices, canonical) ? canonical : vertices;
                }
            });
            check(VesselPatchHooks.internQuadVertices(new int[] {1, 2, 3, 4}) == canonical, "quad interner delegates");

            // Shutdown and verify zero leaked threads.
            check(suite.shutdown(TIMEOUT_MS), "shutdown returns true");
            check(!suite.isInitialized(), "not initialized after shutdown");
            check(suite.framePacer() == null, "framePacer cleared after shutdown");
            check(suite.chunkIoPool() == null, "chunkIoPool cleared after shutdown");
            check(suite.cullBridge() == null, "cullBridge cleared after shutdown");
            check(suite.chunkRenderDriver() == null, "chunkRenderDriver cleared after shutdown");
            check(suite.memoryInterner() == null, "memoryInterner cleared after shutdown");
            check(suite.immediateBatcher() == null, "immediateBatcher cleared after shutdown");
            check(suite.lightEngine() == null, "lightEngine cleared after shutdown");
            check(suite.serverAccel() == null, "serverAccel cleared after shutdown");
            check(suite.renderGateAdapter() == null, "renderGateAdapter cleared after shutdown");
            check(firstCull.isShutdown(), "cullBridge shut down");
            check(firstMem.isShutdown(), "memoryInterner shut down");
            checkEq(0, firstLight.cachedQueueCapacity(), "lightEngine queues cleared after shutdown");
            check(suite.startupTimer() != null, "startupTimer retained for post-shutdown inspection");
            checkEq(0, countLiveThreads(prefix), "0 leaked chunk IO threads after shutdown");
            checkEq(0, countLiveThreads(VesselCullBridge.WORKER_THREAD_PREFIX), "0 leaked cull worker threads after shutdown");
            Map<String, Object> postJson = asObject(StrictJsonParser.parse(suite.formatStatusJson()));
            check(postJson.containsKey("cull") && postJson.get("cull") == null, "post-shutdown cull null");
            check(postJson.containsKey("terrain_driver") && postJson.get("terrain_driver") == null, "post-shutdown terrain_driver null");
            check(postJson.containsKey("mmdl2") && postJson.get("mmdl2") == null, "post-shutdown mmdl2 null");
            check(postJson.containsKey("memory_interner") && postJson.get("memory_interner") == null, "post-shutdown memory_interner null");
            check(postJson.containsKey("immediate_batcher") && postJson.get("immediate_batcher") == null, "post-shutdown immediate_batcher null");
            check(postJson.containsKey("light_engine") && postJson.get("light_engine") == null, "post-shutdown light_engine null");
            check(postJson.containsKey("server_accel") && postJson.get("server_accel") == null, "post-shutdown server_accel null");

            // Double-shutdown is idempotent.
            check(suite.shutdown(TIMEOUT_MS), "double-shutdown returns true");
            check(suite.shutdown(), "no-arg triple-shutdown returns true");
            checkEq(0L, suite.errorCount(), "0 errors in full lifecycle");
        } finally {
            suite.resetForTest();
        }
    }

    private static void testApplyConfigPropagation() {
        resetGlobals();
        VesselSuite suite = newTestSuite(1, "cfg");
        final List<String> events = new ArrayList<String>();
        try {
            check(suite.initialize(HostAbi.MC_1_21_1, false), "init for config test");
            suite.registerSubsystem("observer", new LifecycleListener() {
                @Override
                public void onConfigChanged(String key, String value, boolean bench, boolean mdi, boolean srv) {
                    events.add(key + "=" + value + "|b=" + bench + "|m=" + mdi + "|s=" + srv);
                }
            });

            check(suite.applyConfig("vessel.profile", "max"), "apply profile=max");
            check(VesselConfigBridge.isMdiTerrainEnabled(), "mdi_terrain enabled by max");
            checkEq(1, events.size(), "observer received 1 event");
            boolean expectedBench = isEnvBenchAbTruthy();
            checkEq("vessel.profile=max|b=" + expectedBench + "|m=true|s=false", events.get(0), "max event payload");

            check(suite.applyConfig("vessel.server_accel", "true"), "apply server_accel=true");
            checkEq("vessel.server_accel=true|b=" + expectedBench + "|m=true|s=true", events.get(1), "server_accel event payload");

            check(suite.applyConfig("vessel.benchmark_mode", "1"), "apply benchmark_mode=1");
            check(suite.framePacer().isBenchmarkMode(), "pacer benchmarkMode propagated true");
            checkEq(
                0L,
                VesselPatchHooks.computeFrameSleepNs(false, true, false, false, false, 120.0d),
                "benchmarkMode on pacer suppresses sleep even when call arg is false"
            );
            checkEq("vessel.benchmark_mode=1|b=true|m=true|s=true", events.get(2), "benchmark_mode=1 payload");

            check(suite.applyConfig("vessel.benchmark_mode", "0"), "apply benchmark_mode=0");
            check(!suite.framePacer().isBenchmarkMode(), "pacer benchmarkMode propagated false");
            check(
                VesselPatchHooks.computeFrameSleepNs(false, true, false, false, false, 0.0d) > 0L,
                "sleep resumes after disabling benchmarkMode"
            );
            checkEq("vessel.benchmark_mode=0|b=false|m=true|s=true", events.get(3), "benchmark_mode=0 payload");

            check(suite.applyConfig("vessel.mdi_terrain", "false"), "apply mdi_terrain=false");
            checkEq("vessel.mdi_terrain=false|b=false|m=false|s=true", events.get(4), "mdi_terrain=false payload");

            check(suite.applyConfig("vessel.profile", "off"), "apply profile=off");
            checkEq("vessel.profile=off|b=false|m=false|s=false", events.get(5), "profile=off clears flags");

            // Rejected configs and non-vessel keys do not notify listeners.
            check(!suite.applyConfig("vessel.profile", "not-a-profile"), "invalid profile rejected");
            check(!suite.applyConfig("vessel.unknown_flag", "true"), "unknown vessel key rejected");
            check(!suite.applyConfig("shader.exposure", "1.0"), "non-vessel key ignored");
            checkEq(6, events.size(), "rejected keys did not notify observer");
        } finally {
            suite.resetForTest();
        }
    }

    private static void testLifecycleFanOutAndThrowingListenerIsolation() {
        resetGlobals();
        String prefix = TEST_THREAD_PREFIX + "fanout-";
        VesselSuite suite = new VesselSuite(1, prefix);
        final List<String> log = new ArrayList<String>();
        final List<String> sinkHooks = new ArrayList<String>();
        MarrowBridge.errorSink = new MarrowBridge.ErrorSink() {
            @Override
            public void onHookError(String hook, Throwable error) {
                sinkHooks.add(hook);
            }
        };
        try {
            check(suite.initialize(HostAbi.MC_1_21_1, true), "init for fanout");
            check(suite.applyConfig("vessel.profile", "max"), "enable max");

            suite.registerSubsystem("first", new RecordingListener("first", log));
            suite.registerSubsystem("boom", new LifecycleListener() {
                @Override
                public void onFrameBegin(
                    int dim, double camX, double camY, double camZ,
                    float yawDeg, float pitchDeg, float fovDeg, float aspect,
                    float near, float far, long frameIndex
                ) {
                    throw new RuntimeException("boom-frame");
                }

                @Override
                public void onSectionDirty(int dim, int sx, int sy, int sz) {
                    throw new IllegalStateException("boom-dirty");
                }

                @Override
                public void onChunkUnload(int dim, int cx, int cz) {
                    throw new IllegalArgumentException("boom-chunk");
                }

                @Override
                public void onWorldUnload(int dim) {
                    throw new UnsupportedOperationException("boom-world");
                }

                @Override
                public void onResourceReload() {
                    throw new RuntimeException("boom-reload");
                }

                @Override
                public void onShutdown() {
                    throw new RuntimeException("boom-shutdown");
                }
            });
            suite.registerSubsystem("last", new RecordingListener("last", log));

            // Seed draw-state cache across dimensions.
            VesselAotRuntime.DrawStateCache drawCache = VesselAotRuntime.drawStateCache();
            drawCache.putSection(0, 1, 2, 3, "batch-dirty", 1L);
            drawCache.putSection(0, 4, 0, 5, "batch-chunk", 1L);
            drawCache.putSection(1, 0, 0, 0, "batch-world", 1L);
            drawCache.putSection(2, 0, 0, 0, "batch-reload", 1L);

            // Seed lightmap cache.
            check(VesselPatchHooks.shouldRecomputeLightmap(77L), "seed lightmap");
            check(!VesselPatchHooks.shouldRecomputeLightmap(77L), "cached lightmap");

            suite.onFrameBegin(0, 32.5d, 64.0d, -17.0d, 90.0f, 0.0f, 70.0f, 1.5f, 0.05f, 256.0f, 7L);
            checkEq(0, suite.chunkIoPool().focusDim(), "focusDim updated");
            checkEq(2, suite.chunkIoPool().focusChunkX(), "focusChunkX updated (floor(32.5/16)=2)");
            checkEq(-2, suite.chunkIoPool().focusChunkZ(), "focusChunkZ updated (floor(-17/16)=-2)");

            suite.onSectionDirty(0, 1, 2, 3);
            check(drawCache.getSection(0, 1, 2, 3) == null, "dirty section evicted from VesselAotRuntime");
            check(drawCache.getSection(0, 4, 0, 5) != null, "other section untouched");

            suite.onChunkUnload(0, 4, 5);
            check(drawCache.getSection(0, 4, 0, 5) == null, "unloaded chunk evicted from VesselAotRuntime");

            long genBefore = suite.chunkIoPool().currentDimensionGeneration(1);
            suite.onWorldUnload(1);
            check(drawCache.getSection(1, 0, 0, 0) == null, "unloaded world evicted");
            check(drawCache.getSection(2, 0, 0, 0) != null, "other world untouched");
            checkEq(genBefore + 1L, suite.chunkIoPool().currentDimensionGeneration(1), "chunkIo dim generation bumped");
            check(VesselPatchHooks.shouldRecomputeLightmap(77L), "world unload invalidated lightmap");
            check(!VesselPatchHooks.shouldRecomputeLightmap(77L), "re-cached lightmap");

            suite.onResourceReload();
            check(drawCache.getSection(2, 0, 0, 0) == null, "resource reload cleared draw cache");
            check(VesselPatchHooks.shouldRecomputeLightmap(77L), "resource reload invalidated lightmap");

            // Shutdown notifies siblings in reverse order and still joins chunk IO pool.
            check(suite.shutdown(TIMEOUT_MS), "shutdown succeeded despite throwing listener");
            checkEq(0, countLiveThreads(prefix), "chunk IO threads joined despite throwing listener");
            check(!VesselPatchHooks.isEnabled(), "VesselPatchHooks disabled on shutdown");
            check(VesselPatchHooks.framePacer() == null, "framePacer detached on shutdown");
            check(VesselPatchHooks.renderFactorCache() == null, "renderFactorCache detached on shutdown");
            check(VesselPatchHooks.quadInterner() == null, "quadInterner detached on shutdown");
            checkEq(0, suite.subsystemCount(), "subsystems cleared on shutdown");

            List<String> expectedLog = Arrays.asList(
                "first:frame:0:7",
                "last:frame:0:7",
                "first:dirty:0:1:2:3",
                "last:dirty:0:1:2:3",
                "first:chunk:0:4:5",
                "last:chunk:0:4:5",
                "first:world:1",
                "last:world:1",
                "first:reload",
                "last:reload",
                "last:shutdown",
                "first:shutdown"
            );
            checkEq(expectedLog, log, "fan-out order and reverse shutdown order");
            checkEq(6L, suite.errorCount(), "6 boom errors recorded");
            check(suite.lastError() instanceof RuntimeException, "lastError captured");
            checkEq("onShutdown:boom", suite.lastErrorSource(), "lastErrorSource captured");
            checkEq(6, sinkHooks.size(), "MarrowBridge.errorSink received 6 errors");
            checkEq("VesselSuite.onShutdown:boom", sinkHooks.get(5), "last errorSink hook name");

            // Double-shutdown must not re-invoke listeners or bump errors.
            check(suite.shutdown(TIMEOUT_MS), "double-shutdown returns true");
            checkEq(expectedLog, log, "double-shutdown did not replay onShutdown");
            checkEq(6L, suite.errorCount(), "double-shutdown did not add errors");
        } finally {
            MarrowBridge.errorSink = null;
            suite.resetForTest();
        }
    }

    private static void testChunkIoLazyStartCancellationAndCleanup() throws Exception {
        resetGlobals();
        String prefix = TEST_THREAD_PREFIX + "lazy-";
        final VesselSuite suite = new VesselSuite(1, prefix);
        try {
            check(suite.initialize(HostAbi.MC_26_1_2, false), "init without chunk IO pool");
            check(suite.chunkIoPool() == null, "chunkIoPool initially null");
            checkEq(0, countLiveThreads(prefix), "0 worker threads when lazy");

            VesselChunkIoPool pool = suite.ensureChunkIoPool();
            check(pool != null, "ensureChunkIoPool created pool");
            check(suite.ensureChunkIoPool() == pool, "ensureChunkIoPool is idempotent");
            checkEq(1, countLiveThreads(prefix), "1 worker thread started lazily");

            final CountDownLatch entered = new CountDownLatch(1);
            final CountDownLatch release = new CountDownLatch(1);
            CompletableFuture<byte[]> blocker = pool.submit(0, 99, 99, new Callable<byte[]>() {
                @Override
                public byte[] call() throws Exception {
                    entered.countDown();
                    release.await(5L, TimeUnit.SECONDS);
                    return new byte[] {1, 2};
                }
            });
            check(entered.await(5L, TimeUnit.SECONDS), "worker picked up blocker task");

            CompletableFuture<byte[]> queuedChunk = pool.submit(0, 2, 3, new Callable<byte[]>() {
                @Override
                public byte[] call() {
                    return new byte[] {3};
                }
            });
            CompletableFuture<byte[]> queuedWorld = pool.submit(5, 1, 1, new Callable<byte[]>() {
                @Override
                public byte[] call() {
                    return new byte[] {4};
                }
            });

            suite.onChunkUnload(0, 2, 3);
            check(queuedChunk.isCancelled(), "onChunkUnload cancelled queued read");

            suite.onWorldUnload(5);
            check(queuedWorld.isCancelled(), "onWorldUnload cancelled queued read in dim 5");

            release.countDown();
            byte[] blockerBytes = blocker.get(5L, TimeUnit.SECONDS);
            checkEq(2, blockerBytes.length, "blocker completed normally");

            check(suite.shutdown(TIMEOUT_MS), "lazy pool shutdown returned true");
            checkEq(0, countLiveThreads(prefix), "0 leaked lazy pool threads");

            expectThrows(IllegalStateException.class, "ensureChunkIoPool after shutdown throws", new Runnable() {
                @Override
                public void run() {
                    suite.ensureChunkIoPool();
                }
            });
            expectThrows(IllegalArgumentException.class, "negative shutdown timeout throws", new Runnable() {
                @Override
                public void run() {
                    suite.shutdown(-1L);
                }
            });
        } finally {
            suite.resetForTest();
        }
    }

    private static void testFormatStatusJsonStrictRfc8259() throws Exception {
        resetGlobals();
        final long[] clock = new long[] {1_000_000L};
        LongSupplier fakeClock = new LongSupplier() {
            @Override
            public long getAsLong() {
                clock[0] += 250_000L;
                return clock[0];
            }
        };
        VesselSuite suite = new VesselSuite(1, TEST_THREAD_PREFIX + "json-", fakeClock);
        try {
            check(suite.initialize(HostAbi.MC_1_21_1, true), "init for JSON test");
            String trickyName = "sub\"quote\\slash\nline";
            suite.registerSubsystem("alpha", new LifecycleListener() {});
            suite.registerSubsystem(trickyName, new LifecycleListener() {});
            check(suite.applyConfig("vessel.profile", "max"), "apply max");
            check(suite.applyConfig("vessel.server_accel", "1"), "apply server_accel");
            check(suite.applyConfig("vessel.benchmark_mode", "0"), "apply benchmark_mode=0");

            byte[] payload = suite.chunkIoPool().submit(0, 0, 0, new Callable<byte[]>() {
                @Override
                public byte[] call() {
                    return new byte[] {10, 20, 30, 40};
                }
            }).get(5L, TimeUnit.SECONDS);
            checkEq(4, payload.length, "chunk payload returned");

            int visSlot = SectionVisBitset.slot(0, 0, 0, 4, 8, 4, 0, 4, 0);
            long[] bits = new long[SectionVisBitset.requiredWords(4, 8, 4)];
            bits[visSlot >>> 6] |= 1L << (visSlot & 63);
            check(suite.cullBridge().sectionVis().publish(0, 0, 0, 0, 4, 8, 4, bits, 0, 7, 2), "publish cull bitset for JSON");
            suite.onFrameBegin(0, 0.5d, 64.5d, 0.5d, 0.0f, 0.0f, 70.0f, 1.5f, 0.05f, 256.0f, 1L);
            check(
                !suite.cullBridge().isEntityVisibleFast(
                    1, 0, 33.2d, 64.2d, 0.2d, 33.8d, 64.8d, 0.8d, VesselCullBridge.CULL_FLAG_NONE, 1L
                ),
                "hidden section entity culled by bitset for JSON"
            );

            VesselPatchHooks.computeFrameSleepNs(false, false, false, false, false, 0.0d);
            VesselPatchHooks.shouldRecomputeLightmap(999L);
            VesselPatchHooks.shouldRecomputeLightmap(999L);

            String raw = suite.formatStatusJson();
            check(raw.indexOf('\u2014') < 0, "status JSON contains no em dashes");
            check(raw.indexOf('\n') < 0 && raw.indexOf('\r') < 0, "status JSON is compact single-line");

            Map<String, Object> root = asObject(StrictJsonParser.parse(raw));
            checkEq(Boolean.TRUE, root.get("initialized"), "json.initialized");
            checkEq(Long.valueOf(HostAbi.MC_1_21_1), root.get("mc_version"), "json.mc_version");
            checkEq(Long.valueOf(2L), root.get("subsystem_count"), "json.subsystem_count");
            checkEq(Long.valueOf(0L), root.get("listener_errors"), "json.listener_errors");

            List<Object> subs = asArray(root.get("subsystems"));
            checkEq(Arrays.<Object>asList("alpha", trickyName), subs, "json.subsystems escaped cleanly");

            Map<String, Object> telemetry = asObject(root.get("telemetry"));
            checkEq("max", telemetry.get("profile"), "json.telemetry.profile");
            checkEq(Boolean.TRUE, telemetry.get("enabled"), "json.telemetry.enabled");
            checkEq(Boolean.FALSE, telemetry.get("benchmark_mode"), "json.telemetry.benchmark_mode");
            checkEq(Boolean.TRUE, telemetry.get("mdi_terrain"), "json.telemetry.mdi_terrain");
            checkEq(Boolean.TRUE, telemetry.get("server_accel"), "json.telemetry.server_accel");
            checkEq(Long.valueOf(1L), telemetry.get("lightmap_skips"), "json.telemetry.lightmap_skips");

            Map<String, Object> chunkIo = asObject(root.get("chunk_io"));
            checkEq(Long.valueOf(1L), chunkIo.get("workers"), "json.chunk_io.workers");
            checkEq(Boolean.FALSE, chunkIo.get("shutdown"), "json.chunk_io.shutdown");
            checkEq(Boolean.FALSE, chunkIo.get("terminated"), "json.chunk_io.terminated");
            checkEq(Long.valueOf(1L), chunkIo.get("submitted"), "json.chunk_io.submitted");
            checkEq(Long.valueOf(1L), chunkIo.get("completed"), "json.chunk_io.completed");
            checkEq(Long.valueOf(4L), chunkIo.get("bytes_read"), "json.chunk_io.bytes_read");

            Map<String, Object> pacer = asObject(root.get("pacer"));
            checkEq(Boolean.FALSE, pacer.get("benchmark_mode"), "json.pacer.benchmark_mode");
            checkEq(Long.valueOf(1L), pacer.get("frames_evaluated"), "json.pacer.frames_evaluated");
            checkEq(Long.valueOf(1L), pacer.get("frames_throttled"), "json.pacer.frames_throttled");
            checkEq(Long.valueOf(1L), pacer.get("lightmap_recomputes"), "json.pacer.lightmap_recomputes");
            checkEq(Long.valueOf(1L), pacer.get("lightmap_skips"), "json.pacer.lightmap_skips");

            Map<String, Object> cull = asObject(root.get("cull"));
            checkEq(Boolean.TRUE, cull.get("enabled"), "json.cull.enabled");
            checkEq(Boolean.FALSE, cull.get("shutdown"), "json.cull.shutdown");
            checkEq(Boolean.FALSE, cull.get("worker_alive"), "json.cull.worker_alive");
            checkEq(Boolean.TRUE, cull.get("has_snapshot"), "json.cull.has_snapshot");
            checkEq(Long.valueOf(7L), cull.get("frame_epoch"), "json.cull.frame_epoch");
            checkEq(Long.valueOf(2L), cull.get("world_edit_gen"), "json.cull.world_edit_gen");
            checkEq(Long.valueOf(0L), cull.get("active_entries"), "json.cull.active_entries");
            checkEq(Long.valueOf(VesselCullBridge.DEFAULT_CACHE_CAPACITY), cull.get("cache_capacity"), "json.cull.cache_capacity");
            check(((Long) cull.get("camera_generation")).longValue() >= 1L, "json.cull.camera_generation>=1");
            checkEq(Long.valueOf(0L), cull.get("queue_drops"), "json.cull.queue_drops");
            checkEq(Long.valueOf(0L), cull.get("errors"), "json.cull.errors");
            checkEq(Long.valueOf(1L), cull.get("fast_queries"), "json.cull.fast_queries");
            checkEq(Long.valueOf(1L), cull.get("section_bitset_culled"), "json.cull.section_bitset_culled");
            checkEq(Long.valueOf(0L), cull.get("dda_culled"), "json.cull.dda_culled");
            checkEq(Long.valueOf(0L), cull.get("dda_visible"), "json.cull.dda_visible");
            checkEq(Long.valueOf(0L), cull.get("cache_hits"), "json.cull.cache_hits");
            checkEq(Long.valueOf(0L), cull.get("cache_misses"), "json.cull.cache_misses");
            checkEq(Long.valueOf(0L), cull.get("exempt_passes"), "json.cull.exempt_passes");
            checkEq(Long.valueOf(0L), cull.get("async_jobs_run"), "json.cull.async_jobs_run");
            checkEq(Long.valueOf(0L), cull.get("rays_cast"), "json.cull.rays_cast");

            Map<String, Object> hudJson = asObject(root.get("hud_cache"));
            checkEq(Boolean.TRUE, hudJson.get("enabled"), "json.hud_cache.enabled");
            checkEq(Boolean.FALSE, hudJson.get("has_cached_frame"), "json.hud_cache.has_cached_frame");
            checkEq(Boolean.FALSE, hudJson.get("target_valid"), "json.hud_cache.target_valid");
            checkEq(Long.valueOf(0L), hudJson.get("hits"), "json.hud_cache.hits");

            Map<String, Object> simIoJson = asObject(root.get("sim_io"));
            checkEq(Long.valueOf(0L), simIoJson.get("cached_tick_sections"), "json.sim_io.cached_tick_sections");
            checkEq(Boolean.FALSE, simIoJson.get("codec_bridge_attached"), "json.sim_io.codec_bridge_attached");
            checkEq(Long.valueOf(0L), simIoJson.get("errors"), "json.sim_io.errors");

            Map<String, Object> leJson = asObject(root.get("light_engine"));
            checkEq(Long.valueOf(0L), leJson.get("block_updates"), "json.light_engine.block_updates");
            checkEq(Long.valueOf(0L), leJson.get("sky_updates"), "json.light_engine.sky_updates");
            checkEq(Long.valueOf(0L), leJson.get("nodes_visited"), "json.light_engine.nodes_visited");
            checkEq(Long.valueOf(0L), leJson.get("sections_touched"), "json.light_engine.sections_touched");
            checkEq(Long.valueOf(0L), leJson.get("skipped_uniform_sections"), "json.light_engine.skipped_uniform_sections");

            Map<String, Object> saJson = asObject(root.get("server_accel"));
            checkEq(Boolean.TRUE, saJson.get("enabled"), "json.server_accel.enabled");
            checkEq(Boolean.FALSE, saJson.get("shutdown"), "json.server_accel.shutdown");
            checkEq(Long.valueOf(0L), saJson.get("hopper_skips"), "json.server_accel.hopper_skips");
            checkEq(Long.valueOf(0L), saJson.get("evictions"), "json.server_accel.evictions");

            Map<String, Object> startup = asObject(root.get("startup"));
            checkEq(Long.valueOf(0L), startup.get("active"), "json.startup.active=0");
            List<Object> phases = asArray(startup.get("phases"));
            checkEq(1, phases.size(), "json.startup.phases count=1");
            Map<String, Object> initPhase = asObject(phases.get(0));
            checkEq(VesselSuite.PHASE_VESSEL_INIT, initPhase.get("name"), "json.startup.phases[0].name");
            checkEq(Long.valueOf(1L), initPhase.get("calls"), "json.startup.phases[0].calls");
            checkEq(Long.valueOf(250_000L), initPhase.get("duration_ns"), "json.startup.phases[0].duration_ns");
        } finally {
            suite.resetForTest();
        }
    }

    private static void testSystemPropertiesAndPreInitRegistration() {
        resetGlobals();
        String prevProfile = System.getProperty("vessel.profile");
        String prevSrv = System.getProperty("vessel.server_accel");
        String prevBench = System.getProperty("vessel.benchmark_mode");
        VesselSuite suite = newTestSuite(1, "props");
        final List<String> initialEvents = new ArrayList<String>();
        try {
            System.setProperty("vessel.profile", "balanced");
            System.setProperty("vessel.server_accel", "true");
            System.setProperty("vessel.benchmark_mode", "true");

            LifecycleListener first = new LifecycleListener() {
                @Override
                public void onConfigChanged(String key, String value, boolean bench, boolean mdi, boolean srv) {
                    initialEvents.add(String.valueOf(key) + "|" + bench + "|" + mdi + "|" + srv);
                }
            };
            LifecycleListener second = new LifecycleListener() {
                @Override
                public void onConfigChanged(String key, String value, boolean bench, boolean mdi, boolean srv) {
                    initialEvents.add("replaced:" + String.valueOf(key) + "|" + bench + "|" + mdi + "|" + srv);
                }
            };
            check(suite.registerSubsystem("early", first) == null, "register returns null when new");
            check(suite.registerSubsystem("early", second) == first, "register returns previous on replace");
            check(suite.hasSubsystem("early"), "hasSubsystem true");
            checkEq(Collections.singletonList("early"), suite.subsystemNames(), "subsystemNames exact");

            final int[] sentinel = new int[] {9, 8};
            VesselPatchHooks.QuadInterner interner = new VesselPatchHooks.QuadInterner() {
                @Override
                public int[] intern(int[] vertices) {
                    return sentinel;
                }
            };
            suite.setQuadInterner(interner);
            check(suite.quadInterner() == interner, "quadInterner stored before init");
            check(VesselPatchHooks.quadInterner() == null, "not bound into VesselPatchHooks before init");

            check(suite.initialize(HostAbi.MC_1_7_10, false), "init reads system properties");
            check(suite.lastAppliedSystemProperties() >= 3, "applied >= 3 system properties");
            checkEq("balanced", VesselConfigBridge.activeProfile(), "balanced profile applied");
            check(VesselConfigBridge.isServerAccelEnabled(), "server_accel applied");
            check(suite.serverAccel() != null && suite.serverAccel().isEnabled(), "serverAccel created from sys prop");
            check(suite.lightEngine() != null && suite.lightEngine().minWorldSectionY() == 0
                && suite.lightEngine().maxWorldSectionY() == 15, "1.7.10 lightEngine created from init");
            check(VesselConfigBridge.isBenchmarkMode(), "benchmark_mode applied");
            check(suite.framePacer().isBenchmarkMode(), "benchmark_mode applied to pacer");
            check(VesselPatchHooks.quadInterner() == interner, "pre-init quadInterner bound on init");
            checkEq(Collections.singletonList("replaced:null|true|false|true"), initialEvents, "pre-registered listener received initial sync");

            check(suite.unregisterSubsystem("early") == second, "unregister returns removed listener");
            check(!suite.hasSubsystem("early"), "hasSubsystem false after unregister");
            check(suite.unregisterSubsystem("missing") == null, "unregister missing returns null");
        } finally {
            restoreProperty("vessel.profile", prevProfile);
            restoreProperty("vessel.server_accel", prevSrv);
            restoreProperty("vessel.benchmark_mode", prevBench);
            suite.resetForTest();
        }
    }

    private static void testSingletonAndConcurrentInitShutdown() throws Exception {
        resetGlobals();
        check(VesselSuite.getInstance() != null, "singleton non-null");
        check(VesselSuite.getInstance() == VesselSuite.getInstance(), "singleton identity");

        String prefix = TEST_THREAD_PREFIX + "conc-";
        final VesselSuite suite = new VesselSuite(2, prefix);
        try {
            int threads = 8;
            final CountDownLatch readyInit = new CountDownLatch(threads);
            final CountDownLatch goInit = new CountDownLatch(1);
            final CountDownLatch doneInit = new CountDownLatch(threads);
            final AtomicInteger initWinners = new AtomicInteger();

            for (int i = 0; i < threads; i++) {
                final int ver = HostAbi.MC_1_21_1 + i;
                Thread t = new Thread(new Runnable() {
                    @Override
                    public void run() {
                        readyInit.countDown();
                        try {
                            goInit.await(5L, TimeUnit.SECONDS);
                            if (suite.initialize(ver, true)) {
                                initWinners.incrementAndGet();
                            }
                        } catch (InterruptedException ex) {
                            Thread.currentThread().interrupt();
                        } finally {
                            doneInit.countDown();
                        }
                    }
                }, "vessel-suite-race-init-" + i);
                t.start();
            }
            check(readyInit.await(5L, TimeUnit.SECONDS), "init racers ready");
            goInit.countDown();
            check(doneInit.await(5L, TimeUnit.SECONDS), "init racers finished");
            checkEq(1, initWinners.get(), "exactly one thread won initialize race");
            checkEq(2, countLiveThreads(prefix), "exactly 2 pool workers alive after concurrent init");

            final CountDownLatch readyShut = new CountDownLatch(threads);
            final CountDownLatch goShut = new CountDownLatch(1);
            final CountDownLatch doneShut = new CountDownLatch(threads);
            final AtomicInteger shutTrue = new AtomicInteger();

            for (int i = 0; i < threads; i++) {
                Thread t = new Thread(new Runnable() {
                    @Override
                    public void run() {
                        readyShut.countDown();
                        try {
                            goShut.await(5L, TimeUnit.SECONDS);
                            if (suite.shutdown(TIMEOUT_MS)) {
                                shutTrue.incrementAndGet();
                            }
                        } catch (InterruptedException ex) {
                            Thread.currentThread().interrupt();
                        } finally {
                            doneShut.countDown();
                        }
                    }
                }, "vessel-suite-race-shut-" + i);
                t.start();
            }
            check(readyShut.await(5L, TimeUnit.SECONDS), "shutdown racers ready");
            goShut.countDown();
            check(doneShut.await(5L, TimeUnit.SECONDS), "shutdown racers finished");
            checkEq(threads, shutTrue.get(), "all shutdown racers returned true");
            check(!suite.isInitialized(), "suite shut down after concurrent race");
            checkEq(0, countLiveThreads(prefix), "0 leaked pool workers after concurrent shutdown");
        } finally {
            suite.resetForTest();
        }
    }

    private static void testReinitializeAfterShutdown() {
        resetGlobals();
        String prefix = TEST_THREAD_PREFIX + "reinit-";
        VesselSuite suite = new VesselSuite(1, prefix);
        try {
            check(suite.initialize(HostAbi.MC_1_7_10, true), "first init 1.7.10");
            VesselDynamicFramePacer p1 = suite.framePacer();
            VesselCullBridge c1 = suite.cullBridge();
            checkEq(1, countLiveThreads(prefix), "1 worker alive (run 1)");
            check(suite.shutdown(TIMEOUT_MS), "first shutdown");
            check(c1.isShutdown(), "first cullBridge shut down");
            checkEq(0, countLiveThreads(prefix), "0 workers alive after run 1");
            checkEq(0, countLiveThreads(VesselCullBridge.WORKER_THREAD_PREFIX), "0 cull workers after run 1");

            check(suite.initialize(HostAbi.MC_26_1_2, true), "second init 26.1.2");
            checkEq(HostAbi.MC_26_1_2, suite.mcVersion(), "mcVersion updated on re-init");
            check(suite.framePacer() != p1, "fresh pacer created on re-init");
            check(suite.cullBridge() != null && suite.cullBridge() != c1, "fresh cullBridge created on re-init");
            check(!suite.cullBridge().isShutdown(), "fresh cullBridge not shut down");
            checkEq(1, countLiveThreads(prefix), "1 worker alive (run 2)");
            suite.close();
            check(!suite.isInitialized(), "closed via AutoCloseable");
            checkEq(0, countLiveThreads(prefix), "0 workers alive after close");
            checkEq(0, countLiveThreads(VesselCullBridge.WORKER_THREAD_PREFIX), "0 cull workers after close");
        } finally {
            suite.resetForTest();
        }
    }

    private static void testClosingStateBlocksConcurrentInitializeUntilDone() throws Exception {
        resetGlobals();
        final String prefix = TEST_THREAD_PREFIX + "closing-";
        final VesselSuite suite = new VesselSuite(1, prefix);
        final CountDownLatch enteredShutdown = new CountDownLatch(1);
        final CountDownLatch releaseShutdown = new CountDownLatch(1);
        final AtomicBoolean reentrantInitRejected = new AtomicBoolean(false);
        final AtomicBoolean reentrantShutReturnedTrue = new AtomicBoolean(false);
        final AtomicBoolean shutResult = new AtomicBoolean(false);
        final AtomicBoolean initResult = new AtomicBoolean(false);
        final AtomicBoolean initFinished = new AtomicBoolean(false);
        final AtomicReference<Throwable> initError = new AtomicReference<Throwable>();
        try {
            check(suite.initialize(HostAbi.MC_1_21_1, false), "initial init ok");
            final VesselPatchHooks.FramePacer pacer1 = VesselPatchHooks.framePacer();
            final VesselRuntime.RenderGateAdapter gate1 = suite.renderGateAdapter();
            final VesselMemoryInterner mem1 = suite.memoryInterner();
            final AtomicBoolean gateClearedWhileClosing = new AtomicBoolean(false);
            final AtomicBoolean lazyGettersNullWhileClosing = new AtomicBoolean(false);
            check(pacer1 != null, "pacer1 registered");
            check(gate1 != null, "gate1 registered");
            check(mem1 != null, "mem1 created");
            suite.setEntityAabbReader(new EntityAabbReader() {
                @Override
                public boolean readEntityAabb(Object entity, double[] outMinMax6) {
                    outMinMax6[0] = 7.5d;
                    outMinMax6[1] = 71.0d;
                    outMinMax6[2] = -40.0d;
                    outMinMax6[3] = 8.5d;
                    outMinMax6[4] = 73.0d;
                    outMinMax6[5] = -39.0d;
                    return true;
                }
            });
            check(suite.applyConfig(VesselConfigBridge.KEY_PROFILE, VesselConfigBridge.PROFILE_BALANCED), "apply balanced for closing test");
            suite.onFrameBegin(0, 8.0d, 72.0d, 8.0d, 0.0f, 0.0f, 70.0f, 1.5f, 0.05f, 256.0f, 1L);
            check(VesselRuntime.shouldSkipEntityRender("behind", 8.0d, 72.0d, 8.0d), "render gate active before shutdown");

            suite.registerSubsystem("gate", new LifecycleListener() {
                @Override
                public void onShutdown() {
                    gateClearedWhileClosing.set(
                        suite.renderGateAdapter() == null
                            && !VesselRuntime.shouldSkipEntityRender("behind", 8.0d, 72.0d, 8.0d)
                    );
                    lazyGettersNullWhileClosing.set(
                        suite.chunkRenderDriver() == null
                            && suite.immediateBatcher() == null
                            && suite.memoryInterner() == null
                    );
                    enteredShutdown.countDown();
                    // Reentrant initialize on the closing thread must fail fast instead of deadlocking.
                    try {
                        suite.initialize(HostAbi.MC_26_1_2, false);
                    } catch (IllegalStateException expected) {
                        reentrantInitRejected.set(true);
                    }
                    // Reentrant shutdown on the closing thread must return immediately without deadlocking.
                    reentrantShutReturnedTrue.set(suite.shutdown(TIMEOUT_MS));
                    try {
                        releaseShutdown.await(5L, TimeUnit.SECONDS);
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                    }
                }
            });

            Thread shutThread = new Thread(new Runnable() {
                @Override
                public void run() {
                    shutResult.set(suite.shutdown(TIMEOUT_MS));
                }
            }, "vessel-suite-closing-shut");
            shutThread.start();
            check(enteredShutdown.await(3L, TimeUnit.SECONDS), "shutdown entered onShutdown callback");
            check(!suite.isInitialized(), "isInitialized is false while closing");
            check(!suite.shutdown(0L), "concurrent shutdown(0) returns false while closing");

            Thread initThread = new Thread(new Runnable() {
                @Override
                public void run() {
                    try {
                        initResult.set(suite.initialize(HostAbi.MC_26_1_2, false));
                    } catch (Throwable t) {
                        initError.set(t);
                    } finally {
                        initFinished.set(true);
                    }
                }
            }, "vessel-suite-closing-init");
            initThread.start();

            long waitDeadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(2L);
            while (initThread.getState() != Thread.State.WAITING && System.nanoTime() < waitDeadline) {
                Thread.yield();
            }
            check(initThread.getState() == Thread.State.WAITING, "concurrent initialize waits in CLOSING state");
            check(!initFinished.get(), "concurrent initialize did not finish during shutdown");
            check(VesselPatchHooks.framePacer() == pacer1, "concurrent initialize did not register hooks mid-shutdown");

            releaseShutdown.countDown();
            shutThread.join(3_000L);
            initThread.join(3_000L);
            check(!shutThread.isAlive(), "shutdown thread exited");
            check(!initThread.isAlive(), "initialize thread exited");
            check(initError.get() == null, "initialize threw no error: " + initError.get());
            check(reentrantInitRejected.get(), "reentrant initialize threw IllegalStateException");
            check(reentrantShutReturnedTrue.get(), "reentrant shutdown returned true");
            check(shutResult.get(), "shutdown returned true");
            check(initResult.get(), "concurrent initialize returned true after shutdown completed");
            check(suite.isInitialized(), "suite initialized after concurrent initialize completed");
            checkEq(HostAbi.MC_26_1_2, suite.mcVersion(), "mcVersion updated to 26.1.2");
            VesselPatchHooks.FramePacer pacer2 = VesselPatchHooks.framePacer();
            VesselRuntime.RenderGateAdapter gate2 = suite.renderGateAdapter();
            VesselMemoryInterner mem2 = suite.memoryInterner();
            check(gateClearedWhileClosing.get(), "render gate cleared inside STATE_CLOSING before listeners");
            check(lazyGettersNullWhileClosing.get(), "lazy getters return null inside STATE_CLOSING");
            check(mem1.isShutdown(), "mem1 shut down before re-init completed");
            check(pacer2 != null && pacer2 != pacer1, "fresh framePacer survived old shutdown completion");
            check(gate2 != null && gate2 != gate1, "fresh renderGateAdapter survived old shutdown completion");
            check(mem2 != null && mem2 != mem1 && !mem2.isShutdown(), "fresh memoryInterner survived old shutdown completion");
            suite.setEntityAabbReader(new EntityAabbReader() {
                @Override
                public boolean readEntityAabb(Object entity, double[] outMinMax6) {
                    outMinMax6[0] = 7.5d;
                    outMinMax6[1] = 71.0d;
                    outMinMax6[2] = -40.0d;
                    outMinMax6[3] = 8.5d;
                    outMinMax6[4] = 73.0d;
                    outMinMax6[5] = -39.0d;
                    return true;
                }
            });
            check(suite.applyConfig(VesselConfigBridge.KEY_PROFILE, VesselConfigBridge.PROFILE_BALANCED), "apply balanced after re-init");
            suite.onFrameBegin(0, 8.0d, 72.0d, 8.0d, 0.0f, 0.0f, 70.0f, 1.5f, 0.05f, 256.0f, 2L);
            check(VesselRuntime.shouldSkipEntityRender("behind", 8.0d, 72.0d, 8.0d), "fresh render gate active in VesselRuntime");
            check(suite.shutdown(TIMEOUT_MS), "final shutdown ok");
        } finally {
            releaseShutdown.countDown();
            suite.resetForTest();
        }
    }

    private static void testVirtualMachineErrorPropagatesAndClosesPool() throws Exception {
        resetGlobals();
        String prefix = TEST_THREAD_PREFIX + "vme-";
        final VesselSuite suite = new VesselSuite(1, prefix);
        try {
            StubTerrainGl terrainGl = new StubTerrainGl();
            suite.setTerrainGl(terrainGl);
            check(suite.initialize(HostAbi.MC_1_21_1, true), "init for VME test");
            VesselChunkRenderDriver driver = suite.chunkRenderDriver();
            uploadSingleQuadSection(driver, 0, 0, 0, 0, 1L);
            VesselMemoryInterner mem = suite.memoryInterner();
            VesselImmediateBatcher batcher = suite.immediateBatcher();
            suite.setEntityAabbReader(new EntityAabbReader() {
                @Override
                public boolean readEntityAabb(Object entity, double[] outMinMax6) {
                    outMinMax6[0] = 7.5d;
                    outMinMax6[1] = 71.0d;
                    outMinMax6[2] = -40.0d;
                    outMinMax6[3] = 8.5d;
                    outMinMax6[4] = 73.0d;
                    outMinMax6[5] = -39.0d;
                    return true;
                }
            });
            VesselCullBridge cull = suite.cullBridge();
            cull.setOpacityLookup(new ChunkOpacityLookup() {
                @Override
                public int isOpaque(int bx, int by, int bz) {
                    return bx == 10 ? VesselCullBridge.OPACITY_OPAQUE : VesselCullBridge.OPACITY_TRANSPARENT;
                }
            });
            suite.onFrameBegin(0, 0.5d, 64.5d, 0.5d, -90.0f, 0.0f, 70.0f, 1.5f, 0.05f, 256.0f, 1L);
            cull.isEntityVisibleFast(1, 0, 33.2d, 64.2d, 0.2d, 33.8d, 64.8d, 0.8d, VesselCullBridge.CULL_FLAG_NONE, 1L);
            check(cull.awaitDrain(TIMEOUT_MS), "cull worker drained before VME");
            check(cull.isWorkerAlive(), "cull worker alive before VME");
            suite.registerSubsystem("oom", new LifecycleListener() {
                @Override
                public void onShutdown() {
                    throw new StackOverflowError("synthetic-vme");
                }
            });
            expectThrows(StackOverflowError.class, "VirtualMachineError propagates from shutdown", new Runnable() {
                @Override
                public void run() {
                    suite.shutdown(TIMEOUT_MS);
                }
            });
            check(!suite.isInitialized(), "suite marked uninitialized despite VME");
            check(cull.isShutdown(), "cullBridge shut down on VME");
            check(!cull.isWorkerAlive(), "cull worker stopped on VME");
            check(terrainGl.buffers.isEmpty() && terrainGl.vaos.isEmpty() && terrainGl.programs.isEmpty(), "terrain driver GL handles released on VME");
            check(mem.isShutdown(), "memoryInterner shut down on VME");
            check(batcher.isDestroyed(), "immediateBatcher destroyed on VME");
            check(suite.renderGateAdapter() == null, "renderGateAdapter cleared on VME");
            VesselPatchHooks.setEnabled(true);
            VesselPatchHooks.beginFrame(0, 8.0d, 72.0d, 8.0d, 0.0f, 0.0f, 70.0f, 1.5f, 0.05f, 256.0f, 2L);
            check(!VesselRuntime.shouldSkipEntityRender("behind", 8.0d, 72.0d, 8.0d), "VesselRuntime render gate cleared on VME");
            checkEq(0, countLiveThreads(prefix), "pool still shut down on VME");
            checkEq(0, countLiveThreads(VesselCullBridge.WORKER_THREAD_PREFIX), "0 cull workers leaked on VME");
        } finally {
            suite.resetForTest();
        }
    }

    public static final class SyntheticQuad {
        public int[] vertices;

        SyntheticQuad(int[] vertices) {
            this.vertices = vertices;
        }
    }

    private static void testCullBridgeLifecycleSyncAndShutdown() throws Exception {
        resetGlobals();
        final VesselSuite suite = newTestSuite(1, "cull");
        try {
            check(suite.initialize(HostAbi.MC_1_21_1, false), "init for cull test");
            check(suite.applyConfig(VesselConfigBridge.KEY_PROFILE, VesselConfigBridge.PROFILE_MAX), "enable max");
            final VesselCullBridge cull = suite.cullBridge();
            check(cull != null, "cullBridge initialized");
            checkEq(0, countLiveThreads(VesselCullBridge.WORKER_THREAD_PREFIX), "no cull worker yet");

            // External VesselPatchHooks grid must not be cleared when cullBridge has no snapshot.
            VesselPatchHooks.setVisibleSectionGrid(0, 0, 0, 2, 2, 2, new long[] {0xFFL});
            suite.onFrameBegin(0, 0.5d, 64.5d, 0.5d, -90.0f, 0.0f, 70.0f, 1.5f, 0.05f, 256.0f, 1L);
            check(VesselPatchHooks.hasVisibleSectionGrid(), "external grid preserved when cull snapshot empty");
            VesselPatchHooks.clearVisibleSectionGrid();

            // Pre-frame publish syncs to VesselPatchHooks on onFrameBegin.
            int visA = SectionVisBitset.slot(0, 0, 0, 4, 8, 4, 0, 4, 0);
            int secX = SectionVisBitset.slot(0, 0, 0, 4, 8, 4, 2, 4, 0);
            int secZ = SectionVisBitset.slot(0, 0, 0, 4, 8, 4, 0, 4, 2);
            long[] bits1 = new long[SectionVisBitset.requiredWords(4, 8, 4)];
            bits1[visA >>> 6] |= 1L << (visA & 63);
            check(cull.sectionVis().publish(0, 0, 0, 0, 4, 8, 4, bits1), "unversioned publish 1");
            suite.onFrameBegin(0, 0.5d, 64.5d, 0.5d, -90.0f, 0.0f, 70.0f, 1.5f, 0.05f, 256.0f, 2L);
            check(VesselPatchHooks.hasVisibleSectionGrid(), "onFrameBegin synced bitset to VesselPatchHooks");
            check(!VesselPatchHooks.shouldRenderSection(2, 4, 0), "hidden section (2,4,0) culled via VesselPatchHooks");

            // Consecutive unversioned publish updates VesselPatchHooks (no stale grid).
            long[] bits2 = new long[SectionVisBitset.requiredWords(4, 8, 4)];
            bits2[visA >>> 6] |= 1L << (visA & 63);
            bits2[secX >>> 6] |= 1L << (secX & 63);
            check(cull.sectionVis().publish(0, 0, 0, 0, 4, 8, 4, bits2), "unversioned publish 2");
            suite.onFrameBegin(0, 0.5d, 64.5d, 0.5d, -90.0f, 0.0f, 70.0f, 1.5f, 0.05f, 256.0f, 3L);
            check(VesselPatchHooks.shouldRenderSection(2, 4, 0), "updated unversioned bitset made (2,4,0) visible");

            // Clearing snapshot clears VesselPatchHooks on next onFrameBegin.
            cull.sectionVis().clear();
            suite.onFrameBegin(0, 0.5d, 64.5d, 0.5d, -90.0f, 0.0f, 70.0f, 1.5f, 0.05f, 256.0f, 4L);
            check(!VesselPatchHooks.hasVisibleSectionGrid(), "cleared bitset cleared VesselPatchHooks grid");

            // Listener publishing inside onFrameBegin also gets synced before onFrameBegin returns.
            final long[] listenerBits = new long[SectionVisBitset.requiredWords(4, 8, 4)];
            listenerBits[visA >>> 6] |= 1L << (visA & 63);
            listenerBits[secZ >>> 6] |= 1L << (secZ & 63);
            suite.registerSubsystem("vis-pub", new LifecycleListener() {
                @Override
                public void onFrameBegin(
                    int dim, double camX, double camY, double camZ,
                    float yawDeg, float pitchDeg, float fovDeg, float aspect,
                    float near, float far, long frameIndex
                ) {
                    if (frameIndex == 5L) {
                        cull.sectionVis().publish(dim, 0, 0, 0, 4, 8, 4, listenerBits, 0, 42, 7);
                    }
                }
            });
            suite.onFrameBegin(0, 0.5d, 64.5d, 0.5d, -90.0f, 0.0f, 70.0f, 1.5f, 0.05f, 256.0f, 5L);
            check(VesselPatchHooks.hasVisibleSectionGrid(), "listener-published bitset synced");
            check(!VesselPatchHooks.shouldRenderSection(2, 4, 0), "listener-published bitset hides (2,4,0)");
            suite.unregisterSubsystem("vis-pub");

            // Dimension change without onWorldUnload clears stale previous-dim snapshot and hooks grid.
            suite.onFrameBegin(1, 0.5d, 64.5d, 0.5d, -90.0f, 0.0f, 70.0f, 1.5f, 0.05f, 256.0f, 6L);
            check(!cull.sectionVis().hasSnapshot(), "dim change dropped stale dim 0 snapshot");
            check(!VesselPatchHooks.hasVisibleSectionGrid(), "dim change cleared VesselPatchHooks grid");

            // Pre-published target-dim snapshot survives dim change and syncs cleanly.
            check(cull.sectionVis().publish(2, 0, 0, 0, 4, 8, 4, bits1, 0, 42, 7), "publish dim 2 snapshot");
            suite.onFrameBegin(2, 0.5d, 64.5d, 0.5d, -90.0f, 0.0f, 70.0f, 1.5f, 0.05f, 256.0f, 7L);
            check(cull.sectionVis().hasSnapshot(), "dim 2 snapshot preserved across dim change");
            check(VesselPatchHooks.hasVisibleSectionGrid(), "dim 2 snapshot synced across dim change");
            check(!VesselPatchHooks.shouldRenderSection(2, 4, 0), "dim 2 snapshot hides (2,4,0)");

            // Async 9-ray DDA cache + dirty/unload/reload/shutdown forwarding.
            cull.setOpacityLookup(new ChunkOpacityLookup() {
                @Override
                public int isOpaque(int bx, int by, int bz) {
                    if (bx == 10 || bz == 10) {
                        return VesselCullBridge.OPACITY_OPAQUE;
                    }
                    return VesselCullBridge.OPACITY_TRANSPARENT;
                }
            });
            suite.onWorldUnload(2);
            check(!cull.sectionVis().hasSnapshot(), "onWorldUnload cleared dim 2 snapshot");
            check(!VesselPatchHooks.hasVisibleSectionGrid(), "onWorldUnload cleared VesselPatchHooks grid");

            int genBefore = cull.cache().cameraGeneration();
            suite.onFrameBegin(0, 0.5d, 64.5d, 0.5d, -90.0f, 0.0f, 70.0f, 1.5f, 0.05f, 256.0f, 8L);
            check(cull.cache().cameraGeneration() != genBefore, "onFrameBegin updated cull camera generation");

            check(cull.isEntityVisibleFast(101, 0, 33.2d, 64.2d, 0.2d, 33.8d, 64.8d, 0.8d, 0, 10L), "entity A miss fails open");
            check(cull.isEntityVisibleFast(102, 0, 0.2d, 64.2d, 33.2d, 0.8d, 64.8d, 33.8d, 0, 10L), "entity B miss fails open");
            check(cull.awaitDrain(TIMEOUT_MS), "async DDA drained");
            check(cull.isWorkerAlive(), "cull worker started after DDA enqueue");
            checkEq(1, countLiveThreads(VesselCullBridge.WORKER_THREAD_PREFIX), "1 cull worker thread alive");
            checkEq(2, cull.cache().activeEntries(), "both entities cached");
            check(!cull.isEntityVisibleFast(101, 0, 33.2d, 64.2d, 0.2d, 33.8d, 64.8d, 0.8d, 0, 10L), "entity A culled on cache hit");
            check(!cull.isEntityVisibleFast(102, 0, 0.2d, 64.2d, 33.2d, 0.8d, 64.8d, 33.8d, 0, 10L), "entity B culled on cache hit");

            // Check JSON reflects live async DDA activity.
            Map<String, Object> liveJson = asObject(asObject(StrictJsonParser.parse(suite.formatStatusJson())).get("cull"));
            checkEq(Boolean.TRUE, liveJson.get("worker_alive"), "live json worker_alive=true");
            checkEq(Long.valueOf(2L), liveJson.get("active_entries"), "live json active_entries=2");
            check(((Long) liveJson.get("dda_culled")).longValue() >= 2L, "live json dda_culled>=2");
            check(((Long) liveJson.get("cache_hits")).longValue() >= 2L, "live json cache_hits>=2");
            check(((Long) liveJson.get("async_jobs_run")).longValue() >= 2L, "live json async_jobs_run>=2");
            check(((Long) liveJson.get("rays_cast")).longValue() >= 2L, "live json rays_cast>=2");

            // onSectionDirty invalidates only entity A (section (2,4,0)).
            suite.onSectionDirty(0, 2, 4, 0);
            checkEq(1, cull.cache().activeEntries(), "onSectionDirty evicted entity A only");
            check(cull.isEntityVisibleFast(101, 0, 33.2d, 64.2d, 0.2d, 33.8d, 64.8d, 0.8d, 0, 11L), "entity A re-missed after dirty");
            check(!cull.isEntityVisibleFast(102, 0, 0.2d, 64.2d, 33.2d, 0.8d, 64.8d, 33.8d, 0, 11L), "entity B still cached after A dirty");
            check(cull.awaitDrain(TIMEOUT_MS), "async DDA drained after dirty");
            checkEq(2, cull.cache().activeEntries(), "entity A re-cached");

            // onChunkUnload invalidates entity A (chunk (2,0)).
            suite.onChunkUnload(0, 2, 0);
            checkEq(1, cull.cache().activeEntries(), "onChunkUnload evicted entity A");

            // onWorldUnload clears remaining dim 0 cache entries and snapshot.
            check(cull.sectionVis().publish(0, 0, 0, 0, 4, 8, 4, bits1, 0, 50, 1), "publish dim 0 before unload");
            suite.onWorldUnload(0);
            checkEq(0, cull.cache().activeEntries(), "onWorldUnload evicted dim 0 DDA cache");
            check(!cull.sectionVis().hasSnapshot(), "onWorldUnload cleared dim 0 snapshot");

            // onResourceReload clears snapshot and DDA cache.
            suite.onFrameBegin(0, 0.5d, 64.5d, 0.5d, -90.0f, 0.0f, 70.0f, 1.5f, 0.05f, 256.0f, 9L);
            cull.isEntityVisibleFast(103, 0, 33.2d, 64.2d, 0.2d, 33.8d, 64.8d, 0.8d, 0, 12L);
            check(cull.awaitDrain(TIMEOUT_MS), "async DDA drained before reload");
            check(cull.sectionVis().publish(0, 0, 0, 0, 4, 8, 4, bits1, 0, 51, 1), "publish before reload");
            suite.onResourceReload();
            checkEq(0, cull.cache().activeEntries(), "onResourceReload cleared DDA cache");
            check(!cull.sectionVis().hasSnapshot(), "onResourceReload cleared snapshot");
            check(!VesselPatchHooks.hasVisibleSectionGrid(), "onResourceReload cleared VesselPatchHooks grid");

            // Shutdown terminates worker cleanly.
            check(suite.shutdown(TIMEOUT_MS), "shutdown returned true");
            check(cull.isShutdown(), "cullBridge marked shutdown");
            check(!cull.isWorkerAlive(), "cull worker stopped on shutdown");
            checkEq(0, countLiveThreads(VesselCullBridge.WORKER_THREAD_PREFIX), "0 leaked cull workers");
            check(suite.cullBridge() == null, "cullBridge getter null after shutdown");
            checkEq(0L, suite.errorCount(), "0 errors during cull lifecycle");
        } finally {
            suite.resetForTest();
        }
    }

    private static final class StubHudGl implements HudGl {
        private int nextId = 1;
        int liveFbos;
        int liveTextures;
        int releases;

        @Override public int genFramebuffer() { liveFbos++; return nextId++; }
        @Override public void deleteFramebuffer(int framebuffer) { if (framebuffer > 0) liveFbos--; }
        @Override public void bindFramebuffer(int target, int framebuffer) {}
        @Override public int genTexture() { liveTextures++; return nextId++; }
        @Override public void deleteTexture(int texture) { if (texture > 0) liveTextures--; }
        @Override public void bindTexture(int target, int texture) {}
        @Override public void texImage2D(int t, int l, int i, int w, int h, int b, int f, int ty, ByteBuffer d) {}
        @Override public void texParameteri(int target, int pname, int param) {}
        @Override public void framebufferTexture2D(int target, int att, int tt, int tex, int level) {}
        @Override public int checkFramebufferStatus(int target) { return VesselHudCacheBridge.GL_FRAMEBUFFER_COMPLETE; }
        @Override public int getInteger(int pname) { return 0; }
        @Override public void getIntegerv(int pname, int[] out) { Arrays.fill(out, 0); }
        @Override public void getFloatv(int pname, float[] out) { Arrays.fill(out, 0.0f); }
        @Override public void viewport(int x, int y, int width, int height) {}
        @Override public void clearColor(float r, float g, float b, float a) {}
        @Override public void clear(int mask) {}
        @Override public boolean isEnabled(int cap) { return false; }
        @Override public void enable(int cap) {}
        @Override public void disable(int cap) {}
        @Override public void blendFuncSeparate(int sr, int dr, int sa, int da) {}
        @Override public void activeTexture(int texture) {}
        @Override public void blitOrCompositeQuad(int tex, int w, int h, int sf, int df) {}
        @Override public void releaseResources() { releases++; }
    }

    private static void testHudCacheAndSimIoLifecycle() {
        resetGlobals();
        VesselSuite suite = newTestSuite(1, "hudsim");
        try {
            StubHudGl gl = new StubHudGl();
            suite.setHudGl(gl);
            check(suite.hudGl() == gl, "hudGl stored before init");
            check(suite.initialize(HostAbi.MC_1_21_1, false), "init for hud/simio test");

            VesselHudCacheBridge hud = suite.hudCacheBridge();
            check(hud != null, "hudCacheBridge created");
            HudStateKey key = new HudStateKey().setSize(320, 200);
            final AtomicInteger draws = new AtomicInteger();
            Outcome o1 = hud.executeHud(key, gl, new Runnable() {
                @Override
                public void run() {
                    draws.incrementAndGet();
                }
            });
            check(o1.isCacheMiss(), "first HUD frame is cache miss");
            checkEq(1, draws.get(), "first HUD frame drew once");
            checkEq(1, gl.liveFbos, "1 FBO allocated");
            checkEq(1, gl.liveTextures, "1 texture allocated");

            Outcome o2 = hud.executeHud(key, gl, new Runnable() {
                @Override
                public void run() {
                    draws.incrementAndGet();
                }
            });
            check(o2.isCacheHit(), "second identical HUD frame is cache hit");
            checkEq(1, draws.get(), "cache hit skipped redraw");

            // World unload invalidates HUD cache while retaining GL handles for reuse.
            suite.onWorldUnload(0);
            check(hud.isDirty(), "onWorldUnload invalidated hud cache");
            check(!hud.hasCachedFrame(), "onWorldUnload cleared cached HUD flag");
            checkEq(1, gl.liveFbos, "onWorldUnload retained FBO for reuse");

            hud.executeHud(key, gl, new Runnable() {
                @Override
                public void run() {
                    draws.incrementAndGet();
                }
            });
            check(hud.hasCachedFrame(), "HUD re-cached");

            // Resource reload invalidates HUD cache.
            suite.onResourceReload();
            check(hud.isDirty(), "onResourceReload invalidated hud cache");

            // VesselSimIoBridge tick skipper receives section-dirty, chunk-unload, and world-unload.
            VesselSimIoBridge.ChunkTickSkipper skipper = suite.chunkTickSkipper();
            check(skipper != null, "chunkTickSkipper available");
            check(suite.poiAdapter() != null, "poiAdapter available");
            skipper.recordSectionTickableCount(0, 1, 2, 3, 0);
            skipper.recordSectionTickableCount(0, 4, 0, 5, 0);
            skipper.recordSectionTickableCount(1, 0, 0, 0, 0);
            checkEq(3, skipper.cachedSectionCount(), "3 tick sections recorded");

            suite.onSectionDirty(0, 1, 2, 3);
            checkEq(VesselSimIoBridge.ChunkTickSkipper.UNKNOWN_COUNT, skipper.getCachedTickableCount(0, 1, 2, 3), "onSectionDirty evicted sim_io section");
            checkEq(2, skipper.cachedSectionCount(), "2 tick sections remain");

            suite.onChunkUnload(0, 4, 5);
            checkEq(VesselSimIoBridge.ChunkTickSkipper.UNKNOWN_COUNT, skipper.getCachedTickableCount(0, 4, 0, 5), "onChunkUnload evicted sim_io chunk");
            checkEq(1, skipper.cachedSectionCount(), "1 tick section remains");

            suite.onWorldUnload(1);
            checkEq(0, skipper.cachedSectionCount(), "onWorldUnload evicted dim 1 sim_io section");

            skipper.recordSectionTickableCount(2, 0, 0, 0, 5);
            Map<String, Object> root = asObject(StrictJsonParser.parse(suite.formatStatusJson()));
            Map<String, Object> hudJson = asObject(root.get("hud_cache"));
            checkEq(Boolean.TRUE, hudJson.get("target_valid"), "hud_cache target_valid=true");
            checkEq(Long.valueOf(320L), hudJson.get("target_width"), "hud_cache target_width=320");
            checkEq(Long.valueOf(1L), hudJson.get("hits"), "hud_cache hits=1");
            checkEq(Long.valueOf(2L), hudJson.get("misses"), "hud_cache misses=2");
            Map<String, Object> simJson = asObject(root.get("sim_io"));
            checkEq(Long.valueOf(1L), simJson.get("cached_tick_sections"), "sim_io cached_tick_sections=1");

            // Shutdown destroys HUD GL handles and shuts down VesselSimIoBridge.
            check(suite.shutdown(TIMEOUT_MS), "shutdown returned true");
            check(suite.hudCacheBridge() == null, "hudCacheBridge cleared on shutdown");
            check(suite.hudGl() == null, "hudGl cleared on shutdown");
            check(suite.chunkTickSkipper() == null, "chunkTickSkipper null after shutdown");
            checkEq(0, gl.liveFbos, "0 leaked FBOs after shutdown");
            checkEq(0, gl.liveTextures, "0 leaked textures after shutdown");
            checkEq(1, gl.releases, "HudGl.releaseResources called once on shutdown");
            check(!hud.target().isValid(), "hud target invalid after shutdown");
            checkEq(0, VesselSimIoBridge.chunkTickSkipper().cachedSectionCount(), "sim_io tick cache cleared on shutdown");
            checkEq(0L, suite.errorCount(), "0 errors during hud/simio lifecycle");
        } finally {
            suite.resetForTest();
        }
    }

    private static void testVesselRuntimeLifecycleForwarding() {
        resetGlobals();
        VesselSuite suite = newTestSuite(1, "vrt");
        try {
            // Pre-init calls are no-ops and do not alter active VesselRuntime pools.
            VesselRuntime.beginReload();
            int[] rawVerts = new int[32];
            rawVerts[0] = 0x12345678;
            SyntheticQuad quad = new SyntheticQuad(rawVerts);
            VesselRuntime.internBakedQuad(quad);
            VesselRuntime.dedupQuad(new int[] {1, 2, 3, 4});
            int epochPreInit = VesselRuntime.currentRendererEpoch();
            suite.onWorldUnload(0);
            suite.onResourceReload();
            suite.shutdown(TIMEOUT_MS);
            check(VesselRuntime.isReloadActive(), "pre-init no-ops preserve VesselRuntime reload window");
            check(VesselRuntime.retainedVertexCount() >= 1L, "pre-init no-ops preserve vertex pool");
            checkEq(Integer.valueOf(epochPreInit), Integer.valueOf(VesselRuntime.currentRendererEpoch()), "pre-init no-ops preserve renderer epoch");

            check(suite.initialize(HostAbi.MC_1_21_1, false), "init for VesselRuntime forwarding");

            // onWorldUnload clears weak vertex pool while keeping active reload quad pool.
            suite.onWorldUnload(0);
            checkEq(Long.valueOf(0L), Long.valueOf(VesselRuntime.retainedVertexCount()), "onWorldUnload cleared VesselRuntime vertex pool");
            check(VesselRuntime.isReloadActive(), "onWorldUnload preserved active VesselRuntime reload window");
            checkEq(Long.valueOf(1L), Long.valueOf(VesselRuntime.retainedQuadCount()), "onWorldUnload preserved quad pool");

            // onResourceReload closes reload pools and bumps renderer epoch.
            int epochBeforeReload = VesselRuntime.currentRendererEpoch();
            int expectedReloadEpoch = epochBeforeReload == -1 ? 1 : epochBeforeReload + 1;
            suite.onResourceReload();
            check(!VesselRuntime.isReloadActive(), "onResourceReload closed VesselRuntime reload window");
            check(!VesselRuntime.hasRetainedPools(), "onResourceReload released all VesselRuntime pools");
            checkEq(Long.valueOf(0L), Long.valueOf(VesselRuntime.retainedEntryCount()), "onResourceReload retainedEntryCount=0");
            checkEq(Integer.valueOf(expectedReloadEpoch), Integer.valueOf(VesselRuntime.currentRendererEpoch()), "onResourceReload bumped renderer epoch");

            // shutdown closes reload pools, clears pending DFU optimize types, and bumps epoch.
            VesselRuntime.beginReload();
            VesselRuntime.dedupQuad(new int[] {5, 6, 7, 8});
            VesselRuntime.deferDataFixerOptimize(Collections.singleton("vessel_suite_test_type"));
            check(!VesselRuntime.pendingOptimizeTypes().isEmpty(), "pendingOptimizeTypes populated");
            int epochBeforeShutdown = VesselRuntime.currentRendererEpoch();
            int expectedShutdownEpoch = epochBeforeShutdown == -1 ? 1 : epochBeforeShutdown + 1;

            check(suite.shutdown(TIMEOUT_MS), "shutdown returned true");
            check(!VesselRuntime.isReloadActive(), "shutdown closed VesselRuntime reload window");
            check(!VesselRuntime.hasRetainedPools(), "shutdown released all VesselRuntime pools");
            check(VesselRuntime.pendingOptimizeTypes().isEmpty(), "shutdown cleared pendingOptimizeTypes");
            checkEq(Integer.valueOf(expectedShutdownEpoch), Integer.valueOf(VesselRuntime.currentRendererEpoch()), "shutdown bumped renderer epoch");
            checkEq(0L, suite.errorCount(), "0 errors during VesselRuntime forwarding");
            // Keep strong reference to quad until after assertions on weak vertex pool.
            check(quad.vertices == rawVerts, "synthetic quad reference intact");
        } finally {
            suite.resetForTest();
        }
    }

    private static final class StubTerrainGl implements TerrainGl {
        int nextBuf = 1;
        int nextVao = 100;
        int nextProg = 1000;
        int totalCalls;
        int uniformLocationQueries;
        boolean throwOnDeleteBuffersOnce;
        volatile Runnable onDeleteBuffers;
        int currentProgram;
        int boundVao;
        int boundArrayBuffer;
        int boundElementArrayBuffer;
        int boundIndirectBuffer;
        int boundCopyRead;
        int boundCopyWrite;
        int activeTexture = VesselChunkRenderDriver.GL_TEXTURE0;
        final Set<Integer> buffers = new HashSet<Integer>();
        final Set<Integer> vaos = new HashSet<Integer>();
        final Set<Integer> programs = new HashSet<Integer>();

        @Override
        public int genBuffers() {
            totalCalls++;
            int id = nextBuf++;
            buffers.add(Integer.valueOf(id));
            return id;
        }

        @Override
        public void deleteBuffers(int buffer) {
            totalCalls++;
            Runnable hook = onDeleteBuffers;
            if (hook != null) {
                hook.run();
            }
            if (throwOnDeleteBuffersOnce) {
                throwOnDeleteBuffersOnce = false;
                buffers.remove(Integer.valueOf(buffer));
                throw new RuntimeException("synthetic deleteBuffers failure");
            }
            if (!buffers.remove(Integer.valueOf(buffer))) {
                throw new IllegalStateException("Unknown or duplicate deleteBuffers(" + buffer + ")");
            }
        }

        @Override
        public void bindBuffer(int target, int buffer) {
            totalCalls++;
            if (target == VesselChunkRenderDriver.GL_ARRAY_BUFFER) {
                boundArrayBuffer = buffer;
            } else if (target == VesselChunkRenderDriver.GL_ELEMENT_ARRAY_BUFFER) {
                boundElementArrayBuffer = buffer;
            } else if (target == VesselChunkRenderDriver.GL_DRAW_INDIRECT_BUFFER) {
                boundIndirectBuffer = buffer;
            } else if (target == VesselChunkRenderDriver.GL_COPY_READ_BUFFER) {
                boundCopyRead = buffer;
            } else if (target == VesselChunkRenderDriver.GL_COPY_WRITE_BUFFER) {
                boundCopyWrite = buffer;
            }
        }

        @Override public void bufferData(int target, long sizeBytes, int usage) { totalCalls++; }
        @Override public void bufferData(int target, ByteBuffer data, int usage) { totalCalls++; }
        @Override public void bufferSubData(int target, long offsetBytes, ByteBuffer data) { totalCalls++; }
        @Override public void copyBufferSubData(int rt, int wt, long ro, long wo, long sz) { totalCalls++; }

        @Override
        public int genVertexArrays() {
            totalCalls++;
            int id = nextVao++;
            vaos.add(Integer.valueOf(id));
            return id;
        }

        @Override
        public void deleteVertexArrays(int vao) {
            totalCalls++;
            if (!vaos.remove(Integer.valueOf(vao))) {
                throw new IllegalStateException("Unknown or duplicate deleteVertexArrays(" + vao + ")");
            }
        }

        @Override public void bindVertexArray(int vao) { totalCalls++; boundVao = vao; }
        @Override public void enableVertexAttribArray(int index) { totalCalls++; }
        @Override public void vertexAttribIPointer(int i, int s, int t, int st, long off) { totalCalls++; }
        @Override public void vertexAttribPointer(int i, int s, int t, boolean n, int st, long off) { totalCalls++; }
        @Override public void multiDrawElementsIndirect(int m, int it, long off, int dc, int st) { totalCalls++; }
        @Override public void multiDrawElementsBaseVertex(int m, int[] c, int it, int[] i, int[] bv, int dc) { totalCalls++; }
        @Override public void drawElementsBaseVertex(int m, int c, int it, long off, int bv) { totalCalls++; }

        @Override
        public int createProgram(String vertexSource, String fragmentSource) {
            totalCalls++;
            int id = nextProg++;
            programs.add(Integer.valueOf(id));
            return id;
        }

        @Override public void useProgram(int program) { totalCalls++; currentProgram = program; }

        @Override
        public void deleteProgram(int program) {
            totalCalls++;
            if (!programs.remove(Integer.valueOf(program))) {
                throw new IllegalStateException("Unknown or duplicate deleteProgram(" + program + ")");
            }
        }

        @Override
        public int getUniformLocation(int program, String name) {
            totalCalls++;
            uniformLocationQueries++;
            return 1;
        }

        @Override public void uniformMatrix4fv(int loc, boolean transpose, float[] m16) { totalCalls++; }
        @Override public void uniform3f(int loc, float x, float y, float z) { totalCalls++; }
        @Override public void uniform4f(int loc, float x, float y, float z, float w) { totalCalls++; }
        @Override public void uniform1i(int loc, int value) { totalCalls++; }
        @Override public void uniform1f(int loc, float value) { totalCalls++; }

        @Override
        public int getInteger(int pname) {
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
                case VesselChunkRenderDriver.GL_TEXTURE_BINDING_2D: return 0;
                default: return 0;
            }
        }

        @Override public void activeTexture(int textureUnit) { totalCalls++; activeTexture = textureUnit; }
        @Override public void bindTexture(int target, int texture) { totalCalls++; }
        @Override public boolean isMdiSupported() { return true; }
        @Override public boolean isMultiBaseVertexSupported() { return true; }
    }

    private static void uploadSingleQuadSection(
        VesselChunkRenderDriver driver,
        int dim,
        int sx,
        int sy,
        int sz,
        long gen
    ) {
        int[] first = new int[VesselChunkRenderDriver.BUCKET_COUNT];
        int[] count = new int[VesselChunkRenderDriver.BUCKET_COUNT];
        count[VesselChunkRenderDriver.bucketIndex(VesselChunkRenderDriver.PASS_SOLID, 0)] = 4;
        ByteBuffer verts = ByteBuffer.allocateDirect(4 * VesselChunkRenderDriver.VERTEX_BYTES)
            .order(ByteOrder.LITTLE_ENDIAN);
        check(
            driver.uploadSection(dim, sx, sy, sz, gen, verts, first, count, VesselChunkRenderDriver.CAVE_VIS_ALL),
            "uploadSingleQuadSection(" + dim + "," + sx + "," + sy + "," + sz + ")"
        );
    }

    private static void testChunkRenderDriverLifecycleAndFaultIsolation() {
        resetGlobals();
        VesselSuite suite = newTestSuite(1, "terrain");
        try {
            StubTerrainGl gl = new StubTerrainGl();
            suite.setTerrainGl(gl);
            check(suite.terrainGl() == gl, "terrainGl stored before init");
            check(suite.chunkRenderDriver() == null, "chunkRenderDriver null before init");
            checkEq(0, gl.totalCalls, "setTerrainGl touches zero GL calls");

            check(suite.initialize(HostAbi.MC_1_21_1, false), "init for terrain driver test");
            checkEq(0, gl.totalCalls, "initialize touches zero GL calls");
            Map<String, Object> beforeAccess = asObject(StrictJsonParser.parse(suite.formatStatusJson()));
            check(
                beforeAccess.containsKey("terrain_driver") && beforeAccess.get("terrain_driver") == null,
                "terrain_driver stays null in JSON until lazily created"
            );

            // Shutdown without accessing chunkRenderDriver touches zero GL calls.
            check(suite.shutdown(TIMEOUT_MS), "shutdown without driver succeeds");
            checkEq(0, gl.totalCalls, "shutdown without driver touches zero GL calls");
            check(suite.terrainGl() == null, "terrainGl cleared on shutdown");

            // Re-init, create driver first, then attach TerrainGl via setTerrainGl.
            check(suite.initialize(HostAbi.MC_1_21_1, false), "re-init for terrain driver lifecycle");
            VesselChunkRenderDriver driver = suite.chunkRenderDriver();
            check(driver != null, "chunkRenderDriver lazily created");
            check(suite.chunkRenderDriver() == driver, "chunkRenderDriver cached across calls");
            check(driver.gl() == null, "driver gl initially null when not attached");
            suite.setTerrainGl(gl);
            check(driver.gl() == gl, "setTerrainGl propagated to live driver");
            checkEq(0, gl.totalCalls, "lazy creation and setTerrainGl touch zero GL calls");

            uploadSingleQuadSection(driver, 0, 2, -1, 3, 1L);
            uploadSingleQuadSection(driver, 0, 2, 0, 3, 1L);
            uploadSingleQuadSection(driver, 0, 2, 4, 3, 1L);
            uploadSingleQuadSection(driver, 0, 3, 0, 3, 1L);
            uploadSingleQuadSection(driver, -1, 0, 0, 0, 1L);
            check(!gl.buffers.isEmpty() && !gl.vaos.isEmpty(), "uploads allocated GL buffers and VAOs");

            float[] id = new float[16];
            ShaderGbufferBridge.setIdentity4x4(id);
            float[] allVisiblePlanes = new float[24];
            check(driver.renderPass(0, VesselChunkRenderDriver.PASS_SOLID, 0.0d, 0.0d, 0.0d, id, id, allVisiblePlanes), "first renderPass drew");
            check(driver.builtInProgramId() > 0, "built-in program allocated");
            int queriesAfter1 = gl.uniformLocationQueries;
            check(queriesAfter1 > 0, "first renderPass queried uniform locations");
            check(driver.renderPass(0, VesselChunkRenderDriver.PASS_SOLID, 0.0d, 0.0d, 0.0d, id, id, allVisiblePlanes), "second renderPass drew");
            checkEq(queriesAfter1, gl.uniformLocationQueries, "second renderPass reused cached program uniforms");

            // onResourceReload invalidates uniform cache without deleting program or region buffers.
            int progBeforeReload = driver.builtInProgramId();
            suite.onResourceReload();
            checkEq(progBeforeReload, driver.builtInProgramId(), "onResourceReload kept built-in program");
            checkEq(5, driver.activeSectionCount(), "onResourceReload kept active sections");
            check(driver.renderPass(0, VesselChunkRenderDriver.PASS_SOLID, 0.0d, 0.0d, 0.0d, id, id, allVisiblePlanes), "third renderPass drew");
            check(gl.uniformLocationQueries > queriesAfter1, "onResourceReload invalidated program uniform cache");

            // Inspect terrain_driver JSON stats.
            Map<String, Object> root = asObject(StrictJsonParser.parse(suite.formatStatusJson()));
            Map<String, Object> td = asObject(root.get("terrain_driver"));
            checkEq(Boolean.TRUE, td.get("enabled"), "json.terrain_driver.enabled");
            checkEq(Boolean.TRUE, td.get("gl_attached"), "json.terrain_driver.gl_attached");
            checkEq(Long.valueOf(5L), td.get("active_sections"), "json.terrain_driver.active_sections");
            checkEq(Long.valueOf(4L), td.get("active_regions"), "json.terrain_driver.active_regions");
            check(((Long) td.get("vram_bytes_used")).longValue() > 0L, "json.terrain_driver.vram_bytes_used>0");
            check(((Long) td.get("vram_bytes_capacity")).longValue() > 0L, "json.terrain_driver.vram_bytes_capacity>0");
            check(((Long) td.get("built_in_program_id")).longValue() > 0L, "json.terrain_driver.built_in_program_id>0");
            check(((Long) td.get("draw_calls")).longValue() >= 1L, "json.terrain_driver.draw_calls>=1");

            // onChunkUnload evicts all 3 sections in column (2, 3) and keeps neighbor (3, 3) + dim -1.
            suite.onChunkUnload(0, 2, 3);
            checkEq(2, driver.activeSectionCount(), "onChunkUnload evicted 3 sections in column (2,3)");
            checkEq(2, driver.activeRegionCount(), "onChunkUnload freed 2 empty regions");

            // onWorldUnload fault isolation: driver throw is recorded and sibling listener still runs.
            final List<String> log = new ArrayList<String>();
            suite.registerSubsystem("sibling", new RecordingListener("sibling", log));
            gl.throwOnDeleteBuffersOnce = true;
            suite.onWorldUnload(0);
            checkEq(1L, suite.errorCount(), "driver onWorldUnload throw recorded");
            checkEq("onWorldUnload:VesselChunkRenderDriver", suite.lastErrorSource(), "driver error source recorded");
            checkEq(Collections.singletonList("sibling:world:0"), log, "sibling listener still ran on driver failure");
            checkEq(1, driver.activeRegionCount(), "dim -1 region survived dim 0 unload");

            // shutdown destroys remaining dim -1 buffers, shared EBO, indirect buffer, and program.
            check(suite.shutdown(TIMEOUT_MS), "shutdown after terrain lifecycle returned true");
            check(suite.chunkRenderDriver() == null, "chunkRenderDriver null after shutdown");
            check(suite.terrainGl() == null, "terrainGl null after shutdown");
            checkEq(0, driver.activeRegionCount(), "driver has 0 active regions after shutdown");
            checkEq(0, driver.activeSectionCount(), "driver has 0 active sections after shutdown");
            checkEq(0, driver.builtInProgramId(), "driver program cleared after shutdown");
            checkEq(0, driver.sharedEboId(), "driver shared EBO cleared after shutdown");
            check(gl.buffers.isEmpty(), "0 leaked GL buffers after shutdown");
            check(gl.vaos.isEmpty(), "0 leaked GL VAOs after shutdown");
            check(gl.programs.isEmpty(), "0 leaked GL programs after shutdown");
            Map<String, Object> post = asObject(StrictJsonParser.parse(suite.formatStatusJson()));
            check(post.containsKey("terrain_driver") && post.get("terrain_driver") == null, "terrain_driver null after shutdown");
        } finally {
            suite.resetForTest();
        }
    }

    private static void testRenderGateAdapterLifecycleAndDelegation() {
        resetGlobals();
        VesselSuite suite = newTestSuite(1, "rgate");
        try {
            // resetForTest while stopped still clears any stray VesselRuntime RenderGateAdapter.
            VesselRuntime.registerRenderGateAdapter(new VesselRuntime.RenderGateAdapter() {
                @Override public boolean shouldSkipLightmapUpdate(float partialTick) { return true; }
                @Override public boolean shouldSkipEntityRender(Object e, double x, double y, double z) { return true; }
                @Override public boolean shouldSkipBlockEntityRender(Object b, double x, double y, double z) { return true; }
            });
            check(VesselRuntime.shouldSkipLightmapUpdate(0.5f), "stray adapter active before resetForTest");
            suite.resetForTest();
            check(!VesselRuntime.shouldSkipLightmapUpdate(0.5f), "resetForTest cleared stray lightmap gate");
            check(!VesselRuntime.shouldSkipEntityRender("e", 0.0d, 0.0d, 0.0d), "resetForTest cleared stray entity gate");
            check(!VesselRuntime.shouldSkipBlockEntityRender("b", 0.0d, 0.0d, 0.0d), "resetForTest cleared stray be gate");

            final AtomicInteger entityReads = new AtomicInteger();
            final AtomicBoolean entityAvailable = new AtomicBoolean(true);
            final AtomicBoolean entityThrow = new AtomicBoolean(false);
            final double[] entityBounds = new double[] {7.5d, 71.0d, 40.0d, 8.5d, 73.0d, 41.0d};
            final AtomicInteger entityFlags = new AtomicInteger(VesselPatchHooks.CULL_FLAG_NONE);

            final AtomicBoolean beThrow = new AtomicBoolean(false);
            final int[] bePos = new int[] {8, 72, 40};
            final AtomicInteger beFlags = new AtomicInteger(VesselPatchHooks.CULL_FLAG_NONE);

            final AtomicBoolean lmAvailable = new AtomicBoolean(true);
            final AtomicBoolean lmThrow = new AtomicBoolean(false);
            final long[] lmKey = new long[] {100L};

            EntityAabbReader entityReader = new EntityAabbReader() {
                @Override
                public boolean readEntityAabb(Object entity, double[] outMinMax6) {
                    entityReads.incrementAndGet();
                    if (entityThrow.get()) {
                        throw new RuntimeException("entity-reader-boom");
                    }
                    if (!entityAvailable.get()) {
                        return false;
                    }
                    System.arraycopy(entityBounds, 0, outMinMax6, 0, 6);
                    return true;
                }

                @Override
                public int readCullFlags(Object entity) {
                    return entityFlags.get();
                }
            };
            BlockEntityPosReader beReader = new BlockEntityPosReader() {
                @Override
                public boolean readBlockEntityPos(Object blockEntity, int[] outXyz3) {
                    if (beThrow.get()) {
                        throw new RuntimeException("be-reader-boom");
                    }
                    System.arraycopy(bePos, 0, outXyz3, 0, 3);
                    return true;
                }

                @Override
                public int readCullFlags(Object blockEntity) {
                    return beFlags.get();
                }
            };
            LightmapKeyProvider lmProvider = new LightmapKeyProvider() {
                @Override
                public boolean readLightmapEnvKey(float partialTick, long[] outEnvKey1) {
                    if (lmThrow.get()) {
                        throw new RuntimeException("lm-provider-boom");
                    }
                    if (!lmAvailable.get()) {
                        return false;
                    }
                    outEnvKey1[0] = lmKey[0];
                    return true;
                }
            };

            suite.setEntityAabbReader(entityReader);
            suite.setBlockEntityPosReader(beReader);
            suite.setLightmapKeyProvider(lmProvider);
            check(suite.entityAabbReader() == entityReader, "entityAabbReader stored");
            check(suite.blockEntityPosReader() == beReader, "blockEntityPosReader stored");
            check(suite.lightmapKeyProvider() == lmProvider, "lightmapKeyProvider stored");

            check(suite.initialize(HostAbi.MC_1_21_1, false), "init for render gate test");
            VesselRuntime.RenderGateAdapter activeGate = suite.renderGateAdapter();
            check(activeGate != null, "renderGateAdapter registered on init");

            // Disabled by default: fail open without reading entity AABB.
            check(!VesselRuntime.shouldSkipLightmapUpdate(0.5f), "disabled lightmap gate fails open");
            check(!VesselRuntime.shouldSkipEntityRender("e", 8.0d, 72.0d, 8.0d), "disabled entity gate fails open");
            check(!VesselRuntime.shouldSkipBlockEntityRender("b", 8.0d, 72.0d, 8.0d), "disabled be gate fails open");
            checkEq(0, entityReads.get(), "disabled entity gate did not invoke reader");

            check(suite.applyConfig(VesselConfigBridge.KEY_PROFILE, VesselConfigBridge.PROFILE_BALANCED), "apply balanced");
            suite.onFrameBegin(0, 8.0d, 72.0d, 8.0d, 0.0f, 0.0f, 70.0f, 1.5f, 0.05f, 256.0f, 1L);

            // Lightmap skip inverted polarity (true = skip vanilla update).
            check(!VesselRuntime.shouldSkipLightmapUpdate(0.25f), "first lightmap key recomputes");
            check(VesselRuntime.shouldSkipLightmapUpdate(0.25f), "steady lightmap key skips");
            check(!VesselRuntime.shouldSkipLightmapUpdate(Float.NaN), "NaN partialTick fails open");
            lmKey[0] = 101L;
            check(!VesselRuntime.shouldSkipLightmapUpdate(0.5f), "changed lightmap key recomputes");
            check(VesselRuntime.shouldSkipLightmapUpdate(0.5f), "changed steady lightmap key skips");
            lmAvailable.set(false);
            check(!VesselRuntime.shouldSkipLightmapUpdate(0.5f), "unavailable lightmap key fails open");
            lmAvailable.set(true);
            lmThrow.set(true);
            check(!VesselRuntime.shouldSkipLightmapUpdate(0.5f), "throwing lightmap provider fails open");
            checkEq("shouldSkipLightmapUpdate:RenderGateAdapter", suite.lastErrorSource(), "lightmap error source");
            lmThrow.set(false);
            suite.setLightmapKeyProvider(null);
            check(!VesselRuntime.shouldSkipLightmapUpdate(0.5f), "null lightmap provider fails open");

            // Entity skip inverted polarity (true = skip vanilla render).
            check(!VesselRuntime.shouldSkipEntityRender("ahead", 8.0d, 72.0d, 8.0d), "entity ahead renders");
            entityBounds[2] = -40.0d;
            entityBounds[5] = -39.0d;
            check(VesselRuntime.shouldSkipEntityRender("behind", 8.0d, 72.0d, 8.0d), "entity behind skipped");
            entityFlags.set(VesselPatchHooks.CULL_FLAG_BOSS);
            check(!VesselRuntime.shouldSkipEntityRender("boss", 8.0d, 72.0d, 8.0d), "boss entity exempt");
            entityFlags.set(VesselPatchHooks.CULL_FLAG_NONE);
            check(!VesselRuntime.shouldSkipEntityRender(null, 8.0d, 72.0d, 8.0d), "null entity fails open");
            check(!VesselRuntime.shouldSkipEntityRender("behind", Double.NaN, 72.0d, 8.0d), "NaN camX fails open");
            entityAvailable.set(false);
            check(!VesselRuntime.shouldSkipEntityRender("behind", 8.0d, 72.0d, 8.0d), "unavailable entity AABB fails open");
            entityAvailable.set(true);
            entityThrow.set(true);
            check(!VesselRuntime.shouldSkipEntityRender("behind", 8.0d, 72.0d, 8.0d), "throwing entity reader fails open");
            checkEq("shouldSkipEntityRender:RenderGateAdapter", suite.lastErrorSource(), "entity error source");
            entityThrow.set(false);

            int readsBeforeMaskOff = entityReads.get();
            VesselPatchHooks.disableFeature(VesselPatchHooks.MASK_ENTITY_CULL);
            check(!VesselRuntime.shouldSkipEntityRender("behind", 8.0d, 72.0d, 8.0d), "MASK_ENTITY_CULL off fails open");
            checkEq(readsBeforeMaskOff, entityReads.get(), "MASK_ENTITY_CULL off skips entity reader");
            VesselPatchHooks.enableFeature(VesselPatchHooks.MASK_ENTITY_CULL);
            check(VesselRuntime.shouldSkipEntityRender("behind", 8.0d, 72.0d, 8.0d), "entity behind skipped after re-enable");

            // Block-entity skip inverted polarity.
            check(!VesselRuntime.shouldSkipBlockEntityRender("ahead", 8.0d, 72.0d, 8.0d), "block entity ahead renders");
            bePos[2] = -40;
            check(VesselRuntime.shouldSkipBlockEntityRender("behind", 8.0d, 72.0d, 8.0d), "block entity behind skipped");
            beFlags.set(VesselPatchHooks.CULL_FLAG_BEACON);
            check(!VesselRuntime.shouldSkipBlockEntityRender("beacon", 8.0d, 72.0d, 8.0d), "beacon block entity exempt");
            beFlags.set(VesselPatchHooks.CULL_FLAG_NONE);
            check(!VesselRuntime.shouldSkipBlockEntityRender(null, 8.0d, 72.0d, 8.0d), "null block entity fails open");
            beThrow.set(true);
            check(!VesselRuntime.shouldSkipBlockEntityRender("behind", 8.0d, 72.0d, 8.0d), "throwing be reader fails open");
            checkEq("shouldSkipBlockEntityRender:RenderGateAdapter", suite.lastErrorSource(), "be error source");
            beThrow.set(false);

            checkEq(3L, suite.errorCount(), "3 render-gate throw errors recorded");

            // Shutdown clears adapter in VesselRuntime and all bound readers.
            check(suite.shutdown(TIMEOUT_MS), "shutdown clears render gate");
            check(suite.renderGateAdapter() == null, "renderGateAdapter getter null after shutdown");
            check(suite.entityAabbReader() == null, "entityAabbReader cleared after shutdown");
            check(suite.blockEntityPosReader() == null, "blockEntityPosReader cleared after shutdown");
            check(suite.lightmapKeyProvider() == null, "lightmapKeyProvider cleared after shutdown");
            VesselPatchHooks.setEnabled(true);
            VesselPatchHooks.beginFrame(0, 8.0d, 72.0d, 8.0d, 0.0f, 0.0f, 70.0f, 1.5f, 0.05f, 256.0f, 2L);
            check(!VesselRuntime.shouldSkipEntityRender("behind", 8.0d, 72.0d, 8.0d), "VesselRuntime gate cleared after shutdown");
            check(!activeGate.shouldSkipEntityRender("behind", 8.0d, 72.0d, 8.0d), "stale adapter reference fails open after shutdown");
        } finally {
            suite.resetForTest();
        }
    }

    private static void testMmdl2MemoryInternerAndImmediateBatcherLifecycle() {
        resetGlobals();
        final VesselSuite suite = newTestSuite(1, "mmi");
        try {
            check(suite.initialize(HostAbi.MC_1_21_1, false), "init for mmdl2/interner/batcher test");
            check(suite.applyConfig(VesselConfigBridge.KEY_PROFILE, VesselConfigBridge.PROFILE_SAFE), "apply safe");

            // 1. VesselMmdl2Exporter telemetry + reload/shutdown clearing.
            ModelExportSource source = new ModelExportSource() {
                @Override public int stateCount() { return 1; }
                @Override public StateSpec exportState(int stateId) { return null; }
                @Override public int biomeCount() { return 1; }
                @Override public BiomeColorEntry exportBiome(int biomeId) {
                    return new BiomeColorEntry(0xFF00FF00, 0xFF00AA00, 0xFF0000FF);
                }
            };
            ExportResult exported = suite.exportMmdl2(source);
            check(suite.hasMmdl2Export(), "hasMmdl2Export true after exportMmdl2");
            checkEq(Integer.valueOf(exported.crc32()), Integer.valueOf(suite.lastMmdl2Crc32()), "lastMmdl2Crc32 matches");
            checkEq(Integer.valueOf(exported.byteLength()), Integer.valueOf(suite.lastMmdl2Bytes()), "lastMmdl2Bytes matches");
            check(suite.lastMmdl2Stats() != null, "lastMmdl2Stats recorded");
            checkEq(1, suite.lastMmdl2Stats().stateCount(), "lastMmdl2Stats.stateCount=1");
            checkEq(1, suite.lastMmdl2Stats().biomeCount(), "lastMmdl2Stats.biomeCount=1");

            // 2. VesselMemoryInterner default hook + world unload / resource reload purge.
            VesselMemoryInterner mem = suite.memoryInterner();
            check(mem != null && !mem.isShutdown(), "memoryInterner active");
            int[] quadA = new int[32];
            int[] quadB = new int[32];
            quadA[0] = 0x11223344;
            quadB[0] = 0x11223344;
            check(VesselPatchHooks.internQuadVertices(quadA) == quadA, "first quad stored");
            check(VesselPatchHooks.internQuadVertices(quadB) == quadA, "duplicate quad interned");
            check(mem.stats().liveEntries() >= 1L, "memoryInterner tracks live entry");
            check(mem.stats().hits() >= 1L, "memoryInterner recorded hit");

            // 3. VesselImmediateBatcher lazy creation, sink guard, batching, and JSON.
            Map<String, Object> beforeBatcher = asObject(StrictJsonParser.parse(suite.formatStatusJson()));
            check(
                beforeBatcher.containsKey("immediate_batcher") && beforeBatcher.get("immediate_batcher") == null,
                "immediate_batcher null in JSON before lazy access"
            );
            final VesselImmediateBatcher batcher = suite.immediateBatcher();
            check(batcher != null && !batcher.isDestroyed(), "immediateBatcher lazily created");
            final long key = RenderKey.pack(1, 2, 0, false, 0, 0);
            final byte[] quadBytes = new byte[64];
            batcher.begin(key);
            batcher.emitQuad(quadBytes, 0, quadBytes.length, 0f, 0f, 10f, 10f);
            batcher.end();
            expectThrows(IllegalStateException.class, "flushing without BatchFlushSink throws", new Runnable() {
                @Override
                public void run() {
                    batcher.flushAll();
                }
            });

            final List<Integer> flushedQuadCounts = new ArrayList<Integer>();
            final List<Integer> flushedByteCounts = new ArrayList<Integer>();
            BatchFlushSink sink = new BatchFlushSink() {
                @Override
                public void flush(long renderKey, ByteBuffer vertices, int vertexCount, int quadCount) {
                    checkEq(Long.valueOf(key), Long.valueOf(renderKey), "flushed renderKey matches");
                    flushedQuadCounts.add(Integer.valueOf(quadCount));
                    flushedByteCounts.add(Integer.valueOf(vertices.remaining()));
                }
            };
            suite.setImmediateBatchSink(sink);
            check(suite.immediateBatchSink() == sink, "immediateBatchSink stored");
            batcher.begin(key);
            batcher.emitQuad(quadBytes, 0, quadBytes.length, 0f, 0f, 10f, 10f);
            batcher.end();
            batcher.begin(key);
            batcher.emitQuad(quadBytes, 0, quadBytes.length, 20f, 0f, 30f, 10f);
            batcher.end();
            checkEq(1, batcher.flushAll(), "2 same-key draws flushed in 1 batch");
            checkEq(Collections.singletonList(Integer.valueOf(2)), flushedQuadCounts, "flushed 2 quads");
            checkEq(Collections.singletonList(Integer.valueOf(128)), flushedByteCounts, "flushed 128 bytes");

            // Check formatStatusJson contains mmdl2, memory_interner, and immediate_batcher.
            Map<String, Object> root = asObject(StrictJsonParser.parse(suite.formatStatusJson()));
            Map<String, Object> mmdl2Json = asObject(root.get("mmdl2"));
            checkEq(Long.valueOf(Integer.toUnsignedLong(exported.crc32())), mmdl2Json.get("crc32"), "json.mmdl2.crc32");
            checkEq(Long.valueOf(exported.byteLength()), mmdl2Json.get("bytes"), "json.mmdl2.bytes");
            checkEq(Long.valueOf(1L), mmdl2Json.get("states"), "json.mmdl2.states");
            checkEq(Long.valueOf(1L), mmdl2Json.get("biomes"), "json.mmdl2.biomes");

            Map<String, Object> memJson = asObject(root.get("memory_interner"));
            checkEq(Boolean.FALSE, memJson.get("shutdown"), "json.memory_interner.shutdown");
            checkEq(Long.valueOf(1L), memJson.get("hits"), "json.memory_interner.hits");
            checkEq(Long.valueOf(1L), memJson.get("misses"), "json.memory_interner.misses");
            check(((Long) memJson.get("live_entries")).longValue() >= 1L, "json.memory_interner.live_entries>=1");
            check(((Long) memJson.get("estimated_bytes_saved")).longValue() > 0L, "json.memory_interner.saved>0");

            Map<String, Object> batchJson = asObject(root.get("immediate_batcher"));
            checkEq(Boolean.TRUE, batchJson.get("sink_attached"), "json.immediate_batcher.sink_attached");
            checkEq(Boolean.FALSE, batchJson.get("destroyed"), "json.immediate_batcher.destroyed");
            checkEq(Long.valueOf(0L), batchJson.get("pending_draws"), "json.immediate_batcher.pending_draws");
            checkEq(Long.valueOf(3L), batchJson.get("submitted_quads"), "json.immediate_batcher.submitted_quads");
            checkEq(Long.valueOf(3L), batchJson.get("submitted_draws"), "json.immediate_batcher.submitted_draws");
            checkEq(Long.valueOf(2L), batchJson.get("flushed_draws"), "json.immediate_batcher.flushed_draws");
            checkEq(Long.valueOf(192L), batchJson.get("bytes_staged"), "json.immediate_batcher.bytes_staged");

            // World unload purges memoryInterner while preserving cumulative stats and MMD2 export.
            suite.onWorldUnload(0);
            checkEq(0L, mem.stats().liveEntries(), "onWorldUnload purged memoryInterner");
            checkEq(1L, mem.stats().hits(), "onWorldUnload kept memoryInterner hit counter");
            check(suite.hasMmdl2Export(), "onWorldUnload kept cached MMD2 export");

            // Re-intern and verify onResourceReload purges memoryInterner and clears MMD2 cache.
            int[] quadC = new int[32];
            quadC[0] = 0x55667788;
            VesselPatchHooks.internQuadVertices(quadC);
            check(mem.stats().liveEntries() >= 1L, "re-interned quad live");
            suite.onResourceReload();
            checkEq(0L, mem.stats().liveEntries(), "onResourceReload purged memoryInterner");
            check(!suite.hasMmdl2Export(), "onResourceReload cleared MMD2 export");
            checkEq(0, suite.lastMmdl2Crc32(), "onResourceReload cleared lastMmdl2Crc32");
            checkEq(0, suite.lastMmdl2Bytes(), "onResourceReload cleared lastMmdl2Bytes");
            check(suite.lastMmdl2Stats() == null, "onResourceReload cleared lastMmdl2Stats");

            suite.recordMmdl2Export(exported);
            check(suite.hasMmdl2Export(), "recordMmdl2Export restores telemetry");
            suite.recordMmdl2Export(null);
            check(!suite.hasMmdl2Export(), "recordMmdl2Export(null) clears telemetry");
            suite.recordMmdl2Export(exported);

            // Shutdown closes memoryInterner, destroys immediateBatcher, and clears MMD2 telemetry.
            check(suite.shutdown(TIMEOUT_MS), "shutdown returned true");
            check(mem.isShutdown(), "memoryInterner shut down");
            check(suite.memoryInterner() == null, "memoryInterner getter null after shutdown");
            check(batcher.isDestroyed(), "immediateBatcher destroyed on shutdown");
            check(suite.immediateBatcher() == null, "immediateBatcher getter null after shutdown");
            check(suite.immediateBatchSink() == null, "immediateBatchSink cleared on shutdown");
            check(!suite.hasMmdl2Export(), "MMD2 export cleared on shutdown");
            checkEq(0L, suite.errorCount(), "0 errors in mmdl2/interner/batcher lifecycle");
            check(quadA[0] == 0x11223344 && quadC[0] == 0x55667788, "strong refs retained during test");
        } finally {
            suite.resetForTest();
        }
    }

    private static void testLeaseAcquireReleaseAndDoubleRelease() throws Exception {
        resetGlobals();
        String prefix = TEST_THREAD_PREFIX + "lease-basic-";
        final VesselSuite suite = new VesselSuite(1, prefix);
        final AtomicInteger shutdowns = new AtomicInteger();
        try {
            checkEq(0, suite.activeLeaseCount(), "activeLeaseCount starts at 0");
            Map<String, Object> pre = asObject(StrictJsonParser.parse(suite.formatStatusJson()));
            checkEq(Long.valueOf(0L), pre.get("active_leases"), "pre-acquire JSON active_leases=0");

            final Lease leaseA = suite.acquire(HostAbi.MC_1_21_1, true);
            check(leaseA != null, "leaseA non-null");
            check(leaseA.didInitialize(), "leaseA initialized suite");
            check(!leaseA.isReleased(), "leaseA initially unreleased");
            check(suite.isInitialized(), "suite initialized after leaseA");
            checkEq(1, suite.activeLeaseCount(), "activeLeaseCount=1 after leaseA");
            checkEq(1, countLiveThreads(prefix), "1 eager IO worker started for leaseA");
            check(suite.applyConfig(VesselConfigBridge.KEY_PROFILE, VesselConfigBridge.PROFILE_BALANCED), "enable hooks for lease test");
            check(VesselPatchHooks.ENABLED, "VesselPatchHooks enabled after leaseA");
            VesselPatchHooks.FramePacer pacerA = VesselPatchHooks.framePacer();
            check(pacerA != null, "VesselPatchHooks framePacer registered");
            suite.registerSubsystem("lease-probe", new LifecycleListener() {
                @Override
                public void onShutdown() {
                    shutdowns.incrementAndGet();
                }
            });

            final Lease leaseB = suite.acquire(HostAbi.MC_26_1_2, false);
            check(leaseB != null && leaseB != leaseA, "leaseB is a distinct lease");
            check(!leaseB.didInitialize(), "leaseB attached to already-running suite");
            check(!leaseB.isReleased(), "leaseB initially unreleased");
            checkEq(2, suite.activeLeaseCount(), "activeLeaseCount=2 after leaseB");
            checkEq(HostAbi.MC_1_21_1, suite.mcVersion(), "mcVersion unchanged on second acquire");
            Map<String, Object> two = asObject(StrictJsonParser.parse(suite.formatStatusJson()));
            checkEq(Boolean.TRUE, two.get("initialized"), "JSON initialized=true with 2 leases");
            checkEq(Long.valueOf(2L), two.get("active_leases"), "JSON active_leases=2");

            expectThrows(IllegalArgumentException.class, "negative lease release timeout rejected", new Runnable() {
                @Override
                public void run() {
                    leaseB.release(-1L);
                }
            });
            check(!leaseB.isReleased(), "negative release timeout did not mark leaseB released");
            checkEq(2, suite.activeLeaseCount(), "negative release timeout kept activeLeaseCount=2");

            // Releasing B keeps A's suite, hooks, and subsystems alive.
            check(leaseB.release(TIMEOUT_MS), "release leaseB returned true");
            check(leaseB.isReleased(), "leaseB marked released");
            check(!leaseA.isReleased(), "leaseA still unreleased");
            check(suite.isInitialized(), "suite stays initialized while leaseA is held");
            checkEq(1, suite.activeLeaseCount(), "activeLeaseCount=1 after releasing leaseB");
            checkEq(0, shutdowns.get(), "releasing leaseB did not run onShutdown");
            check(VesselPatchHooks.ENABLED, "VesselPatchHooks stays enabled while leaseA is held");
            check(VesselPatchHooks.framePacer() == pacerA, "VesselPatchHooks framePacer stays intact");
            Map<String, Object> one = asObject(StrictJsonParser.parse(suite.formatStatusJson()));
            checkEq(Long.valueOf(1L), one.get("active_leases"), "JSON active_leases=1");

            // Double-releasing and closing B are strict no-ops.
            check(leaseB.release(TIMEOUT_MS), "double-release leaseB returned true");
            check(leaseB.release(), "no-arg triple-release leaseB returned true");
            leaseB.close();
            check(suite.isInitialized(), "suite stays initialized after double-releasing leaseB");
            checkEq(1, suite.activeLeaseCount(), "activeLeaseCount stays 1 after double-releasing leaseB");
            checkEq(0, shutdowns.get(), "double-releasing leaseB did not run onShutdown");

            // Releasing A shuts down cleanly.
            check(leaseA.release(TIMEOUT_MS), "release leaseA returned true");
            check(leaseA.isReleased(), "leaseA marked released");
            check(!suite.isInitialized(), "suite stopped after releasing final leaseA");
            checkEq(0, suite.activeLeaseCount(), "activeLeaseCount=0 after releasing leaseA");
            checkEq(1, shutdowns.get(), "onShutdown ran once after releasing leaseA");
            check(!VesselPatchHooks.ENABLED, "VesselPatchHooks disabled after final release");
            check(VesselPatchHooks.framePacer() == null, "VesselPatchHooks framePacer cleared");
            checkEq(0, countLiveThreads(prefix), "0 leaked IO workers after final release");
            Map<String, Object> post = asObject(StrictJsonParser.parse(suite.formatStatusJson()));
            checkEq(Boolean.FALSE, post.get("initialized"), "JSON initialized=false after final release");
            checkEq(Long.valueOf(0L), post.get("active_leases"), "JSON active_leases=0 after final release");
        } finally {
            suite.resetForTest();
        }
    }

    private static void testLeaseClosingBlocksConcurrentAcquireAndRejectsReentrant() throws Exception {
        resetGlobals();
        final VesselSuite suite = newTestSuite(1, "lease-closing");
        final CountDownLatch enteredShutdown = new CountDownLatch(1);
        final CountDownLatch releaseShutdown = new CountDownLatch(1);
        final AtomicBoolean reentrantAcquireRejected = new AtomicBoolean(false);
        final AtomicInteger reentrantRefCountAfterReject = new AtomicInteger(-1);
        final AtomicBoolean reentrantReleaseReturnedTrue = new AtomicBoolean(false);
        final AtomicBoolean releaseAResult = new AtomicBoolean(false);
        final AtomicReference<Lease> leaseCRef = new AtomicReference<Lease>();
        final AtomicReference<Throwable> acquireCError = new AtomicReference<Throwable>();
        final AtomicBoolean acquireCFinished = new AtomicBoolean(false);
        try {
            final Lease leaseA = suite.acquire(HostAbi.MC_1_21_1, false);
            final VesselPatchHooks.FramePacer pacerA = VesselPatchHooks.framePacer();
            final VesselRuntime.RenderGateAdapter gateA = suite.renderGateAdapter();
            check(pacerA != null && gateA != null, "leaseA hooks registered");

            suite.registerSubsystem("closing-lease-gate", new LifecycleListener() {
                @Override
                public void onShutdown() {
                    enteredShutdown.countDown();
                    try {
                        suite.acquire(HostAbi.MC_26_1_2, false);
                    } catch (IllegalStateException expected) {
                        reentrantAcquireRejected.set(true);
                    }
                    reentrantRefCountAfterReject.set(suite.activeLeaseCount());
                    reentrantReleaseReturnedTrue.set(leaseA.release(TIMEOUT_MS));
                    try {
                        releaseShutdown.await(5L, TimeUnit.SECONDS);
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                    }
                }
            });

            Thread releaseThread = new Thread(new Runnable() {
                @Override
                public void run() {
                    releaseAResult.set(leaseA.release(TIMEOUT_MS));
                }
            }, "vessel-suite-lease-rel-a");
            releaseThread.start();
            check(enteredShutdown.await(3L, TimeUnit.SECONDS), "leaseA release entered onShutdown");
            check(!suite.isInitialized(), "suite not initialized while closing");
            checkEq(0, suite.activeLeaseCount(), "activeLeaseCount=0 while closing");

            Thread acquireThread = new Thread(new Runnable() {
                @Override
                public void run() {
                    try {
                        leaseCRef.set(suite.acquire(HostAbi.MC_26_1_2, false));
                    } catch (Throwable t) {
                        acquireCError.set(t);
                    } finally {
                        acquireCFinished.set(true);
                    }
                }
            }, "vessel-suite-lease-acq-c");
            acquireThread.start();

            long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(2L);
            while (acquireThread.getState() != Thread.State.WAITING && System.nanoTime() < deadline) {
                Thread.yield();
            }
            check(acquireThread.getState() == Thread.State.WAITING, "concurrent acquire C waits during STATE_CLOSING");
            check(!acquireCFinished.get(), "concurrent acquire C did not complete while closing");
            check(VesselPatchHooks.framePacer() == pacerA, "pacerA untouched while C waits");

            releaseShutdown.countDown();
            releaseThread.join(3_000L);
            acquireThread.join(3_000L);
            check(!releaseThread.isAlive(), "release A thread exited");
            check(!acquireThread.isAlive(), "acquire C thread exited");
            check(acquireCError.get() == null, "acquire C threw no error: " + acquireCError.get());
            check(reentrantAcquireRejected.get(), "reentrant acquire on closingThread threw IllegalStateException");
            checkEq(0, reentrantRefCountAfterReject.get(), "reentrant acquire left activeLeaseCount=0");
            check(reentrantReleaseReturnedTrue.get(), "reentrant leaseA.release returned true");
            check(releaseAResult.get(), "leaseA.release returned true");

            Lease leaseC = leaseCRef.get();
            check(leaseC != null && leaseC.didInitialize() && !leaseC.isReleased(), "leaseC freshly initialized");
            check(suite.isInitialized(), "suite running with leaseC");
            checkEq(1, suite.activeLeaseCount(), "activeLeaseCount=1 for leaseC");
            checkEq(HostAbi.MC_26_1_2, suite.mcVersion(), "mcVersion updated to 26.1.2 for leaseC");
            check(VesselPatchHooks.framePacer() != null && VesselPatchHooks.framePacer() != pacerA, "fresh framePacer for leaseC");
            check(suite.renderGateAdapter() != null && suite.renderGateAdapter() != gateA, "fresh renderGateAdapter for leaseC");

            check(leaseC.release(TIMEOUT_MS), "release leaseC returned true");
            check(!suite.isInitialized(), "suite stopped after leaseC release");
            checkEq(0, suite.activeLeaseCount(), "activeLeaseCount=0 after leaseC release");
        } finally {
            releaseShutdown.countDown();
            suite.resetForTest();
        }
    }

    private static void testLeaseFailedInitializeRollsBackRefCountAndResources() throws Exception {
        resetGlobals();
        final String prefix = TEST_THREAD_PREFIX + "lease-fail-";
        final AtomicInteger failOnCall = new AtomicInteger(1);
        final AtomicInteger clockCalls = new AtomicInteger(0);
        LongSupplier flakyClock = new LongSupplier() {
            @Override
            public long getAsLong() {
                int call = clockCalls.incrementAndGet();
                if (call == failOnCall.get()) {
                    throw new IllegalStateException("synthetic-clock-fail-" + call);
                }
                return call * 1_000L;
            }
        };
        final VesselSuite suite = new VesselSuite(1, prefix, flakyClock);
        try {
            // 1. Fail on clock call 1 (before hooks/pool allocation).
            expectThrows(IllegalStateException.class, "acquire propagates early clock failure", new Runnable() {
                @Override
                public void run() {
                    suite.acquire(HostAbi.MC_1_21_1, true);
                }
            });
            check(!suite.isInitialized(), "suite stopped after early acquire failure");
            checkEq(0, suite.activeLeaseCount(), "activeLeaseCount=0 after early acquire failure");
            checkEq(0, countLiveThreads(prefix), "0 leaked IO workers after early acquire failure");

            // 2. Fail on clock call 3 (inside initScope.close(), after pool and hooks were created).
            clockCalls.set(0);
            failOnCall.set(3);
            expectThrows(IllegalStateException.class, "acquire propagates initScope.close clock failure", new Runnable() {
                @Override
                public void run() {
                    suite.acquire(HostAbi.MC_1_21_1, true);
                }
            });
            check(!suite.isInitialized(), "suite stopped after late acquire failure");
            checkEq(0, suite.activeLeaseCount(), "activeLeaseCount=0 after late acquire failure");
            check(VesselPatchHooks.framePacer() == null, "framePacer rolled back after late acquire failure");
            check(VesselPatchHooks.renderFactorCache() == null, "renderFactorCache rolled back after late acquire failure");
            check(VesselPatchHooks.quadInterner() == null, "quadInterner rolled back after late acquire failure");
            checkEq(0, countLiveThreads(prefix), "0 leaked IO workers after late acquire failure");
            Map<String, Object> failJson = asObject(StrictJsonParser.parse(suite.formatStatusJson()));
            checkEq(Boolean.FALSE, failJson.get("initialized"), "JSON initialized=false after failed acquire");
            checkEq(Long.valueOf(0L), failJson.get("active_leases"), "JSON active_leases=0 after failed acquire");

            // 3. Fail with VirtualMachineError in post-lock initial listener notifyConfigChanged.
            clockCalls.set(0);
            failOnCall.set(-1);
            final AtomicBoolean throwVme = new AtomicBoolean(true);
            suite.registerSubsystem("vme-cfg", new LifecycleListener() {
                @Override
                public void onConfigChanged(
                    String key, String value, boolean benchmarkMode, boolean mdiTerrain, boolean serverAccel
                ) {
                    if (throwVme.compareAndSet(true, false)) {
                        throw new StackOverflowError("synthetic-init-cfg-vme");
                    }
                }
            });
            expectThrows(StackOverflowError.class, "acquire propagates VME from initial onConfigChanged", new Runnable() {
                @Override
                public void run() {
                    suite.acquire(HostAbi.MC_1_21_1, true);
                }
            });
            check(!suite.isInitialized(), "suite rolled back to stopped after initial onConfigChanged VME");
            checkEq(0, suite.activeLeaseCount(), "activeLeaseCount=0 after initial onConfigChanged VME");
            checkEq(0, countLiveThreads(prefix), "0 leaked IO workers after initial onConfigChanged VME");

            // 4. Subsequent acquire succeeds once failures clear.
            Lease recovered = suite.acquire(HostAbi.MC_1_21_1, true);
            check(recovered.didInitialize(), "recovered acquire initialized suite");
            check(suite.isInitialized(), "suite running after recovery");
            checkEq(1, suite.activeLeaseCount(), "activeLeaseCount=1 after recovery");
            recovered.close();
            check(!suite.isInitialized() && suite.activeLeaseCount() == 0, "recovered lease closed cleanly");
        } finally {
            suite.resetForTest();
        }
    }

    private static void testLeaseLegacyInteropStaleGenerationAndConcurrency() throws Exception {
        resetGlobals();
        final String prefix = TEST_THREAD_PREFIX + "lease-interop-";
        final VesselSuite suite = new VesselSuite(2, prefix);
        try {
            // Legacy initialize sets refCount=1; repeated initialize keeps max(refCount, 1).
            check(suite.initialize(HostAbi.MC_1_21_1, false), "legacy initialize returned true");
            checkEq(1, suite.activeLeaseCount(), "legacy initialize sets activeLeaseCount=1");
            check(!suite.initialize(HostAbi.MC_1_21_1, false), "second legacy initialize returned false");
            checkEq(1, suite.activeLeaseCount(), "second legacy initialize keeps activeLeaseCount=1");

            Lease lease = suite.acquire(HostAbi.MC_1_21_1, false);
            check(!lease.didInitialize(), "acquire on legacy-initialized suite attached");
            checkEq(2, suite.activeLeaseCount(), "activeLeaseCount=2 with legacy + lease");
            check(!suite.initialize(HostAbi.MC_1_21_1, false), "legacy initialize with 2 leases keeps count");
            checkEq(2, suite.activeLeaseCount(), "activeLeaseCount stays 2");

            // Releasing the lease preserves the legacy holder.
            check(lease.release(TIMEOUT_MS), "release attached lease returned true");
            check(suite.isInitialized(), "legacy holder keeps suite alive");
            checkEq(1, suite.activeLeaseCount(), "activeLeaseCount=1 for legacy holder");

            // Legacy shutdown forces refCount=0 and tears down.
            check(suite.shutdown(TIMEOUT_MS), "legacy shutdown returned true");
            check(!suite.isInitialized(), "suite stopped after legacy shutdown");
            checkEq(0, suite.activeLeaseCount(), "activeLeaseCount=0 after legacy shutdown");

            // Stale lease from generation 0 must not kill generation 1.
            Lease gen0 = suite.acquire(HostAbi.MC_1_21_1, false);
            checkEq(1, suite.activeLeaseCount(), "gen0 activeLeaseCount=1");
            check(suite.shutdown(TIMEOUT_MS), "forced shutdown ended gen0");
            checkEq(0, suite.activeLeaseCount(), "activeLeaseCount=0 after forced shutdown");
            Lease gen1 = suite.acquire(HostAbi.MC_26_1_2, false);
            check(gen1.didInitialize(), "gen1 initialized fresh lifecycle");
            checkEq(1, suite.activeLeaseCount(), "gen1 activeLeaseCount=1");
            check(gen0.release(TIMEOUT_MS), "stale gen0 release returned true");
            check(gen0.isReleased(), "stale gen0 marked released");
            check(suite.isInitialized(), "stale gen0 release preserved gen1");
            checkEq(1, suite.activeLeaseCount(), "stale gen0 release kept gen1 activeLeaseCount=1");
            check(gen1.release(TIMEOUT_MS), "gen1 release returned true");
            checkEq(0, suite.activeLeaseCount(), "activeLeaseCount=0 after gen1 release");

            // Same-generation lease release waits on in-flight STATE_CLOSING from forced shutdown.
            final CountDownLatch inClose = new CountDownLatch(1);
            final CountDownLatch exitClose = new CountDownLatch(1);
            final Lease gen2 = suite.acquire(HostAbi.MC_1_21_1, false);
            suite.registerSubsystem("gen2-gate", new LifecycleListener() {
                @Override
                public void onShutdown() {
                    inClose.countDown();
                    try {
                        exitClose.await(5L, TimeUnit.SECONDS);
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                    }
                }
            });
            Thread forcedShut = new Thread(new Runnable() {
                @Override
                public void run() {
                    suite.shutdown(TIMEOUT_MS);
                }
            }, "vessel-suite-gen2-shut");
            forcedShut.start();
            check(inClose.await(3L, TimeUnit.SECONDS), "forced shutdown entered onShutdown");
            final AtomicBoolean gen2RelDone = new AtomicBoolean(false);
            final AtomicBoolean gen2RelOk = new AtomicBoolean(false);
            Thread gen2RelThread = new Thread(new Runnable() {
                @Override
                public void run() {
                    gen2RelOk.set(gen2.release(TIMEOUT_MS));
                    gen2RelDone.set(true);
                }
            }, "vessel-suite-gen2-rel");
            gen2RelThread.start();
            long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(2L);
            while (gen2RelThread.getState() != Thread.State.TIMED_WAITING && System.nanoTime() < deadline) {
                Thread.yield();
            }
            check(gen2RelThread.getState() == Thread.State.TIMED_WAITING, "same-gen lease release waits while closing");
            check(!gen2RelDone.get(), "same-gen lease release does not return before shutdown completes");
            exitClose.countDown();
            forcedShut.join(3_000L);
            gen2RelThread.join(3_000L);
            check(gen2RelDone.get() && gen2RelOk.get(), "same-gen lease release completed with true");
            checkEq(0, suite.activeLeaseCount(), "activeLeaseCount=0 after gen2 close");

            // 8-thread concurrent acquire and double-release race.
            int threads = 8;
            final CountDownLatch ready = new CountDownLatch(threads);
            final CountDownLatch go = new CountDownLatch(1);
            final CountDownLatch allAcquired = new CountDownLatch(threads);
            final CountDownLatch goRelease = new CountDownLatch(1);
            final CountDownLatch allReleased = new CountDownLatch(threads);
            final AtomicInteger initCount = new AtomicInteger();
            final AtomicReference<Throwable> workerErr = new AtomicReference<Throwable>();
            for (int i = 0; i < threads; i++) {
                Thread t = new Thread(new Runnable() {
                    @Override
                    public void run() {
                        ready.countDown();
                        try {
                            go.await(5L, TimeUnit.SECONDS);
                            Lease l = suite.acquire(HostAbi.MC_1_21_1, true);
                            if (l.didInitialize()) {
                                initCount.incrementAndGet();
                            }
                            allAcquired.countDown();
                            goRelease.await(5L, TimeUnit.SECONDS);
                            l.release(TIMEOUT_MS);
                            l.release(TIMEOUT_MS);
                        } catch (Throwable t1) {
                            workerErr.compareAndSet(null, t1);
                        } finally {
                            allReleased.countDown();
                        }
                    }
                }, "vessel-suite-lease-conc-" + i);
                t.start();
            }
            check(ready.await(5L, TimeUnit.SECONDS), "concurrent lease threads ready");
            go.countDown();
            check(allAcquired.await(5L, TimeUnit.SECONDS), "all 8 threads acquired leases");
            checkEq(1, initCount.get(), "exactly 1 thread initialized suite");
            checkEq(threads, suite.activeLeaseCount(), "activeLeaseCount=8 while all held");
            goRelease.countDown();
            check(allReleased.await(5L, TimeUnit.SECONDS), "all 8 threads released leases");
            check(workerErr.get() == null, "concurrent lease race threw no error: " + workerErr.get());
            check(!suite.isInitialized(), "suite stopped after all 8 leases released");
            checkEq(0, suite.activeLeaseCount(), "activeLeaseCount=0 after all 8 leases released");
            checkEq(0, countLiveThreads(prefix), "0 leaked IO workers after concurrent lease race");
        } finally {
            suite.resetForTest();
        }
    }

    private static void testTerrainGlSwapGuardAndConcurrentStatusJson() throws Exception {
        resetGlobals();
        final VesselSuite suite = newTestSuite(1, "terrain-guard");
        try {
            final StubTerrainGl glA = new StubTerrainGl();
            final StubTerrainGl glB = new StubTerrainGl();
            check(suite.initialize(HostAbi.MC_1_21_1, false), "init for terrain swap guard");
            VesselChunkRenderDriver driver = suite.chunkRenderDriver();
            suite.setTerrainGl(glA);
            // Replacing before any GL handles are allocated is allowed.
            suite.setTerrainGl(glB);
            check(suite.terrainGl() == glB && driver.gl() == glB, "swap allowed with 0 live handles");
            suite.setTerrainGl(glA);

            uploadSingleQuadSection(driver, 0, 0, 0, 0, 1L);
            check(!glA.buffers.isEmpty() && !glA.vaos.isEmpty(), "glA owns uploaded handles");

            // Re-attaching the exact same instance is allowed.
            suite.setTerrainGl(glA);
            check(suite.terrainGl() == glA, "re-attaching same glA succeeded");

            // Replacing A with B while live handles exist must throw without calling B.
            int bCallsBefore = glB.totalCalls;
            expectThrows(IllegalStateException.class, "setTerrainGl(B) rejected while glA holds live handles", new Runnable() {
                @Override
                public void run() {
                    suite.setTerrainGl(glB);
                }
            });
            check(suite.terrainGl() == glA && driver.gl() == glA, "glA remained attached after rejected swap");
            checkEq(bCallsBefore, glB.totalCalls, "glB touched zero times on rejected swap");

            // Even after unloading the dimension, sharedEboId remains live until destroy(A).
            suite.onWorldUnload(0);
            check(driver.sharedEboId() != 0, "sharedEboId stays live after onWorldUnload");
            expectThrows(IllegalStateException.class, "setTerrainGl(B) rejected while sharedEboId is live", new Runnable() {
                @Override
                public void run() {
                    suite.setTerrainGl(glB);
                }
            });

            // Destroying on owning context A clears live handles and permits swapping to B.
            driver.destroy(glA);
            check(glA.buffers.isEmpty() && glA.vaos.isEmpty(), "glA handles destroyed on owning context");
            suite.setTerrainGl(glB);
            check(suite.terrainGl() == glB && driver.gl() == glB, "swap to glB allowed after destroy(glA)");

            // Explicit detach to null retains owning backend glB while live handles exist.
            uploadSingleQuadSection(driver, 0, 0, 0, 0, 2L);
            expectThrows(IllegalStateException.class, "setTerrainGl(A) rejected while glB holds live handles", new Runnable() {
                @Override
                public void run() {
                    suite.setTerrainGl(glA);
                }
            });
            suite.setTerrainGl(null);
            check(suite.terrainGl() == null && driver.gl() == null, "explicit detach to null cleared gl");
            int aCallsBefore = glA.totalCalls;
            expectThrows(IllegalStateException.class, "setTerrainGl(A) still rejected after detach to null while glB owns live handles", new Runnable() {
                @Override
                public void run() {
                    suite.setTerrainGl(glA);
                }
            });
            check(suite.terrainGl() == null && driver.gl() == null, "gl remained null after rejected rebind to glA");
            checkEq(aCallsBefore, glA.totalCalls, "rejected rebind after detach touched glA zero times");
            // Re-attaching the owning backend glB is allowed while its handles remain live.
            suite.setTerrainGl(glB);
            check(suite.terrainGl() == glB && driver.gl() == glB, "rebind to owning glB allowed after detach");
            suite.setTerrainGl(null);
            // Clean up glB's allocated handles on glB before binding glA.
            driver.destroy(glB);
            check(glB.buffers.isEmpty() && glB.vaos.isEmpty(), "glB handles destroyed cleanly");
            checkEq(aCallsBefore, glA.totalCalls, "destroy(glB) touched glA zero times");
            suite.setTerrainGl(glA);
            check(suite.terrainGl() == glA && driver.gl() == glA, "rebind to glA allowed once glB handles destroyed");

            // Deterministic check: formatStatusJson() blocks behind in-flight onWorldUnload() instead of NPEing.
            for (int d = 0; d < 4; d++) {
                uploadSingleQuadSection(driver, d, 0, 0, 0, 10L + d);
            }
            final CountDownLatch inUnloadDelete = new CountDownLatch(1);
            final CountDownLatch exitUnloadDelete = new CountDownLatch(1);
            glA.onDeleteBuffers = new Runnable() {
                @Override
                public void run() {
                    if (inUnloadDelete.getCount() > 0L) {
                        inUnloadDelete.countDown();
                        try {
                            exitUnloadDelete.await(5L, TimeUnit.SECONDS);
                        } catch (InterruptedException e) {
                            Thread.currentThread().interrupt();
                        }
                    }
                }
            };
            Thread unloader = new Thread(new Runnable() {
                @Override
                public void run() {
                    suite.onWorldUnload(0);
                }
            }, "vessel-suite-world-unload");
            unloader.start();
            check(inUnloadDelete.await(3L, TimeUnit.SECONDS), "onWorldUnload entered deleteBuffers");

            final AtomicReference<String> blockedJson = new AtomicReference<String>();
            final AtomicReference<Throwable> blockedJsonErr = new AtomicReference<Throwable>();
            final AtomicBoolean blockedJsonDone = new AtomicBoolean(false);
            Thread blockedReader = new Thread(new Runnable() {
                @Override
                public void run() {
                    try {
                        blockedJson.set(suite.formatStatusJson());
                    } catch (Throwable t) {
                        blockedJsonErr.set(t);
                    } finally {
                        blockedJsonDone.set(true);
                    }
                }
            }, "vessel-suite-json-blocked");
            blockedReader.start();
            long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(2L);
            while (blockedReader.getState() != Thread.State.BLOCKED && System.nanoTime() < deadline) {
                Thread.yield();
            }
            check(blockedReader.getState() == Thread.State.BLOCKED, "formatStatusJson waits for in-flight onWorldUnload");
            check(!blockedJsonDone.get(), "formatStatusJson did not read driver mid-unload");
            exitUnloadDelete.countDown();
            unloader.join(3_000L);
            blockedReader.join(3_000L);
            glA.onDeleteBuffers = null;
            check(blockedJsonErr.get() == null, "blocked formatStatusJson threw no error: " + blockedJsonErr.get());
            Map<String, Object> afterUnload0 = asObject(StrictJsonParser.parse(blockedJson.get()));
            Map<String, Object> td0 = asObject(afterUnload0.get("terrain_driver"));
            checkEq(Long.valueOf(3L), td0.get("active_regions"), "formatStatusJson observed consistent 3 active_regions");

            // Concurrent formatStatusJson() vs unloading remaining dimensions and resource reloads.
            final AtomicBoolean stop = new AtomicBoolean(false);
            final AtomicReference<Throwable> jsonErr = new AtomicReference<Throwable>();
            final AtomicInteger jsonOk = new AtomicInteger();
            final CountDownLatch readerStarted = new CountDownLatch(1);
            final CountDownLatch firstRead = new CountDownLatch(1);
            Thread reader = new Thread(new Runnable() {
                @Override
                public void run() {
                    readerStarted.countDown();
                    try {
                        while (!stop.get()) {
                            try {
                                String raw = suite.formatStatusJson();
                                Map<String, Object> root = asObject(StrictJsonParser.parse(raw));
                                Map<String, Object> td = asObject(root.get("terrain_driver"));
                                if (((Long) td.get("active_regions")).longValue() < 0L) {
                                    throw new AssertionError("negative active_regions");
                                }
                                if (jsonOk.incrementAndGet() == 1) {
                                    firstRead.countDown();
                                }
                            } catch (Throwable t) {
                                jsonErr.compareAndSet(null, t);
                                stop.set(true);
                            }
                        }
                    } finally {
                        firstRead.countDown();
                    }
                }
            }, "vessel-suite-json-reader");
            reader.start();
            try {
                check(readerStarted.await(TIMEOUT_MS, TimeUnit.MILLISECONDS), "concurrent reader thread started");
                for (int d = 1; d < 4 && !stop.get(); d++) {
                    suite.onWorldUnload(d);
                    suite.onResourceReload();
                    Thread.yield();
                }
                for (int i = 0; i < 40 && !stop.get(); i++) {
                    suite.onResourceReload();
                    suite.onChunkUnload(0, i, i);
                    if ((i & 3) == 0) {
                        Thread.yield();
                    }
                }
                check(firstRead.await(TIMEOUT_MS, TimeUnit.MILLISECONDS), "concurrent reader completed at least one read");
            } finally {
                stop.set(true);
                reader.join(TIMEOUT_MS);
            }
            check(jsonErr.get() == null, "concurrent formatStatusJson threw no error: " + jsonErr.get());
            check(jsonOk.get() > 0, "concurrent formatStatusJson completed reads");
            check(suite.shutdown(TIMEOUT_MS), "shutdown after terrain swap/json test ok");

            // Verify chunkRenderDriver() and immediateBatcher() never return null while running or throw during shutdown/reinit.
            final AtomicBoolean raceStop = new AtomicBoolean(false);
            final AtomicReference<Throwable> raceErr = new AtomicReference<Throwable>();
            Thread getterThread = new Thread(new Runnable() {
                @Override
                public void run() {
                    while (!raceStop.get()) {
                        try {
                            suite.chunkRenderDriver();
                            suite.immediateBatcher();
                        } catch (Throwable t) {
                            raceErr.compareAndSet(null, t);
                            raceStop.set(true);
                        }
                    }
                }
            }, "vessel-suite-lazy-getter-race");
            getterThread.start();
            try {
                for (int i = 0; i < 30 && !raceStop.get(); i++) {
                    suite.initialize(HostAbi.MC_1_21_1, false);
                    suite.chunkRenderDriver();
                    suite.immediateBatcher();
                    suite.shutdown(TIMEOUT_MS);
                }
            } finally {
                raceStop.set(true);
                getterThread.join(3_000L);
            }
            check(raceErr.get() == null, "lazy getter shutdown/reinit race threw no error: " + raceErr.get());
        } finally {
            suite.resetForTest();
        }
    }

    private static void testTerrainGlOwningBackendRetainedAcrossDetach() {
        resetGlobals();
        final VesselSuite suite = newTestSuite(1, "terrain-owner-detach");
        try {
            final StubTerrainGl glA = new StubTerrainGl();
            final StubTerrainGl glB = new StubTerrainGl();
            check(suite.initialize(HostAbi.MC_1_21_1, false), "init for A->null->B test");
            suite.setTerrainGl(glA);
            VesselChunkRenderDriver driver = suite.chunkRenderDriver();
            uploadSingleQuadSection(driver, 0, 0, 0, 0, 1L);
            check(!glA.buffers.isEmpty() && !glA.vaos.isEmpty(), "glA allocated live handles");

            // A -> null -> B must be rejected without touching B.
            suite.setTerrainGl(null);
            check(suite.terrainGl() == null && driver.gl() == null, "detached to null");
            expectThrows(IllegalStateException.class, "A->null->B rejected while glA owns live handles", new Runnable() {
                @Override
                public void run() {
                    suite.setTerrainGl(glB);
                }
            });
            check(suite.terrainGl() == null && driver.gl() == null, "remained detached after A->null->B rejection");
            checkEq(0, glB.totalCalls, "glB touched zero times on A->null->B rejection");

            // Repeated setTerrainGl(null) must not clear retained owner A.
            suite.setTerrainGl(null);
            expectThrows(IllegalStateException.class, "A->null->null->B still rejected", new Runnable() {
                @Override
                public void run() {
                    suite.setTerrainGl(glB);
                }
            });
            checkEq(0, glB.totalCalls, "glB still touched zero times");

            // Shutdown while detached destroys live handles on owning backend A, not B.
            check(suite.shutdown(TIMEOUT_MS), "shutdown after A->null succeeded");
            check(glA.buffers.isEmpty() && glA.vaos.isEmpty(), "shutdown freed all glA handles after detach");
            checkEq(0, glB.totalCalls, "shutdown did not touch glB");

            // After shutdown, binding B on a fresh lifecycle works; destroying A after detach also allows B.
            check(suite.initialize(HostAbi.MC_1_21_1, false), "re-init after A->null shutdown");
            suite.setTerrainGl(glB);
            check(suite.terrainGl() == glB, "glB accepted on fresh lifecycle");
            VesselChunkRenderDriver driver2 = suite.chunkRenderDriver();
            suite.setTerrainGl(glA);
            uploadSingleQuadSection(driver2, 0, 1, 0, 1, 2L);
            suite.setTerrainGl(null);
            driver2.destroy(glA);
            check(glA.buffers.isEmpty() && glA.vaos.isEmpty(), "driver2.destroy(glA) freed handles");
            suite.setTerrainGl(glB);
            check(suite.terrainGl() == glB && driver2.gl() == glB, "glB accepted after A->null->destroy(A)");
            check(suite.shutdown(TIMEOUT_MS), "final shutdown for terrain owner test ok");
        } finally {
            suite.resetForTest();
        }
    }

    private static void testApplyConfigDoesNotDeadlockWithSetTerrainGl() throws Exception {
        resetGlobals();
        final VesselSuite suite = newTestSuite(1, "cfg-deadlock");
        final CountDownLatch inDriver = new CountDownLatch(1);
        final CountDownLatch inInvalidate = new CountDownLatch(1);
        final CountDownLatch allowDriverSetGl = new CountDownLatch(1);
        final AtomicBoolean applyResult = new AtomicBoolean(false);
        final AtomicBoolean delegateCalled = new AtomicBoolean(false);
        final AtomicInteger listenerEvents = new AtomicInteger(0);
        final AtomicReference<Throwable> errA = new AtomicReference<Throwable>();
        final AtomicReference<Throwable> errB = new AtomicReference<Throwable>();
        try {
            final StubTerrainGl glA = new StubTerrainGl();
            final StubTerrainGl glB = new StubTerrainGl();
            check(suite.initialize(HostAbi.MC_1_21_1, false), "init for applyConfig deadlock test");
            suite.registerSubsystem("cfg-dl-obs", new LifecycleListener() {
                @Override
                public void onConfigChanged(String key, String value, boolean bench, boolean mdi, boolean srv) {
                    listenerEvents.incrementAndGet();
                }
            });
            VesselPatchHooks.registerRenderFactorCache(new VesselPatchHooks.RenderFactorCache() {
                @Override
                public boolean shouldRecomputeLightmap(long envKey) {
                    return true;
                }

                @Override
                public boolean shouldRecomputeFog(long envKey) {
                    return true;
                }

                @Override
                public boolean shouldRecomputeSky(long envKey) {
                    return true;
                }

                @Override
                public void invalidateAll() {
                    delegateCalled.set(true);
                    inInvalidate.countDown();
                    // Wait for terrainDriverLock held by thread B; would deadlock if suite.lock were held.
                    suite.setTerrainGl(glB);
                }
            });

            Thread threadB = new Thread(new Runnable() {
                @Override
                public void run() {
                    try {
                        suite.withChunkRenderDriver(new Consumer<VesselChunkRenderDriver>() {
                            @Override
                            public void accept(VesselChunkRenderDriver driver) {
                                inDriver.countDown();
                                try {
                                    if (!allowDriverSetGl.await(5L, TimeUnit.SECONDS)) {
                                        throw new AssertionError("timed out waiting to call setTerrainGl(glA)");
                                    }
                                } catch (InterruptedException e) {
                                    Thread.currentThread().interrupt();
                                }
                                // Acquires suite.lock while holding terrainDriverLock.
                                suite.setTerrainGl(glA);
                            }
                        });
                    } catch (Throwable t) {
                        errB.set(t);
                    }
                }
            }, "vessel-suite-cfg-dl-b");

            Thread threadA = new Thread(new Runnable() {
                @Override
                public void run() {
                    try {
                        applyResult.set(suite.applyConfig(VesselConfigBridge.KEY_INVALIDATE_ALL, "true"));
                    } catch (Throwable t) {
                        errA.set(t);
                    }
                }
            }, "vessel-suite-cfg-dl-a");

            threadB.start();
            check(inDriver.await(3L, TimeUnit.SECONDS), "thread B acquired terrainDriverLock");
            threadA.start();
            check(inInvalidate.await(3L, TimeUnit.SECONDS), "thread A entered custom invalidateAll");
            long waitDeadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(2L);
            while (threadA.getState() != Thread.State.BLOCKED && System.nanoTime() < waitDeadline) {
                Thread.yield();
            }
            check(threadA.getState() == Thread.State.BLOCKED, "thread A waiting on terrainDriverLock inside invalidateAll");
            allowDriverSetGl.countDown();

            threadA.join(3_000L);
            threadB.join(3_000L);
            check(!threadA.isAlive(), "thread A finished without deadlock");
            check(!threadB.isAlive(), "thread B finished without deadlock");
            check(errA.get() == null, "thread A threw no error: " + errA.get());
            check(errB.get() == null, "thread B threw no error: " + errB.get());
            check(delegateCalled.get(), "custom RenderFactorCache.invalidateAll invoked");
            check(applyResult.get(), "applyConfig(invalidate_all) returned true");
            check(suite.terrainGl() == glB, "thread A's setTerrainGl(glB) applied after thread B exited");
            checkEq(1, listenerEvents.get(), "lifecycle listener notified after applyConfig");
        } finally {
            allowDriverSetGl.countDown();
            suite.resetForTest();
        }
    }

    private static void testImmediateBatcherOuterOperationAndExitDrain() throws Exception {
        resetGlobals();
        final VesselSuite suite = newTestSuite(1, "batcher-outer");
        try {
            final long key1 = RenderKey.pack(1, 1, 0, false, 0, 0);
            final long key2 = RenderKey.pack(2, 1, 0, false, 0, 0);
            final byte[] quad = new byte[64];

            // Stopped suite: outer helpers are safe no-ops and do not allocate a batcher.
            checkEq(0, suite.flushImmediateBatcher(), "flushImmediateBatcher returns 0 when stopped");
            check(!suite.flushImmediateBatcherForKey(key1), "flushImmediateBatcherForKey returns false when stopped");
            check(!suite.withImmediateBatcher(new Consumer<VesselImmediateBatcher>() {
                @Override
                public void accept(VesselImmediateBatcher b) {
                    throw new AssertionError("action must not run when stopped");
                }
            }), "withImmediateBatcher returns false when stopped");
            expectThrows(NullPointerException.class, "withImmediateBatcher(null) throws NPE", new Runnable() {
                @Override
                public void run() {
                    suite.withImmediateBatcher(null);
                }
            });

            // flushImmediateBatcher does not lazily create a batcher when none exists.
            check(suite.initialize(HostAbi.MC_1_21_1, false), "init for batcher outer test 1");
            checkEq(0, suite.flushImmediateBatcher(), "flushImmediateBatcher returns 0 before lazy creation");
            check(!suite.flushImmediateBatcherForKey(key1), "flushImmediateBatcherForKey returns false before lazy creation");
            Map<String, Object> beforeJson = asObject(StrictJsonParser.parse(suite.formatStatusJson()));
            check(beforeJson.get("immediate_batcher") == null, "flushImmediateBatcher did not lazily create batcher");

            // 1. Reentrant shutdown inside flushImmediateBatcher drains on outer exit with NO later boundary.
            final VesselImmediateBatcher batcher1 = suite.immediateBatcher();
            final AtomicBoolean reentrantRes1 = new AtomicBoolean(true);
            final AtomicBoolean destroyedMidFlush1 = new AtomicBoolean(true);
            suite.setImmediateBatchSink(new BatchFlushSink() {
                @Override
                public void flush(long renderKey, ByteBuffer vertices, int vertexCount, int quadCount) {
                    reentrantRes1.set(suite.shutdown(TIMEOUT_MS));
                    destroyedMidFlush1.set(batcher1.isDestroyed());
                }
            });
            batcher1.begin(key1);
            batcher1.emitQuad(quad, 0, quad.length);
            batcher1.end();
            checkEq(1, suite.flushImmediateBatcher(), "flushImmediateBatcher flushed 1 batch");
            check(!reentrantRes1.get(), "reentrant shutdown inside flushImmediateBatcher returned false");
            check(!destroyedMidFlush1.get(), "batcher1 stayed alive while inside sink.flush");
            check(!suite.isInitialized(), "suite stopped after reentrant shutdown in flushImmediateBatcher");
            check(suite.errorCount() >= 1L, "deferred batcher failure recorded on reentrant shutdown");
            check(batcher1.isDestroyed(), "batcher1 destroyed immediately on flushImmediateBatcher exit with no later boundary");

            // 2. Nested withImmediateBatcher + flushImmediateBatcher keeps batcher alive until outermost exit.
            suite.resetErrorsForTest();
            check(suite.initialize(HostAbi.MC_1_21_1, false), "init for nested batcher outer test");
            final VesselImmediateBatcher batcher2 = suite.immediateBatcher();
            final AtomicBoolean destroyedAfterInner = new AtomicBoolean(true);
            final AtomicBoolean reentrantRes2 = new AtomicBoolean(true);
            suite.setImmediateBatchSink(new BatchFlushSink() {
                @Override
                public void flush(long renderKey, ByteBuffer vertices, int vertexCount, int quadCount) {
                    reentrantRes2.set(suite.shutdown(TIMEOUT_MS));
                }
            });
            check(suite.withImmediateBatcher(new Consumer<VesselImmediateBatcher>() {
                @Override
                public void accept(VesselImmediateBatcher b) {
                    b.begin(key1);
                    b.emitQuad(quad, 0, quad.length);
                    b.end();
                    checkEq(1, suite.flushImmediateBatcher(), "nested flushImmediateBatcher flushed 1 batch");
                    destroyedAfterInner.set(b.isDestroyed());
                    // Still usable for bucket state inspection until outermost op exits.
                    checkEq(0, b.pendingDrawCount(), "bucket released before outer op exit");
                }
            }), "outer withImmediateBatcher executed");
            check(!reentrantRes2.get(), "nested reentrant shutdown returned false");
            check(!destroyedAfterInner.get(), "batcher2 stayed alive until outermost withImmediateBatcher exited");
            check(batcher2.isDestroyed(), "batcher2 destroyed immediately when outermost withImmediateBatcher exited");

            // 3. Cross-thread shutdown waits across the FULL outer op, even AFTER flushAll & releaseBucket finish.
            suite.resetErrorsForTest();
            check(suite.initialize(HostAbi.MC_1_21_1, false), "init for post-sink cross-thread shutdown test");
            final VesselImmediateBatcher batcher3 = suite.immediateBatcher();
            final CountDownLatch afterFlushReturned = new CountDownLatch(1);
            final CountDownLatch allowOuterExit = new CountDownLatch(1);
            final AtomicInteger sinkCount3 = new AtomicInteger(0);
            final AtomicReference<Throwable> workerErr3 = new AtomicReference<Throwable>();
            suite.setImmediateBatchSink(new BatchFlushSink() {
                @Override
                public void flush(long renderKey, ByteBuffer vertices, int vertexCount, int quadCount) {
                    sinkCount3.incrementAndGet();
                }
            });
            batcher3.begin(key1);
            batcher3.emitQuad(quad, 0, quad.length);
            batcher3.end();
            Thread outerThread = new Thread(new Runnable() {
                @Override
                public void run() {
                    try {
                        suite.withImmediateBatcher(new Consumer<VesselImmediateBatcher>() {
                            @Override
                            public void accept(VesselImmediateBatcher b) {
                                int flushed = b.flushAll();
                                if (flushed != 1 || b.pendingDrawCount() != 0) {
                                    throw new AssertionError("expected 1 flushed batch and 0 pending");
                                }
                                afterFlushReturned.countDown();
                                try {
                                    allowOuterExit.await(5L, TimeUnit.SECONDS);
                                } catch (InterruptedException e) {
                                    Thread.currentThread().interrupt();
                                }
                                if (b.isDestroyed()) {
                                    throw new AssertionError("batcher3 destroyed while outer op still active");
                                }
                            }
                        });
                    } catch (Throwable t) {
                        workerErr3.set(t);
                    }
                }
            }, "vessel-suite-batch-outer");
            outerThread.start();
            check(afterFlushReturned.await(3L, TimeUnit.SECONDS), "outer op finished flushAll and paused before exit");
            checkEq(1, sinkCount3.get(), "sink.flush already returned before closer started");

            final AtomicBoolean closerOk = new AtomicBoolean(false);
            final AtomicBoolean closerDone = new AtomicBoolean(false);
            Thread closer = new Thread(new Runnable() {
                @Override
                public void run() {
                    closerOk.set(suite.shutdown(TIMEOUT_MS));
                    closerDone.set(true);
                }
            }, "vessel-suite-batch-outer-close");
            closer.start();
            long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(2L);
            while (closer.getState() != Thread.State.TIMED_WAITING && System.nanoTime() < deadline) {
                Thread.yield();
            }
            check(closer.getState() == Thread.State.TIMED_WAITING, "closer waits even after sink returned until outer op exits");
            check(!closerDone.get() && !batcher3.isDestroyed(), "batcher3 not destroyed while outer op active");
            allowOuterExit.countDown();
            outerThread.join(3_000L);
            closer.join(3_000L);
            check(workerErr3.get() == null, "outer batcher thread threw no error: " + workerErr3.get());
            check(closerDone.get() && closerOk.get(), "closer completed with true after outer op exit");
            check(batcher3.isDestroyed(), "batcher3 destroyed once outer op exited");

            // 4. Cross-thread shutdown(0) during outer op defers destruction, and outer op exit drains it.
            suite.resetErrorsForTest();
            check(suite.initialize(HostAbi.MC_1_21_1, false), "init for zero-timeout deferred drain test");
            final VesselImmediateBatcher batcher4 = suite.immediateBatcher();
            final CountDownLatch inOuter4 = new CountDownLatch(1);
            final CountDownLatch exitOuter4 = new CountDownLatch(1);
            Thread outer4 = new Thread(new Runnable() {
                @Override
                public void run() {
                    suite.withImmediateBatcher(new Consumer<VesselImmediateBatcher>() {
                        @Override
                        public void accept(VesselImmediateBatcher b) {
                            inOuter4.countDown();
                            try {
                                exitOuter4.await(5L, TimeUnit.SECONDS);
                            } catch (InterruptedException e) {
                                Thread.currentThread().interrupt();
                            }
                        }
                    });
                }
            }, "vessel-suite-batch-outer4");
            outer4.start();
            check(inOuter4.await(3L, TimeUnit.SECONDS), "outer4 active");
            check(!suite.shutdown(0L), "shutdown(0) returns false while outer4 holds batcher4");
            check(!batcher4.isDestroyed(), "batcher4 still alive while outer4 holds it");
            exitOuter4.countDown();
            outer4.join(3_000L);
            check(batcher4.isDestroyed(), "batcher4 drained immediately on outer4 exit with no later boundary");

            // 5. flushImmediateBatcherForKey flushes only the target key and drains on reentrant shutdown.
            suite.resetErrorsForTest();
            check(suite.initialize(HostAbi.MC_1_21_1, false), "init for flushForKey outer test");
            final VesselImmediateBatcher batcher5 = suite.immediateBatcher();
            final AtomicInteger flushedKeys5 = new AtomicInteger(0);
            suite.setImmediateBatchSink(new BatchFlushSink() {
                @Override
                public void flush(long renderKey, ByteBuffer vertices, int vertexCount, int quadCount) {
                    flushedKeys5.incrementAndGet();
                    suite.shutdown(TIMEOUT_MS);
                }
            });
            batcher5.begin(key1);
            batcher5.emitQuad(quad, 0, quad.length, 0f, 0f, 5f, 5f);
            batcher5.end();
            batcher5.begin(key2);
            batcher5.emitQuad(quad, 0, quad.length, 20f, 0f, 25f, 5f);
            batcher5.end();
            check(suite.flushImmediateBatcherForKey(key1), "flushImmediateBatcherForKey flushed key1");
            checkEq(1, flushedKeys5.get(), "only key1 flushed");
            check(batcher5.isDestroyed(), "batcher5 destroyed on flushImmediateBatcherForKey exit");
        } finally {
            suite.resetForTest();
        }
    }

    private static void testStartingStateBlocksConcurrentWaitersRejectsReentrantAndRollsBack() throws Exception {
        resetGlobals();
        final String prefix = TEST_THREAD_PREFIX + "starting-";
        final VesselSuite suite = new VesselSuite(1, prefix);
        final CountDownLatch enteredStart1 = new CountDownLatch(1);
        final CountDownLatch releaseStart1 = new CountDownLatch(1);
        try {
            // 1. Acquire blocks in STATE_STARTING; reentrant calls throw; concurrent acquire & initialize wait;
            //    VME rolls back completely before waking waiters so one waiter starts a clean suite.
            final AtomicBoolean reentrantAcqRejected = new AtomicBoolean(false);
            final AtomicBoolean reentrantInitRejected = new AtomicBoolean(false);
            final AtomicBoolean reentrantShutRejected = new AtomicBoolean(false);
            final AtomicBoolean initFalseWhileStarting = new AtomicBoolean(false);
            final AtomicBoolean leasesZeroWhileStarting = new AtomicBoolean(false);
            final AtomicBoolean jsonStoppedWhileStarting = new AtomicBoolean(false);
            final AtomicReference<VesselPatchHooks.FramePacer> abortedPacer =
                new AtomicReference<VesselPatchHooks.FramePacer>();
            final AtomicBoolean shouldThrow = new AtomicBoolean(true);

            suite.registerSubsystem("start-gate", new LifecycleListener() {
                @Override
                public void onConfigChanged(String key, String value, boolean bench, boolean mdi, boolean srv) {
                    if (!shouldThrow.compareAndSet(true, false)) {
                        return;
                    }
                    initFalseWhileStarting.set(!suite.isInitialized());
                    leasesZeroWhileStarting.set(suite.activeLeaseCount() == 0);
                    abortedPacer.set(VesselPatchHooks.framePacer());
                    Map<String, Object> snap = asObject(StrictJsonParser.parse(suite.formatStatusJson()));
                    jsonStoppedWhileStarting.set(
                        Boolean.FALSE.equals(snap.get("initialized"))
                            && Long.valueOf(0L).equals(snap.get("active_leases"))
                            && snap.get("pacer") == null
                            && snap.containsKey("light_engine") && snap.get("light_engine") == null
                            && snap.containsKey("server_accel") && snap.get("server_accel") == null
                            && suite.lightEngine() == null
                            && suite.serverAccel() == null
                    );
                    try {
                        suite.acquire(HostAbi.MC_1_21_1, false);
                    } catch (IllegalStateException expected) {
                        reentrantAcqRejected.set(true);
                    }
                    try {
                        suite.initialize(HostAbi.MC_1_21_1, false);
                    } catch (IllegalStateException expected) {
                        reentrantInitRejected.set(true);
                    }
                    try {
                        suite.shutdown(TIMEOUT_MS);
                    } catch (IllegalStateException expected) {
                        reentrantShutRejected.set(true);
                    }
                    enteredStart1.countDown();
                    try {
                        releaseStart1.await(5L, TimeUnit.SECONDS);
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                    }
                    throw new StackOverflowError("synthetic-starting-vme");
                }
            });

            final AtomicReference<Throwable> threadAErr = new AtomicReference<Throwable>();
            final AtomicReference<Lease> leaseARef = new AtomicReference<Lease>();
            Thread threadA = new Thread(new Runnable() {
                @Override
                public void run() {
                    try {
                        leaseARef.set(suite.acquire(HostAbi.MC_1_21_1, true));
                    } catch (Throwable t) {
                        threadAErr.set(t);
                    }
                }
            }, "vessel-suite-start-a");
            threadA.start();
            check(enteredStart1.await(3L, TimeUnit.SECONDS), "thread A entered initial onConfigChanged");
            check(!suite.shutdown(0L), "concurrent shutdown(0) returns false while STATE_STARTING");

            final AtomicReference<Lease> leaseBRef = new AtomicReference<Lease>();
            final AtomicReference<Throwable> threadBErr = new AtomicReference<Throwable>();
            final AtomicBoolean threadBDone = new AtomicBoolean(false);
            Thread threadB = new Thread(new Runnable() {
                @Override
                public void run() {
                    try {
                        leaseBRef.set(suite.acquire(HostAbi.MC_26_1_2, false));
                    } catch (Throwable t) {
                        threadBErr.set(t);
                    } finally {
                        threadBDone.set(true);
                    }
                }
            }, "vessel-suite-start-b");

            final AtomicBoolean initCResult = new AtomicBoolean(false);
            final AtomicReference<Throwable> threadCErr = new AtomicReference<Throwable>();
            final AtomicBoolean threadCDone = new AtomicBoolean(false);
            Thread threadC = new Thread(new Runnable() {
                @Override
                public void run() {
                    try {
                        initCResult.set(suite.initialize(HostAbi.MC_1_7_10, false));
                    } catch (Throwable t) {
                        threadCErr.set(t);
                    } finally {
                        threadCDone.set(true);
                    }
                }
            }, "vessel-suite-start-c");

            threadB.start();
            threadC.start();
            long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(2L);
            while ((threadB.getState() != Thread.State.WAITING || threadC.getState() != Thread.State.WAITING)
                && System.nanoTime() < deadline) {
                Thread.yield();
            }
            check(threadB.getState() == Thread.State.WAITING, "concurrent acquire waits in STATE_STARTING");
            check(threadC.getState() == Thread.State.WAITING, "concurrent initialize waits in STATE_STARTING");
            check(!threadBDone.get() && !threadCDone.get(), "neither waiter returned during STATE_STARTING");

            releaseStart1.countDown();
            threadA.join(3_000L);
            threadB.join(3_000L);
            threadC.join(3_000L);
            check(threadAErr.get() instanceof StackOverflowError, "thread A propagated StackOverflowError");
            check(leaseARef.get() == null, "thread A returned no lease on VME");
            check(initFalseWhileStarting.get(), "isInitialized() was false during STATE_STARTING");
            check(leasesZeroWhileStarting.get(), "activeLeaseCount() was 0 during STATE_STARTING");
            check(jsonStoppedWhileStarting.get(), "formatStatusJson reported stopped with null pacer during STATE_STARTING");
            check(reentrantAcqRejected.get(), "reentrant acquire rejected on startingThread");
            check(reentrantInitRejected.get(), "reentrant initialize rejected on startingThread");
            check(reentrantShutRejected.get(), "reentrant shutdown rejected on startingThread");
            check(threadBErr.get() == null, "thread B threw no error: " + threadBErr.get());
            check(threadCErr.get() == null, "thread C threw no error: " + threadCErr.get());
            Lease leaseB = leaseBRef.get();
            check(leaseB != null, "thread B obtained lease after A rolled back");
            check(leaseB.didInitialize() ^ initCResult.get(), "exactly one waiter initialized after A rolled back");
            checkEq(leaseB.didInitialize() ? 1 : 2, suite.activeLeaseCount(), "activeLeaseCount matches waiter winner");
            check(VesselPatchHooks.framePacer() != null && VesselPatchHooks.framePacer() != abortedPacer.get(),
                "fresh framePacer created after A rolled back");
            checkEq(0, countLiveThreads(prefix), "thread A eager IO pool was rolled back with 0 leaked workers");
            check(suite.shutdown(TIMEOUT_MS), "shutdown after waiter recovery ok");
            checkEq(0, suite.activeLeaseCount(), "activeLeaseCount=0 after shutdown");

            // 2. Legacy initialize() alone rolls back cleanly on VirtualMachineError.
            suite.registerSubsystem("legacy-vme", new LifecycleListener() {
                @Override
                public void onConfigChanged(String key, String value, boolean bench, boolean mdi, boolean srv) {
                    throw new StackOverflowError("synthetic-legacy-init-vme");
                }
            });
            expectThrows(StackOverflowError.class, "legacy initialize propagates VME", new Runnable() {
                @Override
                public void run() {
                    suite.initialize(HostAbi.MC_1_21_1, true);
                }
            });
            check(!suite.isInitialized(), "legacy initialize rolled back to stopped on VME");
            checkEq(0, suite.activeLeaseCount(), "legacy initialize reset refCount=0 on VME");
            check(VesselPatchHooks.framePacer() == null, "legacy initialize cleared framePacer on VME");
            check(VesselPatchHooks.renderFactorCache() == null, "legacy initialize cleared renderFactorCache on VME");
            check(VesselPatchHooks.quadInterner() == null, "legacy initialize cleared quadInterner on VME");
            check(suite.renderGateAdapter() == null, "legacy initialize cleared renderGateAdapter on VME");
            checkEq(0, countLiveThreads(prefix), "legacy initialize leaked 0 IO workers on VME");

            // 3. Legacy initialize() rolls back cleanly on ThreadDeath as well.
            suite.registerSubsystem("legacy-td", new LifecycleListener() {
                @Override
                public void onConfigChanged(String key, String value, boolean bench, boolean mdi, boolean srv) {
                    throw new ThreadDeath();
                }
            });
            expectThrows(ThreadDeath.class, "legacy initialize propagates ThreadDeath", new Runnable() {
                @Override
                public void run() {
                    suite.initialize(HostAbi.MC_1_21_1, true);
                }
            });
            check(!suite.isInitialized(), "legacy initialize rolled back to stopped on ThreadDeath");
            checkEq(0, suite.activeLeaseCount(), "legacy initialize reset refCount=0 on ThreadDeath");
            checkEq(0, countLiveThreads(prefix), "legacy initialize leaked 0 IO workers on ThreadDeath");

            // 4. Clean STATE_STARTING completion wakes concurrent acquire and concurrent shutdown.
            final CountDownLatch enteredStart2 = new CountDownLatch(1);
            final CountDownLatch releaseStart2 = new CountDownLatch(1);
            suite.registerSubsystem("start-ok-gate", new LifecycleListener() {
                @Override
                public void onConfigChanged(String key, String value, boolean bench, boolean mdi, boolean srv) {
                    if (key == null) {
                        enteredStart2.countDown();
                        try {
                            releaseStart2.await(5L, TimeUnit.SECONDS);
                        } catch (InterruptedException e) {
                            Thread.currentThread().interrupt();
                        }
                    }
                }
            });
            final AtomicReference<Lease> okLease1 = new AtomicReference<Lease>();
            final AtomicReference<Lease> okLease2 = new AtomicReference<Lease>();
            Thread starter2 = new Thread(new Runnable() {
                @Override
                public void run() {
                    okLease1.set(suite.acquire(HostAbi.MC_1_21_1, false));
                }
            }, "vessel-suite-start-ok1");
            starter2.start();
            check(enteredStart2.await(3L, TimeUnit.SECONDS), "starter2 entered initial onConfigChanged");
            Thread waiter2 = new Thread(new Runnable() {
                @Override
                public void run() {
                    okLease2.set(suite.acquire(HostAbi.MC_26_1_2, false));
                }
            }, "vessel-suite-start-ok2");
            waiter2.start();
            long dl2 = System.nanoTime() + TimeUnit.SECONDS.toNanos(2L);
            while (waiter2.getState() != Thread.State.WAITING && System.nanoTime() < dl2) {
                Thread.yield();
            }
            check(waiter2.getState() == Thread.State.WAITING, "waiter2 waits during clean STATE_STARTING");
            releaseStart2.countDown();
            starter2.join(3_000L);
            waiter2.join(3_000L);
            check(okLease1.get() != null && okLease1.get().didInitialize(), "starter2 initialized suite");
            check(okLease2.get() != null && !okLease2.get().didInitialize(), "waiter2 attached to started suite");
            checkEq(2, suite.activeLeaseCount(), "activeLeaseCount=2 after starter2 and waiter2");
            okLease1.get().close();
            okLease2.get().close();
            check(!suite.isInitialized() && suite.activeLeaseCount() == 0, "both leases closed cleanly");

            // 5. Concurrent shutdown(TIMEOUT_MS) waits until STATE_STARTING completes, then shuts down.
            final CountDownLatch enteredStart3 = new CountDownLatch(1);
            final CountDownLatch releaseStart3 = new CountDownLatch(1);
            suite.registerSubsystem("start-shut-gate", new LifecycleListener() {
                @Override
                public void onConfigChanged(String key, String value, boolean bench, boolean mdi, boolean srv) {
                    if (key == null) {
                        enteredStart3.countDown();
                        try {
                            releaseStart3.await(5L, TimeUnit.SECONDS);
                        } catch (InterruptedException e) {
                            Thread.currentThread().interrupt();
                        }
                    }
                }
            });
            Thread starter3 = new Thread(new Runnable() {
                @Override
                public void run() {
                    suite.initialize(HostAbi.MC_1_21_1, false);
                }
            }, "vessel-suite-start-ok3");
            starter3.start();
            check(enteredStart3.await(3L, TimeUnit.SECONDS), "starter3 entered initial onConfigChanged");
            final AtomicBoolean shutWaitDone = new AtomicBoolean(false);
            final AtomicBoolean shutWaitOk = new AtomicBoolean(false);
            Thread shutWaiter = new Thread(new Runnable() {
                @Override
                public void run() {
                    shutWaitOk.set(suite.shutdown(TIMEOUT_MS));
                    shutWaitDone.set(true);
                }
            }, "vessel-suite-start-shut-wait");
            shutWaiter.start();
            long dl3 = System.nanoTime() + TimeUnit.SECONDS.toNanos(2L);
            while (shutWaiter.getState() != Thread.State.TIMED_WAITING && System.nanoTime() < dl3) {
                Thread.yield();
            }
            check(shutWaiter.getState() == Thread.State.TIMED_WAITING, "shutdown(timeout) waits during STATE_STARTING");
            check(!shutWaitDone.get(), "shutdown(timeout) did not return before STATE_STARTING finished");
            releaseStart3.countDown();
            starter3.join(3_000L);
            shutWaiter.join(3_000L);
            check(shutWaitDone.get() && shutWaitOk.get(), "shutdown(timeout) succeeded after STATE_STARTING completed");
            check(!suite.isInitialized() && suite.activeLeaseCount() == 0, "suite stopped after deferred shutdown");
        } finally {
            releaseStart1.countDown();
            suite.resetForTest();
        }
    }

    private static void testTerrainDriverSnapshotGuardAndWithChunkRenderDriver() throws Exception {
        resetGlobals();
        final VesselSuite suite = newTestSuite(1, "terrain-snap-guard");
        try {
            // Stopped suite: withChunkRenderDriver returns false and rejects null.
            check(!suite.withChunkRenderDriver(new Consumer<VesselChunkRenderDriver>() {
                @Override
                public void accept(VesselChunkRenderDriver d) {
                    throw new AssertionError("must not run when stopped");
                }
            }), "withChunkRenderDriver returns false when stopped");
            expectThrows(NullPointerException.class, "withChunkRenderDriver(null) throws NPE", new Runnable() {
                @Override
                public void run() {
                    suite.withChunkRenderDriver(null);
                }
            });

            final StubTerrainGl gl = new StubTerrainGl();
            suite.setTerrainGl(gl);
            check(suite.initialize(HostAbi.MC_1_21_1, false), "init for terrain snapshot guard test");

            // 1. Deterministic: formatStatusJson blocks behind withChunkRenderDriver upload.
            final CountDownLatch inUpload = new CountDownLatch(1);
            final CountDownLatch allowFinish = new CountDownLatch(1);
            final AtomicReference<Throwable> upErr = new AtomicReference<Throwable>();
            Thread uploader = new Thread(new Runnable() {
                @Override
                public void run() {
                    try {
                        suite.withChunkRenderDriver(new Consumer<VesselChunkRenderDriver>() {
                            @Override
                            public void accept(VesselChunkRenderDriver d) {
                                uploadSingleQuadSection(d, 0, 0, 0, 0, 1L);
                                inUpload.countDown();
                                try {
                                    allowFinish.await(5L, TimeUnit.SECONDS);
                                } catch (InterruptedException e) {
                                    Thread.currentThread().interrupt();
                                }
                            }
                        });
                    } catch (Throwable t) {
                        upErr.set(t);
                    }
                }
            }, "vessel-suite-terrain-up");
            uploader.start();
            check(inUpload.await(3L, TimeUnit.SECONDS), "withChunkRenderDriver active");

            final AtomicReference<String> blockedJson = new AtomicReference<String>();
            final AtomicBoolean readerDone = new AtomicBoolean(false);
            Thread reader = new Thread(new Runnable() {
                @Override
                public void run() {
                    blockedJson.set(suite.formatStatusJson());
                    readerDone.set(true);
                }
            }, "vessel-suite-terrain-rd");
            reader.start();
            long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(2L);
            while (reader.getState() != Thread.State.BLOCKED && System.nanoTime() < deadline) {
                Thread.yield();
            }
            check(reader.getState() == Thread.State.BLOCKED, "formatStatusJson blocks on withChunkRenderDriver");
            check(!readerDone.get(), "formatStatusJson did not return mid-upload");
            allowFinish.countDown();
            uploader.join(3_000L);
            reader.join(3_000L);
            check(upErr.get() == null, "withChunkRenderDriver threw no error: " + upErr.get());
            Map<String, Object> root = asObject(StrictJsonParser.parse(blockedJson.get()));
            Map<String, Object> td = asObject(root.get("terrain_driver"));
            checkEq(Long.valueOf(1L), td.get("active_regions"), "formatStatusJson saw 1 active_region after upload");
            checkEq(0L, suite.errorCount(), "0 errors on serialized withChunkRenderDriver upload");

            // 2. Concurrent direct uploadSection/onWorldUnload (bypassing terrainDriverLock) vs formatStatusJson
            //    must never propagate NPE/AIOOBE or emit invalid JSON.
            final VesselChunkRenderDriver driver = suite.chunkRenderDriver();
            final AtomicBoolean stop = new AtomicBoolean(false);
            final AtomicReference<Throwable> stressErr = new AtomicReference<Throwable>();
            final AtomicInteger reads = new AtomicInteger(0);
            final CountDownLatch stressStarted = new CountDownLatch(1);
            final CountDownLatch stressFirstRead = new CountDownLatch(1);
            Thread stressReader = new Thread(new Runnable() {
                @Override
                public void run() {
                    stressStarted.countDown();
                    try {
                        while (!stop.get()) {
                            try {
                                String raw = suite.formatStatusJson();
                                asObject(StrictJsonParser.parse(raw));
                                if (reads.incrementAndGet() == 1) {
                                    stressFirstRead.countDown();
                                }
                            } catch (Throwable t) {
                                stressErr.compareAndSet(null, t);
                                stop.set(true);
                            }
                        }
                    } finally {
                        stressFirstRead.countDown();
                    }
                }
            }, "vessel-suite-terrain-stress-rd");
            stressReader.start();
            try {
                check(stressStarted.await(TIMEOUT_MS, TimeUnit.MILLISECONDS), "stress reader thread started");
                long gen = 10L;
                for (int round = 0; round < 20 && !stop.get(); round++) {
                    for (int d = 0; d < 16 && !stop.get(); d++) {
                        uploadSingleQuadSection(driver, d, 0, 0, 0, gen++);
                    }
                    for (int d = 0; d < 16 && !stop.get(); d++) {
                        driver.onWorldUnload(d, gl);
                    }
                    Thread.yield();
                }
                check(stressFirstRead.await(TIMEOUT_MS, TimeUnit.MILLISECONDS), "stress reader completed at least one read");
            } finally {
                stop.set(true);
                stressReader.join(TIMEOUT_MS);
            }
            check(stressErr.get() == null, "concurrent direct uploadSection vs formatStatusJson threw no error: " + stressErr.get());
            check(reads.get() > 0, "stress formatStatusJson completed reads");
            check(suite.shutdown(TIMEOUT_MS), "shutdown after terrain snapshot guard test ok");
        } finally {
            suite.resetForTest();
        }
    }
    private static void testShutdownFinallyHooksAndDeferredBatcherDestroy() throws Exception {
        resetGlobals();
        final VesselSuite suite = newTestSuite(1, "shut-finally");
        try {
            // 1. VesselPatchHooks.onShutdown() still runs when a listener throws VirtualMachineError.
            check(suite.initialize(HostAbi.MC_1_21_1, false), "init for VME hook test");
            check(suite.applyConfig(VesselConfigBridge.KEY_PROFILE, VesselConfigBridge.PROFILE_BALANCED), "enable hooks before VME");
            check(VesselPatchHooks.ENABLED && VesselPatchHooks.framePacer() != null, "hooks active before VME");
            suite.registerSubsystem("vme-hook-boom", new LifecycleListener() {
                @Override
                public void onShutdown() {
                    throw new StackOverflowError("synthetic-hook-vme");
                }
            });
            expectThrows(StackOverflowError.class, "shutdown propagates listener VME", new Runnable() {
                @Override
                public void run() {
                    suite.shutdown(TIMEOUT_MS);
                }
            });
            check(!suite.isInitialized(), "suite stopped after listener VME");
            checkEq(0, suite.activeLeaseCount(), "activeLeaseCount=0 after listener VME");
            check(!VesselPatchHooks.ENABLED, "VesselPatchHooks disabled in finally despite listener VME");
            check(VesselPatchHooks.framePacer() == null, "framePacer cleared in finally despite listener VME");
            check(VesselPatchHooks.renderFactorCache() == null, "renderFactorCache cleared in finally despite listener VME");
            check(VesselPatchHooks.quadInterner() == null, "quadInterner cleared in finally despite listener VME");

            // 2. Reentrant shutdown inside BatchFlushSink.flush defers batcher.destroy() instead of leaking it.
            suite.resetErrorsForTest();
            check(suite.initialize(HostAbi.MC_1_21_1, false), "init for deferred batcher test");
            final VesselImmediateBatcher batcher = suite.immediateBatcher();
            final AtomicBoolean reentrantShutResult = new AtomicBoolean(true);
            final AtomicBoolean batcherDestroyedMidFlush = new AtomicBoolean(true);
            suite.setImmediateBatchSink(new BatchFlushSink() {
                @Override
                public void flush(long renderKey, ByteBuffer vertices, int vertexCount, int quadCount) {
                    reentrantShutResult.set(suite.shutdown(TIMEOUT_MS));
                    batcherDestroyedMidFlush.set(batcher.isDestroyed());
                }
            });
            long key = RenderKey.pack(1, 1, 0, false, 0, 0);
            byte[] quad = new byte[64];
            batcher.begin(key);
            batcher.emitQuad(quad, 0, quad.length);
            batcher.end();
            checkEq(1, batcher.flushAll(), "flushAll dispatched 1 batch");
            check(!reentrantShutResult.get(), "reentrant shutdown returns false while batcher destroy is deferred");
            check(!batcherDestroyedMidFlush.get(), "batcher cannot be destroyed mid-flush");
            check(!suite.isInitialized(), "suite stopped despite deferred batcher");
            check(suite.errorCount() >= 1L, "deferred batcher IllegalStateException recorded");
            // Next shutdown (or lifecycle boundary) drains and destroys the deferred batcher.
            check(suite.shutdown(TIMEOUT_MS), "follow-up shutdown drains deferred batcher");
            check(batcher.isDestroyed(), "deferred batcher destroyed after flush unwound");

            // 3. Cross-thread shutdown waits for active flush and destroys batcher cleanly.
            suite.resetErrorsForTest();
            check(suite.initialize(HostAbi.MC_1_21_1, false), "init for cross-thread batcher test");
            final VesselImmediateBatcher batcher2 = suite.immediateBatcher();
            final CountDownLatch inFlush = new CountDownLatch(1);
            final CountDownLatch exitFlush = new CountDownLatch(1);
            suite.setImmediateBatchSink(new BatchFlushSink() {
                @Override
                public void flush(long renderKey, ByteBuffer vertices, int vertexCount, int quadCount) {
                    inFlush.countDown();
                    try {
                        exitFlush.await(5L, TimeUnit.SECONDS);
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                    }
                }
            });
            batcher2.begin(key);
            batcher2.emitQuad(quad, 0, quad.length);
            batcher2.end();
            Thread flusher = new Thread(new Runnable() {
                @Override
                public void run() {
                    batcher2.flushAll();
                }
            }, "vessel-suite-batch-flush");
            flusher.start();
            check(inFlush.await(3L, TimeUnit.SECONDS), "flusher entered sink.flush");
            final AtomicBoolean crossShutOk = new AtomicBoolean(false);
            Thread closer = new Thread(new Runnable() {
                @Override
                public void run() {
                    crossShutOk.set(suite.shutdown(TIMEOUT_MS));
                }
            }, "vessel-suite-batch-close");
            closer.start();
            long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(2L);
            while (closer.getState() != Thread.State.TIMED_WAITING && System.nanoTime() < deadline) {
                Thread.yield();
            }
            check(closer.getState() == Thread.State.TIMED_WAITING, "cross-thread shutdown waits for active flush");
            exitFlush.countDown();
            flusher.join(3_000L);
            closer.join(3_000L);
            check(crossShutOk.get(), "cross-thread shutdown returned true once flush completed");
            check(batcher2.isDestroyed(), "batcher2 destroyed cleanly after cross-thread flush");

            // 4. Failing driver.destroy() on shutdown is recorded without blocking batcher/interner cleanup.
            suite.resetErrorsForTest();
            StubTerrainGl failingGl = new StubTerrainGl();
            suite.setTerrainGl(failingGl);
            check(suite.initialize(HostAbi.MC_1_21_1, false), "init for failing driver destroy test");
            VesselChunkRenderDriver driver = suite.chunkRenderDriver();
            VesselMemoryInterner mem = suite.memoryInterner();
            VesselImmediateBatcher batcher3 = suite.immediateBatcher();
            uploadSingleQuadSection(driver, 0, 0, 0, 0, 3L);
            failingGl.throwOnDeleteBuffersOnce = true;
            check(suite.shutdown(TIMEOUT_MS), "shutdown completed despite driver.destroy failure");
            checkEq("onShutdown:VesselChunkRenderDriver", suite.lastErrorSource(), "driver.destroy failure recorded");
            check(mem.isShutdown(), "memoryInterner still shut down after driver.destroy failure");
            check(batcher3.isDestroyed(), "batcher3 still destroyed after driver.destroy failure");
            check(!suite.isInitialized(), "suite stopped after driver.destroy failure");
        } finally {
            suite.resetForTest();
        }
    }

    private static void uploadSingleQuadSectionWithGl(
        VesselChunkRenderDriver driver,
        TerrainGl targetGl,
        int dim,
        int sx,
        int sy,
        int sz,
        long gen
    ) {
        int[] first = new int[VesselChunkRenderDriver.BUCKET_COUNT];
        int[] count = new int[VesselChunkRenderDriver.BUCKET_COUNT];
        count[VesselChunkRenderDriver.bucketIndex(VesselChunkRenderDriver.PASS_SOLID, 0)] = 4;
        ByteBuffer verts = ByteBuffer.allocateDirect(4 * VesselChunkRenderDriver.VERTEX_BYTES)
            .order(ByteOrder.LITTLE_ENDIAN);
        check(
            driver.uploadSection(
                targetGl, dim, sx, sy, sz, gen, verts, first, count, VesselChunkRenderDriver.CAVE_VIS_ALL
            ),
            "uploadSingleQuadSectionWithGl(" + dim + "," + sx + "," + sy + "," + sz + ")"
        );
    }

    private static final class SimpleLightStore implements SectionLightStore {
        private final Map<Long, byte[]> arrays = new HashMap<Long, byte[]>();
        private final Map<Long, Integer> emissions = new HashMap<Long, Integer>();
        private final Map<Long, Integer> opacities = new HashMap<Long, Integer>();

        private static long secKey(boolean isSky, int sx, int sy, int sz) {
            return (isSky ? (1L << 63) : 0L)
                | (((long) (sx & 0xFFFFF)) << 40)
                | (((long) (sy & 0xFFFFF)) << 20)
                | ((long) (sz & 0xFFFFF));
        }

        private static long blkKey(int wx, int wy, int wz) {
            return (((long) (wx & 0x1FFFFF)) << 42)
                | (((long) (wy & 0xFFFFF)) << 22)
                | ((long) (wz & 0x3FFFFF));
        }

        void setEmission(int wx, int wy, int wz, int level) {
            emissions.put(Long.valueOf(blkKey(wx, wy, wz)), Integer.valueOf(level));
        }

        void setOpacity(int wx, int wy, int wz, int opacity) {
            opacities.put(Long.valueOf(blkKey(wx, wy, wz)), Integer.valueOf(opacity));
        }

        @Override
        public byte[] getLightArray(boolean isSky, int sx, int sy, int sz) {
            return arrays.get(Long.valueOf(secKey(isSky, sx, sy, sz)));
        }

        @Override
        public byte[] getOrCreateLightArray(boolean isSky, int sx, int sy, int sz, int fillLevel) {
            Long key = Long.valueOf(secKey(isSky, sx, sy, sz));
            byte[] existing = arrays.get(key);
            if (existing != null) {
                return existing;
            }
            byte[] created = new byte[VesselLightEngine.NIBBLE_ARRAY_BYTES];
            if (fillLevel != 0) {
                VesselLightEngine.fillNibble(created, fillLevel);
            }
            arrays.put(key, created);
            return created;
        }

        @Override
        public int getBlockEmission(int wx, int wy, int wz) {
            Integer v = emissions.get(Long.valueOf(blkKey(wx, wy, wz)));
            return v != null ? v.intValue() : 0;
        }

        @Override
        public int getBlockOpacity(int wx, int wy, int wz) {
            Integer v = opacities.get(Long.valueOf(blkKey(wx, wy, wz)));
            return v != null ? v.intValue() : 0;
        }
    }

    private static void testLightEngineAndServerAccelLifecycleAndJson() throws Exception {
        resetGlobals();
        final VesselSuite suite = newTestSuite(1, "le-sa");
        try {
            // Version-aware light engine sizing (1.7.10 vs 1.21.1 vs 26.1.2).
            check(suite.initialize(HostAbi.MC_1_7_10, false), "init 1.7.10 for light engine sizing");
            VesselLightEngine le17 = suite.lightEngine();
            check(le17 != null, "1.7.10 lightEngine non-null");
            checkEq(0, le17.minWorldSectionY(), "1.7.10 lightEngine minWorldSectionY=0");
            checkEq(15, le17.maxWorldSectionY(), "1.7.10 lightEngine maxWorldSectionY=15");
            check(suite.serverAccel() == null, "serverAccel null by default when disabled");
            checkEq(0, suite.subsystemCount(), "built-in light/server engines do not alter subsystemCount");
            Map<String, Object> defJson = asObject(StrictJsonParser.parse(suite.formatStatusJson()));
            check(defJson.get("light_engine") != null, "light_engine object present when running");
            check(defJson.containsKey("server_accel") && defJson.get("server_accel") == null,
                "server_accel null when disabled and never enabled");
            check(suite.shutdown(TIMEOUT_MS), "shutdown 1.7.10 ok");
            checkEq(0, le17.cachedQueueCapacity(), "1.7.10 lightEngine queues released on shutdown");

            check(suite.initialize(HostAbi.MC_26_1_2, false), "init 26.1.2 for light engine sizing");
            VesselLightEngine le26 = suite.lightEngine();
            check(le26 != null, "26.1.2 lightEngine non-null");
            checkEq(-4, le26.minWorldSectionY(), "26.1.2 lightEngine minWorldSectionY=-4");
            checkEq(19, le26.maxWorldSectionY(), "26.1.2 lightEngine maxWorldSectionY=19");
            check(suite.shutdown(TIMEOUT_MS), "shutdown 26.1.2 ok");

            // Full 1.21.1 lifecycle for VesselLightEngine and VesselServerAccel.
            check(suite.initialize(HostAbi.MC_1_21_1, false), "init 1.21.1 for light/server test");
            VesselLightEngine light = suite.lightEngine();
            check(light != null && light != le26, "fresh lightEngine created on re-init");
            checkEq(-4, light.minWorldSectionY(), "1.21.1 lightEngine minWorldSectionY=-4");
            checkEq(19, light.maxWorldSectionY(), "1.21.1 lightEngine maxWorldSectionY=19");
            check(light.cachedQueueCapacity() > 0, "lightEngine queues allocated on init");

            SimpleLightStore store = new SimpleLightStore();
            store.setEmission(8, 64, 8, 15);
            light.initSkyLightColumn(store, 2, 3);
            light.initSkyLightColumn(store, 4, 5);
            light.updateBlockLight(store, 8, 64, 8);
            checkEq(2, light.cachedHeightmapCount(), "2 internal heightmaps cached");
            LightStats ls = light.stats();
            check(ls.blockUpdates() >= 1L, "lightEngine recorded block update");
            check(ls.skyUpdates() >= 2L, "lightEngine recorded sky updates");
            check(ls.nodesVisited() >= 1L, "lightEngine recorded visited nodes");

            // Toggle server_accel on via applyConfig.
            check(suite.applyConfig(VesselConfigBridge.KEY_SERVER_ACCEL, "true"), "enable server_accel");
            VesselServerAccel accel = suite.serverAccel();
            check(accel != null && accel.isEnabled() && !accel.isShutdown(), "serverAccel created and enabled");
            checkEq(0, suite.subsystemCount(), "enabling serverAccel does not alter subsystemCount");

            // Exercise all five VesselServerAccel subsystems.
            accel.entitySectionBucket().markSectionTracked(0, 0, 4, 0);
            accel.entitySectionBucket().addEntity(0, 0, 4, 0, 101);
            accel.entitySectionBucket().markSectionTracked(0, 2, 4, 2);
            accel.entitySectionBucket().addEntity(0, 2, 4, 2, 102);
            accel.entitySectionBucket().markSectionTracked(1, 0, 4, 0);
            accel.entitySectionBucket().addEntity(1, 0, 4, 0, 201);
            accel.recordHopperTick(0, 1, 64, 1, 1L, 1L, 0, false, true, 10L);
            check(accel.canSkipHopperTick(0, 1, 64, 1, 1L, 1L, 0, false, 11L), "hopper skip recorded");
            accel.recordHopperTick(1, 1, 64, 1, 1L, 1L, 0, false, true, 10L);
            long[] recipeKey = new long[] {42L, 99L};
            long recipeHash = VesselServerAccel.RecipeLookupCache.hashIngredients(recipeKey);
            check(accel.recipeLookupCache().get(1, 2, 1, recipeHash, recipeKey, 2) == null, "recipe miss");
            check(accel.recipeLookupCache().put(1, 2, 1, recipeHash, recipeKey, 2, "stick"), "recipe put");
            checkEq("stick", accel.recipeLookupCache().get(1, 2, 1, recipeHash, recipeKey, 2), "recipe hit");
            check(accel.goalCooldownTable().tryStartGoal(7, 3, 100L, 20L), "goal started");
            check(!accel.goalCooldownTable().shouldRunGoal(7, 3, 105L), "goal skipped on cooldown");
            accel.fluidTickTracker().markQuiet(0, 0, 4, 0);
            check(!accel.fluidTickTracker().hasActiveFluidTicks(0, 0, 4, 0), "fluid section skip recorded");
            accel.fluidTickTracker().markQuiet(1, 0, 4, 0);

            // Verify formatStatusJson entries for light_engine and server_accel.
            Map<String, Object> liveRoot = asObject(StrictJsonParser.parse(suite.formatStatusJson()));
            Map<String, Object> leJson = asObject(liveRoot.get("light_engine"));
            checkEq(Long.valueOf(ls.blockUpdates()), leJson.get("block_updates"), "json.light_engine.block_updates");
            checkEq(Long.valueOf(ls.skyUpdates()), leJson.get("sky_updates"), "json.light_engine.sky_updates");
            checkEq(Long.valueOf(ls.nodesVisited()), leJson.get("nodes_visited"), "json.light_engine.nodes_visited");
            checkEq(Long.valueOf(ls.sectionsTouched()), leJson.get("sections_touched"), "json.light_engine.sections_touched");
            checkEq(Long.valueOf(ls.skippedUniformSections()), leJson.get("skipped_uniform_sections"), "json.light_engine.skipped_uniform_sections");

            ServerAccelStats ss = accel.stats();
            Map<String, Object> saJson = asObject(liveRoot.get("server_accel"));
            checkEq(Boolean.TRUE, saJson.get("enabled"), "json.server_accel.enabled=true");
            checkEq(Boolean.FALSE, saJson.get("shutdown"), "json.server_accel.shutdown=false");
            checkEq(Long.valueOf(ss.hopperSkips()), saJson.get("hopper_skips"), "json.server_accel.hopper_skips");
            checkEq(Long.valueOf(ss.hopperRuns()), saJson.get("hopper_runs"), "json.server_accel.hopper_runs");
            checkEq(Long.valueOf(ss.recipeHits()), saJson.get("recipe_hits"), "json.server_accel.recipe_hits");
            checkEq(Long.valueOf(ss.recipeMisses()), saJson.get("recipe_misses"), "json.server_accel.recipe_misses");
            checkEq(Long.valueOf(ss.goalSkips()), saJson.get("goal_skips"), "json.server_accel.goal_skips");
            checkEq(Long.valueOf(ss.goalRuns()), saJson.get("goal_runs"), "json.server_accel.goal_runs");
            checkEq(Long.valueOf(ss.fluidSectionSkips()), saJson.get("fluid_section_skips"), "json.server_accel.fluid_section_skips");
            checkEq(Long.valueOf(ss.evictions()), saJson.get("evictions"), "json.server_accel.evictions");

            // onSectionDirty invalidates fluid tracker on serverAccel.
            suite.onSectionDirty(0, 0, 4, 0);
            check(accel.fluidTickTracker().hasActiveFluidTicks(0, 0, 4, 0), "onSectionDirty invalidated dim 0 fluid section");
            check(!accel.fluidTickTracker().hasActiveFluidTicks(1, 0, 4, 0), "onSectionDirty kept dim 1 fluid section");

            // onChunkUnload evicts light heightmap (2,3) and serverAccel chunk (0,0,0).
            suite.onChunkUnload(0, 2, 3);
            checkEq(1, light.cachedHeightmapCount(), "onChunkUnload evicted light heightmap (2,3)");
            checkEq(Integer.MIN_VALUE, light.getHeightmapValue(null, 2, 3, 0, 0), "evicted column (2,3) absent");
            check(light.getHeightmapValue(null, 4, 5, 0, 0) != Integer.MIN_VALUE, "neighbor column (4,5) kept");
            suite.onChunkUnload(0, 0, 0);
            checkEq(VesselServerAccel.EntitySectionBucket.UNKNOWN_SECTION_COUNT,
                accel.entitySectionBucket().sectionEntityCount(0, 0, 4, 0),
                "onChunkUnload evicted serverAccel dim 0 chunk (0,0)");
            checkEq(1, accel.entitySectionBucket().sectionEntityCount(0, 2, 4, 2),
                "onChunkUnload kept serverAccel dim 0 chunk (2,2)");
            checkEq(1, accel.entitySectionBucket().sectionEntityCount(1, 0, 4, 0),
                "onChunkUnload kept serverAccel dim 1 chunk (0,0)");

            // onWorldUnload(0) clears light heightmaps and dim 0 serverAccel caches, keeping dim 1 and recipes.
            suite.onWorldUnload(0);
            checkEq(0, light.cachedHeightmapCount(), "onWorldUnload cleared light heightmaps");
            check(light.cachedQueueCapacity() > 0, "onWorldUnload retained lightEngine reusable queues");
            checkEq(VesselServerAccel.EntitySectionBucket.UNKNOWN_SECTION_COUNT,
                accel.entitySectionBucket().sectionEntityCount(0, 2, 4, 2),
                "onWorldUnload(0) evicted dim 0 remaining chunk");
            checkEq(1, accel.entitySectionBucket().sectionEntityCount(1, 0, 4, 0),
                "onWorldUnload(0) kept dim 1 entity bucket");
            checkEq(1, accel.recipeLookupCache().size(), "onWorldUnload(0) retained recipe cache");

            // onDatapackReload clears recipe cache, bumps reloadGeneration, and isolates throwing listeners.
            long genBeforeDp = accel.recipeLookupCache().reloadGeneration();
            final AtomicInteger dpCalls = new AtomicInteger(0);
            suite.registerSubsystem("dp-boom", new LifecycleListener() {
                @Override
                public void onDatapackReload() {
                    throw new RuntimeException("synthetic-dp-boom");
                }
            });
            suite.registerSubsystem("dp-ok", new LifecycleListener() {
                @Override
                public void onDatapackReload() {
                    dpCalls.incrementAndGet();
                }
            });
            suite.onDatapackReload();
            checkEq(0, accel.recipeLookupCache().size(), "onDatapackReload cleared recipe cache");
            check(accel.recipeLookupCache().reloadGeneration() > genBeforeDp, "onDatapackReload bumped reloadGeneration");
            checkEq(1, dpCalls.get(), "onDatapackReload notified sibling listener after throw");
            checkEq("onDatapackReload:dp-boom", suite.lastErrorSource(), "onDatapackReload recorded throwing listener");
            suite.unregisterSubsystem("dp-boom");
            suite.unregisterSubsystem("dp-ok");
            suite.resetErrorsForTest();

            // onResourceReload clears recipe cache and bumps reloadGeneration.
            check(accel.recipeLookupCache().put(1, 2, 1, recipeHash, recipeKey, 2, "torch"), "re-insert recipe");
            long genBeforeRes = accel.recipeLookupCache().reloadGeneration();
            suite.onResourceReload();
            checkEq(0, accel.recipeLookupCache().size(), "onResourceReload cleared recipe cache");
            check(accel.recipeLookupCache().reloadGeneration() > genBeforeRes, "onResourceReload bumped reloadGeneration");

            // Toggle server_accel off -> clears caches, getter returns null, JSON reports enabled=false.
            check(suite.applyConfig(VesselConfigBridge.KEY_SERVER_ACCEL, "false"), "disable server_accel");
            check(suite.serverAccel() == null, "serverAccel() returns null when disabled");
            check(!accel.isEnabled() && !accel.isShutdown(), "serverAccel disabled without shutdown");
            checkEq(0, accel.entitySectionBucket().size(), "disabling serverAccel cleared caches");
            Map<String, Object> offRoot = asObject(StrictJsonParser.parse(suite.formatStatusJson()));
            Map<String, Object> offSa = asObject(offRoot.get("server_accel"));
            checkEq(Boolean.FALSE, offSa.get("enabled"), "json.server_accel.enabled=false after disable");
            checkEq(Boolean.FALSE, offSa.get("shutdown"), "json.server_accel.shutdown=false after disable");
            check(((Long) offSa.get("hopper_skips")).longValue() >= 1L, "cumulative stats preserved after disable");

            // Re-enable reuses the same instance; profile=off disables it again.
            check(suite.applyConfig(VesselConfigBridge.KEY_SERVER_ACCEL, "true"), "re-enable server_accel");
            check(suite.serverAccel() == accel && accel.isEnabled(), "re-enable reused serverAccel instance");
            check(suite.applyConfig(VesselConfigBridge.KEY_PROFILE, VesselConfigBridge.PROFILE_OFF), "profile=off");
            check(suite.serverAccel() == null && !accel.isEnabled(), "profile=off disabled serverAccel");

            // Concurrent config toggles converge to VesselConfigBridge.isServerAccelEnabled().
            check(suite.applyConfig(VesselConfigBridge.KEY_SERVER_ACCEL, "true"), "enable before toggle race");
            final AtomicReference<Throwable> toggleErr = new AtomicReference<Throwable>();
            final CountDownLatch toggleGo = new CountDownLatch(1);
            Thread tOn = new Thread(new Runnable() {
                @Override
                public void run() {
                    try {
                        toggleGo.await(3L, TimeUnit.SECONDS);
                        for (int i = 0; i < 60; i++) {
                            suite.applyConfig(VesselConfigBridge.KEY_SERVER_ACCEL, "true");
                        }
                    } catch (Throwable t) {
                        toggleErr.compareAndSet(null, t);
                    }
                }
            }, "vessel-suite-sa-on");
            Thread tOff = new Thread(new Runnable() {
                @Override
                public void run() {
                    try {
                        toggleGo.await(3L, TimeUnit.SECONDS);
                        for (int i = 0; i < 60; i++) {
                            suite.applyConfig(VesselConfigBridge.KEY_SERVER_ACCEL, "false");
                        }
                    } catch (Throwable t) {
                        toggleErr.compareAndSet(null, t);
                    }
                }
            }, "vessel-suite-sa-off");
            tOn.start();
            tOff.start();
            toggleGo.countDown();
            tOn.join(TIMEOUT_MS);
            tOff.join(TIMEOUT_MS);
            check(toggleErr.get() == null, "concurrent server_accel toggles threw no error: " + toggleErr.get());
            checkEq(Boolean.valueOf(VesselConfigBridge.isServerAccelEnabled()), Boolean.valueOf(accel.isEnabled()),
                "serverAccel enabled state converged with VesselConfigBridge");

            // Shutdown releases both lightEngine and serverAccel and clears JSON entries to null.
            check(suite.shutdown(TIMEOUT_MS), "shutdown ok");
            check(suite.lightEngine() == null, "lightEngine null after shutdown");
            check(suite.serverAccel() == null, "serverAccel null after shutdown");
            checkEq(0, light.cachedQueueCapacity(), "lightEngine queues released after shutdown");
            check(accel.isShutdown() && !accel.isEnabled(), "serverAccel shut down after shutdown");
            Map<String, Object> postRoot = asObject(StrictJsonParser.parse(suite.formatStatusJson()));
            check(postRoot.containsKey("light_engine") && postRoot.get("light_engine") == null, "post light_engine null");
            check(postRoot.containsKey("server_accel") && postRoot.get("server_accel") == null, "post server_accel null");
            checkEq(0L, suite.errorCount(), "0 errors in light/server lifecycle");
        } finally {
            suite.resetForTest();
        }
    }

    private static void testLightEngineAndServerAccelStartingRollbackAndToggle() throws Exception {
        resetGlobals();
        final String prefix = TEST_THREAD_PREFIX + "le-sa-rb-";
        final AtomicBoolean failLight = new AtomicBoolean(false);
        final AtomicBoolean failServer = new AtomicBoolean(false);
        final AtomicInteger serverFactoryCalls = new AtomicInteger(0);
        final List<VesselLightEngine> createdLights = Collections.synchronizedList(new ArrayList<VesselLightEngine>());
        final List<VesselServerAccel> createdServers = Collections.synchronizedList(new ArrayList<VesselServerAccel>());
        final AtomicInteger clockCalls = new AtomicInteger(0);
        final AtomicInteger failClockOn = new AtomicInteger(-1);
        final VesselSuite suite = new VesselSuite(
            1,
            prefix,
            new LongSupplier() {
                @Override
                public long getAsLong() {
                    int n = clockCalls.incrementAndGet();
                    if (n == failClockOn.get()) {
                        throw new IllegalStateException("synthetic-rb-clock-" + n);
                    }
                    return n * 1_000L;
                }
            },
            new IntFunction<VesselLightEngine>() {
                @Override
                public VesselLightEngine apply(int ver) {
                    if (failLight.get()) {
                        throw new IllegalStateException("synthetic-light-ctor-fail");
                    }
                    VesselLightEngine le = VesselLightEngine.forVersion(ver);
                    createdLights.add(le);
                    return le;
                }
            },
            new Supplier<VesselServerAccel>() {
                @Override
                public VesselServerAccel get() {
                    serverFactoryCalls.incrementAndGet();
                    if (failServer.get()) {
                        throw new IllegalStateException("synthetic-server-ctor-fail");
                    }
                    VesselServerAccel sa = new VesselServerAccel();
                    createdServers.add(sa);
                    return sa;
                }
            }
        );
        try {
            // 1. lightEngine factory throws -> full rollback, serverAccel factory never called.
            check(suite.applyConfig(VesselConfigBridge.KEY_SERVER_ACCEL, "true"), "pre-init server_accel=true");
            failLight.set(true);
            expectThrows(IllegalStateException.class, "acquire propagates lightEngine factory failure", new Runnable() {
                @Override
                public void run() {
                    suite.acquire(HostAbi.MC_1_21_1, true);
                }
            });
            check(!suite.isInitialized(), "stopped after lightEngine failure");
            checkEq(0, suite.activeLeaseCount(), "refCount=0 after lightEngine failure");
            checkEq(0, serverFactoryCalls.get(), "serverAccel factory skipped when lightEngine failed");
            check(suite.lightEngine() == null && suite.serverAccel() == null, "getters null after lightEngine failure");
            checkEq(0, countLiveThreads(prefix), "0 leaked IO workers after lightEngine failure");
            failLight.set(false);

            // 2. serverAccel factory throws -> created lightEngine shut down and rolled back.
            failServer.set(true);
            expectThrows(IllegalStateException.class, "initialize propagates serverAccel factory failure", new Runnable() {
                @Override
                public void run() {
                    suite.initialize(HostAbi.MC_1_21_1, true);
                }
            });
            check(!suite.isInitialized(), "stopped after serverAccel failure");
            checkEq(0, suite.activeLeaseCount(), "refCount=0 after serverAccel failure");
            checkEq(1, createdLights.size(), "1 lightEngine created before serverAccel failure");
            checkEq(0, createdLights.get(0).cachedQueueCapacity(), "rolled-back lightEngine queues released");
            check(suite.lightEngine() == null && suite.serverAccel() == null, "getters null after serverAccel failure");
            checkEq(0, countLiveThreads(prefix), "0 leaked IO workers after serverAccel failure");
            failServer.set(false);

            // 3. initScope.close() throws after BOTH are created -> both rolled back via onShutdown.
            clockCalls.set(0);
            failClockOn.set(3);
            expectThrows(IllegalStateException.class, "initialize propagates initScope.close failure", new Runnable() {
                @Override
                public void run() {
                    suite.initialize(HostAbi.MC_1_21_1, false);
                }
            });
            checkEq(2, createdLights.size(), "2nd lightEngine created before clock failure");
            checkEq(1, createdServers.size(), "1st serverAccel created before clock failure");
            checkEq(0, createdLights.get(1).cachedQueueCapacity(), "2nd lightEngine rolled back on clock failure");
            check(createdServers.get(0).isShutdown(), "1st serverAccel rolled back on clock failure");
            failClockOn.set(-1);

            // 4. STATE_STARTING hides both engines in getters & JSON, and VME in initial listener rolls both back.
            final AtomicBoolean hiddenDuringStarting = new AtomicBoolean(false);
            suite.registerSubsystem("starting-probe", new LifecycleListener() {
                @Override
                public void onConfigChanged(String key, String value, boolean bench, boolean mdi, boolean srv) {
                    Map<String, Object> snap = asObject(StrictJsonParser.parse(suite.formatStatusJson()));
                    hiddenDuringStarting.set(
                        suite.lightEngine() == null
                            && suite.serverAccel() == null
                            && snap.containsKey("light_engine") && snap.get("light_engine") == null
                            && snap.containsKey("server_accel") && snap.get("server_accel") == null
                    );
                    throw new StackOverflowError("synthetic-starting-le-sa-vme");
                }
            });
            expectThrows(StackOverflowError.class, "acquire propagates VME in STATE_STARTING", new Runnable() {
                @Override
                public void run() {
                    suite.acquire(HostAbi.MC_1_21_1, false);
                }
            });
            check(hiddenDuringStarting.get(), "lightEngine and serverAccel hidden in getters & JSON during STATE_STARTING");
            check(!suite.isInitialized() && suite.activeLeaseCount() == 0, "rolled back after STATE_STARTING VME");
            checkEq(3, createdLights.size(), "3rd lightEngine created");
            checkEq(2, createdServers.size(), "2nd serverAccel created");
            checkEq(0, createdLights.get(2).cachedQueueCapacity(), "3rd lightEngine shut down on STATE_STARTING VME");
            check(createdServers.get(1).isShutdown(), "2nd serverAccel shut down on STATE_STARTING VME");

            // 5. Initial listener toggling server_accel false -> true during STATE_STARTING takes effect on publish.
            check(suite.applyConfig(VesselConfigBridge.KEY_SERVER_ACCEL, "false"), "set server_accel=false");
            final AtomicBoolean toggledOnce = new AtomicBoolean(false);
            suite.registerSubsystem("starting-toggle-on", new LifecycleListener() {
                @Override
                public void onConfigChanged(String key, String value, boolean bench, boolean mdi, boolean srv) {
                    if (toggledOnce.compareAndSet(false, true)) {
                        suite.applyConfig(VesselConfigBridge.KEY_SERVER_ACCEL, "true");
                    }
                }
            });
            check(suite.initialize(HostAbi.MC_1_21_1, false), "init succeeded with STATE_STARTING toggle-on");
            check(suite.serverAccel() != null && suite.serverAccel().isEnabled(),
                "serverAccel created when enabled during STATE_STARTING");
            check(suite.shutdown(TIMEOUT_MS), "shutdown after toggle-on ok");

            // 6. Initial listener toggling server_accel true -> false during STATE_STARTING retires unused instance.
            check(suite.applyConfig(VesselConfigBridge.KEY_SERVER_ACCEL, "true"), "set server_accel=true");
            int serversBeforeToggleOff = createdServers.size();
            final AtomicBoolean toggledOffOnce = new AtomicBoolean(false);
            suite.registerSubsystem("starting-toggle-off", new LifecycleListener() {
                @Override
                public void onConfigChanged(String key, String value, boolean bench, boolean mdi, boolean srv) {
                    if (toggledOffOnce.compareAndSet(false, true)) {
                        suite.applyConfig(VesselConfigBridge.KEY_SERVER_ACCEL, "false");
                    }
                }
            });
            check(suite.initialize(HostAbi.MC_1_21_1, false), "init succeeded with STATE_STARTING toggle-off");
            check(suite.serverAccel() == null, "serverAccel null when disabled during STATE_STARTING");
            check(createdServers.size() == serversBeforeToggleOff + 1, "1 speculatively built serverAccel");
            check(createdServers.get(serversBeforeToggleOff).isShutdown(),
                "retired serverAccel shut down after STATE_STARTING toggle-off");
            check(suite.shutdown(TIMEOUT_MS), "shutdown after toggle-off ok");

            // 7. VME during shutdown still shuts down both lightEngine and serverAccel in finally.
            check(suite.applyConfig(VesselConfigBridge.KEY_SERVER_ACCEL, "true"), "enable server_accel for VME shutdown");
            check(suite.initialize(HostAbi.MC_1_21_1, false), "init for VME shutdown");
            final VesselLightEngine vmeLight = suite.lightEngine();
            final VesselServerAccel vmeServer = suite.serverAccel();
            suite.registerSubsystem("shut-vme-le-sa", new LifecycleListener() {
                @Override
                public void onShutdown() {
                    throw new StackOverflowError("synthetic-shut-le-sa-vme");
                }
            });
            expectThrows(StackOverflowError.class, "shutdown propagates VME", new Runnable() {
                @Override
                public void run() {
                    suite.shutdown(TIMEOUT_MS);
                }
            });
            checkEq(0, vmeLight.cachedQueueCapacity(), "lightEngine shut down in finally despite VME");
            check(vmeServer.isShutdown(), "serverAccel shut down in finally despite VME");
            check(suite.lightEngine() == null && suite.serverAccel() == null, "getters null after VME shutdown");

            // 8. Failing serverAccel factory on live applyConfig records failure without throwing or leaking lock.
            suite.resetErrorsForTest();
            check(suite.applyConfig(VesselConfigBridge.KEY_SERVER_ACCEL, "false"), "disable before live fail");
            check(suite.initialize(HostAbi.MC_1_21_1, false), "init before live fail");
            failServer.set(true);
            check(suite.applyConfig(VesselConfigBridge.KEY_SERVER_ACCEL, "true"), "applyConfig accepted despite factory throw");
            check(suite.serverAccel() == null, "serverAccel stayed null after factory throw");
            checkEq(1L, suite.errorCount(), "applyConfig recorded serverAccel factory failure");
            failServer.set(false);
            check(suite.applyConfig(VesselConfigBridge.KEY_SERVER_ACCEL, "true"), "retry applyConfig succeeded");
            check(suite.serverAccel() != null && suite.serverAccel().isEnabled(), "serverAccel active after retry");
            check(suite.shutdown(TIMEOUT_MS), "final rollback test shutdown ok");
        } finally {
            suite.resetForTest();
        }
    }

    private static void testShutdownDeadlockRejectedInsideWithChunkRenderDriver() throws Exception {
        resetGlobals();
        final VesselSuite suite = newTestSuite(1, "td-deadlock");
        final CountDownLatch inCallback = new CountDownLatch(1);
        final CountDownLatch enteredClosing = new CountDownLatch(1);
        final CountDownLatch allowCallbackExit = new CountDownLatch(1);
        final AtomicBoolean acquireRejected = new AtomicBoolean(false);
        final AtomicBoolean initRejected = new AtomicBoolean(false);
        final AtomicBoolean shutWaitRejected = new AtomicBoolean(false);
        final AtomicBoolean shutZeroFalse = new AtomicBoolean(false);
        final AtomicReference<Throwable> workerErr = new AtomicReference<Throwable>();
        final AtomicReference<Throwable> shutErr = new AtomicReference<Throwable>();
        try {
            final StubTerrainGl gl = new StubTerrainGl();
            suite.setTerrainGl(gl);
            check(suite.initialize(HostAbi.MC_1_21_1, false), "init for terrainDriverLock deadlock test");
            VesselChunkRenderDriver driver = suite.chunkRenderDriver();
            uploadSingleQuadSection(driver, 0, 0, 0, 0, 1L);
            suite.registerSubsystem("closing-signal", new LifecycleListener() {
                @Override
                public void onShutdown() {
                    enteredClosing.countDown();
                }
            });

            Thread worker = new Thread(new Runnable() {
                @Override
                public void run() {
                    try {
                        suite.withChunkRenderDriver(new Consumer<VesselChunkRenderDriver>() {
                            @Override
                            public void accept(VesselChunkRenderDriver d) {
                                inCallback.countDown();
                                try {
                                    if (!allowCallbackExit.await(TIMEOUT_MS, TimeUnit.MILLISECONDS)) {
                                        throw new AssertionError("timed out waiting for STATE_CLOSING");
                                    }
                                } catch (InterruptedException e) {
                                    Thread.currentThread().interrupt();
                                }
                                try {
                                    suite.acquire(HostAbi.MC_1_21_1, false);
                                } catch (IllegalStateException expected) {
                                    acquireRejected.set(true);
                                }
                                try {
                                    suite.initialize(HostAbi.MC_1_21_1, false);
                                } catch (IllegalStateException expected) {
                                    initRejected.set(true);
                                }
                                try {
                                    suite.shutdown(TIMEOUT_MS);
                                } catch (IllegalStateException expected) {
                                    shutWaitRejected.set(true);
                                }
                                shutZeroFalse.set(!suite.shutdown(0L));
                            }
                        });
                    } catch (Throwable t) {
                        workerErr.set(t);
                    }
                }
            }, "vessel-suite-td-cb");
            worker.start();
            check(inCallback.await(TIMEOUT_MS, TimeUnit.MILLISECONDS), "worker entered withChunkRenderDriver");

            final AtomicBoolean shutOk = new AtomicBoolean(false);
            Thread closer = new Thread(new Runnable() {
                @Override
                public void run() {
                    try {
                        shutOk.set(suite.shutdown(TIMEOUT_MS));
                    } catch (Throwable t) {
                        shutErr.set(t);
                    }
                }
            }, "vessel-suite-td-close");
            closer.start();
            check(enteredClosing.await(TIMEOUT_MS, TimeUnit.MILLISECONDS), "closer entered STATE_CLOSING");
            allowCallbackExit.countDown();

            worker.join(TIMEOUT_MS);
            closer.join(TIMEOUT_MS);
            check(!worker.isAlive(), "worker exited without deadlock");
            check(!closer.isAlive(), "closer finished without deadlock");
            check(workerErr.get() == null, "worker threw no unexpected error: " + workerErr.get());
            check(shutErr.get() == null, "closer threw no error: " + shutErr.get());
            check(acquireRejected.get(), "acquire rejected while holding terrainDriverLock during STATE_CLOSING");
            check(initRejected.get(), "initialize rejected while holding terrainDriverLock during STATE_CLOSING");
            check(shutWaitRejected.get(), "blocking shutdown rejected while holding terrainDriverLock during STATE_CLOSING");
            check(shutZeroFalse.get(), "non-blocking shutdown(0) returned false while holding terrainDriverLock");
            check(shutOk.get(), "closer shutdown succeeded cleanly");
            check(!suite.isInitialized(), "suite stopped after closer finished");
            check(gl.buffers.isEmpty() && gl.vaos.isEmpty(), "terrain GL handles destroyed cleanly");
        } finally {
            allowCallbackExit.countDown();
            suite.resetForTest();
        }
    }

    private static void testTerrainGlExplicitUploadOwnerGuardAndShutdown() {
        resetGlobals();
        final VesselSuite suite = newTestSuite(1, "td-explicit-owner");
        try {
            final StubTerrainGl glA = new StubTerrainGl();
            final StubTerrainGl glB = new StubTerrainGl();
            check(suite.initialize(HostAbi.MC_1_21_1, false), "init with no attached TerrainGl");
            check(suite.terrainGl() == null, "terrainGl starts null");
            final VesselChunkRenderDriver driver = suite.chunkRenderDriver();
            check(driver != null && driver.gl() == null, "driver.gl() starts null");

            // Explicit upload on glA while driver.gl() remains null.
            uploadSingleQuadSectionWithGl(driver, glA, 0, 0, 0, 0, 1L);
            check(driver.gl() == null, "driver.gl() stays null after explicit upload");
            check(!glA.buffers.isEmpty() && !glA.vaos.isEmpty(), "glA owns explicitly uploaded handles");

            // Suite must reject binding glB while glA owns live handles, without touching glB.
            expectThrows(IllegalStateException.class, "setTerrainGl(glB) rejected after explicit upload on glA", new Runnable() {
                @Override
                public void run() {
                    suite.setTerrainGl(glB);
                }
            });
            check(suite.terrainGl() == null && driver.gl() == null, "gl remained null after rejected glB bind");
            checkEq(0, glB.totalCalls, "glB touched zero times on rejected bind");

            // Binding the actual owner glA is permitted.
            suite.setTerrainGl(glA);
            check(suite.terrainGl() == glA && driver.gl() == glA, "binding actual owner glA allowed");
            suite.setTerrainGl(null);

            // Shutdown while still detached must delete handles on glA, never glB.
            check(suite.shutdown(TIMEOUT_MS), "shutdown after explicit upload ok");
            check(glA.buffers.isEmpty() && glA.vaos.isEmpty(), "shutdown freed all glA handles");
            checkEq(0, glB.totalCalls, "shutdown touched glB zero times");

            // Also verify direct shutdown after explicit upload (never calling setTerrainGl).
            final StubTerrainGl glC = new StubTerrainGl();
            final StubTerrainGl glD = new StubTerrainGl();
            check(suite.initialize(HostAbi.MC_1_21_1, false), "re-init for direct explicit-upload shutdown");
            VesselChunkRenderDriver driver2 = suite.chunkRenderDriver();
            uploadSingleQuadSectionWithGl(driver2, glC, 0, 1, 0, 1, 2L);
            expectThrows(IllegalStateException.class, "setTerrainGl(glD) rejected after explicit upload on glC", new Runnable() {
                @Override
                public void run() {
                    suite.setTerrainGl(glD);
                }
            });
            check(suite.shutdown(TIMEOUT_MS), "direct shutdown after explicit glC upload ok");
            check(glC.buffers.isEmpty() && glC.vaos.isEmpty(), "direct shutdown freed all glC handles");
            checkEq(0, glD.totalCalls, "direct shutdown touched glD zero times");
        } finally {
            suite.resetForTest();
        }
    }

    private static void testImmediateBatcherSinkIsolatedAcrossLifecycleRestart() throws Exception {
        resetGlobals();
        final VesselSuite suite = newTestSuite(1, "batch-sink-iso");
        try {
            final long key1 = RenderKey.pack(1, 1, 0, false, 0, 0);
            final long key2 = RenderKey.pack(2, 1, 0, false, 0, 0);
            final long key3 = RenderKey.pack(3, 1, 0, false, 0, 0);
            final byte[] quad = new byte[64];

            // 1. Two disjoint buckets: sink1 triggers shutdown(0) + re-init + sink2 during bucket 1.
            //    shutdown(0) cancels remaining flushes (1 flush total, never routed to sink2), with
            //    no "No BatchFlushSink attached" error, and batcher1 drains & clears proxy sink on exit.
            check(suite.initialize(HostAbi.MC_1_21_1, false), "init lifecycle 1");
            final List<Long> sink1Keys = new ArrayList<Long>();
            final List<Long> sink2Keys = new ArrayList<Long>();
            final BatchFlushSink sink2 = new BatchFlushSink() {
                @Override
                public void flush(long renderKey, ByteBuffer vertices, int vertexCount, int quadCount) {
                    sink2Keys.add(Long.valueOf(renderKey));
                }
            };
            final AtomicBoolean restarted = new AtomicBoolean(false);
            final BatchFlushSink sink1 = new BatchFlushSink() {
                @Override
                public void flush(long renderKey, ByteBuffer vertices, int vertexCount, int quadCount) {
                    sink1Keys.add(Long.valueOf(renderKey));
                    if (restarted.compareAndSet(false, true)) {
                        check(!suite.shutdown(0L), "shutdown(0) deferred while flushing bucket 1");
                        check(suite.initialize(HostAbi.MC_26_1_2, false), "re-init lifecycle 2 inside bucket 1");
                        suite.setImmediateBatchSink(sink2);
                    }
                }
            };
            suite.setImmediateBatchSink(sink1);
            final VesselImmediateBatcher batcher1 = suite.immediateBatcher();
            batcher1.begin(key1);
            batcher1.emitQuad(quad, 0, quad.length, 0f, 0f, 5f, 5f);
            batcher1.end();
            batcher1.begin(key2);
            batcher1.emitQuad(quad, 0, quad.length, 20f, 0f, 25f, 5f);
            batcher1.end();

            checkEq(1, suite.flushImmediateBatcher(), "only bucket 1 flushed before cancelPendingFlushes");
            checkEq(Collections.singletonList(Long.valueOf(key1)), sink1Keys, "sink1 received only bucket 1");
            checkEq(0, sink2Keys.size(), "sink2 received zero lifecycle-1 buckets");
            check(suite.lastError() == null || !String.valueOf(suite.lastError().getMessage()).contains("No BatchFlushSink attached"),
                "no missing-sink error after reentrant shutdown(0)");
            check(batcher1.isDestroyed(), "batcher1 destroyed on flushImmediateBatcher exit");

            // Lifecycle 1 proxy released its reference to sink1 once destroyed.
            Field batcherSinkField = VesselImmediateBatcher.class.getDeclaredField("sink");
            batcherSinkField.setAccessible(true);
            Object proxy1 = batcherSinkField.get(batcher1);
            Field proxySinkField = proxy1.getClass().getDeclaredField("sink");
            proxySinkField.setAccessible(true);
            check(proxySinkField.get(proxy1) == null, "destroyed batcher1 proxy cleared sink1 reference");

            // Lifecycle 2 batcher uses a distinct proxy and delivers to sink2.
            final VesselImmediateBatcher batcher2 = suite.immediateBatcher();
            check(batcher2 != null && batcher2 != batcher1 && !batcher2.isDestroyed(), "fresh batcher2 alive");
            Object proxy2 = batcherSinkField.get(batcher2);
            check(proxy2 != proxy1, "lifecycle 2 uses a separate BatcherSinkProxy");
            batcher2.begin(key3);
            batcher2.emitQuad(quad, 0, quad.length, 0f, 0f, 5f, 5f);
            batcher2.end();
            checkEq(1, suite.flushImmediateBatcher(), "lifecycle 2 flushed 1 bucket");
            checkEq(Collections.singletonList(Long.valueOf(key3)), sink2Keys, "sink2 received key3");
            check(suite.shutdown(TIMEOUT_MS), "shutdown lifecycle 2 ok");
            check(proxySinkField.get(proxy2) == null, "destroyed batcher2 proxy cleared sink2 reference");

            // 2. Two disjoint buckets WITHOUT restart: shutdown(0) cancels bucket 2 (1 flush total),
            //    and a direct flush into a null-sink cancelled proxy returns cleanly without throwing.
            suite.resetErrorsForTest();
            check(suite.initialize(HostAbi.MC_1_21_1, false), "init for no-restart 2-bucket flush");
            final List<Long> sinkAKeys = new ArrayList<Long>();
            final AtomicBoolean shutOnce = new AtomicBoolean(false);
            suite.setImmediateBatchSink(new BatchFlushSink() {
                @Override
                public void flush(long renderKey, ByteBuffer vertices, int vertexCount, int quadCount) {
                    sinkAKeys.add(Long.valueOf(renderKey));
                    if (shutOnce.compareAndSet(false, true)) {
                        suite.setImmediateBatchSink(null);
                        check(!suite.shutdown(0L), "shutdown(0) deferred without restart");
                    }
                }
            });
            final VesselImmediateBatcher batcher3 = suite.immediateBatcher();
            final BatchFlushSink proxy3 = (BatchFlushSink) batcherSinkField.get(batcher3);
            batcher3.begin(key1);
            batcher3.emitQuad(quad, 0, quad.length, 0f, 0f, 5f, 5f);
            batcher3.end();
            batcher3.begin(key2);
            batcher3.emitQuad(quad, 0, quad.length, 20f, 0f, 25f, 5f);
            batcher3.end();
            check(suite.withImmediateBatcher(new Consumer<VesselImmediateBatcher>() {
                @Override
                public void accept(VesselImmediateBatcher b) {
                    checkEq(1, b.flushAll(), "1 flush dispatched before cancelPendingFlushes stopped bucket 2");
                    check(b.isFlushCancelled(), "batcher3 marked flushCancelled by shutdown(0)");
                    check(!b.isDestroyed(), "batcher3 kept alive until outer exit");
                    // Cancelled proxy with cleared sink must return silently (no missing-sink ISE).
                    proxy3.flush(key2, ByteBuffer.allocateDirect(quad.length), 4, 1);
                }
            }), "outer withImmediateBatcher executed");
            checkEq(Collections.singletonList(Long.valueOf(key1)), sinkAKeys, "sinkA received only bucket 1");
            check(suite.lastError() == null || !String.valueOf(suite.lastError().getMessage()).contains("No BatchFlushSink attached"),
                "no No BatchFlushSink attached error recorded");
            check(batcher3.isDestroyed(), "batcher3 destroyed on outer exit");
            check(!suite.isInitialized(), "suite stayed stopped");
        } finally {
            suite.resetForTest();
        }
    }
    private static void testBatcherCallbackLifecycleWaitAndTerrainLockDeferral() throws Exception {
        resetGlobals();
        final VesselSuite suite = newTestSuite(1, "batch-deadlock");
        final long key1 = RenderKey.pack(1, 1, 0, false, 0, 0);
        final byte[] quad = new byte[64];
        try {
            // 1. Inside withImmediateBatcher, blocking lifecycle waits during STATE_CLOSING throw ISE.
            check(suite.initialize(HostAbi.MC_1_21_1, false), "init for batcher deadlock schedule 1");
            final VesselImmediateBatcher batcher1 = suite.immediateBatcher();
            final CountDownLatch inBatcher1 = new CountDownLatch(1);
            final CountDownLatch enteredClosing1 = new CountDownLatch(1);
            final AtomicBoolean acqRej1 = new AtomicBoolean(false);
            final AtomicBoolean initRej1 = new AtomicBoolean(false);
            final AtomicBoolean shutMaxRej1 = new AtomicBoolean(false);
            final AtomicBoolean shutFinRej1 = new AtomicBoolean(false);
            final AtomicBoolean shutZeroFalse1 = new AtomicBoolean(false);
            final AtomicReference<Throwable> errA1 = new AtomicReference<Throwable>();
            final AtomicReference<Throwable> errB1 = new AtomicReference<Throwable>();
            suite.registerSubsystem("closing-sig-1", new LifecycleListener() {
                @Override
                public void onShutdown() {
                    enteredClosing1.countDown();
                }
            });
            Thread workerA1 = new Thread(new Runnable() {
                @Override
                public void run() {
                    try {
                        suite.withImmediateBatcher(new Consumer<VesselImmediateBatcher>() {
                            @Override
                            public void accept(VesselImmediateBatcher b) {
                                inBatcher1.countDown();
                                try {
                                    if (!enteredClosing1.await(TIMEOUT_MS, TimeUnit.MILLISECONDS)) {
                                        throw new AssertionError("timed out waiting for STATE_CLOSING");
                                    }
                                } catch (InterruptedException e) {
                                    Thread.currentThread().interrupt();
                                    return;
                                }
                                try {
                                    suite.acquire(HostAbi.MC_1_21_1, false);
                                } catch (IllegalStateException expected) {
                                    acqRej1.set(true);
                                }
                                try {
                                    suite.initialize(HostAbi.MC_1_21_1, false);
                                } catch (IllegalStateException expected) {
                                    initRej1.set(true);
                                }
                                try {
                                    suite.shutdown(Long.MAX_VALUE);
                                } catch (IllegalStateException expected) {
                                    shutMaxRej1.set(true);
                                }
                                try {
                                    suite.shutdown(TIMEOUT_MS);
                                } catch (IllegalStateException expected) {
                                    shutFinRej1.set(true);
                                }
                                shutZeroFalse1.set(!suite.shutdown(0L));
                            }
                        });
                    } catch (Throwable t) {
                        errA1.set(t);
                    }
                }
            }, "vessel-suite-batch-dl-a1");
            workerA1.start();
            check(inBatcher1.await(TIMEOUT_MS, TimeUnit.MILLISECONDS), "A1 entered withImmediateBatcher");

            final AtomicBoolean okB1 = new AtomicBoolean(false);
            Thread closerB1 = new Thread(new Runnable() {
                @Override
                public void run() {
                    try {
                        okB1.set(suite.shutdown(Long.MAX_VALUE));
                    } catch (Throwable t) {
                        errB1.set(t);
                    }
                }
            }, "vessel-suite-batch-dl-b1");
            closerB1.start();

            workerA1.join(TIMEOUT_MS);
            closerB1.join(TIMEOUT_MS);
            check(!workerA1.isAlive() && !closerB1.isAlive(), "schedule 1 completed without deadlock");
            check(errA1.get() == null, "A1 threw no unexpected error: " + errA1.get());
            check(errB1.get() == null, "B1 threw no unexpected error: " + errB1.get());
            check(acqRej1.get(), "acquire rejected inside withImmediateBatcher during STATE_CLOSING");
            check(initRej1.get(), "initialize rejected inside withImmediateBatcher during STATE_CLOSING");
            check(shutMaxRej1.get(), "shutdown(MAX) rejected inside withImmediateBatcher during STATE_CLOSING");
            check(shutFinRej1.get(), "shutdown(timeout) rejected inside withImmediateBatcher during STATE_CLOSING");
            check(shutZeroFalse1.get(), "shutdown(0) returned false inside withImmediateBatcher during STATE_CLOSING");
            check(okB1.get(), "B1 shutdown returned true after A1 exited");
            check(batcher1.isDestroyed(), "batcher1 destroyed cleanly");

            // 2. Direct BatchFlushSink.flush (bypassing withImmediateBatcher) also rejects blocking waits.
            suite.resetErrorsForTest();
            check(suite.initialize(HostAbi.MC_1_21_1, false), "init for batcher sink deadlock schedule");
            final VesselImmediateBatcher batcher2 = suite.immediateBatcher();
            final CountDownLatch inSink2 = new CountDownLatch(1);
            final CountDownLatch enteredClosing2 = new CountDownLatch(1);
            final AtomicBoolean acqRej2 = new AtomicBoolean(false);
            final AtomicBoolean shutRej2 = new AtomicBoolean(false);
            final AtomicReference<Throwable> errA2 = new AtomicReference<Throwable>();
            suite.registerSubsystem("closing-sig-2", new LifecycleListener() {
                @Override
                public void onShutdown() {
                    enteredClosing2.countDown();
                }
            });
            suite.setImmediateBatchSink(new BatchFlushSink() {
                @Override
                public void flush(long renderKey, ByteBuffer vertices, int vertexCount, int quadCount) {
                    inSink2.countDown();
                    try {
                        if (!enteredClosing2.await(TIMEOUT_MS, TimeUnit.MILLISECONDS)) {
                            throw new AssertionError("timed out waiting for STATE_CLOSING in sink");
                        }
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                        return;
                    }
                    try {
                        suite.acquire(HostAbi.MC_1_21_1, false);
                    } catch (IllegalStateException expected) {
                        acqRej2.set(true);
                    }
                    try {
                        suite.shutdown(TIMEOUT_MS);
                    } catch (IllegalStateException expected) {
                        shutRej2.set(true);
                    }
                }
            });
            batcher2.begin(key1);
            batcher2.emitQuad(quad, 0, quad.length, 0f, 0f, 5f, 5f);
            batcher2.end();
            Thread flusher2 = new Thread(new Runnable() {
                @Override
                public void run() {
                    try {
                        batcher2.flushAll();
                    } catch (Throwable t) {
                        errA2.set(t);
                    }
                }
            }, "vessel-suite-batch-dl-sink");
            flusher2.start();
            check(inSink2.await(TIMEOUT_MS, TimeUnit.MILLISECONDS), "flusher2 entered sink.flush");
            final AtomicBoolean okB2 = new AtomicBoolean(false);
            Thread closerB2 = new Thread(new Runnable() {
                @Override
                public void run() {
                    okB2.set(suite.shutdown(Long.MAX_VALUE));
                }
            }, "vessel-suite-batch-dl-b2");
            closerB2.start();
            flusher2.join(TIMEOUT_MS);
            closerB2.join(TIMEOUT_MS);
            check(!flusher2.isAlive() && !closerB2.isAlive(), "direct sink schedule completed without deadlock");
            check(errA2.get() == null, "flusher2 threw no error: " + errA2.get());
            check(acqRej2.get(), "acquire rejected inside direct sink.flush during STATE_CLOSING");
            check(shutRej2.get(), "shutdown(timeout) rejected inside direct sink.flush during STATE_CLOSING");
            check(okB2.get(), "B2 shutdown returned true after sink returned");
            check(batcher2.isDestroyed(), "batcher2 destroyed cleanly");

            // 3. Closer holding terrainDriverLock defers busy batcher while A3 blocks on setTerrainGl(null).
            suite.resetErrorsForTest();
            StubTerrainGl gl = new StubTerrainGl();
            suite.setTerrainGl(gl);
            check(suite.initialize(HostAbi.MC_1_21_1, false), "init for batcher deadlock schedule 2");
            final VesselImmediateBatcher batcher3 = suite.immediateBatcher();
            final CountDownLatch inTerrain3 = new CountDownLatch(1);
            final CountDownLatch inBatcher3 = new CountDownLatch(1);
            final CountDownLatch allowClose3 = new CountDownLatch(1);
            final AtomicBoolean okB3 = new AtomicBoolean(true);
            final AtomicReference<Throwable> errA3 = new AtomicReference<Throwable>();
            final AtomicReference<Throwable> errB3 = new AtomicReference<Throwable>();
            Thread closerB3 = new Thread(new Runnable() {
                @Override
                public void run() {
                    try {
                        suite.withChunkRenderDriver(new Consumer<VesselChunkRenderDriver>() {
                            @Override
                            public void accept(VesselChunkRenderDriver d) {
                                inTerrain3.countDown();
                                try {
                                    if (!allowClose3.await(TIMEOUT_MS, TimeUnit.MILLISECONDS)) {
                                        throw new AssertionError("timed out waiting to start shutdown under terrainDriverLock");
                                    }
                                } catch (InterruptedException e) {
                                    Thread.currentThread().interrupt();
                                    return;
                                }
                                okB3.set(suite.shutdown(Long.MAX_VALUE));
                            }
                        });
                    } catch (Throwable t) {
                        errB3.set(t);
                    }
                }
            }, "vessel-suite-batch-dl-b3");
            closerB3.start();
            check(inTerrain3.await(TIMEOUT_MS, TimeUnit.MILLISECONDS), "B3 entered withChunkRenderDriver");

            Thread workerA3 = new Thread(new Runnable() {
                @Override
                public void run() {
                    try {
                        suite.withImmediateBatcher(new Consumer<VesselImmediateBatcher>() {
                            @Override
                            public void accept(VesselImmediateBatcher b) {
                                inBatcher3.countDown();
                                suite.setTerrainGl(null);
                            }
                        });
                    } catch (Throwable t) {
                        errA3.set(t);
                    }
                }
            }, "vessel-suite-batch-dl-a3");
            workerA3.start();
            check(inBatcher3.await(TIMEOUT_MS, TimeUnit.MILLISECONDS), "A3 entered withImmediateBatcher");
            long blockDeadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(TIMEOUT_MS);
            while (workerA3.getState() != Thread.State.BLOCKED && System.nanoTime() < blockDeadline) {
                Thread.yield();
            }
            check(workerA3.getState() == Thread.State.BLOCKED, "A3 blocked on terrainDriverLock inside setTerrainGl(null)");
            allowClose3.countDown();

            closerB3.join(TIMEOUT_MS);
            workerA3.join(TIMEOUT_MS);
            check(!closerB3.isAlive() && !workerA3.isAlive(), "schedule 2 completed without deadlock");
            check(errB3.get() == null, "B3 threw no unexpected error: " + errB3.get());
            check(errA3.get() == null, "A3 threw no unexpected error: " + errA3.get());
            check(!okB3.get(), "B3 shutdown deferred busy batcher and returned false");
            check(suite.errorCount() >= 1L, "deferred batcher failure recorded when closer held terrainDriverLock");
            check(!suite.isInitialized(), "suite transitioned to stopped");
            check(batcher3.isDestroyed(), "batcher3 drained immediately when A3 exited withImmediateBatcher");

            // 4. Active deferred batcher callback also rejects blocking waits during STATE_STARTING.
            suite.resetErrorsForTest();
            check(suite.initialize(HostAbi.MC_1_21_1, false), "init for batcher STATE_STARTING schedule");
            final VesselImmediateBatcher batcher4 = suite.immediateBatcher();
            final CountDownLatch inBatcher4 = new CountDownLatch(1);
            final CountDownLatch inStarting4 = new CountDownLatch(1);
            final CountDownLatch allowStart4 = new CountDownLatch(1);
            final AtomicBoolean acqRej4 = new AtomicBoolean(false);
            final AtomicBoolean shutRej4 = new AtomicBoolean(false);
            final AtomicBoolean shutZeroFalse4 = new AtomicBoolean(false);
            Thread workerA4 = new Thread(new Runnable() {
                @Override
                public void run() {
                    suite.withImmediateBatcher(new Consumer<VesselImmediateBatcher>() {
                        @Override
                        public void accept(VesselImmediateBatcher b) {
                            inBatcher4.countDown();
                            try {
                                if (!inStarting4.await(TIMEOUT_MS, TimeUnit.MILLISECONDS)) {
                                    return;
                                }
                            } catch (InterruptedException e) {
                                Thread.currentThread().interrupt();
                                return;
                            }
                            try {
                                suite.acquire(HostAbi.MC_1_21_1, false);
                            } catch (IllegalStateException expected) {
                                acqRej4.set(true);
                            }
                            try {
                                suite.shutdown(TIMEOUT_MS);
                            } catch (IllegalStateException expected) {
                                shutRej4.set(true);
                            }
                            shutZeroFalse4.set(!suite.shutdown(0L));
                        }
                    });
                }
            }, "vessel-suite-batch-dl-a4");
            workerA4.start();
            check(inBatcher4.await(TIMEOUT_MS, TimeUnit.MILLISECONDS), "A4 entered withImmediateBatcher");
            check(!suite.shutdown(0L), "shutdown(0) deferred batcher4");
            suite.registerSubsystem("start-gate-4", new LifecycleListener() {
                @Override
                public void onConfigChanged(String k, String v, boolean bench, boolean mdi, boolean srv) {
                    inStarting4.countDown();
                    try {
                        allowStart4.await(TIMEOUT_MS, TimeUnit.MILLISECONDS);
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                    }
                }
            });
            Thread starter4 = new Thread(new Runnable() {
                @Override
                public void run() {
                    suite.initialize(HostAbi.MC_1_21_1, false);
                }
            }, "vessel-suite-batch-dl-s4");
            starter4.start();
            workerA4.join(TIMEOUT_MS);
            allowStart4.countDown();
            starter4.join(TIMEOUT_MS);
            check(!workerA4.isAlive() && !starter4.isAlive(), "STATE_STARTING schedule completed without deadlock");
            check(acqRej4.get(), "acquire rejected inside batcher callback during STATE_STARTING");
            check(shutRej4.get(), "shutdown(timeout) rejected inside batcher callback during STATE_STARTING");
            check(shutZeroFalse4.get(), "shutdown(0) returned false inside batcher callback during STATE_STARTING");
            check(batcher4.isDestroyed(), "batcher4 destroyed on A4 exit");
            check(suite.shutdown(TIMEOUT_MS), "final shutdown for batcher deadlock test ok");
        } finally {
            suite.resetForTest();
        }
    }

    private static void testTerrainGlMismatchedExplicitUploadDetachedInSuite() {
        resetGlobals();
        final VesselSuite suite = newTestSuite(1, "terrain-mismatch");
        final float[] identity = new float[] {
            1f, 0f, 0f, 0f,
            0f, 1f, 0f, 0f,
            0f, 0f, 1f, 0f,
            0f, 0f, 0f, 1f
        };
        final float[] allVisiblePlanes = new float[] {
            0f, 0f, 0f, 1f,
            0f, 0f, 0f, 1f,
            0f, 0f, 0f, 1f,
            0f, 0f, 0f, 1f,
            0f, 0f, 0f, 1f,
            0f, 0f, 0f, 1f
        };
        try {
            // 1. Attach B before creating driver; explicit upload on A via withChunkRenderDriver throws
            //    before touching either backend, and succeeds once B is detached via setTerrainGl(null).
            final StubTerrainGl glA = new StubTerrainGl();
            final StubTerrainGl glB = new StubTerrainGl();
            suite.setTerrainGl(glB);
            check(suite.initialize(HostAbi.MC_1_21_1, false), "init with glB attached");
            expectThrows(IllegalStateException.class, "withChunkRenderDriver rejects mismatched explicit upload", new Runnable() {
                @Override
                public void run() {
                    suite.withChunkRenderDriver(new Consumer<VesselChunkRenderDriver>() {
                        @Override
                        public void accept(VesselChunkRenderDriver d) {
                            uploadSingleQuadSectionWithGl(d, glA, 0, 0, 0, 0, 1L);
                        }
                    });
                }
            });
            VesselChunkRenderDriver driver = suite.chunkRenderDriver();
            checkEq(0, glA.totalCalls, "rejected explicit upload touched glA zero times");
            checkEq(0, glB.totalCalls, "rejected explicit upload touched glB zero times");
            check(suite.terrainGl() == glB && driver.gl() == glB && driver.owningGl() == null,
                "glB stays attached with no live owner after rejected explicit upload");
            suite.setTerrainGl(null);
            check(suite.terrainGl() == null && driver.gl() == null, "setTerrainGl(null) detached glB");
            check(suite.withChunkRenderDriver(new Consumer<VesselChunkRenderDriver>() {
                @Override
                public void accept(VesselChunkRenderDriver d) {
                    uploadSingleQuadSectionWithGl(d, glA, 0, 0, 0, 0, 1L);
                }
            }), "explicit upload on glA succeeds once glB is detached");
            check(!driver.renderPass(0, VesselChunkRenderDriver.PASS_SOLID, 0.0d, 0.0d, 0.0d, identity, identity, allVisiblePlanes),
                "renderPass returns false while glB is detached");
            expectThrows(IllegalStateException.class, "setTerrainGl(glB) still rejected while glA owns handles", new Runnable() {
                @Override
                public void run() {
                    suite.setTerrainGl(glB);
                }
            });
            check(suite.shutdown(TIMEOUT_MS), "shutdown after detached explicit upload succeeded");
            check(glA.buffers.isEmpty() && glA.vaos.isEmpty(), "shutdown freed all glA handles");
            checkEq(0, glB.totalCalls, "glB touched zero times across upload, render, rebind, and shutdown");

            // 2. Direct explicit upload bypassing withChunkRenderDriver is also rejected while B is attached;
            //    after setTerrainGl(null) it succeeds, blocks rebinding B, and routes unloads and shutdown to A.
            final StubTerrainGl glA2 = new StubTerrainGl();
            final StubTerrainGl glB2 = new StubTerrainGl();
            suite.setTerrainGl(glB2);
            check(suite.initialize(HostAbi.MC_1_21_1, false), "re-init with glB2 attached");
            final VesselChunkRenderDriver driver2 = suite.chunkRenderDriver();
            expectThrows(IllegalStateException.class, "direct explicit upload rejects mismatched attached glB2", new Runnable() {
                @Override
                public void run() {
                    uploadSingleQuadSectionWithGl(driver2, glA2, 0, 0, 0, 0, 1L);
                }
            });
            checkEq(0, glA2.totalCalls, "rejected direct explicit upload touched glA2 zero times");
            checkEq(0, glB2.totalCalls, "rejected direct explicit upload touched glB2 zero times");
            check(suite.terrainGl() == glB2 && driver2.gl() == glB2, "glB2 stays attached after rejected direct upload");
            suite.setTerrainGl(null);
            uploadSingleQuadSectionWithGl(driver2, glA2, 0, 0, 0, 0, 1L);
            expectThrows(IllegalStateException.class, "setTerrainGl(glB2) rejected while glA2 owns handles", new Runnable() {
                @Override
                public void run() {
                    suite.setTerrainGl(glB2);
                }
            });
            check(suite.terrainGl() == null && driver2.gl() == null, "setTerrainGl kept glB2 detached");
            suite.onChunkUnload(0, 0, 0);
            check(suite.shutdown(TIMEOUT_MS), "shutdown after direct explicit upload succeeded");
            check(glA2.buffers.isEmpty() && glA2.vaos.isEmpty(), "all glA2 handles freed");
            checkEq(0, glB2.totalCalls, "glB2 touched zero times");

            // 3. Direct driver.setGl(B) after detached explicit upload on A is detached on withChunkRenderDriver
            //    entry before the action runs, and unloads/shutdown free A without touching B.
            final StubTerrainGl glA3 = new StubTerrainGl();
            final StubTerrainGl glB3 = new StubTerrainGl();
            suite.setTerrainGl(glB3);
            check(suite.initialize(HostAbi.MC_1_21_1, false), "re-init with glB3 attached");
            final VesselChunkRenderDriver driver3 = suite.chunkRenderDriver();
            expectThrows(IllegalStateException.class, "direct explicit upload rejects mismatched attached glB3", new Runnable() {
                @Override
                public void run() {
                    uploadSingleQuadSectionWithGl(driver3, glA3, 0, 0, 0, 0, 1L);
                }
            });
            suite.setTerrainGl(null);
            uploadSingleQuadSectionWithGl(driver3, glA3, 0, 0, 0, 0, 1L);
            driver3.setGl(glB3);
            final AtomicBoolean drewOnB3 = new AtomicBoolean(true);
            check(suite.withChunkRenderDriver(new Consumer<VesselChunkRenderDriver>() {
                @Override
                public void accept(VesselChunkRenderDriver d) {
                    drewOnB3.set(d.renderPass(0, VesselChunkRenderDriver.PASS_SOLID, 0.0d, 0.0d, 0.0d, identity, identity, allVisiblePlanes));
                }
            }), "withChunkRenderDriver executed after detaching glB3");
            check(suite.terrainGl() == null && driver3.gl() == null, "withChunkRenderDriver detached bypassed glB3");
            check(!drewOnB3.get(), "renderPass did not draw on detached glB3");
            suite.onWorldUnload(0);
            check(suite.shutdown(TIMEOUT_MS), "shutdown after glB3 entry detach succeeded");
            check(glA3.buffers.isEmpty() && glA3.vaos.isEmpty(), "all glA3 handles freed");
            checkEq(0, glB3.totalCalls, "glB3 touched zero times");
        } finally {
            suite.resetForTest();
        }
    }

    private static void testServerAccelOverlappingDisableEnableInvalidatesCache() throws Exception {
        resetGlobals();
        final VesselSuite suite = newTestSuite(1, "sa-overlap-inv");
        final long[] key = new long[] {7L, 13L};
        final long hash = VesselServerAccel.RecipeLookupCache.hashIngredients(key);
        try {
            check(suite.initialize(HostAbi.MC_1_21_1, false), "init for server_accel overlap test");
            check(suite.applyConfig(VesselConfigBridge.KEY_SERVER_ACCEL, "true"), "enable server_accel");
            final VesselServerAccel accel = suite.serverAccel();
            check(accel != null, "serverAccel non-null when enabled");

            // 1. Pause disable right before syncServerAccelEnabled; complete concurrent enable; cache must clear.
            check(accel.recipeLookupCache().put(1, 2, 1, hash, key, 2, "iron_pick"), "cache recipe 1");
            final long gen1 = accel.recipeLookupCache().reloadGeneration();
            final CountDownLatch disablePaused1 = new CountDownLatch(1);
            final CountDownLatch resumeDisable1 = new CountDownLatch(1);
            final AtomicReference<Thread> disableRef1 = new AtomicReference<Thread>();
            suite.beforeServerAccelSyncHookForTest = new Runnable() {
                @Override
                public void run() {
                    if (Thread.currentThread() == disableRef1.get()) {
                        disablePaused1.countDown();
                        try {
                            resumeDisable1.await(TIMEOUT_MS, TimeUnit.MILLISECONDS);
                        } catch (InterruptedException e) {
                            Thread.currentThread().interrupt();
                        }
                    }
                }
            };
            Thread disableT1 = new Thread(new Runnable() {
                @Override
                public void run() {
                    suite.applyConfig(VesselConfigBridge.KEY_SERVER_ACCEL, "false");
                }
            }, "vessel-suite-sa-dis1");
            disableRef1.set(disableT1);
            disableT1.start();
            check(disablePaused1.await(TIMEOUT_MS, TimeUnit.MILLISECONDS), "disable1 paused before sync");
            check(suite.serverAccel() == null, "serverAccel() returns null while disable1 paused");
            Map<String, Object> pausedJson = asObject(StrictJsonParser.parse(suite.formatStatusJson()));
            checkEq(Boolean.FALSE, asObject(pausedJson.get("server_accel")).get("enabled"),
                "JSON reports server_accel.enabled=false while disable1 paused");

            Thread enableT1 = new Thread(new Runnable() {
                @Override
                public void run() {
                    suite.applyConfig(VesselConfigBridge.KEY_SERVER_ACCEL, "true");
                }
            }, "vessel-suite-sa-en1");
            enableT1.start();
            enableT1.join(TIMEOUT_MS);
            check(!enableT1.isAlive(), "enable1 completed while disable1 paused");
            check(suite.serverAccel() == accel, "serverAccel() exposes re-enabled instance");
            check(accel.recipeLookupCache().get(1, 2, 1, hash, key, 2) == null,
                "stale recipe cleared before reuse after overlapping disable/enable");
            checkEq(0, accel.recipeLookupCache().size(), "recipe cache size is 0 after overlap");
            check(accel.recipeLookupCache().reloadGeneration() > gen1,
                "reloadGeneration advanced after overlapping disable/enable");
            resumeDisable1.countDown();
            disableT1.join(TIMEOUT_MS);
            suite.beforeServerAccelSyncHookForTest = null;
            check(!disableT1.isAlive(), "disable1 resumed cleanly");
            check(suite.serverAccel() == accel && accel.isEnabled(), "serverAccel remains enabled after disable1 resumes");

            // 2. Pause both disable and enable before sync; serverAccel() getter consumes disable gen before returning.
            check(accel.recipeLookupCache().put(1, 2, 1, hash, key, 2, "emerald"), "cache recipe 2");
            final long gen2 = accel.recipeLookupCache().reloadGeneration();
            final CountDownLatch disPaused2 = new CountDownLatch(1);
            final CountDownLatch enPaused2 = new CountDownLatch(1);
            final CountDownLatch resumeBoth2 = new CountDownLatch(1);
            final AtomicReference<Thread> disRef2 = new AtomicReference<Thread>();
            final AtomicReference<Thread> enRef2 = new AtomicReference<Thread>();
            suite.beforeServerAccelSyncHookForTest = new Runnable() {
                @Override
                public void run() {
                    if (Thread.currentThread() == disRef2.get()) {
                        disPaused2.countDown();
                        try {
                            resumeBoth2.await(TIMEOUT_MS, TimeUnit.MILLISECONDS);
                        } catch (InterruptedException e) {
                            Thread.currentThread().interrupt();
                        }
                    } else if (Thread.currentThread() == enRef2.get()) {
                        enPaused2.countDown();
                        try {
                            resumeBoth2.await(TIMEOUT_MS, TimeUnit.MILLISECONDS);
                        } catch (InterruptedException e) {
                            Thread.currentThread().interrupt();
                        }
                    }
                }
            };
            Thread disT2 = new Thread(new Runnable() {
                @Override
                public void run() {
                    suite.applyConfig(VesselConfigBridge.KEY_SERVER_ACCEL, "false");
                }
            }, "vessel-suite-sa-dis2");
            Thread enT2 = new Thread(new Runnable() {
                @Override
                public void run() {
                    suite.applyConfig(VesselConfigBridge.KEY_SERVER_ACCEL, "true");
                }
            }, "vessel-suite-sa-en2");
            disRef2.set(disT2);
            enRef2.set(enT2);
            disT2.start();
            check(disPaused2.await(TIMEOUT_MS, TimeUnit.MILLISECONDS), "disT2 paused before sync");
            enT2.start();
            check(enPaused2.await(TIMEOUT_MS, TimeUnit.MILLISECONDS), "enT2 paused before sync");
            check(VesselConfigBridge.isServerAccelEnabled(), "bridge flag is true while both syncs paused");
            VesselServerAccel observed2 = suite.serverAccel();
            check(observed2 == accel, "serverAccel() returned synced accelerator");
            check(accel.recipeLookupCache().get(1, 2, 1, hash, key, 2) == null,
                "serverAccel() cleared stale recipe before exposing re-enabled accelerator");
            check(accel.recipeLookupCache().reloadGeneration() > gen2,
                "reloadGeneration advanced before serverAccel() returned");
            resumeBoth2.countDown();
            disT2.join(TIMEOUT_MS);
            enT2.join(TIMEOUT_MS);
            suite.beforeServerAccelSyncHookForTest = null;

            // 3. Direct VesselConfigBridge disable observed via serverAccel(), then direct re-enable.
            check(accel.recipeLookupCache().put(1, 2, 1, hash, key, 2, "gold_ingot"), "cache recipe 3");
            long gen3 = accel.recipeLookupCache().reloadGeneration();
            check(VesselConfigBridge.applyConfig(VesselConfigBridge.KEY_SERVER_ACCEL, "false"), "direct bridge disable");
            check(suite.serverAccel() == null, "serverAccel() returned null on direct bridge disable");
            check(VesselConfigBridge.applyConfig(VesselConfigBridge.KEY_SERVER_ACCEL, "true"), "direct bridge re-enable");
            check(suite.serverAccel() == accel, "serverAccel() returned accel after direct bridge re-enable");
            check(accel.recipeLookupCache().get(1, 2, 1, hash, key, 2) == null,
                "stale recipe cleared after observed direct bridge disable");
            check(accel.recipeLookupCache().reloadGeneration() > gen3,
                "reloadGeneration advanced after observed direct bridge disable");

            // 4. Pause vessel.profile=off inside RenderFactorCache.invalidateAll(); concurrent enable still clears.
            check(accel.recipeLookupCache().put(1, 2, 1, hash, key, 2, "diamond_sword"), "cache recipe 4");
            long gen4 = accel.recipeLookupCache().reloadGeneration();
            final CountDownLatch inInv4 = new CountDownLatch(1);
            final CountDownLatch resumeInv4 = new CountDownLatch(1);
            final AtomicBoolean pausedOnce4 = new AtomicBoolean(false);
            VesselPatchHooks.RenderFactorCache prevCache = VesselPatchHooks.renderFactorCache();
            VesselPatchHooks.registerRenderFactorCache(new VesselPatchHooks.RenderFactorCache() {
                @Override public boolean shouldRecomputeLightmap(long envKey) { return true; }
                @Override public boolean shouldRecomputeFog(long envKey) { return true; }
                @Override public boolean shouldRecomputeSky(long envKey) { return true; }
                @Override
                public void invalidateAll() {
                    if (pausedOnce4.compareAndSet(false, true)) {
                        inInv4.countDown();
                        try {
                            resumeInv4.await(TIMEOUT_MS, TimeUnit.MILLISECONDS);
                        } catch (InterruptedException e) {
                            Thread.currentThread().interrupt();
                        }
                    }
                }
            });
            Thread profOff = new Thread(new Runnable() {
                @Override
                public void run() {
                    suite.applyConfig(VesselConfigBridge.KEY_PROFILE, VesselConfigBridge.PROFILE_OFF);
                }
            }, "vessel-suite-sa-profoff");
            profOff.start();
            check(inInv4.await(TIMEOUT_MS, TimeUnit.MILLISECONDS), "profile=off paused in invalidateAll");
            check(suite.serverAccel() == null, "serverAccel() null during profile=off");
            check(suite.applyConfig(VesselConfigBridge.KEY_SERVER_ACCEL, "true"), "concurrent enable during profile=off");
            check(accel.recipeLookupCache().get(1, 2, 1, hash, key, 2) == null,
                "stale recipe cleared when enable raced with profile=off invalidateAll");
            check(accel.recipeLookupCache().reloadGeneration() > gen4,
                "reloadGeneration advanced during profile=off overlap");
            resumeInv4.countDown();
            profOff.join(TIMEOUT_MS);
            VesselPatchHooks.registerRenderFactorCache(prevCache);
            check(accel.isEnabled(), "serverAccel remains enabled after profile=off completes");
            checkEq(0L, suite.errorCount(), "0 errors across overlapping server_accel invalidation tests");
        } finally {
            suite.beforeServerAccelSyncHookForTest = null;
            suite.resetForTest();
        }
    }

    private static void testLightEnginePerDimensionIsolationAndUnloadRouting() throws Exception {
        resetGlobals();
        final List<VesselLightEngine> created = Collections.synchronizedList(new ArrayList<VesselLightEngine>());
        final VesselSuite suite = new VesselSuite(
            1,
            TEST_THREAD_PREFIX + "le-dim-",
            System::nanoTime,
            new IntFunction<VesselLightEngine>() {
                @Override
                public VesselLightEngine apply(int ver) {
                    VesselLightEngine le = VesselLightEngine.forVersion(ver);
                    created.add(le);
                    return le;
                }
            },
            new Supplier<VesselServerAccel>() {
                @Override
                public VesselServerAccel get() {
                    return new VesselServerAccel();
                }
            }
        );
        try {
            check(suite.lightEngine(0) == null && suite.lightEngine(1) == null,
                "lightEngine(dim) returns null while stopped");
            check(suite.initialize(HostAbi.MC_1_21_1, false), "init for per-dim light engine test");
            VesselLightEngine dim0 = suite.lightEngine(0);
            check(dim0 != null && dim0 == suite.lightEngine(), "lightEngine(0) matches lightEngine()");
            int countBeforeUnusedUnload = created.size();
            suite.onChunkUnload(99, 0, 0);
            suite.onWorldUnload(99);
            checkEq(countBeforeUnusedUnload, created.size(), "unloading unknown dim does not allocate light engine");

            VesselLightEngine dim1 = suite.lightEngine(1);
            VesselLightEngine dimNeg1 = suite.lightEngine(-1);
            check(dim1 != null && dim1 != dim0, "dim 1 gets distinct light engine");
            check(dimNeg1 != null && dimNeg1 != dim0 && dimNeg1 != dim1, "dim -1 gets distinct light engine");
            check(suite.lightEngine(1) == dim1, "lightEngine(1) returns cached instance");

            // Two stores without external heightmaps: dim 0 has a roof at y=80, dim 1 is open sky.
            SimpleLightStore storeA = new SimpleLightStore();
            storeA.setOpacity(0, 80, 0, 15);
            SimpleLightStore storeB = new SimpleLightStore();
            dim0.initSkyLightColumn(storeA, 0, 0);
            dim1.initSkyLightColumn(storeB, 0, 0);
            checkEq(80, dim0.getHeightmapValue(storeA, 0, 0, 0, 0), "dim 0 retains roof height after dim 1 init");
            check(dim1.getHeightmapValue(storeB, 0, 0, 0, 0) < 80, "dim 1 has open sky height");

            // Unloading (0,0) in dim 1 evicts only dim 1.
            suite.onChunkUnload(1, 0, 0);
            checkEq(Integer.MIN_VALUE, dim1.getHeightmapValue(storeB, 0, 0, 0, 0), "dim 1 (0,0) evicted");
            checkEq(0, dim1.cachedHeightmapCount(), "dim 1 heightmap count 0 after chunk unload");
            checkEq(80, dim0.getHeightmapValue(storeA, 0, 0, 0, 0), "dim 0 roof retained after dim 1 chunk unload");
            checkEq(1, dim0.cachedHeightmapCount(), "dim 0 heightmap count preserved");

            // Re-init dim 1 and verify JSON aggregates both dimensions and retains retired stats after world unload.
            dim1.initSkyLightColumn(storeB, 0, 0);
            long expectedSky = dim0.stats().skyUpdates() + dim1.stats().skyUpdates();
            Map<String, Object> jsonBeforeUnload = asObject(StrictJsonParser.parse(suite.formatStatusJson()));
            checkEq(Long.valueOf(expectedSky), asObject(jsonBeforeUnload.get("light_engine")).get("sky_updates"),
                "formatStatusJson aggregates sky_updates across dimensions");

            suite.onWorldUnload(1);
            checkEq(0, dim1.cachedQueueCapacity(), "unloaded dim 1 light engine released queues");
            checkEq(80, dim0.getHeightmapValue(storeA, 0, 0, 0, 0), "dim 0 roof retained after dim 1 world unload");
            check(dim0.cachedQueueCapacity() > 0, "dim 0 retained queues after dim 1 world unload");
            Map<String, Object> jsonAfterUnload = asObject(StrictJsonParser.parse(suite.formatStatusJson()));
            checkEq(Long.valueOf(expectedSky), asObject(jsonAfterUnload.get("light_engine")).get("sky_updates"),
                "formatStatusJson keeps retired dim 1 sky_updates after onWorldUnload(1)");
            VesselLightEngine dim1Fresh = suite.lightEngine(1);
            check(dim1Fresh != null && dim1Fresh != dim1, "lightEngine(1) allocates fresh instance after world unload");

            // Concurrent creation for the same non-zero dimension returns one winner and shuts down any loser.
            final CyclicBarrier barrier = new CyclicBarrier(2);
            final AtomicReference<VesselLightEngine> r1 = new AtomicReference<VesselLightEngine>();
            final AtomicReference<VesselLightEngine> r2 = new AtomicReference<VesselLightEngine>();
            int beforeRace = created.size();
            Thread t1 = new Thread(new Runnable() {
                @Override
                public void run() {
                    try {
                        barrier.await(TIMEOUT_MS, TimeUnit.MILLISECONDS);
                        r1.set(suite.lightEngine(42));
                    } catch (Exception e) {
                        throw new RuntimeException(e);
                    }
                }
            }, "vessel-suite-le-race1");
            Thread t2 = new Thread(new Runnable() {
                @Override
                public void run() {
                    try {
                        barrier.await(TIMEOUT_MS, TimeUnit.MILLISECONDS);
                        r2.set(suite.lightEngine(42));
                    } catch (Exception e) {
                        throw new RuntimeException(e);
                    }
                }
            }, "vessel-suite-le-race2");
            t1.start();
            t2.start();
            t1.join(TIMEOUT_MS);
            t2.join(TIMEOUT_MS);
            check(r1.get() != null && r1.get() == r2.get(), "concurrent lightEngine(42) calls return same winner");
            for (int i = beforeRace; i < created.size(); i++) {
                VesselLightEngine candidate = created.get(i);
                if (candidate != r1.get()) {
                    checkEq(0, candidate.cachedQueueCapacity(), "discarded duplicate dim light engine shut down");
                }
            }

            check(suite.shutdown(TIMEOUT_MS), "shutdown releases all dimension light engines");
            checkEq(0, dim0.cachedQueueCapacity(), "dim 0 released on shutdown");
            checkEq(0, dim1Fresh.cachedQueueCapacity(), "dim 1 fresh released on shutdown");
            checkEq(0, dimNeg1.cachedQueueCapacity(), "dim -1 released on shutdown");
            checkEq(0, r1.get().cachedQueueCapacity(), "dim 42 released on shutdown");
            check(suite.lightEngine(0) == null && suite.lightEngine(1) == null, "lightEngine(dim) null after shutdown");
        } finally {
            suite.resetForTest();
        }
    }
    private static LevelLightEngineBridge bindSyntheticLightBridge() {
        ClassLoader cl = VesselSuiteTest.class.getClassLoader();
        String nLle = VesselLightSimTest.FakeLevelLightEngine.class.getName().replace('.', '/');
        String nLst = VesselLightSimTest.FakeLayerListener.class.getName().replace('.', '/');
        String nLl = VesselLightSimTest.FakeLightLayer.class.getName().replace('.', '/');
        String nBp = VesselLightSimTest.FakeBlockPos.class.getName().replace('.', '/');
        String nSp = VesselLightSimTest.FakeSectionPos.class.getName().replace('.', '/');
        String nDl = VesselLightSimTest.FakeDataLayer.class.getName().replace('.', '/');
        String cLle = LevelLightEngineBridge.CLS_LEVEL_LIGHT_ENGINE;
        String cLst = LevelLightEngineBridge.CLS_LAYER_LIGHT_EVENT_LISTENER;
        String cLl = LevelLightEngineBridge.CLS_LIGHT_LAYER;
        String cBp = LevelLightEngineBridge.CLS_BLOCK_POS;
        String cSp = LevelLightEngineBridge.CLS_SECTION_POS;
        String cDl = DataLayerAdapter.CLS_DATA_LAYER;
        SymbolTable sym = VesselLightSimTest.buildSyntheticSymbolTable(SymbolTable.MC_1_21_1, new String[][] {
            {"C\t" + cLle, nLle, ""},
            {"C\t" + cLst, nLst, ""},
            {"C\t" + cLl, nLl, ""},
            {"C\t" + cBp, nBp, ""},
            {"C\t" + cSp, nSp, ""},
            {"C\t" + cDl, nDl, ""},
            {"M\t" + cLle + "\trunLightUpdates\t()I", "runUpdates", "()I"},
            {"M\t" + cLle + "\tcheckBlock\t(L" + cBp + ";)V", "markBlock", "(L" + nBp + ";)V"},
            {"M\t" + cLle + "\tgetLayerListener\t(L" + cLl + ";)L" + cLst + ";",
                "listenerFor", "(L" + nLl + ";)L" + nLst + ";"},
            {"M\t" + cLst + "\tgetDataLayerData\t(L" + cSp + ";)L" + cDl + ";",
                "layerFor", "(L" + nSp + ";)L" + nDl + ";"},
            {"M\t" + cSp + "\tof\t(III)L" + cSp + ";", "make", "(III)L" + nSp + ";"},
            {"M\t" + cBp + "\t<init>\t(III)V", "<init>", "(III)V"},
            {"M\t" + cBp + "\tgetX\t()I", "gx", "()I"},
            {"M\t" + cBp + "\tgetY\t()I", "gy", "()I"},
            {"M\t" + cBp + "\tgetZ\t()I", "gz", "()I"},
            {"M\t" + cBp + "\tasLong\t()J", "packed", "()J"},
            {"F\t" + cDl + "\tdata", "data", "[B"},
            {"F\t" + cDl + "\tdefaultValue", "defaultValue", "I"},
            {"M\t" + cDl + "\tgetData\t()[B", "getData", "()[B"},
            {"M\t" + cDl + "\tisEmpty\t()Z", "isEmpty", "()Z"},
            {"M\t" + cDl + "\tisDefinitelyHomogenous\t()Z", "isDefinitelyHomogenous", "()Z"},
            {"M\t" + cDl + "\tfill\t(I)V", "fill", "(I)V"},
            {"M\t" + cDl + "\tget\t(III)I", "get", "(III)I"},
            {"M\t" + cDl + "\tset\t(IIII)V", "set", "(IIII)V"},
        });
        return LevelLightEngineBridge.bind(sym, cl, 16, new HostDiagRing());
    }

    private static void testHotLoopGateAdapterLifecycleAndRollback() {
        resetGlobals();
        final AtomicBoolean failLight = new AtomicBoolean(false);
        final AtomicBoolean observedDuringUnpublishedStart = new AtomicBoolean(false);
        final AtomicBoolean vetoDuringUnpublishedStart = new AtomicBoolean(true);
        final AtomicReference<VesselSuite> suiteRef = new AtomicReference<VesselSuite>();
        final VesselSuite suite = new VesselSuite(
            1,
            TEST_THREAD_PREFIX + "hlg-lc-",
            System::nanoTime,
            new IntFunction<VesselLightEngine>() {
                @Override
                public VesselLightEngine apply(int ver) {
                    VesselSuite s = suiteRef.get();
                    if (s != null) {
                        observedDuringUnpublishedStart.set(
                            VesselRuntime.hotLoopGate != null && s.hotLoopGateAdapter() == null
                        );
                        boolean prevEnabled = VesselPatchHooks.ENABLED;
                        VesselPatchHooks.setEnabled(true);
                        try {
                            vetoDuringUnpublishedStart.set(VesselRuntime.vetoSectionCompile(new Object()));
                        } finally {
                            VesselPatchHooks.setEnabled(prevEnabled);
                        }
                    }
                    if (failLight.get()) {
                        throw new IllegalStateException("synthetic-hlg-light-fail");
                    }
                    return VesselLightEngine.forVersion(ver);
                }
            },
            new Supplier<VesselServerAccel>() {
                @Override
                public VesselServerAccel get() {
                    return new VesselServerAccel();
                }
            }
        );
        suiteRef.set(suite);
        final LevelLightEngineBridge lightBridge = LevelLightEngineBridge.bind(
            SymbolTable.identity(SymbolTable.MC_26_1_2), VesselSuiteTest.class.getClassLoader(), null
        );
        final VesselServerAccel dummyAccel = new VesselServerAccel();
        final ServerTickBridge tickBridge = ServerTickBridge.bind(
            dummyAccel, SymbolTable.identity(SymbolTable.MC_26_1_2), VesselSuiteTest.class.getClassLoader(), null
        );
        try {
            // resetForTest clears any stray hot-loop gate while stopped.
            VesselRuntime.setHotLoopGateAdapter(new VesselRuntime.HotLoopGateAdapter() {
                @Override
                public boolean vetoSectionCompile(Object task) {
                    return true;
                }
            });
            check(VesselRuntime.hotLoopGate != null, "stray hotLoopGate installed before resetForTest");
            suite.resetForTest();
            check(VesselRuntime.hotLoopGate == null, "resetForTest cleared stray hotLoopGate");
            check(suite.hotLoopGateAdapter() == null, "hotLoopGateAdapter null while stopped");

            // Unpublished STATE_STARTING rollback clears VesselRuntime.hotLoopGate.
            StubTerrainGl stubGl = new StubTerrainGl();
            suite.setTerrainGl(stubGl);
            check(suite.applyConfig(VesselConfigBridge.KEY_MDI_TERRAIN, "true"), "enable mdi_terrain for rollback check");
            failLight.set(true);
            expectThrows(IllegalStateException.class, "unpublished start rollback propagates", new Runnable() {
                @Override
                public void run() {
                    suite.initialize(HostAbi.MC_1_21_1, false);
                }
            });
            check(observedDuringUnpublishedStart.get(), "hotLoopGate bound and getter hidden during STATE_STARTING");
            check(!vetoDuringUnpublishedStart.get(), "hotLoopGate fails open during STATE_STARTING");
            check(VesselRuntime.hotLoopGate == null, "unpublished STATE_STARTING rollback cleared VesselRuntime.hotLoopGate");
            check(suite.hotLoopGateAdapter() == null, "hotLoopGateAdapter null after unpublished rollback");
            check(!suite.isInitialized(), "suite stopped after unpublished rollback");
            failLight.set(false);

            // Published STATE_STARTING rollback (initial listener VME) clears hotLoopGate and delegates.
            final AtomicBoolean hiddenInListener = new AtomicBoolean(false);
            final AtomicBoolean vetoInListener = new AtomicBoolean(true);
            VesselRuntime.HotLoopGateAdapter preDelegate = new VesselRuntime.HotLoopGateAdapter() {
                @Override
                public boolean onHudRenderHead(Object gui, Object arg) {
                    return true;
                }
            };
            Object preReceiver = new Object();
            suite.setHotLoopGateDelegate(preDelegate);
            suite.setSectionCompileDelegate(preDelegate);
            suite.setLevelLightEngineBridge(lightBridge, preReceiver);
            suite.setServerTickBridge(tickBridge);
            check(suite.hotLoopGateDelegate() == preDelegate, "hotLoopGateDelegate stored pre-init");
            check(suite.sectionCompileDelegate() == preDelegate, "sectionCompileDelegate stored pre-init");
            check(suite.levelLightEngineBridge() == lightBridge, "levelLightEngineBridge stored pre-init");
            check(suite.levelLightEngineReceiver() == preReceiver, "levelLightEngineReceiver stored pre-init");
            check(suite.serverTickBridge() == tickBridge, "serverTickBridge stored pre-init");
            suite.registerSubsystem("hlg-rb-listener", new LifecycleListener() {
                @Override
                public void onConfigChanged(String key, String value, boolean bench, boolean mdi, boolean srv) {
                    hiddenInListener.set(suite.hotLoopGateAdapter() == null && VesselRuntime.hotLoopGate != null);
                    VesselPatchHooks.setEnabled(true);
                    vetoInListener.set(
                        VesselRuntime.vetoSectionCompile(new Object())
                            || VesselRuntime.onHudRenderHead(new Object(), null)
                    );
                    throw new StackOverflowError("synthetic-hlg-starting-vme");
                }
            });
            expectThrows(StackOverflowError.class, "published start rollback propagates VME", new Runnable() {
                @Override
                public void run() {
                    suite.initialize(HostAbi.MC_1_21_1, false);
                }
            });
            check(hiddenInListener.get(), "hotLoopGateAdapter hidden during published STATE_STARTING");
            check(!vetoInListener.get(), "hotLoopGate fails open during published STATE_STARTING");
            check(VesselRuntime.hotLoopGate == null, "published STATE_STARTING rollback cleared VesselRuntime.hotLoopGate");
            check(suite.hotLoopGateAdapter() == null, "hotLoopGateAdapter null after published rollback");
            check(suite.hotLoopGateDelegate() == null, "hotLoopGateDelegate cleared after published rollback");
            check(suite.sectionCompileDelegate() == null, "sectionCompileDelegate cleared after published rollback");
            check(suite.levelLightEngineBridge() == null, "levelLightEngineBridge cleared after published rollback");
            check(suite.levelLightEngineReceiver() == null, "levelLightEngineReceiver cleared after published rollback");
            check(suite.serverTickBridge() == null, "serverTickBridge cleared after published rollback");
            check(!lightBridge.isBound() && !tickBridge.isClosed(), "caller-owned bridges detached without closing");

            // Normal initialize -> shutdown lifecycle and stale adapter ref fail-open.
            suite.setHotLoopGateDelegate(preDelegate);
            suite.setSectionCompileDelegate(preDelegate);
            suite.setLevelLightEngineBridge(lightBridge, preReceiver);
            suite.setServerTickBridge(tickBridge);
            suite.setTerrainGl(stubGl);
            check(suite.initialize(HostAbi.MC_1_21_1, false), "init registers hotLoopGateAdapter");
            VesselRuntime.HotLoopGateAdapter active = suite.hotLoopGateAdapter();
            check(active != null, "hotLoopGateAdapter non-null while running");
            check(VesselRuntime.hotLoopGate == active, "VesselRuntime.hotLoopGate matches suite adapter");

            check(suite.shutdown(TIMEOUT_MS), "shutdown clears hotLoopGateAdapter");
            check(suite.hotLoopGateAdapter() == null, "hotLoopGateAdapter null after shutdown");
            check(VesselRuntime.hotLoopGate == null, "VesselRuntime.hotLoopGate null after shutdown");
            check(suite.hotLoopGateDelegate() == null, "hotLoopGateDelegate null after shutdown");
            check(suite.sectionCompileDelegate() == null, "sectionCompileDelegate null after shutdown");
            check(suite.levelLightEngineBridge() == null, "levelLightEngineBridge null after shutdown");
            check(suite.levelLightEngineReceiver() == null, "levelLightEngineReceiver null after shutdown");
            check(suite.serverTickBridge() == null, "serverTickBridge null after shutdown");
            check(!tickBridge.isClosed(), "shutdown detaches caller-owned ServerTickBridge without closing");

            VesselPatchHooks.setEnabled(true);
            check(!active.vetoSectionCompile(new Object()), "stale adapter vetoSectionCompile fails open");
            check(!active.onHudRenderHead(new Object(), null), "stale adapter onHudRenderHead fails open");
            active.onHudRenderTail(new Object());
            active.onBufferSourceEndBatch(new Object());
            checkEq(Integer.valueOf(-1), Integer.valueOf(active.runLightUpdates(new Object())),
                "stale adapter runLightUpdates fails open");
            active.onCheckLightBlock(new Object(), new Object());
            check(!active.onHopperPushTick(new Object(), new Object(), new Object(), new Object()),
                "stale adapter onHopperPushTick fails open");
            check(active.onGetRecipeFor(new Object(), new Object(), new Object(), new Object()) == null,
                "stale adapter onGetRecipeFor fails open");
            check(!active.onGoalSelectorTick(new Object()), "stale adapter onGoalSelectorTick fails open");
            check(!active.onEntitySectionTick(new Object()), "stale adapter onEntitySectionTick fails open");
            check(!active.shouldSkipBlockEntityRender(new Object()), "stale adapter BE cull fails open");
        } finally {
            lightBridge.close();
            tickBridge.close();
            dummyAccel.onShutdown();
            suite.resetForTest();
        }
    }

    private static void testHotLoopGateAdapterDelegationAndFailOpen() {
        resetGlobals();
        final VesselSuite suite = newTestSuite(1, "hlg-del");
        final LevelLightEngineBridge lightBridge = bindSyntheticLightBridge();
        final LevelLightEngineBridge unboundLightBridge = LevelLightEngineBridge.bind(
            SymbolTable.identity(SymbolTable.MC_26_1_2), VesselSuiteTest.class.getClassLoader(), null
        );
        ServerTickBridge tickBridge = null;
        try {
            check(suite.initialize(HostAbi.MC_1_21_1, false), "init for hot-loop delegation test");
            check(lightBridge.isBound(), "synthetic LevelLightEngineBridge bound");

            final AtomicInteger delegateCalls = new AtomicInteger();
            final AtomicInteger endBatchCalls = new AtomicInteger();
            final AtomicInteger hudTailCalls = new AtomicInteger();
            final AtomicInteger checkLightCalls = new AtomicInteger();
            final AtomicInteger beReads = new AtomicInteger();
            final AtomicBoolean delegateThrow = new AtomicBoolean(false);
            final AtomicBoolean delegateThrowVme = new AtomicBoolean(false);
            final AtomicInteger delegateLightReturn = new AtomicInteger(-1);
            final Optional<String> cachedRecipe = Optional.of("marrow:iron_ingot");

            final VesselRuntime.HotLoopGateAdapter fullDelegate = new VesselRuntime.HotLoopGateAdapter() {
                private void maybeThrow(String op) {
                    delegateCalls.incrementAndGet();
                    if (delegateThrowVme.get()) {
                        throw new InternalError("vme-" + op);
                    }
                    if (delegateThrow.get()) {
                        throw new IllegalStateException("boom-" + op);
                    }
                }

                @Override
                public void onBufferSourceEndBatch(Object source) {
                    maybeThrow("endBatch");
                    endBatchCalls.incrementAndGet();
                }

                @Override
                public boolean onHudRenderHead(Object gui, Object arg) {
                    maybeThrow("hudHead");
                    return true;
                }

                @Override
                public void onHudRenderTail(Object gui) {
                    maybeThrow("hudTail");
                    hudTailCalls.incrementAndGet();
                }

                @Override
                public int runLightUpdates(Object engine) {
                    maybeThrow("runLight");
                    return delegateLightReturn.get();
                }

                @Override
                public void onCheckLightBlock(Object engine, Object pos) {
                    maybeThrow("checkLight");
                    checkLightCalls.incrementAndGet();
                }

                @Override
                public boolean onHopperPushTick(Object level, Object pos, Object state, Object hopper) {
                    maybeThrow("hopper");
                    return true;
                }

                @Override
                public Object onGetRecipeFor(Object mgr, Object type, Object input, Object level) {
                    maybeThrow("recipe");
                    return cachedRecipe;
                }

                @Override
                public boolean onGoalSelectorTick(Object selector) {
                    maybeThrow("goal");
                    return true;
                }

                @Override
                public boolean onEntitySectionTick(Object manager) {
                    maybeThrow("entitySection");
                    return true;
                }
            };

            final int[] bePos = new int[] {8, 72, -40};
            final AtomicInteger beFlags = new AtomicInteger(VesselPatchHooks.CULL_FLAG_NONE);
            final AtomicBoolean beThrow = new AtomicBoolean(false);
            suite.setBlockEntityPosReader(new BlockEntityPosReader() {
                @Override
                public boolean readBlockEntityPos(Object blockEntity, int[] outXyz3) {
                    beReads.incrementAndGet();
                    if (beThrow.get()) {
                        throw new RuntimeException("be-hlg-boom");
                    }
                    System.arraycopy(bePos, 0, outXyz3, 0, 3);
                    return true;
                }

                @Override
                public int readCullFlags(Object blockEntity) {
                    return beFlags.get();
                }
            });

            StubTerrainGl stubGl = new StubTerrainGl();
            suite.setTerrainGl(stubGl);
            suite.setHotLoopGateDelegate(fullDelegate);
            check(suite.applyConfig(VesselConfigBridge.KEY_MDI_TERRAIN, "true"), "mdi_terrain=true");
            check(suite.applyConfig(VesselConfigBridge.KEY_SERVER_ACCEL, "true"), "server_accel=true");
            check(suite.applyConfig(VesselConfigBridge.KEY_ENABLED, "false"), "Arm B enabled=false");

            // Arm B disabled fast path: all callbacks fail open with zero delegate or reader calls.
            check(!VesselPatchHooks.ENABLED, "VesselPatchHooks.ENABLED is false for Arm B");
            check(!VesselRuntime.vetoSectionCompile(new Object()), "Arm B vetoSectionCompile false");
            VesselRuntime.onBufferSourceEndBatch(new Object());
            check(!VesselRuntime.onHudRenderHead(new Object(), null), "Arm B onHudRenderHead false");
            VesselRuntime.onHudRenderTail(new Object());
            checkEq(Integer.valueOf(-1), Integer.valueOf(VesselRuntime.runLightUpdates(new Object())),
                "Arm B runLightUpdates -1");
            VesselRuntime.onCheckLightBlock(new Object(), new Object());
            check(!VesselRuntime.onHopperPushTick(new Object(), new Object(), new Object(), new Object()),
                "Arm B onHopperPushTick false");
            check(VesselRuntime.onGetRecipeFor(new Object(), new Object(), new Object(), new Object()) == null,
                "Arm B onGetRecipeFor null");
            check(!VesselRuntime.onGoalSelectorTick(new Object()), "Arm B onGoalSelectorTick false");
            check(!VesselRuntime.onEntitySectionTick(new Object()), "Arm B onEntitySectionTick false");
            check(!VesselRuntime.shouldSkipBlockEntityRender(new Object()), "Arm B BE cull false");
            checkEq(0, delegateCalls.get(), "Arm B made zero delegate calls");
            checkEq(0, beReads.get(), "Arm B made zero BE reader calls");

            // Enable balanced profile (server_accel stays off until enabled explicitly).
            suite.setHotLoopGateDelegate(null);
            suite.setTerrainGl(null);
            check(suite.applyConfig(VesselConfigBridge.KEY_SERVER_ACCEL, "false"), "server_accel=false");
            check(suite.applyConfig(VesselConfigBridge.KEY_PROFILE, VesselConfigBridge.PROFILE_BALANCED), "apply balanced");
            suite.onFrameBegin(0, 8.0d, 72.0d, 8.0d, 0.0f, 0.0f, 70.0f, 1.5f, 0.05f, 256.0f, 1L);

            // Unset delegates and bridges fail open cleanly.
            check(!VesselRuntime.vetoSectionCompile(new Object()), "unset mdi/gl vetoSectionCompile false");
            VesselRuntime.onBufferSourceEndBatch(new Object());
            Map<String, Object> jsonNoBatcher = asObject(StrictJsonParser.parse(suite.formatStatusJson()));
            check(jsonNoBatcher.get("immediate_batcher") == null,
                "onBufferSourceEndBatch does not lazily allocate immediateBatcher");
            check(!VesselRuntime.onHudRenderHead(new Object(), null), "unset onHudRenderHead false");
            VesselRuntime.onHudRenderTail(new Object());
            checkEq(Integer.valueOf(-1), Integer.valueOf(VesselRuntime.runLightUpdates(new Object())),
                "unset runLightUpdates -1");
            VesselRuntime.onCheckLightBlock(new Object(), new Object());
            check(!VesselRuntime.onHopperPushTick(new Object(), new Object(), new Object(), new Object()),
                "unset onHopperPushTick false");
            check(VesselRuntime.onGetRecipeFor(new Object(), new Object(), new Object(), new Object()) == null,
                "unset onGetRecipeFor null");
            check(!VesselRuntime.onGoalSelectorTick(new Object()), "unset onGoalSelectorTick false");
            check(!VesselRuntime.onEntitySectionTick(new Object()), "unset onEntitySectionTick false");

            // Single-arg shouldSkipBlockEntityRender delegates to bound BlockEntityPosReader / VesselPatchHooks.
            check(VesselRuntime.shouldSkipBlockEntityRender("behind"), "1-arg BE behind skipped");
            bePos[2] = 40;
            check(!VesselRuntime.shouldSkipBlockEntityRender("ahead"), "1-arg BE ahead renders");
            bePos[2] = -40;
            beFlags.set(VesselPatchHooks.CULL_FLAG_BEACON);
            check(!VesselRuntime.shouldSkipBlockEntityRender("beacon"), "1-arg BE beacon exempt");
            beFlags.set(VesselPatchHooks.CULL_FLAG_NONE);
            check(!VesselRuntime.shouldSkipBlockEntityRender(null), "1-arg BE null fails open");
            int readsBeforeMask = beReads.get();
            VesselPatchHooks.disableFeature(VesselPatchHooks.MASK_BE_CULL);
            check(!VesselRuntime.shouldSkipBlockEntityRender("behind"), "1-arg BE mask off fails open");
            checkEq(readsBeforeMask, beReads.get(), "1-arg BE mask off skips reader");
            VesselPatchHooks.enableFeature(VesselPatchHooks.MASK_BE_CULL);
            beThrow.set(true);
            check(!VesselRuntime.shouldSkipBlockEntityRender("behind"), "1-arg BE throwing reader fails open");
            checkEq("shouldSkipBlockEntityRender:HotLoopGateAdapter", suite.lastErrorSource(),
                "1-arg BE throw error source");
            beThrow.set(false);
            suite.resetErrorsForTest();

            // vetoSectionCompile fails open unless a delegate explicitly owns the task while
            // mdiTerrain is enabled, TerrainGl is attached, and an enabled driver bound to it exists.
            final Object ownedTask = new Object();
            final Object resortTask = new Object();
            final AtomicInteger vetoDelegateCalls = new AtomicInteger();
            final AtomicReference<Object> lastVetoTask = new AtomicReference<Object>();
            final AtomicBoolean vetoDelegateThrow = new AtomicBoolean(false);
            final AtomicBoolean vetoDelegateThrowVme = new AtomicBoolean(false);
            final VesselRuntime.HotLoopGateAdapter vetoDelegate = new VesselRuntime.HotLoopGateAdapter() {
                @Override
                public boolean vetoSectionCompile(Object task) {
                    vetoDelegateCalls.incrementAndGet();
                    lastVetoTask.set(task);
                    if (vetoDelegateThrowVme.get()) {
                        throw new InternalError("veto-vme");
                    }
                    if (vetoDelegateThrow.get()) {
                        throw new IllegalStateException("veto-boom");
                    }
                    return task == ownedTask;
                }
            };
            check(!VesselRuntime.vetoSectionCompile(ownedTask), "mdi=false gl=null delegate=null -> false");
            check(suite.applyConfig(VesselConfigBridge.KEY_MDI_TERRAIN, "true"), "mdi=true");
            check(!VesselRuntime.vetoSectionCompile(ownedTask), "mdi=true gl=null delegate=null -> false");
            suite.setTerrainGl(stubGl);
            check(!VesselRuntime.vetoSectionCompile(ownedTask),
                "mdi=true gl!=null driver=null delegate=null -> false");
            suite.setHotLoopGateDelegate(vetoDelegate);
            check(!VesselRuntime.vetoSectionCompile(ownedTask),
                "mdi=true gl!=null driver=null (uncreated) -> false");
            checkEq(0, vetoDelegateCalls.get(), "uncreated driver skips veto delegate");
            Map<String, Object> jsonNoDriver = asObject(StrictJsonParser.parse(suite.formatStatusJson()));
            check(jsonNoDriver.get("chunk_render_driver") == null,
                "vetoSectionCompile does not lazily allocate chunkRenderDriver");
            suite.setTerrainGl(null);
            VesselChunkRenderDriver driver = suite.chunkRenderDriver();
            check(!VesselRuntime.vetoSectionCompile(ownedTask), "created driver without gl -> false");
            suite.setTerrainGl(stubGl);
            check(suite.applyConfig(VesselConfigBridge.KEY_MDI_TERRAIN, "false"), "mdi=false with driver");
            check(!VesselRuntime.vetoSectionCompile(ownedTask), "mdi=false with driver+delegate -> false");
            check(suite.applyConfig(VesselConfigBridge.KEY_MDI_TERRAIN, "true"), "mdi=true with driver");
            driver.setEnabled(false);
            check(!VesselRuntime.vetoSectionCompile(ownedTask), "disabled driver -> false");
            driver.setEnabled(true);
            driver.setGl(null);
            check(!VesselRuntime.vetoSectionCompile(ownedTask), "driver.setGl(null) -> false");
            driver.setGl(new StubTerrainGl());
            check(!VesselRuntime.vetoSectionCompile(ownedTask), "mismatched driver.gl() -> false");
            driver.setGl(stubGl);
            check(!VesselRuntime.vetoSectionCompile(null), "null task -> false");
            checkEq(0, vetoDelegateCalls.get(), "precondition failures skip veto delegate");
            suite.setHotLoopGateDelegate(null);
            check(!VesselRuntime.vetoSectionCompile(ownedTask),
                "created enabled driver with gl still fails open when delegate is null");
            suite.setHotLoopGateDelegate(vetoDelegate);
            check(!VesselRuntime.vetoSectionCompile(resortTask), "delegate-rejected resort task -> false");
            check(lastVetoTask.get() == resortTask, "delegate received exact resort task");
            check(VesselRuntime.vetoSectionCompile(ownedTask), "delegate-owned compile task -> true");
            check(lastVetoTask.get() == ownedTask, "delegate received exact owned task");
            suite.setTerrainGl(null);
            check(!VesselRuntime.vetoSectionCompile(ownedTask), "detaching TerrainGl reverts veto to false");
            driver.setGl(stubGl);
            check(!VesselRuntime.vetoSectionCompile(ownedTask), "driver.gl alone without suite TerrainGl -> false");
            driver.setGl(null);
            suite.setTerrainGl(stubGl);
            suite.resetErrorsForTest();
            vetoDelegateThrow.set(true);
            check(!VesselRuntime.vetoSectionCompile(ownedTask), "throwing veto delegate fails open");
            checkEq("vetoSectionCompile:HotLoopGateAdapter", suite.lastErrorSource(), "veto throw source");
            vetoDelegateThrow.set(false);
            vetoDelegateThrowVme.set(true);
            expectThrows(InternalError.class, "veto delegate VME propagates", new Runnable() {
                @Override
                public void run() {
                    VesselRuntime.vetoSectionCompile(ownedTask);
                }
            });
            vetoDelegateThrowVme.set(false);
            suite.setHotLoopGateDelegate(null);
            suite.resetErrorsForTest();

            // LevelLightEngineBridge direct wiring (unbound bridge or missing receiver fails open;
            // identity-bound receiver queues/drains, unload clears).
            VesselLightSimTest.FakeLevelLightEngine fakeLle = new VesselLightSimTest.FakeLevelLightEngine();
            VesselLightSimTest.FakeBlockPos fakePos = new VesselLightSimTest.FakeBlockPos(8, 64, 8);
            SimpleLightStore lightStore = new SimpleLightStore();
            lightStore.setEmission(8, 64, 8, 14);
            suite.setLevelLightEngineBridge(unboundLightBridge, fakeLle);
            VesselRuntime.onCheckLightBlock(fakeLle, fakePos);
            checkEq(Integer.valueOf(-1), Integer.valueOf(VesselRuntime.runLightUpdates(fakeLle)),
                "unbound LevelLightEngineBridge fails open");

            lightBridge.attach(suite.lightEngine(), lightStore);
            suite.setLevelLightEngineBridge(lightBridge);
            check(suite.levelLightEngineReceiver() == null, "1-arg setLevelLightEngineBridge leaves receiver null");
            long failOpensBefore = lightBridge.failOpenCount();
            VesselRuntime.onCheckLightBlock(fakeLle, fakePos);
            checkEq(0, lightBridge.pendingCount(), "bridge without bound receiver does not enqueue");
            checkEq(Integer.valueOf(-1), Integer.valueOf(VesselRuntime.runLightUpdates(fakeLle)),
                "bridge without bound receiver fails open");
            checkEq(Long.valueOf(failOpensBefore), Long.valueOf(lightBridge.failOpenCount()),
                "bridge without bound receiver does not mutate bridge counters");

            suite.setLevelLightEngineBridge(lightBridge, fakeLle);
            check(suite.levelLightEngineReceiver() == fakeLle, "2-arg setLevelLightEngineBridge stores receiver");
            // Partial delegate that only overrides HUD must not block LevelLightEngineBridge.
            final AtomicInteger partialHudCalls = new AtomicInteger();
            suite.setHotLoopGateDelegate(new VesselRuntime.HotLoopGateAdapter() {
                @Override
                public boolean onHudRenderHead(Object gui, Object arg) {
                    partialHudCalls.incrementAndGet();
                    return true;
                }
            });
            VesselRuntime.onCheckLightBlock(fakeLle, fakePos);
            checkEq(1, lightBridge.pendingCount(), "onCheckLightBlock queued on LevelLightEngineBridge");
            // Unloading an unrelated dimension must preserve dim 0 pending light updates.
            suite.onWorldUnload(1);
            checkEq(1, lightBridge.pendingCount(), "onWorldUnload(1) preserved dim 0 light bridge queue");
            long handledBefore = lightBridge.handledUpdates();
            int lightHandled = VesselRuntime.runLightUpdates(fakeLle);
            checkEq(Integer.valueOf(LevelLightEngineBridge.FAIL_OPEN), Integer.valueOf(lightHandled),
                "runLightUpdates fails open to vanilla after draining LevelLightEngineBridge");
            checkEq(Long.valueOf(handledBefore + 1L), Long.valueOf(lightBridge.handledUpdates()),
                "runLightUpdates drained queued update through LevelLightEngineBridge");
            checkEq(0, lightBridge.pendingCount(), "light bridge queue empty after runLightUpdates");
            check(VesselRuntime.onHudRenderHead(new Object(), null) && partialHudCalls.get() == 1,
                "partial delegate onHudRenderHead still active alongside light bridge");
            // Unloading dim 0 clears dim 0 bridge pending queue.
            VesselRuntime.onCheckLightBlock(fakeLle, fakePos);
            checkEq(1, lightBridge.pendingCount(), "re-queued on light bridge");
            suite.onWorldUnload(0);
            checkEq(0, lightBridge.pendingCount(), "onWorldUnload(0) cleared dim 0 light bridge queue");

            // Immediate batcher flush on onBufferSourceEndBatch when sink + MASK_IMMEDIATE_BATCH are active.
            final AtomicInteger flushedQuads = new AtomicInteger();
            final long renderKey = RenderKey.pack(1, 2, 0, false, 0, 0);
            final byte[] quadBytes = new byte[64];
            suite.setImmediateBatchSink(new BatchFlushSink() {
                @Override
                public void flush(long key, ByteBuffer vertices, int vertexCount, int quadCount) {
                    flushedQuads.addAndGet(quadCount);
                }
            });
            VesselImmediateBatcher batcher = suite.immediateBatcher();
            batcher.begin(renderKey);
            batcher.emitQuad(quadBytes, 0, quadBytes.length, 0f, 0f, 10f, 10f);
            batcher.end();
            VesselPatchHooks.disableFeature(VesselPatchHooks.MASK_IMMEDIATE_BATCH);
            VesselRuntime.onBufferSourceEndBatch("src");
            checkEq(0, flushedQuads.get(), "MASK_IMMEDIATE_BATCH off skips endBatch flush");
            VesselPatchHooks.enableFeature(VesselPatchHooks.MASK_IMMEDIATE_BATCH);
            VesselRuntime.onBufferSourceEndBatch("src");
            checkEq(1, flushedQuads.get(), "onBufferSourceEndBatch flushed queued quad with partial delegate");

            // Full delegate + server_accel gate + ServerTickBridge attachment.
            suite.setHotLoopGateDelegate(fullDelegate);
            delegateLightReturn.set(9);
            checkEq(Integer.valueOf(9), Integer.valueOf(VesselRuntime.runLightUpdates(fakeLle)),
                "delegate runLightUpdates >= 0 overrides light bridge");
            delegateLightReturn.set(-1);
            check(lightBridge.checkBlock(fakeLle, fakePos), "queued block for delegate fallthrough check");
            long handledBeforeFallthrough = lightBridge.handledUpdates();
            checkEq(Integer.valueOf(LevelLightEngineBridge.FAIL_OPEN),
                Integer.valueOf(VesselRuntime.runLightUpdates(fakeLle)),
                "delegate runLightUpdates -1 falls through to light bridge and fails open to vanilla");
            checkEq(0, lightBridge.pendingCount(), "delegate -1 fallthrough drained light bridge");
            checkEq(Long.valueOf(handledBeforeFallthrough + 1L), Long.valueOf(lightBridge.handledUpdates()),
                "delegate -1 fallthrough processed queued light update");
            VesselRuntime.onCheckLightBlock(fakeLle, fakePos);
            checkEq(1, checkLightCalls.get(), "delegate onCheckLightBlock called");
            VesselRuntime.onBufferSourceEndBatch("src");
            checkEq(1, endBatchCalls.get(), "delegate onBufferSourceEndBatch called");
            check(VesselRuntime.onHudRenderHead("gui", "arg"), "delegate onHudRenderHead true");
            VesselRuntime.onHudRenderTail("gui");
            checkEq(1, hudTailCalls.get(), "delegate onHudRenderTail called");

            int callsBeforeSrv = delegateCalls.get();
            check(!VesselRuntime.onHopperPushTick("l", "p", "s", "h"), "server_accel=false blocks hopper");
            check(VesselRuntime.onGetRecipeFor("m", "t", "i", "l") == null, "server_accel=false blocks recipe");
            check(!VesselRuntime.onGoalSelectorTick("g"), "server_accel=false blocks goal");
            check(!VesselRuntime.onEntitySectionTick("e"), "server_accel=false blocks entitySection");
            checkEq(callsBeforeSrv, delegateCalls.get(), "server_accel=false skipped server-tick delegate");

            check(suite.applyConfig(VesselConfigBridge.KEY_SERVER_ACCEL, "true"), "server_accel=true for delegate");
            tickBridge = ServerTickBridge.bind(
                suite.serverAccel(),
                SymbolTable.identity(SymbolTable.MC_26_1_2),
                VesselSuiteTest.class.getClassLoader(),
                null
            );
            suite.setServerTickBridge(tickBridge);
            check(suite.serverTickBridge() == tickBridge, "serverTickBridge stored");
            check(VesselRuntime.onHopperPushTick("l", "p", "s", "h"), "delegate onHopperPushTick true");
            check(VesselRuntime.onGetRecipeFor("m", "t", "i", "l") == cachedRecipe, "delegate onGetRecipeFor cached");
            check(VesselRuntime.onGoalSelectorTick("g"), "delegate onGoalSelectorTick true");
            check(VesselRuntime.onEntitySectionTick("e"), "delegate onEntitySectionTick true");

            // Throwing delegate fails open and records error without crashing.
            suite.resetErrorsForTest();
            delegateThrow.set(true);
            VesselRuntime.onBufferSourceEndBatch("src");
            check(!VesselRuntime.onHudRenderHead("gui", "arg"), "throwing onHudRenderHead fails open");
            VesselRuntime.onHudRenderTail("gui");
            checkEq(Integer.valueOf(-1), Integer.valueOf(VesselRuntime.runLightUpdates(fakeLle)),
                "throwing runLightUpdates fails open");
            VesselRuntime.onCheckLightBlock(fakeLle, fakePos);
            check(!VesselRuntime.onHopperPushTick("l", "p", "s", "h"), "throwing onHopperPushTick fails open");
            check(VesselRuntime.onGetRecipeFor("m", "t", "i", "l") == null, "throwing onGetRecipeFor fails open");
            check(!VesselRuntime.onGoalSelectorTick("g"), "throwing onGoalSelectorTick fails open");
            check(!VesselRuntime.onEntitySectionTick("e"), "throwing onEntitySectionTick fails open");
            checkEq(Long.valueOf(9L), Long.valueOf(suite.errorCount()), "9 delegate throw failures recorded");

            // VirtualMachineError propagates.
            delegateThrow.set(false);
            delegateThrowVme.set(true);
            expectThrows(InternalError.class, "delegate VME propagates through HotLoopGateAdapter", new Runnable() {
                @Override
                public void run() {
                    VesselRuntime.onHudRenderHead("gui", "arg");
                }
            });
            delegateThrowVme.set(false);
        } finally {
            lightBridge.close();
            unboundLightBridge.close();
            if (tickBridge != null) {
                tickBridge.close();
            }
            suite.resetForTest();
        }
    }

    private static final class InPlaceLightmapRenderState {
        boolean needsUpdate;
        float blockFactor;
        final float[] skyLightColor = new float[] {1.0f, 1.0f, 1.0f};
    }

    private static final class AlwaysEqualReceiver {
        @Override
        public int hashCode() {
            return 7;
        }

        @Override
        public boolean equals(Object other) {
            return other instanceof AlwaysEqualReceiver;
        }
    }

    private static final class BlockingLightStore implements SectionLightStore {
        private final SimpleLightStore delegate = new SimpleLightStore();
        private final CountDownLatch entered = new CountDownLatch(1);
        private final CountDownLatch release = new CountDownLatch(1);
        private final AtomicBoolean armed = new AtomicBoolean(true);

        @Override
        public byte[] getLightArray(boolean isSky, int sx, int sy, int sz) {
            return delegate.getLightArray(isSky, sx, sy, sz);
        }

        @Override
        public byte[] getOrCreateLightArray(boolean isSky, int sx, int sy, int sz, int fillLevel) {
            return delegate.getOrCreateLightArray(isSky, sx, sy, sz, fillLevel);
        }

        @Override
        public int getBlockEmission(int wx, int wy, int wz) {
            if (armed.compareAndSet(true, false)) {
                entered.countDown();
                try {
                    if (!release.await(TIMEOUT_MS, TimeUnit.MILLISECONDS)) {
                        Thread.currentThread().interrupt();
                    }
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
            }
            return delegate.getBlockEmission(wx, wy, wz);
        }

        @Override
        public int getBlockOpacity(int wx, int wy, int wz) {
            return delegate.getBlockOpacity(wx, wy, wz);
        }
    }

    private static void testLightmapRenderStateGate() {
        resetGlobals();
        final VesselSuite suite = newTestSuite(1, "lm-rs");
        try {
            check(suite.initialize(HostAbi.MC_26_1_2, false), "init for lightmap render-state gate test");
            final AtomicInteger envCalls = new AtomicInteger();
            final AtomicInteger rsCalls = new AtomicInteger();
            final AtomicBoolean rsThrow = new AtomicBoolean(false);
            final AtomicBoolean rsThrowVme = new AtomicBoolean(false);
            final long[] envKey = new long[] {100L};

            suite.setLightmapKeyProvider(new LightmapKeyProvider() {
                @Override
                public boolean readLightmapEnvKey(float partialTick, long[] outEnvKey1) {
                    envCalls.incrementAndGet();
                    outEnvKey1[0] = envKey[0];
                    return true;
                }
            });

            final InPlaceLightmapRenderState reusedState = new InPlaceLightmapRenderState();
            reusedState.needsUpdate = true;
            reusedState.blockFactor = 1.0f;

            // Disabled fails open without calling provider.
            check(!VesselRuntime.shouldSkipLightmapRender(reusedState), "disabled lightmap render fails open");
            checkEq(0, envCalls.get(), "disabled lightmap render skipped provider");

            check(suite.applyConfig(VesselConfigBridge.KEY_PROFILE, VesselConfigBridge.PROFILE_BALANCED), "apply balanced");

            // With only the environment provider bound, shouldSkipLightmapRender always fails open
            // so a reused in-place-mutated render state with Object.hashCode() never goes stale.
            int idHashBefore = reusedState.hashCode();
            check(!VesselRuntime.shouldSkipLightmapRender(reusedState), "no 26.1.2 provider tick 1 renders");
            reusedState.needsUpdate = true;
            reusedState.blockFactor = 0.72f;
            checkEq(idHashBefore, reusedState.hashCode(), "reused state keeps identity hashCode");
            check(!VesselRuntime.shouldSkipLightmapRender(reusedState),
                "no 26.1.2 provider tick 2 with changed blockFactor renders");
            reusedState.needsUpdate = false;
            check(!VesselRuntime.shouldSkipLightmapRender(reusedState),
                "no 26.1.2 provider steady state still fails open");
            check(!VesselRuntime.shouldSkipLightmapRender(null),
                "no 26.1.2 provider null renderState fails open");
            checkEq(0, envCalls.get(), "shouldSkipLightmapRender never consults incomplete env provider");

            // Legacy float-based shouldSkipLightmapUpdate still uses lightmapKeyProvider normally.
            check(!VesselRuntime.shouldSkipLightmapUpdate(0.0f), "legacy update first envKey recomputes");
            check(VesselRuntime.shouldSkipLightmapUpdate(0.0f), "legacy update steady envKey skips");
            envKey[0] = 101L;
            check(!VesselRuntime.shouldSkipLightmapUpdate(0.0f), "legacy update changed envKey recomputes");
            check(VesselRuntime.shouldSkipLightmapUpdate(0.0f), "legacy update steady changed envKey skips");
            int envAfterLegacy = envCalls.get();
            check(!VesselRuntime.shouldSkipLightmapRender(reusedState),
                "primed legacy cache still does not veto shouldSkipLightmapRender");
            check(!VesselRuntime.shouldSkipLightmapRender(null),
                "primed legacy cache still does not veto null shouldSkipLightmapRender");
            checkEq(envAfterLegacy, envCalls.get(), "env provider still uncalled after priming");

            // Custom 26.1.2 provider keying actual fields (including mutable vector elements).
            ToLongFunction<Object> rsProvider = new ToLongFunction<Object>() {
                @Override
                public long applyAsLong(Object renderState) {
                    rsCalls.incrementAndGet();
                    if (rsThrowVme.get()) {
                        throw new InternalError("rs-lm-vme");
                    }
                    if (rsThrow.get()) {
                        throw new IllegalStateException("rs-lm-boom");
                    }
                    InPlaceLightmapRenderState s = (InPlaceLightmapRenderState) renderState;
                    long k = s.needsUpdate ? 1L : 0L;
                    k = k * 31L + (Float.floatToIntBits(s.blockFactor) & 0xFFFF_FFFFL);
                    k = k * 31L + (Float.floatToIntBits(s.skyLightColor[0]) & 0xFFFF_FFFFL);
                    k = k * 31L + (Float.floatToIntBits(s.skyLightColor[1]) & 0xFFFF_FFFFL);
                    k = k * 31L + (Float.floatToIntBits(s.skyLightColor[2]) & 0xFFFF_FFFFL);
                    return k;
                }
            };
            suite.setLightmapRenderStateKeyProvider(rsProvider);
            check(suite.lightmapRenderStateKeyProvider() == rsProvider, "lightmapRenderStateKeyProvider stored");
            check(!VesselRuntime.shouldSkipLightmapRender(null), "null renderState fails open with custom provider");
            checkEq(0, rsCalls.get(), "custom provider not invoked for null renderState");
            check(!VesselRuntime.shouldSkipLightmapRender(reusedState), "custom provider first key recomputes");
            check(VesselRuntime.shouldSkipLightmapRender(reusedState), "custom provider steady key skips");
            reusedState.blockFactor = 0.45f;
            check(!VesselRuntime.shouldSkipLightmapRender(reusedState),
                "custom provider detects in-place blockFactor change");
            check(VesselRuntime.shouldSkipLightmapRender(reusedState),
                "custom provider skips after steady blockFactor");
            reusedState.skyLightColor[2] = 0.5f;
            check(!VesselRuntime.shouldSkipLightmapRender(reusedState),
                "custom provider detects in-place mutable vector change");
            check(VesselRuntime.shouldSkipLightmapRender(reusedState),
                "custom provider skips after steady vector");
            reusedState.needsUpdate = true;
            check(!VesselRuntime.shouldSkipLightmapRender(reusedState),
                "custom provider detects in-place needsUpdate change");
            checkEq(envAfterLegacy, envCalls.get(), "custom provider bypasses legacy lightmapKeyProvider");

            suite.resetErrorsForTest();
            rsThrow.set(true);
            check(!VesselRuntime.shouldSkipLightmapRender(reusedState), "throwing custom provider fails open");
            checkEq("shouldSkipLightmapRender:RenderGateAdapter", suite.lastErrorSource(), "custom throw source");
            rsThrow.set(false);
            rsThrowVme.set(true);
            expectThrows(InternalError.class, "custom provider VME propagates", new Runnable() {
                @Override
                public void run() {
                    VesselRuntime.shouldSkipLightmapRender(reusedState);
                }
            });
            rsThrowVme.set(false);

            // Clearing custom provider reverts to fail-open without touching lightmapKeyProvider.
            suite.setLightmapRenderStateKeyProvider(null);
            check(suite.lightmapRenderStateKeyProvider() == null, "custom provider cleared");
            check(!VesselRuntime.shouldSkipLightmapRender(reusedState), "cleared provider fails open (1)");
            check(!VesselRuntime.shouldSkipLightmapRender(reusedState), "cleared provider fails open (2)");
            checkEq(envAfterLegacy, envCalls.get(), "cleared provider does not fall back to env provider");

            // Shutdown clears lightmapRenderStateKeyProvider.
            suite.setLightmapRenderStateKeyProvider(rsProvider);
            check(suite.shutdown(TIMEOUT_MS), "shutdown clears lightmap render-state provider");
            check(suite.lightmapRenderStateKeyProvider() == null, "lightmapRenderStateKeyProvider null after shutdown");
        } finally {
            suite.resetForTest();
        }
    }

    private static void testLightBridgeReceiverIdentityIsolation() {
        resetGlobals();
        final VesselSuite suite = newTestSuite(1, "lb-id");
        final LevelLightEngineBridge bridge = bindSyntheticLightBridge();
        try {
            check(suite.initialize(HostAbi.MC_1_21_1, false), "init for receiver identity isolation test");
            check(suite.applyConfig(VesselConfigBridge.KEY_PROFILE, VesselConfigBridge.PROFILE_BALANCED),
                "apply balanced for receiver identity test");
            VesselLightSimTest.FakeLevelLightEngine lleA = new VesselLightSimTest.FakeLevelLightEngine();
            VesselLightSimTest.FakeLevelLightEngine lleB = new VesselLightSimTest.FakeLevelLightEngine();
            VesselLightSimTest.FakeBlockPos posA = new VesselLightSimTest.FakeBlockPos(8, 64, 8);
            VesselLightSimTest.FakeBlockPos posB = new VesselLightSimTest.FakeBlockPos(24, 64, 24);
            SimpleLightStore storeA = new SimpleLightStore();
            storeA.setEmission(8, 64, 8, 14);
            storeA.setEmission(24, 64, 24, 15);
            bridge.attach(suite.lightEngine(), storeA);
            suite.setLevelLightEngineBridge(bridge, lleA);

            // Second valid LevelLightEngine B called first must fall through without touching A.
            VesselRuntime.onCheckLightBlock(lleB, posB);
            checkEq(Integer.valueOf(LevelLightEngineBridge.FAIL_OPEN),
                Integer.valueOf(VesselRuntime.runLightUpdates(lleB)),
                "world B runLightUpdates returns FAIL_OPEN");
            checkEq(0, bridge.pendingCount(), "world B checkBlock did not enter world A queue");
            checkEq(Long.valueOf(0L), Long.valueOf(bridge.failOpenCount()),
                "world B did not mutate world A failOpenCount");
            checkEq(Long.valueOf(0L), Long.valueOf(bridge.handledUpdates()),
                "world B did not execute updates on world A bridge");
            check(storeA.getLightArray(false, 1, 4, 1) == null, "world B did not update world A store");

            // World B and null callbacks while world A has pending work leave world A untouched.
            VesselRuntime.onCheckLightBlock(lleA, posA);
            checkEq(1, bridge.pendingCount(), "world A checkBlock queued");
            VesselRuntime.onCheckLightBlock(lleB, posB);
            VesselRuntime.onCheckLightBlock(null, posB);
            checkEq(1, bridge.pendingCount(), "foreign and null checkBlock left world A queue intact");
            checkEq(Integer.valueOf(LevelLightEngineBridge.FAIL_OPEN),
                Integer.valueOf(VesselRuntime.runLightUpdates(lleB)),
                "world B runLightUpdates while A queued returns FAIL_OPEN");
            checkEq(Integer.valueOf(LevelLightEngineBridge.FAIL_OPEN),
                Integer.valueOf(VesselRuntime.runLightUpdates(null)),
                "null receiver runLightUpdates returns FAIL_OPEN");
            checkEq(1, bridge.pendingCount(), "foreign runLightUpdates did not drain world A queue");

            // Draining world A processes only A's coordinate, does not trigger false
            // vanillaPending, and returns FAIL_OPEN so vanilla also drains its own queue.
            checkEq(Integer.valueOf(LevelLightEngineBridge.FAIL_OPEN),
                Integer.valueOf(VesselRuntime.runLightUpdates(lleA)),
                "world A runLightUpdates returns FAIL_OPEN after draining bridge");
            checkEq(Long.valueOf(1L), Long.valueOf(bridge.handledUpdates()),
                "world A runLightUpdates drained 1 update");
            checkEq(0, bridge.pendingCount(), "world A queue empty after drain");
            check(storeA.getLightArray(false, 0, 4, 0) != null, "world A store updated at posA");
            check(storeA.getLightArray(false, 1, 4, 1) == null, "world A store still untouched at posB");
            checkEq(Integer.valueOf(LevelLightEngineBridge.FAIL_OPEN),
                Integer.valueOf(VesselRuntime.runLightUpdates(lleA)),
                "world A steady runLightUpdates returns FAIL_OPEN for vanilla");
            checkEq(Long.valueOf(1L), Long.valueOf(bridge.handledUpdates()),
                "world A steady runLightUpdates executed no extra updates");
            checkEq(Long.valueOf(0L), Long.valueOf(bridge.failOpenCount()),
                "world A steady runLightUpdates recorded no stale vanillaPending from B");

            // Match uses reference identity (==), not equals().
            AlwaysEqualReceiver eqA = new AlwaysEqualReceiver();
            AlwaysEqualReceiver eqB = new AlwaysEqualReceiver();
            check(eqA.equals(eqB) && eqA != eqB, "equal distinct receivers prepared");
            suite.setLevelLightEngineBridge(bridge, eqA);
            long beforeEq = bridge.failOpenCount();
            checkEq(Integer.valueOf(LevelLightEngineBridge.FAIL_OPEN),
                Integer.valueOf(VesselRuntime.runLightUpdates(eqB)),
                "equals-only receiver returns FAIL_OPEN");
            checkEq(Long.valueOf(beforeEq), Long.valueOf(bridge.failOpenCount()),
                "equals-only receiver rejected before reaching bridge");
            checkEq(Integer.valueOf(LevelLightEngineBridge.FAIL_OPEN),
                Integer.valueOf(VesselRuntime.runLightUpdates(eqA)),
                "identical wrong-class receiver reaches bridge and fails open");
            checkEq(Long.valueOf(beforeEq + 1L), Long.valueOf(bridge.failOpenCount()),
                "identical receiver forwarded to bridge");

            // Clearing bridge with null also clears receiver.
            suite.setLevelLightEngineBridge(null, lleA);
            check(suite.levelLightEngineBridge() == null, "null bridge clears bridge");
            check(suite.levelLightEngineReceiver() == null, "null bridge clears receiver");
        } finally {
            bridge.close();
            suite.resetForTest();
        }
    }

    private static void testLightBridgeDrainsAndFailsOpenWithoutDelegate() {
        resetGlobals();
        final VesselSuite suite = newTestSuite(1, "lb-fo");
        final LevelLightEngineBridge bridge = bindSyntheticLightBridge();
        try {
            check(suite.initialize(HostAbi.MC_1_21_1, false), "init for light bridge fail-open test");
            check(suite.applyConfig(VesselConfigBridge.KEY_PROFILE, VesselConfigBridge.PROFILE_BALANCED),
                "apply balanced for light bridge fail-open test");
            check(suite.hotLoopGateDelegate() == null, "no delegate installed initially");

            VesselLightSimTest.FakeLevelLightEngine fakeLle = new VesselLightSimTest.FakeLevelLightEngine();
            VesselLightSimTest.FakeBlockPos fakePos = new VesselLightSimTest.FakeBlockPos(8, 64, 8);
            SimpleLightStore store = new SimpleLightStore();
            store.setEmission(8, 64, 8, 14);
            bridge.attach(suite.lightEngine(), store);
            suite.setLevelLightEngineBridge(bridge, fakeLle);

            // checkBlock is a notification hook, so vanilla also enqueues the position.
            // With no delegate installed, runLightUpdates drains the bridge and returns FAIL_OPEN
            // on both the draining call and a subsequent steady-state call.
            VesselRuntime.onCheckLightBlock(fakeLle, fakePos);
            checkEq(1, bridge.pendingCount(), "checkBlock queued position on bound bridge");
            checkEq(Integer.valueOf(LevelLightEngineBridge.FAIL_OPEN),
                Integer.valueOf(VesselRuntime.runLightUpdates(fakeLle)),
                "no-delegate runLightUpdates returns FAIL_OPEN on draining call");
            checkEq(0, bridge.pendingCount(), "no-delegate runLightUpdates drained bridge queue");
            checkEq(Long.valueOf(1L), Long.valueOf(bridge.handledUpdates()),
                "no-delegate runLightUpdates executed queued bridge update");
            checkEq(Long.valueOf(0L), Long.valueOf(bridge.failOpenCount()),
                "no-delegate draining call did not increment bridge failOpenCount");
            check(store.getLightArray(false, 0, 4, 0) != null,
                "no-delegate runLightUpdates propagated light into store");

            checkEq(Integer.valueOf(LevelLightEngineBridge.FAIL_OPEN),
                Integer.valueOf(VesselRuntime.runLightUpdates(fakeLle)),
                "no-delegate steady-state runLightUpdates still returns FAIL_OPEN");
            checkEq(Long.valueOf(1L), Long.valueOf(bridge.handledUpdates()),
                "no-delegate steady-state runLightUpdates processed no extra updates");
            checkEq(Long.valueOf(0L), Long.valueOf(bridge.failOpenCount()),
                "no-delegate steady-state call did not increment bridge failOpenCount");

            // An explicit delegate returning >= 0 (including 0) still short-circuits vanilla and bridge.
            final AtomicInteger delegateResult = new AtomicInteger(0);
            suite.setHotLoopGateDelegate(new VesselRuntime.HotLoopGateAdapter() {
                @Override
                public int runLightUpdates(Object engine) {
                    return delegateResult.get();
                }
            });
            VesselRuntime.onCheckLightBlock(fakeLle, fakePos);
            checkEq(1, bridge.pendingCount(), "re-queued position before delegate short-circuit");
            checkEq(Integer.valueOf(0), Integer.valueOf(VesselRuntime.runLightUpdates(fakeLle)),
                "explicit delegate returning 0 short-circuits");
            checkEq(1, bridge.pendingCount(), "delegate 0 left bridge queue untouched");
            delegateResult.set(4);
            checkEq(Integer.valueOf(4), Integer.valueOf(VesselRuntime.runLightUpdates(fakeLle)),
                "explicit delegate returning positive count short-circuits");
            checkEq(1, bridge.pendingCount(), "delegate positive count left bridge queue untouched");
            checkEq(Long.valueOf(1L), Long.valueOf(bridge.handledUpdates()),
                "short-circuiting delegate did not execute bridge updates");

            // Returning a negative count from the delegate drains the bridge and returns FAIL_OPEN.
            delegateResult.set(LevelLightEngineBridge.FAIL_OPEN);
            checkEq(Integer.valueOf(LevelLightEngineBridge.FAIL_OPEN),
                Integer.valueOf(VesselRuntime.runLightUpdates(fakeLle)),
                "delegate returning FAIL_OPEN falls through and returns FAIL_OPEN");
            checkEq(0, bridge.pendingCount(), "delegate FAIL_OPEN fallthrough drained bridge");
            checkEq(Long.valueOf(2L), Long.valueOf(bridge.handledUpdates()),
                "delegate FAIL_OPEN fallthrough executed queued bridge update");
        } finally {
            bridge.close();
            suite.resetForTest();
            resetGlobals();
        }
    }

    private static void testDelayedUnloadFromPriorLifecycleDoesNotTouchNewLightEngine() throws Exception {
        resetGlobals();
        final VesselSuite suite = newTestSuite(1, "le-gen-race");
        final LevelLightEngineBridge bridge = bindSyntheticLightBridge();
        try {
            final VesselLightSimTest.FakeLevelLightEngine fakeLle = new VesselLightSimTest.FakeLevelLightEngine();
            final VesselLightSimTest.FakeBlockPos fakePos = new VesselLightSimTest.FakeBlockPos(4, 64, 4);

            // 1. Delayed onWorldUnload(1) must not remove, shut down, or clear bridge for new gen's dim 1 engine.
            check(suite.initialize(HostAbi.MC_1_21_1, false), "init gen 0 for delayed world unload");
            VesselLightEngine dim1Old = suite.lightEngine(1);
            check(dim1Old != null, "gen 0 dim 1 created");
            runDelayedUnloadAndAssertPreserved(suite, bridge, fakeLle, fakePos, true, 1);

            // 2. Delayed onWorldUnload(0) must not wipe new gen's dim 0 engine or its light bridge queue.
            runDelayedUnloadAndAssertPreserved(suite, bridge, fakeLle, fakePos, true, 0);

            // 3. Delayed onChunkUnload(1, 0, 0) must not evict new gen's dim 1 heightmap.
            runDelayedUnloadAndAssertPreserved(suite, bridge, fakeLle, fakePos, false, 1);

            // 4. Delayed onChunkUnload(0, 0, 0) must not evict new gen's dim 0 heightmap.
            runDelayedUnloadAndAssertPreserved(suite, bridge, fakeLle, fakePos, false, 0);

            // 5. Same-generation unloads still evict and remove normally.
            VesselLightEngine activeDim1 = suite.lightEngine(1);
            SimpleLightStore store = new SimpleLightStore();
            store.setOpacity(0, 80, 0, 15);
            activeDim1.initSkyLightColumn(store, 0, 0);
            checkEq(80, activeDim1.getHeightmapValue(store, 0, 0, 0, 0), "same-gen dim 1 heightmap populated");
            suite.onChunkUnload(1, 0, 0);
            checkEq(0, activeDim1.cachedHeightmapCount(), "same-gen onChunkUnload evicted dim 1");
            activeDim1.initSkyLightColumn(store, 0, 0);
            suite.onWorldUnload(1);
            checkEq(0, activeDim1.cachedQueueCapacity(), "same-gen onWorldUnload shut down dim 1");
            check(suite.lightEngine(1) != activeDim1, "same-gen onWorldUnload removed dim 1 from suite");
        } finally {
            bridge.close();
            suite.resetForTest();
        }
    }

    private static void runDelayedUnloadAndAssertPreserved(
        final VesselSuite suite,
        final LevelLightEngineBridge bridge,
        final VesselLightSimTest.FakeLevelLightEngine fakeLle,
        final VesselLightSimTest.FakeBlockPos fakePos,
        final boolean worldUnload,
        final int dim
    ) throws Exception {
        final String label = (worldUnload ? "onWorldUnload(" : "onChunkUnload(") + dim + ")";
        final CountDownLatch entered = new CountDownLatch(1);
        final CountDownLatch release = new CountDownLatch(1);
        final AtomicReference<Throwable> workerErr = new AtomicReference<Throwable>();
        suite.beforeLightUnloadHookForTest = new Runnable() {
            @Override
            public void run() {
                entered.countDown();
                try {
                    if (!release.await(TIMEOUT_MS, TimeUnit.MILLISECONDS)) {
                        workerErr.set(new AssertionError(label + " hook timed out"));
                    }
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    workerErr.set(e);
                }
            }
        };
        Thread delayed = new Thread(new Runnable() {
            @Override
            public void run() {
                try {
                    if (worldUnload) {
                        suite.onWorldUnload(dim);
                    } else {
                        suite.onChunkUnload(dim, 0, 0);
                    }
                } catch (Throwable t) {
                    workerErr.set(t);
                }
            }
        }, "vessel-delayed-unload-" + dim);
        delayed.start();
        check(entered.await(TIMEOUT_MS, TimeUnit.MILLISECONDS), label + " entered pre-light hook");
        suite.beforeLightUnloadHookForTest = null;

        // Restart into the next shutdownGeneration and populate the fresh engine for `dim`.
        check(suite.shutdown(TIMEOUT_MS), label + " shutdown old gen");
        check(suite.initialize(HostAbi.MC_1_21_1, false), label + " init new gen");
        VesselLightEngine newEngine = suite.lightEngine(dim);
        check(newEngine != null, label + " new gen engine created");
        SimpleLightStore store = new SimpleLightStore();
        store.setOpacity(0, 80, 0, 15);
        newEngine.initSkyLightColumn(store, 0, 0);
        checkEq(80, newEngine.getHeightmapValue(store, 0, 0, 0, 0), label + " new gen roof populated");
        bridge.attach(newEngine, store);
        suite.setLevelLightEngineBridge(bridge, fakeLle);
        check(bridge.checkBlock(fakeLle, fakePos), label + " queued pending light update on new gen bridge");

        release.countDown();
        delayed.join(TIMEOUT_MS);
        check(!delayed.isAlive(), label + " delayed thread finished");
        check(workerErr.get() == null, label + " delayed thread threw no error: " + workerErr.get());
        check(suite.lightEngine(dim) == newEngine, label + " delayed unload kept new gen engine instance");
        checkEq(80, newEngine.getHeightmapValue(store, 0, 0, 0, 0), label + " delayed unload kept new gen roof");
        checkEq(1, newEngine.cachedHeightmapCount(), label + " delayed unload kept new gen heightmap count");
        check(newEngine.cachedQueueCapacity() > 0, label + " delayed unload did not shut down new gen engine");
        checkEq(1, bridge.pendingCount(), label + " delayed unload kept new gen light bridge queue");
        bridge.onWorldUnload();
    }

    private static void testUnloadAfterMatchReleasePreservesReattachedBridgeQueue() throws Exception {
        resetGlobals();
        final VesselSuite suite = newTestSuite(1, "le-post-match");
        final LevelLightEngineBridge bridge = bindSyntheticLightBridge();
        try {
            runPostMatchRestartUnloadCheck(suite, bridge, 0);
            runPostMatchRestartUnloadCheck(suite, bridge, 1);
            runPostMatchSameLifecycleExtraDimCheck(suite, bridge);
            runEngineUnloadOutsideSuiteLockCheck(suite, bridge, 0);
            runEngineUnloadOutsideSuiteLockCheck(suite, bridge, 1);
        } finally {
            bridge.close();
            suite.resetForTest();
        }
    }

    private static void runPostMatchRestartUnloadCheck(
        final VesselSuite suite,
        final LevelLightEngineBridge bridge,
        final int dim
    ) throws Exception {
        final String label = "post-match restart dim " + dim;
        resetGlobals();
        check(suite.initialize(HostAbi.MC_1_21_1, false), label + " init old gen");
        check(suite.applyConfig(VesselConfigBridge.KEY_PROFILE, VesselConfigBridge.PROFILE_BALANCED),
            label + " apply balanced old gen");
        VesselLightSimTest.FakeLevelLightEngine oldLle = new VesselLightSimTest.FakeLevelLightEngine();
        VesselLightSimTest.FakeBlockPos oldPos = new VesselLightSimTest.FakeBlockPos(4, 64, 4);
        VesselLightEngine oldEngine = suite.lightEngine(dim);
        SimpleLightStore oldStore = new SimpleLightStore();
        bridge.attach(oldEngine, oldStore);
        suite.setLevelLightEngineBridge(bridge, oldLle);
        check(bridge.checkBlock(oldLle, oldPos), label + " queued old update");
        checkEq(1, bridge.pendingCount(), label + " old update pending");

        final CountDownLatch entered = new CountDownLatch(1);
        final CountDownLatch release = new CountDownLatch(1);
        final AtomicReference<Throwable> workerErr = new AtomicReference<Throwable>();
        suite.afterLightUnloadMatchHookForTest = new Runnable() {
            @Override
            public void run() {
                entered.countDown();
                try {
                    if (!release.await(TIMEOUT_MS, TimeUnit.MILLISECONDS)) {
                        workerErr.set(new AssertionError(label + " hook timed out"));
                    }
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    workerErr.set(e);
                }
            }
        };
        Thread unloadThread = new Thread(new Runnable() {
            @Override
            public void run() {
                try {
                    suite.onWorldUnload(dim);
                } catch (Throwable t) {
                    workerErr.set(t);
                }
            }
        }, "vessel-post-match-unload-" + dim);
        unloadThread.start();
        check(entered.await(TIMEOUT_MS, TimeUnit.MILLISECONDS), label + " paused after releasing suite lock");
        suite.afterLightUnloadMatchHookForTest = null;
        checkEq(0, bridge.pendingCount(), label + " old queue cleared before releasing suite lock");

        // Restart suite and reattach the same caller-owned bridge to a fresh engine and store.
        check(suite.shutdown(TIMEOUT_MS), label + " shutdown old gen");
        check(suite.initialize(HostAbi.MC_1_21_1, false), label + " init new gen");
        check(suite.applyConfig(VesselConfigBridge.KEY_PROFILE, VesselConfigBridge.PROFILE_BALANCED),
            label + " apply balanced new gen");
        VesselLightSimTest.FakeLevelLightEngine newLle = new VesselLightSimTest.FakeLevelLightEngine();
        VesselLightSimTest.FakeBlockPos newPos = new VesselLightSimTest.FakeBlockPos(8, 64, 8);
        VesselLightEngine newEngine = suite.lightEngine(dim);
        SimpleLightStore newStore = new SimpleLightStore();
        newStore.setEmission(8, 64, 8, 12);
        newStore.setOpacity(0, 80, 0, 15);
        newEngine.initSkyLightColumn(newStore, 0, 0);
        bridge.attach(newEngine, newStore);
        suite.setLevelLightEngineBridge(bridge, newLle);
        check(bridge.checkBlock(newLle, newPos), label + " queued new update");
        checkEq(1, bridge.pendingCount(), label + " new update pending before resume");

        release.countDown();
        unloadThread.join(TIMEOUT_MS);
        check(!unloadThread.isAlive(), label + " old unload thread finished");
        check(workerErr.get() == null, label + " old unload thread error: " + workerErr.get());
        checkEq(1, bridge.pendingCount(), label + " resumed old unload preserved new queue");
        check(suite.lightEngine(dim) == newEngine, label + " new engine retained");
        check(newEngine.cachedQueueCapacity() > 0, label + " new engine still active");
        checkEq(80, newEngine.getHeightmapValue(newStore, 0, 0, 0, 0), label + " new engine heightmap intact");
        long handledBefore = bridge.handledUpdates();
        checkEq(Integer.valueOf(LevelLightEngineBridge.FAIL_OPEN),
            Integer.valueOf(VesselRuntime.runLightUpdates(newLle)),
            label + " runLightUpdates returns FAIL_OPEN after draining new update");
        checkEq(Long.valueOf(handledBefore + 1L), Long.valueOf(bridge.handledUpdates()),
            label + " new update drained after old unload completed");
        check(newStore.getLightArray(false, 0, 4, 0) != null, label + " new store updated");
        checkEq(0, bridge.pendingCount(), label + " new queue empty after drain");
        check(suite.shutdown(TIMEOUT_MS), label + " shutdown new gen");
    }

    private static void runPostMatchSameLifecycleExtraDimCheck(
        final VesselSuite suite,
        final LevelLightEngineBridge bridge
    ) throws Exception {
        final String label = "post-match same-gen dim 1";
        resetGlobals();
        check(suite.initialize(HostAbi.MC_1_21_1, false), label + " init");
        VesselLightSimTest.FakeLevelLightEngine oldLle = new VesselLightSimTest.FakeLevelLightEngine();
        VesselLightSimTest.FakeLevelLightEngine newLle = new VesselLightSimTest.FakeLevelLightEngine();
        VesselLightSimTest.FakeBlockPos pos = new VesselLightSimTest.FakeBlockPos(6, 64, 6);
        VesselLightEngine oldDim1 = suite.lightEngine(1);
        bridge.attach(oldDim1, new SimpleLightStore());
        suite.setLevelLightEngineBridge(bridge, oldLle);
        check(bridge.checkBlock(oldLle, pos), label + " queued old update");

        final CountDownLatch entered = new CountDownLatch(1);
        final CountDownLatch release = new CountDownLatch(1);
        final AtomicReference<Throwable> workerErr = new AtomicReference<Throwable>();
        suite.afterLightUnloadMatchHookForTest = new Runnable() {
            @Override
            public void run() {
                entered.countDown();
                try {
                    if (!release.await(TIMEOUT_MS, TimeUnit.MILLISECONDS)) {
                        workerErr.set(new AssertionError(label + " hook timed out"));
                    }
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    workerErr.set(e);
                }
            }
        };
        Thread unloadThread = new Thread(new Runnable() {
            @Override
            public void run() {
                try {
                    suite.onWorldUnload(1);
                } catch (Throwable t) {
                    workerErr.set(t);
                }
            }
        }, "vessel-post-match-same-gen-1");
        unloadThread.start();
        check(entered.await(TIMEOUT_MS, TimeUnit.MILLISECONDS), label + " paused after match");
        suite.afterLightUnloadMatchHookForTest = null;

        VesselLightEngine newDim1 = suite.lightEngine(1);
        check(newDim1 != null && newDim1 != oldDim1, label + " fresh dim 1 engine created while paused");
        bridge.attach(newDim1, new SimpleLightStore());
        suite.setLevelLightEngineBridge(bridge, newLle);
        check(bridge.checkBlock(newLle, pos), label + " queued new update");

        release.countDown();
        unloadThread.join(TIMEOUT_MS);
        check(!unloadThread.isAlive(), label + " unload finished");
        check(workerErr.get() == null, label + " unload error: " + workerErr.get());
        checkEq(1, bridge.pendingCount(), label + " new dim 1 update survived");
        checkEq(0, oldDim1.cachedQueueCapacity(), label + " old dim 1 shut down");
        check(suite.lightEngine(1) == newDim1, label + " new dim 1 active");
        bridge.onWorldUnload();
        check(suite.shutdown(TIMEOUT_MS), label + " shutdown");
    }

    private static void runEngineUnloadOutsideSuiteLockCheck(
        final VesselSuite suite,
        final LevelLightEngineBridge bridge,
        final int dim
    ) throws Exception {
        final String label = "engine-outside-lock dim " + dim;
        resetGlobals();
        check(suite.initialize(HostAbi.MC_1_21_1, false), label + " init");
        final VesselLightEngine oldEngine = suite.lightEngine(dim);
        final BlockingLightStore blockingStore = new BlockingLightStore();
        final VesselLightSimTest.FakeLevelLightEngine oldLle = new VesselLightSimTest.FakeLevelLightEngine();
        final VesselLightSimTest.FakeLevelLightEngine otherLle = new VesselLightSimTest.FakeLevelLightEngine();
        final VesselLightSimTest.FakeBlockPos pos = new VesselLightSimTest.FakeBlockPos(8, 64, 8);
        bridge.attach(oldEngine, blockingStore);
        suite.setLevelLightEngineBridge(bridge, oldLle);
        check(bridge.checkBlock(oldLle, pos), label + " queued old update");

        final AtomicReference<Throwable> workerErr = new AtomicReference<Throwable>();
        Thread holder = new Thread(new Runnable() {
            @Override
            public void run() {
                try {
                    oldEngine.updateBlockLight(blockingStore, 8, 64, 8);
                } catch (Throwable t) {
                    workerErr.set(t);
                }
            }
        }, "vessel-light-holder-" + dim);
        holder.start();
        check(blockingStore.entered.await(TIMEOUT_MS, TimeUnit.MILLISECONDS),
            label + " holder acquired oldEngine monitor");

        final CountDownLatch afterMatch = new CountDownLatch(1);
        suite.afterLightUnloadMatchHookForTest = new Runnable() {
            @Override
            public void run() {
                afterMatch.countDown();
            }
        };
        Thread unloader = new Thread(new Runnable() {
            @Override
            public void run() {
                try {
                    suite.onWorldUnload(dim);
                } catch (Throwable t) {
                    workerErr.set(t);
                }
            }
        }, "vessel-light-unloader-" + dim);
        unloader.start();
        try {
            check(afterMatch.await(TIMEOUT_MS, TimeUnit.MILLISECONDS),
                label + " unloader passed suite lock without waiting for oldEngine");
            suite.afterLightUnloadMatchHookForTest = null;
            checkEq(0, bridge.pendingCount(), label + " bridge cleared before blocking on oldEngine");

            // Suite-lock operations proceed while unloader waits on oldEngine's monitor.
            VesselLightEngine sibling = suite.lightEngine(dim + 2);
            check(sibling != null && sibling != oldEngine, label + " lightEngine(otherDim) not blocked");
            bridge.attach(sibling, new SimpleLightStore());
            suite.setLevelLightEngineBridge(bridge, otherLle);
            check(bridge.checkBlock(otherLle, pos), label + " queued sibling update");
        } finally {
            blockingStore.release.countDown();
        }
        holder.join(TIMEOUT_MS);
        unloader.join(TIMEOUT_MS);
        check(!holder.isAlive() && !unloader.isAlive(), label + " worker threads finished");
        check(workerErr.get() == null, label + " worker error: " + workerErr.get());
        checkEq(1, bridge.pendingCount(), label + " sibling update survived oldEngine unload/shutdown");
        bridge.onWorldUnload();
        check(suite.shutdown(TIMEOUT_MS), label + " shutdown");
    }

    private static void testConstructorAndArgumentValidation() {
        expectThrows(IllegalArgumentException.class, "0 workers rejected", new Runnable() {
            @Override
            public void run() {
                new VesselSuite(0, "p-");
            }
        });
        expectThrows(IllegalArgumentException.class, "excessive workers rejected", new Runnable() {
            @Override
            public void run() {
                new VesselSuite(VesselChunkIoPool.MAX_WORKERS + 1, "p-");
            }
        });
        expectThrows(NullPointerException.class, "null prefix rejected", new Runnable() {
            @Override
            public void run() {
                new VesselSuite(1, null);
            }
        });
        expectThrows(IllegalArgumentException.class, "empty prefix rejected", new Runnable() {
            @Override
            public void run() {
                new VesselSuite(1, "");
            }
        });
        final VesselSuite suite = newTestSuite(1, "val");
        expectThrows(IllegalArgumentException.class, "null subsystem name rejected", new Runnable() {
            @Override
            public void run() {
                suite.registerSubsystem(null, new LifecycleListener() {});
            }
        });
        expectThrows(IllegalArgumentException.class, "empty subsystem name rejected", new Runnable() {
            @Override
            public void run() {
                suite.registerSubsystem("", new LifecycleListener() {});
            }
        });
        expectThrows(NullPointerException.class, "null listener rejected", new Runnable() {
            @Override
            public void run() {
                suite.registerSubsystem("x", null);
            }
        });
        expectThrows(IllegalStateException.class, "ensureChunkIoPool before init throws", new Runnable() {
            @Override
            public void run() {
                suite.ensureChunkIoPool();
            }
        });
    }

    public static final class PatchedFakeHopper {
        final AtomicInteger bodyCalls = new AtomicInteger();

        public static void push(
            VesselServerAccelTest.FakeLevel lvl,
            VesselServerAccelTest.FakeBlockPos pos,
            VesselServerAccelTest.FakeBlockState st,
            PatchedFakeHopper hopper
        ) {
            if (VesselRuntime.onHopperPushTick(lvl, pos, st, hopper)) {
                return;
            }
            hopper.bodyCalls.incrementAndGet();
        }
    }

    public static final class PatchedFakeRecipeManager {
        final AtomicInteger bodyCalls = new AtomicInteger();
        volatile Optional<?> nextReturn = Optional.empty();

        public Optional<?> lookup(
            VesselServerAccelTest.FakeRecipeType type,
            VesselServerAccelTest.FakeRecipeInput input,
            VesselServerAccelTest.FakeLevel level
        ) {
            Object cached = VesselRuntime.onGetRecipeFor(this, type, input, level);
            if (cached instanceof Optional<?>) {
                return (Optional<?>) cached;
            }
            bodyCalls.incrementAndGet();
            return nextReturn;
        }
    }

    public static final class PatchedFakeGoalSelector {
        final AtomicInteger bodyCalls = new AtomicInteger();

        public void step() {
            if (VesselRuntime.onGoalSelectorTick(this)) {
                return;
            }
            bodyCalls.incrementAndGet();
        }
    }

    public static final class PatchedFakeEntitySectionManager {
        final AtomicInteger bodyCalls = new AtomicInteger();

        public void step() {
            if (VesselRuntime.onEntitySectionTick(this)) {
                return;
            }
            bodyCalls.incrementAndGet();
        }
    }

    private static final class CloseTrackingBatchSink implements BatchFlushSink, AutoCloseable {
        final AtomicInteger closeCalls = new AtomicInteger();

        @Override
        public void flush(long key, ByteBuffer vertices, int vertexCount, int quadCount) {
        }

        @Override
        public void close() {
            closeCalls.incrementAndGet();
        }
    }

    private static ServerTickBridge bindSyntheticServerTickBridge(VesselServerAccel accel) {
        ClassLoader cl = VesselSuiteTest.class.getClassLoader();
        String nLvl = VesselServerAccelTest.FakeLevel.class.getName().replace('.', '/');
        String nSt = VesselServerAccelTest.FakeBlockState.class.getName().replace('.', '/');
        String nBp = VesselServerAccelTest.FakeBlockPos.class.getName().replace('.', '/');
        String nHop = PatchedFakeHopper.class.getName().replace('.', '/');
        String nRt = VesselServerAccelTest.FakeRecipeType.class.getName().replace('.', '/');
        String nRi = VesselServerAccelTest.FakeRecipeInput.class.getName().replace('.', '/');
        String nRm = PatchedFakeRecipeManager.class.getName().replace('.', '/');
        String nGs = PatchedFakeGoalSelector.class.getName().replace('.', '/');
        String nPesm = PatchedFakeEntitySectionManager.class.getName().replace('.', '/');
        SymbolTable sym = VesselLightSimTest.buildSyntheticSymbolTable(SymbolTable.MC_1_21_1, new String[][] {
            {"C\t" + ServerTickBridge.CLS_HOPPER_BLOCK_ENTITY, nHop, ""},
            {"M\t" + ServerTickBridge.CLS_HOPPER_BLOCK_ENTITY + "\tpushItemsTick\t"
                + ServerTickBridge.DESC_HOPPER_PUSH_ITEMS_TICK,
                "push", "(L" + nLvl + ";L" + nBp + ";L" + nSt + ";L" + nHop + ";)V"},
            {"C\t" + ServerTickBridge.CLS_BLOCK_POS, nBp, ""},
            {"M\t" + ServerTickBridge.CLS_BLOCK_POS + "\tgetX\t()I", "x", "()I"},
            {"M\t" + ServerTickBridge.CLS_BLOCK_POS + "\tgetY\t()I", "y", "()I"},
            {"M\t" + ServerTickBridge.CLS_BLOCK_POS + "\tgetZ\t()I", "z", "()I"},
            {"M\t" + ServerTickBridge.CLS_BLOCK_POS + "\tasLong\t()J", "toLong", "()J"},
            {"C\t" + ServerTickBridge.CLS_RECIPE_MANAGER, nRm, ""},
            {"M\t" + ServerTickBridge.CLS_RECIPE_MANAGER + "\tgetRecipeFor\t"
                + ServerTickBridge.DESC_RECIPE_GET_RECIPE_FOR,
                "lookup", "(L" + nRt + ";L" + nRi + ";L" + nLvl + ";)Ljava/util/Optional;"},
            {"C\t" + ServerTickBridge.CLS_GOAL_SELECTOR, nGs, ""},
            {"M\t" + ServerTickBridge.CLS_GOAL_SELECTOR + "\ttick\t()V", "step", "()V"},
            {"C\t" + ServerTickBridge.CLS_PERSISTENT_ENTITY_SECTION_MANAGER, nPesm, ""},
            {"M\t" + ServerTickBridge.CLS_PERSISTENT_ENTITY_SECTION_MANAGER + "\ttick\t()V", "step", "()V"},
        });
        return ServerTickBridge.bind(accel, sym, cl, null);
    }

    private static void testServerTickBridgeDirectFallbackAndIsolation() throws Exception {
        resetGlobals();
        final VesselSuite suite = newTestSuite(1, "stb-fb");
        ServerTickBridge boundBridge = null;
        ServerTickBridge unboundBridge = null;
        try {
            check(suite.applyConfig(VesselConfigBridge.KEY_SERVER_ACCEL, "true"), "enable server_accel");
            check(suite.initialize(HostAbi.MC_1_21_1, false), "init suite for server tick fallback");
            check(suite.applyConfig(VesselConfigBridge.KEY_PROFILE, VesselConfigBridge.PROFILE_BALANCED),
                "apply balanced profile");
            check(suite.applyConfig(VesselConfigBridge.KEY_SERVER_ACCEL, "true"), "re-enable server_accel");
            VesselServerAccel accel = suite.serverAccel();
            check(accel != null, "suite.serverAccel() non-null when enabled");

            boundBridge = bindSyntheticServerTickBridge(accel);
            unboundBridge = ServerTickBridge.bind(
                accel, SymbolTable.identity(SymbolTable.MC_26_1_2), VesselSuiteTest.class.getClassLoader(), null
            );
            check(boundBridge.isAllBound(), "synthetic ServerTickBridge isAllBound");
            check(!unboundBridge.isAnyBound(), "identity ServerTickBridge is unbound");

            final VesselServerAccelTest.FakeLevel lvl = new VesselServerAccelTest.FakeLevel();
            final VesselServerAccelTest.FakeBlockPos pos = new VesselServerAccelTest.FakeBlockPos(3, 65, -2);
            final VesselServerAccelTest.FakeBlockState st = new VesselServerAccelTest.FakeBlockState();
            final PatchedFakeHopper hopper = new PatchedFakeHopper();
            final VesselServerAccelTest.FakeRecipeType rType = new VesselServerAccelTest.FakeRecipeType();
            final VesselServerAccelTest.FakeRecipeInput rInput = new VesselServerAccelTest.FakeRecipeInput();
            final PatchedFakeRecipeManager mgr1 = new PatchedFakeRecipeManager();
            final PatchedFakeRecipeManager mgr2 = new PatchedFakeRecipeManager();
            final PatchedFakeGoalSelector goal = new PatchedFakeGoalSelector();
            final PatchedFakeEntitySectionManager pesm = new PatchedFakeEntitySectionManager();

            final AtomicInteger readerHopperCalls = new AtomicInteger();
            final AtomicInteger readerRecipeCalls = new AtomicInteger();
            final AtomicInteger readerGoalCalls = new AtomicInteger();
            final AtomicBoolean hopperReturn = new AtomicBoolean(true);
            final AtomicBoolean hopperUseExplicitEpoch = new AtomicBoolean(true);
            final AtomicLong hopperEpoch = new AtomicLong(42L);
            final AtomicLong hopperSourceRev = new AtomicLong(11L);
            final AtomicLong hopperTick = new AtomicLong(12L);
            final AtomicBoolean hopperReenter = new AtomicBoolean(false);
            final AtomicReference<Boolean> hopperReenterResult = new AtomicReference<Boolean>();
            final AtomicReference<Throwable> hopperThrow = new AtomicReference<Throwable>();

            final AtomicBoolean recipeReturn = new AtomicBoolean(true);
            final AtomicReference<long[]> recipeExact = new AtomicReference<long[]>(new long[] {101L, 202L});
            final AtomicInteger recipeOffset = new AtomicInteger(0);
            final AtomicInteger recipeLen = new AtomicInteger(2);
            final AtomicInteger recipeWidth = new AtomicInteger(2);
            final AtomicInteger recipeHeight = new AtomicInteger(1);
            final AtomicBoolean recipeExplicitHash = new AtomicBoolean(false);
            final AtomicLong recipeHash = new AtomicLong(0L);
            final AtomicBoolean recipeUseScratch = new AtomicBoolean(true);
            final AtomicInteger recipeEnsureCap = new AtomicInteger(0);
            final AtomicInteger observedScratchLen = new AtomicInteger(-1);
            final AtomicReference<RecipeLookupKey> capturedRecipeKey = new AtomicReference<RecipeLookupKey>();
            final AtomicBoolean recipeReenter = new AtomicBoolean(false);
            final AtomicReference<Object> recipeReenterResult = new AtomicReference<Object>(new Object());
            final AtomicReference<Runnable> recipeSideEffect = new AtomicReference<Runnable>();
            final AtomicReference<Throwable> recipeThrow = new AtomicReference<Throwable>();

            final AtomicBoolean goalReturn = new AtomicBoolean(true);
            final AtomicLong goalTick = new AtomicLong(100L);
            final AtomicBoolean goalReenter = new AtomicBoolean(false);
            final AtomicReference<Boolean> goalReenterResult = new AtomicReference<Boolean>();
            final AtomicReference<Throwable> goalThrow = new AtomicReference<Throwable>();

            final ServerTickKeyReader reader = new ServerTickKeyReader() {
                @Override
                public boolean readHopperTick(Object l, Object p, Object b, Object h, HopperTickKey out) {
                    readerHopperCalls.incrementAndGet();
                    Throwable t = hopperThrow.get();
                    if (t != null) {
                        rethrowUncheckedForTest(t);
                    }
                    if (!hopperReturn.get()) {
                        return false;
                    }
                    check(!out.hasEntityEpoch && out.dim == 0 && out.currentTick == 0L,
                        "HopperTickKey reset before reader call");
                    out.dim = 0;
                    out.x = 3;
                    out.y = 65;
                    out.z = -2;
                    out.sourceRev = hopperSourceRev.get();
                    out.destRev = 22L;
                    if (hopperUseExplicitEpoch.get()) {
                        out.setEntityEpoch(hopperEpoch.get());
                    }
                    out.blockState = 7;
                    out.redstoneLocked = false;
                    out.currentTick = hopperTick.get();
                    if (hopperReenter.compareAndSet(true, false)) {
                        hopperReenterResult.set(Boolean.valueOf(VesselRuntime.onHopperPushTick(l, p, b, h)));
                    }
                    return true;
                }

                @Override
                public boolean readRecipeKey(Object m, Object ty, Object in, Object l, RecipeLookupKey out) {
                    readerRecipeCalls.incrementAndGet();
                    capturedRecipeKey.set(out);
                    Throwable t = recipeThrow.get();
                    if (t != null) {
                        rethrowUncheckedForTest(t);
                    }
                    if (!recipeReturn.get()) {
                        return false;
                    }
                    check(out.exactKey == null && out.exactKeyLen == 0 && !out.hasIngredientKeyHash,
                        "RecipeLookupKey reset before reader call");
                    out.recipeTypeId = 5;
                    out.width = recipeWidth.get();
                    out.height = recipeHeight.get();
                    int cap = recipeEnsureCap.get();
                    long[] src = recipeExact.get();
                    int len = recipeLen.get();
                    if (cap > 0) {
                        long[] buf = out.ensureExactKeyCapacity(cap);
                        observedScratchLen.set(buf.length);
                        if (src != null && len > 0 && len <= buf.length) {
                            System.arraycopy(src, 0, buf, 0, len);
                        }
                        out.exactKeyLen = len;
                    } else if (recipeUseScratch.get() && src != null && len >= 0 && len <= src.length) {
                        long[] buf = out.ensureExactKeyCapacity(len);
                        observedScratchLen.set(buf.length);
                        if (len > 0) {
                            System.arraycopy(src, 0, buf, 0, len);
                        }
                        out.exactKeyLen = len;
                    } else {
                        out.exactKey = src;
                        out.exactKeyOffset = recipeOffset.get();
                        out.exactKeyLen = len;
                    }
                    if (recipeExplicitHash.get()) {
                        out.setIngredientKeyHash(recipeHash.get());
                    }
                    Runnable fx = recipeSideEffect.getAndSet(null);
                    if (fx != null) {
                        fx.run();
                    }
                    if (recipeReenter.compareAndSet(true, false)) {
                        recipeReenterResult.set(VesselRuntime.onGetRecipeFor(m, ty, in, l));
                    }
                    return true;
                }

                @Override
                public boolean readGoalTick(Object selector, GoalTickKey out) {
                    readerGoalCalls.incrementAndGet();
                    Throwable t = goalThrow.get();
                    if (t != null) {
                        rethrowUncheckedForTest(t);
                    }
                    if (!goalReturn.get()) {
                        return false;
                    }
                    check(out.entityId == 0 && out.goalOrSelectorId == 0 && out.currentTick == 0L,
                        "GoalTickKey reset before reader call");
                    out.entityId = 7;
                    out.goalOrSelectorId = 2;
                    out.currentTick = goalTick.get();
                    if (goalReenter.compareAndSet(true, false)) {
                        goalReenterResult.set(Boolean.valueOf(VesselRuntime.onGoalSelectorTick(selector)));
                    }
                    return true;
                }
            };

            // Default ServerTickKeyReader interface methods all fail open.
            ServerTickKeyReader emptyReader = new ServerTickKeyReader() {};
            suite.setServerTickBridge(boundBridge);
            suite.setServerTickKeyReader(null);

            // Reader absent -> all 4 callbacks fail open with zero vanilla invocations.
            boundBridge.recordHopperPushItemsTick(0, 3, 65, -2, 11L, 22L, 42L, 7, false, true, 10L);
            accel.goalCooldownTable().setCooldown(7, 2, 100L, 5L);
            accel.entitySectionBucket().markSectionTracked(0, 0, 0, 0);
            check(!VesselRuntime.onHopperPushTick(lvl, pos, st, hopper), "hopper fails open without reader");
            check(VesselRuntime.onGetRecipeFor(mgr1, rType, rInput, lvl) == null, "recipe fails open without reader");
            check(!VesselRuntime.onGoalSelectorTick(goal), "goal fails open without reader");
            check(!VesselRuntime.onEntitySectionTick(pesm), "entitySection fails open without delegate");

            // Unbound bridge skips reader and does not increment failOpenCount.
            long unboundFailOpens = unboundBridge.failOpenCount();
            suite.setServerTickBridge(unboundBridge);
            suite.setServerTickKeyReader(reader);
            check(!VesselRuntime.onHopperPushTick(lvl, pos, st, hopper), "unbound hopper fails open");
            check(VesselRuntime.onGetRecipeFor(mgr1, rType, rInput, lvl) == null, "unbound recipe fails open");
            check(!VesselRuntime.onGoalSelectorTick(goal), "unbound goal fails open");
            check(!VesselRuntime.onEntitySectionTick(pesm), "unbound entitySection fails open");
            checkEq(0, readerHopperCalls.get() + readerRecipeCalls.get() + readerGoalCalls.get(),
                "unbound bridge skips ServerTickKeyReader");
            checkEq(Long.valueOf(unboundFailOpens), Long.valueOf(unboundBridge.failOpenCount()),
                "unbound bridge failOpenCount untouched");

            // Enabled=false fast path skips reader.
            suite.setServerTickBridge(boundBridge);
            check(suite.applyConfig(VesselConfigBridge.KEY_ENABLED, "false"), "disable vessel");
            check(!VesselRuntime.onHopperPushTick(lvl, pos, st, hopper), "disabled vessel hopper false");
            check(VesselRuntime.onGetRecipeFor(mgr1, rType, rInput, lvl) == null, "disabled vessel recipe null");
            check(!VesselRuntime.onGoalSelectorTick(goal), "disabled vessel goal false");
            checkEq(0, readerHopperCalls.get() + readerRecipeCalls.get() + readerGoalCalls.get(),
                "disabled vessel skips reader");
            check(suite.applyConfig(VesselConfigBridge.KEY_ENABLED, "true"), "re-enable vessel");

            // Re-seed after enable toggle.
            boundBridge.recordHopperPushItemsTick(0, 3, 65, -2, 11L, 22L, 42L, 7, false, true, 10L);
            accel.goalCooldownTable().setCooldown(7, 2, 100L, 5L);

            // Empty default reader methods fail open.
            suite.setServerTickKeyReader(emptyReader);
            check(!VesselRuntime.onHopperPushTick(lvl, pos, st, hopper), "empty reader hopper false");
            check(!VesselRuntime.onGoalSelectorTick(goal), "empty reader goal false");
            suite.setServerTickKeyReader(reader);

            // bridge.setEnabled(false) skips reader.
            boundBridge.setEnabled(false);
            check(!VesselRuntime.onHopperPushTick(lvl, pos, st, hopper), "disabled bridge hopper false");
            check(!VesselRuntime.onGoalSelectorTick(goal), "disabled bridge goal false");
            checkEq(0, readerHopperCalls.get() + readerGoalCalls.get(), "disabled bridge skips reader");
            boundBridge.setEnabled(true);

            // server_accel=false blocks fallback without calling reader.
            check(suite.applyConfig(VesselConfigBridge.KEY_SERVER_ACCEL, "false"), "disable server_accel");
            check(!VesselRuntime.onHopperPushTick(lvl, pos, st, hopper), "server_accel=false hopper false");
            check(VesselRuntime.onGetRecipeFor(mgr1, rType, rInput, lvl) == null, "server_accel=false recipe null");
            check(!VesselRuntime.onGoalSelectorTick(goal), "server_accel=false goal false");
            checkEq(0, readerHopperCalls.get() + readerRecipeCalls.get() + readerGoalCalls.get(),
                "server_accel=false skips reader");
            check(suite.applyConfig(VesselConfigBridge.KEY_SERVER_ACCEL, "true"), "re-enable server_accel");
            boundBridge.recordHopperPushItemsTick(0, 3, 65, -2, 11L, 22L, 42L, 7, false, true, 10L);
            accel.goalCooldownTable().setCooldown(7, 2, 100L, 5L);

            // Hopper fallback: explicit epoch hit, reentrancy safe, patched vanilla method skipped.
            hopperReenter.set(true);
            PatchedFakeHopper.push(lvl, pos, st, hopper);
            checkEq(0, hopper.bodyCalls.get(), "sleeping hopper skipped via patched HEAD_VETO");
            checkEq(Boolean.FALSE, hopperReenterResult.get(), "reentrant hopper lookup fails open");
            check(!VesselRuntime.onHopperPushTick(null, pos, st, hopper), "null hopper level fails open");
            check(!VesselRuntime.onHopperPushTick(lvl, null, st, hopper), "null hopper pos fails open");
            check(!VesselRuntime.onHopperPushTick(lvl, pos, null, hopper), "null hopper state fails open");
            check(!VesselRuntime.onHopperPushTick(lvl, pos, st, null), "null hopper obj fails open");

            // Hopper fallback: implicit epoch uses EntitySectionBucket (after HopperTickKey.reset()).
            hopperUseExplicitEpoch.set(false);
            hopperTick.set(20L);
            PatchedFakeHopper.push(lvl, pos, st, hopper);
            checkEq(1, hopper.bodyCalls.get(), "untracked implicit hopper epoch runs vanilla body");
            for (int sy = 3; sy <= 5; sy++) {
                accel.entitySectionBucket().markSectionTracked(0, 0, sy, -1);
            }
            boundBridge.recordHopperPushItemsTick(0, 3, 65, -2, 11L, 22L, 7, false, true, 20L);
            hopperTick.set(21L);
            check(VesselRuntime.onHopperPushTick(lvl, pos, st, hopper), "tracked implicit hopper epoch skips");
            hopperReturn.set(false);
            check(!VesselRuntime.onHopperPushTick(lvl, pos, st, hopper), "hopper reader=false fails open");
            hopperReturn.set(true);
            hopperSourceRev.set(99L);
            check(!VesselRuntime.onHopperPushTick(lvl, pos, st, hopper), "mismatched sourceRev fails open");
            hopperSourceRev.set(11L);
            hopperUseExplicitEpoch.set(true);
            boundBridge.recordHopperPushItemsTick(0, 3, 65, -2, 11L, 22L, 42L, 7, false, true, 30L);
            hopperTick.set(31L);

            // Recipe fallback: unowned cache fails open.
            long[] posKey = new long[] {101L, 202L};
            long posHash = RecipeLookupCache.hashIngredients(posKey, 0, posKey.length);
            long[] negKey = new long[] {303L};
            long negHash = RecipeLookupCache.hashIngredients(negKey, 0, negKey.length);
            long[] missKey = new long[] {404L};
            long[] emptyKey = new long[0];
            long emptyHash = RecipeLookupCache.hashIngredients(emptyKey, 0, 0);
            accel.recipeLookupCache().put(5, 2, 1, posHash, posKey, posKey.length, "unowned:recipe");
            check(VesselRuntime.onGetRecipeFor(mgr1, rType, rInput, lvl) == null,
                "unowned RecipeLookupCache fails open");
            accel.recipeLookupCache().clear();

            // Populate mgr1 positive, negative, and empty-key entries via getRecipeFor (with reader
            // disabled during seeding because PatchedFakeRecipeManager.lookup fires onGetRecipeFor
            // with our single shared test reader state).
            recipeReturn.set(false);
            mgr1.nextReturn = Optional.of("marrow:steel_ingot");
            Optional<?> seededPos = boundBridge.getRecipeFor(
                mgr1, rType, rInput, lvl, 5, 2, 1, posHash, posKey, posKey.length);
            check(seededPos != null && "marrow:steel_ingot".equals(seededPos.orElse(null)),
                "seeded positive recipe for mgr1");
            mgr1.nextReturn = Optional.empty();
            Optional<?> seededNeg = boundBridge.getRecipeFor(
                mgr1, rType, rInput, lvl, 5, 1, 1, negHash, negKey, negKey.length);
            check(seededNeg != null && !seededNeg.isPresent(), "seeded negative recipe for mgr1");
            mgr1.nextReturn = Optional.of("marrow:empty_grid_recipe");
            Optional<?> seededEmpty = boundBridge.getRecipeFor(
                mgr1, rType, rInput, lvl, 5, 0, 0, emptyHash, emptyKey, 0);
            check(seededEmpty != null && "marrow:empty_grid_recipe".equals(seededEmpty.orElse(null)),
                "seeded empty-key recipe for mgr1");
            recipeReturn.set(true);
            int mgr1CallsAfterSeed = mgr1.bodyCalls.get();

            // Positive hit (auto-hash) + reentrancy guard + no vanilla invocation.
            recipeExact.set(posKey);
            recipeWidth.set(2);
            recipeHeight.set(1);
            recipeLen.set(2);
            recipeExplicitHash.set(false);
            recipeReenter.set(true);
            Optional<?> hitPos = mgr1.lookup(rType, rInput, lvl);
            check(hitPos != null && "marrow:steel_ingot".equals(hitPos.orElse(null)),
                "recipe fallback returns cached Optional.of on positive hit");
            check(recipeReenterResult.get() == null, "reentrant recipe lookup fails open");
            checkEq(mgr1CallsAfterSeed, mgr1.bodyCalls.get(), "recipe positive hit skipped vanilla body");
            check(capturedRecipeKey.get() != null && capturedRecipeKey.get().exactKey == null,
                "RecipeLookupKey.exactKey cleared in finally");

            // Explicit hash positive hit using caller-owned sliced array (not pinned).
            recipeUseScratch.set(false);
            recipeExact.set(new long[] {999L, 101L, 202L, 888L});
            recipeOffset.set(1);
            recipeLen.set(2);
            recipeExplicitHash.set(true);
            recipeHash.set(posHash);
            Object hitSlice = VesselRuntime.onGetRecipeFor(mgr1, rType, rInput, lvl);
            check(hitSlice instanceof Optional<?> && "marrow:steel_ingot".equals(((Optional<?>) hitSlice).orElse(null)),
                "recipe fallback supports explicit hash and sliced caller array");
            check(capturedRecipeKey.get().exactKey == null, "caller-owned exactKey cleared after lookup");
            recipeUseScratch.set(true);
            recipeExplicitHash.set(false);

            // Oversized scratch buffer (> 64) is released on reset and next small request gets default 16.
            recipeExact.set(posKey);
            recipeLen.set(2);
            recipeEnsureCap.set(128);
            VesselRuntime.onGetRecipeFor(mgr1, rType, rInput, lvl);
            check(observedScratchLen.get() >= 128, "oversized ensureExactKeyCapacity allocated >= 128");
            recipeEnsureCap.set(0);
            VesselRuntime.onGetRecipeFor(mgr1, rType, rInput, lvl);
            checkEq(16, observedScratchLen.get(), "oversized scratch buffer released back to default 16");

            // Negative cached hit -> Optional.empty() (not null!).
            recipeExact.set(negKey);
            recipeWidth.set(1);
            recipeHeight.set(1);
            recipeLen.set(1);
            Object hitNeg = VesselRuntime.onGetRecipeFor(mgr1, rType, rInput, lvl);
            check(hitNeg instanceof Optional<?> && !((Optional<?>) hitNeg).isPresent(),
                "recipe fallback returns Optional.empty on cached NO_MATCH");
            checkEq(mgr1CallsAfterSeed, mgr1.bodyCalls.get(), "recipe negative hit skipped vanilla body");

            // Empty 0-length key with null exactKey array.
            recipeUseScratch.set(false);
            recipeExact.set(null);
            recipeOffset.set(0);
            recipeLen.set(0);
            recipeWidth.set(0);
            recipeHeight.set(0);
            Object hitEmpty = VesselRuntime.onGetRecipeFor(mgr1, rType, rInput, lvl);
            check(hitEmpty instanceof Optional<?>
                && "marrow:empty_grid_recipe".equals(((Optional<?>) hitEmpty).orElse(null)),
                "recipe fallback supports 0-length null exactKey");
            recipeUseScratch.set(true);

            // Miss returns null without calling vanilla via bridge; invalid keys fail open with 0 errors.
            recipeExact.set(missKey);
            recipeWidth.set(1);
            recipeHeight.set(1);
            recipeLen.set(1);
            check(VesselRuntime.onGetRecipeFor(mgr1, rType, rInput, lvl) == null, "recipe miss returns null");
            checkEq(mgr1CallsAfterSeed, mgr1.bodyCalls.get(), "recipe miss did not invoke vanilla from bridge");
            suite.resetErrorsForTest();
            recipeWidth.set(-1);
            check(VesselRuntime.onGetRecipeFor(mgr1, rType, rInput, lvl) == null, "negative width fails open");
            recipeWidth.set(1);
            recipeUseScratch.set(false);
            recipeExact.set(new long[2]);
            recipeOffset.set(1);
            recipeLen.set(3);
            check(VesselRuntime.onGetRecipeFor(mgr1, rType, rInput, lvl) == null, "oob slice fails open");
            recipeLen.set(-1);
            check(VesselRuntime.onGetRecipeFor(mgr1, rType, rInput, lvl) == null, "negative len fails open");
            recipeUseScratch.set(true);
            checkEq(Long.valueOf(0L), Long.valueOf(suite.errorCount()), "invalid recipe keys record 0 errors");

            // Null or foreign RecipeManager fails open without invoking reader.
            int recipeReadsBefore = readerRecipeCalls.get();
            check(VesselRuntime.onGetRecipeFor(null, rType, rInput, lvl) == null, "null mgr fails open");
            check(VesselRuntime.onGetRecipeFor(mgr2, rType, rInput, lvl) == null, "foreign mgr2 fails open");
            checkEq(recipeReadsBefore, readerRecipeCalls.get(), "null/foreign mgr skips reader");

            // Reload / manager-swap race during readRecipeKey discards mgr2's cached entry.
            final ServerTickBridge bridgeRef = boundBridge;
            recipeExact.set(posKey);
            recipeWidth.set(2);
            recipeHeight.set(1);
            recipeLen.set(2);
            recipeSideEffect.set(new Runnable() {
                @Override
                public void run() {
                    mgr2.nextReturn = Optional.of("marrow:mgr2_poison");
                    bridgeRef.getRecipeFor(mgr2, rType, rInput, lvl, 5, 2, 1, posHash, posKey, posKey.length);
                }
            });
            check(VesselRuntime.onGetRecipeFor(mgr1, rType, rInput, lvl) == null,
                "manager swap during readRecipeKey discards foreign recipe");
            Object mgr2Hit = VesselRuntime.onGetRecipeFor(mgr2, rType, rInput, lvl);
            check(mgr2Hit instanceof Optional<?> && "marrow:mgr2_poison".equals(((Optional<?>) mgr2Hit).orElse(null)),
                "new owning mgr2 serves its own cached recipe");

            // Goal fallback: active cooldown vetoes, reentrancy safe, expiry runs vanilla body.
            goalTick.set(100L);
            goalReenter.set(true);
            goal.step();
            checkEq(0, goal.bodyCalls.get(), "cooled goal skipped via patched HEAD_VETO");
            checkEq(Boolean.FALSE, goalReenterResult.get(), "reentrant goal lookup fails open");
            goalTick.set(104L);
            check(VesselRuntime.onGoalSelectorTick(goal), "goal still cooled at tick 104");
            check(!VesselRuntime.onGoalSelectorTick(null), "null goal selector fails open");
            goalTick.set(105L);
            goal.step();
            checkEq(1, goal.bodyCalls.get(), "expired goal executes vanilla body");
            accel.goalCooldownTable().setCooldown(7, 2, 110L, 5L);
            goalTick.set(111L);
            goalReturn.set(false);
            check(!VesselRuntime.onGoalSelectorTick(goal), "goal reader=false fails open");
            goalReturn.set(true);

            // Entity section manager fallback stays fail-open without delegate (even with empty section).
            accel.entitySectionBucket().markSectionTracked(0, 0, 0, 0);
            check(!VesselRuntime.onEntitySectionTick(pesm), "entitySection stays fail-open without delegate");
            pesm.step();
            checkEq(1, pesm.bodyCalls.get(), "entitySection patched step executes once without recursion");

            // Delegate strict priority: even false/null delegate return skips direct bridge fallback.
            int rHopBefore = readerHopperCalls.get();
            int rRecBefore = readerRecipeCalls.get();
            int rGoalBefore = readerGoalCalls.get();
            suite.setHotLoopGateDelegate(new VesselRuntime.HotLoopGateAdapter() {
                @Override
                public boolean onHopperPushTick(Object l, Object p, Object s, Object h) {
                    return false;
                }

                @Override
                public Object onGetRecipeFor(Object m, Object t, Object i, Object l) {
                    return null;
                }

                @Override
                public boolean onGoalSelectorTick(Object s) {
                    return false;
                }

                @Override
                public boolean onEntitySectionTick(Object m) {
                    return true;
                }
            });
            check(!VesselRuntime.onHopperPushTick(lvl, pos, st, hopper), "delegate false overrides sleeping hopper");
            check(VesselRuntime.onGetRecipeFor(mgr2, rType, rInput, lvl) == null,
                "delegate null overrides cached recipe");
            check(!VesselRuntime.onGoalSelectorTick(goal), "delegate false overrides cooled goal");
            check(VesselRuntime.onEntitySectionTick(pesm), "delegate true handles entitySection");
            checkEq(rHopBefore, readerHopperCalls.get(), "delegate skipped hopper reader");
            checkEq(rRecBefore, readerRecipeCalls.get(), "delegate skipped recipe reader");
            checkEq(rGoalBefore, readerGoalCalls.get(), "delegate skipped goal reader");
            suite.setHotLoopGateDelegate(null);

            // Fault isolation: RuntimeException recorded & fail-open; VME & ThreadDeath propagate.
            suite.resetErrorsForTest();
            hopperThrow.set(new IllegalStateException("hopper-reader-boom"));
            check(!VesselRuntime.onHopperPushTick(lvl, pos, st, hopper), "throwing hopper reader fails open");
            checkEq("onHopperPushTick:ServerTickBridge", suite.lastErrorSource(), "hopper throw source");
            hopperThrow.set(null);
            check(VesselRuntime.onHopperPushTick(lvl, pos, st, hopper), "hopper guard cleared after throw");

            recipeThrow.set(new IllegalStateException("recipe-reader-boom"));
            check(VesselRuntime.onGetRecipeFor(mgr2, rType, rInput, lvl) == null, "throwing recipe reader fails open");
            checkEq("onGetRecipeFor:ServerTickBridge", suite.lastErrorSource(), "recipe throw source");
            recipeThrow.set(null);
            check(VesselRuntime.onGetRecipeFor(mgr2, rType, rInput, lvl) instanceof Optional<?>,
                "recipe guard cleared after throw");

            goalThrow.set(new IllegalStateException("goal-reader-boom"));
            check(!VesselRuntime.onGoalSelectorTick(goal), "throwing goal reader fails open");
            checkEq("onGoalSelectorTick:ServerTickBridge", suite.lastErrorSource(), "goal throw source");
            goalThrow.set(null);
            check(VesselRuntime.onGoalSelectorTick(goal), "goal guard cleared after throw");

            hopperThrow.set(new InternalError("hopper-reader-vme"));
            expectThrows(InternalError.class, "hopper reader VME propagates through VesselRuntime", new Runnable() {
                @Override
                public void run() {
                    VesselRuntime.onHopperPushTick(lvl, pos, st, hopper);
                }
            });
            hopperThrow.set(null);
            check(VesselRuntime.onHopperPushTick(lvl, pos, st, hopper), "hopper guard cleared after VME");

            goalThrow.set(new ThreadDeath());
            final VesselRuntime.HotLoopGateAdapter activeAdapter = suite.hotLoopGateAdapter();
            expectThrows(ThreadDeath.class, "goal reader ThreadDeath propagates out of suite adapter", new Runnable() {
                @Override
                public void run() {
                    activeAdapter.onGoalSelectorTick(goal);
                }
            });
            goalThrow.set(null);
            check(VesselRuntime.onGoalSelectorTick(goal), "goal guard cleared after ThreadDeath");

            // Concurrent disable/re-enable race paused before sync invalidates cached hopper skip.
            final CountDownLatch disableHookEntered = new CountDownLatch(1);
            final CountDownLatch releaseDisableHook = new CountDownLatch(1);
            final AtomicBoolean armedHook = new AtomicBoolean(true);
            suite.beforeServerAccelSyncHookForTest = new Runnable() {
                @Override
                public void run() {
                    if (armedHook.compareAndSet(true, false)) {
                        disableHookEntered.countDown();
                        try {
                            if (!releaseDisableHook.await(TIMEOUT_MS, TimeUnit.MILLISECONDS)) {
                                Thread.currentThread().interrupt();
                            }
                        } catch (InterruptedException e) {
                            Thread.currentThread().interrupt();
                        }
                    }
                }
            };
            Thread disabler = new Thread(new Runnable() {
                @Override
                public void run() {
                    suite.applyConfig(VesselConfigBridge.KEY_SERVER_ACCEL, "false");
                }
            }, "vessel-suite-test-stb-disable");
            disabler.start();
            try {
                check(disableHookEntered.await(TIMEOUT_MS, TimeUnit.MILLISECONDS),
                    "disable reached beforeServerAccelSyncHookForTest");
                check(!VesselRuntime.onHopperPushTick(lvl, pos, st, hopper),
                    "hopper fails open while server_accel is disabled awaiting sync");
                check(VesselConfigBridge.applyConfig(VesselConfigBridge.KEY_SERVER_ACCEL, "true"),
                    "re-enable config directly before sync completes");
                check(!VesselRuntime.onHopperPushTick(lvl, pos, st, hopper),
                    "hopper fallback syncs and evicts stale cache across unsynced disable/re-enable");
            } finally {
                releaseDisableHook.countDown();
                disabler.join(TIMEOUT_MS);
                suite.beforeServerAccelSyncHookForTest = null;
                check(!disabler.isAlive(), "disabler thread exited cleanly");
            }

            // Closed bridge skips reader and fails open.
            boundBridge.close();
            int readsBeforeClosed = readerHopperCalls.get();
            check(!VesselRuntime.onHopperPushTick(lvl, pos, st, hopper), "closed bridge hopper fails open");
            checkEq(readsBeforeClosed, readerHopperCalls.get(), "closed bridge skips reader");

            // RecipeLookupKey negative capacity rejected.
            expectThrows(IllegalArgumentException.class, "negative ensureExactKeyCapacity rejected", new Runnable() {
                @Override
                public void run() {
                    new RecipeLookupKey().ensureExactKeyCapacity(-1);
                }
            });
        } finally {
            if (boundBridge != null) {
                boundBridge.close();
            }
            if (unboundBridge != null) {
                unboundBridge.close();
            }
            suite.resetForTest();
        }
    }

    private static void testDirectConfigToggleClearsServerAccelCachesAndVetoes() throws Exception {
        resetGlobals();
        final VesselSuite suite = newTestSuite(1, "direct-cfg-toggle");
        ServerTickBridge boundBridge = null;
        try {
            check(suite.applyConfig(VesselConfigBridge.KEY_SERVER_ACCEL, "true"), "enable server_accel");
            check(suite.initialize(HostAbi.MC_1_21_1, false), "init suite for direct config toggle test");
            check(suite.applyConfig(VesselConfigBridge.KEY_PROFILE, VesselConfigBridge.PROFILE_BALANCED),
                "apply balanced profile");
            check(suite.applyConfig(VesselConfigBridge.KEY_SERVER_ACCEL, "true"), "re-enable server_accel");
            final VesselServerAccel accel = suite.serverAccel();
            check(accel != null, "suite.serverAccel() non-null when enabled");

            boundBridge = bindSyntheticServerTickBridge(accel);
            check(boundBridge.isAllBound(), "synthetic ServerTickBridge isAllBound");

            final VesselServerAccelTest.FakeLevel lvl = new VesselServerAccelTest.FakeLevel();
            final VesselServerAccelTest.FakeBlockPos pos = new VesselServerAccelTest.FakeBlockPos(3, 65, -2);
            final VesselServerAccelTest.FakeBlockState st = new VesselServerAccelTest.FakeBlockState();
            final PatchedFakeHopper hopper = new PatchedFakeHopper();
            final VesselServerAccelTest.FakeRecipeType rType = new VesselServerAccelTest.FakeRecipeType();
            final VesselServerAccelTest.FakeRecipeInput rInput = new VesselServerAccelTest.FakeRecipeInput();
            final PatchedFakeRecipeManager mgr = new PatchedFakeRecipeManager();
            final PatchedFakeGoalSelector goal = new PatchedFakeGoalSelector();
            final long[] posKey = new long[] {101L, 202L};
            final long posHash = RecipeLookupCache.hashIngredients(posKey, 0, posKey.length);

            final AtomicBoolean recipeReaderEnabled = new AtomicBoolean(true);
            final AtomicLong goalTick = new AtomicLong(104L);
            final AtomicReference<Runnable> onHopperRead = new AtomicReference<Runnable>();
            final AtomicReference<Runnable> onRecipeRead = new AtomicReference<Runnable>();
            final AtomicReference<Runnable> onGoalRead = new AtomicReference<Runnable>();

            suite.setServerTickBridge(boundBridge);
            suite.setServerTickKeyReader(new ServerTickKeyReader() {
                @Override
                public boolean readHopperTick(Object l, Object p, Object b, Object h, HopperTickKey out) {
                    out.dim = 0;
                    out.x = 3;
                    out.y = 65;
                    out.z = -2;
                    out.sourceRev = 11L;
                    out.destRev = 22L;
                    out.setEntityEpoch(42L);
                    out.blockState = 7;
                    out.redstoneLocked = false;
                    out.currentTick = 12L;
                    Runnable hook = onHopperRead.getAndSet(null);
                    if (hook != null) {
                        hook.run();
                    }
                    return true;
                }

                @Override
                public boolean readRecipeKey(Object m, Object ty, Object in, Object l, RecipeLookupKey out) {
                    if (!recipeReaderEnabled.get()) {
                        return false;
                    }
                    out.recipeTypeId = 5;
                    out.width = 2;
                    out.height = 1;
                    out.exactKey = posKey;
                    out.exactKeyOffset = 0;
                    out.exactKeyLen = posKey.length;
                    Runnable hook = onRecipeRead.getAndSet(null);
                    if (hook != null) {
                        hook.run();
                    }
                    return true;
                }

                @Override
                public boolean readGoalTick(Object selector, GoalTickKey out) {
                    out.entityId = 7;
                    out.goalOrSelectorId = 2;
                    out.currentTick = goalTick.get();
                    Runnable hook = onGoalRead.getAndSet(null);
                    if (hook != null) {
                        hook.run();
                    }
                    return true;
                }
            });

            // Helper lambda style avoided via explicit seeding: warm hopper, recipe, and goal caches.
            boundBridge.recordHopperPushItemsTick(0, 3, 65, -2, 11L, 22L, 42L, 7, false, true, 10L);
            recipeReaderEnabled.set(false);
            mgr.nextReturn = Optional.of("marrow:steel_ingot");
            Optional<?> seeded = boundBridge.getRecipeFor(
                mgr, rType, rInput, lvl, 5, 2, 1, posHash, posKey, posKey.length
            );
            recipeReaderEnabled.set(true);
            check(seeded != null && "marrow:steel_ingot".equals(seeded.orElse(null)), "seeded recipe");
            accel.goalCooldownTable().setCooldown(7, 2, 100L, 5L);

            check(VesselRuntime.onGoalSelectorTick(goal), "goal cooldown active at tick 104 before toggle");
            check(VesselRuntime.onHopperPushTick(lvl, pos, st, hopper), "hopper sleep active before toggle");
            check(VesselRuntime.onGetRecipeFor(mgr, rType, rInput, lvl) instanceof Optional<?>,
                "recipe hit active before toggle");
            long genBeforeDirect = accel.recipeLookupCache().reloadGeneration();

            // 1. Direct VesselConfigBridge false -> true with no intervening suite query must clear caches.
            check(VesselConfigBridge.applyConfig(VesselConfigBridge.KEY_SERVER_ACCEL, "false"),
                "direct bridge disable server_accel");
            check(VesselConfigBridge.applyConfig(VesselConfigBridge.KEY_SERVER_ACCEL, "true"),
                "direct bridge re-enable server_accel");
            Map<String, Object> unsyncedJson = asObject(StrictJsonParser.parse(suite.formatStatusJson()));
            checkEq(Boolean.FALSE, asObject(unsyncedJson.get("server_accel")).get("enabled"),
                "JSON reports server_accel.enabled=false until direct config disable gen is synced");
            check(!VesselRuntime.onGoalSelectorTick(goal),
                "stale goal cooldown cleared on direct false -> true config toggle");
            check(!VesselRuntime.onHopperPushTick(lvl, pos, st, hopper),
                "stale hopper sleep cleared on direct false -> true config toggle");
            check(VesselRuntime.onGetRecipeFor(mgr, rType, rInput, lvl) == null,
                "stale recipe entry cleared on direct false -> true config toggle");
            check(accel.recipeLookupCache().reloadGeneration() > genBeforeDirect,
                "recipe reloadGeneration advanced after syncing direct disable gen");
            check(suite.serverAccel() == accel && accel.isEnabled(),
                "suite serverAccel remains active after sync");

            // 2. Direct profile=off -> safe + server_accel=true also clears caches.
            accel.goalCooldownTable().setCooldown(7, 2, 100L, 5L);
            check(VesselRuntime.onGoalSelectorTick(goal), "re-armed goal cooldown active");
            check(VesselConfigBridge.applyConfig(VesselConfigBridge.KEY_PROFILE, VesselConfigBridge.PROFILE_OFF),
                "direct bridge profile=off");
            check(VesselConfigBridge.applyConfig(VesselConfigBridge.KEY_PROFILE, VesselConfigBridge.PROFILE_SAFE),
                "direct bridge profile=safe");
            check(VesselConfigBridge.applyConfig(VesselConfigBridge.KEY_SERVER_ACCEL, "true"),
                "direct bridge server_accel=true after profile=off");
            check(!VesselRuntime.onGoalSelectorTick(goal),
                "direct profile=off -> safe + server_accel=true clears goal cooldown");

            // 3. Mid-call direct false -> true race (without syncing yet) rejects stale veto / hit.
            final AtomicReference<Throwable> workerErr = new AtomicReference<Throwable>();
            final Runnable[] toggleModes = new Runnable[] {
                new Runnable() {
                    @Override
                    public void run() {
                        final CountDownLatch done = new CountDownLatch(1);
                        Thread t = new Thread(new Runnable() {
                            @Override
                            public void run() {
                                try {
                                    VesselConfigBridge.applyConfig(VesselConfigBridge.KEY_SERVER_ACCEL, "false");
                                    VesselConfigBridge.applyConfig(VesselConfigBridge.KEY_SERVER_ACCEL, "true");
                                } catch (Throwable err) {
                                    workerErr.compareAndSet(null, err);
                                } finally {
                                    done.countDown();
                                }
                            }
                        }, "vessel-suite-direct-toggle");
                        t.start();
                        try {
                            if (!done.await(TIMEOUT_MS, TimeUnit.MILLISECONDS)) {
                                workerErr.compareAndSet(null, new AssertionError("direct toggle timed out"));
                            }
                            t.join(TIMEOUT_MS);
                        } catch (InterruptedException e) {
                            Thread.currentThread().interrupt();
                            workerErr.compareAndSet(null, e);
                        }
                    }
                }
            };

            // Goal mid-call toggle without intervening sync.
            accel.goalCooldownTable().setCooldown(7, 2, 100L, 5L);
            onGoalRead.set(toggleModes[0]);
            check(!VesselRuntime.onGoalSelectorTick(goal),
                "goal fallback fails open when direct false -> true runs mid-call");
            check(workerErr.get() == null, "no worker error during goal mid-call toggle: " + workerErr.get());
            check(!VesselRuntime.onGoalSelectorTick(goal),
                "subsequent goal tick syncs and clears cooldown");

            // Goal mid-call toggle followed by immediate sync and newly set cooldown still fails open for in-flight call.
            accel.goalCooldownTable().setCooldown(7, 2, 100L, 5L);
            onGoalRead.set(new Runnable() {
                @Override
                public void run() {
                    toggleModes[0].run();
                    VesselServerAccel synced = suite.serverAccel();
                    if (synced != null) {
                        synced.goalCooldownTable().setCooldown(7, 2, 100L, 5L);
                    }
                }
            });
            check(!VesselRuntime.onGoalSelectorTick(goal),
                "in-flight goal fallback fails open even if another thread already synced new config gen");
            check(workerErr.get() == null, "no worker error during synced goal mid-call toggle: " + workerErr.get());
            check(VesselRuntime.onGoalSelectorTick(goal),
                "fresh goal cooldown set after sync applies to subsequent call");

            // Hopper mid-call toggle.
            boundBridge.recordHopperPushItemsTick(0, 3, 65, -2, 11L, 22L, 42L, 7, false, true, 10L);
            check(VesselRuntime.onHopperPushTick(lvl, pos, st, hopper), "hopper re-armed");
            onHopperRead.set(toggleModes[0]);
            check(!VesselRuntime.onHopperPushTick(lvl, pos, st, hopper),
                "hopper fallback fails open when direct false -> true runs mid-call");
            check(workerErr.get() == null, "no worker error during hopper mid-call toggle: " + workerErr.get());
            check(!VesselRuntime.onHopperPushTick(lvl, pos, st, hopper),
                "subsequent hopper tick syncs and clears sleep entry");

            // Recipe mid-call toggle.
            recipeReaderEnabled.set(false);
            mgr.nextReturn = Optional.of("marrow:iron_gear");
            boundBridge.getRecipeFor(mgr, rType, rInput, lvl, 5, 2, 1, posHash, posKey, posKey.length);
            recipeReaderEnabled.set(true);
            check(VesselRuntime.onGetRecipeFor(mgr, rType, rInput, lvl) instanceof Optional<?>, "recipe re-armed");
            onRecipeRead.set(toggleModes[0]);
            check(VesselRuntime.onGetRecipeFor(mgr, rType, rInput, lvl) == null,
                "recipe fallback fails open when direct false -> true runs mid-call");
            check(workerErr.get() == null, "no worker error during recipe mid-call toggle: " + workerErr.get());
            check(VesselRuntime.onGetRecipeFor(mgr, rType, rInput, lvl) == null,
                "subsequent recipe lookup syncs and sees cleared cache");
        } finally {
            if (boundBridge != null) {
                boundBridge.close();
            }
            suite.resetForTest();
        }
    }
    private static void testDirectDisablePublishesSettingsBeforeGeneration() throws Exception {
        resetGlobals();
        final VesselSuite suite = newTestSuite(1, "direct-disable-order");
        ServerTickBridge boundBridge = null;
        try {
            check(suite.applyConfig(VesselConfigBridge.KEY_SERVER_ACCEL, "true"), "enable server_accel");
            check(suite.initialize(HostAbi.MC_1_21_1, false), "init suite for disable ordering test");
            check(suite.applyConfig(VesselConfigBridge.KEY_PROFILE, VesselConfigBridge.PROFILE_BALANCED),
                "apply balanced profile");
            check(suite.applyConfig(VesselConfigBridge.KEY_SERVER_ACCEL, "true"), "re-enable server_accel");
            final VesselServerAccel accel = suite.serverAccel();
            check(accel != null, "suite.serverAccel() active before disable");

            boundBridge = bindSyntheticServerTickBridge(accel);
            final PatchedFakeGoalSelector goal = new PatchedFakeGoalSelector();
            suite.setServerTickBridge(boundBridge);
            suite.setServerTickKeyReader(new ServerTickKeyReader() {
                @Override
                public boolean readGoalTick(Object selector, GoalTickKey out) {
                    out.entityId = 7;
                    out.goalOrSelectorId = 2;
                    out.currentTick = 104L;
                    return true;
                }
            });

            check(accel.goalCooldownTable().setCooldown(7, 2, 100L, 5L), "arm initial goal cooldown");
            check(VesselRuntime.onGoalSelectorTick(goal), "initial cooldown veto active");

            final long genBefore = VesselConfigBridge.serverAccelDisableGeneration();
            final CountDownLatch paused = new CountDownLatch(1);
            final CountDownLatch resume = new CountDownLatch(1);
            final AtomicBoolean writerApplied = new AtomicBoolean(false);
            final AtomicReference<Throwable> writerErr = new AtomicReference<Throwable>();

            VesselConfigBridge.beforeDisableGenIncrementHookForTest = new Runnable() {
                @Override
                public void run() {
                    paused.countDown();
                    try {
                        if (!resume.await(5L, TimeUnit.SECONDS)) {
                            writerErr.set(new AssertionError("timed out waiting to resume config disable"));
                        }
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                        writerErr.set(e);
                    }
                }
            };

            Thread writer = new Thread(new Runnable() {
                @Override
                public void run() {
                    try {
                        writerApplied.set(
                            VesselConfigBridge.applyConfig(VesselConfigBridge.KEY_SERVER_ACCEL, "false"));
                    } catch (Throwable t) {
                        if (t instanceof VirtualMachineError) {
                            writerErr.set(t);
                            throw (VirtualMachineError) t;
                        }
                        writerErr.set(t);
                    } finally {
                        paused.countDown();
                    }
                }
            }, "vcb-disable-order");
            writer.start();

            try {
                check(paused.await(5L, TimeUnit.SECONDS), "writer paused before disable generation increment");
                check(!VesselConfigBridge.isServerAccelEnabled(),
                    "disabled settings are published before serverAccelDisableGeneration increments");
                checkEq(genBefore, VesselConfigBridge.serverAccelDisableGeneration(),
                    "disable generation has not incremented yet while paused");
                check(suite.serverAccel() == null,
                    "concurrent serverAccel() returns null once disabled settings are published");
                check(!VesselRuntime.onGoalSelectorTick(goal),
                    "goal fallback fails open while disable is in progress");
                // Arm a cooldown before the generation increments to verify re-enable cannot skip clearing it.
                accel.goalCooldownTable().setCooldown(7, 2, 100L, 5L);
            } finally {
                resume.countDown();
            }
            writer.join(5000L);
            check(!writer.isAlive(), "disable writer finished");
            check(writerErr.get() == null, "no writer error during disable: " + writerErr.get());
            check(writerApplied.get(), "direct disable applied");
            checkEq(genBefore + 1L, VesselConfigBridge.serverAccelDisableGeneration(),
                "disable generation incremented after disabled settings published");

            // Directly re-enable without querying the suite in between: stale veto must be cleared.
            check(VesselConfigBridge.applyConfig(VesselConfigBridge.KEY_SERVER_ACCEL, "true"),
                "direct re-enable applied");
            check(!VesselRuntime.onGoalSelectorTick(goal),
                "stale goal veto does not survive direct disable/re-enable");
            VesselServerAccel after = suite.serverAccel();
            check(after == accel, "suite.serverAccel() resumes same instance after sync");
            check(after.goalCooldownTable().shouldRunGoal(7, 2, 104L),
                "goal cooldown cleared on sync after direct re-enable");
        } finally {
            VesselConfigBridge.beforeDisableGenIncrementHookForTest = null;
            if (boundBridge != null) {
                boundBridge.close();
            }
            suite.resetForTest();
        }
    }

    private static void testAllEngineSettersClearedWithoutClosingCallerBridges() {
        resetGlobals();
        final VesselSuite suite = newTestSuite(1, "setter-parity");
        final VesselServerAccel callerAccel = new VesselServerAccel();
        final LevelLightEngineBridge lightBridge = LevelLightEngineBridge.bind(
            SymbolTable.identity(SymbolTable.MC_26_1_2), VesselSuiteTest.class.getClassLoader(), null
        );
        final ServerTickBridge tickBridge = ServerTickBridge.bind(
            callerAccel, SymbolTable.identity(SymbolTable.MC_26_1_2), VesselSuiteTest.class.getClassLoader(), null
        );
        final CloseTrackingBatchSink batchSink = new CloseTrackingBatchSink();
        final StubHudGl hudGl = new StubHudGl();
        final StubTerrainGl terrainGl = new StubTerrainGl();
        final EntityAabbReader entityReader = new EntityAabbReader() {
            @Override
            public boolean readEntityAabb(Object entity, double[] outMinMax6) {
                return false;
            }
        };
        final BlockEntityPosReader beReader = new BlockEntityPosReader() {
            @Override
            public boolean readBlockEntityPos(Object blockEntity, int[] outXyz3) {
                return false;
            }
        };
        final LightmapKeyProvider lmProvider = new LightmapKeyProvider() {
            @Override
            public boolean readLightmapEnvKey(float partialTick, long[] outEnvKey1) {
                return false;
            }
        };
        final ToLongFunction<Object> lmStateProvider = new ToLongFunction<Object>() {
            @Override
            public long applyAsLong(Object value) {
                return 0L;
            }
        };
        final Object lightReceiver = new Object();
        final ServerTickKeyReader tickReader = new ServerTickKeyReader() {};
        final VesselRuntime.HotLoopGateAdapter gateDelegate = new VesselRuntime.HotLoopGateAdapter() {};
        final VesselRuntime.HotLoopGateAdapter sectionDelegate = new VesselRuntime.HotLoopGateAdapter() {};
        final VesselPatchHooks.QuadInterner quadInterner = new VesselPatchHooks.QuadInterner() {
            @Override
            public int[] intern(int[] vertices) {
                return vertices;
            }
        };
        try {
            check(suite.initialize(HostAbi.MC_1_21_1, false), "init for setter parity test");
            suite.setHudGl(hudGl);
            suite.setTerrainGl(terrainGl);
            suite.setImmediateBatchSink(batchSink);
            suite.setEntityAabbReader(entityReader);
            suite.setBlockEntityPosReader(beReader);
            suite.setLightmapKeyProvider(lmProvider);
            suite.setLightmapRenderStateKeyProvider(lmStateProvider);
            suite.setLevelLightEngineBridge(lightBridge, lightReceiver);
            suite.setServerTickBridge(tickBridge);
            suite.setServerTickKeyReader(tickReader);
            suite.setHotLoopGateDelegate(gateDelegate);
            suite.setSectionCompileDelegate(sectionDelegate);
            suite.setQuadInterner(quadInterner);

            check(suite.hudGl() == hudGl, "hudGl attached");
            check(suite.terrainGl() == terrainGl, "terrainGl attached");
            check(suite.immediateBatchSink() == batchSink, "immediateBatchSink attached");
            check(suite.entityAabbReader() == entityReader, "entityAabbReader attached");
            check(suite.blockEntityPosReader() == beReader, "blockEntityPosReader attached");
            check(suite.lightmapKeyProvider() == lmProvider, "lightmapKeyProvider attached");
            check(suite.lightmapRenderStateKeyProvider() == lmStateProvider, "lightmapRenderStateKeyProvider attached");
            check(suite.levelLightEngineBridge() == lightBridge, "levelLightEngineBridge attached");
            check(suite.levelLightEngineReceiver() == lightReceiver, "levelLightEngineReceiver attached");
            check(suite.serverTickBridge() == tickBridge, "serverTickBridge attached");
            check(suite.serverTickKeyReader() == tickReader, "serverTickKeyReader attached");
            check(suite.hotLoopGateDelegate() == gateDelegate, "hotLoopGateDelegate attached");
            check(suite.sectionCompileDelegate() == sectionDelegate, "sectionCompileDelegate attached");
            check(suite.quadInterner() == quadInterner, "quadInterner attached");

            check(suite.shutdown(TIMEOUT_MS), "shutdown clears all engine setters");
            checkAllSettersNull(suite, "shutdown");
            check(!tickBridge.isClosed(), "shutdown did not close caller-owned ServerTickBridge");
            checkEq(0, batchSink.closeCalls.get(), "shutdown did not close caller-owned BatchFlushSink");
            check(lightBridge.isEnabled(),
                "shutdown did not close caller-owned LevelLightEngineBridge");

            // Re-attach while stopped and verify resetForTest clears all without closing.
            suite.setHudGl(hudGl);
            suite.setTerrainGl(terrainGl);
            suite.setImmediateBatchSink(batchSink);
            suite.setEntityAabbReader(entityReader);
            suite.setBlockEntityPosReader(beReader);
            suite.setLightmapKeyProvider(lmProvider);
            suite.setLightmapRenderStateKeyProvider(lmStateProvider);
            suite.setLevelLightEngineBridge(lightBridge, lightReceiver);
            suite.setServerTickBridge(tickBridge);
            suite.setServerTickKeyReader(tickReader);
            suite.setHotLoopGateDelegate(gateDelegate);
            suite.setSectionCompileDelegate(sectionDelegate);
            suite.setQuadInterner(quadInterner);

            suite.resetForTest();
            checkAllSettersNull(suite, "resetForTest");
            check(lightBridge.isEnabled(), "resetForTest did not close caller-owned LevelLightEngineBridge");
            check(!tickBridge.isClosed(), "resetForTest did not close caller-owned ServerTickBridge");
            checkEq(0, batchSink.closeCalls.get(), "resetForTest did not close caller-owned BatchFlushSink");

            // Direct bridge.attach(...) reattachment before onWorldUnload preserves new engine's queue
            // via atomic onWorldUnloadIfEngine(expectedEngine) (both dim 0 and extra dimensions).
            final LevelLightEngineBridge boundLight = bindSyntheticLightBridge();
            final VesselLightEngine otherEngine = VesselLightEngine.forVersion(HostAbi.MC_1_21_1);
            try {
                check(suite.initialize(HostAbi.MC_1_21_1, false), "init for light bridge atomic unload check");
                VesselLightSimTest.FakeLevelLightEngine fakeLle = new VesselLightSimTest.FakeLevelLightEngine();
                VesselLightSimTest.FakeBlockPos fakePos = new VesselLightSimTest.FakeBlockPos(4, 64, 4);
                SimpleLightStore store = new SimpleLightStore();
                store.setEmission(4, 64, 4, 15);
                boundLight.attach(suite.lightEngine(0), store);
                suite.setLevelLightEngineBridge(boundLight, fakeLle);
                // Reattach bridge directly to otherEngine (without calling setLevelLightEngineBridge).
                boundLight.attach(otherEngine, store);
                VesselPatchHooks.setEnabled(true);
                VesselRuntime.onCheckLightBlock(fakeLle, fakePos);
                checkEq(1, boundLight.pendingCount(), "queued on reattached otherEngine before dim 0 unload");
                suite.onWorldUnload(0);
                checkEq(1, boundLight.pendingCount(),
                    "dim 0 onWorldUnload preserved directly reattached otherEngine queue");
                // Same check for extra dimension 2.
                VesselLightEngine dim2 = suite.lightEngine(2);
                boundLight.attach(dim2, store);
                VesselRuntime.onCheckLightBlock(fakeLle, fakePos);
                boundLight.attach(otherEngine, store);
                int pendingBeforeDim2Unload = boundLight.pendingCount();
                check(pendingBeforeDim2Unload >= 1, "dim 2 reattached pending count is non-empty");
                suite.onWorldUnload(2);
                checkEq(pendingBeforeDim2Unload, boundLight.pendingCount(),
                    "dim 2 onWorldUnload preserved directly reattached otherEngine queue");
                // Still clears when attached to the unloading dim 0 engine.
                boundLight.attach(suite.lightEngine(0), store);
                VesselRuntime.onCheckLightBlock(fakeLle, fakePos);
                check(boundLight.pendingCount() >= 1, "queued on dim 0 engine before unload");
                suite.onWorldUnload(0);
                checkEq(0, boundLight.pendingCount(), "dim 0 onWorldUnload cleared matching engine queue");
            } finally {
                boundLight.close();
                otherEngine.onShutdown();
                suite.resetForTest();
            }

            // Published STATE_STARTING rollback clears serverTickKeyReader too.
            suite.setServerTickKeyReader(tickReader);
            suite.registerSubsystem("setter-rb", new LifecycleListener() {
                @Override
                public void onConfigChanged(String key, String value, boolean bench, boolean mdi, boolean srv) {
                    throw new StackOverflowError("synthetic-setter-rb");
                }
            });
            expectThrows(StackOverflowError.class, "published rollback throws VME", new Runnable() {
                @Override
                public void run() {
                    suite.initialize(HostAbi.MC_1_21_1, false);
                }
            });
            check(suite.serverTickKeyReader() == null, "published rollback cleared serverTickKeyReader");
        } finally {
            lightBridge.close();
            tickBridge.close();
            batchSink.close();
            callerAccel.onShutdown();
            suite.resetForTest();
        }
    }

    public static final class VlrStubAabb {
        public double minX;
        public double minY;
        public double minZ;
        public double maxX;
        public double maxY;
        public double maxZ;
    }

    public static final class VlrStubEntity {
        public final VlrStubAabb box = new VlrStubAabb();

        public VlrStubAabb readBox() {
            return box;
        }
    }

    public static final class VlrStubBlockPos {
        public long packed;

        public long packedLong() {
            return packed;
        }
    }

    public static final class VlrStubBlockEntity {
        public final VlrStubBlockPos pos = new VlrStubBlockPos();

        public VlrStubBlockPos readPos() {
            return pos;
        }
    }

    public static final class VlrStubLightmapState {
        public float blockFactor;
    }

    public static final class VlrStubGoalSelector {
        public void runTick() {
        }
    }

    private static SymbolTable buildVlr26SymbolTable() {
        String cAabb = VesselLiveReaders.CLS_AABB;
        String cEnt = VesselLiveReaders.CLS_ENTITY;
        String cPos = VesselLiveReaders.CLS_BLOCK_POS;
        String cBe = VesselLiveReaders.CLS_BLOCK_ENTITY;
        String cLm = VesselLiveReaders.CLS_LIGHTMAP_RENDER_STATE;
        String cGoal = VesselLiveReaders.CLS_GOAL_SELECTOR;

        String nAabb = VlrStubAabb.class.getName().replace('.', '/');
        String nEnt = VlrStubEntity.class.getName().replace('.', '/');
        String nPos = VlrStubBlockPos.class.getName().replace('.', '/');
        String nBe = VlrStubBlockEntity.class.getName().replace('.', '/');
        String nLm = VlrStubLightmapState.class.getName().replace('.', '/');
        String nGoal = VlrStubGoalSelector.class.getName().replace('.', '/');

        return VesselLightSimTest.buildSyntheticSymbolTable(SymbolTable.MC_26_1_2, new String[][] {
            {"C\t" + cAabb, nAabb, ""},
            {"F\t" + cAabb + "\tminX", "minX", "D"},
            {"F\t" + cAabb + "\tminY", "minY", "D"},
            {"F\t" + cAabb + "\tminZ", "minZ", "D"},
            {"F\t" + cAabb + "\tmaxX", "maxX", "D"},
            {"F\t" + cAabb + "\tmaxY", "maxY", "D"},
            {"F\t" + cAabb + "\tmaxZ", "maxZ", "D"},
            {"C\t" + cEnt, nEnt, ""},
            {"M\t" + cEnt + "\tgetBoundingBox\t()L" + cAabb + ";", "readBox", "()L" + nAabb + ";"},
            {"C\t" + cPos, nPos, ""},
            {"M\t" + cPos + "\tasLong\t()J", "packedLong", "()J"},
            {"C\t" + cBe, nBe, ""},
            {"M\t" + cBe + "\tgetBlockPos\t()L" + cPos + ";", "readPos", "()L" + nPos + ";"},
            {"C\t" + cLm, nLm, ""},
            {"C\t" + cGoal, nGoal, ""},
            {"M\t" + cGoal + "\ttick\t()V", "runTick", "()V"},
        });
    }

    private static void testAttachAllIfReadyRejectsClosingAndRestartedSuite() throws Exception {
        resetGlobals();
        final ClassLoader cl = VesselSuiteTest.class.getClassLoader();
        final SymbolTable sym26 = buildVlr26SymbolTable();
        final LongSupplier envZero = new LongSupplier() {
            @Override
            public long getAsLong() {
                return 0L;
            }
        };
        final EntityAabbReader dummyEr = new EntityAabbReader() {
            @Override
            public boolean readEntityAabb(Object entity, double[] out6) {
                return false;
            }
        };
        final BlockEntityPosReader dummyBer = new BlockEntityPosReader() {
            @Override
            public boolean readBlockEntityPos(Object blockEntity, int[] outXyz3) {
                return false;
            }
        };
        final ToLongFunction<Object> dummyLmp = new ToLongFunction<Object>() {
            @Override
            public long applyAsLong(Object value) {
                return 7L;
            }
        };
        final ServerTickKeyReader dummyStr = new ServerTickKeyReader() {};

        // 1. Direct generation-checked set*IfAbsent validation across null, stale gen, match, occupied.
        {
            VesselSuite suite = newTestSuite(1, "vlr-gen-direct");
            try {
                long gen0 = suite.shutdownGeneration();
                check(!suite.setEntityAabbReaderIfAbsent(null, gen0), "gen entity null rejected");
                check(!suite.setBlockEntityPosReaderIfAbsent(null, gen0), "gen block entity null rejected");
                check(!suite.setLightmapRenderStateKeyProviderIfAbsent(null, gen0), "gen lightmap null rejected");
                check(!suite.setServerTickKeyReaderIfAbsent(null, gen0), "gen server tick null rejected");

                check(!suite.setEntityAabbReaderIfAbsent(dummyEr, gen0 - 1L), "gen entity stale rejected");
                check(!suite.setBlockEntityPosReaderIfAbsent(dummyBer, gen0 - 1L), "gen block entity stale rejected");
                check(!suite.setLightmapRenderStateKeyProviderIfAbsent(dummyLmp, gen0 - 1L),
                    "gen lightmap stale rejected");
                check(!suite.setServerTickKeyReaderIfAbsent(dummyStr, gen0 - 1L), "gen server tick stale rejected");
                check(!suite.setServerTickKeyReaderIfAbsent(dummyStr, gen0 + 1L), "gen server tick future rejected");
                checkAllSettersNull(suite, "gen-direct stale");

                check(suite.setEntityAabbReaderIfAbsent(dummyEr, gen0), "gen entity match installs");
                check(suite.setBlockEntityPosReaderIfAbsent(dummyBer, gen0), "gen block entity match installs");
                check(suite.setLightmapRenderStateKeyProviderIfAbsent(dummyLmp, gen0), "gen lightmap match installs");
                check(suite.setServerTickKeyReaderIfAbsent(dummyStr, gen0), "gen server tick match installs");

                check(!suite.setEntityAabbReaderIfAbsent(dummyEr, gen0), "gen entity occupied rejected");
                check(!suite.setBlockEntityPosReaderIfAbsent(dummyBer, gen0), "gen block entity occupied rejected");
                check(!suite.setLightmapRenderStateKeyProviderIfAbsent(dummyLmp, gen0),
                    "gen lightmap occupied rejected");
                check(!suite.setServerTickKeyReaderIfAbsent(dummyStr, gen0), "gen server tick occupied rejected");

                check(suite.initialize(HostAbi.MC_26_1_2, false), "gen-direct init");
                check(suite.shutdown(TIMEOUT_MS), "gen-direct shutdown");
                checkEq(Long.valueOf(gen0 + 1L), Long.valueOf(suite.shutdownGeneration()),
                    "shutdownGeneration incremented after shutdown");
                check(!suite.setServerTickKeyReaderIfAbsent(dummyStr, gen0),
                    "old generation rejected after shutdown");
            } finally {
                suite.resetForTest();
            }
        }

        // 2. Paused attachAllIfReady resumes while suite is in STATE_CLOSING (before generation bump):
        //    all four slots must be rejected, and 1-arg set*IfAbsent must also reject during closing.
        {
            final VesselSuite suite = newTestSuite(1, "vlr-gen-closing");
            final CountDownLatch pausedSlot0 = new CountDownLatch(1);
            final CountDownLatch resumeSlot0 = new CountDownLatch(1);
            final CountDownLatch enteredClosing = new CountDownLatch(1);
            final CountDownLatch releaseClosing = new CountDownLatch(1);
            final AtomicInteger attached = new AtomicInteger(-1);
            final AtomicBoolean shutdownOk = new AtomicBoolean(false);
            final AtomicReference<Throwable> err = new AtomicReference<Throwable>();
            try {
                check(suite.initialize(HostAbi.MC_26_1_2, false), "closing-race init");
                final long genBefore = suite.shutdownGeneration();
                suite.registerSubsystem("closing-gate", new LifecycleListener() {
                    @Override
                    public void onShutdown() {
                        enteredClosing.countDown();
                        try {
                            if (!releaseClosing.await(TIMEOUT_MS, TimeUnit.MILLISECONDS)) {
                                err.set(new AssertionError("timed out releasing closing gate"));
                            }
                        } catch (InterruptedException e) {
                            Thread.currentThread().interrupt();
                            err.set(e);
                        }
                    }
                });
                VesselLiveReaders.beforeAttachSlotHookForTest = new IntConsumer() {
                    @Override
                    public void accept(int slot) {
                        if (slot == 0) {
                            pausedSlot0.countDown();
                            try {
                                if (!resumeSlot0.await(TIMEOUT_MS, TimeUnit.MILLISECONDS)) {
                                    err.set(new AssertionError("timed out resuming closing-race slot 0"));
                                }
                            } catch (InterruptedException e) {
                                Thread.currentThread().interrupt();
                                err.set(e);
                            }
                        }
                    }
                };
                Thread attachWorker = new Thread(new Runnable() {
                    @Override
                    public void run() {
                        try {
                            attached.set(VesselLiveReaders.attachAllIfReady(
                                HostAbi.MC_26_1_2, sym26, cl, suite, envZero, envZero));
                        } catch (Throwable t) {
                            err.set(t);
                            if (t instanceof VirtualMachineError) {
                                throw (VirtualMachineError) t;
                            }
                        } finally {
                            pausedSlot0.countDown();
                        }
                    }
                }, "vst-vlr-closing-attach");
                Thread shutdownWorker = new Thread(new Runnable() {
                    @Override
                    public void run() {
                        try {
                            shutdownOk.set(suite.shutdown(TIMEOUT_MS));
                        } catch (Throwable t) {
                            err.set(t);
                            if (t instanceof VirtualMachineError) {
                                throw (VirtualMachineError) t;
                            }
                        } finally {
                            enteredClosing.countDown();
                        }
                    }
                }, "vst-vlr-closing-shutdown");
                attachWorker.start();
                try {
                    check(pausedSlot0.await(TIMEOUT_MS, TimeUnit.MILLISECONDS),
                        "closing-race attach paused before slot 0");
                    shutdownWorker.start();
                    check(enteredClosing.await(TIMEOUT_MS, TimeUnit.MILLISECONDS),
                        "closing-race shutdown entered STATE_CLOSING");
                    check(!suite.setEntityAabbReaderIfAbsent(dummyEr),
                        "1-arg setEntityAabbReaderIfAbsent rejected while closing");
                    check(!suite.setBlockEntityPosReaderIfAbsent(dummyBer),
                        "1-arg setBlockEntityPosReaderIfAbsent rejected while closing");
                    check(!suite.setLightmapRenderStateKeyProviderIfAbsent(dummyLmp),
                        "1-arg setLightmapRenderStateKeyProviderIfAbsent rejected while closing");
                    check(!suite.setServerTickKeyReaderIfAbsent(dummyStr),
                        "1-arg setServerTickKeyReaderIfAbsent rejected while closing");
                    resumeSlot0.countDown();
                    attachWorker.join(TIMEOUT_MS);
                    check(!attachWorker.isAlive(), "closing-race attach worker exited while closing");
                    checkEq(Integer.valueOf(0), Integer.valueOf(attached.get()),
                        "closing-race attachAllIfReady rejected all 4 slots while closing");
                    checkAllSettersNull(suite, "closing-race");
                } finally {
                    resumeSlot0.countDown();
                    releaseClosing.countDown();
                }
                shutdownWorker.join(TIMEOUT_MS);
                check(!shutdownWorker.isAlive() && shutdownOk.get(), "closing-race shutdown completed cleanly");
                checkEq(Long.valueOf(genBefore + 1L), Long.valueOf(suite.shutdownGeneration()),
                    "closing-race generation bumped after shutdown");
                check(err.get() == null, "closing-race worker error: " + err.get());
            } finally {
                VesselLiveReaders.beforeAttachSlotHookForTest = null;
                suite.resetForTest();
            }
        }

        // 3. Paused before slot 0 across full shutdown + restart: all 4 stale readers rejected,
        //    and a fresh attachAllIfReady on the restarted suite installs the new tick supplier.
        {
            final VesselSuite suite = newTestSuite(1, "vlr-gen-restart-0");
            final CountDownLatch paused = new CountDownLatch(1);
            final CountDownLatch resume = new CountDownLatch(1);
            final AtomicInteger attached = new AtomicInteger(-1);
            final AtomicReference<Throwable> err = new AtomicReference<Throwable>();
            final LongSupplier oldTick = new LongSupplier() {
                @Override
                public long getAsLong() {
                    return 111L;
                }
            };
            final LongSupplier newTick = new LongSupplier() {
                @Override
                public long getAsLong() {
                    return 222L;
                }
            };
            try {
                check(suite.initialize(HostAbi.MC_26_1_2, false), "restart-0 init 1");
                VesselLiveReaders.beforeAttachSlotHookForTest = new IntConsumer() {
                    @Override
                    public void accept(int slot) {
                        if (slot == 0) {
                            paused.countDown();
                            try {
                                if (!resume.await(TIMEOUT_MS, TimeUnit.MILLISECONDS)) {
                                    err.set(new AssertionError("timed out resuming restart-0 slot 0"));
                                }
                            } catch (InterruptedException e) {
                                Thread.currentThread().interrupt();
                                err.set(e);
                            }
                        }
                    }
                };
                Thread worker = new Thread(new Runnable() {
                    @Override
                    public void run() {
                        try {
                            attached.set(VesselLiveReaders.attachAllIfReady(
                                HostAbi.MC_26_1_2, sym26, cl, suite, envZero, oldTick));
                        } catch (Throwable t) {
                            err.set(t);
                            if (t instanceof VirtualMachineError) {
                                throw (VirtualMachineError) t;
                            }
                        } finally {
                            paused.countDown();
                        }
                    }
                }, "vst-vlr-restart-0");
                worker.start();
                try {
                    check(paused.await(TIMEOUT_MS, TimeUnit.MILLISECONDS), "restart-0 worker paused at slot 0");
                    check(suite.shutdown(TIMEOUT_MS), "restart-0 shutdown");
                    check(suite.initialize(HostAbi.MC_26_1_2, false), "restart-0 init 2");
                } finally {
                    resume.countDown();
                }
                worker.join(TIMEOUT_MS);
                VesselLiveReaders.beforeAttachSlotHookForTest = null;
                check(!worker.isAlive() && err.get() == null, "restart-0 worker exited cleanly");
                checkEq(Integer.valueOf(0), Integer.valueOf(attached.get()),
                    "restart-0 stale attachAllIfReady installed 0 readers");
                checkAllSettersNull(suite, "restart-0 after stale resume");

                checkEq(Integer.valueOf(4),
                    Integer.valueOf(VesselLiveReaders.attachAllIfReady(
                        HostAbi.MC_26_1_2, sym26, cl, suite, envZero, newTick)),
                    "restart-0 fresh attachAllIfReady installs all 4 readers");
                GoalTickKey key = new GoalTickKey();
                check(suite.serverTickKeyReader().readGoalTick(new VlrStubGoalSelector(), key),
                    "restart-0 fresh tick reader reads goal tick");
                checkEq(Long.valueOf(222L), Long.valueOf(key.currentTick),
                    "restart-0 restarted suite uses new tick supplier");
            } finally {
                VesselLiveReaders.beforeAttachSlotHookForTest = null;
                suite.resetForTest();
            }
        }

        // 4. Paused right before slot 3 (server tick reader) across shutdown + restart:
        //    slots 0..2 were installed before shutdown and cleared; stale tick reader is rejected
        //    and cannot block the restarted suite from installing its own clock.
        {
            final VesselSuite suite = newTestSuite(1, "vlr-gen-restart-3");
            final CountDownLatch paused = new CountDownLatch(1);
            final CountDownLatch resume = new CountDownLatch(1);
            final AtomicInteger attached = new AtomicInteger(-1);
            final AtomicReference<Throwable> err = new AtomicReference<Throwable>();
            final LongSupplier oldTick = new LongSupplier() {
                @Override
                public long getAsLong() {
                    return 333L;
                }
            };
            final LongSupplier newTick = new LongSupplier() {
                @Override
                public long getAsLong() {
                    return 444L;
                }
            };
            try {
                check(suite.initialize(HostAbi.MC_26_1_2, false), "restart-3 init 1");
                VesselLiveReaders.beforeAttachSlotHookForTest = new IntConsumer() {
                    @Override
                    public void accept(int slot) {
                        if (slot == 3) {
                            paused.countDown();
                            try {
                                if (!resume.await(TIMEOUT_MS, TimeUnit.MILLISECONDS)) {
                                    err.set(new AssertionError("timed out resuming restart-3 slot 3"));
                                }
                            } catch (InterruptedException e) {
                                Thread.currentThread().interrupt();
                                err.set(e);
                            }
                        }
                    }
                };
                Thread worker = new Thread(new Runnable() {
                    @Override
                    public void run() {
                        try {
                            attached.set(VesselLiveReaders.attachAllIfReady(
                                HostAbi.MC_26_1_2, sym26, cl, suite, envZero, oldTick));
                        } catch (Throwable t) {
                            err.set(t);
                            if (t instanceof VirtualMachineError) {
                                throw (VirtualMachineError) t;
                            }
                        } finally {
                            paused.countDown();
                        }
                    }
                }, "vst-vlr-restart-3");
                worker.start();
                try {
                    check(paused.await(TIMEOUT_MS, TimeUnit.MILLISECONDS), "restart-3 worker paused at slot 3");
                    check(suite.entityAabbReader() != null
                        && suite.blockEntityPosReader() != null
                        && suite.lightmapRenderStateKeyProvider() != null
                        && suite.serverTickKeyReader() == null,
                        "restart-3 first 3 slots attached before slot 3 pause");
                    check(suite.shutdown(TIMEOUT_MS), "restart-3 shutdown");
                    check(suite.initialize(HostAbi.MC_26_1_2, false), "restart-3 init 2");
                    checkAllSettersNull(suite, "restart-3 after restart before resume");
                } finally {
                    resume.countDown();
                }
                worker.join(TIMEOUT_MS);
                VesselLiveReaders.beforeAttachSlotHookForTest = null;
                check(!worker.isAlive() && err.get() == null, "restart-3 worker exited cleanly");
                checkEq(Integer.valueOf(3), Integer.valueOf(attached.get()),
                    "restart-3 counts only the 3 slots attached before shutdown");
                checkAllSettersNull(suite, "restart-3 stale tick reader rejected");

                checkEq(Integer.valueOf(4),
                    Integer.valueOf(VesselLiveReaders.attachAllIfReady(
                        HostAbi.MC_26_1_2, sym26, cl, suite, envZero, newTick)),
                    "restart-3 fresh attachAllIfReady installs all 4 readers");
                GoalTickKey key = new GoalTickKey();
                check(suite.serverTickKeyReader().readGoalTick(new VlrStubGoalSelector(), key),
                    "restart-3 fresh tick reader reads goal tick");
                checkEq(Long.valueOf(444L), Long.valueOf(key.currentTick),
                    "restart-3 restarted suite uses new tick supplier");
            } finally {
                VesselLiveReaders.beforeAttachSlotHookForTest = null;
                suite.resetForTest();
            }
        }
    }

    private static void testSectionCompileDelegateSlotIsolationAndLifecycle() throws Exception {
        resetGlobals();

        // 1. Native MDI path without chunkRenderDriver: sectionCompileDelegate succeeds both with
        //    and without TerrainGl and never lazily allocates chunkRenderDriver, while failing open
        //    for null task, mdi=false, active shaders, or a live dispatcher lacking HOOK_TERRAIN_DRAW.
        {
            final VesselSuite suite = newTestSuite(1, "scd-nodrv");
            final AtomicInteger vetoCalls = new AtomicInteger();
            final VesselRuntime.HotLoopGateAdapter scDelegate = new VesselRuntime.HotLoopGateAdapter() {
                @Override
                public boolean vetoSectionCompile(Object task) {
                    vetoCalls.incrementAndGet();
                    return true;
                }
            };
            MarrowBridge.GbufferListener savedGb = MarrowBridge.gbufferListener;
            MarrowBridge.GbufferListener savedGbDraw = MarrowBridge.gbufferDrawListener;
            MarrowBridge.Dispatcher savedDisp = MarrowBridge.dispatcher;
            long savedMask = MarrowBridge.activeHooksMask;
            try {
                MarrowBridge.gbufferListener = null;
                MarrowBridge.gbufferDrawListener = null;
                MarrowBridge.dispatcher = null;
                MarrowBridge.activeHooksMask = 0L;
                check(suite.initialize(HostAbi.MC_1_21_1, false), "scd-nodrv init");
                check(suite.applyConfig(VesselConfigBridge.KEY_PROFILE, VesselConfigBridge.PROFILE_BALANCED),
                    "scd-nodrv balanced profile");
                check(suite.applyConfig(VesselConfigBridge.KEY_MDI_TERRAIN, "true"), "scd-nodrv mdi=true");
                suite.setSectionCompileDelegate(scDelegate);
                check(VesselRuntime.vetoSectionCompile(new Object()),
                    "scd-nodrv vetoSectionCompile succeeds without driver or TerrainGl");
                suite.setTerrainGl(new StubTerrainGl());
                check(VesselRuntime.vetoSectionCompile(new Object()),
                    "scd-nodrv vetoSectionCompile succeeds with TerrainGl and no driver");
                checkEq(Integer.valueOf(2), Integer.valueOf(vetoCalls.get()),
                    "scd-nodrv invoked sectionCompileDelegate twice");
                check(!VesselRuntime.vetoSectionCompile(null), "scd-nodrv null task fails open");
                check(suite.applyConfig(VesselConfigBridge.KEY_MDI_TERRAIN, "false"), "scd-nodrv mdi=false");
                check(!VesselRuntime.vetoSectionCompile(new Object()), "scd-nodrv mdi=false fails open");
                check(suite.applyConfig(VesselConfigBridge.KEY_MDI_TERRAIN, "true"), "scd-nodrv mdi=true restore");
                MarrowBridge.gbufferListener = new MarrowBridge.GbufferListener() {};
                check(!VesselRuntime.vetoSectionCompile(new Object()),
                    "scd-nodrv active gbufferListener fails open");
                MarrowBridge.gbufferListener = null;
                MarrowBridge.gbufferDrawListener = new MarrowBridge.GbufferListener() {};
                check(!VesselRuntime.vetoSectionCompile(new Object()),
                    "scd-nodrv active gbufferDrawListener fails open");
                MarrowBridge.gbufferDrawListener = null;
                MarrowBridge.dispatcher = newNoopBridgeDispatcher();
                MarrowBridge.activeHooksMask = 0L;
                check(!VesselRuntime.vetoSectionCompile(new Object()),
                    "scd-nodrv live dispatcher without HOOK_TERRAIN_DRAW fails open");
                MarrowBridge.activeHooksMask = HostAbi.HOOK_TERRAIN_DRAW;
                check(VesselRuntime.vetoSectionCompile(new Object()),
                    "scd-nodrv live dispatcher with HOOK_TERRAIN_DRAW succeeds");
                checkEq(Integer.valueOf(3), Integer.valueOf(vetoCalls.get()),
                    "scd-nodrv skipped delegate on all native-MDI precondition failures");
                Map<String, Object> json = asObject(StrictJsonParser.parse(suite.formatStatusJson()));
                check(json.get("chunk_render_driver") == null,
                    "scd-nodrv vetoSectionCompile does not lazily allocate chunkRenderDriver");
            } finally {
                MarrowBridge.gbufferListener = savedGb;
                MarrowBridge.gbufferDrawListener = savedGbDraw;
                MarrowBridge.dispatcher = savedDisp;
                MarrowBridge.activeHooksMask = savedMask;
                suite.resetForTest();
            }
        }

        // 2. Coexistence with ServerTickBridge fallback, LevelLightEngineBridge, and
        //    hotLoopGateDelegate: strict routing, priority, fail-open, VME propagation, and fallback.
        {
            final VesselSuite suite = newTestSuite(1, "scd-coexist");
            final LevelLightEngineBridge lightBridge = bindSyntheticLightBridge();
            ServerTickBridge boundBridge = null;
            try {
                check(suite.applyConfig(VesselConfigBridge.KEY_SERVER_ACCEL, "true"), "scd enable server_accel");
                check(suite.initialize(HostAbi.MC_1_21_1, false), "scd coexist init");
                check(suite.applyConfig(VesselConfigBridge.KEY_PROFILE, VesselConfigBridge.PROFILE_BALANCED),
                    "scd balanced profile");
                check(suite.applyConfig(VesselConfigBridge.KEY_MDI_TERRAIN, "true"), "scd mdi=true");
                check(suite.applyConfig(VesselConfigBridge.KEY_SERVER_ACCEL, "true"), "scd server_accel=true");

                final StubTerrainGl stubGl = new StubTerrainGl();
                suite.setTerrainGl(stubGl);
                final VesselChunkRenderDriver driver = suite.chunkRenderDriver();
                check(driver != null, "scd driver created");
                driver.setEnabled(true);

                final VesselServerAccel accel = suite.serverAccel();
                check(accel != null, "scd serverAccel present");
                boundBridge = bindSyntheticServerTickBridge(accel);
                check(boundBridge.isAllBound(), "scd bound ServerTickBridge");

                final VesselServerAccelTest.FakeLevel lvl = new VesselServerAccelTest.FakeLevel();
                final VesselServerAccelTest.FakeBlockPos pos = new VesselServerAccelTest.FakeBlockPos(3, 65, -2);
                final VesselServerAccelTest.FakeBlockState st = new VesselServerAccelTest.FakeBlockState();
                final PatchedFakeHopper hopper = new PatchedFakeHopper();
                final VesselServerAccelTest.FakeRecipeType rType = new VesselServerAccelTest.FakeRecipeType();
                final VesselServerAccelTest.FakeRecipeInput rInput = new VesselServerAccelTest.FakeRecipeInput();
                final PatchedFakeRecipeManager mgr = new PatchedFakeRecipeManager();
                final PatchedFakeGoalSelector goal = new PatchedFakeGoalSelector();
                final PatchedFakeEntitySectionManager pesm = new PatchedFakeEntitySectionManager();

                final long[] recipeKey = new long[] {101L, 202L};
                final long recipeHash = RecipeLookupCache.hashIngredients(recipeKey, 0, recipeKey.length);
                final AtomicBoolean allowRecipeReader = new AtomicBoolean(false);
                final ServerTickKeyReader tickReader = new ServerTickKeyReader() {
                    @Override
                    public boolean readHopperTick(Object l, Object p, Object b, Object h, HopperTickKey out) {
                        out.dim = 0;
                        out.x = 3;
                        out.y = 65;
                        out.z = -2;
                        out.sourceRev = 11L;
                        out.destRev = 22L;
                        out.setEntityEpoch(42L);
                        out.blockState = 7;
                        out.redstoneLocked = false;
                        out.currentTick = 12L;
                        return true;
                    }

                    @Override
                    public boolean readRecipeKey(Object m, Object ty, Object in, Object l, RecipeLookupKey out) {
                        if (!allowRecipeReader.get()) {
                            return false;
                        }
                        out.recipeTypeId = 5;
                        out.width = 2;
                        out.height = 1;
                        long[] buf = out.ensureExactKeyCapacity(recipeKey.length);
                        System.arraycopy(recipeKey, 0, buf, 0, recipeKey.length);
                        out.exactKeyLen = recipeKey.length;
                        return true;
                    }

                    @Override
                    public boolean readGoalTick(Object selector, GoalTickKey out) {
                        out.entityId = 7;
                        out.goalOrSelectorId = 2;
                        out.currentTick = 100L;
                        return true;
                    }
                };
                suite.setServerTickBridge(boundBridge);
                suite.setServerTickKeyReader(tickReader);

                boundBridge.recordHopperPushItemsTick(0, 3, 65, -2, 11L, 22L, 42L, 7, false, true, 10L);
                accel.goalCooldownTable().setCooldown(7, 2, 100L, 5L);
                mgr.nextReturn = Optional.of("marrow:iron_plate");
                Optional<?> seeded = boundBridge.getRecipeFor(
                    mgr, rType, rInput, lvl, 5, 2, 1, recipeHash, recipeKey, recipeKey.length);
                check(seeded != null && "marrow:iron_plate".equals(seeded.orElse(null)), "scd seeded recipe");
                allowRecipeReader.set(true);

                final VesselLightSimTest.FakeLevelLightEngine fakeLle = new VesselLightSimTest.FakeLevelLightEngine();
                final VesselLightSimTest.FakeBlockPos fakePos = new VesselLightSimTest.FakeBlockPos(8, 64, 8);
                final SimpleLightStore lightStore = new SimpleLightStore();
                lightStore.setEmission(8, 64, 8, 12);
                lightBridge.attach(suite.lightEngine(), lightStore);
                suite.setLevelLightEngineBridge(lightBridge, fakeLle);

                final Object ownedTask = new Object();
                final Object otherTask = new Object();
                final AtomicInteger scVetoCalls = new AtomicInteger();
                final AtomicInteger scWrongHookCalls = new AtomicInteger();
                final AtomicBoolean scThrowRuntime = new AtomicBoolean(false);
                final AtomicBoolean scThrowVme = new AtomicBoolean(false);
                final VesselRuntime.HotLoopGateAdapter scDelegate = new VesselRuntime.HotLoopGateAdapter() {
                    @Override
                    public boolean vetoSectionCompile(Object task) {
                        scVetoCalls.incrementAndGet();
                        if (scThrowVme.get()) {
                            throw new InternalError("scd-vme");
                        }
                        if (scThrowRuntime.get()) {
                            throw new IllegalStateException("scd-boom");
                        }
                        return task == ownedTask;
                    }

                    @Override
                    public void onBufferSourceEndBatch(Object source) {
                        scWrongHookCalls.incrementAndGet();
                    }

                    @Override
                    public boolean onHudRenderHead(Object gui, Object arg) {
                        scWrongHookCalls.incrementAndGet();
                        return true;
                    }

                    @Override
                    public void onHudRenderTail(Object gui) {
                        scWrongHookCalls.incrementAndGet();
                    }

                    @Override
                    public int runLightUpdates(Object engine) {
                        scWrongHookCalls.incrementAndGet();
                        return 99;
                    }

                    @Override
                    public void onCheckLightBlock(Object engine, Object p) {
                        scWrongHookCalls.incrementAndGet();
                    }

                    @Override
                    public boolean onHopperPushTick(Object l, Object p, Object s, Object h) {
                        scWrongHookCalls.incrementAndGet();
                        return false;
                    }

                    @Override
                    public Object onGetRecipeFor(Object m, Object t, Object i, Object l) {
                        scWrongHookCalls.incrementAndGet();
                        return null;
                    }

                    @Override
                    public boolean onGoalSelectorTick(Object selector) {
                        scWrongHookCalls.incrementAndGet();
                        return false;
                    }

                    @Override
                    public boolean onEntitySectionTick(Object manager) {
                        scWrongHookCalls.incrementAndGet();
                        return true;
                    }

                    @Override
                    public boolean shouldSkipBlockEntityRender(Object blockEntity) {
                        scWrongHookCalls.incrementAndGet();
                        return true;
                    }
                };

                suite.setSectionCompileDelegate(scDelegate);
                check(suite.sectionCompileDelegate() == scDelegate, "scd installed");
                check(suite.hotLoopGateDelegate() == null, "scd leaves hotLoopGateDelegate null");
                check(suite.serverTickBridge() == boundBridge, "scd leaves serverTickBridge intact");

                // vetoSectionCompile routes to sectionCompileDelegate; ServerTickBridge & light bridge stay active.
                check(VesselRuntime.vetoSectionCompile(ownedTask), "scd vetoes owned task");
                check(!VesselRuntime.vetoSectionCompile(otherTask), "scd declines other task");
                checkEq(Integer.valueOf(2), Integer.valueOf(scVetoCalls.get()), "scd veto call count");
                check(VesselRuntime.onHopperPushTick(lvl, pos, st, hopper),
                    "scd does not displace ServerTickBridge hopper fallback");
                Object recipeHit = VesselRuntime.onGetRecipeFor(mgr, rType, rInput, lvl);
                check(recipeHit instanceof Optional<?>
                    && "marrow:iron_plate".equals(((Optional<?>) recipeHit).orElse(null)),
                    "scd does not displace ServerTickBridge recipe fallback");
                check(VesselRuntime.onGoalSelectorTick(goal),
                    "scd does not displace ServerTickBridge goal fallback");
                check(!VesselRuntime.onEntitySectionTick(pesm),
                    "scd leaves entitySection fail-open without hotLoopGateDelegate");
                VesselRuntime.onCheckLightBlock(fakeLle, fakePos);
                checkEq(Integer.valueOf(1), Integer.valueOf(lightBridge.pendingCount()),
                    "scd does not displace LevelLightEngineBridge checkBlock");
                checkEq(Integer.valueOf(LevelLightEngineBridge.FAIL_OPEN),
                    Integer.valueOf(VesselRuntime.runLightUpdates(fakeLle)),
                    "scd does not displace LevelLightEngineBridge runLightUpdates");
                checkEq(Integer.valueOf(0), Integer.valueOf(lightBridge.pendingCount()),
                    "scd allowed LevelLightEngineBridge drain");
                checkEq(Integer.valueOf(0), Integer.valueOf(scWrongHookCalls.get()),
                    "scd never receives non-veto hooks when hotLoopGateDelegate is null");

                // Precondition checks skip sectionCompileDelegate.
                int callsBeforePre = scVetoCalls.get();
                check(!VesselRuntime.vetoSectionCompile(null), "scd null task fails open");
                check(suite.applyConfig(VesselConfigBridge.KEY_MDI_TERRAIN, "false"), "scd mdi=false");
                check(!VesselRuntime.vetoSectionCompile(ownedTask), "scd mdi=false fails open");
                check(suite.applyConfig(VesselConfigBridge.KEY_MDI_TERRAIN, "true"), "scd mdi=true restore");
                driver.setEnabled(false);
                check(!VesselRuntime.vetoSectionCompile(ownedTask), "scd disabled driver fails open");
                driver.setEnabled(true);
                suite.setTerrainGl(null);
                check(!VesselRuntime.vetoSectionCompile(ownedTask), "scd detached TerrainGl fails open");
                suite.setTerrainGl(stubGl);
                driver.setGl(new StubTerrainGl());
                check(!VesselRuntime.vetoSectionCompile(ownedTask), "scd mismatched driver.gl fails open");
                driver.setGl(stubGl);
                checkEq(Integer.valueOf(callsBeforePre), Integer.valueOf(scVetoCalls.get()),
                    "scd precondition failures skip delegate");

                // Install hotLoopGateDelegate alongside sectionCompileDelegate.
                final AtomicInteger gateVetoCalls = new AtomicInteger();
                final AtomicInteger gateLightCalls = new AtomicInteger();
                final AtomicInteger gateCheckLightCalls = new AtomicInteger();
                final AtomicInteger gateEndBatchCalls = new AtomicInteger();
                final AtomicInteger gateHudHeadCalls = new AtomicInteger();
                final AtomicInteger gateHudTailCalls = new AtomicInteger();
                final AtomicInteger gateHopperCalls = new AtomicInteger();
                final AtomicInteger gateRecipeCalls = new AtomicInteger();
                final AtomicInteger gateGoalCalls = new AtomicInteger();
                final AtomicInteger gateEntityCalls = new AtomicInteger();
                final Optional<String> gateRecipe = Optional.of("marrow:delegate_recipe");
                final VesselRuntime.HotLoopGateAdapter gateDelegate = new VesselRuntime.HotLoopGateAdapter() {
                    @Override
                    public boolean vetoSectionCompile(Object task) {
                        gateVetoCalls.incrementAndGet();
                        return true;
                    }

                    @Override
                    public void onBufferSourceEndBatch(Object source) {
                        gateEndBatchCalls.incrementAndGet();
                    }

                    @Override
                    public boolean onHudRenderHead(Object gui, Object arg) {
                        gateHudHeadCalls.incrementAndGet();
                        return true;
                    }

                    @Override
                    public void onHudRenderTail(Object gui) {
                        gateHudTailCalls.incrementAndGet();
                    }

                    @Override
                    public int runLightUpdates(Object engine) {
                        gateLightCalls.incrementAndGet();
                        return 7;
                    }

                    @Override
                    public void onCheckLightBlock(Object engine, Object p) {
                        gateCheckLightCalls.incrementAndGet();
                    }

                    @Override
                    public boolean onHopperPushTick(Object l, Object p, Object s, Object h) {
                        gateHopperCalls.incrementAndGet();
                        return false;
                    }

                    @Override
                    public Object onGetRecipeFor(Object m, Object t, Object i, Object l) {
                        gateRecipeCalls.incrementAndGet();
                        return gateRecipe;
                    }

                    @Override
                    public boolean onGoalSelectorTick(Object selector) {
                        gateGoalCalls.incrementAndGet();
                        return false;
                    }

                    @Override
                    public boolean onEntitySectionTick(Object manager) {
                        gateEntityCalls.incrementAndGet();
                        return true;
                    }
                };

                suite.setHotLoopGateDelegate(gateDelegate);
                check(suite.sectionCompileDelegate() == scDelegate,
                    "setHotLoopGateDelegate does not displace sectionCompileDelegate");
                check(suite.hotLoopGateDelegate() == gateDelegate, "hotLoopGateDelegate installed");

                // sectionCompileDelegate takes priority for vetoSectionCompile even on false/throw.
                check(VesselRuntime.vetoSectionCompile(ownedTask), "scd priority veto true");
                check(!VesselRuntime.vetoSectionCompile(otherTask),
                    "scd false result does not fall through to hotLoopGateDelegate");
                checkEq(Integer.valueOf(0), Integer.valueOf(gateVetoCalls.get()),
                    "hotLoopGateDelegate vetoSectionCompile skipped while scd is installed");

                suite.resetErrorsForTest();
                scThrowRuntime.set(true);
                check(!VesselRuntime.vetoSectionCompile(ownedTask), "scd RuntimeException fails open");
                checkEq("vetoSectionCompile:HotLoopGateAdapter", suite.lastErrorSource(),
                    "scd RuntimeException error source");
                checkEq(Integer.valueOf(0), Integer.valueOf(gateVetoCalls.get()),
                    "scd RuntimeException does not fall through to hotLoopGateDelegate");
                scThrowRuntime.set(false);

                scThrowVme.set(true);
                expectThrows(InternalError.class, "scd VirtualMachineError propagates", new Runnable() {
                    @Override
                    public void run() {
                        VesselRuntime.vetoSectionCompile(ownedTask);
                    }
                });
                checkEq(Integer.valueOf(0), Integer.valueOf(gateVetoCalls.get()),
                    "scd VME does not fall through to hotLoopGateDelegate");
                scThrowVme.set(false);
                suite.resetErrorsForTest();

                // All non-veto hooks route to hotLoopGateDelegate, never sectionCompileDelegate.
                VesselRuntime.onBufferSourceEndBatch("src");
                check(VesselRuntime.onHudRenderHead("gui", "arg"), "hudHead routes to gateDelegate");
                VesselRuntime.onHudRenderTail("gui");
                checkEq(Integer.valueOf(7), Integer.valueOf(VesselRuntime.runLightUpdates(fakeLle)),
                    "runLightUpdates routes to gateDelegate");
                VesselRuntime.onCheckLightBlock(fakeLle, fakePos);
                check(!VesselRuntime.onHopperPushTick(lvl, pos, st, hopper),
                    "hopper routes to gateDelegate");
                check(VesselRuntime.onGetRecipeFor(mgr, rType, rInput, lvl) == gateRecipe,
                    "recipe routes to gateDelegate");
                check(!VesselRuntime.onGoalSelectorTick(goal), "goal routes to gateDelegate");
                check(VesselRuntime.onEntitySectionTick(pesm), "entitySection routes to gateDelegate");
                checkEq(Integer.valueOf(1), Integer.valueOf(gateEndBatchCalls.get()), "gate endBatch count");
                checkEq(Integer.valueOf(1), Integer.valueOf(gateHudHeadCalls.get()), "gate hudHead count");
                checkEq(Integer.valueOf(1), Integer.valueOf(gateHudTailCalls.get()), "gate hudTail count");
                checkEq(Integer.valueOf(1), Integer.valueOf(gateLightCalls.get()), "gate runLight count");
                checkEq(Integer.valueOf(1), Integer.valueOf(gateCheckLightCalls.get()), "gate checkLight count");
                checkEq(Integer.valueOf(1), Integer.valueOf(gateHopperCalls.get()), "gate hopper count");
                checkEq(Integer.valueOf(1), Integer.valueOf(gateRecipeCalls.get()), "gate recipe count");
                checkEq(Integer.valueOf(1), Integer.valueOf(gateGoalCalls.get()), "gate goal count");
                checkEq(Integer.valueOf(1), Integer.valueOf(gateEntityCalls.get()), "gate entity count");
                checkEq(Integer.valueOf(0), Integer.valueOf(scWrongHookCalls.get()),
                    "scd never receives non-veto hooks alongside hotLoopGateDelegate");

                // Clearing sectionCompileDelegate restores vetoSectionCompile fallback to hotLoopGateDelegate.
                int scCallsBeforeClear = scVetoCalls.get();
                suite.setSectionCompileDelegate(null);
                check(suite.sectionCompileDelegate() == null, "scd cleared");
                check(suite.hotLoopGateDelegate() == gateDelegate,
                    "clearing scd preserves hotLoopGateDelegate");
                check(VesselRuntime.vetoSectionCompile(otherTask),
                    "vetoSectionCompile falls back to hotLoopGateDelegate when scd is null");
                checkEq(Integer.valueOf(scCallsBeforeClear), Integer.valueOf(scVetoCalls.get()),
                    "cleared scd no longer invoked");
                checkEq(Integer.valueOf(1), Integer.valueOf(gateVetoCalls.get()),
                    "hotLoopGateDelegate invoked once after scd cleared");

                // Clearing hotLoopGateDelegate keeps sectionCompileDelegate and restores ServerTickBridge.
                suite.setSectionCompileDelegate(scDelegate);
                suite.setHotLoopGateDelegate(null);
                check(suite.sectionCompileDelegate() == scDelegate,
                    "clearing hotLoopGateDelegate preserves sectionCompileDelegate");
                check(VesselRuntime.vetoSectionCompile(ownedTask), "scd still vetoes after gate clear");
                check(VesselRuntime.onHopperPushTick(lvl, pos, st, hopper),
                    "ServerTickBridge hopper fallback active again with scd still attached");
            } finally {
                suite.resetForTest();
                lightBridge.close();
                if (boundBridge != null) {
                    boundBridge.close();
                }
            }
        }

        // 3. Generation-checked setSectionCompileDelegateIfAbsent, STATE_CLOSING rejection,
        //    shutdown(), close(), and resetForTest() cleanup without closing caller-owned delegate.
        {
            final VesselSuite suite = newTestSuite(1, "scd-lifecycle");
            final AtomicInteger scACloseCalls = new AtomicInteger();
            final class CloseableGateDelegate implements VesselRuntime.HotLoopGateAdapter, AutoCloseable {
                private final AtomicInteger closeCounter;

                CloseableGateDelegate(AtomicInteger closeCounter) {
                    this.closeCounter = closeCounter;
                }

                @Override
                public void close() {
                    if (closeCounter != null) {
                        closeCounter.incrementAndGet();
                    }
                }
            }
            final CloseableGateDelegate scA = new CloseableGateDelegate(scACloseCalls);
            final VesselRuntime.HotLoopGateAdapter scB = new VesselRuntime.HotLoopGateAdapter() {};
            final VesselRuntime.HotLoopGateAdapter gate = new VesselRuntime.HotLoopGateAdapter() {};
            try {
                long gen0 = suite.shutdownGeneration();
                check(!suite.setSectionCompileDelegateIfAbsent(null, gen0), "scd ifAbsent null rejected");
                check(!suite.setSectionCompileDelegateIfAbsent(scA, gen0 - 1L), "scd ifAbsent stale gen rejected");
                check(!suite.setSectionCompileDelegateIfAbsent(scA, gen0 + 1L), "scd ifAbsent future gen rejected");
                check(suite.sectionCompileDelegate() == null, "scd remains null after rejected installs");

                // Occupied hotLoopGateDelegate must not block setSectionCompileDelegateIfAbsent.
                suite.setHotLoopGateDelegate(gate);
                check(suite.setSectionCompileDelegateIfAbsent(scA, gen0),
                    "scd ifAbsent succeeds alongside occupied hotLoopGateDelegate");
                check(suite.sectionCompileDelegate() == scA, "scd equals scA");
                check(suite.hotLoopGateDelegate() == gate, "hotLoopGateDelegate untouched by scd ifAbsent");
                check(!suite.setSectionCompileDelegateIfAbsent(scB, gen0), "scd ifAbsent occupied rejected");
                check(suite.sectionCompileDelegate() == scA, "scd stays scA after occupied rejection");

                suite.setSectionCompileDelegate(scB);
                check(suite.sectionCompileDelegate() == scB, "setSectionCompileDelegate replaces existing");
                suite.setSectionCompileDelegate(null);
                check(suite.sectionCompileDelegate() == null, "setSectionCompileDelegate(null) clears slot");
                check(suite.setSectionCompileDelegateIfAbsent(scA, gen0), "scd ifAbsent succeeds after clear");

                // STATE_CLOSING gate via deterministic latches.
                check(suite.initialize(HostAbi.MC_1_21_1, false), "scd lifecycle init");
                final long genBeforeClose = suite.shutdownGeneration();
                final CountDownLatch enteredClosing = new CountDownLatch(1);
                final CountDownLatch releaseClosing = new CountDownLatch(1);
                final AtomicBoolean shutdownOk = new AtomicBoolean(false);
                final AtomicReference<Throwable> workerErr = new AtomicReference<Throwable>();
                suite.registerSubsystem("scd-closing-gate", new LifecycleListener() {
                    @Override
                    public void onShutdown() {
                        enteredClosing.countDown();
                        try {
                            if (!releaseClosing.await(TIMEOUT_MS, TimeUnit.MILLISECONDS)) {
                                workerErr.set(new AssertionError("timed out awaiting scd releaseClosing"));
                            }
                        } catch (InterruptedException e) {
                            Thread.currentThread().interrupt();
                            workerErr.set(e);
                        }
                    }
                });
                Thread shutdownWorker = new Thread(new Runnable() {
                    @Override
                    public void run() {
                        try {
                            shutdownOk.set(suite.shutdown(TIMEOUT_MS));
                        } catch (Throwable t) {
                            workerErr.set(t);
                            if (t instanceof VirtualMachineError) {
                                throw (VirtualMachineError) t;
                            }
                        } finally {
                            enteredClosing.countDown();
                        }
                    }
                }, "vst-scd-closing");
                shutdownWorker.start();
                try {
                    check(enteredClosing.await(TIMEOUT_MS, TimeUnit.MILLISECONDS),
                        "scd shutdown entered STATE_CLOSING");
                    check(suite.sectionCompileDelegate() == null,
                        "scd cleared before shutdown listeners run in STATE_CLOSING");
                    check(!suite.setSectionCompileDelegateIfAbsent(scB, genBeforeClose),
                        "scd ifAbsent rejected during STATE_CLOSING before generation bump");
                    expectThrows(IllegalStateException.class,
                        "setSectionCompileDelegate(nonNull) throws ISE during STATE_CLOSING",
                        new Runnable() {
                            @Override
                            public void run() {
                                suite.setSectionCompileDelegate(scB);
                            }
                        });
                    suite.setSectionCompileDelegate(null);
                    check(suite.sectionCompileDelegate() == null,
                        "scd remains null after STATE_CLOSING calls");
                } finally {
                    releaseClosing.countDown();
                }
                shutdownWorker.join(TIMEOUT_MS);
                check(!shutdownWorker.isAlive() && shutdownOk.get(), "scd shutdown completed cleanly");
                check(workerErr.get() == null, "scd shutdown worker error: " + workerErr.get());
                checkEq(Long.valueOf(genBeforeClose + 1L), Long.valueOf(suite.shutdownGeneration()),
                    "scd shutdownGeneration incremented");
                checkEq(Integer.valueOf(0), Integer.valueOf(scACloseCalls.get()),
                    "shutdown did not close caller-owned sectionCompileDelegate");

                // Stale generation rejected after shutdown; new generation succeeds.
                long genAfterClose = suite.shutdownGeneration();
                check(!suite.setSectionCompileDelegateIfAbsent(scB, genBeforeClose),
                    "scd ifAbsent rejects stale generation after shutdown");
                check(suite.sectionCompileDelegate() == null, "scd still null after stale gen rejection");
                check(suite.setSectionCompileDelegateIfAbsent(scA, genAfterClose),
                    "scd ifAbsent accepts current generation after shutdown");

                // close() clears sectionCompileDelegate when running without closing it.
                check(suite.initialize(HostAbi.MC_1_21_1, false), "scd init for close()");
                suite.setHotLoopGateDelegate(gate);
                check(suite.sectionCompileDelegate() == scA, "scd preserved into initialize");
                suite.close();
                check(suite.sectionCompileDelegate() == null, "close() cleared sectionCompileDelegate");
                check(suite.hotLoopGateDelegate() == null, "close() cleared hotLoopGateDelegate");
                checkEq(Integer.valueOf(0), Integer.valueOf(scACloseCalls.get()),
                    "close() did not close caller-owned sectionCompileDelegate");
                check(!suite.setSectionCompileDelegateIfAbsent(scB, genAfterClose),
                    "scd ifAbsent rejects stale generation after close()");

                // resetForTest() clears sectionCompileDelegate even while stopped.
                suite.setSectionCompileDelegate(scA);
                suite.resetForTest();
                check(suite.sectionCompileDelegate() == null, "resetForTest() cleared sectionCompileDelegate");
                checkEq(Integer.valueOf(0), Integer.valueOf(scACloseCalls.get()),
                    "resetForTest() did not close caller-owned sectionCompileDelegate");
            } finally {
                suite.resetForTest();
            }
        }
    }

    private static void testRetiredHotLoopAdapterCannotVetoWithNextRunDriver() throws Exception {
        for (int slot = 0; slot < 2; slot++) {
            final boolean useDedicatedSlot = (slot == 0);
            final String tag = useDedicatedSlot ? "retired-scd" : "retired-gate";
            final VesselSuite suite = newTestSuite(1, tag);
            final AtomicInteger delegateACalls = new AtomicInteger();
            final AtomicInteger delegateBCalls = new AtomicInteger();
            final AtomicBoolean pausedResult = new AtomicBoolean(true);
            final AtomicReference<Throwable> workerErr = new AtomicReference<Throwable>();
            final CountDownLatch pausedAfterDelegateRead = new CountDownLatch(1);
            final CountDownLatch resumeAfterRestart = new CountDownLatch(1);
            final Object task = new Object();

            final VesselRuntime.HotLoopGateAdapter delegateA = new VesselRuntime.HotLoopGateAdapter() {
                @Override
                public boolean vetoSectionCompile(Object t) {
                    delegateACalls.incrementAndGet();
                    return true;
                }
            };
            final VesselRuntime.HotLoopGateAdapter delegateB = new VesselRuntime.HotLoopGateAdapter() {
                @Override
                public boolean vetoSectionCompile(Object t) {
                    delegateBCalls.incrementAndGet();
                    return true;
                }
            };

            try {
                // Run 1: delegate A is installed, MDI is enabled, and no chunkRenderDriver exists.
                check(suite.initialize(HostAbi.MC_1_21_1, false), tag + " run1 init");
                check(suite.applyConfig(VesselConfigBridge.KEY_PROFILE, VesselConfigBridge.PROFILE_BALANCED),
                    tag + " run1 balanced profile");
                check(suite.applyConfig(VesselConfigBridge.KEY_MDI_TERRAIN, "true"), tag + " run1 mdi=true");
                VesselPatchHooks.setEnabled(true);
                if (useDedicatedSlot) {
                    suite.setSectionCompileDelegate(delegateA);
                } else {
                    suite.setHotLoopGateDelegate(delegateA);
                }
                final VesselRuntime.HotLoopGateAdapter staleAdapter = suite.hotLoopGateAdapter();
                check(staleAdapter != null, tag + " run1 adapter present");

                final AtomicBoolean armed = new AtomicBoolean(true);
                suite.afterVetoDelegateReadHookForTest = new Runnable() {
                    @Override
                    public void run() {
                        if (armed.compareAndSet(true, false)) {
                            pausedAfterDelegateRead.countDown();
                            try {
                                if (!resumeAfterRestart.await(TIMEOUT_MS, TimeUnit.MILLISECONDS)) {
                                    workerErr.set(new AssertionError(tag + " timed out awaiting resume"));
                                }
                            } catch (InterruptedException e) {
                                Thread.currentThread().interrupt();
                                workerErr.set(e);
                            }
                        }
                    }
                };

                Thread worker = new Thread(new Runnable() {
                    @Override
                    public void run() {
                        try {
                            pausedResult.set(staleAdapter.vetoSectionCompile(task));
                        } catch (Throwable t) {
                            workerErr.set(t);
                            if (t instanceof VirtualMachineError) {
                                throw (VirtualMachineError) t;
                            }
                        } finally {
                            pausedAfterDelegateRead.countDown();
                        }
                    }
                }, "vst-" + tag);
                worker.start();
                try {
                    check(pausedAfterDelegateRead.await(TIMEOUT_MS, TimeUnit.MILLISECONDS),
                        tag + " worker paused after reading delegate A");
                    suite.afterVetoDelegateReadHookForTest = null;

                    // Shut down Run 1 and restart Run 2 with an enabled driver and no delegate.
                    check(suite.shutdown(TIMEOUT_MS), tag + " run1 shutdown");
                    check(suite.sectionCompileDelegate() == null && suite.hotLoopGateDelegate() == null,
                        tag + " run1 delegates cleared");

                    check(suite.initialize(HostAbi.MC_1_21_1, false), tag + " run2 init");
                    check(suite.applyConfig(VesselConfigBridge.KEY_PROFILE, VesselConfigBridge.PROFILE_BALANCED),
                        tag + " run2 balanced profile");
                    check(suite.applyConfig(VesselConfigBridge.KEY_MDI_TERRAIN, "true"), tag + " run2 mdi=true");
                    VesselPatchHooks.setEnabled(true);
                    suite.setTerrainGl(new StubTerrainGl());
                    VesselChunkRenderDriver driver2 = suite.chunkRenderDriver();
                    check(driver2 != null, tag + " run2 driver created");
                    driver2.setEnabled(true);
                    check(suite.hotLoopGateAdapter() != staleAdapter, tag + " run2 installed fresh adapter");
                } finally {
                    resumeAfterRestart.countDown();
                }

                worker.join(TIMEOUT_MS);
                check(!worker.isAlive(), tag + " worker exited");
                check(workerErr.get() == null, tag + " worker error: " + workerErr.get());
                check(!pausedResult.get(), tag + " paused callback from run1 must return false in run2");
                checkEq(Integer.valueOf(0), Integer.valueOf(delegateACalls.get()),
                    tag + " retired delegate A must not be invoked");

                // Calling staleAdapter directly after run2 attaches delegate B also fails open.
                suite.setSectionCompileDelegate(delegateB);
                check(!staleAdapter.vetoSectionCompile(task),
                    tag + " retained stale adapter returns false in run2");
                checkEq(Integer.valueOf(0), Integer.valueOf(delegateACalls.get()),
                    tag + " delegate A still untouched");
                checkEq(Integer.valueOf(0), Integer.valueOf(delegateBCalls.get()),
                    tag + " delegate B skipped via stale adapter");

                // Run 2's active adapter remains fully functional.
                check(VesselRuntime.vetoSectionCompile(task), tag + " run2 active adapter vetoes via delegate B");
                checkEq(Integer.valueOf(1), Integer.valueOf(delegateBCalls.get()),
                    tag + " delegate B invoked once via active adapter");
                checkEq(Long.valueOf(0L), Long.valueOf(suite.errorCount()), tag + " zero suite errors");
            } finally {
                suite.afterVetoDelegateReadHookForTest = null;
                suite.resetForTest();
            }
        }
    }

    private static MarrowBridge.Dispatcher newNoopBridgeDispatcher() {
        return (MarrowBridge.Dispatcher) java.lang.reflect.Proxy.newProxyInstance(
            MarrowBridge.Dispatcher.class.getClassLoader(),
            new Class<?>[] { MarrowBridge.Dispatcher.class },
            new java.lang.reflect.InvocationHandler() {
                @Override
                public Object invoke(Object proxy, java.lang.reflect.Method method, Object[] args) {
                    Class<?> rt = method.getReturnType();
                    if (rt == boolean.class) {
                        return Boolean.FALSE;
                    }
                    if (rt == int.class) {
                        return Integer.valueOf(0);
                    }
                    if (rt == long.class) {
                        return Long.valueOf(0L);
                    }
                    if (rt == float.class) {
                        return Float.valueOf(0.0f);
                    }
                    if (rt == double.class) {
                        return Double.valueOf(0.0);
                    }
                    return null;
                }
            }
        );
    }

    // Synthetic 1.21.1 and 26.1.2 fakes for LevelChunk block-entity discovery in VesselSectionCompileDelegate.
    private static final class NmdiBlockPos {
        private final long packed;

        NmdiBlockPos(int x, int y, int z) {
            this.packed = (((long) x & 0x3FFFFFFL) << 38)
                | (((long) z & 0x3FFFFFFL) << 12)
                | ((long) y & 0xFFFL);
        }

        @SuppressWarnings("unused")
        public long p() {
            return packed;
        }
    }

    private interface NmdiLevelAccessor {
        NmdiChunkSource cs();
    }

    private static final class NmdiLevelChunk {
        Map<NmdiBlockPos, Object> blockEntities = new LinkedHashMap<NmdiBlockPos, Object>();

        @SuppressWarnings("unused")
        public Map<NmdiBlockPos, Object> be() {
            return blockEntities;
        }
    }

    private static final class NmdiChunkSource {
        final Map<Long, NmdiLevelChunk> chunks = new HashMap<Long, NmdiLevelChunk>();

        void put(int cx, int cz, NmdiLevelChunk chunk) {
            chunks.put(Long.valueOf((((long) cx) << 32) | (cz & 0xFFFFFFFFL)), chunk);
        }

        @SuppressWarnings("unused")
        public NmdiLevelChunk cn(int cx, int cz) {
            return chunks.get(Long.valueOf((((long) cx) << 32) | (cz & 0xFFFFFFFFL)));
        }
    }

    private static final class NmdiClientLevel implements NmdiLevelAccessor {
        final NmdiChunkSource source = new NmdiChunkSource();

        @Override
        public NmdiChunkSource cs() {
            return source;
        }
    }

    private static final class NmdiVis {
        boolean allVisible;

        NmdiVis() {}

        NmdiVis(boolean allVisible) {
            this.allVisible = allVisible;
        }

        @SuppressWarnings("unused")
        public void sa(boolean v) {
            this.allVisible = v;
        }
    }

    private static class Nmdi21Compiled {
        public static final Nmdi21Compiled U = new Nmdi21Compiled() {};
        @SuppressWarnings("unused")
        public static final Nmdi21Compiled E = new Nmdi21Compiled() {};
        final List<Object> be = new ArrayList<Object>();
        NmdiVis vs = new NmdiVis(false);

        Nmdi21Compiled() {}
    }

    private static final class Nmdi21LevelRenderer {
        final List<Nmdi21RenderSection> recent = new ArrayList<Nmdi21RenderSection>();

        @SuppressWarnings("unused")
        void arc(Nmdi21RenderSection s) {
            recent.add(s);
        }
    }

    private static final class Nmdi21Minecraft {
        static volatile Nmdi21Minecraft instance;
        NmdiClientLevel lvl;
        Nmdi21LevelRenderer lr;

        @SuppressWarnings("unused")
        public static Nmdi21Minecraft gi() {
            return instance;
        }
    }

    private static final class Nmdi21Dispatcher {
        final Nmdi21LevelRenderer lr = new Nmdi21LevelRenderer();
    }

    private static final class Nmdi21RenderSection {
        final AtomicReference<Nmdi21Compiled> c = new AtomicReference<Nmdi21Compiled>(Nmdi21Compiled.U);
        final Nmdi21Dispatcher d;
        final NmdiBlockPos origin;
        boolean dirty = true;

        Nmdi21RenderSection(Nmdi21Dispatcher d, int sx, int sy, int sz) {
            this.d = d;
            this.origin = new NmdiBlockPos(sx << 4, sy << 4, sz << 4);
        }

        @SuppressWarnings("unused")
        public NmdiBlockPos go() {
            return origin;
        }

        @SuppressWarnings("unused")
        public boolean id() {
            return dirty;
        }
    }

    private abstract static class Nmdi21CompileTask {
        @SuppressWarnings("unused")
        final AtomicBoolean b = new AtomicBoolean();
    }

    private static final class Nmdi21RebuildTask extends Nmdi21CompileTask {
        Object r;
        @SuppressWarnings("unused")
        final Nmdi21RenderSection e;

        Nmdi21RebuildTask(Nmdi21RenderSection e, Object r) {
            this.e = e;
            this.r = r;
        }
    }

    private static final class Nmdi21ResortTask extends Nmdi21CompileTask {}

    private interface Nmdi26Mesh {
        default List<Object> getRenderableBlockEntities() {
            return Collections.emptyList();
        }
    }

    private static final class Nmdi26Pov {
        Nmdi26Pov() {}
    }

    private static final class Nmdi26Results {
        final List<Object> blockEntities = new ArrayList<Object>();
        NmdiVis visibilitySet = new NmdiVis(false);

        Nmdi26Results() {}
    }

    private static final class Nmdi26CompiledMesh implements Nmdi26Mesh {
        public static final Nmdi26Mesh UNCOMPILED = new Nmdi26Mesh() {};
        @SuppressWarnings("unused")
        public static final Nmdi26Mesh EMPTY = new Nmdi26Mesh() {};
        final List<Object> be;
        @SuppressWarnings("unused")
        final NmdiVis visibilitySet;

        Nmdi26CompiledMesh(Nmdi26Pov pov, Nmdi26Results results) {
            this.be = results.blockEntities;
            this.visibilitySet = results.visibilitySet;
        }

        @Override
        public List<Object> getRenderableBlockEntities() {
            return be;
        }
    }

    private static final class Nmdi26LevelRenderer {
        final List<Nmdi26RenderSection> recent = new ArrayList<Nmdi26RenderSection>();

        @SuppressWarnings("unused")
        void addRecentlyCompiledSection(Nmdi26RenderSection s) {
            recent.add(s);
        }
    }

    private static final class Nmdi26Minecraft {
        static volatile Nmdi26Minecraft instance;
        NmdiClientLevel level;
        Nmdi26LevelRenderer levelRenderer;

        @SuppressWarnings("unused")
        public static Nmdi26Minecraft getInstance() {
            return instance;
        }
    }

    private static final class Nmdi26Dispatcher {
        final ReentrantLock copyLock = new ReentrantLock();
        final Nmdi26LevelRenderer renderer = new Nmdi26LevelRenderer();
    }

    private static final class Nmdi26RenderSection {
        final AtomicReference<Nmdi26Mesh> sectionMesh =
            new AtomicReference<Nmdi26Mesh>(Nmdi26CompiledMesh.UNCOMPILED);
        final Nmdi26Dispatcher this$0;
        final long sectionNode;
        boolean dirty = true;
        final List<Nmdi26Mesh> released = new ArrayList<Nmdi26Mesh>();

        Nmdi26RenderSection(Nmdi26Dispatcher d, int sx, int sy, int sz) {
            this.this$0 = d;
            this.sectionNode = VesselSectionCompileDelegate.packSectionNode(sx, sy, sz);
        }

        @SuppressWarnings("unused")
        public long getSectionNode() {
            return sectionNode;
        }

        @SuppressWarnings("unused")
        public boolean isDirty() {
            return dirty;
        }

        @SuppressWarnings("unused")
        void releaseSectionMesh(Nmdi26Mesh prev) {
            released.add(prev);
        }
    }

    private abstract static class Nmdi26CompileTask {
        @SuppressWarnings("unused")
        final AtomicBoolean isCancelled = new AtomicBoolean();
        final AtomicBoolean isCompleted = new AtomicBoolean();
        @SuppressWarnings("unused")
        final Nmdi26RenderSection this$1;

        Nmdi26CompileTask(Nmdi26RenderSection s) {
            this.this$1 = s;
        }
    }

    private static final class Nmdi26RebuildTask extends Nmdi26CompileTask {
        Nmdi26RebuildTask(Nmdi26RenderSection s) {
            super(s);
        }
    }

    private static final class Nmdi26ResortTask extends Nmdi26CompileTask {
        Nmdi26ResortTask(Nmdi26RenderSection s) {
            super(s);
        }
    }

    private static String iname(Class<?> c) {
        return c.getName().replace('.', '/');
    }

    private static String idesc(Class<?> c) {
        return "L" + iname(c) + ";";
    }

    private static void testNativeMdiSectionCompileDelegateLevelChunkBlockEntities() throws Exception {
        resetGlobals();
        final ClassLoader cl = VesselSuiteTest.class.getClassLoader();
        final VesselSuite suite = newTestSuite(1, "nmdi-v5");
        final MarrowBridge.GbufferListener savedGb = MarrowBridge.gbufferListener;
        final MarrowBridge.GbufferListener savedGbDraw = MarrowBridge.gbufferDrawListener;
        final MarrowBridge.Dispatcher savedDisp = MarrowBridge.dispatcher;
        final long savedMask = MarrowBridge.activeHooksMask;
        final String pSrd = "net/minecraft/client/renderer/chunk/SectionRenderDispatcher";
        final String pCs = pSrd + "$CompiledSection";
        final String pRs = pSrd + "$RenderSection";
        final String pCt = pRs + "$CompileTask";
        final String pRb = pRs + "$RebuildTask";
        final String pRt = pRs + "$ResortTransparencyTask";
        final String pVis = "net/minecraft/client/renderer/chunk/VisibilitySet";
        final String pLr = "net/minecraft/client/renderer/LevelRenderer";
        final String pBp = "net/minecraft/core/BlockPos";
        final String pMc = "net/minecraft/client/Minecraft";
        final String pCl = "net/minecraft/client/multiplayer/ClientLevel";
        final String pLa = "net/minecraft/world/level/LevelAccessor";
        final String pChs = "net/minecraft/world/level/chunk/ChunkSource";
        final String pLc = "net/minecraft/world/level/chunk/LevelChunk";
        final String pSm = "net/minecraft/client/renderer/chunk/SectionMesh";
        final String pCsm = "net/minecraft/client/renderer/chunk/CompiledSectionMesh";
        final String pRes = "net/minecraft/client/renderer/chunk/SectionCompiler$Results";
        final String pPov = "net/minecraft/client/renderer/chunk/TranslucencyPointOfView";
        VesselSectionCompileDelegate del21 = null;
        VesselSectionCompileDelegate del26 = null;
        try {
            MarrowBridge.gbufferListener = null;
            MarrowBridge.gbufferDrawListener = null;
            MarrowBridge.dispatcher = newNoopBridgeDispatcher();
            MarrowBridge.activeHooksMask = HostAbi.HOOK_TERRAIN_DRAW;

            check(suite.initialize(HostAbi.MC_1_21_1, false), "nmdi init");
            Properties perf = new Properties();
            perf.setProperty(VesselConfigBridge.PROP_PERF_ENABLED, "true");
            check(VesselConfigBridge.applyProperties(perf, null) >= 1, "nmdi apply perf.enabled=true");
            check(VesselConfigBridge.isMdiTerrainEnabled(), "nmdi perf.enabled=true turns on mdiTerrain");

            // --- 1.21.1 COMPILED_SECTION with built-in LevelChunk block-entity reader ---
            SymbolTable sym21 = VesselLightSimTest.buildSyntheticSymbolTable(SymbolTable.MC_1_21_1, new String[][] {
                { "C\t" + pSrd, iname(Nmdi21Dispatcher.class), "" },
                { "C\t" + pCs, iname(Nmdi21Compiled.class), "" },
                { "C\t" + pRs, iname(Nmdi21RenderSection.class), "" },
                { "C\t" + pCt, iname(Nmdi21CompileTask.class), "" },
                { "C\t" + pRb, iname(Nmdi21RebuildTask.class), "" },
                { "C\t" + pRt, iname(Nmdi21ResortTask.class), "" },
                { "C\t" + pVis, iname(NmdiVis.class), "" },
                { "C\t" + pLr, iname(Nmdi21LevelRenderer.class), "" },
                { "C\t" + pBp, iname(NmdiBlockPos.class), "" },
                { "C\t" + pMc, iname(Nmdi21Minecraft.class), "" },
                { "C\t" + pCl, iname(NmdiClientLevel.class), "" },
                { "C\t" + pLa, iname(NmdiLevelAccessor.class), "" },
                { "C\t" + pChs, iname(NmdiChunkSource.class), "" },
                { "C\t" + pLc, iname(NmdiLevelChunk.class), "" },
                { "F\t" + pCt + "\tisCancelled", "b", "Ljava/util/concurrent/atomic/AtomicBoolean;" },
                { "F\t" + pRb + "\tthis$1", "e", idesc(Nmdi21RenderSection.class) },
                { "F\t" + pRb + "\tregion", "r", "Ljava/lang/Object;" },
                { "F\t" + pRs + "\tthis$0", "d", idesc(Nmdi21Dispatcher.class) },
                { "F\t" + pRs + "\tcompiled", "c", "Ljava/util/concurrent/atomic/AtomicReference;" },
                { "F\t" + pSrd + "\trenderer", "lr", idesc(Nmdi21LevelRenderer.class) },
                { "F\t" + pCs + "\tUNCOMPILED", "U", idesc(Nmdi21Compiled.class) },
                { "F\t" + pCs + "\tEMPTY", "E", idesc(Nmdi21Compiled.class) },
                { "F\t" + pCs + "\trenderableBlockEntities", "be", "Ljava/util/List;" },
                { "F\t" + pCs + "\tvisibilitySet", "vs", idesc(NmdiVis.class) },
                { "F\t" + pMc + "\tlevel", "lvl", idesc(NmdiClientLevel.class) },
                { "F\t" + pMc + "\tlevelRenderer", "lr", idesc(Nmdi21LevelRenderer.class) },
                { "M\t" + pRs + "\tgetOrigin\t()L" + pBp + ";", "go", "()" + idesc(NmdiBlockPos.class) },
                { "M\t" + pRs + "\tisDirty\t()Z", "id", "()Z" },
                { "M\t" + pBp + "\tasLong\t()J", "p", "()J" },
                { "M\t" + pVis + "\tsetAll\t(Z)V", "sa", "(Z)V" },
                { "M\t" + pLr + "\taddRecentlyCompiledSection\t(L" + pRs + ";)V", "arc", "(" + idesc(Nmdi21RenderSection.class) + ")V" },
                { "M\t" + pMc + "\tgetInstance\t()L" + pMc + ";", "gi", "()" + idesc(Nmdi21Minecraft.class) },
                { "M\t" + pLa + "\tgetChunkSource\t()L" + pChs + ";", "cs", "()" + idesc(NmdiChunkSource.class) },
                { "M\t" + pChs + "\tgetChunkNow\t(II)L" + pLc + ";", "cn", "(II)" + idesc(NmdiLevelChunk.class) },
                { "M\t" + pLc + "\tgetBlockEntities\t()Ljava/util/Map;", "be", "()Ljava/util/Map;" },
            });
            del21 = VesselSectionCompileDelegate.bind(
                sym21, cl, VesselConfigBridge::isMdiTerrainEnabled,
                (sx, sy, sz) -> !(sx == 9 && sz == 9), null, null);
            check(del21.isBound(), "nmdi21 bound");
            check(del21.hasLevelChunkMetadataReader(), "nmdi21 LevelChunk reader bound");
            suite.setSectionCompileDelegate(del21);

            Nmdi21Dispatcher disp21 = new Nmdi21Dispatcher();
            NmdiClientLevel lvl21 = new NmdiClientLevel();
            NmdiLevelChunk chunk21 = new NmdiLevelChunk();
            chunk21.blockEntities.put(new NmdiBlockPos(18, 65, -15), "chest");
            chunk21.blockEntities.put(new NmdiBlockPos(19, 70, -1), "sign");
            chunk21.blockEntities.put(new NmdiBlockPos(18, 80, -15), "upper-beacon");
            lvl21.source.put(1, -1, chunk21);
            Nmdi21Minecraft mc21 = new Nmdi21Minecraft();
            mc21.lvl = lvl21;
            mc21.lr = disp21.lr;
            Nmdi21Minecraft.instance = mc21;

            Nmdi21RenderSection sec21 = new Nmdi21RenderSection(disp21, 1, 4, -1);
            Nmdi21RebuildTask task21 = new Nmdi21RebuildTask(sec21, new Object());
            check(VesselRuntime.vetoSectionCompile(task21), "nmdi21 vetoes uncompiled section without driver");
            checkEq(Arrays.asList("chest", "sign"), sec21.c.get().be, "nmdi21 preserves matching section BEs");
            check(sec21.c.get().vs.allVisible, "nmdi21 installs open VisibilitySet");
            check(task21.r == null, "nmdi21 clears RebuildTask.region");
            checkEq(Integer.valueOf(1), Integer.valueOf(disp21.lr.recent.size()), "nmdi21 notified LevelRenderer");

            // Dirty section with stale closed VisibilitySet gets refreshed BEs and open VisibilitySet.
            Nmdi21Compiled closedPrev = new Nmdi21Compiled();
            closedPrev.be.add("stale-chest");
            closedPrev.vs = new NmdiVis(false);
            sec21.c.set(closedPrev);
            sec21.dirty = true;
            chunk21.blockEntities.clear();
            chunk21.blockEntities.put(new NmdiBlockPos(16, 64, -16), "machine");
            check(VesselRuntime.vetoSectionCompile(new Nmdi21RebuildTask(sec21, new Object())),
                "nmdi21 vetoes dirty section with updated BE");
            checkEq(Collections.singletonList("machine"), sec21.c.get().be, "nmdi21 refreshed dirty BEs");
            check(sec21.c.get().vs.allVisible, "nmdi21 replaced closed VisibilitySet with open");

            // Empty chunk BE map clears stale BEs.
            sec21.dirty = true;
            chunk21.blockEntities.clear();
            check(VesselRuntime.vetoSectionCompile(new Nmdi21RebuildTask(sec21, new Object())),
                "nmdi21 vetoes dirty section with empty BE map");
            check(sec21.c.get().be.isEmpty(), "nmdi21 cleared stale BEs");
            check(sec21.c.get().vs.allVisible, "nmdi21 empty BE keeps open VisibilitySet");

            // Unloaded chunk, mismatched renderer, CME, ResortTransparencyTask, and non-owned fail open.
            Nmdi21RenderSection unloaded21 = new Nmdi21RenderSection(disp21, 5, 4, 5);
            check(!VesselRuntime.vetoSectionCompile(new Nmdi21RebuildTask(unloaded21, new Object())),
                "nmdi21 unloaded chunk fails open");
            check(unloaded21.c.get() == Nmdi21Compiled.U, "nmdi21 unloaded chunk untouched");

            mc21.lr = new Nmdi21LevelRenderer();
            sec21.dirty = true;
            Nmdi21Compiled beforeMismatch = sec21.c.get();
            check(!VesselRuntime.vetoSectionCompile(new Nmdi21RebuildTask(sec21, new Object())),
                "nmdi21 mismatched LevelRenderer fails open");
            check(sec21.c.get() == beforeMismatch, "nmdi21 mismatched renderer untouched");
            mc21.lr = disp21.lr;

            chunk21.blockEntities = new AbstractMap<NmdiBlockPos, Object>() {
                @Override
                public boolean isEmpty() {
                    return false;
                }
                @Override
                public Set<Entry<NmdiBlockPos, Object>> entrySet() {
                    throw new ConcurrentModificationException("concurrent-be");
                }
            };
            sec21.dirty = true;
            check(!VesselRuntime.vetoSectionCompile(new Nmdi21RebuildTask(sec21, new Object())),
                "nmdi21 CME during BE read fails open");
            checkEq(Long.valueOf(0L), Long.valueOf(del21.errorPassThroughCount()), "nmdi21 CME not an error");

            check(!VesselRuntime.vetoSectionCompile(new Nmdi21ResortTask()), "nmdi21 resort fails open");
            checkEq(Long.valueOf(1L), Long.valueOf(del21.resortPassThroughCount()), "nmdi21 resort counted");
            Nmdi21RenderSection unowned21 = new Nmdi21RenderSection(disp21, 9, 4, 9);
            check(!VesselRuntime.vetoSectionCompile(new Nmdi21RebuildTask(unowned21, new Object())),
                "nmdi21 non-owned section fails open");

            // --- 26.1.2 SECTION_MESH with built-in LevelChunk block-entity reader ---
            SymbolTable sym26 = VesselLightSimTest.buildSyntheticSymbolTable(SymbolTable.MC_26_1_2, new String[][] {
                { "C\t" + pSrd, iname(Nmdi26Dispatcher.class), "" },
                { "C\t" + pRs, iname(Nmdi26RenderSection.class), "" },
                { "C\t" + pCt, iname(Nmdi26CompileTask.class), "" },
                { "C\t" + pRb, iname(Nmdi26RebuildTask.class), "" },
                { "C\t" + pRt, iname(Nmdi26ResortTask.class), "" },
                { "C\t" + pSm, iname(Nmdi26Mesh.class), "" },
                { "C\t" + pCsm, iname(Nmdi26CompiledMesh.class), "" },
                { "C\t" + pRes, iname(Nmdi26Results.class), "" },
                { "C\t" + pPov, iname(Nmdi26Pov.class), "" },
                { "C\t" + pVis, iname(NmdiVis.class), "" },
                { "C\t" + pLr, iname(Nmdi26LevelRenderer.class), "" },
                { "C\t" + pBp, iname(NmdiBlockPos.class), "" },
                { "C\t" + pMc, iname(Nmdi26Minecraft.class), "" },
                { "C\t" + pCl, iname(NmdiClientLevel.class), "" },
                { "C\t" + pLa, iname(NmdiLevelAccessor.class), "" },
                { "C\t" + pChs, iname(NmdiChunkSource.class), "" },
                { "C\t" + pLc, iname(NmdiLevelChunk.class), "" },
                { "M\t" + pBp + "\tasLong\t()J", "p", "()J" },
                { "M\t" + pVis + "\tsetAll\t(Z)V", "sa", "(Z)V" },
                { "M\t" + pLr + "\taddRecentlyCompiledSection\t(L" + pRs + ";)V",
                    "addRecentlyCompiledSection", "(" + idesc(Nmdi26RenderSection.class) + ")V" },
                { "M\t" + pRs + "\treleaseSectionMesh\t(L" + pSm + ";)V",
                    "releaseSectionMesh", "(" + idesc(Nmdi26Mesh.class) + ")V" },
                { "M\t" + pMc + "\tgetInstance\t()L" + pMc + ";",
                    "getInstance", "()" + idesc(Nmdi26Minecraft.class) },
                { "M\t" + pLa + "\tgetChunkSource\t()L" + pChs + ";", "cs", "()" + idesc(NmdiChunkSource.class) },
                { "M\t" + pChs + "\tgetChunkNow\t(II)L" + pLc + ";", "cn", "(II)" + idesc(NmdiLevelChunk.class) },
                { "M\t" + pLc + "\tgetBlockEntities\t()Ljava/util/Map;", "be", "()Ljava/util/Map;" },
            });
            del26 = VesselSectionCompileDelegate.bind(
                sym26, cl, VesselConfigBridge::isMdiTerrainEnabled, null, null, null);
            check(del26.isBound(), "nmdi26 bound");
            check(del26.hasLevelChunkMetadataReader(), "nmdi26 LevelChunk reader bound");
            suite.setSectionCompileDelegate(del26);

            Nmdi26Dispatcher disp26 = new Nmdi26Dispatcher();
            NmdiClientLevel lvl26 = new NmdiClientLevel();
            NmdiLevelChunk chunk26 = new NmdiLevelChunk();
            chunk26.blockEntities.put(new NmdiBlockPos(-30, -10, 35), "sign-26");
            chunk26.blockEntities.put(new NmdiBlockPos(-30, 0, 35), "other-y-26");
            lvl26.source.put(-2, 2, chunk26);
            Nmdi26Minecraft mc26 = new Nmdi26Minecraft();
            mc26.level = lvl26;
            mc26.levelRenderer = disp26.renderer;
            Nmdi26Minecraft.instance = mc26;

            Nmdi26RenderSection sec26 = new Nmdi26RenderSection(disp26, -2, -1, 2);
            Nmdi26RebuildTask task26 = new Nmdi26RebuildTask(sec26);
            check(VesselRuntime.vetoSectionCompile(task26), "nmdi26 vetoes uncompiled section without driver");
            check(task26.isCompleted.get(), "nmdi26 marks task completed");
            checkEq(Collections.singletonList("sign-26"), sec26.sectionMesh.get().getRenderableBlockEntities(),
                "nmdi26 preserves matching section BE");
            check(((Nmdi26CompiledMesh) sec26.sectionMesh.get()).visibilitySet.allVisible,
                "nmdi26 installs open VisibilitySet");
            Nmdi26Mesh prevMesh26 = sec26.sectionMesh.get();
            sec26.dirty = true;
            chunk26.blockEntities.clear();
            chunk26.blockEntities.put(new NmdiBlockPos(-31, -1, 32), "chest-26");
            check(VesselRuntime.vetoSectionCompile(new Nmdi26RebuildTask(sec26)),
                "nmdi26 vetoes dirty section with updated BE");
            checkEq(Collections.singletonList("chest-26"), sec26.sectionMesh.get().getRenderableBlockEntities(),
                "nmdi26 refreshed dirty BE");
            check(sec26.released.contains(prevMesh26), "nmdi26 released displaced mesh");
            check(!VesselRuntime.vetoSectionCompile(new Nmdi26ResortTask(sec26)), "nmdi26 resort fails open");

            // Confirm chunkRenderDriver was never lazily allocated.
            Map<String, Object> json = asObject(StrictJsonParser.parse(suite.formatStatusJson()));
            check(json.get("chunk_render_driver") == null, "nmdi never allocated chunkRenderDriver");
        } finally {
            Nmdi21Minecraft.instance = null;
            Nmdi26Minecraft.instance = null;
            if (del21 != null) {
                del21.close();
            }
            if (del26 != null) {
                del26.close();
            }
            MarrowBridge.gbufferListener = savedGb;
            MarrowBridge.gbufferDrawListener = savedGbDraw;
            MarrowBridge.dispatcher = savedDisp;
            MarrowBridge.activeHooksMask = savedMask;
            suite.resetForTest();
        }
    }

    private static void checkAllSettersNull(VesselSuite suite, String phase) {
        check(suite.hudGl() == null, phase + " cleared hudGl");
        check(suite.terrainGl() == null, phase + " cleared terrainGl");
        check(suite.immediateBatchSink() == null, phase + " cleared immediateBatchSink");
        check(suite.entityAabbReader() == null, phase + " cleared entityAabbReader");
        check(suite.blockEntityPosReader() == null, phase + " cleared blockEntityPosReader");
        check(suite.lightmapKeyProvider() == null, phase + " cleared lightmapKeyProvider");
        check(suite.lightmapRenderStateKeyProvider() == null, phase + " cleared lightmapRenderStateKeyProvider");
        check(suite.levelLightEngineBridge() == null, phase + " cleared levelLightEngineBridge");
        check(suite.levelLightEngineReceiver() == null, phase + " cleared levelLightEngineReceiver");
        check(suite.serverTickBridge() == null, phase + " cleared serverTickBridge");
        check(suite.serverTickKeyReader() == null, phase + " cleared serverTickKeyReader");
        check(suite.hotLoopGateDelegate() == null, phase + " cleared hotLoopGateDelegate");
        check(suite.sectionCompileDelegate() == null, phase + " cleared sectionCompileDelegate");
        check(suite.quadInterner() == null, phase + " cleared quadInterner");
    }

    private static void rethrowUncheckedForTest(Throwable t) {
        if (t instanceof RuntimeException) {
            throw (RuntimeException) t;
        }
        if (t instanceof Error) {
            throw (Error) t;
        }
        throw new IllegalStateException(t);
    }

    private static void restoreProperty(String key, String previous) {
        if (previous == null) {
            System.clearProperty(key);
        } else {
            System.setProperty(key, previous);
        }
    }

    private static final class RecordingListener implements LifecycleListener {
        private final String name;
        private final List<String> log;

        RecordingListener(String name, List<String> log) {
            this.name = name;
            this.log = log;
        }

        @Override
        public void onFrameBegin(
            int dim, double camX, double camY, double camZ,
            float yawDeg, float pitchDeg, float fovDeg, float aspect,
            float near, float far, long frameIndex
        ) {
            log.add(name + ":frame:" + dim + ":" + frameIndex);
        }

        @Override
        public void onSectionDirty(int dim, int sx, int sy, int sz) {
            log.add(name + ":dirty:" + dim + ":" + sx + ":" + sy + ":" + sz);
        }

        @Override
        public void onChunkUnload(int dim, int cx, int cz) {
            log.add(name + ":chunk:" + dim + ":" + cx + ":" + cz);
        }

        @Override
        public void onWorldUnload(int dim) {
            log.add(name + ":world:" + dim);
        }

        @Override
        public void onResourceReload() {
            log.add(name + ":reload");
        }

        @Override
        public void onShutdown() {
            log.add(name + ":shutdown");
        }
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> asObject(Object value) {
        if (!(value instanceof Map<?, ?>)) {
            throw new AssertionError("Expected JSON object, got: " + value);
        }
        return (Map<String, Object>) value;
    }

    @SuppressWarnings("unchecked")
    private static List<Object> asArray(Object value) {
        if (!(value instanceof List<?>)) {
            throw new AssertionError("Expected JSON array, got: " + value);
        }
        return (List<Object>) value;
    }

    /** Minimal strict RFC 8259 JSON parser (rejects duplicate keys, trailing commas, control chars). */
    private static final class StrictJsonParser {
        private final String src;
        private int pos;

        private StrictJsonParser(String src) {
            this.src = src;
        }

        static Object parse(String src) {
            StrictJsonParser p = new StrictJsonParser(src);
            p.skipWs();
            Object v = p.parseValue();
            p.skipWs();
            if (p.pos != p.src.length()) {
                throw new AssertionError("Trailing JSON token at index " + p.pos);
            }
            return v;
        }

        private void skipWs() {
            while (pos < src.length()) {
                char c = src.charAt(pos);
                if (c == ' ' || c == '\t' || c == '\n' || c == '\r') {
                    pos++;
                } else {
                    break;
                }
            }
        }

        private Object parseValue() {
            if (pos >= src.length()) {
                throw new AssertionError("Unexpected end of JSON");
            }
            char c = src.charAt(pos);
            if (c == '{') {
                return parseObject();
            }
            if (c == '[') {
                return parseArray();
            }
            if (c == '"') {
                return parseString();
            }
            if (c == 't') {
                expectLiteral("true");
                return Boolean.TRUE;
            }
            if (c == 'f') {
                expectLiteral("false");
                return Boolean.FALSE;
            }
            if (c == 'n') {
                expectLiteral("null");
                return null;
            }
            if (c == '-' || (c >= '0' && c <= '9')) {
                return parseNumber();
            }
            throw new AssertionError("Unexpected char '" + c + "' at index " + pos);
        }

        private Map<String, Object> parseObject() {
            pos++; // '{'
            Map<String, Object> map = new HashMap<String, Object>();
            skipWs();
            if (pos < src.length() && src.charAt(pos) == '}') {
                pos++;
                return map;
            }
            while (true) {
                skipWs();
                if (pos >= src.length() || src.charAt(pos) != '"') {
                    throw new AssertionError("Expected JSON key string at index " + pos);
                }
                String key = parseString();
                if (map.containsKey(key)) {
                    throw new AssertionError("Duplicate JSON key: " + key);
                }
                skipWs();
                expectChar(':');
                skipWs();
                map.put(key, parseValue());
                skipWs();
                if (pos >= src.length()) {
                    throw new AssertionError("Unterminated JSON object");
                }
                char c = src.charAt(pos++);
                if (c == '}') {
                    return map;
                }
                if (c != ',') {
                    throw new AssertionError("Expected ',' or '}' at index " + (pos - 1));
                }
            }
        }

        private List<Object> parseArray() {
            pos++; // '['
            List<Object> list = new ArrayList<Object>();
            skipWs();
            if (pos < src.length() && src.charAt(pos) == ']') {
                pos++;
                return list;
            }
            while (true) {
                skipWs();
                list.add(parseValue());
                skipWs();
                if (pos >= src.length()) {
                    throw new AssertionError("Unterminated JSON array");
                }
                char c = src.charAt(pos++);
                if (c == ']') {
                    return list;
                }
                if (c != ',') {
                    throw new AssertionError("Expected ',' or ']' at index " + (pos - 1));
                }
            }
        }

        private String parseString() {
            pos++; // '"'
            StringBuilder sb = new StringBuilder();
            while (pos < src.length()) {
                char c = src.charAt(pos++);
                if (c == '"') {
                    return sb.toString();
                }
                if (c < 0x20) {
                    throw new AssertionError("Unescaped control char 0x" + Integer.toHexString(c));
                }
                if (c == '\\') {
                    if (pos >= src.length()) {
                        throw new AssertionError("Unterminated escape sequence");
                    }
                    char e = src.charAt(pos++);
                    switch (e) {
                        case '"': sb.append('"'); break;
                        case '\\': sb.append('\\'); break;
                        case '/': sb.append('/'); break;
                        case 'b': sb.append('\b'); break;
                        case 'f': sb.append('\f'); break;
                        case 'n': sb.append('\n'); break;
                        case 'r': sb.append('\r'); break;
                        case 't': sb.append('\t'); break;
                        case 'u':
                            if (pos + 4 > src.length()) {
                                throw new AssertionError("Truncated \\u escape");
                            }
                            sb.append((char) Integer.parseInt(src.substring(pos, pos + 4), 16));
                            pos += 4;
                            break;
                        default:
                            throw new AssertionError("Invalid JSON escape \\" + e);
                    }
                } else {
                    sb.append(c);
                }
            }
            throw new AssertionError("Unterminated JSON string");
        }

        private Object parseNumber() {
            int start = pos;
            if (src.charAt(pos) == '-') {
                pos++;
            }
            if (pos >= src.length()) {
                throw new AssertionError("Invalid JSON number at " + start);
            }
            if (src.charAt(pos) == '0') {
                pos++;
                if (pos < src.length() && src.charAt(pos) >= '0' && src.charAt(pos) <= '9') {
                    throw new AssertionError("Leading zero in JSON number at " + start);
                }
            } else if (src.charAt(pos) >= '1' && src.charAt(pos) <= '9') {
                while (pos < src.length() && src.charAt(pos) >= '0' && src.charAt(pos) <= '9') {
                    pos++;
                }
            } else {
                throw new AssertionError("Invalid JSON number at " + start);
            }
            boolean isFloat = false;
            if (pos < src.length() && src.charAt(pos) == '.') {
                isFloat = true;
                pos++;
                int fracStart = pos;
                while (pos < src.length() && src.charAt(pos) >= '0' && src.charAt(pos) <= '9') {
                    pos++;
                }
                if (pos == fracStart) {
                    throw new AssertionError("Empty fraction in JSON number at " + start);
                }
            }
            if (pos < src.length() && (src.charAt(pos) == 'e' || src.charAt(pos) == 'E')) {
                isFloat = true;
                pos++;
                if (pos < src.length() && (src.charAt(pos) == '+' || src.charAt(pos) == '-')) {
                    pos++;
                }
                int expStart = pos;
                while (pos < src.length() && src.charAt(pos) >= '0' && src.charAt(pos) <= '9') {
                    pos++;
                }
                if (pos == expStart) {
                    throw new AssertionError("Empty exponent in JSON number at " + start);
                }
            }
            String token = src.substring(start, pos);
            if (isFloat) {
                return Double.valueOf(Double.parseDouble(token));
            }
            return Long.valueOf(Long.parseLong(token));
        }

        private void expectLiteral(String lit) {
            if (!src.startsWith(lit, pos)) {
                throw new AssertionError("Expected '" + lit + "' at index " + pos);
            }
            pos += lit.length();
        }

        private void expectChar(char expected) {
            if (pos >= src.length() || src.charAt(pos) != expected) {
                throw new AssertionError("Expected '" + expected + "' at index " + pos);
            }
            pos++;
        }
    }

    private static void check(boolean cond, String msg) {
        if (cond) {
            passed++;
        } else {
            failed++;
            System.err.println("FAIL: " + msg);
        }
    }

    private static void checkEq(Object expected, Object actual, String msg) {
        boolean eq = expected == null ? actual == null : expected.equals(actual);
        if (eq) {
            passed++;
        } else {
            failed++;
            System.err.println("FAIL: " + msg + " (expected=" + expected + ", actual=" + actual + ")");
        }
    }

    private static <E extends Throwable> void expectThrows(Class<E> type, String msg, Runnable action) {
        try {
            action.run();
        } catch (Throwable t) {
            if (type.isInstance(t)) {
                passed++;
                return;
            }
            failed++;
            System.err.println("FAIL: " + msg + " (expected " + type.getName() + ", got " + t + ")");
            return;
        }
        failed++;
        System.err.println("FAIL: " + msg + " (expected " + type.getName() + ", threw nothing)");
    }
}
