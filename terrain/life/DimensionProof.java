import java.lang.foreign.*;
import java.nio.file.Path;
import java.util.*;
import java.util.function.Consumer;
import net.minecraft.core.*;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.server.level.*;
import net.minecraft.util.StaticCache2D;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.biome.Biome;
import net.minecraft.world.level.block.*;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.chunk.*;
import net.minecraft.world.level.levelgen.Heightmap;

/**
 * Whole regions, decorated twice in the one fixed order: by the game, and by the engine alone, on the
 * blocks that it left itself. Everything that decoration leaves behind must be equal: blocks, height
 * maps, fluids and blocks to update, blocks to look at later, end crystals and gateways.
 *
 *   DimensionProof LIBRARY SIDE SEED DIMENSION {real|made-up|biomes X Z}...
 *
 * "made-up" replaces the terrain with ground in which every feature meets everything it asks about.
 * "biomes" takes one square around the place of each biome that is nearest to chunk X Z.
 * With {@code -Dstructures=false} the game builds no structures, so that every chunk can be compared.
 * Chunks in which a piece of a structure stands are left to the game, and the engine goes on from what it
 * made there. Ends with 0 only if nothing differs.
 */
public final class DimensionProof {
  private static final ValueLayout.OfShort S = ValueLayout.JAVA_SHORT;
  private final ServerLevel level;
  private final FeatureEngine engine;
  private final LightTable table;
  /** The square of chunks to decorate, and its side with a rim of one chunk. */
  private final int x, z, side, wide, ny;
  private final Replay replay;
  private final Map<ChunkPos, Replay.Holder> chunks;
  private final Arena arena = Arena.ofShared();
  /** The engine's own world, x first. */
  private final MemorySegment frame, blocks, surface, floor, biomes, tops, blocksBefore, topsBefore;
  private final BlockState[] states;
  private long wrong, shown, structures, decorated, refused, strayed, others, gameNanos, engineNanos;
  /** Chunks in which a block differs. */
  private final Set<ChunkPos> bad = new HashSet<>();
  /** How many chunks with each biome were decorated by the engine alone, over all squares. */
  private static final Map<String, Integer> SEEN = new TreeMap<>();

  private final Turns turns;

  private DimensionProof(Rig rig, ServerLevel level, FeatureEngine engine, LightTable table, Turns turns, int x, int z, int side, boolean madeUp) throws Throwable {
    this.turns = turns;
    this.level = level;
    this.engine = engine;
    this.table = table;
    this.x = x;
    this.z = z;
    this.side = side;
    wide = side + 2;
    ny = level.getHeight();
    states = new BlockState[table.number.length];
    for (var s : Block.BLOCK_STATE_REGISTRY) states[table.number(s)] = s;
    replay = new Replay(rig, level, Rig.square(x, z, side));
    chunks = replay.copies(false);
    if (madeUp) for (var p : Rig.square(x - 1, z - 1, wide)) scramble(chunks.get(p).chunk);
    long columns = 256L * wide * wide;
    frame = arena.allocateFrom(ValueLayout.JAVA_INT, x - 1, z - 1, wide, wide, level.getMinY(), ny);
    blocks = arena.allocate(2 * columns * ny, 64);
    biomes = arena.allocate(columns * ny, 64);
    surface = arena.allocate(2 * columns, 64);
    floor = arena.allocate(2 * columns, 64);
    tops = arena.allocate(2 * columns * Mirror.MAPS.length, 64);
    blocksBefore = arena.allocate(blocks.byteSize(), 64);
    topsBefore = arena.allocate(tops.byteSize(), 64);
    for (var p : Rig.square(x - 1, z - 1, wide)) {
      MemorySegment.copy(numbers(p), 0, blocks, S, 512 * ny * index(p), 256 * ny);
      for (int k = 0; k < 256; k++) {
        surface.setAtIndex(S, index(p) * 256 + k, (short) (height(p, Heightmap.Types.WORLD_SURFACE_WG, k)));
        floor.setAtIndex(S, index(p) * 256 + k, (short) (height(p, Heightmap.Types.OCEAN_FLOOR_WG, k)));
      }
    }
    // The rim counts, too: some plants ask for the biome after they have left the chunk.
    for (var p : Rig.square(x - 1, z - 1, wide)) {
      var chunk = chunks.get(p).chunk;
      for (int k = 0; k < 256 * ny; k++) biomes.set(ValueLayout.JAVA_BYTE, index(p) * 256 * ny + k, (byte) (int) engine.biomes.get(chunk.getBiome(k / ny / 16, level.getMinY() + k % ny, k / ny % 16)));
    }
    engine.load(frame, blocks, surface, floor, biomes);
  }

