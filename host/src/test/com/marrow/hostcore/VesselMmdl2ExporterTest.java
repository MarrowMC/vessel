package com.marrow.hostcore;

import com.marrow.hostcore.VesselMmdl2Exporter.BiomeColorEntry;
import com.marrow.hostcore.VesselMmdl2Exporter.BlockOffset;
import com.marrow.hostcore.VesselMmdl2Exporter.ExportResult;
import com.marrow.hostcore.VesselMmdl2Exporter.ExportStats;
import com.marrow.hostcore.VesselMmdl2Exporter.FastCubeResolver;
import com.marrow.hostcore.VesselMmdl2Exporter.Header;
import com.marrow.hostcore.VesselMmdl2Exporter.LegacyBlockEntry;
import com.marrow.hostcore.VesselMmdl2Exporter.Mmdl2Builder;
import com.marrow.hostcore.VesselMmdl2Exporter.Mmdl2Image;
import com.marrow.hostcore.VesselMmdl2Exporter.QuadEntry;
import com.marrow.hostcore.VesselMmdl2Exporter.QuadVertex;
import com.marrow.hostcore.VesselMmdl2Exporter.ReflectiveModelExportSource;
import com.marrow.hostcore.VesselMmdl2Exporter.StateEntry;
import com.marrow.hostcore.VesselMmdl2Exporter.StateSpec;
import com.marrow.hostcore.VesselMmdl2Exporter.TintChannelResolver;
import com.marrow.hostcore.VesselMmdl2Exporter.VariantEntry;
import com.marrow.hostcore.VesselMmdl2Exporter.VariantSpec;
import java.io.ByteArrayOutputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.lang.invoke.MethodHandles;
import java.lang.reflect.InvocationHandler;
import java.lang.reflect.Method;
import java.lang.reflect.Proxy;
import java.math.BigInteger;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.AbstractMap;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Predicate;
import java.util.zip.CRC32;

/**
 * Pure Java 8 verification suite for {@link VesselMmdl2Exporter}.
 */
public final class VesselMmdl2ExporterTest {
    private static int passed;
    private static int failed;

    private VesselMmdl2ExporterTest() {}

    /** Entry point; exits with code 0 when all checks pass and 1 otherwise. */
    public static void main(String[] args) throws Exception {
        testEmptyImage();
        testFullRoundTrip();
        testOffHeapRoundTrip();
        testTamperTruncationAndOverflow();
        testBodyStructuralValidation();
        testUnpackBakedQuad32();
        testCullFaceMask();
        testCoversUnitFaceRejectsPartialDiamondAndNonConvexQuads();
        testCubeFaceWinding();
        testDeduplicationAndScale();
        testMthGetSeedAndOffsetParity();
        testReflectiveModern1211();
        testReflectiveModern2612IdentityOverrideAndFailClosed();
        testReflectiveModern2612RecordPipelineAndMissingBindingsWarn();
        testNestedWeightedMultiPartExpansionAndCap();
        testNestedWeightedMultiPartWeightNormalization();
        testWeightedMultiPartAlternativeQuadLimit();
        testReflectiveModernErrorReporting();
        testReflectiveLegacy1710();
        testReflectiveLegacy1710RealMappings();
        testExportIntoOffHeapIfReady1211AndReloadGenDedup();
        testExportIntoOffHeapIfReady2612AndLegacy17();
        testExportIntoOffHeapIfReadyPerOffsetReloadGuard();
        testExportIntoOffHeapIfReadySerializedAcrossClearReloadGuard();
        testExportIntoOffHeapIfReadyAbortsOnFailedRegistryRead();
        testEmptyBiomeSemanticTintsReplaceBiomesAndFancyLeavesProbe();
        testStaticHygiene();

        System.out.println("[VesselMmdl2ExporterTest] passed=" + passed + " failed=" + failed);
        if (failed != 0) {
            System.exit(1);
        }
    }

    // -------------------------------------------------------------------------
    // 1. Empty image
    // -------------------------------------------------------------------------

    private static void testEmptyImage() {
        Mmdl2Builder b = new Mmdl2Builder();
        byte[] raw = b.build();
        checkEq(32, raw.length, "empty image is 32 bytes");
        checkEq('M', raw[0] & 0xFF, "magic byte 0");
        checkEq('M', raw[1] & 0xFF, "magic byte 1");
        checkEq('D', raw[2] & 0xFF, "magic byte 2");
        checkEq('2', raw[3] & 0xFF, "magic byte 3");

        Header h = VesselMmdl2Exporter.verify(raw);
        checkEq(VesselMmdl2Exporter.MAGIC, h.magic(), "empty magic");
        checkEq(1, h.version(), "empty version");
        checkEq(0, h.flags(), "empty flags");
        checkEq(0L, h.stateCount(), "empty states");
        checkEq(0L, h.variantCount(), "empty variants");
        checkEq(0L, h.quadCount(), "empty quads");
        checkEq(0L, h.biomeCount(), "empty biomes");
        checkEq(32L, h.totalBytes(), "empty totalBytes");
        checkEq(32L, h.statesOffset(), "empty statesOffset");
        checkEq(32L, h.variantsOffset(), "empty variantsOffset");
        checkEq(32L, h.quadsOffset(), "empty quadsOffset");
        checkEq(32L, h.biomesOffset(), "empty biomesOffset");

        checkEq(1, Xxh64.le32(raw, 4), "raw LE u32 version");
        checkEq(0, Xxh64.le32(raw, 8), "raw LE u32 flags");
        checkEq(32, Xxh64.le32(raw, 28), "raw LE u32 total_bytes");
        CRC32 crc = new CRC32();
        crc.update(raw, 0, raw.length);
        int expectedCrc = (int) crc.getValue();
        checkEq(expectedCrc, VesselMmdl2Exporter.computeCrc32(raw), "empty external IEEE CRC-32");
        VesselMmdl2Exporter.verify(raw, expectedCrc);
    }

    // -------------------------------------------------------------------------
    // 2. Full round-trip (air, cube, cross flower, 3-variant grass, stair, 3 biomes)
    // -------------------------------------------------------------------------

    private static void testFullRoundTrip() {
        Mmdl2Builder b = new Mmdl2Builder().setPackFlags(VesselMmdl2Exporter.PACK_FLAG_NETHER_SHADE);

        // State 0: air (empty).
        int sAir = b.addEmptyState();
        checkEq(0, sAir, "air state id");

        // State 1: stone full cube (6 faces).
        List<QuadEntry> cubeQuads = makeUnitCube(0.0f, 0.0f, 0.0625f, 0.0625f, VesselMmdl2Exporter.TINT_NONE, true, 0);
        int sCube = b.addState(StateSpec.single(
            VesselMmdl2Exporter.PASS_SOLID,
            VesselMmdl2Exporter.STATE_FLAG_OPAQUE_FULL,
            7,
            VesselMmdl2Exporter.CULL_MASK_ALL,
            cubeQuads
        ));
        checkEq(1, sCube, "cube state id");

        // State 2: 2-quad cross flower with OFFSET_XZ.
        List<QuadEntry> flowerQuads = Arrays.asList(
            makeQuad(0.15f, 0f, 0.15f, 0.15f, 1f, 0.15f, 0.85f, 1f, 0.85f, 0.85f, 0f, 0.85f,
                0.1f, 0.2f, 0.1625f, 0.2625f,
                VesselMmdl2Exporter.FACE_NONE, VesselMmdl2Exporter.TINT_GRASS, false,
                VesselMmdl2Exporter.SPRITE_FLAG_CUTOUT),
            makeQuad(0.15f, 0f, 0.85f, 0.15f, 1f, 0.85f, 0.85f, 1f, 0.15f, 0.85f, 0f, 0.15f,
                0.1f, 0.2f, 0.1625f, 0.2625f,
                VesselMmdl2Exporter.FACE_NONE, VesselMmdl2Exporter.TINT_GRASS, false,
                VesselMmdl2Exporter.SPRITE_FLAG_CUTOUT)
        );
        int sFlower = b.addState(StateSpec.single(
            VesselMmdl2Exporter.PASS_CUTOUT,
            VesselMmdl2Exporter.STATE_FLAG_OFFSET_XZ,
            VesselMmdl2Exporter.NO_FAST_CUBE,
            0,
            flowerQuads
        ));
        checkEq(2, sFlower, "flower state id");

        // State 3: weighted 3-variant grass (weights 10, 5, 1).
        VariantSpec gv0 = VariantSpec.of(10, 0, makeUnitCube(0.2f, 0f, 0.25f, 0.05f, VesselMmdl2Exporter.TINT_GRASS, true, 0));
        VariantSpec gv1 = VariantSpec.of(5, 0, makeUnitCube(0.3f, 0f, 0.35f, 0.05f, VesselMmdl2Exporter.TINT_GRASS, true, 0));
        VariantSpec gv2 = VariantSpec.of(1, 0, makeUnitCube(0.4f, 0f, 0.45f, 0.05f, VesselMmdl2Exporter.TINT_GRASS, true, 0));
        int sGrass = b.addState(StateSpec.of(
            VesselMmdl2Exporter.PASS_CUTOUT_MIPPED,
            VesselMmdl2Exporter.STATE_FLAG_RANDOM_VARIANT,
            VesselMmdl2Exporter.NO_FAST_CUBE,
            Arrays.asList(gv0, gv1, gv2)
        ));
        checkEq(3, sGrass, "grass state id");

        // State 4: 6-face stair (bottom -Y full, south +Z full, 4 partial faces).
        List<QuadEntry> stairQuads = Arrays.asList(
            VesselMmdl2Exporter.buildCubeFaceQuad(VesselMmdl2Exporter.FACE_DOWN, 0.5f, 0.5f, 0.6f, 0.6f, 0, true, 0),
            VesselMmdl2Exporter.buildCubeFaceQuad(VesselMmdl2Exporter.FACE_SOUTH, 0.5f, 0.5f, 0.6f, 0.6f, 0, true, 0),
            makeQuad(0f, 1f, 0.5f, 0f, 1f, 1f, 1f, 1f, 1f, 1f, 1f, 0.5f,
                0.5f, 0.5f, 0.6f, 0.55f, VesselMmdl2Exporter.FACE_UP, 0, true, 0),
            makeQuad(1f, 0.5f, 0f, 1f, 0f, 0f, 0f, 0f, 0f, 0f, 0.5f, 0f,
                0.5f, 0.5f, 0.6f, 0.55f, VesselMmdl2Exporter.FACE_NORTH, 0, true, 0),
            makeQuad(0f, 0.5f, 0f, 0f, 0f, 0f, 0f, 0f, 1f, 0f, 0.5f, 1f,
                0.5f, 0.5f, 0.6f, 0.55f, VesselMmdl2Exporter.FACE_WEST, 0, true, 0),
            makeQuad(1f, 0.5f, 1f, 1f, 0f, 1f, 1f, 0f, 0f, 1f, 0.5f, 0f,
                0.5f, 0.5f, 0.6f, 0.55f, VesselMmdl2Exporter.FACE_EAST, 0, true, 0)
        );
        int stairOccMask = VesselMmdl2Exporter.computeOccludingFaceMask(stairQuads);
        checkEq((1 << VesselMmdl2Exporter.FACE_DOWN) | (1 << VesselMmdl2Exporter.FACE_SOUTH), stairOccMask,
            "stair occluding mask = DOWN | SOUTH");
        int stairCullMask = VesselMmdl2Exporter.computeCullFaceMask(stairQuads);
        checkEq(VesselMmdl2Exporter.CULL_MASK_ALL, stairCullMask, "stair carries cullable quads on all 6 faces");
        int sStair = b.addState(StateSpec.of(
            VesselMmdl2Exporter.PASS_SOLID,
            0,
            VesselMmdl2Exporter.NO_FAST_CUBE,
            0xFF336699,
            Collections.singletonList(VariantSpec.of(1, stairCullMask, stairQuads))
        ));
        checkEq(4, sStair, "stair state id");

        // 3 biomes: plains, swamp, desert.
        b.addBiomeRgb(0x91BD59, 0x77AB2F, 0x3F76E4);
        b.addBiomeRgb(0x6A7039, 0x6A7039, 0x617B64);
        b.addBiomeRgb(0xBFB755, 0xAEA42A, 0x32A598);

        byte[] raw = b.build();
        long expectedStates = 5;
        long expectedVariants = 1 + 1 + 3 + 1;
        long expectedQuads = 6 + 2 + 18 + 6;
        long expectedBiomes = 3;
        checkEq(16, VesselMmdl2Exporter.STATE_ENTRY_BYTES, "STATE_ENTRY_BYTES == 16");
        checkEq(10, VesselMmdl2Exporter.VARIANT_ENTRY_BYTES, "VARIANT_ENTRY_BYTES == 10");
        checkEq(13, VesselMmdl2Exporter.VERTEX_BYTES, "VERTEX_BYTES == 13");
        checkEq(56, VesselMmdl2Exporter.QUAD_ENTRY_BYTES, "QUAD_ENTRY_BYTES == 56");
        checkEq(12, VesselMmdl2Exporter.BIOME_ENTRY_BYTES, "BIOME_ENTRY_BYTES == 12");

        long expectedTotal = 32L
            + expectedStates * 16L
            + expectedVariants * 10L
            + expectedQuads * 56L
            + expectedBiomes * 12L;

        checkEq(expectedTotal, raw.length, "full round-trip total byte length");
        checkEq(0x32444D4D, Xxh64.le32(raw, 0), "raw LE magic");
        checkEq(1, Xxh64.le32(raw, 4), "raw LE version");
        checkEq(VesselMmdl2Exporter.PACK_FLAG_NETHER_SHADE, Xxh64.le32(raw, 8), "raw LE flags");
        checkEq((int) expectedStates, Xxh64.le32(raw, 12), "raw LE state_count");
        checkEq((int) expectedVariants, Xxh64.le32(raw, 16), "raw LE variant_count");
        checkEq((int) expectedQuads, Xxh64.le32(raw, 20), "raw LE quad_count");
        checkEq((int) expectedBiomes, Xxh64.le32(raw, 24), "raw LE biome_count");
        checkEq((int) expectedTotal, Xxh64.le32(raw, 28), "raw LE total_bytes");

        CRC32 crc = new CRC32();
        crc.update(raw, 0, raw.length);
        int expectedCrc = (int) crc.getValue();
        checkEq(expectedCrc, VesselMmdl2Exporter.computeCrc32(raw), "external IEEE CRC-32 matches");
        VesselMmdl2Exporter.verify(raw, expectedCrc);

        Mmdl2Image img = VesselMmdl2Exporter.decode(raw);
        Header h = img.header();
        checkEq(VesselMmdl2Exporter.PACK_FLAG_NETHER_SHADE, h.flags(), "decoded header nether flag");
        checkEq(32L, h.statesOffset(), "statesOffset");
        checkEq(32L + 80L, h.variantsOffset(), "variantsOffset");
        checkEq(32L + 80L + 60L, h.quadsOffset(), "quadsOffset");
        checkEq(32L + 80L + 60L + expectedQuads * 56L, h.biomesOffset(), "biomesOffset");

        // Verify decoded states.
        StateEntry eAir = img.state(0);
        checkEq(0L, eAir.firstVariant(), "air firstVariant");
        checkEq(0, eAir.variantCount(), "air variantCount");

        StateEntry eCube = img.state(1);
        checkEq(0L, eCube.firstVariant(), "cube firstVariant");
        checkEq(1, eCube.variantCount(), "cube variantCount");
        checkEq(VesselMmdl2Exporter.PASS_SOLID, eCube.renderPass(), "cube pass");
        checkEq(VesselMmdl2Exporter.STATE_FLAG_OPAQUE_FULL, eCube.flags(), "cube flags");
        checkEq(7, eCube.fastCubeId(), "cube fastCubeId");
        checkEq(0, eCube.reserved(), "cube reserved");

        StateEntry eFlower = img.state(2);
        checkEq(1L, eFlower.firstVariant(), "flower firstVariant");
        checkEq(1, eFlower.variantCount(), "flower variantCount");
        checkEq(VesselMmdl2Exporter.PASS_CUTOUT, eFlower.renderPass(), "flower pass");
        checkEq(VesselMmdl2Exporter.STATE_FLAG_OFFSET_XZ, eFlower.flags(), "flower flags");
        VariantEntry vFlower = img.variant(1);
        checkEq(2, vFlower.quadCount(), "flower quadCount");
        QuadEntry qFlower0 = img.quad((int) vFlower.firstQuad());
        checkEq(VesselMmdl2Exporter.FACE_NONE, qFlower0.cullFace(), "flower cullFace none");
        checkEq(VesselMmdl2Exporter.TINT_GRASS, qFlower0.tintChannel(), "flower tint grass");
        check(!qFlower0.shade(), "flower unshaded");
        checkEq(VesselMmdl2Exporter.SPRITE_FLAG_CUTOUT, qFlower0.spriteFlags(), "flower spriteFlags cutout");
        checkEq(flowerQuads.get(0), qFlower0, "flower quad 0 exact round-trip");

        StateEntry eGrass = img.state(3);
        checkEq(2L, eGrass.firstVariant(), "grass firstVariant");
        checkEq(3, eGrass.variantCount(), "grass variantCount");
        checkEq(10, img.variant(2).weight(), "grass v0 weight");
        checkEq(5, img.variant(3).weight(), "grass v1 weight");
        checkEq(1, img.variant(4).weight(), "grass v2 weight");

        StateEntry eStair = img.state(4);
        checkEq(5L, eStair.firstVariant(), "stair firstVariant");
        checkEq(0xFF336699, eStair.constantTintAbgr8(), "stair constantTintAbgr8");
        checkEq(stairCullMask, img.variant(5).cullFaceMask(), "stair cullFaceMask");
        checkEq(0xFFFFFFFF, eCube.constantTintAbgr8(), "default constantTintAbgr8 is white");

        // Verify biomes (ABGR8 = 0xFFBBGGRR).
        BiomeColorEntry plains = img.biome(0);
        checkEq(0xFF59BD91, plains.grassAbgr8(), "plains grass ABGR8");
        checkEq(0xFF2FAB77, plains.foliageAbgr8(), "plains foliage ABGR8");
        checkEq(0xFFE4763F, plains.waterAbgr8(), "plains water ABGR8");
        checkEq(0x91BD59, VesselMmdl2Exporter.abgr8ToRgb(plains.grassAbgr8()), "plains grass RGB round-trip");
        checkEq(0x80332211, VesselMmdl2Exporter.argbToAbgr8(0x80112233), "argbToAbgr8");
        checkEq(0xFF647B61, img.biome(1).waterAbgr8(), "swamp water ABGR8");
        checkEq(0xFF98A532, img.biome(2).waterAbgr8(), "desert water ABGR8");
    }

    // -------------------------------------------------------------------------
    // 3. OffHeapRegion round-trip
    // -------------------------------------------------------------------------

    private static void testOffHeapRoundTrip() {
        NativeBackend backend = NativeBackend.create();
        Mmdl2Builder b = new Mmdl2Builder();
        b.addState(StateSpec.single(
            VesselMmdl2Exporter.PASS_SOLID,
            VesselMmdl2Exporter.STATE_FLAG_OPAQUE_FULL,
            1,
            VesselMmdl2Exporter.CULL_MASK_ALL,
            makeUnitCube(0f, 0f, 1f, 1f, 0, true, 0)
        ));
        b.addBiomeRgb(0x112233, 0x445566, 0x778899);

        byte[] expected = b.build();
        OffHeapRegion region = b.buildOffHeap(backend);
        check(region.byteSize() >= expected.length, "off-heap region size");
        Header oh = VesselMmdl2Exporter.decodeHeader(region, 0L);
        checkEq(expected.length, (int) oh.totalBytes(), "off-heap decodeHeader totalBytes");
        Header vh = VesselMmdl2Exporter.verify(region, 0L, expected.length);
        checkEq(oh, vh, "off-heap verify matches decodeHeader");

        // Write at a non-zero aligned offset via buildInto.
        OffHeapRegion big = backend.allocAligned(expected.length + 128L, HostAbi.ALIGNMENT);
        int written = b.buildInto(big, 64L);
        checkEq(expected.length, written, "buildInto written bytes");
        byte[] copy = new byte[expected.length];
        big.getBytes(64L, copy, 0, copy.length);
        check(Arrays.equals(expected, copy), "buildInto bytes identical to build()");
        VesselMmdl2Exporter.verify(big, 64L, expected.length);

        // Overflowing offset rejected.
        expectIae("buildInto past end", () -> b.buildInto(big, 129L));
        expectIae("buildInto negative offset", () -> b.buildInto(big, -1L));
        expectIae("verify off-heap past end", () -> VesselMmdl2Exporter.verify(big, 129L, expected.length));
    }

    // -------------------------------------------------------------------------
    // 4. Tamper, truncation, trailing bytes, overflow
    // -------------------------------------------------------------------------

    private static void testTamperTruncationAndOverflow() {
        Mmdl2Builder b = new Mmdl2Builder();
        b.addState(StateSpec.single(0, 0, VesselMmdl2Exporter.NO_FAST_CUBE, 0,
            makeUnitCube(0f, 0f, 0.5f, 0.5f, 0, true, 0)));
        b.addBiomeRgb(0xABCDEF, 0x123456, 0x654321);
        byte[] good = b.build();
        int goodCrc = VesselMmdl2Exporter.computeCrc32(good);
        Header h = VesselMmdl2Exporter.verify(good, goodCrc);

        // Flip 1 bit across header and body: external CRC-32 catches every single bit flip.
        int[] probeOffsets = new int[] {
            0, 3, 4, 8, 12, 16, 20, 24, 28, 31,
            (int) h.statesOffset(),
            (int) h.variantsOffset(),
            (int) h.quadsOffset() + 17,
            (int) h.biomesOffset() + 5,
            good.length - 1
        };
        for (int off : probeOffsets) {
            byte[] bad = good.clone();
            bad[off] ^= 0x01;
            expectIae("CRC tamper bit at offset " + off, () -> VesselMmdl2Exporter.verify(bad, goodCrc));
        }

        // Structural header checks reject magic, version, counts, and total_bytes without CRC.
        for (int off : new int[] {0, 3, 4, 12, 16, 20, 24, 28, 31}) {
            byte[] bad = good.clone();
            bad[off] ^= 0x01;
            expectIae("structural tamper at header offset " + off, () -> VesselMmdl2Exporter.verify(bad));
        }

        // Truncation.
        expectIae("null buffer", () -> VesselMmdl2Exporter.verify(null));
        expectIae("empty buffer", () -> VesselMmdl2Exporter.verify(new byte[0]));
        expectIae("31-byte buffer", () -> VesselMmdl2Exporter.verify(Arrays.copyOf(good, 31)));
        expectIae("truncated by 1", () -> VesselMmdl2Exporter.verify(Arrays.copyOf(good, good.length - 1)));
        expectIae("truncated header-only for non-empty", () -> VesselMmdl2Exporter.verify(Arrays.copyOf(good, 32)));

        // Trailing bytes.
        expectIae("trailing 1 byte", () -> VesselMmdl2Exporter.verify(Arrays.copyOf(good, good.length + 1)));

        // u32 overflow header: quad_count = 0xFFFFFFFF with crafted total_bytes = 32.
        byte[] overflowHdr = new byte[32];
        Xxh64.putLe32(overflowHdr, 0, VesselMmdl2Exporter.MAGIC);
        Xxh64.putLe32(overflowHdr, 4, 1);
        Xxh64.putLe32(overflowHdr, 8, 0);
        Xxh64.putLe32(overflowHdr, 20, 0xFFFFFFFF);
        Xxh64.putLe32(overflowHdr, 28, 32);
        expectIae("u32 overflow quad_count", () -> VesselMmdl2Exporter.decodeHeader(overflowHdr));

        // Bad magic and version.
        byte[] badMagic = good.clone();
        badMagic[0] = 'X';
        expectIae("bad magic", () -> VesselMmdl2Exporter.verify(badMagic));

        byte[] badVer = good.clone();
        Xxh64.putLe32(badVer, 4, 2);
        expectIae("bad version", () -> VesselMmdl2Exporter.verify(badVer));
    }

    // -------------------------------------------------------------------------
    // 5. Structural validation with valid CRC-32
    // -------------------------------------------------------------------------

    private static void testBodyStructuralValidation() {
        Mmdl2Builder b = new Mmdl2Builder();
        QuadEntry q = VesselMmdl2Exporter.buildCubeFaceQuad(VesselMmdl2Exporter.FACE_UP, 0f, 0f, 1f, 1f, 0, true, 0);
        b.addState(StateSpec.single(0, 0, VesselMmdl2Exporter.NO_FAST_CUBE, 0, Collections.singletonList(q)));
        byte[] good = b.build();
        Header h = VesselMmdl2Exporter.verify(good);
        int so = (int) h.statesOffset();
        int vo = (int) h.variantsOffset();
        int qo = (int) h.quadsOffset();

        expectBadMutated(good, "state first_variant oob", d -> Xxh64.putLe32(d, so, 1));
        expectBadMutated(good, "state variant_count oob", d -> putLe16(d, so + 4, 2));
        expectBadMutated(good, "state first_variant u32 max", d -> Xxh64.putLe32(d, so, 0xFFFFFFFF));
        expectBadMutated(good, "state render_pass = 4", d -> d[so + 6] = 4);
        byte[] withOcc = good.clone();
        withOcc[so + 7] = (byte) VesselMmdl2Exporter.STATE_FLAG_OCCLUDES_LIGHT;
        checkEq(VesselMmdl2Exporter.STATE_FLAG_OCCLUDES_LIGHT,
            VesselMmdl2Exporter.decode(withOcc).state(0).flags(),
            "state flag 0x40 (STATE_FLAG_OCCLUDES_LIGHT) accepted");
        expectBadMutated(good, "state reserved flag 0x80", d -> d[so + 7] = (byte) 0x80);
        expectBadMutated(good, "state pad u16 != 0", d -> putLe16(d, so + 10, 1));

        expectBadMutated(good, "variant first_quad oob", d -> Xxh64.putLe32(d, vo + 2, 1));
        expectBadMutated(good, "variant quad_count oob", d -> putLe16(d, vo + 6, 2));
        expectBadMutated(good, "variant cull_face_mask 0x40", d -> d[vo + 8] = 0x40);
        expectBadMutated(good, "variant pad != 0", d -> d[vo + 9] = 1);

        int mo = qo + 4 * VesselMmdl2Exporter.VERTEX_BYTES;
        expectBadMutated(good, "quad cull_face = 7", d -> d[mo] = 7);
        expectBadMutated(good, "quad tint_channel = 5", d -> d[mo + 1] = 5);
        expectBadMutated(good, "quad shade = 2", d -> d[mo + 2] = 2);
        expectBadMutated(good, "quad sprite_flags = 0x08", d -> d[mo + 3] = 0x08);
    }

    private interface Mutator {
        void apply(byte[] data);
    }

    private static void expectBadMutated(byte[] base, String label, Mutator m) {
        byte[] copy = base.clone();
        m.apply(copy);
        expectIae(label, () -> VesselMmdl2Exporter.verify(copy));
    }

    // -------------------------------------------------------------------------
    // 6. unpackBakedQuad32
    // -------------------------------------------------------------------------

    private static void testUnpackBakedQuad32() {
        // Exact quantization endpoints matching mmdl2_pos_encode (bias=16384, scale=4096).
        checkEq(12288, VesselMmdl2Exporter.quantizePos(-1.0f), "quantizePos(-1.0)");
        checkEq(16384, VesselMmdl2Exporter.quantizePos(0.0f), "quantizePos(0.0)");
        checkEq(16384, VesselMmdl2Exporter.quantizePos(-0.0f), "quantizePos(-0.0)");
        checkEq(16640, VesselMmdl2Exporter.quantizePos(0.0625f), "quantizePos(1/16) exact");
        checkEq(20480, VesselMmdl2Exporter.quantizePos(1.0f), "quantizePos(1.0)");
        checkEq(24576, VesselMmdl2Exporter.quantizePos(2.0f), "quantizePos(2.0)");
        checkEq(0, VesselMmdl2Exporter.quantizePos(-9.5f), "quantizePos clamps low at -4.0");
        checkEq(65535, VesselMmdl2Exporter.quantizePos(20.0f), "quantizePos clamps high at 65535");
        checkEq(0, VesselMmdl2Exporter.quantizeUv(-0.25f), "quantizeUv clamps low");
        checkEq(65535, VesselMmdl2Exporter.quantizeUv(1.75f), "quantizeUv clamps high");

        // Random accuracy sweep: pos error <= 5e-5, uv error <= 2e-5.
        Random rng = new Random(0x5EED1234L);
        float maxPosErr = 0f;
        float maxUvErr = 0f;
        int nUp = VesselMmdl2Exporter.packNormal((byte) 0, (byte) 127, (byte) 0);
        for (int t = 0; t < 250; t++) {
            int[] raw = new int[32];
            float[][] expPos = new float[4][3];
            float[][] expUv = new float[4][2];
            for (int v = 0; v < 4; v++) {
                float x = -1.0f + rng.nextFloat() * 3.0f;
                float y = -1.0f + rng.nextFloat() * 3.0f;
                float z = -1.0f + rng.nextFloat() * 3.0f;
                float u = rng.nextFloat();
                float w = rng.nextFloat();
                expPos[v][0] = x;
                expPos[v][1] = y;
                expPos[v][2] = z;
                expUv[v][0] = u;
                expUv[v][1] = w;
                writeBakedVert(raw, v, x, y, z, 0xFFFFFFFF, u, w, 0x00F000F0, nUp);
            }
            QuadVertex[] qv = VesselMmdl2Exporter.unpackBakedQuad32(raw);
            for (int v = 0; v < 4; v++) {
                maxPosErr = Math.max(maxPosErr, Math.abs(qv[v].posX() - expPos[v][0]));
                maxPosErr = Math.max(maxPosErr, Math.abs(qv[v].posY() - expPos[v][1]));
                maxPosErr = Math.max(maxPosErr, Math.abs(qv[v].posZ() - expPos[v][2]));
                maxUvErr = Math.max(maxUvErr, Math.abs(qv[v].texU() - expUv[v][0]));
                maxUvErr = Math.max(maxUvErr, Math.abs(qv[v].texV() - expUv[v][1]));
                checkEq(0, qv[v].nx(), "preserved nx");
                checkEq(127, qv[v].ny(), "preserved ny");
                checkEq(0, qv[v].nz(), "preserved nz");
            }
        }
        // Half-LSB of scale 4096 is 1/8192 = 1.220703125e-4; every 1/16 pixel is exact.
        check(maxPosErr <= (1.0f / 8192.0f) + 1e-6f, "max pos error <= 1/8192 (got " + maxPosErr + ")");
        check(maxUvErr <= 2e-5f, "max uv error <= 2e-5 (got " + maxUvErr + ")");

        // -128 normal byte clamped to -127.
        int[] rawNeg = new int[32];
        int nMin = (0x80) | (0x80 << 8) | (0x80 << 16);
        for (int v = 0; v < 4; v++) {
            writeBakedVert(rawNeg, v, 0f, 0f, 0f, 0, 0f, 0f, 0, nMin);
        }
        QuadVertex[] qNeg = VesselMmdl2Exporter.unpackBakedQuad32(rawNeg);
        checkEq(-127, qNeg[0].nx(), "nx -128 clamped to -127");
        checkEq(-127, qNeg[0].ny(), "ny -128 clamped to -127");
        checkEq(-127, qNeg[0].nz(), "nz -128 clamped to -127");

        // Auto-computed face normal when packedNormal == 0 (or only high pad byte set).
        int[] rawZeroN = new int[32];
        writeBakedVert(rawZeroN, 0, 0f, 1f, 0f, 0, 0f, 0f, 0, 0);
        writeBakedVert(rawZeroN, 1, 0f, 1f, 1f, 0, 0f, 1f, 0, 0xFF000000);
        writeBakedVert(rawZeroN, 2, 1f, 1f, 1f, 0, 1f, 1f, 0, 0);
        writeBakedVert(rawZeroN, 3, 1f, 1f, 0f, 0, 1f, 0f, 0, 0);
        QuadVertex[] qUp = VesselMmdl2Exporter.unpackBakedQuad32(rawZeroN);
        for (int v = 0; v < 4; v++) {
            checkEq(0, qUp[v].nx(), "auto +Y nx v=" + v);
            checkEq(127, qUp[v].ny(), "auto +Y ny v=" + v);
            checkEq(0, qUp[v].nz(), "auto +Y nz v=" + v);
        }

        // Clamped out-of-range coordinates still compute accurate direction from raw coords.
        int[] rawTilted = new int[32];
        writeBakedVert(rawTilted, 0, -2f, 0f, 0f, 0, 0f, 0f, 0, 0);
        writeBakedVert(rawTilted, 1, -2f, 0f, 1f, 0, 0f, 1f, 0, 0);
        writeBakedVert(rawTilted, 2, -1f, 1f, 1f, 0, 1f, 1f, 0, 0);
        writeBakedVert(rawTilted, 3, -1f, 1f, 0f, 0, 1f, 0f, 0, 0);
        QuadVertex[] qTilt = VesselMmdl2Exporter.unpackBakedQuad32(rawTilted);
        // e1 = (0,0,1), e2 = (1,1,1) -> e1 x e2 = (-1, 1, 0) -> (-90, 90, 0).
        checkEq(12288, qTilt[0].x(), "clamped -2f -> -1.0 (12288)");
        checkEq(-90, qTilt[0].nx(), "tilted nx");
        checkEq(90, qTilt[0].ny(), "tilted ny");
        checkEq(0, qTilt[0].nz(), "tilted nz");

        // Degenerate first triangle falls back to (v0, v2, v3).
        int[] rawDeg = new int[32];
        writeBakedVert(rawDeg, 0, 0f, 0f, 0f, 0, 0f, 0f, 0, 0);
        writeBakedVert(rawDeg, 1, 0f, 0f, 0f, 0, 0f, 0f, 0, 0);
        writeBakedVert(rawDeg, 2, 1f, 0f, 0f, 0, 1f, 0f, 0, 0);
        writeBakedVert(rawDeg, 3, 1f, 1f, 0f, 0, 1f, 1f, 0, 0);
        QuadVertex[] qDeg = VesselMmdl2Exporter.unpackBakedQuad32(rawDeg);
        checkEq(0, qDeg[0].nx(), "deg fallback nx");
        checkEq(0, qDeg[0].ny(), "deg fallback ny");
        checkEq(127, qDeg[0].nz(), "deg fallback nz (+Z)");

        // Fully collinear returns (0, 0, 0).
        int[] rawCol = new int[32];
        QuadVertex[] qCol = VesselMmdl2Exporter.unpackBakedQuad32(rawCol);
        checkEq(0, qCol[0].nx(), "collinear nx");
        checkEq(0, qCol[0].ny(), "collinear ny");
        checkEq(0, qCol[0].nz(), "collinear nz");

        // NaN and Inf rejection across x, y, z, u, v.
        float[] badFloats = new float[] {Float.NaN, Float.POSITIVE_INFINITY, Float.NEGATIVE_INFINITY};
        int[] floatSlots = new int[] {0, 1, 2, 4, 5};
        for (float bf : badFloats) {
            for (int v = 0; v < 4; v++) {
                for (int slot : floatSlots) {
                    int[] arr = new int[32];
                    arr[v * 8 + slot] = Float.floatToRawIntBits(bf);
                    expectIae("reject " + bf + " at v" + v + "[" + slot + "]",
                        () -> VesselMmdl2Exporter.unpackBakedQuad32(arr));
                }
            }
        }
        expectIae("null verts", () -> VesselMmdl2Exporter.unpackBakedQuad32(null));
        expectIae("len 31", () -> VesselMmdl2Exporter.unpackBakedQuad32(new int[31]));
        expectIae("len 33", () -> VesselMmdl2Exporter.unpackBakedQuad32(new int[33]));
        expectIae("bad slice offset", () -> VesselMmdl2Exporter.unpackBakedQuad32(new int[40], 9));
    }

