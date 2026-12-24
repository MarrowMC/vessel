import java.lang.reflect.*;
import java.nio.file.Path;
import java.util.*;
import net.minecraft.core.*;
import net.minecraft.core.registries.*;
import net.minecraft.nbt.*;
import net.minecraft.server.level.*;
import net.minecraft.util.*;
import net.minecraft.world.level.*;
import net.minecraft.world.level.block.*;
import net.minecraft.world.level.block.entity.BlockEntity;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.chunk.ProtoChunk;
import net.minecraft.world.level.levelgen.placement.*;
import net.minecraft.world.level.levelgen.structure.*;
import net.minecraft.world.level.levelgen.structure.templatesystem.*;
import net.minecraft.world.level.storage.TagValueInput;
import net.minecraft.world.phys.Vec3;

/**
 * Lets the game decorate finished ground of a real server, structures and features, chunk after chunk in the fixed
 * order, and builds each step of structures a second time on a copy of the 3 x 3 chunks. Compares blocks, height maps,
 * fluids and blocks to update, contents of block entities, and what lives there.
 *
 * <pre>
 * Builds LIBRARY EACH SEED [DIMENSION [SETS [whole]]]   EACH starts of every set of structures; SETS is a pattern of names;
 *   with "whole" the engine decorates whole chunks, features too, and is compared when the game has done all steps
 * </pre>
 *
 * Needs {@code -javaagent:watch.jar}.
 */
public final class Builds implements Hook.Listener {
  static final java.io.PrintStream OUT = System.out;
  private static final Field LEVEL = Decorator.field(FeaturePlacer.class, "level");

  static final class Tally {
    long starts, chunks, guests, unsure, changed, wrong, contents, beings, engine, game;
  }

  final Structures natives;
  final Decorator engine;
  final Mirror mirror;
  final long mason;
  final Map<String, Tally> kinds;
  int shown;

  /** Whether whole chunks are decorated and not only their structures. */
  final boolean whole;

  Builds(Structures natives, Decorator engine, Mirror mirror, long mason, Map<String, Tally> kinds, boolean whole) {
    this.natives = natives;
    this.engine = engine;
    this.whole = whole;
    this.mirror = mirror;
    this.mason = mason;
    this.kinds = kinds;
  }

  // ---- while the game decorates ----

  private ChunkPos chunk;
  private int step = -1;
  private String what = "";
  private boolean counts;
  private long started, took, guests;
  private CompoundTag works;
  /** Block entities of the game and of its pieces in the engine's world, and how many entities each chunk had. */
  private Map<BlockPos, String> before, had;
  private int[] lived, stayed;

  @Override
  public void structure(StructureStart start, WorldGenLevel level, ChunkPos at) {
    int s = whole ? 0 : start.getStructure().step().ordinal();
    if (at.equals(chunk) && s == step) {
      if (!whole && !what.contains(id(level, start))) what += " " + id(level, start);
      return;
    }
    other();
    open((WorldGenRegion) level, at, s, id(level, start));
  }

  /** Lets the engine do on a copy what the game is about to do. */
  private void open(WorldGenRegion region, ChunkPos at, int s, String name) {
    chunk = at;
    step = s;
    what = name;
    try {
      mirror.load(region);
      before = contents(region);
      had = guestContents(region);
      lived = new int[Mirror.EDGE * Mirror.EDGE];
      stayed = new int[lived.length];
      for (int i = 0; i < lived.length; i++) {
        lived[i] = beings(region, i).size();
        stayed[i] = engine.left(place(i)).entities().size();
      }
      guests = engine.guests;
      // The game's code is watched there as well, but only the game counts here.
      Hook.listener = null;
      long t = System.nanoTime();
      if (whole) {
        counts = engine.decorate(at);
      } else {
        engine.start(at);
        counts = engine.build(at, s);
      }
      took = System.nanoTime() - t;
      Hook.listener = this;
      guests = engine.guests - guests;
      if (whole) what = guests > 0 ? "with the game's help" : "by the engine alone";
      works = natives.works(mason);
      if (counts) {
        for (var e : works.getListOrEmpty("block_entities")) also(((CompoundTag) e).getCompoundOrEmpty("nbt"), (CompoundTag) e);
        for (int i = 0; i < lived.length; i++) for (var e : engine.left(place(i)).blockEntities()) also(e, e);
      }
      started = System.nanoTime();
    } catch (Throwable t) {
      t.printStackTrace();
      Runtime.getRuntime().halt(1);
    }
  }

