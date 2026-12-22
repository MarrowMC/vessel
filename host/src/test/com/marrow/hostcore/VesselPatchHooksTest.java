package com.marrow.hostcore;

import com.marrow.bridge.MarrowBridge;
import com.marrow.hostcore.VesselPatchHooks.FramePacer;
import com.marrow.hostcore.VesselPatchHooks.QuadInterner;
import com.marrow.hostcore.VesselPatchHooks.RenderFactorCache;
import com.marrow.hostcore.VesselPatchHooks.TelemetrySnapshot;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

/**
 * Pure Java 8 verification suite for {@link VesselPatchHooks}.
 */
public final class VesselPatchHooksTest {
    private static int passed;
    private static int failed;

    private VesselPatchHooksTest() {
    }

    /** Entry point; exits with code {@code 0} when all checks pass, {@code 1} otherwise. */
    public static void main(String[] args) throws Exception {
        try {
            testDisabledBypass();
            testFrustumEntityBlockEntityAndSection();
            testExemptFlagsProximityAndNonFinite();
            testVisibleSectionGridAndWorldUnload();
            testVisibleSectionGridValidationAndMultiSectionEntity();
            testRenderFactorCachesAndInvalidation();
            testFeatureMaskIsolation();
            testDelegatesBenchmarkModeAndRandomTick();
            testDelegateErrorReportingAndFailOpen();
            testOffScreenLeashedFlagsAndVirtualMachineError();
            testLifecycleForwardingAndShutdown();
            testStaleFrustumEpochAcrossDisableUnloadAndInvalidate();
            testCrossThreadTelemetrySnapshotAndReset();
            testConcurrentMultiThreadSafety();
        } finally {
            VesselPatchHooks.resetForTest();
            VesselAotRuntime.onShutdown();
        }
        System.out.println("[VesselPatchHooksTest] passed=" + passed + " failed=" + failed);
        if (failed != 0) {
            System.exit(1);
        }
    }

    private static void setBit(
        long[] bits,
        int originSx,
        int originSy,
        int originSz,
        int sizeX,
        int sizeY,
        int sizeZ,
        int sx,
        int sy,
        int sz
    ) {
        int slot = VesselPatchHooks.sectionGridSlot(
            originSx, originSy, originSz, sizeX, sizeY, sizeZ, sx, sy, sz
        );
        check(slot >= 0, "valid grid slot for (" + sx + "," + sy + "," + sz + ")");
        bits[slot >>> 6] |= (1L << (slot & 63));
    }

    private static void checkAllCountersZero(String label) {
        TelemetrySnapshot s = VesselPatchHooks.snapshot();
        checkEq(0L, s.entitiesTested(), label + " entitiesTested");
        checkEq(0L, s.entitiesCulled(), label + " entitiesCulled");
        checkEq(0L, s.blockEntitiesTested(), label + " blockEntitiesTested");
        checkEq(0L, s.blockEntitiesCulled(), label + " blockEntitiesCulled");
        checkEq(0L, s.sectionsTested(), label + " sectionsTested");
        checkEq(0L, s.sectionsCulled(), label + " sectionsCulled");
        checkEq(0L, s.lightmapSkips(), label + " lightmapSkips");
        checkEq(0L, s.fogSkips(), label + " fogSkips");
        checkEq(0L, s.skySkips(), label + " skySkips");
        checkEq(0L, s.quadsInterned(), label + " quadsInterned");
        checkEq(0L, s.randomTickSkips(), label + " randomTickSkips");
    }

    private static void testDisabledBypass() {
        VesselPatchHooks.resetForTest();
        check(!VesselPatchHooks.ENABLED, "ENABLED defaults to false");
        check(!VesselPatchHooks.isEnabled(), "isEnabled false");
        checkEq(VesselPatchHooks.MASK_ALL, VesselPatchHooks.featureMask(), "featureMask defaults to MASK_ALL");

        final AtomicInteger internCalls = new AtomicInteger();
        final AtomicInteger pacerCalls = new AtomicInteger();
        final AtomicInteger cacheCalls = new AtomicInteger();
        final int[] canonical = new int[] { 7, 8, 9 };
        VesselPatchHooks.registerQuadInterner(new QuadInterner() {
            @Override
            public int[] intern(int[] vertices) {
                internCalls.incrementAndGet();
                return canonical;
            }
        });
        VesselPatchHooks.registerFramePacer(new FramePacer() {
            @Override
            public long computeFrameSleepNs(
                boolean focused, boolean minimized, boolean hovered,
                boolean worldLoading, boolean benchmarkMode, double secondsSinceInput
            ) {
                pacerCalls.incrementAndGet();
                return 50_000_000L;
            }
        });
        VesselPatchHooks.registerRenderFactorCache(new RenderFactorCache() {
            @Override
            public boolean shouldRecomputeLightmap(long envKey) {
                cacheCalls.incrementAndGet();
                return false;
            }

            @Override
            public boolean shouldRecomputeFog(long envKey) {
                cacheCalls.incrementAndGet();
                return false;
            }

            @Override
            public boolean shouldRecomputeSky(long envKey) {
                cacheCalls.incrementAndGet();
                return false;
            }
        });

        VesselPatchHooks.beginFrame(0, 8.0, 72.0, 8.0, 0.0f, 0.0f, 70.0f, 16.0f / 9.0f, 0.05f, 256.0f, 1L);
        check(VesselPatchHooks.shouldRenderEntity(0.0, 70.0, -100.0, 1.0, 72.0, -99.0, 0), "disabled entity true");
        check(VesselPatchHooks.shouldRenderBlockEntity(0, 70, -100, 0), "disabled blockEntity true");
        check(VesselPatchHooks.shouldRenderSection(0, 4, -5), "disabled section true");
        check(VesselPatchHooks.shouldRecomputeLightmap(1L), "disabled lightmap true (1)");
        check(VesselPatchHooks.shouldRecomputeLightmap(1L), "disabled lightmap true (2)");
        check(VesselPatchHooks.shouldRecomputeFog(2L), "disabled fog true");
        check(VesselPatchHooks.shouldRecomputeSky(3L), "disabled sky true");
        int[] raw = new int[] { 7, 8, 9 };
        check(VesselPatchHooks.internQuadVertices(raw) == raw, "disabled intern returns same ref");
        check(VesselPatchHooks.shouldRandomTickSection(0), "disabled randomTick(0) fails open true");
        check(!VesselPatchHooks.shouldBatchImmediate(), "disabled shouldBatchImmediate false");
        checkEq(0L, VesselPatchHooks.computeFrameSleepNs(false, true, false, false, false, 60.0), "disabled sleep 0");

        checkEq(0, internCalls.get(), "disabled interner never called");
        checkEq(0, pacerCalls.get(), "disabled pacer never called");
        checkEq(0, cacheCalls.get(), "disabled renderFactorCache never called");
        checkAllCountersZero("disabled");
        check(!VesselPatchHooks.snapshot().enabled(), "snapshot enabled false");

        // Even after enabling without calling beginFrame first, frustum checks fail open.
        VesselPatchHooks.setEnabled(true);
        check(VesselPatchHooks.shouldRenderEntity(0.0, 70.0, -100.0, 1.0, 72.0, -99.0, 0), "no beginFrame entity true");
        check(VesselPatchHooks.shouldRenderBlockEntity(0, 70, -100, 0), "no beginFrame BE true");
        check(VesselPatchHooks.shouldRenderSection(0, 4, -5), "no beginFrame section true");
        checkEq(0L, VesselPatchHooks.snapshot().entitiesCulled(), "no beginFrame entitiesCulled 0");
    }

