package com.marrow.hostcore;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.Callable;
import java.util.concurrent.CancellationException;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Future;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ThreadFactory;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.LongSupplier;

/**
 * Pure Java 8 cold-startup and reload acceleration primitives for Marrow hostcore.
 *
 * <p>Provides four standalone, zero-external-dependency helpers:
 * <ul>
 *   <li>{@link LazyDataFixerGate}: skips building or running DataFixer rewrite rules in O(1)
 *       when the world {@code DataVersion} already matches the target version, and lazily
 *       initializes the fixer once with bounded retry for older saves.</li>
 *   <li>{@link FastIdValidator}: branchless 128-entry ASCII lookup table for validating and
 *       splitting {@code namespace:path} resource identifiers without regex or
 *       {@link String#split(String)}.</li>
 *   <li>{@link ParallelAssetLoader}: bounded, on-demand daemon worker pool for decoding
 *       independent asset jobs concurrently in deterministic input order with per-entry
 *       failure isolation and batch timeouts.</li>
 *   <li>{@link StartupPhaseTimer}: monotonic nanosecond phase tracker exporting a compact
 *       RFC 8259 JSON summary for startup diagnosis.</li>
 * </ul>
 */
public final class VesselStartupAccel {
    /** Vanilla Minecraft 1.21.1 world {@code DataVersion}. */
    public static final int DATA_VERSION_1_21_1 = 3955;
    /** Vanilla Minecraft 26.1.2 world {@code DataVersion}. */
    public static final int DATA_VERSION_26_1_2 = 4790;
    /** Sentinel returned before any world {@code DataVersion} has been observed. */
    public static final int UNKNOWN_DATA_VERSION = Integer.MIN_VALUE;

    /** Default resource identifier namespace when {@code ':'} is omitted or leading. */
    public static final String DEFAULT_NAMESPACE = "minecraft";

    /** Standard startup phase: Java agent {@code premain} setup. */
    public static final String PHASE_AGENT_PREMAIN = "agent_premain";
    /** Standard startup phase: {@code MVMAP} symbol table load. */
    public static final String PHASE_MVMAP_LOAD = "mvmap_load";
    /** Standard startup phase: {@code pack.clot} memory mapping. */
    public static final String PHASE_CLOT_MMAP = "clot_mmap";
    /** Standard startup phase: native runtime library initialization. */
    public static final String PHASE_NATIVE_INIT = "native_init";
    /** Standard startup phase: DataFixer schema and rule construction. */
    public static final String PHASE_DFU_BUILD = "dfu_build";
    /** Standard startup phase: registry freeze. */
    public static final String PHASE_REGISTRY_FREEZE = "registry_freeze";
    /** Standard startup phase: block and item model baking. */
    public static final String PHASE_MODEL_BAKE = "model_bake";
    /** Standard startup phase: sprite texture atlas stitching. */
    public static final String PHASE_ATLAS_STITCH = "atlas_stitch";
    /** Standard startup phase: sound engine reload. */
    public static final String PHASE_SOUND_RELOAD = "sound_reload";
    /** Standard startup phase: world join completion. */
    public static final String PHASE_WORLD_JOIN = "world_join";

    /** Immutable list of all canonical bootstrap phase names in lifecycle order. */
    public static final List<String> STANDARD_PHASES = Collections.unmodifiableList(Arrays.asList(
        PHASE_AGENT_PREMAIN,
        PHASE_MVMAP_LOAD,
        PHASE_CLOT_MMAP,
        PHASE_NATIVE_INIT,
        PHASE_DFU_BUILD,
        PHASE_REGISTRY_FREEZE,
        PHASE_MODEL_BAKE,
        PHASE_ATLAS_STITCH,
        PHASE_SOUND_RELOAD,
        PHASE_WORLD_JOIN
    ));

    private VesselStartupAccel() {
    }

    /**
     * Factory invoked to construct a DataFixer instance when an upgrade is needed or
     * eager initialization is explicitly requested.
     *
     * @param <T> type of the constructed DataFixer instance.
     */
    @FunctionalInterface
    public interface DataFixerSupplier<T> {
        /**
         * Builds and returns a non-null DataFixer instance.
         *
         * @return non-null DataFixer instance.
         */
        T get();
    }

    /**
     * Callback that executes a version upgrade using a lazily constructed DataFixer.
     *
     * @param <T> type of the DataFixer instance.
     * @param <D> payload type (such as a root NBT compound or dynamic wrapper).
     */
    @FunctionalInterface
    public interface UpgradeFunction<T, D> {
        /**
         * Upgrades {@code payload} from {@code fromVersion} to {@code toVersion}.
         *
         * @param fixer       initialized DataFixer instance.
         * @param payload     input data payload.
         * @param fromVersion source {@code DataVersion}.
         * @param toVersion   target {@code DataVersion}.
         * @return upgraded payload.
         */
        D upgrade(T fixer, D payload, int fromVersion, int toVersion);
    }

    /**
     * Lazy, version-gated holder for a DataFixer instance.
     *
     * <p>When {@code fromVersion == toVersion}, {@link #upgrade} and {@link #fixerForVersion}
     * bypass constructing and invoking the fixer in O(1). When {@code fromVersion < toVersion},
     * the fixer is built at most once via double-checked {@code volatile} locking with bounded
     * retries on {@link RuntimeException}. Failed builds never poison the cache: the last
     * exception propagates and a later call may retry. {@link Error} instances and {@code null}
     * supplier results fail immediately without retrying or poisoning the cache.
     *
     * @param <T> type of the lazily initialized DataFixer instance.
     */
    public static final class LazyDataFixerGate<T> {
        /** Default retry count after an initial {@link RuntimeException} (3 attempts total). */
        public static final int DEFAULT_MAX_RETRIES = 2;
        /** Upper bound on configured retries per build call. */
        public static final int MAX_RETRIES_LIMIT = 16;

