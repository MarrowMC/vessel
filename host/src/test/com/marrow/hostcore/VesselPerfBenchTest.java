package com.marrow.hostcore;

import com.marrow.hostcore.VesselImmediateBatcher.BatchFlushSink;
import com.marrow.hostcore.VesselImmediateBatcher.BatchStats;
import com.marrow.hostcore.VesselImmediateBatcher.RenderKey;
import com.marrow.hostcore.VesselMemoryInterner.PoolKind;
import com.marrow.hostcore.VesselMemoryInterner.StatsSnapshot;
import java.lang.invoke.MethodHandle;
import java.lang.invoke.MethodHandles;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.BitSet;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.BrokenBarrierException;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.concurrent.atomic.AtomicReferenceArray;

/**
 * Pure Java 8 correctness, concurrency, and microbenchmark verification suite
 * for {@link VesselMemoryInterner} and {@link VesselImmediateBatcher}.
 */
public final class VesselPerfBenchTest {
    private static int passed;
    private static int failed;

    private VesselPerfBenchTest() {}

    /** Entry point; exits with code {@code 0} when all checks pass, {@code 1} otherwise. */
    public static void main(String[] args) throws Exception {
        testQuadInterner100kAndGcReclaim();
        testQuadArbitraryLengthsDefensiveCopyAndMethodHandle();
        testShapesRowsIdentifiersAndMultipart();
        testInternerLifecyclePurgesAndShutdown();
        testInternerConcurrent8ThreadsStress();
        testInternerConcurrentReloadRace();
        testInternerReentrantEqualsOnWorldUnload();
        testInternerCrossStripeEqualsShutdownNoDeadlock();

        testRenderKeyPackUnpack();
        testBatcher1000GlyphsCollapseToOne();
        testBatcher500InterleavedNonOverlapping();
        testBatcherMultiChunkNonContiguousGather();
        testBatcherOverlapPreservesPaintersOrder();
        testBatcher3dOpaqueVsTranslucentOverlap();
        testBatcherD24QuantizationAndDepthNoWrite();
        testBatcherScissorFlushesAndIntersection();
        testBatcherBufferCapAutoFlush();
        testBatcherFloatEmissionAndUnalignedMix();
        testBatcherUnboundedFlushForKeyAndGuards();
        testBatcherResetAndDestroyLifecycle();
        testBatcherConcurrentDestroyBetweenSinkAndRelease();
        testBatcherConcurrentDestroyInsideReleaseBucket();
        testBatcherCancelPendingFlushesKeepsStorageUntilDestroy();
        testBatcherReentrantDestroyInsideSink();
        testBatcherConcurrentFlushAndDestroyBarrierRace();
        testStreamingVboFlushSinkMockGlAndBindAuto();
        testStreamingVboFlushSinkQuadExpansionAndTopology();
        testBatcherMixedQuadAndExplicitTriangleTopology();
        testBatcherCancelledOverlapDoesNotIncrementOverlapFlushes();

        System.out.println("[VesselPerfBenchTest] passed=" + passed + " failed=" + failed);
        if (failed != 0) {
            System.exit(1);
        }
    }

    private static void testQuadInterner100kAndGcReclaim() throws Exception {
        VesselMemoryInterner interner = new VesselMemoryInterner();
        populateAndVerify100kQuads(interner);

        // Drop all strong references (held inside populateAndVerify100kQuads's stack frame)
        // and verify System.gc() + expunge() reclaims the unreferenced canonical arrays.
        long remaining = Long.MAX_VALUE;
        for (int attempt = 0; attempt < 60; attempt++) {
            System.gc();
            interner.expunge();
            remaining = interner.stats(PoolKind.QUAD_VERTICES).liveEntries();
            if (remaining == 0L) {
                break;
            }
            byte[] nudge = new byte[1024 * 1024];
            if (nudge[0] != 0) {
                throw new AssertionError("unreachable");
            }
            Thread.sleep(20L);
        }
        checkEq(0L, remaining, "quadPool liveEntries after GC + expunge");
        checkEq(0L, interner.stats().liveEntries(), "total liveEntries after GC + expunge");
    }

    private static void populateAndVerify100kQuads(VesselMemoryInterner interner) {
        final int unique = 20_000;
        final int repeats = 5;
        final int total = unique * repeats;
        int[][] pinned = new int[unique][];

        long startNs = System.nanoTime();
        for (int r = 0; r < repeats; r++) {
            for (int u = 0; u < unique; u++) {
                int[] quad = makeQuad(u, 32);
                int[] canon = interner.internQuadVertices(quad);
                if (r == 0) {
                    pinned[u] = canon;
                } else if (canon != pinned[u]) {
                    fail("quad identity mismatch at repeat=" + r + " u=" + u);
                    return;
                }
            }
        }
        long elapsedNs = System.nanoTime() - startNs;

        StatsSnapshot quadStats = interner.stats(PoolKind.QUAD_VERTICES);
        checkEq((long) total, quadStats.totalRequests(), "quad totalRequests");
        checkEq(80_000L, quadStats.hits(), "quad hits");
        checkEq(20_000L, quadStats.misses(), "quad misses");
        checkEq(20_000L, quadStats.liveEntries(), "quad liveEntries");
        check(quadStats.hitRate() >= 0.79, "quad hitRate >= 0.79, got " + quadStats.hitRate());
        check(
            quadStats.estimatedBytesSaved() > 10L * 1024L * 1024L,
            "quad estimatedBytesSaved > 10 MiB, got " + quadStats.estimatedBytesSaved()
        );
        // Spot-check pinned content and prevent premature JIT dead-store elimination.
        int checksum = 0;
        for (int u = 0; u < unique; u += 997) {
            int[] expected = makeQuad(u, 32);
            if (!Arrays.equals(expected, pinned[u])) {
                fail("pinned quad content corrupted at u=" + u);
                return;
            }
            checksum ^= pinned[u][0];
        }
        check(checksum != Integer.MIN_VALUE, "pinned checksum guard");

        double ms = (double) elapsedNs / 1_000_000.0;
        System.out.println(String.format(
            Locale.ROOT,
            "[bench] quad intern 100k (20k unique): %.2f ms, hitRate=%.3f, saved=%.2f MiB",
            Double.valueOf(ms),
            Double.valueOf(quadStats.hitRate()),
            Double.valueOf((double) quadStats.estimatedBytesSaved() / (1024.0 * 1024.0))
        ));
    }

    private static void testQuadArbitraryLengthsDefensiveCopyAndMethodHandle() throws Exception {
        VesselMemoryInterner interner = new VesselMemoryInterner();
        check(interner.internQuadVertices(null) == null, "null quad returns null");

        int[] lengths = new int[] {0, 1, 3, 7, 16, 32, 33, 64, 256};
        int[][] keep = new int[lengths.length][];
        for (int i = 0; i < lengths.length; i++) {
            int[] a = makeQuad(i + 100, lengths[i]);
            int[] b = makeQuad(i + 100, lengths[i]);
            int[] ca = interner.internQuadVertices(a);
            int[] cb = interner.internQuadVertices(b);
            keep[i] = ca;
            check(ca == cb, "arbitrary length " + lengths[i] + " canonical ==");
            check(Arrays.equals(a, ca), "arbitrary length " + lengths[i] + " content");
        }
        checkEq((long) lengths.length, interner.stats(PoolKind.QUAD_VERTICES).liveEntries(), "arb lengths count");

        // Defensive copy protects pool against subsequent caller mutation.
        int[] mutable = new int[] {10, 20, 30, 40};
        int[] canon = interner.internQuadVertices(mutable, true);
        check(canon != mutable, "defensiveCopy returns distinct array on miss");
        mutable[0] = 999_999;
        checkEq(10, canon[0], "canonical unaffected by caller mutation");
        int[] lookup = interner.internQuadVertices(new int[] {10, 20, 30, 40}, true);
        check(lookup == canon, "defensiveCopy lookup matches unmutated canonical");

        // Reflective MethodHandle helper.
        MethodHandles.Lookup mhLookup = MethodHandles.lookup();
        MethodHandle getter = mhLookup.findGetter(FakeBakedQuad.class, "vertices", int[].class);
        MethodHandle setter = mhLookup.findSetter(FakeBakedQuad.class, "vertices", int[].class);

        FakeBakedQuad q1 = new FakeBakedQuad(makeQuad(777, 32));
        FakeBakedQuad q2 = new FakeBakedQuad(makeQuad(777, 32));
        FakeBakedQuad qNull = new FakeBakedQuad(null);
        check(!interner.deduplicateBakedQuad(null, getter, setter), "dedup null quad false");
        check(!interner.deduplicateBakedQuad(qNull, getter, setter), "dedup null verts false");
        check(!interner.deduplicateBakedQuad(q1, getter, setter), "dedup first quad false");
        check(interner.deduplicateBakedQuad(q2, getter, setter), "dedup duplicate quad true");
        check(q1.vertices == q2.vertices, "dedup replaced with canonical ==");
        check(!interner.deduplicateBakedQuad(q2, getter, setter), "dedup already canonical false");

        // Defensive copy via MethodHandle helper.
        int[] src = makeQuad(888, 32);
        FakeBakedQuad q3 = new FakeBakedQuad(src);
        check(interner.deduplicateBakedQuad(q3, getter, setter, true), "dedup defensiveCopy replaces on miss");
        check(q3.vertices != src, "dedup defensiveCopy installed clone");
        src[5] ^= 0x12345678;
        check(q3.vertices[5] != src[5], "dedup defensiveCopy isolated from original array");

        // Non-int[] getter throws IllegalArgumentException.
        MethodHandle badGetter = mhLookup.findGetter(FakeBadQuad.class, "label", String.class);
        expectThrows(
            IllegalArgumentException.class,
            "dedup non-int[] getter",
            () -> interner.deduplicateBakedQuad(new FakeBadQuad(), badGetter, setter)
        );
        // Keep array referenced until checks end.
        check(keep.length == lengths.length, "keep guard");
    }

    private static void testShapesRowsIdentifiersAndMultipart() {
        VesselMemoryInterner interner = new VesselMemoryInterner(16, 1_000);

        // VoxelShape double[] coordinates (including -0.0 vs +0.0 distinction and NaN).
        double[] d1 = new double[] {0.0, 0.5, 1.0};
        double[] d2 = new double[] {0.0, 0.5, 1.0};
        double[] dNeg = new double[] {-0.0, 0.5, 1.0};
        double[] cd1 = interner.internShapeCoords(d1);
        double[] cd2 = interner.internShapeCoords(d2);
        double[] cdNeg = interner.internShapeCoords(dNeg);
        check(cd1 == cd2, "shape double[] canonical ==");
        check(cd1 != cdNeg, "shape double[] distinguishes -0.0 from +0.0");
        double[] dMut = new double[] {0.25, 0.75};
        double[] cdMut = interner.internShapeCoords(dMut, true);
        dMut[0] = 99.0;
        check(cdMut[0] == 0.25, "shape double[] defensiveCopy");
        checkEq(3L, interner.stats(PoolKind.SHAPE_COORDS).liveEntries(), "shape coords live");

        // VoxelShape long[] bitsets.
        long[] l1 = new long[] {0xFFFF0000L, 0x00FF00FFL};
        long[] l2 = new long[] {0xFFFF0000L, 0x00FF00FFL};
        long[] cl1 = interner.internShapeBitSet(l1);
        long[] cl2 = interner.internShapeBitSet(l2);
        check(cl1 == cl2, "shape long[] canonical ==");
        checkEq(1L, interner.stats(PoolKind.SHAPE_BITSETS).liveEntries(), "shape bitsets live");

        // BlockState neighbor-table Object[] rows (equals-based).
        Object[] r1 = new Object[] {new String("north"), Integer.valueOf(3), null};
        Object[] r2 = new Object[] {new String("north"), Integer.valueOf(3), null};
        String[] sRow = new String[] {"north", "east"};
        Object[] oRow = new Object[] {"north", "east"};
        Object[] cr1 = interner.internStateRow(r1);
        Object[] cr2 = interner.internStateRow(r2);
        Object[] csRow = interner.internStateRow(sRow);
        Object[] coRow = interner.internStateRow(oRow);
        check(cr1 == cr2, "stateRow equals canonical ==");
        check(csRow != coRow, "stateRow preserves exact array runtime class");
        checkEq(3L, interner.stats(PoolKind.STATE_ROWS).liveEntries(), "stateRow equals live");

        // BlockState neighbor-table Object[] rows (identity-based).
        String tokA = new String("power");
        String tokB = new String("power");
        Object[] id1 = new Object[] {tokA, null};
        Object[] id2 = new Object[] {tokA, null};
        Object[] id3 = new Object[] {tokB, null};
        Object[] cid1 = interner.internStateRowIdentity(id1);
        Object[] cid2 = interner.internStateRowIdentity(id2);
        Object[] cid3 = interner.internStateRowIdentity(id3);
        check(cid1 == cid2, "stateRowIdentity same refs canonical ==");
        check(cid1 != cid3, "stateRowIdentity distinct equal refs do not merge");

        // Bounded ResourceLocation / Identifier string table.
        List<String> pinnedIds = new ArrayList<String>(5_001);
        String ns1 = interner.internNamespace(new String("minecraft"));
        pinnedIds.add(ns1);
        String ns2 = interner.internNamespace(new String("minecraft"));
        check(ns1 == ns2, "namespace intern canonical ==");
        for (int i = 0; i < 4_999; i++) {
            String path = interner.internPath("block/synthetic_block_" + i);
            pinnedIds.add(path);
        }
        StatsSnapshot idStats = interner.stats(PoolKind.IDENTIFIER_STRINGS);
        check(idStats.liveEntries() <= 1_000L, "identifier pool strictly bounded <= 1000, got " + idStats.liveEntries());
        check(idStats.rejectedCount() >= 4_000L, "identifier pool rejected excess >= 4000, got " + idStats.rejectedCount());
        // Previously interned "minecraft" must remain intact and still hit.
        check(interner.internNamespace(new String("minecraft")) == ns1, "hot namespace retained when bounded pool full");

        // MultipartBakedModel BitSet masks and long[] keys.
        BitSet bs1 = new BitSet();
        bs1.set(0);
        bs1.set(5);
        bs1.set(70);
        BitSet bs2 = new BitSet();
        bs2.set(0);
        bs2.set(5);
        bs2.set(70);
        BitSet cbs1 = interner.internMultipartMask(bs1, true);
        bs1.set(12);
        check(!cbs1.get(12), "multipart BitSet defensiveCopy");
        BitSet cbs2 = interner.internMultipartMask(bs2);
        check(cbs1 == cbs2, "multipart BitSet canonical ==");

        long[] mk1 = new long[] {0b10101L, 0b100L};
        long[] mk2 = new long[] {0b10101L, 0b100L};
        long[] cmk1 = interner.internMultipartKey(mk1);
        long[] cmk2 = interner.internMultipartKey(mk2);
        check(cmk1 == cmk2, "multipart long[] key canonical ==");

        // Keep refs pinned past pool checks.
        check(pinnedIds.size() == 5_000 && cl1 != null && cid1 != null && cmk1 != null, "pin guard");
    }

    private static void testInternerLifecyclePurgesAndShutdown() {
        VesselMemoryInterner interner = new VesselMemoryInterner();
        int[] q = makeQuad(1, 32);
        double[] d = new double[] {1.0, 2.0};
        String s = new String("marrow");
        interner.internQuadVertices(q);
        interner.internShapeCoords(d);
        interner.internNamespace(s);
        checkEq(3L, interner.stats().liveEntries(), "live before reload");

        interner.onResourceReload();
        checkEq(0L, interner.stats().liveEntries(), "live after onResourceReload");
        checkEq(3L, interner.stats().totalRequests(), "counters survive onResourceReload");

        interner.internQuadVertices(q);
        checkEq(1L, interner.stats().liveEntries(), "live after re-intern");
        interner.onWorldUnload();
        checkEq(0L, interner.stats().liveEntries(), "live after onWorldUnload");

        interner.resetStats();
        checkEq(0L, interner.stats().totalRequests(), "resetStats clears totalRequests");

        interner.internQuadVertices(q);
        check(!interner.isShutdown(), "not shutdown yet");
        interner.onShutdown();
        check(interner.isShutdown(), "isShutdown after onShutdown");
        checkEq(0L, interner.stats().liveEntries(), "live after onShutdown");

        int[] after = makeQuad(1, 32);
        check(interner.internQuadVertices(after) == after, "intern after shutdown returns input");
        checkEq(0L, interner.stats().liveEntries(), "no entries added after shutdown");
    }

    private static void testInternerConcurrent8ThreadsStress() throws Exception {
        final int threads = 8;
        final int opsPerThread = 100_000;
        final int unique = 1_024;
        final VesselMemoryInterner interner = new VesselMemoryInterner();
        final AtomicReferenceArray<int[]> expectedCanon = new AtomicReferenceArray<int[]>(unique);
        final CountDownLatch ready = new CountDownLatch(threads);
        final CountDownLatch go = new CountDownLatch(1);
        final CountDownLatch done = new CountDownLatch(threads);
        final AtomicReference<Throwable> firstError = new AtomicReference<Throwable>();

        for (int t = 0; t < threads; t++) {
            final int tid = t;
            Thread worker = new Thread("intern-stress-" + tid) {
                @Override
                public void run() {
                    ready.countDown();
                    try {
                        go.await();
                        int seed = 0x9E3779B9 ^ (tid * 0x85EBCA6B);
                        for (int i = 0; i < opsPerThread; i++) {
                            seed ^= seed << 13;
                            seed ^= seed >>> 17;
                            seed ^= seed << 5;
                            int id = (seed & Integer.MAX_VALUE) % unique;
                            int[] candidate = makeQuad(id, 32);
                            int[] canon = interner.internQuadVertices(candidate);
                            int[] recorded = expectedCanon.get(id);
                            if (recorded == null) {
                                if (!expectedCanon.compareAndSet(id, null, canon)) {
                                    recorded = expectedCanon.get(id);
                                    if (recorded != canon) {
                                        throw new AssertionError(
                                            "Non-canonical quad for id=" + id + " on thread " + tid
                                        );
                                    }
                                }
                            } else if (recorded != canon) {
                                throw new AssertionError(
                                    "Identity mismatch for id=" + id + " on thread " + tid
                                );
                            }
                            if (canon[0] != candidate[0] || canon[31] != candidate[31]) {
                                throw new AssertionError("Data corruption for id=" + id);
                            }
                        }
                    } catch (Throwable ex) {
                        firstError.compareAndSet(null, ex);
                    } finally {
                        done.countDown();
                    }
                }
            };
            worker.setDaemon(true);
            worker.start();
        }
        check(ready.await(10L, TimeUnit.SECONDS), "stress workers ready");
        long startNs = System.nanoTime();
        go.countDown();
        check(done.await(60L, TimeUnit.SECONDS), "stress workers finished");
        long elapsedNs = System.nanoTime() - startNs;

        Throwable err = firstError.get();
        if (err != null) {
            fail("8-thread interner stress failed: " + err);
            return;
        }
        StatsSnapshot snap = interner.stats(PoolKind.QUAD_VERTICES);
        long expectedTotal = (long) threads * (long) opsPerThread;
        checkEq(expectedTotal, snap.totalRequests(), "stress totalRequests");
        checkEq((long) unique, snap.misses(), "stress misses == unique");
        checkEq(expectedTotal - (long) unique, snap.hits(), "stress hits");
        checkEq((long) unique, snap.liveEntries(), "stress liveEntries == unique");

        double ms = (double) elapsedNs / 1_000_000.0;
        System.out.println(String.format(
            Locale.ROOT,
            "[bench] 8-thread stress 800k ops: %.2f ms (%.0f ops/s)",
            Double.valueOf(ms),
            Double.valueOf((double) expectedTotal / (ms / 1000.0))
        ));
    }