  static String id(WorldGenLevel level, StructureStart start) {
    return level.registryAccess().lookupOrThrow(Registries.STRUCTURE).getKey(start.getStructure()).getPath();
  }

  /** One of the 3 x 3 chunks. */
  private ChunkPos place(int i) {
    return new ChunkPos(chunk.x() - 1 + i / Mirror.EDGE, chunk.z() - 1 + i % Mirror.EDGE);
  }

  /** Spawners, which {@link Mirror} compares as well. */
  private void also(CompoundTag nbt, CompoundTag e) {
    String mob = nbt.getCompoundOrEmpty("SpawnData").getCompoundOrEmpty("entity").getStringOr("id", "");
    if (!mob.isEmpty()) mirror.also.add(e.getIntOr("x", 0) + ", " + e.getIntOr("y", 0) + ", " + e.getIntOr("z", 0) + " spawns " + mob);
  }

  @Override
  public void before(FeaturePlacer placer, PlacedFeature feature, RandomSource random, BlockPos origin) {
    if (!whole) {
      other();
      return;
    }
    if (step >= 0) return;
    try {
      var region = (WorldGenRegion) LEVEL.get(placer);
      open(region, region.getCenter(), 0, "");
    } catch (ReflectiveOperationException e) {
      throw new IllegalStateException(e);
    }
  }

  @Override
  public void after() {}

  /** The structures of this step are done. */
  @Override
  public void other() {
    if (step < 0) return;
    step = -1;
    var tally = kinds.computeIfAbsent(what, k -> new Tally());
    if (!counts) {
      tally.unsure++;
      mirror.live = null;
      mirror.also.clear();
      return;
    }
    tally.game += System.nanoTime() - started;
    tally.engine += took;
    tally.guests += guests > 0 ? 1 : 0;
    tally.chunks++;
    try {
      var region = mirror.live;
      long wrong = mirror.wrong, changed = mirror.changed;
      mirror.compare(guests > 0 && !whole ? what + ", with the game's pieces" : what);
      tally.changed += mirror.changed - changed;
      tally.wrong += mirror.wrong - wrong + compareContents(region, tally) + compareBeings(region, tally);
    } catch (Throwable t) {
      t.printStackTrace();
      Runtime.getRuntime().halt(1);
    }
  }

  private void say(String text) {
    if (shown++ < 40) OUT.println("  " + chunk + " " + what + ": " + text);
  }

  // ---- block entities ----

  private static Map<BlockPos, String> contents(WorldGenRegion region) {
    Map<BlockPos, String> all = new TreeMap<>();
    for (int i = 0; i < Mirror.EDGE * Mirror.EDGE; i++) {
      var c = region.getChunk(region.getCenter().x() - 1 + i / Mirror.EDGE, region.getCenter().z() - 1 + i % Mirror.EDGE);
      for (var at : c.getBlockEntitiesPos()) {
        var tag = c.getBlockEntityNbtForSaving(at, region.registryAccess());
        if (tag != null) all.put(at.immutable(), text(region, at, tag));
      }
    }
    return all;
  }

  /** The same of what the game's code has left in the engine's world. */
  private Map<BlockPos, String> guestContents(WorldGenRegion region) {
    Map<BlockPos, String> all = new TreeMap<>();
    for (int i = 0; i < Mirror.EDGE * Mirror.EDGE; i++) {
      for (var tag : engine.left(place(i)).blockEntities()) {
        var at = new BlockPos(tag.getIntOr("x", 0), tag.getIntOr("y", 0), tag.getIntOr("z", 0));
        // The engine may have put another block there since.
        if (region.getBlockState(at).hasBlockEntity()) all.put(at, text(region, at, tag));
      }
    }
    return all;
  }

