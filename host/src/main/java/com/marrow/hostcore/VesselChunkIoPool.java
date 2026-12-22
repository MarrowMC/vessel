package com.marrow.hostcore;

import java.io.ByteArrayOutputStream;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.Callable;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.locks.Condition;
import java.util.concurrent.locks.ReentrantLock;
import java.util.zip.CRC32;
import java.util.zip.DataFormatException;
import java.util.zip.Deflater;
import java.util.zip.Inflater;

/**
 * Bounded, standalone daemon worker pool for asynchronous chunk I/O and codec work.
 *
 * <p>Features pure Java 8, zero-dependency execution compatible with Minecraft 1.7.10, 1.21.1,
 * and 26.1.2:
 * <ul>
 *   <li>Priority min-heap ordered by {@code (priorityTier, squaredDistFromFocusChunk, generationSeq)}
 *       with O(n) zero-allocation reprioritization when {@link #setFocusChunk(int, int, int)} moves.</li>
 *   <li>O(1) in-flight deduplication backed by {@link ConcurrentHashMap} keyed on packed 64-bit
 *       {@code (dim, cx, cz)} with exact 96-bit collision chaining so concurrent requests coalesce
 *       onto one {@link CompletableFuture} without cross-dimension or cross-chunk aliasing.</li>
 *   <li>Generation-stamped {@link #onWorldUnload(int)} and {@link #cancelFarChunks(int, int)} that
 *       cancel stale queued tasks and detach stale running tasks without blocking on I/O or
 *       delivering cross-world payloads.</li>
 *   <li>Reusable {@link ThreadLocal} zlib/raw {@link Inflater}, {@link Deflater}, {@link CRC32},
 *       and 16 KiB scratch buffer enforcing a strict 4 MiB default zip-bomb output cap.</li>
 *   <li>Idempotent {@link #shutdown(long)} that joins worker threads and releases every worker's
 *       native zlib context with zero leaked threads or handles.</li>
 * </ul>
 */
public final class VesselChunkIoPool implements AutoCloseable {
    /** Minimum allowed worker thread count. */
    public static final int MIN_WORKERS = 1;
    /** Upper bound for the default CPU-derived worker thread count. */
    public static final int MAX_DEFAULT_WORKERS = 8;
    /** Maximum allowed explicit worker thread count. */
    public static final int MAX_WORKERS = 64;
    /** Default daemon worker thread name prefix. */
    public static final String DEFAULT_THREAD_PREFIX = "vessel-chunk-io-";
    /** Default shutdown join timeout used by {@link #close()} in milliseconds. */
    public static final long DEFAULT_SHUTDOWN_TIMEOUT_MS = 5_000L;

    /** Highest priority tier for chunks blocking immediate rendering or player movement. */
    public static final int PRIORITY_IMMEDIATE = 0;
    /** High priority tier for inner-ring chunks around the player. */
    public static final int PRIORITY_HIGH = 1;
    /** Standard priority tier for normal chunk loads. */
    public static final int PRIORITY_NORMAL = 2;
    /** Low priority tier for background prefetch or perimeter loads. */
    public static final int PRIORITY_LOW = 3;

    /** Size in bytes of each reusable thread-local codec scratch buffer (16 KiB). */
    public static final int SCRATCH_BUFFER_BYTES = 16_384;
    /** Default maximum decompressed chunk payload size in bytes (4 MiB zip-bomb cap). */
    public static final int DEFAULT_MAX_OUTPUT_BYTES = 4 * 1024 * 1024;

    private static final int INITIAL_HEAP_CAPACITY = 64;
    private static final long MAX_SAFE_COORD_DELTA = 3_037_000_499L;
    private static final long MAX_TIMEOUT_MS = Long.MAX_VALUE / 2_000_000L;
    private static final byte[] EMPTY_BYTES = new byte[0];

    private static final int GZIP_MAGIC_0 = 0x1F;
    private static final int GZIP_MAGIC_1 = 0x8B;
    private static final int GZIP_METHOD_DEFLATE = 8;
    private static final int GZIP_FLAG_FHCRC = 1 << 1;
    private static final int GZIP_FLAG_FEXTRA = 1 << 2;
    private static final int GZIP_FLAG_FNAME = 1 << 3;
    private static final int GZIP_FLAG_FCOMMENT = 1 << 4;
    private static final int GZIP_FLAG_RESERVED_MASK = 0xE0;

    private static final int STATE_QUEUED = 0;
    private static final int STATE_RUNNING = 1;
    private static final int STATE_COMPLETED = 2;
    private static final int STATE_CANCELLED = 3;
    private static final int STATE_FAILED = 4;
    private static final int STATE_PUBLISHING = 5;

    private static final int OP_RAW = 0;
    private static final int OP_DECOMPRESS = 1;
    private static final int CODEC_NONE = -1;
    private static final int CAP_UNBOUNDED = -1;

    private static final AtomicInteger TOTAL_ACTIVE_NATIVE_HANDLES = new AtomicInteger();
    private static final ThreadLocal<CodecState> CODEC_LOCAL = new ThreadLocal<CodecState>();

    /** Supported Anvil chunk payload compression schemes. */
    public enum Compression {
        /** Uncompressed raw chunk bytes. */
        NONE,
        /** RFC 1952 GZIP-compressed chunk payload (region scheme 1). */
        GZIP,
        /** RFC 1950 Zlib-compressed chunk payload (region scheme 2). */
        ZLIB
    }

    /** Immutable snapshot of exact pool execution, byte, and queue counters. */
    public static final class IoStats {
        private final long submitted;
        private final long coalesced;
        private final long completed;
        private final long cancelled;
        private final long failed;
        private final long bytesRead;
        private final long bytesDecompressed;
        private final int queueDepth;

        IoStats(
            long submitted,
            long coalesced,
            long completed,
            long cancelled,
            long failed,
            long bytesRead,
            long bytesDecompressed,
            int queueDepth
        ) {
            this.submitted = submitted;
            this.coalesced = coalesced;
            this.completed = completed;
            this.cancelled = cancelled;
            this.failed = failed;
            this.bytesRead = bytesRead;
            this.bytesDecompressed = bytesDecompressed;
            this.queueDepth = queueDepth;
        }

        /** Total accepted submit calls (including coalesced duplicates). */
        public long submitted() { return submitted; }
        /** Submit calls coalesced onto an existing in-flight task. */
        public long coalesced() { return coalesced; }
        /** Unique tasks completed normally without being invalidated or cancelled. */
        public long completed() { return completed; }
        /** Unique tasks cancelled before completion or invalidated by world unload. */
        public long cancelled() { return cancelled; }
        /** Unique tasks that terminated with an exception or error. */
        public long failed() { return failed; }
        /** Cumulative raw payload bytes returned by completed chunk loaders. */
        public long bytesRead() { return bytesRead; }
        /** Cumulative decompressed payload bytes produced by this pool's workers. */
        public long bytesDecompressed() { return bytesDecompressed; }
        /** Current number of queued tasks waiting to be picked up by a worker. */
        public int queueDepth() { return queueDepth; }

        @Override
        public boolean equals(Object obj) {
            if (this == obj) {
                return true;
            }
            if (!(obj instanceof IoStats)) {
                return false;
            }
            IoStats other = (IoStats) obj;
            return submitted == other.submitted
                && coalesced == other.coalesced
                && completed == other.completed
                && cancelled == other.cancelled
                && failed == other.failed
                && bytesRead == other.bytesRead
                && bytesDecompressed == other.bytesDecompressed
                && queueDepth == other.queueDepth;
        }

