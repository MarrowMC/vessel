package com.marrow.hostcore;

import com.marrow.hostcore.VesselLightEngine.DataLayerAdapter;
import com.marrow.hostcore.VesselLightEngine.LightStats;
import com.marrow.hostcore.VesselLightEngine.SectionLightStore;
import com.marrow.hostcore.VesselSimAccel.CompactSineLUT;
import com.marrow.hostcore.VesselSimAccel.EntitySectionMap;
import com.marrow.hostcore.VesselSimAccel.FastTickQueue;
import com.marrow.hostcore.VesselSimAccel.PropertyPairCache;
import com.marrow.hostcore.VesselSimAccel.SectionTickFilter;
import com.marrow.hostcore.VesselSimAccel.TickEntry;
import java.io.ByteArrayOutputStream;
import java.lang.ref.WeakReference;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.NoSuchElementException;
import java.util.PriorityQueue;
import java.util.Random;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

/**
 * Pure Java 8 verification suite for {@link VesselLightEngine} and {@link VesselSimAccel}.
 */
public final class VesselLightSimTest {
    private static int passed;
    private static int failed;

    private VesselLightSimTest() {}

    /** Fake Minecraft 1.7.10 {@code NibbleArray} used to test {@link DataLayerAdapter} binding. */
    public static final class FakeNibbleArray {
        public final byte[] data;

        public FakeNibbleArray() {
            this.data = new byte[VesselLightEngine.NIBBLE_ARRAY_BYTES];
        }
    }

    /** Fake Minecraft 1.14+ {@code DataLayer} used to test {@link DataLayerAdapter} binding. */
    public static final class FakeDataLayer {
        protected byte[] data;
        private int defaultValue;

        public FakeDataLayer(int defaultValue) {
            this.defaultValue = defaultValue & 0xF;
            this.data = null;
        }

        public boolean isEmpty() {
            return data == null && defaultValue == 0;
        }

        public boolean isDefinitelyHomogenous() {
            return data == null;
        }

        public byte[] getData() {
            if (data == null) {
                data = new byte[VesselLightEngine.NIBBLE_ARRAY_BYTES];
                if (defaultValue != 0) {
                    VesselLightEngine.fillNibble(data, defaultValue);
                }
            }
            return data;
        }

        public void fill(int level) {
            this.defaultValue = level & 0xF;
            this.data = null;
        }

        public int get(int x, int y, int z) {
            if (data == null) {
                return defaultValue;
            }
            return VesselLightEngine.getNibble(data, x, y, z);
        }

        public void set(int x, int y, int z, int level) {
            VesselLightEngine.setNibble(getData(), x, y, z, level);
        }
    }

    /** Compact in-memory {@link SectionLightStore} supporting arbitrary loaded chunks and uniform layers. */
    private static final class TestLightStore implements SectionLightStore {
        private final Set<Long> loadedChunks = new HashSet<Long>();
        private final Map<Long, byte[]> blockArrays = new HashMap<Long, byte[]>();
        private final Map<Long, Integer> blockUniform = new HashMap<Long, Integer>();
        private final Map<Long, byte[]> skyArrays = new HashMap<Long, byte[]>();
        private final Map<Long, Integer> skyUniform = new HashMap<Long, Integer>();
        private final Map<Long, Integer> emissions = new HashMap<Long, Integer>();
        private final Map<Long, Integer> opacities = new HashMap<Long, Integer>();
        private final Map<Long, Integer> occlusions = new HashMap<Long, Integer>();
        private final Map<Long, Integer> nonEmptyCounts = new HashMap<Long, Integer>();
        private final int minSecY;
        private final int maxSecY;
        private final boolean provideHeightmaps;
        private final Map<Long, int[]> heightmaps = new HashMap<Long, int[]>();
        int dirtyCallbacks;
        int skyAllocations;
        int blockAllocations;

        TestLightStore(int minSecY, int maxSecY) {
            this(minSecY, maxSecY, false);
        }

        TestLightStore(int minSecY, int maxSecY, boolean provideHeightmaps) {
            this.minSecY = minSecY;
            this.maxSecY = maxSecY;
            this.provideHeightmaps = provideHeightmaps;
        }

        void loadChunk(int cx, int cz) {
            loadedChunks.add(chunkKey(cx, cz));
        }

        boolean isLoaded(int sx, int sy, int sz) {
            return sy >= minSecY && sy <= maxSecY && loadedChunks.contains(chunkKey(sx, sz));
        }

        void setBlock(int x, int y, int z, int emission, int opacity, int occlusion) {
            long bk = VesselSimAccel.packBlockPos(x, y, z);
            boolean wasNonEmpty = emissions.containsKey(bk) || opacities.containsKey(bk) || occlusions.containsKey(bk);
            if (emission > 0) {
                emissions.put(bk, Integer.valueOf(emission));
            } else {
                emissions.remove(bk);
            }
            if (opacity > 0) {
                opacities.put(bk, Integer.valueOf(opacity));
            } else {
                opacities.remove(bk);
            }
            if (occlusion != 0) {
                occlusions.put(bk, Integer.valueOf(occlusion));
            } else {
                occlusions.remove(bk);
            }
            boolean isNonEmpty = emission > 0 || opacity > 0 || occlusion != 0;
            if (wasNonEmpty != isNonEmpty) {
                long sk = VesselSimAccel.packSectionKey(x >> 4, y >> 4, z >> 4);
                int cur = nonEmptyCounts.getOrDefault(sk, Integer.valueOf(0)).intValue();
                int next = isNonEmpty ? cur + 1 : cur - 1;
                if (next <= 0) {
                    nonEmptyCounts.remove(sk);
                } else {
                    nonEmptyCounts.put(sk, Integer.valueOf(next));
                }
            }
        }

        int getBlockLight(int x, int y, int z) {
            return readLight(false, x, y, z);
        }

        int getSkyLight(int x, int y, int z) {
            return readLight(true, x, y, z);
        }

        private int readLight(boolean isSky, int x, int y, int z) {
            long sk = VesselSimAccel.packSectionKey(x >> 4, y >> 4, z >> 4);
            Map<Long, byte[]> arrays = isSky ? skyArrays : blockArrays;
            byte[] arr = arrays.get(sk);
            if (arr != null) {
                return VesselLightEngine.getNibble(arr, x & 15, y & 15, z & 15);
            }
            Map<Long, Integer> uni = isSky ? skyUniform : blockUniform;
            Integer u = uni.get(sk);
            return u != null ? u.intValue() : 0;
        }

        @Override
        public byte[] getLightArray(boolean isSky, int sx, int sy, int sz) {
            if (!isLoaded(sx, sy, sz)) {
                return null;
            }
            return (isSky ? skyArrays : blockArrays).get(VesselSimAccel.packSectionKey(sx, sy, sz));
        }

        @Override
        public int getUniformLight(boolean isSky, int sx, int sy, int sz) {
            if (!isLoaded(sx, sy, sz)) {
                return -1;
            }
            Integer u = (isSky ? skyUniform : blockUniform).get(VesselSimAccel.packSectionKey(sx, sy, sz));
            return u != null ? u.intValue() : 0;
        }

        @Override
        public byte[] getOrCreateLightArray(boolean isSky, int sx, int sy, int sz, int fillLevel) {
            if (!isLoaded(sx, sy, sz)) {
                return null;
            }
            long sk = VesselSimAccel.packSectionKey(sx, sy, sz);
            Map<Long, byte[]> arrays = isSky ? skyArrays : blockArrays;
            byte[] existing = arrays.get(sk);
            if (existing != null) {
                return existing;
            }
            byte[] fresh = new byte[VesselLightEngine.NIBBLE_ARRAY_BYTES];
            if (fillLevel != 0) {
                VesselLightEngine.fillNibble(fresh, fillLevel);
            }
            arrays.put(sk, fresh);
            (isSky ? skyUniform : blockUniform).remove(sk);
            if (isSky) {
                skyAllocations++;
            } else {
                blockAllocations++;
            }
            return fresh;
        }

        @Override
        public void setUniformLight(boolean isSky, int sx, int sy, int sz, int level) {
            if (!isLoaded(sx, sy, sz)) {
                return;
            }
            long sk = VesselSimAccel.packSectionKey(sx, sy, sz);
            (isSky ? skyArrays : blockArrays).remove(sk);
            (isSky ? skyUniform : blockUniform).put(sk, Integer.valueOf(level & 0xF));
        }

        @Override
        public boolean isSectionEmpty(int sx, int sy, int sz) {
            return !nonEmptyCounts.containsKey(VesselSimAccel.packSectionKey(sx, sy, sz));
        }

        @Override
        public int getBlockEmission(int wx, int wy, int wz) {
            Integer v = emissions.get(VesselSimAccel.packBlockPos(wx, wy, wz));
            return v != null ? v.intValue() : 0;
        }

        @Override
        public int getBlockOpacity(int wx, int wy, int wz) {
            Integer v = opacities.get(VesselSimAccel.packBlockPos(wx, wy, wz));
            return v != null ? v.intValue() : 0;
        }

        @Override
        public int getOcclusionMask(int wx, int wy, int wz) {
            Integer v = occlusions.get(VesselSimAccel.packBlockPos(wx, wy, wz));
            return v != null ? v.intValue() : VesselLightEngine.OCCLUDE_NONE;
        }

        @Override
        public int[] getHeightmap(int cx, int cz) {
            if (!provideHeightmaps) {
                return null;
            }
            long ck = chunkKey(cx, cz);
            int[] hm = heightmaps.get(ck);
            if (hm == null) {
                hm = new int[VesselLightEngine.COLUMN_AREA];
                heightmaps.put(ck, hm);
            }
            return hm;
        }

        @Override
        public void markSectionDirty(boolean isSky, int sx, int sy, int sz) {
            dirtyCallbacks++;
        }

        private static long chunkKey(int cx, int cz) {
            return (((long) cx) << 32) | ((long) cz & 0xFFFFFFFFL);
        }
    }

    /** Entry point; exits 0 when all checks pass, 1 otherwise. */
    public static void main(String[] args) throws Exception {
        testNibbleAndQueuePacking();
        testVersionBoundsAndLifecycle();
        testBlockLightSingleTorchAndBreak();
        testBlockLightOverlappingTorchesAndDimEmitter();
        testBlockLightOpaqueToDimEmitter();
        testBlockLightGlowstoneAndDowngrade();
        testBlockLightOpaqueWallAndOpacity();
        testBlockLightDirectionalSlabOcclusion();
        testBlockLightCrossSectionAndCrossChunk();
        testDataLayerAdapterBinding();
        testLevelLightEngineBridgeModernAndLegacy();
        testLevelLightEngineBridgeFallbackAndRetention();
        testLevelLightEngineBridgeWorldUnloadEpochIsolation();
        testSkyLightOpenSkyUniformSkip();
        testSkyLightRoofPenumbraHoleAndPlug();
        testSkyLightLeavesSlabAndCrossChunk();
        testSkyLightExternalHeightmapAndLazyInference();
        testSkyLightStoreIdentityHeightmapIsolation();
        testSkyLightDeferredUniformFillMaterialization();
        testTorchRelightIsExactAndBounded();
        testCollideAxisCubeAndBroadphase();
        testFastTickQueueOrderDedupAndStress();
        testCompactSineLutParity();
        testSectionTickFilter();
        testPropertyPairCacheAndConcurrency();
        testEntitySectionMapAndConcurrency();
        testEntitySectionMapBoundsAndReentrantVisitor();

        System.out.println("[VesselLightSimTest] passed=" + passed + " failed=" + failed);
        if (failed > 0) {
            System.exit(1);
        }
    }

    // -------------------------------------------------------------------------
    // Block light & adapter tests
    // -------------------------------------------------------------------------

    private static void testNibbleAndQueuePacking() {
        byte[] arr = new byte[VesselLightEngine.NIBBLE_ARRAY_BYTES];
        int mismatches = 0;
        for (int y = 0; y < 16; y++) {
            for (int z = 0; z < 16; z++) {
                for (int x = 0; x < 16; x++) {
                    int idx = (y << 8) | (z << 4) | x;
                    if (VesselLightEngine.nibbleIndex(x, y, z) != idx) {
                        mismatches++;
                    }
                    int val = (x * 3 + y * 5 + z * 7) & 0xF;
                    VesselLightEngine.setNibble(arr, x, y, z, val);
                }
            }
        }
        checkEq(0, mismatches, "nibbleIndex matches vanilla (y<<8)|(z<<4)|x");
        for (int y = 0; y < 16; y++) {
            for (int z = 0; z < 16; z++) {
                for (int x = 0; x < 16; x++) {
                    int idx = (y << 8) | (z << 4) | x;
                    int expected = (x * 3 + y * 5 + z * 7) & 0xF;
                    int raw = arr[idx >>> 1] & 0xFF;
                    int vanilla = (idx & 1) == 0 ? (raw & 0x0F) : (raw >>> 4);
                    if (VesselLightEngine.getNibble(arr, x, y, z) != expected || vanilla != expected) {
                        mismatches++;
                    }
                }
            }
        }
        checkEq(0, mismatches, "nibble 4096 round-trip matches vanilla packing");

        VesselLightEngine.fillNibble(arr, 11);
        checkEq(11, VesselLightEngine.uniformValue(arr), "uniformValue detects all-11");
        VesselLightEngine.setNibble(arr, 2049, 4);
        checkEq(-1, VesselLightEngine.uniformValue(arr), "uniformValue detects mixed");

        int localIdx = VesselLightEngine.packLocalIndex(47, 415, 33);
        long packed = VesselLightEngine.packQueueEntry(localIdx, 14, 13, 0x2B);
        checkEq(localIdx, VesselLightEngine.unpackLocalIndex(packed), "queue unpackLocalIndex");
        checkEq(14, VesselLightEngine.unpackOldLevel(packed), "queue unpackOldLevel");
        checkEq(13, VesselLightEngine.unpackPropagatedLevel(packed), "queue unpackPropagatedLevel");
        checkEq(0x2B, VesselLightEngine.unpackDirectionMask(packed), "queue unpackDirectionMask");
        checkEq(VesselLightEngine.DIR_UP, VesselLightEngine.oppositeDirection(VesselLightEngine.DIR_DOWN), "opp down");
        checkEq(VesselLightEngine.DIR_WEST, VesselLightEngine.oppositeDirection(VesselLightEngine.DIR_EAST), "opp east");
    }

    private static void testVersionBoundsAndLifecycle() {
        VesselLightEngine e17 = VesselLightEngine.forVersion(VesselLightEngine.MC_1_7_10);
        checkEq(0, e17.minWorldSectionY(), "1.7.10 minWorldSectionY");
        checkEq(15, e17.maxWorldSectionY(), "1.7.10 maxWorldSectionY");
        checkEq(-1, e17.minLightSectionY(), "1.7.10 minLightSectionY");
        checkEq(16, e17.maxLightSectionY(), "1.7.10 maxLightSectionY");
        checkEq(18, e17.totalLightSections(), "1.7.10 totalLightSections");

        VesselLightEngine e21 = VesselLightEngine.forVersion(VesselLightEngine.MC_1_21_1);
        checkEq(-4, e21.minWorldSectionY(), "1.21.1 minWorldSectionY");
        checkEq(19, e21.maxWorldSectionY(), "1.21.1 maxWorldSectionY");
        checkEq(-5, e21.minLightSectionY(), "1.21.1 minLightSectionY");
        checkEq(20, e21.maxLightSectionY(), "1.21.1 maxLightSectionY");
        checkEq(26, e21.totalLightSections(), "1.21.1 totalLightSections");

        VesselLightEngine e26 = VesselLightEngine.forVersion(VesselLightEngine.MC_26_1_2);
        checkEq(-4, e26.minWorldSectionY(), "26.1.2 minWorldSectionY");
        checkEq(19, e26.maxWorldSectionY(), "26.1.2 maxWorldSectionY");

        TestLightStore store = new TestLightStore(-1, 16);
        store.loadChunk(0, 0);
        e17.initSkyLightColumn(store, 0, 0);
        checkEq(1, e17.cachedHeightmapCount(), "heightmap cached after initSkyLightColumn");
        e17.onChunkUnload(0, 0);
        checkEq(0, e17.cachedHeightmapCount(), "heightmap evicted on onChunkUnload");

        e17.initSkyLightColumn(store, 0, 0);
        e17.onWorldUnload();
        checkEq(0, e17.cachedHeightmapCount(), "heightmaps cleared on onWorldUnload");
        check(
            e17.cachedQueueCapacity() <= VesselLightEngine.MAX_RETAINED_QUEUE_CAPACITY * 2,
            "queues bounded after onWorldUnload");

        e17.onShutdown();
        checkEq(0, e17.cachedQueueCapacity(), "queues released to 0 on onShutdown");
        checkEq(0, e17.cachedHeightmapCount(), "heightmaps released on onShutdown");

        // Reusable after onShutdown.
        store.setBlock(8, 8, 8, 14, 0, 0);
        e17.updateBlockLight(store, 8, 8, 8);
        checkEq(14, store.getBlockLight(8, 8, 8), "engine reusable after onShutdown");
        checkEq(13, store.getBlockLight(9, 8, 8), "engine propagates after onShutdown");
    }

    private static void testBlockLightSingleTorchAndBreak() {
        VesselLightEngine engine = new VesselLightEngine(0, 0);
        TestLightStore store = new TestLightStore(0, 0);
        store.loadChunk(0, 0);

        store.setBlock(8, 8, 8, 14, 0, 0);
        engine.updateBlockLight(store, 8, 8, 8);

        int bad = 0;
        for (int y = 0; y < 16; y++) {
            for (int z = 0; z < 16; z++) {
                for (int x = 0; x < 16; x++) {
                    int dist = Math.abs(x - 8) + Math.abs(y - 8) + Math.abs(z - 8);
                    int expected = Math.max(0, 14 - dist);
                    int actual = store.getBlockLight(x, y, z);
                    if (actual != expected) {
                        bad++;
                    }
                }
            }
        }
        checkEq(0, bad, "single torch (8,8,8)=14 matches exact Manhattan field across all 4096 voxels");

        // Break torch -> all 4096 voxels return to 0.
        store.setBlock(8, 8, 8, 0, 0, 0);
        engine.updateBlockLight(store, 8, 8, 8);
        int nonZero = 0;
        for (int y = 0; y < 16; y++) {
            for (int z = 0; z < 16; z++) {
                for (int x = 0; x < 16; x++) {
                    if (store.getBlockLight(x, y, z) != 0) {
                        nonZero++;
                    }
                }
            }
        }
        checkEq(0, nonZero, "breaking torch returns all 4096 voxels to 0");

        LightStats stats = engine.stats();
        checkEq(2L, stats.blockUpdates(), "2 block updates counted");
        checkEq(0L, stats.skyUpdates(), "0 sky updates counted");
        check(stats.nodesVisited() > 0L, "nodesVisited > 0");
        checkEq(2L, stats.sectionsTouched(), "2 sectionsTouched (place + break)");
    }

    private static void testBlockLightOverlappingTorchesAndDimEmitter() {
        VesselLightEngine engine = new VesselLightEngine(0, 0);
        TestLightStore store = new TestLightStore(0, 0);
        store.loadChunk(0, 0);

        store.setBlock(6, 8, 8, 14, 0, 0);
        engine.updateBlockLight(store, 6, 8, 8);
        store.setBlock(10, 8, 8, 14, 0, 0);
        engine.updateBlockLight(store, 10, 8, 8);

        // Verify combined field first.
        int badCombined = 0;
        for (int y = 0; y < 16; y++) {
            for (int z = 0; z < 16; z++) {
                for (int x = 0; x < 16; x++) {
                    int d1 = Math.abs(x - 6) + Math.abs(y - 8) + Math.abs(z - 8);
                    int d2 = Math.abs(x - 10) + Math.abs(y - 8) + Math.abs(z - 8);
                    int expected = Math.max(0, Math.max(14 - d1, 14 - d2));
                    if (store.getBlockLight(x, y, z) != expected) {
                        badCombined++;
                    }
                }
            }
        }
        checkEq(0, badCombined, "two overlapping torches combine cleanly across all 4096 voxels");

        // Break first torch -> second's exact light field restored with 0 dark spots.
        store.setBlock(6, 8, 8, 0, 0, 0);
        engine.updateBlockLight(store, 6, 8, 8);
        int badAfter = 0;
        for (int y = 0; y < 16; y++) {
            for (int z = 0; z < 16; z++) {
                for (int x = 0; x < 16; x++) {
                    int d2 = Math.abs(x - 10) + Math.abs(y - 8) + Math.abs(z - 8);
                    int expected = Math.max(0, 14 - d2);
                    if (store.getBlockLight(x, y, z) != expected) {
                        badAfter++;
                    }
                }
            }
        }
        checkEq(0, badAfter, "breaking first overlapping torch leaves 0 dark spots across all 4096 voxels");

        // Test dim emitter (emission=5) submerged in bright torch's field (14 - 4 = 10 at (10,8,8)).
        store.setBlock(10, 8, 8, 5, 0, 0);
        engine.updateBlockLight(store, 10, 8, 8);
        store.setBlock(6, 8, 8, 14, 0, 0);
        engine.updateBlockLight(store, 6, 8, 8);
        checkEq(10, store.getBlockLight(10, 8, 8), "bright torch overrides dim emitter to 10");
        store.setBlock(6, 8, 8, 0, 0, 0);
        engine.updateBlockLight(store, 6, 8, 8);
        int badDim = 0;
        for (int y = 0; y < 16; y++) {
            for (int z = 0; z < 16; z++) {
                for (int x = 0; x < 16; x++) {
                    int d = Math.abs(x - 10) + Math.abs(y - 8) + Math.abs(z - 8);
                    int expected = Math.max(0, 5 - d);
                    if (store.getBlockLight(x, y, z) != expected) {
                        badDim++;
                    }
                }
            }
        }
        checkEq(0, badDim, "submerged dim emitter restores cleanly after breaking brighter torch");

        // Edge case: two torches where only level-1 boundary overlaps.
        TestLightStore s2 = new TestLightStore(0, 0);
        s2.loadChunk(0, 0);
        s2.setBlock(0, 0, 0, 5, 0, 0);
        engine.updateBlockLight(s2, 0, 0, 0);
        s2.setBlock(8, 0, 0, 5, 0, 0);
        engine.updateBlockLight(s2, 8, 0, 0);
        checkEq(1, s2.getBlockLight(4, 0, 0), "shared level-1 overlap before break");
        s2.setBlock(0, 0, 0, 0, 0, 0);
        engine.updateBlockLight(s2, 0, 0, 0);
        checkEq(1, s2.getBlockLight(4, 0, 0), "shared level-1 overlap survives after breaking first torch");
        checkEq(0, s2.getBlockLight(3, 0, 0), "beyond second torch returns to 0");
    }

