import java.lang.foreign.*;
import java.nio.file.Path;
import java.util.*;
import net.minecraft.util.context.ContextMap;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.biome.CachedChunkBiomeResolver;
import net.minecraft.world.level.chunk.*;
import net.minecraft.world.level.chunk.status.ChunkStatus;
import net.minecraft.world.level.levelgen.*;
import net.minecraft.world.level.levelgen.blending.Blender;
import net.minecraft.world.level.levelgen.densityfunction.*;

/**
 * Times the material rules and the carvers of the game and of the engine on one thread, in turn, on the
 * same chunks: a square of 32 x 32 with its real biomes.
 *
 * <pre>
 * GroundSpeed LIBRARY PRESET DIMENSION [ROUNDS]      both, chunk by chunk
 * GroundSpeed LIBRARY PRESET DIMENSION ROUNDS noise  only the engine's noise stage, for a profiler
 * GroundSpeed LIBRARY PRESET DIMENSION ROUNDS all    the engine's noise stage and the surface
 * GroundSpeed LIBRARY PRESET DIMENSION ROUNDS game-noise | game-all     the same for the game, 64 chunks a round
 * </pre>
 *
 * The game does the carvers' marks, then rules, removal and the noise columns in one loop, and samples the
 * ore veins on the way. The columns and the veins belong to the noise stage of the engine, so their time
 * alone is taken off. Its height maps are timed with it, as the engine makes them too. Times
 * are CPU time of the thread, so that other programs on the machine count less.
 */
public final class GroundSpeed {
  static final int SIDE = 32;
  static double sink;
  static final java.lang.management.ThreadMXBean CLOCK = java.lang.management.ManagementFactory.getThreadMXBean();

  static long now() {
    return CLOCK.getCurrentThreadCpuTime();
  }

  public static void main(String[] a) throws Throwable {
    var out = System.out;
    Engine engine = new Engine(Path.of(a[0]).toAbsolutePath());
    Game.boot();
    long seed = Proof.SEEDS[0];
    var d = Game.Dimension.of(a[1], a[2], null, seed);
    var g = new Ground(d, seed);
    int rounds = a.length > 3 ? Integer.parseInt(a[3]) : 10;
    String only = a.length > 4 ? a[4] : "";
    long program = engine.compile(Game.document(d).toString(), seed), worker = engine.worker(program);
    var arena = Arena.global();
    var facts = Ground.facts(Ground.states(engine.states(program)), arena);
    var bytes = arena.allocate(d.volume(0, 0).size(), 64);
    var maps = arena.allocate(2048, 64);
    int x0 = 320, z0 = -640, n = SIDE * SIDE;
    var ids = new MemorySegment[n];
    var real = g.cells(0, 0, 0, new Random(1));
    int[] xs = new int[n], zs = new int[n];
    for (int i = 0; i < n; i++) {
      // One square of 16 x 16 chunks after the other, as the engine walks the carvers.
      xs[i] = x0 + i / 512 * 16 + i / 16 % 16;
      zs[i] = z0 + i / 256 % 2 * 16 + i % 16;
      g.write(real, xs[i], zs[i], ids[i] = arena.allocate(72L * g.rows(), 64));
    }
    if (only.startsWith("game")) {
      long s = now(), spent = 0;
      for (int k = 0; k < rounds; k++) for (int i = 0; i < 64; i++) spent += vanilla(g, x0 + k % 4 * 8 + i / 8, z0 + k / 4 % 4 * 8 + i % 8, real, only.equals("game-all"));
      out.printf("%s: %d chunks, %.4f ms per chunk, surface %.4f%n", only, rounds * 64, (now() - s) / 1e6 / rounds / 64, spent / 1e6 / rounds / 64);
      System.exit(0);
    }
    if (!only.isEmpty()) {
      long s = now();
      for (int k = 0; k < rounds; k++) {
        for (int i = 0; i < n; i++) {
          engine.blocks(worker, xs[i], zs[i], MemorySegment.NULL, bytes);
          if (only.equals("all")) engine.surface(worker, xs[i], zs[i], ids[i], g.hash, facts, true, bytes, maps);
        }
      }
      out.printf("%s: %d chunks, %.4f ms per chunk%n", only, rounds * n, (now() - s) / 1e6 / rounds / n);
      System.exit(0);
    }
    double[] game = new double[rounds], mine = new double[rounds], rules = new double[rounds];
    for (int k = -4; k < rounds; k++) {
      long vanilla = 0, own = 0, plain = 0;
      // The game is slow, so it does a sixteenth of the chunks: one block of 8 x 8.
      for (int i = 0; i < 64; i++) vanilla += vanilla(g, x0 + (k + 4) % 4 * 8 + i / 8, z0 + (k + 4) / 4 % 4 * 8 + i % 8, real, true);
      for (int i = 0; i < n; i++) {
        int cx = xs[i], cz = zs[i];
        engine.blocks(worker, cx, cz, MemorySegment.NULL, bytes);
        long s = now();
        engine.surface(worker, cx, cz, ids[i], g.hash, facts, true, bytes, maps);
        own += now() - s;
        engine.blocks(worker, cx, cz, MemorySegment.NULL, bytes);
        s = now();
        engine.surface(worker, cx, cz, ids[i], g.hash, facts, false, bytes, maps);
        plain += now() - s;
      }
      if (k < 0) continue;
      game[k] = vanilla / 64 / 1e6;
      mine[k] = own / 1e6 / n;
      rules[k] = plain / 1e6 / n;
    }
    double[] faster = new double[rounds];
    for (int k = 0; k < rounds; k++) faster[k] = game[k] / mine[k];
    out.printf("%s %s, %d rounds, one thread, milliseconds per chunk: median [lowest .. highest]%n", a[1], a[2], rounds);
    out.printf("  game %s   engine %s, of that without carvers %s   faster %s times (%.0f)%n", Speed.show(game), Speed.show(mine), Speed.show(rules), Speed.show(faster), sink % 10);
    System.exit(0);
  }