        @Override
        public int hashCode() {
            int h = Long.hashCode(submitted);
            h = 31 * h + Long.hashCode(coalesced);
            h = 31 * h + Long.hashCode(completed);
            h = 31 * h + Long.hashCode(cancelled);
            h = 31 * h + Long.hashCode(failed);
            h = 31 * h + Long.hashCode(bytesRead);
            h = 31 * h + Long.hashCode(bytesDecompressed);
            h = 31 * h + queueDepth;
            return h;
        }

        @Override
        public String toString() {
            return "IoStats{submitted=" + submitted
                + ", coalesced=" + coalesced
                + ", completed=" + completed
                + ", cancelled=" + cancelled
                + ", failed=" + failed
                + ", bytesRead=" + bytesRead
                + ", bytesDecompressed=" + bytesDecompressed
                + ", queueDepth=" + queueDepth + "}";
        }
    }

    private static final class FocusChunk {
        final int dim;
        final int cx;
        final int cz;

        FocusChunk(int dim, int cx, int cz) {
            this.dim = dim;
            this.cx = cx;
            this.cz = cz;
        }
    }

    private static final class PendingTask {
        final int dim;
        final int cx;
        final int cz;
        final int opKind;
        final int codecType;
        final int maxOutputBytes;
        final long packedKey;
        final long dimGeneration;
        final long generationSeq;
        final Callable<byte[]> loader;
        final CompletableFuture<byte[]> future;
        final Object publishLock = new Object();

        int priorityTier;
        long cachedDistSq;
        int heapIndex;
        int state;
        PendingTask collisionNext;

        PendingTask(
            int dim,
            int cx,
            int cz,
            int opKind,
            int codecType,
            int maxOutputBytes,
            long packedKey,
            int priorityTier,
            long cachedDistSq,
            long dimGeneration,
            long generationSeq,
            Callable<byte[]> loader
        ) {
            this.dim = dim;
            this.cx = cx;
            this.cz = cz;
            this.opKind = opKind;
            this.codecType = codecType;
            this.maxOutputBytes = maxOutputBytes;
            this.packedKey = packedKey;
            this.priorityTier = priorityTier;
            this.cachedDistSq = cachedDistSq;
            this.dimGeneration = dimGeneration;
            this.generationSeq = generationSeq;
            this.loader = loader;
            this.future = new CompletableFuture<byte[]>();
            this.heapIndex = -1;
            this.state = STATE_QUEUED;
        }

        boolean matchesCoord(int targetDim, int targetCx, int targetCz) {
            return dim == targetDim && cx == targetCx && cz == targetCz;
        }

        boolean matches(
            int targetDim,
            int targetCx,
            int targetCz,
            int targetOpKind,
            int targetCodecType,
            int targetMaxOutputBytes
        ) {
            return dim == targetDim
                && cx == targetCx
                && cz == targetCz
                && opKind == targetOpKind
                && codecType == targetCodecType
                && maxOutputBytes == targetMaxOutputBytes;
        }
    }

    private static final class CodecState {
        final VesselChunkIoPool owner;
        final byte[] scratch = new byte[SCRATCH_BUFFER_BYTES];
        private Inflater zlibInflater;
        private Inflater rawInflater;
        private Deflater zlibDeflater;
        private CRC32 crc32;
        private int deflaterLevel = Deflater.DEFAULT_COMPRESSION;
        private boolean closed;

        CodecState(VesselChunkIoPool owner) {
            this.owner = owner;
        }

        Inflater zlibInflater() {
            if (zlibInflater == null) {
                zlibInflater = new Inflater(false);
                incrementHandles();
            }
            return zlibInflater;
        }

        Inflater rawInflater() {
            if (rawInflater == null) {
                rawInflater = new Inflater(true);
                incrementHandles();
            }
            return rawInflater;
        }

        Deflater zlibDeflater(int level) {
            if (zlibDeflater == null) {
                zlibDeflater = new Deflater(level);
                deflaterLevel = level;
                incrementHandles();
            } else {
                zlibDeflater.reset();
                if (deflaterLevel != level) {
                    zlibDeflater.setLevel(level);
                    deflaterLevel = level;
                }
            }
            return zlibDeflater;
        }

        CRC32 crc32() {
            if (crc32 == null) {
                crc32 = new CRC32();
            }
            return crc32;
        }

        private void incrementHandles() {
            TOTAL_ACTIVE_NATIVE_HANDLES.incrementAndGet();
            if (owner != null) {
                owner.activeNativeHandles.incrementAndGet();
            }
        }

        private void decrementHandles(int count) {
            if (count <= 0) {
                return;
            }
            TOTAL_ACTIVE_NATIVE_HANDLES.addAndGet(-count);
            if (owner != null) {
                owner.activeNativeHandles.addAndGet(-count);
            }
        }

        void close() {
            if (closed) {
                return;
            }
            closed = true;
            int released = 0;
            if (zlibInflater != null) {
                zlibInflater.end();
                zlibInflater = null;
                released++;
            }
            if (rawInflater != null) {
                rawInflater.end();
                rawInflater = null;
                released++;
            }
            if (zlibDeflater != null) {
                zlibDeflater.end();
                zlibDeflater = null;
                released++;
            }
            crc32 = null;
            decrementHandles(released);
        }
    }

    private static final class WorkerThread extends Thread {
        final VesselChunkIoPool owner;

        WorkerThread(VesselChunkIoPool owner, String name) {
            super(name);
            this.owner = owner;
            setDaemon(true);
        }

        @Override
        public void run() {
            try {
                owner.workerLoop();
            } finally {
                releaseCurrentThreadCodec();
            }
        }
    }

    private final String threadNamePrefix;
    private final WorkerThread[] workers;
    private final ReentrantLock queueLock = new ReentrantLock();
    private final Condition notEmpty = queueLock.newCondition();
    private final ConcurrentHashMap<Long, PendingTask> inFlight =
        new ConcurrentHashMap<Long, PendingTask>();
    private final Map<Integer, Long> dimGenerations = new HashMap<Integer, Long>();
    private final List<PendingTask> runningTasks;
    private final AtomicInteger activeNativeHandles = new AtomicInteger();

    private PendingTask[] heap = new PendingTask[INITIAL_HEAP_CAPACITY];
    private int heapSize;
    private int inFlightCount;
    private long nextSeq;
    private boolean shutdown;

    private volatile FocusChunk focus = new FocusChunk(0, 0, 0);
    private volatile Runnable beforePublishHookForTest;

    private long submittedCount;
    private long coalescedCount;
    private long completedCount;
    private long cancelledCount;
    private long failedCount;
    private long bytesReadCount;
    private long bytesDecompressedCount;

    /**
     * Returns the default bounded worker count:
     * {@code Math.max(1, Math.min(8, Runtime.getRuntime().availableProcessors() / 2))}.
     */
    public static int defaultWorkerCount() {
        return Math.max(MIN_WORKERS, Math.min(MAX_DEFAULT_WORKERS, Runtime.getRuntime().availableProcessors() / 2));
    }

    /** Creates a pool with {@link #defaultWorkerCount()} daemon workers and default thread naming. */
    public VesselChunkIoPool() {
        this(defaultWorkerCount(), DEFAULT_THREAD_PREFIX);
    }

