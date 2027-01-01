import java.io.*;
import java.lang.foreign.*;
import java.lang.invoke.MethodHandle;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.util.*;
import java.util.concurrent.*;
import java.util.function.Consumer;
import net.minecraft.core.*;
import net.minecraft.core.registries.*;
import net.minecraft.nbt.*;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.util.Mth;
import net.minecraft.world.entity.ai.village.poi.PoiTypes;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.biome.*;
import net.minecraft.world.level.block.*;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.levelgen.structure.*;
import net.minecraft.world.level.storage.loot.BuiltInLootTables;

/**
 * DEMONSTRATION ONLY. The engine's site for one level, see {@code terrain/src/region.blood}, and the threads that work on it.
 * Where the engine comes to something it does not know, the thread that met it lets the game's own code do it and goes on.
 */
final class Crew implements AutoCloseable {
  /** In the order of {@code terrain.regions.CARVERS} and what follows it. */
  static final String[] PARTS = {"carvers", "biomes", "noise, aquifers, ores", "rules, dug blocks, heights", "widen", "pack", "structures", "features", "light", "handing chunks over"};
  private static final int OVER = 0, FINISHED = 1, PIECES_WANTED = 2, FEATURE_WANTED = 3, STARTS_WANTED = 4, LOST = -5;
  private static final int FILLED = 1, FLUID = 2, TICKS = 4, FLUID_TICKS = 8, SOUGHT = 16, ENTITY = 32;
  private static final ValueLayout.OfInt I = ValueLayout.JAVA_INT;
  private static final ValueLayout.OfLong J = ValueLayout.JAVA_LONG;
  private static final ValueLayout.OfShort S = ValueLayout.JAVA_SHORT;
  private static final ValueLayout.OfByte B = ValueLayout.JAVA_BYTE;
  private static final ValueLayout.OfDouble D = ValueLayout.JAVA_DOUBLE;
  private static final AddressLayout P = ValueLayout.ADDRESS;

  /** Some finished chunks: four numbers for each, its x and z, its first word and how many, and the words of all. */
  record Made(long[] places, MemorySegment words) {}

  private final MethodHandle lane, want, keep, lost, broken, clock, work, asked, spare, made, take, put, closeLane, close, trap, trapText;
  private final SymbolLookup symbols;
  private final Structures structures;
  /** Templates of structures. The site reads them as long as it works. */
  private final Shelf shelves;
  private final long shelf;
  /** Lays out what only the game's code knows. */
  private final StartMaker maker;
  private final long site;
  private final List<Lane> lanes = new ArrayList<>();
  private final ExecutorService threads;
  /** Pieces of structures that the game builds itself. They remember what they decided, so all threads share them, one at a time. */
  private final Map<Long, Map<Structure, Decorator.Known>> starts = new HashMap<>();
  /** Why the last call left chunks to the game. */
  String why = "";
  /** How often the game's own code had to help. */
  final java.util.concurrent.atomic.AtomicLong pieces = new java.util.concurrent.atomic.AtomicLong(), features = new java.util.concurrent.atomic.AtomicLong();

