package com.marrow.hostcore;

import com.marrow.bridge.MarrowBridge;
import java.io.ByteArrayInputStream;
import java.io.DataInputStream;
import java.io.EOFException;
import java.io.IOException;
import java.io.InputStream;
import java.lang.invoke.MethodHandle;
import java.lang.invoke.MethodHandles;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.file.DirectoryStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.lang.ref.WeakReference;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collection;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.Executor;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ThreadFactory;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.LongSupplier;
import java.util.zip.GZIPInputStream;

/**
 * Pure Java 8 singleplayer world-load acceleration, {@code t=0} microsecond phase profiling,
 * continuous frame-1 spike counters, section-ingest proximity budgeting, and {@code saves/}
 * OS page-cache prefetch helpers for Minecraft 1.21.1.
 *
 * <p>All load-path skips are gated behind {@value #PROP_FAST_WORLD_LOAD} (default {@code true};
 * set {@code -Dmarrow.fast_world_load=false} for A/B baseline runs).
 */
public final class WorldLoadAccel {
    /** System property enabling fast singleplayer world-load skips (defaults to {@code true}). */
    public static final String PROP_FAST_WORLD_LOAD = "marrow.fast_world_load";

    /** Canonical Mojang internal name of {@code Minecraft}. */
    static final String MOJANG_MINECRAFT = "net/minecraft/client/Minecraft";
    /** Canonical Mojang internal name of {@code MinecraftServer}. */
    static final String MOJANG_MINECRAFT_SERVER = "net/minecraft/server/MinecraftServer";
    /** Canonical Mojang internal name of {@code IntegratedServer}. */
    static final String MOJANG_INTEGRATED_SERVER = "net/minecraft/client/server/IntegratedServer";
    /** Canonical Mojang internal name of {@code BlockableEventLoop}. */
    static final String MOJANG_BLOCKABLE_EVENT_LOOP = "net/minecraft/util/thread/BlockableEventLoop";
    /** Canonical Mojang internal name of {@code GameRules}. */
    static final String MOJANG_GAME_RULES = "net/minecraft/world/level/GameRules";
    /** Canonical Mojang internal name of {@code GameRules$Key}. */
    static final String MOJANG_GAME_RULES_KEY = "net/minecraft/world/level/GameRules$Key";
    /** Canonical Mojang internal name of {@code GameRules$Value}. */
    static final String MOJANG_GAME_RULES_VALUE = "net/minecraft/world/level/GameRules$Value";
    /** Canonical Mojang internal name of {@code GameRules$IntegerValue}. */
    static final String MOJANG_GAME_RULES_INT = "net/minecraft/world/level/GameRules$IntegerValue";
    /** Canonical Mojang internal name of {@code ChunkProgressListener}. */
    static final String MOJANG_CHUNK_PROGRESS = "net/minecraft/server/level/progress/ChunkProgressListener";
    /** Canonical Mojang internal name of {@code ReceivingLevelScreen}. */
    static final String MOJANG_RECEIVING_LEVEL_SCREEN = "net/minecraft/client/gui/screens/ReceivingLevelScreen";
    /** Canonical Mojang internal name of {@code SelectWorldScreen}. */
    static final String MOJANG_SELECT_WORLD_SCREEN = "net/minecraft/client/gui/screens/worldselection/SelectWorldScreen";
    /** Canonical Mojang internal name of {@code TitleScreen}. */
    static final String MOJANG_TITLE_SCREEN = "net/minecraft/client/gui/screens/TitleScreen";

    private static final String BRIDGE_INTERNAL_NAME = "com/marrow/bridge/MarrowBridge";
    private static final String DESC_PREPARE_LEVELS = "(L" + MOJANG_CHUNK_PROGRESS + ";)V";
    private static final String DESC_PUBLISH_SERVER = "(Lnet/minecraft/world/level/GameType;ZI)Z";
    private static final String DESC_DO_WORLD_LOAD =
        "(Lnet/minecraft/world/level/storage/LevelStorageSource$LevelStorageAccess;"
            + "Lnet/minecraft/server/packs/repository/PackRepository;"
            + "Lnet/minecraft/server/WorldStem;Z)V";
    private static final String DESC_GET_GAME_RULES = "()L" + MOJANG_GAME_RULES + ";";
    private static final String DESC_GET_RULE = "(L" + MOJANG_GAME_RULES_KEY + ";)L" + MOJANG_GAME_RULES_VALUE + ";";
    private static final String DESC_INT_SET = "(IL" + MOJANG_MINECRAFT_SERVER + ";)V";

    /** Phase slot index for agent {@code premain}. */
    public static final int PHASE_PREMAIN = 0;
    /** Phase slot index for native runtime initialization completion. */
    public static final int PHASE_NATIVE_INIT = 1;
    /** Phase slot index for the first rendered frame. */
    public static final int PHASE_FIRST_FRAME = 2;
    /** Phase slot index for first observation of {@code TitleScreen}. */
    public static final int PHASE_TITLE_SCREEN = 3;
    /** Phase slot index for start of a world load. */
    public static final int PHASE_WORLD_LOAD_START = 4;
    /** Phase slot index for server resources ready (before {@code loadLevel}). */
    public static final int PHASE_RESOURCES_READY = 5;
    /** Phase slot index for {@code MinecraftServer.prepareLevels} entry. */
    public static final int PHASE_PREPARE_LEVELS_START = 6;
    /** Phase slot index for {@code MinecraftServer.prepareLevels} exit. */
    public static final int PHASE_PREPARE_LEVELS_END = 7;
    /** Phase slot index for first player join in the world. */
    public static final int PHASE_PLAYER_JOIN = 8;
    /** Phase slot index for the first rendered frame with a live client level and player. */
    public static final int PHASE_FIRST_WORLD_FRAME = 9;
    /** Phase slot index for {@code ReceivingLevelScreen} dismissal. */
    public static final int PHASE_RECEIVING_SCREEN_CLOSED = 10;
    /** Total number of tracked phase slots. */
    public static final int PHASE_COUNT = 11;

    static final String[] PHASE_NAMES = new String[] {
        "premain",
        "native_init",
        "first_frame",
        "title_screen",
        "world_load_start",
        "resources_ready",
        "prepare_levels_start",
        "prepare_levels_end",
        "player_join",
        "first_world_frame",
        "receiving_screen_closed"
    };

    /** Maximum number of recent worlds warmed during a {@code SelectWorldScreen} prefetch pass. */
    static final int PREFETCH_MAX_WORLDS = 10;
    /** Maximum bytes read per file when warming OS page cache (16 MiB). */
    private static final long PREFETCH_MAX_BYTES_PER_FILE = 16L * 1024L * 1024L;
    /** Maximum total bytes read across a single prefetch pass (64 MiB). */
    private static final long PREFETCH_MAX_TOTAL_BYTES = 64L * 1024L * 1024L;
    /** Scratch buffer size for sequential {@link FileChannel} reads (256 KiB). */
    private static final int PREFETCH_BUF_BYTES = 256 * 1024;
    /** Minimum interval between automatic prefetch passes (30 seconds). */
    private static final long PREFETCH_COOLDOWN_NS = 30_000_000_000L;
    /** Maximum uncompressed bytes read when scanning {@code level.dat} for {@code SpawnX}/{@code SpawnZ}. */
    private static final int LEVEL_DAT_MAX_SCAN_BYTES = 2 * 1024 * 1024;

    private static final int NBT_END = 0;
    private static final int NBT_BYTE = 1;
    private static final int NBT_SHORT = 2;
    private static final int NBT_INT = 3;
    private static final int NBT_LONG = 4;
    private static final int NBT_FLOAT = 5;
    private static final int NBT_DOUBLE = 6;
    private static final int NBT_BYTE_ARRAY = 7;
    private static final int NBT_STRING = 8;
    private static final int NBT_LIST = 9;
    private static final int NBT_COMPOUND = 10;
    private static final int NBT_INT_ARRAY = 11;
    private static final int NBT_LONG_ARRAY = 12;

    /** Strict microsecond threshold for {@code frames_gt_16ms}. */
    public static final long SPIKE_16MS_US = 16_000L;
    /** Strict microsecond threshold for {@code frames_gt_33ms}. */
    public static final long SPIKE_33MS_US = 33_000L;
    /** Strict microsecond threshold for {@code frames_gt_100ms}. */
    public static final long SPIKE_100MS_US = 100_000L;
    private static final long[] SPIKE_REPORT_SECONDS = new long[] { 5L, 15L, 30L, 60L };

