package com.marrow.hostcore;

import com.marrow.hostcore.VesselHudCacheBridge.BlendMode;
import com.marrow.hostcore.VesselHudCacheBridge.BypassReason;
import com.marrow.hostcore.VesselHudCacheBridge.HudCacheStats;
import com.marrow.hostcore.VesselHudCacheBridge.HudGl;
import com.marrow.hostcore.VesselHudCacheBridge.HudStateKey;
import com.marrow.hostcore.VesselHudCacheBridge.HudTarget;
import com.marrow.hostcore.VesselHudCacheBridge.Lwjgl2HudGl;
import com.marrow.hostcore.VesselHudCacheBridge.Lwjgl3HudGl;
import com.marrow.hostcore.VesselHudCacheBridge.Outcome;
import java.nio.ByteBuffer;
import java.nio.FloatBuffer;
import java.nio.IntBuffer;
import java.util.Arrays;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Map;
import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Set;
import java.lang.ref.ReferenceQueue;
import java.lang.ref.WeakReference;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.IntConsumer;
import java.util.function.ToIntFunction;
import java.util.function.LongSupplier;
import java.util.function.ToLongFunction;

/**
 * Pure Java 8 standalone test suite for {@link VesselHudCacheBridge},
 * {@link HudStateKey}, {@link HudTarget}, {@link Lwjgl3HudGl}, and
 * {@link Lwjgl2HudGl}.
 */
public final class VesselHudCacheBridgeTest {
    private static int passed;

    private VesselHudCacheBridgeTest() {
    }

    /** Runs all verification checks and exits with status 0 on success. */
    public static void main(String[] args) {
        testHundredIdenticalFrames();
        testEverySingleKeyFieldForcesRedraw();
        testFloatCanonicalization();
        testBypassReasonsAndHideGui();
        testInvalidationHooks();
        testMaxStaleAndAnimatedSpriteRefresh();
        testResizeAndDimensionBounds();
        testPartialAllocationFailureCleanup();
        testDrawThrowRestoresDistinctFbosAndState();
        testRestoreFailureSuppressedBehindPrimary();
        testDestroyIdempotentAndZeroLeaks();
        testBlendModesAndCompositeStateRestore();
        testIndexedBlendSaveRestoreAcrossHitMissAndDirectComposite();
        testHotbarHashingSensitivity();
        testKeyAndStatsHelpers();
        testReentrantBypass();
        testReflectiveLwjgl3HudGl();
        testReflectiveLwjgl3ShaderFailureCleanup();
        testReflectiveLwjgl2HudGlCoreAndExt();
        testScissorColorMaskClearAndLwjgl2CurrentColor();
        testLwjgl2ErrorPreservationAndLwjgl3CleanupVme();
        testLwjgl2GlEndFailurePreservation();
        testLwjgl2CapabilitySelectionAndSplitFboBypass();
        testLwjgl3CapabilitySelectionAndSamplerSkip();
        testScissorBoxSavedAndRestoredOnCacheMiss();
        testStreamingVboFlushSinkRequiresStateBinder();
        testVesselLiveReadersEntityAabb();
        testVesselLiveReadersBlockEntityPos();
        testVesselLiveReadersLightmapRenderState26();
        testVesselLiveReadersServerTickKeyReader();
        testVesselLiveReadersAttachAllIfReady();
        testVesselLiveReadersGoalSelectorIdentityNoCollision();
        testVesselLiveReadersAttachAllIfReadyConcurrency();
        System.out.println("[VesselHudCacheBridgeTest] PASS (" + passed + " checks)");
    }

    // -----------------------------------------------------------------------
    // 1. 100 identical frames
    // -----------------------------------------------------------------------

    private static void testHundredIdenticalFrames() {
        MockHudGl gl = new MockHudGl();
        VesselHudCacheBridge bridge = new VesselHudCacheBridge();
        HudStateKey key = sampleKey();
        AtomicInteger draws = new AtomicInteger();

        for (int i = 0; i < 100; i++) {
            Outcome out = bridge.executeHud(key, gl, new Runnable() {
                @Override
                public void run() {
                    draws.incrementAndGet();
                    checkEq(0.0f, gl.clearColor[0], "clear R");
                    checkEq(0.0f, gl.clearColor[1], "clear G");
                    checkEq(0.0f, gl.clearColor[2], "clear B");
                    checkEq(0.0f, gl.clearColor[3], "clear A");
                    checkEq(bridge.target().framebuffer(), gl.drawFbo, "draw into offscreen FBO");
                }
            });
            if (i == 0) {
                check(out == Outcome.CACHE_MISS, "frame 0 is CACHE_MISS");
                check(out.didDrawVanillaHud(), "frame 0 drew HUD");
                check(out.didComposite(), "frame 0 composited");
            } else {
                check(out == Outcome.CACHE_HIT, "frame " + i + " is CACHE_HIT");
                check(!out.didDrawVanillaHud(), "frame " + i + " did not draw HUD");
                check(out.didComposite(), "frame " + i + " composited");
            }
        }

        checkEq(1, draws.get(), "drawVanillaHud called exactly once");
        checkEq(100, gl.compositeCalls, "composite called on every frame");
        checkEq(1, gl.clearCalls, "clear called once");
        checkEq(1, gl.liveFbos.size(), "1 live FBO");
        checkEq(1, gl.liveTextures.size(), "1 live texture");
        checkEq(VesselHudCacheBridge.GL_RGBA8, gl.lastInternalFormat, "RGBA8 internal format");
        checkEq(VesselHudCacheBridge.GL_NEAREST, gl.texParams.get(VesselHudCacheBridge.GL_TEXTURE_MIN_FILTER), "NEAREST min");
        checkEq(VesselHudCacheBridge.GL_NEAREST, gl.texParams.get(VesselHudCacheBridge.GL_TEXTURE_MAG_FILTER), "NEAREST mag");
        checkEq(VesselHudCacheBridge.GL_CLAMP_TO_EDGE, gl.texParams.get(VesselHudCacheBridge.GL_TEXTURE_WRAP_S), "CLAMP_TO_EDGE wrap S");
        checkEq(VesselHudCacheBridge.GL_CLAMP_TO_EDGE, gl.texParams.get(VesselHudCacheBridge.GL_TEXTURE_WRAP_T), "CLAMP_TO_EDGE wrap T");

        HudCacheStats s = bridge.stats();
        checkEq(99L, s.hits, "hits == 99");
        checkEq(1L, s.misses, "misses == 1");
        checkEq(0L, s.bypasses, "bypasses == 0");
        checkEq(0L, s.resizes, "resizes == 0");
        checkEq(0L, s.invalidations, "invalidations == 0");
        checkEq(1L, s.creates, "creates == 1");
        checkEq(100L, s.totalFrames(), "totalFrames == 100");
        check(Math.abs(s.hitRate() - 0.99) < 1e-12, "hitRate == 0.99, got " + s.hitRate());
        check(Math.abs(bridge.hitRate() - 0.99) < 1e-12, "bridge.hitRate() == 0.99");

        bridge.destroy(gl);
        checkEq(0, gl.liveFbos.size(), "0 live FBOs after destroy");
        checkEq(0, gl.liveTextures.size(), "0 live textures after destroy");
    }

    // -----------------------------------------------------------------------
    // 2. Every single non-bypass field change forces redraw
    // -----------------------------------------------------------------------

    private interface KeyMutator {
        void mutate(HudStateKey k);
    }

    private static void assertFieldTriggersRedraw(String name, KeyMutator mutator) {
        MockHudGl gl = new MockHudGl();
        VesselHudCacheBridge bridge = new VesselHudCacheBridge();
        HudStateKey key = sampleKey();
        AtomicInteger draws = new AtomicInteger();
        Runnable draw = new Runnable() {
            @Override
            public void run() {
                draws.incrementAndGet();
            }
        };

        check(bridge.executeHud(key, gl, draw) == Outcome.CACHE_MISS, name + ": initial miss");
        check(bridge.executeHud(key, gl, draw) == Outcome.CACHE_HIT, name + ": steady hit");
        check(!bridge.shouldRedraw(key), name + ": shouldRedraw false before mutate");

        mutator.mutate(key);
        check(bridge.shouldRedraw(key), name + ": shouldRedraw true after mutate");
        check(bridge.executeHud(key, gl, draw) == Outcome.CACHE_MISS, name + ": mutated miss");
        check(bridge.executeHud(key, gl, draw) == Outcome.CACHE_HIT, name + ": post-mutate hit");
        checkEq(2, draws.get(), name + ": exactly 2 draws");

        bridge.destroy(gl);
        checkEq(0, gl.liveFbos.size(), name + ": 0 leaked FBOs");
        checkEq(0, gl.liveTextures.size(), name + ": 0 leaked textures");
    }

    private static void testEverySingleKeyFieldForcesRedraw() {
        assertFieldTriggersRedraw("width", k -> k.width = 1281);
        assertFieldTriggersRedraw("height", k -> k.height = 721);
        assertFieldTriggersRedraw("guiScale", k -> k.guiScale = 4);
        assertFieldTriggersRedraw("healthBits", k -> k.setHealth(19.5f));
        assertFieldTriggersRedraw("absorptionBits", k -> k.setAbsorption(4.0f));
        assertFieldTriggersRedraw("maxHealthBits", k -> k.setMaxHealth(24.0f));
        assertFieldTriggersRedraw("foodLevel", k -> k.foodLevel = 18);
        assertFieldTriggersRedraw("airSupply", k -> k.airSupply = 250);
        assertFieldTriggersRedraw("armorValue", k -> k.armorValue = 16);
        assertFieldTriggersRedraw("xpLevel", k -> k.xpLevel = 31);
        assertFieldTriggersRedraw("xpProgressBits", k -> k.setXpProgress(0.75f));
        assertFieldTriggersRedraw("selectedSlot", k -> k.selectedSlot = 3);
        assertFieldTriggersRedraw("hotbarItemsHash", k -> k.hotbarItemsHash ^= 0x1L);
        assertFieldTriggersRedraw("offhandHash", k -> k.offhandHash ^= 0x10L);
        assertFieldTriggersRedraw("bossBarHash", k -> k.bossBarHash ^= 0x100L);
        assertFieldTriggersRedraw("scoreboardHash", k -> k.scoreboardHash ^= 0x1000L);
        assertFieldTriggersRedraw("subtitleHash", k -> k.subtitleHash ^= 0x10000L);
        assertFieldTriggersRedraw("statusEffectsHash", k -> k.statusEffectsHash ^= 0x100000L);
        assertFieldTriggersRedraw("overlayMessageActive", k -> k.overlayMessageActive = true);
        assertFieldTriggersRedraw("inWater", k -> k.inWater = true);
        assertFieldTriggersRedraw("gammaBits", k -> k.setGamma(0.5f));
        assertFieldTriggersRedraw("animatedSpritePresent", k -> k.animatedSpritePresent = true);
    }

    private static void testFloatCanonicalization() {
        MockHudGl gl = new MockHudGl();
        VesselHudCacheBridge bridge = new VesselHudCacheBridge();
        HudStateKey key = sampleKey();
        key.setHealth(0.0f);
        key.setXpProgress(Float.intBitsToFloat(0x7FC00001));
        AtomicInteger draws = new AtomicInteger();

        bridge.executeHud(key, gl, draws::incrementAndGet);
        key.setHealth(-0.0f);
        key.setXpProgress(Float.intBitsToFloat(0x7FC01234));
        check(bridge.executeHud(key, gl, draws::incrementAndGet) == Outcome.CACHE_HIT,
                "canonical -0.0f and quiet NaN do not cause spurious miss");
        checkEq(1, draws.get(), "1 draw after canonical float writes");
        bridge.destroy(gl);
    }

    // -----------------------------------------------------------------------
    // 3. Bypass reasons and hideGui
    // -----------------------------------------------------------------------

    private static void testBypassReasonsAndHideGui() {
        MockHudGl gl = new MockHudGl();
        VesselHudCacheBridge bridge = new VesselHudCacheBridge();
        AtomicInteger draws = new AtomicInteger();
        Runnable draw = draws::incrementAndGet;

        // hideGui skips completely, even when disabled or gl == null.
        HudStateKey hidden = sampleKey();
        hidden.hideGui = true;
        check(hidden.bypassReason() == BypassReason.HIDE_GUI, "key.bypassReason HIDE_GUI");
        check(BypassReason.HIDE_GUI.isBypass(), "HIDE_GUI isBypass");
        check(BypassReason.HIDE_GUI.shouldSkipHud(), "HIDE_GUI shouldSkipHud");
        check(!BypassReason.HIDE_GUI.shouldRenderDirectly(), "HIDE_GUI does not render directly");
        check(bridge.executeHud(hidden, gl, draw) == Outcome.SKIPPED_HIDDEN, "SKIPPED_HIDDEN");
        bridge.setEnabled(false);
        check(bridge.executeHud(hidden, null, draw) == Outcome.SKIPPED_HIDDEN, "SKIPPED_HIDDEN when disabled");
        bridge.setEnabled(true);
        checkEq(0, draws.get(), "hideGui never calls drawVanillaHud");
        checkEq(0, gl.compositeCalls, "hideGui never composites");
        checkEq(2L, bridge.skippedHidden(), "skippedHidden == 2");
        checkEq(2L, bridge.bypasses(), "bypasses == 2");

        // Warm cache once.
        HudStateKey base = sampleKey();
        check(bridge.executeHud(base, gl, draw) == Outcome.CACHE_MISS, "warm cache");
        checkEq(1, draws.get(), "1 draw to warm");

        // Bypass flags that draw directly.
        assertBypassFlag(bridge, gl, draw, BypassReason.SCREEN_OPEN, k -> k.screenOpen = true);
        assertBypassFlag(bridge, gl, draw, BypassReason.DEBUG_OVERLAY_OPEN, k -> k.debugOverlayOpen = true);
        assertBypassFlag(bridge, gl, draw, BypassReason.CHAT_OPEN, k -> k.chatOpen = true);
        assertBypassFlag(bridge, gl, draw, BypassReason.IN_PORTAL, k -> k.inPortal = true);
        assertBypassFlag(bridge, gl, draw, BypassReason.HIT_FLASH_ACTIVE, k -> k.hitFlashActive = true);

        // Disabled.
        bridge.setEnabled(false);
        check(bridge.bypassReason(base, gl) == BypassReason.DISABLED, "DISABLED");
        check(bridge.executeHud(base, gl, draw) == Outcome.BYPASSED, "disabled bypasses");
        bridge.setEnabled(true);

        // Null GL.
        check(bridge.bypassReason(base, null) == BypassReason.GL_UNAVAILABLE, "GL_UNAVAILABLE");
        check(bridge.executeHud(base, null, draw) == Outcome.BYPASSED, "null gl bypasses");

        // Invalid dimensions & max dim exceeded.
        assertBypassFlag(bridge, gl, draw, BypassReason.INVALID_DIMENSIONS, k -> k.width = 0);
        assertBypassFlag(bridge, gl, draw, BypassReason.INVALID_DIMENSIONS, k -> k.height = -1);
        assertBypassFlag(bridge, gl, draw, BypassReason.MAX_FBO_DIM_EXCEEDED, k -> k.width = 8193);
        assertBypassFlag(bridge, gl, draw, BypassReason.MAX_FBO_DIM_EXCEEDED, k -> k.height = 8193);

        // Custom lower maxFboDim.
        bridge.setMaxFboDim(1024);
        check(bridge.bypassReason(base, gl) == BypassReason.MAX_FBO_DIM_EXCEEDED, "custom maxFboDim exceeded");
        bridge.setMaxFboDim(VesselHudCacheBridge.MAX_FBO_DIM);

        // Returning to unchanged base key is still a cache hit (offscreen FBO was never clobbered).
        check(bridge.executeHud(base, gl, draw) == Outcome.CACHE_HIT, "cache retained after bypass frames");
        checkEq(12, draws.get(), "1 warm + 11 direct bypass draws");
        checkEq(2, gl.compositeCalls, "1 warm composite + 1 post-bypass hit composite");
        checkEq(13L, bridge.bypasses(), "2 hidden + 11 direct bypasses");

        bridge.destroy(gl);
    }

    private static void assertBypassFlag(
            VesselHudCacheBridge bridge, MockHudGl gl, Runnable draw, BypassReason expected, KeyMutator mutator) {
        HudStateKey k = sampleKey();
        mutator.mutate(k);
        check(bridge.bypassReason(k, gl) == expected, "bypassReason " + expected);
        check(expected.isBypass() && expected.shouldRenderDirectly() && !expected.shouldSkipHud(),
                "flags for " + expected);
        int compBefore = gl.compositeCalls;
        Outcome out = bridge.executeHud(k, gl, draw);
        check(out == Outcome.BYPASSED, "outcome BYPASSED for " + expected);
        checkEq(compBefore, gl.compositeCalls, "no composite during bypass " + expected);
    }

    // -----------------------------------------------------------------------
    // 4. Invalidation hooks
    // -----------------------------------------------------------------------

    private static void testInvalidationHooks() {
        MockHudGl gl = new MockHudGl();
        VesselHudCacheBridge bridge = new VesselHudCacheBridge();
        HudStateKey key = sampleKey();
        AtomicInteger draws = new AtomicInteger();

        bridge.executeHud(key, gl, draws::incrementAndGet);
        check(bridge.hasCachedFrame(), "hasCachedFrame after warm");

        bridge.invalidate();
        check(!bridge.hasCachedFrame() && bridge.isDirty(), "dirty after invalidate");
        check(bridge.executeHud(key, gl, draws::incrementAndGet) == Outcome.CACHE_MISS, "miss after invalidate");

        bridge.onResourceReload();
        check(bridge.executeHud(key, gl, draws::incrementAndGet) == Outcome.CACHE_MISS, "miss after reload");

        bridge.onWorldUnload();
        checkEq(1, gl.liveFbos.size(), "onWorldUnload() keeps GL handle for reuse");
        check(bridge.executeHud(key, gl, draws::incrementAndGet) == Outcome.CACHE_MISS, "miss after world unload");

        bridge.onWorldUnload(gl);
        checkEq(0, gl.liveFbos.size(), "onWorldUnload(gl) destroys GL handles");
        check(bridge.executeHud(key, gl, draws::incrementAndGet) == Outcome.CACHE_MISS, "miss after world unload(gl)");

        // Same-size onResize is a no-op.
        long invBefore = bridge.invalidations();
        bridge.onResize(key.width, key.height);
        checkEq(invBefore, bridge.invalidations(), "same-size onResize does not invalidate");
        check(bridge.executeHud(key, gl, draws::incrementAndGet) == Outcome.CACHE_HIT, "hit after same-size onResize");

        // Different-size onResize marks dirty once (not double-counted when executeHud resizes).
        bridge.onResize(1920, 1080);
        checkEq(invBefore + 1, bridge.invalidations(), "different-size onResize increments invalidations");
        key.setSize(1920, 1080);
        check(bridge.executeHud(key, gl, draws::incrementAndGet) == Outcome.CACHE_MISS, "miss after resize");
        checkEq(invBefore + 1, bridge.invalidations(), "not double-counted on executeHud resize");
        checkEq(6, draws.get(), "6 total draws");

        bridge.destroy(gl);
    }

    // -----------------------------------------------------------------------
    // 5. Max stale frames & animated sprite refresh
    // -----------------------------------------------------------------------

    private static void testMaxStaleAndAnimatedSpriteRefresh() {
        MockHudGl gl = new MockHudGl();
        VesselHudCacheBridge bridge = new VesselHudCacheBridge();
        HudStateKey key = sampleKey();
        AtomicInteger draws = new AtomicInteger();

        // Default maxStaleFrames == 0 -> strictly event-driven.
        checkEq(0, bridge.maxStaleFrames(), "default maxStaleFrames == 0");
        checkEq(10, bridge.animatedMaxStaleFrames(), "default animatedMaxStaleFrames == 10");
        for (int i = 0; i < 200; i++) {
            bridge.executeHud(key, gl, draws::incrementAndGet);
        }
        checkEq(1, draws.get(), "200 frames strictly event-driven -> 1 draw");

        // Animated sprite present -> default refresh after 10 consecutive cached frames.
        key.animatedSpritePresent = true;
        checkEq(10, bridge.effectiveMaxStaleFrames(true), "effectiveMaxStale 10");
        check(bridge.executeHud(key, gl, draws::incrementAndGet) == Outcome.CACHE_MISS, "flag toggle redraws");
        for (int i = 0; i < 10; i++) {
            check(bridge.executeHud(key, gl, draws::incrementAndGet) == Outcome.CACHE_HIT, "animated hit " + i);
        }
        checkEq(10, bridge.framesSinceRedraw(), "framesSinceRedraw == 10");
        check(bridge.shouldRedraw(key), "shouldRedraw true at 10 stale frames");
        check(bridge.executeHud(key, gl, draws::incrementAndGet) == Outcome.CACHE_MISS, "11th frame refreshes");
        checkEq(0, bridge.framesSinceRedraw(), "framesSinceRedraw reset to 0");

        // Explicit maxStaleFrames lower than animatedMaxStaleFrames wins.
        bridge.setMaxStaleFrames(3);
        checkEq(3, bridge.effectiveMaxStaleFrames(true), "min(3, 10) == 3");
        for (int i = 0; i < 3; i++) {
            check(bridge.executeHud(key, gl, draws::incrementAndGet) == Outcome.CACHE_HIT, "min stale hit " + i);
        }
        check(bridge.executeHud(key, gl, draws::incrementAndGet) == Outcome.CACHE_MISS, "4th frame refreshes");

        // Non-animated also respects explicit maxStaleFrames.
        key.animatedSpritePresent = false;
        check(bridge.executeHud(key, gl, draws::incrementAndGet) == Outcome.CACHE_MISS, "toggle off redraws");
        for (int i = 0; i < 3; i++) {
            check(bridge.executeHud(key, gl, draws::incrementAndGet) == Outcome.CACHE_HIT, "static stale hit " + i);
        }
        check(bridge.executeHud(key, gl, draws::incrementAndGet) == Outcome.CACHE_MISS, "static 4th frame refreshes");

        // Reject negative maxStaleFrames.
        assertThrows(IllegalArgumentException.class, () -> bridge.setMaxStaleFrames(-1), "negative maxStaleFrames");
        assertThrows(IllegalArgumentException.class, () -> bridge.setAnimatedMaxStaleFrames(-1), "negative animated");
        assertThrows(IllegalArgumentException.class, () -> bridge.setMaxFboDim(0), "maxFboDim 0");
        assertThrows(IllegalArgumentException.class, () -> bridge.setMaxFboDim(8193), "maxFboDim 8193");

        bridge.destroy(gl);
    }

    // -----------------------------------------------------------------------
    // 6. Resize recreate & dimension bounds (1x1..8192x8192)
    // -----------------------------------------------------------------------

    private static void testResizeAndDimensionBounds() {
        MockHudGl gl = new MockHudGl();
        VesselHudCacheBridge bridge = new VesselHudCacheBridge();
        HudStateKey key = sampleKey();
        AtomicInteger draws = new AtomicInteger();

        // Boundary 1x1.
        key.setSize(1, 1);
        check(bridge.executeHud(key, gl, draws::incrementAndGet) == Outcome.CACHE_MISS, "1x1 create");
        checkEq(1, bridge.target().width(), "target w=1");
        checkEq(1, bridge.target().height(), "target h=1");
        checkEq(0L, bridge.resizes(), "initial create is not resize");

        // Boundary 8192x8192.
        key.setSize(8192, 8192);
        check(bridge.executeHud(key, gl, draws::incrementAndGet) == Outcome.CACHE_MISS, "8192x8192 resize");
        checkEq(1L, bridge.resizes(), "resizes == 1");
        checkEq(1, gl.liveFbos.size(), "only 1 live FBO after resize");
        checkEq(1, gl.liveTextures.size(), "only 1 live texture after resize");

        // Repeated resizes never leak.
        int[][] sizes = { { 1280, 720 }, { 1920, 1080 }, { 2560, 1440 }, { 640, 480 } };
        for (int[] sz : sizes) {
            key.setSize(sz[0], sz[1]);
            check(bridge.executeHud(key, gl, draws::incrementAndGet) == Outcome.CACHE_MISS,
                    "resize to " + sz[0] + "x" + sz[1]);
            checkEq(1, gl.liveFbos.size(), "1 live FBO");
            checkEq(1, gl.liveTextures.size(), "1 live tex");
        }
        checkEq(5L, bridge.resizes(), "5 total resizes");
        checkEq(6L, bridge.stats().creates, "6 total creates");

        // Direct HudTarget validation rejects <= 0 and > 8192.
        HudTarget t = new HudTarget();
        assertThrows(IllegalArgumentException.class, () -> t.ensureSize(gl, 0, 100, 8192, null), "0x100");
        assertThrows(IllegalArgumentException.class, () -> t.ensureSize(gl, 100, 0, 8192, null), "100x0");
        assertThrows(IllegalArgumentException.class, () -> t.ensureSize(gl, -10, 100, 8192, null), "-10x100");
        assertThrows(IllegalArgumentException.class, () -> t.ensureSize(gl, 8193, 100, 8192, null), "8193x100");
        assertThrows(IllegalArgumentException.class, () -> t.ensureSize(gl, 100, 8193, 8192, null), "100x8193");

        bridge.destroy(gl);
        checkEq(0, gl.liveFbos.size(), "0 live FBOs");
        checkEq(0, gl.liveTextures.size(), "0 live textures");
    }

    // -----------------------------------------------------------------------
    // 7. Partial-allocation failure cleanup
    // -----------------------------------------------------------------------

    private static void testPartialAllocationFailureCleanup() {
        HostDiagRing diag = new HostDiagRing();

        // A: genTexture returns 0 -> bypasses cleanly, 0 leaks.
        {
            MockHudGl gl = new MockHudGl();
            gl.failGenTexture = true;
            gl.drawFbo = 5;
            gl.readFbo = 9;
            VesselHudCacheBridge bridge = new VesselHudCacheBridge(diag);
            AtomicInteger draws = new AtomicInteger();
            check(bridge.executeHud(sampleKey(), gl, draws::incrementAndGet) == Outcome.BYPASSED, "genTex 0 bypass");
            checkEq(1, draws.get(), "drew directly on genTex 0");
            checkEq(0, gl.liveFbos.size(), "0 live FBOs");
            checkEq(0, gl.liveTextures.size(), "0 live textures");
            checkEq(5, gl.drawFbo, "drawFbo restored");
            checkEq(9, gl.readFbo, "readFbo restored");
        }

        // B: genFramebuffer returns 0 -> texture deleted, 0 leaks.
        {
            MockHudGl gl = new MockHudGl();
            gl.failGenFramebuffer = true;
            gl.drawFbo = 5;
            gl.readFbo = 9;
            VesselHudCacheBridge bridge = new VesselHudCacheBridge(diag);
            AtomicInteger draws = new AtomicInteger();
            check(bridge.executeHud(sampleKey(), gl, draws::incrementAndGet) == Outcome.BYPASSED, "genFbo 0 bypass");
            checkEq(1, draws.get(), "drew directly on genFbo 0");
            checkEq(0, gl.liveFbos.size(), "0 live FBOs");
            checkEq(0, gl.liveTextures.size(), "texture cleaned up");
            checkEq(5, gl.drawFbo, "drawFbo restored");
            checkEq(9, gl.readFbo, "readFbo restored");
        }

        // C: incomplete FBO -> both FBO and texture deleted, 0 leaks.
        {
            MockHudGl gl = new MockHudGl();
            gl.fboStatus = 0x8CD6;
            gl.drawFbo = 3;
            gl.readFbo = 11;
            VesselHudCacheBridge bridge = new VesselHudCacheBridge(diag);
            AtomicInteger draws = new AtomicInteger();
            check(bridge.executeHud(sampleKey(), gl, draws::incrementAndGet) == Outcome.BYPASSED, "incomplete FBO bypass");
            checkEq(1, draws.get(), "drew directly on incomplete FBO");
            checkEq(0, gl.liveFbos.size(), "FBO cleaned up");
            checkEq(0, gl.liveTextures.size(), "texture cleaned up");
            checkEq(3, gl.drawFbo, "drawFbo restored");
            checkEq(11, gl.readFbo, "readFbo restored");
        }

        // D: texImage2D throws -> texture deleted, bindings restored, exception propagated.
        {
            MockHudGl gl = new MockHudGl();
            gl.throwOnTexImage2D = true;
            gl.drawFbo = 4;
            gl.readFbo = 8;
            gl.activeTexture = VesselHudCacheBridge.GL_TEXTURE0 + 2;
            gl.boundTex2DUnit0 = 77;
            VesselHudCacheBridge bridge = new VesselHudCacheBridge(diag);
            assertThrows(IllegalStateException.class,
                    () -> bridge.executeHud(sampleKey(), gl, () -> {}),
                    "texImage2D throws");
            checkEq(0, gl.liveTextures.size(), "texture cleaned up after texImage2D throw");
            checkEq(0, gl.liveFbos.size(), "0 FBOs");
            checkEq(4, gl.drawFbo, "drawFbo restored");
            checkEq(8, gl.readFbo, "readFbo restored");
            checkEq(VesselHudCacheBridge.GL_TEXTURE0 + 2, gl.activeTexture, "activeTexture restored");
            checkEq(77, gl.boundTex2DUnit0, "unit 0 texture restored");
        }

        // E: framebufferTexture2D throws -> both FBO and texture deleted.
        {
            MockHudGl gl = new MockHudGl();
            gl.throwOnFramebufferTexture2D = true;
            VesselHudCacheBridge bridge = new VesselHudCacheBridge(diag);
            assertThrows(IllegalStateException.class,
                    () -> bridge.executeHud(sampleKey(), gl, () -> {}),
                    "fbTex2D throws");
            checkEq(0, gl.liveTextures.size(), "texture cleaned up after fbTex2D throw");
            checkEq(0, gl.liveFbos.size(), "FBO cleaned up after fbTex2D throw");
        }
    }

    // -----------------------------------------------------------------------
    // 8. drawVanillaHud throw restores distinct draw+read FBOs and state
    // -----------------------------------------------------------------------

