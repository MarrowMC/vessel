package com.marrow.hostcore;

import java.io.IOException;
import java.lang.invoke.MethodHandle;
import java.lang.invoke.MethodHandles;
import java.lang.ref.WeakReference;
import java.lang.reflect.Array;
import java.lang.reflect.Constructor;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.Executor;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ThreadFactory;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.BiConsumer;
import java.util.function.Predicate;
import java.util.function.Supplier;

/**
 * Single-use background pre-warmer for Minecraft 1.21.1 {@code WorldLoader.load} server resources
 * ({@code CloseableResourceManager}, {@code STATIC + WORLDGEN} {@code LayeredRegistryAccess},
 * {@code ReloadableServerResources}).
 *
 * <p>Holds at most one consumable {@link PrewarmSlot} inside an {@link AtomicReference}. A matching
 * world load claims exclusive ownership via {@link AtomicReference#compareAndSet(Object, Object)}
 * so two worlds can never share or double-close the same {@code CloseableResourceManager} or
 * {@code RegistryAccess.Frozen}. {@code ReloadableServerResources.updateRegistryTags()} is
 * intentionally deferred until consumption on the caller's game executor so background pre-warming
 * never mutates global {@code BuiltInRegistries} tag maps or block/furnace caches.
 *
 * <p>Any mismatch (custom world datapacks, non-default {@code FeatureFlagSet}, changed clot set,
 * {@code safeMode}, {@code commandSelection}, {@code functionCompilationLevel}), disabled flag,
 * missing mapping, or pre-warm failure fails open cleanly to unmodified vanilla
 * {@code WorldLoader.load}.
 */
public final class WorldStemPrewarmer {
    static final String MOJANG_UTIL = "net/minecraft/Util";
    static final String MOJANG_SCREEN = "net/minecraft/client/gui/screens/Screen";
    static final String MOJANG_WORLD_OPEN_FLOWS =
        "net/minecraft/client/gui/screens/worldselection/WorldOpenFlows";
    static final String MOJANG_CREATE_WORLD_SCREEN =
        "net/minecraft/client/gui/screens/worldselection/CreateWorldScreen";
    static final String MOJANG_COMMAND_SELECTION =
        "net/minecraft/commands/Commands$CommandSelection";
    static final String MOJANG_LAYERED_REGISTRY_ACCESS =
        "net/minecraft/core/LayeredRegistryAccess";
    static final String MOJANG_REGISTRY_ACCESS = "net/minecraft/core/RegistryAccess";
    static final String MOJANG_REGISTRY_ACCESS_FROZEN = "net/minecraft/core/RegistryAccess$Frozen";
    static final String MOJANG_REGISTRY_DATA_LOADER = "net/minecraft/resources/RegistryDataLoader";
    static final String MOJANG_REGISTRY_LAYER = "net/minecraft/server/RegistryLayer";
    static final String MOJANG_RELOADABLE_RESOURCES =
        "net/minecraft/server/ReloadableServerResources";
    static final String MOJANG_WORLD_LOADER = "net/minecraft/server/WorldLoader";
    static final String MOJANG_DATA_LOAD_CONTEXT =
        "net/minecraft/server/WorldLoader$DataLoadContext";
    static final String MOJANG_DATA_LOAD_OUTPUT =
        "net/minecraft/server/WorldLoader$DataLoadOutput";
    static final String MOJANG_INIT_CONFIG = "net/minecraft/server/WorldLoader$InitConfig";
    static final String MOJANG_PACK_CONFIG = "net/minecraft/server/WorldLoader$PackConfig";
    static final String MOJANG_RESULT_FACTORY = "net/minecraft/server/WorldLoader$ResultFactory";
    static final String MOJANG_WORLD_DATA_SUPPLIER =
        "net/minecraft/server/WorldLoader$WorldDataSupplier";
    static final String MOJANG_PACK_TYPE = "net/minecraft/server/packs/PackType";
    static final String MOJANG_PACK = "net/minecraft/server/packs/repository/Pack";
    static final String MOJANG_PACK_REPOSITORY =
        "net/minecraft/server/packs/repository/PackRepository";
    static final String MOJANG_PACK_SOURCE = "net/minecraft/server/packs/repository/PackSource";
    static final String MOJANG_SERVER_PACKS_SOURCE =
        "net/minecraft/server/packs/repository/ServerPacksSource";
    static final String MOJANG_CLOSEABLE_RM =
        "net/minecraft/server/packs/resources/CloseableResourceManager";
    static final String MOJANG_MULTI_PACK_RM =
        "net/minecraft/server/packs/resources/MultiPackResourceManager";
    static final String MOJANG_RESOURCE_MANAGER =
        "net/minecraft/server/packs/resources/ResourceManager";
    static final String MOJANG_FEATURE_FLAG_SET = "net/minecraft/world/flag/FeatureFlagSet";
    static final String MOJANG_WORLD_DATA_CONFIG = "net/minecraft/world/level/WorldDataConfiguration";

    static final String DESC_WORLD_LOADER_LOAD =
        "(L" + MOJANG_INIT_CONFIG + ";"
            + "L" + MOJANG_WORLD_DATA_SUPPLIER + ";"
            + "L" + MOJANG_RESULT_FACTORY + ";"
            + "Ljava/util/concurrent/Executor;"
            + "Ljava/util/concurrent/Executor;)Ljava/util/concurrent/CompletableFuture;";
    static final String DESC_LOAD_WORLD_DATA_BLOCKING =
        "(L" + MOJANG_PACK_CONFIG + ";"
            + "L" + MOJANG_WORLD_DATA_SUPPLIER + ";"
            + "L" + MOJANG_RESULT_FACTORY + ";)Ljava/lang/Object;";
    static final String DESC_CREATE_WORLD_OPEN_FRESH =
        "(L" + WorldLoadAccel.MOJANG_MINECRAFT + ";L" + MOJANG_SCREEN + ";)V";

    private static final String DESC_CONFIGURE_PACK_REPO =
        "(L" + MOJANG_PACK_REPOSITORY + ";L" + MOJANG_WORLD_DATA_CONFIG + ";ZZ)"
            + "L" + MOJANG_WORLD_DATA_CONFIG + ";";
    private static final String DESC_LOAD_RESOURCES =
        "(L" + MOJANG_RESOURCE_MANAGER + ";"
            + "L" + MOJANG_LAYERED_REGISTRY_ACCESS + ";"
            + "L" + MOJANG_FEATURE_FLAG_SET + ";"
            + "L" + MOJANG_COMMAND_SELECTION + ";"
            + "ILjava/util/concurrent/Executor;Ljava/util/concurrent/Executor;)"
            + "Ljava/util/concurrent/CompletableFuture;";
    private static final String DESC_GET_ACCESS_FOR_LOADING =
        "(Ljava/lang/Object;)L" + MOJANG_REGISTRY_ACCESS_FROZEN + ";";
    private static final String DESC_REPLACE_FROM =
        "(Ljava/lang/Object;[L" + MOJANG_REGISTRY_ACCESS_FROZEN + ";)"
            + "L" + MOJANG_LAYERED_REGISTRY_ACCESS + ";";
    private static final String DESC_RDL_LOAD =
        "(L" + MOJANG_RESOURCE_MANAGER + ";L" + MOJANG_REGISTRY_ACCESS + ";Ljava/util/List;)"
            + "L" + MOJANG_REGISTRY_ACCESS_FROZEN + ";";
    private static final String DESC_DATA_SUPPLIER_GET =
        "(L" + MOJANG_DATA_LOAD_CONTEXT + ";)L" + MOJANG_DATA_LOAD_OUTPUT + ";";
    private static final String DESC_RESULT_FACTORY_CREATE =
        "(L" + MOJANG_CLOSEABLE_RM + ";"
            + "L" + MOJANG_RELOADABLE_RESOURCES + ";"
            + "L" + MOJANG_LAYERED_REGISTRY_ACCESS + ";"
            + "Ljava/lang/Object;)Ljava/lang/Object;";
    private static final String DESC_LIST_RESOURCES =
        "(Ljava/lang/String;Ljava/util/function/Predicate;)Ljava/util/Map;";

