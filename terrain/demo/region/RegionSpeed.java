import java.lang.foreign.*;
import java.nio.file.*;
import java.util.*;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.level.ChunkPos;

/**
 * DEMONSTRATION ONLY. {@code RegionSpeed LIBRARY SEED PORT DIMENSION SIDE THREADS ROUNDS}: makes far apart squares of finished
 * chunks and says what each part costs, from the seed to the record. The first half of the rounds only warms up. The hash
 * tells whether two libraries make the same. Where a structure brings a monster it is not the same in every run: the game writes
 * the attributes of a monster in the order of a hash that changes from one process to the next.
 */
public final class RegionSpeed {
  private static final com.sun.management.OperatingSystemMXBean PROCESS =
      (com.sun.management.OperatingSystemMXBean) java.lang.management.ManagementFactory.getOperatingSystemMXBean();

  public static void main(String[] a) throws Throwable {
    Thread.currentThread().setUncaughtExceptionHandler((t, e) -> {
      e.printStackTrace();
      Runtime.getRuntime().halt(1);
    });
    Path library = Path.of(a[0]);
    int side = Integer.parseInt(a[4]), threads = Integer.parseInt(a[5]), rounds = Integer.parseInt(a[6]), n = side * side;
    var rig = new Rig(Path.of("."), Long.parseLong(a[1]), Integer.parseInt(a[2]));
    ServerLevel level = rig.level(a[3]);
    var engine = new Engine(library);
    var s = RegionProof.Setup.of(engine, level);
    long before = memory();
    var crew = new Crew(library, engine, s.dimension(), s.program(), level, new LightTable(), threads);
    List<List<Double>> parts = new ArrayList<>();
    for (int i = 0; i < Crew.PARTS.length; i++) parts.add(new ArrayList<>());
    List<Double> cpu = new ArrayList<>(), wall = new ArrayList<>(), first = new ArrayList<>();
    long bare = 0, decorated = 0, hash = 0, size = 0;
    for (int r = 0; r < rounds; r++) {
      var area = new Area(3000 + 200 * (r % 8), 5000, side, side);
      crew.keep(new Area(0, 0, 0, 0));
      crew.clock();
      long start = System.nanoTime(), used = PROCESS.getProcessCpuTime();
      var firstAt = new java.util.concurrent.atomic.AtomicLong(Long.MAX_VALUE);
      List<Crew.Made> all = Collections.synchronizedList(new ArrayList<>());
      var left = crew.make(area.from(new ChunkPos(area.x() + side / 2, area.z() + side / 2)), m -> {
        firstAt.accumulateAndGet(System.nanoTime(), Math::min);
        all.add(m);
      });
      long end = System.nanoTime();
      double each = (PROCESS.getProcessCpuTime() - used) / 1e6 / n;
      if (!left.isEmpty()) System.out.println("  left to the game: " + left.size() + ", " + crew.why);
      var done = crew.clock();
      System.out.printf("round %d: %d chunks in %.0f ms, the first after %.0f ms, %.3f ms CPU for each%n", r, n, (end - start) / 1e6, (firstAt.get() - start) / 1e6, each);
      if (r < 8) {
        Region region = Crew.gather(all);
        size = region.memory.byteSize();
        // By chunk, because the order in which threads finish them is chance.
        for (ChunkPos p : area.chunks()) if (region.contains(p.x(), p.z())) hash += hash(all, p);
      }
      if (r < rounds / 2) continue;
      cpu.add(each);
      wall.add((end - start) / 1e6);
      first.add((firstAt.get() - start) / 1e6);
      for (int i = 0; i < parts.size(); i++) parts.get(i).add(done.parts()[i] / n);
      bare = done.bare();
      decorated = done.decorated();
    }
    System.out.printf("%s, squares of %d, %d threads: %.3f [%.3f] ms CPU for a finished chunk, %.0f ms in all, first after %.0f ms; %d decorated, %d bare; %.1f KB a record, engine memory %.0f MB, load %.0f; hash %x%n", a[3], side, threads,
        middle(cpu), Collections.min(cpu), middle(wall), middle(first), decorated, bare, size / 1024.0 / n, (memory() - before) / 1048576.0, PROCESS.getSystemLoadAverage(), hash);
    for (int i = 0; i < parts.size(); i++) System.out.printf("  %-28s %7.3f%n", Crew.PARTS[i], middle(parts.get(i)));
    Runtime.getRuntime().halt(0);
  }

  private static long hash(List<Crew.Made> all, ChunkPos p) {
    for (var m : all) {
      for (int i = 0; i < m.places().length; i += 4) {
        if (m.places()[i] == p.x() && m.places()[i + 1] == p.z()) return Arrays.hashCode(m.words().asSlice(8 * m.places()[i + 2], 8 * m.places()[i + 3]).toArray(Region.LONG)) * 0x9E3779B97F4A7C15L;
      }
    }
    return 0;
  }

  static double middle(List<Double> all) {
    return all.stream().sorted().skip(all.size() / 2).findFirst().orElse(0.0);
  }

  /**
   * What the native code of the process has in use, records that Java has not let go of aside. Asked from the library of the system,
   * because the memory of the process is mostly Java's heap.
   */
  private static long memory() throws Throwable {
    System.gc();
    Thread.sleep(500);
    var linker = Linker.nativeLinker();
    var ask = linker.defaultLookup().find("mallinfo2");
    if (ask.isEmpty()) return 0;
    var ten = MemoryLayout.structLayout(Collections.nCopies(10, ValueLayout.JAVA_LONG).toArray(MemoryLayout[]::new));
    try (Arena arena = Arena.ofConfined()) {
      var all = (MemorySegment) linker.downcallHandle(ask.get(), FunctionDescriptor.of(ten)).invokeExact((SegmentAllocator) arena);
      // Large pieces that lie alone, and small ones.
      return all.getAtIndex(ValueLayout.JAVA_LONG, 4) + all.getAtIndex(ValueLayout.JAVA_LONG, 7);
    }
  }
}
