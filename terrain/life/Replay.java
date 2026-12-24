import java.lang.reflect.*;
import java.nio.file.*;
import java.util.*;
import java.util.concurrent.*;
import net.minecraft.server.level.*;
import net.minecraft.util.StaticCache2D;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.chunk.*;
import net.minecraft.world.level.chunk.status.*;
import net.minecraft.world.level.chunk.storage.SerializableChunkData;

/**
 * Decorates the same undecorated chunks again and again, in any order asked for, with the game's own step.
 *
 *   Replay watch  LIBRARY SEED PORT SIDE OUT   the real pipeline: writes its order and its blocks
 *   Replay play   LIBRARY SEED PORT SIDE OUT   replays that order, then compares other orders
 *
 * Needs {@code -javaagent:watch.jar}.
 */
public final class Replay {
  static final int REACH = 8;
  final ServerLevel level;
  final WorldGenContext context;
  final ChunkStep step = ChunkPyramid.GENERATION_PYRAMID.getStepTo(ChunkStatus.FEATURES);
  final Map<ChunkPos, ChunkAccess> fresh = new HashMap<>();

  Replay(Rig rig, ServerLevel level, Collection<ChunkPos> decorated) throws Exception {
    this.level = level;
    Field f = ChunkMap.class.getDeclaredField("worldGenContext");
    f.setAccessible(true);
    context = (WorldGenContext) f.get(level.getChunkSource().chunkMap);
    Set<ChunkPos> near = new LinkedHashSet<>(), far = new LinkedHashSet<>();
    for (var p : decorated) {
      ChunkPos.rangeClosed(p, 1).forEach(near::add);
      ChunkPos.rangeClosed(p, REACH).forEach(far::add);
    }
    far.removeAll(near);
    fetch(rig, near, ChunkStatus.TERRAIN);
    fetch(rig, far, ChunkStatus.STRUCTURE_STARTS);
    // The server decorates some chunks around the spawn before anybody asks.
    for (var p : List.copyOf(near)) if (isDecorated(fresh.get(p))) fresh.put(p, anew(p));
  }

  private void fetch(Rig rig, Set<ChunkPos> which, ChunkStatus status) throws Exception {
    fresh.putAll(rig.stage(level, which, status));
  }

  private static boolean isDecorated(ChunkAccess chunk) {
    return chunk.getPersistedStatus().isAfter(ChunkStatus.TERRAIN);
  }

  /** Makes the land of a chunk once more, with the game's own steps and outside its world. */
  private ChunkAccess anew(ChunkPos p) throws Exception {
    Map<ChunkPos, Holder> own = new HashMap<>();
    ChunkPos.rangeClosed(p, 1).forEach(q -> own.put(q, new Holder(q, new ProtoChunk(q, UpgradeData.EMPTY, level, level.palettedContainerFactory(), null))));
    // Its biomes come from the chunks beside it, too, and those that are done have forgotten them.
    for (var status : List.of(ChunkStatus.STRUCTURE_STARTS, ChunkStatus.STRUCTURE_REFERENCES, ChunkStatus.NOISE_BIOMES)) for (var q : own.keySet()) apply(status, q, own);
    for (var status : List.of(ChunkStatus.BIOMES, ChunkStatus.TERRAIN)) apply(status, p, own);
    return own.get(p).chunk;
  }

  private void apply(ChunkStatus status, ChunkPos p, Map<ChunkPos, Holder> own) throws Exception {
    var around = StaticCache2D.<GenerationChunkHolder>create(p.x(), p.z(), REACH, (x, z) -> {
      var at = new ChunkPos(x, z);
      return own.containsKey(at) ? own.get(at) : new Holder(at, fresh.get(at));
    });
    ChunkPyramid.GENERATION_PYRAMID.getStepTo(status).apply(context, around, own.get(p).chunk).get();
  }

  static final class Holder extends GenerationChunkHolder {
    final ChunkAccess chunk;

    Holder(ChunkPos pos, ChunkAccess chunk) {
      super(pos);
      this.chunk = chunk;
    }

    @Override
    public ChunkAccess getChunkIfPresentUnchecked(ChunkStatus status) {
      return chunk;
    }

    @Override
    protected void addSaveDependency(CompletableFuture<?> sync) {}

    @Override
    public int getTicketLevel() {
      return 0;
    }