    private static void testFrustumEntityBlockEntityAndSection() {
        VesselPatchHooks.resetForTest();
        VesselPatchHooks.setEnabled(true);
        // Camera at (8, 72, 8) in section (0, 4, 0), yaw=0 looking +Z.
        VesselPatchHooks.beginFrame(0, 8.0, 72.0, 8.0, 0.0f, 0.0f, 70.0f, 16.0f / 9.0f, 0.05f, 256.0f, 1L);

        // Entities: ahead (+Z) visible, far behind (-Z) culled, beyond far plane culled.
        check(VesselPatchHooks.shouldRenderEntity(7.5, 71.0, 40.0, 8.5, 73.0, 41.0, 0), "entity ahead visible");
        check(!VesselPatchHooks.shouldRenderEntity(7.5, 71.0, -40.0, 8.5, 73.0, -39.0, 0), "entity behind culled");
        check(!VesselPatchHooks.shouldRenderEntity(7.5, 71.0, 300.0, 8.5, 73.0, 301.0, 0), "entity past far culled");

        // Block entities: ahead visible, far behind culled.
        check(VesselPatchHooks.shouldRenderBlockEntity(8, 72, 40, 0), "BE ahead visible");
        check(!VesselPatchHooks.shouldRenderBlockEntity(8, 72, -40, 0), "BE behind culled");

        // Sections: ahead visible, behind culled, far-plane leaf pad keeps grazing section visible.
        check(VesselPatchHooks.shouldRenderSection(0, 4, 2), "section ahead visible");
        check(!VesselPatchHooks.shouldRenderSection(0, 4, -2), "section behind culled");
        check(!VesselPatchHooks.shouldRenderSection(0, 4, -1), "section strictly behind culled");

        // Grazing section just past near plane by 0.04 (< 1/16 = 0.0625 leaf pad).
        // Section (0, 4, -1) spans z in [-16, 0]. Camera at z = 0.0, near = 0.05 -> near plane at z = 0.05.
        // Section + pad reaches z = 0.0625 >= 0.05 -> stays visible.
        VesselPatchHooks.beginFrame(0, 8.0, 72.0, 0.0, 0.0f, 0.0f, 70.0f, 16.0f / 9.0f, 0.05f, 256.0f, 2L);
        check(VesselPatchHooks.shouldRenderSection(0, 4, -1), "section grazing near plane within leaf pad visible");

        // Large world coordinate precision (10,000,000 blocks).
        double big = 10_000_000.0d;
        VesselPatchHooks.beginFrame(0, big, 72.0, big, 0.0f, 0.0f, 70.0f, 16.0f / 9.0f, 0.05f, 256.0f, 3L);
        check(VesselPatchHooks.shouldRenderEntity(big - 0.5, 71.0, big + 40.0, big + 0.5, 73.0, big + 41.0, 0), "far coord ahead visible");
        check(!VesselPatchHooks.shouldRenderEntity(big - 0.5, 71.0, big - 40.0, big + 0.5, 73.0, big - 39.0, 0), "far coord behind culled");

        TelemetrySnapshot snap = VesselPatchHooks.snapshot();
        checkEq(5L, snap.entitiesTested(), "entitiesTested");
        checkEq(3L, snap.entitiesCulled(), "entitiesCulled");
        checkEq(2L, snap.blockEntitiesTested(), "blockEntitiesTested");
        checkEq(1L, snap.blockEntitiesCulled(), "blockEntitiesCulled");
        checkEq(4L, snap.sectionsTested(), "sectionsTested");
        checkEq(2L, snap.sectionsCulled(), "sectionsCulled");
    }

    private static void testExemptFlagsProximityAndNonFinite() {
        VesselPatchHooks.resetForTest();
        VesselPatchHooks.setEnabled(true);
        VesselPatchHooks.beginFrame(0, 8.0, 72.0, 8.0, 0.0f, 0.0f, 70.0f, 16.0f / 9.0f, 0.05f, 256.0f, 1L);

        int[] exemptFlags = new int[] {
            VesselPatchHooks.CULL_FLAG_BEACON,
            VesselPatchHooks.CULL_FLAG_END_PORTAL,
            VesselPatchHooks.CULL_FLAG_BOSS,
            VesselPatchHooks.CULL_FLAG_GLOWING,
            VesselPatchHooks.CULL_FLAG_ALWAYS_VISIBLE
        };
        for (int i = 0; i < exemptFlags.length; i++) {
            int flag = exemptFlags[i];
            check(
                VesselPatchHooks.shouldRenderEntity(7.5, 71.0, -80.0, 8.5, 73.0, -79.0, flag),
                "exempt entity behind camera flag=" + flag
            );
            check(
                VesselPatchHooks.shouldRenderBlockEntity(8, 72, -80, flag),
                "exempt BE behind camera flag=" + flag
            );
        }

        // Immediate proximity: same section (0, 4, 0) and adjacent section (0, 4, -1) behind camera stay visible.
        check(VesselPatchHooks.shouldRenderEntity(7.5, 71.0, 1.0, 8.5, 73.0, 2.0, 0), "entity same section behind visible");
        check(VesselPatchHooks.shouldRenderEntity(7.5, 71.0, -10.0, 8.5, 73.0, -9.0, 0), "entity adjacent section behind visible");
        check(VesselPatchHooks.shouldRenderBlockEntity(8, 72, 1, 0), "BE same section behind visible");
        check(VesselPatchHooks.shouldRenderBlockEntity(8, 72, -10, 0), "BE adjacent section behind visible");

        // 2 sections behind (-2) is outside 1-section proximity radius and culled.
        check(!VesselPatchHooks.shouldRenderEntity(7.5, 71.0, -20.0, 8.5, 73.0, -19.0, 0), "entity 2 sections behind culled");
        check(!VesselPatchHooks.shouldRenderBlockEntity(8, 72, -17, 0), "BE at z=-17 (sec -2) culled");

        // Non-finite, inverted, and extreme out-of-range AABBs fail open.
        check(VesselPatchHooks.shouldRenderEntity(Double.NaN, 0.0, -80.0, 1.0, 1.0, -79.0, 0), "NaN AABB fails open");
        check(VesselPatchHooks.shouldRenderEntity(0.0, Double.NEGATIVE_INFINITY, -80.0, 1.0, 1.0, -79.0, 0), "-Inf AABB fails open");
        check(VesselPatchHooks.shouldRenderEntity(0.0, 0.0, -80.0, Double.POSITIVE_INFINITY, 1.0, -79.0, 0), "+Inf AABB fails open");
        check(VesselPatchHooks.shouldRenderEntity(10.0, 0.0, -80.0, 5.0, 1.0, -79.0, 0), "inverted AABB fails open");
        check(VesselPatchHooks.shouldRenderEntity(-1.0e20, 0.0, -1.0e20, -1.0e20 + 1.0, 1.0, -1.0e20 + 1.0, 0), "huge AABB fails open");

        // Extreme int block entity behind camera fails safely without overflow.
        check(!VesselPatchHooks.shouldRenderBlockEntity(Integer.MIN_VALUE, 0, Integer.MIN_VALUE, 0), "MIN_VALUE BE handled");
        check(VesselPatchHooks.shouldRenderBlockEntity(Integer.MIN_VALUE, 0, Integer.MIN_VALUE, VesselPatchHooks.CULL_FLAG_BEACON), "MIN_VALUE beacon exempt");

        // Invalid camera pose in beginFrame causes fail-open.
        VesselPatchHooks.beginFrame(0, Double.NaN, 72.0, 8.0, 0.0f, 0.0f, 70.0f, 1.5f, 0.05f, 256.0f, 2L);
        check(VesselPatchHooks.shouldRenderSection(0, 4, -5), "NaN camX fails open");
        VesselPatchHooks.beginFrame(0, 8.0, 72.0, 8.0, 0.0f, 0.0f, 0.0f, 1.5f, 0.05f, 256.0f, 3L);
        check(VesselPatchHooks.shouldRenderEntity(7.5, 71.0, -80.0, 8.5, 73.0, -79.0, 0), "zero fov fails open");
    }

