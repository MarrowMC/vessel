import java.lang.foreign.*;
import java.nio.file.Path;
import java.util.*;
import net.minecraft.core.*;
import net.minecraft.nbt.*;
import net.minecraft.server.level.*;
import net.minecraft.util.ProblemReporter;
import net.minecraft.world.level.*;
import net.minecraft.world.level.block.*;
import net.minecraft.world.level.chunk.*;
import net.minecraft.world.level.levelgen.*;
import net.minecraft.world.level.storage.TagValueInput;

/**
 * DEMONSTRATION ONLY. {@code RegionProof LIBRARY SEED PORT SIDE THREADS [DIMENSION,... [X Z]]}: lets the engine make a rectangle of
 * finished chunks, first its middle and then what is around it, and lets the game decorate the server's own bare chunks in the same
 * order. Compares every finished chunk with the game's: blocks, light, biomes of blocks, height maps, the counts of a section, what
 * is to flow and to tick, structures, block entities with what is in them, and what lives there.
 */
public final class RegionProof {
  private static long wrong;
  private static int shown;

  public static void main(String[] a) throws Throwable {
    Thread.currentThread().setUncaughtExceptionHandler((t, e) -> {
      e.printStackTrace();
      Runtime.getRuntime().halt(1);
    });
    Path library = Path.of(a[0]);
    int side = Integer.parseInt(a[3]), threads = Integer.parseInt(a[4]);
    var rig = new Rig(Path.of("."), Long.parseLong(a[1]), Integer.parseInt(a[2]));
    var engine = new Engine(library);
    var table = new LightTable();
    for (String name : a.length > 5 ? a[5].split(",") : Rig.DIMENSIONS) {
      ServerLevel level = rig.level(name);
      Setup s = Setup.of(engine, level);
      try (Crew crew = new Crew(library, engine, s.dimension, s.program, level, table, threads)) {
        var all = new Area(a.length > 7 ? Integer.parseInt(a[6]) : name.equals("the_end") ? 80 : -20, a.length > 7 ? Integer.parseInt(a[7]) : 40, side, side);
        prove(rig, level, crew, Turns.of(library), name, all);
      }
    }
    System.out.println(wrong == 0 ? "holds" : "DOES NOT HOLD: " + wrong);
    System.out.flush();
    Runtime.getRuntime().halt(wrong == 0 ? 0 : 1);
  }

  /** A level as the engine knows it. */
  record Setup(Game.Dimension dimension, long program) {
    static Setup of(Engine engine, ServerLevel level) throws Throwable {
      Game.registries = level.registryAccess();
      var map = level.getChunkSource().chunkMap;
      var d = new Game.Dimension((NoiseBasedChunkGenerator) level.getChunkSource().getGenerator(), level, map.randomState);
      return new Setup(d, engine.compile(Game.document(d).toString(), level.getSeed()));
    }
  }