    private static void testInternerConcurrentReloadRace() throws Exception {
        final VesselMemoryInterner interner = new VesselMemoryInterner(32, 256);
        final AtomicBoolean stop = new AtomicBoolean(false);
        final AtomicReference<Throwable> firstError = new AtomicReference<Throwable>();
        final CountDownLatch done = new CountDownLatch(5);

        for (int t = 0; t < 4; t++) {
            final int tid = t;
            Thread w = new Thread("reload-race-" + tid) {
                @Override
                public void run() {
                    try {
                        for (int i = 0; i < 20_000; i++) {
                            int id = (i + tid * 31) & 511;
                            int[] q = makeQuad(id, 8);
                            int[] c = interner.internQuadVertices(q, true);
                            if (!Arrays.equals(q, c)) {
                                throw new AssertionError("Reload race quad mismatch");
                            }
                            interner.internPath("block/p_" + id);
                        }
                    } catch (Throwable ex) {
                        firstError.compareAndSet(null, ex);
                    } finally {
                        done.countDown();
                    }
                }
            };
            w.setDaemon(true);
            w.start();
        }
        Thread reloader = new Thread("reload-race-purge") {
            @Override
            public void run() {
                try {
                    int n = 0;
                    while (!stop.get() && n < 200) {
                        if ((n & 1) == 0) {
                            interner.onResourceReload();
                        } else {
                            interner.expunge();
                        }
                        n++;
                        Thread.yield();
                    }
                } catch (Throwable ex) {
                    firstError.compareAndSet(null, ex);
                } finally {
                    done.countDown();
                }
            }
        };
        reloader.setDaemon(true);
        reloader.start();

        check(done.await(30L, TimeUnit.SECONDS), "reload race completed");
        stop.set(true);
        if (firstError.get() != null) {
            fail("reload race error: " + firstError.get());
            return;
        }
        interner.onResourceReload();
        StatsSnapshot snap = interner.stats();
        checkEq(0L, snap.liveEntries(), "reload race final liveEntries == 0");
        checkEq(snap.hits() + snap.misses(), snap.totalRequests(), "reload race total invariant");
        check(
            interner.stats(PoolKind.IDENTIFIER_STRINGS).liveEntries() <= 256L,
            "reload race identifier pool bounded"
        );
    }

    private static final class CollidingEqualsKey {
        final int id;
        final int hash;
        final Runnable onEquals;
        int equalsCalls;

        CollidingEqualsKey(int id, Runnable onEquals) {
            this(id, 42, onEquals);
        }

        CollidingEqualsKey(int id, int hash, Runnable onEquals) {
            this.id = id;
            this.hash = hash;
            this.onEquals = onEquals;
        }

        @Override
        public int hashCode() {
            return hash;
        }

        @Override
        public boolean equals(Object other) {
            equalsCalls++;
            if (onEquals != null) {
                onEquals.run();
            }
            return (other instanceof CollidingEqualsKey) && ((CollidingEqualsKey) other).id == this.id;
        }
    }

    private static void testInternerReentrantEqualsOnWorldUnload() {
        // 1. Two unequal rows with identical hash; stored element's equals() calls onWorldUnload()
        //    on the 2nd comparison (inside the reentrant synchronized stripe lock).
        final VesselMemoryInterner interner = new VesselMemoryInterner(16, 1024);
        final int[] eqCount = new int[1];
        CollidingEqualsKey keyA = new CollidingEqualsKey(1, new Runnable() {
            @Override
            public void run() {
                eqCount[0]++;
                if (eqCount[0] == 2) {
                    interner.onWorldUnload();
                }
            }
        });
        Object[] rowA = new Object[] { keyA };
        Object[] rowB = new Object[] { new CollidingEqualsKey(2, null) };
        Object[] rowBEqual = new Object[] { new CollidingEqualsKey(2, null) };
        Object[] rowAEqual = new Object[] { new CollidingEqualsKey(1, null) };

        check(interner.internStateRow(rowA) == rowA, "rowA inserted");
        checkEq(1L, interner.stats(PoolKind.STATE_ROWS).liveEntries(), "live == 1 after rowA");

        Object[] r2 = interner.internStateRow(rowB);
        check(eqCount[0] == 2, "reentrant onWorldUnload triggered on 2nd comparison (inside lock)");
        check(r2 == rowB, "rowB returned after reentrant onWorldUnload retry");
        checkEq(1L, interner.stats(PoolKind.STATE_ROWS).liveEntries(),
            "live == 1 after retry into fresh table (not detached)");

        Object[] r3 = interner.internStateRow(rowBEqual);
        check(r3 == r2, "subsequent equal row hits canonical rowB in fresh table");
        checkEq(1L, interner.stats(PoolKind.STATE_ROWS).liveEntries(),
            "live stays 1 (no inflated count from detached table insert)");

        Object[] r4 = interner.internStateRow(rowAEqual);
        check(r4 != rowA && r4 == rowAEqual, "pre-unload rowA is not retained in fresh table");
        checkEq(2L, interner.stats(PoolKind.STATE_ROWS).liveEntries(), "live == 2 after rowAEqual");

        // 2. Reentrant onShutdown() on 2nd comparison returns input untouched with live == 0.
        final VesselMemoryInterner shut = new VesselMemoryInterner(16, 1024);
        final int[] shutCount = new int[1];
        Object[] sA = new Object[] { new CollidingEqualsKey(10, new Runnable() {
            @Override
            public void run() {
                if (++shutCount[0] == 2) {
                    shut.onShutdown();
                }
            }
        }) };
        Object[] sB = new Object[] { new CollidingEqualsKey(11, null) };
        shut.internStateRow(sA);
        check(shut.internStateRow(sB) == sB, "reentrant onShutdown returns input untouched");
        check(shut.isShutdown(), "interner marked shutdown");
        checkEq(0L, shut.stats(PoolKind.STATE_ROWS).liveEntries(), "live == 0 after reentrant onShutdown");

        // 3. Reentrant insert of an equal row inside equals() hits the reentrantly inserted entry.
        final VesselMemoryInterner dup = new VesselMemoryInterner(16, 1024);
        final int[] dupCount = new int[1];
        final Object[] innerRow = new Object[] { new CollidingEqualsKey(22, null) };
        Object[] dA = new Object[] { new CollidingEqualsKey(21, new Runnable() {
            @Override
            public void run() {
                if (++dupCount[0] == 2) {
                    dup.internStateRow(innerRow);
                }
            }
        }) };
        Object[] dB = new Object[] { new CollidingEqualsKey(22, null) };
        dup.internStateRow(dA);
        Object[] dRes = dup.internStateRow(dB);
        check(dRes == innerRow, "reentrant equal insert returns inner canonical row without duplicating");
        checkEq(2L, dup.stats(PoolKind.STATE_ROWS).liveEntries(), "live == 2 (dA + innerRow)");

        // 4. Always-mutating equals() terminates cleanly via bounded retry cap without corrupting count.
        final VesselMemoryInterner spam = new VesselMemoryInterner(16, 1024);
        final int[] spamSeq = new int[1];
        final boolean[] inSpam = new boolean[1];
        Object[] pA = new Object[] { new CollidingEqualsKey(31, new Runnable() {
            @Override
            public void run() {
                if (!inSpam[0] && spamSeq[0] < 20) {
                    inSpam[0] = true;
                    try {
                        spam.internStateRow(new Object[] { new CollidingEqualsKey(100 + spamSeq[0]++, null) });
                    } finally {
                        inSpam[0] = false;
                    }
                }
            }
        }) };
        Object[] pB = new Object[] { new CollidingEqualsKey(32, null) };
        spam.internStateRow(pA);
        Object[] pRes = spam.internStateRow(pB);
        check(pRes == pB, "always-mutating equals aborts cleanly and returns input");
        checkEq(1L + (long) spamSeq[0], spam.stats(PoolKind.STATE_ROWS).liveEntries(),
            "live count matches only actually inserted rows");
    }

    private static void testInternerCrossStripeEqualsShutdownNoDeadlock() throws Exception {
        final VesselMemoryInterner interner = new VesselMemoryInterner(2, 1024);
        int hashStripe0 = -1;
        int hashStripe1 = -1;
        for (int h = 0; h < 1024 && (hashStripe0 < 0 || hashStripe1 < 0); h++) {
            Object[] probe = new Object[] { new CollidingEqualsKey(0, h, null) };
            int s = interner.stateRowStripeIndex(probe);
            if (s == 0 && hashStripe0 < 0) {
                hashStripe0 = h;
            } else if (s == 1 && hashStripe1 < 0) {
                hashStripe1 = h;
            }
        }
        check(hashStripe0 >= 0 && hashStripe1 >= 0, "found colliding row hashes for stripes 0 and 1");

        final CyclicBarrier bothInSlowEquals = new CyclicBarrier(2);
        final AtomicReference<Throwable> err = new AtomicReference<Throwable>();
        final int[] eqCalls = new int[2];
        final AtomicBoolean[] passedBarrier = new AtomicBoolean[] { new AtomicBoolean(), new AtomicBoolean() };

        final Object[] rowA0 = new Object[] { new CollidingEqualsKey(1, hashStripe0, new Runnable() {
            @Override
            public void run() {
                if (++eqCalls[0] == 2) {
                    try {
                        bothInSlowEquals.await(4L, TimeUnit.SECONDS);
                        passedBarrier[0].set(true);
                    } catch (InterruptedException | BrokenBarrierException | TimeoutException ex) {
                        err.compareAndSet(null, ex);
                        return;
                    }
                    interner.onShutdown();
                }
            }
        }) };
        final Object[] rowA1 = new Object[] { new CollidingEqualsKey(10, hashStripe1, new Runnable() {
            @Override
            public void run() {
                if (++eqCalls[1] == 2) {
                    try {
                        bothInSlowEquals.await(4L, TimeUnit.SECONDS);
                        passedBarrier[1].set(true);
                    } catch (InterruptedException | BrokenBarrierException | TimeoutException ex) {
                        err.compareAndSet(null, ex);
                        return;
                    }
                    interner.onShutdown();
                }
            }
        }) };
        final Object[] rowB0 = new Object[] { new CollidingEqualsKey(2, hashStripe0, null) };
        final Object[] rowB1 = new Object[] { new CollidingEqualsKey(11, hashStripe1, null) };

        check(interner.internStateRow(rowA0) == rowA0, "stripe 0 seed inserted");
        check(interner.internStateRow(rowA1) == rowA1, "stripe 1 seed inserted");

        final Object[][] results = new Object[2][];
        Thread t0 = new Thread(new Runnable() {
            @Override
            public void run() {
                results[0] = interner.internStateRow(rowB0);
            }
        }, "interner-xstripe-0");
        Thread t1 = new Thread(new Runnable() {
            @Override
            public void run() {
                results[1] = interner.internStateRow(rowB1);
            }
        }, "interner-xstripe-1");
        t0.setDaemon(true);
        t1.setDaemon(true);
        t0.start();
        t1.start();
        t0.join(5000L);
        t1.join(5000L);

        check(!t0.isAlive() && !t1.isAlive(), "cross-stripe equals -> onShutdown finished within 5s (no deadlock)");
        if (err.get() != null) {
            err.get().printStackTrace(System.err);
        }
        check(err.get() == null, "cross-stripe equals -> onShutdown barrier error-free");
        check(passedBarrier[0].get() && passedBarrier[1].get(),
            "both threads overlapped in slow-path equals before calling onShutdown");
        check(results[0] == rowB0, "stripe 0 caller received input untouched after shutdown");
        check(results[1] == rowB1, "stripe 1 caller received input untouched after shutdown");
        check(interner.isShutdown(), "interner marked shutdown after cross-stripe shutdown");
        checkEq(0L, interner.stats(PoolKind.STATE_ROWS).liveEntries(),
            "live == 0 after cross-stripe equals -> onShutdown");
    }

    private static void testRenderKeyPackUnpack() {
        long k = RenderKey.pack(
            RenderKey.MAX_SHADER_ID,
            RenderKey.MAX_TEXTURE_ID,
            RenderKey.BLEND_TRANSLUCENT,
            RenderKey.DEPTH_LESS,
            0xABCD,
            RenderKey.MAX_LAYER_ORDER
        );
        checkEq(RenderKey.MAX_SHADER_ID, RenderKey.shaderId(k), "key shaderId");
        checkEq(RenderKey.MAX_TEXTURE_ID, RenderKey.textureId(k), "key textureId");
        checkEq(RenderKey.BLEND_TRANSLUCENT, RenderKey.blendMode(k), "key blendMode");
        checkEq(RenderKey.DEPTH_LESS, RenderKey.depthTest(k), "key depthTest");
        checkEq(0xABCD, RenderKey.scissorHash(k), "key scissorHash");
        checkEq(RenderKey.MAX_LAYER_ORDER, RenderKey.layerOrder(k), "key layerOrder");

        long k2 = RenderKey.withScissorHash(k, 0x12345678);
        checkEq(0x5678, RenderKey.scissorHash(k2), "withScissorHash masks 16 bits");
        checkEq(RenderKey.MAX_TEXTURE_ID, RenderKey.textureId(k2), "withScissorHash preserves textureId");
        long k3 = RenderKey.withLayerOrder(k2, 7);
        checkEq(7, RenderKey.layerOrder(k3), "withLayerOrder");
        checkEq(0x5678, RenderKey.scissorHash(k3), "withLayerOrder preserves scissorHash");

        long kb = RenderKey.pack(1, 2, RenderKey.BLEND_NONE, true, 0, 0);
        checkEq(RenderKey.DEPTH_LEQUAL, RenderKey.depthTest(kb), "bool depthTest true -> LEQUAL");
        long kbf = RenderKey.pack(1, 2, RenderKey.BLEND_NONE, false, 0, 0);
        checkEq(RenderKey.DEPTH_DISABLED, RenderKey.depthTest(kbf), "bool depthTest false -> DISABLED");

        expectThrows(IllegalArgumentException.class, "shaderId overflow",
            () -> RenderKey.pack(RenderKey.MAX_SHADER_ID + 1, 0, 0, 0, 0, 0));
        expectThrows(IllegalArgumentException.class, "textureId negative",
            () -> RenderKey.pack(0, -1, 0, 0, 0, 0));
        expectThrows(IllegalArgumentException.class, "layerOrder overflow",
            () -> RenderKey.pack(0, 0, 0, 0, 0, 256));
    }

    private static void testBatcher1000GlyphsCollapseToOne() {
        RecordingSink sink = new RecordingSink();
        VesselImmediateBatcher batcher = new VesselImmediateBatcher(sink);
        long glyphKey = RenderKey.pack(1, 42, RenderKey.BLEND_TRANSLUCENT, false, 0, 1);
        final int quadBytes = 112; // 4 vertices * 28 bytes
        final int count = 1_000;
        byte[] expectedAll = new byte[count * quadBytes];

        for (int i = 0; i < count; i++) {
            byte[] quad = makeVertexBytes(i, quadBytes);
            System.arraycopy(quad, 0, expectedAll, i * quadBytes, quadBytes);
            float x = (float) (i * 8);
            batcher.begin(glyphKey);
            // Adjacent touching edges [x, x+8) must NOT trigger overlap.
            batcher.emitQuad(quad, quadBytes, x, 0f, x + 8f, 8f);
            batcher.end();
        }
        checkEq(1, batcher.pendingDrawCount(), "1 pending draw before flush");
        checkEq(count, batcher.pendingQuadCount(), "1000 pending quads before flush");

        int flushed = batcher.flushAll();
        checkEq(1, flushed, "flushAll returns 1");
        checkEq(1, sink.draws.size(), "1000 glyphs -> 1 draw call");
        RecordedDraw draw = sink.draws.get(0);
        checkEq(glyphKey, draw.renderKey, "draw renderKey");
        checkEq(count * 4, draw.vertexCount, "draw vertexCount");
        checkEq(count, draw.quadCount, "draw quadCount");
        check(Arrays.equals(expectedAll, draw.bytes), "1000 glyphs byte-for-byte exact");

        BatchStats stats = batcher.stats();
        checkEq(1_000L, stats.submittedQuads(), "submittedQuads");
        checkEq(1_000L, stats.submittedDraws(), "submittedDraws");
        checkEq(1L, stats.flushedDraws(), "flushedDraws");
        checkEq(0L, stats.overlapFlushes(), "overlapFlushes");
        check(Math.abs(stats.drawCallReductionPct() - 99.9) < 0.001, "99.9% draw reduction");
    }

