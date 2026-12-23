package com.marrow.hostcore;

import java.util.Arrays;
import java.util.NoSuchElementException;
import java.util.Objects;
import java.util.concurrent.atomic.AtomicReferenceArray;
import java.util.concurrent.locks.ReentrantReadWriteLock;
import java.util.function.Consumer;
import java.util.function.IntConsumer;
import java.util.function.LongFunction;
import java.util.function.Supplier;

/**
 * Standalone, pure Java 8 tick, math, collision, and spatial-lookup accelerator for Vessel.
 *
 * <p>Provides five zero-external-dependency, allocation-conscious primitives ready to wire into
 * Minecraft 1.7.10, 1.21.1, and 26.1.2 without Mixin or ASM:
 * <ul>
 *   <li>Flat primitive {@code double[]} AABB broadphase and single-cube swept collision
 *       ({@link #collideAxisCube}, {@link #collideAxisUnitCube}, {@link #collectIntersectingBoxes})
 *       matching vanilla {@code Shapes.collide} IEEE-754 {@code 1.0E-7} tie-breaking.</li>
 *   <li>{@link FastTickQueue}: primitive binary min-heap ordered by
 *       {@code (triggerTick, priority, subTickOrder)} with an O(1) open-addressed deduplication
 *       set keyed by {@code (packedBlockPos, payloadId, triggerTick)} using backward-shift
 *       deletion (zero tombstones).</li>
 *   <li>{@link CompactSineLUT}: 16,385-entry quarter-wave {@code int[]} sine table (4x smaller
 *       than vanilla's 65,536-entry {@code float[]} table) using branchless IEEE-754 sign-bit XOR
 *       and quadrant mirroring.</li>
 *   <li>{@link SectionTickFilter}: O(1) random-tick empty-section skipper tracking per-section
 *       {@code nonEmptyTickableCount} and dense packed {@code u16} active section indices.</li>
 *   <li>{@link PropertyPairCache} (lock-free-read, thread-safe flat identity cache for
 *       {@code BlockState} / {@code Fluid} property pairs) and {@link EntitySectionMap}
 *       (thread-safe, {@code long}-keyed primitive spatial lookup helper for entity sections).</li>
 * </ul>
 */
public final class VesselSimAccel {
    /** Axis constant for X ({@code Direction.Axis.X.ordinal()}). */
    public static final int AXIS_X = 0;
    /** Axis constant for Y ({@code Direction.Axis.Y.ordinal()}). */
    public static final int AXIS_Y = 1;
    /** Axis constant for Z ({@code Direction.Axis.Z.ordinal()}). */
    public static final int AXIS_Z = 2;

    /** Vanilla {@code Shapes.EPSILON} tolerance ({@code 1.0E-7}) for axis-aligned collisions. */
    public static final double COLLISION_EPSILON = 1.0E-7d;
    /** Number of {@code double} elements per flat AABB ({@code [minX,minY,minZ,maxX,maxY,maxZ]}). */
    public static final int BOX_STRIDE = 6;

    /** Default Minecraft entity broadphase expansion radius in blocks ({@code 2.0}). */
    public static final double DEFAULT_MAX_ENTITY_RADIUS = 2.0d;

    /** Packed Minecraft version code for 1.7.10. */
    public static final int MC_1_7_10 = SymbolTable.MC_1_7_10;
    /** Packed Minecraft version code for 1.21.1. */
    public static final int MC_1_21_1 = SymbolTable.MC_1_21_1;
    /** Packed Minecraft version code for 26.1.2. */
    public static final int MC_26_1_2 = SymbolTable.MC_26_1_2;

    private static final int MC_1_18_WORLD_HEIGHT = 11800;

    private VesselSimAccel() {}

    // -------------------------------------------------------------------------
    // Coordinate packing helpers (matching vanilla BlockPos & SectionPos layouts)
    // -------------------------------------------------------------------------

    /** Packs block coordinates {@code (x, y, z)} using Minecraft's 26-26-12 {@code BlockPos} layout. */
    public static long packBlockPos(int x, int y, int z) {
        return (((long) x & 0x3FFFFFFL) << 38)
            | (((long) z & 0x3FFFFFFL) << 12)
            | ((long) y & 0xFFFL);
    }

    /** Unpacks signed block X from a 26-26-12 packed {@code BlockPos} long. */
    public static int unpackBlockX(long packed) {
        return (int) (packed >> 38);
    }

    /** Unpacks signed block Y from a 26-26-12 packed {@code BlockPos} long. */
    public static int unpackBlockY(long packed) {
        return (int) ((packed << 52) >> 52);
    }

    /** Unpacks signed block Z from a 26-26-12 packed {@code BlockPos} long. */
    public static int unpackBlockZ(long packed) {
        return (int) ((packed << 26) >> 38);
    }

    /** Packs section coordinates {@code (sx, sy, sz)} using Minecraft's 22-22-20 {@code SectionPos} layout. */
    public static long packSectionKey(int sx, int sy, int sz) {
        return (((long) sx & 0x3FFFFFL) << 42)
            | (((long) sz & 0x3FFFFFL) << 20)
            | ((long) sy & 0xFFFFFL);
    }

    /** Unpacks signed section X from a 22-22-20 packed {@code SectionPos} long. */
    public static int unpackSectionX(long key) {
        return (int) (key >> 42);
    }

    /** Unpacks signed section Y from a 22-22-20 packed {@code SectionPos} long. */
    public static int unpackSectionY(long key) {
        return (int) ((key << 44) >> 44);
    }

    /** Unpacks signed section Z from a 22-22-20 packed {@code SectionPos} long. */
    public static int unpackSectionZ(long key) {
        return (int) ((key << 22) >> 42);
    }

    /** Converts a world block coordinate to its containing section coordinate ({@code floor(v) >> 4}). */
    public static int blockToSectionCoord(double worldCoord) {
        return floorInt(worldCoord) >> 4;
    }

    /** Computes {@code (int) Math.floor(v)} without calling into {@code StrictMath}, saturating at {@link Integer#MIN_VALUE}. */
    public static int floorInt(double v) {
        if (v <= (double) Integer.MIN_VALUE) {
            return Integer.MIN_VALUE;
        }
        int i = (int) v;
        return v < (double) i ? i - 1 : i;
    }

    // -------------------------------------------------------------------------
    // 1. Fast AABB broadphase & cube swept collision
    // -------------------------------------------------------------------------

    /**
     * Sweeps an axis-aligned mover box along {@code axis} by up to {@code maxDist} against a
     * single static AABB, matching vanilla {@code Shapes.collide} IEEE-754 {@code 1.0E-7}
     * tie-breaking with zero heap allocations and zero atomic updates.
     */
    public static double collideAxisCube(
        int axis,
        double moverMinX,
        double moverMinY,
        double moverMinZ,
        double moverMaxX,
        double moverMaxY,
        double moverMaxZ,
        double boxMinX,
        double boxMinY,
        double boxMinZ,
        double boxMaxX,
        double boxMaxY,
        double boxMaxZ,
        double maxDist
    ) {
        if (axis < AXIS_X || axis > AXIS_Z) {
            throw new IllegalArgumentException("axis must be 0 (X), 1 (Y), or 2 (Z), got " + axis);
        }
        if (Double.isNaN(maxDist) || Math.abs(maxDist) < COLLISION_EPSILON) {
            return 0.0d;
        }
        if (!(boxMinX < boxMaxX && boxMinY < boxMaxY && boxMinZ < boxMaxZ)) {
            return maxDist;
        }
        if (!(moverMinX <= moverMaxX && moverMinY <= moverMaxY && moverMinZ <= moverMaxZ)) {
            return maxDist;
        }
        if (axis == AXIS_X) {
            return collideOrdered(
                moverMinX, moverMaxX, boxMinX, boxMaxX,
                moverMinY, moverMaxY, boxMinY, boxMaxY,
                moverMinZ, moverMaxZ, boxMinZ, boxMaxZ,
                maxDist);
        }
        if (axis == AXIS_Y) {
            return collideOrdered(
                moverMinY, moverMaxY, boxMinY, boxMaxY,
                moverMinZ, moverMaxZ, boxMinZ, boxMaxZ,
                moverMinX, moverMaxX, boxMinX, boxMaxX,
                maxDist);
        }
        return collideOrdered(
            moverMinZ, moverMaxZ, boxMinZ, boxMaxZ,
            moverMinX, moverMaxX, boxMinX, boxMaxX,
            moverMinY, moverMaxY, boxMinY, boxMaxY,
            maxDist);
    }

    /**
     * Sweeps a mover box along {@code axis} against the unit block cube
     * {@code [bx, bx + 1] x [by, by + 1] x [bz, bz + 1]}.
     */
    public static double collideAxisUnitCube(
        int axis,
        double moverMinX,
        double moverMinY,
        double moverMinZ,
        double moverMaxX,
        double moverMaxY,
        double moverMaxZ,
        int bx,
        int by,
        int bz,
        double maxDist
    ) {
        return collideAxisCube(
            axis,
            moverMinX, moverMinY, moverMinZ,
            moverMaxX, moverMaxY, moverMaxZ,
            (double) bx, (double) by, (double) bz,
            (double) (bx + 1), (double) (by + 1), (double) (bz + 1),
            maxDist);
    }

