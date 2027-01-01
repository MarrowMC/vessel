import java.io.ByteArrayInputStream;
import java.io.DataInputStream;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.util.*;
import java.util.concurrent.*;

import it.unimi.dsi.fastutil.longs.LongOpenHashSet;
import it.unimi.dsi.fastutil.shorts.ShortArrayList;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Holder;
import net.minecraft.core.IdMap;
import net.minecraft.core.SectionPos;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.core.registries.Registries;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.nbt.ListTag;
import net.minecraft.nbt.NbtIo;
import net.minecraft.server.level.*;
import net.minecraft.util.BitStorage;
import net.minecraft.util.SimpleBitStorage;
import net.minecraft.util.StaticCache2D;
import net.minecraft.util.Util;
import net.minecraft.util.ZeroBitStorage;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.LightLayer;
import net.minecraft.world.level.biome.Biome;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.chunk.*;
import net.minecraft.world.level.chunk.status.*;
import net.minecraft.world.level.chunk.storage.EntityStorage;
import net.minecraft.world.level.chunk.storage.SectionStorage;
import net.minecraft.world.level.chunk.storage.SerializableChunkData;
import net.minecraft.world.level.levelgen.structure.BoundingBox;
import net.minecraft.world.level.levelgen.structure.Structure;
import net.minecraft.world.level.levelgen.structure.StructureStart;
import net.minecraft.world.level.levelgen.structure.pieces.StructurePieceSerializationContext;
import net.minecraft.world.level.material.Fluid;
import net.minecraft.world.ticks.ProtoChunkTicks;
import net.minecraft.world.ticks.SavedTick;
import net.minecraft.world.ticks.TickPriority;

/**
 * DEMONSTRATION ONLY. Puts finished chunks from a {@link Region} into the running game, in one of two ways:
 *
 * <ul>
 *   <li>{@link Way#DISK}: only the read from disk is replaced. The game walks the chunk through its stages as if
 *       it had been saved before.
 *   <li>{@link Way#DIRECT}: a region arrives as a whole. Chunks are built on workers and their light goes in at
 *       once. When the game first asks for one, it is made live on the spot, without stages or tasks.
 * </ul>
 */
public final class Handover {
  enum Way { OFF, DISK, DIRECT }

  private static final BitStorage NO_BLOCK_BITS = new ZeroBitStorage(4096), NO_BIOME_BITS = new ZeroBitStorage(4096);

  /** Chunks along a side of what arrives in one piece. */
  private static final int TILE = Integer.getInteger("handover.tile", 8);
  /** For measurements that let the same region arrive again and again: what the game has saved does not count. */
  private static final boolean OVER_DISK = "yes".equals(System.getProperty("handover.overdisk"));

  static volatile Way way = Way.OFF;
  private static volatile Region region;
  private static ServerLevel home;
  /** Chunks of a region that has arrived and that the game has not asked for yet. */
  private static final Map<Long, Built> ready = new ConcurrentHashMap<>();
  /** Chunks of a region that was asked for and has not arrived yet, with the arrival of their tile. */
  private static final Map<Long, CompletableFuture<Void>> coming = new ConcurrentHashMap<>();

  /** Chunks at the rim of a region that the game has not lit yet. */
  private static final Set<Long> borders = ConcurrentHashMap.newKeySet();

  /**
   * A chunk that is complete but not known to the game: what the game has in its hands before the last stage. So if it
   * never goes live, the game saves it with its animals and does not make it again.
   *
   * @param light sky, then block, from the lowest section up
   * @param poi a bit for each section with points of interest
   */
  record Built(ProtoChunk chunk, DataLayer[][] light, int poi) {}

  static void use(ServerLevel level, Region source, Way how) {
    home = level;
    region = source;
    way = how;
  }

  /** Forgets what has arrived but was never asked for. Its light is in the engine already and has to go, too. */
  static void leave() {
    if (home == null) return;
    way = Way.OFF;
    borders.clear();
    for (long key : coming.keySet()) if (coming.remove(key) instanceof CompletableFuture<Void> arrival) arrival.complete(null);
    for (long key : ready.keySet()) if (ready.remove(key) != null) home.getChunkSource().getLightEngine().updateChunkStatus(ChunkPos.unpack(key));
    Views.leave(home.getChunkSource());
  }