  /** One that nobody has asked for is made when the chunk is done. */
  private static String text(WorldGenRegion region, BlockPos at, CompoundTag tag) {
    return String.valueOf(tag.getStringOr("id", "").equals("DUMMY") ? make(region, at, region.getBlockState(at), new CompoundTag()) : tag);
  }

  private static CompoundTag make(WorldGenRegion region, BlockPos at, BlockState s, CompoundTag nbt) {
    if (!(s.getBlock() instanceof EntityBlock b)) return null;
    BlockEntity made = b.newBlockEntity(at, s);
    if (made == null) return null;
    if (!nbt.isEmpty()) made.loadWithComponents(TagValueInput.create(ProblemReporter.DISCARDING, region.registryAccess(), nbt));
    return made.saveWithFullMetadata(region.registryAccess());
  }

  private long compareContents(WorldGenRegion region, Tally tally) {
    Map<BlockPos, String> after = contents(region), have = new TreeMap<>();
    for (Tag t : works.getListOrEmpty("block_entities")) {
      var e = (CompoundTag) t;
      var at = new BlockPos(e.getIntOr("x", 0), e.getIntOr("y", 0), e.getIntOr("z", 0));
      // A feature may have taken the block away.
      if (whole && !region.getBlockState(at).hasBlockEntity()) continue;
      have.put(at, String.valueOf(make(region, at, mirror.state(e.getIntOr("state", 0)), e.getCompoundOrEmpty("nbt"))));
    }
    guestContents(region).forEach((at, text) -> {
      if (!text.equals(had.get(at))) have.put(at, text);
    });
    long wrong = 0;
    for (var e : after.entrySet()) {
      // Mirror compares those of features.
      if ((whole || e.getValue().equals(before.get(e.getKey()))) && !have.containsKey(e.getKey())) continue;
      tally.contents++;
      if (e.getValue().equals(have.get(e.getKey()))) continue;
      wrong++;
      say("content at " + e.getKey() + ": game " + e.getValue() + ", engine " + have.get(e.getKey()));
    }
    for (var at : have.keySet()) {
      if (after.containsKey(at)) continue;
      wrong++;
      say("only the engine has content at " + at + ": " + have.get(at));
    }
    return wrong;
  }

  // ---- what lives there ----

  private static List<CompoundTag> beings(WorldGenRegion region, int i) {
    var c = region.getChunk(region.getCenter().x() - 1 + i / Mirror.EDGE, region.getCenter().z() - 1 + i % Mirror.EDGE);
    return c instanceof ProtoChunk p ? p.getEntities() : List.of();
  }

  private static String being(String id, double x, double y, double z, String more) {
    return String.format("%s at %.3f %.3f %.3f%s", id, x, y, z, more);
  }

  private static String being(CompoundTag tag) {
    var at = tag.getListOrEmpty("Pos");
    String id = tag.getStringOr("id", "");
    return being(id, at.getDoubleOr(0, 0), at.getDoubleOr(1, 0), at.getDoubleOr(2, 0), loot(tag) + (id.equals("minecraft:item_frame") ? " facing " + tag.getByteOr("Facing", (byte) -1) : ""));
  }

  /**
   * All that is known of one that the game has made, apart from what every entity draws from numbers of its own that
   * have no seed: its name, where a new one looks, how long it waits before it attacks or lays an egg.
   */
  private static String whole(CompoundTag tag) {
    return seeded(tag).toString();
  }

  private static CompoundTag seeded(CompoundTag tag) {
    var t = tag.copy();
    for (String key : List.of("UUID", "Rotation", "Brain", "EggLayTime")) t.remove(key);
    // Two attributes of the family of zombies are drawn that way as well.
    t.getListOrEmpty("attributes").removeIf(a -> List.of("minecraft:spawn_reinforcements", "minecraft:knockback_resistance").contains(((CompoundTag) a).getStringOr("id", "")));
    var riders = new ListTag();
    for (Tag rider : t.getListOrEmpty("Passengers")) riders.add(seeded((CompoundTag) rider));
    if (!riders.isEmpty()) t.put("Passengers", riders);
    return t;
  }

