package com.marrow.hostcore;

import com.marrow.bridge.MarrowBridge;
import com.marrow.bridge.VesselRuntime;
import com.marrow.bridge.VesselRuntime.HotLoopGateAdapter;
import com.marrow.bridge.VesselRuntime.RenderGateAdapter;
import com.marrow.bridge.VesselRuntime.RendererCacheAdapter;
import com.marrow.bridge.VesselRuntime.RendererCacheEntry;
import com.marrow.bridge.VesselRuntime.SectionTaskCompletionListener;
import com.marrow.bridge.VesselRuntime.SharedStateMatrix;
import com.marrow.bridge.VesselRuntime.StateFieldBinder;
import com.marrow.bridge.VesselRuntime.StructuralKeyExtractor;
import com.marrow.bridge.VesselRuntime.TerrainDrawHandler;
import java.io.ByteArrayOutputStream;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.lang.ref.ReferenceQueue;
import java.lang.ref.WeakReference;
import java.lang.reflect.Constructor;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.BitSet;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.BiConsumer;
import java.util.concurrent.atomic.AtomicReferenceArray;
import java.util.function.Supplier;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Pure Java 8 verification suite for {@link VesselRuntime}.
 *
 * <p>Validates exact JVM descriptors against {@code packages/core/patch/spec.blood}, classfile
 * major version 52 and absence of reflection/FFM/Unsafe references, exhaustive
 * {@link SharedStateMatrix} indexing, 4-thread concurrent quad/shape deduplication and
 * {@code endReload()} zero-retention, lazy {@code DataFixers} initialization and deferred
 * optimization, renderer epoch invalidation (including cached {@code null} renderers), and
 * {@code onTerrainDraw} head-veto delegates.
 */
public final class VesselRuntimeTest {
    private static final Pattern FIELD_STR = Pattern.compile(
        "\\b(owner_mojang|member_mojang|desc_mojang|helper_class|helper_method|helper_desc)\\s*:\\s*r?\"([^\"]*)\""
    );

    private static int passed;
    private static int failed;

    private VesselRuntimeTest() {}

    /** Entry point; exits with code {@code 0} when all checks pass, {@code 1} otherwise. */
    public static void main(String[] args) throws Exception {
        testDefaultHooksNonNullAndInstall();
        testSpecBloodDescriptorsExact();
        testClassfileConstraints();
        testBootShapePoolLifecycle();
        testSharedStateMatrixExhaustive();
        testSharedStateMatrixFromStateMapAndFallback();
        testSharedStateMatrixValidationAndCopies();
        testInstallCompactNeighboursAndMatrix();
        testDefaultStateFieldBinderZeroWeakKeyFallback();
        testDeduplicationLifecycleAndZeroRetention();
        testDefaultQuadDedup10kAndVertexInterning();
        testDefaultShapeDedup10kAndCleanup();
        testDeduplicationConcurrent4Threads();
        testDeduplicationConcurrentReloadRace();
        testLazyDataFixerAndDeferOptimize();
        testRendererEpochAndCaching();
        testDefaultRendererCacheZeroWeakKeyFallback();
        testGetEntityAndBlockEntityRendererCached();
        testRegisterRendererMemberNames();
        testStateFallbackCacheGcAndShapeBufferTrim();
        testOnTerrainDrawDelegates();
        testRenderGateAdapterLifecycle();
        testHotLoopGateAdapterLifecycle();
        testSectionTaskCompletionListenerLifecycle();
        testSectionTaskReturnCancellationIsolation();
        testNullRendererSentinelContract();
        testRendererCacheMapIdentityAndStaleWriterRace();
        testCustomRendererCacheAdapterWeakMapReference();
        testLazyDataFixerStaleSupplierAcrossReset();
        testResetRestoresDefaultsAndClearsState();

        System.out.println("[VesselRuntimeTest] passed=" + passed + " failed=" + failed);
        if (failed != 0) {
            System.exit(1);
        }
    }

    private static void testSpecBloodDescriptorsExact() throws IOException {
        Path specPath = locateSpecBlood();
        check(specPath != null && Files.isRegularFile(specPath), "locate packages/core/patch/spec.blood");
        if (specPath == null) {
            return;
        }
        String src = new String(Files.readAllBytes(specPath), StandardCharsets.UTF_8);
        String fnBody = extractFunctionBody(src, "pub fn vessel_aot_patch_set()");
        check(fnBody != null, "found vessel_aot_patch_set() body in spec.blood");
        if (fnBody == null) {
            return;
        }
        List<Map<String, String>> targets = extractPatchTargets(fnBody);
        checkEq(Integer.valueOf(34), Integer.valueOf(targets.size()), "vessel_aot_patch_set() target count");

        Set<String> vesselMethods = collectPublicStaticDescriptors(VesselRuntime.class);
        int vesselCount = 0;
        int terrainCount = 0;
        for (int i = 0; i < targets.size(); i++) {
            Map<String, String> t = targets.get(i);
            String cls = t.get("helper_class");
            String name = t.get("helper_method");
            String desc = t.get("helper_desc");
            String key = name + desc;
            if ("com/marrow/bridge/VesselRuntime".equals(cls)) {
                vesselCount++;
                check(
                    vesselMethods.contains(key),
                    "VesselRuntime has exact public static " + key
                        + " (for " + t.get("owner_mojang") + "." + t.get("member_mojang") + ")"
                );
            } else if ("com/marrow/bridge/MarrowBridge".equals(cls) && "onTerrainDraw".equals(name)) {
                terrainCount++;
                check(
                    vesselMethods.contains(key),
                    "VesselRuntime delegate matches MarrowBridge." + key
                );
            } else {
                fail("Unexpected helper_class in vessel_aot_patch_set(): " + cls + "." + key);
            }
        }
        checkEq(Integer.valueOf(32), Integer.valueOf(vesselCount), "32 VesselRuntime targets in spec.blood");
        checkEq(Integer.valueOf(2), Integer.valueOf(terrainCount), "2 onTerrainDraw targets in spec.blood");

        // Verify companion Track 5A and bootstrap API descriptors.
        String[] requiredExtras = new String[] {
            "installCompactNeighbours(Ljava/lang/Object;Ljava/util/Map;Ljava/util/Map;)V",
            "installCompactNeighborMatrix(Ljava/lang/Object;Ljava/lang/Object;[[Ljava/lang/Object;)V",
            "lookupNeighbour(Ljava/lang/Object;ILjava/lang/Object;Ljava/lang/Object;)Ljava/lang/Object;",
            "lookupNeighborMatrix(Ljava/lang/Object;III)Ljava/lang/Object;",
            "dedupQuad([I)[I",
            "dedupShape(Ljava/lang/Object;)Ljava/lang/Object;",
            "beginReload()V",
            "endReload()V",
            "deferDataFixerOptimize(Ljava/util/Set;)Ljava/util/concurrent/CompletableFuture;",
            "getOrCreateLazy(Ljava/util/function/Supplier;)Ljava/lang/Object;",
            "currentRendererEpoch()I",
            "bumpRendererEpoch()I",
            "cacheEntityRenderer(Ljava/lang/Object;Ljava/lang/Object;I)Ljava/lang/Object;",
            "cacheBlockEntityRenderer(Ljava/lang/Object;Ljava/lang/Object;I)Ljava/lang/Object;"
        };
        for (int i = 0; i < requiredExtras.length; i++) {
            check(vesselMethods.contains(requiredExtras[i]), "VesselRuntime has " + requiredExtras[i]);
        }
        checkEq(Long.valueOf(1L << 41), Long.valueOf(VesselRuntime.HOOK_TERRAIN_DRAW), "HOOK_TERRAIN_DRAW bit");
    }

    private static void testClassfileConstraints() throws Exception {
        byte[] bytes = readClassBytes(VesselRuntime.class);
        check(bytes != null && bytes.length > 10, "read VesselRuntime.class bytes");
        if (bytes != null) {
            int magic = ((bytes[0] & 0xFF) << 24)
                | ((bytes[1] & 0xFF) << 16)
                | ((bytes[2] & 0xFF) << 8)
                | (bytes[3] & 0xFF);
            int major = ((bytes[6] & 0xFF) << 8) | (bytes[7] & 0xFF);
            checkEq(Integer.valueOf(0xCAFEBABE), Integer.valueOf(magic), "classfile magic");
            checkEq(Integer.valueOf(52), Integer.valueOf(major), "VesselRuntime compiled to Java 8 (major 52)");

            checkConstantPool(bytes, "VesselRuntime", false);
            passed++;
        }

        // Verify all nested classes are Java 8, java.base-only, and confine java.lang.reflect
        // strictly to the cold one-time ClassValue LayoutInspector helper.
        Class<?>[] nested = VesselRuntime.class.getDeclaredClasses();
        check(nested.length >= 10, "expected nested helper classes in VesselRuntime");
        for (int i = 0; i < nested.length; i++) {
            Class<?> nc = nested[i];
            byte[] nBytes = readClassBytes(nc);
            check(nBytes != null && nBytes.length > 10, "read " + nc.getSimpleName() + ".class bytes");
            if (nBytes != null) {
                int nMajor = ((nBytes[6] & 0xFF) << 8) | (nBytes[7] & 0xFF);
                checkEq(Integer.valueOf(52), Integer.valueOf(nMajor), nc.getSimpleName() + " major 52");
                boolean allowReflect = "LayoutInspector".equals(nc.getSimpleName());
                checkConstantPool(nBytes, nc.getSimpleName(), allowReflect);
            }
        }

        Field epField = VesselRuntime.class.getDeclaredField("rendererEpoch");
        int mods = epField.getModifiers();
        check(
            Modifier.isPublic(mods) && Modifier.isStatic(mods) && Modifier.isVolatile(mods)
                && epField.getType() == int.class,
            "rendererEpoch is public static volatile int"
        );
        checkEq(Integer.valueOf(1), Integer.valueOf(VesselRuntime.currentRendererEpoch()), "initial rendererEpoch == 1");
    }

    private static void testSharedStateMatrixExhaustive() {
        checkEq(Integer.valueOf(0), Integer.valueOf(SharedStateMatrix.SINGLETON.propertyCount()), "SINGLETON props");
        checkEq(Integer.valueOf(0), Integer.valueOf(SharedStateMatrix.SINGLETON.stateCount()), "SINGLETON states");
        check(SharedStateMatrix.SINGLETON.isCartesian(), "SINGLETON isCartesian");
        check(VesselRuntime.lookupNeighbour(SharedStateMatrix.SINGLETON, 0, "p", "v") == null, "SINGLETON lookup null");
        check(VesselRuntime.lookupNeighbour(null, 0, "p", "v") == null, "null matrix lookup null");

        Object stone = new Object();
        SharedStateMatrix single = SharedStateMatrix.ofSingleton(stone);
        checkEq(Integer.valueOf(0), Integer.valueOf(single.propertyCount()), "singleton props");
        checkEq(Integer.valueOf(1), Integer.valueOf(single.stateCount()), "singleton states");
        check(single.state(0) == stone, "singleton state(0)");
        checkEq(Integer.valueOf(0), Integer.valueOf(single.indexOf()), "singleton indexOf()");
        checkEq(Integer.valueOf(0), Integer.valueOf(single.decode(0).length), "singleton decode(0)");
        expectThrows(IndexOutOfBoundsException.class, "singleton state(1)", new Action() {
            @Override
            public void run() {
                single.state(1);
            }
        });

        verifyRadicesExhaustive("redstone_wire-1296", new int[] { 3, 3, 3, 3, 16 }, 1296);
        verifyRadicesExhaustive("extended-1536", new int[] { 4, 4, 3, 2, 16 }, 1536);
        verifyRadicesExhaustive("stairs-80", new int[] { 4, 2, 5, 2 }, 80);
        verifyRadicesExhaustive("power-16", new int[] { 16 }, 16);
        verifyRadicesExhaustive("unit-mixed-6", new int[] { 1, 3, 1, 2, 1 }, 6);
        verifyRadicesExhaustive("unit-1", new int[] { 1 }, 1);
        verifyRadicesExhaustive("empty-radices-1", new int[0], 1);

        // Named properties including equals-only non-identical value keys (like boxed Integer > 127).
        Object[] props = new Object[] { "facing", "level" };
        Object[][] propValues = new Object[][] {
            new Object[] { "north", "south", "east" },
            new Object[] { new ValueKey(200), new ValueKey(300) }
        };
        Object[] states = new Object[6];
        for (int i = 0; i < 6; i++) {
            states[i] = "S" + i;
        }
        SharedStateMatrix named = SharedStateMatrix.ofProperties(states, props, propValues);
        checkEq(Integer.valueOf(2), Integer.valueOf(named.propertyCount()), "named props");
        checkEq(Integer.valueOf(6), Integer.valueOf(named.stateCount()), "named states");
        check(named.getNeighborByProperty(0, "facing", "east") == states[4], "identity prop+val lookup");
        check(
            VesselRuntime.lookupNeighbour(named, 0, new String("level"), new ValueKey(300)) == states[1],
            "equals-based prop+val lookup"
        );
        check(named.getNeighborByProperty(5, "level", new ValueKey(200)) == states[4], "level flip back");
        check(named.getNeighborByProperty(0, "missing", "north") == null, "unknown prop returns null");
        check(named.getNeighborByProperty(0, "facing", "west") == null, "unknown val returns null");
        check(named.getNeighborByProperty(0, null, "north") == null, "null prop returns null");
        check(named.getNeighborByProperty(0, "facing", null) == null, "null val returns null");
        check(named.getNeighborByProperty(-1, "facing", "north") == null, "neg stateIdx returns null");
        check(named.getNeighborByProperty(6, "facing", "north") == null, "oob stateIdx returns null");
        checkEq(Integer.valueOf(1), Integer.valueOf(named.propertyIndex(new String("level"))), "propertyIndex");
        checkEq(Integer.valueOf(-1), Integer.valueOf(named.propertyIndex("nope")), "propertyIndex miss");
        checkEq(Integer.valueOf(1), Integer.valueOf(named.propertyValueIndex(1, new ValueKey(300))), "propertyValueIndex");
        checkEq(Integer.valueOf(4), Integer.valueOf(named.indexOfState(states[4])), "indexOfState hit");
        checkEq(Integer.valueOf(-1), Integer.valueOf(named.indexOfState(new Object())), "indexOfState miss");
    }

    private static void verifyRadicesExhaustive(String label, int[] radices, int expectedCount) {
        Object[] states = new Object[expectedCount];
        for (int i = 0; i < expectedCount; i++) {
            states[i] = new Object();
        }
        SharedStateMatrix m = SharedStateMatrix.ofRadices(states, radices);
        checkEq(Integer.valueOf(radices.length), Integer.valueOf(m.propertyCount()), label + " propCount");
        checkEq(Integer.valueOf(expectedCount), Integer.valueOf(m.stateCount()), label + " stateCount");
        check(m.isCartesian(), label + " isCartesian");

        int[] expectedStrides = new int[radices.length];
        int stride = 1;
        for (int p = radices.length - 1; p >= 0; p--) {
            expectedStrides[p] = stride;
            stride *= radices[p];
        }
        check(Arrays.equals(expectedStrides, m.strides()), label + " strides");
        check(Arrays.equals(radices, m.radices()), label + " radices");

        int k = radices.length;
        int[] coords = new int[k];
        int checkedTransitions = 0;
        for (int s = 0; s < expectedCount; s++) {
            if (m.state(s) != states[s]) {
                fail(label + " state(" + s + ") mismatch");
                return;
            }
            int[] decoded = m.decode(s);
            if (!Arrays.equals(coords, decoded)) {
                fail(label + " decode(" + s + ") mismatch: " + Arrays.toString(decoded));
                return;
            }
            if (m.indexOf(coords) != s) {
                fail(label + " indexOf(" + Arrays.toString(coords) + ") mismatch");
                return;
            }
            for (int p = 0; p < k; p++) {
                if (m.valueIndex(s, p) != coords[p]) {
                    fail(label + " valueIndex(" + s + "," + p + ") mismatch");
                    return;
                }
                int orig = coords[p];
                for (int v = 0; v < radices[p]; v++) {
                    coords[p] = v;
                    int expectedNbr = 0;
                    for (int q = 0; q < k; q++) {
                        expectedNbr += coords[q] * expectedStrides[q];
                    }
                    int actualIdx = m.neighborIndex(s, p, v);
                    Object actualObj = m.getNeighbor(s, p, v);
                    Object staticObj = VesselRuntime.lookupNeighborMatrix(m, s, p, v);
                    if (actualIdx != expectedNbr || actualObj != states[expectedNbr] || staticObj != states[expectedNbr]) {
                        fail(label + " neighbor(" + s + "," + p + "," + v + ") expected=" + expectedNbr + " got=" + actualIdx);
                        return;
                    }
                    checkedTransitions++;
                }
                coords[p] = orig;
            }
            // Increment mixed-radix odometer.
            for (int p = k - 1; p >= 0; p--) {
                coords[p]++;
                if (coords[p] < radices[p]) {
                    break;
                }
                coords[p] = 0;
            }
        }
        passed++;
        check(checkedTransitions >= 0, label + " checked " + checkedTransitions + " transitions");
    }

    private static void testSharedStateMatrixFromStateMapAndFallback() {
        check(SharedStateMatrix.fromStateMap(null) == SharedStateMatrix.SINGLETON, "fromStateMap(null)");
        check(
            SharedStateMatrix.fromStateMap(Collections.<Object, Object>emptyMap()) == SharedStateMatrix.SINGLETON,
            "fromStateMap(empty)"
        );

        Object only = new Object();
        Map<Map<String, Object>, Object> zeroProp = new LinkedHashMap<Map<String, Object>, Object>();
        zeroProp.put(Collections.<String, Object>emptyMap(), only);
        SharedStateMatrix zm = SharedStateMatrix.fromStateMap(zeroProp);
        checkEq(Integer.valueOf(0), Integer.valueOf(zm.propertyCount()), "zeroProp props");
        checkEq(Integer.valueOf(1), Integer.valueOf(zm.stateCount()), "zeroProp states");
        check(zm.state(0) == only, "zeroProp state(0)");

        // Unordered Cartesian 2x3 map (inserted in reverse order).
        String[] aVals = new String[] { "a0", "a1" };
        String[] bVals = new String[] { "b0", "b1", "b2" };
        Map<Map<String, Object>, Object> revMap = new LinkedHashMap<Map<String, Object>, Object>();
        for (int a = 1; a >= 0; a--) {
            for (int b = 2; b >= 0; b--) {
                Map<String, Object> k = new LinkedHashMap<String, Object>();
                k.put("a", aVals[a]);
                k.put("b", bVals[b]);
                revMap.put(k, new FakeState("S_" + a + "_" + b));
            }
        }
        SharedStateMatrix cm = SharedStateMatrix.fromStateMap(revMap);
        check(cm.isCartesian(), "reversed Cartesian map stays Cartesian");
        checkEq(Integer.valueOf(6), Integer.valueOf(cm.stateCount()), "Cartesian map count");
        verifyMapParity("reversed-cartesian", cm, revMap, new String[] { "a", "b" }, new Object[][] { aVals, bVals });

        // Non-Cartesian partial map (drop (a1, b2)).
        Map<Map<String, Object>, Object> partial = new LinkedHashMap<Map<String, Object>, Object>(revMap);
        Map<String, Object> dropped = new LinkedHashMap<String, Object>();
        dropped.put("a", "a1");
        dropped.put("b", "b2");
        partial.remove(dropped);
        final SharedStateMatrix pm = SharedStateMatrix.fromStateMap(partial);
        check(!pm.isCartesian(), "partial map uses fallbackFlat");
        checkEq(Integer.valueOf(5), Integer.valueOf(pm.stateCount()), "partial map count");
        verifyMapParity("partial-non-cartesian", pm, partial, new String[] { "a", "b" }, new Object[][] { aVals, bVals });
        expectThrows(UnsupportedOperationException.class, "fallback stride throws", new Action() {
            @Override
            public void run() {
                pm.stride(0);
            }
        });
        expectThrows(UnsupportedOperationException.class, "fallback neighborIndex throws", new Action() {
            @Override
            public void run() {
                pm.neighborIndex(0, 0, 0);
            }
        });
        expectThrows(UnsupportedOperationException.class, "fallback valueIndex throws", new Action() {
            @Override
            public void run() {
                pm.valueIndex(0, 0);
            }
        });
        expectThrows(UnsupportedOperationException.class, "fallback indexOf throws", new Action() {
            @Override
            public void run() {
                pm.indexOf(0, 0);
            }
        });
        expectThrows(UnsupportedOperationException.class, "fallback decode throws", new Action() {
            @Override
            public void run() {
                pm.decode(0);
            }
        });

        // Non-Cartesian map with varying property key sets.
        Map<Map<String, Object>, Object> ragged = new LinkedHashMap<Map<String, Object>, Object>();
        Map<String, Object> rk0 = new LinkedHashMap<String, Object>();
        rk0.put("a", "x");
        Map<String, Object> rk1 = new LinkedHashMap<String, Object>();
        rk1.put("a", "x");
        rk1.put("c", "z");
        Object rs0 = new FakeState("r0");
        Object rs1 = new FakeState("r1");
        ragged.put(rk0, rs0);
        ragged.put(rk1, rs1);
        SharedStateMatrix rm = SharedStateMatrix.fromStateMap(ragged);
        check(!rm.isCartesian(), "ragged map uses fallbackFlat");
        check(rm.getNeighborByProperty(rm.indexOfState(rs0), "c", "z") == null, "ragged missing prop returns null");
        check(rm.getNeighborByProperty(rm.indexOfState(rs1), "c", "z") == rs1, "ragged self prop returns self");

        // Non-Map key rejected.
        final Map<Object, Object> badKey = Collections.<Object, Object>singletonMap("not-a-map", new Object());
        expectThrows(IllegalArgumentException.class, "non-Map key rejected", new Action() {
            @Override
            public void run() {
                SharedStateMatrix.fromStateMap(badKey);
            }
        });
    }

    private static void verifyMapParity(
        String label,
        SharedStateMatrix matrix,
        Map<Map<String, Object>, Object> fullMap,
        String[] props,
        Object[][] values
    ) {
        for (Map.Entry<Map<String, Object>, Object> e : fullMap.entrySet()) {
            Object state = e.getValue();
            int idx = matrix.indexOfState(state);
            if (idx < 0) {
                fail(label + " missing state " + state);
                return;
            }
            for (int p = 0; p < props.length; p++) {
                for (int v = 0; v < values[p].length; v++) {
                    Map<String, Object> probe = new HashMap<String, Object>(e.getKey());
                    probe.put(props[p], values[p][v]);
                    Object expected = fullMap.get(probe);
                    Object actual = matrix.getNeighborByProperty(idx, props[p], values[p][v]);
                    if (expected != actual) {
                        fail(label + " parity mismatch for " + state + " " + props[p] + "=" + values[p][v]
                            + ": expected=" + expected + " actual=" + actual);
                        return;
                    }
                }
            }
        }
        passed++;
    }

    private static void testSharedStateMatrixValidationAndCopies() {
        final Object[] two = new Object[] { "a", "b" };
        final int[] rad = new int[] { 2 };
        final SharedStateMatrix m = SharedStateMatrix.ofRadices(two, rad);
        two[0] = "mutated";
        rad[0] = 99;
        checkEq("a", m.state(0), "states defensively copied");
        checkEq(Integer.valueOf(2), Integer.valueOf(m.radix(0)), "radices defensively copied");
        int[] returnedRad = m.radices();
        returnedRad[0] = 77;
        checkEq(Integer.valueOf(2), Integer.valueOf(m.radix(0)), "radices() returns copy");
        int[] returnedStr = m.strides();
        returnedStr[0] = 77;
        checkEq(Integer.valueOf(1), Integer.valueOf(m.stride(0)), "strides() returns copy");

        expectThrows(IllegalArgumentException.class, "radix 0", new Action() {
            @Override
            public void run() {
                SharedStateMatrix.ofRadices(new Object[0], 0);
            }
        });
        expectThrows(IllegalArgumentException.class, "radix -2", new Action() {
            @Override
            public void run() {
                SharedStateMatrix.ofRadices(new Object[0], -2);
            }
        });
        expectThrows(IllegalArgumentException.class, "radix overflow", new Action() {
            @Override
            public void run() {
                SharedStateMatrix.ofRadices(new Object[0], 50000, 50000);
            }
        });
        expectThrows(IllegalArgumentException.class, "states length mismatch", new Action() {
            @Override
            public void run() {
                SharedStateMatrix.ofRadices(new Object[] { "only" }, 2);
            }
        });
        expectThrows(NullPointerException.class, "null state slot", new Action() {
            @Override
            public void run() {
                SharedStateMatrix.ofRadices(new Object[] { "ok", null }, 2);
            }
        });
        expectThrows(IndexOutOfBoundsException.class, "neighborIndex valIdx oob", new Action() {
            @Override
            public void run() {
                m.neighborIndex(0, 0, 2);
            }
        });
        expectThrows(IndexOutOfBoundsException.class, "getNeighbor propIdx oob", new Action() {
            @Override
            public void run() {
                m.getNeighbor(0, 1, 0);
            }
        });
        expectThrows(IndexOutOfBoundsException.class, "lookupNeighborMatrix valIdx neg", new Action() {
            @Override
            public void run() {
                VesselRuntime.lookupNeighborMatrix(m, 0, 0, -1);
            }
        });
        expectThrows(NullPointerException.class, "lookupNeighborMatrix null matrix", new Action() {
            @Override
            public void run() {
                VesselRuntime.lookupNeighborMatrix(null, 0, 0, 0);
            }
        });
        expectThrows(IllegalArgumentException.class, "ofProperties length mismatch", new Action() {
            @Override
            public void run() {
                SharedStateMatrix.ofProperties(new Object[] { "s" }, new Object[] { "p" }, new Object[0][]);
            }
        });
        expectThrows(IllegalArgumentException.class, "ofProperties empty row", new Action() {
            @Override
            public void run() {
                SharedStateMatrix.ofProperties(new Object[0], new Object[] { "p" }, new Object[][] { new Object[0] });
            }
        });
    }

