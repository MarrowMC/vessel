import java.nio.file.*;
import java.util.*;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.chunk.status.ChunkStatus;

/**
 * One run of the order test: generates the same squares in a chosen order and writes every block.
 *
 *   Order FOLDER SEED PORT SIDE ORDER BATCH OUT [staged]    (ORDER: rows, columns, back, or a number that seeds a shuffle)
 */
public final class Order {
  public static void main(String[] a) throws Exception {
    // Without this the server's threads would outlive a failure.
    Thread.currentThread().setUncaughtExceptionHandler((t, e) -> {
      e.printStackTrace();
      Runtime.getRuntime().halt(1);
    });
    var rig = new Rig(Path.of(a[0]), Long.parseLong(a[1]), Integer.parseInt(a[2]));
    int side = Integer.parseInt(a[3]);
    for (String name : Rig.DIMENSIONS) {
      var level = rig.level(name);
      int x = name.equals("the_end") ? 80 : -20, z = 40;
      var all = new ArrayList<>(Rig.square(x, z, side));
      switch (a[4]) {
        case "rows" -> {}
        case "columns" -> all.sort(Comparator.comparingInt(ChunkPos::z).thenComparingInt(ChunkPos::x));
        case "back" -> Collections.reverse(all);
        default -> Collections.shuffle(all, new Random(Long.parseLong(a[4])));
      }
      long t = System.nanoTime();
      if (a.length > 7) {
        // No chunk is lit before the blocks around it are final and their sections are known to the light.
        rig.stage(level, Rig.square(x - 2, z - 2, side + 4), ChunkStatus.FEATURES);
        rig.stage(level, Rig.square(x - 1, z - 1, side + 2), ChunkStatus.INITIALIZE_LIGHT);
      }
      rig.generate(level, all, Integer.parseInt(a[5]));
      System.out.printf("ORDER %s %s: %d chunks in %d ms%n", a[4], name, all.size(), (System.nanoTime() - t) / 1_000_000);
      rig.on(() -> {
        Rig.dump(level, x, z, side, Path.of(a[6] + "." + name));
        return null;
      });
    }
    rig.stop();
    System.exit(0);
  }
}