  Crew(Path library, Engine engine, Game.Dimension d, long program, ServerLevel level, LightTable table, int count) throws Throwable {
    Linker linker = Linker.nativeLinker();
    symbols = SymbolLookup.libraryLookup(library, Arena.global());
    var open = linker.downcallHandle(symbols.findOrThrow("vessel_region_open"), FunctionDescriptor.of(J, J, J, P, J, P, J, P, J, P, J, P, J, P, J, P, J, P, J, P, J, P, J, P, J, P, J));
    lane = linker.downcallHandle(symbols.findOrThrow("vessel_region_lane"), FunctionDescriptor.of(J, J));
    want = linker.downcallHandle(symbols.findOrThrow("vessel_region_want"), FunctionDescriptor.of(J, J, P, J));
    keep = linker.downcallHandle(symbols.findOrThrow("vessel_region_keep"), FunctionDescriptor.of(J, J, I, I, I, I));
    lost = linker.downcallHandle(symbols.findOrThrow("vessel_region_lost"), FunctionDescriptor.of(J, J, P, J, P, J));
    broken = linker.downcallHandle(symbols.findOrThrow("vessel_region_break"), FunctionDescriptor.of(J, J));
    clock = linker.downcallHandle(symbols.findOrThrow("vessel_region_clock"), FunctionDescriptor.of(J, J, P, J));
    work = linker.downcallHandle(symbols.findOrThrow("vessel_region_work"), FunctionDescriptor.of(J, J, I));
    asked = linker.downcallHandle(symbols.findOrThrow("vessel_region_asked"), FunctionDescriptor.of(J, J, P, J));
    spare = linker.downcallHandle(symbols.findOrThrow("vessel_region_spare"), FunctionDescriptor.of(D, J, D));
    made = linker.downcallHandle(symbols.findOrThrow("vessel_region_made"), FunctionDescriptor.of(J, J));
    take = linker.downcallHandle(symbols.findOrThrow("vessel_region_take"), FunctionDescriptor.of(J, J, P, J, P, J));
    put = linker.downcallHandle(symbols.findOrThrow("vessel_region_put"), FunctionDescriptor.of(J, J, I, I, I, I, P, J));
    closeLane = linker.downcallHandle(symbols.findOrThrow("vessel_region_close_lane"), FunctionDescriptor.of(I, J));
    close = linker.downcallHandle(symbols.findOrThrow("vessel_region_close"), FunctionDescriptor.of(I, J));
    trap = linker.downcallHandle(symbols.findOrThrow("blood_cdylib_last_trap"), FunctionDescriptor.of(I));
    trapText = linker.downcallHandle(symbols.findOrThrow("blood_last_trap_msg"), FunctionDescriptor.of(P));

    tell("mallopt", FunctionDescriptor.of(I, I, I), ALONE, 128 << 10);
    // The site reads the document of the features itself. All else about them stays in Java.
    var known = new FeatureEngine(library, table, level);
    known.close();
    structures = new Structures(library, engine);
    var source = level.getChunkSource();
    maker = new StartMaker(level.dimension(), source.getGenerator(), source.randomState(), level, source.getGeneratorState(), level.registryAccess(), level.getStructureTemplateManager());
    Structures.templates = level.getStructureTemplateManager();
    List<Holder<Biome>> biomes = known.biomes.entrySet().stream().sorted(Map.Entry.comparingByValue()).<Holder<Biome>>map(Map.Entry::getKey).toList();
    var document = Structures.dimension(d);
    var names = new ListTag();
    for (var b : biomes) names.add(StringTag.valueOf(Structures.name(b)));
    document.put("world_biomes", names);
    shelves = new Shelf(library);
    String folder = System.getProperty("vessel.shelves");
    var opened = shelves.open(level, table, folder == null ? Files.createTempDirectory(Path.of("").toAbsolutePath(), "shelves") : Path.of(folder));
    shelf = opened.handle();
    long pack = structures.read(program, shelf, Shelf.join(opened.registries(), document));
    try {
      site = open(open, engine, d, program, pack, level, table, known);
    } finally {
      structures.close(pack);
    }
    for (int i = 0; i < count; i++) {
      long handle = (long) lane.invokeExact(site);
      check();
      lanes.add(new Lane(handle, new Decorator(library, handle, handle, level, table.number, biomes, known.steps, starts)));
    }
    tell("malloc_trim", FunctionDescriptor.of(I, J), 0L);
    threads = Executors.newFixedThreadPool(count, r -> {
      var t = new Thread(r, "engine");
      t.setDaemon(true);
      return t;
    });
  }

  /**
   * What the library of the system should do with memory that the engine has freed: give it back. Reading the documents of a level
   * takes 200 MB for a moment. And without a limit the library learns to put spread out chunks between small things, and
   * then a jump of view 12 holds 420 MB for the 230 MB that are in use. Where it is not that of GNU nothing is said.
   */
  private static void tell(String what, FunctionDescriptor how, Object... values) throws Throwable {
    var call = Linker.nativeLinker().defaultLookup().find(what);
    if (call.isPresent()) Linker.nativeLinker().downcallHandle(call.get(), how).invokeWithArguments(values);
  }

  /** {@code M_MMAP_THRESHOLD}: whatever is larger lies alone and goes back at once. Spread out chunks have 196 KB. */
  private static final int ALONE = -3;