  /** Nanoseconds of the game for one chunk. */
  static long vanilla(Ground g, int cx, int cz, net.minecraft.world.level.biome.NoiseBiomeResolver cells, boolean surface) throws Exception {
    var d = g.d;
    var chunk = new ProtoChunk(new ChunkPos(cx, cz), UpgradeData.EMPTY, d.heights, PalettedContainerFactory.create(Game.registries), null);
    chunk.setPersistedStatus(ChunkStatus.BIOMES);
    chunk.fillBiomes(new CachedChunkBiomeResolver(chunk, cells, g.hash));
    long before = now();
    try (NoiseChunk noise = d.noise(cx, cz, ContextMap.EMPTY)) {
      before = now();
      columns(d, noise);
      before = now() - before;
    }
    try (NoiseChunk noise = d.noise(cx, cz, ContextMap.EMPTY)) {
      long s = now();
      if (!surface) {
        columns(d, noise);
        return 0;
      }
      var climate = d.settings.noiseRouter().createClimateSampler(noise.cachingSamplers());
      var mask = (CarvingMask) Ground.carving().invoke(d.generator, chunk, Blender.empty(), d.random, null, d.biomes.createResolver(climate), d.heights, d.random.verticalAnchors());
      new ChunkTerrainBuilder(d.random, noise.cachingSamplers(), noise.volumeWithBlocks(), d.settings.materialRule().value(), chunk, chunk.collectBiomesInPalette(new HashSet<>()))
          .fillChunk(chunk, noise, mask);
      Heightmap.primeHeightmaps(chunk, EnumSet.copyOf(List.of(Ground.MAPS)));
      return now() - s - before;
    }
  }

  /** What {@code fillChunk} does for the noise stage: all columns and the densities of the ore veins. */
  static void columns(Game.Dimension d, NoiseChunk noise) {
    for (int x = 0; x < 16; x++) for (int z = 0; z < 16; z++) sink += noise.prepareColumn(x, z).topIndexY();
    var v = noise.volumeWithBlocks();
    Set<DensityFunction> done = new HashSet<>();
    for (var rule : d.veins) {
      for (var f : List.of(rule.density(), rule.richness())) {
        if (!done.add(f)) continue;
        var b = DensityBuffer.createUnpooled(v.size());
        noise.cachingSamplers().get(f).sampleVolume(b, v);
        sink += b.get(3);
      }
    }
  }
}
