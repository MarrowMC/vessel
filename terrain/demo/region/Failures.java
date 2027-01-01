import com.google.gson.*;
import java.lang.foreign.*;
import java.lang.invoke.MethodHandle;
import java.lang.management.ManagementFactory;
import java.nio.file.*;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.*;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.level.ChunkPos;

/**
 * DEMONSTRATION ONLY. {@code Failures LIBRARY SEED PORT}: what must happen when something goes wrong. Calls on closed handles come
 * back at once, worlds that do not fit are refused with a reason, a thread that fails takes nobody with it, threads without work
 * sleep, and memory that nobody uses any more is freed.
 */
public final class Failures {
  private static final ValueLayout.OfInt I = ValueLayout.JAVA_INT;
  private static final ValueLayout.OfLong J = ValueLayout.JAVA_LONG;
  private static final AddressLayout P = ValueLayout.ADDRESS;
  private static final int INVALID = -1, SHORT = -4, LOST = -5;

  private interface Check {
    void run() throws Throwable;
  }

  private final Path library;
  private final ServerLevel level;
  private final Engine engine;
  private final RegionProof.Setup setup;
  private final SymbolLookup symbols;
  private int failed;

  public static void main(String[] a) throws Throwable {
    Thread.currentThread().setUncaughtExceptionHandler((t, e) -> {
      e.printStackTrace();
      Runtime.getRuntime().halt(1);
    });
    var rig = new Rig(Path.of("."), Long.parseLong(a[1]), Integer.parseInt(a[2]));
    var all = new Failures(Path.of(a[0]), rig.level("the_nether"));
    all.check("a closed program and a closed worker say so", all::closed);
    all.check("many handles come and go", all::manyHandles);
    all.check("a world of unfit height is refused with a reason", all::unfit);
    all.check("a list that is too short is refused and harms nothing", all::shortList);
    all.check("a host thread that fails ends all others", all::hostFails);
    all.check("a lane that traps is told apart, and its site can be closed", all::laneTraps);
    all.check("threads that wait for others sleep", all::waiting);
    all.check("room for changing worlds is taken once", all::rooms);
    all.check("regions are freed", all::regions);
    System.out.println(all.failed == 0 ? "holds" : "DOES NOT HOLD: " + all.failed);
    System.out.flush();
    Runtime.getRuntime().halt(all.failed == 0 ? 0 : 1);
  }

  private Failures(Path library, ServerLevel level) throws Throwable {
    this.library = library;
    this.level = level;
    engine = new Engine(library);
    setup = RegionProof.Setup.of(engine, level);
    symbols = SymbolLookup.libraryLookup(library, Arena.global());
  }

  /** What has not come back after a minute never will. Its thread is left behind. */
  private void check(String what, Check check) throws Exception {
    var done = new CompletableFuture<Void>();
    var thread = new Thread(() -> {
      try {
        check.run();
        done.complete(null);
      } catch (Throwable t) {
        done.completeExceptionally(t);
      }
    });
    thread.setDaemon(true);
    thread.start();
    String why = "";
    try {
      done.get(60, TimeUnit.SECONDS);
    } catch (TimeoutException e) {
      why = "it does not come back: " + Arrays.stream(thread.getStackTrace()).filter(f -> !f.getClassName().startsWith("java")).findFirst().orElse(null);
    } catch (ExecutionException e) {
      why = e.getCause().toString();
    }
    if (!why.isEmpty()) failed++;
    System.out.println((why.isEmpty() ? "  fine   " : "  WRONG  ") + what + (why.isEmpty() ? "" : ": " + why));
  }

  private static void must(boolean good, String what) {
    if (!good) throw new IllegalStateException(what);
  }

  private MethodHandle call(String name, MemoryLayout result, MemoryLayout... arguments) {
    return Linker.nativeLinker().downcallHandle(symbols.findOrThrow(name), FunctionDescriptor.of(result, arguments));
  }

  private Crew crew(int threads) throws Throwable {
    return new Crew(library, engine, setup.dimension(), setup.program(), level, new LightTable(), threads);
  }

