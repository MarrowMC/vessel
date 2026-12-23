package com.marrow.hostcore;

import com.marrow.bridge.MarrowBridge;
import com.marrow.hostcore.VesselChunkIoPool.Compression;
import com.marrow.hostcore.VesselSimIoBridge.BindingReport;
import com.marrow.hostcore.VesselSimIoBridge.ChunkCodecBridge;
import com.marrow.hostcore.VesselSimIoBridge.ChunkTickSkipper;
import com.marrow.hostcore.VesselSimIoBridge.PoiLookupAdapter;
import com.marrow.hostcore.VesselSimIoBridge.PoiStore;
import com.marrow.hostcore.VesselSimIoBridge.SectionPoiIndex;
import com.marrow.hostcore.VesselSimIoBridge.SimIoStats;
import java.io.ByteArrayOutputStream;
import java.io.DataInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.lang.invoke.MethodHandles;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.Comparator;
import java.util.List;
import java.util.Optional;
import java.util.Random;
import java.util.concurrent.Callable;
import java.util.concurrent.CancellationException;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.IntPredicate;
import java.util.function.Predicate;
import java.util.zip.DataFormatException;
import java.util.zip.Deflater;
import java.util.zip.GZIPOutputStream;

/**
 * Pure Java 8 verification suite for {@link VesselSimIoBridge}.
 */
public final class VesselSimIoBridgeTest {
    private static int passed;
    private static int failed;

    private VesselSimIoBridgeTest() {
    }

    /** Synthetic obfuscated {@code AABB} / {@code AxisAlignedBB} target for SymbolTable tests. */
    public static final class FakeAabb {
        public final double fx0;
        public final double fy0;
        public final double fz0;
        public final double fx1;
        public final double fy1;
        public final double fz1;

        public FakeAabb(double x0, double y0, double z0, double x1, double y1, double z1) {
            this.fx0 = x0;
            this.fy0 = y0;
            this.fz0 = z0;
            this.fx1 = x1;
            this.fy1 = y1;
            this.fz1 = z1;
        }
    }

    /** Synthetic obfuscated {@code Direction$Axis} enum. */
    public enum FakeAxis {
        AX, AY, AZ
    }

    /** Synthetic obfuscated {@code BlockPos} target for SymbolTable tests. */
    public static final class FakeBlockPos {
        public final int px;
        public final int py;
        public final int pz;

        public FakeBlockPos(int x, int y, int z) {
            this.px = x;
            this.py = y;
            this.pz = z;
        }

        public long fakeAsLong() {
            return WorldEventGate.packBlockPos(px, py, pz);
        }
    }

    /** Synthetic obfuscated {@code PoiManager$Occupancy} enum (ordinal order matches vanilla). */
    public enum FakeOccupancy {
        SLOT_FREE,
        SLOT_BUSY,
        SLOT_ANY
    }

    /** Synthetic obfuscated {@code PoiManager} target for SymbolTable tests. */
    public static final class FakePoiManager {
        public final AtomicInteger calls = new AtomicInteger();
        public volatile FakeBlockPos lastOrigin;
        public volatile int lastRadius;
        public volatile FakeOccupancy lastOccupancy;
        public volatile Object probeToken = "villager_bed";
        public volatile FakeBlockPos result;
        public volatile boolean shouldThrow;

        public Optional<FakeBlockPos> fakeClosest(
            Predicate<Object> pred,
            FakeBlockPos origin,
            int radius,
            FakeOccupancy occupancy
        ) {
            calls.incrementAndGet();
            lastOrigin = origin;
            lastRadius = radius;
            lastOccupancy = occupancy;
            if (shouldThrow) {
                throw new IllegalStateException("poi-manager-boom");
            }
            if (pred != null && !pred.test(probeToken)) {
                return Optional.empty();
            }
            return Optional.ofNullable(result);
        }
    }

    /** Synthetic obfuscated 1.21.1 {@code LevelChunkSection} with private short counters. */
    public static final class FakeLevelChunkSection {
        private short fakeTickBlocks;
        private short fakeTickFluids;
        public final AtomicInteger probeCalls = new AtomicInteger();
        public volatile boolean shouldThrow;
        public volatile Runnable onProbe;

        public FakeLevelChunkSection(short blocks, short fluids) {
            this.fakeTickBlocks = blocks;
            this.fakeTickFluids = fluids;
        }

        public void setCounts(short blocks, short fluids) {
            this.fakeTickBlocks = blocks;
            this.fakeTickFluids = fluids;
        }

        public boolean fakeIsRandomTick() {
            probeCalls.incrementAndGet();
            Runnable cb = this.onProbe;
            if (cb != null) {
                cb.run();
            }
            if (shouldThrow) {
                throw new IllegalStateException("section-probe-boom");
            }
            return fakeTickBlocks > 0 || fakeTickFluids > 0;
        }
    }

    /** Synthetic obfuscated 1.7.10 {@code ExtendedBlockStorage} with private int counter. */
    public static final class FakeExtendedBlockStorage {
        private int fakeTickRef;
        public final AtomicInteger probeCalls = new AtomicInteger();

        public FakeExtendedBlockStorage(int tickRef) {
            this.fakeTickRef = tickRef;
        }

        public void setTickRef(int tickRef) {
            this.fakeTickRef = tickRef;
        }

        public boolean fakeNeedsTick() {
            probeCalls.incrementAndGet();
            return fakeTickRef > 0;
        }
    }

    /** Synthetic obfuscated chunk I/O worker marker class. */
    public static final class FakeIoWorker {
    }

    public static void main(String[] args) throws Exception {
        try {
            testBytecodeMajorVersion();
            testCollideBasicAllAxes();
            testCollideEpsilonGrazingAndPenetration();
            testCollideZeroNaNAndDegenerate();
            testCollideDifferentialAgainstVanillaReference();
            testChunkCodecSyncTypesAndSectors();
            testChunkCodecBombsAndLimits();
            testChunkCodecAsyncPoolAndLifecycle();
            testPoiLookupAdapterStoreAndReflection();
            testChunkTickSkipperCacheAndPatchHooks();
            testChunkTickSkipperReflection121And17();
            testChunkTickSkipperIncompleteModernAndProbeInvalidation();
            testChunkTickSkipperConcurrency();
            testFullBindingIdentityAndShutdown();
            testSimIoStatsValueSemantics();
            testSectionPoiIndexAndChunkCodecHelpers();
            testSectionPoiIndexOutOfRangeCoordinatesDoNotAlias();
        } finally {
            VesselSimIoBridge.resetForTest();
            VesselPatchHooks.resetForTest();
            VesselChunkIoPool.releaseCurrentThreadCodec();
        }

        checkEq(
            0,
            VesselChunkIoPool.totalActiveNativeCodecHandles(),
            "zero leaked native zlib handles after test suite"
        );

        System.out.println("[VesselSimIoBridgeTest] passed=" + passed + " failed=" + failed);
        if (failed > 0) {
            System.exit(1);
        }
    }

    private static void testBytecodeMajorVersion() throws IOException {
        Class<?>[] classes = new Class<?>[] {
            VesselSimIoBridge.class,
            SimIoStats.class,
            BindingReport.class,
            PoiStore.class,
            SectionPoiIndex.class,
            PoiLookupAdapter.class,
            ChunkTickSkipper.class,
            ChunkCodecBridge.class
        };
        for (int i = 0; i < classes.length; i++) {
            Class<?> c = classes[i];
            checkEq(52, readClassMajorVersion(c), c.getSimpleName() + " major version 52 (Java 8)");
        }
    }

    private static void testCollideBasicAllAxes() {
        VesselSimIoBridge.resetForTest();

        // Unit cube at (1, 0, 0) -> [1,2] x [0,1] x [0,1], entity at [-1,0] x [0,1] x [0,1].
        checkBits(1.0d, VesselSimIoBridge.collideUnitCube(
            VesselSimIoBridge.AXIS_X, 1, 0, 0, -1.0, 0.0, 0.0, 0.0, 1.0, 1.0, 5.0), "+X hit unit cube");
        checkBits(0.25d, VesselSimIoBridge.collideUnitCube(
            VesselSimIoBridge.AXIS_X, 1, 0, 0, -1.0, 0.0, 0.0, 0.0, 1.0, 1.0, 0.25), "+X short of cube");
        checkBits(-5.0d, VesselSimIoBridge.collideUnitCube(
            VesselSimIoBridge.AXIS_X, 1, 0, 0, -1.0, 0.0, 0.0, 0.0, 1.0, 1.0, -5.0), "-X away from cube");
        checkBits(-1.5d, VesselSimIoBridge.collideUnitCube(
            VesselSimIoBridge.AXIS_X, 1, 0, 0, 3.5, 0.0, 0.0, 4.5, 1.0, 1.0, -4.0), "-X hit unit cube");

        // Y axis: floor at (0, 63, 0) -> [63, 64], player feet at 65.5 falling -3.0.
        checkBits(-1.5d, VesselSimIoBridge.collideUnitCube(
            VesselSimIoBridge.AXIS_Y, 0, 63, 0, 0.2, 65.5, 0.2, 0.8, 67.3, 0.8, -3.0), "-Y land on floor");
        checkBits(-0.5d, VesselSimIoBridge.collideUnitCube(
            VesselSimIoBridge.AXIS_Y, 0, 63, 0, 0.2, 65.5, 0.2, 0.8, 67.3, 0.8, -0.5), "-Y short of floor");
        // Ceiling at (0, 68, 0), player head at 67.3 jumping +2.0.
        checkBits(68.0d - 67.3d, VesselSimIoBridge.collideUnitCube(
            VesselSimIoBridge.AXIS_Y, 0, 68, 0, 0.2, 65.5, 0.2, 0.8, 67.3, 0.8, 2.0), "+Y hit ceiling");

        // Z axis: negative block coordinate (-3, -64, -10).
        checkBits(2.0d, VesselSimIoBridge.collideUnitCube(
            VesselSimIoBridge.AXIS_Z, -3, -64, -10, -2.8, -63.8, -13.0, -2.2, -63.2, -12.0, 5.0), "+Z hit neg cube");
        checkBits(-2.0d, VesselSimIoBridge.collideUnitCube(
            VesselSimIoBridge.AXIS_Z, -3, -64, -10, -2.8, -63.8, -7.0, -2.2, -63.2, -6.0, -5.0), "-Z hit neg cube");

        // Sub-block slab [0, 0, 0] -> [1, 0.5, 1].
        checkBits(-0.25d, VesselSimIoBridge.collideCubeAxis(
            VesselSimIoBridge.AXIS_Y, 0.0, 0.0, 0.0, 1.0, 0.5, 1.0,
            0.2, 0.75, 0.2, 0.8, 1.75, 0.8, -1.0), "-Y hit lower slab");

        // Extreme int coordinate Integer.MAX_VALUE must not overflow bx + 1.
        double farMin = (double) Integer.MAX_VALUE - 5.0d;
        double farMax = (double) Integer.MAX_VALUE - 4.0d;
        checkBits(4.0d, VesselSimIoBridge.collideUnitCube(
            VesselSimIoBridge.AXIS_X, Integer.MAX_VALUE, 0, 0,
            farMin, 0.0, 0.0, farMax, 1.0, 1.0, 10.0), "+X Integer.MAX_VALUE no overflow");

        // Orthogonal miss early-out.
        long beforeEarly = VesselSimIoBridge.stats().cubeEarlyOuts();
        checkBits(5.0d, VesselSimIoBridge.collideUnitCube(
            VesselSimIoBridge.AXIS_X, 1, 0, 0, -1.0, 1.0, 0.0, 0.0, 2.0, 1.0, 5.0), "+X orthogonal Y touch miss");
        checkBits(5.0d, VesselSimIoBridge.collideUnitCube(
            VesselSimIoBridge.AXIS_X, 1, 0, 0, -1.0, 0.0, -1.0, 0.0, 1.0, 0.0, 5.0), "+X orthogonal Z touch miss");
        checkEq(beforeEarly + 2L, VesselSimIoBridge.stats().cubeEarlyOuts(), "orthogonal misses count as early-outs");

        // Invalid axis rejection.
        checkThrows(IllegalArgumentException.class, "axis -1", () ->
            VesselSimIoBridge.collideUnitCube(-1, 0, 0, 0, 0, 0, 0, 1, 1, 1, 1.0));
        checkThrows(IllegalArgumentException.class, "axis 3", () ->
            VesselSimIoBridge.collideUnitCube(3, 0, 0, 0, 0, 0, 0, 1, 1, 1, 1.0));

        // axisOrdinal helper.
        checkEq(0, VesselSimIoBridge.axisOrdinal(FakeAxis.AX), "axisOrdinal X");
        checkEq(1, VesselSimIoBridge.axisOrdinal(FakeAxis.AY), "axisOrdinal Y");
        checkEq(2, VesselSimIoBridge.axisOrdinal(FakeAxis.AZ), "axisOrdinal Z");
        checkEq(-1, VesselSimIoBridge.axisOrdinal(null), "axisOrdinal null");
        checkEq(-1, VesselSimIoBridge.axisOrdinal("X"), "axisOrdinal non-enum");
    }

