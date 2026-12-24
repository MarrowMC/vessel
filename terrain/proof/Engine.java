import java.lang.foreign.*;
import java.lang.invoke.MethodHandle;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;

/** The native library. Results are written straight into memory that Java can read. */
final class Engine {
  private static final ValueLayout.OfInt I = ValueLayout.JAVA_INT;
  private static final ValueLayout.OfLong J = ValueLayout.JAVA_LONG;
  private static final AddressLayout P = ValueLayout.ADDRESS;
  private final MethodHandle compile, worker, blocks, biomes, zoom, dug, states, surface, carve, finish, sample, closeWorker, close, trap, trapText;

  Engine(Path library) {
    Linker linker = Linker.nativeLinker();
    SymbolLookup symbols = SymbolLookup.libraryLookup(library, Arena.global());
    compile = linker.downcallHandle(symbols.findOrThrow("vessel_terrain_compile"), FunctionDescriptor.of(J, P, J, J, P, J));
    worker = linker.downcallHandle(symbols.findOrThrow("vessel_terrain_worker"), FunctionDescriptor.of(J, J));
    blocks = linker.downcallHandle(symbols.findOrThrow("vessel_terrain_blocks"), FunctionDescriptor.of(I, J, I, I, P, J, P, J));
    biomes = linker.downcallHandle(symbols.findOrThrow("vessel_terrain_biomes"), FunctionDescriptor.of(I, J, I, I, P, J));
    zoom = linker.downcallHandle(symbols.findOrThrow("vessel_terrain_zoom"), FunctionDescriptor.of(I, J, P, J, P, J, J, P, J));
    dug = linker.downcallHandle(symbols.findOrThrow("vessel_terrain_dug"), FunctionDescriptor.of(I, J, I, I, I));
    states = linker.downcallHandle(symbols.findOrThrow("vessel_terrain_states"), FunctionDescriptor.of(I, J, P, J));
    surface = linker.downcallHandle(symbols.findOrThrow("vessel_terrain_surface"), FunctionDescriptor.of(I, J, I, I, P, J, J, P, J, I, P, J, P, J));
    carve = linker.downcallHandle(symbols.findOrThrow("vessel_terrain_carve"), FunctionDescriptor.of(I, J, I, I, I, P, J));
    finish = linker.downcallHandle(symbols.findOrThrow("vessel_terrain_finish"), FunctionDescriptor.of(I, J, I, I, P, J, J, P, J, P, J, P, J, P, J));
    sample = linker.downcallHandle(symbols.findOrThrow("vessel_terrain_sample"), FunctionDescriptor.of(I, J, I, P, J, P, J));
    closeWorker = linker.downcallHandle(symbols.findOrThrow("vessel_terrain_close_worker"), FunctionDescriptor.ofVoid(J));
    close = linker.downcallHandle(symbols.findOrThrow("vessel_terrain_close"), FunctionDescriptor.ofVoid(J));
    trap = linker.downcallHandle(symbols.findOrThrow("blood_cdylib_last_trap"), FunctionDescriptor.of(I));
    trapText = linker.downcallHandle(symbols.findOrThrow("blood_last_trap_msg"), FunctionDescriptor.of(P));
  }

  /** The reason a dimension was refused. */
  static final class Unsupported extends Exception {
    Unsupported(String why) {
      super(why);
    }
  }

  void check() throws Throwable {
    if ((int) trap.invokeExact() == 0) return;
    MemorySegment text = (MemorySegment) trapText.invokeExact();
    throw new IllegalStateException(text.reinterpret(4096).getString(0));
  }

  long compile(String document, long seed) throws Throwable {
    try (Arena arena = Arena.ofConfined()) {
      byte[] text = document.getBytes(StandardCharsets.UTF_8);
      MemorySegment in = arena.allocateFrom(ValueLayout.JAVA_BYTE, text);
      MemorySegment why = arena.allocate(512);
      long handle = (long) compile.invokeExact(in, (long) text.length, seed, why, 512L);
      check();
      if (handle == 0) throw new Unsupported(why.getString(0));
      return handle;
    }
  }