    // -------------------------------------------------------------------------
    // 7. computeCullFaceMask edge cases & cube face winding
    // -------------------------------------------------------------------------

    private static void testCullFaceMask() {
        // Cutout full face must NOT occlude, though it carries a cullable FACE_UP quad.
        QuadEntry cutoutUp = VesselMmdl2Exporter.buildCubeFaceQuad(
            VesselMmdl2Exporter.FACE_UP, 0f, 0f, 1f, 1f, 0, true, VesselMmdl2Exporter.SPRITE_FLAG_CUTOUT);
        checkEq(0, VesselMmdl2Exporter.computeOccludingFaceMask(Collections.singletonList(cutoutUp)),
            "cutout face does not occlude");
        checkEq(1 << VesselMmdl2Exporter.FACE_UP,
            VesselMmdl2Exporter.computeCullFaceMask(Collections.singletonList(cutoutUp)),
            "cutout face still sets mmdl2_variant_cull_mask bit");

        // Triangle with full [0,1]x[0,1] bbox (v3 duplicates v0) has area 0.5 -> must NOT occlude.
        QuadEntry tri = makeQuad(0f, 1f, 0f, 0f, 1f, 1f, 1f, 1f, 1f, 0f, 1f, 0f,
            0f, 0f, 1f, 1f, VesselMmdl2Exporter.FACE_UP, 0, true, 0);
        checkEq(0, VesselMmdl2Exporter.computeOccludingFaceMask(Collections.singletonList(tri)),
            "diagonal triangle does not occlude");

        // Unculled full face (FACE_NONE) does not set any cardinal bit.
        QuadEntry unculled = makeQuad(0f, 1f, 0f, 0f, 1f, 1f, 1f, 1f, 1f, 1f, 1f, 0f,
            0f, 0f, 1f, 1f, VesselMmdl2Exporter.FACE_NONE, 0, true, 0);
        checkEq(0, VesselMmdl2Exporter.computeCullFaceMask(Collections.singletonList(unculled)),
            "FACE_NONE does not set cull mask");
    }

    private static QuadEntry makeFaceProjectedQuad(
        int face, float u0, float v0, float u1, float v1, float u2, float v2, float u3, float v3
    ) {
        int axis = face / 2;
        float fixed = (face & 1) == 0 ? 0f : 1f;
        float[] p0 = faceTo3D(axis, fixed, u0, v0);
        float[] p1 = faceTo3D(axis, fixed, u1, v1);
        float[] p2 = faceTo3D(axis, fixed, u2, v2);
        float[] p3 = faceTo3D(axis, fixed, u3, v3);
        return makeQuad(
            p0[0], p0[1], p0[2],
            p1[0], p1[1], p1[2],
            p2[0], p2[1], p2[2],
            p3[0], p3[1], p3[2],
            0f, 0f, 1f, 1f, face, 0, true, 0);
    }

    private static float[] faceTo3D(int axis, float fixed, float u, float v) {
        if (axis == 0) {
            return new float[] {u, fixed, v};
        }
        if (axis == 1) {
            return new float[] {u, v, fixed};
        }
        return new float[] {fixed, u, v};
    }

    private static void testCoversUnitFaceRejectsPartialDiamondAndNonConvexQuads() {
        // 1. Diamond (-0.25,0.5), (0.5,-0.25), (1.25,0.5), (0.5,1.25) spans [0,1] on both axes
        //    and has area 1.125, yet misses all four corners. Reject on all 6 faces (both windings).
        for (int face = 0; face < VesselMmdl2Exporter.FACE_COUNT; face++) {
            QuadEntry ccw = makeFaceProjectedQuad(face, -0.25f, 0.5f, 0.5f, -0.25f, 1.25f, 0.5f, 0.5f, 1.25f);
            QuadEntry cw = makeFaceProjectedQuad(face, -0.25f, 0.5f, 0.5f, 1.25f, 1.25f, 0.5f, 0.5f, -0.25f);
            checkEq(0, VesselMmdl2Exporter.computeOccludingFaceMask(Collections.singletonList(ccw)),
                "partial diamond CCW does not occlude face " + face);
            checkEq(0, VesselMmdl2Exporter.computeOccludingFaceMask(Collections.singletonList(cw)),
                "partial diamond CW does not occlude face " + face);

            // 5 full faces + 1 partial diamond face must NOT report CULL_MASK_ALL.
            List<QuadEntry> fivePlusDiamond = new ArrayList<QuadEntry>(6);
            for (int f = 0; f < VesselMmdl2Exporter.FACE_COUNT; f++) {
                if (f == face) {
                    fivePlusDiamond.add(ccw);
                } else {
                    fivePlusDiamond.add(VesselMmdl2Exporter.buildCubeFaceQuad(f, 0f, 0f, 1f, 1f, 0, true, 0));
                }
            }
            checkEq(VesselMmdl2Exporter.CULL_MASK_ALL & ~(1 << face),
                VesselMmdl2Exporter.computeOccludingFaceMask(fivePlusDiamond),
                "5 full + 1 diamond clears face " + face + " bit");

            // Minimal covering diamond (-0.5,0.5), (0.5,-0.5), (1.5,0.5), (0.5,1.5) contains all 4 corners.
            QuadEntry coverCcw = makeFaceProjectedQuad(face, -0.5f, 0.5f, 0.5f, -0.5f, 1.5f, 0.5f, 0.5f, 1.5f);
            QuadEntry coverCw = makeFaceProjectedQuad(face, -0.5f, 0.5f, 0.5f, 1.5f, 1.5f, 0.5f, 0.5f, -0.5f);
            checkEq(1 << face, VesselMmdl2Exporter.computeOccludingFaceMask(Collections.singletonList(coverCcw)),
                "covering diamond CCW occludes face " + face);
            checkEq(1 << face, VesselMmdl2Exporter.computeOccludingFaceMask(Collections.singletonList(coverCw)),
                "covering diamond CW occludes face " + face);
        }

        // 2. Diamond one quantized step smaller than the minimal cover misses the corners -> rejected.
        float step = 1.0f / (float) VesselMmdl2Exporter.POS_SCALE;
        QuadEntry barelyShort = makeFaceProjectedQuad(
            VesselMmdl2Exporter.FACE_UP, -0.5f + step, 0.5f, 0.5f, -0.5f, 1.5f, 0.5f, 0.5f, 1.5f);
        checkEq(0, VesselMmdl2Exporter.computeOccludingFaceMask(Collections.singletonList(barelyShort)),
            "diamond 1 quant step short of corner rejected");

        // 3. Concave dart/arrowhead, self-intersecting bowtie, collinear, and folded-back quads rejected
        //    (all coordinates kept within vanilla [-1.0, 2.0] so clampVanillaPos leaves geometry exact).
        QuadEntry concave = makeFaceProjectedQuad(
            VesselMmdl2Exporter.FACE_UP, -1f, -1f, 2f, -1f, 0.25f, 0.25f, -1f, 2f);
        checkEq(0, VesselMmdl2Exporter.computeOccludingFaceMask(Collections.singletonList(concave)),
            "concave dart rejected");
        QuadEntry concaveDirect = QuadEntry.of(new QuadVertex[] {
            QuadVertex.ofQuantized(VesselMmdl2Exporter.quantizePos(-0.5f), VesselMmdl2Exporter.QUANT_ONE,
                VesselMmdl2Exporter.quantizePos(-0.5f), 0, 0, (byte) 0, (byte) 127, (byte) 0),
            QuadVertex.ofQuantized(VesselMmdl2Exporter.quantizePos(4.0f), VesselMmdl2Exporter.QUANT_ONE,
                VesselMmdl2Exporter.quantizePos(-0.5f), 0, 0, (byte) 0, (byte) 127, (byte) 0),
            QuadVertex.ofQuantized(VesselMmdl2Exporter.quantizePos(1.25f), VesselMmdl2Exporter.QUANT_ONE,
                VesselMmdl2Exporter.quantizePos(1.25f), 0, 0, (byte) 0, (byte) 127, (byte) 0),
            QuadVertex.ofQuantized(VesselMmdl2Exporter.quantizePos(-0.5f), VesselMmdl2Exporter.QUANT_ONE,
                VesselMmdl2Exporter.quantizePos(4.0f), 0, 0, (byte) 0, (byte) 127, (byte) 0)
        }, VesselMmdl2Exporter.FACE_UP, 0, true, 0);
        checkEq(0, VesselMmdl2Exporter.computeOccludingFaceMask(Collections.singletonList(concaveDirect)),
            "large nonconvex quad rejected even when containing all four corners");
        QuadEntry bowtie = makeFaceProjectedQuad(
            VesselMmdl2Exporter.FACE_UP, -1f, -1f, 2f, 2f, 2f, -1f, -1f, 2f);
        checkEq(0, VesselMmdl2Exporter.computeOccludingFaceMask(Collections.singletonList(bowtie)),
            "self-intersecting bowtie rejected");
        QuadEntry collinear = makeFaceProjectedQuad(
            VesselMmdl2Exporter.FACE_UP, 0f, 0f, 1f, 1f, 2f, 2f, 0.5f, 0.5f);
        checkEq(0, VesselMmdl2Exporter.computeOccludingFaceMask(Collections.singletonList(collinear)),
            "collinear quad rejected");
        QuadEntry folded = makeFaceProjectedQuad(
            VesselMmdl2Exporter.FACE_UP, 0f, 0f, 2f, 0f, 0f, 2f, 1f, 1f);
        checkEq(0, VesselMmdl2Exporter.computeOccludingFaceMask(Collections.singletonList(folded)),
            "folded-back collinear reversal rejected");
        QuadEntry oppositeDup = makeFaceProjectedQuad(
            VesselMmdl2Exporter.FACE_UP, 0f, 0f, 2f, 0f, 0f, 0f, 0f, 2f);
        checkEq(0, VesselMmdl2Exporter.computeOccludingFaceMask(Collections.singletonList(oppositeDup)),
            "opposite-vertex duplicate rejected");

        // 4. Oversized rectangle and degenerate triangle fully covering [0,1]^2 accepted; short triangle rejected.
        QuadEntry bigRect = makeFaceProjectedQuad(
            VesselMmdl2Exporter.FACE_UP, -0.25f, -0.25f, 1.25f, -0.25f, 1.25f, 1.25f, -0.25f, 1.25f);
        checkEq(1 << VesselMmdl2Exporter.FACE_UP,
            VesselMmdl2Exporter.computeOccludingFaceMask(Collections.singletonList(bigRect)),
            "oversized rectangle occludes");
        QuadEntry bigTri = makeFaceProjectedQuad(
            VesselMmdl2Exporter.FACE_UP, 0f, 0f, 2f, 0f, 0f, 2f, 0f, 0f);
        checkEq(1 << VesselMmdl2Exporter.FACE_UP,
            VesselMmdl2Exporter.computeOccludingFaceMask(Collections.singletonList(bigTri)),
            "covering triangle with duplicated 4th vertex occludes");
        QuadEntry shortTri = makeFaceProjectedQuad(
            VesselMmdl2Exporter.FACE_UP, 0f, 0f, 1.5f, 0f, 0f, 1.5f, 0f, 0f);
        checkEq(0, VesselMmdl2Exporter.computeOccludingFaceMask(Collections.singletonList(shortTri)),
            "triangle missing (1,1) corner rejected");
    }

    private static void testCubeFaceWinding() {
        int[][] expectedNormals = {
            {0, -1, 0}, {0, 1, 0}, {0, 0, -1}, {0, 0, 1}, {-1, 0, 0}, {1, 0, 0}
        };
        for (int face = 0; face < 6; face++) {
            QuadEntry q = VesselMmdl2Exporter.buildCubeFaceQuad(face, 0.1f, 0.2f, 0.3f, 0.4f, 0, true, 0);
            QuadVertex v0 = q.vertex(0);
            QuadVertex v1 = q.vertex(1);
            QuadVertex v2 = q.vertex(2);
            double e1x = v1.posX() - v0.posX();
            double e1y = v1.posY() - v0.posY();
            double e1z = v1.posZ() - v0.posZ();
            double e2x = v2.posX() - v0.posX();
            double e2y = v2.posY() - v0.posY();
            double e2z = v2.posZ() - v0.posZ();
            double cx = e1y * e2z - e1z * e2y;
            double cy = e1z * e2x - e1x * e2z;
            double cz = e1x * e2y - e1y * e2x;
            check(Math.abs(cx - expectedNormals[face][0]) < 1e-4, "face " + face + " winding nx");
            check(Math.abs(cy - expectedNormals[face][1]) < 1e-4, "face " + face + " winding ny");
            check(Math.abs(cz - expectedNormals[face][2]) < 1e-4, "face " + face + " winding nz");
        }
    }

    // -------------------------------------------------------------------------
    // 8. Quad-span & variant-span deduplication + 4,830-state scale check
    // -------------------------------------------------------------------------

    private static void testDeduplicationAndScale() {
        List<QuadEntry> cube = makeUnitCube(0f, 0f, 0.0625f, 0.0625f, 0, true, 0);
        StateSpec spec = StateSpec.single(0, VesselMmdl2Exporter.STATE_FLAG_OPAQUE_FULL, 0, 0x3F, cube);

        Mmdl2Builder dedup = new Mmdl2Builder();
        Mmdl2Builder raw = new Mmdl2Builder().setDeduplicate(false);
        for (int i = 0; i < 500; i++) {
            dedup.addState(spec);
            raw.addState(spec);
        }
        checkEq(500, dedup.stateCount(), "500 identical states: stateCount");
        checkEq(1, dedup.variantCount(), "500 identical states: share 1 variant");
        checkEq(6, dedup.quadCount(), "500 identical states: share 6 quads");
        ExportStats st = dedup.stats();
        checkEq(499L, st.dedupedVariantSpans(), "499 deduped variant spans");
        checkEq(499L, st.dedupedQuadRuns(), "499 deduped quad runs");
        checkEq((long) (raw.byteSize() - dedup.byteSize()), st.savedBytes(), "savedBytes matches exact delta");

        Mmdl2Image img = VesselMmdl2Exporter.decode(dedup.build());
        for (int i = 0; i < 500; i++) {
            StateEntry se = img.state(i);
            checkEq(0L, se.firstVariant(), "state " + i + " shares variant 0");
            checkEq(1, se.variantCount(), "state " + i + " variantCount 1");
        }

        // Single-variant and single-quad reuse inside multi-entry spans, plus differing weight sharing quad run.
        Mmdl2Builder b2 = new Mmdl2Builder();
        QuadEntry qa = VesselMmdl2Exporter.buildCubeFaceQuad(0, 0f, 0f, 0.5f, 0.5f, 0, true, 0);
        QuadEntry qb = VesselMmdl2Exporter.buildCubeFaceQuad(1, 0f, 0f, 0.5f, 0.5f, 0, true, 0);
        VariantSpec va = VariantSpec.of(4, 0, Arrays.asList(qa, qb));
        VariantSpec vb = VariantSpec.of(2, 0, Collections.singletonList(qb));
        VariantSpec vc = VariantSpec.of(9, 0, Arrays.asList(qa, qb)); // same quad run, different weight
        b2.addState(StateSpec.of(0, 0, VesselMmdl2Exporter.NO_FAST_CUBE, Arrays.asList(va, vb)));
        checkEq(2, b2.variantCount(), "initial 2 variants");
        checkEq(2, b2.quadCount(), "vb single quad qb reused from [qa, qb]");
        // Single-variant state reusing vb.
        b2.addState(StateSpec.of(0, 0, VesselMmdl2Exporter.NO_FAST_CUBE, Collections.singletonList(vb)));
        checkEq(2, b2.variantCount(), "single-variant vb reused from [va, vb]");
        // Variant with different weight reuses quad run [qa, qb].
        b2.addState(StateSpec.of(0, 0, VesselMmdl2Exporter.NO_FAST_CUBE, Collections.singletonList(vc)));
        checkEq(3, b2.variantCount(), "different weight adds 1 variant");
        checkEq(2, b2.quadCount(), "different weight reuses existing quad run");
        Mmdl2Image img2 = VesselMmdl2Exporter.decode(b2.build());
        checkEq(img2.variant(0).firstQuad(), img2.variant(2).firstQuad(), "va and vc share firstQuad");
        checkEq(9, img2.variant(2).weight(), "vc keeps weight 9");

        // Scale test: 4,830 modded blockstates across 150 unique cube textures.
        List<StateSpec> unique = new ArrayList<StateSpec>(150);
        for (int u = 0; u < 150; u++) {
            float u0 = (u % 16) / 16.0f;
            float v0 = (u / 16) / 16.0f;
            unique.add(StateSpec.single(0, VesselMmdl2Exporter.STATE_FLAG_OPAQUE_FULL, u, 0x3F,
                makeUnitCube(u0, v0, u0 + 0.0625f, v0 + 0.0625f, 0, true, 0)));
        }
        Mmdl2Builder scale = new Mmdl2Builder();
        for (int i = 0; i < 4830; i++) {
            scale.addState(unique.get(i % 150));
        }
        byte[] scaleBytes = scale.build();
        checkEq(4830, scale.stateCount(), "4830 states");
        checkEq(150, scale.variantCount(), "150 unique variants");
        checkEq(900, scale.quadCount(), "900 unique quads");
        check(scaleBytes.length < 256 * 1024, "4830-state buffer compact (< 256 KiB): " + scaleBytes.length);
        VesselMmdl2Exporter.verify(scaleBytes);
    }

    // -------------------------------------------------------------------------
    // 9. Mth.getSeed & verifyBlockOffsetParity
    // -------------------------------------------------------------------------

    private static void testMthGetSeedAndOffsetParity() {
        checkEq(0L, VesselMmdl2Exporter.mthGetSeed(0, 0, 0), "Mth.getSeed(0,0,0) == 0");

        // Independent exact vanilla formula (32-bit int x*3129871 -> sign-extend -> xor -> square -> >> 16).
        int[][] coords = {
            {0, 0, 0},
            {1, 0, 0},
            {0, 1, 0},
            {0, 0, 1},
            {1, 2, 3},
            {-1, -64, -13},
            {1000, 0, 0},
            {Integer.MAX_VALUE, -1, Integer.MIN_VALUE}
        };
        for (int[] c : coords) {
            long l = (long) (c[0] * 3129871) ^ (long) c[2] * 116129781L ^ (long) c[1];
            l = l * l * 42317861L + l * 11L;
            long expected = l >> 16;
            checkEq(expected, VesselMmdl2Exporter.mthGetSeed(c[0], c[1], c[2]),
                "Mth.getSeed(" + c[0] + "," + c[1] + "," + c[2] + ")");
        }

        // Verify x=1000 specifically triggers 32-bit int wraparound (differs from 64-bit multiply).
        long wrong64 = (1000L * 3129871L);
        wrong64 = (wrong64 * wrong64 * 42317861L + wrong64 * 11L) >> 16;
        check(VesselMmdl2Exporter.mthGetSeed(1000, 0, 0) != wrong64,
            "Mth.getSeed(1000,0,0) preserves 32-bit x multiplication overflow");

        // Known hardcoded spot checks for regression protection.
        // (1, 0, 0): wrapping signed 64-bit (3129871^2 * 42317861 + 3129871 * 11) >> 16
        checkEq(133076631897947L, VesselMmdl2Exporter.mthGetSeed(1, 0, 0), "known vector (1,0,0)");
        // (0, 1, 0): (42317861 + 11) >> 16 = 42317872 >> 16 = 645
        checkEq(645L, VesselMmdl2Exporter.mthGetSeed(0, 1, 0), "known vector (0,1,0)");
        // (0, -1, 0): (42317861 - 11) >> 16 = 42317850 >> 16 = 645
        checkEq(645L, VesselMmdl2Exporter.mthGetSeed(0, -1, 0), "known vector (0,-1,0)");

        // Offset parity checks.
        checkEq(BlockOffset.ZERO, VesselMmdl2Exporter.computeBlockOffset(7, 64, -9, 0), "no offset flag -> ZERO");
        BlockOffset xz1 = VesselMmdl2Exporter.computeBlockOffset(7, 10, -9, VesselMmdl2Exporter.STATE_FLAG_OFFSET_XZ);
        BlockOffset xz2 = VesselMmdl2Exporter.computeBlockOffset(7, 250, -9, VesselMmdl2Exporter.STATE_FLAG_OFFSET_XZ);
        checkEq(xz1, xz2, "OFFSET_XZ independent of y");
        checkEq(0.0, xz1.y(), "OFFSET_XZ dy == 0");
        check(xz1.x() >= -0.25 && xz1.x() <= 0.25, "OFFSET_XZ dx in [-0.25, 0.25]");
        check(xz1.z() >= -0.25 && xz1.z() <= 0.25, "OFFSET_XZ dz in [-0.25, 0.25]");

        BlockOffset xyz1 = VesselMmdl2Exporter.computeBlockOffset(7, 10, -9, VesselMmdl2Exporter.STATE_FLAG_OFFSET_XYZ);
        BlockOffset xyz2 = VesselMmdl2Exporter.computeBlockOffset(7, 99, -9, VesselMmdl2Exporter.STATE_FLAG_OFFSET_XYZ);
        checkEq(xyz1, xyz2, "OFFSET_XYZ independent of y");
        check(xyz1.y() >= -0.2 && xyz1.y() <= 0.0, "OFFSET_XYZ dy in [-0.2, 0.0]");

        // Custom clamp (compare against float32 widening matching mmdl2_block_offset_xz).
        BlockOffset clamped = VesselMmdl2Exporter.computeBlockOffset(7, 10, -9,
            VesselMmdl2Exporter.STATE_FLAG_OFFSET_XZ, 0.05f, 0.1f);
        double maxH05 = 0.05f;
        check(clamped.x() >= -maxH05 && clamped.x() <= maxH05, "custom maxH clamps dx");
        check(clamped.z() >= -maxH05 && clamped.z() <= maxH05, "custom maxH clamps dz");

        // Negative maxH/maxV clamps to 0.0 (matching mmdl2_block_offset_xyz).
        checkEq(BlockOffset.ZERO, VesselMmdl2Exporter.computeBlockOffset(7, 10, -9,
            VesselMmdl2Exporter.STATE_FLAG_OFFSET_XYZ, -0.1f, -0.2f), "negative bounds clamp to zero");

        // seedNextInt matches java.util.Random(seed).nextInt(bound).
        for (int bound : new int[] {1, 2, 3, 4, 5, 16, 100}) {
            long seed = VesselMmdl2Exporter.mthGetSeed(13, 64, -7);
            Random jr = new Random(seed);
            checkEq((long) jr.nextInt(bound), VesselMmdl2Exporter.seedNextInt(seed, bound),
                "seedNextInt matches Random.nextInt(" + bound + ")");
        }
        int[] weights = new int[] {0, 10, 5};
        int picked = VesselMmdl2Exporter.selectVariantIndex(
            weights, VesselMmdl2Exporter.STATE_FLAG_RANDOM_VARIANT, 3, 4, 5);
        check(picked == 1 || picked == 2, "selectVariantIndex skips zero-weight entry");
        checkEq(0, VesselMmdl2Exporter.selectVariantIndex(weights, 0, 3, 4, 5),
            "selectVariantIndex returns 0 without RANDOM_VARIANT");

        // verifyBlockOffsetParity.
        check(VesselMmdl2Exporter.verifyBlockOffsetParity(7, 10, -9, VesselMmdl2Exporter.STATE_FLAG_OFFSET_XYZ,
            xyz1.x() + 1e-12, xyz1.y() - 1e-12, xyz1.z(), 1e-9), "parity within epsilon");
        check(!VesselMmdl2Exporter.verifyBlockOffsetParity(7, 10, -9, VesselMmdl2Exporter.STATE_FLAG_OFFSET_XYZ,
            xyz1.x() + 1e-6, xyz1.y(), xyz1.z(), 1e-9), "parity rejects outside epsilon");
        check(!VesselMmdl2Exporter.verifyBlockOffsetParity(7, 10, -9, VesselMmdl2Exporter.STATE_FLAG_OFFSET_XYZ,
            Double.NaN, 0.0, 0.0, 1e-9), "parity rejects NaN");
        check(!VesselMmdl2Exporter.verifyBlockOffsetParity(7, 10, -9, VesselMmdl2Exporter.STATE_FLAG_OFFSET_XYZ,
            null, 1e-9), "parity rejects null");
        expectIae("parity negative epsilon", () -> VesselMmdl2Exporter.verifyBlockOffsetParity(
            0, 0, 0, 0, 0.0, 0.0, 0.0, -1e-6));
    }

    // -------------------------------------------------------------------------
    // 10. Synthetic 1.21.1 ReflectiveModelExportSource (with remapped SymbolTable)
    // -------------------------------------------------------------------------

    /** Synthetic obfuscated-name 1.21.1 Direction. */
    public enum SynDir {
        D0(0), D1(1), D2(2), D3(3), D4(4), D5(5);
        private final int id;
        SynDir(int id) { this.id = id; }
        public static SynDir synFromId(int i) { return values()[i]; }
        public int synId() { return id; }
    }

    /** Synthetic 1.21.1 RandomSource. */
    public static final class SynRandom {
        public long seed;
        public static SynRandom synCreate(long s) { SynRandom r = new SynRandom(); r.seed = s; return r; }
        public void synSetSeed(long s) { this.seed = s; }
    }

    /** Synthetic 1.21.1 SpriteContents. */
    public static final class SynContents {
        private final Object synAnimObj;
        public SynContents(Object anim) { this.synAnimObj = anim; }
    }

    /** Synthetic 1.21.1 TextureAtlasSprite. */
    public static final class SynSprite {
        private final boolean animated;
        private final SynContents contents;
        public SynSprite(boolean animated) { this(animated, null); }
        public SynSprite(boolean animated, SynContents contents) {
            this.animated = animated;
            this.contents = contents;
        }
        public boolean synIsAnim() { return animated; }
        public SynContents synContents() { return contents; }
    }

    /** Synthetic 1.21.1 BakedQuad. */
    public static final class SynQuad {
        public final int[] verts;
        public final int tint;
        public final boolean shade;
        public final SynSprite sprite;
        public SynQuad(int[] verts, int tint, boolean shade, SynSprite sprite) {
            this.verts = verts;
            this.tint = tint;
            this.shade = shade;
            this.sprite = sprite;
        }
        public int[] synVerts() { return verts; }
        public int synTint() { return tint; }
        public boolean synShade() { return shade; }
        public SynSprite synSprite() { return sprite; }
    }

    /** Synthetic 1.21.1 OffsetType. */
    public enum SynOffsetType {
        NONE, XZ, XYZ
    }

    /** Synthetic 1.21.1 FluidState. */
    public static final class SynFluid {
        public static final SynFluid EMPTY = new SynFluid(true);
        public static final SynFluid WATER = new SynFluid(false);
        private final boolean empty;
        SynFluid(boolean empty) { this.empty = empty; }
        public boolean synEmpty() { return empty; }
    }

    /** Synthetic 1.21.1 BlockState. */
    public static final class SynState {
        public final String tag;
        public final boolean occlude;
        public final SynOffsetType offset;
        public final SynFluid fluid;
        public final SynRenderType renderType;
        public SynState(String tag, boolean occlude, SynOffsetType offset, SynFluid fluid, SynRenderType rt) {
            this.tag = tag;
            this.occlude = occlude;
            this.offset = offset;
            this.fluid = fluid;
            this.renderType = rt;
        }
        public boolean synOcclude() { return occlude; }
        public SynOffsetType synOffset() { return offset; }
        public SynFluid synFluid() { return fluid; }
    }

    /** Synthetic 1.21.1 RenderType. */
    public static final class SynRenderType {
        public static final SynRenderType SOLID = new SynRenderType("solid");
        public static final SynRenderType CUTOUT_MIPPED = new SynRenderType("cutout_mipped");
        public static final SynRenderType CUTOUT = new SynRenderType("cutout");
        public static final SynRenderType TRANSLUCENT = new SynRenderType("translucent");
        public final String synName;
        SynRenderType(String n) { this.synName = n; }
        public static SynRenderType synSolid() { return SOLID; }
        public static SynRenderType synCutoutMipped() { return CUTOUT_MIPPED; }
        public static SynRenderType synCutout() { return CUTOUT; }
        public static SynRenderType synTranslucent() { return TRANSLUCENT; }
        @Override public String toString() { return "RenderType[" + synName + "]"; }
    }

    /** Synthetic 1.21.1 ItemBlockRenderTypes. */
    public static final class SynRenderTypes {
        public static SynRenderType synChunkRt(SynState st) { return st.renderType; }
    }

    /** Synthetic 1.21.1 BakedModel. */
    public interface SynModel {
        List<SynQuad> synGetQuads(SynState state, SynDir dir, SynRandom rng);
    }

    /** Synthetic simple BakedModel holding per-face + null quad lists. */
    public static final class SynSimpleModel implements SynModel {
        private final Map<SynDir, List<SynQuad>> faces = new HashMap<SynDir, List<SynQuad>>();
        public SynSimpleModel put(SynDir d, List<SynQuad> q) { faces.put(d, q); return this; }
        @Override
        public List<SynQuad> synGetQuads(SynState state, SynDir dir, SynRandom rng) {
            List<SynQuad> list = faces.get(dir);
            return list == null ? Collections.<SynQuad>emptyList() : list;
        }
    }

    /** Synthetic Weight. */
    public static final class SynWeight {
        private final int synVal;
        public SynWeight(int v) { this.synVal = v; }
        public int synAsInt() { return synVal; }
    }

    /** Synthetic WeightedEntry.Wrapper. */
    public static final class SynWrapper {
        private final Object data;
        private final SynWeight weight;
        public SynWrapper(Object data, int w) { this.data = data; this.weight = new SynWeight(w); }
        public Object synData() { return data; }
        public SynWeight synWeight() { return weight; }
    }

    /** Synthetic WeightedBakedModel (intentionally private field to verify unreflectGetter!). */
    public static final class SynWeightedModel implements SynModel {
        @SuppressWarnings("unused")
        private final List<SynWrapper> synList;
        public SynWeightedModel(List<SynWrapper> list) { this.synList = list; }
        @Override
        public List<SynQuad> synGetQuads(SynState state, SynDir dir, SynRandom rng) { return Collections.emptyList(); }
    }

