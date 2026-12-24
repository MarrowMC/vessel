import java.lang.foreign.*;
import java.lang.reflect.Field;
import java.nio.file.*;
import java.util.*;
import net.minecraft.core.*;
import net.minecraft.core.registries.Registries;
import net.minecraft.server.level.*;
import net.minecraft.util.RandomSource;
import net.minecraft.world.level.chunk.status.ChunkStatus;
import net.minecraft.world.level.levelgen.*;
import net.minecraft.world.level.levelgen.placement.*;

/**
 * Lets a real server decorate chunks and does every feature the engine knows a second time, on a copy of the
 * blocks around. After each run of such features all 3 x 3 chunks must be equal: blocks, height maps, and what
 * the game wants to do later. Then every known feature of the data pack again, alone, in made-up {@link Soil}.
 *
 *   FeatureProof LIBRARY SIDE SEED [DIMENSION [PART]]   with {@code -javaagent:watch.jar}, in the working directory
 *
 * PART is one of sets, angles, plants, server and made-up, or a pattern for the names of features to try in made-up ground.
 * Ends with 0 only if nothing differs. With {@code -Denough=true} made-up ground ends with the first chunk that does,
 * with {@code -Dfar=true} it lies near the edge of the world.
 */
public final class FeatureProof implements Hook.Listener {
  private final FeatureEngine engine;
  private final Mirror mirror;
  private final Map<PlacedFeature, int[]> where = new IdentityHashMap<>();
  private final String[] names;
  private final Field levelOfPlacer = field(FeaturePlacer.class, "level");
  private final Set<String> since = new LinkedHashSet<>();
  private int mine = -1;
  private long started;
  long runs, copies, unsure;
  /** Biomes with a feature that is refused. */
  private final List<Holder<net.minecraft.world.level.biome.Biome>> incomplete = new ArrayList<>();
  /** For each known feature: runs, nanoseconds of the engine and of the game. */
  final long[][] times;

  static Field field(Class<?> c, String name) throws NoSuchFieldException {
    var f = c.getDeclaredField(name);
    f.setAccessible(true);
    return f;
  }

  private static String name(ServerLevel level, PlacedFeature p) {
    return level.registryAccess().lookupOrThrow(Registries.PLACED_FEATURE).getResourceKey(p).map(k -> k.identifier().getPath()).orElse("inline");
  }

  FeatureProof(FeatureEngine engine, LightTable table, ServerLevel level) throws Throwable {
    this.engine = engine;
    mirror = new Mirror(engine, table, level, false);
    List<String> all = new ArrayList<>();
    Map<String, Set<String>> refused = new TreeMap<>();
    int many = 0;
    for (int s = 0; s < engine.steps.size(); s++) {
      for (int i = 0; i < engine.steps.get(s).size(); i++) {
        var p = engine.steps.get(s).get(i);
        String why = engine.refusal(s, i);
        many++;
        if (why.isEmpty()) {
          where.put(p, new int[] {s, i, all.size()});
          all.add(name(level, p));
        } else {
          refused.computeIfAbsent(why, k -> new TreeSet<>()).add(name(level, p));
        }
      }
    }
    names = all.toArray(String[]::new);
    times = new long[names.length][3];
    System.out.printf("FEATURES %s: %d of %d placed features known%n", level.dimension().identifier().getPath(), names.length, many);
    refused.forEach((why, which) -> System.out.printf("  refused, %s: %s%n", why, which));
    // A chunk is native only if everything in its biomes is.
    var generator = level.getChunkSource().getGenerator();
    Set<String> complete = new TreeSet<>();
    Map<String, Set<String>> missing = new TreeMap<>();
    for (var b : engine.biomes.keySet()) {
      Set<String> why = new TreeSet<>();
      for (int s = 0; s < engine.steps.size(); s++) {
        for (int i = 0; i < engine.steps.get(s).size(); i++) {
          if (generator.getBiomeGenerationSettings(b).hasFeature(engine.steps.get(s).get(i))) why.add(engine.refusal(s, i));
        }
      }
      why.remove("");
      String biome = b.unwrapKey().orElseThrow().identifier().getPath();
      if (why.isEmpty()) complete.add(biome);
      else {
        missing.put(biome, why);
        incomplete.add(b);
      }
    }
    System.out.printf("  complete biomes: %d of %d: %s%n", complete.size(), engine.biomes.size(), complete);
    missing.forEach((biome, why) -> System.out.printf("  %s lacks %s%n", biome, String.join(", ", why).replace("feature ", "")));
  }

