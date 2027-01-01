import java.lang.foreign.*;
import java.nio.file.*;
import java.util.*;
import java.util.function.IntPredicate;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.chunk.status.ChunkStatus;

/**
 * Compares every light value of the engine with the game's.
 *
 *   LightProof LIBRARY cases           made-up worlds against the game's light engine
 *   LightProof LIBRARY server SIDE     SIDE x SIDE chunks of each dimension, made and lit by a real server in the working directory
 *
 * Ends with 0 only if nothing differs.
 */
public final class LightProof {
  private static final int SIDE = 4;
  private static long wrong, chunks;
  private static LightTable table;

  public static void main(String[] a) throws Throwable {
    Thread.currentThread().setUncaughtExceptionHandler((t, e) -> {
      e.printStackTrace();
      Runtime.getRuntime().halt(1);
    });
    Path library = Path.of(a[0]).toAbsolutePath();
    if (a[1].equals("cases")) {
      Game.boot();
      table = new LightTable();
      try (var engine = new LightEngine(library, table)) {
        cases(engine);
      }
    } else {
      var rig = new Rig(Path.of("").toAbsolutePath(), 7, 26140);
      table = new LightTable();
      try (var engine = new LightEngine(library, table)) {
        for (String name : Rig.DIMENSIONS) server(rig, engine, name, Integer.parseInt(a[2]) + 2);
      }
    }
    System.out.printf("LIGHT %d chunks, %d values or sections wrong%n", chunks, wrong);
    // The threads of a server would keep the process alive.
    Runtime.getRuntime().halt(wrong == 0 ? 0 : 1);
  }

  // ---- a real server ----

  static void server(Rig rig, LightEngine engine, String name, int side) throws Throwable {
    var level = rig.level(name);
    int x = name.equals("the_end") ? 80 : -20, z = 40;
    // The game lights a chunk while the blocks around it can still change, and does not always notice.
    // So the light is asked for last, when everything it depends on is final.
    rig.stage(level, Rig.square(x - 2, z - 2, side + 4), ChunkStatus.FEATURES);
    rig.stage(level, Rig.square(x - 1, z - 1, side + 2), ChunkStatus.INITIALIZE_LIGHT);
    rig.generate(level, Rig.square(x, z, side), side * side);
    Path file = Path.of(name + ".light").toAbsolutePath();
    rig.on(() -> {
      Rig.dump(level, x, z, side, file);
      return null;
    });
    try (Arena arena = Arena.ofConfined()) {
      var q = LightCheck.Square.of(file, arena);
      var r = new LightCheck.Result(arena, side, q.sections());
      var numbered = table.numbered(q.blocks(), arena);
      engine.region(numbered, table.tops(numbered, q.ny(), arena), side, side, q.ny(), q.sky(), r.kinds, r.light);
      wrong += LightCheck.compare(q, r, "server, " + name);
      chunks += (side - 2) * (side - 2);
    }
    Files.delete(file);
  }

  // ---- made-up worlds ----

  interface World {
    /** The state at a place; heights count from 0. */
    int state(Random r, int x, int y, int z);
  }

  private static int[] states(IntPredicate which) {
    return java.util.stream.IntStream.range(0, Block.BLOCK_STATE_REGISTRY.size()).filter(which).toArray();
  }

  private static int one(Random r, int[] from) {
    return from[r.nextInt(from.length)];
  }