  /** Kind and place of each, the way item frames look, and the loot of carts. The game draws the rest when it makes them. */
  private long compareBeings(WorldGenRegion region, Tally tally) {
    List<String> want = new ArrayList<>(), have = new ArrayList<>();
    // All is known only if the engine has made none of them itself.
    java.util.function.Function<CompoundTag, String> text = works.getListOrEmpty("entities").isEmpty() && works.getListOrEmpty("guests").isEmpty() ? Builds::whole : Builds::being;
    for (int i = 0; i < lived.length; i++) {
      var stay = engine.left(place(i)).entities();
      for (var tag : stay.subList(stayed[i], stay.size())) have.add(text.apply(tag));
      var all = beings(region, i);
      for (var tag : all.subList(lived[i], all.size())) want.add(text.apply(tag));
    }
    for (Tag t : works.getListOrEmpty("entities")) {
      var e = (CompoundTag) t;
      var template = Structures.templates.get(net.minecraft.resources.Identifier.parse(e.getStringOr("template", ""))).orElseThrow().save(new CompoundTag());
      var own = template.getListOrEmpty("entities").getCompoundOrEmpty(e.getIntOr("index", 0));
      var p = own.getListOrEmpty("pos");
      int[] spot = e.getIntArray("template_at").orElseThrow(), pivot = e.getIntArray("pivot").orElseThrow();
      Vec3 at = StructureTemplate.transform(new Vec3(p.getDoubleOr(0, 0), p.getDoubleOr(1, 0), p.getDoubleOr(2, 0)), net.minecraft.world.level.block.Mirror.valueOf(e.getStringOr("mirror", "")), Rotation.valueOf(e.getStringOr("rotation", "")),
          new BlockPos(pivot[0], pivot[1], pivot[2])).add(spot[0], spot[1], spot[2]);
      have.add(being(own.getCompoundOrEmpty("nbt").getStringOr("id", ""), at.x, at.y, at.z, loot(own.getCompoundOrEmpty("nbt"))));
    }
    for (Tag t : works.getListOrEmpty("guests")) {
      var e = (CompoundTag) t;
      int[] at = e.getIntArray("block").orElseThrow();
      String id = e.getStringOr("id", "");
      have.add(being(id, at[0] + 0.5, at[1] + (id.equals("minecraft:chest_minecart") ? 0.5 : 0), at[2] + 0.5, loot(e)));
    }
    Collections.sort(want);
    Collections.sort(have);
    tally.beings += want.size();
    if (want.equals(have)) return 0;
    say("game has " + want + ", engine " + have);
    return 1;
  }

  private static String loot(CompoundTag tag) {
    String table = tag.getStringOr("LootTable", "");
    return table.isEmpty() ? "" : " loot " + table + " " + tag.getLongOr("LootTableSeed", 0);
  }

  // ---- the proof ----