    private static void testInstallCompactNeighboursAndMatrix() {
        StateFieldBinder prevBinder = VesselRuntime.stateFieldBinder;
        VesselRuntime.clearInstalledStateFallbackForTest();
        try {
            VesselRuntime.stateFieldBinder = new StateFieldBinder() {
                @Override
                public void bind(Object stateHolder, SharedStateMatrix matrix, int stateIndex) {
                    FakeState fs = (FakeState) stateHolder;
                    fs.matrix = matrix;
                    fs.stateIdx = stateIndex;
                }
            };

            // 1.21.1 2-arg installCompactNeighbours across a 2x3x2 = 12-state block.
            String[] p0 = new String[] { "n", "s" };
            String[] p1 = new String[] { "0", "1", "2" };
            Boolean[] p2 = new Boolean[] { Boolean.FALSE, Boolean.TRUE };
            final Map<Map<String, Object>, FakeState> full = new LinkedHashMap<Map<String, Object>, FakeState>();
            List<FakeState> list = new ArrayList<FakeState>();
            for (int i = 0; i < 2; i++) {
                for (int j = 0; j < 3; j++) {
                    for (int k = 0; k < 2; k++) {
                        Map<String, Object> key = new LinkedHashMap<String, Object>();
                        key.put("facing", p0[i]);
                        key.put("age", p1[j]);
                        key.put("lit", p2[k]);
                        FakeState fs = new FakeState(i + "," + j + "," + k);
                        full.put(key, fs);
                        list.add(fs);
                    }
                }
            }
            for (int i = 0; i < list.size(); i++) {
                VesselRuntime.installCompactNeighbours(list.get(i), full);
            }
            SharedStateMatrix shared = list.get(0).matrix;
            check(shared != null && shared.isCartesian(), "1.21.1 installed shared Cartesian matrix");
            for (int i = 0; i < list.size(); i++) {
                check(list.get(i).matrix == shared, "state " + i + " shares same matrix");
                checkEq(Integer.valueOf(i), Integer.valueOf(list.get(i).stateIdx), "state " + i + " index");
            }
            check(
                VesselRuntime.lookupNeighbour(list.get(0).matrix, list.get(0).stateIdx, "age", "2") == list.get(4),
                "1.21.1 lookupNeighbour age=2"
            );

            // 1.21.1 3-arg lookupNeighbour(self, prop, val) via WeakIdentityCache when stateFieldBinder == null.
            StateFieldBinder savedBinder = VesselRuntime.stateFieldBinder;
            VesselRuntime.stateFieldBinder = null;
            try {
                for (int i = 0; i < list.size(); i++) {
                    VesselRuntime.installCompactNeighbours(list.get(i), full);
                }
                final FakeState s0 = list.get(0);
                check(VesselRuntime.lookupNeighbour(s0, "age", "2") == list.get(4),
                    "3-arg lookupNeighbour age=2");
                check(VesselRuntime.lookupNeighbour(s0, "age", "0") == s0,
                    "3-arg lookupNeighbour self value");
                check(VesselRuntime.lookupNeighbour(s0, "unknown_prop", "x") == null,
                    "3-arg lookupNeighbour unknown prop returns null");
                check(VesselRuntime.lookupNeighbour(new FakeState("unbound"), "age", "1") == null,
                    "3-arg lookupNeighbour unbound returns null");
                expectThrows(IllegalArgumentException.class, "3-arg lookupNeighbour invalid value", new Action() {
                    @Override
                    public void run() {
                        VesselRuntime.lookupNeighbour(s0, "age", "99");
                    }
                });
                expectThrows(IllegalArgumentException.class, "3-arg lookupNeighbour null value", new Action() {
                    @Override
                    public void run() {
                        VesselRuntime.lookupNeighbour(s0, "age", null);
                    }
                });
            } finally {
                VesselRuntime.stateFieldBinder = savedBinder;
            }

            // Missing self in fullMap throws IllegalArgumentException.
            expectThrows(IllegalArgumentException.class, "missing self rejected", new Action() {
                @Override
                public void run() {
                    VesselRuntime.installCompactNeighbours(new FakeState("stranger"), full);
                }
            });

            // 1.21.1 3-arg zero-property singleton.
            FakeState stone = new FakeState("stone");
            Map<Map<String, Object>, FakeState> stoneMap = Collections.singletonMap(
                Collections.<String, Object>emptyMap(), stone
            );
            VesselRuntime.installCompactNeighbours(stone, Collections.<String, Object>emptyMap(), stoneMap);
            check(stone.matrix != null && stone.matrix.stateCount() == 1 && stone.stateIdx == 0, "1.21.1 3-arg stone");

            // 26.1.2 2-arg installCompactNeighborMatrix with null on diagonal (2x3).
            FakeState[] s26 = new FakeState[6];
            for (int i = 0; i < 6; i++) {
                s26[i] = new FakeState("b" + i);
            }
            for (int i = 0; i < 6; i++) {
                int a = i / 3;
                int b = i % 3;
                Object[][] nbrs = new Object[][] {
                    new Object[] { a == 0 ? null : s26[b], a == 1 ? null : s26[3 + b] },
                    new Object[] { b == 0 ? null : s26[a * 3], b == 1 ? null : s26[a * 3 + 1], b == 2 ? null : s26[a * 3 + 2] }
                };
                VesselRuntime.installCompactNeighborMatrix(s26[i], nbrs);
            }
            SharedStateMatrix m26 = s26[0].matrix;
            check(m26 != null && m26.isCartesian() && m26.stateCount() == 6, "26.1.2 2-arg Cartesian");
            for (int i = 0; i < 6; i++) {
                check(s26[i].matrix == m26, "26.1.2 state " + i + " shares matrix");
                int a = i / 3;
                int b = i % 3;
                check(VesselRuntime.lookupNeighborMatrix(m26, s26[i].stateIdx, 0, 1 - a) == s26[(1 - a) * 3 + b], "26.1.2 flip p0");
                check(VesselRuntime.lookupNeighborMatrix(m26, s26[i].stateIdx, 1, (b + 1) % 3) == s26[a * 3 + ((b + 1) % 3)], "26.1.2 flip p1");
            }

            // 26.1.2 3-arg with two distinct owners sharing identical [2] radices.
            Object ownerA = new Object();
            Object ownerB = new Object();
            FakeState a0 = new FakeState("a0");
            FakeState a1 = new FakeState("a1");
            FakeState b0 = new FakeState("b0");
            FakeState b1 = new FakeState("b1");
            VesselRuntime.installCompactNeighborMatrix(a0, ownerA, new Object[][] { new Object[] { a0, a1 } });
            VesselRuntime.installCompactNeighborMatrix(a1, ownerA, new Object[][] { new Object[] { a0, a1 } });
            VesselRuntime.installCompactNeighborMatrix(b0, ownerB, new Object[][] { new Object[] { b0, b1 } });
            VesselRuntime.installCompactNeighborMatrix(b1, ownerB, new Object[][] { new Object[] { b0, b1 } });
            check(a0.matrix == a1.matrix && b0.matrix == b1.matrix && a0.matrix != b0.matrix, "distinct owners distinct matrices");

            // 26.1.2 zero-property block.
            FakeState z26 = new FakeState("z26");
            VesselRuntime.installCompactNeighborMatrix(z26, new Object[0][]);
            check(z26.matrix != null && z26.matrix.stateCount() == 1 && z26.stateIdx == 0, "26.1.2 0-prop singleton");

            // 26.1.2 non-Cartesian conflict on late state switches cleanly to fallbackFlat.
            Object ncOwner = new Object();
            FakeState n0 = new FakeState("n0");
            FakeState n1 = new FakeState("n1");
            FakeState n2 = new FakeState("n2");
            FakeState n3 = new FakeState("n3");
            // n0=(0,0), n1=(0,1), n2=(1,0), n3=(1,1) except n2 claims p1=1 -> n0 (breaks Cartesian!).
            VesselRuntime.installCompactNeighborMatrix(n0, ncOwner, new Object[][] { { n0, n2 }, { n0, n1 } });
            VesselRuntime.installCompactNeighborMatrix(n1, ncOwner, new Object[][] { { n1, n3 }, { n0, n1 } });
            VesselRuntime.installCompactNeighborMatrix(n2, ncOwner, new Object[][] { { n0, n2 }, { n2, n0 } });
            VesselRuntime.installCompactNeighborMatrix(n3, ncOwner, new Object[][] { { n1, n3 }, { n2, n3 } });
            check(n0.matrix == n2.matrix && !n0.matrix.isCartesian(), "26.1.2 conflict triggers fallback");
            check(VesselRuntime.lookupNeighborMatrix(n0.matrix, n0.stateIdx, 0, 1) == n2, "nc n0 p0=1");
            check(VesselRuntime.lookupNeighborMatrix(n1.matrix, n1.stateIdx, 0, 1) == n3, "nc n1 p0=1");
            check(VesselRuntime.lookupNeighborMatrix(n2.matrix, n2.stateIdx, 1, 1) == n0, "nc n2 p1=1 preserved");
            check(VesselRuntime.lookupNeighborMatrix(n3.matrix, n3.stateIdx, 0, 0) == n1, "nc n3 p0=0 preserved");

            // 26.1.2 2-arg (owner == null) immediate fallback chains state 1 via reachableStates.
            FakeState f0 = new FakeState("f0");
            FakeState f1 = new FakeState("f1");
            VesselRuntime.installCompactNeighborMatrix(f0, new Object[][] { { null, f1 }, { null, null } });
            VesselRuntime.installCompactNeighborMatrix(f1, new Object[][] { { f0, null }, { null, null } });
            check(f0.matrix == f1.matrix && !f0.matrix.isCartesian(), "26.1.2 2-arg fallback chains");
            check(VesselRuntime.lookupNeighborMatrix(f0.matrix, f0.stateIdx, 0, 1) == f1, "2-arg fallback f0->f1");
            check(VesselRuntime.lookupNeighborMatrix(f1.matrix, f1.stateIdx, 0, 0) == f0, "2-arg fallback f1->f0");

            // Fallback weak-identity storage when stateFieldBinder == null.
            VesselRuntime.stateFieldBinder = null;
            FakeState wb0 = new FakeState("wb0");
            FakeState wb1 = new FakeState("wb1");
            VesselRuntime.installCompactNeighborMatrix(wb0, new Object[][] { { wb0, wb1 } });
            VesselRuntime.installCompactNeighborMatrix(wb1, new Object[][] { { wb0, wb1 } });
            SharedStateMatrix wm = VesselRuntime.installedMatrixOf(wb0);
            check(wm != null && wm == VesselRuntime.installedMatrixOf(wb1), "fallback store shared matrix");
            checkEq(Integer.valueOf(0), Integer.valueOf(VesselRuntime.installedStateIndexOf(wb0)), "fallback wb0 idx");
            checkEq(Integer.valueOf(1), Integer.valueOf(VesselRuntime.installedStateIndexOf(wb1)), "fallback wb1 idx");
            check(VesselRuntime.installedMatrixOf(null) == null, "fallback null matrix");
            checkEq(Integer.valueOf(-1), Integer.valueOf(VesselRuntime.installedStateIndexOf(null)), "fallback null idx");

            // Null self safely ignored.
            VesselRuntime.installCompactNeighbours(null, full);
            VesselRuntime.installCompactNeighborMatrix(null, new Object[0][]);
            passed++;
        } finally {
            VesselRuntime.stateFieldBinder = prevBinder;
            VesselRuntime.clearInstalledStateFallbackForTest();
        }
    }

    private static void testDeduplicationLifecycleAndZeroRetention() throws Exception {
        StructuralKeyExtractor prevQuadExt = VesselRuntime.quadKeyExtractor;
        StructuralKeyExtractor prevShapeExt = VesselRuntime.shapeKeyExtractor;
        MarrowBridge.ErrorSink prevSink = MarrowBridge.errorSink;
        VesselRuntime.endReload();
        VesselRuntime.resetDedupCounters();
        VesselRuntime.resetErrorsForTest();
        try {
            check(!VesselRuntime.isReloadActive(), "inactive before beginReload");
            check(!VesselRuntime.hasRetainedPools(), "no retained pools before beginReload");
            assertPoolsNull("before beginReload");

            int[] rawA = makeQuad(1);
            int[] rawB = makeQuad(1);
            FakeShape shapeA = new FakeShape(10);
            FakeShape shapeB = new FakeShape(10);
            check(VesselRuntime.dedupQuad(rawA) == rawA, "inactive dedupQuad untouched");
            check(VesselRuntime.dedupQuad(rawB) == rawB, "inactive dedupQuad does not intern");
            check(VesselRuntime.dedupShape(shapeA) == shapeA, "inactive dedupShape untouched");
            check(VesselRuntime.internVoxelShape(shapeB) == shapeB, "inactive internVoxelShape untouched");
            check(VesselRuntime.internBakedQuad(shapeB) == shapeB, "inactive internBakedQuad untouched");
            checkEq(Long.valueOf(0L), Long.valueOf(VesselRuntime.internedCount()), "0 interned when inactive");
            assertPoolsNull("still null when inactive");

            VesselRuntime.beginReload();
            check(VesselRuntime.isReloadActive(), "active after beginReload");
            check(VesselRuntime.hasRetainedPools(), "hasRetainedPools true during reload");

            check(VesselRuntime.dedupQuad(null) == null, "dedupQuad(null)");
            check(VesselRuntime.dedupShape(null) == null, "dedupShape(null)");
            check(VesselRuntime.internBakedQuad(null) == null, "internBakedQuad(null)");
            check(VesselRuntime.internVoxelShape(null) == null, "internVoxelShape(null)");

            int[] q1 = makeQuad(7);
            int[] q2 = makeQuad(7);
            int[] q3 = makeQuad(8);
            int[] e1 = new int[0];
            int[] e2 = new int[0];
            check(VesselRuntime.dedupQuad(q1) == q1, "first q1 canonical");
            check(VesselRuntime.dedupQuad(q2) == q1, "duplicate q2 returns q1");
            check(VesselRuntime.dedupQuad(q1) == q1, "same-ref q1 returns q1");
            check(VesselRuntime.dedupQuad(q3) == q3, "distinct q3 canonical");
            check(VesselRuntime.dedupQuad(e1) == e1, "empty e1 canonical");
            check(VesselRuntime.dedupQuad(e2) == e1, "duplicate e2 returns e1");
            check(VesselRuntime.internBakedQuad(makeQuad(7)) == q1, "internBakedQuad(int[]) delegates to dedupQuad");

            FakeShape s1 = new FakeShape(42);
            FakeShape s2 = new FakeShape(42);
            FakeShape s3 = new FakeShape(43);
            FakeShapeSub sSub = new FakeShapeSub(42);
            check(VesselRuntime.dedupShape(s1) == s1, "first s1 canonical");
            check(VesselRuntime.internVoxelShape(s2) == s1, "duplicate s2 returns s1");
            check(VesselRuntime.dedupShape(s3) == s3, "distinct s3 canonical");
            // Subclass safety: existing FakeShape is not assignable to FakeShapeSub.
            check(VesselRuntime.dedupShape(sSub) == sSub, "incompatible subclass returned untouched");

            // Non-record BakedQuad object using quadKeyExtractor.
            VesselRuntime.quadKeyExtractor = new StructuralKeyExtractor() {
                @Override
                public Object extractKey(Object value) {
                    int id = ((IdentityQuad) value).id;
                    return id < 0 ? null : Integer.valueOf(id);
                }
            };
            IdentityQuad iq1 = new IdentityQuad(5);
            IdentityQuad iq2 = new IdentityQuad(5);
            IdentityQuad iqSkip = new IdentityQuad(-1);
            check(VesselRuntime.internBakedQuad(iq1) == iq1, "iq1 canonical");
            check(VesselRuntime.internBakedQuad(iq2) == iq1, "iq2 returns iq1 via extractor");
            check(VesselRuntime.internBakedQuad(iqSkip) == iqSkip, "null extractor key skips dedup");

            // Throwing extractor reports error and returns original untouched.
            final AtomicInteger sinkCalls = new AtomicInteger();
            MarrowBridge.errorSink = new MarrowBridge.ErrorSink() {
                @Override
                public void onHookError(String hook, Throwable error) {
                    sinkCalls.incrementAndGet();
                }
            };
            VesselRuntime.shapeKeyExtractor = new StructuralKeyExtractor() {
                @Override
                public Object extractKey(Object value) {
                    throw new IllegalStateException("boom");
                }
            };
            FakeShape sErr = new FakeShape(99);
            check(VesselRuntime.dedupShape(sErr) == sErr, "throwing extractor returns original");
            checkEq(Integer.valueOf(1), Integer.valueOf(sinkCalls.get()), "throwing extractor reported to errorSink");
            checkEq(Long.valueOf(1L), Long.valueOf(VesselRuntime.errorCount()), "throwing extractor increments errorCount");
            VesselRuntime.shapeKeyExtractor = null;
            MarrowBridge.errorSink = prevSink;

            // Expected counts:
            // interned: q1, q3, e1, s1, s3, iq1 = 6
            // hits: q2, q1(same), e2, internBakedQuad(q7), s2, iq2 = 6
            // saved: q2(144) + e2(16) + q7(144) + s2(16) + iq2(16) = 336 (q1 same-ref adds 0)
            checkEq(Long.valueOf(6L), Long.valueOf(VesselRuntime.internedCount()), "internedCount");
            checkEq(Long.valueOf(6L), Long.valueOf(VesselRuntime.dedupHits()), "dedupHits");
            checkEq(Long.valueOf(336L), Long.valueOf(VesselRuntime.bytesSaved()), "bytesSaved");
            checkEq(Long.valueOf(3L), Long.valueOf(VesselRuntime.retainedQuadCount()), "retainedQuadCount");
            checkEq(Long.valueOf(1L), Long.valueOf(VesselRuntime.retainedBakedQuadCount()), "retainedBakedQuadCount");
            checkEq(Long.valueOf(2L), Long.valueOf(VesselRuntime.retainedShapeCount()), "retainedShapeCount");
            checkEq(Long.valueOf(6L), Long.valueOf(VesselRuntime.retainedEntryCount()), "retainedEntryCount");

            VesselRuntime.endReload();
            check(!VesselRuntime.isReloadActive(), "inactive after endReload");
            check(!VesselRuntime.hasRetainedPools(), "no retained pools after endReload");
            checkEq(Long.valueOf(0L), Long.valueOf(VesselRuntime.retainedEntryCount()), "0 retained after endReload");
            assertPoolsNull("after endReload");
            // Counters preserved across endReload.
            checkEq(Long.valueOf(6L), Long.valueOf(VesselRuntime.internedCount()), "internedCount preserved");
            checkEq(Long.valueOf(6L), Long.valueOf(VesselRuntime.dedupHits()), "dedupHits preserved");
            checkEq(Long.valueOf(336L), Long.valueOf(VesselRuntime.bytesSaved()), "bytesSaved preserved");

            // Idempotent endReload.
            VesselRuntime.endReload();
            assertPoolsNull("after second endReload");

            // After endReload, new duplicate is not deduplicated.
            int[] post = makeQuad(7);
            check(VesselRuntime.dedupQuad(post) == post, "post-reload quad untouched");

            // Fresh reload does not retain previous canonical instance.
            VesselRuntime.beginReload();
            int[] fresh = makeQuad(7);
            check(VesselRuntime.dedupQuad(fresh) == fresh && fresh != q1, "fresh reload starts empty");
            VesselRuntime.endReload();
            assertPoolsNull("after fresh endReload");
        } finally {
            VesselRuntime.quadKeyExtractor = prevQuadExt;
            VesselRuntime.shapeKeyExtractor = prevShapeExt;
            MarrowBridge.errorSink = prevSink;
            VesselRuntime.endReload();
            VesselRuntime.resetDedupCounters();
            VesselRuntime.resetErrorsForTest();
        }
    }

    private static void testDeduplicationConcurrent4Threads() throws Exception {
        final int threads = 4;
        final int unique = 64;
        final int rounds = 10;
        StructuralKeyExtractor prevQuadExt = VesselRuntime.quadKeyExtractor;
        StructuralKeyExtractor prevShapeExt = VesselRuntime.shapeKeyExtractor;
        VesselRuntime.endReload();
        VesselRuntime.resetDedupCounters();
        VesselRuntime.quadKeyExtractor = null;
        VesselRuntime.shapeKeyExtractor = null;
        VesselRuntime.beginReload();

        final AtomicReferenceArray<int[]> canonicalQuads = new AtomicReferenceArray<int[]>(unique);
        final AtomicReferenceArray<Object> canonicalShapes = new AtomicReferenceArray<Object>(unique);
        final CountDownLatch ready = new CountDownLatch(threads);
        final CountDownLatch start = new CountDownLatch(1);
        final AtomicReference<Throwable> failure = new AtomicReference<Throwable>();

        Thread[] workers = new Thread[threads];
        for (int t = 0; t < threads; t++) {
            final int tid = t;
            workers[t] = new Thread(new Runnable() {
                @Override
                public void run() {
                    ready.countDown();
                    try {
                        start.await(10L, TimeUnit.SECONDS);
                        for (int r = 0; r < rounds; r++) {
                            for (int i = 0; i < unique; i++) {
                                int key = (i + tid * 13 + r * 7) % unique;
                                int[] q = makeQuad(key);
                                int[] cq = VesselRuntime.dedupQuad(q);
                                if (!Arrays.equals(q, cq)) {
                                    failure.compareAndSet(null, new AssertionError("corrupt quad " + key));
                                    return;
                                }
                                int[] prevQ = canonicalQuads.get(key);
                                if (prevQ == null) {
                                    if (!canonicalQuads.compareAndSet(key, null, cq)
                                        && canonicalQuads.get(key) != cq) {
                                        failure.compareAndSet(null, new AssertionError("divergent quad " + key));
                                        return;
                                    }
                                } else if (prevQ != cq) {
                                    failure.compareAndSet(null, new AssertionError("non-canonical quad " + key));
                                    return;
                                }

                                FakeShape s = new FakeShape(key);
                                Object cs = VesselRuntime.dedupShape(s);
                                if (!s.equals(cs)) {
                                    failure.compareAndSet(null, new AssertionError("corrupt shape " + key));
                                    return;
                                }
                                Object prevS = canonicalShapes.get(key);
                                if (prevS == null) {
                                    if (!canonicalShapes.compareAndSet(key, null, cs)
                                        && canonicalShapes.get(key) != cs) {
                                        failure.compareAndSet(null, new AssertionError("divergent shape " + key));
                                        return;
                                    }
                                } else if (prevS != cs) {
                                    failure.compareAndSet(null, new AssertionError("non-canonical shape " + key));
                                    return;
                                }
                            }
                        }
                    } catch (Throwable err) {
                        failure.compareAndSet(null, err);
                    }
                }
            }, "vessel-dedup-" + tid);
            workers[t].start();
        }
        check(ready.await(10L, TimeUnit.SECONDS), "4 dedup workers ready");
        start.countDown();
        for (int t = 0; t < threads; t++) {
            workers[t].join(15000L);
            check(!workers[t].isAlive(), "worker " + t + " finished");
        }
        check(failure.get() == null, "4-thread concurrent dedup zero errors: " + failure.get());
        long totalPerKind = (long) threads * (long) rounds * (long) unique;
        long hitsPerKind = totalPerKind - (long) unique;
        checkEq(Long.valueOf(unique), Long.valueOf(VesselRuntime.retainedQuadCount()), "concurrent retained quads");
        checkEq(Long.valueOf(unique), Long.valueOf(VesselRuntime.retainedShapeCount()), "concurrent retained shapes");
        checkEq(Long.valueOf(unique * 2L), Long.valueOf(VesselRuntime.internedCount()), "concurrent internedCount");
        checkEq(Long.valueOf(hitsPerKind * 2L), Long.valueOf(VesselRuntime.dedupHits()), "concurrent dedupHits");
        checkEq(
            Long.valueOf(hitsPerKind * (144L + 16L)),
            Long.valueOf(VesselRuntime.bytesSaved()),
            "concurrent bytesSaved"
        );

        VesselRuntime.endReload();
        assertPoolsNull("after 4-thread endReload");
        checkEq(Long.valueOf(0L), Long.valueOf(VesselRuntime.retainedEntryCount()), "0 retained after 4-thread endReload");
        VesselRuntime.quadKeyExtractor = prevQuadExt;
        VesselRuntime.shapeKeyExtractor = prevShapeExt;
        VesselRuntime.resetDedupCounters();
    }

    private static void testDeduplicationConcurrentReloadRace() throws Exception {
        final int threads = 4;
        final CountDownLatch start = new CountDownLatch(1);
        final AtomicReference<Throwable> failure = new AtomicReference<Throwable>();
        VesselRuntime.beginReload();
        Thread[] workers = new Thread[threads];
        for (int t = 0; t < threads; t++) {
            final int tid = t;
            workers[t] = new Thread(new Runnable() {
                @Override
                public void run() {
                    try {
                        start.await(10L, TimeUnit.SECONDS);
                        for (int i = 0; i < 400; i++) {
                            if (tid == 0 && (i & 15) == 0) {
                                VesselRuntime.endReload();
                                VesselRuntime.beginReload();
                            }
                            int[] q = makeQuad(i & 15);
                            if (!Arrays.equals(q, VesselRuntime.dedupQuad(q))) {
                                failure.compareAndSet(null, new AssertionError("corrupt quad in reload race"));
                                return;
                            }
                            FakeShape s = new FakeShape(i & 15);
                            if (!s.equals(VesselRuntime.dedupShape(s))) {
                                failure.compareAndSet(null, new AssertionError("corrupt shape in reload race"));
                                return;
                            }
                        }
                    } catch (Throwable err) {
                        failure.compareAndSet(null, err);
                    }
                }
            }, "vessel-race-" + tid);
            workers[t].start();
        }
        start.countDown();
        for (int t = 0; t < threads; t++) {
            workers[t].join(15000L);
        }
        VesselRuntime.endReload();
        check(failure.get() == null, "reload race zero errors: " + failure.get());
        assertPoolsNull("after reload race endReload");
        VesselRuntime.resetDedupCounters();
    }

    private static void testLazyDataFixerAndDeferOptimize() throws Exception {
        VesselRuntime.resetLazyDataFixerForTest();
        try {
            check(!VesselRuntime.isDataFixerInitialized(), "DFU starts uninitialized");
            check(VesselRuntime.getDataFixerIfInitialized() == null, "DFU value initially null");
            checkEq(Long.valueOf(0L), Long.valueOf(VesselRuntime.deferredOptimizeCount()), "deferred count 0");

            CompletableFuture<Void> fEmpty = VesselRuntime.deferDataFixerOptimize(Collections.emptySet());
            check(fEmpty != null, "deferDataFixerOptimize(emptySet) non-null");
            if (fEmpty != null) {
                check(fEmpty.isDone() && !fEmpty.isCompletedExceptionally(), "empty future completed");
                check(fEmpty.join() == null, "empty future join() == null");
            }
            check(!VesselRuntime.isDataFixerInitialized(), "defer does not initialize DFU");
            checkEq(Long.valueOf(1L), Long.valueOf(VesselRuntime.deferredOptimizeCount()), "deferred count 1");

            Set<String> mutable = new LinkedHashSet<String>();
            mutable.add("player");
            mutable.add("chunk");
            CompletableFuture<Void> fSet = VesselRuntime.deferDataFixerOptimize(mutable);
            check(fSet != null && fSet.isDone() && fSet.join() == null, "non-empty future completed");
            mutable.add("mutated_after");
            final Set<Object> pending = VesselRuntime.pendingOptimizeTypes();
            checkEq(new HashSet<Object>(Arrays.asList("player", "chunk")), pending, "pending snapshot isolated");
            expectThrows(UnsupportedOperationException.class, "pending set unmodifiable", new Action() {
                @Override
                public void run() {
                    pending.add("x");
                }
            });
            Set<Object> consumed = VesselRuntime.consumePendingOptimizeTypes();
            checkEq(Integer.valueOf(2), Integer.valueOf(consumed.size()), "consumed size 2");
            check(VesselRuntime.pendingOptimizeTypes().isEmpty(), "pending cleared after consume");

            CompletableFuture<Void> fNull = VesselRuntime.deferDataFixerOptimize(null);
            check(fNull != null && fNull.isDone() && fNull.join() == null, "null set returns completed future");

            // 3-arg deferDataFixerOptimize delegates to the 1-arg method.
            CompletableFuture<Void> f3 = VesselRuntime.deferDataFixerOptimize(
                new Object(), Collections.singleton("world_gen"), new Object());
            check(f3 != null && f3.isDone() && f3.join() == null, "3-arg defer returns completed future");
            checkEq(Collections.singleton("world_gen"), VesselRuntime.consumePendingOptimizeTypes(),
                "3-arg defer stores pending snapshot");

            // Unregistered lazyDataFixer / lazyDataFixerResult return null for safe fallthrough;
            // lazyDataFixerOrThrow preserves IllegalStateException.
            check(!VesselRuntime.hasDataFixerSupplier(), "hasDataFixerSupplier initially false");
            check(VesselRuntime.lazyDataFixer() == null, "unregistered lazyDataFixer returns null");
            check(VesselRuntime.lazyDataFixerResult() == null, "unregistered lazyDataFixerResult returns null");
            expectThrows(IllegalStateException.class, "unregistered lazyDataFixerOrThrow", new Action() {
                @Override
                public void run() {
                    VesselRuntime.lazyDataFixerOrThrow();
                }
            });

            // Edge cases on getOrCreateLazy.
            expectThrows(NullPointerException.class, "null supplier", new Action() {
                @Override
                public void run() {
                    VesselRuntime.getOrCreateLazy(null);
                }
            });
            expectThrows(NullPointerException.class, "supplier returning null", new Action() {
                @Override
                public void run() {
                    VesselRuntime.getOrCreateLazy(new Supplier<Object>() {
                        @Override
                        public Object get() {
                            return null;
                        }
                    });
                }
            });
            expectThrows(IllegalArgumentException.class, "throwing supplier", new Action() {
                @Override
                public void run() {
                    VesselRuntime.getOrCreateLazy(new Supplier<Object>() {
                        @Override
                        public Object get() {
                            throw new IllegalArgumentException("init fail");
                        }
                    });
                }
            });
            expectThrows(IllegalStateException.class, "recursive supplier", new Action() {
                @Override
                public void run() {
                    final Supplier<Object> rec = new Supplier<Object>() {
                        @Override
                        public Object get() {
                            return VesselRuntime.getOrCreateLazy(this);
                        }
                    };
                    VesselRuntime.getOrCreateLazy(rec);
                }
            });
            check(!VesselRuntime.isDataFixerInitialized(), "still uninitialized after failed init attempts");

            // 8-thread concurrent getOrCreateLazy invokes supplier exactly once.
            final int threads = 8;
            final AtomicInteger calls = new AtomicInteger();
            final Object singleton = new Object();
            final CountDownLatch ready = new CountDownLatch(threads);
            final CountDownLatch start = new CountDownLatch(1);
            final AtomicReferenceArray<Object> results = new AtomicReferenceArray<Object>(threads);
            final AtomicReference<Throwable> failure = new AtomicReference<Throwable>();
            final Supplier<Object> sup = new Supplier<Object>() {
                @Override
                public Object get() {
                    calls.incrementAndGet();
                    return singleton;
                }
            };
            Thread[] workers = new Thread[threads];
            for (int t = 0; t < threads; t++) {
                final int tid = t;
                workers[t] = new Thread(new Runnable() {
                    @Override
                    public void run() {
                        ready.countDown();
                        try {
                            start.await(10L, TimeUnit.SECONDS);
                            results.set(tid, VesselRuntime.getOrCreateLazy(sup));
                        } catch (Throwable err) {
                            failure.compareAndSet(null, err);
                        }
                    }
                }, "vessel-dfu-" + tid);
                workers[t].start();
            }
            check(ready.await(10L, TimeUnit.SECONDS), "8 DFU threads ready");
            start.countDown();
            for (int t = 0; t < threads; t++) {
                workers[t].join(15000L);
            }
            check(failure.get() == null, "DFU contention zero errors");
            checkEq(Integer.valueOf(1), Integer.valueOf(calls.get()), "DFU supplier called exactly once");
            for (int t = 0; t < threads; t++) {
                check(results.get(t) == singleton, "DFU thread " + t + " got singleton");
            }
            check(VesselRuntime.isDataFixerInitialized(), "DFU initialized");
            check(VesselRuntime.lazyDataFixer() == singleton, "lazyDataFixer returns singleton");
            check(VesselRuntime.lazyDataFixerResult() == singleton, "lazyDataFixerResult returns singleton");

            // Supplier registration is lazy and ignored once initialized.
            VesselRuntime.resetLazyDataFixerForTest();
            final AtomicInteger regCalls = new AtomicInteger();
            final Object registered = new Object();
            VesselRuntime.registerDataFixerSupplier(new Supplier<Object>() {
                @Override
                public Object get() {
                    regCalls.incrementAndGet();
                    return registered;
                }
            });
            check(VesselRuntime.hasDataFixerSupplier(), "hasDataFixerSupplier true after register");
            checkEq(Integer.valueOf(0), Integer.valueOf(regCalls.get()), "registerDataFixerSupplier is lazy");
            check(VesselRuntime.lazyDataFixerResult() == registered, "lazyDataFixerResult builds registered");
            check(!VesselRuntime.hasDataFixerSupplier(), "hasDataFixerSupplier false after init releases supplier");
            check(VesselRuntime.lazyDataFixerOrThrow() == registered, "lazyDataFixerOrThrow returns initialized");
            check(VesselRuntime.lazyDataFixer() == registered, "lazyDataFixer reuses registered");
            checkEq(Integer.valueOf(1), Integer.valueOf(regCalls.get()), "registered supplier called once");
            VesselRuntime.registerDataFixerSupplier(new Supplier<Object>() {
                @Override
                public Object get() {
                    throw new AssertionError("must not replace initialized DFU");
                }
            });
            check(VesselRuntime.lazyDataFixer() == registered, "post-init register ignored");
        } finally {
            VesselRuntime.resetLazyDataFixerForTest();
        }
    }