    private static final int INTEGRATED_FUNCTION_LEVEL = 2;
    private static final Predicate<Object> MATCH_ALL = new Predicate<Object>() {
        @Override
        public boolean test(Object ignored) {
            return true;
        }
    };

    private final SymbolTable symbols;
    private final WorldLoadAccel.PhaseTracker phases;
    private final HostDiagRing diag;
    private final Supplier<String> clotKeySupplier;
    private final AtomicReference<PrewarmSlot> slotRef = new AtomicReference<PrewarmSlot>();
    private final AtomicBoolean shutdown = new AtomicBoolean();
    private final AtomicBoolean launchInFlight = new AtomicBoolean();
    private final Object execLock = new Object();
    private volatile ExecutorService prewarmExec;
    private volatile Handles cachedHandles;

    /** Creates a pre-warmer bound to the active symbol table, phase tracker, diagnostics, and clot key supplier. */
    public WorldStemPrewarmer(
        SymbolTable symbols,
        WorldLoadAccel.PhaseTracker phases,
        HostDiagRing diag,
        Supplier<String> clotKeySupplier
    ) {
        this.symbols = Objects.requireNonNull(symbols, "symbols");
        this.phases = phases != null ? phases : WorldLoadAccel.phases();
        this.diag = diag;
        this.clotKeySupplier = clotKeySupplier != null ? clotKeySupplier : new Supplier<String>() {
            @Override
            public String get() {
                return "";
            }
        };
    }

    /** Immutable cache key identifying the exact inputs used to build a {@link PrewarmedWorldBase}. */
    public static final class WorldStemKey {
        final int mcVersion;
        final String clotKey;
        final List<String> enabledPackIds;
        final Object featureFlags;
        final Object commandSelection;
        final int functionCompilationLevel;
        final boolean safeMode;

        /** Creates a cache key covering all world-independent server-resource inputs. */
        public WorldStemKey(
            int mcVersion,
            String clotKey,
            List<String> enabledPackIds,
            Object featureFlags,
            Object commandSelection,
            int functionCompilationLevel,
            boolean safeMode
        ) {
            this.mcVersion = mcVersion;
            this.clotKey = clotKey != null ? clotKey : "";
            this.enabledPackIds = enabledPackIds != null
                ? Collections.unmodifiableList(new ArrayList<String>(enabledPackIds))
                : Collections.<String>emptyList();
            this.featureFlags = featureFlags;
            this.commandSelection = commandSelection;
            this.functionCompilationLevel = functionCompilationLevel;
            this.safeMode = safeMode;
        }

        @Override
        public boolean equals(Object o) {
            if (this == o) {
                return true;
            }
            if (!(o instanceof WorldStemKey)) {
                return false;
            }
            WorldStemKey other = (WorldStemKey) o;
            return mcVersion == other.mcVersion
                && functionCompilationLevel == other.functionCompilationLevel
                && safeMode == other.safeMode
                && clotKey.equals(other.clotKey)
                && enabledPackIds.equals(other.enabledPackIds)
                && Objects.equals(featureFlags, other.featureFlags)
                && Objects.equals(commandSelection, other.commandSelection);
        }

        @Override
        public int hashCode() {
            return Objects.hash(
                Integer.valueOf(mcVersion),
                clotKey,
                enabledPackIds,
                featureFlags,
                commandSelection,
                Integer.valueOf(functionCompilationLevel),
                Boolean.valueOf(safeMode)
            );
        }

        @Override
        public String toString() {
            return "WorldStemKey{mc=" + mcVersion
                + ", packs=" + enabledPackIds
                + ", cmd=" + commandSelection
                + ", perm=" + functionCompilationLevel
                + ", safe=" + safeMode
                + ", clotLen=" + clotKey.length() + "}";
        }
    }

    /** Single-use pre-warmed server-resource bundle ready for exclusive ownership by one world load. */
    public static final class PrewarmedWorldBase {
        final AutoCloseable resourceManager;
        final Object worldgenLayers;
        final Object datapackWorldgen;
        final Object datapackDimensions;
        final Object resources;
        final WorldStemKey key;
        private final AtomicBoolean closedByCache;

        PrewarmedWorldBase(
            AutoCloseable resourceManager,
            Object worldgenLayers,
            Object datapackWorldgen,
            Object datapackDimensions,
            Object resources,
            WorldStemKey key,
            AtomicBoolean closedByCache
        ) {
            this.resourceManager = resourceManager;
            this.worldgenLayers = worldgenLayers;
            this.datapackWorldgen = datapackWorldgen;
            this.datapackDimensions = datapackDimensions;
            this.resources = resources;
            this.key = Objects.requireNonNull(key, "key");
            this.closedByCache = closedByCache != null ? closedByCache : new AtomicBoolean();
        }

        /** Closes the underlying {@code CloseableResourceManager} at most once when dropped or aborted. */
        void closeQuietly(HostDiagRing diag) {
            closeOnce(resourceManager, closedByCache, diag);
        }
    }

    /** Atomic single-use slot holding an in-flight or completed {@link PrewarmedWorldBase}. */
    static final class PrewarmSlot {
        final WorldStemKey key;
        final CompletableFuture<PrewarmedWorldBase> future;
        final AtomicBoolean cancelled = new AtomicBoolean();
        final AtomicBoolean disposed = new AtomicBoolean();
        final AtomicBoolean rmClosed;
        private final AtomicReference<AutoCloseable> attachedRm = new AtomicReference<AutoCloseable>();
        private final WeakReference<ClassLoader> loaderRef;
        private final boolean bootLoader;

        PrewarmSlot(
            WorldStemKey key,
            CompletableFuture<PrewarmedWorldBase> future,
            ClassLoader loader,
            AtomicBoolean rmClosed
        ) {
            this.key = Objects.requireNonNull(key, "key");
            this.future = Objects.requireNonNull(future, "future");
            this.loaderRef = loader != null ? new WeakReference<ClassLoader>(loader) : null;
            this.bootLoader = (loader == null);
            this.rmClosed = rmClosed != null ? rmClosed : new AtomicBoolean();
        }

        void attachResourceManager(AutoCloseable rm) {
            attachedRm.set(rm);
        }

        void closeAttachedRm(HostDiagRing diag) {
            closeOnce(attachedRm.get(), rmClosed, diag);
        }

        boolean matchesLoader(ClassLoader cl) {
            if (cl == null) {
                return bootLoader;
            }
            return loaderRef != null && loaderRef.get() == cl;
        }

        boolean isFailedOrCancelled() {
            return cancelled.get() || disposed.get() || future.isCancelled() || future.isCompletedExceptionally();
        }

        void dispose(final HostDiagRing diag) {
            cancelled.set(true);
            if (!disposed.compareAndSet(false, true)) {
                return;
            }
            future.whenComplete(new BiConsumer<PrewarmedWorldBase, Throwable>() {
                @Override
                public void accept(PrewarmedWorldBase base, Throwable err) {
                    if (base != null) {
                        base.closeQuietly(diag);
                    } else {
                        closeAttachedRm(diag);
                    }
                }
            });
        }
    }

