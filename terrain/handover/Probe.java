import java.lang.classfile.*;
import java.lang.classfile.instruction.*;
import java.lang.constant.*;
import java.lang.management.ManagementFactory;
import java.lang.management.ThreadMXBean;
import java.util.*;
import java.util.concurrent.CopyOnWriteArrayList;

/**
 * DEMONSTRATION ONLY. With {@code -Dhandover.probes} it measures the CPU time of single steps of the game, without
 * the measured steps inside them. The clock costs about half a microsecond, so sums stay a little too high.
 */
public final class Probe {
  private static final String MC = "net/minecraft/", SERVER = MC + "server/level/", CHUNK = MC + "world/level/chunk/";

  private record Step(String name, String owner, String method) {}

  private static final List<Step> STEPS = List.of(
      new Step("read file, inflate, NBT", CHUNK + "storage/RegionFileStorage", "read"),
      new Step("check version", SERVER + "ChunkMap", "upgradeChunk"),
      new Step("parse sections, palettes", CHUNK + "storage/SerializableChunkData", "parse"),
      new Step("make chunk object", CHUNK + "storage/SerializableChunkData", "read"),
      new Step("points of interest", MC + "world/entity/ai/village/poi/PoiManager", "checkConsistencyWithBlocks"),
      new Step("stages: schedule", SERVER + "ChunkGenerationTask", "runUntilWait"),
      new Step("sky sources", CHUNK + "ChunkAccess", "initializeLightSources"),
      new Step("light tasks", SERVER + "ThreadedLevelLightEngine", "runUpdate"),
      new Step("light: tell main thread", SERVER + "ServerChunkCache", "lambda$onLightUpdate$0"),
      new Step("go live", CHUNK + "status/ChunkStatusTasks", "lambda$full$0"),
      new Step("tickets, holders", SERVER + "ServerChunkCache", "runDistanceManagerUpdates"),
      new Step("start ticking", SERVER + "ChunkMap", "lambda$prepareTickingChunk$2"),
      new Step("entities of chunk", MC + "world/level/entity/PersistentEntitySectionManager", "updateChunkStatus"),
      new Step("send chunk", MC + "server/network/PlayerChunkSender", "sendChunk"),
      new Step("handover: build", "Handover", "build"));

  private static final ThreadMXBean clock = ManagementFactory.getThreadMXBean();
  private static final List<long[][]> all = new CopyOnWriteArrayList<>();
  /** For each step the time and the count. */
  private static final ThreadLocal<long[][]> sums = ThreadLocal.withInitial(() -> {
    long[][] s = new long[STEPS.size()][2];
    all.add(s);
    return s;
  });
  /** Steps that run now on this thread: number, start, time of the steps inside. */
  private static final ThreadLocal<ArrayDeque<long[]>> open = ThreadLocal.withInitial(ArrayDeque::new);

  static byte[] instrument(ClassFile tool, String name, byte[] bytes) {
    for (int i = 0; i < STEPS.size(); i++) {
      Step step = STEPS.get(i);
      if (!step.owner.equals(name)) continue;
      int number = i;
      MethodTypeDesc enter = MethodTypeDesc.of(ConstantDescs.CD_void, ConstantDescs.CD_int), exit = MethodTypeDesc.of(ConstantDescs.CD_void);
      bytes = tool.transformClass(tool.parse(bytes), ClassTransform.transformingMethodBodies(m -> m.methodName().equalsString(step.method), new CodeTransform() {
        @Override
        public void atStart(CodeBuilder code) {
          code.loadConstant(number).invokestatic(ClassDesc.of("Probe"), "enter", enter);
        }

        @Override
        public void accept(CodeBuilder code, CodeElement e) {
          if (e instanceof ReturnInstruction) code.invokestatic(ClassDesc.of("Probe"), "exit", exit);
          code.with(e);
        }
      }));
    }
    return bytes;
  }

  public static void enter(int step) {
    open.get().push(new long[] {step, clock.getCurrentThreadCpuTime(), 0});
  }

  public static void exit() {
    ArrayDeque<long[]> stack = open.get();
    long[] me = stack.pop();
    long time = clock.getCurrentThreadCpuTime() - me[1];
    long[] sum = sums.get()[(int) me[0]];
    sum[0] += time - me[2];
    sum[1]++;
    if (!stack.isEmpty()) stack.peek()[2] += time;
  }

  static void reset() {
    for (long[][] thread : all) for (long[] s : thread) Arrays.fill(s, 0);
  }

  static void print(int chunks) {
    for (int i = 0; i < STEPS.size(); i++) {
      long time = 0, count = 0;
      for (long[][] thread : all) {
        time += thread[i][0];
        count += thread[i][1];
      }
      if (count > 0) System.out.printf("    %-26s %8.1f us %8.2f times%n", STEPS.get(i).name, time / 1e3 / chunks, (double) count / chunks);
    }
  }
}
