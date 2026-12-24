import java.io.*;
import java.lang.foreign.*;
import java.lang.invoke.MethodHandle;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.*;
import java.util.concurrent.*;

import net.minecraft.SharedConstants;
import net.minecraft.core.IdMap;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.core.registries.Registries;
import net.minecraft.nbt.*;
import net.minecraft.server.level.*;
import net.minecraft.util.Util;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.chunk.*;
import net.minecraft.world.level.chunk.status.ChunkType;
import net.minecraft.world.level.chunk.storage.*;

/**
 * DEMONSTRATION ONLY. Saves chunks through the engine ({@code src/save.blood}): from their record straight to the bytes
 * of a region file, without the game's tags and streams.
 *
 * <p>{@link #save} does it for a chunk that has changed. A region that has just arrived is written as a whole, in the
 * order that keeps this safe without any lock of its own:
 *
 * <ol>
 *   <li>A chunk without animals begins its life as saved, as if it had come from disk. The first change marks it, and it
 *       is saved again.
 *   <li>The bytes go to the game's one writer of the file. It leaves out every chunk that the file or its queue has
 *       already: that one is newer.
 *   <li>Whoever wants everything on disk first waits for this ({@link #finish}).
 *   <li>If anything goes wrong, the chunk is marked as changed, and the game saves it.
 * </ol>
 */
public final class Saving {
  private static final AddressLayout P = ValueLayout.ADDRESS;
  private static final ValueLayout.OfLong J = ValueLayout.JAVA_LONG;
  private static final ValueLayout.OfInt I = ValueLayout.JAVA_INT;
  private static final int SECTOR = 4096;

  private static volatile Saving on;

  private final ServerLevel level;
  private final MethodHandle save, open;
  private final MemorySegment names, starts, first;
  private final ThreadLocal<Long> saver;
  private final Queue<CompletableFuture<?>> owed = new ConcurrentLinkedQueue<>();
  /** Chunks that are still as they arrived. */
  private final Map<Long, Planned> untouched = new ConcurrentHashMap<>();
  /** For one record, on the main thread. A larger one could pass the megabyte that fits into a region file. */
  private final ByteBuffer scratch = Capture.little(1 << 19);
  /** For one entry of a file, on each worker. */
  private final ThreadLocal<MemorySegment> room = ThreadLocal.withInitial(() -> Arena.ofAuto().allocate(2 << 20, 64));

  /** What a chunk had to do when it arrived: ticks that were planned, and whether the game has to look at blocks when it first ticks. */
  private record Planned(int ticks, boolean looks) {}

  /** A chunk in the memory of a worker: {@code at} is a multiple of a sector, {@code bytes} are without the zeros behind. */
  private record Entry(ChunkPos pos, long at, int bytes) {
    int sectors() {
      return (bytes + SECTOR - 1) / SECTOR;
    }
  }

  private Saving(ServerLevel level, Path library) throws IOException {
    this.level = level;
    SymbolLookup symbols = SymbolLookup.libraryLookup(library, Arena.global());
    open = Linker.nativeLinker().downcallHandle(symbols.findOrThrow("vessel_terrain_saver"), FunctionDescriptor.of(J, P, J, P, J, P, J, I));
    save = Linker.nativeLinker().downcallHandle(symbols.findOrThrow("vessel_terrain_save"), FunctionDescriptor.of(J, J, P, J, P, J, I, P, J));
    ByteArrayOutputStream bytes = new ByteArrayOutputStream();
    List<Integer> at = new ArrayList<>();
    List<Long> parts = new ArrayList<>();
    DataOutputStream out = new DataOutputStream(bytes);
    var registries = level.registryAccess();
    parts.add(0L);
    for (BlockState s : Block.BLOCK_STATE_REGISTRY) {
      at.add(bytes.size());
      Tag tag = BlockState.CODEC.encodeStart(NbtOps.INSTANCE, s).getOrThrow();
      CompoundTag state = tag instanceof CompoundTag c ? c : new CompoundTag();
      if (state != tag) state.put("", tag);
      state.write(out);
    }
    var biomes = registries.lookupOrThrow(Registries.BIOME);
    var structures = registries.lookupOrThrow(Registries.STRUCTURE);
    names(biomes.asHolderIdMap(), h -> h.getRegisteredName(), at, parts, bytes, out);
    names(BuiltInRegistries.BLOCK, b -> BuiltInRegistries.BLOCK.getKey(b).toString(), at, parts, bytes, out);
    names(BuiltInRegistries.FLUID, f -> BuiltInRegistries.FLUID.getKey(f).toString(), at, parts, bytes, out);
    names(structures, s -> structures.getKey(s).toString(), at, parts, bytes, out);
    parts.add((long) at.size());
    at.add(bytes.size());
    names = Arena.global().allocateFrom(ValueLayout.JAVA_BYTE, bytes.toByteArray());
    starts = Arena.global().allocateFrom(I, at.stream().mapToInt(i -> i).toArray());
    first = Arena.global().allocateFrom(J, parts.stream().mapToLong(i -> i).toArray());
    saver = ThreadLocal.withInitial(() -> {
      try {
        long handle = (long) open.invokeExact(names, names.byteSize(), starts, starts.byteSize() / 4, first, first.byteSize() / 8,
            SharedConstants.getCurrentVersion().dataVersion().version());
        if (handle == 0) throw new IllegalStateException("no memory for a saver");
        return handle;
      } catch (Throwable t) {
        throw new IllegalStateException(t);
      }
    });
  }

