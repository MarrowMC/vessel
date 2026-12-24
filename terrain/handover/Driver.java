import java.lang.management.ManagementFactory;
import java.nio.file.*;
import java.util.*;
import java.util.function.BooleanSupplier;

import com.sun.management.ThreadMXBean;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.*;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.chunk.LevelChunk;
import net.minecraft.world.level.chunk.status.ChunkStatus;

/**
 * DEMONSTRATION ONLY. Runs a list of commands from {@code -Dhandover.script} inside the server, one after the other:
 *
 * <pre>
 * say COMMAND             a command of the game
 * in DIMENSION            where everything else happens, minecraft:overworld at first
 * live X Z SIZE           make a square of chunks live, but not ticking
 * tick X Z SIZE           make a square of chunks tick, and wait for it
 * drop X Z SIZE           let go of the square and wait until it has left memory
 * capture X Z SIZE FILE   write the square in the native layout
 * disk FILE               take chunks from FILE where the game would read its disk
 * direct FILE             the same chunks arrive as a region and go live directly
 * saver LIBRARY           from now on the engine saves regions that arrive
 * saved X Z SIZE          lets game and engine save each live chunk and compares what the game would read
 * costs save X Z SIZE     what both ways to save cost on one thread
 * settle LIBRARY FILE NEW the engine takes fluids that have nowhere to go off the lists for the first tick
 * unsettled X Z SIZE FILE NEW  lets the game look at what was taken off, and fails if anything happens
 * leave                   chunks come from the game again; what was not asked for goes
 * step N                  run N game ticks while the game is frozen
 * dump X Z SIZE FILE      fingerprints for compare.py
 * relight X Z SIZE        works the light out again from nothing and says where the game has another
 * detail X Z SIZE PART FILE  one part of the same facts, readable
 * costs disk X Z SIZE     what the steps from disk cost on one thread
 * costs send X Z SIZE     the same from a live chunk to a client's chunk
 * player X Z VIEW HOW [FILE]  a player jumps to a chunk; HOW is remote, local or open (local, but all tickets at once).
 *                         With FILE the region arrives only after the jump
 * join X Z VIEW HOW [FILE]    the same for a player who joins there
 * resident                how many chunks wait to be saved
 * empty                   take all animals and monsters away, their dice differ in every run
 * save                    write everything. The game would leave out chunks in which only scheduled ticks have run
 * flush                   the same, but chunks that are still as they arrived keep the copy the engine has written
 * stop
 * </pre>
 */
public final class Driver {
  /** Keeps chunks for as long as the script wants. The game's own types run out or are saved with the world. */
  private static final TicketType HOLD = new TicketType(TicketType.NO_TIMEOUT, TicketType.FLAG_LOADING | TicketType.FLAG_SIMULATION | TicketType.FLAG_KEEP_DIMENSION_ACTIVE);

  private static final List<String> script = new ArrayList<>();
  private static BooleanSupplier waiting = () -> true;
  private static int next = -1;
  private static ServerLevel home;

  /** Called between two ticks, on the main thread. */
  public static void tick(MinecraftServer server) {
    if (next < 0) {
      next = 0;
      String text = System.getProperty("handover.script");
      if (text != null) for (String line : text.split(";")) if (!line.isBlank()) script.add(line.strip());
    }
    try {
      while (next < script.size() && waiting.getAsBoolean()) {
        waiting = () -> true;
        String line = script.get(next++);
        System.out.println("handover> " + line);
        run(server, home == null ? server.overworld() : home, line, line.split(" "));
      }
    } catch (Throwable t) {
      t.printStackTrace();
      Runtime.getRuntime().halt(3);
    }
  }