  static boolean isHome(DistanceManager manager) {
    return home != null && home.getChunkSource().distanceManager == manager;
  }

  /** Whether a chunk needs no work of the game: it is on its way, has arrived, or is a neighbour of a live one already. */
  static boolean comes(long chunk) {
    if (way != Way.DIRECT) return false;
    if (coming.containsKey(chunk) || ready.containsKey(chunk)) return true;
    GenerationChunkHolder holder = home.getChunkSource().chunkMap.getUpdatingChunkIfPresent(chunk);
    return holder != null && holder.getChunkIfPresentUnchecked(ChunkStatus.INITIALIZE_LIGHT) != null;
  }

  /**
   * Whether a chunk can tick without waiting. That takes two rings of live chunks, and those a ring of neighbours with
   * light. While one of them is still coming, the game would begin to make it.
   */
  static boolean isHere(long chunk) {
    if (coming.isEmpty()) return true;
    int x = ChunkPos.getX(chunk), z = ChunkPos.getZ(chunk);
    for (int i = 0; i < 49; i++) if (coming.containsKey(ChunkPos.pack(x + i % 7 - 3, z + i / 7 - 3))) return false;
    return true;
  }

  // ---- the two ways in ----

  /** Start of {@code ChunkMap.scheduleChunkLoad}, on any thread. Null leaves it to the disk. */
  public static CompletableFuture<ChunkAccess> load(ChunkMap map, ChunkPos pos) {
    if (way == Way.OFF || map.level != home) return null;
    // Somebody wants this very chunk before its region is here. If the game made it now, it would be there twice.
    var arrival = coming.get(pos.pack());
    if (arrival != null) return arrival.thenComposeAsync(here -> map.scheduleChunkLoad(pos), map.mainThreadExecutor);
    Built early = ready.remove(pos.pack());
    if (early != null) return CompletableFuture.supplyAsync(() -> settle(map, early), map.mainThreadExecutor);
    Region source = region;
    if (way != Way.DISK || !source.contains(pos.x(), pos.z())) return null;
    return CompletableFuture.supplyAsync(() -> {
      Built b = build(home, source, p -> source.contains(ChunkPos.getX(p), ChunkPos.getZ(p)), pos.x(), pos.z());
      queueLight(home.getChunkSource().getLightEngine(), b);
      return b;
    }, Util.backgroundExecutor()).thenApplyAsync(b -> settle(map, b), map.mainThreadExecutor);
  }

  private static ChunkAccess settle(ChunkMap map, Built b) {
    register(map, b);
    return b.chunk;
  }

  /** The game's own way to bring light of a loaded chunk: one task for each section. */
  private static void queueLight(ThreadedLevelLightEngine engine, Built b) {
    ChunkPos pos = b.chunk.getPos();
    engine.retainData(pos, true);
    for (int i = 0; i < b.light[0].length; i++) {
      SectionPos at = SectionPos.of(pos, engine.getMinLightSection() + i);
      if (b.light[0][i] != null) engine.queueSectionData(LightLayer.SKY, at, b.light[0][i]);
      if (b.light[1][i] != null) engine.queueSectionData(LightLayer.BLOCK, at, b.light[1][i]);
    }
  }

  static CompletableFuture<Void> arrive(ServerLevel level, Region source) {
    ChunkPos middle = new ChunkPos(source.minX + source.sizeX / 2, source.minZ + source.sizeZ / 2);
    return arrive(level, source, level.players().stream().map(p -> p.chunkPosition()).min(Comparator.comparingInt(middle::distanceSquared)).orElse(middle));
  }

  /**
   * Builds the chunks of a region on workers and brings their light in, tile by tile, those nearest to {@code first}
   * before the others. They can go live as soon as their tile and those beside it are here. Main thread, and before
   * anybody asks for one of the chunks.
   */
  static CompletableFuture<Void> arrive(ServerLevel level, Region source, ChunkPos first) {
    List<List<ChunkPos>> tiles = new ArrayList<>();
    for (int z = source.minZ; z < source.minZ + source.sizeZ; z += TILE) {
      for (int x = source.minX; x < source.minX + source.sizeX; x += TILE) {
        List<ChunkPos> tile = ChunkPos.rangeClosed(new ChunkPos(x, z), new ChunkPos(x + TILE - 1, z + TILE - 1)).filter(p -> source.contains(p.x(), p.z())).toList();
        if (!tile.isEmpty()) tiles.add(tile);
      }
    }
    tiles.sort(Comparator.comparingInt(tile -> first.distanceSquared(tile.get(tile.size() / 2))));
    Coming all = expect(level, tiles.stream().flatMap(List::stream).toList());
    for (List<ChunkPos> tile : tiles) all.bring(source, tile);
    return all.end(List.of()).thenRun(() -> Saving.region(source));
  }

