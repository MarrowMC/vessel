import com.google.gson.*;
import java.lang.foreign.*;
import java.nio.file.Path;
import java.util.*;
import net.minecraft.core.registries.Registries;
import net.minecraft.world.level.levelgen.Beardifier;
import net.minecraft.world.level.levelgen.densityfunction.*;

/**
 * Compares the engine with the game's own classes, value by value.
 *
 * <pre>
 * Proof LIBRARY functions      every registered density function on random grids, bit for bit
 * Proof LIBRARY chunks COUNT   every block, flow mark, ore and biome of COUNT chunks per world
 * Proof LIBRARY surface COUNT  every block after the rules and after the carvers, and the height maps
 * Proof LIBRARY threads        threads that start on one program at the same moment
 * </pre>
 */
public final class Proof {
  static final long[] SEEDS = {120265299357559L, -4172144997902289642L, 0L, 1L};
  /** World preset, dimension, noise settings if not the preset's own. */
  static final String[][] WORLDS = {
    {"normal", "overworld", null}, {"normal", "the_nether", null}, {"normal", "the_end", null},
    {"large_biomes", "overworld", null}, {"amplified", "overworld", null},
    {"normal", "overworld", "caves"}, {"normal", "the_nether", "floating_islands"}
  };

  /** The game redirects System.out to its log. */
  static final java.io.PrintStream OUT = System.out;

  static Engine engine;
  static long chunks, blocks, biomes, wrong;

  public static void main(String[] a) throws Throwable {
    engine = new Engine(Path.of(a[0]).toAbsolutePath());
    Game.boot();
    switch (a[1]) {
      case "functions" -> functions();
      case "threads" -> threads();
      case "surface" -> Ground.surface(Integer.parseInt(a[2]));
      default -> worlds(Integer.parseInt(a[2]));
    }
    OUT.println(wrong == 0 ? "PROOF HOLDS" : "PROOF FAILS");
    System.exit(wrong == 0 ? 0 : 1);
  }

  // ---- functions ----

  static void functions() throws Throwable {
    var d = Game.Dimension.of("normal", "overworld", null, SEEDS[0]);
    JsonObject doc = Game.document(d);
    JsonObject router = doc.getAsJsonObject("settings").getAsJsonObject("noise_router");
    long all = 0;
    Random r = new Random(5);
    for (var e : Game.registries.lookupOrThrow(Registries.DENSITY_FUNCTION).listElements().sorted(Comparator.comparing(h -> h.key().identifier())).toList()) {
      String name = e.key().identifier().toString();
      router.addProperty("temperature", name);
      long program;
      try {
        program = engine.compile(doc.toString(), SEEDS[0]);
      } catch (Engine.Unsupported u) {
        OUT.printf("%-56s unsupported: %s%n", name, u.getMessage());
        wrong++;
        continue;
      }
      long worker = engine.worker(program);
      long bad = 0, count = 0;
      String first = "";
      for (int i = 0; i < 60; i++) {
        var v = grid(r, i);
        var want = DensityBuffer.createUnpooled(v.size());
        d.random.samplersWithContext(SamplerContext.builder().enableCaches().build()).get(e.value()).sampleVolume(want, v);
        try (Arena arena = Arena.ofConfined()) {
          var got = arena.allocate(4L * v.size(), 64);
          int[] g = {v.sizeX(), v.sizeY(), v.sizeZ(), v.minBlockX(), v.minBlockY(), v.minBlockZ(), v.stepBlockX(), v.stepBlockY(), v.stepBlockZ()};
          engine.sample(worker, 0, g, got);
          for (int k = 0; k < v.size(); k++) {
            float x = got.getAtIndex(ValueLayout.JAVA_FLOAT, k), y = want.get(k);
            count++;
            if (Float.floatToRawIntBits(x) != Float.floatToRawIntBits(y) && bad++ == 0) first = v + " [" + k + "] game " + y + " engine " + x;
          }
        }
      }
      engine.close(program, worker);
      OUT.printf("%-56s %7d values, %d wrong %s%n", name, count, bad, first);
      wrong += bad;
      all += count;
    }
    OUT.printf("%d values, %d wrong%n", all, wrong);
  }

  static DensityVolume grid(Random r, int i) {
    int reach = i % 3 == 0 ? 200 : i % 3 == 1 ? 100_000 : 29_000_000;
    int s = i % 4 == 0 ? 1 : 4, sy = i % 4 == 0 ? 1 : i % 4 == 1 ? 8 : 4;
    int ny = i % 5 == 0 ? 1 : 1 + r.nextInt(48);
    int x = (r.nextInt(2 * reach) - reach) / s * s, z = (r.nextInt(2 * reach) - reach) / s * s, y = (r.nextInt(300) - 64) / sy * sy;
    return new DensityVolume(1 + r.nextInt(6), ny, 1 + r.nextInt(6), x, y, z, s, sy, s);
  }

