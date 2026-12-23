package com.marrow.hostcore;

import com.marrow.hostcore.VesselServerAccel.EntitySectionBucket;
import com.marrow.hostcore.VesselServerAccel.FluidTickTracker;
import com.marrow.hostcore.VesselServerAccel.GoalCooldownTable;
import com.marrow.hostcore.VesselServerAccel.HopperSleepCache;
import com.marrow.hostcore.VesselServerAccel.RecipeLookupCache;
import com.marrow.hostcore.VesselServerAccel.ServerAccelStats;
import com.marrow.hostcore.VesselServerAccel.ServerTickBridge;
import java.util.Optional;
import java.util.Arrays;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

/**
 * Pure Java 8 standalone {@code -ea} verification suite for {@link VesselServerAccel}.
 */
public final class VesselServerAccelTest {
    private static int passed;
    private static int failed;

    private VesselServerAccelTest() {
    }

    /** Entry point; exits {@code 0} when all checks pass and {@code 1} otherwise. */
    public static void main(String[] args) throws Exception {
        testHopperSleepHitAndFieldWakeups();
        testHopperRedstoneLockAndUnlock();
        testHopperInvalidationEventsAndUnloads();
        testHopperMaxSleepTicksAndClockRollback();
        testHopperCapacityEvictionAndExtremeCoords();
        testRecipeCacheHitMissAndNoMatch();
        testRecipeCacheExactKeyRejectsHashCollision();
        testRecipeCacheDefensiveCopySlicesAndUpdate();
        testRecipeCacheCapacityEvictionAndReloads();
        testRecipeCacheInvalidInputsFailOpen();
        testGoalCooldownSkipFireAndInvalidInputs();
        testGoalCooldownSaturatingLongMaxValue();
        testGoalCooldownRemoveUnloadAndEviction();
        testEntitySectionBucketCrudAndGeneration();
        testEntitySectionBucketGrowthShrinkAndCopy();
        testEntitySectionBucketUnloadsEvictionAndPickupEpoch();
        testFluidTickTrackerActiveQuietAndFailOpen();
        testFluidTickTrackerBlockBoundaryUnloadsAndEviction();
        testFacadeIntegrationLifecycleAndStats();
        testFacadeDisableReenableAndShutdown();
        testConstructorValidation();
        testConcurrentSmoke();
        testServerTickBridgeBindingAndFailOpen();
        testServerTickBridgeRecipeCloseAndManagerInvalidation();
        testRecipeUpdateInvalidatesThreadLocalSlot();
        testRecipeEvictionInvalidatesThreadLocalSlot();
        testServerTickBridgeEntitySectionManagerTicking();
        testServerTickBridgeEntitySectionManagerConcurrentReservation();
        testServerTickBridgeDisableKeepsLiveReservationAndOrdersCompletions();

        System.out.println("[VesselServerAccelTest] passed=" + passed + " failed=" + failed);
        if (failed != 0) {
            System.exit(1);
        }
    }

    private static void testHopperSleepHitAndFieldWakeups() {
        HopperSleepCache cache = new HopperSleepCache();
        checkEq(HopperSleepCache.DEFAULT_MAX_SLEEP_TICKS, cache.maxSleepTicks(), "default maxSleepTicks=80");
        checkEq(80, cache.maxSleepTicks(), "default maxSleepTicks literal 80");
        checkEq(0, cache.size(), "initial hopper cache empty");

        // Unknown hopper fails open.
        check(!cache.canSkipHopperTick(0, 10, 64, 10, 1L, 2L, 3L, 5, false, 100L), "unknown hopper fails open");

        // Non-no-op transfer does not arm sleep.
        cache.recordHopperTick(0, 10, 64, 10, 1L, 2L, 3L, 5, false, false, 100L);
        checkEq(0, cache.size(), "non-no-op does not insert");
        check(!cache.canSkipHopperTick(0, 10, 64, 10, 1L, 2L, 3L, 5, false, 101L), "non-no-op fails open");

        // Full no-op arms sleep.
        cache.recordHopperTick(0, 10, 64, 10, 1L, 2L, 3L, 5, false, true, 100L);
        checkEq(1, cache.size(), "no-op inserts hopper");
        check(cache.canSkipHopperTick(0, 10, 64, 10, 1L, 2L, 3L, 5, false, 100L), "same tick skip");
        check(cache.canSkipHopperTick(0, 10, 64, 10, 1L, 2L, 3L, 5, false, 105L), "later tick skip");

        // Source rev change wakes up and clears entry (no ABA false hit).
        check(!cache.canSkipHopperTick(0, 10, 64, 10, 2L, 2L, 3L, 5, false, 106L), "src rev change wakes");
        check(!cache.canSkipHopperTick(0, 10, 64, 10, 1L, 2L, 3L, 5, false, 107L), "src rev ABA rejected");

        // Dest rev change wakes up and clears entry.
        cache.recordHopperTick(0, 10, 64, 10, 1L, 2L, 3L, 5, false, true, 110L);
        check(!cache.canSkipHopperTick(0, 10, 64, 10, 1L, 9L, 3L, 5, false, 111L), "dst rev change wakes");
        check(!cache.canSkipHopperTick(0, 10, 64, 10, 1L, 2L, 3L, 5, false, 112L), "dst rev ABA rejected");

        // Entity epoch change wakes up.
        cache.recordHopperTick(0, 10, 64, 10, 1L, 2L, 3L, 5, false, true, 120L);
        check(!cache.canSkipHopperTick(0, 10, 64, 10, 1L, 2L, 4L, 5, false, 121L), "entity epoch change wakes");
        check(!cache.canSkipHopperTick(0, 10, 64, 10, 1L, 2L, 3L, 5, false, 122L), "entity epoch ABA rejected");

        // Block state change wakes up.
        cache.recordHopperTick(0, 10, 64, 10, 1L, 2L, 3L, 5, false, true, 130L);
        check(!cache.canSkipHopperTick(0, 10, 64, 10, 1L, 2L, 3L, 6, false, 131L), "block state change wakes");
        check(!cache.canSkipHopperTick(0, 10, 64, 10, 1L, 2L, 3L, 5, false, 132L), "block state ABA rejected");

        // Non-no-op transfer clears an already sleeping hopper.
        cache.recordHopperTick(0, 10, 64, 10, 1L, 2L, 3L, 5, false, true, 140L);
        cache.recordHopperTick(0, 10, 64, 10, 1L, 2L, 3L, 5, false, false, 141L);
        checkEq(0, cache.size(), "dirty tick removes sleeping entry");
        check(!cache.canSkipHopperTick(0, 10, 64, 10, 1L, 2L, 3L, 5, false, 142L), "dirty hopper fails open");

        // Zero entityEpoch is valid when calling HopperSleepCache directly.
        cache.recordHopperTick(0, 1, 2, 3, 0L, 0L, 0L, 0, false, true, 0L);
        check(cache.canSkipHopperTick(0, 1, 2, 3, 0L, 0L, 0L, 0, false, 1L), "zero epoch direct skip");
    }

    private static void testHopperRedstoneLockAndUnlock() {
        HopperSleepCache cache = new HopperSleepCache();
        // Locked hopper sleeps while remaining locked.
        cache.recordHopperTick(0, 5, 60, 5, 10L, 20L, 30L, 1, true, true, 50L);
        check(cache.canSkipHopperTick(0, 5, 60, 5, 10L, 20L, 30L, 1, true, 55L), "locked hopper sleeps");

        // Unlocking immediately wakes the hopper and removes entry.
        check(!cache.canSkipHopperTick(0, 5, 60, 5, 10L, 20L, 30L, 1, false, 56L), "redstone unlock wakes");
        check(!cache.canSkipHopperTick(0, 5, 60, 5, 10L, 20L, 30L, 1, true, 57L), "re-lock after unlock fails open");

        // Transitioning unlocked -> locked also wakes.
        cache.recordHopperTick(0, 5, 60, 5, 10L, 20L, 30L, 1, false, true, 60L);
        check(!cache.canSkipHopperTick(0, 5, 60, 5, 10L, 20L, 30L, 1, true, 61L), "unlocked->locked wakes");

        // Explicit redstone change signal invalidates.
        cache.recordHopperTick(0, 5, 60, 5, 10L, 20L, 30L, 1, true, true, 70L);
        check(cache.onRedstoneChanged(0, 5, 60, 5), "onRedstoneChanged reports removal");
        check(!cache.canSkipHopperTick(0, 5, 60, 5, 10L, 20L, 30L, 1, true, 71L), "woken by onRedstoneChanged");
    }

    private static void testHopperInvalidationEventsAndUnloads() {
        HopperSleepCache cache = new HopperSleepCache();
        int[][] cross = {
            {0, 0, 0}, {1, 0, 0}, {-1, 0, 0}, {0, 1, 0}, {0, -1, 0}, {0, 0, 1}, {0, 0, -1}
        };
        for (int[] d : cross) {
            cache.recordHopperTick(0, 20, 64, 20, 1L, 1L, 1L, 1, false, true, 10L);
            cache.recordHopperTick(1, 20, 64, 20, 1L, 1L, 1L, 1, false, true, 10L);
            checkEq(1, cache.onInventoryChanged(0, 20 + d[0], 64 + d[1], 20 + d[2]), "inv change wakes cardinal");
            check(!cache.canSkipHopperTick(0, 20, 64, 20, 1L, 1L, 1L, 1, false, 11L), "hopper awake after inv");
            check(cache.canSkipHopperTick(1, 20, 64, 20, 1L, 1L, 1L, 1, false, 11L), "other dim stays asleep");
        }
        for (int[] d : cross) {
            cache.recordHopperTick(0, 20, 64, 20, 1L, 1L, 1L, 1, false, true, 10L);
            checkEq(1, cache.onBlockChanged(0, 20 + d[0], 64 + d[1], 20 + d[2]), "block change wakes cardinal");
            check(!cache.canSkipHopperTick(0, 20, 64, 20, 1L, 1L, 1L, 1, false, 11L), "hopper awake after block");
        }

        // Diagonal inventory/block change does not wake hopper.
        cache.recordHopperTick(0, 20, 64, 20, 1L, 1L, 1L, 1, false, true, 10L);
        checkEq(0, cache.onInventoryChanged(0, 21, 65, 20), "diagonal inv change ignored");
        checkEq(0, cache.onBlockChanged(0, 19, 64, 21), "diagonal block change ignored");
        check(cache.canSkipHopperTick(0, 20, 64, 20, 1L, 1L, 1L, 1, false, 11L), "still asleep after diagonal");

        // Item entity movement wakes hopper in pickup box [x-1..x+1, y-2..y, z-1..z+1].
        checkEq(0, cache.onItemEntityMoved(0, 20, 63, 20), "item below hopper ignored");
        checkEq(0, cache.onItemEntityMoved(0, 20, 67, 20), "item 3 blocks above ignored");
        checkEq(0, cache.onItemEntityMoved(0, 22, 65, 20), "item 2 blocks away X ignored");
        check(cache.canSkipHopperTick(0, 20, 64, 20, 1L, 1L, 1L, 1, false, 12L), "still asleep after far item");

        checkEq(1, cache.onItemEntityMoved(0, 20, 65, 20), "item directly above wakes");
        cache.recordHopperTick(0, 20, 64, 20, 1L, 1L, 1L, 1, false, true, 10L);
        checkEq(1, cache.onItemEntityMoved(0, 21, 66, 19), "item corner 2 above wakes");
        cache.recordHopperTick(0, 20, 64, 20, 1L, 1L, 1L, 1, false, true, 10L);
        checkEq(1, cache.onItemEntityMoved(0, 20.1, 64.9, 20.9), "double coord item wakes");

        // Test > 27 entries branch of onItemEntityMoved.
        cache.clear();
        for (int i = 0; i < 40; i++) {
            cache.recordHopperTick(0, 100 + i * 5, 64, 100, 1L, 1L, 1L, 1, false, true, 10L);
        }
        checkEq(1, cache.onItemEntityMoved(0, 100, 65, 100), "large-table item move wakes target");
        check(!cache.canSkipHopperTick(0, 100, 64, 100, 1L, 1L, 1L, 1, false, 11L), "target awake");
        check(cache.canSkipHopperTick(0, 105, 64, 100, 1L, 1L, 1L, 1, false, 11L), "neighbor 5 away asleep");

        // Non-finite double item coord fails open on whole dimension only.
        cache.recordHopperTick(2, 100, 64, 100, 1L, 1L, 1L, 1, false, true, 10L);
        check(cache.onItemEntityMoved(0, Double.NaN, 64.0, 100.0) > 0, "NaN invalidates dim 0");
        check(!cache.canSkipHopperTick(0, 105, 64, 100, 1L, 1L, 1L, 1, false, 12L), "dim 0 cleared on NaN");
        check(cache.canSkipHopperTick(2, 100, 64, 100, 1L, 1L, 1L, 1, false, 12L), "dim 2 preserved on NaN");

        // Section-based item move across vertical section boundary (y=15 -> sy=0, item in sy=1).
        cache.clear();
        cache.recordHopperTick(0, 5, 15, 5, 1L, 1L, 1L, 1, false, true, 10L);
        cache.recordHopperTick(0, 5, 10, 5, 1L, 1L, 1L, 1, false, true, 10L);
        checkEq(1, cache.onItemEntityMovedSection(0, 0, 1, 0), "section item move wakes y=15");
        check(!cache.canSkipHopperTick(0, 5, 15, 5, 1L, 1L, 1L, 1, false, 11L), "y=15 woken");
        check(cache.canSkipHopperTick(0, 5, 10, 5, 1L, 1L, 1L, 1, false, 11L), "y=10 untouched");

        // Chunk unload wakes inside chunk AND cardinally adjacent border hopper (15, 64, 0) for chunk (1, 0).
        cache.clear();
        cache.recordHopperTick(0, 16, 64, 0, 1L, 1L, 1L, 1, false, true, 10L); // in (1, 0)
        cache.recordHopperTick(0, 31, 64, 15, 1L, 1L, 1L, 1, false, true, 10L); // in (1, 0)
        cache.recordHopperTick(0, 15, 64, 5, 1L, 1L, 1L, 1, false, true, 10L); // cardinal border in (0, 0)
        cache.recordHopperTick(0, 0, 64, 0, 1L, 1L, 1L, 1, false, true, 10L); // far in (0, 0)
        cache.recordHopperTick(0, 15, 64, -1, 1L, 1L, 1L, 1, false, true, 10L); // diagonal corner in (0, -1)
        cache.recordHopperTick(1, 16, 64, 0, 1L, 1L, 1L, 1, false, true, 10L); // other dim
        checkEq(3, cache.onChunkUnload(0, 1, 0), "chunk unload clears 2 inside + 1 cardinal border");
        check(!cache.canSkipHopperTick(0, 16, 64, 0, 1L, 1L, 1L, 1, false, 11L), "inside chunk woken");
        check(!cache.canSkipHopperTick(0, 15, 64, 5, 1L, 1L, 1L, 1, false, 11L), "border hopper woken");
        check(cache.canSkipHopperTick(0, 0, 64, 0, 1L, 1L, 1L, 1, false, 11L), "far hopper stays asleep");
        check(cache.canSkipHopperTick(0, 15, 64, -1, 1L, 1L, 1L, 1, false, 11L), "diagonal hopper stays asleep");
        check(cache.canSkipHopperTick(1, 16, 64, 0, 1L, 1L, 1L, 1, false, 11L), "other dim stays asleep");

        // World unload per-dim and all-dims.
        checkEq(2, cache.onWorldUnload(0), "world unload dim 0 clears 2");
        check(cache.canSkipHopperTick(1, 16, 64, 0, 1L, 1L, 1L, 1, false, 12L), "dim 1 stays asleep");
        cache.onWorldUnload();
        checkEq(0, cache.size(), "world unload all clears remaining");
        check(!cache.canSkipHopperTick(1, 16, 64, 0, 1L, 1L, 1L, 1, false, 13L), "dim 1 awake after unload all");
    }