  @Override
  public void before(FeaturePlacer placer, PlacedFeature feature, RandomSource random, BlockPos origin) {
    int[] at = where.get(feature);
    mine = -1;
    if (at == null) {
      other();
      return;
    }
    try {
      if (mirror.live == null) {
        mirror.load((WorldGenRegion) levelOfPlacer.get(placer));
        copies++;
      }
      long t = System.nanoTime();
      boolean sure = engine.place(at[0], at[1], mirror.live.getCenter().x(), mirror.live.getCenter().z(), spare(random));
      times[at[2]][1] += System.nanoTime() - t;
      if (!sure) {
        // Whoever uses the engine lets the game do such a chunk, so the engine must have left it as it was.
        unsure++;
        mirror.compare(names[at[2]] + ", given back");
        since.clear();
        return;
      }
    } catch (Throwable t) {
      t.printStackTrace();
      Runtime.getRuntime().halt(1);
    }
    since.add(names[at[2]]);
    runs++;
    mine = at[2];
    started = System.nanoTime();
  }

  private static Field gaussian, has, value;

  /** The normal number that the game's stream has left for the next feature, or not a number. */
  static double spare(RandomSource random) throws ReflectiveOperationException {
    if (gaussian == null) {
      gaussian = field(LegacyRandomSource.class, "gaussianSource");
      has = field(MarsagliaPolarGaussian.class, "haveNextNextGaussian");
      value = field(MarsagliaPolarGaussian.class, "nextNextGaussian");
    }
    var g = gaussian.get(random);
    return has.getBoolean(g) ? value.getDouble(g) : Double.NaN;
  }

  @Override
  public void after() {
    if (mine < 0) return;
    times[mine][0]++;
    times[mine][2] += System.nanoTime() - started;
    mine = -1;
  }

  /** Compares and forgets the copy. */
  @Override
  public void other() {
    if (mirror.live == null) return;
    try {
      mirror.compare(since);
    } catch (Throwable t) {
      t.printStackTrace();
      Runtime.getRuntime().halt(1);
    }
    since.clear();
  }

  // ---- made-up ground ----