    @Override
    public int getQueueLevel() {
      return 0;
    }
  }

  /** Blocks after decorating in this order: one array per chunk, only for chunks whose neighbours are all done. */
  Map<ChunkPos, short[]> play(List<ChunkPos> order) throws Exception {
    return play(order, false);
  }

  /** {@code reloaded}: as if the chunks had been saved and loaded again before they were decorated. */
  Map<ChunkPos, short[]> play(List<ChunkPos> order, boolean reloaded) throws Exception {
    var chunks = decorated(order, reloaded);
    Map<ChunkPos, short[]> out = new HashMap<>();
    var done = new HashSet<>(order);
    for (var p : order) {
      if (!ChunkPos.rangeClosed(p, 1).allMatch(done::contains)) continue;
      short[] b = new short[256 * level.getHeight()];
      Rig.blocks(chunks.get(p).chunk, b);
      out.put(p, b);
    }
    return out;
  }

  /** The chunks themselves after decorating in this order. */
  Map<ChunkPos, Holder> decorated(List<ChunkPos> order, boolean reloaded) throws Exception {
    var chunks = copies(reloaded);
    for (var p : order) step.apply(context, StaticCache2D.create(p.x(), p.z(), REACH, (x, z) -> chunks.get(new ChunkPos(x, z))), chunks.get(p).chunk).get();
    return chunks;
  }

  /** A copy of every chunk, not decorated. */
  Map<ChunkPos, Holder> copies(boolean reloaded) {
    Map<ChunkPos, Holder> chunks = new HashMap<>();
    // Pieces of structures remember where they were built, so every try gets its own copies.
    for (var e : fresh.entrySet()) chunks.put(e.getKey(), new Holder(e.getKey(), SerializableChunkData.copyOf(level, e.getValue()).read(level, level.getPoiManager(), null, e.getKey())));
    // Structures of one kind are built in the order of a hash set, and loading can change that order.
    if (!reloaded) for (var e : fresh.entrySet()) chunks.get(e.getKey()).chunk.setAllReferences(e.getValue().getAllReferences());
    return chunks;
  }

  /** What the game would decorate chunk {@code p} in, with copies of the 3 x 3 chunks that may change. */
  WorldGenRegion region(ChunkPos p) {
    var chunks = StaticCache2D.<GenerationChunkHolder>create(p.x(), p.z(), REACH, (x, z) -> {
      var at = new ChunkPos(x, z);
      var chunk = fresh.get(at);
      return new Holder(at, p.getChessboardDistance(at) > 1 ? chunk : SerializableChunkData.copyOf(level, chunk).read(level, level.getPoiManager(), null, at));
    });
    return new WorldGenRegion(level, chunks, step, chunks.get(p).getChunkIfPresentUnchecked(ChunkStatus.TERRAIN));
  }

  /** Counts blocks and chunks that differ. */
  static long[] compare(Map<ChunkPos, short[]> a, Map<ChunkPos, short[]> b) {
    long blocks = 0, chunks = 0, seen = 0;
    for (var e : a.entrySet()) {
      short[] x = e.getValue(), y = b.get(e.getKey());
      if (y == null) continue;
      seen++;
      int n = 0;
      for (int i = 0; i < x.length; i++) if (x[i] != y[i]) n++;
      blocks += n;
      if (n > 0) chunks++;
    }
    return new long[] {blocks, chunks, seen};
  }

  /** Where two results differ, for a person to read. */
  static void show(Map<ChunkPos, short[]> a, Map<ChunkPos, short[]> b, int height, int minY) {
    for (var p : a.keySet()) {
      short[] x = a.get(p), y = b.get(p);
      if (y == null) continue;
      Map<String, Integer> kinds = new TreeMap<>();
      int first = -1;
      for (int i = 0; i < x.length; i++) {
        if (x[i] == y[i]) continue;
        if (first < 0) first = i;
        kinds.merge(Block.stateById(x[i] & 0xffff) + " to " + Block.stateById(y[i] & 0xffff), 1, Integer::sum);
      }
      if (first >= 0) System.out.printf("REPLAY    %s, first at %d %d %d: %s%n", p, p.getMinBlockX() + first / height / 16, minY + first % height, p.getMinBlockZ() + first / height % 16, kinds);
    }
  }

