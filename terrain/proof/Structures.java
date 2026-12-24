import it.unimi.dsi.fastutil.longs.LongOpenHashSet;
import java.io.*;
import java.lang.foreign.*;
import java.lang.invoke.MethodHandle;
import java.nio.file.*;
import java.util.*;
import net.minecraft.core.*;
import net.minecraft.core.registries.Registries;
import net.minecraft.nbt.*;
import net.minecraft.resources.*;
import net.minecraft.server.packs.PackType;
import net.minecraft.server.packs.repository.ServerPacksSource;
import net.minecraft.server.packs.resources.*;
import net.minecraft.util.datafix.DataFixers;
import net.minecraft.world.level.*;
import net.minecraft.world.level.biome.*;
import net.minecraft.world.level.chunk.ChunkGeneratorStructureState;
import net.minecraft.world.level.levelgen.Beardifier;
import net.minecraft.world.level.levelgen.densityfunction.SamplerContext;
import net.minecraft.world.level.levelgen.structure.*;
import net.minecraft.world.level.levelgen.structure.pieces.StructurePieceSerializationContext;
import net.minecraft.world.level.levelgen.structure.templatesystem.*;
import net.minecraft.world.level.storage.LevelStorageSource;

/** The native structures, and the game's own answer to the same question. */
final class Structures {
  private static final ValueLayout.OfInt I = ValueLayout.JAVA_INT;
  private static final ValueLayout.OfLong J = ValueLayout.JAVA_LONG;
  private static final AddressLayout P = ValueLayout.ADDRESS;

  private final Engine engine;
  private final MethodHandle read, mason, area, asks, answer, chunk, saved, beard, works, closeMason, close;

  Structures(Path library, Engine engine) {
    this.engine = engine;
    Linker linker = Linker.nativeLinker();
    SymbolLookup symbols = SymbolLookup.libraryLookup(library, Arena.global());
    read = linker.downcallHandle(symbols.findOrThrow("vessel_terrain_structures"), FunctionDescriptor.of(J, J, J, P, J, P, J));
    mason = linker.downcallHandle(symbols.findOrThrow("vessel_terrain_mason"), FunctionDescriptor.of(J, J, J));
    area = linker.downcallHandle(symbols.findOrThrow("vessel_terrain_area"), FunctionDescriptor.of(J, J, I, I, I, I));
    asks = linker.downcallHandle(symbols.findOrThrow("vessel_terrain_asks"), FunctionDescriptor.of(J, J, P, J));
    answer = linker.downcallHandle(symbols.findOrThrow("vessel_terrain_answer"), FunctionDescriptor.of(J, J, I, I, I, I, P, J));
    chunk = linker.downcallHandle(symbols.findOrThrow("vessel_terrain_chunk"), FunctionDescriptor.of(J, J, I, I));
    saved = linker.downcallHandle(symbols.findOrThrow("vessel_terrain_saved"), FunctionDescriptor.of(J, J, P, J));
    works = linker.downcallHandle(symbols.findOrThrow("vessel_terrain_works"), FunctionDescriptor.of(J, J));
    beard = linker.downcallHandle(symbols.findOrThrow("vessel_terrain_beard"), FunctionDescriptor.of(J, J, I, I, P, J));
    closeMason = linker.downcallHandle(symbols.findOrThrow("vessel_terrain_close_mason"), FunctionDescriptor.of(I, J));
    close = linker.downcallHandle(symbols.findOrThrow("vessel_terrain_close_structures"), FunctionDescriptor.of(I, J));
  }

  long read(long program, long shelf, byte[] document) throws Throwable {
    try (Arena arena = Arena.ofConfined()) {
      MemorySegment in = arena.allocateFrom(ValueLayout.JAVA_BYTE, document), why = arena.allocate(512);
      long handle = (long) read.invokeExact(program, shelf, in, in.byteSize(), why, 512L);
      engine.check();
      if (handle == 0) throw new Engine.Unsupported(why.getString(0));
      return handle;
    }
  }

  long mason(long site, long seed) throws Throwable {
    long handle = (long) mason.invokeExact(site, seed);
    engine.check();
    if (handle == 0) throw new IllegalStateException("no memory for structures");
    return handle;
  }

  /** Starts that the game had to lay out, and questions where nothing started. */
  long given, idle;

  /** Finds what is built between two corners, both inside. Lets the game lay out what only its code knows. */
  void area(long mason, int x0, int z0, int x1, int z1, StartMaker game) throws Throwable {
    long left = (long) area.invokeExact(mason, x0, z0, x1, z1);
    engine.check();
    if (left == 0) return;
    answer(mason, game);
    left = (long) area.invokeExact(mason, x0, z0, x1, z1);
    engine.check();
    if (left != 0) throw new IllegalStateException(left + " questions came twice");
  }

  /** More starts than an area can have. */
  private static final long MOST = 1 << 14;

