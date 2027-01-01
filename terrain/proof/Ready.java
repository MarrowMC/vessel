import java.nio.file.*;

/**
 * Tells how long a host waits for structures before the first chunk, once, in a fresh process.
 *
 * <pre>
 * Ready LIBRARY FOLDER   FOLDER keeps the shelf: the first run makes it, all later ones show the time that counts
 * </pre>
 */
public final class Ready {
  public static void main(String[] a) throws Throwable {
    var out = Starts.OUT;
    Path library = Path.of(a[0]).toAbsolutePath(), folder = Path.of(a[1]).toAbsolutePath();
    Game.boot();
    var level = new Rig(Path.of("").toAbsolutePath(), 1, 0).level("overworld");
    var table = new LightTable();
    var engine = new Engine(library);
    var natives = new Structures(library, engine);
    var programs = new long[Rig.DIMENSIONS.length];
    var dimensions = new Game.Dimension[programs.length];
    for (int i = 0; i < programs.length; i++) {
      dimensions[i] = Game.Dimension.of("normal", Rig.DIMENSIONS[i], null, 1);
      programs[i] = engine.compile(Game.document(dimensions[i]).toString(), 1);
    }
    long start = System.nanoTime();
    var shelf = new Shelf(library).open(level, table, folder);
    long[] at = new long[programs.length + 1];
    at[0] = System.nanoTime();
    for (int i = 0; i < programs.length; i++) {
      natives.mason(natives.read(programs[i], shelf.handle(), Shelf.join(shelf.registries(), Structures.dimension(dimensions[i]))), 1);
      at[i + 1] = System.nanoTime();
    }
    out.printf("READY shelf %.0f ms, first dimension %.0f, all others %.0f, together %.0f%n", (at[0] - start) / 1e6, (at[1] - at[0]) / 1e6, (at[at.length - 1] - at[1]) / 1e6, (at[at.length - 1] - start) / 1e6);
    out.flush();
    Runtime.getRuntime().halt(0);
  }
}