    private static void testBlockLightOpaqueToDimEmitter() {
        VesselLightEngine engine = new VesselLightEngine(0, 0);
        TestLightStore store = new TestLightStore(0, 0);
        store.loadChunk(0, 0);

        // Place stone next to a level-15 source, then replace stone with a dim emitter (5, 0, 0).
        store.setBlock(9, 8, 8, 0, 15, 0);
        store.setBlock(8, 8, 8, 15, 15, 0);
        engine.updateBlockLight(store, 8, 8, 8);
        checkEq(0, store.getBlockLight(9, 8, 8), "stone next to level-15 source starts dark");

        store.setBlock(9, 8, 8, 5, 0, 0);
        engine.updateBlockLight(store, 9, 8, 8);
        checkEq(14, store.getBlockLight(9, 8, 8), "dim emitter replacing stone receives 14 from level-15 neighbor");
        checkEq(13, store.getBlockLight(10, 8, 8), "air behind dim emitter receives 13");
        int badField = 0;
        for (int y = 0; y < 16; y++) {
            for (int z = 0; z < 16; z++) {
                for (int x = 0; x < 16; x++) {
                    int dist = Math.abs(x - 8) + Math.abs(y - 8) + Math.abs(z - 8);
                    int expected = Math.max(0, 15 - dist);
                    if (store.getBlockLight(x, y, z) != expected) {
                        badField++;
                    }
                }
            }
        }
        checkEq(0, badField, "opaque-to-dim-emitter field matches full level-15 source across all 4096 voxels");

        // Removing the level-15 source restores the dim emitter's own level-5 field.
        store.setBlock(8, 8, 8, 0, 0, 0);
        engine.updateBlockLight(store, 8, 8, 8);
        checkEq(5, store.getBlockLight(9, 8, 8), "dim emitter retains 5 after removing brighter neighbor");
        checkEq(4, store.getBlockLight(8, 8, 8), "dim emitter lights former source voxel to 4");
        checkEq(4, store.getBlockLight(10, 8, 8), "dim emitter lights opposite voxel to 4");
        checkEq(0, store.getBlockLight(14, 8, 8), "dim emitter reaches 0 at distance 5");

        // Partial-opacity emitter where attenuated neighbor light (15 - 5 = 10) exceeds emission (9).
        TestLightStore sPartial = new TestLightStore(0, 0);
        sPartial.loadChunk(0, 0);
        sPartial.setBlock(9, 8, 8, 0, 15, 0);
        sPartial.setBlock(8, 8, 8, 15, 15, 0);
        engine.updateBlockLight(sPartial, 8, 8, 8);
        sPartial.setBlock(9, 8, 8, 9, 5, 0);
        engine.updateBlockLight(sPartial, 9, 8, 8);
        checkEq(10, sPartial.getBlockLight(9, 8, 8), "partial-opacity dim emitter receives attenuated 10 > emission 9");

        // Partial-opacity emitter whose emission (10) matches max possible incoming (15 - 5 = 10).
        sPartial.setBlock(9, 8, 8, 0, 15, 0);
        engine.updateBlockLight(sPartial, 9, 8, 8);
        sPartial.setBlock(9, 8, 8, 10, 5, 0);
        engine.updateBlockLight(sPartial, 9, 8, 8);
        checkEq(10, sPartial.getBlockLight(9, 8, 8), "partial-opacity emitter at threshold stays 10");

        // Opaque dim emitter (opacity 15, e.g. magma) inside a full stone wall uses only its own emission.
        TestLightStore sWall = new TestLightStore(0, 0);
        sWall.loadChunk(0, 0);
        for (int y = 0; y < 16; y++) {
            for (int z = 0; z < 16; z++) {
                sWall.setBlock(9, y, z, 0, 15, 0);
            }
        }
        sWall.setBlock(8, 8, 8, 15, 15, 0);
        engine.updateBlockLight(sWall, 8, 8, 8);
        sWall.setBlock(9, 8, 8, 3, 15, 0);
        engine.updateBlockLight(sWall, 9, 8, 8);
        checkEq(3, sWall.getBlockLight(9, 8, 8), "opaque dim emitter stays at its own emission 3");
        checkEq(2, sWall.getBlockLight(10, 8, 8), "opaque dim emitter propagates 2 through stone wall");

        // Translucent block with oldLevel == newEmission (5) replaced by transparent dim emitter (5, 0, 0).
        TestLightStore sEq = new TestLightStore(0, 0);
        sEq.loadChunk(0, 0);
        sEq.setBlock(9, 8, 8, 0, 10, 0);
        sEq.setBlock(8, 8, 8, 15, 15, 0);
        engine.updateBlockLight(sEq, 8, 8, 8);
        sEq.setBlock(9, 8, 8, 5, 0, 0);
        engine.updateBlockLight(sEq, 9, 8, 8);
        checkEq(14, sEq.getBlockLight(9, 8, 8), "oldLevel==newEmission dim emitter still receives 14 from neighbor");

        // Dim emitter replacing stone in complete darkness still lights to 5.
        TestLightStore sDark = new TestLightStore(0, 0);
        sDark.loadChunk(0, 0);
        sDark.setBlock(9, 8, 8, 0, 15, 0);
        sDark.setBlock(9, 8, 8, 5, 0, 0);
        engine.updateBlockLight(sDark, 9, 8, 8);
        checkEq(5, sDark.getBlockLight(9, 8, 8), "dim emitter in dark chunk reaches 5");
        checkEq(4, sDark.getBlockLight(10, 8, 8), "dim emitter in dark chunk lights neighbor to 4");
    }
    private static void testBlockLightGlowstoneAndDowngrade() {
        VesselLightEngine engine = new VesselLightEngine(0, 0);
        TestLightStore store = new TestLightStore(0, 0);
        store.loadChunk(0, 0);

        // Glowstone is solid opaque (opacity=15, emission=15, full-cube occ=NONE).
        store.setBlock(8, 8, 8, 15, 15, 0);
        engine.updateBlockLight(store, 8, 8, 8);
        checkEq(15, store.getBlockLight(8, 8, 8), "glowstone self level 15");
        checkEq(14, store.getBlockLight(9, 8, 8), "glowstone neighbor level 14");

        // Downgrade glowstone (15) to redstone torch (7).
        store.setBlock(8, 8, 8, 7, 0, 0);
        engine.updateBlockLight(store, 8, 8, 8);
        checkEq(7, store.getBlockLight(8, 8, 8), "downgraded self level 7");
        checkEq(6, store.getBlockLight(9, 8, 8), "downgraded neighbor level 6");
        checkEq(0, store.getBlockLight(15, 8, 8), "far voxel cleared after downgrade");
    }

    private static void testBlockLightOpaqueWallAndOpacity() {
        VesselLightEngine engine = new VesselLightEngine(0, 0);
        TestLightStore store = new TestLightStore(0, 0);
        store.loadChunk(0, 0);

        // Build full solid stone wall at x = 8 (blocks entire section in half).
        for (int y = 0; y < 16; y++) {
            for (int z = 0; z < 16; z++) {
                store.setBlock(8, y, z, 0, 15, 0);
            }
        }
        store.setBlock(6, 8, 8, 14, 0, 0);
        engine.updateBlockLight(store, 6, 8, 8);

        checkEq(13, store.getBlockLight(7, 8, 8), "air in front of wall gets 13");
        checkEq(0, store.getBlockLight(8, 8, 8), "stone wall interior is 0");
        checkEq(0, store.getBlockLight(9, 8, 8), "behind opaque wall is 0");
        checkEq(0, store.getBlockLight(12, 4, 12), "far behind wall is 0");

        // Punch 1x1 hole at (8, 8, 8).
        store.setBlock(8, 8, 8, 0, 0, 0);
        engine.updateBlockLight(store, 8, 8, 8);
        checkEq(12, store.getBlockLight(8, 8, 8), "hole receives 12");
        checkEq(11, store.getBlockLight(9, 8, 8), "behind hole receives 11");
        checkEq(10, store.getBlockLight(10, 8, 8), "two blocks behind hole receives 10");

        // Replace hole with water/tinted block (opacity = 4) -> 13 - 4 = 9 in hole, 8 behind.
        store.setBlock(8, 8, 8, 0, 4, 0);
        engine.updateBlockLight(store, 8, 8, 8);
        checkEq(9, store.getBlockLight(8, 8, 8), "opacity=4 attenuates 13 -> 9");
        checkEq(8, store.getBlockLight(9, 8, 8), "behind opacity=4 receives 8");

        // Plug hole back with stone -> behind wall returns to 0.
        store.setBlock(8, 8, 8, 0, 15, 0);
        engine.updateBlockLight(store, 8, 8, 8);
        checkEq(0, store.getBlockLight(8, 8, 8), "plugged hole is 0");
        checkEq(0, store.getBlockLight(9, 8, 8), "behind plugged hole returns to 0");
        checkEq(13, store.getBlockLight(7, 8, 8), "front of plugged hole stays 13");
    }

    private static void testBlockLightDirectionalSlabOcclusion() {
        VesselLightEngine engine = new VesselLightEngine(0, 0);
        TestLightStore store = new TestLightStore(0, 0);
        store.loadChunk(0, 0);

        // Build solid horizontal floor at y = 8, with a bottom slab at (8, 8, 8).
        for (int z = 0; z < 16; z++) {
            for (int x = 0; x < 16; x++) {
                store.setBlock(x, 8, z, 0, 15, 0);
            }
        }
        // Bottom slab: solid DOWN face, open UP face, opacity 1.
        store.setBlock(8, 8, 8, 0, 1, VesselLightEngine.OCCLUDE_DOWN);

        // Torch above at (8, 10, 8) = 14: enters slab from above (13 at y=9, 12 inside slab), blocked exiting DOWN.
        store.setBlock(8, 10, 8, 14, 0, 0);
        engine.updateBlockLight(store, 8, 10, 8);
        checkEq(13, store.getBlockLight(8, 9, 8), "above bottom slab is 13");
        checkEq(12, store.getBlockLight(8, 8, 8), "light enters bottom slab from above (12)");
        checkEq(0, store.getBlockLight(8, 7, 8), "bottom slab blocks light exiting downward");

        // Break top torch, place torch below at (8, 6, 8) = 14: blocked entering bottom slab from below.
        store.setBlock(8, 10, 8, 0, 0, 0);
        engine.updateBlockLight(store, 8, 10, 8);
        checkEq(0, store.getBlockLight(8, 8, 8), "slab cleared after breaking upper torch");

        store.setBlock(8, 6, 8, 14, 0, 0);
        engine.updateBlockLight(store, 8, 6, 8);
        checkEq(13, store.getBlockLight(8, 7, 8), "below bottom slab is 13");
        checkEq(0, store.getBlockLight(8, 8, 8), "bottom slab blocks light entering from below");
        checkEq(0, store.getBlockLight(8, 9, 8), "above bottom slab stays 0");

        // Flip to top slab (OCCLUDE_UP): now light enters from below (12), blocked exiting upward.
        store.setBlock(8, 8, 8, 0, 1, VesselLightEngine.OCCLUDE_UP);
        engine.updateBlockLight(store, 8, 8, 8);
        checkEq(12, store.getBlockLight(8, 8, 8), "top slab admits light from below (12)");
        checkEq(0, store.getBlockLight(8, 9, 8), "top slab blocks light exiting upward");

        // Remove slab -> light floods upward.
        store.setBlock(8, 8, 8, 0, 0, 0);
        engine.updateBlockLight(store, 8, 8, 8);
        checkEq(11, store.getBlockLight(8, 9, 8), "removing slab opens upward path (11)");

        // Re-place bottom slab in lit air -> clears slab and everything above it.
        store.setBlock(8, 8, 8, 0, 1, VesselLightEngine.OCCLUDE_DOWN);
        engine.updateBlockLight(store, 8, 8, 8);
        checkEq(0, store.getBlockLight(8, 8, 8), "re-placing bottom slab clears slab");
        checkEq(0, store.getBlockLight(8, 9, 8), "re-placing bottom slab clears above");
        checkEq(13, store.getBlockLight(8, 7, 8), "below stays 13");
    }

    private static void testBlockLightCrossSectionAndCrossChunk() {
        VesselLightEngine engine = VesselLightEngine.forVersion(VesselLightEngine.MC_1_21_1);
        TestLightStore store = new TestLightStore(-5, 20);
        store.loadChunk(0, 0);
        store.loadChunk(1, 0);
        store.loadChunk(-1, 0);

        // Place torch at east edge (15, 8, 8) -> crosses into neighbor chunk (1, 0) at x = 16 (local 0).
        store.setBlock(15, 8, 8, 14, 0, 0);
        engine.updateBlockLight(store, 15, 8, 8);
        checkEq(14, store.getBlockLight(15, 8, 8), "torch at chunk edge (15,8,8)");
        checkEq(13, store.getBlockLight(16, 8, 8), "neighbor chunk local (0,8,8) gets 13");
        checkEq(1, store.getBlockLight(28, 8, 8), "neighbor chunk local (12,8,8) gets 1");
        checkEq(0, store.getBlockLight(29, 8, 8), "neighbor chunk local (13,8,8) gets 0");
        checkEq(6, store.getBlockLight(15, 16, 8), "crosses vertical section boundary y=16");
        checkEq(5, store.getBlockLight(15, -1, 8), "crosses negative section boundary y=-1");

        // Break torch -> clears both chunks and negative/positive vertical sections.
        store.setBlock(15, 8, 8, 0, 0, 0);
        engine.updateBlockLight(store, 15, 8, 8);
        checkEq(0, store.getBlockLight(16, 8, 8), "neighbor chunk cleared after break");
        checkEq(0, store.getBlockLight(15, 16, 8), "upper section cleared after break");
        checkEq(0, store.getBlockLight(15, -1, 8), "negative section cleared after break");

        // Cross negative X chunk boundary (0 -> -1).
        store.setBlock(0, -16, 4, 10, 0, 0);
        engine.updateBlockLight(store, 0, -16, 4);
        checkEq(9, store.getBlockLight(-1, -16, 4), "crosses into chunk (-1,0) at negative Y");
        checkEq(9, store.getBlockLight(0, -17, 4), "crosses into section sy=-2");
    }

    private static void testDataLayerAdapterBinding() {
        ClassLoader cl = VesselLightSimTest.class.getClassLoader();
        HostDiagRing diag = new HostDiagRing();

        String fake17Name = FakeNibbleArray.class.getName().replace('.', '/');
        SymbolTable sym17 = buildSyntheticSymbolTable(
            SymbolTable.MC_1_7_10,
            new String[][]{
                {"C\t" + DataLayerAdapter.CLS_NIBBLE_ARRAY, fake17Name, ""},
                {"F\t" + DataLayerAdapter.CLS_NIBBLE_ARRAY + "\tdata", "data", "[B"},
            });
        DataLayerAdapter ad17 = DataLayerAdapter.bind(sym17, cl, diag);
        check(ad17.isBound(), "1.7.10 DataLayerAdapter bound");
        check(!ad17.isModern(), "1.7.10 adapter reports non-modern");
        FakeNibbleArray nib = new FakeNibbleArray();
        check(ad17.peekData(nib) == nib.data, "1.7.10 peekData returns backing array");
        check(ad17.set(nib, 3, 7, 11, 13), "1.7.10 set succeeds");
        checkEq(13, ad17.get(nib, 3, 7, 11), "1.7.10 get reads back 13");
        checkEq(0L, ad17.errorCount(), "1.7.10 adapter 0 errors");

        String fake21Name = FakeDataLayer.class.getName().replace('.', '/');
        SymbolTable sym21 = buildSyntheticSymbolTable(
            SymbolTable.MC_1_21_1,
            new String[][]{
                {"C\t" + DataLayerAdapter.CLS_DATA_LAYER, fake21Name, ""},
                {"F\t" + DataLayerAdapter.CLS_DATA_LAYER + "\tdata", "data", "[B"},
                {"F\t" + DataLayerAdapter.CLS_DATA_LAYER + "\tdefaultValue", "defaultValue", "I"},
                {"M\t" + DataLayerAdapter.CLS_DATA_LAYER + "\tgetData\t()[B", "getData", "()[B"},
                {"M\t" + DataLayerAdapter.CLS_DATA_LAYER + "\tisEmpty\t()Z", "isEmpty", "()Z"},
                {"M\t" + DataLayerAdapter.CLS_DATA_LAYER + "\tisDefinitelyHomogenous\t()Z", "isDefinitelyHomogenous", "()Z"},
                {"M\t" + DataLayerAdapter.CLS_DATA_LAYER + "\tfill\t(I)V", "fill", "(I)V"},
                {"M\t" + DataLayerAdapter.CLS_DATA_LAYER + "\tget\t(III)I", "get", "(III)I"},
                {"M\t" + DataLayerAdapter.CLS_DATA_LAYER + "\tset\t(IIII)V", "set", "(IIII)V"},
            });
        DataLayerAdapter ad21 = DataLayerAdapter.bind(sym21, cl, diag);
        check(ad21.isBound(), "1.21.1 DataLayerAdapter bound");
        check(ad21.isModern(), "1.21.1 adapter reports modern");
        FakeDataLayer dl = new FakeDataLayer(15);
        check(ad21.peekData(dl) == null, "1.21.1 peekData does not materialize homogenous layer");
        checkEq(15, ad21.getUniformLevel(dl), "1.21.1 getUniformLevel reads 15");
        checkEq(15, ad21.get(dl, 2, 3, 4), "1.21.1 get returns 15 without materializing");
        check(dl.data == null, "1.21.1 FakeDataLayer remains homogenous after get");
        check(ad21.set(dl, 2, 3, 4, 9), "1.21.1 set materializes and writes 9");
        check(dl.data != null, "1.21.1 FakeDataLayer materialized on write");
        checkEq(9, dl.get(2, 3, 4), "1.21.1 written nibble is 9");
        checkEq(15, dl.get(0, 0, 0), "1.21.1 untouched nibble stayed 15");
        check(ad21.fillUniform(dl, 0), "1.21.1 fillUniform resets to homogenous 0");
        check(dl.data == null && dl.isEmpty(), "1.21.1 fillUniform dropped backing array");
        checkEq(0, ad21.getUniformLevel(dl), "1.21.1 getUniformLevel is 0");
        checkEq(0L, ad21.errorCount(), "1.21.1 adapter 0 errors");

        // Identity table on 26.1.2 without Minecraft classes gracefully stays unbound.
        SymbolTable sym26 = SymbolTable.identity(SymbolTable.MC_26_1_2);
        DataLayerAdapter ad26 = DataLayerAdapter.bind(sym26, cl, diag);
        check(!ad26.isBound(), "26.1.2 unbound when DataLayer class is absent");
    }

    // -------------------------------------------------------------------------
    // Sky light tests
    // -------------------------------------------------------------------------

    private static void testSkyLightOpenSkyUniformSkip() {
        VesselLightEngine engine = new VesselLightEngine(0, 3);
        TestLightStore store = new TestLightStore(-1, 4);
        store.loadChunk(0, 0);

        engine.initSkyLightColumn(store, 0, 0);

        int bad = 0;
        for (int y = -16; y < 80; y++) {
            for (int z = 0; z < 16; z++) {
                for (int x = 0; x < 16; x++) {
                    if (store.getSkyLight(x, y, z) != 15) {
                        bad++;
                    }
                }
            }
        }
        checkEq(0, bad, "open sky is 15 everywhere across world and border sections");
        checkEq(0, store.skyAllocations, "open sky allocates 0 dense 2048-byte arrays");
        LightStats stats = engine.stats();
        checkEq(0L, stats.nodesVisited(), "open sky runs 0 BFS nodes");
        checkEq(6L, stats.skippedUniformSections(), "all 6 light sections counted as uniform-skipped");
    }

    private static void testSkyLightRoofPenumbraHoleAndPlug() {
        VesselLightEngine engine = new VesselLightEngine(0, 1);
        TestLightStore store = new TestLightStore(-1, 2);
        store.loadChunk(0, 0);

        // Open sky slit at x = 0; solid stone roof at y = 12 for x = 1..15, z = 0..15; floor at y = 0.
        for (int z = 0; z < 16; z++) {
            for (int x = 0; x < 16; x++) {
                store.setBlock(x, 0, z, 0, 15, 0);
                if (x >= 1) {
                    store.setBlock(x, 12, z, 0, 15, 0);
                }
            }
        }

        engine.initSkyLightColumn(store, 0, 0);

        checkEq(0, engine.getHeightmapValue(store, 0, 0, 0, 8), "heightmap at open slit is floor y=0");
        checkEq(12, engine.getHeightmapValue(store, 0, 0, 8, 8), "heightmap under roof is y=12");

        // Snapshot exact baseline sky field.
        int[][][] baseline = new int[16][32][16];
        int badPenumbra = 0;
        for (int y = 0; y < 32; y++) {
            for (int z = 0; z < 16; z++) {
                for (int x = 0; x < 16; x++) {
                    int got = store.getSkyLight(x, y, z);
                    baseline[x][y][z] = got;
                    int expected;
                    if (y == 0 || (y == 12 && x >= 1)) {
                        expected = 0;
                    } else if (y >= 13 || x == 0) {
                        expected = 15;
                    } else {
                        expected = Math.max(0, 15 - x);
                    }
                    if (got != expected) {
                        badPenumbra++;
                    }
                }
            }
        }
        checkEq(0, badPenumbra, "solid roof casts exact penumbra 14,13,...,1,0 across all y=1..11");

        // Punch 1x1 skylight hole at (10, 12, 8).
        store.setBlock(10, 12, 8, 0, 0, 0);
        engine.updateSkyLight(store, 10, 12, 8);
        checkEq(0, engine.getHeightmapValue(store, 0, 0, 10, 8), "heightmap drops to 0 at skylight hole");

        int badHole = 0;
        for (int y = 1; y <= 11; y++) {
            if (store.getSkyLight(10, y, 8) != 15) {
                badHole++;
            }
        }
        checkEq(0, badHole, "1x1 skylight hole floods 15 straight down with 0 attenuation");
        checkEq(15, store.getSkyLight(10, 12, 8), "hole block itself is 15");
        checkEq(14, store.getSkyLight(11, 5, 8), "shaft spreads 14 horizontally");
        checkEq(13, store.getSkyLight(12, 5, 8), "shaft spreads 13 horizontally");
        checkEq(15, store.getSkyLight(0, 5, 8), "neighboring open sky slit unaffected");

        // Place glass (opacity=0) inside the shaft at (10, 7, 8) -> shaft stays 15 straight down.
        store.setBlock(10, 7, 8, 0, 0, 0);
        engine.updateSkyLight(store, 10, 7, 8);
        checkEq(15, store.getSkyLight(10, 1, 8), "transparent glass passes 15 straight down");

        // Plug the 1x1 skylight hole back with stone -> exact baseline restored!
        store.setBlock(10, 12, 8, 0, 15, 0);
        engine.updateSkyLight(store, 10, 12, 8);
        checkEq(12, engine.getHeightmapValue(store, 0, 0, 10, 8), "heightmap returns to 12 when plugged");

        int badRestored = 0;
        for (int y = 0; y < 32; y++) {
            for (int z = 0; z < 16; z++) {
                for (int x = 0; x < 16; x++) {
                    if (store.getSkyLight(x, y, z) != baseline[x][y][z]) {
                        badRestored++;
                    }
                }
            }
        }
        checkEq(0, badRestored, "plugging 1x1 skylight hole restores exact pre-hole sky light field");
        checkEq(15, store.getSkyLight(0, 5, 8), "open sky slit remains 15 after plugging hole");
    }

    private static void testSkyLightLeavesSlabAndCrossChunk() {
        VesselLightEngine engine = new VesselLightEngine(0, 0);
        TestLightStore store = new TestLightStore(-1, 1);
        store.loadChunk(0, 0);

        // Full stone roof at y = 12.
        for (int z = 0; z < 16; z++) {
            for (int x = 0; x < 16; x++) {
                store.setBlock(x, 12, z, 0, 15, 0);
            }
        }
        engine.initSkyLightColumn(store, 0, 0);
        checkEq(0, store.getSkyLight(8, 11, 8), "dark under full closed roof");
        checkEq(0, store.getSkyLight(8, -1, 8), "bottom border section dark under closed roof");

        // Replace (8, 12, 8) with leaves (opacity=1): sky drops 15 -> 14 -> 13 -> ...
        store.setBlock(8, 12, 8, 0, 1, 0);
        engine.updateSkyLight(store, 8, 12, 8);
        checkEq(14, store.getSkyLight(8, 12, 8), "leaves attenuate 15 -> 14");
        checkEq(13, store.getSkyLight(8, 11, 8), "below leaves attenuates 14 -> 13");
        checkEq(12, store.getSkyLight(8, 10, 8), "two below leaves is 12");

        // Replace leaves with bottom slab (opacity=1, OCCLUDE_DOWN): 14 inside slab, 0 below.
        store.setBlock(8, 12, 8, 0, 1, VesselLightEngine.OCCLUDE_DOWN);
        engine.updateSkyLight(store, 8, 12, 8);
        checkEq(14, store.getSkyLight(8, 12, 8), "bottom slab holds 14 under sky");
        checkEq(0, store.getSkyLight(8, 11, 8), "bottom slab blocks sky below");

        // Replace bottom slab with top slab (opacity=1, OCCLUDE_UP): 0 inside and below.
        store.setBlock(8, 12, 8, 0, 1, VesselLightEngine.OCCLUDE_UP);
        engine.updateSkyLight(store, 8, 12, 8);
        checkEq(0, store.getSkyLight(8, 12, 8), "top slab blocks sky entering from above");

        // Cross-chunk sky light exchange: order 1 (roof chunk first, then open-sky neighbor).
        TestLightStore sA = new TestLightStore(-1, 1);
        sA.loadChunk(0, 0);
        sA.loadChunk(1, 0);
        for (int z = 0; z < 16; z++) {
            for (int x = 0; x < 16; x++) {
                sA.setBlock(x, 12, z, 0, 15, 0);
            }
        }
        engine.onWorldUnload();
        engine.initSkyLightColumn(sA, 0, 0);
        engine.initSkyLightColumn(sA, 1, 0);
        checkEq(14, sA.getSkyLight(15, 10, 8), "order A: neighbor open sky spills 14 into shaded chunk");
        checkEq(13, sA.getSkyLight(14, 10, 8), "order A: neighbor open sky spills 13 into shaded chunk");

        // Order 2 (open-sky neighbor first, then roof chunk).
        TestLightStore sB = new TestLightStore(-1, 1);
        sB.loadChunk(0, 0);
        sB.loadChunk(1, 0);
        for (int z = 0; z < 16; z++) {
            for (int x = 0; x < 16; x++) {
                sB.setBlock(x, 12, z, 0, 15, 0);
            }
        }
        engine.onWorldUnload();
        engine.initSkyLightColumn(sB, 1, 0);
        engine.initSkyLightColumn(sB, 0, 0);
        int orderDiff = 0;
        for (int y = 0; y < 16; y++) {
            for (int z = 0; z < 16; z++) {
                for (int x = 0; x < 32; x++) {
                    if (sA.getSkyLight(x, y, z) != sB.getSkyLight(x, y, z)) {
                        orderDiff++;
                    }
                }
            }
        }
        checkEq(0, orderDiff, "initSkyLightColumn is order-independent across chunk borders");
    }

