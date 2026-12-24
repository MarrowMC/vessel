import com.google.gson.*;
import com.mojang.serialization.JsonOps;
import java.lang.foreign.*;
import java.lang.reflect.Method;
import java.util.*;
import net.minecraft.core.Holder;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.commands.arguments.blocks.BlockStateParser;
import net.minecraft.tags.BlockTags;
import net.minecraft.util.context.ContextMap;
import net.minecraft.world.level.*;
import net.minecraft.world.level.biome.*;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.chunk.*;
import net.minecraft.world.level.chunk.status.ChunkStatus;
import net.minecraft.world.level.levelgen.*;
import net.minecraft.world.level.levelgen.blending.Blender;
import net.minecraft.world.level.levelgen.carver.WorldCarver;
import net.minecraft.world.level.levelgen.densityfunction.*;

/** The material rules, the carvers and the height maps: the game's own classes against the engine. */
final class Ground {
  static final long[] SEEDS = {120265299357559L, -4172144997902289642L, 0L};
  /** In the order of the bits of {@code terrain.level.OPAQUE}. */
  static final Heightmap.Types[] MAPS = {
    Heightmap.Types.WORLD_SURFACE, Heightmap.Types.OCEAN_FLOOR, Heightmap.Types.MOTION_BLOCKING, Heightmap.Types.MOTION_BLOCKING_NO_LEAVES
  };
  static final int WET = 0x10, HARD = 0x20, FLOWS = 0x80;

  final Game.Dimension d;
  final long hash;
  final Map<Holder<Biome>, Integer> number = new HashMap<>();
  /** The different biomes of the dimension. */
  final List<Holder<Biome>> kinds;

  Ground(Game.Dimension d, long seed) {
    this.d = d;
    hash = BiomeManager.obfuscateSeed(seed);
    for (int i = 0; i < d.biomeList.size(); i++) number.putIfAbsent(d.biomeList.get(i), i);
    kinds = new ArrayList<>(number.keySet());
    kinds.sort(Comparator.comparing(b -> b.unwrapKey().orElseThrow().identifier().toString()));
  }

  // ---- the game ----

  private static Method carving;

  /** The carvers of the generator, which the game keeps private. */
  static Method carving() {
    if (carving == null) {
      for (Method m : NoiseBasedChunkGenerator.class.getDeclaredMethods()) if (m.getName().equals("generateCarvingMask")) carving = m;
      carving.setAccessible(true);
    }
    return carving;
  }

  /** A chunk as it is after the game's terrain step. */
  ProtoChunk chunk(int cx, int cz, Beardifier buildings, NoiseBiomeResolver cells, boolean carve) throws Exception {
    var chunk = new ProtoChunk(new ChunkPos(cx, cz), UpgradeData.EMPTY, d.heights, PalettedContainerFactory.create(Game.registries), null);
    chunk.setPersistedStatus(ChunkStatus.BIOMES);
    chunk.fillBiomes(new CachedChunkBiomeResolver(chunk, cells, hash));
    ContextMap fields = buildings == null ? ContextMap.EMPTY : ContextMap.builder().set(Beardifier.CONTEXT_KEY, buildings).build();
    try (NoiseChunk noise = d.noise(cx, cz, fields)) {
      CarvingMask mask = null;
      if (carve) {
        var climate = d.settings.noiseRouter().createClimateSampler(noise.cachingSamplers());
        mask = (CarvingMask) carving().invoke(d.generator, chunk, Blender.empty(), d.random, null, carved(climate), d.heights, d.random.verticalAnchors());
      }
      new ChunkTerrainBuilder(d.random, noise.cachingSamplers(), noise.volumeWithBlocks(), d.settings.materialRule().value(), chunk, chunk.collectBiomesInPalette(new HashSet<>()))
          .fillChunk(chunk, noise, mask);
    }
    Heightmap.primeHeightmaps(chunk, EnumSet.copyOf(List.of(MAPS)));
    return chunk;
  }

  /** Carvers in place of the dimension's own ones, or null. */
  List<WorldCarver> carvers;

