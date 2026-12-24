import java.io.*;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.locks.ReentrantLock;
import net.minecraft.core.*;
import net.minecraft.core.registries.Registries;
import net.minecraft.nbt.NbtIo;
import net.minecraft.resources.ResourceKey;
import net.minecraft.world.level.*;
import net.minecraft.world.level.chunk.*;
import net.minecraft.world.level.levelgen.*;
import net.minecraft.world.level.levelgen.densityfunction.SamplerContext;
import net.minecraft.world.level.levelgen.structure.*;
import net.minecraft.world.level.levelgen.structure.pieces.StructurePieceSerializationContext;
import net.minecraft.world.level.levelgen.structure.templatesystem.StructureTemplateManager;

/**
 * Lets the game lay out the structures whose rooms only its code knows: fortresses, strongholds, end cities, mansions,
 * and what mods bring. The engine asks for one only where it can stand, see {@code vessel_terrain_asks}, so this is rare.
 *
 * <p>For one level, shared by all threads. Each start is made once. The code of fortresses, strongholds and end cities
 * counts in fields that belong to the whole process, and two that are made at the same moment come out wrong. So those of
 * one kind wait for each other, here and in every other level. Nobody waits who did not ask for such a start.
 */
final class StartMaker {
  /** What starts: the number of the structure in the registry, or -1, and the start as the game saves it. */
  record Made(int structure, byte[] saved) {
    static final Made NOTHING = new Made(-1, new byte[0]);
  }

  private record Question(int set, long chunk) {}

  private record Kind(StructureType<?> type, ReentrantLock lock) {}

  /** The kinds that count in shared fields. Locks are taken in this order, so that no two threads wait for each other. */
  private static final List<Kind> COUNTING = List.of(new Kind(StructureType.FORTRESS, new ReentrantLock()), new Kind(StructureType.STRONGHOLD, new ReentrantLock()), new Kind(StructureType.END_CITY, new ReentrantLock()));
  /** Every thread asks once for what is near it, so an answer is only of use for a while. */
  private static final int KEPT = 256;

  private final ChunkGenerator generator;
  private final RandomState random;
  private final LevelHeightAccessor heights;
  private final ChunkGeneratorStructureState state;
  private final RegistryAccess registries;
  private final StructureTemplateManager templates;
  private final ResourceKey<Level> level;
  private final StructurePieceSerializationContext context;
  private final List<? extends Holder<StructureSet>> sets;
  private final Registry<Structure> structures;
  private final Map<Question, FutureTask<Made>> known = new LinkedHashMap<>() {
    @Override
    protected boolean removeEldestEntry(Map.Entry<Question, FutureTask<Made>> eldest) {
      return size() > KEPT;
    }
  };

  StartMaker(ResourceKey<Level> level, ChunkGenerator generator, RandomState random, LevelHeightAccessor heights, ChunkGeneratorStructureState state, RegistryAccess registries, StructureTemplateManager templates) {
    this.level = level;
    this.generator = generator;
    this.random = random;
    this.heights = heights;
    this.state = state;
    this.registries = registries;
    this.templates = templates;
    context = new StructurePieceSerializationContext(registries, templates);
    sets = registries.lookupOrThrow(Registries.STRUCTURE_SET).listElements().toList();
    structures = registries.lookupOrThrow(Registries.STRUCTURE);
  }

  /** What a set, by its number in the registry, starts in a chunk where its placement allows a start. */
  Made make(int set, ChunkPos at) {
    FutureTask<Made> task;
    synchronized (known) {
      task = known.computeIfAbsent(new Question(set, at.pack()), k -> new FutureTask<>(() -> lay(sets.get(set), at)));
    }
    // Only the first thread that comes here works, others wait for its answer.
    task.run();
    try {
      return task.get();
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
      throw new IllegalStateException(e);
    } catch (ExecutionException e) {
      throw new IllegalStateException("the game could not make a start of " + sets.get(set) + " at " + at, e.getCause());
    }
  }

  private Made lay(Holder<StructureSet> set, ChunkPos at) throws IOException {
    var climate = random.createClimateSampler(SamplerContext.builder().enableCaches().build());
    var start = alone(set.value(), () -> set.value().tryGenerateStartInChunk(generator, registries, state, at, heights, templates, level, climate));
    if (start == null) return Made.NOTHING;
    var out = new ByteArrayOutputStream();
    NbtIo.write(start.createTag(context, at), new DataOutputStream(out));
    return new Made(structures.getId(start.getStructure()), out.toByteArray());
  }

  /**
   * Runs {@code work}, which may make any start of a set, while no other thread makes one that counts in the same fields.
   * Whoever lets the game make starts while the engine runs must go through this as well.
   */
  static <T> T alone(StructureSet set, java.util.function.Supplier<T> work) {
    var locks = COUNTING.stream().filter(k -> set.structures().stream().anyMatch(s -> s.structure().value().type() == k.type)).map(Kind::lock).toList();
    locks.forEach(ReentrantLock::lock);
    try {
      return work.get();
    } finally {
      locks.forEach(ReentrantLock::unlock);
    }
  }
}