    private static void testSkyLightExternalHeightmapAndLazyInference() {
        VesselLightEngine engine = new VesselLightEngine(0, 0);
        TestLightStore store = new TestLightStore(-1, 1, true);
        store.loadChunk(0, 0);
        engine.initSkyLightColumn(store, 0, 0);
        checkEq(0, engine.cachedHeightmapCount(), "external heightmap bypasses internal cache");
        checkEq(-1, store.getHeightmap(0, 0)[0], "external heightmap populated with open sentinel -1");

        // Lazy heightmap inference on updateSkyLight without prior initSkyLightColumn.
        VesselLightEngine fresh = new VesselLightEngine(0, 0);
        TestLightStore s2 = new TestLightStore(-1, 1, false);
        s2.loadChunk(0, 0);
        s2.setUniformLight(true, 0, -1, 0, 15);
        s2.setUniformLight(true, 0, 0, 0, 15);
        s2.setUniformLight(true, 0, 1, 0, 15);
        s2.setBlock(8, 10, 8, 0, 15, 0);
        fresh.updateSkyLight(s2, 8, 10, 8);
        checkEq(10, fresh.getHeightmapValue(s2, 0, 0, 8, 8), "lazy inference sets heightmap to 10");
        checkEq(0, s2.getSkyLight(8, 10, 8), "lazy inference clears placed stone to 0");
        checkEq(14, s2.getSkyLight(8, 9, 8), "below single floating stone receives 14 from surrounding open sky");
        checkEq(15, s2.getSkyLight(8, 11, 8), "above single floating stone stays 15");
    }

    private static volatile Object gcKeepAlive;

