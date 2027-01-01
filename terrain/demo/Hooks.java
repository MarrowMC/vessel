import java.lang.foreign.*;
import java.lang.invoke.*;
import java.lang.reflect.Field;
import java.nio.file.*;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.LongAdder;
import net.minecraft.core.*;
import net.minecraft.server.level.*;
import net.minecraft.util.Mth;
import net.minecraft.util.context.ContextMap;
import net.minecraft.world.level.StructureManager;
import net.minecraft.world.level.biome.*;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.chunk.*;
import net.minecraft.world.level.levelgen.*;
import net.minecraft.world.level.levelgen.blending.Blender;
import net.minecraft.world.level.levelgen.densityfunction.*;
import net.minecraft.world.level.levelgen.material.MaterialRuleContext;
import net.minecraft.world.level.levelgen.material.rule.*;

/**
 * DEMONSTRATION ONLY. What the patched methods of the server call.
 *
 * Vanilla is used for every chunk the engine does not cover: refused dimensions, chunks that blend
 * with old terrain, and grids that are not a whole chunk.
 */
public final class Hooks {
  /** One level the engine runs for. */
  private record Level(Game.Dimension dimension, long program, BlockState[] codes, Whole.Rules rules) {}

  /** What one thread knows while it builds one chunk. */
  private static final class Work {
    final Map<Level, Long> workers = new HashMap<>();
    final Room blockRoom = new Room(), beardRoom = new Room(), biomeRoom = new Room(), nearRoom = new Room(), pickRoom = new Room();
    final Whole whole = new Whole();
    MemorySegment blocks = MemorySegment.NULL, beard = MemorySegment.NULL, biomes = MemorySegment.NULL;
    Level level;
    /** What the game takes for the density of the chunk, or null while it works alone. */
    ScopedDensityBuffer marker;
    int minY, height;
    boolean ask;
    /** Blocks the engine dug in this chunk. */
    int dug;
    /** The resolver whose cells and picks the fields below hold. */
    CachedChunkBiomeResolver picked;
    short[] ids = {};
    MemorySegment near = MemorySegment.NULL, picks = MemorySegment.NULL;
    final MemorySegment cell = Arena.ofAuto().allocate(12, 4);
    final List<Holder<?>> kinds = new ArrayList<>();
    final BitSet seen = new BitSet();

    long worker(Level level) {
      return workers.computeIfAbsent(level, l -> {
        try {
          return engine.worker(l.program);
        } catch (Throwable t) {
          throw new IllegalStateException(t);
        }
      });
    }
  }

  private static final Engine engine = new Engine(Path.of(System.getProperty("vessel.library")));
  private static final Map<Object, Level> levels = new ConcurrentHashMap<>();
  private static final ThreadLocal<Work> work = ThreadLocal.withInitial(Work::new);
  private static final boolean on = !Boolean.getBoolean("vessel.off");
  private static final Queue<String> hashes = System.getProperty("vessel.hashes") == null ? null : new ConcurrentLinkedQueue<>();
  /** The density of blocks that the engine has found to be rock, and with a minus of all others. */
  private static final float ROCK = 1;
  /** Asks the engine for the noise stage only, as before the surface step was connected. */
  private static final boolean noiseOnly = Boolean.getBoolean("vessel.noiseOnly");
  private static final LongAdder byEngine = new LongAdder(), byGame = new LongAdder(), biomesMade = new LongAdder();
  static final LongAdder shaped = new LongAdder();
  private static final LongAdder zoomed = new LongAdder(), oneBiome = new LongAdder(), dugByEngine = new LongAdder(), dugByGame = new LongAdder();
  private static final VarHandle CELLS, CELL_X, CELL_Y, CELL_Z;
  /** The level started first. Picking biomes for blocks needs a worker, but nothing of its level. */
  private static volatile Level any;

