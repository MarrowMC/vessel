import java.io.IOException;
import java.lang.foreign.*;
import java.lang.invoke.MethodHandle;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.channels.FileChannel;
import java.nio.file.*;
import java.util.*;

import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.tags.BlockTags;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.FallingBlock;
import net.minecraft.world.level.block.LiquidBlock;
import net.minecraft.world.level.block.state.BlockBehaviour;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.material.FlowingFluid;

/**
 * DEMONSTRATION ONLY. Lets the engine ({@code src/settle.blood}) shorten the lists of fluids the game must look at, and
 * checks on the live world that the ones left out would have done nothing.
 */
final class Settle {
  private static final AddressLayout P = ValueLayout.ADDRESS;
  private static final ValueLayout.OfLong J = ValueLayout.JAVA_LONG;

  /** What a state is to a fluid. The numbers are those of {@code settle.blood}. */
  private static byte mark(BlockState s) {
    if (s == Blocks.WATER.defaultBlockState()) return 2;
    if (s == Blocks.LAVA.defaultBlockState()) return 4;
    boolean bubbles = s.is(Blocks.BUBBLE_COLUMN) || s.is(BlockTags.ENABLES_BUBBLE_COLUMN_PUSH_UP) || s.is(BlockTags.ENABLES_BUBBLE_COLUMN_DRAG_DOWN);
    Class<?> answers = whoAnswers(s.getBlock());
    boolean still = answers == BlockBehaviour.class && !FlowingFluid.canHoldAnyFluid(s);
    // Sand plans its fall for later. Until then it is a wall, and when it falls it tells its neighbours.
    boolean wall = still || answers == FallingBlock.class && !FlowingFluid.canHoldAnyFluid(s);
    return (byte) ((wall ? 1 : 0) | (bubbles ? 8 : 0) | (still ? 16 : 0));
  }

  /** The class that says what a block does when something beside it changes. In {@code BlockBehaviour} it is nothing. */
  private static Class<?> whoAnswers(Block block) {
    Class<?> c = block.getClass();
    while (Arrays.stream(c.getDeclaredMethods()).noneMatch(m -> m.getName().equals("updateShape"))) c = c.getSuperclass();
    return c;
  }

  static byte[] marks() {
    byte[] all = new byte[Block.BLOCK_STATE_REGISTRY.size()];
    for (int i = 0; i < all.length; i++) all[i] = mark(Block.BLOCK_STATE_REGISTRY.byId(i));
    return all;
  }

  /** Writes the region again with shorter lists. */
  static void shorten(Path library, Path from, Path to, int sections) throws Throwable {
    Region region = new Region(from);
    int chunks = region.sizeX * region.sizeZ;
    try (Arena arena = Arena.ofConfined()) {
      MethodHandle sift = Linker.nativeLinker().downcallHandle(SymbolLookup.libraryLookup(library, arena).findOrThrow("vessel_terrain_sift"),
          FunctionDescriptor.of(J, P, J, P, J, P, J, P, J, P, J));
      MemorySegment blocks = arena.allocate(chunks * sections * 8192L, 64), counts = arena.allocate(chunks * sections * 4L, 8);
      long[] lists = new long[chunks], ends = new long[chunks];
      List<short[]> places = new ArrayList<>();
      // The engine's order: z before x.
      for (int c = 0; c < chunks; c++) {
        Region.Reader in = region.chunk(region.minX + c / region.sizeZ, region.minZ + c % region.sizeZ);
        in.skip(8 + 5 * 37 * 8);
        MemorySegment[] mine = {blocks.asSlice(c * sections * 8192L, sections * 8192L), null};
        for (int s = 0; s < sections; s++) in.section(mine, s, sections);
        in.light(sections + 2);
        in.light(sections + 2);
        lists[c] = in.position();
        int all = 0;
        for (int s = 0; s < sections; s++) {
          int n = in.integer();
          counts.setAtIndex(ValueLayout.JAVA_INT, (long) c * sections + s, n);
          all += n;
        }
        places.add(in.shorts(all));
        in.align();
        ends[c] = in.position();
      }
      long before = places.stream().mapToLong(p -> p.length).sum(), at = 0;
      MemorySegment every = arena.allocate(before * 2 + 8, 8);
      for (short[] p : places) {
        MemorySegment.copy(p, 0, every, ValueLayout.JAVA_SHORT, at, p.length);
        at += p.length * 2L;
      }
      byte[] marks = marks();
      long start = System.nanoTime();
      long left = (long) sift.invokeExact(arena.allocateFrom(ValueLayout.JAVA_BYTE, marks), (long) marks.length, blocks, chunks * sections * 4096L,
          arena.allocateFrom(J, region.sizeX, region.sizeZ, sections * 16), 3L, counts, (long) chunks * sections, every, before);
      System.out.printf("measured settle: %d chunks, %.1f fluids and shapes for each, %.1f left, %.1f us for each chunk%n",
          chunks, (double) before / chunks, (double) left / chunks, (System.nanoTime() - start) / 1e3 / chunks);
      write(region, to, sections, lists, ends, counts, every);
    }
  }

