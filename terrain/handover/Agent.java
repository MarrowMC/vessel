import java.io.InputStream;
import java.lang.classfile.*;
import java.lang.classfile.attribute.*;
import java.lang.constant.*;
import java.lang.instrument.*;
import java.lang.reflect.AccessFlag;
import java.nio.file.*;
import java.security.ProtectionDomain;
import java.util.*;
import java.util.function.Consumer;

/**
 * DEMONSTRATION ONLY. Opens the classes the handover needs and calls {@link Handover}, {@link Probe} and
 * {@link Driver} from inside a real 26.4.1 server. Marrow would do this with its own hooks; {@code README.md}
 * says which.
 *
 * <p>Run as a program it writes the opened classes into a folder, so that javac can see them.
 */
public final class Agent {
  private static final String MC = "net/minecraft/";
  private static final String SERVER = MC + "server/level/", CHUNK = MC + "world/level/chunk/", LIGHT = MC + "world/level/lighting/";

  /** Classes whose private parts are used by name. */
  private static final Set<String> OPENED = Set.of(
      SERVER + "ChunkMap", SERVER + "ChunkMap$DistanceManager", SERVER + "DistanceManager$PlayerTicketTracker",
      SERVER + "DistanceManager$FixedPlayerDistanceChunkTracker", SERVER + "ChunkHolder", SERVER + "GenerationChunkHolder", SERVER + "ServerChunkCache",
      SERVER + "ServerChunkCache$MainThreadExecutor", SERVER + "ThreadedLevelLightEngine", SERVER + "DistanceManager",
      SERVER + "ThrottlingChunkTaskDispatcher", SERVER + "ServerLevel",
      CHUNK + "PalettedContainer", CHUNK + "PalettedContainer$Data", CHUNK + "LevelChunkSection", CHUNK + "LevelChunk",
      CHUNK + "ChunkAccess", CHUNK + "Strategy", CHUNK + "LinearPalette", CHUNK + "HashMapPalette",
      CHUNK + "storage/SerializableChunkData", CHUNK + "storage/EntityStorage", CHUNK + "storage/SectionStorage",
      CHUNK + "status/ChunkStatusTasks", CHUNK + "ImposterProtoChunk", CHUNK + "storage/IOWorker", CHUNK + "storage/IOWorker$ThrowingSupplier", CHUNK + "storage/IOWorker$PendingStore", CHUNK + "storage/RegionFileStorage", CHUNK + "storage/RegionFile", CHUNK + "storage/SimpleRegionStorage",
      LIGHT + "ChunkSkyLightSources", LIGHT + "LevelLightEngine", LIGHT + "LightEngine", LIGHT + "LightEngine$QueueEntry", LIGHT + "LayerLightSectionStorage",
      LIGHT + "SkyLightSectionStorage", LIGHT + "SkyLightSectionStorage$SkyDataLayerStorageMap", LIGHT + "DataLayerStorageMap",
      MC + "world/level/entity/PersistentEntitySectionManager", MC + "world/level/levelgen/structure/StructurePiece",
      MC + "world/level/material/FlowingFluid", MC + "world/ticks/LevelChunkTicks", MC + "server/MinecraftServer", MC + "util/thread/BlockableEventLoop", MC + "network/protocol/game/ClientboundLevelChunkPacketData", MC + "server/network/PlayerChunkSender");

  private static final ClassDesc FUTURE = ClassDesc.of("java.util.concurrent.CompletableFuture");
  private static final ClassDesc MAP = type(SERVER + "ChunkMap"), POS = type(MC + "world/level/ChunkPos");
  private static final ClassDesc ACCESS = type(CHUNK + "ChunkAccess"), STATUS = type(CHUNK + "status/ChunkStatus");
  private static final ClassDesc STATES = type(CHUNK + "PalettedContainer"), BIOMES = type(CHUNK + "PalettedContainerRO");
  private static final ClassDesc V = ConstantDescs.CD_void, I = ConstantDescs.CD_int, L = ConstantDescs.CD_long, Z = ConstantDescs.CD_boolean;

  private static ClassDesc type(String internal) {
    return ClassDesc.ofInternalName(internal);
  }

  public static void main(String[] args) throws Exception {
    Path out = Path.of(args[0]);
    for (String name : OPENED) {
      try (InputStream in = Agent.class.getClassLoader().getResourceAsStream(name + ".class")) {
        Path file = out.resolve(name + ".class");
        Files.createDirectories(file.getParent());
        Files.write(file, open(tool(Agent.class.getClassLoader()), name, in.readAllBytes()));
      }
    }
  }

