import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.util.*;
import java.util.stream.*;

import net.minecraft.core.BlockPos;
import net.minecraft.core.SectionPos;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.core.registries.Registries;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.level.BlockGetter;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.LightLayer;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.entity.BlockEntity;
import net.minecraft.world.level.chunk.LevelChunk;
import net.minecraft.world.level.chunk.LevelChunkSection;
import net.minecraft.world.level.chunk.LightChunk;
import net.minecraft.world.level.chunk.LightChunkGetter;
import net.minecraft.world.level.lighting.LevelLightEngine;
import net.minecraft.world.level.levelgen.structure.pieces.StructurePieceSerializationContext;

/**
 * DEMONSTRATION ONLY. Writes what the game sees of finished chunks, one line for each chunk and one number for each
 * part, so that {@code compare.py} can tell two worlds apart. Knows nothing about how a chunk was made.
 */
final class Dump {
  static final String[] PARTS = {"blocks", "biomes", "heights", "sky", "light", "counts", "fluidchecks", "blockentities", "ticks", "tickorder", "structures", "poi", "entities"};

  static void write(ServerLevel level, int minX, int minZ, int size, Path file) throws IOException {
    List<LevelChunk> chunks = new ArrayList<>();
    for (int z = minZ; z < minZ + size; z++) for (int x = minX; x < minX + size; x++) if (level.getChunkSource().getChunkNow(x, z) instanceof LevelChunk c) chunks.add(c);
    Map<Long, List<String>> entities = new HashMap<>();
    for (var e : level.getAllEntities()) {
      entities.computeIfAbsent(e.chunkPosition().pack(), k -> new ArrayList<>()).add(BuiltInRegistries.ENTITY_TYPE.getKey(e.getType()) + " " + e.getUUID());
    }
    List<String> lines = chunks.parallelStream().map(c -> {
      StringBuilder line = new StringBuilder(c.getPos().x() + " " + c.getPos().z());
      for (String part : PARTS) {
        Hash h = new Hash();
        if (part.equals("entities")) entities.getOrDefault(c.getPos().pack(), List.of()).stream().sorted().forEach(h::add);
        else part(level, c, part, h);
        line.append(' ').append(Long.toHexString(h.value));
      }
      return line.toString();
    }).toList();
    Files.write(file, Stream.concat(Stream.of("x z " + String.join(" ", PARTS)), lines.stream()).toList());
  }

  /** One part of the same facts, readable, to find out what differs. */
  static void detail(ServerLevel level, int minX, int minZ, int size, String part, Path file) throws IOException {
    List<String> all = new ArrayList<>();
    for (int i = 0; i < size * size; i++) {
      LevelChunk c = level.getChunk(minX + i % size, minZ + i / size);
      int[] n = {0};
      part(level, c, part, new Hash() {
        @Override
        void add(long v) {
          add(Long.toString(v));
        }

        @Override
        void add(String v) {
          all.add(c.getPos().x() + " " + c.getPos().z() + " " + n[0]++ + " " + v);
        }
      });
    }
    Files.write(file, all);
  }

  private static class Hash {
    long value = 0xcbf29ce484222325L;

    void add(long v) {
      value = (value ^ v) * 0x9E3779B97F4A7C15L;
      value ^= value >>> 29;
    }

    void add(String v) {
      for (byte b : v.getBytes(StandardCharsets.UTF_8)) add(b);
      add(-1);
    }
  }

  private static void part(ServerLevel level, LevelChunk c, String part, Hash h) {
    var registries = level.registryAccess();
    switch (part) {
      case "blocks" -> {
        for (LevelChunkSection s : c.getSections())
          for (int i = 0; i < 4096; i++) h.add(Block.BLOCK_STATE_REGISTRY.getId(s.getBlockState(i & 15, i >> 8, i >> 4 & 15)));
      }
      case "biomes" -> {
        var ids = registries.lookupOrThrow(Registries.BIOME).asHolderIdMap();
        for (LevelChunkSection s : c.getSections()) for (int i = 0; i < 4096; i++) h.add(ids.getId(s.getBiomes().get(i & 15, i >> 8, i >> 4 & 15)));
      }
      case "heights" -> c.getHeightmaps().stream().sorted(Map.Entry.comparingByKey()).forEach(e -> {
        h.add(e.getKey().ordinal());
        for (long v : e.getValue().getRawData()) h.add(v);
      });
      case "sky" -> {
        light(level, c, LightLayer.SKY, h);
        for (int i = 0; i < 256; i++) h.add(c.getSkyLightSources().getLowestSourceY(i & 15, i >> 4));
      }
      case "light" -> light(level, c, LightLayer.BLOCK, h);
      case "counts" -> {
        for (LevelChunkSection s : c.getSections()) h.add((long) s.nonEmptyBlockCount << 48 | (long) s.fluidCount << 32 | (long) s.tickingBlockCount << 16 | s.tickingFluidCount);
      }
      case "fluidchecks" -> {
        for (var l : c.getPostProcessing()) h.add(l == null ? "[]" : l.toString());
      }
      case "blockentities" -> c.getBlockEntitiesPos().stream().sorted().forEach(p -> {
        // Asking for it unpacks it. The game does that when it first saves or ticks the chunk, whatever comes first.
        var tag = c.getBlockEntityNbtForSaving(p, registries);
        BlockEntity live = c.getBlockEntities().get(p);
        h.add(p.toShortString() + (live == null ? " packed " : " live ") + (live != null && c.tickersInLevel.containsKey(p)) + " " + tag);
      });
      case "ticks" -> ticks(level, c).sorted().forEach(h::add);
      case "tickorder" -> ticks(level, c).forEach(h::add);
      case "structures" -> {
        var names = registries.lookupOrThrow(Registries.STRUCTURE);
        var context = StructurePieceSerializationContext.fromLevel(level);
        c.getAllStarts().entrySet().stream().map(e -> names.getKey(e.getKey()) + "=" + e.getValue().createTag(context, c.getPos())).sorted().forEach(h::add);
        c.getAllReferences().entrySet().stream().filter(e -> !e.getValue().isEmpty())
            .map(e -> names.getKey(e.getKey()) + ">" + e.getValue().longStream().sorted().boxed().toList()).sorted().forEach(h::add);
      }
      case "poi" -> {
        for (int y = level.getMinSectionY(); y <= level.getMaxSectionY(); y++) {
          var section = level.getPoiManager().storage.get(SectionPos.asLong(c.getPos().x(), y, c.getPos().z()));
          if (section == null || section.isEmpty()) continue;
          section.get().getRecords(t -> true, net.minecraft.world.entity.ai.village.poi.PoiManager.Occupancy.ANY)
              .map(r -> r.getPos().toShortString() + r.getPoiType().getRegisteredName()).sorted().forEach(h::add);
        }
      }
      default -> throw new IllegalArgumentException(part);
    }
  }