        private final int targetDataVersion;
        private final int maxRetries;
        private final Object buildLock = new Object();
        private final AtomicLong bypassCount = new AtomicLong();
        private final AtomicLong upgradeCount = new AtomicLong();

        private volatile T instance;
        private volatile boolean eager;
        private volatile int currentWorldDataVersion = UNKNOWN_DATA_VERSION;

        // Mutated only while holding buildLock; volatile enables lock-free reads.
        private volatile int buildAttempts;
        private volatile int buildFailures;
        private volatile int buildCount;

        private DataFixerSupplier<T> supplier;
        private boolean building;

        /**
         * Creates a lazy gate targeting {@code targetDataVersion} with {@link #DEFAULT_MAX_RETRIES}.
         *
         * @param targetDataVersion expected current game {@code DataVersion}
         *                          (for example {@link #DATA_VERSION_1_21_1} or {@link #DATA_VERSION_26_1_2}).
         * @param supplier          non-null factory invoked only when a build is required.
         */
        public LazyDataFixerGate(int targetDataVersion, DataFixerSupplier<T> supplier) {
            this(targetDataVersion, supplier, DEFAULT_MAX_RETRIES);
        }

        /**
         * Creates a lazy gate with an explicit retry bound per build invocation.
         *
         * @param targetDataVersion expected current game {@code DataVersion}.
         * @param supplier          non-null factory invoked only when a build is required.
         * @param maxRetries        retries after a failed attempt ({@code 0} means one attempt).
         */
        public LazyDataFixerGate(int targetDataVersion, DataFixerSupplier<T> supplier, int maxRetries) {
            this.targetDataVersion = targetDataVersion;
            this.supplier = Objects.requireNonNull(supplier, "supplier");
            if (maxRetries < 0 || maxRetries > MAX_RETRIES_LIMIT) {
                throw new IllegalArgumentException(
                    "maxRetries must be in 0.." + MAX_RETRIES_LIMIT + ", got " + maxRetries
                );
            }
            this.maxRetries = maxRetries;
        }

        /**
         * Returns {@code true} when {@code fromVersion} is strictly older than {@code toVersion}.
         */
        public static boolean needsUpgrade(int fromVersion, int toVersion) {
            return fromVersion < toVersion;
        }

        /**
         * Enables eager mode and builds the DataFixer immediately if it has not been built yet.
         *
         * @return {@code this} gate for fluent chaining.
         */
        public LazyDataFixerGate<T> forceEager() {
            this.eager = true;
            getOrBuild();
            return this;
        }

        /** Returns {@code true} if {@link #forceEager()} has been invoked on this gate. */
        public boolean isEager() {
            return this.eager;
        }

        /** Returns {@code true} if the DataFixer has already been constructed. */
        public boolean isBuilt() {
            return this.instance != null;
        }

        /** Returns the configured target {@code DataVersion}. */
        public int targetDataVersion() {
            return this.targetDataVersion;
        }

        /** Returns the configured per-call retry count. */
        public int maxRetries() {
            return this.maxRetries;
        }

        /**
         * Returns the most recently observed world {@code DataVersion}, or
         * {@link #UNKNOWN_DATA_VERSION} before any check or upgrade.
         */
        public int currentWorldDataVersion() {
            return this.currentWorldDataVersion;
        }

        /** Records the active world's {@code DataVersion} without triggering a build. */
        public void recordWorldDataVersion(int worldDataVersion) {
            this.currentWorldDataVersion = worldDataVersion;
        }

        /** Returns total supplier invocation attempts (including retries and failures). */
        public int buildAttempts() {
            return this.buildAttempts;
        }

        /** Returns total failed supplier invocation attempts. */
        public int buildFailures() {
            return this.buildFailures;
        }

        /** Returns total successful DataFixer builds ({@code 0} or {@code 1}). */
        public int buildCount() {
            return this.buildCount;
        }

        /** Returns total O(1) same-version bypasses recorded by this gate. */
        public long bypassCount() {
            return this.bypassCount.get();
        }

        /** Returns total older-version upgrade calls routed to the DataFixer. */
        public long upgradeCount() {
            return this.upgradeCount.get();
        }

        /** Returns the built DataFixer, or {@code null} if it has not been built yet. */
        public T getIfBuilt() {
            return this.instance;
        }

        /**
         * Returns the DataFixer needed to convert {@code fromVersion} to {@link #targetDataVersion()},
         * or {@code null} when {@code fromVersion == targetDataVersion()}.
         *
         * @throws IllegalArgumentException if {@code fromVersion > targetDataVersion()}.
         */
        public T fixerForVersion(int fromVersion) {
            return fixerForVersion(fromVersion, this.targetDataVersion);
        }

        /**
         * Returns the DataFixer needed to convert {@code fromVersion} to {@code toVersion},
         * or {@code null} when {@code fromVersion == toVersion}.
         *
         * @throws IllegalArgumentException if {@code fromVersion > toVersion}.
         */
        public T fixerForVersion(int fromVersion, int toVersion) {
            this.currentWorldDataVersion = fromVersion;
            if (fromVersion == toVersion) {
                this.bypassCount.incrementAndGet();
                return null;
            }
            if (fromVersion > toVersion) {
                throw new IllegalArgumentException(
                    "Cannot downgrade DataVersion " + fromVersion + " to " + toVersion
                );
            }
            T fixer = getOrBuild();
            this.upgradeCount.incrementAndGet();
            return fixer;
        }

        /**
         * Upgrades {@code payload} from {@code fromVersion} to {@link #targetDataVersion()},
         * returning {@code payload} untouched in O(1) when versions already match.
         */
        public <D> D upgrade(D payload, int fromVersion, UpgradeFunction<T, D> upgradeFn) {
            return upgrade(payload, fromVersion, this.targetDataVersion, upgradeFn);
        }