    private static void testCollideEpsilonGrazingAndPenetration() {
        double eps = VesselSimIoBridge.EPSILON;

        // Exact flush contact on movement axis.
        checkBits(0.0d, VesselSimIoBridge.collideUnitCube(
            VesselSimIoBridge.AXIS_X, 1, 0, 0, 0.0, 0.0, 0.0, 1.0, 1.0, 1.0, 1.0), "+X flush contact");
        checkBits(0.0d, VesselSimIoBridge.collideUnitCube(
            VesselSimIoBridge.AXIS_X, 0, 0, 0, 1.0, 0.0, 0.0, 2.0, 1.0, 1.0, -1.0), "-X flush contact");

        // Sub-epsilon grazing penetration matches vanilla VoxelShape.collideX pushback.
        double grazePos = 1.0d + 0.5e-7d;
        checkBits(1.0d - grazePos, VesselSimIoBridge.collideUnitCube(
            VesselSimIoBridge.AXIS_X, 1, 0, 0, 0.0, 0.0, 0.0, grazePos, 1.0, 1.0, 1.0), "+X 0.5e-7 graze pushback");
        double grazeNeg = 1.0d - 0.5e-7d;
        checkBits(1.0d - grazeNeg, VesselSimIoBridge.collideUnitCube(
            VesselSimIoBridge.AXIS_X, 0, 0, 0, grazeNeg, 0.0, 0.0, 2.0, 1.0, 1.0, -1.0), "-X 0.5e-7 graze pushback");

        // At and past EPSILON penetration -> matches vanilla reference bit-for-bit.
        double[] deltas = new double[] {
            -eps * 2.0d, -eps, -Math.nextUp(eps), -Math.nextDown(eps), -0.5e-7d, 0.0d,
            0.5e-7d, Math.nextDown(eps), eps, Math.nextUp(eps), eps * 2.0d, 0.5d
        };
        for (int i = 0; i < deltas.length; i++) {
            double d = deltas[i];
            double eMax = d;
            double gotPos = VesselSimIoBridge.collideUnitCube(
                VesselSimIoBridge.AXIS_X, 0, 0, 0, -1.0, 0.0, 0.0, eMax, 1.0, 1.0, 1.0);
            double refPos = vanillaRefCollide(
                0, 0, 0, 0, 1, 1, 1, -1.0, 0.0, 0.0, eMax, 1.0, 1.0, 1.0);
            checkBits(refPos, gotPos, "+X graze delta=" + d);

            double eMin = 1.0d - d;
            double gotNeg = VesselSimIoBridge.collideUnitCube(
                VesselSimIoBridge.AXIS_X, 0, 0, 0, eMin, 0.0, 0.0, 2.0, 1.0, 1.0, -1.0);
            double refNeg = vanillaRefCollide(
                0, 0, 0, 0, 1, 1, 1, eMin, 0.0, 0.0, 2.0, 1.0, 1.0, -1.0);
            checkBits(refNeg, gotNeg, "-X graze delta=" + d);

            // Orthogonal Y boundary.
            double gotOyMin = VesselSimIoBridge.collideUnitCube(
                VesselSimIoBridge.AXIS_X, 1, 0, 0, -1.0, -1.0, 0.0, 0.0, d, 1.0, 5.0);
            double refOyMin = vanillaRefCollide(
                0, 1, 0, 0, 2, 1, 1, -1.0, -1.0, 0.0, 0.0, d, 1.0, 5.0);
            checkBits(refOyMin, gotOyMin, "ortho Y max delta=" + d);

            double gotOyMax = VesselSimIoBridge.collideUnitCube(
                VesselSimIoBridge.AXIS_X, 1, 0, 0, -1.0, 1.0d - d, 0.0, 0.0, 2.0, 1.0, 5.0);
            double refOyMax = vanillaRefCollide(
                0, 1, 0, 0, 2, 1, 1, -1.0, 1.0d - d, 0.0, 0.0, 2.0, 1.0, 5.0);
            checkBits(refOyMax, gotOyMax, "ortho Y min delta=" + d);
        }

        // Deeply penetrating entity passes through unchanged (exact vanilla behavior).
        checkBits(2.0d, VesselSimIoBridge.collideUnitCube(
            VesselSimIoBridge.AXIS_X, 0, 0, 0, 0.25, 0.0, 0.0, 0.75, 1.0, 1.0, 2.0), "deep inside +X");
        checkBits(-2.0d, VesselSimIoBridge.collideUnitCube(
            VesselSimIoBridge.AXIS_Y, 0, 0, 0, 0.0, 0.25, 0.0, 1.0, 0.75, 1.0, -2.0), "deep inside -Y");
        checkBits(2.0d, VesselSimIoBridge.collideUnitCube(
            VesselSimIoBridge.AXIS_Z, 0, 0, 0, 0.0, 0.0, -0.5, 1.0, 1.0, 0.5, 2.0), "half-penetrating +Z");
    }

    private static void testCollideZeroNaNAndDegenerate() {
        double eps = VesselSimIoBridge.EPSILON;

        // Zero and sub-epsilon maxDist -> exact +0.0d.
        checkBits(0.0d, VesselSimIoBridge.collideUnitCube(0, 5, 0, 0, 0, 0, 0, 1, 1, 1, 0.0d), "+0.0 maxDist");
        checkBits(0.0d, VesselSimIoBridge.collideUnitCube(0, 5, 0, 0, 0, 0, 0, 1, 1, 1, -0.0d), "-0.0 maxDist -> +0.0");
        checkBits(0.0d, VesselSimIoBridge.collideUnitCube(0, 5, 0, 0, 0, 0, 0, 1, 1, 1, Math.nextDown(eps)), "+nextDown(eps) -> +0.0");
        checkBits(0.0d, VesselSimIoBridge.collideUnitCube(0, 5, 0, 0, 0, 0, 0, 1, 1, 1, -Math.nextDown(eps)), "-nextDown(eps) -> +0.0");
        checkBits(eps, VesselSimIoBridge.collideUnitCube(0, 5, 0, 0, 0, 0, 0, 1, 1, 1, eps), "+eps preserved");
        checkBits(-eps, VesselSimIoBridge.collideUnitCube(0, 5, 0, 0, 0, 0, 0, 1, 1, 1, -eps), "-eps preserved");

        // NaN maxDist -> 0.0d fail-safe.
        checkBits(0.0d, VesselSimIoBridge.collideUnitCube(0, 1, 0, 0, 0, 0, 0, 0.5, 1, 1, Double.NaN), "NaN maxDist -> 0.0");

        // NaN in every single static box or entity coordinate -> finite maxDist returned unchanged.
        for (int idx = 0; idx < 12; idx++) {
            double[] c = new double[] { 1, 0, 0, 2, 1, 1, -1, 0, 0, 0, 1, 1 };
            c[idx] = Double.NaN;
            double res = VesselSimIoBridge.collideCubeAxis(
                0, c[0], c[1], c[2], c[3], c[4], c[5],
                c[6], c[7], c[8], c[9], c[10], c[11], 3.5d);
            checkBits(3.5d, res, "NaN coord index=" + idx + " fail-safe");
        }

        // Empty / inverted static box returns maxDist unchanged.
        checkBits(3.0d, VesselSimIoBridge.collideCubeAxis(
            0, 1, 0, 0, 1, 1, 1, -1, 0, 0, 0, 1, 1, 3.0d), "zero-width static X");
        checkBits(3.0d, VesselSimIoBridge.collideCubeAxis(
            0, 2, 0, 0, 1, 1, 1, -1, 0, 0, 0, 1, 1, 3.0d), "inverted static X");
        // Inverted entity box returns maxDist unchanged.
        checkBits(3.0d, VesselSimIoBridge.collideCubeAxis(
            0, 1, 0, 0, 2, 1, 1, 0, 0, 0, -1, 1, 1, 3.0d), "inverted entity X");
        // Zero-width entity (point) strictly inside orthogonal span still collides.
        checkBits(1.0d, VesselSimIoBridge.collideUnitCube(
            0, 1, 0, 0, 0.0, 0.5, 0.5, 0.0, 0.5, 0.5, 3.0d), "point entity hits unit cube");

        // Infinite maxDist clamps to face distance or remains infinite when unblocked.
        checkBits(1.0d, VesselSimIoBridge.collideUnitCube(
            0, 1, 0, 0, -1, 0, 0, 0, 1, 1, Double.POSITIVE_INFINITY), "+Inf clamped to face");
        checkBits(Double.NEGATIVE_INFINITY, VesselSimIoBridge.collideUnitCube(
            0, 1, 0, 0, -1, 0, 0, 0, 1, 1, Double.NEGATIVE_INFINITY), "-Inf unblocked");
    }

    private static void testCollideDifferentialAgainstVanillaReference() {
        Random rng = new Random(0x5EED_C011L);
        int mismatches = 0;
        for (int i = 0; i < 20_000; i++) {
            int axis = rng.nextInt(3);
            double scale = (i % 5 == 0) ? 1.0e7d : ((i % 5 == 1) ? 1.0e-6d : 16.0d);
            double bx0 = (rng.nextDouble() - 0.5d) * scale;
            double by0 = (rng.nextDouble() - 0.5d) * scale;
            double bz0 = (rng.nextDouble() - 0.5d) * scale;
            double bx1 = bx0 + 0.05d + rng.nextDouble() * 2.0d;
            double by1 = by0 + 0.05d + rng.nextDouble() * 2.0d;
            double bz1 = bz0 + 0.05d + rng.nextDouble() * 2.0d;

            double ex0 = bx0 + (rng.nextDouble() - 0.5d) * 3.0d;
            double ey0 = by0 + (rng.nextDouble() - 0.5d) * 3.0d;
            double ez0 = bz0 + (rng.nextDouble() - 0.5d) * 3.0d;
            if ((i & 7) == 0) {
                // Force near-epsilon boundary snapping.
                int jitter = rng.nextInt(7) - 3;
                ex0 = (rng.nextBoolean() ? bx0 : bx1) + jitter * 0.5e-7d;
                ey0 = (rng.nextBoolean() ? by0 : by1) + jitter * 0.5e-7d;
                ez0 = (rng.nextBoolean() ? bz0 : bz1) + jitter * 0.5e-7d;
            }
            double ex1 = ex0 + rng.nextDouble() * 2.0d;
            double ey1 = ey0 + rng.nextDouble() * 2.0d;
            double ez1 = ez0 + rng.nextDouble() * 2.0d;
            double maxDist = ((i & 15) == 0)
                ? (rng.nextDouble() - 0.5d) * 4.0e-7d
                : (rng.nextDouble() - 0.5d) * 8.0d;

            double actual = VesselSimIoBridge.collideCubeAxis(
                axis, bx0, by0, bz0, bx1, by1, bz1,
                ex0, ey0, ez0, ex1, ey1, ez1, maxDist);
            double expected = vanillaRefCollide(
                axis, bx0, by0, bz0, bx1, by1, bz1,
                ex0, ey0, ez0, ex1, ey1, ez1, maxDist);
            if (Double.doubleToLongBits(actual) != Double.doubleToLongBits(expected)) {
                mismatches++;
                if (mismatches <= 5) {
                    System.err.println("FAIL diff i=" + i + " axis=" + axis
                        + " expected=" + expected + " actual=" + actual);
                }
            }
        }
        checkEq(0, mismatches, "20,000 differential cases match vanilla VoxelShape.collideX bit-for-bit");
    }