    /** Synthetic Pair mapped via SymbolTable. */
    public static final class SynPair {
        private final Object left;
        private final Object right;
        public SynPair(Object left, Object right) { this.left = left; this.right = right; }
        public Object synLeft() { return left; }
        public Object synRight() { return right; }
    }

    /** Synthetic MultiPartBakedModel (intentionally private field). */
    public static final class SynMultiPartModel implements SynModel {
        @SuppressWarnings("unused")
        private final List<Object> synSelectors;
        public SynMultiPartModel(List<Object> selectors) { this.synSelectors = selectors; }
        @Override
        public List<SynQuad> synGetQuads(SynState state, SynDir dir, SynRandom rng) { return Collections.emptyList(); }
    }

    /** Synthetic BlockModelShaper. */
    public static final class SynShaper {
        private final Map<SynState, SynModel> map = new HashMap<SynState, SynModel>();
        public void put(SynState s, SynModel m) { map.put(s, m); }
        public SynModel synGet(SynState s) { return map.get(s); }
    }

    /** Synthetic 1.21.1 Biome. */
    public static final class SynBiome {
        private final int grass;
        private final int foliage;
        private final int water;
        public SynBiome(int grass, int foliage, int water) {
            this.grass = grass;
            this.foliage = foliage;
            this.water = water;
        }
        public int synGrass(double x, double z) { return grass; }
        public int synFoliage() { return foliage; }
        public int synWater() { return water; }
    }

    /** Synthetic throwing model for error-reporting test. */
    public static final class SynBrokenModel implements SynModel {
        @Override
        public List<SynQuad> synGetQuads(SynState state, SynDir dir, SynRandom rng) {
            if (dir == SynDir.D0) {
                throw new IllegalStateException("synthetic quad failure");
            }
            if (dir == SynDir.D1) {
                int[] bad = new int[32];
                bad[0] = Float.floatToRawIntBits(Float.NaN);
                return Collections.singletonList(new SynQuad(bad, -1, true, null));
            }
            if (dir == SynDir.D2) {
                return Collections.singletonList(new SynQuad(new int[16], -1, true, null));
            }
            return Collections.emptyList();
        }
    }

    private static SymbolTable buildModernSymbolTable(int mcCode) throws IOException {
        return newModernSymbolGen(mcCode).build();
    }

    private static MvmapGen newModernSymbolGen(int mcCode) {
        MvmapGen g = new MvmapGen(mcCode);
        String dDir = desc(SynDir.class);
        String dRng = desc(SynRandom.class);
        String dSpr = desc(SynSprite.class);
        String dCon = desc(SynContents.class);
        String dQuad = desc(SynQuad.class);
        String dOff = desc(SynOffsetType.class);
        String dFl = desc(SynFluid.class);
        String dSt = desc(SynState.class);
        String dRt = desc(SynRenderType.class);
        String dMod = desc(SynModel.class);
        String dW = desc(SynWeight.class);

        g.cls("net/minecraft/core/Direction", internal(SynDir.class));
        g.m("net/minecraft/core/Direction", "from3DDataValue", "(I)Lnet/minecraft/core/Direction;",
            "synFromId", "(I)" + dDir, true);

        g.cls("net/minecraft/util/RandomSource", internal(SynRandom.class));
        g.m("net/minecraft/util/RandomSource", "create", "(J)Lnet/minecraft/util/RandomSource;",
            "synCreate", "(J)" + dRng, true);
        g.m("net/minecraft/util/RandomSource", "setSeed", "(J)V", "synSetSeed", "(J)V", false);

        g.cls("net/minecraft/client/renderer/texture/TextureAtlasSprite", internal(SynSprite.class));
        g.m("net/minecraft/client/renderer/texture/TextureAtlasSprite", "isAnimated", "()Z", "synIsAnim", "()Z", false);
        g.m("net/minecraft/client/renderer/texture/TextureAtlasSprite", "contents",
            "()Lnet/minecraft/client/renderer/texture/SpriteContents;", "synContents", "()" + dCon, false);

        g.cls("net/minecraft/client/renderer/texture/SpriteContents", internal(SynContents.class));
        g.f("net/minecraft/client/renderer/texture/SpriteContents", "animatedTexture", "synAnimObj", "Ljava/lang/Object;", false);

        g.cls("net/minecraft/client/renderer/block/model/BakedQuad", internal(SynQuad.class));
        g.m("net/minecraft/client/renderer/block/model/BakedQuad", "getVertices", "()[I", "synVerts", "()[I", false);
        g.m("net/minecraft/client/renderer/block/model/BakedQuad", "getTintIndex", "()I", "synTint", "()I", false);
        g.m("net/minecraft/client/renderer/block/model/BakedQuad", "isShade", "()Z", "synShade", "()Z", false);
        g.m("net/minecraft/client/renderer/block/model/BakedQuad", "getSprite",
            "()Lnet/minecraft/client/renderer/texture/TextureAtlasSprite;", "synSprite", "()" + dSpr, false);

        g.cls("net/minecraft/world/level/block/state/BlockBehaviour$OffsetType", internal(SynOffsetType.class));
        g.f("net/minecraft/world/level/block/state/BlockBehaviour$OffsetType", "XZ", "XZ", dOff, true);
        g.f("net/minecraft/world/level/block/state/BlockBehaviour$OffsetType", "XYZ", "XYZ", dOff, true);

        g.cls("net/minecraft/world/level/material/FluidState", internal(SynFluid.class));
        g.m("net/minecraft/world/level/material/FluidState", "isEmpty", "()Z", "synEmpty", "()Z", false);

        g.cls("net/minecraft/world/level/block/state/BlockBehaviour$BlockStateBase", internal(SynState.class));
        g.cls("net/minecraft/world/level/block/state/BlockState", internal(SynState.class));
        g.m("net/minecraft/world/level/block/state/BlockBehaviour$BlockStateBase", "canOcclude", "()Z", "synOcclude", "()Z", false);
        g.m("net/minecraft/world/level/block/state/BlockBehaviour$BlockStateBase", "getOffsetType",
            "()Lnet/minecraft/world/level/block/state/BlockBehaviour$OffsetType;", "synOffset", "()" + dOff, false);
        g.m("net/minecraft/world/level/block/state/BlockBehaviour$BlockStateBase", "getFluidState",
            "()Lnet/minecraft/world/level/material/FluidState;", "synFluid", "()" + dFl, false);

        g.cls("net/minecraft/client/renderer/RenderType", internal(SynRenderType.class));
        g.cls("net/minecraft/client/renderer/RenderStateShard", internal(SynRenderType.class));
        g.f("net/minecraft/client/renderer/RenderStateShard", "name", "synName", "Ljava/lang/String;", false);
        g.m("net/minecraft/client/renderer/RenderType", "solid", "()Lnet/minecraft/client/renderer/RenderType;",
            "synSolid", "()" + dRt, true);
        g.m("net/minecraft/client/renderer/RenderType", "cutoutMipped", "()Lnet/minecraft/client/renderer/RenderType;",
            "synCutoutMipped", "()" + dRt, true);
        g.m("net/minecraft/client/renderer/RenderType", "cutout", "()Lnet/minecraft/client/renderer/RenderType;",
            "synCutout", "()" + dRt, true);
        g.m("net/minecraft/client/renderer/RenderType", "translucent", "()Lnet/minecraft/client/renderer/RenderType;",
            "synTranslucent", "()" + dRt, true);

        g.cls("net/minecraft/client/renderer/ItemBlockRenderTypes", internal(SynRenderTypes.class));
        g.m("net/minecraft/client/renderer/ItemBlockRenderTypes", "getChunkRenderType",
            "(Lnet/minecraft/world/level/block/state/BlockState;)Lnet/minecraft/client/renderer/RenderType;",
            "synChunkRt", "(" + dSt + ")" + dRt, true);

        g.cls("net/minecraft/client/renderer/block/BlockModelShaper", internal(SynShaper.class));
        g.m("net/minecraft/client/renderer/block/BlockModelShaper", "getBlockModel",
            "(Lnet/minecraft/world/level/block/state/BlockState;)Lnet/minecraft/client/resources/model/BakedModel;",
            "synGet", "(" + dSt + ")" + dMod, false);

        g.cls("net/minecraft/client/resources/model/BakedModel", internal(SynModel.class));
        g.m("net/minecraft/client/resources/model/BakedModel", "getQuads",
            "(Lnet/minecraft/world/level/block/state/BlockState;Lnet/minecraft/core/Direction;Lnet/minecraft/util/RandomSource;)Ljava/util/List;",
            "synGetQuads", "(" + dSt + dDir + dRng + ")Ljava/util/List;", false);

        g.cls("net/minecraft/client/resources/model/WeightedBakedModel", internal(SynWeightedModel.class));
        g.f("net/minecraft/client/resources/model/WeightedBakedModel", "list", "synList", "Ljava/util/List;", false);
        g.cls("net/minecraft/util/random/WeightedEntry$Wrapper", internal(SynWrapper.class));
        g.m("net/minecraft/util/random/WeightedEntry$Wrapper", "getData", "()Ljava/lang/Object;", "synData", "()Ljava/lang/Object;", false);
        g.m("net/minecraft/util/random/WeightedEntry$Wrapper", "getWeight", "()Lnet/minecraft/util/random/Weight;",
            "synWeight", "()" + dW, false);
        g.cls("net/minecraft/util/random/Weight", internal(SynWeight.class));
        g.m("net/minecraft/util/random/Weight", "asInt", "()I", "synAsInt", "()I", false);

        g.cls("net/minecraft/client/resources/model/MultiPartBakedModel", internal(SynMultiPartModel.class));
        g.f("net/minecraft/client/resources/model/MultiPartBakedModel", "selectors", "synSelectors", "Ljava/util/List;", false);
        g.cls("org/apache/commons/lang3/tuple/Pair", internal(SynPair.class));
        g.m("org/apache/commons/lang3/tuple/Pair", "getLeft", "()Ljava/lang/Object;", "synLeft", "()Ljava/lang/Object;", false);
        g.m("org/apache/commons/lang3/tuple/Pair", "getRight", "()Ljava/lang/Object;", "synRight", "()Ljava/lang/Object;", false);

        g.cls("net/minecraft/world/level/biome/Biome", internal(SynBiome.class));
        g.m("net/minecraft/world/level/biome/Biome", "getGrassColor", "(DD)I", "synGrass", "(DD)I", false);
        g.m("net/minecraft/world/level/biome/Biome", "getFoliageColor", "()I", "synFoliage", "()I", false);
        g.m("net/minecraft/world/level/biome/Biome", "getWaterColor", "()I", "synWater", "()I", false);

        return g;
    }

    private static void testReflectiveModern1211() throws IOException {
        SymbolTable st = buildModernSymbolTable(SymbolTable.MC_1_21_1);
        SynShaper shaper = new SynShaper();
        SynSprite staticSpr = new SynSprite(false);
        SynSprite animSpr = new SynSprite(true);

        // 0: full solid cube with 6 directional quads + 1 unculled quad (null dir).
        SynState sCube = new SynState("cube", true, SynOffsetType.NONE, SynFluid.EMPTY, SynRenderType.SOLID);
        SynSimpleModel mCube = new SynSimpleModel();
        for (int f = 0; f < 6; f++) {
            mCube.put(SynDir.synFromId(f), Collections.singletonList(
                new SynQuad(packCubeFaceInts(f, 0f, 0f, 0.25f, 0.25f), -1, true, staticSpr)));
        }
        mCube.put(null, Collections.singletonList(
            new SynQuad(packCubeFaceInts(1, 0.5f, 0.5f, 0.6f, 0.6f), 0, false, animSpr)));
        shaper.put(sCube, mCube);

        // 1: weighted 2-variant cutout_mipped grass with OFFSET_XYZ.
        SynState sWeighted = new SynState("tall_grass", false, SynOffsetType.XYZ, SynFluid.EMPTY, SynRenderType.CUTOUT_MIPPED);
        SynSimpleModel mw0 = new SynSimpleModel().put(null, Collections.singletonList(
            new SynQuad(packCubeFaceInts(2, 0f, 0f, 0.1f, 0.1f), 0, false, staticSpr)));
        SynSimpleModel mw1 = new SynSimpleModel().put(null, Collections.singletonList(
            new SynQuad(packCubeFaceInts(3, 0.1f, 0f, 0.2f, 0.1f), 0, false, staticSpr)));
        shaper.put(sWeighted, new SynWeightedModel(Arrays.asList(new SynWrapper(mw0, 8), new SynWrapper(mw1, 3))));

        // 2: multipart fence (2 active selectors via Pair and Map.Entry, 1 inactive).
        SynState sMulti = new SynState("fence_north", false, SynOffsetType.NONE, SynFluid.EMPTY, SynRenderType.CUTOUT);
        SynSimpleModel mpPost = new SynSimpleModel().put(null, Collections.singletonList(
            new SynQuad(packCubeFaceInts(1, 0.2f, 0.2f, 0.3f, 0.3f), -1, true, staticSpr)));
        SynSimpleModel mpNorth = new SynSimpleModel().put(SynDir.D2, Collections.singletonList(
            new SynQuad(packCubeFaceInts(2, 0.2f, 0.2f, 0.3f, 0.3f), -1, true, staticSpr)));
        SynSimpleModel mpSouth = new SynSimpleModel().put(SynDir.D3, Collections.singletonList(
            new SynQuad(packCubeFaceInts(3, 0.2f, 0.2f, 0.3f, 0.3f), -1, true, staticSpr)));
        Predicate<SynState> always = x -> true;
        Predicate<SynState> hasNorth = x -> x.tag.contains("north");
        Predicate<SynState> hasSouth = x -> x.tag.contains("south");
        shaper.put(sMulti, new SynMultiPartModel(Arrays.<Object>asList(
            new SynPair(always, mpPost),
            new AbstractMap.SimpleEntry<Object, Object>(hasNorth, mpNorth),
            new SynPair(hasSouth, mpSouth)
        )));

        // 3: translucent water fluid.
        SynState sWater = new SynState("water", false, SynOffsetType.NONE, SynFluid.WATER, SynRenderType.TRANSLUCENT);
        SynSimpleModel mWater = new SynSimpleModel().put(SynDir.D1, Collections.singletonList(
            new SynQuad(packCubeFaceInts(1, 0f, 0f, 1f, 1f), 0, true, animSpr)));
        shaper.put(sWater, mWater);

        List<SynState> states = Arrays.asList(sCube, sWeighted, sMulti, sWater);
        List<SynBiome> biomes = Arrays.asList(new SynBiome(0x91BD59, 0x77AB2F, 0x3F76E4));
        TintChannelResolver tintRes = (sid, bs, tintIdx, fluid) -> {
            if (tintIdx < 0) return VesselMmdl2Exporter.TINT_NONE;
            if (fluid) return VesselMmdl2Exporter.TINT_WATER;
            return ((SynState) bs).tag.contains("grass") ? VesselMmdl2Exporter.TINT_GRASS : VesselMmdl2Exporter.TINT_CONSTANT;
        };
        FastCubeResolver fcRes = (sid, bs, pass, flags, vars) ->
            (flags & VesselMmdl2Exporter.STATE_FLAG_OPAQUE_FULL) != 0 ? 42 : VesselMmdl2Exporter.NO_FAST_CUBE;

        HostDiagRing diag = new HostDiagRing();
        ReflectiveModelExportSource src = ReflectiveModelExportSource.forModern(
            st, VesselMmdl2ExporterTest.class.getClassLoader(), MethodHandles.publicLookup(),
            shaper, states, biomes, tintRes, fcRes, diag);

        ExportResult res = VesselMmdl2Exporter.export(src);
        checkEq(0, src.errorCount(), "1.21.1 export 0 errors");
        Mmdl2Image img = VesselMmdl2Exporter.decode(res.bytes());
        checkEq(4, img.stateCount(), "1.21.1 stateCount");
        checkEq(1, img.biomeCount(), "1.21.1 biomeCount");

        StateEntry e0 = img.state(0);
        checkEq(VesselMmdl2Exporter.PASS_SOLID, e0.renderPass(), "1.21.1 cube pass");
        checkEq(VesselMmdl2Exporter.STATE_FLAG_OPAQUE_FULL, e0.flags(), "1.21.1 cube opaque full");
        checkEq(42, e0.fastCubeId(), "1.21.1 cube fastCubeId");
        VariantEntry v0 = img.variant((int) e0.firstVariant());
        checkEq(7, v0.quadCount(), "1.21.1 cube 6 dirs + 1 unculled");
        checkEq(0x3F, v0.cullFaceMask(), "1.21.1 cube cull mask 0x3F");
        QuadEntry unculled = img.quad((int) v0.firstQuad() + 6);
        checkEq(VesselMmdl2Exporter.FACE_NONE, unculled.cullFace(), "1.21.1 unculled FACE_NONE");
        checkEq(VesselMmdl2Exporter.TINT_CONSTANT, unculled.tintChannel(), "1.21.1 unculled tint constant");
        check(!unculled.shade(), "1.21.1 unculled unshaded");
        checkEq(VesselMmdl2Exporter.SPRITE_FLAG_ANIMATED, unculled.spriteFlags(), "1.21.1 animated sprite flag");

        StateEntry e1 = img.state(1);
        checkEq(VesselMmdl2Exporter.PASS_CUTOUT_MIPPED, e1.renderPass(), "1.21.1 weighted pass cutout_mipped");
        checkEq(VesselMmdl2Exporter.STATE_FLAG_OFFSET_XYZ | VesselMmdl2Exporter.STATE_FLAG_RANDOM_VARIANT,
            e1.flags(), "1.21.1 weighted flags");
        checkEq(2, e1.variantCount(), "1.21.1 weighted 2 variants");
        checkEq(8, img.variant((int) e1.firstVariant()).weight(), "1.21.1 weighted v0 weight 8");
        checkEq(3, img.variant((int) e1.firstVariant() + 1).weight(), "1.21.1 weighted v1 weight 3");
        QuadEntry gq = img.quad((int) img.variant((int) e1.firstVariant()).firstQuad());
        checkEq(VesselMmdl2Exporter.TINT_GRASS, gq.tintChannel(), "1.21.1 grass tint channel");
        check((gq.spriteFlags() & VesselMmdl2Exporter.SPRITE_FLAG_CUTOUT) != 0, "1.21.1 cutout sprite flag");

        StateEntry e2 = img.state(2);
        checkEq(VesselMmdl2Exporter.PASS_CUTOUT, e2.renderPass(), "1.21.1 multipart pass cutout");
        checkEq(VesselMmdl2Exporter.STATE_FLAG_MULTIPART, e2.flags(), "1.21.1 multipart flag");
        checkEq(2, e2.variantCount(), "1.21.1 multipart emits 2 active selector variants (south skipped)");
        checkEq(1, img.variant((int) e2.firstVariant()).quadCount(), "1.21.1 multipart post variant 1 quad");
        checkEq(1, img.variant((int) e2.firstVariant() + 1).quadCount(), "1.21.1 multipart north variant 1 quad");

        StateEntry e3 = img.state(3);
        checkEq(VesselMmdl2Exporter.PASS_TRANSLUCENT, e3.renderPass(), "1.21.1 water translucent");
        checkEq(VesselMmdl2Exporter.STATE_FLAG_FLUID, e3.flags(), "1.21.1 water flags (cull_self on PaddedSection18)");
        QuadEntry wq = img.quad((int) img.variant((int) e3.firstVariant()).firstQuad());
        checkEq(VesselMmdl2Exporter.TINT_WATER, wq.tintChannel(), "1.21.1 water tint channel");
        checkEq(VesselMmdl2Exporter.SPRITE_FLAG_ANIMATED, wq.spriteFlags(), "1.21.1 water animated");

        checkEq(0xFF59BD91, img.biome(0).grassAbgr8(), "1.21.1 biome grass ABGR8");
        checkEq(0xFF2FAB77, img.biome(0).foliageAbgr8(), "1.21.1 biome foliage ABGR8");
        checkEq(0xFFE4763F, img.biome(0).waterAbgr8(), "1.21.1 biome water ABGR8");
    }

    private static void testReflectiveModern2612IdentityOverrideAndFailClosed() throws IOException {
        // Empty 1.21.1 SymbolTable fails closed cleanly (empty state, zero exceptions).
        SymbolTable empty = new MvmapGen(SymbolTable.MC_1_21_1).build();
        SynShaper shaper = new SynShaper();
        SynState s = new SynState("x", true, SynOffsetType.NONE, SynFluid.EMPTY, SynRenderType.SOLID);
        ReflectiveModelExportSource src = ReflectiveModelExportSource.forModern(
            empty, VesselMmdl2ExporterTest.class.getClassLoader(), shaper,
            Collections.singletonList(s), Collections.singletonList(new SynBiome(1, 2, 3)));
        Mmdl2Image img = VesselMmdl2Exporter.decode(VesselMmdl2Exporter.export(src).bytes());
        checkEq(1, img.stateCount(), "empty symtab stateCount 1");
        checkEq(0, img.variantCount(), "empty symtab produces 0 variants");
        checkEq(VesselMmdl2Exporter.DEFAULT_BIOME_COLOR_ABGR8, img.biome(0).grassAbgr8(), "empty symtab biome default");

        // 26.1.2 table with exact overrides also works (identity mode).
        SymbolTable st26 = buildModernSymbolTable(SymbolTable.MC_26_1_2);
        shaper.put(s, new SynSimpleModel().put(SynDir.D0, Collections.singletonList(
            new SynQuad(packCubeFaceInts(0, 0f, 0f, 1f, 1f), -1, true, null))));
        ReflectiveModelExportSource src26 = ReflectiveModelExportSource.forModern(
            st26, VesselMmdl2ExporterTest.class.getClassLoader(), shaper,
            Collections.singletonList(s), Collections.emptyList());
        Mmdl2Image img26 = VesselMmdl2Exporter.decode(VesselMmdl2Exporter.export(src26).bytes());
        checkEq(1, img26.quadCount(), "26.1.2 export 1 quad");
    }

    /** Synthetic 26.1.2 org.joml.Vector3fc (pure Java 8, no JOML dependency). */
    public static final class SynVec3 {
        private final float vx, vy, vz;
        public SynVec3(float x, float y, float z) { this.vx = x; this.vy = y; this.vz = z; }
        public float x() { return vx; }
        public float y() { return vy; }
        public float z() { return vz; }
    }

    /** Synthetic 26.1.2 ChunkSectionLayer. */
    public enum SynLayer26 { SOLID, CUTOUT, TRANSLUCENT }

    /** Synthetic 26.1.2 BakedQuad$MaterialInfo. */
    public static final class SynMatInfo26 {
        private final SynSprite spr;
        private final SynLayer26 lyr;
        private final int tint;
        private final boolean sh;
        private final int fl;
        public SynMatInfo26(SynSprite spr, SynLayer26 lyr, int tint, boolean sh, int fl) {
            this.spr = spr; this.lyr = lyr; this.tint = tint; this.sh = sh; this.fl = fl;
        }
        public SynSprite sprite() { return spr; }
        public SynLayer26 layer() { return lyr; }
        public int tintIndex() { return tint; }
        public boolean shade() { return sh; }
        public int flags() { return fl; }
    }

    /** Synthetic 26.1.2 record-style BakedQuad (position/packedUV/materialInfo, no int[] vertices). */
    public static final class SynRecordQuad26 {
        private final SynVec3[] pos;
        private final long[] uvs;
        private final SynMatInfo26 mat;
        public SynRecordQuad26(SynVec3[] pos, long[] uvs, SynMatInfo26 mat) {
            this.pos = pos; this.uvs = uvs; this.mat = mat;
        }
        public SynVec3 position(int i) { return pos[i]; }
        public long packedUV(int i) { return uvs[i]; }
        public SynMatInfo26 materialInfo() { return mat; }
    }

    /** Synthetic 26.1.2 BlockStateModelPart. */
    public static final class SynPart26 {
        private final Map<SynDir, List<SynRecordQuad26>> byDir = new HashMap<SynDir, List<SynRecordQuad26>>();
        public SynPart26 put(SynDir d, List<SynRecordQuad26> q) { byDir.put(d, q); return this; }
        public List<SynRecordQuad26> getQuads(SynDir d) {
            List<SynRecordQuad26> r = byDir.get(d);
            return r != null ? r : Collections.<SynRecordQuad26>emptyList();
        }
    }

    /** Synthetic 26.1.2 BlockStateModel. */
    public interface SynStateModel26 {
        void collectParts(SynRandom rng, List<SynPart26> out);
    }

    /** Synthetic 26.1.2 SingleVariant. */
    public static final class SynSingle26 implements SynStateModel26 {
        private final SynPart26 part;
        public SynSingle26(SynPart26 part) { this.part = part; }
        @Override public void collectParts(SynRandom rng, List<SynPart26> out) { out.add(part); }
    }

    /** Synthetic 26.1.2 Weighted<T>. */
    public static final class SynWeightedItem26 {
        private final Object val;
        private final int w;
        public SynWeightedItem26(Object val, int w) { this.val = val; this.w = w; }
        public Object value() { return val; }
        public int weight() { return w; }
    }

    /** Synthetic 26.1.2 WeightedList<T>. */
    public static final class SynWeightedList26 {
        private final List<SynWeightedItem26> items;
        public SynWeightedList26(List<SynWeightedItem26> items) { this.items = items; }
        public List<SynWeightedItem26> unwrap() { return items; }
    }

    /** Synthetic 26.1.2 WeightedVariants. */
    public static final class SynWeightedVariants26 implements SynStateModel26 {
        @SuppressWarnings("unused")
        private final SynWeightedList26 list;
        public SynWeightedVariants26(SynWeightedList26 list) { this.list = list; }
        @Override public void collectParts(SynRandom rng, List<SynPart26> out) {
            if (!list.items.isEmpty()) {
                ((SynStateModel26) list.items.get(0).value()).collectParts(rng, out);
            }
        }
    }

    /** Synthetic 26.1.2 MultiPartModel$Selector. */
    public static final class SynSelector26 {
        private final Predicate<SynState> cond;
        private final SynStateModel26 model;
        public SynSelector26(Predicate<SynState> cond, SynStateModel26 model) { this.cond = cond; this.model = model; }
        public Predicate<SynState> condition() { return cond; }
        public Object model() { return model; }
    }

    /** Synthetic 26.1.2 MultiPartModel$SharedBakedState. */
    static final class SynShared26 {
        @SuppressWarnings("unused")
        private final List<SynSelector26> selectors;
        SynShared26(List<SynSelector26> selectors) { this.selectors = selectors; }
        public List<SynStateModel26> selectModels(SynState st) {
            List<SynStateModel26> out = new ArrayList<SynStateModel26>();
            for (int i = 0; i < selectors.size(); i++) {
                SynSelector26 s = selectors.get(i);
                if (s.cond.test(st)) {
                    out.add(s.model);
                }
            }
            return out;
        }
    }

    /** Synthetic 26.1.2 MultiPartModel. */
    public static final class SynMultiPart26 implements SynStateModel26 {
        @SuppressWarnings("unused")
        private final SynShared26 shared;
        @SuppressWarnings("unused")
        private final List<SynStateModel26> models = null;
        public SynMultiPart26(SynShared26 shared) { this.shared = shared; }
        @Override public void collectParts(SynRandom rng, List<SynPart26> out) {}
    }

    /** Synthetic 26.1.2 BlockStateModelSet. */
    public static final class SynModelSet26 {
        private final Map<SynState, SynStateModel26> map = new HashMap<SynState, SynStateModel26>();
        public void put(SynState s, SynStateModel26 m) { map.put(s, m); }
        public SynStateModel26 get(SynState s) { return map.get(s); }
    }

    private static long packUv26(float u, float v) {
        return ((Float.floatToIntBits(u) & 0xFFFFFFFFL) << 32) | (Float.floatToIntBits(v) & 0xFFFFFFFFL);
    }

    private static SynRecordQuad26 makeRecordCubeFace(int face, float u0, float v0, float u1, float v1, SynMatInfo26 mat) {
        QuadEntry q = VesselMmdl2Exporter.buildCubeFaceQuad(face, u0, v0, u1, v1, 0, true, 0);
        SynVec3[] pos = new SynVec3[4];
        long[] uvs = new long[4];
        for (int i = 0; i < 4; i++) {
            QuadVertex qv = q.vertex(i);
            pos[i] = new SynVec3(qv.posX(), qv.posY(), qv.posZ());
            uvs[i] = packUv26(qv.texU(), qv.texV());
        }
        return new SynRecordQuad26(pos, uvs, mat);
    }

    private static SymbolTable buildModern2612SymbolTable(boolean includePartGetQuads) throws IOException {
        return newModern2612SymbolGen(includePartGetQuads).build();
    }

    private static MvmapGen newModern2612SymbolGen(boolean includePartGetQuads) {
        MvmapGen g = new MvmapGen(SymbolTable.MC_26_1_2);
        String dDir = desc(SynDir.class);
        String dRng = desc(SynRandom.class);
        String dSpr = desc(SynSprite.class);
        String dSt = desc(SynState.class);
        String dMod = desc(SynStateModel26.class);
        String dVec = desc(SynVec3.class);
        String dMat = desc(SynMatInfo26.class);
        String dLyr = desc(SynLayer26.class);

        g.cls("net/minecraft/core/Direction", internal(SynDir.class));
        g.m("net/minecraft/core/Direction", "from3DDataValue", "(I)Lnet/minecraft/core/Direction;",
            "synFromId", "(I)" + dDir, true);
        g.cls("net/minecraft/util/RandomSource", internal(SynRandom.class));
        g.m("net/minecraft/util/RandomSource", "create", "(J)Lnet/minecraft/util/RandomSource;",
            "synCreate", "(J)" + dRng, true);
        g.m("net/minecraft/util/RandomSource", "setSeed", "(J)V", "synSetSeed", "(J)V", false);
        g.cls("net/minecraft/world/level/block/state/BlockBehaviour$BlockStateBase", internal(SynState.class));
        g.cls("net/minecraft/world/level/block/state/BlockState", internal(SynState.class));
        g.m("net/minecraft/world/level/block/state/BlockBehaviour$BlockStateBase", "canOcclude", "()Z",
            "synOcclude", "()Z", false);
        g.cls("net/minecraft/client/renderer/texture/TextureAtlasSprite", internal(SynSprite.class));
        g.cls("net/minecraft/client/renderer/block/BlockStateModelSet", internal(SynModelSet26.class));
        g.m("net/minecraft/client/renderer/block/BlockStateModelSet", "get",
            "(Lnet/minecraft/world/level/block/state/BlockState;)Lnet/minecraft/client/renderer/block/dispatch/BlockStateModel;",
            "get", "(" + dSt + ")" + dMod, false);
        g.cls("net/minecraft/client/renderer/block/dispatch/BlockStateModel", internal(SynStateModel26.class));
        g.m("net/minecraft/client/renderer/block/dispatch/BlockStateModel", "collectParts",
            "(Lnet/minecraft/util/RandomSource;Ljava/util/List;)V",
            "collectParts", "(" + dRng + "Ljava/util/List;)V", false);
        if (includePartGetQuads) {
            g.cls("net/minecraft/client/renderer/block/dispatch/BlockStateModelPart", internal(SynPart26.class));
            g.m("net/minecraft/client/renderer/block/dispatch/BlockStateModelPart", "getQuads",
                "(Lnet/minecraft/core/Direction;)Ljava/util/List;",
                "getQuads", "(" + dDir + ")Ljava/util/List;", false);
        }
        g.cls("net/minecraft/client/renderer/block/dispatch/WeightedVariants", internal(SynWeightedVariants26.class));
        g.f("net/minecraft/client/renderer/block/dispatch/WeightedVariants", "list", "list",
            desc(SynWeightedList26.class), false);
        g.cls("net/minecraft/util/random/WeightedList", internal(SynWeightedList26.class));
        g.m("net/minecraft/util/random/WeightedList", "unwrap", "()Ljava/util/List;",
            "unwrap", "()Ljava/util/List;", false);
        g.cls("net/minecraft/util/random/Weighted", internal(SynWeightedItem26.class));
        g.m("net/minecraft/util/random/Weighted", "value", "()Ljava/lang/Object;", "value", "()Ljava/lang/Object;", false);
        g.m("net/minecraft/util/random/Weighted", "weight", "()I", "weight", "()I", false);
        g.cls("net/minecraft/client/renderer/block/dispatch/multipart/MultiPartModel", internal(SynMultiPart26.class));
        g.f("net/minecraft/client/renderer/block/dispatch/multipart/MultiPartModel", "shared", "shared",
            desc(SynShared26.class), false);
        g.f("net/minecraft/client/renderer/block/dispatch/multipart/MultiPartModel", "models", "models",
            "Ljava/util/List;", false);
        g.cls("net/minecraft/client/renderer/block/dispatch/multipart/MultiPartModel$SharedBakedState",
            internal(SynShared26.class));
        g.m("net/minecraft/client/renderer/block/dispatch/multipart/MultiPartModel$SharedBakedState", "selectModels",
            "(Lnet/minecraft/world/level/block/state/BlockState;)Ljava/util/List;",
            "selectModels", "(" + dSt + ")Ljava/util/List;", false);
        g.cls("net/minecraft/client/resources/model/geometry/BakedQuad", internal(SynRecordQuad26.class));
        g.m("net/minecraft/client/resources/model/geometry/BakedQuad", "position", "(I)Lorg/joml/Vector3fc;",
            "position", "(I)" + dVec, false);
        g.m("net/minecraft/client/resources/model/geometry/BakedQuad", "packedUV", "(I)J",
            "packedUV", "(I)J", false);
        g.m("net/minecraft/client/resources/model/geometry/BakedQuad", "materialInfo",
            "()Lnet/minecraft/client/resources/model/geometry/BakedQuad$MaterialInfo;",
            "materialInfo", "()" + dMat, false);
        g.cls("net/minecraft/client/resources/model/geometry/BakedQuad$MaterialInfo", internal(SynMatInfo26.class));
        g.m("net/minecraft/client/resources/model/geometry/BakedQuad$MaterialInfo", "sprite",
            "()Lnet/minecraft/client/renderer/texture/TextureAtlasSprite;", "sprite", "()" + dSpr, false);
        g.m("net/minecraft/client/resources/model/geometry/BakedQuad$MaterialInfo", "layer",
            "()Lnet/minecraft/client/renderer/chunk/ChunkSectionLayer;", "layer", "()" + dLyr, false);
        g.m("net/minecraft/client/resources/model/geometry/BakedQuad$MaterialInfo", "tintIndex", "()I",
            "tintIndex", "()I", false);
        g.m("net/minecraft/client/resources/model/geometry/BakedQuad$MaterialInfo", "shade", "()Z",
            "shade", "()Z", false);
        g.m("net/minecraft/client/resources/model/geometry/BakedQuad$MaterialInfo", "flags", "()I",
            "flags", "()I", false);
        g.cls("net/minecraft/client/renderer/chunk/ChunkSectionLayer", internal(SynLayer26.class));
        g.cls("org/joml/Vector3fc", internal(SynVec3.class));
        g.m("org/joml/Vector3fc", "x", "()F", "x", "()F", false);
        g.m("org/joml/Vector3fc", "y", "()F", "y", "()F", false);
        g.m("org/joml/Vector3fc", "z", "()F", "z", "()F", false);
        return g;
    }

