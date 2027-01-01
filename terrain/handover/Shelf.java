import com.google.gson.*;
import com.mojang.serialization.Codec;
import java.io.*;
import java.lang.foreign.*;
import java.lang.invoke.MethodHandle;
import java.lang.reflect.*;
import java.nio.channels.FileChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.security.MessageDigest;
import java.util.*;
import java.util.function.*;
import net.minecraft.core.*;
import net.minecraft.core.registries.*;
import net.minecraft.nbt.*;
import net.minecraft.resources.ResourceKey;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.RandomizableContainer;
import net.minecraft.world.level.*;
import net.minecraft.world.level.block.*;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.block.state.properties.BlockStateProperties;
import net.minecraft.world.level.levelgen.structure.*;
import net.minecraft.world.level.levelgen.structure.pools.StructureTemplatePool;
import net.minecraft.world.level.levelgen.structure.templatesystem.*;
import net.minecraft.world.level.material.Fluids;
import net.minecraft.world.level.storage.LevelResource;

/**
 * The templates of the game and what the engine must know about block states to build with them, see {@code
 * terrain.structures.Shelf}.
 *
 * <p>The game needs seconds to read all templates, and a second goes by with questions about blocks. Both depend on files
 * alone. So this is done once, and the result lies in a file whose name depends on the files of the game, its mods and its
 * data packs. From then on a world opens it in no time. A host that has to make it first does so on a thread in the
 * background; until then the game builds structures itself.
 */
final class Shelf {
  private static final ValueLayout.OfLong J = ValueLayout.JAVA_LONG;
  private static final AddressLayout P = ValueLayout.ADDRESS;
  private final MethodHandle make, open, close;

  Shelf(Path library) {
    Linker linker = Linker.nativeLinker();
    SymbolLookup symbols = SymbolLookup.libraryLookup(library, Arena.global());
    make = linker.downcallHandle(symbols.findOrThrow("vessel_terrain_shelf_make"), FunctionDescriptor.of(J, P, J, P, J, P, J));
    open = linker.downcallHandle(symbols.findOrThrow("vessel_terrain_shelf_open"), FunctionDescriptor.of(J, P, J, P, J));
    close = linker.downcallHandle(symbols.findOrThrow("vessel_terrain_shelf_close"), FunctionDescriptor.ofVoid(J));
  }

  /** The handle for {@code vessel_terrain_structures}, and what all dimensions have in common for {@link #join}. */
  record Opened(long handle, byte[] registries) {}

  /** Opens the shelf of a level from its files in {@code folder}, or makes both. */
  Opened open(ServerLevel level, LightTable table, Path folder) throws Throwable {
    String key = key(level, table);
    Path file = folder.resolve("shelf-" + key), common = folder.resolve("registries-" + key);
    if (Files.exists(file) && Files.exists(common)) {
      try (Arena arena = Arena.ofConfined(); var in = FileChannel.open(file)) {
        return new Opened(open(in.map(FileChannel.MapMode.READ_ONLY, 0, in.size(), arena)), Files.readAllBytes(common));
      } catch (IllegalStateException e) {
        // It comes from another engine. The new one takes its place.
      }
    }
    try (Arena arena = Arena.ofConfined()) {
      var made = make(document(level.getStructureTemplateManager(), states(level, table)), arena);
      byte[] registries = bytes(registries(level.registryAccess()));
      Files.createDirectories(folder);
      write(common, java.nio.ByteBuffer.wrap(registries));
      write(file, made.asByteBuffer());
      return new Opened(open(made), registries);
    }
  }

  /** Other processes may write or read the same file. */
  private static void write(Path file, java.nio.ByteBuffer bytes) throws IOException {
    var fresh = Files.createTempFile(file.getParent(), "fresh", null);
    try (var out = FileChannel.open(fresh, StandardOpenOption.WRITE)) {
      while (bytes.hasRemaining()) out.write(bytes);
    }
    Files.move(fresh, file, StandardCopyOption.ATOMIC_MOVE);
  }

