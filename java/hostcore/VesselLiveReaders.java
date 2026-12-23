package com.marrow.hostcore;

import com.marrow.bridge.MarrowBridge;
import java.lang.invoke.MethodHandle;
import java.lang.invoke.MethodHandles;
import java.lang.invoke.MethodType;
import java.lang.ref.Reference;
import java.lang.ref.ReferenceQueue;
import java.lang.ref.WeakReference;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.IntConsumer;
import java.util.function.LongSupplier;
import java.util.function.ToIntFunction;
import java.util.function.ToLongFunction;

/**
 * Pure Java 8, {@link SymbolTable}-driven factories for the live data readers consumed by
 * {@link VesselSuite}: {@link VesselSuite.EntityAabbReader},
 * {@link VesselSuite.BlockEntityPosReader}, the Minecraft 26.1.2+
 * {@code LightmapRenderState} key provider, and {@link VesselSuite.ServerTickKeyReader}.
 *
 * <p>Every factory fails closed by returning {@code null} (never throwing on missing mappings,
 * absent classes, or inaccessible members). Bound readers invoke pre-adapted
 * {@link MethodHandle}s with {@code invokeExact} so steady-state reads perform zero heap
 * allocations.
 */
public final class VesselLiveReaders {
    /** Canonical internal name for Minecraft 1.7.10 {@code Entity}. */
    public static final String CLS_ENTITY_17 = "net/minecraft/entity/Entity";
    /** Canonical internal name for Minecraft 1.7.10 {@code AxisAlignedBB}. */
    public static final String CLS_AABB_17 = "net/minecraft/util/AxisAlignedBB";
    /** Canonical internal name for Minecraft 1.7.10 {@code TileEntity}. */
    public static final String CLS_TILE_ENTITY_17 = "net/minecraft/tileentity/TileEntity";

    /** Canonical internal name for modern {@code Entity}. */
    public static final String CLS_ENTITY = "net/minecraft/world/entity/Entity";
    /** Canonical internal name for modern {@code AABB}. */
    public static final String CLS_AABB = "net/minecraft/world/phys/AABB";
    /** Canonical internal name for modern {@code BlockEntity}. */
    public static final String CLS_BLOCK_ENTITY =
        "net/minecraft/world/level/block/entity/BlockEntity";
    /** Canonical internal name for modern {@code BlockPos}. */
    public static final String CLS_BLOCK_POS = "net/minecraft/core/BlockPos";
    /** Canonical internal name for Minecraft 26.1.2 {@code LightmapRenderState}. */
    public static final String CLS_LIGHTMAP_RENDER_STATE =
        "net/minecraft/client/renderer/state/LightmapRenderState";
    /** Canonical internal name for JOML read-only 3D float vector ({@code Vector3fc}). */
    public static final String CLS_VEC3FC = "org/joml/Vector3fc";

    /** Canonical internal name for modern {@code HopperBlockEntity}. */
    public static final String CLS_HOPPER_BLOCK_ENTITY =
        "net/minecraft/world/level/block/entity/HopperBlockEntity";
    /** Canonical internal name for modern {@code HopperBlock}. */
    public static final String CLS_HOPPER_BLOCK = "net/minecraft/world/level/block/HopperBlock";
    /** Canonical internal name for modern {@code Block}. */
    public static final String CLS_BLOCK = "net/minecraft/world/level/block/Block";
    /** Canonical internal name for modern {@code BlockState}. */
    public static final String CLS_BLOCK_STATE =
        "net/minecraft/world/level/block/state/BlockState";
    /** Canonical internal name for modern {@code StateHolder}. */
    public static final String CLS_STATE_HOLDER =
        "net/minecraft/world/level/block/state/StateHolder";
    /** Canonical internal name for modern {@code Property}. */
    public static final String CLS_PROPERTY =
        "net/minecraft/world/level/block/state/properties/Property";
    /** Canonical internal name for modern {@code Level}. */
    public static final String CLS_LEVEL = "net/minecraft/world/level/Level";
    /** Canonical internal name for modern {@code ResourceKey}. */
    public static final String CLS_RESOURCE_KEY = "net/minecraft/resources/ResourceKey";
    /** Canonical internal name for Minecraft 1.21.1 {@code ResourceLocation}. */
    public static final String CLS_RESOURCE_LOCATION = "net/minecraft/resources/ResourceLocation";
    /** Canonical internal name for Minecraft 26.1.2 {@code Identifier}. */
    public static final String CLS_IDENTIFIER = "net/minecraft/resources/Identifier";
    /** Canonical internal name for modern {@code GoalSelector}. */
    public static final String CLS_GOAL_SELECTOR = "net/minecraft/world/entity/ai/goal/GoalSelector";

    /**
     * Sentinel {@code entityId} written to {@link VesselSuite.GoalTickKey#entityId} when keying a
     * standalone {@code GoalSelector} instance by {@link #goalSelectorId(Object)}. Disjoint from
     * non-negative vanilla entity IDs so selector-level cooldowns never collide with entity-level
     * entries in {@link VesselServerAccel.GoalCooldownTable}.
     */
    public static final int GOAL_SELECTOR_IDENTITY_ENTITY_ID = Integer.MIN_VALUE;

    private static final String DESC_GET_AABB = "()L" + CLS_AABB + ";";
    private static final String DESC_GET_BLOCK_POS = "()L" + CLS_BLOCK_POS + ";";
    private static final String DESC_BLOCK_GET_ID = "(L" + CLS_BLOCK_STATE + ";)I";
    private static final String DESC_LEVEL_DIMENSION = "()L" + CLS_RESOURCE_KEY + ";";
    private static final String DESC_RK_LOCATION = "()L" + CLS_RESOURCE_LOCATION + ";";
    private static final String DESC_RK_IDENTIFIER = "()L" + CLS_IDENTIFIER + ";";
    private static final String DESC_STATE_GET_VALUE =
        "(L" + CLS_PROPERTY + ";)Ljava/lang/Comparable;";
    private static final String DESC_STATE_HAS_PROPERTY = "(L" + CLS_PROPERTY + ";)Z";

    private static final MethodType MT_O_ = MethodType.methodType(Object.class);
    private static final MethodType MT_F_ = MethodType.methodType(float.class);
    private static final MethodType MT_V_O = MethodType.methodType(void.class, Object.class);
    private static final MethodType MT_O_O = MethodType.methodType(Object.class, Object.class);
    private static final MethodType MT_O_OO =
        MethodType.methodType(Object.class, Object.class, Object.class);
    private static final MethodType MT_Z_O = MethodType.methodType(boolean.class, Object.class);
    private static final MethodType MT_Z_OO =
        MethodType.methodType(boolean.class, Object.class, Object.class);
    private static final MethodType MT_B_O = MethodType.methodType(byte.class, Object.class);
    private static final MethodType MT_S_O = MethodType.methodType(short.class, Object.class);
    private static final MethodType MT_C_O = MethodType.methodType(char.class, Object.class);
    private static final MethodType MT_I_O = MethodType.methodType(int.class, Object.class);
    private static final MethodType MT_J_O = MethodType.methodType(long.class, Object.class);
    private static final MethodType MT_F_O = MethodType.methodType(float.class, Object.class);
    private static final MethodType MT_D_O = MethodType.methodType(double.class, Object.class);

    private static final byte KIND_BOOLEAN = 0;
    private static final byte KIND_BYTE = 1;
    private static final byte KIND_SHORT = 2;
    private static final byte KIND_CHAR = 3;
    private static final byte KIND_INT = 4;
    private static final byte KIND_LONG = 5;
    private static final byte KIND_FLOAT = 6;
    private static final byte KIND_DOUBLE = 7;
    private static final byte KIND_VEC3FC = 8;

    private static final long SPLITMIX_GAMMA = 0x9E3779B97F4A7C15L;
    private static final long LM_SEED = 0x243F6A8885A308D3L;
    private static final long VEC3_NULL_TAG = 0xD1B54A32D192ED03L;
    private static final long VEC3_PRESENT_TAG = 0x94D049BB133111EBL;

    private static final Comparator<Field> FIELD_ORDER = new Comparator<Field>() {
        @Override
        public int compare(Field a, Field b) {
            int c = a.getDeclaringClass().getName().compareTo(b.getDeclaringClass().getName());
            if (c != 0) {
                return c;
            }
            c = a.getName().compareTo(b.getName());
            if (c != 0) {
                return c;
            }
            return a.getType().getName().compareTo(b.getType().getName());
        }
    };

    private static final Object SELECTOR_ID_LOCK = new Object();
    private static final Map<WeakSelectorKey, Integer> SELECTOR_IDS =
        new HashMap<WeakSelectorKey, Integer>();
    private static final Set<Integer> ACTIVE_SELECTOR_IDS = new HashSet<Integer>();
    private static final ReferenceQueue<Object> SELECTOR_ID_QUEUE = new ReferenceQueue<Object>();
    private static final SelectorLookupKey SELECTOR_LOOKUP_KEY = new SelectorLookupKey();
    private static int nextSelectorId = 1;
    static volatile ToIntFunction<Object> selectorIdentityHashForTest;
    static volatile IntConsumer beforeAttachSlotHookForTest;

