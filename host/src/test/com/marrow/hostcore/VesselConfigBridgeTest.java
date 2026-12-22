package com.marrow.hostcore;

import com.marrow.hostcore.VesselConfigBridge.SettingsSnapshot;
import com.marrow.hostcore.VesselPatchHooks.FramePacer;
import com.marrow.hostcore.VesselPatchHooks.QuadInterner;
import com.marrow.hostcore.VesselPatchHooks.RenderFactorCache;
import com.marrow.hostcore.VesselPatchHooks.TelemetrySnapshot;
import java.io.BufferedReader;
import java.io.File;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Map;
import java.util.Properties;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

/**
 * Pure Java 8 verification suite for {@link VesselConfigBridge}.
 */
public final class VesselConfigBridgeTest {
    private static final String SUBPROCESS_ARG = "--bench-ab-probe";

    private static int passed;
    private static int failed;

    private VesselConfigBridgeTest() {
    }

    /** Entry point; exits with code {@code 0} when all checks pass, {@code 1} otherwise. */
    public static void main(String[] args) throws Exception {
        if (args.length == 1 && SUBPROCESS_ARG.equals(args[0])) {
            runBenchAbProbe();
            return;
        }
        try {
            testNonVesselKeysFastFalse();
            testAllFourProfiles();
            testBooleanSpellingsAndWhitespace();
            testEveryIndividualFeatureToggle();
            testAuxiliaryEngineFlagsAndBenchmarkMode();
            testFeatureMaskHexAndDecimal();
            testInvalidValueRejectionNoMutation();
            testResetCountersAndInvalidateAll();
            testApplySystemPropertiesAndPrecedence();
            testPerfSystemPropertiesAndBenchAbArms();
            testBenchAbEnvSubprocess();
            testExactTelemetryJsonAndRfc8259();
            testAtomicSettingsSnapshotAndUnlockedCallbacks();
            testConcurrentConfigAndTelemetrySafety();
            testServerAccelDisableGeneration();
            testConcurrentDirectDisableNotOverwrittenByStagedConfig();
        } finally {
            VesselConfigBridge.resetForTest();
            VesselPatchHooks.resetForTest();
        }
        System.out.println("[VesselConfigBridgeTest] passed=" + passed + " failed=" + failed);
        if (failed != 0) {
            System.exit(1);
        }
    }

    private static void runBenchAbProbe() {
        try {
            int applied = VesselConfigBridge.applySystemProperties();
            System.out.println("APPLIED=" + applied);
            System.out.println("BENCH=" + VesselConfigBridge.isBenchmarkMode());
            System.out.println("ENABLED=" + VesselPatchHooks.isEnabled());
            System.out.println("MASK=" + VesselPatchHooks.featureMask());
            System.out.println("MDI=" + VesselConfigBridge.isMdiTerrainEnabled());
            System.out.println("PROFILE=" + VesselConfigBridge.activeProfile());
            System.out.println("REJECTED=" + VesselConfigBridge.rejectedConfigs());
        } finally {
            VesselConfigBridge.resetForTest();
            VesselPatchHooks.resetForTest();
        }
    }

    private static void reset() {
        VesselConfigBridge.resetForTest();
        VesselPatchHooks.resetForTest();
    }

    private static void testNonVesselKeysFastFalse() {
        reset();
        String[] ignored = new String[] {
            null, "", " ", "vessel", "vessel_enabled", "marrow.vessel.enabled",
            "VESSEL.enabled", "Vessel.enabled", " vessel.enabled", "fog.rgba", "shader.pack"
        };
        for (int i = 0; i < ignored.length; i++) {
            String k = ignored[i];
            check(!VesselConfigBridge.applyConfig(k, "true"), "non-vessel rejected: " + k);
        }
        checkEq(0L, VesselConfigBridge.appliedConfigs(), "non-vessel does not inc applied");
        checkEq(0L, VesselConfigBridge.rejectedConfigs(), "non-vessel does not inc rejected");
        check(!VesselPatchHooks.isEnabled(), "enabled untouched");
        checkEq(VesselPatchHooks.MASK_ALL, VesselPatchHooks.featureMask(), "mask untouched");
    }

    private static void testAllFourProfiles() {
        reset();
        int expectedSafe = VesselPatchHooks.MASK_LIGHTMAP_CACHE
            | VesselPatchHooks.MASK_FOG_CACHE
            | VesselPatchHooks.MASK_SKY_CACHE
            | VesselPatchHooks.MASK_QUAD_INTERN
            | VesselPatchHooks.MASK_RANDOM_TICK
            | VesselPatchHooks.MASK_FRAME_PACER;
        int expectedBalanced = expectedSafe
            | VesselPatchHooks.MASK_ENTITY_CULL
            | VesselPatchHooks.MASK_BE_CULL
            | VesselPatchHooks.MASK_SECTION_CULL
            | VesselPatchHooks.MASK_IMMEDIATE_BATCH;
        checkEq(expectedSafe, VesselConfigBridge.MASK_SAFE, "MASK_SAFE matches spec");
        checkEq(expectedBalanced, VesselConfigBridge.MASK_BALANCED, "MASK_BALANCED matches spec");
        checkEq(VesselPatchHooks.MASK_ALL, VesselConfigBridge.MASK_MAX, "MASK_MAX matches MASK_ALL");
        checkEq(
            VesselPatchHooks.MASK_ALL & ~VesselPatchHooks.MASK_CAVE_GRAPH,
            expectedBalanced,
            "balanced omits only cave_graph"
        );

        // safe
        check(VesselConfigBridge.applyConfig("vessel.profile", "safe"), "apply safe");
        check(VesselPatchHooks.isEnabled(), "safe enables hooks");
        checkEq(expectedSafe, VesselPatchHooks.featureMask(), "safe feature mask");
        check(!VesselConfigBridge.isMdiTerrainEnabled(), "safe disables mdi_terrain");
        checkStr("safe", VesselConfigBridge.activeProfile(), "activeProfile safe");

        // balanced
        check(VesselConfigBridge.applyConfig("vessel.profile", "BALANCED"), "apply balanced upper");
        check(VesselPatchHooks.isEnabled(), "balanced enables hooks");
        checkEq(expectedBalanced, VesselPatchHooks.featureMask(), "balanced feature mask");
        check(!VesselConfigBridge.isMdiTerrainEnabled(), "balanced disables mdi_terrain");
        checkStr("balanced", VesselConfigBridge.activeProfile(), "activeProfile balanced");

        // max
        check(VesselConfigBridge.applyConfig("vessel.profile", " max "), "apply max trimmed");
        check(VesselPatchHooks.isEnabled(), "max enables hooks");
        checkEq(VesselPatchHooks.MASK_ALL, VesselPatchHooks.featureMask(), "max feature mask");
        check(VesselPatchHooks.isFeatureEnabled(VesselPatchHooks.MASK_CAVE_GRAPH), "max cave_graph");
        check(VesselConfigBridge.isMdiTerrainEnabled(), "max enables mdi_terrain");
        checkStr("max", VesselConfigBridge.activeProfile(), "activeProfile max");

        // switching max -> safe clears mdi_terrain
        check(VesselConfigBridge.applyConfig("vessel.profile", "safe"), "apply max->safe");
        check(!VesselConfigBridge.isMdiTerrainEnabled(), "max->safe clears mdi_terrain");
        checkEq(expectedSafe, VesselPatchHooks.featureMask(), "max->safe resets mask");

        // server_accel does not break profile matching on safe/max, and benchmark_mode survives off
        check(VesselConfigBridge.applyConfig("vessel.server_accel", "true"), "server_accel on");
        check(VesselConfigBridge.applyConfig("vessel.benchmark_mode", "true"), "benchmark_mode on");
        checkStr("safe", VesselConfigBridge.activeProfile(), "server_accel keeps safe profile");

        // off disables everything except benchmark_mode
        check(VesselConfigBridge.applyConfig("vessel.profile", "off"), "apply off");
        check(!VesselPatchHooks.isEnabled(), "off disables hooks");
        checkEq(0, VesselPatchHooks.featureMask(), "off clears mask");
        check(!VesselConfigBridge.isMdiTerrainEnabled(), "off clears mdi_terrain");
        check(!VesselConfigBridge.isServerAccelEnabled(), "off clears server_accel");
        check(VesselConfigBridge.isBenchmarkMode(), "off preserves benchmark_mode");
        checkStr("off", VesselConfigBridge.activeProfile(), "activeProfile off");

        // toggling a bit off from max moves activeProfile to custom, toggling back restores max
        check(VesselConfigBridge.applyConfig("vessel.profile", "max"), "re-apply max");
        check(VesselConfigBridge.applyConfig("vessel.mdi_terrain", "false"), "mdi off");
        checkStr("custom", VesselConfigBridge.activeProfile(), "max minus mdi is custom");
        check(VesselConfigBridge.applyConfig("vessel.mdi_terrain", "true"), "mdi back on");
        checkStr("max", VesselConfigBridge.activeProfile(), "max restored");
        check(VesselConfigBridge.applyConfig("vessel.enabled", "false"), "disable master");
        checkStr("off", VesselConfigBridge.activeProfile(), "disabled master reports off");
        check(VesselConfigBridge.applyConfig("vessel.enabled", "true"), "re-enable master");
        checkStr("max", VesselConfigBridge.activeProfile(), "re-enabled master restores max");
    }