    private static void testVisibleSectionGridAndWorldUnload() {
        VesselPatchHooks.resetForTest();
        VesselPatchHooks.setEnabled(true);
        VesselPatchHooks.beginFrame(0, 8.0, 72.0, 8.0, 0.0f, 0.0f, 70.0f, 16.0f / 9.0f, 0.05f, 256.0f, 1L);

        // Grid covering [-2..2] x [2..6] x [-2..4] (5 x 5 x 7 = 175 sections -> 3 longs).
        int ox = -2;
        int oy = 2;
        int oz = -2;
        int sx = 5;
        int sy = 5;
        int sz = 7;
        int words = VesselPatchHooks.requiredVisibleGridWords(sx, sy, sz);
        checkEq(3, words, "requiredVisibleGridWords(5,5,7)");
        long[] bits = new long[words];
        // Mark only (0, 4, 3) visible; leave (0, 4, 2) occluded (0).
        setBit(bits, ox, oy, oz, sx, sy, sz, 0, 4, 3);
        VesselPatchHooks.setVisibleSectionGrid(ox, oy, oz, sx, sy, sz, bits);
        check(VesselPatchHooks.hasVisibleSectionGrid(), "grid attached");

        check(!VesselPatchHooks.shouldRenderSection(0, 4, 2), "occluded section in frustum returns false");
        check(VesselPatchHooks.shouldRenderSection(0, 4, 3), "visible section in frustum returns true");
        // Out-of-grid section ahead (z section 6 -> world z in [96, 112], inside frustum) fails open.
        check(VesselPatchHooks.shouldRenderSection(0, 4, 6), "out-of-grid section fails open true");

        // Entity and block entity inside occluded section (0, 4, 2) (world z in [32, 48]).
        check(!VesselPatchHooks.shouldRenderEntity(7.5, 71.0, 36.0, 8.5, 73.0, 37.0, 0), "entity in occluded section culled");
        check(!VesselPatchHooks.shouldRenderBlockEntity(8, 72, 36, 0), "BE in occluded section culled");

        // Exempt beacon/end portal in occluded section stays visible.
        check(VesselPatchHooks.shouldRenderBlockEntity(8, 72, 36, VesselPatchHooks.CULL_FLAG_BEACON), "beacon in occluded section visible");
        check(VesselPatchHooks.shouldRenderBlockEntity(8, 72, 36, VesselPatchHooks.CULL_FLAG_END_PORTAL), "end portal in occluded section visible");
        check(VesselPatchHooks.shouldRenderEntity(7.5, 71.0, 36.0, 8.5, 73.0, 37.0, VesselPatchHooks.CULL_FLAG_BEACON), "beacon entity in occluded section visible");

        // Entity and block entity inside visible section (0, 4, 3) (world z in [48, 64]).
        check(VesselPatchHooks.shouldRenderEntity(7.5, 71.0, 52.0, 8.5, 73.0, 53.0, 0), "entity in visible section visible");
        check(VesselPatchHooks.shouldRenderBlockEntity(8, 72, 52, 0), "BE in visible section visible");

        // onWorldUnload clears snapshot and advances frame generation so stale frustum fails open until next beginFrame.
        VesselPatchHooks.onWorldUnload(0);
        check(!VesselPatchHooks.hasVisibleSectionGrid(), "onWorldUnload clears grid");
        check(VesselPatchHooks.shouldRenderSection(0, 4, 2), "section visible after onWorldUnload clears grid");
        check(VesselPatchHooks.shouldRenderSection(0, 4, -2), "section behind fails open after onWorldUnload until next beginFrame");
        VesselPatchHooks.beginFrame(0, 8.0, 72.0, 8.0, 0.0f, 0.0f, 70.0f, 16.0f / 9.0f, 0.05f, 256.0f, 2L);
        check(!VesselPatchHooks.shouldRenderSection(0, 4, -2), "section behind culled again after next beginFrame");
    }

    private static void testVisibleSectionGridValidationAndMultiSectionEntity() {
        VesselPatchHooks.resetForTest();
        VesselPatchHooks.setEnabled(true);
        VesselPatchHooks.beginFrame(0, 8.0, 72.0, 8.0, 0.0f, 0.0f, 70.0f, 16.0f / 9.0f, 0.05f, 256.0f, 1L);

        // Invalid dimensions, oversized volumes, null/truncated arrays clear snapshot safely.
        checkEq(0, VesselPatchHooks.requiredVisibleGridWords(0, 4, 4), "zero dim -> 0 words");
        checkEq(0, VesselPatchHooks.requiredVisibleGridWords(4, -1, 4), "neg dim -> 0 words");
        checkEq(0, VesselPatchHooks.requiredVisibleGridWords(2048, 2048, 2048), "overflow dim -> 0 words");
        checkEq(-1, VesselPatchHooks.sectionGridSlot(0, 0, 0, 2, 2, 2, 2, 0, 0), "oob slot -> -1");
        checkEq(-1, VesselPatchHooks.sectionGridSlot(Integer.MIN_VALUE, 0, 0, 2, 2, 2, Integer.MAX_VALUE, 0, 0), "overflow diff slot -> -1");

        VesselPatchHooks.setVisibleSectionGrid(0, 4, 2, 2, 1, 2, new long[1]);
        check(VesselPatchHooks.hasVisibleSectionGrid(), "valid grid attached");
        VesselPatchHooks.setVisibleSectionGrid(0, 4, 2, 10, 10, 10, new long[1]);
        check(!VesselPatchHooks.hasVisibleSectionGrid(), "truncated bits clears grid");
        VesselPatchHooks.setVisibleSectionGrid(0, 4, 2, 1, 1, 1, new long[1]);
        VesselPatchHooks.setVisibleSectionGrid(0, 4, 2, 1, 1, 1, null);
        check(!VesselPatchHooks.hasVisibleSectionGrid(), "null bits clears grid");

        // Multi-section entity across [0..1] x [4] x [2..3], with only (0, 4, 3) visible.
        long[] bits = new long[1];
        setBit(bits, 0, 4, 2, 2, 2, 2, 0, 4, 3);
        VesselPatchHooks.setVisibleSectionGrid(0, 4, 2, 2, 2, 2, bits);

        // Straddles occluded (0, 4, 2) and visible (0, 4, 3) -> visible.
        check(VesselPatchHooks.shouldRenderEntity(7.0, 71.0, 47.0, 8.0, 72.0, 49.0, 0), "straddling visible section stays visible");
        // Straddles occluded (0, 4, 2) and occluded (1, 4, 2) -> culled.
        check(!VesselPatchHooks.shouldRenderEntity(15.0, 71.0, 36.0, 17.0, 72.0, 37.0, 0), "straddling two occluded sections culled");
        // Straddles occluded (0, 4, 2) and out-of-grid (-1, 4, 2) -> fails open visible.
        check(VesselPatchHooks.shouldRenderEntity(-1.0, 71.0, 36.0, 1.0, 72.0, 37.0, 0), "straddling occluded and oob fails open");

        // Giant entity spanning > MAX_ENTITY_CAVE_SECTIONS (3x2x2 = 12 sections) in all-zero grid fails open.
        long[] allZero = new long[VesselPatchHooks.requiredVisibleGridWords(4, 4, 4)];
        VesselPatchHooks.setVisibleSectionGrid(-1, 3, 2, 4, 4, 4, allZero);
        check(VesselPatchHooks.shouldRenderEntity(-10.0, 60.0, 35.0, 30.0, 85.0, 60.0, 0), "giant entity fails open");
    }

