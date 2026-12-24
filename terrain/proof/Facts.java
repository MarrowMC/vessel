import com.google.gson.*;
import java.lang.reflect.*;
import java.util.*;
import java.util.function.ToIntFunction;
import net.minecraft.core.*;
import net.minecraft.core.registries.*;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.util.RandomSource;
import net.minecraft.world.entity.EntityType;
import net.minecraft.world.entity.boss.enderdragon.EndCrystal;
import net.minecraft.world.level.WorldGenLevel;
import net.minecraft.world.level.biome.*;
import net.minecraft.world.level.block.*;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.levelgen.*;
import net.minecraft.world.level.levelgen.densityfunction.*;
import net.minecraft.world.level.levelgen.feature.*;
import net.minecraft.world.level.levelgen.synth.*;

/**
 * What the game knows only in its code: lists, limits, noises and shapes that no data pack holds. They are read from
 * the running game when a level opens and travel in one part of the document, {@code facts}; the reader is {@code
 * src/facts.blood}. None of them is written down anywhere in Vessel.
 *
 * <p>A fact that is not where it was, or looks different, is left out with the reason under {@code missing}. The engine
 * then refuses what needs it, by name.
 */
final class Facts {
  private interface Look {
    JsonElement at() throws Exception;
  }

  private final JsonObject found = new JsonObject(), missing = new JsonObject();

  private Facts() {
    found.add("missing", missing);
    add("weather", Facts::weather);
  }

  private void add(String name, Look look) {
    try {
      found.add(name, look.at());
    } catch (Exception | LinkageError e) {
      Throwable why = e instanceof InvocationTargetException && e.getCause() != null ? e.getCause() : e;
      missing.addProperty(name, String.valueOf(why));
    }
  }

  /** For the terrain of a dimension. {@code biomes}: the numbers of the biomes in the document. */
  static JsonObject ofTerrain(BiomeSource source, RandomState random, List<Holder<Biome>> biomes) {
    var f = new Facts();
    f.add("land_around", Facts::landAround);
    f.add("bands", () -> bands(random));
    if (source instanceof TheEndBiomeSource) f.add("end_biomes", () -> endBiomes(source, biomes));
    return f.found;
  }

  /** For the features of a level. {@code number}: the numbers of block states in the document. */
  static JsonObject ofFeatures(ServerLevel level, ToIntFunction<BlockState> number) {
    var f = new Facts();
    f.add("delta_keeps", Facts::deltaKeeps);
    f.add("room_mobs", () -> new JsonPrimitive(roomMobs().size()));
    f.add("gateway", () -> Recorder.shape(level, number, new EndGatewayFeature(Optional.empty(), false)));
    f.add("platform", () -> Recorder.shape(level, number, new EndPlatformFeature()));
    f.add("spikes", () -> spikes(level, number));
    return f.found;
  }

  private static Object constant(Class<?> owner, String name) throws ReflectiveOperationException {
    Field f = owner.getDeclaredField(name);
    f.setAccessible(true);
    return f.get(null);
  }

  private static Object field(Object of, String name) throws ReflectiveOperationException {
    Field f = of.getClass().getDeclaredField(name);
    f.setAccessible(true);
    return f.get(of);
  }

  private static void check(boolean holds, String otherwise) {
    if (!holds) throw new IllegalStateException(otherwise);
  }

  // ---- terrain ----

  /** The chunks around an aquifer whose land counts for it, the nearest first, as x and z. */
  private static JsonElement landAround() throws Exception {
    var all = new JsonArray();
    for (int[] at : (int[][]) constant(Class.forName("net.minecraft.world.level.levelgen.Aquifer$NoiseBasedAquifer"), "SURFACE_SAMPLING_OFFSETS_IN_CHUNKS")) {
      check(at.length == 2, "a place with " + at.length + " numbers");
      all.add(at[0]);
      all.add(at[1]);
    }
    return all;
  }