    private static void testHopperMaxSleepTicksAndClockRollback() {
        HopperSleepCache cache = new HopperSleepCache(16, 80);
        cache.recordHopperTick(0, 0, 64, 0, 1L, 1L, 1L, 1, false, true, 100L);
        check(cache.canSkipHopperTick(0, 0, 64, 0, 1L, 1L, 1L, 1, false, 100L), "elapsed 0 skips");
        check(cache.canSkipHopperTick(0, 0, 64, 0, 1L, 1L, 1L, 1, false, 179L), "elapsed 79 skips");
        check(!cache.canSkipHopperTick(0, 0, 64, 0, 1L, 1L, 1L, 1, false, 180L), "elapsed 80 wakes");
        checkEq(0, cache.size(), "expired entry removed");
        check(!cache.canSkipHopperTick(0, 0, 64, 0, 1L, 1L, 1L, 1, false, 150L), "removed entry stays awake");

        // Clock rollback fails open and removes entry.
        cache.recordHopperTick(0, 0, 64, 0, 1L, 1L, 1L, 1, false, true, 200L);
        check(!cache.canSkipHopperTick(0, 0, 64, 0, 1L, 1L, 1L, 1, false, 199L), "rollback wakes");
        checkEq(0, cache.size(), "rollback removed entry");

        // Clock rollback inside [start, start + maxSleepTicks) after a later hit also wakes and removes,
        // while normal forward hits preserve the original sleepStartTick for elapsed-time checks.
        cache.recordHopperTick(0, 0, 64, 0, 1L, 1L, 1L, 1, false, true, 100L);
        check(cache.canSkipHopperTick(0, 0, 64, 0, 1L, 1L, 1L, 1, false, 170L), "hit at 170 skips");
        check(!cache.canSkipHopperTick(0, 0, 64, 0, 1L, 1L, 1L, 1, false, 110L),
            "mid-window rollback 170 -> 110 wakes hopper");
        checkEq(0, cache.size(), "mid-window rollback removed entry");
        check(!cache.canSkipHopperTick(0, 0, 64, 0, 1L, 1L, 1L, 1, false, 171L),
            "removed hopper stays awake after rollback");

        cache.recordHopperTick(0, 0, 64, 0, 1L, 1L, 1L, 1, false, true, 100L);
        check(cache.canSkipHopperTick(0, 0, 64, 0, 1L, 1L, 1L, 1, false, 170L), "forward hit at 170");
        check(cache.canSkipHopperTick(0, 0, 64, 0, 1L, 1L, 1L, 1, false, 179L), "elapsed 79 still skips");
        check(!cache.canSkipHopperTick(0, 0, 64, 0, 1L, 1L, 1L, 1, false, 180L),
            "sleepStartTick stayed 100 (elapsed 80 wakes despite hit at 170)");

        // Wrap from Long.MAX_VALUE to Long.MIN_VALUE expires immediately.
        cache.recordHopperTick(0, 0, 64, 0, 1L, 1L, 1L, 1, false, true, Long.MAX_VALUE - 5L);
        check(cache.canSkipHopperTick(0, 0, 64, 0, 1L, 1L, 1L, 1, false, Long.MAX_VALUE - 1L), "near-max skips");
        check(!cache.canSkipHopperTick(0, 0, 64, 0, 1L, 1L, 1L, 1, false, Long.MIN_VALUE), "wrap wakes hopper");
        checkEq(0, cache.size(), "wrap removed hopper entry");

        // Signed subtraction overflow guard.
        cache.recordHopperTick(0, 0, 64, 0, 1L, 1L, 1L, 1, false, true, Long.MIN_VALUE);
        check(!cache.canSkipHopperTick(0, 0, 64, 0, 1L, 1L, 1L, 1, false, Long.MAX_VALUE), "tick diff overflow wakes");

        // maxSleepTicks == 0 never sleeps.
        HopperSleepCache zero = new HopperSleepCache(16, 0);
        zero.recordHopperTick(0, 0, 0, 0, 1L, 1L, 1L, 1, false, true, 10L);
        checkEq(0, zero.size(), "maxSleepTicks=0 never inserts");
        check(!zero.canSkipHopperTick(0, 0, 0, 0, 1L, 1L, 1L, 1, false, 10L), "maxSleepTicks=0 fails open");
    }

    private static void testHopperCapacityEvictionAndExtremeCoords() {
        HopperSleepCache cache = new HopperSleepCache(3, 80);
        cache.recordHopperTick(0, 1, 0, 0, 1L, 1L, 1L, 1, false, true, 10L);
        cache.recordHopperTick(0, 2, 0, 0, 1L, 1L, 1L, 1, false, true, 10L);
        cache.recordHopperTick(0, 3, 0, 0, 1L, 1L, 1L, 1, false, true, 10L);
        // Touch (1, 0, 0) so (2, 0, 0) is LRU.
        check(cache.canSkipHopperTick(0, 1, 0, 0, 1L, 1L, 1L, 1, false, 11L), "touch A");
        cache.recordHopperTick(0, 4, 0, 0, 1L, 1L, 1L, 1, false, true, 10L);
        checkEq(3, cache.size(), "size capped at 3");
        checkEq(1L, cache.evictions(), "1 eviction recorded");
        check(!cache.canSkipHopperTick(0, 2, 0, 0, 1L, 1L, 1L, 1, false, 12L), "LRU B evicted (fail open)");
        check(cache.canSkipHopperTick(0, 1, 0, 0, 1L, 1L, 1L, 1, false, 12L), "A retained");
        check(cache.canSkipHopperTick(0, 3, 0, 0, 1L, 1L, 1L, 1, false, 12L), "C retained");
        check(cache.canSkipHopperTick(0, 4, 0, 0, 1L, 1L, 1L, 1, false, 12L), "D retained");

        // Capacity 1 edge case.
        HopperSleepCache one = new HopperSleepCache(1, 80);
        one.recordHopperTick(Integer.MIN_VALUE, Integer.MIN_VALUE, -64, Integer.MAX_VALUE, 1L, 2L, 3L, 4, false, true, 0L);
        checkEq(0, one.onBlockChanged(Integer.MIN_VALUE, Integer.MAX_VALUE, 0, Integer.MIN_VALUE), "extreme block change no overflow");
        check(one.canSkipHopperTick(Integer.MIN_VALUE, Integer.MIN_VALUE, -64, Integer.MAX_VALUE, 1L, 2L, 3L, 4, false, 1L), "extreme coord skip");
        checkEq(1, one.onItemEntityMoved(Integer.MIN_VALUE, Integer.MIN_VALUE, -63, Integer.MAX_VALUE), "extreme item move no overflow");
        checkEq(0, one.size(), "extreme coord removed");
    }

    private static void testRecipeCacheHitMissAndNoMatch() {
        RecipeLookupCache cache = new RecipeLookupCache();
        checkEq(4096, cache.capacity(), "default recipe capacity=4096");
        long[] sticks = {101L, 101L};
        long hSticks = RecipeLookupCache.hashIngredients(sticks);
        Object stickRecipe = new Object();

        check(cache.get(1, 1, 2, hSticks, sticks, 2) == null, "miss returns null");
        checkEq(1L, cache.misses(), "1 miss");
        check(cache.put(1, 1, 2, hSticks, sticks, 2, stickRecipe), "put succeeds");
        check(cache.get(1, 1, 2, hSticks, sticks, 2) == stickRecipe, "hit returns exact ref");
        checkEq(1L, cache.hits(), "1 hit");

        // NO_MATCH via null and via explicit NO_MATCH sentinel.
        long[] dirt = {555L, 555L, 555L};
        long hDirt = RecipeLookupCache.hashIngredients(dirt);
        check(cache.put(1, 3, 1, hDirt, dirt, 3, null), "put null stores NO_MATCH");
        check(cache.get(1, 3, 1, hDirt, dirt, 3) == RecipeLookupCache.NO_MATCH, "null maps to NO_MATCH");
        checkEq(2L, cache.hits(), "NO_MATCH counts as hit");

        long[] sand = {777L};
        long hSand = RecipeLookupCache.hashIngredients(sand);
        check(cache.put(2, 1, 1, hSand, sand, 1, RecipeLookupCache.NO_MATCH), "put explicit NO_MATCH");
        check(cache.get(2, 1, 1, hSand, sand, 1) == RecipeLookupCache.NO_MATCH, "explicit NO_MATCH hit");
    }

    private static void testRecipeCacheExactKeyRejectsHashCollision() {
        RecipeLookupCache cache = new RecipeLookupCache(16);
        long collidedHash = 0xDEADBEEFCAFEBABEL;
        long[] keyA = {10L, 20L, 30L, 40L};
        long[] keyB = {10L, 20L, 31L, 40L};
        long[] keyC = {10L, 20L, 30L, 41L};
        Object recipeA = new Object();
        Object recipeB = new Object();

        check(cache.put(1, 2, 2, collidedHash, keyA, 4, recipeA), "put keyA");
        check(cache.get(1, 2, 2, collidedHash, keyB, 4) == null, "colliding keyB rejected (miss)");
        check(cache.put(1, 2, 2, collidedHash, keyB, 4, recipeB), "put keyB");
        checkEq(2, cache.size(), "both colliding keys coexist");
        check(cache.get(1, 2, 2, collidedHash, keyA, 4) == recipeA, "keyA exact hit");
        check(cache.get(1, 2, 2, collidedHash, keyB, 4) == recipeB, "keyB exact hit");
        check(cache.get(1, 2, 2, collidedHash, keyC, 4) == null, "keyC misses");

        // Differing metadata fields with same hash do not collide.
        check(cache.get(2, 2, 2, collidedHash, keyA, 4) == null, "different recipeTypeId misses");
        check(cache.get(1, 4, 1, collidedHash, keyA, 4) == null, "different width/height misses");
        check(cache.get(1, 2, 2, collidedHash, keyA, 3) == null, "different exactKeyLen misses");
    }

    private static void testRecipeCacheDefensiveCopySlicesAndUpdate() {
        RecipeLookupCache cache = new RecipeLookupCache(16);
        long[] scratch = {999L, 11L, 22L, 33L, 888L};
        long h = RecipeLookupCache.hashIngredients(scratch, 1, 3);
        Object r1 = new Object();
        Object r2 = new Object();

        check(cache.put(1, 3, 1, h, scratch, 1, 3, r1), "put slice");
        // Mutate caller's scratch array in place.
        scratch[2] = 9999L;
        check(cache.get(1, 3, 1, h, scratch, 1, 3) == null, "mutated scratch does not match");
        long[] original = {11L, 22L, 33L};
        check(cache.get(1, 3, 1, h, original, 0, 3) == r1, "original key still hits after scratch mutation");

        // Update existing entry in place.
        check(cache.put(1, 3, 1, h, original, 3, r2), "update existing");
        checkEq(1, cache.size(), "update keeps size=1");
        checkEq(0L, cache.evictions(), "update causes 0 evictions");
        check(cache.get(1, 3, 1, h, original, 3) == r2, "updated value returned");

        // Zero-length key with null or empty array.
        long hEmpty = RecipeLookupCache.hashIngredients(null);
        Object rEmpty = new Object();
        check(cache.put(3, 0, 0, hEmpty, null, 0, 0, rEmpty), "put empty key with null array");
        check(cache.get(3, 0, 0, hEmpty, new long[0], 0, 0) == rEmpty, "get empty key with empty array");
    }

    private static void testRecipeCacheCapacityEvictionAndReloads() {
        RecipeLookupCache cache = new RecipeLookupCache(4);
        Object[] recipes = new Object[5];
        long[][] keys = new long[5][];
        for (int i = 0; i < 5; i++) {
            recipes[i] = new Object();
            keys[i] = new long[] {i + 1L};
        }
        for (int i = 0; i < 4; i++) {
            cache.put(1, 1, 1, i + 1L, keys[i], 1, recipes[i]);
        }
        // Touch 0 so 1 becomes LRU.
        check(cache.get(1, 1, 1, 1L, keys[0], 1) == recipes[0], "touch 0");
        checkEq(0L, cache.reloadGeneration(), "initial reloadGeneration is 0 before eviction");
        cache.put(1, 1, 1, 5L, keys[4], 1, recipes[4]);
        checkEq(4, cache.size(), "size capped at 4");
        checkEq(1L, cache.evictions(), "1 eviction");
        check(cache.get(1, 1, 1, 2L, keys[1], 1) == null, "LRU 1 evicted");
        check(cache.get(1, 1, 1, 1L, keys[0], 1) == recipes[0], "0 retained");
        check(cache.get(1, 1, 1, 5L, keys[4], 1) == recipes[4], "4 retained");

        long g0 = cache.reloadGeneration();
        checkEq(1L, g0, "eviction increments reloadGeneration");
        cache.onResourceReload();
        checkEq(g0 + 1L, cache.reloadGeneration(), "onResourceReload increments reloadGeneration");
        checkEq(0, cache.size(), "onResourceReload clears");
        check(cache.get(1, 1, 1, 1L, keys[0], 1) == null, "0 gone after resource reload");

        // Stale putIfGeneration from before reload is rejected (both recipe and NO_MATCH).
        check(!cache.putIfGeneration(1, 1, 1, 1L, keys[0], 1, recipes[0], g0),
            "stale putIfGeneration rejected after onResourceReload");
        check(!cache.putIfGeneration(1, 1, 1, 2L, keys[1], 0, 1, null, g0),
            "stale NO_MATCH putIfGeneration rejected after onResourceReload");
        checkEq(0, cache.size(), "rejected stale puts leave cache empty");

        // Matching generation succeeds.
        long g1 = cache.reloadGeneration();
        check(cache.putIfGeneration(1, 1, 1, 1L, keys[0], 1, recipes[0], g1),
            "matching putIfGeneration succeeds");
        check(cache.get(1, 1, 1, 1L, keys[0], 1) == recipes[0], "putIfGeneration value cached");

        cache.onDatapackReload();
        checkEq(g1 + 1L, cache.reloadGeneration(), "onDatapackReload increments reloadGeneration");
        checkEq(0, cache.size(), "onDatapackReload clears");
        check(!cache.putIfGeneration(1, 1, 1, 1L, keys[0], 1, recipes[0], g1),
            "stale putIfGeneration rejected after onDatapackReload");

        long g2 = cache.reloadGeneration();
        cache.put(1, 1, 1, 1L, keys[0], 1, recipes[0]);
        cache.clear();
        checkEq(g2 + 1L, cache.reloadGeneration(), "clear increments reloadGeneration");
        checkEq(0, cache.size(), "clear empties");
        check(!cache.putIfGeneration(1, 1, 1, 1L, keys[0], 1, recipes[0], g2),
            "stale putIfGeneration rejected after clear");
    }

    private static void testRecipeCacheInvalidInputsFailOpen() {
        RecipeLookupCache cache = new RecipeLookupCache(8);
        long[] key = {1L, 2L};
        check(!cache.put(1, -1, 1, 1L, key, 2, new Object()), "negative width rejected");
        check(!cache.put(1, 1, -1, 1L, key, 2, new Object()), "negative height rejected");
        check(!cache.put(1, 1, 1, 1L, key, -1, new Object()), "negative len rejected");
        check(!cache.put(1, 1, 1, 1L, null, 0, 1, new Object()), "null key with len>0 rejected");
        check(!cache.put(1, 1, 1, 1L, key, -1, 1, new Object()), "negative offset rejected");
        check(!cache.put(1, 1, 1, 1L, key, 1, 2, new Object()), "oob slice rejected");
        checkEq(0, cache.size(), "no invalid entry inserted");
        check(cache.get(1, 1, 1, 1L, key, 1, 2) == null, "oob get fails open to null");
        check(cache.get(1, 1, 1, 1L, null, 0, 1) == null, "null get fails open to null");
    }

    private static void testGoalCooldownSkipFireAndInvalidInputs() {
        GoalCooldownTable table = new GoalCooldownTable();
        checkEq(16384, table.capacity(), "default goal capacity=16384");
        check(table.shouldRunGoal(42, 7, 100L), "unknown goal runs");

        check(table.setCooldown(42, 7, 100L, 20L), "setCooldown 20");
        checkEq(120L, table.nextEligibleTick(42, 7), "nextEligibleTick=120");
        check(!table.shouldRunGoal(42, 7, 100L), "skip at 100");
        check(!table.shouldRunGoal(42, 7, 119L), "skip at 119");
        // Different goal on same entity is independent.
        check(table.shouldRunGoal(42, 8, 110L), "other goal runs");
        check(table.shouldRunGoal(42, 7, 120L), "runs at 120");
        checkEq(0, table.size(), "expired entry removed on run");

        // Negative cooldown rejected and clears any prior entry.
        check(table.setCooldown(42, 7, 100L, 50L), "arm 50");
        check(!table.setCooldown(42, 7, 100L, -1L), "negative cooldown rejected");
        checkEq(GoalCooldownTable.NO_COOLDOWN, table.nextEligibleTick(42, 7), "prior entry cleared on negative");
        check(table.shouldRunGoal(42, 7, 101L), "runs after negative cooldown rejected");

        // Zero cooldown clears prior entry and returns true.
        check(table.setCooldown(42, 7, 100L, 50L), "arm 50 again");
        check(table.setCooldown(42, 7, 100L, 0L), "zero cooldown accepted");
        check(table.shouldRunGoal(42, 7, 100L), "runs immediately after zero cooldown");

        // tryStartGoal check-and-arm.
        check(table.tryStartGoal(99, 1, 500L, 10L), "tryStartGoal fires first");
        check(!table.tryStartGoal(99, 1, 505L, 10L), "tryStartGoal skips during cooldown");
        check(table.tryStartGoal(99, 1, 510L, 10L), "tryStartGoal fires at expiry");
        checkEq(520L, table.nextEligibleTick(99, 1), "tryStartGoal re-armed to 520");
    }