    private static void testBatcher500InterleavedNonOverlapping() {
        RecordingSink sink = new RecordingSink();
        VesselImmediateBatcher batcher = new VesselImmediateBatcher(sink);
        long bgKey = RenderKey.pack(1, 10, RenderKey.BLEND_TRANSLUCENT, false, 0, 0);
        long glyphKey = RenderKey.pack(2, 11, RenderKey.BLEND_TRANSLUCENT, false, 0, 1);
        final int quadBytes = 64;
        byte[] expectedBg = new byte[250 * quadBytes];
        byte[] expectedGlyph = new byte[250 * quadBytes];
        int bgIdx = 0;
        int glyphIdx = 0;

        for (int i = 0; i < 500; i++) {
            float x = (float) (i * 10);
            byte[] quad = makeVertexBytes(10_000 + i, quadBytes);
            if ((i & 1) == 0) {
                System.arraycopy(quad, 0, expectedBg, bgIdx * quadBytes, quadBytes);
                bgIdx++;
                batcher.begin(bgKey);
                batcher.emitQuad(quad, quadBytes, x, 0f, x + 8f, 8f);
                batcher.end();
            } else {
                System.arraycopy(quad, 0, expectedGlyph, glyphIdx * quadBytes, quadBytes);
                glyphIdx++;
                batcher.begin(glyphKey);
                batcher.emitQuad(quad, quadBytes, x, 0f, x + 8f, 8f);
                batcher.end();
            }
        }
        batcher.flushAll();
        checkEq(2, sink.draws.size(), "500 interleaved non-overlapping -> 2 draws");
        checkEq(bgKey, sink.draws.get(0).renderKey, "first draw is bgKey");
        checkEq(glyphKey, sink.draws.get(1).renderKey, "second draw is glyphKey");
        check(Arrays.equals(expectedBg, sink.draws.get(0).bytes), "bg bytes exact");
        check(Arrays.equals(expectedGlyph, sink.draws.get(1).bytes), "glyph bytes exact");
        checkEq(0L, batcher.stats().overlapFlushes(), "zero overlap flushes");
        check(Math.abs(batcher.stats().drawCallReductionPct() - 99.6) < 0.001, "99.6% reduction");

        // Gap test: background placed inside the empty gap between two glyphs must NOT flush.
        sink.draws.clear();
        batcher.reset();
        byte[] q = makeVertexBytes(1, 32);
        batcher.begin(glyphKey);
        batcher.emitQuad(q, 32, 0f, 0f, 10f, 10f);
        batcher.emitQuad(q, 32, 100f, 0f, 110f, 10f);
        batcher.end();
        batcher.begin(bgKey);
        batcher.emitQuad(q, 32, 40f, 0f, 60f, 10f);
        batcher.end();
        batcher.flushAll();
        checkEq(2, sink.draws.size(), "gap between glyphs avoids false overlap");
        checkEq(0L, batcher.stats().overlapFlushes(), "gap test zero overlap flushes");
    }

    private static void testBatcherMultiChunkNonContiguousGather() {
        RecordingSink sink = new RecordingSink();
        VesselImmediateBatcher batcher = new VesselImmediateBatcher(sink, 256, 32 * 1024, 64);
        long kA = RenderKey.pack(1, 1, 0, false, 0, 0);
        long kB = RenderKey.pack(1, 2, 0, false, 0, 0);
        final int quadBytes = 100; // Larger than 64-byte chunk to force multi-chunk interleaving.
        final int perKey = 40;
        byte[] expA = new byte[perKey * quadBytes];
        byte[] expB = new byte[perKey * quadBytes];

        for (int i = 0; i < perKey; i++) {
            byte[] a = makeVertexBytes(i * 2, quadBytes);
            byte[] b = makeVertexBytes(i * 2 + 1, quadBytes);
            System.arraycopy(a, 0, expA, i * quadBytes, quadBytes);
            System.arraycopy(b, 0, expB, i * quadBytes, quadBytes);

            float x = (float) (i * 20);
            batcher.begin(kA);
            batcher.emitQuad(a, quadBytes, x, 0f, x + 8f, 8f);
            batcher.end();
            batcher.begin(kB);
            batcher.emitQuad(b, quadBytes, x + 10f, 0f, x + 18f, 8f);
            batcher.end();
        }
        batcher.flushAll();
        checkEq(2, sink.draws.size(), "non-contiguous interleaved -> 2 gathered draws");
        check(Arrays.equals(expA, sink.draws.get(0).bytes), "non-contiguous kA bytes exact");
        check(Arrays.equals(expB, sink.draws.get(1).bytes), "non-contiguous kB bytes exact");
    }

    private static void testBatcherOverlapPreservesPaintersOrder() {
        RecordingSink sink = new RecordingSink();
        VesselImmediateBatcher batcher = new VesselImmediateBatcher(sink);
        long bg = RenderKey.pack(1, 1, RenderKey.BLEND_TRANSLUCENT, false, 0, 0);
        long text = RenderKey.pack(2, 2, RenderKey.BLEND_TRANSLUCENT, false, 0, 1);
        long sidebar = RenderKey.pack(1, 3, RenderKey.BLEND_TRANSLUCENT, false, 0, 0);
        byte[] q = makeVertexBytes(5, 32);

        // Simple 2-layer [bg, text].
        batcher.begin(bg);
        batcher.emitQuad(q, 32, 0f, 0f, 100f, 100f);
        batcher.end();
        batcher.begin(text);
        batcher.emitQuad(q, 32, 10f, 10f, 50f, 20f);
        batcher.end();
        checkEq(1, sink.draws.size(), "bg flushed immediately on text overlap");
        checkEq(bg, sink.draws.get(0).renderKey, "first flushed is bg");
        batcher.flushAll();
        checkEq(2, sink.draws.size(), "total 2 draws");
        checkEq(text, sink.draws.get(1).renderKey, "second flushed is text");
        checkEq(1L, batcher.stats().overlapFlushes(), "1 overlap flush");

        // 3-layer [bg, text, bg] overlapping at same region.
        sink.draws.clear();
        batcher.reset();
        batcher.begin(bg);
        batcher.emitQuad(q, 32, 0f, 0f, 50f, 50f);
        batcher.end();
        batcher.begin(text);
        batcher.emitQuad(q, 32, 10f, 10f, 40f, 40f);
        batcher.end();
        batcher.begin(bg);
        batcher.emitQuad(q, 32, 15f, 15f, 35f, 35f);
        batcher.end();
        batcher.flushAll();
        checkEq(3, sink.draws.size(), "3-layer overlap -> 3 draws");
        checkEq(bg, sink.draws.get(0).renderKey, "layer 0 bg");
        checkEq(text, sink.draws.get(1).renderKey, "layer 1 text");
        checkEq(bg, sink.draws.get(2).renderKey, "layer 2 bg");
        checkEq(2L, batcher.stats().overlapFlushes(), "2 overlap flushes");

        // Selective flush: unrelated sidebar remains batched when text overlaps bg.
        sink.draws.clear();
        batcher.reset();
        batcher.begin(bg);
        batcher.emitQuad(q, 32, 0f, 0f, 100f, 100f);
        batcher.end();
        batcher.begin(sidebar);
        batcher.emitQuad(q, 32, 200f, 0f, 250f, 100f);
        batcher.end();
        batcher.begin(text);
        batcher.emitQuad(q, 32, 10f, 10f, 50f, 20f);
        batcher.end();
        batcher.begin(sidebar);
        batcher.emitQuad(q, 32, 200f, 110f, 250f, 150f);
        batcher.end();
        batcher.flushAll();
        checkEq(3, sink.draws.size(), "unrelated sidebar stays merged (3 draws total)");
        checkEq(bg, sink.draws.get(0).renderKey, "bg first");
        checkEq(sidebar, sink.draws.get(1).renderKey, "sidebar second");
        checkEq(2, sink.draws.get(1).quadCount, "sidebar merged 2 quads");
        checkEq(text, sink.draws.get(2).renderKey, "text after bg");
    }

    private static void testBatcher3dOpaqueVsTranslucentOverlap() {
        RecordingSink sink = new RecordingSink();
        VesselImmediateBatcher batcher = new VesselImmediateBatcher(sink);
        long chest = RenderKey.pack(1, 100, RenderKey.BLEND_NONE, RenderKey.DEPTH_LEQUAL, 0, 0);
        long sign = RenderKey.pack(1, 101, RenderKey.BLEND_NONE, RenderKey.DEPTH_LEQUAL, 0, 0);
        byte[] q = makeVertexBytes(7, 32);

        // Opaque depth-tested 3D BlockEntities with same (x, y) and disjoint Z do NOT flush.
        batcher.begin(chest);
        batcher.emitQuad(q, 0, 32, 0f, 0f, 0f, 10f, 10f, 1f);
        batcher.end();
        batcher.begin(sign);
        batcher.emitQuad(q, 0, 32, 0f, 0f, 5f, 10f, 10f, 6f);
        batcher.end();
        batcher.flushAll();
        checkEq(0L, batcher.stats().overlapFlushes(), "opaque 3D disjoint Z: 0 overlap flushes");

        // Opaque depth-tested 2D quads at same z = 0 DO flush on (x, y) overlap.
        sink.draws.clear();
        batcher.reset();
        batcher.begin(chest);
        batcher.emitQuad(q, 32, 0f, 0f, 10f, 10f);
        batcher.end();
        batcher.begin(sign);
        batcher.emitQuad(q, 32, 2f, 2f, 8f, 8f);
        batcher.end();
        batcher.flushAll();
        checkEq(1L, batcher.stats().overlapFlushes(), "opaque coplanar z=0 overlap flushes");

        // Translucent 3D quads with same (x, y) and disjoint Z DO flush (alpha depends on 2D order).
        long glassA = RenderKey.pack(1, 102, RenderKey.BLEND_TRANSLUCENT, RenderKey.DEPTH_LEQUAL, 0, 0);
        long glassB = RenderKey.pack(1, 103, RenderKey.BLEND_TRANSLUCENT, RenderKey.DEPTH_LEQUAL, 0, 0);
        sink.draws.clear();
        batcher.reset();
        batcher.begin(glassA);
        batcher.emitQuad(q, 0, 32, 0f, 0f, 0f, 10f, 10f, 1f);
        batcher.end();
        batcher.begin(glassB);
        batcher.emitQuad(q, 0, 32, 0f, 0f, 5f, 10f, 10f, 6f);
        batcher.end();
        batcher.flushAll();
        checkEq(1L, batcher.stats().overlapFlushes(), "translucent 3D disjoint Z still flushes");
        checkEq(glassA, sink.draws.get(0).renderKey, "glassA before glassB");
        checkEq(glassB, sink.draws.get(1).renderKey, "glassB second");
    }

    private static void testBatcherD24QuantizationAndDepthNoWrite() {
        long keyA = RenderKey.pack(1, 200, RenderKey.BLEND_NONE, RenderKey.DEPTH_LEQUAL, 0, 0);
        long keyB = RenderKey.pack(1, 201, RenderKey.BLEND_NONE, RenderKey.DEPTH_LEQUAL, 0, 0);
        byte[] qA1 = makeVertexBytes(11, 32);
        byte[] qB = makeVertexBytes(22, 32);
        byte[] qA2 = makeVertexBytes(33, 32);

        // 1. Overlapping opaque A, B, A at 0.8f, 0.25f, Math.nextUp(0.25f):
        //    the latter two collide in D24 (4194304) and must flush in exact order A1, B, A2.
        float zNear = 0.25f;
        float zNearUp = Math.nextUp(zNear);
        check(zNearUp > zNear, "Math.nextUp(0.25f) > 0.25f in float");
        RecordingSink sink = new RecordingSink();
        VesselImmediateBatcher batcher = new VesselImmediateBatcher(sink);
        batcher.begin(keyA);
        batcher.emitQuad(qA1, 0, 32, 0f, 0f, 0.8f, 10f, 10f, 0.8f);
        batcher.end();
        batcher.begin(keyB);
        batcher.emitQuad(qB, 0, 32, 0f, 0f, zNear, 10f, 10f, zNear);
        batcher.end();
        batcher.begin(keyA);
        batcher.emitQuad(qA2, 0, 32, 0f, 0f, zNearUp, 10f, 10f, zNearUp);
        batcher.end();
        batcher.flushAll();
        checkEq(3, sink.draws.size(), "D24-close LEQUAL emits 3 draws");
        checkEq(keyA, sink.draws.get(0).renderKey, "draw 0 is A1");
        check(Arrays.equals(qA1, sink.draws.get(0).bytes), "draw 0 payload is A1");
        checkEq(keyB, sink.draws.get(1).renderKey, "draw 1 is B");
        check(Arrays.equals(qB, sink.draws.get(1).bytes), "draw 1 payload is B");
        checkEq(keyA, sink.draws.get(2).renderKey, "draw 2 is A2");
        check(Arrays.equals(qA2, sink.draws.get(2).bytes), "draw 2 payload is A2");

        // 2. Same with DEPTH_LESS.
        long lessA = RenderKey.pack(1, 200, RenderKey.BLEND_NONE, RenderKey.DEPTH_LESS, 0, 0);
        long lessB = RenderKey.pack(1, 201, RenderKey.BLEND_NONE, RenderKey.DEPTH_LESS, 0, 0);
        sink.draws.clear();
        batcher.reset();
        batcher.begin(lessA);
        batcher.emitQuad(qA1, 0, 32, 0f, 0f, 0.8f, 10f, 10f, 0.8f);
        batcher.end();
        batcher.begin(lessB);
        batcher.emitQuad(qB, 0, 32, 0f, 0f, zNear, 10f, 10f, zNear);
        batcher.end();
        batcher.begin(lessA);
        batcher.emitQuad(qA2, 0, 32, 0f, 0f, zNearUp, 10f, 10f, zNearUp);
        batcher.end();
        batcher.flushAll();
        checkEq(3, sink.draws.size(), "D24-close LESS emits 3 draws");
        check(Arrays.equals(qA1, sink.draws.get(0).bytes)
                && Arrays.equals(qB, sink.draws.get(1).bytes)
                && Arrays.equals(qA2, sink.draws.get(2).bytes),
            "D24-close LESS preserves exact A1, B, A2 order");

        // 3. Exact D24_EPSILON separation is NOT strictly disjoint -> flushes A1, B, A2.
        float zExactEps = zNear + VesselImmediateBatcher.D24_EPSILON;
        sink.draws.clear();
        batcher.reset();
        batcher.begin(keyA);
        batcher.emitQuad(qA1, 0, 32, 0f, 0f, 0.8f, 10f, 10f, 0.8f);
        batcher.end();
        batcher.begin(keyB);
        batcher.emitQuad(qB, 0, 32, 0f, 0f, zNear, 10f, 10f, zNear);
        batcher.end();
        batcher.begin(keyA);
        batcher.emitQuad(qA2, 0, 32, 0f, 0f, zExactEps, 10f, 10f, zExactEps);
        batcher.end();
        batcher.flushAll();
        checkEq(3, sink.draws.size(), "gap == D24_EPSILON flushes A1, B, A2");

        // 4. Strictly larger than D24_EPSILON stays batched (0 overlap flushes).
        float zPastEps = zNear + 2.0f * VesselImmediateBatcher.D24_EPSILON;
        sink.draws.clear();
        batcher.reset();
        batcher.begin(keyA);
        batcher.emitQuad(qA1, 0, 32, 0f, 0f, 0.8f, 10f, 10f, 0.8f);
        batcher.end();
        batcher.begin(keyB);
        batcher.emitQuad(qB, 0, 32, 0f, 0f, zNear, 10f, 10f, zNear);
        batcher.end();
        batcher.begin(keyA);
        batcher.emitQuad(qA2, 0, 32, 0f, 0f, zPastEps, 10f, 10f, zPastEps);
        batcher.end();
        batcher.flushAll();
        checkEq(0L, batcher.stats().overlapFlushes(), "gap > D24_EPSILON stays batched");
        checkEq(2, sink.draws.size(), "gap > D24_EPSILON merges A1+A2 into 1 draw");

        // 5. DEPTH_NO_WRITE disables Z-disjoint reordering even when Z is far apart.
        long noWriteB = RenderKey.pack(
            1, 201, RenderKey.BLEND_NONE, RenderKey.DEPTH_LEQUAL | RenderKey.DEPTH_NO_WRITE, 0, 0);
        sink.draws.clear();
        batcher.reset();
        batcher.begin(keyA);
        batcher.emitQuad(qA1, 0, 32, 0f, 0f, 0.0f, 10f, 10f, 1.0f);
        batcher.end();
        batcher.begin(noWriteB);
        batcher.emitQuad(qB, 0, 32, 0f, 0f, 5.0f, 10f, 10f, 6.0f);
        batcher.end();
        batcher.flushAll();
        checkEq(1L, batcher.stats().overlapFlushes(), "DEPTH_NO_WRITE flushes on XY overlap");
        checkEq(keyA, sink.draws.get(0).renderKey, "DEPTH_NO_WRITE preserves A before B");
        checkEq(noWriteB, sink.draws.get(1).renderKey, "DEPTH_NO_WRITE preserves B after A");

        // 6. Equal positive infinity flushes conservatively (Inf - Inf is NaN).
        sink.draws.clear();
        batcher.reset();
        batcher.begin(keyA);
        batcher.emitQuad(qA1, 0, 32, 0f, 0f, Float.POSITIVE_INFINITY, 10f, 10f, Float.POSITIVE_INFINITY);
        batcher.end();
        batcher.begin(keyB);
        batcher.emitQuad(qB, 0, 32, 0f, 0f, Float.POSITIVE_INFINITY, 10f, 10f, Float.POSITIVE_INFINITY);
        batcher.end();
        batcher.flushAll();
        checkEq(1L, batcher.stats().overlapFlushes(), "+Inf vs +Inf flushes conservatively");
    }

