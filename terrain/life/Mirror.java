import java.lang.foreign.*;
import java.util.*;
import net.minecraft.core.SectionPos;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.server.level.WorldGenRegion;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.levelgen.Heightmap;

/** Copies the 3 x 3 chunks around a chunk into a {@link FeatureEngine} and compares them with the game's again. */
final class Mirror {
  static final int EDGE = 3;
  /** The height maps that follow the blocks, in the engine's order. */
  static final Heightmap.Types[] MAPS = {Heightmap.Types.WORLD_SURFACE, Heightmap.Types.OCEAN_FLOOR, Heightmap.Types.MOTION_BLOCKING, Heightmap.Types.MOTION_BLOCKING_NO_LEAVES};
  private static final List<String> MOBS;

  static {
    try {
      MOBS = Facts.roomMobs();
    } catch (Exception e) {
      throw new ExceptionInInitializerError(e);
    }
  }

  private final FeatureEngine engine;
  private final LightTable table;
  private final Arena arena = Arena.ofShared();
  private final MemorySegment frame = arena.allocate(24, 8), blocks, biomes, back, surface, floor, tops;
  private final int minY, ny;
  private final Block[] owner;
  private final short[] ids;
  private final boolean everywhere;
  /** What was to happen later before the copy was made. */
  private Set<String> old = Set.of();
  WorldGenRegion live;
  /** {@code changed}: blocks that are not what they were when the copy was made. */
  long wrong, compared, changed, later, shown;
  /** What somebody else expects of block entities, in the words of {@link #later(WorldGenRegion)}. */
  final Set<String> also = new TreeSet<>();

  /** {@code everywhere}: biomes play no part, all blocks have the first one. */
  Mirror(FeatureEngine engine, LightTable table, net.minecraft.server.level.ServerLevel level, boolean everywhere) {
    this.engine = engine;
    this.table = table;
    this.everywhere = everywhere;
    minY = level.getMinY();
    ny = level.getHeight();
    long cells = 256L * ny * EDGE * EDGE, columns = 256L * EDGE * EDGE;
    blocks = arena.allocate(2 * cells, 64);
    back = arena.allocate(2 * cells, 64);
    biomes = arena.allocate(cells, 64);
    surface = arena.allocate(2 * columns, 64);
    floor = arena.allocate(2 * columns, 64);
    tops = arena.allocate(2 * columns * MAPS.length, 64);
    ids = new short[256 * ny];
    owner = new Block[table.number.length];
    for (var s : Block.BLOCK_STATE_REGISTRY) owner[table.number(s)] = s.getBlock();
  }

  void load(WorldGenRegion region) throws Throwable {
    live = region;
    var c = region.getCenter();
    MemorySegment.copy(new int[] {c.x() - 1, c.z() - 1, EDGE, EDGE, minY, ny}, 0, frame, ValueLayout.JAVA_INT, 0, 6);
    for (int i = 0; i < EDGE * EDGE; i++) {
      var chunk = region.getChunk(c.x() - 1 + i / EDGE, c.z() - 1 + i % EDGE);
      Rig.blocks(chunk, ids);
      long first = (long) i * ids.length;
      for (int k = 0; k < ids.length; k++) blocks.setAtIndex(ValueLayout.JAVA_SHORT, first + k, table.number[ids[k] & 0xffff]);
      for (int k = 0; k < 256; k++) {
        surface.setAtIndex(ValueLayout.JAVA_SHORT, i * 256L + k, (short) (chunk.getHeight(Heightmap.Types.WORLD_SURFACE_WG, k / 16, k % 16) + 1));
        floor.setAtIndex(ValueLayout.JAVA_SHORT, i * 256L + k, (short) (chunk.getHeight(Heightmap.Types.OCEAN_FLOOR_WG, k / 16, k % 16) + 1));
      }
      if (everywhere) continue;
      for (int k = 0; k < ids.length; k++) biomes.set(ValueLayout.JAVA_BYTE, first + k, (byte) (int) engine.biomes.get(chunk.getBiome(k / ny / 16, minY + k % ny, k / ny % 16)));
    }
    engine.load(frame, blocks, surface, floor, biomes);
    old = later(region);
  }

