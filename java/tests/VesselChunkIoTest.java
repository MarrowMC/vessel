package com.marrow.hostcore;

import com.marrow.hostcore.VesselChunkIoPool.Compression;
import com.marrow.hostcore.VesselChunkIoPool.IoStats;
import com.marrow.hostcore.VesselDynamicFramePacer.PacerStats;
import com.marrow.hostcore.VesselDynamicFramePacer.RenderFactorCache;
import java.io.ByteArrayOutputStream;
import java.io.DataInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.Random;
import java.util.concurrent.Callable;
import java.util.concurrent.CancellationException;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.zip.CRC32;
import java.util.zip.DataFormatException;
import java.util.zip.Deflater;
import java.util.zip.GZIPOutputStream;

/**
 * Pure Java 8 verification suite for {@link VesselChunkIoPool} and {@link VesselDynamicFramePacer}.
 */
public final class VesselChunkIoTest {
    private static int passed;
    private static int failed;

    private VesselChunkIoTest() {
    }

    /** Entry point; exits with code {@code 0} when all checks pass, {@code 1} otherwise. */
    public static void main(String[] args) throws Exception {
        try {
            testClassfileJava8();
            testDefaultsAndValidation();
            testPriorityOrderingAndDynamicFocus();
            testInFlightCoalescingAndKeyIsolation();
            testCoalescingCapAndOpCodecIsolation();
            testWorldUnloadAndCancelFarChunks();
            testUnloadBetweenInFlightRemovalAndPublish();
            testAtomicFocusTupleSnapshot();
            testFailureIsolationAndShutdown();
            testConcurrent8ThreadStress();
            testZlibGzipCodecsAndZipBombProtection();
            testDynamicFramePacerTransitions();
            testDynamicFramePacerInstantWakePark();
            testRenderFactorCacheInvalidationAndParity();
            testRenderFactorCacheExactKeysAndAtomicPublish();
        } finally {
            VesselChunkIoPool.releaseCurrentThreadCodec();
        }

        checkEq(
            Integer.valueOf(0),
            Integer.valueOf(VesselChunkIoPool.totalActiveNativeCodecHandles()),
            "zero global native zlib handles remaining at test exit"
        );
        System.out.println("[VesselChunkIoTest] passed=" + passed + " failed=" + failed);
        if (failed != 0) {
            System.exit(1);
        }
    }

    private static void testClassfileJava8() throws IOException {
        checkEq(Integer.valueOf(52), Integer.valueOf(readClassMajorVersion(VesselChunkIoPool.class)), "VesselChunkIoPool major version 52");
        checkEq(Integer.valueOf(52), Integer.valueOf(readClassMajorVersion(VesselDynamicFramePacer.class)), "VesselDynamicFramePacer major version 52");
    }

    private static void testDefaultsAndValidation() {
        int expectedDefault = Math.max(1, Math.min(8, Runtime.getRuntime().availableProcessors() / 2));
        checkEq(Integer.valueOf(expectedDefault), Integer.valueOf(VesselChunkIoPool.defaultWorkerCount()), "default worker count formula");

        VesselChunkIoPool defaultPool = new VesselChunkIoPool();
        try {
            checkEq(Integer.valueOf(expectedDefault), Integer.valueOf(defaultPool.workerCount()), "default pool worker count");
            checkEq(VesselChunkIoPool.DEFAULT_THREAD_PREFIX, defaultPool.threadNamePrefix(), "default thread prefix");
        } finally {
            check(defaultPool.shutdown(5_000L), "default pool shuts down cleanly");
        }

        checkThrows(IllegalArgumentException.class, "workerCount=0", () -> new VesselChunkIoPool(0));
        checkThrows(IllegalArgumentException.class, "workerCount=-2", () -> new VesselChunkIoPool(-2));
        checkThrows(IllegalArgumentException.class, "workerCount=65", () -> new VesselChunkIoPool(65));
        checkThrows(IllegalArgumentException.class, "empty thread prefix", () -> new VesselChunkIoPool(1, ""));
        checkThrows(NullPointerException.class, "null thread prefix", () -> new VesselChunkIoPool(1, null));
    }

    private static void testPriorityOrderingAndDynamicFocus() throws Exception {
        String prefix = "vessel-test-prio-";
        VesselChunkIoPool pool = new VesselChunkIoPool(1, prefix);
        try {
            pool.setFocusChunk(0, 0, 0);
            CountDownLatch gateStarted = new CountDownLatch(1);
            CountDownLatch gateRelease = new CountDownLatch(1);
            List<String> order = Collections.synchronizedList(new ArrayList<String>());

            CompletableFuture<byte[]> gate = pool.submit(0, 999, 999, VesselChunkIoPool.PRIORITY_IMMEDIATE, () -> {
                gateStarted.countDown();
                gateRelease.await(5L, TimeUnit.SECONDS);
                return bytes("gate");
            });
            check(gateStarted.await(5L, TimeUnit.SECONDS), "gate task started on single worker");

            CompletableFuture<byte[]> far = pool.submit(0, 32, 32, VesselChunkIoPool.PRIORITY_NORMAL, record(order, "far"));
            CompletableFuture<byte[]> otherDim = pool.submit(1, 0, 0, VesselChunkIoPool.PRIORITY_NORMAL, record(order, "otherDim"));
            CompletableFuture<byte[]> mid = pool.submit(0, 8, 8, VesselChunkIoPool.PRIORITY_NORMAL, record(order, "mid"));
            CompletableFuture<byte[]> near = pool.submit(0, 0, 0, VesselChunkIoPool.PRIORITY_NORMAL, record(order, "near"));
            CompletableFuture<byte[]> urgent = pool.submit(0, 50, 50, VesselChunkIoPool.PRIORITY_IMMEDIATE, record(order, "urgent"));

            checkEq(Integer.valueOf(5), Integer.valueOf(pool.stats().queueDepth()), "5 queued tasks behind gate");
            gateRelease.countDown();
            CompletableFuture.allOf(gate, far, otherDim, mid, near, urgent).get(5L, TimeUnit.SECONDS);

            checkEq(
                Arrays.asList("urgent", "near", "mid", "far", "otherDim"),
                new ArrayList<String>(order),
                "priority tier -> focus distSq -> focus dim ordering"
            );

            // Dynamic focus reprioritization.
            order.clear();
            CountDownLatch gate2Started = new CountDownLatch(1);
            CountDownLatch gate2Release = new CountDownLatch(1);
            CompletableFuture<byte[]> gate2 = pool.submit(0, 998, 998, VesselChunkIoPool.PRIORITY_IMMEDIATE, () -> {
                gate2Started.countDown();
                gate2Release.await(5L, TimeUnit.SECONDS);
                return bytes("gate2");
            });
            check(gate2Started.await(5L, TimeUnit.SECONDS), "gate2 started");

            CompletableFuture<byte[]> origin = pool.submit(0, 0, 0, VesselChunkIoPool.PRIORITY_NORMAL, record(order, "origin"));
            CompletableFuture<byte[]> shifted = pool.submit(0, 40, 40, VesselChunkIoPool.PRIORITY_NORMAL, record(order, "shifted"));
            pool.setFocusChunk(0, 40, 40);
            checkEq(Long.valueOf(0L), Long.valueOf(pool.squaredDistFromFocusChunk(40, 40)), "focus distSq updated");
            checkEq(Long.valueOf(3200L), Long.valueOf(pool.squaredDistFromFocusChunk(0, 0)), "origin distSq after focus shift");
            gate2Release.countDown();
            CompletableFuture.allOf(gate2, origin, shifted).get(5L, TimeUnit.SECONDS);
            checkEq(Arrays.asList("shifted", "origin"), new ArrayList<String>(order), "dynamic setFocusChunk reprioritizes queued heap");

            // FIFO tie-breaking and priority escalation on coalesce.
            order.clear();
            pool.setFocusChunk(0, 0, 0);
            CountDownLatch gate3Started = new CountDownLatch(1);
            CountDownLatch gate3Release = new CountDownLatch(1);
            CompletableFuture<byte[]> gate3 = pool.submit(0, 997, 997, VesselChunkIoPool.PRIORITY_IMMEDIATE, () -> {
                gate3Started.countDown();
                gate3Release.await(5L, TimeUnit.SECONDS);
                return bytes("gate3");
            });
            check(gate3Started.await(5L, TimeUnit.SECONDS), "gate3 started");

            CompletableFuture<byte[]> lowFar = pool.submit(0, 20, 20, VesselChunkIoPool.PRIORITY_LOW, record(order, "escalated"));
            CompletableFuture<byte[]> t1 = pool.submit(0, 1, 0, VesselChunkIoPool.PRIORITY_NORMAL, record(order, "t1"));
            CompletableFuture<byte[]> t2 = pool.submit(0, -1, 0, VesselChunkIoPool.PRIORITY_NORMAL, record(order, "t2"));
            CompletableFuture<byte[]> t3 = pool.submit(0, 0, 1, VesselChunkIoPool.PRIORITY_NORMAL, record(order, "t3"));
            CompletableFuture<byte[]> t4 = pool.submit(0, 0, -1, VesselChunkIoPool.PRIORITY_NORMAL, record(order, "t4"));
            CompletableFuture<byte[]> escalated = pool.submit(0, 20, 20, VesselChunkIoPool.PRIORITY_IMMEDIATE, record(order, "dup"));
            check(lowFar == escalated, "priority-escalating duplicate returns same CompletableFuture");
            gate3Release.countDown();
            CompletableFuture.allOf(gate3, lowFar, t1, t2, t3, t4).get(5L, TimeUnit.SECONDS);
            checkEq(Arrays.asList("escalated", "t1", "t2", "t3", "t4"), new ArrayList<String>(order), "escalation and FIFO tie-breaking");

            // Overflow-safe extreme coordinate distances.
            pool.setFocusChunk(0, Integer.MIN_VALUE, Integer.MIN_VALUE);
            long extremeDist = pool.squaredDistFromFocusChunk(Integer.MAX_VALUE, Integer.MAX_VALUE);
            check(extremeDist > 0L && extremeDist == Long.MAX_VALUE - 1L, "saturated distance at extreme 32-bit coords");
            checkEq(Long.valueOf(Long.MAX_VALUE), Long.valueOf(pool.squaredDistFromFocusChunk(1, Integer.MIN_VALUE, Integer.MIN_VALUE)), "other dim distSq is Long.MAX_VALUE");
        } finally {
            check(pool.shutdown(5_000L), "prio pool shutdown");
        }
        checkEq(Integer.valueOf(0), Integer.valueOf(countThreadsWithPrefix(prefix)), "prio pool zero leaked threads");
    }