  private static <T> void names(IdMap<T> all, java.util.function.Function<T, String> name, List<Integer> at, List<Long> parts, ByteArrayOutputStream bytes, DataOutputStream out) throws IOException {
    parts.add((long) at.size());
    for (int i = 0; i < all.size(); i++) {
      at.add(bytes.size());
      out.writeUTF(name.apply(all.byIdOrThrow(i)));
    }
  }

  static void use(ServerLevel level, Path library) throws IOException {
    on = library == null ? null : new Saving(level, library);
  }

  /** The bytes used, or less than 0 if the chunk must be saved by the game. */
  private int entry(MemorySegment record, long time, long inhabited, int method, MemorySegment out) {
    try (Arena arena = Arena.ofConfined()) {
      MemorySegment place = arena.allocateFrom(J, level.getSectionsCount(), level.getMinSectionY(), time, inhabited);
      return (int) (long) save.invokeExact((long) saver.get(), record, record.byteSize(), place, 4L, method, out, out.byteSize());
    } catch (Throwable t) {
      throw new IllegalStateException(t);
    }
  }

  // ---- a region that arrives ----

  /** The chunks of a region that the game has saved, or is about to. They are older than the region, and they win. */
  static CompletableFuture<Set<Long>> onDisk(ServerLevel level, List<ChunkPos> chunks) {
    IOWorker worker = level.getChunkSource().chunkMap.worker;
    return worker.submitThrowingTask(() -> {
      Set<Long> all = new HashSet<>();
      for (ChunkPos pos : chunks) {
        RegionFile file = worker.storage.getRegionFile(pos, false);
        if (file != null && file.hasChunk(pos) || worker.pendingWrites.containsKey(pos)) all.add(pos.pack());
      }
      return all;
    });
  }

  /** Before a chunk that has arrived can go live: from here on its bytes are on their way to disk. */
  static void claim(ProtoChunk chunk) {
    if (on == null || !chunk.getEntities().isEmpty()) return;
    boolean looks = Arrays.stream(chunk.getPostProcessing()).anyMatch(l -> l != null && !l.isEmpty());
    on.untouched.put(chunk.getPos().pack(), new Planned(chunk.getBlockTicks().count() + chunk.getFluidTicks().count(), looks));
  }

  /** A chunk goes live. If its bytes are on their way to disk it begins as saved, and the first change ends that. */
  static void live(LevelChunk chunk, LevelChunk.UnsavedListener games) {
    Saving mine = on;
    if (!isUntouched(chunk)) {
      chunk.setUnsavedListener(games);
      return;
    }
    chunk.tryMarkSaved();
    chunk.setUnsavedListener(pos -> {
      mine.untouched.remove(pos.pack());
      games.setUnsaved(pos);
    });
  }

  /** Whether a chunk is still as it arrived, and so is its copy on disk. */
  static boolean isUntouched(LevelChunk chunk) {
    return on != null && on.untouched.containsKey(chunk.getPos().pack());
  }

  /** Whether something that was planned is done, or something new is planned. That marks a chunk only if a block changes. */
  private boolean ticked(LevelChunk chunk) {
    Planned then = untouched.get(chunk.getPos().pack());
    boolean began = chunk.blockTicks.pendingTicks == null || chunk.fluidTicks.pendingTicks == null;
    return chunk.blockTicks.count() + chunk.fluidTicks.count() != then.ticks || began && (then.ticks > 0 || then.looks);
  }

  // ---- a chunk that has changed ----