  /**
   * Every known feature of the data pack in every kind of ground. Biome and rarity are taken away and the game tries
   * eight times as often, so that more happens. Tells how many blocks each feature changed, so that nobody takes silence for a proof.
   */
  private static long madeUp(Rig rig, Path library, LightTable table, ServerLevel level, int side, String only) throws Throwable {
    List<PlacedFeature> all = new ArrayList<>();
    List<String> names = new ArrayList<>();
    level.registryAccess().lookupOrThrow(Registries.PLACED_FEATURE).listElements().sorted(Comparator.comparing(e -> e.key().identifier().toString())).forEach(e -> {
      String name = e.key().identifier().getPath();
      if (only != null && !name.matches(only)) return;
      var steps = new ArrayList<>(e.value().placement().stream().filter(m -> !(m instanceof BiomeFilter) && !(m instanceof RarityFilter)).toList());
      // What other features or structures place has no place of its own, so it gets one on the ground.
      if (steps.stream().noneMatch(m -> m instanceof InSquarePlacement)) steps.addAll(0, List.of(InSquarePlacement.spread(), HeightmapPlacement.onHeightmap(Heightmap.Types.MOTION_BLOCKING)));
      steps.addFirst(CountPlacement.of(8));
      all.add(new PlacedFeature(e.value().feature(), steps));
      names.add(name);
    });
    // The data pack never puts a plant of two blocks that can hold water into water of two blocks.
    if (only == null || "deep_dripleaf".matches(only)) {
      var plant = net.minecraft.world.level.levelgen.feature.stateproviders.BlockStateProvider.of(net.minecraft.world.level.block.Blocks.SMALL_DRIPLEAF.defaultBlockState().setValue(net.minecraft.world.level.block.state.properties.BlockStateProperties.WATERLOGGED, true));
      all.add(new PlacedFeature(Holder.direct(new net.minecraft.world.level.levelgen.feature.SimpleBlockFeature(plant)), List.of(CountPlacement.of(64), InSquarePlacement.spread(), HeightmapPlacement.onHeightmap(Heightmap.Types.OCEAN_FLOOR))));
      names.add("deep_dripleaf");
    }
    // And the only root system that wants level ground has a template on top: here it gets an azalea.
    if (only == null || "level_roots".matches(only)) {
      var ops = level.registryAccess().createSerializationContext(com.mojang.serialization.JsonOps.INSTANCE);
      var spring = level.registryAccess().lookupOrThrow(Registries.PLACED_FEATURE).listElements().filter(e -> e.key().identifier().getPath().equals("rooted_sulfur_spring")).findFirst().orElseThrow().value();
      var o = PlacedFeature.DIRECT_CODEC.encodeStart(ops, new PlacedFeature(Holder.direct(spring.feature().value()), spring.placement().stream().filter(m -> !(m instanceof BiomeFilter)).toList())).getOrThrow().getAsJsonObject();
      o.getAsJsonObject("feature").add("feature", com.google.gson.JsonParser.parseString("{\"feature\": \"minecraft:azalea_tree\", \"placement\": []}"));
      var placed = PlacedFeature.DIRECT_CODEC.parse(ops, o).getOrThrow();
      var steps = new ArrayList<>(placed.placement());
      steps.addFirst(CountPlacement.of(64));
      all.add(new PlacedFeature(placed.feature(), steps));
      names.add("level_roots");
    }
    var engine = new FeatureEngine(library, table, level, all, List.of());
    var mirror = new Mirror(engine, table, level, false);
    // Land, far apart.
    var chunks = new ArrayList<net.minecraft.world.level.ChunkPos>();
    var far = new Random(5);
    for (int i = 0; i < side * side; i++) chunks.add(Boolean.getBoolean("far") ? new net.minecraft.world.level.ChunkPos(farOut(far), farOut(far)) : new net.minecraft.world.level.ChunkPos(7000 + 40 * i, 7000));
    var replay = new Replay(rig, level, chunks);
    var generator = level.getChunkSource().getGenerator();
    List<Integer> known = new ArrayList<>();
    for (int i = 0; i < all.size(); i++) if (engine.refusal(0, i).isEmpty()) known.add(i);
    long[] runs = new long[all.size()], did = new long[all.size()], unsure = new long[all.size()], bad = new long[all.size()];
    var r = new Random(9);
    long total = 0, wrong = 0;
    for (var ground : Soil.values()) {
      for (var p : chunks) {
        WorldGenRegion region = null;
        if (mirror.wrong > 0 && Boolean.getBoolean("enough")) break;
        Collections.shuffle(known, r);
        for (int i : known) {
          if (region == null) {
            region = replay.region(p);
            ground.lay(region, r);
            mirror.load(region);
          }
          var random = new WorldgenRandom(new XoroshiroRandomSource(0));
          random.setFeatureSeed(random.setDecorationSeed(level.getSeed(), p.getMinBlockX(), p.getMinBlockZ()), i, 0);
          boolean sure = engine.place(0, i, p.x(), p.z(), Double.NaN);
          total++;
          if (!sure) {
            unsure[i]++;
            // Nothing may have changed, neither here nor in the game.
            if (mirror.compare(names.get(i) + ", given back, in " + ground)) mirror.live = region;
            else region = null;
            continue;
          }
          boolean placed = new FeaturePlacer(region, generator).place(all.get(i), random, new BlockPos(p.getMinBlockX(), level.getMinY(), p.getMinBlockZ()));
          runs[i]++;
          if (placed) did[i]++;
          if (!mirror.compare(names.get(i) + " in " + ground)) {
            bad[i]++;
            region = null;
          } else {
            mirror.live = region;
          }
        }
      }
    }
    wrong += mirror.wrong;
    System.out.printf("FEATURES made-up ground: %d of %d placed features %d times, %d blocks compared, %d things for later, %d wrong%n", known.size(), all.size(), total, mirror.compared, mirror.later, mirror.wrong);
    for (int i : known.stream().sorted().toList()) {
      if (did[i] == 0 || unsure[i] > 0 || bad[i] > 0) System.out.printf("  %-40s %4d runs, placed in %4d, not sure in %3d, wrong in %3d%n", names.get(i), runs[i], did[i], unsure[i], bad[i]);
    }
    return wrong;
  }

  /** A chunk 8 to 29 million blocks out: a float holds only every second or fourth block there. */
  private static int farOut(Random r) {
    return (500_000 + r.nextInt(1_300_000)) * (r.nextBoolean() ? 1 : -1);
  }

  // ---- the order of sets ----

