import java.nio.file.*;
import java.util.*;
import net.minecraft.core.*;
import net.minecraft.core.registries.*;
import net.minecraft.server.level.*;
import net.minecraft.world.level.*;
import net.minecraft.world.level.block.*;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.levelgen.*;
import net.minecraft.world.level.levelgen.feature.*;
import net.minecraft.world.level.levelgen.placement.*;

/**
 * Lets the game and the engine grow every tree, fallen tree and huge mushroom of the data pack, side by side, on
 * ground of many kinds. After each try all blocks, height maps, scheduled updates and marks must be equal.
 *
 *   TreeProof LIBRARY TREES SEED [NAME]   in the working directory; TREES of each kind must stand on each ground
 *
 * Several trees grow from one stream of random numbers, so a draw too many or too few moves the next one.
 */
public final class TreeProof {
  /** What the trees stand on, and what stands in their way. */
  private enum Land {FLAT, STEEP, CROWDED, HALF_BLOCKED, WET, ODD}

  private static final int TRIES = 6;

  /** Blocks with a rule for their neighbours that a tree may touch in a world made by the game. */
  private static final String[] BESIDE = ("short_grass tall_grass large_fern fern poppy dandelion lilac snow vine glow_lichen leaf_litter moss_carpet pale_moss_carpet pale_hanging_moss sugar_cane cactus sweet_berry_bush "
      + "brown_mushroom red_mushroom brown_mushroom_block red_mushroom_block mushroom_stem sand gravel water lava grass_block podzol mycelium oak_leaves birch_leaves spruce_leaves azalea hanging_roots spore_blossom "
      + "big_dripleaf big_dripleaf_stem small_dripleaf mangrove_propagule mangrove_roots cocoa shelf_mushroom bee_nest creaking_heart seagrass tall_seagrass sea_pickle bush firefly_bush dead_bush wildflowers pink_petals "
      + "sunflower rose_bush peony oak_sapling bamboo_sapling oak_fence spruce_fence iron_bars oak_door oak_slab oak_trapdoor torch wall_torch ladder oak_sign oak_wall_sign white_bed chest campfire white_carpet dirt_path "
      + "farmland wheat pumpkin hay_block oak_log dirt stone oak_stairs oak_fence_gate lantern cobblestone_wall kelp kelp_plant cave_vines cave_vines_plant weeping_vines weeping_vines_plant twisting_vines "
      + "twisting_vines_plant bamboo magma_block soul_sand amethyst_cluster tube_coral_fan candle").split(" ");
  /** Not static: the game must be started first. */
  private final Block[] SOIL = {Blocks.GRASS_BLOCK, Blocks.GRASS_BLOCK, Blocks.DIRT, Blocks.PODZOL, Blocks.MUD, Blocks.MOSS_BLOCK, Blocks.PALE_MOSS_BLOCK, Blocks.SAND, Blocks.COARSE_DIRT, Blocks.MYCELIUM, Blocks.STONE, Blocks.MANGROVE_ROOTS, Blocks.MUDDY_MANGROVE_ROOTS, Blocks.CLAY};

  private final Random r;
  private final List<BlockState> beside = new ArrayList<>();

  private TreeProof(long seed) {
    r = new Random(seed);
    for (String n : BESIDE) beside.addAll(block(n).getStateDefinition().getPossibleStates());
  }

  private static Block block(String name) {
    var id = net.minecraft.resources.Identifier.withDefaultNamespace(name);
    if (!BuiltInRegistries.BLOCK.containsKey(id)) throw new IllegalStateException("no block " + name);
    return BuiltInRegistries.BLOCK.getValue(id);
  }

  private BlockState some() {
    // Blocks with few states count as much as those with many.
    var all = block(BESIDE[r.nextInt(BESIDE.length)]).getStateDefinition().getPossibleStates();
    return all.get(r.nextInt(all.size()));
  }

