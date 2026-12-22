package com.marrow.hostcore;

import com.marrow.hostcore.VesselAotRuntime.CompactStateSchema;
import com.marrow.hostcore.VesselAotRuntime.CompactStateTable;
import com.marrow.hostcore.VesselAotRuntime.LazyDfuHolder;
import com.marrow.hostcore.VesselAotRuntime.StartupDeduplicator;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedList;
import java.util.Objects;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.concurrent.atomic.AtomicReferenceArray;
import java.util.function.Supplier;

/**
 * Pure Java 8 verification suite for {@link VesselAotRuntime}.
 */
public final class VesselAotRuntimeTest {
    private static int passed;
    private static int failed;

    private VesselAotRuntimeTest() {}

    /** Entry point; exits with code {@code 0} when all checks pass, {@code 1} otherwise. */
    public static void main(String[] args) throws Exception {
        testCompactStateSchemasExhaustive();
        testCompactStateValidationAndCopies();
        testEstimatedBytesSaved();
        testStartupDeduplicatorLifecycle();
        testStartupDeduplicatorConcurrentIntArrays();
        testStartupDeduplicatorConcurrentObjects();
        testStartupDeduplicatorConcurrentEndReload();
        testLazyDfuHolderSingleInitUnderContention();
        testLazyDfuHolderEdgeCases();

        System.out.println(
            "[VesselAotRuntimeTest] passed=" + passed + " failed=" + failed
        );
        if (failed != 0) {
            System.exit(1);
        }
    }

    private static void testCompactStateSchemasExhaustive() {
        // 1,536-state 5-property schema (4 * 4 * 3 * 2 * 16 = 1,536).
        verifyExhaustive("extended-1536", new int[]{4, 4, 3, 2, 16}, 1536);
        // Vanilla redstone_wire schema (3^4 * 16 = 1,296).
        verifyExhaustive("redstone_wire-1296", new int[]{3, 3, 3, 3, 16}, 1296);
        // 48-state stairs-like schema (4 * 2 * 3 * 2 = 48).
        verifyExhaustive("stairs-48", new int[]{4, 2, 3, 2}, 48);
        // 80-state stairs schema (4 * 2 * 5 * 2 = 80).
        verifyExhaustive("stairs-80", new int[]{4, 2, 5, 2}, 80);
        // Single-property schema.
        verifyExhaustive("power-16", new int[]{16}, 16);
        // Cardinality-1 properties mixed with multi-valued ones.
        verifyExhaustive("unit-mixed-6", new int[]{1, 3, 1, 2, 1}, 6);
        // Single-property unit schema.
        verifyExhaustive("unit-1", new int[]{1}, 1);

        // Zero-property singleton block (e.g. stone).
        CompactStateSchema empty = new CompactStateSchema();
        checkEq(0, empty.propertyCount(), "empty propertyCount");
        checkEq(1, empty.stateCount(), "empty stateCount");
        checkEq(0, empty.indexOf(), "empty indexOf");
        check(Arrays.equals(new int[0], empty.decode(0)), "empty decode");
        Object stone = new Object();
        CompactStateTable stoneTable = new CompactStateTable(empty, new Object[]{stone});
        check(stoneTable.state(0) == stone, "empty state(0)");
        expectThrows(IndexOutOfBoundsException.class, "empty neighborIndex", () -> empty.neighborIndex(0, 0, 0));
        expectThrows(IndexOutOfBoundsException.class, "empty getNeighbor", () -> stoneTable.getNeighbor(0, 0, 0));
    }

