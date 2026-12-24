import java.lang.foreign.*;
import java.nio.channels.FileChannel;
import java.nio.file.*;

/** Compares the native light with squares of chunks that {@link Rig#dump} wrote. For work on the engine. */
public final class LightCheck {
  /** One square of the real game: its blocks, and its light as the game stores it. */
  record Square(int x, int z, int side, int minY, int ny, boolean sky, MemorySegment blocks, MemorySegment light) {
    static Square of(Path file, Arena arena) throws Exception {
      try (var in = FileChannel.open(file)) {
        var all = in.map(FileChannel.MapMode.READ_ONLY, 0, in.size(), arena);
        int[] h = all.asSlice(0, 32).toArray(ValueLayout.JAVA_INT);
        long blocks = 512L * h[2] * h[2] * h[4];
        return new Square(h[0], h[1], h[2], h[3], h[4], h[5] == 1, all.asSlice(32, blocks), all.asSlice(32 + blocks));
      }
    }

    int sections() {
      return ny / 16 + 2;
    }

    /** Where a section starts in the game's light: a flag, then 2,048 bytes. {@code layer} 0 is the sky. */
    long at(int layer, int cx, int cz, int s) {
      return (((long) layer * side + cx) * side + cz) * sections() * 2049 + s * 2049L;
    }
  }

  /** Results of one region, ready to compare. */
  static final class Result {
    final MemorySegment kinds, light;
    final int side, sections;

    Result(Arena arena, int side, int sections) {
      this.side = side;
      this.sections = sections;
      int n = (side - 2) * (side - 2) * sections * 2;
      kinds = arena.allocate(n);
      light = arena.allocate(2048L * n, 64);
    }

    int at(int layer, int cx, int cz, int s) {
      return (((cx - 1) * (side - 2) + cz - 1) * 2 + layer) * sections + s;
    }

    int kind(int layer, int cx, int cz, int s) {
      return kinds.get(ValueLayout.JAVA_BYTE, at(layer, cx, cz, s));
    }

    /** The light of a block, or -1 in a section without light. {@code i} counts x, then z, then y. */
    int level(int layer, int cx, int cz, int s, int i) {
      return switch (kind(layer, cx, cz, s)) {
        case LightEngine.ABSENT -> -1;
        case LightEngine.DARK -> 0;
        case LightEngine.BRIGHT -> 15;
        default -> light.get(ValueLayout.JAVA_BYTE, at(layer, cx, cz, s) * 2048L + i / 2) >> i % 2 * 4 & 15;
      };
    }
  }

  static long compare(Square q, Result r, String name) {
    long[] wrong = new long[2], sections = new long[2], stored = new long[2], chunks = new long[2];
    long[] kinds = new long[4];
    int shown = 0;
    for (int layer = 0; layer < 2; layer++) {
      for (int cx = 1; cx < q.side - 1; cx++) {
        for (int cz = 1; cz < q.side - 1; cz++) {
          boolean bad = false;
          for (int s = 0; s < q.sections(); s++) {
            long at = q.at(layer, cx, cz, s);
            boolean there = q.light.get(ValueLayout.JAVA_BYTE, at) == 1;
            int kind = r.kind(layer, cx, cz, s);
            if (layer == 0) kinds[kind]++;
            if (there != (kind != LightEngine.ABSENT)) {
              stored[layer]++;
              bad = true;
              continue;
            }
            if (!there) continue;
            int n = 0;
            for (int i = 0; i < 4096; i++) {
              int game = q.light.get(ValueLayout.JAVA_BYTE, at + 1 + i / 2) >> i % 2 * 4 & 15, mine = r.level(layer, cx, cz, s, i);
              if (game == mine) continue;
              if (n++ == 0 && shown++ < 12) {
                System.out.printf("  %s %s chunk %d %d, section %d, x %d y %d z %d: game %d, engine %d%n", name, layer == 0 ? "sky" : "block", cx, cz, s - 1, i & 15, i >> 8, i >> 4 & 15, game, mine);
              }
            }
            wrong[layer] += n;
            if (n > 0) {
              sections[layer]++;
              bad = true;
            }
          }
          if (bad) chunks[layer]++;
        }
      }
    }
    System.out.printf("LIGHT %s: %d chunks; sky %d blocks wrong in %d sections, %d stored wrongly, %d chunks; block %d in %d, %d, %d; sky sections absent %d dark %d bright %d mixed %d%n",
        name, (q.side - 2) * (q.side - 2), wrong[0], sections[0], stored[0], chunks[0], wrong[1], sections[1], stored[1], chunks[1], kinds[0], kinds[1], kinds[2], kinds[3]);
    return wrong[0] + wrong[1] + stored[0] + stored[1];
  }

  public static void main(String[] a) throws Throwable {
    Game.boot();
    var table = new LightTable();
    try (var engine = new LightEngine(Path.of(a[0]), table); Arena arena = Arena.ofConfined()) {
      for (int i = 1; i < a.length; i++) {
        var q = Square.of(Path.of(a[i]), arena);
        var r = new Result(arena, q.side, q.sections());
        // A copy that is in memory for sure, so that the time is the engine's.
        var blocks = arena.allocate(q.blocks.byteSize(), 64).copyFrom(q.blocks);
        var numbered = table.numbered(blocks, arena);
        var tops = table.tops(numbered, q.ny, arena);
        for (int k = 0; k < 3; k++) {
          long t = System.nanoTime();
          engine.region(numbered, tops, q.side, q.side, q.ny, q.sky, r.kinds, r.light);
          t = System.nanoTime() - t;
          if (k == 2) System.out.printf("LIGHT %s: %.1f us per finished chunk%n", Path.of(a[i]).getFileName(), t / 1e3 / ((q.side - 2) * (q.side - 2)));
        }
        String name = Path.of(a[i]).getFileName().toString();
        compare(q, r, name + " against the server");
        var game = new GameLight(blocks, q.side, q.side, q.minY, q.ny, q.sky);
        var light = arena.allocate(q.light.byteSize());
        var again = new Square(q.x, q.z, q.side, q.minY, q.ny, q.sky, blocks, light);
        long[] t = {0};
        for (int[] way : new int[][] {{0, 1 << 30}, {1, 1 << 30}, {2, 1}, {3, 1}, {4, 9}}) {
          game.write(game.run(way[0], way[1], t), light);
          System.out.printf("LIGHT the game's engine, order %d, %d at a time: %.1f us per chunk%n", way[0], way[1], t[0] / 1e3 / (q.side * q.side));
          compare(again, r, name + " against that");
        }
      }
    }
  }
}