    /**
     * Computes a fast deterministic fingerprint over active {@code .clot} files and
     * {@link VirtualPackV2} server-data state so hot reloads invalidate stale pre-warmed entries.
     */
    static String computeClotKey(HostCoreRuntime runtime) {
        if (runtime == null) {
            return "";
        }
        StringBuilder sb = new StringBuilder(128);
        sb.append("m=").append(runtime.mountedClotCount())
            .append(";d=").append(runtime.discoveredClotCount());
        List<Path> paths = runtime.activeClotPaths();
        for (int i = 0; i < paths.size(); i++) {
            Path p = paths.get(i);
            sb.append(";p").append(i).append('=');
            if (p != null) {
                Path norm = p.toAbsolutePath().normalize();
                sb.append(norm.toString());
                try {
                    sb.append('#').append(Files.size(norm))
                        .append('@').append(Files.getLastModifiedTime(norm).toMillis());
                } catch (IOException missing) {
                    sb.append("#missing");
                }
            }
        }
        VirtualPackV2 vp = runtime.getVirtualPack();
        if (vp != null) {
            sb.append(";vs=").append(vp.mountedSlotCount())
                .append(";vd=").append(vp.deferredServerDataCount());
            for (int s = 0; s < VirtualPackV2.MAX_SLOTS; s++) {
                if (vp.isSlotMounted(s)) {
                    sb.append(";s").append(s).append(':').append(vp.slotEntryCount(s));
                }
            }
            Set<String> ns = vp.getNamespaces(true);
            if (!ns.isEmpty()) {
                List<String> sorted = new ArrayList<String>(ns);
                Collections.sort(sorted);
                sb.append(";ns=");
                for (int i = 0; i < sorted.size(); i++) {
                    if (i > 0) {
                        sb.append(',');
                    }
                    sb.append(sorted.get(i));
                }
            }
        }
        return sb.toString();
    }

    /**
     * Schedules a single low-priority background pre-warm when fast world load is enabled and no
     * live slot already matches the current clot fingerprint. Returns {@code true} if submitted.
     */
    public boolean requestPrewarm(final ClassLoader gameClassLoader) {
        if (shutdown.get() || !WorldLoadAccel.isFastWorldLoadEnabled()) {
            return false;
        }
        final ClassLoader cl = gameClassLoader != null
            ? gameClassLoader
            : WorldStemPrewarmer.class.getClassLoader();
        final String clotKey = currentClotKey();
        PrewarmSlot existing = slotRef.get();
        if (existing != null) {
            if (!existing.isFailedOrCancelled()
                    && existing.matchesLoader(cl)
                    && existing.key.clotKey.equals(clotKey)) {
                return false;
            }
            if (slotRef.compareAndSet(existing, null)) {
                existing.dispose(diag);
            }
        }
        if (!launchInFlight.compareAndSet(false, true)) {
            return false;
        }
        final ExecutorService exec = ensureExecutor();
        if (exec == null) {
            launchInFlight.set(false);
            return false;
        }
        try {
            exec.execute(new Runnable() {
                @Override
                public void run() {
                    runPrewarmCoordinator(cl, clotKey, exec);
                }
            });
            return true;
        } catch (RejectedExecutionException rejected) {
            launchInFlight.set(false);
            return false;
        }
    }

    /** Discards and closes any currently buffered unconsumed entry without shutting down the executor. */
    public void invalidate() {
        PrewarmSlot prev = slotRef.getAndSet(null);
        if (prev != null) {
            prev.dispose(diag);
        }
    }

    /** Shuts down the pre-warmer and closes any unconsumed {@code CloseableResourceManager} (idempotent). */
    public void shutdown() {
        shutdown.set(true);
        invalidate();
        ExecutorService exec;
        synchronized (execLock) {
            exec = prewarmExec;
            prewarmExec = null;
        }
        if (exec != null) {
            exec.shutdown();
        }
    }

    /** Returns {@code true} when a slot is currently held (intended for deterministic unit tests). */
    boolean hasSlot() {
        return slotRef.get() != null;
    }

    /** Installs a slot directly, evicting and disposing any prior slot (intended for unit tests). */
    void installSlotForTest(PrewarmSlot slot) {
        publishSlot(slot);
    }

    /**
     * Atomically claims the buffered slot iff fast world load is enabled, the pre-warmer is live,
     * and the slot's key matches {@code key}. Mismatches return {@code null} without consuming.
     */
    PrewarmSlot tryClaimSlot(WorldStemKey key) {
        if (key == null || key.safeMode || shutdown.get() || !WorldLoadAccel.isFastWorldLoadEnabled()) {
            return null;
        }
        PrewarmSlot peek = slotRef.get();
        if (peek == null) {
            return null;
        }
        if (peek.isFailedOrCancelled()) {
            if (slotRef.compareAndSet(peek, null)) {
                peek.dispose(diag);
            }
            return null;
        }
        if (!key.equals(peek.key)) {
            return null;
        }
        return slotRef.compareAndSet(peek, null) ? peek : null;
    }

    /**
     * Drop-in replacement for {@code WorldLoader.load(...)} that claims a matching pre-warmed base
     * once via {@link AtomicReference#compareAndSet(Object, Object)}, or fails open to vanilla.
     */
    public CompletableFuture<?> loadOrFallback(
        final Object initConfig,
        final Object dataSupplier,
        final Object resultFactory,
        final Executor backgroundExecutor,
        final Executor gameExecutor
    ) {
        ClassLoader cl = initConfig != null
            ? initConfig.getClass().getClassLoader()
            : (dataSupplier != null ? dataSupplier.getClass().getClassLoader() : null);
        final Handles h = handlesFor(cl);
        if (!WorldLoadAccel.isFastWorldLoadEnabled()
                || shutdown.get()
                || initConfig == null
                || dataSupplier == null
                || resultFactory == null
                || gameExecutor == null
                || h == null
                || !h.isComplete()) {
            recordHit(false);
            return invokeVanilla(h, initConfig, dataSupplier, resultFactory, backgroundExecutor, gameExecutor);
        }

        PrewarmSlot peek = slotRef.get();
        if (peek == null) {
            recordHit(false);
            return invokeVanilla(h, initConfig, dataSupplier, resultFactory, backgroundExecutor, gameExecutor);
        }
        if (peek.isFailedOrCancelled()) {
            if (slotRef.compareAndSet(peek, null)) {
                peek.dispose(diag);
            }
            recordHit(false);
            return invokeVanilla(h, initConfig, dataSupplier, resultFactory, backgroundExecutor, gameExecutor);
        }
        if (!peek.matchesLoader(cl)) {
            recordHit(false);
            return invokeVanilla(h, initConfig, dataSupplier, resultFactory, backgroundExecutor, gameExecutor);
        }

        final Object packConfig;
        final Object cmdSel;
        final int permLevel;
        final Object packRepo;
        final Object initialConfig;
        final boolean safeMode;
        final boolean initMode;
        try {
            packConfig = h.mInitPackConfig.invoke(initConfig);
            cmdSel = h.mInitCommandSelection.invoke(initConfig);
            permLevel = (int) h.mInitFuncLevel.invoke(initConfig);
            if (packConfig == null) {
                recordHit(false);
                return invokeVanilla(h, initConfig, dataSupplier, resultFactory, backgroundExecutor, gameExecutor);
            }
            safeMode = (boolean) h.mPackSafeMode.invoke(packConfig);
            initMode = (boolean) h.mPackInitMode.invoke(packConfig);
            if (safeMode
                    || permLevel != peek.key.functionCompilationLevel
                    || !Objects.equals(cmdSel, peek.key.commandSelection)) {
                recordHit(false);
                return invokeVanilla(h, initConfig, dataSupplier, resultFactory, backgroundExecutor, gameExecutor);
            }
            String clotKey = currentClotKey();
            if (!Objects.equals(clotKey, peek.key.clotKey)) {
                recordHit(false);
                return invokeVanilla(h, initConfig, dataSupplier, resultFactory, backgroundExecutor, gameExecutor);
            }
            packRepo = h.mPackRepo.invoke(packConfig);
            initialConfig = h.mPackInitialConfig.invoke(packConfig);
            if (packRepo == null || initialConfig == null) {
                recordHit(false);
                return invokeVanilla(h, initConfig, dataSupplier, resultFactory, backgroundExecutor, gameExecutor);
            }
        } catch (Throwable t) {
            rethrowIfVmError(t);
            warn("WSP_INSPECT_ERR", "WorldLoader.InitConfig inspection failed: " + t.getMessage());
            recordHit(false);
            return invokeVanilla(h, initConfig, dataSupplier, resultFactory, backgroundExecutor, gameExecutor);
        }

        final Object configuredWdc;
        try {
            configuredWdc = h.mConfigurePackRepo.invoke(
                packRepo, initialConfig, Boolean.valueOf(initMode), Boolean.valueOf(safeMode)
            );
        } catch (Throwable t) {
            rethrowIfVmError(t);
            recordHit(false);
            return failedFuture(t);
        }

        final WorldStemKey reqKey;
        try {
            List<String> enabledPackIds = readEligibleSelectedPackIds(h, packRepo);
            if (enabledPackIds == null) {
                recordHit(false);
                return invokeVanilla(h, initConfig, dataSupplier, resultFactory, backgroundExecutor, gameExecutor);
            }
            Object featureFlags = configuredWdc != null ? h.mWdcEnabledFeatures.invoke(configuredWdc) : null;
            reqKey = new WorldStemKey(
                HostAbi.MC_1_21_1,
                currentClotKey(),
                enabledPackIds,
                featureFlags,
                cmdSel,
                permLevel,
                false
            );
        } catch (Throwable t) {
            rethrowIfVmError(t);
            warn("WSP_KEY_ERR", "Failed building WorldStemKey: " + t.getMessage());
            recordHit(false);
            return invokeVanilla(h, initConfig, dataSupplier, resultFactory, backgroundExecutor, gameExecutor);
        }

        PrewarmSlot claimed = tryClaimSlot(reqKey);
        if (claimed == null) {
            recordHit(false);
            return invokeVanilla(h, initConfig, dataSupplier, resultFactory, backgroundExecutor, gameExecutor);
        }

        if (claimed.future.isDone()) {
            if (claimed.future.isCompletedExceptionally() || claimed.future.isCancelled()) {
                recordHit(false);
                return invokeVanilla(h, initConfig, dataSupplier, resultFactory, backgroundExecutor, gameExecutor);
            }
            PrewarmedWorldBase base = claimed.future.getNow(null);
            if (base == null) {
                recordHit(false);
                return invokeVanilla(h, initConfig, dataSupplier, resultFactory, backgroundExecutor, gameExecutor);
            }
            recordHit(true);
            return finishWithCompletedBase(h, base, configuredWdc, dataSupplier, resultFactory, gameExecutor);
        }

        final CompletableFuture<Object> outFuture = new CompletableFuture<Object>();
        claimed.future.whenCompleteAsync(new BiConsumer<PrewarmedWorldBase, Throwable>() {
            @Override
            public void accept(PrewarmedWorldBase base, Throwable err) {
                if (err != null || base == null) {
                    recordHit(false);
                    CompletableFuture<?> fallback = invokeVanilla(
                        h, initConfig, dataSupplier, resultFactory, backgroundExecutor, gameExecutor
                    );
                    pipeFuture(fallback, outFuture);
                    return;
                }
                recordHit(true);
                try {
                    Object res = finishWithBaseOnGameThread(h, base, configuredWdc, dataSupplier, resultFactory);
                    outFuture.complete(res);
                } catch (Throwable t) {
                    base.closeQuietly(diag);
                    outFuture.completeExceptionally(unwrapCompletion(t));
                    rethrowIfVmError(t);
                }
            }
        }, gameExecutor);
        return outFuture;
    }

