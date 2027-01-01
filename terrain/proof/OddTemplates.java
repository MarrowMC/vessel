import java.lang.reflect.Field;
import java.util.*;
import net.minecraft.core.registries.*;
import net.minecraft.nbt.*;
import net.minecraft.resources.Identifier;
import net.minecraft.world.level.block.*;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.levelgen.structure.templatesystem.*;

/**
 * Made-up wrecks, sea ruins and fossils in place of the game's, for what the game's own templates hardly have: water of a
 * piece beside blocks that can hold it, things that fall because nothing holds them, and block entities on them.
 */
final class OddTemplates {
  private static final String[] NAMES = ("water water water oak_slab stone_slab oak_stairs oak_fence oak_trapdoor ladder iron_bars glass_pane cobblestone_wall chest trapped_chest barrel dispenser hopper furnace "
      + "oak_sign oak_sign oak_wall_sign oak_hanging_sign white_banner red_wall_banner bell campfire soul_campfire lantern torch wall_torch skeleton_skull decorated_pot conduit spawner sea_pickle seagrass kelp "
      + "lily_pad sugar_cane cactus oak_sapling short_grass carpet white_carpet rail lever oak_button stone_pressure_plate flower_pot candle big_dripleaf amethyst_cluster glow_lichen vine "
      + "sand gravel suspicious_sand oak_planks stone dirt oak_leaves lava bee_nest shulker_box cave_vines hanging_roots small_dripleaf").split(" ");

  /** {@code -Dodd=water,ladder} takes only those. */
  private static final String[] names = System.getProperty("odd", "true").equals("true") ? NAMES : System.getProperty("odd").split(",");

  private OddTemplates() {}

  /** Puts them into every manager under the names that the game's code lists. */
  @SuppressWarnings("unchecked")
  static void install(StructureTemplateManager... managers) throws Exception {
    Field known = StructureTemplateManager.class.getDeclaredField("structureRepository");
    known.setAccessible(true);
    var r = new Random(7);
    var lists = GameLists.read();
    for (String list : List.of("beached_wrecks", "sunken_wrecks", "warm_ruins", "big_warm_ruins", "cold_ruins", "big_cold_ruins", "fossils")) {
      for (Tag name : lists.getListOrEmpty(list)) {
        var made = Optional.of(StructureTemplate.load(BuiltInRegistries.BLOCK, tag(r)));
        for (var m : managers) ((Map<Identifier, Optional<StructureTemplate>>) known.get(m)).put(Identifier.parse(name.asString().orElseThrow()), made);
      }
    }
  }

  private static CompoundTag tag(Random r) {
    int wide = 3 + r.nextInt(8), tall = 3 + r.nextInt(6), deep = 3 + r.nextInt(8);
    List<BlockState> palette = new ArrayList<>();
    ListTag blocks = new ListTag(), states = new ListTag();
    double full = 0.3 + 0.6 * r.nextDouble();
    for (int x = 0; x < wide; x++) for (int y = 0; y < tall; y++) for (int z = 0; z < deep; z++) {
      if (r.nextDouble() > full) continue;
      var state = some(r);
      if (!palette.contains(state)) palette.add(state);
      var b = new CompoundTag();
      b.put("pos", ints(x, y, z));
      b.putInt("state", palette.indexOf(state));
      if (state.getBlock() instanceof EntityBlock e && r.nextBoolean()) {
        var made = e.newBlockEntity(net.minecraft.core.BlockPos.ZERO, state);
        if (made != null) b.put("nbt", made.saveWithFullMetadata(Game.registries));
      }
      blocks.add(b);
    }
    for (var s : palette) states.add(NbtUtils.writeBlockState(s));
    var t = new CompoundTag();
    t.put("size", ints(wide, tall, deep));
    t.put("palette", states);
    t.put("blocks", blocks);
    t.put("entities", new ListTag());
    return t;
  }

  private static BlockState some(Random r) {
    while (true) {
      var id = Identifier.withDefaultNamespace(names[r.nextInt(names.length)]);
      if (!BuiltInRegistries.BLOCK.containsKey(id)) continue;
      var block = BuiltInRegistries.BLOCK.getValue(id);
      var all = block.getStateDefinition().getPossibleStates();
      return block == Blocks.WATER || r.nextInt(3) == 0 ? block.defaultBlockState() : all.get(r.nextInt(all.size()));
    }
  }

  private static ListTag ints(int... all) {
    var out = new ListTag();
    for (int i : all) out.add(IntTag.valueOf(i));
    return out;
  }
}