  /** The coloured layers of the badlands of this world, from the bottom up. */
  private static JsonElement bands(RandomState random) throws Exception {
    var all = new JsonArray();
    for (var s : (BlockState[]) field(random.materialSystem(), "clayBands")) {
      check(s == s.getBlock().defaultBlockState(), "a layer of " + s);
      all.add(BuiltInRegistries.BLOCK.getKey(s.getBlock()).toString());
    }
    return all;
  }

  /** The noises of the weather, the same in every world. */
  private static JsonElement weather() throws Exception {
    var all = new JsonObject();
    all.add("height", layers((Noise) constant(Biome.class, "TEMPERATURE_NOISE")));
    all.add("patches", layers((Noise) constant(Biome.class, "FROZEN_TEMPERATURE_NOISE")));
    all.add("land", layers((Noise) constant(Biome.class, "BIOME_INFO_NOISE")));
    return all;
  }

  /** Each layer of a noise with its frequency, weight, and the order of its 256 gradients. */
  private static JsonArray layers(Noise noise) throws Exception {
    var all = new JsonArray();
    if (noise instanceof NoiseStack stack) {
      for (Object layer : (Object[]) field(stack, "layers")) {
        all.add(layer((Noise) field(layer, "noise"), (double) field(layer, "frequency"), (float) field(layer, "amplitude")));
      }
    } else {
      all.add(layer(noise, 1, 1));
    }
    return all;
  }

  private static JsonObject layer(Noise noise, double frequency, float weight) throws Exception {
    check(noise instanceof SimplexNoise, "a layer of " + noise.getClass());
    Field f = GradientNoise.class.getDeclaredField("perms");
    f.setAccessible(true);
    byte[] order = (byte[]) f.get(noise);
    check(order.length >= 256, "a noise with " + order.length + " gradients");
    var o = new JsonObject();
    o.addProperty("frequency", frequency);
    o.addProperty("weight", weight);
    var all = new JsonArray();
    for (int i = 0; i < 256; i++) all.add(order[i] & 255);
    o.add("order", all);
    return o;
  }

  /**
   * How the End picks a biome, found by asking: up to which squared distance from the middle, in chunks, there is
   * only one biome, and further out from which density on there is which.
   */
  private static JsonElement endBiomes(BiomeSource source, List<Holder<Biome>> biomes) {
    float[] density = {0};
    var same = new DensitySampler() {
      @Override
      public void sampleVolume(SamplerContext context, DensityBuffer out, DensityVolume volume) {
        DensitySampler.sampleVolumeNaive(context, out, volume, this);
      }

      @Override
      public float sampleValue(SamplerContext context, int x, int y, int z) {
        return density[0];
      }
    };
    var bound = new DensitySampler.Bound(same, SamplerContext.EMPTY_UNCACHED);
    var resolver = source.createResolver(new Climate.Sampler(bound, bound, bound, bound, bound, bound));
    int side = 100;
    var middle = resolver.getNoiseBiome(0, 0, 0);
    // Only one density gives the biome of the middle nowhere else, so look with several.
    float[] some = {-1, -0.5F, -0.1F, 0, 0.1F, 0.5F, 1};
    long near = 0, far = Long.MAX_VALUE;
    for (int x = 0; x <= side; x++) {
      for (int z = 0; z <= side; z++) {
        boolean only = true;
        for (float d : some) {
          density[0] = d;
          only &= resolver.getNoiseBiome(x * 4, 0, -z * 4).equals(middle);
        }
        long square = (long) x * x + (long) z * z;
        if (only) near = Math.max(near, square);
        else far = Math.min(far, square);
      }
    }
    check(near < far && far <= (long) side * side, "the middle of the End is no circle");
    var from = new JsonArray();
    var which = new JsonArray();
    int steps = 1 << 14;
    Holder<Biome> last = null;
    float before = 0;
    for (int i = -steps; i <= steps; i++) {
      float d = 4F * i / steps;
      density[0] = d;
      var here = resolver.getNoiseBiome(side * 4, 0, 0);
      if (!here.equals(last)) {
        if (last != null) from.add(edge(density, before, d, () -> resolver.getNoiseBiome(side * 4, 0, 0), last));
        check(biomes.contains(here), here + " is not a biome of the dimension");
        which.add(biomes.indexOf(here));
        last = here;
      }
      before = d;
    }
    check(biomes.contains(middle), middle + " is not a biome of the dimension");
    var all = new JsonObject();
    all.addProperty("middle", biomes.indexOf(middle));
    all.addProperty("near", near);
    all.add("from", from);
    all.add("biomes", which);
    return all;
  }