    /** Invokes unmodified vanilla {@code WorldLoader.load(...)} using {@code symbols}. */
    static CompletableFuture<?> invokeVanillaDirect(
        SymbolTable symbols,
        HostDiagRing diag,
        Object initConfig,
        Object dataSupplier,
        Object resultFactory,
        Executor backgroundExecutor,
        Executor gameExecutor
    ) {
        ClassLoader cl = initConfig != null
            ? initConfig.getClass().getClassLoader()
            : (dataSupplier != null ? dataSupplier.getClass().getClassLoader() : null);
        Handles h = Handles.resolve(cl, symbols, diag);
        return invokeVanilla(h, initConfig, dataSupplier, resultFactory, backgroundExecutor, gameExecutor);
    }

    private void runPrewarmCoordinator(ClassLoader cl, String initialClotKey, final ExecutorService applyPool) {
        boolean releasedLaunch = false;
        try {
            if (shutdown.get() || !WorldLoadAccel.isFastWorldLoadEnabled()) {
                return;
            }
            PrewarmSlot existing = slotRef.get();
            if (existing != null
                    && !existing.isFailedOrCancelled()
                    && existing.matchesLoader(cl)
                    && existing.key.clotKey.equals(initialClotKey)) {
                return;
            }
            Handles h = handlesFor(cl);
            if (h == null || !h.isComplete()) {
                return;
            }
            Object packRepo = h.mCreateVanillaRepo.invoke();
            if (packRepo == null || shutdown.get()) {
                return;
            }
            Object wdc = h.mConfigurePackRepo.invoke(
                packRepo, h.defaultWorldDataConfig, Boolean.FALSE, Boolean.FALSE
            );
            if (wdc == null || shutdown.get()) {
                return;
            }
            List<String> enabledPackIds = readEligibleSelectedPackIds(h, packRepo);
            if (enabledPackIds == null || enabledPackIds.isEmpty() || shutdown.get()) {
                return;
            }
            Object featureFlags = h.mWdcEnabledFeatures.invoke(wdc);
            String liveClotKey = currentClotKey();
            final WorldStemKey key = new WorldStemKey(
                HostAbi.MC_1_21_1,
                liveClotKey,
                enabledPackIds,
                featureFlags,
                h.cmdSelIntegrated,
                INTEGRATED_FUNCTION_LEVEL,
                false
            );
            final AtomicBoolean rmClosed = new AtomicBoolean();
            final PrewarmSlot slot = new PrewarmSlot(
                key, new CompletableFuture<PrewarmedWorldBase>(), cl, rmClosed
            );
            if (!publishSlot(slot)) {
                return;
            }
            launchInFlight.set(false);
            releasedLaunch = true;

            if (shutdown.get() || slot.cancelled.get()) {
                abortSlot(slot, null, null);
                return;
            }
            Object openedPacks = h.mPackRepoOpenAll.invoke(packRepo);
            Object rmObj = h.cMultiPackRm.invoke(h.packTypeServerData, openedPacks);
            if (!(rmObj instanceof AutoCloseable)) {
                abortSlot(slot, null, null);
                return;
            }
            final AutoCloseable rm = (AutoCloseable) rmObj;
            slot.attachResourceManager(rm);

            try {
                Object dimTags = h.mRmListResources.invoke(rm, "tags/dimension", MATCH_ALL);
                if (dimTags instanceof Map<?, ?> && !((Map<?, ?>) dimTags).isEmpty()) {
                    // Fail open when dimension tags are present so LEVEL_STEM tag binding stays on vanilla.
                    abortSlot(slot, rm, null);
                    return;
                }
                if (shutdown.get() || slot.cancelled.get()) {
                    abortSlot(slot, rm, null);
                    return;
                }
                Object staticLayers = h.mCreateRegistryAccess.invoke();
                Object staticForWorldgen = h.mGetAccessForLoading.invoke(staticLayers, h.layerWorldgen);
                Object worldgenFrozen = h.mRegistryDataLoad.invoke(rm, staticForWorldgen, h.worldgenRegistries);
                final Object worldgenLayers = replaceLayer(h, staticLayers, h.layerWorldgen, worldgenFrozen);
                if (shutdown.get() || slot.cancelled.get()) {
                    abortSlot(slot, rm, null);
                    return;
                }
                final Object datapackWorldgen = h.mGetAccessForLoading.invoke(worldgenLayers, h.layerDimensions);
                final Object datapackDimensions = h.mRegistryDataLoad.invoke(
                    rm, datapackWorldgen, h.dimensionRegistries
                );
                Object layersForReload = replaceLayer(h, worldgenLayers, h.layerDimensions, datapackDimensions);
                if (shutdown.get() || slot.cancelled.get()) {
                    abortSlot(slot, rm, null);
                    return;
                }
                Executor bgExec = (Executor) h.mUtilBackgroundExecutor.invoke();
                if (bgExec == null) {
                    bgExec = applyPool;
                }
                final Executor guardedApply = new Executor() {
                    @Override
                    public void execute(Runnable command) {
                        if (slot.cancelled.get()) {
                            slot.closeAttachedRm(diag);
                            slot.future.cancel(false);
                            return;
                        }
                        try {
                            applyPool.execute(command);
                        } catch (RejectedExecutionException rejected) {
                            slot.closeAttachedRm(diag);
                            slot.future.completeExceptionally(rejected);
                        }
                    }
                };
                CompletableFuture<?> alcFuture = (CompletableFuture<?>) h.mLoadResources.invoke(
                    rm,
                    layersForReload,
                    featureFlags,
                    h.cmdSelIntegrated,
                    Integer.valueOf(INTEGRATED_FUNCTION_LEVEL),
                    bgExec,
                    guardedApply
                );
                if (alcFuture == null) {
                    abortSlot(slot, rm, null);
                    return;
                }
                alcFuture.whenComplete(new BiConsumer<Object, Throwable>() {
                    @Override
                    public void accept(Object alc, Throwable err) {
                        if (err != null || alc == null || slot.cancelled.get()) {
                            slot.closeAttachedRm(diag);
                            removeSlotIfSame(slot);
                            if (err != null) {
                                slot.future.completeExceptionally(err);
                            } else {
                                slot.future.cancel(false);
                            }
                            return;
                        }
                        PrewarmedWorldBase base = new PrewarmedWorldBase(
                            rm, worldgenLayers, datapackWorldgen, datapackDimensions, alc, key, rmClosed
                        );
                        if (!slot.future.complete(base)) {
                            base.closeQuietly(diag);
                        }
                    }
                });
            } catch (Throwable t) {
                rethrowIfVmError(t);
                warn("WSP_PREWARM_ERR", "WorldStem pre-warm failed: " + t.getMessage());
                abortSlot(slot, rm, t);
            }
        } catch (Throwable t) {
            rethrowIfVmError(t);
            warn("WSP_SETUP_ERR", "WorldStem pre-warm setup failed: " + t.getMessage());
        } finally {
            if (!releasedLaunch) {
                launchInFlight.set(false);
            }
        }
    }