    /**
     * Sweeps a mover box along {@code axis} against {@code boxCount} tightly packed AABBs stored
     * in {@code boxes} starting at offset {@code 0} (stride {@link #BOX_STRIDE}).
     */
    public static double collideAxisCube(
        int axis,
        double moverMinX,
        double moverMinY,
        double moverMinZ,
        double moverMaxX,
        double moverMaxY,
        double moverMaxZ,
        double[] boxes,
        int boxCount,
        double maxDist
    ) {
        return collideAxisCube(
            axis,
            moverMinX, moverMinY, moverMinZ,
            moverMaxX, moverMaxY, moverMaxZ,
            boxes, 0, boxCount, maxDist);
    }

    /**
     * Sweeps a mover box along {@code axis} against {@code boxCount} tightly packed AABBs stored
     * in {@code boxes} starting at {@code boxesOffset} (stride {@link #BOX_STRIDE}), matching
     * vanilla {@code Shapes.collide} by returning {@code 0.0} before visiting any subsequent box
     * once remaining displacement shrinks below {@link #COLLISION_EPSILON} (preserving the final
     * box's sub-epsilon contact correction, consistent with the single-box overload).
     */
    public static double collideAxisCube(
        int axis,
        double moverMinX,
        double moverMinY,
        double moverMinZ,
        double moverMaxX,
        double moverMaxY,
        double moverMaxZ,
        double[] boxes,
        int boxesOffset,
        int boxCount,
        double maxDist
    ) {
        if (axis < AXIS_X || axis > AXIS_Z) {
            throw new IllegalArgumentException("axis must be 0 (X), 1 (Y), or 2 (Z), got " + axis);
        }
        Objects.requireNonNull(boxes, "boxes");
        validateBoxRange(boxes.length, boxesOffset, boxCount, "boxes");
        if (Double.isNaN(maxDist) || Math.abs(maxDist) < COLLISION_EPSILON) {
            return 0.0d;
        }
        if (!(moverMinX <= moverMaxX && moverMinY <= moverMaxY && moverMinZ <= moverMaxZ)) {
            return maxDist;
        }
        double dist = maxDist;
        int end = boxesOffset + boxCount * BOX_STRIDE;
        for (int i = boxesOffset; i < end; i += BOX_STRIDE) {
            if (Math.abs(dist) < COLLISION_EPSILON) {
                return 0.0d;
            }
            double bx0 = boxes[i];
            double by0 = boxes[i + 1];
            double bz0 = boxes[i + 2];
            double bx1 = boxes[i + 3];
            double by1 = boxes[i + 4];
            double bz1 = boxes[i + 5];
            if (!(bx0 < bx1 && by0 < by1 && bz0 < bz1)) {
                continue;
            }
            if (axis == AXIS_X) {
                dist = collideOrdered(
                    moverMinX, moverMaxX, bx0, bx1,
                    moverMinY, moverMaxY, by0, by1,
                    moverMinZ, moverMaxZ, bz0, bz1,
                    dist);
            } else if (axis == AXIS_Y) {
                dist = collideOrdered(
                    moverMinY, moverMaxY, by0, by1,
                    moverMinZ, moverMaxZ, bz0, bz1,
                    moverMinX, moverMaxX, bx0, bx1,
                    dist);
            } else {
                dist = collideOrdered(
                    moverMinZ, moverMaxZ, bz0, bz1,
                    moverMinX, moverMaxX, bx0, bx1,
                    moverMinY, moverMaxY, by0, by1,
                    dist);
            }
        }
        return dist;
    }

    /**
     * Sweeps a flat mover AABB ({@code mover[moverOffset .. moverOffset + 5]}) against
     * {@code boxCount} flat AABBs starting at {@code boxesOffset}.
     */
    public static double collideAxisCube(
        int axis,
        double[] mover,
        int moverOffset,
        double[] boxes,
        int boxesOffset,
        int boxCount,
        double maxDist
    ) {
        Objects.requireNonNull(mover, "mover");
        validateBoxRange(mover.length, moverOffset, 1, "mover");
        return collideAxisCube(
            axis,
            mover[moverOffset], mover[moverOffset + 1], mover[moverOffset + 2],
            mover[moverOffset + 3], mover[moverOffset + 4], mover[moverOffset + 5],
            boxes, boxesOffset, boxCount, maxDist);
    }

    private static double collideOrdered(
        double mMin1,
        double mMax1,
        double sMin1,
        double sMax1,
        double mMin2,
        double mMax2,
        double sMin2,
        double sMax2,
        double mMin3,
        double mMax3,
        double sMin3,
        double sMax3,
        double maxDist
    ) {
        // Matches vanilla VoxelShape.collideX single-cube findIndex bounds with 1.0E-7 epsilon.
        if (!(mMin2 + COLLISION_EPSILON < sMax2 && mMax2 - COLLISION_EPSILON >= sMin2)
            || !(mMin3 + COLLISION_EPSILON < sMax3 && mMax3 - COLLISION_EPSILON >= sMin3)) {
            return maxDist;
        }
        if (maxDist > 0.0d) {
            if (mMax1 - COLLISION_EPSILON < sMin1) {
                double d = sMin1 - mMax1;
                if (d >= -COLLISION_EPSILON) {
                    return Math.min(maxDist, d);
                }
            }
            return maxDist;
        }
        if (maxDist < 0.0d) {
            if (mMin1 + COLLISION_EPSILON >= sMax1) {
                double d = sMax1 - mMin1;
                if (d <= COLLISION_EPSILON) {
                    return Math.max(maxDist, d);
                }
            }
        }
        return maxDist;
    }

    /** Returns {@code true} when two AABBs strictly overlap (matching vanilla {@code AABB.intersects}). */
    public static boolean boxesIntersect(
        double aMinX, double aMinY, double aMinZ, double aMaxX, double aMaxY, double aMaxZ,
        double bMinX, double bMinY, double bMinZ, double bMaxX, double bMaxY, double bMaxZ
    ) {
        return aMinX < bMaxX && aMaxX > bMinX
            && aMinY < bMaxY && aMaxY > bMinY
            && aMinZ < bMaxZ && aMaxZ > bMinZ;
    }

    /**
     * Copies up to {@code outBoxes.length / 6} candidate AABBs that strictly intersect the query
     * AABB into {@code outBoxes}, returning the number of boxes written. Zero allocations.
     */
    public static int collectIntersectingBoxes(
        double queryMinX,
        double queryMinY,
        double queryMinZ,
        double queryMaxX,
        double queryMaxY,
        double queryMaxZ,
        double[] candidateBoxes,
        int candidateCount,
        double[] outBoxes
    ) {
        Objects.requireNonNull(candidateBoxes, "candidateBoxes");
        Objects.requireNonNull(outBoxes, "outBoxes");
        validateBoxRange(candidateBoxes.length, 0, candidateCount, "candidateBoxes");
        int outCap = outBoxes.length / BOX_STRIDE;
        if (outCap == 0 || candidateCount == 0
            || !(queryMinX < queryMaxX && queryMinY < queryMaxY && queryMinZ < queryMaxZ)) {
            return 0;
        }
        int written = 0;
        int outPos = 0;
        int end = candidateCount * BOX_STRIDE;
        for (int i = 0; i < end; i += BOX_STRIDE) {
            double bx0 = candidateBoxes[i];
            double by0 = candidateBoxes[i + 1];
            double bz0 = candidateBoxes[i + 2];
            double bx1 = candidateBoxes[i + 3];
            double by1 = candidateBoxes[i + 4];
            double bz1 = candidateBoxes[i + 5];
            if (bx0 < bx1 && by0 < by1 && bz0 < bz1
                && queryMinX < bx1 && queryMaxX > bx0
                && queryMinY < by1 && queryMaxY > by0
                && queryMinZ < bz1 && queryMaxZ > bz0) {
                outBoxes[outPos] = bx0;
                outBoxes[outPos + 1] = by0;
                outBoxes[outPos + 2] = bz0;
                outBoxes[outPos + 3] = bx1;
                outBoxes[outPos + 4] = by1;
                outBoxes[outPos + 5] = bz1;
                outPos += BOX_STRIDE;
                written++;
                if (written == outCap) {
                    break;
                }
            }
        }
        return written;
    }