    /** Direct transcription of vanilla {@code VoxelShape.collideX} + {@code Mth.binarySearch}. */
    private static double vanillaRefCollide(
        int axis,
        double sMinX, double sMinY, double sMinZ,
        double sMaxX, double sMaxY, double sMaxZ,
        double eMinX, double eMinY, double eMinZ,
        double eMaxX, double eMaxY, double eMaxZ,
        double maxDist
    ) {
        if (Math.abs(maxDist) < 1.0E-7d) {
            return 0.0d;
        }
        double[][] s = new double[][] { { sMinX, sMaxX }, { sMinY, sMaxY }, { sMinZ, sMaxZ } };
        double[][] e = new double[][] { { eMinX, eMaxX }, { eMinY, eMaxY }, { eMinZ, eMaxZ } };
        int a1 = axis;
        int a2 = (axis + 1) % 3;
        int a3 = (axis + 2) % 3;
        double d0 = e[a1][1];
        double d1 = e[a1][0];
        int i = vanillaFindIndex(s[a1], d1 + 1.0E-7d);
        int j = vanillaFindIndex(s[a1], d0 - 1.0E-7d);
        int k = Math.max(0, vanillaFindIndex(s[a2], e[a2][0] + 1.0E-7d));
        int l = Math.min(1, vanillaFindIndex(s[a2], e[a2][1] - 1.0E-7d) + 1);
        int i1 = Math.max(0, vanillaFindIndex(s[a3], e[a3][0] + 1.0E-7d));
        int j1 = Math.min(1, vanillaFindIndex(s[a3], e[a3][1] - 1.0E-7d) + 1);
        if (maxDist > 0.0d) {
            for (int l1 = j + 1; l1 < 1; ++l1) {
                for (int i2 = k; i2 < l; ++i2) {
                    for (int j2 = i1; j2 < j1; ++j2) {
                        double d2 = s[a1][l1] - d0;
                        if (d2 >= -1.0E-7d) {
                            maxDist = Math.min(maxDist, d2);
                        }
                        return maxDist;
                    }
                }
            }
        } else if (maxDist < 0.0d) {
            for (int k2 = i - 1; k2 >= 0; --k2) {
                for (int l2 = k; l2 < l; ++l2) {
                    for (int i3 = i1; i3 < j1; ++i3) {
                        double d3 = s[a1][k2 + 1] - d1;
                        if (d3 <= 1.0E-7d) {
                            maxDist = Math.max(maxDist, d3);
                        }
                        return maxDist;
                    }
                }
            }
        }
        return maxDist;
    }

    private static int vanillaFindIndex(final double[] coords, final double value) {
        return vanillaBinarySearch(0, coords.length, new IntPredicate() {
            @Override
            public boolean test(int idx) {
                return value < coords[idx];
            }
        }) - 1;
    }

    private static int vanillaBinarySearch(int min, int max, IntPredicate predicate) {
        int i = max - min;
        while (i > 0) {
            int j = i / 2;
            int k = min + j;
            if (predicate.test(k)) {
                i = j;
            } else {
                min = k + 1;
                i -= j + 1;
            }
        }
        return min;
    }

    private static void testChunkCodecSyncTypesAndSectors() throws Exception {
        VesselSimIoBridge.resetForTest();

        check(ChunkCodecBridge.toPoolCompression(1) == Compression.GZIP, "type 1 -> GZIP");
        check(ChunkCodecBridge.toPoolCompression(2) == Compression.ZLIB, "type 2 -> ZLIB");
        check(ChunkCodecBridge.toPoolCompression(3) == Compression.NONE, "type 3 -> NONE");

        byte[] empty = new byte[0];
        byte[] sample = new byte[128 * 1024 + 37];
        Random rng = new Random(42L);
        for (int i = 0; i < sample.length; i++) {
            sample[i] = (i & 3) == 0 ? (byte) rng.nextInt(256) : (byte) (i / 17);
        }

        // Round-trip all 3 compression types on empty + 128 KiB payload.
        int[] types = new int[] {
            VesselSimIoBridge.COMPRESSION_GZIP,
            VesselSimIoBridge.COMPRESSION_ZLIB,
            VesselSimIoBridge.COMPRESSION_UNCOMPRESSED
        };
        for (int t = 0; t < types.length; t++) {
            int type = types[t];
            byte[] encEmpty = ChunkCodecBridge.encodeChunk(type, empty, 0, 0, Deflater.DEFAULT_COMPRESSION);
            byte[] decEmpty = ChunkCodecBridge.decodeChunk((byte) type, encEmpty);
            check(Arrays.equals(empty, decEmpty), "empty round-trip type=" + type);

            byte[] sector = ChunkCodecBridge.encodeSector(type, sample);
            checkEq(type, sector[0] & 0xFF, "sector header byte type=" + type);
            byte[] dec = ChunkCodecBridge.decodeSector(sector);
            check(Arrays.equals(sample, dec), "sample sector round-trip type=" + type);
        }

        // Uncompressed returns a defensive copy.
        byte[] raw = new byte[] { 1, 2, 3, 4 };
        byte[] decRaw = ChunkCodecBridge.decodeChunk(3, raw);
        raw[0] = 99;
        checkEq(1, decRaw[0], "uncompressed decode returns defensive copy");

        // Slice decoding with padding.
        byte[] z = ChunkCodecBridge.encodeChunkZlib(sample);
        byte[] padded = new byte[z.length + 10];
        System.arraycopy(z, 0, padded, 4, z.length);
        check(Arrays.equals(sample, ChunkCodecBridge.decodeChunk(2, padded, 4, z.length)), "zlib slice decode");

        SimIoStats stats = VesselSimIoBridge.stats();
        // 3*(empty + sample) = 6 encodes + 1 encodeChunkZlib = 7.
        // 3*(empty + sample) = 6 decodes + 1 raw + 1 slice = 8.
        checkEq(7L, stats.chunksEncoded(), "chunksEncoded exact");
        checkEq(8L, stats.chunksDecoded(), "chunksDecoded exact");
    }

    private static void testChunkCodecBombsAndLimits() throws Exception {
        VesselSimIoBridge.resetForTest();
        int cap = VesselSimIoBridge.MAX_CHUNK_BYTES;
        checkEq(4 * 1024 * 1024, cap, "MAX_CHUNK_BYTES == 4 MiB");

        // Unknown compression types rejected with IllegalArgumentException.
        int[] badTypes = new int[] { -1, 0, 4, 5, 127, 128, 129, 255, 257 };
        for (int i = 0; i < badTypes.length; i++) {
            final int bt = badTypes[i];
            checkThrows(IllegalArgumentException.class, "toPoolCompression(" + bt + ")", () ->
                ChunkCodecBridge.toPoolCompression(bt));
            checkThrows(IllegalArgumentException.class, "decodeChunk(" + bt + ")", () ->
                ChunkCodecBridge.decodeChunk(bt, new byte[] { 1, 2 }));
            checkThrows(IllegalArgumentException.class, "encodeChunk(" + bt + ")", () ->
                ChunkCodecBridge.encodeChunk(bt, new byte[] { 1 }, 0, 1, Deflater.DEFAULT_COMPRESSION));
        }
        checkThrows(IllegalArgumentException.class, "decodeSector empty", () ->
            ChunkCodecBridge.decodeSector(new byte[0]));
        checkThrows(IllegalArgumentException.class, "decodeSector type 4", () ->
            ChunkCodecBridge.decodeSector(new byte[] { 4, 0, 1, 2 }));
        checkThrows(IllegalArgumentException.class, "decodeSector type 0x81 external", () ->
            ChunkCodecBridge.decodeSector(new byte[] { (byte) 0x81, 0 }));

        // Exact 4 MiB boundary passes.
        byte[] exactZeros = new byte[cap];
        byte[] exactZlib = ChunkCodecBridge.encodeChunkZlib(exactZeros);
        byte[] exactGzip = ChunkCodecBridge.encodeChunkGzip(exactZeros);
        checkEq(cap, ChunkCodecBridge.decodeChunk(2, exactZlib).length, "exact 4 MiB zlib succeeds");
        checkEq(cap, ChunkCodecBridge.decodeChunk(1, exactGzip).length, "exact 4 MiB gzip succeeds");
        checkEq(cap, ChunkCodecBridge.decodeChunk(3, exactZeros).length, "exact 4 MiB raw succeeds");

        long decodedBeforeBombs = VesselSimIoBridge.stats().chunksDecoded();
        long encodedBeforeBombs = VesselSimIoBridge.stats().chunksEncoded();

        // 4 MiB + 1 bombs rejected with DataFormatException for all 3 types.
        final byte[] bombRaw = new byte[cap + 1];
        final byte[] bombZlib = VesselChunkIoPool.compressChunkZlib(bombRaw);
        ByteArrayOutputStream gzOut = new ByteArrayOutputStream();
        try (GZIPOutputStream gz = new GZIPOutputStream(gzOut)) {
            gz.write(bombRaw);
        }
        final byte[] bombGzip = gzOut.toByteArray();

        checkThrows(DataFormatException.class, "gzip > 4 MiB bomb", () ->
            ChunkCodecBridge.decodeChunk(1, bombGzip));
        checkThrows(DataFormatException.class, "zlib > 4 MiB bomb", () ->
            ChunkCodecBridge.decodeChunk(2, bombZlib));
        checkThrows(DataFormatException.class, "raw > 4 MiB bomb", () ->
            ChunkCodecBridge.decodeChunk(3, bombRaw));

        // Oversized encode rejected with IllegalArgumentException.
        checkThrows(IllegalArgumentException.class, "encode zlib > 4 MiB", () ->
            ChunkCodecBridge.encodeChunkZlib(bombRaw));
        checkThrows(IllegalArgumentException.class, "encode gzip > 4 MiB", () ->
            ChunkCodecBridge.encodeChunkGzip(bombRaw));
        checkThrows(IllegalArgumentException.class, "encode raw > 4 MiB", () ->
            ChunkCodecBridge.encodeChunk(3, bombRaw, 0, bombRaw.length, Deflater.DEFAULT_COMPRESSION));

        // Explicit maxOutputBytes > 4 MiB or < 0 rejected.
        checkThrows(IllegalArgumentException.class, "maxOutputBytes > 4 MiB", () ->
            ChunkCodecBridge.decodeChunk(2, exactZlib, 0, exactZlib.length, cap + 1));
        checkThrows(IllegalArgumentException.class, "maxOutputBytes < 0", () ->
            ChunkCodecBridge.decodeChunk(2, exactZlib, 0, exactZlib.length, -1));

        checkEq(decodedBeforeBombs, VesselSimIoBridge.stats().chunksDecoded(), "failed decodes do not increment chunksDecoded");
        checkEq(encodedBeforeBombs, VesselSimIoBridge.stats().chunksEncoded(), "failed encodes do not increment chunksEncoded");
    }

    private static void testChunkCodecAsyncPoolAndLifecycle() throws Exception {
        VesselSimIoBridge.resetForTest();

        // Lazy bridge does not instantiate a pool until first async submission.
        ChunkCodecBridge lazy = new ChunkCodecBridge();
        check(lazy.pool() == null, "lazy bridge starts with null pool");
        final byte[] payload = "vessel-anvil-chunk-data".getBytes(StandardCharsets.UTF_8);
        final byte[] zPayload = ChunkCodecBridge.encodeChunkZlib(payload);
        final byte[] gPayload = ChunkCodecBridge.encodeChunkGzip(payload);
        try {
            byte[] gotZ = lazy.submitReadAndDecode(0, 1, 2, 2, () -> zPayload).get(5L, TimeUnit.SECONDS);
            check(Arrays.equals(payload, gotZ), "async zlib decode");
            check(lazy.pool() != null, "lazy bridge materialized pool on submit");

            byte[] gotG = lazy.submitReadAndDecode(0, 1, 3, 1, () -> gPayload).get(5L, TimeUnit.SECONDS);
            check(Arrays.equals(payload, gotG), "async gzip decode");

            byte[] gotRaw = lazy.submitReadAndDecode(0, 1, 4, 3, () -> payload).get(5L, TimeUnit.SECONDS);
            check(Arrays.equals(payload, gotRaw), "async raw decode");

            long decodedBeforeNull = VesselSimIoBridge.stats().chunksDecoded();
            byte[] gotNull = lazy.submitReadAndDecode(0, 1, 5, 2, () -> null).get(5L, TimeUnit.SECONDS);
            check(gotNull == null, "async null chunk returns null");
            checkEq(decodedBeforeNull, VesselSimIoBridge.stats().chunksDecoded(), "null chunk does not increment chunksDecoded");

            // Unknown type throws synchronously before pool submission.
            checkThrows(IllegalArgumentException.class, "async type 4", () ->
                lazy.submitReadAndDecode(0, 1, 6, 4, () -> payload));

            // Sector async decode: valid + invalid type 4.
            final byte[] sector = ChunkCodecBridge.encodeSector(2, payload);
            byte[] gotSec = lazy.submitReadAndDecodeSector(0, 2, 0, VesselChunkIoPool.PRIORITY_HIGH, () -> sector)
                .get(5L, TimeUnit.SECONDS);
            check(Arrays.equals(payload, gotSec), "async sector decode");

            checkFutureCause(IllegalArgumentException.class, "async sector type 4",
                lazy.submitReadAndDecodeSector(0, 2, 1, VesselChunkIoPool.PRIORITY_NORMAL, () -> new byte[] { 4, 9 }));

            // Async zip bomb fails with DataFormatException and does not increment chunksDecoded.
            long beforeBomb = VesselSimIoBridge.stats().chunksDecoded();
            final byte[] bomb = VesselChunkIoPool.compressChunkZlib(new byte[VesselSimIoBridge.MAX_CHUNK_BYTES + 1]);
            checkFutureCause(DataFormatException.class, "async zlib bomb",
                lazy.submitReadAndDecode(0, 2, 2, 2, () -> bomb));
            checkEq(beforeBomb, VesselSimIoBridge.stats().chunksDecoded(), "async bomb does not increment chunksDecoded");
        } finally {
            lazy.close();
        }
        check(lazy.isClosed(), "lazy bridge closed");
        check(lazy.pool().isTerminated(), "lazy owned pool terminated on close");
        checkFutureCause(RejectedExecutionException.class, "closed bridge rejects submit",
            lazy.submitReadAndDecode(0, 0, 0, 2, () -> zPayload));

        // External pool is NOT shut down when wrapper closes; coalesced decode counts once.
        VesselChunkIoPool external = new VesselChunkIoPool(1, "vessel-simio-ext-");
        try {
            ChunkCodecBridge wrapper = new ChunkCodecBridge(external);
            final CountDownLatch entered = new CountDownLatch(1);
            final CountDownLatch release = new CountDownLatch(1);
            final AtomicInteger loaderRuns = new AtomicInteger();
            Callable<byte[]> loader = new Callable<byte[]>() {
                @Override
                public byte[] call() throws Exception {
                    loaderRuns.incrementAndGet();
                    entered.countDown();
                    release.await(5L, TimeUnit.SECONDS);
                    return zPayload;
                }
            };
            long beforeCoalesce = VesselSimIoBridge.stats().chunksDecoded();
            CompletableFuture<byte[]> f1 = wrapper.submitReadAndDecode(0, 9, 9, 2, loader);
            check(entered.await(5L, TimeUnit.SECONDS), "first task started");
            CompletableFuture<byte[]> f2 = wrapper.submitReadAndDecode(0, 9, 9, 2, loader);
            release.countDown();
            check(Arrays.equals(payload, f1.get(5L, TimeUnit.SECONDS)), "coalesced f1");
            check(Arrays.equals(payload, f2.get(5L, TimeUnit.SECONDS)), "coalesced f2");
            checkEq(1, loaderRuns.get(), "coalesced loader ran once");
            checkEq(beforeCoalesce + 1L, VesselSimIoBridge.stats().chunksDecoded(), "coalesced decode counted once");

            wrapper.close();
            check(!external.isShutdown(), "closing non-owning wrapper preserves external pool");
        } finally {
            check(external.shutdown(5_000L), "external pool shutdown");
        }
    }