  /** What made-up ground is made of; what stands first is most of it. A class of its own, because blocks exist only once the server runs. */
  private static final class Ground {
    static final List<Block> KINDS = List.of(Blocks.NETHERRACK, Blocks.END_STONE, Blocks.CRIMSON_NYLIUM, Blocks.WARPED_NYLIUM, Blocks.BASALT, Blocks.SOUL_SOIL, Blocks.NETHER_WART_BLOCK, Blocks.WARPED_WART_BLOCK,
        Blocks.LAVA, Blocks.SOUL_SAND, Blocks.MAGMA_BLOCK, Blocks.BLACKSTONE, Blocks.GRAVEL, Blocks.BEDROCK, Blocks.WATER, Blocks.GLOWSTONE, Blocks.NETHER_BRICKS, Blocks.CHORUS_PLANT, Blocks.CHORUS_FLOWER, Blocks.OAK_LEAVES,
        Blocks.CRIMSON_FUNGUS, Blocks.WARPED_ROOTS, Blocks.STONE, Blocks.SHORT_GRASS, Blocks.OAK_SLAB, Blocks.CAVE_AIR);
  }

  /** Small boxes of anything beside small boxes of air, or in some chunks wide floors; single blocks of anything in both. */
  private static void scramble(ChunkAccess chunk) {
    var r = new Random(chunk.getPos().pack());
    boolean flat = (chunk.getPos().x() + 3 * chunk.getPos().z() & 3) == 0;
    int high = chunk.getHeight() / 3 + r.nextInt(chunk.getHeight() / 3);
    var boxes = new Block[6 * 6 * (chunk.getHeight() / 3 + 1)];
    for (int i = 0; i < boxes.length; i++) boxes[i] = r.nextInt(5) < 3 ? Blocks.AIR : any(r);
    for (int y = 0; y < chunk.getHeight(); y++) {
      Block layer = y % 32 > 5 ? Blocks.AIR : Ground.KINDS.get(y / 32 * 5 % Ground.KINDS.size());
      for (int x = 0; x < 16; x++) {
        for (int z = 0; z < 16; z++) {
          var b = y >= high ? Blocks.AIR : r.nextInt(flat ? 300 : 25) == 0 ? r.nextBoolean() ? any(r) : Blocks.AIR : flat ? layer : boxes[(y / 3 * 6 + x / 3) * 6 + z / 3];
          chunk.getSection(y >> 4).setBlockState(x, y & 15, z, b.defaultBlockState(), false);
        }
      }
    }
    Heightmap.primeHeightmaps(chunk, EnumSet.allOf(Heightmap.Types.class));
  }

  private static Block any(Random r) {
    return Ground.KINDS.get((int) (r.nextDouble() * r.nextDouble() * Ground.KINDS.size()));
  }

  private long index(ChunkPos p) {
    return (long) (p.x() - x + 1) * wide + p.z() - z + 1;
  }

  private int height(ChunkPos p, Heightmap.Types type, int column) {
    return chunks.get(p).chunk.getHeight(type, column / 16, column % 16) + 1;
  }

  /** The game's blocks of a chunk in the engine's numbers. */
  private short[] numbers(ChunkPos p) {
    short[] ids = new short[256 * ny];
    Rig.blocks(chunks.get(p).chunk, ids);
    for (int k = 0; k < ids.length; k++) ids[k] = table.number[ids[k] & 0xffff];
    return ids;
  }