    private boolean publishSlot(PrewarmSlot slot) {
        if (shutdown.get()) {
            slot.dispose(diag);
            return false;
        }
        PrewarmSlot prev = slotRef.getAndSet(slot);
        if (prev != null && prev != slot) {
            prev.dispose(diag);
        }
        if (shutdown.get()) {
            if (slotRef.compareAndSet(slot, null)) {
                slot.dispose(diag);
            }
            return false;
        }
        return true;
    }

    private void removeSlotIfSame(PrewarmSlot slot) {
        slotRef.compareAndSet(slot, null);
    }

    private void abortSlot(PrewarmSlot slot, AutoCloseable rm, Throwable err) {
        if (rm != null) {
            slot.attachResourceManager(rm);
        }
        slot.closeAttachedRm(diag);
        removeSlotIfSame(slot);
        if (err != null) {
            slot.future.completeExceptionally(err);
        } else {
            slot.future.cancel(false);
        }
    }

    private CompletableFuture<?> finishWithCompletedBase(
        final Handles h,
        final PrewarmedWorldBase base,
        Object wdc,
        Object dataSupplier,
        final Object resultFactory,
        Executor gameExecutor
    ) {
        final Object cookie;
        final Object layersWithDims;
        try {
            Object ctx = h.cDataLoadContext.invoke(
                base.resourceManager, wdc, base.datapackWorldgen, base.datapackDimensions
            );
            Object dataOut = h.mDataSupplierGet.invoke(dataSupplier, ctx);
            cookie = h.mDataOutCookie.invoke(dataOut);
            Object finalDims = h.mDataOutFinalDims.invoke(dataOut);
            layersWithDims = replaceLayer(h, base.worldgenLayers, h.layerDimensions, finalDims);
        } catch (Throwable t) {
            base.closeQuietly(diag);
            rethrowIfVmError(t);
            return failedFuture(t);
        }
        final CompletableFuture<Object> out = new CompletableFuture<Object>();
        try {
            gameExecutor.execute(new Runnable() {
                @Override
                public void run() {
                    try {
                        h.mUpdateRegistryTags.invoke(base.resources);
                        Object created = h.mResultFactoryCreate.invoke(
                            resultFactory, base.resourceManager, base.resources, layersWithDims, cookie
                        );
                        out.complete(created);
                    } catch (Throwable t) {
                        base.closeQuietly(diag);
                        out.completeExceptionally(t);
                        rethrowIfVmError(t);
                    }
                }
            });
        } catch (Throwable t) {
            base.closeQuietly(diag);
            rethrowIfVmError(t);
            out.completeExceptionally(t);
        }
        return out;
    }

    private Object finishWithBaseOnGameThread(
        Handles h,
        PrewarmedWorldBase base,
        Object wdc,
        Object dataSupplier,
        Object resultFactory
    ) throws Throwable {
        Object ctx = h.cDataLoadContext.invoke(
            base.resourceManager, wdc, base.datapackWorldgen, base.datapackDimensions
        );
        Object dataOut = h.mDataSupplierGet.invoke(dataSupplier, ctx);
        Object cookie = h.mDataOutCookie.invoke(dataOut);
        Object finalDims = h.mDataOutFinalDims.invoke(dataOut);
        Object layersWithDims = replaceLayer(h, base.worldgenLayers, h.layerDimensions, finalDims);
        h.mUpdateRegistryTags.invoke(base.resources);
        return h.mResultFactoryCreate.invoke(
            resultFactory, base.resourceManager, base.resources, layersWithDims, cookie
        );
    }

    private static Object replaceLayer(Handles h, Object layers, Object layerKey, Object frozen) throws Throwable {
        Object arr = Array.newInstance(h.clsRegistryAccessFrozen, 1);
        Array.set(arr, 0, frozen);
        return h.mReplaceFrom.invoke(layers, layerKey, arr);
    }

    private static List<String> readEligibleSelectedPackIds(Handles h, Object packRepo) throws Throwable {
        Object selectedObj = h.mPackRepoGetSelected.invoke(packRepo);
        if (!(selectedObj instanceof Collection<?>)) {
            return null;
        }
        Collection<?> selected = (Collection<?>) selectedObj;
        List<String> ids = new ArrayList<String>(selected.size());
        for (Object pack : selected) {
            if (pack == null) {
                return null;
            }
            Object src = h.mPackGetSource.invoke(pack);
            if (src != null && (src == h.packSourceWorld || src == h.packSourceServer
                    || src.equals(h.packSourceWorld) || src.equals(h.packSourceServer))) {
                return null;
            }
            Object idObj = h.mPackGetId.invoke(pack);
            if (!(idObj instanceof String)) {
                return null;
            }
            ids.add((String) idObj);
        }
        return ids;
    }

    private static CompletableFuture<?> invokeVanilla(
        Handles h,
        Object initConfig,
        Object dataSupplier,
        Object resultFactory,
        Executor backgroundExecutor,
        Executor gameExecutor
    ) {
        if (h == null || h.mWorldLoaderLoad == null) {
            return failedFuture(new IllegalStateException("WorldLoader.load handle unavailable"));
        }
        try {
            return (CompletableFuture<?>) h.mWorldLoaderLoad.invoke(
                initConfig, dataSupplier, resultFactory, backgroundExecutor, gameExecutor
            );
        } catch (Throwable t) {
            rethrowIfVmError(t);
            return failedFuture(t);
        }
    }

    private static void pipeFuture(CompletableFuture<?> src, final CompletableFuture<Object> dst) {
        if (src == null) {
            dst.completeExceptionally(new IllegalStateException("WorldLoader.load returned null"));
            return;
        }
        src.whenComplete(new BiConsumer<Object, Throwable>() {
            @Override
            public void accept(Object value, Throwable err) {
                if (err != null) {
                    dst.completeExceptionally(unwrapCompletion(err));
                } else {
                    dst.complete(value);
                }
            }
        });
    }