  private static void write(Region region, Path to, int sections, long[] lists, long[] ends, MemorySegment counts, MemorySegment every) throws IOException {
    int chunks = lists.length;
    long[] starts = new long[chunks];
    int[] lengths = new int[chunks];
    for (int c = 0, at = 0; c < chunks; at += lengths[c++]) {
      starts[c] = at;
      for (int s = 0; s < sections; s++) lengths[c] += counts.getAtIndex(ValueLayout.JAVA_INT, (long) c * sections + s);
    }
    try (FileChannel out = FileChannel.open(to, StandardOpenOption.CREATE, StandardOpenOption.TRUNCATE_EXISTING, StandardOpenOption.WRITE)) {
      long head = 8L * (Region.HEADER + chunks);
      ByteBuffer table = ByteBuffer.allocate((int) head).order(ByteOrder.LITTLE_ENDIAN);
      table.putLong(Region.MAGIC).putLong(region.minX).putLong(region.minZ).putLong(region.sizeX).putLong(region.sizeZ);
      out.position(head);
      for (int i = 0; i < chunks; i++) {
        int c = i % region.sizeX * region.sizeZ + i / region.sizeX; // the file has x before z
        table.putLong(out.position());
        long start = region.start(region.minX + i % region.sizeX, region.minZ + i / region.sizeX);
        long next = i + 1 < chunks ? region.start(region.minX + (i + 1) % region.sizeX, region.minZ + (i + 1) / region.sizeX) : region.memory.byteSize();
        ByteBuffer list = ByteBuffer.allocate((sections * 4 + lengths[c] * 2 + 7) & -8).order(ByteOrder.LITTLE_ENDIAN);
        for (int s = 0; s < sections; s++) list.putInt(counts.getAtIndex(ValueLayout.JAVA_INT, (long) c * sections + s));
        for (int p = 0; p < lengths[c]; p++) list.putShort(every.getAtIndex(ValueLayout.JAVA_SHORT, starts[c] + p));
        out.write(region.memory.asSlice(start, lists[c] - start).asByteBuffer());
        out.write(list.rewind());
        out.write(region.memory.asSlice(ends[c], next - ends[c]).asByteBuffer());
      }
      out.write(table.flip(), 0);
    }
  }

  /**
   * Lets the game look at every place that {@code shorter} leaves out, and counts where something changes or a tick is
   * planned. The chunks and those around them must be live and may not have ticked.
   */
  static int check(ServerLevel level, Region full, Region shorter, int minX, int minZ, int size) {
    int out = 0, wrong = 0, kept = 0, busy = 0;
    for (int i = 0; i < size * size; i++) {
      int x = minX + i % size, z = minZ + i / size, sections = level.getSectionsCount();
      List<BlockPos> all = places(full, x, z, sections, level.getMinSectionY()), left = places(shorter, x, z, sections, level.getMinSectionY());
      var stay = new HashSet<>(left);
      for (BlockPos p : all) {
        if (stay.contains(p)) continue;
        out++;
        if (changes(level, p) && wrong++ == 0) System.out.println("settle: " + p.toShortString() + " " + level.getBlockState(p) + " was left out and does something");
      }
      for (BlockPos p : left) {
        kept++;
        if (changes(level, p)) busy++;
      }
    }
    System.out.printf("settle: %d left out, %d of them wrong; %d stay, %d of them do something%n", out, wrong, kept, busy);
    return wrong;
  }

  private static List<BlockPos> places(Region region, int x, int z, int sections, int minSection) {
    Region.Reader in = region.chunk(x, z);
    in.skip(8 + 5 * 37 * 8);
    for (int s = 0; s < sections; s++) in.section(new MemorySegment[2], s, sections);
    in.light(sections + 2);
    in.light(sections + 2);
    int[] counts = new int[sections];
    for (int s = 0; s < sections; s++) counts[s] = in.integer();
    List<BlockPos> all = new ArrayList<>();
    for (int s = 0; s < sections; s++) {
      for (short p : in.shorts(counts[s])) all.add(new BlockPos(x * 16 + (p & 15), (minSection + s) * 16 + (p >> 4 & 15), z * 16 + (p >> 8 & 15)));
    }
    return all;
  }

  /** What {@code LevelChunk.postProcessGeneration} does with one place. */
  private static boolean changes(ServerLevel level, BlockPos p) {
    BlockState state = level.getBlockState(p);
    List<BlockPos> near = new ArrayList<>(List.of(p));
    for (Direction d : Direction.values()) near.add(p.relative(d));
    List<BlockState> before = near.stream().map(level::getBlockState).toList();
    int ticks = level.getBlockTicks().count() + level.getFluidTicks().count();
    if (!state.getFluidState().isEmpty()) state.getFluidState().tick(level, p, state);
    if (state.getBlock() instanceof LiquidBlock) state.tick(level, p, level.getRandom());
    else {
      BlockState shaped = Block.updateFromNeighbourShapes(state, level, p);
      if (shaped != state) level.setBlock(p, shaped, 276);
    }
    return ticks != level.getBlockTicks().count() + level.getFluidTicks().count() || !before.equals(near.stream().map(level::getBlockState).toList());
  }
}
