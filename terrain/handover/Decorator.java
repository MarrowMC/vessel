import java.lang.foreign.*;
import java.lang.invoke.MethodHandle;
import java.lang.reflect.Field;
import java.nio.file.Path;
import java.util.*;
import java.util.concurrent.CompletableFuture;
import java.util.function.*;
import net.minecraft.core.*;
import net.minecraft.core.registries.Registries;
import net.minecraft.nbt.*;
import net.minecraft.server.level.*;
import net.minecraft.util.*;
import net.minecraft.world.level.*;
import net.minecraft.world.level.biome.Biome;
import net.minecraft.world.level.block.*;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.blockscan.*;
import net.minecraft.world.level.chunk.*;
import net.minecraft.world.level.chunk.status.*;
import net.minecraft.world.level.levelgen.*;
import net.minecraft.world.level.levelgen.placement.*;
import net.minecraft.world.level.levelgen.structure.*;
import net.minecraft.world.level.levelgen.structure.pieces.*;
import net.minecraft.world.level.material.*;
import net.minecraft.world.ticks.*;

/**
 * Decorates chunks of a native world with structures and features. The engine does what is common itself. Where it
 * comes to something it does not know, the game's own code works in the same world, for exactly that chunk and at that
 * place of the order.
 *
 * <p>The game's code sees a real {@link WorldGenRegion}. Only its chunks are not real: their blocks, heights and biomes
 * are those of the engine. What stands in chunks besides blocks stays here, see {@link #left}.
 *
 * <p>For one thread and one world. Pieces of structures remember what they decided in earlier chunks, so it must live as
 * long as the half decorated ground it has worked on.
 */
final class Decorator {
  private static final ValueLayout.OfInt I = ValueLayout.JAVA_INT;
  private static final ValueLayout.OfLong J = ValueLayout.JAVA_LONG;
  private static final AddressLayout P = ValueLayout.ADDRESS;
  /** Chunks along a side of what a piece may touch. */
  private static final int EDGE = 3;
  private static final int MOST = 64;
  private static final int LOOK = 0, BLOCK_TICK = 1, FLUID_TICK = 2;

  private final MethodHandle build, chunk, saved, step, begin, undo, blocks, set, note, top, biome, draws;
  private final MemorySegment left = Arena.ofAuto().allocate(12L * MOST, 4);
  /** The normal number that the last feature of the chunk has left for the next one, or not a number. */
  private final MemorySegment spare = Arena.ofAuto().allocate(ValueLayout.JAVA_DOUBLE);
  private final long mason, world;
  private final ServerLevel level;
  private final BlockState[] states;
  private final short[] number;
  private final List<Holder<Biome>> biomes;
  private final int minY, ny;
  /** By their numbers in the document, and the place of each among those of its step. */
  private final List<Structure> structures;
  private final Map<Structure, Integer> index = new IdentityHashMap<>();
  /** By step, in the order of the game. */
  private final List<List<PlacedFeature>> features;
  private final Map<Long, Map<Structure, Known>> starts;
  private final Map<Long, Ground> grounds = new HashMap<>();
  /** The blocks of the chunks that a piece may touch, copied when it first asks. */
  private final short[][] copies;
  private final Ground[] near = new Ground[EDGE * EDGE];
  /** One empty section for all heights of all chunks: nobody may look into them. */
  private final LevelChunkSection[] empty;
  private View view;
  /** Whether everything in the current chunk was like in the game. */
  private boolean sure;
  /** How often the game's own code had to help, once for each structure or feature of a chunk. */
  long guests;

  /**
   * {@code mason} and {@code world} are handles of the engine, of {@code vessel_terrain_mason} and
   * {@code vessel_terrain_features_open}. {@code number} has the engine's number for each of the game's state ids,
   * {@code biomes} the biomes by the engine's numbers, and {@code features} the features as the engine knows them.
   */
  Decorator(Path library, long mason, long world, ServerLevel level, short[] number, List<Holder<Biome>> biomes, List<List<PlacedFeature>> features) {
    this(library, mason, world, level, number, biomes, features, new HashMap<>());
  }