    private static WeakReference<TestLightStore> initEphemeralStore(VesselLightEngine engine) {
        TestLightStore ephemeral = new TestLightStore(-1, 1, false);
        ephemeral.loadChunk(0, 0);
        ephemeral.setBlock(3, 9, 3, 0, 15, 0);
        engine.initSkyLightColumn(ephemeral, 0, 0);
        return new WeakReference<TestLightStore>(ephemeral);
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

    private static void testSkyLightStoreIdentityHeightmapIsolation() {
        VesselLightEngine engine = new VesselLightEngine(0, 0);

        // Two distinct stores with null getHeightmap: roof at y=12 vs open sky at the same (0, 0).
        TestLightStore roofStore = new TestLightStore(-1, 1, false);
        roofStore.loadChunk(0, 0);
        for (int x = 0; x < 16; x++) {
            for (int z = 0; z < 16; z++) {
                roofStore.setBlock(x, 12, z, 0, 15, 0);
            }
        }
        TestLightStore openStore = new TestLightStore(-1, 1, false);
        openStore.loadChunk(0, 0);

        engine.initSkyLightColumn(roofStore, 0, 0);
        checkEq(1, engine.cachedHeightmapCount(), "roof store caches 1 heightmap");
        checkEq(12, engine.getHeightmapValue(roofStore, 0, 0, 8, 8), "roof store heightmap is 12");
        checkEq(Integer.MIN_VALUE, engine.getHeightmapValue(openStore, 0, 0, 8, 8),
            "uninitialized second store does not read first store heightmap");
        checkEq(12, engine.getHeightmapValue(null, 0, 0, 8, 8),
            "null store lookup returns unique live store heightmap");

        engine.initSkyLightColumn(openStore, 0, 0);
        checkEq(2, engine.cachedHeightmapCount(), "two distinct stores cache 2 isolated heightmaps");
        checkEq(12, engine.getHeightmapValue(roofStore, 0, 0, 8, 8), "roof store heightmap stays 12");
        checkEq(-1, engine.getHeightmapValue(openStore, 0, 0, 8, 8), "open store heightmap is open sentinel -1");
        checkEq(0, roofStore.getSkyLight(8, 5, 8), "roof store stays dark under roof");
        checkEq(15, openStore.getSkyLight(8, 5, 8), "open store stays full sky light");
        checkEq(Integer.MIN_VALUE, engine.getHeightmapValue(null, 0, 0, 8, 8),
            "null store lookup returns MIN_VALUE when ambiguous across stores");

        // Lazy updateSkyLight on a third store at (0, 0) infers its own heightmap independently.
        TestLightStore lazyStore = new TestLightStore(-1, 1, false);
        lazyStore.loadChunk(0, 0);
        lazyStore.setUniformLight(true, 0, -1, 0, 15);
        lazyStore.setUniformLight(true, 0, 0, 0, 15);
        lazyStore.setUniformLight(true, 0, 1, 0, 15);
        lazyStore.setBlock(8, 6, 8, 0, 15, 0);
        engine.updateSkyLight(lazyStore, 8, 6, 8);
        checkEq(3, engine.cachedHeightmapCount(), "lazy third store caches its own heightmap");
        checkEq(6, engine.getHeightmapValue(lazyStore, 0, 0, 8, 8), "lazy store inferred heightmap 6");
        checkEq(12, engine.getHeightmapValue(roofStore, 0, 0, 8, 8), "roof store untouched by lazy third store");
        checkEq(-1, engine.getHeightmapValue(openStore, 0, 0, 8, 8), "open store untouched by lazy third store");

        // Store-scoped onChunkUnload evicts only the target store; null store is a no-op.
        engine.onChunkUnload(null, 0, 0);
        checkEq(3, engine.cachedHeightmapCount(), "onChunkUnload(null, cx, cz) is a no-op");
        engine.onChunkUnload(lazyStore, 0, 0);
        checkEq(2, engine.cachedHeightmapCount(), "onChunkUnload(lazyStore, 0, 0) evicted only lazy store");
        checkEq(Integer.MIN_VALUE, engine.getHeightmapValue(lazyStore, 0, 0, 8, 8), "lazy store evicted");
        checkEq(12, engine.getHeightmapValue(roofStore, 0, 0, 8, 8), "roof store preserved");
        checkEq(-1, engine.getHeightmapValue(openStore, 0, 0, 8, 8), "open store preserved");

        // Store-scoped onWorldUnload evicts all columns of one store while preserving siblings and queues.
        openStore.loadChunk(1, 0);
        engine.initSkyLightColumn(openStore, 1, 0);
        checkEq(3, engine.cachedHeightmapCount(), "open store has 2 cached columns, roof store has 1");
        engine.onWorldUnload(null);
        checkEq(3, engine.cachedHeightmapCount(), "onWorldUnload(null) is a no-op");
        engine.onWorldUnload(openStore);
        checkEq(1, engine.cachedHeightmapCount(), "onWorldUnload(openStore) evicted all open store columns");
        checkEq(Integer.MIN_VALUE, engine.getHeightmapValue(openStore, 0, 0, 8, 8), "open store (0,0) cleared");
        checkEq(Integer.MIN_VALUE, engine.getHeightmapValue(openStore, 1, 0, 8, 8), "open store (1,0) cleared");
        checkEq(12, engine.getHeightmapValue(roofStore, 0, 0, 8, 8), "roof store preserved after openStore world unload");

        // Legacy 2-arg onChunkUnload evicts (0, 0) across all tracked stores.
        engine.initSkyLightColumn(openStore, 0, 0);
        checkEq(2, engine.cachedHeightmapCount(), "both stores cached at (0,0)");
        engine.onChunkUnload(0, 0);
        checkEq(0, engine.cachedHeightmapCount(), "2-arg onChunkUnload evicts (0,0) from all stores");

        // Strict object identity: two stores returning equals()==true and hashCode()==0 never collide.
        final class CollidingStore implements SectionLightStore {
            private final TestLightStore delegate;
            CollidingStore(TestLightStore delegate) { this.delegate = delegate; }
            @Override public boolean equals(Object o) { return o instanceof CollidingStore; }
            @Override public int hashCode() { return 0; }
            @Override public byte[] getLightArray(boolean isSky, int sx, int sy, int sz) {
                return delegate.getLightArray(isSky, sx, sy, sz);
            }
            @Override public int getUniformLight(boolean isSky, int sx, int sy, int sz) {
                return delegate.getUniformLight(isSky, sx, sy, sz);
            }
            @Override public byte[] getOrCreateLightArray(boolean isSky, int sx, int sy, int sz, int fillLevel) {
                return delegate.getOrCreateLightArray(isSky, sx, sy, sz, fillLevel);
            }
            @Override public void setUniformLight(boolean isSky, int sx, int sy, int sz, int level) {
                delegate.setUniformLight(isSky, sx, sy, sz, level);
            }
            @Override public boolean isSectionEmpty(int sx, int sy, int sz) {
                return delegate.isSectionEmpty(sx, sy, sz);
            }
            @Override public int getBlockEmission(int wx, int wy, int wz) {
                return delegate.getBlockEmission(wx, wy, wz);
            }
            @Override public int getBlockOpacity(int wx, int wy, int wz) {
                return delegate.getBlockOpacity(wx, wy, wz);
            }
        }
        CollidingStore eqRoof = new CollidingStore(roofStore);
        CollidingStore eqOpen = new CollidingStore(openStore);
        check(eqRoof.equals(eqOpen) && eqRoof.hashCode() == eqOpen.hashCode(), "colliding stores are equal");
        engine.initSkyLightColumn(eqRoof, 0, 0);
        engine.initSkyLightColumn(eqOpen, 0, 0);
        checkEq(12, engine.getHeightmapValue(eqRoof, 0, 0, 8, 8), "colliding roof store isolated by identity");
        checkEq(-1, engine.getHeightmapValue(eqOpen, 0, 0, 8, 8), "colliding open store isolated by identity");
        engine.onWorldUnload();
        checkEq(0, engine.cachedHeightmapCount(), "0-arg onWorldUnload clears all stores");

        // Rehash across many stores (> initial bucket count) preserves every store's heightmap.
        TestLightStore[] many = new TestLightStore[16];
        for (int i = 0; i < many.length; i++) {
            many[i] = new TestLightStore(-1, 1, false);
            many[i].loadChunk(0, 0);
            many[i].setBlock(4, i, 4, 0, 15, 0);
            engine.initSkyLightColumn(many[i], 0, 0);
        }
        checkEq(16, engine.cachedHeightmapCount(), "16 distinct stores cached after bucket rehash");
        for (int i = 0; i < many.length; i++) {
            checkEq(i, engine.getHeightmapValue(many[i], 0, 0, 4, 4), "store " + i + " kept height " + i);
        }
        engine.onShutdown();
        checkEq(0, engine.cachedHeightmapCount(), "onShutdown clears all stores");

        // WeakReference retention check: unreachable stores are collected and expunged.
        WeakReference<TestLightStore> ephemeralRef = initEphemeralStore(engine);
        checkEq(1, engine.cachedHeightmapCount(), "ephemeral store initially cached");
        boolean cleared = awaitCleared(ephemeralRef);
        check(cleared, "unreachable SectionLightStore is not retained by heightmap cache");
        if (cleared) {
            checkEq(0, engine.cachedHeightmapCount(), "GC'd store heightmap expunged from count");
        }
    }

    private static void testSkyLightDeferredUniformFillMaterialization() {
        VesselLightEngine engine = new VesselLightEngine(0, 0);

        // 1. Pre-filled dense sky array of 15 under a Y=15 stone roof with one opacity-1 leaf at (8,15,8).
        TestLightStore store = new TestLightStore(-1, 1);
        store.loadChunk(0, 0);
        byte[] prefilledMain = store.getOrCreateLightArray(true, 0, 0, 0, 15);
        VesselLightEngine.fillNibble(prefilledMain, 15);
        byte[] prefilledBottom = store.getOrCreateLightArray(true, 0, -1, 0, 15);
        VesselLightEngine.fillNibble(prefilledBottom, 15);

        for (int z = 0; z < 16; z++) {
            for (int x = 0; x < 16; x++) {
                store.setBlock(x, 15, z, 0, 15, 0);
            }
        }
        store.setBlock(8, 15, 8, 0, 1, 0);
        engine.initSkyLightColumn(store, 0, 0);

        checkEq(14, store.getSkyLight(8, 15, 8), "deferred uniform fill: leaf at (8,15,8) gets 14");
        checkEq(13, store.getSkyLight(8, 14, 8), "deferred uniform fill: air below leaf gets 13");
        checkEq(0, store.getSkyLight(7, 15, 8), "deferred uniform fill: adjacent stone at (7,15,8) gets 0");
        checkEq(0, store.getSkyLight(0, 0, 0), "deferred uniform fill: far corner under roof gets 0");
        checkEq(15, store.getSkyLight(8, 16, 8), "deferred uniform fill: top border remains 15");
        int badMain = 0;
        for (int y = 0; y < 16; y++) {
            for (int z = 0; z < 16; z++) {
                for (int x = 0; x < 16; x++) {
                    int expected;
                    if (y == 15) {
                        expected = (x == 8 && z == 8) ? 14 : 0;
                    } else {
                        int dist = Math.abs(x - 8) + (15 - y) + Math.abs(z - 8);
                        expected = Math.max(0, 14 - dist);
                    }
                    if (store.getSkyLight(x, y, z) != expected) {
                        badMain++;
                    }
                }
            }
        }
        checkEq(0, badMain, "deferred uniform fill: all 4096 voxels match exact sky field (no stale 15s)");

        int badBottom = 0;
        for (int y = -16; y < 0; y++) {
            for (int z = 0; z < 16; z++) {
                for (int x = 0; x < 16; x++) {
                    if (store.getSkyLight(x, y, z) != 0) {
                        badBottom++;
                    }
                }
            }
        }
        checkEq(0, badBottom, "deferred uniform fill: bottom border section cleared to 0");

        // 2. Lazy DataLayer-style store whose getOrCreateLightArray allocates from its prior defaultValue (15).
        final FakeDataLayer[] layers = {new FakeDataLayer(15), new FakeDataLayer(15), new FakeDataLayer(15)};
        SectionLightStore lazyStore = new SectionLightStore() {
            @Override
            public byte[] getLightArray(boolean isSky, int sx, int sy, int sz) {
                if (!isSky || sx != 0 || sz != 0 || sy < -1 || sy > 1) {
                    return null;
                }
                FakeDataLayer layer = layers[sy + 1];
                return layer.isDefinitelyHomogenous() ? null : layer.getData();
            }

            @Override
            public int getUniformLight(boolean isSky, int sx, int sy, int sz) {
                if (!isSky || sx != 0 || sz != 0 || sy < -1 || sy > 1) {
                    return -1;
                }
                return layers[sy + 1].get(0, 0, 0);
            }

            @Override
            public byte[] getOrCreateLightArray(boolean isSky, int sx, int sy, int sz, int fillLevel) {
                if (!isSky || sx != 0 || sz != 0 || sy < -1 || sy > 1) {
                    return null;
                }
                // Intentionally ignore fillLevel to mimic DataLayer.getData() using its cached defaultValue.
                return layers[sy + 1].getData();
            }

            @Override
            public void setUniformLight(boolean isSky, int sx, int sy, int sz, int level) {
                if (isSky && sx == 0 && sz == 0 && sy >= -1 && sy <= 1) {
                    layers[sy + 1].fill(level);
                }
            }

            @Override
            public int getBlockEmission(int wx, int wy, int wz) {
                return 0;
            }

            @Override
            public int getBlockOpacity(int wx, int wy, int wz) {
                if (wx >= 0 && wx < 16 && wz >= 0 && wz < 16 && wy == 15) {
                    return (wx == 8 && wz == 8) ? 1 : 15;
                }
                return 0;
            }
        };
        engine.onWorldUnload();
        engine.initSkyLightColumn(lazyStore, 0, 0);
        int badLazy = 0;
        for (int y = 0; y < 16; y++) {
            for (int z = 0; z < 16; z++) {
                for (int x = 0; x < 16; x++) {
                    int expected = (y == 15)
                        ? ((x == 8 && z == 8) ? 14 : 0)
                        : Math.max(0, 14 - (Math.abs(x - 8) + (15 - y) + Math.abs(z - 8)));
                    if (layers[1].get(x, y, z) != expected) {
                        badLazy++;
                    }
                }
            }
        }
        checkEq(0, badLazy, "deferred uniform fill: lazy uniform-15 DataLayer store matches exact sky field");
        checkEq(0, layers[0].get(0, 0, 0), "deferred uniform fill: lazy bottom border flushed to 0");

        // 3. Stale dense 15 array with solid Y=15 roof and adjacent open-sky chunk spilling across border.
        TestLightStore sBorder = new TestLightStore(-1, 1);
        sBorder.loadChunk(0, 0);
        sBorder.loadChunk(1, 0);
        VesselLightEngine.fillNibble(sBorder.getOrCreateLightArray(true, 0, 0, 0, 15), 15);
        for (int z = 0; z < 16; z++) {
            for (int x = 0; x < 16; x++) {
                sBorder.setBlock(x, 15, z, 0, 15, 0);
            }
        }
        engine.onWorldUnload();
        engine.initSkyLightColumn(sBorder, 1, 0);
        engine.initSkyLightColumn(sBorder, 0, 0);
        checkEq(14, sBorder.getSkyLight(15, 14, 8), "stale dense 15 with neighbor spill: border gets 14");
        checkEq(13, sBorder.getSkyLight(14, 14, 8), "stale dense 15 with neighbor spill: one inward gets 13");
        checkEq(0, sBorder.getSkyLight(0, 14, 8), "stale dense 15 with neighbor spill: far interior cleared to 0");
        checkEq(0, sBorder.getSkyLight(15, 15, 8), "stale dense 15 with neighbor spill: stone roof cleared to 0");

        // 4. Stale dense 0 array in open sky refreshes to 15.
        TestLightStore sOpen = new TestLightStore(-1, 1);
        sOpen.loadChunk(0, 0);
        VesselLightEngine.fillNibble(sOpen.getOrCreateLightArray(true, 0, 0, 0, 0), 0);
        engine.onWorldUnload();
        engine.initSkyLightColumn(sOpen, 0, 0);
        checkEq(15, sOpen.getSkyLight(8, 8, 8), "stale dense 0 array under open sky becomes 15");
    }

    /**
     * Invariant: in open air a torch lights every cell with 14 minus its taxicab distance, breaking it leaves no light
     * behind, and one relight does work proportional to the cells it lights.
     */
    private static void testTorchRelightIsExactAndBounded() {
        VesselLightEngine engine = new VesselLightEngine(0, 2);
        TestLightStore store = new TestLightStore(0, 2);
        for (int cz = -1; cz <= 1; cz++) {
            for (int cx = -1; cx <= 1; cx++) {
                store.loadChunk(cx, cz);
            }
        }
        engine.resetStats();

        Random rng = new Random(0x5EED1234L);
        for (int i = 0; i < 1000; i++) {
            int x = rng.nextInt(16);
            int y = 16 + rng.nextInt(16); // Center section (0,1,0) inside 3x3x3 neighborhood.
            int z = rng.nextInt(16);
            store.setBlock(x, y, z, 14, 0, 0);
            engine.updateBlockLight(store, x, y, z);
            int px = rng.nextInt(48) - 16;
            int py = rng.nextInt(48);
            int pz = rng.nextInt(48) - 16;
            int distance = Math.abs(px - x) + Math.abs(py - y) + Math.abs(pz - z);
            checkEq(Math.max(0, 14 - distance), store.getBlockLight(px, py, pz), "torch light at distance " + distance);
            store.setBlock(x, y, z, 0, 0, 0);
            engine.updateBlockLight(store, x, y, z);
        }

        // Verify entire 3x3x3 block light field is clean 0.
        int residual = 0;
        for (int y = 0; y < 48; y++) {
            for (int z = -16; z < 32; z++) {
                for (int x = -16; x < 32; x++) {
                    if (store.getBlockLight(x, y, z) != 0) {
                        residual++;
                    }
                }
            }
        }
        LightStats stats = engine.stats();
        checkEq(0, residual, "1000 place+break torch relights across 3x3x3 leave 0 residual light");
        checkEq(2000L, stats.blockUpdates(), "throughput stats blockUpdates == 2000");
        checkEq(0L, stats.skyUpdates(), "throughput stats skyUpdates == 0");
        // A level 14 torch lights the 3303 cells within distance 13: (2n + 1)(2n^2 + 2n + 3) / 3 for n = 13.
        check(stats.nodesVisited() <= 1000L * 2L * 3303L,
            "each lit cell is visited at most once per place and once per break, visited " + stats.nodesVisited());
        check(stats.sectionsTouched() >= 2000L, "throughput stats sectionsTouched populated");
    }

    // -------------------------------------------------------------------------
    // Simulation accelerator tests
    // -------------------------------------------------------------------------

    private static void testCollideAxisCubeAndBroadphase() {
        double eps = VesselSimAccel.COLLISION_EPSILON;

        // Positive X sweep hitting [2,0,0]..[3,1,1].
        checkNear(1.0d, VesselSimAccel.collideAxisCube(
            VesselSimAccel.AXIS_X, 0.0, 0.0, 0.0, 1.0, 1.0, 1.0, 2.0, 0.0, 0.0, 3.0, 1.0, 1.0, 5.0),
            1e-12, "collide +X stops at gap 1.0");
        // Negative X sweep hitting [0,0,0]..[1,1,1].
        checkNear(-1.5d, VesselSimAccel.collideAxisCube(
            VesselSimAccel.AXIS_X, 2.5, 0.0, 0.0, 3.5, 1.0, 1.0, 0.0, 0.0, 0.0, 1.0, 1.0, 1.0, -4.0),
            1e-12, "collide -X stops at gap -1.5");
        // Positive Y and negative Z.
        checkNear(0.25d, VesselSimAccel.collideAxisUnitCube(
            VesselSimAccel.AXIS_Y, 0.1, 0.0, 0.1, 0.9, 0.75, 0.9, 0, 1, 0, 2.0),
            1e-12, "collide +Y unit cube stops at 0.25");
        checkNear(-0.5d, VesselSimAccel.collideAxisUnitCube(
            VesselSimAccel.AXIS_Z, 0.1, 0.1, 2.5, 0.9, 0.9, 3.5, 0, 0, 1, -1.0),
            1e-12, "collide -Z unit cube stops at -0.5");

        // Zero-overlap on perpendicular axis (standing flush on top y=1.0).
        checkNear(5.0d, VesselSimAccel.collideAxisUnitCube(
            VesselSimAccel.AXIS_X, 0.0, 1.0, 0.0, 0.5, 2.0, 0.5, 1, 0, 0, 5.0),
            1e-12, "flush top does not collide horizontally");
        // Barely touching perpendicular axis inside epsilon (0.5 * eps overlap).
        checkNear(5.0d, VesselSimAccel.collideAxisUnitCube(
            VesselSimAccel.AXIS_X, 0.0, 1.0 - 0.5 * eps, 0.0, 0.5, 2.0, 0.5, 1, 0, 0, 5.0),
            1e-12, "sub-epsilon perpendicular overlap ignored");
        // Just beyond epsilon perpendicular overlap -> collides.
        checkNear(0.5d, VesselSimAccel.collideAxisUnitCube(
            VesselSimAccel.AXIS_X, 0.0, 1.0 - 2.0 * eps, 0.0, 0.5, 2.0, 0.5, 1, 0, 0, 5.0),
            1e-12, "above-epsilon perpendicular overlap collides");

        // Sub-epsilon maxDist clamps to 0.0.
        checkEq(0.0d, VesselSimAccel.collideAxisUnitCube(
            VesselSimAccel.AXIS_X, 0.0, 0.0, 0.0, 0.5, 0.5, 0.5, 10, 0, 0, 0.5 * eps),
            "sub-epsilon maxDist returns 0.0");
        // Already deeply embedded -> does not snap backwards.
        checkNear(1.0d, VesselSimAccel.collideAxisUnitCube(
            VesselSimAccel.AXIS_X, 0.5, 0.0, 0.0, 1.5, 1.0, 1.0, 1, 0, 0, 1.0),
            1e-12, "embedded mover passes through without snap-back");
        // NaN maxDist returns 0.0.
        checkEq(0.0d, VesselSimAccel.collideAxisUnitCube(
            VesselSimAccel.AXIS_X, 0.0, 0.0, 0.0, 0.5, 0.5, 0.5, 1, 0, 0, Double.NaN),
            "NaN maxDist returns 0.0");
        // Grazing flush contact at mMax == sMin returns 0.0.
        checkEq(0.0d, VesselSimAccel.collideAxisUnitCube(
            VesselSimAccel.AXIS_X, 0.0, 0.0, 0.0, 1.0, 1.0, 1.0, 1, 0, 0, 0.5),
            "flush mMax==sMin returns 0.0");
        // Barely inside face by 0.5 * eps returns -0.5 * eps (matches vanilla Shapes.collide).
        double expectedGrazing = 1.0d - (1.0d + 0.5d * eps);
        double grazing = VesselSimAccel.collideAxisUnitCube(
            VesselSimAccel.AXIS_X, 0.0, 0.0, 0.0, 1.0 + 0.5 * eps, 1.0, 1.0, 1, 0, 0, 0.5);
        checkEq(expectedGrazing, grazing, "grazing inside face by 0.5*eps matches vanilla IEEE-754");
        // Single-element array sweep preserves that same sub-epsilon contact correction; a second box
        // triggers the vanilla Shapes.collide pre-iteration 0.0 snap.
        double[] grazingBoxes = {
            1.0, 0.0, 0.0, 2.0, 1.0, 1.0,
            10.0, 0.0, 0.0, 11.0, 1.0, 1.0,
        };
        checkEq(expectedGrazing, VesselSimAccel.collideAxisCube(
            VesselSimAccel.AXIS_X, 0.0, 0.0, 0.0, 1.0 + 0.5 * eps, 1.0, 1.0, grazingBoxes, 1, 0.5),
            "1-box array sweep matches single-box sub-epsilon grazing contact");
        checkEq(0.0d, VesselSimAccel.collideAxisCube(
            VesselSimAccel.AXIS_X, 0.0, 0.0, 0.0, 1.0 + 0.5 * eps, 1.0, 1.0, grazingBoxes, 2, 0.5),
            "2-box array sweep snaps sub-epsilon residual to 0.0 before second box");

        // Flat multi-box sweep picks closest blocker.
        double[] boxes = {
            5.0, 0.0, 0.0, 6.0, 1.0, 1.0,
            2.0, 5.0, 0.0, 3.0, 6.0, 1.0, // misses in Y
            3.0, 0.0, 0.0, 4.0, 1.0, 1.0, // closest hit: gap 2.0
            1.5, 0.0, 0.0, 1.5, 1.0, 1.0, // degenerate empty box
        };
        double[] mover = {0.0, 0.0, 0.0, 1.0, 1.0, 1.0};
        checkNear(2.0d, VesselSimAccel.collideAxisCube(VesselSimAccel.AXIS_X, mover, 0, boxes, 0, 4, 10.0),
            1e-12, "multi-box flat sweep selects closest blocker (2.0)");

        // collectIntersectingBoxes & collectIntersectingBoxIndices.
        double[] out = new double[12];
        int[] outIdx = new int[4];
        int hitBoxes = VesselSimAccel.collectIntersectingBoxes(2.5, 0.0, 0.0, 5.5, 1.0, 1.0, boxes, 4, out);
        int hitIdx = VesselSimAccel.collectIntersectingBoxIndices(2.5, 0.0, 0.0, 5.5, 1.0, 1.0, boxes, 4, outIdx);
        checkEq(2, hitBoxes, "collectIntersectingBoxes finds 2 boxes");
        checkEq(2, hitIdx, "collectIntersectingBoxIndices finds 2 indices");
        checkEq(0, outIdx[0], "first hit index 0");
        checkEq(2, outIdx[1], "second hit index 2");
        checkNear(5.0d, out[0], 1e-12, "first copied box minX");
        checkNear(3.0d, out[6], 1e-12, "second copied box minX");

        // computeSweptBounds.
        double[] swept = new double[6];
        VesselSimAccel.computeSweptBounds(1.0, 2.0, 3.0, 2.0, 3.0, 4.0, -0.5, 1.5, -2.0, swept);
        checkNear(0.5d, swept[0], 1e-12, "swept minX");
        checkNear(2.0d, swept[1], 1e-12, "swept minY");
        checkNear(1.0d, swept[2], 1e-12, "swept minZ");
        checkNear(2.0d, swept[3], 1e-12, "swept maxX");
        checkNear(4.5d, swept[4], 1e-12, "swept maxY");
        checkNear(4.0d, swept[5], 1e-12, "swept maxZ");

        // Invalid axis rejected.
        expectThrows(IllegalArgumentException.class, "invalid axis 3", () ->
            VesselSimAccel.collideAxisUnitCube(3, 0, 0, 0, 1, 1, 1, 0, 0, 0, 1.0));
    }

    private static void testFastTickQueueOrderDedupAndStress() {
        FastTickQueue q = new FastTickQueue(8);
        check(q.isEmpty(), "queue starts empty");
        expectThrows(NoSuchElementException.class, "peekTick empty", q::peekTick);

        long p1 = VesselSimAccel.packBlockPos(1, 64, 2);
        long p2 = VesselSimAccel.packBlockPos(3, 64, 4);
        long p3 = VesselSimAccel.packBlockPos(-5, -32, 10);

        check(q.schedule(100L, 0, 2L, p1, 7), "schedule (100,0,2)");
        check(!q.schedule(100L, -3, 0L, p1, 7), "deduplicate identical (pos, payload, tick)");
        check(q.schedule(101L, 0, 0L, p1, 7), "allow same (pos, payload) on different tick");
        check(q.schedule(100L, 0, 1L, p2, 7), "allow different pos on same tick");
        check(q.schedule(100L, -1, 9L, p3, 8), "allow higher priority (smaller int) on same tick");
        check(q.schedule(50L, 3, 5L, p1, 9), "earlier tick wins regardless of priority");
        checkEq(5, q.size(), "queue size is 5 after dedup");
        check(q.contains(p1, 7, 100L), "contains returns true for queued entry");
        check(!q.contains(p1, 7, 999L), "contains returns false for absent tick");

        TickEntry e = new TickEntry();
        check(q.poll(e) && e.triggerTick == 50L, "poll 1: tick 50");
        check(q.poll(e) && e.triggerTick == 100L && e.priority == -1, "poll 2: tick 100 prio -1");
        check(q.poll(e) && e.triggerTick == 100L && e.priority == 0 && e.subTickOrder == 1L, "poll 3: subOrder 1");
        check(q.poll(e) && e.triggerTick == 100L && e.priority == 0 && e.subTickOrder == 2L, "poll 4: subOrder 2");
        check(!q.contains(p1, 7, 100L), "polled entry removed from dedup set");
        check(q.schedule(100L, 0, 3L, p1, 7), "re-scheduling after poll succeeds");

        List<Long> drained = new ArrayList<Long>();
        int count = q.drainDue(100L, (t, pr, sub, pos, pay) -> drained.add(Long.valueOf(t)));
        checkEq(1, count, "drainDue(100) drains 1 entry");
        checkEq(1, q.size(), "tick 101 remains queued");
        check(!q.pollIfDue(100L, e), "pollIfDue(100) returns false for tick 101");
        check(q.pollIfDue(101L, e) && e.triggerTick == 101L, "pollIfDue(101) returns tick 101");
        check(q.isEmpty(), "queue empty after draining");

        // Randomized stress test against PriorityQueue + HashSet oracle (exercises rehash & backward-shift).
        FastTickQueue fq = new FastTickQueue(8);
        PriorityQueue<long[]> refPq = new PriorityQueue<long[]>(new Comparator<long[]>() {
            @Override
            public int compare(long[] a, long[] b) {
                int c = Long.compare(a[0], b[0]);
                if (c != 0) {
                    return c;
                }
                c = Long.compare(a[1], b[1]);
                return c != 0 ? c : Long.compare(a[2], b[2]);
            }
        });
        Set<String> refSet = new HashSet<String>();
        Random rng = new Random(0xC0FFEE42L);
        long subSeq = 0L;
        int oracleMismatches = 0;
        for (int step = 0; step < 5000; step++) {
            if (rng.nextInt(10) < 6) {
                long tick = rng.nextInt(80) - 20;
                int prio = rng.nextInt(7) - 3;
                long pos = VesselSimAccel.packBlockPos(rng.nextInt(8), rng.nextInt(8), rng.nextInt(8));
                int pay = rng.nextInt(6);
                long sub = subSeq++;
                String key = pos + ":" + pay + ":" + tick;
                boolean expectedIns = refSet.add(key);
                if (expectedIns) {
                    refPq.add(new long[]{tick, prio, sub, pos, pay});
                }
                boolean actualIns = fq.schedule(tick, prio, sub, pos, pay);
                if (actualIns != expectedIns || fq.size() != refPq.size()) {
                    oracleMismatches++;
                    break;
                }
            } else {
                long[] exp = refPq.poll();
                boolean got = fq.poll(e);
                if ((exp == null) != !got) {
                    oracleMismatches++;
                    break;
                }
                if (exp != null) {
                    refSet.remove(exp[3] + ":" + exp[4] + ":" + exp[0]);
                    if (e.triggerTick != exp[0] || e.priority != (int) exp[1] || e.subTickOrder != exp[2]
                        || e.packedBlockPos != exp[3] || e.payloadId != (int) exp[4]
                        || fq.size() != refPq.size()) {
                        oracleMismatches++;
                        break;
                    }
                }
            }
        }
        checkEq(0, oracleMismatches, "FastTickQueue matches PriorityQueue+HashSet oracle over 5000 steps");

        fq.clearAndTrim();
        checkEq(0, fq.size(), "clearAndTrim empties queue");
        checkEq(8, fq.capacity(), "clearAndTrim shrinks back to initialCapacity");
        fq.onUnload();
        checkEq(0, fq.capacity(), "onUnload releases backing arrays");
        check(fq.schedule(10L, 0, p1, 1), "reusable after onUnload");
    }

    private static void testCompactSineLutParity() {
        checkEq(16385, CompactSineLUT.tableLength(), "CompactSineLUT has exact 16385 entries");

        float[] vanilla = new float[65536];
        for (int i = 0; i < 65536; i++) {
            vanilla[i] = (float) Math.sin((double) i * Math.PI * 2.0d / 65536.0d);
        }

        float maxErr = 0.0f;
        int overOneUlp = 0;
        int q0BitMismatch = 0;
        for (int i = 0; i < 65536; i++) {
            float got = CompactSineLUT.lookup(i);
            float exp = vanilla[i];
            float err = Math.abs(got - exp);
            if (err > maxErr) {
                maxErr = err;
            }
            if (i <= 16384 && Float.floatToRawIntBits(got) != Float.floatToRawIntBits(exp)) {
                q0BitMismatch++;
            }
            if (i != 0 && i != 32768 && err > Math.ulp(exp)) {
                overOneUlp++;
            }
        }
        checkEq(0, q0BitMismatch, "CompactSineLUT quadrant 0 is bit-exact");
        check(maxErr <= 1e-6f, "CompactSineLUT maxErr=" + maxErr + " <= 1e-6f across all 65536 indices");
        checkEq(0, overOneUlp, "CompactSineLUT <= 1 ULP for all non-zero-crossing indices");

        // Negative and wrapped indices + sin/cos parity against vanilla Mth.
        int wrapBad = 0;
        for (int i = -100000; i <= 100000; i += 97) {
            float got = CompactSineLUT.lookup(i);
            float exp = CompactSineLUT.lookup(i & 0xFFFF);
            if (Float.floatToRawIntBits(got) != Float.floatToRawIntBits(exp)) {
                wrapBad++;
            }
        }
        checkEq(0, wrapBad, "CompactSineLUT matches wrapped index across negative/large ints");

        float maxTrigErr = 0.0f;
        for (int i = -5000; i <= 5000; i++) {
            float rad = i * 0.0137f;
            float vSin = vanilla[(int) (rad * 10430.378f) & 0xFFFF];
            float vCos = vanilla[(int) (rad * 10430.378f + 16384.0f) & 0xFFFF];
            maxTrigErr = Math.max(maxTrigErr, Math.abs(CompactSineLUT.sin(rad) - vSin));
            maxTrigErr = Math.max(maxTrigErr, Math.abs(CompactSineLUT.cos(rad) - vCos));
        }
        check(maxTrigErr <= 1e-6f, "CompactSineLUT sin/cos maxErr=" + maxTrigErr + " <= 1e-6f");
    }

    private static void testSectionTickFilter() {
        SectionTickFilter f17 = SectionTickFilter.forVersion(VesselSimAccel.MC_1_7_10);
        checkEq(16, f17.sectionCount(), "1.7.10 SectionTickFilter count 16");
        checkEq(0, f17.minSectionY(), "1.7.10 minSectionY 0");

        SectionTickFilter f = SectionTickFilter.forVersion(VesselSimAccel.MC_1_21_1);
        checkEq(24, f.sectionCount(), "1.21.1 SectionTickFilter count 24");
        checkEq(-4, f.minSectionY(), "1.21.1 minSectionY -4");
        checkEq(0, f.retainedLength(), "lazy-empty filter allocates 0 slots initially");
        check(!f.hasActiveSections(), "no active sections initially");
        check(!f.shouldTick(0), "empty section skipped in O(1)");

        // Setting 0 on an empty section keeps retainedLength at 0.
        f.setTickableCount(5, 0);
        checkEq(0, f.retainedLength(), "setting 0 does not allocate backing arrays");

        f.setTickableCount(2, 10);
        f.increment(7);
        f.setTickableCount(19, 4096);
        checkEq(3, f.activeSectionCount(), "3 active sections");
        checkEq(4107L, f.totalTickableBlocks(), "totalTickableBlocks == 4107");
        check(f.shouldTick(2) && f.shouldTick(7) && f.shouldTick(19), "active sections shouldTick");
        check(!f.shouldTick(0) && !f.shouldTick(3), "pure-air/stone sections skipped");

        // Decrementing 7 to 0 swap-removes cleanly.
        checkEq(0, f.decrement(7), "decrement 7 -> 0");
        checkEq(0, f.decrement(7), "decrement clamps at 0");
        checkEq(2, f.activeSectionCount(), "2 active sections after swap-remove");
        check(!f.shouldTick(7), "section 7 now skipped");

        short[] outU16 = new short[4];
        int copied = f.copyActiveIndices(outU16);
        checkEq(2, copied, "copyActiveIndices returns 2");
        Set<Integer> seen = new HashSet<Integer>();
        f.forEachActive(idx -> seen.add(Integer.valueOf(idx)));
        check(seen.size() == 2 && seen.contains(Integer.valueOf(2)) && seen.contains(Integer.valueOf(19)),
            "active indices are exactly {2, 19}");

        // Clear and unload shrink backing arrays back to 0.
        f.clear();
        checkEq(0, f.activeSectionCount(), "clear resets activeSectionCount");
        checkEq(0L, f.totalTickableBlocks(), "clear resets totalTickableBlocks");
        checkEq(0, f.retainedLength(), "clear shrinks backing arrays to 0");

        f.increment(10);
        f.onUnload();
        checkEq(0, f.retainedLength(), "onUnload shrinks backing arrays to 0");

        // Unsigned 16-bit index > 32767.
        SectionTickFilter big = new SectionTickFilter(SectionTickFilter.MAX_SECTIONS);
        big.setTickableCount(65534, 3);
        checkEq(65534, big.activeSectionAt(0), "u16 index 65534 preserved without sign extension");
        short[] bigOut = new short[1];
        big.copyActiveIndices(bigOut);
        checkEq(65534, bigOut[0] & 0xFFFF, "copyActiveIndices preserves unsigned 65534");
        big.onUnload();
        checkEq(0, big.retainedLength(), "big filter shrinks to 0 on unload");
    }

    private static void testPropertyPairCacheAndConcurrency() throws Exception {
        PropertyPairCache<String> cache = new PropertyPairCache<String>(16, 128);
        String s1 = new String("state");
        String s2 = new String("state"); // distinct identity, equal content
        Object prop = new Object();

        check(cache.get(s1, prop) == null, "miss returns null");
        check(cache.put(s1, prop, "v1") == null, "put returns null on insert");
        check("v1".equals(cache.get(s1, prop)), "hit by identity");
        check(cache.get(s2, prop) == null, "distinct instance does not alias");
        check("v1".equals(cache.putIfAbsent(s1, prop, "v2")), "putIfAbsent preserves existing");
        AtomicInteger calls = new AtomicInteger();
        check("v3".equals(cache.computeIfAbsent(s2, prop, () -> {
            calls.incrementAndGet();
            return "v3";
        })), "computeIfAbsent populates miss");
        check("v3".equals(cache.computeIfAbsent(s2, prop, () -> {
            calls.incrementAndGet();
            return "v4";
        })), "computeIfAbsent returns cached value");
        checkEq(1, calls.get(), "supplier invoked once");

        // Bounded maxCapacity reset stays within cap without throwing.
        for (int i = 0; i < 400; i++) {
            cache.put(new Object(), prop, "x" + i);
        }
        check(cache.capacity() <= 128, "PropertyPairCache capacity bounded by maxCapacity");

        // Concurrent reader/writer stress test.
        final PropertyPairCache<Integer> conc = new PropertyPairCache<Integer>(16, 4096);
        final Object[] states = new Object[200];
        final Object[] props = new Object[8];
        for (int i = 0; i < states.length; i++) {
            states[i] = new Object();
        }
        for (int i = 0; i < props.length; i++) {
            props[i] = new Object();
        }
        final int threads = 8;
        final CountDownLatch start = new CountDownLatch(1);
        final CountDownLatch done = new CountDownLatch(threads);
        final AtomicReference<Throwable> err = new AtomicReference<Throwable>();
        for (int t = 0; t < threads; t++) {
            final int tid = t;
            new Thread(() -> {
                try {
                    start.await();
                    for (int r = 0; r < 500; r++) {
                        int si = (r * 7 + tid * 13) % states.length;
                        int pi = (r + tid) % props.length;
                        Integer expected = Integer.valueOf(si * 31 + pi);
                        Integer got = conc.computeIfAbsent(states[si], props[pi], () -> expected);
                        if (!expected.equals(got)) {
                            throw new AssertionError("mismatch: expected=" + expected + " got=" + got);
                        }
                        Integer read = conc.get(states[si], props[pi]);
                        if (read != null && !expected.equals(read)) {
                            throw new AssertionError("read mismatch: expected=" + expected + " got=" + read);
                        }
                    }
                } catch (Throwable ex) {
                    err.compareAndSet(null, ex);
                } finally {
                    done.countDown();
                }
            }).start();
        }
        start.countDown();
        check(done.await(10L, TimeUnit.SECONDS), "PropertyPairCache concurrent test finished");
        check(err.get() == null, "PropertyPairCache concurrent test had 0 errors: " + err.get());

        conc.onUnload();
        checkEq(0, conc.size(), "PropertyPairCache cleared on unload");
    }

    private static void testEntitySectionMapAndConcurrency() throws Exception {
        // Coordinate pack/unpack round-trips (including negative extremes).
        long bp = VesselSimAccel.packBlockPos(-1234567, -64, 7654321);
        checkEq(-1234567, VesselSimAccel.unpackBlockX(bp), "unpackBlockX");
        checkEq(-64, VesselSimAccel.unpackBlockY(bp), "unpackBlockY");
        checkEq(7654321, VesselSimAccel.unpackBlockZ(bp), "unpackBlockZ");

        long sp = VesselSimAccel.packSectionKey(-200000, -4, 300000);
        checkEq(-200000, VesselSimAccel.unpackSectionX(sp), "unpackSectionX");
        checkEq(-4, VesselSimAccel.unpackSectionY(sp), "unpackSectionY");
        checkEq(300000, VesselSimAccel.unpackSectionZ(sp), "unpackSectionZ");

        EntitySectionMap<String> map = new EntitySectionMap<String>(4);
        map.put(0, -1, 0, "a");
        map.put(0, 0, 0, "b");
        map.put(1, 0, 0, "c");
        map.put(0, 5, 0, "d");
        checkEq(4, map.size(), "EntitySectionMap size 4");
        check("b".equals(map.get(0, 0, 0)), "get(0,0,0)");
        check("a".equals(map.get(0, -1, 0)), "get(0,-1,0)");

        // Small query box -> direct hash probe path.
        Set<String> small = new HashSet<String>();
        int visitedSmall = map.forEachInBox(0.5, -1.0, 0.5, 17.0, 10.0, 2.0, small::add);
        checkEq(3, visitedSmall, "forEachInBox finds 3 sections");
        check(small.contains("a") && small.contains("b") && small.contains("c"), "forEachInBox exact set");

        // Expanded box query crossing horizontal section boundary only.
        Set<String> expanded = new HashSet<String>();
        map.forEachInBox(15.0, 5.0, 5.0, 15.5, 6.0, 6.0, 2.0, expanded::add);
        check(expanded.contains("b") && expanded.contains("c") && expanded.size() == 2,
            "expanded box catches horizontal neighbor section");
        // Expanded box crossing both X and Y section boundaries catches (0,-1,0) too.
        Set<String> expandedXY = new HashSet<String>();
        map.forEachInBox(15.0, 1.0, 5.0, 15.5, 2.0, 6.0, 2.0, expandedXY::add);
        check(expandedXY.contains("a") && expandedXY.contains("b") && expandedXY.contains("c") && expandedXY.size() == 3,
            "expanded box catches both horizontal and vertical neighbor sections");

        // Huge query box -> linear scan fallback without hanging.
        Set<String> huge = new HashSet<String>();
        int visitedHuge = map.forEachInSectionRange(-100000, -100000, -100000, 100000, 100000, 100000, huge::add);
        checkEq(4, visitedHuge, "huge range scan finds all 4 sections quickly");

        // removeColumn removes all sections in (0, *, 0).
        checkEq(3, map.removeColumn(0, 0), "removeColumn(0,0) removes 3 sections");
        checkEq(1, map.size(), "1 section remains");
        check("c".equals(map.get(1, 0, 0)), "(1,0,0) survived removeColumn(0,0)");

        // Backward-shift deletion stress test against HashMap oracle.
        EntitySectionMap<Integer> em = new EntitySectionMap<Integer>(4);
        Map<Long, Integer> ref = new HashMap<Long, Integer>();
        Random rng = new Random(0xBEEF99L);
        int bad = 0;
        for (int i = 0; i < 4000; i++) {
            long k = VesselSimAccel.packSectionKey(rng.nextInt(12) - 6, rng.nextInt(6) - 3, rng.nextInt(12) - 6);
            int op = rng.nextInt(3);
            if (op == 0) {
                Integer v = Integer.valueOf(i);
                if (!java.util.Objects.equals(ref.put(Long.valueOf(k), v), em.put(k, v))) {
                    bad++;
                }
            } else if (op == 1) {
                if (!java.util.Objects.equals(ref.remove(Long.valueOf(k)), em.remove(k))) {
                    bad++;
                }
            } else {
                if (!java.util.Objects.equals(ref.get(Long.valueOf(k)), em.get(k))) {
                    bad++;
                }
            }
            if (ref.size() != em.size()) {
                bad++;
            }
        }
        checkEq(0, bad, "EntitySectionMap matches HashMap oracle over 4000 ops");

        em.onUnload();
        check(em.isEmpty(), "EntitySectionMap empty after onUnload");

        // 8-thread concurrent stress test (4 read visitors + 4 writers).
        final EntitySectionMap<Long> conc = new EntitySectionMap<Long>(8);
        final int threads = 8;
        final int readers = 4;
        final int opsPerThread = 2000;
        final CountDownLatch start = new CountDownLatch(1);
        final CountDownLatch done = new CountDownLatch(threads);
        final AtomicReference<Throwable> err = new AtomicReference<Throwable>();
        final AtomicInteger visitedTotal = new AtomicInteger(0);
        final int minXZ = -(1 << 21);
        final int maxXZ = (1 << 21) - 1;

        for (int t = 0; t < threads; t++) {
            final int tid = t;
            Thread worker = new Thread(() -> {
                Random trng = new Random(0x51A7E00L + tid);
                try {
                    start.await();
                    if (tid < readers) {
                        for (int r = 0; r < opsPerThread; r++) {
                            int mode = r & 7;
                            if (mode == 0) {
                                int cx = trng.nextInt(9) - 4;
                                int cz = trng.nextInt(9) - 4;
                                final int loX = cx - 1;
                                final int hiX = cx + 1;
                                final int loZ = cz - 1;
                                final int hiZ = cz + 1;
                                int n = conc.forEachInSectionRange(loX, -2, loZ, hiX, 2, hiZ, v -> {
                                    long kv = v.longValue();
                                    int sx = VesselSimAccel.unpackSectionX(kv);
                                    int sy = VesselSimAccel.unpackSectionY(kv);
                                    int sz = VesselSimAccel.unpackSectionZ(kv);
                                    if (sx < loX || sx > hiX || sy < -2 || sy > 2 || sz < loZ || sz > hiZ) {
                                        throw new AssertionError("out-of-range section visited: " + sx + "," + sy + "," + sz);
                                    }
                                });
                                visitedTotal.addAndGet(n);
                            } else if (mode == 1) {
                                // Linear-scan full 32-bit bounds query.
                                conc.forEachInSectionRange(
                                    Integer.MIN_VALUE, Integer.MIN_VALUE, Integer.MIN_VALUE,
                                    Integer.MAX_VALUE, Integer.MAX_VALUE, Integer.MAX_VALUE,
                                    v -> {
                                        if (v == null) {
                                            throw new AssertionError("null section value");
                                        }
                                    });
                            } else if (mode == 2) {
                                // Out-of-bounds single-section queries must never hang or wrap.
                                int c1 = conc.forEachInSectionRange(
                                    Integer.MAX_VALUE, 0, 0, Integer.MAX_VALUE, 0, 0, v -> {});
                                int c2 = conc.forEachInSectionRange(minXZ - 1, 0, 0, minXZ - 1, 0, 0, v -> {});
                                int c3 = conc.forEachInSectionRange(maxXZ + 1, 0, 0, maxXZ + 1, 0, 0, v -> {});
                                if (c1 != 0 || c2 != 0 || c3 != 0) {
                                    throw new AssertionError("out-of-bounds query visited entries");
                                }
                            } else if (mode == 3) {
                                conc.forEachInBox(-Double.MAX_VALUE, -Double.MAX_VALUE, -Double.MAX_VALUE,
                                    Double.MAX_VALUE, Double.MAX_VALUE, Double.MAX_VALUE, v -> {
                                        if (v == null) {
                                            throw new AssertionError("null section in full box");
                                        }
                                    });
                                int nanCount = conc.forEachInBox(Double.NaN, 0, 0, 16, 16, 16, v -> {});
                                if (nanCount != 0) {
                                    throw new AssertionError("NaN box visited entries: " + nanCount);
                                }
                            } else if (mode == 4) {
                                int sx = (r % 16 == 0) ? maxXZ : (trng.nextInt(10) - 5);
                                int sy = trng.nextInt(5) - 2;
                                int sz = trng.nextInt(10) - 5;
                                long k = VesselSimAccel.packSectionKey(sx, sy, sz);
                                Long got = conc.get(k);
                                if (got != null && got.longValue() != k) {
                                    throw new AssertionError("get mismatch for key " + k);
                                }
                            } else if (mode == 5) {
                                int sx = trng.nextInt(10) - 5;
                                int sy = trng.nextInt(5) - 2;
                                int sz = trng.nextInt(10) - 5;
                                conc.containsKey(VesselSimAccel.packSectionKey(sx, sy, sz));
                            } else if (mode == 6) {
                                int sz = conc.size();
                                if (sz < 0) {
                                    throw new AssertionError("negative size: " + sz);
                                }
                            } else {
                                // Nested read inside visitor.
                                conc.forEachInBox(-32.0, -32.0, -32.0, 32.0, 32.0, 32.0, v -> {
                                    Long inner = conc.get(v.longValue());
                                    if (inner == null || !inner.equals(v)) {
                                        throw new AssertionError("nested get mismatch under read lock");
                                    }
                                });
                            }
                        }
                    } else {
                        for (int r = 0; r < opsPerThread; r++) {
                            int op = trng.nextInt(100);
                            int sx = (op < 5) ? maxXZ : ((op < 10) ? minXZ : (trng.nextInt(10) - 5));
                            int sy = trng.nextInt(5) - 2;
                            int sz = trng.nextInt(10) - 5;
                            long k = VesselSimAccel.packSectionKey(sx, sy, sz);
                            if (op < 45) {
                                conc.put(k, Long.valueOf(k));
                            } else if (op < 70) {
                                conc.remove(k);
                            } else if (op < 88) {
                                Long got = conc.computeIfAbsent(k, Long::valueOf);
                                if (got.longValue() != k) {
                                    throw new AssertionError("computeIfAbsent mismatch");
                                }
                            } else if (op < 98) {
                                conc.removeColumn(sx, sz);
                                if (conc.removeColumn(minXZ - 1, sz) != 0) {
                                    throw new AssertionError("out-of-range removeColumn removed entries");
                                }
                            } else {
                                conc.clear();
                            }
                        }
                    }
                } catch (Throwable ex) {
                    err.compareAndSet(null, ex);
                } finally {
                    done.countDown();
                }
            });
            worker.setDaemon(true);
            worker.start();
        }
        start.countDown();
        check(done.await(15L, TimeUnit.SECONDS), "EntitySectionMap 8-thread stress test finished");
        check(err.get() == null, "EntitySectionMap 8-thread stress test had 0 errors: " + err.get());
        check(visitedTotal.get() >= 0, "EntitySectionMap 8-thread stress test tracked visits");
        conc.onUnload();
        check(conc.isEmpty(), "EntitySectionMap concurrent map empty after onUnload");
    }

    private static void testEntitySectionMapBoundsAndReentrantVisitor() throws Exception {
        final int minXZ = -(1 << 21);
        final int maxXZ = (1 << 21) - 1;
        final int minY = -(1 << 19);
        final int maxY = (1 << 19) - 1;

        // floorInt saturates at Integer.MIN_VALUE instead of wrapping to Integer.MAX_VALUE.
        checkEq(Integer.MIN_VALUE, VesselSimAccel.floorInt((double) Integer.MIN_VALUE), "floorInt(MIN_VALUE)");
        checkEq(Integer.MIN_VALUE, VesselSimAccel.floorInt((double) Integer.MIN_VALUE - 10.0d), "floorInt(< MIN_VALUE)");
        checkEq(Integer.MIN_VALUE, VesselSimAccel.floorInt(Double.NEGATIVE_INFINITY), "floorInt(-Inf)");
        checkEq(Integer.MAX_VALUE, VesselSimAccel.floorInt(Double.POSITIVE_INFINITY), "floorInt(+Inf)");
        checkEq(0, VesselSimAccel.floorInt(Double.NaN), "floorInt(NaN)");

        final EntitySectionMap<String> map = new EntitySectionMap<String>(8);
        map.put(0, 0, 0, "origin");
        map.put(minXZ, minY, minXZ, "minCorner");
        map.put(maxXZ, maxY, maxXZ, "maxCorner");
        map.put(minXZ, 0, 0, "minX");
        map.put(maxXZ, 0, 0, "maxX");
        map.put(0, minY, 0, "minY");
        map.put(0, maxY, 0, "maxY");
        map.put(0, 0, minXZ, "minZ");
        map.put(0, 0, maxXZ, "maxZ");

        // Run extreme-bound queries under a timeout so any infinite-loop regression fails cleanly.
        final int[] extremeCounts = new int[5];
        runWithTimeout(5000L, "extreme MAX_VALUE/MIN_VALUE single-section queries do not hang", () -> {
            extremeCounts[0] = map.forEachInSectionRange(Integer.MAX_VALUE, 0, 0, Integer.MAX_VALUE, 0, 0, s -> {});
            extremeCounts[1] = map.forEachInSectionRange(0, Integer.MAX_VALUE, 0, 0, Integer.MAX_VALUE, 0, s -> {});
            extremeCounts[2] = map.forEachInSectionRange(0, 0, Integer.MAX_VALUE, 0, 0, Integer.MAX_VALUE, s -> {});
            extremeCounts[3] = map.forEachInSectionRange(Integer.MIN_VALUE, 0, 0, Integer.MIN_VALUE, 0, 0, s -> {});
            extremeCounts[4] = map.forEachInSectionRange(
                Integer.MIN_VALUE, Integer.MIN_VALUE, Integer.MIN_VALUE,
                Integer.MIN_VALUE, Integer.MIN_VALUE, Integer.MIN_VALUE, s -> {});
        });
        for (int i = 0; i < extremeCounts.length; i++) {
            checkEq(0, extremeCounts[i], "extreme out-of-bounds query #" + i + " visits 0");
        }

        // Signed 22/20-bit wrap protection on all three axes (direct probe path).
        checkEq(0, map.forEachInSectionRange(minXZ - 1, 0, 0, minXZ - 1, 0, 0, s -> {}), "X=minXZ-1 does not wrap to maxX");
        checkEq(0, map.forEachInSectionRange(maxXZ + 1, 0, 0, maxXZ + 1, 0, 0, s -> {}), "X=maxXZ+1 does not wrap to minX");
        checkEq(0, map.forEachInSectionRange(0, minY - 1, 0, 0, minY - 1, 0, s -> {}), "Y=minY-1 does not wrap to maxY");
        checkEq(0, map.forEachInSectionRange(0, maxY + 1, 0, 0, maxY + 1, 0, s -> {}), "Y=maxY+1 does not wrap to minY");
        checkEq(0, map.forEachInSectionRange(0, 0, minXZ - 1, 0, 0, minXZ - 1, s -> {}), "Z=minXZ-1 does not wrap to maxZ");
        checkEq(0, map.forEachInSectionRange(0, 0, maxXZ + 1, 0, 0, maxXZ + 1, s -> {}), "Z=maxXZ+1 does not wrap to minZ");

        Set<String> edgeLow = new HashSet<String>();
        checkEq(1, map.forEachInSectionRange(minXZ - 1, 0, 0, minXZ, 0, 0, edgeLow::add), "straddling minXZ visits 1");
        check(edgeLow.contains("minX") && !edgeLow.contains("maxX"), "straddling minXZ excludes wrapped maxX");
        Set<String> edgeHigh = new HashSet<String>();
        checkEq(1, map.forEachInSectionRange(maxXZ, 0, 0, maxXZ + 1, 0, 0, edgeHigh::add), "straddling maxXZ visits 1");
        check(edgeHigh.contains("maxX") && !edgeHigh.contains("minX"), "straddling maxXZ excludes wrapped minX");

        // Full 32-bit int span visits all 9 sections without overflow.
        Set<String> all = new HashSet<String>();
        int allCount = map.forEachInSectionRange(
            Integer.MIN_VALUE, Integer.MIN_VALUE, Integer.MIN_VALUE,
            Integer.MAX_VALUE, Integer.MAX_VALUE, Integer.MAX_VALUE, all::add);
        checkEq(9, allCount, "full 32-bit section range visits all 9 sections");

        // forEachInBox extreme double, infinity, NaN, negative expand, and wrap-boundary checks.
        checkEq(9, map.forEachInBox(-Double.MAX_VALUE, -Double.MAX_VALUE, -Double.MAX_VALUE,
            Double.MAX_VALUE, Double.MAX_VALUE, Double.MAX_VALUE, s -> {}), "forEachInBox +/-MAX_VALUE visits all 9");
        checkEq(9, map.forEachInBox(Double.NEGATIVE_INFINITY, Double.NEGATIVE_INFINITY, Double.NEGATIVE_INFINITY,
            Double.POSITIVE_INFINITY, Double.POSITIVE_INFINITY, Double.POSITIVE_INFINITY, s -> {}),
            "forEachInBox -Inf..+Inf visits all 9");
        checkEq(0, map.forEachInBox(-1e30, 0, 0, -1e20, 16, 16, s -> {}), "forEachInBox far negative visits 0");
        checkEq(0, map.forEachInBox(1e20, 0, 0, 1e30, 16, 16, s -> {}), "forEachInBox far positive visits 0");
        double belowMinBlock = (double) minXZ * 16.0d - 1.0d;
        double aboveMaxBlock = (double) (maxXZ + 1) * 16.0d;
        checkEq(0, map.forEachInBox(belowMinBlock, 0, 0, belowMinBlock, 0, 0, s -> {}),
            "forEachInBox block just below minXZ does not wrap");
        checkEq(0, map.forEachInBox(aboveMaxBlock, 0, 0, aboveMaxBlock, 0, 0, s -> {}),
            "forEachInBox block just above maxXZ does not wrap");
        checkEq(0, map.forEachInBox(Double.NaN, 0, 0, 16, 16, 16, s -> {}), "forEachInBox NaN minX visits 0");
        checkEq(0, map.forEachInBox(0, 0, 0, 16, Double.NaN, 16, s -> {}), "forEachInBox NaN maxY visits 0");
        checkEq(0, map.forEachInBox(0, 0, 0, 16, 16, 16, Double.NaN, s -> {}), "forEachInBox NaN expand visits 0");
        checkEq(0, map.forEachInBox(0, 0, 0, 10, 10, 10, -20.0, s -> {}), "forEachInBox inverted expand visits 0");
        expectThrows(NullPointerException.class, "forEachInBox null consumer on NaN box", () ->
            map.forEachInBox(Double.NaN, 0, 0, 1, 1, 1, null));

        // removeColumn never wraps out-of-range coordinates.
        checkEq(0, map.removeColumn(minXZ - 1, 0), "removeColumn(minXZ-1, 0) removes 0");
        checkEq(0, map.removeColumn(maxXZ + 1, 0), "removeColumn(maxXZ+1, 0) removes 0");
        checkEq(0, map.removeColumn(0, minXZ - 1), "removeColumn(0, minXZ-1) removes 0");
        checkEq(0, map.removeColumn(0, maxXZ + 1), "removeColumn(0, maxXZ+1) removes 0");
        checkEq(0, map.removeColumn(Integer.MIN_VALUE, Integer.MAX_VALUE), "removeColumn(MIN, MAX) removes 0");
        checkEq(9, map.size(), "removeColumn out-of-range left all 9 sections intact");

        // Reentrant visitor mutations must throw IllegalStateException on both direct and scan paths.
        final long originKey = VesselSimAccel.packSectionKey(0, 0, 0);
        final long absentKey = VesselSimAccel.packSectionKey(77, 0, 77);
        final Runnable[] mutations = {
            () -> map.put(0, 0, 0, "mut"),
            () -> map.put(1, 0, 0, "mut"),
            () -> map.remove(0, 0, 0),
            () -> map.computeIfAbsent(originKey, k -> "mut"),
            () -> map.computeIfAbsent(absentKey, k -> "mut"),
            () -> map.removeColumn(0, 0),
            () -> map.removeColumn(minXZ - 1, 0),
            map::clear,
            map::onUnload,
        };
        final String[] names = {
            "put(existing)", "put(new)", "remove", "computeIfAbsent(present)",
            "computeIfAbsent(absent)", "removeColumn(in-range)", "removeColumn(out-of-range)",
            "clear", "onUnload",
        };
        for (int i = 0; i < mutations.length; i++) {
            final Runnable mut = mutations[i];
            final String name = names[i];
            final AtomicReference<Throwable> directThrown = new AtomicReference<Throwable>();
            runWithTimeout(5000L, "direct visitor " + name + " does not deadlock", () -> {
                try {
                    map.forEachInSectionRange(0, 0, 0, 0, 0, 0, s -> mut.run());
                } catch (IllegalStateException ex) {
                    directThrown.set(ex);
                }
            });
            check(directThrown.get() instanceof IllegalStateException,
                "direct visitor " + name + " throws IllegalStateException");

            final AtomicReference<Throwable> scanThrown = new AtomicReference<Throwable>();
            runWithTimeout(5000L, "scan visitor " + name + " does not deadlock", () -> {
                try {
                    map.forEachInSectionRange(-100000, -100000, -100000, 100000, 100000, 100000, s -> mut.run());
                } catch (IllegalStateException ex) {
                    scanThrown.set(ex);
                }
            });
            check(scanThrown.get() instanceof IllegalStateException,
                "scan visitor " + name + " throws IllegalStateException");
        }

        // Nested reads inside a visitor succeed, and the map stays writable after failed mutations.
        final AtomicInteger nestedHits = new AtomicInteger(0);
        map.forEachInBox(0.0, 0.0, 0.0, 1.0, 1.0, 1.0, s -> {
            if ("origin".equals(map.get(0, 0, 0)) && map.containsKey(originKey) && map.size() == 9 && !map.isEmpty()) {
                nestedHits.addAndGet(map.forEachInSectionRange(0, 0, 0, 0, 0, 0, inner -> {}));
            }
        });
        checkEq(1, nestedHits.get(), "nested read operations succeed inside visitor");
        checkEq(9, map.size(), "map untouched after rejected visitor mutations");
        map.put(5, 5, 5, "after");
        check("after".equals(map.remove(5, 5, 5)), "read lock released cleanly after visitor IllegalStateException");
    }

    private static void runWithTimeout(long timeoutMs, String label, Runnable action) throws InterruptedException {
        final AtomicReference<Throwable> err = new AtomicReference<Throwable>();
        Thread t = new Thread(() -> {
            try {
                action.run();
            } catch (Throwable ex) {
                err.set(ex);
            }
        });
        t.setDaemon(true);
        t.start();
        t.join(timeoutMs);
        if (t.isAlive()) {
            failed++;
            System.err.println("FAIL: timed out (" + timeoutMs + "ms): " + label);
            return;
        }
        if (err.get() != null) {
            failed++;
            System.err.println("FAIL: unexpected error in " + label + ": " + err.get());
            return;
        }
        passed++;
    }

    /** Fake {@code LightLayer} enum for {@link VesselLightEngine.LevelLightEngineBridge} tests. */
    public enum FakeLightLayer {
        SKY,
        BLOCK
    }

    /** Fake {@code BlockPos} for {@link VesselLightEngine.LevelLightEngineBridge} tests. */
    public static final class FakeBlockPos {
        private final int x;
        private final int y;
        private final int z;
        volatile Runnable onGetX;

        public FakeBlockPos(int x, int y, int z) {
            this.x = x;
            this.y = y;
            this.z = z;
        }

        public int gx() {
            Runnable hook = onGetX;
            if (hook != null) {
                hook.run();
            }
            return x;
        }
        public int gy() { return y; }
        public int gz() { return z; }
        public long packed() { return WorldEventGate.packBlockPos(x, y, z); }
    }

    /** Fake {@code SectionPos} for {@link VesselLightEngine.LevelLightEngineBridge} tests. */
    public static final class FakeSectionPos {
        final long key;

        private FakeSectionPos(int sx, int sy, int sz) {
            this.key = VesselSimAccel.packSectionKey(sx, sy, sz);
        }

        public static FakeSectionPos make(int sx, int sy, int sz) {
            return new FakeSectionPos(sx, sy, sz);
        }
    }

    /** Fake {@code LayerLightEventListener} returning {@link FakeDataLayer} per section. */
    public static final class FakeLayerListener {
        final Map<Long, FakeDataLayer> layers = new HashMap<Long, FakeDataLayer>();

        public FakeDataLayer layerFor(FakeSectionPos pos) {
            return layers.get(Long.valueOf(pos.key));
        }
    }

    /** Fake {@code LevelLightEngine} with synthetic renamed methods. */
    public static final class FakeLevelLightEngine {
        final FakeLayerListener sky = new FakeLayerListener();
        final FakeLayerListener block = new FakeLayerListener();
        final List<String> checkedCoords = new ArrayList<String>();
        int vanillaRunCalls;
        int vanillaCheckCalls;
        int vanillaRunReturn = 7;
        int failCheckAfter = -1;
        volatile Runnable onMarkBlock;

        public int runUpdates() {
            vanillaRunCalls++;
            return vanillaRunReturn;
        }

        public void markBlock(FakeBlockPos pos) {
            if (pos != null) {
                Runnable hook = onMarkBlock;
                if (hook != null) {
                    hook.run();
                }
                if (failCheckAfter >= 0 && vanillaCheckCalls >= failCheckAfter) {
                    throw new IllegalStateException("injected vanilla check error");
                }
                vanillaCheckCalls++;
                checkedCoords.add(pos.gx() + "," + pos.gy() + "," + pos.gz());
            }
        }

        public FakeLayerListener listenerFor(FakeLightLayer layer) {
            return layer == FakeLightLayer.SKY ? sky : block;
        }
    }

    private static void testLevelLightEngineBridgeModernAndLegacy() {
        ClassLoader cl = VesselLightSimTest.class.getClassLoader();
        HostDiagRing diag = new HostDiagRing();
        FakeLevelLightEngine fakeLle = new FakeLevelLightEngine();
        FakeBlockPos pos = new FakeBlockPos(8, 64, 8);
        VesselLightEngine engine = VesselLightEngine.forVersion(SymbolTable.MC_1_21_1);

        // 1. Identity table on 26.1.2 without Minecraft classes fails open strictly.
        VesselLightEngine.LevelLightEngineBridge unbound =
            VesselLightEngine.LevelLightEngineBridge.bind(
                SymbolTable.identity(SymbolTable.MC_26_1_2), cl, diag);
        check(!unbound.isBound(), "unbound bridge reports isBound=false");
        check(!unbound.isBlockPosBound(), "unbound bridge reports isBlockPosBound=false");
        check(!unbound.isLayerLookupBound(), "unbound bridge reports isLayerLookupBound=false");
        check(!unbound.checkBlock(fakeLle, pos), "unbound checkBlock(Object) fails open");
        check(!unbound.checkBlock(fakeLle, 8, 64, 8), "unbound checkBlock(int) fails open");
        checkEq(-1, unbound.runLightUpdates(fakeLle), "unbound runLightUpdates returns -1");
        checkEq(-1, unbound.readNibble(fakeLle, false, 8, 64, 8), "unbound readNibble returns -1");
        check(!unbound.writeNibble(fakeLle, false, 8, 64, 8, 12), "unbound writeNibble fails open");
        checkEq(-1, unbound.invokeVanillaRunLightUpdates(fakeLle), "unbound invokeVanillaRun returns -1");
        check(!unbound.invokeVanillaCheckBlock(fakeLle, pos), "unbound invokeVanillaCheck returns false");

        // 2. Partial mapping (missing checkBlock) stays unbound and fails open.
        String nLle = FakeLevelLightEngine.class.getName().replace('.', '/');
        String nLst = FakeLayerListener.class.getName().replace('.', '/');
        String nLl = FakeLightLayer.class.getName().replace('.', '/');
        String nBp = FakeBlockPos.class.getName().replace('.', '/');
        String nSp = FakeSectionPos.class.getName().replace('.', '/');
        String nDl = FakeDataLayer.class.getName().replace('.', '/');
        String cLle = VesselLightEngine.LevelLightEngineBridge.CLS_LEVEL_LIGHT_ENGINE;
        String cLst = VesselLightEngine.LevelLightEngineBridge.CLS_LAYER_LIGHT_EVENT_LISTENER;
        String cLl = VesselLightEngine.LevelLightEngineBridge.CLS_LIGHT_LAYER;
        String cBp = VesselLightEngine.LevelLightEngineBridge.CLS_BLOCK_POS;
        String cSp = VesselLightEngine.LevelLightEngineBridge.CLS_SECTION_POS;
        String cDl = DataLayerAdapter.CLS_DATA_LAYER;

        SymbolTable partialSym = buildSyntheticSymbolTable(SymbolTable.MC_1_21_1, new String[][]{
            {"C\t" + cLle, nLle, ""},
            {"M\t" + cLle + "\trunLightUpdates\t()I", "runUpdates", "()I"},
            {"C\t" + cDl, nDl, ""},
            {"F\t" + cDl + "\tdata", "data", "[B"},
        });
        VesselLightEngine.LevelLightEngineBridge partial =
            VesselLightEngine.LevelLightEngineBridge.bind(partialSym, cl, diag);
        check(!partial.isBound(), "partial bridge without checkBlock is unbound");
        checkEq(-1, partial.runLightUpdates(fakeLle), "partial bridge runLightUpdates returns -1");

        // 3. Full synthetic 1.21.1 mapping via SymbolTable (renamed methods).
        SymbolTable fullSym = buildSyntheticSymbolTable(SymbolTable.MC_1_21_1, new String[][]{
            {"C\t" + cLle, nLle, ""},
            {"C\t" + cLst, nLst, ""},
            {"C\t" + cLl, nLl, ""},
            {"C\t" + cBp, nBp, ""},
            {"C\t" + cSp, nSp, ""},
            {"C\t" + cDl, nDl, ""},
            {"M\t" + cLle + "\trunLightUpdates\t()I", "runUpdates", "()I"},
            {"M\t" + cLle + "\tcheckBlock\t(L" + cBp + ";)V", "markBlock", "(L" + nBp + ";)V"},
            {"M\t" + cLle + "\tgetLayerListener\t(L" + cLl + ";)L" + cLst + ";",
                "listenerFor", "(L" + nLl + ";)L" + nLst + ";"},
            {"M\t" + cLst + "\tgetDataLayerData\t(L" + cSp + ";)L" + cDl + ";",
                "layerFor", "(L" + nSp + ";)L" + nDl + ";"},
            {"M\t" + cSp + "\tof\t(III)L" + cSp + ";", "make", "(III)L" + nSp + ";"},
            {"M\t" + cBp + "\t<init>\t(III)V", "<init>", "(III)V"},
            {"M\t" + cBp + "\tgetX\t()I", "gx", "()I"},
            {"M\t" + cBp + "\tgetY\t()I", "gy", "()I"},
            {"M\t" + cBp + "\tgetZ\t()I", "gz", "()I"},
            {"M\t" + cBp + "\tasLong\t()J", "packed", "()J"},
            {"F\t" + cDl + "\tdata", "data", "[B"},
            {"F\t" + cDl + "\tdefaultValue", "defaultValue", "I"},
            {"M\t" + cDl + "\tgetData\t()[B", "getData", "()[B"},
            {"M\t" + cDl + "\tisEmpty\t()Z", "isEmpty", "()Z"},
            {"M\t" + cDl + "\tisDefinitelyHomogenous\t()Z", "isDefinitelyHomogenous", "()Z"},
            {"M\t" + cDl + "\tfill\t(I)V", "fill", "(I)V"},
            {"M\t" + cDl + "\tget\t(III)I", "get", "(III)I"},
            {"M\t" + cDl + "\tset\t(IIII)V", "set", "(IIII)V"},
        });

        VesselLightEngine.LevelLightEngineBridge bridge =
            VesselLightEngine.LevelLightEngineBridge.bind(fullSym, cl, 4, diag);
        check(bridge.isBound(), "full 1.21.1 bridge bound");
        check(bridge.isModern(), "full 1.21.1 bridge isModern");
        check(bridge.isBlockPosBound(), "full 1.21.1 bridge BlockPos bound");
        check(bridge.isLayerLookupBound(), "full 1.21.1 bridge layer lookup bound");

        // Missing engine or section store fails open.
        checkEq(-1, bridge.runLightUpdates(fakeLle), "runLightUpdates without engine/store returns -1");
        check(!bridge.checkBlock(fakeLle, pos), "checkBlock without engine/store fails open");
        bridge.setEngine(engine);
        checkEq(-1, bridge.runLightUpdates(fakeLle), "runLightUpdates without store returns -1");
        check(!bridge.checkBlock(fakeLle, pos), "checkBlock without store fails open");
        checkEq(-1, bridge.runLightUpdates(fakeLle), "runLightUpdates drains pre-attach vanilla fallback");

        // Populate section (0, 4, 0) block & sky layers as homogenous DataLayers.
        long secKey = VesselSimAccel.packSectionKey(0, 4, 0);
        FakeDataLayer blkLayer = new FakeDataLayer(0);
        FakeDataLayer skyLayer = new FakeDataLayer(15);
        fakeLle.block.layers.put(Long.valueOf(secKey), blkLayer);
        fakeLle.sky.layers.put(Long.valueOf(secKey), skyLayer);

        final int[] torchEmission = {14};
        final AtomicInteger dirtyCalls = new AtomicInteger();
        final boolean[] throwOnRead = {false};
        SectionLightStore liveStore = bridge.createDataLayerStore(fakeLle, new VesselLightEngine.BlockLightOracle() {
            @Override
            public int getBlockEmission(int wx, int wy, int wz) {
                if (throwOnRead[0]) {
                    throw new IllegalStateException("injected store error");
                }
                return (wx == 8 && wy == 64 && wz == 8) ? torchEmission[0] : 0;
            }

            @Override
            public int getBlockOpacity(int wx, int wy, int wz) {
                return 0;
            }

            @Override
            public void markSectionDirty(boolean isSky, int sx, int sy, int sz) {
                dirtyCalls.incrementAndGet();
            }
        });
        check(liveStore != null, "createDataLayerStore succeeds when layer lookup bound");
        bridge.setSectionStore(liveStore);

        // Queue torch via checkBlock(BlockPos) and drain via runLightUpdates.
        check(bridge.checkBlock(fakeLle, pos), "checkBlock queues BlockPos");
        checkEq(1, bridge.pendingCount(), "pendingCount is 1");
        checkEq(1, bridge.runLightUpdates(fakeLle), "runLightUpdates processes 1 update");
        checkEq(0, bridge.pendingCount(), "pendingCount drained to 0");
        checkEq(1L, bridge.handledUpdates(), "handledUpdates is 1");
        check(dirtyCalls.get() > 0, "markSectionDirty notified");
        check(blkLayer.data != null, "torch propagation materialized DataLayer");
        checkEq(14, blkLayer.get(8, 0, 8), "torch center nibble is 14");
        checkEq(13, blkLayer.get(9, 0, 8), "torch +X nibble is 13");
        checkEq(13, blkLayer.get(7, 0, 8), "torch -X nibble is 13");
        checkEq(13, blkLayer.get(8, 0, 9), "torch +Z nibble is 13");
        checkEq(13, blkLayer.get(8, 1, 8), "torch +Y nibble is 13");
        checkEq(14, bridge.readNibble(fakeLle, false, 8, 64, 8), "readNibble matches 14");
        checkEq(15, bridge.readNibble(fakeLle, true, 8, 64, 8), "sky readNibble matches 15");
        checkEq(0, bridge.runLightUpdates(fakeLle), "empty queue runLightUpdates returns 0");

        // Bit-exact nibble write on adjacent even/odd x sharing one byte (x=2 low, x=3 high).
        check(bridge.writeNibble(fakeLle, false, 2, 65, 4, 5), "write even nibble 5");
        check(bridge.writeNibble(fakeLle, false, 3, 65, 4, 11), "write odd nibble 11");
        checkEq(5, blkLayer.get(2, 1, 4), "even nibble stayed 5");
        checkEq(11, blkLayer.get(3, 1, 4), "odd nibble is 11");
        int byteIdx = VesselLightEngine.nibbleIndex(2, 1, 4) >>> 1;
        checkEq((11 << 4) | 5, blkLayer.data[byteIdx] & 0xFF, "packed nibble byte is bit-exact");
        // Clamping checks.
        check(bridge.writeNibble(fakeLle, false, 2, 65, 4, 99), "write clamps >15");
        checkEq(15, bridge.readNibble(fakeLle, false, 2, 65, 4), "clamped to 15");
        check(bridge.writeNibble(fakeLle, false, 2, 65, 4, -5), "write clamps <0");
        checkEq(0, bridge.readNibble(fakeLle, false, 2, 65, 4), "clamped to 0");
        checkEq(11, bridge.readNibble(fakeLle, false, 3, 65, 4), "sibling nibble unaffected by clamp");

        // Budget draining up to pending capacity bound (maxPending=4).
        check(bridge.checkBlock(fakeLle, 1, 64, 1), "queue 1/4");
        check(bridge.checkBlock(fakeLle, 2, 64, 1), "queue 2/4");
        check(bridge.checkBlock(fakeLle, 3, 64, 1), "queue 3/4");
        check(bridge.checkBlock(fakeLle, 4, 64, 1), "queue 4/4");
        checkEq(4, bridge.pendingCount(), "pendingCount at capacity 4");
        checkEq(2, bridge.runLightUpdates(fakeLle, 2), "budget 2 drains 2");
        checkEq(2, bridge.pendingCount(), "pendingCount 2 remaining");
        checkEq(2, bridge.runLightUpdates(fakeLle, 10), "remaining 2 drained");

        // Overflow hands off queued batch to vanilla and signals -1 so vanilla drains all items.
        int checksBeforeOverflow = fakeLle.vanillaCheckCalls;
        check(bridge.checkBlock(fakeLle, 1, 64, 1), "overflow queue 1/4");
        check(bridge.checkBlock(fakeLle, 2, 64, 1), "overflow queue 2/4");
        check(bridge.checkBlock(fakeLle, 3, 64, 1), "overflow queue 3/4");
        check(bridge.checkBlock(fakeLle, 4, 64, 1), "overflow queue 4/4");
        check(!bridge.checkBlock(fakeLle, 5, 64, 1), "queue 5/4 fails open when full");
        checkEq(0, bridge.pendingCount(), "overflow handed off queued batch to vanilla");
        checkEq(checksBeforeOverflow + 4, fakeLle.vanillaCheckCalls, "all 4 queued positions forwarded");
        checkEq(-1, bridge.runLightUpdates(fakeLle, 10), "runLightUpdates signals -1 after overflow");
        checkEq(0, bridge.runLightUpdates(fakeLle, 10), "subsequent empty runLightUpdates returns 0");

        // Mismatched instance fails open.
        check(!bridge.checkBlock("not-a-light-engine", pos), "wrong lle class checkBlock fails open");
        check(!bridge.checkBlock(fakeLle, "not-a-block-pos"), "wrong pos class checkBlock fails open");
        checkEq(-1, bridge.runLightUpdates("not-a-light-engine"), "wrong lle class runLightUpdates fails open");

        // Direct vanilla handle invocations.
        checkEq(7, bridge.invokeVanillaRunLightUpdates(fakeLle), "invokeVanillaRunLightUpdates delegates");
        checkEq(1, fakeLle.vanillaRunCalls, "vanilla run called once");
        int checksBeforeDirect = fakeLle.vanillaCheckCalls;
        check(bridge.invokeVanillaCheckBlock(fakeLle, pos), "invokeVanillaCheckBlock(Object) delegates");
        check(bridge.invokeVanillaCheckBlock(fakeLle, 1, 2, 3), "invokeVanillaCheckBlock(int) delegates");
        checkEq(checksBeforeDirect + 2, fakeLle.vanillaCheckCalls, "vanilla check called twice");

        // Throwing store records error, hands off failed coordinate to vanilla, and returns -1.
        int checksBeforeThrow = fakeLle.vanillaCheckCalls;
        throwOnRead[0] = true;
        check(bridge.checkBlock(fakeLle, 8, 64, 8), "queue before throwing store");
        checkEq(-1, bridge.runLightUpdates(fakeLle), "throwing store fails open with -1");
        checkEq(0, bridge.pendingCount(), "failed coordinate handed off to vanilla");
        checkEq(checksBeforeThrow + 1, fakeLle.vanillaCheckCalls, "failed coordinate forwarded once");
        check(bridge.errorCount() >= 1L && bridge.lastError() != null, "store error recorded");
        throwOnRead[0] = false;

        // Disable clears pending and fails open.
        check(bridge.checkBlock(fakeLle, 8, 64, 8), "queue before disable");
        bridge.setEnabled(false);
        checkEq(0, bridge.pendingCount(), "disable clears pending");
        check(!bridge.checkBlock(fakeLle, 8, 64, 8), "disabled checkBlock fails open");
        checkEq(-1, bridge.runLightUpdates(fakeLle), "disabled runLightUpdates returns -1");
        bridge.setEnabled(true);

        // Close disables permanently.
        bridge.close();
        check(!bridge.isEnabled(), "closed bridge is not enabled");
        bridge.setEnabled(true);
        check(!bridge.isEnabled(), "closed bridge cannot be re-enabled");
        checkEq(-1, bridge.runLightUpdates(fakeLle), "closed runLightUpdates returns -1");

        // 4. Legacy 1.7.10 bridge binds DataLayerAdapter.bind17 and fails open on LevelLightEngine.
        String nNib = FakeNibbleArray.class.getName().replace('.', '/');
        SymbolTable sym17 = buildSyntheticSymbolTable(SymbolTable.MC_1_7_10, new String[][]{
            {"C\t" + DataLayerAdapter.CLS_NIBBLE_ARRAY, nNib, ""},
            {"F\t" + DataLayerAdapter.CLS_NIBBLE_ARRAY + "\tdata", "data", "[B"},
        });
        VesselLightEngine.LevelLightEngineBridge b17 =
            VesselLightEngine.LevelLightEngineBridge.bind(sym17, cl, diag);
        check(!b17.isModern(), "1.7.10 bridge isModern=false");
        check(!b17.isBound(), "1.7.10 bridge LevelLightEngine unbound");
        check(b17.isDataLayerBound(), "1.7.10 bridge NibbleArray bound via bind17");
        checkEq(-1, b17.runLightUpdates(fakeLle), "1.7.10 runLightUpdates fails open");
        FakeNibbleArray nib = new FakeNibbleArray();
        check(b17.writeLayerNibble(nib, 4, 5, 6, 12), "1.7.10 writeLayerNibble succeeds");
        check(b17.writeLayerNibble(nib, 5, 5, 6, 3), "1.7.10 writeLayerNibble odd nibble succeeds");
        checkEq(12, b17.readLayerNibble(nib, 4, 5, 6), "1.7.10 readLayerNibble even=12");
        checkEq(3, b17.readLayerNibble(nib, 5, 5, 6), "1.7.10 readLayerNibble odd=3");
        b17.close();
    }

    private static void testLevelLightEngineBridgeFallbackAndRetention() {
        ClassLoader cl = VesselLightSimTest.class.getClassLoader();
        String nLle = FakeLevelLightEngine.class.getName().replace('.', '/');
        String nBp = FakeBlockPos.class.getName().replace('.', '/');
        String nDl = FakeDataLayer.class.getName().replace('.', '/');
        String cLle = VesselLightEngine.LevelLightEngineBridge.CLS_LEVEL_LIGHT_ENGINE;
        String cBp = VesselLightEngine.LevelLightEngineBridge.CLS_BLOCK_POS;
        String cDl = DataLayerAdapter.CLS_DATA_LAYER;

        SymbolTable withCtor = buildSyntheticSymbolTable(SymbolTable.MC_1_21_1, new String[][]{
            {"C\t" + cLle, nLle, ""},
            {"C\t" + cBp, nBp, ""},
            {"C\t" + cDl, nDl, ""},
            {"M\t" + cLle + "\trunLightUpdates\t()I", "runUpdates", "()I"},
            {"M\t" + cLle + "\tcheckBlock\t(L" + cBp + ";)V", "markBlock", "(L" + nBp + ";)V"},
            {"M\t" + cBp + "\t<init>\t(III)V", "<init>", "(III)V"},
            {"M\t" + cBp + "\tgetX\t()I", "gx", "()I"},
            {"M\t" + cBp + "\tgetY\t()I", "gy", "()I"},
            {"M\t" + cBp + "\tgetZ\t()I", "gz", "()I"},
            {"F\t" + cDl + "\tdata", "data", "[B"},
        });
        SymbolTable withoutCtor = buildSyntheticSymbolTable(SymbolTable.MC_1_21_1, new String[][]{
            {"C\t" + cLle, nLle, ""},
            {"C\t" + cDl, nDl, ""},
            {"M\t" + cLle + "\trunLightUpdates\t()I", "runUpdates", "()I"},
            {"M\t" + cLle + "\tcheckBlock\t(L" + cBp + ";)V", "markBlock", "(L" + nBp + ";)V"},
            {"F\t" + cDl + "\tdata", "data", "[B"},
        });

        final class ToggleStore implements SectionLightStore {
            final TestLightStore delegate = new TestLightStore(-1, 5, false);
            int failAtX = Integer.MIN_VALUE;
            boolean failAll;
            ToggleStore() { delegate.loadChunk(0, 0); }
            @Override public byte[] getLightArray(boolean isSky, int sx, int sy, int sz) {
                return delegate.getLightArray(isSky, sx, sy, sz);
            }
            @Override public int getUniformLight(boolean isSky, int sx, int sy, int sz) {
                return delegate.getUniformLight(isSky, sx, sy, sz);
            }
            @Override public byte[] getOrCreateLightArray(boolean isSky, int sx, int sy, int sz, int fillLevel) {
                return delegate.getOrCreateLightArray(isSky, sx, sy, sz, fillLevel);
            }
            @Override public void setUniformLight(boolean isSky, int sx, int sy, int sz, int level) {
                delegate.setUniformLight(isSky, sx, sy, sz, level);
            }
            @Override public boolean isSectionEmpty(int sx, int sy, int sz) {
                return delegate.isSectionEmpty(sx, sy, sz);
            }
            @Override public int getBlockEmission(int wx, int wy, int wz) {
                if (failAll || wx == failAtX) {
                    throw new IllegalStateException("injected failure at x=" + wx);
                }
                return delegate.getBlockEmission(wx, wy, wz);
            }
            @Override public int getBlockOpacity(int wx, int wy, int wz) {
                return delegate.getBlockOpacity(wx, wy, wz);
            }
        }

        // 1. maxPending=1 overflow hands off A to vanilla, keeps C in fallback order, and signals -1.
        VesselLightEngine engine = new VesselLightEngine(0, 4);
        ToggleStore store = new ToggleStore();
        FakeLevelLightEngine lle = new FakeLevelLightEngine();
        VesselLightEngine.LevelLightEngineBridge b1 =
            VesselLightEngine.LevelLightEngineBridge.bind(withCtor, cl, 1, null);
        b1.setSkyLightEnabled(false);
        b1.attach(engine, store);
        check(b1.checkBlock(lle, 1, 64, 1), "maxPending=1 accepts A");
        check(!b1.checkBlock(lle, 2, 64, 1), "maxPending=1 fails open on B");
        lle.markBlock(new FakeBlockPos(2, 64, 1));
        check(!b1.checkBlock(lle, 3, 64, 1), "C stays in vanilla fallback until drain");
        lle.markBlock(new FakeBlockPos(3, 64, 1));
        checkEq(0, b1.pendingCount(), "A was handed off to vanilla on overflow");
        checkEq(3, lle.checkedCoords.size(), "vanilla received A, B, C");
        check("1,64,1".equals(lle.checkedCoords.get(0))
            && "2,64,1".equals(lle.checkedCoords.get(1))
            && "3,64,1".equals(lle.checkedCoords.get(2)),
            "vanilla received A, B, C in FIFO order: " + lle.checkedCoords);
        checkEq(-1, b1.runLightUpdates(lle), "runLightUpdates returns -1 so vanilla drains A, B, C");
        lle.runUpdates();
        checkEq(0, b1.runLightUpdates(lle), "next runLightUpdates returns 0 once vanilla drained");
        check(b1.checkBlock(lle, 4, 64, 1), "bridge accepts D again after vanilla drain");
        checkEq(1, b1.runLightUpdates(lle), "bridge drains D cleanly");

        // 2. Overflow when BlockPos ctor is missing retains A, drains A, then still returns -1 for B.
        FakeLevelLightEngine lleNoCtor = new FakeLevelLightEngine();
        VesselLightEngine.LevelLightEngineBridge bNoCtor =
            VesselLightEngine.LevelLightEngineBridge.bind(withoutCtor, cl, 1, null);
        bNoCtor.setSkyLightEnabled(false);
        bNoCtor.attach(engine, store);
        check(bNoCtor.checkBlock(lleNoCtor, 1, 64, 1), "no-ctor accepts A");
        check(!bNoCtor.checkBlock(lleNoCtor, 2, 64, 1), "no-ctor fails open on B");
        lleNoCtor.markBlock(new FakeBlockPos(2, 64, 1));
        checkEq(1, bNoCtor.pendingCount(), "A retained in bridge when BlockPos ctor absent");
        long handledBefore = bNoCtor.handledUpdates();
        checkEq(-1, bNoCtor.runLightUpdates(lleNoCtor), "drains A then returns -1 so vanilla drains B");
        checkEq(handledBefore + 1L, bNoCtor.handledUpdates(), "A was processed by bridge before -1");
        checkEq(0, bNoCtor.pendingCount(), "A removed after processing");
        checkEq(0, bNoCtor.runLightUpdates(lleNoCtor), "subsequent drain returns 0");

        // 3. Throwing store on A forwards both A and B to vanilla without losing either.
        FakeLevelLightEngine lleThrow = new FakeLevelLightEngine();
        VesselLightEngine.LevelLightEngineBridge bThrow =
            VesselLightEngine.LevelLightEngineBridge.bind(withCtor, cl, 4, null);
        bThrow.setSkyLightEnabled(false);
        bThrow.attach(engine, store);
        store.failAll = true;
        check(bThrow.checkBlock(lleThrow, 1, 64, 1), "queue A before throw");
        check(bThrow.checkBlock(lleThrow, 2, 64, 1), "queue B before throw");
        checkEq(-1, bThrow.runLightUpdates(lleThrow), "throw on A returns -1");
        checkEq(0, bThrow.pendingCount(), "both A and B handed off to vanilla");
        checkEq(2, lleThrow.checkedCoords.size(), "vanilla received both A and B");
        check("1,64,1".equals(lleThrow.checkedCoords.get(0))
            && "2,64,1".equals(lleThrow.checkedCoords.get(1)),
            "vanilla received A then B on store throw");
        store.failAll = false;

        // 4. Throwing store on B after A succeeds commits A and forwards only B.
        lleThrow.checkedCoords.clear();
        lleThrow.vanillaCheckCalls = 0;
        store.failAtX = 10;
        long beforePartial = bThrow.handledUpdates();
        check(bThrow.checkBlock(lleThrow, 1, 64, 1), "queue A (succeeds)");
        check(bThrow.checkBlock(lleThrow, 10, 64, 1), "queue B (throws)");
        checkEq(-1, bThrow.runLightUpdates(lleThrow), "throw on B returns -1");
        checkEq(beforePartial + 1L, bThrow.handledUpdates(), "A counted as handled");
        checkEq(0, bThrow.pendingCount(), "B handed off to vanilla");
        checkEq(1, lleThrow.checkedCoords.size(), "only B forwarded to vanilla");
        check("10,64,1".equals(lleThrow.checkedCoords.get(0)), "forwarded coordinate is B");
        store.failAtX = Integer.MIN_VALUE;

        // 5. Throwing store when vanilla handoff cannot construct BlockPos retains A and B for retry.
        VesselLightEngine.LevelLightEngineBridge bRetain =
            VesselLightEngine.LevelLightEngineBridge.bind(withoutCtor, cl, 4, null);
        bRetain.setSkyLightEnabled(false);
        bRetain.attach(engine, store);
        store.failAll = true;
        check(bRetain.checkBlock(lleNoCtor, 1, 64, 1), "retain queue A");
        check(bRetain.checkBlock(lleNoCtor, 2, 64, 1), "retain queue B");
        checkEq(-1, bRetain.runLightUpdates(lleNoCtor), "throw returns -1");
        checkEq(2, bRetain.pendingCount(), "A and B retained when handoff unavailable");
        store.failAll = false;
        checkEq(2, bRetain.runLightUpdates(lleNoCtor), "retained A and B processed after recovery");
        checkEq(0, bRetain.pendingCount(), "queue empty after retry");

        // 6. Partial vanilla handoff failure hands off A and retains B for retry.
        FakeLevelLightEngine llePartialFail = new FakeLevelLightEngine();
        llePartialFail.failCheckAfter = 1;
        store.failAll = true;
        check(bThrow.checkBlock(llePartialFail, 1, 64, 1), "partial-handoff queue A");
        check(bThrow.checkBlock(llePartialFail, 2, 64, 1), "partial-handoff queue B");
        checkEq(-1, bThrow.runLightUpdates(llePartialFail), "partial-handoff returns -1");
        checkEq(1, llePartialFail.checkedCoords.size(), "A handed off before vanilla threw");
        check("1,64,1".equals(llePartialFail.checkedCoords.get(0)), "first handed-off coord is A");
        checkEq(1, bThrow.pendingCount(), "B retained after vanilla checkBlock failed");
        store.failAll = false;
        llePartialFail.failCheckAfter = -1;
        checkEq(1, bThrow.runLightUpdates(llePartialFail), "retained B drained after recovery");
        checkEq(0, bThrow.pendingCount(), "queue empty after B drained");

        // 7. Fail-open while disabled is not stranded after re-enable.
        bThrow.setEnabled(false);
        check(!bThrow.checkBlock(lleThrow, 5, 64, 5), "disabled checkBlock fails open");
        lleThrow.markBlock(new FakeBlockPos(5, 64, 5));
        bThrow.setEnabled(true);
        checkEq(-1, bThrow.runLightUpdates(lleThrow), "re-enabled runLightUpdates returns -1 for disabled check");
        checkEq(0, bThrow.runLightUpdates(lleThrow), "next runLightUpdates returns 0");

        b1.close();
        bNoCtor.close();
        bThrow.close();
        bRetain.close();
    }

    private static void testLevelLightEngineBridgeWorldUnloadEpochIsolation() throws Exception {
        ClassLoader cl = VesselLightSimTest.class.getClassLoader();
        String nLle = FakeLevelLightEngine.class.getName().replace('.', '/');
        String nBp = FakeBlockPos.class.getName().replace('.', '/');
        String nDl = FakeDataLayer.class.getName().replace('.', '/');
        String cLle = VesselLightEngine.LevelLightEngineBridge.CLS_LEVEL_LIGHT_ENGINE;
        String cBp = VesselLightEngine.LevelLightEngineBridge.CLS_BLOCK_POS;
        String cDl = DataLayerAdapter.CLS_DATA_LAYER;

        SymbolTable sym = buildSyntheticSymbolTable(SymbolTable.MC_1_21_1, new String[][]{
            {"C\t" + cLle, nLle, ""},
            {"C\t" + cBp, nBp, ""},
            {"C\t" + cDl, nDl, ""},
            {"M\t" + cLle + "\trunLightUpdates\t()I", "runUpdates", "()I"},
            {"M\t" + cLle + "\tcheckBlock\t(L" + cBp + ";)V", "markBlock", "(L" + nBp + ";)V"},
            {"M\t" + cBp + "\t<init>\t(III)V", "<init>", "(III)V"},
            {"M\t" + cBp + "\tgetX\t()I", "gx", "()I"},
            {"M\t" + cBp + "\tgetY\t()I", "gy", "()I"},
            {"M\t" + cBp + "\tgetZ\t()I", "gz", "()I"},
            {"F\t" + cDl + "\tdata", "data", "[B"},
        });

        final class GatedStore implements SectionLightStore {
            final TestLightStore delegate = new TestLightStore(-1, 5, false);
            final List<Integer> seenX = new ArrayList<Integer>();
            final CountDownLatch entered = new CountDownLatch(1);
            final CountDownLatch release = new CountDownLatch(1);
            final int pauseAtX;
            final boolean throwAfterRelease;
            volatile boolean latchFailed;

            GatedStore(int pauseAtX, boolean throwAfterRelease) {
                this.pauseAtX = pauseAtX;
                this.throwAfterRelease = throwAfterRelease;
                this.delegate.loadChunk(0, 0);
            }

            @Override public byte[] getLightArray(boolean isSky, int sx, int sy, int sz) {
                return delegate.getLightArray(isSky, sx, sy, sz);
            }
            @Override public int getUniformLight(boolean isSky, int sx, int sy, int sz) {
                return delegate.getUniformLight(isSky, sx, sy, sz);
            }
            @Override public byte[] getOrCreateLightArray(boolean isSky, int sx, int sy, int sz, int fillLevel) {
                return delegate.getOrCreateLightArray(isSky, sx, sy, sz, fillLevel);
            }
            @Override public void setUniformLight(boolean isSky, int sx, int sy, int sz, int level) {
                delegate.setUniformLight(isSky, sx, sy, sz, level);
            }
            @Override public boolean isSectionEmpty(int sx, int sy, int sz) {
                return delegate.isSectionEmpty(sx, sy, sz);
            }
            @Override public int getBlockEmission(int wx, int wy, int wz) {
                synchronized (seenX) {
                    seenX.add(Integer.valueOf(wx));
                }
                if (wx == pauseAtX && entered.getCount() > 0L) {
                    entered.countDown();
                    try {
                        if (!release.await(5L, TimeUnit.SECONDS)) {
                            latchFailed = true;
                        }
                    } catch (InterruptedException ie) {
                        Thread.currentThread().interrupt();
                        latchFailed = true;
                    }
                    if (throwAfterRelease) {
                        throw new IllegalStateException("injected unload-race error");
                    }
                }
                return delegate.getBlockEmission(wx, wy, wz);
            }
            @Override public int getBlockOpacity(int wx, int wy, int wz) {
                return delegate.getBlockOpacity(wx, wy, wz);
            }
            boolean saw(int x) {
                synchronized (seenX) {
                    return seenX.contains(Integer.valueOf(x));
                }
            }
        }

        // 1. Paused unbounded drain on store A must not consume world B's queued update after onWorldUnload().
        {
            final VesselLightEngine engineA = new VesselLightEngine(0, 4);
            final VesselLightEngine engineB = new VesselLightEngine(0, 4);
            final GatedStore storeA = new GatedStore(1, false);
            final GatedStore storeB = new GatedStore(Integer.MIN_VALUE, false);
            final FakeLevelLightEngine lleA = new FakeLevelLightEngine();
            final FakeLevelLightEngine lleB = new FakeLevelLightEngine();
            final VesselLightEngine.LevelLightEngineBridge bridge =
                VesselLightEngine.LevelLightEngineBridge.bind(sym, cl, 8, null);
            bridge.setSkyLightEnabled(false);
            bridge.attach(engineA, storeA);
            check(bridge.checkBlock(lleA, 1, 64, 1), "epoch-1 enqueue A");

            final AtomicInteger drainAResult = new AtomicInteger(Integer.MIN_VALUE);
            final AtomicReference<Throwable> drainAErr = new AtomicReference<Throwable>();
            Thread tA = new Thread(new Runnable() {
                @Override public void run() {
                    try {
                        drainAResult.set(bridge.runLightUpdates(lleA));
                    } catch (Throwable t) {
                        drainAErr.set(t);
                    }
                }
            }, "vle-epoch-1");
            tA.start();
            try {
                check(storeA.entered.await(5L, TimeUnit.SECONDS), "epoch-1 drain A entered store A");
                bridge.onWorldUnload();
                bridge.attach(engineB, storeB);
                check(bridge.checkBlock(lleB, 9, 64, 9), "epoch-1 enqueue B");
                checkEq(1, bridge.pendingCount(), "epoch-1 B queued before A resumes");
                storeA.release.countDown();
                tA.join(5000L);
            } finally {
                storeA.release.countDown();
                tA.join(5000L);
            }
            check(!tA.isAlive(), "epoch-1 drain A finished");
            check(drainAErr.get() == null, "epoch-1 drain A did not throw: " + drainAErr.get());
            check(!storeA.latchFailed, "epoch-1 latch did not time out");
            check(storeA.saw(1), "epoch-1 store A processed A");
            check(!storeA.saw(9), "epoch-1 store A never touched B's coordinate");
            checkEq(0, lleA.checkedCoords.size(), "epoch-1 lleA received no handoff");
            checkEq(1, bridge.pendingCount(), "epoch-1 B remained queued after stale drain resumed");
            checkEq(1, bridge.runLightUpdates(lleB), "epoch-1 drain B processed B");
            check(storeB.saw(9), "epoch-1 store B processed B");
            checkEq(0, bridge.pendingCount(), "epoch-1 queue empty after drain B");
            bridge.close();
        }

        // 2. Throwing stale drain on store A must not hand off B's position to lleA or clear B's vanillaPending.
        {
            final VesselLightEngine engineA = new VesselLightEngine(0, 4);
            final VesselLightEngine engineB = new VesselLightEngine(0, 4);
            final GatedStore storeA = new GatedStore(2, true);
            final GatedStore storeB = new GatedStore(Integer.MIN_VALUE, false);
            final FakeLevelLightEngine lleA = new FakeLevelLightEngine();
            final FakeLevelLightEngine lleB = new FakeLevelLightEngine();
            final VesselLightEngine.LevelLightEngineBridge bridge =
                VesselLightEngine.LevelLightEngineBridge.bind(sym, cl, 8, null);
            bridge.setSkyLightEnabled(false);
            bridge.attach(engineA, storeA);
            check(bridge.checkBlock(lleA, 2, 64, 2), "epoch-2 enqueue A");

            final AtomicInteger drainAResult = new AtomicInteger(Integer.MIN_VALUE);
            Thread tA = new Thread(new Runnable() {
                @Override public void run() {
                    drainAResult.set(bridge.runLightUpdates(lleA));
                }
            }, "vle-epoch-2");
            tA.start();
            try {
                check(storeA.entered.await(5L, TimeUnit.SECONDS), "epoch-2 drain A entered store A");
                bridge.onWorldUnload();
                bridge.attach(engineB, storeB);
                // Queue B1, then mark vanillaPending for B via a disabled fail-open check (keeping queue intact:
                // verify non-handoff of B1 separately in sub-case below).
                check(bridge.checkBlock(lleB, 11, 64, 11), "epoch-2 enqueue B");
                storeA.release.countDown();
                tA.join(5000L);
            } finally {
                storeA.release.countDown();
                tA.join(5000L);
            }
            check(!tA.isAlive(), "epoch-2 drain A finished");
            checkEq(-1, drainAResult.get(), "epoch-2 throwing drain A returned -1");
            checkEq(0, lleA.checkedCoords.size(), "epoch-2 throwing drain A did not forward B to lleA");
            checkEq(1, bridge.pendingCount(), "epoch-2 B remained queued after throwing drain A");
            checkEq(1, bridge.runLightUpdates(lleB), "epoch-2 drain B processed B");
            check(storeB.saw(11), "epoch-2 store B processed B");

            // 2b. Throwing stale drain must also leave world B's vanillaPending intact.
            final GatedStore storeA2 = new GatedStore(3, true);
            bridge.onWorldUnload();
            bridge.attach(engineA, storeA2);
            check(bridge.checkBlock(lleA, 3, 64, 3), "epoch-2b enqueue A2");
            Thread tA2 = new Thread(new Runnable() {
                @Override public void run() {
                    bridge.runLightUpdates(lleA);
                }
            }, "vle-epoch-2b");
            tA2.start();
            try {
                check(storeA2.entered.await(5L, TimeUnit.SECONDS), "epoch-2b drain A2 entered store A2");
                bridge.onWorldUnload();
                bridge.attach(engineB, storeB);
                bridge.setEnabled(false);
                check(!bridge.checkBlock(lleB, 12, 64, 12), "epoch-2b disabled check sets B vanillaPending");
                bridge.setEnabled(true);
                storeA2.release.countDown();
                tA2.join(5000L);
            } finally {
                storeA2.release.countDown();
                tA2.join(5000L);
            }
            check(!tA2.isAlive(), "epoch-2b drain A2 finished");
            checkEq(-1, bridge.runLightUpdates(lleB), "epoch-2b B vanillaPending preserved across stale throw");
            checkEq(0, bridge.runLightUpdates(lleB), "epoch-2b B vanillaPending cleared by B drain");
            bridge.close();
        }

        // 3. Overflow handoff blocked in lleA.markBlock and overflow handoff waiting on drainLock
        //    must stop on epoch change without consuming B or setting B's vanillaPending.
        {
            final VesselLightEngine engineA = new VesselLightEngine(0, 4);
            final VesselLightEngine engineB = new VesselLightEngine(0, 4);
            final GatedStore storeA = new GatedStore(Integer.MIN_VALUE, false);
            final GatedStore storeB = new GatedStore(Integer.MIN_VALUE, false);
            final FakeLevelLightEngine lleA = new FakeLevelLightEngine();
            final FakeLevelLightEngine lleB = new FakeLevelLightEngine();
            final CountDownLatch handoffEntered = new CountDownLatch(1);
            final CountDownLatch handoffRelease = new CountDownLatch(1);
            final VesselLightEngine.LevelLightEngineBridge bridge =
                VesselLightEngine.LevelLightEngineBridge.bind(sym, cl, 2, null);
            bridge.setSkyLightEnabled(false);
            bridge.attach(engineA, storeA);
            check(bridge.checkBlock(lleA, 1, 64, 1), "epoch-3 enqueue A1");
            check(bridge.checkBlock(lleA, 2, 64, 2), "epoch-3 enqueue A2");

            lleA.onMarkBlock = new Runnable() {
                @Override public void run() {
                    if (handoffEntered.getCount() > 0L) {
                        handoffEntered.countDown();
                        try {
                            handoffRelease.await(5L, TimeUnit.SECONDS);
                        } catch (InterruptedException ie) {
                            Thread.currentThread().interrupt();
                        }
                    }
                }
            };
            Thread tOv = new Thread(new Runnable() {
                @Override public void run() {
                    bridge.checkBlock(lleA, 3, 64, 3);
                }
            }, "vle-epoch-3");
            tOv.start();
            try {
                check(handoffEntered.await(5L, TimeUnit.SECONDS), "epoch-3 overflow handoff entered markBlock");
                bridge.onWorldUnload();
                bridge.attach(engineB, storeB);
                check(bridge.checkBlock(lleB, 14, 64, 14), "epoch-3 enqueue B");
                handoffRelease.countDown();
                tOv.join(5000L);
            } finally {
                handoffRelease.countDown();
                tOv.join(5000L);
            }
            check(!tOv.isAlive(), "epoch-3 overflow thread finished");
            checkEq(1, lleA.checkedCoords.size(), "epoch-3 lleA only received A1 before unload");
            check("1,64,1".equals(lleA.checkedCoords.get(0)), "epoch-3 lleA received A1, not B");
            checkEq(1, bridge.pendingCount(), "epoch-3 B stayed queued after stale overflow handoff");
            checkEq(1, bridge.runLightUpdates(lleB), "epoch-3 B drained cleanly without stale vanillaPending");
            check(storeB.saw(14), "epoch-3 store B processed B");
            bridge.close();
        }

        // 4. Overflow handoff queued behind drainLock during a paused drain must not touch world B.
        {
            final VesselLightEngine engineA = new VesselLightEngine(0, 4);
            final VesselLightEngine engineB = new VesselLightEngine(0, 4);
            final GatedStore storeA = new GatedStore(4, false);
            final GatedStore storeB = new GatedStore(Integer.MIN_VALUE, false);
            final FakeLevelLightEngine lleA = new FakeLevelLightEngine();
            final FakeLevelLightEngine lleB = new FakeLevelLightEngine();
            final VesselLightEngine.LevelLightEngineBridge bridge =
                VesselLightEngine.LevelLightEngineBridge.bind(sym, cl, 1, null);
            bridge.setSkyLightEnabled(false);
            bridge.attach(engineA, storeA);
            check(bridge.checkBlock(lleA, 4, 64, 4), "epoch-4 enqueue A1");

            Thread tDrain = new Thread(new Runnable() {
                @Override public void run() {
                    bridge.runLightUpdates(lleA);
                }
            }, "vle-epoch-4-drain");
            final CountDownLatch ovStarted = new CountDownLatch(1);
            Thread tOv = new Thread(new Runnable() {
                @Override public void run() {
                    ovStarted.countDown();
                    bridge.checkBlock(lleA, 5, 64, 5);
                }
            }, "vle-epoch-4-ov");
            tDrain.start();
            try {
                check(storeA.entered.await(5L, TimeUnit.SECONDS), "epoch-4 drain A entered store A");
                tOv.start();
                check(ovStarted.await(5L, TimeUnit.SECONDS), "epoch-4 overflow thread started");
                long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5L);
                while (tOv.getState() != Thread.State.BLOCKED && System.nanoTime() < deadline) {
                    Thread.yield();
                }
                check(tOv.getState() == Thread.State.BLOCKED, "epoch-4 overflow thread blocked on drainLock");
                bridge.onWorldUnload();
                bridge.attach(engineB, storeB);
                check(bridge.checkBlock(lleB, 15, 64, 15), "epoch-4 enqueue B");
                storeA.release.countDown();
                tDrain.join(5000L);
                tOv.join(5000L);
            } finally {
                storeA.release.countDown();
                tDrain.join(5000L);
                if (tOv.isAlive()) {
                    tOv.join(5000L);
                }
            }
            check(!tDrain.isAlive() && !tOv.isAlive(), "epoch-4 threads finished");
            check(!storeA.saw(15), "epoch-4 store A never touched B");
            checkEq(0, lleA.checkedCoords.size(), "epoch-4 stale overflow never forwarded B to lleA");
            checkEq(1, bridge.pendingCount(), "epoch-4 B remained queued");
            checkEq(1, bridge.runLightUpdates(lleB), "epoch-4 B drained cleanly without stale vanillaPending");
            check(storeB.saw(15), "epoch-4 store B processed B");
            bridge.close();
        }

        // 5. Second drain started between onWorldUnload() and attach(B) must not consume world B's update.
        {
            final VesselLightEngine engineA = new VesselLightEngine(0, 4);
            final VesselLightEngine engineB = new VesselLightEngine(0, 4);
            final GatedStore storeA = new GatedStore(5, false);
            final GatedStore storeB = new GatedStore(Integer.MIN_VALUE, false);
            final FakeLevelLightEngine lleA = new FakeLevelLightEngine();
            final FakeLevelLightEngine lleB = new FakeLevelLightEngine();
            final VesselLightEngine.LevelLightEngineBridge bridge =
                VesselLightEngine.LevelLightEngineBridge.bind(sym, cl, 8, null);
            bridge.setSkyLightEnabled(false);
            bridge.attach(engineA, storeA);
            check(bridge.checkBlock(lleA, 5, 64, 5), "epoch-5 enqueue A");

            final AtomicReference<Throwable> errA = new AtomicReference<Throwable>();
            final AtomicReference<Throwable> errB = new AtomicReference<Throwable>();
            final AtomicInteger resB = new AtomicInteger(Integer.MIN_VALUE);
            Thread tDrainA = new Thread(new Runnable() {
                @Override public void run() {
                    try {
                        bridge.runLightUpdates(lleA);
                    } catch (Throwable t) {
                        errA.set(t);
                    }
                }
            }, "vle-epoch-5-drain-a");
            final CountDownLatch drainBStarted = new CountDownLatch(1);
            Thread tDrainB = new Thread(new Runnable() {
                @Override public void run() {
                    drainBStarted.countDown();
                    try {
                        resB.set(bridge.runLightUpdates(lleA));
                    } catch (Throwable t) {
                        errB.set(t);
                    }
                }
            }, "vle-epoch-5-drain-b");
            tDrainA.start();
            try {
                check(storeA.entered.await(5L, TimeUnit.SECONDS), "epoch-5 drain A entered store A");
                bridge.onWorldUnload();
                tDrainB.start();
                check(drainBStarted.await(5L, TimeUnit.SECONDS), "epoch-5 drain B started");
                long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5L);
                while (tDrainB.getState() != Thread.State.BLOCKED && System.nanoTime() < deadline) {
                    Thread.yield();
                }
                check(tDrainB.getState() == Thread.State.BLOCKED, "epoch-5 drain B blocked on drainLock");
                bridge.attach(engineB, storeB);
                check(bridge.checkBlock(lleB, 16, 64, 16), "epoch-5 enqueue B");
                storeA.release.countDown();
                tDrainA.join(5000L);
                tDrainB.join(5000L);
            } finally {
                storeA.release.countDown();
                tDrainA.join(5000L);
                if (tDrainB.isAlive()) {
                    tDrainB.join(5000L);
                }
            }
            check(!tDrainA.isAlive() && !tDrainB.isAlive(), "epoch-5 threads finished");
            check(errA.get() == null, "epoch-5 drain A did not throw: " + errA.get());
            check(errB.get() == null, "epoch-5 drain B did not throw: " + errB.get());
            check(!storeA.latchFailed, "epoch-5 latch did not time out");
            checkEq(0, resB.get(), "epoch-5 stale drain B stopped on epoch change");
            check(storeA.saw(5), "epoch-5 store A processed A");
            check(!storeA.saw(16), "epoch-5 store A never touched B's coordinate");
            checkEq(0, lleA.checkedCoords.size(), "epoch-5 lleA received no handoff");
            checkEq(1, bridge.pendingCount(), "epoch-5 B remained queued");
            checkEq(1L, bridge.handledUpdates(), "epoch-5 handledUpdates stayed 1");
            checkEq(1, bridge.runLightUpdates(lleB), "epoch-5 drain B processed B");
            check(storeB.saw(16), "epoch-5 store B processed B");
            checkEq(0, bridge.pendingCount(), "epoch-5 queue empty after drain B");
            bridge.close();
        }