    /**
     * Writes indices of candidate AABBs that strictly intersect the query AABB into
     * {@code outIndices}, returning the number of indices written. Zero allocations.
     */
    public static int collectIntersectingBoxIndices(
        double queryMinX,
        double queryMinY,
        double queryMinZ,
        double queryMaxX,
        double queryMaxY,
        double queryMaxZ,
        double[] candidateBoxes,
        int candidateCount,
        int[] outIndices
    ) {
        Objects.requireNonNull(candidateBoxes, "candidateBoxes");
        Objects.requireNonNull(outIndices, "outIndices");
        validateBoxRange(candidateBoxes.length, 0, candidateCount, "candidateBoxes");
        int outCap = outIndices.length;
        if (outCap == 0 || candidateCount == 0
            || !(queryMinX < queryMaxX && queryMinY < queryMaxY && queryMinZ < queryMaxZ)) {
            return 0;
        }
        int written = 0;
        for (int idx = 0, i = 0; idx < candidateCount; idx++, i += BOX_STRIDE) {
            double bx0 = candidateBoxes[i];
            double by0 = candidateBoxes[i + 1];
            double bz0 = candidateBoxes[i + 2];
            double bx1 = candidateBoxes[i + 3];
            double by1 = candidateBoxes[i + 4];
            double bz1 = candidateBoxes[i + 5];
            if (bx0 < bx1 && by0 < by1 && bz0 < bz1
                && queryMinX < bx1 && queryMaxX > bx0
                && queryMinY < by1 && queryMaxY > by0
                && queryMinZ < bz1 && queryMaxZ > bz0) {
                outIndices[written++] = idx;
                if (written == outCap) {
                    break;
                }
            }
        }
        return written;
    }

    /**
     * Expands {@code [minX, minY, minZ, maxX, maxY, maxZ]} toward {@code (dx, dy, dz)} into
     * {@code out6[0..5]} for broadphase candidate collection (matching vanilla
     * {@code AABB.expandTowards}).
     */
    public static void computeSweptBounds(
        double minX, double minY, double minZ,
        double maxX, double maxY, double maxZ,
        double dx, double dy, double dz,
        double[] out6
    ) {
        Objects.requireNonNull(out6, "out6");
        if (out6.length < BOX_STRIDE) {
            throw new IllegalArgumentException("out6 length must be >= 6, got " + out6.length);
        }
        out6[0] = dx < 0.0d ? minX + dx : minX;
        out6[1] = dy < 0.0d ? minY + dy : minY;
        out6[2] = dz < 0.0d ? minZ + dz : minZ;
        out6[3] = dx > 0.0d ? maxX + dx : maxX;
        out6[4] = dy > 0.0d ? maxY + dy : maxY;
        out6[5] = dz > 0.0d ? maxZ + dz : maxZ;
    }

    private static void validateBoxRange(int arrayLen, int offset, int count, String name) {
        if (count < 0) {
            throw new IllegalArgumentException(name + " count must be >= 0, got " + count);
        }
        if (offset < 0 || offset > arrayLen) {
            throw new IndexOutOfBoundsException(name + " offset out of bounds: " + offset);
        }
        if ((long) count * BOX_STRIDE > (long) (arrayLen - offset)) {
            throw new IndexOutOfBoundsException(
                name + " range [" + offset + " + " + count + "*6] exceeds length " + arrayLen);
        }
    }

    // -------------------------------------------------------------------------
    // 2. Primitive binary min-heap scheduled tick queue (FastTickQueue)
    // -------------------------------------------------------------------------

    /**
     * Reusable caller-owned holder populated by {@link FastTickQueue#poll(TickEntry)} so polling
     * never allocates.
     */
    public static final class TickEntry {
        /** World tick at which this scheduled tick becomes due. */
        public long triggerTick;
        /** Signed priority (smaller values execute first). */
        public int priority;
        /** Monotonic tie-breaker within equal {@code (triggerTick, priority)} entries. */
        public long subTickOrder;
        /** Packed 64-bit block position. */
        public long packedBlockPos;
        /** Numeric block or fluid payload identifier. */
        public int payloadId;

        /** Creates an empty {@link TickEntry}. */
        public TickEntry() {}

        /** Copies fields from {@code other}. */
        public void copyFrom(TickEntry other) {
            this.triggerTick = other.triggerTick;
            this.priority = other.priority;
            this.subTickOrder = other.subTickOrder;
            this.packedBlockPos = other.packedBlockPos;
            this.payloadId = other.payloadId;
        }
    }

    /** Zero-allocation callback invoked by {@link FastTickQueue#drainDue}. */
    @FunctionalInterface
    public interface TickConsumer {
        /** Receives the next due scheduled tick in sorted order. */
        void accept(long triggerTick, int priority, long subTickOrder, long packedBlockPos, int payloadId);
    }

    /**
     * Primitive structure-of-arrays binary min-heap scheduled tick queue with an O(1)
     * open-addressed deduplication set keyed by {@code (packedBlockPos, payloadId, triggerTick)}.
     *
     * <p>Replaces vanilla's pointer-chasing {@code TreeSet<ScheduledTick>} and custom hash set.
     * Ordering is strictly lexicographic on {@code (triggerTick, priority, subTickOrder)}.
     * Deletions from the deduplication table use backward-shift deletion so zero tombstones
     * accumulate across long sessions.
     */
    public static final class FastTickQueue {
        /** Default initial heap capacity. */
        public static final int DEFAULT_INITIAL_CAPACITY = 64;
        private static final int MIN_DEDUP_CAPACITY = 16;

        private final int initialCapacity;
        private long[] heapTick;
        private int[] heapPriority;
        private long[] heapSubOrder;
        private long[] heapPos;
        private int[] heapPayload;
        private int size;

        private long[] dedupPos;
        private long[] dedupTick;
        private int[] dedupPayload;
        private boolean[] dedupOccupied;
        private long nextSubTickOrder;

        /** Creates a queue with {@link #DEFAULT_INITIAL_CAPACITY}. */
        public FastTickQueue() {
            this(DEFAULT_INITIAL_CAPACITY);
        }

        /** Creates a queue pre-sized for at least {@code initialCapacity} scheduled ticks. */
        public FastTickQueue(int initialCapacity) {
            if (initialCapacity < 0) {
                throw new IllegalArgumentException("initialCapacity must be >= 0, got " + initialCapacity);
            }
            this.initialCapacity = Math.max(8, nextPowerOfTwo(initialCapacity));
            allocateBacking(this.initialCapacity);
        }

        private void allocateBacking(int heapCap) {
            this.heapTick = new long[heapCap];
            this.heapPriority = new int[heapCap];
            this.heapSubOrder = new long[heapCap];
            this.heapPos = new long[heapCap];
            this.heapPayload = new int[heapCap];
            int dedupCap = Math.max(MIN_DEDUP_CAPACITY, nextPowerOfTwo(Math.max(8, heapCap * 2)));
            this.dedupPos = new long[dedupCap];
            this.dedupTick = new long[dedupCap];
            this.dedupPayload = new int[dedupCap];
            this.dedupOccupied = new boolean[dedupCap];
            this.size = 0;
        }

        /**
         * Schedules a tick if no identical {@code (packedBlockPos, payloadId, triggerTick)} entry
         * is already queued.
         *
         * @return {@code true} if inserted, {@code false} if deduplicated.
         */
        public boolean schedule(
            long triggerTick, int priority, long subTickOrder, long packedBlockPos, int payloadId
        ) {
            ensureBacking();
            if (!dedupInsert(packedBlockPos, payloadId, triggerTick)) {
                return false;
            }
            if (size == heapTick.length) {
                growHeap();
            }
            int idx = size++;
            heapTick[idx] = triggerTick;
            heapPriority[idx] = priority;
            heapSubOrder[idx] = subTickOrder;
            heapPos[idx] = packedBlockPos;
            heapPayload[idx] = payloadId;
            siftUp(idx);
            return true;
        }

        /**
         * Schedules a tick using an automatically assigned monotonic {@code subTickOrder}.
         *
         * @return {@code true} if inserted, {@code false} if deduplicated.
         */
        public boolean schedule(long triggerTick, int priority, long packedBlockPos, int payloadId) {
            return schedule(triggerTick, priority, nextSubTickOrder++, packedBlockPos, payloadId);
        }

        /** Returns {@code true} if {@code (packedBlockPos, payloadId, triggerTick)} is currently queued. */
        public boolean contains(long packedBlockPos, int payloadId, long triggerTick) {
            if (size == 0 || dedupOccupied.length == 0) {
                return false;
            }
            int mask = dedupOccupied.length - 1;
            int slot = mixDedup(packedBlockPos, payloadId, triggerTick) & mask;
            while (dedupOccupied[slot]) {
                if (dedupPos[slot] == packedBlockPos
                    && dedupPayload[slot] == payloadId
                    && dedupTick[slot] == triggerTick) {
                    return true;
                }
                slot = (slot + 1) & mask;
            }
            return false;
        }

        /** Returns the number of queued ticks. */
        public int size() {
            return size;
        }

        /** Returns {@code true} when the queue has zero entries. */
        public boolean isEmpty() {
            return size == 0;
        }

        /** Returns the current heap backing array length. */
        public int capacity() {
            return heapTick.length;
        }

        /** Returns the earliest scheduled {@code triggerTick}, throwing if empty. */
        public long peekTick() {
            checkNotEmpty();
            return heapTick[0];
        }