    private static void testDrawThrowRestoresDistinctFbosAndState() {
        MockHudGl gl = new MockHudGl();
        gl.drawFbo = 7;
        gl.readFbo = 13;
        gl.viewport[0] = 10;
        gl.viewport[1] = 20;
        gl.viewport[2] = 1280;
        gl.viewport[3] = 720;
        gl.clearColor[0] = 0.1f;
        gl.clearColor[1] = 0.2f;
        gl.clearColor[2] = 0.3f;
        gl.clearColor[3] = 1.0f;
        gl.blendEnabled = false;
        gl.srcRgb = VesselHudCacheBridge.GL_SRC_ALPHA;
        gl.dstRgb = VesselHudCacheBridge.GL_ONE_MINUS_SRC_ALPHA;
        gl.srcAlpha = VesselHudCacheBridge.GL_ONE;
        gl.dstAlpha = VesselHudCacheBridge.GL_ZERO;

        VesselHudCacheBridge bridge = new VesselHudCacheBridge();
        HudStateKey key = sampleKey();

        // Warm first so we verify an existing cache is ALSO invalidated on subsequent throw!
        AtomicInteger draws = new AtomicInteger();
        check(bridge.executeHud(key, gl, draws::incrementAndGet) == Outcome.CACHE_MISS, "initial warm");
        check(bridge.hasCachedFrame(), "cached after warm");

        // Mutate key so next frame triggers draw, then throw inside draw after clobbering GL state.
        key.foodLevel = 12;
        RuntimeException thrown = assertThrows(RuntimeException.class, () -> bridge.executeHud(key, gl, () -> {
            gl.bindFramebuffer(VesselHudCacheBridge.GL_DRAW_FRAMEBUFFER, 99);
            gl.bindFramebuffer(VesselHudCacheBridge.GL_READ_FRAMEBUFFER, 88);
            gl.viewport(1, 2, 3, 4);
            gl.clearColor(0.9f, 0.8f, 0.7f, 0.6f);
            gl.enable(VesselHudCacheBridge.GL_BLEND);
            gl.blendFuncSeparate(VesselHudCacheBridge.GL_ONE, VesselHudCacheBridge.GL_ONE,
                    VesselHudCacheBridge.GL_ONE, VesselHudCacheBridge.GL_ONE);
            throw new RuntimeException("boom");
        }), "drawVanillaHud throw propagates");
        check("boom".equals(thrown.getMessage()), "exact exception message");

        // All GL state restored accurately, including distinct draw & read FBOs!
        checkEq(7, gl.drawFbo, "drawFbo restored to 7");
        checkEq(13, gl.readFbo, "readFbo restored to 13");
        checkEq(10, gl.viewport[0], "vpX restored");
        checkEq(20, gl.viewport[1], "vpY restored");
        checkEq(1280, gl.viewport[2], "vpW restored");
        checkEq(720, gl.viewport[3], "vpH restored");
        checkEq(0.1f, gl.clearColor[0], "ccR restored");
        checkEq(0.2f, gl.clearColor[1], "ccG restored");
        checkEq(0.3f, gl.clearColor[2], "ccB restored");
        checkEq(1.0f, gl.clearColor[3], "ccA restored");
        check(!gl.blendEnabled, "blend restored to disabled");
        checkEq(VesselHudCacheBridge.GL_SRC_ALPHA, gl.srcRgb, "srcRgb restored");
        checkEq(VesselHudCacheBridge.GL_ONE_MINUS_SRC_ALPHA, gl.dstRgb, "dstRgb restored");
        checkEq(VesselHudCacheBridge.GL_ONE, gl.srcAlpha, "srcAlpha restored");
        checkEq(VesselHudCacheBridge.GL_ZERO, gl.dstAlpha, "dstAlpha restored");

        // Cache must be invalidated (not even hitting the old key or new key), and no extra composite.
        check(!bridge.hasCachedFrame(), "cache invalidated on throw");
        check(bridge.isDirty(), "dirty on throw");
        checkEq(1, gl.compositeCalls, "no composite after throw");

        // Retrying with the same key succeeds cleanly.
        check(bridge.executeHud(key, gl, draws::incrementAndGet) == Outcome.CACHE_MISS, "retry succeeds");
        check(bridge.hasCachedFrame(), "cache valid after retry");
        check(bridge.executeHud(key, gl, draws::incrementAndGet) == Outcome.CACHE_HIT, "next frame hits");
        checkEq(2, draws.get(), "2 successful draws");
        checkEq(7, gl.drawFbo, "drawFbo still 7");
        checkEq(13, gl.readFbo, "readFbo still 13");

        bridge.destroy(gl);
    }

    private static void testRestoreFailureSuppressedBehindPrimary() {
        HostDiagRing diag = new HostDiagRing();
        MockHudGl gl = new MockHudGl();
        gl.drawFbo = 7;
        gl.readFbo = 13;
        VesselHudCacheBridge bridge = new VesselHudCacheBridge(diag);

        RuntimeException primary = assertThrows(RuntimeException.class, () -> bridge.executeHud(sampleKey(), gl, () -> {
            gl.throwOnRestoreReadFbo = true;
            throw new RuntimeException("primary-boom");
        }), "primary exception preserved");
        check("primary-boom".equals(primary.getMessage()), "primary message");
        check(primary.getSuppressed().length == 1, "restore failure attached as suppressed");
        checkEq(7, gl.drawFbo, "drawFbo still restored even when readFbo restore threw");

        gl.throwOnRestoreReadFbo = false;
        bridge.destroy(gl);
    }

    // -----------------------------------------------------------------------
    // 9. destroy() idempotency & 0 leaked handles
    // -----------------------------------------------------------------------

    private static void testDestroyIdempotentAndZeroLeaks() {
        HostDiagRing diag = new HostDiagRing();
        MockHudGl gl = new MockHudGl();
        VesselHudCacheBridge bridge = new VesselHudCacheBridge(diag);

        bridge.executeHud(sampleKey(), gl, () -> {});
        checkEq(1, gl.liveFbos.size(), "1 FBO before destroy");
        checkEq(1, gl.liveTextures.size(), "1 tex before destroy");

        bridge.destroy(gl);
        checkEq(0, gl.liveFbos.size(), "0 FBOs after destroy");
        checkEq(0, gl.liveTextures.size(), "0 tex after destroy");
        check(!bridge.target().isValid(), "target invalid");
        checkEq(0, bridge.target().framebuffer(), "fbo handle cleared");
        checkEq(0, bridge.target().colorTexture(), "tex handle cleared");
        checkEq(1, gl.releaseCalls, "releaseResources called once");

        int deletesBefore = gl.deleteFboCalls + gl.deleteTexCalls;
        bridge.destroy(gl);
        checkEq(deletesBefore, gl.deleteFboCalls + gl.deleteTexCalls, "second destroy does zero deletes");

        // Can re-allocate cleanly after destroy.
        check(bridge.executeHud(sampleKey(), gl, () -> {}) == Outcome.CACHE_MISS, "re-allocate after destroy");
        checkEq(1, gl.liveFbos.size(), "1 FBO re-allocated");

        // destroy(null) logs warning and clears handles without throwing.
        long diagBefore = diag.totalRecorded();
        bridge.destroy(null);
        check(!bridge.target().isValid(), "target cleared on destroy(null)");
        check(diag.totalRecorded() > diagBefore, "destroy(null) logged diagnostic");
    }

    // -----------------------------------------------------------------------
    // 10. Blend modes & composite state restore
    // -----------------------------------------------------------------------

    private static void testBlendModesAndCompositeStateRestore() {
        MockHudGl gl = new MockHudGl();
        gl.blendEnabled = true;
        gl.srcRgb = VesselHudCacheBridge.GL_ZERO;
        gl.dstRgb = VesselHudCacheBridge.GL_ONE;
        gl.srcAlpha = VesselHudCacheBridge.GL_ZERO;
        gl.dstAlpha = VesselHudCacheBridge.GL_ONE;

        VesselHudCacheBridge bridge = new VesselHudCacheBridge();
        HudStateKey key = sampleKey();

        // Default PREMULTIPLIED_ALPHA.
        check(bridge.blendMode() == BlendMode.PREMULTIPLIED_ALPHA, "default PREMULTIPLIED_ALPHA");
        bridge.executeHud(key, gl, () -> {});
        checkEq(VesselHudCacheBridge.GL_ONE, gl.lastCompositeSrc, "premul src");
        checkEq(VesselHudCacheBridge.GL_ONE_MINUS_SRC_ALPHA, gl.lastCompositeDst, "premul dst");
        check(gl.lastCompositeBlendEnabled, "blend enabled during composite");

        // Previous blend state restored after composite.
        check(gl.blendEnabled, "blend restored enabled");
        checkEq(VesselHudCacheBridge.GL_ZERO, gl.srcRgb, "srcRgb restored");
        checkEq(VesselHudCacheBridge.GL_ONE, gl.dstRgb, "dstRgb restored");

        // Switch to STRAIGHT_ALPHA.
        bridge.setBlendMode(BlendMode.STRAIGHT_ALPHA);
        check(bridge.executeHud(key, gl, () -> {}) == Outcome.CACHE_HIT, "blend mode change keeps cached FBO");
        checkEq(VesselHudCacheBridge.GL_SRC_ALPHA, gl.lastCompositeSrc, "straight src");
        checkEq(VesselHudCacheBridge.GL_ONE_MINUS_SRC_ALPHA, gl.lastCompositeDst, "straight dst");

        assertThrows(NullPointerException.class, () -> bridge.setBlendMode(null), "null blendMode rejected");
        bridge.destroy(gl);
    }

    private static void initFakeGlIndexedSlots(int count) {
        FakeGlState.maxDrawBuffers = count;
        FakeGlState.slotBlend = new boolean[count];
        FakeGlState.slotSrcRgb = new int[count];
        FakeGlState.slotDstRgb = new int[count];
        FakeGlState.slotSrcAlpha = new int[count];
        FakeGlState.slotDstAlpha = new int[count];
        for (int i = 0; i < count; i++) {
            FakeGlState.slotSrcRgb[i] = VesselHudCacheBridge.GL_ONE;
            FakeGlState.slotDstRgb[i] = VesselHudCacheBridge.GL_ZERO;
            FakeGlState.slotSrcAlpha[i] = VesselHudCacheBridge.GL_ONE;
            FakeGlState.slotDstAlpha[i] = VesselHudCacheBridge.GL_ZERO;
        }
        FakeGlState.slotBlend[0] = false;
        FakeGlState.blendEnabled = false;
        FakeGlState.slotBlend[1] = true;
        FakeGlState.slotSrcRgb[0] = VesselHudCacheBridge.GL_ZERO;
        FakeGlState.slotDstRgb[0] = VesselHudCacheBridge.GL_ONE;
        FakeGlState.slotSrcAlpha[0] = VesselHudCacheBridge.GL_ZERO;
        FakeGlState.slotDstAlpha[0] = VesselHudCacheBridge.GL_ONE;
        FakeGlState.srcRgb = VesselHudCacheBridge.GL_ZERO;
        FakeGlState.dstRgb = VesselHudCacheBridge.GL_ONE;
        FakeGlState.srcAlpha = VesselHudCacheBridge.GL_ZERO;
        FakeGlState.dstAlpha = VesselHudCacheBridge.GL_ONE;
        FakeGlState.slotSrcRgb[1] = VesselHudCacheBridge.GL_SRC_ALPHA;
        FakeGlState.slotDstRgb[1] = VesselHudCacheBridge.GL_ONE;
        FakeGlState.slotSrcAlpha[1] = VesselHudCacheBridge.GL_ONE;
        FakeGlState.slotDstAlpha[1] = VesselHudCacheBridge.GL_ZERO;
    }

    private static void testIndexedBlendSaveRestoreAcrossHitMissAndDirectComposite() {
        // 1. Scalar-only MockHudGl never queries GL_MAX_DRAW_BUFFERS.
        final MockHudGl scalarGl = new MockHudGl();
        VesselHudCacheBridge scalarBridge = new VesselHudCacheBridge();
        HudStateKey key = sampleKey();
        check(scalarBridge.executeHud(key, scalarGl, () -> {}) == Outcome.CACHE_MISS, "scalar miss");
        checkEq(0, scalarGl.maxDrawBuffersQueries, "scalar path skips GL_MAX_DRAW_BUFFERS");
        scalarBridge.destroy(scalarGl);

        // 2. Indexed MockHudGl: cache miss (with global + per-slot mutation in drawVanillaHud) and cache hit
        //    both preserve independent per-slot blend enables and factors (slot 0 off, slot 1 on, etc.).
        final MockHudGl gl = new MockHudGl();
        gl.indexedEnableSupported = true;
        gl.indexedBlendFuncSupported = true;
        gl.initIndexedBlendSlots(4);
        gl.setSlotBlend(0, false, VesselHudCacheBridge.GL_ZERO, VesselHudCacheBridge.GL_ONE,
                VesselHudCacheBridge.GL_ZERO, VesselHudCacheBridge.GL_ONE);
        gl.setSlotBlend(1, true, VesselHudCacheBridge.GL_SRC_ALPHA, VesselHudCacheBridge.GL_ONE,
                VesselHudCacheBridge.GL_ONE, VesselHudCacheBridge.GL_ZERO);
        gl.setSlotBlend(2, false, VesselHudCacheBridge.GL_ONE, VesselHudCacheBridge.GL_ONE,
                VesselHudCacheBridge.GL_SRC_ALPHA, VesselHudCacheBridge.GL_ONE_MINUS_SRC_ALPHA);
        gl.setSlotBlend(3, true, VesselHudCacheBridge.GL_ONE_MINUS_SRC_ALPHA, VesselHudCacheBridge.GL_SRC_ALPHA,
                VesselHudCacheBridge.GL_ZERO, VesselHudCacheBridge.GL_ONE);

        VesselHudCacheBridge bridge = new VesselHudCacheBridge();
        check(bridge.executeHud(key, gl, new Runnable() {
            @Override
            public void run() {
                gl.enable(VesselHudCacheBridge.GL_BLEND);
                gl.blendFuncSeparate(VesselHudCacheBridge.GL_ONE, VesselHudCacheBridge.GL_ONE,
                        VesselHudCacheBridge.GL_ONE, VesselHudCacheBridge.GL_ONE);
                gl.disablei(VesselHudCacheBridge.GL_BLEND, 1);
            }
        }) == Outcome.CACHE_MISS, "indexed cache miss");
        check(!gl.slotBlendEnabled[0], "miss: slot 0 restored off");
        check(gl.slotBlendEnabled[1], "miss: slot 1 restored on");
        check(!gl.slotBlendEnabled[2], "miss: slot 2 restored off");
        check(gl.slotBlendEnabled[3], "miss: slot 3 restored on");
        checkEq(VesselHudCacheBridge.GL_ZERO, gl.slotSrcRgb[0], "miss: slot 0 srcRgb restored");
        checkEq(VesselHudCacheBridge.GL_SRC_ALPHA, gl.slotSrcRgb[1], "miss: slot 1 srcRgb restored");
        checkEq(VesselHudCacheBridge.GL_ONE, gl.slotDstRgb[1], "miss: slot 1 dstRgb restored");
        checkEq(VesselHudCacheBridge.GL_ONE, gl.slotSrcAlpha[1], "miss: slot 1 srcAlpha restored");
        checkEq(VesselHudCacheBridge.GL_ZERO, gl.slotDstAlpha[1], "miss: slot 1 dstAlpha restored");
        checkEq(VesselHudCacheBridge.GL_ONE_MINUS_SRC_ALPHA, gl.slotSrcRgb[3], "miss: slot 3 srcRgb restored");

        int disablesBeforeHit = gl.globalBlendDisableCalls;
        check(bridge.executeHud(key, gl, () -> {}) == Outcome.CACHE_HIT, "indexed cache hit");
        checkEq(disablesBeforeHit, gl.globalBlendDisableCalls, "hit: restore does not call global glDisable(GL_BLEND)");
        check(!gl.slotBlendEnabled[0], "hit: slot 0 restored off");
        check(gl.slotBlendEnabled[1], "hit: slot 1 restored on");
        check(!gl.slotBlendEnabled[2], "hit: slot 2 restored off");
        check(gl.slotBlendEnabled[3], "hit: slot 3 restored on");
        checkEq(VesselHudCacheBridge.GL_SRC_ALPHA, gl.slotSrcRgb[1], "hit: slot 1 srcRgb restored");
        checkEq(VesselHudCacheBridge.GL_ONE_MINUS_SRC_ALPHA, gl.slotSrcRgb[3], "hit: slot 3 srcRgb restored");

        // 3. Indexed enable only (GL 3.x without GL 4.0 / ARB_draw_buffers_blend): per-slot enables restored,
        //    scalar factors restored without calling blendFuncSeparatei.
        gl.indexedBlendFuncSupported = false;
        gl.srcRgb = VesselHudCacheBridge.GL_ZERO;
        gl.dstRgb = VesselHudCacheBridge.GL_ONE;
        gl.srcAlpha = VesselHudCacheBridge.GL_ONE;
        gl.dstAlpha = VesselHudCacheBridge.GL_ZERO;
        check(bridge.executeHud(key, gl, () -> {}) == Outcome.CACHE_HIT, "enable-only hit");
        check(!gl.slotBlendEnabled[0], "enable-only: slot 0 off");
        check(gl.slotBlendEnabled[1], "enable-only: slot 1 on");
        checkEq(VesselHudCacheBridge.GL_ZERO, gl.srcRgb, "enable-only: scalar srcRgb restored");
        checkEq(VesselHudCacheBridge.GL_ONE, gl.dstRgb, "enable-only: scalar dstRgb restored");

        // 4. Cap > 64 draw buffers: slots 0..63 restored, slots >= 64 never touched by global writes.
        gl.indexedBlendFuncSupported = true;
        gl.initIndexedBlendSlots(70);
        gl.setSlotBlend(0, false, VesselHudCacheBridge.GL_ZERO, VesselHudCacheBridge.GL_ONE,
                VesselHudCacheBridge.GL_ZERO, VesselHudCacheBridge.GL_ONE);
        gl.setSlotBlend(1, true, VesselHudCacheBridge.GL_SRC_ALPHA, VesselHudCacheBridge.GL_ONE,
                VesselHudCacheBridge.GL_ONE, VesselHudCacheBridge.GL_ZERO);
        gl.setSlotBlend(65, true, VesselHudCacheBridge.GL_SRC_ALPHA, VesselHudCacheBridge.GL_ONE,
                VesselHudCacheBridge.GL_ZERO, VesselHudCacheBridge.GL_ONE);
        Arrays.fill(gl.slotTouched, false);
        int globalEnBefore = gl.globalBlendEnableCalls;
        int globalFuncBefore = gl.globalBlendFuncCalls;
        check(bridge.executeHud(key, gl, () -> {}) == Outcome.CACHE_HIT, "over-cap hit");
        checkEq(globalEnBefore, gl.globalBlendEnableCalls, "over-cap: skips global glEnable(GL_BLEND)");
        checkEq(globalFuncBefore, gl.globalBlendFuncCalls, "over-cap: skips global glBlendFuncSeparate");
        check(!gl.slotBlendEnabled[0] && gl.slotBlendEnabled[1], "over-cap: slots 0..1 restored");
        check(!gl.slotTouched[65] && gl.slotBlendEnabled[65], "over-cap: slot 65 never touched");

        // 5. Single-slot restore failure still restores all remaining slots.
        gl.initIndexedBlendSlots(4);
        gl.setSlotBlend(0, false, VesselHudCacheBridge.GL_ZERO, VesselHudCacheBridge.GL_ONE,
                VesselHudCacheBridge.GL_ZERO, VesselHudCacheBridge.GL_ONE);
        gl.setSlotBlend(1, true, VesselHudCacheBridge.GL_SRC_ALPHA, VesselHudCacheBridge.GL_ONE,
                VesselHudCacheBridge.GL_ONE, VesselHudCacheBridge.GL_ZERO);
        gl.setSlotBlend(2, true, VesselHudCacheBridge.GL_ONE, VesselHudCacheBridge.GL_ONE,
                VesselHudCacheBridge.GL_ONE, VesselHudCacheBridge.GL_ONE);
        gl.setSlotBlend(3, false, VesselHudCacheBridge.GL_ONE_MINUS_SRC_ALPHA, VesselHudCacheBridge.GL_ZERO,
                VesselHudCacheBridge.GL_ZERO, VesselHudCacheBridge.GL_ONE);
        gl.failOnBlendRestore = true;
        gl.throwOnBlendFuncSeparateiSlot = 1;
        gl.throwOnEnableiSlot = 2;
        RuntimeException caught = null;
        try {
            bridge.executeHud(key, gl, () -> {});
        } catch (RuntimeException e) {
            caught = e;
        } finally {
            gl.failOnBlendRestore = false;
            gl.throwOnBlendFuncSeparateiSlot = -1;
            gl.throwOnEnableiSlot = -1;
        }
        check(caught != null, "slot restore failure propagated");
        checkEq(1, caught != null ? caught.getSuppressed().length : 0, "second slot failure attached as suppressed");
        check(!gl.slotBlendEnabled[0] && gl.slotBlendEnabled[1] && !gl.slotBlendEnabled[3],
                "remaining enable slots restored despite slot 2 throw");
        checkEq(VesselHudCacheBridge.GL_ZERO, gl.slotSrcRgb[0], "slot 0 func restored despite slot 1 throw");
        checkEq(VesselHudCacheBridge.GL_ONE_MINUS_SRC_ALPHA, gl.slotSrcRgb[3], "slot 3 func restored despite slot 1 throw");
        bridge.destroy(gl);

        // 6. Lwjgl3HudGl: direct blitOrCompositeQuad preserves indexed blend with GL40 and ARB_draw_buffers_blend,
        //    and reports false when no GL context is current or only OpenGL30 is present.
        FakeGlState.reset();
        FakeGlState.openGl40 = true;
        initFakeGlIndexedSlots(3);
        HostDiagRing diag = new HostDiagRing();
        Lwjgl3HudGl gl3 = Lwjgl3HudGl.bindFromClasses(
                FakeLwjgl3.class, FakeLwjgl3.class, FakeLwjgl3.class, FakeLwjgl3.class,
                FakeLwjgl3Gl30Indexed.class, FakeLwjgl3.class, null,
                FakeGl40.class, FakeArbDrawBuffersBlend.class, FakeExtDrawBuffers2.class,
                FakeLwjgl3Gl.class, diag);
        check(gl3 != null && gl3.supportsIndexedEnable() && gl3.supportsIndexedBlendFunc(),
                "L3 GL40 indexed enable + blendFunc supported");
        gl3.blitOrCompositeQuad(7, 640, 360, VesselHudCacheBridge.GL_ONE, VesselHudCacheBridge.GL_ONE_MINUS_SRC_ALPHA);
        check(!FakeGlState.slotBlend[0] && FakeGlState.slotBlend[1], "L3 direct composite restored slot enables");
        checkEq(VesselHudCacheBridge.GL_SRC_ALPHA, FakeGlState.slotSrcRgb[1], "L3 direct composite restored slot 1 srcRgb");
        checkEq(VesselHudCacheBridge.GL_ZERO, FakeGlState.slotSrcRgb[0], "L3 direct composite restored slot 0 srcRgb");
        check(FakeGlState.coreBlendFuncSepiCalls >= 3, "L3 dispatched core glBlendFuncSeparatei");

        // Full executeHud cache miss + cache hit via Lwjgl3HudGl also preserves independent slot settings.
        VesselHudCacheBridge bridge3 = new VesselHudCacheBridge();
        initFakeGlIndexedSlots(3);
        check(bridge3.executeHud(key, gl3, new Runnable() {
            @Override
            public void run() {
                FakeLwjgl3.glEnable(VesselHudCacheBridge.GL_BLEND);
            }
        }) == Outcome.CACHE_MISS, "L3 executeHud miss");
        check(!FakeGlState.slotBlend[0] && FakeGlState.slotBlend[1], "L3 executeHud miss restored slot enables");
        checkEq(VesselHudCacheBridge.GL_SRC_ALPHA, FakeGlState.slotSrcRgb[1], "L3 executeHud miss restored slot 1 srcRgb");
        check(bridge3.executeHud(key, gl3, () -> {}) == Outcome.CACHE_HIT, "L3 executeHud hit");
        check(!FakeGlState.slotBlend[0] && FakeGlState.slotBlend[1], "L3 executeHud hit restored slot enables");
        checkEq(VesselHudCacheBridge.GL_SRC_ALPHA, FakeGlState.slotSrcRgb[1], "L3 executeHud hit restored slot 1 srcRgb");
        bridge3.destroy(gl3);

        FakeGlState.openGl40 = false;
        FakeGlState.arbDrawBuffersBlend = true;
        initFakeGlIndexedSlots(3);
        gl3.blitOrCompositeQuad(7, 640, 360, VesselHudCacheBridge.GL_SRC_ALPHA, VesselHudCacheBridge.GL_ONE_MINUS_SRC_ALPHA);
        check(!FakeGlState.slotBlend[0] && FakeGlState.slotBlend[1], "L3 ARB restored slot enables");
        checkEq(VesselHudCacheBridge.GL_SRC_ALPHA, FakeGlState.slotSrcRgb[1], "L3 ARB restored slot 1 srcRgb");
        check(FakeGlState.arbBlendFuncSepiCalls >= 3, "L3 dispatched glBlendFuncSeparateiARB");

        FakeGlState.arbDrawBuffersBlend = false;
        check(gl3.supportsIndexedEnable() && !gl3.supportsIndexedBlendFunc(),
                "L3 GL30-only supports indexed enable but not indexed blendFunc");
        FakeGlState.noContext = true;
        check(!gl3.supportsIndexedEnable() && !gl3.supportsIndexedBlendFunc(),
                "L3 reports no indexed support without current context");
        FakeGlState.noContext = false;
        gl3.releaseResources();

        // 7. Lwjgl2HudGl: core GL30.glGetInteger(int, int) + GL40, and EXTDrawBuffers2 + ARB_draw_buffers_blend.
        FakeGlState.reset();
        FakeGlState.openGl40 = true;
        initFakeGlIndexedSlots(3);
        Lwjgl2HudGl gl2 = Lwjgl2HudGl.bindFromClasses(
                FakeLwjgl2.class, FakeLwjgl2.class, FakeLwjgl2.class, FakeLwjgl2.class,
                FakeLwjgl2Gl30Indexed.class, null, FakeLwjgl2Ext.class,
                FakeGl40.class, FakeArbDrawBuffersBlend.class, FakeExtDrawBuffers2.class,
                FakeLwjgl2Context.class, diag);
        check(gl2 != null && gl2.supportsIndexedEnable() && gl2.supportsIndexedBlendFunc(),
                "L2 core GL30+GL40 indexed supported");
        gl2.blitOrCompositeQuad(9, 640, 360, VesselHudCacheBridge.GL_ONE, VesselHudCacheBridge.GL_ONE_MINUS_SRC_ALPHA);
        check(!FakeGlState.slotBlend[0] && FakeGlState.slotBlend[1], "L2 core restored slot enables");
        checkEq(VesselHudCacheBridge.GL_SRC_ALPHA, FakeGlState.slotSrcRgb[1], "L2 core restored slot 1 srcRgb");
        check(FakeGlState.lwjgl2CoreGetIntIndexedCalls >= 12, "L2 core used GL30.glGetInteger(int, int)");

        FakeGlState.openGl30 = false;
        FakeGlState.openGl40 = false;
        FakeGlState.extDrawBuffers2 = true;
        FakeGlState.arbDrawBuffersBlend = true;
        initFakeGlIndexedSlots(3);
        gl2.blitOrCompositeQuad(9, 640, 360, VesselHudCacheBridge.GL_ONE, VesselHudCacheBridge.GL_ONE_MINUS_SRC_ALPHA);
        check(!FakeGlState.slotBlend[0] && FakeGlState.slotBlend[1], "L2 EXT restored slot enables");
        checkEq(VesselHudCacheBridge.GL_SRC_ALPHA, FakeGlState.slotSrcRgb[1], "L2 EXT restored slot 1 srcRgb");
        check(FakeGlState.extIndexedEnableCalls >= 6, "L2 EXT used EXTDrawBuffers2 enable/query");
        check(FakeGlState.extIndexedGetIntCalls >= 12, "L2 EXT used glGetIntegerIndexedEXT");
        check(FakeGlState.arbBlendFuncSepiCalls >= 3, "L2 EXT used glBlendFuncSeparateiARB");
        gl2.releaseResources();

        // 8. A failed indexed blend query (isEnabledi or getIntegeri) during capture must leave
        //    the caller's active texture unit (unit 3) untouched across cache hit and both direct
        //    LWJGL 3 and LWJGL 2 composite paths.
        final int unit3 = VesselHudCacheBridge.GL_TEXTURE0 + 3;
        MockHudGl leakGl = new MockHudGl();
        leakGl.indexedEnableSupported = true;
        leakGl.indexedBlendFuncSupported = true;
        leakGl.initIndexedBlendSlots(2);
        VesselHudCacheBridge leakBridge = new VesselHudCacheBridge();
        check(leakBridge.executeHud(key, leakGl, () -> {}) == Outcome.CACHE_MISS, "texLeak: warm cache");
        for (int mode = 0; mode < 2; mode++) {
            leakGl.activeTexture = unit3;
            leakGl.throwOnIsEnabledi = (mode == 0);
            leakGl.throwOnGetIntegeri = (mode == 1);
            boolean threw = false;
            try {
                leakBridge.executeHud(key, leakGl, () -> {});
            } catch (RuntimeException expected) {
                threw = true;
            } finally {
                leakGl.throwOnIsEnabledi = false;
                leakGl.throwOnGetIntegeri = false;
            }
            check(threw, "texLeak: cache hit query failure threw (mode=" + mode + ")");
            checkEq(unit3, leakGl.activeTexture,
                    "texLeak: cache hit preserved texture unit 3 (mode=" + mode + ")");
        }
        leakGl.activeTexture = unit3;
        check(leakBridge.executeHud(key, leakGl, () -> {}) == Outcome.CACHE_HIT,
                "texLeak: cache hit recovers cleanly after query failures");
        checkEq(unit3, leakGl.activeTexture, "texLeak: recovery cache hit restored texture unit 3");
        leakBridge.destroy(leakGl);

        FakeGlState.reset();
        FakeGlState.openGl40 = true;
        initFakeGlIndexedSlots(2);
        Lwjgl3HudGl leakGl3 = Lwjgl3HudGl.bindFromClasses(
                FakeLwjgl3.class, FakeLwjgl3.class, FakeLwjgl3.class, FakeLwjgl3.class,
                FakeLwjgl3Gl30Indexed.class, FakeLwjgl3.class, null,
                FakeGl40.class, FakeArbDrawBuffersBlend.class, FakeExtDrawBuffers2.class,
                FakeLwjgl3Gl.class, diag);
        check(leakGl3 != null, "texLeak: L3 bound");
        for (int mode = 0; mode < 2; mode++) {
            FakeGlState.activeTexture = unit3;
            FakeGlState.throwOnIsEnabledi = (mode == 0);
            FakeGlState.throwOnGetIntegeri = (mode == 1);
            boolean threw = false;
            try {
                leakGl3.blitOrCompositeQuad(
                        7, 640, 360, VesselHudCacheBridge.GL_ONE, VesselHudCacheBridge.GL_ONE_MINUS_SRC_ALPHA);
            } catch (RuntimeException expected) {
                threw = true;
            } finally {
                FakeGlState.throwOnIsEnabledi = false;
                FakeGlState.throwOnGetIntegeri = false;
            }
            check(threw, "texLeak: L3 direct composite query failure threw (mode=" + mode + ")");
            checkEq(unit3, FakeGlState.activeTexture,
                    "texLeak: L3 direct composite preserved texture unit 3 (mode=" + mode + ")");
        }
        leakGl3.releaseResources();

        FakeGlState.reset();
        FakeGlState.openGl40 = true;
        initFakeGlIndexedSlots(2);
        Lwjgl2HudGl leakGl2 = Lwjgl2HudGl.bindFromClasses(
                FakeLwjgl2.class, FakeLwjgl2.class, FakeLwjgl2.class, FakeLwjgl2.class,
                FakeLwjgl2Gl30Indexed.class, null, FakeLwjgl2Ext.class,
                FakeGl40.class, FakeArbDrawBuffersBlend.class, FakeExtDrawBuffers2.class,
                FakeLwjgl2Context.class, diag);
        check(leakGl2 != null, "texLeak: L2 bound");
        for (int mode = 0; mode < 2; mode++) {
            FakeGlState.activeTexture = unit3;
            FakeGlState.throwOnIsEnabledi = (mode == 0);
            FakeGlState.throwOnGetIntegeri = (mode == 1);
            boolean threw = false;
            try {
                leakGl2.blitOrCompositeQuad(
                        9, 640, 360, VesselHudCacheBridge.GL_ONE, VesselHudCacheBridge.GL_ONE_MINUS_SRC_ALPHA);
            } catch (RuntimeException expected) {
                threw = true;
            } finally {
                FakeGlState.throwOnIsEnabledi = false;
                FakeGlState.throwOnGetIntegeri = false;
            }
            check(threw, "texLeak: L2 direct composite query failure threw (mode=" + mode + ")");
            checkEq(unit3, FakeGlState.activeTexture,
                    "texLeak: L2 direct composite preserved texture unit 3 (mode=" + mode + ")");
        }
        leakGl2.releaseResources();
    }