  /** The lowest density in {@code lo..hi} that no longer gives {@code old}. */
  private static float edge(float[] density, float lo, float hi, java.util.function.Supplier<Holder<Biome>> ask, Holder<Biome> old) {
    while (Math.nextUp(lo) < hi) {
      float half = lo + (hi - lo) / 2;
      if (half == lo || half == hi) half = Math.nextUp(lo);
      density[0] = half;
      if (ask.get().equals(old)) lo = half;
      else hi = half;
    }
    return hi;
  }

  // ---- features ----

  /** What pools of basalt deltas never replace. */
  private static JsonElement deltaKeeps() throws Exception {
    var all = new JsonArray();
    for (Object b : (Iterable<?>) constant(DeltaFeature.class, "CANNOT_REPLACE")) all.add(BuiltInRegistries.BLOCK.getKey((Block) b).toString());
    return all;
  }

  /** The mobs of monster rooms. The engine draws a place in this list. */
  static List<String> roomMobs() throws Exception {
    List<String> all = new ArrayList<>();
    for (var t : (EntityType<?>[]) constant(MonsterRoomFeature.class, "MOBS")) all.add(BuiltInRegistries.ENTITY_TYPE.getKey(t).toString());
    return all;
  }

  /** The spikes of the level and those that its data packs ask for, each as the game builds it. */
  private static JsonElement spikes(ServerLevel level, ToIntFunction<BlockState> number) throws Exception {
    List<EndSpikeFeature.EndSpike> own = EndSpikeFeature.getSpikesForLevel(level), more = new ArrayList<>();
    level.registryAccess().lookupOrThrow(Registries.FEATURE).listElements().forEach(f -> {
      if (f.value() instanceof EndSpikeFeature e) more.addAll(e.spikes());
    });
    var all = new JsonObject();
    for (var part : Map.of("own", own, "asked", more).entrySet()) {
      var list = new JsonArray();
      for (var s : part.getValue()) {
        var o = Recorder.spike(level, number, s);
        o.addProperty("centerX", s.getCenterX());
        o.addProperty("centerZ", s.getCenterZ());
        o.addProperty("radius", s.getRadius());
        o.addProperty("height", s.getHeight());
        o.addProperty("guarded", s.isGuarded());
        list.add(o);
      }
      all.add(part.getKey(), list);
    }
    return all;
  }

  /** A level that only writes down what is built in it. */
  private static final class Recorder implements InvocationHandler {
    private final ServerLevel level;
    private final BlockState ground;
    private final Map<BlockPos, BlockState> set = new LinkedHashMap<>();
    private final List<EndCrystal> crystals = new ArrayList<>();
    private final WorldGenLevel proxy = (WorldGenLevel) Proxy.newProxyInstance(Facts.class.getClassLoader(), new Class<?>[] {WorldGenLevel.class}, this);

    /** {@code ground}: what is everywhere before something is built. */
    private Recorder(ServerLevel level, BlockState ground) {
      this.level = level;
      this.ground = ground;
    }