  /**
   * Three carvers with the number providers that the game's own carvers do not use. The heights change
   * places with {@code turn}.
   */
  static JsonObject oddCarvers(int turn) {
    String[] ys = {
      "{'type': 'biased_to_bottom', 'min_inclusive': {'above_bottom': 4}, 'max_inclusive': {'absolute': 90}, 'inner': 7}",
      "{'type': 'very_biased_to_bottom', 'min_inclusive': {'absolute': -30}, 'max_inclusive': {'below_top': 180}, 'inner': 3}",
      "{'type': 'trapezoid', 'min_inclusive': {'absolute': -20}, 'max_inclusive': {'relative_to_sea_level': 40}, 'plateau': 11}",
      "{'absolute': 33}"
    };
    String cave = """
        {'type': 'cave', 'probability': 0.05, 'y': %s, 'count': {'type': 'biased_to_bottom', 'min_inclusive': 1, 'max_inclusive': 6},
         'thickness': {'type': 'uniform', 'min_inclusive': 0.5, 'max_exclusive': 5.0}, 'weird_thickness_bias': true, 'room_vertical_radius_multiplier': 0.7,
         'horizontal_radius_multiplier': 1.3, 'vertical_radius_multiplier': {'type': 'trapezoid', 'min': 0.5, 'max': 2.0, 'plateau': 0.2},
         'start_vertical_radius_multiplier': {'type': 'uniform', 'min_inclusive': 1.0, 'max_exclusive': 3.0}, 'floor_level': -1.0}""";
    String flat = """
        {'type': 'cave', 'probability': 0.04, 'y': %s, 'count': 2, 'thickness': 1.0, 'room_vertical_radius_multiplier': {'type': 'uniform', 'min_inclusive': 0.2, 'max_exclusive': 1.5},
         'horizontal_radius_multiplier': {'type': 'uniform', 'min_inclusive': 0.4, 'max_exclusive': 2.5}, 'vertical_radius_multiplier': 0.6, 'floor_level': {'type': 'uniform', 'min_inclusive': -0.5, 'max_exclusive': 0.5}}""";
    String canyon = """
        {'type': 'canyon', 'probability': 0.03, 'y': %s, 'vertical_rotation': 0.05, 'shape': {'distance_factor': 0.9, 'thickness': {'type': 'uniform', 'min_inclusive': 1.0, 'max_exclusive': 7.0},
         'width_smoothness': 2, 'horizontal_radius_factor': 1.1, 'vertical_radius_default_factor': 0.6, 'vertical_radius_center_factor': 0.8, 'y_scale': {'type': 'uniform', 'min_inclusive': 0.5, 'max_exclusive': 4.0}}}""";
    JsonObject all = new JsonObject();
    int k = turn;
    for (var e : List.of(Map.entry("cave", cave), Map.entry("cave_extra_underground", flat), Map.entry("canyon", canyon))) {
      all.add("minecraft:" + e.getKey(), JsonParser.parseString(e.getValue().formatted(ys[k++ % ys.length]).replace('\'', '"')));
    }
    return all;
  }

  /** The biomes that the game takes the carvers from: the dimension's own, or one with {@link #carvers} everywhere. */
  private NoiseBiomeResolver carved(Climate.Sampler climate) {
    if (carvers == null) return d.biomes.createResolver(climate);
    var own = new BiomeGenerationSettings.PlainBuilder();
    for (var c : carvers) own.addCarver(Holder.direct(c));
    var like = kinds.getFirst().value();
    var biome = Holder.direct(new Biome.BiomeBuilder().hasPrecipitation(false).temperature(like.getBaseTemperature()).downfall(0)
        .specialEffects(like.getSpecialEffects()).generationSettings(own.build()).build());
    return (x, y, z) -> biome;
  }

  // ---- biomes around a chunk ----