    private static void testInFlightCoalescingAndKeyIsolation() throws Exception {
        String prefix = "vessel-test-coalesce-";
        VesselChunkIoPool pool = new VesselChunkIoPool(2, prefix);
        try {
            CountDownLatch started = new CountDownLatch(1);
            CountDownLatch release = new CountDownLatch(1);
            AtomicInteger executions = new AtomicInteger();
            byte[] payload = bytes("chunk-payload-5-neg3");

            List<CompletableFuture<byte[]>> futures = new ArrayList<CompletableFuture<byte[]>>(10);
            for (int i = 0; i < 10; i++) {
                final int idx = i;
                CompletableFuture<byte[]> f = pool.submit(0, 5, -3, () -> {
                    executions.incrementAndGet();
                    started.countDown();
                    release.await(5L, TimeUnit.SECONDS);
                    return idx == 0 ? payload : bytes("unexpected-" + idx);
                });
                futures.add(f);
            }
            check(started.await(5L, TimeUnit.SECONDS), "first coalesced task started");
            for (int i = 1; i < 10; i++) {
                check(futures.get(0) == futures.get(i), "duplicate submit " + i + " shares exact CompletableFuture");
            }
            release.countDown();
            byte[] result = futures.get(0).get(5L, TimeUnit.SECONDS);
            check(Arrays.equals(payload, result), "coalesced future returns exact payload");
            checkEq(Integer.valueOf(1), Integer.valueOf(executions.get()), "10 duplicate submits execute exactly once");

            IoStats s = pool.stats();
            checkEq(Long.valueOf(10L), Long.valueOf(s.submitted()), "submitted == 10");
            checkEq(Long.valueOf(9L), Long.valueOf(s.coalesced()), "coalesced == 9");
            checkEq(Long.valueOf(1L), Long.valueOf(s.completed()), "completed == 1");
            checkEq(Long.valueOf(payload.length), Long.valueOf(s.bytesRead()), "bytesRead == payload.length");

            // Submitting again after completion executes a second time.
            byte[] second = pool.submit(0, 5, -3, () -> {
                executions.incrementAndGet();
                return bytes("second");
            }).get(5L, TimeUnit.SECONDS);
            check(Arrays.equals(bytes("second"), second), "post-completion resubmit runs again");
            checkEq(Integer.valueOf(2), Integer.valueOf(executions.get()), "executions == 2 after resubmit");

            // Packed 64-bit key collision isolation (dim 0 and dim 65536 share low 16 bits).
            checkEq(
                Long.valueOf(VesselChunkIoPool.packChunkKey(0, 1, 2)),
                Long.valueOf(VesselChunkIoPool.packChunkKey(65_536, 1, 2)),
                "packChunkKey intentionally shares bucket for dim 0 and dim 65536"
            );
            CountDownLatch colRelease = new CountDownLatch(1);
            CompletableFuture<byte[]> fA = pool.submit(0, 1, 2, () -> {
                colRelease.await(5L, TimeUnit.SECONDS);
                return bytes("dim-0");
            });
            CompletableFuture<byte[]> fB = pool.submit(65_536, 1, 2, () -> {
                colRelease.await(5L, TimeUnit.SECONDS);
                return bytes("dim-65536");
            });
            CompletableFuture<byte[]> fC = pool.submit(131_072, 1, 2, () -> {
                colRelease.await(5L, TimeUnit.SECONDS);
                return bytes("dim-131072");
            });
            check(fA != fB && fB != fC && fA != fC, "colliding 64-bit packed keys do not alias");
            colRelease.countDown();
            check(Arrays.equals(bytes("dim-0"), fA.get(5L, TimeUnit.SECONDS)), "dim 0 payload intact");
            check(Arrays.equals(bytes("dim-65536"), fB.get(5L, TimeUnit.SECONDS)), "dim 65536 payload intact");
            check(Arrays.equals(bytes("dim-131072"), fC.get(5L, TimeUnit.SECONDS)), "dim 131072 payload intact");
        } finally {
            check(pool.shutdown(5_000L), "coalesce pool shutdown");
        }
        checkEq(Integer.valueOf(0), Integer.valueOf(countThreadsWithPrefix(prefix)), "coalesce pool zero leaked threads");
    }

    private static void testWorldUnloadAndCancelFarChunks() throws Exception {
        String prefix = "vessel-test-unload-";
        VesselChunkIoPool pool = new VesselChunkIoPool(1, prefix);
        try {
            CountDownLatch runningStarted = new CountDownLatch(1);
            CountDownLatch runningRelease = new CountDownLatch(1);

            CompletableFuture<byte[]> staleRunning = pool.submit(0, 0, 0, () -> {
                runningStarted.countDown();
                runningRelease.await(5L, TimeUnit.SECONDS);
                return bytes("stale-gen");
            });
            check(runningStarted.await(5L, TimeUnit.SECONDS), "dim 0 running task started");

            CompletableFuture<byte[]> d0q1 = pool.submit(0, 1, 0, () -> bytes("d0q1"));
            CompletableFuture<byte[]> d0q2 = pool.submit(0, 2, 0, () -> bytes("d0q2"));
            CompletableFuture<byte[]> d1q1 = pool.submit(1, 1, 0, () -> bytes("d1q1"));
            CompletableFuture<byte[]> d1q2 = pool.submit(1, 2, 0, () -> bytes("d1q2"));

            int cancelled = pool.onWorldUnload(0);
            checkEq(Integer.valueOf(3), Integer.valueOf(cancelled), "onWorldUnload(0) cancels 1 running + 2 queued");
            check(staleRunning.isCancelled(), "stale running dim 0 future cancelled");
            check(d0q1.isCancelled(), "queued dim 0 task 1 cancelled");
            check(d0q2.isCancelled(), "queued dim 0 task 2 cancelled");
            check(!d1q1.isCancelled() && !d1q2.isCancelled(), "dim 1 tasks untouched by onWorldUnload(0)");
            checkEq(Long.valueOf(1L), Long.valueOf(pool.currentDimensionGeneration(0)), "dim 0 generation incremented");
            checkEq(Long.valueOf(0L), Long.valueOf(pool.currentDimensionGeneration(1)), "dim 1 generation unchanged");

            // Immediate reload of same coordinate in dim 0 must not alias detached running task.
            CompletableFuture<byte[]> fresh = pool.submit(0, 0, 0, () -> bytes("new-gen"));
            check(fresh != staleRunning && !fresh.isCancelled(), "fresh reload gets new non-cancelled future");

            runningRelease.countDown();
            check(Arrays.equals(bytes("d1q1"), d1q1.get(5L, TimeUnit.SECONDS)), "dim 1 task 1 completed");
            check(Arrays.equals(bytes("d1q2"), d1q2.get(5L, TimeUnit.SECONDS)), "dim 1 task 2 completed");
            check(Arrays.equals(bytes("new-gen"), fresh.get(5L, TimeUnit.SECONDS)), "fresh dim 0 reload returned new-gen data");
            check(staleRunning.isCancelled(), "stale running future stays cancelled");

            // cancelFarChunks + single cancel.
            CountDownLatch gateStarted = new CountDownLatch(1);
            CountDownLatch gateRelease = new CountDownLatch(1);
            pool.setFocusChunk(1, 0, 0);
            CompletableFuture<byte[]> gate = pool.submit(1, 0, 0, VesselChunkIoPool.PRIORITY_IMMEDIATE, () -> {
                gateStarted.countDown();
                gateRelease.await(5L, TimeUnit.SECONDS);
                return bytes("gate");
            });
            check(gateStarted.await(5L, TimeUnit.SECONDS), "far-cancel gate started");

            CompletableFuture<byte[]> keepBoundary = pool.submit(1, 3, 4, () -> bytes("keep-25"));
            CompletableFuture<byte[]> cancelManual = pool.submit(1, 1, 1, () -> bytes("manual"));
            CompletableFuture<byte[]> drop32 = pool.submit(1, 4, 4, () -> bytes("drop-32"));
            CompletableFuture<byte[]> drop36 = pool.submit(1, -6, 0, () -> bytes("drop-36"));
            CompletableFuture<byte[]> otherDimFar = pool.submit(0, 100, 100, () -> bytes("other-dim-far"));

            check(pool.cancel(1, 1, 1), "single cancel removes queued task");
            check(!pool.cancel(1, 0, 0), "single cancel returns false for running task");
            check(!pool.cancel(1, 99, 99), "single cancel returns false for absent task");
            check(cancelManual.isCancelled(), "manually cancelled future marked cancelled");

            int farCancelled = pool.cancelFarChunks(1, 25);
            checkEq(Integer.valueOf(2), Integer.valueOf(farCancelled), "cancelFarChunks(1, 25) cancels distSq 32 and 36");
            check(drop32.isCancelled() && drop36.isCancelled(), "far dim 1 tasks cancelled");
            check(!keepBoundary.isCancelled() && !otherDimFar.isCancelled(), "boundary and other-dim tasks kept");

            checkThrows(IllegalArgumentException.class, "negative maxRadiusSq", () -> pool.cancelFarChunks(1, -1));

            gateRelease.countDown();
            check(Arrays.equals(bytes("keep-25"), keepBoundary.get(5L, TimeUnit.SECONDS)), "boundary task completed");
            check(Arrays.equals(bytes("other-dim-far"), otherDimFar.get(5L, TimeUnit.SECONDS)), "other-dim far task completed");
            gate.get(5L, TimeUnit.SECONDS);

            IoStats stats = pool.stats();
            checkEq(
                Long.valueOf(stats.submitted()),
                Long.valueOf(stats.coalesced() + stats.completed() + stats.cancelled() + stats.failed()),
                "unload pool accounting invariant"
            );
        } finally {
            check(pool.shutdown(5_000L), "unload pool shutdown");
        }
        checkEq(Integer.valueOf(0), Integer.valueOf(countThreadsWithPrefix(prefix)), "unload pool zero leaked threads");
    }

