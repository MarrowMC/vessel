package com.marrow.hostcore;

import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import java.util.concurrent.locks.LockSupport;

/**
 * Adaptive window-aware frame pacer and dirty-tracked render-factor invalidation cache.
 *
 * <p>Provides two pure Java 8, zero-dependency primitives for Minecraft 1.7.10, 1.21.1, and 26.1.2:
 * <ul>
 *   <li>A lock-free frame pacer ({@link #computeTargetSleepNs(long)}) that adapts target frame
 *       rates across focused, unfocused, minimized, hovered, idle, battery, and world-loading
 *       states, wakes immediately on focus/hover/input (including unparking a sleeping render
 *       thread), and strictly returns {@code 0} whenever {@code benchmarkMode} is enabled.</li>
 *   <li>{@link RenderFactorCache}: a zero-allocation dirty tracker for per-frame {@code lightmap},
 *       {@code skyColor}, {@code fogColor}, {@code cloudColor}, {@code sunAngle}, and
 *       {@code debugText} computations keyed on exact IEEE-754 input bit tuples (with
 *       {@code -0.0} normalized to {@code +0.0}) and instant invalidation on dimension switch,
 *       resource reload, or shaderpack change.</li>
 * </ul>
 */
public final class VesselDynamicFramePacer {
    /** Default focused FPS cap ({@code 0} means uncapped). */
    public static final int DEFAULT_FOCUSED_FPS = 0;
    /** Default unfocused FPS cap. */
    public static final int DEFAULT_UNFOCUSED_FPS = 15;
    /** Default minimized FPS cap. */
    public static final int DEFAULT_MINIMIZED_FPS = 1;
    /** Default idle FPS cap when focused without input. */
    public static final int DEFAULT_IDLE_FPS = 30;
    /** Default FPS cap applied on battery power ({@code 0} disables extra battery capping). */
    public static final int DEFAULT_BATTERY_FPS = 60;
    /** Default FPS cap while a world is loading ({@code 0} means uncapped). */
    public static final int DEFAULT_WORLD_LOADING_FPS = 0;
    /** Default elapsed seconds without input before entering idle pacing. */
    public static final double DEFAULT_IDLE_THRESHOLD_SECONDS = 60.0d;

    private static final long NANOS_PER_SECOND = 1_000_000_000L;
    private static final long PARK_SPIN_TAIL_NS = 500_000L;
    private static final long MAX_PARK_SLICE_NS = 50_000_000L;

    /** Immutable snapshot of exact frame pacer and render-factor cache counters. */
    public static final class PacerStats {
        private final long framesEvaluated;
        private final long framesThrottled;
        private final long lightmapSkips;
        private final long lightmapRecomputes;
        private final long skySkips;
        private final long fogSkips;

        PacerStats(
            long framesEvaluated,
            long framesThrottled,
            long lightmapSkips,
            long lightmapRecomputes,
            long skySkips,
            long fogSkips
        ) {
            this.framesEvaluated = framesEvaluated;
            this.framesThrottled = framesThrottled;
            this.lightmapSkips = lightmapSkips;
            this.lightmapRecomputes = lightmapRecomputes;
            this.skySkips = skySkips;
            this.fogSkips = fogSkips;
        }

        /** Total frames evaluated by {@link #computeTargetSleepNs(long)}. */
        public long framesEvaluated() { return framesEvaluated; }
        /** Frames for which {@link #computeTargetSleepNs(long)} returned a positive sleep duration. */
        public long framesThrottled() { return framesThrottled; }
        /** Lightmap update checks skipped because quantized inputs were unchanged. */
        public long lightmapSkips() { return lightmapSkips; }
        /** Lightmap update checks that required recomputation. */
        public long lightmapRecomputes() { return lightmapRecomputes; }
        /** Sky color checks skipped because quantized inputs were unchanged. */
        public long skySkips() { return skySkips; }
        /** Fog color checks skipped because quantized inputs were unchanged. */
        public long fogSkips() { return fogSkips; }

        @Override
        public boolean equals(Object obj) {
            if (this == obj) {
                return true;
            }
            if (!(obj instanceof PacerStats)) {
                return false;
            }
            PacerStats other = (PacerStats) obj;
            return framesEvaluated == other.framesEvaluated
                && framesThrottled == other.framesThrottled
                && lightmapSkips == other.lightmapSkips
                && lightmapRecomputes == other.lightmapRecomputes
                && skySkips == other.skySkips
                && fogSkips == other.fogSkips;
        }

        @Override
        public int hashCode() {
            int h = Long.hashCode(framesEvaluated);
            h = 31 * h + Long.hashCode(framesThrottled);
            h = 31 * h + Long.hashCode(lightmapSkips);
            h = 31 * h + Long.hashCode(lightmapRecomputes);
            h = 31 * h + Long.hashCode(skySkips);
            h = 31 * h + Long.hashCode(fogSkips);
            return h;
        }

        @Override
        public String toString() {
            return "PacerStats{framesEvaluated=" + framesEvaluated
                + ", framesThrottled=" + framesThrottled
                + ", lightmapSkips=" + lightmapSkips
                + ", lightmapRecomputes=" + lightmapRecomputes
                + ", skySkips=" + skySkips
                + ", fogSkips=" + fogSkips + "}";
        }
    }