    private static void testGoalCooldownSaturatingLongMaxValue() {
        checkEq(Long.MAX_VALUE, GoalCooldownTable.saturatingAddTick(Long.MAX_VALUE - 5L, 100L), "saturate add");
        checkEq(Long.MAX_VALUE, GoalCooldownTable.saturatingAddTick(Long.MAX_VALUE, Long.MAX_VALUE), "saturate max+max");
        checkEq(Long.MAX_VALUE - 1L, GoalCooldownTable.saturatingAddTick(-1L, Long.MAX_VALUE), "neg + max");
        boolean threw = false;
        try {
            GoalCooldownTable.saturatingAddTick(10L, -5L);
        } catch (IllegalArgumentException expected) {
            threw = true;
        }
        check(threw, "saturatingAddTick rejects negative delta");

        GoalCooldownTable table = new GoalCooldownTable(16);
        check(table.setCooldown(1, 2, Long.MAX_VALUE - 5L, 100L), "near-max saturates instead of wrapping");
        checkEq(Long.MAX_VALUE, table.nextEligibleTick(1, 2), "stored Long.MAX_VALUE");
        check(!table.shouldRunGoal(1, 2, Long.MAX_VALUE - 1L), "still sleeping before Long.MAX_VALUE");
        check(table.shouldRunGoal(1, 2, Long.MAX_VALUE), "eligible at Long.MAX_VALUE");

        // At Long.MAX_VALUE itself, arming fails open so the goal never stalls forever.
        check(!table.setCooldown(1, 2, Long.MAX_VALUE, 10L), "arming at Long.MAX_VALUE rejected");
        check(table.shouldRunGoal(1, 2, Long.MAX_VALUE), "remains eligible at Long.MAX_VALUE");

        // Extreme negative currentTick + Long.MAX_VALUE cooldown.
        check(table.setCooldown(1, 3, -100L, Long.MAX_VALUE), "negative tick + max cooldown");
        checkEq(Long.MAX_VALUE - 100L, table.nextEligibleTick(1, 3), "exact non-overflow sum");

        // Clock wrap from Long.MAX_VALUE - 1 to Long.MIN_VALUE expires and runs in shouldRunGoal & tryStartGoal.
        check(table.setCooldown(2, 1, Long.MAX_VALUE - 1L, 2L), "arm near Long.MAX_VALUE");
        checkEq(Long.MAX_VALUE, table.nextEligibleTick(2, 1), "saturated to Long.MAX_VALUE");
        check(table.shouldRunGoal(2, 1, Long.MIN_VALUE), "shouldRunGoal wraps to Long.MIN_VALUE and runs");
        checkEq(GoalCooldownTable.NO_COOLDOWN, table.nextEligibleTick(2, 1), "wrapped entry removed");

        check(table.setCooldown(2, 2, Long.MAX_VALUE - 1L, 2L), "arm near Long.MAX_VALUE for tryStartGoal");
        check(table.tryStartGoal(2, 2, Long.MIN_VALUE, 5L), "tryStartGoal wraps to Long.MIN_VALUE and runs");
        checkEq(Long.MIN_VALUE + 5L, table.nextEligibleTick(2, 2), "tryStartGoal re-armed at Long.MIN_VALUE + 5");

        // Mid-cooldown clock rollback after a forward observation also expires and runs.
        check(table.setCooldown(3, 1, 100L, 50L), "arm 100..150");
        check(!table.shouldRunGoal(3, 1, 120L), "skip at 120 updates lastObservedTick");
        check(table.shouldRunGoal(3, 1, 110L), "rollback 120 -> 110 runs");
        check(table.shouldRunGoal(3, 1, 125L), "removed entry stays eligible at 125");

        check(table.setCooldown(3, 2, 100L, 50L), "arm 100..150 for tryStartGoal");
        check(!table.tryStartGoal(3, 2, 120L, 10L), "tryStartGoal skips at 120");
        check(table.tryStartGoal(3, 2, 115L, 10L), "tryStartGoal rollback 120 -> 115 runs");
        checkEq(125L, table.nextEligibleTick(3, 2), "tryStartGoal re-armed to 125");
    }

    private static void testGoalCooldownRemoveUnloadAndEviction() {
        GoalCooldownTable table = new GoalCooldownTable(3);
        table.setCooldown(10, 1, 0L, 100L);
        table.setCooldown(10, 2, 0L, 100L);
        table.setCooldown(20, 1, 0L, 100L);
        checkEq(2, table.onEntityRemoved(10), "removed 2 goals for entity 10");
        check(table.shouldRunGoal(10, 1, 5L), "entity 10 goal 1 runs after removal");
        check(!table.shouldRunGoal(20, 1, 5L), "entity 20 goal 1 unaffected");

        table.onWorldUnload();
        checkEq(0, table.size(), "world unload clears table");
        check(table.shouldRunGoal(20, 1, 6L), "entity 20 runs after unload");

        // LRU eviction fail-open.
        table.setCooldown(1, 1, 0L, 100L);
        table.setCooldown(2, 1, 0L, 100L);
        table.setCooldown(3, 1, 0L, 100L);
        check(!table.shouldRunGoal(1, 1, 5L), "touch (1,1)");
        table.setCooldown(4, 1, 0L, 100L);
        checkEq(3, table.size(), "capped at 3");
        checkEq(1L, table.evictions(), "1 eviction");
        check(table.shouldRunGoal(2, 1, 5L), "evicted (2,1) fails open");
        check(!table.shouldRunGoal(1, 1, 5L), "(1,1) retained");
        check(!table.shouldRunGoal(3, 1, 5L), "(3,1) retained");
        check(!table.shouldRunGoal(4, 1, 5L), "(4,1) retained");
    }

    private static void testEntitySectionBucketCrudAndGeneration() {
        EntitySectionBucket bucket = new EntitySectionBucket();
        checkEq(-1, bucket.sectionEntityCount(0, 0, 4, 0), "unknown section count=-1");
        checkEq(0L, bucket.sectionGeneration(0, 0, 4, 0), "unknown section gen=0");
        check(bucket.hasAnyEntity(0, 0, 4, 0), "unknown section fails open true");

        // Incremental add/remove on an untracked section keeps membership unknown (-1 / hasAnyEntity true)
        // while bumping pickupEpoch so hoppers still wake up.
        check(!bucket.addEntity(0, 0, 4, 0, 99), "add on untracked returns false");
        long epUnknown1 = bucket.pickupEpoch(0, 0, 64, 0);
        check(epUnknown1 != 0L, "add on untracked bumps pickupEpoch");
        checkEq(-1, bucket.sectionEntityCount(0, 0, 4, 0), "untracked add keeps count=-1");
        check(bucket.hasAnyEntity(0, 0, 4, 0), "untracked add keeps hasAnyEntity=true");
        checkEq(-1, bucket.copyEntities(0, 0, 4, 0, new int[4]), "untracked copyEntities returns -1");

        check(!bucket.removeEntity(0, 0, 4, 0, 99), "remove on untracked returns false");
        long epUnknown2 = bucket.pickupEpoch(0, 0, 64, 0);
        check(epUnknown2 != epUnknown1 && epUnknown2 != 0L, "remove on untracked bumps pickupEpoch");
        checkEq(-1, bucket.sectionEntityCount(0, 0, 4, 0), "untracked remove keeps count=-1 (never drops to 0)");
        check(bucket.hasAnyEntity(0, 0, 4, 0), "untracked remove keeps hasAnyEntity=true");

        // Confirming empty via markSectionTracked promotes unknown section to tracked empty (count=0).
        check(bucket.markSectionTracked(0, 0, 4, 0), "markSectionTracked promotes unknown to tracked empty");
        checkEq(0, bucket.sectionEntityCount(0, 0, 4, 0), "promoted empty count=0");
        check(!bucket.hasAnyEntity(0, 0, 4, 0), "promoted empty hasAnyEntity=false");

        check(bucket.addEntity(0, 0, 4, 0, 101), "add 101");
        long g1 = bucket.sectionGeneration(0, 0, 4, 0);
        check(g1 != 0L && g1 != epUnknown2, "gen non-zero and distinct after add");
        checkEq(1, bucket.sectionEntityCount(0, 0, 4, 0), "count=1");
        check(bucket.hasAnyEntity(0, 0, 4, 0), "hasAnyEntity true");

        // Duplicate add is ignored and does not bump generation.
        check(!bucket.addEntity(0, 0, 4, 0, 101), "duplicate add ignored");
        checkEq(1, bucket.sectionEntityCount(0, 0, 4, 0), "count stays 1");
        checkEq(g1, bucket.sectionGeneration(0, 0, 4, 0), "gen unchanged on duplicate add");

        // Remove leaves tracked empty section (count 0, NOT -1) and bumps generation.
        check(bucket.removeEntity(0, 0, 4, 0, 101), "remove 101");
        long g2 = bucket.sectionGeneration(0, 0, 4, 0);
        check(g2 != g1 && g2 != 0L, "gen bumped on remove");
        checkEq(0, bucket.sectionEntityCount(0, 0, 4, 0), "tracked empty count=0");
        check(!bucket.hasAnyEntity(0, 0, 4, 0), "tracked empty hasAnyEntity=false");
        check(!bucket.removeEntity(0, 0, 4, 0, 101), "double remove returns false");

        // Explicit markSectionTracked on brand-new section and already-tracked section.
        check(bucket.markSectionTracked(0, 1, 2, 3), "mark empty section tracked");
        check(!bucket.markSectionTracked(0, 1, 2, 3), "re-mark returns false");
        checkEq(0, bucket.sectionEntityCount(0, 1, 2, 3), "marked empty count=0");
        check(!bucket.hasAnyEntity(0, 1, 2, 3), "marked empty hasAnyEntity=false");

        // Move within same section bumps generation.
        bucket.addEntity(0, 0, 4, 0, 202);
        long g3 = bucket.sectionGeneration(0, 0, 4, 0);
        check(bucket.moveEntity(0, 0, 4, 0, 0, 4, 0, 202), "same-section move");
        long g4 = bucket.sectionGeneration(0, 0, 4, 0);
        check(g4 != g3, "same-section move bumps gen");
        checkEq(1, bucket.sectionEntityCount(0, 0, 4, 0), "count remains 1");

        // Move across tracked sections updates both and bumps both generations.
        bucket.markSectionTracked(0, 0, 5, 0);
        check(bucket.moveEntity(0, 0, 4, 0, 0, 5, 0, 202), "cross-section move");
        checkEq(0, bucket.sectionEntityCount(0, 0, 4, 0), "source tracked empty=0");
        checkEq(1, bucket.sectionEntityCount(0, 0, 5, 0), "dest count=1");
        check(bucket.sectionGeneration(0, 0, 4, 0) != g4, "source gen bumped");
        check(bucket.sectionGeneration(0, 0, 5, 0) != 0L, "dest gen non-zero");

        // Cross-dimension move into untracked section keeps destination unknown (-1) while clearing tracked source.
        check(bucket.moveEntity(0, 0, 5, 0, -1, 0, 5, 0, 202), "cross-dim move to untracked");
        checkEq(0, bucket.sectionEntityCount(0, 0, 5, 0), "old dim empty=0");
        checkEq(-1, bucket.sectionEntityCount(-1, 0, 5, 0), "untracked new dim stays -1");
        check(bucket.hasAnyEntity(-1, 0, 5, 0), "untracked new dim fails open true");

        // Cross-dimension move into tracked section.
        bucket.markSectionTracked(-1, 0, 6, 0);
        bucket.setSectionSnapshot(-1, 0, 5, 0, new int[] { 202, 202 });
        checkEq(1, bucket.sectionEntityCount(-1, 0, 5, 0), "snapshot deduplicates ids");
        check(bucket.moveEntity(-1, 0, 5, 0, -1, 0, 6, 0, 202), "cross-section move to tracked");
        checkEq(0, bucket.sectionEntityCount(-1, 0, 5, 0), "old section empty=0");
        checkEq(1, bucket.sectionEntityCount(-1, 0, 6, 0), "tracked dest count=1");

        // Eviction + add/remove regression with capacity 1: entity 1 in A must never be lost to count=0.
        EntitySectionBucket cap1 = new EntitySectionBucket(1);
        cap1.setSectionSnapshot(0, 0, 0, 0, new int[] { 1 });
        checkEq(1, cap1.sectionEntityCount(0, 0, 0, 0), "cap1 A has entity 1");
        cap1.markSectionTracked(0, 1, 0, 0); // evicts A
        checkEq(-1, cap1.sectionEntityCount(0, 0, 0, 0), "cap1 evicted A is unknown -1");
        cap1.addEntity(0, 0, 0, 0, 2);
        long epA1 = cap1.pickupEpoch(0, 0, 0, 0);
        check(epA1 != 0L, "cap1 add 2 to evicted A bumps pickupEpoch");
        checkEq(-1, cap1.sectionEntityCount(0, 0, 0, 0), "cap1 A stays -1 after add 2");
        cap1.removeEntity(0, 0, 0, 0, 2);
        long epA2 = cap1.pickupEpoch(0, 0, 0, 0);
        check(epA2 != epA1 && epA2 != 0L, "cap1 remove 2 from evicted A bumps pickupEpoch");
        checkEq(-1, cap1.sectionEntityCount(0, 0, 0, 0), "cap1 A stays -1 after remove 2 (entity 1 not lost)");
        check(cap1.hasAnyEntity(0, 0, 0, 0), "cap1 A fails open true after add+remove 2");
        cap1.setSectionSnapshot(0, 0, 0, 0, new int[] { 1 });
        checkEq(1, cap1.sectionEntityCount(0, 0, 0, 0), "cap1 A restored via setSectionSnapshot");
        check(cap1.removeEntity(0, 0, 0, 0, 1), "cap1 remove 1 after snapshot");
        checkEq(0, cap1.sectionEntityCount(0, 0, 0, 0), "cap1 A count=0 after snapshot + remove 1");
        check(!cap1.hasAnyEntity(0, 0, 0, 0), "cap1 A hasAnyEntity=false after confirmed empty");
        cap1.setSectionSnapshot(0, 0, 0, 0, new int[] { 9, 10, 11 }, 1, 2);
        checkEq(2, cap1.sectionEntityCount(0, 0, 0, 0), "snapshot slice sets count=2");
        cap1.setSectionSnapshot(0, 0, 0, 0, null);
        checkEq(0, cap1.sectionEntityCount(0, 0, 0, 0), "null snapshot sets count=0");
    }

    private static void testEntitySectionBucketGrowthShrinkAndCopy() {
        EntitySectionBucket bucket = new EntitySectionBucket(16);
        bucket.markSectionTracked(0, 0, 0, 0);
        for (int i = 0; i < 120; i++) {
            check(bucket.addEntity(0, 0, 0, 0, 1000 + i), "add bulk " + i);
        }
        checkEq(120, bucket.sectionEntityCount(0, 0, 0, 0), "bulk count=120");
        int[] buf = new int[120];
        checkEq(120, bucket.copyEntities(0, 0, 0, 0, buf), "copyEntities returns 120");
        Arrays.sort(buf);
        checkEq(1000, buf[0], "min id 1000");
        checkEq(1119, buf[119], "max id 1119");

        // Partial copy buffer returns total count without throwing.
        int[] small = new int[4];
        checkEq(120, bucket.copyEntities(0, 0, 0, 0, small), "partial copy reports total 120");
        checkEq(-1, bucket.copyEntities(0, 9, 9, 9, small), "unknown copy returns -1");

        // Remove 115 entities (triggers shrink) and verify remaining 5.
        for (int i = 0; i < 115; i++) {
            check(bucket.removeEntity(0, 0, 0, 0, 1000 + i), "remove bulk " + i);
        }
        checkEq(5, bucket.sectionEntityCount(0, 0, 0, 0), "5 remain");
        int[] rem = new int[5];
        checkEq(5, bucket.copyEntities(0, 0, 0, 0, rem), "copy 5 remaining");
        Arrays.sort(rem);
        check(Arrays.equals(new int[] {1115, 1116, 1117, 1118, 1119}, rem), "exact 5 remaining IDs");
    }

