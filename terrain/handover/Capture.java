import java.io.ByteArrayOutputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.channels.FileChannel;
import java.nio.file.*;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;

import it.unimi.dsi.fastutil.shorts.ShortList;
import net.minecraft.core.Holder;
import net.minecraft.core.SectionPos;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.core.registries.Registries;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.nbt.NbtIo;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.entity.ai.village.poi.PoiTypes;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.LightLayer;
import net.minecraft.world.level.biome.Biome;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.chunk.*;
import net.minecraft.world.level.chunk.storage.SerializableChunkData;
import net.minecraft.world.level.levelgen.Heightmap;
import net.minecraft.world.level.levelgen.structure.pieces.StructurePieceSerializationContext;

/** DEMONSTRATION ONLY. Writes chunks the game has just made into the layout of {@link Region}. */
public final class Capture {
  /** The order of the four height maps in the layout. */
  static final Heightmap.Types[] HEIGHTS = {
    Heightmap.Types.WORLD_SURFACE, Heightmap.Types.OCEAN_FLOOR, Heightmap.Types.MOTION_BLOCKING, Heightmap.Types.MOTION_BLOCKING_NO_LEAVES
  };

  private static final boolean ON = System.getProperty("handover.capture") != null;
  /** Animals leave the chunk when it goes live, so they are kept from the moment before. */
  private static final Map<Long, List<CompoundTag>> animals = new ConcurrentHashMap<>();

  /** Called when a chunk is about to go live. */
  public static void finished(ChunkAccess chunk) {
    if (ON && chunk instanceof ProtoChunk p && !(chunk instanceof ImposterProtoChunk)) animals.put(p.getPos().pack(), List.copyOf(p.getEntities()));
  }

  /** The chunks must be live but not ticking, and so must their neighbours: only then is the light final. */
  static void write(ServerLevel level, int minX, int minZ, int size, Path file) throws IOException {
    try (FileChannel out = FileChannel.open(file, StandardOpenOption.CREATE, StandardOpenOption.TRUNCATE_EXISTING, StandardOpenOption.WRITE)) {
      ByteBuffer head = little(8 * (Region.HEADER + size * size));
      head.putLong(Region.MAGIC).putLong(minX).putLong(minZ).putLong(size).putLong(size);
      long at = head.capacity();
      ByteBuffer record = little(4 << 20);
      for (int z = minZ; z < minZ + size; z++) {
        for (int x = minX; x < minX + size; x++) {
          record.clear();
          chunk(level, level.getChunk(x, z), record);
          align(record);
          record.flip();
          head.putLong(at);
          int length = record.remaining();
          while (record.hasRemaining()) out.write(record, at + record.position());
          at += length;
        }
      }
      head.flip();
      while (head.hasRemaining()) out.write(head, head.position());
    }
  }

  static ByteBuffer little(int bytes) {
    return ByteBuffer.allocateDirect(bytes).order(ByteOrder.LITTLE_ENDIAN);
  }

  private static void align(ByteBuffer out) {
    while (out.position() % 8 != 0) out.put((byte) 0);
  }

  private static void longs(ByteBuffer out, long[] values) {
    for (long v : values) out.putLong(v);
  }

