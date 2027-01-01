import com.google.gson.*;
import java.util.*;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicLong;
import java.util.stream.IntStream;
import net.minecraft.core.*;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.util.RandomSource;
import net.minecraft.world.level.*;
import net.minecraft.world.level.block.*;
import net.minecraft.world.level.block.state.*;
import net.minecraft.world.level.material.Fluid;

/**
 * Finds out from the running game where each block can stay and what it answers to a new neighbour, by asking it.
 *
 * <p>A block is put into a tiny world of 5 x 5 x 5 blocks of which nothing is known. The world notes the first place that
 * the game looks at. Every state of the game is put there in turn, and what comes out sorts them into a few groups:
 * some decide the answer, for others the game looks at a further place, which is treated in the same way. What remains is
 * a small tree of questions: which place, which group of states, which answer. The engine walks these trees and knows
 * nothing about any block. A mod that changes a rule changes the tree.
 *
 * <p>Asking about all states each time would take minutes. So states that look alike are asked about once, and every
 * split is then checked with far more states. If one is in the wrong group, the block is asked again with finer groups. A
 * block that looks further than two blocks, at light, or at anything else that is not a block here has no tree, and the
 * engine leaves places with it to the game.
 */
final class Asked {
  private static final int EDGE = 5, CELLS = EDGE * EDGE * EDGE, HERE = CELLS / 2, DRAWS = 6;
  /** Answers are numbers: what the block becomes, and from bit 20 on what it schedules, two bits each. */
  private static final int SAME = 0, OWN = 1 << 16, OTHER = 2 << 16;
  private static final long NEEDS = 1L << 40, UNSURE = 1L << 41;
  private static final int FLUID = 1, BLOCK = 2;
  /** Trees with more questions than this are given up. */
  private static final int MOST = 30000;
  /** Walls, redstone wire, note blocks, fire and the carpet of pale moss have more states than this, and would take longer than all others. */
  private static final int MANY = 160;
  private static final int LIVES = 6;
  /** Trees with no more ways through them than this are tried in all of them. */
  private static final int FEW = 12;
  private static final Direction[] WAYS = Direction.values();
  /** Worlds full of one thing. */
  private final int[] plain = java.util.stream.Stream.of(Blocks.AIR, Blocks.WATER, Blocks.STONE, Blocks.GRASS_BLOCK, Blocks.OAK_LEAVES).mapToInt(b -> Block.getId(b.defaultBlockState())).toArray();

  private final ServerLevel level;
  private final BlockState[] all;
  private final int[] own;
  /** Groups of states that look alike, one state of each. */
  private final int[] some;
  private final int[] group;
  /** For each state the one that speaks for it when splits are checked: one of those that look alike and have the same shape and properties. The usual state of a block speaks for itself. */
  private final int[] speaker;
  /** The same without the exception for usual states. */
  private final int[] likeness;
  private final Map<List<Object>, Node> nodes = new ConcurrentHashMap<>();
  private final Map<Split, Split> splits = new ConcurrentHashMap<>();
  /** For each state and side the first question, the last one is whether it can stay. Null where there is no tree. */
  private final Node[][] roots;
  final AtomicLong questions = new AtomicLong();
  /** Blocks without a tree and why. */
  final Map<String, String> refused = Collections.synchronizedMap(new TreeMap<>());

  /** One place and a group number for each state. */
  private record Split(byte[] of, int hash) {
    Split(byte[] of) {
      this(of, Arrays.hashCode(of));
    }

    @Override
    public boolean equals(Object o) {
      return o instanceof Split s && s.hash == hash && Arrays.equals(s.of, of);
    }

    @Override
    public int hashCode() {
      return hash;
    }
  }

  /** A question, or an answer if it has no {@code next}. For a drawn number {@code split} is null and {@code bound} below 0 for heads or tails. */
  private static final class Node {
    final int cell, bound;
    final Split split;
    final Node[] next;
    final long answer;

    Node(int cell, int bound, Split split, Node[] next, long answer) {
      this.cell = cell;
      this.bound = bound;
      this.split = split;
      this.next = next;
      this.answer = answer;
    }

    boolean isAnswer() {
      return next == null;
    }
  }

  private static final class TooHard extends RuntimeException {
    TooHard(String why) {
      super(why, null, false, false);
    }
  }

  /** The groups of states have changed, so all questions must be asked again. */
  private static final class Again extends RuntimeException {
    Again() {
      super(null, null, false, false);
    }
  }

  /** Thrown at the game when it asks the tiny world for more than blocks. */
  private static final TooHard NOWHERE = new TooHard("not in this world");

  Asked(ServerLevel level) {
    this.level = level;
    int n = Block.BLOCK_STATE_REGISTRY.size();
    all = new BlockState[n];
    own = new int[n];
    for (int i = 0; i < n; i++) all[i] = Block.stateById(i);
    for (Block b : BuiltInRegistries.BLOCK) {
      var states = b.getStateDefinition().getPossibleStates();
      for (int i = 0; i < states.size(); i++) own[Block.getId(states.get(i))] = i;
    }
    var tags = new HashMap<Block, List<Object>>();
    BuiltInRegistries.BLOCK.getTags().forEach(t -> {
      for (var b : t) tags.computeIfAbsent(b.value(), k -> new ArrayList<>()).add(t.key());
    });
    var looks = new Object[n];
    IntStream.range(0, n).parallel().forEach(i -> looks[i] = look(all[i], tags.getOrDefault(all[i].getBlock(), List.of())));
    var known = new LinkedHashMap<Object, Integer>();
    group = new int[n];
    List<Integer> first = new ArrayList<>();
    for (int i = 0; i < n; i++) {
      Integer g = known.putIfAbsent(looks[i], first.size());
      if (g == null) {
        g = first.size();
        first.add(i);
      }
      group[i] = g;
    }
    some = first.stream().mapToInt(i -> i).toArray();
    // A rule may know a block by its name, and mostly knows few blocks of a kind.
    var kin = new HashMap<List<Object>, Integer>();
    for (Block b : BuiltInRegistries.BLOCK) kin.merge(List.of(b.getClass(), tags.getOrDefault(b, List.of())), 1, Integer::sum);
    var fine = new HashMap<List<Object>, Integer>();
    speaker = new int[n];
    likeness = new int[n];
    for (int i = 0; i < n; i++) {
      Block b = all[i].getBlock();
      boolean rare = kin.get(List.of(b.getClass(), tags.getOrDefault(b, List.of()))) <= 8;
      List<Object> key = List.of(group[i], all[i].getValues().map(Object::toString).toList(), all[i].getCollisionShape(EmptyBlockGetter.INSTANCE, BlockPos.ZERO).toAabbs(), rare ? b : "");
      Integer s = fine.putIfAbsent(key, i);
      likeness[i] = s == null ? i : s;
      speaker[i] = all[i] == b.defaultBlockState() ? i : likeness[i];
    }
    roots = new Node[n][];
    ask();
  }