    private static final PhaseTracker GLOBAL_PHASES = new PhaseTracker();
    private static final AtomicBoolean PREFETCH_IN_FLIGHT = new AtomicBoolean();
    private static final AtomicLong LAST_PREFETCH_NS = new AtomicLong();
    private static final ThreadLocal<Boolean> ALLOW_KEYPAIR_INIT = new ThreadLocal<Boolean>();

    private static final String DESC_BRIDGE_WORLD_LOADER_LOAD =
        "(Ljava/lang/Object;Ljava/lang/Object;Ljava/lang/Object;"
            + "Ljava/util/concurrent/Executor;Ljava/util/concurrent/Executor;)"
            + "Ljava/util/concurrent/CompletableFuture;";

    private static final Object ASYNC_EXEC_LOCK = new Object();
    private static volatile ExecutorService asyncPublishExec;
    private static final Object PREWARMER_LOCK = new Object();
    private static volatile WorldStemPrewarmer activeWorldStemPrewarmer;

    private WorldLoadAccel() {}

    /**
     * Returns {@code true} when fast singleplayer world-load skips are enabled
     * ({@value #PROP_FAST_WORLD_LOAD} defaults to {@code true}; {@code "false"} or {@code "0"} disables it).
     */
    public static boolean isFastWorldLoadEnabled() {
        String raw = System.getProperty(PROP_FAST_WORLD_LOAD);
        if (raw == null || raw.isEmpty()) {
            return true;
        }
        String trimmed = raw.trim();
        return !"false".equalsIgnoreCase(trimmed) && !"0".equals(trimmed);
    }

    /** Returns the process-wide {@link PhaseTracker} anchored at agent {@code premain}. */
    public static PhaseTracker phases() {
        return GLOBAL_PHASES;
    }

    /** Marks {@link #PHASE_PLAYER_JOIN} once on the process-wide {@link PhaseTracker}. */
    public static boolean markPlayerJoin() {
        return GLOBAL_PHASES.markOnce(PHASE_PLAYER_JOIN);
    }

    /**
     * Submits an off-critical-path task (such as vanilla catalog, recipe, or tag encoding/publish)
     * onto a single low-priority daemon thread. Returns {@code null} when rejected.
     */
    public static Future<?> submitAsyncPublish(Runnable task) {
        Objects.requireNonNull(task, "task");
        ExecutorService exec = asyncPublishExec;
        if (exec == null || exec.isShutdown()) {
            synchronized (ASYNC_EXEC_LOCK) {
                exec = asyncPublishExec;
                if (exec == null || exec.isShutdown()) {
                    exec = Executors.newSingleThreadExecutor(new DaemonThreadFactory("marrow-async-publish", Thread.NORM_PRIORITY - 1));
                    asyncPublishExec = exec;
                }
            }
        }
        try {
            return exec.submit(task);
        } catch (RejectedExecutionException rejected) {
            return null;
        }
    }

    /** Shuts down the shared async publish daemon executor when the runtime stops. */
    static void shutdownAsyncPublish() {
        ExecutorService exec;
        synchronized (ASYNC_EXEC_LOCK) {
            exec = asyncPublishExec;
            asyncPublishExec = null;
        }
        if (exec != null) {
            exec.shutdownNow();
        }
    }

    /** Returns the currently installed {@link WorldStemPrewarmer}, or {@code null}. */
    static WorldStemPrewarmer worldStemPrewarmer() {
        return activeWorldStemPrewarmer;
    }

    /** Installs the active {@link WorldStemPrewarmer}. */
    static void setWorldStemPrewarmer(WorldStemPrewarmer prewarmer) {
        synchronized (PREWARMER_LOCK) {
            activeWorldStemPrewarmer = prewarmer;
        }
    }

    /** Restores {@code previous} iff {@code installed} is still active, then shuts down {@code installed}. */
    static void restoreWorldStemPrewarmerIfOwned(WorldStemPrewarmer installed, WorldStemPrewarmer previous) {
        if (installed == null) {
            return;
        }
        synchronized (PREWARMER_LOCK) {
            if (activeWorldStemPrewarmer == installed) {
                activeWorldStemPrewarmer = previous;
            }
        }
        installed.shutdown();
    }

    /** Triggers a low-priority background {@code WorldStem} pre-warm when enabled and installed. */
    public static boolean requestWorldStemPrewarm(ClassLoader gameClassLoader) {
        WorldStemPrewarmer pw = activeWorldStemPrewarmer;
        return pw != null && pw.requestPrewarm(gameClassLoader);
    }

    /** Evicts and closes any buffered unconsumed {@code WorldStem} entry on resource reload. */
    public static void invalidateWorldStemPrewarmer() {
        WorldStemPrewarmer pw = activeWorldStemPrewarmer;
        if (pw != null) {
            pw.invalidate();
        }
    }

    /** Shuts down the active {@link WorldStemPrewarmer} and closes any unconsumed resource manager. */
    public static void shutdownWorldStemPrewarmer() {
        WorldStemPrewarmer pw;
        synchronized (PREWARMER_LOCK) {
            pw = activeWorldStemPrewarmer;
            activeWorldStemPrewarmer = null;
        }
        if (pw != null) {
            pw.shutdown();
        }
    }

    private static final class DaemonThreadFactory implements ThreadFactory {
        private final String name;
        private final int priority;

        DaemonThreadFactory(String name, int priority) {
            this.name = name;
            this.priority = Math.max(Thread.MIN_PRIORITY, Math.min(Thread.MAX_PRIORITY, priority));
        }

        @Override
        public Thread newThread(Runnable r) {
            Thread t = new Thread(r, name);
            t.setDaemon(true);
            t.setPriority(priority);
            return t;
        }
    }

    /**
     * Selects up to {@code maxTake} packed dirty section keys from {@code pending} closest to
     * chunk column {@code (camCx, camCz)} (tie-broken by vertical distance from {@code camCy},
     * then key order), returning the chosen keys in ascending distance order.
     */
    public static long[] selectClosestSectionKeys(
        Collection<Long> pending,
        int camCx,
        int camCy,
        int camCz,
        int maxTake
    ) {
        if (pending == null || pending.isEmpty() || maxTake <= 0) {
            return new long[0];
        }
        int cap = Math.min(maxTake, pending.size());
        long[] keys = new long[cap];
        long[] dists = new long[cap];
        int[] yDists = new int[cap];
        int count = 0;
        for (Long boxed : pending) {
            if (boxed == null) {
                continue;
            }
            long k = boxed.longValue();
            int sx = unpackSectionX(k);
            int sy = unpackSectionY(k);
            int sz = unpackSectionZ(k);
            long dx = (long) sx - (long) camCx;
            long dz = (long) sz - (long) camCz;
            long d2 = dx * dx + dz * dz;
            int dy = Math.abs(sy - camCy);
            if (count == cap) {
                int last = cap - 1;
                if (d2 > dists[last] || (d2 == dists[last] && dy >= yDists[last])) {
                    continue;
                }
            } else {
                count++;
            }
            int pos = count - 1;
            while (pos > 0) {
                long pd = dists[pos - 1];
                int py = yDists[pos - 1];
                if (d2 < pd || (d2 == pd && dy < py)) {
                    keys[pos] = keys[pos - 1];
                    dists[pos] = pd;
                    yDists[pos] = py;
                    pos--;
                } else {
                    break;
                }
            }
            keys[pos] = k;
            dists[pos] = d2;
            yDists[pos] = dy;
        }
        return count == cap ? keys : Arrays.copyOf(keys, count);
    }

    /** Functional callback consuming a single packed section key; returns {@code false} to stop draining. */
    @FunctionalInterface
    interface SectionKeyConsumer {
        boolean accept(long key);
    }

    /**
     * Drains up to {@code maxCount} closest keys from {@code keys} (already ordered closest-first),
     * always attempting at least {@code minCount} entries (unless {@code consumer} returns {@code false})
     * and stopping once elapsed wall time exceeds or reaches {@code budgetNs}. Returns the number of
     * keys successfully accepted by {@code consumer}.
     */
    static int drainOrderedBudgeted(
        long[] keys,
        int count,
        int minCount,
        long budgetNs,
        LongSupplier clock,
        SectionKeyConsumer consumer
    ) {
        if (keys == null || count <= 0 || consumer == null) {
            return 0;
        }
        long startNs = clock.getAsLong();
        int i = 0;
        for (; i < count; i++) {
            if (i >= minCount && (clock.getAsLong() - startNs) >= budgetNs) {
                break;
            }
            if (!consumer.accept(keys[i])) {
                break;
            }
        }
        return i;
    }