  /** Sets of blocks as patches and trees fill them, many of them so that single buckets get crowded. */
  static long sets(Path library) throws Throwable {
    var order = Linker.nativeLinker().downcallHandle(SymbolLookup.libraryLookup(library, Arena.global()).findOrThrow("vessel_terrain_set_order"),
        FunctionDescriptor.of(ValueLayout.JAVA_INT, ValueLayout.ADDRESS, ValueLayout.JAVA_LONG, ValueLayout.ADDRESS, ValueLayout.JAVA_LONG));
    var r = new Random(4);
    long bad = 0, unsure = 0;
    int many = 400_000;
    try (Arena arena = Arena.ofConfined()) {
      var at = arena.allocate(12L * 4096, 4);
      var out = arena.allocate(4L * 4096, 4);
      for (int t = 0; t < many; t++) {
        // Blocks whose x and z add up to the same number share a bucket of a small table.
        int wide = 1 + r.nextInt(12), long_ = 1 + r.nextInt(12), high = 1 + r.nextInt(t % 4 == 0 ? 32 : 4), x = r.nextInt(60_000_000) - 30_000_000, y = r.nextInt(300) - 64, z = r.nextInt(60_000_000) - 30_000_000;
        double share = r.nextDouble();
        boolean slant = t % 3 == 0;
        var all = new LinkedHashSet<BlockPos>();
        for (int i = -wide; i <= wide; i++) for (int k = -long_; k <= long_; k++) for (int n = t % 4 == 0 ? 3 : 1; n > 0; n--) {
          if (r.nextDouble() < (slant && Math.abs(i + k) > 1 ? share / 8 : share) && all.size() < 4096) all.add(new BlockPos(x + i, y + r.nextInt(high), z + k));
        }
        var list = List.copyOf(all);
        for (int i = 0; i < list.size(); i++) {
          at.setAtIndex(ValueLayout.JAVA_INT, 3L * i, list.get(i).getX());
          at.setAtIndex(ValueLayout.JAVA_INT, 3L * i + 1, list.get(i).getY());
          at.setAtIndex(ValueLayout.JAVA_INT, 3L * i + 2, list.get(i).getZ());
        }
        if ((int) order.invokeExact(at, 3L * list.size(), out, (long) list.size()) == 0) {
          unsure++;
          continue;
        }
        // Java adds them one by one, as the game does; a set made from a whole list would begin with a larger table.
        var set = new HashSet<BlockPos>();
        set.addAll(all);
        int i = 0;
        boolean same = true;
        for (var p : set) same &= list.get(out.getAtIndex(ValueLayout.JAVA_INT, i++)).equals(p);
        if (!same) bad++;
      }
    }
    System.out.printf("FEATURES the order of %d sets: %d not certain, %d wrong%n", many, unsure, bad);
    return bad;
  }

  // ---- angles ----

  private static final int ORE_ANGLES = 1 << 24, ANGLES = ORE_ANGLES + (1 << 23);
  private static final String[] CURVES = {"sine", "cosine", "logarithm", "power 4/3", "power 2/3"};

  static long angles(Path library) throws Throwable {
    Linker linker = Linker.nativeLinker();
    SymbolLookup symbols = SymbolLookup.libraryLookup(library, Arena.global());
    var curves = linker.downcallHandle(symbols.findOrThrow("vessel_terrain_curves"), FunctionDescriptor.ofVoid(ValueLayout.ADDRESS, ValueLayout.JAVA_LONG, ValueLayout.ADDRESS, ValueLayout.JAVA_LONG));
    var sines = linker.downcallHandle(symbols.findOrThrow("vessel_terrain_sines"), FunctionDescriptor.ofVoid(ValueLayout.ADDRESS, ValueLayout.JAVA_LONG));
    long[] bad = new long[6];
    long other = 0;
    try (Arena arena = Arena.ofConfined()) {
      int n = 1 << 16;
      var at = arena.allocate(8L * n, 8);
      var out = arena.allocate(8L * 5 * n, 8);
      var r = new Random(8);
      // First every angle an ore can draw, then angles of icebergs and crevasses, which may be negative.
      for (int first = 0; first < ANGLES; first += n) {
        for (int i = 0; i < n; i++) {
          double x = first < ORE_ANGLES ? (first + i) * 5.9604645E-8F * (float) Math.PI : i % 2 == 0 ? r.nextDouble() * 2 * Math.PI + Math.PI / 2 : (r.nextFloat() - 0.5F) * 60;
          at.setAtIndex(ValueLayout.JAVA_DOUBLE, i, x);
        }
        curves.invokeExact(at, (long) n, out, 5L * n);
        for (int i = 0; i < n; i++) {
          double x = at.getAtIndex(ValueLayout.JAVA_DOUBLE, i), a = Math.abs(x);
          double[] want = {StrictMath.sin(x), StrictMath.cos(x), StrictMath.log(a), StrictMath.pow(a, 1.3333333333333333), StrictMath.pow(a, 0.6666666666666666)};
          for (int k = 0; k < want.length; k++) {
            // Nobody asks for the logarithm of 0.
            if (a == 0 && k == 2) continue;
            if (Double.doubleToRawLongBits(want[k]) == Double.doubleToRawLongBits(out.getAtIndex(ValueLayout.JAVA_DOUBLE, 5L * i + k))) continue;
            if (bad[k]++ == 0) System.out.printf("  %s of %s: Java %s, engine %s%n", CURVES[k], x, want[k], out.getAtIndex(ValueLayout.JAVA_DOUBLE, 5L * i + k));
          }
          if (Math.sin(x) != want[0] || Math.cos(x) != want[1]) other++;
        }
      }
      var table = arena.allocate(4L * 65536, 4);
      sines.invokeExact(table, 65536L);
      for (int i = 0; i < 65536; i++) if (table.getAtIndex(ValueLayout.JAVA_FLOAT, i) != net.minecraft.util.Mth.sin(i / 10430.378350470453)) bad[5]++;
    }
    System.out.printf("FEATURES %d angles, %s and the table of sines: %s wrong against StrictMath; Math on this machine has another last bit for %d%n", ANGLES, String.join(", ", CURVES), Arrays.toString(bad), other);
    return Arrays.stream(bad).sum();
  }