  /** Lets the game lay out all that the engine asks about the last area. */
  void answer(long mason, StartMaker game) throws Throwable {
    try (Arena arena = Arena.ofConfined()) {
      MemorySegment out = arena.allocate(12 * MOST, 4);
      long n = (long) asks.invokeExact(mason, out, 3 * MOST);
      engine.check();
      if (n < 0 || n == MOST) throw new IllegalStateException("asks returned " + n);
      for (long i = 0; i < 3 * n; i += 3) {
        int set = out.getAtIndex(I, i), x = out.getAtIndex(I, i + 1), z = out.getAtIndex(I, i + 2);
        var made = game.make(set, new ChunkPos(x, z));
        if (made.structure() < 0) idle++;
        else given++;
        var saved = arena.allocateFrom(ValueLayout.JAVA_BYTE, made.saved());
        long ok = (long) answer.invokeExact(mason, set, x, z, made.structure(), saved, saved.byteSize());
        engine.check();
        if (ok != 1) throw new IllegalStateException("the engine does not take a start at " + x + " " + z);
      }
    }
  }

  /** What the game saves under {@code structures} in a chunk of the last area. */
  CompoundTag chunk(long mason, int cx, int cz) throws Throwable {
    long size = (long) chunk.invokeExact(mason, cx, cz);
    engine.check();
    return saved(mason, size);
  }

  /** The shaping of the ground in a chunk of the last area. False if there is none. */
  boolean beard(long mason, int cx, int cz, MemorySegment out) throws Throwable {
    long r = (long) beard.invokeExact(mason, cx, cz, out, out.byteSize() / 4);
    engine.check();
    return r == 1;
  }

  void close(long site, long mason) throws Throwable {
    if ((int) closeMason.invokeExact(mason) != 1) throw new IllegalStateException("the thread is still at work");
    close(site);
  }

  void close(long site) throws Throwable {
    if ((int) close.invokeExact(site) != 1) throw new IllegalStateException("the structures are not closed");
  }

  /** What building since the last call left besides blocks. */
  CompoundTag works(long mason) throws Throwable {
    long size = (long) works.invokeExact(mason);
    engine.check();
    return saved(mason, size);
  }

  private CompoundTag saved(long mason, long size) throws Throwable {
    try (Arena arena = Arena.ofConfined()) {
      MemorySegment out = arena.allocate(size);
      long ok = (long) saved.invokeExact(mason, out, size);
      if (ok != 1) throw new IllegalStateException("saved returned " + ok);
      return NbtIo.read(new DataInputStream(new ByteArrayInputStream(out.toArray(ValueLayout.JAVA_BYTE))), NbtAccounter.unlimitedHeap());
    }
  }

  // ---- the game ----

  static StructureTemplateManager templates;

  static void boot() throws Exception {
    var packs = ServerPacksSource.createVanillaTrustedRepository();
    packs.reload();
    packs.setSelected(packs.getAvailableIds().stream().filter("vanilla"::equals).toList());
    var resources = new MultiPackResourceManager(PackType.SERVER_DATA, packs.openAllSelected());
    var storage = LevelStorageSource.createDefault(Files.createTempDirectory("structures")).createAccess("proof");
    templates = new StructureTemplateManager(resources, storage, DataFixers.getDataFixer(), Game.registries.lookupOrThrow(Registries.BLOCK));
  }

  /** What a loader hands to the engine for a dimension, written with the game's own codecs. */
  static byte[] document(Game.Dimension d) throws IOException {
    CompoundTag common = Shelf.registries(Game.registries);
    // To see that answers of the game are taken as well as what the engine finds itself.
    if (Boolean.getBoolean("vessel.ask")) for (var s : common.getListOrEmpty("structures")) ((CompoundTag) s).getCompoundOrEmpty("value").putString("type", "vessel:unknown");
    return Shelf.join(Shelf.bytes(common), dimension(d));
  }

  /** The part of the document that is different in every dimension. */
  static CompoundTag dimension(Game.Dimension d) {
    CompoundTag doc = new CompoundTag();
    var ops = Game.registries.createSerializationContext(NbtOps.INSTANCE);
    ListTag names = new ListTag(), warmth = new ListTag(), patchy = new ListTag();
    // The list has a biome once for every climate it stands in.
    Map<Holder<Biome>, IntTag> known = new HashMap<>();
    for (var b : d.biomeList) {
      names.add(StringTag.valueOf(name(b)));
      warmth.add(FloatTag.valueOf(b.value().getBaseTemperature()));
      patchy.add(known.computeIfAbsent(b, k -> {
        var climate = (CompoundTag) Biome.DIRECT_CODEC.encodeStart(ops, k.value()).getOrThrow();
        return IntTag.valueOf(climate.getStringOr("temperature_modifier", "none").equals("frozen") ? 1 : 0);
      }));
    }
    doc.put("biomes", names);
    doc.put("warmth", warmth);
    doc.put("patchy", patchy);
    ChunkPos origin = d.generator.getOrigin(d.random);
    doc.put("origin", new IntArrayTag(new int[] {origin.x(), origin.z()}));
    doc.putInt("sea_level", d.generator.getSeaLevel());
    return doc;
  }