  /** {@code starts}: the pieces that all threads of a region share. Only one of them may let the game build at a time. */
  Decorator(Path library, long mason, long world, ServerLevel level, short[] number, List<Holder<Biome>> biomes, List<List<PlacedFeature>> features,
      Map<Long, Map<Structure, Known>> starts) {
    this.starts = starts;
    this.mason = mason;
    this.world = world;
    this.level = level;
    this.number = number;
    this.biomes = biomes;
    this.features = features;
    minY = level.getMinY();
    ny = level.getHeight();
    copies = new short[EDGE * EDGE][256 * ny];
    empty = new LevelChunkSection[level.getSectionsCount()];
    Arrays.fill(empty, new LevelChunkSection(level.palettedContainerFactory()));
    states = new BlockState[number.length];
    for (int id = 0; id < number.length; id++) states[number[id] & 0xffff] = Block.stateById(id);
    structures = level.registryAccess().lookupOrThrow(Registries.STRUCTURE).stream().toList();
    int[] inStep = new int[GenerationStep.Decoration.values().length];
    for (var s : structures) index.put(s, inStep[s.step().ordinal()]++);
    Linker linker = Linker.nativeLinker();
    SymbolLookup symbols = SymbolLookup.libraryLookup(library, Arena.global());
    build = linker.downcallHandle(symbols.findOrThrow("vessel_terrain_build"), FunctionDescriptor.of(J, J, J, I, I, I, I, P, J));
    chunk = linker.downcallHandle(symbols.findOrThrow("vessel_terrain_chunk"), FunctionDescriptor.of(J, J, I, I));
    saved = linker.downcallHandle(symbols.findOrThrow("vessel_terrain_saved"), FunctionDescriptor.of(J, J, P, J));
    step = linker.downcallHandle(symbols.findOrThrow("vessel_terrain_features_step"), FunctionDescriptor.of(I, J, I, I, I, I, P, J));
    begin = linker.downcallHandle(symbols.findOrThrow("vessel_terrain_guest_begin"), FunctionDescriptor.of(I, J, I, I));
    undo = linker.downcallHandle(symbols.findOrThrow("vessel_terrain_guest_undo"), FunctionDescriptor.of(I, J));
    var quick = Linker.Option.critical(true);
    blocks = linker.downcallHandle(symbols.findOrThrow("vessel_terrain_guest_blocks"), FunctionDescriptor.of(I, J, I, I, P, J), quick);
    set = linker.downcallHandle(symbols.findOrThrow("vessel_terrain_guest_set"), FunctionDescriptor.of(I, J, I, I, I, I), quick);
    note = linker.downcallHandle(symbols.findOrThrow("vessel_terrain_guest_note"), FunctionDescriptor.of(I, J, I, I, I, I, I), quick);
    top = linker.downcallHandle(symbols.findOrThrow("vessel_terrain_guest_top"), FunctionDescriptor.of(I, J, I, I, I), quick);
    biome = linker.downcallHandle(symbols.findOrThrow("vessel_terrain_guest_biome"), FunctionDescriptor.of(I, J, I, I, I), quick);
    draws = linker.downcallHandle(symbols.findOrThrow("vessel_terrain_guest_draws"), FunctionDescriptor.of(I, J), quick);
  }

  /**
   * Does all that the game's step of decoration does in a chunk of the engine's last area. Returns false if something is
   * not known to be like in the game; then the blocks are as they were, and the game must decorate the chunk.
   */
  boolean decorate(ChunkPos at) {
    start(at);
    for (int s = 0; s < GenerationStep.Decoration.values().length; s++) {
      if (build(at, s) && place(at, s)) continue;
      call(undo);
      return false;
    }
    return true;
  }

  /** Goes to a chunk before its first step. {@link #decorate} does it, too. */
  void start(ChunkPos at) {
    try {
      int done = (int) begin.invokeExact(world, at.x(), at.z());
    } catch (Throwable e) {
      throw new IllegalStateException(e);
    }
    spare.set(ValueLayout.JAVA_DOUBLE, 0, Double.NaN);
    view = null;
  }

