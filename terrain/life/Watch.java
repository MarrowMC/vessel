import java.lang.classfile.*;
import java.lang.classfile.instruction.*;
import java.lang.constant.*;
import java.lang.instrument.*;
import java.nio.charset.StandardCharsets;
import java.security.ProtectionDomain;
import java.util.*;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.function.*;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.chunk.ChunkAccess;

/**
 * Watches the game decorate: in which order chunks get their features, and which parts of the features
 * run how often and for how long. Loaded with {@code -javaagent}.
 *
 * It changes one thing the game computes: {@code Math.sin} and its like become {@code StrictMath.sin}. Java
 * lets each processor round them in its own way, so the game itself makes slightly different worlds on
 * different machines, see README.md. The engine follows the one answer that is the same everywhere. With
 * the option {@code own-math} the game keeps its own, to count what differs.
 */
public final class Watch {
  private static final String GEN = "net/minecraft/world/level/levelgen/";
  /** Where the parts are, and the methods in which each spends its time. */
  private static final Map<String, Set<String>> PARTS = Map.of(
      GEN + "feature/", Set.of("place"),
      GEN + "feature/stateproviders/", Set.of("getState", "getOptionalState"),
      GEN + "feature/foliageplacers/", Set.of("createFoliage"),
      GEN + "feature/trunkplacers/", Set.of("placeTrunk"),
      GEN + "feature/treedecorators/", Set.of("place"),
      GEN + "feature/rootplacers/", Set.of("placeRoots"),
      GEN + "placement/", Set.of("modify"),
      GEN + "blockpredicates/", Set.of("test"),
      GEN + "structure/", Set.of("postProcess", "findGenerationPoint", "place"),
      GEN + "structure/structures/", Set.of("postProcess", "findGenerationPoint"));

  /** Whole steps of the chunk generator. */
  static final List<String> STEPS = List.of("applyBiomeDecoration", "createStructuresForSets", "createReferences");

  record Decorated(ChunkAccess chunk, String dimension, long from, long to) {}

  static final ConcurrentLinkedQueue<Decorated> order = new ConcurrentLinkedQueue<>();
  static volatile boolean timing;

  static final class Tally {
    /** Nanoseconds: {@code self} without the parts called from here, {@code all} with them. */
    long calls, called, self, all;

    /** Time of its own without what watching costs. */
    double honest() {
      return Math.max(0, self - calls * inside - called * outside);
    }
  }

  static final class Clock {
    final Object[] what = new Object[256];
    final long[] start = new long[256], inner = new long[256];
    final int[] called = new int[256];
    final Map<Object, Tally> tallies = new HashMap<>();
    int depth;
  }

  static final ConcurrentLinkedQueue<Clock> clocks = new ConcurrentLinkedQueue<>();
  private static final ThreadLocal<Clock> clock = ThreadLocal.withInitial(() -> {
    var c = new Clock();
    clocks.add(c);
    return c;
  });

  // ---- called by the patched game ----

  /** {@code what} is the part itself; a placed feature stands for itself, everything else for its class. */
  public static void enter(Object what) {
    var c = clock.get();
    c.what[c.depth] = what;
    c.inner[c.depth] = 0;
    c.called[c.depth] = 0;
    c.start[c.depth++] = timing ? System.nanoTime() : 0;
  }

  public static void exit() {
    var c = clock.get();
    int d = --c.depth;
    if (!timing || c.start[d] == 0) return;
    long all = System.nanoTime() - c.start[d];
    if (d > 0) {
      c.inner[d - 1] += all;
      c.called[d - 1]++;
    }
    Object what = c.what[d] instanceof net.minecraft.world.level.levelgen.placement.PlacedFeature || c.what[d] instanceof String ? c.what[d] : c.what[d].getClass();
    var t = c.tallies.computeIfAbsent(what, k -> new Tally());
    t.calls++;
    t.called += c.called[d];
    t.self += all - c.inner[d];
    boolean nested = false;
    for (int i = 0; i < d; i++) nested |= c.what[i].getClass() == c.what[d].getClass();
    if (!nested || what == c.what[d]) t.all += all;
  }