        /**
         * Upgrades {@code payload} from {@code fromVersion} to {@code toVersion},
         * returning {@code payload} untouched in O(1) when versions already match.
         *
         * @throws NullPointerException     if {@code upgradeFn} is {@code null}.
         * @throws IllegalArgumentException if {@code fromVersion > toVersion}.
         */
        public <D> D upgrade(D payload, int fromVersion, int toVersion, UpgradeFunction<T, D> upgradeFn) {
            Objects.requireNonNull(upgradeFn, "upgradeFn");
            this.currentWorldDataVersion = fromVersion;
            if (fromVersion == toVersion) {
                this.bypassCount.incrementAndGet();
                return payload;
            }
            if (fromVersion > toVersion) {
                throw new IllegalArgumentException(
                    "Cannot downgrade DataVersion " + fromVersion + " to " + toVersion
                );
            }
            T fixer = getOrBuild();
            this.upgradeCount.incrementAndGet();
            return upgradeFn.upgrade(fixer, payload, fromVersion, toVersion);
        }

        /**
         * Returns the cached DataFixer, building it at most once across all threads.
         *
         * @throws IllegalStateException if the supplier recursively calls {@link #getOrBuild()}.
         * @throws NullPointerException  if the supplier returns {@code null}.
         */
        public T getOrBuild() {
            T local = this.instance;
            if (local != null) {
                return local;
            }
            synchronized (this.buildLock) {
                local = this.instance;
                if (local != null) {
                    return local;
                }
                if (this.building) {
                    throw new IllegalStateException("Recursive LazyDataFixerGate initialization");
                }
                this.building = true;
                try {
                    RuntimeException lastFailure = null;
                    int totalAttempts = 1 + this.maxRetries;
                    for (int attempt = 0; attempt < totalAttempts; attempt++) {
                        this.buildAttempts++;
                        final T created;
                        try {
                            created = this.supplier.get();
                        } catch (RuntimeException ex) {
                            this.buildFailures++;
                            if (lastFailure != null && lastFailure != ex) {
                                ex.addSuppressed(lastFailure);
                            }
                            lastFailure = ex;
                            continue;
                        } catch (Error err) {
                            this.buildFailures++;
                            throw err;
                        }
                        if (created == null) {
                            this.buildFailures++;
                            throw new NullPointerException("DataFixerSupplier returned null");
                        }
                        this.buildCount++;
                        this.instance = created;
                        this.supplier = null;
                        return created;
                    }
                    throw lastFailure;
                } finally {
                    this.building = false;
                }
            }
        }
    }

    /**
     * Zero-regex, branchless ASCII lookup validator and splitter for resource identifiers.
     *
     * <p>Namespaces match {@code ^[a-z0-9_.-]+$} and paths match {@code ^[a-z0-9/._-]+$}.
     * In {@link #isValidLocation(String)} and {@link #parseLocation(String, String[])}, an
     * omitted namespace ({@code "stone"} or {@code ":stone"}) defaults to
     * {@value VesselStartupAccel#DEFAULT_NAMESPACE}, while empty paths, multiple colons,
     * uppercase letters, whitespace, and non-ASCII characters are rejected.
     */
    public static final class FastIdValidator {
        private static final int ASCII_LEN = 128;
        private static final boolean[] VALID_NAMESPACE = new boolean[ASCII_LEN];
        private static final boolean[] VALID_PATH = new boolean[ASCII_LEN];

        static {
            for (int c = 'a'; c <= 'z'; c++) {
                VALID_NAMESPACE[c] = true;
                VALID_PATH[c] = true;
            }
            for (int c = '0'; c <= '9'; c++) {
                VALID_NAMESPACE[c] = true;
                VALID_PATH[c] = true;
            }
            VALID_NAMESPACE['_'] = true;
            VALID_NAMESPACE['.'] = true;
            VALID_NAMESPACE['-'] = true;

            VALID_PATH['/'] = true;
            VALID_PATH['.'] = true;
            VALID_PATH['_'] = true;
            VALID_PATH['-'] = true;
        }

        private FastIdValidator() {
        }

        /** Returns {@code true} when {@code c} is in {@code [a-z0-9_.-]}. */
        public static boolean isValidNamespaceChar(char c) {
            return VALID_NAMESPACE[c & ((c - ASCII_LEN) >> 31)];
        }

        /** Returns {@code true} when {@code c} is in {@code [a-z0-9/._-]}. */
        public static boolean isValidPathChar(char c) {
            return VALID_PATH[c & ((c - ASCII_LEN) >> 31)];
        }

        /** Returns {@code true} when {@code namespace} is non-null and matches {@code ^[a-z0-9_.-]+$}. */
        public static boolean isValidNamespace(String namespace) {
            return namespace != null && isValidNamespaceRange(namespace, 0, namespace.length());
        }

        /** Returns {@code true} when {@code path} is non-null and matches {@code ^[a-z0-9/._-]+$}. */
        public static boolean isValidPath(String path) {
            return path != null && isValidPathRange(path, 0, path.length());
        }

        /**
         * Returns {@code true} when {@code location} is a valid resource identifier with zero
         * heap allocations.
         */
        public static boolean isValidLocation(String location) {
            if (location == null) {
                return false;
            }
            int len = location.length();
            if (len == 0) {
                return false;
            }
            int colon = location.indexOf(':');
            if (colon < 0) {
                return isValidPathRange(location, 0, len);
            }
            if (colon == 0) {
                return isValidPathRange(location, 1, len);
            }
            return isValidNamespaceRange(location, 0, colon)
                && isValidPathRange(location, colon + 1, len);
        }