    private static void testPoiLookupAdapterStoreAndReflection() throws Exception {
        VesselSimIoBridge.resetForTest();
        check(VesselSimIoBridge.poiStore() == null, "default poiStore null");
        checkEq(
            VesselSimIoBridge.NO_POI,
            VesselSimIoBridge.findNearestPoiPacked(0, 10, 64, -5, 32, 3, true),
            "unset poiStore returns NO_POI"
        );

        final AtomicInteger storeCalls = new AtomicInteger();
        final long expectedPacked = WorldEventGate.packBlockPos(14, 65, -2);
        VesselSimIoBridge.setPoiStore(new PoiStore() {
            @Override
            public long findNearestPacked(
                int dim, int x, int y, int z, int radius, int typeId, boolean requireFreeTicket
            ) {
                storeCalls.incrementAndGet();
                if (dim == 0 && typeId == 3 && requireFreeTicket && radius >= 16) {
                    return expectedPacked;
                }
                return VesselSimIoBridge.NO_POI;
            }
        });
        checkEq(
            expectedPacked,
            VesselSimIoBridge.findNearestPoiPacked(0, 10, 64, -5, 32, 3, true),
            "pluggable store hit"
        );
        checkEq(
            VesselSimIoBridge.NO_POI,
            VesselSimIoBridge.findNearestPoiPacked(-1, 10, 64, -5, 32, 3, true),
            "pluggable store dim miss"
        );
        checkEq(
            VesselSimIoBridge.NO_POI,
            VesselSimIoBridge.findNearestPoiPacked(0, 10, 64, -5, -1, 3, true),
            "negative radius returns NO_POI without calling store"
        );
        checkEq(2, storeCalls.get(), "store called exactly twice (negative radius skipped)");

        // Throwing store fails safe to NO_POI and reports via MarrowBridge.errorSink.
        MarrowBridge.ErrorSink prevSink = MarrowBridge.errorSink;
        final List<String> hookErrors = new ArrayList<String>();
        MarrowBridge.errorSink = new MarrowBridge.ErrorSink() {
            @Override
            public void onHookError(String hook, Throwable error) {
                hookErrors.add(hook);
            }
        };
        try {
            VesselSimIoBridge.setPoiStore(new PoiStore() {
                @Override
                public long findNearestPacked(
                    int dim, int x, int y, int z, int radius, int typeId, boolean requireFreeTicket
                ) {
                    throw new IllegalStateException("poi-store-boom");
                }
            });
            checkEq(
                VesselSimIoBridge.NO_POI,
                VesselSimIoBridge.findNearestPoiPacked(0, 0, 64, 0, 16, -1, false),
                "throwing store returns NO_POI"
            );
            checkEq(1, hookErrors.size(), "throwing store reported to errorSink");
            check(hookErrors.get(0).equals("VesselSimIoBridge.PoiStore.findNearestPacked"), "errorSink tag");
            checkEq(1L, VesselSimIoBridge.errorCount(), "errorCount incremented");
            check(VesselSimIoBridge.lastError() instanceof IllegalStateException, "lastError captured");

            // Reflective SymbolTable fallback (1.21.1 synthetic obfuscated MVMAP).
            SymbolTable st121 = buildModernFakeSymbolTable();
            PoiLookupAdapter adapter = new PoiLookupAdapter();
            check(
                adapter.bindSymbols(st121, VesselSimIoBridgeTest.class.getClassLoader(), MethodHandles.lookup(), null),
                "poi adapter bound against synthetic 1.21.1 MVMAP"
            );
            check(adapter.isReflectiveBound(), "isReflectiveBound true");

            FakePoiManager mgr = new FakePoiManager();
            mgr.result = new FakeBlockPos(-100, 70, 200);
            long packedRef = WorldEventGate.packBlockPos(-100, 70, 200);

            // With typePredicate == null and typeId < 0 -> uses ALWAYS_TRUE predicate.
            checkEq(
                packedRef,
                adapter.findNearestPacked(mgr, null, 0, 0, 64, 0, 48, -1, true),
                "reflective PoiManager.findClosest hit (HAS_SPACE)"
            );
            check(mgr.lastOccupancy == FakeOccupancy.SLOT_FREE, "requireFreeTicket=true -> ordinal 0");
            checkEq(48, mgr.lastRadius, "radius passed through");
            checkEq(64, mgr.lastOrigin.py, "origin BlockPos Y");

            // With typePredicate == null and typeId >= 0 -> NO_POI without calling manager.
            int callsBefore = mgr.calls.get();
            checkEq(
                VesselSimIoBridge.NO_POI,
                adapter.findNearestPacked(mgr, null, 0, 0, 64, 0, 48, 7, false),
                "numeric typeId without predicate returns NO_POI"
            );
            checkEq(callsBefore, mgr.calls.get(), "manager not called for numeric typeId without predicate");

            // With explicit predicate matching / rejecting.
            checkEq(
                packedRef,
                adapter.findNearestPacked(mgr, tok -> "villager_bed".equals(tok), 0, 0, 64, 0, 48, 7, false),
                "reflective hit with predicate (ANY)"
            );
            check(mgr.lastOccupancy == FakeOccupancy.SLOT_ANY, "requireFreeTicket=false -> ordinal 2");
            checkEq(
                VesselSimIoBridge.NO_POI,
                adapter.findNearestPacked(mgr, tok -> "bell".equals(tok), 0, 0, 64, 0, 48, 8, false),
                "reflective miss with predicate"
            );

            // Throwing reflective PoiManager fails safe to NO_POI and reports via errorSink.
            mgr.shouldThrow = true;
            int errsBefore = hookErrors.size();
            checkEq(
                VesselSimIoBridge.NO_POI,
                adapter.findNearestPacked(mgr, null, 0, 0, 64, 0, 48, -1, false),
                "throwing reflective PoiManager returns NO_POI"
            );
            checkEq(errsBefore + 1, hookErrors.size(), "throwing reflective PoiManager reported");
            mgr.shouldThrow = false;

            // Pluggable store takes precedence over reflective fallback.
            adapter.setStore((d, x, y, z, r, t, f) -> expectedPacked);
            int callsBeforeStore = mgr.calls.get();
            checkEq(
                expectedPacked,
                adapter.findNearestPacked(mgr, tok -> "bell".equals(tok), 0, 0, 64, 0, 48, 8, false),
                "store takes precedence over reflective fallback"
            );
            checkEq(callsBeforeStore, mgr.calls.get(), "reflective fallback skipped when store set");

            // 1.7.10 has no PoiManager -> bindSymbols returns false cleanly.
            SymbolTable st17 = buildLegacy17FakeSymbolTable();
            PoiLookupAdapter adapter17 = new PoiLookupAdapter();
            check(
                !adapter17.bindSymbols(st17, VesselSimIoBridgeTest.class.getClassLoader(), MethodHandles.lookup(), null),
                "1.7.10 poi adapter unbound cleanly"
            );
        } finally {
            MarrowBridge.errorSink = prevSink;
        }
        check(VesselSimIoBridge.stats().poiLookups() >= 9L, "poiLookups incremented");
    }