    private static void testEntitySectionBucketUnloadsEvictionAndPickupEpoch() {
        EntitySectionBucket bucket = new EntitySectionBucket(4);
        bucket.markSectionTracked(0, 0, 0, 0);
        // Hopper at y=15 needs both sy=0 and sy=1; sy=1 is untracked -> unknown epoch 0L.
        checkEq(0L, bucket.pickupEpoch(0, 5, 15, 5), "pickupEpoch fails open when sy above untracked");
        bucket.markSectionTracked(0, 0, 1, 0);
        long ep1 = bucket.pickupEpoch(0, 5, 15, 5);
        check(ep1 != 0L, "pickupEpoch non-zero when both tracked");
        bucket.addEntity(0, 0, 1, 0, 77);
        long ep2 = bucket.pickupEpoch(0, 5, 15, 5);
        check(ep2 != ep1 && ep2 != 0L, "pickupEpoch changes when above section changes");

        // Chunk unload clears both sy=0 and sy=1; re-tracking uses a fresh generation.
        long oldGen = bucket.sectionGeneration(0, 0, 1, 0);
        bucket.markSectionTracked(0, 1, 0, 0);
        bucket.markSectionTracked(1, 0, 0, 0);
        checkEq(2, bucket.onChunkUnload(0, 0, 0), "chunk unload clears 2 sections");
        checkEq(-1, bucket.sectionEntityCount(0, 0, 0, 0), "unloaded sy=0 unknown");
        checkEq(-1, bucket.sectionEntityCount(0, 0, 1, 0), "unloaded sy=1 unknown");
        checkEq(0, bucket.sectionEntityCount(0, 1, 0, 0), "other chunk intact");
        checkEq(0, bucket.sectionEntityCount(1, 0, 0, 0), "other dim intact");

        bucket.markSectionTracked(0, 0, 1, 0);
        check(bucket.sectionGeneration(0, 0, 1, 0) != oldGen, "re-tracked section gets fresh gen");

        // World unload.
        checkEq(2, bucket.onWorldUnload(0), "world unload dim 0 removes 2");
        checkEq(0, bucket.sectionEntityCount(1, 0, 0, 0), "dim 1 intact");
        bucket.onWorldUnload();
        checkEq(0, bucket.size(), "world unload all empties");

        // Eviction fail-open.
        EntitySectionBucket cap2 = new EntitySectionBucket(2);
        cap2.markSectionTracked(0, 0, 0, 0);
        cap2.markSectionTracked(0, 1, 0, 0);
        cap2.markSectionTracked(0, 2, 0, 0);
        checkEq(2, cap2.size(), "capped at 2");
        checkEq(1L, cap2.evictions(), "1 eviction");
        checkEq(-1, cap2.sectionEntityCount(0, 0, 0, 0), "evicted section fails open -1");
        checkEq(0, cap2.sectionEntityCount(0, 1, 0, 0), "section 1 retained");
    }

    private static void testFluidTickTrackerActiveQuietAndFailOpen() {
        FluidTickTracker tracker = new FluidTickTracker();
        // Unknown fails open to true.
        check(tracker.hasActiveFluidTicks(0, 0, 4, 0), "unknown fluid section returns true");
        checkEq(0L, tracker.sectionSkips(), "unknown does not increment skips");

        tracker.markQuiet(0, 0, 4, 0);
        check(!tracker.hasActiveFluidTicks(0, 0, 4, 0), "quiet section returns false");
        checkEq(1L, tracker.sectionSkips(), "quiet increments skips");
        checkEq(0, tracker.pendingCount(0, 0, 4, 0), "quiet pendingCount=0");

        // Idempotent markActive / markQuiet.
        tracker.markActive(0, 0, 4, 0);
        tracker.markActive(0, 0, 4, 0);
        check(tracker.hasActiveFluidTicks(0, 0, 4, 0), "active section returns true");
        checkEq(1L, tracker.sectionSkips(), "active does not increment skips");
        tracker.markQuiet(0, 0, 4, 0);
        check(!tracker.hasActiveFluidTicks(0, 0, 4, 0), "single markQuiet clears repeated markActive");

        // setPendingCount.
        tracker.setPendingCount(0, 0, 4, 0, 12);
        checkEq(12, tracker.pendingCount(0, 0, 4, 0), "pendingCount=12");
        check(tracker.hasActiveFluidTicks(0, 0, 4, 0), "pending>0 active");
        tracker.setPendingCount(0, 0, 4, 0, 0);
        check(!tracker.hasActiveFluidTicks(0, 0, 4, 0), "pending==0 quiet");
        tracker.setPendingCount(0, 0, 4, 0, -3);
        checkEq(-1, tracker.pendingCount(0, 0, 4, 0), "negative pending removes tracking");
        check(tracker.hasActiveFluidTicks(0, 0, 4, 0), "negative pending fails open true");
    }

    private static void testFluidTickTrackerBlockBoundaryUnloadsAndEviction() {
        FluidTickTracker tracker = new FluidTickTracker(3);
        tracker.markQuiet(0, 0, 0, 0);
        tracker.markQuiet(0, 1, 0, 0);
        tracker.markQuiet(0, 0, -1, 0);
        // Block at (15, 0, 5) touches (0,0,0), (1,0,0), and (0,-1,0) across faces!
        checkEq(3, tracker.invalidateAroundBlock(0, 15, 0, 5), "face block invalidates 3 sections");
        checkEq(0, tracker.size(), "all 3 removed without adding untracked entries");
        check(tracker.hasActiveFluidTicks(0, 0, 0, 0), "0,0,0 fails open");
        check(tracker.hasActiveFluidTicks(0, 1, 0, 0), "1,0,0 fails open");
        check(tracker.hasActiveFluidTicks(0, 0, -1, 0), "0,-1,0 fails open");

        // Chunk unload & world unload.
        tracker.markQuiet(0, 2, 0, 3);
        tracker.markQuiet(0, 2, 4, 3);
        tracker.markQuiet(1, 2, 0, 3);
        checkEq(2, tracker.onChunkUnload(0, 2, 3), "chunk unload clears 2");
        check(tracker.hasActiveFluidTicks(0, 2, 0, 3), "unloaded fails open");
        check(!tracker.hasActiveFluidTicks(1, 2, 0, 3), "other dim stays quiet");
        checkEq(1, tracker.onWorldUnload(1), "world unload dim 1 clears 1");
        check(tracker.hasActiveFluidTicks(1, 2, 0, 3), "dim 1 fails open after unload");

        // LRU eviction fail-open.
        tracker.markQuiet(0, 0, 0, 0);
        tracker.markQuiet(0, 0, 0, 1);
        tracker.markQuiet(0, 0, 0, 2);
        tracker.markQuiet(0, 0, 0, 3);
        checkEq(3, tracker.size(), "capped at 3");
        checkEq(1L, tracker.evictions(), "1 eviction");
        check(tracker.hasActiveFluidTicks(0, 0, 0, 0), "evicted section fails open true");
        check(!tracker.hasActiveFluidTicks(0, 0, 0, 3), "newest section stays quiet");
    }

    private static void testFacadeIntegrationLifecycleAndStats() {
        VesselServerAccel accel = new VesselServerAccel(2, 80, 2, 2, 4, 2);
        check(accel.isEnabled(), "enabled by default");
        check(!accel.isShutdown(), "not shutdown by default");

        // Hopper backed by EntitySectionBucket across vertical section boundary y=15 -> sy=1.
        check(!accel.canSkipHopperTick(0, 5, 15, 5, 1L, 1L, 1, false, 10L), "untracked section fails open");
        accel.entitySectionBucket().markSectionTracked(0, 0, 0, 0);
        accel.entitySectionBucket().markSectionTracked(0, 0, 1, 0);
        accel.recordHopperTick(0, 5, 15, 5, 1L, 1L, 1, false, true, 10L);
        check(accel.canSkipHopperTick(0, 5, 15, 5, 1L, 1L, 1, false, 11L), "tracked hopper skips");

        // Item spawns in sy=1 -> pickupEpoch bumps -> hopper immediately wakes!
        accel.entitySectionBucket().addEntity(0, 0, 1, 0, 900);
        check(!accel.canSkipHopperTick(0, 5, 15, 5, 1L, 1L, 1, false, 12L), "entity add in sy=1 wakes hopper");

        // Block change invalidates both hopper and fluid section.
        accel.recordHopperTick(0, 5, 15, 5, 1L, 1L, 1, false, true, 13L);
        accel.fluidTickTracker().markQuiet(0, 0, 0, 0);
        check(!accel.fluidTickTracker().hasActiveFluidTicks(0, 0, 0, 0), "fluid quiet -> skip");
        accel.onBlockChanged(0, 5, 15, 5);
        check(!accel.canSkipHopperTick(0, 5, 15, 5, 1L, 1L, 1, false, 14L), "block change woke hopper");
        check(accel.fluidTickTracker().hasActiveFluidTicks(0, 0, 0, 0), "block change woke fluid");

        // Inventory change invalidates hopper.
        accel.recordHopperTick(0, 5, 15, 5, 1L, 1L, 1, false, true, 15L);
        accel.onInventoryChanged(0, 5, 16, 5);
        check(!accel.canSkipHopperTick(0, 5, 15, 5, 1L, 1L, 1, false, 16L), "inv change above woke hopper");

        // onWorldUnload clears world caches but preserves recipes.
        long[] rk = {42L};
        Object rObj = new Object();
        accel.recipeLookupCache().put(1, 1, 1, 42L, rk, 1, rObj);
        accel.goalCooldownTable().setCooldown(1, 1, 0L, 100L);
        check(!accel.goalCooldownTable().shouldRunGoal(1, 1, 1L), "goal skipped");
        accel.onWorldUnload(0);
        checkEq(0, accel.goalCooldownTable().size(), "goal table cleared on world unload");
        checkEq(0, accel.entitySectionBucket().size(), "entity bucket cleared on world unload");
        check(accel.recipeLookupCache().get(1, 1, 1, 42L, rk, 1) == rObj, "recipe survives world unload");
        accel.onResourceReload();
        check(accel.recipeLookupCache().get(1, 1, 1, 42L, rk, 1) == null, "recipe cleared on resource reload");

        // Trigger evictions in recipe cache (cap 2) and goal table (cap 2).
        accel.recipeLookupCache().put(1, 1, 1, 1L, new long[] {1L}, 1, new Object());
        accel.recipeLookupCache().put(1, 1, 1, 2L, new long[] {2L}, 1, new Object());
        accel.recipeLookupCache().put(1, 1, 1, 3L, new long[] {3L}, 1, new Object());
        accel.goalCooldownTable().setCooldown(1, 1, 0L, 10L);
        accel.goalCooldownTable().setCooldown(2, 1, 0L, 10L);
        accel.goalCooldownTable().setCooldown(3, 1, 0L, 10L);

        ServerAccelStats s = accel.stats();
        checkEq(1L, s.hopperSkips(), "stats hopperSkips=1");
        checkEq(4L, s.hopperRuns(), "stats hopperRuns=4");
        checkEq(1L, s.recipeHits(), "stats recipeHits=1");
        checkEq(1L, s.recipeMisses(), "stats recipeMisses=1");
        checkEq(1L, s.goalSkips(), "stats goalSkips=1");
        checkEq(0L, s.goalRuns(), "stats goalRuns=0");
        checkEq(1L, s.fluidSectionSkips(), "stats fluidSectionSkips=1");
        checkEq(2L, s.evictions(), "stats total evictions=2");
        check(s.equals(accel.stats()), "stats equals");
        checkEq(s.hashCode(), accel.stats().hashCode(), "stats hashCode");
        check(s.toJson().contains("\"hopper_skips\":1") && s.toJson().contains("\"evictions\":2"), "stats JSON");

        accel.resetStats();
        ServerAccelStats zero = accel.stats();
        check(zero.equals(new ServerAccelStats(0, 0, 0, 0, 0, 0, 0, 0)), "resetStats zeros all fields");
    }

    private static void testFacadeDisableReenableAndShutdown() {
        VesselServerAccel accel = new VesselServerAccel();
        accel.entitySectionBucket().markSectionTracked(0, 0, 0, 0);
        accel.recordHopperTick(0, 1, 1, 1, 1L, 1L, 1, false, true, 10L);
        accel.recipeLookupCache().put(1, 1, 1, 1L, new long[] {1L}, 1, new Object());
        accel.goalCooldownTable().setCooldown(1, 1, 0L, 50L);
        accel.fluidTickTracker().markQuiet(0, 0, 0, 0);

        // Disable via onConfigChanged clears all caches and fails open.
        accel.onConfigChanged("vessel.server_accel", "false", false, false, false);
        check(!accel.isEnabled(), "disabled via config");
        checkEq(0, accel.hopperSleepCache().size(), "hopper cleared on disable");
        checkEq(0, accel.recipeLookupCache().size(), "recipe cleared on disable");
        checkEq(0, accel.goalCooldownTable().size(), "goal cleared on disable");
        checkEq(0, accel.entitySectionBucket().size(), "entity cleared on disable");
        checkEq(0, accel.fluidTickTracker().size(), "fluid cleared on disable");
        check(!accel.canSkipHopperTick(0, 1, 1, 1, 1L, 1L, 1, false, 11L), "disabled hopper fails open");
        check(accel.goalCooldownTable().shouldRunGoal(1, 1, 5L), "disabled goal fails open");
        check(accel.fluidTickTracker().hasActiveFluidTicks(0, 0, 0, 0), "disabled fluid fails open");
        checkEq(-1, accel.entitySectionBucket().sectionEntityCount(0, 0, 0, 0), "disabled entity fails open");

        // Re-enable starts cleanly without stale entries.
        accel.onConfigChanged("vessel.server_accel", "true", false, false, true);
        check(accel.isEnabled(), "re-enabled");
        checkEq(0, accel.hopperSleepCache().size(), "still empty on re-enable");
        accel.recipeLookupCache().put(1, 1, 1, 9L, new long[] {9L}, 1, "ok");
        check("ok".equals(accel.recipeLookupCache().get(1, 1, 1, 9L, new long[] {9L}, 1)), "works after re-enable");

        // Shutdown clears everything permanently, keeps stats readable.
        accel.fluidTickTracker().markQuiet(0, 2, 2, 2);
        accel.goalCooldownTable().setCooldown(7, 7, 0L, 100L);
        accel.entitySectionBucket().addEntity(0, 2, 2, 2, 7);
        accel.hopperSleepCache().recordHopperTick(0, 2, 2, 2, 1L, 1L, 1L, 1, false, true, 1L);
        ServerAccelStats beforeShutdown = accel.stats();

        accel.onShutdown();
        accel.onShutdown(); // idempotent
        check(accel.isShutdown(), "isShutdown true");
        check(!accel.isEnabled(), "disabled after shutdown");
        accel.setEnabled(true);
        check(!accel.isEnabled(), "cannot re-enable after shutdown");
        checkEq(0, accel.hopperSleepCache().size(), "hopper empty after shutdown");
        checkEq(0, accel.recipeLookupCache().size(), "recipe empty after shutdown");
        checkEq(0, accel.goalCooldownTable().size(), "goal empty after shutdown");
        checkEq(0, accel.entitySectionBucket().size(), "entity empty after shutdown");
        checkEq(0, accel.fluidTickTracker().size(), "fluid empty after shutdown");
        check(beforeShutdown.equals(accel.stats()), "stats readable after shutdown");

        // Post-shutdown mutations ignored and queries fail open.
        accel.recipeLookupCache().put(1, 1, 1, 9L, new long[] {9L}, 1, "nope");
        check(accel.recipeLookupCache().get(1, 1, 1, 9L, new long[] {9L}, 1) == null, "post-shutdown recipe null");
        check(accel.goalCooldownTable().shouldRunGoal(7, 7, 1L), "post-shutdown goal true");
        check(accel.fluidTickTracker().hasActiveFluidTicks(0, 2, 2, 2), "post-shutdown fluid true");
        checkEq(-1, accel.entitySectionBucket().sectionEntityCount(0, 2, 2, 2), "post-shutdown entity -1");
        accel.close();
    }

    private static void testConstructorValidation() {
        checkThrowsIae(() -> new HopperSleepCache(0, 80), "hopper cap 0");
        checkThrowsIae(() -> new HopperSleepCache(-5, 80), "hopper cap -5");
        checkThrowsIae(() -> new HopperSleepCache(VesselServerAccel.MAX_TABLE_ENTRIES + 1, 80), "hopper cap > max");
        checkThrowsIae(() -> new HopperSleepCache(8, -1), "hopper maxSleep -1");
        checkThrowsIae(() -> new RecipeLookupCache(0), "recipe cap 0");
        checkThrowsIae(() -> new GoalCooldownTable(0), "goal cap 0");
        checkThrowsIae(() -> new EntitySectionBucket(0), "entity cap 0");
        checkThrowsIae(() -> new FluidTickTracker(0), "fluid cap 0");
    }