        /**
         * Validates {@code location} and writes {@code (namespace, path)} into {@code out2[0]}
         * and {@code out2[1]} without allocating regex matchers or {@link String#split(String)}
         * arrays. Leaves {@code out2} untouched and returns {@code false} when invalid.
         *
         * @param location candidate identifier string (may be {@code null}).
         * @param out2     output array of length at least {@code 2}.
         * @return {@code true} if valid and written to {@code out2}; {@code false} otherwise.
         * @throws IllegalArgumentException if {@code out2} is {@code null} or shorter than {@code 2}.
         */
        public static boolean parseLocation(String location, String[] out2) {
            if (out2 == null || out2.length < 2) {
                throw new IllegalArgumentException("out2 must be non-null with length >= 2");
            }
            if (location == null) {
                return false;
            }
            int len = location.length();
            if (len == 0) {
                return false;
            }
            int colon = location.indexOf(':');
            if (colon < 0) {
                if (!isValidPathRange(location, 0, len)) {
                    return false;
                }
                out2[0] = DEFAULT_NAMESPACE;
                out2[1] = location;
                return true;
            }
            if (colon == 0) {
                if (!isValidPathRange(location, 1, len)) {
                    return false;
                }
                out2[0] = DEFAULT_NAMESPACE;
                out2[1] = location.substring(1);
                return true;
            }
            if (!isValidNamespaceRange(location, 0, colon)
                || !isValidPathRange(location, colon + 1, len)) {
                return false;
            }
            out2[0] = location.substring(0, colon);
            out2[1] = location.substring(colon + 1);
            return true;
        }

        private static boolean isValidNamespaceRange(String s, int start, int end) {
            if (end <= start) {
                return false;
            }
            boolean ok = true;
            for (int i = start; i < end; i++) {
                int c = s.charAt(i);
                ok &= VALID_NAMESPACE[c & ((c - ASCII_LEN) >> 31)];
            }
            return ok;
        }

        private static boolean isValidPathRange(String s, int start, int end) {
            if (end <= start) {
                return false;
            }
            boolean ok = true;
            for (int i = start; i < end; i++) {
                int c = s.charAt(i);
                ok &= VALID_PATH[c & ((c - ASCII_LEN) >> 31)];
            }
            return ok;
        }
    }

    /**
     * Outcome of a single job executed by {@link ParallelAssetLoader}.
     *
     * @param <R> decoded asset type.
     */
    public static final class DecodeResult<R> {
        private final int index;
        private final R value;
        private final Throwable error;

        private DecodeResult(int index, R value, Throwable error) {
            this.index = index;
            this.value = value;
            this.error = error;
        }

        static <R> DecodeResult<R> success(int index, R value) {
            return new DecodeResult<R>(index, value, null);
        }

        static <R> DecodeResult<R> failure(int index, Throwable error) {
            return new DecodeResult<R>(index, null, Objects.requireNonNull(error, "error"));
        }

        /** Zero-based index matching the input job list. */
        public int index() {
            return this.index;
        }

        /** Returns {@code true} when this entry completed without error. */
        public boolean isSuccess() {
            return this.error == null;
        }

        /** Returns {@code true} when this entry failed because the batch timed out. */
        public boolean isTimedOut() {
            return this.error instanceof TimeoutException;
        }

        /** Returns the decoded value (always {@code null} when {@link #isSuccess()} is {@code false}). */
        public R value() {
            return this.value;
        }

        /** Returns the captured failure, or {@code null} on success. */
        public Throwable error() {
            return this.error;
        }

        /** Returns {@link #value()} on success, or {@code fallback} on failure. */
        public R orElse(R fallback) {
            return this.error == null ? this.value : fallback;
        }
    }

    /**
     * Bounded, on-demand short-lived daemon worker pool for decoding independent asset batches.
     *
     * <p>The single backing {@link ExecutorService} is created lazily on the first non-empty
     * batch and shut down cleanly via {@link #shutdown()} or {@link #close()}. Idle worker
     * threads are daemons with a short keep-alive timeout. Output lists always preserve exact
     * input order, isolate failures per entry without aborting siblings, and enforce a batch
     * timeout.
     */
    public static final class ParallelAssetLoader implements AutoCloseable {
        /** Maximum worker thread count for the bounded pool. */
        public static final int MAX_WORKERS = 8;
        /** Default per-batch timeout in milliseconds (30 s). */
        public static final long DEFAULT_BATCH_TIMEOUT_MS = 30_000L;
        /** Default shutdown drain wait in milliseconds (5 s). */
        public static final long DEFAULT_SHUTDOWN_TIMEOUT_MS = 5_000L;
        /** Default idle keep-alive for core daemon threads in seconds. */
        public static final long DEFAULT_KEEP_ALIVE_SECONDS = 5L;
        /** Default daemon worker thread name prefix. */
        public static final String DEFAULT_THREAD_PREFIX = "marrow-vessel-asset-";

        private final int maxWorkers;
        private final String threadNamePrefix;
        private final Object poolLock = new Object();
        private final AtomicInteger threadSeq = new AtomicInteger(1);

        private ExecutorService executor;
        private volatile boolean closed;

        /** Creates a loader using {@link #defaultWorkerCount()} and {@link #DEFAULT_THREAD_PREFIX}. */
        public ParallelAssetLoader() {
            this(defaultWorkerCount(), DEFAULT_THREAD_PREFIX);
        }

        /**
         * Creates a loader capped at {@code Math.min(maxWorkers, MAX_WORKERS)} workers.
         *
         * @throws IllegalArgumentException if {@code maxWorkers < 1}.
         */
        public ParallelAssetLoader(int maxWorkers) {
            this(maxWorkers, DEFAULT_THREAD_PREFIX);
        }

