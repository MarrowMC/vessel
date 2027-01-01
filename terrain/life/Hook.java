import java.util.function.*;
import net.minecraft.core.BlockPos;
import net.minecraft.util.RandomSource;
import net.minecraft.world.level.*;
import net.minecraft.world.level.levelgen.placement.*;
import net.minecraft.world.level.levelgen.structure.StructureStart;

/** What {@link Watch} calls around every placed feature and before every structure. Does nothing until somebody listens. */
public final class Hook {
  interface Listener {
    void before(FeaturePlacer placer, PlacedFeature feature, RandomSource random, BlockPos origin);

    void after();

    /** Something that is not a placed feature is about to change blocks, or the chunk is done. */
    void other();

    /** A structure that starts somewhere is about to be built in this chunk. */
    default void structure(StructureStart start, WorldGenLevel level, ChunkPos chunk) {
      other();
    }
  }

  static volatile Listener listener;

  public static void before(FeaturePlacer placer, PlacedFeature feature, RandomSource random, BlockPos origin) {
    if (listener != null) listener.before(placer, feature, random, origin);
  }

  public static void after() {
    if (listener != null) listener.after();
  }

  public static void structure(StructureStart start, WorldGenLevel level, ChunkPos chunk) {
    if (listener != null) listener.structure(start, level, chunk);
  }

  public static void other() {
    if (listener != null) listener.other();
  }
}
