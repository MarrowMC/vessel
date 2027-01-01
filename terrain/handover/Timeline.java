import java.lang.management.ManagementFactory;
import java.lang.management.ThreadMXBean;
import java.util.Arrays;

/**
 * DEMONSTRATION ONLY. When the chunks of a jump reach each step on their way to a player, and how long the server's
 * ticks get meanwhile. The same for the game's own way and for ours.
 */
public final class Timeline {
  static final int ASKED = 0, LIVE = 1, TICKING = 2, SENT = 3;
  private static final String[] NAMES = {"ticket", "live", "ticking", "sent"};

  private static final long[][] times = new long[NAMES.length][1 << 14];
  private static final int[] counts = new int[NAMES.length];
  private static final ThreadMXBean clock = ManagementFactory.getThreadMXBean();
  private static long start, tickStart, longestTick, longestGap, busy, busyAtEnd;

  static void begin() {
    Arrays.fill(counts, 0);
    longestTick = longestGap = 0;
    start = System.nanoTime();
    busy = clock.getCurrentThreadCpuTime();
  }

  /** Main thread only. */
  public static void mark(int step) {
    if (counts[step] == times[step].length) return;
    times[step][counts[step]++] = System.nanoTime();
    if (step == SENT) busyAtEnd = clock.getCurrentThreadCpuTime();
  }

  public static void tickStarts() {
    long now = System.nanoTime();
    longestGap = Math.max(longestGap, now - Math.max(tickStart, start));
    tickStart = now;
  }

  public static void tickEnds() {
    longestTick = Math.max(longestTick, System.nanoTime() - Math.max(tickStart, start));
  }

  static double millis(long time) {
    return (time - start) / 1e6;
  }

  /** The time after which the player had been sent {@code chunks}. */
  static double sent(int chunks) {
    return counts[SENT] < chunks ? Double.NaN : millis(times[SENT][chunks - 1]);
  }

  static void print() {
    for (int i = 0; i < NAMES.length; i++) {
      int n = counts[i];
      if (n > 0) System.out.printf("    %-8s %5d times, first %6.1f ms, half %6.1f, last %6.1f%n", NAMES[i], n, millis(times[i][0]), millis(times[i][n / 2]), millis(times[i][n - 1]));
    }
    System.out.printf("    longest tick %.1f ms, longest time from tick to tick %.1f ms, main thread busy %.1f ms%n",
        longestTick / 1e6, longestGap / 1e6, (busyAtEnd - busy) / 1e6);
  }
}