        // 6. setSectionStore and setEngine identity changes between unload and resume isolate queued drains.
        {
            final VesselLightEngine engineA = new VesselLightEngine(0, 4);
            final VesselLightEngine engineB = new VesselLightEngine(0, 4);
            final GatedStore storeA = new GatedStore(6, false);
            final GatedStore storeB = new GatedStore(Integer.MIN_VALUE, false);
            final FakeLevelLightEngine lleA = new FakeLevelLightEngine();
            final FakeLevelLightEngine lleB = new FakeLevelLightEngine();
            final VesselLightEngine.LevelLightEngineBridge bridge =
                VesselLightEngine.LevelLightEngineBridge.bind(sym, cl, 8, null);
            bridge.setSkyLightEnabled(false);
            bridge.attach(engineA, storeA);
            check(bridge.checkBlock(lleA, 6, 64, 6), "epoch-6a enqueue A");

            Thread tDrainA = new Thread(new Runnable() {
                @Override public void run() {
                    bridge.runLightUpdates(lleA);
                }
            }, "vle-epoch-6a-drain-a");
            final CountDownLatch drainBStarted = new CountDownLatch(1);
            Thread tDrainB = new Thread(new Runnable() {
                @Override public void run() {
                    drainBStarted.countDown();
                    bridge.runLightUpdates(lleA);
                }
            }, "vle-epoch-6a-drain-b");
            tDrainA.start();
            try {
                check(storeA.entered.await(5L, TimeUnit.SECONDS), "epoch-6a drain A entered store A");
                bridge.onWorldUnload();
                tDrainB.start();
                check(drainBStarted.await(5L, TimeUnit.SECONDS), "epoch-6a drain B started");
                long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5L);
                while (tDrainB.getState() != Thread.State.BLOCKED && System.nanoTime() < deadline) {
                    Thread.yield();
                }
                check(tDrainB.getState() == Thread.State.BLOCKED, "epoch-6a drain B blocked on drainLock");
                bridge.setSectionStore(storeB);
                check(bridge.checkBlock(lleB, 17, 64, 17), "epoch-6a enqueue B");
                storeA.release.countDown();
                tDrainA.join(5000L);
                tDrainB.join(5000L);
            } finally {
                storeA.release.countDown();
                tDrainA.join(5000L);
                if (tDrainB.isAlive()) {
                    tDrainB.join(5000L);
                }
            }
            check(!tDrainA.isAlive() && !tDrainB.isAlive(), "epoch-6a threads finished");
            check(!storeA.saw(17), "epoch-6a store A never touched B after setSectionStore");
            checkEq(1, bridge.pendingCount(), "epoch-6a B remained queued");
            checkEq(1, bridge.runLightUpdates(lleB), "epoch-6a B drained cleanly");
            check(storeB.saw(17), "epoch-6a store B processed B");