    private static void testBatcherScissorFlushesAndIntersection() {
        RecordingSink sink = new RecordingSink();
        VesselImmediateBatcher batcher = new VesselImmediateBatcher(sink);
        long key = RenderKey.pack(1, 5, 0, false, 0, 0);
        byte[] q = makeVertexBytes(9, 32);

        check(!batcher.hasScissor(), "no initial scissor");
        batcher.begin(key);
        batcher.emitQuad(q, 32, 0f, 0f, 10f, 10f);
        batcher.end();

        batcher.pushScissor(10, 10, 50, 50);
        check(batcher.hasScissor(), "scissor active");
        checkEq(1, batcher.scissorDepth(), "scissor depth 1");
        checkEq(1, sink.draws.size(), "pushScissor flushed pending quad");
        checkEq(1L, batcher.stats().scissorFlushes(), "scissorFlushes == 1");
        check(batcher.currentScissorHash() != 0, "scissor hash non-zero");

        batcher.begin(key);
        batcher.emitQuad(q, 32, 20f, 20f, 30f, 30f);
        batcher.end();
        // Pushing identical (or wider superset) scissor produces identical effective rect -> no flush.
        batcher.pushScissor(0, 0, 100, 100);
        checkEq(1, sink.draws.size(), "unchanged effective scissor does not flush");
        checkEq(1L, batcher.stats().scissorFlushes(), "scissorFlushes still 1");
        checkEq(10, batcher.scissorX(), "intersected scissor x");
        checkEq(50, batcher.scissorWidth(), "intersected scissor w");

        // Tighter nested scissor intersects and flushes.
        batcher.pushScissor(25, 30, 100, 10);
        checkEq(2, sink.draws.size(), "tighter nested scissor flushed");
        checkEq(2L, batcher.stats().scissorFlushes(), "scissorFlushes == 2");
        checkEq(25, batcher.scissorX(), "nested x");
        checkEq(30, batcher.scissorY(), "nested y");
        checkEq(35, batcher.scissorWidth(), "nested w = min(60, 125) - 25");
        checkEq(10, batcher.scissorHeight(), "nested h");

        // Disjoint nested scissor collapses to 0x0.
        batcher.pushScissor(500, 500, 10, 10);
        checkEq(0, batcher.scissorWidth(), "disjoint scissor w == 0");
        checkEq(0, batcher.scissorHeight(), "disjoint scissor h == 0");

        batcher.popScissor();
        batcher.popScissor();
        batcher.begin(key);
        batcher.emitQuad(q, 32, 12f, 12f, 18f, 18f);
        batcher.end();
        batcher.popScissor(); // Same effective rect as parent -> no flush.
        checkEq(2, sink.draws.size(), "pop to identical scissor does not flush");
        batcher.popScissor(); // Back to unscissored -> flushes.
        checkEq(3, sink.draws.size(), "pop to unscissored flushes");
        check(!batcher.hasScissor(), "scissor stack empty");

        expectThrows(IllegalStateException.class, "popScissor on empty stack", batcher::popScissor);
        expectThrows(IllegalArgumentException.class, "negative scissor width", () -> batcher.pushScissor(0, 0, -1, 10));
    }

    private static void testBatcherBufferCapAutoFlush() {
        RecordingSink sink = new RecordingSink();
        VesselImmediateBatcher batcher = new VesselImmediateBatcher(sink, 256, 1024, 64);
        long key = RenderKey.pack(1, 20, 0, false, 0, 0);
        final int quadBytes = 128;
        final int count = 20;
        byte[] expectedAll = new byte[count * quadBytes];

        for (int i = 0; i < count; i++) {
            byte[] q = makeVertexBytes(500 + i, quadBytes);
            System.arraycopy(q, 0, expectedAll, i * quadBytes, quadBytes);
            float x = (float) (i * 10);
            batcher.begin(key);
            batcher.emitQuad(q, quadBytes, x, 0f, x + 8f, 8f);
            batcher.end();
        }
        batcher.flushAll();

        BatchStats stats = batcher.stats();
        check(stats.maxArenaBytes() <= 1024L, "maxArenaBytes <= 1024, got " + stats.maxArenaBytes());
        check(stats.capacityFlushes() >= 2L, "capacityFlushes >= 2, got " + stats.capacityFlushes());
        check(sink.draws.size() >= 3, "auto-flushed into >= 3 draws, got " + sink.draws.size());
        checkEq((long) (count * quadBytes), stats.bytesStaged(), "bytesStaged exact");

        byte[] reassembled = new byte[count * quadBytes];
        int off = 0;
        for (int i = 0; i < sink.draws.size(); i++) {
            byte[] part = sink.draws.get(i).bytes;
            System.arraycopy(part, 0, reassembled, off, part.length);
            off += part.length;
        }
        checkEq(expectedAll.length, off, "reassembled total bytes");
        check(Arrays.equals(expectedAll, reassembled), "auto-flush byte-for-byte exact");

        batcher.begin(key);
        expectThrows(
            IllegalArgumentException.class,
            "quad larger than maxArenaBytes",
            () -> batcher.emitQuad(new byte[1025], 1025)
        );
        batcher.end();
    }

    private static void testBatcherFloatEmissionAndUnalignedMix() {
        RecordingSink sink = new RecordingSink();
        VesselImmediateBatcher batcher = new VesselImmediateBatcher(sink, 128, 1024, 64);
        long key = RenderKey.pack(3, 9, 0, false, 0, 0);
        float[] verts = new float[] {1.5f, -2.25f, 3.75f, 0.0f, Float.MIN_VALUE, 12345.625f, -0.0f, 1.0f};

        batcher.begin(key);
        batcher.emitQuad(verts, verts.length * 4, 0f, 0f, 10f, 10f);
        batcher.end();
        batcher.flushAll();

        checkEq(1, sink.draws.size(), "float emit 1 draw");
        ByteBuffer bb = ByteBuffer.wrap(sink.draws.get(0).bytes).order(ByteOrder.LITTLE_ENDIAN);
        for (int i = 0; i < verts.length; i++) {
            int expectedBits = Float.floatToRawIntBits(verts[i]);
            int gotBits = Float.floatToRawIntBits(bb.getFloat());
            if (expectedBits != gotBits) {
                fail("float bit mismatch at " + i + ": expected=" + expectedBits + " got=" + gotBits);
                return;
            }
        }
        pass("float emit IEEE-754 exact");

        // Unaligned 2-byte prefix followed by float[] crossing 64-byte chunk boundary.
        sink.draws.clear();
        batcher.reset();
        byte[] prefix = new byte[62];
        Arrays.fill(prefix, (byte) 0x5A);
        float[] tail = new float[] {42.5f, -99.125f};
        batcher.begin(key);
        batcher.emitQuad(prefix, 62, 0f, 0f, 1f, 1f);
        batcher.emitQuad(tail, 8, 2f, 0f, 3f, 1f);
        batcher.end();
        batcher.flushAll();
        byte[] out = sink.draws.get(0).bytes;
        checkEq(70, out.length, "unaligned mix total length");
        ByteBuffer tailBb = ByteBuffer.wrap(out, 62, 8).order(ByteOrder.LITTLE_ENDIAN);
        checkEq(Float.floatToRawIntBits(42.5f), Float.floatToRawIntBits(tailBb.getFloat()), "unaligned float 0");
        checkEq(Float.floatToRawIntBits(-99.125f), Float.floatToRawIntBits(tailBb.getFloat()), "unaligned float 1");

        batcher.begin(key);
        expectThrows(IllegalArgumentException.class, "float[] non-multiple-of-4 byteLen",
            () -> batcher.emitQuad(tail, 6));
        batcher.end();
    }

    private static void testBatcherUnboundedFlushForKeyAndGuards() {
        RecordingSink sink = new RecordingSink();
        VesselImmediateBatcher batcher = new VesselImmediateBatcher(sink);
        long k1 = RenderKey.pack(1, 1, 0, false, 0, 0);
        long k2 = RenderKey.pack(1, 2, 0, false, 0, 0);
        byte[] q = makeVertexBytes(3, 32);

        batcher.begin(k1);
        batcher.emitQuad(q, 32, 0f, 0f, 10f, 10f);
        batcher.end();
        batcher.begin(k2);
        batcher.emitQuad(q, 32, 100f, 0f, 110f, 10f);
        batcher.end();

        // flushForKey flushes only k1.
        check(batcher.flushForKey(k1), "flushForKey k1 true");
        check(!batcher.flushForKey(k1), "flushForKey k1 again false");
        checkEq(1, sink.draws.size(), "only k1 flushed");
        checkEq(k1, sink.draws.get(0).renderKey, "flushed key is k1");
        checkEq(1, batcher.pendingDrawCount(), "k2 still pending");

        // Unbounded emitQuad (no AABB) conservatively flushes k2.
        batcher.begin(k1);
        batcher.emitQuad(q, 32);
        batcher.end();
        checkEq(2, sink.draws.size(), "unbounded emitQuad flushed k2");
        checkEq(k2, sink.draws.get(1).renderKey, "k2 flushed before unbounded k1");

        // NaN bounds conservatively treated as unbounded.
        batcher.begin(k2);
        batcher.emitQuad(q, 32, Float.NaN, 0f, 10f, 10f);
        batcher.end();
        checkEq(3, sink.draws.size(), "NaN AABB flushed k1");
        batcher.flushAll();

        // State guards.
        expectThrows(IllegalStateException.class, "end without begin", batcher::end);
        expectThrows(IllegalStateException.class, "emitQuad outside begin", () -> batcher.emitQuad(q, 32));
        batcher.begin(k1);
        expectThrows(IllegalStateException.class, "nested begin", () -> batcher.begin(k2));
        batcher.end();

        // Re-entrancy guard.
        final AtomicReference<VesselImmediateBatcher> ref = new AtomicReference<VesselImmediateBatcher>();
        VesselImmediateBatcher reentrant = new VesselImmediateBatcher(new BatchFlushSink() {
            @Override
            public void flush(long renderKey, ByteBuffer vertices, int vertexCount, int quadCount) {
                ref.get().flushAll();
            }
        });
        ref.set(reentrant);
        reentrant.begin(k1);
        reentrant.emitQuad(q, 32);
        reentrant.end();
        expectThrows(IllegalStateException.class, "re-entrant flushAll rejected", reentrant::flushAll);
        checkEq(0, reentrant.pendingQuadCount(), "batcher clean after re-entrant sink failure");
    }

    private static void testBatcherResetAndDestroyLifecycle() {
        RecordingSink sink = new RecordingSink();
        VesselImmediateBatcher batcher = new VesselImmediateBatcher(sink, 4096, 65536);
        long key = RenderKey.pack(1, 1, 0, false, 0, 0);
        byte[] q = makeVertexBytes(11, 64);

        batcher.pushScissor(0, 0, 100, 100);
        batcher.begin(key);
        batcher.emitQuad(q, 64, 0f, 0f, 10f, 10f);
        batcher.end();
        checkEq(1, batcher.pendingQuadCount(), "pending before reset");

        batcher.reset();
        checkEq(0, batcher.pendingQuadCount(), "pending after reset");
        checkEq(0, batcher.pendingDrawCount(), "pending draws after reset");
        checkEq(0, batcher.scissorDepth(), "scissor cleared after reset");
        checkEq(0L, batcher.stats().submittedQuads(), "stats reset");
        check(batcher.arenaCapacityBytes() >= 4096, "arena retained after reset");

        // Reusable across frames after reset.
        batcher.begin(key);
        batcher.emitQuad(q, 64, 0f, 0f, 10f, 10f);
        batcher.end();
        batcher.flushAll();
        checkEq(1, sink.draws.size(), "reusable after reset");

        BatchStats statsBeforeDestroy = batcher.stats();
        checkEq(1L, statsBeforeDestroy.submittedQuads(), "submittedQuads non-zero before destroy");
        checkEq(1L, statsBeforeDestroy.flushedDraws(), "flushedDraws non-zero before destroy");

        batcher.destroy();
        batcher.destroy(); // idempotent
        check(batcher.isDestroyed(), "isDestroyed true");
        checkEq(0, batcher.arenaCapacityBytes(), "arena dropped on destroy");
        checkEq(0, batcher.pendingQuadCount(), "pending 0 on destroy");
        expectThrows(IllegalStateException.class, "begin after destroy", () -> batcher.begin(key));
        expectThrows(IllegalStateException.class, "flushAll after destroy", batcher::flushAll);
        expectThrows(IllegalStateException.class, "reset after destroy", batcher::reset);
        expectThrows(IllegalStateException.class, "resetStats after destroy", batcher::resetStats);
        check(statsBeforeDestroy.equals(batcher.stats()), "stats preserved after rejected resetStats");
    }

    private static void testBatcherConcurrentDestroyBetweenSinkAndRelease() throws Exception {
        final long k1 = RenderKey.pack(1, 10, 0, false, 0, 0);
        final long k2 = RenderKey.pack(1, 20, 0, false, 0, 0);
        final byte[] q1 = makeVertexBytes(101, 64);
        final byte[] q2 = makeVertexBytes(202, 64);

        final AtomicInteger sinkCalls = new AtomicInteger(0);
        final CountDownLatch afterSink = new CountDownLatch(1);
        final CountDownLatch allowRelease = new CountDownLatch(1);
        final AtomicReference<Throwable> hookError = new AtomicReference<Throwable>();
        final AtomicReference<Throwable> flusherError = new AtomicReference<Throwable>();

        final VesselImmediateBatcher batcher = new VesselImmediateBatcher(new BatchFlushSink() {
            @Override
            public void flush(long renderKey, ByteBuffer vertices, int vertexCount, int quadCount) {
                sinkCalls.incrementAndGet();
                if (renderKey != k1 || vertices.remaining() != 64) {
                    flusherError.compareAndSet(null, new AssertionError("unexpected flush key=" + renderKey + " len=" + vertices.remaining()));
                }
            }
        }, 4096, 65536);

        batcher.afterSinkHookForTest = new Runnable() {
            @Override
            public void run() {
                afterSink.countDown();
                try {
                    if (!allowRelease.await(5L, TimeUnit.SECONDS)) {
                        hookError.compareAndSet(null, new AssertionError("allowRelease timed out"));
                    }
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    hookError.compareAndSet(null, e);
                }
            }
        };

        batcher.begin(k1);
        batcher.emitQuad(q1, q1.length, 0f, 0f, 10f, 10f);
        batcher.end();
        batcher.begin(k2);
        batcher.emitQuad(q2, q2.length, 100f, 0f, 110f, 10f);
        batcher.end();

        final AtomicInteger flushedCount = new AtomicInteger(-1);
        Thread flusher = new Thread(new Runnable() {
            @Override
            public void run() {
                try {
                    flushedCount.set(batcher.flushAll());
                } catch (Throwable t) {
                    flusherError.compareAndSet(null, t);
                }
            }
        }, "batcher-post-sink-flusher");
        flusher.setDaemon(true);
        flusher.start();

        try {
            check(afterSink.await(5L, TimeUnit.SECONDS), "flusher paused after sink before releaseBucket");
            checkEq(1, sinkCalls.get(), "sink invoked once before pause");
            check(!batcher.isDestroyed(), "not destroyed before concurrent destroy");
            check(batcher.hasBackingStorageForTest(), "backing storage live before concurrent destroy");

            // Concurrent destroy from another thread while paused strictly after sink returned
            // and before releaseBucket runs: must defer without blocking or clearing buckets.
            final AtomicBoolean destroyRejected = new AtomicBoolean(false);
            final AtomicReference<Throwable> closerError = new AtomicReference<Throwable>();
            Thread closer = new Thread(new Runnable() {
                @Override
                public void run() {
                    try {
                        batcher.destroy();
                    } catch (IllegalStateException expected) {
                        destroyRejected.set(true);
                    } catch (Throwable t) {
                        closerError.compareAndSet(null, t);
                    }
                }
            }, "batcher-post-sink-closer");
            closer.setDaemon(true);
            closer.start();
            closer.join(5_000L);
            check(!closer.isAlive(), "closer returned without blocking");
            check(closerError.get() == null, "closer threw no unexpected error: " + closerError.get());
            check(destroyRejected.get(), "concurrent destroy deferred with IllegalStateException");
            check(batcher.isDestroyPendingForTest(), "destroyPending flagged across threads");
            check(!batcher.isDestroyed(), "not yet destroyed while releaseBucket pending");
            check(batcher.hasBackingStorageForTest(), "buckets retained until releaseBucket finishes");
            check(batcher.arenaCapacityBytes() >= 4096, "arena retained until releaseBucket finishes");

            // While destroy is pending, new mutating calls are rejected immediately without blocking.
            final AtomicReference<Throwable> probeError = new AtomicReference<Throwable>();
            final AtomicInteger rejectedOps = new AtomicInteger(0);
            Thread probe = new Thread(new Runnable() {
                @Override
                public void run() {
                    try {
                        try {
                            batcher.begin(k1);
                        } catch (IllegalStateException expected) {
                            rejectedOps.incrementAndGet();
                        }
                        try {
                            batcher.flushAll();
                        } catch (IllegalStateException expected) {
                            rejectedOps.incrementAndGet();
                        }
                        try {
                            batcher.flushForKey(k2);
                        } catch (IllegalStateException expected) {
                            rejectedOps.incrementAndGet();
                        }
                        try {
                            batcher.reset();
                        } catch (IllegalStateException expected) {
                            rejectedOps.incrementAndGet();
                        }
                        try {
                            batcher.resetStats();
                        } catch (IllegalStateException expected) {
                            rejectedOps.incrementAndGet();
                        }
                        try {
                            batcher.pushScissor(0, 0, 8, 8);
                        } catch (IllegalStateException expected) {
                            rejectedOps.incrementAndGet();
                        }
                    } catch (Throwable t) {
                        probeError.compareAndSet(null, t);
                    }
                }
            }, "batcher-post-sink-probe");
            probe.setDaemon(true);
            probe.start();
            probe.join(5_000L);
            check(!probe.isAlive(), "probe did not block while destroy pending");
            check(probeError.get() == null, "probe threw no unexpected error: " + probeError.get());
            checkEq(6, rejectedOps.get(), "all 6 mutating calls rejected immediately while destroy pending");
        } finally {
            allowRelease.countDown();
            flusher.join(5_000L);
            batcher.afterSinkHookForTest = null;
        }

        check(!flusher.isAlive(), "flusher completed after allowRelease");
        check(hookError.get() == null, "hook completed cleanly: " + hookError.get());
        check(flusherError.get() == null, "releaseBucket succeeded with no error: " + flusherError.get());
        checkEq(1, flushedCount.get(), "flushAll stopped before dispatching remaining bucket k2");
        checkEq(1, sinkCalls.get(), "sink not invoked for k2 after destroy request");
        // Without any follow-up destroy() call, the outer flush released everything on exit.
        check(batcher.isDestroyed(), "batcher destroyed automatically on outer flush exit");
        check(!batcher.isDestroyPendingForTest(), "destroyPending cleared once destroyed");
        check(!batcher.hasBackingStorageForTest(), "all pooled buckets and buffers freed on exit");
        checkEq(0, batcher.arenaCapacityBytes(), "arenaCapacityBytes is 0 after deferred destroy");
        checkEq(0, batcher.pendingDrawCount(), "pendingDrawCount is 0 after deferred destroy");
        checkEq(0, batcher.pendingQuadCount(), "pendingQuadCount is 0 after deferred destroy");
        checkEq(0, batcher.pendingByteCount(), "pendingByteCount is 0 after deferred destroy");
        batcher.destroy(); // idempotent after deferred completion
        expectThrows(IllegalStateException.class, "begin rejected after deferred destroy", () -> batcher.begin(k1));
        expectThrows(IllegalStateException.class, "flushAll rejected after deferred destroy", batcher::flushAll);
        expectThrows(IllegalStateException.class, "flushForKey rejected after deferred destroy",
            () -> batcher.flushForKey(k2));
    }