    private static void verifyExhaustive(String label, int[] cards, int expectedStates) {
        CompactStateSchema schema = new CompactStateSchema(cards);
        checkEq(cards.length, schema.propertyCount(), label + " propertyCount");
        checkEq(expectedStates, schema.stateCount(), label + " stateCount");

        // Build brute-force row-major cartesian product tuples and lookup map via flat index.
        int[][] tuples = new int[expectedStates][cards.length];
        Object[] states = new Object[expectedStates];
        int[] cursor = new int[cards.length];
        for (int s = 0; s < expectedStates; s++) {
            tuples[s] = cursor.clone();
            states[s] = new FakeState(label, s, tuples[s]);
            for (int p = cards.length - 1; p >= 0; p--) {
                cursor[p]++;
                if (cursor[p] < cards[p]) {
                    break;
                }
                cursor[p] = 0;
            }
        }

        CompactStateTable table = new CompactStateTable(schema, states);
        check(table.schema() == schema, label + " table.schema");
        checkEq(expectedStates, table.stateCount(), label + " table.stateCount");
        checkEq(cards.length, table.propertyCount(), label + " table.propertyCount");

        // Precompute reference strides for brute-force expected index lookup.
        int[] refStrides = new int[cards.length];
        int stride = 1;
        for (int p = cards.length - 1; p >= 0; p--) {
            refStrides[p] = stride;
            stride *= cards[p];
        }
        check(Arrays.equals(refStrides, schema.strides()), label + " strides");
        check(Arrays.equals(cards, schema.cardinalities()), label + " cardinalities");

        int triplesChecked = 0;
        for (int s = 0; s < expectedStates; s++) {
            int[] base = tuples[s];
            if (!Arrays.equals(base, schema.decode(s))) {
                fail(label + " decode mismatch at state " + s);
                return;
            }
            if (schema.indexOf(base) != s) {
                fail(label + " indexOf mismatch at state " + s);
                return;
            }
            if (table.state(s) != states[s]) {
                fail(label + " state identity mismatch at " + s);
                return;
            }
            for (int p = 0; p < cards.length; p++) {
                if (schema.valueIndex(s, p) != base[p]) {
                    fail(label + " valueIndex mismatch at state=" + s + " prop=" + p);
                    return;
                }
                for (int v = 0; v < cards[p]; v++) {
                    int expectedIdx = 0;
                    for (int k = 0; k < cards.length; k++) {
                        int coord = (k == p) ? v : base[k];
                        expectedIdx += coord * refStrides[k];
                    }
                    int gotIdx = schema.neighborIndex(s, p, v);
                    int gotTableIdx = table.neighborIndex(s, p, v);
                    Object gotState = table.getNeighbor(s, p, v);
                    if (gotIdx != expectedIdx || gotTableIdx != expectedIdx || gotState != states[expectedIdx]) {
                        fail(
                            label + " triple mismatch (s=" + s + ", p=" + p + ", v=" + v
                                + "): expected=" + expectedIdx + " got=" + gotIdx + "/" + gotTableIdx
                        );
                        return;
                    }
                    triplesChecked++;
                }
            }
        }
        int sumCards = 0;
        for (int c : cards) {
            sumCards += c;
        }
        checkEq(expectedStates * sumCards, triplesChecked, label + " all triples checked");
    }

