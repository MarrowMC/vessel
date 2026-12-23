package com.marrow.hostcore;

import com.marrow.hostcore.VesselCullBridge.AsyncOcclusionCache;
import com.marrow.hostcore.VesselCullBridge.ChunkIngestOpacityLookup;
import com.marrow.hostcore.VesselCullBridge.ChunkOpacityLookup;
import com.marrow.hostcore.VesselCullBridge.CullBridgeStats;
import com.marrow.hostcore.VesselCullBridge.DdaRaycaster;
import com.marrow.hostcore.VesselCullBridge.SectionVisBitset;
import java.io.DataInputStream;
import java.io.InputStream;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

/**
 * Pure Java 8 verification suite for {@link VesselCullBridge}.
 */
public final class VesselCullBridgeTest {
    private static int passed;
    private static int failed;

    private VesselCullBridgeTest() {
    }

    /** Entry point; exits with code {@code 0} when all checks pass, {@code 1} otherwise. */
    public static void main(String[] args) throws Exception {
        try {
            testClassfileJava8();
            testConstantsAndKeyDisjointness();
            testSectionVisBitsetStrideAndFailOpen();
            testSectionVisBitsetOffHeapAndPatchHooksSync();
            testDdaRaycasterCoreCases();
            testDdaRaycasterPinholePadAndNegativeCoords();
            testDdaRaycasterFailureAndEdgeCases();
            testAsyncOcclusionExemptAndProximityAndSize();
            testAsyncOcclusionStage1BitsetAndOverlap();
            testAsyncOcclusionLifecycleTtlMoveAndDirty();
            testAsyncOcclusionStaleInFlightAndWorldUnload();
            testAsyncOcclusionLookupExceptionAndEviction();
            testShutdownLeavesZeroDaemonThreads();
            testEnqueueReloadsTailOnCasFailure();
            testAwaitDrainOverflowDeadWorkerAndConcurrentEnqueue();
            testAwaitDrainWaitsForLaterPublishedSlotBehindPausedProducer();
            testChunkIngestOpacityLookupAndFailOpen();
            testChunkIngestOpacityLookupEndToEndWithBridge();
            testWorldAndChunkUnloadClearIngestOpacityLookup();
        } finally {
            VesselPatchHooks.resetForTest();
        }

        if (failed != 0) {
            System.err.println(
                "[VesselCullBridgeTest] FAIL: " + failed + " failed, " + passed + " passed"
            );
            System.exit(1);
        }
        System.out.println("[VesselCullBridgeTest] PASS: " + passed + " checks");
    }

    private static void testAwaitDrainOverflowDeadWorkerAndConcurrentEnqueue() throws Exception {
        // 1. Long.MAX_VALUE timeout does not overflow into immediate false timeout.
        final CountDownLatch job1Entered = new CountDownLatch(1);
        final CountDownLatch releaseJob1 = new CountDownLatch(1);
        VesselCullBridge bridge = new VesselCullBridge();
        try {
            bridge.setOpacityLookup(new ChunkOpacityLookup() {
                @Override
                public int isOpaque(int x, int y, int z) {
                    job1Entered.countDown();
                    try {
                        releaseJob1.await(2L, TimeUnit.SECONDS);
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                    }
                    return 0;
                }
            });
            bridge.updateCamera(0, 8.0, 72.0, 8.0);
            bridge.isEntityVisibleFast(1, 0, 40.0, 72.0, 8.0, 41.0, 73.0, 9.0, 0, 1L);
            check(job1Entered.await(2L, TimeUnit.SECONDS), "overflow test job entered");
            Thread releaser = new Thread(new Runnable() {
                @Override
                public void run() {
                    try {
                        Thread.sleep(25L);
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                    }
                    releaseJob1.countDown();
                }
            });
            releaser.start();
            check(bridge.awaitDrain(Long.MAX_VALUE), "awaitDrain(Long.MAX_VALUE) does not overflow");
            releaser.join(2_000L);
        } finally {
            releaseJob1.countDown();
            bridge.shutdown(2_000L);
        }

        // 2. awaitDrain wakes as soon as its target completes even while a newer job is blocked.
        final CountDownLatch firstStarted = new CountDownLatch(1);
        final CountDownLatch releaseFirst = new CountDownLatch(1);
        final CountDownLatch secondStarted = new CountDownLatch(1);
        final CountDownLatch releaseSecond = new CountDownLatch(1);
        VesselCullBridge concurrent = new VesselCullBridge();
        try {
            concurrent.setOpacityLookup(new ChunkOpacityLookup() {
                @Override
                public int isOpaque(int x, int y, int z) {
                    if (z >= 25) {
                        secondStarted.countDown();
                        try {
                            releaseSecond.await(5L, TimeUnit.SECONDS);
                        } catch (InterruptedException e) {
                            Thread.currentThread().interrupt();
                        }
                        return 0;
                    }
                    firstStarted.countDown();
                    try {
                        releaseFirst.await(5L, TimeUnit.SECONDS);
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                    }
                    return 0;
                }
            });
            concurrent.updateCamera(0, 8.0, 72.0, 8.0);
            concurrent.isEntityVisibleFast(10, 0, 40.0, 72.0, 8.0, 41.0, 73.0, 9.0, 0, 1L);
            check(firstStarted.await(2L, TimeUnit.SECONDS), "first job started");

            final AtomicBoolean drained = new AtomicBoolean(false);
            final CountDownLatch waiterDone = new CountDownLatch(1);
            Thread waiter = new Thread(new Runnable() {
                @Override
                public void run() {
                    try {
                        drained.set(concurrent.awaitDrain(5_000L));
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                    } finally {
                        waiterDone.countDown();
                    }
                }
            });
            waiter.start();
            Thread.sleep(25L);

            // Enqueue a second job that will block before releasing the first job.
            concurrent.isEntityVisibleFast(11, 0, 8.0, 72.0, 40.0, 9.0, 73.0, 41.0, 0, 1L);
            releaseFirst.countDown();
            check(secondStarted.await(2L, TimeUnit.SECONDS), "second job started");
            check(waiterDone.await(1_000L, TimeUnit.MILLISECONDS), "awaitDrain woke while second job blocked");
            check(drained.get(), "awaitDrain returned true for its captured target");
            waiter.join(2_000L);
        } finally {
            releaseFirst.countDown();
            releaseSecond.countDown();
            concurrent.shutdown(2_000L);
        }

        // 3. awaitDrain gives up when the worker dies from an Error, whatever its own timeout.
        final CountDownLatch crashStarted = new CountDownLatch(1);
        final CountDownLatch allowCrash = new CountDownLatch(1);
        VesselCullBridge crashing = new VesselCullBridge();
        Thread.UncaughtExceptionHandler prevUeh = Thread.getDefaultUncaughtExceptionHandler();
        Thread.setDefaultUncaughtExceptionHandler(new Thread.UncaughtExceptionHandler() {
            @Override
            public void uncaughtException(Thread t, Throwable e) {
                if (!"synthetic-worker-error".equals(e.getMessage()) && prevUeh != null) {
                    prevUeh.uncaughtException(t, e);
                }
            }
        });
        try {
            crashing.setOpacityLookup(new ChunkOpacityLookup() {
                @Override
                public int isOpaque(int x, int y, int z) {
                    crashStarted.countDown();
                    try {
                        allowCrash.await(2L, TimeUnit.SECONDS);
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                    }
                    if (x == 12) {
                        throw new AssertionError("synthetic-worker-error");
                    }
                    return 0;
                }
            });
            crashing.updateCamera(0, 8.0, 72.0, 8.0);
            crashing.isEntityVisibleFast(20, 0, 40.0, 72.0, 8.0, 41.0, 73.0, 9.0, 0, 1L);
            check(crashStarted.await(2L, TimeUnit.SECONDS), "crash job started");
            crashing.isEntityVisibleFast(21, 0, 44.0, 72.0, 8.0, 45.0, 73.0, 9.0, 0, 1L);
            final AtomicReference<Boolean> drainResult = new AtomicReference<Boolean>();
            Thread drainer = new Thread(new Runnable() {
                @Override
                public void run() {
                    try {
                        // This timeout never expires, so only noticing the dead worker can end the wait.
                        drainResult.set(Boolean.valueOf(crashing.awaitDrain(Long.MAX_VALUE)));
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                    }
                }
            });
            drainer.setDaemon(true);
            drainer.start();
            allowCrash.countDown();
            drainer.join(30_000L);
            checkEq(Boolean.FALSE, drainResult.get(), "awaitDrain reports false once the worker died before the second job");
        } finally {
            allowCrash.countDown();
            crashing.shutdown(2_000L);
            Thread.setDefaultUncaughtExceptionHandler(prevUeh);
        }

        // 4. shutdown interrupts blocked worker even when the calling thread is interrupted.
        final CountDownLatch blockEntered = new CountDownLatch(1);
        final AtomicBoolean workerInterrupted = new AtomicBoolean(false);
        final CountDownLatch releaseBlock = new CountDownLatch(1);
        VesselCullBridge blocking = new VesselCullBridge();
        try {
            blocking.setOpacityLookup(new ChunkOpacityLookup() {
                @Override
                public int isOpaque(int x, int y, int z) {
                    blockEntered.countDown();
                    try {
                        releaseBlock.await(5L, TimeUnit.SECONDS);
                    } catch (InterruptedException e) {
                        workerInterrupted.set(true);
                        Thread.currentThread().interrupt();
                    }
                    return 0;
                }
            });
            blocking.updateCamera(0, 8.0, 72.0, 8.0);
            blocking.isEntityVisibleFast(30, 0, 40.0, 72.0, 8.0, 41.0, 73.0, 9.0, 0, 1L);
            check(blockEntered.await(2L, TimeUnit.SECONDS), "blocking job entered");
            Thread.currentThread().interrupt();
            blocking.shutdown(5_000L);
            check(Thread.interrupted(), "shutdown preserved caller interrupt status");
            long waitDeadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(2L);
            while (!workerInterrupted.get() && System.nanoTime() < waitDeadline) {
                Thread.sleep(5L);
            }
            check(workerInterrupted.get(), "interrupted shutdown still interrupted worker thread");
        } finally {
            releaseBlock.countDown();
            blocking.shutdown(2_000L);
        }
    }

    private static void testClassfileJava8() throws Exception {
        String[] classes = new String[] {
            "com/marrow/hostcore/VesselCullBridge.class",
            "com/marrow/hostcore/VesselCullBridge$SectionVisBitset.class",
            "com/marrow/hostcore/VesselCullBridge$ChunkOpacityLookup.class",
            "com/marrow/hostcore/VesselCullBridge$ChunkIngestOpacityLookup.class",
            "com/marrow/hostcore/VesselCullBridge$DdaRaycaster.class",
            "com/marrow/hostcore/VesselCullBridge$AsyncOcclusionCache.class",
            "com/marrow/hostcore/VesselCullBridge$CullBridgeStats.class"
        };
        ClassLoader cl = VesselCullBridge.class.getClassLoader();
        for (int i = 0; i < classes.length; i++) {
            String res = classes[i];
            try (InputStream in = cl.getResourceAsStream(res)) {
                check(in != null, "class resource present: " + res);
                if (in == null) {
                    continue;
                }
                DataInputStream dis = new DataInputStream(in);
                int magic = dis.readInt();
                dis.readUnsignedShort(); // minor
                int major = dis.readUnsignedShort();
                checkEq(Integer.valueOf(0xCAFEBABE), Integer.valueOf(magic), "CAFEBABE: " + res);
                checkEq(Integer.valueOf(52), Integer.valueOf(major), "Java 8 major 52: " + res);
            }
        }
    }

