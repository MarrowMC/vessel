import java.util.function.Supplier;
import net.minecraft.world.level.chunk.ChunkAccess;

/**
 * While chunks are made outside the game's pipeline, some of the game's code asks the running world and not the chunks at
 * hand: a cat looks up which structure it stands in. The world would begin to make that chunk itself, or wait for the very
 * thread that asks. So for a thread that works on new chunks the world answers with those.
 *
 * <p>And only one thread at a time may let the game's code work on new chunks: the game never does it on two, and some of its
 * pieces keep what they are doing in shared fields.
 */
public final class AtHand {
  interface Chunks {
    /** Throws {@link UnsupportedOperationException} for a chunk that is not at hand. */
    ChunkAccess get(int x, int z);
  }

  private static final ThreadLocal<Chunks> CHUNKS = new ThreadLocal<>();

  static synchronized <T> T with(Chunks chunks, Supplier<T> work) {
    Chunks before = CHUNKS.get();
    CHUNKS.set(chunks);
    try {
      return work.get();
    } finally {
      if (before == null) CHUNKS.remove();
      else CHUNKS.set(before);
    }
  }

  /** Start of {@code ServerChunkCache.getChunk}: the chunk that this thread works on, or null for every other thread. */
  public static ChunkAccess chunk(int x, int z) {
    Chunks chunks = CHUNKS.get();
    return chunks == null ? null : chunks.get(x, z);
  }
}