  /** Makes the land of the middle chunk and 14 blocks on every side of it. */
  private void lay(WorldGenRegion region, Land land) {
    var c = region.getCenter();
    var air = Blocks.AIR.defaultBlockState();
    var water = Blocks.WATER.defaultBlockState();
    int base = 80 + r.nextInt(20), slopeX = r.nextInt(5) - 2, slopeZ = r.nextInt(5) - 2;
    var soil = SOIL[r.nextInt(SOIL.length)].defaultBlockState();
    for (int x = c.getMinBlockX() - 14; x < c.getMinBlockX() + 30; x++) {
      for (int z = c.getMinBlockZ() - 14; z < c.getMinBlockZ() + 30; z++) {
        int dx = x - c.getMinBlockX(), dz = z - c.getMinBlockZ();
        int top = base + switch (land) {
          case FLAT, WET -> 0;
          case STEEP -> (dx * slopeX + dz * slopeZ) / 2 + r.nextInt(2);
          case CROWDED, HALF_BLOCKED, ODD -> r.nextInt(8) == 0 ? 1 : 0;
        };
        for (int y = 50; y < base + 60; y++) {
          BlockState s = y < top - 3 ? Blocks.STONE.defaultBlockState() : y < top ? Blocks.DIRT.defaultBlockState() : y == top ? (land == Land.FLAT ? soil : SOIL[r.nextInt(SOIL.length)].defaultBlockState()) : air;
          int up = y - top;
          if (up > 0) {
            switch (land) {
              case FLAT -> {}
              case STEEP -> { if (up == 1 && r.nextInt(4) == 0) s = Blocks.SNOW.defaultBlockState(); }
              case CROWDED -> { if (up < 3 && r.nextInt(3) == 0 || up < 40 && r.nextInt(60) == 0) s = plant(up); }
              case HALF_BLOCKED -> { if (up < 40 && r.nextInt(up < 6 ? 80 : 14) == 0) s = switch (r.nextInt(6)) { case 0 -> Blocks.STONE.defaultBlockState(); case 1 -> leaf(); case 2 -> Blocks.OAK_LOG.defaultBlockState(); case 3 -> water; case 4 -> Blocks.CAVE_AIR.defaultBlockState(); default -> plant(up); }; }
              case WET -> { if (up < 4 || up < 40 && r.nextInt(12) == 0) s = water; }
              case ODD -> { if (up < 40 && r.nextInt(up < 6 ? 30 : 10) == 0) s = some(); }
            }
          }
          Soil.set(region, x, y, z, s);
        }
      }
    }
    Soil.prime(region);
  }

  private BlockState leaf() {
    var all = Blocks.OAK_LEAVES.getStateDefinition().getPossibleStates();
    return all.get(r.nextInt(all.size()));
  }

  /** What grows in a forest, near the ground or higher. */
  private BlockState plant(int up) {
    return switch (r.nextInt(up < 3 ? 12 : 5)) {
      case 0, 1 -> leaf();
      case 2 -> { var all = Blocks.VINE.getStateDefinition().getPossibleStates(); yield all.get(r.nextInt(all.size())); }
      case 3 -> Blocks.OAK_LOG.defaultBlockState();
      case 4 -> Blocks.PALE_HANGING_MOSS.defaultBlockState();
      case 5 -> Blocks.SHORT_GRASS.defaultBlockState();
      case 6 -> Blocks.FERN.defaultBlockState();
      case 7 -> Blocks.LEAF_LITTER.defaultBlockState();
      case 8 -> Blocks.SNOW.defaultBlockState();
      case 9 -> Blocks.POPPY.defaultBlockState();
      case 10 -> Blocks.TALL_GRASS.defaultBlockState();
      default -> Blocks.MOSS_CARPET.defaultBlockState();
    };
  }

  /** Notes whether a block or its fluid wants an update. */
  private static final class Wishes implements ScheduledTickAccess {
    int seen;

    @Override
    public <T> net.minecraft.world.ticks.ScheduledTick<T> createTick(BlockPos pos, T type, int delay, net.minecraft.world.ticks.TickPriority priority) {
      seen |= type instanceof Block ? 0x10000 : 0x20000;
      return null;
    }

    @Override
    public <T> net.minecraft.world.ticks.ScheduledTick<T> createTick(BlockPos pos, T type, int delay) {
      return createTick(pos, type, delay, null);
    }

    @Override
    public net.minecraft.world.ticks.LevelTickAccess<Block> getBlockTicks() {
      return net.minecraft.world.ticks.BlackholeTickAccess.emptyLevelList();
    }

    @Override
    public net.minecraft.world.ticks.LevelTickAccess<net.minecraft.world.level.material.Fluid> getFluidTicks() {
      return net.minecraft.world.ticks.BlackholeTickAccess.emptyLevelList();
    }
  }