    private static void testFailureIsolationAndShutdown() throws Exception {
        String prefix = "vessel-test-fail-";
        VesselChunkIoPool pool = new VesselChunkIoPool(2, prefix);
        check(countThreadsWithPrefix(prefix) > 0, "worker threads spawned while pool is live");
        try {
            CompletableFuture<byte[]> failing = pool.submit(0, 1, 1, () -> {
                throw new IOException("corrupt sector");
            });
            try {
                failing.get(5L, TimeUnit.SECONDS);
                check(false, "failing future should throw ExecutionException");
            } catch (ExecutionException ex) {
                check(ex.getCause() instanceof IOException, "failure cause preserved as IOException");
            }

            CompletableFuture<byte[]> missing = pool.submit(0, 2, 2, () -> null);
            check(missing.get(5L, TimeUnit.SECONDS) == null, "null payload completes normally");

            // Exercise codecs on worker threads so shutdown proves native handle release.
            byte[] raw = new byte[4096];
            Arrays.fill(raw, (byte) 0x5A);
            byte[] compressed = VesselChunkIoPool.compressChunkZlib(raw);
            byte[] roundTrip = pool.submitReadAndDecompress(
                0, 3, 3, VesselChunkIoPool.PRIORITY_NORMAL, Compression.ZLIB, () -> compressed
            ).get(5L, TimeUnit.SECONDS);
            check(Arrays.equals(raw, roundTrip), "submitReadAndDecompress zlib round-trip");

            byte[] gzCompressed = gzipCompress(raw);
            byte[] gzRoundTrip = pool.submitReadAndDecompress(
                0, 4, 4, VesselChunkIoPool.PRIORITY_NORMAL, Compression.GZIP, () -> gzCompressed
            ).get(5L, TimeUnit.SECONDS);
            check(Arrays.equals(raw, gzRoundTrip), "submitReadAndDecompress gzip round-trip");

            IoStats s = pool.stats();
            checkEq(Long.valueOf(1L), Long.valueOf(s.failed()), "failed == 1");
            checkEq(Long.valueOf(3L), Long.valueOf(s.completed()), "completed == 3");
            checkEq(Long.valueOf((long) compressed.length + gzCompressed.length), Long.valueOf(s.bytesRead()), "bytesRead tracks compressed size");
            checkEq(Long.valueOf(raw.length * 2L), Long.valueOf(s.bytesDecompressed()), "bytesDecompressed tracks uncompressed size");

            checkThrows(IllegalArgumentException.class, "negative shutdown timeout", () -> pool.shutdown(-1L));
            check(pool.shutdown(5_000L), "first shutdown returns true");
            check(pool.shutdown(5_000L), "second shutdown is idempotent");
            check(pool.isShutdown() && pool.isTerminated(), "pool reports shutdown and terminated");

            long submittedBefore = pool.stats().submitted();
            CompletableFuture<byte[]> rejected = pool.submit(0, 9, 9, () -> bytes("late"));
            try {
                rejected.get(5L, TimeUnit.SECONDS);
                check(false, "submit after shutdown must fail");
            } catch (ExecutionException ex) {
                check(ex.getCause() instanceof RejectedExecutionException, "post-shutdown submit fails with RejectedExecutionException");
            }
            checkEq(Long.valueOf(submittedBefore), Long.valueOf(pool.stats().submitted()), "rejected submit does not increment submitted");
        } finally {
            pool.close();
        }
        checkEq(Integer.valueOf(0), Integer.valueOf(pool.activeNativeCodecHandles()), "zero native zlib handles on terminated pool");
        checkEq(Integer.valueOf(0), Integer.valueOf(countThreadsWithPrefix(prefix)), "zero leaked threads after shutdown");
    }

    private static void testConcurrent8ThreadStress() throws Exception {
        String prefix = "vessel-test-stress-";
        final VesselChunkIoPool pool = new VesselChunkIoPool(4, prefix);
        final int threadCount = 8;
        final int iterations = 300;
        final CountDownLatch start = new CountDownLatch(1);
        final AtomicReference<Throwable> unexpected = new AtomicReference<Throwable>();
        final List<CompletableFuture<byte[]>> allFutures = Collections.synchronizedList(new ArrayList<CompletableFuture<byte[]>>());
        Thread[] threads = new Thread[threadCount];

        for (int t = 0; t < threadCount; t++) {
            final int tid = t;
            threads[t] = new Thread(() -> {
                Random rng = new Random(0xC0FFEE1234L + tid * 997L);
                try {
                    start.await(5L, TimeUnit.SECONDS);
                    for (int i = 0; i < iterations; i++) {
                        int dim = rng.nextInt(3) - 1;
                        int cx = rng.nextInt(17) - 8;
                        int cz = rng.nextInt(17) - 8;
                        int prio = rng.nextInt(4);
                        int op = rng.nextInt(20);
                        if (op == 0) {
                            pool.setFocusChunk(dim, cx, cz);
                        } else if (op == 1) {
                            pool.cancelFarChunks(dim, rng.nextInt(40));
                        } else if (op == 2) {
                            pool.cancel(dim, cx, cz);
                        } else if (op == 3 && (i % 15 == 0)) {
                            pool.onWorldUnload(dim);
                        } else if (op == 4) {
                            allFutures.add(pool.submit(dim, cx, cz, prio, () -> {
                                throw new IOException("expected-stress-io");
                            }));
                        } else {
                            final byte[] data = ("d=" + dim + ",c=" + cx + "," + cz + ",i=" + i).getBytes(StandardCharsets.UTF_8);
                            final boolean doCodec = (op == 5);
                            allFutures.add(pool.submit(dim, cx, cz, prio, () -> {
                                if (doCodec) {
                                    byte[] z = VesselChunkIoPool.compressChunkZlib(data);
                                    return VesselChunkIoPool.decompressChunkZlib(z);
                                }
                                return data;
                            }));
                        }
                        if ((i & 31) == 0) {
                            IoStats snap = pool.stats();
                            if (snap.queueDepth() < 0) {
                                throw new IllegalStateException("negative queueDepth");
                            }
                        }
                    }
                } catch (Exception ex) {
                    unexpected.compareAndSet(null, ex);
                } catch (Error err) {
                    unexpected.compareAndSet(null, err);
                }
            }, "stress-driver-" + tid);
            threads[t].start();
        }

        start.countDown();
        for (int i = 0; i < threadCount; i++) {
            threads[i].join(15_000L);
            check(!threads[i].isAlive(), "stress driver " + i + " joined");
        }
        check(unexpected.get() == null, "zero unexpected exceptions in 8-thread stress: " + unexpected.get());

        // Drain all completed futures or expected cancellations/IOExceptions, then shut down.
        for (int i = 0; i < allFutures.size(); i++) {
            CompletableFuture<byte[]> f = allFutures.get(i);
            try {
                f.get(10L, TimeUnit.SECONDS);
            } catch (CancellationException ignored) {
                // Expected under concurrent cancel/onWorldUnload.
            } catch (ExecutionException ex) {
                if (!(ex.getCause() instanceof IOException)) {
                    unexpected.compareAndSet(null, ex.getCause());
                }
            }
        }
        check(unexpected.get() == null, "all stress futures ended cleanly: " + unexpected.get());
        check(pool.shutdown(10_000L), "stress pool shutdown returned true");

        IoStats finalStats = pool.stats();
        checkEq(Integer.valueOf(0), Integer.valueOf(finalStats.queueDepth()), "stress final queueDepth == 0");
        checkEq(Integer.valueOf(0), Integer.valueOf(pool.inFlightCount()), "stress final inFlightCount == 0");
        checkEq(
            Long.valueOf(finalStats.submitted()),
            Long.valueOf(finalStats.coalesced() + finalStats.completed() + finalStats.cancelled() + finalStats.failed()),
            "stress exact IoStats accounting invariant"
        );
        checkEq(Integer.valueOf(0), Integer.valueOf(pool.activeNativeCodecHandles()), "stress zero leaked native zlib handles");
        checkEq(Integer.valueOf(0), Integer.valueOf(countThreadsWithPrefix(prefix)), "stress zero leaked worker threads");
    }