  static String name(Holder<?> h) {
    return h.unwrapKey().orElseThrow().identifier().toString();
  }

  /** The game's structures of one dimension of one world. */
  static final class Reference {
    final Game.Dimension d;
    final long seed;
    final ChunkGeneratorStructureState state;
    final StructurePieceSerializationContext context;
    final ResourceKey<Level> level;
    /** By the number the engine uses: their place in the registry. */
    final List<? extends Holder<StructureSet>> sets = Game.registries.lookupOrThrow(Registries.STRUCTURE_SET).listElements().toList();
    final Registry<Structure> names = Game.registries.lookupOrThrow(Registries.STRUCTURE);
    final Map<Long, Map<Structure, StructureStart>> starts = new HashMap<>();
    /** What the engine asks. */
    final StartMaker maker;

    Reference(Game.Dimension d, String name, long seed) {
      this.d = d;
      this.seed = seed;
      state = ChunkGeneratorStructureState.createForNormal(d.random, seed, d.generator.getOrigin(d.random), d.biomes, Game.registries.lookupOrThrow(Registries.STRUCTURE_SET));
      state.ensureStructuresGenerated();
      context = new StructurePieceSerializationContext(Game.registries, templates);
      level = Game.key(Registries.DIMENSION, name);
      maker = new StartMaker(level, d.generator, d.random, d.heights, state, Game.registries, templates);
    }

    /** All starts in a square and as far around it as they can reach. */
    void area(int x0, int z0, int side) {
      starts.clear();
      for (int x = x0 - 8; x < x0 + side + 8; x++) {
        for (int z = z0 - 8; z < z0 + side + 8; z++) {
          var at = new ChunkPos(x, z);
          Map<Structure, StructureStart> here = new HashMap<>();
          for (var set : state.possibleStructureSets()) {
            StructureStart s = start(set, at);
            if (s != null) here.put(s.getStructure(), s);
          }
          if (!here.isEmpty()) starts.put(at.pack(), here);
        }
      }
    }

    /** Which starts reach into a chunk, as the game finds them, but by structure in the order of the pack. */
    Map<Structure, LongOpenHashSet> references(ChunkPos at) {
      Map<Structure, LongOpenHashSet> found = new TreeMap<>(Comparator.comparingInt(names::getId));
      for (int x = at.x() - 8; x <= at.x() + 8; x++) {
        for (int z = at.z() - 8; z <= at.z() + 8; z++) {
          long key = ChunkPos.pack(x, z);
          for (StructureStart s : starts.getOrDefault(key, Map.of()).values()) {
            if (s.getBoundingBox().intersects(at.getMinBlockX(), at.getMinBlockZ(), at.getMinBlockX() + 15, at.getMinBlockZ() + 15)) {
              found.computeIfAbsent(s.getStructure(), k -> new LongOpenHashSet()).add(key);
            }
          }
        }
      }
      return found;
    }

    /** What the game saves under {@code structures} in a chunk. */
    CompoundTag chunk(ChunkPos at) {
      CompoundTag all = new CompoundTag(), begin = new CompoundTag(), reach = new CompoundTag();
      starts.getOrDefault(at.pack(), Map.of()).forEach((s, start) -> begin.put(names.getKey(s).toString(), start.createTag(context, at)));
      references(at).forEach((s, keys) -> reach.putLongArray(names.getKey(s).toString(), keys.toLongArray()));
      all.put("starts", begin);
      all.put("References", reach);
      return all;
    }

    /** The shaping of the ground in a chunk. */
    Beardifier beard(ChunkPos at) {
      return Beardifier.forStructuresInChunk(new StructureManager(null, null, null) {
        @Override
        public List<StructureStart> startsForStructure(int x, int z, java.util.function.Predicate<Structure> wanted) {
          List<StructureStart> out = new ArrayList<>();
          references(at).forEach((s, keys) -> {
            if (wanted.test(s)) for (var i = keys.iterator(); i.hasNext(); ) out.add(starts.get(i.nextLong()).get(s));
          });
          return out;
        }
      }, at);
    }

    /** The start of a set in a chunk, or null. */
    StructureStart start(Holder<StructureSet> set, ChunkPos at) {
      if (!set.value().placement().isStructureChunk(state, at.x(), at.z())) return null;
      var climate = d.random.createClimateSampler(SamplerContext.builder().enableCaches().build());
      return set.value().tryGenerateStartInChunk(d.generator, Game.registries, state, at, d.heights, templates, level, climate);
    }
  }
}