    private static void testBatcherConcurrentDestroyInsideReleaseBucket() throws Exception {
        final long k1 = RenderKey.pack(1, 21, 0, false, 0, 0);
        final long k2 = RenderKey.pack(1, 22, 0, false, 0, 0);
        final byte[] q1 = makeVertexBytes(111, 64);
        final byte[] q2 = makeVertexBytes(222, 64);

        final AtomicInteger sinkCalls = new AtomicInteger(0);
        final CountDownLatch inRelease = new CountDownLatch(1);
        final CountDownLatch allowRelease = new CountDownLatch(1);
        final AtomicReference<Throwable> hookError = new AtomicReference<Throwable>();
        final AtomicReference<Throwable> flusherError = new AtomicReference<Throwable>();

        final VesselImmediateBatcher batcher = new VesselImmediateBatcher(new BatchFlushSink() {
            @Override
            public void flush(long renderKey, ByteBuffer vertices, int vertexCount, int quadCount) {
                sinkCalls.incrementAndGet();
                if (renderKey != k1) {
                    flusherError.compareAndSet(null, new AssertionError("unexpected dispatch for key=" + renderKey));
                }
            }
        }, 4096, 65536);

        // Pause strictly inside releaseBucket after lifecycleLock reacquisition.
        batcher.inReleaseHookForTest = new Runnable() {
            @Override
            public void run() {
                inRelease.countDown();
                try {
                    if (!allowRelease.await(5L, TimeUnit.SECONDS)) {
                        hookError.compareAndSet(null, new AssertionError("allowRelease timed out in releaseBucket"));
                    }
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    hookError.compareAndSet(null, e);
                }
            }
        };

        batcher.begin(k1);
        batcher.emitQuad(q1, q1.length, 0f, 0f, 10f, 10f);
        batcher.end();
        batcher.begin(k2);
        batcher.emitQuad(q2, q2.length, 100f, 0f, 110f, 10f);
        batcher.end();

        final AtomicInteger flushedCount = new AtomicInteger(-1);
        Thread flusher = new Thread(new Runnable() {
            @Override
            public void run() {
                try {
                    flushedCount.set(batcher.flushAll());
                } catch (Throwable t) {
                    flusherError.compareAndSet(null, t);
                }
            }
        }, "batcher-in-release-flusher");
        flusher.setDaemon(true);
        flusher.start();

        try {
            check(inRelease.await(5L, TimeUnit.SECONDS), "flusher paused inside releaseBucket holding lifecycleLock");
            checkEq(1, sinkCalls.get(), "sink invoked once before releaseBucket pause");
            check(!batcher.isDestroyed(), "not destroyed before concurrent destroy in releaseBucket");
            check(!batcher.isDestroyPendingForTest(), "not pending before concurrent destroy in releaseBucket");

            final AtomicBoolean destroyRejected = new AtomicBoolean(false);
            final AtomicReference<Throwable> closerError = new AtomicReference<Throwable>();
            Thread closer = new Thread(new Runnable() {
                @Override
                public void run() {
                    try {
                        batcher.destroy();
                    } catch (IllegalStateException expected) {
                        destroyRejected.set(true);
                    } catch (Throwable t) {
                        closerError.compareAndSet(null, t);
                    }
                }
            }, "batcher-in-release-closer");
            closer.setDaemon(true);
            closer.start();
            closer.join(5_000L);
            check(!closer.isAlive(), "destroy did not block on lifecycleLock held inside releaseBucket");
            check(closerError.get() == null, "closer threw no unexpected error: " + closerError.get());
            check(destroyRejected.get(), "destroy threw IllegalStateException immediately");
            check(batcher.isDestroyPendingForTest(), "destroy pending published atomically during releaseBucket");
            check(!batcher.isDestroyed(), "not destroyed while releaseBucket still holds lock");

            final AtomicInteger rejectedOps = new AtomicInteger(0);
            final AtomicReference<Throwable> probeError = new AtomicReference<Throwable>();
            Thread probe = new Thread(new Runnable() {
                @Override
                public void run() {
                    try {
                        try {
                            batcher.begin(k1);
                        } catch (IllegalStateException expected) {
                            rejectedOps.incrementAndGet();
                        }
                        try {
                            batcher.flushAll();
                        } catch (IllegalStateException expected) {
                            rejectedOps.incrementAndGet();
                        }
                        try {
                            batcher.flushForKey(k2);
                        } catch (IllegalStateException expected) {
                            rejectedOps.incrementAndGet();
                        }
                        try {
                            batcher.reset();
                        } catch (IllegalStateException expected) {
                            rejectedOps.incrementAndGet();
                        }
                        try {
                            batcher.resetStats();
                        } catch (IllegalStateException expected) {
                            rejectedOps.incrementAndGet();
                        }
                        try {
                            batcher.pushScissor(0, 0, 8, 8);
                        } catch (IllegalStateException expected) {
                            rejectedOps.incrementAndGet();
                        }
                    } catch (Throwable t) {
                        probeError.compareAndSet(null, t);
                    }
                }
            }, "batcher-in-release-probe");
            probe.setDaemon(true);
            probe.start();
            probe.join(5_000L);
            check(!probe.isAlive(), "mutating calls rejected immediately without blocking on releaseBucket");
            check(probeError.get() == null, "probe threw no unexpected error: " + probeError.get());
            checkEq(6, rejectedOps.get(), "all 6 mutating calls rejected during locked releaseBucket");
        } finally {
            allowRelease.countDown();
            flusher.join(5_000L);
            batcher.inReleaseHookForTest = null;
        }

        check(!flusher.isAlive(), "flusher exited after releaseBucket unblocked");
        check(hookError.get() == null, "inRelease hook completed cleanly: " + hookError.get());
        check(flusherError.get() == null, "flusher completed cleanly: " + flusherError.get());
        checkEq(1, flushedCount.get(), "flushAll stopped before dispatching k2 after in-release destroy");
        checkEq(1, sinkCalls.get(), "sink not called for k2 after in-release destroy");
        check(batcher.isDestroyed(), "batcher destroyed automatically on outer flush exit");
        check(!batcher.isDestroyPendingForTest(), "pending cleared after automatic destroy");
        check(!batcher.hasBackingStorageForTest(), "backing storage freed after automatic destroy");
        checkEq(1L, batcher.stats().flushedDraws(), "flushedDraws preserved after rejected resetStats");
        checkEq(2L, batcher.stats().submittedQuads(), "submittedQuads preserved after rejected resetStats");
    }

    private static void testBatcherCancelPendingFlushesKeepsStorageUntilDestroy() throws Exception {
        final long k1 = RenderKey.pack(1, 25, 0, false, 0, 0);
        final long k2 = RenderKey.pack(1, 26, 0, false, 0, 0);
        final byte[] q = makeVertexBytes(55, 64);

        // 1. Reentrant cancelPendingFlushes before detaching the sink skips k2 without destroying storage.
        final AtomicReference<VesselImmediateBatcher> ref = new AtomicReference<VesselImmediateBatcher>();
        final AtomicBoolean sinkAttached = new AtomicBoolean(true);
        final AtomicInteger calls = new AtomicInteger(0);
        VesselImmediateBatcher batcher = new VesselImmediateBatcher(new BatchFlushSink() {
            @Override
            public void flush(long renderKey, ByteBuffer vertices, int vertexCount, int quadCount) {
                if (!sinkAttached.get()) {
                    throw new IllegalStateException("No BatchFlushSink attached");
                }
                calls.incrementAndGet();
                ref.get().cancelPendingFlushes();
                sinkAttached.set(false);
            }
        }, 4096, 65536);
        ref.set(batcher);
        batcher.begin(k1);
        batcher.emitQuad(q, q.length, 0f, 0f, 10f, 10f);
        batcher.end();
        batcher.begin(k2);
        batcher.emitQuad(q, q.length, 100f, 0f, 110f, 10f);
        batcher.end();

        checkEq(1, batcher.flushAll(), "cancelled flushAll returns 1 without touching detached sink");
        checkEq(1, calls.get(), "sink called once before cancellation");
        check(batcher.isFlushCancelled(), "isFlushCancelled true after cancelPendingFlushes");
        check(!batcher.isDestroyed(), "cancelPendingFlushes defers destroy to outermost exit");
        check(!batcher.isDestroyPendingForTest(), "cancelPendingFlushes does not auto-destroy on inner exit");
        check(batcher.hasBackingStorageForTest(), "backing storage retained until explicit destroy");
        checkEq(1, batcher.pendingDrawCount(), "unflushed k2 remains pending until destroy");
        checkEq(0, batcher.flushAll(), "subsequent flushAll after cancel returns 0");
        check(!batcher.flushForKey(k2), "subsequent flushForKey after cancel returns false");
        checkEq(1, calls.get(), "detached sink still never invoked again");
        batcher.destroy();
        check(batcher.isDestroyed(), "explicit destroy completes teardown");
        check(!batcher.hasBackingStorageForTest(), "explicit destroy releases backing storage");
        checkEq(0, batcher.pendingDrawCount(), "pendingDrawCount 0 after destroy");

        // 2. Concurrent cancelPendingFlushes during locked releaseBucket is lock-free and skips k2.
        final AtomicInteger calls2 = new AtomicInteger(0);
        final CountDownLatch inRelease = new CountDownLatch(1);
        final CountDownLatch allowRelease = new CountDownLatch(1);
        final AtomicReference<Throwable> err2 = new AtomicReference<Throwable>();
        final VesselImmediateBatcher batcher2 = new VesselImmediateBatcher(new BatchFlushSink() {
            @Override
            public void flush(long renderKey, ByteBuffer vertices, int vertexCount, int quadCount) {
                calls2.incrementAndGet();
            }
        }, 4096, 65536);
        batcher2.inReleaseHookForTest = new Runnable() {
            @Override
            public void run() {
                inRelease.countDown();
                try {
                    if (!allowRelease.await(5L, TimeUnit.SECONDS)) {
                        err2.compareAndSet(null, new AssertionError("allowRelease timed out"));
                    }
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    err2.compareAndSet(null, e);
                }
            }
        };
        batcher2.begin(k1);
        batcher2.emitQuad(q, q.length, 0f, 0f, 10f, 10f);
        batcher2.end();
        batcher2.begin(k2);
        batcher2.emitQuad(q, q.length, 100f, 0f, 110f, 10f);
        batcher2.end();

        final AtomicInteger flushed2 = new AtomicInteger(-1);
        Thread flusher2 = new Thread(new Runnable() {
            @Override
            public void run() {
                try {
                    flushed2.set(batcher2.flushAll());
                } catch (Throwable t) {
                    err2.compareAndSet(null, t);
                }
            }
        }, "batcher-cancel-flusher");
        flusher2.setDaemon(true);
        flusher2.start();
        try {
            check(inRelease.await(5L, TimeUnit.SECONDS), "flusher2 paused in releaseBucket");
            Thread canceller = new Thread(new Runnable() {
                @Override
                public void run() {
                    batcher2.cancelPendingFlushes();
                }
            }, "batcher-canceller");
            canceller.setDaemon(true);
            canceller.start();
            canceller.join(5_000L);
            check(!canceller.isAlive(), "cancelPendingFlushes returned without blocking on lifecycleLock");
            check(batcher2.isFlushCancelled(), "isFlushCancelled visible across threads");
            check(!batcher2.isDestroyed(), "batcher2 stays alive until outer destroy");
        } finally {
            allowRelease.countDown();
            flusher2.join(5_000L);
            batcher2.inReleaseHookForTest = null;
        }
        check(err2.get() == null, "concurrent cancel had no error: " + err2.get());
        checkEq(1, flushed2.get(), "concurrent cancel stopped flushAll after k1");
        checkEq(1, calls2.get(), "k2 not dispatched after concurrent cancel");
        check(!batcher2.isDestroyed(), "batcher2 not destroyed until explicit destroy");
        batcher2.destroy();
        check(batcher2.isDestroyed(), "batcher2 destroyed on outer exit");
    }

    private static void testBatcherReentrantDestroyInsideSink() {
        final long k1 = RenderKey.pack(1, 31, 0, false, 0, 0);
        final long k2 = RenderKey.pack(1, 32, 0, false, 0, 0);
        final byte[] q = makeVertexBytes(33, 64);

        // 1. Reentrant destroy caught inside sink.flush with 2 queued buckets and non-contiguous scratch.
        final AtomicReference<VesselImmediateBatcher> ref = new AtomicReference<VesselImmediateBatcher>();
        final AtomicInteger calls = new AtomicInteger(0);
        final AtomicBoolean midDestroyed = new AtomicBoolean(true);
        final AtomicBoolean midPending = new AtomicBoolean(false);
        final AtomicBoolean midHasStorage = new AtomicBoolean(false);
        final AtomicInteger midRejected = new AtomicInteger(0);
        final AtomicReference<BatchStats> statsDuringSink = new AtomicReference<BatchStats>();
        final VesselImmediateBatcher batcher = new VesselImmediateBatcher(new BatchFlushSink() {
            @Override
            public void flush(long renderKey, ByteBuffer vertices, int vertexCount, int quadCount) {
                calls.incrementAndGet();
                VesselImmediateBatcher b = ref.get();
                // Reentrant resetStats before destroy is also rejected without clearing counters.
                try {
                    b.resetStats();
                } catch (IllegalStateException expected) {
                    midRejected.incrementAndGet();
                }
                try {
                    b.destroy();
                } catch (IllegalStateException expected) {
                    midRejected.incrementAndGet();
                }
                midDestroyed.set(b.isDestroyed());
                midPending.set(b.isDestroyPendingForTest());
                midHasStorage.set(b.hasBackingStorageForTest());
                // Second reentrant destroy and mutating calls (including resetStats) are also rejected cleanly.
                try {
                    b.destroy();
                } catch (IllegalStateException expected) {
                    midRejected.incrementAndGet();
                }
                try {
                    b.begin(k1);
                } catch (IllegalStateException expected) {
                    midRejected.incrementAndGet();
                }
                try {
                    b.flushAll();
                } catch (IllegalStateException expected) {
                    midRejected.incrementAndGet();
                }
                try {
                    b.flushForKey(k2);
                } catch (IllegalStateException expected) {
                    midRejected.incrementAndGet();
                }
                try {
                    b.resetStats();
                } catch (IllegalStateException expected) {
                    midRejected.incrementAndGet();
                }
                statsDuringSink.set(b.stats());
                // Buffer view remains readable until sink.flush returns.
                byte[] seen = new byte[vertices.remaining()];
                vertices.get(seen);
                checkEq(128, seen.length, "non-contiguous view readable during reentrant destroy");
            }
        }, 256, 4096, 64);
        ref.set(batcher);
        // Interleave k1 and k2 so k1 spans non-contiguous chunks and allocates flushScratch.
        batcher.begin(k1);
        batcher.emitQuad(q, q.length, 0f, 0f, 10f, 10f);
        batcher.end();
        batcher.begin(k2);
        batcher.emitQuad(q, q.length, 100f, 0f, 110f, 10f);
        batcher.end();
        batcher.begin(k1);
        batcher.emitQuad(q, q.length, 20f, 0f, 30f, 10f);
        batcher.end();

        int flushed = batcher.flushAll();
        checkEq(1, flushed, "reentrant destroy flushAll returns 1 and skips k2");
        checkEq(1, calls.get(), "reentrant destroy sink called once");
        check(!midDestroyed.get(), "not destroyed mid-sink on reentrant destroy");
        check(midPending.get(), "destroyPending true mid-sink on reentrant destroy");
        check(midHasStorage.get(), "backing storage retained mid-sink");
        checkEq(7, midRejected.get(), "all 7 reentrant calls rejected mid-sink");
        checkEq(3L, statsDuringSink.get().submittedQuads(), "resetStats inside sink did not clear submittedQuads");
        checkEq(1L, statsDuringSink.get().flushedDraws(), "resetStats inside sink did not clear flushedDraws");
        // No subsequent destroy() call: outer flush must have drained everything on exit.
        check(batcher.isDestroyed(), "reentrant destroy completed on outer flush exit");
        check(!batcher.hasBackingStorageForTest(), "reentrant destroy freed scratch, arena, and buckets");
        batcher.destroy(); // idempotent

        // 2. Uncaught reentrant destroy propagating out of sink.flush still drains in finally.
        final AtomicReference<VesselImmediateBatcher> ref2 = new AtomicReference<VesselImmediateBatcher>();
        final VesselImmediateBatcher throwing = new VesselImmediateBatcher(new BatchFlushSink() {
            @Override
            public void flush(long renderKey, ByteBuffer vertices, int vertexCount, int quadCount) {
                ref2.get().destroy();
            }
        });
        ref2.set(throwing);
        throwing.begin(k1);
        throwing.emitQuad(q, q.length, 0f, 0f, 10f, 10f);
        throwing.end();
        expectThrows(IllegalStateException.class, "uncaught reentrant destroy propagates", throwing::flushAll);
        check(throwing.isDestroyed(), "uncaught reentrant destroy still finalized in finally");
        check(!throwing.hasBackingStorageForTest(), "uncaught reentrant destroy freed backing storage");

        // 3. Reentrant destroy inside emitQuad overlap flush, pushScissor, popScissor, and flushForKey.
        final AtomicReference<VesselImmediateBatcher> refOverlap = new AtomicReference<VesselImmediateBatcher>();
        final VesselImmediateBatcher overlap = new VesselImmediateBatcher(new BatchFlushSink() {
            @Override
            public void flush(long renderKey, ByteBuffer vertices, int vertexCount, int quadCount) {
                try {
                    refOverlap.get().destroy();
                } catch (IllegalStateException expected) {
                    // Intentionally swallow to verify emitQuad rejects writing after destroy request.
                }
            }
        });
        refOverlap.set(overlap);
        overlap.begin(k1);
        overlap.emitQuad(q, q.length, 0f, 0f, 20f, 20f);
        overlap.end();
        overlap.begin(k2);
        expectThrows(IllegalStateException.class, "overlap flush destroy aborts emitQuad",
            () -> overlap.emitQuad(q, q.length, 5f, 5f, 15f, 15f));
        check(overlap.isDestroyed() && !overlap.hasBackingStorageForTest(), "overlap destroy freed storage");

        final AtomicReference<VesselImmediateBatcher> refScissor = new AtomicReference<VesselImmediateBatcher>();
        final VesselImmediateBatcher scissor = new VesselImmediateBatcher(new BatchFlushSink() {
            @Override
            public void flush(long renderKey, ByteBuffer vertices, int vertexCount, int quadCount) {
                try {
                    refScissor.get().destroy();
                } catch (IllegalStateException expected) {
                    // Intentionally swallow to verify pushScissor aborts after destroy request.
                }
            }
        });
        refScissor.set(scissor);
        scissor.begin(k1);
        scissor.emitQuad(q, q.length, 0f, 0f, 10f, 10f);
        scissor.end();
        expectThrows(IllegalStateException.class, "pushScissor flush destroy aborts",
            () -> scissor.pushScissor(0, 0, 10, 10));
        check(scissor.isDestroyed() && !scissor.hasBackingStorageForTest(), "pushScissor destroy freed storage");
        checkEq(0, scissor.scissorDepth(), "scissorDepth 0 after pushScissor destroy");

        final AtomicReference<VesselImmediateBatcher> refPop = new AtomicReference<VesselImmediateBatcher>();
        final VesselImmediateBatcher popper = new VesselImmediateBatcher(new BatchFlushSink() {
            @Override
            public void flush(long renderKey, ByteBuffer vertices, int vertexCount, int quadCount) {
                try {
                    refPop.get().destroy();
                } catch (IllegalStateException expected) {
                    // Intentionally swallow to verify popScissor aborts after destroy request.
                }
            }
        });
        refPop.set(popper);
        popper.pushScissor(0, 0, 50, 50);
        popper.begin(k1);
        popper.emitQuad(q, q.length, 0f, 0f, 10f, 10f);
        popper.end();
        expectThrows(IllegalStateException.class, "popScissor flush destroy aborts", popper::popScissor);
        check(popper.isDestroyed() && !popper.hasBackingStorageForTest(), "popScissor destroy freed storage");

        final AtomicReference<VesselImmediateBatcher> refKey = new AtomicReference<VesselImmediateBatcher>();
        final VesselImmediateBatcher byKey = new VesselImmediateBatcher(new BatchFlushSink() {
            @Override
            public void flush(long renderKey, ByteBuffer vertices, int vertexCount, int quadCount) {
                try {
                    refKey.get().destroy();
                } catch (IllegalStateException expected) {
                    // Intentionally swallow to verify flushForKey returns true and drains on exit.
                }
            }
        });
        refKey.set(byKey);
        byKey.begin(k1);
        byKey.emitQuad(q, q.length, 0f, 0f, 10f, 10f);
        byKey.end();
        check(byKey.flushForKey(k1), "flushForKey returns true when caught reentrant destroy fired");
        check(byKey.isDestroyed() && !byKey.hasBackingStorageForTest(), "flushForKey destroy freed storage");
    }