    private static void testCompactStateValidationAndCopies() {
        expectThrows(NullPointerException.class, "null cards", () -> new CompactStateSchema((int[]) null));
        expectThrows(IllegalArgumentException.class, "zero card", () -> new CompactStateSchema(2, 0, 3));
        expectThrows(IllegalArgumentException.class, "neg card", () -> new CompactStateSchema(2, -1));
        expectThrows(IllegalArgumentException.class, "overflow cards", () -> new CompactStateSchema(65536, 65536));

        int[] inputCards = {3, 4};
        CompactStateSchema schema = new CompactStateSchema(inputCards);
        inputCards[0] = 99;
        checkEq(3, schema.cardinality(0), "input cards copied");
        checkEq(4, schema.stride(0), "stride(0)");
        checkEq(1, schema.stride(1), "stride(1)");

        int[] exportedCards = schema.cardinalities();
        exportedCards[1] = 77;
        checkEq(4, schema.cardinality(1), "exported cards copied");
        int[] exportedStrides = schema.strides();
        exportedStrides[0] = 77;
        checkEq(4, schema.stride(0), "exported strides copied");

        CompactStateSchema same = new CompactStateSchema(3, 4);
        CompactStateSchema diff = new CompactStateSchema(4, 3);
        check(schema.equals(same), "schema equals same");
        checkEq(schema.hashCode(), same.hashCode(), "schema hashCode same");
        check(!schema.equals(diff), "schema not equals diff");
        check(schema.toString().contains("stateCount=12"), "schema toString");

        Object[] inputStates = new Object[12];
        for (int i = 0; i < inputStates.length; i++) {
            inputStates[i] = "s" + i;
        }
        CompactStateTable table = new CompactStateTable(schema, inputStates);
        Object original5 = inputStates[5];
        inputStates[5] = "mutated";
        check(table.state(5) == original5, "input states copied");

        expectThrows(NullPointerException.class, "null schema", () -> new CompactStateTable(null, inputStates));
        expectThrows(NullPointerException.class, "null states", () -> new CompactStateTable(schema, null));
        expectThrows(IllegalArgumentException.class, "short states", () -> new CompactStateTable(schema, new Object[11]));
        Object[] withNull = inputStates.clone();
        withNull[7] = null;
        expectThrows(NullPointerException.class, "null slot in states", () -> new CompactStateTable(schema, withNull));

        // Bounds checks.
        expectThrows(IndexOutOfBoundsException.class, "stateIndex -1", () -> schema.neighborIndex(-1, 0, 0));
        expectThrows(IndexOutOfBoundsException.class, "stateIndex 12", () -> schema.neighborIndex(12, 0, 0));
        expectThrows(IndexOutOfBoundsException.class, "propIndex -1", () -> schema.neighborIndex(0, -1, 0));
        expectThrows(IndexOutOfBoundsException.class, "propIndex 2", () -> schema.neighborIndex(0, 2, 0));
        expectThrows(IndexOutOfBoundsException.class, "newValue -1", () -> schema.neighborIndex(0, 0, -1));
        expectThrows(IndexOutOfBoundsException.class, "newValue 3", () -> schema.neighborIndex(0, 0, 3));
        expectThrows(IndexOutOfBoundsException.class, "getNeighbor OOB", () -> table.getNeighbor(0, 1, 4));
        expectThrows(IndexOutOfBoundsException.class, "state OOB", () -> table.state(12));
        expectThrows(IndexOutOfBoundsException.class, "valueIndex OOB", () -> schema.valueIndex(12, 0));
        expectThrows(IndexOutOfBoundsException.class, "cardinality OOB", () -> schema.cardinality(2));
        expectThrows(IndexOutOfBoundsException.class, "stride OOB", () -> schema.stride(-1));
        expectThrows(IndexOutOfBoundsException.class, "decode OOB", () -> schema.decode(-1));
        expectThrows(NullPointerException.class, "indexOf null", () -> schema.indexOf((int[]) null));
        expectThrows(IllegalArgumentException.class, "indexOf short", () -> schema.indexOf(1));
        expectThrows(IndexOutOfBoundsException.class, "indexOf val OOB", () -> schema.indexOf(1, 4));
    }

    private static void testEstimatedBytesSaved() {
        expectThrows(IllegalArgumentException.class, "neg states", () -> CompactStateTable.estimatedBytesSaved(-1, 2));
        expectThrows(IllegalArgumentException.class, "neg props", () -> CompactStateTable.estimatedBytesSaved(2, -1));

        checkEq(0L, CompactStateTable.estimatedBytesSaved(0, 0), "zero states");
        checkEq(0L, CompactStateTable.estimatedBytesSaved(0, 5), "zero states with props");
        check(CompactStateTable.estimatedBytesSaved(1, 0) < 0L, "single state 0 props honest negative");
        check(CompactStateTable.estimatedBytesSaved(1, 1) < 0L, "single state 1 prop honest negative");
        check(CompactStateTable.estimatedBytesSaved(4, 0) < 0L, "0 props honest negative");

        long boolSaved = CompactStateTable.estimatedBytesSaved(2, 1);
        long stairsSaved = CompactStateTable.estimatedBytesSaved(48, 4);
        long wireSaved = CompactStateTable.estimatedBytesSaved(1296, 5);
        long extSaved = CompactStateTable.estimatedBytesSaved(1536, 5);

        check(boolSaved > 0L, "2-state 1-prop saves bytes");
        check(stairsSaved > boolSaved, "48-state stairs saves more than 2-state");
        check(wireSaved > 500_000L, "1296-state redstone_wire saves > 500 KB conservatively");
        check(extSaved > wireSaved, "1536-state saves more than 1296-state");

        // Exact lower-bound check for redstone_wire (1296, 5): minDistinctColumns = 5.
        // per-state vanilla = 40 + (16+40) + (16+40) + (24+56) + (24+56) + 40 + 5*40 = 552 B.
        // compact = 24 + 40 + 40 + 24 + 5200 + 5184 = 10512 B.
        checkEq(1296L * 552L - 10512L, wireSaved, "redstone_wire exact conservative estimate");

        // Saturation check against extreme inputs (no overflow wraparound).
        check(
            CompactStateTable.estimatedBytesSaved(Integer.MAX_VALUE, Integer.MAX_VALUE) > 0L,
            "extreme inputs saturate positively"
        );
    }

