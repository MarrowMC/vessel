import java.lang.foreign.*;
import java.util.*;
import java.util.concurrent.*;
import net.minecraft.world.level.ChunkPos;

/**
 * DEMONSTRATION ONLY. What the carvers remove, square by square, for all threads of a level. The game's threads take chunks
 * in no order, so a thread that kept a square of its own would walk the same tunnels again and again.
 */
final class Caves {
  private static final int SIDE = 16, KEPT = 16;
  private static final MemorySegment NONE = MemorySegment.NULL;

  /**
   * The last used squares. Memory goes when neither this map nor a thread at work knows the square.
   *
   * <p>Not a {@code CompletableFuture}: a thread of the game that waits for one begins with another chunk meanwhile, in the
   * same buffers.
   */
  private final Map<Long, FutureTask<MemorySegment>> squares = new LinkedHashMap<>(32, 0.75f, true) {
    @Override
    protected boolean removeEldestEntry(Map.Entry<Long, FutureTask<MemorySegment>> eldest) {
      return size() > KEPT;
    }
  };
  private final int perChunk;

  /** {@code height} is that of the noise stage. */
  Caves(int height) {
    perChunk = 256 * 8 * ((height + 63) / 64);
  }

  /** The marks of one chunk, or nothing. A thread that asks for a square another one is walking waits for it. */
  MemorySegment chunk(Engine engine, long worker, int x, int z) throws Exception {
    int sx = x & -SIDE, sz = z & -SIDE;
    FutureTask<MemorySegment> square;
    synchronized (squares) {
      square = squares.computeIfAbsent(ChunkPos.pack(sx, sz), k -> new FutureTask<>(() -> walk(engine, worker, sx, sz)));
    }
    // Only the first call does the work. If that is another thread than the one that made the task, its worker is free:
    // it waits here.
    square.run();
    MemorySegment all = square.get();
    return all == NONE ? NONE : all.asSlice((long) perChunk * ((x - sx) * SIDE + z - sz), perChunk);
  }

  private MemorySegment walk(Engine engine, long worker, int sx, int sz) {
    var marks = Arena.ofAuto().allocate((long) perChunk * SIDE * SIDE, 64);
    try {
      return engine.carve(worker, sx, sz, SIDE, marks) ? marks : NONE;
    } catch (Throwable t) {
      throw new IllegalStateException(t);
    }
  }
}