    private static void testBatcherConcurrentFlushAndDestroyBarrierRace() throws Exception {
        final int iterations = 128;
        final long k1 = RenderKey.pack(1, 41, 0, false, 0, 0);
        final long k2 = RenderKey.pack(1, 42, 0, false, 0, 0);
        final byte[] q = makeVertexBytes(77, 64);

        final AtomicReference<VesselImmediateBatcher> current = new AtomicReference<VesselImmediateBatcher>();
        final AtomicReference<Throwable> unexpected = new AtomicReference<Throwable>();
        final AtomicInteger deferredCount = new AtomicInteger(0);
        final CyclicBarrier startBarrier = new CyclicBarrier(5);
        final CyclicBarrier doneBarrier = new CyclicBarrier(5);

        Thread[] workers = new Thread[4];
        workers[0] = new Thread(new Runnable() {
            @Override
            public void run() {
                for (int i = 0; i < iterations; i++) {
                    if (!awaitBarrier(startBarrier, unexpected)) {
                        return;
                    }
                    try {
                        VesselImmediateBatcher b = current.get();
                        b.flushAll();
                    } catch (IllegalStateException expected) {
                        // Destroy won before flush started.
                    } catch (Throwable t) {
                        unexpected.compareAndSet(null, t);
                    }
                    if (!awaitBarrier(doneBarrier, unexpected)) {
                        return;
                    }
                }
            }
        }, "batcher-race-flusher");
        workers[1] = new Thread(new Runnable() {
            @Override
            public void run() {
                for (int i = 0; i < iterations; i++) {
                    if (!awaitBarrier(startBarrier, unexpected)) {
                        return;
                    }
                    try {
                        VesselImmediateBatcher b = current.get();
                        // Intentionally do not retry on IllegalStateException: deferred destroy
                        // must still complete automatically before doneBarrier.
                        b.destroy();
                    } catch (IllegalStateException expected) {
                        deferredCount.incrementAndGet();
                    } catch (Throwable t) {
                        unexpected.compareAndSet(null, t);
                    }
                    if (!awaitBarrier(doneBarrier, unexpected)) {
                        return;
                    }
                }
            }
        }, "batcher-race-closer");
        workers[2] = new Thread(new Runnable() {
            @Override
            public void run() {
                for (int i = 0; i < iterations; i++) {
                    if (!awaitBarrier(startBarrier, unexpected)) {
                        return;
                    }
                    try {
                        VesselImmediateBatcher b = current.get();
                        b.begin(k1);
                        b.end();
                    } catch (IllegalStateException expected) {
                        // Rejected because flush was active or destroy occurred.
                    } catch (Throwable t) {
                        unexpected.compareAndSet(null, t);
                    }
                    if (!awaitBarrier(doneBarrier, unexpected)) {
                        return;
                    }
                }
            }
        }, "batcher-race-caller");
        workers[3] = new Thread(new Runnable() {
            @Override
            public void run() {
                for (int i = 0; i < iterations; i++) {
                    if (!awaitBarrier(startBarrier, unexpected)) {
                        return;
                    }
                    try {
                        VesselImmediateBatcher b = current.get();
                        b.isDestroyed();
                        if (b.arenaCapacityBytes() < 0) {
                            unexpected.compareAndSet(null, new AssertionError("negative arenaCapacityBytes"));
                        }
                        b.pendingDrawCount();
                        b.pendingQuadCount();
                        b.pendingByteCount();
                        b.stats();
                        b.scissorDepth();
                        b.scissorX();
                    } catch (Throwable t) {
                        unexpected.compareAndSet(null, t);
                    }
                    if (!awaitBarrier(doneBarrier, unexpected)) {
                        return;
                    }
                }
            }
        }, "batcher-race-reader");
        for (int w = 0; w < workers.length; w++) {
            workers[w].setDaemon(true);
            workers[w].start();
        }

        int leaked = 0;
        for (int i = 0; i < iterations; i++) {
            final VesselImmediateBatcher b = new VesselImmediateBatcher(new BatchFlushSink() {
                @Override
                public void flush(long renderKey, ByteBuffer vertices, int vertexCount, int quadCount) {
                    if (vertices.remaining() <= 0) {
                        unexpected.compareAndSet(null, new AssertionError("empty flush view"));
                    }
                }
            }, 256, 2048, 64);
            // Yield briefly right after sink.flush returns to widen the post-sink, pre-releaseBucket window.
            b.afterSinkHookForTest = new Runnable() {
                @Override
                public void run() {
                    Thread.yield();
                }
            };
            b.begin(k1);
            b.emitQuad(q, q.length, 0f, 0f, 10f, 10f);
            b.end();
            b.begin(k2);
            b.emitQuad(q, q.length, 100f, 0f, 110f, 10f);
            b.end();
            current.set(b);
            if (!awaitBarrier(startBarrier, unexpected)) {
                break;
            }
            if (!awaitBarrier(doneBarrier, unexpected)) {
                break;
            }
            if (!b.isDestroyed() || b.hasBackingStorageForTest() || b.arenaCapacityBytes() != 0) {
                leaked++;
            }
        }
        for (int w = 0; w < workers.length; w++) {
            workers[w].join(5_000L);
            check(!workers[w].isAlive(), "race worker " + w + " joined");
        }
        check(unexpected.get() == null, "barrier race had zero unexpected errors: " + unexpected.get());
        checkEq(0, leaked, "barrier race leaked 0 batchers across " + iterations + " iterations (deferred=" + deferredCount.get() + ")");
    }

    private static boolean awaitBarrier(CyclicBarrier barrier, AtomicReference<Throwable> unexpected) {
        try {
            barrier.await(5L, TimeUnit.SECONDS);
            return true;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            unexpected.compareAndSet(null, e);
            return false;
        } catch (BrokenBarrierException | TimeoutException e) {
            unexpected.compareAndSet(null, e);
            return false;
        }
    }

    private static int[] makeQuad(int id, int len) {
        int[] arr = new int[len];
        int x = id * 0x9E3779B9 ^ 0xA5A5A5A5;
        for (int i = 0; i < len; i++) {
            x ^= x << 13;
            x ^= x >>> 17;
            x ^= x << 5;
            arr[i] = x + i;
        }
        return arr;
    }

    private static byte[] makeVertexBytes(int id, int len) {
        byte[] arr = new byte[len];
        int x = id * 0x45D9F3B ^ 0x13579BDF;
        for (int i = 0; i < len; i++) {
            x = x * 1664525 + 1013904223;
            arr[i] = (byte) (x >>> 24);
        }
        return arr;
    }

    private static final class FakeBakedQuad {
        int[] vertices;

        FakeBakedQuad(int[] vertices) {
            this.vertices = vertices;
        }
    }

    private static final class FakeBadQuad {
        final String label = "not-an-int-array";
    }

    private static final class RecordedDraw {
        final long renderKey;
        final int vertexCount;
        final int quadCount;
        final byte[] bytes;

        RecordedDraw(long renderKey, int vertexCount, int quadCount, byte[] bytes) {
            this.renderKey = renderKey;
            this.vertexCount = vertexCount;
            this.quadCount = quadCount;
            this.bytes = bytes;
        }
    }

    private static final class RecordingSink implements BatchFlushSink {
        final List<RecordedDraw> draws = new ArrayList<RecordedDraw>();

        @Override
        public void flush(long renderKey, ByteBuffer vertices, int vertexCount, int quadCount) {
            byte[] copy = new byte[vertices.remaining()];
            vertices.get(copy);
            draws.add(new RecordedDraw(renderKey, vertexCount, quadCount, copy));
        }
    }

    @FunctionalInterface
    private interface ThrowingRunnable {
        void run() throws Throwable;
    }

    /** Mock {@link VesselImmediateBatcher.StreamingVboFlushSink.GlOps} for headless testing. */
    private static final class MockStreamingGl implements VesselImmediateBatcher.StreamingVboFlushSink.GlOps {
        int nextVao = 10;
        int nextVbo = 100;
        int boundVao = 77;
        int boundArrayBuf = 88;
        int genVaoCalls;
        int genBufCalls;
        int delVaoCalls;
        int delBufCalls;
        int lastDeletedVao;
        int lastDeletedBuf;
        boolean failGenBufZero;
        boolean failSubData;
        boolean failDeleteBuf;
        boolean failDeleteVao;
        boolean lastUploadWasDirect;
        long lastBufferDataSize;
        int lastBufferDataUsage;
        int bufferDataCalls;
        int subDataCalls;
        long lastSubDataOffset;
        byte[] lastUploadedBytes = new byte[0];
        int drawCalls;
        int lastDrawMode;
        int lastDrawFirst;
        int lastDrawCount;
        final List<Integer> drawCounts = new ArrayList<Integer>();
        final List<byte[]> uploadedBatches = new ArrayList<byte[]>();
        final List<String> ops = new ArrayList<String>();

        @Override
        public int genVertexArrays() {
            genVaoCalls++;
            int id = nextVao++;
            ops.add("genVao:" + id);
            return id;
        }

        @Override
        public void deleteVertexArrays(int vao) {
            delVaoCalls++;
            lastDeletedVao = vao;
            ops.add("delVao:" + vao);
            if (failDeleteVao) {
                throw new IllegalStateException("delVao boom");
            }
        }

        @Override
        public void bindVertexArray(int vao) {
            boundVao = vao;
            ops.add("bindVao:" + vao);
        }

        @Override
        public int genBuffers() {
            genBufCalls++;
            if (failGenBufZero) {
                return 0;
            }
            int id = nextVbo++;
            ops.add("genBuf:" + id);
            return id;
        }

        @Override
        public void deleteBuffers(int buffer) {
            delBufCalls++;
            lastDeletedBuf = buffer;
            ops.add("delBuf:" + buffer);
            if (failDeleteBuf) {
                throw new IllegalStateException("delBuf boom");
            }
        }

        @Override
        public void bindBuffer(int target, int buffer) {
            if (target == VesselImmediateBatcher.StreamingVboFlushSink.GL_ARRAY_BUFFER) {
                boundArrayBuf = buffer;
            }
            ops.add("bindBuf:" + target + ":" + buffer);
        }

        @Override
        public void bufferData(int target, long sizeBytes, int usage) {
            bufferDataCalls++;
            lastBufferDataSize = sizeBytes;
            lastBufferDataUsage = usage;
            ops.add("bufData:" + sizeBytes + ":" + usage);
        }

        @Override
        public void bufferSubData(int target, long offsetBytes, ByteBuffer data) {
            subDataCalls++;
            lastSubDataOffset = offsetBytes;
            lastUploadWasDirect = data.isDirect();
            if (failSubData) {
                throw new IllegalStateException("subData boom");
            }
            byte[] copy = new byte[data.remaining()];
            data.duplicate().get(copy);
            lastUploadedBytes = copy;
            uploadedBatches.add(copy);
            ops.add("subData:" + offsetBytes + ":" + copy.length);
        }

        @Override
        public void drawArrays(int mode, int first, int count) {
            drawCalls++;
            lastDrawMode = mode;
            lastDrawFirst = first;
            lastDrawCount = count;
            drawCounts.add(Integer.valueOf(count));
            ops.add("draw:" + mode + ":" + first + ":" + count);
        }

        @Override
        public int getInteger(int pname) {
            if (pname == VesselImmediateBatcher.StreamingVboFlushSink.GL_VERTEX_ARRAY_BINDING) {
                return boundVao;
            }
            if (pname == VesselImmediateBatcher.StreamingVboFlushSink.GL_ARRAY_BUFFER_BINDING) {
                return boundArrayBuf;
            }
            return 0;
        }
    }

    private static final MockStreamingGl FAKE_LWJGL_GL = new MockStreamingGl();

    /** Fake LWJGL 3 static GL11 surface for {@code bindFromClasses} MethodHandle testing. */
    public static final class FakeLwjglGl11 {
        public static void glDrawArrays(int mode, int first, int count) {
            FAKE_LWJGL_GL.drawArrays(mode, first, count);
        }
        public static int glGetInteger(int pname) {
            return FAKE_LWJGL_GL.getInteger(pname);
        }
    }

    /** Fake LWJGL 3 static GL15 surface. */
    public static final class FakeLwjglGl15 {
        public static int glGenBuffers() { return FAKE_LWJGL_GL.genBuffers(); }
        public static void glDeleteBuffers(int b) { FAKE_LWJGL_GL.deleteBuffers(b); }
        public static void glBindBuffer(int t, int b) { FAKE_LWJGL_GL.bindBuffer(t, b); }
        public static void glBufferData(int t, long s, int u) { FAKE_LWJGL_GL.bufferData(t, s, u); }
        public static void glBufferSubData(int t, long o, ByteBuffer d) { FAKE_LWJGL_GL.bufferSubData(t, o, d); }
    }

    /** Fake LWJGL 3 static ARBVertexArrayObject surface. */
    public static final class FakeLwjglArbVao {
        public static int glGenVertexArrays() { return FAKE_LWJGL_GL.genVertexArrays(); }
        public static void glDeleteVertexArrays(int v) { FAKE_LWJGL_GL.deleteVertexArrays(v); }
        public static void glBindVertexArray(int v) { FAKE_LWJGL_GL.bindVertexArray(v); }
    }