  /** What rules most often ask about. A wrong guess here costs time but no truth. */
  private static Object look(BlockState s, List<Object> tags) {
    int faces = 0;
    for (var d : Direction.values()) {
      for (var t : SupportType.values()) faces = faces << 1 | (s.isFaceSturdy(EmptyBlockGetter.INSTANCE, BlockPos.ZERO, d, t) ? 1 : 0);
    }
    int flags = (s.isAir() ? 1 : 0) | (s.isSolid() ? 2 : 0) | (s.canBeReplaced() ? 4 : 0) | (s.isSolidRender() ? 8 : 0) | (s.liquid() ? 16 : 0) | (s.getFluidState().isSource() ? 32 : 0);
    return List.of(s.getBlock().getClass(), tags, faces, flags, s.getFluidState().getType());
  }

  /** The same where some states speak only for themselves, because a rule may know their block. */
  private static int[] speakers(int[] speaker, int[] known) {
    int[] says = speaker.clone();
    for (int s : known) says[s] = -1;
    var instead = new HashMap<Integer, Integer>();
    for (int i = 0; i < says.length; i++) if (says[i] >= 0 && says[says[i]] == -1) says[i] = instead.computeIfAbsent(says[i], k -> -2 - instead.size());
    // Those whose speaker is known get one of their own.
    int[] first = new int[instead.size()];
    Arrays.fill(first, -1);
    for (int i = 0; i < says.length; i++) {
      if (says[i] > -2) continue;
      int k = -2 - says[i];
      if (first[k] < 0) first[k] = i;
      says[i] = first[k];
    }
    for (int s : known) says[s] = s;
    return says;
  }

  // ---- the tiny world ----

  /** Answers the game with what is known, and remembers the first thing it wants that is not. */
  private final class Place implements LevelReader, ScheduledTickAccess {
    private static final int[][] SPOTS = new int[32][];

    static {
      for (int i = 0; i < SPOTS.length; i++) SPOTS[i] = new int[] {i * 37 - 500, i * i * 11 - 3000};
    }

    /** What stands where, by number, or -1; then the drawn numbers. */
    final int[] is = new int[CELLS + DRAWS];
    /** If not null, what is not known is taken from here. */
    int[] rest;
    private int needs, bound, draws, wishes;
    private boolean lost, shifts;
    /** Whether the place counts for the block that is asked about, too. */
    boolean careful;
    private BlockState self;
    private BlockPos at = BlockPos.ZERO;
    private final Dice dice = new Dice();
    private long asked;

    Place() {
      Arrays.fill(is, -1);
    }

    /** The answer for a state, or what must be known first. */
    long ask(int state, int side) {
      shifts = false;
      long first = askAt(state, side, 0);
      // The shape of some blocks depends on where they stand.
      if (shifts) for (int i = 1; i < SPOTS.length; i++) if (askAt(state, side, i) != first) return UNSURE;
      return first;
    }

    private long askAt(int state, int side, int spot) {
      asked++;
      at = new BlockPos(SPOTS[spot][0], level.getMinY() + level.getHeight() / 2, SPOTS[spot][1]);
      self = all[state];
      needs = -1;
      draws = 0;
      wishes = 0;
      lost = false;
      long answer;
      try {
        if (side == LIVES) {
          answer = self.canSurvive(this, at) ? 1 : 0;
        } else {
          var way = WAYS[side];
          var there = at.relative(way);
          var now = self.updateShape(this, this, at, way, there, state(there), dice);
          answer = now == self ? SAME : now.getBlock() == self.getBlock() ? OWN | own[Block.getId(now)] : OTHER | Block.getId(now);
        }
      } catch (RuntimeException e) {
        lost = true;
        answer = 0;
      }
      if (needs >= 0) return NEEDS | (long) needs | (long) bound << 8;
      return lost ? UNSURE : answer | (long) wishes << 20;
    }

    private BlockState state(BlockPos p) {
      int x = p.getX() - at.getX() + EDGE / 2, y = p.getY() - at.getY() + EDGE / 2, z = p.getZ() - at.getZ() + EDGE / 2;
      if (x < 0 || y < 0 || z < 0 || x >= EDGE || y >= EDGE || z >= EDGE) {
        lost = true;
        return all[0];
      }
      int cell = (x * EDGE + y) * EDGE + z;
      var s = all[known(cell, 0)];
      shifts |= s.hasOffsetFunction() && (careful || cell != HERE);
      return s;
    }

    private int known(int cell, int most) {
      int s = is[cell];
      if (s < 0 && rest != null) s = most == 0 ? rest[cell] : rest[cell] % Math.abs(most);
      if (s >= 0) return s;
      if (needs < 0) {
        needs = cell;
        bound = most & 0xffff;
      }
      return 0;
    }

    @Override
    public BlockState getBlockState(BlockPos p) {
      return state(p);
    }

    @Override
    public net.minecraft.world.level.material.FluidState getFluidState(BlockPos p) {
      return state(p).getFluidState();
    }

    @Override
    public <T> net.minecraft.world.ticks.ScheduledTick<T> createTick(BlockPos p, T type, int delay, net.minecraft.world.ticks.TickPriority priority) {
      if (type == self.getBlock() && p.equals(at)) wishes = wishes << 2 | BLOCK;
      else if (type instanceof Fluid f && f == self.getFluidState().getType() && p.equals(at)) wishes = wishes << 2 | FLUID;
      else lost = true;
      if (wishes > 0xfff) lost = true;
      return null;
    }

    @Override
    public <T> net.minecraft.world.ticks.ScheduledTick<T> createTick(BlockPos p, T type, int delay) {
      return createTick(p, type, delay, null);
    }

    @Override
    public net.minecraft.world.ticks.LevelTickAccess<Block> getBlockTicks() {
      return net.minecraft.world.ticks.BlackholeTickAccess.emptyLevelList();
    }