    /** Packs {@code (sx, sy, sz)} using the exact bit layout shared with {@link MinecraftAdapter21}. */
    static long packSectionKey(int sx, int sy, int sz) {
        return (((long) sx & 0x3FFFFFL) << 41)
            | (((long) sz & 0x3FFFFFL) << 19)
            | ((long) sy & 0x7FFFFL);
    }

    static int unpackSectionX(long key) {
        int v = (int) ((key >>> 41) & 0x3FFFFFL);
        return (v << 10) >> 10;
    }

    static int unpackSectionZ(long key) {
        int v = (int) ((key >>> 19) & 0x3FFFFFL);
        return (v << 10) >> 10;
    }

    static int unpackSectionY(long key) {
        int v = (int) (key & 0x7FFFFL);
        return (v << 13) >> 13;
    }

    /**
     * Builds the per-runtime-class 1.21.1 world-load acceleration hook map for
     * {@link HostCoreAgent.CoreClassTransformer}. Dedicated servers and other MC versions
     * receive an empty map.
     */
    static Map<String, List<ClassFilePatcherV2.MethodHook>> buildHooks(
        int mcVersion, boolean dedicatedServer, SymbolTable symbols
    ) {
        if (dedicatedServer || mcVersion != HostAbi.MC_1_21_1 || symbols == null) {
            return Collections.emptyMap();
        }
        Map<String, List<ClassFilePatcherV2.MethodHook>> out =
            new HashMap<String, List<ClassFilePatcherV2.MethodHook>>(4);

        String srvInternal = symbols.findClass(MOJANG_MINECRAFT_SERVER);
        if (srvInternal != null && !srvInternal.isEmpty()) {
            List<ClassFilePatcherV2.MethodHook> srvHooks = new ArrayList<ClassFilePatcherV2.MethodHook>(4);
            SymbolTable.Entry initKeyPair = symbols.findMethod(MOJANG_MINECRAFT_SERVER, "initializeKeyPair", "()V");
            if (initKeyPair != null && !initKeyPair.name().isEmpty()) {
                srvHooks.add(ClassFilePatcherV2.MethodHook.headVeto(
                    initKeyPair.name(),
                    "()V",
                    BRIDGE_INTERNAL_NAME,
                    "shouldDeferKeyPair",
                    "(Ljava/lang/Object;)Z",
                    ClassFilePatcherV2.Arg.ALOAD_0
                ));
            }
            SymbolTable.Entry loadLevel = symbols.findMethod(MOJANG_MINECRAFT_SERVER, "loadLevel", "()V");
            SymbolTable.Entry prepareLevels = symbols.findMethod(
                MOJANG_MINECRAFT_SERVER, "prepareLevels", DESC_PREPARE_LEVELS
            );
            String prepDesc = resolveDesc(prepareLevels, symbols, DESC_PREPARE_LEVELS);
            if (loadLevel != null && !loadLevel.name().isEmpty()
                    && prepareLevels != null && !prepareLevels.name().isEmpty()
                    && prepDesc != null) {
                srvHooks.add(ClassFilePatcherV2.MethodHook.redirectInvoke(
                    loadLevel.name(),
                    "()V",
                    srvInternal,
                    prepareLevels.name(),
                    prepDesc,
                    BRIDGE_INTERNAL_NAME,
                    "invokePrepareLevels",
                    "(Ljava/lang/Object;Ljava/lang/Object;)V"
                ));
            }
            SymbolTable.Entry waitNext = symbols.findMethod(MOJANG_MINECRAFT_SERVER, "waitUntilNextTick", "()V");
            if (prepareLevels != null && !prepareLevels.name().isEmpty() && prepDesc != null
                    && waitNext != null && !waitNext.name().isEmpty()) {
                srvHooks.add(ClassFilePatcherV2.MethodHook.redirectInvoke(
                    prepareLevels.name(),
                    prepDesc,
                    srvInternal,
                    waitNext.name(),
                    "()V",
                    BRIDGE_INTERNAL_NAME,
                    "invokePrepareLevelsWait",
                    "(Ljava/lang/Object;)V"
                ));
            }
            SymbolTable.Entry runServer = symbols.findMethod(MOJANG_MINECRAFT_SERVER, "runServer", "()V");
            if (runServer != null && !runServer.name().isEmpty()) {
                srvHooks.add(ClassFilePatcherV2.MethodHook.beforeInvoke(
                    runServer.name(),
                    "()V",
                    "org/slf4j/Logger",
                    "warn",
                    "(Ljava/lang/String;Ljava/lang/Object;Ljava/lang/Object;)V",
                    BRIDGE_INTERNAL_NAME,
                    "onServerCantKeepUp",
                    "()V"
                ));
            }
            if (!srvHooks.isEmpty()) {
                out.put(srvInternal, Collections.unmodifiableList(srvHooks));
            }
        }

        String intInternal = symbols.findClass(MOJANG_INTEGRATED_SERVER);
        if (intInternal != null && !intInternal.isEmpty()) {
            SymbolTable.Entry publish = symbols.findMethod(
                MOJANG_INTEGRATED_SERVER, "publishServer", DESC_PUBLISH_SERVER
            );
            String pubDesc = resolveDesc(publish, symbols, DESC_PUBLISH_SERVER);
            if (publish != null && !publish.name().isEmpty() && pubDesc != null) {
                out.put(intInternal, Collections.singletonList(ClassFilePatcherV2.MethodHook.head(
                    publish.name(),
                    pubDesc,
                    BRIDGE_INTERNAL_NAME,
                    "onBeforePublishServer",
                    "(Ljava/lang/Object;)V",
                    ClassFilePatcherV2.Arg.ALOAD_0
                )));
            }
        }

        String mcInternal = symbols.findClass(MOJANG_MINECRAFT);
        if (mcInternal != null && !mcInternal.isEmpty()) {
            SymbolTable.Entry doWorldLoad = symbols.findMethod(
                MOJANG_MINECRAFT, "doWorldLoad", DESC_DO_WORLD_LOAD
            );
            String dwlDesc = resolveDesc(doWorldLoad, symbols, DESC_DO_WORLD_LOAD);
            if (doWorldLoad != null && !doWorldLoad.name().isEmpty() && dwlDesc != null) {
                List<ClassFilePatcherV2.MethodHook> mcHooks = new ArrayList<ClassFilePatcherV2.MethodHook>(2);
                mcHooks.add(ClassFilePatcherV2.MethodHook.head(
                    doWorldLoad.name(),
                    dwlDesc,
                    BRIDGE_INTERNAL_NAME,
                    "onDoWorldLoadStart",
                    "()V"
                ));
                mcHooks.add(ClassFilePatcherV2.MethodHook.redirectInvoke(
                    doWorldLoad.name(),
                    dwlDesc,
                    "java/lang/Thread",
                    "sleep",
                    "(J)V",
                    BRIDGE_INTERNAL_NAME,
                    "sleepWorldLoadPoll",
                    "(J)V"
                ));
                out.put(mcInternal, Collections.unmodifiableList(mcHooks));
            }
        }

        String wlInternal = symbols.findClass(WorldStemPrewarmer.MOJANG_WORLD_LOADER);
        SymbolTable.Entry wlLoad = symbols.findMethod(
            WorldStemPrewarmer.MOJANG_WORLD_LOADER, "load", WorldStemPrewarmer.DESC_WORLD_LOADER_LOAD
        );
        String wlLoadDesc = resolveDesc(wlLoad, symbols, WorldStemPrewarmer.DESC_WORLD_LOADER_LOAD);
        if (wlInternal != null && !wlInternal.isEmpty()
                && wlLoad != null && !wlLoad.name().isEmpty()
                && wlLoadDesc != null) {
            String wofInternal = symbols.findClass(WorldStemPrewarmer.MOJANG_WORLD_OPEN_FLOWS);
            if (wofInternal != null && !wofInternal.isEmpty()) {
                SymbolTable.Entry loadBlocking = symbols.findMethod(
                    WorldStemPrewarmer.MOJANG_WORLD_OPEN_FLOWS,
                    "loadWorldDataBlocking",
                    WorldStemPrewarmer.DESC_LOAD_WORLD_DATA_BLOCKING
                );
                String lbDesc = resolveDesc(loadBlocking, symbols, WorldStemPrewarmer.DESC_LOAD_WORLD_DATA_BLOCKING);
                if (loadBlocking != null && !loadBlocking.name().isEmpty() && lbDesc != null) {
                    out.put(wofInternal, Collections.singletonList(ClassFilePatcherV2.MethodHook.redirectInvoke(
                        loadBlocking.name(),
                        lbDesc,
                        wlInternal,
                        wlLoad.name(),
                        wlLoadDesc,
                        BRIDGE_INTERNAL_NAME,
                        "invokeWorldLoaderLoad",
                        DESC_BRIDGE_WORLD_LOADER_LOAD
                    )));
                }
            }
            String cwsInternal = symbols.findClass(WorldStemPrewarmer.MOJANG_CREATE_WORLD_SCREEN);
            if (cwsInternal != null && !cwsInternal.isEmpty()) {
                SymbolTable.Entry openFresh = symbols.findMethod(
                    WorldStemPrewarmer.MOJANG_CREATE_WORLD_SCREEN,
                    "openFresh",
                    WorldStemPrewarmer.DESC_CREATE_WORLD_OPEN_FRESH
                );
                String ofDesc = resolveDesc(openFresh, symbols, WorldStemPrewarmer.DESC_CREATE_WORLD_OPEN_FRESH);
                if (openFresh != null && !openFresh.name().isEmpty() && ofDesc != null) {
                    out.put(cwsInternal, Collections.singletonList(ClassFilePatcherV2.MethodHook.redirectInvoke(
                        openFresh.name(),
                        ofDesc,
                        wlInternal,
                        wlLoad.name(),
                        wlLoadDesc,
                        BRIDGE_INTERNAL_NAME,
                        "invokeWorldLoaderLoad",
                        DESC_BRIDGE_WORLD_LOADER_LOAD
                    )));
                }
            }
        }

        return out.isEmpty()
            ? Collections.<String, List<ClassFilePatcherV2.MethodHook>>emptyMap()
            : Collections.unmodifiableMap(out);
    }