  private static void prove(Rig rig, ServerLevel level, Crew crew, Turns turns, String name, Area all) throws Throwable {
    // First the middle, then what is around it, as for a player who waits.
    var middle = new Area(all.x() + all.nx() / 3, all.z() + all.nz() / 3, all.nx() / 3, all.nz() / 3);
    var near = new ChunkPos(all.x() + all.nx() / 2, all.z() + all.nz() / 2);
    List<Region> done = new ArrayList<>();
    done.add(crew.region(middle.from(near)));
    done.add(crew.region(all.from(near).stream().filter(p -> !middle.contains(p)).toList()));
    // Light looks one chunk further, and decorations come from one more and from what is before those.
    List<ChunkPos> order = all.grown(2 + turns.reach()).chunks();
    turns.sort(order);
    var game = new Replay(rig, level, order).decorated(order, false);

    Map<String, Long> bad = new TreeMap<>();
    long[] seen = new long[3];
    int ny = level.getHeight(), n = all.nx() + 2, sections = ny / 16 + 2;
    try (Arena arena = Arena.ofConfined()) {
      var blocks = arena.allocate(512L * ny * n * n, 64);
      short[] one = new short[256 * ny];
      for (int c = 0; c < n * n; c++) {
        Rig.blocks(game.get(new ChunkPos(all.x() - 1 + c / n, all.z() - 1 + c % n)).chunk, one);
        MemorySegment.copy(one, 0, blocks, ValueLayout.JAVA_SHORT, 512L * ny * c, one.length);
      }
      var light = new GameLight(blocks, n, n, 0, ny, level.dimensionType().hasSkyLight()).run(0, 1 << 30, new long[1]);
      for (ChunkPos p : all.chunks()) {
        Region from = done.stream().filter(r -> r.contains(p.x(), p.z())).findFirst().orElseThrow();
        var got = Handover.build(level, from, k -> true, p.x(), p.z());
        ProtoChunk want = (ProtoChunk) game.get(p).chunk;
        want.initializeLightSources();
        if (!Arrays.equals(want.getSkyLightSources().heightmap.getRaw(), got.chunk().getSkyLightSources().heightmap.getRaw())) bad.merge("open sky", 1L, Long::sum);
        compare(level, want, got.chunk(), bad, seen);
        for (int l = 0; l < 2; l++) {
          var layer = l == 0 ? LightLayer.SKY : LightLayer.BLOCK;
          for (int s = 0; s < sections; s++) {
            DataLayer a = light.getLayerListener(layer).getDataLayerData(SectionPos.of(p.x() - all.x() + 1, s - 1, p.z() - all.z() + 1)), b = got.light()[l][s];
            if ((a == null) != (b == null)) bad.merge(layer + " sections", 1L, Long::sum);
            else if (a != null && !Arrays.equals(a.copy().getData(), b.copy().getData())) bad.merge(layer + " light", 1L, Long::sum);
          }
        }
      }
    }
    System.out.printf("%-12s %5d chunks, %d ticks and looks, %d block entities, %d things that live; the game helped with %d steps of structures and %d features; %s%n",
        name, all.nx() * all.nz(), seen[0], seen[1], seen[2], crew.pieces.get(), crew.features.get(), bad.isEmpty() ? "0 wrong" : "WRONG " + bad);
    for (long k : bad.values()) wrong += k;
  }

  private static void say(ChunkPos p, String what) {
    if (shown++ < 40) System.out.println("  " + p + " " + what);
  }

