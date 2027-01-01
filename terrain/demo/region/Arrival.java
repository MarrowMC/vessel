import java.nio.file.Path;
import java.util.*;
import java.util.concurrent.*;
import net.minecraft.server.level.*;
import net.minecraft.world.level.ChunkPos;

/**
 * DEMONSTRATION ONLY. {@code Arrival LIBRARY SEED PORT THREADS VIEW ROUNDS STRIPS [KINDS]}: a player without a client in a running
 * server gets chunks that nobody has seen before, by turns from the game alone and from the engine by way of the handover.
 *
 * <ul>
 *   <li>{@code ROUNDS} jumps of each kind to fresh places, until the player has every chunk of the view. The first jump of
 *       each kind is cold: nothing of that way has run in this process.
 *   <li>As many joins: the player leaves, and another one appears at a fresh place.
 *   <li>A flight over {@code STRIPS} strips of 8 chunks as wide as the view: how many new chunks a second reach the player.
 * </ul>
 *
 * KINDS is some of {@code engine,game}.
 */
public final class Arrival {
  /**
   * Chunks beside the view that the game wants to know, too: it makes one ring more than the player sees, water at its edge
   * looks into the next, and that one needs neighbours with light. If one is missing, the game starts to make chunks there
   * itself, and those arrive a second time with the next region.
   */
  private static final int BESIDE = 3;
  private static final int STRIP = 8;

  private final Rig rig;
  private final ServerLevel level;
  private final Crew crew;
  private Costs.Bot bot;

  private Arrival(Rig rig, ServerLevel level, Crew crew) throws Exception {
    this.rig = rig;
    this.level = level;
    this.crew = crew;
    // This stays on for the jumps without the engine, too: chunks that have not arrived are made by the game. Those that
    // have must not be, or their light counts twice.
    Handover.use(level, null, Handover.Way.DIRECT);
    bot = rig.on(() -> {
      var b = new Costs.Bot(level, true);
      level.getChunkSource().distanceManager.ticketDispatcher.maxChunksInExecution = 4096;
      return b;
    });
  }

  public static void main(String[] a) throws Throwable {
    Thread.currentThread().setUncaughtExceptionHandler((t, e) -> {
      e.printStackTrace();
      Runtime.getRuntime().halt(1);
    });
    Path library = Path.of(a[0]);
    int threads = Integer.parseInt(a[3]), view = Integer.parseInt(a[4]), rounds = Integer.parseInt(a[5]), strips = Integer.parseInt(a[6]);
    var rig = new Rig(Path.of("."), Long.parseLong(a[1]), Integer.parseInt(a[2]));
    ServerLevel level = rig.level("overworld");
    var engine = new Engine(library);
    var s = RegionProof.Setup.of(engine, level);
    var arrival = new Arrival(rig, level, new Crew(library, engine, s.dimension(), s.program(), level, new LightTable(), threads));
    var kinds = List.of((a.length > 7 ? a[7] : "engine,game").split(","));
    for (int r = 0; r < rounds; r++) for (String kind : kinds) {
      boolean ours = kind.equals("engine");
      ChunkPos fresh = new ChunkPos(2000 + 400 * r, ours ? 4000 : -4000), other = new ChunkPos(fresh.x(), 3 * fresh.z());
      arrival.arrive(ours, "jump " + r, fresh, view, () -> arrival.look(fresh, view));
      arrival.arrive(ours, "join " + r, other, view, () -> arrival.join(other, view));
    }
    if (strips > 0) arrival.fly(new ChunkPos(2000, 9000), view, strips);
    Runtime.getRuntime().halt(0);
  }

  private interface Way {
    void go() throws Exception;
  }

  /** The player gets to a fresh place by {@code way}. Says how long it takes until all chunks are there. */
  private void arrive(boolean ours, String name, ChunkPos to, int view, Way way) throws Throwable {
    rig.on(() -> {
      answer();
      return null;
    });
    if (ours) crew.keep(new Area(0, 0, 0, 0));
    crew.clock();
    double before = processCpu();
    long start = System.nanoTime();
    var marks = new LinkedHashMap<Integer, Double>();
    CompletableFuture<?> making = null;
    if (ours) {
      // The game asks for chunks as soon as the player stands there. Those that are on their way it waits for.
      var wanted = new Area(to.x(), to.z(), 1, 1).grown(view + BESIDE).from(to);
      var coming = Handover.expect(level, wanted);
      way.go();
      making = CompletableFuture.runAsync(() -> bring(wanted, coming));
    } else way.go();
    int[] has = {0, 1};
    for (int near : new int[] {1, 49, Integer.MAX_VALUE}) {
      while (has[0] < Math.min(near, has[1])) {
        if (making != null && making.isCompletedExceptionally()) making.get();
        if (System.nanoTime() - start > 120_000_000_000L) throw new IllegalStateException("the player has " + has[0] + " of " + has[1] + " chunks, missing " + rig.on(this::missing));
        Thread.sleep(1);
        has = rig.on(() -> {
          answer();
          return new int[] {bot.chunks(), bot.wanted()};
        });
        // Before the move is known the player still has the old view.
        if (!rig.on(() -> bot.player.getChunkTrackingView().contains(to.x(), to.z()))) has = new int[] {0, 1};
      }
      marks.put(has[0], (System.nanoTime() - start) / 1e6);
    }
    if (making != null) making.get();
    int all = has[0];
    var text = new StringBuilder();
    marks.forEach((n, t) -> text.append(String.format(" %d after %.0f ms,", n, t)));
    var done = crew.clock();
    System.out.printf("%s %s%s:%s %.2f ms CPU for each%n", name, ours ? "engine" : "game", name.endsWith(" 0") ? ", cold" : "", text, (processCpu() - before) / all);
    if (ours) System.out.printf("    %d decorated, %d bare, %.2f ms of the engine's threads for each%n", done.decorated(), done.bare(), Arrays.stream(done.parts()).sum() / all);
  }