  static void say(String what, long[] r) {
    System.out.printf("REPLAY %-58s %8d blocks differ, in %4d of %d chunks%n", what, r[0], r[1], r[2]);
  }

  private static boolean failed;

  /** Like {@link #say}, for what must never differ. */
  static void must(String what, long[] r) {
    say(what, r);
    failed |= r[0] != 0 || r[2] == 0;
  }

  public static void main(String[] a) throws Exception {
    Thread.currentThread().setUncaughtExceptionHandler((t, e) -> {
      e.printStackTrace();
      Runtime.getRuntime().halt(1);
    });
    var turns = Turns.of(Path.of(a[1]));
    var rig = new Rig(Path.of("."), Long.parseLong(a[2]), Integer.parseInt(a[3]));
    int side = Integer.parseInt(a[4]);
    for (String name : a.length > 6 ? new String[] {a[6]} : Rig.DIMENSIONS) {
      var level = rig.level(name);
      int x = name.equals("the_end") ? 100 : 30, z = 50;
      Path file = Path.of(a[5] + "." + name);
      if (a[0].equals("watch")) {
        rig.generate(level, Rig.square(x, z, side), 9999);
        var overlap = 0;
        long last = 0;
        var text = new StringBuilder();
        for (var d : Watch.order) {
          if (!d.dimension().equals(name)) continue;
          if (d.from() < last) overlap++;
          last = Math.max(last, d.to());
          text.append(d.chunk().getPos().x()).append(' ').append(d.chunk().getPos().z()).append('\n');
        }
        Files.writeString(Path.of(file + ".order"), text);
        long[] times = Watch.order.stream().filter(d -> d.dimension().equals(name)).mapToLong(d -> d.to() - d.from()).sorted().toArray();
        System.out.printf("REPLAY %s: decoration took %.2f ms per chunk, the middle one %.2f%n", name, Arrays.stream(times).average().orElse(0) / 1e6, times[times.length / 2] / 1e6);
        System.out.printf("REPLAY %s: %d chunks decorated, %d began before another had ended%n", name, text.chars().filter(c -> c == '\n').count(), overlap);
        rig.on(() -> {
          Rig.dump(level, x, z, side, file);
          return null;
        });
        continue;
      }
      List<ChunkPos> order = new ArrayList<>();
      for (String line : Files.readAllLines(Path.of(file + ".order"))) {
        var p = line.split(" ");
        order.add(new ChunkPos(Integer.parseInt(p[0]), Integer.parseInt(p[1])));
      }
      order.removeIf(p -> p.x() < x - 1 || p.x() > x + side || p.z() < z - 1 || p.z() > z + side);
      var replay = new Replay(rig, level, order);
      Map<ChunkPos, short[]> real = new HashMap<>();
      try (var in = java.nio.channels.FileChannel.open(file)) {
        var bytes = java.nio.ByteBuffer.allocate(512 * level.getHeight()).order(java.nio.ByteOrder.LITTLE_ENDIAN);
        in.position(32);
        for (var p : Rig.square(x, z, side)) {
          bytes.clear();
          while (bytes.hasRemaining()) in.read(bytes);
          short[] b = new short[256 * level.getHeight()];
          bytes.flip().asShortBuffer().get(b);
          real.put(p, b);
        }
      }
      var first = replay.play(order);
      must(name + ": replay of the real order against the real server", compare(real, first));
      show(real, first, level.getHeight(), level.getMinY());
      say(name + ": the same, saved and loaded before decoration", compare(real, replay.play(order, true)));
      must(name + ": the same order again", compare(first, replay.play(order)));
      var r = new Random(1);
      var coloured = new ArrayList<>(order);
      Collections.shuffle(coloured, r);
      turns.sort(coloured);
      var c1 = replay.play(coloured);
      for (int i = 0; i < 3; i++) {
        Collections.shuffle(coloured, r);
        turns.sort(coloured);
        must(name + ": by colour, other order inside a colour", compare(c1, replay.play(coloured)));
      }
      say(name + ": by colour against the real server", compare(real, c1));
      var other = new ArrayList<>(order);
      Map<ChunkPos, short[]> last = first;
      for (int i = 0; i < 4; i++) {
        Collections.shuffle(other, r);
        var now = replay.play(other);
        say(name + ": two random orders", compare(last, now));
        last = now;
      }
    }
    rig.stop();
    System.exit(failed ? 1 : 0);
  }
}
