import java.lang.classfile.*;
import java.lang.classfile.instruction.*;
import java.lang.constant.*;
import java.lang.instrument.*;
import java.security.ProtectionDomain;
import java.util.function.Consumer;

/**
 * DEMONSTRATION ONLY. Puts the engine into a real 26.4.1 server, to measure whole chunks. Marrow would
 * do this with its own hooks; {@code README.md} says which.
 */
public final class Agent {
  private static final ClassDesc HOOKS = ClassDesc.of("Hooks");
  private static final String LEVELGEN = "net.minecraft.world.level.levelgen.";
  private static final ClassDesc AQUIFER = ClassDesc.of(LEVELGEN + "Aquifer");
  private static final ClassDesc RANDOM = ClassDesc.of(LEVELGEN + "RandomState");
  private static final ClassDesc VOLUME = ClassDesc.of(LEVELGEN + "densityfunction.DensityVolume");
  private static final ClassDesc FIELDS = ClassDesc.of("net.minecraft.util.context.ContextMap");
  private static final ClassDesc MAP = ClassDesc.of("net.minecraft.server.level.ChunkMap");
  private static final ClassDesc ACCESS = ClassDesc.of("net.minecraft.world.level.chunk.ChunkAccess");
  private static final ClassDesc BIOMES = ClassDesc.of("net.minecraft.world.level.biome.BiomeSource");
  private static final ClassDesc BLENDER = ClassDesc.of(LEVELGEN + "blending.Blender");
  private static final ClassDesc STRUCTURES = ClassDesc.of("net.minecraft.world.level.StructureManager");
  private static final ClassDesc REGION = ClassDesc.of("net.minecraft.server.level.WorldGenRegion");
  private static final ClassDesc CLIMATE = ClassDesc.of("net.minecraft.world.level.biome.Climate").nested("Sampler");
  private static final ClassDesc RESOLVER = ClassDesc.of("net.minecraft.world.level.biome.NoiseBiomeResolver");
  private static final ClassDesc CELLS = ClassDesc.of("net.minecraft.world.level.biome.CachedChunkBiomeResolver");
  private static final ClassDesc PALETTED = ClassDesc.of("net.minecraft.world.level.chunk.PalettedContainer");
  private static final ClassDesc PALETTED_RO = ClassDesc.of("net.minecraft.world.level.chunk.PalettedContainerRO");
  private static final ClassDesc VEIN = ClassDesc.of(LEVELGEN + "material.rule.OreVeinRule");
  private static final ClassDesc CONTEXT = ClassDesc.of(LEVELGEN + "material.MaterialRuleContext");
  private static final ClassDesc EVALUATOR = ClassDesc.of(LEVELGEN + "material.rule.RuleEvaluator");
  private static final ClassDesc I = ConstantDescs.CD_int;