    private static void testRenderFactorCachesAndInvalidation() {
        VesselPatchHooks.resetForTest();
        VesselPatchHooks.setEnabled(true);
        VesselPatchHooks.beginFrame(0, 8.0, 72.0, 8.0, 0.0f, 0.0f, 70.0f, 16.0f / 9.0f, 0.05f, 256.0f, 1L);

        // First call with 0L (default long value) must still return true.
        check(VesselPatchHooks.shouldRecomputeLightmap(0L), "lightmap first frame (0L) true");
        check(!VesselPatchHooks.shouldRecomputeLightmap(0L), "lightmap steady (0L) false");
        check(VesselPatchHooks.shouldRecomputeLightmap(99L), "lightmap key change true");
        check(!VesselPatchHooks.shouldRecomputeLightmap(99L), "lightmap steady (99L) false");

        check(VesselPatchHooks.shouldRecomputeFog(0L), "fog first frame (0L) true");
        check(!VesselPatchHooks.shouldRecomputeFog(0L), "fog steady (0L) false");
        check(VesselPatchHooks.shouldRecomputeFog(42L), "fog key change true");
        check(!VesselPatchHooks.shouldRecomputeFog(42L), "fog steady (42L) false");

        check(VesselPatchHooks.shouldRecomputeSky(0L), "sky first frame (0L) true");
        check(!VesselPatchHooks.shouldRecomputeSky(0L), "sky steady (0L) false");
        check(VesselPatchHooks.shouldRecomputeSky(77L), "sky key change true");
        check(!VesselPatchHooks.shouldRecomputeSky(77L), "sky steady (77L) false");

        // Same dimension on next frame preserves steady cache.
        VesselPatchHooks.beginFrame(0, 9.0, 72.0, 8.0, 0.0f, 0.0f, 70.0f, 16.0f / 9.0f, 0.05f, 256.0f, 2L);
        check(!VesselPatchHooks.shouldRecomputeLightmap(99L), "lightmap steady across same dim");
        check(!VesselPatchHooks.shouldRecomputeFog(42L), "fog steady across same dim");
        check(!VesselPatchHooks.shouldRecomputeSky(77L), "sky steady across same dim");

        // Dimension switch auto-invalidates caches and visibility snapshot.
        VesselPatchHooks.setVisibleSectionGrid(0, 4, 2, 1, 1, 1, new long[1]);
        VesselPatchHooks.beginFrame(-1, 8.0, 72.0, 8.0, 0.0f, 0.0f, 70.0f, 16.0f / 9.0f, 0.05f, 256.0f, 3L);
        check(!VesselPatchHooks.hasVisibleSectionGrid(), "dim switch clears visibility grid");
        check(VesselPatchHooks.shouldRecomputeLightmap(99L), "lightmap recomputes after dim switch");
        check(VesselPatchHooks.shouldRecomputeFog(42L), "fog recomputes after dim switch");
        check(VesselPatchHooks.shouldRecomputeSky(77L), "sky recomputes after dim switch");

        // onResourceReload invalidates all three.
        check(!VesselPatchHooks.shouldRecomputeLightmap(99L), "lightmap steady before reload");
        check(!VesselPatchHooks.shouldRecomputeFog(42L), "fog steady before reload");
        check(!VesselPatchHooks.shouldRecomputeSky(77L), "sky steady before reload");
        VesselPatchHooks.onResourceReload();
        check(VesselPatchHooks.shouldRecomputeLightmap(99L), "lightmap recomputes after reload");
        check(VesselPatchHooks.shouldRecomputeFog(42L), "fog recomputes after reload");
        check(VesselPatchHooks.shouldRecomputeSky(77L), "sky recomputes after reload");

        // invalidateAll invalidates all three.
        VesselPatchHooks.invalidateAll();
        check(VesselPatchHooks.shouldRecomputeLightmap(99L), "lightmap recomputes after invalidateAll");
        check(VesselPatchHooks.shouldRecomputeFog(42L), "fog recomputes after invalidateAll");
        check(VesselPatchHooks.shouldRecomputeSky(77L), "sky recomputes after invalidateAll");

        // Toggling setEnabled off and back on invalidates stale caches.
        check(!VesselPatchHooks.shouldRecomputeLightmap(99L), "lightmap steady before toggle");
        VesselPatchHooks.setEnabled(false);
        VesselPatchHooks.setEnabled(true);
        check(VesselPatchHooks.shouldRecomputeLightmap(99L), "lightmap recomputes after re-enable");

        TelemetrySnapshot s = VesselPatchHooks.snapshot();
        checkEq(5L, s.lightmapSkips(), "lightmapSkips");
        checkEq(4L, s.fogSkips(), "fogSkips");
        checkEq(4L, s.skySkips(), "skySkips");
    }

    private static void testFeatureMaskIsolation() {
        VesselPatchHooks.resetForTest();
        VesselPatchHooks.setEnabled(true);
        VesselPatchHooks.beginFrame(0, 8.0, 72.0, 8.0, 0.0f, 0.0f, 70.0f, 16.0f / 9.0f, 0.05f, 256.0f, 1L);
        VesselPatchHooks.setVisibleSectionGrid(0, 4, 2, 1, 1, 1, new long[1]);

        final int[] canonical = new int[] { 1, 2, 3, 4 };
        VesselPatchHooks.registerQuadInterner(new QuadInterner() {
            @Override
            public int[] intern(int[] vertices) {
                return canonical;
            }
        });
        VesselPatchHooks.registerFramePacer(new FramePacer() {
            @Override
            public long computeFrameSleepNs(
                boolean focused, boolean minimized, boolean hovered,
                boolean worldLoading, boolean benchmarkMode, double secondsSinceInput
            ) {
                return 16_000_000L;
            }
        });

        // Entity cull only.
        VesselPatchHooks.setFeatureMask(VesselPatchHooks.MASK_ENTITY_CULL);
        check(!VesselPatchHooks.shouldRenderEntity(7.5, 71.0, -40.0, 8.5, 73.0, -39.0, 0), "entity mask culls behind");
        check(VesselPatchHooks.shouldRenderEntity(7.5, 71.0, 36.0, 8.5, 73.0, 37.0, 0), "entity mask alone skips CaveGraph");
        check(VesselPatchHooks.shouldRenderBlockEntity(8, 72, -40, 0), "BE untouched under entity mask");
        check(VesselPatchHooks.shouldRenderSection(0, 4, -2), "section untouched under entity mask");
        check(VesselPatchHooks.shouldRandomTickSection(0), "randomTick untouched under entity mask");
        int[] q = new int[] { 1, 2, 3, 4 };
        check(VesselPatchHooks.internQuadVertices(q) == q, "quad intern untouched under entity mask");
        check(!VesselPatchHooks.shouldBatchImmediate(), "immediate batch off under entity mask");
        checkEq(0L, VesselPatchHooks.computeFrameSleepNs(false, true, false, false, false, 10.0), "pacer off under entity mask");

        // BE cull only.
        VesselPatchHooks.setFeatureMask(VesselPatchHooks.MASK_BE_CULL);
        check(VesselPatchHooks.shouldRenderEntity(7.5, 71.0, -40.0, 8.5, 73.0, -39.0, 0), "entity off under BE mask");
        check(!VesselPatchHooks.shouldRenderBlockEntity(8, 72, -40, 0), "BE culled under BE mask");

        // Section cull only vs Section cull + CaveGraph.
        VesselPatchHooks.setFeatureMask(VesselPatchHooks.MASK_SECTION_CULL);
        check(!VesselPatchHooks.shouldRenderSection(0, 4, -2), "section behind culled");
        check(VesselPatchHooks.shouldRenderSection(0, 4, 2), "section occluded ignored without MASK_CAVE_GRAPH");
        VesselPatchHooks.enableFeature(VesselPatchHooks.MASK_CAVE_GRAPH);
        check(!VesselPatchHooks.shouldRenderSection(0, 4, 2), "section occluded culled with MASK_CAVE_GRAPH");
        VesselPatchHooks.disableFeature(VesselPatchHooks.MASK_SECTION_CULL);
        check(VesselPatchHooks.shouldRenderSection(0, 4, 2), "clearing MASK_SECTION_CULL disables section culling");
        check(VesselPatchHooks.shouldRenderSection(0, 4, -2), "clearing MASK_SECTION_CULL disables section frustum");

        // Lightmap / fog / sky isolation: disabling fog must not invalidate lightmap.
        VesselPatchHooks.setFeatureMask(VesselPatchHooks.MASK_LIGHTMAP_CACHE | VesselPatchHooks.MASK_FOG_CACHE | VesselPatchHooks.MASK_SKY_CACHE);
        check(VesselPatchHooks.shouldRecomputeLightmap(5L), "lm prime");
        check(VesselPatchHooks.shouldRecomputeFog(6L), "fog prime");
        check(VesselPatchHooks.shouldRecomputeSky(7L), "sky prime");
        VesselPatchHooks.disableFeature(VesselPatchHooks.MASK_FOG_CACHE);
        check(!VesselPatchHooks.shouldRecomputeLightmap(5L), "lm stays cached when fog disabled");
        check(VesselPatchHooks.shouldRecomputeFog(6L), "fog recomputes when disabled");
        check(!VesselPatchHooks.shouldRecomputeSky(7L), "sky stays cached when fog disabled");
        VesselPatchHooks.enableFeature(VesselPatchHooks.MASK_FOG_CACHE);
        check(VesselPatchHooks.shouldRecomputeFog(6L), "fog recomputes once after re-enable");

        // Quad intern, random tick, immediate batch, frame pacer individually.
        VesselPatchHooks.setFeatureMask(VesselPatchHooks.MASK_QUAD_INTERN);
        check(VesselPatchHooks.internQuadVertices(q) == canonical, "quad intern active");
        VesselPatchHooks.setFeatureMask(VesselPatchHooks.MASK_RANDOM_TICK);
        check(!VesselPatchHooks.shouldRandomTickSection(0), "randomTick active");
        VesselPatchHooks.setFeatureMask(VesselPatchHooks.MASK_IMMEDIATE_BATCH);
        check(VesselPatchHooks.shouldBatchImmediate(), "immediate batch active");
        check(VesselPatchHooks.isFeatureEnabled(VesselPatchHooks.MASK_IMMEDIATE_BATCH), "isFeatureEnabled true");
        check(!VesselPatchHooks.isFeatureEnabled(VesselPatchHooks.MASK_QUAD_INTERN), "isFeatureEnabled false");
        VesselPatchHooks.setFeatureMask(VesselPatchHooks.MASK_FRAME_PACER);
        checkEq(16_000_000L, VesselPatchHooks.computeFrameSleepNs(false, true, false, false, false, 10.0), "pacer active");
    }