    // -----------------------------------------------------------------------
    // 11. Hotbar hashing sensitivity
    // -----------------------------------------------------------------------

    private static void testHotbarHashingSensitivity() {
        int[] ids = { 1, 2, 3, 4, 5, 6, 7, 8, 9 };
        int[] counts = { 1, 64, 16, 1, 1, 32, 0, 12, 64 };
        int[] damages = { 0, 0, 0, 120, 5, 0, 0, 0, 0 };
        boolean[] ench = { true, false, false, true, false, false, false, false, false };

        long base = VesselHudCacheBridge.hashHotbar(ids, counts, damages, ench);
        checkEq(base, VesselHudCacheBridge.hashHotbar(ids, counts, damages, ench), "deterministic");

        for (int i = 0; i < 9; i++) {
            ids[i] ^= 1;
            check(VesselHudCacheBridge.hashHotbar(ids, counts, damages, ench) != base, "id diff slot " + i);
            ids[i] ^= 1;

            counts[i] += 1;
            check(VesselHudCacheBridge.hashHotbar(ids, counts, damages, ench) != base, "count diff slot " + i);
            counts[i] -= 1;

            damages[i] += 1;
            check(VesselHudCacheBridge.hashHotbar(ids, counts, damages, ench) != base, "damage diff slot " + i);
            damages[i] -= 1;

            ench[i] = !ench[i];
            check(VesselHudCacheBridge.hashHotbar(ids, counts, damages, ench) != base, "ench diff slot " + i);
            ench[i] = !ench[i];
        }

        // Negative count vs Integer.MAX_VALUE must not collide.
        long hNeg = VesselHudCacheBridge.hashHotbarSlot(0L, 0, 1, -1, 0, false);
        long hMax = VesselHudCacheBridge.hashHotbarSlot(0L, 0, 1, Integer.MAX_VALUE, 0, false);
        check(hNeg != hMax, "full 32-bit count preserved");

        assertThrows(IllegalArgumentException.class,
                () -> VesselHudCacheBridge.hashHotbar(new int[8], counts, damages, ench),
                "short hotbar array rejected");
    }

    // -----------------------------------------------------------------------
    // 12. Key & stats helpers + re-entrancy
    // -----------------------------------------------------------------------

    private static void testKeyAndStatsHelpers() {
        HudStateKey a = sampleKey();
        HudStateKey b = a.copy();
        check(a.equals(b) && a.equalsKey(b), "copy equals");
        checkEq(a.hashCode(), b.hashCode(), "copy hashCode");
        check(!a.equals(null) && !a.equals("x") && !a.equalsKey(null), "not equal null/other");

        b.reset();
        check(!a.equals(b), "reset differs");
        checkEq(0, b.width, "reset width");
        checkEq(0L, b.hotbarItemsHash, "reset hotbarHash");

        VesselHudCacheBridge bridge = new VesselHudCacheBridge();
        checkEq(0.0, bridge.hitRate(), "empty hitRate is 0.0");
        check(!bridge.copyLastRenderedKey(b), "copyLastRenderedKey false when empty");

        MockHudGl gl = new MockHudGl();
        bridge.executeHud(a, gl, () -> {});
        check(bridge.copyLastRenderedKey(b), "copyLastRenderedKey true after warm");
        check(a.equals(b), "copied lastRenderedKey matches");

        HudCacheStats s1 = bridge.stats();
        HudCacheStats s2 = bridge.stats();
        check(s1.equals(s2) && s1.hashCode() == s2.hashCode(), "stats value equality");
        check(s1.toString().contains("hitRate="), "stats toString");

        bridge.resetStats();
        checkEq(0L, bridge.hits(), "reset hits");
        checkEq(0L, bridge.misses(), "reset misses");
        check(bridge.hasCachedFrame(), "resetStats preserves cached frame");

        bridge.destroy(gl);
    }

    private static void testReentrantBypass() {
        HostDiagRing diag = new HostDiagRing();
        MockHudGl gl = new MockHudGl();
        VesselHudCacheBridge bridge = new VesselHudCacheBridge(diag);
        HudStateKey key = sampleKey();
        AtomicInteger innerDraws = new AtomicInteger();

        Outcome outer = bridge.executeHud(key, gl, () -> {
            check(bridge.bypassReason(key, gl) == BypassReason.REENTRANT, "inner sees REENTRANT");
            Outcome inner = bridge.executeHud(key, gl, innerDraws::incrementAndGet);
            check(inner == Outcome.BYPASSED, "inner bypassed");
        });
        check(outer == Outcome.CACHE_MISS, "outer succeeds");
        checkEq(1, innerDraws.get(), "inner ran directly");
        checkEq(1L, bridge.bypasses(), "1 re-entrant bypass recorded");
        check(diag.totalRecorded() > 0, "re-entrancy logged");

        bridge.destroy(gl);
    }

    // -----------------------------------------------------------------------
    // 13. Reflective LWJGL 3 & LWJGL 2 bindings
    // -----------------------------------------------------------------------

    private static void testReflectiveLwjgl3HudGl() {
        FakeGlState.reset();
        FakeGlState.drawFbo = 2;
        FakeGlState.readFbo = 6;
        FakeGlState.currentProgram = 42;
        FakeGlState.currentVao = 17;
        FakeGlState.activeTexture = VesselHudCacheBridge.GL_TEXTURE0 + 1;
        FakeGlState.boundTex2DUnit0 = 55;
        FakeGlState.samplerUnit0 = 9;
        FakeGlState.depthTest = true;
        FakeGlState.cullFace = true;
        FakeGlState.scissorTest = true;
        FakeGlState.depthMask = true;
        FakeGlState.colorMask = new boolean[] { true, false, true, false };

        HostDiagRing diag = new HostDiagRing();
        Lwjgl3HudGl gl = Lwjgl3HudGl.bindFromClasses(
                FakeLwjgl3.class, FakeLwjgl3.class, FakeLwjgl3.class,
                FakeLwjgl3.class, FakeLwjgl3.class, FakeLwjgl3.class, null, FakeLwjgl3Gl.class, diag);
        check(gl != null, "Lwjgl3HudGl bound");

        VesselHudCacheBridge bridge = new VesselHudCacheBridge(diag);
        HudStateKey key = sampleKey();
        AtomicInteger draws = new AtomicInteger();

        check(bridge.executeHud(key, gl, draws::incrementAndGet) == Outcome.CACHE_MISS, "L3 frame 0 miss");
        check(bridge.executeHud(key, gl, draws::incrementAndGet) == Outcome.CACHE_HIT, "L3 frame 1 hit");
        checkEq(1, draws.get(), "L3 1 draw");
        checkEq(2, FakeGlState.drawArraysCalls, "L3 2 fullscreen triangle draws");
        checkEq(1, FakeGlState.livePrograms.size(), "L3 1 live program");
        checkEq(1, FakeGlState.liveVaos.size(), "L3 1 live VAO");
        checkEq(0, FakeGlState.liveShaders.size(), "L3 shaders deleted after link");
        checkEq(1, FakeGlState.liveFbos.size(), "L3 1 live FBO");
        checkEq(1, FakeGlState.liveTextures.size(), "L3 1 live texture");

        // All saved GL state restored.
        checkEq(2, FakeGlState.drawFbo, "L3 drawFbo restored");
        checkEq(6, FakeGlState.readFbo, "L3 readFbo restored");
        checkEq(42, FakeGlState.currentProgram, "L3 program restored");
        checkEq(17, FakeGlState.currentVao, "L3 VAO restored");
        checkEq(VesselHudCacheBridge.GL_TEXTURE0 + 1, FakeGlState.activeTexture, "L3 activeTexture restored");
        checkEq(55, FakeGlState.boundTex2DUnit0, "L3 tex unit 0 restored");
        checkEq(9, FakeGlState.samplerUnit0, "L3 sampler unit 0 restored");
        check(FakeGlState.depthTest, "L3 depthTest restored");
        check(FakeGlState.cullFace, "L3 cullFace restored");
        check(FakeGlState.scissorTest, "L3 scissorTest restored");
        check(FakeGlState.depthMask, "L3 depthMask restored");
        check(Arrays.equals(new boolean[] { true, false, true, false }, FakeGlState.colorMask), "L3 colorMask restored");

        bridge.destroy(gl);
        bridge.destroy(gl);
        checkEq(0, FakeGlState.liveFbos.size(), "L3 0 live FBOs");
        checkEq(0, FakeGlState.liveTextures.size(), "L3 0 live textures");
        checkEq(0, FakeGlState.livePrograms.size(), "L3 0 live programs");
        checkEq(0, FakeGlState.liveVaos.size(), "L3 0 live VAOs");

        // Also test optional GL33 == null.
        Lwjgl3HudGl glNo33 = Lwjgl3HudGl.bindFromClasses(
                FakeLwjgl3.class, FakeLwjgl3.class, FakeLwjgl3.class,
                FakeLwjgl3.class, FakeLwjgl3.class, null, null, FakeLwjgl3Gl.class, diag);
        check(glNo33 != null, "Lwjgl3HudGl binds without GL33");
        glNo33.releaseResources();
        check(Lwjgl3HudGl.bindFromClasses(null, FakeLwjgl3.class, FakeLwjgl3.class,
                FakeLwjgl3.class, FakeLwjgl3.class, null, null, FakeLwjgl3Gl.class, diag) == null,
                "null class returns null");
    }

    private static void testReflectiveLwjgl3ShaderFailureCleanup() {
        HostDiagRing diag = new HostDiagRing();
        FakeGlState.reset();
        Lwjgl3HudGl gl = Lwjgl3HudGl.bindFromClasses(
                FakeLwjgl3.class, FakeLwjgl3.class, FakeLwjgl3.class,
                FakeLwjgl3.class, FakeLwjgl3.class, null, null, FakeLwjgl3Gl.class, diag);
        check(gl != null, "L3 bound for failure test");

        // Shader compile failure leaks 0 shaders/programs/VAOs.
        FakeGlState.reset();
        FakeGlState.compileSuccess = false;
        assertThrows(IllegalStateException.class,
                () -> gl.blitOrCompositeQuad(1, 100, 100, VesselHudCacheBridge.GL_ONE, VesselHudCacheBridge.GL_ONE_MINUS_SRC_ALPHA),
                "compile failure throws");
        checkEq(0, FakeGlState.liveShaders.size(), "0 leaked shaders on compile fail");
        checkEq(0, FakeGlState.livePrograms.size(), "0 leaked programs on compile fail");
        checkEq(0, FakeGlState.liveVaos.size(), "0 leaked VAOs on compile fail");

        // Program link failure leaks 0 shaders/programs/VAOs.
        FakeGlState.reset();
        FakeGlState.linkSuccess = false;
        assertThrows(IllegalStateException.class,
                () -> gl.blitOrCompositeQuad(1, 100, 100, VesselHudCacheBridge.GL_ONE, VesselHudCacheBridge.GL_ONE_MINUS_SRC_ALPHA),
                "link failure throws");
        checkEq(0, FakeGlState.liveShaders.size(), "0 leaked shaders on link fail");
        checkEq(0, FakeGlState.livePrograms.size(), "0 leaked programs on link fail");
        checkEq(0, FakeGlState.liveVaos.size(), "0 leaked VAOs on link fail");
    }

    private static void testReflectiveLwjgl2HudGlCoreAndExt() {
        // Core GL30 path.
        FakeGlState.reset();
        FakeGlState.drawFbo = 3;
        FakeGlState.readFbo = 12;
        FakeGlState.currentProgram = 7;
        FakeGlState.matrixMode = VesselHudCacheBridge.GL_MODELVIEW;
        FakeGlState.tex2DEnabled = false;
        FakeGlState.lighting = true;
        FakeGlState.alphaTest = true;

        HostDiagRing diag = new HostDiagRing();
        Lwjgl2HudGl glCore = Lwjgl2HudGl.bindFromClasses(
                FakeLwjgl2.class, FakeLwjgl2.class, FakeLwjgl2.class,
                FakeLwjgl2.class, FakeLwjgl2Gl30.class, null, null, FakeLwjgl2Context.class, diag);
        check(glCore != null, "Lwjgl2HudGl core bound");

        VesselHudCacheBridge bridge = new VesselHudCacheBridge(diag);
        HudStateKey key = sampleKey();
        AtomicInteger draws = new AtomicInteger();
        check(bridge.executeHud(key, glCore, draws::incrementAndGet) == Outcome.CACHE_MISS, "L2 core miss");
        check(bridge.executeHud(key, glCore, draws::incrementAndGet) == Outcome.CACHE_HIT, "L2 core hit");
        checkEq(1, draws.get(), "L2 core 1 draw");
        checkEq(2, FakeGlState.beginCalls, "L2 core 2 quad draws");
        checkEq(2, FakeGlState.endCalls, "L2 core 2 glEnd calls");
        checkEq(0, FakeGlState.matrixStackDepth, "L2 matrix stack balanced");
        checkEq(3, FakeGlState.drawFbo, "L2 drawFbo restored");
        checkEq(12, FakeGlState.readFbo, "L2 readFbo restored");
        checkEq(7, FakeGlState.currentProgram, "L2 program restored");
        check(!FakeGlState.tex2DEnabled, "L2 GL_TEXTURE_2D enable restored");
        check(FakeGlState.lighting, "L2 lighting restored");
        check(FakeGlState.alphaTest, "L2 alphaTest restored");
        checkEq(VesselHudCacheBridge.GL_MODELVIEW, FakeGlState.matrixMode, "L2 matrixMode restored");
        bridge.destroy(glCore);
        checkEq(0, FakeGlState.liveFbos.size(), "L2 core 0 live FBOs");
        checkEq(0, FakeGlState.liveTextures.size(), "L2 core 0 live textures");

        // EXTFramebufferObject fallback (with GL14/GL20 absent).
        FakeGlState.reset();
        FakeGlState.openGl30 = false;
        FakeGlState.arbFbo = false;
        FakeGlState.extFbo = true;
        FakeGlState.extFboBlit = true;
        Lwjgl2HudGl glExt = Lwjgl2HudGl.bindFromClasses(
                FakeLwjgl2.class, FakeLwjgl2.class, null,
                null, null, null, FakeLwjgl2Ext.class, FakeLwjgl2Context.class, diag);
        check(glExt != null, "Lwjgl2HudGl EXT bound");
        VesselHudCacheBridge bridgeExt = new VesselHudCacheBridge(diag);
        check(bridgeExt.executeHud(key, glExt, draws::incrementAndGet) == Outcome.CACHE_MISS, "L2 EXT miss");
        checkEq(1, FakeGlState.extFboCalls, "L2 EXT genFramebuffersEXT invoked");
        check(FakeGlState.blendFuncCalls > 0, "L2 EXT fell back to glBlendFunc");
        bridgeExt.destroy(glExt);
        checkEq(0, FakeGlState.liveFbos.size(), "L2 EXT 0 live FBOs");
        checkEq(0, FakeGlState.liveTextures.size(), "L2 EXT 0 live textures");

        // Missing all FBO classes returns null.
        FakeGlState.reset();
        check(Lwjgl2HudGl.bindFromClasses(
                FakeLwjgl2.class, FakeLwjgl2.class, null, null, null, null, null,
                FakeLwjgl2Context.class, diag) == null,
                "L2 without FBO classes returns null");
    }

    private static void testScissorColorMaskClearAndLwjgl2CurrentColor() {
        // 1. MockHudGl: scissor and disabled color channels neutralized during clear, restored after.
        MockHudGl gl = new MockHudGl();
        gl.scissorEnabled = true;
        gl.colorMask[0] = true;
        gl.colorMask[1] = false;
        gl.colorMask[2] = true;
        gl.colorMask[3] = false;
        VesselHudCacheBridge bridge = new VesselHudCacheBridge();
        HudStateKey key = sampleKey();
        check(bridge.executeHud(key, gl, () -> {}) == Outcome.CACHE_MISS, "mock miss");
        check(!gl.scissorAtLastClear, "scissor disabled during offscreen clear");
        check(gl.colorMaskAtLastClear[0] && gl.colorMaskAtLastClear[1]
                && gl.colorMaskAtLastClear[2] && gl.colorMaskAtLastClear[3],
                "all 4 color mask channels enabled during offscreen clear");
        check(gl.scissorEnabled, "scissor restored after executeHud");
        check(gl.colorMask[0] && !gl.colorMask[1] && gl.colorMask[2] && !gl.colorMask[3],
                "color mask restored after executeHud");

        // Restored even when glClear throws.
        key.foodLevel = 7;
        gl.throwOnClear = true;
        assertThrows(RuntimeException.class, () -> bridge.executeHud(key, gl, () -> {}), "clear throw propagates");
        gl.throwOnClear = false;
        check(gl.scissorEnabled, "scissor restored after clear throw");
        check(gl.colorMask[0] && !gl.colorMask[1] && gl.colorMask[2] && !gl.colorMask[3],
                "color mask restored after clear throw");

        // Restored even when drawVanillaHud mutates scissor/colorMask and throws.
        key.foodLevel = 8;
        assertThrows(RuntimeException.class, () -> bridge.executeHud(key, gl, () -> {
            gl.disable(VesselHudCacheBridge.GL_SCISSOR_TEST);
            gl.colorMask(false, true, false, true);
            throw new RuntimeException("draw-fail");
        }), "draw throw propagates");
        check(gl.scissorEnabled, "scissor restored after draw throw");
        check(gl.colorMask[0] && !gl.colorMask[1] && gl.colorMask[2] && !gl.colorMask[3],
                "color mask restored after draw throw");

        // 2. Lwjgl3HudGl: scissor and color mask saved/neutralized/restored around offscreen clear.
        FakeGlState.reset();
        FakeGlState.scissorTest = true;
        FakeGlState.colorMask = new boolean[] { false, true, false, false };
        HostDiagRing diag = new HostDiagRing();
        VesselHudCacheBridge.Lwjgl3HudGl gl3 = VesselHudCacheBridge.Lwjgl3HudGl.bindFromClasses(
                FakeLwjgl3.class, FakeLwjgl3.class, FakeLwjgl3.class,
                FakeLwjgl3.class, FakeLwjgl3.class, FakeLwjgl3.class, null, FakeLwjgl3Gl.class, diag);
        check(gl3 != null, "Lwjgl3HudGl bound");
        VesselHudCacheBridge b3 = new VesselHudCacheBridge(diag);
        check(b3.executeHud(key, gl3, () -> {}) == Outcome.CACHE_MISS, "L3 miss");
        check(!FakeGlState.scissorAtLastClear, "L3 scissor disabled at clear");
        check(FakeGlState.colorMaskAtLastClear[0] && FakeGlState.colorMaskAtLastClear[1]
                && FakeGlState.colorMaskAtLastClear[2] && FakeGlState.colorMaskAtLastClear[3],
                "L3 color mask TTTT at clear");
        check(FakeGlState.scissorTest, "L3 scissor restored");
        check(!FakeGlState.colorMask[0] && FakeGlState.colorMask[1]
                && !FakeGlState.colorMask[2] && !FakeGlState.colorMask[3],
                "L3 color mask restored");
        b3.destroy(gl3);

        // 3. Lwjgl2HudGl: scissor, color mask, and GL_CURRENT_COLOR saved/neutralized/restored.
        FakeGlState.reset();
        FakeGlState.scissorTest = true;
        FakeGlState.colorMask = new boolean[] { true, false, false, true };
        FakeGlState.currentColor = new float[] { 0.25f, 0.5f, 0.75f, 0.4f };
        Lwjgl2HudGl gl2 = Lwjgl2HudGl.bindFromClasses(
                FakeLwjgl2.class, FakeLwjgl2.class, FakeLwjgl2.class,
                FakeLwjgl2.class, FakeLwjgl2Gl30.class, null, null, FakeLwjgl2Context.class, diag);
        check(gl2 != null, "Lwjgl2HudGl bound");
        VesselHudCacheBridge b2 = new VesselHudCacheBridge(diag);
        check(b2.executeHud(key, gl2, () -> {}) == Outcome.CACHE_MISS, "L2 miss");
        check(!FakeGlState.scissorAtLastClear, "L2 scissor disabled at clear");
        check(FakeGlState.colorMaskAtLastClear[0] && FakeGlState.colorMaskAtLastClear[1]
                && FakeGlState.colorMaskAtLastClear[2] && FakeGlState.colorMaskAtLastClear[3],
                "L2 color mask TTTT at clear");
        checkEq(1.0f, FakeGlState.colorAtLastBegin[0], "L2 composite color R=1");
        checkEq(1.0f, FakeGlState.colorAtLastBegin[1], "L2 composite color G=1");
        checkEq(1.0f, FakeGlState.colorAtLastBegin[2], "L2 composite color B=1");
        checkEq(1.0f, FakeGlState.colorAtLastBegin[3], "L2 composite color A=1");
        check(FakeGlState.scissorTest, "L2 scissor restored");
        check(FakeGlState.colorMask[0] && !FakeGlState.colorMask[1]
                && !FakeGlState.colorMask[2] && FakeGlState.colorMask[3],
                "L2 color mask restored");
        checkEq(0.25f, FakeGlState.currentColor[0], "L2 currentColor R restored");
        checkEq(0.5f, FakeGlState.currentColor[1], "L2 currentColor G restored");
        checkEq(0.75f, FakeGlState.currentColor[2], "L2 currentColor B restored");
        checkEq(0.4f, FakeGlState.currentColor[3], "L2 currentColor A restored");

        // Also restored when glBegin throws during composite.
        FakeGlState.throwOnBegin = true;
        assertThrows(RuntimeException.class, () -> b2.executeHud(key, gl2, () -> {}), "L2 begin throw propagates");
        FakeGlState.throwOnBegin = false;
        checkEq(0.25f, FakeGlState.currentColor[0], "L2 currentColor R restored after throw");
        checkEq(0.5f, FakeGlState.currentColor[1], "L2 currentColor G restored after throw");
        checkEq(0.75f, FakeGlState.currentColor[2], "L2 currentColor B restored after throw");
        checkEq(0.4f, FakeGlState.currentColor[3], "L2 currentColor A restored after throw");
        b2.destroy(gl2);
    }

    private static void testLwjgl2ErrorPreservationAndLwjgl3CleanupVme() {
        HostDiagRing diag = new HostDiagRing();
        HudStateKey key = sampleKey();

        // Lwjgl2HudGl: primary Error from glBegin must not be overwritten by restore failure in finally.
        FakeGlState.reset();
        Lwjgl2HudGl gl2 = Lwjgl2HudGl.bindFromClasses(
                FakeLwjgl2.class, FakeLwjgl2.class, FakeLwjgl2.class,
                FakeLwjgl2.class, FakeLwjgl2Gl30.class, null, null, FakeLwjgl2Context.class, diag);
        check(gl2 != null, "L2 bound for error preservation");
        VesselHudCacheBridge b2 = new VesselHudCacheBridge(diag);
        AssertionError primaryErr = new AssertionError("primary-begin-error");
        FakeGlState.errorOnBegin = primaryErr;
        try {
            Throwable caught = null;
            try {
                b2.executeHud(key, gl2, () -> {});
            } catch (Throwable t) {
                caught = t;
            }
            check(caught == primaryErr, "L2 primary Error preserved over restore failure");
            check(caught.getSuppressed().length == 1, "L2 restore failure attached as suppressed");
        } finally {
            FakeGlState.errorOnBegin = null;
            FakeGlState.throwOnColor4f = false;
            b2.destroy(gl2);
        }

        // Lwjgl3HudGl: cleanup RuntimeException attached as suppressed; VirtualMachineError propagated.
        FakeGlState.reset();
        FakeGlState.linkSuccess = false;
        FakeGlState.throwOnDeleteProgram = new IllegalStateException("delete-program-fail");
        Lwjgl3HudGl gl3 = Lwjgl3HudGl.bindFromClasses(
                FakeLwjgl3.class, FakeLwjgl3.class, FakeLwjgl3.class,
                FakeLwjgl3.class, FakeLwjgl3.class, null, null, FakeLwjgl3Gl.class, diag);
        check(gl3 != null, "L3 bound for cleanup test");
        VesselHudCacheBridge b3 = new VesselHudCacheBridge(diag);
        try {
            Throwable caught = null;
            try {
                b3.executeHud(key, gl3, () -> {});
            } catch (Throwable t) {
                caught = t;
            }
            check(caught instanceof IllegalStateException, "L3 primary link failure propagated");
            check(caught.getSuppressed().length == 1, "L3 delete-program failure attached as suppressed");

            VirtualMachineError vme = new VirtualMachineError("synthetic-cleanup-vme") {
                private static final long serialVersionUID = 1L;
            };
            FakeGlState.throwOnDeleteProgram = vme;
            Throwable caughtVme = null;
            try {
                b3.executeHud(key, gl3, () -> {});
            } catch (Throwable t) {
                caughtVme = t;
            }
            check(caughtVme == vme, "L3 cleanup VirtualMachineError propagated");
        } finally {
            FakeGlState.throwOnDeleteProgram = null;
            FakeGlState.linkSuccess = true;
            b3.destroy(gl3);
        }
    }

