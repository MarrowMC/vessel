package com.marrow.hostcore;

import com.marrow.hostcore.VesselStartupAccel.DecodeResult;
import com.marrow.hostcore.VesselStartupAccel.FastIdValidator;
import com.marrow.hostcore.VesselStartupAccel.LazyDataFixerGate;
import com.marrow.hostcore.VesselStartupAccel.ParallelAssetLoader;
import com.marrow.hostcore.VesselStartupAccel.StartupPhaseTimer;
import com.marrow.hostcore.VesselStartupAccel.StartupPhaseTimer.PhaseScope;
import com.marrow.hostcore.VesselStartupAccel.StartupPhaseTimer.PhaseSnapshot;
import java.io.IOException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.Callable;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.LongSupplier;
import java.util.regex.Pattern;

/**
 * Pure Java 8 verification suite for {@link VesselStartupAccel}.
 */
public final class VesselStartupAccelTest {
    private static int passed;
    private static int failed;

    private VesselStartupAccelTest() {
    }

    /** Entry point; exits with code {@code 0} when all checks pass, {@code 1} otherwise. */
    public static void main(String[] args) throws Exception {
        testLazyDataFixerGateSameVersionBypass();
        testLazyDataFixerGateConcurrentSingleBuild();
        testLazyDataFixerGateForceEager();
        testLazyDataFixerGateExceptionsAndBoundedRetry();
        testLazyDataFixerGateValidationAndDowngrade();
        testFastIdValidatorExhaustiveParity();
        testFastIdValidatorParsingAndEdgeCases();
        testParallelAssetLoaderWorkerCountAndEmpty();
        testParallelAssetLoaderOrderAndFailureIsolation();
        testParallelAssetLoaderTimeoutAndShutdown();
        testStartupPhaseTimerPhasesAndMonotonicity();
        testStartupPhaseTimerRoundingAndOverlap();
        testStartupPhaseTimerJsonEscapingAndLocale();
        testStartupPhaseTimerErrorsAndRealClock();
        testStartupPhaseTimerScopeClosedAfterReset();
        testStartupPhaseTimerOpenAndResetSerializeClockSampling();
        testStartupPhaseTimerNamedPhasesAndResetSerializeClockSampling();

        System.out.println("[VesselStartupAccelTest] passed=" + passed + " failed=" + failed);
        if (failed != 0) {
            System.exit(1);
        }
    }

    private static void testLazyDataFixerGateSameVersionBypass() {
        checkEq(3955, VesselStartupAccel.DATA_VERSION_1_21_1, "1.21.1 DataVersion constant");
        checkEq(4790, VesselStartupAccel.DATA_VERSION_26_1_2, "26.1.2 DataVersion constant");

        AtomicInteger supplierCalls = new AtomicInteger();
        LazyDataFixerGate<String> gate21 = new LazyDataFixerGate<String>(
            VesselStartupAccel.DATA_VERSION_1_21_1,
            () -> "dfu-" + supplierCalls.incrementAndGet()
        );
        checkEq(VesselStartupAccel.UNKNOWN_DATA_VERSION, gate21.currentWorldDataVersion(), "initial world version unknown");
        checkEq(3955, gate21.targetDataVersion(), "target version 3955");
        check(!gate21.isBuilt(), "not built initially");
        check(!gate21.isEager(), "not eager initially");
        check(gate21.getIfBuilt() == null, "getIfBuilt null initially");

        String payload = "level-nbt-21";
        String out = gate21.upgrade(payload, 3955, (fixer, data, from, to) -> {
            throw new AssertionError("upgradeFn must not execute on same-version load");
        });
        check(out == payload, "3955 -> 3955 returns identical payload");
        check(gate21.fixerForVersion(3955) == null, "fixerForVersion(3955) returns null");
        checkEq(0, supplierCalls.get(), "3955 -> 3955 never invokes supplier");
        checkEq(0, gate21.buildCount(), "3955 -> 3955 buildCount == 0");
        checkEq(0, gate21.buildAttempts(), "3955 -> 3955 buildAttempts == 0");
        checkEq(2L, gate21.bypassCount(), "bypassCount == 2");
        checkEq(0L, gate21.upgradeCount(), "upgradeCount == 0");
        checkEq(3955, gate21.currentWorldDataVersion(), "tracked world version 3955");

        LazyDataFixerGate<String> gate26 = new LazyDataFixerGate<String>(
            VesselStartupAccel.DATA_VERSION_26_1_2,
            () -> "dfu-" + supplierCalls.incrementAndGet()
        );
        String payload26 = "level-nbt-26";
        check(
            gate26.upgrade(payload26, 4790, 4790, (f, d, a, b) -> "unexpected") == payload26,
            "4790 -> 4790 returns identical payload"
        );
        check(gate26.fixerForVersion(4790, 4790) == null, "fixerForVersion(4790, 4790) returns null");
        checkEq(0, supplierCalls.get(), "4790 -> 4790 never invokes supplier");
        checkEq(0, gate26.buildCount(), "4790 -> 4790 buildCount == 0");
        check(!gate26.isBuilt(), "gate26 remains unbuilt");

        check(!LazyDataFixerGate.needsUpgrade(3955, 3955), "needsUpgrade(3955, 3955) false");
        check(!LazyDataFixerGate.needsUpgrade(4790, 3955), "needsUpgrade(4790, 3955) false");
        check(LazyDataFixerGate.needsUpgrade(3465, 3955), "needsUpgrade(3465, 3955) true");
        check(LazyDataFixerGate.needsUpgrade(0, 3955), "needsUpgrade(0, 3955) true");
    }

    private static void testLazyDataFixerGateConcurrentSingleBuild() throws Exception {
        final int threads = 8;
        final AtomicInteger supplierCalls = new AtomicInteger();
        final CountDownLatch ready = new CountDownLatch(threads);
        final CountDownLatch start = new CountDownLatch(1);
        final CountDownLatch done = new CountDownLatch(threads);
        final Object[] seenFixers = new Object[threads];
        final String[] seenOutputs = new String[threads];
        final Throwable[] errors = new Throwable[threads];

        final LazyDataFixerGate<Object> gate = new LazyDataFixerGate<Object>(
            VesselStartupAccel.DATA_VERSION_1_21_1,
            () -> {
                supplierCalls.incrementAndGet();
                try {
                    Thread.sleep(25L);
                } catch (InterruptedException ex) {
                    Thread.currentThread().interrupt();
                    throw new RuntimeException(ex);
                }
                return new Object();
            }
        );

        for (int i = 0; i < threads; i++) {
            final int idx = i;
            Thread t = new Thread(() -> {
                ready.countDown();
                try {
                    if (!start.await(5L, TimeUnit.SECONDS)) {
                        throw new AssertionError("start latch timed out");
                    }
                    seenOutputs[idx] = gate.upgrade("save-" + idx, 3465, (fixer, data, from, to) -> {
                        seenFixers[idx] = fixer;
                        return data + ":" + from + "->" + to;
                    });
                } catch (RuntimeException | AssertionError | InterruptedException ex) {
                    errors[idx] = ex;
                } finally {
                    done.countDown();
                }
            }, "test-dfu-race-" + i);
            t.start();
        }

        check(ready.await(5L, TimeUnit.SECONDS), "all 8 threads ready");
        start.countDown();
        check(done.await(5L, TimeUnit.SECONDS), "all 8 threads completed");

        Object canonical = gate.getIfBuilt();
        check(canonical != null, "fixer is built after older-version upgrade");
        checkEq(1, supplierCalls.get(), "supplier invoked exactly once under 8-thread race");
        checkEq(1, gate.buildCount(), "buildCount == 1");
        checkEq(1, gate.buildAttempts(), "buildAttempts == 1");
        checkEq(0, gate.buildFailures(), "buildFailures == 0");
        checkEq((long) threads, gate.upgradeCount(), "upgradeCount == 8");
        checkEq(3465, gate.currentWorldDataVersion(), "tracked world version 3465");

        for (int i = 0; i < threads; i++) {
            check(errors[i] == null, "thread " + i + " had no error");
            check(seenFixers[i] == canonical, "thread " + i + " saw canonical fixer instance");
            checkEq("save-" + i + ":3465->3955", seenOutputs[i], "thread " + i + " output matches");
        }

        // Pre-DataVersion (0) also routes cleanly without rebuilding.
        String preDv = gate.upgrade("legacy", 0, (fixer, data, from, to) -> data + "@" + from + "->" + to);
        checkEq("legacy@0->3955", preDv, "pre-DataVersion 0 -> 3955 upgrades cleanly");
        checkEq(1, supplierCalls.get(), "no rebuild after cached");
    }