    private static void testDelegatesBenchmarkModeAndRandomTick() {
        VesselPatchHooks.resetForTest();
        VesselPatchHooks.setEnabled(true);

        // No delegate registered -> safe defaults.
        int[] raw = new int[] { 10, 20 };
        check(VesselPatchHooks.internQuadVertices(raw) == raw, "null interner returns input");
        check(VesselPatchHooks.internQuadVertices(null) == null, "null vertices returns null");
        checkEq(0L, VesselPatchHooks.computeFrameSleepNs(false, true, false, false, false, 120.0), "null pacer returns 0");

        // Real deduplicating interner: first insert returns self, second returns first.
        final List<int[]> seen = new ArrayList<int[]>();
        VesselPatchHooks.registerQuadInterner(new QuadInterner() {
            @Override
            public int[] intern(int[] vertices) {
                for (int i = 0; i < seen.size(); i++) {
                    if (Arrays.equals(seen.get(i), vertices)) {
                        return seen.get(i);
                    }
                }
                seen.add(vertices);
                return vertices;
            }
        });
        int[] q1 = new int[] { 1, 2, 3 };
        int[] q2 = new int[] { 1, 2, 3 };
        int[] q3 = new int[] { 4, 5, 6 };
        check(VesselPatchHooks.internQuadVertices(q1) == q1, "first unique quad kept");
        checkEq(0L, VesselPatchHooks.snapshot().quadsInterned(), "first unique quad not counted as replaced");
        check(VesselPatchHooks.internQuadVertices(q2) == q1, "duplicate quad returns canonical q1");
        checkEq(1L, VesselPatchHooks.snapshot().quadsInterned(), "duplicate quad increments quadsInterned");
        check(VesselPatchHooks.internQuadVertices(q3) == q3, "distinct quad kept");
        checkEq(1L, VesselPatchHooks.snapshot().quadsInterned(), "distinct quad keeps count 1");

        // FramePacer clamping and benchmarkMode bypass.
        final double[] observedIdle = new double[1];
        final AtomicInteger calls = new AtomicInteger();
        VesselPatchHooks.registerFramePacer(new FramePacer() {
            @Override
            public long computeFrameSleepNs(
                boolean focused, boolean minimized, boolean hovered,
                boolean worldLoading, boolean benchmarkMode, double secondsSinceInput
            ) {
                calls.incrementAndGet();
                observedIdle[0] = secondsSinceInput;
                if (focused && !minimized) {
                    return -5L;
                }
                return 33_333_333L;
            }
        });
        checkEq(0L, VesselPatchHooks.computeFrameSleepNs(false, true, false, false, true, 999.0), "benchmarkMode always 0");
        checkEq(0, calls.get(), "benchmarkMode skips pacer invocation");
        checkEq(33_333_333L, VesselPatchHooks.computeFrameSleepNs(false, true, false, false, false, Double.NaN), "NaN idle clamped");
        checkEq(0.0d, observedIdle[0], "observed idle NaN -> 0.0");
        checkEq(33_333_333L, VesselPatchHooks.computeFrameSleepNs(false, true, false, false, false, -12.0), "neg idle clamped");
        checkEq(0.0d, observedIdle[0], "observed idle -12 -> 0.0");
        checkEq(0L, VesselPatchHooks.computeFrameSleepNs(true, false, true, false, false, 0.5), "negative pacer sleep clamped to 0");

        // Custom RenderFactorCache delegate + invalidateAll forwarding.
        final AtomicInteger invalidations = new AtomicInteger();
        final boolean[] lmDirty = new boolean[] { true };
        VesselPatchHooks.registerRenderFactorCache(new RenderFactorCache() {
            @Override
            public boolean shouldRecomputeLightmap(long envKey) {
                boolean d = lmDirty[0];
                lmDirty[0] = false;
                return d;
            }

            @Override
            public boolean shouldRecomputeFog(long envKey) {
                return false;
            }

            @Override
            public boolean shouldRecomputeSky(long envKey) {
                return true;
            }

            @Override
            public void invalidateAll() {
                invalidations.incrementAndGet();
                lmDirty[0] = true;
            }
        });
        check(VesselPatchHooks.shouldRecomputeLightmap(1L), "delegate lm first true");
        check(!VesselPatchHooks.shouldRecomputeLightmap(1L), "delegate lm second false");
        check(!VesselPatchHooks.shouldRecomputeFog(1L), "delegate fog false");
        check(VesselPatchHooks.shouldRecomputeSky(1L), "delegate sky true");
        VesselPatchHooks.invalidateAll();
        checkEq(1, invalidations.get(), "delegate invalidateAll called");
        check(VesselPatchHooks.shouldRecomputeLightmap(1L), "delegate lm recomputes after invalidateAll");
        VesselPatchHooks.registerRenderFactorCache(null);
        check(VesselPatchHooks.renderFactorCache() == null, "delegate cleared");
        check(VesselPatchHooks.shouldRecomputeLightmap(1L), "built-in lm starts fresh after clearing delegate");

        // shouldRandomTickSection.
        check(!VesselPatchHooks.shouldRandomTickSection(0), "shouldRandomTickSection(0) == false");
        check(!VesselPatchHooks.shouldRandomTickSection(-1), "shouldRandomTickSection(-1) == false");
        check(VesselPatchHooks.shouldRandomTickSection(1), "shouldRandomTickSection(1) == true");
        check(VesselPatchHooks.shouldRandomTickSection(4096), "shouldRandomTickSection(4096) == true");
        checkEq(2L, VesselPatchHooks.snapshot().randomTickSkips(), "randomTickSkips == 2");
        check(VesselPatchHooks.snapshot().toString().contains("randomTickSkips=2"), "snapshot toString");
    }