    private static void testReflectiveModern2612RecordPipelineAndMissingBindingsWarn() throws IOException {
        SymbolTable st = buildModern2612SymbolTable(true);
        SynModelSet26 set = new SynModelSet26();
        SynState sCutout = new SynState("leaves_26", false, SynOffsetType.NONE, SynFluid.EMPTY, SynRenderType.SOLID);
        SynMatInfo26 mat = new SynMatInfo26(null, SynLayer26.CUTOUT, 2, false, 2); // FLAG_ANIMATED = 2
        SynPart26 part = new SynPart26().put(SynDir.D1, Collections.singletonList(
            makeRecordCubeFace(1, 0.25f, 0.5f, 0.75f, 0.75f, mat)));
        set.put(sCutout, new SynSingle26(part));

        // Weighted + multipart in 26.1.2.
        SynState sMp = new SynState("wall_north", false, SynOffsetType.NONE, SynFluid.EMPTY, SynRenderType.SOLID);
        SynMatInfo26 solidMat = new SynMatInfo26(null, SynLayer26.SOLID, -1, true, 0);
        SynStateModel26 post = new SynSingle26(new SynPart26().put(null, Collections.singletonList(
            makeRecordCubeFace(1, 0f, 0f, 0.5f, 0.5f, solidMat))));
        SynStateModel26 armA = new SynSingle26(new SynPart26().put(SynDir.D2, Collections.singletonList(
            makeRecordCubeFace(2, 0f, 0f, 0.5f, 0.5f, solidMat))));
        SynStateModel26 armB = new SynSingle26(new SynPart26().put(SynDir.D2, Collections.singletonList(
            makeRecordCubeFace(2, 0.5f, 0f, 1f, 0.5f, solidMat))));
        SynWeightedVariants26 weightedArm = new SynWeightedVariants26(new SynWeightedList26(Arrays.asList(
            new SynWeightedItem26(armA, 5),
            new SynWeightedItem26(armB, 2)
        )));
        set.put(sMp, new SynMultiPart26(new SynShared26(Arrays.asList(
            new SynSelector26(x -> true, post),
            new SynSelector26(x -> x.tag.contains("north"), weightedArm),
            new SynSelector26(x -> x.tag.contains("south"), armB)
        ))));

        TintChannelResolver tintRes = (sid, bs, idx, fluid) -> idx == 2 ? VesselMmdl2Exporter.TINT_FOLIAGE : VesselMmdl2Exporter.TINT_NONE;
        HostDiagRing diag = new HostDiagRing(64, 0L);
        ReflectiveModelExportSource src = ReflectiveModelExportSource.forModern(
            st, VesselMmdl2ExporterTest.class.getClassLoader(), MethodHandles.publicLookup(),
            set, Arrays.asList(sCutout, sMp), Collections.emptyList(), tintRes, null, diag);
        check(src.isModelSet26(), "26.1.2 source detected BlockStateModelSet");
        check(src.hasRequiredBindings(), "26.1.2 source has all required bindings");
        checkEq(0, src.errorCount(), "26.1.2 export 0 errors");

        ExportResult res = VesselMmdl2Exporter.export(src);
        check(res.missingBindings().isEmpty(), "ExportResult missingBindings empty");
        Mmdl2Image img = VesselMmdl2Exporter.decode(res.bytes());
        checkEq(2, img.stateCount(), "26.1.2 stateCount 2");
        StateEntry e0 = img.state(0);
        checkEq(VesselMmdl2Exporter.PASS_CUTOUT, e0.renderPass(), "26.1.2 pass derived from MaterialInfo.layer()");
        checkEq(1, e0.variantCount(), "26.1.2 single variant");
        QuadEntry q0 = img.quad((int) img.variant((int) e0.firstVariant()).firstQuad());
        checkEq(VesselMmdl2Exporter.FACE_UP, q0.cullFace(), "26.1.2 cull face UP");
        checkEq(VesselMmdl2Exporter.TINT_FOLIAGE, q0.tintChannel(), "26.1.2 tint foliage");
        check(!q0.shade(), "26.1.2 shade false");
        check((q0.spriteFlags() & VesselMmdl2Exporter.SPRITE_FLAG_CUTOUT) != 0, "26.1.2 cutout sprite flag");
        check((q0.spriteFlags() & VesselMmdl2Exporter.SPRITE_FLAG_ANIMATED) != 0, "26.1.2 animated sprite flag");
        check(Math.abs(q0.vertex(0).texU() - 0.25f) < 0.002f, "26.1.2 UV.u unpacked from packedUV");

        // 26.1.2 multipart with nested WeightedVariants expands into 2 weighted variants (5 and 2), 2 quads each.
        StateEntry e1 = img.state(1);
        checkEq(VesselMmdl2Exporter.STATE_FLAG_RANDOM_VARIANT, e1.flags(), "26.1.2 weighted multipart -> RANDOM_VARIANT");
        checkEq(2, e1.variantCount(), "26.1.2 weighted multipart -> 2 combinations");
        checkEq(5, img.variant((int) e1.firstVariant()).weight(), "combo 0 weight 5");
        checkEq(2, img.variant((int) e1.firstVariant() + 1).weight(), "combo 1 weight 2");
        checkEq(2, img.variant((int) e1.firstVariant()).quadCount(), "combo 0 has post + armA");
        checkEq(2, img.variant((int) e1.firstVariant() + 1).quadCount(), "combo 1 has post + armB");

        // Missing required binding logs WARN to HostDiagRing and populates ExportResult.missingBindings().
        SymbolTable brokenSt = buildModern2612SymbolTable(false);
        HostDiagRing warnDiag = new HostDiagRing(64, 0L);
        ReflectiveModelExportSource brokenSrc = ReflectiveModelExportSource.forModern(
            brokenSt, VesselMmdl2ExporterTest.class.getClassLoader(), MethodHandles.publicLookup(),
            set, Collections.singletonList(sCutout), Collections.emptyList(), null, null, warnDiag);
        check(!brokenSrc.hasRequiredBindings(), "missing BlockStateModelPart.getQuads flagged");
        check(brokenSrc.missingBindings().contains("BlockStateModelPart.getQuads"), "missing binding named");
        check(warnDiag.totalRecorded() >= 1L, "WARN logged to HostDiagRing for missing bindings");
        boolean sawWarn = false;
        List<HostDiagRing.Entry> entries = warnDiag.snapshot();
        for (int i = 0; i < entries.size(); i++) {
            if (entries.get(i).severity() == HostDiagRing.Severity.WARN
                && "MMDL2_MISSING_BINDINGS".equals(entries.get(i).code())) {
                sawWarn = true;
            }
        }
        check(sawWarn, "MMDL2_MISSING_BINDINGS recorded at WARN severity");
        ExportResult brokenRes = VesselMmdl2Exporter.export(brokenSrc);
        check(!brokenRes.missingBindings().isEmpty(), "ExportResult exposes missing bindings");
    }

    private static void testNestedWeightedMultiPartExpansionAndCap() throws IOException {
        SymbolTable st = buildModernSymbolTable(SymbolTable.MC_1_21_1);
        SynShaper shaper = new SynShaper();
        SynSprite spr = new SynSprite(false);
        SynState s = new SynState("mp_nested", false, SynOffsetType.NONE, SynFluid.EMPTY, SynRenderType.SOLID);

        SynSimpleModel base = new SynSimpleModel().put(SynDir.D0, Collections.singletonList(
            new SynQuad(packCubeFaceInts(0, 0f, 0f, 0.2f, 0.2f), -1, true, spr)));
        SynSimpleModel a1 = new SynSimpleModel().put(SynDir.D2, Collections.singletonList(
            new SynQuad(packCubeFaceInts(2, 0.1f, 0f, 0.2f, 0.2f), -1, true, spr)));
        SynSimpleModel a2 = new SynSimpleModel().put(SynDir.D2, Collections.singletonList(
            new SynQuad(packCubeFaceInts(2, 0.3f, 0f, 0.4f, 0.2f), -1, true, spr)));
        SynSimpleModel b1 = new SynSimpleModel().put(SynDir.D3, Collections.singletonList(
            new SynQuad(packCubeFaceInts(3, 0.5f, 0f, 0.6f, 0.2f), -1, true, spr)));
        SynSimpleModel b2 = new SynSimpleModel().put(SynDir.D3, Collections.singletonList(
            new SynQuad(packCubeFaceInts(3, 0.7f, 0f, 0.8f, 0.2f), -1, true, spr)));

        Predicate<SynState> always = x -> true;
        shaper.put(s, new SynMultiPartModel(Arrays.<Object>asList(
            new SynPair(always, base),
            new SynPair(always, new SynWeightedModel(Arrays.asList(new SynWrapper(a1, 2), new SynWrapper(a2, 3)))),
            new SynPair(always, new SynWeightedModel(Arrays.asList(new SynWrapper(b1, 5), new SynWrapper(b2, 7))))
        )));

        // Huge multipart (3^8 = 6561 > 256) triggers cap cleanly and warns.
        SynState sCap = new SynState("mp_huge", false, SynOffsetType.NONE, SynFluid.EMPTY, SynRenderType.SOLID);
        List<Object> many = new ArrayList<Object>();
        for (int i = 0; i < 8; i++) {
            many.add(new SynPair(always, new SynWeightedModel(Arrays.asList(
                new SynWrapper(a1, 10), new SynWrapper(a2, 2), new SynWrapper(b1, 1)))));
        }
        shaper.put(sCap, new SynMultiPartModel(many));

        HostDiagRing diag = new HostDiagRing(64, 0L);
        ReflectiveModelExportSource src = ReflectiveModelExportSource.forModern(
            st, VesselMmdl2ExporterTest.class.getClassLoader(), MethodHandles.publicLookup(),
            shaper, Arrays.asList(s, sCap), Collections.emptyList(), null, null, diag);
        Mmdl2Image img = VesselMmdl2Exporter.decode(VesselMmdl2Exporter.export(src).bytes());

        StateEntry e0 = img.state(0);
        checkEq(VesselMmdl2Exporter.STATE_FLAG_RANDOM_VARIANT, e0.flags(), "nested weighted multipart uses RANDOM_VARIANT");
        checkEq(4, e0.variantCount(), "2x2 Cartesian expansion produces 4 variants");
        int[] expectedW = { 10, 14, 15, 21 };
        for (int i = 0; i < 4; i++) {
            VariantEntry v = img.variant((int) e0.firstVariant() + i);
            checkEq(expectedW[i], v.weight(), "expanded combo " + i + " weight");
            checkEq(3, v.quadCount(), "expanded combo " + i + " combines base+a+b quads");
        }

        StateEntry e1 = img.state(1);
        check(e1.variantCount() <= ReflectiveModelExportSource.MAX_MULTIPART_WEIGHTED_COMBINATIONS,
            "capped multipart stays <= MAX_MULTIPART_WEIGHTED_COMBINATIONS");
        checkEq(1, src.cappedMultipartStates(), "cappedMultipartStates == 1");
    }

    private static void testNestedWeightedMultiPartWeightNormalization() throws IOException {
        SymbolTable st = buildModernSymbolTable(SymbolTable.MC_1_21_1);
        SynShaper shaper = new SynShaper();
        SynSprite spr = new SynSprite(false);
        Predicate<SynState> always = x -> true;

        // 0: 5 binary groups weighted 30,000 : 60,000 (32 combinations).
        // Unnormalized 30,000^5 and 60,000^5 both exceed Long.MAX_VALUE; normalization must
        // preserve the 32:1 ratio (65535 vs 2048) instead of saturating every combo to 65535.
        SynState sOverflow32 = new SynState(
            "mp_overflow_32", false, SynOffsetType.NONE, SynFluid.EMPTY, SynRenderType.SOLID);
        List<Object> groups5 = new ArrayList<Object>(5);
        for (int g = 0; g < 5; g++) {
            float uLo = g * 0.16f;
            float uHi = uLo + 0.08f;
            SynSimpleModel lo = new SynSimpleModel().put(SynDir.D0, Collections.singletonList(
                new SynQuad(packCubeFaceInts(0, uLo, 0f, uLo + 0.06f, 0.2f), -1, true, spr)));
            SynSimpleModel hi = new SynSimpleModel().put(SynDir.D0, Collections.singletonList(
                new SynQuad(packCubeFaceInts(0, uHi, 0f, uHi + 0.06f, 0.2f), -1, true, spr)));
            groups5.add(new SynPair(always, new SynWeightedModel(Arrays.asList(
                new SynWrapper(lo, 30000), new SynWrapper(hi, 60000)))));
        }
        shaper.put(sOverflow32, new SynMultiPartModel(groups5));

        // 1: Small [1, 2] x [1, 3] groups stay exact integers [1, 3, 2, 6].
        SynSimpleModel m0 = new SynSimpleModel().put(SynDir.D2, Collections.singletonList(
            new SynQuad(packCubeFaceInts(2, 0.0f, 0f, 0.1f, 0.2f), -1, true, spr)));
        SynSimpleModel m1 = new SynSimpleModel().put(SynDir.D2, Collections.singletonList(
            new SynQuad(packCubeFaceInts(2, 0.2f, 0f, 0.3f, 0.2f), -1, true, spr)));
        SynSimpleModel m2 = new SynSimpleModel().put(SynDir.D3, Collections.singletonList(
            new SynQuad(packCubeFaceInts(3, 0.4f, 0f, 0.5f, 0.2f), -1, true, spr)));
        SynSimpleModel m3 = new SynSimpleModel().put(SynDir.D3, Collections.singletonList(
            new SynQuad(packCubeFaceInts(3, 0.6f, 0f, 0.7f, 0.2f), -1, true, spr)));
        SynState sSmall = new SynState(
            "mp_small_exact", false, SynOffsetType.NONE, SynFluid.EMPTY, SynRenderType.SOLID);
        shaper.put(sSmall, new SynMultiPartModel(Arrays.<Object>asList(
            new SynPair(always, new SynWeightedModel(Arrays.asList(new SynWrapper(m0, 1), new SynWrapper(m1, 2)))),
            new SynPair(always, new SynWeightedModel(Arrays.asList(new SynWrapper(m2, 1), new SynWrapper(m3, 3))))
        )));

        // 2: Exact u16 boundary [1, 255] x [1, 257] (255 * 257 == 65535) stays exact.
        SynState sBoundary = new SynState(
            "mp_u16_boundary", false, SynOffsetType.NONE, SynFluid.EMPTY, SynRenderType.SOLID);
        shaper.put(sBoundary, new SynMultiPartModel(Arrays.<Object>asList(
            new SynPair(always, new SynWeightedModel(Arrays.asList(new SynWrapper(m0, 1), new SynWrapper(m1, 255)))),
            new SynPair(always, new SynWeightedModel(Arrays.asList(new SynWrapper(m2, 1), new SynWrapper(m3, 257))))
        )));

        // 3: Just over u16 boundary [1, 256] x [1, 256] (65536 > 65535) scales cleanly.
        SynState sOver = new SynState(
            "mp_u16_over", false, SynOffsetType.NONE, SynFluid.EMPTY, SynRenderType.SOLID);
        shaper.put(sOver, new SynMultiPartModel(Arrays.<Object>asList(
            new SynPair(always, new SynWeightedModel(Arrays.asList(new SynWrapper(m0, 1), new SynWrapper(m1, 256)))),
            new SynPair(always, new SynWeightedModel(Arrays.asList(new SynWrapper(m2, 1), new SynWrapper(m3, 256))))
        )));

        // 4: Extreme ratio [1, 65535] x [1, 65535] clamps tiny positive combo to 1.
        SynState sExtreme = new SynState(
            "mp_extreme", false, SynOffsetType.NONE, SynFluid.EMPTY, SynRenderType.SOLID);
        shaper.put(sExtreme, new SynMultiPartModel(Arrays.<Object>asList(
            new SynPair(always, new SynWeightedModel(Arrays.asList(new SynWrapper(m0, 1), new SynWrapper(m1, 65535)))),
            new SynPair(always, new SynWeightedModel(Arrays.asList(new SynWrapper(m2, 1), new SynWrapper(m3, 65535))))
        )));

        // 5: Non-power-of-two overflow: 5 binary groups weighted 20,000 : 60,000 (243:1).
        SynState sThreeToOne = new SynState(
            "mp_overflow_243", false, SynOffsetType.NONE, SynFluid.EMPTY, SynRenderType.SOLID);
        List<Object> groups3to1 = new ArrayList<Object>(5);
        for (int g = 0; g < 5; g++) {
            groups3to1.add(new SynPair(always, new SynWeightedModel(Arrays.asList(
                new SynWrapper(m0, 20000), new SynWrapper(m1, 60000)))));
        }
        shaper.put(sThreeToOne, new SynMultiPartModel(groups3to1));

        // 6: Equal huge weights: 5 binary groups weighted 60,000 : 60,000 stay equal.
        SynState sEqual = new SynState(
            "mp_equal_huge", false, SynOffsetType.NONE, SynFluid.EMPTY, SynRenderType.SOLID);
        List<Object> groupsEq = new ArrayList<Object>(5);
        for (int g = 0; g < 5; g++) {
            groupsEq.add(new SynPair(always, new SynWeightedModel(Arrays.asList(
                new SynWrapper(m0, 60000), new SynWrapper(m1, 60000)))));
        }
        shaper.put(sEqual, new SynMultiPartModel(groupsEq));

        // 7: 8 binary groups weighted 30,000 : 60,000 (256 combos == cap, 256:1 ratio).
        SynState sFullCap = new SynState(
            "mp_overflow_256", false, SynOffsetType.NONE, SynFluid.EMPTY, SynRenderType.SOLID);
        List<Object> groups8 = new ArrayList<Object>(8);
        for (int g = 0; g < 8; g++) {
            groups8.add(new SynPair(always, new SynWeightedModel(Arrays.asList(
                new SynWrapper(m0, 30000), new SynWrapper(m1, 60000)))));
        }
        shaper.put(sFullCap, new SynMultiPartModel(groups8));

        // 8: Exact half-tie [600, 1100] x [1100, 1200] x [1, 2]: (600,1100,2) and (1100,1200,1)
        //    both weigh 1,320,000 (exact half of 2,640,000) and must both round to 32768.
        SynState sHalfTie = new SynState(
            "mp_half_tie", false, SynOffsetType.NONE, SynFluid.EMPTY, SynRenderType.SOLID);
        shaper.put(sHalfTie, new SynMultiPartModel(Arrays.<Object>asList(
            new SynPair(always, new SynWeightedModel(Arrays.asList(new SynWrapper(m0, 600), new SynWrapper(m1, 1100)))),
            new SynPair(always, new SynWeightedModel(Arrays.asList(new SynWrapper(m2, 1100), new SynWrapper(m3, 1200)))),
            new SynPair(always, new SynWeightedModel(Arrays.asList(new SynWrapper(m0, 1), new SynWrapper(m1, 2))))
        )));

        HostDiagRing diag = new HostDiagRing(64, 0L);
        List<SynState> states = Arrays.asList(
            sOverflow32, sSmall, sBoundary, sOver, sExtreme, sThreeToOne, sEqual, sFullCap, sHalfTie);
        ReflectiveModelExportSource src = ReflectiveModelExportSource.forModern(
            st, VesselMmdl2ExporterTest.class.getClassLoader(), MethodHandles.publicLookup(),
            shaper, states, Collections.emptyList(), null, null, diag);
        Mmdl2Image img = VesselMmdl2Exporter.decode(VesselMmdl2Exporter.export(src).bytes());
        checkEq(0, src.cappedMultipartStates(), "none of the normalization test states exceed the 256 cap");

        // Verify 5x [30,000, 60,000]: exact rounded weights per low-branch count and 32:1 ratio.
        StateEntry e0 = img.state(0);
        checkEq(VesselMmdl2Exporter.STATE_FLAG_RANDOM_VARIANT, e0.flags(), "5x 30k:60k uses RANDOM_VARIANT");
        checkEq(32, e0.variantCount(), "5x 30k:60k produces 32 combinations");
        int[] expectedByLoCount = { 65535, 32768, 16384, 8192, 4096, 2048 };
        int minW = Integer.MAX_VALUE;
        int maxW = Integer.MIN_VALUE;
        for (int i = 0; i < 32; i++) {
            VariantEntry v = img.variant((int) e0.firstVariant() + i);
            int loCount = 5 - Integer.bitCount(i);
            int w = v.weight();
            checkEq(expectedByLoCount[loCount], w, "5x 30k:60k combo " + i + " weight");
            checkEq(5, v.quadCount(), "5x 30k:60k combo " + i + " quadCount");
            if (w < minW) {
                minW = w;
            }
            if (w > maxW) {
                maxW = w;
            }
        }
        checkEq(2048, minW, "5x 30k:60k min weight is 2048");
        checkEq(65535, maxW, "5x 30k:60k max weight is 65535");
        check(Math.abs(((double) maxW / (double) minW) - 32.0) < 0.01, "5x 30k:60k preserves 32:1 ratio");

        // Verify small [1, 2] x [1, 3].
        StateEntry e1 = img.state(1);
        checkEq(4, e1.variantCount(), "[1,2]x[1,3] produces 4 combinations");
        int[] expSmall = { 1, 3, 2, 6 };
        for (int i = 0; i < 4; i++) {
            checkEq(expSmall[i], img.variant((int) e1.firstVariant() + i).weight(),
                "[1,2]x[1,3] exact weight " + i);
        }

        // Verify exact u16 boundary [1, 255] x [1, 257].
        StateEntry e2 = img.state(2);
        int[] expBoundary = { 1, 257, 255, 65535 };
        for (int i = 0; i < 4; i++) {
            checkEq(expBoundary[i], img.variant((int) e2.firstVariant() + i).weight(),
                "[1,255]x[1,257] exact boundary weight " + i);
        }

        // Verify just over u16 boundary [1, 256] x [1, 256].
        StateEntry e3 = img.state(3);
        int[] expOver = { 1, 256, 256, 65535 };
        for (int i = 0; i < 4; i++) {
            checkEq(expOver[i], img.variant((int) e3.firstVariant() + i).weight(),
                "[1,256]x[1,256] scaled weight " + i);
        }

        // Verify extreme ratio [1, 65535] x [1, 65535] clamps tiny positive combos to 1.
        StateEntry e4 = img.state(4);
        int[] expExtreme = { 1, 1, 1, 65535 };
        for (int i = 0; i < 4; i++) {
            checkEq(expExtreme[i], img.variant((int) e4.firstVariant() + i).weight(),
                "[1,65535]x[1,65535] clamped weight " + i);
        }

        // Verify 5x [20,000, 60,000] (243:1).
        StateEntry e5 = img.state(5);
        checkEq(32, e5.variantCount(), "5x 20k:60k produces 32 combinations");
        checkEq(270, img.variant((int) e5.firstVariant()).weight(), "5x 20k:60k min weight is 270");
        checkEq(65535, img.variant((int) e5.firstVariant() + 31).weight(), "5x 20k:60k max weight is 65535");

        // Verify 5x [60,000, 60,000] stay equal.
        StateEntry e6 = img.state(6);
        for (int i = 0; i < 32; i++) {
            checkEq(65535, img.variant((int) e6.firstVariant() + i).weight(),
                "5x 60k:60k combo " + i + " stays 65535");
        }

        // Verify 8x [30,000, 60,000] (256 combinations, 256:1 ratio).
        StateEntry e7 = img.state(7);
        checkEq(256, e7.variantCount(), "8x 30k:60k produces 256 combinations");
        checkEq(256, img.variant((int) e7.firstVariant()).weight(), "8x 30k:60k min weight is 256");
        checkEq(65535, img.variant((int) e7.firstVariant() + 255).weight(), "8x 30k:60k max weight is 65535");

        // Verify direct zero / negative / non-finite guards on quantizeNormalizedWeight.
        checkEq(1, ReflectiveModelExportSource.quantizeNormalizedWeight(0.0, 1.0), "quantize 0.0 -> 1");
        checkEq(1, ReflectiveModelExportSource.quantizeNormalizedWeight(-0.0, 1.0), "quantize -0.0 -> 1");
        checkEq(1, ReflectiveModelExportSource.quantizeNormalizedWeight(-1.0, 1.0), "quantize negative -> 1");
        checkEq(1, ReflectiveModelExportSource.quantizeNormalizedWeight(Double.NaN, 1.0), "quantize NaN -> 1");
        checkEq(1, ReflectiveModelExportSource.quantizeNormalizedWeight(Double.POSITIVE_INFINITY, 1.0),
            "quantize +Inf -> 1");
        checkEq(1, ReflectiveModelExportSource.quantizeNormalizedWeight(Double.NEGATIVE_INFINITY, 1.0),
            "quantize -Inf -> 1");
        checkEq(1, ReflectiveModelExportSource.quantizeNormalizedWeight(1.0, 0.0), "quantize max 0.0 -> 1");
        checkEq(1, ReflectiveModelExportSource.quantizeNormalizedWeight(1.0, Double.NaN), "quantize max NaN -> 1");
        checkEq(1, ReflectiveModelExportSource.quantizeNormalizedWeight(1.0, Double.POSITIVE_INFINITY),
            "quantize max +Inf -> 1");
        checkEq(1, ReflectiveModelExportSource.quantizeNormalizedWeight(Double.MIN_VALUE, 1.0),
            "quantize subnormal -> 1");
        checkEq(65535, ReflectiveModelExportSource.quantizeNormalizedWeight(1.0, 1.0), "quantize 1.0/1.0 -> 65535");
        checkEq(32768, ReflectiveModelExportSource.quantizeNormalizedWeight(0.5, 1.0), "quantize 0.5/1.0 -> 32768");
        checkEq(65535, ReflectiveModelExportSource.quantizeNormalizedWeight(Double.MAX_VALUE, Double.MIN_VALUE),
            "quantize weight >= maxWeight without overflow -> 65535");

        // Verify [600, 1100] x [1100, 1200] x [1, 2] half-tie symmetry.
        StateEntry e8 = img.state(8);
        checkEq(8, e8.variantCount(), "[600,1100]x[1100,1200]x[1,2] produces 8 combinations");
        int wTieA = img.variant((int) e8.firstVariant() + 1).weight(); // 600 * 1100 * 2 = 1,320,000
        int wTieB = img.variant((int) e8.firstVariant() + 6).weight(); // 1100 * 1200 * 1 = 1,320,000
        int wTieMax = img.variant((int) e8.firstVariant() + 7).weight(); // 1100 * 1200 * 2 = 2,640,000
        checkEq(32768, wTieA, "(600,1100,2) exact half-tie rounds to 32768");
        checkEq(32768, wTieB, "(1100,1200,1) exact half-tie rounds to 32768");
        checkEq(65535, wTieMax, "(1100,1200,2) max product maps to 65535");

        // Verify BigInteger exact half-tie resolver for below, equal, and above half.
        BigInteger denom = new BigInteger("264000000000000000000");
        BigInteger half = new BigInteger("132000000000000000000");
        checkEq(32767, ReflectiveModelExportSource.resolveExactHalfTie(half.subtract(BigInteger.ONE), denom, 32767L),
            "resolveExactHalfTie strictly below half -> 32767");
        checkEq(32768, ReflectiveModelExportSource.resolveExactHalfTie(half, denom, 32767L),
            "resolveExactHalfTie exact half -> 32768");
        checkEq(32768, ReflectiveModelExportSource.resolveExactHalfTie(half.add(BigInteger.ONE), denom, 32767L),
            "resolveExactHalfTie strictly above half -> 32768");
    }

    private static void testWeightedMultiPartAlternativeQuadLimit() throws IOException {
        SymbolTable st = buildModernSymbolTable(SymbolTable.MC_1_21_1);
        SynSprite spr = new SynSprite(false);
        SynQuad qDown = new SynQuad(packCubeFaceInts(0, 0.0f, 0.0f, 0.2f, 0.2f), -1, true, spr);
        SynQuad qUp = new SynQuad(packCubeFaceInts(1, 0.2f, 0.0f, 0.4f, 0.2f), -1, true, spr);
        SynQuad qNorth = new SynQuad(packCubeFaceInts(2, 0.4f, 0.0f, 0.6f, 0.2f), -1, true, spr);
        Predicate<SynState> always = x -> true;

        // Exact u16 boundary (32768 + 32767 = 65535) merges without error and keeps cull mask.
        SynSimpleModel m32768 = new SynSimpleModel().put(SynDir.D0, Collections.nCopies(32768, qDown));
        SynSimpleModel m32767 = new SynSimpleModel().put(SynDir.D1, Collections.nCopies(32767, qUp));
        SynSimpleModel mAlt = new SynSimpleModel().put(SynDir.D2, Collections.singletonList(qNorth));
        SynMultiPartModel mpExact = new SynMultiPartModel(Arrays.<Object>asList(
            new SynPair(always, m32768),
            new SynPair(always, m32767)
        ));
        SynShaper shaperExact = new SynShaper();
        SynState sExact = new SynState("wmp_exact", false, SynOffsetType.NONE, SynFluid.EMPTY, SynRenderType.SOLID);
        shaperExact.put(sExact, new SynWeightedModel(Arrays.asList(
            new SynWrapper(mpExact, 5),
            new SynWrapper(mAlt, 3)
        )));
        ReflectiveModelExportSource srcExact = ReflectiveModelExportSource.forModern(
            st, VesselMmdl2ExporterTest.class.getClassLoader(), MethodHandles.publicLookup(),
            shaperExact, Collections.singletonList(sExact), Collections.emptyList(), null, null, null);
        Mmdl2Image imgExact = VesselMmdl2Exporter.decode(VesselMmdl2Exporter.export(srcExact).bytes());
        StateEntry seExact = imgExact.state(0);
        checkEq(VesselMmdl2Exporter.STATE_FLAG_RANDOM_VARIANT, seExact.flags(),
            "weighted multipart at u16 limit sets RANDOM_VARIANT");
        checkEq(2, seExact.variantCount(), "weighted multipart at u16 limit keeps both alternatives");
        VariantEntry vMerged = imgExact.variant((int) seExact.firstVariant());
        checkEq(5, vMerged.weight(), "merged alternative weight");
        checkEq(VesselMmdl2Exporter.U16_MAX, vMerged.quadCount(), "merged alternative quadCount == U16_MAX");
        checkEq((1 << VesselMmdl2Exporter.FACE_DOWN) | (1 << VesselMmdl2Exporter.FACE_UP),
            vMerged.cullFaceMask(), "merged alternative combines cull face mask");
        VariantEntry vOther = imgExact.variant((int) seExact.firstVariant() + 1);
        checkEq(3, vOther.weight(), "second alternative weight");
        checkEq(1, vOther.quadCount(), "second alternative quadCount");

        // Overflow by 1 (65535 + 1 = 65536) fails explicitly instead of clamping silently.
        SynSimpleModel m65535 = new SynSimpleModel().put(SynDir.D0, Collections.nCopies(65535, qDown));
        SynSimpleModel m1Up = new SynSimpleModel().put(SynDir.D1, Collections.singletonList(qUp));
        SynShaper shaperOver1 = new SynShaper();
        SynState sOver1 = new SynState("wmp_over1", false, SynOffsetType.NONE, SynFluid.EMPTY, SynRenderType.SOLID);
        shaperOver1.put(sOver1, new SynWeightedModel(Collections.singletonList(new SynWrapper(
            new SynMultiPartModel(Arrays.<Object>asList(new SynPair(always, m65535), new SynPair(always, m1Up))),
            7))));
        ReflectiveModelExportSource srcOver1 = ReflectiveModelExportSource.forModern(
            st, VesselMmdl2ExporterTest.class.getClassLoader(), MethodHandles.publicLookup(),
            shaperOver1, Collections.singletonList(sOver1), Collections.emptyList(), null, null, null);
        try {
            VesselMmdl2Exporter.export(srcOver1);
            failed++;
            System.err.println("FAIL [weighted multipart 65535+1]: expected IllegalArgumentException");
        } catch (IllegalArgumentException e) {
            String msg = e.getMessage() == null ? "" : e.getMessage();
            check(msg.contains("u16") && msg.contains("65536") && msg.contains("state 0"),
                "weighted multipart 65535+1 reports overflow total: " + msg);
        }

        // Overflow with remaining room > 0 (40000 + 40000 = 80000) fails explicitly before merging.
        SynSimpleModel m40000 = new SynSimpleModel().put(SynDir.D0, Collections.nCopies(40000, qDown));
        SynShaper shaperOver2 = new SynShaper();
        SynState sOver2 = new SynState("wmp_over2", false, SynOffsetType.NONE, SynFluid.EMPTY, SynRenderType.SOLID);
        shaperOver2.put(sOver2, new SynWeightedModel(Collections.singletonList(new SynWrapper(
            new SynMultiPartModel(Arrays.<Object>asList(new SynPair(always, m40000), new SynPair(always, m40000))),
            2))));
        ReflectiveModelExportSource srcOver2 = ReflectiveModelExportSource.forModern(
            st, VesselMmdl2ExporterTest.class.getClassLoader(), MethodHandles.publicLookup(),
            shaperOver2, Collections.singletonList(sOver2), Collections.emptyList(), null, null, null);
        try {
            VesselMmdl2Exporter.export(srcOver2);
            failed++;
            System.err.println("FAIL [weighted multipart 40000+40000]: expected IllegalArgumentException");
        } catch (IllegalArgumentException e) {
            String msg = e.getMessage() == null ? "" : e.getMessage();
            check(msg.contains("u16") && msg.contains("80000") && msg.contains("state 0"),
                "weighted multipart 40000+40000 reports overflow total: " + msg);
        }
    }