    private static void testConcurrentSmoke() throws Exception {
        final VesselServerAccel accel = new VesselServerAccel(64, 80, 64, 64, 64, 64);
        final int threads = 4;
        final CountDownLatch start = new CountDownLatch(1);
        final CountDownLatch done = new CountDownLatch(threads);
        final AtomicReference<Throwable> failure = new AtomicReference<Throwable>();
        final Object dummyRecipe = new Object();

        for (int t = 0; t < threads; t++) {
            final int tid = t;
            Thread worker = new Thread(() -> {
                try {
                    if (!start.await(5L, TimeUnit.SECONDS)) {
                        throw new AssertionError("start timeout");
                    }
                    long[] key = new long[3];
                    int[] copyBuf = new int[16];
                    for (int i = 0; i < 2000; i++) {
                        int x = (tid * 31 + i) & 127;
                        accel.entitySectionBucket().addEntity(0, x >> 4, 4, 0, tid * 10000 + i);
                        accel.entitySectionBucket().copyEntities(0, x >> 4, 4, 0, copyBuf);
                        accel.hopperSleepCache().recordHopperTick(0, x, 64, 0, i, i, 1L, 1, false, (i & 1) == 0, i);
                        accel.hopperSleepCache().canSkipHopperTick(0, x, 64, 0, i, i, 1L, 1, false, i + 1L);
                        key[0] = tid;
                        key[1] = i & 63;
                        key[2] = i & 7;
                        long h = RecipeLookupCache.hashIngredients(key);
                        accel.recipeLookupCache().put(1, 3, 1, h, key, 3, dummyRecipe);
                        accel.recipeLookupCache().get(1, 3, 1, h, key, 3);
                        accel.goalCooldownTable().tryStartGoal(i & 127, tid, i, 5L);
                        if ((i & 3) == 0) {
                            accel.fluidTickTracker().markQuiet(0, x >> 4, 4, 0);
                        } else {
                            accel.fluidTickTracker().hasActiveFluidTicks(0, x >> 4, 4, 0);
                        }
                        if ((i & 63) == 0) {
                            accel.onBlockChanged(0, x, 64, 0);
                            accel.stats();
                        }
                        if ((i & 255) == 0) {
                            accel.entitySectionBucket().removeEntity(0, x >> 4, 4, 0, tid * 10000 + i);
                            accel.goalCooldownTable().onEntityRemoved(i & 127);
                        }
                    }
                } catch (RuntimeException | AssertionError | InterruptedException ex) {
                    failure.compareAndSet(null, ex);
                } finally {
                    done.countDown();
                }
            }, "ves-srv-smoke-" + tid);
            worker.start();
        }
        start.countDown();
        check(done.await(15L, TimeUnit.SECONDS), "concurrent smoke finished within 15s");
        Throwable err = failure.get();
        if (err != null) {
            err.printStackTrace(System.err);
        }
        check(err == null, "concurrent smoke zero errors");
        accel.onShutdown();
    }

    /** Synthetic host stubs for {@link ServerTickBridge} {@link SymbolTable} tests. */
    public static final class FakeLevel {}

    public static final class FakeBlockState {}

    public static final class FakeBlockPos {
        final int x;
        final int y;
        final int z;

        public FakeBlockPos(int x, int y, int z) {
            this.x = x;
            this.y = y;
            this.z = z;
        }

        public int x() { return x; }
        public int y() { return y; }
        public int z() { return z; }
        public long toLong() { return WorldEventGate.packBlockPos(x, y, z); }
    }

    public static final class FakeHopper {
        int calls;
        boolean shouldThrow;

        public static void push(FakeLevel lvl, FakeBlockPos pos, FakeBlockState st, FakeHopper h) {
            h.calls++;
            if (h.shouldThrow) {
                throw new IllegalStateException("hopper boom");
            }
        }
    }

    public static final class FakeRecipeType {}

    public static final class FakeRecipeInput {}

    public static final class FakeRecipeManager {
        int calls;
        Object nextReturn = Optional.empty();
        Runnable onInvoke;
        boolean shouldThrow;

        public Optional<?> lookup(FakeRecipeType t, FakeRecipeInput in, FakeLevel lvl) {
            calls++;
            if (onInvoke != null) {
                onInvoke.run();
            }
            if (shouldThrow) {
                throw new IllegalStateException("recipe boom");
            }
            return (Optional<?>) nextReturn;
        }
    }

    public static final class FakeGoalSelector {
        int calls;
        boolean shouldThrow;

        public void step() {
            calls++;
            if (shouldThrow) {
                throw new IllegalStateException("goal boom");
            }
        }
    }

    public static final class FakeEntitySectionManager {
        int calls;
        final AtomicInteger concurrentCalls = new AtomicInteger();
        volatile boolean shouldThrow;
        volatile Runnable onStep;

        public void step() {
            calls++;
            concurrentCalls.incrementAndGet();
            Runnable hook = onStep;
            if (hook != null) {
                hook.run();
            }
            if (shouldThrow) {
                throw new IllegalStateException("pesm boom");
            }
        }
    }

    private static void testServerTickBridgeBindingAndFailOpen() {
        ClassLoader cl = VesselServerAccelTest.class.getClassLoader();
        HostDiagRing diag = new HostDiagRing();
        VesselServerAccel accel = new VesselServerAccel();
        FakeLevel lvl = new FakeLevel();
        FakeBlockState st = new FakeBlockState();
        FakeBlockPos pos = new FakeBlockPos(10, 64, -20);
        FakeHopper hopper = new FakeHopper();
        FakeRecipeType rType = new FakeRecipeType();
        FakeRecipeInput rIn = new FakeRecipeInput();
        FakeRecipeManager rm = new FakeRecipeManager();
        FakeGoalSelector gs = new FakeGoalSelector();
        FakeEntitySectionManager pesm = new FakeEntitySectionManager();

        long[] key = new long[] { 101L, 202L, 303L };
        long keyHash = RecipeLookupCache.hashIngredients(key);

        // 1. Unbound identity table fails open everywhere.
        ServerTickBridge unbound = ServerTickBridge.bind(
            accel, SymbolTable.identity(SymbolTable.MC_26_1_2), cl, diag);
        check(!unbound.isAnyBound(), "unbound bridge isAnyBound=false");
        check(!unbound.isAllBound(), "unbound bridge isAllBound=false");
        check(!unbound.canSkipHopperPushItemsTick(0, 10, 64, -20, 1L, 2L, 3L, 5, false, 1L),
            "unbound hopper canSkip fails open");
        checkEq(ServerTickBridge.RESULT_FAIL_OPEN,
            unbound.runHopperPushItemsTick(lvl, pos, st, hopper, 0, 1L, 2L, 3L, 5, false, 1L),
            "unbound hopper run fails open");
        check(unbound.getRecipeFor(rm, rType, rIn, lvl, 1, 2, 2, keyHash, key, key.length) == null,
            "unbound recipe fails open");
        check(unbound.shouldRunGoalTick(7, 1, 1L), "unbound goal shouldRun fails open");
        checkEq(ServerTickBridge.RESULT_FAIL_OPEN,
            unbound.tickGoalSelector(gs, 7, 1, 1L, 5L), "unbound goal tick fails open");
        check(unbound.shouldTickEntitySection(0, 0, 0, 0), "unbound entity section fails open");
        checkEq(ServerTickBridge.RESULT_FAIL_OPEN,
            unbound.tickEntitySectionIfNonEmpty(pesm, 0, 0, 0, 0), "unbound pesm tick fails open");
        unbound.close();

        // 2. Legacy 1.7.10 stays unbound cleanly.
        ServerTickBridge b17 = ServerTickBridge.bind(
            accel, VesselLightSimTest.buildSyntheticSymbolTable(SymbolTable.MC_1_7_10, new String[0][]), cl);
        check(!b17.isAnyBound(), "1.7.10 bridge stays unbound");
        b17.close();

        // 3. Full synthetic 1.21.1 SymbolTable binding.
        String nLvl = FakeLevel.class.getName().replace('.', '/');
        String nSt = FakeBlockState.class.getName().replace('.', '/');
        String nBp = FakeBlockPos.class.getName().replace('.', '/');
        String nHop = FakeHopper.class.getName().replace('.', '/');
        String nRt = FakeRecipeType.class.getName().replace('.', '/');
        String nRi = FakeRecipeInput.class.getName().replace('.', '/');
        String nRm = FakeRecipeManager.class.getName().replace('.', '/');
        String nGs = FakeGoalSelector.class.getName().replace('.', '/');
        String nPesm = FakeEntitySectionManager.class.getName().replace('.', '/');

        SymbolTable sym = VesselLightSimTest.buildSyntheticSymbolTable(SymbolTable.MC_1_21_1, new String[][]{
            {"C\t" + ServerTickBridge.CLS_HOPPER_BLOCK_ENTITY, nHop, ""},
            {"M\t" + ServerTickBridge.CLS_HOPPER_BLOCK_ENTITY + "\tpushItemsTick\t"
                + ServerTickBridge.DESC_HOPPER_PUSH_ITEMS_TICK,
                "push", "(L" + nLvl + ";L" + nBp + ";L" + nSt + ";L" + nHop + ";)V"},
            {"C\t" + ServerTickBridge.CLS_BLOCK_POS, nBp, ""},
            {"M\t" + ServerTickBridge.CLS_BLOCK_POS + "\tgetX\t()I", "x", "()I"},
            {"M\t" + ServerTickBridge.CLS_BLOCK_POS + "\tgetY\t()I", "y", "()I"},
            {"M\t" + ServerTickBridge.CLS_BLOCK_POS + "\tgetZ\t()I", "z", "()I"},
            {"M\t" + ServerTickBridge.CLS_BLOCK_POS + "\tasLong\t()J", "toLong", "()J"},
            {"C\t" + ServerTickBridge.CLS_RECIPE_MANAGER, nRm, ""},
            {"M\t" + ServerTickBridge.CLS_RECIPE_MANAGER + "\tgetRecipeFor\t"
                + ServerTickBridge.DESC_RECIPE_GET_RECIPE_FOR,
                "lookup", "(L" + nRt + ";L" + nRi + ";L" + nLvl + ";)Ljava/util/Optional;"},
            {"C\t" + ServerTickBridge.CLS_GOAL_SELECTOR, nGs, ""},
            {"M\t" + ServerTickBridge.CLS_GOAL_SELECTOR + "\ttick\t()V", "step", "()V"},
            {"C\t" + ServerTickBridge.CLS_PERSISTENT_ENTITY_SECTION_MANAGER, nPesm, ""},
            {"M\t" + ServerTickBridge.CLS_PERSISTENT_ENTITY_SECTION_MANAGER + "\ttick\t()V", "step", "()V"},
        });

        ServerTickBridge bridge = ServerTickBridge.bind(accel, sym, cl, diag);
        check(bridge.isAllBound(), "full bridge isAllBound=true");
        check(bridge.isBlockPosBound(), "full bridge isBlockPosBound=true");

        // 3a. HopperBlockEntity.pushItemsTick via HopperSleepCache.
        checkEq(ServerTickBridge.RESULT_EXECUTED,
            bridge.runHopperPushItemsTick(lvl, pos, st, hopper, 0, 1L, 2L, 3L, 5, false, 10L),
            "hopper initial run executes");
        checkEq(1, hopper.calls, "hopper vanilla called once");
        bridge.recordHopperPushItemsTick(0, 10, 64, -20, 1L, 2L, 3L, 5, false, true, 10L);
        checkEq(ServerTickBridge.RESULT_SKIPPED,
            bridge.runHopperPushItemsTick(lvl, pos, st, hopper, 0, 1L, 2L, 3L, 5, false, 11L),
            "sleeping hopper skipped");
        checkEq(1, hopper.calls, "hopper vanilla not called on skip");
        checkEq(ServerTickBridge.RESULT_EXECUTED,
            bridge.runHopperPushItemsTick(lvl, pos, st, hopper, 0, 9L, 2L, 3L, 5, false, 12L),
            "changed sourceRev wakes hopper");
        checkEq(2, hopper.calls, "hopper vanilla called on wake");

        // Epoch-less hopper overload respects EntitySectionBucket tracking.
        check(!bridge.canSkipHopperPushItemsTick(0, 1, 64, 1, 1L, 1L, 5, false, 20L),
            "untracked pickup section fails open");
        accel.entitySectionBucket().markSectionTracked(0, 0, 4, 0);
        accel.entitySectionBucket().markSectionTracked(0, 0, 3, 0);
        accel.entitySectionBucket().markSectionTracked(0, 0, 5, 0);
        bridge.recordHopperPushItemsTick(0, 1, 64, 1, 1L, 1L, 5, false, true, 20L);
        check(bridge.canSkipHopperPushItemsTick(0, 1, 64, 1, 1L, 1L, 5, false, 21L),
            "tracked pickup section allows skip");

        // Throwing hopper fails open and records error.
        hopper.shouldThrow = true;
        checkEq(ServerTickBridge.RESULT_FAIL_OPEN,
            bridge.runHopperPushItemsTick(lvl, pos, st, hopper, 0, 100L, 2L, 3L, 5, false, 30L),
            "throwing hopper fails open");
        check(bridge.errorCount() >= 1L, "hopper error recorded");
        hopper.shouldThrow = false;

        // 3b. RecipeManager.getRecipeFor: 1-slot thread-local + RecipeLookupCache + reloadGeneration.
        rm.nextReturn = Optional.of("iron_pickaxe");
        Optional<?> r1 = bridge.getRecipeFor(rm, rType, rIn, lvl, 1, 2, 2, keyHash, key, key.length);
        check(r1 != null && r1.isPresent() && "iron_pickaxe".equals(r1.get()), "first recipe lookup matches");
        checkEq(1, rm.calls, "recipe vanilla called once");
        checkEq(0L, bridge.recipeThreadLocalHits(), "no TL hit on first call");
        checkEq(0L, accel.recipeLookupCache().hits(), "no shared hit on first call");

        // Mutate caller scratch array and check separate array hits TL while mutated misses.
        long[] sameKey = new long[] { 101L, 202L, 303L };
        key[0] = 9999L;
        Optional<?> r2 = bridge.getRecipeFor(rm, rType, rIn, lvl, 1, 2, 2, keyHash, sameKey, sameKey.length);
        check(r2 != null && "iron_pickaxe".equals(r2.get()), "TL hit matches despite mutated caller scratch");
        checkEq(1, rm.calls, "recipe vanilla skipped on TL hit");
        checkEq(1L, bridge.recipeThreadLocalHits(), "TL hit counter incremented");
        checkEq(0L, accel.recipeLookupCache().hits(), "shared cache bypassed on TL hit");

        // Hash collision with different exact key rejects TL hit.
        rm.nextReturn = Optional.of("diamond_pickaxe");
        Optional<?> rCol = bridge.getRecipeFor(rm, rType, rIn, lvl, 1, 2, 2, keyHash, key, key.length);
        check(rCol != null && "diamond_pickaxe".equals(rCol.get()), "collision key invokes vanilla");
        checkEq(2, rm.calls, "recipe vanilla called for collision key");

        // Clearing thread-local falls back to RecipeLookupCache without calling vanilla.
        bridge.clearCurrentThreadRecipeCache();
        Optional<?> r3 = bridge.getRecipeFor(rm, rType, rIn, lvl, 1, 2, 2, keyHash, sameKey, sameKey.length);
        check(r3 != null && "iron_pickaxe".equals(r3.get()), "shared cache hit after TL clear");
        checkEq(2, rm.calls, "vanilla not called on shared cache hit");
        checkEq(1L, accel.recipeLookupCache().hits(), "shared cache hit counter incremented");

        // Negative match (Optional.empty()) cached in both TL and shared cache.
        long[] missKey = new long[] { 7L, 8L };
        long missHash = RecipeLookupCache.hashIngredients(missKey);
        rm.nextReturn = Optional.empty();
        Optional<?> m1 = bridge.getRecipeFor(rm, rType, rIn, lvl, 2, 1, 2, missHash, missKey, missKey.length);
        check(m1 != null && !m1.isPresent(), "negative match returns Optional.empty");
        checkEq(3, rm.calls, "vanilla called for miss");
        Optional<?> m2 = bridge.getRecipeFor(rm, rType, rIn, lvl, 2, 1, 2, missHash, missKey, missKey.length);
        check(m2 != null && !m2.isPresent(), "cached negative match returns Optional.empty");
        checkEq(3, rm.calls, "vanilla skipped for cached negative match");

        // Post-cache datapack reload invalidates 1-slot TL immediately.
        accel.onDatapackReload();
        rm.nextReturn = Optional.of("netherite_pickaxe");
        Optional<?> rReload = bridge.getRecipeFor(rm, rType, rIn, lvl, 1, 2, 2, keyHash, sameKey, sameKey.length);
        check(rReload != null && "netherite_pickaxe".equals(rReload.get()),
            "datapack reload invalidated TL and shared cache");
        checkEq(4, rm.calls, "vanilla called after reload");

        // Mid-lookup datapack reload prevents stale insert into both shared cache and TL.
        accel.onDatapackReload();
        rm.nextReturn = Optional.of("stale_recipe");
        rm.onInvoke = new Runnable() {
            @Override
            public void run() {
                rm.onInvoke = null;
                accel.onDatapackReload();
            }
        };
        Optional<?> rStale = bridge.getRecipeFor(rm, rType, rIn, lvl, 1, 2, 2, keyHash, sameKey, sameKey.length);
        check(rStale != null && "stale_recipe".equals(rStale.get()), "in-flight call returns its vanilla result");
        checkEq(0, accel.recipeLookupCache().size(), "stale result rejected from shared cache via reloadGeneration");
        rm.nextReturn = Optional.of("fresh_recipe");
        Optional<?> rFresh = bridge.getRecipeFor(rm, rType, rIn, lvl, 1, 2, 2, keyHash, sameKey, sameKey.length);
        check(rFresh != null && "fresh_recipe".equals(rFresh.get()), "stale result did not poison TL");
        checkEq(6, rm.calls, "vanilla called again for fresh recipe");

        // Invalid key slice and throwing RecipeManager fail open.
        check(bridge.getRecipeFor(rm, rType, rIn, lvl, 1, -1, 1, keyHash, sameKey, 3) == null,
            "negative width fails open");
        check(bridge.getRecipeFor("wrong", rType, rIn, lvl, 1, 1, 1, keyHash, sameKey, 3) == null,
            "wrong RecipeManager class fails open");
        bridge.clearCurrentThreadRecipeCache();
        accel.onDatapackReload();
        rm.shouldThrow = true;
        check(bridge.getRecipeFor(rm, rType, rIn, lvl, 1, 1, 1, keyHash, sameKey, 3) == null,
            "throwing RecipeManager fails open");
        rm.shouldThrow = false;

        // 3c. GoalSelector.tick via GoalCooldownTable.
        checkEq(ServerTickBridge.RESULT_EXECUTED,
            bridge.tickGoalSelector(gs, 42, 3, 100L, 5L), "goal initial tick executes");
        checkEq(1, gs.calls, "goal vanilla called once");
        checkEq(ServerTickBridge.RESULT_SKIPPED,
            bridge.tickGoalSelector(gs, 42, 3, 104L, 5L), "goal skipped during cooldown");
        checkEq(1, gs.calls, "goal vanilla not called on skip");
        checkEq(ServerTickBridge.RESULT_EXECUTED,
            bridge.tickGoalSelector(gs, 42, 3, 105L, 5L), "goal executes after cooldown expires");
        gs.shouldThrow = true;
        checkEq(ServerTickBridge.RESULT_FAIL_OPEN,
            bridge.tickGoalSelector(gs, 42, 9, 200L, 10L), "throwing goal fails open");
        gs.shouldThrow = false;
        checkEq(ServerTickBridge.RESULT_EXECUTED,
            bridge.tickGoalSelector(gs, 42, 9, 201L, 10L), "failed goal did not arm cooldown");

        // 3d. PersistentEntitySectionManager.tick vs per-section empty checks.
        final AtomicInteger sectionWorkRuns = new AtomicInteger();
        Runnable sectionWork = new Runnable() {
            @Override
            public void run() {
                sectionWorkRuns.incrementAndGet();
            }
        };
        check(bridge.shouldTickEntitySection(0, 5, 2, -3), "untracked section fails open to tick");
        checkEq(ServerTickBridge.RESULT_EXECUTED,
            bridge.runEntitySectionIfNonEmpty(0, 5, 2, -3, sectionWork), "untracked section work runs");
        checkEq(ServerTickBridge.RESULT_EXECUTED,
            bridge.tickEntitySectionIfNonEmpty(pesm, 0, 5, 2, -3), "untracked section manager tick executes");
        accel.entitySectionBucket().markSectionTracked(0, 5, 2, -3);
        check(!bridge.shouldTickEntitySection(0, 5, 2, -3), "tracked empty section skips");
        checkEq(ServerTickBridge.RESULT_SKIPPED,
            bridge.runEntitySectionIfNonEmpty(0, 5, 2, -3, sectionWork), "empty section skips section work");
        checkEq(ServerTickBridge.RESULT_EXECUTED,
            bridge.tickEntitySectionIfNonEmpty(pesm, 0, 5, 2, -3),
            "empty section does not suppress manager-wide tick");
        accel.entitySectionBucket().addEntity(0, 5, 2, -3, 777);
        checkEq(ServerTickBridge.RESULT_EXECUTED,
            bridge.runEntitySectionIfNonEmpty(0, 5, 2, -3, sectionWork), "populated section work runs");
        accel.entitySectionBucket().removeEntity(0, 5, 2, -3, 777);
        checkEq(ServerTickBridge.RESULT_SKIPPED,
            bridge.runEntitySectionIfNonEmpty(0, 5, 2, -3, sectionWork), "emptied section skips section work");
        checkEq(2, sectionWorkRuns.get(), "section work ran only for untracked and populated checks");
        checkEq(2, pesm.calls, "manager tick ran for both manager calls");
        check(bridge.entitySectionSkips() >= 3L, "entitySectionSkips incremented");

        // Bridge disable & accel disable fail open; bridge.close() does not shut down accel.
        bridge.setEnabled(false);
        check(!bridge.isEnabled(), "disabled bridge isEnabled=false");
        checkEq(ServerTickBridge.RESULT_FAIL_OPEN,
            bridge.tickGoalSelector(gs, 42, 3, 106L, 5L), "disabled bridge fails open");
        bridge.setEnabled(true);
        accel.setEnabled(false);
        check(!bridge.isEnabled(), "bridge disabled when accel disabled");
        accel.setEnabled(true);
        bridge.close();
        check(bridge.isClosed() && !bridge.isEnabled(), "closed bridge stays closed");
        check(!accel.isShutdown(), "closing bridge does not shut down accel");
        accel.onShutdown();
    }

