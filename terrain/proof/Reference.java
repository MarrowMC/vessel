import java.util.*;
import net.minecraft.core.Holder;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.biome.*;
import net.minecraft.world.level.chunk.*;
import net.minecraft.util.context.ContextMap;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.levelgen.*;
import net.minecraft.world.level.levelgen.densityfunction.SamplerContext;
import net.minecraft.world.level.levelgen.material.MaterialRuleContext;
import net.minecraft.world.level.levelgen.material.rule.RuleEvaluator;

/** Chunks from the game's own classes, written with the engine's codes. */
final class Reference {
  static final int AIR = 0, SOLID = 1, SEA = 2, LAVA = 3, VEIN = 8, CONFLICT = 0x7f, FLOWS = 0x80;

  final Game.Dimension d;
  final byte[] blocks;
  final Holder<?>[] biomes;
  /** Every {@code DUG_STEP}th block and what fills it if a cave is dug there. */
  final int[] dug;
  static final int DUG_STEP = 61;

  Reference(Game.Dimension d) {
    this.d = d;
    blocks = new byte[d.volume(0, 0).size()];
    biomes = new Holder<?>[d.heights.getHeight() / 4 * 16];
    dug = new int[blocks.length / DUG_STEP];
  }

  /** The order of the loops is the game's, because the biome search remembers its last result. */
  void biomes(int cx, int cz) {
    var context = SamplerContext.builder().enableCaches().build();
    var climate = d.settings.noiseRouter().createClimateSampler(d.random.samplersWithContext(context));
    int y0 = d.heights.getMinY() >> 2, ny = d.heights.getHeight() >> 2;
    var resolver = d.biomes.createResolverForChunk(climate, cx * 4, y0, cz * 4, 4, ny, 4);
    int i = 0;
    for (int s = 0; s < ny / 4; s++) {
      for (int x = 0; x < 4; x++) {
        for (int y = 0; y < 4; y++) {
          for (int z = 0; z < 4; z++) biomes[i++] = resolver.getNoiseBiome(cx * 4 + x, y0 + s * 4 + y, cz * 4 + z);
        }
      }
    }
  }

  void blocks(int cx, int cz, Beardifier buildings) {
    var v = d.volume(cx, cz);
    ContextMap fields = buildings == null ? ContextMap.EMPTY : ContextMap.builder().set(Beardifier.CONTEXT_KEY, buildings).build();
    BlockState sea = d.settings.defaultFluid(), lava = Blocks.LAVA.defaultBlockState();
    try (NoiseChunk noise = d.noise(cx, cz, fields)) {
      var context = new MaterialRuleContext(d.random.materialSystem(), d.random, noise.volumeWithBlocks(), noise.cachingSamplers(), null, null);
      List<RuleEvaluator> rules = new ArrayList<>();
      for (var rule : d.veins) rules.add(rule.compile(context));
      for (int x = 0; x < 16; x++) {
        for (int z = 0; z < 16; z++) {
          NoiseColumn column = noise.prepareColumn(x, z);
          int bx = v.blockX(x), bz = v.blockZ(z);
          context.updateXZ(bx, bz, 0, 0);
          for (int y = 0; y < v.sizeY(); y++) {
            BlockState b = column.getBlockForIndex(y);
            int code = b == NoiseColumn.SOLID ? SOLID : b == NoiseColumn.AIR ? AIR : b == sea ? SEA : b == lava ? LAVA : 99;
            if (column.scheduleFluidUpdateForIndex(y)) code |= FLOWS;
            if (code == SOLID) code = ore(rules, context, bx, v.blockY(y), bz);
            blocks[v.indexUnchecked(x, y, z)] = (byte) code;
          }
        }
      }
      for (int i = 0; i < dug.length; i++) {
        int k = i * DUG_STEP, h = v.sizeY();
        BlockState b = noise.aquifer().computeSubstance(v.blockX(k / h / 16), v.blockY(k % h), v.blockZ(k / h % 16), 0.0);
        dug[i] = b == NoiseColumn.SOLID ? SOLID : b == NoiseColumn.AIR ? AIR : b == sea ? SEA : LAVA;
        if (noise.aquifer().shouldScheduleFluidUpdate() && dug[i] != AIR) dug[i] |= FLOWS;
      }
    }
  }

  /** The biome of every block of a chunk, from the cells of the chunk and its neighbours. */
  Holder<?>[] zoomed(int cx, int cz, NoiseBiomeResolver cells, long seed) {
    var chunk = new ProtoChunk(new ChunkPos(cx, cz), UpgradeData.EMPTY, d.heights, PalettedContainerFactory.create(Game.registries), null);
    var resolver = new CachedChunkBiomeResolver(chunk, cells, seed);
    int h = d.heights.getHeight();
    Holder<?>[] all = new Holder<?>[256 * h];
    for (int k = 0; k < all.length; k++) all[k] = resolver.getBiome(cx * 16 + k / h / 16, d.heights.getMinY() + k % h, cz * 16 + k / h % 16);
    return all;
  }

  private int ore(List<RuleEvaluator> rules, MaterialRuleContext context, int x, int y, int z) {
    int code = SOLID;
    for (int q = 0; q < rules.size(); q++) {
      context.updateY(1, 1, 0, y);
      BlockState ore = rules.get(q).tryApply(x, y, z);
      if (ore == null) continue;
      var rule = d.veins.get(q);
      int kind = ore == rule.oreBlock() ? 0 : ore == rule.rawOreBlock() ? 1 : 2;
      code = code == SOLID ? VEIN + 3 * q + kind : CONFLICT;
    }
    return code;
  }
}
