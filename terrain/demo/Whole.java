import java.lang.foreign.*;
import java.util.*;
import java.util.concurrent.atomic.LongAdder;
import java.util.stream.LongStream;
import net.minecraft.SharedConstants;
import net.minecraft.core.*;
import net.minecraft.server.level.WorldGenRegion;
import net.minecraft.util.*;
import net.minecraft.world.level.*;
import net.minecraft.world.level.biome.*;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.chunk.*;
import net.minecraft.world.level.levelgen.*;
import net.minecraft.world.level.levelgen.blending.Blender;
import net.minecraft.world.level.levelgen.densityfunction.*;

/**
 * DEMONSTRATION ONLY. The terrain step of one chunk, made whole by the engine: blocks, aquifers, ores, material
 * rules, carvers and height maps. The game only gets the result.
 */
final class Whole {
  /** What the surface step of one level needs besides the program. */
  record Rules(BlockState[] states, MemorySegment facts, Map<Holder<Biome>, Short> numbers, long zoomSeed, Strategy<BlockState> packing, Caves caves) {}

  /** In the order of the bits of {@code terrain.level.OPAQUE}; the game keeps a copy of two of them for later steps. */
  private static final List<List<Heightmap.Types>> MAPS = List.of(
      List.of(Heightmap.Types.WORLD_SURFACE, Heightmap.Types.WORLD_SURFACE_WG),
      List.of(Heightmap.Types.OCEAN_FLOOR, Heightmap.Types.OCEAN_FLOOR_WG),
      List.of(Heightmap.Types.MOTION_BLOCKING),
      List.of(Heightmap.Types.MOTION_BLOCKING_NO_LEAVES));

  static final LongAdder made = new LongAdder(), mapped = new LongAdder(), flows = new LongAdder();
  /** Why chunks were left to the older way, which asks the engine for the noise stage only. */
  static final Map<String, LongAdder> left = new java.util.concurrent.ConcurrentHashMap<>();

  private final Room blockRoom = new Room(), beardRoom = new Room(), idRoom = new Room();
  private MemorySegment ids = MemorySegment.NULL;
  private final MemorySegment heights = Arena.ofAuto().allocate(2048, 64);
  private byte[] codes = {};
  private final int[] place = new int[128];

  /** Null if the engine refuses the surface of this dimension. */
  static Rules rules(Engine engine, Game.Dimension d, long program, long seed) throws Throwable {
    try {
      BlockState[] states = Ground.states(engine.states(program));
      Map<Holder<Biome>, Short> numbers = new HashMap<>();
      for (int i = 0; i < d.biomeList.size(); i++) numbers.putIfAbsent(d.biomeList.get(i), (short) i);
      var packing = PalettedContainerFactory.create(Game.registries).blockStatesStrategy();
      return new Rules(states, Ground.facts(states, Arena.global()), numbers, BiomeManager.obfuscateSeed(seed), packing, new Caves(d.volume(0, 0).sizeY()));
    } catch (Engine.Unsupported u) {
      System.err.println("[vessel demo] vanilla surface: " + u.getMessage());
      return null;
    }
  }

  private static boolean leave(String why) {
    left.computeIfAbsent(why, k -> new LongAdder()).increment();
    return false;
  }

  /** Fills a chunk that has its biomes but no blocks. False if the game must do it. */
  boolean build(Engine engine, long worker, Game.Dimension d, Rules rules, ChunkAccess chunk, Blender blender, StructureManager structures, WorldGenRegion region) throws Throwable {
    if (rules == null) return leave("surface refused");
    if (!blender.isEmpty()) return leave("blends with old terrain");
    if (chunk.isUpgrading() || chunk.getRetroGen() != null) return leave("upgraded");
    int cx = chunk.getPos().x(), cz = chunk.getPos().z();
    DensityVolume v = d.volume(cx, cz);
    int ny = v.sizeY(), low = v.minBlockY();
    if ((ny & 15) != 0 || (low & 15) != 0) return leave("cuts a section");
    MemorySegment blocks = blockRoom.of(v.size()), beard = beardRoom.of(4L * v.size());
    if (codes.length != v.size()) codes = new byte[v.size()];
    if (!cells(d, rules, chunk, region)) return leave("biomes around are gone");

    MemorySegment shape = MemorySegment.NULL;
    Beardifier buildings = Beardifier.forStructuresInChunk(structures, chunk.getPos());
    if (buildings != Beardifier.EMPTY) {
      DensityBuffer values = DensityBuffer.createUnpooled(v.size());
      buildings.sampleVolume(SamplerContext.EMPTY_UNCACHED, values, v);
      MemorySegment.copy(values.asArrayUnsafe(), 0, beard, ValueLayout.JAVA_FLOAT, 0, v.size());
      shape = beard;
    }
    MemorySegment cave = SharedConstants.DEBUG_DISABLE_CARVERS ? MemorySegment.NULL : rules.caves.chunk(engine, worker, cx, cz);
    engine.blocks(worker, cx, cz, shape, blocks);
    if (!engine.finish(worker, cx, cz, ids, rules.zoomSeed, rules.facts, cave, blocks, heights)) return leave("two ores in one place");

    MemorySegment.copy(blocks, ValueLayout.JAVA_BYTE, 0, codes, 0, codes.length);
    LevelChunkSection[] sections = chunk.getSections();
    for (int y = 0; y < ny; y += 16) {
      int i = chunk.getSectionIndex(low + y);
      sections[i] = new LevelChunkSection(section(rules, ny, y), sections[i].getBiomes());
    }
    marks(chunk, ny, low);
    maps(chunk, low);
    made.increment();
    if (shape != MemorySegment.NULL) Hooks.shaped.increment();
    return true;
  }