    private static void testConstantsAndKeyDisjointness() {
        checkEq(
            Integer.valueOf(VesselPatchHooks.CULL_FLAG_GLOWING),
            Integer.valueOf(VesselCullBridge.CULL_FLAG_GLOWING),
            "CULL_FLAG_GLOWING parity"
        );
        checkEq(
            Integer.valueOf(VesselPatchHooks.CULL_FLAG_BEACON),
            Integer.valueOf(VesselCullBridge.CULL_FLAG_BEACON),
            "CULL_FLAG_BEACON parity"
        );
        checkEq(
            Integer.valueOf(VesselPatchHooks.CULL_FLAG_BOSS),
            Integer.valueOf(VesselCullBridge.CULL_FLAG_BOSS),
            "CULL_FLAG_BOSS parity"
        );
        checkEq(
            Integer.valueOf(VesselPatchHooks.CULL_FLAG_ALWAYS_VISIBLE),
            Integer.valueOf(VesselCullBridge.CULL_FLAG_ALWAYS_VISIBLE),
            "CULL_FLAG_ALWAYS_VISIBLE parity"
        );
        checkEq(
            Integer.valueOf(VesselPatchHooks.CULL_FLAG_END_PORTAL),
            Integer.valueOf(VesselCullBridge.CULL_FLAG_END_PORTAL),
            "CULL_FLAG_END_PORTAL parity"
        );
        check(
            (VesselCullBridge.entityKey(-1) & 0x8000_0000_0000_0000L) == 0L,
            "entityKey clears bit 63 for negative int"
        );
        check(
            (VesselCullBridge.blockEntityKey(0, 0, 0) & 0x8000_0000_0000_0000L) != 0L,
            "blockEntityKey sets bit 63"
        );
        check(
            VesselCullBridge.entityKey(0) != VesselCullBridge.blockEntityKey(0, 0, 0),
            "entityKey and blockEntityKey disjoint at origin"
        );
        check(
            VesselCullBridge.blockEntityKey(-123456, -64, 987654)
                != VesselCullBridge.blockEntityKey(-123456, -63, 987654),
            "blockEntityKey distinguishes adjacent negative Y"
        );
    }

    private static void testSectionVisBitsetStrideAndFailOpen() {
        SectionVisBitset vis = new SectionVisBitset();
        check(!vis.hasSnapshot(), "initially empty");
        check(vis.isSectionVisible(0, 0, 0, 0), "empty bitset fails open");
        check(vis.isAnySectionVisible(0, -1, -1, -1, 1, 1, 1), "empty AABB query fails open");

        int ox = -3;
        int oy = -4;
        int oz = 5;
        int sxSize = 7;
        int sySize = 5;
        int szSize = 6;
        int words = SectionVisBitset.requiredWords(sxSize, sySize, szSize);
        checkEq(
            Integer.valueOf(VesselPatchHooks.requiredVisibleGridWords(sxSize, sySize, szSize)),
            Integer.valueOf(words),
            "requiredWords parity with VesselPatchHooks"
        );

        long[] bits = new long[words];
        for (int ly = 0; ly < sySize; ly++) {
            for (int lz = 0; lz < szSize; lz++) {
                for (int lx = 0; lx < sxSize; lx++) {
                    int wx = ox + lx;
                    int wy = oy + ly;
                    int wz = oz + lz;
                    int expectedSlot = (ly * szSize + lz) * sxSize + lx;
                    int bridgeSlot = SectionVisBitset.slot(
                        ox, oy, oz, sxSize, sySize, szSize, wx, wy, wz
                    );
                    int hookSlot = VesselPatchHooks.sectionGridSlot(
                        ox, oy, oz, sxSize, sySize, szSize, wx, wy, wz
                    );
                    checkEq(Integer.valueOf(expectedSlot), Integer.valueOf(bridgeSlot), "slot formula");
                    checkEq(Integer.valueOf(hookSlot), Integer.valueOf(bridgeSlot), "slot parity");
                    if (((lx * 3 + ly * 5 + lz * 7) & 1) == 0) {
                        bits[bridgeSlot >>> 6] |= 1L << (bridgeSlot & 63);
                    }
                }
            }
        }

        check(vis.publish(0, ox, oy, oz, sxSize, sySize, szSize, bits), "publish succeeds");
        check(vis.hasSnapshot(), "hasSnapshot true after publish");

        // Mutating caller's array after publish must not affect the published snapshot.
        bits[0] = ~bits[0];

        for (int ly = 0; ly < sySize; ly++) {
            for (int lz = 0; lz < szSize; lz++) {
                for (int lx = 0; lx < sxSize; lx++) {
                    boolean expected = ((lx * 3 + ly * 5 + lz * 7) & 1) == 0;
                    boolean actual = vis.isSectionVisible(0, ox + lx, oy + ly, oz + lz);
                    if (expected != actual) {
                        fail("bit mismatch at local (" + lx + "," + ly + "," + lz + ")");
                    }
                }
            }
        }
        passed++;

        // Dim mismatch fails open.
        check(vis.isSectionVisible(1, ox, oy, oz), "dim mismatch fails open");
        check(vis.isSectionVisible(-1, ox + 1, oy, oz), "negative dim mismatch fails open");

        // Out-of-bounds fails open, including int extremes.
        check(vis.isSectionVisible(0, ox - 1, oy, oz), "OOB minX-1 fails open");
        check(vis.isSectionVisible(0, ox + sxSize, oy, oz), "OOB maxX fails open");
        check(vis.isSectionVisible(0, ox, oy - 1, oz), "OOB minY-1 fails open");
        check(vis.isSectionVisible(0, ox, oy + sySize, oz), "OOB maxY fails open");
        check(vis.isSectionVisible(0, ox, oy, oz - 1), "OOB minZ-1 fails open");
        check(vis.isSectionVisible(0, ox, oy, oz + szSize), "OOB maxZ fails open");
        check(
            vis.isSectionVisible(0, Integer.MIN_VALUE, Integer.MAX_VALUE, Integer.MIN_VALUE),
            "OOB int extremes fail open"
        );

        // Oversized (> 8 sections) and inverted box fail open.
        long[] allZero = new long[words];
        check(vis.publish(0, ox, oy, oz, sxSize, sySize, szSize, allZero), "publish allZero");
        check(!vis.isAnySectionVisible(0, ox, oy, oz, ox + 1, oy + 1, oz + 1), "2x2x2=8 hidden");
        check(vis.isAnySectionVisible(0, ox, oy, oz, ox + 2, oy + 1, oz + 1), "3x2x2=12 fails open");
        check(vis.isAnySectionVisible(0, ox + 1, oy, oz, ox, oy, oz), "inverted fails open");

        // Invalid publish clears snapshot and fails open.
        check(!vis.publish(0, ox, oy, oz, sxSize, sySize, szSize, null), "null bits rejected");
        check(!vis.hasSnapshot(), "cleared after null publish");
        check(vis.isSectionVisible(0, ox, oy, oz), "fails open after invalid publish");
        check(!vis.publish(0, 0, 0, 0, 0, 1, 1, allZero), "zero size rejected");
        check(!vis.publish(0, 0, 0, 0, 200, 200, 200, allZero), "overflow volume rejected");
        check(!vis.publish(0, ox, oy, oz, sxSize, sySize, szSize, new long[1]), "short array rejected");
    }

    private static void testSectionVisBitsetOffHeapAndPatchHooksSync() {
        VesselPatchHooks.resetForTest();
        VesselCullBridge bridge = new VesselCullBridge();
        try {
            int ox = 0;
            int oy = 0;
            int oz = 0;
            int dx = 4;
            int dy = 4;
            int dz = 4;
            int words = SectionVisBitset.requiredWords(dx, dy, dz);
            checkEq(Integer.valueOf(1), Integer.valueOf(words), "4x4x4 fits in 1 word");

            // Make only section (0, 2, 0) visible; section (2, 2, 0) is hidden.
            int visSlot = SectionVisBitset.slot(ox, oy, oz, dx, dy, dz, 0, 2, 0);
            int hidSlot = SectionVisBitset.slot(ox, oy, oz, dx, dy, dz, 2, 2, 0);
            long packed = 1L << visSlot;

            ByteBufferOffHeapRegion region = new ByteBufferOffHeapRegion(
                VesselCullBridge.OFFHEAP_HEADER_BYTES + words * 8 + 16
            );
            long base = 8L; // 8-byte aligned for loadLongAcquire path
            region.putInt(base + VesselCullBridge.OFFHEAP_OFF_FRAME_EPOCH, 42);
            region.putInt(base + VesselCullBridge.OFFHEAP_OFF_MIN_SX, ox);
            region.putInt(base + VesselCullBridge.OFFHEAP_OFF_MIN_SY, oy);
            region.putInt(base + VesselCullBridge.OFFHEAP_OFF_MIN_SZ, oz);
            region.putInt(base + VesselCullBridge.OFFHEAP_OFF_DIM_X, dx);
            region.putInt(base + VesselCullBridge.OFFHEAP_OFF_DIM_Y, dy);
            region.putInt(base + VesselCullBridge.OFFHEAP_OFF_DIM_Z, dz);
            region.putInt(base + VesselCullBridge.OFFHEAP_OFF_WORLD_EDIT_GEN, 7);
            region.putLong(base + VesselCullBridge.OFFHEAP_OFF_BITS, packed);

            check(bridge.sectionVis().publishFromOffHeap(0, region, base), "off-heap aligned publish");
            checkEq(Integer.valueOf(42), Integer.valueOf(bridge.sectionVis().frameEpoch()), "epoch");
            checkEq(Integer.valueOf(7), Integer.valueOf(bridge.sectionVis().worldEditGen()), "editGen");
            check(bridge.isSectionVisible(0, 0, 2, 0), "visible section bit=1");
            check(!bridge.isSectionVisible(0, 2, 2, 0), "hidden section bit=0");

            // Sync into VesselPatchHooks and verify end-to-end entity culling parity.
            check(bridge.syncToPatchHooks(), "syncToPatchHooks returns true");
            check(VesselPatchHooks.hasVisibleSectionGrid(), "VesselPatchHooks grid populated");
            VesselPatchHooks.setEnabled(true);
            VesselPatchHooks.setFeatureMask(
                VesselPatchHooks.MASK_ENTITY_CULL | VesselPatchHooks.MASK_CAVE_GRAPH
            );
            // Look toward +X (yaw = -90 deg in Minecraft coords).
            VesselPatchHooks.beginFrame(
                0, 4.0d, 36.0d, 4.0d, -90.0f, 0.0f, 90.0f, 1.0f, 0.05f, 256.0f, 1L
            );
            check(
                !VesselPatchHooks.shouldRenderEntity(
                    34.0d, 35.0d, 3.0d, 35.0d, 37.0d, 5.0d, VesselPatchHooks.CULL_FLAG_NONE
                ),
                "VesselPatchHooks culls entity in hidden section (2,2,0)"
            );

            // Subsequent double-buffer flips on bridge must NOT mutate VesselPatchHooks' copy.
            long allVis = ~0L;
            long[] allVisArr = new long[] { allVis };
            check(bridge.sectionVis().publish(0, ox, oy, oz, dx, dy, dz, allVisArr), "flip 1");
            check(bridge.sectionVis().publish(0, ox, oy, oz, dx, dy, dz, allVisArr), "flip 2");
            check(bridge.isSectionVisible(0, 2, 2, 0), "bridge updated to visible");
            check(
                !VesselPatchHooks.shouldRenderEntity(
                    34.0d, 35.0d, 3.0d, 35.0d, 37.0d, 5.0d, VesselPatchHooks.CULL_FLAG_NONE
                ),
                "VesselPatchHooks retains immutable snapshot across 2 flips"
            );

            // Re-sync makes it visible again in VesselPatchHooks.
            check(bridge.syncToPatchHooks(), "re-sync succeeds");
            check(
                VesselPatchHooks.shouldRenderEntity(
                    34.0d, 35.0d, 3.0d, 35.0d, 37.0d, 5.0d, VesselPatchHooks.CULL_FLAG_NONE
                ),
                "VesselPatchHooks sees updated snapshot after sync"
            );

            // Unaligned off-heap base offset (4 bytes) also succeeds cleanly.
            long unaligned = 4L;
            region.putInt(unaligned + VesselCullBridge.OFFHEAP_OFF_FRAME_EPOCH, 99);
            region.putInt(unaligned + VesselCullBridge.OFFHEAP_OFF_MIN_SX, ox);
            region.putInt(unaligned + VesselCullBridge.OFFHEAP_OFF_MIN_SY, oy);
            region.putInt(unaligned + VesselCullBridge.OFFHEAP_OFF_MIN_SZ, oz);
            region.putInt(unaligned + VesselCullBridge.OFFHEAP_OFF_DIM_X, dx);
            region.putInt(unaligned + VesselCullBridge.OFFHEAP_OFF_DIM_Y, dy);
            region.putInt(unaligned + VesselCullBridge.OFFHEAP_OFF_DIM_Z, dz);
            region.putInt(unaligned + VesselCullBridge.OFFHEAP_OFF_WORLD_EDIT_GEN, 11);
            region.putLong(unaligned + VesselCullBridge.OFFHEAP_OFF_BITS, 1L << hidSlot);
            check(
                bridge.sectionVis().publishFromOffHeap(0, region, unaligned),
                "off-heap unaligned publish"
            );
            check(bridge.isSectionVisible(0, 2, 2, 0), "unaligned hidSlot visible");
            check(!bridge.isSectionVisible(0, 0, 2, 0), "unaligned visSlot hidden");

            // Truncated off-heap region fails open and clears snapshot.
            check(
                !bridge.sectionVis().publishFromOffHeap(0, region, region.byteSize() - 16L),
                "truncated header rejected"
            );
            check(!bridge.sectionVis().hasSnapshot(), "truncated header clears snapshot");
            check(!bridge.syncToPatchHooks(), "sync clears VesselPatchHooks when empty");
            check(!VesselPatchHooks.hasVisibleSectionGrid(), "VesselPatchHooks grid cleared");
        } finally {
            bridge.shutdown();
            VesselPatchHooks.resetForTest();
        }
    }