    /**
     * Creates a pool with the given bounded daemon worker count.
     *
     * @param workerCount number of daemon workers in {@code [1, 64]}
     */
    public VesselChunkIoPool(int workerCount) {
        this(workerCount, DEFAULT_THREAD_PREFIX);
    }

    /**
     * Creates a pool with the given bounded daemon worker count and thread name prefix.
     *
     * @param workerCount number of daemon workers in {@code [1, 64]}
     * @param threadNamePrefix non-empty prefix appended with the zero-based worker index
     */
    public VesselChunkIoPool(int workerCount, String threadNamePrefix) {
        if (workerCount < MIN_WORKERS || workerCount > MAX_WORKERS) {
            throw new IllegalArgumentException(
                "workerCount must be in [" + MIN_WORKERS + ", " + MAX_WORKERS + "], got " + workerCount);
        }
        Objects.requireNonNull(threadNamePrefix, "threadNamePrefix");
        if (threadNamePrefix.isEmpty()) {
            throw new IllegalArgumentException("threadNamePrefix must not be empty");
        }
        this.threadNamePrefix = threadNamePrefix;
        this.runningTasks = new ArrayList<PendingTask>(workerCount);
        this.workers = new WorkerThread[workerCount];
        try {
            for (int i = 0; i < workerCount; i++) {
                WorkerThread worker = new WorkerThread(this, threadNamePrefix + i);
                this.workers[i] = worker;
                worker.start();
            }
        } catch (Throwable t) {
            try {
                shutdown(DEFAULT_SHUTDOWN_TIMEOUT_MS);
            } catch (Throwable cleanupErr) {
                if (cleanupErr instanceof VirtualMachineError) {
                    throw (VirtualMachineError) cleanupErr;
                }
                t.addSuppressed(cleanupErr);
            }
            throw t;
        }
    }

    /**
     * Packs {@code (dim, cx, cz)} into a 64-bit key (16-bit dim, 24-bit cx, 24-bit cz).
     *
     * <p>Bijective for standard dimensions {@code [-32768, 32767]} and chunk coordinates
     * {@code [-8388608, 8388607]}. Values outside that range remain collision-safe inside
     * {@link VesselChunkIoPool} because each bucket chains full 96-bit {@code (dim, cx, cz)} keys.
     */
    public static long packChunkKey(int dim, int cx, int cz) {
        return (((long) (dim & 0xFFFF)) << 48)
            | (((long) (cx & 0xFFFFFF)) << 24)
            | ((long) (cz & 0xFFFFFF));
    }

    /** Returns the number of daemon worker threads owned by this pool. */
    public int workerCount() {
        return workers.length;
    }

    /** Returns the thread name prefix used by this pool's daemon workers. */
    public String threadNamePrefix() {
        return threadNamePrefix;
    }

    /** Returns {@code true} if {@link #shutdown(long)} or {@link #close()} has been invoked. */
    public boolean isShutdown() {
        queueLock.lock();
        try {
            return shutdown;
        } finally {
            queueLock.unlock();
        }
    }

    /** Returns {@code true} if the pool is shut down and every worker thread has exited. */
    public boolean isTerminated() {
        if (!isShutdown()) {
            return false;
        }
        for (int i = 0; i < workers.length; i++) {
            if (workers[i] != null && workers[i].isAlive()) {
                return false;
            }
        }
        return true;
    }

    /** Returns the current focus dimension used to prioritize queued chunks. */
    public int focusDim() {
        return focus.dim;
    }

    /** Returns the current focus chunk X coordinate. */
    public int focusChunkX() {
        return focus.cx;
    }

    /** Returns the current focus chunk Z coordinate. */
    public int focusChunkZ() {
        return focus.cz;
    }

    /**
     * Returns the overflow-safe squared Euclidean chunk distance from the current focus chunk
     * within the focus dimension.
     */
    public long squaredDistFromFocusChunk(int cx, int cz) {
        FocusChunk snapshot = focus;
        return saturatedDistSq(cx, cz, snapshot.cx, snapshot.cz);
    }

    /**
     * Returns the overflow-safe squared Euclidean chunk distance from the current focus chunk,
     * or {@link Long#MAX_VALUE} when {@code dim} differs from the current focus dimension.
     */
    public long squaredDistFromFocusChunk(int dim, int cx, int cz) {
        return computeDistSq(focus, dim, cx, cz);
    }

    /**
     * Updates the focus chunk atomically and rebuilds the queued min-heap in O(n) time.
     *
     * <p>Returns immediately without acquiring locks or allocating when {@code (dim, cx, cz)} is
     * unchanged.
     */
    public void setFocusChunk(int dim, int cx, int cz) {
        FocusChunk current = focus;
        if (dim == current.dim && cx == current.cx && cz == current.cz) {
            return;
        }
        queueLock.lock();
        try {
            FocusChunk locked = focus;
            if (dim == locked.dim && cx == locked.cx && cz == locked.cz) {
                return;
            }
            FocusChunk updated = new FocusChunk(dim, cx, cz);
            focus = updated;
            if (heapSize > 0) {
                for (int i = 0; i < heapSize; i++) {
                    PendingTask task = heap[i];
                    task.cachedDistSq = computeDistSq(updated, task.dim, task.cx, task.cz);
                }
                if (heapSize > 1) {
                    heapifyLocked();
                }
            }
        } finally {
            queueLock.unlock();
        }
    }

    /** Returns the current monotonic generation stamp for {@code dim}. */
    public long currentDimensionGeneration(int dim) {
        queueLock.lock();
        try {
            return currentDimGenerationLocked(dim);
        } finally {
            queueLock.unlock();
        }
    }

    /** Returns the number of distinct in-flight (queued or currently executing) chunk tasks. */
    public int inFlightCount() {
        queueLock.lock();
        try {
            return inFlightCount;
        } finally {
            queueLock.unlock();
        }
    }

    /** Returns the number of live native zlib contexts held by this pool's worker threads. */
    public int activeNativeCodecHandles() {
        return activeNativeHandles.get();
    }

    /** Returns the number of live native zlib contexts across all threads and pools. */
    public static int totalActiveNativeCodecHandles() {
        return TOTAL_ACTIVE_NATIVE_HANDLES.get();
    }

    /**
     * Submits a chunk load task at {@link #PRIORITY_NORMAL}.
     *
     * <p>Duplicate requests for an already in-flight {@code (dim, cx, cz)} coalesce onto the
     * existing {@link CompletableFuture}.
     */
    public CompletableFuture<byte[]> submit(int dim, int cx, int cz, Callable<byte[]> loader) {
        return submit(dim, cx, cz, PRIORITY_NORMAL, loader);
    }

    /**
     * Submits a prioritized chunk load task.
     *
     * <p>Lower {@code priorityTier} values run first. Repeated calls for the same in-flight
     * {@code (dim, cx, cz)} coalesce onto the same {@link CompletableFuture}; if the existing
     * task is still queued and the new call carries a lower {@code priorityTier}, its priority
     * is escalated immediately. If the pool is already shut down, returns a future completed
     * exceptionally with {@link RejectedExecutionException} without incrementing {@code submitted}.
     */
    public CompletableFuture<byte[]> submit(
        int dim,
        int cx,
        int cz,
        int priorityTier,
        Callable<byte[]> loader
    ) {
        return submitInternal(dim, cx, cz, priorityTier, OP_RAW, CODEC_NONE, CAP_UNBOUNDED, loader);
    }