    @Override
    public Object invoke(Object self, Method m, Object[] a) throws Throwable {
      switch (m.getName()) {
        case "getLevel": return level;
        case "getSeed": return level.getSeed();
        case "getMinY": return level.getMinY();
        case "getHeight": if (m.getParameterCount() == 0) return level.getHeight(); break;
        case "getBlockState": return state((BlockPos) a[0]);
        case "getFluidState": return state((BlockPos) a[0]).getFluidState();
        case "getBlockEntity": if (m.getParameterCount() == 1) return null; break;
        case "setBlock":
          set.put(((BlockPos) a[0]).immutable(), (BlockState) a[1]);
          return true;
        case "addFreshEntity":
          check(a[0] instanceof EndCrystal, "built with " + a[0]);
          crystals.add((EndCrystal) a[0]);
          return true;
        default:
      }
      if (m.isDefault()) return InvocationHandler.invokeDefault(self, m, a);
      throw new UnsupportedOperationException("building asks for " + m.getName());
    }

    private BlockState state(BlockPos at) {
      return set.getOrDefault(at, ground);
    }

    /** Lets the game build in air and in stone. What it leaves must be the same in both. */
    private static Recorder build(ServerLevel level, Feature feature, BlockPos at) {
      var air = new Recorder(level, Blocks.AIR.defaultBlockState());
      var stone = new Recorder(level, Blocks.STONE.defaultBlockState());
      for (var r : List.of(air, stone)) check(feature.place(r.proxy, level.getChunkSource().getGenerator(), RandomSource.create(1), at), "nothing was built");
      var places = new LinkedHashSet<>(air.set.keySet());
      places.addAll(stone.set.keySet());
      for (var p : places) {
        check(air.state(p) == stone.state(p), "what is built at " + p.subtract(at) + " depends on what was there");
        air.set.putIfAbsent(p, air.state(p));
      }
      return air;
    }

    /** Runs of equal blocks upwards in the order in which they were built: x, y, z, how many, and the state. */
    private JsonArray runs(BlockPos from, ToIntFunction<BlockState> number) {
      var all = new JsonArray();
      BlockPos next = null;
      BlockState last = null;
      int count = 0, at = 0;
      for (var e : set.entrySet()) {
        if (count > 0 && e.getKey().equals(next) && e.getValue() == last) {
          all.set(at + 3, new JsonPrimitive(++count));
        } else {
          at = all.size();
          last = e.getValue();
          count = 1;
          for (int n : new int[] {e.getKey().getX() - from.getX(), e.getKey().getY() - from.getY(), e.getKey().getZ() - from.getZ(), 1, number.applyAsInt(last)}) all.add(n);
        }
        next = e.getKey().above();
      }
      return all;
    }

    /** What the game builds around a place, wherever that is. */
    static JsonElement shape(ServerLevel level, ToIntFunction<BlockState> number, Feature feature) {
      int y = level.getMinY() + level.getHeight() / 2;
      var here = new BlockPos(8, y, 8);
      var there = new BlockPos(-1003, y + 5, 2006);
      var runs = build(level, feature, here).runs(here, number);
      check(runs.equals(build(level, feature, there).runs(there, number)), "what is built depends on the place");
      return runs;
    }

    static JsonObject spike(ServerLevel level, ToIntFunction<BlockState> number, EndSpikeFeature.EndSpike s) {
      var middle = new BlockPos(s.getCenterX(), 0, s.getCenterZ());
      var made = build(level, new EndSpikeFeature(List.of(s), false, Optional.empty()), middle);
      check(made.crystals.size() == 1, made.crystals.size() + " crystals on a spike");
      var at = made.crystals.getFirst().position();
      check(at.x == s.getCenterX() + 0.5 && at.z == s.getCenterZ() + 0.5 && at.y == Math.floor(at.y), "a crystal beside the middle");
      var o = new JsonObject();
      o.add("blocks", made.runs(middle, number));
      o.addProperty("crystal", (int) at.y);
      return o;
    }
  }
}