    private static void testReflectiveModernErrorReporting() throws IOException {
        SymbolTable st = buildModernSymbolTable(SymbolTable.MC_1_21_1);
        SynShaper shaper = new SynShaper();
        SynState s = new SynState("broken", false, SynOffsetType.NONE, SynFluid.EMPTY, SynRenderType.SOLID);
        shaper.put(s, new SynBrokenModel());
        HostDiagRing diag = new HostDiagRing(64, 0L);
        ReflectiveModelExportSource src = ReflectiveModelExportSource.forModern(
            st, VesselMmdl2ExporterTest.class.getClassLoader(), MethodHandles.publicLookup(),
            shaper, Collections.singletonList(s), Collections.emptyList(), null, null, diag);
        Mmdl2Image img = VesselMmdl2Exporter.decode(VesselMmdl2Exporter.export(src).bytes());
        checkEq(0, img.quadCount(), "broken quads dropped cleanly");
        checkEq(3, src.errorCount(), "3 errors recorded (throw + NaN + bad len)");
        check(diag.totalRecorded() >= 3L, "diagnostics logged to HostDiagRing");
    }

    // -------------------------------------------------------------------------
    // 11. Synthetic 1.7.10 ReflectiveModelExportSource
    // -------------------------------------------------------------------------

    /** Synthetic 1.7.10 IIcon. */
    public interface SynIcon17 {
        float synU0();
        float synU1();
        float synV0();
        float synV1();
    }

    /** Concrete synthetic 1.7.10 IIcon. */
    public static final class SynIconImpl17 implements SynIcon17 {
        private final float u0, u1, v0, v1;
        public SynIconImpl17(float u0, float u1, float v0, float v1) {
            this.u0 = u0; this.u1 = u1; this.v0 = v0; this.v1 = v1;
        }
        @Override public float synU0() { return u0; }
        @Override public float synU1() { return u1; }
        @Override public float synV0() { return v0; }
        @Override public float synV1() { return v1; }
    }

    /** Synthetic 1.7.10 Block. */
    public static final class SynBlock17 {
        private final boolean opaque;
        private final boolean normal;
        private final int pass;
        private final int renderType;
        private final SynIcon17[][] icons; // [meta][side]
        public SynBlock17(boolean opaque, boolean normal, int pass, int renderType, SynIcon17[][] icons) {
            this.opaque = opaque;
            this.normal = normal;
            this.pass = pass;
            this.renderType = renderType;
            this.icons = icons;
        }
        public SynIcon17 synIcon(int side, int meta) {
            return (icons != null && meta < icons.length && icons[meta] != null) ? icons[meta][side] : null;
        }
        public boolean synOpaque() { return opaque; }
        public boolean synNormal() { return normal; }
        public int synPass() { return pass; }
        public int synType() { return renderType; }
    }

    /** Synthetic 1.7.10 BiomeGenBase. */
    public static final class SynBiome17 {
        public final int synWaterMult;
        private final int grass;
        private final int foliage;
        public SynBiome17(int grass, int foliage, int water) {
            this.grass = grass;
            this.foliage = foliage;
            this.synWaterMult = water;
        }
        public int synGrass(int x, int y, int z) { return grass; }
        public int synFoliage(int x, int y, int z) { return foliage; }
    }

    private static void testReflectiveLegacy1710() throws IOException {
        MvmapGen g = new MvmapGen(SymbolTable.MC_1_7_10);
        g.cls("net/minecraft/block/Block", internal(SynBlock17.class));
        g.cls("net/minecraft/util/IIcon", internal(SynIcon17.class));
        g.cls("net/minecraft/world/biome/BiomeGenBase", internal(SynBiome17.class));
        g.m("net/minecraft/block/Block", "getIcon", "(II)Lnet/minecraft/util/IIcon;",
            "synIcon", "(II)" + desc(SynIcon17.class), false);
        g.m("net/minecraft/block/Block", "isOpaqueCube", "()Z", "synOpaque", "()Z", false);
        g.m("net/minecraft/block/Block", "renderAsNormalBlock", "()Z", "synNormal", "()Z", false);
        g.m("net/minecraft/block/Block", "getRenderBlockPass", "()I", "synPass", "()I", false);
        g.m("net/minecraft/block/Block", "getRenderType", "()I", "synType", "()I", false);
        g.m("net/minecraft/util/IIcon", "getMinU", "()F", "synU0", "()F", false);
        g.m("net/minecraft/util/IIcon", "getMaxU", "()F", "synU1", "()F", false);
        g.m("net/minecraft/util/IIcon", "getMinV", "()F", "synV0", "()F", false);
        g.m("net/minecraft/util/IIcon", "getMaxV", "()F", "synV1", "()F", false);
        g.m("net/minecraft/world/biome/BiomeGenBase", "getBiomeGrassColor", "(III)I", "synGrass", "(III)I", false);
        g.m("net/minecraft/world/biome/BiomeGenBase", "getBiomeFoliageColor", "(III)I", "synFoliage", "(III)I", false);
        g.f("net/minecraft/world/biome/BiomeGenBase", "waterColorMultiplier", "synWaterMult", "I", false);
        SymbolTable st17 = g.build();

        SynIcon17[] wool0 = new SynIcon17[6];
        SynIcon17[] wool1 = new SynIcon17[6];
        for (int s = 0; s < 6; s++) {
            wool0[s] = new SynIconImpl17(0.0f, 0.0625f, 0.0f, 0.0625f);
            wool1[s] = new SynIconImpl17(0.0625f, 0.125f, 0.0f, 0.0625f);
        }
        SynBlock17 wool = new SynBlock17(true, true, 0, 0, new SynIcon17[][] {wool0, wool1});
        SynBlock17 air = new SynBlock17(false, false, 0, -1, null);
        SynBlock17 water = new SynBlock17(false, false, 1, 4, new SynIcon17[][] {wool0});
        SynBlock17 leaves = new SynBlock17(false, false, 0, 0, new SynIcon17[][] {wool0});

        List<LegacyBlockEntry> entries = Arrays.asList(
            new LegacyBlockEntry(air, 0),
            new LegacyBlockEntry(wool, 0),
            new LegacyBlockEntry(wool, 1),
            new LegacyBlockEntry(water, 0),
            new LegacyBlockEntry(leaves, 0)
        );
        List<SynBiome17> biomes = Collections.singletonList(new SynBiome17(0x79C05A, 0x59AE30, 0x3F76E4));

        ReflectiveModelExportSource src = ReflectiveModelExportSource.forLegacy17(
            st17, VesselMmdl2ExporterTest.class.getClassLoader(), entries, biomes);
        check(src.isLegacy17(), "legacy17 flag");
        Mmdl2Image img = VesselMmdl2Exporter.decode(VesselMmdl2Exporter.export(src).bytes());
        checkEq(0, src.errorCount(), "1.7.10 export 0 errors");
        checkEq(5, img.stateCount(), "1.7.10 5 states");

        checkEq(0, img.state(0).variantCount(), "1.7.10 invisible air -> 0 variants");

        StateEntry w0 = img.state(1);
        checkEq(VesselMmdl2Exporter.PASS_SOLID, w0.renderPass(), "1.7.10 wool0 solid");
        checkEq(VesselMmdl2Exporter.STATE_FLAG_OPAQUE_FULL, w0.flags(), "1.7.10 wool0 opaque full");
        VariantEntry wv0 = img.variant((int) w0.firstVariant());
        checkEq(6, wv0.quadCount(), "1.7.10 wool0 6 quads");
        checkEq(0x3F, wv0.cullFaceMask(), "1.7.10 wool0 cull mask 0x3F");
        check(Math.abs(img.quad((int) wv0.firstQuad()).vertex(0).texU() - 0.0f) < 1e-4f, "1.7.10 wool0 u0=0");

        StateEntry w1 = img.state(2);
        VariantEntry wv1 = img.variant((int) w1.firstVariant());
        check(Math.abs(img.quad((int) wv1.firstQuad()).vertex(0).texU() - 0.0625f) < 1e-4f, "1.7.10 wool1 u0=0.0625");

        StateEntry wt = img.state(3);
        checkEq(VesselMmdl2Exporter.PASS_TRANSLUCENT, wt.renderPass(), "1.7.10 water translucent");
        checkEq(VesselMmdl2Exporter.STATE_FLAG_FLUID, wt.flags(), "1.7.10 water flags (cull_self on PaddedSection18)");
        checkEq(VesselMmdl2Exporter.TINT_WATER, img.quad((int) img.variant((int) wt.firstVariant()).firstQuad()).tintChannel(),
            "1.7.10 water tint channel");

        StateEntry lv = img.state(4);
        checkEq(VesselMmdl2Exporter.PASS_CUTOUT_MIPPED, lv.renderPass(), "1.7.10 leaves cutout_mipped");
        checkEq(0, lv.flags(), "1.7.10 leaves not opaque full");

        checkEq(0xFF5AC079, img.biome(0).grassAbgr8(), "1.7.10 biome grass ABGR8");
        checkEq(0xFF30AE59, img.biome(0).foliageAbgr8(), "1.7.10 biome foliage ABGR8");
        checkEq(0xFFE4763F, img.biome(0).waterAbgr8(), "1.7.10 biome water ABGR8");

        expectIae("legacy meta -1", () -> new LegacyBlockEntry(wool, -1));
        expectIae("legacy meta 16", () -> new LegacyBlockEntry(wool, 16));
    }

    private static void testReflectiveLegacy1710RealMappings() throws IOException {
        SymbolTable real17 = loadReal17SymbolTable();
        if (real17 == null) {
            System.out.println("[VesselMmdl2ExporterTest] note: 1.7.10 mappings not found; skipping real IIcon check");
            return;
        }
        final String clsBlock = "net/minecraft/block/Block";
        final String clsIcon = "net/minecraft/util/IIcon";
        final String blockObf = real17.findClass(clsBlock);
        final String iconObf = real17.findClass(clsIcon);
        check(blockObf != null && !blockObf.isEmpty(), "real 1.7.10 Block class mapped");
        check(iconObf != null && !iconObf.isEmpty(), "real 1.7.10 IIcon class mapped");

        final SymbolTable.Entry getIcon = real17.findMethod(clsBlock, "getIcon", "(II)L" + clsIcon + ";");
        final SymbolTable.Entry minU = real17.findMethod(clsIcon, "getMinU", "()F");
        final SymbolTable.Entry maxU = real17.findMethod(clsIcon, "getMaxU", "()F");
        final SymbolTable.Entry minV = real17.findMethod(clsIcon, "getMinV", "()F");
        final SymbolTable.Entry maxV = real17.findMethod(clsIcon, "getMaxV", "()F");
        check(getIcon != null && !getIcon.isStatic(), "real 1.7.10 Block.getIcon mapped non-static");
        check(minU != null && !minU.isStatic(), "real 1.7.10 IIcon.getMinU mapped non-static");
        check(maxU != null && !maxU.isStatic(), "real 1.7.10 IIcon.getMaxU mapped non-static");
        check(minV != null && !minV.isStatic(), "real 1.7.10 IIcon.getMinV mapped non-static");
        check(maxV != null && !maxV.isStatic(), "real 1.7.10 IIcon.getMaxV mapped non-static");
        if (blockObf == null || iconObf == null || getIcon == null
            || minU == null || maxU == null || minV == null || maxV == null) {
            return;
        }
        checkEq("(II)L" + iconObf + ";", getIcon.desc(), "real 1.7.10 Block.getIcon descriptor matches IIcon");
        checkEq("()F", minU.desc(), "real 1.7.10 IIcon.getMinU descriptor");
        checkEq("()F", maxU.desc(), "real 1.7.10 IIcon.getMaxU descriptor");
        checkEq("()F", minV.desc(), "real 1.7.10 IIcon.getMinV descriptor");
        checkEq("()F", maxV.desc(), "real 1.7.10 IIcon.getMaxV descriptor");
        Set<String> iconMethods = new HashSet<String>(
            Arrays.asList(minU.name(), maxU.name(), minV.name(), maxV.name()));
        checkEq(4, iconMethods.size(), "real 1.7.10 IIcon UV getter names are distinct");

        final SymbolTable.Entry isOpaque = real17.findMethod(clsBlock, "isOpaqueCube", "()Z");
        final SymbolTable.Entry isNormal = real17.findMethod(clsBlock, "renderAsNormalBlock", "()Z");
        final SymbolTable.Entry renderPass = real17.findMethod(clsBlock, "getRenderBlockPass", "()I");
        final SymbolTable.Entry renderType = real17.findMethod(clsBlock, "getRenderType", "()I");

        List<String[]> blockMethodDefs = new ArrayList<String[]>();
        blockMethodDefs.add(new String[] { getIcon.name(), getIcon.desc() });
        if (isOpaque != null) {
            blockMethodDefs.add(new String[] { isOpaque.name(), isOpaque.desc() });
        }
        if (isNormal != null) {
            blockMethodDefs.add(new String[] { isNormal.name(), isNormal.desc() });
        }
        if (renderPass != null) {
            blockMethodDefs.add(new String[] { renderPass.name(), renderPass.desc() });
        }
        if (renderType != null) {
            blockMethodDefs.add(new String[] { renderType.name(), renderType.desc() });
        }

        final Map<String, byte[]> defs = new HashMap<String, byte[]>();
        defs.put(iconObf.replace('/', '.'), buildPublicInterface(iconObf, new String[][] {
            { minU.name(), "()F" },
            { maxU.name(), "()F" },
            { minV.name(), "()F" },
            { maxV.name(), "()F" }
        }));
        defs.put(blockObf.replace('/', '.'), buildPublicInterface(
            blockObf, blockMethodDefs.toArray(new String[0][])));

        final ClassLoader dynLoader = new ClassLoader(VesselMmdl2ExporterTest.class.getClassLoader()) {
            @Override
            protected Class<?> findClass(String name) throws ClassNotFoundException {
                byte[] bytes = defs.get(name);
                if (bytes == null) {
                    throw new ClassNotFoundException(name);
                }
                return defineClass(name, bytes, 0, bytes.length);
            }
        };
        final Class<?> iconCls;
        final Class<?> blockCls;
        try {
            iconCls = Class.forName(iconObf.replace('/', '.'), false, dynLoader);
            blockCls = Class.forName(blockObf.replace('/', '.'), false, dynLoader);
        } catch (ClassNotFoundException e) {
            throw new AssertionError("failed loading dynamic 1.7.10 interfaces", e);
        }

        final String minUName = minU.name();
        final String maxUName = maxU.name();
        final String minVName = minV.name();
        final String maxVName = maxV.name();
        final String getIconName = getIcon.name();
        final String opaqueName = isOpaque != null ? isOpaque.name() : null;
        final String normalName = isNormal != null ? isNormal.name() : null;
        final String passName = renderPass != null ? renderPass.name() : null;
        final String typeName = renderType != null ? renderType.name() : null;

        Object blockProxy = Proxy.newProxyInstance(
            dynLoader,
            new Class<?>[] { blockCls },
            new InvocationHandler() {
                @Override
                public Object invoke(Object proxy, Method method, Object[] args) {
                    String n = method.getName();
                    if (getIconName.equals(n) && method.getParameterCount() == 2) {
                        final int side = ((Integer) args[0]).intValue();
                        final int meta = ((Integer) args[1]).intValue();
                        final float u0 = 0.0625f * side;
                        final float u1 = 0.0625f * (side + 1);
                        final float v0 = 0.25f + 0.0625f * meta;
                        final float v1 = 0.3125f + 0.0625f * meta;
                        return Proxy.newProxyInstance(
                            dynLoader,
                            new Class<?>[] { iconCls },
                            new InvocationHandler() {
                                @Override
                                public Object invoke(Object ip, Method im, Object[] ia) {
                                    String in = im.getName();
                                    if (minUName.equals(in)) {
                                        return Float.valueOf(u0);
                                    }
                                    if (maxUName.equals(in)) {
                                        return Float.valueOf(u1);
                                    }
                                    if (minVName.equals(in)) {
                                        return Float.valueOf(v0);
                                    }
                                    if (maxVName.equals(in)) {
                                        return Float.valueOf(v1);
                                    }
                                    throw new UnsupportedOperationException(in);
                                }
                            }
                        );
                    }
                    if (opaqueName != null && opaqueName.equals(n) && method.getParameterCount() == 0) {
                        return Boolean.TRUE;
                    }
                    if (normalName != null && normalName.equals(n) && method.getParameterCount() == 0) {
                        return Boolean.TRUE;
                    }
                    if (passName != null && passName.equals(n) && method.getParameterCount() == 0) {
                        return Integer.valueOf(0);
                    }
                    if (typeName != null && typeName.equals(n) && method.getParameterCount() == 0) {
                        return Integer.valueOf(0);
                    }
                    throw new UnsupportedOperationException(n);
                }
            }
        );

        HostDiagRing diag = new HostDiagRing();
        List<LegacyBlockEntry> entries = Arrays.asList(
            new LegacyBlockEntry(blockProxy, 0),
            new LegacyBlockEntry(blockProxy, 2)
        );
        ReflectiveModelExportSource src = ReflectiveModelExportSource.forLegacy17(
            real17, dynLoader, MethodHandles.publicLookup(), entries, Collections.emptyList(), null, diag);
        Mmdl2Image img = VesselMmdl2Exporter.decode(VesselMmdl2Exporter.export(src).bytes());
        checkEq(0, src.errorCount(), "real 1.7.10 mappings export 0 errors");
        List<HostDiagRing.Entry> diagEntries = diag.snapshot();
        for (int i = 0; i < diagEntries.size(); i++) {
            String msg = diagEntries.get(i).message();
            check(!msg.contains("Block.getIcon") && !msg.contains("IIcon."),
                "real 1.7.10 mappings bind Block.getIcon and IIcon without diagnostics: " + msg);
        }
        checkEq(2, img.stateCount(), "real 1.7.10 mappings exported 2 states");
        int[] metas = new int[] { 0, 2 };
        for (int si = 0; si < metas.length; si++) {
            int meta = metas[si];
            StateEntry st = img.state(si);
            checkEq(VesselMmdl2Exporter.PASS_SOLID, st.renderPass(), "real 1.7.10 state " + si + " solid");
            checkEq(VesselMmdl2Exporter.STATE_FLAG_OPAQUE_FULL, st.flags(),
                "real 1.7.10 state " + si + " opaque full");
            VariantEntry var = img.variant((int) st.firstVariant());
            checkEq(6, var.quadCount(), "real 1.7.10 state " + si + " 6 quads");
            checkEq(0x3F, var.cullFaceMask(), "real 1.7.10 state " + si + " cull mask 0x3F");
            for (int side = 0; side < 6; side++) {
                QuadEntry q = img.quad((int) var.firstQuad() + side);
                float qMinU = Float.POSITIVE_INFINITY;
                float qMaxU = Float.NEGATIVE_INFINITY;
                float qMinV = Float.POSITIVE_INFINITY;
                float qMaxV = Float.NEGATIVE_INFINITY;
                for (int vi = 0; vi < 4; vi++) {
                    QuadVertex v = q.vertex(vi);
                    qMinU = Math.min(qMinU, v.texU());
                    qMaxU = Math.max(qMaxU, v.texU());
                    qMinV = Math.min(qMinV, v.texV());
                    qMaxV = Math.max(qMaxV, v.texV());
                }
                int f = q.cullFace();
                check(f >= 0 && f < 6, "real 1.7.10 quad cullFace in range");
                check(Math.abs(qMinU - (0.0625f * f)) < 1e-4f, "real 1.7.10 meta=" + meta + " f=" + f + " minU");
                check(Math.abs(qMaxU - (0.0625f * (f + 1))) < 1e-4f,
                    "real 1.7.10 meta=" + meta + " f=" + f + " maxU");
                check(Math.abs(qMinV - (0.25f + 0.0625f * meta)) < 1e-4f,
                    "real 1.7.10 meta=" + meta + " f=" + f + " minV");
                check(Math.abs(qMaxV - (0.3125f + 0.0625f * meta)) < 1e-4f,
                    "real 1.7.10 meta=" + meta + " f=" + f + " maxV");
            }
        }
    }

    private static SymbolTable loadReal17SymbolTable() throws IOException {
        String prop = System.getProperty("marrow.mvmap.1710");
        if (prop == null || prop.trim().isEmpty()) {
            prop = System.getenv("MARROW_MVMAP_1710");
        }
        if (prop != null && !prop.trim().isEmpty()) {
            Path p = Paths.get(prop.trim());
            if (Files.isRegularFile(p)) {
                return SymbolTable.parse(Files.readAllBytes(p));
            }
        }
        String dir = System.getProperty("marrow.mvmap.dir");
        if (dir == null || dir.trim().isEmpty()) {
            dir = System.getenv("MARROW_MVMAP_DIR");
        }
        if (dir != null && !dir.trim().isEmpty()) {
            Path p = Paths.get(dir.trim()).resolve("1.7.10.mvmap");
            if (Files.isRegularFile(p)) {
                return SymbolTable.parse(Files.readAllBytes(p));
            }
        }
        Path cur = Paths.get("").toAbsolutePath().normalize();
        Path builtin = null;
        for (int depth = 0; depth < 6 && cur != null; depth++) {
            Path cand = cur.resolve("packages").resolve("core").resolve("mappings").resolve("builtin.blood");
            if (Files.isRegularFile(cand)) {
                builtin = cand;
                break;
            }
            cur = cur.getParent();
        }
        if (builtin == null) {
            return null;
        }
        MvmapGen gen = new MvmapGen(SymbolTable.MC_1_7_10);
        boolean in17 = false;
        List<String> lines = Files.readAllLines(builtin, StandardCharsets.UTF_8);
        for (int i = 0; i < lines.size(); i++) {
            String line = lines.get(i).trim();
            if (!in17) {
                if (line.startsWith("pub fn builtin_builder_1_7_10(")) {
                    in17 = true;
                }
                continue;
            }
            if ("}".equals(line)) {
                break;
            }
            if (line.startsWith("rc(mut b,")) {
                String[] parts = extractBloodStrings(line);
                if (parts.length == 2) {
                    gen.cls(parts[0], parts[1]);
                }
            } else if (line.startsWith("rf(mut b,")) {
                String[] parts = extractBloodStrings(line);
                if (parts.length == 4) {
                    gen.f(parts[0], parts[1], parts[2], parts[3], false);
                }
            } else if (line.startsWith("rm(mut b,")) {
                String[] parts = extractBloodStrings(line);
                if (parts.length == 5) {
                    gen.m(parts[0], parts[1], parts[2], parts[3], parts[4], false);
                }
            }
        }
        return gen.build();
    }

    private static String[] extractBloodStrings(String line) {
        List<String> out = new ArrayList<String>(6);
        int n = line.length();
        int i = 0;
        while (i < n) {
            if (line.charAt(i) != '"') {
                i++;
                continue;
            }
            i++;
            StringBuilder sb = new StringBuilder();
            while (i < n && line.charAt(i) != '"') {
                char c = line.charAt(i);
                if (c == '\\' && i + 1 < n) {
                    sb.append(line.charAt(i + 1));
                    i += 2;
                } else {
                    sb.append(c);
                    i++;
                }
            }
            if (i < n && line.charAt(i) == '"') {
                i++;
                out.add(sb.toString().replace("$$", "$"));
            }
        }
        return out.toArray(new String[0]);
    }

    private static byte[] buildPublicInterface(String internalName, String[][] methods) throws IOException {
        ByteArrayOutputStream baos = new ByteArrayOutputStream(128 + methods.length * 32);
        DataOutputStream out = new DataOutputStream(baos);
        out.writeInt(0xCAFEBABE);
        out.writeShort(0);
        out.writeShort(52);
        out.writeShort(5 + methods.length * 2);
        out.writeByte(1);
        out.writeUTF(internalName);
        out.writeByte(7);
        out.writeShort(1);
        out.writeByte(1);
        out.writeUTF("java/lang/Object");
        out.writeByte(7);
        out.writeShort(3);
        for (int i = 0; i < methods.length; i++) {
            out.writeByte(1);
            out.writeUTF(methods[i][0]);
            out.writeByte(1);
            out.writeUTF(methods[i][1]);
        }
        out.writeShort(0x0601); // ACC_PUBLIC | ACC_INTERFACE | ACC_ABSTRACT
        out.writeShort(2);
        out.writeShort(4);
        out.writeShort(0); // interfaces_count
        out.writeShort(0); // fields_count
        out.writeShort(methods.length);
        for (int i = 0; i < methods.length; i++) {
            out.writeShort(0x0401); // ACC_PUBLIC | ACC_ABSTRACT
            out.writeShort(5 + i * 2);
            out.writeShort(6 + i * 2);
            out.writeShort(0); // attributes_count
        }
        out.writeShort(0); // attributes_count
        out.flush();
        return baos.toByteArray();
    }

    // -------------------------------------------------------------------------
    // 12. Static hygiene check on VesselMmdl2Exporter.java
    // -------------------------------------------------------------------------

    // -------------------------------------------------------------------------
    // exportIntoOffHeapIfReady (1.21.1, 26.1.2, 1.7.10)
    // -------------------------------------------------------------------------

    /** Synthetic modern IdMapper backing BLOCK_STATE_REGISTRY. */
    public static final class SynIdMapper {
        private final List<Object> items;
        volatile int failAtId = -1;
        volatile Throwable failThrowable;

        public SynIdMapper(List<?> items) {
            this.items = new ArrayList<Object>(items);
        }

        public int synSize() {
            return items.size();
        }

        public Object synById(int id) {
            Throwable err = failThrowable;
            if (err != null && id == failAtId) {
                if (err instanceof RuntimeException) {
                    throw (RuntimeException) err;
                }
                if (err instanceof Error) {
                    throw (Error) err;
                }
                throw new RuntimeException(err);
            }
            return (id >= 0 && id < items.size()) ? items.get(id) : null;
        }
    }

    /** Synthetic modern Block holder exposing static BLOCK_STATE_REGISTRY. */
    public static final class SynBlockReg {
        public static SynIdMapper BLOCK_STATE_REGISTRY;
    }

    /** Synthetic 1.21.1 ModelManager counting getBlockModelShaper invocations. */
    public static final class SynModelManager21 {
        private final SynShaper shaper;
        int shaperCalls;

        public SynModelManager21(SynShaper shaper) {
            this.shaper = shaper;
        }

        public SynShaper synGetShaper() {
            shaperCalls++;
            return shaper;
        }
    }

    /** Synthetic 26.1.2 ModelManager counting getBlockStateModelSet invocations. */
    public static final class SynModelManager26 {
        private final SynModelSet26 modelSet;
        int setCalls;

        public SynModelManager26(SynModelSet26 modelSet) {
            this.modelSet = modelSet;
        }

        public SynModelSet26 getBlockStateModelSet() {
            setCalls++;
            return modelSet;
        }
    }

    /** Synthetic 1.7.10 ObjectIntIdentityMap. */
    public static final class SynObjIntMap17 {
        public final List<SynBlockHolder17> objectList;

        public SynObjIntMap17(List<SynBlockHolder17> objectList) {
            this.objectList = objectList;
        }
    }

    /** Synthetic 1.7.10 RegistryNamespaced. */
    public static final class SynReg17 {
        public final SynObjIntMap17 underlyingIntegerMap;

        public SynReg17(SynObjIntMap17 underlyingIntegerMap) {
            this.underlyingIntegerMap = underlyingIntegerMap;
        }
    }

    /** Synthetic 1.7.10 Block subclass carrying static blockRegistry and getBlockById. */
    public static final class SynBlockHolder17 {
        public static SynReg17 blockRegistry;
        public static SynBlock17[] byIdTable;
        static volatile int failByIdAt = -1;
        static volatile RuntimeException failByIdError;

        private final SynBlock17 delegate;

        public SynBlockHolder17(SynBlock17 delegate) {
            this.delegate = delegate;
        }

        public SynIcon17 synIcon(int side, int meta) {
            return delegate.synIcon(side, meta);
        }

        public boolean synOpaque() {
            return delegate.synOpaque();
        }

        public boolean synNormal() {
            return delegate.synNormal();
        }

        public int synPass() {
            return delegate.synPass();
        }

        public int synType() {
            return delegate.synType();
        }

        public static SynBlockHolder17 synGetBlockById(int id) {
            RuntimeException err = failByIdError;
            if (err != null && id == failByIdAt) {
                throw err;
            }
            if (byIdTable == null || id < 0 || id >= byIdTable.length || byIdTable[id] == null) {
                return null;
            }
            return new SynBlockHolder17(byIdTable[id]);
        }
    }

    private static SymbolTable buildModern1211ReadySym(boolean includeManager, boolean includeRegistry)
        throws IOException {
        MvmapGen g = newModernSymbolGen(SymbolTable.MC_1_21_1);
        if (includeManager) {
            g.cls("net/minecraft/client/resources/model/ModelManager", internal(SynModelManager21.class));
            g.m("net/minecraft/client/resources/model/ModelManager", "getBlockModelShaper",
                "()Lnet/minecraft/client/renderer/block/BlockModelShaper;",
                "synGetShaper", "()" + desc(SynShaper.class), false);
        }
        if (includeRegistry) {
            g.cls("net/minecraft/world/level/block/Block", internal(SynBlockReg.class));
            g.f("net/minecraft/world/level/block/Block", "BLOCK_STATE_REGISTRY",
                "BLOCK_STATE_REGISTRY", desc(SynIdMapper.class), true);
            g.cls("net/minecraft/core/IdMapper", internal(SynIdMapper.class));
            g.m("net/minecraft/core/IdMapper", "size", "()I", "synSize", "()I", false);
            g.m("net/minecraft/core/IdMapper", "byId", "(I)Ljava/lang/Object;",
                "synById", "(I)Ljava/lang/Object;", false);
        }
        return g.build();
    }

