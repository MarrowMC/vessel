package com.marrow.hostcore;

import com.marrow.bridge.MarrowBridge;
import com.marrow.bridge.VesselRuntime;
import com.marrow.hostcore.VesselCullBridge.ChunkOpacityLookup;
import com.marrow.hostcore.VesselCullBridge.SectionVisBitset;
import com.marrow.hostcore.VesselHudCacheBridge.HudGl;
import com.marrow.hostcore.VesselHudCacheBridge.HudStateKey;
import com.marrow.hostcore.VesselHudCacheBridge.Outcome;
import com.marrow.hostcore.VesselSuite.LifecycleListener;
import java.nio.ByteBuffer;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Callable;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.LongSupplier;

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
            check(preJson.containsKey("startup") && preJson.get("startup") == null, "pre-init startup null");

            // No-op lifecycle calls before init must not throw or increment errors.
            suite.onFrameBegin(0, 0, 0, 0, 0f, 0f, 70f, 1.0f, 0.1f, 100f, 0L);
            suite.onSectionDirty(0, 1, 2, 3);
            suite.onChunkUnload(0, 1, 2);
            suite.onWorldUnload(0);
            suite.onResourceReload();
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

            // Idempotent double-init keeps original state and pool.
            VesselDynamicFramePacer firstPacer = suite.framePacer();
            VesselChunkIoPool firstPool = suite.chunkIoPool();
            VesselCullBridge firstCull = suite.cullBridge();
            check(!suite.initialize(HostAbi.MC_1_7_10, true), "second initialize returns false");
            checkEq(HostAbi.MC_1_21_1, suite.mcVersion(), "double-init preserves mcVersion");
            check(suite.framePacer() == firstPacer, "double-init preserves framePacer");
            check(suite.chunkIoPool() == firstPool, "double-init preserves chunkIoPool");
            check(suite.cullBridge() == firstCull, "double-init preserves cullBridge");
            checkEq(2, countLiveThreads(prefix), "double-init does not leak threads");

            // Delegates are bound in VesselPatchHooks immediately.
            check(VesselPatchHooks.framePacer() != null, "VesselPatchHooks framePacer bound");
            check(VesselPatchHooks.renderFactorCache() != null, "VesselPatchHooks renderFactorCache bound");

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

            // QuadInterner delegation.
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
            check(firstCull.isShutdown(), "cullBridge shut down");
            check(suite.startupTimer() != null, "startupTimer retained for post-shutdown inspection");
            checkEq(0, countLiveThreads(prefix), "0 leaked chunk IO threads after shutdown");
            checkEq(0, countLiveThreads(VesselCullBridge.WORKER_THREAD_PREFIX), "0 leaked cull worker threads after shutdown");
            Map<String, Object> postJson = asObject(StrictJsonParser.parse(suite.formatStatusJson()));
            check(postJson.containsKey("cull") && postJson.get("cull") == null, "post-shutdown cull null");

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
            check(pacer1 != null, "pacer1 registered");

            suite.registerSubsystem("gate", new LifecycleListener() {
                @Override
                public void onShutdown() {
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
            check(pacer2 != null && pacer2 != pacer1, "fresh framePacer survived old shutdown completion");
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
            check(suite.initialize(HostAbi.MC_1_21_1, true), "init for VME test");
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