    private static void testStartupDeduplicatorLifecycle() {
        StartupDeduplicator dedup = new StartupDeduplicator();
        check(!dedup.isReloadActive(), "initially inactive");
        checkEq(0L, dedup.retainedEntryCount(), "initially 0 retained");
        checkEq(0L, dedup.internedCount(), "initially 0 interned");
        checkEq(0L, dedup.dedupHits(), "initially 0 hits");
        checkEq(0L, dedup.bytesSaved(), "initially 0 saved");

        // Outside reload: pass-through untouched.
        int[] q1 = makeQuad(7);
        int[] q2 = makeQuad(7);
        check(dedup.internIntArray(q1) == q1, "inactive int[] q1 untouched");
        check(dedup.internIntArray(q2) == q2, "inactive int[] q2 untouched");
        check(dedup.internIntArray(null) == null, "inactive null int[]");
        String s1 = new String("minecraft:block/stone");
        String s2 = new String("minecraft:block/stone");
        check(dedup.internObject(s1) == s1, "inactive obj s1 untouched");
        check(dedup.internObject(s2) == s2, "inactive obj s2 untouched");
        check(dedup.internObject(null) == null, "inactive null obj");
        checkEq(0L, dedup.internedCount(), "inactive counters unchanged");
        checkEq(0L, dedup.dedupHits(), "inactive hits unchanged");
        checkEq(0L, dedup.bytesSaved(), "inactive saved unchanged");

        // Active reload.
        dedup.beginReload();
        check(dedup.isReloadActive(), "active after beginReload");
        check(dedup.internIntArray(null) == null, "active null int[]");
        check(dedup.internObject(null) == null, "active null obj");

        check(dedup.internIntArray(q1) == q1, "first insert returns q1");
        check(dedup.internIntArray(q2) == q1, "duplicate returns canonical q1");
        // Re-interning the exact same instance counts as a hit, not extra bytes saved.
        check(dedup.internIntArray(q1) == q1, "same instance returns q1");
        int[] q3 = makeQuad(8);
        check(dedup.internIntArray(q3) == q3, "distinct quad inserted");
        int[] qBitFlip = makeQuad(7);
        qBitFlip[15] ^= 1;
        check(dedup.internIntArray(qBitFlip) == qBitFlip, "1-bit flipped quad stays distinct");
        check(dedup.internIntArray(qBitFlip) != q1, "1-bit flipped quad != q1");
        int[] e1 = new int[0];
        int[] e2 = new int[0];
        check(dedup.internIntArray(e1) == e1, "empty array inserted");
        check(dedup.internIntArray(e2) == e1, "empty array deduped");

        // Object interning + String + incompatible equal subclass guard.
        check(dedup.internObject(s1) == s1, "string inserted");
        check(dedup.internObject(s2) == s1, "string deduped");
        FakeShape shape1 = new FakeShape(0, 0, 0, 16, 16, 16);
        FakeShape shape2 = new FakeShape(0, 0, 0, 16, 16, 16);
        check(dedup.internObject(shape1) == shape1, "shape inserted");
        check(dedup.internObject(shape2) == shape1, "shape deduped");

        ArrayList<String> arrList = new ArrayList<String>();
        arrList.add("a");
        LinkedList<String> linkedList = new LinkedList<String>();
        linkedList.add("a");
        check(arrList.equals(linkedList), "lists compare equal");
        ArrayList<String> canonArr = dedup.internObject(arrList);
        LinkedList<String> canonLinked = dedup.internObject(linkedList);
        check(canonArr == arrList, "arrayList interned");
        check(canonLinked == linkedList, "linkedList not cast to arrayList");

        // Unique: q1, q3, qBitFlip, e1, s1, shape1, arrList = 7.
        // Hits: q2, q1(same), qBitFlip(same), e2, s2, shape2 = 6.
        checkEq(7L, dedup.internedCount(), "single-thread internedCount");
        checkEq(6L, dedup.dedupHits(), "single-thread dedupHits");
        checkEq(7L, dedup.retainedEntryCount(), "single-thread retainedEntryCount");
        long expectedStringBytes = 24L + VesselAotRuntime.align8(16L + s1.length());
        long expectedSaved = 144L + 16L + expectedStringBytes + 16L;
        checkEq(expectedSaved, dedup.bytesSaved(), "single-thread bytesSaved");

        // End reload drops retained maps to 0 while preserving counters.
        dedup.endReload();
        check(!dedup.isReloadActive(), "inactive after endReload");
        checkEq(0L, dedup.retainedEntryCount(), "0 retained after endReload");
        checkEq(7L, dedup.internedCount(), "internedCount preserved after endReload");
        checkEq(6L, dedup.dedupHits(), "dedupHits preserved after endReload");
        checkEq(expectedSaved, dedup.bytesSaved(), "bytesSaved preserved after endReload");

        // Idempotent endReload.
        dedup.endReload();
        checkEq(0L, dedup.retainedEntryCount(), "idempotent endReload");

        // After endReload, new equal arrays are untouched and a new reload starts fresh.
        int[] q4 = makeQuad(7);
        check(dedup.internIntArray(q4) == q4, "post-reload bypass");
        dedup.beginReload();
        int[] q5 = makeQuad(7);
        check(dedup.internIntArray(q5) == q5, "fresh reload does not retain old q1");
        checkEq(1L, dedup.retainedEntryCount(), "fresh reload has 1 entry");
        dedup.endReload();
        checkEq(0L, dedup.retainedEntryCount(), "second endReload drops to 0");

        dedup.resetCounters();
        checkEq(0L, dedup.internedCount(), "reset internedCount");
        checkEq(0L, dedup.dedupHits(), "reset dedupHits");
        checkEq(0L, dedup.bytesSaved(), "reset bytesSaved");
    }