    private static void testRendererEpochAndCaching() throws Exception {
        RendererCacheAdapter prevEntity = VesselRuntime.entityRendererCache;
        RendererCacheAdapter prevBlock = VesselRuntime.blockEntityRendererCache;
        try {
            RendererCacheAdapter adapter = new RendererCacheAdapter() {
                @Override
                public int getEpoch(Object type) {
                    return ((FakeType) type).marrow$rendererEpoch;
                }

                @Override
                public Object getRenderer(Object type) {
                    return ((FakeType) type).marrow$cachedRenderer;
                }

                @Override
                public void set(Object type, Object renderer, int epoch) {
                    FakeType ft = (FakeType) type;
                    ft.marrow$cachedRenderer = renderer;
                    ft.marrow$rendererEpoch = epoch;
                }
            };
            VesselRuntime.entityRendererCache = adapter;
            VesselRuntime.blockEntityRendererCache = adapter;

            int ep1 = VesselRuntime.currentRendererEpoch();
            check(ep1 != 0, "currentRendererEpoch non-zero");

            FakeType zombie = new FakeType("zombie");
            FakeType furnace = new FakeType("furnace");
            FakeType hopper = new FakeType("hopper");
            Object zombieRenderer1 = new Object();
            Object zombieRenderer2 = new Object();
            Object furnaceRenderer2 = new Object();

            CountingMap entityMap = new CountingMap();
            entityMap.put(zombie, zombieRenderer1);
            CountingMap blockMap = new CountingMap();
            blockMap.put(hopper, null); // explicit null; furnace is absent -> also null

            check(VesselRuntime.resolveEntityRenderer(zombie, entityMap) == zombieRenderer1, "zombie miss -> r1");
            checkEq(Integer.valueOf(1), Integer.valueOf(entityMap.gets), "entityMap 1 get");
            checkEq(Integer.valueOf(ep1), Integer.valueOf(zombie.marrow$rendererEpoch), "zombie epoch stamped");
            check(VesselRuntime.resolveEntityRenderer(zombie, entityMap) == zombieRenderer1, "zombie hit -> r1");
            checkEq(Integer.valueOf(1), Integer.valueOf(entityMap.gets), "entityMap still 1 get");

            // Null renderers (furnace & hopper) MUST be cached on epoch hit!
            check(VesselRuntime.resolveBlockEntityRenderer(furnace, blockMap) == null, "furnace miss -> null");
            check(VesselRuntime.resolveBlockEntityRenderer(hopper, blockMap) == null, "hopper miss -> null");
            checkEq(Integer.valueOf(2), Integer.valueOf(blockMap.gets), "blockMap 2 gets");
            checkEq(Integer.valueOf(ep1), Integer.valueOf(furnace.marrow$rendererEpoch), "furnace epoch stamped");
            checkEq(Integer.valueOf(ep1), Integer.valueOf(hopper.marrow$rendererEpoch), "hopper epoch stamped");
            check(VesselRuntime.resolveBlockEntityRenderer(furnace, blockMap) == null, "furnace hit -> null");
            check(VesselRuntime.resolveBlockEntityRenderer(hopper, blockMap) == null, "hopper hit -> null");
            checkEq(Integer.valueOf(2), Integer.valueOf(blockMap.gets), "blockMap still 2 gets (null cached)");

            // Bump epoch invalidates all cached renderers in O(1).
            entityMap.put(zombie, zombieRenderer2);
            blockMap.put(furnace, furnaceRenderer2);
            int ep2 = VesselRuntime.bumpRendererEpoch();
            checkEq(Integer.valueOf(ep1 + 1), Integer.valueOf(ep2), "bumpRendererEpoch increments");
            checkEq(Integer.valueOf(ep2), Integer.valueOf(VesselRuntime.currentRendererEpoch()), "current matches bump");

            check(VesselRuntime.resolveEntityRenderer(zombie, entityMap) == zombieRenderer2, "zombie refreshed -> r2");
            checkEq(Integer.valueOf(2), Integer.valueOf(entityMap.gets), "entityMap 2 gets after bump");
            check(VesselRuntime.resolveBlockEntityRenderer(furnace, blockMap) == furnaceRenderer2, "furnace refreshed");
            checkEq(Integer.valueOf(3), Integer.valueOf(blockMap.gets), "blockMap 3 gets after bump");
            check(VesselRuntime.resolveBlockEntityRenderer(furnace, blockMap) == furnaceRenderer2, "furnace hit -> r2");
            checkEq(Integer.valueOf(3), Integer.valueOf(blockMap.gets), "blockMap still 3 gets");

            // Stale epoch cache fill must not overwrite current epoch slot.
            entityMap.put(zombie, zombieRenderer1);
            VesselRuntime.cacheEntityRenderer(zombie, entityMap, ep1);
            check(
                zombie.marrow$cachedRenderer instanceof RendererCacheEntry
                    && ((RendererCacheEntry) zombie.marrow$cachedRenderer).renderer == zombieRenderer2
                    && ((RendererCacheEntry) zombie.marrow$cachedRenderer).map instanceof WeakReference<?>
                    && ((WeakReference<?>) ((RendererCacheEntry) zombie.marrow$cachedRenderer).map).get() == entityMap
                    && ((RendererCacheEntry) zombie.marrow$cachedRenderer).epoch == ep2,
                "stale cacheEntityRenderer ignored"
            );
            checkEq(Integer.valueOf(ep2), Integer.valueOf(zombie.marrow$rendererEpoch), "epoch unchanged");

            // Different map in the same epoch must miss the custom adapter cache and return map B's renderer.
            int entityGetsBeforeSwitch = entityMap.gets;
            CountingMap entityMapB = new CountingMap();
            Object zombieRendererB = new Object();
            entityMapB.put(zombie, zombieRendererB);
            check(
                VesselRuntime.resolveEntityRenderer(zombie, entityMapB) == zombieRendererB,
                "custom adapter resolves renderer from map B in same epoch"
            );
            checkEq(Integer.valueOf(1), Integer.valueOf(entityMapB.gets), "entityMapB queried once on miss");
            check(
                VesselRuntime.resolveEntityRenderer(zombie, entityMapB) == zombieRendererB,
                "custom adapter caches map B hit in same epoch"
            );
            checkEq(Integer.valueOf(1), Integer.valueOf(entityMapB.gets), "entityMapB still 1 get on hit");
            check(
                VesselRuntime.resolveEntityRenderer(zombie, entityMap) == zombieRenderer1,
                "custom adapter switching back to entityMap misses map B entry"
            );
            checkEq(Integer.valueOf(entityGetsBeforeSwitch + 1), Integer.valueOf(entityMap.gets), "entityMap queried on switch back");

            // Matching epoch cacheBlockEntityRenderer updates slot with map-bound RendererCacheEntry.
            FakeType chest = new FakeType("chest");
            Object chestRenderer = new Object();
            blockMap.put(chest, chestRenderer);
            check(VesselRuntime.cacheBlockEntityRenderer(chest, blockMap, ep2) == chestRenderer, "cacheBlockEntityRenderer");
            check(
                chest.marrow$cachedRenderer instanceof RendererCacheEntry
                    && ((RendererCacheEntry) chest.marrow$cachedRenderer).renderer == chestRenderer
                    && ((RendererCacheEntry) chest.marrow$cachedRenderer).map instanceof WeakReference<?>
                    && ((WeakReference<?>) ((RendererCacheEntry) chest.marrow$cachedRenderer).map).get() == blockMap
                    && ((RendererCacheEntry) chest.marrow$cachedRenderer).epoch == ep2
                    && chest.marrow$rendererEpoch == ep2,
                "chest slot filled"
            );

            // Null type returns null safely.
            check(VesselRuntime.resolveEntityRenderer(null, entityMap) == null, "null entity type");
            check(VesselRuntime.resolveBlockEntityRenderer(null, blockMap) == null, "null block entity type");
            check(VesselRuntime.cacheEntityRenderer(null, entityMap, ep2) == null, "null cache entity type");

            // Fallback cache when adapters are null.
            VesselRuntime.entityRendererCache = null;
            VesselRuntime.blockEntityRendererCache = null;
            CountingMap fbMap = new CountingMap();
            Object pigType = new Object();
            Object pigRenderer = new Object();
            Object barrelType = new Object();
            fbMap.put(pigType, pigRenderer);
            check(VesselRuntime.resolveEntityRenderer(pigType, fbMap) == pigRenderer, "fb entity miss");
            check(VesselRuntime.resolveEntityRenderer(pigType, fbMap) == pigRenderer, "fb entity hit");
            check(VesselRuntime.resolveBlockEntityRenderer(barrelType, fbMap) == null, "fb null miss");
            check(VesselRuntime.resolveBlockEntityRenderer(barrelType, fbMap) == null, "fb null hit");
            checkEq(Integer.valueOf(2), Integer.valueOf(fbMap.gets), "fb cached non-null and null");
            check(VesselRuntime.resolveEntityRenderer(new Object(), "not-a-map") == null, "non-Map returns null");

            VesselRuntime.bumpRendererEpoch();
            Field eFb = VesselRuntime.class.getDeclaredField("entityFallbackCache");
            Field bFb = VesselRuntime.class.getDeclaredField("blockEntityFallbackCache");
            eFb.setAccessible(true);
            bFb.setAccessible(true);
            check(eFb.get(null) == null && bFb.get(null) == null, "bumpRendererEpoch clears fallback caches");

            // Wraparound skips 0.
            Field epField = VesselRuntime.class.getDeclaredField("rendererEpoch");
            epField.setInt(null, Integer.MAX_VALUE);
            int wrapped = VesselRuntime.bumpRendererEpoch();
            checkEq(Integer.valueOf(Integer.MIN_VALUE), Integer.valueOf(wrapped), "MAX_VALUE wraps to MIN_VALUE");
            epField.setInt(null, -1);
            int skipped = VesselRuntime.bumpRendererEpoch();
            checkEq(Integer.valueOf(1), Integer.valueOf(skipped), "-1 wraps to 1 (skips 0)");
        } finally {
            VesselRuntime.entityRendererCache = prevEntity;
            VesselRuntime.blockEntityRendererCache = prevBlock;
            VesselRuntime.bumpRendererEpoch();
        }
    }

    private static void testOnTerrainDrawDelegates() {
        long prevMask = MarrowBridge.activeHooksMask;
        MarrowBridge.ErrorSink prevSink = MarrowBridge.errorSink;
        TerrainDrawHandler prevHandler = VesselRuntime.terrainDrawHandler;
        VesselRuntime.resetErrorsForTest();
        try {
            final AtomicInteger calls121 = new AtomicInteger();
            final AtomicInteger calls26 = new AtomicInteger();
            final double[] lastCam = new double[3];
            final int[] lastTag = new int[2];
            final boolean[] veto = new boolean[] { true };
            final boolean[] shouldThrow = new boolean[] { false };

            TerrainDrawHandler handler = new TerrainDrawHandler() {
                @Override
                public boolean onTerrainDraw(
                    Object lr, Object rt, double cx, double cy, double cz, Object mv, Object proj, int tag
                ) {
                    calls121.incrementAndGet();
                    lastCam[0] = cx;
                    lastCam[1] = cy;
                    lastCam[2] = cz;
                    lastTag[0] = tag;
                    if (shouldThrow[0]) {
                        throw new IllegalStateException("terrain 121 fail");
                    }
                    return veto[0];
                }

                @Override
                public boolean onTerrainDraw(Object sr, Object group, Object sampler, int tag) {
                    calls26.incrementAndGet();
                    lastTag[1] = tag;
                    if (shouldThrow[0]) {
                        throw new IllegalStateException("terrain 26 fail");
                    }
                    return veto[0];
                }
            };

            // Fast-gate skips when HOOK_TERRAIN_DRAW bit is 0.
            MarrowBridge.activeHooksMask = 0L;
            VesselRuntime.terrainDrawHandler = handler;
            check(!VesselRuntime.onTerrainDraw(null, null, 1.0, 2.0, 3.0, null, null, 12101), "121 gated off");
            check(!VesselRuntime.onTerrainDraw(null, null, null, 260102), "26 gated off");
            checkEq(Integer.valueOf(0), Integer.valueOf(calls121.get()), "121 handler not called when gated");
            checkEq(Integer.valueOf(0), Integer.valueOf(calls26.get()), "26 handler not called when gated");

            // Null handler returns false when bit is 1.
            MarrowBridge.activeHooksMask = VesselRuntime.HOOK_TERRAIN_DRAW;
            VesselRuntime.terrainDrawHandler = null;
            check(!VesselRuntime.onTerrainDraw(null, null, 1.0, 2.0, 3.0, null, null, 12101), "121 null handler");
            check(!VesselRuntime.onTerrainDraw(null, null, null, 260102), "26 null handler");

            // Active handler returns true and forwards args.
            VesselRuntime.terrainDrawHandler = handler;
            check(VesselRuntime.onTerrainDraw("lr", "solid", 10.5, 64.0, -3.25, "mv", "p", 12101), "121 veto true");
            check(lastCam[0] == 10.5 && lastCam[1] == 64.0 && lastCam[2] == -3.25 && lastTag[0] == 12101, "121 args");
            check(VesselRuntime.onTerrainDraw("sr", "opaque", "smp", 260102), "26 veto true");
            checkEq(Integer.valueOf(260102), Integer.valueOf(lastTag[1]), "26 tag");

            // Active handler returns false.
            veto[0] = false;
            check(!VesselRuntime.onTerrainDraw("lr", "custom", 0.0, 0.0, 0.0, "mv", "p", 12101), "121 veto false");
            check(!VesselRuntime.onTerrainDraw("sr", "custom", "smp", 260102), "26 veto false");

            // Throwing handler returns false and reports error (never silent).
            final AtomicInteger sinkCount = new AtomicInteger();
            MarrowBridge.errorSink = new MarrowBridge.ErrorSink() {
                @Override
                public void onHookError(String hook, Throwable error) {
                    sinkCount.incrementAndGet();
                }
            };
            shouldThrow[0] = true;
            check(!VesselRuntime.onTerrainDraw("lr", "solid", 0.0, 0.0, 0.0, "mv", "p", 12101), "121 throw returns false");
            check(!VesselRuntime.onTerrainDraw("sr", "opaque", "smp", 260102), "26 throw returns false");
            checkEq(Long.valueOf(2L), Long.valueOf(VesselRuntime.errorCount()), "errorCount == 2");
            checkEq(Integer.valueOf(2), Integer.valueOf(sinkCount.get()), "errorSink notified twice");
            check(VesselRuntime.lastError() instanceof IllegalStateException, "lastError captured");

            // Default TerrainDrawHandler methods return false.
            VesselRuntime.terrainDrawHandler = new TerrainDrawHandler() {};
            check(!VesselRuntime.onTerrainDraw(null, null, 0.0, 0.0, 0.0, null, null, 12101), "default 121 false");
            check(!VesselRuntime.onTerrainDraw(null, null, null, 260102), "default 26 false");
        } finally {
            MarrowBridge.activeHooksMask = prevMask;
            MarrowBridge.errorSink = prevSink;
            VesselRuntime.terrainDrawHandler = prevHandler;
            VesselRuntime.resetErrorsForTest();
        }
    }

    private static void checkConstantPool(byte[] bytes, String label, boolean allowReflect) throws IOException {
        List<String> utf8 = readConstantPoolUtf8(bytes);
        for (int i = 0; i < utf8.size(); i++) {
            String s = utf8.get(i);
            boolean badReflect = !allowReflect && s.contains("java/lang/reflect/");
            if (badReflect
                || s.contains("sun/misc/Unsafe")
                || s.contains("jdk/internal/")
                || s.contains("java/lang/foreign/")
                || s.contains("java/awt/")
                || s.contains("javax/swing/")
                || s.contains("java/util/logging/")
                || s.contains("org/lwjgl/")
                || s.contains("org/spongepowered/")) {
                fail("Forbidden reference in " + label + " constant pool: " + s);
            }
        }
    }

    private static void assertPoolsNull(String label) throws Exception {
        String[] fields = new String[] { "QUAD_POOL", "BAKED_QUAD_POOL", "SHAPE_POOL", "VERTEX_INTERN_POOL" };
        for (int i = 0; i < fields.length; i++) {
            Field f = VesselRuntime.class.getDeclaredField(fields[i]);
            f.setAccessible(true);
            check(f.get(null) == null, fields[i] + " == null (" + label + ")");
        }
    }

    private static void assertFieldNull(String fieldName, String label) throws Exception {
        Field f = VesselRuntime.class.getDeclaredField(fieldName);
        f.setAccessible(true);
        check(f.get(null) == null, fieldName + " == null (" + label + ")");
    }

    private static int[] makeQuad(int seed) {
        int[] arr = new int[32];
        for (int i = 0; i < 32; i++) {
            arr[i] = seed * 31 + i;
        }
        return arr;
    }

    private static Path locateSpecBlood() {
        String explicit = System.getProperty("marrow.spec.blood");
        if (explicit != null && !explicit.isEmpty()) {
            return Paths.get(explicit);
        }
        String root = System.getProperty("marrow.repo.root");
        if (root != null && !root.isEmpty()) {
            return Paths.get(root, "packages", "core", "patch", "spec.blood");
        }
        Path cur = Paths.get(System.getProperty("user.dir", ".")).toAbsolutePath();
        for (int i = 0; i < 10 && cur != null; i++) {
            Path candidate = cur.resolve("packages").resolve("core").resolve("patch").resolve("spec.blood");
            if (Files.isRegularFile(candidate)) {
                return candidate;
            }
            cur = cur.getParent();
        }
        return null;
    }

    private static String extractFunctionBody(String src, String signature) {
        int start = src.indexOf(signature);
        if (start < 0) {
            return null;
        }
        int open = src.indexOf('{', start);
        if (open < 0) {
            return null;
        }
        int depth = 0;
        boolean inString = false;
        boolean escaped = false;
        for (int i = open; i < src.length(); i++) {
            char c = src.charAt(i);
            if (inString) {
                if (escaped) {
                    escaped = false;
                } else if (c == '\\') {
                    escaped = true;
                } else if (c == '"') {
                    inString = false;
                }
                continue;
            }
            if (c == '"') {
                inString = true;
            } else if (c == '{') {
                depth++;
            } else if (c == '}') {
                depth--;
                if (depth == 0) {
                    return src.substring(open + 1, i);
                }
            }
        }
        return null;
    }

    private static List<Map<String, String>> extractPatchTargets(String fnBody) {
        List<Map<String, String>> out = new ArrayList<Map<String, String>>();
        int pos = 0;
        while (true) {
            int idx = fnBody.indexOf("PatchTarget", pos);
            if (idx < 0) {
                break;
            }
            int open = fnBody.indexOf('{', idx);
            if (open < 0) {
                break;
            }
            String before = fnBody.substring(idx + "PatchTarget".length(), open).trim();
            if (!before.isEmpty()) {
                pos = idx + "PatchTarget".length();
                continue;
            }
            int close = fnBody.indexOf('}', open);
            if (close < 0) {
                break;
            }
            String block = fnBody.substring(open + 1, close);
            Map<String, String> map = new HashMap<String, String>();
            Matcher m = FIELD_STR.matcher(block);
            while (m.find()) {
                map.put(m.group(1), m.group(2));
            }
            if (map.containsKey("helper_class")) {
                out.add(map);
            }
            pos = close + 1;
        }
        return out;
    }

    private static Set<String> collectPublicStaticDescriptors(Class<?> cls) {
        Set<String> out = new HashSet<String>();
        Method[] methods = cls.getDeclaredMethods();
        for (int i = 0; i < methods.length; i++) {
            Method m = methods[i];
            int mods = m.getModifiers();
            if (Modifier.isPublic(mods) && Modifier.isStatic(mods)) {
                out.add(m.getName() + methodDescriptor(m));
            }
        }
        return out;
    }

    private static String methodDescriptor(Method m) {
        StringBuilder sb = new StringBuilder();
        sb.append('(');
        Class<?>[] params = m.getParameterTypes();
        for (int i = 0; i < params.length; i++) {
            sb.append(typeDescriptor(params[i]));
        }
        sb.append(')');
        sb.append(typeDescriptor(m.getReturnType()));
        return sb.toString();
    }

    private static String typeDescriptor(Class<?> type) {
        if (type == void.class) {
            return "V";
        }
        if (type == boolean.class) {
            return "Z";
        }
        if (type == byte.class) {
            return "B";
        }
        if (type == char.class) {
            return "C";
        }
        if (type == short.class) {
            return "S";
        }
        if (type == int.class) {
            return "I";
        }
        if (type == long.class) {
            return "J";
        }
        if (type == float.class) {
            return "F";
        }
        if (type == double.class) {
            return "D";
        }
        if (type.isArray()) {
            return type.getName().replace('.', '/');
        }
        return "L" + type.getName().replace('.', '/') + ";";
    }

    private static byte[] readClassBytes(Class<?> cls) throws IOException {
        String res = "/" + cls.getName().replace('.', '/') + ".class";
        InputStream in = cls.getResourceAsStream(res);
        if (in == null) {
            return null;
        }
        try {
            ByteArrayOutputStream bos = new ByteArrayOutputStream();
            byte[] buf = new byte[4096];
            int n;
            while ((n = in.read(buf)) >= 0) {
                bos.write(buf, 0, n);
            }
            return bos.toByteArray();
        } finally {
            in.close();
        }
    }

    private static List<String> readConstantPoolUtf8(byte[] classBytes) throws IOException {
        List<String> out = new ArrayList<String>();
        DataInputStream dis = new DataInputStream(new java.io.ByteArrayInputStream(classBytes));
        dis.readInt(); // magic
        dis.readUnsignedShort(); // minor
        dis.readUnsignedShort(); // major
        int cpCount = dis.readUnsignedShort();
        for (int i = 1; i < cpCount; i++) {
            int tag = dis.readUnsignedByte();
            switch (tag) {
                case 1:
                    out.add(dis.readUTF());
                    break;
                case 3:
                case 4:
                case 9:
                case 10:
                case 11:
                case 12:
                case 18:
                    dis.skipBytes(4);
                    break;
                case 5:
                case 6:
                    dis.skipBytes(8);
                    i++;
                    break;
                case 7:
                case 8:
                case 16:
                    dis.skipBytes(2);
                    break;
                case 15:
                    dis.skipBytes(3);
                    break;
                default:
                    throw new IOException("Unexpected constant pool tag " + tag);
            }
        }
        return out;
    }

    private static void testDefaultHooksNonNullAndInstall() {
        // Must run first before any other test touches the 6 static hook slots.
        check(VesselRuntime.stateFieldBinder != null, "default stateFieldBinder non-null");
        check(VesselRuntime.quadKeyExtractor != null, "default quadKeyExtractor non-null");
        check(VesselRuntime.shapeKeyExtractor != null, "default shapeKeyExtractor non-null");
        check(VesselRuntime.entityRendererCache != null, "default entityRendererCache non-null");
        check(VesselRuntime.blockEntityRendererCache != null, "default blockEntityRendererCache non-null");
        check(VesselRuntime.terrainDrawHandler != null, "default terrainDrawHandler non-null");

        check(VesselRuntime.stateFieldBinder == VesselRuntime.DEFAULT_STATE_FIELD_BINDER, "stateFieldBinder is DEFAULT");
        check(VesselRuntime.quadKeyExtractor == VesselRuntime.DEFAULT_QUAD_KEY_EXTRACTOR, "quadKeyExtractor is DEFAULT");
        check(VesselRuntime.shapeKeyExtractor == VesselRuntime.DEFAULT_SHAPE_KEY_EXTRACTOR, "shapeKeyExtractor is DEFAULT");
        check(VesselRuntime.entityRendererCache == VesselRuntime.DEFAULT_ENTITY_RENDERER_CACHE, "entityRendererCache is DEFAULT");
        check(VesselRuntime.blockEntityRendererCache == VesselRuntime.DEFAULT_BLOCK_ENTITY_RENDERER_CACHE, "blockEntityRendererCache is DEFAULT");
        check(VesselRuntime.terrainDrawHandler == VesselRuntime.DEFAULT_TERRAIN_DRAW_HANDLER, "terrainDrawHandler is DEFAULT");

        long prevMask = MarrowBridge.activeHooksMask;
        try {
            MarrowBridge.activeHooksMask = VesselRuntime.HOOK_TERRAIN_DRAW;
            check(!VesselRuntime.onTerrainDraw(null, null, 0.0, 0.0, 0.0, null, null, 12101), "default terrain 121 no veto");
            check(!VesselRuntime.onTerrainDraw(null, null, null, 260102), "default terrain 26 no veto");

            StateFieldBinder customBinder = new StateFieldBinder() {
                @Override
                public void bind(Object sh, SharedStateMatrix m, int idx) {}
            };
            StructuralKeyExtractor customQuad = new StructuralKeyExtractor() {
                @Override
                public Object extractKey(Object v) {
                    return v;
                }
            };
            VesselRuntime.install(customBinder, customQuad, null, null, null, null);
            check(VesselRuntime.stateFieldBinder == customBinder, "install sets custom stateFieldBinder");
            check(VesselRuntime.quadKeyExtractor == customQuad, "install sets custom quadKeyExtractor");
            check(VesselRuntime.shapeKeyExtractor == VesselRuntime.DEFAULT_SHAPE_KEY_EXTRACTOR, "install null -> default shape");
            check(VesselRuntime.entityRendererCache == VesselRuntime.DEFAULT_ENTITY_RENDERER_CACHE, "install null -> default entity");
            check(VesselRuntime.blockEntityRendererCache == VesselRuntime.DEFAULT_BLOCK_ENTITY_RENDERER_CACHE, "install null -> default block");
            check(VesselRuntime.terrainDrawHandler == VesselRuntime.DEFAULT_TERRAIN_DRAW_HANDLER, "install null -> default terrain");

            VesselRuntime.installDefaultHooks();
            check(VesselRuntime.stateFieldBinder == VesselRuntime.DEFAULT_STATE_FIELD_BINDER, "installDefaultHooks restores binder");
            check(VesselRuntime.quadKeyExtractor == VesselRuntime.DEFAULT_QUAD_KEY_EXTRACTOR, "installDefaultHooks restores quad");
        } finally {
            MarrowBridge.activeHooksMask = prevMask;
            VesselRuntime.installDefaultHooks();
        }
    }

    private static void testDefaultStateFieldBinderZeroWeakKeyFallback() throws Exception {
        StateFieldBinder prevBinder = VesselRuntime.stateFieldBinder;
        VesselRuntime.stateFieldBinder = VesselRuntime.DEFAULT_STATE_FIELD_BINDER;
        VesselRuntime.clearInstalledStateFallbackForTest();
        VesselRuntime.resetDedupCounters();
        VesselRuntime.resetErrorsForTest();
        try {
            verifyStateVariant("inherited-matrix-idx", new StateFactory() {
                @Override
                public Object create(String label) {
                    return new InjectedStateSub(label);
                }
            });
            verifyStateVariant("private-stateMatrix-stateIndex", new StateFactory() {
                @Override
                public Object create(String label) {
                    return new PrivateInjectedState(label);
                }
            });
            verifyStateVariant("compactState-neighbors", new StateFactory() {
                @Override
                public Object create(String label) {
                    return new CompactPairState(label);
                }
            });
            verifyStateVariant("single-compactState-slot", new StateFactory() {
                @Override
                public Object create(String label) {
                    return new CompactSlotState(label);
                }
            });

            // 26.1.2 neighbor matrix binding with default binder also stays at 0 weak-key fallbacks.
            InjectedStateSub s0 = new InjectedStateSub("m0");
            InjectedStateSub s1 = new InjectedStateSub("m1");
            VesselRuntime.installCompactNeighborMatrix(s0, new Object[][] { new Object[] { s0, s1 } });
            VesselRuntime.installCompactNeighborMatrix(s1, new Object[][] { new Object[] { s0, s1 } });
            check(s0.marrow$matrix != null && s0.marrow$matrix == s1.marrow$matrix, "26 default binder shared matrix");
            checkEq(Integer.valueOf(0), Integer.valueOf(s0.marrow$stateIdx), "26 default binder s0 idx");
            checkEq(Integer.valueOf(1), Integer.valueOf(s1.marrow$stateIdx), "26 default binder s1 idx");

            checkEq(Long.valueOf(0L), Long.valueOf(VesselRuntime.weakKeyFallbacks()), "0 weakKeyFallbacks on injected states");
            checkEq(Long.valueOf(0L), Long.valueOf(VesselRuntime.weakKeyAllocations()), "0 weakKeyAllocations on injected states");
            assertFieldNull("stateFallbackCache", "injected states never create stateFallbackCache");

            // Un-injected class (no marrow$* fields) safely falls back without breaking lookups,
            // AND repeated lookups allocate 0 WeakIdentityKey objects via IdentityProbe.
            FakeState u0 = new FakeState("u0");
            FakeState u1 = new FakeState("u1");
            Map<Map<String, Object>, FakeState> uMap = new LinkedHashMap<Map<String, Object>, FakeState>();
            uMap.put(Collections.<String, Object>singletonMap("lit", Boolean.FALSE), u0);
            uMap.put(Collections.<String, Object>singletonMap("lit", Boolean.TRUE), u1);
            VesselRuntime.installCompactNeighbours(u0, uMap);
            VesselRuntime.installCompactNeighbours(u1, uMap);
            long allocsAfterInstall = VesselRuntime.weakKeyAllocations();
            check(VesselRuntime.weakKeyFallbacks() >= 2L, "un-injected state records fallback");
            for (int i = 0; i < 10_000; i++) {
                Object next = VesselRuntime.lookupNeighbour(u0, "lit", Boolean.TRUE);
                if (next != u1) {
                    fail("un-injected fallback lookup mismatch at " + i);
                    break;
                }
            }
            passed++;
            checkEq(
                Long.valueOf(allocsAfterInstall),
                Long.valueOf(VesselRuntime.weakKeyAllocations()),
                "0 WeakIdentityKey allocations across 10k fallback lookups"
            );
            checkEq(Long.valueOf(0L), Long.valueOf(VesselRuntime.errorCount()), "0 errors in default state binder");
        } finally {
            VesselRuntime.stateFieldBinder = prevBinder;
            VesselRuntime.clearInstalledStateFallbackForTest();
            VesselRuntime.resetDedupCounters();
            VesselRuntime.resetErrorsForTest();
        }
    }

    private static void verifyStateVariant(String label, StateFactory factory) {
        String[] p0 = new String[] { "n", "s" };
        String[] p1 = new String[] { "0", "1", "2" };
        Boolean[] p2 = new Boolean[] { Boolean.FALSE, Boolean.TRUE };
        Map<Map<String, Object>, Object> full = new LinkedHashMap<Map<String, Object>, Object>();
        List<Object> list = new ArrayList<Object>(12);
        for (int i = 0; i < 2; i++) {
            for (int j = 0; j < 3; j++) {
                for (int k = 0; k < 2; k++) {
                    Map<String, Object> key = new LinkedHashMap<String, Object>();
                    key.put("facing", p0[i]);
                    key.put("age", p1[j]);
                    key.put("lit", p2[k]);
                    Object st = factory.create(label + ":" + i + "," + j + "," + k);
                    full.put(key, st);
                    list.add(st);
                }
            }
        }
        for (int i = 0; i < list.size(); i++) {
            VesselRuntime.installCompactNeighbours(list.get(i), full);
        }
        final Object s0 = list.get(0);
        SharedStateMatrix shared = VesselRuntime.installedMatrixOf(s0);
        check(shared != null && shared.isCartesian(), label + " shared matrix installed");
        for (int i = 0; i < list.size(); i++) {
            if (VesselRuntime.installedMatrixOf(list.get(i)) != shared
                || VesselRuntime.installedStateIndexOf(list.get(i)) != i) {
                fail(label + " slot mismatch at " + i);
                return;
            }
        }
        passed++;
        for (int r = 0; r < 2_500; r++) {
            int src = r % 12;
            int targetAge = r % 3;
            int expected = (src / 6) * 6 + targetAge * 2 + (src & 1);
            Object got = VesselRuntime.lookupNeighbour(list.get(src), "age", p1[targetAge]);
            if (got != list.get(expected)) {
                fail(label + " lookup mismatch at r=" + r);
                return;
            }
        }
        passed++;
        check(VesselRuntime.lookupNeighbour(s0, "unknown_prop", "x") == null, label + " unknown prop -> null");
        check(VesselRuntime.lookupNeighbour(factory.create("unbound"), "age", "0") == null, label + " unbound -> null");
        check(VesselRuntime.installedMatrixOf(factory.create("unbound2")) == null, label + " unbound matrix -> null");
        checkEq(Integer.valueOf(-1), Integer.valueOf(VesselRuntime.installedStateIndexOf(factory.create("unbound3"))),
            label + " unbound idx -> -1");
        expectThrows(IllegalArgumentException.class, label + " invalid val throws", new Action() {
            @Override
            public void run() {
                VesselRuntime.lookupNeighbour(s0, "age", "99");
            }
        });
        expectThrows(IllegalArgumentException.class, label + " null val throws", new Action() {
            @Override
            public void run() {
                VesselRuntime.lookupNeighbour(s0, "age", null);
            }
        });
    }