  /** Fluids and blocks to update in the order of the game, chunk by chunk, and blocks to look at once the chunk is finished. */
  private static Set<String> later(WorldGenRegion region) {
    Set<String> all = new LinkedHashSet<>(), looks = new TreeSet<>();
    var c = region.getCenter();
    for (int i = 0; i < EDGE * EDGE; i++) {
      var chunk = region.getChunk(c.x() - 1 + i / EDGE, c.z() - 1 + i % EDGE);
      var ticks = chunk.getTicksForSerialization(0);
      for (var t : ticks.fluids()) all.add(t.pos().toShortString() + " " + BuiltInRegistries.FLUID.getKey(t.type()) + " after " + t.delay());
      for (var t : ticks.blocks()) all.add(t.pos().toShortString() + " " + BuiltInRegistries.BLOCK.getKey(t.type()) + " after " + t.delay());
      for (var at : chunk.getBlockEntitiesPos()) {
        String more = extra(chunk.getBlockEntityNbtForSaving(at, region.registryAccess()));
        if (!more.isEmpty()) looks.add(at.toShortString() + more);
      }
      var marks = chunk.getPostProcessing();
      for (int s = 0; s < marks.length; s++) {
        if (marks[s] == null) continue;
        for (short at : marks[s]) looks.add(net.minecraft.world.level.chunk.ProtoChunk.unpackOffsetCoordinates(at, chunk.getSectionYFromSectionIndex(s), chunk.getPos()).toShortString() + " look");
      }
    }
    all.addAll(looks);
    return all;
  }

  /** The same for the engine. */
  private Set<String> later() throws Throwable {
    int[] t = engine.later();
    Set<String> looks = new TreeSet<>();
    // Every chunk has a list of fluids and one of blocks.
    List<List<String>> lists = new ArrayList<>();
    for (int i = 0; i < 2 * EDGE * EDGE; i++) lists.add(new ArrayList<>());
    var c = live.getCenter();
    for (int i = 0; i < t.length; i += 5) {
      String at = t[i] + ", " + t[i + 1] + ", " + t[i + 2];
      if (t[i + 3] < 0) {
        looks.add(at + " look");
        continue;
      }
      boolean fluid = t[i + 4] == 1;
      var state = states()[t[i + 3]];
      String what = fluid ? BuiltInRegistries.FLUID.getKey(state.getFluidState().getType()).toString() : BuiltInRegistries.BLOCK.getKey(owner[t[i + 3]]).toString();
      lists.get((((t[i] >> 4) - c.x() + 1) * EDGE + (t[i + 2] >> 4) - c.z() + 1) * 2 + (fluid ? 0 : 1)).add(at + " " + what + " after 0");
    }
    looks.addAll(also);
    also.clear();
    int[] e = engine.extras();
    for (int i = 0; i < e.length; i += 9) if (e[i] != 1) looks.add(extra(e, i));
    Set<String> all = new LinkedHashSet<>();
    lists.forEach(all::addAll);
    all.addAll(looks);
    return all;
  }

  /** The state with a number of the engine. */
  net.minecraft.world.level.block.state.BlockState state(int number) {
    return states()[number];
  }

  /** What a block entity is more than its block, or nothing. */
  static String extra(net.minecraft.nbt.CompoundTag tag) {
    if (tag == null) return "";
    if (tag.getStringOr("LootTable", "").equals("minecraft:chests/simple_dungeon")) return " loot " + tag.getLongOr("LootTableSeed", 0);
    String mob = tag.getCompoundOrEmpty("SpawnData").getCompoundOrEmpty("entity").getStringOr("id", "");
    if (!mob.isEmpty()) return " spawns " + mob;
    var bees = tag.getListOrEmpty("bees");
    if (!bees.isEmpty()) return " bees " + bees.compoundStream().map(b -> b.getIntOr("ticks_in_hive", -1)).toList();
    return tag.getStringOr("id", "").equals("minecraft:end_gateway") ? " leads to " + tag.get("exit_portal") + " " + tag.getBooleanOr("ExactTeleport", false) : "";
  }

