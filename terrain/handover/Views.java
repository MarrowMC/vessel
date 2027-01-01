import it.unimi.dsi.fastutil.longs.*;
import net.minecraft.server.level.*;
import net.minecraft.util.Util;

/**
 * DEMONSTRATION ONLY. Lets a player's view fill as fast as the main thread can take finished chunks.
 *
 * <p>The game lets only four chunks of all views load at a time and sends once per tick, at most 64 on average. That
 * protects a slow disk and a slow line. Finished chunks need no disk, and a player in the same process has no line. So
 * they get their tickets at once, nearest first and a few at a time, in the time that is left between two ticks.
 *
 * <p>Main thread only.
 */
public final class Views {
  /** Chunks that go live in one go. More would make the server late for its next tick, fewer cost more bookkeeping. */
  private static final int BATCH = Integer.getInteger("handover.batch", 64);
  /** For measurements: without this, the game brings finished chunks into a view in its own way. */
  private static final boolean ON = !"no".equals(System.getProperty("handover.views"));
  /** Chunks in one message batch. The client works through a batch in one frame, about 0.08 ms for each chunk. */
  private static final int SENT_TOGETHER = 64;

  /** Chunks in a view that wait for their ticket, by their distance from the nearest player. */
  private static final LongLinkedOpenHashSet[] waiting = new LongLinkedOpenHashSet[34];
  /** Chunks that have their ticket from here. */
  private static final LongSet ours = new LongOpenHashSet();
  /** How many tickets of a chunk the game's own queue may still take away. Until it has, the chunk stays with the game. */
  private static final Long2IntOpenHashMap games = new Long2IntOpenHashMap();

  static {
    for (int i = 0; i < waiting.length; i++) waiting[i] = new LongLinkedOpenHashSet();
  }

  /** Start of {@code DistanceManager.PlayerTicketTracker.onLevelChange}. True if the game has nothing left to do. */
  public static boolean change(DistanceManager manager, long chunk, boolean was, boolean is) {
    if (!ON || was == is || !Handover.isHome(manager)) return false;
    if (is) {
      if (games.get(chunk) == 0 && Handover.comes(chunk)) {
        waiting[Math.min(manager.playerTicketManager.getLevel(chunk), waiting.length - 1)].add(chunk);
        return true;
      }
      games.addTo(chunk, 1);
      return false;
    }
    for (LongLinkedOpenHashSet ring : waiting) if (ring.remove(chunk)) return true;
    if (!ours.remove(chunk)) return false;
    manager.ticketStorage.removeTicket(chunk, ticket());
    return true;
  }

  /** The game's queue has taken a ticket away. */
  public static void removed(DistanceManager manager, long chunk) {
    if (Handover.isHome(manager) && games.addTo(chunk, -1) <= 1) games.remove(chunk);
  }

  /** Start of {@code ServerChunkCache.pollTask}, which the server calls as long as it has time before the next tick. */
  public static boolean poll(ServerChunkCache chunks) {
    if (!ON || !Handover.isHome(chunks.distanceManager)) return false;
    // First everything that follows from the last batch, so that the nearest chunks are on their way first.
    if (!chunks.mainThreadProcessor.pendingRunnables.isEmpty()) return false;
    // The server goes on asking for up to 50 ms after the next tick is due. Nothing here is worth a late tick.
    if (Util.getNanos() >= chunks.level.getServer().nextTickTimeNanos) return false;
    boolean more = admit(chunks);
    // Whatever was admitted is worked off now, before the next batch: the game goes on from here.
    return send(chunks, more ? SENT_TOGETHER : 1);
  }

  /** Start of {@code ServerChunkCache.tick}: a server without any time left still goes on. */
  public static void tick(ServerChunkCache chunks) {
    if (Handover.isHome(chunks.distanceManager)) admit(chunks);
  }

  /** Gives tickets to the nearest chunks that have arrived. */
  private static boolean admit(ServerChunkCache chunks) {
    int left = BATCH;
    for (LongLinkedOpenHashSet ring : waiting) {
      for (LongIterator all = ring.iterator(); left > 0 && all.hasNext(); ) {
        long chunk = all.nextLong();
        if (!Handover.isHere(chunk)) continue;
        all.remove();
        ours.add(chunk);
        chunks.ticketStorage.addTicket(chunk, ticket());
        left--;
      }
      if (left == 0) break;
    }
    return left < BATCH;
  }

  /** Sends what is ready to players in this process. The game would wait for the next tick, and for more ticks after a big batch. */
  private static boolean send(ServerChunkCache chunks, int least) {
    boolean any = false;
    for (ServerPlayer player : chunks.level.players()) {
      var sender = player.connection.chunkSender;
      if (!sender.memoryConnection || sender.pendingChunks.size() < least || sender.unacknowledgedBatches >= sender.maxUnacknowledgedBatches) continue;
      sender.batchQuota = SENT_TOGETHER;
      int before = sender.pendingChunks.size();
      sender.sendNextChunks(player);
      any |= sender.pendingChunks.size() < before;
    }
    return any;
  }

  /** Nothing comes any more: the game gets the chunks that still wait. */
  static void leave(ServerChunkCache chunks) {
    var tracker = chunks.distanceManager.playerTicketManager;
    for (LongLinkedOpenHashSet ring : waiting) {
      LongList left = new LongArrayList(ring);
      ring.clear();
      left.forEach(chunk -> tracker.onLevelChange(chunk, false, true));
    }
  }

  private static Ticket ticket() {
    return new Ticket(TicketType.PLAYER_LOADING, DistanceManager.PLAYER_TICKET_LEVEL);
  }
}