    private static void testLazyDataFixerGateForceEager() {
        AtomicInteger calls = new AtomicInteger();
        LazyDataFixerGate<String> gate = new LazyDataFixerGate<String>(
            VesselStartupAccel.DATA_VERSION_26_1_2,
            () -> "eager-" + calls.incrementAndGet()
        );
        check(!gate.isBuilt(), "unbuilt before forceEager");
        LazyDataFixerGate<String> chained = gate.forceEager();
        check(chained == gate, "forceEager returns this");
        check(gate.isEager(), "isEager true after forceEager");
        check(gate.isBuilt(), "isBuilt true immediately after forceEager");
        checkEq("eager-1", gate.getIfBuilt(), "built instance returned");
        checkEq(1, calls.get(), "supplier called once by forceEager");
        checkEq(1, gate.buildCount(), "buildCount == 1 after forceEager");

        gate.forceEager();
        checkEq(1, calls.get(), "second forceEager does not rebuild");
    }

    private static void testLazyDataFixerGateExceptionsAndBoundedRetry() {
        // 1. maxRetries == 0: exception propagates without poisoning cache.
        AtomicBoolean shouldFail = new AtomicBoolean(true);
        AtomicInteger calls = new AtomicInteger();
        LazyDataFixerGate<String> singleAttempt = new LazyDataFixerGate<String>(
            3955,
            () -> {
                calls.incrementAndGet();
                if (shouldFail.get()) {
                    throw new IllegalStateException("transient-0");
                }
                return "ok-0";
            },
            0
        );
        IllegalStateException thrown = expectThrows(
            IllegalStateException.class,
            "single attempt failure propagates",
            () -> singleAttempt.upgrade("x", 3465, (f, d, a, b) -> f + ":" + d)
        );
        checkEq("transient-0", thrown != null ? thrown.getMessage() : null, "exception message preserved");
        check(!singleAttempt.isBuilt(), "cache unpoisoned after failure");
        checkEq(1, calls.get(), "1 attempt made");
        checkEq(1, singleAttempt.buildFailures(), "1 failure recorded");
        checkEq(0, singleAttempt.buildCount(), "0 builds recorded");

        shouldFail.set(false);
        String recovered = singleAttempt.upgrade("x", 3465, (f, d, a, b) -> f + ":" + d);
        checkEq("ok-0:x", recovered, "subsequent call succeeds after transient failure");
        check(singleAttempt.isBuilt(), "built after recovery");
        checkEq(2, singleAttempt.buildAttempts(), "2 total attempts");
        checkEq(1, singleAttempt.buildCount(), "1 successful build");

        // 2. Bounded retry recovers inside a single call when failures <= maxRetries.
        AtomicInteger flakyCalls = new AtomicInteger();
        LazyDataFixerGate<String> flaky = new LazyDataFixerGate<String>(
            3955,
            () -> {
                int n = flakyCalls.incrementAndGet();
                if (n <= 2) {
                    throw new IllegalStateException("flaky-" + n);
                }
                return "ok-after-2";
            },
            2
        );
        checkEq("ok-after-2", flaky.getOrBuild(), "recovers on 3rd attempt (maxRetries=2)");
        checkEq(3, flaky.buildAttempts(), "3 attempts");
        checkEq(2, flaky.buildFailures(), "2 failures");
        checkEq(1, flaky.buildCount(), "1 build");

        // 3. Persistent failure stops at 1 + maxRetries, preserves suppressed causes, does not poison.
        AtomicInteger hardFailCalls = new AtomicInteger();
        AtomicBoolean repair = new AtomicBoolean(false);
        LazyDataFixerGate<String> bounded = new LazyDataFixerGate<String>(
            3955,
            () -> {
                int n = hardFailCalls.incrementAndGet();
                if (!repair.get()) {
                    throw new IllegalStateException("boom-" + n);
                }
                return "repaired";
            },
            2
        );
        IllegalStateException boundedEx = expectThrows(
            IllegalStateException.class,
            "bounded retry stops and throws",
            bounded::getOrBuild
        );
        checkEq("boom-3", boundedEx != null ? boundedEx.getMessage() : null, "last exception propagated");
        check(
            boundedEx != null && boundedEx.getSuppressed().length == 1
                && "boom-2".equals(boundedEx.getSuppressed()[0].getMessage()),
            "prior failure attached as suppressed"
        );
        checkEq(3, hardFailCalls.get(), "bounded at 1 + maxRetries == 3");
        check(!bounded.isBuilt(), "unpoisoned after exhausted retries");
        repair.set(true);
        checkEq("repaired", bounded.getOrBuild(), "succeeds later once supplier recovers");
        checkEq(4, bounded.buildAttempts(), "4 total attempts across calls");
        checkEq(1, bounded.buildCount(), "1 successful build");

        // 4. Null return fails immediately without retrying or poisoning cache.
        AtomicInteger nullCalls = new AtomicInteger();
        AtomicBoolean returnNull = new AtomicBoolean(true);
        LazyDataFixerGate<String> nullGate = new LazyDataFixerGate<String>(
            3955,
            () -> {
                nullCalls.incrementAndGet();
                return returnNull.get() ? null : "non-null";
            },
            2
        );
        expectThrows(NullPointerException.class, "null supplier throws NPE", nullGate::getOrBuild);
        checkEq(1, nullCalls.get(), "null supplier is not retried");
        check(!nullGate.isBuilt(), "null supplier does not poison cache");
        returnNull.set(false);
        checkEq("non-null", nullGate.getOrBuild(), "null gate recovers once fixed");

        // 5. Recursive initialization throws without poisoning cache.
        AtomicReference<LazyDataFixerGate<String>> ref = new AtomicReference<LazyDataFixerGate<String>>();
        AtomicBoolean recurse = new AtomicBoolean(true);
        LazyDataFixerGate<String> recGate = new LazyDataFixerGate<String>(
            3955,
            () -> {
                if (recurse.get()) {
                    return ref.get().getOrBuild();
                }
                return "no-recurse";
            },
            0
        );
        ref.set(recGate);
        expectThrows(IllegalStateException.class, "recursive init rejected", recGate::getOrBuild);
        recurse.set(false);
        checkEq("no-recurse", recGate.getOrBuild(), "recursive gate recovers once fixed");

        // 6. Error propagates immediately without retrying, increments buildFailures, and clears building.
        AtomicInteger errCalls = new AtomicInteger();
        AtomicBoolean throwErr = new AtomicBoolean(true);
        LazyDataFixerGate<String> errGate = new LazyDataFixerGate<String>(
            3955,
            () -> {
                errCalls.incrementAndGet();
                if (throwErr.get()) {
                    throw new AssertionError("fatal-test-error");
                }
                return "recovered-after-error";
            },
            3
        );
        expectThrows(AssertionError.class, "Error propagates", errGate::getOrBuild);
        checkEq(1, errCalls.get(), "Error is not retried");
        checkEq(1, errGate.buildAttempts(), "Error counted in buildAttempts");
        checkEq(1, errGate.buildFailures(), "Error counted in buildFailures");
        checkEq(0, errGate.buildCount(), "Error does not increment buildCount");
        check(!errGate.isBuilt(), "Error does not poison cache");

        // Subsequent call must not report recursive initialization and can recover.
        throwErr.set(false);
        checkEq("recovered-after-error", errGate.getOrBuild(), "gate recovers after Error clears building");
        checkEq(2, errGate.buildAttempts(), "buildAttempts == 2 after recovery");
        checkEq(1, errGate.buildFailures(), "buildFailures stays 1 after recovery");
        checkEq(1, errGate.buildCount(), "buildCount == 1 after recovery");

        // RuntimeException followed by Error counts both failures.
        AtomicInteger mixedCalls = new AtomicInteger();
        LazyDataFixerGate<String> mixedGate = new LazyDataFixerGate<String>(
            3955,
            () -> {
                int n = mixedCalls.incrementAndGet();
                if (n == 1) {
                    throw new IllegalStateException("transient");
                }
                throw new AssertionError("fatal-second");
            },
            3
        );
        expectThrows(AssertionError.class, "Error on retry propagates", mixedGate::getOrBuild);
        checkEq(2, mixedGate.buildAttempts(), "mixed buildAttempts == 2");
        checkEq(2, mixedGate.buildFailures(), "mixed buildFailures == 2");
        checkEq(0, mixedGate.buildCount(), "mixed buildCount == 0");
    }