  /** Real biomes, one biome everywhere, or a patchwork of all biomes with many borders. */
  NoiseBiomeResolver cells(int cx, int cz, int way, Random r) {
    if (way == 0) {
      var climate = d.settings.noiseRouter().createClimateSampler(d.random.samplersWithContext(SamplerContext.builder().enableCaches().build()));
      var real = d.biomes.createResolver(climate);
      Map<Long, Holder<Biome>> seen = new HashMap<>();
      return (x, y, z) -> seen.computeIfAbsent((x & 0xffffffL) << 40 | (z & 0xffffffL) << 16 | y & 0xffffL, k -> real.getNoiseBiome(x, y, z));
    }
    if (way == 1) {
      var one = kinds.get(r.nextInt(kinds.size()));
      return (x, y, z) -> one;
    }
    int salt = r.nextInt(), wide = 1 + r.nextInt(3), high = 1 + r.nextInt(20);
    return (x, y, z) -> {
      int h = (Math.floorDiv(x, wide) * 31 + Math.floorDiv(z, wide)) * 31 + Math.floorDiv(y, high) ^ salt;
      h *= 0x9e3779b9;
      return kinds.get(Math.floorMod(h >> 12, kinds.size()));
    };
  }

  int rows() {
    return d.heights.getHeight() / 4 + 2;
  }

  void write(NoiseBiomeResolver cells, int cx, int cz, MemorySegment ids) {
    int n = rows(), y0 = (d.heights.getMinY() >> 2) - 1;
    for (int k = 0; k < 36 * n; k++) {
      ids.setAtIndex(ValueLayout.JAVA_SHORT, k, number.get(cells.getNoiseBiome(cx * 4 - 1 + k / n / 6, y0 + k % n, cz * 4 - 1 + k / n % 6)).shortValue());
    }
  }

  // ---- the engine's block states ----

  static BlockState[] states(String[] names) throws Exception {
    BlockState[] all = new BlockState[names.length];
    for (int i = 0; i < all.length; i++) if (!names[i].isEmpty()) all[i] = BlockStateParser.parseForBlock(BuiltInRegistries.BLOCK, names[i], false).blockState();
    return all;
  }

  static MemorySegment facts(BlockState[] states, Arena arena) {
    var out = arena.allocate(states.length);
    for (int i = 0; i < states.length; i++) {
      if (states[i] == null) continue;
      int bits = 0;
      for (int m = 0; m < MAPS.length; m++) if (MAPS[m].isOpaque().test(states[i])) bits |= 1 << m;
      if (!states[i].getFluidState().isEmpty()) bits |= WET;
      if (states[i].is(BlockTags.UNCARVABLE)) bits |= HARD;
      out.set(ValueLayout.JAVA_BYTE, i, (byte) bits);
    }
    return out;
  }

  // ---- the comparison ----

  static long chunks, blocks, marks, heights, wrong;
  static final Map<String, Long> met = new TreeMap<>();

  static void surface(int count) throws Throwable {
    if (!Blocks.BEDROCK.defaultBlockState().is(BlockTags.UNCARVABLE)) throw new IllegalStateException("the block tags are not loaded");
    for (String[] w : Proof.WORLDS) for (long seed : SEEDS) world(w, seed, count, false);
    for (long seed : SEEDS) world(Proof.WORLDS[0], seed, count, true);
    Proof.OUT.printf("%d chunks, each with and without carvers: %d blocks, %d flow marks, %d heights, %d wrong%n", chunks, blocks, marks, heights, wrong);
    Proof.OUT.println("block states met: " + met);
    Proof.wrong += wrong;
  }

