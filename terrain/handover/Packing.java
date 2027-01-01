import java.lang.foreign.*;
import java.lang.invoke.MethodHandle;
import java.nio.file.Path;

/**
 * DEMONSTRATION ONLY. {@code java Packing LIBRARY REGION}: unpacks captured chunks into plain numbers, lets the engine
 * pack them again ({@code src/pack.blood}), checks every block and biome, and times it.
 */
final class Packing {
  private static final ValueLayout.OfLong J = ValueLayout.JAVA_LONG;
  private static final AddressLayout P = ValueLayout.ADDRESS;

  private static final int AGAIN = 8;

  public static void main(String[] args) throws Throwable {
    SymbolLookup library = SymbolLookup.libraryLookup(Path.of(args[0]), Arena.global());
    Linker linker = Linker.nativeLinker();
    MethodHandle pack = linker.downcallHandle(library.findOrThrow("vessel_terrain_pack"), FunctionDescriptor.of(J, J, P, J, P, J, P, J));
    long packer = (long) linker.downcallHandle(library.findOrThrow("vessel_terrain_packer"), FunctionDescriptor.of(J)).invokeExact();
    Region region = new Region(Path.of(args[1]));
    int chunks = region.sizeX * region.sizeZ, sections = 24;
    MemorySegment[] plain = {memory(chunks * sections * 8192L), memory(chunks * sections * 8192L)};
    MemorySegment[] rule = {Arena.global().allocateFrom(J, 4, 8, 16), Arena.global().allocateFrom(J, 1, 3, 7)};
    for (int c = 0; c < chunks; c++) unpack(region, c, sections, plain);
    MemorySegment out = memory(1 << 20);

    long wrong = 0, words = 0;
    for (int kind = 0; kind < 2; kind++) {
      for (int c = 0; c < chunks; c++) {
        MemorySegment in = plain[kind].asSlice(c * sections * 8192L, sections * 8192L);
        long used = (long) pack.invokeExact(packer, in, sections * 4096L, rule[kind], 3L, out, out.byteSize() / 8);
        if (used == 0) throw new IllegalStateException("not packed");
        words += used;
        wrong += check(in, out, sections, kind == 0 ? 8 : 3);
      }
    }
    System.out.printf("%d chunks, %d numbers, %d wrong, %.1f KB for each chunk%n", chunks, 2L * chunks * sections * 4096, wrong, words / 128.0 / chunks);
    // Right after a chunk was made its numbers are still in the cache, so each one is packed several times in a row.
    for (int round = 0; round < 5; round++) {
      long[] time = new long[2];
      for (int kind = 0; kind < 2; kind++) {
        for (int c = 0; c < chunks; c++) {
          MemorySegment in = plain[kind].asSlice(c * sections * 8192L, sections * 8192L);
          long start = 0;
          for (int again = 0; again <= AGAIN; again++) {
            if (again == 1) start = System.nanoTime();
            long used = (long) pack.invokeExact(packer, in, sections * 4096L, rule[kind], 3L, out, out.byteSize() / 8);
          }
          time[kind] += System.nanoTime() - start;
        }
      }
      System.out.printf("blocks %.1f us, biomes %.1f us for each chunk%n", time[0] / 1e3 / chunks / AGAIN, time[1] / 1e3 / chunks / AGAIN);
    }
    if (wrong != 0) System.exit(1);
  }

  private static MemorySegment memory(long bytes) {
    return Arena.global().allocate(bytes, 64);
  }

  /** Blocks and biomes of a captured chunk as numbers, y fastest, then z, then x. */
  private static void unpack(Region region, int c, int sections, MemorySegment[] plain) {
    Region.Reader in = region.chunk(region.minX + c % region.sizeX, region.minZ + c / region.sizeX);
    in.skip(8 + 5 * 37 * 8);
    MemorySegment[] mine = {plain[0].asSlice(c * sections * 8192L, sections * 8192L), plain[1].asSlice(c * sections * 8192L, sections * 8192L)};
    for (int s = 0; s < sections; s++) in.section(mine, s, sections);
  }

  private static long check(MemorySegment in, MemorySegment out, int sections, int most) {
    long wrong = 0, at = 0;
    for (int s = 0; s < sections; s++) {
      long head = out.getAtIndex(J, at);
      int bits = (int) head & 255, kinds = (int) (head >> 8), per = bits == 0 ? 0 : 64 / bits;
      long words = at + 1, palette = words + (bits == 0 ? 0 : (4096 + per - 1) / per);
      for (int i = 0; i < 4096; i++) {
        int code = bits == 0 ? 0 : (int) (out.getAtIndex(J, words + i / per) >>> i % per * bits) & (1 << bits) - 1;
        int value = bits > most ? code : (int) (out.getAtIndex(J, palette + code / 4) >>> code % 4 * 16) & 0xffff;
        int is = in.getAtIndex(ValueLayout.JAVA_SHORT, ((i & 15) << 4 | i >> 4 & 15) * sections * 16L + s * 16L + (i >> 8)) & 0xffff;
        if (value != is) wrong++;
      }
      at = palette + (kinds + 3) / 4;
    }
    return wrong;
  }
}