    private static void testLazyDataFixerGateValidationAndDowngrade() {
        expectThrows(NullPointerException.class, "null supplier ctor", () -> new LazyDataFixerGate<String>(3955, null));
        expectThrows(IllegalArgumentException.class, "negative maxRetries", () -> new LazyDataFixerGate<String>(3955, () -> "x", -1));
        expectThrows(
            IllegalArgumentException.class,
            "excessive maxRetries",
            () -> new LazyDataFixerGate<String>(3955, () -> "x", LazyDataFixerGate.MAX_RETRIES_LIMIT + 1)
        );

        AtomicInteger calls = new AtomicInteger();
        LazyDataFixerGate<String> gate = new LazyDataFixerGate<String>(3955, () -> "x" + calls.incrementAndGet());
        expectThrows(
            NullPointerException.class,
            "null upgradeFn",
            () -> gate.upgrade("d", 3955, null)
        );
        expectThrows(
            IllegalArgumentException.class,
            "downgrade rejected in upgrade",
            () -> gate.upgrade("d", 4790, (f, d, a, b) -> d)
        );
        expectThrows(
            IllegalArgumentException.class,
            "downgrade rejected in fixerForVersion",
            () -> gate.fixerForVersion(4790)
        );
        checkEq(0, calls.get(), "downgrade rejection never builds fixer");

        gate.recordWorldDataVersion(3955);
        checkEq(3955, gate.currentWorldDataVersion(), "recordWorldDataVersion updates tracked version");
        checkEq(0, calls.get(), "recordWorldDataVersion does not build fixer");
    }

    private static void testFastIdValidatorExhaustiveParity() {
        Pattern nsRegex = Pattern.compile("^[a-z0-9_.-]+$");
        Pattern pathRegex = Pattern.compile("^[a-z0-9/._-]+$");

        // Exhaustive check across all 65,536 UTF-16 code units (includes ASCII 0..127 and all non-ASCII).
        int nsMismatches = 0;
        int pathMismatches = 0;
        for (int cp = 0; cp <= 0xFFFF; cp++) {
            char c = (char) cp;
            String s = String.valueOf(c);
            boolean expNs = nsRegex.matcher(s).matches();
            boolean expPath = pathRegex.matcher(s).matches();
            if (FastIdValidator.isValidNamespace(s) != expNs
                || FastIdValidator.isValidNamespaceChar(c) != expNs) {
                nsMismatches++;
            }
            if (FastIdValidator.isValidPath(s) != expPath
                || FastIdValidator.isValidPathChar(c) != expPath) {
                pathMismatches++;
            }
        }
        checkEq(0, nsMismatches, "namespace LUT matches regex ^[a-z0-9_.-]+$ across all 0..65535 chars");
        checkEq(0, pathMismatches, "path LUT matches regex ^[a-z0-9/._-]+$ across all 0..65535 chars");

        // Multi-char embedding checks across ASCII 0..127 + representative high chars (including 0x80 + 'a').
        int[] samples = new int[132];
        for (int i = 0; i < 128; i++) {
            samples[i] = i;
        }
        samples[128] = 0x80;
        samples[129] = 0x80 + 'a';
        samples[130] = 0x00E9;
        samples[131] = 0xFFFF;
        int embedMismatches = 0;
        for (int cp : samples) {
            char c = (char) cp;
            String[] variants = new String[] {c + "ab", "a" + c + "b", "ab" + c};
            for (String v : variants) {
                if (FastIdValidator.isValidNamespace(v) != nsRegex.matcher(v).matches()) {
                    embedMismatches++;
                }
                if (FastIdValidator.isValidPath(v) != pathRegex.matcher(v).matches()) {
                    embedMismatches++;
                }
            }
        }
        checkEq(0, embedMismatches, "embedded char checks match regex");

        check(!FastIdValidator.isValidNamespace(null), "null namespace invalid");
        check(!FastIdValidator.isValidNamespace(""), "empty namespace invalid");
        check(!FastIdValidator.isValidPath(null), "null path invalid");
        check(!FastIdValidator.isValidPath(""), "empty path invalid");
    }

    private static void testFastIdValidatorParsingAndEdgeCases() {
        String[] out2 = new String[2];

        String bare = "stone";
        check(FastIdValidator.isValidLocation(bare), "stone valid");
        check(FastIdValidator.parseLocation(bare, out2), "parse stone");
        checkEq("minecraft", out2[0], "stone default namespace");
        checkEq("stone", out2[1], "stone path");
        check(out2[1] == bare, "bare path avoids substring allocation");

        check(FastIdValidator.isValidLocation(":stone"), ":stone valid");
        check(FastIdValidator.parseLocation(":stone", out2), "parse :stone");
        checkEq("minecraft", out2[0], ":stone default namespace");
        checkEq("stone", out2[1], ":stone path");

        check(FastIdValidator.parseLocation("minecraft:stone", out2), "parse minecraft:stone");
        checkEq("minecraft", out2[0], "explicit namespace");
        checkEq("stone", out2[1], "explicit path");

        String complex = "marrow_mod-1.0:textures/block/a_b-c.0.png";
        check(FastIdValidator.isValidLocation(complex), "complex location valid");
        check(FastIdValidator.parseLocation(complex, out2), "parse complex location");
        checkEq("marrow_mod-1.0", out2[0], "complex namespace");
        checkEq("textures/block/a_b-c.0.png", out2[1], "complex path");

        String[] out3 = new String[] {"keep0", "keep1", "keep2"};
        check(FastIdValidator.parseLocation("a:b/c", out3), "out array longer than 2 accepted");
        checkEq("a", out3[0], "out3[0]");
        checkEq("b/c", out3[1], "out3[1]");
        checkEq("keep2", out3[2], "out3[2] untouched");

        String[] invalid = new String[] {
            null, "", ":", "minecraft:", "::", "a:b:c", "::a", "a::b",
            "A:b", "a:B", "Stone", "a b:c", "a:b c", " stone", "stone ",
            "a/b:c", "a:b\\c", "a:b\nc", "a:b\tc", "a:b\u0000c",
            "caf\u00e9:stone", "minecraft:caf\u00e9",
            "minecraft:stone\u0080", "minecraft:stone\u00e1", "m\u00e1rrow:stone"
        };
        for (String bad : invalid) {
            out2[0] = "sentinel-ns";
            out2[1] = "sentinel-path";
            check(!FastIdValidator.isValidLocation(bad), "invalid location rejected: " + bad);
            check(!FastIdValidator.parseLocation(bad, out2), "parseLocation rejects: " + bad);
            checkEq("sentinel-ns", out2[0], "out2[0] untouched on invalid: " + bad);
            checkEq("sentinel-path", out2[1], "out2[1] untouched on invalid: " + bad);
        }

        expectThrows(IllegalArgumentException.class, "null out2", () -> FastIdValidator.parseLocation("stone", null));
        expectThrows(IllegalArgumentException.class, "short out2", () -> FastIdValidator.parseLocation("stone", new String[1]));
    }

