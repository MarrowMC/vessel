package com.marrow.hostcore;

import com.marrow.hostcore.VesselPatchHooks.TelemetrySnapshot;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.List;
import java.util.Locale;
import java.util.Properties;
import java.util.Set;
import java.util.concurrent.atomic.AtomicLong;

/**
 * Live configuration toggle and RFC 8259 JSON telemetry bridge for {@link VesselPatchHooks}
 * and Vessel's JVM-side engines.
 *
 * <p>Every optimization subsystem can be toggled and A/B-bisected at runtime through
 * {@link #applyConfig(String, String)} (backed by {@code POST /config}) or at startup through
 * {@link #applySystemProperties()} (reading {@code -Dvessel.*}, {@code -Dmarrow.perf.enabled},
 * and {@code -Dmarrow.perf.idle} JVM properties plus the optional {@code MARROW_BENCH_AB=1}
 * environment variable).
 *
 * <p>All parsing is strict and side-effect-free on failure: invalid values and unknown
 * {@code vessel.*} keys return {@code false} and increment {@link #rejectedConfigs()} without
 * mutating active state or throwing. Keys that do not start with {@value #PREFIX} return
 * {@code false} immediately without locking or incrementing rejection counters.
 */
public final class VesselConfigBridge {
    /** Key prefix owned by this bridge. */
    public static final String PREFIX = "vessel.";

    /** Environment variable that forces {@link #isBenchmarkMode()} to {@code true} when truthy. */
    public static final String ENV_BENCH_AB = "MARROW_BENCH_AB";

    /**
     * JVM system property controlling the baseline Vessel optimization suite (used by
     * {@code bench-ab}). Truthy applies {@link #MASK_BALANCED} with MDI terrain and server
     * acceleration enabled (overridable by explicit {@code vessel.*} properties); falsy applies
     * {@link #PROFILE_OFF} (all optimizations disabled).
     */
    public static final String PROP_PERF_ENABLED = "marrow.perf.enabled";

    /**
     * JVM system property controlling the idle/unfocused frame pacer hook
     * ({@link VesselPatchHooks#MASK_FRAME_PACER}) during {@link #applySystemProperties()}.
     */
    public static final String PROP_PERF_IDLE = "marrow.perf.idle";

    /** Profile name representing all Vessel optimizations disabled. */
    public static final String PROFILE_OFF = "off";
    /** Profile name enabling low-risk cache, interning, random-tick, and frame-pacing hooks. */
    public static final String PROFILE_SAFE = "safe";
    /** Profile name extending {@link #PROFILE_SAFE} with frustum culling and immediate batching. */
    public static final String PROFILE_BALANCED = "balanced";
    /** Profile name enabling all hook masks (including CaveGraph) and MDI terrain. */
    public static final String PROFILE_MAX = "max";
    /** Profile name reported when enabled flags do not match one of the preset profiles. */
    public static final String PROFILE_CUSTOM = "custom";

    /** Feature mask applied by {@link #PROFILE_OFF}. */
    public static final int MASK_OFF = 0;

    /** Feature mask applied by {@link #PROFILE_SAFE}. */
    public static final int MASK_SAFE = VesselPatchHooks.MASK_LIGHTMAP_CACHE
        | VesselPatchHooks.MASK_FOG_CACHE
        | VesselPatchHooks.MASK_SKY_CACHE
        | VesselPatchHooks.MASK_QUAD_INTERN
        | VesselPatchHooks.MASK_RANDOM_TICK
        | VesselPatchHooks.MASK_FRAME_PACER;

    /** Feature mask applied by {@link #PROFILE_BALANCED}. */
    public static final int MASK_BALANCED = MASK_SAFE
        | VesselPatchHooks.MASK_ENTITY_CULL
        | VesselPatchHooks.MASK_BE_CULL
        | VesselPatchHooks.MASK_SECTION_CULL
        | VesselPatchHooks.MASK_IMMEDIATE_BATCH;

    /** Feature mask applied by {@link #PROFILE_MAX}. */
    public static final int MASK_MAX = VesselPatchHooks.MASK_ALL;