    private static void testLwjgl2GlEndFailurePreservation() {
        HostDiagRing diag = new HostDiagRing();
        HudStateKey key = sampleKey();

        // 1. glVertex2f AssertionError preserved when glEnd throws IllegalStateException; glEnd attached as suppressed.
        FakeGlState.reset();
        FakeGlState.currentColor = new float[] { 0.2f, 0.3f, 0.5f, 0.8f };
        Lwjgl2HudGl gl2 = Lwjgl2HudGl.bindFromClasses(
                FakeLwjgl2.class, FakeLwjgl2.class, FakeLwjgl2.class,
                FakeLwjgl2.class, FakeLwjgl2Gl30.class, null, null, FakeLwjgl2Context.class, diag);
        check(gl2 != null, "L2 bound for glEnd preservation");
        VesselHudCacheBridge b2 = new VesselHudCacheBridge(diag);
        AssertionError vertexErr = new AssertionError("vertex-draw-fail");
        IllegalStateException endErr = new IllegalStateException("glEnd-fail");
        FakeGlState.errorOnVertex2f = vertexErr;
        FakeGlState.errorOnEnd = endErr;
        try {
            Throwable caught = null;
            try {
                b2.executeHud(key, gl2, () -> {});
            } catch (Throwable t) {
                caught = t;
            }
            check(caught == vertexErr, "L2 vertex AssertionError preserved over glEnd failure");
            checkEq(1, FakeGlState.endCalls, "L2 glEnd still invoked after vertex failure");
            checkEq(1, caught.getSuppressed().length, "L2 glEnd failure attached as sole suppressed");
            check(caught.getSuppressed()[0] == endErr, "L2 suppressed matches exact glEnd exception");
            checkEq(0, FakeGlState.matrixStackDepth, "L2 matrix stack restored after vertex+glEnd failure");
            checkEq(0.2f, FakeGlState.currentColor[0], "L2 currentColor R restored after vertex+glEnd failure");

            // 2. Outer restore failure is also suppressed behind the original vertex AssertionError.
            AssertionError vertexErr2 = new AssertionError("vertex-draw-fail-2");
            IllegalStateException endErr2 = new IllegalStateException("glEnd-fail-2");
            FakeGlState.errorOnVertex2f = vertexErr2;
            FakeGlState.errorOnEnd = endErr2;
            FakeGlState.armColor4fThrowOnVertex = true;
            Throwable caught2 = null;
            try {
                b2.executeHud(key, gl2, () -> {});
            } catch (Throwable t) {
                caught2 = t;
            }
            check(caught2 == vertexErr2, "L2 vertex AssertionError preserved over glEnd and restore failures");
            checkEq(2, caught2.getSuppressed().length, "L2 both glEnd and restore failures attached as suppressed");
            check(caught2.getSuppressed()[0] == endErr2, "L2 first suppressed is glEnd failure");
            FakeGlState.throwOnColor4f = false;
            FakeGlState.armColor4fThrowOnVertex = false;

            // 3. Fatal VirtualMachineError from glEnd propagates over draw failure.
            AssertionError vertexErr3 = new AssertionError("vertex-draw-fail-3");
            VirtualMachineError endVme = new VirtualMachineError("glEnd-vme") {
                private static final long serialVersionUID = 1L;
            };
            FakeGlState.errorOnVertex2f = vertexErr3;
            FakeGlState.errorOnEnd = endVme;
            Throwable caught3 = null;
            try {
                b2.executeHud(key, gl2, () -> {});
            } catch (Throwable t) {
                caught3 = t;
            }
            check(caught3 == endVme, "L2 fatal glEnd VirtualMachineError propagated");

            // 4. Lone glEnd failure (when vertex draw succeeds) propagates unchanged and restores state.
            FakeGlState.currentColor = new float[] { 0.2f, 0.3f, 0.5f, 0.8f };
            IllegalStateException loneEndErr = new IllegalStateException("lone-glEnd-fail");
            FakeGlState.errorOnVertex2f = null;
            FakeGlState.errorOnEnd = loneEndErr;
            Throwable caught4 = null;
            try {
                b2.executeHud(key, gl2, () -> {});
            } catch (Throwable t) {
                caught4 = t;
            }
            check(caught4 == loneEndErr, "L2 lone glEnd failure propagated");
            checkEq(0, FakeGlState.matrixStackDepth, "L2 matrix stack restored after lone glEnd failure");
            checkEq(0.2f, FakeGlState.currentColor[0], "L2 currentColor R restored after lone glEnd failure");

            // 5. Reused IllegalStateException on vertex and glEnd escapes once without self-suppression.
            FakeGlState.currentColor = new float[] { 0.2f, 0.3f, 0.5f, 0.8f };
            IllegalStateException reusedPrimary = new IllegalStateException("reused-draw-fail");
            FakeGlState.errorOnVertex2f = reusedPrimary;
            FakeGlState.errorOnEnd = reusedPrimary;
            Throwable caught5 = null;
            try {
                b2.executeHud(key, gl2, () -> {});
            } catch (Throwable t) {
                caught5 = t;
            }
            check(caught5 == reusedPrimary, "L2 reused draw and glEnd exception escapes once");
            checkEq(0, caught5 == null ? -1 : caught5.getSuppressed().length, "L2 reused primary not self-suppressed");
            checkEq(0, FakeGlState.matrixStackDepth, "L2 matrix stack restored after reused draw+glEnd failure");
            checkEq(0.2f, FakeGlState.currentColor[0], "L2 currentColor R restored after reused draw+glEnd failure");

            // 6. Reused fatal VirtualMachineError still propagates directly without self-suppression.
            VirtualMachineError reusedVme = new VirtualMachineError("reused-vme") {
                private static final long serialVersionUID = 1L;
            };
            FakeGlState.errorOnVertex2f = reusedVme;
            FakeGlState.errorOnEnd = reusedVme;
            Throwable caught6 = null;
            try {
                b2.executeHud(key, gl2, () -> {});
            } catch (Throwable t) {
                caught6 = t;
            }
            check(caught6 == reusedVme, "L2 reused fatal VirtualMachineError propagated");
            checkEq(0, caught6 == null ? -1 : caught6.getSuppressed().length, "L2 reused fatal error not self-suppressed");

            // 7. Reused exception across multiple restore failures (firstRestore == t) escapes once.
            int endCallsBefore7 = FakeGlState.endCalls;
            IllegalStateException reusedRestore = new IllegalStateException("reused-restore-fail");
            FakeGlState.errorOnVertex2f = null;
            FakeGlState.errorOnEnd = null;
            FakeGlState.errorOnPopMatrix = reusedRestore;
            Throwable caught7 = null;
            try {
                b2.executeHud(key, gl2, () -> {});
            } catch (Throwable t) {
                caught7 = t;
            }
            FakeGlState.errorOnPopMatrix = null;
            checkEq(endCallsBefore7 + 1, FakeGlState.endCalls, "L2 draw completed before reused restore failure");
            check(caught7 == reusedRestore, "L2 reused firstRestore exception escapes once");
            checkEq(0, caught7 == null ? -1 : caught7.getSuppressed().length, "L2 reused firstRestore not self-suppressed");
            checkEq(0, FakeGlState.matrixStackDepth, "L2 both matrix pops attempted after reused restore failure");
        } finally {
            FakeGlState.errorOnVertex2f = null;
            FakeGlState.errorOnEnd = null;
            FakeGlState.errorOnPopMatrix = null;
            FakeGlState.armColor4fThrowOnVertex = false;
            FakeGlState.throwOnColor4f = false;
            b2.destroy(gl2);
        }
    }

    // -----------------------------------------------------------------------
    // Helpers & test doubles
    // -----------------------------------------------------------------------

    private static HudStateKey sampleKey() {
        HudStateKey k = new HudStateKey();
        k.width = 1280;
        k.height = 720;
        k.guiScale = 3;
        k.setHealth(20.0f);
        k.setAbsorption(0.0f);
        k.setMaxHealth(20.0f);
        k.foodLevel = 20;
        k.airSupply = 300;
        k.armorValue = 12;
        k.xpLevel = 30;
        k.setXpProgress(0.5f);
        k.selectedSlot = 0;
        k.hotbarItemsHash = 0x1122334455667788L;
        k.offhandHash = 0xCAFEBABEL;
        k.bossBarHash = 0L;
        k.scoreboardHash = 0xDEADBEEFL;
        k.subtitleHash = 0L;
        k.statusEffectsHash = 0L;
        k.setGamma(1.0f);
        return k;
    }

    private static final class MockHudGl implements HudGl {
        int nextId = 1;
        final Set<Integer> liveFbos = new HashSet<Integer>();
        final Set<Integer> liveTextures = new HashSet<Integer>();
        final Map<Integer, Integer> texParams = new HashMap<Integer, Integer>();
        int drawFbo;
        int readFbo;
        int activeTexture = VesselHudCacheBridge.GL_TEXTURE0;
        int boundTex2DUnit0;
        final int[] viewport = { 0, 0, 1280, 720 };
        final int[] scissorBox = { 0, 0, 1280, 720 };
        final float[] clearColor = { 0.0f, 0.0f, 0.0f, 1.0f };
        boolean blendEnabled;
        boolean scissorEnabled;
        final boolean[] colorMask = { true, true, true, true };
        boolean scissorAtLastClear;
        final boolean[] colorMaskAtLastClear = new boolean[4];
        boolean throwOnClear;
        int srcRgb = VesselHudCacheBridge.GL_ONE;
        int dstRgb = VesselHudCacheBridge.GL_ZERO;
        int srcAlpha = VesselHudCacheBridge.GL_ONE;
        int dstAlpha = VesselHudCacheBridge.GL_ZERO;
        boolean indexedEnableSupported;
        boolean indexedBlendFuncSupported;
        int maxDrawBuffers;
        int maxDrawBuffersQueries;
        boolean[] slotBlendEnabled = new boolean[0];
        int[] slotSrcRgb = new int[0];
        int[] slotDstRgb = new int[0];
        int[] slotSrcAlpha = new int[0];
        int[] slotDstAlpha = new int[0];
        boolean[] slotTouched = new boolean[0];
        int globalBlendEnableCalls;
        int globalBlendDisableCalls;
        int globalBlendFuncCalls;
        int throwOnEnableiSlot = -1;
        int throwOnBlendFuncSeparateiSlot = -1;
        boolean failOnBlendRestore;
        boolean throwOnIsEnabledi;
        boolean throwOnGetIntegeri;

        void initIndexedBlendSlots(int count) {
            maxDrawBuffers = count;
            slotBlendEnabled = new boolean[count];
            slotSrcRgb = new int[count];
            slotDstRgb = new int[count];
            slotSrcAlpha = new int[count];
            slotDstAlpha = new int[count];
            slotTouched = new boolean[count];
            for (int i = 0; i < count; i++) {
                slotSrcRgb[i] = VesselHudCacheBridge.GL_ONE;
                slotDstRgb[i] = VesselHudCacheBridge.GL_ZERO;
                slotSrcAlpha[i] = VesselHudCacheBridge.GL_ONE;
                slotDstAlpha[i] = VesselHudCacheBridge.GL_ZERO;
            }
        }

        void setSlotBlend(int index, boolean enabled, int sr, int dr, int sa, int da) {
            slotBlendEnabled[index] = enabled;
            slotSrcRgb[index] = sr;
            slotDstRgb[index] = dr;
            slotSrcAlpha[index] = sa;
            slotDstAlpha[index] = da;
            if (index == 0) {
                blendEnabled = enabled;
                srcRgb = sr;
                dstRgb = dr;
                srcAlpha = sa;
                dstAlpha = da;
            }
        }
        int fboStatus = VesselHudCacheBridge.GL_FRAMEBUFFER_COMPLETE;
        int lastInternalFormat;
        int clearCalls;
        int compositeCalls;
        int lastCompositeSrc;
        int lastCompositeDst;
        boolean lastCompositeBlendEnabled;
        int deleteFboCalls;
        int deleteTexCalls;
        int releaseCalls;
        boolean failGenTexture;
        boolean failGenFramebuffer;
        boolean throwOnTexImage2D;
        boolean throwOnFramebufferTexture2D;
        boolean throwOnRestoreReadFbo;

        @Override
        public int genFramebuffer() {
            if (failGenFramebuffer) {
                return 0;
            }
            int id = nextId++;
            liveFbos.add(id);
            return id;
        }

        @Override
        public void deleteFramebuffer(int framebuffer) {
            deleteFboCalls++;
            if (!liveFbos.remove(framebuffer)) {
                throw new AssertionError("Double-delete or unknown FBO: " + framebuffer);
            }
            if (drawFbo == framebuffer) {
                drawFbo = 0;
            }
            if (readFbo == framebuffer) {
                readFbo = 0;
            }
        }

        @Override
        public void bindFramebuffer(int target, int framebuffer) {
            if (target == VesselHudCacheBridge.GL_READ_FRAMEBUFFER && throwOnRestoreReadFbo) {
                throw new IllegalStateException("read FBO restore failure");
            }
            if (target == VesselHudCacheBridge.GL_FRAMEBUFFER) {
                drawFbo = framebuffer;
                readFbo = framebuffer;
            } else if (target == VesselHudCacheBridge.GL_DRAW_FRAMEBUFFER) {
                drawFbo = framebuffer;
            } else if (target == VesselHudCacheBridge.GL_READ_FRAMEBUFFER) {
                readFbo = framebuffer;
            } else {
                throw new AssertionError("Unexpected FBO target: " + target);
            }
        }

        @Override
        public int genTexture() {
            if (failGenTexture) {
                return 0;
            }
            int id = nextId++;
            liveTextures.add(id);
            return id;
        }

        @Override
        public void deleteTexture(int texture) {
            deleteTexCalls++;
            if (!liveTextures.remove(texture)) {
                throw new AssertionError("Double-delete or unknown texture: " + texture);
            }
        }

        @Override
        public void bindTexture(int target, int texture) {
            if (target == VesselHudCacheBridge.GL_TEXTURE_2D && activeTexture == VesselHudCacheBridge.GL_TEXTURE0) {
                boundTex2DUnit0 = texture;
            }
        }

        @Override
        public void texImage2D(
                int target, int level, int internalFormat, int width, int height,
                int border, int format, int type, ByteBuffer data) {
            if (throwOnTexImage2D) {
                throw new IllegalStateException("texImage2D failed");
            }
            lastInternalFormat = internalFormat;
        }

        @Override
        public void texParameteri(int target, int pname, int param) {
            texParams.put(pname, param);
        }

        @Override
        public void framebufferTexture2D(int target, int attachment, int textarget, int texture, int level) {
            if (throwOnFramebufferTexture2D) {
                throw new IllegalStateException("framebufferTexture2D failed");
            }
        }

        @Override
        public int checkFramebufferStatus(int target) {
            return fboStatus;
        }

        @Override
        public int getInteger(int pname) {
            switch (pname) {
                case VesselHudCacheBridge.GL_DRAW_FRAMEBUFFER_BINDING:
                    return drawFbo;
                case VesselHudCacheBridge.GL_READ_FRAMEBUFFER_BINDING:
                    return readFbo;
                case VesselHudCacheBridge.GL_ACTIVE_TEXTURE:
                    return activeTexture;
                case VesselHudCacheBridge.GL_TEXTURE_BINDING_2D:
                    return boundTex2DUnit0;
                case VesselHudCacheBridge.GL_MAX_DRAW_BUFFERS:
                    maxDrawBuffersQueries++;
                    return maxDrawBuffers;
                case VesselHudCacheBridge.GL_BLEND_SRC_RGB:
                    return (indexedBlendFuncSupported && slotSrcRgb.length > 0) ? slotSrcRgb[0] : srcRgb;
                case VesselHudCacheBridge.GL_BLEND_DST_RGB:
                    return (indexedBlendFuncSupported && slotDstRgb.length > 0) ? slotDstRgb[0] : dstRgb;
                case VesselHudCacheBridge.GL_BLEND_SRC_ALPHA:
                    return (indexedBlendFuncSupported && slotSrcAlpha.length > 0) ? slotSrcAlpha[0] : srcAlpha;
                case VesselHudCacheBridge.GL_BLEND_DST_ALPHA:
                    return (indexedBlendFuncSupported && slotDstAlpha.length > 0) ? slotDstAlpha[0] : dstAlpha;
                default:
                    return 0;
            }
        }

        @Override
        public void getIntegerv(int pname, int[] out) {
            if (pname == VesselHudCacheBridge.GL_VIEWPORT) {
                System.arraycopy(viewport, 0, out, 0, 4);
            } else if (pname == VesselHudCacheBridge.GL_SCISSOR_BOX) {
                System.arraycopy(scissorBox, 0, out, 0, 4);
            }
        }

        @Override
        public void getFloatv(int pname, float[] out) {
            if (pname == VesselHudCacheBridge.GL_COLOR_CLEAR_VALUE) {
                System.arraycopy(clearColor, 0, out, 0, 4);
            }
        }

        @Override
        public void viewport(int x, int y, int width, int height) {
            viewport[0] = x;
            viewport[1] = y;
            viewport[2] = width;
            viewport[3] = height;
        }

        @Override
        public void scissor(int x, int y, int width, int height) {
            scissorBox[0] = x;
            scissorBox[1] = y;
            scissorBox[2] = width;
            scissorBox[3] = height;
        }

        @Override
        public void clearColor(float r, float g, float b, float a) {
            clearColor[0] = r;
            clearColor[1] = g;
            clearColor[2] = b;
            clearColor[3] = a;
        }

        @Override
        public void getBooleanv(int pname, boolean[] out) {
            if (pname == VesselHudCacheBridge.GL_COLOR_WRITEMASK) {
                System.arraycopy(colorMask, 0, out, 0, 4);
            }
        }

        @Override
        public void colorMask(boolean r, boolean g, boolean b, boolean a) {
            colorMask[0] = r;
            colorMask[1] = g;
            colorMask[2] = b;
            colorMask[3] = a;
        }

        @Override
        public void clear(int mask) {
            clearCalls++;
            scissorAtLastClear = scissorEnabled;
            System.arraycopy(colorMask, 0, colorMaskAtLastClear, 0, 4);
            if (throwOnClear) {
                throw new IllegalStateException("Injected glClear failure");
            }
        }

        @Override
        public boolean isEnabled(int cap) {
            if (cap == VesselHudCacheBridge.GL_BLEND) {
                return (indexedEnableSupported && slotBlendEnabled.length > 0) ? slotBlendEnabled[0] : blendEnabled;
            }
            if (cap == VesselHudCacheBridge.GL_SCISSOR_TEST) {
                return scissorEnabled;
            }
            return false;
        }

        @Override
        public void enable(int cap) {
            if (cap == VesselHudCacheBridge.GL_BLEND) {
                globalBlendEnableCalls++;
                blendEnabled = true;
                for (int i = 0; i < slotBlendEnabled.length; i++) {
                    slotBlendEnabled[i] = true;
                    slotTouched[i] = true;
                }
            } else if (cap == VesselHudCacheBridge.GL_SCISSOR_TEST) {
                scissorEnabled = true;
            }
        }

        @Override
        public void disable(int cap) {
            if (cap == VesselHudCacheBridge.GL_BLEND) {
                globalBlendDisableCalls++;
                blendEnabled = false;
                for (int i = 0; i < slotBlendEnabled.length; i++) {
                    slotBlendEnabled[i] = false;
                    slotTouched[i] = true;
                }
            } else if (cap == VesselHudCacheBridge.GL_SCISSOR_TEST) {
                scissorEnabled = false;
            }
        }

        @Override
        public void blendFuncSeparate(int srcRgb, int dstRgb, int srcAlpha, int dstAlpha) {
            globalBlendFuncCalls++;
            this.srcRgb = srcRgb;
            this.dstRgb = dstRgb;
            this.srcAlpha = srcAlpha;
            this.dstAlpha = dstAlpha;
            for (int i = 0; i < slotSrcRgb.length; i++) {
                slotSrcRgb[i] = srcRgb;
                slotDstRgb[i] = dstRgb;
                slotSrcAlpha[i] = srcAlpha;
                slotDstAlpha[i] = dstAlpha;
                slotTouched[i] = true;
            }
        }

        @Override
        public boolean supportsIndexedEnable() {
            return indexedEnableSupported;
        }

        @Override
        public boolean isEnabledi(int cap, int index) {
            if (!indexedEnableSupported) {
                return HudGl.super.isEnabledi(cap, index);
            }
            if (throwOnIsEnabledi) {
                throw new IllegalStateException("isEnabledi boom " + index);
            }
            return cap == VesselHudCacheBridge.GL_BLEND && slotBlendEnabled[index];
        }

        @Override
        public void enablei(int cap, int index) {
            if (!indexedEnableSupported) {
                HudGl.super.enablei(cap, index);
                return;
            }
            if (cap == VesselHudCacheBridge.GL_BLEND) {
                if (failOnBlendRestore && index == throwOnEnableiSlot) {
                    throw new IllegalStateException("enablei boom " + index);
                }
                slotBlendEnabled[index] = true;
                slotTouched[index] = true;
                if (index == 0) {
                    blendEnabled = true;
                }
            }
        }

        @Override
        public void disablei(int cap, int index) {
            if (!indexedEnableSupported) {
                HudGl.super.disablei(cap, index);
                return;
            }
            if (cap == VesselHudCacheBridge.GL_BLEND) {
                slotBlendEnabled[index] = false;
                slotTouched[index] = true;
                if (index == 0) {
                    blendEnabled = false;
                }
            }
        }

        @Override
        public boolean supportsIndexedBlendFunc() {
            return indexedBlendFuncSupported;
        }

        @Override
        public int getIntegeri(int pname, int index) {
            if (!indexedBlendFuncSupported) {
                return HudGl.super.getIntegeri(pname, index);
            }
            if (throwOnGetIntegeri) {
                throw new IllegalStateException("getIntegeri boom " + index);
            }
            switch (pname) {
                case VesselHudCacheBridge.GL_BLEND_SRC_RGB:
                    return slotSrcRgb[index];
                case VesselHudCacheBridge.GL_BLEND_DST_RGB:
                    return slotDstRgb[index];
                case VesselHudCacheBridge.GL_BLEND_SRC_ALPHA:
                    return slotSrcAlpha[index];
                case VesselHudCacheBridge.GL_BLEND_DST_ALPHA:
                    return slotDstAlpha[index];
                default:
                    return 0;
            }
        }

        @Override
        public void blendFuncSeparatei(int buf, int srcRgb, int dstRgb, int srcAlpha, int dstAlpha) {
            if (!indexedBlendFuncSupported) {
                HudGl.super.blendFuncSeparatei(buf, srcRgb, dstRgb, srcAlpha, dstAlpha);
                return;
            }
            if (failOnBlendRestore && buf == throwOnBlendFuncSeparateiSlot) {
                throw new IllegalStateException("blendFuncSeparatei boom " + buf);
            }
            slotSrcRgb[buf] = srcRgb;
            slotDstRgb[buf] = dstRgb;
            slotSrcAlpha[buf] = srcAlpha;
            slotDstAlpha[buf] = dstAlpha;
            slotTouched[buf] = true;
            if (buf == 0) {
                this.srcRgb = srcRgb;
                this.dstRgb = dstRgb;
                this.srcAlpha = srcAlpha;
                this.dstAlpha = dstAlpha;
            }
        }

        @Override
        public void activeTexture(int texture) {
            this.activeTexture = texture;
        }

        @Override
        public void blitOrCompositeQuad(int texture, int width, int height, int srcFactor, int dstFactor) {
            compositeCalls++;
            lastCompositeSrc = srcFactor;
            lastCompositeDst = dstFactor;
            lastCompositeBlendEnabled = blendEnabled;
        }

        @Override
        public void releaseResources() {
            releaseCalls++;
        }
    }

    static final class FakeGlState {
        static int nextId;
        static final Set<Integer> liveFbos = new HashSet<Integer>();
        static final Set<Integer> liveTextures = new HashSet<Integer>();
        static final Set<Integer> liveShaders = new HashSet<Integer>();
        static final Set<Integer> livePrograms = new HashSet<Integer>();
        static final Set<Integer> liveVaos = new HashSet<Integer>();
        static int drawFbo;
        static int readFbo;
        static int currentProgram;
        static int currentVao;
        static int activeTexture;
        static int boundTex2DUnit0;
        static int samplerUnit0;
        static int matrixMode;
        static int matrixStackDepth;
        static boolean blendEnabled;
        static boolean tex2DEnabled;
        static boolean depthTest;
        static boolean cullFace;
        static boolean scissorTest;
        static boolean lighting;
        static boolean alphaTest;
        static boolean depthMask;
        static boolean[] colorMask;
        static int srcRgb;
        static int dstRgb;
        static int srcAlpha;
        static int dstAlpha;
        static int[] viewport;
        static int[] scissorBox;
        static float[] clearColor;
        static float[] currentColor;
        static float[] colorAtLastBegin;
        static boolean scissorAtLastClear;
        static boolean[] colorMaskAtLastClear;
        static boolean throwOnBegin;
        static Error errorOnBegin;
        static Throwable errorOnVertex2f;
        static Throwable errorOnEnd;
        static Throwable errorOnPopMatrix;
        static boolean armColor4fThrowOnVertex;
        static boolean throwOnColor4f;
        static Throwable throwOnDeleteProgram;
        static boolean compileSuccess;
        static boolean linkSuccess;
        static int drawArraysCalls;
        static int beginCalls;
        static int endCalls;
        static int extFboCalls;
        static int arbFboCalls;
        static int gl30FboCalls;
        static int blendFuncCalls;
        static int samplerQueries;
        static int samplerBinds;
        static int arbSamplerBinds;
        static boolean openGl14;
        static boolean openGl20;
        static boolean openGl30;
        static boolean openGl32;
        static boolean openGl33;
        static boolean openGl40;
        static boolean arbFbo;
        static boolean extFbo;
        static boolean extFboBlit;
        static boolean arbSampler;
        static boolean extDrawBuffers2;
        static boolean arbDrawBuffersBlend;
        static int maxDrawBuffers;
        static boolean[] slotBlend;
        static int[] slotSrcRgb;
        static int[] slotDstRgb;
        static int[] slotSrcAlpha;
        static int[] slotDstAlpha;
        static int extIndexedEnableCalls;
        static int extIndexedGetIntCalls;
        static int lwjgl2CoreGetIntIndexedCalls;
        static int coreBlendFuncSepiCalls;
        static int arbBlendFuncSepiCalls;
        static boolean noContext;
        static boolean throwOnGl30Fbo;
        static boolean throwOnSamplerQuery;
        static boolean throwOnCoreSamplerBind;
        static boolean throwOnIsEnabledi;
        static boolean throwOnGetIntegeri;

        static void reset() {
            nextId = 1;
            liveFbos.clear();
            liveTextures.clear();
            liveShaders.clear();
            livePrograms.clear();
            liveVaos.clear();
            drawFbo = 0;
            readFbo = 0;
            currentProgram = 0;
            currentVao = 0;
            activeTexture = VesselHudCacheBridge.GL_TEXTURE0;
            boundTex2DUnit0 = 0;
            samplerUnit0 = 0;
            matrixMode = VesselHudCacheBridge.GL_MODELVIEW;
            matrixStackDepth = 0;
            blendEnabled = false;
            tex2DEnabled = false;
            depthTest = false;
            cullFace = false;
            scissorTest = false;
            lighting = false;
            alphaTest = false;
            depthMask = true;
            colorMask = new boolean[] { true, true, true, true };
            srcRgb = VesselHudCacheBridge.GL_ONE;
            dstRgb = VesselHudCacheBridge.GL_ZERO;
            srcAlpha = VesselHudCacheBridge.GL_ONE;
            dstAlpha = VesselHudCacheBridge.GL_ZERO;
            viewport = new int[] { 0, 0, 1280, 720 };
            scissorBox = new int[] { 0, 0, 1280, 720 };
            clearColor = new float[] { 0f, 0f, 0f, 1f };
            currentColor = new float[] { 1f, 1f, 1f, 1f };
            colorAtLastBegin = new float[] { 0f, 0f, 0f, 0f };
            scissorAtLastClear = false;
            colorMaskAtLastClear = new boolean[] { false, false, false, false };
            throwOnBegin = false;
            errorOnBegin = null;
            errorOnVertex2f = null;
            errorOnEnd = null;
            errorOnPopMatrix = null;
            armColor4fThrowOnVertex = false;
            throwOnColor4f = false;
            throwOnDeleteProgram = null;
            compileSuccess = true;
            linkSuccess = true;
            drawArraysCalls = 0;
            beginCalls = 0;
            endCalls = 0;
            extFboCalls = 0;
            arbFboCalls = 0;
            gl30FboCalls = 0;
            blendFuncCalls = 0;
            samplerQueries = 0;
            samplerBinds = 0;
            arbSamplerBinds = 0;
            openGl14 = true;
            openGl20 = true;
            openGl30 = true;
            openGl32 = true;
            openGl33 = true;
            openGl40 = false;
            arbFbo = true;
            extFbo = true;
            extFboBlit = true;
            arbSampler = true;
            extDrawBuffers2 = false;
            arbDrawBuffersBlend = false;
            maxDrawBuffers = 0;
            slotBlend = new boolean[0];
            slotSrcRgb = new int[0];
            slotDstRgb = new int[0];
            slotSrcAlpha = new int[0];
            slotDstAlpha = new int[0];
            extIndexedEnableCalls = 0;
            extIndexedGetIntCalls = 0;
            lwjgl2CoreGetIntIndexedCalls = 0;
            coreBlendFuncSepiCalls = 0;
            arbBlendFuncSepiCalls = 0;
            noContext = false;
            throwOnGl30Fbo = false;
            throwOnSamplerQuery = false;
            throwOnCoreSamplerBind = false;
            throwOnIsEnabledi = false;
            throwOnGetIntegeri = false;
        }
    }

    public static final class FakeLwjgl3 {
        public static int glGenFramebuffers() {
            int id = FakeGlState.nextId++;
            FakeGlState.liveFbos.add(id);
            return id;
        }

        public static void glDeleteFramebuffers(int id) {
            if (!FakeGlState.liveFbos.remove(id)) {
                throw new AssertionError("bad FBO delete " + id);
            }
        }

        public static void glBindFramebuffer(int target, int id) {
            if (target == VesselHudCacheBridge.GL_FRAMEBUFFER) {
                FakeGlState.drawFbo = id;
                FakeGlState.readFbo = id;
            } else if (target == VesselHudCacheBridge.GL_DRAW_FRAMEBUFFER) {
                FakeGlState.drawFbo = id;
            } else {
                FakeGlState.readFbo = id;
            }
        }

        public static int glGenTextures() {
            int id = FakeGlState.nextId++;
            FakeGlState.liveTextures.add(id);
            return id;
        }

        public static void glDeleteTextures(int id) {
            if (!FakeGlState.liveTextures.remove(id)) {
                throw new AssertionError("bad tex delete " + id);
            }
        }

        public static void glBindTexture(int target, int id) {
            if (target == VesselHudCacheBridge.GL_TEXTURE_2D
                    && FakeGlState.activeTexture == VesselHudCacheBridge.GL_TEXTURE0) {
                FakeGlState.boundTex2DUnit0 = id;
            }
        }

        public static void glTexImage2D(
                int target, int level, int internalFormat, int w, int h,
                int border, int format, int type, ByteBuffer data) {
        }

        public static void glTexParameteri(int target, int pname, int param) {
        }

        public static void glFramebufferTexture2D(int target, int att, int tt, int tex, int level) {
        }

        public static int glCheckFramebufferStatus(int target) {
            return VesselHudCacheBridge.GL_FRAMEBUFFER_COMPLETE;
        }