    private static void testDefaultQuadDedup10kAndVertexInterning() throws Exception {
        StructuralKeyExtractor prevQuad = VesselRuntime.quadKeyExtractor;
        VesselRuntime.quadKeyExtractor = VesselRuntime.DEFAULT_QUAD_KEY_EXTRACTOR;
        VesselRuntime.endReload();
        VesselRuntime.resetDedupCounters();
        VesselRuntime.resetErrorsForTest();
        try {
            VesselRuntime.beginReload();
            Object[] sprites = new Object[10];
            for (int i = 0; i < sprites.length; i++) {
                sprites[i] = new Object();
            }
            FakeDirection[] dirs = FakeDirection.values();
            final int unique = 200;
            final int total = 10_000;
            SyntheticBakedQuad[] canonical = new SyntheticBakedQuad[unique];
            for (int i = 0; i < total; i++) {
                int u = i % unique;
                SyntheticBakedQuad q = new SyntheticBakedQuad(
                    makeQuad(u),
                    (u % 5) - 1,
                    dirs[u % dirs.length],
                    sprites[u % sprites.length],
                    (u & 1) == 0
                );
                Object interned = VesselRuntime.internBakedQuad(q);
                if (canonical[u] == null) {
                    canonical[u] = (SyntheticBakedQuad) interned;
                } else if (interned != canonical[u]) {
                    fail("quad dedup divergence at i=" + i + " u=" + u);
                    break;
                }
            }
            passed++;
            long hits = VesselRuntime.quadDedupHits();
            long misses = VesselRuntime.quadDedupMisses();
            double hitRate = (double) hits / (double) (hits + misses);
            checkEq(Long.valueOf(total - unique), Long.valueOf(hits), "10k quad hits");
            checkEq(Long.valueOf(unique), Long.valueOf(misses), "10k quad misses");
            check(hitRate >= 0.80d, "10k quad hit rate >= 80% (got " + hitRate + ")");
            checkEq(Long.valueOf(unique), Long.valueOf(VesselRuntime.retainedBakedQuadCount()), "retainedBakedQuadCount == 200");
            checkEq(Long.valueOf(unique), Long.valueOf(VesselRuntime.retainedVertexCount()), "retainedVertexCount == 200");
            check(VesselRuntime.vertexInternHits() == total - unique, "in-place vertexInternHits == 9800");
            check(VesselRuntime.bytesSaved() > 0L, "quad bytesSaved > 0");

            // Distinguish tintIndex, direction, sprite, shade, and vertices while still interning int[] in-place.
            Object spriteA = new Object();
            Object spriteB = new Object();
            SyntheticBakedQuad base = new SyntheticBakedQuad(makeQuad(9001), -1, FakeDirection.UP, spriteA, true);
            SyntheticBakedQuad same = new SyntheticBakedQuad(makeQuad(9001), -1, FakeDirection.UP, spriteA, true);
            SyntheticBakedQuad diffTint = new SyntheticBakedQuad(makeQuad(9001), 0, FakeDirection.UP, spriteA, true);
            SyntheticBakedQuad diffDir = new SyntheticBakedQuad(makeQuad(9001), -1, FakeDirection.DOWN, spriteA, true);
            SyntheticBakedQuad diffSprite = new SyntheticBakedQuad(makeQuad(9001), -1, FakeDirection.UP, spriteB, true);
            SyntheticBakedQuad diffShade = new SyntheticBakedQuad(makeQuad(9001), -1, FakeDirection.UP, spriteA, false);
            int[] tweaked = makeQuad(9001);
            tweaked[17] ^= 1;
            SyntheticBakedQuad diffVerts = new SyntheticBakedQuad(tweaked, -1, FakeDirection.UP, spriteA, true);
            SyntheticBakedQuad nullVerts = new SyntheticBakedQuad(null, -1, FakeDirection.UP, spriteA, true);

            check(VesselRuntime.internBakedQuad(base) == base, "base quad canonical");
            check(VesselRuntime.internBakedQuad(same) == base, "identical quad returns base");
            check(same.vertices == base.vertices, "identical quad int[] interned in-place");
            check(VesselRuntime.internBakedQuad(diffTint) == diffTint && diffTint != base, "diff tintIndex distinct");
            check(diffTint.vertices == base.vertices, "diff tintIndex still shares interned int[] vertices");
            check(VesselRuntime.internBakedQuad(diffDir) == diffDir && diffDir != base, "diff direction distinct");
            check(diffDir.vertices == base.vertices, "diff direction still shares interned int[] vertices");
            check(VesselRuntime.internBakedQuad(diffSprite) == diffSprite && diffSprite != base, "diff sprite distinct");
            check(VesselRuntime.internBakedQuad(diffShade) == diffShade && diffShade != base, "diff shade distinct");
            check(VesselRuntime.internBakedQuad(diffVerts) == diffVerts && diffVerts != base, "diff vertices distinct");
            check(VesselRuntime.internBakedQuad(nullVerts) == nullVerts, "null vertices skipped cleanly");

            // General layout subclass with extra fields (lightEmission, hasAmbientOcclusion).
            ExtendedBakedQuad ex1 = new ExtendedBakedQuad(makeQuad(9002), 1, FakeDirection.NORTH, spriteA, true, 15, true);
            ExtendedBakedQuad ex2 = new ExtendedBakedQuad(makeQuad(9002), 1, FakeDirection.NORTH, spriteA, true, 15, true);
            ExtendedBakedQuad ex3 = new ExtendedBakedQuad(makeQuad(9002), 1, FakeDirection.NORTH, spriteA, true, 7, true);
            ExtendedBakedQuad ex4 = new ExtendedBakedQuad(makeQuad(9002), 1, FakeDirection.NORTH, spriteA, true, 15, false);
            check(VesselRuntime.internBakedQuad(ex1) == ex1, "extended quad canonical");
            check(VesselRuntime.internBakedQuad(ex2) == ex1, "extended quad duplicate dedups");
            check(VesselRuntime.internBakedQuad(ex3) == ex3, "extended quad diff light distinct");
            check(VesselRuntime.internBakedQuad(ex4) == ex4, "extended quad diff AO distinct");

            // Multi-int[] layout picks the first int[] with length >= 32 (plus getVertices support).
            MultiIntArrayQuad mq1 = new MultiIntArrayQuad(new int[] { 1, 2 }, makeQuad(9003), 3);
            MultiIntArrayQuad mq2 = new MultiIntArrayQuad(new int[] { 1, 2 }, makeQuad(9003), 3);
            MultiIntArrayQuad mq3 = new MultiIntArrayQuad(new int[] { 1, 3 }, makeQuad(9003), 3);
            check(VesselRuntime.internBakedQuad(mq1) == mq1, "multi-int[] quad canonical");
            check(VesselRuntime.internBakedQuad(mq2) == mq1, "multi-int[] quad dedups");
            check(mq3 != mq1 && VesselRuntime.internBakedQuad(mq3) == mq3, "multi-int[] quad diff header distinct");
            check(mq3.verts == mq1.verts, "multi-int[] quad length>=32 field interned in-place");

            // Value-equality quad (no int[], like a 26.1.2 record) dedups directly via equals/hashCode.
            ValueQuad vq1 = new ValueQuad(123, 456L);
            ValueQuad vq2 = new ValueQuad(123, 456L);
            check(VesselRuntime.internBakedQuad(vq1) == vq1, "value quad canonical");
            check(VesselRuntime.internBakedQuad(vq2) == vq1, "value quad dedups");

            // Unsupported identity-only object is skipped (not retained).
            long beforeUnsupported = VesselRuntime.retainedBakedQuadCount();
            IdentityQuad iq = new IdentityQuad(77);
            check(VesselRuntime.internBakedQuad(iq) == iq, "unsupported identity quad untouched");
            checkEq(Long.valueOf(beforeUnsupported), Long.valueOf(VesselRuntime.retainedBakedQuadCount()),
                "unsupported quad not retained");

            // onWorldUnload releases the weak vertex pool while onResourceReload clears all pools.
            check(VesselRuntime.retainedVertexCount() > 0L, "vertex pool populated before onWorldUnload");
            VesselRuntime.onWorldUnload();
            checkEq(Long.valueOf(0L), Long.valueOf(VesselRuntime.retainedVertexCount()), "onWorldUnload clears vertex pool");
            VesselRuntime.onResourceReload();
            check(!VesselRuntime.isReloadActive(), "onResourceReload ends reload");
            check(!VesselRuntime.hasRetainedPools(), "onResourceReload clears all pools");
            checkEq(Long.valueOf(0L), Long.valueOf(VesselRuntime.retainedEntryCount()), "onResourceReload retained == 0");
            assertPoolsNull("after onResourceReload (quad)");
            checkEq(Long.valueOf(0L), Long.valueOf(VesselRuntime.errorCount()), "0 errors in quad dedup");
        } finally {
            VesselRuntime.quadKeyExtractor = prevQuad;
            VesselRuntime.endReload();
            VesselRuntime.resetDedupCounters();
            VesselRuntime.resetErrorsForTest();
        }
    }

    private static void testDefaultShapeDedup10kAndCleanup() throws Exception {
        StructuralKeyExtractor prevShape = VesselRuntime.shapeKeyExtractor;
        VesselRuntime.shapeKeyExtractor = VesselRuntime.DEFAULT_SHAPE_KEY_EXTRACTOR;
        VesselRuntime.endReload();
        VesselRuntime.resetDedupCounters();
        VesselRuntime.resetErrorsForTest();
        try {
            VesselRuntime.beginReload();
            final int unique = 200;
            final int total = 10_000;
            SyntheticArrayShape[] canonical = new SyntheticArrayShape[unique];
            for (int i = 0; i < total; i++) {
                int u = i % unique;
                SyntheticArrayShape sh = makeSyntheticShape(u, false);
                Object interned = VesselRuntime.internVoxelShape(sh);
                if (canonical[u] == null) {
                    canonical[u] = (SyntheticArrayShape) interned;
                } else if (interned != canonical[u]) {
                    fail("shape dedup divergence at i=" + i + " u=" + u);
                    break;
                }
            }
            passed++;
            long hits = VesselRuntime.shapeDedupHits();
            long misses = VesselRuntime.shapeDedupMisses();
            double hitRate = (double) hits / (double) (hits + misses);
            checkEq(Long.valueOf(total - unique), Long.valueOf(hits), "10k shape hits");
            checkEq(Long.valueOf(unique), Long.valueOf(misses), "10k shape misses");
            check(hitRate >= 0.80d, "10k shape hit rate >= 80% (got " + hitRate + ")");
            checkEq(Long.valueOf(unique), Long.valueOf(VesselRuntime.retainedShapeCount()), "retainedShapeCount == 200");

            // Lazily populated VoxelShape[] faces cache does not prevent deduplication.
            SyntheticArrayShape withFaces = makeSyntheticShape(5, true);
            check(VesselRuntime.internVoxelShape(withFaces) == canonical[5], "faces cache ignored during shape dedup");

            // Negative zero vs positive zero coordinates normalize identically.
            RawDoubleArrayShape negZero = new RawDoubleArrayShape(new double[] { -0.0, 1.0 }, new double[] { 0.0, 1.0 }, new double[] { 0.0, 1.0 });
            RawDoubleArrayShape posZero = new RawDoubleArrayShape(new double[] { 0.0, 1.0 }, new double[] { 0.0, 1.0 }, new double[] { 0.0, 1.0 });
            RawDoubleArrayShape tinyDiff = new RawDoubleArrayShape(new double[] { 0.0, 1.0 + 1e-9 }, new double[] { 0.0, 1.0 }, new double[] { 0.0, 1.0 });
            check(VesselRuntime.dedupShape(negZero) == negZero, "negZero shape canonical");
            check(VesselRuntime.dedupShape(posZero) == negZero, "-0.0 and +0.0 shape dedup");
            check(VesselRuntime.dedupShape(tinyDiff) == tinyDiff, "1e-9 coordinate difference stays distinct");

            // Distinct BitSet bit and discrete bounds stay distinct.
            BitSet bsA = new BitSet();
            bsA.set(0);
            bsA.set(3);
            BitSet bsB = new BitSet();
            bsB.set(0);
            bsB.set(4);
            ToArrayDoubleList ax = new ToArrayDoubleList(new double[] { 0.0, 0.5, 1.0 });
            SyntheticArrayShape bitA = new SyntheticArrayShape(new SyntheticBitSetDiscreteShape(2, 2, 2, bsA, 0, 0, 0, 2, 2, 2), ax, ax, ax);
            SyntheticArrayShape bitACopy = new SyntheticArrayShape(new SyntheticBitSetDiscreteShape(2, 2, 2, (BitSet) bsA.clone(), 0, 0, 0, 2, 2, 2), ax, ax, ax);
            SyntheticArrayShape bitB = new SyntheticArrayShape(new SyntheticBitSetDiscreteShape(2, 2, 2, bsB, 0, 0, 0, 2, 2, 2), ax, ax, ax);
            SyntheticArrayShape boundsDiff = new SyntheticArrayShape(new SyntheticBitSetDiscreteShape(2, 2, 2, bsA, 1, 0, 0, 2, 2, 2), ax, ax, ax);
            check(VesselRuntime.internVoxelShape(bitA) == bitA, "bitA canonical");
            check(VesselRuntime.internVoxelShape(bitACopy) == bitA, "bitACopy dedups");
            check(VesselRuntime.internVoxelShape(bitB) == bitB, "diff BitSet distinct");
            check(VesselRuntime.internVoxelShape(boundsDiff) == boundsDiff, "diff discrete bounds distinct");

            // List<Double>-based shape deduplicates cleanly; cyclic and opaque objects are skipped safely.
            ListShape ls1 = new ListShape(Arrays.asList(Double.valueOf(0.0), Double.valueOf(0.25), Double.valueOf(1.0)));
            ListShape ls2 = new ListShape(Arrays.asList(Double.valueOf(0.0), Double.valueOf(0.25), Double.valueOf(1.0)));
            ListShape ls3 = new ListShape(Arrays.asList(Double.valueOf(0.0), Double.valueOf(0.50), Double.valueOf(1.0)));
            check(VesselRuntime.dedupShape(ls1) == ls1, "ListShape canonical");
            check(VesselRuntime.dedupShape(ls2) == ls1, "ListShape dedups");
            check(VesselRuntime.dedupShape(ls3) == ls3, "ListShape diff distinct");

            CyclicShape cyc = new CyclicShape(new double[] { 0.0, 1.0 });
            cyc.next = cyc;
            check(VesselRuntime.dedupShape(cyc) == cyc, "cyclic shape skipped without StackOverflowError");
            Object plain = new Object();
            check(VesselRuntime.dedupShape(plain) == plain, "plain Object skipped");

            // onShutdown clears pools, fallback state cache, renderer fallback caches, and pending DFU set.
            VesselRuntime.stateFieldBinder = null;
            FakeState fs = new FakeState("shutdown-state");
            VesselRuntime.installCompactNeighbours(fs, Collections.singletonMap(Collections.<Object, Object>emptyMap(), fs));
            VesselRuntime.stateFieldBinder = VesselRuntime.DEFAULT_STATE_FIELD_BINDER;
            VesselRuntime.resolveEntityRenderer(new Object(), Collections.emptyMap());
            VesselRuntime.deferDataFixerOptimize(Collections.singleton("chunk"));

            VesselRuntime.onShutdown();
            check(!VesselRuntime.isReloadActive(), "onShutdown ends reload");
            check(!VesselRuntime.hasRetainedPools(), "onShutdown hasRetainedPools false");
            checkEq(Long.valueOf(0L), Long.valueOf(VesselRuntime.retainedEntryCount()), "onShutdown retained == 0");
            assertPoolsNull("after onShutdown");
            assertFieldNull("stateFallbackCache", "after onShutdown");
            assertFieldNull("entityFallbackCache", "after onShutdown");
            assertFieldNull("blockEntityFallbackCache", "after onShutdown");
            check(VesselRuntime.pendingOptimizeTypes().isEmpty(), "onShutdown clears pendingOptimizeTypes");
            checkEq(Long.valueOf(0L), Long.valueOf(VesselRuntime.errorCount()), "0 errors in shape dedup");
        } finally {
            VesselRuntime.shapeKeyExtractor = prevShape;
            VesselRuntime.installDefaultHooks();
            VesselRuntime.onShutdown();
            VesselRuntime.resetDedupCounters();
            VesselRuntime.resetErrorsForTest();
        }
    }

    private static void testDefaultRendererCacheZeroWeakKeyFallback() throws Exception {
        VesselRuntime.installDefaultHooks();
        VesselRuntime.bumpRendererEpoch();
        VesselRuntime.resetDedupCounters();
        VesselRuntime.resetErrorsForTest();
        try {
            int ep1 = VesselRuntime.currentRendererEpoch();
            FakeType zombie = new FakeType("zombie-def");
            FakeType furnace = new FakeType("furnace-def");
            Object r1 = new Object();
            Object r2 = new Object();
            CountingMap eMap = new CountingMap();
            eMap.put(zombie, r1);
            CountingMap bMap = new CountingMap();
            bMap.put(furnace, null);

            check(VesselRuntime.resolveEntityRenderer(zombie, eMap) == r1, "def renderer zombie miss");
            check(VesselRuntime.resolveEntityRenderer(zombie, eMap) == r1, "def renderer zombie hit");
            checkEq(Integer.valueOf(1), Integer.valueOf(eMap.gets), "def renderer 1 entity get");
            checkEq(Integer.valueOf(ep1), Integer.valueOf(zombie.marrow$rendererEpoch), "def renderer stamped epoch");
            check(
                zombie.marrow$cachedRenderer instanceof RendererCacheEntry
                    && ((RendererCacheEntry) zombie.marrow$cachedRenderer).renderer == r1
                    && ((RendererCacheEntry) zombie.marrow$cachedRenderer).map == eMap
                    && ((RendererCacheEntry) zombie.marrow$cachedRenderer).epoch == ep1,
                "def renderer wrote RendererCacheEntry(eMap, ep1, r1)"
            );
            check(VesselRuntime.DEFAULT_ENTITY_RENDERER_CACHE.getRenderer(zombie) == r1, "def renderer adapter unwraps entry");
            checkEq(Integer.valueOf(ep1), Integer.valueOf(VesselRuntime.DEFAULT_ENTITY_RENDERER_CACHE.getEpoch(zombie)), "def renderer adapter reads entry epoch");

            check(VesselRuntime.resolveBlockEntityRenderer(furnace, bMap) == null, "def renderer null miss");
            check(VesselRuntime.resolveBlockEntityRenderer(furnace, bMap) == null, "def renderer null hit");
            checkEq(Integer.valueOf(1), Integer.valueOf(bMap.gets), "def renderer cached null");

            checkEq(Long.valueOf(0L), Long.valueOf(VesselRuntime.weakKeyFallbacks()), "0 weakKeyFallbacks for injected renderer types");
            checkEq(Long.valueOf(0L), Long.valueOf(VesselRuntime.weakKeyAllocations()), "0 weakKeyAllocations for injected renderer types");
            assertFieldNull("entityFallbackCache", "def renderer entityFallbackCache null");
            assertFieldNull("blockEntityFallbackCache", "def renderer blockEntityFallbackCache null");

            // onResourceReload bumps epoch and invalidates cached renderer.
            eMap.put(zombie, r2);
            VesselRuntime.onResourceReload();
            check(VesselRuntime.currentRendererEpoch() != ep1, "onResourceReload bumped rendererEpoch");
            check(VesselRuntime.resolveEntityRenderer(zombie, eMap) == r2, "def renderer refreshed after reload");
            checkEq(Integer.valueOf(2), Integer.valueOf(eMap.gets), "def renderer 2 entity gets after reload");

            // Direct adapter interface contract on injected and plain objects.
            checkEq(Integer.valueOf(VesselRuntime.currentRendererEpoch()),
                Integer.valueOf(VesselRuntime.DEFAULT_ENTITY_RENDERER_CACHE.getEpoch(zombie)), "direct getEpoch");
            check(VesselRuntime.DEFAULT_ENTITY_RENDERER_CACHE.getRenderer(zombie) == r2, "direct getRenderer");
            Object plain = new Object();
            Object rPlain = new Object();
            checkEq(Integer.valueOf(0), Integer.valueOf(VesselRuntime.DEFAULT_ENTITY_RENDERER_CACHE.getEpoch(plain)),
                "plain getEpoch 0 before set");
            VesselRuntime.DEFAULT_ENTITY_RENDERER_CACHE.set(plain, rPlain, VesselRuntime.currentRendererEpoch());
            checkEq(Integer.valueOf(VesselRuntime.currentRendererEpoch()),
                Integer.valueOf(VesselRuntime.DEFAULT_ENTITY_RENDERER_CACHE.getEpoch(plain)), "plain getEpoch after set");
            check(VesselRuntime.DEFAULT_ENTITY_RENDERER_CACHE.getRenderer(plain) == rPlain, "plain getRenderer after set");
            checkEq(Long.valueOf(0L), Long.valueOf(VesselRuntime.errorCount()), "0 errors in def renderer cache");
        } finally {
            VesselRuntime.onShutdown();
            VesselRuntime.resetDedupCounters();
            VesselRuntime.resetErrorsForTest();
        }
    }

    private static void testBootShapePoolLifecycle() throws Exception {
        Field bootOpenField = VesselRuntime.class.getDeclaredField("bootShapePoolOpen");
        bootOpenField.setAccessible(true);
        VesselRuntime.resetDedupCounters();
        VesselRuntime.resetErrorsForTest();
        try {
            // Fresh JVM boot state: flag is open, pool stays null until first internVoxelShape call.
            check(Boolean.TRUE.equals(bootOpenField.get(null)), "bootShapePoolOpen initially true");
            check(!VesselRuntime.isReloadActive(), "boot: isReloadActive false");
            check(!VesselRuntime.hasRetainedPools(), "boot: no retained pools before first intern");
            assertPoolsNull("boot before first intern");

            check(VesselRuntime.internVoxelShape(null) == null, "boot: internVoxelShape(null)");
            assertPoolsNull("boot: null input does not open SHAPE_POOL");

            FakeShape preA = new FakeShape(1);
            FakeShape preB = new FakeShape(1);
            check(VesselRuntime.dedupShape(preA) == preA, "boot: dedupShape untouched outside reload");
            check(VesselRuntime.dedupShape(preB) == preB, "boot: dedupShape does not open boot pool");
            assertPoolsNull("boot: dedupShape keeps SHAPE_POOL null");

            // First internVoxelShape lazily opens SHAPE_POOL and deduplicates before beginReload().
            FakeShape b1 = new FakeShape(10);
            FakeShape b2 = new FakeShape(10);
            FakeShape b3 = new FakeShape(20);
            check(VesselRuntime.internVoxelShape(b1) == b1, "boot: first b1 canonical");
            check(!VesselRuntime.isReloadActive(), "boot: reload still inactive after boot open");
            check(VesselRuntime.hasRetainedPools(), "boot: hasRetainedPools true after boot open");
            checkEq(Long.valueOf(1L), Long.valueOf(VesselRuntime.retainedShapeCount()), "boot: 1 retained shape");
            check(VesselRuntime.internVoxelShape(b2) == b1, "boot: duplicate b2 returns b1");
            check(VesselRuntime.internVoxelShape(b3) == b3, "boot: distinct b3 canonical");
            checkEq(Long.valueOf(2L), Long.valueOf(VesselRuntime.retainedShapeCount()), "boot: 2 retained shapes");

            // Bounded at BOOT_SHAPE_CAP (65,536): existing entries still hit, new entries skip insert.
            for (int i = 0; i < 65_534; i++) {
                VesselRuntime.internVoxelShape(new FakeShape(1000 + i));
            }
            checkEq(Long.valueOf(65_536L), Long.valueOf(VesselRuntime.retainedShapeCount()), "boot: capped at 65536");
            FakeShape overflow1 = new FakeShape(999_999);
            FakeShape overflow2 = new FakeShape(999_999);
            check(VesselRuntime.internVoxelShape(overflow1) == overflow1, "boot: overflow1 returned untouched");
            check(VesselRuntime.internVoxelShape(overflow2) == overflow2, "boot: overflow2 not cached past cap");
            checkEq(Long.valueOf(65_536L), Long.valueOf(VesselRuntime.retainedShapeCount()), "boot: size remains 65536");
            check(VesselRuntime.internVoxelShape(new FakeShape(10)) == b1, "boot: existing entry still hits at cap");

            // endReload clears SHAPE_POOL and closes boot window permanently.
            VesselRuntime.endReload();
            check(Boolean.FALSE.equals(bootOpenField.get(null)), "endReload clears bootShapePoolOpen");
            check(!VesselRuntime.hasRetainedPools(), "endReload clears retained boot pool");
            checkEq(Long.valueOf(0L), Long.valueOf(VesselRuntime.retainedShapeCount()), "endReload retainedShapeCount 0");
            assertPoolsNull("after boot endReload");

            FakeShape post1 = new FakeShape(10);
            FakeShape post2 = new FakeShape(10);
            check(VesselRuntime.internVoxelShape(post1) == post1, "post-endReload post1 untouched");
            check(VesselRuntime.internVoxelShape(post2) == post2, "post-endReload post2 not deduplicated");
            assertPoolsNull("post-endReload SHAPE_POOL stays null");

            // Verify beginReload, onShutdown, and reset also clear bootShapePoolOpen.
            bootOpenField.set(null, Boolean.TRUE);
            VesselRuntime.beginReload();
            check(Boolean.FALSE.equals(bootOpenField.get(null)), "beginReload clears bootShapePoolOpen");
            VesselRuntime.endReload();
            assertPoolsNull("after beginReload+endReload");

            bootOpenField.set(null, Boolean.TRUE);
            VesselRuntime.internVoxelShape(new FakeShape(77));
            checkEq(Long.valueOf(1L), Long.valueOf(VesselRuntime.retainedShapeCount()), "re-armed boot pool opened");
            VesselRuntime.onShutdown();
            check(Boolean.FALSE.equals(bootOpenField.get(null)), "onShutdown clears bootShapePoolOpen");
            assertPoolsNull("after boot onShutdown");

            bootOpenField.set(null, Boolean.TRUE);
            VesselRuntime.internVoxelShape(new FakeShape(88));
            VesselRuntime.reset();
            check(Boolean.FALSE.equals(bootOpenField.get(null)), "reset clears bootShapePoolOpen");
            assertPoolsNull("after boot reset");
            checkEq(Long.valueOf(0L), Long.valueOf(VesselRuntime.errorCount()), "boot shape pool 0 errors");
        } finally {
            bootOpenField.set(null, Boolean.FALSE);
            VesselRuntime.endReload();
            VesselRuntime.resetDedupCounters();
            VesselRuntime.resetErrorsForTest();
        }
    }

    private static void testGetEntityAndBlockEntityRendererCached() throws Exception {
        RendererCacheAdapter prevEntity = VesselRuntime.entityRendererCache;
        RendererCacheAdapter prevBlock = VesselRuntime.blockEntityRendererCache;
        VesselRuntime.installDefaultHooks();
        VesselRuntime.bumpRendererEpoch();
        VesselRuntime.resetDedupCounters();
        VesselRuntime.resetErrorsForTest();
        try {
            Set<String> methods = collectPublicStaticDescriptors(VesselRuntime.class);
            check(
                methods.contains("getEntityRendererCached(Ljava/lang/Object;Ljava/lang/Object;)Ljava/lang/Object;"),
                "VesselRuntime exposes getEntityRendererCached"
            );
            check(
                methods.contains("getBlockEntityRendererCached(Ljava/lang/Object;Ljava/lang/Object;)Ljava/lang/Object;"),
                "VesselRuntime exposes getBlockEntityRendererCached"
            );

            int ep1 = VesselRuntime.currentRendererEpoch();
            FakeType zombieType = new FakeType("zombie-wrap");
            FakeType playerType = new FakeType("player-wrap");
            FakeType mannequinType = new FakeType("mannequin-wrap");
            Object zr1 = new Object();
            Object zr2 = new Object();
            Object pr = new Object();
            Object mr = new Object();

            CountingMap eMap = new CountingMap();
            eMap.put(zombieType, zr1);
            eMap.put(playerType, pr);
            eMap.put(mannequinType, mr);
            FakeEntityDispatcher eDisp = new FakeEntityDispatcher(eMap);
            FakeEntity zombie = new FakeEntity(zombieType);

            // Cache miss then hit on second call with zero weak-key fallbacks.
            check(VesselRuntime.getEntityRendererCached(eDisp, zombie) == zr1, "entity wrapper miss -> zr1");
            checkEq(Integer.valueOf(1), Integer.valueOf(eMap.gets), "entity wrapper 1 map get");
            check(
                zombieType.marrow$cachedRenderer instanceof RendererCacheEntry
                    && ((RendererCacheEntry) zombieType.marrow$cachedRenderer).renderer == zr1
                    && ((RendererCacheEntry) zombieType.marrow$cachedRenderer).map == eMap
                    && ((RendererCacheEntry) zombieType.marrow$cachedRenderer).epoch == ep1,
                "entity wrapper wrote RendererCacheEntry"
            );
            checkEq(Integer.valueOf(ep1), Integer.valueOf(zombieType.marrow$rendererEpoch), "entity wrapper stamped epoch");

            eMap.put(zombieType, zr2);
            check(VesselRuntime.getEntityRendererCached(eDisp, zombie) == zr1, "entity wrapper hit before bump");
            checkEq(Integer.valueOf(1), Integer.valueOf(eMap.gets), "entity wrapper hit skips map get");

            // Epoch bump invalidates cache and picks up zr2.
            int ep2 = VesselRuntime.bumpRendererEpoch();
            check(ep2 != ep1, "bumpRendererEpoch changed epoch");
            check(VesselRuntime.getEntityRendererCached(eDisp, zombie) == zr2, "entity wrapper refreshed -> zr2");
            checkEq(Integer.valueOf(2), Integer.valueOf(eMap.gets), "entity wrapper 2 map gets after bump");
            checkEq(Integer.valueOf(ep2), Integer.valueOf(zombieType.marrow$rendererEpoch), "entity wrapper updated epoch");

            // Player and Mannequin (and subclasses) return null for vanilla fallthrough without touching map.
            check(VesselRuntime.getEntityRendererCached(eDisp, new FakePlayer(playerType)) == null, "Player falls through");
            check(VesselRuntime.getEntityRendererCached(eDisp, new FakePlayerSub(playerType)) == null, "Player subclass falls through");
            check(VesselRuntime.getEntityRendererCached(eDisp, new FakeMannequin(mannequinType)) == null, "Mannequin falls through");
            checkEq(Integer.valueOf(2), Integer.valueOf(eMap.gets), "Player/Mannequin did not query renderers map");
            checkEq(Integer.valueOf(0), Integer.valueOf(playerType.marrow$rendererEpoch), "Player type epoch untouched");
            checkEq(Integer.valueOf(0), Integer.valueOf(mannequinType.marrow$rendererEpoch), "Mannequin type epoch untouched");

            // BlockEntity wrapper: hit, cached null renderer, and epoch invalidation.
            FakeType chestType = new FakeType("chest-wrap");
            FakeType furnaceType = new FakeType("furnace-wrap");
            Object br1 = new Object();
            Object br2 = new Object();
            CountingMap bMap = new CountingMap();
            bMap.put(chestType, br1);
            bMap.put(furnaceType, null);
            FakeBlockEntityDispatcher bDisp = new FakeBlockEntityDispatcher(bMap);
            FakeBlockEntity chest = new FakeBlockEntity(chestType);
            FakeBlockEntity furnace = new FakeBlockEntity(furnaceType);

            check(VesselRuntime.getBlockEntityRendererCached(bDisp, chest) == br1, "be wrapper chest miss -> br1");
            check(VesselRuntime.getBlockEntityRendererCached(bDisp, chest) == br1, "be wrapper chest hit -> br1");
            checkEq(Integer.valueOf(1), Integer.valueOf(bMap.gets), "be wrapper chest 1 map get");

            check(VesselRuntime.getBlockEntityRendererCached(bDisp, furnace) == null, "be wrapper furnace null miss");
            check(VesselRuntime.getBlockEntityRendererCached(bDisp, furnace) == null, "be wrapper furnace null hit");
            checkEq(Integer.valueOf(2), Integer.valueOf(bMap.gets), "be wrapper furnace cached null");

            bMap.put(chestType, br2);
            VesselRuntime.bumpRendererEpoch();
            check(VesselRuntime.getBlockEntityRendererCached(bDisp, chest) == br2, "be wrapper chest refreshed -> br2");
            checkEq(Integer.valueOf(3), Integer.valueOf(bMap.gets), "be wrapper chest 3 map gets after bump");

            checkEq(Long.valueOf(0L), Long.valueOf(VesselRuntime.weakKeyFallbacks()), "0 weakKeyFallbacks for injected wrapper types");

            // Null inputs and missing/non-Map fields fall through cleanly without poisoning cache.
            FakeType uncachedType = new FakeType("uncached-wrap");
            FakeEntity uncachedEntity = new FakeEntity(uncachedType);
            check(VesselRuntime.getEntityRendererCached(null, zombie) == null, "null entity dispatcher");
            check(VesselRuntime.getEntityRendererCached(eDisp, null) == null, "null entity");
            check(VesselRuntime.getBlockEntityRendererCached(null, chest) == null, "null be dispatcher");
            check(VesselRuntime.getBlockEntityRendererCached(bDisp, null) == null, "null be");
            check(VesselRuntime.getEntityRendererCached(new Object(), uncachedEntity) == null, "missing renderers field");
            check(VesselRuntime.getEntityRendererCached(new FakeBadDispatcher(), uncachedEntity) == null, "non-Map renderers field");
            check(VesselRuntime.getEntityRendererCached(new FakeEntityDispatcher(null), uncachedEntity) == null, "null renderers map");
            check(VesselRuntime.getBlockEntityRendererCached(new Object(), new FakeBlockEntity(uncachedType)) == null, "be missing renderers field");
            check(VesselRuntime.getBlockEntityRendererCached(new FakeBlockEntityDispatcher(null), new FakeBlockEntity(uncachedType)) == null, "be null renderers map");
            checkEq(Integer.valueOf(0), Integer.valueOf(uncachedType.marrow$rendererEpoch), "missing/null map does not poison epoch");

            check(VesselRuntime.getEntityRendererCached(eDisp, new Object()) == null, "entity missing getType()");
            check(VesselRuntime.getBlockEntityRendererCached(bDisp, new Object()) == null, "be missing getType()");
            check(VesselRuntime.getEntityRendererCached(eDisp, new FakeEntity(null)) == null, "entity null getType()");
            check(VesselRuntime.getBlockEntityRendererCached(bDisp, new FakeBlockEntity(null)) == null, "be null getType()");
            checkEq(Integer.valueOf(2), Integer.valueOf(eMap.gets), "missing/null entity getType skips map");
            checkEq(Integer.valueOf(3), Integer.valueOf(bMap.gets), "missing/null be getType skips map");

            // Fallback path for un-injected type object (no marrow$cachedRenderer field).
            Object plainType = new Object();
            Object plainRenderer = new Object();
            eMap.put(plainType, plainRenderer);
            FakeEntity plainEntity = new FakeEntity(plainType);
            check(VesselRuntime.getEntityRendererCached(eDisp, plainEntity) == plainRenderer, "plain type fallback miss");
            check(VesselRuntime.getEntityRendererCached(eDisp, plainEntity) == plainRenderer, "plain type fallback hit");
            checkEq(Integer.valueOf(3), Integer.valueOf(eMap.gets), "plain type fallback cached");
            check(VesselRuntime.weakKeyFallbacks() > 0L, "plain type used fallback cache");
            VesselRuntime.bumpRendererEpoch();
            Object plainRenderer2 = new Object();
            eMap.put(plainType, plainRenderer2);
            check(VesselRuntime.getEntityRendererCached(eDisp, plainEntity) == plainRenderer2, "plain type fallback refreshed after bump");

            // Custom RendererCacheAdapter integration.
            final AtomicInteger customGets = new AtomicInteger();
            VesselRuntime.entityRendererCache = new RendererCacheAdapter() {
                @Override
                public int getEpoch(Object type) {
                    customGets.incrementAndGet();
                    return ((FakeType) type).marrow$rendererEpoch;
                }

                @Override
                public Object getRenderer(Object type) {
                    return ((FakeType) type).marrow$cachedRenderer;
                }

                @Override
                public void set(Object type, Object renderer, int epoch) {
                    FakeType ft = (FakeType) type;
                    ft.marrow$cachedRenderer = renderer;
                    ft.marrow$rendererEpoch = epoch;
                }
            };
            check(VesselRuntime.getEntityRendererCached(eDisp, zombie) == zr2, "custom adapter entity lookup");
            check(customGets.get() == 1, "custom adapter consulted");
            checkEq(Long.valueOf(0L), Long.valueOf(VesselRuntime.errorCount()), "0 errors in wrapper renderer cache");
        } finally {
            VesselRuntime.entityRendererCache = prevEntity;
            VesselRuntime.blockEntityRendererCache = prevBlock;
            VesselRuntime.onShutdown();
            VesselRuntime.resetDedupCounters();
            VesselRuntime.resetErrorsForTest();
        }
    }