    private static void testChunkTickSkipperCacheAndPatchHooks() {
        VesselSimIoBridge.resetForTest();
        VesselPatchHooks.resetForTest();
        VesselPatchHooks.setEnabled(true);
        VesselPatchHooks.setFeatureMask(VesselPatchHooks.MASK_ALL);

        ChunkTickSkipper skipper = new ChunkTickSkipper();
        // Unknown section fails open (true).
        check(skipper.shouldRandomTickSection(0, 1, 4, 2), "unknown section fails open");
        checkEq(ChunkTickSkipper.UNKNOWN_COUNT, skipper.getCachedTickableCount(0, 1, 4, 2), "unknown cached count -1");
        checkEq(0L, VesselSimIoBridge.stats().tickSectionsSkipped(), "unknown not counted as skipped");
        checkEq(0L, VesselPatchHooks.snapshot().randomTickSkips(), "unknown not delegated to patch hooks");

        // Empty section skipped through VesselPatchHooks.
        skipper.recordSectionTickableCount(0, 1, 4, 2, 0);
        check(!skipper.shouldRandomTickSection(0, 1, 4, 2), "empty section skipped");
        checkEq(1L, VesselSimIoBridge.stats().tickSectionsSkipped(), "simio tickSectionsSkipped=1");
        checkEq(1L, VesselPatchHooks.snapshot().randomTickSkips(), "patchHooks randomTickSkips=1");

        // Non-empty section ticks.
        skipper.recordSectionTickableCount(0, 1, 4, 2, 12);
        checkEq(12, skipper.getCachedTickableCount(0, 1, 4, 2), "updated count 12");
        check(skipper.shouldRandomTickSection(0, 1, 4, 2), "non-empty section ticks");
        checkEq(1L, VesselSimIoBridge.stats().tickSectionsSkipped(), "non-empty does not increment skip");

        // Negative count invalidates (never treated as empty 0).
        skipper.recordSectionTickableCount(0, 1, 4, 2, -5);
        checkEq(ChunkTickSkipper.UNKNOWN_COUNT, skipper.getCachedTickableCount(0, 1, 4, 2), "negative invalidates slot");
        check(skipper.shouldRandomTickSection(0, 1, 4, 2), "invalidated slot fails open");

        // Respects VesselPatchHooks.ENABLED and MASK_RANDOM_TICK.
        skipper.recordSectionRandomTicking(0, 1, 4, 2, false);
        VesselPatchHooks.disableFeature(VesselPatchHooks.MASK_RANDOM_TICK);
        check(skipper.shouldRandomTickSection(0, 1, 4, 2), "mask cleared fails open");
        VesselPatchHooks.enableFeature(VesselPatchHooks.MASK_RANDOM_TICK);
        VesselPatchHooks.setEnabled(false);
        check(skipper.shouldRandomTickSection(0, 1, 4, 2), "hooks disabled fails open");
        VesselPatchHooks.setEnabled(true);
        check(!skipper.shouldRandomTickSection(0, 1, 4, 2), "re-enabled skips again");
        checkEq(2L, VesselSimIoBridge.stats().tickSectionsSkipped(), "simio tickSectionsSkipped=2");
        checkEq(2L, VesselPatchHooks.snapshot().randomTickSkips(), "patchHooks randomTickSkips=2");

        // Zero cross-dimension or extreme-coordinate aliasing (even with identical lower bits).
        skipper.recordSectionTickableCount(0, 1, 2, 3, 0);
        skipper.recordSectionTickableCount(65_536, 1, 2, 3, 5);
        skipper.recordSectionTickableCount(0, 1 + (1 << 22), 2, 3, 9);
        checkEq(0, skipper.getCachedTickableCount(0, 1, 2, 3), "dim 0 exact");
        checkEq(5, skipper.getCachedTickableCount(65_536, 1, 2, 3), "dim 65536 distinct");
        checkEq(9, skipper.getCachedTickableCount(0, 1 + (1 << 22), 2, 3), "sx+2^22 distinct");

        // 4-way set-associative eviction on tiny (1 stripe, 1 set) cache.
        ChunkTickSkipper tiny = new ChunkTickSkipper(1, 1);
        checkEq(4, tiny.capacity(), "tiny capacity 4");
        for (int i = 0; i < 4; i++) {
            tiny.recordSectionTickableCount(0, 0, i, 0, 0);
        }
        checkEq(4, tiny.cachedSectionCount(), "tiny full 4");
        tiny.recordSectionTickableCount(0, 0, 4, 0, 7);
        checkEq(4, tiny.cachedSectionCount(), "tiny stays 4 after eviction");
        checkEq(ChunkTickSkipper.UNKNOWN_COUNT, tiny.getCachedTickableCount(0, 0, 0, 0), "oldest slot evicted");
        checkEq(7, tiny.getCachedTickableCount(0, 0, 4, 0), "new slot stored");

        // Invalid constructor args.
        checkThrows(IllegalArgumentException.class, "stripeCount=3", () -> new ChunkTickSkipper(3, 1));
        checkThrows(IllegalArgumentException.class, "setsPerStripe=0", () -> new ChunkTickSkipper(1, 0));

        // onSectionDirty, onChunkUnload, onWorldUnload.
        skipper.clear();
        checkEq(0, skipper.cachedSectionCount(), "clear empties cache");
        skipper.recordSectionTickableCount(0, 2, 0, 5, 0);
        skipper.recordSectionTickableCount(0, 2, 1, 5, 0);
        skipper.recordSectionTickableCount(0, 2, 2, 6, 0);
        skipper.recordSectionTickableCount(-1, 2, 0, 5, 0);
        check(skipper.onSectionDirty(0, 2, 0, 5), "onSectionDirty removes target");
        check(!skipper.onSectionDirty(0, 2, 0, 5), "onSectionDirty second call false");
        checkEq(1, skipper.onChunkUnload(0, 2, 5), "onChunkUnload removes remaining section in column");
        checkEq(1, skipper.onWorldUnload(0), "onWorldUnload removes rest of dim 0");
        checkEq(1, skipper.cachedSectionCount(), "dim -1 preserved");
        checkEq(1, skipper.onWorldUnload(-1), "onWorldUnload removes dim -1");
        checkEq(0, skipper.cachedSectionCount(), "cache empty");
    }

    private static void testChunkTickSkipperReflection121And17() {
        VesselSimIoBridge.resetForTest();
        VesselPatchHooks.resetForTest();
        VesselPatchHooks.setEnabled(true);
        VesselPatchHooks.setFeatureMask(VesselPatchHooks.MASK_ALL);

        // 1.21.1 LevelChunkSection.isRandomlyTicking() + private short fields.
        SymbolTable st121 = buildModernFakeSymbolTable();
        ChunkTickSkipper s121 = new ChunkTickSkipper();
        check(
            s121.bindSymbols(st121, VesselSimIoBridgeTest.class.getClassLoader(), MethodHandles.lookup(), null),
            "1.21.1 section symbols bound"
        );
        FakeLevelChunkSection emptySec = new FakeLevelChunkSection((short) 0, (short) 0);
        check(!s121.shouldRandomTickSection(0, 0, 4, 0, emptySec), "1.21.1 empty section skipped via reflection");
        checkEq(1, emptySec.probeCalls.get(), "probed once");
        check(!s121.shouldRandomTickSection(0, 0, 4, 0, emptySec), "1.21.1 second call hits cache");
        checkEq(1, emptySec.probeCalls.get(), "cache hit avoided reflection");

        // Dirtying and mutating to ticking re-probes and reads exact block+fluid sum.
        emptySec.setCounts((short) 3, (short) 4);
        s121.onSectionDirty(0, 0, 4, 0);
        check(s121.shouldRandomTickSection(0, 0, 4, 0, emptySec), "re-probed section now ticks");
        checkEq(2, emptySec.probeCalls.get(), "re-probed after dirty");
        checkEq(7, s121.getCachedTickableCount(0, 0, 4, 0), "exact private short block+fluid sum cached");

        // null section fails open.
        check(s121.shouldRandomTickSection(0, 0, 5, 0, null), "null section fails open");

        // Throwing probe fails open without caching 0 and reports error.
        FakeLevelChunkSection badSec = new FakeLevelChunkSection((short) 0, (short) 0);
        badSec.shouldThrow = true;
        MarrowBridge.ErrorSink prev = MarrowBridge.errorSink;
        final List<String> errors = new ArrayList<String>();
        MarrowBridge.errorSink = (hook, err) -> errors.add(hook);
        try {
            check(s121.shouldRandomTickSection(0, 0, 6, 0, badSec), "throwing probe fails open");
            checkEq(ChunkTickSkipper.UNKNOWN_COUNT, s121.getCachedTickableCount(0, 0, 6, 0), "throwing probe not cached");
            checkEq(1, errors.size(), "throwing probe reported to errorSink");
        } finally {
            MarrowBridge.errorSink = prev;
        }

        // 1.7.10 ExtendedBlockStorage.getNeedsRandomTick() + private int tickRefCount.
        SymbolTable st17 = buildLegacy17FakeSymbolTable();
        ChunkTickSkipper s17 = new ChunkTickSkipper();
        check(
            s17.bindSymbols(st17, VesselSimIoBridgeTest.class.getClassLoader(), MethodHandles.lookup(), null),
            "1.7.10 section symbols bound"
        );
        FakeExtendedBlockStorage ebs = new FakeExtendedBlockStorage(0);
        check(!s17.shouldRandomTickSection(0, 3, 2, 1, ebs), "1.7.10 empty EBS skipped");
        ebs.setTickRef(19);
        s17.onSectionDirty(0, 3, 2, 1);
        check(s17.shouldRandomTickSection(0, 3, 2, 1, ebs), "1.7.10 ticking EBS allowed");
        checkEq(19, s17.getCachedTickableCount(0, 3, 2, 1), "1.7.10 tickRefCount cached");
    }

    private static void testChunkTickSkipperIncompleteModernAndProbeInvalidation() {
        VesselSimIoBridge.resetForTest();
        VesselPatchHooks.resetForTest();
        VesselPatchHooks.setEnabled(true);
        VesselPatchHooks.setFeatureMask(VesselPatchHooks.MASK_ALL);

        String sec = internalName(FakeLevelChunkSection.class);
        ClassLoader cl = VesselSimIoBridgeTest.class.getClassLoader();
        MethodHandles.Lookup lookup = MethodHandles.lookup();

        // Modern binding with ONLY tickingBlockCount (no isRandomlyTicking, no tickingFluidCount) must fail open.
        List<RawEntry> onlyBlocks = new ArrayList<RawEntry>();
        onlyBlocks.add(cls("net/minecraft/world/level/chunk/LevelChunkSection", sec));
        onlyBlocks.add(fld("net/minecraft/world/level/chunk/LevelChunkSection", "tickingBlockCount", "fakeTickBlocks", "S"));
        ChunkTickSkipper sBlocks = new ChunkTickSkipper();
        check(!sBlocks.bindSymbols(SymbolTable.parse(buildMvmap(SymbolTable.MC_1_21_1, onlyBlocks)), cl, lookup, null),
            "modern block-only binding without predicate rejected");
        FakeLevelChunkSection fluidsOnly = new FakeLevelChunkSection((short) 0, (short) 5);
        check(sBlocks.shouldRandomTickSection(0, 0, 1, 0, fluidsOnly), "modern block-only fails open for ticking fluids");
        checkEq(ChunkTickSkipper.UNKNOWN_COUNT, sBlocks.getCachedTickableCount(0, 0, 1, 0), "modern block-only not cached as 0");

        // Modern binding with ONLY tickingFluidCount (no isRandomlyTicking, no tickingBlockCount) must fail open.
        List<RawEntry> onlyFluids = new ArrayList<RawEntry>();
        onlyFluids.add(cls("net/minecraft/world/level/chunk/LevelChunkSection", sec));
        onlyFluids.add(fld("net/minecraft/world/level/chunk/LevelChunkSection", "tickingFluidCount", "fakeTickFluids", "S"));
        ChunkTickSkipper sFluids = new ChunkTickSkipper();
        check(!sFluids.bindSymbols(SymbolTable.parse(buildMvmap(SymbolTable.MC_1_21_1, onlyFluids)), cl, lookup, null),
            "modern fluid-only binding without predicate rejected");
        FakeLevelChunkSection blocksOnly = new FakeLevelChunkSection((short) 5, (short) 0);
        check(sFluids.shouldRandomTickSection(0, 0, 2, 0, blocksOnly), "modern fluid-only fails open for ticking blocks");
        checkEq(ChunkTickSkipper.UNKNOWN_COUNT, sFluids.getCachedTickableCount(0, 0, 2, 0), "modern fluid-only not cached as 0");

        // Modern binding with BOTH counts (no predicate) succeeds and sums blocks + fluids.
        List<RawEntry> bothCounts = new ArrayList<RawEntry>();
        bothCounts.add(cls("net/minecraft/world/level/chunk/LevelChunkSection", sec));
        bothCounts.add(fld("net/minecraft/world/level/chunk/LevelChunkSection", "tickingBlockCount", "fakeTickBlocks", "S"));
        bothCounts.add(fld("net/minecraft/world/level/chunk/LevelChunkSection", "tickingFluidCount", "fakeTickFluids", "S"));
        ChunkTickSkipper sBoth = new ChunkTickSkipper();
        check(sBoth.bindSymbols(SymbolTable.parse(buildMvmap(SymbolTable.MC_1_21_1, bothCounts)), cl, lookup, null),
            "modern both-counts binding without predicate accepted");
        check(!sBoth.shouldRandomTickSection(0, 0, 3, 0, new FakeLevelChunkSection((short) 0, (short) 0)),
            "modern both-counts 0+0 skipped");
        check(sBoth.shouldRandomTickSection(0, 0, 4, 0, new FakeLevelChunkSection((short) 0, (short) 3)),
            "modern both-counts 0+3 ticks");
        checkEq(3, sBoth.getCachedTickableCount(0, 0, 4, 0), "modern both-counts cached 3");

        // Modern binding with predicate + only one count skips safely when false, caches 1 (not partial) when true.
        List<RawEntry> predAndBlocks = new ArrayList<RawEntry>();
        predAndBlocks.add(cls("net/minecraft/world/level/chunk/LevelChunkSection", sec));
        predAndBlocks.add(mtd("net/minecraft/world/level/chunk/LevelChunkSection", "isRandomlyTicking", "()Z", "fakeIsRandomTick", "()Z"));
        predAndBlocks.add(fld("net/minecraft/world/level/chunk/LevelChunkSection", "tickingBlockCount", "fakeTickBlocks", "S"));
        ChunkTickSkipper sPred = new ChunkTickSkipper();
        check(sPred.bindSymbols(SymbolTable.parse(buildMvmap(SymbolTable.MC_1_21_1, predAndBlocks)), cl, lookup, null),
            "modern predicate + one count accepted");
        check(!sPred.shouldRandomTickSection(0, 0, 5, 0, new FakeLevelChunkSection((short) 0, (short) 0)),
            "predicate false skipped");
        check(sPred.shouldRandomTickSection(0, 0, 6, 0, new FakeLevelChunkSection((short) 4, (short) 2)),
            "predicate true ticks");
        checkEq(1, sPred.getCachedTickableCount(0, 0, 6, 0), "predicate + partial count caches 1, not partial 4");

        // Legacy 1.7.10 single-counter binding (tickRefCount alone) still works.
        String ebs = internalName(FakeExtendedBlockStorage.class);
        List<RawEntry> legacyCountOnly = new ArrayList<RawEntry>();
        legacyCountOnly.add(cls("net/minecraft/world/chunk/storage/ExtendedBlockStorage", ebs));
        legacyCountOnly.add(fld("net/minecraft/world/chunk/storage/ExtendedBlockStorage", "tickRefCount", "fakeTickRef", "I"));
        ChunkTickSkipper s17 = new ChunkTickSkipper();
        check(s17.bindSymbols(SymbolTable.parse(buildMvmap(SymbolTable.MC_1_7_10, legacyCountOnly)), cl, lookup, null),
            "1.7.10 tickRefCount-only binding accepted");
        check(!s17.shouldRandomTickSection(0, 0, 7, 0, new FakeExtendedBlockStorage(0)), "1.7.10 tickRefCount=0 skipped");

        // Invalidation occurring during a reflective probe must prevent caching the stale 0 result.
        final ChunkTickSkipper skipper = new ChunkTickSkipper();
        check(skipper.bindSymbols(buildModernFakeSymbolTable(), cl, lookup, null), "full modern bound");

        final FakeLevelChunkSection racing = new FakeLevelChunkSection((short) 0, (short) 0);
        racing.onProbe = new Runnable() {
            @Override
            public void run() {
                // Dirty the section mid-probe while probe still observes stale false (0).
                skipper.onSectionDirty(0, 1, 2, 3);
            }
        };
        check(skipper.shouldRandomTickSection(0, 1, 2, 3, racing), "probe invalidated mid-flight fails open");
        checkEq(ChunkTickSkipper.UNKNOWN_COUNT, skipper.getCachedTickableCount(0, 1, 2, 3),
            "stale 0 not cached after mid-probe onSectionDirty");

        // Concurrent onChunkUnload mid-probe on empty stripe also prevents stale put.
        racing.onProbe = new Runnable() {
            @Override
            public void run() {
                skipper.onChunkUnload(0, 1, 3);
            }
        };
        check(skipper.shouldRandomTickSection(0, 1, 2, 3, racing), "probe invalidated by onChunkUnload fails open");
        checkEq(ChunkTickSkipper.UNKNOWN_COUNT, skipper.getCachedTickableCount(0, 1, 2, 3),
            "stale 0 not cached after mid-probe onChunkUnload");

        // Concurrent explicit recordSectionTickableCount mid-probe must not be overwritten by stale 0.
        racing.onProbe = new Runnable() {
            @Override
            public void run() {
                skipper.recordSectionTickableCount(0, 1, 2, 3, 9);
            }
        };
        check(skipper.shouldRandomTickSection(0, 1, 2, 3, racing), "probe racing explicit write fails open");
        checkEq(9, skipper.getCachedTickableCount(0, 1, 2, 3),
            "stale 0 did not overwrite explicit mid-probe count 9");

        // Once invalidation stops, next probe caches cleanly.
        racing.onProbe = null;
        racing.setCounts((short) 0, (short) 0);
        skipper.onSectionDirty(0, 1, 2, 3);
        check(!skipper.shouldRandomTickSection(0, 1, 2, 3, racing), "uncontested probe skips empty section");
        checkEq(0, skipper.getCachedTickableCount(0, 1, 2, 3), "uncontested probe cached 0");
    }