    private static void testExportIntoOffHeapIfReady1211AndReloadGenDedup() throws IOException {
        ClassLoader cl = VesselMmdl2ExporterTest.class.getClassLoader();
        NativeBackend backend = NativeBackend.create();
        OffHeapRegion region = backend.allocAligned(64L * 1024L, HostAbi.ALIGNMENT);
        OffHeapRegion otherRegion = backend.allocAligned(64L * 1024L, HostAbi.ALIGNMENT);
        OffHeapRegion tinyRegion = backend.allocAligned(16L, HostAbi.ALIGNMENT);
        region.fillZero(0L, 128L);
        tinyRegion.fillZero(0L, 16L);

        SynSprite staticSpr = new SynSprite(false);
        SynState sCube = new SynState("stone", true, SynOffsetType.NONE, SynFluid.EMPTY, SynRenderType.SOLID);
        SynSimpleModel mCube = new SynSimpleModel();
        for (int f = 0; f < 6; f++) {
            mCube.put(SynDir.synFromId(f), Collections.singletonList(
                new SynQuad(packCubeFaceInts(f, 0f, 0f, 0.25f, 0.25f), -1, true, staticSpr)));
        }
        SynState sFlower = new SynState("poppy", false, SynOffsetType.XZ, SynFluid.EMPTY, SynRenderType.CUTOUT);
        SynSimpleModel mFlower = new SynSimpleModel().put(null, Collections.singletonList(
            new SynQuad(packCubeFaceInts(2, 0f, 0f, 0.5f, 0.5f), -1, false, staticSpr)));
        SynShaper shaper = new SynShaper();
        shaper.put(sCube, mCube);
        shaper.put(sFlower, mFlower);
        SynModelManager21 mm = new SynModelManager21(shaper);

        SynIdMapper prevReg = SynBlockReg.BLOCK_STATE_REGISTRY;
        try {
            SynBlockReg.BLOCK_STATE_REGISTRY = new SynIdMapper(Arrays.<Object>asList(null, sCube, sFlower));
            SymbolTable fullSym = buildModern1211ReadySym(true, true);
            SymbolTable noMgrSym = buildModern1211ReadySym(false, true);
            SymbolTable noRegSym = buildModern1211ReadySym(true, false);
            SymbolTable emptySym = new MvmapGen(SymbolTable.MC_1_21_1).build();
            HostDiagRing diag = new HostDiagRing(64, 0L);

            // Fail-closed null / invalid argument / missing-symbol skips do not advance reloadGen.
            checkEq(0, VesselMmdl2Exporter.exportIntoOffHeapIfReady(
                HostAbi.MC_1_21_1, fullSym, cl, mm, null, 1L, diag), "null region skips");
            checkEq(0, VesselMmdl2Exporter.exportIntoOffHeapIfReady(
                HostAbi.MC_1_21_1, null, cl, mm, region, 1L, diag), "null sym skips");
            checkEq(0, VesselMmdl2Exporter.exportIntoOffHeapIfReady(
                999999, fullSym, cl, mm, region, 1L, diag), "unsupported mcVersion skips");
            checkEq(0, VesselMmdl2Exporter.exportIntoOffHeapIfReady(
                HostAbi.MC_1_21_1, fullSym, cl, null, region, 1L, diag), "null modelManager skips on modern");
            checkEq(0, VesselMmdl2Exporter.exportIntoOffHeapIfReady(
                HostAbi.MC_1_21_1, fullSym, cl, "wrong_type", region, 1L, diag), "wrong modelManager type skips");
            checkEq(0, VesselMmdl2Exporter.exportIntoOffHeapIfReady(
                HostAbi.MC_1_21_1, fullSym, cl, mm, region, -1L, 1L, true, null, diag), "negative offset skips");
            checkEq(0, VesselMmdl2Exporter.exportIntoOffHeapIfReady(
                HostAbi.MC_1_21_1, fullSym, cl, mm, region, region.byteSize() + 1L, 1L, true, null, diag),
                "past-end offset skips");
            checkEq(0, VesselMmdl2Exporter.exportIntoOffHeapIfReady(
                HostAbi.MC_1_21_1, emptySym, cl, mm, region, 1L, diag), "empty sym skips");
            checkEq(0, VesselMmdl2Exporter.exportIntoOffHeapIfReady(
                HostAbi.MC_1_21_1, noMgrSym, cl, mm, region, 1L, diag), "missing ModelManager skips");
            checkEq(0, VesselMmdl2Exporter.exportIntoOffHeapIfReady(
                HostAbi.MC_26_1_2, fullSym, cl, mm, region, 1L, diag), "1.21.1 sym rejected for 26.1.2");
            checkEq(0, mm.shaperCalls, "failed skips before shaper bind did not invoke ModelManager");
            checkEq(0, VesselMmdl2Exporter.exportIntoOffHeapIfReady(
                HostAbi.MC_1_21_1, noRegSym, cl, mm, region, 1L, diag), "missing BLOCK_STATE_REGISTRY skips");
            checkEq(0, VesselMmdl2Exporter.exportIntoOffHeapIfReady(
                HostAbi.MC_1_21_1, fullSym, cl, mm, tinyRegion, 1L, diag), "too-small region skips");
            checkEq(0, tinyRegion.getInt(0L), "too-small region remains untouched");
            checkEq(0, region.getInt(0L), "region remains untouched after all skips");

            // First valid export at reloadGen = 1 succeeds even though reloadGen = 1 previously skipped.
            int callsBefore = mm.shaperCalls;
            int exported = VesselMmdl2Exporter.exportIntoOffHeapIfReady(
                HostAbi.MC_1_21_1, fullSym, cl, mm, region, 1L, diag);
            checkEq(3, exported, "1.21.1 exportIntoOffHeapIfReady returns 3 states");
            checkEq(callsBefore + 1, mm.shaperCalls, "ModelManager.getBlockModelShaper invoked once");
            Header h1 = VesselMmdl2Exporter.decodeHeader(region, 0L);
            checkEq(VesselMmdl2Exporter.MAGIC, h1.magic(), "1.21.1 off-heap magic");
            checkEq(3L, h1.stateCount(), "1.21.1 off-heap stateCount");
            VesselMmdl2Exporter.verify(region, 0L, h1.totalBytes());
            byte[] raw1 = new byte[(int) h1.totalBytes()];
            region.getBytes(0L, raw1, 0, raw1.length);
            Mmdl2Image img1 = VesselMmdl2Exporter.decode(raw1);
            checkEq(0, img1.state(0).variantCount(), "state 0 null -> empty");
            checkEq(VesselMmdl2Exporter.STATE_FLAG_OPAQUE_FULL, img1.state(1).flags(), "state 1 opaque full");
            checkEq(VesselMmdl2Exporter.STATE_FLAG_OFFSET_XZ, img1.state(2).flags(), "state 2 offset XZ");

            // Duplicate and stale reloadGen are deduped without touching region or calling ModelManager.
            region.putByte(0L, (byte) 0x5A);
            checkEq(0, VesselMmdl2Exporter.exportIntoOffHeapIfReady(
                HostAbi.MC_1_21_1, fullSym, cl, mm, region, 1L, diag), "duplicate reloadGen=1 skipped");
            checkEq(0, VesselMmdl2Exporter.exportIntoOffHeapIfReady(
                HostAbi.MC_1_21_1, fullSym, cl, mm, region, 0L, diag), "stale reloadGen=0 skipped");
            checkEq(callsBefore + 1, mm.shaperCalls, "dedup skipped ModelManager call");
            checkEq(0x5A, region.getByte(0L) & 0xFF, "dedup did not overwrite region");

            // Advancing reloadGen to 2 re-exports updated registry.
            SynBlockReg.BLOCK_STATE_REGISTRY = new SynIdMapper(Arrays.<Object>asList(null, sCube, sFlower, sCube));
            int exported2 = VesselMmdl2Exporter.exportIntoOffHeapIfReady(
                HostAbi.MC_1_21_1, fullSym, cl, mm, region, 2L, diag);
            checkEq(4, exported2, "reloadGen=2 re-exports 4 states");
            checkEq(callsBefore + 2, mm.shaperCalls, "reloadGen=2 invoked ModelManager");
            Header h2 = VesselMmdl2Exporter.decodeHeader(region, 0L);
            checkEq(4L, h2.stateCount(), "reloadGen=2 stateCount == 4");
            VesselMmdl2Exporter.verify(region, 0L, h2.totalBytes());

            // clearReloadGuard allows re-exporting with a lower generation (0).
            VesselMmdl2Exporter.clearReloadGuard(region);
            int exportedCleared = VesselMmdl2Exporter.exportIntoOffHeapIfReady(
                HostAbi.MC_1_21_1, fullSym, cl, mm, region, 0L, diag);
            checkEq(4, exportedCleared, "clearReloadGuard allows reloadGen=0");

            // Distinct OffHeapRegion has an independent guard, accepts BlockModelShaper directly,
            // supports null loader fallback, and handles non-zero offset + biomes.
            List<SynBiome> biomes = Collections.singletonList(new SynBiome(0x91BD59, 0x77AB2F, 0x3F76E4));
            int exportedOther = VesselMmdl2Exporter.exportIntoOffHeapIfReady(
                HostAbi.MC_1_21_1, noMgrSym, null, shaper, otherRegion, 64L, 1L, true, biomes, diag);
            checkEq(4, exportedOther, "direct BlockModelShaper export at offset 64");
            Header ho = VesselMmdl2Exporter.decodeHeader(otherRegion, 64L);
            checkEq(1L, ho.biomeCount(), "biome count preserved");
            VesselMmdl2Exporter.verify(otherRegion, 64L, ho.totalBytes());
            checkEq(0, VesselMmdl2Exporter.exportIntoOffHeapIfReady(
                HostAbi.MC_1_21_1, noMgrSym, null, shaper, otherRegion, 64L, 1L, true, biomes, diag),
                "otherRegion reloadGen=1 deduped");
        } finally {
            SynBlockReg.BLOCK_STATE_REGISTRY = prevReg;
            VesselMmdl2Exporter.clearReloadGuard(region);
            VesselMmdl2Exporter.clearReloadGuard(otherRegion);
        }
    }

    private static void testExportIntoOffHeapIfReady2612AndLegacy17() throws IOException {
        ClassLoader cl = VesselMmdl2ExporterTest.class.getClassLoader();
        NativeBackend backend = NativeBackend.create();
        OffHeapRegion reg26 = backend.allocAligned(64L * 1024L, HostAbi.ALIGNMENT);
        OffHeapRegion reg17 = backend.allocAligned(64L * 1024L, HostAbi.ALIGNMENT);

        SynIdMapper prevReg = SynBlockReg.BLOCK_STATE_REGISTRY;
        SynReg17 prevReg17 = SynBlockHolder17.blockRegistry;
        SynBlock17[] prevById17 = SynBlockHolder17.byIdTable;
        try {
            // --- 26.1.2 ---
            MvmapGen g26 = newModern2612SymbolGen(true);
            g26.cls("net/minecraft/client/resources/model/ModelManager", internal(SynModelManager26.class));
            g26.m("net/minecraft/client/resources/model/ModelManager", "getBlockStateModelSet",
                "()Lnet/minecraft/client/renderer/block/BlockStateModelSet;",
                "getBlockStateModelSet", "()" + desc(SynModelSet26.class), false);
            g26.cls("net/minecraft/world/level/block/Block", internal(SynBlockReg.class));
            g26.f("net/minecraft/world/level/block/Block", "BLOCK_STATE_REGISTRY",
                "BLOCK_STATE_REGISTRY", desc(SynIdMapper.class), true);
            g26.cls("net/minecraft/core/IdMapper", internal(SynIdMapper.class));
            g26.m("net/minecraft/core/IdMapper", "size", "()I", "synSize", "()I", false);
            g26.m("net/minecraft/core/IdMapper", "byId", "(I)Ljava/lang/Object;",
                "synById", "(I)Ljava/lang/Object;", false);
            SymbolTable sym26 = g26.build();

            MvmapGen g26Broken = newModern2612SymbolGen(false);
            g26Broken.cls("net/minecraft/client/resources/model/ModelManager", internal(SynModelManager26.class));
            g26Broken.m("net/minecraft/client/resources/model/ModelManager", "getBlockStateModelSet",
                "()Lnet/minecraft/client/renderer/block/BlockStateModelSet;",
                "getBlockStateModelSet", "()" + desc(SynModelSet26.class), false);
            g26Broken.cls("net/minecraft/world/level/block/Block", internal(SynBlockReg.class));
            g26Broken.f("net/minecraft/world/level/block/Block", "BLOCK_STATE_REGISTRY",
                "BLOCK_STATE_REGISTRY", desc(SynIdMapper.class), true);
            g26Broken.cls("net/minecraft/core/IdMapper", internal(SynIdMapper.class));
            g26Broken.m("net/minecraft/core/IdMapper", "size", "()I", "synSize", "()I", false);
            g26Broken.m("net/minecraft/core/IdMapper", "byId", "(I)Ljava/lang/Object;",
                "synById", "(I)Ljava/lang/Object;", false);
            SymbolTable sym26Broken = g26Broken.build();

            SynModelSet26 set26 = new SynModelSet26();
            SynState st26 = new SynState("oak_26", true, SynOffsetType.NONE, SynFluid.EMPTY, SynRenderType.SOLID);
            SynMatInfo26 mat26 = new SynMatInfo26(null, SynLayer26.SOLID, -1, true, 0);
            SynPart26 part26 = new SynPart26();
            for (int f = 0; f < 6; f++) {
                part26.put(SynDir.synFromId(f), Collections.singletonList(
                    makeRecordCubeFace(f, 0f, 0f, 0.5f, 0.5f, mat26)));
            }
            set26.put(st26, new SynSingle26(part26));
            SynModelManager26 mm26 = new SynModelManager26(set26);
            SynBlockReg.BLOCK_STATE_REGISTRY = new SynIdMapper(Arrays.<Object>asList(null, st26));

            HostDiagRing diag26 = new HostDiagRing(64, 0L);
            checkEq(0, VesselMmdl2Exporter.exportIntoOffHeapIfReady(
                HostAbi.MC_26_1_2, SymbolTable.identity(SymbolTable.MC_26_1_2), cl, mm26, reg26, 1L, diag26),
                "26.1.2 empty identity table skips cleanly");
            checkEq(0, VesselMmdl2Exporter.exportIntoOffHeapIfReady(
                HostAbi.MC_26_1_2, sym26Broken, cl, mm26, reg26, 1L, diag26),
                "26.1.2 missing BlockStateModelPart.getQuads skips cleanly");
            boolean sawMissing26 = false;
            for (HostDiagRing.Entry e : diag26.snapshot()) {
                if ("MMDL2_MISSING_BINDINGS".equals(e.code())) {
                    sawMissing26 = true;
                    break;
                }
            }
            check(sawMissing26, "26.1.2 missing binding logged WARN");

            int c26Before = mm26.setCalls;
            checkEq(2, VesselMmdl2Exporter.exportIntoOffHeapIfReady(
                HostAbi.MC_26_1_2, sym26, cl, mm26, reg26, 1L, diag26),
                "26.1.2 exportIntoOffHeapIfReady exports 2 states");
            checkEq(c26Before + 1, mm26.setCalls, "26.1.2 ModelManager called once");
            Header h26 = VesselMmdl2Exporter.decodeHeader(reg26, 0L);
            VesselMmdl2Exporter.verify(reg26, 0L, h26.totalBytes());
            checkEq(0, VesselMmdl2Exporter.exportIntoOffHeapIfReady(
                HostAbi.MC_26_1_2, sym26, cl, mm26, reg26, 1L, diag26),
                "26.1.2 reloadGen=1 deduped");
            checkEq(2, VesselMmdl2Exporter.exportIntoOffHeapIfReady(
                HostAbi.MC_26_1_2, sym26, cl, mm26, reg26, 2L, diag26),
                "26.1.2 reloadGen=2 re-exports");

            // --- 1.7.10 ---
            SynIcon17[] woolIcons = new SynIcon17[6];
            for (int s = 0; s < 6; s++) {
                woolIcons[s] = new SynIconImpl17(0f, 0.25f, 0f, 0.25f);
            }
            SynBlock17 air17 = new SynBlock17(false, false, 0, -1, null);
            SynBlock17 wool17 = new SynBlock17(true, true, 0, 0, new SynIcon17[][] {woolIcons});
            SynBlockHolder17.blockRegistry = new SynReg17(new SynObjIntMap17(
                Arrays.asList(new SynBlockHolder17(air17), new SynBlockHolder17(wool17))));
            SynBlockHolder17.byIdTable = new SynBlock17[] {air17, wool17};

            MvmapGen g17Missing = new MvmapGen(SymbolTable.MC_1_7_10);
            g17Missing.cls("net/minecraft/block/Block", internal(SynBlock17.class));
            g17Missing.cls("net/minecraft/util/IIcon", internal(SynIcon17.class));
            HostDiagRing diag17 = new HostDiagRing(64, 0L);
            checkEq(0, VesselMmdl2Exporter.exportIntoOffHeapIfReady(
                HostAbi.MC_1_7_10, g17Missing.build(), cl, null, reg17, 1L, diag17),
                "1.7.10 missing getIcon skips gracefully");

            MvmapGen g17 = new MvmapGen(SymbolTable.MC_1_7_10);
            g17.cls("net/minecraft/block/Block", internal(SynBlockHolder17.class));
            g17.cls("net/minecraft/util/IIcon", internal(SynIcon17.class));
            g17.m("net/minecraft/block/Block", "getIcon", "(II)Lnet/minecraft/util/IIcon;",
                "synIcon", "(II)" + desc(SynIcon17.class), false);
            g17.m("net/minecraft/block/Block", "isOpaqueCube", "()Z", "synOpaque", "()Z", false);
            g17.m("net/minecraft/block/Block", "renderAsNormalBlock", "()Z", "synNormal", "()Z", false);
            g17.m("net/minecraft/block/Block", "getRenderBlockPass", "()I", "synPass", "()I", false);
            g17.m("net/minecraft/block/Block", "getRenderType", "()I", "synType", "()I", false);
            g17.m("net/minecraft/block/Block", "getBlockById", "(I)Lnet/minecraft/block/Block;",
                "synGetBlockById", "(I)" + desc(SynBlockHolder17.class), true);
            g17.m("net/minecraft/util/IIcon", "getMinU", "()F", "synU0", "()F", false);
            g17.m("net/minecraft/util/IIcon", "getMaxU", "()F", "synU1", "()F", false);
            g17.m("net/minecraft/util/IIcon", "getMinV", "()F", "synV0", "()F", false);
            g17.m("net/minecraft/util/IIcon", "getMaxV", "()F", "synV1", "()F", false);

            int exported17 = VesselMmdl2Exporter.exportIntoOffHeapIfReady(
                HostAbi.MC_1_7_10, g17.build(), cl, null, reg17, 1L, diag17);
            checkEq(32, exported17, "1.7.10 exports (maxId + 1) * 16 = 32 state slots with null modelManager");
            Header h17 = VesselMmdl2Exporter.decodeHeader(reg17, 0L);
            VesselMmdl2Exporter.verify(reg17, 0L, h17.totalBytes());
            byte[] raw17 = new byte[(int) h17.totalBytes()];
            reg17.getBytes(0L, raw17, 0, raw17.length);
            Mmdl2Image img17 = VesselMmdl2Exporter.decode(raw17);
            checkEq(0, img17.state(0).variantCount(), "1.7.10 air (id=0, meta=0) empty");
            checkEq(VesselMmdl2Exporter.STATE_FLAG_OPAQUE_FULL, img17.state(16).flags(),
                "1.7.10 wool (id=1, meta=0 -> slot 16) opaque full");
            checkEq(0, VesselMmdl2Exporter.exportIntoOffHeapIfReady(
                HostAbi.MC_1_7_10, g17.build(), cl, null, reg17, 1L, diag17),
                "1.7.10 reloadGen=1 deduped");

            // Also verify 1.7.10 Block.blockRegistry -> underlyingIntegerMap -> objectList path.
            g17.cls("net/minecraft/util/RegistryNamespaced", internal(SynReg17.class));
            g17.cls("net/minecraft/util/ObjectIntIdentityMap", internal(SynObjIntMap17.class));
            g17.f("net/minecraft/block/Block", "blockRegistry", "blockRegistry", desc(SynReg17.class), true);
            g17.f("net/minecraft/util/RegistryNamespaced", "underlyingIntegerMap",
                "underlyingIntegerMap", desc(SynObjIntMap17.class), false);
            g17.f("net/minecraft/util/ObjectIntIdentityMap", "objectList",
                "objectList", "Ljava/util/List;", false);
            checkEq(32, VesselMmdl2Exporter.exportIntoOffHeapIfReady(
                HostAbi.MC_1_7_10, g17.build(), cl, null, reg17, 2L, diag17),
                "1.7.10 blockRegistry.objectList path exports 32 slots at reloadGen=2");
        } finally {
            SynBlockReg.BLOCK_STATE_REGISTRY = prevReg;
            SynBlockHolder17.blockRegistry = prevReg17;
            SynBlockHolder17.byIdTable = prevById17;
            VesselMmdl2Exporter.clearReloadGuard(reg26);
            VesselMmdl2Exporter.clearReloadGuard(reg17);
        }
    }

    private static final class HookedOffHeapRegion implements OffHeapRegion {
        private final OffHeapRegion delegate;
        volatile Runnable beforePutBytes;
        final AtomicInteger activeWrites = new AtomicInteger();
        final AtomicInteger maxConcurrentWrites = new AtomicInteger();

        HookedOffHeapRegion(OffHeapRegion delegate) {
            this.delegate = delegate;
        }

        private void enterWrite() {
            int cur = activeWrites.incrementAndGet();
            for (;;) {
                int prev = maxConcurrentWrites.get();
                if (cur <= prev || maxConcurrentWrites.compareAndSet(prev, cur)) {
                    break;
                }
            }
        }

        @Override public long address() { return delegate.address(); }
        @Override public long byteSize() { return delegate.byteSize(); }
        @Override public byte getByte(long offset) { return delegate.getByte(offset); }
        @Override public short getShort(long offset) { return delegate.getShort(offset); }
        @Override public int getInt(long offset) { return delegate.getInt(offset); }
        @Override public long getLong(long offset) { return delegate.getLong(offset); }
        @Override public float getFloat(long offset) { return delegate.getFloat(offset); }
        @Override public double getDouble(long offset) { return delegate.getDouble(offset); }
        @Override public void putByte(long offset, byte value) { delegate.putByte(offset, value); }
        @Override public void putShort(long offset, short value) { delegate.putShort(offset, value); }
        @Override public void putInt(long offset, int value) { delegate.putInt(offset, value); }
        @Override public void putLong(long offset, long value) { delegate.putLong(offset, value); }
        @Override public void putFloat(long offset, float value) { delegate.putFloat(offset, value); }
        @Override public void putDouble(long offset, double value) { delegate.putDouble(offset, value); }
        @Override public void getBytes(long offset, byte[] dst, int dstOff, int len) {
            delegate.getBytes(offset, dst, dstOff, len);
        }
        @Override public void putBytes(long offset, byte[] src, int srcOff, int len) {
            enterWrite();
            try {
                Runnable hook = beforePutBytes;
                if (hook != null) {
                    hook.run();
                }
                delegate.putBytes(offset, src, srcOff, len);
            } finally {
                activeWrites.decrementAndGet();
            }
        }
        @Override public long loadLongAcquire(long offset) { return delegate.loadLongAcquire(offset); }
        @Override public void storeLongRelease(long offset, long value) { delegate.storeLongRelease(offset, value); }
        @Override public void fillZero(long offset, long len) { delegate.fillZero(offset, len); }
    }

    private static boolean waitForThreadState(Thread thread, Thread.State target, long timeoutMs) {
        long deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(timeoutMs);
        while (thread.getState() != target && thread.isAlive() && System.nanoTime() < deadline) {
            Thread.yield();
        }
        return thread.getState() == target;
    }

    private static byte[] readImageBytes(OffHeapRegion region, long offset) {
        Header h = VesselMmdl2Exporter.decodeHeader(region, offset);
        byte[] out = new byte[(int) h.totalBytes()];
        region.getBytes(offset, out, 0, out.length);
        return out;
    }

    private static void testExportIntoOffHeapIfReadyPerOffsetReloadGuard() throws IOException {
        ClassLoader cl = VesselMmdl2ExporterTest.class.getClassLoader();
        NativeBackend backend = NativeBackend.create();
        OffHeapRegion region = backend.allocAligned(64L * 1024L, HostAbi.ALIGNMENT);
        region.fillZero(0L, 64L * 1024L);
        long offA = 0L;
        long offB = 16L * 1024L;

        SynSprite staticSpr = new SynSprite(false);
        SynState sCube = new SynState("stone", true, SynOffsetType.NONE, SynFluid.EMPTY, SynRenderType.SOLID);
        SynSimpleModel mCube = new SynSimpleModel();
        for (int f = 0; f < 6; f++) {
            mCube.put(SynDir.synFromId(f), Collections.singletonList(
                new SynQuad(packCubeFaceInts(f, 0f, 0f, 0.25f, 0.25f), -1, true, staticSpr)));
        }
        SynState sFlower = new SynState("poppy", false, SynOffsetType.XZ, SynFluid.EMPTY, SynRenderType.CUTOUT);
        SynSimpleModel mFlower = new SynSimpleModel().put(null, Collections.singletonList(
            new SynQuad(packCubeFaceInts(2, 0f, 0f, 0.5f, 0.5f), -1, false, staticSpr)));
        SynShaper shaper = new SynShaper();
        shaper.put(sCube, mCube);
        shaper.put(sFlower, mFlower);
        SynModelManager21 mm = new SynModelManager21(shaper);

        SynIdMapper prevReg = SynBlockReg.BLOCK_STATE_REGISTRY;
        try {
            SymbolTable sym = buildModern1211ReadySym(true, true);
            HostDiagRing diag = new HostDiagRing(64, 0L);

            // Export gen 10 at offset A (3 states).
            SynBlockReg.BLOCK_STATE_REGISTRY = new SynIdMapper(Arrays.<Object>asList(null, sCube, sFlower));
            checkEq(3, VesselMmdl2Exporter.exportIntoOffHeapIfReady(
                HostAbi.MC_1_21_1, sym, cl, mm, region, offA, 10L, true, null, diag),
                "gen 10 at offset A exports 3 states");
            byte[] bytesA10 = readImageBytes(region, offA);

            // Export gen 10 at non-overlapping offset B (4 states).
            SynBlockReg.BLOCK_STATE_REGISTRY = new SynIdMapper(Arrays.<Object>asList(null, sCube, sFlower, sCube));
            checkEq(4, VesselMmdl2Exporter.exportIntoOffHeapIfReady(
                HostAbi.MC_1_21_1, sym, cl, mm, region, offB, 10L, true, null, diag),
                "gen 10 at offset B exports 4 states");
            byte[] bytesB10 = readImageBytes(region, offB);

            // Stale gen 9 and duplicate gen 10 at offset A must skip and preserve A and B.
            int callsBeforeStale = mm.shaperCalls;
            checkEq(0, VesselMmdl2Exporter.exportIntoOffHeapIfReady(
                HostAbi.MC_1_21_1, sym, cl, mm, region, offA, 9L, true, null, diag),
                "stale gen 9 at offset A rejected after exporting offset B");
            checkEq(0, VesselMmdl2Exporter.exportIntoOffHeapIfReady(
                HostAbi.MC_1_21_1, sym, cl, mm, region, offA, 10L, true, null, diag),
                "duplicate gen 10 at offset A rejected after exporting offset B");
            checkEq(0, VesselMmdl2Exporter.exportIntoOffHeapIfReady(
                HostAbi.MC_1_21_1, sym, cl, mm, region, offB, 9L, true, null, diag),
                "stale gen 9 at offset B rejected");
            checkEq(callsBeforeStale, mm.shaperCalls, "per-offset dedup skipped ModelManager");
            check(Arrays.equals(bytesA10, readImageBytes(region, offA)),
                "offset A image preserved verbatim across stale export");
            check(Arrays.equals(bytesB10, readImageBytes(region, offB)),
                "offset B image preserved verbatim");

            // Advancing offset A to gen 11 updates A while leaving B guarded at gen 10.
            checkEq(4, VesselMmdl2Exporter.exportIntoOffHeapIfReady(
                HostAbi.MC_1_21_1, sym, cl, mm, region, offA, 11L, true, null, diag),
                "gen 11 at offset A exports updated 4-state image");
            checkEq(4L, VesselMmdl2Exporter.decodeHeader(region, offA).stateCount(), "offset A updated to 4 states");
            check(Arrays.equals(bytesB10, readImageBytes(region, offB)), "offset B untouched by offset A gen 11");
            checkEq(0, VesselMmdl2Exporter.exportIntoOffHeapIfReady(
                HostAbi.MC_1_21_1, sym, cl, mm, region, offB, 10L, true, null, diag),
                "offset B still guarded at gen 10");

            // clearReloadGuard clears both offsets so earlier generations succeed again.
            VesselMmdl2Exporter.clearReloadGuard(region);
            checkEq(4, VesselMmdl2Exporter.exportIntoOffHeapIfReady(
                HostAbi.MC_1_21_1, sym, cl, mm, region, offA, 1L, true, null, diag),
                "offset A accepts gen 1 after clearReloadGuard");
            checkEq(4, VesselMmdl2Exporter.exportIntoOffHeapIfReady(
                HostAbi.MC_1_21_1, sym, cl, mm, region, offB, 1L, true, null, diag),
                "offset B accepts gen 1 after clearReloadGuard");
        } finally {
            SynBlockReg.BLOCK_STATE_REGISTRY = prevReg;
            VesselMmdl2Exporter.clearReloadGuard(region);
        }
    }

    private static void testExportIntoOffHeapIfReadySerializedAcrossClearReloadGuard() throws Exception {
        final long timeoutMs = 5_000L;
        final ClassLoader cl = VesselMmdl2ExporterTest.class.getClassLoader();
        NativeBackend backend = NativeBackend.create();
        final HookedOffHeapRegion region = new HookedOffHeapRegion(backend.allocAligned(64L * 1024L, HostAbi.ALIGNMENT));

        SynSprite staticSpr = new SynSprite(false);
        final SynState sCube = new SynState("stone", true, SynOffsetType.NONE, SynFluid.EMPTY, SynRenderType.SOLID);
        SynSimpleModel mCube = new SynSimpleModel();
        for (int f = 0; f < 6; f++) {
            mCube.put(SynDir.synFromId(f), Collections.singletonList(
                new SynQuad(packCubeFaceInts(f, 0f, 0f, 0.25f, 0.25f), -1, true, staticSpr)));
        }
        final SynState sFlower = new SynState("poppy", false, SynOffsetType.XZ, SynFluid.EMPTY, SynRenderType.CUTOUT);
        SynSimpleModel mFlower = new SynSimpleModel().put(null, Collections.singletonList(
            new SynQuad(packCubeFaceInts(2, 0f, 0f, 0.5f, 0.5f), -1, false, staticSpr)));
        SynShaper shaper = new SynShaper();
        shaper.put(sCube, mCube);
        shaper.put(sFlower, mFlower);
        final SynModelManager21 mm = new SynModelManager21(shaper);
        final SymbolTable sym = buildModern1211ReadySym(true, true);

        SynIdMapper prevReg = SynBlockReg.BLOCK_STATE_REGISTRY;
        try {
            SynBlockReg.BLOCK_STATE_REGISTRY = new SynIdMapper(Arrays.<Object>asList(null, sCube, sFlower));

            final CountDownLatch gen1Paused = new CountDownLatch(1);
            final CountDownLatch releaseGen1 = new CountDownLatch(1);
            final AtomicReference<Thread> gen1ThreadRef = new AtomicReference<Thread>();
            final AtomicReference<Throwable> err = new AtomicReference<Throwable>();
            final AtomicInteger gen1Out = new AtomicInteger(-1);
            final AtomicInteger gen2Out = new AtomicInteger(-1);

            region.beforePutBytes = new Runnable() {
                @Override
                public void run() {
                    if (Thread.currentThread() == gen1ThreadRef.get()) {
                        gen1Paused.countDown();
                        try {
                            if (!releaseGen1.await(timeoutMs, TimeUnit.MILLISECONDS)) {
                                err.compareAndSet(null, new AssertionError("gen1 release timed out"));
                            }
                        } catch (InterruptedException e) {
                            Thread.currentThread().interrupt();
                            err.compareAndSet(null, e);
                        }
                    }
                }
            };

            Thread tGen1 = new Thread(new Runnable() {
                @Override
                public void run() {
                    try {
                        gen1Out.set(VesselMmdl2Exporter.exportIntoOffHeapIfReady(
                            HostAbi.MC_1_21_1, sym, cl, mm, region, 1L, null));
                    } catch (Throwable t) {
                        err.compareAndSet(null, t);
                    }
                }
            }, "mmdl2-test-gen1");
            gen1ThreadRef.set(tGen1);

            final CountDownLatch clearEntered = new CountDownLatch(1);
            Thread tClear = new Thread(new Runnable() {
                @Override
                public void run() {
                    try {
                        clearEntered.countDown();
                        VesselMmdl2Exporter.clearReloadGuard(region);
                    } catch (Throwable t) {
                        err.compareAndSet(null, t);
                    }
                }
            }, "mmdl2-test-clear");

            final CountDownLatch gen2Entered = new CountDownLatch(1);
            Thread tGen2 = new Thread(new Runnable() {
                @Override
                public void run() {
                    try {
                        gen2Entered.countDown();
                        gen2Out.set(VesselMmdl2Exporter.exportIntoOffHeapIfReady(
                            HostAbi.MC_1_21_1, sym, cl, mm, region, 2L, null));
                    } catch (Throwable t) {
                        err.compareAndSet(null, t);
                    }
                }
            }, "mmdl2-test-gen2");

            tGen1.start();
            check(gen1Paused.await(timeoutMs, TimeUnit.MILLISECONDS), "gen 1 paused before off-heap copy");

            tClear.start();
            check(clearEntered.await(timeoutMs, TimeUnit.MILLISECONDS), "clear thread started");
            check(waitForThreadState(tClear, Thread.State.BLOCKED, timeoutMs),
                "clearReloadGuard blocks on active slot monitor while gen 1 holds it");

            // Swap registry to 4 states for gen 2 (gen 1 already encoded its 3-state image).
            SynBlockReg.BLOCK_STATE_REGISTRY = new SynIdMapper(Arrays.<Object>asList(null, sCube, sFlower, sCube));
            tGen2.start();
            check(gen2Entered.await(timeoutMs, TimeUnit.MILLISECONDS), "gen 2 thread started");
            check(waitForThreadState(tGen2, Thread.State.BLOCKED, timeoutMs),
                "gen 2 blocks on the same slot monitor instead of creating a duplicate slot");
            checkEq(-1, gen2Out.get(), "gen 2 has not written while gen 1 is paused");

            releaseGen1.countDown();
            tGen1.join(timeoutMs);
            tClear.join(timeoutMs);
            tGen2.join(timeoutMs);
            region.beforePutBytes = null;

            check(!tGen1.isAlive() && !tClear.isAlive() && !tGen2.isAlive(), "all worker threads exited cleanly");
            check(err.get() == null, "no unexpected thread error: " + err.get());
            checkEq(1, region.maxConcurrentWrites.get(), "writes never overlap across clearReloadGuard");
            checkEq(3, gen1Out.get(), "gen 1 completed with 3 states");
            checkEq(4, gen2Out.get(), "gen 2 completed with 4 states after gen 1");
            Header hFinal = VesselMmdl2Exporter.decodeHeader(region, 0L);
            VesselMmdl2Exporter.verify(region, 0L, hFinal.totalBytes());
            checkEq(4L, hFinal.stateCount(), "gen 2 image retained (gen 1 did not overwrite gen 2)");

            // Guard remains live and consistent: retry is either deduped (clear ran before gen 2)
            // or re-exported (clear ran after gen 2), and a subsequent gen 2 is always deduped.
            int retry = VesselMmdl2Exporter.exportIntoOffHeapIfReady(
                HostAbi.MC_1_21_1, sym, cl, mm, region, 2L, null);
            check(retry == 0 || retry == 4, "gen 2 retry is either 0 or 4 depending on clear order, got " + retry);
            checkEq(0, VesselMmdl2Exporter.exportIntoOffHeapIfReady(
                HostAbi.MC_1_21_1, sym, cl, mm, region, 2L, null),
                "gen 2 deduped after retry");
            checkEq(4L, VesselMmdl2Exporter.decodeHeader(region, 0L).stateCount(),
                "final image remains gen 2 (4 states)");
        } finally {
            region.beforePutBytes = null;
            SynBlockReg.BLOCK_STATE_REGISTRY = prevReg;
            VesselMmdl2Exporter.clearReloadGuard(region);
        }
    }