    private ExecutorService ensureExecutor() {
        if (shutdown.get()) {
            return null;
        }
        ExecutorService exec = prewarmExec;
        if (exec != null && !exec.isShutdown()) {
            return exec;
        }
        synchronized (execLock) {
            if (shutdown.get()) {
                return null;
            }
            exec = prewarmExec;
            if (exec == null || exec.isShutdown()) {
                exec = Executors.newSingleThreadExecutor(new ThreadFactory() {
                    @Override
                    public Thread newThread(Runnable r) {
                        Thread t = new Thread(r, "marrow-world-stem-prewarm");
                        t.setDaemon(true);
                        t.setPriority(Thread.MIN_PRIORITY);
                        return t;
                    }
                });
                prewarmExec = exec;
            }
            return exec;
        }
    }

    private String currentClotKey() {
        try {
            String k = clotKeySupplier.get();
            return k != null ? k : "";
        } catch (Throwable t) {
            rethrowIfVmError(t);
            return "";
        }
    }

    private void recordHit(boolean hit) {
        if (phases != null) {
            phases.recordResourcesCacheHit(hit);
        }
    }

    private void warn(String code, String msg) {
        if (diag != null) {
            diag.warn(code, msg);
        }
    }

    private static void closeOnce(AutoCloseable rm, AtomicBoolean closed, HostDiagRing diag) {
        if (rm == null || closed == null || !closed.compareAndSet(false, true)) {
            return;
        }
        try {
            rm.close();
        } catch (Throwable t) {
            rethrowIfVmError(t);
            if (diag != null) {
                diag.warn("WSP_CLOSE_ERR", "CloseableResourceManager.close failed: " + t.getMessage());
            }
        }
    }

    private static CompletableFuture<Object> failedFuture(Throwable t) {
        CompletableFuture<Object> f = new CompletableFuture<Object>();
        f.completeExceptionally(t);
        return f;
    }

    private static Throwable unwrapCompletion(Throwable t) {
        return (t instanceof CompletionException && t.getCause() != null) ? t.getCause() : t;
    }

    private static void rethrowIfVmError(Throwable t) {
        if (t instanceof VirtualMachineError) {
            throw (VirtualMachineError) t;
        }
    }

    private Handles handlesFor(ClassLoader cl) {
        ClassLoader useCl = cl != null ? cl : WorldStemPrewarmer.class.getClassLoader();
        Handles h = cachedHandles;
        if (h != null && h.matchesLoader(useCl)) {
            return h;
        }
        synchronized (this) {
            h = cachedHandles;
            if (h != null && h.matchesLoader(useCl)) {
                return h;
            }
            h = Handles.resolve(useCl, symbols, diag);
            cachedHandles = h;
            return h;
        }
    }

    private static final class Handles {
        private final WeakReference<ClassLoader> loaderRef;
        private final boolean bootLoader;
        final Class<?> clsRegistryAccessFrozen;
        final Object cmdSelIntegrated;
        final Object worldgenRegistries;
        final Object dimensionRegistries;
        final Object layerWorldgen;
        final Object layerDimensions;
        final Object packTypeServerData;
        final Object packSourceWorld;
        final Object packSourceServer;
        final Object defaultWorldDataConfig;
        final MethodHandle mUtilBackgroundExecutor;
        final MethodHandle mWorldLoaderLoad;
        final MethodHandle mCreateVanillaRepo;
        final MethodHandle mConfigurePackRepo;
        final MethodHandle mPackRepoGetSelected;
        final MethodHandle mPackRepoOpenAll;
        final MethodHandle mPackGetId;
        final MethodHandle mPackGetSource;
        final MethodHandle cMultiPackRm;
        final MethodHandle mRmListResources;
        final MethodHandle mCreateRegistryAccess;
        final MethodHandle mGetAccessForLoading;
        final MethodHandle mReplaceFrom;
        final MethodHandle mRegistryDataLoad;
        final MethodHandle mLoadResources;
        final MethodHandle mUpdateRegistryTags;
        final MethodHandle mWdcEnabledFeatures;
        final MethodHandle mInitPackConfig;
        final MethodHandle mInitCommandSelection;
        final MethodHandle mInitFuncLevel;
        final MethodHandle mPackRepo;
        final MethodHandle mPackInitialConfig;
        final MethodHandle mPackSafeMode;
        final MethodHandle mPackInitMode;
        final MethodHandle cDataLoadContext;
        final MethodHandle mDataSupplierGet;
        final MethodHandle mDataOutCookie;
        final MethodHandle mDataOutFinalDims;
        final MethodHandle mResultFactoryCreate;

        Handles(
            ClassLoader loader,
            Class<?> clsRegistryAccessFrozen,
            Object cmdSelIntegrated,
            Object worldgenRegistries,
            Object dimensionRegistries,
            Object layerWorldgen,
            Object layerDimensions,
            Object packTypeServerData,
            Object packSourceWorld,
            Object packSourceServer,
            Object defaultWorldDataConfig,
            MethodHandle mUtilBackgroundExecutor,
            MethodHandle mWorldLoaderLoad,
            MethodHandle mCreateVanillaRepo,
            MethodHandle mConfigurePackRepo,
            MethodHandle mPackRepoGetSelected,
            MethodHandle mPackRepoOpenAll,
            MethodHandle mPackGetId,
            MethodHandle mPackGetSource,
            MethodHandle cMultiPackRm,
            MethodHandle mRmListResources,
            MethodHandle mCreateRegistryAccess,
            MethodHandle mGetAccessForLoading,
            MethodHandle mReplaceFrom,
            MethodHandle mRegistryDataLoad,
            MethodHandle mLoadResources,
            MethodHandle mUpdateRegistryTags,
            MethodHandle mWdcEnabledFeatures,
            MethodHandle mInitPackConfig,
            MethodHandle mInitCommandSelection,
            MethodHandle mInitFuncLevel,
            MethodHandle mPackRepo,
            MethodHandle mPackInitialConfig,
            MethodHandle mPackSafeMode,
            MethodHandle mPackInitMode,
            MethodHandle cDataLoadContext,
            MethodHandle mDataSupplierGet,
            MethodHandle mDataOutCookie,
            MethodHandle mDataOutFinalDims,
            MethodHandle mResultFactoryCreate
        ) {
            this.loaderRef = loader != null ? new WeakReference<ClassLoader>(loader) : null;
            this.bootLoader = (loader == null);
            this.clsRegistryAccessFrozen = clsRegistryAccessFrozen;
            this.cmdSelIntegrated = cmdSelIntegrated;
            this.worldgenRegistries = worldgenRegistries;
            this.dimensionRegistries = dimensionRegistries;
            this.layerWorldgen = layerWorldgen;
            this.layerDimensions = layerDimensions;
            this.packTypeServerData = packTypeServerData;
            this.packSourceWorld = packSourceWorld;
            this.packSourceServer = packSourceServer;
            this.defaultWorldDataConfig = defaultWorldDataConfig;
            this.mUtilBackgroundExecutor = mUtilBackgroundExecutor;
            this.mWorldLoaderLoad = mWorldLoaderLoad;
            this.mCreateVanillaRepo = mCreateVanillaRepo;
            this.mConfigurePackRepo = mConfigurePackRepo;
            this.mPackRepoGetSelected = mPackRepoGetSelected;
            this.mPackRepoOpenAll = mPackRepoOpenAll;
            this.mPackGetId = mPackGetId;
            this.mPackGetSource = mPackGetSource;
            this.cMultiPackRm = cMultiPackRm;
            this.mRmListResources = mRmListResources;
            this.mCreateRegistryAccess = mCreateRegistryAccess;
            this.mGetAccessForLoading = mGetAccessForLoading;
            this.mReplaceFrom = mReplaceFrom;
            this.mRegistryDataLoad = mRegistryDataLoad;
            this.mLoadResources = mLoadResources;
            this.mUpdateRegistryTags = mUpdateRegistryTags;
            this.mWdcEnabledFeatures = mWdcEnabledFeatures;
            this.mInitPackConfig = mInitPackConfig;
            this.mInitCommandSelection = mInitCommandSelection;
            this.mInitFuncLevel = mInitFuncLevel;
            this.mPackRepo = mPackRepo;
            this.mPackInitialConfig = mPackInitialConfig;
            this.mPackSafeMode = mPackSafeMode;
            this.mPackInitMode = mPackInitMode;
            this.cDataLoadContext = cDataLoadContext;
            this.mDataSupplierGet = mDataSupplierGet;
            this.mDataOutCookie = mDataOutCookie;
            this.mDataOutFinalDims = mDataOutFinalDims;
            this.mResultFactoryCreate = mResultFactoryCreate;
        }