  private static void run(MinecraftServer server, ServerLevel level, String line, String[] a) throws Throwable {
    ServerChunkCache chunks = level.getChunkSource();
    switch (a[0]) {
      case "say" -> server.getCommands().performPrefixedCommand(server.createCommandSourceStack(), line.substring(4));
      case "in" -> {
        for (ServerLevel l : server.getAllLevels()) if (l.dimension().identifier().toString().equals(a[1])) home = l;
        if (home == null) throw new IllegalArgumentException(line);
      }
      case "live", "tick" -> {
        load(level, a, a[0].equals("live") ? 33 : 31);
        // The game puts villagers' places and saved entities off to the next ticks.
        int[] ticks = {5};
        waiting = () -> ticks[0]-- == 0;
      }
      case "drop" -> {
        square(a, p -> List.of(33, 31).forEach(l -> chunks.ticketStorage.removeTicket(new Ticket(HOLD, l), p)));
        int[] polls = {0}, calm = {0};
        waiting = () -> {
          String still = busy(chunks, a);
          if (++polls[0] % 400 == 0) System.out.println("handover: waits for " + still);
          // A light task on its way from one queue to the next is in neither, so one look is not enough.
          calm[0] = still == null ? calm[0] + 1 : 0;
          if (calm[0] < 4) return false;
          System.gc();
          return true;
        };
      }
      case "capture" -> Capture.write(level, at(a, 1), at(a, 2), at(a, 3), Path.of(a[4]));
      case "disk" -> Handover.use(level, new Region(Path.of(a[1])), Handover.Way.DISK);
      case "direct" -> {
        Region region = new Region(Path.of(a[1]));
        Handover.use(level, region, Handover.Way.DIRECT);
        measure(line, level, region.sizeX * region.sizeZ, () -> {
          var done = Handover.arrive(level, region);
          chunks.mainThreadProcessor.managedBlock(done::isDone);
          done.join();
        });
      }
      case "settle" -> Settle.shorten(Path.of(a[1]), Path.of(a[2]), Path.of(a[3]), level.getSectionsCount());
      case "unsettled" -> {
        if (Settle.check(level, new Region(Path.of(a[4])), new Region(Path.of(a[5])), at(a, 1), at(a, 2), at(a, 3)) > 0) throw new IllegalStateException(line);
      }
      case "saver" -> Saving.use(level, Path.of(a[1]));
      case "saved" -> {
        if (Saving.check(level, squareOf(level, a), true) > 0) throw new IllegalStateException(line);
      }
      case "leave" -> Handover.leave();
      case "step" -> {
        server.tickRateManager().stepGameIfPaused(at(a, 1));
        waiting = () -> !server.tickRateManager().isSteppingForward();
      }
      case "dump" -> Dump.write(level, at(a, 1), at(a, 2), at(a, 3), Path.of(a[4]));
      case "relight" -> Dump.relight(level, at(a, 1), at(a, 2), at(a, 3));
      case "detail" -> Dump.detail(level, at(a, 1), at(a, 2), at(a, 3), a[4], Path.of(a[5]));
      case "costs" -> {
        List<ChunkPos> all = new ArrayList<>();
        square(new String[] {"", a[2], a[3], a[4]}, all::add);
        if (a[1].equals("disk")) Costs.disk(level, all);
        else if (a[1].equals("save")) Saving.costs(level, squareOf(level, new String[] {"", a[2], a[3], a[4]}));
        else Costs.send(level, all.stream().map(p -> level.getChunk(p.x(), p.z())).toList());
      }
      case "player", "join" -> player(server, level, a);
      case "resident" -> System.out.println("handover: loaded " + chunks.chunkMap.updatingChunkMap.size() + ", to be saved " + chunks.chunkMap.chunksToEagerlySave.size());
      case "empty" -> {
        List<Entity> all = new ArrayList<>();
        level.getAllEntities().forEach(all::add);
        all.forEach(Entity::discard);
      }
      case "save" -> {
        List<LevelChunk> all = new ArrayList<>();
        for (ChunkHolder h : chunks.chunkMap.visibleChunkMap.values()) if (h.getChunkIfPresentUnchecked(ChunkStatus.FULL) instanceof LevelChunk c) all.add(c);
        all.forEach(LevelChunk::markUnsaved);
        measure(line, level, all.size(), () -> server.saveEverything(false, true, true));
      }
      case "flush" -> {
        int[] n = {0, 0};
        for (ChunkHolder h : chunks.chunkMap.visibleChunkMap.values()) {
          if (!(h.getChunkIfPresentUnchecked(ChunkStatus.FULL) instanceof LevelChunk c)) continue;
          if (!Saving.isUntouched(c)) c.markUnsaved();
          n[c.isUnsaved() ? 1 : 0]++;
        }
        System.out.println("handover: " + n[1] + " chunks for the game to save, " + n[0] + " are saved");
        measure(line, level, n[0] + n[1], () -> server.saveEverything(false, true, true));
      }
      case "stop" -> server.halt(false);
      default -> throw new IllegalArgumentException(line);
    }
  }