  /** The same for a block entity from {@link FeatureEngine#extras}, with its place. */
  static String extra(int[] t, int i) {
    String at = t[i + 1] + ", " + t[i + 2] + ", " + t[i + 3];
    return at + switch (t[i]) {
      case 2 -> " leads to " + ((t[i + 7] & 1) == 0 ? "null" : "[I;" + t[i + 4] + "," + t[i + 5] + "," + t[i + 6] + "]") + " " + ((t[i + 7] & 2) != 0);
      case 3 -> " loot " + (t[i + 4] & 0xffffffffL | (long) t[i + 5] << 32);
      case 4 -> " spawns " + MOBS.get(t[i + 4]);
      case 5 -> " bees " + java.util.stream.IntStream.range(0, t[i + 4] & 3).mapToObj(b -> t[i + 4] >>> 2 + 10 * b & 1023).toList();
      default -> throw new IllegalStateException("no block entity of kind " + t[i]);
    };
  }

  private net.minecraft.world.level.block.state.BlockState[] states;

  private net.minecraft.world.level.block.state.BlockState[] states() {
    if (states == null) {
      states = new net.minecraft.world.level.block.state.BlockState[owner.length];
      for (var s : Block.BLOCK_STATE_REGISTRY) states[table.number(s)] = s;
    }
    return states;
  }

  /** Compares blocks, height maps and what is to happen later, and forgets the copy. {@code since} is told with a difference. */
  boolean compare(Object since) throws Throwable {
    var c = live.getCenter();
    long before = wrong;
    engine.take(back, tops);
    for (int i = 0; i < EDGE * EDGE; i++) {
      var chunk = live.getChunk(c.x() - 1 + i / EDGE, c.z() - 1 + i % EDGE);
      Rig.blocks(chunk, ids);
      long first = (long) i * ids.length;
      for (int k = 0; k < ids.length; k++) {
        short want = table.number[ids[k] & 0xffff], got = back.getAtIndex(ValueLayout.JAVA_SHORT, first + k);
        if (want != blocks.getAtIndex(ValueLayout.JAVA_SHORT, first + k)) changed++;
        if (want == got) continue;
        wrong++;
        if (shown++ < 20) {
          System.out.printf("  %d %d %d: game %s, engine %s, on %s; since the copy: %s%n", chunk.getPos().getMinBlockX() + k / ny / 16, minY + k % ny, chunk.getPos().getMinBlockZ() + k / ny % 16, Block.stateById(ids[k] & 0xffff), states()[got & 0xffff],
              k % ny == 0 ? "nothing" : Block.stateById(ids[k - 1] & 0xffff), since);
        }
      }
      compared += ids.length;
      for (int m = 0; m < MAPS.length; m++) {
        for (int k = 0; k < 256; k++) {
          int want = chunk.getHeight(MAPS[m], k / 16, k % 16) + 1, got = tops.getAtIndex(ValueLayout.JAVA_SHORT, (m * 9L + i) * 256 + k);
          if (want == got) continue;
          wrong++;
          if (shown++ < 20) System.out.printf("  %s of column %d %d: game %d, engine %d; since the copy: %s%n", MAPS[m], chunk.getPos().getMinBlockX() + k / 16, chunk.getPos().getMinBlockZ() + k % 16, want, got, since);
        }
      }
    }
    Set<String> all = later(live), want = new LinkedHashSet<>(all), got = later();
    want.removeAll(old);
    got.removeAll(old);
    old = all;
    later += want.size();
    if (!want.equals(got)) {
      wrong++;
      if (shown++ < 20) {
        var more = new TreeSet<>(got);
        more.removeAll(want);
        want.removeAll(got);
        System.out.printf("  chunk %s: only the game wants later %s, only the engine %s; since the copy: %s%n", c, few(want), few(more), since);
      }
    } else if (!List.copyOf(want).equals(List.copyOf(got))) {
      wrong++;
      if (shown++ < 20) System.out.printf("  chunk %s: later updates in another order; since the copy: %s%n", c, since);
    }
    live = null;
    return wrong == before;
  }

  private static List<String> few(Set<String> all) {
    return all.stream().limit(6).toList();
  }
}