            // 6b: setEngine identity change with the same store instance also advances pendingEpoch.
            final GatedStore sharedStore = new GatedStore(7, false);
            bridge.attach(engineA, sharedStore);
            check(bridge.checkBlock(lleA, 7, 64, 7), "epoch-6b enqueue A");
            Thread tDrainC = new Thread(new Runnable() {
                @Override public void run() {
                    bridge.runLightUpdates(lleA);
                }
            }, "vle-epoch-6b-drain-c");
            final CountDownLatch drainDStarted = new CountDownLatch(1);
            Thread tDrainD = new Thread(new Runnable() {
                @Override public void run() {
                    drainDStarted.countDown();
                    bridge.runLightUpdates(lleA);
                }
            }, "vle-epoch-6b-drain-d");
            tDrainC.start();
            try {
                check(sharedStore.entered.await(5L, TimeUnit.SECONDS), "epoch-6b drain C entered store");
                bridge.onWorldUnload();
                tDrainD.start();
                check(drainDStarted.await(5L, TimeUnit.SECONDS), "epoch-6b drain D started");
                long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5L);
                while (tDrainD.getState() != Thread.State.BLOCKED && System.nanoTime() < deadline) {
                    Thread.yield();
                }
                check(tDrainD.getState() == Thread.State.BLOCKED, "epoch-6b drain D blocked on drainLock");
                bridge.setEngine(engineB);
                check(bridge.checkBlock(lleB, 18, 64, 18), "epoch-6b enqueue B");
                sharedStore.release.countDown();
                tDrainC.join(5000L);
                tDrainD.join(5000L);
            } finally {
                sharedStore.release.countDown();
                tDrainC.join(5000L);
                if (tDrainD.isAlive()) {
                    tDrainD.join(5000L);
                }
            }
            check(!tDrainC.isAlive() && !tDrainD.isAlive(), "epoch-6b threads finished");
            check(!sharedStore.saw(18), "epoch-6b stale drain D did not run B after setEngine");
            checkEq(1, bridge.pendingCount(), "epoch-6b B remained queued");
            // Same-identity attach/setEngine/setSectionStore preserve queued items.
            bridge.attach(engineB, sharedStore);
            bridge.setEngine(engineB);
            bridge.setSectionStore(sharedStore);
            checkEq(1, bridge.pendingCount(), "epoch-6b same-identity attach keeps queued B");
            checkEq(1, bridge.runLightUpdates(lleB), "epoch-6b B drained after setEngine");
            check(sharedStore.saw(18), "epoch-6b store processed B under engineB");
            bridge.close();
        }

        // 7. onWorldUnloadIfEngine clears queue, vanillaPending, and epoch only on exact engine identity match.
        {
            final VesselLightEngine engineA = new VesselLightEngine(0, 4);
            final VesselLightEngine engineB = new VesselLightEngine(0, 4);
            final GatedStore storeA = new GatedStore(23, false);
            final GatedStore storeB = new GatedStore(Integer.MIN_VALUE, false);
            final FakeLevelLightEngine lleA = new FakeLevelLightEngine();
            final FakeLevelLightEngine lleB = new FakeLevelLightEngine();
            final VesselLightEngine.LevelLightEngineBridge bridge =
                VesselLightEngine.LevelLightEngineBridge.bind(sym, cl, 8, null);
            bridge.setSkyLightEnabled(false);
            bridge.attach(engineA, storeA);
            check(bridge.checkBlock(lleA, 19, 64, 19), "epoch-7 enqueue A");
            bridge.onWorldUnloadIfEngine(null);
            checkEq(1, bridge.pendingCount(), "epoch-7 null engine leaves queue intact");
            bridge.onWorldUnloadIfEngine(engineB);
            checkEq(1, bridge.pendingCount(), "epoch-7 mismatched engine leaves queue intact");
            bridge.onWorldUnloadIfEngine(engineA);
            checkEq(0, bridge.pendingCount(), "epoch-7 matching engine clears queue");

            // vanillaPending stays intact on mismatch and clears on match.
            bridge.setEnabled(false);
            check(!bridge.checkBlock(lleA, 20, 64, 20), "epoch-7 disabled check sets vanillaPending");
            bridge.setEnabled(true);
            bridge.onWorldUnloadIfEngine(null);
            bridge.onWorldUnloadIfEngine(engineB);
            checkEq(-1, bridge.runLightUpdates(lleA), "epoch-7 mismatch preserves vanillaPending");
            bridge.setEnabled(false);
            check(!bridge.checkBlock(lleA, 21, 64, 21), "epoch-7 re-set vanillaPending");
            bridge.setEnabled(true);
            bridge.onWorldUnloadIfEngine(engineA);
            checkEq(0, bridge.runLightUpdates(lleA), "epoch-7 match clears vanillaPending");

            // Concurrent paused drain is isolated on match, and a late mismatched unload keeps world B queued.
            check(bridge.checkBlock(lleA, 23, 64, 23), "epoch-7 enqueue paused A");
            Thread tDrainA = new Thread(new Runnable() {
                @Override public void run() {
                    bridge.runLightUpdates(lleA);
                }
            }, "vle-epoch-7-drain");
            tDrainA.start();
            try {
                check(storeA.entered.await(5L, TimeUnit.SECONDS), "epoch-7 drain A entered store A");
                bridge.onWorldUnloadIfEngine(engineA);
                bridge.attach(engineB, storeB);
                check(bridge.checkBlock(lleB, 24, 64, 24), "epoch-7 enqueue B");
                bridge.onWorldUnloadIfEngine(engineA);
                storeA.release.countDown();
                tDrainA.join(5000L);
            } finally {
                storeA.release.countDown();
                tDrainA.join(5000L);
            }
            check(!tDrainA.isAlive(), "epoch-7 drain A finished");
            check(!storeA.saw(24), "epoch-7 store A never touched B");
            checkEq(1, bridge.pendingCount(), "epoch-7 late mismatched unload kept B queued");
            checkEq(1, bridge.runLightUpdates(lleB), "epoch-7 B drained cleanly");
            check(storeB.saw(24), "epoch-7 store B processed B");
            bridge.close();
        }

        // 8. Same-world target swaps, toggles, and detach/reattach while checkBlock(BlockPos) is paused
        //    in getX preserve vanillaPending so runLightUpdates returns FAIL_OPEN instead of stranding
        //    the update in vanilla. Same-identity swaps leave pendingEpoch unchanged and enqueue normally.
        {
            final VesselLightEngine.LevelLightEngineBridge bridge =
                VesselLightEngine.LevelLightEngineBridge.bind(sym, cl, 8, null);
            bridge.setSkyLightEnabled(false);
            final VesselLightEngine engineA = new VesselLightEngine(0, 4);
            final VesselLightEngine engineB = new VesselLightEngine(0, 4);
            final GatedStore storeA = new GatedStore(Integer.MIN_VALUE, false);
            final GatedStore storeB = new GatedStore(Integer.MIN_VALUE, false);
            final GatedStore storeC = new GatedStore(Integer.MIN_VALUE, false);
            final GatedStore storeD = new GatedStore(Integer.MIN_VALUE, false);
            final FakeLevelLightEngine lle = new FakeLevelLightEngine();
            bridge.attach(engineA, storeA);

            final String[] labels = new String[]{
                "setSectionStore",
                "setEngine",
                "attach",
                "disable-enable",
                "detach-reattach"
            };
            final Runnable[] actions = new Runnable[]{
                new Runnable() { @Override public void run() { bridge.setSectionStore(storeB); } },
                new Runnable() { @Override public void run() { bridge.setEngine(engineB); } },
                new Runnable() { @Override public void run() { bridge.attach(engineA, storeC); } },
                new Runnable() {
                    @Override public void run() {
                        bridge.setEnabled(false);
                        bridge.setEnabled(true);
                    }
                },
                new Runnable() {
                    @Override public void run() {
                        bridge.setSectionStore(null);
                        bridge.setSectionStore(storeD);
                    }
                }
            };
            for (int i = 0; i < actions.length; i++) {
                final String lbl = "epoch-8-" + labels[i];
                final CountDownLatch entered = new CountDownLatch(1);
                final CountDownLatch release = new CountDownLatch(1);
                final AtomicReference<Throwable> err = new AtomicReference<Throwable>();
                final AtomicInteger accepted = new AtomicInteger(-1);
                final FakeBlockPos pos = new FakeBlockPos(30 + i, 64, 30 + i);
                pos.onGetX = new Runnable() {
                    @Override public void run() {
                        if (entered.getCount() > 0L) {
                            entered.countDown();
                            try {
                                if (!release.await(5L, TimeUnit.SECONDS)) {
                                    err.set(new AssertionError(lbl + " release timed out"));
                                }
                            } catch (InterruptedException ie) {
                                Thread.currentThread().interrupt();
                                err.set(ie);
                            }
                        }
                    }
                };
                Thread tCheck = new Thread(new Runnable() {
                    @Override public void run() {
                        try {
                            accepted.set(bridge.checkBlock(lle, pos) ? 1 : 0);
                        } catch (Throwable t) {
                            err.set(t);
                        }
                    }
                }, "vle-" + lbl);
                tCheck.start();
                try {
                    check(entered.await(5L, TimeUnit.SECONDS), lbl + " entered getX");
                    actions[i].run();
                    release.countDown();
                    tCheck.join(5000L);
                } finally {
                    release.countDown();
                    tCheck.join(5000L);
                }
                check(!tCheck.isAlive(), lbl + " thread finished");
                check(err.get() == null, lbl + " no error: " + err.get());
                checkEq(0, accepted.get(), lbl + " checkBlock failed open on epoch mismatch");
                pos.onGetX = null;
                lle.markBlock(pos);
                checkEq(0, bridge.pendingCount(), lbl + " queue remained empty");
                checkEq(-1, bridge.runLightUpdates(lle), lbl + " runLightUpdates returned FAIL_OPEN for vanilla");
                checkEq(0, bridge.runLightUpdates(lle), lbl + " subsequent runLightUpdates returned 0");
            }

            // Same-identity setSectionStore while paused in getX does not bump pendingEpoch.
            {
                final CountDownLatch entered = new CountDownLatch(1);
                final CountDownLatch release = new CountDownLatch(1);
                final AtomicReference<Throwable> err = new AtomicReference<Throwable>();
                final AtomicInteger accepted = new AtomicInteger(-1);
                final FakeBlockPos pos = new FakeBlockPos(40, 64, 40);
                pos.onGetX = new Runnable() {
                    @Override public void run() {
                        if (entered.getCount() > 0L) {
                            entered.countDown();
                            try {
                                if (!release.await(5L, TimeUnit.SECONDS)) {
                                    err.set(new AssertionError("epoch-8-same release timed out"));
                                }
                            } catch (InterruptedException ie) {
                                Thread.currentThread().interrupt();
                                err.set(ie);
                            }
                        }
                    }
                };
                Thread tCheck = new Thread(new Runnable() {
                    @Override public void run() {
                        try {
                            accepted.set(bridge.checkBlock(lle, pos) ? 1 : 0);
                        } catch (Throwable t) {
                            err.set(t);
                        }
                    }
                }, "vle-epoch-8-same");
                tCheck.start();
                try {
                    check(entered.await(5L, TimeUnit.SECONDS), "epoch-8-same entered getX");
                    bridge.setSectionStore(storeD);
                    release.countDown();
                    tCheck.join(5000L);
                } finally {
                    release.countDown();
                    tCheck.join(5000L);
                }
                check(!tCheck.isAlive(), "epoch-8-same thread finished");
                check(err.get() == null, "epoch-8-same no error: " + err.get());
                checkEq(1, accepted.get(), "epoch-8-same accepted without fail-open");
                checkEq(1, bridge.runLightUpdates(lle), "epoch-8-same drained cleanly");
                check(storeD.saw(40), "epoch-8-same store D processed update");
            }
            bridge.close();
        }

        // 9. Same-world store swap with a newly queued item, a throwing getX, and overflow waiting on drainLock.
        {
            final VesselLightEngine engine = new VesselLightEngine(0, 4);
            final GatedStore storeA = new GatedStore(Integer.MIN_VALUE, false);
            final GatedStore storeB = new GatedStore(Integer.MIN_VALUE, false);
            final FakeLevelLightEngine lle = new FakeLevelLightEngine();
            final VesselLightEngine.LevelLightEngineBridge bridge =
                VesselLightEngine.LevelLightEngineBridge.bind(sym, cl, 8, null);
            bridge.setSkyLightEnabled(false);
            bridge.attach(engine, storeA);

            // 9a: item queued on storeB drains before FAIL_OPEN delegates the paused checkBlock to vanilla.
            final CountDownLatch enteredA = new CountDownLatch(1);
            final CountDownLatch releaseA = new CountDownLatch(1);
            final AtomicInteger acceptedA = new AtomicInteger(-1);
            final FakeBlockPos posA = new FakeBlockPos(41, 64, 41);
            posA.onGetX = new Runnable() {
                @Override public void run() {
                    if (enteredA.getCount() > 0L) {
                        enteredA.countDown();
                        try {
                            releaseA.await(5L, TimeUnit.SECONDS);
                        } catch (InterruptedException ie) {
                            Thread.currentThread().interrupt();
                        }
                    }
                }
            };
            Thread t9a = new Thread(new Runnable() {
                @Override public void run() {
                    acceptedA.set(bridge.checkBlock(lle, posA) ? 1 : 0);
                }
            }, "vle-epoch-9a");
            t9a.start();
            try {
                check(enteredA.await(5L, TimeUnit.SECONDS), "epoch-9a entered getX");
                bridge.setSectionStore(storeB);
                check(bridge.checkBlock(lle, 42, 64, 42), "epoch-9a queued update on store B");
                releaseA.countDown();
                t9a.join(5000L);
            } finally {
                releaseA.countDown();
                t9a.join(5000L);
            }
            check(!t9a.isAlive(), "epoch-9a thread finished");
            checkEq(0, acceptedA.get(), "epoch-9a paused checkBlock failed open");
            posA.onGetX = null;
            lle.markBlock(posA);
            check(!bridge.checkBlock(lle, 43, 64, 43), "epoch-9a subsequent check stays in vanilla while vanillaPending");
            lle.markBlock(new FakeBlockPos(43, 64, 43));
            long handledBefore = bridge.handledUpdates();
            checkEq(-1, bridge.runLightUpdates(lle), "epoch-9a drained store B item then returned FAIL_OPEN");
            checkEq(handledBefore + 1L, bridge.handledUpdates(), "epoch-9a handled store B item before FAIL_OPEN");
            check(storeB.saw(42), "epoch-9a store B processed queued item");
            checkEq(0, bridge.pendingCount(), "epoch-9a queue empty after drain");
            checkEq(0, bridge.runLightUpdates(lle), "epoch-9a subsequent drain returned 0");

            // 9b: getX throwing after a same-world swap still sets vanillaPending.
            final CountDownLatch enteredB = new CountDownLatch(1);
            final CountDownLatch releaseB = new CountDownLatch(1);
            final AtomicInteger acceptedB = new AtomicInteger(-1);
            final FakeBlockPos posThrow = new FakeBlockPos(44, 64, 44);
            posThrow.onGetX = new Runnable() {
                @Override public void run() {
                    if (enteredB.getCount() > 0L) {
                        enteredB.countDown();
                        try {
                            releaseB.await(5L, TimeUnit.SECONDS);
                        } catch (InterruptedException ie) {
                            Thread.currentThread().interrupt();
                        }
                    }
                    throw new IllegalStateException("injected getX failure after swap");
                }
            };
            long errorsBefore = bridge.errorCount();
            Thread t9b = new Thread(new Runnable() {
                @Override public void run() {
                    acceptedB.set(bridge.checkBlock(lle, posThrow) ? 1 : 0);
                }
            }, "vle-epoch-9b");
            t9b.start();
            try {
                check(enteredB.await(5L, TimeUnit.SECONDS), "epoch-9b entered getX");
                bridge.setSectionStore(storeA);
                releaseB.countDown();
                t9b.join(5000L);
            } finally {
                releaseB.countDown();
                t9b.join(5000L);
            }
            check(!t9b.isAlive(), "epoch-9b thread finished");
            checkEq(0, acceptedB.get(), "epoch-9b throwing checkBlock failed open");
            checkEq(errorsBefore + 1L, bridge.errorCount(), "epoch-9b recorded unpack error");
            checkEq(-1, bridge.runLightUpdates(lle), "epoch-9b runLightUpdates returned FAIL_OPEN after swap+throw");
            checkEq(0, bridge.runLightUpdates(lle), "epoch-9b subsequent drain returned 0");
            bridge.close();

            // 9c: overflow waiting on drainLock across a same-world store swap preserves vanillaPending.
            final GatedStore gatedA = new GatedStore(45, false);
            final VesselLightEngine.LevelLightEngineBridge bOv =
                VesselLightEngine.LevelLightEngineBridge.bind(sym, cl, 1, null);
            bOv.setSkyLightEnabled(false);
            bOv.attach(engine, gatedA);
            check(bOv.checkBlock(lle, 45, 64, 45), "epoch-9c enqueue initial");
            Thread tDrain = new Thread(new Runnable() {
                @Override public void run() {
                    bOv.runLightUpdates(lle);
                }
            }, "vle-epoch-9c-drain");
            final CountDownLatch ovStarted = new CountDownLatch(1);
            final AtomicInteger ovAccepted = new AtomicInteger(-1);
            Thread tOv = new Thread(new Runnable() {
                @Override public void run() {
                    ovStarted.countDown();
                    ovAccepted.set(bOv.checkBlock(lle, 46, 64, 46) ? 1 : 0);
                }
            }, "vle-epoch-9c-ov");
            tDrain.start();
            try {
                check(gatedA.entered.await(5L, TimeUnit.SECONDS), "epoch-9c drain entered store A");
                tOv.start();
                check(ovStarted.await(5L, TimeUnit.SECONDS), "epoch-9c overflow thread started");
                long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5L);
                while (tOv.getState() != Thread.State.BLOCKED && System.nanoTime() < deadline) {
                    Thread.yield();
                }
                check(tOv.getState() == Thread.State.BLOCKED, "epoch-9c overflow blocked on drainLock");
                bOv.setSectionStore(storeB);
                gatedA.release.countDown();
                tDrain.join(5000L);
                tOv.join(5000L);
            } finally {
                gatedA.release.countDown();
                tDrain.join(5000L);
                if (tOv.isAlive()) {
                    tOv.join(5000L);
                }
            }
            check(!tDrain.isAlive() && !tOv.isAlive(), "epoch-9c threads finished");
            checkEq(0, ovAccepted.get(), "epoch-9c overflow failed open");
            checkEq(-1, bOv.runLightUpdates(lle), "epoch-9c runLightUpdates returned FAIL_OPEN after same-world swap");
            checkEq(0, bOv.runLightUpdates(lle), "epoch-9c subsequent drain returned 0");
            bOv.close();
        }

        // 10. World unload and close advance worldEpoch so a paused checkBlock(BlockPos) never marks
        //     the new world's queue, while a mismatched onWorldUnloadIfEngine preserves vanillaPending.
        {
            final VesselLightEngine engineA = new VesselLightEngine(0, 4);
            final VesselLightEngine engineB = new VesselLightEngine(0, 4);
            final GatedStore storeA = new GatedStore(Integer.MIN_VALUE, false);
            final GatedStore storeB = new GatedStore(Integer.MIN_VALUE, false);
            final FakeLevelLightEngine lleA = new FakeLevelLightEngine();
            final FakeLevelLightEngine lleB = new FakeLevelLightEngine();
            final VesselLightEngine.LevelLightEngineBridge bridge =
                VesselLightEngine.LevelLightEngineBridge.bind(sym, cl, 8, null);
            bridge.setSkyLightEnabled(false);

            // 10a (normal return) and 10b (throwing getX) across onWorldUnload + attach(B).
            for (int mode = 0; mode < 2; mode++) {
                final boolean doThrow = mode == 1;
                final String lbl = doThrow ? "epoch-10b-unload-throw" : "epoch-10a-unload";
                bridge.attach(engineA, storeA);
                final CountDownLatch entered = new CountDownLatch(1);
                final CountDownLatch release = new CountDownLatch(1);
                final AtomicInteger accepted = new AtomicInteger(-1);
                final FakeBlockPos pos = new FakeBlockPos(50 + mode, 64, 50 + mode);
                pos.onGetX = new Runnable() {
                    @Override public void run() {
                        if (entered.getCount() > 0L) {
                            entered.countDown();
                            try {
                                release.await(5L, TimeUnit.SECONDS);
                            } catch (InterruptedException ie) {
                                Thread.currentThread().interrupt();
                            }
                        }
                        if (doThrow) {
                            throw new IllegalStateException("injected unload getX failure");
                        }
                    }
                };
                Thread t = new Thread(new Runnable() {
                    @Override public void run() {
                        accepted.set(bridge.checkBlock(lleA, pos) ? 1 : 0);
                    }
                }, "vle-" + lbl);
                t.start();
                try {
                    check(entered.await(5L, TimeUnit.SECONDS), lbl + " entered getX");
                    bridge.onWorldUnload();
                    bridge.attach(engineB, storeB);
                    release.countDown();
                    t.join(5000L);
                } finally {
                    release.countDown();
                    t.join(5000L);
                }
                check(!t.isAlive(), lbl + " thread finished");
                checkEq(0, accepted.get(), lbl + " stale checkBlock failed open");
                checkEq(0, bridge.runLightUpdates(lleB), lbl + " world B did not receive stale vanillaPending");
                check(bridge.checkBlock(lleB, 55 + mode, 64, 55 + mode), lbl + " world B accepts new check");
                checkEq(1, bridge.runLightUpdates(lleB), lbl + " world B drained cleanly");
            }

            // 10c: matching onWorldUnloadIfEngine isolates world B; mismatched leaves worldEpoch intact.
            bridge.attach(engineA, storeA);
            final CountDownLatch enteredC = new CountDownLatch(1);
            final CountDownLatch releaseC = new CountDownLatch(1);
            final FakeBlockPos posC = new FakeBlockPos(58, 64, 58);
            posC.onGetX = new Runnable() {
                @Override public void run() {
                    if (enteredC.getCount() > 0L) {
                        enteredC.countDown();
                        try {
                            releaseC.await(5L, TimeUnit.SECONDS);
                        } catch (InterruptedException ie) {
                            Thread.currentThread().interrupt();
                        }
                    }
                }
            };
            Thread tC = new Thread(new Runnable() {
                @Override public void run() {
                    bridge.checkBlock(lleA, posC);
                }
            }, "vle-epoch-10c");
            tC.start();
            try {
                check(enteredC.await(5L, TimeUnit.SECONDS), "epoch-10c entered getX");
                bridge.onWorldUnloadIfEngine(engineA);
                bridge.attach(engineB, storeB);
                releaseC.countDown();
                tC.join(5000L);
            } finally {
                releaseC.countDown();
                tC.join(5000L);
            }
            checkEq(0, bridge.runLightUpdates(lleB), "epoch-10c matching unloadIfEngine kept world B clean");

            final CountDownLatch enteredD = new CountDownLatch(1);
            final CountDownLatch releaseD = new CountDownLatch(1);
            final FakeBlockPos posD = new FakeBlockPos(59, 64, 59);
            posD.onGetX = new Runnable() {
                @Override public void run() {
                    if (enteredD.getCount() > 0L) {
                        enteredD.countDown();
                        try {
                            releaseD.await(5L, TimeUnit.SECONDS);
                        } catch (InterruptedException ie) {
                            Thread.currentThread().interrupt();
                        }
                    }
                }
            };
            Thread tD = new Thread(new Runnable() {
                @Override public void run() {
                    bridge.checkBlock(lleB, posD);
                }
            }, "vle-epoch-10d");
            tD.start();
            try {
                check(enteredD.await(5L, TimeUnit.SECONDS), "epoch-10d entered getX");
                bridge.onWorldUnloadIfEngine(engineA);
                bridge.setSectionStore(storeA);
                releaseD.countDown();
                tD.join(5000L);
            } finally {
                releaseD.countDown();
                tD.join(5000L);
            }
            checkEq(-1, bridge.runLightUpdates(lleB), "epoch-10d mismatched unloadIfEngine kept vanillaPending");
            checkEq(0, bridge.runLightUpdates(lleB), "epoch-10d subsequent drain returned 0");
            bridge.close();
        }
    }

    // -------------------------------------------------------------------------
    // Helpers
    // -------------------------------------------------------------------------

    static SymbolTable buildSyntheticSymbolTable(int mcCode, String[][] rawEntries) {
        final class EntrySpec {
            final long hash;
            final byte[] key;
            final byte[] name;
            final byte[] desc;
            final int flags;

            EntrySpec(String keyStr, String nameStr, String descStr) {
                this.key = keyStr.getBytes(StandardCharsets.UTF_8);
                this.name = nameStr.getBytes(StandardCharsets.UTF_8);
                this.desc = descStr.getBytes(StandardCharsets.UTF_8);
                this.hash = Xxh64.hash(this.key, 0, this.key.length, 0L);
                char tag = keyStr.charAt(0);
                this.flags = tag == 'C' ? SymbolTable.KIND_CLASS
                    : (tag == 'F' ? SymbolTable.KIND_FIELD : SymbolTable.KIND_METHOD);
            }
        }
        EntrySpec[] specs = new EntrySpec[rawEntries.length];
        int cc = 0;
        int fc = 0;
        int mc = 0;
        for (int i = 0; i < rawEntries.length; i++) {
            specs[i] = new EntrySpec(rawEntries[i][0], rawEntries[i][1], rawEntries[i][2]);
            int kind = specs[i].flags & SymbolTable.KIND_MASK;
            if (kind == SymbolTable.KIND_CLASS) {
                cc++;
            } else if (kind == SymbolTable.KIND_FIELD) {
                fc++;
            } else {
                mc++;
            }
        }
        Arrays.sort(specs, new Comparator<EntrySpec>() {
            @Override
            public int compare(EntrySpec a, EntrySpec b) {
                return Long.compareUnsigned(a.hash, b.hash);
            }
        });

        ByteArrayOutputStream pool = new ByteArrayOutputStream();
        int[] ko = new int[specs.length];
        int[] no = new int[specs.length];
        int[] doff = new int[specs.length];
        for (int i = 0; i < specs.length; i++) {
            ko[i] = pool.size();
            pool.write(specs[i].key, 0, specs[i].key.length);
            no[i] = pool.size();
            pool.write(specs[i].name, 0, specs[i].name.length);
            doff[i] = specs[i].desc.length == 0 ? 0 : pool.size();
            if (specs[i].desc.length > 0) {
                pool.write(specs[i].desc, 0, specs[i].desc.length);
            }
        }
        byte[] poolBytes = pool.toByteArray();
        int bodyLen = SymbolTable.HEADER_BYTES + specs.length * SymbolTable.ENTRY_BYTES + poolBytes.length;
        byte[] img = new byte[bodyLen + SymbolTable.CHECKSUM_BYTES];
        byte[] magic = {'M', 'V', 'M', 'A', 'P', 0, 0, 1};
        System.arraycopy(magic, 0, img, 0, magic.length);
        Xxh64.putLe32(img, 8, mcCode);
        Xxh64.putLe32(img, 12, cc);
        Xxh64.putLe32(img, 16, fc);
        Xxh64.putLe32(img, 20, mc);
        Xxh64.putLe32(img, 24, poolBytes.length);
        Xxh64.putLe32(img, 28, 0);
        for (int i = 0; i < specs.length; i++) {
            int off = SymbolTable.HEADER_BYTES + i * SymbolTable.ENTRY_BYTES;
            Xxh64.putLe32(img, off, (int) specs[i].hash);
            Xxh64.putLe32(img, off + 4, (int) (specs[i].hash >>> 32));
            Xxh64.putLe32(img, off + 8, ko[i]);
            Xxh64.putLe32(img, off + 12, specs[i].key.length);
            Xxh64.putLe32(img, off + 16, no[i]);
            Xxh64.putLe32(img, off + 20, specs[i].name.length);
            Xxh64.putLe32(img, off + 24, doff[i]);
            Xxh64.putLe32(img, off + 28, specs[i].desc.length);
            Xxh64.putLe32(img, off + 32, specs[i].flags);
        }
        System.arraycopy(poolBytes, 0, img, SymbolTable.HEADER_BYTES + specs.length * SymbolTable.ENTRY_BYTES, poolBytes.length);
        byte[] digest = Blake3.hash(img, 0, bodyLen);
        System.arraycopy(digest, 0, img, bodyLen, SymbolTable.CHECKSUM_BYTES);
        return SymbolTable.parse(img);
    }

    private static void check(boolean cond, String label) {
        if (cond) {
            passed++;
        } else {
            failed++;
            System.err.println("FAIL: " + label);
        }
    }

    private static void checkEq(int expected, int actual, String label) {
        if (expected == actual) {
            passed++;
        } else {
            failed++;
            System.err.println("FAIL: " + label + " (expected=" + expected + ", actual=" + actual + ")");
        }
    }

    private static void checkEq(long expected, long actual, String label) {
        if (expected == actual) {
            passed++;
        } else {
            failed++;
            System.err.println("FAIL: " + label + " (expected=" + expected + ", actual=" + actual + ")");
        }
    }

    private static void checkEq(double expected, double actual, String label) {
        if (Double.compare(expected, actual) == 0) {
            passed++;
        } else {
            failed++;
            System.err.println("FAIL: " + label + " (expected=" + expected + ", actual=" + actual + ")");
        }
    }

    private static void checkNear(double expected, double actual, double tol, String label) {
        if (Math.abs(expected - actual) <= tol) {
            passed++;
        } else {
            failed++;
            System.err.println("FAIL: " + label + " (expected=" + expected + ", actual=" + actual + ", tol=" + tol + ")");
        }
    }

    private static void expectThrows(Class<? extends Throwable> type, String label, Runnable action) {
        try {
            action.run();
        } catch (Throwable t) {
            if (type.isInstance(t)) {
                passed++;
                return;
            }
            if (t instanceof Error) {
                throw (Error) t;
            }
            failed++;
            System.err.println("FAIL: " + label + " (expected " + type.getSimpleName() + ", got " + t + ")");
            return;
        }
        failed++;
        System.err.println("FAIL: " + label + " (expected " + type.getSimpleName() + ", nothing thrown)");
    }
}