  /** Makes chunks and hands them over as they come. */
  private void bring(List<ChunkPos> wanted, Handover.Coming coming) {
    try {
      var left = crew.make(wanted, m -> {
        try {
          coming.arrive(Crew.gather(List.of(m)));
        } catch (java.io.IOException e) {
          throw new java.io.UncheckedIOException(e);
        }
      });
      if (!left.isEmpty()) System.out.println("  left to the game: " + left.size() + ", " + crew.why);
      coming.end(left);
    } catch (Throwable t) {
      throw new IllegalStateException(t);
    }
  }

  /** The player sees new strips as fast as they can be made and handed over. */
  private void fly(ChunkPos from, int view, int strips) throws Throwable {
    crew.keep(new Area(0, 0, 0, 0));
    var first = new Area(from.x(), from.z(), 1, 1).grown(view + BESIDE);
    bring(first.from(from), Handover.expect(level, first.chunks()));
    look(from, view);
    waitForAll();
    int wide = first.nz(), edge = first.x() + first.nx();
    crew.clock();
    double before = processCpu();
    long start = System.nanoTime();
    // While the server hands one strip to the player, the next one is made.
    ExecutorService ahead = Executors.newSingleThreadExecutor();
    Future<?> next = ahead.submit(() -> strip(edge, first));
    for (int i = 1; i <= strips; i++) {
      next.get();
      int x = edge + STRIP * i;
      if (i < strips) next = ahead.submit(() -> strip(x, first));
      look(new ChunkPos(from.x() + STRIP * i, from.z()), view);
      waitForAll();
    }
    double seconds = (System.nanoTime() - start) / 1e9;
    int made = STRIP * strips * wide;
    double each = (processCpu() - before) / made;
    var done = crew.clock();
    System.out.printf("flight, view %d: %d chunks in %.1f s, %.0f chunks/s, %.0f blocks/s, %.2f ms CPU for each; 250 a second take %.1f cores; %d decorated, %d bare%n",
        view, made, seconds, made / seconds, STRIP * 16 * strips / seconds, each, each / 4, done.decorated(), done.bare());
    for (int i = 0; i < Crew.PARTS.length; i++) System.out.printf("    %-28s %7.3f ms for each%n", Crew.PARTS[i], done.parts()[i] / made);
  }

  private void strip(int x, Area first) {
    try {
      // Behind the strip only what the next one still touches is kept.
      crew.keep(new Area(x - 16, first.z() - 16, 80, first.nz() + 32));
      var area = new Area(x, first.z(), STRIP, first.nz());
      bring(area.from(new ChunkPos(x, first.z() + first.nz() / 2)), Handover.expect(level, area.chunks()));
    } catch (Throwable t) {
      throw new IllegalStateException(t);
    }
  }

  private void look(ChunkPos to, int view) throws Exception {
    rig.on(() -> {
      rig.server.getPlayerList().setViewDistance(view);
      bot.player.teleportTo(to.x() * 16 + 8, 200, to.z() * 16 + 8);
      // A client would answer with its new place.
      level.getChunkSource().move(bot.player);
      return null;
    });
  }

  /** The player leaves, and another one joins where nobody has been. */
  private void join(ChunkPos at, int view) throws Exception {
    rig.on(() -> {
      var players = rig.server.getPlayerList();
      players.remove(bot.player);
      players.setViewDistance(view);
      bot = new Costs.Bot(level, true, at);
      return null;
    });
  }

  /** Waits until the player has all chunks of the view. */
  private void waitForAll() throws Exception {
    long start = System.nanoTime();
    // Only the next tick knows the new view.
    int tick = rig.on(rig.server::getTickCount);
    while (rig.on(rig.server::getTickCount) < tick + 2) Thread.sleep(2);
    while (true) {
      int[] has = rig.on(() -> {
        answer();
        return new int[] {bot.chunks(), bot.wanted()};
      });
      if (has[0] >= has[1]) return;
      if (System.nanoTime() - start > 120_000_000_000L) throw new IllegalStateException("the player has " + has[0] + " of " + has[1] + " chunks, missing " + rig.on(this::missing));
      Thread.sleep(2);
    }
  }

  /** What a client does all 15 seconds, or it is thrown out: says that it is still there. */
  private void answer() throws ReflectiveOperationException {
    var asked = net.minecraft.server.network.ServerCommonPacketListenerImpl.class.getDeclaredField("keepAlivePending");
    asked.setAccessible(true);
    asked.setBoolean(bot.player.connection, false);
  }

  /** The first chunks the player waits for, and how far the game is with each. */
  private String missing() {
    var all = new StringBuilder();
    bot.player.getChunkTrackingView().forEach(p -> {
      var holder = level.getChunkSource().chunkMap.getVisibleChunkIfPresent(p.pack());
      if (all.length() < 600 && (holder == null || holder.getTickingChunk() == null)) all.append(p).append(' ').append(holder == null ? "no holder" : holder.getTicketLevel() + " " + holder.getLatestStatus() + " " + holder.getFullStatus()).append("; ");
    });
    return bot.player.position() + " " + bot.player.connection.isAcceptingMessages() + " " + all;
  }

  private static double processCpu() {
    return ((com.sun.management.OperatingSystemMXBean) java.lang.management.ManagementFactory.getOperatingSystemMXBean()).getProcessCpuTime() / 1e6;
  }
}