  static {
    try {
      var r = MethodHandles.privateLookupIn(CachedChunkBiomeResolver.class, MethodHandles.lookup());
      CELLS = r.findVarHandle(CachedChunkBiomeResolver.class, "noiseBiomes", Holder[].class);
      CELL_X = r.findVarHandle(CachedChunkBiomeResolver.class, "minQuartX", int.class);
      CELL_Y = r.findVarHandle(CachedChunkBiomeResolver.class, "minQuartY", int.class);
      CELL_Z = r.findVarHandle(CachedChunkBiomeResolver.class, "minQuartZ", int.class);
    } catch (ReflectiveOperationException e) {
      throw new ExceptionInInitializerError(e);
    }
    Runtime.getRuntime().addShutdownHook(new Thread(() ->
        System.err.printf("[vessel demo] whole chunks by the engine %d (height maps %d, flow marks %d), left %s; noise stage only by the engine %d, by the game %d; near structures %d; first biome step by the engine %d, second %d, one biome only %d; dug blocks by the engine %d, by the game %d%n",
            Whole.made.sum(), Whole.mapped.sum(), Whole.flows.sum(), Whole.left, byEngine.sum(), byGame.sum(), shaped.sum(), biomesMade.sum(), zoomed.sum(), oneBiome.sum(), dugByEngine.sum(), dugByGame.sum())));
    if (hashes != null) {
      Runtime.getRuntime().addShutdownHook(new Thread(() -> {
        try {
          Files.write(Path.of(System.getProperty("vessel.hashes")), new TreeSet<>(hashes));
        } catch (java.io.IOException e) {
          e.printStackTrace();
        }
      }));
    }
  }

  /** End of {@code ChunkMap.<init>}: a level got its generator and its seeded noises. */
  public static void level(ChunkMap map) {
    if (!on) return;
    try {
      Field f = ChunkMap.class.getDeclaredField("level");
      f.setAccessible(true);
      ServerLevel world = (ServerLevel) f.get(map);
      Field r = ChunkMap.class.getDeclaredField("randomState");
      r.setAccessible(true);
      RandomState random = (RandomState) r.get(map);
      Object generator = generator(map);
      if (!(generator instanceof NoiseBasedChunkGenerator g)) return;
      Game.registries = world.registryAccess();
      var d = new Game.Dimension(g, world, random);
      long start = System.nanoTime();
      long program = engine.compile(Game.document(d).toString(), random.seed());
      Level level = new Level(d, program, Speed.codes(d), Whole.rules(engine, d, program, random.seed()));
      levels.put(random, level);
      if (d.biomes instanceof TheEndBiomeSource) levels.put(d.biomes, level);
      if (any == null) any = level;
      // The climate sampler of a chunk carries no level, but its samplers belong to one.
      levels.put(random.getSampler(d.settings.noiseRouter().temperature()), level);
      System.err.printf("[vessel demo] %s ready in %d ms%n", world.dimension().identifier(), (System.nanoTime() - start) / 1_000_000);
    } catch (Engine.Unsupported u) {
      System.err.println("[vessel demo] vanilla terrain: " + u.getMessage());
    } catch (Throwable t) {
      t.printStackTrace();
    }
  }

  private static Object generator(ChunkMap map) throws Exception {
    var m = ChunkMap.class.getDeclaredMethod("generator");
    m.setAccessible(true);
    return m.invoke(map);
  }

  /** Start of the terrain step of {@code NoiseBasedChunkGenerator}. False for the older way through its parts. */
  public static boolean terrain(ChunkAccess chunk, Blender blender, RandomState random, StructureManager structures, WorldGenRegion region) {
    Level level = levels.get(random);
    if (level == null || noiseOnly) return false;
    Work w = work.get();
    try {
      return w.whole.build(engine, w.worker(level), level.dimension, level.rules, chunk, blender, structures, region);
    } catch (Throwable t) {
      throw new IllegalStateException(t);
    }
  }

  /** Start of what {@code ChunkStatusTasks.buildTerrain} does with the finished terrain. True if the height maps are there. */
  public static boolean measured(ChunkAccess chunk) {
    if (!Whole.measured(chunk)) return false;
    built(chunk);
    return true;
  }

