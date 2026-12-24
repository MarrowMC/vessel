import java.lang.classfile.*;
import java.lang.constant.*;
import java.lang.instrument.*;
import java.security.ProtectionDomain;
import java.util.Set;

/**
 * DEMONSTRATION ONLY. Two changes to the game:
 *
 * <ul>
 *   <li>The running world answers threads that make chunks with those chunks, see {@link AtHand}.
 *   <li>Only one thread at a time works out the pieces of a fortress, a stronghold or an end city. The game counts them in fields
 *       that all threads share, so two that begin at the same moment both come out wrong. That is a mistake of the plain
 *       game, about one time in 250 when it happens, and a proof must not stumble over it.
 *   <li>Only with the argument {@code seeded}, for {@link Repeat}: what the game draws without a seed, such as the number that
 *       tells a zombie from others and how strong it is, is the same every time.
 * </ul>
 */
public final class RegionAgent {
  private static final String CACHE = "net/minecraft/server/level/ServerChunkCache", SEEDS = "net/minecraft/world/level/levelgen/RandomSupport", STRUCTURES = "net/minecraft/world/level/levelgen/structure/structures/";
  private static final Set<String> COUNTING = Set.of(STRUCTURES + "NetherFortressStructure", STRUCTURES + "StrongholdStructure", STRUCTURES + "EndCityStructure");
  private static final ClassDesc ACCESS = ClassDesc.of("net.minecraft.world.level.chunk.ChunkAccess");
  private static final MethodTypeDesc GET = MethodTypeDesc.of(ACCESS, ConstantDescs.CD_int, ConstantDescs.CD_int,
      ClassDesc.of("net.minecraft.world.level.chunk.status.ChunkStatus"), ConstantDescs.CD_boolean);

  public static void premain(String args, Instrumentation instrumentation) {
    instrumentation.addTransformer(new ClassFileTransformer() {
      @Override
      public byte[] transform(ClassLoader loader, String name, Class<?> c, ProtectionDomain d, byte[] bytes) {
        ClassFile tool = ClassFile.of(ClassFile.ClassHierarchyResolverOption.of(ClassHierarchyResolver.ofResourceParsing(loader)));
        if (COUNTING.contains(name)) return tool.transformClass(tool.parse(bytes), oneAtATime());
        if (SEEDS.equals(name) && "seeded".equals(args)) return tool.transformClass(tool.parse(bytes), oneSeed());
        return CACHE.equals(name) ? tool.transformClass(tool.parse(bytes), answers()) : null;
      }
    });
  }

  /** {@code generatePieces} waits until no other thread is in it. */
  private static ClassTransform oneAtATime() {
    return ClassTransform.transformingMethods(m -> m.methodName().equalsString("generatePieces"), (method, e) -> {
      if (e instanceof AccessFlags f) method.withFlags(f.flagsMask() | ClassFile.ACC_SYNCHRONIZED);
      else method.with(e);
    });
  }

  /** {@code generateUniqueSeed} is not unique. */
  private static ClassTransform oneSeed() {
    return ClassTransform.transformingMethodBodies(m -> m.methodName().equalsString("generateUniqueSeed"), CodeTransform.ofStateful(() -> new CodeTransform() {
      @Override
      public void atStart(CodeBuilder code) {
        code.lconst_1().lreturn();
      }

      @Override
      public void accept(CodeBuilder code, CodeElement e) {}
    }));
  }

  private static ClassTransform answers() {
    return ClassTransform.transformingMethodBodies(m -> m.methodName().equalsString("getChunk") && m.methodTypeSymbol().equals(GET), CodeTransform.ofStateful(() -> new CodeTransform() {
      @Override
      public void atStart(CodeBuilder code) {
        Label world = code.newLabel();
        code.iload(1).iload(2).invokestatic(ClassDesc.of("AtHand"), "chunk", MethodTypeDesc.of(ACCESS, ConstantDescs.CD_int, ConstantDescs.CD_int));
        code.dup().ifnull(world).areturn().labelBinding(world).pop();
      }

      @Override
      public void accept(CodeBuilder code, CodeElement e) {
        code.with(e);
      }
    }));
  }
}
