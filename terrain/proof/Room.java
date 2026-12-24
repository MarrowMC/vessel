import java.lang.foreign.*;

/**
 * Native memory for one purpose that is used again and again. It only grows, so somebody who changes between worlds of different
 * heights does not take new memory each time, and it is freed when nobody uses it any more.
 */
final class Room {
  private MemorySegment all = MemorySegment.NULL;

  /** The first bytes of the room, with whatever the last user left in them. */
  MemorySegment of(long bytes) {
    if (all.byteSize() < bytes) all = Arena.ofAuto().allocate(bytes, 64);
    return all.asSlice(0, bytes);
  }
}