        /**
         * Creates a loader with an explicit worker bound and thread name prefix.
         *
         * @throws IllegalArgumentException if {@code maxWorkers < 1} or prefix is null/empty.
         */
        public ParallelAssetLoader(int maxWorkers, String threadNamePrefix) {
            if (maxWorkers < 1) {
                throw new IllegalArgumentException("maxWorkers must be >= 1, got " + maxWorkers);
            }
            if (threadNamePrefix == null || threadNamePrefix.isEmpty()) {
                throw new IllegalArgumentException("threadNamePrefix must be non-empty");
            }
            this.maxWorkers = Math.min(maxWorkers, MAX_WORKERS);
            this.threadNamePrefix = threadNamePrefix;
        }

        /** Returns the default worker count for the current JVM's available processor count. */
        public static int defaultWorkerCount() {
            return defaultWorkerCount(Runtime.getRuntime().availableProcessors());
        }

        /** Returns {@code Math.max(1, Math.min(8, cpus - 1))}. */
        public static int defaultWorkerCount(int cpus) {
            return Math.max(1, Math.min(MAX_WORKERS, cpus - 1));
        }

        /** Returns the effective worker count configured for this loader. */
        public int maxWorkers() {
            return this.maxWorkers;
        }

        /** Returns {@code true} if the backing executor has been created. */
        public boolean isStarted() {
            synchronized (this.poolLock) {
                return this.executor != null;
            }
        }

        /** Returns {@code true} after {@link #shutdown()} or {@link #close()} has been called. */
        public boolean isShutdown() {
            return this.closed;
        }

        /** Returns {@code true} after shutdown has completed with all worker tasks terminated. */
        public boolean isTerminated() {
            ExecutorService exec;
            synchronized (this.poolLock) {
                if (!this.closed) {
                    return false;
                }
                exec = this.executor;
            }
            return exec == null || exec.isTerminated();
        }

        /**
         * Decodes {@code jobs} with {@link #DEFAULT_BATCH_TIMEOUT_MS}.
         */
        public <R> List<DecodeResult<R>> decodeAll(List<? extends Callable<R>> jobs) {
            return decodeAll(jobs, DEFAULT_BATCH_TIMEOUT_MS, TimeUnit.MILLISECONDS);
        }

        /**
         * Submits all {@code jobs} concurrently and returns an unmodifiable list of
         * {@link DecodeResult} entries in exact input order within {@code timeout}.
         *
         * @throws NullPointerException     if {@code jobs} or {@code unit} is {@code null}.
         * @throws IllegalArgumentException if {@code timeout < 0}.
         * @throws IllegalStateException    if this loader has already been shut down.
         */
        public <R> List<DecodeResult<R>> decodeAll(
            List<? extends Callable<R>> jobs,
            long timeout,
            TimeUnit unit
        ) {
            Objects.requireNonNull(jobs, "jobs");
            Objects.requireNonNull(unit, "unit");
            if (timeout < 0L) {
                throw new IllegalArgumentException("timeout must be >= 0, got " + timeout);
            }
            if (this.closed) {
                throw new IllegalStateException("ParallelAssetLoader is shut down");
            }
            int count = jobs.size();
            if (count == 0) {
                return Collections.emptyList();
            }

            ExecutorService exec = getOrCreateExecutor();
            long deadlineNanos = System.nanoTime() + unit.toNanos(timeout);

            List<Future<R>> futures = new ArrayList<Future<R>>(count);
            List<DecodeResult<R>> results = new ArrayList<DecodeResult<R>>(count);
            for (int i = 0; i < count; i++) {
                Callable<R> job = jobs.get(i);
                if (job == null) {
                    futures.add(null);
                    results.add(DecodeResult.<R>failure(
                        i,
                        new NullPointerException("Asset decode job at index " + i + " is null")
                    ));
                    continue;
                }
                try {
                    futures.add(exec.submit(job));
                    results.add(null);
                } catch (RejectedExecutionException ex) {
                    futures.add(null);
                    results.add(DecodeResult.<R>failure(i, ex));
                }
            }

            for (int i = 0; i < count; i++) {
                Future<R> future = futures.get(i);
                if (future == null) {
                    continue;
                }
                long remainingNanos = deadlineNanos - System.nanoTime();
                if (remainingNanos <= 0L) {
                    if (future.isDone()) {
                        results.set(i, collectDone(i, future));
                    } else {
                        future.cancel(true);
                        results.set(i, DecodeResult.<R>failure(
                            i,
                            new TimeoutException("Asset decode batch timed out at index " + i)
                        ));
                    }
                    continue;
                }
                try {
                    R value = future.get(remainingNanos, TimeUnit.NANOSECONDS);
                    results.set(i, DecodeResult.<R>success(i, value));
                } catch (ExecutionException ex) {
                    Throwable cause = ex.getCause() != null ? ex.getCause() : ex;
                    results.set(i, DecodeResult.<R>failure(i, cause));
                } catch (TimeoutException ex) {
                    future.cancel(true);
                    results.set(i, DecodeResult.<R>failure(i, ex));
                } catch (CancellationException ex) {
                    results.set(i, DecodeResult.<R>failure(i, ex));
                } catch (InterruptedException ex) {
                    Thread.currentThread().interrupt();
                    future.cancel(true);
                    results.set(i, DecodeResult.<R>failure(i, ex));
                    for (int j = i + 1; j < count; j++) {
                        Future<R> rem = futures.get(j);
                        if (rem != null) {
                            if (rem.isDone()) {
                                results.set(j, collectDone(j, rem));
                            } else {
                                rem.cancel(true);
                                results.set(j, DecodeResult.<R>failure(
                                    j,
                                    new InterruptedException("Asset decode batch interrupted at index " + j)
                                ));
                            }
                        }
                    }
                    break;
                }
            }
            return Collections.unmodifiableList(results);
        }

        private static <R> DecodeResult<R> collectDone(int index, Future<R> future) {
            try {
                return DecodeResult.<R>success(index, future.get());
            } catch (ExecutionException ex) {
                Throwable cause = ex.getCause() != null ? ex.getCause() : ex;
                return DecodeResult.<R>failure(index, cause);
            } catch (CancellationException ex) {
                return DecodeResult.<R>failure(index, ex);
            } catch (InterruptedException ex) {
                Thread.currentThread().interrupt();
                future.cancel(true);
                return DecodeResult.<R>failure(index, ex);
            }
        }