  /** Asks the game and the engine what blocks that a tree may touch become when a neighbour changes, among random blocks. */
  private long neighbours(FeatureEngine engine, Mirror mirror, LightTable table, Replay replay, ChunkPos p, int worlds) throws Throwable {
    long asked = 0, changed = 0, wishes = 0, unknown = 0, wrong = 0;
    Set<String> strange = new TreeSet<>();
    BlockState[] common = {Blocks.STONE.defaultBlockState(), Blocks.DIRT.defaultBlockState(), Blocks.GRASS_BLOCK.defaultBlockState(), Blocks.OAK_LOG.defaultBlockState(), Blocks.WATER.defaultBlockState(), leaf()};
    try (var arena = java.lang.foreign.Arena.ofConfined()) {
      for (int world = 0; world < worlds; world++) {
        var region = replay.region(p);
        int minY = region.getMinY(), high = region.getHeight() - 2, n = 46 * 46 * high;
        for (int x = 0; x < 48; x++) for (int z = 0; z < 48; z++) for (int y = 0; y < high + 2; y++) {
          int w = r.nextInt(10);
          Soil.set(region, p.getMinBlockX() - 16 + x, minY + y, p.getMinBlockZ() - 16 + z, w < 3 ? Blocks.AIR.defaultBlockState() : w < 6 ? common[r.nextInt(common.length)] : some());
        }
        Soil.prime(region);
        mirror.load(region);
        var at = arena.allocate(16L * n, 4);
        var out = arena.allocate(4L * n, 4);
        for (int i = 0; i < n; i++) {
          int[] q = {p.getMinBlockX() - 15 + i / high / 46, minY + 1 + i % high, p.getMinBlockZ() - 15 + i / high % 46, r.nextInt(6)};
          for (int k = 0; k < 4; k++) at.setAtIndex(java.lang.foreign.ValueLayout.JAVA_INT, 4L * i + k, q[k]);
        }
        engine.answers(p.x(), p.z(), at, out);
        for (int i = 0; i < n; i++) {
          var pos = new BlockPos(at.getAtIndex(java.lang.foreign.ValueLayout.JAVA_INT, 4L * i), at.getAtIndex(java.lang.foreign.ValueLayout.JAVA_INT, 4L * i + 1), at.getAtIndex(java.lang.foreign.ValueLayout.JAVA_INT, 4L * i + 2));
          var side = Direction.values()[at.getAtIndex(java.lang.foreign.ValueLayout.JAVA_INT, 4L * i + 3)];
          var state = region.getBlockState(pos);
          int got = out.getAtIndex(java.lang.foreign.ValueLayout.JAVA_INT, i);
          if (got < 0) {
            unknown++;
            strange.add(BuiltInRegistries.BLOCK.getKey(state.getBlock()).getPath());
            continue;
          }
          var wish = new Wishes();
          var other = region.getBlockState(pos.relative(side));
          var now = state.updateShape(region, wish, pos, side, pos.relative(side), other, region.getRandom());
          asked++;
          if (now != state) changed++;
          if (wish.seen != 0) wishes++;
          if ((table.number(now) & 0xffff | wish.seen) == got) continue;
          if (wrong++ < 20) System.out.printf("  %s, %s %s: game %s and %x, engine number %d and %x%n", state, side, other, now, wish.seen, got & 0xffff, got & 0x30000);
        }
      }
    }
    System.out.printf("NEIGHBOURS %d answers, %d changes and %d wishes, %d of blocks without a rule %s, %d wrong%n", asked, changed, wishes, unknown, strange, wrong);
    return wrong;
  }