    /** Master enable/disable key. */
    public static final String KEY_ENABLED = "vessel.enabled";
    /** Preset profile key ({@code off}, {@code safe}, {@code balanced}, {@code max}). */
    public static final String KEY_PROFILE = "vessel.profile";
    /** Direct integer bitmask key (hex {@code 0x...} or decimal). */
    public static final String KEY_FEATURE_MASK = "vessel.feature_mask";
    /** Entity frustum/CaveGraph culling toggle key. */
    public static final String KEY_ENTITY_CULL = "vessel.entity_cull";
    /** Block-entity frustum/CaveGraph culling toggle key. */
    public static final String KEY_BE_CULL = "vessel.be_cull";
    /** Chunk-section frustum/CaveGraph culling toggle key. */
    public static final String KEY_SECTION_CULL = "vessel.section_cull";
    /** CaveGraph visibility-bitset culling toggle key. */
    public static final String KEY_CAVE_GRAPH = "vessel.cave_graph";
    /** Lightmap dirty-key cache toggle key. */
    public static final String KEY_LIGHTMAP_CACHE = "vessel.lightmap_cache";
    /** Fog dirty-key cache toggle key. */
    public static final String KEY_FOG_CACHE = "vessel.fog_cache";
    /** Sky dirty-key cache toggle key. */
    public static final String KEY_SKY_CACHE = "vessel.sky_cache";
    /** Quad vertex array interning toggle key. */
    public static final String KEY_QUAD_INTERN = "vessel.quad_intern";
    /** Empty-section random-tick skipping toggle key. */
    public static final String KEY_RANDOM_TICK = "vessel.random_tick";
    /** Immediate-mode draw batching toggle key. */
    public static final String KEY_IMMEDIATE_BATCH = "vessel.immediate_batch";
    /** Idle/unfocused frame pacer toggle key. */
    public static final String KEY_FRAME_PACER = "vessel.frame_pacer";
    /** Benchmark mode toggle key (callers must never throttle FPS when {@code true}). */
    public static final String KEY_BENCHMARK_MODE = "vessel.benchmark_mode";
    /** Multi-draw-indirect terrain engine toggle key. */
    public static final String KEY_MDI_TERRAIN = "vessel.mdi_terrain";
    /** Shaded MDI terrain toggle key (when active shader packs use TV20 geometry). */
    public static final String KEY_SHADED_MDI = "vessel.shaded_mdi";
    /** Server-side acceleration engine toggle key. */
    public static final String KEY_SERVER_ACCEL = "vessel.server_accel";
    /** One-shot action key calling {@link VesselPatchHooks#resetCounters()} when truthy. */
    public static final String KEY_RESET_COUNTERS = "vessel.reset_counters";
    /** One-shot action key calling {@link VesselPatchHooks#invalidateAll()} when truthy. */
    public static final String KEY_INVALIDATE_ALL = "vessel.invalidate_all";

    private static final int BOOL_INVALID = -1;
    private static final int BOOL_FALSE = 0;
    private static final int BOOL_TRUE = 1;
    private static final int MAX_MASK_VALUE_LEN = 64;

    /** Immutable snapshot of active Vessel configuration published atomically for lock-free readers. */
    public static final class SettingsSnapshot {
        private final boolean enabled;
        private final int featureMask;
        private final boolean benchmarkMode;
        private final boolean mdiTerrain;
        private final boolean shadedMdi;
        private final boolean serverAccel;
        private final String profile;
        final long directGateVersion;

        SettingsSnapshot(
            boolean enabled,
            int featureMask,
            boolean benchmarkMode,
            boolean mdiTerrain,
            boolean shadedMdi,
            boolean serverAccel,
            long directGateVersion
        ) {
            this.enabled = enabled;
            this.featureMask = featureMask & VesselPatchHooks.MASK_ALL;
            this.benchmarkMode = benchmarkMode;
            this.mdiTerrain = mdiTerrain;
            this.shadedMdi = shadedMdi;
            this.serverAccel = serverAccel;
            this.profile = resolveProfile(enabled, this.featureMask, mdiTerrain);
            this.directGateVersion = directGateVersion;
        }