  // ---- chunks ----

  /** Around the origin, a few thousand blocks out, and at the edge of the world, on both sides of zero. */
  static int[] place(Random r, int i) {
    int edge = 30_000_000 / 16;
    if (i % 4 == 0) return new int[] {r.nextInt(64) - 32, r.nextInt(64) - 32};
    if (i % 4 != 3) return new int[] {r.nextInt(4000) - 2000, r.nextInt(4000) - 2000};
    int far = edge - 1 - r.nextInt(400), side = r.nextInt(2 * edge) - edge;
    return switch (r.nextInt(4)) {
      case 0 -> new int[] {far, side};
      case 1 -> new int[] {-far, side};
      case 2 -> new int[] {side, far};
      default -> new int[] {-far, -far};
    };
  }

  static void worlds(int count) throws Throwable {
    for (String[] w : WORLDS) {
      for (long seed : SEEDS) {
        // The biome search remembers its last result per thread, so every world starts a new one.
        Throwable[] error = {null};
        Thread t = new Thread(() -> {
          try {
            world(w, seed, count);
          } catch (Throwable e) {
            error[0] = e;
          }
        });
        t.start();
        t.join();
        if (error[0] != null) throw error[0];
      }
    }
    OUT.printf("%d chunks, %d blocks, %d biomes, %d wrong%n", chunks, blocks, biomes, wrong);
  }

  static void world(String[] name, long seed, int count) throws Throwable {
    var d = Game.Dimension.of(name[0], name[1], name[2], seed);
    long program = engine.compile(Game.document(d).toString(), seed);
    long worker = engine.worker(program);
    Random r = new Random(seed ^ Arrays.hashCode(name));
    Reference want = new Reference(d);
    long[] seen = new long[256];
    long bad = 0, badBiomes = 0, badDug = 0;
    long hash = net.minecraft.world.level.biome.BiomeManager.obfuscateSeed(seed);
    int quarts = d.heights.getHeight() / 4 + 2;
    String first = "";
    try (Arena arena = Arena.ofConfined()) {
      var got = arena.allocate(want.blocks.length, 64);
      var ids = arena.allocate(2L * want.biomes.length, 64);
      var shape = arena.allocate(4L * want.blocks.length, 64);
      var near = arena.allocate(72L * quarts, 64);
      var cell = arena.allocate(12, 4);
      var picks = arena.allocate(256L * d.heights.getHeight(), 64);
      int[] at = null;
      for (int i = 0; i < count; i++) {
        // Every second chunk lies next to the one before, because the engine keeps what neighbours share.
        at = i % 2 == 0 ? place(r, i / 2) : r.nextBoolean() ? new int[] {at[0] + 1, at[1]} : new int[] {at[0], at[1] - 1};
        MemorySegment beard = MemorySegment.NULL;
        Beardifier buildings = null;
        if (i % 5 == 4) {
          var v = d.volume(at[0], at[1]);
          buildings = Game.buildings(r, v);
          var values = DensityBuffer.createUnpooled(v.size());
          buildings.sampleVolume(SamplerContext.EMPTY_UNCACHED, values, v);
          MemorySegment.copy(values.asArrayUnsafe(), 0, shape, ValueLayout.JAVA_FLOAT, 0, v.size());
          beard = shape;
        }
        want.biomes(at[0], at[1]);
        want.blocks(at[0], at[1], buildings);
        engine.blocks(worker, at[0], at[1], beard, got);
        for (int k = 0; k < want.blocks.length; k++) {
          int x = got.get(ValueLayout.JAVA_BYTE, k) & 255, y = want.blocks[k] & 255;
          seen[y]++;
          if (x != y && bad++ == 0) first += String.format(" [chunk %d %d block %d: game %x engine %x]", at[0], at[1], k, y, x);
        }
        for (int k = 0; k < want.dug.length; k++) {
          int n = k * Reference.DUG_STEP, h = d.volume(0, 0).sizeY();
          int x = engine.dug(worker, at[0] * 16 + n / h / 16, d.volume(0, 0).blockY(n % h), at[1] * 16 + n / h % 16);
          if (x != want.dug[k] && badDug++ == 0) first += String.format(" [chunk %d %d dug %d: game %x engine %x]", at[0], at[1], n, want.dug[k], x);
        }
        badBiomes += zoom(d, want, worker, at, hash, near, cell, picks, r);
        if (engine.biomes(worker, at[0], at[1], ids)) {
          for (int k = 0; k < want.biomes.length; k++) {
            biomes++;
            int id = ids.getAtIndex(ValueLayout.JAVA_SHORT, k);
            if (d.biomeList.get(id) != want.biomes[k] && badBiomes++ == 0) first += " [chunk " + at[0] + " " + at[1] + " biome " + k + "]";
          }
        }
        chunks++;
        blocks += want.blocks.length;
      }
    }
    engine.close(program, worker);
    wrong += bad + badBiomes + badDug;
    long ores = 0, flows = 0;
    for (int k = Reference.VEIN; k < 256; k++) if (k < 128) ores += seen[k]; else flows += seen[k];
    OUT.printf("%-12s %-10s %-16s seed %20d: %d chunks, %d wrong blocks, %d wrong biomes, %d wrong dug blocks | air %d solid %d fluid %d lava %d ore %d flowing %d%s%n",
        name[0], name[1], name[2] == null ? "" : name[2], seed, count, bad, badBiomes, badDug, seen[0], seen[1], seen[2], seen[3], ores, flows, first);
  }

