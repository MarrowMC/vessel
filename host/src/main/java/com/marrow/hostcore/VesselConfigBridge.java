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
 * {@link #applySystemProperties()} (reading {@code -Dvessel.*} JVM properties and the optional
 * {@code MARROW_BENCH_AB=1} environment variable).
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

    private static final Object LOCK = new Object();

    private static volatile boolean benchmarkMode;
    private static volatile boolean mdiTerrainEnabled;
    private static volatile boolean serverAccelEnabled;

    private static final AtomicLong APPLIED_CONFIGS = new AtomicLong();
    private static final AtomicLong REJECTED_CONFIGS = new AtomicLong();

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
        synchronized (LOCK) {
            return applyConfigLocked(key, value);
        }
    }

    /**
     * Applies all {@code -Dvessel.*} JVM system properties in deterministic precedence order,
     * followed by the optional {@value #ENV_BENCH_AB} environment variable (which forces
     * {@link #isBenchmarkMode()} to {@code true} when set to a truthy boolean such as {@code "1"}).
     *
     * <p>Precedence order (later entries override earlier ones): {@code vessel.profile},
     * {@code vessel.feature_mask}, individual subsystem/engine toggles (alphabetical),
     * {@code vessel.enabled}, {@code vessel.invalidate_all}, {@code vessel.reset_counters},
     * and any remaining {@code vessel.*} keys (alphabetical, recorded as rejected).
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
                if (name != null && name.startsWith(PREFIX)) {
                    keys.add(name);
                }
            }
        }
        if (keys.size() > 1) {
            Collections.sort(keys, PROPERTY_ORDER);
        }
        int applied = 0;
        synchronized (LOCK) {
            for (int i = 0; i < keys.size(); i++) {
                String key = keys.get(i);
                if (applyConfigLocked(key, props.getProperty(key))) {
                    applied++;
                }
            }
            if (benchAbEnv != null) {
                String trimmed = benchAbEnv.trim();
                if (!trimmed.isEmpty()) {
                    int parsed = parseBoolean(trimmed);
                    if (parsed == BOOL_TRUE) {
                        if (!benchmarkMode) {
                            benchmarkMode = true;
                            APPLIED_CONFIGS.incrementAndGet();
                            applied++;
                        }
                    } else if (parsed == BOOL_INVALID) {
                        REJECTED_CONFIGS.incrementAndGet();
                    }
                }
            }
        }
        return applied;
    }

    /** Returns {@code true} when benchmark mode is active (FPS throttling must be bypassed). */
    public static boolean isBenchmarkMode() {
        return benchmarkMode;
    }

    /** Returns {@code true} when the MDI terrain engine flag is enabled. */
    public static boolean isMdiTerrainEnabled() {
        return mdiTerrainEnabled;
    }

    /** Returns {@code true} when the server-side acceleration engine flag is enabled. */
    public static boolean isServerAccelEnabled() {
        return serverAccelEnabled;
    }

    /** Returns the canonical profile name matching the currently active Vessel state. */
    public static String activeProfile() {
        boolean enabled;
        int mask;
        boolean mdi;
        synchronized (LOCK) {
            enabled = VesselPatchHooks.isEnabled();
            mask = VesselPatchHooks.featureMask();
            mdi = mdiTerrainEnabled;
        }
        return resolveProfile(enabled, mask, mdi);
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
        TelemetrySnapshot snap;
        boolean bench;
        boolean mdi;
        boolean srv;
        long errors;
        long applied;
        long rejected;
        synchronized (LOCK) {
            snap = VesselPatchHooks.snapshot();
            bench = benchmarkMode;
            mdi = mdiTerrainEnabled;
            srv = serverAccelEnabled;
            errors = VesselPatchHooks.errorCount();
            applied = APPLIED_CONFIGS.get();
            rejected = REJECTED_CONFIGS.get();
        }
        String profile = resolveProfile(snap.enabled(), snap.featureMask(), mdi);
        StringBuilder sb = new StringBuilder(384);
        sb.append("{\"enabled\":").append(snap.enabled())
            .append(",\"profile\":");
        HostDiagRing.appendJsonString(sb, profile);
        sb.append(",\"feature_mask\":").append(snap.featureMask())
            .append(",\"benchmark_mode\":").append(bench)
            .append(",\"mdi_terrain\":").append(mdi)
            .append(",\"server_accel\":").append(srv)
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
            benchmarkMode = false;
            mdiTerrainEnabled = false;
            serverAccelEnabled = false;
            APPLIED_CONFIGS.set(0L);
            REJECTED_CONFIGS.set(0L);
            VesselPatchHooks.resetForTest();
        }
    }

    private static boolean applyConfigLocked(String key, String value) {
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
                VesselPatchHooks.setEnabled(parsed == BOOL_TRUE);
                return accept();
            }
            case KEY_PROFILE:
                return applyProfileLocked(trimmed);
            case KEY_FEATURE_MASK: {
                long parsed = parseFeatureMask(trimmed);
                if (parsed < 0L) {
                    return reject();
                }
                VesselPatchHooks.setFeatureMask((int) parsed);
                return accept();
            }
            case KEY_ENTITY_CULL:
                return applyFeatureBitLocked(VesselPatchHooks.MASK_ENTITY_CULL, trimmed);
            case KEY_BE_CULL:
                return applyFeatureBitLocked(VesselPatchHooks.MASK_BE_CULL, trimmed);
            case KEY_SECTION_CULL:
                return applyFeatureBitLocked(VesselPatchHooks.MASK_SECTION_CULL, trimmed);
            case KEY_CAVE_GRAPH:
                return applyFeatureBitLocked(VesselPatchHooks.MASK_CAVE_GRAPH, trimmed);
            case KEY_LIGHTMAP_CACHE:
                return applyFeatureBitLocked(VesselPatchHooks.MASK_LIGHTMAP_CACHE, trimmed);
            case KEY_FOG_CACHE:
                return applyFeatureBitLocked(VesselPatchHooks.MASK_FOG_CACHE, trimmed);
            case KEY_SKY_CACHE:
                return applyFeatureBitLocked(VesselPatchHooks.MASK_SKY_CACHE, trimmed);
            case KEY_QUAD_INTERN:
                return applyFeatureBitLocked(VesselPatchHooks.MASK_QUAD_INTERN, trimmed);
            case KEY_RANDOM_TICK:
                return applyFeatureBitLocked(VesselPatchHooks.MASK_RANDOM_TICK, trimmed);
            case KEY_IMMEDIATE_BATCH:
                return applyFeatureBitLocked(VesselPatchHooks.MASK_IMMEDIATE_BATCH, trimmed);
            case KEY_FRAME_PACER:
                return applyFeatureBitLocked(VesselPatchHooks.MASK_FRAME_PACER, trimmed);
            case KEY_BENCHMARK_MODE: {
                int parsed = parseBoolean(trimmed);
                if (parsed == BOOL_INVALID) {
                    return reject();
                }
                benchmarkMode = parsed == BOOL_TRUE;
                return accept();
            }
            case KEY_MDI_TERRAIN: {
                int parsed = parseBoolean(trimmed);
                if (parsed == BOOL_INVALID) {
                    return reject();
                }
                mdiTerrainEnabled = parsed == BOOL_TRUE;
                return accept();
            }
            case KEY_SERVER_ACCEL: {
                int parsed = parseBoolean(trimmed);
                if (parsed == BOOL_INVALID) {
                    return reject();
                }
                serverAccelEnabled = parsed == BOOL_TRUE;
                return accept();
            }
            case KEY_RESET_COUNTERS: {
                int parsed = parseBoolean(trimmed);
                if (parsed == BOOL_INVALID) {
                    return reject();
                }
                if (parsed == BOOL_TRUE) {
                    VesselPatchHooks.resetCounters();
                }
                return accept();
            }
            case KEY_INVALIDATE_ALL: {
                int parsed = parseBoolean(trimmed);
                if (parsed == BOOL_INVALID) {
                    return reject();
                }
                if (parsed == BOOL_TRUE) {
                    VesselPatchHooks.invalidateAll();
                }
                return accept();
            }
            default:
                return reject();
        }
    }

    private static boolean applyProfileLocked(String trimmed) {
        String normalized = trimmed.toLowerCase(Locale.ROOT);
        switch (normalized) {
            case PROFILE_OFF:
                // Disable master gate before clearing mask and auxiliary engine flags.
                VesselPatchHooks.setEnabled(false);
                VesselPatchHooks.setFeatureMask(MASK_OFF);
                mdiTerrainEnabled = false;
                serverAccelEnabled = false;
                return accept();
            case PROFILE_SAFE:
                mdiTerrainEnabled = false;
                VesselPatchHooks.setFeatureMask(MASK_SAFE);
                VesselPatchHooks.setEnabled(true);
                return accept();
            case PROFILE_BALANCED:
                mdiTerrainEnabled = false;
                VesselPatchHooks.setFeatureMask(MASK_BALANCED);
                VesselPatchHooks.setEnabled(true);
                return accept();
            case PROFILE_MAX:
                mdiTerrainEnabled = true;
                VesselPatchHooks.setFeatureMask(MASK_MAX);
                VesselPatchHooks.setEnabled(true);
                return accept();
            default:
                return reject();
        }
    }

    private static boolean applyFeatureBitLocked(int bit, String trimmed) {
        int parsed = parseBoolean(trimmed);
        if (parsed == BOOL_INVALID) {
            return reject();
        }
        if (parsed == BOOL_TRUE) {
            VesselPatchHooks.enableFeature(bit);
        } else {
            VesselPatchHooks.disableFeature(bit);
        }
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
            case KEY_PROFILE:
                return 0;
            case KEY_FEATURE_MASK:
                return 1;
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