    private static void testZlibGzipCodecsAndZipBombProtection() throws Exception {
        Random rng = new Random(42L);
        int[] sizes = new int[] { 0, 1, 128, 16_383, 16_384, 16_385, 131_072 };
        for (int size : sizes) {
            byte[] payload = new byte[size];
            for (int i = 0; i < size; i++) {
                payload[i] = (i % 7 == 0) ? (byte) rng.nextInt(256) : (byte) (i & 0x3F);
            }
            byte[] z = VesselChunkIoPool.compressChunkZlib(payload);
            byte[] zOut = VesselChunkIoPool.decompressChunkZlib(z);
            check(Arrays.equals(payload, zOut), "zlib round-trip size=" + size);

            byte[] gz = gzipCompress(payload);
            byte[] gzOut = VesselChunkIoPool.decompressChunkGzip(gz);
            check(Arrays.equals(payload, gzOut), "gzip round-trip size=" + size);
        }

        // Compression levels and sliced overloads.
        byte[] sample = bytes("Marrow Vessel standalone chunk codec verification payload 1234567890!");
        byte[] padded = new byte[sample.length + 10];
        System.arraycopy(sample, 0, padded, 4, sample.length);
        for (int level : new int[] { Deflater.NO_COMPRESSION, Deflater.BEST_SPEED, Deflater.BEST_COMPRESSION }) {
            byte[] z = VesselChunkIoPool.compressChunkZlib(padded, 4, sample.length, level);
            byte[] zPadded = new byte[z.length + 6];
            System.arraycopy(z, 0, zPadded, 3, z.length);
            byte[] out = VesselChunkIoPool.decompressChunkZlib(zPadded, 3, z.length, 4096);
            check(Arrays.equals(sample, out), "zlib sliced round-trip level=" + level);
        }

        // RFC 1952 gzip with FEXTRA + FNAME + FCOMMENT + FHCRC.
        byte[] customGz = buildGzipWithAllHeaders(sample);
        check(Arrays.equals(sample, VesselChunkIoPool.decompressChunkGzip(customGz)), "gzip optional headers (FEXTRA/FNAME/FCOMMENT/FHCRC)");

        // Concatenated two-member gzip stream.
        byte[] partA = bytes("member-one-");
        byte[] partB = bytes("member-two");
        byte[] gzA = gzipCompress(partA);
        byte[] gzB = gzipCompress(partB);
        byte[] concat = new byte[gzA.length + gzB.length];
        System.arraycopy(gzA, 0, concat, 0, gzA.length);
        System.arraycopy(gzB, 0, concat, gzA.length, gzB.length);
        check(Arrays.equals(bytes("member-one-member-two"), VesselChunkIoPool.decompressChunkGzip(concat)), "concatenated gzip members");

        // Exact 4 MiB boundary passes; 4 MiB + 1 byte zip bomb is rejected.
        int cap = VesselChunkIoPool.DEFAULT_MAX_OUTPUT_BYTES;
        byte[] exact4M = new byte[cap];
        byte[] zExact = VesselChunkIoPool.compressChunkZlib(exact4M, 0, exact4M.length, Deflater.BEST_SPEED);
        byte[] gzExact = gzipCompress(exact4M);
        checkEq(Integer.valueOf(cap), Integer.valueOf(VesselChunkIoPool.decompressChunkZlib(zExact).length), "zlib 4 MiB exact passes");
        checkEq(Integer.valueOf(cap), Integer.valueOf(VesselChunkIoPool.decompressChunkGzip(gzExact).length), "gzip 4 MiB exact passes");

        byte[] bomb = new byte[cap + 1];
        byte[] zBomb = VesselChunkIoPool.compressChunkZlib(bomb, 0, bomb.length, Deflater.BEST_SPEED);
        byte[] gzBomb = gzipCompress(bomb);
        checkThrows(DataFormatException.class, "zlib 4 MiB + 1 bomb", () -> VesselChunkIoPool.decompressChunkZlib(zBomb));
        checkThrows(DataFormatException.class, "gzip 4 MiB + 1 bomb", () -> VesselChunkIoPool.decompressChunkGzip(gzBomb));

        // Custom small cap.
        byte[] z1025 = VesselChunkIoPool.compressChunkZlib(new byte[1025]);
        byte[] gz1025 = gzipCompress(new byte[1025]);
        checkThrows(DataFormatException.class, "zlib custom 1024 cap", () -> VesselChunkIoPool.decompressChunkZlib(z1025, 0, z1025.length, 1024));
        checkThrows(DataFormatException.class, "gzip custom 1024 cap", () -> VesselChunkIoPool.decompressChunkGzip(gz1025, 0, gz1025.length, 1024));

        // Malformed streams.
        byte[] validZ = VesselChunkIoPool.compressChunkZlib(sample);
        byte[] validGz = gzipCompress(sample);
        checkThrows(DataFormatException.class, "empty zlib", () -> VesselChunkIoPool.decompressChunkZlib(new byte[0]));
        checkThrows(DataFormatException.class, "empty gzip", () -> VesselChunkIoPool.decompressChunkGzip(new byte[0]));
        checkThrows(DataFormatException.class, "truncated zlib", () -> VesselChunkIoPool.decompressChunkZlib(Arrays.copyOf(validZ, validZ.length - 2)));
        checkThrows(DataFormatException.class, "truncated gzip header", () -> VesselChunkIoPool.decompressChunkGzip(new byte[] { 0x1F, (byte) 0x8B, 8 }));
        byte[] badMagic = Arrays.copyOf(validGz, validGz.length);
        badMagic[0] = 0x00;
        checkThrows(DataFormatException.class, "bad gzip magic", () -> VesselChunkIoPool.decompressChunkGzip(badMagic));
        byte[] badCrc = Arrays.copyOf(validGz, validGz.length);
        badCrc[badCrc.length - 8] ^= 0x01;
        checkThrows(DataFormatException.class, "corrupt gzip CRC32", () -> VesselChunkIoPool.decompressChunkGzip(badCrc));
        byte[] badSize = Arrays.copyOf(validGz, validGz.length);
        badSize[badSize.length - 1] ^= 0x01;
        checkThrows(DataFormatException.class, "corrupt gzip ISIZE", () -> VesselChunkIoPool.decompressChunkGzip(badSize));
        byte[] badHcrc = Arrays.copyOf(customGz, customGz.length);
        badHcrc[10] ^= 0x01;
        checkThrows(DataFormatException.class, "corrupt gzip header CRC16", () -> VesselChunkIoPool.decompressChunkGzip(badHcrc));
        checkThrows(DataFormatException.class, "preset dictionary zlib", () -> VesselChunkIoPool.decompressChunkZlib(new byte[] { 0x78, (byte) 0xBB, 0x00, 0x00, 0x00, 0x01 }));
        checkThrows(IndexOutOfBoundsException.class, "invalid slice offset", () -> VesselChunkIoPool.decompressChunkZlib(validZ, 100, 1, 1024));
        checkThrows(IllegalArgumentException.class, "invalid zlib level", () -> VesselChunkIoPool.compressChunkZlib(sample, 0, sample.length, 42));

        // Thread-local inflater remains usable immediately after bomb/error rejections.
        check(Arrays.equals(sample, VesselChunkIoPool.decompressChunkZlib(validZ)), "zlib inflater reusable after rejection");
        check(Arrays.equals(sample, VesselChunkIoPool.decompressChunkGzip(validGz)), "gzip inflater reusable after rejection");
        check(VesselChunkIoPool.totalActiveNativeCodecHandles() >= 3, "thread-local zlib/raw/deflater handles active before release");
        VesselChunkIoPool.releaseCurrentThreadCodec();
        checkEq(Integer.valueOf(0), Integer.valueOf(VesselChunkIoPool.totalActiveNativeCodecHandles()), "releaseCurrentThreadCodec closes all handles");
    }

    private static void testDynamicFramePacerTransitions() {
        VesselDynamicFramePacer pacer = new VesselDynamicFramePacer();
        checkEq(Long.valueOf(0L), Long.valueOf(pacer.computeTargetSleepNs(0L)), "focused uncapped default returns 0");

        pacer.setFocused(false);
        long unfocusedTarget = 1_000_000_000L / 15L;
        checkEq(Long.valueOf(unfocusedTarget), Long.valueOf(pacer.computeTargetSleepNs(0L)), "unfocused 15 FPS target");
        checkEq(Long.valueOf(unfocusedTarget - 20_000_000L), Long.valueOf(pacer.computeTargetSleepNs(20_000_000L)), "unfocused subtracts elapsed frame time");
        checkEq(Long.valueOf(0L), Long.valueOf(pacer.computeTargetSleepNs(100_000_000L)), "over-budget frame returns 0");

        // Hover while unfocused wakes immediately.
        pacer.setHovered(true);
        checkEq(Long.valueOf(0L), Long.valueOf(pacer.computeTargetSleepNs(0L)), "hover while unfocused wakes to 0");
        pacer.setHovered(false);
        checkEq(Long.valueOf(unfocusedTarget), Long.valueOf(pacer.computeTargetSleepNs(0L)), "unhover returns to unfocused cap");

        // World loading while unfocused stays uncapped.
        pacer.setWorldLoading(true);
        checkEq(Long.valueOf(0L), Long.valueOf(pacer.computeTargetSleepNs(0L)), "world loading stays uncapped");
        pacer.setWorldLoading(false);

        // Minimized 1 FPS overrides focus and hover.
        pacer.setFocused(true);
        pacer.setHovered(true);
        pacer.setMinimized(true);
        checkEq(Long.valueOf(1_000_000_000L), Long.valueOf(pacer.computeTargetSleepNs(0L)), "minimized 1 FPS target");
        pacer.setMinimized(false);
        pacer.setHovered(false);

        // Idle pacing after threshold.
        pacer.setIdleThresholdSeconds(60.0d);
        pacer.setFocused(true);
        pacer.setSecondsSinceInput(59.5d);
        checkEq(Long.valueOf(0L), Long.valueOf(pacer.computeTargetSleepNs(0L)), "below idle threshold stays uncapped");
        pacer.setSecondsSinceInput(60.0d);
        long idleTarget = 1_000_000_000L / 30L;
        checkEq(Long.valueOf(idleTarget), Long.valueOf(pacer.computeTargetSleepNs(0L)), "at idle threshold caps to 30 FPS");
        pacer.onInput();
        checkEq(Long.valueOf(0L), Long.valueOf(pacer.computeTargetSleepNs(0L)), "onInput wakes immediately");

        // Instant wake on refocus even when focusedFps is capped.
        pacer.setFocusedFps(30);
        pacer.setFocused(false);
        checkEq(Long.valueOf(unfocusedTarget), Long.valueOf(pacer.computeTargetSleepNs(0L)), "unfocused before refocus");
        pacer.setFocused(true);
        checkEq(Long.valueOf(0L), Long.valueOf(pacer.computeTargetSleepNs(0L)), "first frame after refocus is 0 ns instant wake");
        checkEq(Long.valueOf(idleTarget), Long.valueOf(pacer.computeTargetSleepNs(0L)), "subsequent frame honors focusedFps=30");
        pacer.setFocusedFps(0);

        // Battery capping.
        pacer.setOnBattery(true);
        pacer.setBatteryFps(60);
        checkEq(Long.valueOf(1_000_000_000L / 60L), Long.valueOf(pacer.computeTargetSleepNs(0L)), "battery cap applies while focused");
        pacer.setFocused(false);
        checkEq(Long.valueOf(unfocusedTarget), Long.valueOf(pacer.computeTargetSleepNs(0L)), "battery cap yields to lower unfocused cap");

        // Benchmark mode strictly returns 0 across every throttled state.
        pacer.setBenchmarkMode(true);
        pacer.setFocusedFps(10);
        pacer.setMinimized(true);
        pacer.setFocused(false);
        pacer.setSecondsSinceInput(999.0d);
        checkEq(Long.valueOf(0L), Long.valueOf(pacer.computeTargetSleepNs(0L)), "benchmarkMode returns 0 while minimized");
        pacer.setMinimized(false);
        checkEq(Long.valueOf(0L), Long.valueOf(pacer.computeTargetSleepNs(0L)), "benchmarkMode returns 0 while unfocused");
        pacer.setFocused(true);
        checkEq(Long.valueOf(0L), Long.valueOf(pacer.computeTargetSleepNs(0L)), "benchmarkMode returns 0 while focused+idle+battery+capped");

        PacerStats stats = pacer.stats();
        checkEq(Long.valueOf(19L), Long.valueOf(stats.framesEvaluated()), "framesEvaluated == 19");
        checkEq(Long.valueOf(9L), Long.valueOf(stats.framesThrottled()), "framesThrottled == 9");

        // Validation.
        checkThrows(IllegalArgumentException.class, "negative focusedFps", () -> pacer.setFocusedFps(-1));
        checkThrows(IllegalArgumentException.class, "negative unfocusedFps", () -> pacer.setUnfocusedFps(-1));
        checkThrows(IllegalArgumentException.class, "negative minimizedFps", () -> pacer.setMinimizedFps(-1));
        checkThrows(IllegalArgumentException.class, "negative idleFps", () -> pacer.setIdleFps(-1));
        checkThrows(IllegalArgumentException.class, "negative batteryFps", () -> pacer.setBatteryFps(-1));
        checkThrows(IllegalArgumentException.class, "negative idleThreshold", () -> pacer.setIdleThresholdSeconds(-1.0d));
        checkThrows(IllegalArgumentException.class, "NaN idleThreshold", () -> pacer.setIdleThresholdSeconds(Double.NaN));
    }