  /** What keeps the chunks of a square from being forgotten in full. A region may only arrive when nothing does. */
  private static String busy(ServerChunkCache chunks, String[] a) {
    // The game takes a short ticket whenever it looks a chunk up, and forgets to end them while it is frozen.
    chunks.ticketStorage.purgeStaleTickets(chunks.chunkMap);
    int[] there = {0};
    square(a, p -> there[0] += chunks.chunkMap.getUpdatingChunkIfPresent(p.pack()) == null ? 0 : 1);
    ThreadedLevelLightEngine light = chunks.getLightEngine();
    light.tryScheduleUpdate();
    if (there[0] > 0) return there[0] + " chunks";
    if (!chunks.chunkMap.pendingUnloads.isEmpty()) return chunks.chunkMap.pendingUnloads.size() + " unloads";
    if (chunks.chunkMap.lightTaskDispatcher.hasWork() || !light.lightTasks.isEmpty() || light.scheduled.get()) return "light";
    return chunks.chunkMap.activeChunkWrites.get() > 0 ? "writes" : null;
  }

  private static void player(MinecraftServer server, ServerLevel level, String[] a) throws Exception {
    int view = at(a, 3);
    Region cold = a.length > 5 ? new Region(Path.of(a[5])) : null;
    boolean joins = a[0].equals("join"), near = !a[4].equals("remote");
    ChunkPos to = new ChunkPos(at(a, 1), at(a, 2));
    if (!joins) server.getPlayerList().setViewDistance(2);
    Costs.Bot[] who = {joins ? null : new Costs.Bot(level, near)};
    boolean[] jumped = {false};
    long[] start = {0, 0, 0}, arrived = {0};
    // First the chunks where the player joins, they do not count if he jumps.
    waiting = () -> {
      Costs.Bot bot = who[0];
      if (bot != null && bot.chunks() < bot.wanted()) return false;
      if (!jumped[0]) {
        jumped[0] = true;
        Timeline.begin();
        start[0] = System.nanoTime();
        if (cold != null) {
          Handover.use(level, cold, Handover.Way.DIRECT);
          Handover.arrive(level, cold, to).thenRun(() -> arrived[0] = System.nanoTime());
        }
        server.getPlayerList().setViewDistance(view);
        if (joins) who[0] = new Costs.Bot(level, near, to);
        else bot.jump(to.x(), to.z());
        start[1] = server.getTickCount();
        start[2] = (long) (processCpu() * 1e6);
        if (a[4].equals("open")) {
          // The game lets only four chunks of a player load at a time, which makes sense for a slow disk.
          square(new String[] {"", "" + (at(a, 1) - view - 1), "" + (at(a, 2) - view - 1), "" + (2 * view + 3)},
              p -> level.getChunkSource().ticketStorage.addTicket(new Ticket(HOLD, 31), p));
        }
        return false;
      }
      if (server.getTickCount() < start[1] + 2) return false; // the view follows a tick later
      int has = bot.chunks();
      double wall = Timeline.sent(has) / 1e3;
      System.out.printf("measured %s %s view %d: %d chunks, %.0f chunks/s, wall %.3f s, %d ticks, %d batches, cpu %.1f us/chunk%n",
          a[0], a[4], view, has, has / wall, wall, server.getTickCount() - start[1], bot.batches, (processCpu() * 1e6 - start[2]) / has);
      if (arrived[0] != 0) System.out.printf("    region arrived after %.1f ms%n", Timeline.millis(arrived[0]));
      Timeline.print();
      server.getPlayerList().remove(bot.player);
      return true;
    };
  }

  private static int at(String[] a, int i) {
    return Integer.parseInt(a[i]);
  }

  private static void square(String[] a, java.util.function.Consumer<ChunkPos> each) {
    int size = at(a, 3);
    for (int i = 0; i < size * size; i++) each.accept(new ChunkPos(at(a, 1) + i % size, at(a, 2) + i / size));
  }

  private static List<LevelChunk> squareOf(ServerLevel level, String[] a) {
    List<LevelChunk> all = new ArrayList<>();
    square(a, p -> all.add(level.getChunk(p.x(), p.z())));
    return all;
  }