  private long open(MethodHandle open, Engine engine, Game.Dimension d, long program, long pack, ServerLevel level, LightTable table, FeatureEngine known) throws Throwable {
    BlockState[] states = Ground.states(engine.states(program));
    int n = table.number.length;
    var words = new ArrayList<String>();
    words.add("DUMMY");
    short[] shorts = new short[states.length + n];
    for (int i = 0; i < states.length; i++) if (states[i] != null) shorts[i] = (short) table.number(states[i]);
    int[] ints = new int[3 * n + d.biomeList.size()];
    byte[] facts = new byte[n];
    Map<Block, Integer> entities = new HashMap<>();
    for (int i = 0; i < n; i++) {
      int at = table.number[i] & 0xffff;
      BlockState s = Block.stateById(i);
      var fluid = s.getFluidState();
      ints[at] = i;
      ints[n + at] = BuiltInRegistries.BLOCK.getId(s.getBlock());
      ints[2 * n + at] = BuiltInRegistries.FLUID.getId(fluid.getType());
      facts[at] = (byte) ((s.isAir() ? 0 : FILLED) | (fluid.isEmpty() ? 0 : FLUID) | (s.isAir() || !s.isRandomlyTicking() ? 0 : TICKS)
          | (fluid.isEmpty() || !fluid.isRandomlyTicking() ? 0 : FLUID_TICKS) | (PoiTypes.hasPoi(s) ? SOUGHT : 0) | (s.hasBlockEntity() ? ENTITY : 0));
      if (s.hasBlockEntity()) shorts[states.length + at] = (short) (int) entities.computeIfAbsent(s.getBlock(), b -> {
        var made = ((EntityBlock) b).newBlockEntity(BlockPos.ZERO, s);
        if (made == null) return 0;
        words.add(BuiltInRegistries.BLOCK_ENTITY_TYPE.getKey(made.getType()).toString());
        return words.size() - 1;
      });
    }
    int mobs = words.size();
    words.addAll(Facts.roomMobs());
    words.add(BuiltInLootTables.SIMPLE_DUNGEON.identifier().toString());
    var numbers = level.registryAccess().lookupOrThrow(Registries.BIOME).asHolderIdMap();
    byte[] climate = new byte[d.biomeList.size()];
    for (int i = 0; i < climate.length; i++) {
      ints[3 * n + i] = numbers.getId(d.biomeList.get(i));
      climate[i] = (byte) (int) known.biomes.get(d.biomeList.get(i));
    }
    long[] sizes = {states.length, n, climate.length, mobs, 4, 8, Mth.ceillog2(n), 1, 3, Mth.ceillog2(numbers.size())};
    long[] seeds = {level.getSeed(), BiomeManager.obfuscateSeed(level.getSeed()), level.dimensionType().hasSkyLight() ? 1 : 0};
    try (Arena arena = Arena.ofConfined()) {
      MemorySegment why = arena.allocate(512), rules = Ground.facts(states, arena);
      byte[] text = String.join("\n", words).getBytes(StandardCharsets.UTF_8);
      long handle = (long) open.invokeExact(program, pack, arena.allocateFrom(B, known.document), (long) known.document.length, arena.allocateFrom(J, seeds), (long) seeds.length,
          arena.allocateFrom(J, sizes), (long) sizes.length, arena.allocateFrom(S, shorts), (long) shorts.length, arena.allocateFrom(I, ints), (long) ints.length,
          arena.allocateFrom(B, facts), (long) facts.length, arena.allocateFrom(B, climate), (long) climate.length, rules, rules.byteSize(), arena.allocateFrom(B, text), (long) text.length,
          arena.allocateFrom(B, table.states), (long) table.states.length, arena.allocateFrom(B, table.closed), (long) table.closed.length, why, 512L);
      check();
      if (handle == 0) throw new IllegalStateException(why.getString(0));
      return handle;
    }
  }

  private void check() throws Throwable {
    if ((int) trap.invokeExact() == 0) return;
    MemorySegment text = (MemorySegment) trapText.invokeExact();
    throw new IllegalStateException(text.reinterpret(4096).getString(0));
  }

  /** What lies outside the area is forgotten, except for what others inside still need to know. */
  void keep(Area a) throws Throwable {
    if ((long) keep.invokeExact(site, a.x(), a.z(), a.nx(), a.nz()) != 1) throw new IllegalStateException("keep");
    check();
    starts.keySet().removeIf(k -> !a.grown(16).contains(ChunkPos.unpack(k)));
  }