  private StaticCache2D<GenerationChunkHolder> around(ChunkPos p) {
    return StaticCache2D.create(p.x(), p.z(), Replay.REACH, (a, b) -> chunks.get(new ChunkPos(a, b)));
  }

  /** Whether a piece of a structure stands in the chunk. */
  private boolean built(ChunkPos p) {
    for (var e : chunks.get(p).chunk.getAllReferences().entrySet()) {
      for (long at : e.getValue()) {
        var start = chunks.get(ChunkPos.unpack(at)).chunk.getStartForStructure(e.getKey());
        if (start == null) continue;
        for (var piece : start.getPieces()) if (piece.getBoundingBox().intersects(p.getMinBlockX(), p.getMinBlockZ(), p.getMaxBlockX(), p.getMaxBlockZ())) return true;
      }
    }
    return false;
  }

  // ---- what is left behind besides blocks, one line each ----

  private Set<String> game(ChunkPos p) {
    Set<String> all = new TreeSet<>();
    for (var q : ChunkPos.rangeClosed(p, 1).toList()) {
      var c = (ProtoChunk) chunks.get(q).chunk;
      var ticks = c.getTicksForSerialization(0);
      for (var t : ticks.fluids()) all.add(t.pos().toShortString() + " " + BuiltInRegistries.FLUID.getKey(t.type()));
      for (var t : ticks.blocks()) all.add(t.pos().toShortString() + " " + BuiltInRegistries.BLOCK.getKey(t.type()));
      var later = c.getPostProcessing();
      for (int s = 0; s < later.length; s++) {
        if (later[s] == null) continue;
        for (short at : later[s]) all.add(ProtoChunk.unpackOffsetCoordinates(at, c.getSectionYFromSectionIndex(s), q).toShortString() + " look");
      }
      for (var e : c.getEntities()) all.add(e.getStringOr("id", "") + " " + e.get("Pos") + " " + e.get("Rotation") + " " + e.get("beam_target"));
      for (var at : c.getBlockEntitiesPos()) {
        String more = Mirror.extra(c.getBlockEntityNbtForSaving(at, level.registryAccess()));
        if (!more.isEmpty()) all.add(at.toShortString() + more);
      }
    }
    return all;
  }

  private Set<String> engine() throws Throwable {
    Set<String> all = new TreeSet<>();
    int[] t = engine.later();
    for (int i = 0; i < t.length; i += 5) {
      String at = t[i] + ", " + t[i + 1] + ", " + t[i + 2];
      if (t[i + 3] < 0) all.add(at + " look");
      else if (t[i + 4] == 1) all.add(at + " " + BuiltInRegistries.FLUID.getKey(states[t[i + 3]].getFluidState().getType()));
      else all.add(at + " " + BuiltInRegistries.BLOCK.getKey(states[t[i + 3]].getBlock()));
    }
    t = engine.extras();
    for (int i = 0; i < t.length; i += 9) {
      String to = (t[i + 7] & 1) == 0 ? "null" : "[I;" + t[i + 4] + "," + t[i + 5] + "," + t[i + 6] + "]";
      if (t[i] == 1) all.add("minecraft:end_crystal [" + (t[i + 1] + 0.5) + "d," + (double) t[i + 2] + "d," + (t[i + 3] + 0.5) + "d] [" + Float.intBitsToFloat(t[i + 8]) + "f,0.0f] " + to);
      else all.add(Mirror.extra(t, i));
    }
    return all;
  }

  // ---- the run ----

