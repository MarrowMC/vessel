import java.io.*;
import java.lang.management.ManagementFactory;
import java.util.*;

import com.sun.management.ThreadMXBean;
import com.mojang.authlib.GameProfile;
import io.netty.buffer.Unpooled;
import io.netty.channel.embedded.EmbeddedChannel;
import net.minecraft.core.SectionPos;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.nbt.NbtIo;
import net.minecraft.network.*;
import net.minecraft.network.protocol.PacketFlow;
import net.minecraft.network.protocol.game.*;
import net.minecraft.server.level.*;
import net.minecraft.server.network.CommonListenerCookie;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.LightLayer;
import net.minecraft.world.level.chunk.*;
import net.minecraft.world.level.chunk.storage.SerializableChunkData;
import net.minecraft.world.level.lighting.LevelLightEngine;

/** DEMONSTRATION ONLY. What single steps cost on one thread, and how fast a player gets a view. */
final class Costs {
  private static final ThreadMXBean threads = (ThreadMXBean) ManagementFactory.getThreadMXBean();

  interface Step<A, B> {
    B run(A in) throws Exception;
  }

  /** Runs a step over all chunks in one go, so that the clock does not count. */
  static <A, B> List<B> time(String name, List<A> in, boolean print, Step<A, B> step) throws Exception {
    List<B> out = new ArrayList<>(in.size());
    long bytes = threads.getCurrentThreadAllocatedBytes(), start = threads.getCurrentThreadCpuTime();
    for (A a : in) out.add(step.run(a));
    double time = (threads.getCurrentThreadCpuTime() - start) / 1e3 / in.size(), memory = (threads.getCurrentThreadAllocatedBytes() - bytes) / 1024.0 / in.size();
    if (print) System.out.printf("  %-34s %8.1f us %8.1f KB%n", name, time, memory);
    return out;
  }

  /** The steps from disk to a chunk's data, one after the other. The chunks must have been saved. */
  static void disk(ServerLevel level, List<ChunkPos> at) throws Exception {
    var files = level.getChunkSource().chunkMap.worker.storage;
    for (int round = 0; round < 12; round++) {
      boolean last = round == 11;
      List<byte[]> raw = time("read and inflate", at, last, p -> {
        try (InputStream in = files.getRegionFile(p, false).getChunkDataInputStream(p)) {
          return in.readAllBytes();
        }
      });
      if (last) System.out.printf("  inflated %.0f KB%n", raw.stream().mapToInt(b -> b.length).average().orElse(0) / 1024);
      List<CompoundTag> tags = time("NBT", raw, last, b -> NbtIo.read(new DataInputStream(new ByteArrayInputStream(b))));
      time("parse sections and palettes", tags, last, t -> SerializableChunkData.parse(level, level.palettedContainerFactory(), t));
    }
  }

  /** From a live chunk to the wire and to a client's chunk. */
  static void send(ServerLevel level, List<LevelChunk> chunks) throws Exception {
    var codec = ClientboundLevelChunkWithLightPacket.STREAM_CODEC;
    for (int round = 0; round < 12; round++) {
      boolean last = round == 11;
      var packets = time("server: make packet", chunks, last, c -> new ClientboundLevelChunkWithLightPacket(c, level.getLightEngine(), null, null));
      var wire = time("network: write", packets, last, p -> {
        var out = new RegistryFriendlyByteBuf(Unpooled.buffer(1 << 16), level.registryAccess());
        codec.encode(out, p);
        return out;
      });
      if (last) System.out.printf("  on the wire %.1f KB before deflate%n", wire.stream().mapToInt(b -> b.readableBytes()).average().orElse(0) / 1024);
      var deflate = new java.util.zip.Deflater();
      byte[] part = new byte[8192];
      var small = time("network: deflate (not in one process)", wire, last, b -> {
        deflate.setInput(b.array(), 0, b.readableBytes());
        deflate.finish();
        int n = 0;
        while (!deflate.finished()) n += deflate.deflate(part);
        deflate.reset();
        return n;
      });
      if (last) System.out.printf("  on the wire %.1f KB after deflate%n", small.stream().mapToInt(n -> n).average().orElse(0) / 1024);
      time("client: read packet", wire, last, codec::decode);
      var copies = time("client: fill chunk", packets, last, p -> {
        LevelChunk c = new LevelChunk(level, new ChunkPos(p.x(), p.z()));
        c.replaceWithPacketData(p.x(), p.z(), p.chunkData());
        return c;
      });
      Map<Long, LightChunk> known = new HashMap<>();
      copies.forEach(c -> known.put(c.getPos().pack(), c));
      LevelLightEngine engine = new LevelLightEngine(new LightChunkGetter() {
        @Override
        public LightChunk getChunkForLighting(int x, int z) {
          return known.get(ChunkPos.pack(x, z));
        }

        @Override
        public net.minecraft.world.level.BlockGetter getLevel() {
          return level;
        }
      }, true, true);
      time("client: bring light in", packets, last, p -> {
        var light = p.lightData();
        light(engine, LightLayer.SKY, p, light.skyYMask(), light.emptySkyYMask(), light.skyUpdates().iterator());
        light(engine, LightLayer.BLOCK, p, light.blockYMask(), light.emptyBlockYMask(), light.blockUpdates().iterator());
        ChunkPos pos = new ChunkPos(p.x(), p.z());
        engine.setLightEnabled(pos, true);
        LightChunk c = known.get(pos.pack());
        for (int i = 0; i < level.getSectionsCount(); i++) engine.updateSectionStatus(SectionPos.of(pos, level.getSectionYFromSectionIndex(i)), ((LevelChunk) c).getSection(i).hasOnlyAir());
        return p;
      });
      long start = threads.getCurrentThreadCpuTime();
      engine.runLightUpdates();
      if (last) System.out.printf("  %-34s %8.1f us%n", "client: light engine, all at once", (threads.getCurrentThreadCpuTime() - start) / 1e3 / chunks.size());
    }
  }