  // ---- threads ----

  /** Threads that start on one program at the same moment, as the chunk workers of a server do. */
  static void threads() throws Throwable {
    int many = 8, rounds = 2000;
    var d = Game.Dimension.of("normal", "the_end", null, SEEDS[0]);
    long program = engine.compile(Game.document(d).toString(), SEEDS[0]);
    byte[][] want = new byte[many][];
    for (int i = 0; i < many; i++) {
      Reference game = new Reference(d);
      game.blocks(i, 0, null);
      want[i] = game.blocks;
    }
    var start = new java.util.concurrent.CyclicBarrier(many);
    var bad = new java.util.concurrent.atomic.AtomicLong();
    var first = new java.util.concurrent.atomic.AtomicReference<Throwable>();
    Thread[] all = new Thread[many];
    for (int i = 0; i < many; i++) {
      int me = i;
      all[i] = new Thread(() -> {
        try (Arena arena = Arena.ofConfined()) {
          var got = arena.allocate(want[me].length, 64);
          for (int k = 0; k < rounds; k++) {
            start.await();
            try {
              long worker = engine.worker(program);
              engine.blocks(worker, me, 0, MemorySegment.NULL, got);
              if (got.mismatch(MemorySegment.ofArray(want[me])) >= 0) bad.incrementAndGet();
              engine.closeWorker(worker);
            } catch (Throwable e) {
              bad.incrementAndGet();
              first.compareAndSet(null, e);
            }
          }
        } catch (Exception e) {
          throw new IllegalStateException(e);
        }
      });
      all[i].start();
    }
    for (Thread t : all) t.join();
    engine.close(program);
    wrong += bad.get();
    OUT.printf("%d threads started %d times on one program: %d wrong %s%n", many, rounds, bad.get(), first.get() == null ? "" : first.get());
  }

  /** Biomes of blocks, from made-up cells with many borders. */
  static long zoom(Game.Dimension d, Reference game, long worker, int[] at, long seed, MemorySegment near, MemorySegment cell, MemorySegment picks, Random r) throws Throwable {
    int n = d.heights.getHeight() / 4 + 2, y0 = (d.heights.getMinY() >> 2) - 1, x0 = at[0] * 4 - 1, z0 = at[1] * 4 - 1, kinds = d.biomeList.size();
    int salt = r.nextInt();
    java.util.function.IntUnaryOperator id = k -> Math.floorMod((k / 9) * 31 + (k % 5 == 0 ? salt : 7), kinds);
    for (int k = 0; k < 36 * n; k++) near.setAtIndex(ValueLayout.JAVA_SHORT, k, (short) id.applyAsInt(k));
    cell.setAtIndex(ValueLayout.JAVA_INT, 0, x0);
    cell.setAtIndex(ValueLayout.JAVA_INT, 1, y0);
    cell.setAtIndex(ValueLayout.JAVA_INT, 2, z0);
    engine.zoom(worker, near, cell, seed, picks);
    var want = game.zoomed(at[0], at[1], (x, y, z) -> d.biomeList.get(id.applyAsInt(((x - x0) * 6 + z - z0) * n + y - y0)), seed);
    int h = d.heights.getHeight();
    long bad = 0;
    for (int k = 0; k < want.length; k++) {
      int pick = picks.get(ValueLayout.JAVA_BYTE, k), bx = k / h / 16 + 2, bz = k / h % 16 + 2, by = k % h + 2;
      int i = ((bx / 4 + (pick >> 2)) * 6 + bz / 4 + (pick & 1)) * n + by / 4 + (pick >> 1 & 1);
      biomes++;
      if (d.biomeList.get(id.applyAsInt(i)) != want[k]) bad++;
    }
    return bad;
  }
}