  public static void main(String[] a) throws Throwable {
    Thread.currentThread().setUncaughtExceptionHandler((t, e) -> {
      e.printStackTrace();
      Runtime.getRuntime().halt(1);
    });
    int wanted = Integer.parseInt(a[1]);
    var rig = new Rig(Path.of("").toAbsolutePath(), Long.parseLong(a[2]), 27000 + (int) (ProcessHandle.current().pid() % 5000));
    var table = new LightTable();
    var level = rig.level("overworld");
    List<String> names = new ArrayList<>();
    List<Feature> features = new ArrayList<>();
    List<PlacedFeature> placed = new ArrayList<>();
    var steps = List.<PlacementModifier>of(CountPlacement.of(TRIES), InSquarePlacement.spread(), HeightmapPlacement.onHeightmap(Heightmap.Types.OCEAN_FLOOR));
    level.registryAccess().lookupOrThrow(Registries.FEATURE).listElements().forEach(e -> {
      var f = e.value();
      if (!(f instanceof TreeFeature || f instanceof FallenTreeFeature || f instanceof AbstractHugeMushroomFeature)) return;
      String name = e.key().identifier().getPath();
      if (a.length > 3 && !name.matches(a[3])) return;
      names.add(name);
      features.add(f);
      placed.add(new PlacedFeature(e, steps));
    });
    var engine = new FeatureEngine(Path.of(a[0]).toAbsolutePath(), table, level, placed, List.of());
    var mirror = new Mirror(engine, table, level, true);
    var chunks = Rig.square(7300, 7300, 6);
    var replay = new Replay(rig, level, chunks);
    var generator = level.getChunkSource().getGenerator();
    var proof = new TreeProof(Long.parseLong(a[2]));
    long trees = 0, wrong = proof.neighbours(engine, mirror, table, replay, chunks.getFirst(), 4), strayed = 0, runs = 0, nativeNanos = 0, gameNanos = 0;
    var perLand = new long[Land.values().length][3];
    int next = 0;
    for (int i = 0; i < placed.size(); i++) {
      String why = engine.refusal(0, i);
      if (!why.isEmpty()) {
        System.out.printf("TREES %s is refused: %s%n", names.get(i), why);
        wrong++;
        continue;
      }
      long before = mirror.wrong, stood = 0, nanos = 0;
      var least = new int[Land.values().length];
      for (var land : Land.values()) {
        int got = 0, tried = 0;
        // Some kinds hardly ever find room on some ground.
        for (; got < wanted && tried < 4 * wanted / TRIES + 4; tried++) {
          var p = chunks.get(next++ % chunks.size());
          var region = replay.region(p);
          proof.lay(region, land);
          mirror.load(region);
          long t = System.nanoTime();
          boolean sure = engine.place(0, i, p.x(), p.z(), Double.NaN);
          nanos += System.nanoTime() - t;
          var random = new WorldgenRandom(new XoroshiroRandomSource(0));
          random.setFeatureSeed(random.setDecorationSeed(level.getSeed(), p.getMinBlockX(), p.getMinBlockZ()), i, 0);
          t = System.nanoTime();
          for (int k = 0; k < TRIES; k++) {
            int x = p.getMinBlockX() + random.nextInt(16), z = p.getMinBlockZ() + random.nextInt(16);
            int y = region.getHeight(Heightmap.Types.OCEAN_FLOOR, x, z);
            if (y > level.getMinY() && features.get(i).place(region, generator, random, new BlockPos(x, y, z))) got++;
          }
          gameNanos += System.nanoTime() - t;
          runs++;
          perLand[land.ordinal()][1]++;
          if (!sure) {
            strayed++;
            // Only odd ground has blocks without a rule.
            if (land != Land.ODD) System.out.printf("  %s on %s: the engine gave up%n", names.get(i), land);
            perLand[land.ordinal()][2]++;
            continue;
          }
          mirror.compare(names.get(i) + " on " + land);
        }
        stood += got;
        least[land.ordinal()] = got;
        perLand[land.ordinal()][0] += got;
      }
      nativeNanos += nanos;
      trees += stood;
      wrong += mirror.wrong - before;
      System.out.printf("TREES %-32s %5d stood %s, %d wrong, %.1f us for %d tries%n", names.get(i), stood, Arrays.toString(least), mirror.wrong - before, nanos / 1e3 / Math.max(1, stood), TRIES);
    }
    for (var land : Land.values()) System.out.printf("TREES on %s: %d stood in %d runs, %d strayed%n", land, perLand[land.ordinal()][0], perLand[land.ordinal()][1], perLand[land.ordinal()][2]);
    System.out.printf("TREES %d kinds, %d trees in %d runs, %d updates, marks and nests compared, %d runs met a block without a rule, %d wrong; engine %.1f us, game %.1f us per tree%n",
        placed.size(), trees, runs, mirror.later, strayed, wrong, nativeNanos / 1e3 / Math.max(1, trees), gameNanos / 1e3 / Math.max(1, trees));
    System.out.flush();
    Runtime.getRuntime().halt(wrong == 0 ? 0 : 1);
  }
}