    private static void testRegisterRendererMemberNames() throws Exception {
        RendererCacheAdapter prevEntity = VesselRuntime.entityRendererCache;
        RendererCacheAdapter prevBlock = VesselRuntime.blockEntityRendererCache;
        VesselRuntime.reset();
        try {
            Set<String> methods = collectPublicStaticDescriptors(VesselRuntime.class);
            check(
                methods.contains(
                    "registerRendererMemberNames("
                        + "Ljava/lang/String;Ljava/lang/String;"
                        + "Ljava/lang/String;Ljava/lang/String;"
                        + "Ljava/lang/String;Ljava/lang/String;"
                        + "Ljava/lang/String;Ljava/lang/String;)V"
                ),
                "VesselRuntime exposes registerRendererMemberNames"
            );

            MappedEntityType entityType = new MappedEntityType();
            MappedEntityType playerType = new MappedEntityType();
            MappedEntityType mannequinType = new MappedEntityType();
            MappedEntityType namedPlayerType = new MappedEntityType();
            MappedBeType beType = new MappedBeType();
            Object rEntity = new Object();
            Object rPlayer = new Object();
            Object rMannequin = new Object();
            Object rNamedPlayer = new Object();
            Object rBe = new Object();

            CountingMap eMap = new CountingMap();
            eMap.put(entityType, rEntity);
            eMap.put(playerType, rPlayer);
            eMap.put(mannequinType, rMannequin);
            eMap.put(namedPlayerType, rNamedPlayer);
            CountingMap bMap = new CountingMap();
            bMap.put(beType, rBe);

            MappedEntityDispatcher eDisp = new MappedEntityDispatcher(eMap);
            MappedBeDispatcher bDisp = new MappedBeDispatcher(bMap);
            MappedEntity entity = new MappedEntity(entityType);
            MappedEntityWrongRet wrongRet = new MappedEntityWrongRet(entityType);
            MappedAvatar avatar = new MappedAvatar(playerType);
            MappedAvatarSub avatarSub = new MappedAvatarSub(playerType);
            MappedDummy dummy = new MappedDummy(mannequinType);
            MappedEntityNamedPlayer namedPlayer = new MappedEntityNamedPlayer(namedPlayerType);
            MappedBe be = new MappedBe(beType);

            // Before registration, custom-named classes return null (and warm DEFAULT ClassValues).
            check(VesselRuntime.getEntityRendererCached(eDisp, entity) == null, "mapped entity null before register");
            check(VesselRuntime.getBlockEntityRendererCached(bDisp, be) == null, "mapped be null before register");

            // Load isolated default-package 1.21.1-named stubs (bsr/bsx/btn/cmx/dqh/dqj/gkh/ggy).
            Obf121Stubs obf = Obf121Stubs.create();
            Object obfZombieRenderer = new Object();
            Object obfPlayerRenderer = new Object();
            Object obfBeRenderer = new Object();
            CountingMap obfEMap = new CountingMap();
            obfEMap.put(obf.zombieType, obfZombieRenderer);
            obfEMap.put(obf.playerType, obfPlayerRenderer);
            CountingMap obfBMap = new CountingMap();
            obfBMap.put(obf.beType, obfBeRenderer);
            Object obfEDisp = obf.newEntityDispatcher(obfEMap);
            Object obfBDisp = obf.newBeDispatcher(obfBMap);

            // Default config supports javap-verified 1.21.1 names before registration.
            check(
                VesselRuntime.getEntityRendererCached(obfEDisp, obf.zombie) == obfZombieRenderer,
                "1.21.1 bsr.am()Lbsx; + gkh.h works before register"
            );
            check(
                VesselRuntime.getEntityRendererCached(obfEDisp, obf.player) == null,
                "1.21.1 cmx extends btn extends bsr skipped before register"
            );
            check(
                VesselRuntime.getBlockEntityRendererCached(obfBDisp, obf.blockEntity) == obfBeRenderer,
                "1.21.1 dqh.r()Ldqj; + ggy.d works before register"
            );
            checkEq(Integer.valueOf(1), Integer.valueOf(obfEMap.gets), "1.21.1 cmx did not query map");

            // Register custom mapped names using internal JVM slash names and exact descriptors.
            String eTypeDesc = "()L" + MappedEntityType.class.getName().replace('.', '/') + ";";
            String bTypeDesc = "()L" + MappedBeType.class.getName().replace('.', '/') + ";";
            String avatarInternal = MappedAvatar.class.getName().replace('.', '/');
            String dummyBinary = MappedDummy.class.getName();
            VesselRuntime.registerRendererMemberNames(
                "fetchKind",
                eTypeDesc,
                "readBeKind",
                bTypeDesc,
                "customEntityRenderers",
                "customBeRenderers",
                avatarInternal,
                dummyBinary
            );

            check(VesselRuntime.getEntityRendererCached(eDisp, entity) == rEntity, "mapped entity resolves after register");
            check(VesselRuntime.getEntityRendererCached(eDisp, entity) == rEntity, "mapped entity hits cache");
            checkEq(Integer.valueOf(1), Integer.valueOf(eMap.gets), "mapped entity 1 map get");
            check(VesselRuntime.getEntityRendererCached(eDisp, wrongRet) == null, "wrong return descriptor rejected");
            check(VesselRuntime.getEntityRendererCached(eDisp, avatar) == null, "registered playerClass skipped");
            check(VesselRuntime.getEntityRendererCached(eDisp, avatarSub) == null, "registered playerClass subclass skipped");
            check(VesselRuntime.getEntityRendererCached(eDisp, dummy) == null, "registered mannequinClass skipped");
            // Explicit playerClass overrides suffix heuristic so unrelated *Player is not falsely skipped.
            check(
                VesselRuntime.getEntityRendererCached(eDisp, namedPlayer) == rNamedPlayer,
                "explicit playerClass does not skip unrelated *Player suffix"
            );
            check(VesselRuntime.getBlockEntityRendererCached(bDisp, be) == rBe, "mapped be resolves after register");
            checkEq(Integer.valueOf(1), Integer.valueOf(bMap.gets), "mapped be 1 map get");

            // Explicit custom registration disables implicit 1.21.1 fallback literals.
            check(
                VesselRuntime.getEntityRendererCached(obfEDisp, obf.zombie) == null,
                "1.21.1 fallback disabled when explicit custom names registered"
            );
            check(
                VesselRuntime.getBlockEntityRendererCached(obfBDisp, obf.blockEntity) == null,
                "1.21.1 be fallback disabled when explicit custom names registered"
            );

            // Explicit registration of verified 1.21.1 names works cleanly.
            VesselRuntime.bumpRendererEpoch();
            VesselRuntime.registerRendererMemberNames(
                "am", "()Lbsx;", "r", "()Ldqj;", "h", "d", "cmx", null
            );
            check(
                VesselRuntime.getEntityRendererCached(obfEDisp, obf.zombie) == obfZombieRenderer,
                "1.21.1 bsr.am()Lbsx; resolves with explicit registration"
            );
            check(
                VesselRuntime.getEntityRendererCached(obfEDisp, obf.player) == null,
                "1.21.1 cmx skipped with explicit registration"
            );
            check(
                VesselRuntime.getBlockEntityRendererCached(obfBDisp, obf.blockEntity) == obfBeRenderer,
                "1.21.1 dqh.r()Ldqj; resolves with explicit registration"
            );

            // Invalid descriptor (wrong arity or primitive) safely resolves to null without errors.
            VesselRuntime.registerRendererMemberNames(
                "fetchKind", "(I)Ljava/lang/Object;", "readBeKind", "()I",
                "customEntityRenderers", "customBeRenderers", null, null
            );
            check(VesselRuntime.getEntityRendererCached(eDisp, entity) == null, "non-zero-arg descriptor rejected");
            check(VesselRuntime.getBlockEntityRendererCached(bDisp, be) == null, "primitive return descriptor rejected");

            // All-null restores DEFAULT config (Mojang names + verified 1.21.1 fallback).
            VesselRuntime.registerRendererMemberNames(null, null, null, null, null, null, null, null);
            check(VesselRuntime.getEntityRendererCached(eDisp, entity) == null, "null reset clears custom names");
            check(
                VesselRuntime.getEntityRendererCached(obfEDisp, obf.zombie) == obfZombieRenderer,
                "null reset restores 1.21.1 fallback"
            );

            // reset() also restores DEFAULT config.
            VesselRuntime.registerRendererMemberNames(
                "fetchKind", eTypeDesc, "readBeKind", bTypeDesc,
                "customEntityRenderers", "customBeRenderers", avatarInternal, dummyBinary
            );
            check(VesselRuntime.getEntityRendererCached(eDisp, entity) == rEntity, "custom names active before reset");
            VesselRuntime.reset();
            check(VesselRuntime.getEntityRendererCached(eDisp, entity) == null, "reset restores default renderer names");
            checkEq(Long.valueOf(0L), Long.valueOf(VesselRuntime.errorCount()), "0 errors in registerRendererMemberNames");
        } finally {
            VesselRuntime.entityRendererCache = prevEntity;
            VesselRuntime.blockEntityRendererCache = prevBlock;
            VesselRuntime.reset();
        }
    }

    private static volatile Object gcKeepAlive;

    private static void testStateFallbackCacheGcAndShapeBufferTrim() throws Exception {
        VesselRuntime.reset();
        try {
            // 1. Singleton 1.21.1 holder survives GC while reachable, then collects without endReload/onShutdown.
            VesselRuntime.stateFieldBinder = null;
            Object[] liveHolder = new Object[] { new FakeState("singleton-121") };
            VesselRuntime.installCompactNeighbours(
                liveHolder[0],
                Collections.singletonMap(Collections.<Object, Object>emptyMap(), liveHolder[0])
            );
            WeakReference<Object> single121Ref = new WeakReference<Object>(liveHolder[0]);
            SharedStateMatrix single121Mat = VesselRuntime.installedMatrixOf(liveHolder[0]);
            WeakReference<SharedStateMatrix> single121MatRef = new WeakReference<SharedStateMatrix>(single121Mat);
            single121Mat = null;
            triggerGcCycles(3);
            gcKeepAlive = liveHolder[0];
            check(single121Ref.get() == liveHolder[0], "singleton 1.21.1 stays alive while referenced");
            SharedStateMatrix afterLiveGc = VesselRuntime.installedMatrixOf(liveHolder[0]);
            check(afterLiveGc != null && afterLiveGc.state(0) == liveHolder[0], "singleton 1.21.1 matrix survives GC while live");
            afterLiveGc = null;
            liveHolder[0] = null;
            gcKeepAlive = null;
            check(awaitCleared(single121Ref), "singleton 1.21.1 holder collected without endReload/onShutdown");
            VesselRuntime.endReload();
            check(awaitCleared(single121MatRef), "singleton 1.21.1 matrix collected after expunge");
            checkEq(Integer.valueOf(0), Integer.valueOf(stateFallbackCacheSize()), "stateFallbackCache expunged to 0");

            // 2. Singleton 26.1.2 holder via DEFAULT_STATE_FIELD_BINDER on un-injected class.
            VesselRuntime.stateFieldBinder = VesselRuntime.DEFAULT_STATE_FIELD_BINDER;
            Object[] live26 = new Object[] { new FakeState("singleton-26") };
            VesselRuntime.installCompactNeighborMatrix(live26[0], new Object[0][]);
            WeakReference<Object> single26Ref = new WeakReference<Object>(live26[0]);
            triggerGcCycles(3);
            gcKeepAlive = live26[0];
            check(VesselRuntime.installedMatrixOf(live26[0]) != null, "singleton 26.1.2 matrix survives GC while live");
            live26[0] = null;
            gcKeepAlive = null;
            check(awaitCleared(single26Ref), "singleton 26.1.2 holder collected without endReload/onShutdown");
            VesselRuntime.onWorldUnload();
            checkEq(Integer.valueOf(0), Integer.valueOf(stateFallbackCacheSize()), "stateFallbackCache expunged on world unload");

            // 3. Multi-state 1.21.1 matrix: stays intact while states are held, falls through if neighbor is
            //    collected, still throws on invalid value, and collects completely once all states are dropped.
            Object[] pair = new Object[] { new FakeState("p0"), new FakeState("p1") };
            Map<Map<String, Object>, Object> pairMap = new LinkedHashMap<Map<String, Object>, Object>();
            pairMap.put(Collections.<String, Object>singletonMap("lit", Boolean.FALSE), pair[0]);
            pairMap.put(Collections.<String, Object>singletonMap("lit", Boolean.TRUE), pair[1]);
            VesselRuntime.installCompactNeighbours(pair[0], pairMap);
            VesselRuntime.installCompactNeighbours(pair[1], pairMap);
            pairMap = null;
            WeakReference<Object> p1Ref = new WeakReference<Object>(pair[1]);
            triggerGcCycles(3);
            gcKeepAlive = pair;
            check(VesselRuntime.lookupNeighbour(pair[0], "lit", Boolean.TRUE) == pair[1], "multi-state lookup survives GC while live");
            check(VesselRuntime.installedMatrixOf(pair[0]) == VesselRuntime.installedMatrixOf(pair[1]), "multi-state shares matrix");
            final Object p0ForThrow = pair[0];
            expectThrows(IllegalArgumentException.class, "weak-backed invalid value still throws", new Action() {
                @Override
                public void run() {
                    VesselRuntime.lookupNeighbour(p0ForThrow, "lit", "invalid");
                }
            });
            pair[1] = null;
            check(awaitCleared(p1Ref), "dropped neighbor collected");
            check(VesselRuntime.lookupNeighbour(pair[0], "lit", Boolean.TRUE) == null, "cleared weak neighbor returns null");
            pair[0] = null;
            gcKeepAlive = null;
            // Clear lambda-captured reference via end of scope in helper-free check: allocate another pair in helper.
            WeakReference<Object>[] pairRefs = installAndDropPair();
            check(awaitCleared(pairRefs[0]) && awaitCleared(pairRefs[1]), "dropped multi-state pair fully collected");

            // 4. Non-Cartesian 26.1.2 fallback matrix switches to weak-backed flat table without retaining keys.
            WeakReference<Object>[] ncRefs = installAndVerifyNonCartesian26();
            for (int i = 0; i < ncRefs.length; i++) {
                check(awaitCleared(ncRefs[i]), "non-Cartesian fallback state " + i + " collected");
            }
            VesselRuntime.endReload();

            // 5. ShapeBuffer generation trim on calling thread and worker thread.
            double[] bigAxis = new double[5000];
            for (int i = 0; i < bigAxis.length; i++) {
                bigAxis[i] = i;
            }
            double[] smallAxis = new double[] { 0.0, 1.0 };
            final RawDoubleArrayShape bigShape = new RawDoubleArrayShape(bigAxis, smallAxis, smallAxis);
            final RawDoubleArrayShape smallShape = new RawDoubleArrayShape(smallAxis, smallAxis, smallAxis);

            VesselRuntime.beginReload();
            VesselRuntime.dedupShape(bigShape);
            int mainPeak = currentThreadShapeBufferDataLength();
            check(mainPeak > 4096, "main ShapeBuffer grew past 4096 (got " + mainPeak + ")");
            VesselRuntime.dedupShape(smallShape);
            checkEq(Integer.valueOf(mainPeak), Integer.valueOf(currentThreadShapeBufferDataLength()), "ShapeBuffer reused within reload");
            VesselRuntime.endReload();
            check(currentThreadShapeBufferDataLength() <= 4096, "main ShapeBuffer dropped on endReload");

            final CountDownLatch workerGrew = new CountDownLatch(1);
            final CountDownLatch afterEndReload = new CountDownLatch(1);
            final CountDownLatch workerTrimmed1 = new CountDownLatch(1);
            final CountDownLatch afterShutdown = new CountDownLatch(1);
            final int[] observed = new int[4];
            final AtomicReference<Throwable> workerErr = new AtomicReference<Throwable>();
            Thread worker = new Thread(new Runnable() {
                @Override
                public void run() {
                    try {
                        VesselRuntime.DEFAULT_SHAPE_KEY_EXTRACTOR.extractKey(bigShape);
                        observed[0] = currentThreadShapeBufferDataLength();
                        workerGrew.countDown();
                        if (!afterEndReload.await(10L, TimeUnit.SECONDS)) {
                            throw new AssertionError("timed out waiting for endReload");
                        }
                        VesselRuntime.DEFAULT_SHAPE_KEY_EXTRACTOR.extractKey(smallShape);
                        observed[1] = currentThreadShapeBufferDataLength();

                        VesselRuntime.DEFAULT_SHAPE_KEY_EXTRACTOR.extractKey(bigShape);
                        observed[2] = currentThreadShapeBufferDataLength();
                        workerTrimmed1.countDown();
                        if (!afterShutdown.await(10L, TimeUnit.SECONDS)) {
                            throw new AssertionError("timed out waiting for onShutdown");
                        }
                        VesselRuntime.DEFAULT_SHAPE_KEY_EXTRACTOR.extractKey(smallShape);
                        observed[3] = currentThreadShapeBufferDataLength();
                    } catch (Throwable t) {
                        workerErr.set(t);
                        workerGrew.countDown();
                        workerTrimmed1.countDown();
                    }
                }
            }, "shape-buffer-trim-test");
            worker.setDaemon(true);
            worker.start();

            check(workerGrew.await(10L, TimeUnit.SECONDS), "worker grew ShapeBuffer");
            check(observed[0] > 4096, "worker ShapeBuffer grew past 4096 (got " + observed[0] + ")");
            VesselRuntime.endReload();
            afterEndReload.countDown();
            check(workerTrimmed1.await(10L, TimeUnit.SECONDS), "worker trimmed after endReload");
            check(observed[1] <= 4096, "worker ShapeBuffer trimmed after endReload (got " + observed[1] + ")");
            check(observed[2] > 4096, "worker ShapeBuffer regrew past 4096 (got " + observed[2] + ")");
            VesselRuntime.onShutdown();
            afterShutdown.countDown();
            worker.join(10_000L);
            check(!worker.isAlive(), "worker exited cleanly");
            check(workerErr.get() == null, "worker had no error: " + workerErr.get());
            check(observed[3] <= 4096, "worker ShapeBuffer trimmed after onShutdown (got " + observed[3] + ")");
            checkEq(Long.valueOf(0L), Long.valueOf(VesselRuntime.errorCount()), "0 errors in fallback GC and ShapeBuffer test");
        } finally {
            gcKeepAlive = null;
            VesselRuntime.reset();
        }
    }

    @SuppressWarnings("unchecked")
    private static WeakReference<Object>[] installAndDropPair() {
        Object a = new FakeState("drop-a");
        Object b = new FakeState("drop-b");
        Map<Map<String, Object>, Object> map = new LinkedHashMap<Map<String, Object>, Object>();
        map.put(Collections.<String, Object>singletonMap("lit", Boolean.FALSE), a);
        map.put(Collections.<String, Object>singletonMap("lit", Boolean.TRUE), b);
        VesselRuntime.installCompactNeighbours(a, map);
        VesselRuntime.installCompactNeighbours(b, map);
        return (WeakReference<Object>[]) new WeakReference<?>[] {
            new WeakReference<Object>(a),
            new WeakReference<Object>(b)
        };
    }

    @SuppressWarnings("unchecked")
    private static WeakReference<Object>[] installAndVerifyNonCartesian26() {
        Object owner = new Object();
        FakeState n0 = new FakeState("wnc0");
        FakeState n1 = new FakeState("wnc1");
        FakeState n2 = new FakeState("wnc2");
        FakeState n3 = new FakeState("wnc3");
        VesselRuntime.installCompactNeighborMatrix(n0, owner, new Object[][] { { n0, n2 }, { n0, n1 } });
        VesselRuntime.installCompactNeighborMatrix(n1, owner, new Object[][] { { n1, n3 }, { n0, n1 } });
        VesselRuntime.installCompactNeighborMatrix(n2, owner, new Object[][] { { n0, n2 }, { n2, n0 } });
        VesselRuntime.installCompactNeighborMatrix(n3, owner, new Object[][] { { n1, n3 }, { n2, n3 } });
        SharedStateMatrix m = VesselRuntime.installedMatrixOf(n0);
        check(m != null && !m.isCartesian(), "weak non-Cartesian matrix installed");
        check(VesselRuntime.lookupNeighborMatrix(m, VesselRuntime.installedStateIndexOf(n0), 0, 1) == n2, "weak nc n0->n2");
        check(VesselRuntime.lookupNeighborMatrix(m, VesselRuntime.installedStateIndexOf(n2), 1, 1) == n0, "weak nc n2->n0");
        return (WeakReference<Object>[]) new WeakReference<?>[] {
            new WeakReference<Object>(n0),
            new WeakReference<Object>(n1),
            new WeakReference<Object>(n2),
            new WeakReference<Object>(n3)
        };
    }

    private static int stateFallbackCacheSize() throws Exception {
        Field cacheField = VesselRuntime.class.getDeclaredField("stateFallbackCache");
        cacheField.setAccessible(true);
        Object cache = cacheField.get(null);
        if (cache == null) {
            return 0;
        }
        Field mapField = cache.getClass().getDeclaredField("map");
        mapField.setAccessible(true);
        return ((Map<?, ?>) mapField.get(cache)).size();
    }

    private static int currentThreadShapeBufferDataLength() throws Exception {
        Field tlField = VesselRuntime.class.getDeclaredField("SHAPE_BUFFER");
        tlField.setAccessible(true);
        ThreadLocal<?> tl = (ThreadLocal<?>) tlField.get(null);
        Object buf = tl.get();
        Field dataField = buf.getClass().getDeclaredField("data");
        dataField.setAccessible(true);
        return ((long[]) dataField.get(buf)).length;
    }

    private static void triggerGcCycles(int count) {
        for (int i = 0; i < count; i++) {
            System.gc();
            try {
                Thread.sleep(10L);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                break;
            }
        }
    }

    private static boolean awaitEnqueuedOrCleared(WeakReference<?> ref, ReferenceQueue<Object> queue) {
        for (int i = 0; i < 60; i++) {
            if (ref.get() == null) {
                return true;
            }
            byte[] pressure = new byte[64 * 1024];
            gcKeepAlive = pressure;
            gcKeepAlive = null;
            System.gc();
            try {
                if (queue.remove(50L) == ref || ref.get() == null) {
                    return true;
                }
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                break;
            }
        }
        return ref.get() == null;
    }

    private static WeakReference<Object> cacheMissingRendererOnTemporaryMap(
        FakeType resolveType,
        FakeType cacheType,
        int epoch,
        ReferenceQueue<Object> queue
    ) {
        CountingMap tempMap = new CountingMap();
        check(
            VesselRuntime.resolveBlockEntityRenderer(resolveType, tempMap) == null,
            "tempMap resolve caches missing renderer"
        );
        check(
            VesselRuntime.cacheBlockEntityRenderer(cacheType, tempMap, epoch) == null,
            "tempMap cacheBlockEntityRenderer caches missing renderer"
        );
        checkEq(Integer.valueOf(2), Integer.valueOf(tempMap.gets), "tempMap queried twice on initial fills");
        check(
            VesselRuntime.resolveBlockEntityRenderer(resolveType, tempMap) == null,
            "tempMap resolve hits while map is live"
        );
        check(
            VesselRuntime.resolveBlockEntityRenderer(cacheType, tempMap) == null,
            "tempMap cached fill hits while map is live"
        );
        checkEq(Integer.valueOf(2), Integer.valueOf(tempMap.gets), "tempMap live hits avoid extra gets");
        return new WeakReference<Object>(tempMap, queue);
    }

    private static void testCustomRendererCacheAdapterWeakMapReference() {
        RendererCacheAdapter prevEntity = VesselRuntime.entityRendererCache;
        RendererCacheAdapter prevBlock = VesselRuntime.blockEntityRendererCache;
        VesselRuntime.reset();
        try {
            RendererCacheAdapter adapter = new RendererCacheAdapter() {
                @Override
                public int getEpoch(Object type) {
                    return ((FakeType) type).marrow$rendererEpoch;
                }

                @Override
                public Object getRenderer(Object type) {
                    return ((FakeType) type).marrow$cachedRenderer;
                }

                @Override
                public void set(Object type, Object renderer, int epoch) {
                    FakeType ft = (FakeType) type;
                    ft.marrow$cachedRenderer = renderer;
                    ft.marrow$rendererEpoch = epoch;
                }
            };
            VesselRuntime.entityRendererCache = adapter;
            VesselRuntime.blockEntityRendererCache = adapter;

            int ep = VesselRuntime.currentRendererEpoch();
            FakeType typeA = new FakeType("weak-custom-a");
            Object rShared = new Object();
            CountingMap mapA = new CountingMap();
            mapA.put(typeA, rShared);
            CountingMap mapEqual = new CountingMap();
            mapEqual.put(typeA, rShared);
            check(mapA.equals(mapEqual), "distinct maps compare equal by value");
            mapA.gets = 0;
            mapEqual.gets = 0;

            // Resolve caches a weak reference and uses identity on the live referent.
            check(VesselRuntime.resolveEntityRenderer(typeA, mapA) == rShared, "custom weak resolve miss");
            check(
                typeA.marrow$cachedRenderer instanceof RendererCacheEntry
                    && ((RendererCacheEntry) typeA.marrow$cachedRenderer).map instanceof WeakReference<?>,
                "custom resolve stores WeakReference map"
            );
            WeakReference<?> weakMapRef = (WeakReference<?>) ((RendererCacheEntry) typeA.marrow$cachedRenderer).map;
            check(weakMapRef.get() == mapA, "custom resolve weak referent matches mapA by identity");
            check(VesselRuntime.resolveEntityRenderer(typeA, mapA) == rShared, "custom weak resolve hit");
            checkEq(Integer.valueOf(1), Integer.valueOf(mapA.gets), "mapA queried once");

            check(VesselRuntime.resolveEntityRenderer(typeA, mapEqual) == rShared, "equal distinct map misses");
            checkEq(Integer.valueOf(1), Integer.valueOf(mapEqual.gets), "mapEqual queried on identity miss");

            // Clearing the weak reference forces a miss even within the same epoch.
            WeakReference<?> equalWeakRef = (WeakReference<?>) ((RendererCacheEntry) typeA.marrow$cachedRenderer).map;
            equalWeakRef.clear();
            check(VesselRuntime.resolveEntityRenderer(typeA, mapEqual) == rShared, "cleared weak ref misses");
            checkEq(Integer.valueOf(2), Integer.valueOf(mapEqual.gets), "mapEqual requeried after clear");
            check(
                ((WeakReference<?>) ((RendererCacheEntry) typeA.marrow$cachedRenderer).map).get() == mapEqual,
                "cleared weak ref replaced with live WeakReference"
            );

            // Explicit null-referent WeakReference entry also misses cleanly.
            typeA.marrow$cachedRenderer = new RendererCacheEntry(new WeakReference<Object>(null), ep, null);
            check(VesselRuntime.resolveEntityRenderer(typeA, mapEqual) == rShared, "null-referent weak entry misses");
            checkEq(Integer.valueOf(3), Integer.valueOf(mapEqual.gets), "mapEqual queried after null referent");

            // Long-lived types with cached null hits must not retain obsolete maps after reload (bump).
            FakeType resolveType = new FakeType("weak-missing-resolve");
            FakeType cacheType = new FakeType("weak-missing-cache");
            ReferenceQueue<Object> queue1 = new ReferenceQueue<Object>();
            WeakReference<Object> oldMapRef = cacheMissingRendererOnTemporaryMap(resolveType, cacheType, ep, queue1);
            VesselRuntime.bumpRendererEpoch();
            check(
                awaitEnqueuedOrCleared(oldMapRef, queue1),
                "obsolete renderer map collected without requerying custom cache slots after bump"
            );
            check(
                ((WeakReference<?>) ((RendererCacheEntry) resolveType.marrow$cachedRenderer).map).get() == null,
                "resolve slot weak ref cleared after GC"
            );
            check(
                ((WeakReference<?>) ((RendererCacheEntry) cacheType.marrow$cachedRenderer).map).get() == null,
                "cache slot weak ref cleared after GC"
            );

            // Also collectible without bumping epoch once the map is dropped.
            int ep2 = VesselRuntime.currentRendererEpoch();
            ReferenceQueue<Object> queue2 = new ReferenceQueue<Object>();
            WeakReference<Object> oldMapRef2 = cacheMissingRendererOnTemporaryMap(resolveType, cacheType, ep2, queue2);
            check(
                awaitEnqueuedOrCleared(oldMapRef2, queue2),
                "obsolete renderer map collected in same epoch once unreachable"
            );
            CountingMap newMap = new CountingMap();
            Object freshRenderer = new Object();
            newMap.put(resolveType, freshRenderer);
            newMap.put(cacheType, freshRenderer);
            check(VesselRuntime.resolveBlockEntityRenderer(resolveType, newMap) == freshRenderer, "newMap resolves after GC");
            check(VesselRuntime.resolveBlockEntityRenderer(cacheType, newMap) == freshRenderer, "newMap resolves cacheType after GC");
            checkEq(Integer.valueOf(2), Integer.valueOf(newMap.gets), "newMap queried once per slot");
        } finally {
            VesselRuntime.entityRendererCache = prevEntity;
            VesselRuntime.blockEntityRendererCache = prevBlock;
            VesselRuntime.reset();
        }
    }