        /** Returns {@code true} when the global hook gate is enabled. */
        public boolean enabled() { return enabled; }
        /** Returns the active per-subsystem feature mask. */
        public int featureMask() { return featureMask; }
        /** Returns {@code true} when benchmark mode is enabled. */
        public boolean benchmarkMode() { return benchmarkMode; }
        /** Returns {@code true} when MDI terrain is enabled. */
        public boolean mdiTerrain() { return mdiTerrain; }
        /** Returns {@code true} when shaded MDI terrain is enabled (defaults to {@code true}). */
        public boolean shadedMdi() { return shadedMdi; }
        /** Returns {@code true} when server-side acceleration is enabled. */
        public boolean serverAccel() { return serverAccel; }
        /** Returns the canonical profile name matching this snapshot. */
        public String profile() { return profile; }
    }

    private static final class PendingUpdate {
        boolean enabled;
        int featureMask;
        boolean benchmarkMode;
        boolean mdiTerrain;
        boolean shadedMdi;
        boolean serverAccel;
        long directGateVersion;
        boolean gateDirty;
        boolean serverAccelDirty;
        boolean invalidateAll;
        boolean resetCounters;

        PendingUpdate(SettingsSnapshot base) {
            this.enabled = base.enabled;
            this.featureMask = base.featureMask;
            this.benchmarkMode = base.benchmarkMode;
            this.mdiTerrain = base.mdiTerrain;
            this.shadedMdi = base.shadedMdi;
            this.serverAccel = base.serverAccel;
            this.directGateVersion = base.directGateVersion;
        }
    }

    // Share VesselPatchHooks.CONFIG_LOCK so snapshot reads and staged commits serialize
    // directly with setEnabled/setFeatureMask/enableFeature/disableFeature/onShutdown while
    // keeping cache-invalidation notifications strictly outside the lock.
    private static final Object LOCK = VesselPatchHooks.CONFIG_LOCK;

    private static volatile SettingsSnapshot settings = initialSettings();

    private static final AtomicLong APPLIED_CONFIGS = new AtomicLong();
    private static final AtomicLong REJECTED_CONFIGS = new AtomicLong();
    private static final AtomicLong SERVER_ACCEL_DISABLE_GEN = new AtomicLong();
    static volatile Runnable beforeCommitHookForTest;
    static volatile Runnable beforeDisableGenIncrementHookForTest;

    private static SettingsSnapshot initialSettings() {
        VesselPatchHooks.GateState gate = VesselPatchHooks.readGateState();
        return new SettingsSnapshot(
            gate.enabled,
            gate.featureMask,
            false,
            false,
            true,
            false,
            gate.directGateVersion
        );
    }

    private static final Comparator<String> PROPERTY_ORDER = new Comparator<String>() {
        @Override
        public int compare(String a, String b) {
            int pa = propertyPriority(a);
            int pb = propertyPriority(b);
            if (pa != pb) {
                return pa < pb ? -1 : 1;
            }
            return a.compareTo(b);
        }
    };

    private VesselConfigBridge() {
    }

    /**
     * Parses and applies a single {@code vessel.*} configuration entry.
     *
     * <p>Returns {@code false} immediately (without incrementing {@link #rejectedConfigs()}) when
     * {@code key} is {@code null} or does not start with {@value #PREFIX}. For any
     * {@code vessel.*} key, invalid values or unknown keys leave all state unchanged, increment
     * {@link #rejectedConfigs()}, and return {@code false}.
     *
     * @param key configuration key
     * @param value raw configuration value
     * @return {@code true} if the key and value were valid and applied; {@code false} otherwise
     */
    public static boolean applyConfig(String key, String value) {
        if (key == null || !key.startsWith(PREFIX)) {
            return false;
        }
        boolean accepted;
        boolean notifyCache = false;
        synchronized (LOCK) {
            PendingUpdate draft = new PendingUpdate(readSettingsSnapshot());
            accepted = stageConfig(draft, key, value);
            if (accepted) {
                notifyCache = commitUpdateLocked(draft);
            }
        }
        if (notifyCache) {
            VesselPatchHooks.notifyRenderFactorCacheInvalidate();
        }
        return accepted;
    }

