import java.nio.*;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.*;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.level.ChunkPos;

/**
 * DEMONSTRATION ONLY. {@code Repeat LIBRARY SEED PORT SIDE THREADS,... DIMENSION,... ROUNDS JITTER [X Z]}: makes a square once on
 * one thread, and then again and again on many that sleep by chance wherever chunks change hands. In every round the player takes
 * another way: the square comes in parts of chance, some of them twice, in an order of chance. Now and then the player goes far
 * away and comes back, and what lies far from where the player is may be forgotten. Every byte of every record must be the same.
 */
public final class Repeat {
  private final Path library;
  private final Engine engine;
  private final ServerLevel level;
  private final RegionProof.Setup setup;
  private final String name;
  private final Area area;
  private final Map<ChunkPos, long[]> first = new HashMap<>();

  public static void main(String[] a) throws Throwable {
    Thread.currentThread().setUncaughtExceptionHandler((t, e) -> {
      e.printStackTrace();
      Runtime.getRuntime().halt(1);
    });
    Path library = Path.of(a[0]);
    int side = Integer.parseInt(a[3]), rounds = Integer.parseInt(a[6]), jitter = Integer.parseInt(a[7]), all = 0, bad = 0;
    var rig = new Rig(Path.of("."), Long.parseLong(a[1]), Integer.parseInt(a[2]));
    var area = new Area(a.length > 9 ? Integer.parseInt(a[8]) : -20, a.length > 9 ? Integer.parseInt(a[9]) : 40, side, side);
    for (String name : a[5].split(",")) {
      var one = new Repeat(library, rig.level(name), name, area);
      for (String threads : a[4].split(",")) {
        int wrong = one.rounds(Integer.parseInt(threads), rounds, jitter);
        System.out.printf("%s, seed %s, %s threads: %d of %d rounds differ from one thread%n", name, a[1], threads, wrong, rounds);
        bad += wrong;
        all += rounds;
      }
    }
    System.out.println(bad == 0 ? all + " rounds, all the same" : bad + " of " + all + " ROUNDS DIFFER");
    System.out.flush();
    Runtime.getRuntime().halt(bad == 0 ? 0 : 1);
  }

  private Repeat(Path library, ServerLevel level, String name, Area area) throws Throwable {
    this.library = library;
    this.engine = new Engine(library);
    this.level = level;
    this.setup = RegionProof.Setup.of(engine, level);
    this.name = name;
    this.area = area;
    try (var crew = crew(1)) {
      make(crew, area.chunks(), first);
    }
  }

  private Crew crew(int threads) throws Throwable {
    return new Crew(library, engine, setup.dimension(), setup.program(), level, new LightTable(), threads);
  }

  /** Returns how many rounds came out differently. One crew makes them all: what it remembers must not matter. */
  private int rounds(int threads, int rounds, int jitter) throws Throwable {
    int bad = 0;
    try (var crew = crew(threads)) {
      for (int r = 0; r < rounds; r++) {
        crew.jitter(r % 2 == 0 ? jitter : 0);
        // The ground goes, and structures nearby stay in the crew's memory.
        crew.keep(new Area(area.x() + area.nx() / 2, area.z() + area.nz() / 2, 0, 0));
        if (!walk(crew, new Random(r), "round " + r)) bad++;
      }
    }
    return bad;
  }

  /** One way of the player over the whole square. Returns whether everything was as in the first round. */
  private boolean walk(Crew crew, Random chance, String round) throws Throwable {
    var left = new ArrayList<>(area.chunks());
    int side = area.nx(), wrong = 0;
    while (!left.isEmpty()) {
      var corner = left.get(chance.nextInt(left.size()));
      var part = new Area(corner.x() - chance.nextInt(6), corner.z() - chance.nextInt(6), 1 + chance.nextInt(side), 1 + chance.nextInt(side));
      boolean again = chance.nextInt(4) == 0;
      List<ChunkPos> wanted = new ArrayList<>((again ? area.chunks() : left).stream().filter(part::contains).toList());
      if (wanted.isEmpty()) continue;
      Collections.shuffle(wanted, chance);
      if (chance.nextInt(3) == 0) crew.keep(part.grown(chance.nextInt(12)));
      if (chance.nextInt(4) == 0) {
        var far = new Area(corner.x() + 20 + chance.nextInt(12), corner.z() - 6 + chance.nextInt(12), 3, 3);
        make(crew, far.chunks(), new HashMap<>());
        // So far that some of the way back is forgotten, and some is not.
        crew.keep(far.grown(chance.nextInt(24)));
      }
      Map<ChunkPos, long[]> now = new HashMap<>();
      make(crew, wanted, now);
      for (var p : wanted) {
        long[] x = first.get(p), y = now.get(p);
        if (Arrays.equals(x, y)) continue;
        int at = Arrays.mismatch(x, y);
        if (wrong++ == 0) System.out.printf("%s, %s: chunk %s differs in word %d of %d and %d: %s but %s%n", name, round, p, at, x.length, y.length, text(x, at), text(y, at));
      }
      left.removeAll(wanted);
    }
    return wrong == 0;
  }

  /** A few words as letters: what differs is mostly a tag. */
  private static String text(long[] words, int at) {
    long[] some = Arrays.copyOfRange(words, Math.max(0, at - 6), Math.min(words.length, at + 14));
    var bytes = ByteBuffer.allocate(8 * some.length).order(ByteOrder.LITTLE_ENDIAN);
    bytes.asLongBuffer().put(some);
    return new String(bytes.array(), StandardCharsets.ISO_8859_1).replaceAll("[^ -~]+", ".");
  }

  private static void make(Crew crew, List<ChunkPos> wanted, Map<ChunkPos, long[]> into) throws Throwable {
    var left = crew.make(wanted, m -> {
      for (int i = 0; i < m.places().length; i += 4) {
        long[] words = m.words().asSlice(8 * m.places()[i + 2], 8 * m.places()[i + 3]).toArray(Region.LONG);
        synchronized (into) {
          into.put(new ChunkPos((int) m.places()[i], (int) m.places()[i + 1]), words);
        }
      }
    });
    if (!left.isEmpty()) throw new IllegalStateException(left.size() + " chunks are left to the game: " + crew.why);
  }
}