        /** Returns the earliest scheduled {@code triggerTick}, or {@code defaultValue} if empty. */
        public long peekTickOr(long defaultValue) {
            return size == 0 ? defaultValue : heapTick[0];
        }

        /** Returns the priority of the earliest scheduled tick, throwing if empty. */
        public int peekPriority() {
            checkNotEmpty();
            return heapPriority[0];
        }

        /** Returns the {@code subTickOrder} of the earliest scheduled tick, throwing if empty. */
        public long peekSubTickOrder() {
            checkNotEmpty();
            return heapSubOrder[0];
        }

        /** Returns the packed block position of the earliest scheduled tick, throwing if empty. */
        public long peekPos() {
            checkNotEmpty();
            return heapPos[0];
        }

        /** Returns the payload ID of the earliest scheduled tick, throwing if empty. */
        public int peekPayload() {
            checkNotEmpty();
            return heapPayload[0];
        }

        /**
         * Removes the earliest scheduled tick and writes its fields into {@code out}.
         *
         * @return {@code true} if an entry was removed, {@code false} if the queue is empty.
         */
        public boolean poll(TickEntry out) {
            Objects.requireNonNull(out, "out");
            if (size == 0) {
                return false;
            }
            out.triggerTick = heapTick[0];
            out.priority = heapPriority[0];
            out.subTickOrder = heapSubOrder[0];
            out.packedBlockPos = heapPos[0];
            out.payloadId = heapPayload[0];
            removeRoot();
            dedupRemove(out.packedBlockPos, out.payloadId, out.triggerTick);
            return true;
        }

        /**
         * Removes the earliest scheduled tick into {@code out} only when
         * {@code triggerTick <= currentTick}.
         */
        public boolean pollIfDue(long currentTick, TickEntry out) {
            Objects.requireNonNull(out, "out");
            if (size == 0 || heapTick[0] > currentTick) {
                return false;
            }
            return poll(out);
        }

        /**
         * Drains all entries with {@code triggerTick <= currentTick} in exact sorted order.
         *
         * @return the number of ticks drained.
         */
        public int drainDue(long currentTick, TickConsumer consumer) {
            Objects.requireNonNull(consumer, "consumer");
            int drained = 0;
            while (size > 0 && heapTick[0] <= currentTick) {
                long tick = heapTick[0];
                int prio = heapPriority[0];
                long sub = heapSubOrder[0];
                long pos = heapPos[0];
                int payload = heapPayload[0];
                removeRoot();
                dedupRemove(pos, payload, tick);
                consumer.accept(tick, prio, sub, pos, payload);
                drained++;
            }
            return drained;
        }

        /** Clears all scheduled ticks while retaining allocated backing arrays. */
        public void clear() {
            if (size > 0) {
                Arrays.fill(dedupOccupied, false);
                size = 0;
            }
        }

        /** Clears all scheduled ticks and releases/shrinks backing arrays back to zero. */
        public void onUnload() {
            this.heapTick = new long[0];
            this.heapPriority = new int[0];
            this.heapSubOrder = new long[0];
            this.heapPos = new long[0];
            this.heapPayload = new int[0];
            this.dedupPos = new long[0];
            this.dedupTick = new long[0];
            this.dedupPayload = new int[0];
            this.dedupOccupied = new boolean[0];
            this.size = 0;
            this.nextSubTickOrder = 0L;
        }

        /** Clears all scheduled ticks and trims backing arrays to {@code initialCapacity}. */
        public void clearAndTrim() {
            if (heapTick.length > initialCapacity) {
                allocateBacking(initialCapacity);
            } else {
                clear();
            }
            this.nextSubTickOrder = 0L;
        }

        private void ensureBacking() {
            if (heapTick.length == 0) {
                allocateBacking(initialCapacity);
            }
        }

        private void checkNotEmpty() {
            if (size == 0) {
                throw new NoSuchElementException("FastTickQueue is empty");
            }
        }

        private void removeRoot() {
            int last = --size;
            if (last > 0) {
                heapTick[0] = heapTick[last];
                heapPriority[0] = heapPriority[last];
                heapSubOrder[0] = heapSubOrder[last];
                heapPos[0] = heapPos[last];
                heapPayload[0] = heapPayload[last];
                siftDown(0);
            }
        }

        private boolean isLess(int a, int b) {
            long ta = heapTick[a];
            long tb = heapTick[b];
            if (ta != tb) {
                return ta < tb;
            }
            int pa = heapPriority[a];
            int pb = heapPriority[b];
            if (pa != pb) {
                return pa < pb;
            }
            return heapSubOrder[a] < heapSubOrder[b];
        }

        private void siftUp(int idx) {
            long tick = heapTick[idx];
            int prio = heapPriority[idx];
            long sub = heapSubOrder[idx];
            long pos = heapPos[idx];
            int payload = heapPayload[idx];
            while (idx > 0) {
                int parent = (idx - 1) >>> 1;
                long pt = heapTick[parent];
                if (tick > pt
                    || (tick == pt && (prio > heapPriority[parent]
                        || (prio == heapPriority[parent] && sub >= heapSubOrder[parent])))) {
                    break;
                }
                heapTick[idx] = pt;
                heapPriority[idx] = heapPriority[parent];
                heapSubOrder[idx] = heapSubOrder[parent];
                heapPos[idx] = heapPos[parent];
                heapPayload[idx] = heapPayload[parent];
                idx = parent;
            }
            heapTick[idx] = tick;
            heapPriority[idx] = prio;
            heapSubOrder[idx] = sub;
            heapPos[idx] = pos;
            heapPayload[idx] = payload;
        }

        private void siftDown(int idx) {
            long tick = heapTick[idx];
            int prio = heapPriority[idx];
            long sub = heapSubOrder[idx];
            long pos = heapPos[idx];
            int payload = heapPayload[idx];
            int half = size >>> 1;
            while (idx < half) {
                int child = (idx << 1) + 1;
                int right = child + 1;
                if (right < size && isLess(right, child)) {
                    child = right;
                }
                long ct = heapTick[child];
                int cp = heapPriority[child];
                long cs = heapSubOrder[child];
                if (tick < ct || (tick == ct && (prio < cp || (prio == cp && sub <= cs)))) {
                    break;
                }
                heapTick[idx] = ct;
                heapPriority[idx] = cp;
                heapSubOrder[idx] = cs;
                heapPos[idx] = heapPos[child];
                heapPayload[idx] = heapPayload[child];
                idx = child;
            }
            heapTick[idx] = tick;
            heapPriority[idx] = prio;
            heapSubOrder[idx] = sub;
            heapPos[idx] = pos;
            heapPayload[idx] = payload;
        }

        private void growHeap() {
            int newCap = heapTick.length << 1;
            if (newCap <= heapTick.length) {
                throw new OutOfMemoryError("FastTickQueue heap exceeded maximum capacity");
            }
            heapTick = Arrays.copyOf(heapTick, newCap);
            heapPriority = Arrays.copyOf(heapPriority, newCap);
            heapSubOrder = Arrays.copyOf(heapSubOrder, newCap);
            heapPos = Arrays.copyOf(heapPos, newCap);
            heapPayload = Arrays.copyOf(heapPayload, newCap);
        }

        private static int mixDedup(long pos, int payload, long tick) {
            long h = pos * 0x9E3779B97F4A7C15L
                ^ tick * 0xBF58476D1CE4E5B9L
                ^ ((long) payload) * 0x94D049BB133111EBL;
            h ^= h >>> 30;
            h *= 0xBF58476D1CE4E5B9L;
            h ^= h >>> 27;
            return (int) (h ^ (h >>> 31));
        }

        private boolean dedupInsert(long pos, int payload, long tick) {
            if ((long) (size + 1) * 8L > (long) dedupOccupied.length * 5L) {
                rehashDedup(dedupOccupied.length << 1);
            }
            int mask = dedupOccupied.length - 1;
            int slot = mixDedup(pos, payload, tick) & mask;
            while (dedupOccupied[slot]) {
                if (dedupPos[slot] == pos && dedupPayload[slot] == payload && dedupTick[slot] == tick) {
                    return false;
                }
                slot = (slot + 1) & mask;
            }
            dedupOccupied[slot] = true;
            dedupPos[slot] = pos;
            dedupPayload[slot] = payload;
            dedupTick[slot] = tick;
            return true;
        }

        private void dedupRemove(long pos, int payload, long tick) {
            int mask = dedupOccupied.length - 1;
            int slot = mixDedup(pos, payload, tick) & mask;
            while (dedupOccupied[slot]) {
                if (dedupPos[slot] == pos && dedupPayload[slot] == payload && dedupTick[slot] == tick) {
                    int hole = slot;
                    int cur = (hole + 1) & mask;
                    while (dedupOccupied[cur]) {
                        int home = mixDedup(dedupPos[cur], dedupPayload[cur], dedupTick[cur]) & mask;
                        if (((cur - hole) & mask) <= ((cur - home) & mask)) {
                            dedupPos[hole] = dedupPos[cur];
                            dedupPayload[hole] = dedupPayload[cur];
                            dedupTick[hole] = dedupTick[cur];
                            hole = cur;
                        }
                        cur = (cur + 1) & mask;
                    }
                    dedupOccupied[hole] = false;
                    return;
                }
                slot = (slot + 1) & mask;
            }
        }