    private static void testDynamicFramePacerInstantWakePark() throws Exception {
        final VesselDynamicFramePacer pacer = new VesselDynamicFramePacer();
        pacer.setMinimized(true);
        final CountDownLatch entering = new CountDownLatch(1);
        final AtomicReference<Long> waitedRef = new AtomicReference<Long>();
        Thread sleeper = new Thread(() -> {
            entering.countDown();
            long waited = pacer.parkSmoothlyNanos(2_000_000_000L);
            waitedRef.set(Long.valueOf(waited));
        }, "vessel-pacer-wake-test");
        sleeper.start();
        check(entering.await(5L, TimeUnit.SECONDS), "sleeper thread started");
        Thread.sleep(25L);
        pacer.onInput();
        sleeper.join(5_000L);
        check(!sleeper.isAlive(), "sleeper thread exited after wake");
        Long waited = waitedRef.get();
        check(waited != null && waited.longValue() < 500_000_000L, "parkSmoothlyNanos woke quickly on input: " + waited);
    }

    private static void testRenderFactorCacheInvalidationAndParity() {
        VesselDynamicFramePacer pacer = new VesselDynamicFramePacer();
        RenderFactorCache cache = pacer.renderFactorCache();

        // Initial calls all recompute.
        check(cache.shouldRecomputeLightmap(0, 6000L, 0.0f, 0.0f, 0.5f, 0.0f, 0.0f, 0), "lightmap initial recompute");
        check(cache.shouldRecomputeSkyColor(0, 6000L, 0.0f, 0.0f, 0, 1, 4, -2, 0x1234L, 64.0d), "sky initial recompute");
        check(cache.shouldRecomputeFogColor(0, 6000L, 0.0f, 0.0f, 0.0f, 0.0f, 0, 1, 4, -2, 0x1234L, 64.0d), "fog initial recompute");
        check(cache.shouldRecomputeCloudColor(0, 6000L, 0.0f, 0.0f, 0), "cloud initial recompute");
        check(cache.shouldRecomputeSunAngle(0, 6000L, 0.25f), "sunAngle initial recompute");
        check(cache.shouldRecomputeDebugText(0, 6000L, 1, 4, -2, 0x1234L, 64.0d), "debugText initial recompute");

        // Store cached values.
        cache.setCachedLightmapTexId(77);
        cache.setCachedSkyColor(0xFF78A7FF);
        cache.setCachedFogColor(0xFFC0D8FF);
        cache.setCachedCloudColor(0xFFFFFFFF);
        cache.setCachedSunAngle(1.23f);
        cache.setCachedDebugText("FPS: 240");
        checkEq(Integer.valueOf(77), Integer.valueOf(cache.cachedLightmapTexId()), "cached lightmap tex id");
        checkEq(Integer.valueOf(0xFF78A7FF), Integer.valueOf(cache.cachedSkyColor()), "cached sky color");
        checkEq(Integer.valueOf(0xFFC0D8FF), Integer.valueOf(cache.cachedFogColor()), "cached fog color");
        checkEq(Integer.valueOf(0xFFFFFFFF), Integer.valueOf(cache.cachedCloudColor()), "cached cloud color");
        check(cache.cachedSunAngle() == 1.23f, "cached sun angle");
        checkEq("FPS: 240", cache.cachedDebugText(), "cached debug text");

        // Steady-state calls skip (including -0.0 normalized to +0.0).
        check(!cache.shouldRecomputeLightmap(0, 6000L, -0.0f, -0.0f, 0.5f, -0.0f, -0.0f, 0), "lightmap skips steady state");
        check(!cache.shouldRecomputeSkyColor(0, 6000L, -0.0f, -0.0f, 0, 1, 4, -2, 0x1234L, 64.0d), "sky skips steady state");
        check(!cache.shouldRecomputeFogColor(0, 6000L, 0.0f, 0.0f, 0.0f, 0.0f, 0, 1, 4, -2, 0x1234L, 64.0d), "fog skips steady state");
        check(!cache.shouldRecomputeCloudColor(0, 6000L, 0.0f, 0.0f, 0), "cloud skips steady state");
        check(!cache.shouldRecomputeSunAngle(0, 6000L, 0.25f), "sunAngle skips steady state");
        check(!cache.shouldRecomputeDebugText(0, 6000L, 1, 4, -2, 0x1234L, 64.0d), "debugText skips steady state");

        // Single-field perturbations trigger recompute.
        check(cache.shouldRecomputeLightmap(0, 6001L, 0.0f, 0.0f, 0.5f, 0.0f, 0.0f, 0), "lightmap invalidates on time");
        check(cache.shouldRecomputeLightmap(0, 6001L, 0.001f, 0.0f, 0.5f, 0.0f, 0.0f, 0), "lightmap invalidates on rain");
        check(cache.shouldRecomputeLightmap(0, 6001L, 0.001f, 0.001f, 0.5f, 0.0f, 0.0f, 0), "lightmap invalidates on thunder");
        check(cache.shouldRecomputeLightmap(0, 6001L, 0.001f, 0.001f, 0.6f, 0.0f, 0.0f, 0), "lightmap invalidates on gamma");
        check(cache.shouldRecomputeLightmap(0, 6001L, 0.001f, 0.001f, 0.6f, 0.1f, 0.0f, 0), "lightmap invalidates on nightVision");
        check(cache.shouldRecomputeLightmap(0, 6001L, 0.001f, 0.001f, 0.6f, 0.1f, 0.1f, 0), "lightmap invalidates on darkness");
        check(cache.shouldRecomputeLightmap(0, 6001L, 0.001f, 0.001f, 0.6f, 0.1f, 0.1f, 2), "lightmap invalidates on skyFlash");
        cache.setCachedLightmapTexId(78);
        check(!cache.shouldRecomputeLightmap(0, 6001L, 0.001f, 0.001f, 0.6f, 0.1f, 0.1f, 2), "lightmap skips again after update");

        check(cache.shouldRecomputeSkyColor(0, 6000L, 0.0f, 0.0f, 0, 1, 4, -2, 0x9999L, 64.0d), "sky invalidates on biomeHash");
        check(cache.shouldRecomputeFogColor(0, 6000L, 0.0f, 0.0f, 0.0f, 0.0f, 0, 2, 4, -2, 0x1234L, 64.0d), "fog invalidates on chunkX");
        check(cache.shouldRecomputeFogColor(0, 6000L, 0.0f, 0.0f, 0.0f, 0.0f, 0, 2, 4, -2, 0x1234L, 64.01d), "fog invalidates on cameraY");
        check(cache.shouldRecomputeCloudColor(0, 6000L, 0.2f, 0.0f, 0), "cloud invalidates on rain");
        check(cache.shouldRecomputeSunAngle(0, 6000L, 0.5f), "sunAngle invalidates on partialTick");
        check(cache.shouldRecomputeDebugText(0, 6000L, 1, 4, -2, 0x1234L, 64.0d, 123L), "debugText invalidates on extraStateHash");

        // NaN fails safe and never poisons cache.
        check(cache.shouldRecomputeLightmap(0, 6001L, Float.NaN, 0.0f, 0.5f, 0.0f, 0.0f, 0), "NaN triggers lightmap recompute");
        check(cache.shouldRecomputeLightmap(0, 6001L, Float.NaN, 0.0f, 0.5f, 0.0f, 0.0f, 0), "repeated NaN still recomputes");
        check(cache.shouldRecomputeLightmap(0, 6001L, 0.0f, 0.0f, 0.5f, 0.0f, 0.0f, 0), "valid call after NaN recomputes");
        cache.setCachedLightmapTexId(79);
        check(!cache.shouldRecomputeLightmap(0, 6001L, 0.0f, 0.0f, 0.5f, 0.0f, 0.0f, 0), "subsequent valid call skips");

        // Dimension switch invalidates all factors.
        long epochBefore = cache.invalidationEpoch();
        check(cache.shouldRecomputeSkyColor(-1, 6000L, 0.0f, 0.0f, 0, 1, 4, -2, 0x9999L, 64.0d), "sky recomputes on dimension switch");
        checkEq(Long.valueOf(epochBefore + 1L), Long.valueOf(cache.invalidationEpoch()), "dimension switch bumps epoch");
        check(cache.cachedDebugText() == null, "dimension switch clears cached debug text");
        check(cache.shouldRecomputeLightmap(-1, 6001L, 0.0f, 0.0f, 0.5f, 0.0f, 0.0f, 0), "lightmap invalidated by dim switch");

        // Resource reload and shaderpack change invalidate all factors.
        cache.onResourceReload();
        check(cache.shouldRecomputeLightmap(-1, 6001L, 0.0f, 0.0f, 0.5f, 0.0f, 0.0f, 0), "resource reload invalidates lightmap");
        cache.setCachedLightmapTexId(80);
        check(!cache.shouldRecomputeLightmap(-1, 6001L, 0.0f, 0.0f, 0.5f, 0.0f, 0.0f, 0), "lightmap clean after reload");
        cache.onShaderPackChange();
        check(cache.shouldRecomputeLightmap(-1, 6001L, 0.0f, 0.0f, 0.5f, 0.0f, 0.0f, 0), "shaderpack change invalidates lightmap");
        check(cache.shouldRecomputeSkyColor(-1, 6000L, 0.0f, 0.0f, 0, 1, 4, -2, 0x9999L, 64.0d), "shaderpack change invalidates sky");
        check(cache.shouldRecomputeFogColor(-1, 6000L, 0.0f, 0.0f, 0.0f, 0.0f, 0, 2, 4, -2, 0x1234L, 64.01d), "shaderpack change invalidates fog");

        PacerStats stats = pacer.stats();
        checkEq(Long.valueOf(4L), Long.valueOf(stats.lightmapSkips()), "PacerStats lightmapSkips == 4");
        checkEq(Long.valueOf(14L), Long.valueOf(stats.lightmapRecomputes()), "PacerStats lightmapRecomputes == 14");
        checkEq(Long.valueOf(1L), Long.valueOf(stats.skySkips()), "PacerStats skySkips == 1");
        checkEq(Long.valueOf(1L), Long.valueOf(stats.fogSkips()), "PacerStats fogSkips == 1");
    }