    private static void testStartupDeduplicatorConcurrentIntArrays() throws Exception {
        final int threads = 4;
        final int uniqueQuads = 256;
        final int copiesPerThread = 8;
        final StartupDeduplicator dedup = new StartupDeduplicator();
        dedup.beginReload();

        final CountDownLatch ready = new CountDownLatch(threads);
        final CountDownLatch start = new CountDownLatch(1);
        final AtomicReference<Throwable> failure = new AtomicReference<Throwable>();
        final int[][][] results = new int[threads][uniqueQuads * copiesPerThread][];
        Thread[] workers = new Thread[threads];

        for (int t = 0; t < threads; t++) {
            final int tid = t;
            workers[t] = new Thread(() -> {
                ready.countDown();
                try {
                    if (!start.await(10L, TimeUnit.SECONDS)) {
                        failure.compareAndSet(null, new AssertionError("worker start timeout"));
                        return;
                    }
                    int idx = 0;
                    for (int c = 0; c < copiesPerThread; c++) {
                        for (int q = 0; q < uniqueQuads; q++) {
                            results[tid][idx++] = dedup.internIntArray(makeQuad(q));
                        }
                    }
                } catch (Throwable err) {
                    failure.compareAndSet(null, err);
                }
            }, "dedup-quad-" + tid);
            workers[t].start();
        }

        check(ready.await(10L, TimeUnit.SECONDS), "quad workers ready");
        start.countDown();
        for (Thread w : workers) {
            w.join(10_000L);
            check(!w.isAlive(), "quad worker joined");
        }
        if (failure.get() != null) {
            fail("quad worker threw: " + failure.get());
            return;
        }

        for (int q = 0; q < uniqueQuads; q++) {
            int[] canonical = results[0][q];
            int[] expected = makeQuad(q);
            if (!Arrays.equals(expected, canonical)) {
                fail("quad content corrupted for pattern " + q);
                return;
            }
            for (int t = 0; t < threads; t++) {
                for (int c = 0; c < copiesPerThread; c++) {
                    if (results[t][c * uniqueQuads + q] != canonical) {
                        fail("quad not canonical for t=" + t + " c=" + c + " q=" + q);
                        return;
                    }
                }
            }
        }
        long totalCalls = (long) threads * uniqueQuads * copiesPerThread;
        long expectedHits = totalCalls - uniqueQuads;
        checkEq((long) uniqueQuads, dedup.internedCount(), "concurrent quad internedCount");
        checkEq(expectedHits, dedup.dedupHits(), "concurrent quad dedupHits");
        checkEq(expectedHits * 144L, dedup.bytesSaved(), "concurrent quad bytesSaved");
        checkEq((long) uniqueQuads, dedup.retainedEntryCount(), "concurrent quad retained before endReload");

        dedup.endReload();
        checkEq(0L, dedup.retainedEntryCount(), "concurrent quad retained 0 after endReload");
    }