    private static void testStreamingVboFlushSinkMockGlAndBindAuto() {
        ClassLoader cl = VesselPerfBenchTest.class.getClassLoader();
        // 1. bindAuto returns null cleanly when LWJGL 3 is absent.
        check(VesselImmediateBatcher.StreamingVboFlushSink.bindAuto(cl) == null,
            "bindAuto returns null when LWJGL 3 absent");
        check(VesselImmediateBatcher.StreamingVboFlushSink.bindLwjgl3(cl, null) == null,
            "bindLwjgl3 returns null when LWJGL 3 absent");

        // Constructor validation.
        final MockStreamingGl dummy = new MockStreamingGl();
        expectThrows(NullPointerException.class, "null gl", new ThrowingRunnable() {
            @Override public void run() { new VesselImmediateBatcher.StreamingVboFlushSink(null); }
        });
        expectThrows(IllegalArgumentException.class, "capacity too small", new ThrowingRunnable() {
            @Override public void run() { new VesselImmediateBatcher.StreamingVboFlushSink(dummy, 1024); }
        });

        // 2. MethodHandle bindFromClasses (with ARB VAO fallback when gl30=null) and missing class.
        check(VesselImmediateBatcher.StreamingVboFlushSink.bindFromClasses(
            FakeLwjglGl11.class, FakeLwjglGl15.class, null, null, 4096,
            VesselImmediateBatcher.StreamingVboFlushSink.GL_TRIANGLES, null, null) == null,
            "bindFromClasses returns null when both GL30 and ARB VAO absent");
        VesselImmediateBatcher.StreamingVboFlushSink mhSink =
            VesselImmediateBatcher.StreamingVboFlushSink.bindFromClasses(
                FakeLwjglGl11.class, FakeLwjglGl15.class, null, FakeLwjglArbVao.class, 4096,
                VesselImmediateBatcher.StreamingVboFlushSink.GL_TRIANGLES, null, null);
        check(mhSink != null, "bindFromClasses binds via ARB VAO fallback");
        ByteBuffer mhBuf = ByteBuffer.allocateDirect(64).order(ByteOrder.nativeOrder());
        mhBuf.putInt(0, 0x12345678);
        mhSink.flush(42L, mhBuf, 4, 1);
        checkEq(1L, mhSink.drawCount(), "MethodHandle sink issued 1 draw");
        checkEq(42L, mhSink.lastRenderKey(), "MethodHandle sink recorded renderKey");
        mhSink.close();
        check(mhSink.isClosed() && mhSink.vboId() == 0 && mhSink.vaoId() == 0,
            "MethodHandle sink closed cleanly");

        // 3. Detailed orphan / alignment / grow / heap-copy / restore / close checks on MockStreamingGl.
        final MockStreamingGl gl = new MockStreamingGl();
        final long[] boundState = new long[4]; // key, stride, quadCount, vertexCount
        VesselImmediateBatcher.StreamingVboFlushSink sink =
            new VesselImmediateBatcher.StreamingVboFlushSink(
                gl, 4096, VesselImmediateBatcher.StreamingVboFlushSink.GL_TRIANGLES,
                new VesselImmediateBatcher.StreamingVboFlushSink.RenderStateBinder() {
                    @Override
                    public void bind(long rk, int vao, int vbo, int stride, int vc, int qc) {
                        boundState[0] = rk;
                        boundState[1] = stride;
                        boundState[2] = qc;
                        boundState[3] = vc;
                    }
                },
                null);

        // Lazy allocation & empty flush no-op.
        checkEq(0, sink.vaoId(), "vao lazy before first flush");
        checkEq(0, sink.vboId(), "vbo lazy before first flush");
        sink.flush(1L, ByteBuffer.allocateDirect(0), 0, 0);
        checkEq(0, gl.genVaoCalls, "empty flush does not allocate VAO");
        checkEq(0, gl.drawCalls, "empty flush does not draw");

        // Flush 1: 10 four-vertex quads (40 verts * 32B = 1280B) expand to 60 verts * 32B = 1920B.
        ByteBuffer b1 = ByteBuffer.allocateDirect(1288).order(ByteOrder.nativeOrder());
        for (int i = 0; i < 1288; i++) {
            b1.put(i, (byte) (i * 31));
        }
        b1.position(4).limit(1284);
        long rk1 = RenderKey.pack(1, 2, RenderKey.BLEND_NONE, RenderKey.DEPTH_LEQUAL, 0, 0);
        sink.flush(rk1, b1, 40, 10);
        checkEq(4, b1.position(), "caller buffer position preserved");
        checkEq(1284, b1.limit(), "caller buffer limit preserved");
        checkEq(77, gl.boundVao, "previous VAO restored");
        checkEq(88, gl.boundArrayBuf, "previous ARRAY_BUFFER restored");
        checkEq(1, gl.bufferDataCalls, "initial bufferData called once");
        checkEq(4096L, gl.lastBufferDataSize, "initial bufferData size=4096");
        checkEq(VesselImmediateBatcher.StreamingVboFlushSink.GL_STREAM_DRAW,
            gl.lastBufferDataUsage, "initial bufferData uses GL_STREAM_DRAW");
        checkEq(0L, sink.orphanCount(), "initial alloc does not increment orphanCount");
        checkEq(1L, sink.bufferAllocations(), "bufferAllocations=1");
        checkEq(0L, gl.lastSubDataOffset, "flush 1 offset=0");
        checkEq(0, gl.lastDrawFirst, "flush 1 firstVertex=0");
        checkEq(60, gl.lastDrawCount, "flush 1 count=60 (10 expanded quads)");
        checkEq(rk1, boundState[0], "stateBinder got rk1");
        checkEq(32L, boundState[1], "stateBinder got stride 32");
        checkEq(10L, boundState[2], "stateBinder got quadCount 10");
        checkEq(60L, boundState[3], "stateBinder got expanded vertexCount 60");
        checkEq(1920, gl.lastUploadedBytes.length, "uploaded expanded quad byte length");
        checkEq(b1.get(4) & 0xFF, gl.lastUploadedBytes[0] & 0xFF, "uploaded first byte matches");
        checkEq(b1.get(1283) & 0xFF, gl.lastUploadedBytes[1919] & 0xFF, "uploaded last byte matches");

        // Flush 2: 1920B -> offset 1920, firstVertex 60, no orphan (3840 <= 4096).
        sink.flush(rk1, b1, 40, 10);
        checkEq(1, gl.bufferDataCalls, "flush 2 did not orphan");
        checkEq(1920L, gl.lastSubDataOffset, "flush 2 offset=1920");
        checkEq(60, gl.lastDrawFirst, "flush 2 firstVertex=60");

        // Flush 3: 1920B -> 3840 + 1920 > 4096 -> orphan wrap!
        sink.flush(rk1, b1, 40, 10);
        checkEq(2, gl.bufferDataCalls, "flush 3 orphaned ring VBO");
        checkEq(1L, sink.orphanCount(), "orphanCount=1");
        checkEq(0L, gl.lastSubDataOffset, "flush 3 reset offset=0");
        checkEq(0, gl.lastDrawFirst, "flush 3 firstVertex=0");

        // Flush 4: raw 16 verts * 32B (512B, quadCount=0) -> offset 1920..2432;
        // then stride 60 (10 verts = 600B) -> 2432 aligns up to 2460 (41 * 60).
        ByteBuffer bPad = ByteBuffer.allocateDirect(512);
        sink.flush(rk1, bPad, 16, 0);
        checkEq(1920L, gl.lastSubDataOffset, "flush 4a raw offset=1920");
        ByteBuffer b3 = ByteBuffer.allocateDirect(600);
        sink.flush(rk1, b3, 10, 0);
        checkEq(2460L, gl.lastSubDataOffset, "flush 4b aligned offset=2460");
        checkEq(41, gl.lastDrawFirst, "flush 4b firstVertex=41");
        checkEq(1L, sink.orphanCount(), "still 1 orphan");

        // Explicit orphan() forces orphan on next flush even with room left.
        sink.orphan();
        sink.flush(rk1, b3, 10, 0);
        checkEq(3, gl.bufferDataCalls, "explicit orphan triggered bufferData");
        checkEq(2L, sink.orphanCount(), "orphanCount=2");
        checkEq(0L, gl.lastSubDataOffset, "explicit orphan offset=0");

        // Oversized flush (50 quads = 6400B -> 9600B expanded > 4096B) grows ring to 16384 and orphans.
        ByteBuffer big = ByteBuffer.allocateDirect(6400);
        sink.flush(rk1, big, 200, 50);
        checkEq(16384, sink.ringCapacityBytes(), "ring grew to 16384 for expanded 9600B batch");
        checkEq(3L, sink.orphanCount(), "grow increments orphanCount");
        checkEq(0L, gl.lastSubDataOffset, "oversized flush at offset 0");

        // Heap ByteBuffer is staged into a direct buffer before glBufferSubData (both expanded and raw).
        byte[] heapArr = new byte[128];
        heapArr[0] = 0x5A;
        heapArr[127] = (byte) 0xA5;
        sink.flush(rk1, ByteBuffer.wrap(heapArr), 4, 1);
        check(gl.lastUploadWasDirect, "heap ByteBuffer copied to direct buffer for GL");
        checkEq(192, gl.lastUploadedBytes.length, "heap quad expanded to 192 bytes");
        checkEq(0x5A, gl.lastUploadedBytes[0] & 0xFF, "heap copy first byte matches");
        checkEq(0xA5, gl.lastUploadedBytes[191] & 0xFF, "heap copy last byte matches");

        byte[] heapRaw = new byte[48];
        heapRaw[0] = 0x33;
        heapRaw[47] = (byte) 0xCC;
        sink.flush(rk1, ByteBuffer.wrap(heapRaw), 3, 0);
        check(gl.lastUploadWasDirect, "raw heap triangle staged into direct buffer");
        checkEq(48, gl.lastUploadedBytes.length, "raw heap triangle not expanded");
        checkEq(0x33, gl.lastUploadedBytes[0] & 0xFF, "raw heap first byte matches");
        checkEq(0xCC, gl.lastUploadedBytes[47] & 0xFF, "raw heap last byte matches");

        // Integration with VesselImmediateBatcher (2 four-vertex quads -> 12 triangle vertices).
        VesselImmediateBatcher batcher = new VesselImmediateBatcher(sink);
        batcher.begin(rk1);
        batcher.emitQuad(new byte[64], 64);
        batcher.emitQuad(new byte[64], 64);
        batcher.end();
        long beforeDraws = sink.drawCount();
        checkEq(1, batcher.flushAll(), "batcher coalesced 2 quads into 1 draw");
        checkEq(beforeDraws + 1L, sink.drawCount(), "sink received coalesced draw");
        checkEq(12, gl.lastDrawCount, "2 coalesced quads drew 12 triangle vertices");
        checkEq(192, gl.lastUploadedBytes.length, "sink uploaded 192 expanded coalesced bytes");
        batcher.destroy();

        // Failure inside bufferSubData restores GL bindings and caller buffer position/limit.
        gl.failSubData = true;
        expectThrows(IllegalStateException.class, "subData failure propagates", new ThrowingRunnable() {
            @Override public void run() { sink.flush(rk1, b1, 40, 10); }
        });
        checkEq(77, gl.boundVao, "VAO restored on failure");
        checkEq(88, gl.boundArrayBuf, "ARRAY_BUFFER restored on failure");
        checkEq(4, b1.position(), "caller pos restored on failure");
        gl.failSubData = false;

        // Close deletes VBO/VAO once, is idempotent, and rejects further flushes.
        int expectedVao = sink.vaoId();
        int expectedVbo = sink.vboId();
        sink.close();
        check(sink.isClosed(), "sink isClosed=true");
        checkEq(0, sink.vaoId(), "vaoId cleared");
        checkEq(0, sink.vboId(), "vboId cleared");
        checkEq(1, gl.delBufCalls, "deleteBuffers called once");
        checkEq(1, gl.delVaoCalls, "deleteVertexArrays called once");
        checkEq(expectedVbo, gl.lastDeletedBuf, "deleted matching VBO");
        checkEq(expectedVao, gl.lastDeletedVao, "deleted matching VAO");
        sink.close();
        checkEq(1, gl.delBufCalls, "close is idempotent for VBO");
        checkEq(1, gl.delVaoCalls, "close is idempotent for VAO");
        expectThrows(IllegalStateException.class, "flush after close throws", new ThrowingRunnable() {
            @Override public void run() { sink.flush(rk1, b1, 40, 10); }
        });

        // Partial allocation leak guard: genBuffers returning 0 deletes newly created VAO.
        MockStreamingGl leakGl = new MockStreamingGl();
        leakGl.failGenBufZero = true;
        final VesselImmediateBatcher.StreamingVboFlushSink leakSink =
            new VesselImmediateBatcher.StreamingVboFlushSink(leakGl, 4096);
        expectThrows(IllegalStateException.class, "genBuffers=0 throws", new ThrowingRunnable() {
            @Override public void run() { leakSink.flush(rk1, b3, 10, 0); }
        });
        checkEq(1, leakGl.genVaoCalls, "VAO generated");
        checkEq(1, leakGl.delVaoCalls, "VAO cleaned up when genBuffers returned 0");
        leakSink.close();
        checkEq(1, leakGl.delVaoCalls, "close after failed alloc does not double-delete VAO");

        // Close deletes VAO even if deleteBuffers throws (suppressing secondary error).
        MockStreamingGl closeErrGl = new MockStreamingGl();
        VesselImmediateBatcher.StreamingVboFlushSink closeErrSink =
            new VesselImmediateBatcher.StreamingVboFlushSink(closeErrGl, 4096);
        closeErrSink.flush(rk1, b3, 10, 0);
        closeErrGl.failDeleteBuf = true;
        closeErrGl.failDeleteVao = true;
        try {
            closeErrSink.close();
            fail("close should propagate deleteBuffers error");
        } catch (IllegalStateException ex) {
            checkEq(1, closeErrGl.delVaoCalls, "deleteVertexArrays still ran after deleteBuffers threw");
            checkEq(1, ex.getSuppressed().length, "deleteVertexArrays error attached as suppressed");
        }
    }

    private static byte[] makeTaggedVertices(int vertexCount, int strideBytes, int baseTag) {
        byte[] out = new byte[vertexCount * strideBytes];
        for (int v = 0; v < vertexCount; v++) {
            int off = v * strideBytes;
            for (int b = 0; b < strideBytes; b++) {
                out[off + b] = (byte) ((baseTag + v) * 17 + b);
            }
        }
        return out;
    }

    private static void checkVertexMatches(
        byte[] uploaded, int uploadedIdx, byte[] source, int sourceIdx, int strideBytes, String label
    ) {
        int uOff = uploadedIdx * strideBytes;
        int sOff = sourceIdx * strideBytes;
        for (int b = 0; b < strideBytes; b++) {
            if (uploaded[uOff + b] != source[sOff + b]) {
                fail(label + " mismatch at byte " + b
                    + ": expected=" + (source[sOff + b] & 0xFF)
                    + " actual=" + (uploaded[uOff + b] & 0xFF));
                return;
            }
        }
        passed++;
    }

    private static void testStreamingVboFlushSinkQuadExpansionAndTopology() {
        final int stride = 16;
        final long rk = RenderKey.pack(5, 1, RenderKey.BLEND_NONE, RenderKey.DEPTH_DISABLED, 0, 0);

        // 1. Default sink + batcher with 2 ordinary 4-vertex quads -> 4 triangles (12 verts) with (0,1,2,0,2,3).
        MockStreamingGl gl = new MockStreamingGl();
        VesselImmediateBatcher.StreamingVboFlushSink sink =
            new VesselImmediateBatcher.StreamingVboFlushSink(gl);
        checkEq(VesselImmediateBatcher.StreamingVboFlushSink.GL_TRIANGLES, sink.drawMode(),
            "default sink drawMode is GL_TRIANGLES");
        byte[] q0 = makeTaggedVertices(4, stride, 1);
        byte[] q1 = makeTaggedVertices(4, stride, 10);
        VesselImmediateBatcher batcher = new VesselImmediateBatcher(sink);
        batcher.begin(rk);
        batcher.emitQuad(q0, q0.length);
        batcher.emitQuad(q1, q1.length);
        batcher.end();
        checkEq(1, batcher.flushAll(), "2 ordinary quads flushed in 1 draw");
        checkEq(VesselImmediateBatcher.StreamingVboFlushSink.GL_TRIANGLES, gl.lastDrawMode,
            "default sink emits GL_TRIANGLES");
        checkEq(0, gl.lastDrawFirst, "firstVertex=0");
        checkEq(12, gl.lastDrawCount, "2 quads expanded to 12 triangle vertices");
        checkEq(12 * stride, gl.lastUploadedBytes.length, "2 quads uploaded 192 bytes");
        checkEq(12L, sink.totalVertexCount(), "totalVertexCount tracks 12 expanded vertices");
        checkEq(12L * stride, sink.totalBytesUploaded(), "totalBytesUploaded tracks 192 expanded bytes");
        int[] order = new int[] { 0, 1, 2, 0, 2, 3 };
        for (int i = 0; i < 6; i++) {
            checkVertexMatches(gl.lastUploadedBytes, i, q0, order[i], stride, "q0 tri vert " + i);
            checkVertexMatches(gl.lastUploadedBytes, 6 + i, q1, order[i], stride, "q1 tri vert " + i);
        }

        // 2. Sliced read-only direct buffer and sliced heap buffer expand accurately and restore pos/limit.
        ByteBuffer roDirect = ByteBuffer.allocateDirect(stride * 6).order(ByteOrder.nativeOrder());
        roDirect.position(stride);
        roDirect.put(q0);
        roDirect.position(stride).limit(stride * 5);
        ByteBuffer roView = roDirect.asReadOnlyBuffer();
        sink.flush(rk, roView, 4, 1);
        checkEq(stride, roView.position(), "roDirect position preserved");
        checkEq(stride * 5, roView.limit(), "roDirect limit preserved");
        checkEq(6, gl.lastDrawCount, "sliced roDirect quad expanded to 6 verts");
        for (int i = 0; i < 6; i++) {
            checkVertexMatches(gl.lastUploadedBytes, i, q0, order[i], stride, "roDirect tri vert " + i);
        }

        byte[] heapBacking = new byte[stride * 6];
        System.arraycopy(q1, 0, heapBacking, stride, stride * 4);
        ByteBuffer heapSlice = ByteBuffer.wrap(heapBacking, stride, stride * 4);
        sink.flush(rk, heapSlice, 4, 1);
        checkEq(stride, heapSlice.position(), "heapSlice position preserved");
        checkEq(stride * 5, heapSlice.limit(), "heapSlice limit preserved");
        checkEq(6, gl.lastDrawCount, "sliced heap quad expanded to 6 verts");
        for (int i = 0; i < 6; i++) {
            checkVertexMatches(gl.lastUploadedBytes, i, q1, order[i], stride, "heapSlice tri vert " + i);
        }

        // 3. 3 four-vertex quads (12 verts) expand to 18 verts (not mistaken for 4 triangles).
        byte[] q3 = makeTaggedVertices(12, stride, 20);
        sink.flush(rk, ByteBuffer.wrap(q3), 12, 3);
        checkEq(18, gl.lastDrawCount, "3 quads (12 verts) expand to 18 verts");
        checkEq(18 * stride, gl.lastUploadedBytes.length, "3 quads upload 18*stride bytes");

        // 4. Explicit pre-triangulated quads (6 verts/quad) are preserved verbatim.
        byte[] preTri = makeTaggedVertices(6, stride, 40);
        batcher.begin(rk);
        batcher.emitQuad(preTri, 0, preTri.length, 6, 0f, 0f, 0f, 1f, 1f, 0f);
        batcher.end();
        checkEq(1, batcher.flushAll(), "pre-triangulated quad flushed");
        checkEq(6, gl.lastDrawCount, "pre-triangulated 6-vert quad not re-expanded");
        check(Arrays.equals(preTri, gl.lastUploadedBytes), "pre-triangulated quad bytes preserved verbatim");

        // 5. Explicit single triangles (3 verts/call) and 4 triangles (12 verts, quadCount=4) preserved verbatim.
        byte[] tri1 = makeTaggedVertices(3, stride, 60);
        batcher.begin(rk);
        batcher.emitQuad(tri1, 0, tri1.length, 3, 0f, 0f, 0f, 1f, 1f, 0f);
        batcher.emitQuad(tri1, 0, tri1.length, 3, 2f, 0f, 0f, 3f, 1f, 0f);
        batcher.emitQuad(tri1, 0, tri1.length, 3, 4f, 0f, 0f, 5f, 1f, 0f);
        batcher.emitQuad(tri1, 0, tri1.length, 3, 6f, 0f, 0f, 7f, 1f, 0f);
        batcher.end();
        checkEq(1, batcher.flushAll(), "4 explicit triangles flushed");
        checkEq(12, gl.lastDrawCount, "4 explicit triangles (12 verts, quadCount=4) not expanded");
        checkEq(12 * stride, gl.lastUploadedBytes.length, "4 explicit triangles upload 12*stride bytes");

        // 6. Raw triangle flush with quadCount=0 preserved verbatim even for 4 or 12 vertices.
        byte[] raw12 = makeTaggedVertices(12, stride, 80);
        sink.flush(rk, ByteBuffer.wrap(raw12), 12, 0);
        checkEq(12, gl.lastDrawCount, "raw 12 verts with quadCount=0 preserved");
        check(Arrays.equals(raw12, gl.lastUploadedBytes), "raw 12 verts bytes preserved verbatim");
        batcher.destroy();
        sink.close();

        // 7. Explicit GL_QUADS mode passes 4-vertex quads through without expansion.
        MockStreamingGl quadGl = new MockStreamingGl();
        VesselImmediateBatcher.StreamingVboFlushSink quadSink =
            new VesselImmediateBatcher.StreamingVboFlushSink(
                quadGl, 4096, VesselImmediateBatcher.StreamingVboFlushSink.GL_QUADS, null, null);
        byte[] twoQuads = makeTaggedVertices(8, stride, 100);
        quadSink.flush(rk, ByteBuffer.wrap(twoQuads), 8, 2);
        checkEq(VesselImmediateBatcher.StreamingVboFlushSink.GL_QUADS, quadGl.lastDrawMode,
            "GL_QUADS sink preserves draw mode");
        checkEq(8, quadGl.lastDrawCount, "GL_QUADS sink keeps 8 vertices");
        check(Arrays.equals(twoQuads, quadGl.lastUploadedBytes), "GL_QUADS sink preserves bytes verbatim");
        quadSink.close();

        // 8. Non-divisible quad byte length fails fast before allocating GL objects.
        MockStreamingGl badGl = new MockStreamingGl();
        final VesselImmediateBatcher.StreamingVboFlushSink badSink =
            new VesselImmediateBatcher.StreamingVboFlushSink(badGl);
        expectThrows(IllegalArgumentException.class, "unaligned quad byte length", new ThrowingRunnable() {
            @Override public void run() { badSink.flush(rk, ByteBuffer.allocateDirect(65), 4, 1); }
        });
        checkEq(0, badGl.genVaoCalls, "no VAO allocated on invalid quad byte length");
        checkEq(0, badGl.bufferDataCalls, "no bufferData called on invalid quad byte length");
        badSink.close();
    }