  static void cases(LightEngine engine) throws Throwable {
    int[] all = states(i -> true);
    int[] outlined = states(i -> Block.stateById(i).canOcclude() && Block.stateById(i).useShapeForLightOcclusion());
    int[] lamps = states(i -> Block.stateById(i).getLightEmission() > 0);
    int[] dim = states(i -> Block.stateById(i).getLightDampening() == 1);
    int stone = Block.getId(Blocks.STONE.defaultBlockState()), glass = Block.getId(Blocks.GLASS.defaultBlockState());
    int slab = Block.getId(Blocks.STONE_SLAB.defaultBlockState()), snow = Block.getId(Blocks.SNOW.defaultBlockState());
    int farmland = Block.getId(Blocks.FARMLAND.defaultBlockState());
    Map<String, World> worlds = new LinkedHashMap<>();
    worlds.put("every state, thin", (r, x, y, z) -> r.nextInt(8) == 0 ? one(r, all) : 0);
    worlds.put("every state, dense", (r, x, y, z) -> r.nextInt(3) != 0 ? one(r, all) : 0);
    worlds.put("slabs, stairs and other outlines", (r, x, y, z) -> r.nextInt(3) != 0 ? one(r, outlined) : r.nextInt(200) == 0 ? one(r, lamps) : 0);
    worlds.put("ground under slabs, snow and farmland", (r, x, y, z) -> {
      int top = 60 + (x * 7 + z * 13) % 5;
      return y < top ? (r.nextInt(6) == 0 ? 0 : stone) : y == top ? new int[] {slab, snow, farmland, 0, one(r, outlined)}[r.nextInt(5)] : 0;
    });
    worlds.put("leaves, water and glass", (r, x, y, z) -> y < 90 && r.nextInt(3) != 0 ? r.nextInt(4) == 0 ? glass : one(r, dim) : 0);
    worlds.put("lamps on every border", (r, x, y, z) -> {
      boolean edge = (x + 1) % 16 < 2 || (z + 1) % 16 < 2 || (y + 1) % 16 < 2;
      return edge && r.nextInt(60) == 0 ? one(r, lamps) : r.nextInt(3) == 0 ? stone : 0;
    });
    worlds.put("tall shafts and long tunnels", (r, x, y, z) -> {
      if (x % 7 == 3 && z % 5 == 2) return y == 3 ? one(r, lamps) : 0;
      return y % 9 == 4 && (x % 7 == 3 || z % 5 == 2) && r.nextInt(12) != 0 ? 0 : stone;
    });
    worlds.put("islands far apart", (r, x, y, z) -> {
      // Few blocks in much air leave sections without light between them, below and beside them.
      long cell = new Random((x / 5 * 31L + z / 5) * 131 + y / 4).nextLong();
      return Math.floorMod(cell, 400) == 0 && r.nextInt(5) != 0 ? r.nextInt(30) == 0 ? one(r, all) : stone : 0;
    });
    // The edge of the roof is in one chunk, a block far below two chunks further: between them light falls through a hole.
    worlds.put("one roof over nothing, east", (r, x, y, z) -> y == 200 && x >= 10 || y == 120 && x == 36 && z == 24 ? stone : 0);
    worlds.put("one roof over nothing, west", (r, x, y, z) -> y == 200 && x < 54 || y == 70 && x == 27 && z == 40 ? stone : 0);
    worlds.put("one roof over nothing, south", (r, x, y, z) -> y == 168 && z >= 8 || y == 90 && z == 33 && x % 20 == 3 ? stone : 0);
    worlds.put("one roof over nothing, north", (r, x, y, z) -> y == 200 && z < 50 && x % 23 != 5 || y == 100 && z == 30 && x == 20 ? stone : 0);
    for (int k = 0; k < 6; k++) {
      int salt = k;
      worlds.put("islands above islands, " + k, (r, x, y, z) -> {
        if (y % 48 != 40 - (x / 21 + z / 21) % 3 * 5) return 0;
        var cell = new Random(((x / 21 * 31L + z / 21) * 31 + y / 48) * 31 + salt);
        cell.nextInt();
        int kind = cell.nextInt(6);
        return kind < 2 ? stone : kind == 2 && x % 21 == 10 && z % 21 == 10 ? stone : 0;
      });
    }
    worlds.put("blocks at the top and the bottom", (r, x, y, z) -> y < 2 || y > 253 ? r.nextInt(3) == 0 ? one(r, all) : 0 : 0);
    worlds.put("nothing", (r, x, y, z) -> 0);
    worlds.put("only stone", (r, x, y, z) -> stone);
    for (var w : worlds.entrySet()) {
      for (int seed = 1; seed <= 4; seed++) {
        // Heights and sky as in the Overworld, the Nether and the End.
        int ny = seed % 2 == 0 ? 256 : 384;
        one(engine, w.getKey() + ", " + ny + (seed == 4 ? " without sky" : ""), w.getValue(), seed, ny, seed != 4);
      }
    }
  }

  static void one(LightEngine engine, String name, World world, int seed, int ny, boolean sky) throws Throwable {
    try (Arena arena = Arena.ofConfined()) {
      var blocks = arena.allocate(512L * ny * SIDE * SIDE, 64);
      var r = new Random(seed);
      for (int c = 0; c < SIDE * SIDE; c++) {
        for (int i = 0; i < 256 * ny; i++) {
          int state = world.state(r, c / SIDE * 16 + i / ny / 16, i % ny, c % SIDE * 16 + i / ny % 16);
          blocks.set(ValueLayout.JAVA_SHORT, 512L * ny * c + 2L * i, (short) state);
        }
      }
      var got = new LightCheck.Result(arena, SIDE, ny / 16 + 2);
      var numbered = table.numbered(blocks, arena);
      engine.region(numbered, table.tops(numbered, ny, arena), SIDE, SIDE, ny, sky, got.kinds, got.light);
      var game = new GameLight(blocks, SIDE, SIDE, 0, ny, sky);
      long size = 2L * SIDE * SIDE * (ny / 16 + 2) * 2049;
      var want = new LightCheck.Square(0, 0, SIDE, 0, ny, sky, blocks, arena.allocate(size));
      game.write(game.run(0, 1 << 30, new long[1]), want.light());
      wrong += LightCheck.compare(want, got, name);
      chunks += (SIDE - 2) * (SIDE - 2);
      if (!name.startsWith("islands") && !name.startsWith("one roof")) return;
      // Here the game's own answer could depend on the order in which it lights chunks.
      var other = arena.allocate(size);
      int unsure = 0;
      for (int order = 1; order < 4; order++) {
        game.write(game.run(order, order == 1 ? 1 << 30 : 1, new long[1]), other);
        for (long at = 0; at < size; at++) if (other.get(ValueLayout.JAVA_BYTE, at) != want.light().get(ValueLayout.JAVA_BYTE, at)) unsure++;
      }
      System.out.printf("  the game itself: %d bytes differ over three other orders of chunks%n", unsure);
    }
  }
}