    private static void testStartupDeduplicatorConcurrentObjects() throws Exception {
        final int threads = 4;
        final int uniqueItems = 128;
        final int copiesPerThread = 6;
        final StartupDeduplicator dedup = new StartupDeduplicator();
        dedup.beginReload();

        final CountDownLatch ready = new CountDownLatch(threads);
        final CountDownLatch start = new CountDownLatch(1);
        final AtomicReference<Throwable> failure = new AtomicReference<Throwable>();
        final String[][] flat = new String[threads][uniqueItems * copiesPerThread];
        Thread[] workers = new Thread[threads];
        for (int t = 0; t < threads; t++) {
            final int tid = t;
            workers[t] = new Thread(() -> {
                ready.countDown();
                try {
                    if (!start.await(10L, TimeUnit.SECONDS)) {
                        failure.compareAndSet(null, new AssertionError("obj worker timeout"));
                        return;
                    }
                    int idx = 0;
                    for (int c = 0; c < copiesPerThread; c++) {
                        for (int i = 0; i < uniqueItems; i++) {
                            String fresh = new String(("marrow:model/quad_" + i).toCharArray());
                            flat[tid][idx++] = dedup.internObject(fresh);
                        }
                    }
                } catch (Throwable err) {
                    failure.compareAndSet(null, err);
                }
            }, "dedup-obj-" + tid);
            workers[t].start();
        }
        check(ready.await(10L, TimeUnit.SECONDS), "obj workers ready");
        start.countDown();
        for (Thread w : workers) {
            w.join(10_000L);
            check(!w.isAlive(), "obj worker joined");
        }
        if (failure.get() != null) {
            fail("obj worker threw: " + failure.get());
            return;
        }
        for (int i = 0; i < uniqueItems; i++) {
            String canonical = flat[0][i];
            for (int t = 0; t < threads; t++) {
                for (int c = 0; c < copiesPerThread; c++) {
                    if (flat[t][c * uniqueItems + i] != canonical) {
                        fail("string not canonical at t=" + t + " c=" + c + " i=" + i);
                        return;
                    }
                }
            }
        }
        long totalCalls = (long) threads * uniqueItems * copiesPerThread;
        checkEq((long) uniqueItems, dedup.internedCount(), "concurrent obj internedCount");
        checkEq(totalCalls - uniqueItems, dedup.dedupHits(), "concurrent obj dedupHits");
        check(dedup.bytesSaved() > 0L, "concurrent obj bytesSaved > 0");
        dedup.endReload();
        checkEq(0L, dedup.retainedEntryCount(), "concurrent obj retained 0 after endReload");
    }