    private static String resolveDesc(SymbolTable.Entry entry, SymbolTable symbols, String mojangDesc) {
        if (entry == null) {
            return null;
        }
        String d = entry.desc();
        if (d != null && !d.isEmpty()) {
            return d;
        }
        return remapDescriptor(mojangDesc, symbols);
    }

    private static String remapDescriptor(String desc, SymbolTable symbols) {
        StringBuilder sb = new StringBuilder(desc.length());
        int i = 0;
        int n = desc.length();
        while (i < n) {
            char c = desc.charAt(i);
            if (c == 'L') {
                int semi = desc.indexOf(';', i + 1);
                if (semi < 0) {
                    return null;
                }
                String name = desc.substring(i + 1, semi);
                String mapped = symbols.findClass(name);
                sb.append('L').append(mapped != null && !mapped.isEmpty() ? mapped : name).append(';');
                i = semi + 1;
            } else {
                sb.append(c);
                i++;
            }
        }
        return sb.toString();
    }

    /** Creates a {@link MarrowBridge.WorldLoadHook} bound to {@code symbols}, {@code phases}, and {@code diag}. */
    static MarrowBridge.WorldLoadHook createBridgeHook(
        final SymbolTable symbols,
        final PhaseTracker phases,
        final HostDiagRing diag
    ) {
        return createBridgeHook(symbols, phases, diag, null);
    }

    /** Creates a {@link MarrowBridge.WorldLoadHook} bound to {@code symbols}, {@code phases}, {@code diag}, and an optional {@link WorldStemPrewarmer}. */
    static MarrowBridge.WorldLoadHook createBridgeHook(
        final SymbolTable symbols,
        final PhaseTracker phases,
        final HostDiagRing diag,
        final WorldStemPrewarmer prewarmer
    ) {
        Objects.requireNonNull(symbols, "symbols");
        final PhaseTracker tracker = phases != null ? phases : GLOBAL_PHASES;
        return new BridgeHookImpl(symbols, tracker, diag, prewarmer);
    }

    private static final class BridgeHookImpl implements MarrowBridge.WorldLoadHook {
        private final SymbolTable symbols;
        private final PhaseTracker phases;
        private final HostDiagRing diag;
        private final WorldStemPrewarmer prewarmer;
        private volatile ServerHandles cachedHandles;
        private final Object keyPairLock = new Object();

        BridgeHookImpl(SymbolTable symbols, PhaseTracker phases, HostDiagRing diag, WorldStemPrewarmer prewarmer) {
            this.symbols = symbols;
            this.phases = phases;
            this.diag = diag;
            this.prewarmer = prewarmer;
        }

        private ServerHandles handlesFor(Object target) {
            if (target == null) {
                return cachedHandles;
            }
            ClassLoader cl = target.getClass().getClassLoader();
            ServerHandles h = cachedHandles;
            if (h != null && h.matchesLoader(cl)) {
                return h;
            }
            synchronized (this) {
                h = cachedHandles;
                if (h != null && h.matchesLoader(cl)) {
                    return h;
                }
                h = ServerHandles.resolve(cl, symbols, diag);
                cachedHandles = h;
                return h;
            }
        }

        private static boolean isIntegrated(ServerHandles h, Object server) {
            return h != null && server != null && h.clsIntegratedServer != null
                && h.clsIntegratedServer.isInstance(server);
        }

        @Override
        public boolean shouldDeferKeyPair(Object server) {
            if (!isFastWorldLoadEnabled() || server == null || Boolean.TRUE.equals(ALLOW_KEYPAIR_INIT.get())) {
                return false;
            }
            ServerHandles h = handlesFor(server);
            if (!isIntegrated(h, server)) {
                return false;
            }
            if (h.mIntegratedIsPublished != null) {
                try {
                    if ((boolean) h.mIntegratedIsPublished.invoke(server)) {
                        return false;
                    }
                } catch (Throwable t) {
                    rethrowIfVmError(t);
                    warn("WLA_ISPUB_ERR", "IntegratedServer.isPublished failed: " + t.getMessage());
                    return false;
                }
            }
            return true;
        }

        @Override
        public void onBeforePublishServer(Object server) {
            if (server == null) {
                return;
            }
            ServerHandles h = handlesFor(server);
            if (!isIntegrated(h, server) || h.mSrvInitKeyPair == null) {
                return;
            }
            if (h.mSrvGetKeyPair != null) {
                try {
                    if (h.mSrvGetKeyPair.invoke(server) != null) {
                        return;
                    }
                } catch (Throwable t) {
                    rethrowIfVmError(t);
                    warn("WLA_GETKP_ERR", "MinecraftServer.getKeyPair failed: " + t.getMessage());
                }
            }
            synchronized (keyPairLock) {
                if (h.mSrvGetKeyPair != null) {
                    try {
                        if (h.mSrvGetKeyPair.invoke(server) != null) {
                            return;
                        }
                    } catch (Throwable t) {
                        rethrowIfVmError(t);
                        warn("WLA_GETKP_ERR", "MinecraftServer.getKeyPair failed: " + t.getMessage());
                    }
                }
                Boolean prev = ALLOW_KEYPAIR_INIT.get();
                ALLOW_KEYPAIR_INIT.set(Boolean.TRUE);
                try {
                    h.mSrvInitKeyPair.invoke(server);
                } catch (Throwable t) {
                    rethrowAsUnchecked(t);
                } finally {
                    if (prev == null) {
                        ALLOW_KEYPAIR_INIT.remove();
                    } else {
                        ALLOW_KEYPAIR_INIT.set(prev);
                    }
                }
            }
        }

        @Override
        public void invokePrepareLevels(Object server, Object listener) {
            phases.markOnce(PHASE_PREPARE_LEVELS_START);
            ServerHandles h = handlesFor(server);
            if (h == null || h.mSrvPrepareLevels == null) {
                phases.markOnce(PHASE_PREPARE_LEVELS_END);
                warn("WLA_PREP_MISSING", "MinecraftServer.prepareLevels handle unavailable");
                return;
            }
            boolean fast = isFastWorldLoadEnabled() && isIntegrated(h, server);
            Object intRule = null;
            int prevRadius = -1;
            if (fast) {
                intRule = readSpawnChunkRadiusRule(h, server);
                if (intRule != null) {
                    try {
                        int cur = (int) h.mIntRuleGet.invoke(intRule);
                        if (cur > 0) {
                            h.mIntRuleSet.invoke(intRule, 0, null);
                            prevRadius = cur;
                        }
                    } catch (Throwable t) {
                        rethrowIfVmError(t);
                        warn("WLA_GAMERULE_ZERO_ERR", "Failed zeroing spawnChunkRadius: " + t.getMessage());
                        prevRadius = -1;
                    }
                }
            }
            boolean threw = true;
            try {
                h.mSrvPrepareLevels.invoke(server, listener);
                threw = false;
            } catch (Throwable t) {
                rethrowAsUnchecked(t);
            } finally {
                if (prevRadius >= 0 && intRule != null) {
                    try {
                        // Restore silently first so an exception in the callback cannot lose the rule value.
                        h.mIntRuleSet.invoke(intRule, prevRadius, null);
                        if (!threw && prevRadius > 0) {
                            // Notify server so overworld schedules TicketType.START asynchronously without blocking.
                            h.mIntRuleSet.invoke(intRule, prevRadius, server);
                        }
                    } catch (Throwable restoreErr) {
                        rethrowIfVmError(restoreErr);
                        warn("WLA_GAMERULE_RESTORE_ERR", "Failed restoring spawnChunkRadius: " + restoreErr.getMessage());
                    }
                }
                phases.markOnce(PHASE_PREPARE_LEVELS_END);
            }
        }

