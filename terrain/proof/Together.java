import java.util.*;
import java.util.concurrent.*;
import java.util.function.Supplier;
import net.minecraft.core.Holder;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.levelgen.structure.*;

/**
 * Shows that threads that make starts at the same moment do not disturb each other in {@link StartMaker}, although the
 * game's own code does without it.
 *
 * <pre>
 * Together SEED ROUNDS THREADS
 *   for each kind that only the game lays out: some places, first by one thread alone, then by all threads at the same
 *   moment, without StartMaker and with it. It fails if one is wrong with it.
 * </pre>
 */
public final class Together {
  private record Place(Holder<StructureSet> set, ChunkPos at, String alone) {}

  public static void main(String[] a) throws Throwable {
    long seed = Long.parseLong(a[0]);
    int rounds = Integer.parseInt(a[1]), threads = Integer.parseInt(a[2]);
    Game.boot();
    Structures.boot();
    var pool = Executors.newFixedThreadPool(threads);
    long wrong = 0;
    for (String[] kind : new String[][] {{"the_nether", "nether_complexes", "fortress"}, {"overworld", "strongholds", "stronghold"}, {"the_end", "end_cities", "end_city"}, {"overworld", "woodland_mansions", "mansion"}}) {
      var game = new Structures.Reference(Game.Dimension.of("normal", kind[0], null, seed), kind[0], seed);
      var set = game.sets.stream().filter(s -> Structures.name(s).equals("minecraft:" + kind[1])).findFirst().orElseThrow();
      List<Place> places = new ArrayList<>();
      long nanos = 0;
      for (var at : Starts.places(game, set.value().placement(), new Random(seed), 4000)) {
        if (places.size() == 24) break;
        long t = System.nanoTime();
        String text = text(game, set, at);
        if (text.contains("minecraft:" + kind[2])) {
          nanos += System.nanoTime() - t;
          places.add(new Place(set, at, text));
        }
      }
      long bare = race(pool, threads, rounds, places, p -> () -> text(game, p.set, p.at));
      long kept = race(pool, threads, rounds, places, p -> () -> StartMaker.alone(p.set.value(), () -> text(game, p.set, p.at)));
      wrong += kept + (places.isEmpty() ? 1 : 0);
      System.out.printf("%s: %d places, %.2f ms each; of %d made by %d threads at the same moment %d are wrong in the plain game, %d one at a time%n", kind[2], places.size(), nanos / 1e6 / Math.max(1, places.size()), rounds * threads,
          threads, bare, kept);
    }
    System.out.println(wrong == 0 ? "PROOF HOLDS" : "PROOF FAILS");
    System.exit(wrong == 0 ? 0 : 1);
  }

  private static long race(ExecutorService pool, int threads, int rounds, List<Place> places, java.util.function.Function<Place, Supplier<String>> work) throws Exception {
    long wrong = 0;
    for (int r = 0; r < rounds && !places.isEmpty(); r++) {
      var gate = new CyclicBarrier(threads);
      List<Future<Boolean>> jobs = new ArrayList<>();
      for (int t = 0; t < threads; t++) {
        var p = places.get((r * 7 + t) % places.size());
        jobs.add(pool.submit(() -> {
          gate.await();
          try {
            return work.apply(p).get().equals(p.alone);
          } catch (RuntimeException e) {
            // The game's code can also stumble over a list that another thread changes.
            return false;
          }
        }));
      }
      for (var j : jobs) if (!j.get()) wrong++;
    }
    return wrong;
  }

  private static String text(Structures.Reference game, Holder<StructureSet> set, ChunkPos at) {
    var s = game.start(set, at);
    return s == null ? "" : game.names.getKey(s.getStructure()) + " " + s.createTag(game.context, at);
  }
}