    private static void testChunkTickSkipperConcurrency() throws Exception {
        VesselPatchHooks.resetForTest();
        VesselPatchHooks.setEnabled(true);
        final ChunkTickSkipper skipper = new ChunkTickSkipper(16, 16);
        final int threads = 4;
        final int iters = 3000;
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
                        for (int i = 0; i < iters; i++) {
                            int dim = tid & 1;
                            int cx = i & 15;
                            int sy = (i >> 4) & 7;
                            int cz = (i + tid) & 15;
                            skipper.recordSectionTickableCount(dim, cx, sy, cz, (i & 3) == 0 ? 0 : 2);
                            skipper.shouldRandomTickSection(dim, cx, sy, cz);
                            if ((i & 31) == 0) {
                                skipper.onSectionDirty(dim, cx, sy, cz);
                            }
                            if ((i & 127) == 0) {
                                skipper.onChunkUnload(dim, cx, cz);
                            }
                            if ((i & 511) == 0) {
                                skipper.onWorldUnload(dim);
                            }
                        }
                    } catch (Throwable err) {
                        failure.compareAndSet(null, err);
                    } finally {
                        done.countDown();
                    }
                }
            }, "vessel-tick-skipper-test-" + tid);
            worker.setDaemon(true);
            worker.start();
        }
        start.countDown();
        check(done.await(15L, TimeUnit.SECONDS), "concurrent tick skipper workers finished");
        check(failure.get() == null, "concurrent tick skipper zero errors: " + failure.get());
        int count = skipper.cachedSectionCount();
        check(count >= 0 && count <= skipper.capacity(), "cachedSectionCount within bounds: " + count);
        skipper.clear();
        checkEq(0, skipper.cachedSectionCount(), "clear after concurrency");
    }

    private static void testFullBindingIdentityAndShutdown() throws Exception {
        VesselSimIoBridge.resetForTest();
        VesselPatchHooks.resetForTest();
        VesselPatchHooks.setEnabled(true);

        ClassLoader cl = VesselSimIoBridgeTest.class.getClassLoader();
        HostDiagRing diag = new HostDiagRing();

        // Bind 1.21.1 synthetic table.
        BindingReport r121 = VesselSimIoBridge.bind(buildModernFakeSymbolTable(), cl, MethodHandles.lookup(), diag);
        checkEq(SymbolTable.MC_1_21_1, r121.mcCode(), "r121 mcCode");
        check(r121.isShapeBound(), "r121 shapeBound");
        check(r121.isPoiReflectiveBound(), "r121 poiBound");
        check(r121.isSectionTickBound(), "r121 sectionTickBound");
        check(r121.isIoWorkerBound(), "r121 ioWorkerBound");
        check(VesselSimIoBridge.boundIoWorkerClass() == FakeIoWorker.class, "boundIoWorkerClass == FakeIoWorker");

        FakeAabb aabb = new FakeAabb(-1.0, 0.0, 0.0, 0.0, 1.0, 1.0);
        checkBits(1.0d, VesselSimIoBridge.collideUnitCubeAabb(0, 1, 0, 0, aabb, 5.0), "1.21.1 reflective AABB hit");
        checkBits(5.0d, VesselSimIoBridge.collideUnitCubeAabb(0, 1, 0, 0, null, 5.0), "null AABB fails open");
        checkBits(0.0d, VesselSimIoBridge.collideUnitCubeAabb(0, 1, 0, 0, aabb, Double.NaN), "AABB NaN -> 0.0");

        // Bind 1.7.10 synthetic table.
        BindingReport r17 = VesselSimIoBridge.bind(buildLegacy17FakeSymbolTable(), cl, MethodHandles.lookup(), diag);
        checkEq(SymbolTable.MC_1_7_10, r17.mcCode(), "r17 mcCode");
        check(r17.isShapeBound(), "r17 shapeBound");
        check(!r17.isPoiReflectiveBound(), "r17 poiBound false");
        check(r17.isSectionTickBound(), "r17 sectionTickBound");
        check(r17.isIoWorkerBound(), "r17 ioWorkerBound");

        // Shared lifecycle forwards to shared tick skipper and codec bridge.
        VesselSimIoBridge.chunkTickSkipper().recordSectionTickableCount(0, 1, 1, 1, 0);
        VesselSimIoBridge.chunkTickSkipper().recordSectionTickableCount(0, 1, 2, 1, 0);
        VesselSimIoBridge.chunkTickSkipper().recordSectionTickableCount(1, 1, 1, 1, 0);
        VesselSimIoBridge.onSectionDirty(0, 1, 1, 1);
        check(VesselSimIoBridge.shouldRandomTickSection(0, 1, 1, 1), "dirty section fails open");
        check(!VesselSimIoBridge.shouldRandomTickSection(0, 1, 2, 1), "sibling still skipped");

        VesselChunkIoPool ownedPool = new VesselChunkIoPool(1, "vessel-simio-owned-");
        ChunkCodecBridge codec = ChunkCodecBridge.owning(ownedPool);
        VesselSimIoBridge.setChunkCodecBridge(codec);
        final CountDownLatch blocked = new CountDownLatch(1);
        final CountDownLatch unblock = new CountDownLatch(1);
        CompletableFuture<byte[]> blocker = codec.submitReadAndDecode(
            0, 99, 99, VesselChunkIoPool.PRIORITY_IMMEDIATE, 3, new Callable<byte[]>() {
                @Override
                public byte[] call() throws Exception {
                    blocked.countDown();
                    unblock.await(5L, TimeUnit.SECONDS);
                    return new byte[] { 1 };
                }
            });
        check(blocked.await(5L, TimeUnit.SECONDS), "blocker active");
        CompletableFuture<byte[]> queued = codec.submitReadAndDecode(0, 1, 1, 3, () -> new byte[] { 2 });
        CompletableFuture<byte[]> dimOne = codec.submitReadAndDecode(1, 2, 2, 3, () -> new byte[] { 3 });

        VesselSimIoBridge.onChunkUnload(0, 1, 1);
        check(queued.isCancelled(), "onChunkUnload cancelled queued chunk load");
        checkEq(1, VesselSimIoBridge.chunkTickSkipper().cachedSectionCount(), "onChunkUnload evicted dim 0 col");

        VesselSimIoBridge.onWorldUnload(1);
        check(dimOne.isCancelled(), "onWorldUnload cancelled dim 1 chunk load");
        checkEq(0, VesselSimIoBridge.chunkTickSkipper().cachedSectionCount(), "onWorldUnload evicted dim 1");

        unblock.countDown();
        blocker.get(5L, TimeUnit.SECONDS);

        // 26.1.2 identity mode without MC jars on classpath stays unbound cleanly.
        HostDiagRing idDiag = new HostDiagRing();
        BindingReport r26 = VesselSimIoBridge.bind(SymbolTable.identity(SymbolTable.MC_26_1_2), cl, MethodHandles.publicLookup(), idDiag);
        checkEq(SymbolTable.MC_26_1_2, r26.mcCode(), "r26 mcCode");
        check(!r26.isShapeBound(), "r26 shape unbound without MC jar");
        check(!r26.isPoiReflectiveBound(), "r26 poi unbound without MC jar");
        check(!r26.isSectionTickBound(), "r26 section unbound without MC jar");
        check(!r26.isIoWorkerBound(), "r26 ioWorker unbound without MC jar");
        check(idDiag.totalRecorded() > 0L, "identity bind misses logged to HostDiagRing");
        check(r26.toString().contains("260102"), "BindingReport toString");

        // shutdown clears bindings/store/cache, terminates owned pool, and preserves stats.
        VesselSimIoBridge.setPoiStore((d, x, y, z, r, t, f) -> 0L);
        long skippedBefore = VesselSimIoBridge.stats().tickSectionsSkipped();
        VesselSimIoBridge.shutdown();
        check(VesselSimIoBridge.poiStore() == null, "shutdown clears poiStore");
        check(!VesselSimIoBridge.isShapeBound(), "shutdown clears shape binding");
        check(!VesselSimIoBridge.isIoWorkerBound(), "shutdown clears ioWorker binding");
        check(VesselSimIoBridge.chunkCodecBridge() == null, "shutdown detaches codec bridge");
        check(ownedPool.isTerminated(), "shutdown terminated owned pool");
        checkEq(skippedBefore, VesselSimIoBridge.stats().tickSectionsSkipped(), "shutdown retains stats");

        VesselSimIoBridge.resetStats();
        SimIoStats zero = VesselSimIoBridge.stats();
        checkEq(0L, zero.cubeCollisions(), "reset cubeCollisions");
        checkEq(0L, zero.cubeEarlyOuts(), "reset cubeEarlyOuts");
        checkEq(0L, zero.poiLookups(), "reset poiLookups");
        checkEq(0L, zero.tickSectionsSkipped(), "reset tickSectionsSkipped");
        checkEq(0L, zero.chunksDecoded(), "reset chunksDecoded");
        checkEq(0L, zero.chunksEncoded(), "reset chunksEncoded");
    }

    private static void testSimIoStatsValueSemantics() {
        VesselSimIoBridge.resetForTest();
        SimIoStats a = VesselSimIoBridge.stats();
        SimIoStats b = VesselSimIoBridge.stats();
        check(a.equals(b), "SimIoStats equals");
        checkEq(a.hashCode(), b.hashCode(), "SimIoStats hashCode");
        check(a.toString().contains("cubeCollisions=0"), "SimIoStats toString");
        VesselSimIoBridge.collideUnitCube(0, 0, 0, 0, 0, 0, 0, 1, 1, 1, 0.0);
        SimIoStats c = VesselSimIoBridge.stats();
        check(!a.equals(c), "SimIoStats differs after counter bump");
    }

    // -------------------------------------------------------------------------
    // Synthetic MVMAP builders (zero hardcoded Minecraft obfuscated names)
    // -------------------------------------------------------------------------

    private static SymbolTable buildModernFakeSymbolTable() {
        String aabb = internalName(FakeAabb.class);
        String pos = internalName(FakeBlockPos.class);
        String occ = internalName(FakeOccupancy.class);
        String poi = internalName(FakePoiManager.class);
        String sec = internalName(FakeLevelChunkSection.class);
        String io = internalName(FakeIoWorker.class);

        List<RawEntry> e = new ArrayList<RawEntry>();
        e.add(cls("net/minecraft/world/phys/AABB", aabb));
        e.add(fld("net/minecraft/world/phys/AABB", "minX", "fx0", "D"));
        e.add(fld("net/minecraft/world/phys/AABB", "minY", "fy0", "D"));
        e.add(fld("net/minecraft/world/phys/AABB", "minZ", "fz0", "D"));
        e.add(fld("net/minecraft/world/phys/AABB", "maxX", "fx1", "D"));
        e.add(fld("net/minecraft/world/phys/AABB", "maxY", "fy1", "D"));
        e.add(fld("net/minecraft/world/phys/AABB", "maxZ", "fz1", "D"));

        e.add(cls("net/minecraft/core/BlockPos", pos));
        e.add(mtd("net/minecraft/core/BlockPos", "asLong", "()J", "fakeAsLong", "()J"));
        e.add(cls("net/minecraft/world/entity/ai/village/poi/PoiManager$Occupancy", occ));
        e.add(cls("net/minecraft/world/entity/ai/village/poi/PoiManager", poi));
        e.add(mtd(
            "net/minecraft/world/entity/ai/village/poi/PoiManager",
            "findClosest",
            "(Ljava/util/function/Predicate;Lnet/minecraft/core/BlockPos;ILnet/minecraft/world/entity/ai/village/poi/PoiManager$Occupancy;)Ljava/util/Optional;",
            "fakeClosest",
            "(Ljava/util/function/Predicate;L" + pos + ";IL" + occ + ";)Ljava/util/Optional;"
        ));

        e.add(cls("net/minecraft/world/level/chunk/LevelChunkSection", sec));
        e.add(mtd("net/minecraft/world/level/chunk/LevelChunkSection", "isRandomlyTicking", "()Z", "fakeIsRandomTick", "()Z"));
        e.add(fld("net/minecraft/world/level/chunk/LevelChunkSection", "tickingBlockCount", "fakeTickBlocks", "S"));
        e.add(fld("net/minecraft/world/level/chunk/LevelChunkSection", "tickingFluidCount", "fakeTickFluids", "S"));

        e.add(cls("net/minecraft/world/level/chunk/storage/IOWorker", io));
        return SymbolTable.parse(buildMvmap(SymbolTable.MC_1_21_1, e));
    }

    private static SymbolTable buildLegacy17FakeSymbolTable() {
        String aabb = internalName(FakeAabb.class);
        String ebs = internalName(FakeExtendedBlockStorage.class);
        String io = internalName(FakeIoWorker.class);

        List<RawEntry> e = new ArrayList<RawEntry>();
        e.add(cls("net/minecraft/util/AxisAlignedBB", aabb));
        e.add(fld("net/minecraft/util/AxisAlignedBB", "minX", "fx0", "D"));
        e.add(fld("net/minecraft/util/AxisAlignedBB", "minY", "fy0", "D"));
        e.add(fld("net/minecraft/util/AxisAlignedBB", "minZ", "fz0", "D"));
        e.add(fld("net/minecraft/util/AxisAlignedBB", "maxX", "fx1", "D"));
        e.add(fld("net/minecraft/util/AxisAlignedBB", "maxY", "fy1", "D"));
        e.add(fld("net/minecraft/util/AxisAlignedBB", "maxZ", "fz1", "D"));

        e.add(cls("net/minecraft/world/chunk/storage/ExtendedBlockStorage", ebs));
        e.add(mtd("net/minecraft/world/chunk/storage/ExtendedBlockStorage", "getNeedsRandomTick", "()Z", "fakeNeedsTick", "()Z"));
        e.add(fld("net/minecraft/world/chunk/storage/ExtendedBlockStorage", "tickRefCount", "fakeTickRef", "I"));

        e.add(cls("net/minecraft/world/chunk/storage/AnvilChunkLoader", io));
        return SymbolTable.parse(buildMvmap(SymbolTable.MC_1_7_10, e));
    }

    private static String internalName(Class<?> cls) {
        return cls.getName().replace('.', '/');
    }

    private static final class RawEntry {
        final long hash;
        final String key;
        final String obfName;
        final String obfDesc;
        final int flags;

        RawEntry(String key, String obfName, String obfDesc, int flags) {
            this.hash = Xxh64.hash(key);
            this.key = key;
            this.obfName = obfName;
            this.obfDesc = obfDesc;
            this.flags = flags;
        }
    }

    private static RawEntry cls(String mojang, String target) {
        return new RawEntry("C\t" + mojang, target, "", SymbolTable.KIND_CLASS);
    }

    private static RawEntry fld(String owner, String mojang, String target, String desc) {
        return new RawEntry("F\t" + owner + "\t" + mojang, target, desc, SymbolTable.KIND_FIELD);
    }

    private static RawEntry mtd(String owner, String mojang, String desc, String target, String targetDesc) {
        return new RawEntry("M\t" + owner + "\t" + mojang + "\t" + desc, target, targetDesc, SymbolTable.KIND_METHOD);
    }

    private static byte[] buildMvmap(int mcCode, List<RawEntry> input) {
        List<RawEntry> list = new ArrayList<RawEntry>(input);
        Collections.sort(list, new Comparator<RawEntry>() {
            @Override
            public int compare(RawEntry a, RawEntry b) {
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
            RawEntry e = list.get(i);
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
        byte[] magic = { 'M', 'V', 'M', 'A', 'P', 0, 0, 1 };
        System.arraycopy(magic, 0, out, 0, 8);
        Xxh64.putLe32(out, 8, mcCode);
        Xxh64.putLe32(out, 12, cc);
        Xxh64.putLe32(out, 16, fc);
        Xxh64.putLe32(out, 20, mc);
        Xxh64.putLe32(out, 24, poolBytes.length);
        for (int i = 0; i < n; i++) {
            RawEntry e = list.get(i);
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
        System.arraycopy(poolBytes, 0, out, SymbolTable.HEADER_BYTES + n * SymbolTable.ENTRY_BYTES, poolBytes.length);
        byte[] digest = Blake3.hash(out, 0, bodyLen);
        System.arraycopy(digest, 0, out, bodyLen, SymbolTable.CHECKSUM_BYTES);
        return out;
    }

    private static void testSectionPoiIndexAndChunkCodecHelpers() throws Exception {
        // Pack/unpack section keys including negatives.
        int[][] secCoords = { {0, 0, 0}, {-1, -1, -1}, {1234, -56, -7890}, {-2097152, -128, 2097151} };
        for (int i = 0; i < secCoords.length; i++) {
            int sx = secCoords[i][0];
            int sy = secCoords[i][1];
            int sz = secCoords[i][2];
            long k = SectionPoiIndex.packSectionKey(sx, sy, sz);
            checkEq(sx, SectionPoiIndex.unpackSectionX(k), "unpackSectionX " + i);
            checkEq(sy, SectionPoiIndex.unpackSectionY(k), "unpackSectionY " + i);
            checkEq(sz, SectionPoiIndex.unpackSectionZ(k), "unpackSectionZ " + i);
        }

        // Validation guards.
        checkThrows(IllegalArgumentException.class, "initialCapacity=0", new Action() {
            @Override public void run() { new SectionPoiIndex(0); }
        });
        final SectionPoiIndex idx = new SectionPoiIndex(4);
        checkThrows(IllegalArgumentException.class, "negative typeId", new Action() {
            @Override public void run() { idx.put(0, 0, 0, 0, -1, 1); }
        });
        checkThrows(IllegalArgumentException.class, "negative freeTickets", new Action() {
            @Override public void run() { idx.put(0, 0, 0, 0, 1, -1); }
        });
        checkThrows(IllegalArgumentException.class, "Y out of range", new Action() {
            @Override public void run() { idx.put(0, 0, 2048, 0, 1, 1); }
        });
        checkThrows(IllegalArgumentException.class, "NO_POI sentinel coord", new Action() {
            @Override public void run() { idx.put(0, -(1 << 25), 0, 0, 1, 1); }
        });

        // Basic CRUD, ticket/type filtering, dimension isolation, and radius math.
        check(idx.isEmpty(), "new index is empty");
        check(idx.put(0, 3, 64, 4, 10, 0), "insert occupied POI");
        check(!idx.put(0, 3, 64, 4, 10, 1), "update existing POI returns false");
        checkEq(1, idx.size(), "size=1 after update");
        checkEq(1, idx.sectionCount(), "sectionCount=1");
        checkEq(10, idx.getTypeId(0, 3, 64, 4), "getTypeId=10");
        checkEq(1, idx.getFreeTickets(0, 3, 64, 4), "getFreeTickets=1");
        check(idx.setFreeTickets(0, 3, 64, 4, 0), "setFreeTickets=0");
        checkEq(0, idx.getFreeTickets(0, 3, 64, 4), "freeTickets updated to 0");

        check(idx.put(0, 6, 64, 8, 10, 2), "insert free POI at dist 10");
        check(idx.put(0, 1, 64, 0, 20, 1), "insert closer other-type POI");
        check(idx.put(-1, 0, 64, 0, 10, 5), "insert nether POI at origin");

        checkEq(WorldEventGate.packBlockPos(1, 64, 0),
            idx.findNearestPacked(0, 0, 64, 0, 20, -1, false), "wildcard finds closest");
        checkEq(WorldEventGate.packBlockPos(3, 64, 4),
            idx.findNearestPacked(0, 0, 64, 0, 5, 10, false), "exact 3-4-5 radius match");
        checkEq(VesselSimIoBridge.NO_POI,
            idx.findNearestPacked(0, 0, 64, 0, 4, 10, false), "radius 4 excludes dist 5");
        checkEq(WorldEventGate.packBlockPos(6, 64, 8),
            idx.findNearestPacked(0, 0, 64, 0, 20, 10, true), "requireFreeTicket skips 0-ticket POI");
        checkEq(WorldEventGate.packBlockPos(0, 64, 0),
            idx.findNearestPacked(-1, 0, 64, 0, 0, 10, true), "dimension -1 isolated from dim 0");
        checkEq(VesselSimIoBridge.NO_POI,
            idx.findNearestPacked(0, 0, 64, 0, -1, -1, false), "negative radius returns NO_POI");

        // Huge radius and extreme query origin must not overflow or stall.
        checkEq(WorldEventGate.packBlockPos(1, 64, 0),
            idx.findNearestPacked(0, 0, 64, 0, Integer.MAX_VALUE, -1, false),
            "Integer.MAX_VALUE radius linear scan matches");
        checkEq(VesselSimIoBridge.NO_POI,
            idx.findNearestPacked(0, Integer.MIN_VALUE, 0, 0, 10, -1, false),
            "Integer.MIN_VALUE origin safe");
        checkEq(VesselSimIoBridge.NO_POI,
            idx.findNearestPacked(0, Integer.MAX_VALUE, 0, 0, 10, -1, false),
            "Integer.MAX_VALUE origin safe");

        // Deterministic tie-breaking at equal distance.
        idx.clear();
        check(idx.isEmpty() && idx.sectionCount() == 0, "clear resets counts");
        idx.put(0, 2, 0, 0, 1, 1);
        idx.put(0, -2, 0, 0, 1, 1);
        long expectedTie = Long.compareUnsigned(
            WorldEventGate.packBlockPos(2, 0, 0), WorldEventGate.packBlockPos(-2, 0, 0)) < 0
            ? WorldEventGate.packBlockPos(2, 0, 0) : WorldEventGate.packBlockPos(-2, 0, 0);
        checkEq(expectedTie, idx.findNearestPacked(0, 0, 0, 0, 5, 1, true), "tie-break deterministic");

        // Backward-shift deletion stress across 200 distinct sections with small initial cap.
        SectionPoiIndex bs = new SectionPoiIndex(4);
        int total = 200;
        for (int i = 0; i < total; i++) {
            int x = (i - 100) * 16 + (i & 7);
            int y = ((i % 9) - 4) * 16 + 3;
            int z = ((i * 7) % 31 - 15) * 16 + 2;
            bs.put(0, x, y, z, i % 5, 1);
        }
        checkEq(total, bs.size(), "200 POIs inserted");
        for (int i = 0; i < total; i += 2) {
            int x = (i - 100) * 16 + (i & 7);
            int y = ((i % 9) - 4) * 16 + 3;
            int z = ((i * 7) % 31 - 15) * 16 + 2;
            check(bs.remove(0, x, y, z), "remove even POI " + i);
        }
        checkEq(total / 2, bs.size(), "100 POIs remain after even deletion");
        for (int i = 0; i < total; i++) {
            int x = (i - 100) * 16 + (i & 7);
            int y = ((i % 9) - 4) * 16 + 3;
            int z = ((i * 7) % 31 - 15) * 16 + 2;
            boolean want = (i % 2) != 0;
            check(bs.contains(0, x, y, z) == want, "backward-shift integrity for " + i);
        }

        // removeColumn (dim-scoped and default dim 0) and removeDimension.
        SectionPoiIndex colIdx = new SectionPoiIndex(4);
        for (int sy = -2; sy <= 3; sy++) {
            colIdx.put(0, 16 + 1, sy * 16 + 2, -16 + 3, 1, 1); // col (1, -1) dim 0
            colIdx.put(0, 32 + 1, sy * 16 + 2, -16 + 3, 1, 1); // col (2, -1) dim 0
            colIdx.put(1, 16 + 1, sy * 16 + 2, -16 + 3, 1, 1); // col (1, -1) dim 1
        }
        checkEq(18, colIdx.size(), "18 POIs across 3 columns");
        checkEq(6, colIdx.removeColumn(1, -1), "removeColumn(1, -1) removes 6 in dim 0");
        checkEq(12, colIdx.size(), "12 POIs remain");
        check(!colIdx.contains(0, 17, 2, -13), "dim 0 col (1,-1) removed");
        check(colIdx.contains(0, 33, 2, -13), "dim 0 col (2,-1) retained");
        check(colIdx.contains(1, 17, 2, -13), "dim 1 col (1,-1) retained");
        checkEq(6, colIdx.removeDimension(1), "removeDimension(1) removes 6");
        checkEq(6, colIdx.size(), "6 POIs remain in dim 0");
        checkEq(0, colIdx.removeColumn(1, -1), "repeat removeColumn returns 0");

        // VesselSimIoBridge ensureSectionPoiIndex + lifecycle unload eviction.
        VesselSimIoBridge.resetForTest();
        PoiStore custom = new PoiStore() {
            @Override
            public long findNearestPacked(int d, int x, int y, int z, int r, int t, boolean f) {
                return VesselSimIoBridge.NO_POI;
            }
        };
        VesselSimIoBridge.setPoiStore(custom);
        check(VesselSimIoBridge.ensureSectionPoiIndex() == null,
            "ensureSectionPoiIndex preserves custom PoiStore");
        VesselSimIoBridge.setPoiStore(null);
        SectionPoiIndex shared = VesselSimIoBridge.ensureSectionPoiIndex();
        check(shared != null && VesselSimIoBridge.ensureSectionPoiIndex() == shared,
            "ensureSectionPoiIndex installs and reuses SectionPoiIndex");
        shared.put(0, 5, 64, 5, 3, 1);
        shared.put(2, 5, 64, 5, 3, 1);
        checkEq(WorldEventGate.packBlockPos(5, 64, 5),
            VesselSimIoBridge.findNearestPoiPacked(0, 4, 64, 4, 8, 3, true),
            "bridge delegates to shared SectionPoiIndex");
        VesselSimIoBridge.onChunkUnload(0, 0, 0);
        checkEq(VesselSimIoBridge.NO_POI,
            VesselSimIoBridge.findNearestPoiPacked(0, 4, 64, 4, 8, 3, true),
            "onChunkUnload evicts shared SectionPoiIndex column");
        check(shared.contains(2, 5, 64, 5), "other dim unaffected by onChunkUnload");
        VesselSimIoBridge.onWorldUnload(2);
        check(shared.isEmpty(), "onWorldUnload evicts shared SectionPoiIndex dimension");

        // ensureChunkCodecBridge + default-priority submitReadAndDecodeSector.
        ChunkCodecBridge c1 = VesselSimIoBridge.ensureChunkCodecBridge();
        ChunkCodecBridge c2 = VesselSimIoBridge.ensureChunkCodecBridge();
        check(c1 != null && c1 == c2, "ensureChunkCodecBridge returns same open instance");
        final byte[] rawChunk = "section-poi-codec-roundtrip".getBytes(StandardCharsets.UTF_8);
        final byte[] framed = ChunkCodecBridge.encodeSector(ChunkCodecBridge.TYPE_ZLIB, rawChunk);
        byte[] decoded = c1.submitReadAndDecodeSector(0, 3, 4, new Callable<byte[]>() {
            @Override
            public byte[] call() {
                return framed;
            }
        }).get(5L, TimeUnit.SECONDS);
        check(Arrays.equals(rawChunk, decoded), "submitReadAndDecodeSector default-priority round-trips");
        c1.close();
        ChunkCodecBridge c3 = VesselSimIoBridge.ensureChunkCodecBridge();
        check(c3 != null && c3 != c1, "ensureChunkCodecBridge replaces closed instance");
        VesselSimIoBridge.shutdown(5000L);

        // Concurrent reader/writer smoke test (latches only, zero Thread.sleep).
        final SectionPoiIndex conc = new SectionPoiIndex(16);
        final CountDownLatch start = new CountDownLatch(1);
        final CountDownLatch done = new CountDownLatch(4);
        final AtomicReference<Throwable> err = new AtomicReference<Throwable>();
        for (int t = 0; t < 4; t++) {
            final int tid = t;
            Thread th = new Thread(new Runnable() {
                @Override
                public void run() {
                    try {
                        start.await();
                        for (int i = 0; i < 400; i++) {
                            if ((tid & 1) == 0) {
                                int x = tid * 16 + (i & 15);
                                int z = (i % 8) * 16;
                                conc.put(0, x, 64, z, i % 3, 1);
                                if ((i % 5) == 0) {
                                    conc.removeColumn(tid, i % 8);
                                }
                            } else {
                                conc.findNearestPacked(0, 16, 64, 16, 64, -1, true);
                                conc.size();
                            }
                        }
                    } catch (Throwable ex) {
                        err.compareAndSet(null, ex);
                    } finally {
                        done.countDown();
                    }
                }
            });
            th.setDaemon(true);
            th.start();
        }
        start.countDown();
        check(done.await(10L, TimeUnit.SECONDS), "SectionPoiIndex concurrent smoke finished");
        check(err.get() == null, "SectionPoiIndex concurrent smoke zero errors");
    }

    private static void testSectionPoiIndexOutOfRangeCoordinatesDoNotAlias() {
        SectionPoiIndex idx = new SectionPoiIndex(8);
        check(idx.put(7, 1, 1, 1, 12, 2), "insert POI at (7, 1, 1, 1)");
        checkEq(1, idx.sectionPoiCount(7, 0, 0, 0), "origin section count is 1");

        int[][] outOfRange = new int[][] {
            { 1 << 22, 0, 0 },
            { -(1 << 22), 0, 0 },
            { 1 << 21, 0, 0 },
            { -(1 << 21) - 1, 0, 0 },
            { Integer.MAX_VALUE, 0, 0 },
            { Integer.MIN_VALUE, 0, 0 },
            { 0, 0, 1 << 22 },
            { 0, 0, -(1 << 22) },
            { 0, 0, 1 << 21 },
            { 0, 0, -(1 << 21) - 1 },
            { 0, 1 << 20, 0 },
            { 0, -(1 << 20), 0 },
            { 0, 128, 0 },
            { 0, -129, 0 },
            { 1 << 22, 1 << 20, -(1 << 22) }
        };
        for (int i = 0; i < outOfRange.length; i++) {
            int sx = outOfRange[i][0];
            int sy = outOfRange[i][1];
            int sz = outOfRange[i][2];
            String tag = "(" + sx + "," + sy + "," + sz + ")";
            checkEq(0, idx.sectionPoiCount(7, sx, sy, sz), "sectionPoiCount out-of-range " + tag);
            checkEq(0, idx.removeSection(7, sx, sy, sz), "removeSection out-of-range " + tag);
            check(idx.contains(7, 1, 1, 1), "origin POI preserved after out-of-range " + tag);
        }

        // Exact inclusive section bounds still work, while +/-1 neighbors and masked aliases do not.
        int minBx = -(1 << 25);
        int maxBx = (1 << 25) - 1;
        int minBy = -(1 << 11);
        int maxBy = (1 << 11) - 1;
        int minSx = minBx >> 4;
        int maxSx = maxBx >> 4;
        int minSy = minBy >> 4;
        int maxSy = maxBy >> 4;
        check(idx.put(7, minBx, minBy, maxBx, 3, 1), "insert min-X/min-Y/max-Z boundary POI");
        check(idx.put(7, maxBx, maxBy, minBx, 4, 1), "insert max-X/max-Y/min-Z boundary POI");
        checkEq(0, idx.removeSection(7, minSx - 1, minSy, maxSx), "minSx-1 out of range");
        checkEq(0, idx.removeSection(7, minSx, minSy - 1, maxSx), "minSy-1 out of range");
        checkEq(0, idx.removeSection(7, minSx, minSy, maxSx + 1), "maxSx+1 out of range");
        checkEq(0, idx.removeSection(7, minSx + (1 << 22), minSy, maxSx), "minSx alias rejected");
        checkEq(1, idx.sectionPoiCount(7, minSx, minSy, maxSx), "min/max boundary section count=1");
        checkEq(1, idx.sectionPoiCount(7, maxSx, maxSy, minSx), "max/min boundary section count=1");
        checkEq(1, idx.removeSection(7, minSx, minSy, maxSx), "remove min/max boundary section");
        checkEq(1, idx.removeSection(7, maxSx, maxSy, minSx), "remove max/min boundary section");
        checkEq(1, idx.removeSection(7, 0, 0, 0), "origin section finally removed");
        check(idx.isEmpty(), "index empty after removing all valid sections");
    }

    private static int readClassMajorVersion(Class<?> cls) throws IOException {
        String res = "/" + cls.getName().replace('.', '/') + ".class";
        try (InputStream in = cls.getResourceAsStream(res);
             DataInputStream din = new DataInputStream(in)) {
            int magic = din.readInt();
            if (magic != 0xCAFEBABE) {
                throw new IOException("Bad class magic for " + res);
            }
            din.readUnsignedShort();
            return din.readUnsignedShort();
        }
    }

    @FunctionalInterface
    private interface Action {
        void run() throws Throwable;
    }

    private static void checkThrows(Class<? extends Throwable> expected, String label, Action action) {
        try {
            action.run();
            fail(label + ": expected " + expected.getSimpleName() + ", got success");
        } catch (Throwable t) {
            if (t instanceof VirtualMachineError) {
                throw (VirtualMachineError) t;
            }
            if (expected.isInstance(t)) {
                passed++;
            } else {
                fail(label + ": expected " + expected.getSimpleName() + ", got " + t);
            }
        }
    }

    private static void checkFutureCause(
        Class<? extends Throwable> expected,
        String label,
        CompletableFuture<?> future
    ) {
        try {
            future.get(5L, TimeUnit.SECONDS);
            fail(label + ": expected failure " + expected.getSimpleName() + ", got success");
        } catch (ExecutionException e) {
            if (expected.isInstance(e.getCause())) {
                passed++;
            } else {
                fail(label + ": expected cause " + expected.getSimpleName() + ", got " + e.getCause());
            }
        } catch (CancellationException e) {
            if (expected.isInstance(e)) {
                passed++;
            } else {
                fail(label + ": unexpected cancellation");
            }
        } catch (Exception e) {
            fail(label + ": unexpected exception " + e);
        }
    }

    private static void check(boolean cond, String label) {
        if (cond) {
            passed++;
        } else {
            fail(label);
        }
    }

    private static void checkEq(int expected, int actual, String label) {
        if (expected == actual) {
            passed++;
        } else {
            fail(label + ": expected=" + expected + " actual=" + actual);
        }
    }

    private static void checkEq(long expected, long actual, String label) {
        if (expected == actual) {
            passed++;
        } else {
            fail(label + ": expected=" + expected + " actual=" + actual);
        }
    }

    private static void checkBits(double expected, double actual, String label) {
        if (Double.doubleToLongBits(expected) == Double.doubleToLongBits(actual)) {
            passed++;
        } else {
            fail(label + ": expected=" + expected + " (0x" + Long.toHexString(Double.doubleToLongBits(expected))
                + ") actual=" + actual + " (0x" + Long.toHexString(Double.doubleToLongBits(actual)) + ")");
        }
    }

    private static void fail(String label) {
        failed++;
        System.err.println("[FAIL] " + label);
    }
}