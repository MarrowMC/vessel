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
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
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

        testRenderKeyPackUnpack();
        testBatcher1000GlyphsCollapseToOne();
        testBatcher500InterleavedNonOverlapping();
        testBatcherMultiChunkNonContiguousGather();
        testBatcherOverlapPreservesPaintersOrder();
        testBatcher3dOpaqueVsTranslucentOverlap();
        testBatcherScissorFlushesAndIntersection();
        testBatcherBufferCapAutoFlush();
        testBatcherFloatEmissionAndUnalignedMix();
        testBatcherUnboundedFlushForKeyAndGuards();
        testBatcherResetAndDestroyLifecycle();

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

        batcher.destroy();
        batcher.destroy(); // idempotent
        check(batcher.isDestroyed(), "isDestroyed true");
        checkEq(0, batcher.arenaCapacityBytes(), "arena dropped on destroy");
        checkEq(0, batcher.pendingQuadCount(), "pending 0 on destroy");
        expectThrows(IllegalStateException.class, "begin after destroy", () -> batcher.begin(key));
        expectThrows(IllegalStateException.class, "flushAll after destroy", batcher::flushAll);
        expectThrows(IllegalStateException.class, "reset after destroy", batcher::reset);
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