  static void chunk(ServerLevel level, LevelChunk chunk, ByteBuffer out) throws IOException {
    ChunkPos pos = chunk.getPos();
    out.putInt(pos.x()).putInt(pos.z());
    for (Heightmap.Types t : HEIGHTS) longs(out, chunk.getHeightmap(t).getRawData());
    longs(out, chunk.getSkyLightSources().heightmap.getRaw());
    var biomes = level.registryAccess().lookupOrThrow(Registries.BIOME).asHolderIdMap();
    for (LevelChunkSection s : chunk.getSections()) {
      var blocks = s.getStates().data;
      @SuppressWarnings("unchecked")
      var climate = ((PalettedContainer<Holder<Biome>>) s.getBiomes()).data;
      out.putShort(s.nonEmptyBlockCount).putShort(s.fluidCount).putShort(s.tickingBlockCount).putShort(s.tickingFluidCount);
      boolean poi = s.maybeHas(PoiTypes::hasPoi);
      out.put((byte) blocks.storage().getBits()).put((byte) climate.storage().getBits()).put((byte) (poi ? 1 : 0)).put((byte) 0);
      int blockEntries = blocks.palette() instanceof GlobalPalette ? 0 : blocks.palette().getSize();
      int biomeEntries = climate.palette() instanceof GlobalPalette ? 0 : climate.palette().getSize();
      out.putShort((short) blockEntries).putShort((short) biomeEntries);
      for (int i = 0; i < blockEntries; i++) out.putInt(Block.BLOCK_STATE_REGISTRY.getId((BlockState) blocks.palette().valueFor(i)));
      for (int i = 0; i < biomeEntries; i++) out.putInt(biomes.getId(climate.palette().valueFor(i)));
      align(out);
      longs(out, blocks.storage().getRaw());
      longs(out, climate.storage().getRaw());
    }
    light(level, pos, LightLayer.SKY, out);
    light(level, pos, LightLayer.BLOCK, out);

    ShortList[] fluids = chunk.getPostProcessing();
    for (ShortList l : fluids) out.putInt(l == null ? 0 : l.size());
    for (ShortList l : fluids) if (l != null) l.forEach(out::putShort);
    align(out);
    var ticks = chunk.getTicksForSerialization(level.getGameTime());
    out.putInt(ticks.blocks().size()).putInt(ticks.fluids().size());
    for (var t : ticks.blocks()) out.putLong(t.pos().asLong()).putInt(BuiltInRegistries.BLOCK.getId(t.type())).putInt(t.delay() << 8 | t.priority().getValue() & 255);
    for (var t : ticks.fluids()) out.putLong(t.pos().asLong()).putInt(BuiltInRegistries.FLUID.getId(t.type())).putInt(t.delay() << 8 | t.priority().getValue() & 255);

    var structures = level.registryAccess().lookupOrThrow(Registries.STRUCTURE);
    out.putInt(chunk.getAllReferences().size()).putInt(0);
    chunk.getAllReferences().forEach((s, from) -> {
      out.putInt(structures.getId(s)).putInt(from.size());
      longs(out, from.toLongArray());
    });
    CompoundTag starts = chunk.getAllStarts().isEmpty() ? null : SerializableChunkData.packStructureData(
        StructurePieceSerializationContext.fromLevel(level), pos, chunk.getAllStarts(), Map.of());
    tags(out, starts == null ? List.of() : List.of(starts));
    List<CompoundTag> blockEntities = new ArrayList<>();
    for (var p : chunk.getBlockEntitiesPos()) blockEntities.add(chunk.getBlockEntityNbtForSaving(p, level.registryAccess()));
    tags(out, blockEntities);
    tags(out, animals.getOrDefault(pos.pack(), List.of()));
  }

  /** One byte per section of 16 blocks: 0 nothing stored, 1 to 16 all blocks at that level less one, 17 bytes follow. */
  private static void light(ServerLevel level, ChunkPos pos, LightLayer layer, ByteBuffer out) {
    var engine = level.getLightEngine();
    List<byte[]> full = new ArrayList<>();
    for (int y = engine.getMinLightSection(); y < engine.getMaxLightSection(); y++) {
      DataLayer d = engine.getLayerListener(layer).getDataLayerData(SectionPos.of(pos, y));
      int uniform = d == null ? -1 : uniform(d);
      out.put((byte) (d == null ? 0 : uniform >= 0 ? uniform + 1 : 17));
      if (d != null && uniform < 0) full.add(d.getData());
    }
    align(out);
    full.forEach(out::put);
  }

  private static int uniform(DataLayer d) {
    byte[] all = d.copy().getData();
    byte first = all[0];
    if ((first & 15) != (first >> 4 & 15)) return -1;
    // The game saves an array full of zeros, but not a layer that never had an array.
    if (first == 0 && !d.isEmpty()) return -1;
    for (byte b : all) if (b != first) return -1;
    return first & 15;
  }

  private static void tags(ByteBuffer out, List<CompoundTag> tags) throws IOException {
    ByteArrayOutputStream bytes = new ByteArrayOutputStream();
    DataOutputStream data = new DataOutputStream(bytes);
    for (CompoundTag t : tags) NbtIo.write(t, data);
    out.putInt(tags.size()).putInt(bytes.size()).put(bytes.toByteArray());
    align(out);
  }
}