        public static int glGetInteger(int pname) {
            switch (pname) {
                case VesselHudCacheBridge.GL_DRAW_FRAMEBUFFER_BINDING:
                    return FakeGlState.drawFbo;
                case VesselHudCacheBridge.GL_READ_FRAMEBUFFER_BINDING:
                    return FakeGlState.readFbo;
                case VesselHudCacheBridge.GL_CURRENT_PROGRAM:
                    return FakeGlState.currentProgram;
                case VesselHudCacheBridge.GL_VERTEX_ARRAY_BINDING:
                    return FakeGlState.currentVao;
                case VesselHudCacheBridge.GL_ACTIVE_TEXTURE:
                    return FakeGlState.activeTexture;
                case VesselHudCacheBridge.GL_TEXTURE_BINDING_2D:
                    return FakeGlState.boundTex2DUnit0;
                case VesselHudCacheBridge.GL_SAMPLER_BINDING:
                    FakeGlState.samplerQueries++;
                    if (FakeGlState.throwOnSamplerQuery) {
                        throw new AssertionError("GL_SAMPLER_BINDING queried without sampler support");
                    }
                    return FakeGlState.samplerUnit0;
                case VesselHudCacheBridge.GL_MATRIX_MODE:
                    return FakeGlState.matrixMode;
                case VesselHudCacheBridge.GL_MAX_DRAW_BUFFERS:
                    return FakeGlState.maxDrawBuffers;
                case VesselHudCacheBridge.GL_BLEND_SRC_RGB:
                case VesselHudCacheBridge.GL_BLEND_SRC:
                    return FakeGlState.srcRgb;
                case VesselHudCacheBridge.GL_BLEND_DST_RGB:
                case VesselHudCacheBridge.GL_BLEND_DST:
                    return FakeGlState.dstRgb;
                case VesselHudCacheBridge.GL_BLEND_SRC_ALPHA:
                    return FakeGlState.srcAlpha;
                case VesselHudCacheBridge.GL_BLEND_DST_ALPHA:
                    return FakeGlState.dstAlpha;
                default:
                    return 0;
            }
        }

        public static void glGetIntegerv(int pname, int[] out) {
            if (pname == VesselHudCacheBridge.GL_VIEWPORT) {
                System.arraycopy(FakeGlState.viewport, 0, out, 0, 4);
            } else if (pname == VesselHudCacheBridge.GL_SCISSOR_BOX) {
                System.arraycopy(FakeGlState.scissorBox, 0, out, 0, 4);
            }
        }

        public static void glGetFloatv(int pname, float[] out) {
            if (pname == VesselHudCacheBridge.GL_COLOR_CLEAR_VALUE) {
                System.arraycopy(FakeGlState.clearColor, 0, out, 0, 4);
            }
        }

        public static boolean glGetBoolean(int pname) {
            return pname == VesselHudCacheBridge.GL_DEPTH_WRITEMASK && FakeGlState.depthMask;
        }

        public static void glGetBooleanv(int pname, ByteBuffer out) {
            if (pname == VesselHudCacheBridge.GL_COLOR_WRITEMASK) {
                for (int i = 0; i < 4; i++) {
                    out.put(i, FakeGlState.colorMask[i] ? (byte) 1 : (byte) 0);
                }
            }
        }

        public static void glViewport(int x, int y, int w, int h) {
            FakeGlState.viewport[0] = x;
            FakeGlState.viewport[1] = y;
            FakeGlState.viewport[2] = w;
            FakeGlState.viewport[3] = h;
        }

        public static void glScissor(int x, int y, int w, int h) {
            FakeGlState.scissorBox[0] = x;
            FakeGlState.scissorBox[1] = y;
            FakeGlState.scissorBox[2] = w;
            FakeGlState.scissorBox[3] = h;
        }

        public static void glClearColor(float r, float g, float b, float a) {
            FakeGlState.clearColor[0] = r;
            FakeGlState.clearColor[1] = g;
            FakeGlState.clearColor[2] = b;
            FakeGlState.clearColor[3] = a;
        }

        public static void glClear(int mask) {
            FakeGlState.scissorAtLastClear = FakeGlState.scissorTest;
            System.arraycopy(FakeGlState.colorMask, 0, FakeGlState.colorMaskAtLastClear, 0, 4);
        }

        public static boolean glIsEnabled(int cap) {
            switch (cap) {
                case VesselHudCacheBridge.GL_BLEND:
                    return FakeGlState.blendEnabled;
                case VesselHudCacheBridge.GL_TEXTURE_2D:
                    return FakeGlState.tex2DEnabled;
                case VesselHudCacheBridge.GL_DEPTH_TEST:
                    return FakeGlState.depthTest;
                case VesselHudCacheBridge.GL_CULL_FACE:
                    return FakeGlState.cullFace;
                case VesselHudCacheBridge.GL_SCISSOR_TEST:
                    return FakeGlState.scissorTest;
                case VesselHudCacheBridge.GL_LIGHTING:
                    return FakeGlState.lighting;
                case VesselHudCacheBridge.GL_ALPHA_TEST:
                    return FakeGlState.alphaTest;
                default:
                    return false;
            }
        }

        public static void glEnable(int cap) {
            setCap(cap, true);
        }

        public static void glDisable(int cap) {
            setCap(cap, false);
        }

        private static void setCap(int cap, boolean on) {
            switch (cap) {
                case VesselHudCacheBridge.GL_BLEND:
                    FakeGlState.blendEnabled = on;
                    for (int i = 0; i < FakeGlState.slotBlend.length; i++) {
                        FakeGlState.slotBlend[i] = on;
                    }
                    break;
                case VesselHudCacheBridge.GL_TEXTURE_2D:
                    FakeGlState.tex2DEnabled = on;
                    break;
                case VesselHudCacheBridge.GL_DEPTH_TEST:
                    FakeGlState.depthTest = on;
                    break;
                case VesselHudCacheBridge.GL_CULL_FACE:
                    FakeGlState.cullFace = on;
                    break;
                case VesselHudCacheBridge.GL_SCISSOR_TEST:
                    FakeGlState.scissorTest = on;
                    break;
                case VesselHudCacheBridge.GL_LIGHTING:
                    FakeGlState.lighting = on;
                    break;
                case VesselHudCacheBridge.GL_ALPHA_TEST:
                    FakeGlState.alphaTest = on;
                    break;
                default:
                    break;
            }
        }

        public static void glDepthMask(boolean flag) {
            FakeGlState.depthMask = flag;
        }

        public static void glColorMask(boolean r, boolean g, boolean b, boolean a) {
            FakeGlState.colorMask[0] = r;
            FakeGlState.colorMask[1] = g;
            FakeGlState.colorMask[2] = b;
            FakeGlState.colorMask[3] = a;
        }

        public static void glDrawArrays(int mode, int first, int count) {
            if (mode != VesselHudCacheBridge.GL_TRIANGLES || first != 0 || count != 3) {
                throw new AssertionError("Expected fullscreen triangle draw");
            }
            FakeGlState.drawArraysCalls++;
        }

        public static void glActiveTexture(int tex) {
            FakeGlState.activeTexture = tex;
        }

        public static void glBlendFuncSeparate(int sr, int dr, int sa, int da) {
            FakeGlState.srcRgb = sr;
            FakeGlState.dstRgb = dr;
            FakeGlState.srcAlpha = sa;
            FakeGlState.dstAlpha = da;
            for (int i = 0; i < FakeGlState.slotSrcRgb.length; i++) {
                FakeGlState.slotSrcRgb[i] = sr;
                FakeGlState.slotDstRgb[i] = dr;
                FakeGlState.slotSrcAlpha[i] = sa;
                FakeGlState.slotDstAlpha[i] = da;
            }
        }

        public static int glCreateShader(int type) {
            int id = FakeGlState.nextId++;
            FakeGlState.liveShaders.add(id);
            return id;
        }

        public static void glShaderSource(int shader, CharSequence src) {
        }

        public static void glCompileShader(int shader) {
        }

        public static int glGetShaderi(int shader, int pname) {
            return FakeGlState.compileSuccess ? VesselHudCacheBridge.GL_TRUE : VesselHudCacheBridge.GL_FALSE;
        }

        public static String glGetShaderInfoLog(int shader) {
            return FakeGlState.compileSuccess ? "" : "mock compile error";
        }

        public static void glDeleteShader(int shader) {
            if (!FakeGlState.liveShaders.remove(shader)) {
                throw new AssertionError("bad shader delete " + shader);
            }
        }

        public static int glCreateProgram() {
            int id = FakeGlState.nextId++;
            FakeGlState.livePrograms.add(id);
            return id;
        }

        public static void glAttachShader(int prog, int shader) {
        }

        public static void glLinkProgram(int prog) {
        }

        public static int glGetProgrami(int prog, int pname) {
            return FakeGlState.linkSuccess ? VesselHudCacheBridge.GL_TRUE : VesselHudCacheBridge.GL_FALSE;
        }

        public static String glGetProgramInfoLog(int prog) {
            return FakeGlState.linkSuccess ? "" : "mock link error";
        }

        public static void glDeleteProgram(int prog) {
            if (!FakeGlState.livePrograms.remove(prog)) {
                throw new AssertionError("bad program delete " + prog);
            }
            if (FakeGlState.throwOnDeleteProgram != null) {
                Throwable t = FakeGlState.throwOnDeleteProgram;
                if (t instanceof Error) {
                    throw (Error) t;
                }
                throw (RuntimeException) t;
            }
        }

        public static void glUseProgram(int prog) {
            FakeGlState.currentProgram = prog;
        }

        public static int glGetUniformLocation(int prog, CharSequence name) {
            return "uHudTex".equals(name.toString()) ? 0 : -1;
        }

        public static void glUniform1i(int loc, int v) {
        }

        public static int glGenVertexArrays() {
            int id = FakeGlState.nextId++;
            FakeGlState.liveVaos.add(id);
            return id;
        }

        public static void glDeleteVertexArrays(int vao) {
            if (!FakeGlState.liveVaos.remove(vao)) {
                throw new AssertionError("bad VAO delete " + vao);
            }
        }

        public static void glBindVertexArray(int vao) {
            FakeGlState.currentVao = vao;
        }

        public static void glBindSampler(int unit, int sampler) {
            FakeGlState.samplerBinds++;
            if (FakeGlState.throwOnCoreSamplerBind) {
                throw new AssertionError("GL33.glBindSampler invoked without OpenGL33 support");
            }
            if (unit == 0) {
                FakeGlState.samplerUnit0 = sampler;
            }
        }
    }

    public static final class FakeLwjgl2 {
        public static int glGenTextures() {
            return FakeLwjgl3.glGenTextures();
        }

        public static void glDeleteTextures(int id) {
            FakeLwjgl3.glDeleteTextures(id);
        }

        public static void glBindTexture(int target, int id) {
            FakeLwjgl3.glBindTexture(target, id);
        }

        public static void glTexImage2D(
                int target, int level, int internalFormat, int w, int h,
                int border, int format, int type, ByteBuffer data) {
        }

        public static void glTexParameteri(int target, int pname, int param) {
        }

        public static int glGetInteger(int pname) {
            return FakeLwjgl3.glGetInteger(pname);
        }

        public static void glGetInteger(int pname, IntBuffer out) {
            if (pname == VesselHudCacheBridge.GL_VIEWPORT) {
                for (int i = 0; i < 4; i++) {
                    out.put(i, FakeGlState.viewport[i]);
                }
            } else if (pname == VesselHudCacheBridge.GL_SCISSOR_BOX) {
                for (int i = 0; i < 4; i++) {
                    out.put(i, FakeGlState.scissorBox[i]);
                }
            }
        }

        public static void glGetFloat(int pname, FloatBuffer out) {
            if (pname == VesselHudCacheBridge.GL_COLOR_CLEAR_VALUE) {
                for (int i = 0; i < 4; i++) {
                    out.put(i, FakeGlState.clearColor[i]);
                }
            } else if (pname == VesselHudCacheBridge.GL_CURRENT_COLOR) {
                for (int i = 0; i < 4; i++) {
                    out.put(i, FakeGlState.currentColor[i]);
                }
            }
        }

        public static boolean glGetBoolean(int pname) {
            return FakeLwjgl3.glGetBoolean(pname);
        }

        public static void glGetBoolean(int pname, ByteBuffer out) {
            FakeLwjgl3.glGetBooleanv(pname, out);
        }

        public static void glViewport(int x, int y, int w, int h) {
            FakeLwjgl3.glViewport(x, y, w, h);
        }

        public static void glScissor(int x, int y, int w, int h) {
            FakeLwjgl3.glScissor(x, y, w, h);
        }

        public static void glClearColor(float r, float g, float b, float a) {
            FakeLwjgl3.glClearColor(r, g, b, a);
        }

        public static void glClear(int mask) {
            FakeLwjgl3.glClear(mask);
        }

        public static boolean glIsEnabled(int cap) {
            return FakeLwjgl3.glIsEnabled(cap);
        }

        public static void glEnable(int cap) {
            FakeLwjgl3.glEnable(cap);
        }

        public static void glDisable(int cap) {
            FakeLwjgl3.glDisable(cap);
        }

        public static void glDepthMask(boolean flag) {
            FakeLwjgl3.glDepthMask(flag);
        }

        public static void glColorMask(boolean r, boolean g, boolean b, boolean a) {
            FakeLwjgl3.glColorMask(r, g, b, a);
        }

        public static void glBlendFunc(int s, int d) {
            FakeGlState.blendFuncCalls++;
            FakeGlState.srcRgb = s;
            FakeGlState.dstRgb = d;
            FakeGlState.srcAlpha = s;
            FakeGlState.dstAlpha = d;
        }

        public static void glBlendFuncSeparate(int sr, int dr, int sa, int da) {
            FakeLwjgl3.glBlendFuncSeparate(sr, dr, sa, da);
        }

        public static void glActiveTexture(int tex) {
            FakeLwjgl3.glActiveTexture(tex);
        }

        public static void glUseProgram(int prog) {
            FakeLwjgl3.glUseProgram(prog);
        }

        public static void glMatrixMode(int mode) {
            FakeGlState.matrixMode = mode;
        }

        public static void glPushMatrix() {
            FakeGlState.matrixStackDepth++;
        }

        public static void glPopMatrix() {
            FakeGlState.matrixStackDepth--;
            if (FakeGlState.errorOnPopMatrix != null) {
                throw rethrowTest(FakeGlState.errorOnPopMatrix);
            }
        }

        public static void glLoadIdentity() {
        }

        public static void glColor4f(float r, float g, float b, float a) {
            if (FakeGlState.throwOnColor4f) {
                throw new IllegalStateException("Injected glColor4f restore failure");
            }
            FakeGlState.currentColor[0] = r;
            FakeGlState.currentColor[1] = g;
            FakeGlState.currentColor[2] = b;
            FakeGlState.currentColor[3] = a;
        }

        public static void glBegin(int mode) {
            System.arraycopy(FakeGlState.currentColor, 0, FakeGlState.colorAtLastBegin, 0, 4);
            if (FakeGlState.errorOnBegin != null) {
                FakeGlState.throwOnColor4f = true;
                throw FakeGlState.errorOnBegin;
            }
            if (FakeGlState.throwOnBegin) {
                throw new IllegalStateException("Injected glBegin failure");
            }
            FakeGlState.beginCalls++;
        }

        public static void glEnd() {
            FakeGlState.endCalls++;
            if (FakeGlState.errorOnEnd != null) {
                throw rethrowTest(FakeGlState.errorOnEnd);
            }
        }

        public static void glTexCoord2f(float u, float v) {
        }

        public static void glVertex2f(float x, float y) {
            if (FakeGlState.armColor4fThrowOnVertex) {
                FakeGlState.throwOnColor4f = true;
            }
            if (FakeGlState.errorOnVertex2f != null) {
                throw rethrowTest(FakeGlState.errorOnVertex2f);
            }
        }

        private static RuntimeException rethrowTest(Throwable t) {
            if (t instanceof Error) {
                throw (Error) t;
            }
            if (t instanceof RuntimeException) {
                throw (RuntimeException) t;
            }
            throw new AssertionError("unexpected checked throwable in FakeLwjgl2", t);
        }
    }

    public static final class FakeLwjgl2Gl30 {
        public static int glGenFramebuffers() {
            FakeGlState.gl30FboCalls++;
            if (FakeGlState.throwOnGl30Fbo) {
                throw new IllegalStateException("Function is not supported: GL30.glGenFramebuffers");
            }
            return FakeLwjgl3.glGenFramebuffers();
        }

        public static void glDeleteFramebuffers(int id) {
            if (FakeGlState.throwOnGl30Fbo) {
                throw new IllegalStateException("Function is not supported: GL30.glDeleteFramebuffers");
            }
            FakeLwjgl3.glDeleteFramebuffers(id);
        }

        public static void glBindFramebuffer(int target, int id) {
            if (FakeGlState.throwOnGl30Fbo) {
                throw new IllegalStateException("Function is not supported: GL30.glBindFramebuffer");
            }
            FakeLwjgl3.glBindFramebuffer(target, id);
        }

        public static void glFramebufferTexture2D(int target, int att, int tt, int tex, int level) {
            if (FakeGlState.throwOnGl30Fbo) {
                throw new IllegalStateException("Function is not supported: GL30.glFramebufferTexture2D");
            }
        }

        public static int glCheckFramebufferStatus(int target) {
            if (FakeGlState.throwOnGl30Fbo) {
                throw new IllegalStateException("Function is not supported: GL30.glCheckFramebufferStatus");
            }
            return VesselHudCacheBridge.GL_FRAMEBUFFER_COMPLETE;
        }
    }

    public static final class FakeLwjgl2Arb {
        public static int glGenFramebuffers() {
            FakeGlState.arbFboCalls++;
            return FakeLwjgl3.glGenFramebuffers();
        }

        public static void glDeleteFramebuffers(int id) {
            FakeLwjgl3.glDeleteFramebuffers(id);
        }

        public static void glBindFramebuffer(int target, int id) {
            FakeLwjgl3.glBindFramebuffer(target, id);
        }

        public static void glFramebufferTexture2D(int target, int att, int tt, int tex, int level) {
        }

        public static int glCheckFramebufferStatus(int target) {
            return VesselHudCacheBridge.GL_FRAMEBUFFER_COMPLETE;
        }
    }

    public static final class FakeLwjgl2Ext {
        public static int glGenFramebuffersEXT() {
            FakeGlState.extFboCalls++;
            return FakeLwjgl3.glGenFramebuffers();
        }

        public static void glDeleteFramebuffersEXT(int id) {
            FakeLwjgl3.glDeleteFramebuffers(id);
        }

        public static void glBindFramebufferEXT(int target, int id) {
            FakeLwjgl3.glBindFramebuffer(target, id);
        }

        public static void glFramebufferTexture2DEXT(int target, int att, int tt, int tex, int level) {
        }

        public static int glCheckFramebufferStatusEXT(int target) {
            return VesselHudCacheBridge.GL_FRAMEBUFFER_COMPLETE;
        }
    }

    public static final class FakeLwjgl3ArbSampler {
        public static void glBindSampler(int unit, int sampler) {
            FakeGlState.arbSamplerBinds++;
            if (unit == 0) {
                FakeGlState.samplerUnit0 = sampler;
            }
        }
    }

    public static final class FakeCapabilities {
        public final boolean OpenGL14;
        public final boolean OpenGL20;
        public final boolean OpenGL30;
        public final boolean OpenGL32;
        public final boolean OpenGL33;
        public final boolean OpenGL40;
        public final boolean GL_ARB_framebuffer_object;
        public final boolean GL_EXT_framebuffer_object;
        public final boolean GL_EXT_framebuffer_blit;
        public final boolean GL_ARB_sampler_objects;
        public final boolean GL_EXT_draw_buffers2;
        public final boolean GL_ARB_draw_buffers_blend;

        FakeCapabilities() {
            this.OpenGL14 = FakeGlState.openGl14;
            this.OpenGL20 = FakeGlState.openGl20;
            this.OpenGL30 = FakeGlState.openGl30;
            this.OpenGL32 = FakeGlState.openGl32;
            this.OpenGL33 = FakeGlState.openGl33;
            this.OpenGL40 = FakeGlState.openGl40;
            this.GL_ARB_framebuffer_object = FakeGlState.arbFbo;
            this.GL_EXT_framebuffer_object = FakeGlState.extFbo;
            this.GL_EXT_framebuffer_blit = FakeGlState.extFboBlit;
            this.GL_ARB_sampler_objects = FakeGlState.arbSampler;
            this.GL_EXT_draw_buffers2 = FakeGlState.extDrawBuffers2;
            this.GL_ARB_draw_buffers_blend = FakeGlState.arbDrawBuffersBlend;
        }
    }

    public static final class FakeLwjgl3Gl30Indexed {
        public static int glGenFramebuffers() { return FakeLwjgl3.glGenFramebuffers(); }
        public static void glDeleteFramebuffers(int id) { FakeLwjgl3.glDeleteFramebuffers(id); }
        public static void glBindFramebuffer(int target, int id) { FakeLwjgl3.glBindFramebuffer(target, id); }
        public static void glFramebufferTexture2D(int t, int a, int tt, int tex, int lvl) {
            FakeLwjgl3.glFramebufferTexture2D(t, a, tt, tex, lvl);
        }
        public static int glCheckFramebufferStatus(int t) { return FakeLwjgl3.glCheckFramebufferStatus(t); }
        public static int glGenVertexArrays() { return FakeLwjgl3.glGenVertexArrays(); }
        public static void glDeleteVertexArrays(int vao) { FakeLwjgl3.glDeleteVertexArrays(vao); }
        public static void glBindVertexArray(int vao) { FakeLwjgl3.glBindVertexArray(vao); }
        public static boolean glIsEnabledi(int cap, int idx) {
            if (FakeGlState.throwOnIsEnabledi) {
                throw new IllegalStateException("glIsEnabledi boom " + idx);
            }
            return cap == VesselHudCacheBridge.GL_BLEND && FakeGlState.slotBlend[idx];
        }
        public static void glEnablei(int cap, int idx) {
            if (cap == VesselHudCacheBridge.GL_BLEND) {
                FakeGlState.slotBlend[idx] = true;
                if (idx == 0) { FakeGlState.blendEnabled = true; }
            }
        }
        public static void glDisablei(int cap, int idx) {
            if (cap == VesselHudCacheBridge.GL_BLEND) {
                FakeGlState.slotBlend[idx] = false;
                if (idx == 0) { FakeGlState.blendEnabled = false; }
            }
        }
        public static int glGetIntegeri(int pname, int idx) {
            if (FakeGlState.throwOnGetIntegeri) {
                throw new IllegalStateException("glGetIntegeri boom " + idx);
            }
            switch (pname) {
                case VesselHudCacheBridge.GL_BLEND_SRC_RGB: return FakeGlState.slotSrcRgb[idx];
                case VesselHudCacheBridge.GL_BLEND_DST_RGB: return FakeGlState.slotDstRgb[idx];
                case VesselHudCacheBridge.GL_BLEND_SRC_ALPHA: return FakeGlState.slotSrcAlpha[idx];
                case VesselHudCacheBridge.GL_BLEND_DST_ALPHA: return FakeGlState.slotDstAlpha[idx];
                default: return 0;
            }
        }
    }

    public static final class FakeLwjgl2Gl30Indexed {
        public static int glGenFramebuffers() { return FakeLwjgl3.glGenFramebuffers(); }
        public static void glDeleteFramebuffers(int id) { FakeLwjgl3.glDeleteFramebuffers(id); }
        public static void glBindFramebuffer(int target, int id) { FakeLwjgl3.glBindFramebuffer(target, id); }
        public static void glFramebufferTexture2D(int t, int a, int tt, int tex, int lvl) {
            FakeLwjgl3.glFramebufferTexture2D(t, a, tt, tex, lvl);
        }
        public static int glCheckFramebufferStatus(int t) { return FakeLwjgl3.glCheckFramebufferStatus(t); }
        public static boolean glIsEnabledi(int cap, int idx) { return FakeLwjgl3Gl30Indexed.glIsEnabledi(cap, idx); }
        public static void glEnablei(int cap, int idx) { FakeLwjgl3Gl30Indexed.glEnablei(cap, idx); }
        public static void glDisablei(int cap, int idx) { FakeLwjgl3Gl30Indexed.glDisablei(cap, idx); }
        public static int glGetInteger(int pname, int idx) {
            FakeGlState.lwjgl2CoreGetIntIndexedCalls++;
            return FakeLwjgl3Gl30Indexed.glGetIntegeri(pname, idx);
        }
    }

    public static final class FakeExtDrawBuffers2 {
        public static boolean glIsEnabledIndexedEXT(int cap, int idx) {
            FakeGlState.extIndexedEnableCalls++;
            return FakeLwjgl3Gl30Indexed.glIsEnabledi(cap, idx);
        }
        public static void glEnableIndexedEXT(int cap, int idx) {
            FakeGlState.extIndexedEnableCalls++;
            FakeLwjgl3Gl30Indexed.glEnablei(cap, idx);
        }
        public static void glDisableIndexedEXT(int cap, int idx) {
            FakeGlState.extIndexedEnableCalls++;
            FakeLwjgl3Gl30Indexed.glDisablei(cap, idx);
        }
        public static int glGetIntegerIndexedEXT(int pname, int idx) {
            FakeGlState.extIndexedGetIntCalls++;
            return FakeLwjgl3Gl30Indexed.glGetIntegeri(pname, idx);
        }
    }

    public static final class FakeGl40 {
        public static void glBlendFuncSeparatei(int buf, int sr, int dr, int sa, int da) {
            FakeGlState.coreBlendFuncSepiCalls++;
            FakeGlState.slotSrcRgb[buf] = sr;
            FakeGlState.slotDstRgb[buf] = dr;
            FakeGlState.slotSrcAlpha[buf] = sa;
            FakeGlState.slotDstAlpha[buf] = da;
            if (buf == 0) {
                FakeGlState.srcRgb = sr;
                FakeGlState.dstRgb = dr;
                FakeGlState.srcAlpha = sa;
                FakeGlState.dstAlpha = da;
            }
        }
    }

    public static final class FakeArbDrawBuffersBlend {
        public static void glBlendFuncSeparateiARB(int buf, int sr, int dr, int sa, int da) {
            FakeGlState.arbBlendFuncSepiCalls++;
            FakeGlState.slotSrcRgb[buf] = sr;
            FakeGlState.slotDstRgb[buf] = dr;
            FakeGlState.slotSrcAlpha[buf] = sa;
            FakeGlState.slotDstAlpha[buf] = da;
            if (buf == 0) {
                FakeGlState.srcRgb = sr;
                FakeGlState.dstRgb = dr;
                FakeGlState.srcAlpha = sa;
                FakeGlState.dstAlpha = da;
            }
        }
    }

    public static final class FakeCapabilitiesNoGl32 {
        public final boolean OpenGL30 = true;
    }

    public static final class FakeLwjgl3GlNoGl32 {
        public static FakeCapabilitiesNoGl32 getCapabilities() {
            return new FakeCapabilitiesNoGl32();
        }
    }

    public static final class FakeLwjgl3Gl {
        public static FakeCapabilities getCapabilities() {
            if (FakeGlState.noContext) {
                throw new IllegalStateException("No OpenGL context current in the current thread");
            }
            return new FakeCapabilities();
        }
    }

    public static final class FakeLwjgl2Context {
        public static FakeCapabilities getCapabilities() {
            if (FakeGlState.noContext) {
                throw new RuntimeException("No OpenGL context found in the current thread");
            }
            return new FakeCapabilities();
        }
    }

    public static final class FakeBatchGl {
        static int nextVao;
        static int nextVbo;
        static int boundVao;
        static int boundVbo;
        static int genCalls;
        static int drawCalls;
        static int binderCalls;
        static boolean binderSawBoundObjects;
        static boolean drawSawBinder;

        static void reset() {
            nextVao = 10;
            nextVbo = 20;
            boundVao = 7;
            boundVbo = 8;
            genCalls = 0;
            drawCalls = 0;
            binderCalls = 0;
            binderSawBoundObjects = false;
            drawSawBinder = false;
        }

        public static int glGenVertexArrays() {
            genCalls++;
            return nextVao++;
        }

        public static void glDeleteVertexArrays(int vao) {
        }

        public static void glBindVertexArray(int vao) {
            boundVao = vao;
        }

        public static int glGenBuffers() {
            genCalls++;
            return nextVbo++;
        }

        public static void glDeleteBuffers(int buf) {
        }

        public static void glBindBuffer(int target, int buf) {
            if (target == VesselImmediateBatcher.StreamingVboFlushSink.GL_ARRAY_BUFFER) {
                boundVbo = buf;
            }
        }

        public static void glBufferData(int target, long size, int usage) {
        }

        public static void glBufferSubData(int target, long offset, ByteBuffer data) {
        }

        public static void glDrawArrays(int mode, int first, int count) {
            drawCalls++;
            if (binderCalls > 0) {
                drawSawBinder = true;
            }
        }

        public static int glGetInteger(int pname) {
            if (pname == VesselImmediateBatcher.StreamingVboFlushSink.GL_VERTEX_ARRAY_BINDING) {
                return boundVao;
            }
            if (pname == VesselImmediateBatcher.StreamingVboFlushSink.GL_ARRAY_BUFFER_BINDING) {
                return boundVbo;
            }
            return 0;
        }
    }