    @Override
    public net.minecraft.world.ticks.LevelTickAccess<Fluid> getFluidTicks() {
      return net.minecraft.world.ticks.BlackholeTickAccess.emptyLevelList();
    }

    private <T> T lose() {
      lost = true;
      throw NOWHERE;
    }

    @Override
    public net.minecraft.world.level.block.entity.BlockEntity getBlockEntity(BlockPos p) {
      return lose();
    }

    @Override
    public net.minecraft.world.level.chunk.ChunkAccess getChunk(int x, int z, net.minecraft.world.level.chunk.status.ChunkStatus status, boolean load) {
      return lose();
    }

    @Override
    public BlockGetter getChunkForCollisions(int x, int z) {
      return lose();
    }

    @Override
    public boolean hasChunk(int x, int z) {
      return true;
    }

    @Override
    public int getHeight(net.minecraft.world.level.levelgen.Heightmap.Types type, int x, int z) {
      return this.<Integer>lose();
    }

    @Override
    public int getSkyDarken() {
      return this.<Integer>lose();
    }

    @Override
    public Holder<net.minecraft.world.level.biome.Biome> getUncachedBiome(int x, int y, int z) {
      return lose();
    }

    @Override
    public Holder<net.minecraft.world.level.biome.Biome> getBiome(int x, int y, int z) {
      return lose();
    }

    @Override
    public net.minecraft.world.level.lighting.LevelLightEngine getLightEngine() {
      return lose();
    }

    @Override
    public net.minecraft.world.level.border.WorldBorder getWorldBorder() {
      return lose();
    }

    @Override
    public List<net.minecraft.world.phys.shapes.VoxelShape> getEntityCollisions(net.minecraft.world.entity.Entity who, net.minecraft.world.phys.AABB box) {
      return lose();
    }

    @Override
    public net.minecraft.world.attribute.EnvironmentAttributeReader environmentAttributes() {
      return level.environmentAttributes();
    }

    @Override
    public boolean isClientSide() {
      return false;
    }

    @Override
    public int getSeaLevel() {
      return level.getSeaLevel();
    }

    @Override
    public net.minecraft.world.level.dimension.DimensionType dimensionType() {
      return level.dimensionType();
    }

    @Override
    public RegistryAccess registryAccess() {
      return level.registryAccess();
    }

    @Override
    public net.minecraft.world.flag.FeatureFlagSet enabledFeatures() {
      return level.enabledFeatures();
    }

    /** Drawn numbers are looked up like blocks. */
    private final class Dice implements RandomSource {
      private int draw(int most) {
        if (draws >= DRAWS || Math.abs(most) > 255) return this.<Integer>none();
        return known(CELLS + draws++, most);
      }

      private <T> T none() {
        return lose();
      }

      @Override
      public int nextInt(int most) {
        return draw(most);
      }

      @Override
      public boolean nextBoolean() {
        return draw(-2) == 1;
      }

      @Override
      public RandomSource fork() {
        return none();
      }

      @Override
      public net.minecraft.world.level.levelgen.PositionalRandomFactory forkPositional() {
        return none();
      }

      @Override
      public void setSeed(long seed) {
        none();
      }

      @Override
      public int nextInt() {
        return this.<Integer>none();
      }

      @Override
      public long nextLong() {
        return this.<Long>none();
      }

      @Override
      public float nextFloat() {
        return this.<Float>none();
      }

      @Override
      public double nextDouble() {
        return this.<Double>none();
      }

      @Override
      public double nextGaussian() {
        return this.<Double>none();
      }
    }
  }

  // ---- asking about all blocks ----

  /** Whether the class of a block, or a class of the game above it, has its own code for this. */
  static boolean has(Block b, String method, Class<?>... types) {
    for (Class<?> c = b.getClass(); c != null && c != BlockBehaviour.class; c = c.getSuperclass()) {
      try {
        c.getDeclaredMethod(method, types);
        return true;
      } catch (NoSuchMethodException e) {
        // One of its parents may have it.
      }
    }
    return false;
  }

  /** Whether a block has its own code for where it can stay. */
  static boolean asksForGround(Block b) {
    return has(b, "canSurvive", BlockState.class, LevelReader.class, BlockPos.class);
  }

  private void ask() {
    Node yes = answer(1), same = answer(SAME);
    // Blocks of one class with the same properties mostly have the same rules, so one is asked and the others compared with it.
    var alike = new TreeMap<List<Object>, List<Block>>(Comparator.comparing((List<Object> sign) -> -((List<?>) sign.get(2)).size()).thenComparing(List::toString));
    for (Block b : BuiltInRegistries.BLOCK) {
      boolean lives = asksForGround(b);
      boolean updates = has(b, "updateShape", BlockState.class, LevelReader.class, ScheduledTickAccess.class, BlockPos.class, Direction.class, BlockPos.class, BlockState.class, RandomSource.class);
      var states = b.getStateDefinition().getPossibleStates();
      for (var s : states) roots[Block.getId(s)] = new Node[] {same, same, same, same, same, same, yes};
      var values = states.stream().map(s -> s.getValues().map(Object::toString).toList()).toList();
      if (lives) alike.computeIfAbsent(List.of(b.getClass(), true, values), k -> new ArrayList<>()).add(b);
      if (updates) alike.computeIfAbsent(List.of(b.getClass(), false, values), k -> new ArrayList<>()).add(b);
    }
    var threads = java.util.concurrent.Executors.newWorkStealingPool();
    List<CompletableFuture<Void>> all = new ArrayList<>();
    alike.forEach((sign, blocks) -> {
      int[] sides = (boolean) sign.get(1) ? new int[] {LIVES} : new int[] {0, 1, 2, 3, 4, 5};
      List<Family> known = new java.util.concurrent.CopyOnWriteArrayList<>();
      java.util.function.Function<Block, Runnable> work = b -> () -> {
          for (Family f : known) {
            var copy = new Family(f);
            boolean fits = copy.fits(b);
            questions.addAndGet(copy.w.asked);
            if (fits) return;
          }
          var f = new Family(b, sides);
          // If one is too hard, the others are as well.
          if (!known.isEmpty() && known.getFirst().tooHard) f.giveUp("as " + known.getFirst().block);
          else f.learn();
          questions.addAndGet(f.w.asked);
          known.add(f);
      };
      // The first one alone, then the others all at once.
      all.add(CompletableFuture.runAsync(work.apply(blocks.getFirst()), threads).thenCompose(
          done -> CompletableFuture.allOf(blocks.stream().skip(1).map(b -> CompletableFuture.runAsync(work.apply(b), threads)).toArray(CompletableFuture[]::new))));
    });
    try {
      all.forEach(CompletableFuture::join);
    } finally {
      threads.shutdown();
    }
  }

