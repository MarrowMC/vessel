import java.util.*;
import net.minecraft.core.BlockPos;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.resources.Identifier;
import net.minecraft.server.level.WorldGenRegion;
import net.minecraft.world.level.block.*;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.levelgen.Heightmap;

/**
 * Ground that generation hardly ever makes, around the middle chunk of a region: every rule of a feature should
 * be met there, and be missed there.
 */
enum Soil {
  /** What the terrain left. */
  FOUND,
  /** Water and air in every fourth block below height 60. */
  HOLES,
  /** The upper blocks of the land are mixed, with water, plants and leaves on them. */
  MIXED_LAND,
  /** Caves whose floors, walls and ceilings are mixed, some full of water. */
  MIXED_CAVES,
  /** Solid rock full of low rooms with holes in their walls. */
  ROOMS,
  /** A sea over mixed ground. */
  SEA,
  /** Every block is another one. */
  CONFETTI;

  /** Blocks that features ask for: ground, things they replace, and things that stand in their way. */
  private static final String[] NAMES = ("stone granite diorite andesite deepslate tuff calcite dirt coarse_dirt grass_block podzol mycelium rooted_dirt mud muddy_mangrove_roots moss_block pale_moss_block "
      + "sand red_sand gravel clay sandstone terracotta red_terracotta snow_block powder_snow ice packed_ice blue_ice farmland dirt_path netherrack soul_sand soul_soil basalt blackstone magma_block "
      + "crimson_nylium warped_nylium nether_wart_block end_stone obsidian bedrock sulfur cinnabar oak_log oak_leaves spruce_leaves mossy_cobblestone dripstone_block pointed_dripstone cactus sugar_cane "
      + "bamboo short_grass tall_grass water lava snow vine glow_lichen sculk sculk_vein seagrass kelp kelp_plant oak_slab oak_fence glass azalea lily_pad brown_mushroom leaf_litter oak_stairs barrier").split(" ");
  /** What plants stand on, more often than the rest. */
  private static final String ROOTED = "grass_block dirt podzol sand red_sand mud moss_block pale_moss_block crimson_nylium warped_nylium soul_sand terracotta stone snow_block water water";
  private static BlockState[] mixed;

  private static BlockState[] mixed() {
    if (mixed == null) {
      List<BlockState> all = new ArrayList<>();
      List<String> names = new ArrayList<>(List.of(NAMES));
      for (int i = 0; i < 6; i++) names.addAll(List.of(ROOTED.split(" ")));
      for (String n : names) {
        var id = Identifier.withDefaultNamespace(n);
        if (BuiltInRegistries.BLOCK.containsKey(id)) all.add(BuiltInRegistries.BLOCK.getValue(id).defaultBlockState());
      }
      mixed = all.toArray(BlockState[]::new);
    }
    return mixed;
  }

  private static final BlockState AIR = Blocks.AIR.defaultBlockState(), WATER = Blocks.WATER.defaultBlockState();

  /** Any state of a random block of the list, mostly the usual one. */
  static BlockState some(Random r) {
    var s = mixed()[r.nextInt(mixed().length)];
    if (r.nextInt(4) != 0) return s;
    var all = s.getBlock().getStateDefinition().getPossibleStates();
    return all.get(r.nextInt(all.size()));
  }