  /**
   * Start of {@code ChunkMap.save}, which every chunk goes through when it leaves, now and then before, and when the
   * server stops. Copies the chunk on the main thread and leaves the rest to a worker. False leaves it to the game.
   */
  public static boolean save(ChunkMap map, ChunkAccess any) {
    Saving mine = on;
    if (mine == null || map.level != mine.level || !(any instanceof LevelChunk chunk)) return false;
    if (isUntouched(chunk) && mine.ticked(chunk)) chunk.markUnsaved();
    if (!chunk.isUnsaved()) return false;
    MemorySegment record = mine.copy(chunk);
    if (record == null) return false;
    ChunkPos pos = chunk.getPos();
    long time = map.level.getGameTime(), inhabited = chunk.getInhabitedTime();
    map.poiManager.flush(pos);
    chunk.tryMarkSaved();
    map.activeChunkWrites.incrementAndGet();
    var bytes = CompletableFuture.supplyAsync(() -> mine.packed(record, time, inhabited), Util.backgroundExecutor());
    IOWorker worker = map.worker;
    // This takes its place in the queue of the file now. Whoever reads the chunk after this waits for it.
    worker.submitThrowingTask(() -> {
      ByteBuffer entry = ByteBuffer.wrap(bytes.join());
      var older = worker.pendingWrites.remove(pos);
      worker.storage.getOrCreateRegionFile(pos).write(pos, entry);
      if (older != null) older.result.complete(null);
      return null;
    }).whenComplete((done, error) -> {
      if (error != null) map.level.getServer().reportChunkSaveFailure(error, map.storageInfo(), pos);
      map.activeChunkWrites.decrementAndGet();
    });
    map.markPosition(pos, ChunkType.LEVELCHUNK);
    return true;
  }

  /** The record of a live chunk, or null if the engine could not save it. */
  private MemorySegment copy(LevelChunk chunk) {
    for (LevelChunkSection s : chunk.getSections()) if (s.getStates().data.palette() instanceof GlobalPalette) return null;
    try {
      scratch.clear();
      Capture.chunk(level, chunk, scratch);
    } catch (IOException | java.nio.BufferOverflowException e) {
      return null; // enormous block entities
    }
    MemorySegment record = MemorySegment.ofBuffer(scratch.flip());
    return Arena.ofAuto().allocate(record.byteSize(), 8).copyFrom(record);
  }

  private byte[] packed(MemorySegment record, long time, long inhabited) {
    MemorySegment out = room.get();
    int bytes = entry(record, time, inhabited, RegionFileVersion.getSelected().getId(), out);
    if (bytes < 0) throw new IllegalStateException("the engine refuses a chunk: " + bytes);
    return out.asSlice(0, bytes).toArray(ValueLayout.JAVA_BYTE);
  }

  /** Writes all chunks of a region that has arrived. Those the engine cannot save stay with the game. */
  static void region(Region source) {
    Saving mine = on;
    if (mine == null) return;
    long time = mine.level.getGameTime();
    for (int row = 0; row < source.sizeZ; row++) {
      int z = source.minZ + row;
      mine.owed.add(CompletableFuture.runAsync(() -> mine.row(source, z, time), Util.backgroundExecutor()).whenComplete((done, error) -> {
        if (error != null) mine.changed(ChunkPos.rangeClosed(new ChunkPos(source.minX, z), new ChunkPos(source.minX + source.sizeX - 1, z)).toList());
      }));
    }
  }

  private void row(Region source, int z, long time) {
    List<ChunkPos> refused = new ArrayList<>();
    Arena arena = Arena.ofShared();
    MemorySegment out = arena.allocate((long) source.sizeX * 32 * SECTOR + 256 * SECTOR, 64);
    List<Entry> made = new ArrayList<>();
    long at = 0;
    for (int x = source.minX; x < source.minX + source.sizeX; x++) {
      if (!source.contains(x, z)) continue;
      ChunkPos pos = new ChunkPos(x, z);
      int bytes = entry(source.record(x, z), time, 0, RegionFileVersion.getSelected().getId(), out.asSlice(at));
      if (bytes < 0) refused.add(pos);
      else {
        Entry e = new Entry(pos, at, bytes);
        made.add(e);
        at += (long) e.sectors() * SECTOR;
      }
    }
    changed(refused);
    IOWorker worker = level.getChunkSource().chunkMap.worker;
    owed.add(worker.submitThrowingTask(() -> {
      write(worker, made, out);
      return null;
    }).whenComplete((done, error) -> {
      arena.close();
      if (error != null) changed(made.stream().map(Entry::pos).toList());
    }));
  }