  private long program() throws Throwable {
    return engine.compile(Game.document(setup.dimension()).toString(), 1);
  }

  private void closed() throws Throwable {
    var worker = call("vessel_terrain_worker", J, J);
    var closeWorker = call("vessel_terrain_close_worker", I, J);
    var close = call("vessel_terrain_close", I, J);
    long program = program(), one = engine.worker(program);
    must((int) closeWorker.invokeExact(one) == 1 && (int) closeWorker.invokeExact(one) == INVALID, "closing a worker twice");
    must((int) close.invokeExact(program) == 1, "closing the program");
    must((long) worker.invokeExact(program) == 0, "a worker for a closed program");
    must((int) close.invokeExact(program) == INVALID, "closing the program twice");
    var states = call("vessel_terrain_states", I, J, P, J);
    try (Arena arena = Arena.ofConfined()) {
      int told = (int) states.invokeExact(program, arena.allocate(1 << 16), 1L << 16);
      must(told == INVALID, "the states of a closed program: " + told);
    }
  }

  /** There is room for 65,536 at once. If each that was closed kept its place, this would end early. */
  private void manyHandles() throws Throwable {
    var open = call("vessel_terrain_saver", J, P, J, P, J, P, J, I);
    var close = call("vessel_terrain_saver_close", I, J);
    try (Arena arena = Arena.ofConfined()) {
      MemorySegment nothing = arena.allocate(48, 8);
      for (int i = 0; i < 70_000; i++) {
        long one = (long) open.invokeExact(nothing, 0L, nothing, 1L, nothing, 6L, 0);
        must(one != 0, "number " + i + " was refused");
        int closed = (int) close.invokeExact(one);
        must(closed == 1, "closing number " + i + " says " + closed);
      }
    }
  }

  private void unfit() throws Throwable {
    // Not a multiple of 32, more than light can take, and more than a height map can hold.
    for (int height : new int[] {272, 512, 1024}) {
      JsonObject document = Game.document(setup.dimension());
      document.addProperty("height", height);
      long program = engine.compile(document.toString(), 1);
      String why = "nothing";
      try (var crew = new Crew(library, engine, setup.dimension(), program, level, new LightTable(), 1)) {
        crew.region(List.of(new ChunkPos(0, 0)));
      } catch (IllegalStateException e) {
        why = String.valueOf(e.getMessage());
      }
      must(why.contains("a world of " + height + " blocks"), height + " blocks: " + why);
      engine.close(program);
    }
  }

  private void shortList() throws Throwable {
    var asked = call("vessel_region_asked", J, J, P, J);
    try (var crew = crew(1); Arena arena = Arena.ofConfined()) {
      MemorySegment two = arena.allocate(I, 2);
      long told = (long) asked.invokeExact(crew.handle(0), two, 2L);
      must(told == SHORT, "a list for two of four numbers: " + told);
      crew.region(List.of(new ChunkPos(0, 0)));
    }
  }

  private void hostFails() throws Throwable {
    var crew = crew(3);
    var done = new AtomicInteger();
    String why = "nothing";
    try {
      crew.make(new Area(0, 0, 24, 24).chunks(), m -> {
        if (done.incrementAndGet() == 3) throw new IllegalArgumentException("on purpose");
      });
    } catch (IllegalArgumentException e) {
      why = e.getMessage();
    }
    must(why.equals("on purpose"), "the reason is " + why);
    // Each of the others may have been at work on one of the 36 squares, and take one more before it hears.
    must(done.get() <= 7, "the others went on: " + done.get());
    crew.close();
  }