    private static void testParallelAssetLoaderWorkerCountAndEmpty() {
        checkEq(1, ParallelAssetLoader.defaultWorkerCount(0), "cpus=0 -> 1");
        checkEq(1, ParallelAssetLoader.defaultWorkerCount(1), "cpus=1 -> 1");
        checkEq(1, ParallelAssetLoader.defaultWorkerCount(2), "cpus=2 -> 1");
        checkEq(3, ParallelAssetLoader.defaultWorkerCount(4), "cpus=4 -> 3");
        checkEq(7, ParallelAssetLoader.defaultWorkerCount(8), "cpus=8 -> 7");
        checkEq(8, ParallelAssetLoader.defaultWorkerCount(9), "cpus=9 -> 8");
        checkEq(8, ParallelAssetLoader.defaultWorkerCount(64), "cpus=64 -> 8");

        expectThrows(IllegalArgumentException.class, "0 workers", () -> new ParallelAssetLoader(0));
        expectThrows(IllegalArgumentException.class, "negative workers", () -> new ParallelAssetLoader(-2));
        expectThrows(IllegalArgumentException.class, "null prefix", () -> new ParallelAssetLoader(2, null));
        expectThrows(IllegalArgumentException.class, "empty prefix", () -> new ParallelAssetLoader(2, ""));

        ParallelAssetLoader capped = new ParallelAssetLoader(32, "test-vessel-cap-");
        checkEq(ParallelAssetLoader.MAX_WORKERS, capped.maxWorkers(), "workers capped at 8");
        check(!capped.isStarted(), "executor not started before first batch");
        check(!capped.isTerminated(), "not terminated before shutdown");
        List<DecodeResult<String>> empty = capped.decodeAll(Collections.<Callable<String>>emptyList());
        check(empty.isEmpty(), "empty batch returns empty list");
        check(!capped.isStarted(), "empty batch does not start executor");
        capped.shutdown();
        check(capped.isShutdown(), "isShutdown after shutdown");
        check(capped.isTerminated(), "isTerminated after shutdown on unstarted loader");
        expectThrows(
            IllegalStateException.class,
            "decodeAll after shutdown throws",
            () -> capped.decodeAll(Collections.<Callable<String>>emptyList())
        );
    }

    private static void testParallelAssetLoaderOrderAndFailureIsolation() throws Exception {
        final String prefix = "test-vessel-order-1000-";
        final int count = 1000;
        final AtomicBoolean sawNonDaemon = new AtomicBoolean(false);
        List<Callable<String>> jobs = new ArrayList<Callable<String>>(count);
        for (int i = 0; i < count; i++) {
            final int idx = i;
            if (idx == 42) {
                jobs.add(() -> {
                    throw new IllegalArgumentException("bad-sprite-42");
                });
            } else if (idx == 512) {
                jobs.add(() -> {
                    throw new IOException("corrupt-png-512");
                });
            } else if (idx == 777) {
                jobs.add(() -> {
                    throw new AssertionError("assert-777");
                });
            } else if (idx == 888) {
                jobs.add(null);
            } else {
                jobs.add(() -> {
                    if (!Thread.currentThread().isDaemon()) {
                        sawNonDaemon.set(true);
                    }
                    // Tiny deterministic spin variation so tasks finish out of order.
                    int spin = (idx * 31) & 0xFF;
                    int acc = idx;
                    for (int s = 0; s < spin; s++) {
                        acc = (acc * 3) ^ s;
                    }
                    return "asset-" + idx + "-" + acc;
                });
            }
        }

        List<DecodeResult<String>> results;
        ParallelAssetLoader loader = new ParallelAssetLoader(4, prefix);
        try {
            results = loader.decodeAll(jobs, 15L, TimeUnit.SECONDS);
            check(loader.isStarted(), "executor started for non-empty batch");
        } finally {
            loader.shutdown();
        }
        check(loader.isTerminated(), "loader terminated after shutdown");
        check(!sawNonDaemon.get(), "all worker threads are daemon threads");
        checkEq(count, results.size(), "1000 results returned");

        int okCount = 0;
        for (int i = 0; i < count; i++) {
            DecodeResult<String> r = results.get(i);
            check(r.index() == i, "result index matches " + i);
            if (i == 42) {
                check(!r.isSuccess() && r.error() instanceof IllegalArgumentException, "index 42 RuntimeException isolated");
                checkEq("fallback", r.orElse("fallback"), "orElse returns fallback on failure");
            } else if (i == 512) {
                check(!r.isSuccess() && r.error() instanceof IOException, "index 512 IOException isolated");
            } else if (i == 777) {
                check(!r.isSuccess() && r.error() instanceof AssertionError, "index 777 AssertionError isolated");
            } else if (i == 888) {
                check(!r.isSuccess() && r.error() instanceof NullPointerException, "index 888 null job isolated");
            } else {
                int spin = (i * 31) & 0xFF;
                int acc = i;
                for (int s = 0; s < spin; s++) {
                    acc = (acc * 3) ^ s;
                }
                if (r.isSuccess() && ("asset-" + i + "-" + acc).equals(r.value())) {
                    okCount++;
                }
            }
        }
        checkEq(count - 4, okCount, "all 996 healthy items decoded in exact input order");
        checkEq(0, countLiveThreadsWithPrefix(prefix, 2_000L), "0 leaked threads after shutdown");

        // Idempotent second shutdown.
        loader.shutdown();
        check(loader.isTerminated(), "second shutdown stays terminated");
    }

    private static void testParallelAssetLoaderTimeoutAndShutdown() throws Exception {
        final String prefix = "test-vessel-timeout-";
        final AtomicBoolean slowInterrupted = new AtomicBoolean(false);
        final CountDownLatch slowStarted = new CountDownLatch(1);
        final CountDownLatch slowExited = new CountDownLatch(1);

        List<Callable<String>> jobs = Arrays.<Callable<String>>asList(
            () -> {
                slowStarted.countDown();
                try {
                    Thread.sleep(10_000L);
                } catch (InterruptedException ex) {
                    slowInterrupted.set(true);
                    Thread.currentThread().interrupt();
                } finally {
                    slowExited.countDown();
                }
                return "too-late";
            },
            () -> "fast-ok"
        );

        ParallelAssetLoader ref;
        List<DecodeResult<String>> results;
        try (ParallelAssetLoader loader = new ParallelAssetLoader(2, prefix)) {
            ref = loader;
            results = loader.decodeAll(jobs, 200L, TimeUnit.MILLISECONDS);
        }

        check(ref.isShutdown(), "try-with-resources calls shutdown");
        check(ref.isTerminated(), "loader terminated after close");
        checkEq(2, results.size(), "2 results returned");
        check(!results.get(0).isSuccess() && results.get(0).isTimedOut()
            && results.get(0).error() instanceof TimeoutException, "slow job timed out");
        check(results.get(1).isSuccess() && "fast-ok".equals(results.get(1).value()),
            "fast sibling job succeeded despite slow index 0 timeout");
        check(slowStarted.await(1L, TimeUnit.SECONDS), "slow job started");
        check(slowExited.await(2L, TimeUnit.SECONDS), "slow job exited after cancellation");
        check(slowInterrupted.get(), "slow job was interrupted on timeout");
        checkEq(0, countLiveThreadsWithPrefix(prefix, 2_000L), "0 leaked threads after timeout close");
    }

    private static int countLiveThreadsWithPrefix(String prefix, long maxWaitMs) throws InterruptedException {
        long deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(maxWaitMs);
        while (true) {
            List<Thread> alive = new ArrayList<Thread>();
            for (Thread t : Thread.getAllStackTraces().keySet()) {
                if (t.isAlive() && t.getName().startsWith(prefix)) {
                    alive.add(t);
                }
            }
            if (alive.isEmpty()) {
                return 0;
            }
            if (System.nanoTime() >= deadline) {
                return alive.size();
            }
            Thread.sleep(10L);
        }
    }