  /** These are not on disk: from now on the game takes them for changed. */
  private void changed(List<ChunkPos> chunks) {
    if (!chunks.isEmpty()) level.getChunkSource().mainThreadProcessor.execute(() -> chunks.forEach(p -> {
      if (level.getChunkSource().getChunkNow(p.x(), p.z()) instanceof LevelChunk c) c.markUnsaved();
    }));
  }

  /** On the game's thread for this file. Neighbours in one region file go in together, first all chunks, then the table. */
  private static void write(IOWorker worker, List<Entry> all, MemorySegment from) throws IOException {
    for (int i = 0, next; i < all.size(); i = next) {
      RegionFile file = worker.storage.getOrCreateRegionFile(all.get(i).pos);
      synchronized (file) {
        int sectors = 0;
        for (next = i; next < all.size() && isNew(worker, file, all.get(next).pos) && sameFile(all.get(i).pos, all.get(next).pos); next++) sectors += all.get(next).sectors();
        if (next == i) {
          next++; // the file has a newer one
          continue;
        }
        int start = file.usedSectors.allocate(sectors);
        ByteBuffer bytes = from.asSlice(all.get(i).at, (long) sectors * SECTOR).asByteBuffer();
        while (bytes.hasRemaining()) file.file.write(bytes, (long) start * SECTOR + bytes.position());
        for (Entry e : all.subList(i, next)) {
          int slot = RegionFile.getOffsetIndex(e.pos);
          file.offsets.put(slot, file.packSectorOffset(start, e.sectors()));
          file.timestamps.put(slot, RegionFile.getTimestamp());
          start += e.sectors();
        }
        file.writeHeader();
      }
    }
  }

  private static boolean isNew(IOWorker worker, RegionFile file, ChunkPos pos) {
    return !file.hasChunk(pos) && !worker.pendingWrites.containsKey(pos);
  }

  private static boolean sameFile(ChunkPos a, ChunkPos b) {
    return a.getRegionX() == b.getRegionX() && a.getRegionZ() == b.getRegionZ();
  }

  /** Waits until everything that arrived is in the hands of the operating system. Before the game saves all, or closes. */
  public static void finish(ChunkMap map) {
    Saving mine = on;
    if (mine == null || map.level != mine.level) return;
    for (CompletableFuture<?> next; (next = mine.owed.poll()) != null; ) next.exceptionally(e -> {
      e.printStackTrace();
      return null;
    }).join();
  }

  // ---- the proof ----

  /** Saves live chunks both ways and compares what the game would read. Returns how many differ. */
  static int check(ServerLevel level, List<LevelChunk> chunks, boolean print) throws IOException {
    Saving mine = on;
    ByteBuffer record = Capture.little(8 << 20);
    MemorySegment out = Arena.global().allocate(1 << 20, 64);
    int wrong = 0, refused = 0;
    long[] sizes = new long[5];
    for (LevelChunk c : chunks) {
      CompoundTag games = SerializableChunkData.copyOf(level, c).write();
      sizes[0] += gamesSize(games, 2);
      record.clear();
      Capture.chunk(level, c, record);
      for (int method = 2; method <= 4; method++) {
        int bytes = mine.entry(MemorySegment.ofBuffer(record.duplicate().flip()), level.getGameTime(), c.getInhabitedTime(), method, out);
        if (bytes < 0) {
          if (refused++ < 5) System.out.println("saving: " + c.getPos() + " method " + method + " is refused, " + bytes);
          continue;
        }
        sizes[method] += bytes;
        byte[] file = out.asSlice(0, bytes).toArray(ValueLayout.JAVA_BYTE);
        CompoundTag ours;
        try (var in = new DataInputStream(RegionFileVersion.fromId(file[4]).wrap(new ByteArrayInputStream(file, 5, bytes - 5)))) {
          ours = NbtIo.read(in);
        }
        String where = difference(plain(games.copy()), plain(ours), "");
        if (where != null && wrong++ < 5) System.out.println("saving: " + c.getPos() + " method " + method + " differs at " + where);
      }
    }
    if (print) System.out.printf("saving: %d chunks in 3 ways, %d wrong, %d refused; KB for each chunk: deflate %.1f, none %.1f, lz4 %.1f%n", chunks.size(), wrong, refused,
        sizes[2] / 1024.0 / chunks.size(), sizes[3] / 1024.0 / chunks.size(), sizes[4] / 1024.0 / chunks.size());
    if (print) System.out.printf("saving: deflate by the game %.1f KB%n", sizes[0] / 1024.0 / chunks.size());
    return wrong + refused;
  }