        private ExecutorService getOrCreateExecutor() {
            synchronized (this.poolLock) {
                if (this.closed) {
                    throw new IllegalStateException("ParallelAssetLoader is shut down");
                }
                if (this.executor == null) {
                    final String prefix = this.threadNamePrefix;
                    final AtomicInteger seq = this.threadSeq;
                    ThreadFactory factory = new ThreadFactory() {
                        @Override
                        public Thread newThread(Runnable r) {
                            Thread t = new Thread(r, prefix + seq.getAndIncrement());
                            t.setDaemon(true);
                            return t;
                        }
                    };
                    ThreadPoolExecutor pool = new ThreadPoolExecutor(
                        this.maxWorkers,
                        this.maxWorkers,
                        DEFAULT_KEEP_ALIVE_SECONDS,
                        TimeUnit.SECONDS,
                        new LinkedBlockingQueue<Runnable>(),
                        factory
                    );
                    pool.allowCoreThreadTimeOut(true);
                    this.executor = pool;
                }
                return this.executor;
            }
        }

        /**
         * Shuts down the backing executor, waiting up to {@link #DEFAULT_SHUTDOWN_TIMEOUT_MS}
         * for termination (escalating to {@link ExecutorService#shutdownNow()} halfway through).
         */
        public void shutdown() {
            shutdown(DEFAULT_SHUTDOWN_TIMEOUT_MS, TimeUnit.MILLISECONDS);
        }

        /**
         * Shuts down the backing executor and waits up to {@code timeout} for termination.
         *
         * @return {@code true} if the executor terminated within the timeout.
         * @throws NullPointerException     if {@code unit} is {@code null}.
         * @throws IllegalArgumentException if {@code timeout < 0}.
         */
        public boolean shutdown(long timeout, TimeUnit unit) {
            Objects.requireNonNull(unit, "unit");
            if (timeout < 0L) {
                throw new IllegalArgumentException("timeout must be >= 0, got " + timeout);
            }
            ExecutorService exec;
            synchronized (this.poolLock) {
                this.closed = true;
                exec = this.executor;
            }
            if (exec == null) {
                return true;
            }
            exec.shutdown();
            long totalNanos = unit.toNanos(timeout);
            long gracefulNanos = totalNanos / 2L;
            long forcedNanos = totalNanos - gracefulNanos;
            try {
                if (exec.awaitTermination(gracefulNanos, TimeUnit.NANOSECONDS)) {
                    return true;
                }
                exec.shutdownNow();
                return exec.awaitTermination(forcedNanos, TimeUnit.NANOSECONDS);
            } catch (InterruptedException ex) {
                exec.shutdownNow();
                Thread.currentThread().interrupt();
                return exec.isTerminated();
            }
        }

        @Override
        public void close() {
            shutdown();
        }
    }

    /**
     * Thread-safe monotonic nanosecond timer tracking named bootstrap phases and formatting a
     * compact, locale-independent RFC 8259 JSON summary.
     */
    public static final class StartupPhaseTimer {
        private final LongSupplier nanoClock;
        private final Object lock = new Object();
        private final Map<String, PhaseStats> phases = new LinkedHashMap<String, PhaseStats>();
        private final Map<String, Long> activeNamed = new LinkedHashMap<String, Long>();

        private long originNanos;
        private long maxElapsedNanos;
        private long finishedElapsedNanos;
        private boolean finished;
        private int activeScopes;
        private long generation;

        private static final class PhaseStats {
            long durationNanos;
            int calls;
        }

        /** Immutable snapshot of one accumulated phase entry. */
        public static final class PhaseSnapshot {
            private final String name;
            private final long durationNanos;
            private final int calls;

            PhaseSnapshot(String name, long durationNanos, int calls) {
                this.name = name;
                this.durationNanos = durationNanos;
                this.calls = calls;
            }

            /** Phase name. */
            public String name() {
                return this.name;
            }

            /** Accumulated non-negative duration in nanoseconds. */
            public long durationNanos() {
                return this.durationNanos;
            }

            /** Accumulated duration in milliseconds. */
            public double durationMs() {
                return this.durationNanos / 1_000_000.0d;
            }

            /** Number of completed measurements accumulated into this phase. */
            public int calls() {
                return this.calls;
            }
        }

        /** Idempotent {@link AutoCloseable} handle returned by {@link #open(String)}. */
        public final class PhaseScope implements AutoCloseable {
            private final String phase;
            private final long startNanos;
            private final long scopeGeneration;
            private final AtomicBoolean closed = new AtomicBoolean();

            PhaseScope(String phase, long startNanos, long scopeGeneration) {
                this.phase = phase;
                this.startNanos = startNanos;
                this.scopeGeneration = scopeGeneration;
            }

            /** Name of the phase tracked by this scope. */
            public String phase() {
                return this.phase;
            }

            @Override
            public void close() {
                if (this.closed.compareAndSet(false, true)) {
                    long endNanos = StartupPhaseTimer.this.nanoClock.getAsLong();
                    StartupPhaseTimer.this.finishScope(
                        this.phase, this.startNanos, endNanos, this.scopeGeneration
                    );
                }
            }
        }

        /** Creates a timer backed by {@link System#nanoTime()}. */
        public StartupPhaseTimer() {
            this(System::nanoTime);
        }

        /**
         * Creates a timer backed by a custom nanosecond clock (for deterministic testing).
         *
         * @throws NullPointerException if {@code nanoClock} is {@code null}.
         */
        public StartupPhaseTimer(LongSupplier nanoClock) {
            this.nanoClock = Objects.requireNonNull(nanoClock, "nanoClock");
            this.originNanos = nanoClock.getAsLong();
        }