  private Node answer(long a) {
    return nodes.computeIfAbsent(List.of(a), k -> new Node(-1, 0, null, null, a));
  }

  private Node node(int cell, int bound, Split split, Node[] next) {
    boolean one = true;
    for (Node n : next) one &= n == next[0];
    // A number that decides nothing is still drawn.
    if (one && split != null) return next[0];
    List<Object> key = new ArrayList<>(List.of(cell, bound, split == null ? 0 : split));
    for (Node n : next) key.add(System.identityHashCode(n));
    for (Node n : next) key.add(n);
    return nodes.computeIfAbsent(key, k -> new Node(cell, bound, split, next, 0));
  }

  /** The way the trees of one block are found. */
  private final class Family {
    private final Block block;
    private final int[] states;
    private final int[] sides;
    private final Place w = new Place();
    private final SplittableRandom r = new SplittableRandom(7);
    /** The groups of states that make no difference to this block: one state of each, and the group of each state. */
    private int[] kinds = {};
    private final int[] kind = new int[all.length];
    /** Ways to fill what is not asked about. */
    private final List<int[]> fills = new ArrayList<>();
    private final Set<Integer> cells = new TreeSet<>();
    private final List<int[]> seen = new ArrayList<>();
    /** States found to be in too large a group, with a name for the group they need. */
    private final Map<Integer, Integer> finer = new HashMap<>();
    private final Set<List<Object>> tried = new HashSet<>();
    private final Set<Integer> apart = new HashSet<>();
    private int[] speakers, likes;
    private int made;
    private boolean tooHard;

    /** To compare further blocks with it on another thread. */
    Family(Family of) {
      this(of.block, of.sides);
      kinds = of.kinds;
      System.arraycopy(of.kind, 0, kind, 0, kind.length);
      cells.addAll(of.cells);
      apart.addAll(of.apart);
    }

    Family(Block block, int[] sides) {
      this.block = block;
      states = block.getStateDefinition().getPossibleStates().stream().mapToInt(Block::getId).toArray();
      this.sides = sides;
    }

    void learn() {
      if (states.length > MANY && sides[0] != LIVES) {
        giveUp("it has " + states.length + " states");
        return;
      }
      for (int turn = 0; ; turn++) {
        try {
          sort(finer);
          made = 0;
          var trees = new Node[states.length][];
          for (int i = 0; i < states.length; i++) {
            trees[i] = roots[states[i]].clone();
            for (int side : sides) trees[i][side] = tree(states[i], side);
          }
          boolean right = check(trees, finer);
          if (right) {
            for (int i = 0; i < states.length && right; i++) for (int side : sides) {
              int[] odd = right ? odd(states[i], side, trees[i][side], states, 40) : null;
              if (odd == null) continue;
              right = false;
              learn(states[i], side, odd, finer);
            }
          }
          if (right) {
            for (int i = 0; i < states.length; i++) for (int side : sides) roots[states[i]][side] = trees[i][side];
            break;
          }
          if (turn == 40) throw new TooHard("its groups of states do not settle");
        } catch (Again e) {
          if (turn < 40) continue;
          giveUp("its groups of states do not settle");
          break;
        } catch (TooHard e) {
          giveUp(e.getMessage());
          break;
        }
      }
    }

    void giveUp(String why) {
      tooHard = true;
      refused.put(BuiltInRegistries.BLOCK.getKey(block).getPath() + (sides[0] == LIVES ? " on its ground" : ""), why);
      for (int s : states) for (int side : sides) roots[s][side] = null;
    }

    private void clear(int state, int side) {
      Arrays.fill(w.is, -1);
      w.rest = null;
      if (side != LIVES) w.is[HERE] = state;
    }

    /** Fills a tiny world: mostly with one thing, or with a bit of everything. */
    private int[] some(int turn) {
      int[] f = new int[CELLS + DRAWS];
      int one = turn < 5 ? plain[turn] : turn == 5 ? states[0] : pick();
      Arrays.fill(f, one);
      if (turn >= 6) {
        // Elsewhere the block has never looked.
        for (int cell : cells) if (r.nextInt(3) != 0) f[cell] = pick();
        for (int side = 0; side < LIVES; side++) if (r.nextInt(3) != 0) f[beside(side)] = pick();
      }
      for (int i = CELLS; i < f.length; i++) f[i] = r.nextInt(1 << 20);
      return f;
    }

    /** Any state. Rarely one that shifts, because the game must be asked many times about those. */
    private int pick() {
      int s = 0;
      for (int t = 0; t < 8; t++) {
        s = r.nextInt(4) == 0 ? states[r.nextInt(states.length)] : kinds.length > 0 && r.nextInt(2) == 0 ? kinds[r.nextInt(kinds.length)] : some[r.nextInt(some.length)];
        if (!all[s].hasOffsetFunction()) break;
      }
      return s;
    }