    private static void testStartupPhaseTimerPhasesAndMonotonicity() {
        List<String> expectedPhases = Arrays.asList(
            "agent_premain", "mvmap_load", "clot_mmap", "native_init", "dfu_build",
            "registry_freeze", "model_bake", "atlas_stitch", "sound_reload", "world_join"
        );
        checkEq(expectedPhases, VesselStartupAccel.STANDARD_PHASES, "all 10 standard phase names match");

        AtomicLong clock = new AtomicLong(1_000_000_000L);
        StartupPhaseTimer timer = new StartupPhaseTimer(clock::get);

        clock.addAndGet(500_000L);
        timer.begin(VesselStartupAccel.PHASE_AGENT_PREMAIN);
        clock.addAndGet(2_000_000L);
        checkEq(2_000_000L, timer.end(VesselStartupAccel.PHASE_AGENT_PREMAIN), "agent_premain == 2ms");

        clock.addAndGet(1_000_000L);
        PhaseScope ref;
        try (PhaseScope scope = timer.open(VesselStartupAccel.PHASE_MVMAP_LOAD)) {
            ref = scope;
            checkEq("mvmap_load", scope.phase(), "scope phase name");
            clock.addAndGet(3_500_000L);
        }
        clock.addAndGet(100_000L);
        // Double close is idempotent.
        ref.close();
        checkEq(3_500_000L, timer.phaseNanos("mvmap_load"), "mvmap_load == 3.5ms (double close ignored)");

        // Repeated phase accumulates duration and calls.
        timer.recordDurationNanos("mvmap_load", 1_500_000L);
        checkEq(5_000_000L, timer.phaseNanos("mvmap_load"), "mvmap_load accumulated to 5ms");

        // Backward clock jump clamps to 0 (monotonic).
        timer.begin("clock_skew");
        clock.addAndGet(-5_000_000L);
        checkEq(0L, timer.end("clock_skew"), "backward clock clamped to 0");

        // Wall stays monotonic after backward jump (7.1ms elapsed before jump).
        checkEq(7_100_000L, timer.wallNanos(), "wallNanos stays monotonic");
        checkEq(7_000_000L, timer.phaseSumNanos(), "phaseSumNanos == 7ms");
        checkEq(7_100_000L, timer.totalNanos(), "totalNanos == max(wall, sum) == 7.1ms");
        check(timer.totalMs() >= timer.phaseSumMs(), "totalMs >= phaseSumMs");

        // finish() freezes wall clock.
        long finishedTotal = timer.finish();
        clock.addAndGet(99_000_000L);
        checkEq(finishedTotal, timer.totalNanos(), "finish freezes totalNanos");
        checkEq(7_100_000L, timer.wallNanos(), "finish freezes wallNanos");

        List<PhaseSnapshot> snap = timer.snapshot();
        checkEq(3, snap.size(), "3 distinct phases recorded");
        checkEq("agent_premain", snap.get(0).name(), "order[0]");
        checkEq(1, snap.get(0).calls(), "calls[0]");
        checkEq("mvmap_load", snap.get(1).name(), "order[1]");
        checkEq(2, snap.get(1).calls(), "calls[1]");
        checkEq("clock_skew", snap.get(2).name(), "order[2]");
        checkEq(0L, snap.get(2).durationNanos(), "duration[2] == 0");

        timer.reset();
        checkEq(0, timer.phaseCount(), "reset clears phases");
        checkEq(0L, timer.phaseSumNanos(), "reset clears sum");
    }

    private static void testStartupPhaseTimerRoundingAndOverlap() {
        // Rounding drift test: 100 phases of 1_000_600 ns each (no gap).
        AtomicLong clock = new AtomicLong(0L);
        StartupPhaseTimer timer = new StartupPhaseTimer(clock::get);
        for (int i = 0; i < 100; i++) {
            String name = "p" + i;
            timer.begin(name);
            clock.addAndGet(1_000_600L);
            timer.end(name);
        }
        String json = timer.formatJson();
        Map<String, Object> parsed = parseJsonObject(json);
        double totalMs = ((Double) parsed.get("total_ms")).doubleValue();
        double phaseSumMs = ((Double) parsed.get("phase_sum_ms")).doubleValue();
        double sumFromArray = sumPhaseMs(parsed);
        check(totalMs >= sumFromArray - 1.0e-9d, "JSON total_ms >= sum(duration_ms) without rounding inversion");
        check(totalMs >= phaseSumMs, "JSON total_ms >= phase_sum_ms");
        check(timer.totalMs() >= timer.phaseSumMs(), "totalMs() >= phaseSumMs()");

        // Overlapping scopes: 10ms wall span, two 10ms concurrent scopes -> totalMs >= 20ms.
        AtomicLong oclock = new AtomicLong(100L);
        StartupPhaseTimer overlap = new StartupPhaseTimer(oclock::get);
        PhaseScope s1 = overlap.open("model_bake");
        PhaseScope s2 = overlap.open("sound_reload");
        oclock.addAndGet(10_000_000L);
        s1.close();
        s2.close();
        checkEq(10_000_000L, overlap.wallNanos(), "overlap wallNanos == 10ms");
        checkEq(20_000_000L, overlap.phaseSumNanos(), "overlap phaseSumNanos == 20ms");
        checkEq(20_000_000L, overlap.totalNanos(), "overlap totalNanos == 20ms >= sum");
        check(overlap.totalMs() >= overlap.phaseSumMs(), "overlap totalMs >= phaseSumMs");
    }

    private static void testStartupPhaseTimerJsonEscapingAndLocale() {
        Locale prev = Locale.getDefault();
        try {
            Locale.setDefault(Locale.GERMANY);
            AtomicLong clock = new AtomicLong(0L);
            StartupPhaseTimer timer = new StartupPhaseTimer(clock::get);

            StringBuilder tricky = new StringBuilder();
            tricky.append("q\"bs\\b\bf\fn\nr\rt\t");
            for (int c = 0; c < 0x20; c++) {
                tricky.append((char) c);
            }
            tricky.append("caf\u00e9 \u2603 \uD83D\uDE80");
            String trickyName = tricky.toString();

            timer.recordDurationNanos(trickyName, 12_345_000L);
            timer.recordDurationNanos("lone-\uD800-\uDC00", 5_000L);
            clock.addAndGet(20_000_000L);

            String json = timer.formatJson();
            // No unescaped control chars allowed in RFC 8259.
            for (int i = 0; i < json.length(); i++) {
                char c = json.charAt(i);
                check(c >= 0x20, "no raw control char in JSON at index " + i);
            }
            check(json.contains("\"total_ms\":20.000"), "dot decimal separator under DE locale");
            check(json.contains("\"duration_ms\":12.345"), "3-decimal ms formatting under DE locale");
            check(json.contains("\"duration_ms\":0.005"), "leading zeros in fractional ms");
            check(json.contains("\\u0000"), "NUL escaped as \\u0000");
            check(json.contains("\\u001f"), "US escaped as \\u001f");
            check(json.contains("\\ufffd"), "lone surrogates replaced with \\ufffd");

            Map<String, Object> parsed = parseJsonObject(json);
            @SuppressWarnings("unchecked")
            List<Map<String, Object>> phases = (List<Map<String, Object>>) parsed.get("phases");
            checkEq(2, phases.size(), "2 phases parsed from JSON");
            checkEq(trickyName, phases.get(0).get("name"), "tricky phase name round-trips losslessly");
            checkEq("lone-\uFFFD-\uFFFD", phases.get(1).get("name"), "lone surrogates round-trip as U+FFFD");
            double totalMs = ((Double) parsed.get("total_ms")).doubleValue();
            check(totalMs >= sumPhaseMs(parsed), "parsed total_ms >= sum(duration_ms)");
        } finally {
            Locale.setDefault(prev);
        }
    }

    private static void testStartupPhaseTimerErrorsAndRealClock() {
        expectThrows(NullPointerException.class, "null clock", () -> new StartupPhaseTimer(null));
        StartupPhaseTimer timer = new StartupPhaseTimer();
        expectThrows(IllegalArgumentException.class, "null phase begin", () -> timer.begin(null));
        expectThrows(IllegalArgumentException.class, "empty phase begin", () -> timer.begin(""));
        expectThrows(IllegalStateException.class, "end unstarted phase", () -> timer.end("missing"));
        expectThrows(IllegalArgumentException.class, "negative duration", () -> timer.recordDurationNanos("x", -1L));

        timer.begin("dup");
        expectThrows(IllegalStateException.class, "duplicate begin", () -> timer.begin("dup"));
        long d = timer.end("dup");
        check(d >= 0L, "real clock duration >= 0");
        check(timer.totalMs() >= timer.phaseSumMs(), "real clock totalMs >= phaseSumMs");
        parseJsonObject(timer.formatJson());
        passed++;
    }