  private static Stream<String> ticks(ServerLevel level, LevelChunk c) {
    var t = c.getTicksForSerialization(level.getGameTime());
    return Stream.concat(
        t.blocks().stream().map(s -> BuiltInRegistries.BLOCK.getKey(s.type()) + " " + s.pos() + " " + s.delay() + " " + s.priority()),
        t.fluids().stream().map(s -> BuiltInRegistries.FLUID.getKey(s.type()) + " " + s.pos() + " " + s.delay() + " " + s.priority()));
  }

  /**
   * The judge between two servers: the game's own light engine, but from a clean start over all chunks at once, so
   * that no order and no saved state plays a part. The chunks around the square must be live.
   */
  static void relight(ServerLevel level, int minX, int minZ, int size) {
    LevelLightEngine clean = new LevelLightEngine(new LightChunkGetter() {
      @Override
      public LightChunk getChunkForLighting(int x, int z) {
        boolean known = x >= minX - 1 && z >= minZ - 1 && x <= minX + size && z <= minZ + size;
        return known ? level.getChunkSource().getChunkNow(x, z) : null;
      }

      @Override
      public BlockGetter getLevel() {
        return level;
      }
    }, true, level.dimensionType().hasSkyLight());
    int side = size + 2;
    for (int i = 0; i < side * side; i++) {
      LevelChunk c = level.getChunk(minX - 1 + i % side, minZ - 1 + i / side);
      for (int s = 0; s < c.getSections().length; s++) {
        if (!c.getSection(s).hasOnlyAir()) clean.updateSectionStatus(SectionPos.of(c.getPos(), level.getSectionYFromSectionIndex(s)), false);
      }
    }
    for (int i = 0; i < side * side; i++) clean.propagateLightSources(new ChunkPos(minX - 1 + i % side, minZ - 1 + i / side));
    clean.runLightUpdates();
    for (LightLayer layer : LightLayer.values()) {
      var game = level.getLightEngine().getLayerListener(layer);
      var judge = clean.getLayerListener(layer);
      int blocks = 0, brighter = 0;
      Set<String> chunks = new TreeSet<>();
      String first = "";
      var at = new BlockPos.MutableBlockPos();
      for (int z = minZ * 16; z < (minZ + size) * 16; z++) for (int x = minX * 16; x < (minX + size) * 16; x++) {
        for (int y = level.getMinY() - 16; y <= level.getMaxY() + 16; y++) {
          int is = game.getLightValue(at.set(x, y, z)), should = judge.getLightValue(at);
          if (is == should) continue;
          if (blocks++ == 0) first = ", first " + at.toShortString() + " in " + level.getBlockState(at) + " is " + is + ", should be " + should;
          if (is > should) brighter++;
          chunks.add((x >> 4) + " " + (z >> 4) + " section " + (y >> 4));
        }
      }
      System.out.println("relight " + layer + ": " + blocks + " blocks wrong, " + brighter + " too bright" + first + " " + chunks.stream().limit(6).toList() + " of " + chunks.size());
    }
  }

  private static void light(ServerLevel level, LevelChunk c, LightLayer layer, Hash h) {
    var listener = level.getLightEngine().getLayerListener(layer);
    var at = new BlockPos.MutableBlockPos();
    int x = c.getPos().getMinBlockX(), z = c.getPos().getMinBlockZ();
    for (int y = level.getMinY() - 16; y <= level.getMaxY() + 16; y++) for (int i = 0; i < 256; i++) h.add(listener.getLightValue(at.set(x + (i & 15), y, z + (i >> 4))));
  }
}