    private static final class WeakSelectorKey extends WeakReference<Object> {
        final int identityHash;

        WeakSelectorKey(Object selector, int identityHash, ReferenceQueue<Object> queue) {
            super(selector, queue);
            this.identityHash = identityHash;
        }

        @Override
        public int hashCode() {
            return identityHash;
        }

        @Override
        public boolean equals(Object obj) {
            if (this == obj) {
                return true;
            }
            Object mine = get();
            if (mine == null) {
                return false;
            }
            if (obj instanceof WeakSelectorKey) {
                WeakSelectorKey other = (WeakSelectorKey) obj;
                return identityHash == other.identityHash && mine == other.get();
            }
            if (obj instanceof SelectorLookupKey) {
                SelectorLookupKey other = (SelectorLookupKey) obj;
                return identityHash == other.identityHash && mine == other.referent;
            }
            return false;
        }
    }

    private static final class SelectorLookupKey {
        Object referent;
        int identityHash;

        @Override
        public int hashCode() {
            return identityHash;
        }

        @Override
        public boolean equals(Object obj) {
            if (this == obj) {
                return true;
            }
            if (obj instanceof WeakSelectorKey) {
                WeakSelectorKey other = (WeakSelectorKey) obj;
                return identityHash == other.identityHash && referent == other.get();
            }
            if (obj instanceof SelectorLookupKey) {
                SelectorLookupKey other = (SelectorLookupKey) obj;
                return identityHash == other.identityHash && referent == other.referent;
            }
            return false;
        }
    }

    private static void expungeStaleSelectorIdsLocked() {
        Reference<?> ref;
        while ((ref = SELECTOR_ID_QUEUE.poll()) != null) {
            Integer removed = SELECTOR_IDS.remove(ref);
            if (removed != null) {
                ACTIVE_SELECTOR_IDS.remove(removed);
            }
        }
    }

    static int trackedGoalSelectorIdCountForTest() {
        synchronized (SELECTOR_ID_LOCK) {
            expungeStaleSelectorIdsLocked();
            return SELECTOR_IDS.size();
        }
    }

    private static void runBeforeAttachSlotHookForTest(int slot) {
        IntConsumer hook = beforeAttachSlotHookForTest;
        if (hook != null) {
            hook.accept(slot);
        }
    }

    private VesselLiveReaders() {
    }

    /**
     * Returns a stable, non-zero, collision-free identity identifier for a live
     * {@code GoalSelector} instance (or {@code 0} when {@code selector} is {@code null}), matching
     * the value written to {@link VesselSuite.GoalTickKey#goalOrSelectorId} by
     * {@link #bindServerTickKeyReader}.
     *
     * <p>Instances are keyed by weak reference identity ({@code ==}) rather than
     * {@code equals}/{@code hashCode} or bare {@link System#identityHashCode}, so distinct live
     * selectors with identical identity hash codes never collide and collected selectors are
     * reclaimed without pinning.
     */
    public static int goalSelectorId(Object selector) {
        if (selector == null) {
            return 0;
        }
        ToIntFunction<Object> hashOverride = selectorIdentityHashForTest;
        int idHash = hashOverride != null
            ? hashOverride.applyAsInt(selector)
            : System.identityHashCode(selector);
        synchronized (SELECTOR_ID_LOCK) {
            expungeStaleSelectorIdsLocked();
            SELECTOR_LOOKUP_KEY.referent = selector;
            SELECTOR_LOOKUP_KEY.identityHash = idHash;
            Integer existing;
            try {
                existing = SELECTOR_IDS.get(SELECTOR_LOOKUP_KEY);
            } finally {
                SELECTOR_LOOKUP_KEY.referent = null;
            }
            if (existing != null) {
                return existing.intValue();
            }
            int start = nextSelectorId;
            int id = start;
            while (id == 0 || ACTIVE_SELECTOR_IDS.contains(Integer.valueOf(id))) {
                id++;
                if (id == start) {
                    throw new IllegalStateException("Exhausted unique GoalSelector identity IDs");
                }
            }
            nextSelectorId = (id + 1 == 0) ? 1 : id + 1;
            Integer boxed = Integer.valueOf(id);
            SELECTOR_IDS.put(new WeakSelectorKey(selector, idHash, SELECTOR_ID_QUEUE), boxed);
            ACTIVE_SELECTOR_IDS.add(boxed);
            return id;
        }
    }

    /**
     * Binds a zero-allocation {@link VesselSuite.EntityAabbReader} for {@code mcVersion}, or
     * returns {@code null} when required {@link SymbolTable} entries or classes are absent.
     */
    public static VesselSuite.EntityAabbReader bindEntityAabbReader(
        int mcVersion,
        SymbolTable sym,
        ClassLoader loader
    ) {
        return bindEntityAabbReader(mcVersion, sym, loader, null);
    }

    /**
     * Binds a zero-allocation {@link VesselSuite.EntityAabbReader} for {@code mcVersion} with
     * optional diagnostics, returning {@code null} when required bindings are absent.
     *
     * <p>Writes finite, non-inverted AABBs inflated by {@code +0.5d} on each axis via
     * {@link HostCoreRuntime#writeInflatedEntityAabb} (falling back to the {@code [x-2..x+2]}
     * box via {@link HostCoreRuntime#writeFallbackEntityAabb} when optional position accessors
     * are bound), matching {@code MinecraftAdapter17/21/26}.
     */
    public static VesselSuite.EntityAabbReader bindEntityAabbReader(
        int mcVersion,
        SymbolTable sym,
        ClassLoader loader,
        HostDiagRing diag
    ) {
        if (sym == null) {
            return null;
        }
        ClassLoader cl = effectiveLoader(loader);
        MethodHandles.Lookup pub = MethodHandles.publicLookup();
        if (mcVersion == HostAbi.MC_1_7_10) {
            return bindEntityAabbReader17(sym, cl, pub, diag);
        }
        if (mcVersion == HostAbi.MC_1_21_1 || mcVersion == HostAbi.MC_26_1_2) {
            return bindEntityAabbReaderModern(mcVersion == HostAbi.MC_1_21_1, sym, cl, pub, diag);
        }
        return null;
    }

    /**
     * Binds a zero-allocation {@link VesselSuite.BlockEntityPosReader} for {@code mcVersion}, or
     * returns {@code null} when required {@link SymbolTable} entries or classes are absent.
     */
    public static VesselSuite.BlockEntityPosReader bindBlockEntityPosReader(
        int mcVersion,
        SymbolTable sym,
        ClassLoader loader
    ) {
        return bindBlockEntityPosReader(mcVersion, sym, loader, null);
    }

    /**
     * Binds a zero-allocation {@link VesselSuite.BlockEntityPosReader} for {@code mcVersion} with
     * optional diagnostics, returning {@code null} when required bindings are absent.
     */
    public static VesselSuite.BlockEntityPosReader bindBlockEntityPosReader(
        int mcVersion,
        SymbolTable sym,
        ClassLoader loader,
        HostDiagRing diag
    ) {
        if (sym == null) {
            return null;
        }
        ClassLoader cl = effectiveLoader(loader);
        MethodHandles.Lookup pub = MethodHandles.publicLookup();
        if (mcVersion == HostAbi.MC_1_7_10) {
            Class<?> clsTe = resolveClassOpt(sym, cl, CLS_TILE_ENTITY_17, diag);
            if (clsTe == null) {
                return null;
            }
            MethodHandle gx = bindFieldGetterOpt(
                sym, cl, pub, clsTe, CLS_TILE_ENTITY_17, "xCoord", false, int.class, null, MT_I_O, diag);
            MethodHandle gy = bindFieldGetterOpt(
                sym, cl, pub, clsTe, CLS_TILE_ENTITY_17, "yCoord", false, int.class, null, MT_I_O, diag);
            MethodHandle gz = bindFieldGetterOpt(
                sym, cl, pub, clsTe, CLS_TILE_ENTITY_17, "zCoord", false, int.class, null, MT_I_O, diag);
            if (gx == null || gy == null || gz == null) {
                return null;
            }
            return new BlockEntityPosReader17(clsTe, gx, gy, gz, diag);
        }
        if (mcVersion == HostAbi.MC_1_21_1 || mcVersion == HostAbi.MC_26_1_2) {
            Class<?> clsBe = resolveClassOpt(sym, cl, CLS_BLOCK_ENTITY, diag);
            Class<?> clsPos = resolveClassOpt(sym, cl, CLS_BLOCK_POS, diag);
            if (clsBe == null || clsPos == null) {
                return null;
            }
            MethodHandle getPos = bindMethodOpt(
                sym, cl, pub, clsBe, CLS_BLOCK_ENTITY, "getBlockPos", DESC_GET_BLOCK_POS,
                false, clsPos, MT_O_O, diag);
            MethodHandle asLong = bindMethodOpt(
                sym, cl, pub, clsPos, CLS_BLOCK_POS, "asLong", "()J",
                false, long.class, MT_J_O, diag);
            if (getPos == null || asLong == null) {
                return null;
            }
            return new BlockEntityPosReaderModern(clsBe, clsPos, getPos, asLong, diag);
        }
        return null;
    }