    /**
     * Thread-safe dirty tracker for expensive per-frame vanilla render factors.
     *
     * <p>Continuous float and double inputs are keyed using exact IEEE-754 bit representations
     * ({@link Float#floatToIntBits(float)} and {@link Double#doubleToLongBits(double)}) with
     * {@code -0.0} normalized to {@code +0.0}, preserving exact output parity across rounding
     * boundaries. Any {@code NaN} input fails safe by invalidating that factor and returning
     * {@code true}. Once {@link #setCachedLightmapTexId(int)} is used, the lightmap key and
     * texture ID are published atomically inside one immutable {@code CachedEntry} so readers
     * cannot skip recomputation and observe a previous texture ID.
     */
    public static final class RenderFactorCache {
        /** Legacy quantization scale constant retained for API compatibility ({@code 2^16}). */
        public static final double QUANTIZATION_SCALE = 65_536.0d;

        private static final int BIT_SKY = 1 << 1;
        private static final int BIT_FOG = 1 << 2;
        private static final int BIT_CLOUD = 1 << 3;
        private static final int BIT_SUN_ANGLE = 1 << 4;
        private static final int BIT_DEBUG_TEXT = 1 << 5;

        private static final class LightmapKey {
            final int dim;
            final long worldTime;
            final int rainBits;
            final int thunderBits;
            final int gammaBits;
            final int nightVisionBits;
            final int darknessBits;
            final int skyFlash;

            LightmapKey(
                int dim,
                long worldTime,
                int rainBits,
                int thunderBits,
                int gammaBits,
                int nightVisionBits,
                int darknessBits,
                int skyFlash
            ) {
                this.dim = dim;
                this.worldTime = worldTime;
                this.rainBits = rainBits;
                this.thunderBits = thunderBits;
                this.gammaBits = gammaBits;
                this.nightVisionBits = nightVisionBits;
                this.darknessBits = darknessBits;
                this.skyFlash = skyFlash;
            }

            boolean matches(
                int targetDim,
                long targetWorldTime,
                int targetRainBits,
                int targetThunderBits,
                int targetGammaBits,
                int targetNightVisionBits,
                int targetDarknessBits,
                int targetSkyFlash
            ) {
                return dim == targetDim
                    && worldTime == targetWorldTime
                    && rainBits == targetRainBits
                    && thunderBits == targetThunderBits
                    && gammaBits == targetGammaBits
                    && nightVisionBits == targetNightVisionBits
                    && darknessBits == targetDarknessBits
                    && skyFlash == targetSkyFlash;
            }
        }

        private static final class CachedEntry {
            final LightmapKey key;
            final int texId;
            final boolean hasTexId;

            CachedEntry(LightmapKey key, int texId, boolean hasTexId) {
                this.key = key;
                this.texId = texId;
                this.hasTexId = hasTexId;
            }
        }

        private static final class PendingLightmap {
            final LightmapKey key;
            final long epoch;

            PendingLightmap(LightmapKey key, long epoch) {
                this.key = key;
                this.epoch = epoch;
            }
        }

        private int validMask;
        private boolean hasDimension;
        private int lastDimension;
        private long invalidationEpoch;
        private long lightmapEpoch;
        private boolean tracksLightmapTexId;
        private PendingLightmap lastPendingLightmap;
        private final ThreadLocal<PendingLightmap> pendingLightmap = new ThreadLocal<PendingLightmap>();
        private volatile CachedEntry cachedLightmap;
        private volatile int lastLightmapTexId;

        // Cached exact-bit tuples for skyColor.
        private int skyDim;
        private long skyWorldTime;
        private int skyRain;
        private int skyThunder;
        private int skyFlash;
        private int skyChunkX;
        private int skyChunkY;
        private int skyChunkZ;
        private long skyBiomeHash;
        private long skyCameraY;

        // Cached exact-bit tuples for fogColor.
        private int fogDim;
        private long fogWorldTime;
        private int fogRain;
        private int fogThunder;
        private int fogNightVision;
        private int fogDarkness;
        private int fogSkyFlash;
        private int fogChunkX;
        private int fogChunkY;
        private int fogChunkZ;
        private long fogBiomeHash;
        private long fogCameraY;

        // Cached exact-bit tuples for cloudColor.
        private int cloudDim;
        private long cloudWorldTime;
        private int cloudRain;
        private int cloudThunder;
        private int cloudSkyFlash;

        // Cached exact-bit tuples for sunAngle.
        private int sunDim;
        private long sunWorldTime;
        private int sunPartialTick;

        // Cached exact-bit tuples for debugText.
        private int dbgDim;
        private long dbgWorldTime;
        private int dbgChunkX;
        private int dbgChunkY;
        private int dbgChunkZ;
        private long dbgBiomeHash;
        private long dbgCameraY;
        private long dbgExtraHash;

        // Optional cached computed outputs.
        private int cachedSkyColor;
        private int cachedFogColor;
        private int cachedCloudColor;
        private float cachedSunAngle;
        private String cachedDebugText;

