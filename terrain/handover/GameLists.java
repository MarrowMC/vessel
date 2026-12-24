import java.lang.reflect.*;
import java.util.*;
import net.minecraft.core.BlockPos;
import net.minecraft.nbt.*;
import net.minecraft.resources.*;
import net.minecraft.util.RandomSource;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.levelgen.LegacyRandomSource;
import net.minecraft.world.level.levelgen.structure.StructurePiece;
import net.minecraft.world.level.levelgen.structure.structures.*;

/**
 * What the game knows about structures only in its code: which templates a kind has, where small ruins lie around a
 * large one, what the notes in a wreck mean. Read from the running game and handed over as {@code lists}, see {@code
 * Pack.read}; none of it is written down in Vessel.
 *
 * <p>A list that is not where it was is left out. The engine then leaves the structures that need it to the game.
 */
final class GameLists {
  private interface Look {
    Tag at() throws ReflectiveOperationException;
  }

  private final CompoundTag found = new CompoundTag();

  private GameLists() {
    add("beached_wrecks", () -> names(ShipwreckPieces.class, "STRUCTURE_LOCATION_BEACHED"));
    add("sunken_wrecks", () -> names(ShipwreckPieces.class, "STRUCTURE_LOCATION_OCEAN"));
    add("wreck_loot", GameLists::wreckLoot);
    add("warm_ruins", () -> names(OceanRuinPieces.class, "WARM_RUINS"));
    add("big_warm_ruins", () -> names(OceanRuinPieces.class, "BIG_WARM_RUINS"));
    add("cold_ruins", () -> names(OceanRuinPieces.class, "RUINS_BRICK", "RUINS_CRACKED", "RUINS_MOSSY"));
    add("big_cold_ruins", () -> names(OceanRuinPieces.class, "BIG_RUINS_BRICK", "BIG_RUINS_CRACKED", "BIG_RUINS_MOSSY"));
    add("ruin_places", GameLists::ruinPlaces);
    add("portals", () -> names(RuinedPortalStructure.class, "STRUCTURE_LOCATION_PORTALS"));
    add("giant_portals", () -> names(RuinedPortalStructure.class, "STRUCTURE_LOCATION_GIANT_PORTALS"));
    add("fossils", () -> names(NetherFossilPieces.class, "FOSSILS"));
  }

  static CompoundTag read() {
    return new GameLists().found;
  }

  /** The blocks that the game looks at again after a coded piece has put them. */
  @SuppressWarnings("unchecked")
  static Set<Block> lookedAtAgain() throws ReflectiveOperationException {
    return (Set<Block>) constant(StructurePiece.class, "SHAPE_CHECK_BLOCKS");
  }

  private void add(String name, Look look) {
    try {
      found.put(name, look.at());
    } catch (ReflectiveOperationException | RuntimeException e) {
      System.err.println("vessel: the game does not tell " + name + ", so it builds what needs that: " + e);
    }
  }

  private static Object constant(Class<?> owner, String name) throws ReflectiveOperationException {
    Field f = owner.getDeclaredField(name);
    f.setAccessible(true);
    return f.get(null);
  }

  /** Names of templates from several lists of equal length, one after another. */
  private static ListTag names(Class<?> owner, String... lists) throws ReflectiveOperationException {
    var all = new ListTag();
    int each = Array.getLength(constant(owner, lists[0]));
    for (String list : lists) {
      Object names = constant(owner, list);
      if (Array.getLength(names) != each) throw new IllegalStateException(list + " has another length");
      for (int i = 0; i < each; i++) all.add(StringTag.valueOf(Identifier.parse(Array.get(names, i).toString()).toString()));
    }
    return all;
  }

  private static CompoundTag wreckLoot() throws ReflectiveOperationException {
    var all = new CompoundTag();
    ((Map<?, ?>) constant(ShipwreckPieces.class, "MARKERS_TO_LOOT")).forEach((note, table) -> all.putString((String) note, ((ResourceKey<?>) table).identifier().toString()));
    return all;
  }

  /** Gives the lowest or the highest number each time, and remembers how many there were to choose from. */
  private static final class Ends extends LegacyRandomSource {
    final List<Integer> choices = new ArrayList<>();
    private final boolean high;

    Ends(boolean high) {
      super(0);
      this.high = high;
    }

    @Override
    public int nextInt(int bound) {
      choices.add(bound);
      return high ? bound - 1 : 0;
    }
  }

  /**
   * Lets the game name the places around a ruin at the origin, once with the lowest draws and once with the highest.
   * Four numbers for each: x, the choices for x, z, the choices for z.
   */
  private static IntArrayTag ruinPlaces() throws ReflectiveOperationException {
    Method places = OceanRuinPieces.class.getDeclaredMethod("allPositions", RandomSource.class, BlockPos.class);
    places.setAccessible(true);
    Ends low = new Ends(false), high = new Ends(true);
    var near = (List<?>) places.invoke(null, low, BlockPos.ZERO);
    var far = (List<?>) places.invoke(null, high, BlockPos.ZERO);
    int[] out = new int[4 * near.size()];
    if (low.choices.size() != 2 * near.size()) throw new IllegalStateException("not one draw for x and one for z");
    for (int i = 0; i < near.size(); i++) {
      BlockPos a = (BlockPos) near.get(i), b = (BlockPos) far.get(i);
      int x = low.choices.get(2 * i), z = low.choices.get(2 * i + 1);
      if (!b.equals(a.offset(x - 1, 0, z - 1))) throw new IllegalStateException("the draws mean something else");
      out[4 * i] = a.getX();
      out[4 * i + 1] = x;
      out[4 * i + 2] = a.getZ();
      out[4 * i + 3] = z;
    }
    return new IntArrayTag(out);
  }
}