  /** Builds the structures of one step. Returns false as {@link #decorate} does, but undoes nothing. */
  boolean build(ChunkPos at, int step) {
    try {
      int after = -1;
      while (true) {
        long n = (long) build.invokeExact(mason, world, at.x(), at.z(), step, after, left, 3L * MOST);
        if (n == 0) return true;
        if (n < 0 || n > MOST) return false;
        after = left.get(I, 0);
        if (!guest(structures.get(after), (int) n, at, step)) return false;
      }
    } catch (UnsupportedOperationException e) {
      // Code, perhaps of a mod, has looked at something that only the game's own chunks have.
      return false;
    } catch (Throwable e) {
      throw new IllegalStateException(e);
    }
  }

  /** Places the features of one step. Returns false as {@link #decorate} does, but undoes nothing. */
  boolean place(ChunkPos at, int step) {
    try {
      int after = -1;
      while (true) {
        int n = (int) this.step.invokeExact(world, at.x(), at.z(), step, after, spare, 1L);
        if (n == 0) return true;
        if (n < 0) return false;
        after = n - 1;
        if (!guest(features.get(step).get(after), after, at, step)) return false;
      }
    } catch (UnsupportedOperationException e) {
      return false;
    } catch (Throwable e) {
      throw new IllegalStateException(e);
    }
  }

  /** Places one feature, for an engine that does all others itself. {@code old} is the normal number that the one before has left; the next one is in {@link #spare}. */
  boolean place(ChunkPos at, int step, int number, double old) {
    spare.set(ValueLayout.JAVA_DOUBLE, 0, old);
    try {
      return guest(features.get(step).get(number), number, at, step);
    } catch (UnsupportedOperationException e) {
      return false;
    } catch (Throwable e) {
      throw new IllegalStateException(e);
    }
  }

  double spare() {
    return spare.get(ValueLayout.JAVA_DOUBLE, 0);
  }

  /** Block entities and what lives there, as the game saves them. */
  record Left(List<CompoundTag> blockEntities, List<CompoundTag> entities) {}

  /** What the game's pieces have left in a chunk so far. A block entity only counts if its block still has one. */
  Left left(ChunkPos at) {
    var g = grounds.get(at.pack());
    return g == null ? new Left(List.of(), List.of()) : g.left();
  }

  /** Hands out what the game's code has left in the 3 x 3 chunks around one, and forgets it. */
  List<Left> takeLeft(ChunkPos at) {
    var all = ChunkPos.rangeClosed(at, 1).map(this::left).toList();
    grounds.clear();
    view = null;
    return all;
  }

  /** Forgets all but a rectangle of chunks, both ends inside. Structures that reach into it start at most 8 chunks away. */
  void keep(int x0, int z0, int x1, int z1) {
    starts.keySet().removeIf(k -> outside(k, x0 - 8, z0 - 8, x1 + 8, z1 + 8));
    grounds.keySet().removeIf(k -> outside(k, x0, z0, x1, z1));
    view = null;
  }

  private static boolean outside(long k, int x0, int z0, int x1, int z1) {
    return ChunkPos.getX(k) < x0 || ChunkPos.getX(k) > x1 || ChunkPos.getZ(k) < z0 || ChunkPos.getZ(k) > z1;
  }

  // ---- the game's part ----

  private boolean guest(PlacedFeature f, int number, ChunkPos at, int step) throws Throwable {
    var random = enter(at, number, step);
    AtHand.with(this::atHand, () -> new FeaturePlacer(view, level.getChunkSource().getGenerator()).placeWithBiomeCheck(f, random, new BlockPos(at.getMinBlockX(), minY, at.getMinBlockZ())));
    leave(random);
    return sure;
  }