        // Exact hit/miss counters.
        private long lightmapSkips;
        private long lightmapRecomputes;
        private long skySkips;
        private long skyRecomputes;
        private long fogSkips;
        private long fogRecomputes;
        private long cloudSkips;
        private long cloudRecomputes;
        private long sunAngleSkips;
        private long sunAngleRecomputes;
        private long debugTextSkips;
        private long debugTextRecomputes;

        /** Creates an empty cache with all render factors initially dirty. */
        public RenderFactorCache() {
        }

        /**
         * Invalidates all cached render factors immediately and increments
         * {@link #invalidationEpoch()}.
         */
        public synchronized void invalidateAll() {
            validMask = 0;
            cachedLightmap = null;
            lightmapEpoch++;
            lastPendingLightmap = null;
            cachedDebugText = null;
            invalidationEpoch++;
        }

        /** Invalidates all cached factors when switching to a different dimension. */
        public synchronized void onDimensionChange(int newDimension) {
            if (!hasDimension || lastDimension != newDimension) {
                hasDimension = true;
                lastDimension = newDimension;
                invalidateAll();
            }
        }

        /** Invalidates all cached factors when client resources are reloaded. */
        public synchronized void onResourceReload() {
            invalidateAll();
        }

        /** Invalidates all cached factors when the active shaderpack changes or reloads. */
        public synchronized void onShaderPackChange() {
            invalidateAll();
        }

        /** Marks only the lightmap cache entry dirty. */
        public synchronized void invalidateLightmap() {
            cachedLightmap = null;
            lightmapEpoch++;
            lastPendingLightmap = null;
        }
        /** Marks only the sky color cache entry dirty. */
        public synchronized void invalidateSkyColor() { validMask &= ~BIT_SKY; }
        /** Marks only the fog color cache entry dirty. */
        public synchronized void invalidateFogColor() { validMask &= ~BIT_FOG; }
        /** Marks only the cloud color cache entry dirty. */
        public synchronized void invalidateCloudColor() { validMask &= ~BIT_CLOUD; }
        /** Marks only the sun angle cache entry dirty. */
        public synchronized void invalidateSunAngle() { validMask &= ~BIT_SUN_ANGLE; }

        /** Marks only the debug text cache entry dirty and clears the cached string. */
        public synchronized void invalidateDebugText() {
            validMask &= ~BIT_DEBUG_TEXT;
            cachedDebugText = null;
        }

        /** Returns the monotonic count of {@link #invalidateAll()} calls. */
        public synchronized long invalidationEpoch() { return invalidationEpoch; }

        /** Returns {@code true} if the lightmap must be recomputed for the given inputs. */
        public synchronized boolean shouldRecomputeLightmap(
            int dimension,
            long worldTime,
            float rainLevel,
            float thunderLevel,
            float gamma,
            float nightVision,
            float darkness,
            int skyFlash
        ) {
            trackDimension(dimension);
            if (Float.isNaN(rainLevel)
                || Float.isNaN(thunderLevel)
                || Float.isNaN(gamma)
                || Float.isNaN(nightVision)
                || Float.isNaN(darkness)) {
                cachedLightmap = null;
                lightmapEpoch++;
                lastPendingLightmap = null;
                pendingLightmap.remove();
                lightmapRecomputes++;
                return true;
            }
            int kRain = floatKey(rainLevel);
            int kThunder = floatKey(thunderLevel);
            int kGamma = floatKey(gamma);
            int kNightVision = floatKey(nightVision);
            int kDarkness = floatKey(darkness);
            CachedEntry entry = cachedLightmap;
            if (entry != null
                && entry.key.matches(
                    dimension, worldTime, kRain, kThunder, kGamma, kNightVision, kDarkness, skyFlash
                )) {
                pendingLightmap.remove();
                lightmapSkips++;
                return false;
            }
            LightmapKey key = new LightmapKey(
                dimension, worldTime, kRain, kThunder, kGamma, kNightVision, kDarkness, skyFlash
            );
            PendingLightmap pending = new PendingLightmap(key, lightmapEpoch);
            pendingLightmap.set(pending);
            lastPendingLightmap = pending;
            if (!tracksLightmapTexId) {
                cachedLightmap = new CachedEntry(key, lastLightmapTexId, false);
            }
            lightmapRecomputes++;
            return true;
        }

        /** Returns {@code true} if the sky color must be recomputed for the given inputs. */
        public synchronized boolean shouldRecomputeSkyColor(
            int dimension,
            long worldTime,
            float rainLevel,
            float thunderLevel,
            int skyFlash,
            int playerChunkX,
            int playerChunkY,
            int playerChunkZ,
            long biomeHash,
            double cameraY
        ) {
            trackDimension(dimension);
            if (Float.isNaN(rainLevel) || Float.isNaN(thunderLevel) || Double.isNaN(cameraY)) {
                validMask &= ~BIT_SKY;
                skyRecomputes++;
                return true;
            }
            int qRain = floatKey(rainLevel);
            int qThunder = floatKey(thunderLevel);
            long qCameraY = doubleKey(cameraY);
            if ((validMask & BIT_SKY) != 0
                && skyDim == dimension
                && skyWorldTime == worldTime
                && skyRain == qRain
                && skyThunder == qThunder
                && this.skyFlash == skyFlash
                && skyChunkX == playerChunkX
                && skyChunkY == playerChunkY
                && skyChunkZ == playerChunkZ
                && skyBiomeHash == biomeHash
                && skyCameraY == qCameraY) {
                skySkips++;
                return false;
            }
            skyDim = dimension;
            skyWorldTime = worldTime;
            skyRain = qRain;
            skyThunder = qThunder;
            this.skyFlash = skyFlash;
            skyChunkX = playerChunkX;
            skyChunkY = playerChunkY;
            skyChunkZ = playerChunkZ;
            skyBiomeHash = biomeHash;
            skyCameraY = qCameraY;
            validMask |= BIT_SKY;
            skyRecomputes++;
            return true;
        }