    private static void testLwjgl2CapabilitySelectionAndSplitFboBypass() {
        HostDiagRing diag = new HostDiagRing();
        HudStateKey key = sampleKey();

        // 1. EXT-only with blit: GL30 Java class exists (and throws), must select EXTFramebufferObject.
        FakeGlState.reset();
        FakeGlState.openGl30 = false;
        FakeGlState.arbFbo = false;
        FakeGlState.extFbo = true;
        FakeGlState.extFboBlit = true;
        FakeGlState.throwOnGl30Fbo = true;
        Lwjgl2HudGl glExt = Lwjgl2HudGl.bindFromClasses(
                FakeLwjgl2.class, FakeLwjgl2.class, FakeLwjgl2.class, FakeLwjgl2.class,
                FakeLwjgl2Gl30.class, FakeLwjgl2Arb.class, FakeLwjgl2Ext.class,
                FakeLwjgl2Context.class, diag);
        check(glExt != null, "L2 EXT+blit bound when GL30 is unsupported");
        check(glExt.isSupported(), "L2 EXT+blit reports supported");
        VesselHudCacheBridge bExt = new VesselHudCacheBridge(diag);
        AtomicInteger draws = new AtomicInteger();
        check(bExt.executeHud(key, glExt, draws::incrementAndGet) == Outcome.CACHE_MISS, "L2 EXT+blit miss");
        checkEq(1, FakeGlState.extFboCalls, "L2 EXT+blit invoked EXT FBO");
        checkEq(0, FakeGlState.gl30FboCalls, "L2 EXT+blit never invoked GL30 FBO");
        bExt.destroy(glExt);

        // 2. EXT-only WITHOUT blit: no split read/draw FBO support -> bind returns null when context is current.
        FakeGlState.reset();
        FakeGlState.openGl30 = false;
        FakeGlState.arbFbo = false;
        FakeGlState.extFbo = true;
        FakeGlState.extFboBlit = false;
        FakeGlState.throwOnGl30Fbo = true;
        check(Lwjgl2HudGl.bindFromClasses(
                FakeLwjgl2.class, FakeLwjgl2.class, FakeLwjgl2.class, FakeLwjgl2.class,
                FakeLwjgl2Gl30.class, FakeLwjgl2Arb.class, FakeLwjgl2Ext.class,
                FakeLwjgl2Context.class, diag) == null,
                "L2 EXT without blit returns null when context is current");

        // 3. Deferred context: bind with no current context, then executeHud on EXT-without-blit bypasses cleanly.
        FakeGlState.reset();
        FakeGlState.noContext = true;
        Lwjgl2HudGl deferred = Lwjgl2HudGl.bindFromClasses(
                FakeLwjgl2.class, FakeLwjgl2.class, FakeLwjgl2.class, FakeLwjgl2.class,
                FakeLwjgl2Gl30.class, FakeLwjgl2Arb.class, FakeLwjgl2Ext.class,
                FakeLwjgl2Context.class, diag);
        check(deferred != null, "L2 deferred bind succeeds before context exists");
        check(!deferred.isSupported(), "L2 deferred reports unsupported without context");
        FakeGlState.noContext = false;
        FakeGlState.openGl30 = false;
        FakeGlState.arbFbo = false;
        FakeGlState.extFbo = true;
        FakeGlState.extFboBlit = false;
        FakeGlState.throwOnGl30Fbo = true;
        VesselHudCacheBridge bBypass = new VesselHudCacheBridge(diag);
        check(bBypass.bypassReason(key, deferred) == BypassReason.GL_UNAVAILABLE,
                "L2 EXT without blit reports GL_UNAVAILABLE bypass reason");
        draws.set(0);
        check(bBypass.executeHud(key, deferred, draws::incrementAndGet) == Outcome.BYPASSED,
                "L2 EXT without blit bypasses HUD cache");
        checkEq(1, draws.get(), "L2 bypass still draws vanilla HUD");
        checkEq(0, FakeGlState.gl30FboCalls, "L2 bypass never invoked GL30");
        checkEq(0, FakeGlState.extFboCalls, "L2 bypass never invoked EXT");

        // 4. ARB_framebuffer_object without OpenGL30 selects ARB bundle instead of GL30.
        FakeGlState.reset();
        FakeGlState.openGl30 = false;
        FakeGlState.arbFbo = true;
        FakeGlState.extFbo = true;
        FakeGlState.extFboBlit = false;
        FakeGlState.throwOnGl30Fbo = true;
        Lwjgl2HudGl glArb = Lwjgl2HudGl.bindFromClasses(
                FakeLwjgl2.class, FakeLwjgl2.class, FakeLwjgl2.class, FakeLwjgl2.class,
                FakeLwjgl2Gl30.class, FakeLwjgl2Arb.class, FakeLwjgl2Ext.class,
                FakeLwjgl2Context.class, diag);
        check(glArb != null, "L2 ARB FBO bound without OpenGL30");
        VesselHudCacheBridge bArb = new VesselHudCacheBridge(diag);
        check(bArb.executeHud(key, glArb, () -> {}) == Outcome.CACHE_MISS, "L2 ARB miss");
        checkEq(1, FakeGlState.arbFboCalls, "L2 ARB invoked ARBFramebufferObject");
        checkEq(0, FakeGlState.gl30FboCalls, "L2 ARB never invoked GL30");
        bArb.destroy(glArb);

        // 5. Missing GLContext returns null (fail closed).
        FakeGlState.reset();
        check(Lwjgl2HudGl.bindFromClasses(
                FakeLwjgl2.class, FakeLwjgl2.class, FakeLwjgl2.class, FakeLwjgl2.class,
                FakeLwjgl2Gl30.class, null, null, null, diag) == null,
                "L2 without GLContext returns null");
    }

    private static void testLwjgl3CapabilitySelectionAndSamplerSkip() {
        HostDiagRing diag = new HostDiagRing();
        HudStateKey key = sampleKey();

        // 1. GL 3.2 without sampler objects: skips GL_SAMPLER_BINDING query and glBindSampler.
        FakeGlState.reset();
        FakeGlState.openGl30 = true;
        FakeGlState.openGl32 = true;
        FakeGlState.openGl33 = false;
        FakeGlState.arbSampler = false;
        FakeGlState.throwOnSamplerQuery = true;
        FakeGlState.throwOnCoreSamplerBind = true;
        Lwjgl3HudGl gl32 = Lwjgl3HudGl.bindFromClasses(
                FakeLwjgl3.class, FakeLwjgl3.class, FakeLwjgl3.class,
                FakeLwjgl3.class, FakeLwjgl3.class, FakeLwjgl3.class,
                FakeLwjgl3ArbSampler.class, FakeLwjgl3Gl.class, diag);
        check(gl32 != null, "L3 binds on GL 3.2 without sampler objects");
        VesselHudCacheBridge b32 = new VesselHudCacheBridge(diag);
        check(b32.executeHud(key, gl32, () -> {}) == Outcome.CACHE_MISS, "L3 GL 3.2 miss");
        checkEq(0, FakeGlState.samplerQueries, "L3 GL 3.2 skipped GL_SAMPLER_BINDING query");
        checkEq(0, FakeGlState.samplerBinds, "L3 GL 3.2 skipped GL33.glBindSampler");
        checkEq(0, FakeGlState.arbSamplerBinds, "L3 GL 3.2 skipped ARB glBindSampler");
        b32.destroy(gl32);

        // 2. GL 3.2 with GL_ARB_sampler_objects: uses ARBSamplerObjects, not GL33.
        FakeGlState.reset();
        FakeGlState.openGl30 = true;
        FakeGlState.openGl32 = true;
        FakeGlState.openGl33 = false;
        FakeGlState.arbSampler = true;
        FakeGlState.samplerUnit0 = 13;
        FakeGlState.throwOnCoreSamplerBind = true;
        Lwjgl3HudGl glArb = Lwjgl3HudGl.bindFromClasses(
                FakeLwjgl3.class, FakeLwjgl3.class, FakeLwjgl3.class,
                FakeLwjgl3.class, FakeLwjgl3.class, FakeLwjgl3.class,
                FakeLwjgl3ArbSampler.class, FakeLwjgl3Gl.class, diag);
        check(glArb != null, "L3 binds on GL 3.2 with ARB_sampler_objects");
        VesselHudCacheBridge bArb = new VesselHudCacheBridge(diag);
        check(bArb.executeHud(key, glArb, () -> {}) == Outcome.CACHE_MISS, "L3 ARB sampler miss");
        checkEq(1, FakeGlState.samplerQueries, "L3 ARB sampler queried GL_SAMPLER_BINDING");
        checkEq(0, FakeGlState.samplerBinds, "L3 ARB sampler never called GL33.glBindSampler");
        checkEq(2, FakeGlState.arbSamplerBinds, "L3 ARB sampler unbound and restored via ARB");
        checkEq(13, FakeGlState.samplerUnit0, "L3 ARB sampler restored previous sampler");
        bArb.destroy(glArb);

        // 3. GL < 3.0: bind returns null when context is current, and deferred instance bypasses.
        FakeGlState.reset();
        FakeGlState.openGl30 = false;
        FakeGlState.openGl32 = false;
        FakeGlState.openGl33 = false;
        check(Lwjgl3HudGl.bindFromClasses(
                FakeLwjgl3.class, FakeLwjgl3.class, FakeLwjgl3.class,
                FakeLwjgl3.class, FakeLwjgl3.class, FakeLwjgl3.class,
                null, FakeLwjgl3Gl.class, diag) == null,
                "L3 returns null without OpenGL30/OpenGL32 when context is current");

        FakeGlState.reset();
        FakeGlState.noContext = true;
        Lwjgl3HudGl deferred = Lwjgl3HudGl.bindFromClasses(
                FakeLwjgl3.class, FakeLwjgl3.class, FakeLwjgl3.class,
                FakeLwjgl3.class, FakeLwjgl3.class, FakeLwjgl3.class,
                null, FakeLwjgl3Gl.class, diag);
        check(deferred != null, "L3 deferred bind succeeds before context exists");
        FakeGlState.noContext = false;
        FakeGlState.openGl30 = false;
        FakeGlState.openGl32 = false;
        FakeGlState.openGl33 = false;
        VesselHudCacheBridge bBypass = new VesselHudCacheBridge(diag);
        AtomicInteger draws = new AtomicInteger();
        check(bBypass.executeHud(key, deferred, draws::incrementAndGet) == Outcome.BYPASSED,
                "L3 deferred bypasses without OpenGL30/OpenGL32");
        checkEq(1, draws.get(), "L3 deferred bypass draws vanilla HUD");

        // 4. GL 3.0/3.1 (OpenGL30 without OpenGL32): lacks GLSL 1.50 core; reject bind and bypass deferred.
        FakeGlState.reset();
        FakeGlState.openGl30 = true;
        FakeGlState.openGl32 = false;
        FakeGlState.openGl33 = false;
        check(Lwjgl3HudGl.bindFromClasses(
                FakeLwjgl3.class, FakeLwjgl3.class, FakeLwjgl3.class,
                FakeLwjgl3.class, FakeLwjgl3.class, FakeLwjgl3.class,
                null, FakeLwjgl3Gl.class, diag) == null,
                "L3 returns null on GL 3.0/3.1 without OpenGL32");

        FakeGlState.reset();
        FakeGlState.noContext = true;
        Lwjgl3HudGl deferred31 = Lwjgl3HudGl.bindFromClasses(
                FakeLwjgl3.class, FakeLwjgl3.class, FakeLwjgl3.class,
                FakeLwjgl3.class, FakeLwjgl3.class, FakeLwjgl3.class,
                null, FakeLwjgl3Gl.class, diag);
        check(deferred31 != null, "L3 deferred bind succeeds before GL 3.1 context exists");
        FakeGlState.noContext = false;
        FakeGlState.openGl30 = true;
        FakeGlState.openGl32 = false;
        FakeGlState.openGl33 = false;
        FakeGlState.compileSuccess = false;
        check(!deferred31.isSupported(), "L3 deferred reports unsupported on GL 3.1 without OpenGL32");
        VesselHudCacheBridge b31 = new VesselHudCacheBridge(diag);
        AtomicInteger draws31 = new AtomicInteger();
        check(b31.executeHud(key, deferred31, draws31::incrementAndGet) == Outcome.BYPASSED,
                "L3 deferred bypasses on GL 3.1 before compiling shader");
        checkEq(1, draws31.get(), "L3 GL 3.1 bypass draws vanilla HUD directly");
        check(FakeGlState.liveFbos.isEmpty() && FakeGlState.liveTextures.isEmpty()
                && FakeGlState.liveShaders.isEmpty() && FakeGlState.drawArraysCalls == 0,
                "L3 GL 3.1 bypass allocates no offscreen FBO or shader");
        FakeGlState.openGl32 = true;
        FakeGlState.compileSuccess = true;
        check(deferred31.isSupported(), "L3 deferred reports supported once OpenGL32 context is current");
        check(b31.executeHud(key, deferred31, () -> {}) == Outcome.CACHE_MISS,
                "L3 deferred caches on GL 3.2 context");
        b31.destroy(deferred31);

        // 5. Missing OpenGL32 field or missing GL capability class returns null (fail closed).
        FakeGlState.reset();
        check(Lwjgl3HudGl.bindFromClasses(
                FakeLwjgl3.class, FakeLwjgl3.class, FakeLwjgl3.class,
                FakeLwjgl3.class, FakeLwjgl3.class, null, null, FakeLwjgl3GlNoGl32.class, diag) == null,
                "L3 without OpenGL32 capability field returns null");
        check(Lwjgl3HudGl.bindFromClasses(
                FakeLwjgl3.class, FakeLwjgl3.class, FakeLwjgl3.class,
                FakeLwjgl3.class, FakeLwjgl3.class, null, null, null, diag) == null,
                "L3 without GL class returns null");
    }

    private static void testScissorBoxSavedAndRestoredOnCacheMiss() {
        HostDiagRing diag = new HostDiagRing();
        HudStateKey key = sampleKey();
        int[] boxA = new int[] { 10, 20, 300, 200 };

        // 1. MockHudGl: enabled with A -> callback sets B and disables -> restored to enabled with A.
        MockHudGl mock = new MockHudGl();
        mock.scissorEnabled = true;
        mock.scissor(10, 20, 300, 200);
        VesselHudCacheBridge bMock = new VesselHudCacheBridge(diag);
        check(bMock.executeHud(key, mock, () -> {
            mock.scissor(1, 2, 3, 4);
            mock.disable(VesselHudCacheBridge.GL_SCISSOR_TEST);
        }) == Outcome.CACHE_MISS, "mock scissor miss");
        check(mock.scissorEnabled, "mock scissor test restored enabled");
        check(Arrays.equals(boxA, mock.scissorBox), "mock scissor box restored to A");

        // Restored even when callback throws.
        key.foodLevel = 5;
        assertThrows(RuntimeException.class, () -> bMock.executeHud(key, mock, () -> {
            mock.scissor(50, 60, 70, 80);
            mock.disable(VesselHudCacheBridge.GL_SCISSOR_TEST);
            throw new RuntimeException("boom");
        }), "mock scissor throw propagates");
        check(mock.scissorEnabled, "mock scissor test restored after throw");
        check(Arrays.equals(boxA, mock.scissorBox), "mock scissor box restored after throw");

        // Restored even when entering with scissor disabled.
        key.foodLevel = 6;
        mock.scissorEnabled = false;
        check(bMock.executeHud(key, mock, () -> {
            mock.enable(VesselHudCacheBridge.GL_SCISSOR_TEST);
            mock.scissor(9, 8, 7, 6);
        }) == Outcome.CACHE_MISS, "mock scissor disabled miss");
        check(!mock.scissorEnabled, "mock scissor test restored disabled");
        check(Arrays.equals(boxA, mock.scissorBox), "mock scissor box restored when initially disabled");

        // 2. Lwjgl3HudGl: box A and enabled flag restored.
        FakeGlState.reset();
        FakeGlState.scissorTest = true;
        FakeGlState.scissorBox = new int[] { 10, 20, 300, 200 };
        Lwjgl3HudGl gl3 = Lwjgl3HudGl.bindFromClasses(
                FakeLwjgl3.class, FakeLwjgl3.class, FakeLwjgl3.class,
                FakeLwjgl3.class, FakeLwjgl3.class, FakeLwjgl3.class,
                null, FakeLwjgl3Gl.class, diag);
        check(gl3 != null, "L3 bound for scissor box test");
        VesselHudCacheBridge b3 = new VesselHudCacheBridge(diag);
        check(b3.executeHud(key, gl3, () -> {
            gl3.scissor(1, 2, 3, 4);
            gl3.disable(VesselHudCacheBridge.GL_SCISSOR_TEST);
        }) == Outcome.CACHE_MISS, "L3 scissor box miss");
        check(FakeGlState.scissorTest, "L3 scissor test restored enabled");
        check(Arrays.equals(boxA, FakeGlState.scissorBox), "L3 scissor box restored to A");
        b3.destroy(gl3);

        // 3. Lwjgl2HudGl: box A and enabled flag restored.
        FakeGlState.reset();
        FakeGlState.scissorTest = true;
        FakeGlState.scissorBox = new int[] { 10, 20, 300, 200 };
        Lwjgl2HudGl gl2 = Lwjgl2HudGl.bindFromClasses(
                FakeLwjgl2.class, FakeLwjgl2.class, FakeLwjgl2.class, FakeLwjgl2.class,
                FakeLwjgl2Gl30.class, null, null, FakeLwjgl2Context.class, diag);
        check(gl2 != null, "L2 bound for scissor box test");
        VesselHudCacheBridge b2 = new VesselHudCacheBridge(diag);
        check(b2.executeHud(key, gl2, () -> {
            gl2.scissor(1, 2, 3, 4);
            gl2.disable(VesselHudCacheBridge.GL_SCISSOR_TEST);
        }) == Outcome.CACHE_MISS, "L2 scissor box miss");
        check(FakeGlState.scissorTest, "L2 scissor test restored enabled");
        check(Arrays.equals(boxA, FakeGlState.scissorBox), "L2 scissor box restored to A");
        b2.destroy(gl2);
    }

    private static void testStreamingVboFlushSinkRequiresStateBinder() {
        HostDiagRing diag = new HostDiagRing();
        ClassLoader cl = VesselHudCacheBridgeTest.class.getClassLoader();

        check(VesselImmediateBatcher.StreamingVboFlushSink.bindAuto(cl) == null,
                "bindAuto(loader) returns null without RenderStateBinder");
        long before = diag.totalRecorded();
        check(VesselImmediateBatcher.StreamingVboFlushSink.bindAuto(
                cl, 4096, VesselImmediateBatcher.StreamingVboFlushSink.GL_TRIANGLES, null, diag) == null,
                "bindAuto with null binder returns null");
        check(diag.totalRecorded() > before, "bindAuto with null binder logs diagnostic");

        FakeBatchGl.reset();
        check(VesselImmediateBatcher.StreamingVboFlushSink.bindAutoFromClasses(
                FakeBatchGl.class, FakeBatchGl.class, FakeBatchGl.class, null,
                4096, VesselImmediateBatcher.StreamingVboFlushSink.GL_TRIANGLES, null, diag) == null,
                "bindAutoFromClasses returns null when stateBinder is null even with GL present");
        checkEq(0, FakeBatchGl.genCalls, "rejected live bind allocates zero GL objects");

        final VesselImmediateBatcher.StreamingVboFlushSink.GlOps liveOps =
                VesselImmediateBatcher.StreamingVboFlushSink.bindLiveGlFromClasses(
                        FakeBatchGl.class, FakeBatchGl.class, FakeBatchGl.class, null, diag);
        check(liveOps != null, "bindLiveGlFromClasses returns live GlOps");
        assertThrows(IllegalArgumentException.class,
                () -> new VesselImmediateBatcher.StreamingVboFlushSink(liveOps),
                "1-arg constructor rejects live GlOps without binder");
        assertThrows(IllegalArgumentException.class,
                () -> new VesselImmediateBatcher.StreamingVboFlushSink(
                        liveOps, 4096, VesselImmediateBatcher.StreamingVboFlushSink.GL_TRIANGLES, null, diag),
                "5-arg constructor rejects live GlOps with null binder");

        VesselImmediateBatcher.StreamingVboFlushSink.RenderStateBinder binder =
                new VesselImmediateBatcher.StreamingVboFlushSink.RenderStateBinder() {
                    @Override
                    public void bind(long renderKey, int vao, int vbo, int strideBytes, int vertexCount, int quadCount) {
                        FakeBatchGl.binderCalls++;
                        if (FakeBatchGl.boundVao == vao && FakeBatchGl.boundVbo == vbo && FakeBatchGl.drawCalls == 0) {
                            FakeBatchGl.binderSawBoundObjects = true;
                        }
                    }
                };
        VesselImmediateBatcher.StreamingVboFlushSink sink =
                VesselImmediateBatcher.StreamingVboFlushSink.bindAutoFromClasses(
                        FakeBatchGl.class, FakeBatchGl.class, FakeBatchGl.class, null,
                        4096, VesselImmediateBatcher.StreamingVboFlushSink.GL_TRIANGLES, binder, diag);
        check(sink != null, "bindAutoFromClasses succeeds with non-null binder");
        ByteBuffer quad = ByteBuffer.allocateDirect(64);
        sink.flush(99L, quad, 4, 1);
        checkEq(1, FakeBatchGl.binderCalls, "stateBinder called before draw");
        check(FakeBatchGl.binderSawBoundObjects, "stateBinder saw sink VAO and VBO bound before draw");
        checkEq(1, FakeBatchGl.drawCalls, "draw issued after stateBinder");
        check(FakeBatchGl.drawSawBinder, "draw ran after stateBinder");
        sink.close();
    }

    private static void check(boolean cond, String msg) {
        if (!cond) {
            throw new AssertionError("FAIL: " + msg);
        }
        passed++;
    }

    private static void checkEq(int expected, int actual, String msg) {
        if (expected != actual) {
            throw new AssertionError("FAIL: " + msg + " (expected=" + expected + ", actual=" + actual + ")");
        }
        passed++;
    }

    private static void checkEq(Integer expected, int actual, String msg) {
        if (expected == null || expected.intValue() != actual) {
            throw new AssertionError("FAIL: " + msg + " (expected=" + expected + ", actual=" + actual + ")");
        }
        passed++;
    }

    private static void checkEq(int expected, Integer actual, String msg) {
        if (actual == null || expected != actual.intValue()) {
            throw new AssertionError("FAIL: " + msg + " (expected=" + expected + ", actual=" + actual + ")");
        }
        passed++;
    }

    private static void checkEq(long expected, long actual, String msg) {
        if (expected != actual) {
            throw new AssertionError("FAIL: " + msg + " (expected=" + expected + ", actual=" + actual + ")");
        }
        passed++;
    }

    private static void checkEq(float expected, float actual, String msg) {
        if (Float.floatToIntBits(expected) != Float.floatToIntBits(actual)) {
            throw new AssertionError("FAIL: " + msg + " (expected=" + expected + ", actual=" + actual + ")");
        }
        passed++;
    }

    private static void checkEq(double expected, double actual, String msg) {
        if (Double.doubleToLongBits(expected) != Double.doubleToLongBits(actual)) {
            throw new AssertionError("FAIL: " + msg + " (expected=" + expected + ", actual=" + actual + ")");
        }
        passed++;
    }

    private static <T extends Throwable> T assertThrows(Class<T> type, Runnable action, String msg) {
        try {
            action.run();
        } catch (Throwable t) {
            if (type.isInstance(t)) {
                passed++;
                return type.cast(t);
            }
            if (t instanceof VirtualMachineError) {
                throw (VirtualMachineError) t;
            }
            throw new AssertionError(
                    "FAIL: " + msg + " (expected " + type.getSimpleName() + ", got " + t + ")", t);
        }
        throw new AssertionError("FAIL: " + msg + " (expected " + type.getSimpleName() + ", nothing thrown)");
    }

    // -----------------------------------------------------------------------
    // VesselLiveReaders tests
    // -----------------------------------------------------------------------

    private static String vlrInternal(Class<?> cls) {
        return cls.getName().replace('.', '/');
    }

    private static String vlrDesc(Class<?> cls) {
        return "L" + vlrInternal(cls) + ";";
    }

    private static final class VlrMvmapBuilder {
        private final int mcCode;
        private final List<VlrSym> entries = new ArrayList<VlrSym>();

        VlrMvmapBuilder(int mcCode) {
            this.mcCode = mcCode;
        }

        VlrMvmapBuilder cls(String moj, Class<?> target) {
            entries.add(new VlrSym("C\t" + moj, vlrInternal(target), "", SymbolTable.KIND_CLASS));
            return this;
        }

        VlrMvmapBuilder cls(String moj, String obfInternal) {
            entries.add(new VlrSym("C\t" + moj, obfInternal, "", SymbolTable.KIND_CLASS));
            return this;
        }

        VlrMvmapBuilder fld(String owner, String moj, String obf, String obfDesc) {
            entries.add(new VlrSym("F\t" + owner + "\t" + moj, obf, obfDesc, SymbolTable.KIND_FIELD));
            return this;
        }

        VlrMvmapBuilder mth(String owner, String moj, String mojDesc, String obf, String obfDesc) {
            entries.add(new VlrSym(
                "M\t" + owner + "\t" + moj + "\t" + mojDesc, obf, obfDesc, SymbolTable.KIND_METHOD));
            return this;
        }

        SymbolTable build() {
            List<VlrSym> list = new ArrayList<VlrSym>(entries);
            list.sort(new Comparator<VlrSym>() {
                @Override
                public int compare(VlrSym a, VlrSym b) {
                    int c = Long.compareUnsigned(a.hash, b.hash);
                    return c != 0 ? c : a.key.compareTo(b.key);
                }
            });
            ByteArrayOutputStream pool = new ByteArrayOutputStream();
            int n = list.size();
            int[] ko = new int[n];
            int[] kl = new int[n];
            int[] no = new int[n];
            int[] nl = new int[n];
            int[] doff = new int[n];
            int[] dl = new int[n];
            int cc = 0;
            int fc = 0;
            int mc = 0;
            for (int i = 0; i < n; i++) {
                VlrSym e = list.get(i);
                byte[] kb = e.key.getBytes(StandardCharsets.UTF_8);
                byte[] nb = e.obfName.getBytes(StandardCharsets.UTF_8);
                byte[] db = e.obfDesc.getBytes(StandardCharsets.UTF_8);
                ko[i] = pool.size();
                kl[i] = kb.length;
                pool.write(kb, 0, kb.length);
                no[i] = pool.size();
                nl[i] = nb.length;
                pool.write(nb, 0, nb.length);
                if (db.length > 0) {
                    doff[i] = pool.size();
                    dl[i] = db.length;
                    pool.write(db, 0, db.length);
                }
                int kind = e.flags & SymbolTable.KIND_MASK;
                if (kind == SymbolTable.KIND_CLASS) {
                    cc++;
                } else if (kind == SymbolTable.KIND_FIELD) {
                    fc++;
                } else {
                    mc++;
                }
            }
            byte[] poolBytes = pool.toByteArray();
            int bodyLen = SymbolTable.HEADER_BYTES + n * SymbolTable.ENTRY_BYTES + poolBytes.length;
            byte[] out = new byte[bodyLen + SymbolTable.CHECKSUM_BYTES];
            byte[] magic = {'M', 'V', 'M', 'A', 'P', 0, 0, 1};
            System.arraycopy(magic, 0, out, 0, 8);
            Xxh64.putLe32(out, 8, mcCode);
            Xxh64.putLe32(out, 12, cc);
            Xxh64.putLe32(out, 16, fc);
            Xxh64.putLe32(out, 20, mc);
            Xxh64.putLe32(out, 24, poolBytes.length);
            for (int i = 0; i < n; i++) {
                VlrSym e = list.get(i);
                int off = SymbolTable.HEADER_BYTES + i * SymbolTable.ENTRY_BYTES;
                Xxh64.putLe32(out, off, (int) e.hash);
                Xxh64.putLe32(out, off + 4, (int) (e.hash >>> 32));
                Xxh64.putLe32(out, off + 8, ko[i]);
                Xxh64.putLe32(out, off + 12, kl[i]);
                Xxh64.putLe32(out, off + 16, no[i]);
                Xxh64.putLe32(out, off + 20, nl[i]);
                Xxh64.putLe32(out, off + 24, doff[i]);
                Xxh64.putLe32(out, off + 28, dl[i]);
                Xxh64.putLe32(out, off + 32, e.flags);
            }
            System.arraycopy(poolBytes, 0, out,
                SymbolTable.HEADER_BYTES + n * SymbolTable.ENTRY_BYTES, poolBytes.length);
            byte[] digest = Blake3.hash(out, 0, bodyLen);
            System.arraycopy(digest, 0, out, bodyLen, SymbolTable.CHECKSUM_BYTES);
            return SymbolTable.parse(out);
        }
    }

    private static final class VlrSym {
        final long hash;
        final String key;
        final String obfName;
        final String obfDesc;
        final int flags;

        VlrSym(String key, String obfName, String obfDesc, int flags) {
            this.hash = Xxh64.hash(key);
            this.key = key;
            this.obfName = obfName;
            this.obfDesc = obfDesc;
            this.flags = flags;
        }
    }

    public static final class FakeAabb {
        public final double a;
        public final double b;
        public final double c;
        public final double d;
        public final double e;
        public final double f;
        public int wrongInt;

        public FakeAabb(double minX, double minY, double minZ, double maxX, double maxY, double maxZ) {
            this.a = minX;
            this.b = minY;
            this.c = minZ;
            this.d = maxX;
            this.e = maxY;
            this.f = maxZ;
        }
    }

    public static final class FakeEntityModern {
        public FakeAabb bb;
        public FakeAabb cullBb;
        public boolean noCull;
        public double x;
        public double y;
        public double z;
        public RuntimeException throwRt;
        public Error throwErr;

        public FakeAabb bbFn() {
            if (throwErr != null) {
                throw throwErr;
            }
            if (throwRt != null) {
                throw throwRt;
            }
            return bb;
        }

        public FakeAabb cullBbFn() {
            return cullBb;
        }

        public double gx() {
            return x;
        }

        public double gy() {
            return y;
        }

        public double gz() {
            return z;
        }
    }

    public static final class FakeEntity17 {
        public FakeAabb box;
        public boolean ignoreFrustum;
        public double px;
        public double py;
        public double pz;
    }

    public static final class FakeTile17 {
        public final int cx;
        public final int cy;
        public final int cz;

        public FakeTile17(int cx, int cy, int cz) {
            this.cx = cx;
            this.cy = cy;
            this.cz = cz;
        }
    }

    public static final class FakePosModern {
        private final long packed;

        public FakePosModern(int x, int y, int z) {
            this.packed = WorldEventGate.packBlockPos(x, y, z);
        }

        public long packedVal() {
            return packed;
        }
    }

    public static final class FakeBeModern {
        public final FakePosModern pos;

        public FakeBeModern(FakePosModern pos) {
            this.pos = pos;
        }

        public FakePosModern readPos() {
            return pos;
        }
    }

    public interface FakeVec3fc {
        float x();

        float y();

        float z();
    }

    public static final class FakeVec3f implements FakeVec3fc {
        public float vx;
        public float vy;
        public float vz;

        public FakeVec3f(float vx, float vy, float vz) {
            this.vx = vx;
            this.vy = vy;
            this.vz = vz;
        }

        @Override
        public float x() {
            return vx;
        }

        @Override
        public float y() {
            return vy;
        }

        @Override
        public float z() {
            return vz;
        }
    }