  /** Start of {@code NoiseChunk.<init>}: computes the whole chunk. */
  public static void begin(RandomState random, DensityVolume v, ContextMap fields) {
    Work w = work.get();
    w.marker = null;
    Level level = levels.get(random);
    if (v.sizeX() == 16) byGame.increment();
    if (level == null || v.sizeX() != 16 || v.sizeZ() != 16 || !v.equals(level.dimension.volume(v.minBlockX() >> 4, v.minBlockZ() >> 4))) return;
    if (fields.get(Blender.CONTEXT_KEY) != null) return;
    w.level = level;
    w.blocks = w.blockRoom.of(v.size());
    w.beard = w.beardRoom.of(4L * v.size());
    try {
      MemorySegment beard = MemorySegment.NULL;
      Beardifier shape = fields.get(Beardifier.CONTEXT_KEY);
      if (shape != null && shape != Beardifier.EMPTY) {
        DensityBuffer values = DensityBuffer.createUnpooled(v.size());
        shape.sampleVolume(SamplerContext.EMPTY_UNCACHED, values, v);
        MemorySegment.copy(values.asArrayUnsafe(), 0, w.beard, ValueLayout.JAVA_FLOAT, 0, v.size());
        beard = w.beard.asSlice(0, 4L * v.size());
        shaped.increment();
      }
      engine.blocks(w.worker(level), v.minBlockX() >> 4, v.minBlockZ() >> 4, beard, w.blocks.asSlice(0, v.size()));
    } catch (Throwable t) {
      throw new IllegalStateException(t);
    }
    byGame.decrement();
    byEngine.increment();
    w.minY = v.minBlockY();
    w.height = v.sizeY();
    // The game asks the aquifer below only where the density is not rock.
    w.marker = DensityBufferArena.GLOBAL.acquire(v.size());
    float[] density = w.marker.asArrayUnsafe();
    for (int i = 0; i < v.size(); i++) density[i] = level.codes[w.blocks.get(ValueLayout.JAVA_BYTE, i) & 255] == null ? ROCK : -ROCK;
  }

  /**
   * Instead of {@code Aquifer.Config.create}: the block of the engine where the game reads the density from
   * {@link #begin}. Carvers ask with density 0, which the engine answers from the aquifers it kept for this
   * chunk. The game's own are built for any other question.
   */
  public static Aquifer aquifer(Aquifer.Config config, DensitySamplerSet samplers, PositionalRandomFactory random, DensityVolume v, Aquifer.FluidPicker fluids) {
    Work w = work.get();
    ScopedDensityBuffer mine = w.marker;
    if (mine == null) return config.create(samplers, random, v, fluids);
    long worker = w.worker(w.level);
    BlockState[] codes = w.level.codes;
    return new Aquifer() {
      private Aquifer real;
      private int code;

      @Override
      public BlockState computeSubstance(int x, int y, int z, double density) {
        if (Math.abs(density) == ROCK && w.marker == mine) {
          code = w.blocks.get(ValueLayout.JAVA_BYTE, (long) ((x & 15) * 16 + (z & 15)) * w.height + y - w.minY) & 255;
          return codes[code];
        }
        if (density != 0.0 || w.marker != mine) {
          dugByGame.increment();
          if (real == null) real = config.create(samplers, random, v, fluids);
          BlockState b = real.computeSubstance(x, y, z, density);
          code = real.shouldScheduleFluidUpdate() ? Reference.FLOWS : 0;
          return b;
        }
        try {
          code = engine.dug(worker, x, y, z);
        } catch (Throwable t) {
          throw new IllegalStateException(t);
        }
        w.dug++;
        return codes[code];
      }

      @Override
      public boolean shouldScheduleFluidUpdate() {
        return code >= Reference.FLOWS;
      }
    };
  }

  /** Instead of sampling the final density. */
  public static ScopedDensityBuffer density(DensitySampler.Bound sampler, DensityVolume v) {
    ScopedDensityBuffer marker = work.get().marker;
    return marker == null ? sampler.sampleVolume(v) : marker;
  }