        /** Returns {@code true} if the fog color must be recomputed for the given inputs. */
        public synchronized boolean shouldRecomputeFogColor(
            int dimension,
            long worldTime,
            float rainLevel,
            float thunderLevel,
            float nightVision,
            float darkness,
            int skyFlash,
            int playerChunkX,
            int playerChunkY,
            int playerChunkZ,
            long biomeHash,
            double cameraY
        ) {
            trackDimension(dimension);
            if (Float.isNaN(rainLevel)
                || Float.isNaN(thunderLevel)
                || Float.isNaN(nightVision)
                || Float.isNaN(darkness)
                || Double.isNaN(cameraY)) {
                validMask &= ~BIT_FOG;
                fogRecomputes++;
                return true;
            }
            int qRain = floatKey(rainLevel);
            int qThunder = floatKey(thunderLevel);
            int qNightVision = floatKey(nightVision);
            int qDarkness = floatKey(darkness);
            long qCameraY = doubleKey(cameraY);
            if ((validMask & BIT_FOG) != 0
                && fogDim == dimension
                && fogWorldTime == worldTime
                && fogRain == qRain
                && fogThunder == qThunder
                && fogNightVision == qNightVision
                && fogDarkness == qDarkness
                && fogSkyFlash == skyFlash
                && fogChunkX == playerChunkX
                && fogChunkY == playerChunkY
                && fogChunkZ == playerChunkZ
                && fogBiomeHash == biomeHash
                && fogCameraY == qCameraY) {
                fogSkips++;
                return false;
            }
            fogDim = dimension;
            fogWorldTime = worldTime;
            fogRain = qRain;
            fogThunder = qThunder;
            fogNightVision = qNightVision;
            fogDarkness = qDarkness;
            fogSkyFlash = skyFlash;
            fogChunkX = playerChunkX;
            fogChunkY = playerChunkY;
            fogChunkZ = playerChunkZ;
            fogBiomeHash = biomeHash;
            fogCameraY = qCameraY;
            validMask |= BIT_FOG;
            fogRecomputes++;
            return true;
        }

        /** Returns {@code true} if the cloud color must be recomputed for the given inputs. */
        public synchronized boolean shouldRecomputeCloudColor(
            int dimension,
            long worldTime,
            float rainLevel,
            float thunderLevel,
            int skyFlash
        ) {
            trackDimension(dimension);
            if (Float.isNaN(rainLevel) || Float.isNaN(thunderLevel)) {
                validMask &= ~BIT_CLOUD;
                cloudRecomputes++;
                return true;
            }
            int qRain = floatKey(rainLevel);
            int qThunder = floatKey(thunderLevel);
            if ((validMask & BIT_CLOUD) != 0
                && cloudDim == dimension
                && cloudWorldTime == worldTime
                && cloudRain == qRain
                && cloudThunder == qThunder
                && cloudSkyFlash == skyFlash) {
                cloudSkips++;
                return false;
            }
            cloudDim = dimension;
            cloudWorldTime = worldTime;
            cloudRain = qRain;
            cloudThunder = qThunder;
            cloudSkyFlash = skyFlash;
            validMask |= BIT_CLOUD;
            cloudRecomputes++;
            return true;
        }

        /** Returns {@code true} if the sun angle must be recomputed for {@code (dimension, worldTime)}. */
        public synchronized boolean shouldRecomputeSunAngle(int dimension, long worldTime) {
            return shouldRecomputeSunAngle(dimension, worldTime, 0.0f);
        }

        /**
         * Returns {@code true} if the sun angle must be recomputed for
         * {@code (dimension, worldTime, partialTick)}.
         */
        public synchronized boolean shouldRecomputeSunAngle(int dimension, long worldTime, float partialTick) {
            trackDimension(dimension);
            if (Float.isNaN(partialTick)) {
                validMask &= ~BIT_SUN_ANGLE;
                sunAngleRecomputes++;
                return true;
            }
            int qPartial = floatKey(partialTick);
            if ((validMask & BIT_SUN_ANGLE) != 0
                && sunDim == dimension
                && sunWorldTime == worldTime
                && sunPartialTick == qPartial) {
                sunAngleSkips++;
                return false;
            }
            sunDim = dimension;
            sunWorldTime = worldTime;
            sunPartialTick = qPartial;
            validMask |= BIT_SUN_ANGLE;
            sunAngleRecomputes++;
            return true;
        }