    /**
     * Binds a zero-allocation 64-bit key provider for Minecraft 26.1.2+
     * {@code net.minecraft.client.renderer.state.LightmapRenderState}, or returns {@code null} if
     * the class is missing, has no instance fields, or contains an unexpected non-primitive field.
     */
    public static ToLongFunction<Object> bindLightmapRenderStateKeyProvider26(
        SymbolTable sym,
        ClassLoader loader,
        LongSupplier envKeySupplier
    ) {
        return bindLightmapRenderStateKeyProvider26(sym, loader, envKeySupplier, null);
    }

    /**
     * Binds a zero-allocation 64-bit key provider for Minecraft 26.1.2+
     * {@code LightmapRenderState} with optional diagnostics.
     *
     * <p>Hashes every declared non-static field across the resolved class and its superclasses
     * (all 8 Java primitives plus {@code org.joml.Vector3fc} via {@code x()}/{@code y()}/{@code z()},
     * because vanilla 26.1.2 {@code LightmapRenderState} holds 7 primitive fields and 4
     * {@code Vector3fc} color fields mutated in place) using {@link Float#floatToRawIntBits} and
     * {@link Double#doubleToRawLongBits} combined with SplitMix64 mixing and optional
     * {@code envKeySupplier}. Any other non-primitive field fails closed to {@code null} so a
     * stale lightmap can never be cached.
     */
    public static ToLongFunction<Object> bindLightmapRenderStateKeyProvider26(
        SymbolTable sym,
        ClassLoader loader,
        LongSupplier envKeySupplier,
        HostDiagRing diag
    ) {
        if (sym == null) {
            return null;
        }
        ClassLoader cl = effectiveLoader(loader);
        Class<?> stateClass = resolveClassOpt(sym, cl, CLS_LIGHTMAP_RENDER_STATE, diag);
        if (stateClass == null || stateClass.isInterface()
            || stateClass.isPrimitive() || stateClass.isArray()) {
            return null;
        }
        List<Field> fields = new ArrayList<Field>();
        try {
            for (Class<?> cur = stateClass; cur != null && cur != Object.class; cur = cur.getSuperclass()) {
                Field[] declared = cur.getDeclaredFields();
                for (int i = 0; i < declared.length; i++) {
                    Field f = declared[i];
                    if (!Modifier.isStatic(f.getModifiers())) {
                        fields.add(f);
                    }
                }
            }
        } catch (LinkageError | RuntimeException e) {
            logBindMiss(diag, "VESSEL_READER_LM_SCAN_FAIL",
                "Failed to inspect LightmapRenderState fields: " + e);
            return null;
        }
        if (fields.isEmpty()) {
            logBindMiss(diag, "VESSEL_READER_LM_EMPTY", "LightmapRenderState has no instance fields");
            return null;
        }
        Collections.sort(fields, FIELD_ORDER);

        MethodHandles.Lookup pub = MethodHandles.publicLookup();
        int n = fields.size();
        byte[] kinds = new byte[n];
        MethodHandle[] getters = new MethodHandle[n];

        boolean vecChecked = false;
        Class<?> vec3fcClass = null;
        MethodHandle vecX = null;
        MethodHandle vecY = null;
        MethodHandle vecZ = null;

        for (int i = 0; i < n; i++) {
            Field f = fields.get(i);
            Class<?> ft;
            try {
                ft = f.getType();
            } catch (LinkageError | RuntimeException e) {
                logBindMiss(diag, "VESSEL_READER_LM_FIELD_TYPE",
                    "Failed to resolve LightmapRenderState field type " + f.getName() + ": " + e);
                return null;
            }
            byte kind;
            MethodType adapted;
            if (ft == boolean.class) {
                kind = KIND_BOOLEAN;
                adapted = MT_Z_O;
            } else if (ft == byte.class) {
                kind = KIND_BYTE;
                adapted = MT_B_O;
            } else if (ft == short.class) {
                kind = KIND_SHORT;
                adapted = MT_S_O;
            } else if (ft == char.class) {
                kind = KIND_CHAR;
                adapted = MT_C_O;
            } else if (ft == int.class) {
                kind = KIND_INT;
                adapted = MT_I_O;
            } else if (ft == long.class) {
                kind = KIND_LONG;
                adapted = MT_J_O;
            } else if (ft == float.class) {
                kind = KIND_FLOAT;
                adapted = MT_F_O;
            } else if (ft == double.class) {
                kind = KIND_DOUBLE;
                adapted = MT_D_O;
            } else {
                if (!vecChecked) {
                    vecChecked = true;
                    Vec3fcHandles vh = bindVec3fc(sym, cl, pub, diag);
                    if (vh != null) {
                        vec3fcClass = vh.cls;
                        vecX = vh.x;
                        vecY = vh.y;
                        vecZ = vh.z;
                    }
                }
                if (vec3fcClass != null && vec3fcClass.equals(ft)) {
                    kind = KIND_VEC3FC;
                    adapted = MT_O_O;
                } else {
                    logBindMiss(diag, "VESSEL_READER_LM_UNEXPECTED_FIELD",
                        "Unexpected non-primitive field on LightmapRenderState: "
                            + f.getName() + " (" + ft.getName() + ")");
                    return null;
                }
            }
            MethodHandle getter = unreflectFieldGetterOpt(pub, f, adapted, diag);
            if (getter == null) {
                return null;
            }
            kinds[i] = kind;
            getters[i] = getter;
        }
        return new LightmapRenderStateKeyProvider(
            stateClass, kinds, getters, vecX, vecY, vecZ, envKeySupplier);
    }

    /**
     * Binds a {@link VesselSuite.ServerTickKeyReader} for modern Minecraft ({@code 1.21.1} and
     * {@code 26.1.2}) covering {@code HopperBlockEntity} position/block-state and
     * {@code GoalSelector} identity/cooldown checks, or returns {@code null} when neither hook
     * can be bound, {@code mcVersion} is unsupported (including {@code 1.7.10}), or
     * {@code tickSupplier} is {@code null}.
     */
    public static VesselSuite.ServerTickKeyReader bindServerTickKeyReader(
        int mcVersion,
        SymbolTable sym,
        ClassLoader loader,
        LongSupplier tickSupplier
    ) {
        return bindServerTickKeyReader(mcVersion, sym, loader, tickSupplier, null);
    }

    /**
     * Binds a {@link VesselSuite.ServerTickKeyReader} for {@code 1.21.1} and {@code 26.1.2} with
     * optional diagnostics. {@code readRecipeKey} always returns {@code false} (fail open) unless
     * exact ingredient extraction is mapped separately.
     *
     * <p>When {@code HopperBlockEntity} is bound, callers recording sleeping hoppers in
     * {@link VesselServerAccel.HopperSleepCache} must invalidate on adjacent container/neighbor
     * changes because vanilla containers expose no revision counter ({@code sourceRev} and
     * {@code destRev} are reported as {@code 0L}, and {@code hasEntityEpoch} is left {@code false}
     * so {@link VesselServerAccel#entitySectionBucket()} is consulted).
     */
    public static VesselSuite.ServerTickKeyReader bindServerTickKeyReader(
        int mcVersion,
        SymbolTable sym,
        ClassLoader loader,
        LongSupplier tickSupplier,
        HostDiagRing diag
    ) {
        if (sym == null || tickSupplier == null) {
            return null;
        }
        if (mcVersion != HostAbi.MC_1_21_1 && mcVersion != HostAbi.MC_26_1_2) {
            return null;
        }
        boolean is26 = mcVersion == HostAbi.MC_26_1_2;
        ClassLoader cl = effectiveLoader(loader);
        MethodHandles.Lookup pub = MethodHandles.publicLookup();

        HopperHandles hopper = bindHopperHandles(is26, sym, cl, pub, diag);
        Class<?> clsGoalSelector = bindGoalSelectorClass(sym, cl, pub, diag);
        if (hopper == null && clsGoalSelector == null) {
            return null;
        }
        return new ServerTickKeyReaderImpl(hopper, clsGoalSelector, tickSupplier, diag);
    }

    /**
     * Binds and attaches any available readers to empty slots on {@code suite} (without
     * {@code envKeySupplier} or {@code tickSupplier}), returning the number of newly attached
     * readers. Existing non-null suite slots are preserved.
     */
    public static int attachAllIfReady(
        int mcVersion,
        SymbolTable sym,
        ClassLoader loader,
        VesselSuite suite
    ) {
        return attachAllIfReady(mcVersion, sym, loader, suite, null, null, null);
    }