    private static boolean awaitCleared(WeakReference<?> ref) {
        for (int i = 0; i < 60; i++) {
            if (ref.get() == null) {
                return true;
            }
            byte[] pressure = new byte[64 * 1024];
            gcKeepAlive = pressure;
            gcKeepAlive = null;
            System.gc();
            try {
                Thread.sleep(15L);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                break;
            }
        }
        return ref.get() == null;
    }

    private static void testRenderGateAdapterLifecycle() throws Exception {
        MarrowBridge.ErrorSink prevSink = MarrowBridge.errorSink;
        VesselRuntime.reset();
        try {
            Set<String> methods = collectPublicStaticDescriptors(VesselRuntime.class);
            check(
                methods.contains(
                    "registerRenderGateAdapter(Lcom/marrow/bridge/VesselRuntime$RenderGateAdapter;)V"
                ),
                "VesselRuntime exposes registerRenderGateAdapter"
            );
            check(methods.contains("shouldSkipLightmapUpdate(F)Z"), "VesselRuntime exposes shouldSkipLightmapUpdate");
            check(
                methods.contains("shouldSkipLightmapRender(Ljava/lang/Object;)Z"),
                "VesselRuntime exposes shouldSkipLightmapRender"
            );
            check(
                methods.contains("shouldSkipEntityRender(Ljava/lang/Object;DDD)Z"),
                "VesselRuntime exposes shouldSkipEntityRender"
            );
            check(
                methods.contains("shouldSkipEntityRender(Ljava/lang/Object;Ljava/lang/Object;DDD)Z"),
                "VesselRuntime exposes 5-arg shouldSkipEntityRender"
            );
            check(
                methods.contains("shouldSkipBlockEntityRender(Ljava/lang/Object;DDD)Z"),
                "VesselRuntime exposes shouldSkipBlockEntityRender"
            );

            // Null default returns false (proceed with vanilla work).
            check(!VesselRuntime.shouldSkipLightmapUpdate(0.5f), "lightmap default false");
            check(!VesselRuntime.shouldSkipLightmapRender(new Object()), "lightmap render default false");
            check(!VesselRuntime.shouldSkipLightmapRender(null), "lightmap render null default false");
            check(!VesselRuntime.shouldSkipEntityRender(new Object(), 1.0, 2.0, 3.0), "entity default false");
            check(
                !VesselRuntime.shouldSkipEntityRender(new Object(), new Object(), 1.0, 2.0, 3.0),
                "entity 5-arg default false"
            );
            check(!VesselRuntime.shouldSkipBlockEntityRender(new Object(), 4.0, 5.0, 6.0), "be default false");

            final boolean[] skip = new boolean[] { true };
            final boolean[] shouldThrow = new boolean[] { false };
            final AtomicInteger calls = new AtomicInteger();
            final float[] lastTick = new float[1];
            final Object[] lastObjs = new Object[2];
            final double[] lastCoords = new double[6];

            RenderGateAdapter adapter = new RenderGateAdapter() {
                @Override
                public boolean shouldSkipLightmapUpdate(float partialTick) {
                    calls.incrementAndGet();
                    lastTick[0] = partialTick;
                    if (shouldThrow[0]) {
                        throw new IllegalStateException("lightmap boom");
                    }
                    return skip[0];
                }

                @Override
                public boolean shouldSkipEntityRender(Object entity, double camX, double camY, double camZ) {
                    calls.incrementAndGet();
                    lastObjs[0] = entity;
                    lastCoords[0] = camX;
                    lastCoords[1] = camY;
                    lastCoords[2] = camZ;
                    if (shouldThrow[0]) {
                        throw new IllegalStateException("entity boom");
                    }
                    return skip[0];
                }

                @Override
                public boolean shouldSkipBlockEntityRender(Object blockEntity, double camX, double camY, double camZ) {
                    calls.incrementAndGet();
                    lastObjs[1] = blockEntity;
                    lastCoords[3] = camX;
                    lastCoords[4] = camY;
                    lastCoords[5] = camZ;
                    if (shouldThrow[0]) {
                        throw new IllegalStateException("be boom");
                    }
                    return skip[0];
                }
            };

            Object ent = new Object();
            Object be = new Object();
            VesselRuntime.registerRenderGateAdapter(adapter);
            Object frustum = new Object();
            Object lmState = new Object();
            check(VesselRuntime.shouldSkipLightmapUpdate(0.75f), "lightmap skip true");
            check(lastTick[0] == 0.75f, "lightmap partialTick forwarded");
            check(VesselRuntime.shouldSkipLightmapRender(lmState), "lightmap render default delegates skip true");
            check(lastTick[0] == 0.0f, "lightmap render default passes 0.0f partialTick");
            check(VesselRuntime.shouldSkipEntityRender(ent, 1.5, 64.25, -9.5), "entity skip true");
            check(lastObjs[0] == ent && lastCoords[0] == 1.5 && lastCoords[1] == 64.25 && lastCoords[2] == -9.5, "entity args forwarded");
            check(VesselRuntime.shouldSkipEntityRender(ent, frustum, 3.25, 12.5, -4.75), "entity 5-arg skip true");
            check(lastObjs[0] == ent && lastCoords[0] == 3.25 && lastCoords[1] == 12.5 && lastCoords[2] == -4.75, "entity 5-arg args forwarded");
            check(VesselRuntime.shouldSkipBlockEntityRender(be, -2.0, 12.0, 33.75), "be skip true");
            check(lastObjs[1] == be && lastCoords[3] == -2.0 && lastCoords[4] == 12.0 && lastCoords[5] == 33.75, "be args forwarded");

            skip[0] = false;
            check(!VesselRuntime.shouldSkipLightmapUpdate(0.25f), "lightmap proceed false");
            check(!VesselRuntime.shouldSkipLightmapRender(lmState), "lightmap render proceed false");
            check(!VesselRuntime.shouldSkipEntityRender(ent, 0.0, 0.0, 0.0), "entity proceed false");
            check(!VesselRuntime.shouldSkipEntityRender(ent, frustum, 0.0, 0.0, 0.0), "entity 5-arg proceed false");
            check(!VesselRuntime.shouldSkipBlockEntityRender(be, 0.0, 0.0, 0.0), "be proceed false");
            checkEq(Integer.valueOf(10), Integer.valueOf(calls.get()), "adapter invoked 10 times");

            // Throwing adapter fails open and reports errors (never silent).
            final AtomicInteger sinkCalls = new AtomicInteger();
            MarrowBridge.errorSink = new MarrowBridge.ErrorSink() {
                @Override
                public void onHookError(String hook, Throwable error) {
                    sinkCalls.incrementAndGet();
                }
            };
            shouldThrow[0] = true;
            check(!VesselRuntime.shouldSkipLightmapUpdate(0.1f), "lightmap throw fails open");
            check(!VesselRuntime.shouldSkipLightmapRender(lmState), "lightmap render throw fails open");
            check(!VesselRuntime.shouldSkipEntityRender(ent, 0.0, 0.0, 0.0), "entity throw fails open");
            check(!VesselRuntime.shouldSkipEntityRender(ent, frustum, 0.0, 0.0, 0.0), "entity 5-arg throw fails open");
            check(!VesselRuntime.shouldSkipBlockEntityRender(be, 0.0, 0.0, 0.0), "be throw fails open");
            checkEq(Long.valueOf(5L), Long.valueOf(VesselRuntime.errorCount()), "5 render-gate errors recorded");
            checkEq(Integer.valueOf(5), Integer.valueOf(sinkCalls.get()), "errorSink notified 5 times");
            shouldThrow[0] = false;
            skip[0] = true;

            // Custom override of shouldSkipLightmapRender receives exact renderState without calling float overload.
            final Object[] seenState = new Object[1];
            final AtomicInteger floatCalls = new AtomicInteger();
            VesselRuntime.registerRenderGateAdapter(new RenderGateAdapter() {
                @Override
                public boolean shouldSkipLightmapUpdate(float partialTick) {
                    floatCalls.incrementAndGet();
                    return false;
                }

                @Override
                public boolean shouldSkipLightmapRender(Object renderState) {
                    seenState[0] = renderState;
                    return renderState == lmState;
                }

                @Override
                public boolean shouldSkipEntityRender(Object entity, double camX, double camY, double camZ) {
                    return false;
                }

                @Override
                public boolean shouldSkipBlockEntityRender(Object blockEntity, double camX, double camY, double camZ) {
                    return false;
                }
            });
            check(VesselRuntime.shouldSkipLightmapRender(lmState), "custom lightmap render override skips matching state");
            check(seenState[0] == lmState, "custom lightmap render receives exact renderState");
            check(!VesselRuntime.shouldSkipLightmapRender(new Object()), "custom lightmap render returns false for other state");
            checkEq(Integer.valueOf(0), Integer.valueOf(floatCalls.get()), "custom override bypasses float overload");
            VesselRuntime.registerRenderGateAdapter(adapter);

            // Explicit null clears adapter.
            int beforeNull = calls.get();
            VesselRuntime.registerRenderGateAdapter(null);
            check(!VesselRuntime.shouldSkipLightmapUpdate(0.5f), "null adapter lightmap false");
            check(!VesselRuntime.shouldSkipLightmapRender(lmState), "null adapter lightmap render false");
            check(!VesselRuntime.shouldSkipEntityRender(ent, 0.0, 0.0, 0.0), "null adapter entity false");
            check(!VesselRuntime.shouldSkipEntityRender(ent, frustum, 0.0, 0.0, 0.0), "null adapter entity 5-arg false");
            check(!VesselRuntime.shouldSkipBlockEntityRender(be, 0.0, 0.0, 0.0), "null adapter be false");
            checkEq(Integer.valueOf(beforeNull), Integer.valueOf(calls.get()), "cleared adapter not invoked");

            // onShutdown() clears adapter.
            VesselRuntime.registerRenderGateAdapter(adapter);
            check(VesselRuntime.shouldSkipLightmapUpdate(0.5f), "re-registered before onShutdown");
            VesselRuntime.onShutdown();
            check(!VesselRuntime.shouldSkipLightmapUpdate(0.5f), "onShutdown clears lightmap gate");
            check(!VesselRuntime.shouldSkipLightmapRender(lmState), "onShutdown clears lightmap render gate");
            check(!VesselRuntime.shouldSkipEntityRender(ent, 0.0, 0.0, 0.0), "onShutdown clears entity gate");
            check(!VesselRuntime.shouldSkipEntityRender(ent, frustum, 0.0, 0.0, 0.0), "onShutdown clears entity 5-arg gate");
            check(!VesselRuntime.shouldSkipBlockEntityRender(be, 0.0, 0.0, 0.0), "onShutdown clears be gate");

            // reset() clears adapter.
            VesselRuntime.registerRenderGateAdapter(adapter);
            check(VesselRuntime.shouldSkipEntityRender(ent, frustum, 0.0, 0.0, 0.0), "re-registered before reset");
            VesselRuntime.reset();
            check(!VesselRuntime.shouldSkipLightmapUpdate(0.5f), "reset clears lightmap gate");
            check(!VesselRuntime.shouldSkipLightmapRender(lmState), "reset clears lightmap render gate");
            check(!VesselRuntime.shouldSkipEntityRender(ent, 0.0, 0.0, 0.0), "reset clears entity gate");
            check(!VesselRuntime.shouldSkipEntityRender(ent, frustum, 0.0, 0.0, 0.0), "reset clears entity 5-arg gate");
            check(!VesselRuntime.shouldSkipBlockEntityRender(be, 0.0, 0.0, 0.0), "reset clears be gate");

            // Disabled wrappers must stay <= 35 bytes for HotSpot MaxInlineSize.
            byte[] classBytes = readClassBytes(VesselRuntime.class);
            check(codeLengthOf(classBytes, "shouldSkipLightmapUpdate", "(F)Z") <= 35, "shouldSkipLightmapUpdate <= 35 B");
            check(
                codeLengthOf(classBytes, "shouldSkipLightmapRender", "(Ljava/lang/Object;)Z") <= 35,
                "shouldSkipLightmapRender <= 35 B"
            );
            check(
                codeLengthOf(classBytes, "shouldSkipEntityRender", "(Ljava/lang/Object;DDD)Z") <= 35,
                "shouldSkipEntityRender <= 35 B"
            );
            check(
                codeLengthOf(classBytes, "shouldSkipEntityRender", "(Ljava/lang/Object;Ljava/lang/Object;DDD)Z") <= 35,
                "shouldSkipEntityRender 5-arg <= 35 B"
            );
            check(
                codeLengthOf(classBytes, "shouldSkipBlockEntityRender", "(Ljava/lang/Object;DDD)Z") <= 35,
                "shouldSkipBlockEntityRender <= 35 B"
            );
        } finally {
            MarrowBridge.errorSink = prevSink;
            VesselRuntime.reset();
        }
    }

    private static int codeLengthOf(byte[] classBytes, String methodName, String methodDesc) throws IOException {
        DataInputStream in = new DataInputStream(new java.io.ByteArrayInputStream(classBytes));
        in.readInt(); // magic
        in.readUnsignedShort(); // minor
        in.readUnsignedShort(); // major
        int cpCount = in.readUnsignedShort();
        String[] utf8 = new String[cpCount];
        for (int i = 1; i < cpCount; i++) {
            int tag = in.readUnsignedByte();
            switch (tag) {
                case 1:
                    utf8[i] = in.readUTF();
                    break;
                case 3:
                case 4:
                case 9:
                case 10:
                case 11:
                case 12:
                case 18:
                    in.skipBytes(4);
                    break;
                case 5:
                case 6:
                    in.skipBytes(8);
                    i++;
                    break;
                case 7:
                case 8:
                case 16:
                    in.skipBytes(2);
                    break;
                case 15:
                    in.skipBytes(3);
                    break;
                default:
                    throw new IOException("Unsupported constant pool tag: " + tag);
            }
        }
        in.skipBytes(6); // access, this, super
        int ifaces = in.readUnsignedShort();
        in.skipBytes(ifaces * 2);
        int fields = in.readUnsignedShort();
        for (int i = 0; i < fields; i++) {
            in.skipBytes(6);
            int attrs = in.readUnsignedShort();
            for (int a = 0; a < attrs; a++) {
                in.skipBytes(2);
                int len = in.readInt();
                in.skipBytes(len);
            }
        }
        int methods = in.readUnsignedShort();
        for (int i = 0; i < methods; i++) {
            in.skipBytes(2);
            String name = utf8[in.readUnsignedShort()];
            String desc = utf8[in.readUnsignedShort()];
            int attrs = in.readUnsignedShort();
            for (int a = 0; a < attrs; a++) {
                String attrName = utf8[in.readUnsignedShort()];
                int len = in.readInt();
                if (methodName.equals(name) && methodDesc.equals(desc) && "Code".equals(attrName)) {
                    in.skipBytes(4); // max_stack, max_locals
                    return in.readInt(); // code_length
                }
                in.skipBytes(len);
            }
        }
        return -1;
    }

    private static void testHotLoopGateAdapterLifecycle() throws Exception {
        MarrowBridge.ErrorSink prevSink = MarrowBridge.errorSink;
        VesselRuntime.reset();
        try {
            Field gateField = VesselRuntime.class.getDeclaredField("hotLoopGate");
            int mods = gateField.getModifiers();
            check(
                Modifier.isPublic(mods) && Modifier.isStatic(mods) && Modifier.isVolatile(mods)
                    && gateField.getType() == HotLoopGateAdapter.class,
                "hotLoopGate is public static volatile HotLoopGateAdapter"
            );
            check(VesselRuntime.hotLoopGate == null, "hotLoopGate null after reset");

            Set<String> methods = collectPublicStaticDescriptors(VesselRuntime.class);
            String[][] specs = new String[][] {
                { "setHotLoopGateAdapter", "(Lcom/marrow/bridge/VesselRuntime$HotLoopGateAdapter;)V" },
                { "vetoSectionCompile", "(Ljava/lang/Object;)Z" },
                { "onBufferSourceEndBatch", "(Ljava/lang/Object;)V" },
                { "onHudRenderHead", "(Ljava/lang/Object;Ljava/lang/Object;)Z" },
                { "onHudRenderTail", "(Ljava/lang/Object;)V" },
                { "runLightUpdates", "(Ljava/lang/Object;)I" },
                { "onCheckLightBlock", "(Ljava/lang/Object;Ljava/lang/Object;)V" },
                { "onHopperPushTick", "(Ljava/lang/Object;Ljava/lang/Object;Ljava/lang/Object;Ljava/lang/Object;)Z" },
                {
                    "onGetRecipeFor",
                    "(Ljava/lang/Object;Ljava/lang/Object;Ljava/lang/Object;Ljava/lang/Object;)Ljava/lang/Object;"
                },
                { "onGoalSelectorTick", "(Ljava/lang/Object;)Z" },
                { "onEntitySectionTick", "(Ljava/lang/Object;)Z" },
                { "shouldSkipBlockEntityRender", "(Ljava/lang/Object;)Z" }
            };
            for (int i = 0; i < specs.length; i++) {
                check(
                    methods.contains(specs[i][0] + specs[i][1]),
                    "VesselRuntime exposes " + specs[i][0] + specs[i][1]
                );
            }

            Object task = new Object();
            Object source = new Object();
            Object gui = new Object();
            Object arg = new Object();
            Object engine = new Object();
            Object pos = new Object();
            Object level = new Object();
            Object state = new Object();
            Object hopper = new Object();
            Object mgr = new Object();
            Object rType = new Object();
            Object input = new Object();
            Object selector = new Object();
            Object manager = new Object();
            Object be = new Object();

            // Null fast path returns fail-open values for every entrypoint (including null args).
            check(!VesselRuntime.vetoSectionCompile(task), "null hotLoop vetoSectionCompile false");
            check(!VesselRuntime.vetoSectionCompile(null), "null hotLoop vetoSectionCompile(null) false");
            VesselRuntime.onBufferSourceEndBatch(source);
            VesselRuntime.onBufferSourceEndBatch(null);
            check(!VesselRuntime.onHudRenderHead(gui, arg), "null hotLoop onHudRenderHead false");
            check(!VesselRuntime.onHudRenderHead(null, null), "null hotLoop onHudRenderHead(null) false");
            VesselRuntime.onHudRenderTail(gui);
            VesselRuntime.onHudRenderTail(null);
            checkEq(Integer.valueOf(-1), Integer.valueOf(VesselRuntime.runLightUpdates(engine)), "null hotLoop runLightUpdates -1");
            checkEq(Integer.valueOf(-1), Integer.valueOf(VesselRuntime.runLightUpdates(null)), "null hotLoop runLightUpdates(null) -1");
            VesselRuntime.onCheckLightBlock(engine, pos);
            VesselRuntime.onCheckLightBlock(null, null);
            check(!VesselRuntime.onHopperPushTick(level, pos, state, hopper), "null hotLoop onHopperPushTick false");
            check(VesselRuntime.onGetRecipeFor(mgr, rType, input, level) == null, "null hotLoop onGetRecipeFor null");
            check(!VesselRuntime.onGoalSelectorTick(selector), "null hotLoop onGoalSelectorTick false");
            check(!VesselRuntime.onEntitySectionTick(manager), "null hotLoop onEntitySectionTick false");
            check(!VesselRuntime.shouldSkipBlockEntityRender(be), "null hotLoop shouldSkipBlockEntityRender(Object) false");
            checkEq(Long.valueOf(0L), Long.valueOf(VesselRuntime.errorCount()), "null hotLoop 0 errors");

            // Empty default adapter returns safe fail-open values for all 11 methods.
            HotLoopGateAdapter defaults = new HotLoopGateAdapter() {};
            VesselRuntime.setHotLoopGateAdapter(defaults);
            check(VesselRuntime.hotLoopGate == defaults, "setHotLoopGateAdapter installs adapter");
            check(!VesselRuntime.vetoSectionCompile(task), "default vetoSectionCompile false");
            VesselRuntime.onBufferSourceEndBatch(source);
            check(!VesselRuntime.onHudRenderHead(gui, arg), "default onHudRenderHead false");
            VesselRuntime.onHudRenderTail(gui);
            checkEq(Integer.valueOf(-1), Integer.valueOf(VesselRuntime.runLightUpdates(engine)), "default runLightUpdates -1");
            VesselRuntime.onCheckLightBlock(engine, pos);
            check(!VesselRuntime.onHopperPushTick(level, pos, state, hopper), "default onHopperPushTick false");
            check(VesselRuntime.onGetRecipeFor(mgr, rType, input, level) == null, "default onGetRecipeFor null");
            check(!VesselRuntime.onGoalSelectorTick(selector), "default onGoalSelectorTick false");
            check(!VesselRuntime.onEntitySectionTick(manager), "default onEntitySectionTick false");
            check(!VesselRuntime.shouldSkipBlockEntityRender(be), "default shouldSkipBlockEntityRender(Object) false");
            checkEq(Long.valueOf(0L), Long.valueOf(VesselRuntime.errorCount()), "default adapter 0 errors");

            // Full delegate dispatch verifies exact arguments and return propagation.
            final boolean[] flag = new boolean[] { true };
            final int[] lightRet = new int[] { 0 };
            final Object recipeResult = Optional.of(new Object());
            final Object[] recipeRet = new Object[] { recipeResult };
            final boolean[] shouldThrow = new boolean[] { false };
            final AtomicInteger calls = new AtomicInteger();
            final Object[] seen = new Object[19];

            HotLoopGateAdapter adapter = new HotLoopGateAdapter() {
                @Override
                public boolean vetoSectionCompile(Object t) {
                    calls.incrementAndGet();
                    seen[0] = t;
                    if (shouldThrow[0]) {
                        throw new IllegalStateException("vetoSectionCompile boom");
                    }
                    return flag[0];
                }

                @Override
                public void onBufferSourceEndBatch(Object s) {
                    calls.incrementAndGet();
                    seen[1] = s;
                    if (shouldThrow[0]) {
                        throw new IllegalStateException("onBufferSourceEndBatch boom");
                    }
                }

                @Override
                public boolean onHudRenderHead(Object g, Object a) {
                    calls.incrementAndGet();
                    seen[2] = g;
                    seen[3] = a;
                    if (shouldThrow[0]) {
                        throw new IllegalStateException("onHudRenderHead boom");
                    }
                    return flag[0];
                }

                @Override
                public void onHudRenderTail(Object g) {
                    calls.incrementAndGet();
                    seen[4] = g;
                    if (shouldThrow[0]) {
                        throw new IllegalStateException("onHudRenderTail boom");
                    }
                }

                @Override
                public int runLightUpdates(Object e) {
                    calls.incrementAndGet();
                    seen[5] = e;
                    if (shouldThrow[0]) {
                        throw new IllegalStateException("runLightUpdates boom");
                    }
                    return lightRet[0];
                }

                @Override
                public void onCheckLightBlock(Object e, Object p) {
                    calls.incrementAndGet();
                    seen[6] = e;
                    seen[7] = p;
                    if (shouldThrow[0]) {
                        throw new IllegalStateException("onCheckLightBlock boom");
                    }
                }

                @Override
                public boolean onHopperPushTick(Object l, Object p, Object st, Object h) {
                    calls.incrementAndGet();
                    seen[8] = l;
                    seen[9] = p;
                    seen[10] = st;
                    seen[11] = h;
                    if (shouldThrow[0]) {
                        throw new IllegalStateException("onHopperPushTick boom");
                    }
                    return flag[0];
                }

                @Override
                public Object onGetRecipeFor(Object m, Object ty, Object in, Object l) {
                    calls.incrementAndGet();
                    seen[12] = m;
                    seen[13] = ty;
                    seen[14] = in;
                    seen[15] = l;
                    if (shouldThrow[0]) {
                        throw new IllegalStateException("onGetRecipeFor boom");
                    }
                    return recipeRet[0];
                }

                @Override
                public boolean onGoalSelectorTick(Object sel) {
                    calls.incrementAndGet();
                    seen[16] = sel;
                    if (shouldThrow[0]) {
                        throw new IllegalStateException("onGoalSelectorTick boom");
                    }
                    return flag[0];
                }

                @Override
                public boolean onEntitySectionTick(Object m) {
                    calls.incrementAndGet();
                    seen[17] = m;
                    if (shouldThrow[0]) {
                        throw new IllegalStateException("onEntitySectionTick boom");
                    }
                    return flag[0];
                }

                @Override
                public boolean shouldSkipBlockEntityRender(Object b) {
                    calls.incrementAndGet();
                    seen[18] = b;
                    if (shouldThrow[0]) {
                        throw new IllegalStateException("shouldSkipBlockEntityRender boom");
                    }
                    return flag[0];
                }
            };

            VesselRuntime.setHotLoopGateAdapter(adapter);
            check(VesselRuntime.vetoSectionCompile(task), "delegate vetoSectionCompile true");
            VesselRuntime.onBufferSourceEndBatch(source);
            check(VesselRuntime.onHudRenderHead(gui, arg), "delegate onHudRenderHead true");
            VesselRuntime.onHudRenderTail(gui);
            checkEq(Integer.valueOf(0), Integer.valueOf(VesselRuntime.runLightUpdates(engine)), "delegate runLightUpdates 0 preserved");
            VesselRuntime.onCheckLightBlock(engine, pos);
            check(VesselRuntime.onHopperPushTick(level, pos, state, hopper), "delegate onHopperPushTick true");
            check(VesselRuntime.onGetRecipeFor(mgr, rType, input, level) == recipeResult, "delegate onGetRecipeFor result");
            check(VesselRuntime.onGoalSelectorTick(selector), "delegate onGoalSelectorTick true");
            check(VesselRuntime.onEntitySectionTick(manager), "delegate onEntitySectionTick true");
            check(VesselRuntime.shouldSkipBlockEntityRender(be), "delegate shouldSkipBlockEntityRender(Object) true");
            checkEq(Integer.valueOf(11), Integer.valueOf(calls.get()), "delegate called 11 times");
            check(
                seen[0] == task && seen[1] == source && seen[2] == gui && seen[3] == arg
                    && seen[4] == gui && seen[5] == engine && seen[6] == engine && seen[7] == pos
                    && seen[8] == level && seen[9] == pos && seen[10] == state && seen[11] == hopper
                    && seen[12] == mgr && seen[13] == rType && seen[14] == input && seen[15] == level
                    && seen[16] == selector && seen[17] == manager && seen[18] == be,
                "delegate received exact argument references"
            );

            // Toggle returns and test direct volatile field assignment.
            flag[0] = false;
            lightRet[0] = 42;
            recipeRet[0] = null;
            VesselRuntime.hotLoopGate = adapter;
            check(!VesselRuntime.vetoSectionCompile(task), "delegate vetoSectionCompile false");
            check(!VesselRuntime.onHudRenderHead(gui, arg), "delegate onHudRenderHead false");
            checkEq(Integer.valueOf(42), Integer.valueOf(VesselRuntime.runLightUpdates(engine)), "delegate runLightUpdates 42");
            check(!VesselRuntime.onHopperPushTick(level, pos, state, hopper), "delegate onHopperPushTick false");
            check(VesselRuntime.onGetRecipeFor(mgr, rType, input, level) == null, "delegate onGetRecipeFor null");
            recipeRet[0] = Optional.empty();
            check(VesselRuntime.onGetRecipeFor(mgr, rType, input, level) == Optional.empty(), "delegate onGetRecipeFor Optional.empty");
            Object populatedRecipe = Optional.of("recipe-hit");
            recipeRet[0] = populatedRecipe;
            check(VesselRuntime.onGetRecipeFor(mgr, rType, input, level) == populatedRecipe, "delegate onGetRecipeFor populated Optional");
            recipeRet[0] = new Object();
            check(VesselRuntime.onGetRecipeFor(mgr, rType, input, level) == null, "delegate onGetRecipeFor non-Optional falls through as null");
            recipeRet[0] = null;
            check(!VesselRuntime.onGoalSelectorTick(selector), "delegate onGoalSelectorTick false");
            check(!VesselRuntime.onEntitySectionTick(manager), "delegate onEntitySectionTick false");
            check(!VesselRuntime.shouldSkipBlockEntityRender(be), "delegate shouldSkipBlockEntityRender(Object) false");
            lightRet[0] = -1;
            checkEq(Integer.valueOf(-1), Integer.valueOf(VesselRuntime.runLightUpdates(engine)), "delegate runLightUpdates -1");

            // Throwing delegate fails open and reports every hook error (never silent).
            final List<String> hookErrors = new ArrayList<String>();
            MarrowBridge.errorSink = new MarrowBridge.ErrorSink() {
                @Override
                public void onHookError(String hook, Throwable error) {
                    hookErrors.add(hook);
                }
            };
            shouldThrow[0] = true;
            check(!VesselRuntime.vetoSectionCompile(task), "throw vetoSectionCompile fails open");
            VesselRuntime.onBufferSourceEndBatch(source);
            check(!VesselRuntime.onHudRenderHead(gui, arg), "throw onHudRenderHead fails open");
            VesselRuntime.onHudRenderTail(gui);
            checkEq(Integer.valueOf(-1), Integer.valueOf(VesselRuntime.runLightUpdates(engine)), "throw runLightUpdates fails open");
            VesselRuntime.onCheckLightBlock(engine, pos);
            check(!VesselRuntime.onHopperPushTick(level, pos, state, hopper), "throw onHopperPushTick fails open");
            check(VesselRuntime.onGetRecipeFor(mgr, rType, input, level) == null, "throw onGetRecipeFor fails open");
            check(!VesselRuntime.onGoalSelectorTick(selector), "throw onGoalSelectorTick fails open");
            check(!VesselRuntime.onEntitySectionTick(manager), "throw onEntitySectionTick fails open");
            check(!VesselRuntime.shouldSkipBlockEntityRender(be), "throw shouldSkipBlockEntityRender(Object) fails open");
            checkEq(Long.valueOf(11L), Long.valueOf(VesselRuntime.errorCount()), "11 hot-loop errors recorded");
            checkEq(Integer.valueOf(11), Integer.valueOf(hookErrors.size()), "errorSink notified 11 times");
            for (int i = 1; i < specs.length; i++) {
                checkEq("VesselRuntime." + specs[i][0], hookErrors.get(i - 1), "error hook name " + specs[i][0]);
            }

            // VirtualMachineError is reported and rethrown (never swallowed).
            VesselRuntime.setHotLoopGateAdapter(new HotLoopGateAdapter() {
                @Override
                public boolean vetoSectionCompile(Object t) {
                    throw new InternalError("vm bool");
                }

                @Override
                public void onHudRenderTail(Object g) {
                    throw new InternalError("vm void");
                }

                @Override
                public int runLightUpdates(Object e) {
                    throw new InternalError("vm int");
                }

                @Override
                public Object onGetRecipeFor(Object m, Object ty, Object in, Object l) {
                    throw new InternalError("vm obj");
                }
            });
            expectThrows(InternalError.class, "vetoSectionCompile rethrows VME", new Action() {
                @Override
                public void run() {
                    VesselRuntime.vetoSectionCompile(null);
                }
            });
            expectThrows(InternalError.class, "onHudRenderTail rethrows VME", new Action() {
                @Override
                public void run() {
                    VesselRuntime.onHudRenderTail(null);
                }
            });
            expectThrows(InternalError.class, "runLightUpdates rethrows VME", new Action() {
                @Override
                public void run() {
                    VesselRuntime.runLightUpdates(null);
                }
            });
            expectThrows(InternalError.class, "onGetRecipeFor rethrows VME", new Action() {
                @Override
                public void run() {
                    VesselRuntime.onGetRecipeFor(null, null, null, null);
                }
            });
            checkEq(Long.valueOf(15L), Long.valueOf(VesselRuntime.errorCount()), "4 VME errors recorded before rethrow");

            // Fatal VirtualMachineError from errorSink must propagate; non-fatal sink error stays contained.
            final IllegalStateException gateFailure = new IllegalStateException("gate boom");
            final InternalError sinkVme = new InternalError("sink vme");
            VesselRuntime.setHotLoopGateAdapter(new HotLoopGateAdapter() {
                @Override
                public int runLightUpdates(Object e) {
                    throw gateFailure;
                }

                @Override
                public boolean vetoSectionCompile(Object t) {
                    throw gateFailure;
                }
            });
            MarrowBridge.errorSink = new MarrowBridge.ErrorSink() {
                @Override
                public void onHookError(String hook, Throwable error) {
                    throw sinkVme;
                }
            };
            Throwable caughtSinkVme = null;
            try {
                VesselRuntime.runLightUpdates(engine);
            } catch (Throwable t) {
                caughtSinkVme = t;
            }
            check(caughtSinkVme == sinkVme, "runLightUpdates propagates exact sink VME instance");
            check(VesselRuntime.lastError() == gateFailure, "lastError recorded original gate failure before sink VME");
            Throwable caughtVetoSinkVme = null;
            try {
                VesselRuntime.vetoSectionCompile(task);
            } catch (Throwable t) {
                caughtVetoSinkVme = t;
            }
            check(caughtVetoSinkVme == sinkVme, "vetoSectionCompile propagates exact sink VME instance");
            MarrowBridge.errorSink = new MarrowBridge.ErrorSink() {
                @Override
                public void onHookError(String hook, Throwable error) {
                    throw new RuntimeException("sink non-fatal");
                }
            };
            checkEq(Integer.valueOf(-1), Integer.valueOf(VesselRuntime.runLightUpdates(engine)), "non-fatal sink error still fails open");
            MarrowBridge.errorSink = null;

            // Explicit null clears adapter and prevents further dispatch.
            shouldThrow[0] = false;
            flag[0] = true;
            lightRet[0] = 7;
            recipeRet[0] = recipeResult;
            VesselRuntime.setHotLoopGateAdapter(adapter);
            int beforeClear = calls.get();
            VesselRuntime.setHotLoopGateAdapter(null);
            check(VesselRuntime.hotLoopGate == null, "setHotLoopGateAdapter(null) clears field");
            check(!VesselRuntime.vetoSectionCompile(task), "cleared vetoSectionCompile false");
            checkEq(Integer.valueOf(-1), Integer.valueOf(VesselRuntime.runLightUpdates(engine)), "cleared runLightUpdates -1");
            check(VesselRuntime.onGetRecipeFor(mgr, rType, input, level) == null, "cleared onGetRecipeFor null");
            check(!VesselRuntime.shouldSkipBlockEntityRender(be), "cleared shouldSkipBlockEntityRender false");
            checkEq(Integer.valueOf(beforeClear), Integer.valueOf(calls.get()), "cleared hot-loop adapter not invoked");

            // onShutdown() clears hotLoopGate.
            VesselRuntime.setHotLoopGateAdapter(adapter);
            check(VesselRuntime.vetoSectionCompile(task), "re-registered before onShutdown");
            VesselRuntime.onShutdown();
            check(VesselRuntime.hotLoopGate == null, "onShutdown clears hotLoopGate");
            check(!VesselRuntime.vetoSectionCompile(task), "onShutdown restores fail-open");

            // reset() clears hotLoopGate.
            VesselRuntime.setHotLoopGateAdapter(adapter);
            check(VesselRuntime.shouldSkipBlockEntityRender(be), "re-registered before reset");
            VesselRuntime.reset();
            check(VesselRuntime.hotLoopGate == null, "reset clears hotLoopGate");
            check(!VesselRuntime.shouldSkipBlockEntityRender(be), "reset restores fail-open");

            // Existing 4-arg RenderGateAdapter overload remains independent of hotLoopGate.
            VesselRuntime.setHotLoopGateAdapter(adapter);
            check(!VesselRuntime.shouldSkipBlockEntityRender(be, 0.0, 0.0, 0.0), "4-arg BE gate unaffected by hotLoopGate");
            check(VesselRuntime.shouldSkipBlockEntityRender(be), "1-arg BE gate reads hotLoopGate");

            // Every hot-loop static entrypoint must stay <= 35 bytes for HotSpot MaxInlineSize.
            byte[] classBytes = readClassBytes(VesselRuntime.class);
            for (int i = 1; i < specs.length; i++) {
                int len = codeLengthOf(classBytes, specs[i][0], specs[i][1]);
                check(
                    len > 0 && len <= 35,
                    specs[i][0] + specs[i][1] + " bytecode length " + len + " <= 35 B"
                );
            }
        } finally {
            MarrowBridge.errorSink = prevSink;
            VesselRuntime.reset();
        }
    }