    private static void testBooleanSpellingsAndWhitespace() {
        reset();
        String[] truthy = new String[] { "1", "true", "TRUE", "True", "on", "ON", "yes", "Yes", "  true\t" };
        String[] falsy = new String[] { "0", "false", "FALSE", "False", "off", "OFF", "no", "No", "\nfalse " };
        for (int i = 0; i < truthy.length; i++) {
            VesselPatchHooks.setEnabled(false);
            check(VesselConfigBridge.applyConfig("vessel.enabled", truthy[i]), "truthy: " + truthy[i]);
            check(VesselPatchHooks.isEnabled(), "enabled after truthy: " + truthy[i]);
        }
        for (int i = 0; i < falsy.length; i++) {
            VesselPatchHooks.setEnabled(true);
            check(VesselConfigBridge.applyConfig("vessel.enabled", falsy[i]), "falsy: " + falsy[i]);
            check(!VesselPatchHooks.isEnabled(), "disabled after falsy: " + falsy[i]);
        }
        checkEq(0L, VesselConfigBridge.rejectedConfigs(), "zero rejections for valid bools");
        checkEq((long) (truthy.length + falsy.length), VesselConfigBridge.appliedConfigs(), "applied count");
    }

    private static void testEveryIndividualFeatureToggle() {
        reset();
        String[] keys = new String[] {
            "vessel.entity_cull",
            "vessel.be_cull",
            "vessel.section_cull",
            "vessel.cave_graph",
            "vessel.lightmap_cache",
            "vessel.fog_cache",
            "vessel.sky_cache",
            "vessel.quad_intern",
            "vessel.random_tick",
            "vessel.immediate_batch",
            "vessel.frame_pacer"
        };
        int[] bits = new int[] {
            VesselPatchHooks.MASK_ENTITY_CULL,
            VesselPatchHooks.MASK_BE_CULL,
            VesselPatchHooks.MASK_SECTION_CULL,
            VesselPatchHooks.MASK_CAVE_GRAPH,
            VesselPatchHooks.MASK_LIGHTMAP_CACHE,
            VesselPatchHooks.MASK_FOG_CACHE,
            VesselPatchHooks.MASK_SKY_CACHE,
            VesselPatchHooks.MASK_QUAD_INTERN,
            VesselPatchHooks.MASK_RANDOM_TICK,
            VesselPatchHooks.MASK_IMMEDIATE_BATCH,
            VesselPatchHooks.MASK_FRAME_PACER
        };

        // Start from zero mask and toggle each bit on, checking exact isolation.
        check(VesselConfigBridge.applyConfig("vessel.feature_mask", "0"), "clear mask");
        checkEq(0, VesselPatchHooks.featureMask(), "mask is 0");
        int expectedUnion = 0;
        for (int i = 0; i < keys.length; i++) {
            check(VesselConfigBridge.applyConfig(keys[i], "true"), "enable " + keys[i]);
            expectedUnion |= bits[i];
            checkEq(expectedUnion, VesselPatchHooks.featureMask(), "union after " + keys[i]);
        }
        checkEq(VesselPatchHooks.MASK_ALL, expectedUnion, "all 11 keys cover MASK_ALL");

        // Toggle each bit off individually.
        for (int i = 0; i < keys.length; i++) {
            check(VesselConfigBridge.applyConfig(keys[i], "false"), "disable " + keys[i]);
            expectedUnion &= ~bits[i];
            checkEq(expectedUnion, VesselPatchHooks.featureMask(), "remaining after " + keys[i]);
        }
        checkEq(0, VesselPatchHooks.featureMask(), "mask back to 0");
        checkEq(0L, VesselConfigBridge.rejectedConfigs(), "zero rejections");
    }

    private static void testAuxiliaryEngineFlagsAndBenchmarkMode() {
        reset();
        check(!VesselConfigBridge.isBenchmarkMode(), "benchmarkMode default false");
        check(!VesselConfigBridge.isMdiTerrainEnabled(), "mdiTerrain default false");
        check(!VesselConfigBridge.isServerAccelEnabled(), "serverAccel default false");

        check(VesselConfigBridge.applyConfig("vessel.profile", "safe"), "enable safe");
        VesselPatchHooks.registerFramePacer(new FramePacer() {
            @Override
            public long computeFrameSleepNs(
                boolean focused, boolean minimized, boolean hovered,
                boolean worldLoading, boolean benchmarkMode, double secondsSinceInput
            ) {
                return benchmarkMode ? 0L : 16_000_000L;
            }
        });
        checkEq(
            16_000_000L,
            VesselPatchHooks.computeFrameSleepNs(
                false, true, false, false, VesselConfigBridge.isBenchmarkMode(), 30.0d
            ),
            "pacer sleeps when benchmark_mode is false"
        );
        check(VesselConfigBridge.applyConfig("vessel.benchmark_mode", "on"), "benchmark_mode on");
        check(VesselConfigBridge.isBenchmarkMode(), "benchmarkMode true");
        checkEq(
            0L,
            VesselPatchHooks.computeFrameSleepNs(
                false, true, false, false, VesselConfigBridge.isBenchmarkMode(), 30.0d
            ),
            "pacer never sleeps when benchmark_mode is true"
        );
        check(VesselConfigBridge.applyConfig("vessel.benchmark_mode", "off"), "benchmark_mode off");
        check(!VesselConfigBridge.isBenchmarkMode(), "benchmarkMode false");

        check(VesselConfigBridge.applyConfig("vessel.mdi_terrain", "yes"), "mdi on");
        check(VesselConfigBridge.isMdiTerrainEnabled(), "mdi true");
        check(VesselConfigBridge.applyConfig("vessel.mdi_terrain", "no"), "mdi off");
        check(!VesselConfigBridge.isMdiTerrainEnabled(), "mdi false");

        check(VesselConfigBridge.applyConfig("vessel.server_accel", "1"), "server_accel on");
        check(VesselConfigBridge.isServerAccelEnabled(), "server_accel true");
        check(VesselConfigBridge.applyConfig("vessel.server_accel", "0"), "server_accel off");
        check(!VesselConfigBridge.isServerAccelEnabled(), "server_accel false");
    }

    private static void testFeatureMaskHexAndDecimal() {
        reset();
        check(VesselConfigBridge.applyConfig("vessel.feature_mask", "0"), "mask 0");
        checkEq(0, VesselPatchHooks.featureMask(), "mask == 0");

        check(VesselConfigBridge.applyConfig("vessel.feature_mask", "5"), "mask dec 5");
        checkEq(5, VesselPatchHooks.featureMask(), "mask == 5");

        // Leading zero is decimal, never octal.
        check(VesselConfigBridge.applyConfig("vessel.feature_mask", "010"), "mask dec 010");
        checkEq(10, VesselPatchHooks.featureMask(), "mask == 10 (decimal, not octal 8)");

        check(VesselConfigBridge.applyConfig("vessel.feature_mask", "0x15"), "mask hex 0x15");
        checkEq(0x15, VesselPatchHooks.featureMask(), "mask == 0x15");

        check(VesselConfigBridge.applyConfig("vessel.feature_mask", " 0X7Ff "), "mask hex 0X7Ff");
        checkEq(VesselPatchHooks.MASK_ALL, VesselPatchHooks.featureMask(), "mask == MASK_ALL");

        check(VesselConfigBridge.applyConfig("vessel.feature_mask", "2047"), "mask dec 2047");
        checkEq(VesselPatchHooks.MASK_ALL, VesselPatchHooks.featureMask(), "mask == 2047");

        // High bits above MASK_ALL are masked off by VesselPatchHooks.setFeatureMask.
        check(VesselConfigBridge.applyConfig("vessel.feature_mask", "0xFFFFFFFF"), "mask 0xFFFFFFFF");
        checkEq(VesselPatchHooks.MASK_ALL, VesselPatchHooks.featureMask(), "masked to MASK_ALL");

        check(VesselConfigBridge.applyConfig("vessel.feature_mask", "4294967295"), "mask u32 max");
        checkEq(VesselPatchHooks.MASK_ALL, VesselPatchHooks.featureMask(), "u32 max masked to MASK_ALL");

        check(VesselConfigBridge.applyConfig("vessel.feature_mask", "0x8003"), "mask 0x8003");
        checkEq(0x3, VesselPatchHooks.featureMask(), "0x8003 masked to 0x3");

        checkEq(0L, VesselConfigBridge.rejectedConfigs(), "zero rejections for valid masks");
    }

