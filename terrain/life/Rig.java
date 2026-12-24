import java.nio.*;
import java.nio.channels.FileChannel;
import java.nio.file.*;
import java.util.*;
import java.util.concurrent.*;
import java.util.function.Supplier;
import net.minecraft.core.SectionPos;
import net.minecraft.core.registries.Registries;
import net.minecraft.resources.*;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.*;
import net.minecraft.world.level.*;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.chunk.*;
import net.minecraft.world.level.chunk.status.ChunkStatus;

/**
 * The real dedicated server of 26.4.1 in this process, frozen: chunks are generated in full by the
 * game's own pipeline, but nothing ticks, so their blocks are exactly what generation left.
 */
final class Rig {
  static final String[] DIMENSIONS = {"overworld", "the_nether", "the_end"};
  final MinecraftServer server;

  /** Starts a server in {@code folder}; port 0 takes any free one. Needs {@code --add-opens java.base/java.lang=ALL-UNNAMED}. */
  Rig(Path folder, long seed, int port) throws Exception {
    Files.createDirectories(folder);
    if (!folder.toRealPath().equals(Path.of("").toRealPath())) throw new IllegalArgumentException("start this program in the folder of the server");
    Files.writeString(folder.resolve("eula.txt"), "eula=true\n");
    Files.writeString(folder.resolve("server.properties"), "generate-structures=" + System.getProperty("structures", "true") + "\nlevel-seed=" + seed + "\nonline-mode=false\nserver-port=" + port
        + "\nview-distance=2\nsimulation-distance=2\nmax-tick-time=-1\npause-when-empty-seconds=0\nsync-chunk-writes=false\nenable-status=false\n");
    net.minecraft.server.Main.main(new String[] {"--nogui"});
    server = find();
    while (!server.isReady()) {
      if (!server.isRunning() && server.isStopped()) throw new IllegalStateException("the server did not start");
      Thread.sleep(20);
    }
    on(() -> {
      server.tickRateManager().setFrozen(true);
      return null;
    });
  }

  /** The game keeps its server in a shutdown hook and nowhere else that is static. */
  private static MinecraftServer find() throws Exception {
    var f = Class.forName("java.lang.ApplicationShutdownHooks").getDeclaredField("hooks");
    f.setAccessible(true);
    for (int i = 0; i < 6000; i++, Thread.sleep(10)) {
      for (Object hook : List.copyOf(((Map<?, ?>) f.get(null)).keySet())) {
        if (!hook.getClass().getName().startsWith("net.minecraft")) continue;
        for (var field : hook.getClass().getDeclaredFields()) {
          field.setAccessible(true);
          if (field.get(hook) instanceof MinecraftServer s) return s;
        }
      }
    }
    throw new IllegalStateException("no server");
  }

  /** Runs work on the server's thread: only there does the game hand out chunks. */
  <T> T on(Callable<T> work) throws Exception {
    return server.submit((Supplier<T>) () -> {
      try {
        return work.call();
      } catch (Exception e) {
        throw new IllegalStateException(e);
      }
    }).get();
  }

  ServerLevel level(String name) {
    return server.getLevel(ResourceKey.create(Registries.DIMENSION, Identifier.withDefaultNamespace(name)));
  }

  /** Asks for chunks in the given order, {@code batch} at a time, and waits until each is there in full. */
  void generate(ServerLevel level, List<ChunkPos> order, int batch) throws Exception {
    // Level 33 is "full, not ticking": no block is touched after generation.
    var ticket = new Ticket(TicketType.DRAGON, 33);
    for (int i = 0; i < order.size(); i += batch) {
      var part = order.subList(i, Math.min(order.size(), i + batch));
      on(() -> {
        for (var p : part) level.getChunkSource().addTicket(ticket, p);
        return null;
      });
      while (!on(() -> part.stream().allMatch(p -> level.getChunkSource().getChunkNow(p.x(), p.z()) != null))) Thread.sleep(2);
    }
    // The light thread works on after the last chunk is full.
    while (level.getChunkSource().getLightEngine().hasLightWork()) Thread.sleep(5);
    level.getChunkSource().getLightEngine().waitForPendingTasks(order.getLast().x(), order.getLast().z()).get();
    Thread.sleep(200);
  }

