import java.lang.foreign.*;
import java.nio.file.Path;
import java.util.*;
import net.minecraft.util.context.ContextMap;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.levelgen.*;
import net.minecraft.world.level.levelgen.densityfunction.*;

/**
 * Times the noise stage of the game and of the engine on one thread, in turn, on the same chunks.
 *
 * <pre>
 * Speed LIBRARY PRESET DIMENSION [WARM_CHUNKS ROUNDS CHUNKS]
 * </pre>
 *
 * The game's side is what the server does per chunk: the climate of the biomes, the density, the
 * aquifers, every column of blocks and the density of the ore veins. The engine's side returns the
 * same, and "with columns" also turns its bytes into the block arrays the next step of the game reads.
 */
public final class Speed {
  static final java.io.PrintStream OUT = System.out;
  static double sink;

  public static void main(String[] a) throws Throwable {
    Engine engine = new Engine(Path.of(a[0]).toAbsolutePath());
    Game.boot();
    long seed = Proof.SEEDS[0];
    var d = Game.Dimension.of(a[1], a[2], null, seed);
    int warm = a.length > 3 ? Integer.parseInt(a[3]) : 3000, rounds = a.length > 4 ? Integer.parseInt(a[4]) : 15, count = a.length > 5 ? Integer.parseInt(a[5]) : 100;
    long program = engine.compile(Game.document(d).toString(), seed), worker = engine.worker(program);
    var arena = Arena.global();
    var bytes = arena.allocate(d.volume(0, 0).size(), 64);
    var ids = arena.allocate(d.heights.getHeight() / 4 * 32L, 64);
    Reference game = new Reference(d);
    BlockState[] codes = codes(d);
    BlockState[] column = new BlockState[d.volume(0, 0).sizeY()];
    Random r = new Random(9);
    for (int i = 0; i < warm; i++) {
      int x = r.nextInt(4000) - 2000, z = r.nextInt(4000) - 2000;
      game.biomes(x, z);
      vanilla(d, x, z);
      engine.blocks(worker, x, z, MemorySegment.NULL, bytes);
      engine.biomes(worker, x, z, ids);
      columns(bytes, codes, column);
    }
    double[][] t = new double[5][rounds];
    for (int k = 0; k < rounds; k++) {
      int[] xs = new int[count], zs = new int[count];
      // Neighbours, as a player who walks loads them.
      int x0 = r.nextInt(4000) - 2000, z0 = r.nextInt(4000) - 2000;
      for (int i = 0; i < count; i++) {
        xs[i] = x0 + i % 10;
        zs[i] = z0 + i / 10;
      }
      long s = System.nanoTime();
      for (int i = 0; i < count; i++) game.biomes(xs[i], zs[i]);
      t[0][k] = lap(s, count);
      s = System.nanoTime();
      for (int i = 0; i < count; i++) engine.biomes(worker, xs[i], zs[i], ids);
      t[1][k] = lap(s, count);
      s = System.nanoTime();
      for (int i = 0; i < count; i++) vanilla(d, xs[i], zs[i]);
      t[2][k] = lap(s, count);
      s = System.nanoTime();
      for (int i = 0; i < count; i++) engine.blocks(worker, xs[i], zs[i], MemorySegment.NULL, bytes);
      t[3][k] = lap(s, count);
      s = System.nanoTime();
      for (int i = 0; i < count; i++) columns(bytes, codes, column);
      t[4][k] = lap(s, count);
    }
    double[] plain = new double[rounds], handed = new double[rounds];
    for (int k = 0; k < rounds; k++) {
      plain[k] = (t[0][k] + t[2][k]) / (t[1][k] + t[3][k]);
      handed[k] = (t[0][k] + t[2][k]) / (t[1][k] + t[3][k] + t[4][k]);
    }
    OUT.printf("%s %s, %d rounds of %d chunks, one thread, milliseconds per chunk: median [lowest .. highest]%n", a[1], a[2], rounds, count);
    OUT.printf("  biomes    game %s   engine %s%n", show(t[0]), show(t[1]));
    OUT.printf("  blocks    game %s   engine %s%n", show(t[2]), show(t[3]));
    OUT.printf("  columns   %s%n", show(t[4]));
    OUT.printf("  chunks per second: game %.0f, engine %.0f%n", 1000 / (middle(t[0]) + middle(t[2])), 1000 / (middle(t[1]) + middle(t[3])));
    OUT.printf("  faster    %s times, with columns %s times   (%.0f)%n", show(plain), show(handed), sink % 10);
    System.exit(0);
  }

  static void vanilla(Game.Dimension d, int cx, int cz) {
    try (NoiseChunk noise = d.noise(cx, cz, ContextMap.EMPTY)) {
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

  /** Block states by code. The game marks solid blocks with null. */
  static BlockState[] codes(Game.Dimension d) {
    BlockState[] s = new BlockState[256];
    for (int k = 0; k < 256; k += 128) {
      s[k + Reference.AIR] = NoiseColumn.AIR;
      s[k + Reference.SEA] = d.settings.defaultFluid();
      s[k + Reference.LAVA] = Blocks.LAVA.defaultBlockState();
    }
    return s;
  }

  static void columns(MemorySegment bytes, BlockState[] codes, BlockState[] column) {
    long at = 0;
    for (int c = 0; c < 256; c++) {
      for (int y = 0; y < column.length; y++) column[y] = codes[bytes.get(ValueLayout.JAVA_BYTE, at++) & 255];
      sink += column[7] == null ? 1 : 0;
    }
  }

  static double lap(long since, int count) {
    return (System.nanoTime() - since) / 1e6 / count;
  }

  static double middle(double[] x) {
    double[] y = x.clone();
    Arrays.sort(y);
    return y[y.length / 2];
  }

  static String show(double[] x) {
    double[] y = x.clone();
    Arrays.sort(y);
    return String.format("%.3f [%.3f .. %.3f]", y[y.length / 2], y[0], y[y.length - 1]);
  }
}