  /**
   * A rule tree that no pack of the game has, with everything the game can read: fluids and air as results,
   * dirt before the ore veins, conditions the game's own rules do not use, and blocks that no rule wants.
   */
  static final String ODD = """
      {"type": "sequence", "sequence": [
        {"type": "condition", "if_true": {"type": "vertical_gradient", "random_name": "odd", "true_at_and_below": {"above_bottom": 2}, "false_at_and_above": {"above_bottom": 90}},
          "then_run": {"type": "condition", "if_true": {"type": "noise_threshold", "noise": "ice_cave_gradient", "min_threshold": 0.1, "max_threshold": 9.0, "is_3d": true},
            "then_run": {"type": "block", "result_state": "bedrock"}}},
        {"type": "condition", "if_true": {"type": "temperature"}, "then_run": {"type": "condition", "if_true": {"type": "stone_depth", "offset": 1, "add_surface_depth": false, "secondary_depth_range": 0, "surface_type": "floor"},
          "then_run": {"type": "block", "result_state": "snow_block"}}},
        {"type": "condition", "if_true": {"type": "biome", "biome_is": "#minecraft:is_ocean"}, "then_run": {"type": "condition", "if_true": {"type": "stone_depth", "offset": 0, "add_surface_depth": true, "secondary_depth_range": 3, "surface_type": "floor"},
          "then_run": {"type": "block", "result_state": {"id": "minecraft:oak_slab", "properties": {"type": "bottom", "waterlogged": "true"}}}}},
        {"type": "condition", "if_true": {"type": "not", "invert": {"type": "not", "invert": {"type": "steep"}}}, "then_run": {"type": "condition", "if_true": {"type": "stone_depth", "offset": 0, "add_surface_depth": false, "secondary_depth_range": 0, "surface_type": "floor"},
          "then_run": {"type": "block", "result_state": "lava"}}},
        {"type": "condition", "if_true": {"type": "stone_depth", "offset": 0, "add_surface_depth": true, "secondary_depth_range": 9, "surface_type": "ceiling"},
          "then_run": {"type": "condition", "if_true": {"type": "noise_threshold", "noise": "surface", "min_threshold": -9.0, "max_threshold": 0.0},
            "then_run": {"type": "block", "result_state": "cave_air"}}},
        {"type": "condition", "if_true": {"type": "water", "offset": -3, "surface_depth_multiplier": 1, "add_stone_depth": false}, "then_run": {"type": "condition", "if_true": {"type": "stone_depth", "offset": 0, "add_surface_depth": false, "secondary_depth_range": 0, "surface_type": "floor"},
          "then_run": {"type": "block", "result_state": "grass_block"}}},
        {"type": "condition", "if_true": {"type": "not", "invert": {"type": "water", "offset": 2, "surface_depth_multiplier": -2, "add_stone_depth": false}}, "then_run": {"type": "block", "result_state": "water"}},
        {"type": "condition", "if_true": {"type": "stone_depth", "offset": 2, "add_surface_depth": true, "secondary_depth_range": 25, "surface_type": "floor"}, "then_run": {"type": "block", "result_state": "dirt"}},
        "overworld/iron_ore_vein",
        {"type": "condition", "if_true": {"type": "y_above", "anchor": {"relative_to_sea_level": -40}, "surface_depth_multiplier": 3, "add_stone_depth": true}, "then_run": {"type": "bandlands"}},
        "overworld/copper_ore_vein",
        {"type": "condition", "if_true": {"type": "not", "invert": {"type": "above_preliminary_surface"}}, "then_run": {"type": "condition", "if_true": {"type": "not", "invert": {"type": "hole"}},
          "then_run": {"type": "block", "result_state": {"id": "minecraft:deepslate", "properties": {"axis": "x"}}}}}
      ]}""";