  /**
   * Makes finished chunks. Those that stand first are made first, and {@code ready} gets them as they come, on the thread that made
   * them. Returns those that only the game can make.
   */
  List<ChunkPos> make(List<ChunkPos> wanted, Consumer<Made> ready) throws Throwable {
    try (Arena arena = Arena.ofConfined()) {
      MemorySegment list = arena.allocate(I, 2L * wanted.size());
      for (int i = 0; i < wanted.size(); i++) {
        list.setAtIndex(I, 2L * i, wanted.get(i).x());
        list.setAtIndex(I, 2L * i + 1, wanted.get(i).z());
      }
      if ((long) want.invokeExact(site, list, 2L * wanted.size()) != 1) throw new IllegalStateException("want");
      check();
      List<Future<?>> all = new ArrayList<>();
      for (Lane l : lanes) all.add(threads.submit(() -> l.run(ready)));
      Throwable failed = null;
      for (var f : all) {
        try {
          f.get();
        } catch (ExecutionException e) {
          // A thread that fails with the lock in its hand takes all others with it. They only say that the lock is lost.
          boolean echo = e.getCause() instanceof Broken || String.valueOf(e.getCause().getMessage()).contains("std.sync.mutex");
          if (failed == null || !echo) failed = e.getCause();
        }
      }
      if (failed != null) throw failed;
      MemorySegment out = arena.allocate(I, 2L * wanted.size()), reasons = arena.allocate(4096);
      long n = (long) lost.invokeExact(site, out, 2L * wanted.size(), reasons, 4096L);
      why = reasons.getString(0);
      List<ChunkPos> left = new ArrayList<>();
      for (long i = 0; i < n; i++) left.add(new ChunkPos(out.getAtIndex(I, 2 * i), out.getAtIndex(I, 2 * i + 1)));
      return left;
    }
  }

  /** The same, all in one region. Throws if the game must make any of the chunks. */
  Region region(List<ChunkPos> wanted) throws Throwable {
    List<Made> all = Collections.synchronizedList(new ArrayList<>());
    var left = make(wanted, all::add);
    if (!left.isEmpty()) throw new IllegalStateException("only the game can make " + left.size() + " chunks, such as " + left.getFirst() + ": " + why);
    return gather(all);
  }

  /** Puts finished chunks into the form that the handover takes. */
  static Region gather(List<Made> all) throws IOException {
    int minX = Integer.MAX_VALUE, minZ = minX, maxX = Integer.MIN_VALUE, maxZ = maxX;
    long words = 0;
    for (Made m : all) {
      words += m.words.byteSize() / 8;
      for (int i = 0; i < m.places.length; i += 4) {
        minX = Math.min(minX, (int) m.places[i]);
        minZ = Math.min(minZ, (int) m.places[i + 1]);
        maxX = Math.max(maxX, (int) m.places[i]);
        maxZ = Math.max(maxZ, (int) m.places[i + 1]);
      }
    }
    int sizeX = maxX - minX + 1, sizeZ = maxZ - minZ + 1;
    long at = Region.HEADER + (long) sizeX * sizeZ;
    MemorySegment out = Arena.ofAuto().allocate(8 * (at + words), 64);
    long[] head = {Region.MAGIC, minX, minZ, sizeX, sizeZ};
    MemorySegment.copy(head, 0, out, J, 0, head.length);
    for (Made m : all) {
      MemorySegment.copy(m.words, 0, out, 8 * at, m.words.byteSize());
      for (int i = 0; i < m.places.length; i += 4) out.setAtIndex(J, Region.HEADER + (m.places[i + 1] - minZ) * sizeX + m.places[i] - minX, 8 * (at + m.places[i + 2]));
      at += m.words.byteSize() / 8;
    }
    return new Region(out);
  }

  /** Another thread has failed, and says why itself. */
  private static final class Broken extends IllegalStateException {}

  /** One thread's part of the engine. */
  private final class Lane {
    final long handle;
    final Decorator game;
    private final MemorySegment place = Arena.ofAuto().allocate(I, 4);
    private volatile boolean closed;

    Lane(long handle, Decorator game) {
      this.handle = handle;
      this.game = game;
    }

    /** Works until nothing is left to do. */
    Void run(Consumer<Made> ready) throws Exception {
      try {
        int ok = 1;
        while (true) {
          int next = (int) (long) work.invokeExact(handle, ok);
          check();
          ok = 1;
          switch (next) {
            case OVER -> {
              return null;
            }
            case FINISHED -> ready.accept(take());
            case PIECES_WANTED, FEATURE_WANTED -> ok = help(next) ? 1 : 0;
            case STARTS_WANTED -> structures.answer(handle, maker);
            default -> throw new Broken();
          }
        }
      } catch (Throwable t) {
        // Nobody may wait for what this thread will never do. If the engine has trapped, only this thread can close the lane.
        try {
          long told = (long) broken.invokeExact(site);
          close();
        } catch (Throwable more) {
          t.addSuppressed(more);
        }
        if (t instanceof Exception e) throw e;
        throw new IllegalStateException(t);
      }
    }

