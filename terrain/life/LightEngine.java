import java.lang.foreign.*;
import java.lang.invoke.MethodHandle;
import java.nio.file.Path;

/** The native light. One object per thread. */
final class LightEngine implements AutoCloseable {
  static final int ABSENT = 0, DARK = 1, BRIGHT = 2, MIXED = 3;
  private static final ValueLayout.OfInt I = ValueLayout.JAVA_INT;
  private static final ValueLayout.OfLong J = ValueLayout.JAVA_LONG;
  private static final AddressLayout P = ValueLayout.ADDRESS;
  private final MethodHandle light, close, trap, trapText;
  private final long handle;

  LightEngine(Path library, LightTable table) throws Throwable {
    Linker linker = Linker.nativeLinker();
    SymbolLookup symbols = SymbolLookup.libraryLookup(library, Arena.global());
    var open = linker.downcallHandle(symbols.findOrThrow("vessel_terrain_light_open"), FunctionDescriptor.of(J, P, J, P, J, P, J));
    light = linker.downcallHandle(symbols.findOrThrow("vessel_terrain_light"), FunctionDescriptor.of(I, J, P, J, P, J, I, I, I, I, P, J, P, J));
    close = linker.downcallHandle(symbols.findOrThrow("vessel_terrain_light_close"), FunctionDescriptor.ofVoid(J));
    trap = linker.downcallHandle(symbols.findOrThrow("blood_cdylib_last_trap"), FunctionDescriptor.of(I));
    trapText = linker.downcallHandle(symbols.findOrThrow("blood_last_trap_msg"), FunctionDescriptor.of(P));
    try (Arena arena = Arena.ofConfined()) {
      var states = arena.allocateFrom(ValueLayout.JAVA_BYTE, table.states);
      var closed = arena.allocateFrom(ValueLayout.JAVA_BYTE, table.closed);
      var why = arena.allocate(512);
      handle = (long) open.invokeExact(states, states.byteSize(), closed, closed.byteSize(), why, 512L);
      check();
      if (handle == 0) throw new IllegalStateException(why.getString(0));
    }
  }

  private void check() throws Throwable {
    if ((int) trap.invokeExact() == 0) return;
    MemorySegment text = (MemorySegment) trapText.invokeExact();
    throw new IllegalStateException(text.reinterpret(4096).getString(0));
  }

  /** Lights a region, see {@code terrain.light.Light.region}. Blocks are numbered as in {@link LightTable}. */
  void region(MemorySegment blocks, MemorySegment tops, int nx, int nz, int ny, boolean sky, MemorySegment kinds, MemorySegment out) throws Throwable {
    int r = (int) light.invokeExact(handle, blocks, blocks.byteSize() / 2, tops, tops.byteSize(), nx, nz, ny, sky ? 1 : 0, kinds, kinds.byteSize(), out, out.byteSize());
    if (r == 1) return;
    check();
    throw new IllegalStateException("light returned " + r);
  }

  @Override
  public void close() throws IllegalStateException {
    try {
      close.invokeExact(handle);
    } catch (Throwable t) {
      throw new IllegalStateException(t);
    }
  }
}