    private static SymbolTable buildSyntheticServerTickSymbols() {
        String nLvl = FakeLevel.class.getName().replace('.', '/');
        String nSt = FakeBlockState.class.getName().replace('.', '/');
        String nBp = FakeBlockPos.class.getName().replace('.', '/');
        String nHop = FakeHopper.class.getName().replace('.', '/');
        String nRt = FakeRecipeType.class.getName().replace('.', '/');
        String nRi = FakeRecipeInput.class.getName().replace('.', '/');
        String nRm = FakeRecipeManager.class.getName().replace('.', '/');
        String nGs = FakeGoalSelector.class.getName().replace('.', '/');
        String nPesm = FakeEntitySectionManager.class.getName().replace('.', '/');
        return VesselLightSimTest.buildSyntheticSymbolTable(SymbolTable.MC_1_21_1, new String[][]{
            {"C\t" + ServerTickBridge.CLS_HOPPER_BLOCK_ENTITY, nHop, ""},
            {"M\t" + ServerTickBridge.CLS_HOPPER_BLOCK_ENTITY + "\tpushItemsTick\t"
                + ServerTickBridge.DESC_HOPPER_PUSH_ITEMS_TICK,
                "push", "(L" + nLvl + ";L" + nBp + ";L" + nSt + ";L" + nHop + ";)V"},
            {"C\t" + ServerTickBridge.CLS_BLOCK_POS, nBp, ""},
            {"M\t" + ServerTickBridge.CLS_BLOCK_POS + "\tgetX\t()I", "x", "()I"},
            {"M\t" + ServerTickBridge.CLS_BLOCK_POS + "\tgetY\t()I", "y", "()I"},
            {"M\t" + ServerTickBridge.CLS_BLOCK_POS + "\tgetZ\t()I", "z", "()I"},
            {"M\t" + ServerTickBridge.CLS_BLOCK_POS + "\tasLong\t()J", "toLong", "()J"},
            {"C\t" + ServerTickBridge.CLS_RECIPE_MANAGER, nRm, ""},
            {"M\t" + ServerTickBridge.CLS_RECIPE_MANAGER + "\tgetRecipeFor\t"
                + ServerTickBridge.DESC_RECIPE_GET_RECIPE_FOR,
                "lookup", "(L" + nRt + ";L" + nRi + ";L" + nLvl + ";)Ljava/util/Optional;"},
            {"C\t" + ServerTickBridge.CLS_GOAL_SELECTOR, nGs, ""},
            {"M\t" + ServerTickBridge.CLS_GOAL_SELECTOR + "\ttick\t()V", "step", "()V"},
            {"C\t" + ServerTickBridge.CLS_PERSISTENT_ENTITY_SECTION_MANAGER, nPesm, ""},
            {"M\t" + ServerTickBridge.CLS_PERSISTENT_ENTITY_SECTION_MANAGER + "\ttick\t()V", "step", "()V"},
        });
    }

    private static void testServerTickBridgeRecipeCloseAndManagerInvalidation() throws Exception {
        final ClassLoader cl = VesselServerAccelTest.class.getClassLoader();
        final SymbolTable sym = buildSyntheticServerTickSymbols();
        final FakeLevel lvl = new FakeLevel();
        final FakeRecipeType rType = new FakeRecipeType();
        final FakeRecipeInput rIn = new FakeRecipeInput();
        final long[] key = new long[] { 11L, 22L, 33L };
        final long keyHash = RecipeLookupCache.hashIngredients(key);

        // 1. In-callback close of bridge A and replacement by bridge B on same accel and same manager.
        final VesselServerAccel accel1 = new VesselServerAccel();
        final FakeRecipeManager rmSame = new FakeRecipeManager();
        final ServerTickBridge bridgeA1 = ServerTickBridge.bind(accel1, sym, cl);
        final AtomicReference<ServerTickBridge> bridgeB1Ref = new AtomicReference<ServerTickBridge>();
        rmSame.nextReturn = Optional.of("old_same_mgr");
        rmSame.onInvoke = new Runnable() {
            @Override
            public void run() {
                rmSame.onInvoke = null;
                bridgeA1.close();
                ServerTickBridge b = ServerTickBridge.bind(accel1, sym, cl);
                bridgeB1Ref.set(b);
                rmSame.nextReturn = Optional.of("new_same_mgr");
                Optional<?> resB = b.getRecipeFor(rmSame, rType, rIn, lvl, 1, 2, 2, keyHash, key, key.length);
                check(resB != null && resB.isPresent() && "new_same_mgr".equals(resB.get()),
                    "replacement bridge B caches new recipe on same manager");
                rmSame.nextReturn = Optional.of("old_same_mgr");
            }
        };
        Optional<?> resA1 = bridgeA1.getRecipeFor(rmSame, rType, rIn, lvl, 1, 2, 2, keyHash, key, key.length);
        check(resA1 != null && resA1.isPresent() && "old_same_mgr".equals(resA1.get()),
            "in-flight bridge A returns its own vanilla result");
        ServerTickBridge bridgeB1 = bridgeB1Ref.get();
        bridgeB1.clearCurrentThreadRecipeCache();
        int callsBeforeRepeat = rmSame.calls;
        Optional<?> repeatB1 = bridgeB1.getRecipeFor(rmSame, rType, rIn, lvl, 1, 2, 2, keyHash, key, key.length);
        check(repeatB1 != null && repeatB1.isPresent() && "new_same_mgr".equals(repeatB1.get()),
            "closed bridge A did not overwrite replacement bridge B shared recipe");
        checkEq(callsBeforeRepeat, rmSame.calls, "replacement B served from shared cache without vanilla call");
        bridgeB1.close();
        accel1.onShutdown();

        // 2. Concurrent latch-synchronized close right before shared publication (zero Thread.sleep).
        final VesselServerAccel accel2 = new VesselServerAccel();
        final FakeRecipeManager rmConc = new FakeRecipeManager();
        rmConc.nextReturn = Optional.of("old_concurrent");
        final ServerTickBridge bridgeA2 = ServerTickBridge.bind(accel2, sym, cl);
        final CountDownLatch beforePublish = new CountDownLatch(1);
        final CountDownLatch releaseWorker = new CountDownLatch(1);
        final AtomicReference<Optional<?>> workerRes = new AtomicReference<Optional<?>>();
        final AtomicReference<Throwable> workerErr = new AtomicReference<Throwable>();
        bridgeA2.beforeRecipePublishForTest = new Runnable() {
            @Override
            public void run() {
                beforePublish.countDown();
                try {
                    if (!releaseWorker.await(5L, TimeUnit.SECONDS)) {
                        workerErr.compareAndSet(null, new AssertionError("releaseWorker timeout"));
                    }
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    workerErr.compareAndSet(null, e);
                }
            }
        };
        Thread worker = new Thread(new Runnable() {
            @Override
            public void run() {
                try {
                    workerRes.set(bridgeA2.getRecipeFor(rmConc, rType, rIn, lvl, 1, 2, 2, keyHash, key, key.length));
                } catch (Throwable t) {
                    workerErr.compareAndSet(null, t);
                }
            }
        });
        worker.setDaemon(true);
        worker.start();
        check(beforePublish.await(5L, TimeUnit.SECONDS), "worker paused before shared recipe publish");
        bridgeA2.close();
        ServerTickBridge bridgeB2 = ServerTickBridge.bind(accel2, sym, cl);
        rmConc.nextReturn = Optional.of("new_concurrent");
        Optional<?> resB2 = bridgeB2.getRecipeFor(rmConc, rType, rIn, lvl, 1, 2, 2, keyHash, key, key.length);
        check(resB2 != null && resB2.isPresent() && "new_concurrent".equals(resB2.get()),
            "concurrent replacement B cached new recipe");
        bridgeB2.clearCurrentThreadRecipeCache();
        releaseWorker.countDown();
        worker.join(5000L);
        check(!worker.isAlive(), "worker thread exited cleanly");
        check(workerErr.get() == null, "worker thread had no errors");
        check(workerRes.get() != null && workerRes.get().isPresent()
            && "old_concurrent".equals(workerRes.get().get()),
            "worker returned its own in-flight result");
        int concCalls = rmConc.calls;
        Optional<?> repeatB2 = bridgeB2.getRecipeFor(rmConc, rType, rIn, lvl, 1, 2, 2, keyHash, key, key.length);
        check(repeatB2 != null && repeatB2.isPresent() && "new_concurrent".equals(repeatB2.get()),
            "concurrently closed bridge A did not overwrite shared cache");
        checkEq(concCalls, rmConc.calls, "concurrent replacement B hit shared cache");
        bridgeB2.close();
        accel2.onShutdown();

        // 3. Disable/re-enable toggle during in-flight lookup bumps epoch and rejects stale publish.
        final VesselServerAccel accel3 = new VesselServerAccel();
        final FakeRecipeManager rmToggle = new FakeRecipeManager();
        final ServerTickBridge bridgeToggle = ServerTickBridge.bind(accel3, sym, cl);
        rmToggle.nextReturn = Optional.of("stale_toggle");
        rmToggle.onInvoke = new Runnable() {
            @Override
            public void run() {
                rmToggle.onInvoke = null;
                bridgeToggle.setEnabled(false);
                bridgeToggle.setEnabled(true);
            }
        };
        bridgeToggle.getRecipeFor(rmToggle, rType, rIn, lvl, 1, 2, 2, keyHash, key, key.length);
        checkEq(0, accel3.recipeLookupCache().size(), "epoch bump during toggle rejects stale shared insert");
        rmToggle.nextReturn = Optional.of("fresh_toggle");
        Optional<?> afterToggle = bridgeToggle.getRecipeFor(rmToggle, rType, rIn, lvl, 1, 2, 2, keyHash, key, key.length);
        check(afterToggle != null && afterToggle.isPresent() && "fresh_toggle".equals(afterToggle.get()),
            "fresh lookup succeeds after disable/re-enable toggle");
        bridgeToggle.close();
        accel3.onShutdown();

        // 4. Changing RecipeManager instance invalidates shared and thread-local entries across bridges.
        final VesselServerAccel accel4 = new VesselServerAccel();
        final FakeRecipeManager rmA = new FakeRecipeManager();
        final FakeRecipeManager rmB = new FakeRecipeManager();
        final FakeRecipeManager rmC = new FakeRecipeManager();
        rmA.nextReturn = Optional.of("from_A");
        rmB.nextReturn = Optional.of("from_B");
        rmC.nextReturn = Optional.of("from_C");
        final ServerTickBridge b1 = ServerTickBridge.bind(accel4, sym, cl);
        long gen0 = accel4.recipeLookupCache().reloadGeneration();
        Optional<?> gotA = b1.getRecipeFor(rmA, rType, rIn, lvl, 1, 2, 2, keyHash, key, key.length);
        check(gotA != null && "from_A".equals(gotA.get()), "manager A result cached");
        Optional<?> gotB = b1.getRecipeFor(rmB, rType, rIn, lvl, 1, 2, 2, keyHash, key, key.length);
        check(gotB != null && "from_B".equals(gotB.get()), "switching to manager B invalidates TL and shared cache");
        check(accel4.recipeLookupCache().reloadGeneration() > gen0, "manager change bumped reloadGeneration");
        checkEq(1, rmB.calls, "manager B vanilla lookup invoked");

        final ServerTickBridge b2 = ServerTickBridge.bind(accel4, sym, cl);
        Optional<?> gotC = b2.getRecipeFor(rmC, rType, rIn, lvl, 1, 2, 2, keyHash, key, key.length);
        check(gotC != null && "from_C".equals(gotC.get()), "second bridge with manager C invalidates manager B");
        checkEq(1, rmC.calls, "manager C vanilla lookup invoked");

        // In-flight lookup for manager A must not overwrite manager B after manager swap (same bridge open).
        accel4.onDatapackReload();
        final CountDownLatch rmAPaused = new CountDownLatch(1);
        final CountDownLatch rmAResume = new CountDownLatch(1);
        final AtomicReference<Throwable> swapErr = new AtomicReference<Throwable>();
        b1.beforeRecipePublishForTest = new Runnable() {
            @Override
            public void run() {
                rmAPaused.countDown();
                try {
                    if (!rmAResume.await(5L, TimeUnit.SECONDS)) {
                        swapErr.compareAndSet(null, new AssertionError("rmAResume timeout"));
                    }
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    swapErr.compareAndSet(null, e);
                }
            }
        };
        Thread swapWorker = new Thread(new Runnable() {
            @Override
            public void run() {
                try {
                    b1.getRecipeFor(rmA, rType, rIn, lvl, 1, 2, 2, keyHash, key, key.length);
                } catch (Throwable t) {
                    swapErr.compareAndSet(null, t);
                }
            }
        });
        swapWorker.setDaemon(true);
        swapWorker.start();
        check(rmAPaused.await(5L, TimeUnit.SECONDS), "manager A worker paused before publish");
        b2.getRecipeFor(rmB, rType, rIn, lvl, 1, 2, 2, keyHash, key, key.length);
        b2.clearCurrentThreadRecipeCache();
        rmAResume.countDown();
        swapWorker.join(5000L);
        check(!swapWorker.isAlive() && swapErr.get() == null, "manager swap worker finished cleanly");
        Optional<?> afterSwap = b2.getRecipeFor(rmB, rType, rIn, lvl, 1, 2, 2, keyHash, key, key.length);
        check(afterSwap != null && "from_B".equals(afterSwap.get()),
            "stale manager A publish rejected after manager B took ownership");
        b1.close();
        b2.close();
        accel4.onShutdown();
    }