    private static void testInvalidValueRejectionNoMutation() {
        reset();
        // Establish distinctive baseline state.
        check(VesselConfigBridge.applyConfig("vessel.profile", "balanced"), "baseline balanced");
        check(VesselConfigBridge.applyConfig("vessel.mdi_terrain", "true"), "baseline mdi true");
        check(VesselConfigBridge.applyConfig("vessel.server_accel", "true"), "baseline server true");
        check(VesselConfigBridge.applyConfig("vessel.benchmark_mode", "true"), "baseline bench true");
        long appliedBefore = VesselConfigBridge.appliedConfigs();
        int maskBefore = VesselPatchHooks.featureMask();
        String profileBefore = VesselConfigBridge.activeProfile();

        String[][] invalidPairs = new String[][] {
            { "vessel.", "true" },
            { "vessel.unknown_key", "true" },
            { "vessel.ENABLED", "false" },
            { "vessel.enabled", null },
            { "vessel.enabled", "" },
            { "vessel.enabled", "   " },
            { "vessel.enabled", "2" },
            { "vessel.enabled", "-1" },
            { "vessel.enabled", "maybe" },
            { "vessel.enabled", "y" },
            { "vessel.enabled", "n" },
            { "vessel.profile", null },
            { "vessel.profile", "" },
            { "vessel.profile", "custom" },
            { "vessel.profile", "full" },
            { "vessel.profile", "turbo" },
            { "vessel.feature_mask", null },
            { "vessel.feature_mask", "" },
            { "vessel.feature_mask", "   " },
            { "vessel.feature_mask", "0x" },
            { "vessel.feature_mask", "0X" },
            { "vessel.feature_mask", "0xGG" },
            { "vessel.feature_mask", "0x-1" },
            { "vessel.feature_mask", "0x+1" },
            { "vessel.feature_mask", "-1" },
            { "vessel.feature_mask", "+1" },
            { "vessel.feature_mask", "0x100000000" },
            { "vessel.feature_mask", "4294967296" },
            { "vessel.feature_mask", "99999999999999999999999" },
            { "vessel.feature_mask", "12.5" },
            { "vessel.feature_mask", "1_0" },
            { "vessel.feature_mask", "#10" },
            { "vessel.feature_mask", "0b101" },
            { "vessel.feature_mask", "0x 10" },
            { "vessel.feature_mask", "\u0661" },
            { "vessel.entity_cull", "nope" },
            { "vessel.be_cull", "2" },
            { "vessel.section_cull", "" },
            { "vessel.cave_graph", null },
            { "vessel.lightmap_cache", "enabled" },
            { "vessel.fog_cache", "disabled" },
            { "vessel.sky_cache", "tru" },
            { "vessel.quad_intern", "fals" },
            { "vessel.random_tick", "10" },
            { "vessel.immediate_batch", "t" },
            { "vessel.frame_pacer", "f" },
            { "vessel.benchmark_mode", "sure" },
            { "vessel.mdi_terrain", "2" },
            { "vessel.server_accel", "invalid" },
            { "vessel.reset_counters", "2" },
            { "vessel.reset_counters", "maybe" },
            { "vessel.invalidate_all", "" },
            { "vessel.invalidate_all", null }
        };

        for (int i = 0; i < invalidPairs.length; i++) {
            String k = invalidPairs[i][0];
            String v = invalidPairs[i][1];
            check(!VesselConfigBridge.applyConfig(k, v), "reject " + k + "=" + v);
        }

        // Verify zero state mutation and exact counters.
        checkEq(appliedBefore, VesselConfigBridge.appliedConfigs(), "applied unchanged");
        checkEq((long) invalidPairs.length, VesselConfigBridge.rejectedConfigs(), "rejected exact");
        check(VesselPatchHooks.isEnabled(), "enabled unchanged");
        checkEq(maskBefore, VesselPatchHooks.featureMask(), "mask unchanged");
        check(VesselConfigBridge.isMdiTerrainEnabled(), "mdi unchanged");
        check(VesselConfigBridge.isServerAccelEnabled(), "server_accel unchanged");
        check(VesselConfigBridge.isBenchmarkMode(), "benchmark_mode unchanged");
        checkStr(profileBefore, VesselConfigBridge.activeProfile(), "profile unchanged");
    }

    private static void testResetCountersAndInvalidateAll() {
        reset();
        check(VesselConfigBridge.applyConfig("vessel.profile", "max"), "enable max");
        check(VesselPatchHooks.shouldRecomputeLightmap(42L), "lm prime");
        check(!VesselPatchHooks.shouldRecomputeLightmap(42L), "lm cached (skip 1)");
        check(!VesselPatchHooks.shouldRandomTickSection(0), "random tick skip 1");
        checkEq(1L, VesselPatchHooks.snapshot().lightmapSkips(), "lm skip == 1");
        checkEq(1L, VesselPatchHooks.snapshot().randomTickSkips(), "rt skip == 1");

        // Falsy values are valid no-ops.
        check(VesselConfigBridge.applyConfig("vessel.invalidate_all", "0"), "invalidate 0 no-op");
        check(!VesselPatchHooks.shouldRecomputeLightmap(42L), "lm still cached after 0 (skip 2)");
        check(VesselConfigBridge.applyConfig("vessel.reset_counters", "false"), "reset false no-op");
        checkEq(2L, VesselPatchHooks.snapshot().lightmapSkips(), "lm skip still 2");
        checkEq(1L, VesselPatchHooks.snapshot().randomTickSkips(), "rt skip still 1");

        // Invalid values rejected with no side effect.
        check(!VesselConfigBridge.applyConfig("vessel.invalidate_all", "bogus"), "invalidate bogus");
        check(!VesselConfigBridge.applyConfig("vessel.reset_counters", "bogus"), "reset bogus");
        check(!VesselPatchHooks.shouldRecomputeLightmap(42L), "lm still cached after bogus (skip 3)");
        checkEq(3L, VesselPatchHooks.snapshot().lightmapSkips(), "lm skip == 3");

        // Truthy invalidate_all forces recompute.
        check(VesselConfigBridge.applyConfig("vessel.invalidate_all", "true"), "invalidate true");
        check(VesselPatchHooks.shouldRecomputeLightmap(42L), "lm recomputes after invalidate_all");
        check(VesselConfigBridge.applyConfig("vessel.invalidate_all", "1"), "invalidate 1");
        check(VesselPatchHooks.shouldRecomputeLightmap(42L), "lm recomputes after invalidate_all 1");

        // Truthy reset_counters zeroes hook counters without clearing applied/rejected counts.
        long appliedBefore = VesselConfigBridge.appliedConfigs();
        long rejectedBefore = VesselConfigBridge.rejectedConfigs();
        check(VesselConfigBridge.applyConfig("vessel.reset_counters", "1"), "reset 1");
        TelemetrySnapshot snap = VesselPatchHooks.snapshot();
        checkEq(0L, snap.lightmapSkips(), "lm skip reset to 0");
        checkEq(0L, snap.randomTickSkips(), "rt skip reset to 0");
        checkEq(appliedBefore + 1L, VesselConfigBridge.appliedConfigs(), "applied incremented");
        checkEq(rejectedBefore, VesselConfigBridge.rejectedConfigs(), "rejected preserved");

        check(!VesselPatchHooks.shouldRandomTickSection(0), "rt skip again");
        check(VesselConfigBridge.applyConfig("vessel.reset_counters", "true"), "reset true");
        checkEq(0L, VesselPatchHooks.snapshot().randomTickSkips(), "rt skip reset by true");
    }

    private static void testApplySystemPropertiesAndPrecedence() {
        reset();
        // Precedence: profile -> feature_mask -> individual toggles -> enabled -> actions -> unknown.
        Properties p = new Properties();
        p.setProperty("unrelated.key", "ignored");
        p.setProperty("vessel.cave_graph", "false");
        p.setProperty("vessel.profile", "max");
        p.setProperty("vessel.mdi_terrain", "false");
        p.setProperty("vessel.server_accel", "true");
        p.setProperty("vessel.benchmark_mode", "false");
        p.setProperty("vessel.unknown_prop", "1");

        int applied = VesselConfigBridge.applyProperties(p, null);
        checkEq(5, applied, "5 valid props applied");
        checkEq(1L, VesselConfigBridge.rejectedConfigs(), "1 unknown prop rejected");
        check(VesselPatchHooks.isEnabled(), "enabled by profile=max");
        checkEq(
            VesselPatchHooks.MASK_ALL & ~VesselPatchHooks.MASK_CAVE_GRAPH,
            VesselPatchHooks.featureMask(),
            "cave_graph override wins over profile=max"
        );
        check(!VesselConfigBridge.isMdiTerrainEnabled(), "mdi_terrain override wins over profile=max");
        check(VesselConfigBridge.isServerAccelEnabled(), "server_accel applied");
        check(!VesselConfigBridge.isBenchmarkMode(), "benchmark_mode false without env");

        // MARROW_BENCH_AB=1 forces benchmarkMode=true even when vessel.benchmark_mode=false.
        reset();
        int appliedBench = VesselConfigBridge.applyProperties(p, "1");
        checkEq(6, appliedBench, "5 props + MARROW_BENCH_AB=1");
        check(VesselConfigBridge.isBenchmarkMode(), "MARROW_BENCH_AB=1 overrides benchmark_mode=false");

        // feature_mask overrides profile, individual toggle overrides feature_mask, enabled overrides all.
        reset();
        Properties order = new Properties();
        order.setProperty("vessel.profile", "max");
        order.setProperty("vessel.feature_mask", "0x07");
        order.setProperty("vessel.entity_cull", "false");
        order.setProperty("vessel.enabled", "false");
        order.setProperty("vessel.benchmark_mode", "true");
        checkEq(5, VesselConfigBridge.applyProperties(order, "1"), "5 props, MARROW_BENCH_AB idempotent");
        check(!VesselPatchHooks.isEnabled(), "enabled=false overrides profile=max");
        checkEq(0x06, VesselPatchHooks.featureMask(), "entity_cull=false overrides feature_mask=0x07");
        check(VesselConfigBridge.isBenchmarkMode(), "benchmark_mode stays true");

        // MARROW_BENCH_AB=0 leaves benchmark_mode untouched.
        reset();
        VesselConfigBridge.applyProperties(p, "0");
        check(!VesselConfigBridge.isBenchmarkMode(), "MARROW_BENCH_AB=0 keeps false");

        // MARROW_BENCH_AB=invalid is rejected cleanly without setting benchmarkMode.
        reset();
        VesselConfigBridge.applyProperties(new Properties(), "not-a-bool");
        check(!VesselConfigBridge.isBenchmarkMode(), "invalid env keeps false");
        checkEq(1L, VesselConfigBridge.rejectedConfigs(), "invalid env increments rejected");

        // Bisect a single feature from profile=off with enabled=true.
        reset();
        Properties single = new Properties();
        single.setProperty("vessel.enabled", "true");
        single.setProperty("vessel.entity_cull", "true");
        single.setProperty("vessel.profile", "off");
        checkEq(3, VesselConfigBridge.applyProperties(single, null), "3 single-bisect props");
        check(VesselPatchHooks.isEnabled(), "enabled=true wins over profile=off");
        checkEq(
            VesselPatchHooks.MASK_ENTITY_CULL,
            VesselPatchHooks.featureMask(),
            "only entity_cull enabled from profile=off"
        );

        // Live System.getProperties() path (save/restore keys cleanly).
        reset();
        String[] propKeys = new String[] {
            "vessel.profile", "vessel.frame_pacer", "vessel.benchmark_mode"
        };
        Map<String, String> saved = new HashMap<String, String>();
        for (int i = 0; i < propKeys.length; i++) {
            saved.put(propKeys[i], System.getProperty(propKeys[i]));
        }
        try {
            System.setProperty("vessel.frame_pacer", "false");
            System.setProperty("vessel.profile", "safe");
            System.setProperty("vessel.benchmark_mode", "true");
            int count = VesselConfigBridge.applySystemProperties();
            checkEq(3, count, "applySystemProperties applied 3");
            check(VesselPatchHooks.isEnabled(), "sysprop enabled");
            checkEq(
                VesselConfigBridge.MASK_SAFE & ~VesselPatchHooks.MASK_FRAME_PACER,
                VesselPatchHooks.featureMask(),
                "sysprop mask minus frame_pacer"
            );
            check(VesselConfigBridge.isBenchmarkMode(), "sysprop benchmark_mode true");
        } finally {
            for (int i = 0; i < propKeys.length; i++) {
                String prev = saved.get(propKeys[i]);
                if (prev == null) {
                    System.clearProperty(propKeys[i]);
                } else {
                    System.setProperty(propKeys[i], prev);
                }
            }
        }
    }