    /**
     * Applies {@code -Dmarrow.perf.enabled}, {@code -Dmarrow.perf.idle}, and all
     * {@code -Dvessel.*} JVM system properties in deterministic precedence order, followed by the
     * optional {@value #ENV_BENCH_AB} environment variable (which forces {@link #isBenchmarkMode()}
     * to {@code true} when set to a truthy boolean such as {@code "1"}).
     *
     * <p>Precedence order (later entries override earlier ones): {@code marrow.perf.enabled},
     * {@code vessel.profile}, {@code vessel.feature_mask}, {@code marrow.perf.idle} and individual
     * subsystem/engine toggles (alphabetical, so explicit {@code vessel.frame_pacer} overrides
     * {@code marrow.perf.idle}), {@code vessel.enabled}, {@code vessel.invalidate_all},
     * {@code vessel.reset_counters}, and any remaining {@code vessel.*} keys (alphabetical,
     * recorded as rejected).
     *
     * @return total number of valid configuration updates applied (including {@value #ENV_BENCH_AB}
     *     when it transitions benchmark mode from {@code false} to {@code true})
     */
    public static int applySystemProperties() {
        return applyProperties(System.getProperties(), System.getenv(ENV_BENCH_AB));
    }

    static int applyProperties(Properties props, String benchAbEnv) {
        List<String> keys = new ArrayList<String>();
        if (props != null) {
            Set<String> names = props.stringPropertyNames();
            for (String name : names) {
                if (name != null
                    && (name.startsWith(PREFIX)
                        || PROP_PERF_ENABLED.equals(name)
                        || PROP_PERF_IDLE.equals(name))) {
                    keys.add(name);
                }
            }
        }
        if (keys.size() > 1) {
            Collections.sort(keys, PROPERTY_ORDER);
        }
        int applied = 0;
        boolean notifyCache = false;
        synchronized (LOCK) {
            PendingUpdate draft = new PendingUpdate(readSettingsSnapshot());
            for (int i = 0; i < keys.size(); i++) {
                String key = keys.get(i);
                if (stageSystemProperty(draft, key, props.getProperty(key))) {
                    applied++;
                }
            }
            if (benchAbEnv != null) {
                String trimmed = benchAbEnv.trim();
                if (!trimmed.isEmpty()) {
                    int parsed = parseBoolean(trimmed);
                    if (parsed == BOOL_TRUE) {
                        if (!draft.benchmarkMode) {
                            draft.benchmarkMode = true;
                            APPLIED_CONFIGS.incrementAndGet();
                            applied++;
                        }
                    } else if (parsed == BOOL_INVALID) {
                        REJECTED_CONFIGS.incrementAndGet();
                    }
                }
            }
            if (applied > 0) {
                notifyCache = commitUpdateLocked(draft);
            }
        }
        if (notifyCache) {
            VesselPatchHooks.notifyRenderFactorCacheInvalidate();
        }
        return applied;
    }

    /** Returns an atomic immutable snapshot of the active Vessel configuration without locking. */
    public static SettingsSnapshot settingsSnapshot() {
        return readSettingsSnapshot();
    }

    /** Returns {@code true} when benchmark mode is active (FPS throttling must be bypassed). */
    public static boolean isBenchmarkMode() {
        return settings.benchmarkMode;
    }

    /** Returns {@code true} when the MDI terrain engine flag is enabled. */
    public static boolean isMdiTerrainEnabled() {
        return settings.mdiTerrain;
    }

    /** Returns {@code true} when shaded MDI terrain rendering is enabled. */
    public static boolean isShadedMdiEnabled() {
        return settings.shadedMdi;
    }

    /** Returns {@code true} when the server-side acceleration engine flag is enabled. */
    public static boolean isServerAccelEnabled() {
        return settings.serverAccel;
    }

    /**
     * Returns a monotonic counter incremented inside each committed update that transitions
     * {@code vessel.server_accel} to {@code false} or explicitly commits {@code false} (for
     * example {@code vessel.server_accel=false}, {@code vessel.profile=off}, or
     * {@code marrow.perf.enabled=false}). Resets to {@code 0} on {@link #resetForTest()}.
     */
    public static long serverAccelDisableGeneration() {
        return SERVER_ACCEL_DISABLE_GEN.get();
    }