  /** The same facts without the freedom the format leaves: the numbers in a palette, and the order of block entities and whether they were unpacked. */
  private static CompoundTag plain(CompoundTag chunk) {
    for (Tag t : chunk.getListOrEmpty("sections")) {
      CompoundTag section = (CompoundTag) t;
      for (String part : List.of("block_states", "biomes")) {
        if (!section.contains(part)) continue;
        CompoundTag box = section.getCompoundOrEmpty(part);
        ListTag palette = box.getListOrEmpty("palette");
        long[] data = box.getLongArray("data").orElse(null);
        List<Tag> every = new ArrayList<>(4096);
        int bits = data == null ? 0 : Math.max(part.equals("biomes") ? 1 : 4, 32 - Integer.numberOfLeadingZeros(palette.size() - 1)), per = bits == 0 ? 0 : 64 / bits;
        if (data != null && data.length != (4096 + per - 1) / per) throw new IllegalStateException(data.length + " words for a palette of " + palette.size());
        for (int i = 0; i < 4096; i++) every.add(palette.get(data == null ? 0 : (int) (data[i / per] >>> i % per * bits) & (1 << bits) - 1));
        ListTag blocks = new ListTag();
        blocks.addAll(every);
        section.put(part, blocks);
      }
    }
    List<Tag> entities = new ArrayList<>(chunk.getListOrEmpty("block_entities"));
    entities.forEach(t -> ((CompoundTag) t).remove("keepPacked"));
    entities.sort(Comparator.comparing(Tag::toString)); // asking for them the first time changes their order
    ListTag sorted = new ListTag();
    sorted.addAll(entities);
    chunk.put("block_entities", sorted);
    return chunk;
  }

  /** The first place where two tags differ, or null. */
  private static String difference(Tag a, Tag b, String at) {
    if (a.equals(b)) return null;
    if (a instanceof CompoundTag x && b instanceof CompoundTag y) {
      Set<String> keys = new TreeSet<>(x.keySet());
      keys.addAll(y.keySet());
      for (String k : keys) {
        if (!x.contains(k) || !y.contains(k)) return at + "/" + k + (x.contains(k) ? " is missing" : " is too much");
        String d = difference(x.get(k), y.get(k), at + "/" + k);
        if (d != null) return d;
      }
    }
    if (a instanceof ListTag x && b instanceof ListTag y && x.size() == y.size()) {
      for (int i = 0; i < x.size(); i++) {
        String d = difference(x.get(i), y.get(i), at + "/" + i);
        if (d != null) return d;
      }
    }
    String s = a.toString(), t = b.toString();
    return at + ": " + s.substring(0, Math.min(90, s.length())) + " against " + t.substring(0, Math.min(90, t.length()));
  }

  /** How many bytes the game makes of a chunk. */
  private static int gamesSize(CompoundTag chunk, int method) throws IOException {
    var bytes = new ByteArrayOutputStream(8096);
    try (var stream = new DataOutputStream(RegionFileVersion.fromId(method).wrap(bytes))) {
      NbtIo.write(chunk, stream);
    }
    return bytes.size();
  }

  /** What saving costs on one thread, the game's way and ours, without the write itself. */
  static void costs(ServerLevel level, List<LevelChunk> chunks) throws Exception {
    Saving mine = on;
    ByteBuffer record = Capture.little(8 << 20);
    MemorySegment out = Arena.global().allocate(1 << 20, 64);
    for (int round = 0; round < 8; round++) {
      boolean last = round == 7;
      var data = Costs.time("game: copy (main thread)", chunks, last, c -> SerializableChunkData.copyOf(level, c));
      var tags = Costs.time("game: tags", data, last, SerializableChunkData::write);
      for (int method : new int[] {2, 4}) {
        Costs.time("game: write and compress, " + (method == 2 ? "deflate" : "lz4"), tags, last, t -> gamesSize(t, method));
      }
      Costs.time("ours: copy (main thread)", chunks, last, c -> {
        record.clear();
        Capture.chunk(level, c, record);
        return record;
      });
      List<MemorySegment> kept = new ArrayList<>();
      try (Arena arena = Arena.ofConfined()) {
        for (LevelChunk c : chunks) {
          record.clear();
          Capture.chunk(level, c, record);
          MemorySegment whole = MemorySegment.ofBuffer(record.flip());
          kept.add(arena.allocate(whole.byteSize(), 8).copyFrom(whole));
        }
        for (int method = 2; method <= 4; method++) {
          int m = method;
          Costs.time("ours: everything, " + (m == 2 ? "deflate" : m == 3 ? "not made small" : "lz4"), kept, last, r -> mine.entry(r, 0, 0, m, out));
        }
      }
    }
  }
}