  private boolean guest(Structure s, int many, ChunkPos at, int step) throws Throwable {
    var random = enter(at, index.get(s), step);
    var generator = level.getChunkSource().getGenerator();
    var manager = level.structureManager().forWorldGenRegion(view);
    int[] where = left.asSlice(0, 12L * many).toArray(I);
    for (int i = 0; i < many; i++) {
      var start = start(s, where[3 * i + 1], where[3 * i + 2], at);
      for (var g : near) g.addReferenceForStructure(s, start.getChunkPos().pack());
      // Some pieces widen the box they are given.
      var box = new BoundingBox(at.getMinBlockX(), minY + 1, at.getMinBlockZ(), at.getMaxBlockX(), minY + ny - 1, at.getMaxBlockZ());
      AtHand.with(this::atHand, () -> {
        start.placeInChunk(view, manager, generator, random, box, at);
        return null;
      });
    }
    leave(random);
    return sure;
  }

  /** What the running world would answer about a chunk: the ones that are decorated, or one that only knows what starts in it. */
  private ChunkAccess atHand(int x, int z) {
    for (var g : near) if (g.getPos().x() == x && g.getPos().z() == z) return g;
    var here = starts.get(ChunkPos.pack(x, z));
    if (here == null) throw new UnsupportedOperationException("chunk " + x + " " + z);
    var stub = new Ground(new ChunkPos(x, z));
    here.forEach((s, known) -> stub.setStartForStructure(s, known.start));
    return stub;
  }

  /** Prepares the world for the game's code. Returns the random numbers that it draws from. */
  private WorldgenRandom enter(ChunkPos at, int number, int step) throws ReflectiveOperationException {
    if (view == null || !view.getCenter().equals(at)) view = look(at);
    for (var g : near) g.blocks = null;
    sure = true;
    guests++;
    var random = new WorldgenRandom(new XoroshiroRandomSource(0));
    long seed = random.setDecorationSeed(level.getSeed(), at.getMinBlockX(), at.getMinBlockZ());
    random.setFeatureSeed(seed, number, step);
    double old = spare.get(ValueLayout.JAVA_DOUBLE, 0);
    if (old == old) {
      HAS_SPARE.setBoolean(NORMAL.get(random), true);
      SPARE.setDouble(NORMAL.get(random), old);
    }
    return random;
  }

  private void leave(WorldgenRandom random) throws ReflectiveOperationException {
    var normal = NORMAL.get(random);
    spare.set(ValueLayout.JAVA_DOUBLE, 0, HAS_SPARE.getBoolean(normal) ? SPARE.getDouble(normal) : Double.NaN);
  }

  /** The game keeps one stream for a whole chunk, and a new seed does not clear the normal number left in it. */
  private static final Field NORMAL = field(LegacyRandomSource.class, "gaussianSource"), HAS_SPARE = field(MarsagliaPolarGaussian.class, "haveNextNextGaussian"), SPARE = field(MarsagliaPolarGaussian.class, "nextNextGaussian");

  static Field field(Class<?> c, String name) {
    try {
      var f = c.getDeclaredField(name);
      f.setAccessible(true);
      return f;
    } catch (ReflectiveOperationException e) {
      throw new ExceptionInInitializerError(e);
    }
  }

  private void call(MethodHandle done) {
    try {
      int r = (int) done.invokeExact(world);
    } catch (Throwable e) {
      throw new IllegalStateException(e);
    }
  }

  /** The pieces of a start with what they have decided so far, and for each of them the chunks it was built in. */
  record Known(StructureStart start, List<Set<Long>> built) {}