    private static void testDelegateErrorReportingAndFailOpen() {
        VesselPatchHooks.resetForTest();
        VesselPatchHooks.setEnabled(true);
        MarrowBridge.ErrorSink previousSink = MarrowBridge.errorSink;
        final List<String> recordedHooks = new ArrayList<String>();
        MarrowBridge.errorSink = new MarrowBridge.ErrorSink() {
            @Override
            public void onHookError(String hook, Throwable error) {
                recordedHooks.add(hook);
            }
        };
        try {
            VesselPatchHooks.registerQuadInterner(new QuadInterner() {
                @Override
                public int[] intern(int[] vertices) {
                    throw new IllegalStateException("boom-intern");
                }
            });
            int[] raw = new int[] { 9 };
            check(VesselPatchHooks.internQuadVertices(raw) == raw, "throwing interner fails open");

            VesselPatchHooks.registerQuadInterner(new QuadInterner() {
                @Override
                public int[] intern(int[] vertices) {
                    return null;
                }
            });
            check(VesselPatchHooks.internQuadVertices(raw) == raw, "null-returning interner fails open");

            VesselPatchHooks.registerFramePacer(new FramePacer() {
                @Override
                public long computeFrameSleepNs(
                    boolean focused, boolean minimized, boolean hovered,
                    boolean worldLoading, boolean benchmarkMode, double secondsSinceInput
                ) {
                    throw new IllegalStateException("boom-pacer");
                }
            });
            checkEq(0L, VesselPatchHooks.computeFrameSleepNs(false, true, false, false, false, 10.0), "throwing pacer returns 0");

            VesselPatchHooks.registerRenderFactorCache(new RenderFactorCache() {
                @Override
                public boolean shouldRecomputeLightmap(long envKey) {
                    throw new IllegalStateException("boom-lm");
                }

                @Override
                public boolean shouldRecomputeFog(long envKey) {
                    throw new IllegalStateException("boom-fog");
                }

                @Override
                public boolean shouldRecomputeSky(long envKey) {
                    throw new IllegalStateException("boom-sky");
                }

                @Override
                public void invalidateAll() {
                    throw new IllegalStateException("boom-inv");
                }
            });
            check(VesselPatchHooks.shouldRecomputeLightmap(1L), "throwing lm fails open");
            check(VesselPatchHooks.shouldRecomputeFog(1L), "throwing fog fails open");
            check(VesselPatchHooks.shouldRecomputeSky(1L), "throwing sky fails open");
            VesselPatchHooks.invalidateAll();

            checkEq(6L, VesselPatchHooks.errorCount(), "6 delegate errors recorded");
            check(VesselPatchHooks.lastError() != null, "lastError populated");
            checkEq(6, recordedHooks.size(), "errorSink notified 6 times");
            check(recordedHooks.get(0).equals("VesselPatchHooks.internQuadVertices"), "first hook tag");
            check(recordedHooks.get(5).equals("VesselPatchHooks.RenderFactorCache.invalidateAll"), "last hook tag");
        } finally {
            MarrowBridge.errorSink = previousSink;
            VesselPatchHooks.resetForTest();
        }
    }

    private static void testOffScreenLeashedFlagsAndVirtualMachineError() {
        VesselPatchHooks.resetForTest();
        VesselAotRuntime.onShutdown();
        checkEq(
            VesselCullBridge.CULL_FLAG_SHOULD_RENDER_OFF_SCREEN,
            VesselPatchHooks.CULL_FLAG_SHOULD_RENDER_OFF_SCREEN,
            "off-screen flag matches VesselCullBridge"
        );
        checkEq(
            VesselCullBridge.CULL_FLAG_LEASHED,
            VesselPatchHooks.CULL_FLAG_LEASHED,
            "leashed flag matches VesselCullBridge"
        );
        checkEq(
            VesselCullBridge.CULL_FLAG_EXEMPT_MASK,
            VesselPatchHooks.CULL_FLAG_EXEMPT_MASK,
            "exempt mask matches VesselCullBridge"
        );

        VesselPatchHooks.setEnabled(true);
        VesselPatchHooks.beginFrame(0, 8.0, 72.0, 8.0, 0.0f, 0.0f, 70.0f, 1.5f, 0.05f, 256.0f, 1L);
        check(!VesselPatchHooks.shouldRenderEntity(7.5, 71.0, -40.0, 8.5, 73.0, -39.0, 0), "entity behind culled");
        check(
            VesselPatchHooks.shouldRenderEntity(
                7.5, 71.0, -40.0, 8.5, 73.0, -39.0, VesselPatchHooks.CULL_FLAG_SHOULD_RENDER_OFF_SCREEN
            ),
            "entity with off-screen/noCulling flag exempt"
        );
        check(
            VesselPatchHooks.shouldRenderEntity(
                7.5, 71.0, -40.0, 8.5, 73.0, -39.0, VesselPatchHooks.CULL_FLAG_LEASHED
            ),
            "leashed entity exempt"
        );
        check(!VesselPatchHooks.shouldRenderBlockEntity(8, 72, -40, 0), "block entity behind culled");
        check(
            VesselPatchHooks.shouldRenderBlockEntity(8, 72, -40, VesselPatchHooks.CULL_FLAG_SHOULD_RENDER_OFF_SCREEN),
            "block entity with off-screen flag exempt"
        );
        check(
            VesselPatchHooks.shouldRenderBlockEntity(8, 72, -40, VesselPatchHooks.CULL_FLAG_LEASHED),
            "block entity with leashed flag exempt"
        );

        MarrowBridge.ErrorSink prevSink = MarrowBridge.errorSink;
        try {
            MarrowBridge.errorSink = null;
            final VirtualMachineError synthetic = new VirtualMachineError("synthetic-vme") {
                private static final long serialVersionUID = 1L;
            };
            VesselPatchHooks.registerQuadInterner(new QuadInterner() {
                @Override
                public int[] intern(int[] vertices) {
                    throw synthetic;
                }
            });
            boolean caughtIntern = false;
            try {
                VesselPatchHooks.internQuadVertices(new int[] { 1 });
            } catch (VirtualMachineError err) {
                caughtIntern = err == synthetic;
            }
            check(caughtIntern, "internQuadVertices rethrows VirtualMachineError");

            // onShutdown must still clear renderFactorCache and VesselAotRuntime if invalidateAll throws VME.
            VesselAotRuntime.drawStateCache().putSection(0, 2, 3, 4, "batch", 1L);
            VesselPatchHooks.registerRenderFactorCache(new RenderFactorCache() {
                @Override
                public boolean shouldRecomputeLightmap(long envKey) { return true; }
                @Override
                public boolean shouldRecomputeFog(long envKey) { return true; }
                @Override
                public boolean shouldRecomputeSky(long envKey) { return true; }
                @Override
                public void invalidateAll() { throw synthetic; }
            });
            boolean caughtShutdown = false;
            try {
                VesselPatchHooks.onShutdown();
            } catch (VirtualMachineError err) {
                caughtShutdown = err == synthetic;
            }
            check(caughtShutdown, "onShutdown rethrows VirtualMachineError from invalidateAll");
            check(!VesselPatchHooks.ENABLED, "onShutdown disabled gate despite VME");
            check(VesselPatchHooks.renderFactorCache() == null, "onShutdown cleared renderFactorCache despite VME");
            checkEq(0L, VesselAotRuntime.totalRetainedEntries(), "onShutdown cleared VesselAotRuntime despite VME");
        } finally {
            MarrowBridge.errorSink = prevSink;
            VesselPatchHooks.resetForTest();
            VesselAotRuntime.onShutdown();
        }
    }

