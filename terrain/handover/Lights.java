import java.util.List;

import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.core.SectionPos;
import net.minecraft.server.level.ThreadedLevelLightEngine;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.chunk.DataLayer;
import net.minecraft.world.level.chunk.ProtoChunk;
import net.minecraft.world.level.lighting.*;
import net.minecraft.world.level.lighting.LightEngine;

/**
 * DEMONSTRATION ONLY. Brings finished light of many chunks into the light engine at once, on the light thread. The
 * game does it section by section, 27 map lookups each, and then tells the main thread about every section.
 */
final class Lights {
  private static final int HAS_BLOCKS = 32, COUNT = 31;

  static void install(ThreadedLevelLightEngine engine, List<ProtoChunk> chunks, List<DataLayer[][]> light) {
    if (chunks.isEmpty()) return;
    Box box = new Box(chunks, engine.getMinLightSection(), engine.getLightSectionCount());
    if (engine.skyEngine != null) install(engine.skyEngine, box, chunks, light, 0);
    install(engine.blockEngine, box, chunks, light, 1);
  }

  /** What the engine keeps for each section: whether it has blocks, and how many of its 26 neighbours do. */
  private static final class Box {
    final int minX, minY, minZ, sizeX, sizeY;
    final byte[] states;

    Box(List<ProtoChunk> chunks, int minLight, int lightSections) {
      int x0 = Integer.MAX_VALUE, z0 = x0, x1 = Integer.MIN_VALUE, z1 = x1;
      for (ProtoChunk c : chunks) {
        x0 = Math.min(x0, c.getPos().x());
        z0 = Math.min(z0, c.getPos().z());
        x1 = Math.max(x1, c.getPos().x());
        z1 = Math.max(z1, c.getPos().z());
      }
      minX = x0 - 1;
      minY = minLight;
      minZ = z0 - 1;
      sizeX = x1 - x0 + 3;
      sizeY = lightSections;
      states = new byte[sizeX * sizeY * (z1 - z0 + 3)];
      for (ProtoChunk c : chunks) {
        for (int i = 0; i < c.getSections().length; i++) {
          if (c.getSection(i).hasOnlyAir()) continue;
          int at = index(c.getPos().x(), minY + 1 + i, c.getPos().z());
          for (int z = -1; z <= 1; z++) for (int x = -1; x <= 1; x++) for (int y = -1; y <= 1; y++) states[at + (z * sizeX + x) * sizeY + y]++;
          states[at] += HAS_BLOCKS - 1;
        }
      }
    }

    int index(int x, int y, int z) {
      return ((z - minZ) * sizeX + x - minX) * sizeY + y - minY;
    }
  }

  private static <M extends DataLayerStorageMap<M>, S extends LayerLightSectionStorage<M>> void install(
      LightEngine<M, S> engine, Box box, List<ProtoChunk> chunks, List<DataLayer[][]> light, int layer) {
    engine.runLightUpdates(); // sections of chunks that have just left must be gone
    S storage = engine.storage;
    boolean[] ours = new boolean[box.states.length];
    for (int c = 0; c < chunks.size(); c++) {
      int x = chunks.get(c).getPos().x(), z = chunks.get(c).getPos().z(), first = box.index(x, box.minY, z);
      storage.columnsWithSources.add(SectionPos.getZeroNode(x, z));
      for (int i = 0; i < box.sizeY; i++) {
        ours[first + i] = true;
        int state = box.states[first + i];
        long key = SectionPos.asLong(x, box.minY + i, z);
        if (state == 0) {
          // Blocks of a chunk that is still to come may lie beside this section. Then the engine will want its light.
          if (light.get(c)[layer][i] != null) storage.queuedSections.put(key, light.get(c)[layer][i]);
          continue;
        }
        byte before = storage.sectionStates.put(key, (byte) state);
        if (before != 0) storage.sectionStates.put(key, (byte) (state + (before & COUNT)));
        DataLayer data = light.get(c)[layer][i];
        storage.updatingSectionData.setLayer(key, data != null ? data : storage.createDataLayer(key));
        storage.changedSections.add(key);
        if (before == 0) storage.onNodeAdded(key);
      }
    }
    // Sections beside the new chunks belong to others: the game's own way, which knows what to do with them.
    for (int at = 0; at < box.states.length; at++) {
      if (box.states[at] == 0 || ours[at]) continue;
      int column = at / box.sizeY;
      long key = SectionPos.asLong(box.minX + column % box.sizeX, box.minY + at % box.sizeY, box.minZ + column / box.sizeX);
      storage.putSectionState(key, (byte) (storage.sectionStates.get(key) + (box.states[at] & COUNT)));
    }
    engine.runLightUpdates();
  }

  /**
   * Lets the light of a finished chunk flow into its neighbours. The game starts at the lamps and stops where light is
   * right already, so it would never get out of a chunk that came with its light.
   */
  static void spread(ThreadedLevelLightEngine engine, ChunkPos pos) {
    for (LightEngine<?, ?> e : new LightEngine<?, ?>[] {engine.skyEngine, engine.blockEngine}) {
      if (e == null) continue;
      for (int y = engine.getMinLightSection(); y < engine.getMaxLightSection(); y++) {
        DataLayer data = e.storage.getDataLayer(SectionPos.asLong(pos.x(), y, pos.z()), true);
        if (data == null || data.isEmpty()) continue;
        for (Direction out : Direction.Plane.HORIZONTAL) {
          for (int i = 0; i < 256; i++) {
            int along = i & 15, up = i >> 4, edge = out.getAxisDirection() == Direction.AxisDirection.POSITIVE ? 15 : 0;
            int x = out.getAxis() == Direction.Axis.X ? edge : along, z = out.getAxis() == Direction.Axis.X ? along : edge;
            int level = data.get(x, up, z);
            if (level < 2) continue;
            BlockPos at = new BlockPos(pos.getBlockX(x), y * 16 + up, pos.getBlockZ(z));
            e.enqueueIncrease(at.asLong(), LightEngine.QueueEntry.increaseOnlyOneDirection(level, LightEngine.isEmptyShape(e.getState(at)), out));
          }
        }
      }
    }
  }
}