    private CompletableFuture<byte[]> submitInternal(
        int dim,
        int cx,
        int cz,
        int priorityTier,
        int opKind,
        int codecType,
        int maxOutputBytes,
        Callable<byte[]> loader
    ) {
        Objects.requireNonNull(loader, "loader");
        long packed = packChunkKey(dim, cx, cz);
        Long boxedKey = Long.valueOf(packed);

        queueLock.lock();
        try {
            if (shutdown) {
                return failedFuture(new RejectedExecutionException("VesselChunkIoPool is shut down"));
            }
            PendingTask existing = findInFlightLocked(
                boxedKey, dim, cx, cz, opKind, codecType, maxOutputBytes
            );
            if (existing != null && !existing.future.isCancelled()) {
                submittedCount++;
                coalescedCount++;
                if (existing.state == STATE_QUEUED && priorityTier < existing.priorityTier) {
                    existing.priorityTier = priorityTier;
                    siftUpLocked(existing.heapIndex);
                }
                return existing.future;
            }
            if (existing != null && existing.future.isCancelled()) {
                if (existing.state == STATE_QUEUED) {
                    removeFromHeapLocked(existing);
                } else if (existing.state == STATE_RUNNING) {
                    runningTasks.remove(existing);
                }
                if (existing.state == STATE_QUEUED || existing.state == STATE_RUNNING) {
                    removeFromInFlightLocked(existing);
                    existing.state = STATE_CANCELLED;
                    cancelledCount++;
                }
            }

            long dimGen = currentDimGenerationLocked(dim);
            long seq = nextSeq++;
            long distSq = computeDistSq(focus, dim, cx, cz);
            PendingTask task = new PendingTask(
                dim, cx, cz, opKind, codecType, maxOutputBytes,
                packed, priorityTier, distSq, dimGen, seq, loader
            );
            insertInFlightLocked(boxedKey, task);
            pushHeapLocked(task);
            submittedCount++;
            notEmpty.signal();
            return task.future;
        } finally {
            queueLock.unlock();
        }
    }

    /**
     * Submits a chunk load task that reads raw bytes and decompresses them on the worker thread
     * using its reusable thread-local codec and the default 4 MiB output cap.
     *
     * <p>Records the raw compressed length in {@code bytesRead} and the decompressed length in
     * {@code bytesDecompressed}. If {@code rawLoader} returns {@code null}, returns {@code null}.
     */
    public CompletableFuture<byte[]> submitReadAndDecompress(
        int dim,
        int cx,
        int cz,
        int priorityTier,
        final Compression compression,
        final Callable<byte[]> rawLoader
    ) {
        return submitReadAndDecompress(dim, cx, cz, priorityTier, compression, DEFAULT_MAX_OUTPUT_BYTES, rawLoader);
    }

    /**
     * Submits a chunk load task that reads raw bytes and decompresses them on the worker thread
     * with an explicit {@code maxOutputBytes} cap.
     *
     * <p>Coalescing keys include the operation kind, compression codec, and {@code maxOutputBytes}
     * so callers with stricter caps or different codecs never collide with or bypass caps via
     * another in-flight request for the same coordinates.
     */
    public CompletableFuture<byte[]> submitReadAndDecompress(
        int dim,
        int cx,
        int cz,
        int priorityTier,
        final Compression compression,
        final int maxOutputBytes,
        final Callable<byte[]> rawLoader
    ) {
        Objects.requireNonNull(compression, "compression");
        Objects.requireNonNull(rawLoader, "rawLoader");
        if (maxOutputBytes < 0) {
            throw new IllegalArgumentException("maxOutputBytes must be >= 0, got " + maxOutputBytes);
        }
        return submitInternal(
            dim,
            cx,
            cz,
            priorityTier,
            OP_DECOMPRESS,
            compression.ordinal(),
            maxOutputBytes,
            new Callable<byte[]>() {
                @Override
                public byte[] call() throws Exception {
                    byte[] raw = rawLoader.call();
                    if (raw == null) {
                        return null;
                    }
                    addBytesRead(raw.length);
                    if (compression == Compression.NONE) {
                        if (raw.length > maxOutputBytes) {
                            throw new DataFormatException(
                                "Uncompressed chunk exceeds maxOutputBytes (" + maxOutputBytes + ")");
                        }
                        return raw;
                    }
                    if (compression == Compression.GZIP) {
                        return decompressChunkGzip(raw, 0, raw.length, maxOutputBytes);
                    }
                    return decompressChunkZlib(raw, 0, raw.length, maxOutputBytes);
                }
            }
        );
    }

    /**
     * Cancels queued tasks for {@code (dim, cx, cz)} if present.
     *
     * @return {@code true} if at least one queued task was cancelled, {@code false} if absent or
     *     already running
     */
    public boolean cancel(int dim, int cx, int cz) {
        Long boxedKey = Long.valueOf(packChunkKey(dim, cx, cz));
        CompletableFuture<byte[]> single = null;
        List<CompletableFuture<byte[]>> toCancel = null;
        queueLock.lock();
        try {
            PendingTask cursor = inFlight.get(boxedKey);
            while (cursor != null) {
                PendingTask next = cursor.collisionNext;
                if (cursor.matchesCoord(dim, cx, cz) && cursor.state == STATE_QUEUED) {
                    removeFromHeapLocked(cursor);
                    removeFromInFlightLocked(cursor);
                    cursor.state = STATE_CANCELLED;
                    cancelledCount++;
                    if (single == null && toCancel == null) {
                        single = cursor.future;
                    } else {
                        if (toCancel == null) {
                            toCancel = new ArrayList<CompletableFuture<byte[]>>();
                            toCancel.add(single);
                            single = null;
                        }
                        toCancel.add(cursor.future);
                    }
                }
                cursor = next;
            }
        } finally {
            queueLock.unlock();
        }
        if (single != null) {
            single.cancel(false);
            return true;
        }
        if (toCancel != null) {
            for (int i = 0; i < toCancel.size(); i++) {
                toCancel.get(i).cancel(false);
            }
            return true;
        }
        return false;
    }