    private static void testStartupDeduplicatorConcurrentEndReload() throws Exception {
        final StartupDeduplicator dedup = new StartupDeduplicator();
        final int threads = 4;
        final CountDownLatch ready = new CountDownLatch(threads);
        final CountDownLatch start = new CountDownLatch(1);
        final AtomicReference<Throwable> failure = new AtomicReference<Throwable>();
        Thread[] workers = new Thread[threads];
        dedup.beginReload();
        for (int t = 0; t < threads; t++) {
            final int tid = t;
            workers[t] = new Thread(() -> {
                ready.countDown();
                try {
                    if (!start.await(10L, TimeUnit.SECONDS)) {
                        failure.compareAndSet(null, new AssertionError("race worker timeout"));
                        return;
                    }
                    for (int i = 0; i < 1000; i++) {
                        int[] q = makeQuad(i & 31);
                        int[] out = dedup.internIntArray(q);
                        if (!Arrays.equals(q, out)) {
                            failure.compareAndSet(null, new AssertionError("corrupt quad during endReload race"));
                            return;
                        }
                        if (tid == 0 && (i & 63) == 0) {
                            dedup.endReload();
                            dedup.beginReload();
                        }
                    }
                } catch (Throwable err) {
                    failure.compareAndSet(null, err);
                }
            }, "dedup-race-" + tid);
            workers[t].start();
        }
        check(ready.await(10L, TimeUnit.SECONDS), "race workers ready");
        start.countDown();
        for (Thread w : workers) {
            w.join(10_000L);
            check(!w.isAlive(), "race worker joined");
        }
        check(failure.get() == null, "no error during concurrent endReload: " + failure.get());
        dedup.endReload();
        checkEq(0L, dedup.retainedEntryCount(), "race test ends with 0 retained entries");
    }

    private static void testLazyDfuHolderSingleInitUnderContention() throws Exception {
        final int threads = 8;
        final int rounds = 12;
        for (int round = 0; round < rounds; round++) {
            final int r = round;
            final AtomicInteger calls = new AtomicInteger();
            final LazyDfuHolder<Object> holder = new LazyDfuHolder<Object>(() -> {
                calls.incrementAndGet();
                if (r == 0) {
                    try {
                        Thread.sleep(15L);
                    } catch (InterruptedException ie) {
                        Thread.currentThread().interrupt();
                        throw new IllegalStateException("interrupted during init", ie);
                    }
                }
                return new Object();
            });
            check(!holder.isInitialized(), "round " + r + " initially uninitialized");
            check(holder.getIfInitialized() == null, "round " + r + " getIfInitialized null");

            final CountDownLatch ready = new CountDownLatch(threads);
            final CountDownLatch start = new CountDownLatch(1);
            final AtomicReferenceArray<Object> seen = new AtomicReferenceArray<Object>(threads);
            final AtomicReference<Throwable> failure = new AtomicReference<Throwable>();
            Thread[] workers = new Thread[threads];
            for (int t = 0; t < threads; t++) {
                final int tid = t;
                workers[t] = new Thread(() -> {
                    ready.countDown();
                    try {
                        if (!start.await(10L, TimeUnit.SECONDS)) {
                            failure.compareAndSet(null, new AssertionError("dfu worker timeout"));
                            return;
                        }
                        seen.set(tid, holder.get());
                    } catch (Throwable err) {
                        failure.compareAndSet(null, err);
                    }
                }, "dfu-" + r + "-" + tid);
                workers[t].start();
            }
            if (!ready.await(10L, TimeUnit.SECONDS)) {
                fail("round " + r + " workers not ready");
                return;
            }
            start.countDown();
            for (Thread w : workers) {
                w.join(10_000L);
                if (w.isAlive()) {
                    fail("round " + r + " worker stuck");
                    return;
                }
            }
            if (failure.get() != null) {
                fail("round " + r + " worker threw: " + failure.get());
                return;
            }
            Object canonical = seen.get(0);
            if (canonical == null) {
                fail("round " + r + " null result");
                return;
            }
            for (int t = 1; t < threads; t++) {
                if (seen.get(t) != canonical) {
                    fail("round " + r + " thread " + t + " saw distinct instance");
                    return;
                }
            }
            checkEq(1, calls.get(), "round " + r + " supplier invoked once");
            check(holder.isInitialized(), "round " + r + " initialized");
            check(holder.getIfInitialized() == canonical, "round " + r + " getIfInitialized matches");
            check(holder.get() == canonical, "round " + r + " fast-path get matches");
            checkEq(1, calls.get(), "round " + r + " fast-path does not re-invoke supplier");
        }
    }