    /** Sorts all states into groups that make no difference in many random worlds. {@code finer}: states known to need a group of their own kind. */
    private void sort(Map<Integer, Integer> finer) {
      if (kinds.length == 0) {
        // Where the block looks at all.
        for (int t = 0; t < 400; t++) {
          int side = sides[t % sides.length], s = states[r.nextInt(states.length)];
          clear(s, side);
          for (int more = 0; more < 24; more++) {
            w.careful = true;
            long a = w.ask(s, side);
            w.careful = false;
            if (a == UNSURE && w.ask(s, side) != a) throw new TooHard("its own place counts");
            if ((a & NEEDS) == 0) break;
            int cell = (int) a & 0xff;
            if (cell < CELLS) cells.add(cell);
            w.is[cell] = cell < CELLS ? r.nextInt(2) == 0 ? 0 : pick() : r.nextInt(Math.abs((short) (a >> 8)));
          }
        }
        if (cells.isEmpty()) cells.add(HERE);
        var where = cells.stream().mapToInt(i -> i).toArray();
        // Each place in each plain world, each state with each side, then anything.
        int places = 12 * where.length, pairs = states.length * sides.length;
        for (int t = 0; t < places + pairs + 60; t++) {
          int k = t - places;
          int side = k < 0 || k >= pairs ? sides[r.nextInt(sides.length)] : sides[k % sides.length];
          int s = k < 0 || k >= pairs ? states[r.nextInt(states.length)] : states[k / sides.length];
          int cell = k < 0 ? where[t / 12] : side != LIVES && (k < pairs || r.nextInt(3) != 0) ? beside(side) : where[r.nextInt(where.length)];
          int[] f = some(k < 0 || k < pairs && t % 2 == 0 ? t % 6 : 6);
          if (side != LIVES) f[HERE] = s;
          seen.add(new int[] {s, side, cell});
          fills.add(f);
        }
      }
      var signs = new HashMap<List<Long>, Integer>();
      List<Integer> first = new ArrayList<>();
      var sign = new Long[seen.size()];
      if (kinds.length == 0) {
        // Every state of the block itself is tried, of the others one of each look.
        int[] of = new int[some.length], mine = new int[states.length];
        for (int g = 0; g < some.length + mine.length; g++) {
          int s = g < some.length ? some[g] : states[g - some.length];
          for (int t = 0; t < sign.length; t++) sign[t] = outcome(seen.get(t), fills.get(t), s);
          var key = List.of(sign.clone());
          Integer k = signs.putIfAbsent(key, first.size());
          if (k == null) {
            k = first.size();
            first.add(s);
          }
          if (g < some.length) of[g] = k;
          else mine[g - some.length] = k;
        }
        for (int i = 0; i < all.length; i++) kind[i] = of[group[i]];
        for (int i = 0; i < mine.length; i++) kind[states[i]] = mine[i];
        kinds = first.stream().mapToInt(i -> i).toArray();
        // The plain ones first.
        fills.clear();
        for (int t = 0; t < 14; t++) fills.add(some(t));
      }
      if (!finer.isEmpty()) {
        int[] says = speakers(speaker, known());
        for (int i = 0; i < all.length; i++) if (says[i] != i && finer.containsKey(says[i])) finer.putIfAbsent(i, finer.get(says[i]));
        var more = new ArrayList<Integer>();
        for (int k : kinds) more.add(k);
        var names = new HashMap<Integer, Integer>();
        finer.forEach((state, name) -> {
          Integer k = names.get(name);
          if (k == null) {
            k = more.size();
            more.add(state);
            names.put(name, k);
          }
          kind[state] = k;
        });
        // A group may have lost the state that stood for it.
        var stands = new int[more.size()];
        Arrays.fill(stands, -1);
        for (int i = 0; i < all.length; i++) if (stands[kind[i]] < 0) stands[kind[i]] = i;
        int count = 0;
        int[] renamed = new int[stands.length];
        for (int i = 0; i < stands.length; i++) if (stands[i] >= 0) {
          renamed[i] = count;
          stands[count++] = stands[i];
        }
        for (int i = 0; i < all.length; i++) kind[i] = renamed[kind[i]];
        kinds = Arrays.copyOf(stands, count);
        finer.clear();
      }
    }

    private long outcome(int[] what, int[] fill, int state) {
      Arrays.fill(w.is, -1);
      w.rest = fill;
      w.is[what[2]] = what[2] == HERE && what[1] != LIVES ? what[0] : state;
      return w.ask(what[0], what[1]);
    }

    private static int beside(int side) {
      var d = WAYS[side];
      return HERE + d.getStepX() * EDGE * EDGE + d.getStepY() * EDGE + d.getStepZ();
    }

    private Node tree(int state, int side) {
      clear(state, side);
      if (side != LIVES) return split(state, side, beside(side), 0);
      return next(state, side, w.ask(state, side));
    }

    private Node next(int state, int side, long a) {
      if ((a & NEEDS) == 0) return answer(a);
      return split(state, side, (int) a & 0xff, (short) (a >> 8));
    }

    /** The states that speak only for themselves: its own, and those of blocks that turned out to be different from all like them. */
    private int[] known() {
      return IntStream.concat(Arrays.stream(states), apart.stream().mapToInt(i -> i)).distinct().toArray();
    }

    /** Finds blocks whose usual state gives another answer than the state that looks the same. From then on all their states are tried. */
    private boolean tellApart(long[] answers) {
      int before = apart.size();
      for (int s : speakers) {
        int like = likes[s];
        if (like == s || answers[like] == answers[s] || apart.contains(s) || apart.contains(like)) continue;
        // One of the two is odd. Which one, others tell, so both are taken.
        for (int odd : new int[] {s, like}) for (var each : all[odd].getBlock().getStateDefinition().getPossibleStates()) apart.add(Block.getId(each));
      }
      if (apart.size() == before) return false;
      speakers = null;
      tried.clear();
      return true;
    }

    /** What comes out, or if more must be known, what comes out in the plain worlds, all in one number. */
    private long askPlain(int state, int side) {
      long all = w.ask(state, side);
      if ((all & NEEDS) == 0) return all;
      for (int t = 0; t < (side == LIVES ? 6 : 3); t++) {
        w.rest = fills.get(t);
        all = all * 1_000_003 + w.ask(state, side);
      }
      w.rest = null;
      return all;
    }

    /** A number for the places of which something is known. */
    private int knownPlaces() {
      int places = 0;
      for (int i = 0; i < CELLS; i++) if (w.is[i] >= 0) places = places * 131 + i + 1;
      return places;
    }