        private void rehashDedup(int newCap) {
            if (newCap <= dedupOccupied.length) {
                throw new OutOfMemoryError("FastTickQueue dedup set exceeded maximum capacity");
            }
            long[] oldPos = dedupPos;
            long[] oldTick = dedupTick;
            int[] oldPayload = dedupPayload;
            boolean[] oldOcc = dedupOccupied;
            dedupPos = new long[newCap];
            dedupTick = new long[newCap];
            dedupPayload = new int[newCap];
            dedupOccupied = new boolean[newCap];
            int mask = newCap - 1;
            for (int i = 0; i < oldOcc.length; i++) {
                if (oldOcc[i]) {
                    int slot = mixDedup(oldPos[i], oldPayload[i], oldTick[i]) & mask;
                    while (dedupOccupied[slot]) {
                        slot = (slot + 1) & mask;
                    }
                    dedupOccupied[slot] = true;
                    dedupPos[slot] = oldPos[i];
                    dedupTick[slot] = oldTick[i];
                    dedupPayload[slot] = oldPayload[i];
                }
            }
        }
    }

    // -------------------------------------------------------------------------
    // 3. Compact quarter-wave sine lookup table (CompactSineLUT)
    // -------------------------------------------------------------------------

    /**
     * Compact 16,385-entry quarter-wave {@code int[]} lookup table matching vanilla's 65,536-entry
     * {@code Mth.SIN} table (4x smaller raw table footprint, stored as raw IEEE-754 float bits for
     * branchless sign-bit negation and quadrant mirroring).
     */
    public static final class CompactSineLUT {
        /** Full vanilla lookup table period ({@code 65536}). */
        public static final int LUT_SIZE = 65536;
        /** Bitmask for {@code 0..65535}. */
        public static final int LUT_MASK = LUT_SIZE - 1;
        /** Quarter-wave table size ({@code 16384 + 1 = 16385}). */
        public static final int TABLE_SIZE = (LUT_SIZE / 4) + 1;
        /** Radian-to-table-index multiplier matching vanilla {@code Mth.sin} ({@code 65536 / (2*pi)}). */
        public static final float RAD_TO_INDEX = 10430.378f;

        private static final int[] SINTABLE_INT = new int[TABLE_SIZE];

        static {
            for (int i = 0; i < TABLE_SIZE; i++) {
                float v = (float) Math.sin((double) i * Math.PI * 2.0d / (double) LUT_SIZE);
                SINTABLE_INT[i] = Float.floatToRawIntBits(v);
            }
        }

        private CompactSineLUT() {}

        /** Returns the allocated entry count of the compact quarter-wave table ({@code 16385}). */
        public static int tableLength() {
            return SINTABLE_INT.length;
        }

        /**
         * Returns the sine value for raw LUT index {@code index} (masked to {@code 0..65535}),
         * using branchless quarter-wave mirroring and IEEE-754 sign-bit XOR.
         */
        public static float lookup(int index) {
            int neg = (index & 0x8000) << 16;
            int mask = (index << 17) >> 31;
            int pos = ((0x8001 & mask) + (index ^ mask)) & 0x7FFF;
            return Float.intBitsToFloat(SINTABLE_INT[pos] ^ neg);
        }

        /** Returns fast sine matching vanilla {@code Mth.sin(float)}. */
        public static float sin(float radians) {
            return lookup((int) (radians * RAD_TO_INDEX));
        }

        /** Returns fast cosine matching vanilla {@code Mth.cos(float)}. */
        public static float cos(float radians) {
            return lookup((int) (radians * RAD_TO_INDEX + 16384.0f));
        }
    }

    // -------------------------------------------------------------------------
    // 4. Chunk section random-tick empty-section skip (SectionTickFilter)
    // -------------------------------------------------------------------------

    /**
     * Tracks per-section {@code nonEmptyTickableCount} and a dense packed {@code u16} list of
     * active section indices so {@code randomTick} skips pure-air and pure-stone sections in O(1).
     */
    public static final class SectionTickFilter {
        /** Maximum number of sections addressable by unsigned 16-bit indices ({@code 65535}). */
        public static final int MAX_SECTIONS = 65535;
        /** Maximum blocks in a single {@code 16x16x16} chunk section. */
        public static final int MAX_BLOCKS_PER_SECTION = 4096;

        private static final short[] EMPTY_SHORTS = new short[0];
        private static final char[] EMPTY_CHARS = new char[0];
        private static final int[] EMPTY_INTS = new int[0];

        private final int sectionCount;
        private final int minSectionY;
        private short[] tickableCounts;
        private char[] activeIndices;
        private int[] activePos;
        private int activeCount;
        private long totalTickableBlocks;

        /** Creates a filter covering {@code sectionCount} zero-based sections. */
        public SectionTickFilter(int sectionCount) {
            this(0, sectionCount);
        }

        private SectionTickFilter(int minSectionY, int sectionCount) {
            if (sectionCount < 0 || sectionCount > MAX_SECTIONS) {
                throw new IllegalArgumentException(
                    "sectionCount must be in [0, " + MAX_SECTIONS + "], got " + sectionCount);
            }
            this.minSectionY = minSectionY;
            this.sectionCount = sectionCount;
            this.tickableCounts = EMPTY_SHORTS;
            this.activeIndices = EMPTY_CHARS;
            this.activePos = EMPTY_INTS;
        }

        /** Creates a filter covering inclusive world section range {@code [minSectionY, maxSectionY]}. */
        public static SectionTickFilter forRange(int minSectionY, int maxSectionY) {
            if (maxSectionY < minSectionY) {
                throw new IllegalArgumentException(
                    "maxSectionY (" + maxSectionY + ") < minSectionY (" + minSectionY + ")");
            }
            long span = (long) maxSectionY - (long) minSectionY + 1L;
            if (span > MAX_SECTIONS) {
                throw new IllegalArgumentException("Section span exceeds " + MAX_SECTIONS + ": " + span);
            }
            return new SectionTickFilter(minSectionY, (int) span);
        }

        /** Creates a filter sized for {@code mcVersion} ({@code 0..15} on 1.7.10, {@code -4..19} on 1.21.1+). */
        public static SectionTickFilter forVersion(int mcVersion) {
            if (mcVersion > 0 && mcVersion < MC_1_18_WORLD_HEIGHT) {
                return forRange(0, 15);
            }
            return forRange(-4, 19);
        }

        /** Sets the {@code nonEmptyTickableCount} for zero-based {@code sectionIndex} in O(1). */
        public void setTickableCount(int sectionIndex, int count) {
            checkIndex(sectionIndex);
            if (count < 0 || count > MAX_BLOCKS_PER_SECTION) {
                throw new IllegalArgumentException(
                    "tickable count must be in [0, " + MAX_BLOCKS_PER_SECTION + "], got " + count);
            }
            if (tickableCounts.length == 0) {
                if (count == 0) {
                    return;
                }
                allocate();
            }
            int prev = tickableCounts[sectionIndex] & 0xFFFF;
            if (prev == count) {
                return;
            }
            tickableCounts[sectionIndex] = (short) count;
            totalTickableBlocks += (long) (count - prev);
            if (prev == 0) {
                int slot = activeCount++;
                activeIndices[slot] = (char) sectionIndex;
                activePos[sectionIndex] = slot;
            } else if (count == 0) {
                int slot = activePos[sectionIndex];
                int last = --activeCount;
                if (slot != last) {
                    char moved = activeIndices[last];
                    activeIndices[slot] = moved;
                    activePos[moved] = slot;
                }
                activePos[sectionIndex] = -1;
            }
        }

        /** Adjusts the tickable count of {@code sectionIndex} by {@code delta} (clamped to {@code [0, 4096]}). */
        public int addTickable(int sectionIndex, int delta) {
            checkIndex(sectionIndex);
            int cur = tickableCounts.length == 0 ? 0 : (tickableCounts[sectionIndex] & 0xFFFF);
            int next = cur + delta;
            if (next < 0) {
                next = 0;
            } else if (next > MAX_BLOCKS_PER_SECTION) {
                next = MAX_BLOCKS_PER_SECTION;
            }
            setTickableCount(sectionIndex, next);
            return next;
        }

        /** Increments the tickable count of {@code sectionIndex} (clamped at 4096). */
        public int increment(int sectionIndex) {
            return addTickable(sectionIndex, 1);
        }

        /** Decrements the tickable count of {@code sectionIndex} (clamped at 0). */
        public int decrement(int sectionIndex) {
            return addTickable(sectionIndex, -1);
        }

