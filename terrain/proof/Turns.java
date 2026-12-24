import java.lang.foreign.*;
import java.nio.file.Path;
import java.util.*;
import net.minecraft.world.level.ChunkPos;

/** The fixed order in which chunks are decorated. The engine defines it, in {@code src/plan.blood}, and nobody else. */
record Turns(int side, int reach, int[] turn) {
  static Turns of(Path library) {
    var linker = Linker.nativeLinker();
    var symbols = SymbolLookup.libraryLookup(library.toAbsolutePath(), Arena.global());
    var ask = linker.downcallHandle(symbols.findOrThrow("vessel_region_turns"), FunctionDescriptor.of(ValueLayout.JAVA_INT, ValueLayout.ADDRESS, ValueLayout.JAVA_LONG));
    try (Arena arena = Arena.ofConfined()) {
      var out = arena.allocate(ValueLayout.JAVA_INT, 256);
      int both = (int) ask.invokeExact(out, 256L), side = both & 0xffff;
      return new Turns(side, both >> 16, out.asSlice(0, 4L * side * side).toArray(ValueLayout.JAVA_INT));
    } catch (Throwable t) {
      throw new IllegalStateException(t);
    }
  }

  int count() {
    return turn.length;
  }

  /** Chunks of one turn never touch the same blocks. */
  int of(ChunkPos p) {
    return turn[Math.floorMod(p.x(), side) * side + Math.floorMod(p.z(), side)];
  }

  void sort(List<ChunkPos> chunks) {
    chunks.sort(Comparator.comparingInt(this::of));
  }
}