  long open(MemorySegment bytes) throws Throwable {
    try (Arena arena = Arena.ofConfined()) {
      var why = arena.allocate(512);
      long handle = (long) open.invokeExact(bytes, bytes.byteSize(), why, 512L);
      if (handle == 0) throw new IllegalStateException(why.getString(0));
      return handle;
    }
  }

  void close(long handle) throws Throwable {
    close.invokeExact(handle);
  }

  MemorySegment make(CompoundTag document, Arena arena) throws Throwable {
    var in = arena.allocateFrom(ValueLayout.JAVA_BYTE, bytes(document));
    var out = arena.allocate(in.byteSize());
    var why = arena.allocate(512);
    long size = (long) make.invokeExact(in, in.byteSize(), out, out.byteSize(), why, 512L);
    if (size == 0) throw new IllegalStateException(why.getString(0));
    if (size > out.byteSize()) throw new IllegalStateException("a shelf of " + size + " bytes is larger than what it was made from");
    return out.asSlice(0, size);
  }

  /** All templates of the game, and {@link #states}. Without those nobody can place blocks. */
  static CompoundTag document(StructureTemplateManager templates, CompoundTag states) {
    var all = new ListTag();
    templates.listTemplates().sorted().forEach(id -> templates.get(id).ifPresent(t -> {
      var one = new CompoundTag();
      one.putString("id", id.toString());
      one.put("value", t.save(new CompoundTag()));
      all.add(one);
    }));
    var doc = new CompoundTag();
    doc.put("templates", all);
    if (states != null) doc.put("states", states);
    return doc;
  }

  static byte[] bytes(CompoundTag tag) throws IOException {
    var out = new ByteArrayOutputStream();
    NbtIo.write(tag, new DataOutputStream(out));
    return out.toByteArray();
  }

  /** The document of {@code vessel_terrain_structures}: a compound that ends where the next one goes on. */
  static byte[] join(byte[] registries, CompoundTag dimension) throws IOException {
    // Kind and empty name of the outermost compound.
    int head = 3;
    byte[] own = bytes(dimension);
    byte[] all = Arrays.copyOf(registries, registries.length - 1 + own.length - head);
    System.arraycopy(own, head, all, registries.length - 1, own.length - head);
    return all;
  }

  /** What {@code Pack.read} wants to know from the data packs and from the game's code, the same for all dimensions. */
  static CompoundTag registries(RegistryAccess from) {
    var doc = new CompoundTag();
    doc.put("structures", registry(from, Registries.STRUCTURE, Structure.DIRECT_CODEC));
    doc.put("sets", registry(from, Registries.STRUCTURE_SET, StructureSet.DIRECT_CODEC));
    doc.put("pools", registry(from, Registries.TEMPLATE_POOL, StructureTemplatePool.DIRECT_CODEC));
    doc.put("processors", registry(from, Registries.PROCESSOR_LIST, StructureProcessorType.DIRECT_CODEC));
    doc.put("lists", GameLists.read());
    var tags = new CompoundTag();
    from.lookupOrThrow(Registries.BIOME).listTags().forEach(t -> {
      var in = new ListTag();
      t.forEach(b -> in.add(StringTag.valueOf(b.unwrapKey().orElseThrow().identifier().toString())));
      tags.put(t.key().location().toString(), in);
    });
    doc.put("biome_tags", tags);
    return doc;
  }

  private static <T> ListTag registry(RegistryAccess from, ResourceKey<? extends Registry<T>> which, Codec<T> codec) {
    var ops = from.createSerializationContext(NbtOps.INSTANCE);
    var all = new ListTag();
    from.lookupOrThrow(which).listElements().forEach(e -> {
      var one = new CompoundTag();
      one.putString("id", e.key().identifier().toString());
      one.put("value", codec.encodeStart(ops, e.value()).getOrThrow());
      all.add(one);
    });
    return all;
  }

  // ---- when it is still the right one ----