  public static void premain(String args, Instrumentation instrumentation) {
    instrumentation.addTransformer(new ClassFileTransformer() {
      @Override
      public byte[] transform(ClassLoader loader, String name, Class<?> c, ProtectionDomain d, byte[] bytes) {
        if (name == null || loader == null) return null;
        try {
          return switch (name) {
            case "net/minecraft/world/level/levelgen/NoiseChunk" -> noiseChunk(loader, bytes);
            case "net/minecraft/world/level/levelgen/material/rule/OreVeinRule" -> patch(loader, bytes, "compile", EVALUATOR, code -> {
              code.aload(0).aload(1).invokestatic(HOOKS, "vein", MethodTypeDesc.of(EVALUATOR, VEIN, CONTEXT));
              returnIfSet(code);
            });
            case "net/minecraft/world/level/biome/MultiNoiseBiomeSource", "net/minecraft/world/level/biome/BiomeSource" -> patch(loader, bytes, "createResolverForChunk", RESOLVER, code -> {
              code.aload(0).aload(1).iload(2).iload(3).iload(4).iload(5).iload(6).iload(7);
              code.invokestatic(HOOKS, "biomes", MethodTypeDesc.of(RESOLVER, BIOMES, CLIMATE, I, I, I, I, I, I));
              returnIfSet(code);
            });
            case "net/minecraft/world/level/biome/CachedChunkBiomeResolver" -> {
              byte[] filled = patch(loader, bytes, "fill", ConstantDescs.CD_void, code -> {
                Label vanilla = code.newLabel();
                code.aload(0).aload(1).lload(2).invokestatic(HOOKS, "cells", MethodTypeDesc.of(ConstantDescs.CD_boolean, CELLS, RESOLVER, ConstantDescs.CD_long));
                code.ifeq(vanilla).return_().labelBinding(vanilla);
              });
              yield patch(loader, filled, "fillSection", PALETTED, code -> {
                code.aload(0).aload(1).iload(2).iload(3).iload(4);
                code.invokestatic(HOOKS, "section", MethodTypeDesc.of(PALETTED, CELLS, PALETTED_RO, I, I, I));
                returnIfSet(code);
              });
            }
            case "net/minecraft/server/level/ChunkMap" -> atReturn(loader, bytes, "<init>", ReturnInstruction.class, code ->
              code.aload(0).invokestatic(HOOKS, "level", MethodTypeDesc.of(ConstantDescs.CD_void, MAP)));
            case "net/minecraft/world/level/levelgen/NoiseBasedChunkGenerator" -> patch(loader, bytes, "buildTerrain", ACCESS, code -> {
              code.aload(1).aload(2).aload(3).aload(4).aload(5);
              code.invokestatic(HOOKS, "terrain", MethodTypeDesc.of(ConstantDescs.CD_boolean, ACCESS, BLENDER, RANDOM, STRUCTURES, REGION));
              chunkIfTrue(code);
            });
            case "net/minecraft/world/level/chunk/status/ChunkStatusTasks" -> {
              byte[] told = atReturn(loader, bytes, "lambda$buildTerrain$0", ReturnInstruction.class, code ->
                code.dup().invokestatic(HOOKS, "built", MethodTypeDesc.of(ConstantDescs.CD_void, ACCESS)));
              yield patchNamed(loader, told, "lambda$buildTerrain$0", code -> {
                code.aload(1).invokestatic(HOOKS, "measured", MethodTypeDesc.of(ConstantDescs.CD_boolean, ACCESS));
                chunkIfTrue(code);
              });
            }
            default -> null;
          };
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

  private static void returnIfSet(CodeBuilder code) {
    Label vanilla = code.newLabel();
    code.dup().ifnull(vanilla).areturn().labelBinding(vanilla).pop();
  }

  /** Ends the method with the chunk in its first parameter if the answer is true. */
  private static void chunkIfTrue(CodeBuilder code) {
    Label vanilla = code.newLabel();
    code.ifeq(vanilla).aload(1).areturn().labelBinding(vanilla);
  }

  private static byte[] patchNamed(ClassLoader loader, byte[] bytes, String method, Consumer<CodeBuilder> start) {
    ClassFile f = tool(loader);
    return f.transformClass(f.parse(bytes), ClassTransform.transformingMethodBodies(m -> m.methodName().equalsString(method), atStart(start)));
  }

  /** Adds code to the start of a method that returns {@code type}. */
  private static byte[] patch(ClassLoader loader, byte[] bytes, String method, ClassDesc type, Consumer<CodeBuilder> start) {
    ClassFile f = tool(loader);
    return f.transformClass(f.parse(bytes), ClassTransform.transformingMethodBodies(
        m -> m.methodName().equalsString(method) && m.methodTypeSymbol().returnType().equals(type) && !m.flags().has(java.lang.reflect.AccessFlag.SYNTHETIC),
        atStart(start)));
  }

  private static CodeTransform atStart(Consumer<CodeBuilder> start) {
    return CodeTransform.ofStateful(() -> new CodeTransform() {
      private boolean done;

      @Override
      public void accept(CodeBuilder code, CodeElement e) {
        if (!done && e instanceof Instruction) {
          done = true;
          start.accept(code);
        }
        code.with(e);
      }
    });
  }

  private static byte[] atReturn(ClassLoader loader, byte[] bytes, String method, Class<?> what, Consumer<CodeBuilder> extra) {
    ClassFile f = tool(loader);
    return f.transformClass(f.parse(bytes), ClassTransform.transformingMethodBodies(
        m -> m.methodName().equalsString(method) && !m.methodTypeSymbol().returnType().equals(ClassDesc.of("java.util.concurrent.CompletableFuture")),
        (code, e) -> {
          if (what.isInstance(e)) extra.accept(code);
          code.with(e);
        }));
  }

  private static byte[] noiseChunk(ClassLoader loader, byte[] bytes) {
    ClassFile f = tool(loader);
    ClassTransform calls = ClassTransform.transformingMethodBodies(m -> m.methodName().equalsString("<init>"), (code, e) -> {
      if (e instanceof InvokeInstruction i) {
        String owner = i.owner().asInternalName(), name = i.name().stringValue();
        if (owner.equals("net/minecraft/world/level/levelgen/Aquifer$Config") && name.equals("create")) {
          code.invokestatic(HOOKS, "aquifer", i.typeSymbol().insertParameterTypes(0, AQUIFER.nested("Config")));
          return;
        }
        if (owner.endsWith("DensitySampler$Bound") && name.equals("sampleVolume")) {
          code.invokestatic(HOOKS, "density", i.typeSymbol().insertParameterTypes(0, i.owner().asSymbol()));
          return;
        }
        code.with(e);
        if (owner.equals("java/lang/Object") && name.equals("<init>")) {
          code.aload(1).aload(2).aload(3).invokestatic(HOOKS, "begin", MethodTypeDesc.of(ConstantDescs.CD_void, RANDOM, VOLUME, FIELDS));
        }
        return;
      }
      code.with(e);
    });
    ClassTransform close = ClassTransform.transformingMethodBodies(m -> m.methodName().equalsString("close"),
        atStart(code -> code.invokestatic(HOOKS, "end", MethodTypeDesc.of(ConstantDescs.CD_void))));
    for (ClassTransform t : java.util.List.of(calls, close)) bytes = f.transformClass(f.parse(bytes), t);
    return bytes;
  }
}