    /** Matches all 11 fields (7 primitives + 4 Vector3fc) of real 26.1.2 LightmapRenderState. */
    public static class FakeLmState26 {
        public static final String IGNORED_STATIC = "constant";
        public boolean needsUpdate;
        public float blockFactor;
        public FakeVec3fc blockLightTint;
        public float skyFactor;
        public FakeVec3fc skyLightColor;
        public FakeVec3fc ambientColor;
        public float brightness;
        public float darknessEffectScale;
        public float nightVisionEffectIntensity;
        public FakeVec3fc nightVisionColor;
        public float bossOverlayWorldDarkening;
    }

    public static final class FakeLmState26Sub extends FakeLmState26 {
        public float extra;
    }

    public static class FakeLmBase {
        private int inherited;

        public void setInherited(int v) {
            this.inherited = v;
        }
    }

    public static final class FakeLmAllPrims extends FakeLmBase {
        public boolean zb;
        public byte bb;
        public short sb;
        public char cb;
        public int ib;
        public long jb;
        public float fb;
        public double db;
    }

    public static final class FakeLmBadString {
        public float blockFactor;
        public String unexpected;
    }

    public static final class FakeLmBadArray {
        public float[] data;
    }

    public static final class FakeLmBadObject {
        public Object extra;
    }

    public static final class FakeLmEmpty {
        public static final int ONLY_STATIC = 1;
    }

    public interface FakeLmInterface {
    }

    public static final class FakeProp {
    }

    public static final class FakeHopperBlock {
        public static final FakeProp ENABLED_PROP = new FakeProp();
    }

    public static class FakeStateHolder {
        public boolean hasEnabled = true;
        public boolean enabled = true;

        public boolean hasProp(FakeProp p) {
            return p == FakeHopperBlock.ENABLED_PROP && hasEnabled;
        }

        public Comparable<?> getVal(FakeProp p) {
            return p == FakeHopperBlock.ENABLED_PROP ? Boolean.valueOf(enabled) : null;
        }
    }

    public static final class FakeBlockState extends FakeStateHolder {
        public final int id;

        public FakeBlockState(int id) {
            this.id = id;
        }
    }

    public static final class FakeBlock {
        public static int stateId(FakeBlockState st) {
            return st.id;
        }
    }

    public static final class FakeIdent {
        private final String s;

        public FakeIdent(String s) {
            this.s = s;
        }

        @Override
        public String toString() {
            return s;
        }
    }

    public static final class FakeResourceKey {
        public final FakeIdent id;

        public FakeResourceKey(String s) {
            this.id = s == null ? null : new FakeIdent(s);
        }

        public FakeIdent loc() {
            return id;
        }

        public FakeIdent ident() {
            return id;
        }
    }

    public static final class FakeLevel {
        public final FakeResourceKey rk;
        public int dimCalls;

        public FakeLevel(FakeResourceKey rk) {
            this.rk = rk;
        }

        public FakeResourceKey dim() {
            dimCalls++;
            return rk;
        }
    }

    public static final class FakeHopper {
        private int cd;

        public void setCooldown(int cd) {
            this.cd = cd;
        }
    }

    public static final class FakeGoalSelector {
        public void runTick() {
        }
    }

    public static final class FakeGoalSelectorNoTick {
    }

    private static void addAabbMappings(VlrMvmapBuilder b, String owner) {
        b.cls(owner, FakeAabb.class)
            .fld(owner, "minX", "a", "D")
            .fld(owner, "minY", "b", "D")
            .fld(owner, "minZ", "c", "D")
            .fld(owner, "maxX", "d", "D")
            .fld(owner, "maxY", "e", "D")
            .fld(owner, "maxZ", "f", "D");
    }

    private static void addModernEntityMappings(VlrMvmapBuilder b, boolean includeOptional) {
        addAabbMappings(b, VesselLiveReaders.CLS_AABB);
        String ent = VesselLiveReaders.CLS_ENTITY;
        String mojDesc = "()L" + VesselLiveReaders.CLS_AABB + ";";
        String obfDesc = "()" + vlrDesc(FakeAabb.class);
        b.cls(ent, FakeEntityModern.class)
            .mth(ent, "getBoundingBox", mojDesc, "bbFn", obfDesc);
        if (includeOptional) {
            b.mth(ent, "getBoundingBoxForCulling", mojDesc, "cullBbFn", obfDesc)
                .fld(ent, "noCulling", "noCull", "Z")
                .mth(ent, "getX", "()D", "gx", "()D")
                .mth(ent, "getY", "()D", "gy", "()D")
                .mth(ent, "getZ", "()D", "gz", "()D");
        }
    }

    private static void addEntity17Mappings(VlrMvmapBuilder b, boolean includeOptional) {
        addAabbMappings(b, VesselLiveReaders.CLS_AABB_17);
        String ent = VesselLiveReaders.CLS_ENTITY_17;
        b.cls(ent, FakeEntity17.class)
            .fld(ent, "boundingBox", "box", vlrDesc(FakeAabb.class));
        if (includeOptional) {
            b.fld(ent, "ignoreFrustumCheck", "ignoreFrustum", "Z")
                .fld(ent, "posX", "px", "D")
                .fld(ent, "posY", "py", "D")
                .fld(ent, "posZ", "pz", "D");
        }
    }

    private static void addModernBeMappings(VlrMvmapBuilder b) {
        b.cls(VesselLiveReaders.CLS_BLOCK_ENTITY, FakeBeModern.class)
            .cls(VesselLiveReaders.CLS_BLOCK_POS, FakePosModern.class)
            .mth(VesselLiveReaders.CLS_BLOCK_ENTITY, "getBlockPos",
                "()L" + VesselLiveReaders.CLS_BLOCK_POS + ";",
                "readPos", "()" + vlrDesc(FakePosModern.class))
            .mth(VesselLiveReaders.CLS_BLOCK_POS, "asLong", "()J", "packedVal", "()J");
    }

    private static void addTile17Mappings(VlrMvmapBuilder b) {
        String te = VesselLiveReaders.CLS_TILE_ENTITY_17;
        b.cls(te, FakeTile17.class)
            .fld(te, "xCoord", "cx", "I")
            .fld(te, "yCoord", "cy", "I")
            .fld(te, "zCoord", "cz", "I");
    }

    private static void addHopperMappings(
        VlrMvmapBuilder b,
        boolean is26,
        boolean includePos,
        boolean includeOptional
    ) {
        b.cls(VesselLiveReaders.CLS_HOPPER_BLOCK_ENTITY, FakeHopper.class)
            .cls(VesselLiveReaders.CLS_BLOCK, FakeBlock.class)
            .cls(VesselLiveReaders.CLS_BLOCK_STATE, FakeBlockState.class)
            .cls(VesselLiveReaders.CLS_LEVEL, FakeLevel.class)
            .cls(VesselLiveReaders.CLS_RESOURCE_KEY, FakeResourceKey.class)
            .mth(VesselLiveReaders.CLS_BLOCK, "getId",
                "(L" + VesselLiveReaders.CLS_BLOCK_STATE + ";)I",
                "stateId", "(" + vlrDesc(FakeBlockState.class) + ")I")
            .mth(VesselLiveReaders.CLS_LEVEL, "dimension",
                "()L" + VesselLiveReaders.CLS_RESOURCE_KEY + ";",
                "dim", "()" + vlrDesc(FakeResourceKey.class));
        if (includePos) {
            b.cls(VesselLiveReaders.CLS_BLOCK_POS, FakePosModern.class)
                .mth(VesselLiveReaders.CLS_BLOCK_POS, "asLong", "()J", "packedVal", "()J");
        }
        if (is26) {
            b.cls(VesselLiveReaders.CLS_IDENTIFIER, FakeIdent.class)
                .mth(VesselLiveReaders.CLS_RESOURCE_KEY, "identifier",
                    "()L" + VesselLiveReaders.CLS_IDENTIFIER + ";",
                    "ident", "()" + vlrDesc(FakeIdent.class));
        } else {
            b.cls(VesselLiveReaders.CLS_RESOURCE_LOCATION, FakeIdent.class)
                .mth(VesselLiveReaders.CLS_RESOURCE_KEY, "location",
                    "()L" + VesselLiveReaders.CLS_RESOURCE_LOCATION + ";",
                    "loc", "()" + vlrDesc(FakeIdent.class));
        }
        if (includeOptional) {
            b.fld(VesselLiveReaders.CLS_HOPPER_BLOCK_ENTITY, "cooldownTime", "cd", "I")
                .cls(VesselLiveReaders.CLS_HOPPER_BLOCK, FakeHopperBlock.class)
                .fld(VesselLiveReaders.CLS_HOPPER_BLOCK, "ENABLED", "ENABLED_PROP", vlrDesc(FakeProp.class))
                .cls(VesselLiveReaders.CLS_STATE_HOLDER, FakeStateHolder.class)
                .cls(VesselLiveReaders.CLS_PROPERTY, FakeProp.class)
                .mth(VesselLiveReaders.CLS_STATE_HOLDER, "getValue",
                    "(L" + VesselLiveReaders.CLS_PROPERTY + ";)Ljava/lang/Comparable;",
                    "getVal", "(" + vlrDesc(FakeProp.class) + ")Ljava/lang/Comparable;")
                .mth(VesselLiveReaders.CLS_STATE_HOLDER, "hasProperty",
                    "(L" + VesselLiveReaders.CLS_PROPERTY + ";)Z",
                    "hasProp", "(" + vlrDesc(FakeProp.class) + ")Z");
        }
    }

    private static void addGoalMappings(VlrMvmapBuilder b) {
        b.cls(VesselLiveReaders.CLS_GOAL_SELECTOR, FakeGoalSelector.class)
            .mth(VesselLiveReaders.CLS_GOAL_SELECTOR, "tick", "()V", "runTick", "()V");
    }

    private static void testVesselLiveReadersEntityAabb() {
        ClassLoader cl = VesselHudCacheBridgeTest.class.getClassLoader();
        double[] out = new double[6];

        // 1.21.1 full (with optional culling AABB, noCulling, position fallback).
        VlrMvmapBuilder b21 = new VlrMvmapBuilder(SymbolTable.MC_1_21_1);
        addModernEntityMappings(b21, true);
        HostDiagRing diag = new HostDiagRing();
        VesselSuite.EntityAabbReader r21 =
            VesselLiveReaders.bindEntityAabbReader(HostAbi.MC_1_21_1, b21.build(), cl, diag);
        check(r21 != null, "vlr 1.21.1 entity reader binds");

        FakeEntityModern e21 = new FakeEntityModern();
        e21.bb = new FakeAabb(1, 2, 3, 4, 5, 6);
        e21.cullBb = new FakeAabb(-2, 0, -3, 5, 8, 9);
        check(r21.readEntityAabb(e21, out), "vlr 1.21.1 prefers culling AABB");
        checkEq(-2.5d, out[0], "vlr 1.21.1 cull minX");
        checkEq(-0.5d, out[1], "vlr 1.21.1 cull minY");
        checkEq(-3.5d, out[2], "vlr 1.21.1 cull minZ");
        checkEq(5.5d, out[3], "vlr 1.21.1 cull maxX");
        checkEq(8.5d, out[4], "vlr 1.21.1 cull maxY");
        checkEq(9.5d, out[5], "vlr 1.21.1 cull maxZ");
        checkEq(VesselPatchHooks.CULL_FLAG_NONE, r21.readCullFlags(e21), "vlr 1.21.1 default flags");

        e21.cullBb = null;
        check(r21.readEntityAabb(e21, out), "vlr 1.21.1 falls back to getBoundingBox");
        checkEq(0.5d, out[0], "vlr 1.21.1 bb minX");
        checkEq(6.5d, out[5], "vlr 1.21.1 bb maxZ");

        e21.noCull = true;
        check(!r21.readEntityAabb(e21, out), "vlr 1.21.1 noCulling fails open");
        checkEq(VesselPatchHooks.CULL_FLAG_ALWAYS_VISIBLE, r21.readCullFlags(e21), "vlr 1.21.1 noCull flag");
        e21.noCull = false;

        e21.bb = null;
        e21.x = 10.0d;
        e21.y = 20.0d;
        e21.z = -5.0d;
        check(r21.readEntityAabb(e21, out), "vlr 1.21.1 null AABB uses position fallback");
        checkEq(8.0d, out[0], "vlr 1.21.1 fallback minX");
        checkEq(-3.0d, out[5], "vlr 1.21.1 fallback maxZ");

        e21.bb = new FakeAabb(Double.NaN, 0, 0, 1, 1, 1);
        check(r21.readEntityAabb(e21, out), "vlr 1.21.1 NaN AABB uses position fallback");

        // Runtime failure logs once and fails open; VME propagates.
        e21.throwRt = new IllegalStateException("boom");
        check(!r21.readEntityAabb(e21, out), "vlr 1.21.1 runtime throw fails open");
        check(diag.totalRecorded() >= 1L, "vlr 1.21.1 runtime throw recorded");
        e21.throwRt = null;
        e21.throwErr = new InternalError("vme");
        assertThrows(InternalError.class, new Runnable() {
            @Override
            public void run() {
                r21.readEntityAabb(e21, out);
            }
        }, "vlr 1.21.1 VME propagates");
        e21.throwErr = null;

        // Invalid inputs fail open without throwing.
        check(!r21.readEntityAabb(null, out), "vlr null entity");
        check(!r21.readEntityAabb("wrong", out), "vlr wrong entity type");
        check(!r21.readEntityAabb(e21, null), "vlr null out");
        check(!r21.readEntityAabb(e21, new double[5]), "vlr short out");
        checkEq(VesselPatchHooks.CULL_FLAG_NONE, r21.readCullFlags(null), "vlr null cull flags");
        checkEq(VesselPatchHooks.CULL_FLAG_NONE, r21.readCullFlags("wrong"), "vlr wrong cull flags");

        // 1.21.1 minimal (no optional handles) and 26.1.2.
        VlrMvmapBuilder b21Min = new VlrMvmapBuilder(SymbolTable.MC_1_21_1);
        addModernEntityMappings(b21Min, false);
        VesselSuite.EntityAabbReader r21Min =
            VesselLiveReaders.bindEntityAabbReader(HostAbi.MC_1_21_1, b21Min.build(), cl);
        check(r21Min != null, "vlr 1.21.1 minimal binds");
        e21.bb = new FakeAabb(5, 0, 0, 1, 1, 1);
        check(!r21Min.readEntityAabb(e21, out), "vlr inverted AABB rejected");
        e21.bb = new FakeAabb(Double.NEGATIVE_INFINITY, 0, 0, Double.POSITIVE_INFINITY, 1, 1);
        check(!r21Min.readEntityAabb(e21, out), "vlr infinite AABB rejected");
        e21.bb = new FakeAabb(Double.NaN, 0, 0, 1, 1, 1);
        check(!r21Min.readEntityAabb(e21, out), "vlr minimal NaN AABB rejected");
        e21.bb = null;
        check(!r21Min.readEntityAabb(e21, out), "vlr minimal null AABB rejected");

        VlrMvmapBuilder b26 = new VlrMvmapBuilder(SymbolTable.MC_26_1_2);
        addModernEntityMappings(b26, false);
        VesselSuite.EntityAabbReader r26 =
            VesselLiveReaders.bindEntityAabbReader(HostAbi.MC_26_1_2, b26.build(), cl);
        check(r26 != null, "vlr 26.1.2 entity reader binds");
        e21.bb = new FakeAabb(-4.0d, -1.0d, 2.0d, -1.0d, 3.0d, 6.0d);
        check(r26.readEntityAabb(e21, out), "vlr 26.1.2 reads AABB");
        checkEq(-4.5d, out[0], "vlr 26.1.2 minX");
        checkEq(-1.5d, out[1], "vlr 26.1.2 minY");
        checkEq(1.5d, out[2], "vlr 26.1.2 minZ");
        checkEq(-0.5d, out[3], "vlr 26.1.2 maxX");
        checkEq(3.5d, out[4], "vlr 26.1.2 maxY");
        checkEq(6.5d, out[5], "vlr 26.1.2 maxZ");

        // 1.7.10.
        VlrMvmapBuilder b17 = new VlrMvmapBuilder(SymbolTable.MC_1_7_10);
        addEntity17Mappings(b17, true);
        VesselSuite.EntityAabbReader r17 =
            VesselLiveReaders.bindEntityAabbReader(HostAbi.MC_1_7_10, b17.build(), cl);
        check(r17 != null, "vlr 1.7.10 entity reader binds");
        FakeEntity17 e17 = new FakeEntity17();
        e17.box = new FakeAabb(0, 64, -10, 1, 66, -9);
        check(r17.readEntityAabb(e17, out), "vlr 1.7.10 reads AABB");
        checkEq(-0.5d, out[0], "vlr 1.7.10 minX");
        checkEq(63.5d, out[1], "vlr 1.7.10 minY");
        checkEq(-10.5d, out[2], "vlr 1.7.10 minZ");
        checkEq(1.5d, out[3], "vlr 1.7.10 maxX");
        checkEq(66.5d, out[4], "vlr 1.7.10 maxY");
        checkEq(-8.5d, out[5], "vlr 1.7.10 maxZ");
        e17.ignoreFrustum = true;
        check(!r17.readEntityAabb(e17, out), "vlr 1.7.10 ignoreFrustumCheck fails open");
        checkEq(VesselPatchHooks.CULL_FLAG_ALWAYS_VISIBLE, r17.readCullFlags(e17), "vlr 1.7.10 flag");
        e17.ignoreFrustum = false;
        e17.box = null;
        e17.px = 20;
        e17.py = 70;
        e17.pz = -30;
        check(r17.readEntityAabb(e17, out), "vlr 1.7.10 fallback box");
        checkEq(18.0d, out[0], "vlr 1.7.10 fallback minX");
        checkEq(-28.0d, out[5], "vlr 1.7.10 fallback maxZ");

        // Missing symbols and invalid inputs return null.
        SymbolTable empty21 = new VlrMvmapBuilder(SymbolTable.MC_1_21_1).build();
        check(VesselLiveReaders.bindEntityAabbReader(HostAbi.MC_1_21_1, null, cl) == null, "vlr null sym");
        check(VesselLiveReaders.bindEntityAabbReader(99999, b21.build(), cl) == null, "vlr bad version");
        check(VesselLiveReaders.bindEntityAabbReader(HostAbi.MC_1_21_1, empty21, cl) == null, "vlr empty sym");
        VlrMvmapBuilder missingField = new VlrMvmapBuilder(SymbolTable.MC_1_21_1);
        missingField.cls(VesselLiveReaders.CLS_ENTITY, FakeEntityModern.class)
            .cls(VesselLiveReaders.CLS_AABB, FakeAabb.class)
            .mth(VesselLiveReaders.CLS_ENTITY, "getBoundingBox",
                "()L" + VesselLiveReaders.CLS_AABB + ";", "bbFn", "()" + vlrDesc(FakeAabb.class))
            .fld(VesselLiveReaders.CLS_AABB, "minX", "wrongInt", "I");
        check(VesselLiveReaders.bindEntityAabbReader(HostAbi.MC_1_21_1, missingField.build(), cl) == null,
            "vlr wrong AABB field type returns null");
        SymbolTable empty17 = new VlrMvmapBuilder(SymbolTable.MC_1_7_10).build();
        check(VesselLiveReaders.bindEntityAabbReader(HostAbi.MC_1_7_10, empty17, cl) == null,
            "vlr empty 1.7.10 returns null");
        check(VesselLiveReaders.bindEntityAabbReader(
            HostAbi.MC_26_1_2, SymbolTable.identity(SymbolTable.MC_26_1_2), cl) == null,
            "vlr 26.1.2 absent classes return null");
    }

    private static void testVesselLiveReadersBlockEntityPos() {
        ClassLoader cl = VesselHudCacheBridgeTest.class.getClassLoader();
        int[] xyz = new int[3];

        // 1.21.1 & 26.1.2 (including negative and boundary packed coords).
        int[][] cases = new int[][] {
            {0, 0, 0},
            {17, 64, 42},
            {-1, -1, -1},
            {-17, -64, 42},
            {-33554432, -2048, -33554432},
            {33554431, 2047, 33554431}
        };
        int[] versions = new int[] {HostAbi.MC_1_21_1, HostAbi.MC_26_1_2};
        for (int vi = 0; vi < versions.length; vi++) {
            int ver = versions[vi];
            VlrMvmapBuilder b = new VlrMvmapBuilder(ver);
            addModernBeMappings(b);
            VesselSuite.BlockEntityPosReader r =
                VesselLiveReaders.bindBlockEntityPosReader(ver, b.build(), cl);
            check(r != null, "vlr be reader binds for " + ver);
            for (int i = 0; i < cases.length; i++) {
                int[] c = cases[i];
                check(r.readBlockEntityPos(new FakeBeModern(new FakePosModern(c[0], c[1], c[2])), xyz),
                    "vlr be read " + ver + " case " + i);
                checkEq(c[0], xyz[0], "vlr be x " + ver + " case " + i);
                checkEq(c[1], xyz[1], "vlr be y " + ver + " case " + i);
                checkEq(c[2], xyz[2], "vlr be z " + ver + " case " + i);
            }
            check(!r.readBlockEntityPos(null, xyz), "vlr be null");
            check(!r.readBlockEntityPos("wrong", xyz), "vlr be wrong type");
            check(!r.readBlockEntityPos(new FakeBeModern(null), xyz), "vlr be null pos");
            check(!r.readBlockEntityPos(new FakeBeModern(new FakePosModern(1, 2, 3)), new int[2]), "vlr be short");
        }

        // 1.7.10.
        VlrMvmapBuilder b17 = new VlrMvmapBuilder(SymbolTable.MC_1_7_10);
        addTile17Mappings(b17);
        VesselSuite.BlockEntityPosReader r17 =
            VesselLiveReaders.bindBlockEntityPosReader(HostAbi.MC_1_7_10, b17.build(), cl);
        check(r17 != null, "vlr 1.7.10 be reader binds");
        check(r17.readBlockEntityPos(new FakeTile17(-1024, -12, Integer.MIN_VALUE), xyz), "vlr 1.7.10 be read");
        checkEq(-1024, xyz[0], "vlr 1.7.10 be x");
        checkEq(-12, xyz[1], "vlr 1.7.10 be y");
        checkEq(Integer.MIN_VALUE, xyz[2], "vlr 1.7.10 be z");
        check(!r17.readBlockEntityPos(null, xyz), "vlr 1.7.10 be null");
        check(!r17.readBlockEntityPos("wrong", xyz), "vlr 1.7.10 be wrong");
        check(!r17.readBlockEntityPos(new FakeTile17(1, 2, 3), new int[2]), "vlr 1.7.10 be short");

        // Missing symbols.
        check(VesselLiveReaders.bindBlockEntityPosReader(HostAbi.MC_1_21_1, null, cl) == null, "vlr be null sym");
        check(VesselLiveReaders.bindBlockEntityPosReader(12345, b17.build(), cl) == null, "vlr be bad ver");
        VlrMvmapBuilder missingZ = new VlrMvmapBuilder(SymbolTable.MC_1_7_10);
        missingZ.cls(VesselLiveReaders.CLS_TILE_ENTITY_17, FakeTile17.class)
            .fld(VesselLiveReaders.CLS_TILE_ENTITY_17, "xCoord", "cx", "I")
            .fld(VesselLiveReaders.CLS_TILE_ENTITY_17, "yCoord", "cy", "I");
        check(VesselLiveReaders.bindBlockEntityPosReader(HostAbi.MC_1_7_10, missingZ.build(), cl) == null,
            "vlr 1.7.10 missing zCoord returns null");
        VlrMvmapBuilder missingAsLong = new VlrMvmapBuilder(SymbolTable.MC_1_21_1);
        missingAsLong.cls(VesselLiveReaders.CLS_BLOCK_ENTITY, FakeBeModern.class)
            .cls(VesselLiveReaders.CLS_BLOCK_POS, FakePosModern.class)
            .mth(VesselLiveReaders.CLS_BLOCK_ENTITY, "getBlockPos",
                "()L" + VesselLiveReaders.CLS_BLOCK_POS + ";",
                "readPos", "()" + vlrDesc(FakePosModern.class));
        check(VesselLiveReaders.bindBlockEntityPosReader(HostAbi.MC_1_21_1, missingAsLong.build(), cl) == null,
            "vlr 1.21.1 missing asLong returns null");
    }

    private static void testVesselLiveReadersLightmapRenderState26() {
        ClassLoader cl = VesselHudCacheBridgeTest.class.getClassLoader();
        final AtomicLong env = new AtomicLong(100L);

        VlrMvmapBuilder b = new VlrMvmapBuilder(SymbolTable.MC_26_1_2);
        b.cls(VesselLiveReaders.CLS_LIGHTMAP_RENDER_STATE, FakeLmState26.class)
            .cls(VesselLiveReaders.CLS_VEC3FC, FakeVec3fc.class);
        final ToLongFunction<Object> fn =
            VesselLiveReaders.bindLightmapRenderStateKeyProvider26(b.build(), cl, new LongSupplier() {
                @Override
                public long getAsLong() {
                    return env.get();
                }
            });
        check(fn != null, "vlr lm26 provider binds");

        FakeVec3f vBlock = new FakeVec3f(1.0f, 0.9f, 0.8f);
        FakeVec3f vSky = new FakeVec3f(0.2f, 0.4f, 0.9f);
        FakeVec3f vAmb = new FakeVec3f(0.1f, 0.1f, 0.1f);
        FakeVec3f vNv = new FakeVec3f(0.0f, 0.0f, 0.0f);
        final FakeLmState26 st = new FakeLmState26();
        st.needsUpdate = true;
        st.blockFactor = 0.5f;
        st.blockLightTint = vBlock;
        st.skyFactor = 0.75f;
        st.skyLightColor = vSky;
        st.ambientColor = vAmb;
        st.brightness = 1.0f;
        st.darknessEffectScale = 0.0f;
        st.nightVisionEffectIntensity = 0.0f;
        st.nightVisionColor = vNv;
        st.bossOverlayWorldDarkening = 0.0f;

        long base = fn.applyAsLong(st);
        checkEq(base, fn.applyAsLong(st), "vlr lm26 steady hash");

        // Mutate each of the 7 primitive fields in place.
        st.needsUpdate = false;
        check(fn.applyAsLong(st) != base, "vlr lm26 needsUpdate changes hash");
        st.needsUpdate = true;
        checkEq(base, fn.applyAsLong(st), "vlr lm26 restore needsUpdate");

        st.blockFactor = 0.5001f;
        check(fn.applyAsLong(st) != base, "vlr lm26 blockFactor changes hash");
        st.blockFactor = 0.5f;

        st.skyFactor = 0.76f;
        check(fn.applyAsLong(st) != base, "vlr lm26 skyFactor changes hash");
        st.skyFactor = 0.75f;

        st.brightness = 0.99f;
        check(fn.applyAsLong(st) != base, "vlr lm26 brightness changes hash");
        st.brightness = 1.0f;

        // Raw float bits distinguish -0.0f from +0.0f.
        st.darknessEffectScale = -0.0f;
        check(fn.applyAsLong(st) != base, "vlr lm26 darknessEffectScale -0.0f changes hash");
        st.darknessEffectScale = 0.0f;

        st.nightVisionEffectIntensity = 0.25f;
        check(fn.applyAsLong(st) != base, "vlr lm26 nightVisionEffectIntensity changes hash");
        st.nightVisionEffectIntensity = 0.0f;

        st.bossOverlayWorldDarkening = 0.125f;
        check(fn.applyAsLong(st) != base, "vlr lm26 bossOverlayWorldDarkening changes hash");
        st.bossOverlayWorldDarkening = 0.0f;

        // Swapping two fields changes hash (order-sensitive).
        st.blockFactor = 0.75f;
        st.skyFactor = 0.5f;
        check(fn.applyAsLong(st) != base, "vlr lm26 swapping fields changes hash");
        st.blockFactor = 0.5f;
        st.skyFactor = 0.75f;

        // Mutate x/y/z in place on every Vector3fc field.
        FakeVec3f[] vecs = new FakeVec3f[] {vBlock, vSky, vAmb, vNv};
        for (int i = 0; i < vecs.length; i++) {
            FakeVec3f v = vecs[i];
            float ox = v.vx;
            v.vx = ox + 0.01f;
            check(fn.applyAsLong(st) != base, "vlr lm26 vec[" + i + "].x changes hash");
            v.vx = ox;

            float oy = v.vy;
            v.vy = oy + 0.01f;
            check(fn.applyAsLong(st) != base, "vlr lm26 vec[" + i + "].y changes hash");
            v.vy = oy;

            float oz = v.vz;
            v.vz = oz + 0.01f;
            check(fn.applyAsLong(st) != base, "vlr lm26 vec[" + i + "].z changes hash");
            v.vz = oz;
        }

        // Null Vector3fc differs from (0, 0, 0).
        st.nightVisionColor = null;
        check(fn.applyAsLong(st) != base, "vlr lm26 null vec3 differs from zero vec3");
        st.nightVisionColor = vNv;

        // envKeySupplier change changes hash.
        env.set(101L);
        check(fn.applyAsLong(st) != base, "vlr lm26 envKey changes hash");
        env.set(100L);
        checkEq(base, fn.applyAsLong(st), "vlr lm26 baseline restored");

        // Null envKeySupplier still works.
        ToLongFunction<Object> fnNoEnv =
            VesselLiveReaders.bindLightmapRenderStateKeyProvider26(b.build(), cl, null);
        check(fnNoEnv != null, "vlr lm26 null envKeySupplier binds");
        check(fnNoEnv.applyAsLong(st) != base, "vlr lm26 null envKeySupplier differs from env=100");

        // Null, wrong class, and unknown subclass fail closed via exception (caught by VesselSuite).
        assertThrows(NullPointerException.class, new Runnable() {
            @Override
            public void run() {
                fn.applyAsLong(null);
            }
        }, "vlr lm26 null throws NPE");
        assertThrows(IllegalArgumentException.class, new Runnable() {
            @Override
            public void run() {
                fn.applyAsLong("wrong");
            }
        }, "vlr lm26 wrong type throws IAE");
        assertThrows(IllegalArgumentException.class, new Runnable() {
            @Override
            public void run() {
                fn.applyAsLong(new FakeLmState26Sub());
            }
        }, "vlr lm26 subclass throws IAE");

        // All 8 primitive types + private inherited superclass field.
        SymbolTable primSym = new VlrMvmapBuilder(SymbolTable.MC_26_1_2)
            .cls(VesselLiveReaders.CLS_LIGHTMAP_RENDER_STATE, FakeLmAllPrims.class)
            .build();
        ToLongFunction<Object> pfn =
            VesselLiveReaders.bindLightmapRenderStateKeyProvider26(primSym, cl, null);
        check(pfn != null, "vlr lm26 all-prims binds");
        FakeLmAllPrims ap = new FakeLmAllPrims();
        long pb = pfn.applyAsLong(ap);
        ap.setInherited(7);
        check(pfn.applyAsLong(ap) != pb, "vlr lm26 inherited field");
        ap.setInherited(0);
        ap.zb = true;
        check(pfn.applyAsLong(ap) != pb, "vlr lm26 boolean");
        ap.zb = false;
        ap.bb = 1;
        check(pfn.applyAsLong(ap) != pb, "vlr lm26 byte");
        ap.bb = 0;
        ap.sb = 1;
        check(pfn.applyAsLong(ap) != pb, "vlr lm26 short");
        ap.sb = 0;
        ap.cb = 'A';
        check(pfn.applyAsLong(ap) != pb, "vlr lm26 char");
        ap.cb = 0;
        ap.ib = 1;
        check(pfn.applyAsLong(ap) != pb, "vlr lm26 int");
        ap.ib = 0;
        ap.jb = 1L;
        check(pfn.applyAsLong(ap) != pb, "vlr lm26 long");
        ap.jb = 0L;
        ap.fb = Float.intBitsToFloat(0x7fc00001);
        long nan1 = pfn.applyAsLong(ap);
        check(nan1 != pb, "vlr lm26 float NaN");
        ap.fb = Float.intBitsToFloat(0x7fc00002);
        check(pfn.applyAsLong(ap) != nan1, "vlr lm26 raw float NaN payload");
        ap.fb = 0f;
        ap.db = -0.0d;
        check(pfn.applyAsLong(ap) != pb, "vlr lm26 double -0.0d");

        // Unexpected non-primitive fields, unmapped Vector3fc, empty, interface, missing -> null.
        Class<?>[] rejected = new Class<?>[] {
            FakeLmBadString.class,
            FakeLmBadArray.class,
            FakeLmBadObject.class,
            FakeLmState26.class,
            FakeLmEmpty.class,
            FakeLmInterface.class
        };
        for (int i = 0; i < rejected.length; i++) {
            SymbolTable badSym = new VlrMvmapBuilder(SymbolTable.MC_26_1_2)
                .cls(VesselLiveReaders.CLS_LIGHTMAP_RENDER_STATE, rejected[i])
                .build();
            check(VesselLiveReaders.bindLightmapRenderStateKeyProvider26(badSym, cl, null) == null,
                "vlr lm26 rejects " + rejected[i].getSimpleName());
        }
        check(VesselLiveReaders.bindLightmapRenderStateKeyProvider26(null, cl, null) == null,
            "vlr lm26 null sym");
        check(VesselLiveReaders.bindLightmapRenderStateKeyProvider26(
            SymbolTable.identity(SymbolTable.MC_26_1_2), cl, null) == null,
            "vlr lm26 missing class");
    }