    private static void testSectionTaskCompletionListenerLifecycle() throws Exception {
        MarrowBridge.ErrorSink prevSink = MarrowBridge.errorSink;
        VesselRuntime.reset();
        try {
            Set<String> methods = collectPublicStaticDescriptors(VesselRuntime.class);
            String retDesc =
                "(Ljava/util/concurrent/CompletableFuture;Ljava/lang/Object;)Ljava/util/concurrent/CompletableFuture;";
            String[][] specs = new String[][] {
                { "notifySectionTaskStarted", "(Ljava/lang/Object;)V" },
                { "notifySectionTaskCancelled", "(Ljava/lang/Object;)V" },
                { "notifySectionTaskCompleted", "(Ljava/lang/Object;)V" },
                { "onSectionTaskReturn", retDesc },
                {
                    "registerSectionTaskCompletionListener",
                    "(Lcom/marrow/bridge/VesselRuntime$SectionTaskCompletionListener;)V"
                },
                {
                    "unregisterSectionTaskCompletionListener",
                    "(Lcom/marrow/bridge/VesselRuntime$SectionTaskCompletionListener;)V"
                }
            };
            for (int i = 0; i < specs.length; i++) {
                check(
                    methods.contains(specs[i][0] + specs[i][1]),
                    "VesselRuntime exposes " + specs[i][0] + specs[i][1]
                );
            }
            byte[] classBytes = readClassBytes(VesselRuntime.class);
            for (int i = 0; i < 4; i++) {
                int len = codeLengthOf(classBytes, specs[i][0], specs[i][1]);
                check(
                    len > 0 && len <= 35,
                    specs[i][0] + specs[i][1] + " bytecode length " + len + " <= 35 B"
                );
            }

            Object task = new Object();
            CompletableFuture<String> emptyPending = new CompletableFuture<String>();
            VesselRuntime.registerSectionTaskCompletionListener(null);
            VesselRuntime.unregisterSectionTaskCompletionListener(null);
            VesselRuntime.notifySectionTaskStarted(task);
            VesselRuntime.notifySectionTaskCancelled(task);
            VesselRuntime.notifySectionTaskCompleted(task);
            check(
                VesselRuntime.onSectionTaskReturn(emptyPending, task) == emptyPending,
                "onSectionTaskReturn returns same future instance with no listener"
            );

            final List<String> events = new ArrayList<String>();
            SectionTaskCompletionListener l1 = new SectionTaskCompletionListener() {
                @Override
                public void onSectionTaskCompleted(Object t) {
                    events.add("l1:done:" + (t == task));
                }

                @Override
                public void onSectionTaskStarted(Object t) {
                    events.add("l1:start:" + (t == task));
                }

                @Override
                public void onSectionTaskCancelled(Object t) {
                    events.add("l1:cancel:" + (t == task));
                }
            };
            final AtomicInteger l2Done = new AtomicInteger();
            SectionTaskCompletionListener l2 = new SectionTaskCompletionListener() {
                @Override
                public void onSectionTaskCompleted(Object t) {
                    l2Done.incrementAndGet();
                }
            };
            // Deduplicated registration by identity.
            VesselRuntime.registerSectionTaskCompletionListener(l1);
            VesselRuntime.registerSectionTaskCompletionListener(l1);
            VesselRuntime.registerSectionTaskCompletionListener(l2);

            // Backing array stores WeakReference entries.
            Field fListeners = VesselRuntime.class.getDeclaredField("sectionTaskListeners");
            fListeners.setAccessible(true);
            WeakReference<?>[] arr = (WeakReference<?>[]) fListeners.get(null);
            checkEq(Integer.valueOf(2), Integer.valueOf(arr.length), "deduplicated 2 listener weak refs");

            VesselRuntime.notifySectionTaskStarted(null);
            VesselRuntime.notifySectionTaskCancelled(null);
            VesselRuntime.notifySectionTaskCompleted(null);
            check(
                VesselRuntime.onSectionTaskReturn(emptyPending, null) == emptyPending,
                "onSectionTaskReturn with null task returns same future"
            );
            check(events.isEmpty() && l2Done.get() == 0, "null task does not fire listeners");

            VesselRuntime.notifySectionTaskStarted(task);
            VesselRuntime.notifySectionTaskCancelled(task);
            VesselRuntime.notifySectionTaskCompleted(task);
            checkEq(
                Arrays.asList("l1:start:true", "l1:cancel:true", "l1:done:true"),
                events,
                "l1 received start, cancel, completed in order"
            );
            checkEq(Integer.valueOf(1), Integer.valueOf(l2Done.get()), "l2 default start/cancel and done");

            // Already-done and null futures notify immediately without allocating wrapper.
            CompletableFuture<String> doneFut = CompletableFuture.completedFuture("ok");
            check(
                VesselRuntime.onSectionTaskReturn(doneFut, task) == doneFut,
                "onSectionTaskReturn returns already-done future unchanged"
            );
            checkEq(Integer.valueOf(2), Integer.valueOf(l2Done.get()), "already-done future notified immediately");
            check(
                VesselRuntime.onSectionTaskReturn(null, task) == null,
                "onSectionTaskReturn(null, task) returns null"
            );
            checkEq(Integer.valueOf(3), Integer.valueOf(l2Done.get()), "null future notified immediately");

            // Pending future notifies strictly upon completion (normal and exceptional).
            CompletableFuture<String> pending = new CompletableFuture<String>();
            CompletableFuture<?> wrapped = VesselRuntime.onSectionTaskReturn(pending, task);
            checkEq(Integer.valueOf(3), Integer.valueOf(l2Done.get()), "pending future waits before notifying");
            pending.complete("val");
            checkEq(Integer.valueOf(4), Integer.valueOf(l2Done.get()), "pending future notified on complete");
            checkEq("val", wrapped.getNow(null), "wrapped future preserves completion value");

            CompletableFuture<String> failing = new CompletableFuture<String>();
            CompletableFuture<?> wrappedFail = VesselRuntime.onSectionTaskReturn(failing, task);
            IllegalStateException boom = new IllegalStateException("task-fail");
            failing.completeExceptionally(boom);
            checkEq(Integer.valueOf(5), Integer.valueOf(l2Done.get()), "failing future notified on exception");
            check(wrappedFail.isCompletedExceptionally(), "wrapped future preserves exceptional completion");

            // Throwing listener reports error without blocking l2 or corrupting future result.
            final List<String> reportedHooks = new ArrayList<String>();
            MarrowBridge.errorSink = new MarrowBridge.ErrorSink() {
                @Override
                public void onHookError(String hook, Throwable t) {
                    reportedHooks.add(hook);
                }
            };
            SectionTaskCompletionListener bad = new SectionTaskCompletionListener() {
                @Override
                public void onSectionTaskCompleted(Object t) {
                    throw new IllegalArgumentException("bad-listener");
                }
            };
            VesselRuntime.unregisterSectionTaskCompletionListener(l2);
            VesselRuntime.registerSectionTaskCompletionListener(bad);
            VesselRuntime.registerSectionTaskCompletionListener(l2);
            long prevErrs = VesselRuntime.errorCount();
            CompletableFuture<String> pendingOk = new CompletableFuture<String>();
            CompletableFuture<?> wrappedOk = VesselRuntime.onSectionTaskReturn(pendingOk, task);
            pendingOk.complete("survived");
            checkEq("survived", wrappedOk.getNow(null), "throwing listener does not fail wrapped future");
            checkEq(Integer.valueOf(6), Integer.valueOf(l2Done.get()), "l2 still invoked after throwing listener");
            check(VesselRuntime.errorCount() == prevErrs + 1L, "throwing listener increments errorCount");
            check(
                reportedHooks.contains("VesselRuntime.notifySectionTaskCompleted"),
                "throwing listener reported to errorSink"
            );
            VesselRuntime.unregisterSectionTaskCompletionListener(bad);

            // VirtualMachineError propagates from listener.
            final InternalError vme = new InternalError("vme-test");
            SectionTaskCompletionListener vmeListener = new SectionTaskCompletionListener() {
                @Override
                public void onSectionTaskCompleted(Object t) {
                    throw vme;
                }
            };
            VesselRuntime.registerSectionTaskCompletionListener(vmeListener);
            Throwable caughtVme = null;
            try {
                VesselRuntime.notifySectionTaskCompleted(task);
            } catch (Throwable t) {
                caughtVme = t;
            }
            check(caughtVme == vme, "VirtualMachineError propagates from section task listener");
            checkEq(Integer.valueOf(7), Integer.valueOf(l2Done.get()), "l2 ran before vmeListener threw");

            // Cleared WeakReference is pruned cleanly on dispatch.
            VesselRuntime.onShutdown();
            checkEq(
                Integer.valueOf(0),
                Integer.valueOf(((WeakReference<?>[]) fListeners.get(null)).length),
                "onShutdown clears sectionTaskListeners"
            );
            fListeners.set(null, new WeakReference<?>[] { new WeakReference<SectionTaskCompletionListener>(null) });
            CompletableFuture<String> afterGc = new CompletableFuture<String>();
            check(
                VesselRuntime.onSectionTaskReturn(afterGc, task) == afterGc,
                "only-cleared weak refs return future unchanged and prune"
            );
            checkEq(
                Integer.valueOf(0),
                Integer.valueOf(((WeakReference<?>[]) fListeners.get(null)).length),
                "cleared weak ref pruned from sectionTaskListeners"
            );

            // reset() also clears listeners.
            VesselRuntime.registerSectionTaskCompletionListener(l2);
            VesselRuntime.reset();
            VesselRuntime.notifySectionTaskCompleted(task);
            checkEq(Integer.valueOf(7), Integer.valueOf(l2Done.get()), "reset clears sectionTaskListeners");
        } finally {
            MarrowBridge.errorSink = prevSink;
            VesselRuntime.reset();
        }
    }

    private static void testSectionTaskReturnCancellationIsolation() throws Exception {
        VesselRuntime.reset();
        try {
            final Object task = new Object();
            final AtomicInteger doneCount = new AtomicInteger();
            final List<String> order = new ArrayList<String>();
            SectionTaskCompletionListener listener = new SectionTaskCompletionListener() {
                @Override
                public void onSectionTaskCompleted(Object t) {
                    if (t == task) {
                        doneCount.incrementAndGet();
                        order.add("listener");
                    }
                }
            };
            VesselRuntime.registerSectionTaskCompletionListener(listener);

            // 1. Cancelling the returned future while upstream is pending must not suppress
            //    notification when upstream completes normally.
            CompletableFuture<String> upstreamOk = new CompletableFuture<String>();
            CompletableFuture<?> returnedOk = VesselRuntime.onSectionTaskReturn(upstreamOk, task);
            check(returnedOk.cancel(false), "cancel(false) succeeds on pending returned stage");
            check(!upstreamOk.isDone(), "cancelling returned stage leaves upstream pending");
            checkEq(Integer.valueOf(0), Integer.valueOf(doneCount.get()), "cancel does not notify before upstream completes");
            upstreamOk.complete("uploaded");
            checkEq(Integer.valueOf(1), Integer.valueOf(doneCount.get()), "upstream normal completion still notifies after cancel");
            check(returnedOk.isCancelled(), "returned stage stays cancelled");

            // 2. Cancelling the returned future must not suppress notification when upstream fails.
            CompletableFuture<String> upstreamFail = new CompletableFuture<String>();
            CompletableFuture<?> returnedFail = VesselRuntime.onSectionTaskReturn(upstreamFail, task);
            check(returnedFail.cancel(true), "cancel(true) succeeds on pending returned stage");
            checkEq(Integer.valueOf(1), Integer.valueOf(doneCount.get()), "cancel(true) does not notify early");
            upstreamFail.completeExceptionally(new IllegalStateException("upload-failed"));
            checkEq(Integer.valueOf(2), Integer.valueOf(doneCount.get()), "upstream failure still notifies after cancel");

            // 3. Completing the returned future externally must not suppress upstream notification.
            CompletableFuture<String> upstreamSpoof = new CompletableFuture<String>();
            @SuppressWarnings("unchecked")
            CompletableFuture<Object> returnedSpoof =
                (CompletableFuture<Object>) VesselRuntime.onSectionTaskReturn(upstreamSpoof, task);
            check(returnedSpoof.complete("spoof"), "external complete succeeds on returned stage");
            checkEq(Integer.valueOf(2), Integer.valueOf(doneCount.get()), "external complete does not notify early");
            upstreamSpoof.complete("real");
            checkEq(Integer.valueOf(3), Integer.valueOf(doneCount.get()), "upstream completion notifies after external complete");

            // 4. Cancelling upstream directly notifies listeners and fails returned stage.
            CompletableFuture<String> upstreamCancel = new CompletableFuture<String>();
            CompletableFuture<?> returnedUpstreamCancel = VesselRuntime.onSectionTaskReturn(upstreamCancel, task);
            check(upstreamCancel.cancel(false), "upstream cancel succeeds");
            checkEq(Integer.valueOf(4), Integer.valueOf(doneCount.get()), "upstream cancel notifies listener");
            check(returnedUpstreamCancel.isCompletedExceptionally(), "returned stage fails on upstream cancel");

            // 5. Normal completion invokes listeners strictly before downstream caller callbacks.
            order.clear();
            CompletableFuture<String> upstreamOrder = new CompletableFuture<String>();
            CompletableFuture<?> returnedOrder = VesselRuntime.onSectionTaskReturn(upstreamOrder, task);
            returnedOrder.whenComplete(new BiConsumer<Object, Throwable>() {
                @Override
                public void accept(Object value, Throwable err) {
                    order.add("caller:" + value + ":" + (err == null));
                }
            });
            upstreamOrder.complete("done");
            checkEq(
                Arrays.asList("listener", "caller:done:true"),
                order,
                "listener runs before downstream caller callback on returned stage"
            );
            checkEq(Integer.valueOf(5), Integer.valueOf(doneCount.get()), "listener notified once for ordered completion");

            // 6. Null upstream result relays cleanly to returned stage.
            CompletableFuture<String> upstreamNull = new CompletableFuture<String>();
            CompletableFuture<?> returnedNull = VesselRuntime.onSectionTaskReturn(upstreamNull, task);
            upstreamNull.complete(null);
            check(returnedNull.isDone() && !returnedNull.isCompletedExceptionally(), "null result completes normally");
            check(returnedNull.join() == null, "null result preserved on returned stage");
            checkEq(Integer.valueOf(6), Integer.valueOf(doneCount.get()), "null result notifies listener");
        } finally {
            VesselRuntime.reset();
        }
    }

    private static void testNullRendererSentinelContract() throws Exception {
        RendererCacheAdapter prevEntity = VesselRuntime.entityRendererCache;
        RendererCacheAdapter prevBlock = VesselRuntime.blockEntityRendererCache;
        VesselRuntime.reset();
        try {
            Field sentinelField = VesselRuntime.class.getDeclaredField("NULL_RENDERER_SENTINEL");
            int mods = sentinelField.getModifiers();
            check(
                Modifier.isPublic(mods) && Modifier.isStatic(mods) && Modifier.isFinal(mods)
                    && sentinelField.getType() == Object.class,
                "NULL_RENDERER_SENTINEL is public static final Object"
            );
            check(VesselRuntime.NULL_RENDERER_SENTINEL != null, "NULL_RENDERER_SENTINEL non-null");

            int ep = VesselRuntime.currentRendererEpoch();
            FakeType beType = new FakeType("sentinel-be");
            CountingMap bMap = new CountingMap();
            Object realBeRenderer = new Object();
            bMap.put(beType, realBeRenderer);
            beType.marrow$cachedRenderer = new RendererCacheEntry(bMap, ep, VesselRuntime.NULL_RENDERER_SENTINEL);
            beType.marrow$rendererEpoch = ep;
            FakeBlockEntityDispatcher bDisp = new FakeBlockEntityDispatcher(bMap);
            FakeBlockEntity be = new FakeBlockEntity(beType);

            check(((RendererCacheEntry) beType.marrow$cachedRenderer).renderer == null, "entry constructor unwraps sentinel");
            check(VesselRuntime.getBlockEntityRendererCached(bDisp, be) == null, "sentinel BE wrapper unwraps to null");
            check(VesselRuntime.resolveBlockEntityRenderer(beType, bMap) == null, "sentinel BE resolve unwraps to null");
            check(VesselRuntime.DEFAULT_BLOCK_ENTITY_RENDERER_CACHE.getRenderer(beType) == null, "sentinel BE adapter unwraps to null");
            checkEq(Integer.valueOf(0), Integer.valueOf(bMap.gets), "sentinel BE hit skips map get");

            // Raw null renderer entry also caches cleanly without sentinel.
            beType.marrow$cachedRenderer = new RendererCacheEntry(bMap, ep, null);
            check(VesselRuntime.resolveBlockEntityRenderer(beType, bMap) == null, "raw null BE entry hits as null");
            checkEq(Integer.valueOf(0), Integer.valueOf(bMap.gets), "raw null BE hit skips map get");

            // Raw un-wrapped NULL_RENDERER_SENTINEL unwraps in adapter and misses map-bound lookups.
            beType.marrow$cachedRenderer = VesselRuntime.NULL_RENDERER_SENTINEL;
            check(VesselRuntime.DEFAULT_BLOCK_ENTITY_RENDERER_CACHE.getRenderer(beType) == null, "raw sentinel adapter unwraps to null");
            check(VesselRuntime.resolveBlockEntityRenderer(beType, bMap) == realBeRenderer, "raw sentinel does not match map-bound entry");
            checkEq(Integer.valueOf(1), Integer.valueOf(bMap.gets), "raw sentinel misses once to publish bound entry");
            beType.marrow$cachedRenderer = new RendererCacheEntry(bMap, ep, VesselRuntime.NULL_RENDERER_SENTINEL);

            FakeType eType = new FakeType("sentinel-entity");
            CountingMap eMap = new CountingMap();
            Object realEntityRenderer = new Object();
            eMap.put(eType, realEntityRenderer);
            eType.marrow$cachedRenderer = new RendererCacheEntry(eMap, ep, VesselRuntime.NULL_RENDERER_SENTINEL);
            eType.marrow$rendererEpoch = ep;
            FakeEntityDispatcher eDisp = new FakeEntityDispatcher(eMap);
            FakeEntity ent = new FakeEntity(eType);

            check(VesselRuntime.getEntityRendererCached(eDisp, ent) == null, "sentinel entity wrapper unwraps to null");
            check(VesselRuntime.resolveEntityRenderer(eType, eMap) == null, "sentinel entity resolve unwraps to null");
            check(VesselRuntime.DEFAULT_ENTITY_RENDERER_CACHE.getRenderer(eType) == null, "sentinel entity adapter unwraps to null");
            checkEq(Integer.valueOf(0), Integer.valueOf(eMap.gets), "sentinel entity hit skips map get");

            // Fallback cache caches null renderer for un-injected BlockEntityType via sentinel without leaking it.
            Object plainBeType = new Object();
            bMap.put(plainBeType, null);
            FakeBlockEntity plainBe = new FakeBlockEntity(plainBeType);
            check(VesselRuntime.getBlockEntityRendererCached(bDisp, plainBe) == null, "plain BE null miss -> null");
            check(VesselRuntime.getBlockEntityRendererCached(bDisp, plainBe) == null, "plain BE null hit -> null");
            checkEq(Integer.valueOf(2), Integer.valueOf(bMap.gets), "plain BE null cached in fallback");

            // Custom adapter returning map-bound NULL_RENDERER_SENTINEL hits and unwraps to null;
            // raw unwrapped sentinel or wrong-map entry misses and reads bMap directly.
            final int currentEp = ep;
            final AtomicReference<Object> customCached = new AtomicReference<Object>(
                new RendererCacheEntry(bMap, currentEp, VesselRuntime.NULL_RENDERER_SENTINEL)
            );
            VesselRuntime.blockEntityRendererCache = new RendererCacheAdapter() {
                @Override
                public int getEpoch(Object type) {
                    return currentEp;
                }

                @Override
                public Object getRenderer(Object type) {
                    return customCached.get();
                }

                @Override
                public void set(Object type, Object renderer, int epoch) {}
            };
            check(VesselRuntime.getBlockEntityRendererCached(bDisp, be) == null, "custom adapter map-bound sentinel unwraps to null");
            checkEq(Integer.valueOf(2), Integer.valueOf(bMap.gets), "custom adapter map-bound sentinel skips map get");
            customCached.set(VesselRuntime.NULL_RENDERER_SENTINEL);
            check(VesselRuntime.getBlockEntityRendererCached(bDisp, be) == realBeRenderer, "custom adapter raw sentinel without map identity misses");
            checkEq(Integer.valueOf(3), Integer.valueOf(bMap.gets), "custom adapter raw sentinel queries map directly");
            customCached.set(new RendererCacheEntry(new CountingMap(), currentEp, VesselRuntime.NULL_RENDERER_SENTINEL));
            check(VesselRuntime.getBlockEntityRendererCached(bDisp, be) == realBeRenderer, "custom adapter wrong-map entry misses");
            checkEq(Integer.valueOf(4), Integer.valueOf(bMap.gets), "custom adapter wrong-map entry queries map directly");

            // Epoch bump invalidates sentinel slot and refreshes from map.
            VesselRuntime.blockEntityRendererCache = VesselRuntime.DEFAULT_BLOCK_ENTITY_RENDERER_CACHE;
            VesselRuntime.bumpRendererEpoch();
            check(VesselRuntime.getBlockEntityRendererCached(bDisp, be) == realBeRenderer, "bump invalidates sentinel BE");
            check(VesselRuntime.getEntityRendererCached(eDisp, ent) == realEntityRenderer, "bump invalidates sentinel entity");
            checkEq(Long.valueOf(0L), Long.valueOf(VesselRuntime.errorCount()), "sentinel contract 0 errors");
        } finally {
            VesselRuntime.entityRendererCache = prevEntity;
            VesselRuntime.blockEntityRendererCache = prevBlock;
            VesselRuntime.reset();
        }
    }

    private static void testRendererCacheMapIdentityAndStaleWriterRace() throws Exception {
        RendererCacheAdapter prevEntity = VesselRuntime.entityRendererCache;
        RendererCacheAdapter prevBlock = VesselRuntime.blockEntityRendererCache;
        VesselRuntime.reset();
        try {
            final FakeType zombie = new FakeType("race-zombie");
            final Object oldRenderer = new Object();
            final Object newRenderer = new Object();
            final CountDownLatch inOldGet = new CountDownLatch(1);
            final CountDownLatch releaseOldGet = new CountDownLatch(1);
            final Map<Object, Object> oldMap = new HashMap<Object, Object>() {
                private static final long serialVersionUID = 1L;

                @Override
                public Object get(Object key) {
                    inOldGet.countDown();
                    try {
                        releaseOldGet.await(10L, TimeUnit.SECONDS);
                    } catch (InterruptedException ie) {
                        Thread.currentThread().interrupt();
                    }
                    return super.get(key);
                }
            };
            oldMap.put(zombie, oldRenderer);
            final CountingMap newMap = new CountingMap();
            newMap.put(zombie, newRenderer);

            // 1. Stale map sampled before reload, resumed under new epoch, must not poison newMap.
            final int epBefore = VesselRuntime.currentRendererEpoch();
            final int epAfter = VesselRuntime.bumpRendererEpoch();
            check(epAfter != epBefore, "epoch bumped before stale-map cache fill");
            check(VesselRuntime.cacheEntityRenderer(zombie, oldMapWithoutBlock(zombie, oldRenderer), epAfter) == oldRenderer,
                "stale map fill returns oldRenderer to stale caller");
            check(VesselRuntime.resolveEntityRenderer(zombie, newMap) == newRenderer,
                "lookup with newMap misses stale-map entry at same epoch");
            checkEq(Integer.valueOf(1), Integer.valueOf(newMap.gets), "newMap queried once");
            check(VesselRuntime.resolveEntityRenderer(zombie, newMap) == newRenderer,
                "subsequent lookup with newMap hits cache");
            checkEq(Integer.valueOf(1), Integer.valueOf(newMap.gets), "newMap cached after refresh");

            // 2. Concurrent stale writer paused inside oldMap.get during reload cannot corrupt new epoch.
            final FakeType zombie2 = new FakeType("race-zombie-2");
            oldMap.put(zombie2, oldRenderer);
            final CountingMap newMap2 = new CountingMap();
            newMap2.put(zombie2, newRenderer);
            final int ep1 = VesselRuntime.bumpRendererEpoch();
            final AtomicReference<Object> staleRes = new AtomicReference<Object>();
            final AtomicReference<Throwable> staleErr = new AtomicReference<Throwable>();
            Thread staleWriter = new Thread(new Runnable() {
                @Override
                public void run() {
                    try {
                        staleRes.set(VesselRuntime.cacheEntityRenderer(zombie2, oldMap, ep1));
                    } catch (Throwable t) {
                        staleErr.set(t);
                    }
                }
            }, "vessel-renderer-stale-writer");
            staleWriter.start();
            check(inOldGet.await(10L, TimeUnit.SECONDS), "stale writer entered oldMap.get");
            int ep2 = VesselRuntime.bumpRendererEpoch();
            check(VesselRuntime.resolveEntityRenderer(zombie2, newMap2) == newRenderer, "new epoch resolves newRenderer");
            releaseOldGet.countDown();
            staleWriter.join(10000L);
            check(staleErr.get() == null, "stale writer zero errors");
            check(staleRes.get() == oldRenderer, "stale writer returned oldRenderer");
            check(VesselRuntime.resolveEntityRenderer(zombie2, newMap2) == newRenderer,
                "new epoch still returns newRenderer after stale writer finishes");
            checkEq(Integer.valueOf(ep2), Integer.valueOf(VesselRuntime.DEFAULT_ENTITY_RENDERER_CACHE.getEpoch(zombie2)),
                "epoch remains ep2");

            // 3. Fallback cache for un-injected type also validates map identity at same epoch.
            Object plain = new Object();
            Map<Object, Object> plainOld = Collections.<Object, Object>singletonMap(plain, oldRenderer);
            CountingMap plainNew = new CountingMap();
            plainNew.put(plain, newRenderer);
            check(VesselRuntime.cacheBlockEntityRenderer(plain, plainOld, ep2) == oldRenderer, "fallback stale map fill");
            check(VesselRuntime.resolveBlockEntityRenderer(plain, plainNew) == newRenderer,
                "fallback lookup with plainNew misses plainOld at same epoch");
            checkEq(Integer.valueOf(1), Integer.valueOf(plainNew.gets), "fallback plainNew queried once");
            check(VesselRuntime.resolveBlockEntityRenderer(plain, plainNew) == newRenderer,
                "fallback plainNew cached");
            checkEq(Integer.valueOf(1), Integer.valueOf(plainNew.gets), "fallback plainNew hit skips map");

            // 4. Non-volatile renderer fields are declined by default inspector (uses fallback cache safely).
            PlainNonVolatileRendererType nonVol = new PlainNonVolatileRendererType();
            CountingMap nvMap = new CountingMap();
            nvMap.put(nonVol, newRenderer);
            check(VesselRuntime.resolveEntityRenderer(nonVol, nvMap) == newRenderer, "non-volatile type resolves via fallback");
            check(nonVol.marrow$cachedRenderer == null, "non-volatile marrow$cachedRenderer left untouched");
            checkEq(Integer.valueOf(0), Integer.valueOf(nonVol.marrow$rendererEpoch), "non-volatile marrow$rendererEpoch left untouched");
            check(VesselRuntime.weakKeyFallbacks() > 0L, "non-volatile type incremented fallback counter");
        } finally {
            VesselRuntime.entityRendererCache = prevEntity;
            VesselRuntime.blockEntityRendererCache = prevBlock;
            VesselRuntime.reset();
        }
    }