    private static void testRecipeUpdateInvalidatesThreadLocalSlot() {
        ClassLoader cl = VesselServerAccelTest.class.getClassLoader();
        SymbolTable sym = buildSyntheticServerTickSymbols();
        VesselServerAccel accel = new VesselServerAccel();
        RecipeLookupCache cache = accel.recipeLookupCache();
        ServerTickBridge bridge = ServerTickBridge.bind(accel, sym, cl);
        try {
            FakeRecipeManager rm = new FakeRecipeManager();
            FakeRecipeType rType = new FakeRecipeType();
            FakeRecipeInput rIn = new FakeRecipeInput();
            FakeLevel lvl = new FakeLevel();
            long[] key = new long[] { 501L, 502L };
            long hash = RecipeLookupCache.hashIngredients(key);

            // Prime thread-local slot with a negative match.
            rm.nextReturn = Optional.empty();
            Optional<?> initial = bridge.getRecipeFor(rm, rType, rIn, lvl, 1, 1, 2, hash, key, key.length);
            check(initial != null && !initial.isPresent(), "initial negative match cached");
            checkEq(1, rm.calls, "vanilla called once to prime negative match");
            check(bridge.lookupCachedRecipe(1, 1, 2, hash, key, 0, key.length) == RecipeLookupCache.NO_MATCH,
                "lookupCachedRecipe returns primed NO_MATCH");

            // Putting the same NO_MATCH value does not advance generation.
            long genBeforeSame = cache.reloadGeneration();
            check(cache.put(1, 1, 2, hash, key, key.length, null), "put same NO_MATCH");
            checkEq(genBeforeSame, cache.reloadGeneration(), "same-value NO_MATCH put keeps generation");

            // Replacing NO_MATCH with a matching recipe advances generation and invalidates lookupCachedRecipe TL.
            String golden = new String("golden_apple");
            check(cache.put(1, 1, 2, hash, key, key.length, golden), "put golden_apple replacing NO_MATCH");
            checkEq(genBeforeSame + 1L, cache.reloadGeneration(), "replacing NO_MATCH advances generation");
            check(bridge.lookupCachedRecipe(1, 1, 2, hash, key, 0, key.length) == golden,
                "lookupCachedRecipe observes updated recipe instead of stale NO_MATCH");

            // Same-reference update keeps generation unchanged.
            long genAfterGolden = cache.reloadGeneration();
            check(cache.put(1, 1, 2, hash, key, key.length, golden), "put identical reference");
            checkEq(genAfterGolden, cache.reloadGeneration(), "same-reference put keeps generation");

            // Replacing recipe with NO_MATCH invalidates getRecipeFor TL without calling vanilla.
            check(cache.put(1, 1, 2, hash, key, key.length, null), "replace golden_apple with NO_MATCH");
            checkEq(genAfterGolden + 1L, cache.reloadGeneration(), "replacing recipe with NO_MATCH advances generation");
            Optional<?> afterNeg = bridge.getRecipeFor(rm, rType, rIn, lvl, 1, 1, 2, hash, key, key.length);
            check(afterNeg != null && !afterNeg.isPresent(), "getRecipeFor observes NO_MATCH after update");
            checkEq(1, rm.calls, "vanilla not called when shared cache holds updated NO_MATCH");

            // Replacing NO_MATCH with a new recipe invalidates getRecipeFor TL too.
            String emerald = new String("emerald_block");
            long genBeforeEmerald = cache.reloadGeneration();
            check(cache.put(1, 1, 2, hash, key, key.length, emerald), "replace NO_MATCH with emerald_block");
            checkEq(genBeforeEmerald + 1L, cache.reloadGeneration(), "replacing NO_MATCH with emerald advances generation");
            Optional<?> afterPos = bridge.getRecipeFor(rm, rType, rIn, lvl, 1, 1, 2, hash, key, key.length);
            check(afterPos != null && afterPos.isPresent() && afterPos.get() == emerald,
                "getRecipeFor observes emerald_block instead of stale NO_MATCH");
            checkEq(1, rm.calls, "vanilla not called when shared cache holds updated recipe");
        } finally {
            bridge.close();
        }
    }

    private static void testRecipeEvictionInvalidatesThreadLocalSlot() {
        ClassLoader cl = VesselServerAccelTest.class.getClassLoader();
        SymbolTable sym = buildSyntheticServerTickSymbols();
        VesselServerAccel accel = new VesselServerAccel(8, 20, 1, 8, 8, 8);
        RecipeLookupCache cache = accel.recipeLookupCache();
        ServerTickBridge bridge = ServerTickBridge.bind(accel, sym, cl);
        try {
            FakeRecipeManager rm = new FakeRecipeManager();
            FakeRecipeType rType = new FakeRecipeType();
            FakeRecipeInput rIn = new FakeRecipeInput();
            FakeLevel lvl = new FakeLevel();
            long[] keyA = new long[] { 601L, 602L };
            long[] keyB = new long[] { 701L, 702L };
            long hashA = RecipeLookupCache.hashIngredients(keyA);
            long hashB = RecipeLookupCache.hashIngredients(keyB);

            // Prime thread-local slot with NO_MATCH for A.
            rm.nextReturn = Optional.empty();
            Optional<?> initial = bridge.getRecipeFor(rm, rType, rIn, lvl, 1, 1, 2, hashA, keyA, keyA.length);
            check(initial != null && !initial.isPresent(), "initial NO_MATCH cached for A");
            checkEq(1, rm.calls, "vanilla called once to prime A");
            long gen0 = cache.reloadGeneration();

            // Evict A by inserting B, then reinsert A with a real recipe (both skip in-place replacement).
            String recipeB = new String("iron_ingot");
            String diamond = new String("diamond_sword");
            check(cache.put(1, 1, 2, hashB, keyB, keyB.length, recipeB), "put B evicts A");
            checkEq(1L, cache.evictions(), "1 eviction after inserting B");
            checkEq(gen0 + 1L, cache.reloadGeneration(), "evicting A advances generation");
            check(cache.put(1, 1, 2, hashA, keyA, keyA.length, diamond), "reinsert A with diamond evicts B");
            checkEq(2L, cache.evictions(), "2 evictions after reinserting A");
            checkEq(gen0 + 2L, cache.reloadGeneration(), "evicting B advances generation");

            // Original thread must see diamond instead of stale NO_MATCH without calling vanilla.
            Optional<?> afterReinsert = bridge.getRecipeFor(rm, rType, rIn, lvl, 1, 1, 2, hashA, keyA, keyA.length);
            check(afterReinsert != null && afterReinsert.isPresent() && afterReinsert.get() == diamond,
                "getRecipeFor observes reinserted recipe instead of stale NO_MATCH");
            checkEq(1, rm.calls, "vanilla not called when shared cache holds reinserted recipe");

            // Reverse: evict diamond and reinsert NO_MATCH; thread-local slot must observe empty.
            check(cache.put(1, 1, 2, hashB, keyB, keyB.length, recipeB), "put B evicts diamond");
            check(cache.put(1, 1, 2, hashA, keyA, keyA.length, null), "reinsert A with NO_MATCH");
            Optional<?> afterNeg = bridge.getRecipeFor(rm, rType, rIn, lvl, 1, 1, 2, hashA, keyA, keyA.length);
            check(afterNeg != null && !afterNeg.isPresent(),
                "getRecipeFor observes reinserted NO_MATCH instead of stale recipe");
            checkEq(1, rm.calls, "vanilla not called when shared cache holds reinserted NO_MATCH");

            // lookupCachedRecipe observes eviction miss and reinserted value directly.
            check(cache.put(1, 1, 2, hashB, keyB, keyB.length, recipeB), "put B evicts A before lookup");
            check(bridge.lookupCachedRecipe(1, 1, 2, hashA, keyA, 0, keyA.length) == null,
                "lookupCachedRecipe returns null after A is evicted");
            Optional<?> reprime = bridge.getRecipeFor(rm, rType, rIn, lvl, 1, 1, 2, hashA, keyA, keyA.length);
            check(reprime != null && !reprime.isPresent(), "reprimed NO_MATCH for A");
            checkEq(2, rm.calls, "vanilla called to reprime A after eviction");
            String emerald = new String("emerald_pickaxe");
            check(cache.put(1, 1, 2, hashB, keyB, keyB.length, recipeB), "evict reprimed A");
            check(cache.put(1, 1, 2, hashA, keyA, keyA.length, emerald), "reinsert A with emerald");
            check(bridge.lookupCachedRecipe(1, 1, 2, hashA, keyA, 0, keyA.length) == emerald,
                "lookupCachedRecipe observes emerald after eviction cycle");
        } finally {
            bridge.close();
            accel.onShutdown();
        }
    }

    private static void testServerTickBridgeEntitySectionManagerTicking() {
        ClassLoader cl = VesselServerAccelTest.class.getClassLoader();
        SymbolTable sym = buildSyntheticServerTickSymbols();
        VesselServerAccel accel = new VesselServerAccel();
        ServerTickBridge bridge = ServerTickBridge.bind(accel, sym, cl);
        FakeEntitySectionManager pesm1 = new FakeEntitySectionManager();
        FakeEntitySectionManager pesm2 = new FakeEntitySectionManager();

        // Track section A as empty while manager has pending work in untracked section B.
        accel.entitySectionBucket().markSectionTracked(0, 1, 2, 3);
        checkEq(ServerTickBridge.RESULT_EXECUTED,
            bridge.tickEntitySectionIfNonEmpty(pesm1, 0, 1, 2, 3),
            "empty section A does not suppress manager-wide tick");
        checkEq(1, pesm1.calls, "manager tick ran once for tick 1");

        // Tick-scoped overload runs manager.tick() once per manager per tick.
        checkEq(ServerTickBridge.RESULT_EXECUTED,
            bridge.tickEntitySectionManager(pesm1, 10L), "manager 1 tick 10 executes");
        checkEq(ServerTickBridge.RESULT_SKIPPED,
            bridge.tickEntitySectionManager(pesm1, 10L), "manager 1 tick 10 duplicate skipped");
        checkEq(ServerTickBridge.RESULT_SKIPPED,
            bridge.tickEntitySectionManager(pesm1, 10L), "manager 1 tick 10 third call skipped");
        checkEq(2, pesm1.calls, "manager 1 ticked only once on tick 10");

        checkEq(ServerTickBridge.RESULT_EXECUTED,
            bridge.tickEntitySectionManager(pesm2, 10L), "distinct manager 2 executes on tick 10");
        checkEq(1, pesm2.calls, "manager 2 ticked once on tick 10");

        checkEq(ServerTickBridge.RESULT_EXECUTED,
            bridge.tickEntitySectionManager(pesm1, 11L), "manager 1 tick 11 executes");
        checkEq(3, pesm1.calls, "manager 1 ticked on tick 11");

        // Clock rollback does not suppress execution.
        checkEq(ServerTickBridge.RESULT_EXECUTED,
            bridge.tickEntitySectionManager(pesm1, 5L), "manager 1 executes on clock rollback");
        checkEq(4, pesm1.calls, "manager 1 ticked on rollback");

        // Failure does not record tick as completed.
        pesm1.shouldThrow = true;
        checkEq(ServerTickBridge.RESULT_FAIL_OPEN,
            bridge.tickEntitySectionManager(pesm1, 12L), "throwing manager fails open");
        pesm1.shouldThrow = false;
        checkEq(ServerTickBridge.RESULT_EXECUTED,
            bridge.tickEntitySectionManager(pesm1, 12L), "retry after failure executes on same tick");
        checkEq(6, pesm1.calls, "manager 1 called on failed attempt and retry");

        // Disable/re-enable clears recorded tick state.
        bridge.setEnabled(false);
        checkEq(ServerTickBridge.RESULT_FAIL_OPEN,
            bridge.tickEntitySectionManager(pesm1, 12L), "disabled bridge fails open on manager tick");
        bridge.setEnabled(true);
        checkEq(ServerTickBridge.RESULT_EXECUTED,
            bridge.tickEntitySectionManager(pesm1, 12L), "re-enabled bridge executes tick 12 again");

        // Section-scoped work respects empty-section tracking and handles null/throwing callbacks.
        final AtomicBoolean ran = new AtomicBoolean();
        Runnable work = new Runnable() {
            @Override
            public void run() {
                ran.set(true);
            }
        };
        checkEq(ServerTickBridge.RESULT_SKIPPED,
            bridge.runEntitySectionIfNonEmpty(0, 1, 2, 3, work), "empty section A skips section work");
        check(!ran.get(), "section work did not execute for empty section A");
        checkEq(ServerTickBridge.RESULT_EXECUTED,
            bridge.runEntitySectionIfNonEmpty(0, 9, 2, 3, work), "untracked section B runs section work");
        check(ran.get(), "section work executed for untracked section B");
        checkEq(ServerTickBridge.RESULT_FAIL_OPEN,
            bridge.runEntitySectionIfNonEmpty(0, 9, 2, 3, null), "null section work fails open");
        checkEq(ServerTickBridge.RESULT_FAIL_OPEN,
            bridge.runEntitySectionIfNonEmpty(0, 9, 2, 3, new Runnable() {
                @Override
                public void run() {
                    throw new IllegalStateException("section work boom");
                }
            }), "throwing section work fails open");

        bridge.close();
        accel.onShutdown();
    }

