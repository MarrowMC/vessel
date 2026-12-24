import java.lang.foreign.*;
import java.nio.file.Path;
import java.util.*;
import net.minecraft.nbt.*;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.levelgen.densityfunction.*;
import net.minecraft.world.level.levelgen.structure.StructureStart;
import net.minecraft.world.level.levelgen.structure.placement.*;

/**
 * Compares which structures start where, every piece of them as the game saves it, which chunks they reach,
 * and how they shape the ground, bit for bit.
 *
 * <pre>
 * Starts LIBRARY SIDE EACH [DIMENSION]
 *   squares of SIDE x SIDE chunks, near the origin, far away and at the edge, and then EACH chunks of
 *   every set where one of its structures may start, so that the rare ones are seen, too
 * </pre>
 */
public final class Starts {
  static final java.io.PrintStream OUT = System.out;
  static final long[] SEEDS = {120265299357559L, -4172144997902289642L, 1L};
  static final String[] DIMENSIONS = {"overworld", "the_nether", "the_end"};

  /** One kind of structure. */
  static final class Tally {
    long starts, pieces, wrong;
    String first = "";
  }

  static Structures natives;
  static Map<String, Tally> kinds;
  static long wrong, nanos, area, shaped, values, wrongShapes, wrongReferences, references;
  static String first;

  public static void main(String[] a) throws Throwable {
    var library = Path.of(a[0]).toAbsolutePath();
    Engine engine = new Engine(library);
    natives = new Structures(library, engine);
    Game.boot();
    Structures.boot();
    int side = Integer.parseInt(a[1]), each = Integer.parseInt(a[2]);
    var shelves = new Shelf(library);
    long shelf;
    try (Arena arena = Arena.ofConfined()) {
      shelf = shelves.open(shelves.make(Shelf.document(Structures.templates, null), arena));
    }
    for (String dimension : DIMENSIONS) {
      if (a.length > 3 && !a[3].equals(dimension)) continue;
      kinds = new TreeMap<>();
      first = "";
      long chunks = 0, before = wrong;
      natives.given = natives.idle = nanos = area = shaped = values = wrongShapes = wrongReferences = references = 0;
      for (long seed : SEEDS) {
        var d = Game.Dimension.of("normal", dimension, null, seed);
        long program = engine.compile(Game.document(d).toString(), seed);
        long site = natives.read(program, shelf, Structures.document(d)), mason = natives.mason(site, seed);
        var game = new Structures.Reference(d, dimension, seed);
        for (int[] c : new int[][] {{-side / 2, -side / 2}, {1500, -2300 - side}, {-1_874_000, 1_874_000 - side}}) {
          square(game, mason, c[0], c[1], side);
          chunks += (long) side * side;
        }
        Random r = new Random(seed);
        for (var set : game.state.possibleStructureSets()) {
          for (ChunkPos at : places(game, set.value().placement(), r, each)) {
            chunks++;
            game.starts.clear();
            StructureStart s = game.start(set, at);
            if (s != null) game.starts.put(at.pack(), Map.of(s.getStructure(), s));
            natives.area(mason, at.x(), at.z(), at.x(), at.z(), game.maker);
            CompoundTag want = game.chunk(at).getCompoundOrEmpty("starts"), have = natives.chunk(mason, at.x(), at.z()).getCompoundOrEmpty("starts");
            // Another set may start something here, too.
            have.keySet().retainAll(set.value().structures().stream().map(e -> Structures.name(e.structure())).toList());
            starts(at, want, have);
          }
        }
        natives.close(site, mason);
        engine.close(program);
      }
      long starts = 0, pieces = 0;
      for (var e : kinds.entrySet()) {
        Tally t = e.getValue();
        starts += t.starts;
        pieces += t.pieces;
        wrong += t.wrong;
        OUT.printf("  %-50s %6d starts %8d pieces, %d wrong %s%n", e.getKey(), t.starts, t.pieces, t.wrong, t.first);
      }
      wrong += wrongShapes + wrongReferences;
      if (starts == 0) wrong++;
      // The engine must only ask where something starts, or it holds up threads for nothing.
      if (!Boolean.getBoolean("vessel.ask")) wrong += natives.idle;
      OUT.printf("%s: %d chunks, %d starts, %d pieces, %d laid out by the game and %d asked for nothing, %d references with %d wrong, ground shaped in %d chunks, %d of %d values wrong%s, %.0f us per chunk to find what is built; %d wrong%n", dimension,
          chunks, starts, pieces, natives.given, natives.idle, references, wrongReferences, shaped, wrongShapes, values, first, nanos / 1e3 / area, wrong - before);
    }
    OUT.println(wrong == 0 ? "PROOF HOLDS" : "PROOF FAILS");
    System.exit(wrong == 0 ? 0 : 1);
  }