        boolean matchesLoader(ClassLoader cl) {
            if (cl == null) {
                return bootLoader;
            }
            return loaderRef != null && loaderRef.get() == cl;
        }

        boolean isComplete() {
            return clsRegistryAccessFrozen != null
                && cmdSelIntegrated != null
                && worldgenRegistries != null
                && dimensionRegistries != null
                && layerWorldgen != null
                && layerDimensions != null
                && packTypeServerData != null
                && defaultWorldDataConfig != null
                && mUtilBackgroundExecutor != null
                && mWorldLoaderLoad != null
                && mCreateVanillaRepo != null
                && mConfigurePackRepo != null
                && mPackRepoGetSelected != null
                && mPackRepoOpenAll != null
                && mPackGetId != null
                && mPackGetSource != null
                && cMultiPackRm != null
                && mRmListResources != null
                && mCreateRegistryAccess != null
                && mGetAccessForLoading != null
                && mReplaceFrom != null
                && mRegistryDataLoad != null
                && mLoadResources != null
                && mUpdateRegistryTags != null
                && mWdcEnabledFeatures != null
                && mInitPackConfig != null
                && mInitCommandSelection != null
                && mInitFuncLevel != null
                && mPackRepo != null
                && mPackInitialConfig != null
                && mPackSafeMode != null
                && mPackInitMode != null
                && cDataLoadContext != null
                && mDataSupplierGet != null
                && mDataOutCookie != null
                && mDataOutFinalDims != null
                && mResultFactoryCreate != null;
        }

        static Handles resolve(ClassLoader cl, SymbolTable s, HostDiagRing diag) {
            ClassLoader useCl = cl != null ? cl : WorldStemPrewarmer.class.getClassLoader();
            Class<?> cUtil = loadMapped(useCl, s, MOJANG_UTIL);
            Class<?> cMcSrv = loadMapped(useCl, s, WorldLoadAccel.MOJANG_MINECRAFT_SERVER);
            Class<?> cCmdSel = loadMapped(useCl, s, MOJANG_COMMAND_SELECTION);
            Class<?> cLayered = loadMapped(useCl, s, MOJANG_LAYERED_REGISTRY_ACCESS);
            Class<?> cRegAcc = loadMapped(useCl, s, MOJANG_REGISTRY_ACCESS);
            Class<?> cRegFrozen = loadMapped(useCl, s, MOJANG_REGISTRY_ACCESS_FROZEN);
            Class<?> cRdl = loadMapped(useCl, s, MOJANG_REGISTRY_DATA_LOADER);
            Class<?> cLayer = loadMapped(useCl, s, MOJANG_REGISTRY_LAYER);
            Class<?> cReloadRes = loadMapped(useCl, s, MOJANG_RELOADABLE_RESOURCES);
            Class<?> cWorldLoader = loadMapped(useCl, s, MOJANG_WORLD_LOADER);
            Class<?> cDataCtx = loadMapped(useCl, s, MOJANG_DATA_LOAD_CONTEXT);
            Class<?> cDataOut = loadMapped(useCl, s, MOJANG_DATA_LOAD_OUTPUT);
            Class<?> cInitCfg = loadMapped(useCl, s, MOJANG_INIT_CONFIG);
            Class<?> cPackCfg = loadMapped(useCl, s, MOJANG_PACK_CONFIG);
            Class<?> cResFactory = loadMapped(useCl, s, MOJANG_RESULT_FACTORY);
            Class<?> cDataSupplier = loadMapped(useCl, s, MOJANG_WORLD_DATA_SUPPLIER);
            Class<?> cPackType = loadMapped(useCl, s, MOJANG_PACK_TYPE);
            Class<?> cPack = loadMapped(useCl, s, MOJANG_PACK);
            Class<?> cPackRepo = loadMapped(useCl, s, MOJANG_PACK_REPOSITORY);
            Class<?> cPackSource = loadMapped(useCl, s, MOJANG_PACK_SOURCE);
            Class<?> cSrvPacks = loadMapped(useCl, s, MOJANG_SERVER_PACKS_SOURCE);
            Class<?> cCloseableRm = loadMapped(useCl, s, MOJANG_CLOSEABLE_RM);
            Class<?> cMultiPackRm = loadMapped(useCl, s, MOJANG_MULTI_PACK_RM);
            Class<?> cRm = loadMapped(useCl, s, MOJANG_RESOURCE_MANAGER);
            Class<?> cFeatures = loadMapped(useCl, s, MOJANG_FEATURE_FLAG_SET);
            Class<?> cWdc = loadMapped(useCl, s, MOJANG_WORLD_DATA_CONFIG);

            Object cmdSelInt = readStatic(cCmdSel, s, MOJANG_COMMAND_SELECTION, "INTEGRATED", diag);
            Object wgRegs = readStatic(cRdl, s, MOJANG_REGISTRY_DATA_LOADER, "WORLDGEN_REGISTRIES", diag);
            Object dimRegs = readStatic(cRdl, s, MOJANG_REGISTRY_DATA_LOADER, "DIMENSION_REGISTRIES", diag);
            Object lWg = readStatic(cLayer, s, MOJANG_REGISTRY_LAYER, "WORLDGEN", diag);
            Object lDim = readStatic(cLayer, s, MOJANG_REGISTRY_LAYER, "DIMENSIONS", diag);
            Object ptSrv = readStatic(cPackType, s, MOJANG_PACK_TYPE, "SERVER_DATA", diag);
            Object psWorld = readStatic(cPackSource, s, MOJANG_PACK_SOURCE, "WORLD", diag);
            Object psServer = readStatic(cPackSource, s, MOJANG_PACK_SOURCE, "SERVER", diag);
            Object defWdc = readStatic(cWdc, s, MOJANG_WORLD_DATA_CONFIG, "DEFAULT", diag);

            Class<?> cRegFrozenArr = cRegFrozen != null ? Array.newInstance(cRegFrozen, 0).getClass() : null;

            MethodHandle mBg = unreflect(cUtil, s, MOJANG_UTIL, "backgroundExecutor", "()Ljava/util/concurrent/ExecutorService;");
            MethodHandle mLoad = (cInitCfg != null && cDataSupplier != null && cResFactory != null)
                ? unreflect(cWorldLoader, s, MOJANG_WORLD_LOADER, "load", DESC_WORLD_LOADER_LOAD,
                    cInitCfg, cDataSupplier, cResFactory, Executor.class, Executor.class)
                : null;
            MethodHandle mCreateRepo = unreflect(cSrvPacks, s, MOJANG_SERVER_PACKS_SOURCE,
                "createVanillaTrustedRepository", "()L" + MOJANG_PACK_REPOSITORY + ";");
            MethodHandle mCfgRepo = (cPackRepo != null && cWdc != null)
                ? unreflect(cMcSrv, s, WorldLoadAccel.MOJANG_MINECRAFT_SERVER,
                    "configurePackRepository", DESC_CONFIGURE_PACK_REPO,
                    cPackRepo, cWdc, boolean.class, boolean.class)
                : null;
            MethodHandle mSelPacks = unreflect(cPackRepo, s, MOJANG_PACK_REPOSITORY,
                "getSelectedPacks", "()Ljava/util/Collection;");
            MethodHandle mOpenAll = unreflect(cPackRepo, s, MOJANG_PACK_REPOSITORY,
                "openAllSelected", "()Ljava/util/List;");
            MethodHandle mPackId = unreflect(cPack, s, MOJANG_PACK, "getId", "()Ljava/lang/String;");
            MethodHandle mPackSrc = unreflect(cPack, s, MOJANG_PACK, "getPackSource",
                "()L" + MOJANG_PACK_SOURCE + ";");
            MethodHandle cMpRm = (cMultiPackRm != null && cPackType != null)
                ? unreflectCtor(cMultiPackRm, cPackType, List.class)
                : null;
            MethodHandle mListRes = unreflect(cRm, s, MOJANG_RESOURCE_MANAGER,
                "listResources", DESC_LIST_RESOURCES, String.class, Predicate.class);
            MethodHandle mCreateRa = unreflect(cLayer, s, MOJANG_REGISTRY_LAYER,
                "createRegistryAccess", "()L" + MOJANG_LAYERED_REGISTRY_ACCESS + ";");
            MethodHandle mGetLoading = unreflect(cLayered, s, MOJANG_LAYERED_REGISTRY_ACCESS,
                "getAccessForLoading", DESC_GET_ACCESS_FOR_LOADING, Object.class);
            MethodHandle mReplaceRaw = cRegFrozenArr != null
                ? unreflect(cLayered, s, MOJANG_LAYERED_REGISTRY_ACCESS,
                    "replaceFrom", DESC_REPLACE_FROM, Object.class, cRegFrozenArr)
                : null;
            MethodHandle mReplace = mReplaceRaw != null ? mReplaceRaw.asFixedArity() : null;
            MethodHandle mRdlLoad = (cRm != null && cRegAcc != null)
                ? unreflect(cRdl, s, MOJANG_REGISTRY_DATA_LOADER, "load", DESC_RDL_LOAD,
                    cRm, cRegAcc, List.class)
                : null;
            MethodHandle mLoadRes = (cRm != null && cLayered != null && cFeatures != null && cCmdSel != null)
                ? unreflect(cReloadRes, s, MOJANG_RELOADABLE_RESOURCES, "loadResources", DESC_LOAD_RESOURCES,
                    cRm, cLayered, cFeatures, cCmdSel, int.class, Executor.class, Executor.class)
                : null;
            MethodHandle mUpdateTags = unreflect(cReloadRes, s, MOJANG_RELOADABLE_RESOURCES,
                "updateRegistryTags", "()V");
            MethodHandle mWdcFeat = unreflect(cWdc, s, MOJANG_WORLD_DATA_CONFIG,
                "enabledFeatures", "()L" + MOJANG_FEATURE_FLAG_SET + ";");
            MethodHandle mInitPc = unreflect(cInitCfg, s, MOJANG_INIT_CONFIG,
                "packConfig", "()L" + MOJANG_PACK_CONFIG + ";");
            MethodHandle mInitCmd = unreflect(cInitCfg, s, MOJANG_INIT_CONFIG,
                "commandSelection", "()L" + MOJANG_COMMAND_SELECTION + ";");
            MethodHandle mInitLvl = unreflect(cInitCfg, s, MOJANG_INIT_CONFIG,
                "functionCompilationLevel", "()I");
            MethodHandle mPcRepo = unreflect(cPackCfg, s, MOJANG_PACK_CONFIG,
                "packRepository", "()L" + MOJANG_PACK_REPOSITORY + ";");
            MethodHandle mPcInit = unreflect(cPackCfg, s, MOJANG_PACK_CONFIG,
                "initialDataConfig", "()L" + MOJANG_WORLD_DATA_CONFIG + ";");
            MethodHandle mPcSafe = unreflect(cPackCfg, s, MOJANG_PACK_CONFIG, "safeMode", "()Z");
            MethodHandle mPcInitMode = unreflect(cPackCfg, s, MOJANG_PACK_CONFIG, "initMode", "()Z");
            MethodHandle cCtx = (cDataCtx != null && cRm != null && cWdc != null && cRegFrozen != null)
                ? unreflectCtor(cDataCtx, cRm, cWdc, cRegFrozen, cRegFrozen)
                : null;
            MethodHandle mSupGet = cDataCtx != null
                ? unreflect(cDataSupplier, s, MOJANG_WORLD_DATA_SUPPLIER, "get", DESC_DATA_SUPPLIER_GET, cDataCtx)
                : null;
            MethodHandle mOutCookie = unreflect(cDataOut, s, MOJANG_DATA_LOAD_OUTPUT,
                "cookie", "()Ljava/lang/Object;");
            MethodHandle mOutDims = unreflect(cDataOut, s, MOJANG_DATA_LOAD_OUTPUT,
                "finalDimensions", "()L" + MOJANG_REGISTRY_ACCESS_FROZEN + ";");
            MethodHandle mFacCreate = (cCloseableRm != null && cReloadRes != null && cLayered != null)
                ? unreflect(cResFactory, s, MOJANG_RESULT_FACTORY, "create", DESC_RESULT_FACTORY_CREATE,
                    cCloseableRm, cReloadRes, cLayered, Object.class)
                : null;

            return new Handles(
                cl, cRegFrozen,
                cmdSelInt, wgRegs, dimRegs, lWg, lDim, ptSrv, psWorld, psServer, defWdc,
                mBg, mLoad, mCreateRepo, mCfgRepo, mSelPacks, mOpenAll, mPackId, mPackSrc,
                cMpRm, mListRes, mCreateRa, mGetLoading, mReplace, mRdlLoad, mLoadRes, mUpdateTags,
                mWdcFeat, mInitPc, mInitCmd, mInitLvl, mPcRepo, mPcInit, mPcSafe, mPcInitMode,
                cCtx, mSupGet, mOutCookie, mOutDims, mFacCreate
            );
        }