  private void run() throws Throwable {
    for (int turn = 0; turn < turns.count(); turn++) {
      // Chunks of one turn never touch the same blocks, so they are compared together.
      List<ChunkPos> built = new ArrayList<>(), lost = new ArrayList<>();
      engine.take(blocksBefore, topsBefore);
      Set<String> want = new TreeSet<>(), before = new HashSet<>();
      for (var p : Rig.square(x, z, side)) {
        if (turns.of(p) != turn) continue;
        boolean left = built(p);
        var old = game(p);
        long t = System.nanoTime();
        replay.step.apply(replay.context, around(p), chunks.get(p).chunk).get();
        long took = System.nanoTime() - t;
        if (left) {
          built.add(p);
          continue;
        }
        t = System.nanoTime();
        int done = engine.decorate(p.x(), p.z());
        long mine = System.nanoTime() - t;
        if (done != FeatureEngine.DONE) {
          if (done == FeatureEngine.REFUSED) refused++;
          else strayed++;
          lost.add(p);
          continue;
        }
        gameNanos += took;
        engineNanos += mine;
        decorated++;
        note(p);
        want.addAll(game(p));
        before.addAll(old);
      }
      structures += built.size();
      var got = engine();
      got.removeAll(before);
      want.removeAll(before);
      others += want.size();
      for (var s : want) if (!got.contains(s)) say("only the game leaves " + s);
      for (var s : got) if (!want.contains(s)) say("only the engine leaves " + s);
      engine.take(blocks, tops);
      // Where the engine gave up nothing may have changed.
      for (var p : lost) for (var q : ChunkPos.rangeClosed(p, 1).toList()) unchanged(q);
      Set<ChunkPos> skip = new HashSet<>();
      for (var p : built) ChunkPos.rangeClosed(p, 1).forEach(skip::add);
      for (var p : lost) ChunkPos.rangeClosed(p, 1).forEach(skip::add);
      for (var q : Rig.square(x - 1, z - 1, wide)) compare(q, skip.contains(q));
      engine.load(frame, blocks, surface, floor, biomes);
    }
  }

  private void unchanged(ChunkPos q) {
    long at = index(q) * 512, size = 512L * ny;
    if (blocks.asSlice(at * ny, size).mismatch(blocksBefore.asSlice(at * ny, size)) >= 0) say("the engine has left blocks behind in chunk " + q);
    for (int m = 0; m < Mirror.MAPS.length; m++) {
      long map = 512L * m * wide * wide + at;
      if (tops.asSlice(map, 512).mismatch(topsBefore.asSlice(map, 512)) >= 0) say("the engine has left heights behind in chunk " + q);
    }
  }

  private void note(ChunkPos p) {
    var numbers = new BitSet();
    for (long k = index(p) * 256 * ny, end = k + 256L * ny; k < end; k++) numbers.set(biomes.get(ValueLayout.JAVA_BYTE, k) & 255);
    engine.biomes.forEach((b, i) -> {
      if (numbers.get(i)) SEEN.merge(name(b), 1, Integer::sum);
    });
  }

  private static String name(Holder<Biome> b) {
    return b.unwrapKey().orElseThrow().identifier().getPath();
  }

  private void say(String what) {
    wrong++;
    if (shown++ < 30) System.out.println("  " + what);
  }

  /** Compares one chunk and gives the engine the game's blocks, so that one mistake counts once. */
  private void compare(ChunkPos q, boolean skip) {
    short[] want = numbers(q);
    long first = 256L * ny * index(q);
    Map<String, Integer> kinds = new TreeMap<>();
    String where = "";
    for (int k = 0; k < want.length; k++) {
      short got = blocks.getAtIndex(S, first + k);
      if (want[k] == got) continue;
      blocks.setAtIndex(S, first + k, want[k]);
      if (skip) continue;
      if (kinds.isEmpty()) where = (q.getMinBlockX() + k / ny / 16) + " " + (level.getMinY() + k % ny) + " " + (q.getMinBlockZ() + k / ny % 16);
      kinds.merge(states[want[k] & 0xffff] + " but " + states[got & 0xffff], 1, Integer::sum);
      wrong++;
    }
    if (!kinds.isEmpty()) bad.add(q);
    if (!kinds.isEmpty() && shown++ < 30) System.out.println("  chunk " + q + ", first at " + where + ": " + kinds);
    if (skip) return;
    for (int m = 0; m < Mirror.MAPS.length; m++) {
      for (int k = 0; k < 256; k++) {
        int game = height(q, Mirror.MAPS[m], k), got = tops.getAtIndex(S, ((long) m * wide * wide + index(q)) * 256 + k);
        if (game != got) say(Mirror.MAPS[m] + " of column " + k + " in chunk " + q + ": game " + game + ", engine " + got);
      }
    }
  }