    private static void testPerfSystemPropertiesAndBenchAbArms() {
        reset();
        // applyConfig remains strictly vessel.*-only.
        check(!VesselConfigBridge.applyConfig("marrow.perf.enabled", "true"), "applyConfig ignores marrow.perf.enabled");
        check(!VesselConfigBridge.applyConfig("marrow.perf.idle", "false"), "applyConfig ignores marrow.perf.idle");
        checkEq(0L, VesselConfigBridge.appliedConfigs(), "applyConfig perf ignored applied=0");
        checkEq(0L, VesselConfigBridge.rejectedConfigs(), "applyConfig perf ignored rejected=0");

        // Arm C (bench-ab): marrow.perf.enabled=true, marrow.perf.idle=false, MARROW_BENCH_AB=1.
        Properties armC = new Properties();
        armC.setProperty("marrow.perf.enabled", "true");
        armC.setProperty("marrow.perf.idle", "false");
        armC.setProperty("marrow.perf.fps", "60");
        int appliedC = VesselConfigBridge.applyProperties(armC, "1");
        checkEq(3, appliedC, "Arm C applied perf.enabled + perf.idle + MARROW_BENCH_AB");
        checkEq(0L, VesselConfigBridge.rejectedConfigs(), "Arm C rejected=0 (marrow.perf.fps ignored)");
        check(VesselPatchHooks.isEnabled(), "Arm C enables VesselPatchHooks");
        int expectedArmCMask = VesselConfigBridge.MASK_BALANCED & ~VesselPatchHooks.MASK_FRAME_PACER;
        checkEq(expectedArmCMask, VesselPatchHooks.featureMask(), "Arm C enables balanced minus frame_pacer");
        check(VesselPatchHooks.isFeatureEnabled(VesselPatchHooks.MASK_ENTITY_CULL), "Arm C entityCull on");
        check(VesselPatchHooks.isFeatureEnabled(VesselPatchHooks.MASK_BE_CULL), "Arm C beCull on");
        check(VesselPatchHooks.isFeatureEnabled(VesselPatchHooks.MASK_LIGHTMAP_CACHE), "Arm C lightmapCache on");
        check(!VesselPatchHooks.isFeatureEnabled(VesselPatchHooks.MASK_CAVE_GRAPH), "Arm C caveGraph off");
        check(!VesselPatchHooks.isFeatureEnabled(VesselPatchHooks.MASK_FRAME_PACER), "Arm C framePacer off");
        check(VesselConfigBridge.isServerAccelEnabled(), "Arm C serverAccel on");
        check(VesselConfigBridge.isMdiTerrainEnabled(), "Arm C mdiTerrain on");
        check(VesselConfigBridge.isBenchmarkMode(), "Arm C benchmarkMode on");
        checkStr("custom", VesselConfigBridge.activeProfile(), "Arm C profile custom");

        // marrow.perf.enabled=true alone yields MASK_BALANCED + mdiTerrain + serverAccel.
        reset();
        Properties perfOn = new Properties();
        perfOn.setProperty("marrow.perf.enabled", "true");
        checkEq(1, VesselConfigBridge.applyProperties(perfOn, null), "perfOn applied=1");
        check(VesselPatchHooks.isEnabled(), "perfOn enabled");
        checkEq(VesselConfigBridge.MASK_BALANCED, VesselPatchHooks.featureMask(), "perfOn MASK_BALANCED");
        check(VesselConfigBridge.isServerAccelEnabled(), "perfOn serverAccel on");
        check(VesselConfigBridge.isMdiTerrainEnabled(), "perfOn mdiTerrain on");
        check(!VesselConfigBridge.isBenchmarkMode(), "perfOn benchmarkMode off");
        checkStr("custom", VesselConfigBridge.activeProfile(), "perfOn profile custom");

        // Arm B (bench-ab): starting from enabled max + serverAccel, disables everything cleanly.
        check(VesselConfigBridge.applyConfig("vessel.profile", "max"), "prime max before Arm B");
        check(VesselConfigBridge.applyConfig("vessel.server_accel", "true"), "prime serverAccel before Arm B");
        Properties armB = new Properties();
        armB.setProperty("marrow.perf.enabled", "false");
        armB.setProperty("marrow.perf.idle", "false");
        int appliedB = VesselConfigBridge.applyProperties(armB, "1");
        checkEq(3, appliedB, "Arm B applied perf.enabled + perf.idle + MARROW_BENCH_AB");
        check(!VesselPatchHooks.isEnabled(), "Arm B disables VesselPatchHooks");
        checkEq(0, VesselPatchHooks.featureMask(), "Arm B clears featureMask");
        check(!VesselConfigBridge.isServerAccelEnabled(), "Arm B disables serverAccel");
        check(!VesselConfigBridge.isMdiTerrainEnabled(), "Arm B disables mdiTerrain");
        check(VesselConfigBridge.isBenchmarkMode(), "Arm B keeps benchmarkMode from env");
        checkStr("off", VesselConfigBridge.activeProfile(), "Arm B profile off");

        // Explicit vessel.* overrides marrow.perf.enabled and marrow.perf.idle.
        reset();
        Properties overrideOff = new Properties();
        overrideOff.setProperty("marrow.perf.enabled", "true");
        overrideOff.setProperty("vessel.profile", "off");
        checkEq(2, VesselConfigBridge.applyProperties(overrideOff, null), "overrideOff applied=2");
        check(!VesselPatchHooks.isEnabled(), "vessel.profile=off overrides marrow.perf.enabled=true");
        check(!VesselConfigBridge.isServerAccelEnabled(), "vessel.profile=off clears serverAccel");

        reset();
        Properties overrideMax = new Properties();
        overrideMax.setProperty("marrow.perf.enabled", "false");
        overrideMax.setProperty("vessel.profile", "max");
        checkEq(2, VesselConfigBridge.applyProperties(overrideMax, null), "overrideMax applied=2");
        check(VesselPatchHooks.isEnabled(), "vessel.profile=max overrides marrow.perf.enabled=false");
        check(VesselConfigBridge.isMdiTerrainEnabled(), "vessel.profile=max enables mdi");

        reset();
        Properties overrideSrv = new Properties();
        overrideSrv.setProperty("marrow.perf.enabled", "true");
        overrideSrv.setProperty("vessel.server_accel", "false");
        checkEq(2, VesselConfigBridge.applyProperties(overrideSrv, null), "overrideSrv applied=2");
        check(VesselPatchHooks.isEnabled(), "overrideSrv stays enabled");
        check(!VesselConfigBridge.isServerAccelEnabled(), "vessel.server_accel=false overrides perf.enabled=true");

        reset();
        Properties overrideMdi = new Properties();
        overrideMdi.setProperty("marrow.perf.enabled", "true");
        overrideMdi.setProperty("vessel.mdi_terrain", "false");
        checkEq(2, VesselConfigBridge.applyProperties(overrideMdi, null), "overrideMdi applied=2");
        check(VesselPatchHooks.isEnabled(), "overrideMdi stays enabled");
        check(!VesselConfigBridge.isMdiTerrainEnabled(), "vessel.mdi_terrain=false overrides perf.enabled=true");
        checkStr("balanced", VesselConfigBridge.activeProfile(), "overrideMdi profile balanced");

        reset();
        Properties idleWithProfile = new Properties();
        idleWithProfile.setProperty("vessel.profile", "balanced");
        idleWithProfile.setProperty("marrow.perf.idle", "false");
        checkEq(2, VesselConfigBridge.applyProperties(idleWithProfile, null), "idleWithProfile applied=2");
        check(!VesselPatchHooks.isFeatureEnabled(VesselPatchHooks.MASK_FRAME_PACER), "perf.idle=false overrides profile");

        reset();
        Properties idleOverridden = new Properties();
        idleOverridden.setProperty("vessel.profile", "balanced");
        idleOverridden.setProperty("marrow.perf.idle", "false");
        idleOverridden.setProperty("vessel.frame_pacer", "true");
        checkEq(3, VesselConfigBridge.applyProperties(idleOverridden, null), "idleOverridden applied=3");
        check(VesselPatchHooks.isFeatureEnabled(VesselPatchHooks.MASK_FRAME_PACER), "vessel.frame_pacer overrides perf.idle");

        // Invalid / blank values are rejected without mutating state.
        reset();
        Properties bad = new Properties();
        bad.setProperty("marrow.perf.enabled", "maybe");
        bad.setProperty("marrow.perf.idle", "   ");
        checkEq(0, VesselConfigBridge.applyProperties(bad, null), "bad perf props applied=0");
        checkEq(2L, VesselConfigBridge.rejectedConfigs(), "bad perf props rejected=2");
        check(!VesselPatchHooks.isEnabled(), "bad perf props leave enabled=false");
        checkEq(VesselPatchHooks.MASK_ALL, VesselPatchHooks.featureMask(), "bad perf props leave mask untouched");

        // Live System.getProperties() path with save/restore.
        reset();
        String prevEn = System.getProperty("marrow.perf.enabled");
        String prevIdle = System.getProperty("marrow.perf.idle");
        try {
            System.setProperty("marrow.perf.enabled", "true");
            System.setProperty("marrow.perf.idle", "false");
            int count = VesselConfigBridge.applySystemProperties();
            check(count >= 2, "live applySystemProperties applied >= 2: " + count);
            check(VesselPatchHooks.isEnabled(), "live perf.enabled=true active");
            check(!VesselPatchHooks.isFeatureEnabled(VesselPatchHooks.MASK_FRAME_PACER), "live perf.idle=false active");
            check(VesselConfigBridge.isServerAccelEnabled(), "live serverAccel active");
            check(VesselConfigBridge.isMdiTerrainEnabled(), "live mdiTerrain active");
        } finally {
            if (prevEn == null) {
                System.clearProperty("marrow.perf.enabled");
            } else {
                System.setProperty("marrow.perf.enabled", prevEn);
            }
            if (prevIdle == null) {
                System.clearProperty("marrow.perf.idle");
            } else {
                System.setProperty("marrow.perf.idle", prevIdle);
            }
            reset();
        }
    }