        /**
         * Begins a named phase for imperative {@link #begin(String)} / {@link #end(String)} use.
         *
         * @throws IllegalArgumentException if {@code phase} is {@code null} or empty.
         * @throws IllegalStateException    if {@code phase} is already active via {@link #begin(String)}.
         */
        public void begin(String phase) {
            validatePhase(phase);
            synchronized (this.lock) {
                long now = this.nanoClock.getAsLong();
                if (this.activeNamed.containsKey(phase)) {
                    throw new IllegalStateException("Phase already active: " + phase);
                }
                advanceElapsedLocked(now);
                this.activeNamed.put(phase, Long.valueOf(now));
                ensureStatsLocked(phase);
            }
        }

        /**
         * Ends an active phase started with {@link #begin(String)}.
         *
         * @return recorded non-negative duration in nanoseconds.
         * @throws IllegalArgumentException if {@code phase} is {@code null} or empty.
         * @throws IllegalStateException    if {@code phase} is not currently active.
         */
        public long end(String phase) {
            validatePhase(phase);
            synchronized (this.lock) {
                long now = this.nanoClock.getAsLong();
                Long started = this.activeNamed.remove(phase);
                if (started == null) {
                    throw new IllegalStateException("Phase not started: " + phase);
                }
                long duration = clampDelta(started.longValue(), now);
                advanceElapsedLocked(now);
                addDurationLocked(phase, duration);
                return duration;
            }
        }

        /**
         * Opens a scoped measurement for {@code phase}. Safe for concurrent scopes sharing a name.
         */
        public PhaseScope open(String phase) {
            validatePhase(phase);
            long now;
            long gen;
            synchronized (this.lock) {
                now = this.nanoClock.getAsLong();
                advanceElapsedLocked(now);
                this.activeScopes++;
                gen = this.generation;
                ensureStatsLocked(phase);
            }
            return new PhaseScope(phase, now, gen);
        }

        void finishScope(String phase, long startNanos, long endNanos, long scopeGeneration) {
            synchronized (this.lock) {
                if (scopeGeneration != this.generation) {
                    return;
                }
                this.activeScopes--;
                long duration = clampDelta(startNanos, endNanos);
                advanceElapsedLocked(endNanos);
                addDurationLocked(phase, duration);
            }
        }

        /** Records an externally measured {@code [startNanos, endNanos]} span. */
        public long record(String phase, long startNanos, long endNanos) {
            validatePhase(phase);
            long duration = clampDelta(startNanos, endNanos);
            synchronized (this.lock) {
                advanceElapsedLocked(endNanos);
                addDurationLocked(phase, duration);
            }
            return duration;
        }

        /** Records an explicit non-negative duration in nanoseconds for {@code phase}. */
        public void recordDurationNanos(String phase, long durationNanos) {
            validatePhase(phase);
            if (durationNanos < 0L) {
                throw new IllegalArgumentException("durationNanos must be >= 0, got " + durationNanos);
            }
            synchronized (this.lock) {
                addDurationLocked(phase, durationNanos);
            }
        }

        /**
         * Freezes the timer's wall-clock elapsed duration at the current clock reading.
         *
         * @return total duration in nanoseconds (guaranteed {@code >= phaseSumNanos()}).
         */
        public long finish() {
            long now = this.nanoClock.getAsLong();
            synchronized (this.lock) {
                advanceElapsedLocked(now);
                if (!this.finished) {
                    this.finished = true;
                    this.finishedElapsedNanos = this.maxElapsedNanos;
                }
                return Math.max(this.finishedElapsedNanos, sumNanosLocked());
            }
        }

        /** Clears all recorded phases and resets the origin timestamp to the current clock value. */
        public void reset() {
            synchronized (this.lock) {
                long now = this.nanoClock.getAsLong();
                this.phases.clear();
                this.activeNamed.clear();
                this.originNanos = now;
                this.maxElapsedNanos = 0L;
                this.finishedElapsedNanos = 0L;
                this.finished = false;
                this.activeScopes = 0;
                this.generation++;
            }
        }

        /** Returns the number of distinct phases registered on this timer. */
        public int phaseCount() {
            synchronized (this.lock) {
                return this.phases.size();
            }
        }

        /** Returns accumulated nanoseconds for {@code phase}, or {@code 0} if unseen. */
        public long phaseNanos(String phase) {
            validatePhase(phase);
            synchronized (this.lock) {
                PhaseStats stats = this.phases.get(phase);
                return stats == null ? 0L : stats.durationNanos;
            }
        }

        /** Returns accumulated milliseconds for {@code phase}, or {@code 0.0} if unseen. */
        public double phaseMs(String phase) {
            return phaseNanos(phase) / 1_000_000.0d;
        }

        /** Returns the saturated sum of all recorded phase durations in nanoseconds. */
        public long phaseSumNanos() {
            synchronized (this.lock) {
                return sumNanosLocked();
            }
        }

        /** Returns {@link #phaseSumNanos()} in milliseconds. */
        public double phaseSumMs() {
            return phaseSumNanos() / 1_000_000.0d;
        }

        /** Returns monotonic elapsed wall-clock nanoseconds since creation or reset. */
        public long wallNanos() {
            long now = this.nanoClock.getAsLong();
            synchronized (this.lock) {
                return wallNanosLocked(now);
            }
        }

        /** Returns {@link #wallNanos()} in milliseconds. */
        public double wallMs() {
            return wallNanos() / 1_000_000.0d;
        }

        /**
         * Returns {@code Math.max(wallNanos(), phaseSumNanos())} so total never drops below
         * the sum of recorded phases even when phases overlap across threads.
         */
        public long totalNanos() {
            long now = this.nanoClock.getAsLong();
            synchronized (this.lock) {
                return Math.max(wallNanosLocked(now), sumNanosLocked());
            }
        }