  long worker(long program) throws Throwable {
    long handle = (long) worker.invokeExact(program);
    check();
    if (handle == 0) throw new IllegalStateException("no worker for this program");
    return handle;
  }

  void blocks(long worker, int cx, int cz, MemorySegment beard, MemorySegment out) throws Throwable {
    int r = (int) blocks.invokeExact(worker, cx, cz, beard, beard.byteSize() / 4, out, out.byteSize());
    if (r != 1) fail(r);
  }

  boolean biomes(long worker, int cx, int cz, MemorySegment out) throws Throwable {
    int r = (int) biomes.invokeExact(worker, cx, cz, out, out.byteSize() / 2);
    if (r < 0) fail(r);
    if (r == 0) check();
    return r == 1;
  }

  /** {@code cell} holds the three coordinates of the first biome cell. */
  void zoom(long worker, MemorySegment ids, MemorySegment cell, long seed, MemorySegment out) throws Throwable {
    int r = (int) zoom.invokeExact(worker, ids, ids.byteSize() / 2, cell, 3L, seed, out, out.byteSize());
    if (r != 1) fail(r);
  }

  int dug(long worker, int x, int y, int z) throws Throwable {
    int r = (int) dug.invokeExact(worker, x, y, z);
    if (r < 0) fail(r);
    return r;
  }

  /** The block states of {@link #surface} by number. A number that no block gets has an empty text. */
  String[] states(long program) throws Throwable {
    try (Arena arena = Arena.ofConfined()) {
      MemorySegment out = arena.allocate(1 << 16);
      int n = (int) states.invokeExact(program, out, out.byteSize());
      check();
      if (n < 0) fail(n);
      if (n == 0) throw new Unsupported(out.getString(0));
      return out.getString(0).split("\n", -1);
    }
  }

  /** Finishes the last chunk of {@link #blocks}. False if the game's own code must do this chunk. */
  boolean surface(long worker, int cx, int cz, MemorySegment ids, long seed, MemorySegment facts, boolean carve, MemorySegment blocks, MemorySegment heights) throws Throwable {
    int r = (int) surface.invokeExact(worker, cx, cz, ids, ids.byteSize() / 2, seed, facts, facts.byteSize(), carve ? 1 : 0, blocks, blocks.byteSize(), heights, heights.byteSize() / 2);
    if (r < 0) fail(r);
    if (r == 0) check();
    return r == 1;
  }

  /** What the carvers remove from {@code n} x {@code n} chunks. False if the dimension has no carvers. */
  boolean carve(long worker, int x, int z, int n, MemorySegment marks) throws Throwable {
    int r = (int) carve.invokeExact(worker, x, z, n, marks, marks.byteSize() / 8);
    if (r < 0) fail(r);
    if (r == 0) check();
    return r == 1;
  }

  /** {@link #surface} with one chunk's part of {@link #carve}, or with nothing. */
  boolean finish(long worker, int cx, int cz, MemorySegment ids, long seed, MemorySegment facts, MemorySegment cave, MemorySegment blocks, MemorySegment heights) throws Throwable {
    int r = (int) finish.invokeExact(worker, cx, cz, ids, ids.byteSize() / 2, seed, facts, facts.byteSize(), cave, cave.byteSize() / 8, blocks, blocks.byteSize(), heights, heights.byteSize() / 2);
    if (r < 0) fail(r);
    if (r == 0) check();
    return r == 1;
  }

  void sample(long worker, int which, int[] grid, MemorySegment out) throws Throwable {
    try (Arena arena = Arena.ofConfined()) {
      MemorySegment g = arena.allocateFrom(I, grid);
      int r = (int) sample.invokeExact(worker, which, g, 9L, out, out.byteSize() / 4);
      if (r != 1) fail(r);
    }
  }

  private void fail(int code) throws Throwable {
    check();
    throw new IllegalStateException("the engine returned " + code);
  }

  void closeWorker(long worker) throws Throwable {
    closeWorker.invokeExact(worker);
  }

  void close(long program, long... workers) throws Throwable {
    for (long w : workers) closeWorker.invokeExact(w);
    close.invokeExact(program);
  }
}