    private static void testLazyDfuHolderEdgeCases() {
        expectThrows(NullPointerException.class, "null supplier", () -> new LazyDfuHolder<Object>(null));

        // Supplier failure propagates and leaves holder uninitialized for retry.
        final AtomicInteger attempts = new AtomicInteger();
        LazyDfuHolder<String> flaky = new LazyDfuHolder<String>(() -> {
            int n = attempts.incrementAndGet();
            if (n == 1) {
                throw new IllegalStateException("boom");
            }
            return "recovered-" + n;
        });
        expectThrows(IllegalStateException.class, "flaky first call", flaky::get);
        check(!flaky.isInitialized(), "flaky still uninitialized");
        checkEq("recovered-2", flaky.get(), "flaky retry succeeds");
        checkEq("recovered-2", flaky.get(), "flaky cached after retry");
        checkEq(2, attempts.get(), "flaky exact attempts");

        // Null-returning supplier throws and leaves holder uninitialized.
        final AtomicInteger nullAttempts = new AtomicInteger();
        LazyDfuHolder<String> nullable = new LazyDfuHolder<String>(() ->
            nullAttempts.incrementAndGet() == 1 ? null : "non-null"
        );
        expectThrows(NullPointerException.class, "null-returning supplier", nullable::get);
        check(!nullable.isInitialized(), "null-returning stays uninitialized");
        checkEq("non-null", nullable.get(), "null-returning recovers");

        // Recursive initialization rejected cleanly.
        final AtomicReference<LazyDfuHolder<String>> ref = new AtomicReference<LazyDfuHolder<String>>();
        Supplier<String> recursiveSupplier = () -> ref.get().get();
        LazyDfuHolder<String> recursive = new LazyDfuHolder<String>(recursiveSupplier);
        ref.set(recursive);
        expectThrows(IllegalStateException.class, "recursive init", recursive::get);
        check(!recursive.isInitialized(), "recursive stays uninitialized");
    }

    private static int[] makeQuad(int seed) {
        int[] quad = new int[32];
        for (int i = 0; i < quad.length; i++) {
            quad[i] = (seed * 0x9E3779B9) ^ (i * 0x85EBCA6B) ^ (seed + i);
        }
        return quad;
    }

    private static final class FakeState {
        final String label;
        final int index;
        final int[] coords;

        FakeState(String label, int index, int[] coords) {
            this.label = label;
            this.index = index;
            this.coords = coords;
        }

        @Override
        public String toString() {
            return label + "#" + index + Arrays.toString(coords);
        }
    }

    private static final class FakeShape {
        final int x0;
        final int y0;
        final int z0;
        final int x1;
        final int y1;
        final int z1;

        FakeShape(int x0, int y0, int z0, int x1, int y1, int z1) {
            this.x0 = x0;
            this.y0 = y0;
            this.z0 = z0;
            this.x1 = x1;
            this.y1 = y1;
            this.z1 = z1;
        }

        @Override
        public int hashCode() {
            return Objects.hash(x0, y0, z0, x1, y1, z1);
        }

        @Override
        public boolean equals(Object o) {
            if (!(o instanceof FakeShape)) {
                return false;
            }
            FakeShape other = (FakeShape) o;
            return x0 == other.x0 && y0 == other.y0 && z0 == other.z0
                && x1 == other.x1 && y1 == other.y1 && z1 == other.z1;
        }
    }

    private interface Action {
        void run();
    }

    private static void expectThrows(Class<? extends Throwable> expected, String label, Action action) {
        try {
            action.run();
            fail(label + ": expected " + expected.getSimpleName() + ", got success");
        } catch (Throwable t) {
            if (expected.isInstance(t)) {
                passed++;
            } else {
                fail(label + ": expected " + expected.getSimpleName() + ", got " + t);
            }
        }
    }

    private static void check(boolean cond, String label) {
        if (cond) {
            passed++;
        } else {
            fail(label);
        }
    }

    private static void checkEq(Object expected, Object actual, String label) {
        if (Objects.equals(expected, actual)) {
            passed++;
        } else {
            fail(label + ": expected=" + expected + " actual=" + actual);
        }
    }

    private static void fail(String msg) {
        failed++;
        System.err.println("[FAIL] " + msg);
    }
}