  /**
   * Announces chunks that an engine is still making, before anybody asks for them. From now on the game waits for them. They then
   * come in pieces, in any order.
   */
  static Coming expect(ServerLevel level, List<ChunkPos> chunks) {
    return new Coming(level, chunks);
  }

  /** Chunks on their way. Everything after {@link #expect} may happen on any thread. */
  static final class Coming {
    private final ServerLevel level;
    private final Set<Long> all;
    private final CompletableFuture<Set<Long>> saved;
    private final Queue<CompletableFuture<Void>> done = new ConcurrentLinkedQueue<>();

    private Coming(ServerLevel level, List<ChunkPos> chunks) {
      this.level = level;
      all = chunks.stream().map(ChunkPos::pack).collect(java.util.stream.Collectors.toUnmodifiableSet());
      saved = OVER_DISK ? CompletableFuture.completedFuture(Set.of()) : Saving.onDisk(level, chunks);
      for (long p : all) coming.put(p, new CompletableFuture<>());
    }

    /** Some finished chunks, for the game and for the disk. */
    void arrive(Region piece) {
      List<ChunkPos> which = ChunkPos.rangeClosed(new ChunkPos(piece.minX, piece.minZ), new ChunkPos(piece.minX + piece.sizeX - 1, piece.minZ + piece.sizeZ - 1)).filter(p -> piece.contains(p.x(), p.z())).toList();
      bring(piece, which).thenRun(() -> Saving.region(piece));
    }

    private CompletableFuture<Void> bring(Region source, List<ChunkPos> which) {
      ThreadedLevelLightEngine engine = level.getChunkSource().getLightEngine();
      var here = saved.thenApplyAsync(old -> which.stream().filter(p -> !old.contains(p.pack())).map(p -> build(level, source, k -> all.contains(k) && !old.contains(k), p.x(), p.z())).toList(), Util.backgroundExecutor())
          .thenAcceptAsync(built -> install(level, built), engine.consecutiveExecutor::schedule)
          .whenComplete((nothing, error) -> which.forEach(p -> leave(p.pack())));
      done.add(here);
      return here;
    }

    /** Not earlier than the chunk is here: whoever finds it neither here nor on its way lets the game make it. */
    private void leave(long p) {
      CompletableFuture<Void> arrival = coming.remove(p);
      if (arrival == null) return;
      arrival.complete(null);
      level.getChunkSource().mainThreadProcessor.execute(() -> {}); // it may sleep until its next tick
    }

    /** Nothing more will come. The game makes the chunks that are {@code left}. */
    CompletableFuture<Void> end(List<ChunkPos> left) {
      left.forEach(p -> leave(p.pack()));
      return CompletableFuture.allOf(done.toArray(CompletableFuture[]::new));
    }
  }

  /** On the light thread. */
  private static void install(ServerLevel level, List<Built> all) {
    Lights.install(level.getChunkSource().getLightEngine(), all.stream().map(b -> b.chunk).toList(), all.stream().map(b -> b.light).toList());
    for (Built b : all) {
      Saving.claim(b.chunk);
      ready.put(b.chunk.getPos().pack(), b);
    }
  }

  /** Start of {@code GenerationChunkHolder.scheduleChunkGenerationTask}, on the main thread. Null leaves it to the game. */
  public static CompletableFuture<ChunkResult<ChunkAccess>> admit(GenerationChunkHolder holder, ChunkStatus wanted, ChunkMap map) {
    if (way != Way.DIRECT || wanted != ChunkStatus.FULL || map.level != home) return null;
    var known = holder.futures.get(ChunkStatus.FULL.getIndex());
    if (known != null) return null;
    ChunkPos pos = holder.getPos();
    // A change of light at the border must be able to walk into every neighbour, so all of them come along.
    for (int i = 0; i < 9; i++) if (!canHaveLight(map, pos.x() + i % 3 - 1, pos.z() + i / 3 - 1)) return null;
    for (int i = 0; i < 9; i++) place(map, pos.x() + i % 3 - 1, pos.z() + i / 3 - 1);
    return goLive(map, holder) ? holder.futures.get(ChunkStatus.FULL.getIndex()) : null;
  }

