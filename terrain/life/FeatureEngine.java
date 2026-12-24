import com.google.gson.*;
import com.mojang.serialization.*;
import java.lang.foreign.*;
import java.lang.invoke.MethodHandle;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.*;
import java.util.function.*;
import java.util.stream.Stream;
import net.minecraft.core.*;
import net.minecraft.core.registries.Registries;
import net.minecraft.resources.ResourceKey;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.level.biome.*;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.chunk.ChunkGenerator;
import net.minecraft.world.level.levelgen.feature.*;
import net.minecraft.world.level.levelgen.feature.foliageplacers.CherryFoliagePlacer;
import net.minecraft.world.level.levelgen.feature.stateproviders.BlockStateProvider;
import net.minecraft.world.level.levelgen.placement.PlacedFeature;

/** The native placed features of one dimension and a world for them to stand in, for one thread. */
final class FeatureEngine {
  private static final ValueLayout.OfInt I = ValueLayout.JAVA_INT;
  private static final ValueLayout.OfLong J = ValueLayout.JAVA_LONG;
  private static final ValueLayout.OfDouble D = ValueLayout.JAVA_DOUBLE;
  private static final AddressLayout P = ValueLayout.ADDRESS;

  static final int REFUSED = 0, DONE = 1, STRAYED = 2;

  private final MethodHandle known, load, place, decorate, take, later, extras, survives, answers, close, trap, trapText;
  final long handle;
  /** The game's order: by step, then by place in the step. */
  final List<List<PlacedFeature>> steps = new ArrayList<>();
  final Map<Holder<Biome>, Integer> biomes = new HashMap<>();
  /** What the engine was told, for others that need the same features. */
  final byte[] document;

  FeatureEngine(Path library, LightTable table, ServerLevel level) throws Throwable {
    this(library, table, level, null, List.of());
  }

  /**
   * {@code instead}: placed features to know in place of those of the dimension, all in one step and in all biomes.
   * {@code plants}: states for {@link #survives}.
   */
  FeatureEngine(Path library, LightTable table, ServerLevel level, List<PlacedFeature> instead, List<BlockState> plants) throws Throwable {
    Linker linker = Linker.nativeLinker();
    SymbolLookup symbols = SymbolLookup.libraryLookup(library, Arena.global());
    var open = linker.downcallHandle(symbols.findOrThrow("vessel_terrain_features_open"), FunctionDescriptor.of(J, P, J, J, P, J));
    known = linker.downcallHandle(symbols.findOrThrow("vessel_terrain_features_known"), FunctionDescriptor.of(I, J, I, I, P, J));
    load = linker.downcallHandle(symbols.findOrThrow("vessel_terrain_features_load"), FunctionDescriptor.of(I, J, P, J, P, J, P, J, P, J, P, J));
    place = linker.downcallHandle(symbols.findOrThrow("vessel_terrain_features_place"), FunctionDescriptor.of(I, J, I, I, I, I, D));
    decorate = linker.downcallHandle(symbols.findOrThrow("vessel_terrain_features_decorate"), FunctionDescriptor.of(I, J, I, I, I, I));
    take = linker.downcallHandle(symbols.findOrThrow("vessel_terrain_features_take"), FunctionDescriptor.of(I, J, P, J, P, J));
    later = linker.downcallHandle(symbols.findOrThrow("vessel_terrain_features_later"), FunctionDescriptor.of(I, J, P, J));
    extras = linker.downcallHandle(symbols.findOrThrow("vessel_terrain_features_extras"), FunctionDescriptor.of(I, J, P, J));
    survives = linker.downcallHandle(symbols.findOrThrow("vessel_terrain_features_survives"), FunctionDescriptor.of(I, J, I, I, I, P, J, P, J));
    answers = linker.downcallHandle(symbols.findOrThrow("vessel_terrain_features_answers"), FunctionDescriptor.of(I, J, I, I, P, J, P, J));
    close = linker.downcallHandle(symbols.findOrThrow("vessel_terrain_features_close"), FunctionDescriptor.ofVoid(J));
    trap = linker.downcallHandle(symbols.findOrThrow("blood_cdylib_last_trap"), FunctionDescriptor.of(I));
    trapText = linker.downcallHandle(symbols.findOrThrow("blood_last_trap_msg"), FunctionDescriptor.of(P));
    try (Arena arena = Arena.ofConfined()) {
      var doc = document(level, table, instead);
      var living = new JsonArray();
      for (var s : plants) living.add(table.number(s));
      doc.add("survive", living);
      document = doc.toString().getBytes(StandardCharsets.UTF_8);
      var in = arena.allocateFrom(ValueLayout.JAVA_BYTE, document);
      var why = arena.allocate(512);
      handle = (long) open.invokeExact(in, (long) document.length, level.getSeed(), why, 512L);
      check();
      if (handle == 0) throw new IllegalStateException(why.getString(0));
    }
  }

