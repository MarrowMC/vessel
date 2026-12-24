import java.lang.foreign.*;
import java.nio.file.Path;
import java.util.*;
import net.minecraft.core.BlockPos;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.server.level.WorldGenRegion;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.block.*;
import net.minecraft.world.level.block.state.BlockState;

/**
 * Asks the game and the engine whether each plant can live: on every block state of the game, under every one and
 * beside every one, in air and in water, and among random blocks.
 */
final class PlantProof {
  /** Plants whose rule the engine must know. Everything else may be refused. */
  static final Set<String> NEEDED = Set.of("oak_sapling", "acacia_sapling", "mangrove_propagule", "cactus", "sugar_cane", "firefly_bush", "sweet_berry_bush", "brown_mushroom", "red_mushroom", "bush", "tube_coral",
      "tube_coral_fan", "tube_coral_wall_fan", "crimson_roots", "warped_roots", "crimson_fungus", "warped_fungus", "nether_sprouts", "dead_bush", "short_dry_grass", "tall_dry_grass", "small_dripleaf", "big_dripleaf", "pink_petals",
      "wildflowers", "poppy", "closed_eyeblossom", "lilac", "lily_of_the_valley", "short_grass", "fern", "ice_crystal", "large_fern", "leaf_litter", "azalea", "flowering_azalea", "moss_carpet", "pale_moss_carpet", "tall_grass", "fire",
      "soul_fire", "red_shrub", "sea_pickle", "tall_seagrass", "seagrass", "snow", "spore_blossom", "sunflower", "lily_pad", "bamboo", "hanging_roots", "pale_hanging_moss", "cocoa");
  private static final int GAP = 3;

  /** Up to eight different states of each block that has a rule. */
  private static List<BlockState> plants() {
    List<BlockState> all = new ArrayList<>();
    for (Block b : BuiltInRegistries.BLOCK) {
      if (!Asked.asksForGround(b)) continue;
      var states = new ArrayList<>(b.getStateDefinition().getPossibleStates());
      Collections.shuffle(states, new Random(5));
      all.add(b.defaultBlockState());
      for (var s : states.subList(0, Math.min(8, states.size()))) if (s != b.defaultBlockState()) all.add(s);
    }
    return all;
  }

  static long run(Rig rig, Path library, LightTable table) throws Throwable {
    var level = rig.level("overworld");
    var plants = plants();
    var engine = new FeatureEngine(library, table, level, List.of(), plants);
    var mirror = new Mirror(engine, table, level, true);
    var center = new ChunkPos(7100, 7100);
    var replay = new Replay(rig, level, List.of(center));
    var known = new boolean[plants.size()];
    Set<String> blocks = new TreeSet<>(), refused = new TreeSet<>();
    Map<String, Integer> told = new HashMap<>();
    long asked = 0, unsure = 0, wrong = 0, yes = 0, shown = 0;
    int minY = level.getMinY(), maxY = minY + level.getHeight() - 1;
    var r = new Random(4);
    // Every state below, above and at one side of the plant, in air and in water; then random blocks.
    int[][] sides = {{0, -1, 0}, {0, 1, 0}, {0, 0, -1}, {1, 0, 0}, {0, 0, 1}, {-1, 0, 0}, {0, 0, 0}};
    // There are more states than places in one world, so each of these takes two.
    int worlds = 4 * sides.length + 2;
    int total = Block.BLOCK_STATE_REGISTRY.size();
    try (Arena arena = Arena.ofConfined()) {
      for (int world = 0; world < worlds; world++) {
        WorldGenRegion region = replay.region(center);
        var fill = world % 2 == 0 ? Blocks.AIR.defaultBlockState() : Blocks.WATER.defaultBlockState();
        boolean random = world >= 4 * sides.length;
        List<int[]> places = new ArrayList<>();
        int next = (world >> 1 & 1) * total / 2;
        for (int x = center.getMinBlockX() - 16; x < center.getMinBlockX() + 32; x++) {
          for (int z = center.getMinBlockZ() - 16; z < center.getMinBlockZ() + 32; z++) {
            for (int y = minY; y <= maxY; y++) {
              Soil.set(region, x, y, z, !random ? fill : world % 2 == 0 ? Block.stateById(r.nextInt(total)) : Soil.some(r));
            }
          }
        }
        for (int x = center.getMinBlockX() - 15; x < center.getMinBlockX() + 31; x += GAP) {
          for (int z = center.getMinBlockZ() - 15; z < center.getMinBlockZ() + 31; z += GAP) {
            for (int y = minY + 1; y < maxY; y += GAP) {
              places.add(new int[] {x, y, z});
              if (random) continue;
              int[] at = sides[world / 4];
              Soil.set(region, x + at[0], y + at[1], z + at[2], Block.stateById(next++));
              if (next == total) next = 0;
              // Something to stand on, so that what is beside and above decides.
              if (at[1] != -1) Soil.set(region, x, y - 1, z, Soil.some(r));
            }
          }
        }
        if (!random && 2 * places.size() < total) throw new IllegalStateException("only " + places.size() + " places for " + total + " states");
        Soil.prime(region);
        mirror.load(region);
        int n = places.size();
        var at = arena.allocate(12L * n, 4);
        var out = arena.allocate(n);
        for (int i = 0; i < n; i++) for (int k = 0; k < 3; k++) at.setAtIndex(ValueLayout.JAVA_INT, 3L * i + k, places.get(i)[k]);
        for (int p = 0; p < plants.size(); p++) {
          var plant = plants.get(p);
          String name = BuiltInRegistries.BLOCK.getKey(plant.getBlock()).getPath();
          if (!engine.survives(p, center.x(), center.z(), at, out)) {
            refused.add(name);
            continue;
          }
          known[p] = true;
          blocks.add(name);
          for (int i = 0; i < n; i++) {
            int[] c = places.get(i);
            var pos = new BlockPos(c[0], c[1], c[2]);
            boolean want = plant.canSurvive(region, pos), got = out.get(ValueLayout.JAVA_BYTE, i) == 1;
            if (out.get(ValueLayout.JAVA_BYTE, i) == 2) {
              unsure++;
              continue;
            }
            asked++;
            if (want) yes++;
            if (want == got) continue;
            wrong++;
            if (told.merge(name, 1, Integer::sum) <= 2 && shown++ < 60) System.out.printf("  %s: game %s, engine %s; below %s, here %s, above %s%n", plant, want, got, region.getBlockState(pos.below()), region.getBlockState(pos), region.getBlockState(pos.above()));
          }
        }
      }
    }
    refused.removeAll(blocks);
    var missing = new TreeSet<>(NEEDED);
    for (int p = 0; p < plants.size(); p++) if (known[p] && plants.get(p) == plants.get(p).getBlock().defaultBlockState()) missing.remove(BuiltInRegistries.BLOCK.getKey(plants.get(p).getBlock()).getPath());
    System.out.printf("PLANTS %d states of %d blocks asked %d times where they live, %d times yes, %d times not sure, %d wrong; needed but refused %s; other blocks refused: %d%n",
        java.util.stream.IntStream.range(0, known.length).filter(i -> known[i]).count(), blocks.size(), asked, yes, unsure, wrong, missing, refused.size());
    return wrong + missing.size();
  }
}