  /** The biome cells of the chunk and one around it, as the game's own step for the biomes of blocks reads them. */
  private boolean cells(Game.Dimension d, Rules rules, ChunkAccess chunk, WorldGenRegion region) {
    if (!(chunk instanceof ProtoChunk own) || own.getNoiseBiomeChunk() == null) return false;
    int n = d.heights.getHeight() / 4 + 2, y0 = (d.heights.getMinY() >> 2) - 1;
    ids = idRoom.of(72L * n);
    int x0 = chunk.getPos().x() * 4 - 1, z0 = chunk.getPos().z() * 4 - 1;
    Holder<Biome> last = null;
    short id = 0;
    long at = 0;
    for (int x = x0; x < x0 + 6; x++) {
      for (int z = z0; z < z0 + 6; z++) {
        ChunkAccess c = region.getChunk(x >> 2, z >> 2);
        NoiseBiomeChunk cells = c instanceof ProtoChunk p ? p.getNoiseBiomeChunk() : null;
        for (int y = y0; y < y0 + n; y++, at += 2) {
          Holder<Biome> h = cells != null ? cells.getNoiseBiome(x, y, z) : c.getBiome(QuartPos.toBlock(x), QuartPos.toBlock(y), QuartPos.toBlock(z));
          if (h != last) {
            Short k = rules.numbers.get(h);
            if (k == null) return false;
            id = k;
            last = h;
          }
          ids.set(ValueLayout.JAVA_SHORT, at, id);
        }
      }
    }
    return true;
  }

  /** The blocks of one section with their palette, through the door the game uses for chunks from disk. */
  private PalettedContainer<BlockState> section(Rules rules, int ny, int y) {
    Arrays.fill(place, 0);
    List<BlockState> palette = new ArrayList<>();
    for (int c = 0; c < 256; c++) {
      int from = c * ny + y;
      byte before = (byte) (~codes[from] & 127);
      for (int i = from; i < from + 16; i++) {
        byte code = (byte) (codes[i] & 127);
        if (code == before) continue;
        before = code;
        if (place[code] == 0) {
          palette.add(rules.states[code]);
          place[code] = palette.size();
        }
      }
    }
    if (palette.size() == 1) return new PalettedContainer<>(palette.getFirst(), rules.packing);
    int bits = Math.max(4, Mth.ceillog2(palette.size())), per = 64 / bits;
    long[] words = new long[(4096 + per - 1) / per];
    for (int x = 0; x < 16; x++) {
      for (int z = 0; z < 16; z++) {
        int from = (x * 16 + z) * ny + y;
        for (int h = 0; h < 16; h++) {
          int i = h << 8 | z << 4 | x;
          words[i / per] |= (long) (place[codes[from + h] & 127] - 1) << i % per * bits;
        }
      }
    }
    return PalettedContainer.unpack(rules.packing, new PalettedContainerRO.PackedData<>(palette, Optional.of(LongStream.of(words)))).getOrThrow();
  }

  /** Fluids that must flow, in the order in which the game goes through a chunk. */
  private void marks(ChunkAccess chunk, int ny, int low) {
    var at = new BlockPos.MutableBlockPos();
    int minX = chunk.getPos().getMinBlockX(), minZ = chunk.getPos().getMinBlockZ(), count = 0;
    for (int c = 0; c < 256; c++) {
      for (int y = ny - 1; y >= 0; y--) {
        if (codes[c * ny + y] >= 0) continue;
        chunk.markPosForPostProcessing(at.set(minX + (c >> 4), low + y, minZ + (c & 15)));
        count++;
      }
    }
    flows.add(count);
  }

  private void maps(ChunkAccess chunk, int low) {
    int bits = Mth.ceillog2(chunk.getHeight() + 1), base = low - chunk.getMinY();
    for (int m = 0; m < MAPS.size(); m++) {
      var values = new SimpleBitStorage(bits, 256);
      for (int c = 0; c < 256; c++) {
        int h = heights.getAtIndex(ValueLayout.JAVA_SHORT, m * 256 + c);
        if (h != 0) values.set(c >> 4 | (c & 15) << 4, base + h);
      }
      for (var type : MAPS.get(m)) chunk.setHeightmap(type, values.getRaw());
    }
  }

  /** Whether {@link #build} has measured the chunk, so that the game need not. Nothing else sets this map before. */
  static boolean measured(ChunkAccess chunk) {
    if (!chunk.hasPrimedHeightmap(Heightmap.Types.WORLD_SURFACE_WG)) return false;
    mapped.increment();
    return true;
  }
}