    /**
     * Advances the generation stamp for {@code dim}, cancels all queued tasks for {@code dim},
     * and cancels or waits on in-flight tasks for {@code dim} so they cannot deliver cross-world
     * data after this call returns or block subsequent reloads of the same coordinates.
     *
     * @return number of queued and running tasks cancelled for {@code dim}
     */
    public int onWorldUnload(int dim) {
        List<CompletableFuture<byte[]>> toCancel = null;
        List<PendingTask> toSync = null;
        queueLock.lock();
        try {
            dimGenerations.put(Integer.valueOf(dim), Long.valueOf(currentDimGenerationLocked(dim) + 1L));
            int write = 0;
            for (int i = 0; i < heapSize; i++) {
                PendingTask task = heap[i];
                if (task.dim == dim) {
                    task.heapIndex = -1;
                    task.state = STATE_CANCELLED;
                    removeFromInFlightLocked(task);
                    cancelledCount++;
                    if (toCancel == null) {
                        toCancel = new ArrayList<CompletableFuture<byte[]>>();
                    }
                    toCancel.add(task.future);
                } else {
                    heap[write] = task;
                    task.heapIndex = write;
                    write++;
                }
            }
            if (write != heapSize) {
                Arrays.fill(heap, write, heapSize, null);
                heapSize = write;
                if (heapSize > 1) {
                    heapifyLocked();
                }
            }
            for (int i = runningTasks.size() - 1; i >= 0; i--) {
                PendingTask task = runningTasks.get(i);
                if (task.dim == dim) {
                    if (task.state == STATE_RUNNING) {
                        runningTasks.remove(i);
                        task.state = STATE_CANCELLED;
                        removeFromInFlightLocked(task);
                        cancelledCount++;
                        if (toCancel == null) {
                            toCancel = new ArrayList<CompletableFuture<byte[]>>();
                        }
                        toCancel.add(task.future);
                    } else if (task.state == STATE_PUBLISHING
                        || task.state == STATE_COMPLETED
                        || task.state == STATE_FAILED) {
                        removeFromInFlightLocked(task);
                        if (toSync == null) {
                            toSync = new ArrayList<PendingTask>();
                        }
                        toSync.add(task);
                    }
                }
            }
        } finally {
            queueLock.unlock();
        }
        int cancelledTotal = 0;
        if (toCancel != null) {
            for (int i = 0; i < toCancel.size(); i++) {
                toCancel.get(i).cancel(false);
            }
            cancelledTotal += toCancel.size();
        }
        if (toSync != null) {
            for (int i = 0; i < toSync.size(); i++) {
                PendingTask task = toSync.get(i);
                boolean cancelledHere = false;
                synchronized (task.publishLock) {
                    queueLock.lock();
                    try {
                        if (task.state == STATE_PUBLISHING) {
                            runningTasks.remove(task);
                            task.state = STATE_CANCELLED;
                            cancelledCount++;
                            cancelledHere = true;
                        }
                    } finally {
                        queueLock.unlock();
                    }
                    if (cancelledHere) {
                        task.future.cancel(false);
                    }
                }
                if (cancelledHere) {
                    cancelledTotal++;
                }
            }
        }
        return cancelledTotal;
    }

    /**
     * Atomically cancels queued tasks in {@code dim} whose squared chunk distance from the
     * current focus chunk exceeds {@code maxRadiusSq}.
     *
     * @return number of queued tasks cancelled
     */
    public int cancelFarChunks(int dim, int maxRadiusSq) {
        return cancelFarChunks(dim, (long) maxRadiusSq);
    }

    /**
     * Atomically cancels queued tasks in {@code dim} whose squared chunk distance from the
     * current focus chunk exceeds {@code maxRadiusSq}.
     *
     * @return number of queued tasks cancelled
     */
    public int cancelFarChunks(int dim, long maxRadiusSq) {
        FocusChunk snapshot = focus;
        return cancelFarChunks(dim, snapshot.cx, snapshot.cz, maxRadiusSq);
    }

    /**
     * Atomically cancels queued tasks in {@code dim} whose squared chunk distance from
     * {@code (centerCx, centerCz)} exceeds {@code maxRadiusSq}.
     *
     * @return number of queued tasks cancelled
     */
    public int cancelFarChunks(int dim, int centerCx, int centerCz, long maxRadiusSq) {
        if (maxRadiusSq < 0L) {
            throw new IllegalArgumentException("maxRadiusSq must be >= 0, got " + maxRadiusSq);
        }
        List<CompletableFuture<byte[]>> toCancel = null;
        queueLock.lock();
        try {
            int write = 0;
            for (int i = 0; i < heapSize; i++) {
                PendingTask task = heap[i];
                if (task.dim == dim && saturatedDistSq(task.cx, task.cz, centerCx, centerCz) > maxRadiusSq) {
                    task.heapIndex = -1;
                    task.state = STATE_CANCELLED;
                    removeFromInFlightLocked(task);
                    cancelledCount++;
                    if (toCancel == null) {
                        toCancel = new ArrayList<CompletableFuture<byte[]>>();
                    }
                    toCancel.add(task.future);
                } else {
                    heap[write] = task;
                    task.heapIndex = write;
                    write++;
                }
            }
            if (write != heapSize) {
                Arrays.fill(heap, write, heapSize, null);
                heapSize = write;
                if (heapSize > 1) {
                    heapifyLocked();
                }
            }
        } finally {
            queueLock.unlock();
        }
        if (toCancel == null) {
            return 0;
        }
        for (int i = 0; i < toCancel.size(); i++) {
            toCancel.get(i).cancel(false);
        }
        return toCancel.size();
    }

    /** Returns an atomic, consistent snapshot of all pool counters and queue depth. */
    public IoStats stats() {
        queueLock.lock();
        try {
            return new IoStats(
                submittedCount,
                coalescedCount,
                completedCount,
                cancelledCount,
                failedCount,
                bytesReadCount,
                bytesDecompressedCount,
                heapSize
            );
        } finally {
            queueLock.unlock();
        }
    }

    /**
     * Shuts down the pool idempotently, cancels all queued tasks, waits up to {@code timeoutMs}
     * for active workers to exit (releasing their thread-local zlib contexts), and interrupts
     * any worker still running if the timeout expires.
     *
     * @param timeoutMs maximum time to wait in milliseconds ({@code >= 0})
     * @return {@code true} if every worker thread has terminated before returning
     */
    public boolean shutdown(long timeoutMs) {
        if (timeoutMs < 0L) {
            throw new IllegalArgumentException("timeoutMs must be >= 0, got " + timeoutMs);
        }
        List<CompletableFuture<byte[]>> toCancel = null;
        queueLock.lock();
        try {
            shutdown = true;
            if (heapSize > 0) {
                toCancel = new ArrayList<CompletableFuture<byte[]>>(heapSize);
                for (int i = 0; i < heapSize; i++) {
                    PendingTask task = heap[i];
                    task.heapIndex = -1;
                    task.state = STATE_CANCELLED;
                    removeFromInFlightLocked(task);
                    cancelledCount++;
                    toCancel.add(task.future);
                }
                Arrays.fill(heap, 0, heapSize, null);
                heapSize = 0;
            }
            notEmpty.signalAll();
        } finally {
            queueLock.unlock();
        }

        if (toCancel != null) {
            for (int i = 0; i < toCancel.size(); i++) {
                toCancel.get(i).cancel(false);
            }
        }

        long clampedMs = Math.min(timeoutMs, MAX_TIMEOUT_MS);
        long deadlineNs = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(clampedMs);
        boolean interrupted = false;
        Thread current = Thread.currentThread();

        for (int i = 0; i < workers.length; i++) {
            WorkerThread worker = workers[i];
            if (worker == null || worker == current || !worker.isAlive()) {
                continue;
            }
            long remainingNs = deadlineNs - System.nanoTime();
            if (remainingNs <= 0L) {
                break;
            }
            try {
                worker.join(remainingNs / 1_000_000L, (int) (remainingNs % 1_000_000L));
            } catch (InterruptedException ex) {
                interrupted = true;
                break;
            }
        }

        boolean allStopped = true;
        for (int i = 0; i < workers.length; i++) {
            WorkerThread worker = workers[i];
            if (worker != null && worker.isAlive()) {
                allStopped = false;
                if (worker != current) {
                    worker.interrupt();
                }
            }
        }
        if (interrupted) {
            current.interrupt();
        }
        return allStopped;
    }

    /** Calls {@link #shutdown(long)} with {@link #DEFAULT_SHUTDOWN_TIMEOUT_MS}. */
    @Override
    public void close() {
        shutdown(DEFAULT_SHUTDOWN_TIMEOUT_MS);
    }

