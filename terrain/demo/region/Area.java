import java.util.*;
import java.util.stream.Stream;
import net.minecraft.world.level.ChunkPos;

/** Chunks {@code (x, z)} to {@code (x + nx, z + nz)}. */
record Area(int x, int z, int nx, int nz) {
  boolean contains(ChunkPos p) {
    return p.x() >= x && p.z() >= z && p.x() < x + nx && p.z() < z + nz;
  }

  /** The same with {@code by} more chunks on every side. */
  Area grown(int by) {
    return new Area(x - by, z - by, nx + 2 * by, nz + 2 * by);
  }

  List<ChunkPos> chunks() {
    List<ChunkPos> all = new ArrayList<>(nx * nz);
    for (int i = 0; i < nx * nz; i++) all.add(new ChunkPos(x + i / nz, z + i % nz));
    return all;
  }

  /** All chunks, those nearest to one first. */
  List<ChunkPos> from(ChunkPos near) {
    var all = chunks();
    all.sort(Comparator.comparingInt(near::distanceSquared));
    return all;
  }

  /** What this area has more than a smaller one inside it. */
  List<Area> without(Area inner) {
    int x0 = inner.x - x, x1 = x + nx - inner.x - inner.nx, z0 = inner.z - z, z1 = z + nz - inner.z - inner.nz;
    return Stream.of(new Area(x, z, x0, nz), new Area(inner.x + inner.nx, z, x1, nz), new Area(inner.x, z, inner.nx, z0), new Area(inner.x, inner.z + inner.nz, inner.nx, z1))
        .filter(a -> a.nx > 0 && a.nz > 0).toList();
  }
}