    private static boolean hasDiagCode(HostDiagRing diag, String code) {
        for (HostDiagRing.Entry e : diag.snapshot()) {
            if (code.equals(e.code())) {
                return true;
            }
        }
        return false;
    }

    private static void testExportIntoOffHeapIfReadyAbortsOnFailedRegistryRead() throws IOException {
        ClassLoader cl = VesselMmdl2ExporterTest.class.getClassLoader();
        NativeBackend backend = NativeBackend.create();
        OffHeapRegion reg21 = backend.allocAligned(64L * 1024L, HostAbi.ALIGNMENT);
        OffHeapRegion reg26 = backend.allocAligned(64L * 1024L, HostAbi.ALIGNMENT);
        OffHeapRegion reg17 = backend.allocAligned(64L * 1024L, HostAbi.ALIGNMENT);

        SynSprite staticSpr = new SynSprite(false);
        SynState sCube = new SynState("stone", true, SynOffsetType.NONE, SynFluid.EMPTY, SynRenderType.SOLID);
        SynSimpleModel mCube = new SynSimpleModel();
        for (int f = 0; f < 6; f++) {
            mCube.put(SynDir.synFromId(f), Collections.singletonList(
                new SynQuad(packCubeFaceInts(f, 0f, 0f, 0.25f, 0.25f), -1, true, staticSpr)));
        }
        SynState sFlower = new SynState("poppy", false, SynOffsetType.XZ, SynFluid.EMPTY, SynRenderType.CUTOUT);
        SynSimpleModel mFlower = new SynSimpleModel().put(null, Collections.singletonList(
            new SynQuad(packCubeFaceInts(2, 0f, 0f, 0.5f, 0.5f), -1, false, staticSpr)));
        SynShaper shaper = new SynShaper();
        shaper.put(sCube, mCube);
        shaper.put(sFlower, mFlower);
        SynModelManager21 mm21 = new SynModelManager21(shaper);

        SynIdMapper prevReg = SynBlockReg.BLOCK_STATE_REGISTRY;
        SynReg17 prevReg17 = SynBlockHolder17.blockRegistry;
        SynBlock17[] prevById17 = SynBlockHolder17.byIdTable;
        int prevFail17At = SynBlockHolder17.failByIdAt;
        RuntimeException prevFail17Err = SynBlockHolder17.failByIdError;
        try {
            // --- 1.21.1 ---
            SymbolTable sym21 = buildModern1211ReadySym(true, true);
            SynBlockReg.BLOCK_STATE_REGISTRY = new SynIdMapper(Arrays.<Object>asList(null, sCube, sFlower));
            checkEq(3, VesselMmdl2Exporter.exportIntoOffHeapIfReady(
                HostAbi.MC_1_21_1, sym21, cl, mm21, reg21, 1L, null),
                "1.21.1 initial valid export (with legitimate null slot 0)");
            byte[] prior21 = readImageBytes(reg21, 0L);

            SynIdMapper failing21 = new SynIdMapper(Arrays.<Object>asList(null, sCube, sFlower));
            failing21.failAtId = 2;
            failing21.failThrowable = new IllegalStateException("registry mid-reload");
            SynBlockReg.BLOCK_STATE_REGISTRY = failing21;
            HostDiagRing diag21 = new HostDiagRing(64, 0L);
            checkEq(0, VesselMmdl2Exporter.exportIntoOffHeapIfReady(
                HostAbi.MC_1_21_1, sym21, cl, mm21, reg21, 2L, diag21),
                "1.21.1 IllegalStateException in IdMapper.byId aborts export");
            check(hasDiagCode(diag21, "MMDL2_EXPORT_FAIL"), "1.21.1 failed read logged MMDL2_EXPORT_FAIL");
            check(Arrays.equals(prior21, readImageBytes(reg21, 0L)),
                "1.21.1 prior valid image preserved after IllegalStateException");

            // LinkageError in byId also aborts without advancing reloadGen.
            SynIdMapper linkFail21 = new SynIdMapper(Arrays.<Object>asList(null, sCube, sFlower));
            linkFail21.failAtId = 1;
            linkFail21.failThrowable = new IncompatibleClassChangeError("synthetic linkage error");
            SynBlockReg.BLOCK_STATE_REGISTRY = linkFail21;
            checkEq(0, VesselMmdl2Exporter.exportIntoOffHeapIfReady(
                HostAbi.MC_1_21_1, sym21, cl, mm21, reg21, 2L, null),
                "1.21.1 LinkageError in IdMapper.byId aborts export");
            check(Arrays.equals(prior21, readImageBytes(reg21, 0L)),
                "1.21.1 prior valid image preserved after LinkageError");

            // Restore registry and retry the same generation (2L).
            SynBlockReg.BLOCK_STATE_REGISTRY = new SynIdMapper(Arrays.<Object>asList(null, sCube, sFlower, sCube));
            checkEq(4, VesselMmdl2Exporter.exportIntoOffHeapIfReady(
                HostAbi.MC_1_21_1, sym21, cl, mm21, reg21, 2L, null),
                "1.21.1 retry at same reloadGen=2 succeeds after recovery");
            Header h21 = VesselMmdl2Exporter.decodeHeader(reg21, 0L);
            VesselMmdl2Exporter.verify(reg21, 0L, h21.totalBytes());
            Mmdl2Image img21 = VesselMmdl2Exporter.decode(readImageBytes(reg21, 0L));
            checkEq(4L, h21.stateCount(), "1.21.1 recovered image has 4 states");
            checkEq(0, img21.state(0).variantCount(), "1.21.1 legitimate null slot 0 stays empty");
            checkEq(VesselMmdl2Exporter.STATE_FLAG_OPAQUE_FULL, img21.state(1).flags(),
                "1.21.1 recovered state 1 retains opaque geometry");

            // --- 26.1.2 ---
            MvmapGen g26 = newModern2612SymbolGen(true);
            g26.cls("net/minecraft/client/resources/model/ModelManager", internal(SynModelManager26.class));
            g26.m("net/minecraft/client/resources/model/ModelManager", "getBlockStateModelSet",
                "()Lnet/minecraft/client/renderer/block/BlockStateModelSet;",
                "getBlockStateModelSet", "()" + desc(SynModelSet26.class), false);
            g26.cls("net/minecraft/world/level/block/Block", internal(SynBlockReg.class));
            g26.f("net/minecraft/world/level/block/Block", "BLOCK_STATE_REGISTRY",
                "BLOCK_STATE_REGISTRY", desc(SynIdMapper.class), true);
            g26.cls("net/minecraft/core/IdMapper", internal(SynIdMapper.class));
            g26.m("net/minecraft/core/IdMapper", "size", "()I", "synSize", "()I", false);
            g26.m("net/minecraft/core/IdMapper", "byId", "(I)Ljava/lang/Object;",
                "synById", "(I)Ljava/lang/Object;", false);
            SymbolTable sym26 = g26.build();

            SynModelSet26 set26 = new SynModelSet26();
            SynState st26 = new SynState("oak_26", true, SynOffsetType.NONE, SynFluid.EMPTY, SynRenderType.SOLID);
            SynMatInfo26 mat26 = new SynMatInfo26(null, SynLayer26.SOLID, -1, true, 0);
            SynPart26 part26 = new SynPart26();
            for (int f = 0; f < 6; f++) {
                part26.put(SynDir.synFromId(f), Collections.singletonList(
                    makeRecordCubeFace(f, 0f, 0f, 0.5f, 0.5f, mat26)));
            }
            set26.put(st26, new SynSingle26(part26));
            SynModelManager26 mm26 = new SynModelManager26(set26);

            SynBlockReg.BLOCK_STATE_REGISTRY = new SynIdMapper(Arrays.<Object>asList(null, st26));
            checkEq(2, VesselMmdl2Exporter.exportIntoOffHeapIfReady(
                HostAbi.MC_26_1_2, sym26, cl, mm26, reg26, 1L, null),
                "26.1.2 initial valid export");
            byte[] prior26 = readImageBytes(reg26, 0L);

            SynIdMapper failing26 = new SynIdMapper(Arrays.<Object>asList(null, st26, st26));
            failing26.failAtId = 1;
            failing26.failThrowable = new IllegalStateException("26.1.2 byId failed");
            SynBlockReg.BLOCK_STATE_REGISTRY = failing26;
            checkEq(0, VesselMmdl2Exporter.exportIntoOffHeapIfReady(
                HostAbi.MC_26_1_2, sym26, cl, mm26, reg26, 2L, null),
                "26.1.2 IllegalStateException in IdMapper.byId aborts export");
            check(Arrays.equals(prior26, readImageBytes(reg26, 0L)),
                "26.1.2 prior valid image preserved");

            SynBlockReg.BLOCK_STATE_REGISTRY = new SynIdMapper(Arrays.<Object>asList(null, st26, st26));
            checkEq(3, VesselMmdl2Exporter.exportIntoOffHeapIfReady(
                HostAbi.MC_26_1_2, sym26, cl, mm26, reg26, 2L, null),
                "26.1.2 retry at same reloadGen=2 succeeds after recovery");
            Header h26 = VesselMmdl2Exporter.decodeHeader(reg26, 0L);
            VesselMmdl2Exporter.verify(reg26, 0L, h26.totalBytes());
            checkEq(3L, h26.stateCount(), "26.1.2 recovered image has 3 states");

            // --- 1.7.10 Block.getBlockById failure ---
            SynIcon17[] woolIcons = new SynIcon17[6];
            for (int s = 0; s < 6; s++) {
                woolIcons[s] = new SynIconImpl17(0f, 0.25f, 0f, 0.25f);
            }
            SynBlock17 air17 = new SynBlock17(false, false, 0, -1, null);
            SynBlock17 wool17 = new SynBlock17(true, true, 0, 0, new SynIcon17[][] {woolIcons});
            SynBlockHolder17.blockRegistry = null;
            SynBlockHolder17.byIdTable = new SynBlock17[] {air17, wool17};
            SynBlockHolder17.failByIdAt = -1;
            SynBlockHolder17.failByIdError = null;

            MvmapGen g17 = new MvmapGen(SymbolTable.MC_1_7_10);
            g17.cls("net/minecraft/block/Block", internal(SynBlockHolder17.class));
            g17.cls("net/minecraft/util/IIcon", internal(SynIcon17.class));
            g17.m("net/minecraft/block/Block", "getIcon", "(II)Lnet/minecraft/util/IIcon;",
                "synIcon", "(II)" + desc(SynIcon17.class), false);
            g17.m("net/minecraft/block/Block", "isOpaqueCube", "()Z", "synOpaque", "()Z", false);
            g17.m("net/minecraft/block/Block", "renderAsNormalBlock", "()Z", "synNormal", "()Z", false);
            g17.m("net/minecraft/block/Block", "getRenderBlockPass", "()I", "synPass", "()I", false);
            g17.m("net/minecraft/block/Block", "getRenderType", "()I", "synType", "()I", false);
            g17.m("net/minecraft/block/Block", "getBlockById", "(I)Lnet/minecraft/block/Block;",
                "synGetBlockById", "(I)" + desc(SynBlockHolder17.class), true);
            g17.m("net/minecraft/util/IIcon", "getMinU", "()F", "synU0", "()F", false);
            g17.m("net/minecraft/util/IIcon", "getMaxU", "()F", "synU1", "()F", false);
            g17.m("net/minecraft/util/IIcon", "getMinV", "()F", "synV0", "()F", false);
            g17.m("net/minecraft/util/IIcon", "getMaxV", "()F", "synV1", "()F", false);
            SymbolTable sym17 = g17.build();

            checkEq(32, VesselMmdl2Exporter.exportIntoOffHeapIfReady(
                HostAbi.MC_1_7_10, sym17, cl, null, reg17, 1L, null),
                "1.7.10 initial valid export");
            byte[] prior17 = readImageBytes(reg17, 0L);

            SynBlockHolder17.failByIdAt = 1;
            SynBlockHolder17.failByIdError = new IllegalStateException("1.7.10 getBlockById failed");
            checkEq(0, VesselMmdl2Exporter.exportIntoOffHeapIfReady(
                HostAbi.MC_1_7_10, sym17, cl, null, reg17, 2L, null),
                "1.7.10 IllegalStateException in Block.getBlockById aborts export");
            check(Arrays.equals(prior17, readImageBytes(reg17, 0L)),
                "1.7.10 prior valid image preserved");

            SynBlockHolder17.failByIdAt = -1;
            SynBlockHolder17.failByIdError = null;
            SynBlockHolder17.byIdTable = new SynBlock17[] {air17, wool17, wool17};
            checkEq(48, VesselMmdl2Exporter.exportIntoOffHeapIfReady(
                HostAbi.MC_1_7_10, sym17, cl, null, reg17, 2L, null),
                "1.7.10 retry at same reloadGen=2 succeeds after recovery");
        } finally {
            SynBlockReg.BLOCK_STATE_REGISTRY = prevReg;
            SynBlockHolder17.blockRegistry = prevReg17;
            SynBlockHolder17.byIdTable = prevById17;
            SynBlockHolder17.failByIdAt = prevFail17At;
            SynBlockHolder17.failByIdError = prevFail17Err;
            VesselMmdl2Exporter.clearReloadGuard(reg21);
            VesselMmdl2Exporter.clearReloadGuard(reg26);
            VesselMmdl2Exporter.clearReloadGuard(reg17);
        }
    }
    /** Synthetic 1.21.1 Block for empty-biome tint and fancy-leaves regression tests. */
    public static class V285SynBlock {
        public static SynIdMapper BLOCK_STATE_REGISTRY;
        public final String path;
        public V285SynState defaultState;

        public V285SynBlock(String path) {
            this.path = path;
        }

        public V285SynState synDefaultState() {
            return defaultState;
        }
    }

    /** Synthetic 1.21.1 LeavesBlock subclass. */
    public static class V285SynLeavesBlock extends V285SynBlock {
        public V285SynLeavesBlock(String path) {
            super(path);
        }
    }

    /** Synthetic 1.21.1 CherryLeavesBlock subclass verifying superclass walk. */
    public static final class V285SynCherryLeavesBlock extends V285SynLeavesBlock {
        public V285SynCherryLeavesBlock(String path) {
            super(path);
        }
    }

    /** Synthetic 1.21.1 BlockState carrying its owning Block. */
    public static final class V285SynState {
        public final V285SynBlock block;
        public final boolean occlude;
        public final SynOffsetType offset;
        public final SynFluid fluid;
        public final SynRenderType baseRenderType;

        public V285SynState(
            V285SynBlock block,
            boolean occlude,
            SynOffsetType offset,
            SynFluid fluid,
            SynRenderType baseRenderType
        ) {
            this.block = block;
            this.occlude = occlude;
            this.offset = offset;
            this.fluid = fluid;
            this.baseRenderType = baseRenderType;
            block.defaultState = this;
        }

        public float shadeBrightness = 1.0f;
        public Object lastShadeGetter;
        public Object lastShadePos;

        public V285SynBlock synGetBlock() { return block; }
        public boolean synOcclude() { return occlude; }
        public SynOffsetType synOffset() { return offset; }
        public SynFluid synFluid() { return fluid; }
        public float synShadeBrightness(Object bg, Object pos) {
            this.lastShadeGetter = bg;
            this.lastShadePos = pos;
            return shadeBrightness;
        }
    }

    /** Synthetic EmptyBlockGetter for testing getShadeBrightness binding. */
    public static final class SynEmptyBlockGetter {
        public static final SynEmptyBlockGetter INSTANCE = new SynEmptyBlockGetter();
    }

    /** Synthetic BlockPos for testing getShadeBrightness binding. */
    public static final class SynBlockPos {
        public static final SynBlockPos ZERO = new SynBlockPos();
    }

    /** Synthetic 1.21.1 ResourceLocation. */
    public static final class V285SynRl {
        public final String path;

        public V285SynRl(String path) {
            this.path = path;
        }

        public static V285SynRl synTryParse(String raw) {
            if (raw == null) {
                return null;
            }
            int colon = raw.indexOf(':');
            return new V285SynRl(colon >= 0 ? raw.substring(colon + 1) : raw);
        }

        public String synGetPath() {
            return path;
        }

        @Override
        public boolean equals(Object o) {
            return (o instanceof V285SynRl) && path.equals(((V285SynRl) o).path);
        }

        @Override
        public int hashCode() {
            return path.hashCode();
        }
    }

    /** Synthetic 1.21.1 Registry<Block>. */
    public static final class V285SynRegistry {
        private final Map<V285SynRl, V285SynBlock> byKey = new HashMap<V285SynRl, V285SynBlock>();
        private final Map<Object, V285SynRl> byVal = new HashMap<Object, V285SynRl>();

        public void register(V285SynBlock block) {
            V285SynRl rl = new V285SynRl(block.path);
            byKey.put(rl, block);
            byVal.put(block, rl);
        }

        public boolean synContainsKey(V285SynRl rl) { return byKey.containsKey(rl); }
        public Object synGet(V285SynRl rl) { return byKey.get(rl); }
        public V285SynRl synGetKey(Object val) { return byVal.get(val); }
    }

    /** Synthetic 1.21.1 BuiltInRegistries. */
    public static final class V285SynBuiltIn {
        public static V285SynRegistry BLOCK;
    }

    /** Synthetic 1.21.1 ItemBlockRenderTypes toggling leaves on renderCutout. */
    public static final class V285SynRenderTypes {
        public static boolean renderCutout;

        public static SynRenderType synChunkRt(V285SynState st) {
            if (st.block instanceof V285SynLeavesBlock) {
                return renderCutout ? SynRenderType.CUTOUT_MIPPED : SynRenderType.SOLID;
            }
            return st.baseRenderType;
        }
    }

    /** Synthetic ItemBlockRenderTypes with only a unique non-final static boolean field. */
    public static final class V285SynRenderTypesFieldOnly {
        public static boolean renderCutout;
    }

    /** Synthetic 1.21.1 BlockColors returning fixed default RGB tints. */
    public static final class V285SynBlockColors {
        private final Map<V285SynState, Integer> colors = new HashMap<V285SynState, Integer>();

        public void put(V285SynState st, int rgb) {
            colors.put(st, Integer.valueOf(rgb));
        }

        public int synGetColor(V285SynState st, Object getter, Object pos, int tintIndex) {
            Integer v = colors.get(st);
            return v != null ? v.intValue() : -1;
        }
    }

    /** Synthetic 1.21.1 BakedModel for V285SynState. */
    public static final class V285SynModel {
        private final Map<SynDir, List<SynQuad>> faces = new HashMap<SynDir, List<SynQuad>>();

        public V285SynModel put(SynDir d, List<SynQuad> q) {
            faces.put(d, q);
            return this;
        }

        public List<SynQuad> synGetQuads(V285SynState state, SynDir dir, SynRandom rng) {
            List<SynQuad> list = faces.get(dir);
            return list == null ? Collections.<SynQuad>emptyList() : list;
        }
    }

    /** Synthetic 1.21.1 BlockModelShaper for V285SynState. */
    public static final class V285SynShaper {
        private final Map<V285SynState, V285SynModel> map = new HashMap<V285SynState, V285SynModel>();
        public void put(V285SynState s, V285SynModel m) { map.put(s, m); }
        public V285SynModel synGet(V285SynState s) { return map.get(s); }
    }

    /** Synthetic 1.21.1 ModelManager counting getBlockModelShaper calls. */
    public static final class V285SynModelManager {
        private final V285SynShaper shaper;
        public int shaperCalls;

        public V285SynModelManager(V285SynShaper shaper) {
            this.shaper = shaper;
        }

        public V285SynShaper synGetShaper() {
            shaperCalls++;
            return shaper;
        }
    }

    /** Synthetic 1.21.1 GraphicsStatus enum (FAST / FANCY / FABULOUS). */
    public enum V285SynGraphicsStatus {
        FAST, FANCY, FABULOUS
    }

    /** Synthetic 1.21.1 OptionInstance. */
    public static final class V285SynOptionInstance {
        public Object value;
        public V285SynOptionInstance(Object value) { this.value = value; }
        public Object synGet() { return value; }
    }

    /** Synthetic 1.21.1 Options holding a private graphicsMode OptionInstance. */
    public static final class V285SynOptions {
        @SuppressWarnings("unused")
        private final V285SynOptionInstance unrelated = new V285SynOptionInstance(Boolean.TRUE);
        private final V285SynOptionInstance graphicsMode;

        public V285SynOptions(V285SynGraphicsStatus initial) {
            this.graphicsMode = new V285SynOptionInstance(initial);
        }

        public void setGraphicsMode(V285SynGraphicsStatus next) {
            this.graphicsMode.value = next;
        }
    }

    /** Synthetic 1.21.1 Minecraft client instance. */
    public static final class V285SynMinecraft {
        public final V285SynOptions options;
        public final V285SynModelManager modelManager;
        public final V285SynBlockColors blockColors;
        public Object level;

        public V285SynMinecraft(
            V285SynOptions options,
            V285SynModelManager modelManager,
            V285SynBlockColors blockColors
        ) {
            this.options = options;
            this.modelManager = modelManager;
            this.blockColors = blockColors;
        }

        public V285SynModelManager synGetModelManager() { return modelManager; }
        public V285SynBlockColors synGetBlockColors() { return blockColors; }
    }

    /** Shared 1.21.1 fixture reused by HostCoreRuntimeTest. */
    static final class V285SynFixture {
        static final int IDX_GRASS = 0;
        static final int IDX_OAK_LEAVES = 1;
        static final int IDX_BIRCH_LEAVES = 2;
        static final int IDX_CHERRY_LEAVES = 3;
        static final int IDX_WATER = 4;
        static final int IDX_CAULDRON = 5;
        static final int IDX_STONE = 6;
        static final int RGB_GRASS = 0x7CBD6B;
        static final int RGB_OAK = 0x48B528;
        static final int RGB_BIRCH = 0x80A755;
        static final int RGB_WATER = 0x3F76E4;

        final byte[] mvmapBytes;
        final SymbolTable sym;
        final SymbolTable symWithShade;
        final V285SynModelManager modelManager;
        final V285SynState stateGrass;
        final V285SynState stateOak;
        final V285SynState stateCauldron;
        final V285SynState stateWater;
        final V285SynState stateStone;
        final V285SynBlockColors blockColors;
        final SynIdMapper idMapper;
        final V285SynRegistry registry;