    private static void testBenchAbEnvSubprocess() throws Exception {
        String javaHome = System.getProperty("java.home");
        String exeName = File.separatorChar == '\\' ? "java.exe" : "java";
        File javaBin = new File(new File(javaHome, "bin"), exeName);
        if (!javaBin.isFile()) {
            javaBin = new File(new File(javaHome, "bin"), "java");
        }
        check(javaBin.isFile(), "located java binary: " + javaBin.getAbsolutePath());

        ProcessBuilder pb = new ProcessBuilder(
            javaBin.getAbsolutePath(),
            "-ea",
            "-Dvessel.profile=max",
            "-Dvessel.cave_graph=false",
            "-Dvessel.benchmark_mode=false",
            "-cp",
            System.getProperty("java.class.path"),
            VesselConfigBridgeTest.class.getName(),
            SUBPROCESS_ARG
        );
        pb.environment().put("MARROW_BENCH_AB", "1");
        pb.redirectErrorStream(true);
        Process proc = pb.start();
        StringBuilder out = new StringBuilder();
        try (BufferedReader br = new BufferedReader(
            new InputStreamReader(proc.getInputStream(), StandardCharsets.UTF_8)
        )) {
            String line;
            while ((line = br.readLine()) != null) {
                out.append(line).append('\n');
            }
        }
        boolean exited = proc.waitFor(30L, TimeUnit.SECONDS);
        if (!exited) {
            proc.destroyForcibly();
        }
        check(exited, "subprocess exited in time");
        checkEq(0, exited ? proc.exitValue() : -1, "subprocess exit 0: " + out);
        String text = out.toString();
        int expectedMask = VesselPatchHooks.MASK_ALL & ~VesselPatchHooks.MASK_CAVE_GRAPH;
        check(text.contains("APPLIED=4\n"), "subprocess APPLIED=4: " + text);
        check(text.contains("BENCH=true\n"), "subprocess BENCH=true: " + text);
        check(text.contains("ENABLED=true\n"), "subprocess ENABLED=true: " + text);
        check(text.contains("MASK=" + expectedMask + "\n"), "subprocess MASK: " + text);
        check(text.contains("MDI=true\n"), "subprocess MDI=true: " + text);
        check(text.contains("PROFILE=custom\n"), "subprocess PROFILE=custom: " + text);
        check(text.contains("REJECTED=0\n"), "subprocess REJECTED=0: " + text);
    }

    private static void testExactTelemetryJsonAndRfc8259() {
        reset();
        String expectedEmpty = "{"
            + "\"enabled\":false,"
            + "\"profile\":\"off\","
            + "\"feature_mask\":" + VesselPatchHooks.MASK_ALL + ","
            + "\"benchmark_mode\":false,"
            + "\"mdi_terrain\":false,"
            + "\"server_accel\":false,"
            + "\"entities_tested\":0,"
            + "\"entities_culled\":0,"
            + "\"block_entities_tested\":0,"
            + "\"block_entities_culled\":0,"
            + "\"sections_tested\":0,"
            + "\"sections_culled\":0,"
            + "\"lightmap_skips\":0,"
            + "\"fog_skips\":0,"
            + "\"quads_interned\":0,"
            + "\"random_tick_skips\":0,"
            + "\"errors\":0,"
            + "\"applied_configs\":0,"
            + "\"rejected_configs\":0"
            + "}";
        String actualEmpty = VesselConfigBridge.formatTelemetryJson();
        checkStr(expectedEmpty, actualEmpty, "exact empty telemetry JSON");
        assertStrictFlatJsonObject(actualEmpty, 19);

        // Populate every single counter and flag.
        check(VesselConfigBridge.applyConfig("vessel.profile", "max"), "json profile max");
        check(VesselConfigBridge.applyConfig("vessel.benchmark_mode", "1"), "json bench 1");
        check(VesselConfigBridge.applyConfig("vessel.server_accel", "yes"), "json server yes");
        check(!VesselConfigBridge.applyConfig("vessel.enabled", "bogus"), "json rejected 1");
        check(!VesselConfigBridge.applyConfig("vessel.profile", "nope"), "json rejected 2");

        // Camera at (8, 72, 8) looking +Z (yaw=0, pitch=0).
        VesselPatchHooks.beginFrame(0, 8.0d, 72.0d, 8.0d, 0.0f, 0.0f, 70.0f, 16.0f / 9.0f, 0.05f, 256.0f, 1L);

        // 2 entities tested: 1 visible in front, 1 culled behind.
        check(VesselPatchHooks.shouldRenderEntity(7.5d, 71.0d, 40.0d, 8.5d, 73.0d, 41.0d, 0), "ent front");
        check(!VesselPatchHooks.shouldRenderEntity(7.5d, 71.0d, -40.0d, 8.5d, 73.0d, -39.0d, 0), "ent behind");

        // 3 block entities tested: 1 visible, 2 culled behind.
        check(VesselPatchHooks.shouldRenderBlockEntity(8, 72, 40, 0), "be front");
        check(!VesselPatchHooks.shouldRenderBlockEntity(8, 72, -40, 0), "be behind 1");
        check(!VesselPatchHooks.shouldRenderBlockEntity(8, 72, -44, 0), "be behind 2");

        // 2 sections tested: 1 visible, 1 culled behind.
        check(VesselPatchHooks.shouldRenderSection(0, 4, 3), "sec front");
        check(!VesselPatchHooks.shouldRenderSection(0, 4, -3), "sec behind");

        // Lightmap: prime + 2 skips. Fog: prime + 1 skip.
        check(VesselPatchHooks.shouldRecomputeLightmap(100L), "lm prime");
        check(!VesselPatchHooks.shouldRecomputeLightmap(100L), "lm skip 1");
        check(!VesselPatchHooks.shouldRecomputeLightmap(100L), "lm skip 2");
        check(VesselPatchHooks.shouldRecomputeFog(200L), "fog prime");
        check(!VesselPatchHooks.shouldRecomputeFog(200L), "fog skip 1");

        // Quads interned: 2 replaced, then 1 throwing interner -> errors = 1.
        final int[] canonical = new int[] { 1, 2, 3, 4 };
        VesselPatchHooks.registerQuadInterner(new QuadInterner() {
            @Override
            public int[] intern(int[] vertices) {
                return canonical;
            }
        });
        check(VesselPatchHooks.internQuadVertices(new int[] { 1, 2, 3, 4 }) == canonical, "quad 1");
        check(VesselPatchHooks.internQuadVertices(new int[] { 1, 2, 3, 4 }) == canonical, "quad 2");

        VesselPatchHooks.registerQuadInterner(new QuadInterner() {
            @Override
            public int[] intern(int[] vertices) {
                throw new IllegalStateException("expected test error");
            }
        });
        int[] raw = new int[] { 9, 9, 9, 9 };
        check(VesselPatchHooks.internQuadVertices(raw) == raw, "throwing interner fails open");

        // Random tick skips: 4.
        for (int i = 0; i < 4; i++) {
            check(!VesselPatchHooks.shouldRandomTickSection(0), "rt skip " + i);
        }

        String expectedFull = "{"
            + "\"enabled\":true,"
            + "\"profile\":\"max\","
            + "\"feature_mask\":" + VesselPatchHooks.MASK_ALL + ","
            + "\"benchmark_mode\":true,"
            + "\"mdi_terrain\":true,"
            + "\"server_accel\":true,"
            + "\"entities_tested\":2,"
            + "\"entities_culled\":1,"
            + "\"block_entities_tested\":3,"
            + "\"block_entities_culled\":2,"
            + "\"sections_tested\":2,"
            + "\"sections_culled\":1,"
            + "\"lightmap_skips\":2,"
            + "\"fog_skips\":1,"
            + "\"quads_interned\":2,"
            + "\"random_tick_skips\":4,"
            + "\"errors\":1,"
            + "\"applied_configs\":3,"
            + "\"rejected_configs\":2"
            + "}";
        String actualFull1 = VesselConfigBridge.formatTelemetryJson();
        String actualFull2 = VesselConfigBridge.formatTelemetryJson();
        checkStr(expectedFull, actualFull1, "exact populated telemetry JSON");
        checkStr(actualFull1, actualFull2, "telemetry JSON deterministic");
        assertStrictFlatJsonObject(actualFull1, 19);
    }