  private void check() throws Throwable {
    if ((int) trap.invokeExact() == 0) return;
    MemorySegment text = (MemorySegment) trapText.invokeExact();
    throw new IllegalStateException(text.reinterpret(4096).getString(0));
  }

  /** Frees the engine's memory. What was read from the game stays. */
  void close() throws Throwable {
    close.invokeExact(handle);
    check();
  }

  /** Why the engine refuses a feature, or an empty text. */
  String refusal(int step, int index) throws Throwable {
    try (Arena arena = Arena.ofConfined()) {
      var why = arena.allocate(512);
      int r = (int) known.invokeExact(handle, step, index, why, 512L);
      check();
      return r == 1 ? "" : why.getString(0);
    }
  }

  /** Gives the engine a world, see {@code terrain.feature_abi.load}. */
  void load(MemorySegment frame, MemorySegment blocks, MemorySegment surface, MemorySegment floor, MemorySegment biomes) throws Throwable {
    int r = (int) load.invokeExact(handle, frame, frame.byteSize() / 4, blocks, blocks.byteSize() / 2, surface, surface.byteSize() / 2, floor, floor.byteSize() / 2, biomes, biomes.byteSize());
    check();
    if (r != 1) throw new IllegalStateException("loading returned " + r);
  }

  /** Places one feature. Returns false if the engine met something it does not know. */
  boolean place(int step, int index, int x, int z, double spare) throws Throwable {
    int r = (int) place.invokeExact(handle, step, index, x, z, spare);
    check();
    if (r < 0) throw new IllegalStateException("features returned " + r);
    return r == 1;
  }

  /** All features of a chunk: DONE, or why the game must do it, see {@code terrain.feature_abi.decorate}. */
  int decorate(int x, int z) throws Throwable {
    int r = (int) decorate.invokeExact(handle, x, z, 0, steps.size());
    check();
    if (r < 0) throw new IllegalStateException("features returned " + r);
    return r;
  }

  /** Copies blocks and height maps out, see {@code terrain.feature_abi.take}. */
  void take(MemorySegment blocks, MemorySegment tops) throws Throwable {
    int r = (int) take.invokeExact(handle, blocks, blocks.byteSize() / 2, tops, tops.byteSize() / 2);
    check();
    if (r != 1) throw new IllegalStateException("taking returned " + r);
  }

  /** Kept from call to call. It begins too small on purpose, so that the proofs see the engine ask for more. */
  private MemorySegment laterRoom = Arena.ofAuto().allocate(20, 4), extraRoom = Arena.ofAuto().allocate(36, 4);

  /** What the game must do later, see {@code terrain.feature_abi.later}. */
  int[] later() throws Throwable {
    int n = (int) later.invokeExact(handle, laterRoom, laterRoom.byteSize() / 4);
    check();
    if (20L * n <= laterRoom.byteSize()) return laterRoom.asSlice(0, 20L * n).toArray(I);
    laterRoom = Arena.ofAuto().allocate(40L * n, 4);
    return later();
  }

  /** What blocks alone can not say, see {@code terrain.feature_abi.extras}. */
  int[] extras() throws Throwable {
    int n = (int) extras.invokeExact(handle, extraRoom, extraRoom.byteSize() / 4);
    check();
    if (36L * n <= extraRoom.byteSize()) return extraRoom.asSlice(0, 36L * n).toArray(I);
    extraRoom = Arena.ofAuto().allocate(72L * n, 4);
    return extras();
  }

  /** Where plant {@code which} can live, see {@code terrain.feature_abi.survives}. Returns false if the engine does not know its rule. */
  boolean survives(int which, int x, int z, MemorySegment at, MemorySegment out) throws Throwable {
    int r = (int) survives.invokeExact(handle, which, x, z, at, at.byteSize() / 4, out, out.byteSize());
    check();
    if (r < 0) throw new IllegalStateException("survives returned " + r);
    return r == 1;
  }

  /** What blocks answer to their neighbours, see {@code terrain.feature_abi.answers}. */
  void answers(int x, int z, MemorySegment at, MemorySegment out) throws Throwable {
    int r = (int) answers.invokeExact(handle, x, z, at, at.byteSize() / 4, out, out.byteSize() / 4);
    check();
    if (r != 1) throw new IllegalStateException("answers returned " + r);
  }

  // ---- the document for the engine ----