  public static void main(String[] a) throws Throwable {
    Thread.currentThread().setUncaughtExceptionHandler((t, e) -> {
      e.printStackTrace();
      Runtime.getRuntime().halt(1);
    });
    Path library = Path.of(a[0]).toAbsolutePath();
    int side = Integer.parseInt(a[1]);
    String part = a.length > 4 ? a[4] : "all";
    boolean all = part.equals("all");
    var rig = new Rig(Path.of("").toAbsolutePath(), Long.parseLong(a[2]), 0);
    var table = new LightTable();
    long wrong = 0;
    if (all || part.equals("sets")) wrong += sets(library);
    if (all || part.equals("angles")) wrong += angles(library);
    if (all || part.equals("plants")) wrong += PlantProof.run(rig, library, table);
    for (String name : a.length > 3 ? new String[] {a[3]} : Rig.DIMENSIONS) {
      if (!all && !part.equals("server")) break;
      var level = rig.level(name);
      var proof = new FeatureProof(new FeatureEngine(library, table, level), table, level);
      Hook.listener = proof;
      // Several places, so that many biomes are met.
      var r = new Random(3);
      for (int i = 0; i < 4; i++) rig.stage(level, Rig.square(r.nextInt(6000) - 3000, r.nextInt(6000) - 3000, side), ChunkStatus.FEATURES);
      // No whole region of these can be proven, so what is known of them is tried here.
      for (var b : proof.incomplete) {
        var found = level.findClosestBiome3d(b::equals, new net.minecraft.core.BlockPos(8000, 40, 8000), 30000, 64, 32);
        if (found != null) rig.stage(level, Rig.square((found.getFirst().getX() >> 4) - side / 2, (found.getFirst().getZ() >> 4) - side / 2, side), ChunkStatus.FEATURES);
      }
      Hook.listener = null;
      wrong += proof.mirror.wrong;
      long mine = 0, game = 0;
      for (long[] t : proof.times) {
        mine += t[1];
        game += t[2];
      }
      System.out.printf("FEATURES %s: %d placed features in %d copies of 3 x 3 chunks, %d blocks and %d things for later compared, %d not sure, %d wrong; per chunk engine %.1f us, game %.1f us%n",
          name, proof.runs, proof.copies, proof.mirror.compared, proof.mirror.later, proof.unsure, proof.mirror.wrong, mine / 4e3 / side / side, game / 4e3 / side / side);
      var order = new ArrayList<Integer>();
      for (int i = 0; i < proof.names.length; i++) if (proof.times[i][0] > 0) order.add(i);
      order.sort(Comparator.comparingLong(i -> -proof.times[i][1]));
      for (int i : order.subList(0, Math.min(25, order.size()))) {
        System.out.printf("  %-40s %6d runs, engine %8.2f us, game %8.2f us per run%n", proof.names[i], proof.times[i][0], proof.times[i][1] / 1e3 / proof.times[i][0], proof.times[i][2] / 1e3 / proof.times[i][0]);
      }
    }
    if (!Set.of("sets", "angles", "plants", "server").contains(part)) wrong += madeUp(rig, library, table, rig.level(a.length > 3 ? a[3] : "overworld"), Math.max(2, side / 4), all || part.equals("made-up") ? null : part);
    System.out.printf("FEATURES in all, %d wrong%n", wrong);
    System.out.flush();
    Runtime.getRuntime().halt(wrong == 0 ? 0 : 1);
  }
}