  /** Start of {@code ThreadedLevelLightEngine.lightChunk}, on any thread: every chunk around has its blocks now. */
  public static void lit(ThreadedLevelLightEngine engine, ChunkAccess chunk) {
    ChunkPos pos = chunk.getPos();
    if (engine.chunkMap.level == home && borders.remove(pos.pack())) engine.consecutiveExecutor.schedule(() -> Lights.spread(engine, pos));
  }

  private static boolean canHaveLight(ChunkMap map, int x, int z) {
    long key = ChunkPos.pack(x, z);
    GenerationChunkHolder holder = map.getUpdatingChunkIfPresent(key);
    if (holder == null) return false;
    return holder.startedWork.get() == null ? ready.containsKey(key) : holder.getChunkIfPresentUnchecked(ChunkStatus.INITIALIZE_LIGHT) != null;
  }

  /** Takes a chunk to the state of a neighbour of a live one: there with blocks and light, but not live. */
  private static void place(ChunkMap map, int x, int z) {
    long key = ChunkPos.pack(x, z);
    GenerationChunkHolder holder = map.getUpdatingChunkIfPresent(key);
    if (holder.startedWork.get() != null) return;
    Built b = ready.get(key);
    if (b == null || !holder.startedWork.compareAndSet(null, ChunkStatus.INITIALIZE_LIGHT)) return;
    ready.remove(key);
    register(map, b);
    complete(holder, ChunkStatus.EMPTY, ChunkStatus.INITIALIZE_LIGHT, b.chunk);
  }

  private static void complete(GenerationChunkHolder holder, ChunkStatus first, ChunkStatus last, ChunkAccess chunk) {
    CompletableFuture<ChunkResult<ChunkAccess>> done = CompletableFuture.completedFuture(ChunkResult.of(chunk));
    for (int i = first.getIndex(); i <= last.getIndex(); i++) {
      var before = holder.futures.getAndSet(i, done);
      if (before != null) before.complete(ChunkResult.of(chunk)); // somebody waits for this stage already
    }
  }

  /** Lets the game run its last stage at once. Must be called on the main thread. */
  private static boolean goLive(ChunkMap map, GenerationChunkHolder holder) {
    if (!(holder.getChunkIfPresentUnchecked(ChunkStatus.INITIALIZE_LIGHT) instanceof ProtoChunk made)) return false;
    if (!holder.startedWork.compareAndSet(ChunkStatus.INITIALIZE_LIGHT, ChunkStatus.FULL)) return false;
    made.setLightCorrect(true); // all neighbours came with final light
    borders.remove(holder.getPos().pack());
    // The stage expects all before it to be done.
    complete(holder, ChunkStatus.EMPTY, ChunkStatus.SPAWN, made);
    ChunkPos pos = holder.getPos();
    var step = ChunkPyramid.GENERATION_PYRAMID.getStepTo(ChunkStatus.FULL);
    // The game would put the stage into the queue of the main thread, but this is the main thread. Who hears of changes is
    // decided afterwards: a chunk whose bytes are on their way to disk must not count as changed.
    var c = map.worldGenContext;
    var here = new WorldGenContext(c.level(), c.generator(), c.structureManager(), c.lightEngine(), Runnable::run, unsaved -> {});
    ChunkAccess live = ChunkStatusTasks.full(here, step, StaticCache2D.create(pos.x(), pos.z(), 0, (x, z) -> holder), made).join();
    Saving.live((LevelChunk) live, c.unsavedListener());
    complete(holder, ChunkStatus.FULL, ChunkStatus.FULL, live);
    return true;
  }