  private static void load(ServerLevel level, String[] a, int ticket) throws Exception {
    ServerChunkCache chunks = level.getChunkSource();
    // Around ticking chunks there are two rings of live ones, less busy from ring to ring.
    int x = at(a, 1), z = at(a, 2), size = at(a, 3), rings = 33 - ticket;
    List<ChunkPos> all = new ArrayList<>();
    square(new String[] {"", "" + (x - rings), "" + (z - rings), "" + (size + 2 * rings)}, all::add);
    measure(String.join(" ", a), level, all.size(), () -> {
      square(a, p -> chunks.ticketStorage.addTicket(new Ticket(HOLD, ticket), p));
      chunks.runDistanceManagerUpdates(); // before this the holders still show their old level
      int[] from = {0};
      chunks.mainThreadProcessor.managedBlock(() -> {
        while (from[0] < all.size() && ready(chunks, all.get(from[0]))) from[0]++;
        return from[0] == all.size();
      });
      var light = chunks.getLightEngine().waitForPendingTasks(x, z);
      chunks.getLightEngine().tryScheduleUpdate();
      chunks.mainThreadProcessor.managedBlock(light::isDone);
    });
  }

  /** Whether a chunk has come as far as its tickets allow. */
  private static boolean ready(ServerChunkCache chunks, ChunkPos p) {
    ChunkHolder h = chunks.chunkMap.getVisibleChunkIfPresent(p.pack());
    if (h == null) return false;
    var future = switch (h.getFullStatus()) {
      case ENTITY_TICKING -> h.getEntityTickingChunkFuture();
      case BLOCK_TICKING -> h.getTickingChunkFuture();
      default -> h.getFullChunkFuture();
    };
    return future.isDone() && future.getNow(ChunkHolder.UNLOADED_LEVEL_CHUNK).isSuccess();
  }

  // ---- measuring ----

  interface Work {
    void run() throws Exception;
  }

  /** Time, CPU time and memory of some work, for each group of threads and for each chunk. */
  static void measure(String what, ServerLevel level, int count, Work work) throws Exception {
    ThreadMXBean threads = (ThreadMXBean) ManagementFactory.getThreadMXBean();
    Map<Long, long[]> before = usage(threads);
    Probe.reset();
    double cpu = processCpu();
    long start = System.nanoTime();
    work.run();
    double wall = (System.nanoTime() - start) / 1e9;
    double total = processCpu() - cpu;
    Map<String, double[]> groups = new TreeMap<>();
    usage(threads).forEach((id, now) -> {
      long[] was = before.getOrDefault(id, new long[2]);
      var info = threads.getThreadInfo(id);
      String name = info == null ? "gone" : info.getThreadName().replaceAll("[-# ]*\\d+$", "");
      double[] g = groups.computeIfAbsent(name, k -> new double[2]);
      g[0] += (now[0] - was[0]) / 1e3 / count;
      g[1] += (now[1] - was[1]) / 1024.0 / count;
    });
    System.out.printf("measured %s: %d chunks, %.0f chunks/s, wall %.3f s, cpu %.1f us/chunk%n", what, count, count / wall, wall, total * 1e6 / count);
    double[] java = new double[2];
    groups.forEach((name, g) -> {
      java[0] += g[0];
      java[1] += g[1];
      if (g[0] >= 0.5 || g[1] >= 1) System.out.printf("  %-28s %8.1f us %8.1f KB%n", name, g[0], g[1]);
    });
    System.out.printf("  %-28s %8.1f us %8.1f KB%n", "all Java threads", java[0], java[1]);
    Probe.print(count);
  }

  private static Map<Long, long[]> usage(ThreadMXBean threads) {
    long[] ids = threads.getAllThreadIds(), cpu = threads.getThreadCpuTime(ids), bytes = threads.getThreadAllocatedBytes(ids);
    Map<Long, long[]> all = new HashMap<>();
    for (int i = 0; i < ids.length; i++) all.put(ids[i], new long[] {cpu[i], bytes[i]});
    return all;
  }

  /** Compiler and garbage collector included. */
  private static double processCpu() {
    return ((com.sun.management.OperatingSystemMXBean) ManagementFactory.getOperatingSystemMXBean()).getProcessCpuTime() / 1e9;
  }
}