  /**
   * A start whose pieces are about to build in chunk {@code at}. A piece that has done so before must forget what it decided:
   * the chunk was forgotten and is made again, and so are all others that the piece reaches. They are close enough for their
   * order to be fixed, so the first one that is made again is the one where the piece began. Only the piece can tell that, not
   * the start: a chunk that is new to one piece may be old to the piece beside it.
   */
  private StructureStart start(Structure s, int x, int z, ChunkPos at) throws Throwable {
    var here = starts.computeIfAbsent(ChunkPos.pack(x, z), k -> new IdentityHashMap<>());
    var known = here.get(s);
    if (known == null) {
      var fresh = load(s, x, z);
      known = new Known(fresh, fresh.getPieces().stream().<Set<Long>>map(p -> new HashSet<>()).toList());
    }
    List<StructurePiece> pieces = new ArrayList<>(known.start.getPieces());
    StructureStart fresh = null;
    for (int i = 0; i < pieces.size(); i++) {
      if (!pieces.get(i).getBoundingBox().intersects(at.getMinBlockX(), at.getMinBlockZ(), at.getMaxBlockX(), at.getMaxBlockZ())) continue;
      var built = known.built.get(i);
      if (built.add(at.pack())) continue;
      if (fresh == null) fresh = load(s, x, z);
      pieces.set(i, fresh.getPieces().get(i));
      built.clear();
      built.add(at.pack());
    }
    if (fresh != null) known = new Known(new StructureStart(s, fresh.getChunkPos(), fresh.getReferences(), new PiecesContainer(pieces)), known.built);
    here.put(s, known);
    return known.start;
  }

  /** A start as the engine tells the game to save it. */
  private StructureStart load(Structure s, int x, int z) throws Throwable {
    long size = (long) chunk.invokeExact(mason, x, z);
    CompoundTag tag;
    try (Arena arena = Arena.ofConfined()) {
      var out = arena.allocate(size);
      if ((long) saved.invokeExact(mason, out, size) != 1) throw new IllegalStateException("the engine lost a start");
      tag = NbtIo.read(new java.io.DataInputStream(new java.io.ByteArrayInputStream(out.toArray(ValueLayout.JAVA_BYTE))), NbtAccounter.unlimitedHeap());
    }
    var id = level.registryAccess().lookupOrThrow(Registries.STRUCTURE).getKey(s);
    var made = StructureStart.load(StructurePieceSerializationContext.fromLevel(level), tag.getCompoundOrEmpty("starts").getCompoundOrEmpty(id.toString()), level.getSeed(), s);
    if (made == null) throw new IllegalStateException("the game can not read a start of " + id);
    return made;
  }

  /** The world around a chunk as the game's step of decoration sees it. */
  private View look(ChunkPos at) {
    for (int i = 0; i < near.length; i++) near[i] = grounds.computeIfAbsent(ChunkPos.pack(at.x() - 1 + i / EDGE, at.z() - 1 + i % EDGE), k -> new Ground(ChunkPos.unpack(k)));
    var step = ChunkPyramid.GENERATION_PYRAMID.getStepTo(ChunkStatus.FEATURES);
    return new View(StaticCache2D.create(at.x(), at.z(), 1, (x, z) -> new Slot(near[(x - at.x() + 1) * EDGE + z - at.z() + 1])), step, near[EDGE + 1]);
  }

  private final class View extends WorldGenRegion {
    private final RandomSource loose = new Loose(super.getRandom());

    View(StaticCache2D<GenerationChunkHolder> chunks, ChunkStep step, ChunkAccess center) {
      super(level, chunks, step, center);
    }

    @Override
    public Holder<Biome> getBiome(BlockPos p) {
      try {
        return biomes.get((int) biome.invokeExact(world, p.getX(), p.getY(), p.getZ()));
      } catch (Throwable e) {
        throw new IllegalStateException(e);
      }
    }

    @Override
    public RandomSource getRandom() {
      return loose;
    }

    @Override
    public BlockMatcher findBlocksIn(BlockPos from, BlockPos to) {
      return new Search(this, BlockPos.betweenClosed(from, to));
    }

    @Override
    public boolean anyHeightMatches(Heightmap.Types map, int x0, int z0, int x1, int z1, int low, int high) {
      for (int x = x0; x <= x1; x++) {
        for (int z = z0; z <= z1; z++) {
          int y = getHeight(map, x, z);
          if (y >= low && y <= high) return true;
        }
      }
      return false;
    }
  }

  /** A chunk whose blocks, heights and biomes are those of the engine. */
  private final class Ground extends ProtoChunk {
    /** A copy of the engine's blocks: y runs fastest, then z, then x. Null until somebody asks for one. */
    short[] blocks;