    private static void testDdaRaycasterCoreCases() {
        double camX = 0.5d;
        double camY = 65.5d;
        double camZ = 0.5d;
        double minX = 10.0d;
        double minY = 64.0d;
        double minZ = 0.2d;
        double maxX = 10.6d;
        double maxY = 65.8d;
        double maxZ = 0.8d;

        // Open air -> visible with 1-ray early-out!
        ChunkOpacityLookup air = (bx, by, bz) -> VesselCullBridge.OPACITY_TRANSPARENT;
        int openPacked = DdaRaycaster.traceAabbPacked(
            air, camX, camY, camZ, minX, minY, minZ, maxX, maxY, maxZ,
            VesselCullBridge.DEFAULT_AABB_PAD, 128
        );
        check(DdaRaycaster.isVisibleResult(openPacked), "open air visible");
        checkEq(
            Integer.valueOf(1),
            Integer.valueOf(DdaRaycaster.raysCastFromResult(openPacked)),
            "open air exits on 1st ray"
        );

        // Solid stone wall at x = 5 completely blocking entity -> occluded with all 9 rays!
        ChunkOpacityLookup stoneWall = (bx, by, bz) ->
            bx == 5 ? VesselCullBridge.OPACITY_OPAQUE : VesselCullBridge.OPACITY_TRANSPARENT;
        int wallPacked = DdaRaycaster.traceAabbPacked(
            stoneWall, camX, camY, camZ, minX, minY, minZ, maxX, maxY, maxZ,
            VesselCullBridge.DEFAULT_AABB_PAD, 128
        );
        check(!DdaRaycaster.isVisibleResult(wallPacked), "solid stone wall occluded");
        checkEq(
            Integer.valueOf(9),
            Integer.valueOf(DdaRaycaster.raysCastFromResult(wallPacked)),
            "solid stone wall casts all 9 rays"
        );

        // Glass wall (0) -> visible on 1st ray.
        ChunkOpacityLookup glassWall = (bx, by, bz) ->
            bx == 5 ? VesselCullBridge.OPACITY_TRANSPARENT : VesselCullBridge.OPACITY_TRANSPARENT;
        int glassPacked = DdaRaycaster.traceAabbPacked(
            glassWall, camX, camY, camZ, minX, minY, minZ, maxX, maxY, maxZ,
            VesselCullBridge.DEFAULT_AABB_PAD, 128
        );
        check(DdaRaycaster.isVisibleResult(glassPacked), "glass wall visible");
        checkEq(Integer.valueOf(1), Integer.valueOf(glassPacked), "glass wall 1 ray");

        // Unloaded chunk (-1) at x = 5 -> fail-open visible.
        ChunkOpacityLookup unloadedWall = (bx, by, bz) ->
            bx == 5 ? VesselCullBridge.OPACITY_UNKNOWN : VesselCullBridge.OPACITY_TRANSPARENT;
        check(
            DdaRaycaster.isAabbVisible(
                unloadedWall, camX, camY, camZ, minX, minY, minZ, maxX, maxY, maxZ, 128
            ),
            "unloaded chunk wall (-1) fails open visible"
        );

        // Unloaded voxel (-1) in front of solid stone wall (1) -> still fail-open visible!
        ChunkOpacityLookup unloadedThenWall = (bx, by, bz) -> {
            if (bx == 3) {
                return VesselCullBridge.OPACITY_UNKNOWN;
            }
            if (bx == 5) {
                return VesselCullBridge.OPACITY_OPAQUE;
            }
            return VesselCullBridge.OPACITY_TRANSPARENT;
        };
        check(
            DdaRaycaster.isAabbVisible(
                unloadedThenWall, camX, camY, camZ, minX, minY, minZ, maxX, maxY, maxZ, 128
            ),
            "unloaded voxel ahead of stone wall fails open visible"
        );

        // Standalone DdaRaycaster instance counter tracks rays accurately.
        DdaRaycaster rc = new DdaRaycaster();
        check(!rc.isAabbVisible(stoneWall, camX, camY, camZ, minX, minY, minZ, maxX, maxY, maxZ),
            "instance stoneWall occluded");
        check(rc.isAabbVisible(air, camX, camY, camZ, minX, minY, minZ, maxX, maxY, maxZ),
            "instance air visible");
        checkEq(Long.valueOf(10L), Long.valueOf(rc.totalRaysCast()), "instance totalRaysCast = 9+1");
    }

    private static void testDdaRaycasterPinholePadAndNegativeCoords() {
        // Camera at (0.5, 64.5, 0.5), entity [10.0, 64.0, 0.0]..[10.8, 72.0, 8.0].
        // Center ray crosses x=5 at (5, 66, 2) (blocked).
        // Near-top-right corner (9.9375, 72.0625, 8.0625) crosses x=5 strictly inside (5, 68, 4).
        double camX = 0.5d;
        double camY = 64.5d;
        double camZ = 0.5d;
        double minX = 10.0d;
        double minY = 64.0d;
        double minZ = 0.0d;
        double maxX = 10.8d;
        double maxY = 72.0d;
        double maxZ = 8.0d;

        ChunkOpacityLookup solid = (bx, by, bz) ->
            bx == 5 ? VesselCullBridge.OPACITY_OPAQUE : VesselCullBridge.OPACITY_TRANSPARENT;
        checkEq(
            Integer.valueOf(-9),
            Integer.valueOf(DdaRaycaster.traceAabbPacked(
                solid, camX, camY, camZ, minX, minY, minZ, maxX, maxY, maxZ,
                VesselCullBridge.DEFAULT_AABB_PAD, 128
            )),
            "solid wall blocks wide/tall entity (all 9 rays)"
        );

        ChunkOpacityLookup pinhole = (bx, by, bz) -> {
            if (bx != 5) {
                return VesselCullBridge.OPACITY_TRANSPARENT;
            }
            if (by == 68 && bz == 4) {
                return VesselCullBridge.OPACITY_TRANSPARENT;
            }
            return VesselCullBridge.OPACITY_OPAQUE;
        };
        int pinholePacked = DdaRaycaster.traceAabbPacked(
            pinhole, camX, camY, camZ, minX, minY, minZ, maxX, maxY, maxZ,
            VesselCullBridge.DEFAULT_AABB_PAD, 128
        );
        check(DdaRaycaster.isVisibleResult(pinholePacked), "1-block corner pinhole visible");
        check(
            pinholePacked > 1 && pinholePacked <= 9,
            "1-block corner pinhole missed center ray and succeeded on corner ray: " + pinholePacked
        );

        // 0.0625 pad expands flush box just past an integer boundary to catch a pinhole.
        // Camera at (0.5, 64.5, 0.5), entity flush [9.95, 64.1, 0.1]..[10.5, 64.99, 0.9].
        // With pad=0.0625, pMaxY = 65.0525 so near-top corner hits voxel y=65 while unpadded stays y=64.
        ChunkOpacityLookup upperSlit = (bx, by, bz) -> {
            if (bx == 9) {
                return by >= 65 ? VesselCullBridge.OPACITY_TRANSPARENT : VesselCullBridge.OPACITY_OPAQUE;
            }
            return VesselCullBridge.OPACITY_TRANSPARENT;
        };
        check(
            DdaRaycaster.traceAabbPacked(
                upperSlit, 0.5d, 64.5d, 0.5d, 11.0d, 64.1d, 0.1d, 11.5d, 64.99d, 0.9d, 0.0625d, 128
            ) < 0,
            "pad=0.0625 still occluded when slit is above trajectory at x=9"
        );
        // Move pinhole to x=10 where corner ray to (10.9375, 65.0525, 0.9625) is already in y=65
        // while unpadded (11.0, 64.99, 0.9) is strictly below y=65.
        ChunkOpacityLookup slitAt10 = (bx, by, bz) -> {
            if (bx == 10) {
                return by == 65 ? VesselCullBridge.OPACITY_TRANSPARENT : VesselCullBridge.OPACITY_OPAQUE;
            }
            return VesselCullBridge.OPACITY_TRANSPARENT;
        };
        check(
            !DdaRaycaster.isVisibleResult(DdaRaycaster.traceAabbPacked(
                slitAt10, 0.5d, 64.95d, 0.5d, 12.0d, 64.1d, 0.1d, 12.5d, 64.99d, 0.9d, 0.0d, 128
            )),
            "unpadded box blocked at x=10"
        );
        check(
            DdaRaycaster.isVisibleResult(DdaRaycaster.traceAabbPacked(
                slitAt10, 0.5d, 64.95d, 0.5d, 12.0d, 64.1d, 0.1d, 12.5d, 64.99d, 0.9d, 0.0625d, 128
            )),
            "0.0625 padded box catches slit at x=10"
        );

        // Negative world coordinates.
        ChunkOpacityLookup negWall = (bx, by, bz) ->
            bx == -18 ? VesselCullBridge.OPACITY_OPAQUE : VesselCullBridge.OPACITY_TRANSPARENT;
        checkEq(
            Integer.valueOf(-9),
            Integer.valueOf(DdaRaycaster.traceAabbPacked(
                negWall, -10.5d, -32.5d, -10.5d, -25.8d, -33.0d, -10.8d, -25.2d, -31.2d, -10.2d,
                0.0625d, 128
            )),
            "negative coordinates occluded by wall at x=-18"
        );

        // Simultaneous diagonal edge tie skips axis-order false cull.
        ChunkOpacityLookup diagonalChecker = (bx, by, bz) ->
            ((bx == 1 && by == 0 && bz == 0) || (bx == 0 && by == 1 && bz == 0))
                ? VesselCullBridge.OPACITY_OPAQUE
                : VesselCullBridge.OPACITY_TRANSPARENT;
        check(
            DdaRaycaster.isRayVisible(diagonalChecker, 0.5d, 0.5d, 0.5d, 3.5d, 3.5d, 0.5d, 128),
            "diagonal tie fails open"
        );
    }