    /**
     * Binds and attaches any available readers to empty slots on {@code suite}, returning the
     * number of newly attached readers ({@code 0..4}). Existing non-null suite slots are preserved
     * so caller-owned readers are never clobbered.
     */
    public static int attachAllIfReady(
        int mcVersion,
        SymbolTable sym,
        ClassLoader loader,
        VesselSuite suite,
        LongSupplier envKeySupplier,
        LongSupplier tickSupplier
    ) {
        return attachAllIfReady(mcVersion, sym, loader, suite, envKeySupplier, tickSupplier, null);
    }

    /**
     * Binds and attaches any available readers to empty slots on {@code suite} with optional
     * diagnostics, invoking {@link VesselSuite#setEntityAabbReader},
     * {@link VesselSuite#setBlockEntityPosReader},
     * {@link VesselSuite#setLightmapRenderStateKeyProvider} (on {@code 26.1.2}), and
     * {@link VesselSuite#setServerTickKeyReader} whenever the bound reader is non-null, the
     * corresponding suite slot is still {@code null}, and the suite has not started closing or
     * advanced its shutdown generation since binding began (binding outside the suite lock and
     * installing atomically under the suite setter lock). Returns the count of newly attached
     * readers ({@code 0..4}).
     */
    public static int attachAllIfReady(
        int mcVersion,
        SymbolTable sym,
        ClassLoader loader,
        VesselSuite suite,
        LongSupplier envKeySupplier,
        LongSupplier tickSupplier,
        HostDiagRing diag
    ) {
        if (suite == null || sym == null) {
            return 0;
        }
        if (mcVersion != HostAbi.MC_1_7_10
            && mcVersion != HostAbi.MC_1_21_1
            && mcVersion != HostAbi.MC_26_1_2) {
            return 0;
        }
        long expectedGen = suite.shutdownGeneration();
        int attached = 0;
        if (suite.entityAabbReader() == null) {
            VesselSuite.EntityAabbReader er = bindEntityAabbReader(mcVersion, sym, loader, diag);
            if (er != null) {
                runBeforeAttachSlotHookForTest(0);
                if (suite.setEntityAabbReaderIfAbsent(er, expectedGen)) {
                    attached++;
                }
            }
        }
        if (suite.blockEntityPosReader() == null) {
            VesselSuite.BlockEntityPosReader ber =
                bindBlockEntityPosReader(mcVersion, sym, loader, diag);
            if (ber != null) {
                runBeforeAttachSlotHookForTest(1);
                if (suite.setBlockEntityPosReaderIfAbsent(ber, expectedGen)) {
                    attached++;
                }
            }
        }
        if (mcVersion == HostAbi.MC_26_1_2 && suite.lightmapRenderStateKeyProvider() == null) {
            ToLongFunction<Object> lmp =
                bindLightmapRenderStateKeyProvider26(sym, loader, envKeySupplier, diag);
            if (lmp != null) {
                runBeforeAttachSlotHookForTest(2);
                if (suite.setLightmapRenderStateKeyProviderIfAbsent(lmp, expectedGen)) {
                    attached++;
                }
            }
        }
        if (tickSupplier != null && suite.serverTickKeyReader() == null) {
            VesselSuite.ServerTickKeyReader str =
                bindServerTickKeyReader(mcVersion, sym, loader, tickSupplier, diag);
            if (str != null) {
                runBeforeAttachSlotHookForTest(3);
                if (suite.setServerTickKeyReaderIfAbsent(str, expectedGen)) {
                    attached++;
                }
            }
        }
        return attached;
    }

    // -------------------------------------------------------------------------
    // Entity AABB reader binding
    // -------------------------------------------------------------------------

    private static VesselSuite.EntityAabbReader bindEntityAabbReader17(
        SymbolTable sym,
        ClassLoader cl,
        MethodHandles.Lookup pub,
        HostDiagRing diag
    ) {
        Class<?> clsEntity = resolveClassOpt(sym, cl, CLS_ENTITY_17, diag);
        Class<?> clsAabb = resolveClassOpt(sym, cl, CLS_AABB_17, diag);
        if (clsEntity == null || clsAabb == null) {
            return null;
        }
        MethodHandle getBb = bindFieldGetterOpt(
            sym, cl, pub, clsEntity, CLS_ENTITY_17, "boundingBox", false, null, clsAabb, MT_O_O, diag);
        MethodHandle[] box = bindAabbFields(sym, cl, pub, clsAabb, CLS_AABB_17, diag);
        if (getBb == null || box == null) {
            return null;
        }
        MethodHandle ignoreFrustum = bindFieldGetterOpt(
            sym, cl, pub, clsEntity, CLS_ENTITY_17, "ignoreFrustumCheck", false,
            boolean.class, null, MT_Z_O, null);
        MethodHandle px = bindFieldGetterOpt(
            sym, cl, pub, clsEntity, CLS_ENTITY_17, "posX", false, double.class, null, MT_D_O, null);
        MethodHandle py = bindFieldGetterOpt(
            sym, cl, pub, clsEntity, CLS_ENTITY_17, "posY", false, double.class, null, MT_D_O, null);
        MethodHandle pz = bindFieldGetterOpt(
            sym, cl, pub, clsEntity, CLS_ENTITY_17, "posZ", false, double.class, null, MT_D_O, null);
        return new EntityAabbReaderImpl(
            clsEntity, clsAabb, null, getBb, ignoreFrustum,
            box[0], box[1], box[2], box[3], box[4], box[5],
            px, py, pz, diag);
    }

    private static VesselSuite.EntityAabbReader bindEntityAabbReaderModern(
        boolean is21,
        SymbolTable sym,
        ClassLoader cl,
        MethodHandles.Lookup pub,
        HostDiagRing diag
    ) {
        Class<?> clsEntity = resolveClassOpt(sym, cl, CLS_ENTITY, diag);
        Class<?> clsAabb = resolveClassOpt(sym, cl, CLS_AABB, diag);
        if (clsEntity == null || clsAabb == null) {
            return null;
        }
        MethodHandle getBb = bindMethodOpt(
            sym, cl, pub, clsEntity, CLS_ENTITY, "getBoundingBox", DESC_GET_AABB,
            false, clsAabb, MT_O_O, diag);
        MethodHandle[] box = bindAabbFields(sym, cl, pub, clsAabb, CLS_AABB, diag);
        if (getBb == null || box == null) {
            return null;
        }
        MethodHandle getCullBb = null;
        MethodHandle noCulling = null;
        if (is21) {
            getCullBb = bindMethodOpt(
                sym, cl, pub, clsEntity, CLS_ENTITY, "getBoundingBoxForCulling", DESC_GET_AABB,
                false, clsAabb, MT_O_O, null);
            noCulling = bindFieldGetterOpt(
                sym, cl, pub, clsEntity, CLS_ENTITY, "noCulling", false,
                boolean.class, null, MT_Z_O, null);
        }
        MethodHandle px = bindMethodOpt(
            sym, cl, pub, clsEntity, CLS_ENTITY, "getX", "()D", false, double.class, MT_D_O, null);
        MethodHandle py = bindMethodOpt(
            sym, cl, pub, clsEntity, CLS_ENTITY, "getY", "()D", false, double.class, MT_D_O, null);
        MethodHandle pz = bindMethodOpt(
            sym, cl, pub, clsEntity, CLS_ENTITY, "getZ", "()D", false, double.class, MT_D_O, null);
        return new EntityAabbReaderImpl(
            clsEntity, clsAabb, getCullBb, getBb, noCulling,
            box[0], box[1], box[2], box[3], box[4], box[5],
            px, py, pz, diag);
    }

    private static MethodHandle[] bindAabbFields(
        SymbolTable sym,
        ClassLoader cl,
        MethodHandles.Lookup pub,
        Class<?> clsAabb,
        String aabbInternal,
        HostDiagRing diag
    ) {
        MethodHandle minX = bindFieldGetterOpt(
            sym, cl, pub, clsAabb, aabbInternal, "minX", false, double.class, null, MT_D_O, diag);
        MethodHandle minY = bindFieldGetterOpt(
            sym, cl, pub, clsAabb, aabbInternal, "minY", false, double.class, null, MT_D_O, diag);
        MethodHandle minZ = bindFieldGetterOpt(
            sym, cl, pub, clsAabb, aabbInternal, "minZ", false, double.class, null, MT_D_O, diag);
        MethodHandle maxX = bindFieldGetterOpt(
            sym, cl, pub, clsAabb, aabbInternal, "maxX", false, double.class, null, MT_D_O, diag);
        MethodHandle maxY = bindFieldGetterOpt(
            sym, cl, pub, clsAabb, aabbInternal, "maxY", false, double.class, null, MT_D_O, diag);
        MethodHandle maxZ = bindFieldGetterOpt(
            sym, cl, pub, clsAabb, aabbInternal, "maxZ", false, double.class, null, MT_D_O, diag);
        if (minX == null || minY == null || minZ == null
            || maxX == null || maxY == null || maxZ == null) {
            return null;
        }
        return new MethodHandle[] {minX, minY, minZ, maxX, maxY, maxZ};
    }