    /** Tries everything at a place, on top of what is known already. */
    private Node split(int state, int side, int cell, int bound) {
      if (++made > MOST) throw new TooHard("its rule has too many cases");
      if (cell < CELLS && cell != HERE) cells.add(cell);
      if (cell >= CELLS) {
        var next = new Node[Math.abs(bound)];
        for (int i = 0; i < next.length; i++) {
          w.is[cell] = i;
          next[i] = next(state, side, w.ask(state, side));
        }
        w.is[cell] = -1;
        return node(cell, bound, null, next);
      }
      if (tried.add(List.of(side, cell, knownPlaces()))) {
        // A rare case may come up here for the first time, so all states are tried once.
        if (speakers == null) {
          speakers = Arrays.stream(speakers(speaker, known())).distinct().toArray();
          likes = speakers(likeness, known());
        }
        var names = new HashMap<List<Long>, Integer>();
        long[] usual = new long[kinds.length];
        for (int k = 0; k < kinds.length; k++) {
          w.is[cell] = kinds[k];
          usual[k] = askPlain(state, side);
        }
        long[] answers = new long[all.length];
        for (int s : speakers) {
          w.is[cell] = s;
          long a = answers[s] = askPlain(state, side);
          if (a != usual[kind[s]]) finer.put(s, names.computeIfAbsent(List.of(a, (long) kind[s]), k -> names.size()));
        }
        w.is[cell] = -1;
        if (tellApart(answers) || !finer.isEmpty()) throw new Again();
      }
      var worlds = new ArrayList<>(fills);
      while (true) {
        var signs = new HashMap<List<Long>, Integer>();
        int[] of = new int[kinds.length];
        List<Integer> stands = new ArrayList<>();
        for (int k = 0; k < kinds.length; k++) {
          w.is[cell] = kinds[k];
          long a = w.ask(state, side);
          List<Long> sign;
          if ((a & NEEDS) == 0) {
            sign = List.of(a);
          } else {
            sign = new ArrayList<>();
            sign.add(-1L);
            for (int[] f : worlds) {
              w.rest = f;
              sign.add(w.ask(state, side));
            }
            w.rest = null;
          }
          Integer g = signs.putIfAbsent(sign, stands.size());
          if (g == null) {
            g = stands.size();
            stands.add(k);
          }
          of[k] = g;
        }
        if (stands.size() > 250) throw new TooHard("its rule has too many cases");
        var next = new Node[stands.size()];
        for (int g = 0; g < next.length; g++) {
          w.is[cell] = kinds[stands.get(g)];
          next[g] = next(state, side, w.ask(state, side));
        }
        int[] odd = null;
        var ways = new int[next.length][][];
        for (int k = 0; k < kinds.length && odd == null; k++) {
          int g = of[k];
          if (next[g].isAnswer() || stands.get(g) == k) continue;
          if (ways[g] == null) ways[g] = ways(next[g], 6);
          w.is[cell] = kinds[k];
          for (int t = 0; t < ways[g].length && odd == null; t++) {
            int[] f = ways[g][t];
            w.rest = f;
            if (w.ask(state, side) != walk(next[g], f)) odd = f;
            w.rest = null;
          }
        }
        w.is[cell] = -1;
        if (odd == null) {
          byte[] full = new byte[all.length];
          for (int i = 0; i < full.length; i++) full[i] = (byte) of[kind[i]];
          var s = new Split(full);
          var before = splits.putIfAbsent(s, s);
          return node(cell, 0, before == null ? s : before, next);
        }
        worlds.add(odd);
        if (worlds.size() > 60) throw new TooHard("its cases do not settle");
      }
    }

    /** All ways through a tree if they are few, else some. */
    private int[][] ways(Node n, int some) {
      List<int[]> all = new ArrayList<>();
      ways(n, some(6), all);
      if (all.size() <= FEW) return all.toArray(int[][]::new);
      var out = new int[some][];
      for (int i = 0; i < some; i++) out[i] = along(n);
      return out;
    }

    private void ways(Node n, int[] f, List<int[]> all) {
      if (all.size() > FEW) return;
      if (n.isAnswer()) {
        all.add(f.clone());
        return;
      }
      int was = f[n.cell];
      for (int g = 0; g < n.next.length; g++) {
        int s = n.split == null ? g : -1;
        for (int i = 0; s < 0 && i < kinds.length; i++) if ((n.split.of[kinds[i]] & 255) == g && !all(kinds[i]).hasOffsetFunction()) s = kinds[i];
        for (int i = 0; s < 0 && i < kinds.length; i++) if ((n.split.of[kinds[i]] & 255) == g) s = kinds[i];
        if (s < 0) continue;
        f[n.cell] = s;
        ways(n.next[g], f, all);
      }
      f[n.cell] = was;
    }

    private BlockState all(int state) {
      return all[state];
    }

    /** A random way through a tree: what must stand where to go it, and anything elsewhere. */
    private int[] along(Node n) {
      int[] f = some(6 + r.nextInt(6));
      while (!n.isAnswer()) {
        int g = r.nextInt(n.next.length);
        if (n.split == null) f[n.cell] = g;
        else {
          for (int t = 0; t < 4 * kinds.length; t++) {
            int k = kinds[r.nextInt(kinds.length)];
            if ((n.split.of[k] & 255) != g) continue;
            f[n.cell] = k;
            if (!all[k].hasOffsetFunction()) break;
          }
          g = n.split.of[f[n.cell]] & 255;
        }
        n = n.next[g];
      }
      return f;
    }

    /** Compares a tree with the game in random worlds. Returns one in which they differ, or null. */
    private int[] odd(int state, int side, Node n, int[] theirs, int many) {
      for (int t = 0; t < many; t++) {
        int[] f = t % 2 == 0 ? along(n) : some(6 + t);
        if (t % 3 == 0) f[side == LIVES ? HERE - EDGE : beside(side)] = t % 2 == 0 ? theirs[r.nextInt(theirs.length)] : states[r.nextInt(states.length)];
        if (side != LIVES) f[HERE] = state;
        Arrays.fill(w.is, -1);
        w.rest = f;
        boolean same = w.ask(state, side) == walk(n, f);
        w.rest = null;
        if (!same) return f;
      }
      return null;
    }

    /** Finds the group of states that this world shows to be too large. If there is none, the world itself is asked about from now on. */
    private void learn(int state, int side, int[] world, Map<Integer, Integer> finer) {
      Arrays.fill(w.is, -1);
      w.rest = world;
      long real = w.ask(state, side);
      var places = new TreeSet<>(cells);
      if (side != LIVES) {
        places.add(beside(side));
        places.remove(HERE);
      }
      for (int cell : places) {
        int was = world[cell], mine = kind[was];
        if (kinds[mine] == was) continue;
        world[cell] = kinds[mine];
        long other = w.ask(state, side);
        if (other == real) continue;
        var names = new HashMap<Long, Integer>();
        for (int s = 0; s < all.length; s++) {
          if (kind[s] != mine) continue;
          world[cell] = s;
          long a = w.ask(state, side);
          if (a != other) finer.put(s, names.computeIfAbsent(a, k -> names.size()));
        }
        w.rest = null;
        return;
      }
      w.rest = null;
      fills.add(world);
    }

    /** Puts every state at every place that the trees ask about. False if one was in the wrong group. */
    private boolean check(Node[][] trees, Map<Integer, Integer> finer) {
      int[] with = Arrays.stream(speakers(speaker, known())).distinct().toArray();
      Set<List<Object>> done = new HashSet<>();
      for (int i = 0; i < states.length; i++) for (int side : sides) {
        clear(states[i], side);
        check(states[i], side, trees[i][side], with, done, finer);
        if (!finer.isEmpty()) return false;
      }
      return true;
    }

