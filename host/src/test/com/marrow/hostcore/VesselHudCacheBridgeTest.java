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
import java.util.Set;
import java.util.concurrent.atomic.AtomicInteger;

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
        testHotbarHashingSensitivity();
        testKeyAndStatsHelpers();
        testReentrantBypass();
        testReflectiveLwjgl3HudGl();
        testReflectiveLwjgl3ShaderFailureCleanup();
        testReflectiveLwjgl2HudGlCoreAndExt();
        testScissorColorMaskClearAndLwjgl2CurrentColor();
        testLwjgl2ErrorPreservationAndLwjgl3CleanupVme();
        testLwjgl2GlEndFailurePreservation();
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
                FakeLwjgl3.class, FakeLwjgl3.class, FakeLwjgl3.class, diag);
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
                FakeLwjgl3.class, FakeLwjgl3.class, null, diag);
        check(glNo33 != null, "Lwjgl3HudGl binds without GL33");
        glNo33.releaseResources();
        check(Lwjgl3HudGl.bindFromClasses(null, FakeLwjgl3.class, FakeLwjgl3.class,
                FakeLwjgl3.class, FakeLwjgl3.class, null, diag) == null, "null class returns null");
    }

    private static void testReflectiveLwjgl3ShaderFailureCleanup() {
        HostDiagRing diag = new HostDiagRing();
        Lwjgl3HudGl gl = Lwjgl3HudGl.bindFromClasses(
                FakeLwjgl3.class, FakeLwjgl3.class, FakeLwjgl3.class,
                FakeLwjgl3.class, FakeLwjgl3.class, null, diag);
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
                FakeLwjgl2.class, FakeLwjgl2Gl30.class, null, diag);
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
        Lwjgl2HudGl glExt = Lwjgl2HudGl.bindFromClasses(
                FakeLwjgl2.class, FakeLwjgl2.class, null,
                null, null, FakeLwjgl2Ext.class, diag);
        check(glExt != null, "Lwjgl2HudGl EXT bound");
        VesselHudCacheBridge bridgeExt = new VesselHudCacheBridge(diag);
        check(bridgeExt.executeHud(key, glExt, draws::incrementAndGet) == Outcome.CACHE_MISS, "L2 EXT miss");
        checkEq(1, FakeGlState.extFboCalls, "L2 EXT genFramebuffersEXT invoked");
        check(FakeGlState.blendFuncCalls > 0, "L2 EXT fell back to glBlendFunc");
        bridgeExt.destroy(glExt);
        checkEq(0, FakeGlState.liveFbos.size(), "L2 EXT 0 live FBOs");
        checkEq(0, FakeGlState.liveTextures.size(), "L2 EXT 0 live textures");

        // Missing both GL30 and EXT returns null.
        check(Lwjgl2HudGl.bindFromClasses(
                FakeLwjgl2.class, FakeLwjgl2.class, null, null, null, null, diag) == null,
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
                FakeLwjgl3.class, FakeLwjgl3.class, FakeLwjgl3.class, diag);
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
                FakeLwjgl2.class, FakeLwjgl2Gl30.class, null, diag);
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
                FakeLwjgl2.class, FakeLwjgl2Gl30.class, null, diag);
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
                FakeLwjgl3.class, FakeLwjgl3.class, null, diag);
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
                FakeLwjgl2.class, FakeLwjgl2Gl30.class, null, diag);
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
                case VesselHudCacheBridge.GL_BLEND_SRC_RGB:
                    return srcRgb;
                case VesselHudCacheBridge.GL_BLEND_DST_RGB:
                    return dstRgb;
                case VesselHudCacheBridge.GL_BLEND_SRC_ALPHA:
                    return srcAlpha;
                case VesselHudCacheBridge.GL_BLEND_DST_ALPHA:
                    return dstAlpha;
                default:
                    return 0;
            }
        }

        @Override
        public void getIntegerv(int pname, int[] out) {
            if (pname == VesselHudCacheBridge.GL_VIEWPORT) {
                System.arraycopy(viewport, 0, out, 0, 4);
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
                return blendEnabled;
            }
            if (cap == VesselHudCacheBridge.GL_SCISSOR_TEST) {
                return scissorEnabled;
            }
            return false;
        }

        @Override
        public void enable(int cap) {
            if (cap == VesselHudCacheBridge.GL_BLEND) {
                blendEnabled = true;
            } else if (cap == VesselHudCacheBridge.GL_SCISSOR_TEST) {
                scissorEnabled = true;
            }
        }

        @Override
        public void disable(int cap) {
            if (cap == VesselHudCacheBridge.GL_BLEND) {
                blendEnabled = false;
            } else if (cap == VesselHudCacheBridge.GL_SCISSOR_TEST) {
                scissorEnabled = false;
            }
        }

        @Override
        public void blendFuncSeparate(int srcRgb, int dstRgb, int srcAlpha, int dstAlpha) {
            this.srcRgb = srcRgb;
            this.dstRgb = dstRgb;
            this.srcAlpha = srcAlpha;
            this.dstAlpha = dstAlpha;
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
        static int blendFuncCalls;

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
            blendFuncCalls = 0;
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
                    return FakeGlState.samplerUnit0;
                case VesselHudCacheBridge.GL_MATRIX_MODE:
                    return FakeGlState.matrixMode;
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
}
