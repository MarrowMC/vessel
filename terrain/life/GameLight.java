import java.lang.foreign.*;
import java.util.*;
import net.minecraft.core.SectionPos;
import net.minecraft.world.level.*;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.chunk.*;
import net.minecraft.world.level.lighting.LevelLightEngine;

/** The game's own light engine on finished blocks, without a server. */
final class GameLight implements LightChunkGetter {
  private final int nx, nz;
  private final LevelHeightAccessor heights;
  private final ProtoChunk[] chunks;
  private final boolean sky;

  /** Takes blocks as {@code terrain.light} does. */
  GameLight(MemorySegment blocks, int nx, int nz, int minY, int ny, boolean sky) {
    this.nx = nx;
    this.nz = nz;
    this.sky = sky;
    heights = LevelHeightAccessor.create(minY, ny);
    chunks = new ProtoChunk[nx * nz];
    var factory = PalettedContainerFactory.create(Game.registries);
    for (int c = 0; c < chunks.length; c++) {
      chunks[c] = new ProtoChunk(new ChunkPos(c / nz, c % nz), UpgradeData.EMPTY, heights, factory, null);
      long at = 512L * ny * c;
      for (int i = 0; i < 256 * ny; i++) {
        int state = blocks.get(ValueLayout.JAVA_SHORT, at + 2L * i) & 0xffff;
        if (state != 0) chunks[c].getSection(i % ny / 16).setBlockState(i / ny / 16, i % ny % 16, i / ny % 16, Block.stateById(state), false);
      }
    }
  }

  @Override
  public LightChunk getChunkForLighting(int x, int z) {
    return x < 0 || z < 0 || x >= nx || z >= nz ? null : chunks[x * nz + z];
  }

  @Override
  public BlockGetter getLevel() {
    return chunks[0];
  }

  /**
   * Lights everything. {@code batch} chunks are lit in one go, in an order drawn from {@code seed}; the
   * game's scheduler may pick any of these. Returns the engine and the time it took.
   */
  LevelLightEngine run(long seed, int batch, long[] nanos) {
    long t = System.nanoTime();
    var engine = new LevelLightEngine(this, true, sky);
    for (var c : chunks) {
      c.initializeLightSources();
      for (int s = 0; s < c.getSectionsCount(); s++) {
        if (!c.getSection(s).hasOnlyAir()) engine.updateSectionStatus(SectionPos.of(c.getPos(), heights.getSectionYFromSectionIndex(s)), false);
      }
      engine.setLightEnabled(c.getPos(), false);
    }
    var order = new ArrayList<>(Arrays.asList(chunks));
    if (seed != 0) Collections.shuffle(order, new Random(seed));
    for (int i = 0; i < order.size(); i++) {
      engine.propagateLightSources(order.get(i).getPos());
      if ((i + 1) % batch == 0) engine.runLightUpdates();
    }
    engine.runLightUpdates();
    nanos[0] = System.nanoTime() - t;
    return engine;
  }

  /** The light in the form of {@link Rig#dump}. */
  void write(LevelLightEngine engine, MemorySegment out) {
    long at = 0;
    for (var layer : LightLayer.values()) {
      for (var c : chunks) {
        for (int s = 0; s < heights.getSectionsCount() + 2; s++, at += 2049) {
          var data = engine.getLayerListener(layer).getDataLayerData(SectionPos.of(c.getPos(), heights.getMinSectionY() - 1 + s));
          out.set(ValueLayout.JAVA_BYTE, at, (byte) (data == null ? 0 : 1));
          if (data == null) out.asSlice(at + 1, 2048).fill((byte) 0);
          else MemorySegment.copy(MemorySegment.ofArray(data.copy().getData()), 0, out, at + 1, 2048);
        }
      }
    }
  }
}