  public static void main(String[] a) throws Throwable {
    Thread.currentThread().setUncaughtExceptionHandler((t, e) -> {
      e.printStackTrace();
      Runtime.getRuntime().halt(1);
    });
    Path library = Path.of(a[0]).toAbsolutePath();
    int each = Integer.parseInt(a[1]);
    long seed = Long.parseLong(a[2]);
    String only = a.length > 4 ? a[4] : ".*";
    Game.boot();
    Structures.boot();
    var rig = new Rig(Path.of("").toAbsolutePath(), seed, 27000 + (int) (ProcessHandle.current().pid() % 5000));
    if (System.getProperty("odd") != null) OddTemplates.install(Structures.templates, rig.level("overworld").getStructureTemplateManager());
    var table = new LightTable();
    var engine = new Engine(library);
    var natives = new Structures(library, engine);
    var shelves = new Shelf(library);
    long t0 = System.nanoTime();
    // Made-up templates belong into no file that somebody else opens.
    String folder = System.getProperty("odd") == null ? System.getProperty("vessel.shelves") : null;
    var shelf = shelves.open(rig.level("overworld"), table, folder == null ? java.nio.file.Files.createTempDirectory(Path.of("").toAbsolutePath(), "shelves") : Path.of(folder));
    OUT.printf("the shelf is open after %d ms%n", (System.nanoTime() - t0) / 1000000);
    Map<String, Tally> kinds = new TreeMap<>();
    long wrong = 0;
    for (String dimension : a.length > 3 ? new String[] {a[3]} : Rig.DIMENSIONS) {
      ServerLevel level = rig.level(dimension);
      var d = Game.Dimension.of("normal", dimension, null, seed);
      var features = new FeatureEngine(library, table, level);
      var document = Structures.dimension(d);
      String[] biomes = new String[features.biomes.size()];
      features.biomes.forEach((b, i) -> biomes[i] = Structures.name(b));
      var names = new ListTag();
      for (String b : biomes) names.add(StringTag.valueOf(b));
      document.put("world_biomes", names);
      long program = engine.compile(Game.document(d).toString(), seed);
      long t = System.nanoTime();
      long site = natives.read(program, shelf.handle(), Shelf.join(shelf.registries(), document));
      long read = System.nanoTime() - t;
      long mason = natives.mason(site, seed);
      OUT.printf("%s: the pack is read in %d ms, a thread is ready after %d ms%n", dimension, read / 1000000, (System.nanoTime() - t - read) / 1000000);
      var game = new Structures.Reference(d, dimension, seed);
      var mirror = new Mirror(features, table, level, false);
      var decorator = new Decorator(library, mason, features.handle, level, table.number, features.biomes.entrySet().stream().sorted(Map.Entry.comparingByValue()).<Holder<net.minecraft.world.level.biome.Biome>>map(Map.Entry::getKey).toList(), features.steps);
      var proof = new Builds(natives, decorator, mirror, mason, kinds, a.length > 5 && a[5].equals("whole"));
      var r = new Random(seed);
      for (var set : game.state.possibleStructureSets()) {
        if (!Structures.name(set).matches("minecraft:(" + only + ")")) continue;
        int done = 0;
        for (ChunkPos at : Starts.places(game, set.value().placement(), r, each * 60)) {
          StructureStart s = game.start(set, at);
          // Some kinds of a set are rare: -Dkind=NAME takes only those.
          if (s == null || !game.names.getKey(s.getStructure()).getPath().matches(System.getProperty("kind", ".*"))) continue;
          if (done++ >= each) break;
          kinds.computeIfAbsent(game.names.getKey(s.getStructure()).getPath(), k -> new Tally()).starts++;
          BoundingBox b = s.getBoundingBox();
          int x0 = b.minX() >> 4, z0 = b.minZ() >> 4, x1 = b.maxX() >> 4, z1 = b.maxZ() >> 4;
          natives.area(mason, x0, z0, x1, z1, game.maker);
          decorator.keep(x0, z0, x1, z1);
          List<ChunkPos> order = new ArrayList<>();
          for (int x = x0; x <= x1; x++) for (int z = z0; z <= z1; z++) order.add(new ChunkPos(x, z));
          Turns.of(library).sort(order);
          Hook.listener = null;
          var replay = new Replay(rig, level, order);
          Hook.listener = proof;
          replay.play(order);
          proof.other();
          Hook.listener = null;
        }
      }
      natives.close(site, mason);
    }
    long chunks = 0, unsure = 0;
    for (var e : kinds.entrySet()) {
      Tally t = e.getValue();
      wrong += t.wrong;
      chunks += t.chunks;
      unsure += t.unsure;
      OUT.printf("  %-34s %4d starts %5d chunks, %4d with the game's help, %3d not sure, %7d blocks changed, %4d contents, %3d beings, %d wrong; per chunk game %.0f us, engine %.0f us%n", e.getKey(), t.starts, t.chunks, t.guests, t.unsure,
          t.changed, t.contents, t.beings, t.wrong, t.game / 1e3 / Math.max(1, t.chunks), t.engine / 1e3 / Math.max(1, t.chunks));
    }
    OUT.printf("BUILDS %d chunks compared, %d not sure, %d wrong%n", chunks, unsure, wrong);
    OUT.println(wrong == 0 && chunks > 0 ? "PROOF HOLDS" : "PROOF FAILS");
    OUT.flush();
    Runtime.getRuntime().halt(wrong == 0 && chunks > 0 ? 0 : 1);
  }
}