        @Override
        public void invokePrepareLevelsWait(Object server) {
            ServerHandles h = handlesFor(server);
            if (h == null) {
                return;
            }
            if (isFastWorldLoadEnabled() && isIntegrated(h, server) && h.mLoopRunAllTasks != null) {
                try {
                    h.mLoopRunAllTasks.invoke(server);
                    return;
                } catch (Throwable t) {
                    rethrowAsUnchecked(t);
                }
            }
            if (h.mSrvWaitUntilNextTick != null) {
                try {
                    h.mSrvWaitUntilNextTick.invoke(server);
                } catch (Throwable t) {
                    rethrowAsUnchecked(t);
                }
            }
        }

        @Override
        public void onDoWorldLoadStart() {
            phases.beginWorldLoad();
            phases.markOnce(PHASE_RESOURCES_READY);
        }

        @Override
        public void sleepWorldLoadPoll(long millis) throws InterruptedException {
            if (isFastWorldLoadEnabled() && millis > 1L) {
                Thread.sleep(1L);
            } else {
                Thread.sleep(millis);
            }
        }

        @Override
        public void onServerCantKeepUp() {
            phases.incrementCantKeepUp();
        }

        @Override
        public CompletableFuture<?> invokeWorldLoaderLoad(
            Object initConfig, Object dataSupplier, Object resultFactory, Executor backgroundExecutor, Executor gameExecutor
        ) {
            if (prewarmer != null) {
                return prewarmer.loadOrFallback(initConfig, dataSupplier, resultFactory, backgroundExecutor, gameExecutor);
            }
            phases.recordResourcesCacheHit(false);
            return WorldStemPrewarmer.invokeVanillaDirect(
                symbols, diag, initConfig, dataSupplier, resultFactory, backgroundExecutor, gameExecutor
            );
        }

        private Object readSpawnChunkRadiusRule(ServerHandles h, Object server) {
            if (h.mSrvGetGameRules == null || h.mGameRulesGetRule == null
                    || h.ruleSpawnChunkRadiusKey == null
                    || h.mIntRuleGet == null || h.mIntRuleSet == null) {
                return null;
            }
            try {
                Object rules = h.mSrvGetGameRules.invoke(server);
                if (rules == null) {
                    return null;
                }
                Object val = h.mGameRulesGetRule.invoke(rules, h.ruleSpawnChunkRadiusKey);
                if (val == null) {
                    return null;
                }
                if (h.clsGameRulesInt != null && !h.clsGameRulesInt.isInstance(val)) {
                    return null;
                }
                return val;
            } catch (Throwable t) {
                rethrowIfVmError(t);
                warn("WLA_GAMERULE_READ_ERR", "Failed reading spawnChunkRadius rule: " + t.getMessage());
                return null;
            }
        }

        private void warn(String code, String msg) {
            if (diag != null) {
                diag.warn(code, msg);
            }
        }
    }

    private static final class ServerHandles {
        private final WeakReference<ClassLoader> loaderRef;
        private final boolean bootLoader;
        final Class<?> clsIntegratedServer;
        final Class<?> clsGameRulesInt;
        final Object ruleSpawnChunkRadiusKey;
        final MethodHandle mIntegratedIsPublished;
        final MethodHandle mSrvInitKeyPair;
        final MethodHandle mSrvGetKeyPair;
        final MethodHandle mSrvPrepareLevels;
        final MethodHandle mSrvWaitUntilNextTick;
        final MethodHandle mLoopRunAllTasks;
        final MethodHandle mSrvGetGameRules;
        final MethodHandle mGameRulesGetRule;
        final MethodHandle mIntRuleGet;
        final MethodHandle mIntRuleSet;

        ServerHandles(
            ClassLoader loader,
            Class<?> clsIntegratedServer,
            Class<?> clsGameRulesInt,
            Object ruleSpawnChunkRadiusKey,
            MethodHandle mIntegratedIsPublished,
            MethodHandle mSrvInitKeyPair,
            MethodHandle mSrvGetKeyPair,
            MethodHandle mSrvPrepareLevels,
            MethodHandle mSrvWaitUntilNextTick,
            MethodHandle mLoopRunAllTasks,
            MethodHandle mSrvGetGameRules,
            MethodHandle mGameRulesGetRule,
            MethodHandle mIntRuleGet,
            MethodHandle mIntRuleSet
        ) {
            this.loaderRef = loader != null ? new WeakReference<ClassLoader>(loader) : null;
            this.bootLoader = (loader == null);
            this.clsIntegratedServer = clsIntegratedServer;
            this.clsGameRulesInt = clsGameRulesInt;
            this.ruleSpawnChunkRadiusKey = ruleSpawnChunkRadiusKey;
            this.mIntegratedIsPublished = mIntegratedIsPublished;
            this.mSrvInitKeyPair = mSrvInitKeyPair;
            this.mSrvGetKeyPair = mSrvGetKeyPair;
            this.mSrvPrepareLevels = mSrvPrepareLevels;
            this.mSrvWaitUntilNextTick = mSrvWaitUntilNextTick;
            this.mLoopRunAllTasks = mLoopRunAllTasks;
            this.mSrvGetGameRules = mSrvGetGameRules;
            this.mGameRulesGetRule = mGameRulesGetRule;
            this.mIntRuleGet = mIntRuleGet;
            this.mIntRuleSet = mIntRuleSet;
        }

        boolean matchesLoader(ClassLoader cl) {
            if (cl == null) {
                return bootLoader;
            }
            return loaderRef != null && loaderRef.get() == cl;
        }

        static ServerHandles resolve(ClassLoader cl, SymbolTable s, HostDiagRing diag) {
            ClassLoader useCl = cl != null ? cl : WorldLoadAccel.class.getClassLoader();
            Class<?> clsSrv = loadMappedClass(useCl, s, MOJANG_MINECRAFT_SERVER);
            Class<?> clsInt = loadMappedClass(useCl, s, MOJANG_INTEGRATED_SERVER);
            Class<?> clsLoop = loadMappedClass(useCl, s, MOJANG_BLOCKABLE_EVENT_LOOP);
            Class<?> clsRules = loadMappedClass(useCl, s, MOJANG_GAME_RULES);
            Class<?> clsKey = loadMappedClass(useCl, s, MOJANG_GAME_RULES_KEY);
            Class<?> clsIntVal = loadMappedClass(useCl, s, MOJANG_GAME_RULES_INT);
            Class<?> clsProgress = loadMappedClass(useCl, s, MOJANG_CHUNK_PROGRESS);

            Object spawnKey = null;
            if (clsRules != null) {
                SymbolTable.Entry fe = s.findField(MOJANG_GAME_RULES, "RULE_SPAWN_CHUNK_RADIUS");
                if (fe != null && !fe.name().isEmpty()) {
                    try {
                        Field f = findDeclaredField(clsRules, fe.name());
                        if (f != null) {
                            f.setAccessible(true);
                            spawnKey = f.get(null);
                        }
                    } catch (Throwable t) {
                        rethrowIfVmError(t);
                        if (diag != null) {
                            diag.warn("WLA_FIELD_ERR", "Failed reading RULE_SPAWN_CHUNK_RADIUS: " + t.getMessage());
                        }
                    }
                }
            }

            MethodHandle mIsPub = unreflectMapped(clsInt, s, MOJANG_INTEGRATED_SERVER, "isPublished", "()Z");
            MethodHandle mInitKp = unreflectMapped(clsSrv, s, MOJANG_MINECRAFT_SERVER, "initializeKeyPair", "()V");
            MethodHandle mGetKp = unreflectMapped(clsSrv, s, MOJANG_MINECRAFT_SERVER, "getKeyPair", "()Ljava/security/KeyPair;");
            MethodHandle mPrep = clsProgress != null
                ? unreflectMapped(clsSrv, s, MOJANG_MINECRAFT_SERVER, "prepareLevels", DESC_PREPARE_LEVELS, clsProgress)
                : null;
            MethodHandle mWait = unreflectMapped(clsSrv, s, MOJANG_MINECRAFT_SERVER, "waitUntilNextTick", "()V");
            MethodHandle mRunAll = unreflectMapped(clsLoop != null ? clsLoop : clsSrv, s, MOJANG_BLOCKABLE_EVENT_LOOP, "runAllTasks", "()V");
            MethodHandle mGetRules = unreflectMapped(clsSrv, s, MOJANG_MINECRAFT_SERVER, "getGameRules", DESC_GET_GAME_RULES);
            MethodHandle mGetRule = clsKey != null
                ? unreflectMapped(clsRules, s, MOJANG_GAME_RULES, "getRule", DESC_GET_RULE, clsKey)
                : null;
            MethodHandle mIntGet = unreflectMapped(clsIntVal, s, MOJANG_GAME_RULES_INT, "get", "()I");
            MethodHandle mIntSet = clsSrv != null
                ? unreflectMapped(clsIntVal, s, MOJANG_GAME_RULES_INT, "set", DESC_INT_SET, int.class, clsSrv)
                : null;

            return new ServerHandles(
                cl, clsInt, clsIntVal, spawnKey,
                mIsPub, mInitKp, mGetKp, mPrep, mWait, mRunAll, mGetRules, mGetRule, mIntGet, mIntSet
            );
        }