  public static void premain(String args, Instrumentation instrumentation) {
    boolean probes = System.getProperty("handover.probes") != null;
    instrumentation.addTransformer(new ClassFileTransformer() {
      @Override
      public byte[] transform(ClassLoader loader, String name, Class<?> c, ProtectionDomain d, byte[] bytes) {
        if (name == null || loader == null || !name.startsWith(MC)) return null;
        try {
          ClassFile tool = tool(loader);
          byte[] result = bytes;
          if (OPENED.contains(name)) result = open(tool, name, result);
          result = hook(tool, name, result);
          if (probes) result = Probe.instrument(tool, name, result);
          return result == bytes ? null : result;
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

  private static byte[] hook(ClassFile tool, String name, byte[] bytes) {
    return switch (name) {
      case SERVER + "ChunkMap" -> {
        bytes = atStart(tool, bytes, "scheduleChunkLoad", code -> {
          code.aload(0).aload(1).invokestatic(type("Handover"), "load", MethodTypeDesc.of(FUTURE, MAP, POS));
          returnIfSet(code);
        });
        for (String all : List.of("saveAllChunks", "close")) {
          bytes = atStart(tool, bytes, all, code -> code.aload(0).invokestatic(type("Saving"), "finish", MethodTypeDesc.of(V, MAP)));
        }
        yield atStart(tool, bytes, "save(Lnet/minecraft/world/level/chunk/ChunkAccess;)Z", code -> {
          code.aload(0).aload(1).invokestatic(type("Saving"), "save", MethodTypeDesc.of(Z, MAP, ACCESS));
          code.ifThen(done -> done.iconst_1().ireturn());
        });
      }
      case SERVER + "GenerationChunkHolder" -> atStart(tool, bytes, "scheduleChunkGenerationTask", code -> {
        code.aload(0).aload(1).aload(2);
        code.invokestatic(type("Handover"), "admit", MethodTypeDesc.of(FUTURE, type(SERVER + "GenerationChunkHolder"), STATUS, MAP));
        returnIfSet(code);
      });
      case SERVER + "ThreadedLevelLightEngine" -> atStart(tool, bytes, "lightChunk", code ->
          code.aload(0).aload(1).invokestatic(type("Handover"), "lit", MethodTypeDesc.of(V, type(SERVER + "ThreadedLevelLightEngine"), ACCESS)));
      case CHUNK + "status/ChunkStatusTasks" -> atStart(tool, bytes, "lambda$full$0", code ->
          code.aload(0).invokestatic(type("Capture"), "finished", MethodTypeDesc.of(V, ACCESS)));
      case SERVER + "DistanceManager$PlayerTicketTracker" -> {
        ClassDesc manager = type(SERVER + "DistanceManager");
        bytes = atStart(tool, bytes, "onLevelChange(JZZ)V", code -> {
          code.aload(0).getfield(type(name), "this$0", manager).lload(1).iload(3).iload(4);
          code.invokestatic(type("Views"), "change", MethodTypeDesc.of(Z, manager, L, Z, Z)).ifThen(CodeBuilder::return_);
        });
        yield atStart(tool, bytes, "lambda$onLevelChange$5", code ->
            code.aload(0).getfield(type(name), "this$0", manager).lload(1).invokestatic(type("Views"), "removed", MethodTypeDesc.of(V, manager, L)));
      }
      case SERVER + "ServerChunkCache" -> {
        bytes = atStart(tool, bytes, "pollTask()Z", code -> {
          code.aload(0).invokestatic(type("Views"), "poll", MethodTypeDesc.of(Z, type(name)));
          code.ifThen(done -> done.iconst_1().ireturn());
        });
        yield atStart(tool, bytes, "tick(Ljava/util/function/BooleanSupplier;Z)V", code ->
            code.aload(0).invokestatic(type("Views"), "tick", MethodTypeDesc.of(V, type(name))));
      }
      case MC + "server/MinecraftServer" -> {
        bytes = atStart(tool, bytes, "tickServer", code -> code.invokestatic(type("Timeline"), "tickStarts", MethodTypeDesc.of(V)));
        yield atStart(tool, bytes, "waitUntilNextTick", code -> code.invokestatic(type("Timeline"), "tickEnds", MethodTypeDesc.of(V))
            .aload(0).invokestatic(type("Driver"), "tick", MethodTypeDesc.of(V, type(name))));
      }
      case MC + "world/level/TicketStorage" -> atStart(tool, bytes, "addTicket(JLnet/minecraft/server/level/Ticket;)Z", mark(Timeline.ASKED));
      case CHUNK + "LevelChunk" -> atStart(tool, bytes, "runPostLoad", mark(Timeline.LIVE));
      case SERVER + "ServerLevel" -> atStart(tool, bytes, "startTickingChunk", mark(Timeline.TICKING));
      case MC + "server/network/PlayerChunkSender" -> atStart(tool, bytes, "sendChunk", mark(Timeline.SENT));
      default -> bytes;
    };
  }

  private static Consumer<CodeBuilder> mark(int step) {
    return code -> code.loadConstant(step).invokestatic(type("Timeline"), "mark", MethodTypeDesc.of(V, I));
  }

  /** Everything written by a human becomes public, and instance fields can be set. */
  private static byte[] open(ClassFile tool, String name, byte[] bytes) {
    return tool.transformClass(tool.parse(bytes), ClassTransform.endHandler(b -> {
      if (name.equals(CHUNK + "LevelChunkSection")) countedSection(b);
    }).andThen((b, e) -> {
      switch (e) {
        case AccessFlags f -> b.withFlags(open(f.flagsMask()));
        case InnerClassesAttribute inner -> b.with(InnerClassesAttribute.of(inner.classes().stream()
            .map(i -> InnerClassInfo.of(i.innerClass(), i.outerClass(), i.innerName(), open(i.flagsMask()))).toList()));
        case FieldModel f -> b.withField(f.fieldName(), f.fieldType(), g -> {
          int flags = open(f.flags().flagsMask());
          g.withFlags(f.flags().has(AccessFlag.STATIC) ? flags : flags & ~ClassFile.ACC_FINAL);
          f.forEach(x -> {
            if (!(x instanceof AccessFlags)) g.with(x);
          });
        });
        case MethodModel m when !m.flags().has(AccessFlag.SYNTHETIC) && !m.methodName().equalsString("<clinit>") ->
            b.transformMethod(m, (g, x) -> {
              if (x instanceof AccessFlags f) g.withFlags(open(f.flagsMask()));
              else g.with(x);
            });
        default -> b.with(e);
      }
    }));
  }

  private static int open(int flags) {
    return flags & ~(ClassFile.ACC_PRIVATE | ClassFile.ACC_PROTECTED) | ClassFile.ACC_PUBLIC;
  }

  /** {@code new LevelChunkSection(states, biomes, filled, fluids, tickingBlocks, tickingFluids)}: the game counts instead. */
  private static void countedSection(ClassBuilder b) {
    ClassDesc self = type(CHUNK + "LevelChunkSection"), s = ConstantDescs.CD_short;
    b.withMethodBody("<init>", MethodTypeDesc.of(V, STATES, BIOMES, s, s, s, s), ClassFile.ACC_PUBLIC, code -> code
        .aload(0).invokespecial(ConstantDescs.CD_Object, "<init>", MethodTypeDesc.of(V))
        .aload(0).aload(1).putfield(self, "states", STATES)
        .aload(0).aload(2).putfield(self, "biomes", BIOMES)
        .aload(0).iload(3).putfield(self, "nonEmptyBlockCount", s)
        .aload(0).iload(4).putfield(self, "fluidCount", s)
        .aload(0).iload(5).putfield(self, "tickingBlockCount", s)
        .aload(0).iload(6).putfield(self, "tickingFluidCount", s)
        .return_());
  }

  private static void returnIfSet(CodeBuilder code) {
    Label vanilla = code.newLabel();
    code.dup().ifnull(vanilla).areturn().labelBinding(vanilla).pop();
  }

  /** {@code method} is a name, or a name with its descriptor where the name alone means several. */
  static byte[] atStart(ClassFile tool, byte[] bytes, String method, Consumer<CodeBuilder> start) {
    return tool.transformClass(tool.parse(bytes), ClassTransform.transformingMethodBodies(
        m -> m.methodName().equalsString(method) || method.equals(m.methodName().stringValue() + m.methodType().stringValue()), CodeTransform.ofStateful(() -> new CodeTransform() {
          @Override
          public void atStart(CodeBuilder code) {
            start.accept(code);
          }

          @Override
          public void accept(CodeBuilder code, CodeElement e) {
            code.with(e);
          }
        })));
  }
}