        /** Returns {@code true} if formatted debug overlay text must be recomputed. */
        public synchronized boolean shouldRecomputeDebugText(
            int dimension,
            long worldTime,
            int playerChunkX,
            int playerChunkY,
            int playerChunkZ,
            long biomeHash,
            double cameraY
        ) {
            return shouldRecomputeDebugText(
                dimension, worldTime, playerChunkX, playerChunkY, playerChunkZ, biomeHash, cameraY, 0L);
        }

        /**
         * Returns {@code true} if formatted debug overlay text must be recomputed, incorporating
         * an additional caller-supplied state hash (for example FPS or facing).
         */
        public synchronized boolean shouldRecomputeDebugText(
            int dimension,
            long worldTime,
            int playerChunkX,
            int playerChunkY,
            int playerChunkZ,
            long biomeHash,
            double cameraY,
            long extraStateHash
        ) {
            trackDimension(dimension);
            if (Double.isNaN(cameraY)) {
                validMask &= ~BIT_DEBUG_TEXT;
                cachedDebugText = null;
                debugTextRecomputes++;
                return true;
            }
            long qCameraY = doubleKey(cameraY);
            if ((validMask & BIT_DEBUG_TEXT) != 0
                && dbgDim == dimension
                && dbgWorldTime == worldTime
                && dbgChunkX == playerChunkX
                && dbgChunkY == playerChunkY
                && dbgChunkZ == playerChunkZ
                && dbgBiomeHash == biomeHash
                && dbgCameraY == qCameraY
                && dbgExtraHash == extraStateHash) {
                debugTextSkips++;
                return false;
            }
            dbgDim = dimension;
            dbgWorldTime = worldTime;
            dbgChunkX = playerChunkX;
            dbgChunkY = playerChunkY;
            dbgChunkZ = playerChunkZ;
            dbgBiomeHash = biomeHash;
            dbgCameraY = qCameraY;
            dbgExtraHash = extraStateHash;
            validMask |= BIT_DEBUG_TEXT;
            debugTextRecomputes++;
            return true;
        }

        /**
         * Stores the last uploaded lightmap OpenGL texture ID and publishes it atomically alongside
         * the matching pending lightmap key inside one immutable {@code CachedEntry}.
         */
        public synchronized void setCachedLightmapTexId(int textureId) {
            tracksLightmapTexId = true;
            lastLightmapTexId = textureId;
            PendingLightmap pending = pendingLightmap.get();
            pendingLightmap.remove();
            if (pending != null) {
                if (pending.epoch == lightmapEpoch) {
                    cachedLightmap = new CachedEntry(pending.key, textureId, true);
                    if (lastPendingLightmap == pending) {
                        lastPendingLightmap = null;
                    }
                }
                return;
            }
            PendingLightmap fallback = lastPendingLightmap;
            if (fallback != null && fallback.epoch == lightmapEpoch) {
                cachedLightmap = new CachedEntry(fallback.key, textureId, true);
                lastPendingLightmap = null;
                return;
            }
            CachedEntry existing = cachedLightmap;
            if (existing != null) {
                cachedLightmap = new CachedEntry(existing.key, textureId, true);
            }
        }

        /** Returns the last stored lightmap OpenGL texture ID. */
        public int cachedLightmapTexId() {
            CachedEntry entry = cachedLightmap;
            if (entry != null && entry.hasTexId) {
                return entry.texId;
            }
            return lastLightmapTexId;
        }
        /** Stores the last packed sky color (ARGB/RGB). */
        public synchronized void setCachedSkyColor(int packedColor) { cachedSkyColor = packedColor; }
        /** Returns the last stored packed sky color. */
        public synchronized int cachedSkyColor() { return cachedSkyColor; }
        /** Stores the last packed fog color (ARGB/RGB). */
        public synchronized void setCachedFogColor(int packedColor) { cachedFogColor = packedColor; }
        /** Returns the last stored packed fog color. */
        public synchronized int cachedFogColor() { return cachedFogColor; }
        /** Stores the last packed cloud color (ARGB/RGB). */
        public synchronized void setCachedCloudColor(int packedColor) { cachedCloudColor = packedColor; }
        /** Returns the last stored packed cloud color. */
        public synchronized int cachedCloudColor() { return cachedCloudColor; }
        /** Stores the last computed sun angle in radians. */
        public synchronized void setCachedSunAngle(float radians) { cachedSunAngle = radians; }
        /** Returns the last stored sun angle in radians. */
        public synchronized float cachedSunAngle() { return cachedSunAngle; }
        /** Stores the last formatted debug text string. */
        public synchronized void setCachedDebugText(String text) { cachedDebugText = text; }
        /** Returns the last stored formatted debug text string, or {@code null} after invalidation. */
        public synchronized String cachedDebugText() { return cachedDebugText; }

