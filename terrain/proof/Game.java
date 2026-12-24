import com.google.gson.*;
import com.mojang.datafixers.util.Pair;
import com.mojang.serialization.*;
import java.lang.reflect.*;
import java.util.*;
import java.util.concurrent.ForkJoinPool;
import java.util.function.Supplier;
import net.minecraft.core.*;
import net.minecraft.core.registries.Registries;
import net.minecraft.resources.*;
import net.minecraft.server.WorldLoader;
import net.minecraft.server.packs.repository.ServerPacksSource;
import net.minecraft.util.context.ContextMap;
import net.minecraft.world.level.*;
import net.minecraft.world.level.biome.*;
import net.minecraft.world.level.levelgen.*;
import net.minecraft.world.level.levelgen.carver.WorldCarver;
import net.minecraft.world.level.levelgen.densityfunction.*;
import net.minecraft.world.level.levelgen.material.condition.MaterialCondition;
import net.minecraft.world.level.levelgen.material.rule.*;
import net.minecraft.world.level.levelgen.structure.*;
import net.minecraft.world.level.levelgen.synth.NormalNoise;

/** The game's own registries and generators, loaded without a window or a world. */
final class Game {
  static RegistryAccess registries;

  static void boot() throws Exception {
    net.minecraft.SharedConstants.tryDetectVersion();
    net.minecraft.server.Bootstrap.bootStrap();
    var packs = new WorldLoader.PackConfig(ServerPacksSource.createVanillaTrustedRepository(), WorldDataConfiguration.DEFAULT, false, false);
    var init = new WorldLoader.InitConfig(packs, net.minecraft.commands.Commands.CommandSelection.DEDICATED,
        net.minecraft.server.permissions.LevelBasedPermissionSet.ALL);
    registries = WorldLoader.<Object, RegistryAccess>load(init, c -> new WorldLoader.DataLoadOutput<>(null, c.datapackDimensions()),
        (resources, managers, layers, data) -> {
          managers.updateComponentsAndStaticRegistryTags();
          return layers.compositeAccess();
        }, ForkJoinPool.commonPool(), Runnable::run).get();
  }

  static <T> ResourceKey<T> key(ResourceKey<? extends Registry<T>> registry, String name) {
    return ResourceKey.create(registry, Identifier.withDefaultNamespace(name));
  }

  /** One dimension of one world. */
  static final class Dimension {
    final NoiseBasedChunkGenerator generator;
    final BiomeSource biomes;
    final NoiseGeneratorSettings settings;
    final LevelHeightAccessor heights;
    final RandomState random;
    final Aquifer.FluidPicker fluids;
    final List<OreVeinRule> veins = new ArrayList<>();
    final List<Holder<Biome>> biomeList = new ArrayList<>();

    /** A dimension of a world preset. {@code terrain} replaces its noise settings if it is not null. */
    static Dimension of(String preset, String dimension, String terrain, long seed) throws Exception {
      var stem = registries.lookupOrThrow(Registries.WORLD_PRESET).getOrThrow(key(Registries.WORLD_PRESET, preset)).value()
          .createWorldDimensions().dimensions().get(key(Registries.LEVEL_STEM, dimension));
      var generator = (NoiseBasedChunkGenerator) stem.generator();
      if (terrain != null) {
        generator = new NoiseBasedChunkGenerator(generator.getBiomeSource(),
            registries.lookupOrThrow(Registries.NOISE_SETTINGS).getOrThrow(key(Registries.NOISE_SETTINGS, terrain)));
      }
      var heights = LevelHeightAccessor.create(stem.type().value().minY(), stem.type().value().height());
      return new Dimension(generator, heights, RandomState.createForGenerator(registries.lookupOrThrow(Registries.NOISE), seed, generator, heights));
    }