    private static void testDdaRaycasterFailureAndEdgeCases() {
        ChunkOpacityLookup wall = (bx, by, bz) ->
            bx == 20 ? VesselCullBridge.OPACITY_OPAQUE : VesselCullBridge.OPACITY_TRANSPARENT;

        // NaN / Infinity / inverted bounds / null lookup / maxSteps <= 0 fail open with 0 rays.
        checkEq(Integer.valueOf(0), Integer.valueOf(DdaRaycaster.traceAabbPacked(
            wall, Double.NaN, 65.0d, 0.5d, 30.0d, 64.0d, 0.0d, 31.0d, 66.0d, 1.0d, 0.0625d, 128
        )), "NaN camX fails open");
        checkEq(Integer.valueOf(0), Integer.valueOf(DdaRaycaster.traceAabbPacked(
            wall, 0.5d, 65.0d, 0.5d, 30.0d, Double.POSITIVE_INFINITY, 0.0d, 31.0d, 66.0d, 1.0d, 0.0625d, 128
        )), "+Inf minY fails open");
        checkEq(Integer.valueOf(0), Integer.valueOf(DdaRaycaster.traceAabbPacked(
            wall, 0.5d, 65.0d, 0.5d, 31.0d, 64.0d, 0.0d, 30.0d, 66.0d, 1.0d, 0.0625d, 128
        )), "inverted AABB fails open");
        checkEq(Integer.valueOf(0), Integer.valueOf(DdaRaycaster.traceAabbPacked(
            null, 0.5d, 65.0d, 0.5d, 30.0d, 64.0d, 0.0d, 31.0d, 66.0d, 1.0d, 0.0625d, 128
        )), "null lookup fails open");
        checkEq(Integer.valueOf(0), Integer.valueOf(DdaRaycaster.traceAabbPacked(
            wall, 0.5d, 65.0d, 0.5d, 30.0d, 64.0d, 0.0d, 31.0d, 66.0d, 1.0d, 0.0625d, 0
        )), "maxSteps=0 fails open");

        // maxSteps exceeded before reaching wall at x=20 -> fail-open visible.
        check(
            DdaRaycaster.isAabbVisible(
                wall, 0.5d, 65.0d, 0.5d, 30.0d, 64.0d, 0.0d, 31.0d, 66.0d, 1.0d, 5
            ),
            "maxSteps=5 exceeded before wall fails open"
        );
        check(
            !DdaRaycaster.isAabbVisible(
                wall, 0.5d, 65.0d, 0.5d, 30.0d, 64.0d, 0.0d, 31.0d, 66.0d, 1.0d, 30
            ),
            "maxSteps=30 reaches wall at x=20 and occludes"
        );

        // Hard cap at 128 steps: wall at x=200 must fail open even when caller passes 500.
        ChunkOpacityLookup farWall = (bx, by, bz) ->
            bx == 200 ? VesselCullBridge.OPACITY_OPAQUE : VesselCullBridge.OPACITY_TRANSPARENT;
        check(
            DdaRaycaster.isAabbVisible(
                farWall, 0.5d, 65.0d, 0.5d, 210.0d, 64.0d, 0.0d, 211.0d, 66.0d, 1.0d, 500
            ),
            "maxSteps clamped to 128 fails open before wall at x=200"
        );

        // Camera inside padded AABB returns 0 (visible, 0 rays).
        checkEq(Integer.valueOf(0), Integer.valueOf(DdaRaycaster.traceAabbPacked(
            wall, 10.5d, 65.0d, 0.5d, 10.0d, 64.0d, 0.0d, 11.0d, 66.0d, 1.0d, 0.0625d, 128
        )), "camera inside AABB fails open");
    }

    private static void testAsyncOcclusionExemptAndProximityAndSize() {
        ChunkOpacityLookup allSolid = (bx, by, bz) -> VesselCullBridge.OPACITY_OPAQUE;
        VesselCullBridge bridge = new VesselCullBridge(allSolid);
        try {
            bridge.updateCamera(0, 1.5d, 65.0d, 1.5d);
            // Publish all-hidden SectionVisBitset covering [0..4) x [0..8) x [0..4).
            bridge.sectionVis().publish(0, 0, 0, 0, 4, 8, 4, new long[2]);

            int[] exemptFlags = new int[] {
                VesselCullBridge.CULL_FLAG_BEACON,
                VesselCullBridge.CULL_FLAG_END_PORTAL,
                VesselCullBridge.CULL_FLAG_BOSS,
                VesselCullBridge.CULL_FLAG_GLOWING,
                VesselCullBridge.CULL_FLAG_ALWAYS_VISIBLE,
                VesselCullBridge.CULL_FLAG_SHOULD_RENDER_OFF_SCREEN,
                VesselCullBridge.CULL_FLAG_LEASHED
            };
            for (int i = 0; i < exemptFlags.length; i++) {
                check(
                    bridge.isEntityVisibleFast(
                        100 + i, 0, 34.0d, 64.0d, 1.0d, 35.0d, 66.0d, 2.0d, exemptFlags[i], 1L
                    ),
                    "exempt flag visible behind wall and hidden section: " + exemptFlags[i]
                );
            }
            check(
                bridge.isBlockEntityVisibleFast(
                    VesselCullBridge.blockEntityKey(34, 64, 1), 0, 34, 64, 1,
                    true, VesselCullBridge.CULL_FLAG_NONE, 1L
                ),
                "shouldRenderOffScreen=true block entity visible"
            );

            // Same section (0, 4, 0), distance > 2 blocks -> visible.
            check(
                bridge.isEntityVisibleFast(
                    200, 0, 12.0d, 64.0d, 1.0d, 12.6d, 65.8d, 1.6d, 0, 1L
                ),
                "same section entity visible"
            );

            // Cross-section immediate proximity (<= 2.0 blocks) -> visible.
            bridge.updateCamera(0, 15.5d, 65.0d, 1.5d);
            check(
                bridge.isEntityVisibleFast(
                    201, 0, 17.0d, 64.5d, 1.0d, 17.6d, 65.5d, 2.0d, 0, 1L
                ),
                "cross-section entity at 1.5 blocks visible"
            );
            // At exact 2.0 blocks -> visible.
            check(
                bridge.isEntityVisibleFast(
                    202, 0, 17.5d, 64.5d, 1.0d, 18.0d, 65.5d, 2.0d, 0, 1L
                ),
                "cross-section entity at 2.0 blocks visible"
            );
            // At 2.5 blocks in hidden section (1, 4, 0) -> culled by Stage 1!
            check(
                !bridge.isEntityVisibleFast(
                    203, 0, 18.0d, 64.5d, 1.0d, 18.6d, 65.5d, 2.0d, 0, 1L
                ),
                "cross-section entity at 2.5 blocks in hidden section culled"
            );

            // Huge AABBs (> 16 on width, height, or depth) -> visible.
            bridge.updateCamera(0, 1.5d, 65.0d, 1.5d);
            check(
                bridge.isEntityVisibleFast(
                    210, 0, 32.0d, 64.0d, 1.0d, 49.0d, 65.0d, 2.0d, 0, 1L
                ),
                "width > 16 fails open"
            );
            check(
                bridge.isEntityVisibleFast(
                    211, 0, 32.0d, 64.0d, 1.0d, 33.0d, 81.0d, 2.0d, 0, 1L
                ),
                "height > 16 fails open"
            );
            check(
                bridge.isEntityVisibleFast(
                    212, 0, 32.0d, 64.0d, 1.0d, 33.0d, 65.0d, 18.0d, 0, 1L
                ),
                "depth > 16 fails open"
            );

            // Invalid camera dim fails open.
            check(
                bridge.isEntityVisibleFast(
                    213, 1, 34.0d, 64.0d, 1.0d, 35.0d, 66.0d, 2.0d, 0, 1L
                ),
                "dim mismatch vs camera fails open"
            );

            // Disabled bridge returns true without touching stats.
            long before = bridge.stats().fastQueries();
            bridge.setEnabled(false);
            check(
                bridge.isEntityVisibleFast(
                    214, 0, 34.0d, 64.0d, 1.0d, 35.0d, 66.0d, 2.0d, 0, 1L
                ),
                "disabled bridge returns true"
            );
            checkEq(Long.valueOf(before), Long.valueOf(bridge.stats().fastQueries()), "disabled no stats");

            CullBridgeStats st = bridge.stats();
            checkEq(Long.valueOf(1L), Long.valueOf(st.sectionBitsetCulled()), "1 section bitset cull");
            checkEq(Long.valueOf(0L), Long.valueOf(st.asyncJobsRun()), "0 async jobs run");
            check(!bridge.isWorkerAlive(), "worker not spawned when no async job queued");
        } finally {
            bridge.shutdown();
        }
    }

    private static void testAsyncOcclusionStage1BitsetAndOverlap() {
        VesselCullBridge bridge = new VesselCullBridge(null); // no DDA lookup
        try {
            bridge.updateCamera(0, 1.5d, 65.0d, 1.5d);
            long[] bits = new long[SectionVisBitset.requiredWords(4, 8, 4)];
            int sVis = SectionVisBitset.slot(0, 0, 0, 4, 8, 4, 2, 4, 0);
            bits[sVis >>> 6] |= 1L << (sVis & 63);
            bridge.sectionVis().publish(0, 0, 0, 0, 4, 8, 4, bits);

            // Entirely inside hidden section (1, 4, 0) -> instant false.
            check(
                !bridge.isEntityVisibleFast(1, 0, 20.0d, 64.0d, 1.0d, 21.0d, 66.0d, 2.0d, 0, 1L),
                "hidden section (1,4,0) culled"
            );
            // Straddling hidden (1, 4, 0) and visible (2, 4, 0) -> visible!
            check(
                bridge.isEntityVisibleFast(2, 0, 31.5d, 64.0d, 1.0d, 32.5d, 66.0d, 2.0d, 0, 1L),
                "straddling hidden+visible stays visible"
            );
            // Straddling two hidden sections (1, 4, 0) and (1, 5, 0) -> culled!
            check(
                !bridge.isEntityVisibleFast(3, 0, 20.0d, 79.5d, 1.0d, 21.0d, 80.5d, 2.0d, 0, 1L),
                "straddling two hidden sections culled"
            );
        } finally {
            bridge.shutdown();
        }
    }