    // -------------------------------------------------------------------------
    // Server-tick reader binding
    // -------------------------------------------------------------------------

    private static HopperHandles bindHopperHandles(
        boolean is26,
        SymbolTable sym,
        ClassLoader cl,
        MethodHandles.Lookup pub,
        HostDiagRing diag
    ) {
        Class<?> clsHopper = resolveClassOpt(sym, cl, CLS_HOPPER_BLOCK_ENTITY, diag);
        Class<?> clsPos = resolveClassOpt(sym, cl, CLS_BLOCK_POS, diag);
        Class<?> clsBlock = resolveClassOpt(sym, cl, CLS_BLOCK, diag);
        Class<?> clsBlockState = resolveClassOpt(sym, cl, CLS_BLOCK_STATE, diag);
        Class<?> clsLevel = resolveClassOpt(sym, cl, CLS_LEVEL, diag);
        Class<?> clsRk = resolveClassOpt(sym, cl, CLS_RESOURCE_KEY, diag);
        if (clsHopper == null || clsPos == null || clsBlock == null
            || clsBlockState == null || clsLevel == null || clsRk == null) {
            return null;
        }
        MethodHandle posAsLong = bindMethodOpt(
            sym, cl, pub, clsPos, CLS_BLOCK_POS, "asLong", "()J",
            false, long.class, MT_J_O, diag);
        MethodHandle blockGetId = bindMethodOpt(
            sym, cl, pub, clsBlock, CLS_BLOCK, "getId", DESC_BLOCK_GET_ID,
            true, int.class, MT_I_O, diag);
        MethodHandle levelDim = bindMethodOpt(
            sym, cl, pub, clsLevel, CLS_LEVEL, "dimension", DESC_LEVEL_DIMENSION,
            false, clsRk, MT_O_O, diag);
        MethodHandle rkId = is26
            ? bindMethodOpt(
                sym, cl, pub, clsRk, CLS_RESOURCE_KEY, "identifier", DESC_RK_IDENTIFIER,
                false, null, MT_O_O, diag)
            : bindMethodOpt(
                sym, cl, pub, clsRk, CLS_RESOURCE_KEY, "location", DESC_RK_LOCATION,
                false, null, MT_O_O, diag);
        if (posAsLong == null || blockGetId == null || levelDim == null || rkId == null) {
            return null;
        }

        // Optional HopperBlockEntity.cooldownTime (private int): fail open while counting down.
        MethodHandle cooldown = bindFieldGetterOpt(
            sym, cl, pub, clsHopper, CLS_HOPPER_BLOCK_ENTITY, "cooldownTime",
            false, int.class, null, MT_I_O, null);

        // Optional HopperBlock.ENABLED + StateHolder.getValue for explicit redstoneLocked flag.
        Object enabledProp = null;
        MethodHandle stateHasProp = null;
        MethodHandle stateGetValue = null;
        Class<?> clsHopperBlock = resolveClassOpt(sym, cl, CLS_HOPPER_BLOCK, null);
        Class<?> clsStateHolder = resolveClassOpt(sym, cl, CLS_STATE_HOLDER, null);
        Class<?> clsProperty = resolveClassOpt(sym, cl, CLS_PROPERTY, null);
        if (clsHopperBlock != null && clsStateHolder != null && clsProperty != null
            && clsStateHolder.isAssignableFrom(clsBlockState)) {
            MethodHandle gEnabled = bindFieldGetterOpt(
                sym, cl, pub, clsHopperBlock, CLS_HOPPER_BLOCK, "ENABLED",
                true, null, clsProperty, MT_O_, null);
            MethodHandle mGetVal = bindMethodOpt(
                sym, cl, pub, clsStateHolder, CLS_STATE_HOLDER, "getValue", DESC_STATE_GET_VALUE,
                false, null, MT_O_OO, null);
            if (gEnabled != null && mGetVal != null) {
                Object prop = evalStaticOpt(gEnabled, "HopperBlock.ENABLED", diag);
                if (prop != null && clsProperty.isInstance(prop)) {
                    enabledProp = prop;
                    stateGetValue = mGetVal;
                    stateHasProp = bindMethodOpt(
                        sym, cl, pub, clsStateHolder, CLS_STATE_HOLDER,
                        "hasProperty", DESC_STATE_HAS_PROPERTY, false, boolean.class, MT_Z_OO, null);
                }
            }
        }
        return new HopperHandles(
            clsHopper, clsPos, clsBlockState, clsLevel,
            posAsLong, blockGetId, levelDim, rkId,
            cooldown, enabledProp, stateHasProp, stateGetValue);
    }

    private static Class<?> bindGoalSelectorClass(
        SymbolTable sym,
        ClassLoader cl,
        MethodHandles.Lookup pub,
        HostDiagRing diag
    ) {
        Class<?> cls = resolveClassOpt(sym, cl, CLS_GOAL_SELECTOR, diag);
        if (cls == null) {
            return null;
        }
        MethodHandle tick = bindMethodOpt(
            sym, cl, pub, cls, CLS_GOAL_SELECTOR, "tick", "()V", false, void.class, MT_V_O, diag);
        return tick != null ? cls : null;
    }

    // -------------------------------------------------------------------------
    // Vector3fc binding
    // -------------------------------------------------------------------------

    private static Vec3fcHandles bindVec3fc(
        SymbolTable sym,
        ClassLoader cl,
        MethodHandles.Lookup pub,
        HostDiagRing diag
    ) {
        Class<?> cls = resolveClassOpt(sym, cl, CLS_VEC3FC, null);
        boolean mapped = cls != null;
        if (cls == null) {
            cls = loadExternalClassOpt(cl, CLS_VEC3FC);
        }
        if (cls == null) {
            return null;
        }
        MethodHandle vx = mapped
            ? bindMethodOpt(sym, cl, pub, cls, CLS_VEC3FC, "x", "()F", false, float.class, MT_F_O, diag)
            : bindExternalFloatNoArg(pub, cls, "x");
        MethodHandle vy = mapped
            ? bindMethodOpt(sym, cl, pub, cls, CLS_VEC3FC, "y", "()F", false, float.class, MT_F_O, diag)
            : bindExternalFloatNoArg(pub, cls, "y");
        MethodHandle vz = mapped
            ? bindMethodOpt(sym, cl, pub, cls, CLS_VEC3FC, "z", "()F", false, float.class, MT_F_O, diag)
            : bindExternalFloatNoArg(pub, cls, "z");
        if (vx == null || vy == null || vz == null) {
            return null;
        }
        return new Vec3fcHandles(cls, vx, vy, vz);
    }

    private static MethodHandle bindExternalFloatNoArg(
        MethodHandles.Lookup pub,
        Class<?> owner,
        String name
    ) {
        try {
            return pub.findVirtual(owner, name, MT_F_).asType(MT_F_O);
        } catch (NoSuchMethodException | IllegalAccessException
            | LinkageError | RuntimeException e) {
            return null;
        }
    }

    // -------------------------------------------------------------------------
    // Reader implementations
    // -------------------------------------------------------------------------

    private static final class EntityAabbReaderImpl implements VesselSuite.EntityAabbReader {
        private final Class<?> clsEntity;
        private final Class<?> clsAabb;
        private final MethodHandle getCullBb;
        private final MethodHandle getBb;
        private final MethodHandle noCull;
        private final MethodHandle minX;
        private final MethodHandle minY;
        private final MethodHandle minZ;
        private final MethodHandle maxX;
        private final MethodHandle maxY;
        private final MethodHandle maxZ;
        private final MethodHandle posX;
        private final MethodHandle posY;
        private final MethodHandle posZ;
        private final HostDiagRing diag;
        private final AtomicBoolean loggedAabb = new AtomicBoolean();
        private final AtomicBoolean loggedFlags = new AtomicBoolean();

        EntityAabbReaderImpl(
            Class<?> clsEntity,
            Class<?> clsAabb,
            MethodHandle getCullBb,
            MethodHandle getBb,
            MethodHandle noCull,
            MethodHandle minX,
            MethodHandle minY,
            MethodHandle minZ,
            MethodHandle maxX,
            MethodHandle maxY,
            MethodHandle maxZ,
            MethodHandle posX,
            MethodHandle posY,
            MethodHandle posZ,
            HostDiagRing diag
        ) {
            this.clsEntity = clsEntity;
            this.clsAabb = clsAabb;
            this.getCullBb = getCullBb;
            this.getBb = getBb;
            this.noCull = noCull;
            this.minX = minX;
            this.minY = minY;
            this.minZ = minZ;
            this.maxX = maxX;
            this.maxY = maxY;
            this.maxZ = maxZ;
            this.posX = posX;
            this.posY = posY;
            this.posZ = posZ;
            this.diag = diag;
        }