    private static void testAtomicSettingsSnapshotAndUnlockedCallbacks() throws Exception {
        reset();
        check(VesselConfigBridge.applyConfig("vessel.profile", "max"), "prime max");

        // 1. Register a RenderFactorCache whose invalidateAll invokes VesselConfigBridge from another thread.
        // If VesselConfigBridge held LOCK while notifying callbacks, this join would deadlock.
        final AtomicInteger callbackCount = new AtomicInteger();
        final AtomicReference<Throwable> callbackError = new AtomicReference<Throwable>();
        VesselPatchHooks.registerRenderFactorCache(new RenderFactorCache() {
            @Override
            public boolean shouldRecomputeLightmap(long envKey) { return true; }
            @Override
            public boolean shouldRecomputeFog(long envKey) { return true; }
            @Override
            public boolean shouldRecomputeSky(long envKey) { return true; }
            @Override
            public void invalidateAll() {
                callbackCount.incrementAndGet();
                Thread helper = new Thread(() -> {
                    try {
                        VesselConfigBridge.activeProfile();
                        VesselConfigBridge.formatTelemetryJson();
                        if (!VesselConfigBridge.applyConfig("vessel.benchmark_mode", "true")) {
                            throw new AssertionError("helper applyConfig returned false");
                        }
                    } catch (Throwable t) {
                        callbackError.compareAndSet(null, t);
                    }
                }, "vessel-cfg-callback-helper");
                helper.setDaemon(true);
                helper.start();
                try {
                    helper.join(5_000L);
                } catch (InterruptedException ex) {
                    Thread.currentThread().interrupt();
                    callbackError.compareAndSet(null, ex);
                    return;
                }
                if (helper.isAlive()) {
                    callbackError.compareAndSet(null, new AssertionError("deadlock: LOCK held during invalidateAll callback"));
                }
            }
        });

        check(VesselConfigBridge.applyConfig("vessel.profile", "off"), "max -> off fires unlocked callback");
        check(VesselConfigBridge.applyConfig("vessel.lightmap_cache", "true"), "feature bit fires unlocked callback");
        check(VesselConfigBridge.applyConfig("vessel.invalidate_all", "true"), "invalidate_all fires unlocked callback");
        Properties props = new Properties();
        props.setProperty("vessel.profile", "safe");
        props.setProperty("vessel.invalidate_all", "true");
        checkEq(2, VesselConfigBridge.applyProperties(props, null), "applyProperties fires unlocked callback");
        check(callbackCount.get() >= 4, "all callback triggers ran: " + callbackCount.get());
        check(callbackError.get() == null, "callbacks ran without holding LOCK: " + callbackError.get());
        VesselPatchHooks.registerRenderFactorCache(null);

        // 2. Lock-free SettingsSnapshot never observes torn max <-> safe (or off/balanced) transitions.
        reset();
        final int threads = 6;
        final int iters = 10_000;
        final CountDownLatch start = new CountDownLatch(1);
        final CountDownLatch done = new CountDownLatch(threads);
        final AtomicReference<Throwable> failure = new AtomicReference<Throwable>();
        final String[] profiles = new String[] { "max", "safe", "balanced", "off" };

        for (int t = 0; t < threads; t++) {
            final int tid = t;
            Thread worker = new Thread(() -> {
                try {
                    start.await(5L, TimeUnit.SECONDS);
                    if ((tid & 1) == 0) {
                        for (int i = 0; i < iters; i++) {
                            VesselConfigBridge.applyConfig("vessel.profile", profiles[(tid + i) & 3]);
                        }
                    } else {
                        for (int i = 0; i < iters * 4; i++) {
                            SettingsSnapshot s = VesselConfigBridge.settingsSnapshot();
                            String p = s.profile();
                            if ("custom".equals(p)) {
                                throw new AssertionError(
                                    "torn SettingsSnapshot: enabled=" + s.enabled()
                                        + " mask=0x" + Integer.toHexString(s.featureMask())
                                        + " mdi=" + s.mdiTerrain()
                                );
                            }
                            if ("max".equals(p) && (!s.enabled() || s.featureMask() != VesselConfigBridge.MASK_MAX || !s.mdiTerrain())) {
                                throw new AssertionError("inconsistent max snapshot");
                            }
                            if ("safe".equals(p) && (!s.enabled() || s.featureMask() != VesselConfigBridge.MASK_SAFE || s.mdiTerrain())) {
                                throw new AssertionError("inconsistent safe snapshot");
                            }
                            if ("balanced".equals(p) && (!s.enabled() || s.featureMask() != VesselConfigBridge.MASK_BALANCED || s.mdiTerrain())) {
                                throw new AssertionError("inconsistent balanced snapshot");
                            }
                            if ("off".equals(p) && s.enabled()) {
                                throw new AssertionError("inconsistent off snapshot");
                            }
                        }
                    }
                } catch (Throwable err) {
                    failure.compareAndSet(null, err);
                } finally {
                    done.countDown();
                }
            }, "vessel-cfg-snap-" + tid);
            worker.setDaemon(true);
            worker.start();
        }
        start.countDown();
        check(done.await(15L, TimeUnit.SECONDS), "snapshot concurrency workers finished");
        check(failure.get() == null, "lock-free SettingsSnapshot zero torn states: " + failure.get());
    }

    private static void testConcurrentConfigAndTelemetrySafety() throws Exception {
        reset();
        final int threads = 6;
        final int iters = 2_000;
        final CountDownLatch start = new CountDownLatch(1);
        final CountDownLatch done = new CountDownLatch(threads);
        final AtomicReference<Throwable> failure = new AtomicReference<Throwable>();
        final String[] profiles = new String[] { "off", "safe", "balanced", "max" };

        for (int t = 0; t < threads; t++) {
            final int tid = t;
            Thread worker = new Thread(new Runnable() {
                @Override
                public void run() {
                    try {
                        start.await();
                        for (int i = 0; i < iters; i++) {
                            if ((tid & 1) == 0) {
                                String prof = profiles[(tid + i) & 3];
                                if (!VesselConfigBridge.applyConfig("vessel.profile", prof)) {
                                    throw new AssertionError("profile apply failed: " + prof);
                                }
                            } else {
                                String json = VesselConfigBridge.formatTelemetryJson();
                                if (!json.startsWith("{\"enabled\":") || !json.endsWith("}")) {
                                    throw new AssertionError("malformed json: " + json);
                                }
                                // Under profile-only writes, never observe torn "custom" state.
                                if (json.contains("\"profile\":\"custom\"")) {
                                    throw new AssertionError("torn profile snapshot: " + json);
                                }
                            }
                        }
                    } catch (Throwable ex) {
                        failure.compareAndSet(null, ex);
                    } finally {
                        done.countDown();
                    }
                }
            }, "vessel-cfg-worker-" + tid);
            worker.setDaemon(true);
            worker.start();
        }
        start.countDown();
        check(done.await(15L, TimeUnit.SECONDS), "concurrent workers finished");
        check(failure.get() == null, "concurrent workers zero errors: " + failure.get());
        checkEq((long) (threads / 2) * (long) iters, VesselConfigBridge.appliedConfigs(), "concurrent applied");
        checkEq(0L, VesselConfigBridge.rejectedConfigs(), "concurrent rejected");
    }