  /** What the client does with the light of a packet. */
  private static void light(LevelLightEngine engine, LightLayer layer, ClientboundLevelChunkWithLightPacket p, BitSet full, BitSet empty, Iterator<byte[]> data) {
    for (int i = 0; i < engine.getLightSectionCount(); i++) {
      if (!full.get(i) && !empty.get(i)) continue;
      engine.queueSectionData(layer, SectionPos.of(p.x(), engine.getMinLightSection() + i, p.z()), full.get(i) ? new DataLayer(data.next().clone()) : new DataLayer());
    }
  }

  // ---- a player without a client ----

  static final class Bot {
    final ServerPlayer player;
    private final Connection connection = new Connection(PacketFlow.SERVERBOUND);
    private final EmbeddedChannel channel = new EmbeddedChannel(connection);
    private final Set<Long> has = new HashSet<>();
    int batches;

    Bot(ServerLevel level, boolean sameProcess) {
      this(level, sameProcess, null);
    }

    /** A player who joins at {@code at}, or where new players begin. */
    Bot(ServerLevel level, boolean sameProcess, ChunkPos at) {
      GameProfile profile = new GameProfile(UUID.randomUUID(), "bot");
      CommonListenerCookie cookie = CommonListenerCookie.createInitial(profile, false);
      ClientInformation usual = cookie.clientInformation();
      player = new ServerPlayer(level.getServer(), level, profile, new ClientInformation(usual.language(), 32, usual.chatVisibility(), usual.chatColors(),
          usual.modelCustomisation(), usual.mainHand(), usual.textFilteringEnabled(), usual.allowsListing(), usual.particleStatus()));
      if (at != null) player.setPos(at.x() * 16 + 8, 200, at.z() * 16 + 8);
      level.getServer().getPlayerList().placeNewPlayer(connection, player, cookie);
      player.connection.chunkSender.memoryConnection = sameProcess;
    }

    /** One tick. Takes the packets and answers as the fastest client the game allows. Returns the chunks the player has. */
    int chunks() {
      connection.tick(); // the server does this only for connections that came through its port
      channel.runPendingTasks();
      if (!channel.isOpen()) throw new IllegalStateException("the player was thrown out: " + connection.getDisconnectionDetails());
      for (Object o; (o = channel.readOutbound()) != null; ) {
        if (o instanceof ClientboundLevelChunkWithLightPacket p) has.add(ChunkPos.pack(p.x(), p.z()));
        if (o instanceof ClientboundForgetLevelChunkPacket p) has.remove(p.pos().pack());
        if (o instanceof ClientboundChunkBatchFinishedPacket) {
          batches++;
          player.connection.chunkSender.onChunkBatchReceivedByClient(net.minecraft.server.network.PlayerChunkSender.MAX_CHUNKS_PER_TICK);
        }
      }
      return has.size();
    }

    void jump(int x, int z) {
      player.teleportTo(x * 16 + 8, 200, z * 16 + 8);
      player.level().getChunkSource().move(player); // the game does this when the client agrees
      has.clear();
      batches = 0;
    }

    int wanted() {
      int[] n = {0};
      player.getChunkTrackingView().forEach(p -> n[0]++);
      return n[0];
    }
  }
}