    private static Map<Object, Object> oldMapWithoutBlock(Object key, Object val) {
        Map<Object, Object> m = new HashMap<Object, Object>();
        m.put(key, val);
        return m;
    }

    private static void awaitThreadBlocked(Thread t, String label) {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10L);
        while (t.getState() != Thread.State.BLOCKED) {
            if (System.nanoTime() > deadline) {
                fail(label + " timed out waiting for BLOCKED (state=" + t.getState() + ")");
                return;
            }
            Thread.yield();
        }
    }

    private static void testLazyDataFixerStaleSupplierAcrossReset() throws Exception {
        VesselRuntime.resetLazyDataFixerForTest();
        try {
            Field lockField = VesselRuntime.class.getDeclaredField("DFU_LOCK");
            lockField.setAccessible(true);
            Object dfuLock = lockField.get(null);

            // 1. Reset while waiter is queued before DFU_LOCK skips the stale registered supplier.
            final AtomicInteger calls1 = new AtomicInteger();
            final Object built1 = new Object();
            final Supplier<Object> sup1 = new Supplier<Object>() {
                @Override
                public Object get() {
                    calls1.incrementAndGet();
                    return built1;
                }
            };
            VesselRuntime.registerDataFixerSupplier(sup1);
            final AtomicReference<Object> waiterRes1 = new AtomicReference<Object>(new Object());
            final AtomicReference<Throwable> waiterErr1 = new AtomicReference<Throwable>();
            final CountDownLatch started1 = new CountDownLatch(1);
            Thread waiter1 = new Thread(new Runnable() {
                @Override
                public void run() {
                    started1.countDown();
                    try {
                        waiterRes1.set(VesselRuntime.lazyDataFixer());
                    } catch (Throwable t) {
                        waiterErr1.set(t);
                    }
                }
            }, "vessel-dfu-reset-waiter-1");
            synchronized (dfuLock) {
                waiter1.start();
                check(started1.await(10L, TimeUnit.SECONDS), "DFU waiter 1 started");
                awaitThreadBlocked(waiter1, "DFU waiter 1");
                VesselRuntime.resetLazyDataFixerForTest();
            }
            waiter1.join(10000L);
            check(waiterErr1.get() == null, "DFU waiter 1 zero errors");
            check(waiterRes1.get() == null, "DFU waiter 1 returns null after reset clears supplier");
            checkEq(Integer.valueOf(0), Integer.valueOf(calls1.get()), "stale DFU supplier not invoked after reset");

            // 2. Init + reset while waiter is blocked invokes supplier once and returns null to waiter.
            final AtomicInteger calls2 = new AtomicInteger();
            final Object built2 = new Object();
            VesselRuntime.registerDataFixerSupplier(new Supplier<Object>() {
                @Override
                public Object get() {
                    calls2.incrementAndGet();
                    return built2;
                }
            });
            final AtomicReference<Object> waiterRes2 = new AtomicReference<Object>(new Object());
            final AtomicReference<Throwable> waiterErr2 = new AtomicReference<Throwable>();
            final CountDownLatch started2 = new CountDownLatch(1);
            Thread waiter2 = new Thread(new Runnable() {
                @Override
                public void run() {
                    started2.countDown();
                    try {
                        waiterRes2.set(VesselRuntime.lazyDataFixer());
                    } catch (Throwable t) {
                        waiterErr2.set(t);
                    }
                }
            }, "vessel-dfu-reset-waiter-2");
            Object first;
            synchronized (dfuLock) {
                waiter2.start();
                check(started2.await(10L, TimeUnit.SECONDS), "DFU waiter 2 started");
                awaitThreadBlocked(waiter2, "DFU waiter 2");
                first = VesselRuntime.lazyDataFixer();
                VesselRuntime.resetLazyDataFixerForTest();
            }
            waiter2.join(10000L);
            check(first == built2, "main thread received built2");
            check(waiterErr2.get() == null, "DFU waiter 2 zero errors");
            check(waiterRes2.get() == null, "DFU waiter 2 returns null after init + reset");
            checkEq(Integer.valueOf(1), Integer.valueOf(calls2.get()), "DFU supplier ran exactly once across init + reset");
        } finally {
            VesselRuntime.resetLazyDataFixerForTest();
        }
    }

    private static void testResetRestoresDefaultsAndClearsState() throws Exception {
        VesselRuntime.stateFieldBinder = null;
        VesselRuntime.quadKeyExtractor = null;
        VesselRuntime.shapeKeyExtractor = null;
        VesselRuntime.entityRendererCache = null;
        VesselRuntime.blockEntityRendererCache = null;
        VesselRuntime.terrainDrawHandler = null;
        VesselRuntime.hotLoopGate = new HotLoopGateAdapter() {};
        VesselRuntime.beginReload();
        VesselRuntime.dedupQuad(makeQuad(1));
        VesselRuntime.dedupQuad(makeQuad(1));
        VesselRuntime.deferDataFixerOptimize(Collections.singleton("player"));
        VesselRuntime.getOrCreateLazy(new Supplier<Object>() {
            @Override
            public Object get() {
                return "dfu";
            }
        });

        VesselRuntime.reset();
        check(VesselRuntime.stateFieldBinder == VesselRuntime.DEFAULT_STATE_FIELD_BINDER, "reset restores binder");
        check(VesselRuntime.quadKeyExtractor == VesselRuntime.DEFAULT_QUAD_KEY_EXTRACTOR, "reset restores quad");
        check(VesselRuntime.shapeKeyExtractor == VesselRuntime.DEFAULT_SHAPE_KEY_EXTRACTOR, "reset restores shape");
        check(VesselRuntime.entityRendererCache == VesselRuntime.DEFAULT_ENTITY_RENDERER_CACHE, "reset restores entity");
        check(VesselRuntime.blockEntityRendererCache == VesselRuntime.DEFAULT_BLOCK_ENTITY_RENDERER_CACHE, "reset restores block");
        check(VesselRuntime.terrainDrawHandler == VesselRuntime.DEFAULT_TERRAIN_DRAW_HANDLER, "reset restores terrain");
        check(VesselRuntime.hotLoopGate == null, "reset clears hotLoopGate");
        check(!VesselRuntime.isReloadActive(), "reset ends reload");
        checkEq(Long.valueOf(0L), Long.valueOf(VesselRuntime.retainedEntryCount()), "reset retained == 0");
        checkEq(Long.valueOf(0L), Long.valueOf(VesselRuntime.internedCount()), "reset interned == 0");
        checkEq(Long.valueOf(0L), Long.valueOf(VesselRuntime.quadDedupHits()), "reset quadDedupHits == 0");
        checkEq(Long.valueOf(0L), Long.valueOf(VesselRuntime.quadDedupMisses()), "reset quadDedupMisses == 0");
        checkEq(Long.valueOf(0L), Long.valueOf(VesselRuntime.shapeDedupHits()), "reset shapeDedupHits == 0");
        checkEq(Long.valueOf(0L), Long.valueOf(VesselRuntime.shapeDedupMisses()), "reset shapeDedupMisses == 0");
        checkEq(Long.valueOf(0L), Long.valueOf(VesselRuntime.vertexInternHits()), "reset vertexInternHits == 0");
        checkEq(Long.valueOf(0L), Long.valueOf(VesselRuntime.weakKeyFallbacks()), "reset weakKeyFallbacks == 0");
        checkEq(Long.valueOf(0L), Long.valueOf(VesselRuntime.weakKeyAllocations()), "reset weakKeyAllocations == 0");
        check(!VesselRuntime.isDataFixerInitialized(), "reset clears DFU");
        check(VesselRuntime.pendingOptimizeTypes().isEmpty(), "reset clears pending optimize types");
        assertPoolsNull("after reset");
    }

    private static SyntheticArrayShape makeSyntheticShape(int seed, boolean populateFaces) {
        BitSet bs = new BitSet();
        bs.set(seed & 63);
        bs.set(64 + ((seed >>> 6) & 63));
        int xMax = 1 + (seed & 3);
        int yMax = 1 + ((seed >>> 2) & 3);
        int zMax = 1 + ((seed >>> 4) & 3);
        SyntheticBitSetDiscreteShape discrete = new SyntheticBitSetDiscreteShape(
            4, 4, 4, bs, 0, 0, 0, xMax, yMax, zMax
        );
        IndexedDoubleList xs = new IndexedDoubleList(new double[] { 0.0, (seed % 16 + 0.5) / 16.0, 1.0 });
        IndexedDoubleList ys = new IndexedDoubleList(new double[] { 0.0, ((seed / 16) + 0.25) / 16.0, 1.0 });
        IndexedDoubleList zs = new IndexedDoubleList(new double[] { 0.0, ((seed + 7) % 16 + 0.5) / 16.0, 1.0 });
        SyntheticArrayShape shape = new SyntheticArrayShape(discrete, xs, ys, zs);
        if (populateFaces) {
            shape.faces = new SyntheticVoxelShape[] { shape };
        }
        return shape;
    }

    private interface StateFactory {
        Object create(String label);
    }

    private static class BaseInjectedState {
        public SharedStateMatrix marrow$matrix;
        public int marrow$stateIdx;
    }

    private static final class InjectedStateSub extends BaseInjectedState {
        final String name;

        InjectedStateSub(String name) {
            this.name = name;
        }
    }

    private static final class PrivateInjectedState {
        final String name;
        @SuppressWarnings("unused")
        private Object marrow$stateMatrix;
        @SuppressWarnings("unused")
        private int marrow$stateIndex;

        PrivateInjectedState(String name) {
            this.name = name;
        }
    }

    private static final class CompactPairState {
        final String name;
        @SuppressWarnings("unused")
        Object marrow$compactState;
        @SuppressWarnings("unused")
        int marrow$neighbors;

        CompactPairState(String name) {
            this.name = name;
        }
    }

    private static final class CompactSlotState {
        final String name;
        @SuppressWarnings("unused")
        private Object marrow$compactState;

        CompactSlotState(String name) {
            this.name = name;
        }
    }

    private enum FakeDirection {
        DOWN, UP, NORTH, SOUTH, WEST, EAST
    }

    private static class SyntheticBakedQuad {
        protected final int[] vertices;
        protected final int tintIndex;
        protected final FakeDirection direction;
        protected final Object sprite;
        private final boolean shade;

        SyntheticBakedQuad(int[] vertices, int tintIndex, FakeDirection direction, Object sprite, boolean shade) {
            this.vertices = vertices;
            this.tintIndex = tintIndex;
            this.direction = direction;
            this.sprite = sprite;
            this.shade = shade;
        }

        @SuppressWarnings("unused")
        public boolean isShade() {
            return shade;
        }
    }

    private static final class ExtendedBakedQuad extends SyntheticBakedQuad {
        @SuppressWarnings("unused")
        final int lightEmission;
        @SuppressWarnings("unused")
        final boolean hasAmbientOcclusion;

        ExtendedBakedQuad(
            int[] vertices,
            int tintIndex,
            FakeDirection direction,
            Object sprite,
            boolean shade,
            int lightEmission,
            boolean hasAmbientOcclusion
        ) {
            super(vertices, tintIndex, direction, sprite, shade);
            this.lightEmission = lightEmission;
            this.hasAmbientOcclusion = hasAmbientOcclusion;
        }
    }

    private static final class MultiIntArrayQuad {
        final int[] header;
        final int[] verts;
        final int tint;

        MultiIntArrayQuad(int[] header, int[] verts, int tint) {
            this.header = header;
            this.verts = verts;
            this.tint = tint;
        }

        @SuppressWarnings("unused")
        int[] getVertices() {
            return verts;
        }
    }

    private static final class ValueQuad {
        final int a;
        final long b;

        ValueQuad(int a, long b) {
            this.a = a;
            this.b = b;
        }

        @Override
        public int hashCode() {
            return 31 * a + (int) (b ^ (b >>> 32));
        }

        @Override
        public boolean equals(Object o) {
            if (!(o instanceof ValueQuad)) {
                return false;
            }
            ValueQuad other = (ValueQuad) o;
            return this.a == other.a && this.b == other.b;
        }
    }

    private static abstract class SyntheticDiscreteShape {
        protected final int xSize;
        protected final int ySize;
        protected final int zSize;

        SyntheticDiscreteShape(int xSize, int ySize, int zSize) {
            this.xSize = xSize;
            this.ySize = ySize;
            this.zSize = zSize;
        }
    }

    private static final class SyntheticBitSetDiscreteShape extends SyntheticDiscreteShape {
        @SuppressWarnings("unused")
        private final BitSet storage;
        @SuppressWarnings("unused")
        private final int xMin;
        @SuppressWarnings("unused")
        private final int yMin;
        @SuppressWarnings("unused")
        private final int zMin;
        @SuppressWarnings("unused")
        private final int xMax;
        @SuppressWarnings("unused")
        private final int yMax;
        @SuppressWarnings("unused")
        private final int zMax;

        SyntheticBitSetDiscreteShape(
            int xSize, int ySize, int zSize, BitSet storage,
            int xMin, int yMin, int zMin, int xMax, int yMax, int zMax
        ) {
            super(xSize, ySize, zSize);
            this.storage = storage;
            this.xMin = xMin;
            this.yMin = yMin;
            this.zMin = zMin;
            this.xMax = xMax;
            this.yMax = yMax;
            this.zMax = zMax;
        }
    }

    private static final class IndexedDoubleList {
        private final double[] values;

        IndexedDoubleList(double[] values) {
            this.values = values;
        }

        @SuppressWarnings("unused")
        public int size() {
            return values.length;
        }

        @SuppressWarnings("unused")
        public double getDouble(int i) {
            return values[i];
        }
    }

    private static final class ToArrayDoubleList {
        private final double[] values;

        ToArrayDoubleList(double[] values) {
            this.values = values;
        }

        @SuppressWarnings("unused")
        public double[] toDoubleArray() {
            return values;
        }
    }

    private static abstract class SyntheticVoxelShape {
        protected final SyntheticDiscreteShape shape;
        SyntheticVoxelShape[] faces;

        SyntheticVoxelShape(SyntheticDiscreteShape shape) {
            this.shape = shape;
        }
    }

    private static final class SyntheticArrayShape extends SyntheticVoxelShape {
        @SuppressWarnings("unused")
        private final Object xs;
        @SuppressWarnings("unused")
        private final Object ys;
        @SuppressWarnings("unused")
        private final Object zs;

        SyntheticArrayShape(SyntheticDiscreteShape shape, Object xs, Object ys, Object zs) {
            super(shape);
            this.xs = xs;
            this.ys = ys;
            this.zs = zs;
        }
    }

    private static final class RawDoubleArrayShape {
        @SuppressWarnings("unused")
        final double[] xs;
        @SuppressWarnings("unused")
        final double[] ys;
        @SuppressWarnings("unused")
        final double[] zs;

        RawDoubleArrayShape(double[] xs, double[] ys, double[] zs) {
            this.xs = xs;
            this.ys = ys;
            this.zs = zs;
        }
    }

    private static final class ListShape {
        @SuppressWarnings("unused")
        final List<Double> xs;

        ListShape(List<Double> xs) {
            this.xs = xs;
        }
    }

    private static final class CyclicShape {
        @SuppressWarnings("unused")
        final double[] xs;
        @SuppressWarnings("unused")
        CyclicShape next;

        CyclicShape(double[] xs) {
            this.xs = xs;
        }
    }

    private static final class FakeState {
        final String name;
        SharedStateMatrix matrix;
        int stateIdx = -1;

        FakeState(String name) {
            this.name = name;
        }

        @Override
        public String toString() {
            return name;
        }
    }

    private static final class PlainNonVolatileRendererType {
        Object marrow$cachedRenderer;
        int marrow$rendererEpoch;
    }

    private static final class FakeType {
        final String name;
        volatile Object marrow$cachedRenderer;
        volatile int marrow$rendererEpoch;

        FakeType(String name) {
            this.name = name;
        }

        @Override
        public String toString() {
            return name;
        }
    }

    private static class FakeEntity {
        private final Object type;

        FakeEntity(Object type) {
            this.type = type;
        }

        public Object getType() {
            return type;
        }
    }

    private static class FakePlayer extends FakeEntity {
        FakePlayer(Object type) {
            super(type);
        }
    }

    private static final class FakePlayerSub extends FakePlayer {
        FakePlayerSub(Object type) {
            super(type);
        }
    }

    private static final class FakeMannequin extends FakeEntity {
        FakeMannequin(Object type) {
            super(type);
        }
    }

    private static final class FakeBlockEntity {
        private final Object type;

        FakeBlockEntity(Object type) {
            this.type = type;
        }

        Object getType() {
            return type;
        }
    }

    private static final class FakeEntityDispatcher {
        @SuppressWarnings("unused")
        private final Map<Object, Object> renderers;

        FakeEntityDispatcher(Map<Object, Object> renderers) {
            this.renderers = renderers;
        }
    }

    private static final class FakeBlockEntityDispatcher {
        @SuppressWarnings("unused")
        final Map<Object, Object> renderers;

        FakeBlockEntityDispatcher(Map<Object, Object> renderers) {
            this.renderers = renderers;
        }
    }

    private static final class FakeBadDispatcher {
        @SuppressWarnings("unused")
        private final String renderers = "not-a-map";
    }

    private static final class MappedEntityType {
        volatile Object marrow$cachedRenderer;
        volatile int marrow$rendererEpoch;
    }

    private static final class MappedBeType {
        volatile Object marrow$cachedRenderer;
        volatile int marrow$rendererEpoch;
    }

    private static class MappedEntity {
        private final MappedEntityType kind;

        MappedEntity(MappedEntityType kind) {
            this.kind = kind;
        }

        @SuppressWarnings("unused")
        MappedEntityType fetchKind() {
            return kind;
        }
    }

    private static final class MappedEntityWrongRet {
        private final Object kind;

        MappedEntityWrongRet(Object kind) {
            this.kind = kind;
        }

        @SuppressWarnings("unused")
        Object fetchKind() {
            return kind;
        }
    }

    private static class MappedAvatar extends MappedEntity {
        MappedAvatar(MappedEntityType kind) {
            super(kind);
        }
    }

    private static final class MappedAvatarSub extends MappedAvatar {
        MappedAvatarSub(MappedEntityType kind) {
            super(kind);
        }
    }

    private static final class MappedDummy extends MappedEntity {
        MappedDummy(MappedEntityType kind) {
            super(kind);
        }
    }

    private static final class MappedEntityNamedPlayer extends MappedEntity {
        MappedEntityNamedPlayer(MappedEntityType kind) {
            super(kind);
        }
    }

    private static final class MappedBe {
        private final MappedBeType kind;

        MappedBe(MappedBeType kind) {
            this.kind = kind;
        }

        @SuppressWarnings("unused")
        MappedBeType readBeKind() {
            return kind;
        }
    }

    private static final class MappedEntityDispatcher {
        @SuppressWarnings("unused")
        private final Map<Object, Object> customEntityRenderers;

        MappedEntityDispatcher(Map<Object, Object> map) {
            this.customEntityRenderers = map;
        }
    }

    private static final class MappedBeDispatcher {
        @SuppressWarnings("unused")
        private final Map<Object, Object> customBeRenderers;

        MappedBeDispatcher(Map<Object, Object> map) {
            this.customBeRenderers = map;
        }
    }

    /** Defines minimal default-package 1.21.1-named stub classes in an isolated ClassLoader. */
    private static final class Obf121Stubs {
        final Object zombieType;
        final Object playerType;
        final Object beType;
        final Object zombie;
        final Object player;
        final Object blockEntity;
        private final Constructor<?> entityDispCtor;
        private final Constructor<?> beDispCtor;

        private Obf121Stubs(
            Object zombieType,
            Object playerType,
            Object beType,
            Object zombie,
            Object player,
            Object blockEntity,
            Constructor<?> entityDispCtor,
            Constructor<?> beDispCtor
        ) {
            this.zombieType = zombieType;
            this.playerType = playerType;
            this.beType = beType;
            this.zombie = zombie;
            this.player = player;
            this.blockEntity = blockEntity;
            this.entityDispCtor = entityDispCtor;
            this.beDispCtor = beDispCtor;
        }

        Object newEntityDispatcher(Map<?, ?> map) throws Exception {
            return entityDispCtor.newInstance(map);
        }

        Object newBeDispatcher(Map<?, ?> map) throws Exception {
            return beDispCtor.newInstance(map);
        }

        static Obf121Stubs create() throws Exception {
            Obf121Loader loader = new Obf121Loader();
            Class<?> bsx = loader.define("bsx", buildEmptyClass("bsx", "java/lang/Object"));
            Class<?> bsr = loader.define("bsr", buildHolderClass("bsr", "java/lang/Object", "n", "Lbsx;", "am"));
            loader.define("btn", buildSubClass("btn", "bsr", "(Lbsx;)V"));
            Class<?> cmx = loader.define("cmx", buildSubClass("cmx", "btn", "(Lbsx;)V"));
            Class<?> dqj = loader.define("dqj", buildEmptyClass("dqj", "java/lang/Object"));
            Class<?> dqh = loader.define("dqh", buildHolderClass("dqh", "java/lang/Object", "e", "Ldqj;", "r"));
            Class<?> gkh = loader.define("gkh", buildHolderClass("gkh", "java/lang/Object", "h", "Ljava/util/Map;", null));
            Class<?> ggy = loader.define("ggy", buildHolderClass("ggy", "java/lang/Object", "d", "Ljava/util/Map;", null));
            Object zt = bsx.getDeclaredConstructor().newInstance();
            Object pt = bsx.getDeclaredConstructor().newInstance();
            Object bt = dqj.getDeclaredConstructor().newInstance();
            Object z = bsr.getDeclaredConstructor(bsx).newInstance(zt);
            Object p = cmx.getDeclaredConstructor(bsx).newInstance(pt);
            Object b = dqh.getDeclaredConstructor(dqj).newInstance(bt);
            return new Obf121Stubs(
                zt, pt, bt, z, p, b,
                gkh.getDeclaredConstructor(Map.class),
                ggy.getDeclaredConstructor(Map.class)
            );
        }

        private static final class Obf121Loader extends ClassLoader {
            Obf121Loader() {
                super(VesselRuntimeTest.class.getClassLoader());
            }

            Class<?> define(String name, byte[] bytes) {
                return defineClass(name, bytes, 0, bytes.length);
            }
        }

        private static byte[] buildEmptyClass(String name, String superName) throws IOException {
            MiniCp cp = new MiniCp();
            int thisCls = cp.cls(name);
            int superCls = cp.cls(superName);
            int initName = cp.utf8("<init>");
            int voidDesc = cp.utf8("()V");
            int superInit = cp.methodRef(superName, "<init>", "()V");
            int codeName = cp.utf8("Code");
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            DataOutputStream d = new DataOutputStream(out);
            cp.writeHeader(d, thisCls, superCls);
            d.writeShort(0); // fields
            d.writeShort(1); // methods
            d.writeShort(0x0001); // public
            d.writeShort(initName);
            d.writeShort(voidDesc);
            d.writeShort(1);
            writeCode(d, codeName, 1, 1, new byte[] {
                0x2A, (byte) 0xB7, (byte) (superInit >> 8), (byte) superInit, (byte) 0xB1
            });
            d.writeShort(0); // class attrs
            return out.toByteArray();
        }

        private static byte[] buildSubClass(String name, String superName, String ctorDesc) throws IOException {
            MiniCp cp = new MiniCp();
            int thisCls = cp.cls(name);
            int superCls = cp.cls(superName);
            int initName = cp.utf8("<init>");
            int descIdx = cp.utf8(ctorDesc);
            int superInit = cp.methodRef(superName, "<init>", ctorDesc);
            int codeName = cp.utf8("Code");
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            DataOutputStream d = new DataOutputStream(out);
            cp.writeHeader(d, thisCls, superCls);
            d.writeShort(0); // fields
            d.writeShort(1); // methods
            d.writeShort(0x0001);
            d.writeShort(initName);
            d.writeShort(descIdx);
            d.writeShort(1);
            writeCode(d, codeName, 2, 2, new byte[] {
                0x2A, 0x2B, (byte) 0xB7, (byte) (superInit >> 8), (byte) superInit, (byte) 0xB1
            });
            d.writeShort(0);
            return out.toByteArray();
        }

        private static byte[] buildHolderClass(
            String name,
            String superName,
            String fieldName,
            String fieldDesc,
            String getterName
        ) throws IOException {
            MiniCp cp = new MiniCp();
            int thisCls = cp.cls(name);
            int superCls = cp.cls(superName);
            int fName = cp.utf8(fieldName);
            int fDesc = cp.utf8(fieldDesc);
            int fRef = cp.fieldRef(name, fieldName, fieldDesc);
            int initName = cp.utf8("<init>");
            int ctorDesc = cp.utf8("(" + fieldDesc + ")V");
            int superInit = cp.methodRef(superName, "<init>", "()V");
            int gName = getterName != null ? cp.utf8(getterName) : 0;
            int gDesc = getterName != null ? cp.utf8("()" + fieldDesc) : 0;
            int codeName = cp.utf8("Code");
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            DataOutputStream d = new DataOutputStream(out);
            cp.writeHeader(d, thisCls, superCls);
            d.writeShort(1); // fields
            d.writeShort(0x0012); // private final
            d.writeShort(fName);
            d.writeShort(fDesc);
            d.writeShort(0);
            d.writeShort(getterName != null ? 2 : 1); // methods
            // ctor
            d.writeShort(0x0001);
            d.writeShort(initName);
            d.writeShort(ctorDesc);
            d.writeShort(1);
            writeCode(d, codeName, 2, 2, new byte[] {
                0x2A, (byte) 0xB7, (byte) (superInit >> 8), (byte) superInit,
                0x2A, 0x2B, (byte) 0xB5, (byte) (fRef >> 8), (byte) fRef,
                (byte) 0xB1
            });
            if (getterName != null) {
                d.writeShort(0x0001);
                d.writeShort(gName);
                d.writeShort(gDesc);
                d.writeShort(1);
                writeCode(d, codeName, 1, 1, new byte[] {
                    0x2A, (byte) 0xB4, (byte) (fRef >> 8), (byte) fRef, (byte) 0xB0
                });
            }
            d.writeShort(0);
            return out.toByteArray();
        }

        private static void writeCode(DataOutputStream d, int codeName, int maxStack, int maxLocals, byte[] code)
            throws IOException {
            d.writeShort(codeName);
            d.writeInt(12 + code.length);
            d.writeShort(maxStack);
            d.writeShort(maxLocals);
            d.writeInt(code.length);
            d.write(code);
            d.writeShort(0); // exception table
            d.writeShort(0); // attrs
        }

        private static final class MiniCp {
            private final ByteArrayOutputStream buf = new ByteArrayOutputStream();
            private final DataOutputStream out = new DataOutputStream(buf);
            private final Map<String, Integer> dedup = new HashMap<String, Integer>();
            private int next = 1;

            int utf8(String s) throws IOException {
                String k = "U:" + s;
                Integer e = dedup.get(k);
                if (e != null) {
                    return e.intValue();
                }
                int idx = next++;
                out.writeByte(1);
                out.writeUTF(s);
                dedup.put(k, Integer.valueOf(idx));
                return idx;
            }

            int cls(String internal) throws IOException {
                String k = "C:" + internal;
                Integer e = dedup.get(k);
                if (e != null) {
                    return e.intValue();
                }
                int u = utf8(internal);
                int idx = next++;
                out.writeByte(7);
                out.writeShort(u);
                dedup.put(k, Integer.valueOf(idx));
                return idx;
            }

            int nat(String name, String desc) throws IOException {
                String k = "N:" + name + ":" + desc;
                Integer e = dedup.get(k);
                if (e != null) {
                    return e.intValue();
                }
                int n = utf8(name);
                int ds = utf8(desc);
                int idx = next++;
                out.writeByte(12);
                out.writeShort(n);
                out.writeShort(ds);
                dedup.put(k, Integer.valueOf(idx));
                return idx;
            }

            int fieldRef(String owner, String name, String desc) throws IOException {
                return memberRef(9, owner, name, desc);
            }

            int methodRef(String owner, String name, String desc) throws IOException {
                return memberRef(10, owner, name, desc);
            }

            private int memberRef(int tag, String owner, String name, String desc) throws IOException {
                String k = tag + ":" + owner + ":" + name + ":" + desc;
                Integer e = dedup.get(k);
                if (e != null) {
                    return e.intValue();
                }
                int c = cls(owner);
                int nt = nat(name, desc);
                int idx = next++;
                out.writeByte(tag);
                out.writeShort(c);
                out.writeShort(nt);
                dedup.put(k, Integer.valueOf(idx));
                return idx;
            }

            void writeHeader(DataOutputStream d, int thisCls, int superCls) throws IOException {
                out.flush();
                d.writeInt(0xCAFEBABE);
                d.writeShort(0);
                d.writeShort(52);
                d.writeShort(next);
                d.write(buf.toByteArray());
                d.writeShort(0x0021); // public super
                d.writeShort(thisCls);
                d.writeShort(superCls);
                d.writeShort(0); // interfaces
            }
        }
    }

    private static class FakeShape {
        final int id;

        FakeShape(int id) {
            this.id = id;
        }

        @Override
        public int hashCode() {
            return id * 31 + 17;
        }

        @Override
        public boolean equals(Object o) {
            return (o instanceof FakeShape) && ((FakeShape) o).id == this.id;
        }
    }

    private static final class FakeShapeSub extends FakeShape {
        FakeShapeSub(int id) {
            super(id);
        }
    }

    private static final class IdentityQuad {
        final int id;

        IdentityQuad(int id) {
            this.id = id;
        }
    }

    private static final class ValueKey {
        final int value;

        ValueKey(int value) {
            this.value = value;
        }

        @Override
        public int hashCode() {
            return value;
        }

        @Override
        public boolean equals(Object o) {
            return (o instanceof ValueKey) && ((ValueKey) o).value == this.value;
        }
    }

    private static final class CountingMap extends HashMap<Object, Object> {
        private static final long serialVersionUID = 1L;
        int gets;

        @Override
        public Object get(Object key) {
            gets++;
            return super.get(key);
        }
    }

    private interface Action {
        void run() throws Exception;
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