        /** Returns {@link #totalNanos()} in milliseconds (guaranteed {@code >= phaseSumMs()}). */
        public double totalMs() {
            return totalNanos() / 1_000_000.0d;
        }

        /** Returns an immutable snapshot list of all registered phases in first-seen order. */
        public List<PhaseSnapshot> snapshot() {
            synchronized (this.lock) {
                List<PhaseSnapshot> out = new ArrayList<PhaseSnapshot>(this.phases.size());
                for (Map.Entry<String, PhaseStats> entry : this.phases.entrySet()) {
                    PhaseStats stats = entry.getValue();
                    out.add(new PhaseSnapshot(entry.getKey(), stats.durationNanos, stats.calls));
                }
                return Collections.unmodifiableList(out);
            }
        }

        /**
         * Exports a compact, locale-independent RFC 8259 JSON summary of startup timings.
         *
         * <p>Millisecond values are emitted with three decimal digits (microsecond precision).
         * {@code total_ms} is computed as {@code max(wall_micros, sum(phase_micros))} so the
         * serialized {@code total_ms} is always {@code >=} the sum of serialized phase durations
         * with no rounding inversion.
         */
        public String formatJson() {
            long now = this.nanoClock.getAsLong();
            List<PhaseSnapshot> snap;
            long wallNs;
            long sumNs;
            int active;
            synchronized (this.lock) {
                wallNs = wallNanosLocked(now);
                sumNs = sumNanosLocked();
                active = this.activeNamed.size() + this.activeScopes;
                snap = new ArrayList<PhaseSnapshot>(this.phases.size());
                for (Map.Entry<String, PhaseStats> entry : this.phases.entrySet()) {
                    PhaseStats stats = entry.getValue();
                    snap.add(new PhaseSnapshot(entry.getKey(), stats.durationNanos, stats.calls));
                }
            }

            long[] phaseMicros = new long[snap.size()];
            long sumMicros = 0L;
            for (int i = 0; i < snap.size(); i++) {
                long us = nanosToMicros(snap.get(i).durationNanos());
                phaseMicros[i] = us;
                sumMicros = saturatedAdd(sumMicros, us);
            }
            long wallMicros = nanosToMicros(wallNs);
            long totalMicros = Math.max(wallMicros, sumMicros);
            long totalNs = Math.max(wallNs, sumNs);

            StringBuilder sb = new StringBuilder(128 + snap.size() * 64);
            sb.append("{\"total_ms\":");
            appendMicrosAsMillis(sb, totalMicros);
            sb.append(",\"wall_ms\":");
            appendMicrosAsMillis(sb, wallMicros);
            sb.append(",\"phase_sum_ms\":");
            appendMicrosAsMillis(sb, sumMicros);
            sb.append(",\"total_ns\":").append(totalNs);
            sb.append(",\"active\":").append(active);
            sb.append(",\"phases\":[");
            for (int i = 0; i < snap.size(); i++) {
                PhaseSnapshot ps = snap.get(i);
                if (i > 0) {
                    sb.append(',');
                }
                sb.append("{\"name\":");
                HostDiagRing.appendJsonString(sb, ps.name());
                sb.append(",\"duration_ms\":");
                appendMicrosAsMillis(sb, phaseMicros[i]);
                sb.append(",\"duration_ns\":").append(ps.durationNanos());
                sb.append(",\"calls\":").append(ps.calls());
                sb.append('}');
            }
            sb.append("]}");
            return sb.toString();
        }

        private PhaseStats ensureStatsLocked(String phase) {
            PhaseStats stats = this.phases.get(phase);
            if (stats == null) {
                stats = new PhaseStats();
                this.phases.put(phase, stats);
            }
            return stats;
        }

        private void addDurationLocked(String phase, long durationNanos) {
            PhaseStats stats = ensureStatsLocked(phase);
            stats.durationNanos = saturatedAdd(stats.durationNanos, durationNanos);
            if (stats.calls < Integer.MAX_VALUE) {
                stats.calls++;
            }
        }

        private void advanceElapsedLocked(long now) {
            long sinceOrigin = now - this.originNanos;
            if (sinceOrigin > this.maxElapsedNanos) {
                this.maxElapsedNanos = sinceOrigin;
            }
        }

        private long wallNanosLocked(long now) {
            if (this.finished) {
                return this.finishedElapsedNanos;
            }
            advanceElapsedLocked(now);
            return this.maxElapsedNanos;
        }

        private long sumNanosLocked() {
            long sum = 0L;
            for (PhaseStats stats : this.phases.values()) {
                sum = saturatedAdd(sum, stats.durationNanos);
            }
            return sum;
        }

        private static void validatePhase(String phase) {
            if (phase == null || phase.isEmpty()) {
                throw new IllegalArgumentException("phase must be non-null and non-empty");
            }
        }

        private static long clampDelta(long startNanos, long endNanos) {
            long delta = endNanos - startNanos;
            return delta < 0L ? 0L : delta;
        }

        private static long saturatedAdd(long a, long b) {
            long sum = a + b;
            return ((a ^ sum) & (b ^ sum)) < 0L ? Long.MAX_VALUE : sum;
        }

        private static long nanosToMicros(long nanos) {
            if (nanos <= 0L) {
                return 0L;
            }
            if (nanos >= Long.MAX_VALUE - 500L) {
                return Long.MAX_VALUE / 1000L;
            }
            return (nanos + 500L) / 1000L;
        }

        private static void appendMicrosAsMillis(StringBuilder sb, long micros) {
            long safe = micros < 0L ? 0L : micros;
            long whole = safe / 1000L;
            long frac = safe % 1000L;
            sb.append(whole).append('.');
            if (frac < 100L) {
                sb.append('0');
            }
            if (frac < 10L) {
                sb.append('0');
            }
            sb.append(frac);
        }
    }
}
