import java.lang.foreign.*;
import java.util.*;
import net.minecraft.core.Direction;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.lighting.LightEngine;
import net.minecraft.world.phys.shapes.*;

/**
 * What light needs to know about every block state of the running game, in the form the engine reads, see
 * {@code terrain.light.Table.new}. Numbers the states the way the engine wants them.
 */
final class LightTable {
  static final int STATE = 12;
  private static final Direction[] FACES = {Direction.WEST, Direction.EAST, Direction.DOWN, Direction.UP, Direction.NORTH, Direction.SOUTH};
  final byte[] states, closed;
  final int shapes;
  /** The engine's number of each of the game's state ids. */
  final short[] number;

  LightTable() {
    int n = Block.BLOCK_STATE_REGISTRY.size();
    states = new byte[n * STATE];
    List<VoxelShape> known = new ArrayList<>(List.of(Shapes.empty()));
    Map<List<?>, Integer> ids = new HashMap<>();
    ids.put(Shapes.empty().toAabbs(), 0);
    for (int i = 0; i < n; i++) {
      BlockState s = Block.stateById(i);
      states[i * STATE] = (byte) s.getLightEmission();
      states[i * STATE + 1] = (byte) s.getLightDampening();
      states[i * STATE + 2] = (byte) (s.isAir() ? 1 : 0);
      for (int f = 0; f < 6; f++) {
        VoxelShape shape = LightEngine.getOcclusionShape(s, FACES[f]);
        Integer id = ids.putIfAbsent(shape.toAabbs(), known.size());
        if (id == null) {
          id = known.size();
          known.add(shape);
        }
        states[i * STATE + 4 + f] = (byte) (int) id;
      }
    }
    Integer[] order = new Integer[n];
    for (int i = 0; i < n; i++) order[i] = i;
    Arrays.sort(order, Comparator.comparingInt(this::kind));
    byte[] sorted = new byte[states.length];
    number = new short[n];
    for (int i = 0; i < n; i++) {
      System.arraycopy(states, order[i] * STATE, sorted, i * STATE, STATE);
      number[order[i]] = (short) i;
    }
    System.arraycopy(sorted, 0, states, 0, sorted.length);
    shapes = known.size();
    if (shapes > 255) throw new IllegalStateException(shapes + " outlines");
    closed = new byte[shapes * shapes];
    for (int a = 0; a < shapes; a++) for (int b = 0; b < shapes; b++) closed[a * shapes + b] = (byte) (Shapes.faceShapeOccludes(known.get(a), known.get(b)) ? 1 : 0);
  }

  /** Air, clear, dims the sky, solid, needs a look. */
  private int kind(int state) {
    int at = state * STATE;
    if (states[at] != 0) return 4;
    for (int f = 4; f < 10; f++) if (states[at + f] != 0) return 4;
    return states[at + 1] == 15 ? 3 : states[at + 1] != 0 ? 2 : states[at + 2] == 1 ? 0 : 1;
  }

  int number(BlockState state) {
    return number[Block.getId(state)] & 0xffff;
  }

  /** How many of the first numbers are air. */
  int airs() {
    int airs = 0;
    while (airs * STATE < states.length && kind(airs) == 0) airs++;
    return airs;
  }

  /** A copy of the blocks with the engine's numbers instead of the game's ids. */
  MemorySegment numbered(MemorySegment blocks, Arena arena) {
    var out = arena.allocate(blocks.byteSize(), 64);
    for (long i = 0; i < blocks.byteSize(); i += 2) out.set(ValueLayout.JAVA_SHORT, i, number[blocks.get(ValueLayout.JAVA_SHORT, i) & 0xffff]);
    return out;
  }

  /** For each chunk above how many sections there is only air. Takes the engine's numbers. */
  MemorySegment tops(MemorySegment blocks, int ny, Arena arena) {
    int airs = airs(), chunks = (int) (blocks.byteSize() / (512L * ny));
    var out = arena.allocate(chunks);
    for (int c = 0; c < chunks; c++) {
      int top = 0;
      for (int i = 0; i < 256; i++) {
        for (int y = ny - 1; y >= top * 16; y--) {
          if ((blocks.get(ValueLayout.JAVA_SHORT, 512L * ny * c + 2L * (i * ny + y)) & 0xffff) >= airs) {
            top = y / 16 + 1;
            break;
          }
        }
      }
      out.set(ValueLayout.JAVA_BYTE, c, (byte) top);
    }
    return out;
  }

  public static void main(String[] a) throws Exception {
    net.minecraft.SharedConstants.tryDetectVersion();
    net.minecraft.server.Bootstrap.bootStrap();
    var t = new LightTable();
    int[] damp = new int[16], light = new int[16];
    int shaped = 0, shapedOpaque = 0, airs = 0;
    for (int i = 0; i < t.states.length; i += STATE) {
      damp[t.states[i + 1]]++;
      light[t.states[i]]++;
      airs += t.states[i + 2];
      boolean any = false;
      for (int f = 4; f < 10; f++) any |= t.states[i + f] != 0;
      if (any) shaped++;
      if (any && t.states[i + 1] == 15) shapedOpaque++;
    }
    int pairs = 0, single = 0;
    for (int x = 1; x < t.shapes; x++) { single += t.closed[x]; for (int y = 1; y < t.shapes; y++) if (t.closed[x * t.shapes + y] == 1 && t.closed[x] == 0 && t.closed[y] == 0) pairs++; }
    System.out.printf("%d states, taken %s, given %s, %d with outlines (%d of them opaque), %d air, %d outlines, %d close alone, %d close only as a pair%n", t.states.length / STATE, Arrays.toString(damp), Arrays.toString(light), shaped, shapedOpaque, airs, t.shapes, single, pairs);
    if (a.length > 0) {
      var out = new java.io.ByteArrayOutputStream();
      var head = java.nio.ByteBuffer.allocate(8).order(java.nio.ByteOrder.LITTLE_ENDIAN).putInt(t.states.length / STATE).putInt(t.shapes);
      out.write(head.array());
      out.write(t.states);
      out.write(t.closed);
      java.nio.file.Files.write(java.nio.file.Path.of(a[0]), out.toByteArray());
    }
  }
}