        /** Returns the tracked {@code nonEmptyTickableCount} for {@code sectionIndex}. */
        public int getTickableCount(int sectionIndex) {
            checkIndex(sectionIndex);
            return tickableCounts.length == 0 ? 0 : (tickableCounts[sectionIndex] & 0xFFFF);
        }

        /** Returns {@code true} iff {@code sectionIndex} contains at least one randomly tickable block. */
        public boolean shouldTick(int sectionIndex) {
            checkIndex(sectionIndex);
            return tickableCounts.length != 0 && tickableCounts[sectionIndex] != 0;
        }

        /** Returns the number of sections currently containing at least one tickable block. */
        public int activeSectionCount() {
            return activeCount;
        }

        /** Returns {@code true} when at least one section in this filter requires random ticking. */
        public boolean hasActiveSections() {
            return activeCount > 0;
        }

        /** Returns the total sum of {@code nonEmptyTickableCount} across all sections. */
        public long totalTickableBlocks() {
            return totalTickableBlocks;
        }

        /** Returns the zero-based {@code u16} section index stored at dense slot {@code activeSlot}. */
        public int activeSectionAt(int activeSlot) {
            if (activeSlot < 0 || activeSlot >= activeCount) {
                throw new IndexOutOfBoundsException("activeSlot=" + activeSlot + " activeCount=" + activeCount);
            }
            return activeIndices[activeSlot];
        }

        /** Copies all active {@code u16} section indices into {@code out} (as unsigned {@code short}s). */
        public int copyActiveIndices(short[] out) {
            Objects.requireNonNull(out, "out");
            int n = Math.min(activeCount, out.length);
            for (int i = 0; i < n; i++) {
                out[i] = (short) activeIndices[i];
            }
            return n;
        }

        /** Copies all active section indices into {@code out}. */
        public int copyActiveIndices(int[] out) {
            Objects.requireNonNull(out, "out");
            int n = Math.min(activeCount, out.length);
            for (int i = 0; i < n; i++) {
                out[i] = activeIndices[i];
            }
            return n;
        }

        /** Visits each active zero-based section index in O({@link #activeSectionCount()}). */
        public void forEachActive(IntConsumer consumer) {
            Objects.requireNonNull(consumer, "consumer");
            for (int i = 0; i < activeCount; i++) {
                consumer.accept(activeIndices[i]);
            }
        }

        /** Returns the total number of tracked sections (including empty sections). */
        public int sectionCount() {
            return sectionCount;
        }

        /** Returns the lowest world section Y represented by index {@code 0}. */
        public int minSectionY() {
            return minSectionY;
        }

        /** Converts a world section Y coordinate to its zero-based filter index. */
        public int sectionYToIndex(int sectionY) {
            return sectionY - minSectionY;
        }

        /** Converts a zero-based filter index back to its world section Y coordinate. */
        public int indexToSectionY(int sectionIndex) {
            return minSectionY + sectionIndex;
        }

        /** Returns the current allocated backing length ({@code 0} when lazy-empty or unloaded). */
        public int retainedLength() {
            return tickableCounts.length;
        }

        /** Resets all counts to zero in O({@link #activeSectionCount()}) and releases backing arrays. */
        public void clear() {
            if (tickableCounts.length > 0 && activeCount > 0) {
                for (int i = 0; i < activeCount; i++) {
                    int idx = activeIndices[i];
                    tickableCounts[idx] = 0;
                    activePos[idx] = -1;
                }
            }
            activeCount = 0;
            totalTickableBlocks = 0L;
            releaseBacking();
        }

        /** Releases all backing arrays on chunk or world unload. */
        public void onUnload() {
            activeCount = 0;
            totalTickableBlocks = 0L;
            releaseBacking();
        }

        private void releaseBacking() {
            tickableCounts = EMPTY_SHORTS;
            activeIndices = EMPTY_CHARS;
            activePos = EMPTY_INTS;
        }

        private void allocate() {
            tickableCounts = new short[sectionCount];
            activeIndices = new char[sectionCount];
            activePos = new int[sectionCount];
            Arrays.fill(activePos, -1);
        }

        private void checkIndex(int sectionIndex) {
            if (sectionIndex < 0 || sectionIndex >= sectionCount) {
                throw new IndexOutOfBoundsException(
                    "sectionIndex=" + sectionIndex + " sectionCount=" + sectionCount);
            }
        }
    }

    // -------------------------------------------------------------------------
    // 5a. Thread-safe BlockState / Fluid property-pair flat cache
    // -------------------------------------------------------------------------

    /**
     * Thread-safe, bounded, lock-free-read flat open-addressed cache keyed by reference identity
     * {@code (state, property)} for immutable {@code BlockState}, {@code FluidState}, and
     * {@code Property} singletons.
     *
     * <p>Reads perform zero locking and zero allocations, relying on release/acquire ordering of
     * {@link AtomicReferenceArray} publication for key slots and a {@code volatile} snapshot
     * pointer for table growth. Neither keys nor values may be {@code null}.
     */
    public static final class PropertyPairCache<V> {
        /** Default initial table capacity (slots, power of two). */
        public static final int DEFAULT_INITIAL_CAPACITY = 256;
        /** Default maximum table capacity (slots, power of two) to bound memory use. */
        public static final int DEFAULT_MAX_CAPACITY = 1 << 18;

        private static final class Table {
            final int mask;
            final AtomicReferenceArray<Object> states;
            final Object[] properties;
            final AtomicReferenceArray<Object> values;
            int size;

            Table(int capacity) {
                this.mask = capacity - 1;
                this.states = new AtomicReferenceArray<Object>(capacity);
                this.properties = new Object[capacity];
                this.values = new AtomicReferenceArray<Object>(capacity);
            }
        }

        private final int initialCapacity;
        private final int maxCapacity;
        private final Object writeLock = new Object();
        private volatile Table table;

        /** Creates a cache with default initial (256) and maximum (262,144) slot capacities. */
        public PropertyPairCache() {
            this(DEFAULT_INITIAL_CAPACITY, DEFAULT_MAX_CAPACITY);
        }

        /** Creates a cache with bounded power-of-two initial and maximum slot capacities. */
        public PropertyPairCache(int initialCapacity, int maxCapacity) {
            if (initialCapacity < 16 || maxCapacity < initialCapacity) {
                throw new IllegalArgumentException(
                    "Invalid capacities: initial=" + initialCapacity + " max=" + maxCapacity);
            }
            this.initialCapacity = nextPowerOfTwo(initialCapacity);
            this.maxCapacity = Math.max(this.initialCapacity, nextPowerOfTwo(maxCapacity));
            this.table = new Table(this.initialCapacity);
        }

        /**
         * Returns the cached value for {@code (state, property)} using reference identity, or
         * {@code null} on a miss. Lock-free and allocation-free.
         */
        @SuppressWarnings("unchecked")
        public V get(Object state, Object property) {
            if (state == null || property == null) {
                return null;
            }
            Table t = this.table;
            int mask = t.mask;
            int slot = mixIdentity(state, property) & mask;
            while (true) {
                Object s = t.states.get(slot);
                if (s == null) {
                    return null;
                }
                if (s == state && t.properties[slot] == property) {
                    return (V) t.values.get(slot);
                }
                slot = (slot + 1) & mask;
            }
        }

        /**
         * Inserts or updates {@code (state, property) -> value} and returns the previous value (or
         * {@code null} if absent).
         */
        public V put(Object state, Object property, V value) {
            Objects.requireNonNull(state, "state");
            Objects.requireNonNull(property, "property");
            Objects.requireNonNull(value, "value");
            synchronized (writeLock) {
                return putLocked(state, property, value, false);
            }
        }

        /**
         * Inserts {@code (state, property) -> value} only if absent, returning the existing value
         * or {@code null} on insert.
         */
        public V putIfAbsent(Object state, Object property, V value) {
            Objects.requireNonNull(state, "state");
            Objects.requireNonNull(property, "property");
            Objects.requireNonNull(value, "value");
            synchronized (writeLock) {
                return putLocked(state, property, value, true);
            }
        }

        /**
         * Returns the cached value for {@code (state, property)}, invoking {@code supplier} at most
         * once under the write lock on a miss.
         */
        public V computeIfAbsent(Object state, Object property, Supplier<V> supplier) {
            Objects.requireNonNull(state, "state");
            Objects.requireNonNull(property, "property");
            Objects.requireNonNull(supplier, "supplier");
            V existing = get(state, property);
            if (existing != null) {
                return existing;
            }
            synchronized (writeLock) {
                existing = getLocked(this.table, state, property);
                if (existing != null) {
                    return existing;
                }
                V computed = Objects.requireNonNull(supplier.get(), "supplier returned null");
                putLocked(state, property, computed, false);
                return computed;
            }
        }

        /** Returns the approximate current number of cached pairs. */
        public int size() {
            synchronized (writeLock) {
                return this.table.size;
            }
        }

        /** Returns the current allocated slot capacity. */
        public int capacity() {
            return this.table.mask + 1;
        }