  /** What one watched call adds to its own time, and what it adds to its caller's. */
  static volatile double inside, outside;

  static void calibrate() {
    inside = outside = 0;
    for (int round = 0; round < 20; round++) {
      timing = true;
      enter("outer");
      for (int i = 0; i < 100_000; i++) {
        enter("empty");
        exit();
      }
      exit();
      timing = false;
      var all = clock.get().tallies;
      inside = (double) all.get("empty").self / 100_000;
      outside = (double) all.get("outer").self / 100_000;
      all.clear();
    }
  }

  /** The sums of all threads since the last call. Only when the game is idle. */
  static Map<Object, Tally> take() {
    Map<Object, Tally> sum = new HashMap<>();
    for (var c : clocks) {
      c.tallies.forEach((k, v) -> {
        var t = sum.computeIfAbsent(k, x -> new Tally());
        t.calls += v.calls;
        t.called += v.called;
        t.self += v.self;
        t.all += v.all;
      });
      c.tallies.clear();
    }
    return sum;
  }

  public static void decorated(ChunkAccess chunk, net.minecraft.world.level.WorldGenLevel level, long from) {
    Hook.other();
    order.add(new Decorated(chunk, level.getLevel().dimension().identifier().getPath(), from, System.nanoTime()));
  }

  // ---- the agent ----

  private static final ClassDesc ME = ClassDesc.of("Watch");
  private static final ClassDesc HOOK = ClassDesc.of("Hook");
  private static final MethodTypeDesc VOID = MethodTypeDesc.of(ConstantDescs.CD_void);
  private static final ClassDesc CHUNK = ClassDesc.of("net.minecraft.world.level.chunk.ChunkAccess");
  private static final ClassDesc LEVEL = ClassDesc.of("net.minecraft.world.level.WorldGenLevel");

  public static void premain(String args, Instrumentation instrumentation) {
    instrumentation.addTransformer(new ClassFileTransformer() {
      @Override
      public byte[] transform(ClassLoader loader, String name, Class<?> c, ProtectionDomain d, byte[] bytes) {
        if (name == null || loader == null) return null;
        try {
          boolean time = "time".equals(args);
          if (!"own-math".equals(args) && new String(bytes, StandardCharsets.ISO_8859_1).contains("java/lang/Math") && (name.startsWith("net/minecraft/world/level/") || name.equals("net/minecraft/util/Mth"))) bytes = strict(loader, bytes);
          if (name.equals("net/minecraft/world/level/chunk/ChunkGenerator")) {
            bytes = generator(loader, bytes);
            if (time) for (String step : STEPS) bytes = around(loader, bytes, m -> m.methodName().equalsString(step), code -> code.ldc(step));
            return bytes;
          }
          if (name.equals(GEN + "structure/StructureStart")) {
            return tool(loader).transformClass(tool(loader).parse(bytes), ClassTransform.transformingMethodBodies(m -> m.methodName().equalsString("placeInChunk"), hooked(code -> code.aload(0).aload(1).aload(6).invokestatic(HOOK, "structure", MethodTypeDesc.of(ConstantDescs.CD_void, ClassDesc.of("net.minecraft.world.level.levelgen.structure.StructureStart"), LEVEL, ClassDesc.of("net.minecraft.world.level.ChunkPos"))), code -> {})));
          }
          if (!time && name.equals(GEN + "placement/FeaturePlacer")) {
            var type = MethodTypeDesc.of(ConstantDescs.CD_void, ClassDesc.of("net.minecraft.world.level.levelgen.placement.FeaturePlacer"), ClassDesc.of("net.minecraft.world.level.levelgen.placement.PlacedFeature"), ClassDesc.of("net.minecraft.util.RandomSource"), ClassDesc.of("net.minecraft.core.BlockPos"));
            return tool(loader).transformClass(tool(loader).parse(bytes), ClassTransform.transformingMethodBodies(m -> m.methodName().equalsString("placeWithBiomeCheck"),
                hooked(code -> code.aload(0).aload(1).aload(2).aload(3).invokestatic(HOOK, "before", type), code -> code.invokestatic(HOOK, "after", VOID))));
          }
          if (!time) return bytes;
          if (name.equals(GEN + "placement/FeaturePlacer")) return around(loader, bytes, m -> m.methodName().equalsString("place") && m.methodTypeSymbol().parameterCount() == 4, code -> code.aload(1));
          var methods = PARTS.get(name.substring(0, name.lastIndexOf('/') + 1));
          if (methods == null) return bytes;
          return around(loader, bytes, m -> methods.contains(m.methodName().stringValue()) && !m.flags().has(java.lang.reflect.AccessFlag.STATIC), code -> code.aload(0));
        } catch (Throwable t) {
          t.printStackTrace();
          return null;
        }
      }
    });
  }