    private static void testLifecycleForwardingAndShutdown() {
        VesselPatchHooks.resetForTest();
        VesselAotRuntime.onShutdown();

        VesselAotRuntime.DrawStateCache cache = VesselAotRuntime.drawStateCache();
        cache.putSection(0, 1, 4, 2, "batchA", 1L);
        cache.putSection(0, 1, 5, 2, "batchB", 1L);
        cache.putSection(-1, 3, 2, 4, "batchC", 1L);

        VesselPatchHooks.onSectionDirty(0, 1, 4, 2);
        check(cache.getSection(0, 1, 4, 2) == null, "onSectionDirty evicts target section");
        check(cache.getSection(0, 1, 5, 2) != null, "onSectionDirty preserves sibling section");

        VesselPatchHooks.onChunkUnload(0, 1, 2);
        check(cache.getSection(0, 1, 5, 2) == null, "onChunkUnload evicts column");
        check(cache.getSection(-1, 3, 2, 4) != null, "onChunkUnload preserves other dim");

        VesselPatchHooks.setEnabled(true);
        VesselPatchHooks.beginFrame(-1, 8.0, 72.0, 8.0, 0.0f, 0.0f, 70.0f, 1.5f, 0.05f, 256.0f, 1L);
        VesselPatchHooks.setVisibleSectionGrid(0, 4, 2, 1, 1, 1, new long[1]);
        VesselPatchHooks.shouldRenderEntity(7.5, 71.0, -40.0, 8.5, 73.0, -39.0, 0);

        VesselPatchHooks.onWorldUnload(-1);
        check(cache.getSection(-1, 3, 2, 4) == null, "onWorldUnload evicts dim cache");
        check(!VesselPatchHooks.hasVisibleSectionGrid(), "onWorldUnload clears grid");

        final AtomicInteger shutdownInvalidations = new AtomicInteger();
        VesselPatchHooks.registerRenderFactorCache(new RenderFactorCache() {
            @Override
            public boolean shouldRecomputeLightmap(long envKey) { return true; }
            @Override
            public boolean shouldRecomputeFog(long envKey) { return true; }
            @Override
            public boolean shouldRecomputeSky(long envKey) { return true; }
            @Override
            public void invalidateAll() { shutdownInvalidations.incrementAndGet(); }
        });
        cache.putSection(0, 9, 4, 9, "batchD", 2L);
        VesselPatchHooks.onShutdown();

        check(!VesselPatchHooks.ENABLED, "onShutdown disables hooks");
        check(!VesselPatchHooks.hasVisibleSectionGrid(), "onShutdown clears grid");
        check(VesselPatchHooks.quadInterner() == null, "onShutdown clears quadInterner");
        check(VesselPatchHooks.framePacer() == null, "onShutdown clears framePacer");
        check(VesselPatchHooks.renderFactorCache() == null, "onShutdown clears renderFactorCache");
        checkEq(1, shutdownInvalidations.get(), "onShutdown notifies delegate invalidateAll");
        checkEq(0L, VesselAotRuntime.totalRetainedEntries(), "onShutdown clears VesselAotRuntime");
        checkEq(1L, VesselPatchHooks.snapshot().entitiesTested(), "counters retained across shutdown");

        VesselPatchHooks.resetCounters();
        checkAllCountersZero("after resetCounters");
    }

    private static void testStaleFrustumEpochAcrossDisableUnloadAndInvalidate() {
        VesselPatchHooks.resetForTest();
        VesselPatchHooks.setEnabled(true);
        // Frame A: camera at (8, 72, 8) looking +Z (yaw=0).
        VesselPatchHooks.beginFrame(0, 8.0, 72.0, 8.0, 0.0f, 0.0f, 70.0f, 16.0f / 9.0f, 0.05f, 256.0f, 1L);
        check(!VesselPatchHooks.shouldRenderEntity(7.5, 71.0, -40.0, 8.5, 73.0, -39.0, 0), "entity behind culled before disable");
        check(!VesselPatchHooks.shouldRenderBlockEntity(8, 72, -40, 0), "BE behind culled before disable");
        check(!VesselPatchHooks.shouldRenderSection(0, 4, -2), "section behind culled before disable");

        // Disable, camera moves while disabled (beginFrame is a no-op), re-enable before next beginFrame.
        VesselPatchHooks.setEnabled(false);
        VesselPatchHooks.beginFrame(0, 8.0, 72.0, 8.0, 180.0f, 0.0f, 70.0f, 16.0f / 9.0f, 0.05f, 256.0f, 2L);
        VesselPatchHooks.setEnabled(true);
        check(VesselPatchHooks.shouldRenderEntity(7.5, 71.0, -40.0, 8.5, 73.0, -39.0, 0), "entity fails open after re-enable before beginFrame");
        check(VesselPatchHooks.shouldRenderBlockEntity(8, 72, -40, 0), "BE fails open after re-enable before beginFrame");
        check(VesselPatchHooks.shouldRenderSection(0, 4, -2), "section fails open after re-enable before beginFrame");

        // Next beginFrame facing -Z restores culling for +Z.
        VesselPatchHooks.beginFrame(0, 8.0, 72.0, 8.0, 180.0f, 0.0f, 70.0f, 16.0f / 9.0f, 0.05f, 256.0f, 3L);
        check(VesselPatchHooks.shouldRenderSection(0, 4, -2), "section ahead (-Z) visible after yaw=180 beginFrame");
        check(!VesselPatchHooks.shouldRenderEntity(7.5, 71.0, 40.0, 8.5, 73.0, 41.0, 0), "entity behind (+Z) culled after yaw=180");
        check(!VesselPatchHooks.shouldRenderBlockEntity(8, 72, 40, 0), "BE behind (+Z) culled after yaw=180");
        check(!VesselPatchHooks.shouldRenderSection(0, 4, 2), "section behind (+Z) culled after yaw=180");

        // invalidateAll retires cached frustum planes until next beginFrame.
        VesselPatchHooks.invalidateAll();
        check(VesselPatchHooks.shouldRenderEntity(7.5, 71.0, 40.0, 8.5, 73.0, 41.0, 0), "entity fails open after invalidateAll");
        check(VesselPatchHooks.shouldRenderBlockEntity(8, 72, 40, 0), "BE fails open after invalidateAll");
        check(VesselPatchHooks.shouldRenderSection(0, 4, 2), "section fails open after invalidateAll");

        // Dimension switch inside beginFrame must keep the new frame's frustum active immediately.
        VesselPatchHooks.beginFrame(0, 8.0, 72.0, 8.0, 0.0f, 0.0f, 70.0f, 16.0f / 9.0f, 0.05f, 256.0f, 4L);
        VesselPatchHooks.beginFrame(-1, 8.0, 72.0, 8.0, 0.0f, 0.0f, 70.0f, 16.0f / 9.0f, 0.05f, 256.0f, 5L);
        check(!VesselPatchHooks.shouldRenderSection(0, 4, -2), "dim switch beginFrame retains its own newly built frustum");

        // onWorldUnload retires cached frustum planes for all three cull hooks.
        VesselPatchHooks.onWorldUnload(-1);
        check(VesselPatchHooks.shouldRenderEntity(7.5, 71.0, -40.0, 8.5, 73.0, -39.0, 0), "entity fails open after onWorldUnload");
        check(VesselPatchHooks.shouldRenderBlockEntity(8, 72, -40, 0), "BE fails open after onWorldUnload");
        check(VesselPatchHooks.shouldRenderSection(0, 4, -2), "section fails open after onWorldUnload");
    }