    /** Returns the canonical profile name matching the currently active Vessel state. */
    public static String activeProfile() {
        return readSettingsSnapshot().profile;
    }

    private static SettingsSnapshot readSettingsSnapshot() {
        SettingsSnapshot current = settings;
        long directVer = VesselPatchHooks.directGateVersion();
        if (current.directGateVersion == directVer) {
            return current;
        }
        synchronized (LOCK) {
            SettingsSnapshot locked = settings;
            long lockedDirectVer = VesselPatchHooks.directGateVersion();
            if (locked.directGateVersion == lockedDirectVer) {
                return locked;
            }
            VesselPatchHooks.GateState gate = VesselPatchHooks.readGateState();
            SettingsSnapshot synced = new SettingsSnapshot(
                gate.enabled,
                gate.featureMask,
                locked.benchmarkMode,
                locked.mdiTerrain,
                locked.shadedMdi,
                locked.serverAccel,
                gate.directGateVersion
            );
            settings = synced;
            return synced;
        }
    }

    private static boolean commitUpdateLocked(PendingUpdate draft) {
        Runnable preCommitHook = beforeCommitHookForTest;
        if (preCommitHook != null) {
            preCommitHook.run();
        }
        boolean notifyCache = false;
        long directVer = draft.directGateVersion;
        if (draft.gateDirty || draft.invalidateAll) {
            VesselPatchHooks.GateUpdateResult result = VesselPatchHooks.updateGateStateNoNotify(
                draft.enabled,
                draft.featureMask,
                draft.invalidateAll
            );
            notifyCache = result.notifyCache;
            directVer = result.directGateVersion;
        }
        if (draft.resetCounters) {
            VesselPatchHooks.resetCounters();
        }
        boolean incrementDisableGen =
            !draft.serverAccel && (settings.serverAccel || draft.serverAccelDirty);
        // Publish disabled settings before advancing the generation while still holding LOCK so
        // lock-free readers never pair the new generation with stale enabled settings.
        settings = new SettingsSnapshot(
            draft.enabled,
            draft.featureMask,
            draft.benchmarkMode,
            draft.mdiTerrain,
            draft.shadedMdi,
            draft.serverAccel,
            directVer
        );
        if (incrementDisableGen) {
            Runnable hook = beforeDisableGenIncrementHookForTest;
            if (hook != null) {
                hook.run();
            }
            SERVER_ACCEL_DISABLE_GEN.incrementAndGet();
        }
        return notifyCache;
    }

    /**
     * Resolves the canonical profile name for the given hook gate, feature mask, and MDI terrain
     * state.
     */
    public static String resolveProfile(boolean enabled, int featureMask, boolean mdiTerrain) {
        if (!enabled) {
            return PROFILE_OFF;
        }
        int normalized = featureMask & VesselPatchHooks.MASK_ALL;
        if (normalized == MASK_SAFE && !mdiTerrain) {
            return PROFILE_SAFE;
        }
        if (normalized == MASK_BALANCED && !mdiTerrain) {
            return PROFILE_BALANCED;
        }
        if (normalized == MASK_MAX && mdiTerrain) {
            return PROFILE_MAX;
        }
        return PROFILE_CUSTOM;
    }

    /** Returns total valid {@code vessel.*} configuration updates applied since start or reset. */
    public static long appliedConfigs() {
        return APPLIED_CONFIGS.get();
    }

    /** Returns total rejected {@code vessel.*} configuration updates since start or reset. */
    public static long rejectedConfigs() {
        return REJECTED_CONFIGS.get();
    }