  /** Start of {@code OreVeinRule.compile}: reads the ore from the engine's codes, or null for vanilla. */
  public static RuleEvaluator vein(OreVeinRule rule, MaterialRuleContext context) {
    Work w = work.get();
    if (w.marker == null || w.ask) return null;
    int q = w.level.dimension.veins.indexOf(rule);
    if (q < 0) return null;
    int first = Reference.VEIN + 3 * q;
    BlockState[] ores = {rule.oreBlock(), rule.rawOreBlock(), rule.fillerBlock()};
    MemorySegment blocks = w.blocks;
    int minY = w.minY, height = w.height;
    RuleEvaluator[] real = {null};
    return (x, y, z) -> {
      int code = blocks.get(ValueLayout.JAVA_BYTE, (long) ((x & 15) * 16 + (z & 15)) * height + y - minY);
      if (code < first) return null;
      if (code < first + 3) return ores[code - first];
      if (code != Reference.CONFLICT) return null;
      if (real[0] == null) {
        w.ask = true;
        real[0] = rule.compile(context);
        w.ask = false;
      }
      return real[0].tryApply(x, y, z);
    };
  }

  /** Start of {@code NoiseChunk.close}. */
  public static void end() {
    Work w = work.get();
    w.marker = null;
    dugByEngine.add(w.dug);
    w.dug = 0;
  }

  /**
   * Start of {@code CachedChunkBiomeResolver.fill}: reads the biome cells of a chunk and its neighbours
   * and picks one for every block. False for vanilla.
   */
  public static boolean cells(CachedChunkBiomeResolver resolver, NoiseBiomeResolver noise, long seed) {
    Work w = work.get();
    w.picked = null;
    Level level = w.level != null ? w.level : any;
    if (level == null) return false;
    Holder<?>[] all = (Holder<?>[]) CELLS.get(resolver);
    int n = all.length / 36, x0 = (int) CELL_X.get(resolver), y0 = (int) CELL_Y.get(resolver), z0 = (int) CELL_Z.get(resolver);
    if (w.ids.length != all.length) {
      w.ids = new short[all.length];
      w.near = w.nearRoom.of(2L * all.length);
      w.picks = w.pickRoom.of(1024L * (n - 2));
    }
    w.kinds.clear();
    int i = 0;
    Holder<?> last = null;
    short id = 0;
    for (int x = 0; x < 6; x++) {
      for (int z = 0; z < 6; z++) {
        for (int y = 0; y < n; y++, i++) {
          Holder<?> h = noise.getNoiseBiome(x0 + x, y0 + y, z0 + z);
          all[i] = h;
          if (h != last) {
            int k = w.kinds.indexOf(h);
            if (k < 0) {
              k = w.kinds.size();
              w.kinds.add(h);
            }
            id = (short) k;
            last = h;
          }
          w.ids[i] = id;
        }
      }
    }
    if (w.kinds.size() > 1) {
      MemorySegment.copy(w.ids, 0, w.near, ValueLayout.JAVA_SHORT, 0, w.ids.length);
      w.cell.setAtIndex(ValueLayout.JAVA_INT, 0, x0);
      w.cell.setAtIndex(ValueLayout.JAVA_INT, 1, y0);
      w.cell.setAtIndex(ValueLayout.JAVA_INT, 2, z0);
      try {
        engine.zoom(w.worker(level), w.near, w.cell, seed, w.picks);
      } catch (Throwable t) {
        throw new IllegalStateException(t);
      }
      zoomed.increment();
    } else {
      oneBiome.increment();
    }
    w.picked = resolver;
    return true;
  }