        @Override
        public boolean readEntityAabb(Object entity, double[] outMinMax6) {
            if (entity == null || outMinMax6 == null || outMinMax6.length < 6
                || !clsEntity.isInstance(entity)) {
                return false;
            }
            try {
                if (noCull != null && (boolean) noCull.invokeExact(entity)) {
                    return false;
                }
                Object bb = getCullBb != null ? getCullBb.invokeExact(entity) : null;
                if (bb == null) {
                    bb = getBb.invokeExact(entity);
                }
                if (bb != null && clsAabb.isInstance(bb) && HostCoreRuntime.writeInflatedEntityAabb(
                    (double) minX.invokeExact(bb),
                    (double) minY.invokeExact(bb),
                    (double) minZ.invokeExact(bb),
                    (double) maxX.invokeExact(bb),
                    (double) maxY.invokeExact(bb),
                    (double) maxZ.invokeExact(bb),
                    outMinMax6
                )) {
                    return true;
                }
                if (posX != null && posY != null && posZ != null) {
                    return HostCoreRuntime.writeFallbackEntityAabb(
                        (double) posX.invokeExact(entity),
                        (double) posY.invokeExact(entity),
                        (double) posZ.invokeExact(entity),
                        outMinMax6
                    );
                }
                return false;
            } catch (Throwable t) {
                reportInvokeFailure(diag, loggedAabb, "VesselLiveReaders.readEntityAabb", t);
                return false;
            }
        }

        @Override
        public int readCullFlags(Object entity) {
            if (entity == null || noCull == null || !clsEntity.isInstance(entity)) {
                return VesselPatchHooks.CULL_FLAG_NONE;
            }
            try {
                return (boolean) noCull.invokeExact(entity)
                    ? VesselPatchHooks.CULL_FLAG_ALWAYS_VISIBLE
                    : VesselPatchHooks.CULL_FLAG_NONE;
            } catch (Throwable t) {
                reportInvokeFailure(diag, loggedFlags, "VesselLiveReaders.readCullFlags", t);
                return VesselPatchHooks.CULL_FLAG_NONE;
            }
        }
    }

    private static final class BlockEntityPosReader17 implements VesselSuite.BlockEntityPosReader {
        private final Class<?> clsTileEntity;
        private final MethodHandle getX;
        private final MethodHandle getY;
        private final MethodHandle getZ;
        private final HostDiagRing diag;
        private final AtomicBoolean logged = new AtomicBoolean();

        BlockEntityPosReader17(
            Class<?> clsTileEntity,
            MethodHandle getX,
            MethodHandle getY,
            MethodHandle getZ,
            HostDiagRing diag
        ) {
            this.clsTileEntity = clsTileEntity;
            this.getX = getX;
            this.getY = getY;
            this.getZ = getZ;
            this.diag = diag;
        }

        @Override
        public boolean readBlockEntityPos(Object blockEntity, int[] outXyz3) {
            if (blockEntity == null || outXyz3 == null || outXyz3.length < 3
                || !clsTileEntity.isInstance(blockEntity)) {
                return false;
            }
            try {
                outXyz3[0] = (int) getX.invokeExact(blockEntity);
                outXyz3[1] = (int) getY.invokeExact(blockEntity);
                outXyz3[2] = (int) getZ.invokeExact(blockEntity);
                return true;
            } catch (Throwable t) {
                reportInvokeFailure(diag, logged, "VesselLiveReaders.readBlockEntityPos17", t);
                return false;
            }
        }
    }

    private static final class BlockEntityPosReaderModern
        implements VesselSuite.BlockEntityPosReader {
        private final Class<?> clsBe;
        private final Class<?> clsPos;
        private final MethodHandle getPos;
        private final MethodHandle asLong;
        private final HostDiagRing diag;
        private final AtomicBoolean logged = new AtomicBoolean();

        BlockEntityPosReaderModern(
            Class<?> clsBe,
            Class<?> clsPos,
            MethodHandle getPos,
            MethodHandle asLong,
            HostDiagRing diag
        ) {
            this.clsBe = clsBe;
            this.clsPos = clsPos;
            this.getPos = getPos;
            this.asLong = asLong;
            this.diag = diag;
        }

        @Override
        public boolean readBlockEntityPos(Object blockEntity, int[] outXyz3) {
            if (blockEntity == null || outXyz3 == null || outXyz3.length < 3
                || !clsBe.isInstance(blockEntity)) {
                return false;
            }
            try {
                Object pos = getPos.invokeExact(blockEntity);
                if (pos == null || !clsPos.isInstance(pos)) {
                    return false;
                }
                long packed = (long) asLong.invokeExact(pos);
                HostCoreRuntime.unpackBlockPosLong(packed, outXyz3);
                return true;
            } catch (Throwable t) {
                reportInvokeFailure(diag, logged, "VesselLiveReaders.readBlockEntityPos", t);
                return false;
            }
        }
    }

    private static final class LightmapRenderStateKeyProvider implements ToLongFunction<Object> {
        private final Class<?> stateClass;
        private final byte[] kinds;
        private final MethodHandle[] getters;
        private final MethodHandle vecX;
        private final MethodHandle vecY;
        private final MethodHandle vecZ;
        private final LongSupplier envKeySupplier;

        LightmapRenderStateKeyProvider(
            Class<?> stateClass,
            byte[] kinds,
            MethodHandle[] getters,
            MethodHandle vecX,
            MethodHandle vecY,
            MethodHandle vecZ,
            LongSupplier envKeySupplier
        ) {
            this.stateClass = stateClass;
            this.kinds = kinds;
            this.getters = getters;
            this.vecX = vecX;
            this.vecY = vecY;
            this.vecZ = vecZ;
            this.envKeySupplier = envKeySupplier;
        }

        @Override
        public long applyAsLong(Object renderState) {
            if (renderState == null) {
                throw new NullPointerException("renderState");
            }
            if (renderState.getClass() != stateClass) {
                throw new IllegalArgumentException(
                    "Expected " + stateClass.getName() + ", got " + renderState.getClass().getName());
            }
            long h = mixStep(LM_SEED, kinds.length);
            if (envKeySupplier != null) {
                h = mixStep(h, envKeySupplier.getAsLong());
            }
            try {
                for (int i = 0; i < kinds.length; i++) {
                    switch (kinds[i]) {
                        case KIND_BOOLEAN:
                            h = mixStep(h, ((boolean) getters[i].invokeExact(renderState)) ? 1L : 0L);
                            break;
                        case KIND_BYTE:
                            h = mixStep(h, ((byte) getters[i].invokeExact(renderState)) & 0xFFL);
                            break;
                        case KIND_SHORT:
                            h = mixStep(h, ((short) getters[i].invokeExact(renderState)) & 0xFFFFL);
                            break;
                        case KIND_CHAR:
                            h = mixStep(h, (char) getters[i].invokeExact(renderState));
                            break;
                        case KIND_INT:
                            h = mixStep(h, Integer.toUnsignedLong((int) getters[i].invokeExact(renderState)));
                            break;
                        case KIND_LONG:
                            h = mixStep(h, (long) getters[i].invokeExact(renderState));
                            break;
                        case KIND_FLOAT:
                            h = mixStep(h, Integer.toUnsignedLong(
                                Float.floatToRawIntBits((float) getters[i].invokeExact(renderState))));
                            break;
                        case KIND_DOUBLE:
                            h = mixStep(h, Double.doubleToRawLongBits(
                                (double) getters[i].invokeExact(renderState)));
                            break;
                        case KIND_VEC3FC:
                            Object v = getters[i].invokeExact(renderState);
                            if (v == null) {
                                h = mixStep(h, VEC3_NULL_TAG);
                            } else {
                                h = mixStep(h, VEC3_PRESENT_TAG);
                                h = mixStep(h, Integer.toUnsignedLong(
                                    Float.floatToRawIntBits((float) vecX.invokeExact(v))));
                                h = mixStep(h, Integer.toUnsignedLong(
                                    Float.floatToRawIntBits((float) vecY.invokeExact(v))));
                                h = mixStep(h, Integer.toUnsignedLong(
                                    Float.floatToRawIntBits((float) vecZ.invokeExact(v))));
                            }
                            break;
                        default:
                            throw new IllegalStateException("Unexpected lightmap field kind: " + kinds[i]);
                    }
                }
                return h;
            } catch (Error e) {
                throw e;
            } catch (RuntimeException e) {
                throw e;
            } catch (Throwable t) {
                throw new IllegalStateException("VesselLiveReaders.lightmapRenderState failed", t);
            }
        }
    }

    private static final class Vec3fcHandles {
        final Class<?> cls;
        final MethodHandle x;
        final MethodHandle y;
        final MethodHandle z;