    Ground(ChunkPos at) {
      super(at, UpgradeData.EMPTY, empty, new ProtoChunkTicks<>(), new ProtoChunkTicks<>(), level, level.palettedContainerFactory(), null);
      setPersistedStatus(ChunkStatus.TERRAIN);
    }

    private int stored(int x, int y, int z) {
      if (blocks == null) copy();
      return blocks[((x & 15) * 16 + (z & 15)) * ny + y - minY] & 0xffff;
    }

    private void copy() {
      int i = 0;
      while (near[i] != this) i++;
      blocks = copies[i];
      try {
        int done = (int) Decorator.this.blocks.invokeExact(world, chunkPos.x(), chunkPos.z(), MemorySegment.ofArray(blocks), (long) blocks.length);
      } catch (Throwable e) {
        throw new IllegalStateException(e);
      }
    }

    /** The game reads all kinds of air as plain air where 16 x 16 x 16 blocks have nothing else. */
    private boolean onlyAir(int y) {
      for (int c = 0; c < 256; c++) for (int k = y - minY & ~15, end = k + 16; k < end; k++) if (!states[blocks[c * ny + k] & 0xffff].isAir()) return false;
      return true;
    }

    @Override
    public BlockState getBlockState(BlockPos p) {
      int y = p.getY();
      if (y < minY || y >= minY + ny) return Blocks.VOID_AIR.defaultBlockState();
      var s = states[stored(p.getX(), y, p.getZ())];
      return s.isAir() && !s.is(Blocks.AIR) && onlyAir(y) ? Blocks.AIR.defaultBlockState() : s;
    }

    @Override
    public FluidState getFluidState(BlockPos p) {
      return getBlockState(p).getFluidState();
    }

    @Override
    public BlockState setBlockState(BlockPos p, BlockState s, int flags) {
      int x = p.getX(), y = p.getY(), z = p.getZ();
      if (y < minY || y >= minY + ny) return Blocks.VOID_AIR.defaultBlockState();
      var old = states[stored(x, y, z)];
      try {
        int now = (int) set.invokeExact(world, x, y, z, number[Block.getId(s)] & 0xffff);
        blocks[((x & 15) * 16 + (z & 15)) * ny + y - minY] = (short) now;
      } catch (Throwable e) {
        throw new IllegalStateException(e);
      }
      return old;
    }

    /** The highest block that counts, as the game's chunks tell it. */
    @Override
    public int getHeight(Heightmap.Types map, int x, int z) {
      int which = switch (map) {
        case WORLD_SURFACE -> 0;
        case OCEAN_FLOOR -> 1;
        case MOTION_BLOCKING -> 2;
        case MOTION_BLOCKING_NO_LEAVES -> 3;
        case WORLD_SURFACE_WG -> 4;
        case OCEAN_FLOOR_WG -> 5;
      };
      try {
        return (int) top.invokeExact(world, which, chunkPos.getMinBlockX() + (x & 15), chunkPos.getMinBlockZ() + (z & 15)) - 1;
      } catch (Throwable e) {
        throw new IllegalStateException(e);
      }
    }

    @Override
    public Heightmap getHeightmap(Heightmap.Types map) {
      throw new UnsupportedOperationException("a whole height map");
    }

    @Override
    public Holder<Biome> getBiome(int x, int y, int z) {
      throw new UnsupportedOperationException("the biome of a cell");
    }

    @Override
    public LevelChunkSection getSection(int i) {
      throw new UnsupportedOperationException("a section");
    }

    @Override
    public LevelChunkSection[] getSections() {
      throw new UnsupportedOperationException("the sections");
    }

    @Override
    public void markPosForPostProcessing(BlockPos p) {
      later(p, 0, LOOK);
    }

    private void later(BlockPos p, int state, int kind) {
      try {
        int done = (int) note.invokeExact(world, p.getX(), p.getY(), p.getZ(), state, kind);
      } catch (Throwable e) {
        throw new IllegalStateException(e);
      }
    }

    @Override
    public TickContainerAccess<Block> getBlockTicks() {
      return new Ticks<>(super.getBlockTicks(), t -> later(t.pos(), number(t.type().defaultBlockState()), BLOCK_TICK));
    }