  private static void compare(ServerLevel level, ProtoChunk want, ProtoChunk got, Map<String, Long> bad, long[] seen) {
    int ny = level.getHeight(), minY = level.getMinY();
    ChunkPos at = want.getPos();
    short[] a = new short[256 * ny], b = new short[256 * ny];
    Rig.blocks(want, a);
    Rig.blocks(got, b);
    Map<String, Integer> kinds = new TreeMap<>();
    for (int i = 0; i < a.length; i++) {
      if (a[i] == b[i]) continue;
      if (kinds.isEmpty()) kinds.put("first at " + (at.getMinBlockX() + i / ny / 16) + " " + (minY + i % ny) + " " + (at.getMinBlockZ() + i / ny % 16), 0);
      kinds.merge(Block.stateById(a[i] & 0xffff) + " is " + Block.stateById(b[i] & 0xffff), 1, Integer::sum);
      bad.merge("blocks", 1L, Long::sum);
    }
    if (!kinds.isEmpty()) say(at, kinds.toString());
    for (int s = 0; s < ny / 16; s++) {
      LevelChunkSection p = want.getSection(s), q = got.getSection(s);
      if (p.nonEmptyBlockCount != q.nonEmptyBlockCount || p.fluidCount != q.fluidCount || p.tickingBlockCount != q.tickingBlockCount || p.tickingFluidCount != q.tickingFluidCount) bad.merge("counts", 1L, Long::sum);
      for (int i = 0; i < 4096; i++) if (p.getBiome(i & 15, i >> 8, i >> 4 & 15) != q.getBiome(i & 15, i >> 8, i >> 4 & 15)) bad.merge("biomes", 1L, Long::sum);
      var m = want.getPostProcessing()[s];
      var n = got.getPostProcessing()[s];
      // Looking twice changes nothing, and the order in which features of the game's sets look does not either.
      var f = m == null ? new TreeSet<Short>() : new TreeSet<>(m);
      var g = n == null ? new TreeSet<Short>() : new TreeSet<>(n);
      seen[0] += f.size();
      if (!f.equals(g)) {
        bad.merge("looks", 1L, Long::sum);
        say(at, "section " + s + " looks at " + f.size() + ", is " + g.size());
      }
    }
    for (var type : Capture.HEIGHTS) {
      if (!Arrays.equals(want.getOrCreateHeightmapUnprimed(type).getRawData(), got.getOrCreateHeightmapUnprimed(type).getRawData())) bad.merge("heights", 1L, Long::sum);
    }
    var p = want.getTicksForSerialization(0);
    var q = got.getTicksForSerialization(0);
    seen[0] += p.blocks().size() + p.fluids().size();
    if (!new HashSet<>(p.blocks()).equals(new HashSet<>(q.blocks())) || p.blocks().size() != q.blocks().size() || !new HashSet<>(p.fluids()).equals(new HashSet<>(q.fluids())) || p.fluids().size() != q.fluids().size()) {
      bad.merge("ticks", 1L, Long::sum);
      say(at, "ticks " + p.blocks().size() + " and " + p.fluids().size() + ", is " + q.blocks().size() + " and " + q.fluids().size());
    }
    if (!references(want).equals(references(got)) || !want.getAllStarts().keySet().equals(got.getAllStarts().keySet())) bad.merge("structures", 1L, Long::sum);
    Map<BlockPos, String> in = contents(level, want), out = contents(level, got);
    seen[1] += in.size();
    if (!in.equals(out)) {
      bad.merge("block entities", 1L, Long::sum);
      in.forEach((where, tag) -> {
        if (!tag.equals(out.get(where))) say(at, where + " holds " + tag + ", is " + out.get(where));
      });
      out.keySet().stream().filter(k -> !in.containsKey(k)).forEach(k -> say(at, "only the engine has something at " + k));
    }
    List<String> lives = beings(want), ours = beings(got);
    seen[2] += lives.size();
    if (!lives.equals(ours)) {
      bad.merge("things that live", 1L, Long::sum);
      say(at, "here live " + lives + ", is " + ours);
    }
  }

  private static Map<Object, Set<Long>> references(ProtoChunk c) {
    Map<Object, Set<Long>> all = new HashMap<>();
    c.getAllReferences().forEach((s, where) -> {
      if (!where.isEmpty()) all.put(s, new HashSet<>(where));
    });
    return all;
  }

  /** What is in each block entity once the chunk is live. */
  private static Map<BlockPos, String> contents(ServerLevel level, ProtoChunk c) {
    Map<BlockPos, String> all = new HashMap<>();
    for (BlockPos at : c.getBlockEntitiesPos()) {
      CompoundTag tag = c.getBlockEntityNbtForSaving(at, level.registryAccess());
      var state = c.getBlockState(at);
      if (tag == null || !(state.getBlock() instanceof EntityBlock b)) continue;
      var made = b.newBlockEntity(at, state);
      if (made == null) continue;
      if (!tag.getStringOr("id", "").equals("DUMMY")) made.loadWithComponents(TagValueInput.create(ProblemReporter.DISCARDING, level.registryAccess(), tag));
      all.put(at.immutable(), made.saveWithFullMetadata(level.registryAccess()).toString());
    }
    return all;
  }

  /** Kind, place and loot of each. What the game draws for it, such as clothes, has no seed. */
  private static List<String> beings(ProtoChunk c) {
    return c.getEntities().stream().map(tag -> {
      var pos = tag.getListOrEmpty("Pos");
      return String.format("%s at %.3f %.3f %.3f %s %d %s", tag.getStringOr("id", ""), pos.getDoubleOr(0, 0), pos.getDoubleOr(1, 0), pos.getDoubleOr(2, 0), tag.getStringOr("LootTable", ""),
          tag.getLongOr("LootTableSeed", 0), tag.getIntArray("beam_target").map(Arrays::toString).orElse(""));
    }).sorted().toList();
  }
}