  /** What the main thread must know about a new chunk before anybody can ask. Nothing of it is on disk. */
  private static void register(ChunkMap map, Built b) {
    ChunkPos pos = b.chunk.getPos();
    long key = pos.pack();
    map.markPosition(pos, ChunkType.PROTOCHUNK);
    map.level.structureCheck.onStructureLoad(pos, b.chunk.getAllStarts());
    ((EntityStorage) map.level.entityManager.permanentStorage).emptyChunks.add(key);
    var poi = map.poiManager;
    SectionStorage<?, ?> saved = poi;
    synchronized (saved.loadLock) {
      if (saved.loadedChunks.add(key)) {
        for (int y = map.level.getMinSectionY(); y <= map.level.getMaxSectionY(); y++) saved.storage.put(SectionPos.asLong(pos.x(), y, pos.z()), Optional.empty());
      }
    }
    for (int left = b.poi; left != 0; left &= left - 1) {
      int i = Integer.numberOfTrailingZeros(left);
      poi.checkConsistencyWithBlocks(SectionPos.of(pos, map.level.getMinSectionY() + i), b.chunk.getSection(i));
    }
  }

  // ---- from native memory to objects, on any thread ----

  /** {@code comes} tells whether a chunk beside this one comes with its light as well, and not from the game or its disk. */
  static Built build(ServerLevel level, Region source, java.util.function.LongPredicate comes, int x, int z) {
    Region.Reader in = source.chunk(x, z);
    ChunkPos pos = new ChunkPos(in.integer(), in.integer());
    long[][] heights = new long[Capture.HEIGHTS.length][];
    for (int i = 0; i < heights.length; i++) heights[i] = in.words(37);
    long[] sky = in.words(37);

    PalettedContainerFactory factory = level.palettedContainerFactory();
    IdMap<Holder<Biome>> biomes = level.registryAccess().lookupOrThrow(Registries.BIOME).asHolderIdMap();
    LevelChunkSection[] sections = new LevelChunkSection[level.getSectionsCount()];
    int poi = 0;
    for (int i = 0; i < sections.length; i++) {
      long counts = in.word();
      int kinds = in.integer(), entries = in.integer();
      poi |= (kinds >> 16 & 1) << i;
      int blockBits = kinds & 255, biomeBits = kinds >> 8 & 255;
      Object[] blocks = palette(in, Block.BLOCK_STATE_REGISTRY, entries & 0xffff, blockBits);
      Object[] climate = palette(in, biomes, entries >>> 16, biomeBits);
      in.align();
      sections[i] = new LevelChunkSection(
          container(in, factory.blockStatesStrategy(), blocks, entries & 0xffff, blockBits, NO_BLOCK_BITS),
          container(in, factory.biomeStrategy(), climate, entries >>> 16, biomeBits, NO_BIOME_BITS),
          (short) counts, (short) (counts >> 16), (short) (counts >> 32), (short) (counts >> 48));
    }
    DataLayer[][] light = {light(in, sections.length + 2), light(in, sections.length + 2)};

    ShortArrayList[] fluidChecks = new ShortArrayList[sections.length];
    int[] lengths = new int[sections.length];
    for (int i = 0; i < lengths.length; i++) lengths[i] = in.integer();
    for (int i = 0; i < lengths.length; i++) if (lengths[i] != 0) fluidChecks[i] = ShortArrayList.wrap(in.shorts(lengths[i]));
    in.align();
    int blockTicks = in.integer(), fluidTicks = in.integer();
    List<SavedTick<Block>> forBlocks = ticks(in, blockTicks, BuiltInRegistries.BLOCK);
    List<SavedTick<Fluid>> forFluids = ticks(in, fluidTicks, BuiltInRegistries.FLUID);

    var structures = level.registryAccess().lookupOrThrow(Registries.STRUCTURE);
    Map<Structure, it.unimi.dsi.fastutil.longs.LongSet> references = new HashMap<>();
    for (int n = (int) in.word(); n > 0; n--) {
      Structure s = structures.byId(in.integer());
      references.put(s, new LongOpenHashSet(in.words(in.integer())));
    }
    List<CompoundTag> starts = tags(in), blockEntities = tags(in), animals = tags(in);

    ProtoChunk chunk = new ProtoChunk(pos, UpgradeData.EMPTY, sections, ProtoChunkTicks.load(forBlocks), ProtoChunkTicks.load(forFluids), level, factory, null);
    for (int i = 0; i < heights.length; i++) chunk.setHeightmap(Capture.HEIGHTS[i], heights[i]);
    System.arraycopy(sky, 0, chunk.getSkyLightSources().heightmap.getRaw(), 0, sky.length);
    System.arraycopy(fluidChecks, 0, chunk.getPostProcessing(), 0, fluidChecks.length);
    if (!starts.isEmpty()) chunk.setAllStarts(structures(level, starts.getFirst()));
    chunk.setAllReferences(references);
    blockEntities.forEach(chunk::setBlockEntityNbt);
    Beings.add(level, chunk, animals);
    chunk.setPersistedStatus(ChunkStatus.SPAWN);
    // Beside the region the game may make chunks. Then it runs its light stage here, and Lights lets light across.
    boolean inside = true;
    for (int i = 0; i < 9; i++) inside &= comes.test(ChunkPos.pack(x + i % 3 - 1, z + i / 3 - 1));
    chunk.setLightCorrect(inside);
    if (!inside) borders.add(pos.pack());
    chunk.setLightEngine(level.getLightEngine());
    return new Built(chunk, light, poi);
  }