    private static void testServerTickBridgeEntitySectionManagerConcurrentReservation() throws Exception {
        ClassLoader cl = VesselServerAccelTest.class.getClassLoader();
        SymbolTable sym = buildSyntheticServerTickSymbols();
        VesselServerAccel accel = new VesselServerAccel();
        final ServerTickBridge bridge = ServerTickBridge.bind(accel, sym, cl);
        final FakeEntitySectionManager pesm1 = new FakeEntitySectionManager();
        final FakeEntitySectionManager pesm2 = new FakeEntitySectionManager();

        try {
            // 1. Duplicate caller while manager.tick() is in progress skips immediately; only one call runs.
            final CountDownLatch entered1 = new CountDownLatch(1);
            final CountDownLatch release1 = new CountDownLatch(1);
            final AtomicBoolean firstInterrupted = new AtomicBoolean();
            pesm1.onStep = new Runnable() {
                @Override
                public void run() {
                    entered1.countDown();
                    try {
                        if (!release1.await(5L, TimeUnit.SECONDS)) {
                            firstInterrupted.set(true);
                        }
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                        firstInterrupted.set(true);
                    }
                }
            };
            final AtomicInteger firstResult = new AtomicInteger(-99);
            final AtomicReference<Throwable> firstErr = new AtomicReference<Throwable>();
            Thread t1 = new Thread(new Runnable() {
                @Override
                public void run() {
                    try {
                        firstResult.set(bridge.tickEntitySectionManager(pesm1, 100L));
                    } catch (Throwable t) {
                        firstErr.set(t);
                    }
                }
            }, "pesm-tick-1");
            t1.setDaemon(true);
            t1.start();
            check(entered1.await(5L, TimeUnit.SECONDS), "first manager tick entered vanilla hook");

            checkEq(ServerTickBridge.RESULT_SKIPPED,
                bridge.tickEntitySectionManager(pesm1, 100L),
                "concurrent duplicate call on same manager and tick is skipped");
            checkEq(1, pesm1.concurrentCalls.get(), "vanilla tick invoked only once while in progress");

            // Distinct manager on the same tick is not blocked by pesm1's reservation.
            checkEq(ServerTickBridge.RESULT_EXECUTED,
                bridge.tickEntitySectionManager(pesm2, 100L),
                "distinct manager executes concurrently on same tick");
            checkEq(1, pesm2.concurrentCalls.get(), "distinct manager ticked once");

            release1.countDown();
            t1.join(5000L);
            check(!t1.isAlive() && firstErr.get() == null && !firstInterrupted.get(),
                "first manager tick thread completed cleanly");
            checkEq(ServerTickBridge.RESULT_EXECUTED, firstResult.get(), "first caller returned RESULT_EXECUTED");
            checkEq(1, pesm1.concurrentCalls.get(), "manager ticked strictly once for tick 100");
            checkEq(ServerTickBridge.RESULT_SKIPPED,
                bridge.tickEntitySectionManager(pesm1, 100L),
                "post-completion duplicate call on tick 100 is skipped");

            // 2. Failure releases the reservation so a retry can run, while still suppressing in-flight duplicates.
            final CountDownLatch enteredFail = new CountDownLatch(1);
            final CountDownLatch releaseFail = new CountDownLatch(1);
            pesm1.shouldThrow = true;
            pesm1.onStep = new Runnable() {
                @Override
                public void run() {
                    enteredFail.countDown();
                    try {
                        releaseFail.await(5L, TimeUnit.SECONDS);
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                    }
                }
            };
            final AtomicInteger failResult = new AtomicInteger(-99);
            Thread tFail = new Thread(new Runnable() {
                @Override
                public void run() {
                    failResult.set(bridge.tickEntitySectionManager(pesm1, 101L));
                }
            }, "pesm-tick-fail");
            tFail.setDaemon(true);
            tFail.start();
            check(enteredFail.await(5L, TimeUnit.SECONDS), "failing manager tick entered vanilla hook");

            checkEq(ServerTickBridge.RESULT_SKIPPED,
                bridge.tickEntitySectionManager(pesm1, 101L),
                "duplicate skipped while failing tick is still in progress");
            releaseFail.countDown();
            tFail.join(5000L);
            check(!tFail.isAlive(), "failing manager tick thread finished");
            checkEq(ServerTickBridge.RESULT_FAIL_OPEN, failResult.get(), "throwing tick returns RESULT_FAIL_OPEN");

            // Previous completed tick 100 remains recorded; tick 101 reservation is released for retry.
            pesm1.shouldThrow = false;
            pesm1.onStep = null;
            checkEq(ServerTickBridge.RESULT_SKIPPED,
                bridge.tickEntitySectionManager(pesm1, 100L),
                "prior completed tick 100 remains skipped after tick 101 failure");
            checkEq(ServerTickBridge.RESULT_EXECUTED,
                bridge.tickEntitySectionManager(pesm1, 101L),
                "retry executes on tick 101 after failure releases reservation");
            checkEq(3, pesm1.concurrentCalls.get(), "total calls = 100(ok) + 101(fail) + 101(retry)");

            // 3. Error thrown inside manager.tick() propagates and still releases the reservation.
            final AssertionError boom = new AssertionError("synthetic manager error");
            pesm1.onStep = new Runnable() {
                @Override
                public void run() {
                    throw boom;
                }
            };
            boolean caughtError = false;
            try {
                bridge.tickEntitySectionManager(pesm1, 102L);
            } catch (AssertionError e) {
                caughtError = (e == boom);
            }
            check(caughtError, "Error propagates out of tickEntitySectionManager");
            pesm1.onStep = null;
            checkEq(ServerTickBridge.RESULT_EXECUTED,
                bridge.tickEntitySectionManager(pesm1, 102L),
                "retry executes on tick 102 after Error releases reservation");

            // 4. Re-entrant call for the same (manager, tick) skips instead of double-ticking.
            final AtomicInteger reentrantResult = new AtomicInteger(-99);
            pesm1.onStep = new Runnable() {
                @Override
                public void run() {
                    reentrantResult.set(bridge.tickEntitySectionManager(pesm1, 103L));
                }
            };
            checkEq(ServerTickBridge.RESULT_EXECUTED,
                bridge.tickEntitySectionManager(pesm1, 103L),
                "outer re-entrant tick executes once");
            checkEq(ServerTickBridge.RESULT_SKIPPED,
                reentrantResult.get(),
                "inner re-entrant tick skips while outer is in flight");
            pesm1.onStep = null;
        } finally {
            pesm1.onStep = null;
            pesm1.shouldThrow = false;
            bridge.close();
            accel.onShutdown();
        }
    }

    private static void testServerTickBridgeDisableKeepsLiveReservationAndOrdersCompletions()
            throws Exception {
        ClassLoader cl = VesselServerAccelTest.class.getClassLoader();
        SymbolTable sym = buildSyntheticServerTickSymbols();
        VesselServerAccel accel = new VesselServerAccel();
        final ServerTickBridge bridge = ServerTickBridge.bind(accel, sym, cl);
        final FakeEntitySectionManager pesm1 = new FakeEntitySectionManager();
        final FakeEntitySectionManager pesm2 = new FakeEntitySectionManager();

        try {
            // 1. Disabling and re-enabling keeps a live in-flight reservation so the same
            // (manager, tick) cannot execute concurrently, while letting a fresh tick run once
            // the original call exits.
            final CountDownLatch entered = new CountDownLatch(1);
            final CountDownLatch release = new CountDownLatch(1);
            final AtomicInteger activeInside = new AtomicInteger();
            final AtomicInteger maxConcurrent = new AtomicInteger();
            final AtomicBoolean timedOut = new AtomicBoolean();
            pesm1.onStep = new Runnable() {
                @Override
                public void run() {
                    int now = activeInside.incrementAndGet();
                    while (true) {
                        int prev = maxConcurrent.get();
                        if (now <= prev || maxConcurrent.compareAndSet(prev, now)) {
                            break;
                        }
                    }
                    try {
                        entered.countDown();
                        if (!release.await(5L, TimeUnit.SECONDS)) {
                            timedOut.set(true);
                        }
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                        timedOut.set(true);
                    } finally {
                        activeInside.decrementAndGet();
                    }
                }
            };
            final AtomicInteger firstResult = new AtomicInteger(-99);
            final AtomicReference<Throwable> firstErr = new AtomicReference<Throwable>();
            Thread t1 = new Thread(new Runnable() {
                @Override
                public void run() {
                    try {
                        firstResult.set(bridge.tickEntitySectionManager(pesm1, 10L));
                    } catch (Throwable t) {
                        firstErr.set(t);
                    }
                }
            }, "pesm-disable-reenable-1");
            t1.setDaemon(true);
            t1.start();
            try {
                check(entered.await(5L, TimeUnit.SECONDS), "first tick 10 entered vanilla hook");

                bridge.setEnabled(false);
                checkEq(ServerTickBridge.RESULT_FAIL_OPEN,
                    bridge.tickEntitySectionManager(pesm1, 10L),
                    "disabled bridge fails open while tick 10 is in flight");
                bridge.setEnabled(true);

                checkEq(ServerTickBridge.RESULT_SKIPPED,
                    bridge.tickEntitySectionManager(pesm1, 10L),
                    "re-enabled bridge skips duplicate tick 10 while original call is still running");
                checkEq(1, pesm1.concurrentCalls.get(), "only the original tick 10 entered vanilla");
                checkEq(1, maxConcurrent.get(), "no concurrent entry into manager.tick()");

                checkEq(ServerTickBridge.RESULT_EXECUTED,
                    bridge.tickEntitySectionManager(pesm2, 10L),
                    "distinct manager still runs on tick 10 after disable/re-enable");
            } finally {
                release.countDown();
                t1.join(5000L);
            }
            check(!t1.isAlive() && firstErr.get() == null && !timedOut.get(),
                "original tick 10 thread exited cleanly");
            checkEq(ServerTickBridge.RESULT_EXECUTED, firstResult.get(),
                "original tick 10 returned RESULT_EXECUTED");
            checkEq(1, maxConcurrent.get(), "max concurrency stayed 1 across disable/re-enable");

            // The stale generation completion was discarded, so a fresh tick 10 runs after exit.
            pesm1.onStep = null;
            checkEq(ServerTickBridge.RESULT_EXECUTED,
                bridge.tickEntitySectionManager(pesm1, 10L),
                "fresh tick 10 executes after original call exits post disable/re-enable");
            checkEq(2, pesm1.concurrentCalls.get(), "fresh tick 10 ran once");
            checkEq(ServerTickBridge.RESULT_SKIPPED,
                bridge.tickEntitySectionManager(pesm1, 10L),
                "subsequent tick 10 in new generation is deduplicated");

            // 2. Overlapping ticks do not let an older completion overwrite a newer completion
            // (re-entrant case).
            final AtomicInteger innerResult = new AtomicInteger(-99);
            final AtomicBoolean firedInner = new AtomicBoolean();
            pesm1.onStep = new Runnable() {
                @Override
                public void run() {
                    if (firedInner.compareAndSet(false, true)) {
                        innerResult.set(bridge.tickEntitySectionManager(pesm1, 21L));
                    }
                }
            };
            checkEq(ServerTickBridge.RESULT_EXECUTED,
                bridge.tickEntitySectionManager(pesm1, 20L),
                "outer tick 20 executes");
            checkEq(ServerTickBridge.RESULT_EXECUTED,
                innerResult.get(),
                "nested tick 21 executes");
            pesm1.onStep = null;
            checkEq(ServerTickBridge.RESULT_SKIPPED,
                bridge.tickEntitySectionManager(pesm1, 21L),
                "tick 21 remains skipped after older tick 20 finishes");

            // 3. Overlapping ticks across threads: older completion ignored, newer stays recorded.
            final CountDownLatch entered30 = new CountDownLatch(1);
            final CountDownLatch release30 = new CountDownLatch(1);
            final AtomicBoolean block30 = new AtomicBoolean(true);
            pesm1.onStep = new Runnable() {
                @Override
                public void run() {
                    if (block30.compareAndSet(true, false)) {
                        entered30.countDown();
                        try {
                            if (!release30.await(5L, TimeUnit.SECONDS)) {
                                timedOut.set(true);
                            }
                        } catch (InterruptedException e) {
                            Thread.currentThread().interrupt();
                            timedOut.set(true);
                        }
                    }
                }
            };
            final AtomicInteger res30 = new AtomicInteger(-99);
            final AtomicReference<Throwable> err30 = new AtomicReference<Throwable>();
            Thread t30 = new Thread(new Runnable() {
                @Override
                public void run() {
                    try {
                        res30.set(bridge.tickEntitySectionManager(pesm1, 30L));
                    } catch (Throwable t) {
                        err30.set(t);
                    }
                }
            }, "pesm-overlap-30");
            t30.setDaemon(true);
            t30.start();
            try {
                check(entered30.await(5L, TimeUnit.SECONDS), "tick 30 entered hook");
                checkEq(ServerTickBridge.RESULT_EXECUTED,
                    bridge.tickEntitySectionManager(pesm1, 31L),
                    "newer tick 31 finishes while tick 30 is in flight");
            } finally {
                release30.countDown();
                t30.join(5000L);
            }
            check(!t30.isAlive() && err30.get() == null && !timedOut.get(),
                "tick 30 exited cleanly");
            checkEq(ServerTickBridge.RESULT_EXECUTED, res30.get(), "tick 30 returned RESULT_EXECUTED");
            pesm1.onStep = null;
            checkEq(ServerTickBridge.RESULT_SKIPPED,
                bridge.tickEntitySectionManager(pesm1, 31L),
                "concurrently overlapping older tick 30 does not undo tick 31 completion");

            // 4. Intentional clock rollback still executes and records when reserved later.
            checkEq(ServerTickBridge.RESULT_EXECUTED,
                bridge.tickEntitySectionManager(pesm1, 5L),
                "intentional clock rollback to tick 5 executes");
            checkEq(ServerTickBridge.RESULT_SKIPPED,
                bridge.tickEntitySectionManager(pesm1, 5L),
                "rollback tick 5 is deduplicated after completion");

            // 5. Overlapping rollback: a later-reserved rollback survives an earlier tick finishing.
            final CountDownLatch entered40 = new CountDownLatch(1);
            final CountDownLatch release40 = new CountDownLatch(1);
            final AtomicBoolean block40 = new AtomicBoolean(true);
            pesm1.onStep = new Runnable() {
                @Override
                public void run() {
                    if (block40.compareAndSet(true, false)) {
                        entered40.countDown();
                        try {
                            if (!release40.await(5L, TimeUnit.SECONDS)) {
                                timedOut.set(true);
                            }
                        } catch (InterruptedException e) {
                            Thread.currentThread().interrupt();
                            timedOut.set(true);
                        }
                    }
                }
            };
            Thread t40 = new Thread(new Runnable() {
                @Override
                public void run() {
                    bridge.tickEntitySectionManager(pesm1, 40L);
                }
            }, "pesm-overlap-rollback-40");
            t40.setDaemon(true);
            t40.start();
            try {
                check(entered40.await(5L, TimeUnit.SECONDS), "tick 40 entered hook");
                checkEq(ServerTickBridge.RESULT_EXECUTED,
                    bridge.tickEntitySectionManager(pesm1, 12L),
                    "later-reserved rollback tick 12 executes");
            } finally {
                release40.countDown();
                t40.join(5000L);
            }
            pesm1.onStep = null;
            check(!t40.isAlive() && !timedOut.get(), "tick 40 exited cleanly");
            checkEq(ServerTickBridge.RESULT_SKIPPED,
                bridge.tickEntitySectionManager(pesm1, 12L),
                "older tick 40 completion does not overwrite later-reserved rollback tick 12");

            // 6. A failed newer reservation does not prevent an older completion from recording.
            final CountDownLatch entered50 = new CountDownLatch(1);
            final CountDownLatch release50 = new CountDownLatch(1);
            final AtomicBoolean block50 = new AtomicBoolean(true);
            pesm1.onStep = new Runnable() {
                @Override
                public void run() {
                    if (block50.compareAndSet(true, false)) {
                        entered50.countDown();
                        try {
                            if (!release50.await(5L, TimeUnit.SECONDS)) {
                                timedOut.set(true);
                            }
                        } catch (InterruptedException e) {
                            Thread.currentThread().interrupt();
                            timedOut.set(true);
                        }
                    } else {
                        throw new IllegalStateException("newer tick failed");
                    }
                }
            };
            Thread t50 = new Thread(new Runnable() {
                @Override
                public void run() {
                    bridge.tickEntitySectionManager(pesm1, 50L);
                }
            }, "pesm-overlap-fail-50");
            t50.setDaemon(true);
            t50.start();
            try {
                check(entered50.await(5L, TimeUnit.SECONDS), "tick 50 entered hook");
                checkEq(ServerTickBridge.RESULT_FAIL_OPEN,
                    bridge.tickEntitySectionManager(pesm1, 51L),
                    "failing newer tick 51 fails open");
            } finally {
                release50.countDown();
                t50.join(5000L);
            }
            pesm1.onStep = null;
            check(!t50.isAlive() && !timedOut.get(), "tick 50 exited cleanly");
            checkEq(ServerTickBridge.RESULT_SKIPPED,
                bridge.tickEntitySectionManager(pesm1, 50L),
                "tick 50 still records after newer tick 51 failed");
            checkEq(ServerTickBridge.RESULT_EXECUTED,
                bridge.tickEntitySectionManager(pesm1, 51L),
                "failed tick 51 can retry cleanly");
        } finally {
            pesm1.onStep = null;
            pesm1.shouldThrow = false;
            bridge.close();
            accel.onShutdown();
        }
    }

    private static void checkThrowsIae(Runnable action, String label) {
        try {
            action.run();
            failed++;
            System.err.println("FAIL [" + label + "]: expected IllegalArgumentException");
        } catch (IllegalArgumentException expected) {
            passed++;
        }
    }

    private static void check(boolean condition, String label) {
        if (condition) {
            passed++;
        } else {
            failed++;
            System.err.println("FAIL [" + label + "]");
        }
    }

    private static void checkEq(long expected, long actual, String label) {
        if (expected == actual) {
            passed++;
        } else {
            failed++;
            System.err.println("FAIL [" + label + "]: expected=" + expected + " actual=" + actual);
        }
    }
}