    /**
     * Releases and closes any reusable thread-local {@link Inflater} and {@link Deflater}
     * handles bound to the calling thread.
     *
     * <p>Pool worker threads invoke this automatically on exit; external threads that call the
     * static codec helpers directly may call this before terminating to avoid retaining native
     * zlib contexts.
     */
    public static void releaseCurrentThreadCodec() {
        CodecState state = CODEC_LOCAL.get();
        if (state != null) {
            CODEC_LOCAL.remove();
            state.close();
        }
    }

    /**
     * Decompresses an RFC 1950 zlib-compressed chunk payload using the calling thread's reusable
     * {@link Inflater} and 16 KiB scratch buffer, enforcing {@link #DEFAULT_MAX_OUTPUT_BYTES}.
     */
    public static byte[] decompressChunkZlib(byte[] input) throws DataFormatException {
        Objects.requireNonNull(input, "input");
        return decompressChunkZlib(input, 0, input.length, DEFAULT_MAX_OUTPUT_BYTES);
    }

    /**
     * Decompresses an RFC 1950 zlib-compressed slice with an explicit {@code maxOutputBytes} cap.
     */
    public static byte[] decompressChunkZlib(
        byte[] input,
        int offset,
        int length,
        int maxOutputBytes
    ) throws DataFormatException {
        validateSlice(input, offset, length);
        if (maxOutputBytes < 0) {
            throw new IllegalArgumentException("maxOutputBytes must be >= 0, got " + maxOutputBytes);
        }
        if (length == 0) {
            throw new DataFormatException("Empty zlib stream");
        }
        CodecState state = acquireCodecState();
        Inflater inf = state.zlibInflater();
        byte[] scratch = state.scratch;
        inf.reset();
        try {
            inf.setInput(input, offset, length);
            int first = inflateStepChecked(inf, scratch, 0, maxOutputBytes, "zlib");
            byte[] result;
            if (inf.finished()) {
                result = first == 0 ? EMPTY_BYTES : Arrays.copyOf(scratch, first);
            } else {
                int initialCap = Math.min(Math.max(Math.max(first * 2, length * 2), 256), Math.min(Math.max(maxOutputBytes, 1), 65_536));
                ByteArrayOutputStream out = new ByteArrayOutputStream(initialCap);
                if (first > 0) {
                    out.write(scratch, 0, first);
                }
                int total = first;
                while (!inf.finished()) {
                    int n = inflateStepChecked(inf, scratch, total, maxOutputBytes, "zlib");
                    if (n > 0) {
                        out.write(scratch, 0, n);
                        total += n;
                    }
                }
                result = total == 0 ? EMPTY_BYTES : out.toByteArray();
            }
            if (state.owner != null && result.length > 0) {
                state.owner.addBytesDecompressed(result.length);
            }
            return result;
        } finally {
            inf.reset();
        }
    }

    /**
     * Decompresses an RFC 1952 gzip-compressed chunk payload (including optional headers and
     * concatenated members) using the calling thread's reusable raw {@link Inflater},
     * {@link CRC32}, and 16 KiB scratch buffer, enforcing {@link #DEFAULT_MAX_OUTPUT_BYTES}.
     */
    public static byte[] decompressChunkGzip(byte[] input) throws DataFormatException {
        Objects.requireNonNull(input, "input");
        return decompressChunkGzip(input, 0, input.length, DEFAULT_MAX_OUTPUT_BYTES);
    }

    /**
     * Decompresses an RFC 1952 gzip-compressed slice with an explicit {@code maxOutputBytes} cap.
     */
    public static byte[] decompressChunkGzip(
        byte[] input,
        int offset,
        int length,
        int maxOutputBytes
    ) throws DataFormatException {
        validateSlice(input, offset, length);
        if (maxOutputBytes < 0) {
            throw new IllegalArgumentException("maxOutputBytes must be >= 0, got " + maxOutputBytes);
        }
        if (length == 0) {
            throw new DataFormatException("Empty gzip stream");
        }
        CodecState state = acquireCodecState();
        Inflater inf = state.rawInflater();
        CRC32 crc = state.crc32();
        byte[] scratch = state.scratch;
        int pos = offset;
        int end = offset + length;
        ByteArrayOutputStream out = null;
        byte[] singleChunk = null;
        int singleLen = 0;
        int total = 0;

        try {
            while (pos < end) {
                int headerStart = pos;
                if (end - pos < 10) {
                    throw new DataFormatException("Truncated gzip header");
                }
                if ((input[pos] & 0xFF) != GZIP_MAGIC_0 || (input[pos + 1] & 0xFF) != GZIP_MAGIC_1) {
                    throw new DataFormatException("Invalid gzip magic");
                }
                if ((input[pos + 2] & 0xFF) != GZIP_METHOD_DEFLATE) {
                    throw new DataFormatException("Unsupported gzip compression method");
                }
                int flags = input[pos + 3] & 0xFF;
                if ((flags & GZIP_FLAG_RESERVED_MASK) != 0) {
                    throw new DataFormatException("Unsupported gzip header flags");
                }
                pos += 10;

                if ((flags & GZIP_FLAG_FEXTRA) != 0) {
                    if (end - pos < 2) {
                        throw new DataFormatException("Truncated gzip extra field length");
                    }
                    int xlen = readU16Le(input, pos);
                    pos += 2;
                    if (end - pos < xlen) {
                        throw new DataFormatException("Truncated gzip extra field");
                    }
                    pos += xlen;
                }
                if ((flags & GZIP_FLAG_FNAME) != 0) {
                    pos = skipNullTerminated(input, pos, end, "Truncated gzip filename");
                }
                if ((flags & GZIP_FLAG_FCOMMENT) != 0) {
                    pos = skipNullTerminated(input, pos, end, "Truncated gzip comment");
                }
                if ((flags & GZIP_FLAG_FHCRC) != 0) {
                    if (end - pos < 2) {
                        throw new DataFormatException("Truncated gzip header CRC16");
                    }
                    crc.reset();
                    crc.update(input, headerStart, pos - headerStart);
                    int expectedHcrc = ((int) crc.getValue()) & 0xFFFF;
                    int actualHcrc = readU16Le(input, pos);
                    if (expectedHcrc != actualHcrc) {
                        throw new DataFormatException("Corrupt gzip header CRC16");
                    }
                    pos += 2;
                }

                crc.reset();
                long memberBytes = 0L;
                inf.reset();
                inf.setInput(input, pos, end - pos);
                while (!inf.finished()) {
                    int n = inflateStepChecked(inf, scratch, total, maxOutputBytes, "gzip");
                    if (n > 0) {
                        crc.update(scratch, 0, n);
                        memberBytes += n;
                        if (out == null && singleChunk == null && total == 0) {
                            if (inf.finished() && (end - inf.getRemaining() + 8) == end) {
                                singleChunk = Arrays.copyOf(scratch, n);
                                singleLen = n;
                            } else {
                                int initialCap = Math.min(Math.max(n * 2, length * 2), Math.min(Math.max(maxOutputBytes, 1), 65_536));
                                out = new ByteArrayOutputStream(Math.max(initialCap, n));
                                out.write(scratch, 0, n);
                            }
                        } else {
                            if (out == null) {
                                out = new ByteArrayOutputStream(Math.max(total + n, 256));
                                if (singleChunk != null) {
                                    out.write(singleChunk, 0, singleLen);
                                    singleChunk = null;
                                    singleLen = 0;
                                }
                            }
                            out.write(scratch, 0, n);
                        }
                        total += n;
                    }
                }

                pos = end - inf.getRemaining();
                if (end - pos < 8) {
                    throw new DataFormatException("Truncated gzip trailer");
                }
                int expectedCrc = readI32Le(input, pos);
                int expectedSize = readI32Le(input, pos + 4);
                if (expectedCrc != (int) crc.getValue()) {
                    throw new DataFormatException("Corrupt gzip CRC32");
                }
                if (expectedSize != (int) (memberBytes & 0xFFFFFFFFL)) {
                    throw new DataFormatException("Corrupt gzip ISIZE");
                }
                pos += 8;
            }

            byte[] result;
            if (total == 0) {
                result = EMPTY_BYTES;
            } else if (singleChunk != null) {
                result = singleChunk;
            } else {
                result = out.toByteArray();
            }
            if (state.owner != null && result.length > 0) {
                state.owner.addBytesDecompressed(result.length);
            }
            return result;
        } finally {
            inf.reset();
        }
    }