  /** Start of {@code CachedChunkBiomeResolver.fillSection}: the biomes of 16 x 16 x 16 blocks, or null for vanilla. */
  @SuppressWarnings("unchecked")
  public static PalettedContainer<Holder<Biome>> section(CachedChunkBiomeResolver resolver, PalettedContainerRO<Holder<Biome>> old, int x, int y, int z) {
    Work w = work.get();
    if (w.picked != resolver) return null;
    Holder<Biome>[] all = (Holder<Biome>[]) CELLS.get(resolver);
    short[] ids = w.ids;
    int n = all.length / 36, height = (n - 2) * 4, low = (y >> 2) - (int) CELL_Y.get(resolver) - 1;
    BitSet seen = w.seen;
    seen.clear();
    for (int c = 0; c < 36; c++) for (int q = 0; q < 6; q++) seen.set(ids[c * n + low + q]);
    int count = seen.cardinality();
    PalettedContainer<Holder<Biome>> out = old.recreate(all[7 * n + low + 1], Mth.ceillog2(count));
    if (count < 2) return out;
    // Eight cells lie around a block, and the engine has picked one of them, a bit for each direction.
    for (int i = 0; i < 4096; i++) {
      int bx = i >> 8, bz = i >> 4 & 15, by = i & 15;
      int pick = w.picks.get(ValueLayout.JAVA_BYTE, (long) (bx * 16 + bz) * height + low * 4 + by);
      int cx = (bx + 2 >> 2) + (pick >> 2), cy = (by + 2 >> 2) + (pick >> 1 & 1), cz = (bz + 2 >> 2) + (pick & 1);
      out.setUnchecked(bx, by, bz, all[(cx * 6 + cz) * n + low + cy]);
    }
    return out;
  }

  /** Start of {@code createResolverForChunk} of the biome sources, or null for vanilla. */
  public static NoiseBiomeResolver biomes(BiomeSource source, Climate.Sampler climate, int x, int y, int z, int nx, int ny, int nz) {
    Level level = levels.get(source instanceof TheEndBiomeSource ? source : climate.temperature().sampler());
    if (level == null || level.dimension.biomes != source || nx != 4 || nz != 4 || ny != level.dimension.heights.getHeight() / 4) return null;
    Work w = work.get();
    w.level = level;
    w.biomes = w.biomeRoom.of(ny * 32L);
    try {
      engine.biomes(w.worker(level), x >> 2, z >> 2, w.biomes.asSlice(0, ny * 32L));
    } catch (Throwable t) {
      throw new IllegalStateException(t);
    }
    biomesMade.increment();
    MemorySegment ids = w.biomes;
    var list = level.dimension.biomeList;
    return (qx, qy, qz) -> {
      int h = qy - y;
      return list.get(ids.getAtIndex(ValueLayout.JAVA_SHORT, (h >> 2) * 64 + (qx - x) * 16 + (h & 3) * 4 + qz - z));
    };
  }

  /**
   * End of the terrain step, with the height maps: a fingerprint of all that decoration starts from, only for
   * the comparison. Carvers have dug by then, and the second biome step is an earlier chunk status.
   */
  public static void built(ChunkAccess chunk) {
    if (hashes == null) return;
    long h = 17, b = 17;
    for (var section : chunk.getSections()) {
      for (int y = 0; y < 16; y++) {
        for (int z = 0; z < 16; z++) {
          for (int x = 0; x < 16; x++) h = h * 1_000_003 + Block.getId(section.getBlockState(x, y, z));
        }
      }
    }
    int minX = chunk.getPos().getMinBlockX(), minZ = chunk.getPos().getMinBlockZ();
    for (int y = chunk.getMinY(); y <= chunk.getMaxY(); y++) {
      for (int z = 0; z < 16; z++) {
        for (int x = 0; x < 16; x++) b = b * 1_000_003 + chunk.getBiome(minX + x, y, minZ + z).unwrapKey().orElseThrow().identifier().hashCode();
      }
    }
    for (var list : chunk.getPostProcessing()) {
      if (list == null) continue;
      short[] marks = list.toShortArray();
      Arrays.sort(marks);
      h = h * 31 + Arrays.hashCode(marks);
    }
    long m = 17;
    for (var type : Heightmap.Types.values()) {
      if (chunk.hasPrimedHeightmap(type)) m = (m * 31 + type.ordinal()) * 31 + Arrays.hashCode(chunk.getOrCreateHeightmapUnprimed(type).getRawData());
    }
    for (var section : chunk.getSections()) m = m * 31 + (section.hasOnlyAir() ? 1 : 0) + (section.isRandomlyTickingBlocks() ? 2 : 0) + (section.isRandomlyTickingFluids() ? 4 : 0) + (section.hasFluid() ? 8 : 0);
    hashes.add(chunk.getHeight() + " " + chunk.getPos().x() + " " + chunk.getPos().z() + " " + Long.toHexString(h) + " " + Long.toHexString(b) + " " + Long.toHexString(m));
  }
}