  static void world(String[] name, long seed, int count, boolean odd) throws Throwable {
    var d = Game.Dimension.of(name[0], name[1], name[2], seed);
    if (odd) {
      name = new String[] {name[0], name[1], "odd rules"};
      d = d.ruled(JsonParser.parseString(ODD), seed);
    }
    var g = new Ground(d, seed);
    JsonObject document = Game.document(d);
    if (odd) {
      JsonObject own = oddCarvers(Arrays.stream(SEEDS).boxed().toList().indexOf(seed));
      document.add("carver", own);
      g.carvers = new ArrayList<>();
      for (var e : own.entrySet()) g.carvers.add(WorldCarver.DIRECT_CODEC.parse(JsonOps.INSTANCE, e.getValue()).getOrThrow());
    }
    Engine engine = Proof.engine;
    long program = engine.compile(document.toString(), seed), worker = engine.worker(program);
    BlockState[] states = states(engine.states(program));
    Random r = new Random(seed ^ Arrays.hashCode(name) * 31L);
    long bad = 0, badMarks = 0, badHeights = 0, carved = 0;
    String first = "";
    var v0 = d.volume(0, 0);
    int ny = v0.sizeY(), low = v0.minBlockY();
    try (Arena arena = Arena.ofConfined()) {
      var facts = facts(states, arena);
      var got = arena.allocate(v0.size(), 64);
      var ids = arena.allocate(72L * g.rows(), 64);
      var shape = arena.allocate(4L * v0.size(), 64);
      var maps = arena.allocate(2048, 64);
      byte[] plain = new byte[v0.size()];
      for (int i = 0; i < count; i++) {
        int[] at = Proof.place(r, i);
        int cx = at[0], cz = at[1];
        MemorySegment beard = MemorySegment.NULL;
        Beardifier buildings = null;
        if (i % 7 == 6) {
          var v = d.volume(cx, cz);
          buildings = Game.buildings(r, v);
          var values = DensityBuffer.createUnpooled(v.size());
          buildings.sampleVolume(SamplerContext.EMPTY_UNCACHED, values, v);
          MemorySegment.copy(values.asArrayUnsafe(), 0, shape, ValueLayout.JAVA_FLOAT, 0, v.size());
          beard = shape;
        }
        var cells = g.cells(cx, cz, i % 3, r);
        g.write(cells, cx, cz, ids);
        for (boolean carve : new boolean[] {false, true}) {
          var want = g.chunk(cx, cz, buildings, cells, carve);
          engine.blocks(worker, cx, cz, beard, got);
          if (!engine.surface(worker, cx, cz, ids, g.hash, facts, carve, got, maps)) {
            bad++;
            first += " [chunk " + cx + " " + cz + " refused]";
            continue;
          }
          Set<Long> flowing = new HashSet<>();
          var lists = want.getPostProcessing();
          for (int s = 0; s < lists.length; s++) {
            if (lists[s] != null) for (short p : lists[s]) flowing.add((long) (d.heights.getMinY() + s * 16 + (p >> 4 & 15)) << 8 | (p & 15) << 4 | p >> 8 & 15);
          }
          int here = 0;
          for (int k = 0; k < v0.size(); k++) {
            int x = k / ny / 16, z = k / ny % 16, y = low + k % ny, code = got.get(ValueLayout.JAVA_BYTE, k) & 255;
            BlockState a = want.getSections()[want.getSectionIndex(y)].getBlockState(x, y & 15, z), b = (code & 127) < states.length ? states[code & 127] : null;
            blocks++;
            if (a != b && bad++ < 3) first += String.format(" [%s chunk %d %d block %d %d %d: game %s engine %s]", carve ? "carved" : "rules", cx, cz, x, y, z, a, b == null ? "code " + code : b);
            if (!carve) plain[k] = (byte) code;
            else if (plain[k] != (byte) code) carved++;
            boolean mark = (code & FLOWS) != 0, wanted = flowing.contains((long) y << 8 | x << 4 | z);
            if (wanted) here++;
            if (mark != wanted && badMarks++ == 0) first += String.format(" [%s chunk %d %d mark %d %d %d: game %s engine %s, %s]", carve ? "carved" : "rules", cx, cz, x, y, z, wanted, mark, a);
            if (carve) met.merge(a.getBlock().getDescriptionId().replace("block.minecraft.", ""), 1L, Long::sum);
          }
          if (here != flowing.size()) badMarks++;
          marks += flowing.size();
          for (int m = 0; m < MAPS.length; m++) {
            var map = want.getOrCreateHeightmapUnprimed(MAPS[m]);
            for (int c = 0; c < 256; c++) {
              int a = map.getFirstAvailable(c >> 4, c & 15), h = maps.getAtIndex(ValueLayout.JAVA_SHORT, m * 256 + c) & 0xffff, b = h == 0 ? d.heights.getMinY() : low + h;
              heights++;
              if (a != b && badHeights++ == 0) first += String.format(" [%s chunk %d %d %s %d: game %d engine %d]", carve ? "carved" : "rules", cx, cz, MAPS[m], c, a, b);
            }
          }
        }
        chunks++;
      }
    }
    engine.close(program, worker);
    wrong += bad + badMarks + badHeights;
    Proof.OUT.printf("%-12s %-10s %-16s seed %20d: %d chunks, %d wrong blocks, %d wrong flow marks, %d wrong heights | carvers changed %d blocks%s%n",
        name[0], name[1], name[2] == null ? "" : name[2], seed, count, bad, badMarks, badHeights, carved, first);
  }
}