    private void check(int state, int side, Node n, int[] with, Set<List<Object>> done, Map<Integer, Integer> finer) {
      if (n.isAnswer() || !done.add(List.of(System.identityHashCode(n)))) return;
      if (n.split != null && done.add(List.of(n.split, n.cell))) {
        var ways = new int[n.next.length][][];
        for (int g = 0; g < ways.length; g++) {
          ways[g] = ways(n.next[g], 3);
        }
        var names = new HashMap<List<Object>, Integer>();
        for (int s : with) {
          int g = n.split.of[s] & 255;
          w.is[n.cell] = s;
          List<Object> wrong = null;
          for (int t = 0; t < ways[g].length; t++) {
            w.rest = ways[g][t];
            long a = w.ask(state, side);
            if (a != walk(n.next[g], ways[g][t])) (wrong == null ? wrong = new ArrayList<>(List.of(kind[s])) : wrong).add(List.of(t, a));
          }
          if (wrong != null) finer.put(s, names.computeIfAbsent(wrong, k -> names.size()));
        }
        w.rest = null;
        w.is[n.cell] = -1;
        if (!finer.isEmpty()) return;
      }
      for (int g = 0; g < n.next.length; g++) {
        if (n.split == null) w.is[n.cell] = g;
        else {
          int stands = -1;
          for (int k : kinds) if ((n.split.of[k] & 255) == g) { stands = k; break; }
          for (int i = 0; stands < 0 && i < with.length; i++) if ((n.split.of[with[i]] & 255) == g) stands = with[i];
          if (stands < 0) continue;
          w.is[n.cell] = stands;
        }
        check(state, side, n.next[g], with, done, finer);
        w.is[n.cell] = -1;
        if (!finer.isEmpty()) return;
      }
    }

    /** The same tree for another block: where one of this block's states counts, its state counts instead. */
    private Node turned(Node n, int[] theirs, Map<Node, Node> known) {
      if (n.isAnswer()) return n;
      Node before = known.get(n);
      if (before != null) return before;
      var next = new Node[n.next.length];
      for (int i = 0; i < next.length; i++) next[i] = turned(n.next[i], theirs, known);
      var split = n.split;
      if (split != null) {
        byte[] of = null;
        for (int i = 0; i < states.length; i++) {
          byte a = split.of[states[i]], b = split.of[theirs[i]];
          if (a == b) continue;
          if (of == null) of = split.of.clone();
          of[states[i]] = b;
          of[theirs[i]] = a;
        }
        if (of != null) {
          var s = new Split(of);
          var old = splits.putIfAbsent(s, s);
          split = old == null ? s : old;
        }
      }
      Node made = node(n.cell, n.bound, split, next);
      known.put(n, made);
      return made;
    }

    /** Whether another block of the same class has the same trees. If so, it gets them. */
    boolean fits(Block other) {
      if (roots[states[0]][sides[0]] == null) return false;
      int[] theirs = other.getStateDefinition().getPossibleStates().stream().mapToInt(Block::getId).toArray();
      int[] with = Arrays.stream(speakers(speaker, IntStream.concat(Arrays.stream(known()), Arrays.stream(theirs)).distinct().toArray())).distinct().toArray();
      Set<List<Object>> done = new HashSet<>();
      var finer = new HashMap<Integer, Integer>();
      var known = new IdentityHashMap<Node, Node>();
      var trees = new Node[theirs.length][7];
      for (int i = 0; i < theirs.length; i++) for (int side : sides) {
        Node n = trees[i][side] = turned(roots[states[i]][side], theirs, known);
        if (odd(theirs[i], side, n, theirs, 24) != null) return false;
        clear(theirs[i], side);
        check(theirs[i], side, n, with, done, finer);
        if (!finer.isEmpty()) return false;
      }
      for (int i = 0; i < theirs.length; i++) for (int side : sides) roots[theirs[i]][side] = trees[i][side];
      return true;
    }
  }

  private static long walk(Node n, int[] world) {
    while (!n.isAnswer()) n = n.next[n.split == null ? world[n.cell] % n.next.length : n.split.of[world[n.cell]] & 255];
    return n.answer;
  }

  // ---- for the engine ----

  /**
   * The trees for a level. With {@code -Dvessel.asked=FOLDER} they are kept in a file there, whose name depends on the files
   * of the game and its mods, this class, the blocks and their tags. Features and structures of all levels share the answers of one
   * process.
   */
  static synchronized JsonObject of(ServerLevel level, LightTable table) throws Exception {
    if (answers == null) answers = find(level, table);
    return answers;
  }

  private static JsonObject answers;

  private static JsonObject find(ServerLevel level, LightTable table) throws Exception {
    String folder = System.getProperty("vessel.asked");
    if (folder == null) return new Asked(level).write(table);
    var sign = java.security.MessageDigest.getInstance("SHA-256");
    var facts = new ArrayList<String>();
    for (String path : System.getProperty("java.class.path").split(java.io.File.pathSeparator)) {
      var f = new java.io.File(path);
      if (f.isFile()) facts.add(f.getName() + " " + f.length() + " " + f.lastModified());
    }
    try (var code = Asked.class.getResourceAsStream("Asked.class")) {
      sign.update(code.readAllBytes());
    }
    for (var s : Block.BLOCK_STATE_REGISTRY) facts.add(s.toString());
    BuiltInRegistries.BLOCK.getTags().map(t -> t.key().location() + " " + t.stream().map(b -> BuiltInRegistries.BLOCK.getKey(b.value()).toString()).sorted().toList()).sorted().forEach(facts::add);
    for (String f : facts) sign.update(f.getBytes(java.nio.charset.StandardCharsets.UTF_8));
    var file = java.nio.file.Path.of(folder, "asked-" + HexFormat.of().formatHex(sign.digest(), 0, 12) + ".json");
    if (java.nio.file.Files.exists(file)) return JsonParser.parseString(java.nio.file.Files.readString(file)).getAsJsonObject();
    var trees = new Asked(level).write(table);
    // Another process may write the same file.
    var fresh = java.nio.file.Files.createTempFile(java.nio.file.Path.of(folder), "asked", null);
    java.nio.file.Files.writeString(fresh, trees.toString());
    java.nio.file.Files.move(fresh, file, java.nio.file.StandardCopyOption.ATOMIC_MOVE);
    return trees;
  }