    private static void testCoalescingCapAndOpCodecIsolation() throws Exception {
        String prefix = "vessel-test-cap-iso-";
        VesselChunkIoPool pool = new VesselChunkIoPool(2, prefix);
        try {
            byte[] plain = new byte[2048];
            for (int i = 0; i < plain.length; i++) {
                plain[i] = (byte) ((i * 31) & 0xFF);
            }
            byte[] zBytes = VesselChunkIoPool.compressChunkZlib(plain);
            byte[] gzBytes = gzipCompress(plain);

            // Hold a 4096-byte-cap zlib read; a concurrent 1024-byte-cap read must not coalesce and bypass its cap.
            CountDownLatch started = new CountDownLatch(1);
            CountDownLatch release = new CountDownLatch(1);
            CompletableFuture<byte[]> cap4096 = pool.submitReadAndDecompress(
                0, 3, 4, VesselChunkIoPool.PRIORITY_NORMAL, Compression.ZLIB, 4096,
                () -> {
                    started.countDown();
                    release.await(5L, TimeUnit.SECONDS);
                    return zBytes;
                }
            );
            check(started.await(5L, TimeUnit.SECONDS), "cap4096 task started");

            CompletableFuture<byte[]> cap4096Dup = pool.submitReadAndDecompress(
                0, 3, 4, VesselChunkIoPool.PRIORITY_NORMAL, Compression.ZLIB, 4096,
                () -> {
                    throw new AssertionError("duplicate same-cap request should coalesce");
                }
            );
            check(cap4096 == cap4096Dup, "identical op/codec/cap coalesces onto same future");

            CompletableFuture<byte[]> cap1024 = pool.submitReadAndDecompress(
                0, 3, 4, VesselChunkIoPool.PRIORITY_NORMAL, Compression.ZLIB, 1024,
                () -> {
                    release.await(5L, TimeUnit.SECONDS);
                    return zBytes;
                }
            );
            CompletableFuture<byte[]> rawRead = pool.submit(0, 3, 4, () -> {
                release.await(5L, TimeUnit.SECONDS);
                return zBytes;
            });
            CompletableFuture<byte[]> noneRead = pool.submitReadAndDecompress(
                0, 3, 4, VesselChunkIoPool.PRIORITY_NORMAL, Compression.NONE, 4096,
                () -> {
                    release.await(5L, TimeUnit.SECONDS);
                    return plain;
                }
            );
            CompletableFuture<byte[]> gzipRead = pool.submitReadAndDecompress(
                0, 3, 4, VesselChunkIoPool.PRIORITY_NORMAL, Compression.GZIP, 4096,
                () -> {
                    release.await(5L, TimeUnit.SECONDS);
                    return gzBytes;
                }
            );

            check(cap4096 != cap1024, "1024-cap does not share 4096-cap future");
            check(cap4096 != rawRead, "raw submit does not share decoded zlib future");
            check(rawRead != noneRead, "raw submit does not share Compression.NONE future");
            check(cap4096 != gzipRead, "zlib does not share gzip future");

            release.countDown();
            check(Arrays.equals(plain, cap4096.get(5L, TimeUnit.SECONDS)), "4096-cap returns 2048 decoded bytes");
            check(Arrays.equals(zBytes, rawRead.get(5L, TimeUnit.SECONDS)), "raw submit returns raw compressed bytes");
            check(Arrays.equals(plain, noneRead.get(5L, TimeUnit.SECONDS)), "Compression.NONE returns plain bytes");
            check(Arrays.equals(plain, gzipRead.get(5L, TimeUnit.SECONDS)), "gzip returns decoded bytes");
            try {
                cap1024.get(5L, TimeUnit.SECONDS);
                check(false, "1024-cap must reject 2048-byte payload");
            } catch (ExecutionException ex) {
                check(ex.getCause() instanceof DataFormatException, "1024-cap fails with DataFormatException: " + ex.getCause());
            }

            // Reverse order: holding 1024-cap first must not fail a concurrent 4096-cap caller.
            CountDownLatch revStarted = new CountDownLatch(1);
            CountDownLatch revRelease = new CountDownLatch(1);
            CompletableFuture<byte[]> smallFirst = pool.submitReadAndDecompress(
                0, 7, 8, VesselChunkIoPool.PRIORITY_NORMAL, Compression.ZLIB, 1024,
                () -> {
                    revStarted.countDown();
                    revRelease.await(5L, TimeUnit.SECONDS);
                    return zBytes;
                }
            );
            check(revStarted.await(5L, TimeUnit.SECONDS), "smallFirst started");
            CompletableFuture<byte[]> largeSecond = pool.submitReadAndDecompress(
                0, 7, 8, VesselChunkIoPool.PRIORITY_NORMAL, Compression.ZLIB, 4096,
                () -> zBytes
            );
            check(smallFirst != largeSecond, "4096-cap does not share 1024-cap future");
            revRelease.countDown();
            check(Arrays.equals(plain, largeSecond.get(5L, TimeUnit.SECONDS)), "4096-cap succeeds despite 1024-cap in flight");
            try {
                smallFirst.get(5L, TimeUnit.SECONDS);
                check(false, "smallFirst must fail with DataFormatException");
            } catch (ExecutionException ex) {
                check(ex.getCause() instanceof DataFormatException, "smallFirst DataFormatException");
            }

            // cancel(dim, cx, cz) cancels all queued tasks for that coordinate across distinct caps/ops.
            CountDownLatch gateStarted = new CountDownLatch(2);
            CountDownLatch gateRelease = new CountDownLatch(1);
            CompletableFuture<byte[]> g1 = pool.submit(9, 0, 0, VesselChunkIoPool.PRIORITY_IMMEDIATE, () -> {
                gateStarted.countDown();
                gateRelease.await(5L, TimeUnit.SECONDS);
                return bytes("g1");
            });
            CompletableFuture<byte[]> g2 = pool.submit(9, 1, 0, VesselChunkIoPool.PRIORITY_IMMEDIATE, () -> {
                gateStarted.countDown();
                gateRelease.await(5L, TimeUnit.SECONDS);
                return bytes("g2");
            });
            check(gateStarted.await(5L, TimeUnit.SECONDS), "both workers occupied for cancel check");
            CompletableFuture<byte[]> qRaw = pool.submit(9, 5, 5, () -> bytes("q-raw"));
            CompletableFuture<byte[]> qZlib = pool.submitReadAndDecompress(
                9, 5, 5, VesselChunkIoPool.PRIORITY_NORMAL, Compression.ZLIB, 1024, () -> zBytes
            );
            check(pool.cancel(9, 5, 5), "cancel(9,5,5) cancels queued tasks");
            check(qRaw.isCancelled() && qZlib.isCancelled(), "cancel removes both queued raw and decoded tasks");
            gateRelease.countDown();
            g1.get(5L, TimeUnit.SECONDS);
            g2.get(5L, TimeUnit.SECONDS);

            IoStats s = pool.stats();
            checkEq(
                Long.valueOf(s.submitted()),
                Long.valueOf(s.coalesced() + s.completed() + s.cancelled() + s.failed()),
                "cap isolation pool accounting invariant"
            );
        } finally {
            check(pool.shutdown(5_000L), "cap isolation pool shutdown");
        }
        checkEq(Integer.valueOf(0), Integer.valueOf(countThreadsWithPrefix(prefix)), "cap isolation zero leaked threads");
    }