    @Override
    public TickContainerAccess<Fluid> getFluidTicks() {
      return new Ticks<>(super.getFluidTicks(), t -> later(t.pos(), number(t.type().defaultFluidState().createLegacyBlock()), FLUID_TICK));
    }

    private int number(BlockState s) {
      return number[Block.getId(s)] & 0xffff;
    }

    Left left() {
      return new Left(getBlockEntitiesPos().stream().map(p -> getBlockEntityNbtForSaving(p, level.registryAccess())).toList(), List.copyOf(getEntities()));
    }
  }

  /** Looks for blocks one by one; the game would look into the sections of its chunks. */
  private static final class Search extends BlockMatcher {
    private final Iterable<BlockPos> where;

    Search(LevelReader level, Iterable<BlockPos> where) {
      super(level);
      this.where = where;
    }

    private long count(Predicate<BlockState> wanted, long most) {
      long n = 0;
      for (var p : where) if (wanted.test(level.getBlockState(p)) && ++n >= most) break;
      return n;
    }

    @Override
    public boolean atLeastMatched(int n) {
      return count(statePredicate, n) >= n;
    }

    @Override
    protected boolean anyMatched(Predicate<BlockState> wanted) {
      return count(wanted, 1) == 1;
    }

    @Override
    public void forEach(BiConsumer<BlockPos, BlockState> consumer) {
      throw new UnsupportedOperationException("a search in the game's order");
    }

    @Override
    public boolean forEachUntil(BlockStateConsumer consumer) {
      throw new UnsupportedOperationException("a search in the game's order");
    }
  }

  /** Passes ticks on to the engine, once each. */
  private record Ticks<T>(TickContainerAccess<T> all, java.util.function.Consumer<ScheduledTick<T>> to) implements TickContainerAccess<T> {
    @Override
    public void schedule(ScheduledTick<T> t) {
      if (all.hasScheduledTick(t.pos(), t.type())) return;
      all.schedule(t);
      to.accept(t);
    }

    @Override
    public boolean hasScheduledTick(BlockPos p, T type) {
      return all.hasScheduledTick(p, type);
    }

    @Override
    public int count() {
      return all.count();
    }
  }

  private static final class Slot extends GenerationChunkHolder {
    private final ChunkAccess chunk;

    Slot(ChunkAccess chunk) {
      super(chunk.getPos());
      this.chunk = chunk;
    }

    @Override
    public ChunkAccess getChunkIfPresentUnchecked(ChunkStatus status) {
      return chunk;
    }

    @Override
    protected void addSaveDependency(CompletableFuture<?> sync) {}

    @Override
    public int getTicketLevel() {
      return 0;
    }

    @Override
    public int getQueueLevel() {
      return 0;
    }
  }

  /** The random numbers of a chunk that the engine draws from as well. Each side has a copy. */
  private final class Loose implements RandomSource {
    private final RandomSource of;

    Loose(RandomSource of) {
      this.of = of;
    }

    private RandomSource drawn() {
      try {
        if ((int) draws.invokeExact(world) != 1) sure = false;
      } catch (Throwable e) {
        throw new IllegalStateException(e);
      }
      return of;
    }

    @Override
    public RandomSource fork() {
      return drawn().fork();
    }

    @Override
    public PositionalRandomFactory forkPositional() {
      return drawn().forkPositional();
    }

    @Override
    public void setSeed(long seed) {
      drawn().setSeed(seed);
    }

    @Override
    public int nextInt() {
      return drawn().nextInt();
    }

    @Override
    public int nextInt(int bound) {
      return drawn().nextInt(bound);
    }

    @Override
    public long nextLong() {
      return drawn().nextLong();
    }

    @Override
    public boolean nextBoolean() {
      return drawn().nextBoolean();
    }

    @Override
    public float nextFloat() {
      return drawn().nextFloat();
    }

    @Override
    public double nextDouble() {
      return drawn().nextDouble();
    }

    @Override
    public double nextGaussian() {
      return drawn().nextGaussian();
    }
  }
}