    /** Minimal strict RFC 8259 validator for compact flat JSON objects (no whitespace). */
    private static void assertStrictFlatJsonObject(String json, int expectedKeys) {
        check(json.length() >= 2, "json length >= 2");
        check(json.charAt(0) == '{', "json starts with {");
        check(json.charAt(json.length() - 1) == '}', "json ends with }");
        for (int i = 0; i < json.length(); i++) {
            char c = json.charAt(i);
            check(c >= 0x20, "no unescaped control char at " + i);
            check(c != ' ' && c != '\t' && c != '\r' && c != '\n', "compact json without whitespace");
        }
        String body = json.substring(1, json.length() - 1);
        check(!body.endsWith(","), "no trailing comma");
        String[] entries = body.split(",", -1);
        checkEq(expectedKeys, entries.length, "json key count");
        Set<String> seen = new HashSet<String>();
        for (int i = 0; i < entries.length; i++) {
            String entry = entries[i];
            int colon = entry.indexOf(':');
            check(colon > 1 && colon < entry.length() - 1, "valid key:value entry: " + entry);
            String rawKey = entry.substring(0, colon);
            String rawVal = entry.substring(colon + 1);
            check(rawKey.charAt(0) == '"' && rawKey.charAt(rawKey.length() - 1) == '"', "quoted key: " + rawKey);
            check(seen.add(rawKey), "unique key: " + rawKey);
            boolean validBool = "true".equals(rawVal) || "false".equals(rawVal);
            boolean validStr = rawVal.length() >= 2 && rawVal.charAt(0) == '"'
                && rawVal.charAt(rawVal.length() - 1) == '"';
            boolean validInt = rawVal.matches("0|[1-9][0-9]*");
            check(validBool || validStr || validInt, "valid RFC 8259 scalar value: " + rawVal);
        }
    }

    private static void testServerAccelDisableGeneration() throws Exception {
        reset();
        checkEq(0L, VesselConfigBridge.serverAccelDisableGeneration(), "disable gen starts at 0");
        check(!VesselConfigBridge.isServerAccelEnabled(), "server_accel starts false");

        // Non-vessel and rejected updates never bump disable generation.
        check(!VesselConfigBridge.applyConfig("other.server_accel", "false"), "non-vessel ignored");
        check(!VesselConfigBridge.applyConfig(null, "false"), "null key ignored");
        check(!VesselConfigBridge.applyConfig("vessel.server_accel", "bogus"), "invalid server_accel rejected");
        check(!VesselConfigBridge.applyConfig("vessel.profile", "bogus"), "invalid profile rejected");
        check(!VesselConfigBridge.applyConfig("vessel.unknown_key", "false"), "unknown vessel key rejected");
        checkEq(0L, VesselConfigBridge.serverAccelDisableGeneration(), "rejected keys keep disable gen 0");

        // Unrelated accepted keys do not bump while server_accel is false or true.
        check(VesselConfigBridge.applyConfig("vessel.benchmark_mode", "true"), "benchmark on");
        check(VesselConfigBridge.applyConfig("vessel.entity_cull", "true"), "entity_cull on");
        check(VesselConfigBridge.applyConfig("vessel.profile", "safe"), "profile safe");
        check(VesselConfigBridge.applyConfig("vessel.reset_counters", "true"), "reset counters");
        checkEq(0L, VesselConfigBridge.serverAccelDisableGeneration(), "unrelated keys while false keep gen 0");

        check(VesselConfigBridge.applyConfig("vessel.server_accel", "true"), "enable server_accel");
        check(VesselConfigBridge.applyConfig("vessel.benchmark_mode", "false"), "benchmark off while enabled");
        checkEq(0L, VesselConfigBridge.serverAccelDisableGeneration(), "enabling does not bump gen");

        // Direct disable-then-reenable advances generation monotonically so callers cannot miss invalidation.
        check(VesselConfigBridge.applyConfig("vessel.server_accel", "false"), "disable server_accel");
        checkEq(1L, VesselConfigBridge.serverAccelDisableGeneration(), "true->false bumps gen to 1");
        check(VesselConfigBridge.applyConfig("vessel.server_accel", "true"), "re-enable server_accel");
        check(VesselConfigBridge.isServerAccelEnabled(), "server_accel re-enabled");
        checkEq(1L, VesselConfigBridge.serverAccelDisableGeneration(), "re-enable preserves bumped gen 1");

        // Explicit false commits while already false also increment generation.
        check(VesselConfigBridge.applyConfig("vessel.server_accel", "false"), "disable again");
        checkEq(2L, VesselConfigBridge.serverAccelDisableGeneration(), "second disable bumps gen to 2");
        check(VesselConfigBridge.applyConfig("vessel.server_accel", "false"), "redundant explicit false");
        checkEq(3L, VesselConfigBridge.serverAccelDisableGeneration(), "explicit false while false bumps gen to 3");

        // profile=off disables server_accel and bumps generation both from true and false.
        check(VesselConfigBridge.applyConfig("vessel.server_accel", "true"), "enable before profile off");
        check(VesselConfigBridge.applyConfig("vessel.profile", "off"), "profile off from true");
        checkEq(4L, VesselConfigBridge.serverAccelDisableGeneration(), "profile=off from true bumps gen to 4");
        check(VesselConfigBridge.applyConfig("vessel.profile", "off"), "profile off from false");
        checkEq(5L, VesselConfigBridge.serverAccelDisableGeneration(), "profile=off from false bumps gen to 5");

        // System-property batches respect final committed server_accel state.
        Properties perfOff = new Properties();
        perfOff.setProperty("marrow.perf.enabled", "false");
        check(VesselConfigBridge.applyProperties(perfOff, null) == 1, "perf.enabled=false applied");
        checkEq(6L, VesselConfigBridge.serverAccelDisableGeneration(), "perf.enabled=false bumps gen to 6");

        Properties overrideFalse = new Properties();
        overrideFalse.setProperty("marrow.perf.enabled", "true");
        overrideFalse.setProperty("vessel.server_accel", "false");
        check(VesselConfigBridge.applyProperties(overrideFalse, null) == 2, "perf=true + server_accel=false applied");
        check(!VesselConfigBridge.isServerAccelEnabled(), "override commits false");
        checkEq(7L, VesselConfigBridge.serverAccelDisableGeneration(), "batch committing false bumps gen to 7");

        Properties overrideTrue = new Properties();
        overrideTrue.setProperty("vessel.profile", "off");
        overrideTrue.setProperty("vessel.server_accel", "true");
        check(VesselConfigBridge.applyProperties(overrideTrue, null) == 2, "profile=off + server_accel=true applied");
        check(VesselConfigBridge.isServerAccelEnabled(), "override commits true");
        checkEq(7L, VesselConfigBridge.serverAccelDisableGeneration(), "batch committing true keeps gen 7");

        // resetForTest resets generation back to 0.
        reset();
        checkEq(0L, VesselConfigBridge.serverAccelDisableGeneration(), "resetForTest clears disable gen");

        // Concurrent disable/enable writers yield exact monotonic generation count.
        final int iterations = 250;
        final CountDownLatch start = new CountDownLatch(1);
        final AtomicInteger nonMonotonic = new AtomicInteger();
        final AtomicReference<Throwable> failure = new AtomicReference<Throwable>();
        Thread[] threads = new Thread[5];
        for (int t = 0; t < 4; t++) {
            final boolean enable = (t & 1) == 0;
            threads[t] = new Thread(new Runnable() {
                @Override
                public void run() {
                    try {
                        start.await();
                        String val = enable ? "true" : "false";
                        for (int i = 0; i < iterations; i++) {
                            VesselConfigBridge.applyConfig("vessel.server_accel", val);
                        }
                    } catch (Throwable ex) {
                        failure.compareAndSet(null, ex);
                    }
                }
            }, "vcb-gen-writer-" + t);
        }
        threads[4] = new Thread(new Runnable() {
            @Override
            public void run() {
                try {
                    start.await();
                    long prev = 0L;
                    for (int i = 0; i < iterations * 10; i++) {
                        long cur = VesselConfigBridge.serverAccelDisableGeneration();
                        if (cur < prev) {
                            nonMonotonic.incrementAndGet();
                        }
                        prev = cur;
                    }
                } catch (Throwable ex) {
                    failure.compareAndSet(null, ex);
                }
            }
        }, "vcb-gen-reader");
        for (int t = 0; t < threads.length; t++) {
            threads[t].start();
        }
        start.countDown();
        for (int t = 0; t < threads.length; t++) {
            threads[t].join(10_000L);
            check(!threads[t].isAlive(), "thread joined: " + threads[t].getName());
        }
        check(failure.get() == null, "no thread failure: " + failure.get());
        checkEq(0, nonMonotonic.get(), "disable gen strictly monotonic across concurrent readers");
        checkEq(2L * iterations, VesselConfigBridge.serverAccelDisableGeneration(),
            "exact count of concurrent false commits recorded");
    }