    /** This dimension with another material rule, read with the game's own codec. */
    Dimension ruled(JsonElement rule, long seed) throws Exception {
      var ops = registries.createSerializationContext(JsonOps.INSTANCE);
      JsonObject json = NoiseGeneratorSettings.DIRECT_CODEC.encodeStart(ops, settings).getOrThrow().getAsJsonObject();
      json.add("material_rule", rule);
      var other = new NoiseBasedChunkGenerator(biomes, Holder.direct(NoiseGeneratorSettings.DIRECT_CODEC.parse(ops, json).getOrThrow()));
      return new Dimension(other, heights, RandomState.createForGenerator(registries.lookupOrThrow(Registries.NOISE), seed, other, heights));
    }

    Dimension(NoiseBasedChunkGenerator generator, LevelHeightAccessor heights, RandomState random) throws Exception {
      this.generator = generator;
      this.heights = heights;
      this.random = random;
      biomes = generator.getBiomeSource();
      settings = generator.generatorSettings().value();
      Field f = NoiseBasedChunkGenerator.class.getDeclaredField("globalFluidPicker");
      f.setAccessible(true);
      fluids = (Aquifer.FluidPicker) ((Supplier<?>) f.get(generator)).get();
      findVeins(settings.materialRule().value(), veins, 0);
      if (biomes instanceof MultiNoiseBiomeSource m) {
        for (var p : points(m)) biomeList.add(p.getSecond());
      }
      if (biomes instanceof TheEndBiomeSource) biomeList.addAll(biomes.possibleBiomes());
    }

    DensityVolume volume(int cx, int cz) {
      var n = settings.noiseSettings().clampToHeightAccessor(heights);
      return new DensityVolume(16, n.height(), 16, cx * 16, n.minY(), cz * 16);
    }

    NoiseChunk noise(int cx, int cz, ContextMap fields) {
      return new NoiseChunk(random, volume(cx, cz), fields, settings.noiseRouter().finalDensity(), settings.aquifers().orElse(null), fluids);
    }
  }

  @SuppressWarnings("unchecked")
  static List<Pair<Climate.ParameterPoint, Holder<Biome>>> points(MultiNoiseBiomeSource source) throws Exception {
    Method m = MultiNoiseBiomeSource.class.getDeclaredMethod("parameters");
    m.setAccessible(true);
    return ((Climate.ParameterList<Holder<Biome>>) m.invoke(source)).values();
  }

  /** Collects the ore vein rules in the order the game meets them. */
  private static void findVeins(Object rule, List<OreVeinRule> out, int depth) throws Exception {
    if (depth > 64 || rule == null) return;
    if (rule instanceof OreVeinRule v) {
      out.add(v);
    } else if (rule instanceof Holder<?> h) {
      findVeins(h.value(), out, depth + 1);
    } else if (rule instanceof List<?> l) {
      for (Object r : l) findVeins(r, out, depth + 1);
    } else if (rule instanceof MaterialRule && rule.getClass().isRecord()) {
      for (RecordComponent c : rule.getClass().getRecordComponents()) {
        Class<?> t = c.getType();
        if (!MaterialRule.class.isAssignableFrom(t) && !Holder.class.isAssignableFrom(t) && !List.class.isAssignableFrom(t)) continue;
        c.getAccessor().setAccessible(true);
        findVeins(c.getAccessor().invoke(rule), out, depth + 1);
      }
    }
  }

  /** A few boxes that shape the land near a chunk, as a village or a trial chamber does. */
  static Beardifier buildings(Random r, DensityVolume v) throws Exception {
    List<Beardifier.Rigid> pieces = new ArrayList<>();
    BoundingBox all = null;
    TerrainAdjustment[] kinds = TerrainAdjustment.values();
    for (int i = 0; i < 3; i++) {
      int x = v.minBlockX() - 8 + r.nextInt(24), z = v.minBlockZ() - 8 + r.nextInt(24), y = v.minBlockY() + r.nextInt(v.sizeY());
      BoundingBox box = new BoundingBox(x, y, z, x + 3 + r.nextInt(12), y + 3 + r.nextInt(10), z + 3 + r.nextInt(12));
      pieces.add(new Beardifier.Rigid(box, kinds[1 + r.nextInt(kinds.length - 1)], r.nextInt(3)));
      all = all == null ? box : BoundingBox.encapsulating(all, box);
    }
    var make = Beardifier.class.getDeclaredConstructor(List.class, List.class, BoundingBox.class);
    make.setAccessible(true);
    return make.newInstance(pieces, List.of(), all.inflatedBy(24));
  }