        V285SynFixture() throws IOException {
            V285SynBlock bGrass = new V285SynBlock("grass_block");
            V285SynLeavesBlock bOak = new V285SynLeavesBlock("oak_leaves");
            V285SynLeavesBlock bBirch = new V285SynLeavesBlock("birch_leaves");
            V285SynCherryLeavesBlock bCherry = new V285SynCherryLeavesBlock("cherry_leaves");
            V285SynBlock bWater = new V285SynBlock("water");
            V285SynBlock bCauldron = new V285SynBlock("water_cauldron");
            V285SynBlock bStone = new V285SynBlock("stone");

            V285SynState sGrass = new V285SynState(bGrass, true, SynOffsetType.NONE, SynFluid.EMPTY, SynRenderType.CUTOUT_MIPPED);
            V285SynState sOak = new V285SynState(bOak, true, SynOffsetType.NONE, SynFluid.EMPTY, SynRenderType.SOLID);
            V285SynState sBirch = new V285SynState(bBirch, true, SynOffsetType.NONE, SynFluid.EMPTY, SynRenderType.SOLID);
            V285SynState sCherry = new V285SynState(bCherry, true, SynOffsetType.NONE, SynFluid.EMPTY, SynRenderType.SOLID);
            V285SynState sWater = new V285SynState(bWater, false, SynOffsetType.NONE, SynFluid.WATER, SynRenderType.TRANSLUCENT);
            V285SynState sCauldron = new V285SynState(bCauldron, false, SynOffsetType.NONE, SynFluid.EMPTY, SynRenderType.SOLID);
            V285SynState sStone = new V285SynState(bStone, true, SynOffsetType.NONE, SynFluid.EMPTY, SynRenderType.SOLID);
            sGrass.shadeBrightness = 0.2f;
            sOak.shadeBrightness = 0.2f;
            sCauldron.shadeBrightness = 1.0f;
            sWater.shadeBrightness = 0.2f;
            sStone.shadeBrightness = 0.2f;
            this.stateGrass = sGrass;
            this.stateOak = sOak;
            this.stateCauldron = sCauldron;
            this.stateWater = sWater;
            this.stateStone = sStone;

            this.registry = new V285SynRegistry();
            registry.register(bGrass);
            registry.register(bOak);
            registry.register(bBirch);
            registry.register(bCherry);
            registry.register(bWater);
            registry.register(bCauldron);
            registry.register(bStone);

            this.idMapper = new SynIdMapper(Arrays.<Object>asList(
                sGrass, sOak, sBirch, sCherry, sWater, sCauldron, sStone
            ));

            SynSprite staticSpr = new SynSprite(false);
            SynSprite animSpr = new SynSprite(true);
            V285SynShaper shaper = new V285SynShaper();
            shaper.put(sGrass, makeCubeModel(0, true, staticSpr, 0.0f));
            shaper.put(sOak, makeCubeModel(0, true, staticSpr, 0.1f));
            shaper.put(sBirch, makeCubeModel(0, true, staticSpr, 0.2f));
            shaper.put(sCherry, makeCubeModel(-1, true, staticSpr, 0.3f));
            shaper.put(sWater, makeCubeModel(0, false, animSpr, 0.4f));
            shaper.put(sCauldron, makeCubeModel(0, true, staticSpr, 0.5f));
            shaper.put(sStone, makeCubeModel(-1, true, staticSpr, 0.6f));
            this.modelManager = new V285SynModelManager(shaper);

            this.blockColors = new V285SynBlockColors();
            blockColors.put(sGrass, RGB_GRASS);
            blockColors.put(sOak, RGB_OAK);
            blockColors.put(sBirch, RGB_BIRCH);
            blockColors.put(sWater, RGB_WATER);

            MvmapGen g = new MvmapGen(SymbolTable.MC_1_21_1);
            String dDir = desc(SynDir.class);
            String dRng = desc(SynRandom.class);
            String dSpr = desc(SynSprite.class);
            String dCon = desc(SynContents.class);
            String dOff = desc(SynOffsetType.class);
            String dFl = desc(SynFluid.class);
            String dSt = desc(V285SynState.class);
            String dBlk = desc(V285SynBlock.class);
            String dRt = desc(SynRenderType.class);
            String dMod = desc(V285SynModel.class);
            String dRl = desc(V285SynRl.class);
            String dReg = desc(V285SynRegistry.class);
            String dBc = desc(V285SynBlockColors.class);
            String dOpt = desc(V285SynOptions.class);
            String dMm = desc(V285SynModelManager.class);

            g.cls("net/minecraft/core/Direction", internal(SynDir.class));
            g.m("net/minecraft/core/Direction", "from3DDataValue", "(I)Lnet/minecraft/core/Direction;",
                "synFromId", "(I)" + dDir, true);
            g.cls("net/minecraft/util/RandomSource", internal(SynRandom.class));
            g.m("net/minecraft/util/RandomSource", "create", "(J)Lnet/minecraft/util/RandomSource;",
                "synCreate", "(J)" + dRng, true);
            g.m("net/minecraft/util/RandomSource", "setSeed", "(J)V", "synSetSeed", "(J)V", false);
            g.cls("net/minecraft/client/renderer/texture/TextureAtlasSprite", internal(SynSprite.class));
            g.m("net/minecraft/client/renderer/texture/TextureAtlasSprite", "isAnimated", "()Z", "synIsAnim", "()Z", false);
            g.m("net/minecraft/client/renderer/texture/TextureAtlasSprite", "contents",
                "()Lnet/minecraft/client/renderer/texture/SpriteContents;", "synContents", "()" + dCon, false);
            g.cls("net/minecraft/client/renderer/texture/SpriteContents", internal(SynContents.class));
            g.f("net/minecraft/client/renderer/texture/SpriteContents", "animatedTexture", "synAnimObj", "Ljava/lang/Object;", false);
            g.cls("net/minecraft/client/renderer/block/model/BakedQuad", internal(SynQuad.class));
            g.m("net/minecraft/client/renderer/block/model/BakedQuad", "getVertices", "()[I", "synVerts", "()[I", false);
            g.m("net/minecraft/client/renderer/block/model/BakedQuad", "getTintIndex", "()I", "synTint", "()I", false);
            g.m("net/minecraft/client/renderer/block/model/BakedQuad", "isShade", "()Z", "synShade", "()Z", false);
            g.m("net/minecraft/client/renderer/block/model/BakedQuad", "getSprite",
                "()Lnet/minecraft/client/renderer/texture/TextureAtlasSprite;", "synSprite", "()" + dSpr, false);
            g.cls("net/minecraft/world/level/block/state/BlockBehaviour$OffsetType", internal(SynOffsetType.class));
            g.f("net/minecraft/world/level/block/state/BlockBehaviour$OffsetType", "XZ", "XZ", dOff, true);
            g.f("net/minecraft/world/level/block/state/BlockBehaviour$OffsetType", "XYZ", "XYZ", dOff, true);
            g.cls("net/minecraft/world/level/material/FluidState", internal(SynFluid.class));
            g.m("net/minecraft/world/level/material/FluidState", "isEmpty", "()Z", "synEmpty", "()Z", false);
            g.cls("net/minecraft/world/level/block/state/BlockBehaviour$BlockStateBase", internal(V285SynState.class));
            g.cls("net/minecraft/world/level/block/state/BlockState", internal(V285SynState.class));
            g.m("net/minecraft/world/level/block/state/BlockBehaviour$BlockStateBase", "getBlock",
                "()Lnet/minecraft/world/level/block/Block;", "synGetBlock", "()" + dBlk, false);
            g.m("net/minecraft/world/level/block/state/BlockBehaviour$BlockStateBase", "canOcclude", "()Z", "synOcclude", "()Z", false);
            g.m("net/minecraft/world/level/block/state/BlockBehaviour$BlockStateBase", "getOffsetType",
                "()Lnet/minecraft/world/level/block/state/BlockBehaviour$OffsetType;", "synOffset", "()" + dOff, false);
            g.m("net/minecraft/world/level/block/state/BlockBehaviour$BlockStateBase", "getFluidState",
                "()Lnet/minecraft/world/level/material/FluidState;", "synFluid", "()" + dFl, false);
            g.cls("net/minecraft/world/level/block/Block", internal(V285SynBlock.class));
            g.f("net/minecraft/world/level/block/Block", "BLOCK_STATE_REGISTRY",
                "BLOCK_STATE_REGISTRY", desc(SynIdMapper.class), true);
            g.m("net/minecraft/world/level/block/Block", "defaultBlockState",
                "()Lnet/minecraft/world/level/block/state/BlockState;", "synDefaultState", "()" + dSt, false);
            g.cls("net/minecraft/core/IdMapper", internal(SynIdMapper.class));
            g.m("net/minecraft/core/IdMapper", "size", "()I", "synSize", "()I", false);
            g.m("net/minecraft/core/IdMapper", "byId", "(I)Ljava/lang/Object;", "synById", "(I)Ljava/lang/Object;", false);
            g.cls("net/minecraft/core/registries/BuiltInRegistries", internal(V285SynBuiltIn.class));
            g.f("net/minecraft/core/registries/BuiltInRegistries", "BLOCK", "BLOCK", dReg, true);
            g.cls("net/minecraft/core/Registry", internal(V285SynRegistry.class));
            g.m("net/minecraft/core/Registry", "containsKey", "(Lnet/minecraft/resources/ResourceLocation;)Z",
                "synContainsKey", "(" + dRl + ")Z", false);
            g.m("net/minecraft/core/Registry", "get", "(Lnet/minecraft/resources/ResourceLocation;)Ljava/lang/Object;",
                "synGet", "(" + dRl + ")Ljava/lang/Object;", false);
            g.m("net/minecraft/core/Registry", "getKey", "(Ljava/lang/Object;)Lnet/minecraft/resources/ResourceLocation;",
                "synGetKey", "(Ljava/lang/Object;)" + dRl, false);
            g.cls("net/minecraft/resources/ResourceLocation", internal(V285SynRl.class));
            g.m("net/minecraft/resources/ResourceLocation", "tryParse",
                "(Ljava/lang/String;)Lnet/minecraft/resources/ResourceLocation;",
                "synTryParse", "(Ljava/lang/String;)" + dRl, true);
            g.m("net/minecraft/resources/ResourceLocation", "getPath", "()Ljava/lang/String;",
                "synGetPath", "()Ljava/lang/String;", false);
            g.cls("net/minecraft/client/color/block/BlockColors", internal(V285SynBlockColors.class));
            g.m("net/minecraft/client/color/block/BlockColors", "getColor",
                "(Lnet/minecraft/world/level/block/state/BlockState;Lnet/minecraft/world/level/BlockAndTintGetter;Lnet/minecraft/core/BlockPos;I)I",
                "synGetColor", "(" + dSt + "Ljava/lang/Object;Ljava/lang/Object;I)I", false);
            g.cls("net/minecraft/client/renderer/RenderType", internal(SynRenderType.class));
            g.cls("net/minecraft/client/renderer/RenderStateShard", internal(SynRenderType.class));
            g.f("net/minecraft/client/renderer/RenderStateShard", "name", "synName", "Ljava/lang/String;", false);
            g.m("net/minecraft/client/renderer/RenderType", "solid", "()Lnet/minecraft/client/renderer/RenderType;",
                "synSolid", "()" + dRt, true);
            g.m("net/minecraft/client/renderer/RenderType", "cutoutMipped", "()Lnet/minecraft/client/renderer/RenderType;",
                "synCutoutMipped", "()" + dRt, true);
            g.m("net/minecraft/client/renderer/RenderType", "cutout", "()Lnet/minecraft/client/renderer/RenderType;",
                "synCutout", "()" + dRt, true);
            g.m("net/minecraft/client/renderer/RenderType", "translucent", "()Lnet/minecraft/client/renderer/RenderType;",
                "synTranslucent", "()" + dRt, true);
            g.cls("net/minecraft/client/renderer/ItemBlockRenderTypes", internal(V285SynRenderTypes.class));
            g.m("net/minecraft/client/renderer/ItemBlockRenderTypes", "getChunkRenderType",
                "(Lnet/minecraft/world/level/block/state/BlockState;)Lnet/minecraft/client/renderer/RenderType;",
                "synChunkRt", "(" + dSt + ")" + dRt, true);
            g.cls("net/minecraft/client/resources/model/ModelManager", internal(V285SynModelManager.class));
            g.m("net/minecraft/client/resources/model/ModelManager", "getBlockModelShaper",
                "()Lnet/minecraft/client/renderer/block/BlockModelShaper;",
                "synGetShaper", "()" + desc(V285SynShaper.class), false);
            g.cls("net/minecraft/client/renderer/block/BlockModelShaper", internal(V285SynShaper.class));
            g.m("net/minecraft/client/renderer/block/BlockModelShaper", "getBlockModel",
                "(Lnet/minecraft/world/level/block/state/BlockState;)Lnet/minecraft/client/resources/model/BakedModel;",
                "synGet", "(" + dSt + ")" + dMod, false);
            g.cls("net/minecraft/client/resources/model/BakedModel", internal(V285SynModel.class));
            g.m("net/minecraft/client/resources/model/BakedModel", "getQuads",
                "(Lnet/minecraft/world/level/block/state/BlockState;Lnet/minecraft/core/Direction;Lnet/minecraft/util/RandomSource;)Ljava/util/List;",
                "synGetQuads", "(" + dSt + dDir + dRng + ")Ljava/util/List;", false);
            g.cls("net/minecraft/world/level/biome/Biome", internal(SynBiome.class));
            g.m("net/minecraft/world/level/biome/Biome", "getGrassColor", "(DD)I", "synGrass", "(DD)I", false);
            g.m("net/minecraft/world/level/biome/Biome", "getFoliageColor", "()I", "synFoliage", "()I", false);
            g.m("net/minecraft/world/level/biome/Biome", "getWaterColor", "()I", "synWater", "()I", false);
            g.cls("net/minecraft/client/OptionInstance", internal(V285SynOptionInstance.class));
            g.m("net/minecraft/client/OptionInstance", "get", "()Ljava/lang/Object;", "synGet", "()Ljava/lang/Object;", false);
            g.cls("net/minecraft/client/Options", internal(V285SynOptions.class));
            g.cls("net/minecraft/client/Minecraft", internal(V285SynMinecraft.class));
            g.f("net/minecraft/client/Minecraft", "options", "options", dOpt, false);
            g.f("net/minecraft/client/Minecraft", "level", "level", "Ljava/lang/Object;", false);
            g.m("net/minecraft/client/Minecraft", "getModelManager",
                "()Lnet/minecraft/client/resources/model/ModelManager;", "synGetModelManager", "()" + dMm, false);
            g.m("net/minecraft/client/Minecraft", "getBlockColors",
                "()Lnet/minecraft/client/color/block/BlockColors;", "synGetBlockColors", "()" + dBc, false);
            this.mvmapBytes = g.buildBytes();
            this.sym = SymbolTable.parse(this.mvmapBytes);
            String dEg = desc(SynEmptyBlockGetter.class);
            String dPos = desc(SynBlockPos.class);
            g.cls("net/minecraft/world/level/EmptyBlockGetter", internal(SynEmptyBlockGetter.class));
            g.f("net/minecraft/world/level/EmptyBlockGetter", "INSTANCE", "INSTANCE", dEg, true);
            g.cls("net/minecraft/core/BlockPos", internal(SynBlockPos.class));
            g.f("net/minecraft/core/BlockPos", "ZERO", "ZERO", dPos, true);
            g.m("net/minecraft/world/level/block/state/BlockBehaviour$BlockStateBase", "getShadeBrightness",
                "(Lnet/minecraft/world/level/BlockGetter;Lnet/minecraft/core/BlockPos;)F",
                "synShadeBrightness", "(Ljava/lang/Object;Ljava/lang/Object;)F", false);
            this.symWithShade = g.build();
        }

        private static V285SynModel makeCubeModel(int tintIdx, boolean shade, SynSprite spr, float uBase) {
            V285SynModel m = new V285SynModel();
            for (int f = 0; f < 6; f++) {
                m.put(SynDir.synFromId(f), Collections.singletonList(
                    new SynQuad(packCubeFaceInts(f, uBase, 0.0f, uBase + 0.05f, 0.05f), tintIdx, shade, spr)));
            }
            return m;
        }
    }

    private static int firstQuadTint(Mmdl2Image img, int stateIdx) {
        StateEntry st = img.state(stateIdx);
        VariantEntry v = img.variant((int) st.firstVariant());
        return img.quad((int) v.firstQuad()).tintChannel();
    }

    private static void testEmptyBiomeSemanticTintsReplaceBiomesAndFancyLeavesProbe() throws IOException {
        ClassLoader cl = VesselMmdl2ExporterTest.class.getClassLoader();
        HostDiagRing diag = new HostDiagRing(64, 0L);
        V285SynFixture fx = new V285SynFixture();
        SynIdMapper prevStates = V285SynBlock.BLOCK_STATE_REGISTRY;
        V285SynRegistry prevReg = V285SynBuiltIn.BLOCK;
        boolean prevCutout = V285SynRenderTypes.renderCutout;
        boolean prevFieldOnly = V285SynRenderTypesFieldOnly.renderCutout;
        try {
            V285SynBlock.BLOCK_STATE_REGISTRY = fx.idMapper;
            V285SynBuiltIn.BLOCK = fx.registry;
            V285SynRenderTypes.renderCutout = false;

            // 1. Empty biomes still emit semantic TINT_GRASS / TINT_FOLIAGE / TINT_WATER and keep constantTintAbgr8.
            ReflectiveModelExportSource srcFast = ReflectiveModelExportSource.createIfReady(
                HostAbi.MC_1_21_1, fx.sym, cl, fx.modelManager, fx.blockColors, Collections.emptyList(), diag);
            check(srcFast != null, "createIfReady succeeds with empty biomes");
            ExportResult resFast = VesselMmdl2Exporter.export(srcFast);
            Mmdl2Image imgFast = VesselMmdl2Exporter.decode(resFast.bytes());
            checkEq(0L, imgFast.header().biomeCount(), "empty biome export has biomeCount 0");
            checkEq(VesselMmdl2Exporter.TINT_GRASS, firstQuadTint(imgFast, V285SynFixture.IDX_GRASS),
                "grass_block emits TINT_GRASS when biomes empty");
            checkEq(VesselMmdl2Exporter.rgbToAbgr8(V285SynFixture.RGB_GRASS),
                imgFast.state(V285SynFixture.IDX_GRASS).constantTintAbgr8(),
                "grass_block preserves constantTintAbgr8");
            checkEq(VesselMmdl2Exporter.TINT_FOLIAGE, firstQuadTint(imgFast, V285SynFixture.IDX_OAK_LEAVES),
                "oak_leaves emits TINT_FOLIAGE when biomes empty");
            checkEq(VesselMmdl2Exporter.rgbToAbgr8(V285SynFixture.RGB_OAK),
                imgFast.state(V285SynFixture.IDX_OAK_LEAVES).constantTintAbgr8(),
                "oak_leaves preserves constantTintAbgr8");
            checkEq(VesselMmdl2Exporter.TINT_CONSTANT, firstQuadTint(imgFast, V285SynFixture.IDX_BIRCH_LEAVES),
                "birch_leaves stays TINT_CONSTANT");
            checkEq(VesselMmdl2Exporter.rgbToAbgr8(V285SynFixture.RGB_BIRCH),
                imgFast.state(V285SynFixture.IDX_BIRCH_LEAVES).constantTintAbgr8(),
                "birch_leaves preserves constantTintAbgr8");
            checkEq(VesselMmdl2Exporter.TINT_WATER, firstQuadTint(imgFast, V285SynFixture.IDX_WATER),
                "water emits TINT_WATER when biomes empty");
            checkEq(VesselMmdl2Exporter.rgbToAbgr8(V285SynFixture.RGB_WATER),
                imgFast.state(V285SynFixture.IDX_WATER).constantTintAbgr8(),
                "water preserves constantTintAbgr8");
            checkEq(VesselMmdl2Exporter.TINT_WATER, firstQuadTint(imgFast, V285SynFixture.IDX_CAULDRON),
                "water_cauldron emits TINT_WATER when biomes empty");

            // Fast leaves bake as PASS_SOLID + STATE_FLAG_OPAQUE_FULL.
            checkEq(VesselMmdl2Exporter.PASS_SOLID, imgFast.state(V285SynFixture.IDX_OAK_LEAVES).renderPass(),
                "fast oak_leaves is PASS_SOLID");
            check((imgFast.state(V285SynFixture.IDX_OAK_LEAVES).flags() & VesselMmdl2Exporter.STATE_FLAG_OPAQUE_FULL) != 0,
                "fast oak_leaves has STATE_FLAG_OPAQUE_FULL");

            // 2. replaceBiomes preserves semantic tint channels and appends real BiomeColorEntry table.
            List<SynBiome> forestList = Collections.singletonList(new SynBiome(0x79C05A, 0x59AE30, 0x3F76E4));
            BiomeColorEntry[] biomeEntries = ReflectiveModelExportSource.exportBiomesOnly(
                HostAbi.MC_1_21_1, fx.sym, cl, forestList, diag);
            ExportResult patched = VesselMmdl2Exporter.replaceBiomes(resFast.bytes(), biomeEntries, resFast.stats());
            VesselMmdl2Exporter.verify(patched.bytes(), patched.crc32());
            Mmdl2Image imgPatched = VesselMmdl2Exporter.decode(patched.bytes());
            checkEq(1L, imgPatched.header().biomeCount(), "replaceBiomes sets biomeCount 1");
            checkEq(VesselMmdl2Exporter.rgbToAbgr8(0x79C05A), imgPatched.biome(0).grassAbgr8(),
                "replaceBiomes writes Forest grass ABGR8");
            checkEq(VesselMmdl2Exporter.rgbToAbgr8(0x59AE30), imgPatched.biome(0).foliageAbgr8(),
                "replaceBiomes writes Forest foliage ABGR8");
            checkEq(VesselMmdl2Exporter.rgbToAbgr8(0x3F76E4), imgPatched.biome(0).waterAbgr8(),
                "replaceBiomes writes Forest water ABGR8");
            checkEq(VesselMmdl2Exporter.TINT_GRASS, firstQuadTint(imgPatched, V285SynFixture.IDX_GRASS),
                "replaceBiomes preserves TINT_GRASS");
            checkEq(VesselMmdl2Exporter.TINT_FOLIAGE, firstQuadTint(imgPatched, V285SynFixture.IDX_OAK_LEAVES),
                "replaceBiomes preserves TINT_FOLIAGE");
            checkEq(VesselMmdl2Exporter.TINT_WATER, firstQuadTint(imgPatched, V285SynFixture.IDX_WATER),
                "replaceBiomes preserves TINT_WATER");

            // 3. probeFancyLeaves and fancyLeavesOverride (pre-join Fancy before allChanged).
            checkEq(ReflectiveModelExportSource.FANCY_LEAVES_FAST,
                ReflectiveModelExportSource.probeFancyLeaves(HostAbi.MC_1_21_1, fx.sym, cl, diag),
                "probeFancyLeaves returns FAST when renderCutout is false");
            ReflectiveModelExportSource srcOverrideFancy = ReflectiveModelExportSource.createIfReady(
                HostAbi.MC_1_21_1, fx.sym, cl, fx.modelManager, fx.blockColors, Collections.emptyList(),
                ReflectiveModelExportSource.FANCY_LEAVES_FANCY, diag);
            check(srcOverrideFancy != null, "createIfReady succeeds with fancyLeavesOverride=1");
            checkEq(ReflectiveModelExportSource.FANCY_LEAVES_FANCY,
                srcOverrideFancy.appliedFancyLeaves(ReflectiveModelExportSource.FANCY_LEAVES_FAST),
                "appliedFancyLeaves reports FANCY when leavesBlockClass resolved");
            Mmdl2Image imgOv = VesselMmdl2Exporter.decode(VesselMmdl2Exporter.export(srcOverrideFancy).bytes());
            checkEq(VesselMmdl2Exporter.PASS_CUTOUT_MIPPED, imgOv.state(V285SynFixture.IDX_OAK_LEAVES).renderPass(),
                "override oak_leaves is PASS_CUTOUT_MIPPED");
            checkEq(0, imgOv.state(V285SynFixture.IDX_OAK_LEAVES).flags() & VesselMmdl2Exporter.STATE_FLAG_OPAQUE_FULL,
                "override oak_leaves clears STATE_FLAG_OPAQUE_FULL");
            check((imgOv.state(V285SynFixture.IDX_OAK_LEAVES).flags() & VesselMmdl2Exporter.STATE_FLAG_OCCLUDES_LIGHT) != 0,
                "override oak_leaves sets STATE_FLAG_OCCLUDES_LIGHT");
            check((imgOv.state(V285SynFixture.IDX_CHERRY_LEAVES).flags() & VesselMmdl2Exporter.STATE_FLAG_OCCLUDES_LIGHT) != 0,
                "override cherry_leaves sets STATE_FLAG_OCCLUDES_LIGHT");
            checkEq(0, imgOv.state(V285SynFixture.IDX_STONE).flags() & VesselMmdl2Exporter.STATE_FLAG_OCCLUDES_LIGHT,
                "override stone keeps STATE_FLAG_OPAQUE_FULL without redundant STATE_FLAG_OCCLUDES_LIGHT");
            checkEq(VesselMmdl2Exporter.PASS_CUTOUT_MIPPED, imgOv.state(V285SynFixture.IDX_BIRCH_LEAVES).renderPass(),
                "override birch_leaves is PASS_CUTOUT_MIPPED");
            checkEq(VesselMmdl2Exporter.PASS_CUTOUT_MIPPED, imgOv.state(V285SynFixture.IDX_CHERRY_LEAVES).renderPass(),
                "override cherry_leaves subclass is PASS_CUTOUT_MIPPED");
            checkEq(VesselMmdl2Exporter.PASS_SOLID, imgOv.state(V285SynFixture.IDX_STONE).renderPass(),
                "override keeps stone PASS_SOLID");
            check((imgOv.state(V285SynFixture.IDX_STONE).flags() & VesselMmdl2Exporter.STATE_FLAG_OPAQUE_FULL) != 0,
                "override keeps stone STATE_FLAG_OPAQUE_FULL");

            V285SynRenderTypes.renderCutout = true;
            checkEq(ReflectiveModelExportSource.FANCY_LEAVES_FANCY,
                ReflectiveModelExportSource.probeFancyLeaves(HostAbi.MC_1_21_1, fx.sym, cl, diag),
                "probeFancyLeaves returns FANCY when renderCutout is true");
            checkEq(ReflectiveModelExportSource.FANCY_LEAVES_UNKNOWN,
                ReflectiveModelExportSource.probeFancyLeaves(HostAbi.MC_1_7_10, fx.sym, cl, diag),
                "probeFancyLeaves returns UNKNOWN for 1.7.10");
            checkEq(ReflectiveModelExportSource.FANCY_LEAVES_UNKNOWN,
                ReflectiveModelExportSource.probeFancyLeaves(HostAbi.MC_26_1_2, SymbolTable.identity(HostAbi.MC_26_1_2), cl, diag),
                "probeFancyLeaves returns UNKNOWN when ItemBlockRenderTypes is absent");

            // 4. Unique non-final static boolean fallback when BuiltInRegistries is unmapped.
            MvmapGen gf = new MvmapGen(SymbolTable.MC_1_21_1);
            gf.cls("net/minecraft/client/renderer/ItemBlockRenderTypes", internal(V285SynRenderTypesFieldOnly.class));
            SymbolTable fieldOnlySym = gf.build();
            V285SynRenderTypesFieldOnly.renderCutout = false;
            checkEq(ReflectiveModelExportSource.FANCY_LEAVES_FAST,
                ReflectiveModelExportSource.probeFancyLeaves(HostAbi.MC_1_21_1, fieldOnlySym, cl, diag),
                "field-only probe reads false as FAST");
            V285SynRenderTypesFieldOnly.renderCutout = true;
            checkEq(ReflectiveModelExportSource.FANCY_LEAVES_FANCY,
                ReflectiveModelExportSource.probeFancyLeaves(HostAbi.MC_1_21_1, fieldOnlySym, cl, diag),
                "field-only probe reads true as FANCY");

            // 5. Primary getShadeBrightness path sets STATE_FLAG_OCCLUDES_LIGHT when < 0.5f.
            V285SynRenderTypes.renderCutout = true;
            ReflectiveModelExportSource srcShade = ReflectiveModelExportSource.createIfReady(
                HostAbi.MC_1_21_1, fx.symWithShade, cl, fx.modelManager, fx.blockColors, Collections.emptyList(), diag);
            check(srcShade != null, "createIfReady succeeds with getShadeBrightness bound");
            Mmdl2Image imgShade = VesselMmdl2Exporter.decode(VesselMmdl2Exporter.export(srcShade).bytes());
            check(fx.stateGrass.lastShadeGetter == SynEmptyBlockGetter.INSTANCE,
                "getShadeBrightness receives EmptyBlockGetter.INSTANCE");
            check(fx.stateGrass.lastShadePos == SynBlockPos.ZERO,
                "getShadeBrightness receives BlockPos.ZERO");
            check((imgShade.state(V285SynFixture.IDX_GRASS).flags() & VesselMmdl2Exporter.STATE_FLAG_OCCLUDES_LIGHT) != 0,
                "cutout_mipped grass_block (shade 0.2) sets STATE_FLAG_OCCLUDES_LIGHT");
            check((imgShade.state(V285SynFixture.IDX_OAK_LEAVES).flags() & VesselMmdl2Exporter.STATE_FLAG_OCCLUDES_LIGHT) != 0,
                "fancy oak_leaves (shade 0.2) sets STATE_FLAG_OCCLUDES_LIGHT");
            checkEq(0, imgShade.state(V285SynFixture.IDX_CAULDRON).flags() & VesselMmdl2Exporter.STATE_FLAG_OCCLUDES_LIGHT,
                "cauldron (shade 1.0) does not set STATE_FLAG_OCCLUDES_LIGHT");
            checkEq(0, imgShade.state(V285SynFixture.IDX_WATER).flags() & VesselMmdl2Exporter.STATE_FLAG_OCCLUDES_LIGHT,
                "fluid water does not set STATE_FLAG_OCCLUDES_LIGHT");
            checkEq(0, imgShade.state(V285SynFixture.IDX_STONE).flags() & VesselMmdl2Exporter.STATE_FLAG_OCCLUDES_LIGHT,
                "solid stone keeps STATE_FLAG_OPAQUE_FULL without redundant STATE_FLAG_OCCLUDES_LIGHT");
        } finally {
            V285SynBlock.BLOCK_STATE_REGISTRY = prevStates;
            V285SynBuiltIn.BLOCK = prevReg;
            V285SynRenderTypes.renderCutout = prevCutout;
            V285SynRenderTypesFieldOnly.renderCutout = prevFieldOnly;
        }
    }

    private static void testStaticHygiene() throws IOException {
        Path p = Paths.get("host/src/main/java/com/marrow/hostcore/VesselMmdl2Exporter.java");
        if (!Files.isRegularFile(p)) {
            return;
        }
        String src = new String(Files.readAllBytes(p), StandardCharsets.UTF_8);
        check(src.indexOf('\u2014') < 0, "main source contains no em dash");
        check(!src.contains("import net.minecraftforge"), "no Forge import");
        check(!src.contains("import net.fabricmc"), "no Fabric import");
        check(!src.contains("import org.spongepowered"), "no Mixin import");
        check(!src.contains(":\\Users\\"), "no hardcoded user path");
        String emptyCatch = "catch (Throwable " + "ignored)";
        check(!src.contains(emptyCatch), "no silent catch (Throwable ignored)");
    }

    // -------------------------------------------------------------------------
    // Helpers
    // -------------------------------------------------------------------------

    private static List<QuadEntry> makeUnitCube(
        float u0, float v0, float u1, float v1, int tint, boolean shade, int spriteFlags
    ) {
        List<QuadEntry> out = new ArrayList<QuadEntry>(6);
        for (int f = 0; f < 6; f++) {
            out.add(VesselMmdl2Exporter.buildCubeFaceQuad(f, u0, v0, u1, v1, tint, shade, spriteFlags));
        }
        return out;
    }

    private static QuadEntry makeQuad(
        float x0, float y0, float z0,
        float x1, float y1, float z1,
        float x2, float y2, float z2,
        float x3, float y3, float z3,
        float u0, float v0, float u1, float v1,
        int cullFace, int tint, boolean shade, int spriteFlags
    ) {
        int[] raw = new int[32];
        writeBakedVert(raw, 0, x0, y0, z0, 0xFFFFFFFF, u0, v0, 0, 0);
        writeBakedVert(raw, 1, x1, y1, z1, 0xFFFFFFFF, u0, v1, 0, 0);
        writeBakedVert(raw, 2, x2, y2, z2, 0xFFFFFFFF, u1, v1, 0, 0);
        writeBakedVert(raw, 3, x3, y3, z3, 0xFFFFFFFF, u1, v0, 0, 0);
        return VesselMmdl2Exporter.unpackBakedQuad32(raw, cullFace, tint, shade, spriteFlags);
    }

    private static int[] packCubeFaceInts(int face, float u0, float v0, float u1, float v1) {
        QuadEntry q = VesselMmdl2Exporter.buildCubeFaceQuad(face, u0, v0, u1, v1, 0, true, 0);
        int[] raw = new int[32];
        for (int i = 0; i < 4; i++) {
            QuadVertex qv = q.vertex(i);
            writeBakedVert(raw, i, qv.posX(), qv.posY(), qv.posZ(), 0xFFFFFFFF, qv.texU(), qv.texV(), 0,
                VesselMmdl2Exporter.packNormal(qv.nx(), qv.ny(), qv.nz()));
        }
        return raw;
    }

    private static void writeBakedVert(
        int[] dst, int vIdx, float x, float y, float z, int color, float u, float v, int uv2, int normal
    ) {
        int b = vIdx * 8;
        dst[b] = Float.floatToRawIntBits(x);
        dst[b + 1] = Float.floatToRawIntBits(y);
        dst[b + 2] = Float.floatToRawIntBits(z);
        dst[b + 3] = color;
        dst[b + 4] = Float.floatToRawIntBits(u);
        dst[b + 5] = Float.floatToRawIntBits(v);
        dst[b + 6] = uv2;
        dst[b + 7] = normal;
    }

    private static String internal(Class<?> c) {
        return c.getName().replace('.', '/');
    }

    private static String desc(Class<?> c) {
        return "L" + internal(c) + ";";
    }

    private static int le16(byte[] d, int i) {
        return (d[i] & 0xFF) | ((d[i + 1] & 0xFF) << 8);
    }

    private static void putLe16(byte[] d, int i, int v) {
        d[i] = (byte) v;
        d[i + 1] = (byte) (v >>> 8);
    }

    private static final class MvmapGen {
        private static final class Rec {
            final long hash;
            final String key;
            final String obfName;
            final String obfDesc;
            final int flags;
            Rec(String key, String obfName, String obfDesc, int flags) {
                this.hash = Xxh64.hash(key);
                this.key = key;
                this.obfName = obfName;
                this.obfDesc = obfDesc;
                this.flags = flags;
            }
        }

        private final int mcCode;
        private final List<Rec> list = new ArrayList<Rec>();

        MvmapGen(int mcCode) { this.mcCode = mcCode; }

        void cls(String moj, String obf) {
            list.add(new Rec("C\t" + moj, obf, "", SymbolTable.KIND_CLASS));
        }

        void f(String owner, String moj, String obf, String obfDesc, boolean isStatic) {
            list.add(new Rec("F\t" + owner + "\t" + moj, obf, obfDesc,
                SymbolTable.KIND_FIELD | (isStatic ? SymbolTable.FLAG_STATIC : 0)));
        }

        void m(String owner, String moj, String mojDesc, String obf, String obfDesc, boolean isStatic) {
            list.add(new Rec("M\t" + owner + "\t" + moj + "\t" + mojDesc, obf, obfDesc,
                SymbolTable.KIND_METHOD | (isStatic ? SymbolTable.FLAG_STATIC : 0)));
        }

        byte[] buildBytes() throws IOException {
            List<Rec> sorted = new ArrayList<Rec>(list);
            sorted.sort(new Comparator<Rec>() {
                @Override
                public int compare(Rec a, Rec b) {
                    int c = Long.compareUnsigned(a.hash, b.hash);
                    return c != 0 ? c : a.key.compareTo(b.key);
                }
            });
            ByteArrayOutputStream pool = new ByteArrayOutputStream();
            int n = sorted.size();
            int[] ko = new int[n], kl = new int[n], no = new int[n], nl = new int[n], doff = new int[n], dl = new int[n];
            int cc = 0, fc = 0, mc = 0;
            for (int i = 0; i < n; i++) {
                Rec r = sorted.get(i);
                byte[] kb = r.key.getBytes(StandardCharsets.UTF_8);
                byte[] nb = r.obfName.getBytes(StandardCharsets.UTF_8);
                byte[] db = r.obfDesc.getBytes(StandardCharsets.UTF_8);
                ko[i] = pool.size(); kl[i] = kb.length; pool.write(kb);
                no[i] = pool.size(); nl[i] = nb.length; pool.write(nb);
                if (db.length > 0) {
                    doff[i] = pool.size(); dl[i] = db.length; pool.write(db);
                }
                int k = r.flags & SymbolTable.KIND_MASK;
                if (k == SymbolTable.KIND_CLASS) cc++;
                else if (k == SymbolTable.KIND_FIELD) fc++;
                else mc++;
            }
            byte[] pb = pool.toByteArray();
            int bodyLen = SymbolTable.HEADER_BYTES + n * SymbolTable.ENTRY_BYTES + pb.length;
            byte[] out = new byte[bodyLen + SymbolTable.CHECKSUM_BYTES];
            byte[] magic = {'M', 'V', 'M', 'A', 'P', 0, 0, 1};
            System.arraycopy(magic, 0, out, 0, 8);
            Xxh64.putLe32(out, 8, mcCode);
            Xxh64.putLe32(out, 12, cc);
            Xxh64.putLe32(out, 16, fc);
            Xxh64.putLe32(out, 20, mc);
            Xxh64.putLe32(out, 24, pb.length);
            for (int i = 0; i < n; i++) {
                Rec r = sorted.get(i);
                int off = SymbolTable.HEADER_BYTES + i * SymbolTable.ENTRY_BYTES;
                Xxh64.putLe32(out, off, (int) r.hash);
                Xxh64.putLe32(out, off + 4, (int) (r.hash >>> 32));
                Xxh64.putLe32(out, off + 8, ko[i]);
                Xxh64.putLe32(out, off + 12, kl[i]);
                Xxh64.putLe32(out, off + 16, no[i]);
                Xxh64.putLe32(out, off + 20, nl[i]);
                Xxh64.putLe32(out, off + 24, doff[i]);
                Xxh64.putLe32(out, off + 28, dl[i]);
                Xxh64.putLe32(out, off + 32, r.flags);
            }
            System.arraycopy(pb, 0, out, SymbolTable.HEADER_BYTES + n * SymbolTable.ENTRY_BYTES, pb.length);
            byte[] digest = Blake3.hash(out, 0, bodyLen);
            System.arraycopy(digest, 0, out, bodyLen, SymbolTable.CHECKSUM_BYTES);
            return out;
        }

        SymbolTable build() throws IOException {
            return SymbolTable.parse(buildBytes());
        }
    }

    private interface ThrowingRunnable {
        void run() throws Exception;
    }

    private static void expectIae(String msg, ThrowingRunnable r) {
        try {
            r.run();
        } catch (IllegalArgumentException e) {
            passed++;
            return;
        } catch (Exception e) {
            failed++;
            System.err.println("FAIL [" + msg + "]: expected IllegalArgumentException, got " + e);
            return;
        }
        failed++;
        System.err.println("FAIL [" + msg + "]: expected IllegalArgumentException, succeeded");
    }

    private static void check(boolean cond, String msg) {
        if (cond) {
            passed++;
        } else {
            failed++;
            System.err.println("FAIL [" + msg + "]");
        }
    }

    private static void checkEq(long expected, long actual, String msg) {
        if (expected == actual) {
            passed++;
        } else {
            failed++;
            System.err.println("FAIL [" + msg + "]: expected=" + expected + " actual=" + actual);
        }
    }

    private static void checkEq(double expected, double actual, String msg) {
        if (Double.compare(expected, actual) == 0) {
            passed++;
        } else {
            failed++;
            System.err.println("FAIL [" + msg + "]: expected=" + expected + " actual=" + actual);
        }
    }

    private static void checkEq(Object expected, Object actual, String msg) {
        if (expected == null ? actual == null : expected.equals(actual)) {
            passed++;
        } else {
            failed++;
            System.err.println("FAIL [" + msg + "]: expected=" + expected + " actual=" + actual);
        }
    }
}