    /**
     * Formats current Vessel configuration flags and {@link VesselPatchHooks#snapshot()} telemetry
     * counters as a compact, deterministic, strict RFC 8259 JSON object with no external JSON
     * library.
     */
    public static String formatTelemetryJson() {
        SettingsSnapshot cfg = readSettingsSnapshot();
        TelemetrySnapshot snap = VesselPatchHooks.snapshot();
        long errors = VesselPatchHooks.errorCount();
        long applied = APPLIED_CONFIGS.get();
        long rejected = REJECTED_CONFIGS.get();
        StringBuilder sb = new StringBuilder(384);
        sb.append("{\"enabled\":").append(cfg.enabled)
            .append(",\"profile\":");
        HostDiagRing.appendJsonString(sb, cfg.profile);
        sb.append(",\"feature_mask\":").append(cfg.featureMask)
            .append(",\"benchmark_mode\":").append(cfg.benchmarkMode)
            .append(",\"mdi_terrain\":").append(cfg.mdiTerrain)
            .append(",\"server_accel\":").append(cfg.serverAccel)
            .append(",\"entities_tested\":").append(snap.entitiesTested())
            .append(",\"entities_culled\":").append(snap.entitiesCulled())
            .append(",\"block_entities_tested\":").append(snap.blockEntitiesTested())
            .append(",\"block_entities_culled\":").append(snap.blockEntitiesCulled())
            .append(",\"sections_tested\":").append(snap.sectionsTested())
            .append(",\"sections_culled\":").append(snap.sectionsCulled())
            .append(",\"lightmap_skips\":").append(snap.lightmapSkips())
            .append(",\"fog_skips\":").append(snap.fogSkips())
            .append(",\"quads_interned\":").append(snap.quadsInterned())
            .append(",\"random_tick_skips\":").append(snap.randomTickSkips())
            .append(",\"errors\":").append(errors)
            .append(",\"applied_configs\":").append(applied)
            .append(",\"rejected_configs\":").append(rejected)
            .append('}');
        return sb.toString();
    }

    /**
     * Resets bridge flags, config counters, and {@link VesselPatchHooks#resetForTest()} back to
     * initial defaults for isolated tests.
     */
    public static void resetForTest() {
        synchronized (LOCK) {
            APPLIED_CONFIGS.set(0L);
            REJECTED_CONFIGS.set(0L);
            SERVER_ACCEL_DISABLE_GEN.set(0L);
            beforeCommitHookForTest = null;
            beforeDisableGenIncrementHookForTest = null;
            VesselPatchHooks.resetForTest();
            settings = initialSettings();
        }
    }

    private static boolean stageSystemProperty(PendingUpdate draft, String key, String value) {
        if (PROP_PERF_ENABLED.equals(key)) {
            return stagePerfEnabled(draft, value);
        }
        if (PROP_PERF_IDLE.equals(key)) {
            if (value == null) {
                return reject();
            }
            String trimmed = value.trim();
            if (trimmed.isEmpty()) {
                return reject();
            }
            return stageFeatureBit(draft, VesselPatchHooks.MASK_FRAME_PACER, trimmed);
        }
        return stageConfig(draft, key, value);
    }

    private static boolean stagePerfEnabled(PendingUpdate draft, String value) {
        if (value == null) {
            return reject();
        }
        String trimmed = value.trim();
        if (trimmed.isEmpty()) {
            return reject();
        }
        int parsed = parseBoolean(trimmed);
        if (parsed == BOOL_INVALID) {
            return reject();
        }
        if (parsed == BOOL_TRUE) {
            draft.enabled = true;
            draft.featureMask = MASK_BALANCED;
            draft.mdiTerrain = true;
            draft.serverAccel = true;
            draft.serverAccelDirty = true;
            draft.gateDirty = true;
        } else {
            draft.enabled = false;
            draft.featureMask = MASK_OFF;
            draft.mdiTerrain = false;
            draft.serverAccel = false;
            draft.serverAccelDirty = true;
            draft.gateDirty = true;
        }
        return accept();
    }