        /** Returns cumulative skipped lightmap updates. */
        public synchronized long lightmapSkips() { return lightmapSkips; }
        /** Returns cumulative lightmap recomputations. */
        public synchronized long lightmapRecomputes() { return lightmapRecomputes; }
        /** Returns cumulative skipped sky color updates. */
        public synchronized long skySkips() { return skySkips; }
        /** Returns cumulative sky color recomputations. */
        public synchronized long skyRecomputes() { return skyRecomputes; }
        /** Returns cumulative skipped fog color updates. */
        public synchronized long fogSkips() { return fogSkips; }
        /** Returns cumulative fog color recomputations. */
        public synchronized long fogRecomputes() { return fogRecomputes; }
        /** Returns cumulative skipped cloud color updates. */
        public synchronized long cloudSkips() { return cloudSkips; }
        /** Returns cumulative cloud color recomputations. */
        public synchronized long cloudRecomputes() { return cloudRecomputes; }
        /** Returns cumulative skipped sun angle updates. */
        public synchronized long sunAngleSkips() { return sunAngleSkips; }
        /** Returns cumulative sun angle recomputations. */
        public synchronized long sunAngleRecomputes() { return sunAngleRecomputes; }
        /** Returns cumulative skipped debug text updates. */
        public synchronized long debugTextSkips() { return debugTextSkips; }
        /** Returns cumulative debug text recomputations. */
        public synchronized long debugTextRecomputes() { return debugTextRecomputes; }

        synchronized PacerStats snapshotWith(long framesEvaluated, long framesThrottled) {
            return new PacerStats(
                framesEvaluated,
                framesThrottled,
                lightmapSkips,
                lightmapRecomputes,
                skySkips,
                fogSkips
            );
        }

        private void trackDimension(int dimension) {
            if (!hasDimension) {
                hasDimension = true;
                lastDimension = dimension;
            } else if (lastDimension != dimension) {
                lastDimension = dimension;
                validMask = 0;
                cachedLightmap = null;
                lightmapEpoch++;
                lastPendingLightmap = null;
                cachedDebugText = null;
                invalidationEpoch++;
            }
        }

        private static int floatKey(float value) {
            return Float.floatToIntBits(value == 0.0f ? 0.0f : value);
        }

        private static long doubleKey(double value) {
            return Double.doubleToLongBits(value == 0.0d ? 0.0d : value);
        }
    }

    private volatile boolean focused = true;
    private volatile boolean minimized;
    private volatile boolean hovered;
    private volatile boolean worldLoading;
    private volatile double secondsSinceInput;
    private volatile boolean onBattery;
    private volatile boolean benchmarkMode;

    private volatile int focusedFps = DEFAULT_FOCUSED_FPS;
    private volatile int unfocusedFps = DEFAULT_UNFOCUSED_FPS;
    private volatile int minimizedFps = DEFAULT_MINIMIZED_FPS;
    private volatile int idleFps = DEFAULT_IDLE_FPS;
    private volatile int batteryFps = DEFAULT_BATTERY_FPS;
    private volatile int worldLoadingFps = DEFAULT_WORLD_LOADING_FPS;
    private volatile double idleThresholdSeconds = DEFAULT_IDLE_THRESHOLD_SECONDS;

    private final AtomicBoolean wakePending = new AtomicBoolean();
    private final AtomicReference<Thread> parkedThread = new AtomicReference<Thread>();
    private final AtomicLong framesEvaluated = new AtomicLong();
    private final AtomicLong framesThrottled = new AtomicLong();
    private final RenderFactorCache renderFactorCache = new RenderFactorCache();

    /** Creates a frame pacer with default FPS caps and a fresh {@link RenderFactorCache}. */
    public VesselDynamicFramePacer() {
    }

    /**
     * Creates a frame pacer with explicit primary FPS caps ({@code 0} means uncapped).
     */
    public VesselDynamicFramePacer(int focusedFps, int unfocusedFps, int minimizedFps, int idleFps) {
        setFpsCaps(focusedFps, unfocusedFps, minimizedFps, idleFps);
    }

    /** Returns the dirty-tracked {@link RenderFactorCache} tied to this pacer's {@link PacerStats}. */
    public RenderFactorCache renderFactorCache() {
        return renderFactorCache;
    }

    /** Updates whether the game window holds input focus. */
    public void setFocused(boolean focused) {
        boolean prev = this.focused;
        this.focused = focused;
        if (focused) {
            this.secondsSinceInput = 0.0d;
            if (!prev && !this.minimized) {
                wake();
            }
        } else if (!this.hovered) {
            wakePending.set(false);
        }
    }

    /** Returns {@code true} if the game window holds input focus. */
    public boolean isFocused() { return focused; }

    /** Updates whether the game window is minimized/iconified. */
    public void setMinimized(boolean minimized) {
        boolean prev = this.minimized;
        this.minimized = minimized;
        if (minimized) {
            wakePending.set(false);
        } else if (prev) {
            wake();
        }
    }

    /** Returns {@code true} if the game window is minimized/iconified. */
    public boolean isMinimized() { return minimized; }

    /** Updates whether the pointer is currently hovering over the game window. */
    public void setHovered(boolean hovered) {
        boolean prev = this.hovered;
        this.hovered = hovered;
        if (hovered) {
            if (!prev && !this.minimized) {
                wake();
            }
        } else if (!this.focused) {
            wakePending.set(false);
        }
    }

    /** Returns {@code true} if the pointer is hovering over the game window. */
    public boolean isHovered() { return hovered; }