    private static void testConcurrentDirectDisableNotOverwrittenByStagedConfig() throws Exception {
        // 1. Thread A stages vessel.entity_cull=false while enabled; Thread B calls
        //    VesselPatchHooks.setEnabled(false) concurrently before A commits. Both must survive.
        reset();
        check(VesselConfigBridge.applyConfig("vessel.profile", "balanced"), "prime balanced enabled");
        check(VesselPatchHooks.isEnabled(), "starts enabled");
        check(VesselPatchHooks.isFeatureEnabled(VesselPatchHooks.MASK_ENTITY_CULL), "entity_cull starts on");

        final CountDownLatch aPaused = new CountDownLatch(1);
        final CountDownLatch bStarted = new CountDownLatch(1);
        final AtomicBoolean bDone = new AtomicBoolean(false);
        final AtomicBoolean bBlockedWhileAHoldsLock = new AtomicBoolean(false);
        final AtomicReference<Throwable> err = new AtomicReference<Throwable>();

        final Thread threadB = new Thread(new Runnable() {
            @Override
            public void run() {
                try {
                    bStarted.countDown();
                    VesselPatchHooks.setEnabled(false);
                    bDone.set(true);
                } catch (Throwable t) {
                    err.compareAndSet(null, t);
                }
            }
        }, "vcb-direct-disable-b");
        threadB.setDaemon(true);

        VesselConfigBridge.beforeCommitHookForTest = new Runnable() {
            @Override
            public void run() {
                aPaused.countDown();
                threadB.start();
                try {
                    if (!bStarted.await(5L, TimeUnit.SECONDS)) {
                        err.compareAndSet(null, new AssertionError("threadB did not start"));
                        return;
                    }
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    err.compareAndSet(null, e);
                    return;
                }
                long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5L);
                while (System.nanoTime() < deadline && !bDone.get()) {
                    if (threadB.getState() == Thread.State.BLOCKED) {
                        bBlockedWhileAHoldsLock.set(true);
                        break;
                    }
                    Thread.yield();
                }
            }
        };

        try {
            check(VesselConfigBridge.applyConfig("vessel.entity_cull", "false"), "entity_cull=false applied");
        } finally {
            VesselConfigBridge.beforeCommitHookForTest = null;
        }
        threadB.join(5_000L);
        check(aPaused.getCount() == 0L, "pre-commit hook executed");
        check(!threadB.isAlive(), "threadB finished");
        check(err.get() == null, "no thread error: " + err.get());
        check(bBlockedWhileAHoldsLock.get(), "direct setEnabled(false) blocked until staged commit released CONFIG_LOCK");
        check(bDone.get(), "threadB completed setEnabled(false)");
        check(!VesselPatchHooks.isEnabled(), "concurrent direct disable survived applyConfig commit");
        check(!VesselPatchHooks.isFeatureEnabled(VesselPatchHooks.MASK_ENTITY_CULL),
            "staged entity_cull=false survived concurrent direct disable");
        SettingsSnapshot snap = VesselConfigBridge.settingsSnapshot();
        check(!snap.enabled(), "snapshot reflects concurrent direct disable");
        check((snap.featureMask() & VesselPatchHooks.MASK_ENTITY_CULL) == 0,
            "snapshot reflects entity_cull=false");

        // 2. Same serialization guarantee for applyProperties + concurrent direct disableFeature/setEnabled.
        reset();
        check(VesselConfigBridge.applyConfig("vessel.profile", "balanced"), "prime balanced for batch");
        final CountDownLatch b2Started = new CountDownLatch(1);
        final AtomicBoolean b2Done = new AtomicBoolean(false);
        final AtomicBoolean b2Blocked = new AtomicBoolean(false);
        final Thread threadB2 = new Thread(new Runnable() {
            @Override
            public void run() {
                try {
                    b2Started.countDown();
                    VesselPatchHooks.disableFeature(VesselPatchHooks.MASK_BE_CULL);
                    VesselPatchHooks.setEnabled(false);
                    b2Done.set(true);
                } catch (Throwable t) {
                    err.compareAndSet(null, t);
                }
            }
        }, "vcb-direct-disable-b2");
        threadB2.setDaemon(true);
        VesselConfigBridge.beforeCommitHookForTest = new Runnable() {
            @Override
            public void run() {
                threadB2.start();
                try {
                    b2Started.await(5L, TimeUnit.SECONDS);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    err.compareAndSet(null, e);
                    return;
                }
                long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5L);
                while (System.nanoTime() < deadline && !b2Done.get()) {
                    if (threadB2.getState() == Thread.State.BLOCKED) {
                        b2Blocked.set(true);
                        break;
                    }
                    Thread.yield();
                }
            }
        };
        try {
            Properties p = new Properties();
            p.setProperty("vessel.entity_cull", "false");
            checkEq(1, VesselConfigBridge.applyProperties(p, null), "applyProperties applied 1 key");
        } finally {
            VesselConfigBridge.beforeCommitHookForTest = null;
        }
        threadB2.join(5_000L);
        check(!threadB2.isAlive(), "threadB2 finished");
        check(err.get() == null, "no threadB2 error: " + err.get());
        check(b2Blocked.get(), "direct disableFeature blocked until applyProperties released CONFIG_LOCK");
        check(!VesselPatchHooks.isEnabled(), "batch: concurrent disable survived");
        check(!VesselPatchHooks.isFeatureEnabled(VesselPatchHooks.MASK_ENTITY_CULL), "batch: entity_cull=false survived");
        check(!VesselPatchHooks.isFeatureEnabled(VesselPatchHooks.MASK_BE_CULL), "batch: be_cull=false survived");

        // 3. Direct setEnabled(false) running right before applyConfig (while holding CONFIG_LOCK)
        //    is visible when applyConfig acquires the lock, so both changes survive.
        reset();
        check(VesselConfigBridge.applyConfig("vessel.profile", "balanced"), "prime balanced for pre-disable");
        final CountDownLatch aStarted = new CountDownLatch(1);
        final AtomicBoolean aResult = new AtomicBoolean(false);
        final Thread threadA3 = new Thread(new Runnable() {
            @Override
            public void run() {
                try {
                    aStarted.countDown();
                    aResult.set(VesselConfigBridge.applyConfig("vessel.entity_cull", "false"));
                } catch (Throwable t) {
                    err.compareAndSet(null, t);
                }
            }
        }, "vcb-apply-a3");
        threadA3.setDaemon(true);
        synchronized (VesselPatchHooks.CONFIG_LOCK) {
            threadA3.start();
            check(aStarted.await(5L, TimeUnit.SECONDS), "threadA3 started");
            long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5L);
            while (System.nanoTime() < deadline && threadA3.getState() != Thread.State.BLOCKED) {
                Thread.yield();
            }
            check(threadA3.getState() == Thread.State.BLOCKED, "applyConfig waited for CONFIG_LOCK");
            VesselPatchHooks.setEnabled(false);
        }
        threadA3.join(5_000L);
        check(!threadA3.isAlive() && aResult.get(), "threadA3 finished after lock release");
        check(err.get() == null, "no threadA3 error: " + err.get());
        check(!VesselPatchHooks.isEnabled(), "pre-disable survived subsequent applyConfig");
        check(!VesselPatchHooks.isFeatureEnabled(VesselPatchHooks.MASK_ENTITY_CULL),
            "subsequent entity_cull=false survived pre-disable");
        check(!VesselConfigBridge.settingsSnapshot().enabled(), "snapshot stays disabled after pre-disable");

        // 4. Cache-invalidation callback runs outside CONFIG_LOCK so direct gate writers cannot deadlock.
        reset();
        check(VesselConfigBridge.applyConfig("vessel.profile", "balanced"), "prime balanced for unlocked notify");
        final AtomicReference<Throwable> notifyErr = new AtomicReference<Throwable>();
        VesselPatchHooks.registerRenderFactorCache(new RenderFactorCache() {
            @Override public boolean shouldRecomputeLightmap(long envKey) { return true; }
            @Override public boolean shouldRecomputeFog(long envKey) { return true; }
            @Override public boolean shouldRecomputeSky(long envKey) { return true; }
            @Override
            public void invalidateAll() {
                if (Thread.holdsLock(VesselPatchHooks.CONFIG_LOCK)) {
                    notifyErr.compareAndSet(null, new AssertionError("CONFIG_LOCK held during invalidateAll"));
                    return;
                }
                Thread helper = new Thread(new Runnable() {
                    @Override
                    public void run() {
                        VesselPatchHooks.setEnabled(false);
                        VesselPatchHooks.disableFeature(VesselPatchHooks.MASK_BE_CULL);
                    }
                }, "vcb-notify-direct-helper");
                helper.setDaemon(true);
                helper.start();
                try {
                    helper.join(5_000L);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    notifyErr.compareAndSet(null, e);
                    return;
                }
                if (helper.isAlive()) {
                    notifyErr.compareAndSet(null, new AssertionError("deadlock: CONFIG_LOCK held on invalidateAll"));
                }
            }
        });
        try {
            check(VesselConfigBridge.applyConfig("vessel.profile", "off"), "trigger unlocked invalidateAll");
        } finally {
            VesselPatchHooks.registerRenderFactorCache(null);
        }
        check(notifyErr.get() == null, "invalidateAll ran without holding CONFIG_LOCK: " + notifyErr.get());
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

    private static void checkStr(String expected, String actual, String msg) {
        if (expected == null ? actual == null : expected.equals(actual)) {
            passed++;
        } else {
            failed++;
            System.err.println("FAIL: " + msg + "\n  expected=" + expected + "\n  actual  =" + actual);
        }
    }
}