    private static void testUnloadBetweenInFlightRemovalAndPublish() throws Exception {
        String prefix = "vessel-test-unload-race-";
        VesselChunkIoPool pool = new VesselChunkIoPool(1, prefix);
        try {
            CountDownLatch beforePublish = new CountDownLatch(1);
            CountDownLatch allowPublish = new CountDownLatch(1);
            AtomicBoolean hookArmed = new AtomicBoolean(true);
            pool.setBeforePublishHookForTest(() -> {
                if (hookArmed.compareAndSet(true, false)) {
                    beforePublish.countDown();
                    try {
                        allowPublish.await(5L, TimeUnit.SECONDS);
                    } catch (InterruptedException ex) {
                        Thread.currentThread().interrupt();
                    }
                }
            });

            CompletableFuture<byte[]> stale = pool.submit(4, 1, 2, () -> bytes("stale-payload-12345"));
            check(beforePublish.await(5L, TimeUnit.SECONDS), "worker paused after inFlight removal, before publish");
            checkEq(Integer.valueOf(0), Integer.valueOf(pool.inFlightCount()), "task already detached from inFlight");

            // Unload while worker sits between inFlight removal and future.complete.
            int cancelled = pool.onWorldUnload(4);
            checkEq(Integer.valueOf(1), Integer.valueOf(cancelled), "onWorldUnload cancels publishing task");
            check(stale.isCancelled(), "stale future is cancelled immediately by onWorldUnload");

            CompletableFuture<byte[]> fresh = pool.submit(4, 1, 2, () -> bytes("fresh"));
            check(fresh != stale && !fresh.isCancelled(), "fresh reload after unload gets distinct future");

            allowPublish.countDown();
            check(Arrays.equals(bytes("fresh"), fresh.get(5L, TimeUnit.SECONDS)), "fresh reload delivers fresh payload");
            check(stale.isCancelled(), "stale future stays cancelled after worker resumes");

            // Same race when the loader threw an exception: unload cancels instead of delivering stale failure.
            CountDownLatch errBeforePublish = new CountDownLatch(1);
            CountDownLatch errAllowPublish = new CountDownLatch(1);
            AtomicBoolean errArmed = new AtomicBoolean(true);
            pool.setBeforePublishHookForTest(() -> {
                if (errArmed.compareAndSet(true, false)) {
                    errBeforePublish.countDown();
                    try {
                        errAllowPublish.await(5L, TimeUnit.SECONDS);
                    } catch (InterruptedException ex) {
                        Thread.currentThread().interrupt();
                    }
                }
            });
            CompletableFuture<byte[]> staleErr = pool.submit(4, 9, 9, () -> {
                throw new IOException("stale-disk-error");
            });
            check(errBeforePublish.await(5L, TimeUnit.SECONDS), "failing worker paused before publish");
            checkEq(Integer.valueOf(1), Integer.valueOf(pool.onWorldUnload(4)), "onWorldUnload cancels publishing failure");
            check(staleErr.isCancelled(), "stale failing future is cancelled");
            errAllowPublish.countDown();
            pool.setBeforePublishHookForTest(null);

            IoStats s = pool.stats();
            checkEq(Long.valueOf(3L), Long.valueOf(s.submitted()), "unload race submitted == 3");
            checkEq(Long.valueOf(1L), Long.valueOf(s.completed()), "unload race completed == 1");
            checkEq(Long.valueOf(2L), Long.valueOf(s.cancelled()), "unload race cancelled == 2");
            checkEq(Long.valueOf(0L), Long.valueOf(s.failed()), "unload race failed == 0");
            checkEq(Long.valueOf(bytes("fresh").length), Long.valueOf(s.bytesRead()), "unload race bytesRead excludes stale payload");
        } finally {
            check(pool.shutdown(5_000L), "unload race pool shutdown");
        }
        checkEq(Integer.valueOf(0), Integer.valueOf(countThreadsWithPrefix(prefix)), "unload race zero leaked threads");
    }

    private static void testAtomicFocusTupleSnapshot() throws Exception {
        String prefix = "vessel-test-focus-atom-";
        VesselChunkIoPool pool = new VesselChunkIoPool(1, prefix);
        try {
            pool.setFocusChunk(0, 0, 0);
            AtomicBoolean stop = new AtomicBoolean(false);
            AtomicReference<Throwable> failure = new AtomicReference<Throwable>();
            Thread writer = new Thread(() -> {
                try {
                    for (int i = 0; !stop.get(); i++) {
                        if ((i & 1) == 0) {
                            pool.setFocusChunk(0, 0, 0);
                        } else {
                            pool.setFocusChunk(0, 1000, 1000);
                        }
                    }
                } catch (Throwable t) {
                    failure.compareAndSet(null, t);
                }
            }, "vessel-focus-writer");
            writer.setDaemon(true);
            writer.start();

            try {
                // Distance to off-diagonal (0, 1000) is always 1_000_000 for both (0,0) and (1000,1000).
                for (int i = 0; i < 50_000; i++) {
                    long dist = pool.squaredDistFromFocusChunk(0, 1000);
                    if (dist != 1_000_000L) {
                        throw new AssertionError("mixed focus tuple observed: dist=" + dist);
                    }
                }

                // Queue off-diagonal chunks behind a held worker; cancelFarChunks(0, 10) must always cancel them.
                CountDownLatch held = new CountDownLatch(1);
                CountDownLatch release = new CountDownLatch(1);
                CompletableFuture<byte[]> gate = pool.submit(1, 0, 0, VesselChunkIoPool.PRIORITY_IMMEDIATE, () -> {
                    held.countDown();
                    release.await(5L, TimeUnit.SECONDS);
                    return bytes("gate");
                });
                check(held.await(5L, TimeUnit.SECONDS), "focus atom gate held");
                for (int i = 0; i < 500; i++) {
                    CompletableFuture<byte[]> offA = pool.submit(0, 0, 1000, () -> bytes("a"));
                    CompletableFuture<byte[]> offB = pool.submit(0, 1000, 0, () -> bytes("b"));
                    int n = pool.cancelFarChunks(0, 10L);
                    if (n != 2 || !offA.isCancelled() || !offB.isCancelled()) {
                        throw new AssertionError("off-diagonal chunk survived cancelFarChunks (mixed focus): n=" + n);
                    }
                }
                release.countDown();
                gate.get(5L, TimeUnit.SECONDS);
            } finally {
                stop.set(true);
                writer.join(5_000L);
            }
            check(failure.get() == null, "focus writer zero errors: " + failure.get());
            check(true, "atomic focus tuple never observed mixed coordinates");
        } finally {
            check(pool.shutdown(5_000L), "focus atom pool shutdown");
        }
        checkEq(Integer.valueOf(0), Integer.valueOf(countThreadsWithPrefix(prefix)), "focus atom zero leaked threads");
    }