  private void laneTraps() throws Throwable {
    var crew = crew(2);
    // A lane that has never decorated anything has no blocks to copy.
    var blocks = call("vessel_terrain_guest_blocks", I, J, I, I, P, J);
    var trap = call("blood_cdylib_last_trap", I);
    long lane = crew.handle(1);
    var close = call("vessel_region_close_lane", I, J);
    int[] told = {0, 0, 0};
    var thread = new Thread(() -> {
      try (Arena arena = Arena.ofConfined()) {
        int nothing = (int) blocks.invokeExact(lane, 0, 0, arena.allocate(2), 1L);
        told[0] = (int) trap.invokeExact();
        told[1] = (int) close.invokeExact(lane);
        told[2] = (int) close.invokeExact(lane);
      } catch (Throwable t) {
        throw new IllegalStateException(t);
      }
    });
    thread.start();
    thread.join();
    must(told[0] != 0, "the call did not trap");
    must(told[1] == LOST && told[2] == INVALID, "closing it says " + told[1] + " and then " + told[2]);
    // The other lane and the site do not care.
    must((int) close.invokeExact(crew.handle(0)) == 1, "the other lane can not be closed");
  }

  /** One lane comes back with a question for the game, and nobody answers for a while. The other one soon finds nothing to do. */
  private void waiting() throws Throwable {
    var want = call("vessel_region_want", J, J, P, J);
    var work = call("vessel_region_work", J, J, I);
    var threads = (com.sun.management.ThreadMXBean) ManagementFactory.getThreadMXBean();
    try (var crew = crew(2); Arena arena = Arena.ofShared()) {
      // In reach of a fortress of seed 90210, and of something in most other worlds.
      List<ChunkPos> all = new Area(-14, 36, 12, 12).chunks();
      MemorySegment list = arena.allocate(I, 2L * all.size());
      for (int i = 0; i < all.size(); i++) {
        list.setAtIndex(I, 2L * i, all.get(i).x());
        list.setAtIndex(I, 2L * i + 1, all.get(i).z());
      }
      must((long) want.invokeExact(crew.site(), list, 2L * all.size()) == 1, "want");
      long asks;
      do asks = (long) work.invokeExact(crew.handle(0), 1);
      while (asks == 1);
      must(asks > 1, "the game was never asked: " + asks);
      long[] ends = {0};
      var other = new Thread(() -> {
        try {
          do ends[0] = (long) work.invokeExact(crew.handle(1), 0);
          while (ends[0] > 0);
        } catch (Throwable t) {
          throw new IllegalStateException(t);
        }
      });
      other.start();
      long before = -1, used = 0;
      // It has things to do at first. Then half a second must pass with hardly any work.
      for (int i = 0; i < 40 && (before < 0 || used > 50_000_000); i++) {
        before = threads.getThreadCpuTime(other.threadId());
        Thread.sleep(500);
        used = threads.getThreadCpuTime(other.threadId()) - before;
      }
      must(other.isAlive(), "it ended although a chunk is on its way: " + ends[0]);
      long left;
      do left = (long) work.invokeExact(crew.handle(0), 0);
      while (left > 0);
      other.join();
      must(left == 0 && ends[0] == 0, "the lanes end with " + left + " and " + ends[0]);
      must(used <= 50_000_000, String.format("%.2f s of CPU in half a second", used / 1e9));
    }
  }

  private void rooms() {
    var room = new Room();
    long before = room.of(1 << 20).address();
    for (int i = 0; i < 1000; i++) {
      must(room.of(1 << 10).byteSize() == 1 << 10, "too much");
      must(room.of(1 << 20).address() == before, "new memory for the world that was here before");
    }
  }

  /** Files that are mapped for regions must go away with them. */
  private void regions() throws Throwable {
    Path file = Files.createTempFile(Path.of("").toAbsolutePath(), "region", ".bin");
    try (var crew = crew(1); var out = Files.newByteChannel(file, StandardOpenOption.WRITE)) {
      out.write(crew.region(List.of(new ChunkPos(0, 0))).memory.asByteBuffer());
    }
    for (int i = 0; i < 50; i++) must(new Region(file).contains(0, 0), "the chunk is not in the file");
    for (int i = 0; i < 50 && mapped(file) > 0; i++) {
      System.gc();
      Thread.sleep(100);
    }
    must(mapped(file) == 0, mapped(file) + " of 50 are still there");
  }

  private static long mapped(Path file) throws Exception {
    try (var lines = Files.lines(Path.of("/proc/self/maps"))) {
      return lines.filter(l -> l.contains(file.getFileName().toString())).count();
    }
  }
}
