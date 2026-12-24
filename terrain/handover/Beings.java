import java.util.*;
import net.minecraft.core.*;
import net.minecraft.core.registries.Registries;
import net.minecraft.nbt.*;
import net.minecraft.resources.Identifier;
import net.minecraft.server.level.*;
import net.minecraft.util.StaticCache2D;
import net.minecraft.world.level.*;
import net.minecraft.world.level.block.*;
import net.minecraft.world.level.chunk.*;
import net.minecraft.world.level.chunk.status.*;
import net.minecraft.world.level.levelgen.structure.templatesystem.*;

/**
 * Makes what lives in the templates of structures: villagers, animals, item frames. The engine only says which template
 * and where; the game makes each one itself and draws what it wears and is called, from numbers that have no seed.
 */
final class Beings {
  /** Adds things that live to a chunk, as the engine tells them. */
  static void add(ServerLevel level, ProtoChunk chunk, List<CompoundTag> tags) {
    WorldGenRegion region = null;
    for (CompoundTag tag : tags) {
      if (!tag.contains("vessel")) {
        chunk.addEntity(tag);
        continue;
      }
      if (region == null) region = around(level, chunk);
      WorldGenRegion here = region;
      AtHand.with((x, z) -> chunk, () -> make(level, here, tag));
    }
  }

  /** Lets the game place a template that has nothing but this one entity in it. */
  private static boolean make(ServerLevel level, WorldGenRegion region, CompoundTag tag) {
    CompoundTag whole = level.getStructureTemplateManager().get(Identifier.parse(tag.getStringOr("template", ""))).orElseThrow().save(new CompoundTag());
    CompoundTag alone = new CompoundTag();
    alone.put("size", whole.get("size"));
    alone.put("blocks", new ListTag());
    alone.put("palette", new ListTag());
    ListTag one = new ListTag();
    one.add(whole.getListOrEmpty("entities").getCompoundOrEmpty(tag.getIntOr("index", 0)));
    alone.put("entities", one);
    int[] at = tag.getIntArray("template_at").orElseThrow(), pivot = tag.getIntArray("pivot").orElseThrow();
    var settings = new StructurePlaceSettings().setRotation(Rotation.valueOf(tag.getStringOr("rotation", ""))).setMirror(net.minecraft.world.level.block.Mirror.valueOf(tag.getStringOr("mirror", "")))
        .setRotationPivot(new BlockPos(pivot[0], pivot[1], pivot[2])).setFinalizeEntities(true);
    var place = new BlockPos(at[0], at[1], at[2]);
    return StructureTemplate.load(level.registryAccess().lookupOrThrow(Registries.BLOCK), alone).placeInWorld(region, place, place, settings, region.getRandom(), Block.UPDATE_CLIENTS);
  }

  /** The chunk as the game's step of decoration would see it. Nothing asks for those around: a being stands in its own chunk. */
  private static WorldGenRegion around(ServerLevel level, ProtoChunk chunk) {
    ChunkPos at = chunk.getPos();
    var holder = new GenerationChunkHolder(at) {
      @Override
      public ChunkAccess getChunkIfPresentUnchecked(ChunkStatus status) {
        return chunk;
      }

      @Override
      public void addSaveDependency(java.util.concurrent.CompletableFuture<?> sync) {}

      @Override
      public int getTicketLevel() {
        return 0;
      }

      @Override
      public int getQueueLevel() {
        return 0;
      }
    };
    return new WorldGenRegion(level, StaticCache2D.create(at.x(), at.z(), 1, (x, z) -> holder), ChunkPyramid.GENERATION_PYRAMID.getStepTo(ChunkStatus.FEATURES), chunk);
  }
}