        Vec3fcHandles(Class<?> cls, MethodHandle x, MethodHandle y, MethodHandle z) {
            this.cls = cls;
            this.x = x;
            this.y = y;
            this.z = z;
        }
    }

    private static final class HopperHandles {
        final Class<?> clsHopper;
        final Class<?> clsPos;
        final Class<?> clsBlockState;
        final Class<?> clsLevel;
        final MethodHandle posAsLong;
        final MethodHandle blockGetId;
        final MethodHandle levelDim;
        final MethodHandle rkId;
        final MethodHandle cooldown;
        final Object enabledProp;
        final MethodHandle stateHasProp;
        final MethodHandle stateGetValue;

        HopperHandles(
            Class<?> clsHopper,
            Class<?> clsPos,
            Class<?> clsBlockState,
            Class<?> clsLevel,
            MethodHandle posAsLong,
            MethodHandle blockGetId,
            MethodHandle levelDim,
            MethodHandle rkId,
            MethodHandle cooldown,
            Object enabledProp,
            MethodHandle stateHasProp,
            MethodHandle stateGetValue
        ) {
            this.clsHopper = clsHopper;
            this.clsPos = clsPos;
            this.clsBlockState = clsBlockState;
            this.clsLevel = clsLevel;
            this.posAsLong = posAsLong;
            this.blockGetId = blockGetId;
            this.levelDim = levelDim;
            this.rkId = rkId;
            this.cooldown = cooldown;
            this.enabledProp = enabledProp;
            this.stateHasProp = stateHasProp;
            this.stateGetValue = stateGetValue;
        }
    }

    private static final class DimEntry {
        final WeakReference<Object> levelRef;
        final int dimId;

        DimEntry(Object level, int dimId) {
            this.levelRef = new WeakReference<Object>(level);
            this.dimId = dimId;
        }
    }

    private static final class ServerTickKeyReaderImpl implements VesselSuite.ServerTickKeyReader {
        private static final DimEntry[] EMPTY_DIM_CACHE = new DimEntry[0];
        private static final int MAX_DIM_CACHE = 64;

        private final HopperHandles hopper;
        private final Class<?> clsGoalSelector;
        private final LongSupplier tickSupplier;
        private final HostDiagRing diag;
        private final AtomicBoolean loggedHopper = new AtomicBoolean();
        private final AtomicBoolean loggedGoal = new AtomicBoolean();
        private final Object dimLock = new Object();
        private volatile DimEntry[] dimCache = EMPTY_DIM_CACHE;

        ServerTickKeyReaderImpl(
            HopperHandles hopper,
            Class<?> clsGoalSelector,
            LongSupplier tickSupplier,
            HostDiagRing diag
        ) {
            this.hopper = hopper;
            this.clsGoalSelector = clsGoalSelector;
            this.tickSupplier = tickSupplier;
            this.diag = diag;
        }

        @Override
        public boolean readHopperTick(
            Object level,
            Object pos,
            Object blockState,
            Object hopperObj,
            VesselSuite.HopperTickKey out
        ) {
            HopperHandles h = this.hopper;
            if (h == null || level == null || pos == null || blockState == null
                || hopperObj == null || out == null
                || !h.clsLevel.isInstance(level)
                || !h.clsPos.isInstance(pos)
                || !h.clsBlockState.isInstance(blockState)
                || !h.clsHopper.isInstance(hopperObj)) {
                return false;
            }
            try {
                if (h.cooldown != null && (int) h.cooldown.invokeExact(hopperObj) > 0) {
                    return false;
                }
                if (!populateDimension(h, level, out)) {
                    return false;
                }
                long packed = (long) h.posAsLong.invokeExact(pos);
                int stateId = (int) h.blockGetId.invokeExact(blockState);
                boolean locked = false;
                if (h.enabledProp != null && h.stateGetValue != null) {
                    if (h.stateHasProp != null
                        && !(boolean) h.stateHasProp.invokeExact(blockState, h.enabledProp)) {
                        return false;
                    }
                    Object val = h.stateGetValue.invokeExact(blockState, h.enabledProp);
                    locked = Boolean.FALSE.equals(val);
                }
                out.x = WorldEventGate.unpackX(packed);
                out.y = WorldEventGate.unpackY(packed);
                out.z = WorldEventGate.unpackZ(packed);
                out.sourceRev = 0L;
                out.destRev = 0L;
                out.hasEntityEpoch = false;
                out.blockState = stateId;
                out.redstoneLocked = locked;
                out.currentTick = tickSupplier.getAsLong();
                return true;
            } catch (Throwable t) {
                reportInvokeFailure(diag, loggedHopper, "VesselLiveReaders.readHopperTick", t);
                return false;
            }
        }

        private boolean populateDimension(
            HopperHandles h,
            Object level,
            VesselSuite.HopperTickKey out
        ) throws Throwable {
            DimEntry[] snap = this.dimCache;
            for (int i = 0; i < snap.length; i++) {
                if (snap[i].levelRef.get() == level) {
                    out.dim = snap[i].dimId;
                    return true;
                }
            }
            Object rk = h.levelDim.invokeExact(level);
            if (rk == null) {
                return false;
            }
            Object ident = h.rkId.invokeExact(rk);
            if (ident == null) {
                return false;
            }
            String s = ident.toString();
            if (s == null) {
                return false;
            }
            int dimId = encodeDimId(s);
            out.dim = dimId;
            cacheDim(level, dimId);
            return true;
        }

        private void cacheDim(Object level, int dimId) {
            synchronized (dimLock) {
                DimEntry[] cur = this.dimCache;
                int live = 0;
                for (int i = 0; i < cur.length; i++) {
                    Object ref = cur[i].levelRef.get();
                    if (ref == level) {
                        return;
                    }
                    if (ref != null) {
                        live++;
                    }
                }
                if (live >= MAX_DIM_CACHE) {
                    live = MAX_DIM_CACHE - 1;
                }
                DimEntry[] next = new DimEntry[live + 1];
                int dst = 0;
                int skip = 0;
                int totalLive = 0;
                for (int i = 0; i < cur.length; i++) {
                    if (cur[i].levelRef.get() != null) {
                        totalLive++;
                    }
                }
                if (totalLive > live) {
                    skip = totalLive - live;
                }
                for (int i = 0; i < cur.length && dst < live; i++) {
                    if (cur[i].levelRef.get() != null) {
                        if (skip > 0) {
                            skip--;
                        } else {
                            next[dst++] = cur[i];
                        }
                    }
                }
                next[dst] = new DimEntry(level, dimId);
                if (dst + 1 < next.length) {
                    DimEntry[] trimmed = new DimEntry[dst + 1];
                    System.arraycopy(next, 0, trimmed, 0, dst + 1);
                    next = trimmed;
                }
                this.dimCache = next;
            }
        }

        @Override
        public boolean readRecipeKey(
            Object mgr,
            Object type,
            Object input,
            Object level,
            VesselSuite.RecipeLookupKey out
        ) {
            // Exact RecipeInput slot/component extraction is not mapped here; always fail open.
            return false;
        }

        @Override
        public boolean readGoalTick(Object selector, VesselSuite.GoalTickKey out) {
            Class<?> cls = this.clsGoalSelector;
            if (cls == null || selector == null || out == null || !cls.isInstance(selector)) {
                return false;
            }
            try {
                out.entityId = GOAL_SELECTOR_IDENTITY_ENTITY_ID;
                out.goalOrSelectorId = goalSelectorId(selector);
                out.currentTick = tickSupplier.getAsLong();
                return true;
            } catch (Throwable t) {
                reportInvokeFailure(diag, loggedGoal, "VesselLiveReaders.readGoalTick", t);
                return false;
            }
        }
    }

    // -------------------------------------------------------------------------
    // Hashing, SymbolTable binding, and failure reporting helpers
    // -------------------------------------------------------------------------

    private static long mixStep(long acc, long value) {
        long z = (acc + SPLITMIX_GAMMA) ^ value;
        z = (z ^ (z >>> 30)) * 0xBF58476D1CE4E5B9L;
        z = (z ^ (z >>> 27)) * 0x94D049BB133111EBL;
        return z ^ (z >>> 31);
    }

    private static int encodeDimId(String id) {
        if ("minecraft:overworld".equals(id)) {
            return 0;
        }
        if ("minecraft:the_nether".equals(id)) {
            return -1;
        }
        if ("minecraft:the_end".equals(id)) {
            return 1;
        }
        int h = (int) Xxh64.hash(id);
        return (h == -1 || h == 0 || h == 1) ? 2 : h;
    }

    private static ClassLoader effectiveLoader(ClassLoader loader) {
        return loader != null ? loader : VesselLiveReaders.class.getClassLoader();
    }