        /** Clears all cached entries and drops references to keys and values. */
        public void clear() {
            synchronized (writeLock) {
                this.table = new Table(initialCapacity);
            }
        }

        /** Releases all cached entries on reload or shutdown. */
        public void onUnload() {
            clear();
        }

        @SuppressWarnings("unchecked")
        private V getLocked(Table t, Object state, Object property) {
            int mask = t.mask;
            int slot = mixIdentity(state, property) & mask;
            while (true) {
                Object s = t.states.get(slot);
                if (s == null) {
                    return null;
                }
                if (s == state && t.properties[slot] == property) {
                    return (V) t.values.get(slot);
                }
                slot = (slot + 1) & mask;
            }
        }

        @SuppressWarnings("unchecked")
        private V putLocked(Object state, Object property, V value, boolean onlyIfAbsent) {
            Table t = this.table;
            int cap = t.mask + 1;
            int mask = t.mask;
            int slot = mixIdentity(state, property) & mask;
            while (true) {
                Object s = t.states.get(slot);
                if (s == null) {
                    if ((long) (t.size + 1) * 8L > (long) cap * 5L) {
                        t = growOrResetLocked(t);
                        cap = t.mask + 1;
                        mask = t.mask;
                        slot = mixIdentity(state, property) & mask;
                        while (t.states.get(slot) != null) {
                            slot = (slot + 1) & mask;
                        }
                    }
                    // Write property and value before release-publishing state so readers see both.
                    t.properties[slot] = property;
                    t.values.set(slot, value);
                    t.states.set(slot, state);
                    t.size++;
                    return null;
                }
                if (s == state && t.properties[slot] == property) {
                    V prev = (V) t.values.get(slot);
                    if (!onlyIfAbsent) {
                        t.values.set(slot, value);
                    }
                    return prev;
                }
                slot = (slot + 1) & mask;
            }
        }

        private Table growOrResetLocked(Table old) {
            int oldCap = old.mask + 1;
            int newCap = oldCap < maxCapacity ? Math.min(maxCapacity, oldCap << 1) : initialCapacity;
            Table next = new Table(newCap);
            if (oldCap < maxCapacity) {
                int mask = next.mask;
                for (int i = 0; i < oldCap; i++) {
                    Object s = old.states.get(i);
                    if (s != null) {
                        Object p = old.properties[i];
                        Object v = old.values.get(i);
                        int slot = mixIdentity(s, p) & mask;
                        while (next.states.get(slot) != null) {
                            slot = (slot + 1) & mask;
                        }
                        next.properties[slot] = p;
                        next.values.lazySet(slot, v);
                        next.states.lazySet(slot, s);
                        next.size++;
                    }
                }
            }
            this.table = next;
            return next;
        }

        private static int mixIdentity(Object state, Object property) {
            long h = ((long) System.identityHashCode(state) << 32)
                ^ (System.identityHashCode(property) & 0xFFFFFFFFL);
            h *= 0x9E3779B97F4A7C15L;
            h ^= h >>> 32;
            return (int) h;
        }
    }

    // -------------------------------------------------------------------------
    // 5b. Thread-safe long-keyed EntitySection spatial lookup helper
    // -------------------------------------------------------------------------

    /**
     * Thread-safe primitive open-addressed {@code long -> T} spatial map keyed by packed 22-22-20
     * section keys ({@link #packSectionKey(int, int, int)}), avoiding {@link Long} boxing and
     * tombstones via backward-shift deletion.
     */
    public static final class EntitySectionMap<T> {
        /** Default initial table capacity (slots, power of two). */
        public static final int DEFAULT_INITIAL_CAPACITY = 64;
        private static final int MIN_CAPACITY = 16;
        private static final int MIN_SECTION_XZ = -(1 << 21);
        private static final int MAX_SECTION_XZ = (1 << 21) - 1;
        private static final int MIN_SECTION_Y = -(1 << 19);
        private static final int MAX_SECTION_Y = (1 << 19) - 1;

        private final int initialCapacity;
        private final ReentrantReadWriteLock lock = new ReentrantReadWriteLock();
        private long[] keys;
        private boolean[] occupied;
        private Object[] values;
        private int size;

        /** Creates a map with {@link #DEFAULT_INITIAL_CAPACITY}. */
        public EntitySectionMap() {
            this(DEFAULT_INITIAL_CAPACITY);
        }

        /** Creates a map pre-sized for at least {@code initialCapacity} sections. */
        public EntitySectionMap(int initialCapacity) {
            if (initialCapacity < 0) {
                throw new IllegalArgumentException("initialCapacity must be >= 0, got " + initialCapacity);
            }
            this.initialCapacity = Math.max(MIN_CAPACITY, nextPowerOfTwo(Math.max(MIN_CAPACITY, initialCapacity * 2)));
            allocate(this.initialCapacity);
        }

        private void allocate(int cap) {
            this.keys = new long[cap];
            this.occupied = new boolean[cap];
            this.values = new Object[cap];
            this.size = 0;
        }

        private void checkNoReadLockHeld() {
            if (lock.getReadHoldCount() > 0) {
                throw new IllegalStateException("Cannot mutate EntitySectionMap from inside a read visitor");
            }
        }

        private void lockWrite() {
            checkNoReadLockHeld();
            lock.writeLock().lock();
        }

        /** Returns the section stored at {@code sectionKey}, or {@code null} if absent. */
        @SuppressWarnings("unchecked")
        public T get(long sectionKey) {
            lock.readLock().lock();
            try {
                int slot = findSlot(sectionKey);
                return slot >= 0 ? (T) values[slot] : null;
            } finally {
                lock.readLock().unlock();
            }
        }

        /** Returns the section stored at {@code (sx, sy, sz)}, or {@code null} if absent. */
        public T get(int sx, int sy, int sz) {
            return get(packSectionKey(sx, sy, sz));
        }

        /** Returns {@code true} if {@code sectionKey} is present. */
        public boolean containsKey(long sectionKey) {
            lock.readLock().lock();
            try {
                return findSlot(sectionKey) >= 0;
            } finally {
                lock.readLock().unlock();
            }
        }

        /** Associates {@code section} (non-null) with {@code sectionKey}, returning any previous value. */
        @SuppressWarnings("unchecked")
        public T put(long sectionKey, T section) {
            Objects.requireNonNull(section, "section");
            lockWrite();
            try {
                return (T) putLocked(sectionKey, section);
            } finally {
                lock.writeLock().unlock();
            }
        }

        /** Associates {@code section} (non-null) with {@code (sx, sy, sz)}, returning any previous value. */
        public T put(int sx, int sy, int sz, T section) {
            return put(packSectionKey(sx, sy, sz), section);
        }

        /** Returns the existing section for {@code sectionKey}, or computes and inserts it atomically. */
        @SuppressWarnings("unchecked")
        public T computeIfAbsent(long sectionKey, LongFunction<T> mappingFunction) {
            Objects.requireNonNull(mappingFunction, "mappingFunction");
            checkNoReadLockHeld();
            T existing = get(sectionKey);
            if (existing != null) {
                return existing;
            }
            lockWrite();
            try {
                int slot = findSlot(sectionKey);
                if (slot >= 0) {
                    return (T) values[slot];
                }
                T created = Objects.requireNonNull(mappingFunction.apply(sectionKey), "mappingFunction returned null");
                putLocked(sectionKey, created);
                return created;
            } finally {
                lock.writeLock().unlock();
            }
        }

        /** Removes {@code sectionKey} using backward-shift deletion, returning the previous value or {@code null}. */
        @SuppressWarnings("unchecked")
        public T remove(long sectionKey) {
            lockWrite();
            try {
                int slot = findSlot(sectionKey);
                if (slot < 0) {
                    return null;
                }
                T prev = (T) values[slot];
                removeSlotLocked(slot);
                return prev;
            } finally {
                lock.writeLock().unlock();
            }
        }

        /** Removes {@code (sx, sy, sz)}, returning the previous value or {@code null}. */
        public T remove(int sx, int sy, int sz) {
            return remove(packSectionKey(sx, sy, sz));
        }

        /**
         * Removes all sections belonging to chunk column {@code (cx, cz)}, returning how many were
         * removed.
         */
        public int removeColumn(int cx, int cz) {
            checkNoReadLockHeld();
            if (cx < MIN_SECTION_XZ || cx > MAX_SECTION_XZ || cz < MIN_SECTION_XZ || cz > MAX_SECTION_XZ) {
                return 0;
            }
            lock.writeLock().lock();
            try {
                if (size == 0 || occupied.length == 0) {
                    return 0;
                }
                int removed = 0;
                int i = 0;
                while (i < occupied.length) {
                    if (occupied[i]) {
                        long k = keys[i];
                        if (unpackSectionX(k) == cx && unpackSectionZ(k) == cz) {
                            removeSlotLocked(i);
                            removed++;
                            continue; // Re-inspect i because backward-shift may have moved an entry here.
                        }
                    }
                    i++;
                }
                return removed;
            } finally {
                lock.writeLock().unlock();
            }
        }