    /** Updates whether a world is currently loading or joining. */
    public void setWorldLoading(boolean worldLoading) {
        boolean prev = this.worldLoading;
        this.worldLoading = worldLoading;
        if (worldLoading && !prev && !this.minimized) {
            wake();
        }
    }

    /** Returns {@code true} if a world is currently loading or joining. */
    public boolean isWorldLoading() { return worldLoading; }

    /** Updates elapsed seconds since the last user input (negative and {@code NaN} clamp to {@code 0}). */
    public void setSecondsSinceInput(double seconds) {
        double clamped;
        if (Double.isNaN(seconds) || seconds <= 0.0d) {
            clamped = 0.0d;
        } else if (Double.isInfinite(seconds)) {
            clamped = Double.MAX_VALUE;
        } else {
            clamped = seconds;
        }
        double prev = this.secondsSinceInput;
        this.secondsSinceInput = clamped;
        double threshold = this.idleThresholdSeconds;
        if (threshold > 0.0d) {
            if (clamped >= threshold) {
                wakePending.set(false);
            } else if (prev >= threshold && !this.minimized) {
                wake();
            }
        }
    }

    /** Returns elapsed seconds since the last user input. */
    public double secondsSinceInput() { return secondsSinceInput; }

    /** Records a user input event, resetting idle time to {@code 0} and waking any parked frame. */
    public void onInput() {
        this.secondsSinceInput = 0.0d;
        wake();
    }

    /** Updates whether the host device is running on battery power. */
    public void setOnBattery(boolean onBattery) {
        boolean prev = this.onBattery;
        this.onBattery = onBattery;
        if (!onBattery && prev) {
            wake();
        }
    }

    /** Returns {@code true} if the host device is running on battery power. */
    public boolean isOnBattery() { return onBattery; }

    /**
     * Enables or disables benchmark mode. While enabled, {@link #computeTargetSleepNs(long)}
     * unconditionally returns {@code 0}.
     */
    public void setBenchmarkMode(boolean benchmarkMode) {
        boolean prev = this.benchmarkMode;
        this.benchmarkMode = benchmarkMode;
        if (benchmarkMode && !prev) {
            wake();
        }
    }

    /** Returns {@code true} if benchmark mode is enabled. */
    public boolean isBenchmarkMode() { return benchmarkMode; }

    /** Sets the focused, unfocused, minimized, and idle FPS caps ({@code 0} means uncapped). */
    public void setFpsCaps(int focusedFps, int unfocusedFps, int minimizedFps, int idleFps) {
        validateFps("focusedFps", focusedFps);
        validateFps("unfocusedFps", unfocusedFps);
        validateFps("minimizedFps", minimizedFps);
        validateFps("idleFps", idleFps);
        this.focusedFps = focusedFps;
        this.unfocusedFps = unfocusedFps;
        this.minimizedFps = minimizedFps;
        this.idleFps = idleFps;
    }

    /** Sets the focused FPS cap ({@code 0} means uncapped). */
    public void setFocusedFps(int fps) {
        validateFps("focusedFps", fps);
        this.focusedFps = fps;
    }

    /** Returns the focused FPS cap ({@code 0} means uncapped). */
    public int focusedFps() { return focusedFps; }

    /** Sets the unfocused FPS cap ({@code 0} means uncapped). */
    public void setUnfocusedFps(int fps) {
        validateFps("unfocusedFps", fps);
        this.unfocusedFps = fps;
    }

    /** Returns the unfocused FPS cap ({@code 0} means uncapped). */
    public int unfocusedFps() { return unfocusedFps; }

    /** Sets the minimized FPS cap ({@code 0} means uncapped). */
    public void setMinimizedFps(int fps) {
        validateFps("minimizedFps", fps);
        this.minimizedFps = fps;
    }

    /** Returns the minimized FPS cap ({@code 0} means uncapped). */
    public int minimizedFps() { return minimizedFps; }

    /** Sets the idle FPS cap ({@code 0} disables idle throttling). */
    public void setIdleFps(int fps) {
        validateFps("idleFps", fps);
        this.idleFps = fps;
    }

    /** Returns the idle FPS cap. */
    public int idleFps() { return idleFps; }

    /** Sets the extra battery-power FPS cap ({@code 0} disables extra battery throttling). */
    public void setBatteryFps(int fps) {
        validateFps("batteryFps", fps);
        this.batteryFps = fps;
    }

    /** Returns the battery-power FPS cap. */
    public int batteryFps() { return batteryFps; }

    /** Sets the world-loading FPS cap ({@code 0} means uncapped). */
    public void setWorldLoadingFps(int fps) {
        validateFps("worldLoadingFps", fps);
        this.worldLoadingFps = fps;
    }

    /** Returns the world-loading FPS cap. */
    public int worldLoadingFps() { return worldLoadingFps; }

    /** Sets elapsed idle seconds before entering idle pacing ({@code 0} disables idle pacing). */
    public void setIdleThresholdSeconds(double seconds) {
        if (Double.isNaN(seconds) || seconds < 0.0d) {
            throw new IllegalArgumentException("idleThresholdSeconds must be >= 0, got " + seconds);
        }
        this.idleThresholdSeconds = seconds;
    }