    private static void testBatcherMixedQuadAndExplicitTriangleTopology() {
        final int stride = 16;
        final long rk = RenderKey.pack(7, 2, RenderKey.BLEND_NONE, RenderKey.DEPTH_DISABLED, 0, 0);
        final int[] quadOrder = new int[] { 0, 1, 2, 0, 2, 3 };

        // 1. Explicit triangle counts 3, 3, 6 (12 verts across 3 submissions) stay 12 verts verbatim.
        MockStreamingGl gl = new MockStreamingGl();
        VesselImmediateBatcher.StreamingVboFlushSink sink =
            new VesselImmediateBatcher.StreamingVboFlushSink(gl);
        VesselImmediateBatcher batcher = new VesselImmediateBatcher(sink);
        byte[] tri3a = makeTaggedVertices(3, stride, 1);
        byte[] tri3b = makeTaggedVertices(3, stride, 10);
        byte[] tri6 = makeTaggedVertices(6, stride, 20);
        byte[] expected12 = new byte[12 * stride];
        System.arraycopy(tri3a, 0, expected12, 0, tri3a.length);
        System.arraycopy(tri3b, 0, expected12, tri3a.length, tri3b.length);
        System.arraycopy(tri6, 0, expected12, tri3a.length + tri3b.length, tri6.length);

        batcher.begin(rk);
        batcher.emitQuad(tri3a, 0, tri3a.length, 3, 0f, 0f, 0f, 1f, 1f, 0f);
        batcher.emitQuad(tri3b, 0, tri3b.length, 3, 2f, 0f, 0f, 3f, 1f, 0f);
        batcher.emitQuad(tri6, 0, tri6.length, 6, 4f, 0f, 0f, 5f, 1f, 0f);
        batcher.end();
        checkEq(3, batcher.pendingQuadCount(), "pendingQuadCount tracks 3 explicit submissions");
        checkEq(1, batcher.flushAll(), "3,3,6 explicit triangles flush as 1 draw");
        checkEq(0, batcher.pendingQuadCount(), "pendingQuadCount cleared after flush");
        checkEq(1, gl.drawCalls, "1 GL draw for 3,3,6 explicit triangles");
        checkEq(12, gl.lastDrawCount, "3,3,6 explicit triangles emit 12 vertices, not 18");
        check(Arrays.equals(expected12, gl.lastUploadedBytes), "3,3,6 explicit triangle bytes uploaded verbatim");
        checkEq(0L, batcher.stats().overlapFlushes(), "no spurious overlapFlush for 3,3,6");

        // 2. Switching between raw 4-vertex quads and explicit triangle counts splits the bucket in order.
        gl.drawCounts.clear();
        gl.uploadedBatches.clear();
        gl.drawCalls = 0;
        byte[] q0 = makeTaggedVertices(4, stride, 50);
        byte[] q1 = makeTaggedVertices(4, stride, 70);
        batcher.begin(rk);
        batcher.emitQuad(q0, q0.length, 0f, 0f, 1f, 1f);
        batcher.emitQuad(tri3a, 0, tri3a.length, 3, 2f, 0f, 0f, 3f, 1f, 0f);
        batcher.emitQuad(tri3b, 0, tri3b.length, 3, 4f, 0f, 0f, 5f, 1f, 0f);
        batcher.emitQuad(tri6, 0, tri6.length, 6, 6f, 0f, 0f, 7f, 1f, 0f);
        batcher.emitQuad(q1, 0, q1.length, 4, 8f, 0f, 0f, 9f, 1f, 0f);
        batcher.end();
        checkEq(1, batcher.flushAll(), "trailing raw quad flushed on flushAll");
        checkEq(3, gl.drawCalls, "mixed 4 -> (3,3,6) -> 4 split into 3 draws");
        checkEq(6, gl.drawCounts.get(0).intValue(), "draw 0 expands first raw quad to 6 verts");
        checkEq(12, gl.drawCounts.get(1).intValue(), "draw 1 preserves 3,3,6 explicit triangles as 12 verts");
        checkEq(6, gl.drawCounts.get(2).intValue(), "draw 2 expands trailing raw quad to 6 verts");
        for (int i = 0; i < 6; i++) {
            checkVertexMatches(gl.uploadedBatches.get(0), i, q0, quadOrder[i], stride, "split q0 vert " + i);
            checkVertexMatches(gl.uploadedBatches.get(2), i, q1, quadOrder[i], stride, "split q1 vert " + i);
        }
        check(Arrays.equals(expected12, gl.uploadedBatches.get(1)), "middle 3,3,6 batch bytes preserved verbatim");
        checkEq(0L, batcher.stats().overlapFlushes(), "topology split alone does not bump overlapFlushes");

        // 3. float[] overload with 3, 3, 6 also preserves 12 vertices verbatim.
        gl.drawCounts.clear();
        gl.uploadedBatches.clear();
        gl.drawCalls = 0;
        int floatsPerVert = stride / 4;
        float[] fTri3a = new float[3 * floatsPerVert];
        float[] fTri3b = new float[3 * floatsPerVert];
        float[] fTri6 = new float[6 * floatsPerVert];
        for (int i = 0; i < fTri3a.length; i++) {
            fTri3a[i] = 100f + i;
            fTri3b[i] = 200f + i;
        }
        for (int i = 0; i < fTri6.length; i++) {
            fTri6[i] = 300f + i;
        }
        batcher.begin(rk);
        batcher.emitQuad(fTri3a, 0, fTri3a.length * 4, 3, 0f, 0f, 0f, 1f, 1f, 0f);
        batcher.emitQuad(fTri3b, 0, fTri3b.length * 4, 3, 2f, 0f, 0f, 3f, 1f, 0f);
        batcher.emitQuad(fTri6, 0, fTri6.length * 4, 6, 4f, 0f, 0f, 5f, 1f, 0f);
        batcher.end();
        checkEq(1, batcher.flushAll(), "float[] 3,3,6 flushed in 1 draw");
        checkEq(12, gl.lastDrawCount, "float[] 3,3,6 emits 12 vertices verbatim");
        checkEq(12 * stride, gl.lastUploadedBytes.length, "float[] 3,3,6 uploads 12*stride bytes");

        // 4. Verified through BatchFlushSink wrapper: explicit batch reports quadCount=0, raw reports 1.
        final List<Integer> seenV = new ArrayList<Integer>();
        final List<Integer> seenQ = new ArrayList<Integer>();
        BatchFlushSink proxy = new BatchFlushSink() {
            @Override
            public void flush(long renderKey, ByteBuffer vertices, int vertexCount, int quadCount) {
                seenV.add(Integer.valueOf(vertexCount));
                seenQ.add(Integer.valueOf(quadCount));
                sink.flush(renderKey, vertices, vertexCount, quadCount);
            }
        };
        VesselImmediateBatcher wrapped = new VesselImmediateBatcher(proxy);
        wrapped.begin(rk);
        wrapped.emitQuad(tri3a, 0, tri3a.length, 3, 0f, 0f, 0f, 1f, 1f, 0f);
        wrapped.emitQuad(tri3b, 0, tri3b.length, 3, 2f, 0f, 0f, 3f, 1f, 0f);
        wrapped.emitQuad(tri6, 0, tri6.length, 6, 4f, 0f, 0f, 5f, 1f, 0f);
        wrapped.emitQuad(q0, q0.length, 6f, 0f, 7f, 1f);
        wrapped.end();
        wrapped.flushAll();
        checkEq(2, seenV.size(), "wrapped sink received 2 flushes");
        checkEq(12, seenV.get(0).intValue(), "wrapped explicit vertexCount=12");
        checkEq(0, seenQ.get(0).intValue(), "wrapped explicit quadCount=0");
        checkEq(4, seenV.get(1).intValue(), "wrapped raw quad vertexCount=4");
        checkEq(1, seenQ.get(1).intValue(), "wrapped raw quad quadCount=1");

        // 5. Splitting a same-key bucket alongside an overlapping other key preserves ascending order.
        final long rkOther = RenderKey.pack(8, 3, RenderKey.BLEND_NONE, RenderKey.DEPTH_DISABLED, 0, 0);
        final List<Long> orderKeys = new ArrayList<Long>();
        VesselImmediateBatcher ordered = new VesselImmediateBatcher(new BatchFlushSink() {
            @Override
            public void flush(long renderKey, ByteBuffer vertices, int vertexCount, int quadCount) {
                orderKeys.add(Long.valueOf(renderKey));
            }
        });
        ordered.begin(rk);
        ordered.emitQuad(q0, q0.length, 0f, 0f, 10f, 10f);
        ordered.end();
        ordered.begin(rkOther);
        ordered.emitQuad(q0, q0.length, 20f, 0f, 30f, 10f);
        ordered.end();
        ordered.begin(rk);
        ordered.emitQuad(tri3a, 0, tri3a.length, 3, 25f, 0f, 0f, 35f, 10f, 0f);
        ordered.end();
        ordered.flushAll();
        checkEq(3, orderKeys.size(), "3 ordered draws emitted");
        checkEq(rk, orderKeys.get(0).longValue(), "first draw is earlier rk raw quad");
        checkEq(rkOther, orderKeys.get(1).longValue(), "second draw is overlapping rkOther");
        checkEq(rk, orderKeys.get(2).longValue(), "third draw is new rk explicit triangle");
        checkEq(1L, ordered.stats().overlapFlushes(), "overlapFlush counted when other key overlapped");

        ordered.destroy();
        wrapped.destroy();
        batcher.destroy();
        sink.close();
    }

    private static void testBatcherCancelledOverlapDoesNotIncrementOverlapFlushes()
            throws Exception {
        final int stride = 16;
        final int chunkBytes = 64;
        final long rkA = RenderKey.pack(9, 1, RenderKey.BLEND_NONE, RenderKey.DEPTH_DISABLED, 0, 0);
        final long rkB = RenderKey.pack(10, 2, RenderKey.BLEND_NONE, RenderKey.DEPTH_DISABLED, 0, 0);
        final byte[] quad = makeTaggedVertices(4, stride, 1);
        final byte[] tri3 = makeTaggedVertices(3, stride, 20);

        // 1. Cancel pending flushes while B's noncontiguous bytes finish gathering, after old A
        // flushed for a topology switch. Only A reached the sink, so overlapFlushes stays 0.
        final List<Long> flushedKeys = new ArrayList<Long>();
        final VesselImmediateBatcher batcher = new VesselImmediateBatcher(new BatchFlushSink() {
            @Override
            public void flush(long renderKey, ByteBuffer vertices, int vertexCount, int quadCount) {
                synchronized (flushedKeys) {
                    flushedKeys.add(Long.valueOf(renderKey));
                }
            }
        }, 512, 4096, chunkBytes);
        final AtomicInteger gatherCount = new AtomicInteger();
        final CountDownLatch bGathered = new CountDownLatch(1);
        final CountDownLatch allowBProceed = new CountDownLatch(1);
        final AtomicBoolean timedOut = new AtomicBoolean();
        batcher.beforeFlushSinkHookForTest = new Runnable() {
            @Override
            public void run() {
                if (gatherCount.incrementAndGet() == 2) {
                    bGathered.countDown();
                    try {
                        if (!allowBProceed.await(5L, TimeUnit.SECONDS)) {
                            timedOut.set(true);
                        }
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                        timedOut.set(true);
                    }
                }
            }
        };

        // Interleave 64-byte quads across A and B so both buckets span noncontiguous chunks while
        // keeping their XY bounds strictly disjoint.
        batcher.begin(rkA);
        batcher.emitQuad(quad, quad.length, 0f, 0f, 10f, 10f);
        batcher.end();
        batcher.begin(rkB);
        batcher.emitQuad(quad, quad.length, 20f, 0f, 30f, 10f);
        batcher.end();
        batcher.begin(rkA);
        batcher.emitQuad(quad, quad.length, 11f, 0f, 15f, 10f);
        batcher.end();
        batcher.begin(rkB);
        batcher.emitQuad(quad, quad.length, 31f, 0f, 35f, 10f);
        batcher.end();

        final AtomicReference<Throwable> caught = new AtomicReference<Throwable>();
        Thread worker = new Thread(new Runnable() {
            @Override
            public void run() {
                try {
                    batcher.begin(rkA);
                    batcher.emitQuad(tri3, 0, tri3.length, 3, 25f, 0f, 0f, 35f, 10f, 0f);
                } catch (Throwable t) {
                    caught.set(t);
                }
            }
        }, "batcher-cancel-overlap-gather");
        worker.setDaemon(true);
        worker.start();
        try {
            check(bGathered.await(5L, TimeUnit.SECONDS), "B finished noncontiguous gather");
            synchronized (flushedKeys) {
                checkEq(1, flushedKeys.size(), "only old A reached sink before B cancel");
                checkEq(rkA, flushedKeys.get(0).longValue(), "first sink draw was A");
            }
            Thread canceller = new Thread(new Runnable() {
                @Override
                public void run() {
                    batcher.cancelPendingFlushes();
                }
            }, "batcher-cancel-overlap-trigger");
            canceller.setDaemon(true);
            canceller.start();
            canceller.join(5000L);
            check(!canceller.isAlive(), "cancelPendingFlushes returned without blocking");
        } finally {
            allowBProceed.countDown();
            worker.join(5000L);
            batcher.beforeFlushSinkHookForTest = null;
        }
        check(!worker.isAlive() && !timedOut.get(), "worker thread exited cleanly");
        check(caught.get() instanceof IllegalStateException,
            "cancelled overlap emit threw IllegalStateException");
        synchronized (flushedKeys) {
            checkEq(1, flushedKeys.size(), "cancelled B never reached sink");
        }
        checkEq(0L, batcher.stats().overlapFlushes(),
            "cancelled other-key flush does not increment overlapFlushes");
        batcher.destroy();

        // 2. If B actually reaches the sink before cancelPendingFlushes, overlapFlushes IS counted.
        final List<Long> flushedKeys2 = new ArrayList<Long>();
        final AtomicReference<VesselImmediateBatcher> ref2 = new AtomicReference<VesselImmediateBatcher>();
        VesselImmediateBatcher batcher2 = new VesselImmediateBatcher(new BatchFlushSink() {
            @Override
            public void flush(long renderKey, ByteBuffer vertices, int vertexCount, int quadCount) {
                flushedKeys2.add(Long.valueOf(renderKey));
                if (renderKey == rkB) {
                    ref2.get().cancelPendingFlushes();
                }
            }
        }, 512, 4096, chunkBytes);
        ref2.set(batcher2);
        batcher2.begin(rkA);
        batcher2.emitQuad(quad, quad.length, 0f, 0f, 10f, 10f);
        batcher2.end();
        batcher2.begin(rkB);
        batcher2.emitQuad(quad, quad.length, 20f, 0f, 30f, 10f);
        batcher2.end();
        boolean stopped2 = false;
        try {
            batcher2.begin(rkA);
            batcher2.emitQuad(tri3, 0, tri3.length, 3, 25f, 0f, 0f, 35f, 10f, 0f);
        } catch (IllegalStateException expected) {
            stopped2 = true;
        }
        check(stopped2, "cancel inside B sink threw IllegalStateException");
        checkEq(2, flushedKeys2.size(), "both A and B reached sink");
        checkEq(1L, batcher2.stats().overlapFlushes(),
            "delivered other-key flush still increments overlapFlushes on cancel");
        batcher2.destroy();
    }

    private static void pass(String label) {
        passed++;
        assert label != null;
    }

    private static void fail(String message) {
        failed++;
        System.err.println("FAIL: " + message);
    }

    private static void check(boolean cond, String label) {
        if (cond) {
            passed++;
        } else {
            fail(label);
        }
    }

    private static void checkEq(long expected, long actual, String label) {
        if (expected == actual) {
            passed++;
        } else {
            fail(label + ": expected=" + expected + " actual=" + actual);
        }
    }

    private static void expectThrows(Class<? extends Throwable> expected, String label, ThrowingRunnable r) {
        try {
            r.run();
        } catch (Throwable t) {
            if (expected.isInstance(t)) {
                passed++;
                return;
            }
            fail(label + ": expected " + expected.getName() + " but got " + t);
            return;
        }
        fail(label + ": expected " + expected.getName() + " but nothing was thrown");
    }
}