    private static Class<?> resolveClassOpt(
        SymbolTable sym,
        ClassLoader cl,
        String mojangInternal,
        HostDiagRing diag
    ) {
        String obf = sym.findClass(mojangInternal);
        if (obf == null) {
            return null;
        }
        try {
            return Class.forName(obf.replace('/', '.'), false, cl);
        } catch (ClassNotFoundException | LinkageError | RuntimeException e) {
            logBindMiss(diag, "VESSEL_READER_CLASS_MISS",
                "Class absent: " + mojangInternal + " (" + e + ")");
            return null;
        }
    }

    private static Class<?> loadExternalClassOpt(ClassLoader cl, String internalName) {
        try {
            return Class.forName(internalName.replace('/', '.'), false, cl);
        } catch (ClassNotFoundException | LinkageError | RuntimeException e) {
            return null;
        }
    }

    private static MethodHandle bindMethodOpt(
        SymbolTable sym,
        ClassLoader cl,
        MethodHandles.Lookup pub,
        Class<?> ownerClass,
        String ownerInternal,
        String name,
        String mojangDesc,
        boolean isStatic,
        Class<?> expectedReturn,
        MethodType adapted,
        HostDiagRing diag
    ) {
        SymbolTable.Entry entry = sym.findMethod(ownerInternal, name, mojangDesc);
        if (entry == null) {
            return null;
        }
        try {
            MethodHandle raw = sym.bindMethod(cl, pub, ownerInternal, name, mojangDesc, isStatic);
            if (!returnMatches(raw.type().returnType(), expectedReturn)) {
                return null;
            }
            return raw.asType(adapted);
        } catch (IllegalStateException ex) {
            if (!(ex.getCause() instanceof IllegalAccessException)) {
                logBindMiss(diag, "VESSEL_READER_METHOD_MISS", ex.getMessage());
                return null;
            }
            String obfDesc = entry.desc().isEmpty() ? mojangDesc : entry.desc();
            try {
                Class<?>[] params =
                    MethodType.fromMethodDescriptorString(obfDesc, cl).parameterArray();
                Method m = findDeclaredMethod(ownerClass, entry.name(), params, isStatic);
                if (m == null || !returnMatches(m.getReturnType(), expectedReturn)) {
                    return null;
                }
                m.setAccessible(true);
                return MethodHandles.lookup().unreflect(m).asType(adapted);
            } catch (ReflectiveOperationException
                | LinkageError | RuntimeException e) {
                logBindMiss(diag, "VESSEL_READER_METHOD_FAIL",
                    "Cannot bind " + ownerInternal + "." + name + mojangDesc + ": " + e);
                return null;
            }
        } catch (LinkageError | RuntimeException e) {
            logBindMiss(diag, "VESSEL_READER_METHOD_FAIL",
                "Cannot adapt " + ownerInternal + "." + name + mojangDesc + ": " + e);
            return null;
        }
    }

    private static MethodHandle bindFieldGetterOpt(
        SymbolTable sym,
        ClassLoader cl,
        MethodHandles.Lookup pub,
        Class<?> ownerClass,
        String ownerInternal,
        String name,
        boolean isStatic,
        Class<?> explicitType,
        Class<?> expectedReturn,
        MethodType adapted,
        HostDiagRing diag
    ) {
        SymbolTable.Entry entry = sym.findField(ownerInternal, name);
        if (entry == null) {
            return null;
        }
        try {
            MethodHandle raw = explicitType != null
                ? sym.bindFieldGetter(cl, pub, ownerInternal, name, explicitType, isStatic)
                : sym.bindFieldGetter(cl, pub, ownerInternal, name, isStatic);
            if (!returnMatches(raw.type().returnType(), expectedReturn)) {
                return null;
            }
            return raw.asType(adapted);
        } catch (IllegalStateException ex) {
            if (!(ex.getCause() instanceof IllegalAccessException)) {
                logBindMiss(diag, "VESSEL_READER_FIELD_MISS", ex.getMessage());
                return null;
            }
            try {
                Field f = findDeclaredField(ownerClass, entry.name(), isStatic);
                if (f == null) {
                    return null;
                }
                Class<?> ft = f.getType();
                if (explicitType != null && ft != explicitType) {
                    return null;
                }
                if (!entry.desc().isEmpty()) {
                    Class<?> mappedType = MethodType
                        .fromMethodDescriptorString("(" + entry.desc() + ")V", cl)
                        .parameterType(0);
                    if (ft != mappedType) {
                        return null;
                    }
                }
                if (!returnMatches(ft, expectedReturn)) {
                    return null;
                }
                f.setAccessible(true);
                return MethodHandles.lookup().unreflectGetter(f).asType(adapted);
            } catch (ReflectiveOperationException
                | LinkageError | RuntimeException e) {
                logBindMiss(diag, "VESSEL_READER_FIELD_FAIL",
                    "Cannot bind " + ownerInternal + "." + name + ": " + e);
                return null;
            }
        } catch (LinkageError | RuntimeException e) {
            logBindMiss(diag, "VESSEL_READER_FIELD_FAIL",
                "Cannot adapt " + ownerInternal + "." + name + ": " + e);
            return null;
        }
    }

    private static MethodHandle unreflectFieldGetterOpt(
        MethodHandles.Lookup pub,
        Field f,
        MethodType adapted,
        HostDiagRing diag
    ) {
        try {
            if (Modifier.isPublic(f.getModifiers())
                && Modifier.isPublic(f.getDeclaringClass().getModifiers())) {
                try {
                    return pub.unreflectGetter(f).asType(adapted);
                } catch (IllegalAccessException ignored) {
                    // Fall through to setAccessible(true) for non-exported/nested declarations.
                }
            }
            f.setAccessible(true);
            return MethodHandles.lookup().unreflectGetter(f).asType(adapted);
        } catch (ReflectiveOperationException
            | LinkageError | RuntimeException e) {
            logBindMiss(diag, "VESSEL_READER_LM_FIELD_BIND",
                "Cannot unreflect field " + f.getName() + ": " + e);
            return null;
        }
    }

    private static Object evalStaticOpt(MethodHandle getter, String label, HostDiagRing diag) {
        try {
            return getter.invokeExact();
        } catch (Throwable t) {
            if (t instanceof VirtualMachineError) {
                throw (VirtualMachineError) t;
            }
            if (t instanceof ThreadDeath) {
                throw (ThreadDeath) t;
            }
            logBindMiss(diag, "VESSEL_READER_STATIC_EVAL", "Failed to read " + label + ": " + t);
            return null;
        }
    }

    private static boolean returnMatches(Class<?> actual, Class<?> expected) {
        if (expected == null) {
            return true;
        }
        if (expected.isPrimitive() || actual.isPrimitive()) {
            return actual == expected;
        }
        return expected.isAssignableFrom(actual);
    }

    private static Method findDeclaredMethod(
        Class<?> start,
        String name,
        Class<?>[] params,
        boolean isStatic
    ) {
        for (Class<?> cur = start; cur != null; cur = cur.getSuperclass()) {
            try {
                Method m = cur.getDeclaredMethod(name, params);
                if (Modifier.isStatic(m.getModifiers()) == isStatic) {
                    return m;
                }
            } catch (NoSuchMethodException ignored) {
                // Walk superclass chain for inherited declarations.
            }
        }
        return null;
    }

    private static Field findDeclaredField(Class<?> start, String name, boolean isStatic) {
        for (Class<?> cur = start; cur != null; cur = cur.getSuperclass()) {
            try {
                Field f = cur.getDeclaredField(name);
                if (Modifier.isStatic(f.getModifiers()) == isStatic) {
                    return f;
                }
            } catch (NoSuchFieldException ignored) {
                // Walk superclass chain for inherited declarations.
            }
        }
        return null;
    }

    private static void logBindMiss(HostDiagRing diag, String code, String message) {
        if (diag != null) {
            diag.info(code, message);
        }
    }

    private static void reportInvokeFailure(
        HostDiagRing diag,
        AtomicBoolean loggedOnce,
        String hook,
        Throwable t
    ) {
        if (t instanceof VirtualMachineError) {
            throw (VirtualMachineError) t;
        }
        if (t instanceof ThreadDeath) {
            throw (ThreadDeath) t;
        }
        if (loggedOnce.compareAndSet(false, true)) {
            String msg = hook + " failed: " + t;
            if (diag != null) {
                diag.warn("VESSEL_LIVE_READER_ERR", msg);
            }
            MarrowBridge.ErrorSink sink = MarrowBridge.errorSink;
            if (sink != null) {
                try {
                    sink.onHookError(hook, t);
                } catch (Throwable sinkErr) {
                    if (sinkErr instanceof VirtualMachineError) {
                        throw (VirtualMachineError) sinkErr;
                    }
                    if (sinkErr instanceof ThreadDeath) {
                        throw (ThreadDeath) sinkErr;
                    }
                    System.err.println("[Marrow] errorSink failed in " + hook + ": " + sinkErr);
                }
            } else if (diag == null) {
                System.err.println("[Marrow] " + msg);
            }
        }
    }
}