  /** Changes with everything that the shelf is made from: the jars of the game and its mods, data packs, saved templates, block states and tags. */
  static String key(ServerLevel level, LightTable table) throws Exception {
    var sign = MessageDigest.getInstance("SHA-256");
    try (var code = Shelf.class.getResourceAsStream("Shelf.class")) {
      sign.update(code.readAllBytes());
    }
    var facts = new ArrayList<String>();
    for (String path : System.getProperty("java.class.path").split(File.pathSeparator)) facts.add(stamp(Path.of(path)));
    // Mods and data packs that are files; what the game has built in lies in the jars above.
    level.getServer().getResourceManager().listPacks().map(p -> p.packId()).forEach(facts::add);
    for (var where : List.of(LevelResource.DATAPACK_DIR, LevelResource.GENERATED_DIR)) {
      var root = level.getServer().getWorldPath(where);
      if (Files.isDirectory(root)) try (var files = Files.walk(root)) {
        files.filter(Files::isRegularFile).sorted().map(Shelf::stamp).forEach(facts::add);
      }
    }
    for (var b : BuiltInRegistries.BLOCK) facts.add(BuiltInRegistries.BLOCK.getKey(b) + " " + b.getStateDefinition().getProperties() + " " + b.getClass().getName());
    BuiltInRegistries.BLOCK.getTags().map(t -> t.key().location() + " " + t.stream().map(b -> BuiltInRegistries.BLOCK.getId(b.value())).sorted().toList()).sorted().forEach(facts::add);
    for (String f : facts) sign.update(f.getBytes(StandardCharsets.UTF_8));
    var numbers = java.nio.ByteBuffer.allocate(2 * table.number.length);
    numbers.asShortBuffer().put(table.number);
    sign.update(numbers);
    return HexFormat.of().formatHex(sign.digest(), 0, 12);
  }

  private static String stamp(Path file) {
    var f = file.toFile();
    return f.isFile() ? file + " " + f.length() + " " + f.lastModified() : "";
  }

  // ---- what the engine asks about blocks ----

  /** See {@code terrain.structures.Stock.read}. */
  static CompoundTag states(ServerLevel at, LightTable table) throws Exception {
    var doc = new JsonObject();
    new BlockFacts(table).write(doc);
    doc.add("asked", Asked.of(at, table));
    var marks = doc.getAsJsonObject("marks");
    var nowhere = EmptyBlockGetter.INSTANCE;
    var zero = BlockPos.ZERO;
    mark(table, marks, "rolls loot", s -> s.getBlock() instanceof EntityBlock b && b.newBlockEntity(zero, s) instanceof RandomizableContainer);
    mark(table, marks, "falls", s -> s.getBlock() instanceof FallingBlock);
    var again = GameLists.lookedAtAgain();
    mark(table, marks, "looked at again", s -> again.contains(s.getBlock()));
    mark(table, marks, "center down", s -> s.isFaceSturdy(nowhere, zero, Direction.DOWN, SupportType.CENTER));
    // Walls and doors have too many states and cases to ask about each. The engine knows how halves, arms and posts follow from these answers.
    mark(table, marks, "waits", s -> s.getBlock() instanceof SpeleothemBlock);
    mark(table, marks, "door", s -> answersAs(s.getBlock()) == DoorBlock.class);
    mark(table, marks, "wall", s -> answersAs(s.getBlock()) == WallBlock.class);
    var wall = (WallBlock) Blocks.COBBLESTONE_WALL;
    Method connects = WallBlock.class.getDeclaredMethod("connectsTo", BlockState.class, boolean.class, Direction.class);
    connects.setAccessible(true);
    for (var d : Direction.Plane.HORIZONTAL) {
      var back = d.getOpposite();
      mark(table, marks, "wall reaches " + d.getName(), s -> (boolean) call(connects, wall, s, s.isFaceSturdy(nowhere, zero, back), back));
    }
    // What lies on a wall decides how high its arms are and whether it has a post.
    Method covered = WallBlock.class.getDeclaredMethod("isCovered", net.minecraft.world.phys.shapes.VoxelShape.class, net.minecraft.world.phys.shapes.VoxelShape.class);
    Field post = WallBlock.class.getDeclaredField("TEST_SHAPE_POST"), arms = WallBlock.class.getDeclaredField("TEST_SHAPES_WALL");
    covered.setAccessible(true);
    post.setAccessible(true);
    arms.setAccessible(true);
    Map<String, Object> parts = new TreeMap<>(Map.of("post", post.get(null)));
    ((Map<?, ?>) arms.get(null)).forEach((d, shape) -> parts.put(((Direction) d).getName(), shape));
    for (var part : parts.entrySet()) {
      mark(table, marks, "presses " + part.getKey(), s -> {
        var shape = s.is(net.minecraft.tags.BlockTags.WALL_SIDE_SHAPE_OVERRIDE) ? s.getShape(nowhere, zero) : s.getCollisionShape(nowhere, zero);
        return (boolean) call(covered, null, shape.getFaceShape(Direction.DOWN), part.getValue());
      });
    }
    CompoundTag states = new CompoundTag();
    states.put("blocks", new ByteArrayTag(doc.toString().getBytes(StandardCharsets.UTF_8)));
    states.put("turn_1", each(table, s -> s.rotate(Rotation.CLOCKWISE_90)));
    states.put("turn_2", each(table, s -> s.rotate(Rotation.CLOCKWISE_180)));
    states.put("turn_3", each(table, s -> s.rotate(Rotation.COUNTERCLOCKWISE_90)));
    states.put("mirror_1", each(table, s -> s.mirror(net.minecraft.world.level.block.Mirror.LEFT_RIGHT)));
    states.put("mirror_2", each(table, s -> s.mirror(net.minecraft.world.level.block.Mirror.FRONT_BACK)));
    states.put("wet", each(table, Shelf::soaked));
    return states;
  }