        private static Class<?> loadMappedClass(ClassLoader cl, SymbolTable s, String mojang) {
            String mapped = s.findClass(mojang);
            if (mapped == null || mapped.isEmpty()) {
                return null;
            }
            try {
                return Class.forName(mapped.replace('/', '.'), false, cl);
            } catch (ClassNotFoundException missing) {
                return null;
            }
        }

        private static MethodHandle unreflectMapped(
            Class<?> owner, SymbolTable s, String mojangOwner, String mojangName, String mojangDesc, Class<?>... params
        ) {
            if (owner == null) {
                return null;
            }
            SymbolTable.Entry e = s.findMethod(mojangOwner, mojangName, mojangDesc);
            if (e == null || e.name().isEmpty()) {
                return null;
            }
            Method m = findDeclaredMethod(owner, e.name(), params);
            if (m == null) {
                return null;
            }
            try {
                m.setAccessible(true);
                return MethodHandles.lookup().unreflect(m);
            } catch (IllegalAccessException err) {
                return null;
            }
        }

        private static Field findDeclaredField(Class<?> cls, String name) {
            for (Class<?> c = cls; c != null; c = c.getSuperclass()) {
                try {
                    return c.getDeclaredField(name);
                } catch (NoSuchFieldException ignored) {
                    // Walk superclass hierarchy.
                }
            }
            return null;
        }

        private static Method findDeclaredMethod(Class<?> cls, String name, Class<?>... params) {
            for (Class<?> c = cls; c != null; c = c.getSuperclass()) {
                try {
                    return c.getDeclaredMethod(name, params);
                } catch (NoSuchMethodException ignored) {
                    // Walk superclass hierarchy.
                }
            }
            return null;
        }
    }

    /**
     * Thread-safe monotonic phase timestamp recorder anchored at agent {@code premain}.
     */
    public static final class PhaseTracker {
        private static final long UNSET = Long.MIN_VALUE;

        private final LongSupplier clock;
        private final Object lock = new Object();
        private final long[] deltasNs = new long[PHASE_COUNT];
        private long originNs;
        private boolean originSet;
        private boolean printedFirstWorldFrame;
        private boolean printedReceivingClosed;
        private long cantKeepUpCount;
        private int resourcesCacheHit;
        private int pendingResourcesCacheHit = -1;
        private long worldGeneration;
        private long activeWorldStartGen = -1L;

        /** Creates a tracker backed by {@link System#nanoTime()}. */
        public PhaseTracker() {
            this(System::nanoTime);
        }

        /** Creates a tracker backed by a custom monotonic nanosecond clock (for tests). */
        public PhaseTracker(LongSupplier clock) {
            this.clock = Objects.requireNonNull(clock, "clock");
            Arrays.fill(this.deltasNs, UNSET);
            this.originNs = clock.getAsLong();
            this.deltasNs[PHASE_PREMAIN] = 0L;
        }

        /** Anchors {@code t=0} to {@code premainNs} when not already explicitly anchored. */
        public void initOrigin(long premainNs) {
            synchronized (lock) {
                if (originSet || premainNs == 0L) {
                    return;
                }
                long shift = originNs - premainNs;
                originNs = premainNs;
                originSet = true;
                deltasNs[PHASE_PREMAIN] = 0L;
                for (int i = 1; i < PHASE_COUNT; i++) {
                    if (deltasNs[i] != UNSET) {
                        deltasNs[i] = Math.max(0L, deltasNs[i] + shift);
                    }
                }
            }
        }

        /** Clears per-world phase slots (4..10), print guards, and {@code cant_keep_up}, then marks {@code world_load_start}. */
        public void beginWorldLoad() {
            synchronized (lock) {
                worldGeneration++;
                activeWorldStartGen = worldGeneration;
                for (int i = PHASE_WORLD_LOAD_START; i < PHASE_COUNT; i++) {
                    deltasNs[i] = UNSET;
                }
                printedFirstWorldFrame = false;
                printedReceivingClosed = false;
                cantKeepUpCount = 0L;
                if (pendingResourcesCacheHit >= 0) {
                    resourcesCacheHit = pendingResourcesCacheHit;
                    pendingResourcesCacheHit = -1;
                } else {
                    resourcesCacheHit = 0;
                }
                deltasNs[PHASE_WORLD_LOAD_START] = Math.max(0L, clock.getAsLong() - originNs);
            }
        }

        /**
         * Ensures a world load epoch has been started (used as a fallback when {@code doWorldLoad}
         * did not fire prior to {@code loadLevel}, such as synthetic tests).
         */
        public void ensureWorldLoadStarted() {
            synchronized (lock) {
                if (deltasNs[PHASE_WORLD_LOAD_START] == UNSET || printedFirstWorldFrame || activeWorldStartGen < 0L) {
                    beginWorldLoad();
                }
            }
        }

        /** Records {@code phase} once (first mark wins). Returns {@code true} if recorded on this call. */
        public boolean markOnce(int phase) {
            if (phase < 0 || phase >= PHASE_COUNT) {
                return false;
            }
            synchronized (lock) {
                if (deltasNs[phase] != UNSET) {
                    return false;
                }
                deltasNs[phase] = Math.max(0L, clock.getAsLong() - originNs);
                return true;
            }
        }

        /** Increments the {@code Can't keep up!} counter for the current world load. */
        public void incrementCantKeepUp() {
            synchronized (lock) {
                cantKeepUpCount++;
            }
        }

        /** Records whether {@code WorldLoader.load} served the current/upcoming world from the pre-warmed slot. */
        public void recordResourcesCacheHit(boolean hit) {
            synchronized (lock) {
                int v = hit ? 1 : 0;
                resourcesCacheHit = v;
                pendingResourcesCacheHit = v;
            }
        }

        /** Marks {@code first_world_frame} and returns the formatted stdout line once, or {@code null} if already emitted. */
        public String markFirstWorldFrameAndFormat() {
            synchronized (lock) {
                if (deltasNs[PHASE_FIRST_WORLD_FRAME] == UNSET) {
                    deltasNs[PHASE_FIRST_WORLD_FRAME] = Math.max(0L, clock.getAsLong() - originNs);
                }
                if (printedFirstWorldFrame) {
                    return null;
                }
                printedFirstWorldFrame = true;
                pendingResourcesCacheHit = -1;
                if (deltasNs[PHASE_RECEIVING_SCREEN_CLOSED] != UNSET) {
                    printedReceivingClosed = true;
                }
                return formatLocked();
            }
        }

        /**
         * Marks {@code receiving_screen_closed} and returns the formatted stdout line when it
         * fires after (or separately from) the {@code first_world_frame} line, else {@code null}.
         */
        public String markReceivingScreenClosedAndFormat() {
            synchronized (lock) {
                if (deltasNs[PHASE_RECEIVING_SCREEN_CLOSED] == UNSET) {
                    deltasNs[PHASE_RECEIVING_SCREEN_CLOSED] = Math.max(0L, clock.getAsLong() - originNs);
                }
                if (!printedFirstWorldFrame || printedReceivingClosed) {
                    return null;
                }
                printedReceivingClosed = true;
                return formatLocked();
            }
        }