    private static void testRenderFactorCacheExactKeysAndAtomicPublish() throws Exception {
        // 1. Exact IEEE-754 bit keys with -0.0 normalized to +0.0.
        RenderFactorCache cache = new RenderFactorCache();
        check(cache.shouldRecomputeLightmap(0, 100L, 0.499999f, 0.0f, 0.5f, 0.0f, 0.0f, 0), "0.499999f initial");
        check(cache.shouldRecomputeLightmap(0, 100L, 0.500001f, 0.0f, 0.5f, 0.0f, 0.0f, 0), "0.500001f must not collide with 0.499999f");
        check(cache.shouldRecomputeLightmap(0, 100L, 0.0f, 0.0f, 0.5f, 0.0f, 0.0f, 0), "0.0f recomputes");
        check(cache.shouldRecomputeLightmap(0, 100L, 0.0f, 1e-7f, 0.5f, 0.0f, 0.0f, 0), "1e-7f must not collide with 0.0f");
        check(cache.shouldRecomputeLightmap(0, 100L, 0.0f, 0.0f, 0.5f, 0.0f, 0.0f, 0), "reset to +0.0f");
        check(!cache.shouldRecomputeLightmap(0, 100L, -0.0f, -0.0f, 0.5f, -0.0f, -0.0f, 0), "-0.0f normalizes to +0.0f");

        check(cache.shouldRecomputeSkyColor(0, 100L, 0.499999f, 0.0f, 0, 0, 4, 0, 1L, 0.0d), "sky 0.499999f initial");
        check(cache.shouldRecomputeSkyColor(0, 100L, 0.500001f, 0.0f, 0, 0, 4, 0, 1L, 0.0d), "sky 0.500001f distinct");
        check(cache.shouldRecomputeSkyColor(0, 100L, 0.500001f, 0.0f, 0, 0, 4, 0, 1L, 1e-8d), "sky cameraY 1e-8d distinct");
        check(cache.shouldRecomputeSkyColor(0, 100L, 0.500001f, 0.0f, 0, 0, 4, 0, 1L, 0.0d), "sky cameraY +0.0d");
        check(!cache.shouldRecomputeSkyColor(0, 100L, 0.500001f, 0.0f, 0, 0, 4, 0, 1L, -0.0d), "sky cameraY -0.0d normalizes to +0.0d");
        check(cache.shouldRecomputeSunAngle(0, 100L, 0.499999f), "sun 0.499999f initial");
        check(cache.shouldRecomputeSunAngle(0, 100L, 0.500001f), "sun 0.500001f distinct");

        // 2. Atomic (key, cachedLightmapTexId) publication prevents skipping onto a stale texture ID.
        RenderFactorCache atomicCache = new RenderFactorCache();
        check(atomicCache.shouldRecomputeLightmap(0, 1L, 0.0f, 0.0f, 0.5f, 0.0f, 0.0f, 0), "K1 initial");
        atomicCache.setCachedLightmapTexId(11);
        check(!atomicCache.shouldRecomputeLightmap(0, 1L, 0.0f, 0.0f, 0.5f, 0.0f, 0.0f, 0), "K1 skips after publish");
        checkEq(Integer.valueOf(11), Integer.valueOf(atomicCache.cachedLightmapTexId()), "K1 texId == 11");

        // Begin recomputing K2 without publishing texId yet.
        check(atomicCache.shouldRecomputeLightmap(0, 2L, 0.0f, 0.0f, 0.5f, 0.0f, 0.0f, 0), "K2 triggers recompute");
        check(atomicCache.shouldRecomputeLightmap(0, 2L, 0.0f, 0.0f, 0.5f, 0.0f, 0.0f, 0), "K2 must not skip before setCachedLightmapTexId");

        AtomicReference<Boolean> otherThreadRecompute = new AtomicReference<Boolean>();
        Thread reader = new Thread(() -> {
            boolean mustRecompute = atomicCache.shouldRecomputeLightmap(0, 2L, 0.0f, 0.0f, 0.5f, 0.0f, 0.0f, 0);
            otherThreadRecompute.set(Boolean.valueOf(mustRecompute));
        }, "vessel-lm-reader");
        reader.setDaemon(true);
        reader.start();
        reader.join(5_000L);
        checkEq(Boolean.TRUE, otherThreadRecompute.get(), "other thread must not skip K2 before publish");

        // Publish K2 with texId 22; now K2 skips and returns 22.
        atomicCache.setCachedLightmapTexId(22);
        check(!atomicCache.shouldRecomputeLightmap(0, 2L, 0.0f, 0.0f, 0.5f, 0.0f, 0.0f, 0), "K2 skips after publish");
        checkEq(Integer.valueOf(22), Integer.valueOf(atomicCache.cachedLightmapTexId()), "K2 texId == 22");

        // Two threads computing distinct keys must not cross-attach texIds, and invalidateAll rejects stale publishes.
        check(atomicCache.shouldRecomputeLightmap(0, 3L, 0.0f, 0.0f, 0.5f, 0.0f, 0.0f, 0), "main starts K3");
        Thread t4 = new Thread(() -> {
            atomicCache.shouldRecomputeLightmap(0, 4L, 0.0f, 0.0f, 0.5f, 0.0f, 0.0f, 0);
        }, "vessel-lm-t4");
        t4.setDaemon(true);
        t4.start();
        t4.join(5_000L);
        atomicCache.setCachedLightmapTexId(33);
        check(!atomicCache.shouldRecomputeLightmap(0, 3L, 0.0f, 0.0f, 0.5f, 0.0f, 0.0f, 0), "K3 published with 33");
        checkEq(Integer.valueOf(33), Integer.valueOf(atomicCache.cachedLightmapTexId()), "K3 texId == 33");
        check(atomicCache.shouldRecomputeLightmap(0, 4L, 0.0f, 0.0f, 0.5f, 0.0f, 0.0f, 0), "K4 was not mis-bound to 33");

        // Invalidate while K4 is pending; stale setCachedLightmapTexId(44) must not publish K4 or poison K5.
        atomicCache.invalidateAll();
        Thread t5 = new Thread(() -> {
            atomicCache.shouldRecomputeLightmap(0, 5L, 0.0f, 0.0f, 0.5f, 0.0f, 0.0f, 0);
        }, "vessel-lm-t5");
        t5.setDaemon(true);
        t5.start();
        t5.join(5_000L);
        atomicCache.setCachedLightmapTexId(44);
        check(atomicCache.shouldRecomputeLightmap(0, 4L, 0.0f, 0.0f, 0.5f, 0.0f, 0.0f, 0), "stale K4 rejected after invalidateAll");
        check(atomicCache.shouldRecomputeLightmap(0, 5L, 0.0f, 0.0f, 0.5f, 0.0f, 0.0f, 0), "stale K4 publish did not poison K5");
        atomicCache.setCachedLightmapTexId(55);
        check(!atomicCache.shouldRecomputeLightmap(0, 5L, 0.0f, 0.0f, 0.5f, 0.0f, 0.0f, 0), "K5 skips after valid publish");
        checkEq(Integer.valueOf(55), Integer.valueOf(atomicCache.cachedLightmapTexId()), "K5 texId == 55");

        // 3. Pure dirty-key mode (no setCachedLightmapTexId ever called) still skips identical keys.
        RenderFactorCache dirtyOnly = new RenderFactorCache();
        check(dirtyOnly.shouldRecomputeLightmap(0, 99L, 0.0f, 0.0f, 0.0f, 0.0f, 0.0f, 0), "dirty-only first recomputes");
        check(!dirtyOnly.shouldRecomputeLightmap(0, 99L, 0.0f, 0.0f, 0.0f, 0.0f, 0.0f, 0), "dirty-only repeat skips");
    }

    private static Callable<byte[]> record(final List<String> order, final String label) {
        return new Callable<byte[]>() {
            @Override
            public byte[] call() {
                order.add(label);
                return bytes(label);
            }
        };
    }

    private static byte[] bytes(String text) {
        return text.getBytes(StandardCharsets.UTF_8);
    }

    private static byte[] gzipCompress(byte[] payload) throws IOException {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        try (GZIPOutputStream gz = new GZIPOutputStream(out)) {
            gz.write(payload);
        }
        return out.toByteArray();
    }

    private static byte[] buildGzipWithAllHeaders(byte[] payload) {
        ByteArrayOutputStream header = new ByteArrayOutputStream();
        header.write(0x1F);
        header.write(0x8B);
        header.write(8);
        // FHCRC | FEXTRA | FNAME | FCOMMENT
        header.write(0x02 | 0x04 | 0x08 | 0x10);
        // MTIME (4), XFL (1), OS (1)
        for (int i = 0; i < 6; i++) {
            header.write(0);
        }
        // FEXTRA (3 bytes)
        header.write(3);
        header.write(0);
        header.write('M');
        header.write('R');
        header.write('W');
        // FNAME
        byte[] name = bytes("chunk.nbt");
        header.write(name, 0, name.length);
        header.write(0);
        // FCOMMENT
        byte[] comment = bytes("test");
        header.write(comment, 0, comment.length);
        header.write(0);
        byte[] hdrBytes = header.toByteArray();

        CRC32 hcrc = new CRC32();
        hcrc.update(hdrBytes);
        int hcrc16 = ((int) hcrc.getValue()) & 0xFFFF;

        byte[] rawDeflate;
        Deflater def = new Deflater(Deflater.DEFAULT_COMPRESSION, true);
        try {
            def.setInput(payload);
            def.finish();
            ByteArrayOutputStream dOut = new ByteArrayOutputStream();
            byte[] buf = new byte[1024];
            while (!def.finished()) {
                int n = def.deflate(buf);
                dOut.write(buf, 0, n);
            }
            rawDeflate = dOut.toByteArray();
        } finally {
            def.end();
        }

        CRC32 crc = new CRC32();
        crc.update(payload);
        int crcVal = (int) crc.getValue();
        int sizeVal = payload.length;

        ByteArrayOutputStream full = new ByteArrayOutputStream();
        full.write(hdrBytes, 0, hdrBytes.length);
        full.write(hcrc16 & 0xFF);
        full.write((hcrc16 >>> 8) & 0xFF);
        full.write(rawDeflate, 0, rawDeflate.length);
        writeI32Le(full, crcVal);
        writeI32Le(full, sizeVal);
        return full.toByteArray();
    }

    private static void writeI32Le(ByteArrayOutputStream out, int value) {
        out.write(value & 0xFF);
        out.write((value >>> 8) & 0xFF);
        out.write((value >>> 16) & 0xFF);
        out.write((value >>> 24) & 0xFF);
    }

    private static int countThreadsWithPrefix(String prefix) {
        int count = 0;
        for (Thread t : Thread.getAllStackTraces().keySet()) {
            if (t.isAlive() && t.getName().startsWith(prefix)) {
                count++;
            }
        }
        return count;
    }

    private static int readClassMajorVersion(Class<?> cls) throws IOException {
        String resource = "/" + cls.getName().replace('.', '/') + ".class";
        try (InputStream in = cls.getResourceAsStream(resource)) {
            if (in == null) {
                throw new IOException("Missing class resource: " + resource);
            }
            DataInputStream dis = new DataInputStream(in);
            int magic = dis.readInt();
            if (magic != 0xCAFEBABE) {
                throw new IOException("Invalid classfile magic: " + Integer.toHexString(magic));
            }
            dis.readUnsignedShort();
            return dis.readUnsignedShort();
        }
    }

    private interface ThrowingRunnable {
        void run() throws Exception;
    }

    private static void checkThrows(Class<? extends Throwable> expected, String label, ThrowingRunnable action) {
        try {
            action.run();
            check(false, label + " expected " + expected.getSimpleName() + " but succeeded");
        } catch (Exception ex) {
            check(expected.isInstance(ex), label + " expected " + expected.getSimpleName() + ", got " + ex);
        }
    }

    private static void check(boolean condition, String label) {
        if (condition) {
            passed++;
        } else {
            failed++;
            System.err.println("FAIL: " + label);
        }
    }

    private static void checkEq(Object expected, Object actual, String label) {
        if (expected == null ? actual == null : expected.equals(actual)) {
            passed++;
        } else {
            failed++;
            System.err.println("FAIL: " + label + " (expected=" + expected + ", actual=" + actual + ")");
        }
    }
}