  private static ClassFile tool(ClassLoader loader) {
    return ClassFile.of(ClassFile.ClassHierarchyResolverOption.of(ClassHierarchyResolver.ofResourceParsing(loader)));
  }

  private static final Set<String> ROUNDED = Set.of("sin", "cos", "tan", "asin", "acos", "atan", "atan2", "log", "log10", "log1p", "exp", "pow");

  private static byte[] strict(ClassLoader loader, byte[] bytes) {
    var f = tool(loader);
    return f.transformClass(f.parse(bytes), ClassTransform.transformingMethodBodies((code, e) -> {
      if (e instanceof InvokeInstruction i && i.owner().asInternalName().equals("java/lang/Math") && ROUNDED.contains(i.name().stringValue())) {
        code.invokestatic(ClassDesc.of("java.lang.StrictMath"), i.name().stringValue(), i.typeSymbol());
      } else {
        code.with(e);
      }
    }));
  }

  /** Calls {@link #enter} first, with what {@code what} puts on the stack, and {@link #exit} before every return. */
  private static byte[] around(ClassLoader loader, byte[] bytes, Predicate<MethodModel> which, Consumer<CodeBuilder> what) {
    var f = tool(loader);
    return f.transformClass(f.parse(bytes), ClassTransform.transformingMethodBodies(which.and(m -> m.code().isPresent()),
        hooked(what.andThen(code -> code.invokestatic(ME, "enter", MethodTypeDesc.of(ConstantDescs.CD_void, ConstantDescs.CD_Object))), code -> code.invokestatic(ME, "exit", VOID))));
  }

  /** Code at the start of a method and before every return. */
  private static CodeTransform hooked(Consumer<CodeBuilder> start, Consumer<CodeBuilder> end) {
    return CodeTransform.ofStateful(() -> new CodeTransform() {
      @Override
      public void atStart(CodeBuilder code) {
        start.accept(code);
      }

      @Override
      public void accept(CodeBuilder code, CodeElement e) {
        if (e instanceof ReturnInstruction) end.accept(code);
        code.with(e);
      }
    });
  }

  /** Notes when a chunk's decoration began and ended. */
  private static byte[] generator(ClassLoader loader, byte[] bytes) {
    var f = tool(loader);
    return f.transformClass(f.parse(bytes), ClassTransform.transformingMethodBodies(m -> m.methodName().equalsString("applyBiomeDecoration"), CodeTransform.ofStateful(() -> new CodeTransform() {
      int from;

      @Override
      public void atStart(CodeBuilder code) {
        from = code.allocateLocal(TypeKind.LONG);
        code.invokestatic(ClassDesc.of("java.lang.System"), "nanoTime", MethodTypeDesc.of(ConstantDescs.CD_long)).lstore(from);
      }

      @Override
      public void accept(CodeBuilder code, CodeElement e) {
        if (e instanceof ReturnInstruction) {
          code.aload(2).aload(1).lload(from).invokestatic(ME, "decorated", MethodTypeDesc.of(ConstantDescs.CD_void, CHUNK, LEVEL, ConstantDescs.CD_long));
        }
        code.with(e);
      }
    })));
  }

  static List<ChunkPos> orderOf(String dimension) {
    return order.stream().filter(d -> d.dimension.equals(dimension)).map(d -> d.chunk.getPos()).toList();
  }
}