  // ---- the document for the engine ----

  private static <T> JsonObject registry(ResourceKey<? extends Registry<T>> which, Codec<T> codec) {
    var ops = registries.createSerializationContext(JsonOps.INSTANCE);
    JsonObject all = new JsonObject();
    registries.lookupOrThrow(which).listElements()
        .forEach(e -> all.add(e.key().identifier().toString(), codec.encodeStart(ops, e.value()).getOrThrow()));
    return all;
  }

  /** What a loader hands to the engine: the pack as the game holds it, written with the game's own codecs. */
  static JsonObject document(Dimension d) throws Exception {
    var ops = registries.createSerializationContext(JsonOps.INSTANCE);
    JsonObject doc = new JsonObject();
    doc.add("settings", NoiseGeneratorSettings.DIRECT_CODEC.encodeStart(ops, d.settings).getOrThrow());
    doc.add("density_function", registry(Registries.DENSITY_FUNCTION, DensityFunctions.DIRECT_CODEC));
    doc.add("noise", registry(Registries.NOISE, NormalNoise.DIRECT_CODEC));
    doc.add("material_rule", registry(Registries.MATERIAL_RULE, MaterialRule.DIRECT_CODEC));
    doc.add("material_condition", registry(Registries.MATERIAL_CONDITION, MaterialCondition.DIRECT_CODEC));
    doc.add("carver", registry(Registries.CARVER, WorldCarver.DIRECT_CODEC));
    // The engine reads three entries of a biome. The rest is large.
    JsonObject biomes = registry(Registries.BIOME, Biome.DIRECT_CODEC);
    for (var e : biomes.entrySet()) e.getValue().getAsJsonObject().keySet().retainAll(Set.of("temperature", "temperature_modifier", "carvers"));
    doc.add("biome", biomes);
    JsonArray ids = new JsonArray();
    for (var b : d.biomeList) ids.add(b.unwrapKey().orElseThrow().identifier().toString());
    doc.add("biome_ids", ids);
    JsonObject tags = new JsonObject();
    registries.lookupOrThrow(Registries.BIOME).getTags().forEach(t -> {
      JsonArray all = new JsonArray();
      t.forEach(b -> all.add(b.unwrapKey().orElseThrow().identifier().toString()));
      tags.add(t.key().location().toString(), all);
    });
    doc.add("biome_tag", tags);
    doc.addProperty("min_y", d.heights.getMinY());
    doc.addProperty("height", d.heights.getHeight());
    if (d.biomes instanceof MultiNoiseBiomeSource m) {
      JsonArray numbers = new JsonArray();
      for (var p : points(m)) {
        var c = p.getFirst();
        for (var a : List.of(c.temperature(), c.humidity(), c.continentalness(), c.erosion(), c.depth(), c.weirdness())) {
          numbers.add(a.min());
          numbers.add(a.max());
        }
        numbers.add(c.offset());
      }
      JsonObject o = new JsonObject();
      o.addProperty("type", "points");
      o.add("points", numbers);
      doc.add("biomes", o);
    } else if (d.biomes instanceof TheEndBiomeSource) {
      JsonObject o = new JsonObject();
      o.addProperty("type", "end");
      doc.add("biomes", o);
    }
    doc.add("facts", Facts.ofTerrain(d.biomes, d.random, d.biomeList));
    return doc;
  }
}