  public static void main(String[] a) throws Throwable {
    Thread.currentThread().setUncaughtExceptionHandler((t, e) -> {
      e.printStackTrace();
      Runtime.getRuntime().halt(1);
    });
    int side = Integer.parseInt(a[1]);
    var rig = new Rig(Path.of("").toAbsolutePath(), Long.parseLong(a[2]), Integer.getInteger("port", 0));
    var table = new LightTable();
    var level = rig.level(a[3]);
    var engine = new FeatureEngine(Path.of(a[0]).toAbsolutePath(), table, level);
    var turns = Turns.of(Path.of(a[0]));
    boolean complete = true;
    for (int s = 0; s < engine.steps.size(); s++) {
      for (int i = 0; i < engine.steps.get(s).size(); i++) {
        if (engine.refusal(s, i).isEmpty()) continue;
        complete = false;
        System.out.printf("DIMENSION step %d, feature %d is refused: %s%n", s, i, engine.refusal(s, i));
      }
    }
    record Square(String kind, int x, int z) {}
    List<Square> squares = new ArrayList<>();
    for (int i = 4; i < a.length; i += 3) {
      int x = Integer.parseInt(a[i + 1]), z = Integer.parseInt(a[i + 2]);
      if (!a[i].equals("biomes")) {
        squares.add(new Square(a[i] + " ground", x, z));
        continue;
      }
      for (var b : engine.biomes.keySet().stream().sorted(Comparator.comparing(DimensionProof::name)).toList()) {
        var found = level.getChunkSource().getGenerator().getBiomeSource().findClosestBiome3d(new BlockPos(x * 16, 40, z * 16), 30000, 64, 32, h -> h.equals(b), level.getChunkSource().randomState(), level);
        if (found == null) System.out.println("DIMENSION no " + name(b) + " near " + x + " " + z);
        else squares.add(new Square(name(b), (found.getFirst().getX() >> 4) - side / 2, (found.getFirst().getZ() >> 4) - side / 2));
      }
    }
    long wrong = 0, chunks = 0, bad = 0, given = 0;
    var taken = new HashSet<ChunkPos>();
    for (var s : squares) {
      // A square that overlaps another one would tell nothing new.
      if (Rig.square(s.x, s.z, side).stream().anyMatch(taken::contains)) continue;
      taken.addAll(Rig.square(s.x, s.z, side));
      var proof = new DimensionProof(rig, level, engine, table, turns, s.x, s.z, side, s.kind.startsWith("made-up"));
      proof.run();
      // An engine that knows all features of a dimension has to do all its chunks.
      if (complete) proof.wrong += proof.strayed;
      wrong += proof.wrong;
      chunks += proof.decorated;
      bad += proof.bad.size();
      given += proof.strayed;
      System.out.printf("DIMENSION %s, seed %s, %s from chunk %s %s: %d chunks by the engine alone, %d with structures, %d with refused features and %d with something not known left to the game, %d other things left, %d wrong; engine %.1f us, game %.1f us per chunk%n",
          a[3], a[2], s.kind, s.x, s.z, proof.decorated, proof.structures, proof.refused, proof.strayed, proof.others, proof.wrong, proof.engineNanos / 1e3 / Math.max(1, proof.decorated), proof.gameNanos / 1e3 / Math.max(1, proof.decorated));
      proof.arena.close();
    }
    System.out.printf("DIMENSION chunks by biome: %s%n", SEEN);
    var never = new TreeSet<>(engine.biomes.keySet().stream().map(DimensionProof::name).toList());
    never.removeAll(SEEN.keySet());
    System.out.printf("DIMENSION %d of %d biomes met, not %s%n", SEEN.size(), engine.biomes.size(), never);
    System.out.printf("DIMENSION %s in all, %d chunks by the engine alone, %d given back, %d with blocks that differ, %d wrong%n", a[3], chunks, given, bad, wrong);
    System.out.flush();
    Runtime.getRuntime().halt(wrong == 0 ? 0 : 1);
  }
}