    private static void testAsyncOcclusionLifecycleTtlMoveAndDirty() throws Exception {
        AtomicBoolean wallPresent = new AtomicBoolean(true);
        ChunkOpacityLookup lookup = (bx, by, bz) ->
            (wallPresent.get() && bx == 10)
                ? VesselCullBridge.OPACITY_OPAQUE
                : VesselCullBridge.OPACITY_TRANSPARENT;

        VesselCullBridge bridge = new VesselCullBridge(lookup);
        try {
            bridge.updateCamera(0, 1.5d, 65.0d, 1.5d);
            // Entity in section (1, 4, 0), behind wall at x = 10 (section 0, 4, 0).
            int eid = 77;
            double minX = 20.0d;
            double minY = 64.0d;
            double minZ = 1.0d;
            double maxX = 20.6d;
            double maxY = 65.8d;
            double maxZ = 1.6d;

            // First query: cache miss -> fail-open visible, queues async job.
            check(
                bridge.isEntityVisibleFast(eid, 0, minX, minY, minZ, maxX, maxY, maxZ, 0, 10L),
                "initial query fails open true"
            );
            check(bridge.awaitDrain(3_000L), "worker drained within timeout");
            check(bridge.isWorkerAlive(), "daemon worker is alive after enqueue");

            // Within TTL (default 4 ticks: 10, 11, 12, 13): cached occluded!
            check(
                !bridge.isEntityVisibleFast(eid, 0, minX, minY, minZ, maxX, maxY, maxZ, 0, 10L),
                "tick 10 cached occluded"
            );
            check(
                !bridge.isEntityVisibleFast(eid, 0, minX, minY, minZ, maxX, maxY, maxZ, 0, 13L),
                "tick 13 cached occluded (age 3 < 4)"
            );
            CullBridgeStats st = bridge.stats();
            checkEq(Long.valueOf(1L), Long.valueOf(st.asyncJobsRun()), "1 async job run");
            checkEq(Long.valueOf(1L), Long.valueOf(st.ddaCulled()), "1 ddaCulled");
            checkEq(Long.valueOf(9L), Long.valueOf(st.raysCast()), "9 raysCast on occluded");
            checkEq(Long.valueOf(2L), Long.valueOf(st.cacheHits()), "2 cacheHits");

            // Distant dirty section (0, 4, 20) does NOT invalidate the cached entry.
            bridge.onSectionDirty(0, 0, 4, 20);
            check(
                !bridge.isEntityVisibleFast(eid, 0, minX, minY, minZ, maxX, maxY, maxZ, 0, 13L),
                "distant onSectionDirty keeps cached occluded"
            );

            // Different dimension dirty section at wall does NOT invalidate dim 0.
            bridge.onSectionDirty(1, 0, 4, 0);
            check(
                !bridge.isEntityVisibleFast(eid, 0, minX, minY, minZ, maxX, maxY, maxZ, 0, 13L),
                "other-dim onSectionDirty keeps cached occluded"
            );

            // Dirty section at the wall (0, 4, 0) immediately invalidates back to visible!
            wallPresent.set(false);
            bridge.onSectionDirty(0, 0, 4, 0);
            check(
                bridge.isEntityVisibleFast(eid, 0, minX, minY, minZ, maxX, maxY, maxZ, 0, 13L),
                "nearby onSectionDirty invalidates back to visible immediately"
            );
            check(bridge.awaitDrain(3_000L), "worker drained after wall removal");
            checkEq(Long.valueOf(1L), Long.valueOf(bridge.stats().ddaVisible()), "1 ddaVisible");
            checkEq(Long.valueOf(10L), Long.valueOf(bridge.stats().raysCast()), "9 + 1 = 10 raysCast");

            // Rebuild wall and verify TTL expiry at tick 13 + 4 = 17 re-evaluates to occluded.
            wallPresent.set(true);
            check(
                bridge.isEntityVisibleFast(eid, 0, minX, minY, minZ, maxX, maxY, maxZ, 0, 17L),
                "tick 17 expires TTL and fails open"
            );
            check(bridge.awaitDrain(3_000L), "worker drained after TTL expiry");
            check(
                !bridge.isEntityVisibleFast(eid, 0, minX, minY, minZ, maxX, maxY, maxZ, 0, 18L),
                "tick 18 cached occluded again"
            );

            // Moving entity > 0.5 blocks invalidates cached entry immediately.
            check(
                bridge.isEntityVisibleFast(
                    eid, 0, minX + 1.0d, minY, minZ, maxX + 1.0d, maxY, maxZ, 0, 18L
                ),
                "entity movement > 0.5 blocks invalidates cache"
            );
            check(bridge.awaitDrain(3_000L), "worker drained after move");

            // Small camera nudge (0.1 blocks <= 0.5) keeps cache valid.
            check(
                !bridge.isEntityVisibleFast(
                    eid, 0, minX + 1.0d, minY, minZ, maxX + 1.0d, maxY, maxZ, 0, 18L
                ),
                "moved entity re-cached occluded"
            );
            bridge.updateCamera(0, 1.6d, 65.0d, 1.5d);
            check(
                !bridge.isEntityVisibleFast(
                    eid, 0, minX + 1.0d, minY, minZ, maxX + 1.0d, maxY, maxZ, 0, 18L
                ),
                "small camera nudge preserves cache"
            );

            // Larger camera move (> 0.5 blocks) bumps generation and invalidates cache.
            bridge.updateCamera(0, 2.5d, 65.0d, 1.5d);
            check(
                bridge.isEntityVisibleFast(
                    eid, 0, minX + 1.0d, minY, minZ, maxX + 1.0d, maxY, maxZ, 0, 18L
                ),
                "camera move > 0.5 bumps generation and invalidates cache"
            );
            check(bridge.awaitDrain(3_000L), "worker drained after camera move");
            check(bridge.stats().toString().contains("fastQueries="), "stats toString readable");
        } finally {
            bridge.shutdown();
        }
    }