  private static Map<Structure, StructureStart> structures(ServerLevel level, CompoundTag tag) {
    var starts = SerializableChunkData.unpackStructureStart(StructurePieceSerializationContext.fromLevel(level), tag, level.getSeed());
    var names = level.registryAccess().lookupOrThrow(Registries.STRUCTURE);
    starts.forEach((structure, start) -> {
      // The game works the boxes of jigsaw pieces out again when it loads them and forgets that it had made some higher.
      ListTag pieces = tag.getCompoundOrEmpty("starts").getCompoundOrEmpty(names.getKey(structure).toString()).getListOrEmpty("Children");
      for (int i = 0; i < start.getPieces().size(); i++) {
        start.getPieces().get(i).boundingBox = pieces.getCompoundOrEmpty(i).read("BB", BoundingBox.CODEC).orElseThrow();
      }
    });
    return starts;
  }

  /** An array of the size the game's palettes use, or null when blocks are numbered for the whole game. */
  private static Object[] palette(Region.Reader in, IdMap<?> numbers, int entries, int bits) {
    if (entries == 0) return null;
    Object[] values = new Object[1 << bits];
    for (int i = 0; i < entries; i++) values[i] = numbers.byIdOrThrow(in.integer());
    return values;
  }

  @SuppressWarnings({"unchecked", "rawtypes"})
  private static <T> PalettedContainer<T> container(Region.Reader in, Strategy<T> strategy, Object[] values, int entries, int bits, BitStorage none) {
    if (bits == 0) return new PalettedContainer<>(strategy, strategy.getConfigurationForBitCount(0), none, new SingleValuePalette<>(List.of((T) values[0])));
    int count = none.getSize();
    BitStorage storage = new SimpleBitStorage(bits, count, in.words((count + 64 / bits - 1) / (64 / bits)));
    Palette palette = values == null ? strategy.globalPalette()
        : bits <= 4 ? new LinearPalette(values, bits, entries)
        : new HashMapPalette(bits, Arrays.asList(values).subList(0, entries));
    return new PalettedContainer<>(strategy, strategy.getConfigurationForBitCount(bits), storage, palette);
  }

  private static DataLayer[] light(Region.Reader in, int count) {
    byte[] kinds = in.bytes(count);
    in.align();
    DataLayer[] layers = new DataLayer[count];
    for (int i = 0; i < count; i++) if (kinds[i] != 0) layers[i] = kinds[i] == 17 ? new DataLayer(in.bytes(DataLayer.SIZE)) : new DataLayer(kinds[i] - 1);
    return layers;
  }

  private static <T> List<SavedTick<T>> ticks(Region.Reader in, int count, net.minecraft.core.Registry<T> types) {
    if (count == 0) return List.of();
    List<SavedTick<T>> all = new ArrayList<>(count);
    for (int i = 0; i < count; i++) {
      BlockPos at = BlockPos.of(in.word());
      T type = types.byId(in.integer());
      int when = in.integer();
      all.add(new SavedTick<>(type, at, when >> 8, TickPriority.byValue((byte) when)));
    }
    return all;
  }

  private static List<CompoundTag> tags(Region.Reader in) {
    int count = in.integer(), bytes = in.integer();
    if (count == 0) return List.of();
    DataInputStream data = new DataInputStream(new ByteArrayInputStream(in.bytes(bytes)));
    in.align();
    List<CompoundTag> all = new ArrayList<>(count);
    try {
      for (int i = 0; i < count; i++) all.add(NbtIo.read(data));
    } catch (IOException e) {
      throw new UncheckedIOException(e);
    }
    return all;
  }
}