    /** A lane that has trapped is lost with its memory, and its thread has said why. */
    void close() throws Throwable {
      if (closed) return;
      int r = (int) closeLane.invokeExact(handle);
      if (r != 1 && r != LOST) throw new IllegalStateException("a lane is still at work");
      closed = true;
    }

    private Made take() throws Throwable {
      long both = (long) made.invokeExact(handle);
      long[] places = new long[(int) (both & 0xffff) * 4];
      MemorySegment words = Arena.ofAuto().allocate(8 * (both >>> 16), 8);
      try (Arena arena = Arena.ofConfined()) {
        MemorySegment list = arena.allocate(J, places.length);
        long done = (long) take.invokeExact(handle, list, (long) places.length, words, both >>> 16);
        check();
        MemorySegment.copy(list, J, 0, places, 0, places.length);
      }
      return new Made(places, words);
    }

    /** Lets the game do one thing in the engine's world. Returns false if that went beyond what the engine can show it. */
    private boolean help(int what) throws Throwable {
      long told = (long) asked.invokeExact(handle, place, 4L);
      var at = new ChunkPos(place.getAtIndex(I, 0), place.getAtIndex(I, 1));
      int step = place.getAtIndex(I, 2);
      boolean ok;
      if (what == PIECES_WANTED) {
        pieces.incrementAndGet();
        synchronized (starts) {
          ok = game.build(at, step);
        }
      } else {
        features.incrementAndGet();
        double before = (double) spare.invokeExact(handle, Double.NaN);
        synchronized (starts) {
          ok = game.place(at, step, place.getAtIndex(I, 3), before);
        }
        double after = (double) spare.invokeExact(handle, game.spare());
      }
      check();
      for (var left : game.takeLeft(at)) {
        if (!ok) break;
        for (CompoundTag tag : left.blockEntities()) {
          // The engine makes those itself that nobody has looked into.
          if (!tag.getStringOr("id", "").equals("DUMMY")) put(tag.getIntOr("x", 0), tag.getIntOr("y", 0), tag.getIntOr("z", 0), 0, tag);
        }
        for (CompoundTag tag : left.entities()) {
          var pos = tag.getListOrEmpty("Pos");
          put(Mth.floor(pos.getDoubleOr(0, 0)), Mth.floor(pos.getDoubleOr(1, 0)), Mth.floor(pos.getDoubleOr(2, 0)), 1, tag);
        }
      }
      return ok;
    }

    private void put(int x, int y, int z, int lives, CompoundTag tag) throws Throwable {
      var bytes = new ByteArrayOutputStream();
      NbtIo.write(tag, new DataOutputStream(bytes));
      try (Arena arena = Arena.ofConfined()) {
        var in = arena.allocateFrom(B, bytes.toByteArray());
        if ((long) put.invokeExact(handle, x, y, z, lives, in, in.byteSize()) != 1) throw new IllegalStateException("put");
      }
    }
  }

  /** For proofs: the threads sleep by chance, up to so many microseconds, wherever chunks change hands. Nobody else needs an engine that can. */
  void jitter(int most) throws Throwable {
    var jitter = Linker.nativeLinker().downcallHandle(symbols.findOrThrow("vessel_region_jitter"), FunctionDescriptor.of(J, J, I));
    if ((long) jitter.invokeExact(site, most) != 1) throw new IllegalStateException("jitter");
  }

  /** What the threads have done since the last question: milliseconds by part, summed over all, and how many chunks. */
  record Work(double[] parts, long bare, long decorated) {}

  Work clock() throws Throwable {
    try (Arena arena = Arena.ofConfined()) {
      MemorySegment out = arena.allocate(J, PARTS.length + 2);
      if ((long) clock.invokeExact(site, out, PARTS.length + 2L) != 1) throw new IllegalStateException("clock");
      return new Work(Arrays.stream(out.toArray(J)).limit(PARTS.length).mapToDouble(t -> t / 1e6).toArray(), out.getAtIndex(J, PARTS.length), out.getAtIndex(J, PARTS.length + 1));
    }
  }

  long site() {
    return site;
  }

  /** The number of a thread's lane, for proofs. */
  long handle(int thread) {
    return lanes.get(thread).handle;
  }

  @Override
  public void close() {
    threads.shutdown();
    try {
      for (Lane l : lanes) l.close();
      if ((int) close.invokeExact(site) != 1) throw new IllegalStateException("the site is not closed");
      shelves.close(shelf);
    } catch (Throwable t) {
      throw new IllegalStateException(t);
    }
  }
}