        /** Returns the elapsed nanoseconds for {@code phase}, or {@code -1L} when unset. */
        public long phaseNanos(int phase) {
            if (phase < 0 || phase >= PHASE_COUNT) {
                return -1L;
            }
            synchronized (lock) {
                long v = deltasNs[phase];
                return v == UNSET ? -1L : v;
            }
        }

        /** Returns the current {@code cant_keep_up} warning count. */
        public long cantKeepUpCount() {
            synchronized (lock) {
                return cantKeepUpCount;
            }
        }

        /** Returns {@code 1} when the current world load hit the pre-warmed {@code WorldStem} slot, else {@code 0}. */
        public int resourcesCacheHit() {
            synchronized (lock) {
                return resourcesCacheHit;
            }
        }

        /** Formats all phases into a single machine-parseable {@code [Marrow] phase_ms: ...} line. */
        public String formatPhaseMs() {
            synchronized (lock) {
                return formatLocked();
            }
        }

        private String formatLocked() {
            StringBuilder sb = new StringBuilder(256);
            sb.append("[Marrow] phase_ms:");
            for (int i = 0; i < PHASE_COUNT; i++) {
                sb.append(' ').append(PHASE_NAMES[i]).append('=');
                long d = deltasNs[i];
                if (d == UNSET) {
                    sb.append("-1");
                } else {
                    long us = d / 1000L;
                    long ms = us / 1000L;
                    long frac = us % 1000L;
                    sb.append(ms).append('.');
                    if (frac < 100L) {
                        sb.append('0');
                    }
                    if (frac < 10L) {
                        sb.append('0');
                    }
                    sb.append(frac);
                }
            }
            sb.append(" cant_keep_up=").append(cantKeepUpCount);
            sb.append(" resources_cache_hit=").append(resourcesCacheHit);
            return sb.toString();
        }
    }

    /**
     * Continuous frame-1 spike counter tracker. Never reset after warmup; reset only on world load.
     */
    public static final class FrameSpikeTracker {
        private final LongSupplier clock;
        private final Object lock = new Object();
        private long windowStartNs;
        private boolean windowActive;
        private int nextCheckpointIdx;
        private long framesTotal;
        private long framesGt16ms;
        private long framesGt33ms;
        private long framesGt100ms;
        private long maxFrameUs;

        /** Creates a tracker backed by {@link System#nanoTime()}. */
        public FrameSpikeTracker() {
            this(System::nanoTime);
        }

        /** Creates a tracker backed by a custom monotonic nanosecond clock (for tests). */
        public FrameSpikeTracker(LongSupplier clock) {
            this.clock = Objects.requireNonNull(clock, "clock");
        }

        /** Resets all counters and starts the {@code 5s/15s/30s/60s} reporting window on world load. */
        public void resetForWorldLoad() {
            synchronized (lock) {
                framesTotal = 0L;
                framesGt16ms = 0L;
                framesGt33ms = 0L;
                framesGt100ms = 0L;
                maxFrameUs = 0L;
                windowStartNs = clock.getAsLong();
                windowActive = true;
                nextCheckpointIdx = 0;
            }
        }

        /**
         * Records a single frame duration in nanoseconds (unclamped). Returns a formatted
         * {@code [Marrow] frame_spikes: ...} line when a {@code 5s/15s/30s/60s} checkpoint is crossed,
         * or {@code null} otherwise.
         */
        public String recordFrameNanos(long dtNs) {
            if (dtNs <= 0L) {
                return null;
            }
            long dtUs = dtNs / 1000L;
            synchronized (lock) {
                framesTotal++;
                if (dtUs > SPIKE_16MS_US) {
                    framesGt16ms++;
                }
                if (dtUs > SPIKE_33MS_US) {
                    framesGt33ms++;
                }
                if (dtUs > SPIKE_100MS_US) {
                    framesGt100ms++;
                }
                if (dtUs > maxFrameUs) {
                    maxFrameUs = dtUs;
                }
                if (!windowActive || nextCheckpointIdx >= SPIKE_REPORT_SECONDS.length) {
                    return null;
                }
                long elapsedNs = Math.max(0L, clock.getAsLong() - windowStartNs);
                long dueSec = SPIKE_REPORT_SECONDS[nextCheckpointIdx];
                if (elapsedNs >= dueSec * 1_000_000_000L) {
                    nextCheckpointIdx++;
                    return formatLocked(dueSec);
                }
                return null;
            }
        }

        /** Returns total recorded frames since the last world load. */
        public long framesTotal() { synchronized (lock) { return framesTotal; } }
        /** Returns frames strictly slower than {@code 16 ms}. */
        public long framesGt16ms() { synchronized (lock) { return framesGt16ms; } }
        /** Returns frames strictly slower than {@code 33 ms}. */
        public long framesGt33ms() { synchronized (lock) { return framesGt33ms; } }
        /** Returns frames strictly slower than {@code 100 ms}. */
        public long framesGt100ms() { synchronized (lock) { return framesGt100ms; } }
        /** Returns the slowest recorded frame duration in microseconds. */
        public long maxFrameUs() { synchronized (lock) { return maxFrameUs; } }

        /** Formats a snapshot line with the supplied checkpoint label in seconds. */
        public String format(long seconds) {
            synchronized (lock) {
                return formatLocked(seconds);
            }
        }

        private String formatLocked(long seconds) {
            return String.format(
                Locale.ROOT,
                "[Marrow] frame_spikes: t_s=%d frames_total=%d frames_gt_16ms=%d frames_gt_33ms=%d frames_gt_100ms=%d max_frame_us=%d",
                Long.valueOf(seconds),
                Long.valueOf(framesTotal),
                Long.valueOf(framesGt16ms),
                Long.valueOf(framesGt33ms),
                Long.valueOf(framesGt100ms),
                Long.valueOf(maxFrameUs)
            );
        }
    }

    /**
     * Spawns a single low-priority daemon thread to warm the OS page cache for up to
     * {@value #PREFETCH_MAX_WORLDS} most recently modified worlds under {@code gameDir/saves}
     * by sequentially reading {@code level.dat}, {@code region/r.0.0.mca}, and the world's spawn
     * region file into a discarded scratch buffer (zero locks, zero memory retained).
     */
    public static boolean prefetchSavesPageCache(final Path gameDir) {
        if (gameDir == null || !isFastWorldLoadEnabled()) {
            return false;
        }
        long now = System.nanoTime();
        long prev = LAST_PREFETCH_NS.get();
        if (prev != 0L && (now - prev) < PREFETCH_COOLDOWN_NS) {
            return false;
        }
        if (!PREFETCH_IN_FLIGHT.compareAndSet(false, true)) {
            return false;
        }
        LAST_PREFETCH_NS.set(now);
        final Path savesDir = gameDir.resolve("saves");
        Thread t = new Thread(new Runnable() {
            @Override
            public void run() {
                try {
                    prefetchSavesSync(savesDir, PREFETCH_MAX_WORLDS, PREFETCH_MAX_TOTAL_BYTES);
                } catch (Throwable err) {
                    rethrowIfVmError(err);
                } finally {
                    PREFETCH_IN_FLIGHT.set(false);
                }
            }
        }, "marrow-saves-prefetch");
        t.setDaemon(true);
        t.setPriority(Thread.MIN_PRIORITY);
        t.start();
        return true;
    }

    /** Resets the prefetch cooldown guard (intended for deterministic unit tests). */
    static void resetPrefetchGuardForTest() {
        LAST_PREFETCH_NS.set(0L);
    }