  /** Brings chunks to a status before full and returns them. */
  Map<ChunkPos, ChunkAccess> stage(ServerLevel level, Collection<ChunkPos> which, ChunkStatus status) throws Exception {
    Map<ChunkPos, CompletableFuture<ChunkResult<ChunkAccess>>> asked = on(() -> {
      Map<ChunkPos, CompletableFuture<ChunkResult<ChunkAccess>>> all = new LinkedHashMap<>();
      var ticket = new Ticket(TicketType.DRAGON, ChunkLevel.byStatus(status));
      for (var p : which) level.getChunkSource().addTicket(ticket, p);
      for (var p : which) all.put(p, level.getChunkSource().getChunkFuture(p.x(), p.z(), status, true));
      return all;
    });
    Map<ChunkPos, ChunkAccess> out = new LinkedHashMap<>();
    for (var e : asked.entrySet()) out.put(e.getKey(), e.getValue().get().orElseThrow(() -> new IllegalStateException("no chunk " + e.getKey())));
    return out;
  }

  static List<ChunkPos> square(int x, int z, int side) {
    List<ChunkPos> all = new ArrayList<>();
    for (int i = 0; i < side; i++) for (int j = 0; j < side; j++) all.add(new ChunkPos(x + i, z + j));
    return all;
  }

  /** Block numbers of one chunk: y runs fastest, then z, then x. */
  static void blocks(ChunkAccess chunk, short[] out) {
    var sections = chunk.getSections();
    int ny = sections.length * 16;
    // To ask for a number takes long, and most blocks are like the one below.
    net.minecraft.world.level.block.state.BlockState last = null;
    short id = 0;
    for (int s = 0; s < sections.length; s++) {
      var section = sections[s];
      for (int x = 0; x < 16; x++) {
        for (int z = 0; z < 16; z++) {
          int at = (x * 16 + z) * ny + s * 16;
          for (int y = 0; y < 16; y++) {
            var state = section.getBlockState(x, y, z);
            if (state != last) {
              last = state;
              id = (short) Block.getId(state);
            }
            out[at + y] = id;
          }
        }
      }
    }
  }

  /** Writes a square of chunks: header, all blocks, then for block and sky light one flag and 2,048 bytes per section. */
  static void dump(ServerLevel level, int x, int z, int side, Path file) throws Exception {
    int ny = level.getHeight(), light = ny / 16 + 2;
    var engine = level.getChunkSource().getLightEngine();
    try (var out = FileChannel.open(file, StandardOpenOption.CREATE, StandardOpenOption.WRITE, StandardOpenOption.TRUNCATE_EXISTING)) {
      var head = ByteBuffer.allocate(32).order(ByteOrder.LITTLE_ENDIAN);
      head.putInt(x).putInt(z).putInt(side).putInt(level.getMinY()).putInt(ny).putInt(level.dimensionType().hasSkyLight() ? 1 : 0).putInt(0).putInt(0);
      out.write(head.flip());
      short[] blocks = new short[256 * ny];
      var bytes = ByteBuffer.allocate(512 * ny).order(ByteOrder.LITTLE_ENDIAN);
      for (var p : square(x, z, side)) {
        blocks(level.getChunkSource().getChunkNow(p.x(), p.z()), blocks);
        bytes.clear();
        bytes.asShortBuffer().put(blocks);
        out.write(bytes);
      }
      var cells = ByteBuffer.allocate(light * 2049);
      for (var layer : LightLayer.values()) {
        for (var p : square(x, z, side)) {
          cells.clear();
          for (int s = 0; s < light; s++) {
            var data = engine.getLayerListener(layer).getDataLayerData(SectionPos.of(p, level.getMinSectionY() - 1 + s));
            cells.put((byte) (data == null ? 0 : 1));
            cells.put(data == null ? new byte[2048] : data.copy().getData());
          }
          out.write(cells.flip());
        }
      }
    }
  }

  void stop() {
    server.halt(true);
  }
}