        private static Class<?> loadMapped(ClassLoader cl, SymbolTable s, String mojang) {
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

        private static Object readStatic(
            Class<?> owner, SymbolTable s, String mojangOwner, String mojangField, HostDiagRing diag
        ) {
            if (owner == null) {
                return null;
            }
            SymbolTable.Entry e = s.findField(mojangOwner, mojangField);
            if (e == null || e.name().isEmpty()) {
                return null;
            }
            Field f = findField(owner, e.name());
            if (f == null) {
                return null;
            }
            try {
                f.setAccessible(true);
                return f.get(null);
            } catch (Throwable t) {
                rethrowIfVmError(t);
                if (diag != null) {
                    diag.warn("WSP_FIELD_ERR", "Failed reading " + mojangOwner + "." + mojangField + ": " + t.getMessage());
                }
                return null;
            }
        }

        private static MethodHandle unreflect(
            Class<?> owner, SymbolTable s, String mojangOwner, String mojangName, String mojangDesc, Class<?>... params
        ) {
            if (owner == null) {
                return null;
            }
            SymbolTable.Entry e = s.findMethod(mojangOwner, mojangName, mojangDesc);
            if (e == null || e.name().isEmpty()) {
                return null;
            }
            Method m = findMethod(owner, e.name(), params);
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

        private static MethodHandle unreflectCtor(Class<?> owner, Class<?>... params) {
            try {
                Constructor<?> ctor = owner.getDeclaredConstructor(params);
                ctor.setAccessible(true);
                return MethodHandles.lookup().unreflectConstructor(ctor);
            } catch (ReflectiveOperationException err) {
                return null;
            }
        }

        private static Field findField(Class<?> cls, String name) {
            for (Class<?> c = cls; c != null; c = c.getSuperclass()) {
                try {
                    return c.getDeclaredField(name);
                } catch (NoSuchFieldException ignored) {
                    // Continue searching superclass hierarchy.
                }
            }
            return null;
        }

        private static Method findMethod(Class<?> cls, String name, Class<?>... params) {
            for (Class<?> c = cls; c != null; c = c.getSuperclass()) {
                try {
                    return c.getDeclaredMethod(name, params);
                } catch (NoSuchMethodException ignored) {
                    // Continue searching superclass hierarchy.
                }
            }
            try {
                return cls.getMethod(name, params);
            } catch (NoSuchMethodException ignored) {
                return null;
            }
        }
    }
}