  /** Writes the trees, see {@code src/asked.blood}. {@code table}: the numbers that the engine gives to states. */
  JsonObject write(LightTable table) {
    int n = all.length;
    int[] of = new int[n];
    for (int i = 0; i < n; i++) of[table.number[i] & 0xffff] = i;
    List<Node> order = new ArrayList<>();
    var number = new IdentityHashMap<Node, Integer>();
    for (Node[] r : roots) for (Node q : r) if (q != null) visit(q, order, number);
    var used = new LinkedHashMap<Split, Integer>();
    for (Node q : order) if (q.split != null) used.putIfAbsent(q.split, used.size());
    // States that no split tells apart are one class.
    int[] classes = new int[n];
    int count = 1;
    for (var s : used.keySet()) {
      var pairs = new HashMap<Integer, Integer>();
      for (int i = 0; i < n; i++) classes[i] = pairs.computeIfAbsent(classes[i] << 8 | s.of[i] & 255, k -> pairs.size());
      count = pairs.size();
    }
    int[] stands = new int[count];
    for (int i = 0; i < n; i++) stands[classes[i]] = i;
    join(stands);
    order.clear();
    number.clear();
    for (Node[] r : roots) for (Node q : r) if (q != null) visit(q, order, number);
    var out = new JsonObject();
    var list = new JsonArray();
    for (int i = 0; i < n; i++) list.add(classes[of[i]]);
    out.add("classes", list);
    out.addProperty("many", count);
    list = new JsonArray();
    for (var s : used.keySet()) for (int c : stands) list.add(s.of[c] & 255);
    out.add("splits", list);
    list = new JsonArray();
    for (Node q : order) {
      if (q.isAnswer()) {
        list.add(0);
        int what = (int) q.answer & 0xffff, way = (int) q.answer >> 16 & 3;
        list.add(q.answer == UNSURE ? 3 : way);
        list.add(way == 2 ? table.number[what] & 0xffff : what);
        list.add((int) (q.answer >> 20) & 0xfff);
      } else {
        list.add(q.split == null ? q.bound < 0 ? 3 : 2 : 1);
        list.add(q.split == null ? 0 : q.cell);
        list.add(q.split == null ? 0 : used.get(q.split));
        list.add(q.next.length);
        for (Node k : q.next) list.add(number.get(k));
      }
    }
    out.add("nodes", list);
    list = new JsonArray();
    for (int i = 0; i < n; i++) for (int side = 0; side < 7; side++) list.add(roots[of[i]][side] == null ? -1 : number.get(roots[of[i]][side]));
    out.add("roots", list);
    return out;
  }

  /**
   * Most blocks ask the same whatever side the new neighbour is on, only in another order, because the neighbour is asked about
   * first. Such sides get one tree, so that the engine has to go through it only once.
   */
  private void join(int[] stands) {
    var groups = new IdentityHashMap<Split, BitSet[]>();
    Map<List<Integer>, Boolean> known = new HashMap<>();
    Node nothing = answer(SAME);
    for (Node[] r : roots) {
      for (int side = 1; side < LIVES; side++) {
        for (int before = 0; before < side && r[side] != null; before++) {
          Node a = r[before], b = r[side];
          if (a == null || a == b || a == nothing || b == nothing || a.isAnswer() || b.isAnswer()) continue;
          int[] left = {20_000};
          if (known.computeIfAbsent(List.of(System.identityHashCode(a), System.identityHashCode(b)), k -> same(a, b, new BitSet[CELLS], stands, groups, left))) r[side] = a;
        }
      }
    }
  }

  /** Whether two trees give the same answer for all states that may still stand at each place. No, if that takes too long to find out. */
  private static boolean same(Node a, Node b, BitSet[] may, int[] stands, Map<Split, BitSet[]> groups, int[] left) {
    if (a == b) return true;
    if (--left[0] < 0) return false;
    if (a.isAnswer() && b.isAnswer()) return a.answer == b.answer;
    boolean first = !a.isAnswer();
    Node ask = first ? a : b;
    if (ask.split == null) return false;
    var all = groups.computeIfAbsent(ask.split, s -> {
      var g = new BitSet[256];
      for (int c = 0; c < stands.length; c++) {
        int k = s.of[stands[c]] & 255;
        if (g[k] == null) g[k] = new BitSet();
        g[k].set(c);
      }
      return g;
    });
    var was = may[ask.cell];
    boolean good = true;
    for (int g = 0; g < ask.next.length && good; g++) {
      if (all[g] == null) continue;
      var now = (BitSet) all[g].clone();
      if (was != null) now.and(was);
      if (now.isEmpty()) continue;
      may[ask.cell] = now;
      good = same(first ? ask.next[g] : a, first ? b : ask.next[g], may, stands, groups, left);
    }
    may[ask.cell] = was;
    return good;
  }

  private static void visit(Node n, List<Node> order, Map<Node, Integer> number) {
    if (number.containsKey(n)) return;
    number.put(n, order.size());
    order.add(n);
    if (!n.isAnswer()) for (Node k : n.next) visit(k, order, number);
  }

  /** Asks and says how long it took. */
  public static void main(String[] a) throws Exception {
    var rig = new Rig(java.nio.file.Path.of("").toAbsolutePath(), 1, 0);
    var table = new LightTable();
    for (int turn = 0; turn < 3; turn++) {
      var threads = java.lang.management.ManagementFactory.getOperatingSystemMXBean();
      long cpu = ((com.sun.management.OperatingSystemMXBean) threads).getProcessCpuTime(), start = System.nanoTime();
      var asked = new Asked(rig.level("overworld"));
      double wall = (System.nanoTime() - start) / 1e9, work = (((com.sun.management.OperatingSystemMXBean) threads).getProcessCpuTime() - cpu) / 1e9;
      var text = asked.write(table).toString();
      long states = Arrays.stream(asked.roots).filter(r -> Arrays.asList(r).contains(null)).count();
      System.out.printf("ASKED %d questions in %.2f s, %.1f s of all threads; %d states look different, %d splits, %d nodes, %d KB; %d of %d states without a tree: %s%n",
          asked.questions.get(), wall, work, asked.some.length, asked.splits.size(), asked.nodes.size(), text.length() / 1024, states, asked.all.length, asked.refused);
    }
    Runtime.getRuntime().halt(0);
  }
}