    /** Synchronously reads {@code level.dat} and spawn region headers into OS page cache; returns bytes read. */
    static long prefetchSavesSync(Path savesDir, int maxWorlds, long maxTotalBytes) {
        if (savesDir == null || maxWorlds <= 0 || maxTotalBytes <= 0L || !Files.isDirectory(savesDir)) {
            return 0L;
        }
        List<WorldEntry> worlds = new ArrayList<WorldEntry>();
        try (DirectoryStream<Path> ds = Files.newDirectoryStream(savesDir)) {
            for (Path entry : ds) {
                if (!Files.isDirectory(entry) || Files.isSymbolicLink(entry)) {
                    continue;
                }
                Path levelDat = entry.resolve("level.dat");
                if (!Files.isRegularFile(levelDat)) {
                    continue;
                }
                long mtime;
                try {
                    mtime = Files.getLastModifiedTime(levelDat).toMillis();
                } catch (IOException ignored) {
                    mtime = 0L;
                }
                worlds.add(new WorldEntry(entry, levelDat, mtime));
            }
        } catch (IOException ignored) {
            return 0L;
        }
        if (worlds.isEmpty()) {
            return 0L;
        }
        Collections.sort(worlds, new Comparator<WorldEntry>() {
            @Override
            public int compare(WorldEntry a, WorldEntry b) {
                return Long.compare(b.mtime, a.mtime);
            }
        });
        int limit = Math.min(maxWorlds, worlds.size());
        ByteBuffer buf = ByteBuffer.allocate(PREFETCH_BUF_BYTES);
        long totalRead = 0L;
        for (int i = 0; i < limit && totalRead < maxTotalBytes; i++) {
            WorldEntry w = worlds.get(i);
            byte[] levelBytes = readBoundedBytes(w.levelDat, Math.min(LEVEL_DAT_MAX_SCAN_BYTES, maxTotalBytes - totalRead));
            if (levelBytes != null) {
                totalRead += levelBytes.length;
            }
            if (totalRead >= maxTotalBytes) {
                break;
            }
            Path regionDir = w.dir.resolve("region");
            if (!Files.isDirectory(regionDir)) {
                continue;
            }
            Path r00 = regionDir.resolve("r.0.0.mca");
            totalRead += warmFileSequential(r00, buf, Math.min(PREFETCH_MAX_BYTES_PER_FILE, maxTotalBytes - totalRead));
            if (totalRead >= maxTotalBytes || levelBytes == null) {
                continue;
            }
            int[] spawn = parseSpawnBlockXZ(levelBytes);
            if (spawn != null) {
                int rx = spawn[0] >> 9;
                int rz = spawn[1] >> 9;
                if (rx != 0 || rz != 0) {
                    Path rSpawn = regionDir.resolve("r." + rx + "." + rz + ".mca");
                    totalRead += warmFileSequential(
                        rSpawn, buf, Math.min(PREFETCH_MAX_BYTES_PER_FILE, maxTotalBytes - totalRead)
                    );
                }
            }
        }
        return totalRead;
    }

    private static final class WorldEntry {
        final Path dir;
        final Path levelDat;
        final long mtime;

        WorldEntry(Path dir, Path levelDat, long mtime) {
            this.dir = dir;
            this.levelDat = levelDat;
            this.mtime = mtime;
        }
    }

    private static byte[] readBoundedBytes(Path path, long maxBytes) {
        if (maxBytes <= 0L || !Files.isRegularFile(path)) {
            return null;
        }
        try (FileChannel ch = FileChannel.open(path, StandardOpenOption.READ)) {
            long sz = Math.min(ch.size(), maxBytes);
            if (sz <= 0L) {
                return new byte[0];
            }
            byte[] out = new byte[(int) sz];
            ByteBuffer bb = ByteBuffer.wrap(out);
            while (bb.hasRemaining()) {
                int r = ch.read(bb);
                if (r < 0) {
                    break;
                }
            }
            return bb.position() == out.length ? out : Arrays.copyOf(out, bb.position());
        } catch (IOException ignored) {
            return null;
        }
    }

    private static long warmFileSequential(Path path, ByteBuffer buf, long maxBytes) {
        if (maxBytes <= 0L || !Files.isRegularFile(path)) {
            return 0L;
        }
        long read = 0L;
        try (FileChannel ch = FileChannel.open(path, StandardOpenOption.READ)) {
            while (read < maxBytes) {
                buf.clear();
                long rem = maxBytes - read;
                if (rem < buf.capacity()) {
                    buf.limit((int) rem);
                }
                int n = ch.read(buf);
                if (n <= 0) {
                    break;
                }
                read += n;
            }
        } catch (IOException ignored) {
            return read;
        }
        return read;
    }

    /**
     * Parses top-level {@code Data.SpawnX} and {@code Data.SpawnZ} from a gzip-compressed (or raw)
     * {@code level.dat} payload. Returns {@code null} when absent or malformed.
     */
    static int[] parseSpawnBlockXZ(byte[] raw) {
        if (raw == null || raw.length < 4) {
            return null;
        }
        InputStream base = new ByteArrayInputStream(raw);
        try (InputStream in = (raw[0] == (byte) 0x1F && raw[1] == (byte) 0x8B)
                ? new GZIPInputStream(base, 4096)
                : base) {
            DataInputStream dis = new DataInputStream(in);
            int rootType = dis.readUnsignedByte();
            if (rootType != NBT_COMPOUND) {
                return null;
            }
            skipUtf(dis);
            int[] found = new int[3];
            while (true) {
                int tag = dis.readUnsignedByte();
                if (tag == NBT_END) {
                    break;
                }
                String name = readUtf(dis);
                if (tag == NBT_COMPOUND && "Data".equals(name)) {
                    scanDataCompound(dis, found);
                    break;
                }
                skipPayload(dis, tag, 0);
            }
            return found[2] == 3 ? new int[] { found[0], found[1] } : null;
        } catch (IOException ignored) {
            return null;
        }
    }

    private static void scanDataCompound(DataInputStream dis, int[] found) throws IOException {
        while (found[2] != 3) {
            int tag = dis.readUnsignedByte();
            if (tag == NBT_END) {
                return;
            }
            String name = readUtf(dis);
            if (tag == NBT_INT && "SpawnX".equals(name)) {
                found[0] = dis.readInt();
                found[2] |= 1;
            } else if (tag == NBT_INT && "SpawnZ".equals(name)) {
                found[1] = dis.readInt();
                found[2] |= 2;
            } else {
                skipPayload(dis, tag, 0);
            }
        }
    }

    private static String readUtf(DataInputStream dis) throws IOException {
        int len = dis.readUnsignedShort();
        byte[] b = new byte[len];
        dis.readFully(b);
        return new String(b, java.nio.charset.StandardCharsets.UTF_8);
    }

    private static void skipUtf(DataInputStream dis) throws IOException {
        skipFully(dis, dis.readUnsignedShort());
    }

    private static void skipPayload(DataInputStream dis, int tag, int depth) throws IOException {
        if (depth > 32) {
            throw new IOException("NBT depth exceeded");
        }
        switch (tag) {
            case NBT_BYTE: skipFully(dis, 1); break;
            case NBT_SHORT: skipFully(dis, 2); break;
            case NBT_INT: skipFully(dis, 4); break;
            case NBT_LONG: skipFully(dis, 8); break;
            case NBT_FLOAT: skipFully(dis, 4); break;
            case NBT_DOUBLE: skipFully(dis, 8); break;
            case NBT_BYTE_ARRAY: skipFully(dis, checkedArrayBytes(dis.readInt(), 1)); break;
            case NBT_STRING: skipUtf(dis); break;
            case NBT_LIST: {
                int elem = dis.readUnsignedByte();
                int len = dis.readInt();
                if (len < 0 || len > 1_000_000) {
                    throw new IOException("Invalid NBT list len");
                }
                for (int i = 0; i < len; i++) {
                    skipPayload(dis, elem, depth + 1);
                }
                break;
            }
            case NBT_COMPOUND: {
                while (true) {
                    int sub = dis.readUnsignedByte();
                    if (sub == NBT_END) {
                        break;
                    }
                    skipUtf(dis);
                    skipPayload(dis, sub, depth + 1);
                }
                break;
            }
            case NBT_INT_ARRAY: skipFully(dis, checkedArrayBytes(dis.readInt(), 4)); break;
            case NBT_LONG_ARRAY: skipFully(dis, checkedArrayBytes(dis.readInt(), 8)); break;
            default: throw new IOException("Unknown NBT tag " + tag);
        }
    }

    private static int checkedArrayBytes(int count, int stride) throws IOException {
        if (count < 0 || count > LEVEL_DAT_MAX_SCAN_BYTES / stride) {
            throw new IOException("Invalid NBT array size");
        }
        return count * stride;
    }

    private static void skipFully(DataInputStream dis, int n) throws IOException {
        int rem = n;
        while (rem > 0) {
            int skipped = dis.skipBytes(rem);
            if (skipped <= 0) {
                if (dis.read() < 0) {
                    throw new EOFException();
                }
                rem--;
            } else {
                rem -= skipped;
            }
        }
    }

    private static void rethrowIfVmError(Throwable t) {
        if (t instanceof VirtualMachineError) {
            throw (VirtualMachineError) t;
        }
    }

    @SuppressWarnings("unchecked")
    private static <E extends Throwable> void rethrowAsUnchecked(Throwable t) throws E {
        throw (E) t;
    }
}