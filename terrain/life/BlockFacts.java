import com.google.gson.*;
import java.util.*;
import java.util.function.Predicate;
import net.minecraft.core.*;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.world.level.*;
import net.minecraft.world.level.block.*;
import net.minecraft.world.level.block.state.*;
import net.minecraft.world.level.block.state.properties.Property;
import net.minecraft.world.level.levelgen.Heightmap;
import net.minecraft.world.level.material.*;
import net.minecraft.world.phys.shapes.Shapes;

/** What the engine's document says about blocks: their states, tags, and what the game's code answers about each state. */
final class BlockFacts {
  private final LightTable table;

  BlockFacts(LightTable table) {
    this.table = table;
  }

  void write(JsonObject doc) throws Exception {
    doc.addProperty("states", table.number.length);
    doc.addProperty("airs", table.airs());
    var blocks = new JsonObject();
    for (Block b : BuiltInRegistries.BLOCK) {
      var o = new JsonObject();
      o.addProperty("default", table.number(b.defaultBlockState()));
      var states = new JsonArray();
      var texts = new JsonArray();
      for (var s : b.getStateDefinition().getPossibleStates()) {
        states.add(table.number(s));
        List<String> text = new ArrayList<>();
        for (var p : b.getStateDefinition().getProperties()) text.add(p.getName() + "=" + valueName(p, s));
        Collections.sort(text);
        texts.add(String.join(",", text));
      }
      o.add("states", states);
      o.add("properties", texts);
      blocks.add(BuiltInRegistries.BLOCK.getKey(b).toString(), o);
    }
    doc.add("blocks", blocks);
    var tags = new JsonObject();
    BuiltInRegistries.BLOCK.getTags().forEach(t -> {
      var all = new JsonArray();
      for (var b : t) for (var s : b.value().getStateDefinition().getPossibleStates()) all.add(table.number(s));
      tags.add(t.key().location().toString(), all);
    });
    doc.add("tags", tags);
    doc.add("marks", marks());
  }

  private static <T extends Comparable<T>> String valueName(Property<T> p, BlockState s) {
    return p.getName(s.getValue(p));
  }

  private JsonObject marks() throws Exception {
    var marks = new JsonObject();
    var nowhere = EmptyBlockGetter.INSTANCE;
    var at = BlockPos.ZERO;
    mark(marks, "air", BlockState::isAir);
    mark(marks, "solid", BlockState::isSolid);
    mark(marks, "solid render", BlockState::isSolidRender);
    mark(marks, "full block", s -> s.isCollisionShapeFullBlock(nowhere, at));
    mark(marks, "liquid", BlockState::liquid);
    mark(marks, "replaceable", s -> s.canBeReplaced());
    mark(marks, "entity", BlockState::hasBlockEntity);
    mark(marks, "in floor map", Heightmap.Types.OCEAN_FLOOR.isOpaque());
    mark(marks, "in motion map", Heightmap.Types.MOTION_BLOCKING.isOpaque());
    mark(marks, "in no leaves map", Heightmap.Types.MOTION_BLOCKING_NO_LEAVES.isOpaque());
    mark(marks, "later", s -> at.equals(s.getPostProcessPos(nowhere, at)));
    mark(marks, "later above", s -> at.above().equals(s.getPostProcessPos(nowhere, at)));
    mark(marks, "dry", s -> s.getFluidState().isEmpty());
    mark(marks, "source", s -> s.getFluidState().isSource());
    mark(marks, "full", s -> s.getFluidState().isFull());
    mark(marks, "still water", s -> s.getFluidState() == Fluids.WATER.getSource());
    for (Fluid f : BuiltInRegistries.FLUID) mark(marks, "fluid " + BuiltInRegistries.FLUID.getKey(f), s -> s.getFluidState().is(f));
    BuiltInRegistries.FLUID.getTags().forEach(t -> mark(marks, "fluid #" + t.key().location(), s -> s.getFluidState().is(t.key())));
    for (var d : Direction.values()) {
      mark(marks, "sturdy " + d.getName(), s -> s.isFaceSturdy(nowhere, at, d));
      // A vine or lichen can hang on this face.
      mark(marks, "holds " + d.getName(), s -> MultifaceBlock.canAttachTo(nowhere, d.getOpposite(), at, s));
      mark(marks, "covers " + d.getName(), s -> s.getFaceOcclusionShape(d) != Shapes.empty() && Block.isShapeFullBlock(s.getFaceOcclusionShape(d)));
    }
    mark(marks, "solid render", BlockState::isSolidRender);
    mark(marks, "distance", s -> s.hasProperty(net.minecraft.world.level.block.state.properties.BlockStateProperties.DISTANCE));
    mark(marks, "persistent", s -> s.getValueOrElse(net.minecraft.world.level.block.state.properties.BlockStateProperties.PERSISTENT, false));
    mark(marks, "crystals grow", BuddingAmethystBlock::canClusterGrowAtState);
    mark(marks, "double", s -> s.getBlock() instanceof DoublePlantBlock);
    mark(marks, "mossy", s -> s.getBlock() instanceof MossyCarpetBlock);
    return marks;
  }

  private void mark(JsonObject marks, String name, Predicate<BlockState> test) {
    var all = new JsonArray();
    for (var s : Block.BLOCK_STATE_REGISTRY) if (test.test(s)) all.add(table.number(s));
    marks.add(name, all);
  }
}