        /**
         * Visits every stored section inside the inclusive section coordinate range
         * {@code [minSx..maxSx] x [minSy..maxSy] x [minSz..maxSz]} intersected with the packed
         * signed 22-bit X/Z ({@code [-2097152..2097151]}) and 20-bit Y ({@code [-524288..524287]})
         * section bounds, returning the count visited.
         *
         * <p>Automatically picks direct hash probing for small query volumes and a linear scan of
         * occupied slots for huge query boxes so an extreme AABB cannot stall the tick.
         *
         * <p>The read lock is held while invoking {@code consumer}. Visitors must be read-only
         * (nested reads are allowed); calling any mutating method ({@link #put}, {@link #remove},
         * {@link #computeIfAbsent}, {@link #removeColumn}, {@link #clear}, {@link #onUnload}) from
         * inside {@code consumer} throws {@link IllegalStateException} instead of deadlocking.
         * Collect matching sections first if you need to mutate the map.
         */
        @SuppressWarnings("unchecked")
        public int forEachInSectionRange(
            int minSx, int minSy, int minSz,
            int maxSx, int maxSy, int maxSz,
            Consumer<T> consumer
        ) {
            Objects.requireNonNull(consumer, "consumer");
            int loX = Math.max(minSx, MIN_SECTION_XZ);
            int hiX = Math.min(maxSx, MAX_SECTION_XZ);
            int loY = Math.max(minSy, MIN_SECTION_Y);
            int hiY = Math.min(maxSy, MAX_SECTION_Y);
            int loZ = Math.max(minSz, MIN_SECTION_XZ);
            int hiZ = Math.min(maxSz, MAX_SECTION_XZ);
            if (loX > hiX || loY > hiY || loZ > hiZ) {
                return 0;
            }
            lock.readLock().lock();
            try {
                if (size == 0 || occupied.length == 0) {
                    return 0;
                }
                long dx = (long) hiX - (long) loX + 1L;
                long dy = (long) hiY - (long) loY + 1L;
                long dz = (long) hiZ - (long) loZ + 1L;
                long threshold = (long) occupied.length;
                boolean probeDirectly = dx <= threshold && dy <= threshold && dz <= threshold
                    && (dx * dy) <= threshold && (dx * dy * dz) <= threshold;
                int visited = 0;
                if (probeDirectly) {
                    for (int sx = loX; sx <= hiX; sx++) {
                        for (int sz = loZ; sz <= hiZ; sz++) {
                            for (int sy = loY; sy <= hiY; sy++) {
                                int slot = findSlot(packSectionKey(sx, sy, sz));
                                if (slot >= 0) {
                                    consumer.accept((T) values[slot]);
                                    visited++;
                                }
                            }
                        }
                    }
                } else {
                    for (int i = 0; i < occupied.length; i++) {
                        if (occupied[i]) {
                            long k = keys[i];
                            int sx = unpackSectionX(k);
                            if (sx >= loX && sx <= hiX) {
                                int sz = unpackSectionZ(k);
                                if (sz >= loZ && sz <= hiZ) {
                                    int sy = unpackSectionY(k);
                                    if (sy >= loY && sy <= hiY) {
                                        consumer.accept((T) values[i]);
                                        visited++;
                                    }
                                }
                            }
                        }
                    }
                }
                return visited;
            } finally {
                lock.readLock().unlock();
            }
        }

        /**
         * Visits every stored section intersecting the world-space AABB
         * {@code [minX, minY, minZ]..[maxX, maxY, maxZ]} (expanded by {@code expand} blocks on each
         * side, e.g. {@link #DEFAULT_MAX_ENTITY_RADIUS}). Returns {@code 0} if any expanded bound is
         * empty or {@code NaN}, or falls outside the packed 22-22-20 section bounds.
         *
         * <p>Visitors must be read-only; mutating this map from inside {@code consumer} throws
         * {@link IllegalStateException}.
         */
        public int forEachInBox(
            double minX, double minY, double minZ,
            double maxX, double maxY, double maxZ,
            double expand,
            Consumer<T> consumer
        ) {
            Objects.requireNonNull(consumer, "consumer");
            double loX = minX - expand;
            double loY = minY - expand;
            double loZ = minZ - expand;
            double hiX = maxX + expand;
            double hiY = maxY + expand;
            double hiZ = maxZ + expand;
            if (!(loX <= hiX && loY <= hiY && loZ <= hiZ)) {
                return 0;
            }
            int minSx = blockToSectionCoord(loX);
            int minSy = blockToSectionCoord(loY);
            int minSz = blockToSectionCoord(loZ);
            int maxSx = blockToSectionCoord(hiX);
            int maxSy = blockToSectionCoord(hiY);
            int maxSz = blockToSectionCoord(hiZ);
            return forEachInSectionRange(minSx, minSy, minSz, maxSx, maxSy, maxSz, consumer);
        }

        /**
         * Visits every stored section intersecting the unexpanded world-space AABB. Visitors must be
         * read-only; mutating this map from inside {@code consumer} throws
         * {@link IllegalStateException}.
         */
        public int forEachInBox(
            double minX, double minY, double minZ,
            double maxX, double maxY, double maxZ,
            Consumer<T> consumer
        ) {
            return forEachInBox(minX, minY, minZ, maxX, maxY, maxZ, 0.0d, consumer);
        }

        /** Returns the number of stored sections. */
        public int size() {
            lock.readLock().lock();
            try {
                return size;
            } finally {
                lock.readLock().unlock();
            }
        }

        /** Returns {@code true} when zero sections are stored. */
        public boolean isEmpty() {
            return size() == 0;
        }

        /** Clears all stored sections while keeping backing arrays allocated. */
        public void clear() {
            lockWrite();
            try {
                if (size > 0) {
                    Arrays.fill(occupied, false);
                    Arrays.fill(values, null);
                    size = 0;
                }
            } finally {
                lock.writeLock().unlock();
            }
        }

        /** Clears all stored sections and trims backing arrays back to {@code initialCapacity}. */
        public void onUnload() {
            lockWrite();
            try {
                allocate(initialCapacity);
            } finally {
                lock.writeLock().unlock();
            }
        }

        private static int mixKey(long k) {
            k ^= k >>> 33;
            k *= 0xFF51AFD7ED558CCDL;
            k ^= k >>> 33;
            k *= 0xC4CEB9FE1A85EC53L;
            return (int) (k ^ (k >>> 33));
        }

        private int findSlot(long key) {
            if (size == 0 || occupied.length == 0) {
                return -1;
            }
            int mask = occupied.length - 1;
            int slot = mixKey(key) & mask;
            while (occupied[slot]) {
                if (keys[slot] == key) {
                    return slot;
                }
                slot = (slot + 1) & mask;
            }
            return -1;
        }

        private Object putLocked(long key, Object value) {
            if ((long) (size + 1) * 8L > (long) occupied.length * 5L) {
                rehashLocked(occupied.length << 1);
            }
            int mask = occupied.length - 1;
            int slot = mixKey(key) & mask;
            while (occupied[slot]) {
                if (keys[slot] == key) {
                    Object prev = values[slot];
                    values[slot] = value;
                    return prev;
                }
                slot = (slot + 1) & mask;
            }
            occupied[slot] = true;
            keys[slot] = key;
            values[slot] = value;
            size++;
            return null;
        }

        private void removeSlotLocked(int slot) {
            int mask = occupied.length - 1;
            int hole = slot;
            int cur = (hole + 1) & mask;
            while (occupied[cur]) {
                int home = mixKey(keys[cur]) & mask;
                if (((cur - hole) & mask) <= ((cur - home) & mask)) {
                    keys[hole] = keys[cur];
                    values[hole] = values[cur];
                    hole = cur;
                }
                cur = (cur + 1) & mask;
            }
            occupied[hole] = false;
            values[hole] = null;
            size--;
        }

        private void rehashLocked(int newCap) {
            if (newCap <= occupied.length) {
                throw new OutOfMemoryError("EntitySectionMap exceeded maximum capacity");
            }
            long[] oldKeys = keys;
            boolean[] oldOcc = occupied;
            Object[] oldVals = values;
            keys = new long[newCap];
            occupied = new boolean[newCap];
            values = new Object[newCap];
            int mask = newCap - 1;
            for (int i = 0; i < oldOcc.length; i++) {
                if (oldOcc[i]) {
                    int slot = mixKey(oldKeys[i]) & mask;
                    while (occupied[slot]) {
                        slot = (slot + 1) & mask;
                    }
                    occupied[slot] = true;
                    keys[slot] = oldKeys[i];
                    values[slot] = oldVals[i];
                }
            }
        }
    }

    private static int nextPowerOfTwo(int value) {
        if (value <= 1) {
            return 1;
        }
        int highest = Integer.highestOneBit(value - 1);
        int next = highest << 1;
        return next > 0 ? next : (1 << 30);
    }
}