    @SuppressWarnings("unchecked")
    private static double sumPhaseMs(Map<String, Object> parsed) {
        List<Map<String, Object>> phases = (List<Map<String, Object>>) parsed.get("phases");
        double sum = 0.0d;
        for (Map<String, Object> p : phases) {
            sum += ((Double) p.get("duration_ms")).doubleValue();
        }
        return sum;
    }

    // Minimal strict RFC 8259 parser to verify formatJson() syntax and string round-tripping.
    @SuppressWarnings("unchecked")
    private static Map<String, Object> parseJsonObject(String json) {
        JsonParser p = new JsonParser(json);
        Object root = p.parseValue();
        p.skipWs();
        if (p.pos != json.length()) {
            throw new AssertionError("Trailing JSON characters at " + p.pos);
        }
        if (!(root instanceof Map)) {
            throw new AssertionError("Expected JSON object");
        }
        return (Map<String, Object>) root;
    }

    private static final class JsonParser {
        private final String s;
        int pos;

        JsonParser(String s) {
            this.s = s;
        }

        void skipWs() {
            while (pos < s.length()) {
                char c = s.charAt(pos);
                if (c == ' ' || c == '\t' || c == '\r' || c == '\n') {
                    pos++;
                } else {
                    break;
                }
            }
        }

        Object parseValue() {
            skipWs();
            if (pos >= s.length()) {
                throw new AssertionError("Unexpected end of JSON");
            }
            char c = s.charAt(pos);
            if (c == '{') {
                return parseObject();
            }
            if (c == '[') {
                return parseArray();
            }
            if (c == '"') {
                return parseString();
            }
            if (c == '-' || (c >= '0' && c <= '9')) {
                return parseNumber();
            }
            throw new AssertionError("Unexpected JSON token '" + c + "' at " + pos);
        }

        Map<String, Object> parseObject() {
            expect('{');
            Map<String, Object> map = new LinkedHashMap<String, Object>();
            skipWs();
            if (peek('}')) {
                pos++;
                return map;
            }
            while (true) {
                skipWs();
                String key = parseString();
                skipWs();
                expect(':');
                Object val = parseValue();
                map.put(key, val);
                skipWs();
                if (peek(',')) {
                    pos++;
                } else if (peek('}')) {
                    pos++;
                    return map;
                } else {
                    throw new AssertionError("Expected ',' or '}' at " + pos);
                }
            }
        }

        List<Object> parseArray() {
            expect('[');
            List<Object> list = new ArrayList<Object>();
            skipWs();
            if (peek(']')) {
                pos++;
                return list;
            }
            while (true) {
                list.add(parseValue());
                skipWs();
                if (peek(',')) {
                    pos++;
                } else if (peek(']')) {
                    pos++;
                    return list;
                } else {
                    throw new AssertionError("Expected ',' or ']' at " + pos);
                }
            }
        }

        String parseString() {
            expect('"');
            StringBuilder sb = new StringBuilder();
            while (pos < s.length()) {
                char c = s.charAt(pos++);
                if (c == '"') {
                    return sb.toString();
                }
                if (c < 0x20) {
                    throw new AssertionError("Unescaped control char 0x" + Integer.toHexString(c));
                }
                if (c == '\\') {
                    if (pos >= s.length()) {
                        throw new AssertionError("Unterminated escape");
                    }
                    char e = s.charAt(pos++);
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
                            if (pos + 4 > s.length()) {
                                throw new AssertionError("Short unicode escape");
                            }
                            int code = Integer.parseInt(s.substring(pos, pos + 4), 16);
                            pos += 4;
                            sb.append((char) code);
                            break;
                        default:
                            throw new AssertionError("Invalid escape \\" + e);
                    }
                } else if (Character.isHighSurrogate(c)) {
                    if (pos >= s.length() || !Character.isLowSurrogate(s.charAt(pos))) {
                        throw new AssertionError("Unpaired high surrogate at " + (pos - 1));
                    }
                    sb.append(c).append(s.charAt(pos++));
                } else if (Character.isLowSurrogate(c)) {
                    throw new AssertionError("Unpaired low surrogate at " + (pos - 1));
                } else {
                    sb.append(c);
                }
            }
            throw new AssertionError("Unterminated JSON string");
        }

        Double parseNumber() {
            int start = pos;
            if (peek('-')) {
                pos++;
            }
            if (peek('0')) {
                pos++;
            } else {
                if (pos >= s.length() || s.charAt(pos) < '1' || s.charAt(pos) > '9') {
                    throw new AssertionError("Invalid JSON number at " + start);
                }
                while (pos < s.length() && s.charAt(pos) >= '0' && s.charAt(pos) <= '9') {
                    pos++;
                }
            }
            if (peek('.')) {
                pos++;
                int fracStart = pos;
                while (pos < s.length() && s.charAt(pos) >= '0' && s.charAt(pos) <= '9') {
                    pos++;
                }
                if (pos == fracStart) {
                    throw new AssertionError("Missing fractional digits at " + start);
                }
            }
            if (peek('e') || peek('E')) {
                pos++;
                if (peek('+') || peek('-')) {
                    pos++;
                }
                int expStart = pos;
                while (pos < s.length() && s.charAt(pos) >= '0' && s.charAt(pos) <= '9') {
                    pos++;
                }
                if (pos == expStart) {
                    throw new AssertionError("Missing exponent digits at " + start);
                }
            }
            return Double.valueOf(s.substring(start, pos));
        }

        boolean peek(char c) {
            return pos < s.length() && s.charAt(pos) == c;
        }