  /** Changes the blocks of the middle chunk and 12 more on every side, and makes the height maps that follow blocks anew. */
  void lay(WorldGenRegion region, Random r) {
    if (this == FOUND) return;
    var c = region.getCenter();
    int minY = region.getMinY(), maxY = minY + region.getHeight() - 1;
    int[] cave = new int[4 * 90];
    for (int i = 0; i < cave.length; i += 4) {
      cave[i] = c.getMinBlockX() - 12 + r.nextInt(40);
      cave[i + 1] = minY + 4 + r.nextInt(130);
      cave[i + 2] = c.getMinBlockZ() - 12 + r.nextInt(40);
      cave[i + 3] = 2 + r.nextInt(6);
    }
    for (int x = c.getMinBlockX() - 12; x < c.getMinBlockX() + 28; x++) {
      for (int z = c.getMinBlockZ() - 12; z < c.getMinBlockZ() + 28; z++) {
        int top = region.getHeight(Heightmap.Types.OCEAN_FLOOR, x, z);
        switch (this) {
          case HOLES -> {
            for (int y = minY; y < 60; y++) if (r.nextInt(4) == 0) set(region, x, y, z, r.nextInt(3) == 0 ? AIR : WATER);
          }
          case MIXED_LAND -> {
            for (int y = Math.max(minY, top - 4); y < top; y++) set(region, x, y, z, some(r));
            if (r.nextInt(3) == 0) for (int y = top; y < top + 1 + r.nextInt(3); y++) set(region, x, y, z, r.nextInt(3) == 0 ? WATER : some(r));
          }
          case MIXED_CAVES -> {
            for (int i = 0; i < cave.length; i += 4) {
              int dx = x - cave[i], dz = z - cave[i + 2], size = cave[i + 3];
              for (int dy = -size - 2; dy <= size + 2; dy++) {
                int far = dx * dx + dy * dy + dz * dz, y = cave[i + 1] + dy;
                if (y < minY || far > (size + 2) * (size + 2)) continue;
                if (far <= size * size) set(region, x, y, z, i % 12 == 0 && dy <= 0 ? WATER : AIR);
                else if (r.nextInt(2) == 0) set(region, x, y, z, some(r));
              }
            }
          }
          case ROOMS -> {
            // Rooms of up to 7 x 4 x 7 blocks, nine apart, whose size and holes are drawn from their place.
            int rx = Math.floorDiv(x, 9), rz = Math.floorDiv(z, 9);
            for (int y = minY; y < Math.max(top, 60); y++) {
              int ry = Math.floorDiv(y, 6), dx = x - rx * 9, dy = y - ry * 6, dz = z - rz * 9;
              var room = new Random(rx * 31L + ry * 1009L + rz * 100003L);
              int wide = 3 + room.nextInt(5), deep = 3 + room.nextInt(5), holes = room.nextInt(4);
              boolean open = dy >= 1 && dy <= 4 && dx >= 1 && dz >= 1 && dx <= wide && dz <= deep;
              boolean hole = dy >= 1 && dy <= 2 && (dx == 3 && (holes & 1) != 0 || dz == 2 && (holes & 2) != 0);
              set(region, x, y, z, open || hole ? AIR : r.nextInt(40) == 0 ? some(r) : Blocks.STONE.defaultBlockState());
            }
          }
          case SEA -> {
            for (int y = Math.max(minY, top - 20); y < top; y++) set(region, x, y, z, y < top - 14 - r.nextInt(3) ? r.nextInt(3) == 0 ? some(r) : Blocks.GRAVEL.defaultBlockState() : WATER);
          }
          case CONFETTI -> {
            for (int y = minY; y < Math.min(maxY, top + 6); y++) set(region, x, y, z, r.nextInt(3) == 0 ? AIR : r.nextInt(6) == 0 ? WATER : some(r));
          }
          default -> {}
        }
      }
    }
    prime(region);
  }

  /** Sets a block behind the back of the height maps. */
  static void set(WorldGenRegion region, int x, int y, int z, BlockState s) {
    var chunk = region.getChunk(x >> 4, z >> 4);
    chunk.getSection(chunk.getSectionIndex(y)).setBlockState(x & 15, y & 15, z & 15, s, false);
  }

  static void prime(WorldGenRegion region) {
    var c = region.getCenter();
    for (int dx = -1; dx <= 1; dx++) for (int dz = -1; dz <= 1; dz++) {
      var chunk = region.getChunk(c.x() + dx, c.z() + dz);
      for (var m : Mirror.MAPS) for (int i = 0; i < 256; i++) chunk.getOrCreateHeightmapUnprimed(m).setRawData(chunk, m, new long[chunk.getOrCreateHeightmapUnprimed(m).getRawData().length]);
      Heightmap.primeHeightmaps(chunk, EnumSet.copyOf(List.of(Mirror.MAPS)));
    }
  }
}
