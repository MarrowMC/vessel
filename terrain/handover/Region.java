import java.io.IOException;
import java.lang.foreign.*;
import java.nio.channels.FileChannel;
import java.nio.file.*;

/**
 * DEMONSTRATION ONLY. A rectangle of finished chunks in native memory, in the layout {@code README.md}
 * describes. Here it is a mapped file that {@link Capture} wrote; the engine would fill plain memory.
 */
final class Region {
  static final long MAGIC = 0x3130_4b48_435f_4c56L; // "VL_CHK01"
  static final int HEADER = 5;
  static final ValueLayout.OfLong LONG = ValueLayout.JAVA_LONG;

  final MemorySegment memory;
  final int minX, minZ, sizeX, sizeZ;

  Region(Path file) throws IOException {
    this(map(file));
    memory.load();
  }

  /** Forgotten when nobody reads it any more. */
  private static MemorySegment map(Path file) throws IOException {
    try (FileChannel in = FileChannel.open(file, StandardOpenOption.READ)) {
      return in.map(FileChannel.MapMode.READ_ONLY, 0, in.size(), Arena.ofAuto());
    }
  }

  /** A region that lies in memory already: the numbers of the header, where each chunk's record begins, and the records. */
  Region(MemorySegment memory) throws IOException {
    this.memory = memory;
    if (memory.get(LONG, 0) != MAGIC) throw new IOException("no region");
    minX = (int) memory.get(LONG, 8);
    minZ = (int) memory.get(LONG, 16);
    sizeX = (int) memory.get(LONG, 24);
    sizeZ = (int) memory.get(LONG, 32);
  }

  boolean contains(int x, int z) {
    return x >= minX && z >= minZ && x < minX + sizeX && z < minZ + sizeZ && start(x, z) != 0;
  }

  long start(int x, int z) {
    return memory.get(LONG, 8L * (HEADER + (long) (z - minZ) * sizeX + x - minX));
  }

  /** The record of a chunk and what lies behind it. */
  MemorySegment record(int x, int z) {
    return memory.asSlice(start(x, z));
  }

  Reader chunk(int x, int z) {
    return new Reader(memory, start(x, z));
  }

  /** Reads a chunk from front to back. */
  static final class Reader {
    private final MemorySegment memory;
    private long at;

    Reader(MemorySegment memory, long at) {
      this.memory = memory;
      this.at = at;
    }

    int integer() {
      int v = memory.get(ValueLayout.JAVA_INT, at);
      at += 4;
      return v;
    }

    short[] shorts(int count) {
      short[] into = new short[count];
      MemorySegment.copy(memory, ValueLayout.JAVA_SHORT, at, into, 0, count);
      at += 2L * count;
      return into;
    }

    long word() {
      long v = memory.get(LONG, at);
      at += 8;
      return v;
    }

    /** Lists may end in the middle of a word. */
    void align() {
      at = at + 7 & -8;
    }

    void words(long[] into) {
      MemorySegment.copy(memory, LONG, at, into, 0, into.length);
      at += 8L * into.length;
    }

    long[] words(int count) {
      long[] into = new long[count];
      words(into);
      return into;
    }

    byte[] bytes(int count) {
      byte[] into = new byte[count];
      MemorySegment.copy(memory, ValueLayout.JAVA_BYTE, at, into, 0, count);
      at += count;
      return into;
    }

    void skip(long bytes) {
      at += bytes;
    }

    long position() {
      return at;
    }

    /**
     * Reads a section and writes the numbers of its blocks and biomes into columns of {@code sections * 16}, y fastest,
     * then z, then x. What is null is left out.
     */
    void section(MemorySegment[] plain, int s, int sections) {
      word();
      int kinds = integer(), entries = integer();
      int[][] palette = {new int[entries & 0xffff], new int[entries >>> 16]};
      for (int[] p : palette) for (int i = 0; i < p.length; i++) p[i] = integer();
      align();
      for (int kind = 0; kind < 2; kind++) {
        int bits = kinds >> 8 * kind & 255, per = bits == 0 ? 0 : 64 / bits;
        long[] packed = bits == 0 ? null : words((4096 + per - 1) / per);
        if (plain[kind] == null) continue;
        for (int i = 0; i < 4096; i++) {
          int code = bits == 0 ? 0 : (int) (packed[i / per] >>> i % per * bits) & (1 << bits) - 1;
          int value = palette[kind].length == 0 ? code : palette[kind][code];
          plain[kind].setAtIndex(ValueLayout.JAVA_SHORT, ((i & 15) << 4 | i >> 4 & 15) * sections * 16L + s * 16L + (i >> 8), (short) value);
        }
      }
    }

    /** Goes past one kind of light. */
    void light(int count) {
      byte[] kinds = bytes(count);
      align();
      for (byte k : kinds) if (k == 17) skip(2048);
    }
  }
}