    private static void testCrossThreadTelemetrySnapshotAndReset() throws Exception {
        VesselPatchHooks.resetForTest();
        VesselPatchHooks.setEnabled(true);
        final int threads = 4;
        final int iters = 2_000;
        final CountDownLatch start = new CountDownLatch(1);
        final CountDownLatch done = new CountDownLatch(threads);
        final AtomicReference<Throwable> failure = new AtomicReference<Throwable>();

        for (int t = 0; t < threads; t++) {
            Thread worker = new Thread(() -> {
                try {
                    start.await(5L, TimeUnit.SECONDS);
                    VesselPatchHooks.beginFrame(0, 8.0, 72.0, 8.0, 0.0f, 0.0f, 70.0f, 1.5f, 0.05f, 256.0f, 1L);
                    VesselPatchHooks.shouldRecomputeLightmap(7L);
                    for (int i = 0; i < iters; i++) {
                        VesselPatchHooks.shouldRenderEntity(7.5, 71.0, -40.0, 8.5, 73.0, -39.0, 0);
                        VesselPatchHooks.shouldRenderBlockEntity(8, 72, -40, 0);
                        VesselPatchHooks.shouldRenderSection(0, 4, -2);
                        VesselPatchHooks.shouldRecomputeLightmap(7L);
                    }
                } catch (Throwable err) {
                    failure.compareAndSet(null, err);
                } finally {
                    done.countDown();
                }
            }, "vessel-telemetry-worker-" + t);
            worker.setDaemon(true);
            worker.start();
        }
        start.countDown();
        check(done.await(15L, TimeUnit.SECONDS), "telemetry workers finished");
        check(failure.get() == null, "telemetry workers zero errors: " + failure.get());

        long expected = (long) threads * (long) iters;
        TelemetrySnapshot exact = VesselPatchHooks.snapshot();
        checkEq(expected, exact.entitiesTested(), "cross-thread entitiesTested exact");
        checkEq(expected, exact.entitiesCulled(), "cross-thread entitiesCulled exact");
        checkEq(expected, exact.blockEntitiesTested(), "cross-thread blockEntitiesTested exact");
        checkEq(expected, exact.blockEntitiesCulled(), "cross-thread blockEntitiesCulled exact");
        checkEq(expected, exact.sectionsTested(), "cross-thread sectionsTested exact");
        checkEq(expected, exact.sectionsCulled(), "cross-thread sectionsCulled exact");
        checkEq(expected, exact.lightmapSkips(), "cross-thread lightmapSkips exact");

        // Concurrent resetCounters and snapshot must never report negative counts or culled > tested.
        final AtomicBoolean stop = new AtomicBoolean(false);
        Thread resetter = new Thread(() -> {
            while (!stop.get()) {
                VesselPatchHooks.resetCounters();
            }
        }, "vessel-telemetry-resetter");
        Thread reader = new Thread(() -> {
            try {
                for (int i = 0; i < 20_000; i++) {
                    TelemetrySnapshot s = VesselPatchHooks.snapshot();
                    if (s.entitiesCulled() < 0L || s.entitiesCulled() > s.entitiesTested()
                        || s.blockEntitiesCulled() < 0L || s.blockEntitiesCulled() > s.blockEntitiesTested()
                        || s.sectionsCulled() < 0L || s.sectionsCulled() > s.sectionsTested()
                        || s.lightmapSkips() < 0L || s.fogSkips() < 0L || s.skySkips() < 0L) {
                        throw new AssertionError("inconsistent telemetry snapshot: " + s);
                    }
                }
            } catch (Throwable err) {
                failure.compareAndSet(null, err);
            }
        }, "vessel-telemetry-reader");
        resetter.setDaemon(true);
        reader.setDaemon(true);
        resetter.start();
        reader.start();
        VesselPatchHooks.beginFrame(0, 8.0, 72.0, 8.0, 0.0f, 0.0f, 70.0f, 1.5f, 0.05f, 256.0f, 2L);
        while (reader.isAlive()) {
            VesselPatchHooks.shouldRenderEntity(7.5, 71.0, -40.0, 8.5, 73.0, -39.0, 0);
            VesselPatchHooks.shouldRenderBlockEntity(8, 72, -40, 0);
            VesselPatchHooks.shouldRenderSection(0, 4, -2);
        }
        stop.set(true);
        resetter.join(5_000L);
        reader.join(5_000L);
        check(failure.get() == null, "concurrent reset/snapshot zero errors: " + failure.get());
    }

    private static void testConcurrentMultiThreadSafety() throws Exception {
        VesselPatchHooks.resetForTest();
        VesselPatchHooks.setEnabled(true);
        final int[] canonical = new int[] { 1, 1, 1, 1 };
        VesselPatchHooks.registerQuadInterner(new QuadInterner() {
            @Override
            public int[] intern(int[] vertices) {
                return canonical;
            }
        });

        final int threads = 4;
        final int iters = 2000;
        final CountDownLatch start = new CountDownLatch(1);
        final CountDownLatch done = new CountDownLatch(threads);
        final AtomicReference<Throwable> failure = new AtomicReference<Throwable>();

        for (int t = 0; t < threads; t++) {
            final int tid = t;
            Thread worker = new Thread(new Runnable() {
                @Override
                public void run() {
                    try {
                        start.await(5L, TimeUnit.SECONDS);
                        float yaw = tid * 90.0f;
                        for (int i = 0; i < iters; i++) {
                            if ((i & 31) == 0) {
                                long[] bits = new long[1];
                                bits[0] = (i & 64) == 0 ? 1L : 0L;
                                VesselPatchHooks.setVisibleSectionGrid(0, 4, 2, 1, 1, 1, bits);
                            }
                            VesselPatchHooks.beginFrame(tid, 8.0, 72.0, 8.0, yaw, 0.0f, 70.0f, 1.5f, 0.05f, 256.0f, i);
                            VesselPatchHooks.shouldRenderSection(0, 4, 2);
                            if (VesselPatchHooks.internQuadVertices(new int[] { 1, 1, 1, 1 }) != canonical) {
                                throw new AssertionError("expected canonical quad");
                            }
                            if (VesselPatchHooks.shouldRandomTickSection(0)) {
                                throw new AssertionError("expected random tick skip");
                            }
                            VesselPatchHooks.snapshot();
                        }
                    } catch (Throwable err) {
                        failure.compareAndSet(null, err);
                    } finally {
                        done.countDown();
                    }
                }
            }, "vessel-patch-hooks-test-" + tid);
            worker.setDaemon(true);
            worker.start();
        }
        start.countDown();
        check(done.await(15L, TimeUnit.SECONDS), "concurrent workers finished");
        check(failure.get() == null, "concurrent workers zero errors: " + failure.get());
        TelemetrySnapshot snap = VesselPatchHooks.snapshot();
        long expected = (long) threads * (long) iters;
        checkEq(expected, snap.quadsInterned(), "concurrent quadsInterned exact");
        checkEq(expected, snap.randomTickSkips(), "concurrent randomTickSkips exact");
    }

    private static void check(boolean cond, String msg) {
        if (cond) {
            passed++;
        } else {
            failed++;
            System.err.println("FAIL: " + msg);
        }
    }

    private static void checkEq(long expected, long actual, String msg) {
        if (expected == actual) {
            passed++;
        } else {
            failed++;
            System.err.println("FAIL: " + msg + " expected=" + expected + " actual=" + actual);
        }
    }

    private static void checkEq(int expected, int actual, String msg) {
        if (expected == actual) {
            passed++;
        } else {
            failed++;
            System.err.println("FAIL: " + msg + " expected=" + expected + " actual=" + actual);
        }
    }

    private static void checkEq(double expected, double actual, String msg) {
        if (Double.doubleToLongBits(expected) == Double.doubleToLongBits(actual)) {
            passed++;
        } else {
            failed++;
            System.err.println("FAIL: " + msg + " expected=" + expected + " actual=" + actual);
        }
    }
}