    /**
     * Compresses a chunk payload into RFC 1950 zlib format using the calling thread's reusable
     * {@link Deflater} at {@link Deflater#DEFAULT_COMPRESSION}.
     */
    public static byte[] compressChunkZlib(byte[] input) {
        Objects.requireNonNull(input, "input");
        return compressChunkZlib(input, 0, input.length, Deflater.DEFAULT_COMPRESSION);
    }

    /**
     * Compresses a slice into RFC 1950 zlib format with an explicit compression {@code level}.
     */
    public static byte[] compressChunkZlib(byte[] input, int offset, int length, int level) {
        validateSlice(input, offset, length);
        if (level != Deflater.DEFAULT_COMPRESSION
            && (level < Deflater.NO_COMPRESSION || level > Deflater.BEST_COMPRESSION)) {
            throw new IllegalArgumentException("Invalid zlib compression level: " + level);
        }
        CodecState state = acquireCodecState();
        Deflater def = state.zlibDeflater(level);
        byte[] scratch = state.scratch;
        try {
            def.setInput(input, offset, length);
            def.finish();
            int first = def.deflate(scratch);
            if (def.finished()) {
                return first == 0 ? EMPTY_BYTES : Arrays.copyOf(scratch, first);
            }
            ByteArrayOutputStream out = new ByteArrayOutputStream(Math.max(first * 2, Math.min(length, 65_536)));
            if (first > 0) {
                out.write(scratch, 0, first);
            }
            while (!def.finished()) {
                int n = def.deflate(scratch);
                if (n > 0) {
                    out.write(scratch, 0, n);
                }
            }
            return out.toByteArray();
        } finally {
            def.reset();
        }
    }

    private void workerLoop() {
        while (true) {
            PendingTask task = pollNextTask();
            if (task == null) {
                return;
            }
            boolean preAccounted = task.opKind == OP_DECOMPRESS;
            byte[] result = null;
            Throwable failure = null;
            Error fatalError = null;
            try {
                result = task.loader.call();
            } catch (Exception ex) {
                failure = ex;
            } catch (Error err) {
                failure = err;
                fatalError = err;
            }

            boolean shouldPublish = false;
            boolean cancelNow = false;
            queueLock.lock();
            try {
                if (task.state == STATE_RUNNING) {
                    removeFromInFlightLocked(task);
                    if (task.dimGeneration != currentDimGenerationLocked(task.dim) || task.future.isCancelled()) {
                        runningTasks.remove(task);
                        task.state = STATE_CANCELLED;
                        cancelledCount++;
                        cancelNow = true;
                    } else {
                        // Keep task in runningTasks until publication finishes so onWorldUnload stays synchronized.
                        task.state = STATE_PUBLISHING;
                        shouldPublish = true;
                    }
                }
            } finally {
                queueLock.unlock();
            }

            if (cancelNow) {
                task.future.cancel(false);
            } else if (shouldPublish) {
                Runnable hook = beforePublishHookForTest;
                if (hook != null) {
                    hook.run();
                }
                publishTaskResult(task, preAccounted, result, failure);
            }
            if (fatalError != null) {
                throw fatalError;
            }
        }
    }

    private void publishTaskResult(
        PendingTask task,
        boolean preAccounted,
        byte[] result,
        Throwable failure
    ) {
        synchronized (task.publishLock) {
            boolean deliverSuccess = false;
            boolean deliverFailure = false;
            boolean cancelHere = false;
            long countedBytes = 0L;
            queueLock.lock();
            try {
                if (task.state != STATE_PUBLISHING) {
                    return;
                }
                if (task.dimGeneration != currentDimGenerationLocked(task.dim) || task.future.isCancelled()) {
                    runningTasks.remove(task);
                    task.state = STATE_CANCELLED;
                    cancelledCount++;
                    cancelHere = true;
                } else if (failure != null) {
                    task.state = STATE_FAILED;
                    failedCount++;
                    deliverFailure = true;
                } else {
                    task.state = STATE_COMPLETED;
                    completedCount++;
                    if (!preAccounted && result != null) {
                        countedBytes = result.length;
                        bytesReadCount += countedBytes;
                    }
                    deliverSuccess = true;
                }
            } finally {
                queueLock.unlock();
            }

            if (cancelHere) {
                task.future.cancel(false);
                return;
            }
            boolean won = false;
            try {
                if (deliverSuccess) {
                    won = task.future.complete(result);
                } else if (deliverFailure) {
                    won = task.future.completeExceptionally(failure);
                } else {
                    won = true;
                }
            } finally {
                queueLock.lock();
                try {
                    runningTasks.remove(task);
                    if (!won && (deliverSuccess || deliverFailure)) {
                        if (deliverSuccess) {
                            completedCount--;
                            bytesReadCount -= countedBytes;
                        } else {
                            failedCount--;
                        }
                        task.state = STATE_CANCELLED;
                        cancelledCount++;
                    }
                } finally {
                    queueLock.unlock();
                }
            }
        }
    }

    void setBeforePublishHookForTest(Runnable hook) {
        this.beforePublishHookForTest = hook;
    }

    private PendingTask pollNextTask() {
        queueLock.lock();
        try {
            while (true) {
                while (heapSize == 0) {
                    if (shutdown) {
                        return null;
                    }
                    try {
                        notEmpty.await();
                    } catch (InterruptedException ex) {
                        if (shutdown) {
                            return null;
                        }
                    }
                }
                PendingTask task = popHeapLocked();
                if (task.future.isCancelled() || task.dimGeneration != currentDimGenerationLocked(task.dim)) {
                    removeFromInFlightLocked(task);
                    task.state = STATE_CANCELLED;
                    cancelledCount++;
                    continue;
                }
                task.state = STATE_RUNNING;
                runningTasks.add(task);
                return task;
            }
        } finally {
            queueLock.unlock();
        }
    }

    private void addBytesRead(long delta) {
        if (delta <= 0L) {
            return;
        }
        queueLock.lock();
        try {
            bytesReadCount += delta;
        } finally {
            queueLock.unlock();
        }
    }

    private void addBytesDecompressed(long delta) {
        if (delta <= 0L) {
            return;
        }
        queueLock.lock();
        try {
            bytesDecompressedCount += delta;
        } finally {
            queueLock.unlock();
        }
    }

    private long currentDimGenerationLocked(int dim) {
        Long value = dimGenerations.get(Integer.valueOf(dim));
        return value == null ? 0L : value.longValue();
    }