  /** The class whose code answers when a block beside this one changes. */
  private static Class<?> answersAs(Block b) {
    for (Class<?> c = b.getClass(); ; c = c.getSuperclass()) {
      for (var m : c.getDeclaredMethods()) if (m.getName().equals("updateShape") && m.getParameterCount() == 8 && m.getParameterTypes()[0] == BlockState.class && m.getParameterTypes()[1] == LevelReader.class) return c;
    }
  }

  private static Object call(Method m, Object on, Object... with) {
    try {
      return m.invoke(on, with);
    } catch (ReflectiveOperationException e) {
      throw new IllegalStateException(e);
    }
  }

  private static void mark(LightTable table, JsonObject marks, String name, Predicate<BlockState> test) {
    var all = new JsonArray();
    for (BlockState s : Block.BLOCK_STATE_REGISTRY) if (test.test(s)) all.add(table.number(s));
    marks.add(name, all);
  }

  private static IntArrayTag each(LightTable table, UnaryOperator<BlockState> change) {
    int[] out = new int[Block.BLOCK_STATE_REGISTRY.size()];
    for (BlockState s : Block.BLOCK_STATE_REGISTRY) out[table.number(s)] = table.number(change.apply(s));
    return new IntArrayTag(out);
  }

  /** A state after water has been put into it: the block's own code decides, for instance that a fire goes out. */
  private static BlockState soaked(BlockState s) {
    if (!(s.getBlock() instanceof LiquidBlockContainer b) || !s.hasProperty(BlockStateProperties.WATERLOGGED)) return s;
    BlockState[] now = {s};
    var level = (LevelAccessor) Proxy.newProxyInstance(Shelf.class.getClassLoader(), new Class<?>[] {LevelAccessor.class}, (self, m, a) -> {
      // Most blocks call setBlockAndUpdate, some setBlock.
      boolean sets = m.getName().startsWith("setBlock");
      if (sets) now[0] = (BlockState) a[1];
      return m.getReturnType() == boolean.class ? sets : null;
    });
    try {
      b.placeLiquid(level, BlockPos.ZERO, s, Fluids.WATER.getSource());
    } catch (RuntimeException e) {
      // Some blocks make a sound or smoke afterwards.
    }
    return now[0];
  }
}