    private static boolean stageConfig(PendingUpdate draft, String key, String value) {
        if (value == null) {
            return reject();
        }
        String trimmed = value.trim();
        if (trimmed.isEmpty()) {
            return reject();
        }
        switch (key) {
            case KEY_ENABLED: {
                int parsed = parseBoolean(trimmed);
                if (parsed == BOOL_INVALID) {
                    return reject();
                }
                draft.enabled = parsed == BOOL_TRUE;
                draft.gateDirty = true;
                return accept();
            }
            case KEY_PROFILE:
                return stageProfile(draft, trimmed);
            case KEY_FEATURE_MASK: {
                long parsed = parseFeatureMask(trimmed);
                if (parsed < 0L) {
                    return reject();
                }
                draft.featureMask = ((int) parsed) & VesselPatchHooks.MASK_ALL;
                draft.gateDirty = true;
                return accept();
            }
            case KEY_ENTITY_CULL:
                return stageFeatureBit(draft, VesselPatchHooks.MASK_ENTITY_CULL, trimmed);
            case KEY_BE_CULL:
                return stageFeatureBit(draft, VesselPatchHooks.MASK_BE_CULL, trimmed);
            case KEY_SECTION_CULL:
                return stageFeatureBit(draft, VesselPatchHooks.MASK_SECTION_CULL, trimmed);
            case KEY_CAVE_GRAPH:
                return stageFeatureBit(draft, VesselPatchHooks.MASK_CAVE_GRAPH, trimmed);
            case KEY_LIGHTMAP_CACHE:
                return stageFeatureBit(draft, VesselPatchHooks.MASK_LIGHTMAP_CACHE, trimmed);
            case KEY_FOG_CACHE:
                return stageFeatureBit(draft, VesselPatchHooks.MASK_FOG_CACHE, trimmed);
            case KEY_SKY_CACHE:
                return stageFeatureBit(draft, VesselPatchHooks.MASK_SKY_CACHE, trimmed);
            case KEY_QUAD_INTERN:
                return stageFeatureBit(draft, VesselPatchHooks.MASK_QUAD_INTERN, trimmed);
            case KEY_RANDOM_TICK:
                return stageFeatureBit(draft, VesselPatchHooks.MASK_RANDOM_TICK, trimmed);
            case KEY_IMMEDIATE_BATCH:
                return stageFeatureBit(draft, VesselPatchHooks.MASK_IMMEDIATE_BATCH, trimmed);
            case KEY_FRAME_PACER:
                return stageFeatureBit(draft, VesselPatchHooks.MASK_FRAME_PACER, trimmed);
            case KEY_BENCHMARK_MODE: {
                int parsed = parseBoolean(trimmed);
                if (parsed == BOOL_INVALID) {
                    return reject();
                }
                draft.benchmarkMode = parsed == BOOL_TRUE;
                return accept();
            }
            case KEY_MDI_TERRAIN: {
                int parsed = parseBoolean(trimmed);
                if (parsed == BOOL_INVALID) {
                    return reject();
                }
                draft.mdiTerrain = parsed == BOOL_TRUE;
                return accept();
            }
            case KEY_SHADED_MDI: {
                int parsed = parseBoolean(trimmed);
                if (parsed == BOOL_INVALID) {
                    return reject();
                }
                draft.shadedMdi = parsed == BOOL_TRUE;
                return accept();
            }
            case KEY_SERVER_ACCEL: {
                int parsed = parseBoolean(trimmed);
                if (parsed == BOOL_INVALID) {
                    return reject();
                }
                draft.serverAccel = parsed == BOOL_TRUE;
                draft.serverAccelDirty = true;
                return accept();
            }
            case KEY_RESET_COUNTERS: {
                int parsed = parseBoolean(trimmed);
                if (parsed == BOOL_INVALID) {
                    return reject();
                }
                if (parsed == BOOL_TRUE) {
                    draft.resetCounters = true;
                }
                return accept();
            }
            case KEY_INVALIDATE_ALL: {
                int parsed = parseBoolean(trimmed);
                if (parsed == BOOL_INVALID) {
                    return reject();
                }
                if (parsed == BOOL_TRUE) {
                    draft.invalidateAll = true;
                }
                return accept();
            }
            default:
                return reject();
        }
    }

    private static boolean stageProfile(PendingUpdate draft, String trimmed) {
        String normalized = trimmed.toLowerCase(Locale.ROOT);
        switch (normalized) {
            case PROFILE_OFF:
                draft.enabled = false;
                draft.featureMask = MASK_OFF;
                draft.mdiTerrain = false;
                draft.serverAccel = false;
                draft.serverAccelDirty = true;
                draft.gateDirty = true;
                return accept();
            case PROFILE_SAFE:
                draft.mdiTerrain = false;
                draft.featureMask = MASK_SAFE;
                draft.enabled = true;
                draft.gateDirty = true;
                return accept();
            case PROFILE_BALANCED:
                draft.mdiTerrain = false;
                draft.featureMask = MASK_BALANCED;
                draft.enabled = true;
                draft.gateDirty = true;
                return accept();
            case PROFILE_MAX:
                draft.mdiTerrain = true;
                draft.featureMask = MASK_MAX;
                draft.enabled = true;
                draft.gateDirty = true;
                return accept();
            default:
                return reject();
        }
    }