    private static void testVesselLiveReadersServerTickKeyReader() {
        ClassLoader cl = VesselHudCacheBridgeTest.class.getClassLoader();
        final AtomicLong tick = new AtomicLong(50L);
        LongSupplier tickSup = new LongSupplier() {
            @Override
            public long getAsLong() {
                return tick.get();
            }
        };

        int[] versions = new int[] {HostAbi.MC_1_21_1, HostAbi.MC_26_1_2};
        for (int vi = 0; vi < versions.length; vi++) {
            tick.set(50L);
            int ver = versions[vi];
            boolean is26 = ver == HostAbi.MC_26_1_2;
            VlrMvmapBuilder b = new VlrMvmapBuilder(ver);
            addHopperMappings(b, is26, true, true);
            addGoalMappings(b);
            VesselSuite.ServerTickKeyReader r =
                VesselLiveReaders.bindServerTickKeyReader(ver, b.build(), cl, tickSup);
            check(r != null, "vlr server tick reader binds " + ver);

            FakeLevel overworld = new FakeLevel(new FakeResourceKey("minecraft:overworld"));
            FakeLevel nether = new FakeLevel(new FakeResourceKey("minecraft:the_nether"));
            FakeLevel end = new FakeLevel(new FakeResourceKey("minecraft:the_end"));
            FakeLevel custom = new FakeLevel(new FakeResourceKey("marrow:void"));
            FakePosModern pos = new FakePosModern(-12, -32, 48);
            FakeBlockState bs = new FakeBlockState(77);
            FakeHopper hopper = new FakeHopper();
            VesselSuite.HopperTickKey hk = new VesselSuite.HopperTickKey();

            check(r.readHopperTick(overworld, pos, bs, hopper, hk), "vlr hopper overworld " + ver);
            checkEq(0, hk.dim, "vlr hopper overworld dim");
            checkEq(-12, hk.x, "vlr hopper x");
            checkEq(-32, hk.y, "vlr hopper y");
            checkEq(48, hk.z, "vlr hopper z");
            checkEq(0L, hk.sourceRev, "vlr hopper sourceRev");
            checkEq(0L, hk.destRev, "vlr hopper destRev");
            check(!hk.hasEntityEpoch, "vlr hopper uses entitySectionBucket");
            checkEq(77, hk.blockState, "vlr hopper blockState");
            check(!hk.redstoneLocked, "vlr hopper unlocked");
            checkEq(50L, hk.currentTick, "vlr hopper tick");

            // Second call hits level-identity dimension cache without invoking Level.dimension().
            int callsAfterFirst = overworld.dimCalls;
            checkEq(1, callsAfterFirst, "vlr hopper dim called once");
            bs.enabled = false;
            tick.set(51L);
            check(r.readHopperTick(overworld, pos, bs, hopper, hk), "vlr hopper cached dim");
            checkEq(callsAfterFirst, overworld.dimCalls, "vlr hopper dim cache hit");
            check(hk.redstoneLocked, "vlr hopper locked");
            checkEq(51L, hk.currentTick, "vlr hopper tick updated");

            // Missing ENABLED property fails open.
            bs.hasEnabled = false;
            check(!r.readHopperTick(overworld, pos, bs, hopper, hk), "vlr hopper missing ENABLED fails open");
            bs.hasEnabled = true;

            // Active cooldown fails open so vanilla decrements it.
            hopper.setCooldown(4);
            check(!r.readHopperTick(overworld, pos, bs, hopper, hk), "vlr hopper cooldown > 0 fails open");
            hopper.setCooldown(0);

            // Other dimensions.
            check(r.readHopperTick(nether, pos, bs, hopper, hk), "vlr hopper nether");
            checkEq(-1, hk.dim, "vlr hopper nether dim");
            check(r.readHopperTick(end, pos, bs, hopper, hk), "vlr hopper end");
            checkEq(1, hk.dim, "vlr hopper end dim");
            check(r.readHopperTick(custom, pos, bs, hopper, hk), "vlr hopper custom");
            check(hk.dim != 0 && hk.dim != -1 && hk.dim != 1, "vlr hopper custom dim disjoint");

            // Null/bad args fail open.
            check(!r.readHopperTick(new FakeLevel(null), pos, bs, hopper, hk), "vlr hopper null rk");
            check(!r.readHopperTick(new FakeLevel(new FakeResourceKey(null)), pos, bs, hopper, hk),
                "vlr hopper null ident");
            check(!r.readHopperTick(null, pos, bs, hopper, hk), "vlr hopper null level");
            check(!r.readHopperTick("bad", pos, bs, hopper, hk), "vlr hopper bad level");
            check(!r.readHopperTick(overworld, "bad", bs, hopper, hk), "vlr hopper bad pos");
            check(!r.readHopperTick(overworld, pos, "bad", hopper, hk), "vlr hopper bad state");
            check(!r.readHopperTick(overworld, pos, bs, "bad", hk), "vlr hopper bad hopper");
            check(!r.readHopperTick(overworld, pos, bs, hopper, null), "vlr hopper null out");

            // GoalSelector identity/cooldown.
            FakeGoalSelector gs = new FakeGoalSelector();
            VesselSuite.GoalTickKey gk = new VesselSuite.GoalTickKey();
            check(r.readGoalTick(gs, gk), "vlr goal tick " + ver);
            checkEq(VesselLiveReaders.GOAL_SELECTOR_IDENTITY_ENTITY_ID, gk.entityId, "vlr goal entityId");
            checkEq(VesselLiveReaders.goalSelectorId(gs), gk.goalOrSelectorId, "vlr goal selectorId");
            checkEq(51L, gk.currentTick, "vlr goal tick value");
            check(!r.readGoalTick(null, gk), "vlr goal null");
            check(!r.readGoalTick("bad", gk), "vlr goal bad type");
            check(!r.readGoalTick(gs, null), "vlr goal null out");

            // RecipeManager always fails open.
            check(!r.readRecipeKey(new Object(), new Object(), new Object(), overworld,
                new VesselSuite.RecipeLookupKey()), "vlr recipe fails open");
        }

        // Partial binding: goal only.
        VlrMvmapBuilder goalOnly = new VlrMvmapBuilder(SymbolTable.MC_1_21_1);
        addGoalMappings(goalOnly);
        VesselSuite.ServerTickKeyReader rg =
            VesselLiveReaders.bindServerTickKeyReader(HostAbi.MC_1_21_1, goalOnly.build(), cl, tickSup);
        check(rg != null, "vlr goal-only binds");
        check(rg.readGoalTick(new FakeGoalSelector(), new VesselSuite.GoalTickKey()), "vlr goal-only reads");
        check(!rg.readHopperTick(
            new FakeLevel(new FakeResourceKey("minecraft:overworld")),
            new FakePosModern(0, 0, 0), new FakeBlockState(1), new FakeHopper(),
            new VesselSuite.HopperTickKey()), "vlr goal-only hopper fails open");

        // Partial binding: hopper only (without optional cooldown/ENABLED).
        VlrMvmapBuilder hopperOnly = new VlrMvmapBuilder(SymbolTable.MC_1_21_1);
        addHopperMappings(hopperOnly, false, true, false);
        VesselSuite.ServerTickKeyReader rh =
            VesselLiveReaders.bindServerTickKeyReader(HostAbi.MC_1_21_1, hopperOnly.build(), cl, tickSup);
        check(rh != null, "vlr hopper-only binds");
        VesselSuite.HopperTickKey hkMin = new VesselSuite.HopperTickKey();
        FakeHopper hCd = new FakeHopper();
        hCd.setCooldown(5);
        check(rh.readHopperTick(
            new FakeLevel(new FakeResourceKey("minecraft:overworld")),
            new FakePosModern(1, 2, 3), new FakeBlockState(9), hCd, hkMin),
            "vlr hopper-only reads without optional fields");
        checkEq(9, hkMin.blockState, "vlr hopper-only stateId");
        check(!hkMin.redstoneLocked, "vlr hopper-only redstoneLocked defaults false");
        check(!rh.readGoalTick(new FakeGoalSelector(), new VesselSuite.GoalTickKey()),
            "vlr hopper-only goal fails open");

        // Null returns: 1.7.10, null sym, null tickSupplier, unsupported version, empty, missing tick().
        SymbolTable empty21 = new VlrMvmapBuilder(SymbolTable.MC_1_21_1).build();
        check(VesselLiveReaders.bindServerTickKeyReader(HostAbi.MC_1_7_10, goalOnly.build(), cl, tickSup) == null,
            "vlr server tick null on 1.7.10");
        check(VesselLiveReaders.bindServerTickKeyReader(HostAbi.MC_1_21_1, null, cl, tickSup) == null,
            "vlr server tick null sym");
        check(VesselLiveReaders.bindServerTickKeyReader(HostAbi.MC_1_21_1, goalOnly.build(), cl, null) == null,
            "vlr server tick null tickSupplier");
        check(VesselLiveReaders.bindServerTickKeyReader(12345, goalOnly.build(), cl, tickSup) == null,
            "vlr server tick bad version");
        check(VesselLiveReaders.bindServerTickKeyReader(HostAbi.MC_1_21_1, empty21, cl, tickSup) == null,
            "vlr server tick empty sym");
        VlrMvmapBuilder noTick = new VlrMvmapBuilder(SymbolTable.MC_1_21_1);
        noTick.cls(VesselLiveReaders.CLS_GOAL_SELECTOR, FakeGoalSelectorNoTick.class)
            .mth(VesselLiveReaders.CLS_GOAL_SELECTOR, "tick", "()V", "missing", "()V");
        check(VesselLiveReaders.bindServerTickKeyReader(HostAbi.MC_1_21_1, noTick.build(), cl, tickSup) == null,
            "vlr goal missing tick() returns null");
    }

    private static void testVesselLiveReadersAttachAllIfReady() {
        ClassLoader cl = VesselHudCacheBridgeTest.class.getClassLoader();
        LongSupplier zero = new LongSupplier() {
            @Override
            public long getAsLong() {
                return 0L;
            }
        };

        // 26.1.2 full suite -> 4 attached, idempotent on second call (no clobber).
        VlrMvmapBuilder b26 = new VlrMvmapBuilder(SymbolTable.MC_26_1_2);
        addModernEntityMappings(b26, false);
        addModernBeMappings(b26);
        b26.cls(VesselLiveReaders.CLS_LIGHTMAP_RENDER_STATE, FakeLmAllPrims.class);
        addHopperMappings(b26, true, false, false);
        addGoalMappings(b26);
        SymbolTable sym26 = b26.build();

        VesselSuite suite26 = new VesselSuite(1, "vlr26");
        try {
            int n = VesselLiveReaders.attachAllIfReady(HostAbi.MC_26_1_2, sym26, cl, suite26, zero, zero);
            checkEq(4, n, "vlr attachAll 26.1.2 count");
            VesselSuite.EntityAabbReader er = suite26.entityAabbReader();
            VesselSuite.BlockEntityPosReader ber = suite26.blockEntityPosReader();
            ToLongFunction<Object> lmp = suite26.lightmapRenderStateKeyProvider();
            VesselSuite.ServerTickKeyReader str = suite26.serverTickKeyReader();
            check(er != null && ber != null && lmp != null && str != null, "vlr attachAll 26.1.2 all set");
            checkEq(0, VesselLiveReaders.attachAllIfReady(HostAbi.MC_26_1_2, sym26, cl, suite26, zero, zero),
                "vlr attachAll 26.1.2 does not clobber existing");
            check(suite26.entityAabbReader() == er && suite26.blockEntityPosReader() == ber
                && suite26.lightmapRenderStateKeyProvider() == lmp
                && suite26.serverTickKeyReader() == str,
                "vlr attachAll 26.1.2 preserves exact instances");
        } finally {
            suite26.resetForTest();
        }

        // 1.21.1 -> 3 attached (no 26.1.2 lightmap render-state provider).
        VlrMvmapBuilder b21 = new VlrMvmapBuilder(SymbolTable.MC_1_21_1);
        addModernEntityMappings(b21, false);
        addModernBeMappings(b21);
        b21.cls(VesselLiveReaders.CLS_LIGHTMAP_RENDER_STATE, FakeLmAllPrims.class);
        addGoalMappings(b21);
        VesselSuite suite21 = new VesselSuite(1, "vlr21");
        try {
            checkEq(3, VesselLiveReaders.attachAllIfReady(HostAbi.MC_1_21_1, b21.build(), cl, suite21, zero, zero),
                "vlr attachAll 1.21.1 count");
            check(suite21.lightmapRenderStateKeyProvider() == null, "vlr attachAll 1.21.1 skips lm26");
        } finally {
            suite21.resetForTest();
        }

        // 1.7.10 -> 2 attached.
        VlrMvmapBuilder b17 = new VlrMvmapBuilder(SymbolTable.MC_1_7_10);
        addEntity17Mappings(b17, false);
        addTile17Mappings(b17);
        VesselSuite suite17 = new VesselSuite(1, "vlr17");
        try {
            checkEq(2, VesselLiveReaders.attachAllIfReady(HostAbi.MC_1_7_10, b17.build(), cl, suite17, zero, zero),
                "vlr attachAll 1.7.10 count");
            check(suite17.entityAabbReader() != null && suite17.blockEntityPosReader() != null
                && suite17.lightmapRenderStateKeyProvider() == null
                && suite17.serverTickKeyReader() == null,
                "vlr attachAll 1.7.10 slots");
        } finally {
            suite17.resetForTest();
        }

        // Null / empty / 4-arg convenience.
        checkEq(0, VesselLiveReaders.attachAllIfReady(HostAbi.MC_26_1_2, sym26, cl, null, zero, zero),
            "vlr attachAll null suite");
        VesselSuite emptySuite = new VesselSuite(1, "vlr-empty");
        try {
            checkEq(0, VesselLiveReaders.attachAllIfReady(HostAbi.MC_26_1_2, null, cl, emptySuite),
                "vlr attachAll null sym");
            checkEq(0, VesselLiveReaders.attachAllIfReady(
                HostAbi.MC_1_21_1, new VlrMvmapBuilder(SymbolTable.MC_1_21_1).build(), cl, emptySuite),
                "vlr attachAll empty sym");
            checkEq(3, VesselLiveReaders.attachAllIfReady(HostAbi.MC_26_1_2, sym26, cl, emptySuite),
                "vlr attachAll 4-arg skips serverTickKeyReader");
            check(emptySuite.serverTickKeyReader() == null, "vlr attachAll 4-arg serverTick null");
        } finally {
            emptySuite.resetForTest();
        }
    }

    private static WeakReference<Object> registerEphemeralGoalSelector(ReferenceQueue<Object> queue) {
        Object ephemeral = new Object();
        int id = VesselLiveReaders.goalSelectorId(ephemeral);
        check(id != 0, "ephemeral goal selector gets non-zero id");
        return new WeakReference<Object>(ephemeral, queue);
    }

    private static void testVesselLiveReadersGoalSelectorIdentityNoCollision() {
        ClassLoader cl = VesselHudCacheBridgeTest.class.getClassLoader();
        checkEq(0, VesselLiveReaders.goalSelectorId(null), "vlr goalSelectorId(null) is 0");

        VlrMvmapBuilder b = new VlrMvmapBuilder(SymbolTable.MC_1_21_1);
        addGoalMappings(b);
        final AtomicLong tick = new AtomicLong(100L);
        VesselSuite.ServerTickKeyReader reader = VesselLiveReaders.bindServerTickKeyReader(
            HostAbi.MC_1_21_1,
            b.build(),
            cl,
            new LongSupplier() {
                @Override
                public long getAsLong() {
                    return tick.get();
                }
            }
        );
        check(reader != null, "vlr goal reader bound for collision test");

        FakeGoalSelector gsA = new FakeGoalSelector();
        FakeGoalSelector gsB = new FakeGoalSelector();
        Object throwingA = new Object() {
            @Override
            public int hashCode() {
                throw new AssertionError("hashCode must not be called");
            }

            @Override
            public boolean equals(Object obj) {
                throw new AssertionError("equals must not be called");
            }
        };
        Object throwingB = new Object() {
            @Override
            public int hashCode() {
                throw new AssertionError("hashCode must not be called");
            }

            @Override
            public boolean equals(Object obj) {
                return true;
            }
        };

        VesselLiveReaders.selectorIdentityHashForTest = new ToIntFunction<Object>() {
            @Override
            public int applyAsInt(Object value) {
                return 0x1234567;
            }
        };
        try {
            int idA = VesselLiveReaders.goalSelectorId(gsA);
            int idB = VesselLiveReaders.goalSelectorId(gsB);
            check(idA != 0 && idB != 0, "colliding-hash selectors receive non-zero ids");
            check(idA != idB, "distinct selectors with identical identityHashCode get distinct ids");
            checkEq(idA, VesselLiveReaders.goalSelectorId(gsA), "selector A id is stable");
            checkEq(idB, VesselLiveReaders.goalSelectorId(gsB), "selector B id is stable");

            VesselSuite.GoalTickKey keyA = new VesselSuite.GoalTickKey();
            VesselSuite.GoalTickKey keyB = new VesselSuite.GoalTickKey();
            check(reader.readGoalTick(gsA, keyA), "readGoalTick A");
            check(reader.readGoalTick(gsB, keyB), "readGoalTick B");
            checkEq(VesselLiveReaders.GOAL_SELECTOR_IDENTITY_ENTITY_ID, keyA.entityId, "keyA entityId");
            checkEq(VesselLiveReaders.GOAL_SELECTOR_IDENTITY_ENTITY_ID, keyB.entityId, "keyB entityId");
            checkEq(idA, keyA.goalOrSelectorId, "keyA uses unique goalSelectorId");
            checkEq(idB, keyB.goalOrSelectorId, "keyB uses unique goalSelectorId");

            VesselServerAccel.GoalCooldownTable table = new VesselServerAccel.GoalCooldownTable();
            table.setEnabled(true);
            check(table.setCooldown(keyA.entityId, keyA.goalOrSelectorId, 100L, 5L), "arm cooldown for A");
            check(!table.shouldRunGoal(keyA.entityId, keyA.goalOrSelectorId, 101L),
                "selector A is suppressed at tick 101");
            check(table.shouldRunGoal(keyB.entityId, keyB.goalOrSelectorId, 101L),
                "selector B is not suppressed by selector A's cooldown at tick 101");

            int tIdA = VesselLiveReaders.goalSelectorId(throwingA);
            int tIdB = VesselLiveReaders.goalSelectorId(throwingB);
            check(tIdA != 0 && tIdB != 0 && tIdA != tIdB && tIdA != idA && tIdB != idB,
                "equals/hashCode-throwing selectors stay distinct by identity");
        } finally {
            VesselLiveReaders.selectorIdentityHashForTest = null;
        }

        // Verify collected selectors are expunged via ReferenceQueue without pinning.
        Object liveSentinel = new Object();
        int liveId = VesselLiveReaders.goalSelectorId(liveSentinel);
        Object[] pinned = new Object[] { gsA, gsB, throwingA, throwingB, liveSentinel };
        int baseline = VesselLiveReaders.trackedGoalSelectorIdCountForTest();
        ReferenceQueue<Object> probeQueue = new ReferenceQueue<Object>();
        WeakReference<Object> ephemRef = registerEphemeralGoalSelector(probeQueue);
        boolean expunged = false;
        for (int attempt = 0; attempt < 80; attempt++) {
            System.gc();
            try {
                if (probeQueue.remove(20L) != null || ephemRef.get() == null) {
                    if (VesselLiveReaders.trackedGoalSelectorIdCountForTest() <= baseline) {
                        expunged = true;
                        break;
                    }
                    Thread.yield();
                }
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new AssertionError("interrupted waiting for selector GC", e);
            }
        }
        check(expunged, "collected ephemeral goal selector expunged without pinning");
        checkEq(liveId, VesselLiveReaders.goalSelectorId(liveSentinel), "live sentinel id preserved after GC");
        checkEq(5, pinned.length, "keep test selectors reachable until GC check completes");
    }

    private static void testVesselLiveReadersAttachAllIfReadyConcurrency() {
        final ClassLoader cl = VesselHudCacheBridgeTest.class.getClassLoader();
        final LongSupplier zero = new LongSupplier() {
            @Override
            public long getAsLong() {
                return 0L;
            }
        };
        VlrMvmapBuilder b26 = new VlrMvmapBuilder(SymbolTable.MC_26_1_2);
        addModernEntityMappings(b26, false);
        addModernBeMappings(b26);
        b26.cls(VesselLiveReaders.CLS_LIGHTMAP_RENDER_STATE, FakeLmAllPrims.class);
        addHopperMappings(b26, true, false, false);
        addGoalMappings(b26);
        final SymbolTable sym26 = b26.build();

        final VesselSuite.EntityAabbReader customEr = new VesselSuite.EntityAabbReader() {
            @Override
            public boolean readEntityAabb(Object entity, double[] outMinMax6) {
                return false;
            }
        };
        final VesselSuite.BlockEntityPosReader customBer = new VesselSuite.BlockEntityPosReader() {
            @Override
            public boolean readBlockEntityPos(Object blockEntity, int[] outXyz3) {
                return false;
            }
        };
        final ToLongFunction<Object> customLmp = new ToLongFunction<Object>() {
            @Override
            public long applyAsLong(Object value) {
                return 99L;
            }
        };
        final VesselSuite.ServerTickKeyReader customStr = new VesselSuite.ServerTickKeyReader() {};

        // 1. All 4 slots raced with custom readers -> count 0, every custom reader survives.
        VesselSuite suiteAll = new VesselSuite(1, "vlr-race-all");
        try {
            check(!suiteAll.setEntityAabbReaderIfAbsent(null), "setEntityAabbReaderIfAbsent(null) false");
            check(!suiteAll.setBlockEntityPosReaderIfAbsent(null), "setBlockEntityPosReaderIfAbsent(null) false");
            check(!suiteAll.setLightmapRenderStateKeyProviderIfAbsent(null),
                "setLightmapRenderStateKeyProviderIfAbsent(null) false");
            check(!suiteAll.setServerTickKeyReaderIfAbsent(null), "setServerTickKeyReaderIfAbsent(null) false");

            int attachedAll = runAttachRace(
                sym26, cl, suiteAll, zero,
                new boolean[] { true, true, true, true },
                customEr, customBer, customLmp, customStr
            );
            checkEq(0, attachedAll, "attachAllIfReady counts 0 when all 4 slots are won concurrently");
            check(suiteAll.entityAabbReader() == customEr, "custom entityAabbReader survives race");
            check(suiteAll.blockEntityPosReader() == customBer, "custom blockEntityPosReader survives race");
            check(suiteAll.lightmapRenderStateKeyProvider() == customLmp,
                "custom lightmapRenderStateKeyProvider survives race");
            check(suiteAll.serverTickKeyReader() == customStr, "custom serverTickKeyReader survives race");
        } finally {
            VesselLiveReaders.beforeAttachSlotHookForTest = null;
            suiteAll.resetForTest();
        }

        // 2. Partial race (slots 0 and 2 contested, slots 1 and 3 empty) -> count 2.
        VesselSuite suitePartial = new VesselSuite(1, "vlr-race-partial");
        try {
            int attachedPartial = runAttachRace(
                sym26, cl, suitePartial, zero,
                new boolean[] { true, false, true, false },
                customEr, customBer, customLmp, customStr
            );
            checkEq(2, attachedPartial, "attachAllIfReady counts only 2 uncontested slots");
            check(suitePartial.entityAabbReader() == customEr, "partial race keeps custom entityAabbReader");
            check(suitePartial.blockEntityPosReader() != null
                && suitePartial.blockEntityPosReader() != customBer,
                "partial race installs bound blockEntityPosReader");
            check(suitePartial.lightmapRenderStateKeyProvider() == customLmp,
                "partial race keeps custom lightmapRenderStateKeyProvider");
            check(suitePartial.serverTickKeyReader() != null
                && suitePartial.serverTickKeyReader() != customStr,
                "partial race installs bound serverTickKeyReader");
        } finally {
            VesselLiveReaders.beforeAttachSlotHookForTest = null;
            suitePartial.resetForTest();
        }
    }

    private static int runAttachRace(
        final SymbolTable sym26,
        final ClassLoader cl,
        final VesselSuite suite,
        final LongSupplier zero,
        boolean[] installCustom,
        VesselSuite.EntityAabbReader customEr,
        VesselSuite.BlockEntityPosReader customBer,
        ToLongFunction<Object> customLmp,
        VesselSuite.ServerTickKeyReader customStr
    ) {
        final CountDownLatch[] bound = new CountDownLatch[4];
        final CountDownLatch[] resume = new CountDownLatch[4];
        for (int i = 0; i < 4; i++) {
            bound[i] = new CountDownLatch(1);
            resume[i] = new CountDownLatch(1);
        }
        final AtomicInteger attached = new AtomicInteger(-1);
        final AtomicReference<Throwable> err = new AtomicReference<Throwable>();
        VesselLiveReaders.beforeAttachSlotHookForTest = new IntConsumer() {
            @Override
            public void accept(int slot) {
                bound[slot].countDown();
                try {
                    if (!resume[slot].await(5L, TimeUnit.SECONDS)) {
                        err.set(new AssertionError("timed out waiting to resume attach slot " + slot));
                    }
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    err.set(e);
                }
            }
        };
        Thread worker = new Thread(new Runnable() {
            @Override
            public void run() {
                try {
                    attached.set(VesselLiveReaders.attachAllIfReady(
                        HostAbi.MC_26_1_2, sym26, cl, suite, zero, zero));
                } catch (Throwable t) {
                    if (t instanceof VirtualMachineError) {
                        err.set(t);
                        throw (VirtualMachineError) t;
                    }
                    err.set(t);
                } finally {
                    for (int i = 0; i < 4; i++) {
                        bound[i].countDown();
                    }
                }
            }
        }, "vlr-attach-race");
        worker.start();
        try {
            for (int s = 0; s < 4; s++) {
                try {
                    check(bound[s].await(5L, TimeUnit.SECONDS), "worker bound slot " + s);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    throw new AssertionError("interrupted waiting for slot " + s, e);
                }
                if (installCustom[s]) {
                    if (s == 0) {
                        suite.setEntityAabbReader(customEr);
                    } else if (s == 1) {
                        suite.setBlockEntityPosReader(customBer);
                    } else if (s == 2) {
                        suite.setLightmapRenderStateKeyProvider(customLmp);
                    } else {
                        suite.setServerTickKeyReader(customStr);
                    }
                }
                resume[s].countDown();
            }
        } finally {
            for (int s = 0; s < 4; s++) {
                resume[s].countDown();
            }
            VesselLiveReaders.beforeAttachSlotHookForTest = null;
        }
        try {
            worker.join(5000L);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new AssertionError("interrupted joining attach race worker", e);
        }
        check(!worker.isAlive(), "attach race worker exited");
        check(err.get() == null, "attach race worker error: " + err.get());
        return attached.get();
    }
}