    private static long computeDistSq(FocusChunk snapshot, int dim, int cx, int cz) {
        return dim == snapshot.dim ? saturatedDistSq(cx, cz, snapshot.cx, snapshot.cz) : Long.MAX_VALUE;
    }

    private PendingTask findInFlightLocked(
        Long boxedKey,
        int dim,
        int cx,
        int cz,
        int opKind,
        int codecType,
        int maxOutputBytes
    ) {
        PendingTask cursor = inFlight.get(boxedKey);
        while (cursor != null) {
            if (cursor.matches(dim, cx, cz, opKind, codecType, maxOutputBytes)) {
                return cursor;
            }
            cursor = cursor.collisionNext;
        }
        return null;
    }

    private void insertInFlightLocked(Long boxedKey, PendingTask task) {
        PendingTask head = inFlight.get(boxedKey);
        task.collisionNext = head;
        inFlight.put(boxedKey, task);
        inFlightCount++;
    }

    private void removeFromInFlightLocked(PendingTask target) {
        Long boxedKey = Long.valueOf(target.packedKey);
        PendingTask head = inFlight.get(boxedKey);
        if (head == null) {
            return;
        }
        if (head == target) {
            PendingTask next = head.collisionNext;
            head.collisionNext = null;
            if (next == null) {
                inFlight.remove(boxedKey);
            } else {
                inFlight.put(boxedKey, next);
            }
            inFlightCount--;
            return;
        }
        PendingTask prev = head;
        PendingTask cursor = head.collisionNext;
        while (cursor != null) {
            if (cursor == target) {
                prev.collisionNext = cursor.collisionNext;
                cursor.collisionNext = null;
                inFlightCount--;
                return;
            }
            prev = cursor;
            cursor = cursor.collisionNext;
        }
    }

    // Indexed binary min-heap helpers (all called under queueLock).

    private static boolean comesBefore(PendingTask a, PendingTask b) {
        if (a.priorityTier != b.priorityTier) {
            return a.priorityTier < b.priorityTier;
        }
        if (a.cachedDistSq != b.cachedDistSq) {
            return a.cachedDistSq < b.cachedDistSq;
        }
        return a.generationSeq < b.generationSeq;
    }

    private void pushHeapLocked(PendingTask task) {
        if (heapSize == heap.length) {
            heap = Arrays.copyOf(heap, heap.length * 2);
        }
        int idx = heapSize++;
        heap[idx] = task;
        task.heapIndex = idx;
        siftUpLocked(idx);
    }

    private PendingTask popHeapLocked() {
        PendingTask root = heap[0];
        root.heapIndex = -1;
        int last = --heapSize;
        PendingTask tail = heap[last];
        heap[last] = null;
        if (last > 0) {
            heap[0] = tail;
            tail.heapIndex = 0;
            siftDownLocked(0);
        }
        return root;
    }

    private void removeFromHeapLocked(PendingTask task) {
        int idx = task.heapIndex;
        if (idx < 0 || idx >= heapSize || heap[idx] != task) {
            return;
        }
        task.heapIndex = -1;
        int last = --heapSize;
        PendingTask tail = heap[last];
        heap[last] = null;
        if (idx < last) {
            heap[idx] = tail;
            tail.heapIndex = idx;
            siftDownLocked(idx);
            if (heap[idx] == tail) {
                siftUpLocked(idx);
            }
        }
    }

    private void heapifyLocked() {
        for (int i = (heapSize >>> 1) - 1; i >= 0; i--) {
            siftDownLocked(i);
        }
    }

    private void siftUpLocked(int idx) {
        PendingTask target = heap[idx];
        while (idx > 0) {
            int parentIdx = (idx - 1) >>> 1;
            PendingTask parent = heap[parentIdx];
            if (!comesBefore(target, parent)) {
                break;
            }
            heap[idx] = parent;
            parent.heapIndex = idx;
            idx = parentIdx;
        }
        heap[idx] = target;
        target.heapIndex = idx;
    }

    private void siftDownLocked(int idx) {
        PendingTask target = heap[idx];
        int half = heapSize >>> 1;
        while (idx < half) {
            int childIdx = (idx << 1) + 1;
            PendingTask child = heap[childIdx];
            int rightIdx = childIdx + 1;
            if (rightIdx < heapSize && comesBefore(heap[rightIdx], child)) {
                childIdx = rightIdx;
                child = heap[rightIdx];
            }
            if (!comesBefore(child, target)) {
                break;
            }
            heap[idx] = child;
            child.heapIndex = idx;
            idx = childIdx;
        }
        heap[idx] = target;
        target.heapIndex = idx;
    }

    private static long saturatedDistSq(int cx, int cz, int fx, int fz) {
        long dx = Math.abs((long) cx - (long) fx);
        long dz = Math.abs((long) cz - (long) fz);
        if (dx > MAX_SAFE_COORD_DELTA || dz > MAX_SAFE_COORD_DELTA) {
            return Long.MAX_VALUE - 1L;
        }
        long sum = dx * dx + dz * dz;
        return (sum < 0L || sum == Long.MAX_VALUE) ? (Long.MAX_VALUE - 1L) : sum;
    }

    private static CodecState acquireCodecState() {
        CodecState state = CODEC_LOCAL.get();
        if (state == null || state.closed) {
            Thread current = Thread.currentThread();
            VesselChunkIoPool owner = (current instanceof WorkerThread) ? ((WorkerThread) current).owner : null;
            state = new CodecState(owner);
            CODEC_LOCAL.set(state);
        }
        return state;
    }

    private static int inflateStepChecked(
        Inflater inf,
        byte[] scratch,
        int currentTotal,
        int maxOutputBytes,
        String formatName
    ) throws DataFormatException {
        int n = inf.inflate(scratch);
        if (n > 0) {
            if (n > maxOutputBytes - currentTotal) {
                throw new DataFormatException(
                    "Decompressed " + formatName + " chunk exceeds maxOutputBytes (" + maxOutputBytes + ")");
            }
            return n;
        }
        if (inf.needsDictionary()) {
            throw new DataFormatException("Chunk " + formatName + " stream requires preset dictionary");
        }
        if (inf.needsInput() && !inf.finished()) {
            throw new DataFormatException("Truncated " + formatName + " stream");
        }
        return 0;
    }

    private static int skipNullTerminated(byte[] input, int pos, int end, String errorMessage)
        throws DataFormatException {
        while (pos < end) {
            if (input[pos] == 0) {
                return pos + 1;
            }
            pos++;
        }
        throw new DataFormatException(errorMessage);
    }

    private static int readU16Le(byte[] input, int pos) {
        return (input[pos] & 0xFF) | ((input[pos + 1] & 0xFF) << 8);
    }

    private static int readI32Le(byte[] input, int pos) {
        return (input[pos] & 0xFF)
            | ((input[pos + 1] & 0xFF) << 8)
            | ((input[pos + 2] & 0xFF) << 16)
            | ((input[pos + 3] & 0xFF) << 24);
    }

    private static void validateSlice(byte[] input, int offset, int length) {
        Objects.requireNonNull(input, "input");
        if (offset < 0 || length < 0 || length > input.length - offset) {
            throw new IndexOutOfBoundsException(
                "Invalid slice: offset=" + offset + ", length=" + length + ", arrayLength=" + input.length);
        }
    }

    private static CompletableFuture<byte[]> failedFuture(Throwable error) {
        CompletableFuture<byte[]> future = new CompletableFuture<byte[]>();
        future.completeExceptionally(error);
        return future;
    }
}