    private static void testAsyncOcclusionStaleInFlightAndWorldUnload() throws Exception {
        CountDownLatch enteredRay = new CountDownLatch(1);
        CountDownLatch releaseRay = new CountDownLatch(1);
        AtomicBoolean pauseOnce = new AtomicBoolean(true);

        ChunkOpacityLookup slowWall = (bx, by, bz) -> {
            if (pauseOnce.compareAndSet(true, false)) {
                enteredRay.countDown();
                try {
                    releaseRay.await(5L, TimeUnit.SECONDS);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
            }
            return bx == 10 ? VesselCullBridge.OPACITY_OPAQUE : VesselCullBridge.OPACITY_TRANSPARENT;
        };

        VesselCullBridge bridge = new VesselCullBridge(slowWall);
        try {
            bridge.updateCamera(0, 1.5d, 65.0d, 1.5d);
            check(
                bridge.isEntityVisibleFast(55, 0, 20.0d, 64.0d, 1.0d, 20.6d, 65.8d, 1.6d, 0, 1L),
                "first query triggers paused worker job"
            );
            check(enteredRay.await(3L, TimeUnit.SECONDS), "worker entered opacity lookup");

            // While worker is mid-ray, dirty the section and bump camera generation.
            bridge.onSectionDirty(0, 0, 4, 0);
            releaseRay.countDown();
            check(bridge.awaitDrain(3_000L), "paused worker finished");

            // Stale occluded result must have been discarded (active entries == 0)!
            checkEq(
                Integer.valueOf(0),
                Integer.valueOf(bridge.cache().activeEntries()),
                "stale in-flight job discarded after onSectionDirty"
            );

            // Cache one entry in dim 0 and one in dim 1, then unload dim 0 only.
            bridge.updateCamera(0, 1.5d, 65.0d, 1.5d);
            bridge.sectionVis().publish(0, 0, 0, 0, 4, 8, 4, new long[2]);
            // Make section (1, 4, 0) visible so dim 0 reaches Stage 2 cache.
            long[] bits = new long[2];
            int s = SectionVisBitset.slot(0, 0, 0, 4, 8, 4, 1, 4, 0);
            bits[s >>> 6] |= 1L << (s & 63);
            bridge.sectionVis().publish(0, 0, 0, 0, 4, 8, 4, bits);

            bridge.isEntityVisibleFast(10, 0, 20.0d, 64.0d, 1.0d, 20.6d, 65.8d, 1.6d, 0, 1L);
            check(bridge.awaitDrain(3_000L), "dim 0 drained");
            check(
                !bridge.isEntityVisibleFast(10, 0, 20.0d, 64.0d, 1.0d, 20.6d, 65.8d, 1.6d, 0, 1L),
                "dim 0 entry cached occluded"
            );

            bridge.updateCamera(1, 1.5d, 65.0d, 1.5d);
            bridge.isEntityVisibleFast(11, 1, 20.0d, 64.0d, 1.0d, 20.6d, 65.8d, 1.6d, 0, 1L);
            check(bridge.awaitDrain(3_000L), "dim 1 drained");
            check(
                !bridge.isEntityVisibleFast(11, 1, 20.0d, 64.0d, 1.0d, 20.6d, 65.8d, 1.6d, 0, 1L),
                "dim 1 entry cached occluded"
            );

            bridge.onWorldUnload(0);
            check(!bridge.sectionVis().hasSnapshot(), "onWorldUnload(0) cleared dim 0 bitset");
            check(
                !bridge.isEntityVisibleFast(11, 1, 20.0d, 64.0d, 1.0d, 20.6d, 65.8d, 1.6d, 0, 1L),
                "onWorldUnload(0) preserved dim 1 cached entry"
            );
            checkEq(
                Integer.valueOf(1),
                Integer.valueOf(bridge.cache().activeEntries()),
                "only dim 1 entry remains active"
            );

            bridge.onWorldUnload(1);
            checkEq(
                Integer.valueOf(0),
                Integer.valueOf(bridge.cache().activeEntries()),
                "onWorldUnload(1) cleared remaining entry"
            );
        } finally {
            releaseRay.countDown();
            bridge.shutdown();
        }
    }

    private static void testAsyncOcclusionLookupExceptionAndEviction() throws Exception {
        // Lookup throwing RuntimeException fails open and records error (never silent).
        ChunkOpacityLookup throwing = (bx, by, bz) -> {
            throw new IllegalStateException("synthetic lookup fault");
        };
        VesselCullBridge errBridge = new VesselCullBridge(throwing);
        try {
            errBridge.updateCamera(0, 1.5d, 65.0d, 1.5d);
            check(
                errBridge.isEntityVisibleFast(1, 0, 20.0d, 64.0d, 1.0d, 20.6d, 65.8d, 1.6d, 0, 1L),
                "throwing lookup initial query visible"
            );
            check(errBridge.awaitDrain(3_000L), "throwing worker drained");
            check(
                errBridge.isEntityVisibleFast(1, 0, 20.0d, 64.0d, 1.0d, 20.6d, 65.8d, 1.6d, 0, 1L),
                "throwing lookup caches fail-open visible"
            );
            checkEq(Long.valueOf(1L), Long.valueOf(errBridge.errorCount()), "errorCount recorded");
            check(errBridge.lastError() instanceof IllegalStateException, "lastError preserved");
        } finally {
            errBridge.shutdown();
        }

        // Bounded eviction on a small 64-slot table with 256 entities.
        AtomicInteger rayCounter = new AtomicInteger();
        ChunkOpacityLookup wall = (bx, by, bz) -> {
            rayCounter.incrementAndGet();
            return bx == 10 ? VesselCullBridge.OPACITY_OPAQUE : VesselCullBridge.OPACITY_TRANSPARENT;
        };
        VesselCullBridge small = new VesselCullBridge(wall, 64, 4L, 128, 512);
        try {
            small.updateCamera(0, 1.5d, 65.0d, 1.5d);
            for (int i = 0; i < 256; i++) {
                small.isEntityVisibleFast(i, 0, 20.0d, 64.0d, 1.0d, 20.6d, 65.8d, 1.6d, 0, 1L);
            }
            check(small.awaitDrain(5_000L), "small table drained 256 jobs");
            check(
                small.cache().activeEntries() <= 64,
                "activeEntries bounded by capacity: " + small.cache().activeEntries()
            );
            check(rayCounter.get() > 0, "worker executed rays");
        } finally {
            small.shutdown();
        }
    }

    private static void testShutdownLeavesZeroDaemonThreads() throws Exception {
        ChunkOpacityLookup wall = (bx, by, bz) ->
            bx == 10 ? VesselCullBridge.OPACITY_OPAQUE : VesselCullBridge.OPACITY_TRANSPARENT;
        VesselCullBridge bridge = new VesselCullBridge(wall);
        bridge.updateCamera(0, 1.5d, 65.0d, 1.5d);
        bridge.isEntityVisibleFast(1, 0, 20.0d, 64.0d, 1.0d, 20.6d, 65.8d, 1.6d, 0, 1L);
        check(bridge.awaitDrain(3_000L), "drained before shutdown");
        check(countLiveCullWorkerThreads() >= 1, "at least 1 worker thread alive before shutdown");

        check(bridge.shutdown(), "first shutdown returns true");
        check(bridge.shutdown(), "second shutdown is idempotent");
        check(bridge.isShutdown(), "isShutdown true");
        check(!bridge.isWorkerAlive(), "isWorkerAlive false");
        checkEq(
            Integer.valueOf(0),
            Integer.valueOf(countLiveCullWorkerThreads()),
            "zero live VesselCull daemon worker threads after shutdown"
        );
    }

    private static void testEnqueueReloadsTailOnCasFailure() throws Exception {
        ChunkOpacityLookup open = (bx, by, bz) -> VesselCullBridge.OPACITY_TRANSPARENT;
        VesselCullBridge bridge = new VesselCullBridge(open);
        final CountDownLatch aReadyBeforeCas = new CountDownLatch(1);
        final CountDownLatch bPausedAfterCas = new CountDownLatch(1);
        final CountDownLatch releaseB = new CountDownLatch(1);
        final AtomicBoolean aOnce = new AtomicBoolean(false);
        final AtomicBoolean bOnce = new AtomicBoolean(false);
        final AtomicBoolean aEnqueued = new AtomicBoolean(false);
        final AtomicBoolean bEnqueued = new AtomicBoolean(false);
        final AsyncOcclusionCache cache = bridge.cache();
        try {
            bridge.updateCamera(0, 1.5d, 65.0d, 1.5d);
            // Warm up worker so ensureWorkerStarted() is complete before installing hooks.
            bridge.isEntityVisibleFast(1, 0, 20.0d, 64.0d, 1.0d, 20.6d, 65.8d, 1.6d, 0, 1L);
            check(bridge.awaitDrain(3_000L), "warmup drained");

            cache.beforeTailCasForTest = new Runnable() {
                @Override
                public void run() {
                    if ("cull-cas-loser".equals(Thread.currentThread().getName())
                        && aOnce.compareAndSet(false, true)) {
                        aReadyBeforeCas.countDown();
                        try {
                            bPausedAfterCas.await(5L, TimeUnit.SECONDS);
                        } catch (InterruptedException e) {
                            Thread.currentThread().interrupt();
                        }
                    }
                }
            };
            cache.afterTailCasForTest = new Runnable() {
                @Override
                public void run() {
                    if ("cull-cas-winner".equals(Thread.currentThread().getName())
                        && bOnce.compareAndSet(false, true)) {
                        bPausedAfterCas.countDown();
                        try {
                            releaseB.await(5L, TimeUnit.SECONDS);
                        } catch (InterruptedException e) {
                            Thread.currentThread().interrupt();
                        }
                    }
                }
            };

            Thread loser = new Thread(new Runnable() {
                @Override
                public void run() {
                    aEnqueued.set(bridge.isEntityVisibleFast(
                        200, 0, 22.0d, 64.0d, 1.0d, 22.6d, 65.8d, 1.6d, 0, 2L));
                }
            }, "cull-cas-loser");
            Thread winner = new Thread(new Runnable() {
                @Override
                public void run() {
                    bEnqueued.set(bridge.isEntityVisibleFast(
                        100, 0, 24.0d, 64.0d, 1.0d, 24.6d, 65.8d, 1.6d, 0, 2L));
                }
            }, "cull-cas-winner");

            loser.start();
            check(aReadyBeforeCas.await(3L, TimeUnit.SECONDS), "loser loaded pos before CAS");
            winner.start();
            check(bPausedAfterCas.await(3L, TimeUnit.SECONDS), "winner won CAS and paused before qSeq publish");

            // Loser must reload qTail after CAS failure and succeed while winner is still paused.
            loser.join(3_000L);
            check(!loser.isAlive(), "loser did not stall on paused winner");
            check(aEnqueued.get(), "loser enqueued into next free slot");

            releaseB.countDown();
            winner.join(3_000L);
            check(!winner.isAlive(), "winner finished after release");
            check(bEnqueued.get(), "winner enqueue returned true");

            cache.beforeTailCasForTest = null;
            cache.afterTailCasForTest = null;
            check(bridge.awaitDrain(3_000L), "both enqueued jobs drained");
        } finally {
            releaseB.countDown();
            bPausedAfterCas.countDown();
            cache.beforeTailCasForTest = null;
            cache.afterTailCasForTest = null;
            bridge.shutdown(3_000L);
        }
    }

    private static void testAwaitDrainWaitsForLaterPublishedSlotBehindPausedProducer() throws Exception {
        final CountDownLatch aPausedAfterCas = new CountDownLatch(1);
        final CountDownLatch releaseA = new CountDownLatch(1);
        final CountDownLatch jobBEntered = new CountDownLatch(1);
        final CountDownLatch releaseJobB = new CountDownLatch(1);
        final CountDownLatch waiterCapturedTarget = new CountDownLatch(1);
        final CountDownLatch waiterDone = new CountDownLatch(1);
        final AtomicBoolean aOnce = new AtomicBoolean(false);
        final AtomicBoolean aReleasedByLatch = new AtomicBoolean(false);
        final AtomicBoolean drained = new AtomicBoolean(false);
        final VesselCullBridge bridge = new VesselCullBridge();
        final AsyncOcclusionCache cache = bridge.cache();
        try {
            bridge.setOpacityLookup(new ChunkOpacityLookup() {
                @Override
                public int isOpaque(int x, int y, int z) {
                    if (z >= 25) {
                        jobBEntered.countDown();
                        try {
                            releaseJobB.await(5L, TimeUnit.SECONDS);
                        } catch (InterruptedException e) {
                            Thread.currentThread().interrupt();
                        }
                    }
                    return VesselCullBridge.OPACITY_TRANSPARENT;
                }
            });
            bridge.updateCamera(0, 8.0d, 72.0d, 8.0d);
            // Warm up worker so ensureWorkerStarted() completes before installing the test hook.
            bridge.isEntityVisibleFast(1, 0, 36.0d, 72.0d, 8.0d, 37.0d, 73.0d, 9.0d, 0, 1L);
            check(bridge.awaitDrain(3_000L), "drain fifo warmup drained");

            cache.afterTailCasForTest = new Runnable() {
                @Override
                public void run() {
                    if ("cull-drain-producer-a".equals(Thread.currentThread().getName())
                        && aOnce.compareAndSet(false, true)) {
                        aPausedAfterCas.countDown();
                        try {
                            aReleasedByLatch.set(releaseA.await(5L, TimeUnit.SECONDS));
                        } catch (InterruptedException e) {
                            Thread.currentThread().interrupt();
                        }
                    }
                }
            };
            cache.afterDrainTargetReadForTest = new Runnable() {
                @Override
                public void run() {
                    if ("cull-drain-waiter".equals(Thread.currentThread().getName())) {
                        waiterCapturedTarget.countDown();
                    }
                }
            };

            Thread producerA = new Thread(new Runnable() {
                @Override
                public void run() {
                    bridge.isEntityVisibleFast(200, 0, 40.0d, 72.0d, 8.0d, 41.0d, 73.0d, 9.0d, 0, 2L);
                }
            }, "cull-drain-producer-a");
            producerA.start();
            check(aPausedAfterCas.await(3L, TimeUnit.SECONDS), "producer A paused after tail CAS");

            // Producer B claims and publishes the next slot (along +Z) and returns while A is paused.
            bridge.isEntityVisibleFast(201, 0, 8.0d, 72.0d, 40.0d, 9.0d, 73.0d, 41.0d, 0, 2L);

            Thread waiter = new Thread(new Runnable() {
                @Override
                public void run() {
                    try {
                        drained.set(bridge.awaitDrain(5_000L));
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                    } finally {
                        waiterDone.countDown();
                    }
                }
            }, "cull-drain-waiter");
            waiter.start();
            check(
                waiterCapturedTarget.await(3L, TimeUnit.SECONDS),
                "waiter captured awaitDrain target while producer A was paused"
            );
            long waitDeadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(3L);
            boolean waiterTimedWaiting = false;
            while (waiterDone.getCount() > 0L && System.nanoTime() < waitDeadline) {
                if (waiter.getState() == Thread.State.TIMED_WAITING) {
                    waiterTimedWaiting = true;
                    break;
                }
                Thread.yield();
            }
            check(waiterTimedWaiting, "waiter reached TIMED_WAITING inside awaitDrain before releasing A");
            check(waiterDone.getCount() == 1L, "waiter remains blocked while producer A is paused");

            // Release A; worker finishes A (slot 1) then enters B (slot 2) and blocks.
            releaseA.countDown();
            producerA.join(3_000L);
            check(!producerA.isAlive(), "producer A exited after release");
            check(aReleasedByLatch.get(), "producer A remained paused until explicitly released");
            check(jobBEntered.await(3L, TimeUnit.SECONDS), "worker completed A and entered B");
            check(cache.asyncJobsRun() == 2L, "warmup and A completed while B is still running");
            check(
                !waiterDone.await(50L, TimeUnit.MILLISECONDS),
                "awaitDrain does not return early when A finishes while B is still executing"
            );
            check(!bridge.awaitDrain(0L), "awaitDrain(0) returns false while B is still executing");

            releaseJobB.countDown();
            check(waiterDone.await(3L, TimeUnit.SECONDS), "awaitDrain returns once B completes");
            check(drained.get(), "awaitDrain returned true after B completed");
            waiter.join(3_000L);
            check(cache.asyncJobsRun() == 3L, "warmup, A, and B all completed");
        } finally {
            releaseA.countDown();
            releaseJobB.countDown();
            cache.afterTailCasForTest = null;
            cache.afterDrainTargetReadForTest = null;
            bridge.shutdown(3_000L);
        }
    }

    private static int countLiveCullWorkerThreads() {
        int count = 0;
        for (Thread t : Thread.getAllStackTraces().keySet()) {
            if (t.isAlive() && t.getName().startsWith(VesselCullBridge.WORKER_THREAD_PREFIX)) {
                count++;
            }
        }
        return count;
    }

    private static void check(boolean cond, String msg) {
        if (!cond) {
            fail(msg);
        } else {
            passed++;
        }
    }

    private static void checkEq(Object expected, Object actual, String msg) {
        boolean eq = (expected == null) ? (actual == null) : expected.equals(actual);
        if (!eq) {
            fail(msg + " (expected=" + expected + ", actual=" + actual + ")");
        } else {
            passed++;
        }
    }

    private static void fail(String msg) {
        failed++;
        System.err.println("[VesselCullBridgeTest] FAIL: " + msg);
    }

    /** Minimal direct little-endian {@link OffHeapRegion} used to verify off-heap bitset reads. */
    private static void testChunkIngestOpacityLookupAndFailOpen() throws Exception {
        // Invalid capacities fail fast with IllegalArgumentException.
        int[] badCaps = new int[] {-16, 0, 8, 17, 24, (1 << 20) + 1};
        for (int i = 0; i < badCaps.length; i++) {
            boolean threw = false;
            try {
                new ChunkIngestOpacityLookup(badCaps[i]);
            } catch (IllegalArgumentException e) {
                threw = true;
            }
            check(threw, "invalid opacity lookup capacity rejected: " + badCaps[i]);
        }

        ChunkIngestOpacityLookup lookup = new ChunkIngestOpacityLookup(1024);
        checkEq(Integer.valueOf(1024), Integer.valueOf(lookup.capacity()), "capacity");
        checkEq(Integer.valueOf(0), Integer.valueOf(lookup.loadedSectionCount()), "initially empty");

        // Unloaded section returns OPACITY_UNKNOWN (-1, fail-open) and isVoxelOpaque == false.
        checkEq(
            Integer.valueOf(VesselCullBridge.OPACITY_UNKNOWN),
            Integer.valueOf(lookup.isOpaque(0, 5, 64, 5)),
            "unloaded voxel is OPACITY_UNKNOWN"
        );
        check(!lookup.isVoxelOpaque(0, 5, 64, 5), "unloaded isVoxelOpaque is false");
        checkEq(
            Integer.valueOf(VesselCullBridge.OPACITY_UNKNOWN),
            Integer.valueOf(lookup.isOpaque(5, 64, 5)),
            "3-arg unloaded voxel is OPACITY_UNKNOWN"
        );

        // Build a real ChunkIngestBridge ring and replay all 6 op modes.
        boolean[] opaqueByState = new boolean[4096];
        opaqueByState[1] = true; // stone
        opaqueByState[500] = true; // high direct-global ID
        opaqueByState[(1 << 4) | 3] = true; // 1.7.10 block 1, meta 3

        boolean[] opaqueByState17 = new boolean[65536];
        opaqueByState17[(1 << 4) | 3] = true;
        opaqueByState17[(1 << 12) | (2 << 4) | 7] = true;

        long ringCap = 64L * 1024L;
        OffHeapRegion ring = ChunkIngestBridge.initRing(
            new ByteBufferOffHeapRegion((int) ChunkIngestBridge.totalBytesForCapacity(ringCap)),
            ringCap
        );
        ChunkIngestBridge.SectionRecord rec = ChunkIngestBridge.SectionRecord.preallocated();

        // 1. OP_UNIFORM (opaque, transparent, out-of-range state ID).
        check(ChunkIngestBridge.writeUniform(ring, 0, 1, 0, 0, 1, false, 1, 0, 0, null, null, null),
            "write uniform opaque");
        check(ChunkIngestBridge.writeUniform(ring, 0, 2, 0, 0, 2, false, 0, 0, 0, null, null, null),
            "write uniform transparent");
        check(ChunkIngestBridge.writeUniform(ring, 0, 3, 0, 0, 3, false, 9999, 0, 0, null, null, null),
            "write uniform out-of-range");
        for (int i = 0; i < 3; i++) {
            check(ChunkIngestBridge.readSection(ring, rec), "read uniform " + i);
            check(lookup.recordSection(rec, opaqueByState), "record uniform " + i);
        }
        checkEq(Integer.valueOf(VesselCullBridge.OPACITY_OPAQUE),
            Integer.valueOf(lookup.isOpaque(0, 16, 0, 0)), "uniform opaque");
        check(lookup.isVoxelOpaque(0, 31, 15, 15), "uniform opaque far corner");
        checkEq(Integer.valueOf(VesselCullBridge.OPACITY_TRANSPARENT),
            Integer.valueOf(lookup.isOpaque(0, 32, 0, 0)), "uniform transparent");
        checkEq(Integer.valueOf(VesselCullBridge.OPACITY_TRANSPARENT),
            Integer.valueOf(lookup.isOpaque(0, 48, 0, 0)), "uniform out-of-range fails open to transparent");

        // 2. OP_INDIRECT_PALETTED (bpe = 4) at negative section (-2, -1, -1).
        short[] pal = new short[] {0, 1};
        long[] longs4 = new long[ChunkIngestBridge.requiredLongCount(4)];
        int negIdx = ChunkIngestBridge.voxelIndex(15, 15, 0); // world (-17, -1, -16)
        int epl4 = 64 / 4;
        longs4[negIdx / epl4] |= 1L << ((negIdx % epl4) * 4);
        check(ChunkIngestBridge.writeSection(
            ring, ChunkIngestBridge.OP_INDIRECT_PALETTED, 4, 0, 0, -2, -1, -1, 4,
            pal, 2, longs4, longs4.length, null, null, null), "write indirect paletted");
        check(ChunkIngestBridge.readSection(ring, rec), "read indirect paletted");
        check(lookup.recordSection(rec, opaqueByState), "record indirect paletted");
        checkEq(Integer.valueOf(VesselCullBridge.OPACITY_OPAQUE),
            Integer.valueOf(lookup.isOpaque(0, -17, -1, -16)), "negative coord opaque voxel");
        checkEq(Integer.valueOf(VesselCullBridge.OPACITY_TRANSPARENT),
            Integer.valueOf(lookup.isOpaque(0, -18, -1, -16)), "negative coord neighbor transparent");
        checkEq(Integer.valueOf(VesselCullBridge.OPACITY_UNKNOWN),
            Integer.valueOf(lookup.isOpaque(0, -16, -1, -16)), "adjacent unloaded negative section");

        // 3. OP_DIRECT_GLOBAL (bpe = 15) via zero-record direct overload.
        long[] longs15 = new long[ChunkIngestBridge.requiredLongCount(15)];
        int dirIdx = ChunkIngestBridge.voxelIndex(3, 7, 11);
        int epl15 = 64 / 15;
        longs15[dirIdx / epl15] |= 500L << ((dirIdx % epl15) * 15);
        check(lookup.recordSection(
            -1, 0, 2, 0, ChunkIngestBridge.OP_DIRECT_GLOBAL, 15, null, 0, longs15, longs15.length, opaqueByState),
            "record direct global in dim -1");
        checkEq(Integer.valueOf(VesselCullBridge.OPACITY_OPAQUE),
            Integer.valueOf(lookup.isOpaque(-1, 3, 39, 11)), "direct global opaque in dim -1");
        checkEq(Integer.valueOf(VesselCullBridge.OPACITY_UNKNOWN),
            Integer.valueOf(lookup.isOpaque(0, 3, 39, 11)), "dim 0 unaffected by dim -1");
        lookup.setActiveDim(-1);
        checkEq(Integer.valueOf(VesselCullBridge.OPACITY_OPAQUE),
            Integer.valueOf(lookup.isOpaque(3, 39, 11)), "setActiveDim(-1) routes 3-arg query");
        ChunkOpacityLookup dim0View = lookup.forDimension(0);
        checkEq(Integer.valueOf(VesselCullBridge.OPACITY_UNKNOWN),
            Integer.valueOf(dim0View.isOpaque(3, 39, 11)), "forDimension(0) stays isolated");
        lookup.setActiveDim(0);

        // 4. OP_LEGACY_1710_SPLIT with MSB nibble.
        byte[] lsb = new byte[ChunkIngestBridge.LEGACY_LSB_BYTES];
        byte[] msb = new byte[ChunkIngestBridge.LEGACY_MSB_BYTES];
        byte[] meta = new byte[ChunkIngestBridge.LEGACY_META_BYTES];
        int iLow = ChunkIngestBridge.voxelIndex(0, 0, 0); // even index: id=1, meta=3
        lsb[iLow] = 1;
        meta[iLow >>> 1] = 3;
        int iHigh = ChunkIngestBridge.voxelIndex(1, 0, 0); // odd index: msb=1, lsb=2, meta=7
        lsb[iHigh] = 2;
        msb[iHigh >>> 1] = (byte) (1 << 4);
        meta[iHigh >>> 1] |= (byte) (7 << 4);
        check(ChunkIngestBridge.writeLegacy1710Section(
            ring, 0, 4, 0, 0, 5, false, lsb, msb, meta, 0, 0, null, null, null), "write legacy 1.7.10");
        check(ChunkIngestBridge.readSection(ring, rec), "read legacy 1.7.10");
        check(lookup.recordSection(rec, opaqueByState17), "record legacy 1.7.10");
        checkEq(Integer.valueOf(VesselCullBridge.OPACITY_OPAQUE),
            Integer.valueOf(lookup.isOpaque(0, 64, 0, 0)), "legacy even voxel opaque");
        checkEq(Integer.valueOf(VesselCullBridge.OPACITY_OPAQUE),
            Integer.valueOf(lookup.isOpaque(0, 65, 0, 0)), "legacy odd MSB voxel opaque");
        checkEq(Integer.valueOf(VesselCullBridge.OPACITY_TRANSPARENT),
            Integer.valueOf(lookup.isOpaque(0, 66, 0, 0)), "legacy air voxel transparent");
        check(lookup.recordLegacy1710Section(0, 4, 1, 0, lsb, null, meta, opaqueByState17),
            "direct legacy overload without MSB");
        checkEq(Integer.valueOf(VesselCullBridge.OPACITY_OPAQUE),
            Integer.valueOf(lookup.isOpaque(0, 64, 16, 0)), "legacy without MSB even voxel opaque");
        checkEq(Integer.valueOf(VesselCullBridge.OPACITY_TRANSPARENT),
            Integer.valueOf(lookup.isOpaque(0, 65, 16, 0)), "legacy without MSB odd voxel lacks MSB -> transparent");

        // 5. null opaqueByState and malformed records fail open by unloading stale opacity.
        check(!lookup.recordUniform(0, 1, 0, 0, 1, null), "null opaqueByState returns false");
        checkEq(Integer.valueOf(VesselCullBridge.OPACITY_UNKNOWN),
            Integer.valueOf(lookup.isOpaque(0, 16, 0, 0)), "stale section cleared on null table");
        lookup.putUniform(0, 1, 0, 0, true);
        rec.opMode = 99;
        rec.dim = 0;
        rec.sx = 1;
        rec.sy = 0;
        rec.sz = 0;
        check(!lookup.recordSection(rec, opaqueByState), "malformed opMode returns false");
        checkEq(Integer.valueOf(VesselCullBridge.OPACITY_UNKNOWN),
            Integer.valueOf(lookup.isOpaque(0, 16, 0, 0)), "stale section cleared on malformed record");

        // 6. putOpaqueBits (mixed, uniform, null unload, short array throws).
        short[] states4096 = new short[ChunkIngestBridge.SECTION_VOLUME];
        long[] bits64 = new long[ChunkIngestBridge.OPAQUE_WORDS];
        states4096[ChunkIngestBridge.voxelIndex(2, 3, 4)] = 1;
        ChunkIngestBridge.buildOpaqueBits(states4096, opaqueByState, bits64);
        lookup.putOpaqueBits(0, 5, 0, 0, bits64);
        checkEq(Integer.valueOf(VesselCullBridge.OPACITY_OPAQUE),
            Integer.valueOf(lookup.isOpaque(0, 82, 3, 4)), "putOpaqueBits opaque voxel");
        checkEq(Integer.valueOf(VesselCullBridge.OPACITY_TRANSPARENT),
            Integer.valueOf(lookup.isOpaque(0, 80, 0, 0)), "putOpaqueBits transparent voxel");
        lookup.putOpaqueBits(0, 5, 0, 0, null);
        checkEq(Integer.valueOf(VesselCullBridge.OPACITY_UNKNOWN),
            Integer.valueOf(lookup.isOpaque(0, 82, 3, 4)), "putOpaqueBits null unloads");
        boolean threwShort = false;
        try {
            lookup.putOpaqueBits(0, 5, 0, 0, new long[63]);
        } catch (IllegalArgumentException e) {
            threwShort = true;
        }
        check(threwShort, "putOpaqueBits rejects short array");

        // 7. OP_UNLOAD_SECTION, OP_UNLOAD_COLUMN, unloadWorld, clear.
        check(ChunkIngestBridge.writeUnloadSection(ring, 0, 2, 0, 0, 6), "write unload section");
        check(ChunkIngestBridge.readSection(ring, rec), "read unload section");
        check(lookup.recordSection(rec, null), "unload section succeeds even with null opaqueByState");
        checkEq(Integer.valueOf(VesselCullBridge.OPACITY_UNKNOWN),
            Integer.valueOf(lookup.isOpaque(0, 32, 0, 0)), "unloaded section is UNKNOWN");

        check(ChunkIngestBridge.writeUnloadColumn(ring, 0, 4, 0, 7), "write unload column");
        check(ChunkIngestBridge.readSection(ring, rec), "read unload column");
        check(lookup.recordSection(rec, null), "unload column succeeds");
        checkEq(Integer.valueOf(VesselCullBridge.OPACITY_UNKNOWN),
            Integer.valueOf(lookup.isOpaque(0, 64, 0, 0)), "column section y=0 unloaded");
        checkEq(Integer.valueOf(VesselCullBridge.OPACITY_UNKNOWN),
            Integer.valueOf(lookup.isOpaque(0, 64, 16, 0)), "column section y=1 unloaded");

        check(lookup.unloadWorld(-1) >= 1, "unloadWorld(-1) removes dim -1");
        checkEq(Integer.valueOf(VesselCullBridge.OPACITY_UNKNOWN),
            Integer.valueOf(lookup.isOpaque(-1, 3, 39, 11)), "dim -1 cleared");
        lookup.clear();
        checkEq(Integer.valueOf(0), Integer.valueOf(lookup.loadedSectionCount()), "clear empties table");

        // 8. Eviction under small capacity fails open (never false opaque).
        ChunkIngestOpacityLookup small = new ChunkIngestOpacityLookup(16);
        for (int i = 0; i < 64; i++) {
            small.putUniform(0, i, 0, 0, true);
        }
        check(small.evictionCount() > 0L, "small table records evictions");
        check(small.loadedSectionCount() <= 16, "small table stays within capacity");
        int unknownCount = 0;
        for (int i = 0; i < 64; i++) {
            int v = small.isOpaque(0, i * 16 + 1, 1, 1);
            check(v == VesselCullBridge.OPACITY_OPAQUE || v == VesselCullBridge.OPACITY_UNKNOWN,
                "evicted-or-present value valid");
            if (v == VesselCullBridge.OPACITY_UNKNOWN) {
                unknownCount++;
            }
        }
        check(unknownCount >= 48, "evicted sections return OPACITY_UNKNOWN (fail-open)");
    }

    private static void testChunkIngestOpacityLookupEndToEndWithBridge() throws Exception {
        final ChunkIngestOpacityLookup lookup = new ChunkIngestOpacityLookup(1024);
        boolean[] opaque = new boolean[] {false, true};
        // Load transparent camera section (0,0,0), opaque wall (1,0,0), transparent target section (2,0,0).
        lookup.recordUniform(0, 0, 0, 0, 0, opaque);
        lookup.recordUniform(0, 1, 0, 0, 1, opaque);
        lookup.recordUniform(0, 2, 0, 0, 0, opaque);

        VesselCullBridge bridge = new VesselCullBridge(lookup);
        try {
            bridge.updateCamera(0, 8.0d, 8.0d, 8.0d);
            // Miss fails open, schedules async DDA.
            check(bridge.isEntityVisibleFast(1, 0, 39.5d, 7.5d, 7.5d, 40.5d, 8.5d, 8.5d, 0, 1L),
                "initial query fails open");
            check(bridge.awaitDrain(5_000L), "drain initial opaque wall");
            check(!bridge.isEntityVisibleFast(1, 0, 39.5d, 7.5d, 7.5d, 40.5d, 8.5d, 8.5d, 0, 1L),
                "entity behind opaque section culled");

            // Switching to dim 1 where wall section is unloaded must NOT falsely cull.
            bridge.updateCamera(1, 8.0d, 8.0d, 8.0d);
            check(bridge.isEntityVisibleFast(1, 1, 39.5d, 7.5d, 7.5d, 40.5d, 8.5d, 8.5d, 0, 2L),
                "dim 1 miss visible");
            check(bridge.awaitDrain(5_000L), "drain dim 1");
            check(bridge.isEntityVisibleFast(1, 1, 39.5d, 7.5d, 7.5d, 40.5d, 8.5d, 8.5d, 0, 2L),
                "dim 1 unloaded wall stays visible (zero false cull)");

            // Unloading wall in dim 0 restores visibility after invalidation.
            bridge.updateCamera(0, 8.0d, 8.0d, 8.0d);
            lookup.unloadSection(0, 1, 0, 0);
            bridge.onSectionDirty(0, 1, 0, 0);
            check(bridge.isEntityVisibleFast(1, 0, 39.5d, 7.5d, 7.5d, 40.5d, 8.5d, 8.5d, 0, 3L),
                "post-unload miss visible");
            check(bridge.awaitDrain(5_000L), "drain post-unload");
            check(bridge.isEntityVisibleFast(1, 0, 39.5d, 7.5d, 7.5d, 40.5d, 8.5d, 8.5d, 0, 3L),
                "unloaded wall section fails open (visible)");

            // Unloaded gap (1,0,0) in front of an opaque section (2,0,0) still fails open on OPACITY_UNKNOWN.
            lookup.recordUniform(0, 2, 0, 0, 1, opaque);
            lookup.recordUniform(0, 3, 0, 0, 0, opaque);
            bridge.onSectionDirty(0, 2, 0, 0);
            check(bridge.isEntityVisibleFast(2, 0, 55.5d, 7.5d, 7.5d, 56.5d, 8.5d, 8.5d, 0, 4L),
                "gap-before-wall miss visible");
            check(bridge.awaitDrain(5_000L), "drain gap-before-wall");
            check(bridge.isEntityVisibleFast(2, 0, 55.5d, 7.5d, 7.5d, 56.5d, 8.5d, 8.5d, 0, 4L),
                "unloaded gap before opaque wall stays visible");

            // Loading transparent air in (1,0,0) now lets ray traverse to opaque wall (2,0,0) and cull.
            lookup.recordUniform(0, 1, 0, 0, 0, opaque);
            bridge.onSectionDirty(0, 1, 0, 0);
            check(bridge.isEntityVisibleFast(2, 0, 55.5d, 7.5d, 7.5d, 56.5d, 8.5d, 8.5d, 0, 5L),
                "filled-air miss visible");
            check(bridge.awaitDrain(5_000L), "drain filled-air");
            check(!bridge.isEntityVisibleFast(2, 0, 55.5d, 7.5d, 7.5d, 56.5d, 8.5d, 8.5d, 0, 5L),
                "loaded air + opaque wall culls entity");

            // Concurrent writer toggling opacity while reader queries strictly yields {-1, 0, 1}.
            final AtomicBoolean stop = new AtomicBoolean(false);
            final AtomicInteger badValues = new AtomicInteger(0);
            Thread writer = new Thread(new Runnable() {
                @Override
                public void run() {
                    int iter = 0;
                    while (!stop.get()) {
                        if ((iter & 1) == 0) {
                            lookup.putUniform(0, 9, 0, 0, true);
                        } else {
                            lookup.unloadSection(0, 9, 0, 0);
                        }
                        iter++;
                    }
                }
            });
            writer.start();
            try {
                for (int i = 0; i < 20_000; i++) {
                    int v = lookup.isOpaque(0, 9 * 16 + 2, 3, 4);
                    if (v != VesselCullBridge.OPACITY_UNKNOWN
                        && v != VesselCullBridge.OPACITY_TRANSPARENT
                        && v != VesselCullBridge.OPACITY_OPAQUE) {
                        badValues.incrementAndGet();
                    }
                }
            } finally {
                stop.set(true);
                writer.join(5_000L);
            }
            checkEq(Integer.valueOf(0), Integer.valueOf(badValues.get()),
                "concurrent seqlock reader observes only valid opacity codes");
        } finally {
            bridge.shutdown();
        }
    }

    private static void testWorldAndChunkUnloadClearIngestOpacityLookup() throws Exception {
        ChunkIngestOpacityLookup lookup = new ChunkIngestOpacityLookup(1024);
        boolean[] opaque = new boolean[] {false, true};
        lookup.recordUniform(0, 0, 0, 0, 0, opaque);
        lookup.recordUniform(0, 1, 0, 0, 1, opaque);
        lookup.recordUniform(0, 2, 0, 0, 0, opaque);
        lookup.recordUniform(0, 5, 0, 0, 1, opaque);
        lookup.recordUniform(1, 0, 0, 0, 0, opaque);
        lookup.recordUniform(1, 1, 0, 0, 1, opaque);
        lookup.recordUniform(1, 2, 0, 0, 0, opaque);

        VesselCullBridge bridge = new VesselCullBridge(lookup);
        try {
            bridge.updateCamera(0, 8.0d, 8.0d, 8.0d);
            check(bridge.isEntityVisibleFast(1, 0, 39.5d, 7.5d, 7.5d, 40.5d, 8.5d, 8.5d, 0, 1L),
                "initial query fails open");
            check(bridge.awaitDrain(5_000L), "drain initial dim 0 wall");
            check(!bridge.isEntityVisibleFast(1, 0, 39.5d, 7.5d, 7.5d, 40.5d, 8.5d, 8.5d, 0, 1L),
                "entity culled behind dim 0 wall");

            // Chunk unload removes only column (0, 1, 0) and restores visibility.
            bridge.onChunkUnload(0, 1, 0);
            checkEq(VesselCullBridge.OPACITY_UNKNOWN, lookup.isOpaque(0, 20, 8, 8),
                "onChunkUnload cleared unloaded column");
            checkEq(VesselCullBridge.OPACITY_OPAQUE, lookup.isOpaque(0, 84, 8, 8),
                "onChunkUnload preserved other dim 0 column");
            checkEq(VesselCullBridge.OPACITY_OPAQUE, lookup.isOpaque(1, 20, 8, 8),
                "onChunkUnload preserved dim 1 column");
            check(bridge.isEntityVisibleFast(1, 0, 39.5d, 7.5d, 7.5d, 40.5d, 8.5d, 8.5d, 0, 2L),
                "post-chunk-unload miss visible");
            check(bridge.awaitDrain(5_000L), "drain post-chunk-unload");
            check(bridge.isEntityVisibleFast(1, 0, 39.5d, 7.5d, 7.5d, 40.5d, 8.5d, 8.5d, 0, 2L),
                "entity visible after chunk unload without stale wall");

            // Reload wall in dim 0, cull again, then unload world 0 and reopen with same dim ID.
            lookup.recordUniform(0, 1, 0, 0, 1, opaque);
            bridge.onSectionDirty(0, 1, 0, 0);
            bridge.isEntityVisibleFast(1, 0, 39.5d, 7.5d, 7.5d, 40.5d, 8.5d, 8.5d, 0, 3L);
            check(bridge.awaitDrain(5_000L), "drain reloaded dim 0 wall");
            check(!bridge.isEntityVisibleFast(1, 0, 39.5d, 7.5d, 7.5d, 40.5d, 8.5d, 8.5d, 0, 3L),
                "entity culled again before world unload");

            bridge.onWorldUnload(0);
            checkEq(VesselCullBridge.OPACITY_UNKNOWN, lookup.isOpaque(0, 20, 8, 8),
                "onWorldUnload cleared dim 0 wall (1,0,0)");
            checkEq(VesselCullBridge.OPACITY_UNKNOWN, lookup.isOpaque(0, 84, 8, 8),
                "onWorldUnload cleared dim 0 wall (5,0,0)");
            checkEq(VesselCullBridge.OPACITY_OPAQUE, lookup.isOpaque(1, 20, 8, 8),
                "onWorldUnload preserved dim 1 wall");

            bridge.updateCamera(0, 8.0d, 8.0d, 8.0d);
            check(bridge.isEntityVisibleFast(2, 0, 39.5d, 7.5d, 7.5d, 40.5d, 8.5d, 8.5d, 0, 4L),
                "reopened dim 0 miss visible");
            check(bridge.awaitDrain(5_000L), "drain reopened dim 0");
            check(bridge.isEntityVisibleFast(2, 0, 39.5d, 7.5d, 7.5d, 40.5d, 8.5d, 8.5d, 0, 4L),
                "reopened dim 0 stays visible before fresh sections arrive");

            // Dim 1 still culls behind its retained wall.
            bridge.updateCamera(1, 8.0d, 8.0d, 8.0d);
            bridge.isEntityVisibleFast(3, 1, 39.5d, 7.5d, 7.5d, 40.5d, 8.5d, 8.5d, 0, 5L);
            check(bridge.awaitDrain(5_000L), "drain dim 1 after dim 0 unload");
            check(!bridge.isEntityVisibleFast(3, 1, 39.5d, 7.5d, 7.5d, 40.5d, 8.5d, 8.5d, 0, 5L),
                "dim 1 still culls behind retained wall");
        } finally {
            bridge.shutdown();
        }
    }

    private static final class ByteBufferOffHeapRegion implements OffHeapRegion {
        private final ByteBuffer buf;
        private final Object orderLock = new Object();

        ByteBufferOffHeapRegion(int size) {
            this.buf = ByteBuffer.allocateDirect(size).order(ByteOrder.LITTLE_ENDIAN);
        }

        @Override
        public long address() {
            return 0L;
        }

        @Override
        public long byteSize() {
            return buf.capacity();
        }

        @Override
        public byte getByte(long offset) {
            return buf.get((int) offset);
        }

        @Override
        public short getShort(long offset) {
            return buf.getShort((int) offset);
        }

        @Override
        public int getInt(long offset) {
            return buf.getInt((int) offset);
        }

        @Override
        public long getLong(long offset) {
            return buf.getLong((int) offset);
        }

        @Override
        public float getFloat(long offset) {
            return buf.getFloat((int) offset);
        }

        @Override
        public double getDouble(long offset) {
            return buf.getDouble((int) offset);
        }

        @Override
        public void putByte(long offset, byte value) {
            buf.put((int) offset, value);
        }

        @Override
        public void putShort(long offset, short value) {
            buf.putShort((int) offset, value);
        }

        @Override
        public void putInt(long offset, int value) {
            buf.putInt((int) offset, value);
        }

        @Override
        public void putLong(long offset, long value) {
            buf.putLong((int) offset, value);
        }

        @Override
        public void putFloat(long offset, float value) {
            buf.putFloat((int) offset, value);
        }

        @Override
        public void putDouble(long offset, double value) {
            buf.putDouble((int) offset, value);
        }

        @Override
        public void getBytes(long offset, byte[] dst, int dstOff, int len) {
            for (int i = 0; i < len; i++) {
                dst[dstOff + i] = buf.get((int) offset + i);
            }
        }

        @Override
        public void putBytes(long offset, byte[] src, int srcOff, int len) {
            for (int i = 0; i < len; i++) {
                buf.put((int) offset + i, src[srcOff + i]);
            }
        }

        @Override
        public long loadLongAcquire(long offset) {
            synchronized (orderLock) {
                return buf.getLong((int) offset);
            }
        }

        @Override
        public void storeLongRelease(long offset, long value) {
            synchronized (orderLock) {
                buf.putLong((int) offset, value);
            }
        }

        @Override
        public void fillZero(long offset, long len) {
            for (long i = 0L; i < len; i++) {
                buf.put((int) (offset + i), (byte) 0);
            }
        }
    }
}