  @SuppressWarnings("unchecked")
  private JsonObject document(ServerLevel level, LightTable table, List<PlacedFeature> instead) throws Exception {
    var generator = level.getChunkSource().getGenerator();
    if (instead != null) {
      steps.add(instead);
    } else {
      var f = ChunkGenerator.class.getDeclaredField("featuresPerStep");
      f.setAccessible(true);
      for (var s : ((Supplier<List<FeatureSorter.StepFeatureData>>) f.get(generator)).get()) steps.add(s.features());
    }
    for (var b : generator.getBiomeSource().possibleBiomes()) biomes.put(b, biomes.size());
    var ops = level.registryAccess().createSerializationContext(JsonOps.INSTANCE);
    var doc = new JsonObject();
    int min = Math.max(level.getMinY(), generator.getMinY());
    doc.addProperty("min_y", min);
    doc.addProperty("height", Math.min(level.getHeight(), generator.getGenDepth()));
    doc.addProperty("gen_depth", generator.getGenDepth());
    doc.addProperty("sea_level", generator.getSeaLevel());
    doc.addProperty("legacy_random", generator instanceof net.minecraft.world.level.levelgen.NoiseBasedChunkGenerator g && g.generatorSettings().value().useLegacyRandomSource());
    new BlockFacts(table).write(doc);
    doc.add("asked", Asked.of(level, table));
    doc.add("facts", Facts.ofFeatures(level, table::number));
    var names = new JsonObject();
    biomes.forEach((b, i) -> names.addProperty(b.unwrapKey().orElseThrow().identifier().toString(), i));
    doc.add("biome", names);
    var climate = new JsonArray();
    biomes.entrySet().stream().sorted(Map.Entry.comparingByValue()).forEach(e -> {
      var c = Biome.DIRECT_CODEC.encodeStart(ops, e.getKey().value()).getOrThrow().getAsJsonObject();
      var o = new JsonObject();
      o.add("temperature", c.get("temperature"));
      o.add("has_precipitation", c.get("has_precipitation"));
      o.addProperty("frozen", c.has("temperature_modifier") && c.get("temperature_modifier").getAsString().equals("frozen"));
      climate.add(o);
    });
    doc.add("climate", climate);
    var tags = new JsonObject();
    level.registryAccess().lookupOrThrow(Registries.BIOME).getTags().forEach(t -> {
      var all = new JsonArray();
      for (var b : t) if (biomes.containsKey(b)) all.add(biomes.get(b));
      tags.add(t.key().location().toString(), all);
    });
    doc.add("biome_tags", tags);
    doc.add("feature", registry(level, ops, Registries.FEATURE, Feature.DIRECT_CODEC, (f, o) -> honest(o, Stream.concat(Stream.of(f), f.getSubFeatures().map(Holder::value)))));
    doc.add("placed_feature", registry(level, ops, Registries.PLACED_FEATURE, PlacedFeature.DIRECT_CODEC, (p, o) -> honest(o, p.getFeatures().map(Holder::value))));
    doc.add("provider", registry(level, ops, Registries.BLOCK_STATE_PROVIDER, BlockStateProvider.DIRECT_CODEC, (p, o) -> {}));
    var all = new JsonArray();
    for (var step : steps) {
      var row = new JsonArray();
      for (var p : step) {
        var o = PlacedFeature.DIRECT_CODEC.encodeStart(ops, p).getOrThrow().getAsJsonObject();
        honest(o, p.getFeatures().map(Holder::value));
        var in = new JsonArray();
        biomes.forEach((b, i) -> {
          if (instead != null || generator.getBiomeGenerationSettings(b).hasFeature(p)) in.add(i);
        });
        o.add("biomes", in);
        row.add(o);
      }
      all.add(row);
    }
    doc.add("steps", all);
    return doc;
  }

  private static <T> JsonObject registry(ServerLevel level, DynamicOps<JsonElement> ops, ResourceKey<Registry<T>> key, Codec<T> codec, BiConsumer<T, JsonObject> check) {
    var all = new JsonObject();
    level.registryAccess().lookupOrThrow(key).listElements().forEach(e -> {
      var o = codec.encodeStart(ops, e.value()).getOrThrow();
      if (o instanceof JsonObject one) check.accept(e.value(), one);
      all.add(e.key().identifier().toString(), o);
    });
    return all;
  }

  /**
   * The game writes one chance of cherry leaves twice and forgets the other. It has the same value in vanilla. Where a
   * data pack makes them differ, the text is wrong, so the feature gets a type that the engine refuses.
   */
  private static void honest(JsonObject o, Stream<Feature> inside) {
    if (!inside.anyMatch(f -> f instanceof TreeFeature t && t.foliagePlacer() instanceof CherryFoliagePlacer c && !cherry(c, "wideBottomLayerHoleChance").equals(cherry(c, "cornerHoleChance")))) return;
    var refused = new JsonObject();
    refused.addProperty("type", "cherry leaves with two chances");
    if (o.has("placement")) o.add("feature", refused);
    else o.addProperty("type", "cherry leaves with two chances");
  }

  private static Object cherry(CherryFoliagePlacer c, String field) {
    try {
      return FeatureProof.field(CherryFoliagePlacer.class, field).get(c);
    } catch (ReflectiveOperationException e) {
      throw new IllegalStateException(e);
    }
  }
}