    /** Returns elapsed idle seconds before entering idle pacing. */
    public double idleThresholdSeconds() { return idleThresholdSeconds; }

    /** Signals an immediate single-frame wake and unparks any thread sleeping in {@link #parkSmoothlyNanos(long)}. */
    public void wake() {
        wakePending.set(true);
        Thread parked = parkedThread.get();
        if (parked != null) {
            LockSupport.unpark(parked);
        }
    }

    /**
     * Returns the effective target FPS for the current state ({@code 0} means uncapped) without
     * mutating frame counters or consuming a pending wake signal.
     */
    public int computeTargetFps() {
        if (benchmarkMode) {
            return 0;
        }
        int target;
        if (minimized) {
            target = minimizedFps;
        } else if (worldLoading) {
            target = worldLoadingFps;
        } else if (!focused) {
            target = hovered ? focusedFps : unfocusedFps;
        } else {
            double threshold = idleThresholdSeconds;
            int idle = idleFps;
            if (threshold > 0.0d && idle > 0 && secondsSinceInput >= threshold) {
                target = minPositive(focusedFps, idle);
            } else {
                target = focusedFps;
            }
        }
        if (onBattery && !worldLoading && batteryFps > 0) {
            target = minPositive(target, batteryFps);
        }
        return target;
    }

    /**
     * Computes the full target inter-frame sleep interval in nanoseconds for {@code elapsedFrameNs = 0}.
     */
    public long computeTargetSleepNs() {
        return computeTargetSleepNs(0L);
    }

    /**
     * Computes how many nanoseconds the render thread should sleep for the current frame.
     *
     * <p>Always returns {@code 0} when {@code benchmarkMode} is enabled, when a wake signal from
     * focus/hover/input is pending, or when the effective target FPS is uncapped ({@code 0}).
     *
     * @param elapsedFrameNs nanoseconds already elapsed during the current frame (negative clamps to {@code 0})
     * @return nanoseconds to sleep ({@code >= 0})
     */
    public long computeTargetSleepNs(long elapsedFrameNs) {
        framesEvaluated.incrementAndGet();
        if (benchmarkMode) {
            wakePending.set(false);
            return 0L;
        }
        if (wakePending.getAndSet(false)) {
            return 0L;
        }
        int targetFps = computeTargetFps();
        if (targetFps <= 0) {
            return 0L;
        }
        long targetFrameNs = NANOS_PER_SECOND / targetFps;
        long clampedElapsed = elapsedFrameNs < 0L ? 0L : elapsedFrameNs;
        long sleepNs = targetFrameNs - clampedElapsed;
        if (sleepNs <= 0L) {
            return 0L;
        }
        framesThrottled.incrementAndGet();
        return sleepNs;
    }

    /**
     * Sleeps for up to {@code sleepNs} nanoseconds using {@link LockSupport#parkNanos(Object, long)}
     * in bounded slices with a short yield tail, aborting immediately on {@link #wake()},
     * {@link #setBenchmarkMode(boolean)}, or thread interruption.
     *
     * @return actual elapsed wall-clock nanoseconds waited ({@code >= 0})
     */
    public long parkSmoothlyNanos(long sleepNs) {
        if (sleepNs <= 0L || benchmarkMode || wakePending.get()) {
            return 0L;
        }
        long startNs = System.nanoTime();
        long deadlineNs = startNs + sleepNs;
        Thread current = Thread.currentThread();
        parkedThread.set(current);
        try {
            while (!benchmarkMode && !wakePending.get() && !current.isInterrupted()) {
                long remainingNs = deadlineNs - System.nanoTime();
                if (remainingNs <= 0L) {
                    break;
                }
                if (remainingNs > PARK_SPIN_TAIL_NS) {
                    long sliceNs = Math.min(remainingNs - PARK_SPIN_TAIL_NS, MAX_PARK_SLICE_NS);
                    LockSupport.parkNanos(this, sliceNs);
                } else {
                    Thread.yield();
                }
            }
        } finally {
            parkedThread.compareAndSet(current, null);
        }
        long waitedNs = System.nanoTime() - startNs;
        return waitedNs > 0L ? waitedNs : 0L;
    }

    /**
     * Convenience helper that evaluates {@link #computeTargetSleepNs(long)} against
     * {@code System.nanoTime() - frameStartNs} and parks smoothly when throttling is needed.
     *
     * @return actual elapsed wall-clock nanoseconds waited ({@code >= 0})
     */
    public long paceFrame(long frameStartNs) {
        long elapsedNs = System.nanoTime() - frameStartNs;
        long sleepNs = computeTargetSleepNs(elapsedNs);
        return parkSmoothlyNanos(sleepNs);
    }

    /** Returns an immutable snapshot of exact pacer and render-factor cache counters. */
    public PacerStats stats() {
        return renderFactorCache.snapshotWith(framesEvaluated.get(), framesThrottled.get());
    }

    private static int minPositive(int a, int b) {
        if (a <= 0) {
            return b;
        }
        if (b <= 0) {
            return a;
        }
        return Math.min(a, b);
    }

    private static void validateFps(String name, int fps) {
        if (fps < 0) {
            throw new IllegalArgumentException(name + " must be >= 0, got " + fps);
        }
    }
}