    private static boolean stageFeatureBit(PendingUpdate draft, int bit, String trimmed) {
        int parsed = parseBoolean(trimmed);
        if (parsed == BOOL_INVALID) {
            return reject();
        }
        if (parsed == BOOL_TRUE) {
            draft.featureMask |= bit & VesselPatchHooks.MASK_ALL;
        } else {
            draft.featureMask &= ~(bit & VesselPatchHooks.MASK_ALL);
        }
        draft.gateDirty = true;
        return accept();
    }

    private static boolean accept() {
        APPLIED_CONFIGS.incrementAndGet();
        return true;
    }

    private static boolean reject() {
        REJECTED_CONFIGS.incrementAndGet();
        return false;
    }

    static int parseBoolean(String trimmed) {
        String lower = trimmed.toLowerCase(Locale.ROOT);
        switch (lower) {
            case "1":
            case "true":
            case "on":
            case "yes":
                return BOOL_TRUE;
            case "0":
            case "false":
            case "off":
            case "no":
                return BOOL_FALSE;
            default:
                return BOOL_INVALID;
        }
    }

    static long parseFeatureMask(String trimmed) {
        int len = trimmed.length();
        if (len == 0 || len > MAX_MASK_VALUE_LEN) {
            return -1L;
        }
        final int radix;
        final String digits;
        if (len >= 2 && trimmed.charAt(0) == '0'
            && (trimmed.charAt(1) == 'x' || trimmed.charAt(1) == 'X')) {
            digits = trimmed.substring(2);
            if (digits.isEmpty() || !isAsciiHex(digits)) {
                return -1L;
            }
            radix = 16;
        } else {
            if (!isAsciiDecimal(trimmed)) {
                return -1L;
            }
            digits = trimmed;
            radix = 10;
        }
        try {
            return Integer.toUnsignedLong(Integer.parseUnsignedInt(digits, radix));
        } catch (NumberFormatException ex) {
            return -1L;
        }
    }

    private static boolean isAsciiDecimal(String s) {
        int len = s.length();
        for (int i = 0; i < len; i++) {
            char c = s.charAt(i);
            if (c < '0' || c > '9') {
                return false;
            }
        }
        return true;
    }

    private static boolean isAsciiHex(String s) {
        int len = s.length();
        for (int i = 0; i < len; i++) {
            char c = s.charAt(i);
            boolean digit = c >= '0' && c <= '9';
            boolean lower = c >= 'a' && c <= 'f';
            boolean upper = c >= 'A' && c <= 'F';
            if (!digit && !lower && !upper) {
                return false;
            }
        }
        return true;
    }

    private static int propertyPriority(String key) {
        switch (key) {
            case PROP_PERF_ENABLED:
                return -1;
            case KEY_PROFILE:
                return 0;
            case KEY_FEATURE_MASK:
                return 1;
            case PROP_PERF_IDLE:
            case KEY_ENTITY_CULL:
            case KEY_BE_CULL:
            case KEY_SECTION_CULL:
            case KEY_CAVE_GRAPH:
            case KEY_LIGHTMAP_CACHE:
            case KEY_FOG_CACHE:
            case KEY_SKY_CACHE:
            case KEY_QUAD_INTERN:
            case KEY_RANDOM_TICK:
            case KEY_IMMEDIATE_BATCH:
            case KEY_FRAME_PACER:
            case KEY_BENCHMARK_MODE:
            case KEY_MDI_TERRAIN:
            case KEY_SHADED_MDI:
            case KEY_SERVER_ACCEL:
                return 2;
            case KEY_ENABLED:
                return 3;
            case KEY_INVALIDATE_ALL:
                return 4;
            case KEY_RESET_COUNTERS:
                return 5;
            default:
                return 6;
        }
    }
}