        void expect(char c) {
            if (!peek(c)) {
                throw new AssertionError("Expected '" + c + "' at " + pos);
            }
            pos++;
        }
    }

    private static void testStartupPhaseTimerScopeClosedAfterReset() {
        final AtomicLong clock = new AtomicLong(1_000L);
        VesselStartupAccel.StartupPhaseTimer timer = new VesselStartupAccel.StartupPhaseTimer(clock::get);
        VesselStartupAccel.StartupPhaseTimer.PhaseScope stale = timer.open("before_reset");
        clock.set(5_000L);
        timer.reset();
        clock.set(9_000L);
        stale.close();
        checkEq(Integer.valueOf(0), Integer.valueOf(timer.phaseCount()), "stale scope does not add phase after reset");
        checkEq(Long.valueOf(0L), Long.valueOf(timer.phaseNanos("before_reset")), "stale scope does not add duration");
        check(timer.formatJson().contains("\"active\":0"), "active count stays 0 after stale close");

        VesselStartupAccel.StartupPhaseTimer.PhaseScope fresh = timer.open("after_reset");
        clock.set(12_000L);
        check(timer.formatJson().contains("\"active\":1"), "active count is 1 for fresh scope");
        fresh.close();
        checkEq(Long.valueOf(3_000L), Long.valueOf(timer.phaseNanos("after_reset")), "fresh scope records 3000ns");
        check(timer.formatJson().contains("\"active\":0"), "active count returns to 0 after fresh close");
    }

    private static void testStartupPhaseTimerOpenAndResetSerializeClockSampling() throws Exception {
        // 1. open() holds lock while sampling clock, so reset() cannot overtake it after a 10 ns sample.
        final AtomicLong clock = new AtomicLong(0L);
        final CountDownLatch openInClock = new CountDownLatch(1);
        final CountDownLatch releaseOpen = new CountDownLatch(1);
        final CountDownLatch resetDone = new CountDownLatch(1);
        final AtomicBoolean openPausedOnce = new AtomicBoolean(false);
        final AtomicReference<PhaseScope> racedScope = new AtomicReference<PhaseScope>();
        final StartupPhaseTimer timer = new StartupPhaseTimer(new LongSupplier() {
            @Override
            public long getAsLong() {
                long sample = clock.get();
                if ("startup-timer-open".equals(Thread.currentThread().getName())
                    && openPausedOnce.compareAndSet(false, true)) {
                    openInClock.countDown();
                    try {
                        releaseOpen.await(5L, TimeUnit.SECONDS);
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                    }
                }
                return sample;
            }
        });
        Thread openThread = new Thread(new Runnable() {
            @Override
            public void run() {
                racedScope.set(timer.open("raced_before_reset"));
            }
        }, "startup-timer-open");
        Thread resetThread = new Thread(new Runnable() {
            @Override
            public void run() {
                try {
                    timer.reset();
                } finally {
                    resetDone.countDown();
                }
            }
        }, "startup-timer-reset");
        try {
            clock.set(10L);
            openThread.start();
            check(openInClock.await(3L, TimeUnit.SECONDS), "open entered nanoClock");
            clock.set(100L);
            resetThread.start();
            long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(3L);
            while (resetThread.getState() != Thread.State.BLOCKED
                && resetDone.getCount() > 0L
                && System.nanoTime() < deadline) {
                Thread.yield();
            }
            check(resetThread.getState() == Thread.State.BLOCKED, "reset blocks while open samples clock");
            check(resetDone.getCount() == 1L, "reset did not overtake open between clock sample and generation read");
            releaseOpen.countDown();
            openThread.join(3_000L);
            check(resetDone.await(3L, TimeUnit.SECONDS), "reset finished after open released");
            resetThread.join(3_000L);

            clock.set(110L);
            PhaseScope scope = racedScope.get();
            check(scope != null, "open returned scope");
            scope.close();
            checkEq(Integer.valueOf(0), Integer.valueOf(timer.phaseCount()), "pre-reset scope discarded after serialized reset");
            checkEq(Long.valueOf(0L), Long.valueOf(timer.phaseNanos("raced_before_reset")), "pre-reset scope recorded 0 ns");
            check(timer.formatJson().contains("\"active\":0"), "active count stays 0 after discarding pre-reset scope");
        } finally {
            releaseOpen.countDown();
            openThread.join(3_000L);
            resetThread.join(3_000L);
        }

        // 2. reset() holds lock while sampling origin, so open() waits and samples post-reset clock/generation.
        final AtomicLong clock2 = new AtomicLong(0L);
        final CountDownLatch resetInClock = new CountDownLatch(1);
        final CountDownLatch releaseReset = new CountDownLatch(1);
        final CountDownLatch open2Done = new CountDownLatch(1);
        final AtomicBoolean resetPausedOnce = new AtomicBoolean(false);
        final AtomicReference<PhaseScope> postScope = new AtomicReference<PhaseScope>();
        final StartupPhaseTimer timer2 = new StartupPhaseTimer(new LongSupplier() {
            @Override
            public long getAsLong() {
                long sample = clock2.get();
                if ("startup-timer-reset-2".equals(Thread.currentThread().getName())
                    && resetPausedOnce.compareAndSet(false, true)) {
                    resetInClock.countDown();
                    try {
                        releaseReset.await(5L, TimeUnit.SECONDS);
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                    }
                }
                return sample;
            }
        });
        Thread resetThread2 = new Thread(new Runnable() {
            @Override
            public void run() {
                timer2.reset();
            }
        }, "startup-timer-reset-2");
        Thread openThread2 = new Thread(new Runnable() {
            @Override
            public void run() {
                try {
                    postScope.set(timer2.open("after_serialized_reset"));
                } finally {
                    open2Done.countDown();
                }
            }
        }, "startup-timer-open-2");
        try {
            clock2.set(100L);
            resetThread2.start();
            check(resetInClock.await(3L, TimeUnit.SECONDS), "reset entered nanoClock");
            clock2.set(105L);
            openThread2.start();
            long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(3L);
            while (openThread2.getState() != Thread.State.BLOCKED
                && open2Done.getCount() > 0L
                && System.nanoTime() < deadline) {
                Thread.yield();
            }
            check(openThread2.getState() == Thread.State.BLOCKED, "open blocks while reset samples origin clock");
            check(open2Done.getCount() == 1L, "open did not complete before reset finished");
            releaseReset.countDown();
            resetThread2.join(3_000L);
            check(open2Done.await(3L, TimeUnit.SECONDS), "open finished after reset released");
            openThread2.join(3_000L);

            clock2.set(110L);
            PhaseScope scope2 = postScope.get();
            check(scope2 != null, "post-reset open returned scope");
            scope2.close();
            checkEq(Long.valueOf(5L), Long.valueOf(timer2.phaseNanos("after_serialized_reset")), "post-reset scope records 5 ns");
            checkEq(Long.valueOf(10L), Long.valueOf(timer2.wallNanos()), "wall time anchored at 100 ns reset origin");
        } finally {
            releaseReset.countDown();
            resetThread2.join(3_000L);
            openThread2.join(3_000L);
        }
    }

    private static void testStartupPhaseTimerNamedPhasesAndResetSerializeClockSampling() throws Exception {
        // 1. begin() holds lock while sampling clock, so reset() waits and clears the pre-reset phase.
        final AtomicLong clock1 = new AtomicLong(0L);
        final CountDownLatch beginInClock = new CountDownLatch(1);
        final CountDownLatch releaseBegin = new CountDownLatch(1);
        final CountDownLatch reset1Done = new CountDownLatch(1);
        final AtomicBoolean beginPausedOnce = new AtomicBoolean(false);
        final StartupPhaseTimer timer1 = new StartupPhaseTimer(new LongSupplier() {
            @Override
            public long getAsLong() {
                long sample = clock1.get();
                if ("startup-timer-begin-1".equals(Thread.currentThread().getName())
                    && beginPausedOnce.compareAndSet(false, true)) {
                    beginInClock.countDown();
                    try {
                        releaseBegin.await(5L, TimeUnit.SECONDS);
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                    }
                }
                return sample;
            }
        });
        Thread beginThread1 = new Thread(new Runnable() {
            @Override
            public void run() {
                timer1.begin("x");
            }
        }, "startup-timer-begin-1");
        Thread resetThread1 = new Thread(new Runnable() {
            @Override
            public void run() {
                try {
                    timer1.reset();
                } finally {
                    reset1Done.countDown();
                }
            }
        }, "startup-timer-reset-n1");
        try {
            clock1.set(10L);
            beginThread1.start();
            check(beginInClock.await(3L, TimeUnit.SECONDS), "begin entered nanoClock");
            clock1.set(100L);
            resetThread1.start();
            check(awaitBlocked(resetThread1, reset1Done, 3_000L), "reset blocks while begin samples clock");
            check(reset1Done.getCount() == 1L, "reset did not overtake begin after clock sample");
            releaseBegin.countDown();
            beginThread1.join(3_000L);
            check(!beginThread1.isAlive(), "begin thread exited after release");
            check(reset1Done.await(3L, TimeUnit.SECONDS), "reset finished after begin released");
            resetThread1.join(3_000L);

            checkEq(Integer.valueOf(0), Integer.valueOf(timer1.phaseCount()), "pre-reset begin cleared by reset");
            check(timer1.formatJson().contains("\"active\":0"), "active count is 0 after begin-then-reset");
            expectThrows(IllegalStateException.class, "pre-reset begin cannot be ended after reset", new Runnable() {
                @Override
                public void run() {
                    timer1.end("x");
                }
            });
        } finally {
            releaseBegin.countDown();
            beginThread1.join(3_000L);
            resetThread1.join(3_000L);
        }

        // 2. reset() holds lock while sampling origin, so begin() samples post-reset clock (105 -> 110 = 5 ns).
        final AtomicLong clock2 = new AtomicLong(0L);
        final CountDownLatch reset2InClock = new CountDownLatch(1);
        final CountDownLatch releaseReset2 = new CountDownLatch(1);
        final CountDownLatch begin2Done = new CountDownLatch(1);
        final AtomicBoolean reset2PausedOnce = new AtomicBoolean(false);
        final StartupPhaseTimer timer2 = new StartupPhaseTimer(new LongSupplier() {
            @Override
            public long getAsLong() {
                long sample = clock2.get();
                if ("startup-timer-reset-n2".equals(Thread.currentThread().getName())
                    && reset2PausedOnce.compareAndSet(false, true)) {
                    reset2InClock.countDown();
                    try {
                        releaseReset2.await(5L, TimeUnit.SECONDS);
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                    }
                }
                return sample;
            }
        });
        Thread resetThread2 = new Thread(new Runnable() {
            @Override
            public void run() {
                timer2.reset();
            }
        }, "startup-timer-reset-n2");
        Thread beginThread2 = new Thread(new Runnable() {
            @Override
            public void run() {
                try {
                    timer2.begin("x");
                } finally {
                    begin2Done.countDown();
                }
            }
        }, "startup-timer-begin-2");
        try {
            clock2.set(100L);
            resetThread2.start();
            check(reset2InClock.await(3L, TimeUnit.SECONDS), "reset entered nanoClock before begin");
            clock2.set(105L);
            beginThread2.start();
            check(awaitBlocked(beginThread2, begin2Done, 3_000L), "begin blocks while reset samples origin clock");
            check(begin2Done.getCount() == 1L, "begin did not finish before reset released");
            releaseReset2.countDown();
            resetThread2.join(3_000L);
            check(begin2Done.await(3L, TimeUnit.SECONDS), "begin finished after reset released");
            beginThread2.join(3_000L);

            clock2.set(110L);
            long dur = timer2.end("x");
            checkEq(Long.valueOf(5L), Long.valueOf(dur), "post-reset named phase measures 5 ns");
            checkEq(Long.valueOf(5L), Long.valueOf(timer2.phaseNanos("x")), "post-reset named phase stored 5 ns");
            checkEq(Long.valueOf(10L), Long.valueOf(timer2.wallNanos()), "wall time anchored at 100 ns reset origin");
        } finally {
            releaseReset2.countDown();
            resetThread2.join(3_000L);
            beginThread2.join(3_000L);
        }

        // 3. end() holds lock while sampling clock, so a delayed end finishes before reset and cannot remove a newer phase.
        final AtomicLong clock3 = new AtomicLong(10L);
        final CountDownLatch endInClock = new CountDownLatch(1);
        final CountDownLatch releaseEnd = new CountDownLatch(1);
        final CountDownLatch reset3Done = new CountDownLatch(1);
        final AtomicBoolean endPausedOnce = new AtomicBoolean(false);
        final AtomicLong endedDur = new AtomicLong(-1L);
        final StartupPhaseTimer timer3 = new StartupPhaseTimer(new LongSupplier() {
            @Override
            public long getAsLong() {
                long sample = clock3.get();
                if ("startup-timer-end-3".equals(Thread.currentThread().getName())
                    && endPausedOnce.compareAndSet(false, true)) {
                    endInClock.countDown();
                    try {
                        releaseEnd.await(5L, TimeUnit.SECONDS);
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                    }
                }
                return sample;
            }
        });
        timer3.begin("x");
        Thread endThread3 = new Thread(new Runnable() {
            @Override
            public void run() {
                endedDur.set(timer3.end("x"));
            }
        }, "startup-timer-end-3");
        Thread resetThread3 = new Thread(new Runnable() {
            @Override
            public void run() {
                try {
                    timer3.reset();
                } finally {
                    reset3Done.countDown();
                }
            }
        }, "startup-timer-reset-n3");
        try {
            clock3.set(20L);
            endThread3.start();
            check(endInClock.await(3L, TimeUnit.SECONDS), "end entered nanoClock");
            clock3.set(100L);
            resetThread3.start();
            check(awaitBlocked(resetThread3, reset3Done, 3_000L), "reset blocks while end samples clock");
            check(reset3Done.getCount() == 1L, "reset did not overtake end after clock sample");
            releaseEnd.countDown();
            endThread3.join(3_000L);
            check(!endThread3.isAlive(), "end thread exited after release");
            check(reset3Done.await(3L, TimeUnit.SECONDS), "reset finished after end released");
            resetThread3.join(3_000L);

            checkEq(Long.valueOf(10L), Long.valueOf(endedDur.get()), "pre-reset end recorded 10 ns before reset");
            checkEq(Integer.valueOf(0), Integer.valueOf(timer3.phaseCount()), "reset cleared pre-reset ended phase");
            clock3.set(105L);
            timer3.begin("x");
            clock3.set(110L);
            checkEq(Long.valueOf(5L), Long.valueOf(timer3.end("x")), "post-reset named phase stays intact and measures 5 ns");
        } finally {
            releaseEnd.countDown();
            endThread3.join(3_000L);
            resetThread3.join(3_000L);
        }

        // 4. reset() holds lock while sampling origin, so a concurrent end() waits and fails after reset clears the phase.
        final AtomicLong clock4 = new AtomicLong(10L);
        final CountDownLatch reset4InClock = new CountDownLatch(1);
        final CountDownLatch releaseReset4 = new CountDownLatch(1);
        final CountDownLatch end4Done = new CountDownLatch(1);
        final AtomicBoolean reset4PausedOnce = new AtomicBoolean(false);
        final AtomicReference<Throwable> end4Error = new AtomicReference<Throwable>();
        final StartupPhaseTimer timer4 = new StartupPhaseTimer(new LongSupplier() {
            @Override
            public long getAsLong() {
                long sample = clock4.get();
                if ("startup-timer-reset-n4".equals(Thread.currentThread().getName())
                    && reset4PausedOnce.compareAndSet(false, true)) {
                    reset4InClock.countDown();
                    try {
                        releaseReset4.await(5L, TimeUnit.SECONDS);
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                    }
                }
                return sample;
            }
        });
        timer4.begin("x");
        Thread resetThread4 = new Thread(new Runnable() {
            @Override
            public void run() {
                timer4.reset();
            }
        }, "startup-timer-reset-n4");
        Thread endThread4 = new Thread(new Runnable() {
            @Override
            public void run() {
                try {
                    timer4.end("x");
                } catch (IllegalStateException e) {
                    end4Error.set(e);
                } finally {
                    end4Done.countDown();
                }
            }
        }, "startup-timer-end-4");
        try {
            clock4.set(100L);
            resetThread4.start();
            check(reset4InClock.await(3L, TimeUnit.SECONDS), "reset entered nanoClock before end");
            clock4.set(105L);
            endThread4.start();
            check(awaitBlocked(endThread4, end4Done, 3_000L), "end blocks while reset samples origin clock");
            check(end4Done.getCount() == 1L, "end did not finish before reset released");
            releaseReset4.countDown();
            resetThread4.join(3_000L);
            check(end4Done.await(3L, TimeUnit.SECONDS), "end finished after reset released");
            endThread4.join(3_000L);

            check(end4Error.get() instanceof IllegalStateException, "end throws IllegalStateException after serialized reset");
            checkEq(Integer.valueOf(0), Integer.valueOf(timer4.phaseCount()), "no phase recorded when end runs after reset");
        } finally {
            releaseReset4.countDown();
            resetThread4.join(3_000L);
            endThread4.join(3_000L);
        }
    }

    private static boolean awaitBlocked(Thread thread, CountDownLatch done, long timeoutMs) {
        long deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(timeoutMs);
        while (done.getCount() > 0L && System.nanoTime() < deadline) {
            if (thread.getState() == Thread.State.BLOCKED) {
                return true;
            }
            Thread.yield();
        }
        return thread.getState() == Thread.State.BLOCKED;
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

    @SuppressWarnings("unchecked")
    private static <E extends Throwable> E expectThrows(Class<E> type, String msg, Runnable action) {
        try {
            action.run();
        } catch (Throwable t) {
            if (type.isInstance(t)) {
                passed++;
                return (E) t;
            }
            failed++;
            System.err.println("FAIL: " + msg + " (expected " + type.getName() + ", got " + t + ")");
            return null;
        }
        failed++;
        System.err.println("FAIL: " + msg + " (expected " + type.getName() + ", threw nothing)");
        return null;
    }
}