  /** Chunks where a set may start, all over the world. */
  static List<ChunkPos> places(Structures.Reference game, StructurePlacement placement, Random r, int count) {
    List<ChunkPos> out = new ArrayList<>();
    if (placement instanceof ConcentricRingsStructurePlacement rings) {
      out.addAll(game.state.getRingPositionsFor(rings));
      Collections.shuffle(out, r);
      return out.subList(0, Math.min(count, out.size()));
    }
    if (placement instanceof RandomSpreadStructurePlacement grid) {
      for (int tries = 0; out.size() < count && tries < count * 1000; tries++) {
        int reach = tries % 3 == 0 ? 3000 : 1_800_000;
        var at = grid.getPotentialStructureChunk(game.seed, r.nextInt(2 * reach) - reach, r.nextInt(2 * reach) - reach);
        // Also chunks that another set nearby forbids, and now and then one that the thinning forbids.
        if (placement.applyAdditionalChunkRestrictions(at.x(), at.z(), game.seed) || tries % 4 == 0) out.add(at);
      }
    }
    return out;
  }

  static void square(Structures.Reference game, long mason, int x0, int z0, int side) throws Throwable {
    long t = System.nanoTime();
    natives.area(mason, x0, z0, x0 + side - 1, z0 + side - 1, game.maker);
    nanos += System.nanoTime() - t;
    area += (long) side * side;
    game.area(x0, z0, side);
    try (Arena arena = Arena.ofConfined()) {
      int size = game.d.volume(0, 0).size();
      var got = arena.allocate(4L * size, 64);
      for (int x = x0; x < x0 + side; x++) {
        for (int z = z0; z < z0 + side; z++) {
          var at = new ChunkPos(x, z);
          CompoundTag want = game.chunk(at), have = natives.chunk(mason, x, z);
          starts(at, want.getCompoundOrEmpty("starts"), have.getCompoundOrEmpty("starts"));
          references += want.getCompoundOrEmpty("References").size();
          if (!want.get("References").equals(have.get("References")) && wrongReferences++ == 0) {
            first += " [references at " + x + " " + z + ": " + difference(want.get("References"), have.get("References"), "") + "]";
          }
          beard(game, mason, at, got, size);
        }
      }
    }
  }

  static void starts(ChunkPos at, CompoundTag want, CompoundTag have) {
    for (String id : want.keySet()) {
      Tally t = kinds.computeIfAbsent(id, k -> new Tally());
      t.starts++;
      t.pieces += want.getCompoundOrEmpty(id).getListOrEmpty("Children").size();
      if (!want.get(id).equals(have.get(id)) && t.wrong++ == 0) {
        t.first = "[at " + at + ": " + (have.get(id) == null ? "missing" : difference(want.get(id), have.get(id), "")) + "]";
      }
    }
    for (String id : have.keySet()) {
      if (want.get(id) != null) continue;
      Tally t = kinds.computeIfAbsent(id, k -> new Tally());
      if (t.wrong++ == 0) t.first = "[at " + at + ": only the engine has it]";
    }
  }

  static void beard(Structures.Reference game, long mason, ChunkPos at, MemorySegment got, int size) throws Throwable {
    var v = game.d.volume(at.x(), at.z());
    var want = DensityBuffer.createUnpooled(size);
    game.beard(at).sampleVolume(SamplerContext.EMPTY_UNCACHED, want, v);
    if (!natives.beard(mason, at.x(), at.z(), got)) got.fill((byte) 0);
    else shaped++;
    for (int k = 0; k < size; k++) {
      float x = got.getAtIndex(ValueLayout.JAVA_FLOAT, k), y = want.get(k);
      if (y != 0) values++;
      if (Float.floatToRawIntBits(x) != Float.floatToRawIntBits(y) && wrongShapes++ == 0) first += " [ground at " + at + " value " + k + ": game " + y + " engine " + x + "]";
    }
  }

  /** The first place where two tags differ. */
  static String difference(Tag want, Tag have, String at) {
    if (want instanceof CompoundTag a && have instanceof CompoundTag b) {
      for (String k : new TreeSet<>(a.keySet())) if (!a.get(k).equals(b.get(k))) return b.get(k) == null ? at + "." + k + " is missing" : difference(a.get(k), b.get(k), at + "." + k);
      for (String k : b.keySet()) if (a.get(k) == null) return at + "." + k + " is too much";
    }
    if (want instanceof ListTag a && have instanceof ListTag b) {
      for (int i = 0; i < Math.min(a.size(), b.size()); i++) if (!a.get(i).equals(b.get(i))) return difference(a.get(i), b.get(i), at + "[" + i + "]");
      return at + " has " + a.size() + " entries, engine " + b.size();
    }
    return at + " game " + want + " engine " + have;
  }
}
