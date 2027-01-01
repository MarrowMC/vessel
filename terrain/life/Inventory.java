import java.lang.reflect.*;
import java.nio.file.*;
import java.util.*;
import java.util.stream.*;
import net.minecraft.core.*;
import net.minecraft.core.registries.*;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.levelgen.placement.PlacedFeature;

/**
 * What the data pack asks of features and structures, how often each part runs, and how long it takes.
 *
 *   Inventory FOLDER PORT PATCHES SIDE SEED...   with {@code -javaagent:watch.jar=time}
 */
public final class Inventory {
  public static void main(String[] a) throws Exception {
    Thread.currentThread().setUncaughtExceptionHandler((t, e) -> {
      e.printStackTrace();
      Runtime.getRuntime().halt(1);
    });
    int patches = Integer.parseInt(a[2]), side = Integer.parseInt(a[3]);
    var rig = new Rig(Path.of(a[0]), Long.parseLong(a[4]), Integer.parseInt(a[1]));
    var placed = rig.server.registryAccess().lookupOrThrow(Registries.PLACED_FEATURE);
    Watch.calibrate();
    System.out.printf("COST watching one call adds %.0f ns to it and %.0f ns to its caller%n", Watch.inside, Watch.outside);
    for (String name : Rig.DIMENSIONS) {
      var level = rig.level(name);
      var r = new Random(5);
      // The compiler gets a few patches to warm up on.
      for (int i = -patches / 4 - 1; i < patches; i++) {
        if (i == 0) {
          Watch.take();
          Watch.order.clear();
        }
        Watch.timing = true;
        rig.generate(level, Rig.square(r.nextInt(4000) - 2000, r.nextInt(4000) - 2000, side), 9999);
        Watch.timing = false;
      }
      var sums = Watch.take();
      long chunks = Watch.order.size();
      System.out.printf("DIM %s chunks %d%n", name, chunks);
      sums.entrySet().stream().sorted(Comparator.comparingDouble(e -> -e.getValue().honest())).forEach(e -> {
        var t = e.getValue();
        Object k = e.getKey();
        String kind = k instanceof PlacedFeature ? "placed" : k instanceof String ? "step" : group((Class<?>) k);
        String id = k instanceof PlacedFeature p ? placed.getResourceKey(p).map(x -> x.identifier().getPath()).orElse("inline") : k instanceof Class<?> c ? c.getName().substring(c.getName().lastIndexOf('.') + 1) : k.toString();
        System.out.printf("PART %s %s %s %d %.0f %.0f%n", name, kind, id, t.calls, t.honest() / 1000, t.all / 1000.0);
      });
      System.out.flush();
    }
    pack(rig.server.registryAccess());
    System.out.flush();
    Runtime.getRuntime().halt(0);
  }

  private static String group(Class<?> c) {
    return c.getPackageName().replace("net.minecraft.world.level.levelgen.", "");
  }

  /** Every type that appears anywhere in the registries for features and structures, and how often. */
  private static void pack(RegistryAccess registries) throws Exception {
    Map<String, Integer> seen = new TreeMap<>();
    Set<Object> done = Collections.newSetFromMap(new IdentityHashMap<>());
    for (var key : List.of(Registries.PLACED_FEATURE, Registries.FEATURE, Registries.STRUCTURE, Registries.STRUCTURE_SET, Registries.TEMPLATE_POOL, Registries.PROCESSOR_LIST)) {
      var registry = (Registry<?>) registries.lookupOrThrow(key);
      seen.put("registry " + key.identifier().getPath(), registry.size());
      for (Object o : registry) walk(o, seen, done);
    }
    seen.forEach((k, v) -> System.out.printf("PACK %s %d%n", k, v));
  }

  private static void walk(Object o, Map<String, Integer> seen, Set<Object> done) throws Exception {
    if (o == null || o instanceof String || o instanceof Number || o instanceof Enum<?> || o instanceof Boolean || !done.add(o)) return;
    if (o instanceof Holder<?> h) {
      if (h.isBound() && !(h.value() instanceof net.minecraft.world.level.biome.Biome)) walk(h.value(), seen, done);
    } else if (o instanceof Optional<?> p) {
      if (p.isPresent()) walk(p.get(), seen, done);
    } else if (o instanceof Iterable<?> l) {
      for (Object x : l) walk(x, seen, done);
    } else if (o instanceof Map<?, ?> m) {
      for (var e : m.entrySet()) {
        walk(e.getKey(), seen, done);
        walk(e.getValue(), seen, done);
      }
    } else if (o instanceof com.mojang.datafixers.util.Pair<?, ?> p) {
      walk(p.getFirst(), seen, done);
      walk(p.getSecond(), seen, done);
    } else if (o.getClass().getName().startsWith("net.minecraft.world.level.levelgen.") || o.getClass().getName().startsWith("net.minecraft.util.valueproviders") || o.getClass().getName().startsWith("net.minecraft.util.random")) {
      if (o.getClass().getName().contains(".levelgen.")) seen.merge(group(o.getClass()) + " " + o.getClass().getName().substring(o.getClass().getName().lastIndexOf('.') + 1), 1, Integer::sum);
      for (Class<?> c = o.getClass(); c != Object.class; c = c.getSuperclass()) {
        for (Field f : c.getDeclaredFields()) {
          if (Modifier.isStatic(f.getModifiers()) || f.getType().isPrimitive()) continue;
          f.setAccessible(true);
          walk(f.get(o), seen, done);
        }
      }
    }
  }
}
