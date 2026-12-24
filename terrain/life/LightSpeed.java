import java.lang.foreign.*;
import java.nio.file.*;
import java.util.*;

/**
 * Times the native light on squares that {@link Rig#dump} wrote.
 *
 *   LightSpeed LIBRARY[,LIBRARY] ROUNDS SIDE DUMP...
 *
 * Lights regions of SIDE x SIDE finished chunks, cut from the squares. Two libraries take turns.
 */
public final class LightSpeed {
  public static void main(String[] a) throws Throwable {
    Game.boot();
    var table = new LightTable();
    String[] libraries = a[0].split(",");
    int rounds = Integer.parseInt(a[1]), side = Integer.parseInt(a[2]) + 2;
    LightEngine[] engines = new LightEngine[libraries.length];
    for (int i = 0; i < engines.length; i++) engines[i] = new LightEngine(Path.of(libraries[i]), table);
    for (int f = 3; f < a.length; f++) {
      try (Arena arena = Arena.ofConfined()) {
        var q = LightCheck.Square.of(Path.of(a[f]), arena);
        long chunk = 512L * q.ny();
        // Several regions, so that no run finds its blocks in the cache of the run before.
        List<MemorySegment> regions = new ArrayList<>(), tops = new ArrayList<>();
        for (int x = 0; x + side <= q.side() && regions.size() < 9; x += side - 2) {
          for (int z = 0; z + side <= q.side() && regions.size() < 9; z += side - 2) {
            var region = arena.allocate(chunk * side * side, 64);
            for (int i = 0; i < side; i++) MemorySegment.copy(q.blocks(), chunk * ((long) (x + i) * q.side() + z), region, chunk * i * side, chunk * side);
            regions.add(table.numbered(region, arena));
            tops.add(table.tops(regions.getLast(), q.ny(), arena));
          }
        }
        var r = new LightCheck.Result(arena, side, q.sections());
        double[][] times = new double[engines.length][rounds];
        for (int k = -2; k < rounds; k++) {
          for (int e = 0; e < engines.length; e++) {
            long t = System.nanoTime();
            for (int i = 0; i < regions.size(); i++) engines[e].region(regions.get(i), tops.get(i), side, side, q.ny(), q.sky(), r.kinds, r.light);
            if (k >= 0) times[e][k] = (System.nanoTime() - t) / 1e3 / regions.size() / ((side - 2) * (side - 2));
          }
        }
        // The game on the same blocks, all chunks in one go: its fastest way.
        var game = new GameLight(q.blocks(), q.side(), q.side(), q.minY(), q.ny(), q.sky());
        double[] theirs = new double[8];
        for (int k = 0; k < theirs.length; k++) {
          long[] t = {0};
          game.run(0, 1 << 30, t);
          theirs[k] = t[0] / 1e3 / (q.side() * q.side());
        }
        Arrays.sort(theirs);
        System.out.printf("SPEED %s the game: best %.1f, middle %.1f us per chunk%n", Path.of(a[f]).getFileName(), theirs[0], theirs[4]);
        for (int e = 0; e < engines.length; e++) {
          Arrays.sort(times[e]);
          System.out.printf("SPEED %s %s, %d x %d: best %.1f, middle %.1f us per finished chunk%n", Path.of(a[f]).getFileName(), Path.of(libraries[e]).getFileName(), side - 2, side - 2, times[e][0], times[e][rounds / 2]);
        }
      }
    }
  }
}
